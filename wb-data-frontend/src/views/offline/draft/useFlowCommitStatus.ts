import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { getOfflineFlowCommitStatus } from '../../../api/offline';
import { buildMovedAwayKey } from './flowSessionHelpers';
import type { FlowCommitStatusQueryOptions } from './useFlowEditingSession';

interface UseFlowCommitStatusParams {
    groupId: number | null;
    activeFlowPath: string | null;
    sessionBranch: string;
}

/**
 * 单任务 Git 提交/推送状态缓存与防乱序查询 Hook：
 * 按 `groupId::branch::flowPath` 维护独立序号与代际版本号，避免慢请求回写覆盖新切换的任务状态。
 */
export function useFlowCommitStatus({
    groupId,
    activeFlowPath,
    sessionBranch,
}: UseFlowCommitStatusParams) {
    const [flowCommitDirty, setFlowCommitDirty] = useState(false);
    const [flowAhead, setFlowAhead] = useState(false);
    const [flowCommitStatusStale, setFlowCommitStatusStale] = useState(false);

    const flowStatusSeqByKeyRef = useRef<Map<string, number>>(new Map());
    const flowStatusCacheRef = useRef<Map<string, { dirty: boolean; ahead: boolean }>>(new Map());
    const flowStatusCacheGenRef = useRef(0);

    const sessionKeyString = groupId && activeFlowPath ? buildMovedAwayKey(groupId, sessionBranch, activeFlowPath) : 'empty';
    const currentSessionInfoRef = useRef<{ groupId: number | null; flowPath: string | null; branch: string; key: string }>({
        groupId,
        flowPath: activeFlowPath,
        branch: sessionBranch,
        key: sessionKeyString,
    });
    currentSessionInfoRef.current = { groupId, flowPath: activeFlowPath, branch: sessionBranch, key: sessionKeyString };

    useLayoutEffect(() => {
        const cached = flowStatusCacheRef.current.get(sessionKeyString);
        setFlowCommitDirty(cached ? cached.dirty : false);
        setFlowAhead(cached ? cached.ahead : false);
        setFlowCommitStatusStale(true);
    }, [sessionKeyString]);

    const refreshCurrentFlowCommitStatus = useCallback(async (options?: FlowCommitStatusQueryOptions) => {
        const info = currentSessionInfoRef.current;
        // Stale caller (e.g. late commit from another flow) must not fire GET or touch per-key seq.
        if (options?.expected && (info.groupId !== options.expected.groupId || info.flowPath !== options.expected.flowPath)) {
            return;
        }
        const targetGroupId = info.groupId;
        const targetFlowPath = info.flowPath;
        if (!targetGroupId || !targetFlowPath) {
            setFlowCommitDirty(false);
            setFlowAhead(false);
            setFlowCommitStatusStale(false);
            return;
        }
        const targetBranch = options?.branch ?? info.branch;
        const keyString = buildMovedAwayKey(targetGroupId, targetBranch, targetFlowPath);
        const nextSeq = (flowStatusSeqByKeyRef.current.get(keyString) ?? 0) + 1;
        flowStatusSeqByKeyRef.current.set(keyString, nextSeq);
        const gen = flowStatusCacheGenRef.current;

        try {
            const result = targetBranch
                ? await getOfflineFlowCommitStatus(targetGroupId, targetFlowPath, { branch: targetBranch })
                : await getOfflineFlowCommitStatus(targetGroupId, targetFlowPath);
            if (gen !== flowStatusCacheGenRef.current) return;
            if (flowStatusSeqByKeyRef.current.get(keyString) !== nextSeq) return;
            if (result.groupId !== targetGroupId || result.flowPath !== targetFlowPath) return;

            const value = { dirty: Boolean(result.dirty), ahead: Boolean(result.ahead) };
            flowStatusCacheRef.current.set(keyString, value);
            if (currentSessionInfoRef.current.key === keyString) {
                setFlowCommitDirty(value.dirty);
                setFlowAhead(value.ahead);
                setFlowCommitStatusStale(false);
            }
        } catch {
            // Keep last values for THIS key only; never carry another key's values or clear to false here.
            if (
                gen === flowStatusCacheGenRef.current
                && flowStatusSeqByKeyRef.current.get(keyString) === nextSeq
                && currentSessionInfoRef.current.key === keyString
            ) {
                setFlowCommitStatusStale(true);
            }
        }
    }, []);

    useEffect(() => {
        void refreshCurrentFlowCommitStatus();
    }, [refreshCurrentFlowCommitStatus, sessionKeyString]);

    const resetCommitStatusCache = useCallback(() => {
        flowStatusCacheGenRef.current += 1;
        flowStatusCacheRef.current.clear();
        setFlowCommitDirty(false);
        setFlowAhead(false);
        setFlowCommitStatusStale(false);
    }, []);

    return {
        flowCommitDirty,
        flowAhead,
        flowCommitStatusStale,
        refreshCurrentFlowCommitStatus,
        resetCommitStatusCache,
    };
}
