-- P8-3: going back to an earlier version is a run of its own (no steps, no model calls).
ALTER TABLE runs ADD COLUMN kind VARCHAR(16) NOT NULL DEFAULT 'GENERATE';
ALTER TABLE runs ADD COLUMN restored_from BIGINT;
