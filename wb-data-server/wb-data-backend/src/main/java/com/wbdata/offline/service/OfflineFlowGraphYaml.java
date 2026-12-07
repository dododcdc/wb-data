package com.wbdata.offline.service;

import com.wbdata.datasource.entity.DataSource;
import com.wbdata.offline.yaml.KestraDagTask;
import com.wbdata.offline.yaml.KestraDagTaskEntry;
import com.wbdata.offline.yaml.KestraFlowInput;
import com.wbdata.offline.yaml.KestraFlowModel;
import com.wbdata.offline.yaml.KestraNamespaceFiles;
import com.wbdata.offline.yaml.KestraStandardTask;
import com.wbdata.offline.yaml.KestraTaskModel;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 画布图模型（nodes + edges）与 Kestra tasks 强类型 IR 的双向转换，
 * 以及节点引用的 namespace 文件（脚本 / 传输配置）收集。
 * compileGraph 收尾统一重生成依赖闸门，保持「图编译 → 闸门」链式不变量。
 */
final class OfflineFlowGraphYaml {

    static final String RERUN_TASKS_INPUT = "wbdata_rerun_tasks";
    private static final Set<String> RESERVED_TASK_IDS = Set.of("flow_dag", OfflineFlowDependencyYaml.GATE_TASK_ID);

    private static final Pattern READ_CALL_PATTERN =
            Pattern.compile("\\{\\{\\s*read\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)\\s*}}");

    private final FlowYamlCodec yaml;
    private final OfflineFlowDependencyYaml dependencyYaml;
    private final OfflineNodeTaskCompiler nodeTaskCompiler;

    OfflineFlowGraphYaml(FlowYamlCodec yaml,
                         OfflineFlowDependencyYaml dependencyYaml,
                         OfflineNodeTaskCompiler nodeTaskCompiler) {
        this.yaml = yaml;
        this.dependencyYaml = dependencyYaml;
        this.nodeTaskCompiler = nodeTaskCompiler;
    }

    static String buildRerunRunIfExpression(String taskId) {
        String escaped = taskId.replace("\\", "\\\\").replace("'", "\\'");
        return "{{ (inputs." + RERUN_TASKS_INPUT + " ?? '') == '' or ((',' ~ (inputs."
                + RERUN_TASKS_INPUT + " ?? '') ~ ',') contains '," + escaped + ",') }}";
    }

    List<String> collectNamespaceFiles(String source) {
        return collectNamespaceFiles(yaml.parse(source));
    }

    List<String> collectNamespaceFiles(KestraFlowModel flow) {
        Set<String> files = new LinkedHashSet<>();
        collectNamespaceFiles(flow.requireTasks(), files);
        return List.copyOf(files);
    }

    OfflineFlowYamlSupport.FlowDocument parseDocument(String source) {
        return parseDocument(yaml.parse(source));
    }

    OfflineFlowYamlSupport.FlowDocument parseDocument(KestraFlowModel flow) {
        return new OfflineFlowYamlSupport.FlowDocument(
                flow.requireId(),
                flow.requireNamespace(),
                parseStages(flow.requireTasks())
        );
    }

    OfflineFlowYamlSupport.FlowGraph parseGraph(String source) {
        return parseGraph(yaml.parse(source));
    }

    OfflineFlowYamlSupport.FlowGraph parseGraph(KestraFlowModel flow) {
        List<OfflineFlowNode> nodes = new ArrayList<>();
        List<OfflineFlowYamlSupport.FlowEdge> edges = new ArrayList<>();
        parseGraphTasks(flow.requireTasks(), nodes, edges);
        return new OfflineFlowYamlSupport.FlowGraph(
                flow.requireId(),
                flow.requireNamespace(),
                nodes,
                edges
        );
    }

    OfflineFlowInspector.InspectedGraph inspectGraph(String source) {
        return inspectGraph(yaml.parse(source));
    }

    OfflineFlowInspector.InspectedGraph inspectGraph(KestraFlowModel flow) {
        String flowId = flow.requireId();
        String namespace = flow.requireNamespace();
        List<KestraTaskModel> tasks = flow.requireTasks();
        List<OfflineFlowInspector.InspectedNode> nodes = new ArrayList<>();
        List<OfflineFlowInspector.InspectedEdge> edges = new ArrayList<>();
        boolean allLeafTasksHaveRunIf = inspectGraphTasks(tasks, nodes, edges);
        boolean partialRerunSupported = flow.declaresInput(RERUN_TASKS_INPUT)
                && !nodes.isEmpty()
                && allLeafTasksHaveRunIf;
        return new OfflineFlowInspector.InspectedGraph(flowId, namespace, List.copyOf(nodes), List.copyOf(edges),
                partialRerunSupported);
    }

    String unbindSqlDataSources(String source, Set<String> taskIds) {
        if (taskIds == null || taskIds.isEmpty()) {
            return source;
        }
        KestraFlowModel flow = yaml.parse(source);
        unbindSqlDataSourcesInTasks(flow.requireTasks(), taskIds);
        return yaml.dump(flow);
    }

    private void unbindSqlDataSourcesInTasks(List<KestraTaskModel> tasks, Set<String> taskIds) {
        for (int i = 0; i < tasks.size(); i++) {
            KestraTaskModel task = tasks.get(i);
            if (task == null || task.isGateTask()) {
                continue;
            }
            if (task instanceof KestraDagTask dag) {
                if (dag.getDagTasks() != null) {
                    for (KestraDagTaskEntry entry : dag.getDagTasks()) {
                        if (entry != null && entry.getTask() instanceof KestraStandardTask inner) {
                            KestraTaskModel unbound = tryUnbindSingleTaskDataSource(inner, taskIds);
                            if (unbound != null) {
                                entry.setTask(unbound);
                            }
                        }
                    }
                }
            } else if (task instanceof KestraStandardTask std) {
                KestraTaskModel unbound = tryUnbindSingleTaskDataSource(std, taskIds);
                if (unbound != null) {
                    tasks.set(i, unbound);
                }
            }
        }
    }

    private KestraTaskModel tryUnbindSingleTaskDataSource(KestraStandardTask task, Set<String> taskIds) {
        String taskId = task.getId();
        if (taskId == null || !taskIds.contains(taskId)) {
            return null;
        }
        OfflineFlowNode parsed = parseLeafNode(task);
        if ("TRANSFER".equalsIgnoreCase(parsed.kind())) {
            return null;
        }
        OfflineFlowNode unboundNode = new OfflineFlowNode(
                parsed.taskId(),
                parsed.kind(),
                parsed.scriptPath(),
                null,
                parsed.dataSourceType(),
                parsed.transferConfigPath(),
                parsed.hiveConf()
        );
        return nodeTaskCompiler.compile(task, unboundNode, Collections.emptyMap());
    }

    private void parseGraphTasks(List<KestraTaskModel> tasks,
                                 List<OfflineFlowNode> outNodes,
                                 List<OfflineFlowYamlSupport.FlowEdge> outEdges) {
        for (KestraTaskModel task : tasks) {
            if (task == null || task.isGateTask()) {
                // 依赖闸门是基础设施 task，不是画布节点
                continue;
            }
            if (task instanceof KestraDagTask dag) {
                List<KestraDagTaskEntry> entries = dag.getDagTasks();
                if (entries != null) {
                    for (KestraDagTaskEntry entry : entries) {
                        if (entry == null || entry.getTask() == null) {
                            continue;
                        }
                        OfflineFlowNode childNode = parseLeafNode(entry.getTask());
                        outNodes.add(childNode);

                        List<String> dependsOn = entry.getDependsOn();
                        if (dependsOn != null) {
                            for (String predId : dependsOn) {
                                if (predId != null) {
                                    outEdges.add(new OfflineFlowYamlSupport.FlowEdge(predId, childNode.taskId()));
                                }
                            }
                        }
                    }
                }
            } else {
                outNodes.add(parseLeafNode(task));
            }
        }
    }

    String compileGraph(String existingSource,
                        List<OfflineFlowNode> nodes,
                        List<OfflineFlowYamlSupport.FlowEdge> edges,
                        Map<Long, DataSource> dataSourceMap) {
        return compileGraph(existingSource, nodes, edges, dataSourceMap, null);
    }

    String compileGraph(String existingSource,
                        List<OfflineFlowNode> nodes,
                        List<OfflineFlowYamlSupport.FlowEdge> edges,
                        Map<Long, DataSource> dataSourceMap,
                        FlowParameterCompiler.Compilation parameterCompilation) {
        KestraFlowModel flow = yaml.parse(existingSource);
        compileGraph(flow, nodes, edges, dataSourceMap, parameterCompilation);
        return yaml.dump(flow);
    }

    void compileGraph(KestraFlowModel flow,
                      List<OfflineFlowNode> nodes,
                      List<OfflineFlowYamlSupport.FlowEdge> edges,
                      Map<Long, DataSource> dataSourceMap,
                      FlowParameterCompiler.Compilation parameterCompilation) {
        Set<String> nodeIds = new LinkedHashSet<>();
        for (OfflineFlowNode n : nodes) {
            if (n == null || n.taskId() == null || n.taskId().isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "节点 ID 不能为空");
            }
            if (RESERVED_TASK_IDS.contains(n.taskId())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "节点 ID 不能使用系统保留名: " + n.taskId());
            }
            if (!nodeIds.add(n.taskId())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "节点 ID 重复: " + n.taskId());
            }
        }
        for (OfflineFlowYamlSupport.FlowEdge e : edges) {
            if (e == null || e.source() == null || e.target() == null
                    || !nodeIds.contains(e.source()) || !nodeIds.contains(e.target())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "连线引用了不存在的节点");
            }
        }
        if (!isAcyclicGraph(nodes, edges)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "DAG 中存在环，请修正连线");
        }

        applyCompiledInputs(flow, parameterCompilation, !nodes.isEmpty());

        Map<String, Set<String>> successors = new LinkedHashMap<>();
        Map<String, Set<String>> predecessors = new LinkedHashMap<>();
        for (OfflineFlowNode n : nodes) {
            successors.put(n.taskId(), new LinkedHashSet<>());
            predecessors.put(n.taskId(), new LinkedHashSet<>());
        }
        for (OfflineFlowYamlSupport.FlowEdge e : edges) {
            successors.get(e.source()).add(e.target());
            predecessors.get(e.target()).add(e.source());
        }

        // Topological sort (Kahn's algorithm)
        List<String> sorted = new ArrayList<>();
        Map<String, Integer> inDegree = new LinkedHashMap<>();
        for (OfflineFlowNode n : nodes) {
            inDegree.put(n.taskId(), predecessors.get(n.taskId()).size());
        }
        Queue<String> queue = new ArrayDeque<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                queue.add(entry.getKey());
            }
        }
        while (!queue.isEmpty()) {
            String current = queue.poll();
            sorted.add(current);
            for (String succ : successors.get(current)) {
                int newDeg = inDegree.get(succ) - 1;
                inDegree.put(succ, newDeg);
                if (newDeg == 0) {
                    queue.add(succ);
                }
            }
        }

        Map<String, KestraStandardTask> existingTaskMap = buildExistingTaskMap(flow.requireTasks());
        List<KestraDagTaskEntry> childTasks = new ArrayList<>();
        for (String taskId : sorted) {
            KestraStandardTask taskDef = compileNodeTask(
                    existingTaskMap, taskId, nodes, dataSourceMap, parameterCompilation);
            taskDef.setRunIf(buildRerunRunIfExpression(taskId));

            Set<String> preds = predecessors.get(taskId);
            List<String> dependsOn = preds != null && !preds.isEmpty() ? new ArrayList<>(preds) : null;
            childTasks.add(new KestraDagTaskEntry(taskDef, dependsOn));
        }

        flow.setTasks(List.of(KestraDagTask.create("flow_dag", childTasks)));
        dependencyYaml.applyDependencyGate(flow);
    }

    private Map<String, KestraStandardTask> buildExistingTaskMap(List<KestraTaskModel> tasks) {
        Map<String, KestraStandardTask> result = new LinkedHashMap<>();
        for (KestraTaskModel task : tasks) {
            if (task == null) {
                continue;
            }
            if (task instanceof KestraDagTask dag) {
                if (dag.getDagTasks() != null) {
                    List<KestraTaskModel> unwrapped = new ArrayList<>();
                    for (KestraDagTaskEntry entry : dag.getDagTasks()) {
                        if (entry != null && entry.getTask() != null) {
                            unwrapped.add(entry.getTask());
                        }
                    }
                    result.putAll(buildExistingTaskMap(unwrapped));
                }
            } else if (task instanceof KestraStandardTask std && std.getId() != null && !std.getId().isBlank()) {
                result.put(std.getId(), std);
            }
        }
        return result;
    }

    private KestraStandardTask compileNodeTask(Map<String, KestraStandardTask> existingTaskMap,
                                               String taskId,
                                               List<OfflineFlowNode> nodes,
                                               Map<Long, DataSource> dataSourceMap,
                                               FlowParameterCompiler.Compilation parameterCompilation) {
        KestraStandardTask existing = existingTaskMap.get(taskId);
        OfflineFlowNode nodeInfo = nodes.stream()
                .filter(n -> n.taskId().equals(taskId))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "未知节点: " + taskId));
        if (parameterCompilation == null) {
            return nodeTaskCompiler.compile(existing, nodeInfo, dataSourceMap);
        }
        return nodeTaskCompiler.compile(
                existing,
                nodeInfo,
                dataSourceMap,
                parameterCompilation.parametersForTask(taskId),
                true
        );
    }

    private String readSqlReadPath(KestraTaskModel task) {
        if (!(task instanceof KestraStandardTask std)) {
            return null;
        }
        String sql = std.getSql();
        if (sql == null || sql.isBlank()) {
            return null;
        }
        Matcher matcher = READ_CALL_PATTERN.matcher(sql);
        if (matcher.find()) {
            return matcher.group(1);
        }
        return null;
    }

    boolean isAcyclicGraph(List<OfflineFlowNode> nodes, List<OfflineFlowYamlSupport.FlowEdge> edges) {
        if (nodes == null) {
            return false;
        }
        Map<String, Set<String>> adj = new LinkedHashMap<>();
        for (OfflineFlowNode n : nodes) {
            if (n == null || n.taskId() == null || n.taskId().isBlank() || adj.containsKey(n.taskId())) {
                return false;
            }
            adj.put(n.taskId(), new LinkedHashSet<>());
        }
        if (edges != null) {
            for (OfflineFlowYamlSupport.FlowEdge e : edges) {
                if (e == null || !adj.containsKey(e.source()) || !adj.containsKey(e.target())) {
                    return false;
                }
                adj.get(e.source()).add(e.target());
            }
        }

        Set<String> visited = new LinkedHashSet<>();
        Set<String> onStack = new LinkedHashSet<>();

        for (OfflineFlowNode n : nodes) {
            if (!visited.contains(n.taskId())) {
                if (hasCycleDfs(n.taskId(), adj, visited, onStack)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean hasCycleDfs(String node,
                                Map<String, Set<String>> adj,
                                Set<String> visited,
                                Set<String> onStack) {
        visited.add(node);
        onStack.add(node);
        for (String neighbor : adj.getOrDefault(node, Set.of())) {
            if (!visited.contains(neighbor)) {
                if (hasCycleDfs(neighbor, adj, visited, onStack)) {
                    return true;
                }
            } else if (onStack.contains(neighbor)) {
                return true;
            }
        }
        onStack.remove(node);
        return false;
    }

    private void collectNamespaceFiles(List<KestraTaskModel> tasks, Set<String> files) {
        for (KestraTaskModel task : tasks) {
            if (task == null) {
                continue;
            }
            files.addAll(readNamespaceIncludePathsFromTask(task));
            if (task instanceof KestraDagTask dag && dag.getDagTasks() != null) {
                List<KestraTaskModel> unwrapped = new ArrayList<>();
                for (KestraDagTaskEntry entry : dag.getDagTasks()) {
                    if (entry != null && entry.getTask() != null) {
                        unwrapped.add(entry.getTask());
                    }
                }
                collectNamespaceFiles(unwrapped, files);
            } else if (task instanceof KestraStandardTask std && std.getChildTasks() != null) {
                collectNamespaceFiles(std.getChildTasks(), files);
            }
        }
    }

    private List<OfflineFlowYamlSupport.FlowStage> parseStages(List<KestraTaskModel> tasks) {
        List<OfflineFlowYamlSupport.FlowStage> stages = new ArrayList<>();
        for (KestraTaskModel task : tasks) {
            if (task == null || task.isGateTask()) {
                // 依赖闸门是基础设施 task，不是画布节点
                continue;
            }
            if (task instanceof KestraDagTask dag) {
                List<KestraDagTaskEntry> entries = dag.getDagTasks();
                if (entries != null && !entries.isEmpty()) {
                    List<OfflineFlowNode> unwrappedNodes = new ArrayList<>();
                    for (KestraDagTaskEntry entry : entries) {
                        if (entry != null && entry.getTask() != null) {
                            unwrappedNodes.add(parseLeafNode(entry.getTask()));
                        }
                    }
                    stages.add(new OfflineFlowYamlSupport.FlowStage(
                            "main_stage",
                            false,
                            unwrappedNodes
                    ));
                }
            } else {
                stages.add(new OfflineFlowYamlSupport.FlowStage(
                        task.requireId(), false, List.of(parseLeafNode(task))));
            }
        }
        return stages;
    }

    private OfflineFlowNode parseLeafNode(KestraTaskModel task) {
        NodeDescriptor descriptor = parseTaskDescriptor(task, true);
        return new OfflineFlowNode(
                descriptor.taskId(),
                descriptor.kind(),
                descriptor.scriptPath(),
                descriptor.dataSourceId(),
                descriptor.dataSourceType(),
                descriptor.transferConfigPath()
        );
    }

    private OfflineFlowInspector.InspectedNode parseInspectedNode(KestraTaskModel task) {
        NodeDescriptor descriptor = parseTaskDescriptor(task, false);
        return new OfflineFlowInspector.InspectedNode(
                descriptor.taskId(),
                descriptor.kind(),
                descriptor.dataSourceType(),
                descriptor.scriptPath(),
                descriptor.dataSourceId(),
                descriptor.transferConfigPath()
        );
    }

    private NodeDescriptor parseTaskDescriptor(KestraTaskModel task, boolean requireScriptPath) {
        String taskId = task.requireId();
        OfflineTaskMetadataCodec.ParsedTaskMetadata metadata = OfflineTaskMetadataCodec.parse(
                blankToNull(task.getDescription())
        );
        Long dataSourceId = metadata.dataSourceId();
        String dataSourceType = metadata.dataSourceType();
        String nodeKind = metadata.nodeKind();
        String scriptPath = "TRANSFER".equalsIgnoreCase(nodeKind)
                ? null
                : (requireScriptPath ? readScriptPath(task) : readOptionalScriptPath(task));

        // Backward compatibility for older YAML that stored datasource metadata on labels.
        if (dataSourceId == null && task instanceof KestraStandardTask std && std.getLabels() != null) {
            Object dsIdObj = std.getLabels().get("wbdataDataSourceId");
            if (dsIdObj != null) {
                try {
                    dataSourceId = Long.parseLong(dsIdObj.toString());
                } catch (NumberFormatException ignored) {
                    // ignore malformed historical metadata
                }
            }
        }

        String typeAttr = blankToNull(task.getType());
        if (typeAttr != null && (dataSourceType == null || dataSourceType.isBlank())) {
            if (OfflineNodeTaskCompiler.isJdbcQueryTaskType(typeAttr)) {
                String prefix = typeAttr.startsWith(OfflineNodeTaskCompiler.WB_DATA_JDBC_TASK_PREFIX)
                        ? OfflineNodeTaskCompiler.WB_DATA_JDBC_TASK_PREFIX
                        : OfflineNodeTaskCompiler.KESTRA_JDBC_TASK_PREFIX;
                dataSourceType = typeAttr.substring(prefix.length()).split("\\.")[0].toUpperCase();
                if ("GENERIC".equals(dataSourceType)) {
                    dataSourceType = "HIVE";
                }
            } else if (OfflineNodeTaskCompiler.HIVE_QUERY_TASK_TYPE.equals(typeAttr)) {
                dataSourceType = "HIVE";
            }
        }

        if (nodeKind == null || nodeKind.isBlank()) {
            if ((scriptPath != null && scriptPath.endsWith(".hql"))
                    || ("HIVE".equalsIgnoreCase(dataSourceType)
                    && (OfflineNodeTaskCompiler.SHELL_COMMANDS_TASK_TYPE.equals(typeAttr)
                    || OfflineNodeTaskCompiler.HIVE_QUERY_TASK_TYPE.equals(typeAttr)))) {
                nodeKind = "HIVE_SQL";
            } else if ((scriptPath != null && scriptPath.endsWith(".sql"))
                    || OfflineNodeTaskCompiler.isJdbcQueryTaskType(typeAttr)) {
                nodeKind = "SQL";
            } else {
                nodeKind = "SHELL";
            }
        }
        nodeKind = OfflineFlowNodeKinds.canonicalize(nodeKind, dataSourceType);

        return new NodeDescriptor(
                taskId,
                nodeKind,
                scriptPath,
                dataSourceId,
                dataSourceType,
                metadata.transferConfigPath()
        );
    }

    private record NodeDescriptor(
            String taskId,
            String kind,
            String scriptPath,
            Long dataSourceId,
            String dataSourceType,
            String transferConfigPath
    ) {
    }

    private void applyCompiledInputs(KestraFlowModel flow,
                                     FlowParameterCompiler.Compilation parameterCompilation,
                                     boolean includeRerunTasksInput) {
        List<KestraFlowInput> inputs = new ArrayList<>();
        if (parameterCompilation != null) {
            for (Map<String, Object> input : parameterCompilation.inputs()) {
                if (input != null && !RERUN_TASKS_INPUT.equals(input.get("id"))) {
                    inputs.add(KestraFlowInput.fromMap(input));
                }
            }
        } else if (flow.getInputs() != null) {
            for (KestraFlowInput input : flow.getInputs()) {
                if (input != null && !RERUN_TASKS_INPUT.equals(input.getId())) {
                    inputs.add(input);
                }
            }
        }
        if (includeRerunTasksInput) {
            inputs.add(KestraFlowInput.optionalString(RERUN_TASKS_INPUT));
        }
        flow.setInputs(inputs.isEmpty() ? null : inputs);
    }

    private boolean inspectGraphTasks(List<KestraTaskModel> tasks,
                                      List<OfflineFlowInspector.InspectedNode> outNodes,
                                      List<OfflineFlowInspector.InspectedEdge> outEdges) {
        boolean allLeafTasksHaveRunIf = true;
        for (KestraTaskModel task : tasks) {
            if (task == null || task.isGateTask()) {
                continue;
            }
            if (task instanceof KestraDagTask dag) {
                if (dag.getDagTasks() != null) {
                    for (KestraDagTaskEntry entry : dag.getDagTasks()) {
                        if (entry == null || entry.getTask() == null) {
                            continue;
                        }
                        KestraTaskModel actualTask = entry.getTask();
                        OfflineFlowInspector.InspectedNode node = parseInspectedNode(actualTask);
                        outNodes.add(node);
                        allLeafTasksHaveRunIf &= hasRerunRunIf(actualTask);

                        List<String> dependsOn = entry.getDependsOn();
                        if (dependsOn != null) {
                            for (String predId : dependsOn) {
                                if (predId != null) {
                                    outEdges.add(new OfflineFlowInspector.InspectedEdge(predId, node.taskId()));
                                }
                            }
                        }
                    }
                }
            } else {
                outNodes.add(parseInspectedNode(task));
                allLeafTasksHaveRunIf &= hasRerunRunIf(task);
            }
        }
        return allLeafTasksHaveRunIf;
    }

    private String readOptionalScriptPath(KestraTaskModel task) {
        List<String> includePaths = readNamespaceIncludePathsFromTask(task);
        return includePaths.isEmpty() ? null : includePaths.getFirst();
    }

    private boolean hasRerunRunIf(KestraTaskModel task) {
        String runIf = blankToNull(task.getRunIf());
        return runIf != null && runIf.contains(RERUN_TASKS_INPUT);
    }

    private String readScriptPath(KestraTaskModel task) {
        List<String> includePaths = readNamespaceIncludePathsFromTask(task);
        if (includePaths.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前仅支持带脚本文件的 SQL / HiveSQL / Shell 节点");
        }
        return includePaths.getFirst();
    }

    private List<String> readNamespaceIncludePathsFromTask(KestraTaskModel task) {
        if (!(task instanceof KestraStandardTask std)) {
            return List.of();
        }
        LinkedHashSet<String> paths = new LinkedHashSet<>();

        KestraNamespaceFiles namespaceFiles = std.getNamespaceFiles();
        if (namespaceFiles != null && namespaceFiles.getInclude() != null) {
            for (String scriptPath : namespaceFiles.getInclude()) {
                if (scriptPath != null && !scriptPath.isBlank()) {
                    paths.add(scriptPath);
                }
            }
        }

        String sqlPath = readSqlReadPath(std);
        if (sqlPath != null) {
            paths.add(sqlPath);
        }

        String hiveScriptPath = blankToNull(std.getScriptPath());
        if (hiveScriptPath != null) {
            paths.add(hiveScriptPath);
        }

        return List.copyOf(paths);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
