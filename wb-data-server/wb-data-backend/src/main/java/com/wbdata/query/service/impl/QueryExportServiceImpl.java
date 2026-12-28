package com.wbdata.query.service.impl;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.datasource.service.AuthorizedDataSourceService;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.QueryRowHandler;
import com.wbdata.plugin.api.QueryStreamSummary;
import com.wbdata.query.dto.QueryExportTaskResponse;
import com.wbdata.query.service.QueryExportService;
import com.wbdata.query.service.QueryService;
import com.wbdata.sql.QuerySqlInspector;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.streaming.SXSSFSheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.regex.Matcher;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
public class QueryExportServiceImpl implements QueryExportService {
    private static final Logger log = LoggerFactory.getLogger(QueryExportServiceImpl.class);
    private static final int EXPORT_ROW_LIMIT = 100_000;
    private static final int MAX_CONCURRENT_EXPORTS = 4;
    private static final int MAX_IN_FLIGHT_EXPORTS = 16;
    private static final int MAX_VISIBLE_TASKS = 20;
    private static final int XLSX_MAX_CELL_LENGTH = 32_767;
    private static final Pattern NUMERIC_LITERAL_PATTERN = Pattern.compile("^[+-]?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?$");
    private static final Pattern FIRST_TABLE_PATTERN = Pattern.compile(
            "(?i)\\bFROM\\s+[`\"\\[]?(?:[a-zA-Z0-9_$-]+[`\"\\]]?\\.[`\"\\[]?)?([a-zA-Z0-9_-]+)");
    private static final DateTimeFormatter EXPORT_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.of("Asia/Shanghai"));
    private static final Duration TASK_TTL = Duration.ofHours(1);
    private static final Duration STUCK_TASK_TTL = Duration.ofHours(6);

    private final QueryService queryService;
    private final AuthorizedDataSourceService authorizedDataSourceService;
    private final int maxInFlightExports;
    private final Semaphore exportPermits;
    private final AtomicInteger inFlightExports = new AtomicInteger(0);
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, ExportTask> tasks = new ConcurrentHashMap<>();
    private final Map<String, TaskHandle> taskHandles = new ConcurrentHashMap<>();
    private final Set<String> cancelledTaskIds = ConcurrentHashMap.newKeySet();
    private final Path exportDir = Path.of(System.getProperty("java.io.tmpdir"), "wb-data-query-exports");

    @Autowired
    public QueryExportServiceImpl(QueryService queryService, AuthorizedDataSourceService authorizedDataSourceService) {
        this(queryService, authorizedDataSourceService, MAX_CONCURRENT_EXPORTS, MAX_IN_FLIGHT_EXPORTS);
    }

    QueryExportServiceImpl(QueryService queryService,
                           AuthorizedDataSourceService authorizedDataSourceService,
                           int maxConcurrentExports,
                           int maxInFlightExports) {
        this.queryService = queryService;
        this.authorizedDataSourceService = authorizedDataSourceService;
        this.maxInFlightExports = maxInFlightExports;
        this.exportPermits = new Semaphore(maxConcurrentExports);
    }

    @Override
    public QueryExportTaskResponse createExportTask(Long dataSourceId, String sql, String database, String format) {
        Long ownerId = AuthContext.require().id();
        DataSource dataSource = authorizedDataSourceService.requireEnabledDataSource(dataSourceId, Permission.QUERY_EXPORT);
        QuerySqlInspector.Inspection inspection = QuerySqlInspector.inspect(sql, dataSource.getType());
        if (!inspection.readOnlyQuery()) {
            String snippet = sql == null ? "-" : sql.replaceAll("[\\r\\n\\t]+", " ").trim();
            if (snippet.length() > 200) {
                snippet = snippet.substring(0, 200) + "...";
            }
            SecurityAuditLogger.record(
                    "QUERY_EXPORT_NON_READONLY_BLOCKED",
                    ownerId,
                    "group:" + dataSource.getGroupId() + "/datasource:" + dataSource.getId(),
                    "DENIED",
                    "db=" + (database != null && !database.isBlank() ? database : "-")
                            + " keyword=" + (inspection.leadingKeyword() != null ? inspection.leadingKeyword() : "-")
                            + " sql=" + snippet
            );
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "异步导出仅支持只读查询语句（如 SELECT / WITH / SHOW / DESCRIBE / EXPLAIN）");
        }
        evictExpiredTasks();
        String normalizedFormat = normalizeFormat(format);
        if (!"csv".equals(normalizedFormat) && !"xlsx".equals(normalizedFormat)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的导出格式: " + format);
        }
        if (!tryAcquireInFlightSlot()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "当前导出任务过多，请稍后重试");
        }

        String taskId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        ExportTask task = new ExportTask(taskId, ownerId, dataSource.getGroupId(), dataSource.getId(),
                normalizedFormat, ExportTaskStatus.PENDING, null, null, EXPORT_ROW_LIMIT, false, null, null, now, now);
        tasks.put(taskId, task);

        AtomicBoolean started = new AtomicBoolean(false);
        AtomicBoolean slotReleased = new AtomicBoolean(false);
        TaskHandle handle = new TaskHandle(started, slotReleased);
        taskHandles.put(taskId, handle);
        try {
            Future<?> future = executor.submit(() -> runExport(taskId, task.dataSourceId(), sql, database, normalizedFormat, handle));
            handle.setFuture(future);
            if (cancelledTaskIds.contains(taskId)) {
                future.cancel(true);
            }
        } catch (RuntimeException | Error submissionFailure) {
            tasks.remove(taskId);
            taskHandles.remove(taskId);
            cancelledTaskIds.remove(taskId);
            if (slotReleased.compareAndSet(false, true)) {
                inFlightExports.decrementAndGet();
            }
            throw submissionFailure;
        }
        return toResponse(task);
    }

    @Override
    public List<QueryExportTaskResponse> listTasks() {
        Long ownerId = AuthContext.require().id();
        evictExpiredTasks();
        return tasks.values().stream()
                .filter(task -> Objects.equals(task.ownerId(), ownerId))
                .sorted(Comparator.comparing(ExportTask::updatedAt).reversed())
                .limit(MAX_VISIBLE_TASKS)
                .map(this::toResponse)
                .toList();
    }

    @Override
    public QueryExportTaskResponse getTask(String taskId) {
        evictExpiredTasks();
        return toResponse(requireTask(taskId));
    }

    @Override
    public QueryExportTaskResponse cancelTask(String taskId) {
        evictExpiredTasks();
        ExportTask current = requireTask(taskId);
        if (current.status() == ExportTaskStatus.SUCCESS || current.status() == ExportTaskStatus.FAILED) {
            return toResponse(current);
        }

        cancelledTaskIds.add(taskId);
        updateTask(taskId, task -> {
            if (task.status() == ExportTaskStatus.SUCCESS || task.status() == ExportTaskStatus.FAILED) {
                return task;
            }
            return task
                    .withStatus(ExportTaskStatus.FAILED)
                    .withErrorMessage("导出任务已取消")
                    .withUpdatedAt(Instant.now());
        });

        TaskHandle handle = taskHandles.get(taskId);
        if (handle != null) {
            if (handle.slotReleased().compareAndSet(false, true)) {
                inFlightExports.decrementAndGet();
            }
            Future<?> future = handle.future();
            if (future != null) {
                future.cancel(true);
            }
            if (handle.started().compareAndSet(false, true)) {
                taskHandles.remove(taskId);
                cancelledTaskIds.remove(taskId);
            }
        }
        return toResponse(tasks.getOrDefault(taskId, current));
    }

    @PostConstruct
    void cleanupOrphanFilesOnStartup() {
        if (!Files.isDirectory(exportDir)) {
            return;
        }
        try (Stream<Path> files = Files.list(exportDir)) {
            files.filter(p -> p.getFileName().toString().startsWith("wb-query-export-"))
                    .forEach(QueryExportServiceImpl::deleteQuietly);
        } catch (IOException e) {
            log.warn("启动清理历史导出临时文件失败: dir={}", exportDir, e);
        }
    }

    @Override
    public ExportDownload getDownload(String taskId) {
        ExportTask task = requireTask(taskId);
        if (task.status() != ExportTaskStatus.SUCCESS
                || task.filePath() == null
                || task.fileName() == null
                || task.fileName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "导出文件尚未准备完成");
        }
        if (!Files.exists(task.filePath())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "导出文件已过期或不存在，请重新导出");
        }
        return new ExportDownload(task.fileName(), new FileSystemResource(task.filePath()));
    }

    @Override
    public Resource getDownloadResource(String taskId) {
        ExportTask task = requireTask(taskId);
        if (task.status() != ExportTaskStatus.SUCCESS || task.filePath() == null) {
            throw new IllegalStateException("导出文件尚未准备完成");
        }

        return new FileSystemResource(task.filePath());
    }

    @Override
    public String getDownloadFileName(String taskId) {
        ExportTask task = requireTask(taskId);
        if (task.fileName() == null || task.fileName().isBlank()) {
            throw new IllegalStateException("导出文件尚未准备完成");
        }
        return task.fileName();
    }

    private boolean tryAcquireInFlightSlot() {
        while (true) {
            int current = inFlightExports.get();
            if (current >= maxInFlightExports) {
                return false;
            }
            if (inFlightExports.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    private void runExport(String taskId,
                           Long dataSourceId,
                           String sql,
                           String database,
                           String format,
                           TaskHandle handle) {
        if (!handle.started().compareAndSet(false, true)) {
            return;
        }
        boolean permitAcquired = false;
        Path filePath = null;
        try {
            exportPermits.acquire();
            permitAcquired = true;
            if (cancelledTaskIds.contains(taskId) || Thread.currentThread().isInterrupted()) {
                throw new ExportCancelledException();
            }
            updateTask(taskId, task -> {
                if (task.status() == ExportTaskStatus.FAILED || cancelledTaskIds.contains(taskId)) {
                    return task;
                }
                return task.withStatus(ExportTaskStatus.RUNNING).withUpdatedAt(Instant.now()).withErrorMessage(null);
            });
            if (cancelledTaskIds.contains(taskId) || Thread.currentThread().isInterrupted()) {
                throw new ExportCancelledException();
            }
            String normalized = normalizeFormat(format);
            Files.createDirectories(exportDir);
            filePath = switch (normalized) {
                case "csv" -> Files.createTempFile(exportDir, "wb-query-export-" + taskId + "-", ".csv");
                case "xlsx" -> Files.createTempFile(exportDir, "wb-query-export-" + taskId + "-", ".xlsx");
                default -> throw new IllegalArgumentException("不支持的导出格式: " + format);
            };
            QueryStreamSummary summary = streamExportFile(taskId, dataSourceId, sql, database, normalized, filePath);
            String fileName = buildExportFileName(sql, normalized, Instant.now());
            Path completedPath = filePath;
            filePath = null;
            boolean[] stored = {false};
            updateTask(taskId, task -> {
                if (task.status() == ExportTaskStatus.FAILED || cancelledTaskIds.contains(taskId)) {
                    return task;
                }
                stored[0] = true;
                return task
                        .withStatus(ExportTaskStatus.SUCCESS)
                        .withFilePath(completedPath)
                        .withFileName(fileName)
                        .withExportedRows(summary.rowCount())
                        .withTruncated(summary.truncated())
                        .withUpdatedAt(Instant.now());
            });
            if (!stored[0]) {
                deleteQuietly(completedPath);
            }
        } catch (ExportCancelledException e) {
            deleteQuietly(filePath);
            updateTask(taskId, task -> task
                    .withStatus(ExportTaskStatus.FAILED)
                    .withErrorMessage("导出任务已取消")
                    .withUpdatedAt(Instant.now()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            deleteQuietly(filePath);
            String message = cancelledTaskIds.contains(taskId) ? "导出任务已取消" : "导出任务已中断";
            updateTask(taskId, task -> task
                    .withStatus(ExportTaskStatus.FAILED)
                    .withErrorMessage(message)
                    .withUpdatedAt(Instant.now()));
        } catch (Exception e) {
            deleteQuietly(filePath);
            String errorMsg = cancelledTaskIds.contains(taskId)
                    ? "导出任务已取消"
                    : (e.getMessage() == null || e.getMessage().isBlank() ? "导出失败，请稍后重试。" : e.getMessage());
            updateTask(taskId, task -> task
                    .withStatus(ExportTaskStatus.FAILED)
                    .withErrorMessage(errorMsg)
                    .withUpdatedAt(Instant.now()));
        } catch (Throwable t) {
            log.error("导出任务执行异常: taskId={}", taskId, t);
            deleteQuietly(filePath);
            updateTask(taskId, task -> task
                    .withStatus(ExportTaskStatus.FAILED)
                    .withErrorMessage(cancelledTaskIds.contains(taskId) ? "导出任务已取消" : "导出任务执行异常，请稍后重试。")
                    .withUpdatedAt(Instant.now()));
        } finally {
            taskHandles.remove(taskId);
            cancelledTaskIds.remove(taskId);
            if (permitAcquired) {
                exportPermits.release();
            }
            if (handle.slotReleased().compareAndSet(false, true)) {
                inFlightExports.decrementAndGet();
            }
        }
    }

    private QueryStreamSummary streamExportFile(String taskId,
                                                Long dataSourceId,
                                                String sql,
                                                String database,
                                                String normalizedFormat,
                                                Path filePath) throws IOException {
        return switch (normalizedFormat) {
            case "csv" -> streamCsvFile(taskId, dataSourceId, sql, database, filePath);
            case "xlsx" -> streamXlsxFile(taskId, dataSourceId, sql, database, filePath);
            default -> throw new IllegalArgumentException("不支持的导出格式: " + normalizedFormat);
        };
    }

    private QueryStreamSummary streamCsvFile(String taskId, Long dataSourceId, String sql, String database, Path filePath) throws IOException {
        try (BufferedWriter writer = Files.newBufferedWriter(filePath, StandardCharsets.UTF_8)) {
            writer.write('\uFEFF');
            return queryService.streamQuery(dataSourceId, sql, database, EXPORT_ROW_LIMIT, new QueryRowHandler() {
                @Override
                public void onColumns(List<ColumnMetadata> columns) throws IOException {
                    if (Thread.currentThread().isInterrupted() || cancelledTaskIds.contains(taskId)) {
                        throw new ExportCancelledException();
                    }
                    if (!columns.isEmpty()) {
                        writer.write(columns.stream().map(column -> escapeCsv(column.name())).collect(Collectors.joining(",")));
                        writer.newLine();
                    }
                }

                @Override
                public void onRow(List<Object> values) throws IOException {
                    if (Thread.currentThread().isInterrupted() || cancelledTaskIds.contains(taskId)) {
                        throw new ExportCancelledException();
                    }
                    List<String> formatted = new ArrayList<>(values.size());
                    for (Object value : values) {
                        formatted.add(escapeCsv(formatCellValue(value)));
                    }
                    writer.write(String.join(",", formatted));
                    writer.newLine();
                }
            });
        }
    }

    private QueryStreamSummary streamXlsxFile(String taskId, Long dataSourceId, String sql, String database, Path filePath) throws IOException {
        try (SXSSFWorkbook workbook = new SXSSFWorkbook(500);
             OutputStream outputStream = Files.newOutputStream(filePath)) {
            try {
                workbook.setCompressTempFiles(true);
                SXSSFSheet sheet = workbook.createSheet("Result");
                int[] rowIndex = {0};

                QueryStreamSummary summary = queryService.streamQuery(
                        dataSourceId,
                        sql,
                        database,
                        EXPORT_ROW_LIMIT,
                        new QueryRowHandler() {
                            @Override
                            public void onColumns(List<ColumnMetadata> columns) {
                                if (Thread.currentThread().isInterrupted() || cancelledTaskIds.contains(taskId)) {
                                    throw new ExportCancelledException();
                                }
                                if (!columns.isEmpty()) {
                                    Row headerRow = sheet.createRow(rowIndex[0]++);
                                    for (int columnIndex = 0; columnIndex < columns.size(); columnIndex++) {
                                        headerRow.createCell(columnIndex).setCellValue(
                                                truncateXlsxCellValue(columns.get(columnIndex).name()));
                                    }
                                }
                            }

                            @Override
                            public void onRow(List<Object> values) {
                                if (Thread.currentThread().isInterrupted() || cancelledTaskIds.contains(taskId)) {
                                    throw new ExportCancelledException();
                                }
                                Row dataRow = sheet.createRow(rowIndex[0]++);
                                for (int columnIndex = 0; columnIndex < values.size(); columnIndex++) {
                                    dataRow.createCell(columnIndex).setCellValue(
                                            truncateXlsxCellValue(formatCellValue(values.get(columnIndex))));
                                }
                            }
                        });

                if (Thread.currentThread().isInterrupted() || cancelledTaskIds.contains(taskId)) {
                    throw new ExportCancelledException();
                }
                workbook.write(outputStream);
                return summary;
            } finally {
                workbook.dispose();
            }
        }
    }

    private String formatCellValue(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof byte[] bytes) {
            return "0x" + HexFormat.of().formatHex(bytes);
        }
        return String.valueOf(value);
    }

    static String truncateXlsxCellValue(String text) {
        if (text.length() <= XLSX_MAX_CELL_LENGTH) {
            return text;
        }
        return text.substring(0, XLSX_MAX_CELL_LENGTH - 3) + "...";
    }

    static String escapeCsv(String value) {
        String safe = neutralizeCsvFormula(value);
        boolean shouldQuote = safe.contains(",") || safe.contains("\n") || safe.contains("\r") || safe.contains("\"");
        String escaped = safe.replace("\"", "\"\"");
        return shouldQuote ? "\"" + escaped + "\"" : escaped;
    }

    static String neutralizeCsvFormula(String value) {
        if (value.isEmpty()) {
            return value;
        }
        char first = value.charAt(0);
        if (first == '=' || first == '@' || first == '\t' || first == '\r' || first == '\n') {
            return "'" + value;
        }
        if ((first == '+' || first == '-') && !NUMERIC_LITERAL_PATTERN.matcher(value).matches()) {
            return "'" + value;
        }
        String trimmed = value.stripLeading();
        if (!trimmed.isEmpty() && trimmed.length() < value.length()) {
            char leadingNonWs = trimmed.charAt(0);
            if (leadingNonWs == '=' || leadingNonWs == '@'
                    || ((leadingNonWs == '+' || leadingNonWs == '-')
                    && !NUMERIC_LITERAL_PATTERN.matcher(trimmed).matches())) {
                return "'" + value;
            }
        }
        return value;
    }

    private String normalizeFormat(String format) {
        if (format == null || format.isBlank()) {
            return "csv";
        }
        return format.toLowerCase();
    }

    @Scheduled(fixedDelay = 300_000)
    void evictExpiredTasks() {
        Instant now = Instant.now();
        tasks.values().removeIf(task -> {
            if (!isExpired(task, now)) {
                return false;
            }
            deleteQuietly(task.filePath());
            return true;
        });
    }

    static boolean isExpired(ExportTask task, Instant now) {
        boolean terminal = task.status() == ExportTaskStatus.SUCCESS || task.status() == ExportTaskStatus.FAILED;
        if (terminal) {
            return task.updatedAt().plus(TASK_TTL).isBefore(now);
        }
        return task.updatedAt().plus(STUCK_TASK_TTL).isBefore(now);
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 临时文件清理失败不影响主流程，交由操作系统临时目录策略兜底
        }
    }

    private ExportTask requireTask(String taskId) {
        Long ownerId = AuthContext.require().id();
        ExportTask task = tasks.get(taskId);
        if (task == null || !Objects.equals(task.ownerId(), ownerId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "导出任务不存在");
        }
        DataSource dataSource = authorizedDataSourceService.requireDataSource(task.dataSourceId(), Permission.QUERY_EXPORT);
        if (!Objects.equals(task.groupId(), dataSource.getGroupId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "数据源所属项目组已变更，请重新导出");
        }
        return task;
    }

    private String buildExportFileName(String sql, String extension, Instant timestamp) {
        String tablePart = extractSafeTableName(sql);
        String timePart = EXPORT_TIME_FORMAT.format(timestamp);
        return tablePart == null
                ? "query-export-" + timePart + "." + extension
                : "query-export-" + tablePart + "-" + timePart + "." + extension;
    }

    private String extractSafeTableName(String sql) {
        if (sql == null || sql.isBlank()) {
            return null;
        }
        Matcher matcher = FIRST_TABLE_PATTERN.matcher(sql);
        if (!matcher.find()) {
            return null;
        }
        String raw = matcher.group(1).replaceAll("[^a-zA-Z0-9_-]", "");
        if (raw.isEmpty()) {
            return null;
        }
        return raw.length() > 32 ? raw.substring(0, 32) : raw;
    }

    private void updateTask(String taskId, java.util.function.UnaryOperator<ExportTask> updater) {
        tasks.compute(taskId, (_id, current) -> current == null ? null : updater.apply(current));
    }

    private QueryExportTaskResponse toResponse(ExportTask task) {
        return new QueryExportTaskResponse(
                task.taskId(),
                task.format(),
                task.status().name(),
                task.fileName(),
                task.exportedRows(),
                task.rowLimit(),
                task.truncated(),
                task.errorMessage(),
                task.createdAt(),
                task.updatedAt());
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
        try {
            executor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        tasks.values().forEach(task -> deleteQuietly(task.filePath()));
        tasks.clear();
        taskHandles.clear();
        cancelledTaskIds.clear();
    }

    private static final class TaskHandle {
        private final AtomicBoolean started;
        private final AtomicBoolean slotReleased;
        private volatile Future<?> future;

        private TaskHandle(AtomicBoolean started, AtomicBoolean slotReleased) {
            this.started = started;
            this.slotReleased = slotReleased;
        }

        private AtomicBoolean started() {
            return started;
        }

        private AtomicBoolean slotReleased() {
            return slotReleased;
        }

        private Future<?> future() {
            return future;
        }

        private void setFuture(Future<?> future) {
            this.future = future;
        }
    }

    private static final class ExportCancelledException extends RuntimeException {
    }

    enum ExportTaskStatus {
        PENDING,
        RUNNING,
        SUCCESS,
        FAILED
    }

    record ExportTask(
            String taskId,
            Long ownerId,
            Long groupId,
            Long dataSourceId,
            String format,
            ExportTaskStatus status,
            Path filePath,
            String fileName,
            Integer rowLimit,
            boolean truncated,
            Integer exportedRows,
            String errorMessage,
            Instant createdAt,
            Instant updatedAt
    ) {
        ExportTask withStatus(ExportTaskStatus nextStatus) {
            return new ExportTask(taskId, ownerId, groupId, dataSourceId, format, nextStatus, filePath, fileName, rowLimit, truncated, exportedRows, errorMessage, createdAt, updatedAt);
        }

        ExportTask withFilePath(Path nextFilePath) {
            return new ExportTask(taskId, ownerId, groupId, dataSourceId, format, status, nextFilePath, fileName, rowLimit, truncated, exportedRows, errorMessage, createdAt, updatedAt);
        }

        ExportTask withFileName(String nextFileName) {
            return new ExportTask(taskId, ownerId, groupId, dataSourceId, format, status, filePath, nextFileName, rowLimit, truncated, exportedRows, errorMessage, createdAt, updatedAt);
        }

        ExportTask withExportedRows(Integer nextExportedRows) {
            return new ExportTask(taskId, ownerId, groupId, dataSourceId, format, status, filePath, fileName, rowLimit, truncated, nextExportedRows, errorMessage, createdAt, updatedAt);
        }

        ExportTask withTruncated(boolean nextTruncated) {
            return new ExportTask(taskId, ownerId, groupId, dataSourceId, format, status, filePath, fileName, rowLimit, nextTruncated, exportedRows, errorMessage, createdAt, updatedAt);
        }

        ExportTask withErrorMessage(String nextErrorMessage) {
            return new ExportTask(taskId, ownerId, groupId, dataSourceId, format, status, filePath, fileName, rowLimit, truncated, exportedRows, nextErrorMessage, createdAt, updatedAt);
        }

        ExportTask withUpdatedAt(Instant nextUpdatedAt) {
            return new ExportTask(taskId, ownerId, groupId, dataSourceId, format, status, filePath, fileName, rowLimit, truncated, exportedRows, errorMessage, createdAt, nextUpdatedAt);
        }
    }
}
