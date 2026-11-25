// Mirrors the backend DTOs (backend/src/main/java/dev/playforge/api/dto).

export type RunStatus = 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED';
export type StepType = 'CODE' | 'REVIEW' | 'FIX' | 'PLAYTEST' | 'COMMIT';
/** FULL: review, fix and a gating playtest. SINGLE: single-agent control group (no review or fix; the playtest only records). */
export type Pipeline = 'FULL' | 'SINGLE';

export interface StepView {
  id: number;
  type: StepType;
  round: number;
  trigger: 'NONE' | 'REVIEW' | 'PLAYTEST';
  status: 'RUNNING' | 'DONE' | 'FAILED';
  ok: boolean | null;
}

export interface RunView {
  id: number;
  projectId: string;
  instruction: string;
  status: RunStatus;
  error: string | null;
  baseCommit: string | null;
  resultCommit: string | null;
  createdAt: string;
  startedAt: string | null;
  finishedAt: string | null;
  steps: StepView[];
  /** GENERATE: made by the AI; RESTORE: an earlier version brought back as-is (no steps, no quota). */
  kind: 'GENERATE' | 'RESTORE';
  /** For RESTORE: the id of the run that was brought back. */
  restoredFrom: number | null;
  /** Can be brought back in seconds: succeeded, archived, and not the version being played now. */
  restorable: boolean;
  pipeline: Pipeline;
  /** Continued this failed run with the code it left (no CODE step: starts at the review, unless continueCode); otherwise null. */
  continueOf?: number | null;
  /** With continueOf: that run never finished its code, so this one wrote on from it ("接着写", starts with CODE). */
  continueCode?: boolean;
  /** Areas the player marked on a screenshot for this request (image at /api/runs/{id}/markup.png). */
  markup?: { canvas: { width: number; height: number }; boxes: { x: number; y: number; w: number; h: number }[] } | null;
}

export interface ProjectView {
  id: string;
  title: string;
  prompt: string;
  createdAt: string;
  previewAvailable: boolean;
  /** The first version's pipeline; later versions inherit it. */
  pipeline: Pipeline;
  runs: RunView[];
}

/** POST /api/projects/{id}/publish: the game was written into showcase/site; pushHint is the git command to publish it. */
export interface PublishResult {
  added: boolean;
  slug: string;
  pushHint: string;
  siteUrl: string;
}

export interface Created {
  projectId: string;
  runId: number;
}

/** One entry of a run's event log (backend RunEvent). payload content depends on type. */
export interface RunEvent {
  runId: number;
  seq: number;
  ts: string;
  type: string;
  source: string;
  payload: Record<string, unknown>;
}

/** One environment check from GET /api/setup. fix is a human instruction or command, null when ok. */
export interface SetupCheck {
  id: string;
  label: string;
  ok: boolean;
  detail: string;
  fix: string | null;
}

export interface SetupView {
  ready: boolean;
  checks: SetupCheck[];
}
