import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
    ReactFlow,
    Background,
    Controls,
    useNodesState,
    useEdgesState,
    addEdge,
    reconnectEdge,
    type Node,
    type Edge,
    type Connection,
    type OnConnect,
    type NodeTypes,
    type OnNodesChange,
    type OnEdgesChange,
    BackgroundVariant,
    useReactFlow,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import { Copy, Network, Pencil, Trash2 } from 'lucide-react';
import { Tooltip, TooltipContent, TooltipTrigger } from '../../../components/ui/tooltip';
import { FlowCanvasNode, type FlowCanvasNodeData } from './FlowCanvasNode';
import { wouldCreateCycle, autoLayout } from './dagUtils';
import type { OfflineFlowDocument, OfflineFlowNode, OfflineFlowNodeKind } from '../../../api/offline';
import { isOfflineFlowNodeKind } from './offlineNodeKinds';
import '../OfflineContextMenu.css';

/**
 * 根据节点数量动态计算 fitView 的 padding 值
 * 节点越少，padding 越大，留白越多
 */
function calculateFitPadding(nodeCount: number): number {
    if (nodeCount <= 1) return 0.7;
    if (nodeCount <= 2) return 0.5;
    if (nodeCount <= 4) return 0.4;
    if (nodeCount <= 8) return 0.3;
    if (nodeCount <= 15) return 0.2;
    return 0.15;
}


const nodeTypes: NodeTypes = {
    flowNode: FlowCanvasNode,
};

interface FlowCanvasProps {
    flowDocument: OfflineFlowDocument;
    selectedTaskIds: string[];
    activeNodeId: string | null;
    readOnly?: boolean;
    onNodesChange: (nodes: Node[]) => void;
    onEdgesChange: (edges: Edge[]) => void;
    onNodeLayoutCommit: (nodes: Node[]) => void;
    onSelectNode: (taskId: string) => void;
    onToggleTaskSelection: (taskId: string) => void;
    onReplaceTaskSelection: (taskIds: string[]) => void;
    onDoubleClickNode: (taskId: string) => void;
    onAddNode?: (kind: OfflineFlowNodeKind, position: { x: number; y: number }) => void;
    onRenameNode?: (oldId: string, newId: string) => void;
    nodeIssues?: Record<string, string | null>;
    nodeStatuses?: Record<string, string | null>;
}

function flattenNodes(doc: OfflineFlowDocument): OfflineFlowNode[] {
    return doc.stages.flatMap((stage) => stage.nodes);
}

function buildInitialNodes(
    doc: OfflineFlowDocument,
    selectedTaskIds: string[],
    onToggleTaskSelection: (taskId: string) => void,
    onRename: (oldId: string, newId: string) => void,
    onCancelRename: () => void,
    nodeIssues?: Record<string, string | null>,
    nodeStatuses?: Record<string, string | null>,
    readOnly = false,
): Node[] {
    const allNodes = flattenNodes(doc);
    const hasLayout = doc.layout && Object.keys(doc.layout).length > 0;

    return allNodes.map((node, index) => {
        const position = hasLayout && doc.layout[node.taskId]
            ? { x: doc.layout[node.taskId].x, y: doc.layout[node.taskId].y }
            : { x: 250, y: index * 120 }; // fallback position

        return {
            id: node.taskId,
            type: 'flowNode',
            position,
            data: {
                taskId: node.taskId,
                kind: node.kind,
                selected: selectedTaskIds.includes(node.taskId),
                onToggleSelection: onToggleTaskSelection,
                readOnly,
                isEditing: false,
                onRename: (newId: string) => onRename(node.taskId, newId),
                onCancelRename,
                validationError: nodeIssues?.[node.taskId] ?? null,
                status: nodeStatuses?.[node.taskId] ?? null,
            } satisfies FlowCanvasNodeData,
        };
    });
}

function buildInitialEdges(doc: OfflineFlowDocument): Edge[] {
    return (doc.edges ?? []).map((edge) => ({
        id: `${edge.source}->${edge.target}`,
        source: edge.source,
        target: edge.target,
        type: 'default', // ReactFlow uses Bézier by default
        animated: false,
        interactionWidth: 36,
        style: { stroke: 'rgba(166, 106, 71, 0.65)', strokeWidth: 2 },
    }));
}

function isEditableEventTarget(target: EventTarget | null) {
    if (!(target instanceof HTMLElement)) {
        return false;
    }

    if (target instanceof HTMLInputElement || target instanceof HTMLTextAreaElement || target instanceof HTMLSelectElement) {
        return true;
    }

    return target.isContentEditable || Boolean(target.closest('[contenteditable="true"]'));
}

export default function FlowCanvas(props: FlowCanvasProps) {
    const {
        flowDocument,
        selectedTaskIds,
        readOnly = false,
        onNodesChange: onNodesChangeExternal,
        onEdgesChange: onEdgesChangeExternal,
        onNodeLayoutCommit,
        onSelectNode,
        onToggleTaskSelection,
        onDoubleClickNode,
        onAddNode,
        onRenameNode,
        nodeIssues,
        nodeStatuses,
    } = props;
    const containerRef = useRef<HTMLDivElement>(null);
    const { screenToFlowPosition } = useReactFlow();
    const [selectedNodeIds, setSelectedNodeIds] = useState<string[]>([]);
    const [selectedEdgeIds, setSelectedEdgeIds] = useState<string[]>([]);
    const [contextMenu, setContextMenu] = useState<{ x: number; y: number; nodeId: string } | null>(null);
    const [editingNodeId, setEditingNodeId] = useState<string | null>(null);

    const handleInlineRenameCommit = useCallback((oldId: string, newId: string) => {
        if (!readOnly && onRenameNode) {
            onRenameNode(oldId, newId);
        }
        setEditingNodeId(null);
    }, [onRenameNode, readOnly]);

    const handleInlineRenameCancel = useCallback(() => {
        setEditingNodeId(null);
    }, []);

    const selectedTaskIdSet = useMemo(() => new Set(selectedTaskIds), [selectedTaskIds]);
    const latestInitDataRef = useRef({
        selectedTaskIds,
        onToggleTaskSelection,
        handleInlineRenameCommit,
        handleInlineRenameCancel,
        nodeIssues,
        nodeStatuses,
    });
    latestInitDataRef.current = {
        selectedTaskIds,
        onToggleTaskSelection,
        handleInlineRenameCommit,
        handleInlineRenameCancel,
        nodeIssues,
        nodeStatuses,
    };

    // Build initial structural data only when flowDocument or readOnly changes
    const initialNodes = useMemo(() => {
        const latest = latestInitDataRef.current;
        let nodesToLayout = buildInitialNodes(
            flowDocument,
            latest.selectedTaskIds,
            latest.onToggleTaskSelection,
            latest.handleInlineRenameCommit,
            latest.handleInlineRenameCancel,
            latest.nodeIssues,
            latest.nodeStatuses,
            readOnly,
        );
        const edges = buildInitialEdges(flowDocument);
        const hasLayout = flowDocument.layout && Object.keys(flowDocument.layout).length > 0;
        if (!hasLayout && nodesToLayout.length > 0) {
            nodesToLayout = autoLayout(nodesToLayout, edges, 'TB');
        }

        return nodesToLayout;
    }, [flowDocument, readOnly]);

    const initialEdges = useMemo(
        () => buildInitialEdges(flowDocument),
        [flowDocument],
    );

    const [nodes, setNodes, handleNodesChange] = useNodesState(initialNodes);
    const [edges, setEdges, handleEdgesChange] = useEdgesState(initialEdges);
    const prevInitialRef = useRef({ nodes: initialNodes, edges: initialEdges });
    const [viewportReady, setViewportReady] = useState(() => initialNodes.length === 0);

    useEffect(() => {
        if (
            prevInitialRef.current.nodes === initialNodes
            && prevInitialRef.current.edges === initialEdges
        ) {
            return;
        }
        prevInitialRef.current = { nodes: initialNodes, edges: initialEdges };
        setNodes(initialNodes);
        setEdges(initialEdges);
        setContextMenu(null); // Clear context menu when switching flows
    }, [initialEdges, initialNodes, setEdges, setNodes]);

    useEffect(() => {
        if (nodes.length === 0) {
            setViewportReady(true);
            return;
        }
        if (viewportReady) {
            return;
        }
        const timer = window.setTimeout(() => {
            setViewportReady(true);
        }, 160);
        return () => window.clearTimeout(timer);
    }, [nodes.length, viewportReady]);

    // Clear editing state ONLY when the actual file or readonly mode changes
    useEffect(() => {
        setEditingNodeId(null);
    }, [flowDocument.path, readOnly]);

    useEffect(() => {
        if (readOnly) return;
        onNodesChangeExternal(nodes);
    }, [nodes, onNodesChangeExternal, readOnly]);

    useEffect(() => {
        if (readOnly) return;
        onEdgesChangeExternal(edges);
    }, [edges, onEdgesChangeExternal, readOnly]);

    useEffect(() => {
        setSelectedNodeIds((current) => {
            if (current.length === 0) return current;
            const nodeIds = new Set(nodes.map((node) => node.id));
            const next = current.filter((nodeId) => nodeIds.has(nodeId));
            return next.length === current.length ? current : next;
        });
    }, [nodes]);

    useEffect(() => {
        setSelectedEdgeIds((current) => {
            if (current.length === 0) return current;
            const edgeIds = new Set(edges.map((edge) => edge.id));
            const next = current.filter((edgeId) => edgeIds.has(edgeId));
            return next.length === current.length ? current : next;
        });
    }, [edges]);

    // Keep node data in sync
    useEffect(() => {
        const docNodes = flattenNodes(flowDocument);

        setNodes((nds) => {
            let changed = false;
            let result = [...nds];

            // 1. Sync selection and basic data logic
            result = result.map((n) => {
                const isSelected = selectedTaskIdSet.has(n.id);
                const isEditing = !readOnly && n.id === editingNodeId;
                const validationError = nodeIssues?.[n.id] ?? null;
                const status = nodeStatuses?.[n.id] ?? null;
                if (
                    n.data.selected !== isSelected || 
                    n.data.onToggleSelection !== onToggleTaskSelection || 
                    n.data.readOnly !== readOnly ||
                    n.data.isEditing !== isEditing ||
                    n.data.validationError !== validationError ||
                    n.data.status !== status
                ) {
                    changed = true;
                    return {
                        ...n,
                        data: {
                            ...n.data,
                            selected: isSelected,
                            onToggleSelection: onToggleTaskSelection,
                            readOnly,
                            isEditing,
                            validationError,
                            status,
                            onRename: (newId: string) => handleInlineRenameCommit(n.id, newId),
                            onCancelRename: handleInlineRenameCancel,
                        },
                    };
                }
                return n;
            });

            // 2. Check for definitively new nodes
            const existingNodeIds = new Set(result.map((n) => n.id));
            const newlyAddedDocNodes = docNodes.filter((n) => !existingNodeIds.has(n.taskId));

            if (newlyAddedDocNodes.length > 0) {
                changed = true;
                const newNodes: Node[] = newlyAddedDocNodes.map((node) => {
                    const position = flowDocument.layout?.[node.taskId] 
                        ? { x: flowDocument.layout[node.taskId].x, y: flowDocument.layout[node.taskId].y }
                        : { x: 250, y: 120 }; // fallback
                    return {
                        id: node.taskId,
                        type: 'flowNode',
                        position,
                        data: {
                            taskId: node.taskId,
                            kind: node.kind,
                            selected: selectedTaskIdSet.has(node.taskId),
                            onToggleSelection: onToggleTaskSelection,
                            readOnly,
                            isEditing: !readOnly && node.taskId === editingNodeId,
                            onRename: (newId: string) => handleInlineRenameCommit(node.taskId, newId),
                            onCancelRename: handleInlineRenameCancel,
                            validationError: nodeIssues?.[node.taskId] ?? null,
                            status: nodeStatuses?.[node.taskId] ?? null,
                        },
                    };
                });
                result = [...result, ...newNodes];
            }

            return changed ? result : nds;
        });
    }, [flowDocument, onToggleTaskSelection, readOnly, selectedTaskIdSet, setNodes, editingNodeId, handleInlineRenameCommit, handleInlineRenameCancel, nodeIssues, nodeStatuses]);

    const wrappedNodesChange: OnNodesChange = useCallback(
        (changes) => {
            if (!viewportReady && changes.some((change) => change.type === 'dimensions')) {
                setViewportReady(true);
            }
            if (readOnly) {
                const safeChanges = changes.filter((change) => change.type === 'select' || change.type === 'dimensions');
                if (safeChanges.length > 0) {
                    handleNodesChange(safeChanges);
                }
                return;
            }
            handleNodesChange(changes);
        },
        [handleNodesChange, readOnly, viewportReady],
    );

    const wrappedEdgesChange: OnEdgesChange = useCallback(
        (changes) => {
            if (readOnly) {
                const safeChanges = changes.filter((change) => change.type === 'select');
                if (safeChanges.length > 0) {
                    handleEdgesChange(safeChanges);
                }
                return;
            }
            handleEdgesChange(changes);
        },
        [handleEdgesChange, readOnly],
    );

    const onConnect: OnConnect = useCallback(
        (connection: Connection) => {
            if (readOnly) return;
            setEdges((eds) => {
                const newEdges = addEdge(
                    {
                        ...connection,
                        type: 'default',
                        style: { stroke: 'rgba(166, 106, 71, 0.65)', strokeWidth: 2 },
                    },
                    eds,
                );
                return newEdges;
            });
        },
        [readOnly, setEdges],
    );

    const onReconnect = useCallback(
        (oldEdge: Edge, newConnection: Connection) => {
            if (readOnly) return;
            setEdges((eds) => {
                const newEdges = reconnectEdge(oldEdge, newConnection, eds);
                return newEdges;
            });
        },
        [readOnly, setEdges],
    );

    const isValidConnection = useCallback(
        (connection: Connection | Edge) => {
            if (!connection.source || !connection.target) return false;
            if (connection.source === connection.target) return false;
            return !wouldCreateCycle(nodes, edges, connection.source, connection.target);
        },
        [nodes, edges],
    );

    const onNodeClick = useCallback(
        (_: React.MouseEvent, node: Node) => {
            containerRef.current?.focus();
            setSelectedNodeIds([node.id]);
            setSelectedEdgeIds([]);
            setNodes((current) => current.map((item) => ({
                ...item,
                selected: item.id === node.id,
            })));
            setEdges((current) => current.map((item) => ({
                ...item,
                selected: false,
            })));
            onSelectNode(node.id);
        },
        [onSelectNode, setEdges, setNodes],
    );

    const onNodeDoubleClick = useCallback(
        (_: React.MouseEvent, node: Node) => {
            onDoubleClickNode(node.id);
        },
        [onDoubleClickNode],
    );

    const onEdgeClick = useCallback((_: React.MouseEvent, edge: Edge) => {
        containerRef.current?.focus();
        setSelectedNodeIds([]);
        setSelectedEdgeIds([edge.id]);
        setNodes((current) => current.map((item) => ({
            ...item,
            selected: false,
        })));
        setEdges((current) => current.map((item) => ({
            ...item,
            selected: item.id === edge.id,
        })));
    }, [setEdges, setNodes]);

    const onPaneClick = useCallback(() => {
        containerRef.current?.focus();
        setSelectedNodeIds([]);
        setSelectedEdgeIds([]);
        setNodes((current) => current.map((item) => ({
            ...item,
            selected: false,
        })));
        setEdges((current) => current.map((item) => ({
            ...item,
            selected: false,
        })));
    }, [setEdges, setNodes]);

    const onNodeDragStop = useCallback(
        (_: React.MouseEvent, _node: Node, currentNodes: Node[]) => {
            if (readOnly) return;
            onNodeLayoutCommit(currentNodes);
        },
        [onNodeLayoutCommit, readOnly],
    );

    const onSelectionChange = useCallback((selection: { nodes: Node[]; edges: Edge[] }) => {
        const nextSelectedNodeIds = selection.nodes.map((node) => node.id);
        const nextSelectedEdgeIds = selection.edges.map((edge) => edge.id);
        const selectedNodeIdSet = new Set(nextSelectedNodeIds);
        const selectedEdgeIdSet = new Set(nextSelectedEdgeIds);

        setSelectedNodeIds(nextSelectedNodeIds);
        setSelectedEdgeIds(nextSelectedEdgeIds);
        setNodes((current) => current.map((item) => ({
            ...item,
            selected: selectedNodeIdSet.has(item.id),
        })));
        setEdges((current) => current.map((item) => ({
            ...item,
            selected: selectedEdgeIdSet.has(item.id),
        })));
    }, [setEdges, setNodes]);

    const onNodesDelete = useCallback(
        (deletedNodes: Node[]) => {
            if (readOnly) return;
            const deletedIds = new Set(deletedNodes.map((node) => node.id));
            setNodes((current) => current.filter((node) => !deletedIds.has(node.id)));
            setEdges((current) => current.filter((edge) => !deletedIds.has(edge.source) && !deletedIds.has(edge.target)));
            setSelectedNodeIds((current) => current.filter((nodeId) => !deletedIds.has(nodeId)));
        },
        [readOnly, setEdges, setNodes],
    );

    const onEdgesDelete = useCallback(
        (deletedEdges: Edge[]) => {
            if (readOnly) return;
            const deletedIds = new Set(deletedEdges.map((edge) => edge.id));
            setEdges((current) => current.filter((edge) => !deletedIds.has(edge.id)));
            setSelectedEdgeIds((current) => current.filter((edgeId) => !deletedIds.has(edgeId)));
        },
        [readOnly, setEdges],
    );

    const handleDeleteSelection = useCallback(() => {
        if (readOnly) return;
        const domSelectedNodeIds = containerRef.current
            ? Array.from(containerRef.current.querySelectorAll<Element>('.react-flow__node.selected'))
                .map((element) => element.getAttribute('data-id'))
                .filter((value): value is string => Boolean(value))
            : [];
        const domSelectedEdgeIds = containerRef.current
            ? Array.from(containerRef.current.querySelectorAll<Element>('.react-flow__edge.selected'))
                .map((element) => element.getAttribute('data-id'))
                .filter((value): value is string => Boolean(value))
            : [];

        const effectiveSelectedNodeIds = domSelectedNodeIds.length > 0 ? domSelectedNodeIds : selectedNodeIds;
        const effectiveSelectedEdgeIds = domSelectedEdgeIds.length > 0 ? domSelectedEdgeIds : selectedEdgeIds;

        if (effectiveSelectedNodeIds.length > 0) {
            const deletedNodeIds = new Set(effectiveSelectedNodeIds);
            setNodes((current) => current.filter((node) => !deletedNodeIds.has(node.id)));
            setEdges((current) => current.filter((edge) => !deletedNodeIds.has(edge.source) && !deletedNodeIds.has(edge.target)));
            setSelectedNodeIds([]);
            setSelectedEdgeIds([]);
            return;
        }

        if (effectiveSelectedEdgeIds.length > 0) {
            const deletedEdgeIds = new Set(effectiveSelectedEdgeIds);
            setEdges((current) => current.filter((edge) => !deletedEdgeIds.has(edge.id)));
            setSelectedEdgeIds([]);
        }
    }, [readOnly, selectedEdgeIds, selectedNodeIds, setEdges, setNodes]);

    const onContainerKeyDown = useCallback((event: KeyboardEvent) => {
        if (readOnly) {
            return;
        }
        if (event.key !== 'Delete' && event.key !== 'Backspace') {
            return;
        }

        if (isEditableEventTarget(event.target)) {
            return;
        }

        event.preventDefault();
        handleDeleteSelection();
    }, [handleDeleteSelection, readOnly]);

    useEffect(() => {
        const container = containerRef.current;
        if (!container) {
            return;
        }

        container.addEventListener('keydown', onContainerKeyDown);
        return () => {
            container.removeEventListener('keydown', onContainerKeyDown);
        };
    }, [onContainerKeyDown]);

    const defaultEdgeOptions = useMemo(
        () => ({
            type: 'default' as const,
            interactionWidth: 36,
            style: { stroke: 'rgba(166, 106, 71, 0.65)', strokeWidth: 2 },
        }),
        [],
    );

    const initialFitViewOptions = useMemo(
        () => ({
            padding: calculateFitPadding(nodes.length),
            duration: 0,
            maxZoom: 1.0,
            minZoom: 0.3,
        }),
        [nodes.length],
    );

    const controlsFitViewOptions = useMemo(
        () => ({
            padding: calculateFitPadding(nodes.length),
            duration: 280,
            maxZoom: 1.0,
            minZoom: 0.3,
        }),
        [nodes.length],
    );



    const handleAutoLayout = useCallback(() => {
        if (readOnly) return;
        const nextNodes = autoLayout(nodes, edges, 'TB');
        setNodes(nextNodes);
        onNodeLayoutCommit(nextNodes);
    }, [edges, nodes, onNodeLayoutCommit, readOnly, setNodes]);

    const onDragOver = useCallback((event: React.DragEvent) => {
        if (readOnly) return;
        event.preventDefault();
        event.dataTransfer.dropEffect = 'copy';
    }, [readOnly]);

    const onDrop = useCallback(
        (event: React.DragEvent) => {
            if (readOnly) return;
            event.preventDefault();
            const kind = event.dataTransfer.getData('nodeKind');
            if (!isOfflineFlowNodeKind(kind)) {
                return;
            }
            if (!onAddNode) return;

            const position = screenToFlowPosition({
                x: event.clientX,
                y: event.clientY,
            });
            onAddNode(kind, position);
        },
        [onAddNode, readOnly, screenToFlowPosition]
    );

    const onNodeContextMenu = useCallback(
        (event: React.MouseEvent, node: Node) => {
            event.preventDefault();
            
            if (!containerRef.current) return;
            const containerRect = containerRef.current.getBoundingClientRect();
            
            setContextMenu({
                x: event.clientX - containerRect.left,
                y: event.clientY - containerRect.top,
                nodeId: node.id,
            });
        },
        []
    );

    const handleNodeRename = useCallback(() => {
        if (!readOnly && contextMenu) {
            setEditingNodeId(contextMenu.nodeId);
        }
        setContextMenu(null);
    }, [contextMenu, readOnly]);

    const handleNodeDelete = useCallback(() => {
        if (!readOnly && contextMenu) {
            const nodeToDelete = nodes.find(n => n.id === contextMenu.nodeId);
            if (nodeToDelete) {
                onNodesDelete([nodeToDelete]);
            }
        }
        setContextMenu(null);
    }, [contextMenu, nodes, onNodesDelete, readOnly]);

    const handleNodeCopyName = useCallback(() => {
        if (!contextMenu) {
            return;
        }

        void navigator.clipboard.writeText(contextMenu.nodeId);
        setContextMenu(null);
    }, [contextMenu]);

    return (
        <div
            ref={containerRef}
            className={`flow-canvas-container${readOnly ? ' is-readonly' : ''}${viewportReady ? ' is-viewport-ready' : ''}`}
            tabIndex={0}
            onDragOver={readOnly ? undefined : onDragOver}
            onDrop={readOnly ? undefined : onDrop}
        >
            <ReactFlow
                nodes={nodes}
                edges={edges}
                onNodesChange={wrappedNodesChange}
                onEdgesChange={wrappedEdgesChange}
                onConnect={readOnly ? undefined : onConnect}
                onReconnect={readOnly ? undefined : onReconnect}
                onNodeDragStop={readOnly ? undefined : onNodeDragStop}
                onSelectionChange={onSelectionChange}
                onNodesDelete={readOnly ? undefined : onNodesDelete}
                onEdgesDelete={readOnly ? undefined : onEdgesDelete}
                onNodeContextMenu={onNodeContextMenu}
                onPaneClick={() => {
                    onPaneClick();
                    setContextMenu(null);
                    setEditingNodeId(null);
                }}
                isValidConnection={isValidConnection}
                onNodeClick={onNodeClick}
                onNodeDoubleClick={onNodeDoubleClick}
                onEdgeClick={onEdgeClick}
                nodeTypes={nodeTypes}
                defaultEdgeOptions={defaultEdgeOptions}
                fitView
                fitViewOptions={initialFitViewOptions}
                snapGrid={[20, 20]}
                deleteKeyCode={null}
                elementsSelectable
                nodesDraggable={!readOnly}
                nodesConnectable={!readOnly}
                nodesFocusable
                edgesFocusable
                edgesReconnectable={!readOnly}
                selectionOnDrag
                panOnScroll
                proOptions={{ hideAttribution: true }}
            >
                <Background
                    variant={BackgroundVariant.Dots}
                    gap={20}
                    size={1.5}
                    color="rgba(120, 100, 80, 0.25)"
                />
                <Controls
                    showInteractive={false}

                    fitViewOptions={controlsFitViewOptions}
                    className="flow-canvas-controls"
                >
                    {!readOnly ? (
                        <Tooltip>
                            <TooltipTrigger asChild>
                                <button
                                    type="button"
                                    className="react-flow__controls-button"
                                    onClick={handleAutoLayout}
                                    aria-label="自动排版"
                                >
                                    <Network size={16} />
                                </button>
                            </TooltipTrigger>
                            <TooltipContent className="tooltip-content" side="right">
                                自动排版 (一键整理)
                            </TooltipContent>
                        </Tooltip>
                    ) : null}
                </Controls>
            </ReactFlow>

            {contextMenu && (
                <div
                    className="offline-context-menu"
                    style={{
                        position: 'absolute',
                        left: contextMenu.x,
                        top: contextMenu.y,
                    }}
                    onClick={(e) => e.stopPropagation()}
                >
                    {!readOnly && (
                        <button
                            type="button"
                            className="offline-context-menu-item"
                            onClick={handleNodeRename}
                        >
                            <Pencil size={13} />
                            重命名
                        </button>
                    )}
                    <button
                        type="button"
                        className="offline-context-menu-item"
                        onClick={handleNodeCopyName}
                    >
                        <Copy size={13} />
                        复制节点名称
                    </button>
                    {!readOnly && (
                        <button
                            type="button"
                            className="offline-context-menu-item danger"
                            onClick={handleNodeDelete}
                        >
                            <Trash2 size={13} />
                            删除
                        </button>
                    )}
                </div>
            )}
        </div>
    );
}
