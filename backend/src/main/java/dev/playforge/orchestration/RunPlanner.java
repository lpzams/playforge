package dev.playforge.orchestration;

import dev.playforge.orchestration.PlanDecision.Execute;
import dev.playforge.orchestration.PlanDecision.Finish;
import dev.playforge.run.Pipeline;
import dev.playforge.run.RunStatus;
import dev.playforge.run.Step;
import dev.playforge.run.StepStatus;
import dev.playforge.run.StepTrigger;
import dev.playforge.run.StepType;

import java.util.List;

/**
 * Pure state machine: given a run's step history, decides the next step. No I/O, so a restarted
 * process resumes simply by asking again. Rules: design spec section 5.1.
 */
public final class RunPlanner {

    private final int maxReviewRounds;
    private final int maxPlaytestFixes;

    public RunPlanner(int maxReviewRounds, int maxPlaytestFixes) {
        this.maxReviewRounds = maxReviewRounds;
        this.maxPlaytestFixes = maxPlaytestFixes;
    }

    public PlanDecision next(List<Step> history) {
        return next(history, Pipeline.FULL);
    }

    /**
     * @param pipeline SINGLE (control group): CODE, then PLAYTEST, then REVIEW, then COMMIT whatever they found:
     *                 the playtest and the review (an audit with FULL's first-review prompt) only record, nothing
     *                 is fixed, and a failed audit still commits. Null means FULL.
     */
    public PlanDecision next(List<Step> history, Pipeline pipeline) {
        return next(history, pipeline, false);
    }

    /**
     * @param continued the run continues a failed run's uncommitted code: it skips CODE and starts with the
     *                  first check (FULL: REVIEW round 0; SINGLE: PLAYTEST). Budgets count only this run's history.
     */
    public PlanDecision next(List<Step> history, Pipeline pipeline, boolean continued) {
        return next(history, pipeline, continued, false);
    }

    /**
     * @param continueCode with continued: the source run's CODE step never finished, so the run writes on from the
     *                     half-written code: it starts with CODE like a new run (and then goes on like one)
     */
    public PlanDecision next(List<Step> history, Pipeline pipeline, boolean continued, boolean continueCode) {
        if (history.isEmpty()) {
            if (!continued || continueCode) return new Execute(StepType.CODE, 0, StepTrigger.NONE, false);
            return exec(pipeline == Pipeline.SINGLE ? StepType.PLAYTEST : StepType.REVIEW, 0);
        }

        Step last = history.getLast();
        if (last.getStatus() == StepStatus.RUNNING) {
            return new Execute(last.getType(), last.getRound(), last.getTrigger(), true);
        }
        if (last.getStatus() == StepStatus.FAILED && pipeline == Pipeline.SINGLE && last.getType() == StepType.REVIEW) {
            // The audit is report only: an engine failure is on record, and the delivery never depends on it.
            return exec(StepType.COMMIT, last.getRound());
        }
        if (last.getStatus() == StepStatus.FAILED) {
            return new Finish(RunStatus.FAILED, last.getType() + " step failed: " + last.getError());
        }

        int round = last.getRound();
        if (pipeline == Pipeline.SINGLE) {
            return switch (last.getType()) {
                case CODE -> exec(StepType.PLAYTEST, round);
                case PLAYTEST -> exec(StepType.REVIEW, round); // report only: its ok is recorded, never acted on
                case REVIEW -> exec(StepType.COMMIT, round); // the audit: blockers are recorded, never fixed
                case COMMIT -> new Finish(RunStatus.SUCCEEDED, "committed");
                case FIX -> new Finish(RunStatus.FAILED, last.getType() + " step in a SINGLE run");
            };
        }
        return switch (last.getType()) {
            case CODE -> exec(StepType.REVIEW, round);
            case FIX -> last.getTrigger() == StepTrigger.PLAYTEST
                    ? exec(StepType.PLAYTEST, round)
                    : exec(StepType.REVIEW, round);
            case REVIEW -> {
                if (Boolean.TRUE.equals(last.getOk()) || count(history, StepType.REVIEW, null) >= maxReviewRounds) {
                    yield exec(StepType.PLAYTEST, round);
                }
                yield fix(history, StepTrigger.REVIEW);
            }
            case PLAYTEST -> {
                if (Boolean.TRUE.equals(last.getOk())) yield exec(StepType.COMMIT, round);
                int used = count(history, StepType.FIX, StepTrigger.PLAYTEST);
                if (used < maxPlaytestFixes) yield fix(history, StepTrigger.PLAYTEST);
                yield new Finish(RunStatus.FAILED, "playtest still failing after " + used + " fix attempts");
            }
            case COMMIT -> new Finish(RunStatus.SUCCEEDED, "committed");
        };
    }

    private static Execute exec(StepType type, int round) {
        return new Execute(type, round, StepTrigger.NONE, false);
    }

    private static Execute fix(List<Step> history, StepTrigger trigger) {
        return new Execute(StepType.FIX, count(history, StepType.FIX, null) + 1, trigger, false);
    }

    private static int count(List<Step> history, StepType type, StepTrigger trigger) {
        return (int) history.stream()
                .filter(s -> s.getType() == type && (trigger == null || s.getTrigger() == trigger))
                .count();
    }
}
