-- P12: a continued run whose source run never finished writing code ("接着写"): it starts with CODE again,
-- on top of the half-written code, instead of at the review.
ALTER TABLE runs ADD COLUMN continue_code BOOLEAN NOT NULL DEFAULT FALSE;
