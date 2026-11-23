-- P10: SINGLE runs are the single-agent control group (no review, no fix; the playtest only records).
ALTER TABLE runs ADD COLUMN pipeline VARCHAR(16) NOT NULL DEFAULT 'FULL';
