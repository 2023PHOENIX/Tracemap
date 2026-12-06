import React, { useEffect, useMemo, useState } from 'react';
import {
  ReactFlow,
  Background,
  Controls,
  MiniMap,
  Node,
  Edge,
  Position,
  MarkerType,
  Handle,
  NodeProps,
} from '@xyflow/react';
import ELK from 'elkjs/lib/elk.bundled.js';
import {
  Globe,
  Clock,
  Radio,
  Code2,
  Database,
  MessageSquare,
  AlertTriangle,
  ExternalLink,
  Layers,
  LucideIcon,
} from 'lucide-react';
import { EdgeDto, LineageResponse, NodeDto } from '../api/client';

const elk = new ELK();

const KIND_STYLE: Record<
  string,
  { color: string; bg: string; label: string; Icon: LucideIcon }
> = {
  ENDPOINT: { color: '#38bdf8', bg: '#0c2d48', label: 'ENDPOINT', Icon: Globe },
  JOB: { color: '#a855f7', bg: '#2e1065', label: 'JOB', Icon: Clock },
  LISTENER: { color: '#c084fc', bg: '#2e1065', label: 'LISTENER', Icon: Radio },
  METHOD: { color: '#64748b', bg: '#1e293b', label: 'METHOD', Icon: Code2 },
  EXTERNAL_ENDPOINT: { color: '#fb923c', bg: '#431407', label: 'HTTP CALL', Icon: ExternalLink },
  TABLE: { color: '#22c55e', bg: '#052e16', label: 'TABLE', Icon: Database },
  TOPIC: { color: '#eab308', bg: '#422006', label: 'TOPIC', Icon: MessageSquare },
  CACHE: { color: '#2dd4bf', bg: '#042f2e', label: 'CACHE', Icon: Layers },
  UNRESOLVED: { color: '#f59e0b', bg: '#451a03', label: 'UNRESOLVED', Icon: AlertTriangle },
};

function TracemapNode({ data }: NodeProps) {
  const dto = data.dto as NodeDto;
  const isRoot = Boolean(data.isRoot);
  const isSelected = Boolean(data.isSelected);
  const isLinked = Boolean(data.isLinked);
  const style = KIND_STYLE[dto.kind] || KIND_STYLE.METHOD;
  const Icon = style.Icon;

  return (
    <div
      style={{
        minWidth: 210,
        maxWidth: 270,
        padding: '9px 12px',
        borderRadius: 8,
        background: style.bg,
        border: `${isRoot || isSelected ? 2 : 1.5}px ${dto.kind === 'UNRESOLVED' ? 'dashed' : 'solid'} ${
          isSelected ? '#ffffff' : style.color
        }`,
        boxShadow: isRoot ? `0 0 0 3px ${style.color}33` : '0 4px 12px rgba(0,0,0,0.35)',
        color: '#f8fafc',
        fontSize: 12,
      }}
    >
      <Handle type="target" position={Position.Left} style={{ background: style.color, width: 7, height: 7 }} />
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 4 }}>
        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5, color: style.color, fontWeight: 700, fontSize: 10 }}>
          <Icon size={12} />
          {style.label}
        </span>
        {dto.repoName && (
          <span style={{ fontSize: 10, color: '#94a3b8', maxWidth: 110, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
            {dto.repoName}
          </span>
        )}
      </div>
      <div style={{ fontWeight: 600, fontSize: 12.5, wordBreak: 'break-word', lineHeight: 1.3 }}>{dto.name}</div>
      {isLinked && (
        <div style={{ marginTop: 4, fontSize: 10, color: '#4ade80' }}>
          Double-click to jump to service
        </div>
      )}
      <Handle type="source" position={Position.Right} style={{ background: style.color, width: 7, height: 7 }} />
    </div>
  );
}

const nodeTypes = { tracemap: TracemapNode };

function collapseInternalMethods(lineage: LineageResponse): { nodes: NodeDto[]; edges: EdgeDto[] } {
  const nodeMap = new Map(lineage.nodes.map((n) => [n.id, n]));
  const methodIds = new Set(
    lineage.nodes.filter((n) => n.kind === 'METHOD' && n.id !== lineage.root).map((n) => n.id)
  );
  if (methodIds.size === 0) return { nodes: lineage.nodes, edges: lineage.edges };

  // Build adjacency for method nodes
  const outEdges = new Map<number, EdgeDto[]>();
  for (const e of lineage.edges) {
    if (!outEdges.has(e.from)) outEdges.set(e.from, []);
    outEdges.get(e.from)!.push(e);
  }

  const visibleNodes = lineage.nodes.filter((n) => !methodIds.has(n.id));
  const visibleEdges: EdgeDto[] = [];
  const seenEdgeKeys = new Set<string>();

  for (const startNode of visibleNodes) {
    // BFS through METHOD nodes to reach next non-METHOD node
    const queue: { id: number; viaConf: EdgeDto['confidence'] }[] = [{ id: startNode.id, viaConf: 'certain' }];
    const visitedMethods = new Set<number>();

    while (queue.length > 0) {
      const curr = queue.shift()!;
      for (const e of outEdges.get(curr.id) || []) {
        if (methodIds.has(e.to)) {
          if (!visitedMethods.has(e.to)) {
            visitedMethods.add(e.to);
            queue.push({ id: e.to, viaConf: e.confidence });
          }
        } else if (nodeMap.has(e.to)) {
          const key = `${startNode.id}->${e.to}:${e.kind}`;
          if (!seenEdgeKeys.has(key)) {
            seenEdgeKeys.add(key);
            visibleEdges.push({
              ...e,
              from: startNode.id,
              confidence: e.confidence || curr.viaConf,
            });
          }
        }
      }
    }
  }

  return { nodes: visibleNodes, edges: visibleEdges };
}

interface LineageGraphProps {
  lineage: LineageResponse;
  selectedNodeId: number | null;
  collapseMethods: boolean;
  onSelectNode: (node: NodeDto) => void;
  onJumpToNode: (nodeId: number) => void;
}

export const LineageGraph: React.FC<LineageGraphProps> = ({
  lineage,
  selectedNodeId,
  collapseMethods,
  onSelectNode,
  onJumpToNode,
}) => {
  const [rfNodes, setRfNodes] = useState<Node[]>([]);
  const [rfEdges, setRfEdges] = useState<Edge[]>([]);

  const { nodes: displayNodes, edges: displayEdges } = useMemo(() => {
    return collapseMethods ? collapseInternalMethods(lineage) : { nodes: lineage.nodes, edges: lineage.edges };
  }, [lineage, collapseMethods]);

  const linkedTargets = useMemo(() => {
    const map = new Map<number, number>();
    for (const e of displayEdges) {
      if (e.kind === 'LINKS_TO') {
        map.set(e.from, e.to);
      }
    }
    return map;
  }, [displayEdges]);

  useEffect(() => {
    let cancelled = false;
    const elkGraph = {
      id: 'root',
      layoutOptions: {
        'elk.algorithm': 'layered',
        'elk.direction': 'RIGHT',
        'elk.spacing.nodeNode': '40',
        'elk.layered.spacing.nodeNodeBetweenLayers': '90',
      },
      children: displayNodes.map((n) => ({ id: String(n.id), width: 250, height: 74 })),
      edges: displayEdges.map((e, i) => ({
        id: `e_${e.id || i}`,
        sources: [String(e.from)],
        targets: [String(e.to)],
      })),
    };

    elk.layout(elkGraph).then((layout) => {
      if (cancelled) return;
      const posMap = new Map<string, { x: number; y: number }>();
      for (const c of layout.children || []) {
        posMap.set(c.id, { x: c.x || 0, y: c.y || 0 });
      }

      setRfNodes(
        displayNodes.map((n) => ({
          id: String(n.id),
          type: 'tracemap',
          position: posMap.get(String(n.id)) || { x: 0, y: 0 },
          data: {
            dto: n,
            isRoot: n.id === lineage.root,
            isSelected: n.id === selectedNodeId,
            isLinked: linkedTargets.has(n.id),
          },
        }))
      );

      setRfEdges(
        displayEdges.map((e, idx) => {
          const isDashed = e.confidence === 'partial' || e.confidence === 'unresolved' || e.kind === 'LINKS_TO';
          const color =
            e.kind === 'LINKS_TO'
              ? '#4ade80'
              : e.confidence === 'unresolved'
              ? '#f59e0b'
              : e.confidence === 'ambiguous'
              ? '#fbbf24'
              : '#94a3b8';
          const label =
            e.kind === 'HTTP_CALL'
              ? `HTTP ${e.attrs?.httpMethod || ''}`
              : e.kind === 'LINKS_TO'
              ? `LINKS (${e.confidence})`
              : e.confidence === 'ambiguous'
              ? `${e.kind} (ambiguous)`
              : e.kind;
          return {
            id: `edge_${e.id || idx}`,
            source: String(e.from),
            target: String(e.to),
            label,
            animated: e.kind === 'LINKS_TO',
            style: {
              stroke: color,
              strokeWidth: e.kind === 'LINKS_TO' ? 2 : 1.5,
              strokeDasharray: isDashed ? '5 4' : undefined,
            },
            labelStyle: { fill: '#cbd5e1', fontSize: 10, fontWeight: 600 },
            labelBgStyle: { fill: '#0f172a', fillOpacity: 0.85 },
            markerEnd: { type: MarkerType.ArrowClosed, color },
          };
        })
      );
    });

    return () => {
      cancelled = true;
    };
  }, [displayNodes, displayEdges, lineage.root, selectedNodeId, linkedTargets]);

  return (
    <div style={{ width: '100%', height: '100%' }}>
      <ReactFlow
        nodes={rfNodes}
        edges={rfEdges}
        nodeTypes={nodeTypes}
        fitView
        onNodeClick={(_, node) => {
          const dto = (node.data as { dto: NodeDto }).dto;
          onSelectNode(dto);
        }}
        onNodeDoubleClick={(_, node) => {
          const targetId = linkedTargets.get(Number(node.id));
          if (targetId) onJumpToNode(targetId);
        }}
      >
        <Background color="#334155" gap={18} />
        <Controls />
        <MiniMap
          nodeColor={(n) => {
            const dto = (n.data as { dto?: NodeDto })?.dto;
            return (dto && KIND_STYLE[dto.kind]?.color) || '#64748b';
          }}
          maskColor="rgba(15, 23, 42, 0.7)"
          style={{ background: '#1e293b' }}
        />
      </ReactFlow>
    </div>
  );
};
