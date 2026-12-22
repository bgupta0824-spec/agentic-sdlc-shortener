import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  decideApproval,
  fetchWorkspace,
  shortenLink,
  startScenario,
  type ApprovalAction,
  type ShortLink,
} from './api';
import {
  ALL_STAGES,
  type DecisionRecord,
  type RunState,
  type StageName,
  type WorkspaceData,
} from './types';

interface ScenarioCard {
  id: 'greenfield' | 'brownfield' | 'ambiguous';
  title: string;
  goal: string;
}

const SCENARIOS: ScenarioCard[] = [
  {
    id: 'greenfield',
    title: 'Greenfield',
    goal: 'Build a new URL shortener from scratch.',
  },
  {
    id: 'brownfield',
    title: 'Brownfield',
    goal: 'Extend the existing service: expiry, paging and a circuit breaker.',
  },
  {
    id: 'ambiguous',
    title: 'Ambiguous',
    goal: '"Make links safer and faster for marketing teams."',
  },
];

const RECORDED_RUN_IDS = [
  'greenfield-url-shortener',
  'brownfield-bad-patch',
  'brownfield-retry',
  'ambiguous-marketing-links',
];

const RUN_ORDER = [
  'demo-greenfield',
  'demo-brownfield',
  'demo-ambiguous',
  ...RECORDED_RUN_IDS,
];

interface Lane {
  title: string;
  stages: StageName[];
  parallel?: boolean;
}

const PIPELINE: Lane[] = [
  { title: 'Understand the requirement', stages: ['INTAKE_NORMALIZE'] },
  { title: 'Break it into tasks', stages: ['DECOMPOSE'] },
  {
    title: 'Analyse the code and the rules (2 tasks in parallel)',
    stages: ['CODEBASE_REASON', 'POLICY_PREFLIGHT'],
    parallel: true,
  },
  { title: 'Join', stages: ['SYNC_BARRIER'] },
  { title: 'Design', stages: ['ARCHITECT'] },
  {
    title: 'Build (3 tasks in parallel)',
    stages: ['IMPL_API', 'IMPL_STORAGE', 'IMPL_ANALYTICS'],
    parallel: true,
  },
  { title: 'Join', stages: ['IMPL_BARRIER'] },
  { title: 'Test', stages: ['TEST_VERIFY'] },
  { title: 'Update docs', stages: ['DOC_SYNC'] },
  { title: 'Human release gate', stages: ['HITL_RELEASE_GATE'] },
  { title: 'Finish', stages: ['FINALIZE'] },
];

type StageDisplay = 'done' | 'failed' | 'waiting' | 'active' | 'pending';

const STAGE_STATE_LABEL: Record<StageDisplay, string> = {
  done: 'passed',
  failed: 'failed',
  waiting: 'needs your approval',
  active: 'running',
  pending: 'not started',
};

function replanTargetOf(record: DecisionRecord): StageName | null {
  for (const violation of record.policyViolations) {
    const match = violation.match(/REPLAN to ([A-Z_]+)/);
    if (match && (ALL_STAGES as readonly string[]).includes(match[1])) {
      return match[1] as StageName;
    }
  }
  return null;
}

function pendingAfterReplan(stage: string, log: DecisionRecord[], latestIndex: number): boolean {
  const stageIndex = (ALL_STAGES as readonly string[]).indexOf(stage);
  for (let i = latestIndex + 1; i < log.length; i++) {
    const record = log[i];
    if (record.stage !== 'REPLAN') {
      continue;
    }
    const target = replanTargetOf(record);
    const targetIndex = target ? (ALL_STAGES as readonly string[]).indexOf(target) : -1;
    if (targetIndex < 0 || stageIndex < 0 || stageIndex >= targetIndex) {
      return true;
    }
  }
  return false;
}

function stageDisplay(stage: string, run: RunState, log: DecisionRecord[]): StageDisplay {
  if (run.status === 'WAITING_HITL' && run.pendingApproval?.stage === stage) {
    return 'waiting';
  }
  if (run.status === 'RUNNING' && run.currentStage === stage) {
    return 'active';
  }
  let latestIndex = -1;
  for (let i = log.length - 1; i >= 0; i--) {
    if (log[i].stage === stage) {
      latestIndex = i;
      break;
    }
  }
  if (latestIndex === -1) {
    return run.status === 'FAILED' && run.currentStage === stage ? 'failed' : 'pending';
  }
  const latest = log[latestIndex];
  if (latest.gateResult === 'PASS' || latest.gateResult === 'WAITING_HITL') {
    if (latest.gateResult === 'WAITING_HITL' && run.status === 'WAITING_HITL') {
      return 'waiting';
    }
    return pendingAfterReplan(stage, log, latestIndex) ? 'pending' : 'done';
  }
  if (latest.gateResult === 'FAIL') {
    return run.status === 'FAILED' || run.status === 'ROLLED_BACK' ? 'failed' : 'pending';
  }
  return 'pending';
}

function replanCount(stage: string, log: DecisionRecord[]): number {
  return log.filter(
    (r) =>
      r.stage === 'REPLAN' &&
      r.policyViolations.some((v) => v.startsWith(`CONTRACT_INVALIDATED@${stage}`)),
  ).length;
}

function retryCount(stage: string, log: DecisionRecord[]): number {
  return log.filter((r) => r.stage === stage && r.retryCount > 0).length;
}

function formatTime(iso: string): string {
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) {
    return iso;
  }
  return date.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit' });
}

function outcomeText(run: RunState): string {
  switch (run.status) {
    case 'COMPLETED':
      return `All steps passed. The artifacts are in runs/${run.runId}/artifacts.`;
    case 'WAITING_HITL':
      return `Paused at ${run.currentStage}. It needs a human decision before it can continue.`;
    case 'ROLLED_BACK':
      return 'The change was rejected. The service folder was restored from the snapshot.';
    case 'FAILED':
      return `The run stopped at ${run.currentStage}. The audit trail shows why.`;
    case 'SAFE_STOP_MANUAL_INTERVENTION':
      return `Rollback failed. A human must check runs/${run.runId}/snapshots.`;
    default:
      return 'The run is in progress.';
  }
}

export default function App() {
  const [data, setData] = useState<WorkspaceData | null>(null);
  const [source, setSource] = useState<'live' | 'demo' | null>(null);
  const [selectedRunId, setSelectedRunId] = useState<string | null>(null);
  const [busy, setBusy] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [approver, setApprover] = useState('reviewer');
  const [rejectReason, setRejectReason] = useState('');
  const [targetUrl, setTargetUrl] = useState('');
  const [alias, setAlias] = useState('');
  const [shortLink, setShortLink] = useState<ShortLink | null>(null);
  const [shortError, setShortError] = useState<string | null>(null);

  const refresh = useCallback(async () => {
    const workspace = await fetchWorkspace();
    if (workspace) {
      setData(workspace);
      setSource(workspace.demo ? 'demo' : 'live');
      setSelectedRunId((current) =>
        current && workspace.runs.some((r) => r.runId === current) ? current : current,
      );
    } else {
      setSource(null);
    }
  }, []);

  useEffect(() => {
    void refresh();
  }, [refresh]);

  const runList = useMemo(() => {
    const runs = data?.runs ?? [];
    return runs
      .filter((r) => RUN_ORDER.includes(r.runId))
      .sort((a, b) => RUN_ORDER.indexOf(a.runId) - RUN_ORDER.indexOf(b.runId));
  }, [data]);

  const selectedRun = useMemo(
    () => runList.find((r) => r.runId === selectedRunId) ?? null,
    [runList, selectedRunId],
  );

  const log = useMemo(
    () => (selectedRun && data ? data.audits[selectedRun.runId] ?? [] : []),
    [data, selectedRun],
  );

  const pending = selectedRun?.status === 'WAITING_HITL' ? selectedRun.pendingApproval : null;

  const startRun = async (scenario: ScenarioCard) => {
    setBusy(scenario.id);
    setNotice(null);
    const result = await startScenario(scenario.id);
    if (result.ok && result.data) {
      const runId = result.data.runId;
      setSelectedRunId(runId);
      await refresh();
      setNotice(`Started ${scenario.title}. ${outcomeText(result.data)}`);
    } else {
      setNotice(result.error ?? 'Could not start the run.');
    }
    setBusy(null);
  };

  const decide = async (action: ApprovalAction) => {
    if (!selectedRun || !pending) {
      return;
    }
    const gateId = pending.approvalId;
    const who = approver.trim() || 'reviewer';
    const reason = rejectReason.trim() || 'Rejected by reviewer';
    setBusy(action);
    setNotice(null);
    const result = await decideApproval(
      selectedRun.runId,
      gateId,
      action,
      who,
      action === 'reject' ? reason : undefined,
    );
    if (result.ok && result.data) {
      setSelectedRunId(selectedRun.runId);
      await refresh();
      setRejectReason('');
      setNotice(
        action === 'approve'
          ? `Approved by ${who}. Run status: ${result.data.status}.`
          : `Rejected by ${who}. Run status: ${result.data.status}.`,
      );
    } else {
      setNotice(result.error ?? 'The decision failed.');
    }
    setBusy(null);
  };

  const submitShortLink = async () => {
    setShortError(null);
    setShortLink(null);
    if (!targetUrl.trim()) {
      setShortError('Type a URL first.');
      return;
    }
    setBusy('shorten');
    const result = await shortenLink(targetUrl, alias);
    if (result.ok && result.data) {
      setShortLink(result.data);
    } else {
      setShortError(result.error ?? 'Could not create the link.');
    }
    setBusy(null);
  };

  const replans = log.filter((r) => r.stage === 'REPLAN').length;

  return (
    <div className="page">
      <header className="header">
        <div>
          <h1>
            Agentic Software Engineering System
            <span className="title-sub">URL Shortener</span>
          </h1>
          <p className="sub">
            A requirement goes through the software lifecycle step by step. A person approves high
            impact steps.
          </p>
        </div>
        <div className="header-right">
          <span
            className={
              source === 'live' ? 'pill ok' : source === 'demo' ? 'pill demo' : 'pill bad'
            }
          >
            {source === 'live' ? 'Live' : source === 'demo' ? 'Demo mode' : 'Offline'}
          </span>
          <button type="button" className="btn ghost" onClick={() => void refresh()}>
            Refresh
          </button>
        </div>
      </header>

      {notice && (
        <div className="notice" role="status">
          {notice}
        </div>
      )}

      {source === 'demo' && (
        <div className="banner info">
          Demo mode: no backend server is connected. The recorded runs are built into this page,
          and scenario runs and approvals run in your browser. Short links use the hosted
          shortener when its store is connected, or stay in your browser otherwise.
        </div>
      )}

      {source === null && (
        <div className="banner bad">
          The orchestrator API is not reachable and the demo data could not load. Press Refresh to
          try again.
        </div>
      )}

      <section className="card">
        <h2>1. Pick a scenario and run it</h2>
        <p className="muted">
          Each run uses recorded step outputs, so it gives the same result every time. You make the
          approval decisions.
        </p>
        <div className="scenario-grid">
          {SCENARIOS.map((scenario) => (
            <div className="scenario" key={scenario.id}>
              <h3>{scenario.title}</h3>
              <p>{scenario.goal}</p>
              <button
                type="button"
                className="btn primary"
                disabled={source === null || busy !== null}
                onClick={() => void startRun(scenario)}
              >
                {busy === scenario.id ? 'Running…' : `Run ${scenario.title.toLowerCase()}`}
              </button>
            </div>
          ))}
        </div>
      </section>

      {runList.length > 0 && (
        <section className="card">
          <h2>Runs</h2>
          <div className="run-list">
            {runList.map((run) => (
              <button
                type="button"
                key={run.runId}
                className={run.runId === selectedRunId ? 'run-item active' : 'run-item'}
                onClick={() => setSelectedRunId(run.runId)}
              >
                <span className="run-id">{run.runId}</span>
                <span className={`tag status-${run.status.toLowerCase()}`}>{run.status}</span>
              </button>
            ))}
          </div>
        </section>
      )}

      {selectedRun && (
        <>
          <section className="card">
            <h2>2. Pipeline: {selectedRun.runId}</h2>
            <p className="muted">
              {selectedRun.mode} scenario · plan version {selectedRun.planVersion}
              {replans > 0 ? ` · re-planned ${replans} time(s)` : ''} ·{' '}
              {Object.keys(selectedRun.artifacts).length} artifacts made
            </p>
            <div className="pipeline">
              {PIPELINE.map((lane) => (
                <div className="lane" key={`${lane.title}-${lane.stages.join('-')}`}>
                  <div className="lane-title">
                    {lane.title}
                    {lane.parallel && <span className="tag parallel">parallel</span>}
                  </div>
                  <div className="lane-stages">
                    {lane.stages.map((stage) => {
                      const display = stageDisplay(stage, selectedRun, log);
                      const retries = retryCount(stage, log);
                      const stageReplans = replanCount(stage, log);
                      return (
                        <div className={`stage ${display}`} key={stage}>
                          <span className="stage-name">{stage}</span>
                          <span className="stage-state">{STAGE_STATE_LABEL[display]}</span>
                          {retries > 0 && <span className="tag retry">retry ×{retries}</span>}
                          {stageReplans > 0 && (
                            <span className="tag replan">re-plan ×{stageReplans}</span>
                          )}
                        </div>
                      );
                    })}
                  </div>
                </div>
              ))}
            </div>
          </section>

          {pending && (
            <section className="card gate">
              <h2>3. Your decision is needed</h2>
              <p>
                The pipeline paused at <strong>{pending.stage}</strong>. Rule{' '}
                <code>{pending.ruleId}</code> needs a human decision before the run can continue.
              </p>
              {pending.reason && <p className="muted">{pending.reason}</p>}
              <div className="form-row">
                <label>
                  Your name
                  <input value={approver} onChange={(e) => setApprover(e.target.value)} />
                </label>
                <label>
                  Reason (used when you reject)
                  <input
                    value={rejectReason}
                    placeholder="For example: tests do not cover the change"
                    onChange={(e) => setRejectReason(e.target.value)}
                  />
                </label>
              </div>
              <div className="actions">
                <button
                  type="button"
                  className="btn primary"
                  disabled={busy !== null}
                  onClick={() => void decide('approve')}
                >
                  {busy === 'approve' ? 'Approving…' : 'Approve and continue'}
                </button>
                <button
                  type="button"
                  className="btn danger"
                  disabled={busy !== null}
                  onClick={() => void decide('reject')}
                >
                  {busy === 'reject' ? 'Rejecting…' : 'Reject and roll back'}
                </button>
              </div>
            </section>
          )}

          <section className="card">
            <h2>{pending ? '4. Result so far' : '3. Result'}</h2>
            <div className="result-head">
              <span className={`tag status-${selectedRun.status.toLowerCase()}`}>
                {selectedRun.status}
              </span>
              <span className="result-text">{outcomeText(selectedRun)}</span>
            </div>
            <h3 className="audit-title">Decision trail ({log.length})</h3>
            <ol className="audit">
              {log.map((record) => (
                <li key={record.decisionId}>
                  <span className={`tag result-${record.gateResult.toLowerCase()}`}>
                    {record.gateResult}
                  </span>
                  <span className="audit-stage">{record.stage}</span>
                  {record.policyViolations.length > 0 && (
                    <span className="audit-note">{record.policyViolations.join('; ')}</span>
                  )}
                  <span className="audit-time">{formatTime(record.timestamp)}</span>
                </li>
              ))}
            </ol>
          </section>
        </>
      )}

      <section className="card">
        <h2>Try the URL shortener</h2>
        <p className="muted">
          {source === 'demo'
            ? 'This is a static demo of the service the pipeline builds. Short links work in any browser: the hosted shortener makes short /r/<code> links, or the page falls back to a self-contained link.'
            : 'This is the service the pipeline builds. The short link works on this computer only.'}
        </p>
        <div className="form-row">
          <label className="grow">
            Long URL
            <input
              value={targetUrl}
              placeholder="https://example.com/page"
              onChange={(e) => setTargetUrl(e.target.value)}
            />
          </label>
          <label>
            Custom alias (optional)
            <input value={alias} placeholder="my-link" onChange={(e) => setAlias(e.target.value)} />
          </label>
          <button
            type="button"
            className="btn primary"
            disabled={busy !== null}
            onClick={() => void submitShortLink()}
          >
            {busy === 'shorten' ? 'Working…' : 'Shorten'}
          </button>
        </div>
        {shortError && <div className="banner bad">{shortError}</div>}
        {shortLink && (
          <div className="short-result">
            <div>
              Short link:{' '}
              <a
                href={shortLink.shortUrl ?? `http://127.0.0.1:8081/${shortLink.code}`}
                target="_blank"
                rel="noreferrer"
              >
                {shortLink.shortUrl ?? `http://127.0.0.1:8081/${shortLink.code}`}
              </a>
            </div>
            <div className="muted">Goes to {shortLink.targetUrl}</div>
          </div>
        )}
      </section>
    </div>
  );
}
