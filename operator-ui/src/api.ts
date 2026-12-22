import type { DecisionRecord, RunState, WorkspaceData } from './types';

const API_BASE = (import.meta.env.VITE_API_BASE as string | undefined) ?? '';

export interface ApiResult<T> {
  ok: boolean;
  data?: T;
  error?: string;
}

async function readError(res: Response): Promise<string> {
  try {
    const body = (await res.json()) as { error?: string; message?: string };
    return body.error ?? body.message ?? `HTTP ${res.status}`;
  } catch {
    return `HTTP ${res.status}`;
  }
}

async function postJson<T>(
  url: string,
  body: unknown,
  headers: Record<string, string> = {},
  networkError = 'The service is not reachable.',
): Promise<ApiResult<T>> {
  try {
    const res = await fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...headers },
      body: JSON.stringify(body),
    });
    if (!res.ok) {
      return { ok: false, error: await readError(res) };
    }
    return { ok: true, data: (await res.json()) as T };
  } catch {
    return { ok: false, error: networkError };
  }
}

/** Loads runs and their audit logs from orchestrator-core. Returns null when unreachable. */
export async function fetchWorkspace(): Promise<WorkspaceData | null> {
  try {
    const res = await fetch(`${API_BASE}/api/runs`, { headers: { Accept: 'application/json' } });
    if (!res.ok) {
      return null;
    }
    const runs = (await res.json()) as RunState[];
    if (!Array.isArray(runs)) {
      return null;
    }
    const audits: Record<string, DecisionRecord[]> = {};
    await Promise.all(
      runs.map(async (run) => {
        try {
          const auditRes = await fetch(
            `${API_BASE}/api/runs/${encodeURIComponent(run.runId)}/audit`,
          );
          audits[run.runId] = auditRes.ok ? ((await auditRes.json()) as DecisionRecord[]) : [];
        } catch {
          audits[run.runId] = [];
        }
      }),
    );
    return { runs, audits };
  } catch {
    return null;
  }
}

export type ApprovalAction = 'approve' | 'reject';

export function decideApproval(
  runId: string,
  gateId: string,
  action: ApprovalAction,
  approver: string,
  reason?: string,
): Promise<ApiResult<RunState>> {
  const url = `${API_BASE}/api/runs/${encodeURIComponent(runId)}/approvals/${encodeURIComponent(
    gateId,
  )}/${action}`;
  return postJson<RunState>(
    url,
    action === 'reject' ? { approver, reason } : { approver },
    {},
    'The orchestrator API is not reachable.',
  );
}

/** Starts a fresh demo run for greenfield, brownfield or ambiguous. */
export function startScenario(scenarioId: string): Promise<ApiResult<RunState>> {
  return postJson<RunState>(
    `${API_BASE}/api/scenarios/${encodeURIComponent(scenarioId)}/run`,
    {},
    {},
    'The orchestrator API is not reachable.',
  );
}

export interface ShortLink {
  code: string;
  targetUrl: string;
}

export function shortenLink(targetUrl: string, alias: string): Promise<ApiResult<ShortLink>> {
  const payload: Record<string, string> = { targetUrl };
  if (alias.trim()) {
    payload.alias = alias.trim();
  }
  return postJson<ShortLink>(
    `${API_BASE}/smoke/api/links`,
    payload,
    { 'Idempotency-Key': crypto.randomUUID() },
    'The URL shortener is not reachable on port 8081.',
  );
}
