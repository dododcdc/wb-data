/**
 * 离线工作台统一上下文与防串台守卫（纯无状态深模块）：
 * 集中定义 groupId / branch / flowPath 的冻结快照、分支标签清洗、
 * 漂移检测文案与上下文切换判定，供草稿会话与发布工作流共用单一事实来源。
 */

export interface WorkbenchFlowContext {
    groupId: number;
    branch: string;
    flowPath: string;
}

export interface LiveWorkbenchContext {
    groupId: number | null;
    branch: string;
    flowPath: string | null;
}

export interface ContextDriftResult {
    hasDrift: boolean;
    messageForConfirm: string;
    messageForRetry: string;
}

export const RETRY_DRIFT_MESSAGE = '当前分支或任务已切换，请回到原分支/任务后重试，或关闭弹窗';

export function cleanBranchLabel(value: string | null | undefined): string | undefined {
    return value && value !== '未初始化' ? value : undefined;
}

export function evaluatePublishContextDrift(input: {
    frozen: WorkbenchFlowContext | null;
    current: LiveWorkbenchContext;
    storeBranch: string | null;
    sessionBranch: string;
}): ContextDriftResult {
    const { frozen, current, storeBranch, sessionBranch } = input;
    const pageBranch = cleanBranchLabel(current.branch) || '';
    if (!frozen) {
        return {
            hasDrift: true,
            messageForConfirm: `页面显示分支为 ${pageBranch || '未知'}，当前分支状态已变化为 ${storeBranch || '未知'}，为避免推错分支请刷新页面或重新选择分支后再操作`,
            messageForRetry: RETRY_DRIFT_MESSAGE,
        };
    }
    const storeDrift = storeBranch !== null && storeBranch !== frozen.branch;
    const pageBranchDrift = Boolean(pageBranch && frozen.branch && pageBranch !== frozen.branch);
    const sessionBranchDrift = Boolean(sessionBranch && pageBranch && sessionBranch !== pageBranch);
    const groupOrFlowDrift = current.groupId !== frozen.groupId || current.flowPath !== frozen.flowPath;
    const hasDrift = storeDrift || pageBranchDrift || sessionBranchDrift || groupOrFlowDrift;
    const currentBranchText = storeBranch || pageBranch || frozen.branch || '未知';
    return {
        hasDrift,
        messageForConfirm: (storeDrift || pageBranchDrift || sessionBranchDrift)
            ? `页面显示分支为 ${frozen.branch || pageBranch || '未知'}，当前分支状态已变化为 ${currentBranchText}，为避免推错分支请刷新页面或重新选择分支后再操作`
            : '当前打开的任务已切换，为避免提交或推送到错误任务，请关闭弹窗后重新确认',
        messageForRetry: RETRY_DRIFT_MESSAGE,
    };
}

/**
 * 判断页面级工作台上下文是否发生真实切换：
 * 首次从空分支加载出实际分支不视为用户切换分支。
 */
export function didWorkbenchContextChange(
    prev: LiveWorkbenchContext | null,
    next: LiveWorkbenchContext,
): boolean {
    if (!prev) return false;
    const groupOrFlowChanged = prev.groupId !== next.groupId || prev.flowPath !== next.flowPath;
    const realBranchSwitch = Boolean(prev.branch && next.branch && prev.branch !== next.branch);
    return groupOrFlowChanged || realBranchSwitch;
}

export function isSameLiveContextKey(
    prev: LiveWorkbenchContext | null,
    next: LiveWorkbenchContext,
): boolean {
    return Boolean(
        prev
        && prev.groupId === next.groupId
        && prev.branch === next.branch
        && prev.flowPath === next.flowPath,
    );
}
