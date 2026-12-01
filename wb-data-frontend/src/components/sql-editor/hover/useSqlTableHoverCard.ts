/**
 * SQL 表字段悬浮卡片生命周期与 Hover Intent 控制器
 * - 停留 450ms 后才弹出，避免划过误触发
 * - 移出表名后保留 250ms 安全桥接期，便于鼠标移入卡片
 * - 用户在卡片内勾选或过滤后锁定常驻，直到复制 / Esc / 点击外部 / 点关闭
 */

import { useCallback, useEffect, useRef, useState } from 'react';
import type * as Monaco from 'monaco-editor';
import type { SqlCompletionContextSnapshot } from '../completion/createSqlCompletionProvider';
import type { ResolvedSourceColumn } from '../completion/sqlSourceColumnResolver';
import {
    loadTableHoverColumns,
    resolveTableHoverTarget,
    type TableHoverCandidate,
} from './sqlTableHoverTarget';

export const TABLE_HOVER_OPEN_DELAY_MS = 450;
export const TABLE_HOVER_CLOSE_GRACE_MS = 250;

export interface TableHoverAnchorRect {
    left: number;
    top: number;
    bottom: number;
}

export interface SqlTableHoverCardState {
    candidate: TableHoverCandidate;
    anchorRect: TableHoverAnchorRect;
    loading: boolean;
    columns: ResolvedSourceColumn[];
    error: string | null;
}

export interface SqlTableHoverCardControllerProps {
    state: SqlTableHoverCardState | null;
    onClose: () => void;
    onMouseEnter: () => void;
    onMouseLeave: () => void;
    onInteractionLockChange: (locked: boolean) => void;
    onLoadTableDdl?: () => Promise<string | null>;
}

const MONACO_CONTENT_TEXT_TARGET = 6;

export function useSqlTableHoverCard() {
    const [cardState, setCardState] = useState<SqlTableHoverCardState | null>(null);

    const cardStateRef = useRef<SqlTableHoverCardState | null>(null);
    cardStateRef.current = cardState;

    const lockedRef = useRef(false);
    const pointerInsideCardRef = useRef(false);
    const openTimerRef = useRef<number | null>(null);
    const closeTimerRef = useRef<number | null>(null);
    const pendingTargetKeyRef = useRef<string | null>(null);
    const loadSeqRef = useRef(0);
    const snapshotGetterRef = useRef<(() => SqlCompletionContextSnapshot) | null>(null);

    const clearOpenTimer = useCallback(() => {
        if (openTimerRef.current !== null) {
            window.clearTimeout(openTimerRef.current);
            openTimerRef.current = null;
        }
        pendingTargetKeyRef.current = null;
    }, []);

    const clearCloseTimer = useCallback(() => {
        if (closeTimerRef.current !== null) {
            window.clearTimeout(closeTimerRef.current);
            closeTimerRef.current = null;
        }
    }, []);

    const closeCard = useCallback(() => {
        clearOpenTimer();
        clearCloseTimer();
        loadSeqRef.current += 1;
        lockedRef.current = false;
        pointerInsideCardRef.current = false;
        setCardState(null);
    }, [clearCloseTimer, clearOpenTimer]);

    const scheduleCloseWithGrace = useCallback(() => {
        if (lockedRef.current || pointerInsideCardRef.current || !cardStateRef.current) {
            return;
        }
        if (closeTimerRef.current !== null) {
            return;
        }
        closeTimerRef.current = window.setTimeout(() => {
            closeTimerRef.current = null;
            if (!lockedRef.current && !pointerInsideCardRef.current) {
                closeCard();
            }
        }, TABLE_HOVER_CLOSE_GRACE_MS);
    }, [closeCard]);

    const onCardMouseEnter = useCallback(() => {
        pointerInsideCardRef.current = true;
        clearCloseTimer();
    }, [clearCloseTimer]);

    const onCardMouseLeave = useCallback(() => {
        pointerInsideCardRef.current = false;
        scheduleCloseWithGrace();
    }, [scheduleCloseWithGrace]);

    const onInteractionLockChange = useCallback((locked: boolean) => {
        lockedRef.current = locked;
        if (locked) {
            clearCloseTimer();
        }
    }, [clearCloseTimer]);

    const onLoadTableDdl = useCallback(async (): Promise<string | null> => {
        const current = cardStateRef.current;
        const snapshot = snapshotGetterRef.current?.();
        if (!current || current.candidate.kind !== 'table' || !snapshot?.loadTableDdl) {
            return null;
        }
        const dbName = current.candidate.databaseName || snapshot.activeDb;
        if (!dbName || !current.candidate.tableName) {
            return null;
        }
        return snapshot.loadTableDdl(dbName, current.candidate.tableName);
    }, []);

    useEffect(() => {
        return () => {
            clearOpenTimer();
            clearCloseTimer();
        };
    }, [clearCloseTimer, clearOpenTimer]);

    const attachEditor = useCallback((
        editor: Monaco.editor.IStandaloneCodeEditor,
        getSnapshot: () => SqlCompletionContextSnapshot,
    ): Monaco.IDisposable => {
        snapshotGetterRef.current = getSnapshot;
        const openForCandidate = async (
            candidate: TableHoverCandidate,
            snapshot: SqlCompletionContextSnapshot,
        ) => {
            const editorDom = editor.getDomNode?.();
            const scrolledPos = editor.getScrolledVisiblePosition?.({
                lineNumber: candidate.lineNumber,
                column: candidate.startColumn,
            });
            if (!editorDom || !scrolledPos) {
                return;
            }

            const domRect = editorDom.getBoundingClientRect();
            if (scrolledPos.top < 0 || scrolledPos.top > domRect.height) {
                return;
            }

            const anchorRect: TableHoverAnchorRect = {
                left: domRect.left + scrolledPos.left,
                top: domRect.top + scrolledPos.top,
                bottom: domRect.top + scrolledPos.top + (scrolledPos.height || 20),
            };

            const seq = ++loadSeqRef.current;
            lockedRef.current = false;
            setCardState({
                candidate,
                anchorRect,
                loading: true,
                columns: [],
                error: null,
            });

            try {
                const cols = await loadTableHoverColumns(candidate, snapshot);
                if (seq !== loadSeqRef.current) return;
                setCardState((prev) => (
                    prev && prev.candidate.targetKey === candidate.targetKey
                        ? { ...prev, loading: false, columns: cols, error: null }
                        : prev
                ));
            } catch {
                if (seq !== loadSeqRef.current) return;
                setCardState((prev) => (
                    prev && prev.candidate.targetKey === candidate.targetKey
                        ? { ...prev, loading: false, columns: [], error: '加载字段信息失败' }
                        : prev
                ));
            }
        };

        const mouseMoveDisposable = editor.onMouseMove?.((mouseEvent) => {
            if (lockedRef.current || pointerInsideCardRef.current) {
                return;
            }

            // 按住鼠标拖拽选择时忽略
            if (mouseEvent.event?.buttons && mouseEvent.event.buttons !== 0) {
                clearOpenTimer();
                return;
            }

            const editorDom = editor.getDomNode?.();
            if (editorDom?.querySelector('.suggest-widget.visible')) {
                clearOpenTimer();
                return;
            }

            const targetType = mouseEvent.target?.type;
            const position = mouseEvent.target?.position;
            if (targetType !== MONACO_CONTENT_TEXT_TARGET || !position) {
                clearOpenTimer();
                scheduleCloseWithGrace();
                return;
            }

            const model = editor.getModel?.();
            if (!model) {
                clearOpenTimer();
                return;
            }

            const snapshot = getSnapshot();
            const candidate = resolveTableHoverTarget(
                model.getValue(),
                position.lineNumber,
                position.column,
                snapshot,
            );

            if (!candidate) {
                clearOpenTimer();
                scheduleCloseWithGrace();
                return;
            }

            if (cardStateRef.current?.candidate.targetKey === candidate.targetKey) {
                clearCloseTimer();
                return;
            }

            if (pendingTargetKeyRef.current === candidate.targetKey) {
                return;
            }

            clearOpenTimer();
            pendingTargetKeyRef.current = candidate.targetKey;
            openTimerRef.current = window.setTimeout(() => {
                openTimerRef.current = null;
                pendingTargetKeyRef.current = null;
                void openForCandidate(candidate, getSnapshot());
            }, TABLE_HOVER_OPEN_DELAY_MS);
        });

        const mouseLeaveDisposable = editor.onMouseLeave?.(() => {
            clearOpenTimer();
            scheduleCloseWithGrace();
        });

        const contentChangeDisposable = editor.onDidChangeModelContent?.(() => {
            closeCard();
        });

        const scrollDisposable = editor.onDidScrollChange?.(() => {
            clearOpenTimer();
            if (!lockedRef.current) {
                closeCard();
            }
        });

        const selectionDisposable = editor.onDidChangeCursorSelection?.((e) => {
            if (!e.selection.isEmpty() && !lockedRef.current) {
                closeCard();
            }
        });

        return {
            dispose: () => {
                mouseMoveDisposable?.dispose();
                mouseLeaveDisposable?.dispose();
                contentChangeDisposable?.dispose();
                scrollDisposable?.dispose();
                selectionDisposable?.dispose();
                closeCard();
            },
        };
    }, [clearCloseTimer, clearOpenTimer, closeCard, scheduleCloseWithGrace]);

    return {
        tableHoverCardProps: {
            state: cardState,
            onClose: closeCard,
            onMouseEnter: onCardMouseEnter,
            onMouseLeave: onCardMouseLeave,
            onInteractionLockChange,
            onLoadTableDdl,
        } satisfies SqlTableHoverCardControllerProps,
        attachEditor,
        closeCard,
    };
}
