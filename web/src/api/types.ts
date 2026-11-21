// Mirrors the backend DTOs (backend/src/main/java/dev/playforge/api/dto).

export type RunStatus = 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED';
export type StepType = 'CODE' | 'REVIEW' | 'FIX' | 'PLAYTEST' | 'COMMIT';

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
  /** Areas the player marked on a screenshot for this request (image at /api/runs/{id}/markup.png). */
  markup?: { canvas: { width: number; height: number }; boxes: { x: number; y: number; w: number; h: number }[] } | null;
}

export interface ProjectView {
  id: string;
  title: string;
  prompt: string;
  createdAt: string;
  previewAvailable: boolean;
  runs: RunView[];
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
