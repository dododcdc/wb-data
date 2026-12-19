import type { OfflineFlowDocument, OfflineRepoTreeNode } from '../../../api/offline';

const FLOWS_PREFIX = '_flows/';
const FLOW_FILE_SUFFIX = '/flow.yaml';

export const RECENT_FLOWS_DIR_NAME = '最近操作';
export const RECENT_FLOWS_DIR_PATH = `${RECENT_FLOWS_DIR_NAME}/`;
export const MAX_RECENT_FLOWS = 5;

function stripFlowsPrefix(path: string): string {
    return path.startsWith(FLOWS_PREFIX) ? path.slice(FLOWS_PREFIX.length) : path;
}

export function isRecentFlowsTreePath(treePath: string): boolean {
    return treePath === RECENT_FLOWS_DIR_PATH || treePath.startsWith(RECENT_FLOWS_DIR_PATH);
}

export function getAncestorDirectoryTreePaths(treePath: string): string[] {
    const segments = treePath.replace(/\/+$/, '').split('/').filter(Boolean);
    const ancestors: string[] = [];
    for (let index = 0; index < segments.length - 1; index += 1) {
        ancestors.push(`${segments.slice(0, index + 1).join('/')}/`);
    }
    return ancestors;
}

export function prependRecentFlowPath(
    recentFlowPaths: readonly string[] | undefined,
    flowPath: string,
): string[] {
    const current = recentFlowPaths ?? [];
    if (
        current[0] === flowPath
        && current.length <= MAX_RECENT_FLOWS
        && current.indexOf(flowPath, 1) === -1
    ) {
        return current as string[];
    }
    return [flowPath, ...current.filter((item) => item !== flowPath)].slice(0, MAX_RECENT_FLOWS);
}

export function toTreePath(node: OfflineRepoTreeNode): string {
    if (node.kind === 'FLOW') {
        return stripFlowsPrefix(node.path.endsWith(FLOW_FILE_SUFFIX)
            ? node.path.slice(0, -FLOW_FILE_SUFFIX.length)
            : node.path);
    }
    return `${stripFlowsPrefix(node.path)}/`;
}

export function isDirectoryTreePath(treePath: string): boolean {
    return treePath.endsWith('/');
}

export function treePathToFlowApiPath(treePath: string): string {
    return `${FLOWS_PREFIX}${treePath}${FLOW_FILE_SUFFIX}`;
}

export function treePathToFolderApiPath(treePath: string): string {
    const trimmed = treePath.replace(/\/+$/, '');
    return trimmed ? `${FLOWS_PREFIX}${trimmed}` : '_flows';
}

export function normalizeFolderApiPath(apiPath: string | null | undefined): string {
    const trimmed = (apiPath ?? '').trim().replace(/^\/+|\/+$/g, '');
    return trimmed || '_flows';
}

export function getParentFolderApiPath(apiPath: string): string {
    const normalized = apiPath.trim().replace(/^\/+|\/+$/g, '');
    if (!normalized || normalized === '_flows') return '_flows';
    const withoutFlowSuffix = normalized.endsWith(FLOW_FILE_SUFFIX)
        ? normalized.slice(0, -FLOW_FILE_SUFFIX.length)
        : normalized;
    const lastSlash = withoutFlowSuffix.lastIndexOf('/');
    if (lastSlash <= 0) return '_flows';
    const parent = withoutFlowSuffix.slice(0, lastSlash);
    return parent.startsWith('_flows') ? parent : '_flows';
}

export function getAncestorFolderApiPaths(apiPath: string): string[] {
    const normalized = apiPath.trim().replace(/^\/+|\/+$/g, '');
    if (!normalized) return ['_flows'];
    const withoutFlowSuffix = normalized.endsWith(FLOW_FILE_SUFFIX)
        ? normalized.slice(0, -FLOW_FILE_SUFFIX.length)
        : normalized;
    const isFlow = normalized.endsWith(FLOW_FILE_SUFFIX);
    const segments = withoutFlowSuffix.split('/').filter(Boolean);
    if (segments[0] !== '_flows') return ['_flows'];
    const limit = isFlow ? Math.max(1, segments.length - 1) : segments.length;
    const result: string[] = [];
    for (let i = 1; i <= limit; i += 1) {
        result.push(segments.slice(0, i).join('/'));
    }
    return result;
}

export function mergeRepoTreeChildren(
    root: OfflineRepoTreeNode,
    childrenByParent: Record<string, OfflineRepoTreeNode[]>,
): OfflineRepoTreeNode {
    const normalizedUpdates = new Map<string, OfflineRepoTreeNode[]>();
    Object.entries(childrenByParent).forEach(([key, value]) => {
        normalizedUpdates.set(normalizeFolderApiPath(key), value ?? []);
    });
    if (normalizedUpdates.size === 0) return root;

    const visit = (node: OfflineRepoTreeNode): OfflineRepoTreeNode => {
        if (node.kind === 'FLOW') return node;
        const dirKey = node.kind === 'ROOT' ? '_flows' : normalizeFolderApiPath(node.path);
        const existingByPath = new Map<string, OfflineRepoTreeNode>();
        (node.children ?? []).forEach((child) => {
            existingByPath.set(child.path, child);
        });

        const updatedChildren = normalizedUpdates.get(dirKey);
        if (updatedChildren !== undefined) {
            const nextChildren = updatedChildren.map((incoming) => {
                if (incoming.kind === 'FLOW') return incoming;
                const incomingKey = normalizeFolderApiPath(incoming.path);
                if (normalizedUpdates.has(incomingKey)) {
                    return visit(incoming);
                }
                const existing = existingByPath.get(incoming.path);
                if (
                    existing
                    && existing.kind === 'DIRECTORY'
                    && existing.children.length > 0
                    && incoming.children.length === 0
                    && incoming.hasChildren !== false
                ) {
                    return visit({ ...incoming, children: existing.children });
                }
                return incoming;
            });
            return {
                ...node,
                children: nextChildren,
                hasChildren: nextChildren.length > 0,
            };
        }

        let changed = false;
        const nextChildren = (node.children ?? []).map((child) => {
            const nextChild = visit(child);
            if (nextChild !== child) changed = true;
            return nextChild;
        });
        return changed ? { ...node, children: nextChildren, hasChildren: nextChildren.length > 0 } : node;
    };

    return visit(root);
}

export function flowApiPathToTreePath(apiPath: string): string {
    const stripped = apiPath.endsWith(FLOW_FILE_SUFFIX)
        ? apiPath.slice(0, -FLOW_FILE_SUFFIX.length)
        : apiPath;
    return stripFlowsPrefix(stripped);
}

export function moveTreePath(sourcePath: string, targetDirPath: string | null): string {
    const directory = isDirectoryTreePath(sourcePath);
    const trimmed = sourcePath.replace(/\/+$/, '');
    const basename = trimmed.slice(trimmed.lastIndexOf('/') + 1);
    const targetPrefix = targetDirPath ?? '';
    return `${targetPrefix}${basename}${directory ? '/' : ''}`;
}

export function flattenRepoTreePaths(root: OfflineRepoTreeNode): string[] {
    const paths: string[] = [];
    const walk = (node: OfflineRepoTreeNode) => {
        node.children.forEach((child) => {
            paths.push(toTreePath(child));
            walk(child);
        });
    };
    walk(root);
    return paths;
}

export function indexNodesByTreePath(
    root: OfflineRepoTreeNode,
    recentFlowPaths?: readonly string[],
): Map<string, OfflineRepoTreeNode> {
    const index = new Map<string, OfflineRepoTreeNode>();
    const walk = (node: OfflineRepoTreeNode) => {
        node.children.forEach((child) => {
            index.set(toTreePath(child), child);
            walk(child);
        });
    };
    walk(root);
    if (recentFlowPaths && recentFlowPaths.length > 0) {
        recentFlowPaths.slice(0, MAX_RECENT_FLOWS).forEach((apiPath) => {
            const node = index.get(flowApiPathToTreePath(apiPath));
            if (node?.kind === 'FLOW') {
                const recentTreePath = `${RECENT_FLOWS_DIR_PATH}${node.name}`;
                if (!index.has(recentTreePath)) {
                    index.set(recentTreePath, node);
                }
            }
        });
    }
    return index;
}

export function buildRepoTreeEntries(
    root: OfflineRepoTreeNode,
    options?: {
        directoriesOnly?: boolean;
        recentFlowPaths?: readonly string[];
    },
): { paths: string[]; nodeIndex: Map<string, OfflineRepoTreeNode> } {
    const directoriesOnly = options?.directoriesOnly ?? false;
    const allPaths = flattenRepoTreePaths(root);
    if (directoriesOnly) {
        return {
            paths: allPaths.filter(isDirectoryTreePath),
            nodeIndex: indexNodesByTreePath(root),
        };
    }
    const nodeIndex = indexNodesByTreePath(root);
    const recentItemPaths: string[] = [];
    (options?.recentFlowPaths ?? []).slice(0, MAX_RECENT_FLOWS).forEach((apiPath) => {
        const node = nodeIndex.get(flowApiPathToTreePath(apiPath));
        if (node?.kind === 'FLOW') {
            const recentTreePath = `${RECENT_FLOWS_DIR_PATH}${node.name}`;
            if (!nodeIndex.has(recentTreePath)) {
                nodeIndex.set(recentTreePath, node);
                recentItemPaths.push(recentTreePath);
            }
        }
    });
    return {
        paths: recentItemPaths.length > 0
            ? [RECENT_FLOWS_DIR_PATH, ...recentItemPaths, ...allPaths]
            : allPaths,
        nodeIndex,
    };
}

export function updateRepoTreeFlowStatus(root: OfflineRepoTreeNode, document: OfflineFlowDocument): OfflineRepoTreeNode {
    if (root.kind === 'FLOW' && root.path === document.path) {
        const scheduleState = document.schedule ? document.schedule.enabled ? 'ENABLED' : 'DISABLED' : 'NONE';
        const schedulePeriod = document.schedule?.period ?? null;
        const dependencyCount = document.dependencyConfig?.dependencies.length ?? 0;
        if (root.scheduleState === scheduleState && root.schedulePeriod === schedulePeriod && root.dependencyCount === dependencyCount) return root;
        return { ...root, scheduleState, schedulePeriod, dependencyCount };
    }
    const children = root.children.map((child) => updateRepoTreeFlowStatus(child, document));
    return children.some((child, index) => child !== root.children[index]) ? { ...root, children } : root;
}
