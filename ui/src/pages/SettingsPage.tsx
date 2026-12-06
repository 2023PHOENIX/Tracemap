import React, { useEffect, useState } from 'react';
import { ArrowLeft, Save, CheckCircle2, AlertCircle } from 'lucide-react';
import { api } from '../api/client';

interface SettingsPageProps {
  repoId: number;
  onBack: () => void;
}

export const SettingsPage: React.FC<SettingsPageProps> = ({ repoId, onBack }) => {
  const [tab, setTab] = useState<'rules' | 'env' | 'services'>('rules');
  const [yaml, setYaml] = useState('');
  const [status, setStatus] = useState<{ ok: boolean; msg: string } | null>(null);

  useEffect(() => {
    setStatus(null);
    api.getYaml(repoId, tab).then((res) => setYaml(res.yaml || ''));
  }, [repoId, tab]);

  const handleSave = async () => {
    setStatus(null);
    if (tab === 'rules' && yaml.trim()) {
      const val = await api.validateRules(repoId, yaml);
      if (!val.valid) {
        setStatus({ ok: false, msg: val.errors.join('; ') });
        return;
      }
    }
    await api.saveYaml(repoId, tab, yaml);
    setStatus({ ok: true, msg: `Saved .tracemap/${tab === 'rules' ? 'rules/custom.yml' : tab + '.yml'}` });
  };

  return (
    <div style={{ maxWidth: 900, margin: '0 auto', padding: 24 }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 12, marginBottom: 20 }}>
        <button className="btn btn-sm" onClick={onBack}>
          <ArrowLeft size={14} /> Back to Explorer
        </button>
        <h1 style={{ margin: 0, fontSize: 20 }}>Rules, Environment & Service Mappings</h1>
      </div>

      <div style={{ display: 'flex', gap: 8, marginBottom: 14 }}>
        {(['rules', 'env', 'services'] as const).map((t) => (
          <button
            key={t}
            className={`btn btn-sm ${tab === t ? 'btn-primary' : ''}`}
            onClick={() => setTab(t)}
          >
            {t === 'rules' ? 'rules/custom.yml' : `${t}.yml`}
          </button>
        ))}
      </div>

      <textarea
        value={yaml}
        onChange={(e) => setYaml(e.target.value)}
        rows={18}
        placeholder={`# Edit ${tab} YAML here...`}
        style={{
          width: '100%',
          background: 'var(--surface)',
          color: 'var(--text)',
          border: '1px solid var(--border)',
          borderRadius: 8,
          padding: 12,
          fontFamily: 'ui-monospace, SFMono-Regular, Menlo, monospace',
          fontSize: 12.5,
        }}
      />

      <div style={{ marginTop: 12, display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
        <div>
          {status && (
            <span style={{ fontSize: 13, color: status.ok ? 'var(--green)' : 'var(--rose)', display: 'inline-flex', alignItems: 'center', gap: 6 }}>
              {status.ok ? <CheckCircle2 size={15} /> : <AlertCircle size={15} />}
              {status.msg}
            </span>
          )}
        </div>
        <button className="btn btn-primary" onClick={handleSave}>
          <Save size={14} /> Save
        </button>
      </div>
    </div>
  );
};
