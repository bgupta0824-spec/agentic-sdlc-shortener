import { decideDemoApproval, demoWorkspace, shortenDemoLink, startDemoScenario } from './demoApi';
import type { DecisionRecord, RunState, WorkspaceData } from './types';

const API_BASE = (import.meta.env.VITE_API_BASE as string | undefined) ?? '';

export interface ApiResult<T> {
  ok: boolean;
  data?: T;
  error?: string;
  /** True when the request did not reach a working API and the local demo was used instead. */
  unavailable?: boolean;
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
      if (res.status === 503) {
        // Service is up but its backend store is not connected: use the fallback.
        return { ok: false, error: networkError, unavailable: true };
      }
      const text = await res.text();
      try {
        const parsed = JSON.parse(text) as { error?: string; message?: string };
        if (parsed && (parsed.error || parsed.message)) {
          return { ok: false, error: parsed.error ?? parsed.message };
        }
      } catch {
        // The host answered with something that is not the API (for example a static 404 page).
      }
      return { ok: false, error: networkError, unavailable: true };
    }
    return { ok: true, data: (await res.json()) as T };
  } catch {
    return { ok: false, error: networkError, unavailable: true };
  }
}

/**
 * Loads runs and their audit logs from orchestrator-core. When the API is not
 * reachable, returns the recorded runs that are built into the page.
 */
export async function fetchWorkspace(): Promise<WorkspaceData | null> {
  try {
    const res = await fetch(`${API_BASE}/api/runs`, { headers: { Accept: 'application/json' } });
    if (!res.ok) {
      return demoWorkspace();
    }
    const runs = (await res.json()) as RunState[];
    if (!Array.isArray(runs)) {
      return demoWorkspace();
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
    return { runs, audits, demo: false };
  } catch {
    return demoWorkspace();
  }
}

export type ApprovalAction = 'approve' | 'reject';

export async function decideApproval(
  runId: string,
  gateId: string,
  action: ApprovalAction,
  approver: string,
  reason?: string,
): Promise<ApiResult<RunState>> {
  const url = `${API_BASE}/api/runs/${encodeURIComponent(runId)}/approvals/${encodeURIComponent(
    gateId,
  )}/${action}`;
  const result = await postJson<RunState>(
    url,
    action === 'reject' ? { approver, reason } : { approver },
    {},
    'The orchestrator API is not reachable.',
  );
  if (result.unavailable) {
    return decideDemoApproval(runId, gateId, action, approver, reason);
  }
  return result;
}

/** Starts a fresh demo run for greenfield, brownfield or ambiguous. */
export async function startScenario(scenarioId: string): Promise<ApiResult<RunState>> {
  const result = await postJson<RunState>(
    `${API_BASE}/api/scenarios/${encodeURIComponent(scenarioId)}/run`,
    {},
    {},
    'The orchestrator API is not reachable.',
  );
  if (result.unavailable) {
    return startDemoScenario(scenarioId);
  }
  return result;
}

export interface ShortLink {
  code: string;
  targetUrl: string;
  /** Full short link when the local demo creates it; the API returns code and target only. */
  shortUrl?: string;
}

export async function shortenLink(targetUrl: string, alias: string): Promise<ApiResult<ShortLink>> {
  const payload: Record<string, string> = { targetUrl };
  if (alias.trim()) {
    payload.alias = alias.trim();
  }
  const live = await postJson<ShortLink>(
    `${API_BASE}/smoke/api/links`,
    payload,
    { 'Idempotency-Key': crypto.randomUUID() },
    'The URL shortener is not reachable on port 8081.',
  );
  if (!live.unavailable) {
    return live;
  }

  // On a deployed page, try the Vercel serverless shortener (short /r/<code> links).
  const isLocal = window.location.hostname === 'localhost' || window.location.hostname === '127.0.0.1';
  if (!isLocal) {
    const hosted = await postJson<ShortLink>('/shorten', payload, {}, 'The hosted shortener is not available.');
    if (!hosted.unavailable) {
      return hosted;
    }
  }

  return shortenDemoLink(targetUrl, alias);
}
