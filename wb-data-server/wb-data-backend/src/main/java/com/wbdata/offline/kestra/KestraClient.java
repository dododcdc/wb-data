package com.wbdata.offline.kestra;

public interface KestraClient {

    void upsertFlow(String source);

    void deleteFlow(String namespace, String flowId);

    java.util.List<String> validateFlow(String source);

    void upsertNamespaceFile(String namespace, String path, String content);

    default void putNamespaceKv(String namespace, String key, String value) {
    }

    default String getNamespaceKv(String namespace, String key) {
        return null;
    }

    default void deleteNamespaceKv(String namespace, String key) {
    }

    default java.util.List<String> listNamespaceFlowIds(String namespace) {
        return null;
    }

    default void deleteFlowsBatch(String namespace, java.util.Collection<String> flowIds) {
        if (flowIds == null || flowIds.isEmpty()) {
            return;
        }
        for (String flowId : flowIds) {
            if (flowId != null && !flowId.isBlank()) {
                deleteFlow(namespace, flowId);
            }
        }
    }

    default KestraExecutionSnapshot createExecution(String namespace, String flowId) {
        return createExecution(namespace, flowId, java.util.Map.of());
    }

    default KestraExecutionSnapshot createExecution(String namespace,
                                                     String flowId,
                                                     java.util.Map<String, String> inputs) {
        return createExecution(namespace, flowId, inputs, java.util.Map.of());
    }

    KestraExecutionSnapshot createExecution(String namespace,
                                             String flowId,
                                             java.util.Map<String, String> inputs,
                                             java.util.Map<String, String> labels);

    java.util.List<KestraExecutionSnapshot> searchExecutions(java.util.Map<String, String> filters);

    default KestraExecutionPage searchExecutionsPage(java.util.Map<String, String> filters,
                                                     int page,
                                                     int size,
                                                     String sort) {
        throw new UnsupportedOperationException("searchExecutionsPage not implemented");
    }

    String getFlowSource(String namespace, String flowId);

    default String getFlowSource(String namespace, String flowId, Integer revision) {
        return getFlowSource(namespace, flowId);
    }

    default String getNamespaceFile(String namespace, String path) {
        return null;
    }

    default java.util.Map<String, String> exportNamespaceFlowSources(String namespace) {
        throw new UnsupportedOperationException("exportNamespaceFlowSources not implemented");
    }

    KestraExecutionSnapshot getExecution(String executionId);

    default java.util.Map<String, String> getExecutionOutputs(String executionId) {
        return java.util.Map.of();
    }

    static java.util.Map<String, String> resolveExecutionOutputs(KestraClient client, KestraExecutionSnapshot execution) {
        if (execution == null) {
            return java.util.Map.of();
        }
        if (execution.outputs() != null && !execution.outputs().isEmpty()) {
            return execution.outputs();
        }
        if (client == null || execution.id() == null || execution.id().isBlank()) {
            return java.util.Map.of();
        }
        java.util.Map<String, String> fetched = client.getExecutionOutputs(execution.id());
        return fetched == null ? java.util.Map.of() : fetched;
    }

    java.util.List<KestraLogEntry> getLogs(String executionId, String taskId);

    void killExecution(String executionId);

    default void setExecutionLabels(String executionId, java.util.Map<String, String> labels) {
        throw new UnsupportedOperationException("setExecutionLabels not implemented");
    }

    default void changeExecutionStatus(String executionId, String status) {
        throw new UnsupportedOperationException("changeExecutionStatus not implemented");
    }

    boolean supportsTaskType(String taskType);
}
