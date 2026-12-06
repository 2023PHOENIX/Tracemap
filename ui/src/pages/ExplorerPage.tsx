import React, { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  ArrowLeft,
  RefreshCw,
  ShieldAlert,
  Settings,
  Download,
  Code2,
  ArrowDownRight,
  ArrowUpLeft,
  ChevronLeft,
} from 'lucide-react';
import { api, NodeDto } from '../api/client';
import { LineageGraph } from '../graph/LineageGraph';

interface ExplorerPageProps {
  repoId: number;
  onBackHome: () => void;
  onOpenCoverage: () => void;
  onOpenSettings: () => void;
}

const TABS = [
  { key: 'ENDPOINT', label: 'Endpoints' },
  { key: 'JOB', label: 'Jobs' },
  { key: 'LISTENER', label: 'Listeners' },
  { key: 'TABLE', label: 'Tables' },
  { key: 'TOPIC', label: 'Topics' },
];

export const ExplorerPage: React.FC<ExplorerPageProps> = ({
  repoId,
  onBackHome,
  onOpenCoverage,
  onOpenSettings,
}) => {
  const qc = useQueryClient();
  const [activeTab, setActiveTab] = useState('ENDPOINT');
  const [search, setSearch] = useState('');
  const [methodFilter, setMethodFilter] = useState('ALL');
  const [rootNodeId, setRootNodeId] = useState<number | null>(null);
  const [jumpHistory, setJumpHistory] = useState<number[]>([]);
  const [selectedNode, setSelectedNode] = useState<NodeDto | null>(null);
  const [dir, setDir] = useState<'down' | 'up'>('down');
  const [depth, setDepth] = useState(4);
  const [collapseMethods, setCollapseMethods] = useState(true);
  const [showCode, setShowCode] = useState(false);
  const [mermaidText, setMermaidText] = useState<string | null>(null);
  const [scanning, setScanning] = useState(false);

  const { data: repos = [] } = useQuery({ queryKey: ['repos'], queryFn: api.listRepos });
  const repo = repos.find((r) => r.id === repoId);

  const { data: nodes = [] } = useQuery({
    queryKey: ['repo-nodes', repoId, activeTab, search],
    queryFn: () => api.queryNodes(repoId, activeTab, search),
  });

  const filteredNodes = nodes.filter((n) => {
    if (activeTab !== 'ENDPOINT' || methodFilter === 'ALL') return true;
    return String(n.attrs?.httpMethod || '').toUpperCase() === methodFilter;
  });

  const effectiveRootId = rootNodeId ?? filteredNodes[0]?.id ?? null;

  const { data: lineage } = useQuery({
    queryKey: ['lineage', effectiveRootId, dir, depth],
    queryFn: () => api.getLineage(effectiveRootId!, dir, depth),
    enabled: effectiveRootId !== null,
  });

  const { data: snippet } = useQuery({
    queryKey: ['source-snippet', selectedNode?.id],
    queryFn: () => api.getSource(selectedNode!.id, 12),
    enabled: showCode && selectedNode !== null && Boolean(selectedNode.filePath),
  });

  const handleRescan = async () => {
    setScanning(true);
    try {
      const { scanId } = await api.startScan(repoId, 'incremental');
      const poll = setInterval(async () => {
        const s = await api.getScan(scanId);
        if (s.status !== 'running') {
          clearInterval(poll);
          setScanning(false);
          qc.invalidateQueries({ queryKey: ['repo-nodes', repoId] });
          qc.invalidateQueries({ queryKey: ['lineage'] });
          qc.invalidateQueries({ queryKey: ['repos'] });
        }
      }, 400);
    } catch {
      setScanning(false);
    }
  };

  const handleJump = (targetId: number) => {
    if (effectiveRootId !== null) {
      setJumpHistory((prev) => [...prev, effectiveRootId]);
    }
    setRootNodeId(targetId);
    setDir('down');
  };

  const handleJumpBack = () => {
    if (jumpHistory.length === 0) return;
    const prev = jumpHistory[jumpHistory.length - 1];
    setJumpHistory((h) => h.slice(0, -1));
    setRootNodeId(prev);
  };

  const handleExportMermaid = async () => {
    if (!effectiveRootId) return;
    const text = await api.exportLineage(effectiveRootId, 'mermaid', dir, depth);
    setMermaidText(text);
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: '100%' }}>
      {/* Top Bar */}
      <header
        style={{
          height: 52,
          padding: '0 16px',
          background: 'var(--surface)',
          borderBottom: '1px solid var(--border)',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'space-between',
        }}
      >
        <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
          <button className="btn btn-sm" onClick={onBackHome}>
            <ArrowLeft size={14} /> Repos
          </button>
          <strong style={{ fontSize: 15 }}>{repo?.serviceName || repo?.name || `Repo #${repoId}`}</strong>
          {repo?.lastScannedAt && (
            <span style={{ fontSize: 11, color: 'var(--text-muted)' }}>
              Last scan: {new Date(repo.lastScannedAt).toLocaleTimeString()}
            </span>
          )}
        </div>
        <div style={{ display: 'flex', gap: 8 }}>
          <button className="btn btn-sm" onClick={handleRescan} disabled={scanning}>
            <RefreshCw size={13} /> {scanning ? 'Scanning...' : 'Re-scan changed'}
          </button>
          <button className="btn btn-sm" onClick={onOpenCoverage}>
            <ShieldAlert size={13} /> Coverage
          </button>
          <button className="btn btn-sm" onClick={onOpenSettings}>
            <Settings size={13} /> Rules & Env
          </button>
        </div>
      </header>

      {/* Main 3-pane body */}
      <div style={{ display: 'flex', flex: 1, minHeight: 0 }}>
        {/* Left Sidebar */}
        <aside
          style={{
            width: 300,
            borderRight: '1px solid var(--border)',
            background: 'var(--surface)',
            display: 'flex',
            flexDirection: 'column',
          }}
        >
          <div style={{ display: 'flex', borderBottom: '1px solid var(--border)', padding: '6px 6px 0', gap: 2, flexWrap: 'wrap' }}>
            {TABS.map((t) => (
              <button
                key={t.key}
                onClick={() => {
                  setActiveTab(t.key);
                  setRootNodeId(null);
                  setJumpHistory([]);
                  setDir(t.key === 'TABLE' ? 'up' : 'down');
                }}
                style={{
                  padding: '6px 9px',
                  fontSize: 12,
                  fontWeight: 600,
                  background: 'transparent',
                  border: 'none',
                  borderBottom: activeTab === t.key ? '2px solid var(--accent)' : '2px solid transparent',
                  color: activeTab === t.key ? 'var(--accent)' : 'var(--text-muted)',
                }}
              >
                {t.label}
              </button>
            ))}
          </div>

          <div style={{ padding: 10, borderBottom: '1px solid var(--border)' }}>
            <input
              className="input"
              placeholder={`Search ${activeTab.toLowerCase()}s...`}
              value={search}
              onChange={(e) => setSearch(e.target.value)}
            />
            {activeTab === 'ENDPOINT' && (
              <div style={{ display: 'flex', gap: 4, marginTop: 8, flexWrap: 'wrap' }}>
                {['ALL', 'GET', 'POST', 'PUT', 'DELETE'].map((m) => (
                  <button
                    key={m}
                    className={`btn btn-sm ${methodFilter === m ? 'btn-primary' : ''}`}
                    onClick={() => setMethodFilter(m)}
                  >
                    {m}
                  </button>
                ))}
              </div>
            )}
          </div>

          <div style={{ flex: 1, overflowY: 'auto', padding: 6 }}>
            {filteredNodes.map((n) => (
              <div
                key={n.id}
                onClick={() => {
                  setRootNodeId(n.id);
                  setSelectedNode(n);
                  setJumpHistory([]);
                }}
                style={{
                  padding: '8px 10px',
                  borderRadius: 6,
                  marginBottom: 4,
                  cursor: 'pointer',
                  background: effectiveRootId === n.id ? 'var(--surface-2)' : 'transparent',
                  border: effectiveRootId === n.id ? '1px solid var(--accent)' : '1px solid transparent',
                  fontSize: 12.5,
                }}
              >
                <div style={{ fontWeight: 600, wordBreak: 'break-word' }}>{n.name}</div>
                {n.filePath && (
                  <div style={{ fontSize: 11, color: 'var(--text-muted)', marginTop: 2 }}>
                    {n.filePath.split('/').pop()}:{n.line}
                  </div>
                )}
              </div>
            ))}
            {filteredNodes.length === 0 && (
              <div style={{ padding: 16, color: 'var(--text-muted)', fontSize: 12 }}>No items found.</div>
            )}
          </div>
        </aside>

        {/* Center Graph */}
        <main style={{ flex: 1, display: 'flex', flexDirection: 'column', minWidth: 0 }}>
          <div
            style={{
              padding: '8px 14px',
              borderBottom: '1px solid var(--border)',
              background: 'var(--bg)',
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'space-between',
              gap: 10,
              flexWrap: 'wrap',
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              {jumpHistory.length > 0 && (
                <button className="btn btn-sm" onClick={handleJumpBack}>
                  <ChevronLeft size={14} /> Back
                </button>
              )}
              <button
                className={`btn btn-sm ${dir === 'down' ? 'btn-primary' : ''}`}
                onClick={() => setDir('down')}
              >
                <ArrowDownRight size={13} /> Downstream
              </button>
              <button
                className={`btn btn-sm ${dir === 'up' ? 'btn-primary' : ''}`}
                onClick={() => setDir('up')}
              >
                <ArrowUpLeft size={13} /> Upstream (Who uses?)
              </button>
              <label style={{ fontSize: 12, color: 'var(--text-muted)', display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                Depth
                <select
                  value={depth}
                  onChange={(e) => setDepth(Number(e.target.value))}
                  style={{ background: 'var(--surface)', color: 'var(--text)', border: '1px solid var(--border)', borderRadius: 4, padding: '3px 6px' }}
                >
                  {[1, 2, 3, 4, 5, 6].map((d) => (
                    <option key={d} value={d}>{d}</option>
                  ))}
                </select>
              </label>
              <label style={{ fontSize: 12, color: 'var(--text-muted)', display: 'inline-flex', alignItems: 'center', gap: 5, cursor: 'pointer' }}>
                <input
                  type="checkbox"
                  checked={!collapseMethods}
                  onChange={(e) => setCollapseMethods(!e.target.checked)}
                />
                Show internal methods
              </label>
            </div>
            <button className="btn btn-sm" onClick={handleExportMermaid} disabled={!effectiveRootId}>
              <Download size={13} /> Export Mermaid
            </button>
          </div>

          <div style={{ flex: 1, position: 'relative' }}>
            {lineage ? (
              <LineageGraph
                lineage={lineage}
                selectedNodeId={selectedNode?.id ?? null}
                collapseMethods={collapseMethods}
                onSelectNode={(n) => {
                  setSelectedNode(n);
                  setShowCode(false);
                }}
                onJumpToNode={handleJump}
              />
            ) : (
              <div style={{ padding: 40, color: 'var(--text-muted)', fontSize: 14 }}>
                Select an endpoint, job, table, or topic on the left to inspect its lineage.
              </div>
            )}
          </div>
        </main>

        {/* Right Details Panel */}
        <aside
          style={{
            width: 320,
            borderLeft: '1px solid var(--border)',
            background: 'var(--surface)',
            padding: 14,
            overflowY: 'auto',
          }}
        >
          <h3 style={{ margin: '0 0 12px', fontSize: 14, fontWeight: 600 }}>Details</h3>
          {!selectedNode ? (
            <p style={{ color: 'var(--text-muted)', fontSize: 12.5 }}>
              Click any node in the graph to inspect its code location, attributes, and actions.
            </p>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 10, fontSize: 12.5 }}>
              <div>
                <span className="badge">{selectedNode.kind}</span>
              </div>
              <div style={{ fontWeight: 700, fontSize: 14, wordBreak: 'break-word' }}>{selectedNode.name}</div>
              <div style={{ color: 'var(--text-muted)', fontSize: 11.5, wordBreak: 'break-all' }}>
                Key: {selectedNode.key}
              </div>
              {selectedNode.filePath && (
                <div style={{ padding: 8, background: 'var(--bg)', borderRadius: 6, border: '1px solid var(--border)' }}>
                  <div style={{ fontSize: 11.5, color: 'var(--accent)', wordBreak: 'break-all' }}>
                    {selectedNode.filePath}:{selectedNode.line}
                  </div>
                  <button
                    className="btn btn-sm"
                    style={{ marginTop: 8 }}
                    onClick={() => setShowCode((s) => !s)}
                  >
                    <Code2 size={13} /> {showCode ? 'Hide code' : 'Show code'}
                  </button>
                </div>
              )}

              {(selectedNode.kind === 'TABLE' || selectedNode.kind === 'ENDPOINT' || selectedNode.kind === 'TOPIC') && (
                <button
                  className="btn btn-sm btn-primary"
                  onClick={() => {
                    setRootNodeId(selectedNode.id);
                    setDir('up');
                  }}
                >
                  <ArrowUpLeft size={13} /> Who uses this {selectedNode.kind.toLowerCase()}?
                </button>
              )}

              {Object.keys(selectedNode.attrs || {}).length > 0 && (
                <div>
                  <strong style={{ fontSize: 12 }}>Attributes</strong>
                  <pre
                    style={{
                      margin: '6px 0 0',
                      padding: 8,
                      background: 'var(--bg)',
                      borderRadius: 6,
                      fontSize: 11,
                      overflowX: 'auto',
                    }}
                  >
                    {JSON.stringify(selectedNode.attrs, null, 2)}
                  </pre>
                </div>
              )}

              {showCode && snippet && (
                <div>
                  <strong style={{ fontSize: 12 }}>Source Snippet</strong>
                  <div
                    style={{
                      marginTop: 6,
                      background: 'var(--bg)',
                      borderRadius: 6,
                      border: '1px solid var(--border)',
                      overflowX: 'auto',
                      fontFamily: 'ui-monospace, SFMono-Regular, Menlo, monospace',
                      fontSize: 11,
                    }}
                  >
                    {snippet.lines.map((l) => (
                      <div
                        key={l.line}
                        style={{
                          display: 'flex',
                          gap: 8,
                          padding: '1px 8px',
                          background: l.line === snippet.targetLine ? 'rgba(56, 189, 248, 0.18)' : 'transparent',
                        }}
                      >
                        <span style={{ color: 'var(--text-muted)', minWidth: 28, textAlign: 'right' }}>{l.line}</span>
                        <span style={{ whiteSpace: 'pre' }}>{l.text}</span>
                      </div>
                    ))}
                  </div>
                </div>
              )}
            </div>
          )}
        </aside>
      </div>

      {/* Mermaid Export Modal */}
      {mermaidText !== null && (
        <div
          style={{
            position: 'fixed',
            inset: 0,
            background: 'rgba(0,0,0,0.65)',
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'center',
            zIndex: 50,
          }}
        >
          <div style={{ width: 620, background: 'var(--surface)', border: '1px solid var(--border)', borderRadius: 10, padding: 18 }}>
            <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 10 }}>
              <strong>Mermaid Export</strong>
              <button className="btn btn-sm" onClick={() => setMermaidText(null)}>Close</button>
            </div>
            <textarea
              readOnly
              value={mermaidText}
              rows={14}
              style={{ width: '100%', background: 'var(--bg)', color: 'var(--text)', border: '1px solid var(--border)', borderRadius: 6, padding: 10, fontFamily: 'monospace', fontSize: 12 }}
            />
            <div style={{ marginTop: 10, display: 'flex', justifyContent: 'flex-end' }}>
              <button
                className="btn btn-sm btn-primary"
                onClick={() => navigator.clipboard.writeText(mermaidText)}
              >
                Copy to Clipboard
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
