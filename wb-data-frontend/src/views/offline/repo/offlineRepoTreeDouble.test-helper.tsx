import { forwardRef, useImperativeHandle, useState, type ComponentPropsWithoutRef } from 'react';

import type { OfflineRepoTree as RepoTree, OfflineRepoTreeHandle } from './OfflineRepoTree';
import { indexNodesByTreePath } from './repoTreePaths';

type OfflineRepoTreeDoubleProps = ComponentPropsWithoutRef<typeof RepoTree>;

export const OfflineRepoTree = forwardRef<OfflineRepoTreeHandle, OfflineRepoTreeDoubleProps>(
    function OfflineRepoTreeDouble(props, ref) {
        const [search, setSearch] = useState<string | null>(null);
        const [revealedFlowPath, setRevealedFlowPath] = useState<string | null>(null);
        useImperativeHandle(ref, () => ({
            expandAll: () => undefined,
            revealFlow: (apiPath) => setRevealedFlowPath(apiPath),
            setSearch,
        }));
        const nodes = [...indexNodesByTreePath(props.root)].filter(([path, node]) => (
            (!props.directoriesOnly || node.kind === 'DIRECTORY')
            && (!search || path.toLowerCase().includes(search.toLowerCase()))
        ));
        return (
            <div
                data-testid="repo-tree-double"
                data-recent-flows={(props.recentFlowNodes ?? []).map((node) => node.path).join(',')}
                data-revealed-flow={revealedFlowPath ?? ''}
                data-server-search={String(Boolean(props.serverSearchActive))}
            >
                {search && nodes.length === 0 ? <p role="status">{props.noSearchMatchesText ?? '没有匹配的目录'}</p> : null}
                {nodes.map(([path, node]) => (
                    <div key={path} style={{ display: 'inline-flex' }}>
                        {node.kind === 'DIRECTORY' && node.hasChildren && node.children.length === 0 && props.onExpandDirectory ? (
                            <button
                                type="button"
                                aria-label={`展开 ${node.name}`}
                                onClick={() => props.onExpandDirectory?.(node.path)}
                            >
                                expand
                            </button>
                        ) : null}
                        <button
                            type="button"
                            onClick={() => {
                                if (node.kind === 'DIRECTORY') props.onSelectDirectory?.(path);
                            }}
                            onDoubleClick={() => {
                                if (node.kind === 'FLOW') props.onOpenFlow?.(node.path);
                            }}
                            onContextMenu={(event) => {
                                event.preventDefault();
                                if (!props.readonly) props.onContextMenu?.(path, { x: event.clientX, y: event.clientY });
                            }}
                        >
                            {node.name}
                        </button>
                    </div>
                ))}
            </div>
        );
    },
);
