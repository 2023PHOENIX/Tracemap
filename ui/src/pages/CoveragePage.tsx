import React, { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ArrowLeft, PlusCircle, CheckCircle2 } from 'lucide-react';
import { api, UnresolvedPatternGroup } from '../api/client';

interface CoveragePageProps {
  repoId: number;
  onBack: () => void;
}

export const CoveragePage: React.FC<CoveragePageProps> = ({ repoId, onBack }) => {
  const qc = useQueryClient();
  const [ruleModalPattern, setRuleModalPattern] = useState<UnresolvedPatternGroup | null>(null);
  const [ruleYaml, setRuleYaml] = useState('');
  const [savedMsg, setSavedMsg] = useState<string | null>(null);

  const { data: cov, isLoading } = useQuery({
    queryKey: ['coverage', repoId],
    queryFn: () => api.getCoverage(repoId),
  });

  const openCreateRule = async (group: UnresolvedPatternGroup) => {
    const existing = await api.getYaml(repoId, 'rules');
    const parts = (group.patternKey || '').split('.');
    const method = parts.pop() || 'call';
    const type = parts.join('.') || 'com.example.Client';
    const snippet = `
  - id: rule-${method.toLowerCase()}
    match:
      type: ${type}
      methods: [${method}]
    http_method: POST
    url_arg: 0
`;
    const base = existing.yaml.trim()
      ? existing.yaml
      : 'version: 1\n\nhttp_clients:';
    setRuleYaml(base + (base.includes('http_clients:') ? snippet : '\nhttp_clients:' + snippet));
    setRuleModalPattern(group);
  };

  const handleSaveAndRescan = async () => {
    await api.saveYaml(repoId, 'rules', ruleYaml);
    setRuleModalPattern(null);
    setSavedMsg('Rule saved to .tracemap/rules/custom.yml — re-scanning...');
    const { scanId } = await api.startScan(repoId, 'incremental');
    const poll = setInterval(async () => {
      const s = await api.getScan(scanId);
      if (s.status !== 'running') {
        clearInterval(poll);
        setSavedMsg('Re-scan complete!');
        qc.invalidateQueries({ queryKey: ['coverage', repoId] });
      }
    }, 400);
  };

  return (
    <div style={{ maxWidth: 1000, margin: '0 auto', padding: '24px' }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 12, marginBottom: 20 }}>
        <button className="btn btn-sm" onClick={onBack}>
          <ArrowLeft size={14} /> Back to Explorer
        </button>
        <h1 style={{ margin: 0, fontSize: 20 }}>Coverage & Unresolved Calls</h1>
      </div>

      {savedMsg && (
        <div style={{ marginBottom: 16, padding: 10, borderRadius: 6, background: '#052e16', border: '1px solid #22c55e', fontSize: 13, display: 'flex', alignItems: 'center', gap: 6 }}>
          <CheckCircle2 size={15} color="#22c55e" /> {savedMsg}
        </div>
      )}

      {isLoading || !cov ? (
        <p style={{ color: 'var(--text-muted)' }}>Loading coverage...</p>
      ) : (
        <>
          <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(140px, 1fr))', gap: 12, marginBottom: 24 }}>
            {[
              { label: 'Endpoints', val: cov.endpointsFound },
              { label: 'Jobs', val: cov.jobsFound },
              { label: 'Listeners', val: cov.listenersFound },
              { label: 'Tables', val: cov.tablesFound },
              { label: 'Topics', val: cov.topicsFound },
              { label: 'External Calls', val: `${cov.linkedExternalCalls}/${cov.externalCallsFound} linked` },
              { label: 'Unresolved', val: cov.unresolvedCount },
              { label: 'Resolution Rate', val: `${Math.round(cov.resolutionRate * 100)}%` },
            ].map((c) => (
              <div
                key={c.label}
                style={{
                  background: 'var(--surface)',
                  border: '1px solid var(--border)',
                  borderRadius: 8,
                  padding: '12px 14px',
                }}
              >
                <div style={{ fontSize: 11, color: 'var(--text-muted)' }}>{c.label}</div>
                <div style={{ fontSize: 20, fontWeight: 700, marginTop: 4 }}>{c.val}</div>
              </div>
            ))}
          </div>

          <div style={{ background: 'var(--surface)', border: '1px solid var(--border)', borderRadius: 10, padding: 18 }}>
            <h2 style={{ margin: '0 0 12px', fontSize: 15 }}>Unresolved Patterns</h2>
            {cov.unresolvedPatterns.length === 0 ? (
              <p style={{ color: 'var(--green)', fontSize: 13 }}>No unresolved call sites detected.</p>
            ) : (
              <div style={{ overflowX: 'auto' }}>
              <table style={{ width: '100%', borderCollapse: 'collapse', fontSize: 13 }}>
                <thead>
                  <tr style={{ textAlign: 'left', borderBottom: '1px solid var(--border)', color: 'var(--text-muted)' }}>
                    <th style={{ padding: '8px 6px' }}>Pattern</th>
                    <th style={{ padding: '8px 6px' }}>Category</th>
                    <th style={{ padding: '8px 6px' }}>Count</th>
                    <th style={{ padding: '8px 6px' }}>Example Location</th>
                    <th style={{ padding: '8px 6px' }}>Action</th>
                  </tr>
                </thead>
                <tbody>
                  {cov.unresolvedPatterns.map((g) => (
                    <tr key={`${g.category}-${g.patternKey}`} style={{ borderBottom: '1px solid var(--border)' }}>
                      <td style={{ padding: '10px 6px', fontFamily: 'monospace', fontSize: 12 }}>{g.patternKey}</td>
                      <td style={{ padding: '10px 6px' }}><span className="badge">{g.category}</span></td>
                      <td style={{ padding: '10px 6px', fontWeight: 700 }}>{g.count}</td>
                      <td style={{ padding: '10px 6px', fontSize: 12, color: 'var(--text-muted)' }}>
                        {g.examples[0] ? `${g.examples[0].file}:${g.examples[0].line}` : '-'}
                      </td>
                      <td style={{ padding: '10px 6px' }}>
                        <button className="btn btn-sm btn-primary" onClick={() => openCreateRule(g)}>
                          <PlusCircle size={13} /> Create Rule
                        </button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
              </div>
            )}
          </div>
        </>
      )}

      {ruleModalPattern && (
        <div style={{ position: 'fixed', inset: 0, background: 'rgba(0,0,0,0.65)', display: 'flex', alignItems: 'center', justifyContent: 'center', zIndex: 50 }}>
          <div style={{ width: 640, background: 'var(--surface)', border: '1px solid var(--border)', borderRadius: 10, padding: 18 }}>
            <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 10 }}>
              <strong>Create Rule for {ruleModalPattern.patternKey}</strong>
              <button className="btn btn-sm" onClick={() => setRuleModalPattern(null)}>Cancel</button>
            </div>
            <textarea
              value={ruleYaml}
              onChange={(e) => setRuleYaml(e.target.value)}
              rows={15}
              style={{ width: '100%', background: 'var(--bg)', color: 'var(--text)', border: '1px solid var(--border)', borderRadius: 6, padding: 10, fontFamily: 'monospace', fontSize: 12 }}
            />
            <div style={{ marginTop: 12, display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
              <button className="btn btn-sm btn-primary" onClick={handleSaveAndRescan}>
                Save Rule & Re-scan
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
