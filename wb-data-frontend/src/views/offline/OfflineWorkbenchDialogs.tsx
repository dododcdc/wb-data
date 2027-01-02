import { Suspense, lazy, type Dispatch, type SetStateAction } from 'react';
import type { OfflineFlowDependencySettings, OfflineRepoTreeResponse } from '../../api/offline';
import { SaveConflictDialog } from './draft/SaveConflictDialog';
import { OfflineCommitDialogs } from './repo/OfflineCommitDialogs';
import { OfflineFlowPushDialog } from './repo/OfflineFlowPushDialog';
import { OfflineRepositoryDialogs } from './repo/OfflineRepositoryDialogs';
import { OfflineTreeActionDialogs } from './repo/OfflineTreeActionDialogs';
import { flowApiPathToTreePath } from './repo/repoTreePaths';
import type { useOfflinePublishWorkflow } from './repo/useOfflinePublishWorkflow';
import type { useOfflineRepositoryWorkflow } from './repo/useOfflineRepositoryWorkflow';
import type { useOfflineTreeMutations } from './repo/useOfflineTreeMutations';
import type { TransferConfig } from './transfer/transferTypes';
import type { TransferNodeDraftState } from './transfer/TransferNodeDialog';
import type { useOfflineWorkbenchSession } from './useOfflineWorkbenchSession';
import { OfflineRollbackConfirmDialog } from './version/OfflineRollbackConfirmDialog';
import type { useOfflineOnlineMode } from './version/useOfflineOnlineMode';
import type { useOfflineVersionWorkflow } from './version/useOfflineVersionWorkflow';

const NodeEditorDialog = lazy(() =>
    import('./editor/NodeEditorDialog').then((m) => ({ default: m.NodeEditorDialog })),
);
const ExecutionTimeContextDialog = lazy(() =>
    import('./execution/ExecutionTimeContextDialog').then((m) => ({ default: m.ExecutionTimeContextDialog })),
);
const OfflineExecutionDialog = lazy(() =>
    import('./execution/OfflineExecutionDialog').then((m) => ({ default: m.OfflineExecutionDialog })),
);
const DependencyAwareScheduleDialog = lazy(() =>
    import('./schedule/DependencyAwareScheduleDialog').then((m) => ({ default: m.DependencyAwareScheduleDialog })),
);
const DependencyDialog = lazy(() =>
    import('./schedule/DependencyDialog').then((m) => ({ default: m.DependencyDialog })),
);
const FlowParameterDialog = lazy(() =>
    import('./schedule/FlowParameterDialog').then((m) => ({ default: m.FlowParameterDialog })),
);
const OfflineOnlineInspectionDialogs = lazy(() =>
    import('./version/OfflineOnlineInspectionDialogs').then((m) => ({ default: m.OfflineOnlineInspectionDialogs })),
);
const OfflineVersionCompareDialog = lazy(() =>
    import('./version/OfflineVersionCompareDialog').then((m) => ({ default: m.OfflineVersionCompareDialog })),
);
const OfflineVersionHistoryDrawer = lazy(() =>
    import('./version/OfflineVersionHistoryDrawer').then((m) => ({ default: m.OfflineVersionHistoryDrawer })),
);

type WorkbenchSessionState = ReturnType<typeof useOfflineWorkbenchSession>;
type RepositoryWorkflowState = ReturnType<typeof useOfflineRepositoryWorkflow>;
type TreeMutationsState = ReturnType<typeof useOfflineTreeMutations>;
type PublishWorkflowState = ReturnType<typeof useOfflinePublishWorkflow>;
type VersionWorkflowState = ReturnType<typeof useOfflineVersionWorkflow>;
type OnlineModeState = ReturnType<typeof useOfflineOnlineMode>;

interface OfflineWorkbenchDialogsProps {
    groupId: number | null;
    repoTree: OfflineRepoTreeResponse | null;
    currentUserId: number | null;
    canWrite: boolean;
    canManageOthersOwnership: boolean;
    onOpenTransferFlowOwner: (flowPath: string, name: string) => void;
    defaultTimezone: string;
    dependencyDialogOpen: boolean;
    parameterDialogOpen: boolean;
    session: WorkbenchSessionState;
    repositoryWorkflow: RepositoryWorkflowState;
    treeMutations: TreeMutationsState;
    publishWorkflow: PublishWorkflowState;
    versionWorkflow: VersionWorkflowState;
    onlineMode: OnlineModeState;
    onDependencyDialogOpenChange: (open: boolean) => void;
    onStageDependencyConfig: (config: OfflineFlowDependencySettings) => void;
    onParameterDialogOpenChange: Dispatch<SetStateAction<boolean>>;
    onNodeEditorTempSave: (
        content: string,
        dataSourceId?: number,
        dataSourceType?: string,
        hiveConf?: Record<string, string>,
    ) => void;
    onTransferNodeDraftChange: (transferDraft: TransferConfig, state: TransferNodeDraftState) => void;
    onCreateBranch?: (name: string, baseBranch: string) => Promise<boolean> | boolean;
}

export function OfflineWorkbenchDialogs({
    groupId,
    repoTree,
    currentUserId,
    canWrite,
    canManageOthersOwnership,
    onOpenTransferFlowOwner,
    defaultTimezone,
    dependencyDialogOpen,
    parameterDialogOpen,
    session,
    repositoryWorkflow,
    treeMutations,
    publishWorkflow,
    versionWorkflow,
    onlineMode,
    onDependencyDialogOpenChange,
    onStageDependencyConfig,
    onParameterDialogOpenChange,
    onNodeEditorTempSave,
    onTransferNodeDraftChange,
    onCreateBranch,
}: OfflineWorkbenchDialogsProps) {
    const { flowEditing, flowExecutionAndSchedule } = session;
    const { activeFlowPath, flowDocument, draftSession, isDirty, flowCommitDirty } = flowEditing;
    const { repoStatus, remoteStatus, branchLabel } = repositoryWorkflow;

    return (
        <>
            <SaveConflictDialog
                open={!!flowEditing.saveConflictState && !flowEditing.saveConflictState.deferred && !treeMutations.renameFlowDialogOpen}
                pending={flowEditing.isSaveConflictPending}
                onOpenChange={(open) => {
                    if (!open) flowEditing.closeSaveConflict();
                }}
                onOverwrite={() => void flowEditing.overwriteSaveConflict()}
                onDiscardAndReload={() => void flowEditing.discardSaveConflict()}
            />

            <Suspense fallback={null}>
                {flowExecutionAndSchedule.executionDialogOpen ? (
                    <OfflineExecutionDialog
                        open={flowExecutionAndSchedule.executionDialogOpen}
                        taskName={activeFlowPath ? flowApiPathToTreePath(activeFlowPath) : null}
                        executions={flowExecutionAndSchedule.executions}
                        loading={flowExecutionAndSchedule.executionsLoading}
                        listError={flowExecutionAndSchedule.executionsError}
                        detail={flowExecutionAndSchedule.executionDetail}
                        detailLoading={flowExecutionAndSchedule.executionDetailLoading}
                        detailError={flowExecutionAndSchedule.executionDetailError}
                        activeExecutionId={flowExecutionAndSchedule.activeExecutionId}
                        actionPending={flowExecutionAndSchedule.executionActionPending}
                        requestedByFilter={flowExecutionAndSchedule.executionRequestedByFilter}
                        currentUserId={currentUserId}
                        onOpenChange={(open) => flowExecutionAndSchedule.setExecutionDialogOpen(open)}
                        onRefresh={() => void flowExecutionAndSchedule.refreshExecutions(flowExecutionAndSchedule.activeExecutionId)}
                        onSelectExecution={(executionId) => void flowExecutionAndSchedule.loadExecutionDetail(executionId)}
                        onRetryDetail={flowExecutionAndSchedule.activeExecutionId
                            ? () => void flowExecutionAndSchedule.loadExecutionDetail(flowExecutionAndSchedule.activeExecutionId!)
                            : undefined}
                        onStopAll={() => void flowExecutionAndSchedule.stopAllExecutions()}
                        onRequestedByFilterChange={(requestedBy) => {
                            flowExecutionAndSchedule.setExecutionRequestedByFilter(requestedBy);
                        }}
                    />
                ) : null}

                {flowExecutionAndSchedule.executionContextDialogOpen ? (
                    <ExecutionTimeContextDialog
                        open={flowExecutionAndSchedule.executionContextDialogOpen}
                        timezone={
                            flowExecutionAndSchedule.executionTimeRequirement.timezone
                            || flowDocument?.runtimeTimezone
                            || flowDocument?.schedule?.timezone
                            || defaultTimezone
                        }
                        parameterKeys={flowExecutionAndSchedule.executionTimeRequirement.parameterKeys}
                        definitions={flowDocument?.parameterBinding?.definitions}
                        plannedTime={flowExecutionAndSchedule.plannedTime}
                        parameterOverrides={flowExecutionAndSchedule.parameterOverrides}
                        envCode={flowExecutionAndSchedule.executionEnvCode}
                        environments={flowExecutionAndSchedule.environments}
                        pending={flowExecutionAndSchedule.executionSubmitting}
                        onOpenChange={flowExecutionAndSchedule.setExecutionContextDialogOpen}
                        onPlannedTimeChange={flowExecutionAndSchedule.setPlannedTime}
                        onParameterOverridesChange={flowExecutionAndSchedule.setParameterOverrides}
                        onEnvCodeChange={flowExecutionAndSchedule.setExecutionEnvCode}
                        onConfirm={() => void flowExecutionAndSchedule.confirmExecution()}
                    />
                ) : null}

                {onlineMode.canvasMode === 'dev' && flowExecutionAndSchedule.scheduleDialogOpen ? (
                    <DependencyAwareScheduleDialog
                        groupId={groupId}
                        path={activeFlowPath}
                        dependencyConfig={flowDocument?.dependencyConfig}
                        savedPeriod={draftSession?.baseDocument.schedule?.period ?? null}
                        open={onlineMode.canvasMode === 'dev' && flowExecutionAndSchedule.scheduleDialogOpen}
                        schedule={flowExecutionAndSchedule.schedule}
                        cron={flowExecutionAndSchedule.scheduleCron || ''}
                        period={flowExecutionAndSchedule.schedulePeriod}
                        timezone={flowExecutionAndSchedule.scheduleTimezone || ''}
                        retryEnabled={flowExecutionAndSchedule.scheduleRetryEnabled}
                        retryCount={flowExecutionAndSchedule.scheduleRetryCount}
                        retryIntervalMinutes={flowExecutionAndSchedule.scheduleRetryIntervalMinutes}
                        saving={flowExecutionAndSchedule.scheduleSaving}
                        flowId={flowDocument?.flowId ?? null}
                        hasRemote={remoteStatus?.hasRemote ?? repoStatus?.hasRemote ?? true}
                        hasLocalOrUnpushedChanges={isDirty || !!repoStatus?.dirty || !!repoStatus?.ahead}
                        onOpenChange={(open) => {
                            flowExecutionAndSchedule.setScheduleDialogOpen(open);
                            if (open && activeFlowPath) {
                                void flowExecutionAndSchedule.loadScheduleSnapshot(activeFlowPath);
                            }
                        }}
                        onPeriodChange={flowExecutionAndSchedule.changeSchedulePeriod}
                        onRetryChange={flowExecutionAndSchedule.changeScheduleRetry}
                        onSave={() => void flowExecutionAndSchedule.stageSchedule()}
                        onToggle={(enabled) => void flowExecutionAndSchedule.toggleSchedule(enabled)}
                    />
                ) : null}

                {onlineMode.canvasMode === 'dev' && dependencyDialogOpen && groupId && flowDocument && flowDocument.groupId === groupId ? (
                    <DependencyDialog
                        key={`${groupId}:${activeFlowPath}`}
                        groupId={groupId}
                        document={flowDocument}
                        canWrite={canWrite}
                        onClose={() => onDependencyDialogOpenChange(false)}
                        onStage={onStageDependencyConfig}
                    />
                ) : null}

                {groupId && flowDocument && onlineMode.canvasMode === 'dev' && parameterDialogOpen ? (
                    <FlowParameterDialog
                        open={onlineMode.canvasMode === 'dev' && parameterDialogOpen}
                        groupId={groupId}
                        binding={flowDocument.parameterBinding}
                        onOpenChange={onParameterDialogOpenChange}
                        onStage={session.stageParameterBinding}
                    />
                ) : null}

                {groupId && activeFlowPath && versionWorkflow.versionHistoryOpen ? (
                    <OfflineVersionHistoryDrawer
                        groupId={groupId}
                        path={activeFlowPath}
                        open={versionWorkflow.versionHistoryOpen}
                        canWrite={canWrite}
                        onOpenChange={versionWorkflow.setVersionHistoryOpen}
                        onCompare={(base, target) => void versionWorkflow.handleCompareVersions(base, target)}
                        onRollback={(selection) => versionWorkflow.setRollbackTarget(selection)}
                    />
                ) : null}

                {groupId && activeFlowPath && versionWorkflow.versionCompare ? (
                    <OfflineVersionCompareDialog
                        groupId={groupId}
                        path={activeFlowPath}
                        base={versionWorkflow.versionCompare.base}
                        target={versionWorkflow.versionCompare.target}
                        open={versionWorkflow.versionCompare.open}
                        canWrite={canWrite}
                        onOpenChange={(open) => versionWorkflow.setVersionCompare((current) => (current ? { ...current, open } : null))}
                        onBeforeLoadWorktree={versionWorkflow.ensureWorktreeFlushed}
                        onRollback={(selection) => versionWorkflow.setRollbackTarget(selection)}
                        draftPersistencePaused={flowEditing.draftPersistencePaused}
                    />
                ) : null}
            </Suspense>

            <OfflineCommitDialogs
                flowCommitOpen={publishWorkflow.flowCommitDialogOpen}
                repoCommitOpen={publishWorkflow.repoCommitDialogOpen}
                commitMessage={publishWorkflow.commitMessage}
                committing={publishWorkflow.committing}
                flowDraftDirty={isDirty}
                flowCommitDirty={flowCommitDirty}
                repoDraftDirty={isDirty}
                repoDirty={!!repoStatus?.dirty}
                onFlowCommitOpenChange={publishWorkflow.handleFlowCommitDialogOpenChange}
                onRepoCommitOpenChange={(open) => {
                    publishWorkflow.setRepoCommitDialogOpen(open);
                    if (!open) publishWorkflow.setCommitMessage('');
                }}
                onCommitMessageChange={publishWorkflow.setCommitMessage}
                onCommitFlow={(mode) => void publishWorkflow.handleFlowCommit(mode)}
                onCommitAndPushFlow={(mode) => void publishWorkflow.handleFlowCommitAndPush(mode)}
                onCommitRepo={(mode) => void publishWorkflow.handleRepoCommit(mode)}
                flowCommitPhase={publishWorkflow.flowCommitPhase}
                flowCommitError={publishWorkflow.flowCommitError}
                flowCommitPushError={publishWorkflow.flowCommitPushError}
                flowCommitRetryTarget={publishWorkflow.flowCommitRetryTarget}
                flowPendingDeletions={publishWorkflow.flowPendingDeletions}
                flowIncludePendingDeletions={publishWorkflow.flowIncludePendingDeletions}
                onFlowIncludePendingDeletionsChange={publishWorkflow.setFlowIncludePendingDeletions}
                onRetryFlowPush={() => void publishWorkflow.handleRetryFlowPush()}
                flowDeletionProbeState={publishWorkflow.flowDeletionProbeState}
                onRetryDeletionProbe={publishWorkflow.retryFlowDeletionProbe}
                flowRetryBlockedReason={publishWorkflow.flowRetryBlockedReason}
                onRetryFlowCommit={() => void publishWorkflow.handleRetryFlowCommit()}
                flowFrozenIncludeDeletions={publishWorkflow.flowFrozenIncludeDeletions}
                flowInFlightBusy={publishWorkflow.flowInFlightBusy}
                isFlowBusyLive={publishWorkflow.isFlowDialogBusyLive}
            />

            <OfflineFlowPushDialog
                open={publishWorkflow.flowPushDialogOpen}
                flowLabel={flowDocument?.flowId ?? activeFlowPath ?? ''}
                branchLabel={branchLabel}
                hasUncommittedChanges={isDirty || flowCommitDirty}
                pushing={publishWorkflow.pushingFlow}
                isPushBusyLive={publishWorkflow.isPushBusyLive}
                errorMessage={publishWorkflow.flowPushDialogError}
                onClose={() => publishWorkflow.handleFlowPushDialogOpenChange(false)}
                onConfirmPush={() => void publishWorkflow.handleConfirmPushCurrentFlow()}
            />

            <OfflineRepositoryDialogs
                pushDialogOpen={repositoryWorkflow.pushDialogOpen}
                pushLoading={repositoryWorkflow.pushLoading}
                pushError={repositoryWorkflow.pushError}
                pushDriftBlocked={repositoryWorkflow.pushDriftBlocked}
                onPushDialogOpenChange={repositoryWorkflow.setPushDialogOpen}
                onPush={() => void (async () => {
                    try {
                        await repositoryWorkflow.push();
                    } finally {
                        onlineMode.refreshDeployment();
                    }
                })()}
                discardBranchSwitchOpen={repositoryWorkflow.discardBranchSwitchOpen}
                branchSwitching={repositoryWorkflow.branchSwitching}
                pendingBranchSwitch={repositoryWorkflow.pendingBranchSwitch}
                onDiscardBranchSwitchOpenChange={repositoryWorkflow.setDiscardBranchSwitchOpen}
                onConfirmDiscardDraftAndSwitchBranch={repositoryWorkflow.confirmDiscardDraftAndSwitchBranch}
                currentBranchLabel={branchLabel}
                branchDirtyDialogOpen={repositoryWorkflow.branchDirtyDialogOpen}
                branchDirtyState={repositoryWorkflow.branchDirtyState}
                onBranchDirtyDialogOpenChange={repositoryWorkflow.setBranchDirtyDialogOpen}
                onOpenRepoCommitFromDirtyDialog={() => {
                    repositoryWorkflow.setBranchDirtyDialogOpen(false);
                    publishWorkflow.handleOpenRepoCommitDialog();
                }}
                rebuildDialogOpen={repositoryWorkflow.rebuildDialogOpen}
                rebuildLoading={repositoryWorkflow.rebuildLoading}
                onRebuildDialogOpenChange={repositoryWorkflow.setRebuildDialogOpen}
                onRebuildRemote={() => void (async () => {
                    try {
                        await repositoryWorkflow.rebuildRemote();
                    } finally {
                        onlineMode.refreshDeployment();
                    }
                })()}
                createBranchDialogOpen={repositoryWorkflow.createBranchDialogOpen}
                branchCreating={repositoryWorkflow.branchCreating}
                branches={repositoryWorkflow.branches}
                onCreateBranchDialogOpenChange={repositoryWorkflow.setCreateBranchDialogOpen}
                onCreateBranch={onCreateBranch}
            />

            <Suspense fallback={null}>
                {onlineMode.canvasMode === 'dev' && flowEditing.nodeEditorOpen ? (
                    <NodeEditorDialog
                        open={onlineMode.canvasMode === 'dev' && flowEditing.nodeEditorOpen}
                        activeNode={flowEditing.activeNode}
                        groupId={groupId}
                        content={flowEditing.nodeEditorContent}
                        parameterDefinitions={flowDocument?.parameterBinding?.definitions}
                        runtimeTimezone={flowDocument?.runtimeTimezone ?? undefined}
                        onOpenChange={flowEditing.setNodeEditorOpen}
                        onTempSave={onNodeEditorTempSave}
                        onContentChange={flowEditing.updateNodeEditorContent}
                        onDraftChange={session.handleNodeEditorDraftChange}
                        onTransferChange={onTransferNodeDraftChange}
                    />
                ) : null}

                {onlineMode.canvasMode === 'online' && groupId && onlineMode.onlineDocument ? (
                    <OfflineOnlineInspectionDialogs
                        visible={onlineMode.canvasMode === 'online'}
                        groupId={groupId}
                        onlineDocument={onlineMode.onlineDocument}
                        confirmedRevision={onlineMode.confirmedRevision}
                        defaultTimezone={defaultTimezone}
                        onlineScheduleResponse={onlineMode.onlineScheduleResponse}
                        onlineActiveNode={onlineMode.onlineActiveNode}
                        onlineNodeContent={onlineMode.onlineNodeContent}
                        scheduleDialogOpen={onlineMode.onlineScheduleDialogOpen}
                        dependencyDialogOpen={onlineMode.onlineDependencyDialogOpen}
                        parameterDialogOpen={onlineMode.onlineParameterDialogOpen}
                        nodeEditorOpen={onlineMode.onlineNodeEditorOpen}
                        onScheduleDialogOpenChange={onlineMode.setOnlineScheduleDialogOpen}
                        onDependencyDialogClose={() => onlineMode.setOnlineDependencyDialogOpen(false)}
                        onParameterDialogOpenChange={onlineMode.setOnlineParameterDialogOpen}
                        onNodeEditorOpenChange={onlineMode.setOnlineNodeEditorOpen}
                    />
                ) : null}
            </Suspense>

            <OfflineTreeActionDialogs
                repoTree={repoTree}
                canWrite={canWrite}
                createFlow={{
                    groupId,
                    open: treeMutations.newFlowDialogOpen,
                    name: treeMutations.newFlowName,
                    parentPath: treeMutations.newFlowParentPath,
                    timezone: treeMutations.newFlowTimezone,
                    ownerUserId: treeMutations.newFlowOwnerUserId,
                    onOwnerUserIdChange: treeMutations.setNewFlowOwnerUserId,
                    crossGroupDependency: treeMutations.newFlowCrossGroupDependency,
                    onCrossGroupDependencyChange: treeMutations.setNewFlowCrossGroupDependency,
                    pending: treeMutations.newFlowCreating,
                    error: treeMutations.newFlowError,
                    onOpenChange: treeMutations.setNewFlowDialogOpen,
                    onNameChange: treeMutations.setNewFlowName,
                    onParentPathChange: treeMutations.setNewFlowParentPath,
                    onTimezoneChange: treeMutations.setNewFlowTimezone,
                    onSubmit: () => void treeMutations.handleCreateFlow(),
                }}
                createFolder={{
                    open: treeMutations.newFolderDialogOpen,
                    name: treeMutations.newFolderName,
                    parentPath: treeMutations.newFolderParentPath,
                    pending: treeMutations.newFolderCreating,
                    error: treeMutations.newFolderError,
                    onOpenChange: treeMutations.setNewFolderDialogOpen,
                    onNameChange: treeMutations.setNewFolderName,
                    onParentPathChange: treeMutations.setNewFolderParentPath,
                    onSubmit: () => void treeMutations.handleCreateFolder(),
                }}
                deleteFlow={{
                    groupId,
                    path: treeMutations.deleteFlowPath,
                    error: treeMutations.deleteFlowError,
                    open: treeMutations.deleteFlowDialogOpen,
                    name: treeMutations.deleteFlowName,
                    pending: treeMutations.deleteFlowLoading,
                    onOpenChange: treeMutations.setDeleteFlowDialogOpen,
                    onSubmit: () => void treeMutations.handleDeleteFlow(),
                }}
                deleteFolder={{
                    open: treeMutations.deleteFolderDialogOpen,
                    name: treeMutations.deleteFolderName,
                    pending: treeMutations.deleteFolderLoading,
                    onOpenChange: treeMutations.setDeleteFolderDialogOpen,
                    onSubmit: () => void treeMutations.handleDeleteFolder(),
                }}
                renameFlow={{
                    open: treeMutations.renameFlowDialogOpen,
                    name: treeMutations.renameFlowName,
                    originalName: treeMutations.renameFlowOriginalName,
                    pending: treeMutations.renameFlowLoading,
                    error: treeMutations.renameFlowError,
                    onOpenChange: treeMutations.setRenameFlowDialogOpen,
                    onNameChange: treeMutations.setRenameFlowName,
                    onSubmit: () => void treeMutations.handleRenameFlow(),
                }}
                renameFolder={{
                    open: treeMutations.renameFolderDialogOpen,
                    name: treeMutations.renameFolderName,
                    originalName: treeMutations.renameFolderOriginalName,
                    pending: treeMutations.renameFolderLoading,
                    onOpenChange: treeMutations.setRenameFolderDialogOpen,
                    onNameChange: treeMutations.setRenameFolderName,
                    onSubmit: () => void treeMutations.handleRenameFolder(),
                }}
                contextMenu={{
                    open: treeMutations.contextMenuOpen,
                    position: treeMutations.contextMenuPosition,
                    node: treeMutations.contextMenuNode,
                    canTransferFlow: (node) =>
                        node.kind === 'FLOW'
                        && (
                            canManageOthersOwnership
                            || (canWrite && currentUserId != null && node.ownerUserId === currentUserId)
                        ),
                    onOpenChange: treeMutations.setContextMenuOpen,
                    onCopyFlowName: (node) => void treeMutations.handleCopyFlowName(node),
                    onOpenNewFlow: treeMutations.openNewFlowDialogFromContext,
                    onOpenNewFolder: treeMutations.openNewFolderDialogFromContext,
                    onOpenRenameFlow: treeMutations.openRenameFlowDialogFromContext,
                    onOpenRenameFolder: treeMutations.openRenameFolderDialogFromContext,
                    onOpenTransferFlowOwner: (node) => onOpenTransferFlowOwner(node.path, node.name),
                    onOpenDeleteFlow: treeMutations.openDeleteFlowDialogFromContext,
                    onOpenDeleteFolder: treeMutations.openDeleteFolderDialogFromContext,
                }}
            />

            <OfflineRollbackConfirmDialog
                rollbackTarget={versionWorkflow.rollbackTarget}
                rollingBack={versionWorkflow.rollingBack}
                savingFlow={flowEditing.savingFlow}
                dirtyWarningVisible={isDirty || flowCommitDirty}
                onClose={() => versionWorkflow.setRollbackTarget(null)}
                onCompareWithWorktree={versionWorkflow.handleCompareRollbackWithWorktree}
                onConfirmRollback={() => void versionWorkflow.handleConfirmRollback()}
            />
        </>
    );
}
