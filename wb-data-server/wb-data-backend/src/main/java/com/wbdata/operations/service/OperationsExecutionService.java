package com.wbdata.operations.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.datasource.mapper.DataSourceMapper;
import com.wbdata.git.service.GitSyncConfigService;
import com.wbdata.group.service.GroupOwnerService;
import com.wbdata.offline.execution.dto.ExecutionLogEntry;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.parameter.service.ExecutionParameterSnapshotRegistry;
import com.wbdata.offline.repo.service.GitCommandService;
import com.wbdata.offline.service.OfflineFlowIndexService;
import com.wbdata.operations.dto.OperationsExecutionDetailResponse;
import com.wbdata.operations.dto.OperationsExecutionListResponse;
import com.wbdata.operations.dto.OperationsExecutionNodeSnapshotResponse;
import com.wbdata.operations.dto.OperationsExecutionQuery;
import com.wbdata.operations.dto.OperationsExecutionRerunContextResponse;
import com.wbdata.operations.dto.OperationsExecutionRerunResponse;
import com.wbdata.operations.mapper.WbOperationExecutionActionMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

@Service
public class OperationsExecutionService {

    private final OperationsExecutionContext context;
    private final OperationsExecutionSearchSupport searchSupport;
    private final OperationsExecutionDetailAssembler detailAssembler;
    private final OperationsExecutionCommandSupport commandSupport;

    public OperationsExecutionService(GitSyncConfigService gitSyncConfigService,
                                      KestraClient kestraClient,
                                      WbOperationExecutionActionMapper actionMapper,
                                      ExecutionParameterSnapshotRegistry parameterSnapshotRegistry) {
        this.context = new OperationsExecutionContext(
                gitSyncConfigService,
                kestraClient,
                actionMapper,
                parameterSnapshotRegistry
        );
        this.searchSupport = new OperationsExecutionSearchSupport(context);
        this.detailAssembler = new OperationsExecutionDetailAssembler(context);
        this.commandSupport = new OperationsExecutionCommandSupport(context);
    }

    @Autowired(required = false)
    public void setOfflineFlowIndexService(@Nullable OfflineFlowIndexService offlineFlowIndexService) {
        context.setOfflineFlowIndexService(offlineFlowIndexService);
    }

    @Autowired(required = false)
    public void setGroupOwnerService(@Nullable GroupOwnerService groupOwnerService) {
        context.setGroupOwnerService(groupOwnerService);
    }

    @Autowired(required = false)
    public void setGitCommandService(@Nullable GitCommandService gitCommandService) {
        context.setGitCommandService(gitCommandService);
    }

    @Autowired(required = false)
    public void setDataSourceMapper(@Nullable DataSourceMapper dataSourceMapper) {
        context.setDataSourceMapper(dataSourceMapper);
    }

    @Autowired(required = false)
    public void setObjectMapper(@Nullable ObjectMapper objectMapper) {
        context.setObjectMapper(objectMapper);
    }

    public OperationsExecutionListResponse listExecutions(Long groupId, OperationsExecutionQuery query) {
        return searchSupport.listExecutions(groupId, query);
    }

    public record ExecutionSample(
            String flowId,
            String status,
            Instant startDate,
            Long durationMs
    ) {
    }

    public record DashboardExecutionWindow(
            List<String> syncedBranches,
            boolean branchSynced,
            int activeCount,
            List<ExecutionSample> samples
    ) {
    }

    public DashboardExecutionWindow listExecutionWindowForDashboard(Long groupId,
                                                                    @Nullable String requestedBranch,
                                                                    Instant from,
                                                                    Instant to,
                                                                    int maxRecords) {
        return searchSupport.listExecutionWindowForDashboard(groupId, requestedBranch, from, to, maxRecords);
    }

    public OperationsExecutionDetailResponse getExecution(Long groupId, String executionId) {
        return detailAssembler.getExecution(groupId, executionId);
    }

    public List<ExecutionLogEntry> getLogs(Long groupId, String executionId, String taskId) {
        return detailAssembler.getLogs(groupId, executionId, taskId);
    }

    public OperationsExecutionRerunContextResponse getRerunContext(Long groupId, String executionId) {
        return detailAssembler.getRerunContext(groupId, executionId);
    }

    public OperationsExecutionNodeSnapshotResponse getNodeSnapshot(Long groupId, String executionId, String taskId) {
        return detailAssembler.getNodeSnapshot(groupId, executionId, taskId);
    }

    public OperationsExecutionRerunResponse rerunExecution(Long groupId,
                                                            Long requestedBy,
                                                            String executionId,
                                                            boolean reuseManualOverrides) {
        return commandSupport.rerunExecution(groupId, requestedBy, executionId, reuseManualOverrides);
    }

    public OperationsExecutionRerunResponse rerunExecution(Long groupId,
                                                            Long requestedBy,
                                                            String executionId,
                                                            boolean reuseManualOverrides,
                                                            List<String> selectedTaskIds) {
        return commandSupport.rerunExecution(groupId, requestedBy, executionId, reuseManualOverrides, selectedTaskIds);
    }

    public void stopExecution(Long groupId, Long requestedBy, String executionId) {
        commandSupport.stopExecution(groupId, requestedBy, executionId);
    }

    public void markExecutionSuccess(Long groupId, Long requestedBy, String operatorName, String executionId) {
        commandSupport.markExecutionSuccess(groupId, requestedBy, operatorName, executionId);
    }
}
