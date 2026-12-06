export interface DirEntry {
  name: string;
  path: string;
  hasPom: boolean;
  hasGradle: boolean;
  hasGit: boolean;
}

export interface RepoInfo {
  id: number;
  name: string;
  serviceName: string;
  path: string;
  vcsCommit?: string;
  stack: Record<string, unknown>;
  lastScanId?: number;
  lastScannedAt?: string;
  counts: Record<string, number>;
}

export interface ScanInfo {
  id: number;
  repoId: number;
  startedAt?: string;
  finishedAt?: string;
  status: 'running' | 'done' | 'failed' | 'cancelled';
  phase?: string;
  progress: number;
  message?: string;
  stats?: Record<string, unknown>;
}

export interface NodeDto {
  id: number;
  repoId?: number;
  repoName?: string;
  kind: string;
  key: string;
  name: string;
  attrs: Record<string, unknown>;
  fileId?: number;
  filePath?: string;
  line?: number;
  collapsed?: boolean;
}

export interface EvidenceDto {
  id: number;
  edgeId: number;
  fileId: number;
  file: string;
  line: number;
  snippet?: string;
}

export interface EdgeDto {
  id: number;
  from: number;
  to: number;
  kind: string;
  confidence: 'certain' | 'high' | 'ambiguous' | 'partial' | 'unresolved';
  source: string;
  attrs: Record<string, unknown>;
  evidence: EvidenceDto[];
}

export interface LineageResponse {
  root: number;
  nodes: NodeDto[];
  edges: EdgeDto[];
}

export interface SourceSnippet {
  file: string;
  targetLine: number;
  startLine: number;
  endLine: number;
  lines: { line: number; text: string }[];
}

export interface UnresolvedOccurrence {
  id: number;
  repoId: number;
  nodeId?: number;
  methodName?: string;
  file?: string;
  line: number;
  category: string;
  patternKey: string;
  detail: Record<string, unknown>;
}

export interface UnresolvedPatternGroup {
  patternKey: string;
  category: string;
  count: number;
  examples: UnresolvedOccurrence[];
}

export interface CoverageReport {
  repoId: number;
  endpointsFound: number;
  jobsFound: number;
  listenersFound: number;
  tablesFound: number;
  topicsFound: number;
  externalCallsFound: number;
  linkedExternalCalls: number;
  unresolvedCount: number;
  resolutionRate: number;
  unresolvedPatterns: UnresolvedPatternGroup[];
}

export function getSessionToken(): string {
  const params = new URLSearchParams(window.location.search);
  const urlToken = params.get('token');
  if (urlToken) {
    sessionStorage.setItem('tracemap_token', urlToken);
    return urlToken;
  }
  return sessionStorage.getItem('tracemap_token') || '';
}

export function setSessionToken(token: string) {
  sessionStorage.setItem('tracemap_token', token);
}

async function apiFetch<T>(path: string, init?: RequestInit): Promise<T> {
  const token = getSessionToken();
  const res = await fetch(path, {
    ...init,
    headers: {
      'Content-Type': 'application/json',
      'X-Tracemap-Token': token,
      ...(init?.headers || {}),
    },
  });
  if (!res.ok) {
    const text = await res.text();
    throw new Error(text || `HTTP ${res.status}`);
  }
  const ct = res.headers.get('content-type') || '';
  if (ct.includes('application/json')) {
    return res.json();
  }
  return (await res.text()) as unknown as T;
}

export const api = {
  fsRoots: () => apiFetch<DirEntry[]>('/api/fs/roots'),
  fsList: (path?: string) =>
    apiFetch<DirEntry[]>(`/api/fs/list${path ? `?path=${encodeURIComponent(path)}` : ''}`),
  listRepos: () => apiFetch<RepoInfo[]>('/api/repos'),
  registerRepo: (path: string, name?: string) =>
    apiFetch<RepoInfo>('/api/repos', { method: 'POST', body: JSON.stringify({ path, name }) }),
  deleteRepo: (id: number) => apiFetch<{ deleted: boolean }>(`/api/repos/${id}`, { method: 'DELETE' }),
  startScan: (repoId: number, mode: 'incremental' | 'full' = 'incremental') =>
    apiFetch<{ scanId: number }>(`/api/repos/${repoId}/scan`, {
      method: 'POST',
      body: JSON.stringify({ mode }),
    }),
  getScan: (scanId: number) => apiFetch<ScanInfo>(`/api/scans/${scanId}`),
  cancelScan: (scanId: number) => apiFetch<{ cancelled: boolean }>(`/api/scans/${scanId}/cancel`, { method: 'POST' }),
  queryNodes: (repoId: number, kind: string, q?: string) =>
    apiFetch<NodeDto[]>(
      `/api/repos/${repoId}/nodes?kind=${encodeURIComponent(kind)}&q=${encodeURIComponent(q || '')}&limit=300`
    ),
  getNode: (nodeId: number) => apiFetch<NodeDto>(`/api/nodes/${nodeId}`),
  getLineage: (nodeId: number, dir: 'down' | 'up', depth: number, minConfidence = 'unresolved') =>
    apiFetch<LineageResponse>(
      `/api/nodes/${nodeId}/lineage?dir=${dir}&depth=${depth}&minConfidence=${minConfidence}`
    ),
  getSource: (nodeId: number, context = 15) =>
    apiFetch<SourceSnippet>(`/api/nodes/${nodeId}/source?context=${context}`),
  getCoverage: (repoId: number) => apiFetch<CoverageReport>(`/api/repos/${repoId}/coverage`),
  getYaml: (repoId: number, type: 'rules' | 'env' | 'services') =>
    apiFetch<{ yaml: string }>(`/api/repos/${repoId}/${type}`),
  saveYaml: (repoId: number, type: 'rules' | 'env' | 'services', yaml: string) =>
    apiFetch<{ saved: boolean }>(`/api/repos/${repoId}/${type}`, {
      method: 'PUT',
      body: JSON.stringify({ yaml }),
    }),
  validateRules: (repoId: number, yaml: string) =>
    apiFetch<{ valid: boolean; errors: string[] }>(`/api/repos/${repoId}/rules/validate`, {
      method: 'POST',
      body: JSON.stringify({ yaml }),
    }),
  exportLineage: (nodeId: number, format: 'mermaid' | 'json', dir: 'down' | 'up', depth: number) =>
    apiFetch<string>('/api/export', {
      method: 'POST',
      body: JSON.stringify({ nodeId, format, dir, depth }),
    }),
};
