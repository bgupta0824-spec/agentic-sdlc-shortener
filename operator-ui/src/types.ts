export type RunStatus =
  | 'RUNNING'
  | 'WAITING_HITL'
  | 'ROLLED_BACK'
  | 'SAFE_STOP_MANUAL_INTERVENTION'
  | 'FAILED'
  | 'COMPLETED';
export type GateResult = 'PASS' | 'FAIL' | 'SKIPPED' | 'WAITING_HITL';

export interface PendingApproval {
  approvalId: string;
  ruleId: string;
  stage: string;
  reason: string;
  requestedAt: string;
  planVersion?: number;
  artifactHash?: string;
}

export interface RunState {
  runId: string;
  scenarioId: string;
  mode: string;
  currentStage: string;
  planVersion: number;
  artifacts: Record<string, string>;
  pendingApproval: PendingApproval | null;
  status: RunStatus;
}

export interface DecisionRecord {
  decisionId: string;
  parentDecisionId: string | null;
  stage: string;
  gateResult: GateResult;
  policyViolations: string[];
  retryCount: number;
  durationMs: number;
  timestamp: string;
}

export interface WorkspaceData {
  runs: RunState[];
  audits: Record<string, DecisionRecord[]>;
  /** True when the data comes from the built-in browser demo, not the REST API. */
  demo?: boolean;
}

export const ALL_STAGES = [
  'INTAKE_NORMALIZE',
  'DECOMPOSE',
  'CODEBASE_REASON',
  'POLICY_PREFLIGHT',
  'SYNC_BARRIER',
  'ARCHITECT',
  'IMPL_API',
  'IMPL_STORAGE',
  'IMPL_ANALYTICS',
  'IMPL_BARRIER',
  'TEST_VERIFY',
  'DOC_SYNC',
  'HITL_RELEASE_GATE',
  'FINALIZE',
] as const;

export type StageName = (typeof ALL_STAGES)[number];
