package dev.playforge.api.dto;

import dev.playforge.run.Markup;
import dev.playforge.run.Pipeline;
import dev.playforge.run.Run;
import dev.playforge.run.RunKind;
import dev.playforge.run.RunStatus;
import dev.playforge.run.Step;
import dev.playforge.run.StepStatus;
import dev.playforge.run.StepTrigger;
import dev.playforge.run.StepType;

import java.time.Instant;
import java.util.List;

/**
 * @param restoredFrom RESTORE: the id of the run whose version was put back; otherwise null
 * @param restorable   this version can be restored instantly (succeeded, build archived, not the live version)
 * @param pipeline     FULL, or SINGLE for a single-agent control-group run
 * @param continueOf   the failed run whose uncommitted code this run kept (it skipped CODE, unless continueCode); otherwise null
 * @param continueCode with continueOf: that run never finished its code, so this run wrote on from it, starting with CODE
 */
public record RunView(long id, String projectId, String instruction, RunStatus status, String error,
                      String baseCommit, String resultCommit, Instant createdAt, Instant startedAt,
                      Instant finishedAt, List<StepView> steps, Markup markup,
                      RunKind kind, Long restoredFrom, boolean restorable, Pipeline pipeline,
                      Long continueOf, boolean continueCode) {

    public record StepView(long id, StepType type, int round, StepTrigger trigger, StepStatus status, Boolean ok) {
        public static StepView of(Step s) {
            return new StepView(s.getId(), s.getType(), s.getRound(), s.getTrigger(), s.getStatus(), s.getOk());
        }
    }

    public static RunView of(Run r, List<Step> steps, boolean restorable) {
        return new RunView(r.getId(), r.getProjectId(), r.getInstruction(), r.getStatus(), r.getError(),
                r.getBaseCommit(), r.getResultCommit(), r.getCreatedAt(), r.getStartedAt(), r.getFinishedAt(),
                steps.stream().map(StepView::of).toList(), Markup.fromJson(r.getMarkup()),
                r.getKind() == null ? RunKind.GENERATE : r.getKind(), r.getRestoredFrom(), restorable,
                Pipeline.orDefault(r.getPipeline()), r.getContinueOf(), r.continuesCode());
    }
}
