package com.wbdata.offline.service;

import com.wbdata.offline.repo.service.RepoLockManager;

import com.wbdata.offline.config.OfflineProperties;
import com.wbdata.offline.dto.OfflineFlowContentResponse;
import com.wbdata.offline.dto.SaveOfflineFlowRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

@Service
public class OfflineFlowContentService {

    private final OfflineProperties offlineProperties;
    private final RepoLockManager repoLockManager;
    private final OfflineKestraFlowFileService kestraFlowFileService;
    private final OfflineRecentFlowService recentFlowService;
    private final OfflineFlowSecurityValidator securityValidator = new OfflineFlowSecurityValidator(new FlowYamlCodec());
    @Nullable
    private final OfflineFlowIndexService offlineFlowIndexService;
    @Nullable
    private com.wbdata.datasource.service.DataSourceService dataSourceService;
    @Nullable
    private com.wbdata.offline.config.OfflineTransferProperties transferProperties;
    @Nullable
    private com.wbdata.offline.config.OfflineShellProperties shellProperties;

    @Autowired(required = false)
    public void setDataSourceService(@Nullable com.wbdata.datasource.service.DataSourceService dataSourceService) {
        this.dataSourceService = dataSourceService;
    }

    @Autowired(required = false)
    public void setTransferProperties(@Nullable com.wbdata.offline.config.OfflineTransferProperties transferProperties) {
        this.transferProperties = transferProperties;
    }

    @Autowired(required = false)
    public void setShellProperties(@Nullable com.wbdata.offline.config.OfflineShellProperties shellProperties) {
        this.shellProperties = shellProperties;
    }

    public OfflineFlowContentService(OfflineProperties offlineProperties,
                                     RepoLockManager repoLockManager,
                                     OfflineKestraFlowFileService kestraFlowFileService) {
        this(offlineProperties, repoLockManager, kestraFlowFileService, new OfflineRecentFlowService(null), null);
    }

    public OfflineFlowContentService(OfflineProperties offlineProperties,
                                     RepoLockManager repoLockManager,
                                     OfflineKestraFlowFileService kestraFlowFileService,
                                     OfflineRecentFlowService recentFlowService) {
        this(offlineProperties, repoLockManager, kestraFlowFileService, recentFlowService, null);
    }

    @Autowired
    public OfflineFlowContentService(OfflineProperties offlineProperties,
                                     RepoLockManager repoLockManager,
                                     OfflineKestraFlowFileService kestraFlowFileService,
                                     OfflineRecentFlowService recentFlowService,
                                     @Nullable OfflineFlowIndexService offlineFlowIndexService) {
        this.offlineProperties = offlineProperties;
        this.repoLockManager = repoLockManager;
        this.kestraFlowFileService = kestraFlowFileService;
        this.recentFlowService = recentFlowService;
        this.offlineFlowIndexService = offlineFlowIndexService;
    }

    public OfflineFlowContentResponse getFlowContent(Long groupId, String path) {
        return repoLockManager.withBranchReadLock(groupId, () -> getFlowContentUnlocked(groupId, path));
    }

    private OfflineFlowContentResponse getFlowContentUnlocked(Long groupId, String path) {
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        Path flowPath = resolveFlowPath(repoPath, path);
        try {
            return readFlowContent(groupId, path, flowPath);
        } catch (IOException ex) {
            throw new IllegalStateException("读取任务文件失败", ex);
        }
    }

    public OfflineFlowContentResponse saveFlowContent(SaveOfflineFlowRequest request) {
        return repoLockManager.withBranchWriteLock(request.groupId(), () -> saveFlowContentUnlocked(request));
    }

    private OfflineFlowContentResponse saveFlowContentUnlocked(SaveOfflineFlowRequest request) {
        OfflineFlowNameRules.assertRawTaskPathLeaf(request.path());
        Path repoPath = offlineProperties.resolveRepoPath(request.groupId());
        Path flowPath = resolveFlowPath(repoPath, request.path());
        boolean isNewFile = !Files.exists(flowPath);
        OfflineFlowNameRules.assertValidNewTaskLeaf(flowPath);
        boolean shellEnabled = shellProperties == null || shellProperties.isEnabled();
        boolean requireDockerShell = transferProperties != null
                && transferProperties.getRunner() == com.wbdata.offline.config.TransferRunner.DOCKER;
        String restrictedNetwork = transferProperties == null ? null : transferProperties.getDockerNetwork();
        securityValidator.validateForGroup(
                new OfflineFlowSecurityValidator.ValidationContext(
                        request.groupId(), dataSourceService, shellEnabled, requireDockerShell, restrictedNetwork),
                request.content());
        if (isNewFile) {
            String flowId = OfflineFlowNameRules.readTopLevelFlowId(request.content());
            String flowIdError = OfflineFlowNameRules.taskNameErrorMessage(flowId);
            if (flowIdError != null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, flowIdError);
            }
            if (!OfflineFlowNameRules.leafDirectoryName(flowPath).equals(flowId)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, OfflineFlowNameRules.ID_MISMATCH_MESSAGE);
            }
        } else {
            String existingDiskContent;
            try {
                existingDiskContent = Files.readString(flowPath, StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new IllegalStateException("读取已有任务文件失败", ex);
            }
            String existingId = OfflineFlowNameRules.readTopLevelFlowId(existingDiskContent);
            String submittedId = OfflineFlowNameRules.readTopLevelFlowId(request.content());
            if (!java.util.Objects.equals(existingId, submittedId)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, OfflineFlowNameRules.ID_IMMUTABLE_MESSAGE);
            }
            OfflineFlowNameRules.assertSavableFlowDocument(flowPath, request.content(), false);
        }
        try {
            if (!isNewFile) {
                OfflineFlowContentResponse current = readFlowContent(request.groupId(), request.path(), flowPath);
                if (!current.contentHash().equals(request.contentHash())
                        || current.fileUpdatedAt() != request.fileUpdatedAt()) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "检测到文件已被修改，请先加载最新内容");
                }
            }

            Files.createDirectories(flowPath.getParent());
            Files.writeString(flowPath, request.content(), StandardCharsets.UTF_8);
            kestraFlowFileService.syncFlowFile(repoPath, request.path());
            if (offlineFlowIndexService != null) {
                offlineFlowIndexService.onFlowSaved(request.groupId(), request.path(), request.content(), flowPath);
            }
            return readFlowContent(request.groupId(), request.path(), flowPath);
        } catch (IOException ex) {
            throw new IllegalStateException("保存任务文件失败", ex);
        }
    }

    private Path resolveFlowPath(Path repoPath, String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("任务路径不能为空");
        }

        Path relativePath = Path.of(path);
        if (relativePath.isAbsolute()) {
            throw new IllegalArgumentException("任务路径不合法");
        }
        OfflineRepoPaths.assertValidSegments(relativePath);
        Path normalizedRelative = relativePath.normalize();
        if (normalizedRelative.getFileName() == null
                || !"flow.yaml".equals(normalizedRelative.getFileName().toString())) {
            throw new IllegalArgumentException("任务路径不合法");
        }

        Path resolvedPath = repoPath.resolve(normalizedRelative).normalize();
        if (!resolvedPath.startsWith(repoPath)) {
            throw new IllegalArgumentException("任务路径不合法");
        }
        OfflineRepoPaths.assertNoSymlinks(repoPath, resolvedPath);
        OfflineRecentFlowService.assertNotReservedRootPath(repoPath, resolvedPath);
        return resolvedPath;
    }

    private OfflineFlowContentResponse readFlowContent(Long groupId, String path, Path flowPath) throws IOException {
        if (!Files.isRegularFile(flowPath)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "任务文件不存在");
        }

        String content = Files.readString(flowPath, StandardCharsets.UTF_8);
        long fileUpdatedAt = Files.getLastModifiedTime(flowPath).toMillis();
        return new OfflineFlowContentResponse(
                groupId,
                path,
                content,
                sha256Hex(content),
                fileUpdatedAt
        );
    }

    public void deleteFlow(Long groupId, String path) {
        repoLockManager.withBranchWriteLock(groupId, () -> deleteFlowUnlocked(groupId, path));
    }

    private void deleteFlowUnlocked(Long groupId, String path) {
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        Path flowDir = OfflineRepoPaths.resolveFlowDirectory(repoPath, path);
        Path scriptsDir = repoPath.resolve("scripts")
                .resolve(repoPath.resolve("_flows").relativize(flowDir));
        OfflineRepoPaths.assertNoSymlinks(repoPath, scriptsDir);

        try {
            // Delete the flow directory and its hierarchical scripts mirror.
            if (Files.exists(flowDir)) {
                deleteDirectory(flowDir);
            }
            if (Files.exists(scriptsDir)) {
                deleteDirectory(scriptsDir);
            }

            Files.deleteIfExists(kestraFlowFileService.resolveFlowFile(repoPath, path));
            new OfflineFlowTransferAssetCleaner().deleteTransfersForFlow(repoPath, flowDir);
        } catch (IOException ex) {
            throw new IllegalStateException("删除任务失败", ex);
        }
        if (offlineFlowIndexService != null) {
            offlineFlowIndexService.onFlowDeleted(groupId, path);
        }
        recentFlowService.onFlowDeleted(groupId, path);
    }

    public void moveFlow(Long groupId, String path, String newPath) {
        repoLockManager.withBranchWriteLock(groupId, () -> moveFlowUnlocked(groupId, path, newPath));
    }

    private void moveFlowUnlocked(Long groupId, String path, String newPath) {
        Path repoPath = offlineProperties.resolveRepoPath(groupId);
        OfflineFlowNameRules.assertMoveSourcePathRaw(path);
        OfflineFlowNameRules.assertRawTaskPathLeaf(newPath);
        Path flowDir = OfflineRepoPaths.resolveFlowDirectory(repoPath, path);
        Path newFlowDir = OfflineRepoPaths.resolveFlowDirectory(repoPath, newPath);
        try {
            java.util.Set<Path> conflictingMirrors = (offlineFlowIndexService != null
                    && offlineFlowIndexService.isEnabled()
                    && offlineFlowIndexService.isGroupBranchIndexed(groupId))
                    ? OfflineRepoPaths.resolveIndexedConflictingMirrors(
                            repoPath,
                            flowDir,
                            newFlowDir,
                            kestraFlowFileService,
                            flowIds -> offlineFlowIndexService.findFlowPathsByFlowIds(groupId, flowIds))
                    : null;
            OfflineRepoPaths.moveDirectory(repoPath, flowDir, newFlowDir, true, kestraFlowFileService, conflictingMirrors);
        } catch (IOException ex) {
            throw new IllegalStateException("移动任务失败", ex);
        }
        try {
            if (offlineFlowIndexService != null) {
                offlineFlowIndexService.onFlowMoved(groupId, path, newPath, newFlowDir.resolve("flow.yaml"));
            }
        } catch (RuntimeException ex) {
            org.slf4j.LoggerFactory.getLogger(OfflineFlowContentService.class)
                    .warn("任务移动已完成落盘，索引投影失败已交由标脏自愈: groupId={}, newPath={}, reason={}",
                            groupId, newPath, ex.getMessage());
        }
        try {
            recentFlowService.onFlowMoved(groupId, path, newPath);
        } catch (RuntimeException ex) {
            org.slf4j.LoggerFactory.getLogger(OfflineFlowContentService.class)
                    .warn("任务移动已完成落盘，最近访问更新失败: groupId={}, newPath={}, reason={}",
                            groupId, newPath, ex.getMessage());
        }
    }

    private void deleteDirectory(Path dir) throws IOException {
        try (var stream = Files.walk(dir)) {
            var files = stream.sorted((a, b) -> b.compareTo(a)).toList();
            for (Path file : files) {
                Files.delete(file);
            }
        }
    }

    private String sha256Hex(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("计算内容哈希失败", ex);
        }
    }
}
