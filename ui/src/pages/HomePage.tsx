import React, { useMemo, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  FolderOpen,
  Play,
  Trash2,
  RefreshCw,
  ArrowRight,
  CheckCircle2,
  AlertCircle,
  GitBranch,
  Globe,
  Clock,
  Radio,
  AlertTriangle,
  ShieldCheck,
  Search,
  Layers,
} from 'lucide-react';
import { api, DirEntry, getSessionToken, RepoInfo, ScanInfo } from '../api/client';

interface HomePageProps {
  onOpenRepo: (repoId: number) => void;
}

export const HomePage: React.FC<HomePageProps> = ({ onOpenRepo }) => {
  const qc = useQueryClient();
  const [repoPath, setRepoPath] = useState('');
  const [repoFilter, setRepoFilter] = useState('');
  const [browseOpen, setBrowseOpen] = useState(false);
  const [browsePath, setBrowsePath] = useState<string | undefined>(undefined);
  const [activeScan, setActiveScan] = useState<ScanInfo | null>(null);
  const [error, setError] = useState<string | null>(null);

  const { data: repos = [], isLoading } = useQuery({
    queryKey: ['repos'],
    queryFn: api.listRepos,
  });

  const { data: roots = [] } = useQuery({
    queryKey: ['fs-roots'],
    queryFn: api.fsRoots,
    enabled: browseOpen,
  });

  const { data: dirs = [] } = useQuery({
    queryKey: ['fs-list', browsePath],
    queryFn: () => api.fsList(browsePath),
    enabled: browseOpen,
  });

  const totals = useMemo(() => {
    let endpoints = 0;
    let jobsAndListeners = 0;
    let unresolved = 0;
    for (const r of repos) {
      endpoints += r.counts?.ENDPOINT || 0;
      jobsAndListeners += (r.counts?.JOB || 0) + (r.counts?.LISTENER || 0);
      unresolved += r.counts?.UNRESOLVED_ITEMS || 0;
    }
    return { repos: repos.length, endpoints, jobsAndListeners, unresolved };
  }, [repos]);

  const filteredRepos = useMemo(() => {
    const q = repoFilter.trim().toLowerCase();
    if (!q) return repos;
    return repos.filter(
      (r) =>
        (r.serviceName || '').toLowerCase().includes(q) ||
        r.name.toLowerCase().includes(q) ||
        r.path.toLowerCase().includes(q)
    );
  }, [repos, repoFilter]);

  const startScanWithSse = async (repoId: number, mode: 'incremental' | 'full' = 'incremental') => {
    setError(null);
    const { scanId } = await api.startScan(repoId, mode);
    const token = getSessionToken();
    const es = new EventSource(`/api/scans/${scanId}/events?token=${encodeURIComponent(token)}`);
    es.addEventListener('progress', (ev) => {
      const info: ScanInfo = JSON.parse((ev as MessageEvent).data);
      setActiveScan(info);
      if (info.status !== 'running') {
        es.close();
        qc.invalidateQueries({ queryKey: ['repos'] });
      }
    });
    es.onerror = () => {
      es.close();
      qc.invalidateQueries({ queryKey: ['repos'] });
    };
  };

  const handleRegisterAndScan = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!repoPath.trim()) return;
    setError(null);
    try {
      const repo = await api.registerRepo(repoPath.trim());
      setRepoPath('');
      await qc.invalidateQueries({ queryKey: ['repos'] });
      await startScanWithSse(repo.id, 'incremental');
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const handleDelete = async (id: number) => {
    await api.deleteRepo(id);
    qc.invalidateQueries({ queryKey: ['repos'] });
  };

  return (
    <div className="home-backdrop">
      <div style={{ maxWidth: 1080, margin: '0 auto', padding: '36px 24px 64px' }}>
        {/* Header */}
        <header
          style={{
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            marginBottom: 28,
            flexWrap: 'wrap',
            gap: 16,
          }}
        >
          <div style={{ display: 'flex', alignItems: 'center', gap: 14 }}>
            <div
              style={{
                width: 44,
                height: 44,
                borderRadius: 12,
                background: 'linear-gradient(135deg, rgba(56,189,248,0.22), rgba(168,85,247,0.22))',
                border: '1px solid rgba(56,189,248,0.45)',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                boxShadow: '0 4px 20px rgba(56,189,248,0.18)',
              }}
            >
              <GitBranch size={22} color="#38bdf8" />
            </div>
            <div>
              <h1
                style={{
                  margin: 0,
                  fontSize: 26,
                  fontWeight: 800,
                  letterSpacing: '-0.02em',
                  background: 'linear-gradient(90deg, #f8fafc, #94a3b8)',
                  WebkitBackgroundClip: 'text',
                  WebkitTextFillColor: 'transparent',
                }}
              >
                Tracemap
              </h1>
              <p style={{ margin: '2px 0 0', color: 'var(--text-muted)', fontSize: 13.5 }}>
                Endpoint, Service & Data Lineage Explorer for Java / Spring Boot
              </p>
            </div>
          </div>
          <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
            <span className="badge" style={{ color: '#4ade80', borderColor: 'rgba(74, 222, 128, 0.3)', background: 'rgba(5, 46, 22, 0.5)' }}>
              <ShieldCheck size={12} /> 127.0.0.1 Local-only
            </span>
            <span className="badge">Read-only · SQLite</span>
          </div>
        </header>

        {/* Workspace Summary Cards */}
        <div
          style={{
            display: 'grid',
            gridTemplateColumns: 'repeat(auto-fit, minmax(180px, 1fr))',
            gap: 12,
            marginBottom: 22,
          }}
        >
          {[
            { label: 'Indexed Services', value: totals.repos, icon: Layers, color: '#38bdf8' },
            { label: 'Total Endpoints', value: totals.endpoints, icon: Globe, color: '#60a5fa' },
            { label: 'Jobs & Listeners', value: totals.jobsAndListeners, icon: Radio, color: '#c084fc' },
            { label: 'Unresolved Sites', value: totals.unresolved, icon: AlertTriangle, color: '#fbbf24' },
          ].map((stat) => {
            const Icon = stat.icon;
            return (
              <div
                key={stat.label}
                style={{
                  background: 'rgba(17, 24, 39, 0.72)',
                  backdropFilter: 'blur(12px)',
                  border: '1px solid var(--border)',
                  borderRadius: 12,
                  padding: '14px 16px',
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                }}
              >
                <div>
                  <div style={{ fontSize: 11.5, color: 'var(--text-muted)', fontWeight: 500 }}>{stat.label}</div>
                  <div style={{ fontSize: 22, fontWeight: 700, marginTop: 3 }}>{stat.value}</div>
                </div>
                <div
                  style={{
                    width: 36,
                    height: 36,
                    borderRadius: 9,
                    background: `${stat.color}18`,
                    border: `1px solid ${stat.color}40`,
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'center',
                  }}
                >
                  <Icon size={17} color={stat.color} />
                </div>
              </div>
            );
          })}
        </div>

        {/* Repo Picker Card */}
        <div
          style={{
            background: 'rgba(17, 24, 39, 0.8)',
            backdropFilter: 'blur(12px)',
            border: '1px solid var(--border-strong)',
            borderRadius: 14,
            padding: 22,
            marginBottom: 24,
            boxShadow: '0 10px 30px rgba(0,0,0,0.35)',
          }}
        >
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'baseline', marginBottom: 12 }}>
            <h2 style={{ margin: 0, fontSize: 15.5, fontWeight: 600 }}>Scan a Local Repository</h2>
            <span style={{ fontSize: 12, color: 'var(--text-muted)' }}>Maven / Gradle · Java 21</span>
          </div>
          <form onSubmit={handleRegisterAndScan} style={{ display: 'flex', gap: 10 }}>
            <input
              className="input"
              placeholder="/path/to/spring-boot-microservice"
              value={repoPath}
              onChange={(e) => setRepoPath(e.target.value)}
            />
            <button
              type="button"
              className="btn"
              onClick={() => {
                setBrowsePath(undefined);
                setBrowseOpen(true);
              }}
            >
              <FolderOpen size={15} /> Browse
            </button>
            <button type="submit" className="btn btn-primary" disabled={!repoPath.trim()}>
              <Play size={15} /> Scan
            </button>
          </form>

          {error && (
            <div style={{ marginTop: 12, color: 'var(--rose)', fontSize: 13, display: 'flex', alignItems: 'center', gap: 6 }}>
              <AlertCircle size={15} /> {error}
            </div>
          )}

          {activeScan && (
            <div
              style={{
                marginTop: 16,
                padding: 13,
                background: 'rgba(9, 13, 22, 0.85)',
                borderRadius: 10,
                border: '1px solid var(--border)',
              }}
            >
              <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 13, marginBottom: 8 }}>
                <span>
                  <strong style={{ color: 'var(--accent)', textTransform: 'uppercase', fontSize: 11.5 }}>
                    {activeScan.phase || activeScan.status}
                  </strong>{' '}
                  · {activeScan.message}
                </span>
                <strong style={{ fontSize: 12.5 }}>{activeScan.progress}%</strong>
              </div>
              <div style={{ height: 7, background: 'var(--surface-2)', borderRadius: 99, overflow: 'hidden' }}>
                <div
                  style={{
                    width: `${activeScan.progress}%`,
                    height: '100%',
                    background:
                      activeScan.status === 'failed'
                        ? 'var(--rose)'
                        : 'linear-gradient(90deg, #38bdf8, #3b82f6)',
                    transition: 'width 0.25s ease',
                  }}
                />
              </div>
            </div>
          )}
        </div>

        {/* Saved Analyses */}
        <div
          style={{
            background: 'rgba(17, 24, 39, 0.78)',
            backdropFilter: 'blur(12px)',
            border: '1px solid var(--border)',
            borderRadius: 14,
            padding: 22,
          }}
        >
          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'space-between',
              marginBottom: 16,
              gap: 12,
              flexWrap: 'wrap',
            }}
          >
            <h2 style={{ margin: 0, fontSize: 15.5, fontWeight: 600 }}>
              Saved Repositories <span style={{ color: 'var(--text-muted)', fontWeight: 400 }}>({repos.length})</span>
            </h2>
            {repos.length > 2 && (
              <div style={{ position: 'relative', width: 260 }}>
                <Search
                  size={14}
                  color="#94a3b8"
                  style={{ position: 'absolute', left: 10, top: '50%', transform: 'translateY(-50%)' }}
                />
                <input
                  className="input"
                  style={{ paddingLeft: 30, paddingTop: 7, paddingBottom: 7, fontSize: 12.5 }}
                  placeholder="Filter repositories..."
                  value={repoFilter}
                  onChange={(e) => setRepoFilter(e.target.value)}
                />
              </div>
            )}
          </div>

          {isLoading ? (
            <p style={{ color: 'var(--text-muted)', fontSize: 13 }}>Loading saved analyses...</p>
          ) : filteredRepos.length === 0 ? (
            <div
              style={{
                padding: '32px 20px',
                textAlign: 'center',
                color: 'var(--text-muted)',
                fontSize: 13.5,
                border: '1px dashed var(--border)',
                borderRadius: 10,
              }}
            >
              {repos.length === 0
                ? 'No repositories scanned yet. Enter a local path or click Browse above to begin.'
                : 'No repositories match your filter.'}
            </div>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              {filteredRepos.map((r: RepoInfo) => {
                const epCount = r.counts?.ENDPOINT || 0;
                const jobCount = r.counts?.JOB || 0;
                const lstCount = r.counts?.LISTENER || 0;
                const unresCount = r.counts?.UNRESOLVED_ITEMS || 0;
                return (
                  <div key={r.id} className="repo-card">
                    <div style={{ minWidth: 0, flex: 1 }}>
                      <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                        <strong style={{ fontSize: 15, color: '#f8fafc' }}>{r.serviceName || r.name}</strong>
                        <span className="badge" style={{ textTransform: 'uppercase', fontSize: 10 }}>
                          {String(r.stack?.buildTool || 'java')}
                        </span>
                        {r.lastScannedAt && (
                          <span
                            style={{
                              fontSize: 11.5,
                              color: '#4ade80',
                              display: 'inline-flex',
                              alignItems: 'center',
                              gap: 4,
                            }}
                          >
                            <CheckCircle2 size={12} /> Scanned {new Date(r.lastScannedAt).toLocaleTimeString()}
                          </span>
                        )}
                      </div>
                      <div
                        style={{
                          fontSize: 12,
                          color: 'var(--text-muted)',
                          marginTop: 4,
                          overflow: 'hidden',
                          textOverflow: 'ellipsis',
                          whiteSpace: 'nowrap',
                        }}
                        title={r.path}
                      >
                        {r.path}
                      </div>
                      <div style={{ display: 'flex', gap: 7, marginTop: 10, flexWrap: 'wrap' }}>
                        <span
                          className="badge"
                          style={{
                            color: epCount > 0 ? '#38bdf8' : 'var(--text-muted)',
                            borderColor: epCount > 0 ? 'rgba(56,189,248,0.35)' : undefined,
                          }}
                        >
                          <Globe size={11} /> Endpoints: {epCount}
                        </span>
                        <span className="badge">
                          <Clock size={11} /> Jobs: {jobCount}
                        </span>
                        <span className="badge">
                          <Radio size={11} /> Listeners: {lstCount}
                        </span>
                        <span
                          className="badge"
                          style={{
                            color: unresCount > 0 ? '#fbbf24' : 'var(--text-muted)',
                            borderColor: unresCount > 0 ? 'rgba(251,191,36,0.35)' : undefined,
                          }}
                        >
                          <AlertTriangle size={11} /> Unresolved: {unresCount}
                        </span>
                      </div>
                    </div>
                    <div style={{ display: 'flex', gap: 8, flexShrink: 0 }}>
                      <button
                        className="btn btn-sm"
                        onClick={() => startScanWithSse(r.id, 'incremental')}
                        title="Re-scan changed files"
                      >
                        <RefreshCw size={13} /> Re-scan
                      </button>
                      <button className="btn btn-sm" onClick={() => handleDelete(r.id)} title="Remove analysis">
                        <Trash2 size={13} />
                      </button>
                      <button className="btn btn-sm btn-primary" onClick={() => onOpenRepo(r.id)}>
                        Open <ArrowRight size={13} />
                      </button>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      </div>

      {/* Directory Browser Modal */}
      {browseOpen && (
        <div
          style={{
            position: 'fixed',
            inset: 0,
            background: 'rgba(0,0,0,0.72)',
            backdropFilter: 'blur(4px)',
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'center',
            zIndex: 50,
          }}
        >
          <div
            style={{
              width: 640,
              maxHeight: '76vh',
              background: 'var(--surface)',
              border: '1px solid var(--border-strong)',
              borderRadius: 12,
              display: 'flex',
              flexDirection: 'column',
              overflow: 'hidden',
              boxShadow: '0 24px 60px rgba(0,0,0,0.55)',
            }}
          >
            <div
              style={{
                padding: '14px 18px',
                borderBottom: '1px solid var(--border)',
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
              }}
            >
              <strong style={{ fontSize: 14.5 }}>Select Repository Folder</strong>
              <button className="btn btn-sm" onClick={() => setBrowseOpen(false)}>
                Close
              </button>
            </div>
            <div style={{ padding: '10px 18px', borderBottom: '1px solid var(--border)', display: 'flex', gap: 6, flexWrap: 'wrap' }}>
              {roots.map((rt) => (
                <button key={rt.path} className="btn btn-sm" onClick={() => setBrowsePath(rt.path)}>
                  {rt.name}
                </button>
              ))}
              {browsePath && (
                <button
                  className="btn btn-sm"
                  onClick={() => {
                    const parent = browsePath.substring(0, browsePath.lastIndexOf('/')) || '/';
                    setBrowsePath(parent);
                  }}
                >
                  .. (Up)
                </button>
              )}
            </div>
            <div style={{ padding: '8px 18px', fontSize: 12, color: 'var(--accent)', fontFamily: 'monospace' }}>
              {browsePath || 'Home'}
            </div>
            <div style={{ overflowY: 'auto', padding: '0 18px 18px', flex: 1 }}>
              {dirs.map((d: DirEntry) => (
                <div
                  key={d.path}
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    padding: '9px 10px',
                    borderRadius: 6,
                    borderBottom: '1px solid var(--border)',
                  }}
                >
                  <div
                    style={{ display: 'flex', alignItems: 'center', gap: 8, cursor: 'pointer', flex: 1 }}
                    onClick={() => setBrowsePath(d.path)}
                  >
                    <FolderOpen size={15} color="#38bdf8" />
                    <span style={{ fontSize: 13 }}>{d.name}</span>
                    {d.hasPom && <span className="badge">Maven</span>}
                    {d.hasGradle && <span className="badge">Gradle</span>}
                    {d.hasGit && <span className="badge">Git</span>}
                  </div>
                  <button
                    className="btn btn-sm btn-primary"
                    onClick={() => {
                      setRepoPath(d.path);
                      setBrowseOpen(false);
                    }}
                  >
                    Select
                  </button>
                </div>
              ))}
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
