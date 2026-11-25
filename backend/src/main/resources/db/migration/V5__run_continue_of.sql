-- P11: a run that keeps a failed run's uncommitted code and starts at the review ("接着修").
ALTER TABLE runs ADD COLUMN continue_of BIGINT;
