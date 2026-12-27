import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { OfflineWorkbenchDialogs } from './OfflineWorkbenchDialogs';

const offlineExecutionDialogMock = vi.fn((props: Record<string, unknown>) => (
    <div
        data-testid="mock-offline-execution-dialog"
        data-task-name={String(props.taskName ?? '')}
    />
));

vi.mock('./execution/OfflineExecutionDialog', () => ({
    OfflineExecutionDialog: (props: Record<string, unknown>) => offlineExecutionDialogMock(props),
}));
vi.mock('./draft/SaveConflictDialog', () => ({
    SaveConflictDialog: () => null,
}));
vi.mock('./repo/OfflineCommitDialogs', () => ({
    OfflineCommitDialogs: () => null,
}));
vi.mock('./repo/OfflineFlowPushDialog', () => ({
    OfflineFlowPushDialog: () => null,
}));
vi.mock('./repo/OfflineRepositoryDialogs', () => ({
    OfflineRepositoryDialogs: () => null,
}));
vi.mock('./repo/OfflineTreeActionDialogs', () => ({
    OfflineTreeActionDialogs: () => null,
}));
vi.mock('./version/OfflineRollbackConfirmDialog', () => ({
    OfflineRollbackConfirmDialog: () => null,
}));

type DialogsProps = Parameters<typeof OfflineWorkbenchDialogs>[0];

function makeProps(activeFlowPath: string | null): DialogsProps {
    return {
        groupId: 1,
        repoTree: null,
        currentUserId: 1,
        canWrite: true,
        canManageOthersOwnership: false,
        onOpenTransferFlowOwner: vi.fn(),
        defaultTimezone: 'Asia/Shanghai',
        dependencyDialogOpen: false,
        parameterDialogOpen: false,
        session: {
            flowEditing: {
                activeFlowPath,
                flowDocument: null,
                draftSession: null,
                isDirty: false,
                flowCommitDirty: false,
                saveConflictState: null,
                isSaveConflictPending: false,
                closeSaveConflict: vi.fn(),
                overwriteSaveConflict: vi.fn(),
                discardSaveConflict: vi.fn(),
                nodeEditorOpen: false,
                activeNode: null,
                nodeEditorContent: '',
                setNodeEditorOpen: vi.fn(),
                updateNodeEditorContent: vi.fn(),
                savingFlow: false,
            },
            flowExecutionAndSchedule: {
                executionDialogOpen: true,
                executions: [],
                executionsLoading: false,
                executionsError: '列表错误',
                executionDetail: null,
                executionDetailLoading: false,
                executionDetailError: '详情错误',
                activeExecutionId: 'exec-1',
                executionActionPending: null,
                executionRequestedByFilter: null,
                setExecutionDialogOpen: vi.fn(),
                refreshExecutions: vi.fn(),
                loadExecutionDetail: vi.fn(),
                stopAllExecutions: vi.fn(),
                setExecutionRequestedByFilter: vi.fn(),
                executionContextDialogOpen: false,
                scheduleDialogOpen: false,
            },
            stageParameterBinding: vi.fn(),
            handleNodeEditorDraftChange: vi.fn(),
        },
        repositoryWorkflow: {
            repoStatus: null,
            remoteStatus: null,
            branchLabel: 'main',
            pushDialogOpen: false,
            pushLoading: false,
            setPushDialogOpen: vi.fn(),
            push: vi.fn(),
            discardBranchSwitchOpen: false,
            branchSwitching: false,
            pendingBranchSwitch: null,
            setDiscardBranchSwitchOpen: vi.fn(),
            confirmDiscardDraftAndSwitchBranch: vi.fn(),
            branchDirtyDialogOpen: false,
            branchDirtyState: null,
            setBranchDirtyDialogOpen: vi.fn(),
            rebuildDialogOpen: false,
            rebuildLoading: false,
            setRebuildDialogOpen: vi.fn(),
            rebuildRemote: vi.fn(),
            createBranchDialogOpen: false,
            branchCreating: false,
            branches: [],
            setCreateBranchDialogOpen: vi.fn(),
        },
        treeMutations: {
            newFlowDialogOpen: false,
            newFlowName: '',
            newFlowParentPath: null,
            newFlowTimezone: 'Asia/Shanghai',
            newFlowOwnerUserId: null,
            setNewFlowOwnerUserId: vi.fn(),
            newFlowCrossGroupDependency: 'DENY',
            setNewFlowCrossGroupDependency: vi.fn(),
            newFlowCreating: false,
            newFlowError: null,
            setNewFlowDialogOpen: vi.fn(),
            setNewFlowName: vi.fn(),
            setNewFlowParentPath: vi.fn(),
            setNewFlowTimezone: vi.fn(),
            handleCreateFlow: vi.fn(),
            newFolderDialogOpen: false,
            newFolderName: '',
            newFolderParentPath: null,
            newFolderCreating: false,
            newFolderError: null,
            setNewFolderDialogOpen: vi.fn(),
            setNewFolderName: vi.fn(),
            setNewFolderParentPath: vi.fn(),
            handleCreateFolder: vi.fn(),
            deleteFlowPath: null,
            deleteFlowError: null,
            deleteFlowDialogOpen: false,
            deleteFlowName: '',
            deleteFlowLoading: false,
            setDeleteFlowDialogOpen: vi.fn(),
            handleDeleteFlow: vi.fn(),
            deleteFolderDialogOpen: false,
            deleteFolderName: '',
            deleteFolderLoading: false,
            setDeleteFolderDialogOpen: vi.fn(),
            handleDeleteFolder: vi.fn(),
            renameFlowDialogOpen: false,
            renameFlowName: '',
            renameFlowOriginalName: '',
            renameFlowLoading: false,
            setRenameFlowDialogOpen: vi.fn(),
            setRenameFlowName: vi.fn(),
            handleRenameFlow: vi.fn(),
            renameFolderDialogOpen: false,
            renameFolderName: '',
            renameFolderOriginalName: '',
            renameFolderLoading: false,
            setRenameFolderDialogOpen: vi.fn(),
            setRenameFolderName: vi.fn(),
            handleRenameFolder: vi.fn(),
            contextMenuOpen: false,
            contextMenuPosition: { x: 0, y: 0 },
            contextMenuNode: null,
            setContextMenuOpen: vi.fn(),
            handleCopyFlowName: vi.fn(),
            openNewFlowDialogFromContext: vi.fn(),
            openNewFolderDialogFromContext: vi.fn(),
            openRenameFlowDialogFromContext: vi.fn(),
            openRenameFolderDialogFromContext: vi.fn(),
            openDeleteFlowDialogFromContext: vi.fn(),
            openDeleteFolderDialogFromContext: vi.fn(),
        },
        publishWorkflow: {
            flowCommitDialogOpen: false,
            repoCommitDialogOpen: false,
            commitMessage: '',
            committing: false,
            setFlowCommitDialogOpen: vi.fn(),
            setRepoCommitDialogOpen: vi.fn(),
            setCommitMessage: vi.fn(),
            handleFlowCommit: vi.fn(),
            handleFlowCommitAndPush: vi.fn(),
            handleRepoCommit: vi.fn(),
            flowPushDialogOpen: false,
            pushingFlow: false,
            setFlowPushDialogOpen: vi.fn(),
            handleConfirmPushCurrentFlow: vi.fn(),
            handleOpenRepoCommitDialog: vi.fn(),
        },
        versionWorkflow: {
            versionHistoryOpen: false,
            setVersionHistoryOpen: vi.fn(),
            handleCompareVersions: vi.fn(),
            setRollbackTarget: vi.fn(),
            versionCompare: null,
            setVersionCompare: vi.fn(),
            ensureWorktreeFlushed: vi.fn(),
            rollbackTarget: null,
            rollingBack: false,
            handleCompareRollbackWithWorktree: vi.fn(),
            handleConfirmRollback: vi.fn(),
        },
        onlineMode: {
            canvasMode: 'dev',
            onlineDocument: null,
            refreshDeployment: vi.fn(),
        },
        onDependencyDialogOpenChange: vi.fn(),
        onStageDependencyConfig: vi.fn(),
        onParameterDialogOpenChange: vi.fn(),
        onNodeEditorTempSave: vi.fn(),
        onTransferNodeDraftChange: vi.fn(),
    } as unknown as DialogsProps;
}

describe('OfflineWorkbenchDialogs execution dialog passthrough', () => {
    afterEach(() => {
        cleanup();
        offlineExecutionDialogMock.mockClear();
    });

    it('passes tree path taskName and error/retry props when activeFlowPath is set', async () => {
        render(<OfflineWorkbenchDialogs {...makeProps('_flows/xiong_dev/xxxx/flow.yaml')} />);

        const dialog = await screen.findByTestId('mock-offline-execution-dialog');
        expect(dialog.getAttribute('data-task-name')).toBe('xiong_dev/xxxx');
        const receivedProps = offlineExecutionDialogMock.mock.calls[0][0];
        expect(receivedProps.taskName).toBe('xiong_dev/xxxx');
        expect(receivedProps.listError).toBe('列表错误');
        expect(receivedProps.detailError).toBe('详情错误');
        expect(typeof receivedProps.onRetryDetail).toBe('function');
    });

    it('passes null taskName when activeFlowPath is null', async () => {
        render(<OfflineWorkbenchDialogs {...makeProps(null)} />);

        const dialog = await screen.findByTestId('mock-offline-execution-dialog');
        expect(dialog.getAttribute('data-task-name')).toBe('');
        const receivedProps = offlineExecutionDialogMock.mock.calls[0][0];
        expect(receivedProps.taskName).toBeNull();
    });
});
