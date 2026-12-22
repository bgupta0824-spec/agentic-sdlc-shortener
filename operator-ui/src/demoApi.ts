import recordedJson from './recordedRuns.json';
import type { DecisionRecord, PendingApproval, RunState, WorkspaceData } from './types';

/**
 * Browser-only fallback used when the orchestrator REST API is not reachable
 * (for example on the static Vercel deployment). It replays the recorded audit
 * trails that are built into the bundle and keeps local changes in
 * localStorage, so the demo works without any server.
 */

interface RecordedData {
  runs: RunState[];
  audits: Record<string, DecisionRecord[]>;
}

const recorded = recordedJson as RecordedData;

export interface DemoShortLink {
  code: string;
  targetUrl: string;
  shortUrl: string;
}

export type DemoResult<T> = { ok: true; data: T } | { ok: false; error: string };

interface DemoRunRecord {
  run: RunState;
  audit: DecisionRecord[];
  script: DecisionRecord[];
  sourceRunId: string;
}

interface ScenarioConfig {
  runId: string;
  sourceRunId: string;
  scenarioId: string;
  mode: string;
}

const SCENARIOS: Record<string, ScenarioConfig> = {
  greenfield: {
    runId: 'demo-greenfield',
    sourceRunId: 'greenfield-url-shortener',
    scenarioId: 'greenfield',
    mode: 'GREENFIELD',
  },
  brownfield: {
    runId: 'demo-brownfield',
    sourceRunId: 'brownfield-bad-patch',
    scenarioId: 'brownfield',
    mode: 'BROWNFIELD',
  },
  ambiguous: {
    runId: 'demo-ambiguous',
    sourceRunId: 'ambiguous-marketing-links',
    scenarioId: 'ambiguous',
    mode: 'AMBIGUOUS',
  },
};

const REASONS: Record<string, string> = {
  'HITL-001-db-schema-migration':
    'A database schema migration needs an owner review before it can continue.',
  'HITL-002-auth-security-change':
    'A security and consent related change needs a security owner review.',
  'HITL-003-release-gate': 'The release gate needs a human sign-off before release.',
};

const STAGE_ARTIFACTS: Record<string, string[]> = {
  INTAKE_NORMALIZE: ['intake/normalized.json'],
  DECOMPOSE: ['plan/decomposition.json'],
  CODEBASE_REASON: ['analysis/codebase.json'],
  POLICY_PREFLIGHT: ['analysis/policy.json'],
  SYNC_BARRIER: ['analysis/merged.json'],
  ARCHITECT: ['design/architecture.json'],
  IMPL_API: ['impl/api.json'],
  IMPL_STORAGE: ['impl/storage.json'],
  IMPL_ANALYTICS: ['impl/analytics.json'],
  IMPL_BARRIER: ['impl/merged.json', 'impl/changes.json'],
  TEST_VERIFY: ['test/report.json'],
  DOC_SYNC: ['docs/sync.json'],
  HITL_RELEASE_GATE: ['release/gate.json'],
  FINALIZE: ['final/summary.json'],
};

const RUNS_KEY = 'agentic-sdlc-demo-runs-v1';
const LINKS_KEY = 'agentic-sdlc-demo-links-v1';

function storageGet(key: string): string | null {
  try {
    return window.localStorage.getItem(key);
  } catch {
    return null;
  }
}

function storageSet(key: string, value: string): void {
  try {
    window.localStorage.setItem(key, value);
  } catch {
    // Storage can be blocked (private mode). The demo still works in memory.
  }
}

function loadDemoRuns(): Record<string, DemoRunRecord> {
  const raw = storageGet(RUNS_KEY);
  if (!raw) {
    return {};
  }
  try {
    const parsed = JSON.parse(raw) as unknown;
    return parsed && typeof parsed === 'object' ? (parsed as Record<string, DemoRunRecord>) : {};
  } catch {
    return {};
  }
}

function saveDemoRuns(runs: Record<string, DemoRunRecord>): void {
  storageSet(RUNS_KEY, JSON.stringify(runs));
}

function loadLinks(): Record<string, string> {
  const raw = storageGet(LINKS_KEY);
  if (!raw) {
    return {};
  }
  try {
    const parsed = JSON.parse(raw) as unknown;
    return parsed && typeof parsed === 'object' ? (parsed as Record<string, string>) : {};
  } catch {
    return {};
  }
}

function saveLinks(links: Record<string, string>): void {
  storageSet(LINKS_KEY, JSON.stringify(links));
}

/** Gives every record a stable id and a linear parent chain for one run. */
function relink(runId: string, records: DecisionRecord[]): DecisionRecord[] {
  return records.map((record, index) => ({
    ...record,
    decisionId: `${runId}-d${index + 1}`,
    parentDecisionId: index === 0 ? null : `${runId}-d${index}`,
  }));
}

function remapAudit(
  sourceRunId: string,
  targetRunId: string,
  records: DecisionRecord[],
): DecisionRecord[] {
  return relink(
    targetRunId,
    records.map((record) => ({
      ...record,
      decisionId: record.decisionId.replace(sourceRunId, targetRunId),
      parentDecisionId: record.parentDecisionId
        ? record.parentDecisionId.replace(sourceRunId, targetRunId)
        : null,
    })),
  );
}

function artifactsFor(audit: DecisionRecord[], sourceRunId: string): Record<string, string> {
  const source = recorded.runs.find((run) => run.runId === sourceRunId);
  const sourceArtifacts = source?.artifacts ?? {};
  const allowed = new Set<string>();
  for (const record of audit) {
    if (record.gateResult === 'PASS') {
      for (const key of STAGE_ARTIFACTS[record.stage] ?? []) {
        allowed.add(key);
      }
    }
  }
  const out: Record<string, string> = {};
  for (const [key, hash] of Object.entries(sourceArtifacts)) {
    if (allowed.has(key)) {
      out[key] = hash;
    }
  }
  return out;
}

function pendingFor(
  runId: string,
  record: DecisionRecord,
  auditUpTo: DecisionRecord[],
): PendingApproval {
  const ruleId = record.policyViolations[0] ?? 'HITL';
  const planVersion = auditUpTo.filter((item) => item.stage === 'REPLAN').length;
  return {
    approvalId: `${runId}-${record.stage}`,
    ruleId,
    stage: record.stage,
    reason: REASONS[ruleId] ?? 'This step needs a human decision before the run can continue.',
    requestedAt: record.timestamp,
    planVersion,
  };
}

function syntheticRecord(stage: string, gateResult: DecisionRecord['gateResult']): DecisionRecord {
  return {
    decisionId: 'pending',
    parentDecisionId: null,
    stage,
    gateResult,
    policyViolations: [],
    retryCount: 0,
    durationMs: 0,
    timestamp: new Date().toISOString(),
  };
}

function isRejected(record: DecisionRecord): boolean {
  return record.policyViolations.some((violation) => violation.startsWith('HITL_REJECTED'));
}

export function demoWorkspace(): WorkspaceData {
  const local = loadDemoRuns();
  const demoRuns = Object.values(local).map((item) => item.run);
  const audits: Record<string, DecisionRecord[]> = { ...recorded.audits };
  for (const item of Object.values(local)) {
    audits[item.run.runId] = item.audit;
  }
  return { runs: [...recorded.runs, ...demoRuns], audits, demo: true };
}

export function startDemoScenario(scenarioId: string): DemoResult<RunState> {
  const config = SCENARIOS[scenarioId];
  if (!config) {
    return { ok: false, error: `Unknown scenario: ${scenarioId}` };
  }
  const sourceAudit = recorded.audits[config.sourceRunId] ?? [];
  const script = remapAudit(config.sourceRunId, config.runId, sourceAudit);
  const firstGateIndex = script.findIndex((record) => record.gateResult === 'WAITING_HITL');
  let run: RunState;
  let audit: DecisionRecord[];
  let remaining: DecisionRecord[];

  if (firstGateIndex === -1) {
    audit = script;
    remaining = [];
    const planVersion = audit.filter((record) => record.stage === 'REPLAN').length;
    run = {
      runId: config.runId,
      scenarioId: config.scenarioId,
      mode: config.mode,
      currentStage: 'FINALIZE',
      planVersion,
      artifacts: artifactsFor(audit, config.sourceRunId),
      pendingApproval: null,
      status: 'COMPLETED',
    };
  } else {
    audit = relink(config.runId, script.slice(0, firstGateIndex + 1));
    remaining = script.slice(firstGateIndex + 1);
    const waiting = audit[audit.length - 1];
    const pending = pendingFor(config.runId, waiting, audit);
    run = {
      runId: config.runId,
      scenarioId: config.scenarioId,
      mode: config.mode,
      currentStage: waiting.stage,
      planVersion: pending.planVersion ?? 0,
      artifacts: artifactsFor(audit, config.sourceRunId),
      pendingApproval: pending,
      status: 'WAITING_HITL',
    };
  }

  const all = loadDemoRuns();
  all[config.runId] = { run, audit, script: remaining, sourceRunId: config.sourceRunId };
  saveDemoRuns(all);
  return { ok: true, data: run };
}

export function decideDemoApproval(
  runId: string,
  gateId: string,
  action: 'approve' | 'reject',
  _approver: string,
  _reason?: string,
): DemoResult<RunState> {
  const all = loadDemoRuns();
  const demo = all[runId];
  if (!demo) {
    return { ok: false, error: `Run ${runId} is not a local demo run.` };
  }
  if (demo.run.status !== 'WAITING_HITL' || !demo.run.pendingApproval) {
    return { ok: false, error: `Run ${runId} is not waiting for an approval.` };
  }
  const pending = demo.run.pendingApproval;
  if (pending.approvalId !== gateId) {
    return { ok: false, error: `Approval ${gateId} was not found for run ${runId}.` };
  }

  let run = demo.run;
  let audit = demo.audit;
  let script = demo.script;

  if (action === 'reject') {
    const failed: DecisionRecord = {
      ...syntheticRecord(pending.stage, 'FAIL'),
      policyViolations: [`HITL_REJECTED: ${pending.ruleId}`],
    };
    audit = relink(runId, [...audit, failed]);
    run = {
      ...run,
      status: 'ROLLED_BACK',
      currentStage: pending.stage,
      pendingApproval: null,
      artifacts: artifactsFor(audit, demo.sourceRunId),
    };
    script = [];
  } else {
    const next = [...script];
    if (next.length > 0 && next[0].stage === pending.stage && isRejected(next[0])) {
      next.shift();
    }
    if (!(next.length > 0 && next[0].stage === pending.stage && next[0].gateResult === 'PASS')) {
      next.unshift(syntheticRecord(pending.stage, 'PASS'));
    }
    const consumed: DecisionRecord[] = [];
    let rest: DecisionRecord[] = [];
    for (let i = 0; i < next.length; i++) {
      consumed.push(next[i]);
      if (next[i].gateResult === 'WAITING_HITL') {
        rest = next.slice(i + 1);
        break;
      }
    }
    const merged = relink(runId, [...audit, ...consumed]);
    const last = merged[merged.length - 1];
    if (rest.length > 0 && last.gateResult === 'WAITING_HITL') {
      const nextPending = pendingFor(runId, last, merged);
      run = {
        ...run,
        status: 'WAITING_HITL',
        currentStage: last.stage,
        pendingApproval: nextPending,
        planVersion: nextPending.planVersion ?? 0,
        artifacts: artifactsFor(merged, demo.sourceRunId),
      };
      audit = merged;
      script = rest;
    } else {
      let finalAudit = merged;
      if (!finalAudit.some((record) => record.stage === 'FINALIZE' && record.gateResult === 'PASS')) {
        finalAudit = relink(runId, [...finalAudit, syntheticRecord('FINALIZE', 'PASS')]);
      }
      const planVersion = finalAudit.filter((record) => record.stage === 'REPLAN').length;
      run = {
        ...run,
        status: 'COMPLETED',
        currentStage: 'FINALIZE',
        pendingApproval: null,
        planVersion,
        artifacts: artifactsFor(finalAudit, demo.sourceRunId),
      };
      audit = finalAudit;
      script = [];
    }
  }

  all[runId] = { ...demo, run, audit, script };
  saveDemoRuns(all);
  return { ok: true, data: run };
}

function encodeTarget(url: string): string {
  return btoa(url).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

function randomCode(): string {
  const alphabet = 'abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789';
  let code = '';
  for (let i = 0; i < 6; i++) {
    code += alphabet[Math.floor(Math.random() * alphabet.length)];
  }
  return code;
}

export function shortenDemoLink(targetUrl: string, alias: string): DemoResult<DemoShortLink> {
  let parsed: URL;
  try {
    parsed = new URL(targetUrl.trim());
  } catch {
    return { ok: false, error: 'Type a full URL that starts with http:// or https://.' };
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    return { ok: false, error: 'Only http:// and https:// links are allowed.' };
  }
  const links = loadLinks();
  const wanted = alias.trim();
  let code: string;
  if (wanted) {
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(wanted)) {
      return { ok: false, error: 'Use only letters, numbers, "-" and "_" in the alias.' };
    }
    if (links[wanted] && links[wanted] !== parsed.href) {
      return { ok: false, error: `The alias "${wanted}" is already used. Pick another alias.` };
    }
    code = wanted;
  } else {
    code = randomCode();
    while (links[code]) {
      code = randomCode();
    }
  }
  links[code] = parsed.href;
  saveLinks(links);
  const base = `${window.location.origin}${window.location.pathname}`;
  const shortUrl = `${base}#/go/${encodeURIComponent(code)}?u=${encodeTarget(parsed.href)}`;
  return { ok: true, data: { code, targetUrl: parsed.href, shortUrl } };
}
