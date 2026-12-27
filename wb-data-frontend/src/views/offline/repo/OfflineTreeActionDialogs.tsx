import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import {
    AlertCircle,
    ArrowLeftRight,
    Copy,
    FileCode2,
    FolderOpen,
    FolderPlus,
    LoaderCircle,
    Pencil,
    Search,
    Trash2,
    X,
} from 'lucide-react';

import {
    getOfflineRepoTreeChildren,
    searchOfflineRepoTree,
    type OfflineCrossGroupDependency,
    type OfflineRepoTreeNode,
    type OfflineRepoTreeResponse,
} from '../../../api/offline';
import { mergeRepoTreeChildren, normalizeFolderApiPath } from './repoTreePaths';
import {
    FLOW_NAME_HELPER_TEXT,
    FLOW_RENAME_NOTICE_TEXT,
    normalizeFlowParentRelativePath,
    validateFlowName,
} from './flowNameValidation';
import { OwnerSelect } from '../../../components/owner/OwnerSelect';
import { Button } from '../../../components/ui/button';
import { ConfirmDialog } from '../../../components/ui/confirm-dialog';
import { DeleteFlowDependencyDialog } from '../schedule/DeleteFlowDependencyDialog';
import { OfflineRepoTree, type OfflineRepoTreeHandle } from './OfflineRepoTree';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '../../../components/ui/dialog';
import { Input } from '../../../components/ui/input';
import {
    Combobox,
    ComboboxContent,
    ComboboxEmpty,
    ComboboxInput,
    ComboboxItem,
    ComboboxTrigger,
} from '../../../components/ui/combobox';
import { POPULAR_TIMEZONES, TIMEZONES, getTimezoneOffset } from '../schedule/ScheduleUtils';
import '../OfflineContextMenu.css';
import './OfflineTreeActionDialogs.css';

interface CreateAction {
    open: boolean;
    name: string;
    parentPath: string;
    groupId?: number | null;
    ownerUserId?: number | null;
    onOwnerUserIdChange?: (userId: number | null) => void;
    timezone?: string;
    crossGroupDependency?: OfflineCrossGroupDependency;
    onCrossGroupDependencyChange?: (value: OfflineCrossGroupDependency) => void;
    pending: boolean;
    error?: string;
    onOpenChange: (open: boolean) => void;
    onNameChange: (name: string) => void;
    onParentPathChange: (path: string) => void;
    onTimezoneChange?: (timezone: string) => void;
    onSubmit: () => void;
}

interface DeleteAction {
    open: boolean;
    name: string;
    pending: boolean;
    onOpenChange: (open: boolean) => void;
    onSubmit: () => void;
}

interface RenameAction {
    open: boolean;
    name: string;
    originalName: string;
    pending: boolean;
    error?: string;
    onOpenChange: (open: boolean) => void;
    onNameChange: (name: string) => void;
    onSubmit: () => void;
}

interface ContextMenuAction {
    open: boolean;
    position: { x: number; y: number } | null;
    node: OfflineRepoTreeNode | null;
    onOpenChange: (open: boolean) => void;
    onCopyFlowName: (node: OfflineRepoTreeNode) => void;
    onOpenNewFlow: (node: OfflineRepoTreeNode) => void;
    onOpenNewFolder: (node: OfflineRepoTreeNode) => void;
    onOpenRenameFlow: (node: OfflineRepoTreeNode) => void;
    onOpenRenameFolder: (node: OfflineRepoTreeNode) => void;
    onOpenTransferFlowOwner?: (node: OfflineRepoTreeNode) => void;
    canTransferFlow?: (node: OfflineRepoTreeNode) => boolean;
    onOpenDeleteFlow: (node: OfflineRepoTreeNode) => void;
    onOpenDeleteFolder: (node: OfflineRepoTreeNode) => void;
}

interface OfflineTreeActionDialogsProps {
    repoTree: OfflineRepoTreeResponse | null;
    canWrite: boolean;
    createFlow: CreateAction;
    createFolder: CreateAction;
    deleteFlow: DeleteAction & { groupId: number | null; path: string; error?: string };
    deleteFolder: DeleteAction;
    renameFlow: RenameAction;
    renameFolder: RenameAction;
    contextMenu: ContextMenuAction;
}

/**
 * 任务名称的本地校验状态：
 * - 未交互（空输入）时不显示红色错误，只保留常驻说明文案；
 * - 一旦用户输入过内容或尝试提交，非法名称立即内联报错，名称变合法后错误立刻消失。
 */
function useNameValidationState(isFlow: boolean, open: boolean, name: string) {
    const [nameTouched, setNameTouched] = useState(false);
    const [submitAttempted, setSubmitAttempted] = useState(false);

    useEffect(() => {
        if (!open) {
            setNameTouched(false);
            setSubmitAttempted(false);
        }
    }, [open]);

    const nameValidationError = isFlow ? validateFlowName(name) : null;
    // 任务名称不做裁剪：只有空串算「未填写」，空白与首尾空格都属于非法值，需立即报错。
    const showNameValidationError = Boolean(
        nameValidationError && (name !== '' || nameTouched || submitAttempted),
    );

    return { setNameTouched, setSubmitAttempted, nameValidationError, showNameValidationError };
}

function PathPicker({
    groupId,
    rootNode,
    selectedPath,
    onSelect,
}: {
    groupId?: number;
    rootNode: OfflineRepoTreeNode;
    selectedPath: string;
    onSelect: (path: string) => void;
}) {
    const [search, setSearch] = useState('');
    const [debouncedSearch, setDebouncedSearch] = useState('');
    const [lazyRoot, setLazyRoot] = useState<OfflineRepoTreeNode>(rootNode);
    const [loadingDirs, setLoadingDirs] = useState<ReadonlySet<string>>(() => new Set());
    const [serverSearchRoot, setServerSearchRoot] = useState<OfflineRepoTreeNode | null>(null);
    const treeRef = useRef<OfflineRepoTreeHandle>(null);
    const composingRef = useRef(false);
    const loadedDirsRef = useRef<Set<string>>(new Set());
    const searchSeqRef = useRef(0);

    const initialSelectedRef = useRef(selectedPath);
    initialSelectedRef.current = selectedPath;

    useEffect(() => {
        setLazyRoot(rootNode);
        loadedDirsRef.current.clear();
        const initialPath = initialSelectedRef.current;
        if (initialPath && groupId && typeof getOfflineRepoTreeChildren === 'function') {
            const revealApiPath = initialPath.startsWith('_flows')
                ? initialPath
                : `_flows/${initialPath.replace(/^\/+|\/+$/g, '')}`;
            void getOfflineRepoTreeChildren(groupId, {
                parentPath: '_flows',
                revealPath: revealApiPath,
                directoriesOnly: true,
                includeRecent: false,
            }).then((res) => {
                if (!res?.childrenByParent) return;
                Object.keys(res.childrenByParent).forEach((k) => {
                    loadedDirsRef.current.add(normalizeFolderApiPath(k));
                });
                setLazyRoot((prev) => mergeRepoTreeChildren(prev, res.childrenByParent));
            }).catch(() => undefined);
        }
    }, [groupId, rootNode]);

    useEffect(() => {
        const trimmed = search.trim();
        if (!trimmed) {
            setDebouncedSearch('');
            return undefined;
        }
        const timer = window.setTimeout(() => {
            setDebouncedSearch(trimmed);
        }, 250);
        return () => window.clearTimeout(timer);
    }, [search]);

    useEffect(() => {
        if (!debouncedSearch || !groupId || typeof searchOfflineRepoTree !== 'function') {
            setServerSearchRoot(null);
            return;
        }
        const seq = ++searchSeqRef.current;
        void searchOfflineRepoTree(groupId, {
            keyword: debouncedSearch,
            directoriesOnly: true,
            limit: 200,
        }).then((res) => {
            if (searchSeqRef.current !== seq) return;
            if (res?.root) {
                setServerSearchRoot(res.root);
            }
        }).catch(() => {
            if (searchSeqRef.current === seq) setServerSearchRoot(null);
        });
    }, [debouncedSearch, groupId]);

    const handleExpandDirectory = useCallback((dirApiPath: string) => {
        if (!groupId || typeof getOfflineRepoTreeChildren !== 'function') return;
        const normalizedDir = normalizeFolderApiPath(dirApiPath);
        if (loadedDirsRef.current.has(normalizedDir)) return;
        setLoadingDirs((prev) => new Set(prev).add(normalizedDir));
        void getOfflineRepoTreeChildren(groupId, {
            parentPath: normalizedDir,
            directoriesOnly: true,
            includeRecent: false,
        }).then((res) => {
            if (!res) return;
            const byParent = res.childrenByParent ?? { [normalizedDir]: res.children ?? [] };
            Object.keys(byParent).forEach((k) => loadedDirsRef.current.add(normalizeFolderApiPath(k)));
            setLazyRoot((prev) => mergeRepoTreeChildren(prev, byParent));
        }).finally(() => {
            setLoadingDirs((prev) => {
                const next = new Set(prev);
                next.delete(normalizedDir);
                return next;
            });
        });
    }, [groupId]);

    const applySearch = (value: string) => {
        if (!serverSearchRoot) {
            treeRef.current?.setSearch(value.trim() ? value.trim() : null);
        }
    };
    const serverSearchActive = Boolean(serverSearchRoot && debouncedSearch);

    return (
        <div className="offline-path-picker">
            <div className="offline-path-search-wrap">
                <Search size={13} className="offline-path-search-icon" aria-hidden="true" />
                <Input
                    placeholder="搜索目录..."
                    value={search}
                    onCompositionStart={() => { composingRef.current = true; }}
                    onCompositionEnd={(event) => {
                        composingRef.current = false;
                        applySearch(event.currentTarget.value);
                    }}
                    onChange={(event) => {
                        setSearch(event.target.value);
                        if (!composingRef.current) {
                            applySearch(event.target.value);
                        }
                    }}
                    onKeyDown={(event) => {
                        if (event.key === 'Enter') {
                            event.preventDefault();
                        }
                    }}
                    className="offline-path-search-input"
                />
                {search ? (
                    <button
                        type="button"
                        className="offline-path-search-clear"
                        aria-label="清空目录搜索"
                        onClick={() => {
                            setSearch('');
                            setDebouncedSearch('');
                            setServerSearchRoot(null);
                            treeRef.current?.setSearch(null);
                        }}
                    >
                        <X size={12} aria-hidden="true" />
                    </button>
                ) : null}
            </div>
            <div className="offline-path-tree-box">
                <button
                    type="button"
                    className={`offline-tree-row is-directory${!selectedPath ? ' is-active' : ''}`}
                    title={rootNode.name}
                    style={{ paddingLeft: 12 }}
                    onClick={() => onSelect('')}
                >
                    <span className="offline-tree-row-icon"><FolderOpen size={13} /></span>
                    <span className="offline-tree-row-label">{rootNode.name}</span>
                </button>
                <div className="offline-path-tree-scroll">
                    <OfflineRepoTree
                        ref={treeRef}
                        root={serverSearchActive && serverSearchRoot ? serverSearchRoot : lazyRoot}
                        dataKey={groupId ?? 'path-picker'}
                        directoriesOnly
                        readonly
                        canWrite={false}
                        loadingDirs={loadingDirs}
                        serverSearchActive={serverSearchActive}
                        selectedTreePath={selectedPath ? `${selectedPath}/` : null}
                        onExpandDirectory={handleExpandDirectory}
                        onSelectDirectory={(treePath) => onSelect(treePath.replace(/\/+$/, ''))}
                    />
                </div>
            </div>
        </div>
    );
}

function CreateDialog({
    kind,
    action,
    repoTree,
}: {
    kind: '任务' | '文件夹';
    action: CreateAction;
    repoTree: OfflineRepoTreeResponse | null;
}) {
    const [tzQuery, setTzQuery] = useState('');
    const [dialogEl, setDialogEl] = useState<HTMLDivElement | null>(null);
    const filteredTimezones = useMemo(() => {
        const q = tzQuery.toLowerCase().trim();
        const base = q
            ? TIMEZONES.filter((tz) => tz.toLowerCase().includes(q))
            : TIMEZONES;
        const popularSet = new Set(POPULAR_TIMEZONES);
        return {
            popular: q ? [] : POPULAR_TIMEZONES,
            rest: q ? base : base.filter((tz) => !popularSet.has(tz)),
        };
    }, [tzQuery]);

    useEffect(() => {
        if (!action.open) {
            setTzQuery('');
        }
    }, [action.open]);

    const close = () => {
        action.onOpenChange(false);
        action.onNameChange('');
        action.onParentPathChange('');
        setTzQuery('');
    };
    const isFlow = kind === '任务';
    const nameInputId = isFlow ? 'new-flow-name' : 'new-folder-name';
    const nameHelpId = `${nameInputId}-help`;
    const nameErrorId = `${nameInputId}-error`;
    const {
        setNameTouched,
        setSubmitAttempted,
        nameValidationError,
        showNameValidationError,
    } = useNameValidationState(isFlow, action.open, action.name);
    // 任务的错误只有一处出口：名称输入框下方的内联提示（保证同时只有一个 role="alert"）。
    const inlineFieldError = isFlow
        ? (showNameValidationError ? nameValidationError : null) ?? (action.error || null)
        : null;
    const cleanParentPath = normalizeFlowParentRelativePath(action.parentPath);
    const rootName = repoTree?.root.name ?? '根目录';
    const selectedPathLabel = cleanParentPath ? `已选：${cleanParentPath}` : `默认：${rootName}`;
    const previewName = isFlow ? action.name : action.name.trim();
    const previewSegments = [rootName, cleanParentPath, previewName].filter((segment) => segment !== '');
    const previewText = previewSegments.join(' / ');

    const ownerField = isFlow && action.onOwnerUserIdChange ? (
        <div className="offline-create-field">
            <div className="offline-create-label-row">
                <label htmlFor="new-flow-owner" className="offline-create-label">
                    负责人
                </label>
            </div>
            <OwnerSelect
                id="new-flow-owner"
                ariaLabel="负责人"
                className="offline-create-select"
                groupId={action.groupId ?? undefined}
                value={action.ownerUserId}
                onChange={action.onOwnerUserIdChange}
                disabled={action.pending}
                menuContainer={dialogEl}
            />
        </div>
    ) : null;

    const timezoneField = isFlow && action.onTimezoneChange ? (
        <div className="offline-create-field">
            <div className="offline-create-label-row">
                <label htmlFor="new-flow-timezone" className="offline-create-label">
                    运行时区
                </label>
            </div>
            <Combobox
                value={action.timezone || 'Asia/Shanghai'}
                onInputValueChange={setTzQuery}
                onValueChange={(value) => {
                    if (value) {
                        action.onTimezoneChange?.(value);
                        setTzQuery('');
                    }
                }}
                disabled={action.pending}
            >
                <div className="offline-combobox-wrapper">
                    <ComboboxInput
                        id="new-flow-timezone"
                        aria-label="运行时区"
                        placeholder=""
                        disabled={action.pending}
                    />
                    <ComboboxTrigger />
                </div>
                <ComboboxContent container={dialogEl}>
                    {filteredTimezones.popular.map((tz) => (
                        <ComboboxItem key={tz} value={tz}>
                            <span className="offline-tz-name">{tz}</span>
                            <span className="offline-tz-offset">{getTimezoneOffset(tz)}</span>
                        </ComboboxItem>
                    ))}
                    {filteredTimezones.popular.length > 0 && filteredTimezones.rest.length > 0 && (
                        <div className="offline-tz-divider" />
                    )}
                    {filteredTimezones.rest.map((tz) => (
                        <ComboboxItem key={tz} value={tz}>
                            <span className="offline-tz-name">{tz}</span>
                            <span className="offline-tz-offset">{getTimezoneOffset(tz)}</span>
                        </ComboboxItem>
                    ))}
                    {filteredTimezones.popular.length === 0 && filteredTimezones.rest.length === 0 && (
                        <ComboboxEmpty>未找到匹配的时区</ComboboxEmpty>
                    )}
                </ComboboxContent>
            </Combobox>
        </div>
    ) : null;

    return (
        <Dialog open={action.open} onOpenChange={(open) => {
            action.onOpenChange(open);
            if (!open) {
                action.onNameChange('');
                action.onParentPathChange('');
                setTzQuery('');
            }
        }}>
            <DialogContent ref={setDialogEl} className="offline-create-dialog" style={{ maxWidth: isFlow ? '540px' : '460px' }}>
                <DialogHeader>
                    <DialogTitle>新建{kind}</DialogTitle>
                    <DialogDescription>
                        {isFlow ? '创建空白离线任务，配置基础属性与存储位置' : '输入文件夹名称，将在指定路径下创建文件夹'}
                    </DialogDescription>
                </DialogHeader>
                <form
                    className="offline-create-form"
                    onSubmit={(event) => {
                        event.preventDefault();
                        if (action.pending) return;
                        if (isFlow) {
                            if (nameValidationError) {
                                setSubmitAttempted(true);
                                setNameTouched(true);
                                return;
                            }
                            if (action.name === '') return;
                        } else if (!action.name.trim()) {
                            return;
                        }
                        action.onSubmit();
                    }}
                >
                    <div className="dialog-body">
                        {!isFlow && action.error ? (
                            <div className="offline-create-error" role="alert">
                                <AlertCircle size={15} className="offline-create-error-icon" aria-hidden="true" />
                                <span>{action.error}</span>
                            </div>
                        ) : null}
                        <div className="offline-create-field">
                            <div className="offline-create-label-row">
                                <label htmlFor={nameInputId} className="offline-create-label">
                                    <span>{isFlow ? '任务名称' : '文件夹名称'}</span>
                                    <span className="offline-create-required" aria-hidden="true">*</span>
                                </label>
                            </div>
                            <Input
                                id={nameInputId}
                                value={action.name}
                                onChange={(event) => action.onNameChange(event.target.value)}
                                onBlur={isFlow ? () => setNameTouched(true) : undefined}
                                placeholder={isFlow ? '例如：daily_user_stats' : '例如：data_pipeline'}
                                autoFocus
                                className="offline-create-input"
                                aria-label={isFlow ? '任务名称' : undefined}
                                aria-invalid={inlineFieldError ? true : undefined}
                                aria-describedby={isFlow ? (inlineFieldError ? `${nameHelpId} ${nameErrorId}` : nameHelpId) : undefined}
                            />
                            {isFlow ? (
                                <>
                                    {inlineFieldError ? (
                                        <p id={nameErrorId} className="offline-create-field-error" role="alert">{inlineFieldError}</p>
                                    ) : null}
                                    <p id={nameHelpId} className="offline-create-field-help">{FLOW_NAME_HELPER_TEXT}</p>
                                </>
                            ) : null}
                        </div>
                        {ownerField && timezoneField ? (
                            <div className="offline-create-row-2col">
                                {ownerField}
                                {timezoneField}
                            </div>
                        ) : (
                            <>
                                {ownerField}
                                {timezoneField}
                            </>
                        )}
                        {isFlow && action.onCrossGroupDependencyChange ? (
                            <label className="offline-create-switch-row">
                                <span className="offline-create-switch-copy">
                                    <span className="offline-create-switch-title">允许被其他项目组依赖</span>
                                    <span className="offline-create-switch-hint">关闭后，同项目组仍可依赖此任务</span>
                                </span>
                                <button
                                    type="button"
                                    role="switch"
                                    aria-label="允许被其他项目组依赖"
                                    aria-checked={action.crossGroupDependency !== 'DENY'}
                                    disabled={action.pending}
                                    className="offline-switch"
                                    onClick={() => action.onCrossGroupDependencyChange?.(action.crossGroupDependency === 'DENY' ? 'ALLOW' : 'DENY')}
                                >
                                    <span className="offline-switch-thumb" aria-hidden="true" />
                                </button>
                            </label>
                        ) : null}
                        <div className="offline-create-field">
                            <div className="offline-create-label-row">
                                <span className="offline-create-label">存储路径</span>
                                <span className="offline-create-selected-path" title={selectedPathLabel}>
                                    {selectedPathLabel}
                                </span>
                            </div>
                            {repoTree ? (
                                <PathPicker
                                    groupId={repoTree.groupId}
                                    rootNode={repoTree.root}
                                    selectedPath={action.parentPath}
                                    onSelect={action.onParentPathChange}
                                />
                            ) : (
                                <div style={{ padding: '12px', color: 'var(--color-text-secondary)', fontSize: '0.84rem' }}>加载目录树中...</div>
                            )}
                            {previewName ? (
                                <div className="offline-create-path-preview" title={previewText}>
                                    <span className="offline-create-path-preview-label">生成路径：</span>
                                    <code>{previewText}</code>
                                </div>
                            ) : null}
                        </div>
                    </div>
                    <DialogFooter>
                        <Button type="button" variant="outline" size="sm" onClick={close} disabled={action.pending}>取消</Button>
                        <Button
                            type="submit"
                            variant="default"
                            size="sm"
                            disabled={isFlow
                                ? (action.name === '' || action.pending || Boolean(nameValidationError))
                                : (!action.name.trim() || action.pending)}
                        >
                            {action.pending ? <LoaderCircle size={14} className="offline-spin" /> : null}
                            {action.pending ? '创建中…' : '创建'}
                        </Button>
                    </DialogFooter>
                </form>
            </DialogContent>
        </Dialog>
    );
}

function RenameDialog({ kind, action }: { kind: '任务' | '文件夹'; action: RenameAction }) {
    const isFlow = kind === '任务';
    const nameInputId = isFlow ? 'rename-flow-name' : 'rename-folder-name';
    const nameHelpId = `${nameInputId}-help`;
    const nameErrorId = `${nameInputId}-error`;
    const {
        setNameTouched,
        setSubmitAttempted,
        nameValidationError,
        showNameValidationError,
    } = useNameValidationState(isFlow, action.open, action.name);
    // 只有一个错误出口：名称输入框下方的内联提示。
    const fieldError = isFlow
        ? (showNameValidationError ? nameValidationError : null) ?? (action.error || null)
        : (action.error || null);

    return (
        <Dialog
            open={action.open}
            onOpenChange={(open) => {
                if (!open && action.pending) return;
                action.onOpenChange(open);
            }}
        >
            <DialogContent
                className="offline-create-dialog"
                style={{ maxWidth: '420px' }}
                hideClose={action.pending}
                onEscapeKeyDown={(event) => {
                    if (action.pending) event.preventDefault();
                }}
                onPointerDownOutside={(event) => {
                    if (action.pending) event.preventDefault();
                }}
                onInteractOutside={(event) => {
                    if (action.pending) event.preventDefault();
                }}
            >
                <DialogHeader>
                    <DialogTitle>重命名{kind}</DialogTitle>
                    <DialogDescription>将{kind === '任务' ? '' : '文件夹'}「{action.originalName}」重命名为：</DialogDescription>
                </DialogHeader>
                <form
                    className="offline-create-form"
                    onSubmit={(event) => {
                        event.preventDefault();
                        if (action.pending) return;
                        if (isFlow) {
                            if (nameValidationError) {
                                setSubmitAttempted(true);
                                setNameTouched(true);
                                return;
                            }
                            if (action.name === '') return;
                        } else if (!action.name.trim()) {
                            return;
                        }
                        action.onSubmit();
                    }}
                >
                    <div className="dialog-body" style={{ marginTop: 12 }}>
                        <div className="offline-create-field">
                            <div className="offline-create-label-row">
                                <label htmlFor={nameInputId} className="offline-create-label">
                                    <span>{isFlow ? '任务名称' : '文件夹名称'}</span>
                                    <span className="offline-create-required" aria-hidden="true">*</span>
                                </label>
                            </div>
                            <Input
                                id={nameInputId}
                                value={action.name}
                                onChange={(event) => action.onNameChange(event.target.value)}
                                onBlur={isFlow ? () => setNameTouched(true) : undefined}
                                autoFocus
                                placeholder={isFlow ? '例如：daily_user_stats' : '例如：data_pipeline'}
                                className="offline-create-input"
                                aria-label={isFlow ? '任务名称' : undefined}
                                aria-invalid={fieldError ? true : undefined}
                                aria-describedby={isFlow ? (fieldError ? `${nameHelpId} ${nameErrorId}` : nameHelpId) : undefined}
                            />
                            {fieldError ? (
                                <p id={nameErrorId} className="offline-create-field-error" role="alert">{fieldError}</p>
                            ) : null}
                            {isFlow ? (
                                <p id={nameHelpId} className="offline-create-field-help">{FLOW_RENAME_NOTICE_TEXT}</p>
                            ) : null}
                        </div>
                    </div>
                    <DialogFooter>
                        <Button type="button" variant="outline" size="sm" onClick={() => action.onOpenChange(false)} disabled={action.pending}>取消</Button>
                        <Button
                            type="submit"
                            variant="default"
                            size="sm"
                            disabled={isFlow
                                ? (action.name === '' || action.pending || Boolean(nameValidationError))
                                : (!action.name.trim() || action.pending)}
                        >
                            {action.pending ? <LoaderCircle size={14} className="offline-spin" /> : null}
                            {action.pending ? '重命名中…' : '重命名'}
                        </Button>
                    </DialogFooter>
                </form>
            </DialogContent>
        </Dialog>
    );
}

export function OfflineTreeActionDialogs({
    repoTree,
    canWrite,
    createFlow,
    createFolder,
    deleteFlow,
    deleteFolder,
    renameFlow,
    renameFolder,
    contextMenu,
}: OfflineTreeActionDialogsProps) {
    const node = contextMenu.node;
    const menuRef = useRef<HTMLDivElement>(null);
    useLayoutEffect(() => {
        if (!contextMenu.open || !contextMenu.position || !menuRef.current) return;
        const menu = menuRef.current;
        const rect = menu.getBoundingClientRect();
        menu.style.left = `${Math.max(8, Math.min(contextMenu.position.x, window.innerWidth - rect.width - 8))}px`;
        menu.style.top = `${Math.max(8, Math.min(contextMenu.position.y, window.innerHeight - rect.height - 8))}px`;
        menu.querySelector('button')?.focus();
    }, [contextMenu.open, contextMenu.position]);

    return (
        <>
            <CreateDialog kind="任务" action={createFlow} repoTree={repoTree} />
            <CreateDialog kind="文件夹" action={createFolder} repoTree={repoTree} />

            {deleteFlow.open && deleteFlow.groupId ? (
                <DeleteFlowDependencyDialog
                    key={`${deleteFlow.groupId}:${deleteFlow.path}`}
                    groupId={deleteFlow.groupId}
                    path={deleteFlow.path}
                    name={deleteFlow.name}
                    pending={deleteFlow.pending}
                    error={deleteFlow.error}
                    onOpenChange={deleteFlow.onOpenChange}
                    onSubmit={deleteFlow.onSubmit}
                />
            ) : null}
            <ConfirmDialog
                open={deleteFolder.open}
                onOpenChange={(open) => { if (!deleteFolder.pending) deleteFolder.onOpenChange(open); }}
                title="确认删除文件夹"
                description={`确定要删除文件夹「${deleteFolder.name}」吗？其下所有内容都将被物理删除，此操作不可恢复。`}
                confirmText="删除"
                cancelText="取消"
                variant="destructive"
                icon="warning"
                isLoading={deleteFolder.pending}
                onConfirm={deleteFolder.onSubmit}
            />

            <RenameDialog kind="文件夹" action={renameFolder} />
            <RenameDialog kind="任务" action={renameFlow} />

            {contextMenu.open && contextMenu.position ? (
                <div
                    ref={menuRef}
                    className="offline-context-menu"
                    style={{ position: 'fixed', left: contextMenu.position.x, top: contextMenu.position.y }}
                    onClick={(event) => event.stopPropagation()}
                >
                    {(node?.kind === 'DIRECTORY' || node?.kind === 'ROOT') && canWrite ? (
                        <>
                            <button type="button" className="offline-context-menu-item" onClick={() => contextMenu.onOpenNewFlow(node)}>
                                <FileCode2 size={13} />新建任务
                            </button>
                            <button type="button" className="offline-context-menu-item" onClick={() => contextMenu.onOpenNewFolder(node)}>
                                <FolderPlus size={13} />新建文件夹
                            </button>
                            {node.kind === 'DIRECTORY' ? (
                                <>
                                    <div className="offline-context-menu-separator" />
                                    <button type="button" className="offline-context-menu-item" onClick={() => contextMenu.onOpenRenameFolder(node)}>
                                        <Pencil size={13} />重命名
                                    </button>
                                    <button type="button" className="offline-context-menu-item danger" onClick={() => contextMenu.onOpenDeleteFolder(node)}>
                                        <Trash2 size={13} />删除
                                    </button>
                                </>
                            ) : null}
                        </>
                    ) : null}
                    {node?.kind === 'FLOW' ? (
                        <>
                            <button type="button" className="offline-context-menu-item" onClick={() => contextMenu.onCopyFlowName(node)}>
                                <Copy size={13} />复制任务名称
                            </button>
                            {canWrite ? (
                                <>
                                    <div className="offline-context-menu-separator" />
                                    <button type="button" className="offline-context-menu-item" onClick={() => contextMenu.onOpenRenameFlow(node)}>
                                        <Pencil size={13} />重命名
                                    </button>
                                    {contextMenu.onOpenTransferFlowOwner && (!contextMenu.canTransferFlow || contextMenu.canTransferFlow(node)) ? (
                                        <button type="button" className="offline-context-menu-item" onClick={() => contextMenu.onOpenTransferFlowOwner!(node)}>
                                            <ArrowLeftRight size={13} />转移负责人
                                        </button>
                                    ) : null}
                                    <button type="button" className="offline-context-menu-item danger" onClick={() => contextMenu.onOpenDeleteFlow(node)}>
                                        <Trash2 size={13} />删除
                                    </button>
                                </>
                            ) : null}
                        </>
                    ) : null}
                </div>
            ) : null}

            {contextMenu.open ? (
                <div
                    className="offline-context-menu-backdrop"
                    onClick={() => contextMenu.onOpenChange(false)}
                    onContextMenu={(event) => {
                        event.preventDefault();
                        contextMenu.onOpenChange(false);
                    }}
                />
            ) : null}
        </>
    );
}
