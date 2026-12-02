package dev.playforge.orchestration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.playforge.common.CancellationToken;
import dev.playforge.common.CancelledException;
import dev.playforge.config.PlayforgeProperties;
import dev.playforge.engine.AgentEngine;
import dev.playforge.engine.AgentRequest;
import dev.playforge.engine.AgentResult;
import dev.playforge.engine.AgentRole;
import dev.playforge.engine.EngineException;
import dev.playforge.engine.EngineRegistry;
import dev.playforge.engine.SecretRedactor;
import dev.playforge.event.RunEventPublisher;
import dev.playforge.event.RunEventType;
import dev.playforge.orchestration.PlanDecision.Execute;
import dev.playforge.orchestration.PlanDecision.Finish;
import dev.playforge.playtest.AiPlayResult;
import dev.playforge.playtest.FunScore;
import dev.playforge.playtest.FunScoreParser;
import dev.playforge.playtest.PlayScripts;
import dev.playforge.playtest.PlaytestReport;
import dev.playforge.playtest.Playtester;
import dev.playforge.review.ReviewParser;
import dev.playforge.review.ReviewReport;
import dev.playforge.process.ExecResult;
import dev.playforge.run.Markup;
import dev.playforge.run.MarkupImages;
import dev.playforge.run.Pipeline;
import dev.playforge.run.PreviewArchive;
import dev.playforge.run.Run;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import dev.playforge.run.Step;
import dev.playforge.run.StepStatus;
import dev.playforge.run.StepTrigger;
import dev.playforge.run.StepType;
import dev.playforge.sandbox.BlockedRequest;
import dev.playforge.sandbox.Sandbox;
import dev.playforge.sandbox.SandboxLostException;
import dev.playforge.sandbox.SandboxProvider;
import dev.playforge.workspace.GitWorkspace;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Executes a run step by step: asks {@link RunPlanner} for the next step, runs it, records the result,
 * and emits events. Re-entrant: calling execute on a half-finished run resumes it.
 */
@Service
public class RunOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(RunOrchestrator.class);
    /** New sandboxes a run may move to after its container died, before it gives up. */
    static final int MAX_SANDBOX_REPLACEMENTS = 2;
    /**
     * Pauses between attempts to get a replacement sandbox while Docker is unavailable (Docker Desktop's VM
     * restarting takes a minute or two); when they are spent the run gives up.
     */
    @org.springframework.beans.factory.annotation.Value("${playforge.orchestration.docker-wait:5s,10s,20s,30s,30s,30s,30s,30s}")
    List<Duration> dockerWait = List.of();

    /** Append the art direction to coder prompts (off only to measure its effect with the evaluation). */
    @org.springframework.beans.factory.annotation.Value("${playforge.prompt.art-direction:true}")
    boolean artDirection = true;
    private static final String SYSTEM = "system";

    private final RunStore store;
    private final RunEventPublisher events;
    private final EngineRegistry engines;
    private final SandboxProvider sandboxes;
    private final Playtester playtester;
    private final PlayforgeProperties props;
    private final ObjectMapper json;
    private final SecretRedactor redactor;
    private final RunPlanner planner;
    private final MarkupImages markupImages;
    private final PreviewArchive archive;
    /** Runs whose latest preview export failed (in this process); their build must not be archived. */
    private final java.util.Set<Long> exportFailed = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final ExecutorService watchdog = Executors.newVirtualThreadPerTaskExecutor();

    /** Outside /workspace so syncIn/syncOut (which mirror the project) never touch it. */
    static final String MARKED_PATH = "/tmp/playforge/marked.png";
    static final List<String> WRITE_MARKED = List.of("sh", "-c", "mkdir -p /tmp/playforge && base64 -d > " + MARKED_PATH);

    public RunOrchestrator(RunStore store, RunEventPublisher events, EngineRegistry engines, SandboxProvider sandboxes,
                           Playtester playtester, PlayforgeProperties props, ObjectMapper json,
                           SecretRedactor redactor, MarkupImages markupImages, PreviewArchive archive) {
        this.markupImages = markupImages;
        this.archive = archive;
        this.store = store;
        this.events = events;
        this.engines = engines;
        this.sandboxes = sandboxes;
        this.playtester = playtester;
        this.props = props;
        this.json = json;
        this.redactor = redactor;
        PlayforgeProperties.Orchestration o = props.orchestration();
        this.planner = new RunPlanner(o.maxReviewRounds(), o.maxPlaytestFixes());
    }

    /**
     * Context of one execution; lives for the duration of {@link #execute}. {@code execStart} is when this
     * execution began: the run timeout budget is per execution, so downtime before a resume doesn't count.
     */
    private record Ctx(Run run, String baseCommit, Path hostDir, GitWorkspace git, Sandbox sandbox,
                       CancellationToken cancel, Instant execStart) {}

    public void execute(long runId, CancellationToken cancel) {
        Run run = store.getRun(runId);
        if (run.getStatus() != RunStatus.QUEUED && run.getStatus() != RunStatus.RUNNING) return;
        Path hostDir = props.workspaceDir().resolve(run.getProjectId());
        try (GitWorkspace git = GitWorkspace.openOrInit(hostDir)) {
            boolean resumed = run.getStartedAt() != null;
            boolean continued = run.getContinueOf() != null;
            // Drop leftovers of an earlier failed/cancelled run, unless this run is meant to continue from them.
            if (!resumed && !continued) git.discardUncommittedChanges();
            String base = resumed ? run.getBaseCommit() : git.head().orElse(null);
            if (!resumed) store.markRunStarted(runId, base);
            events.publish(runId, RunEventType.RUN_STARTED, SYSTEM, mapOf("resumed", resumed, "baseCommit", base, "continueOf", run.getContinueOf(),
                    "continueCode", run.continuesCode()));

            Instant execStart = Instant.now();
            for (int replacements = 0; ; replacements++) {
                Sandbox acquired;
                if (replacements == 0) {
                    acquired = sandboxes.acquire(run.getProjectId());
                } else {
                    try {
                        acquired = acquireAfterLoss(runId, run.getProjectId(), cancel);
                    } catch (DockerGoneException e) {
                        String reason = "sandbox lost and Docker did not come back: " + e.getMessage();
                        failOpenStep(runId, reason);
                        finish(runId, RunStatus.FAILED, reason, null);
                        return;
                    }
                }
                try (Sandbox sandbox = acquired) {
                    try {
                        sandbox.syncIn(hostDir);
                    } catch (RuntimeException e) {
                        if (!sandbox.alive()) throw new SandboxLostException("died before the run could start", e);
                        throw e;
                    }
                    loop(new Ctx(run, base, hostDir, git, sandbox, cancel, execStart));
                    break;
                } catch (SandboxLostException e) {
                    // The container died under us (e.g. Docker Desktop restarted). Steps are on record, so a new
                    // sandbox picks up at the interrupted step: the planner resumes the step that is still RUNNING.
                    // A shutdown kills the containers too: then the run must stay RUNNING for RunRecovery.
                    cancel.throwIfCancelled();
                    if (replacements >= MAX_SANDBOX_REPLACEMENTS) {
                        String reason = "sandbox lost " + (replacements + 1) + " times: " + e.getMessage();
                        failOpenStep(runId, reason);
                        finish(runId, RunStatus.FAILED, reason, null);
                        return;
                    }
                    log.warn("run {}: sandbox lost ({}); continuing in a new one", runId, e.getMessage());
                    events.publish(runId, RunEventType.LOG, SYSTEM, mapOf("message",
                            "沙箱容器意外退出，换一个新容器从当前步骤继续（第 " + (replacements + 1) + " 次）"));
                }
            }
        } catch (CancelledException e) {
            if (cancel.isShutdown()) {
                // Leave the run and its interrupted step RUNNING so RunRecovery resumes them on next start.
                log.info("run {} interrupted by shutdown; will resume on restart", runId);
            } else {
                failOpenStep(runId, "cancelled"); // cancelled between steps, e.g. while its sandbox was replaced
                finish(runId, RunStatus.CANCELLED, "cancelled", null);
            }
        } catch (RuntimeException e) {
            log.error("run {} crashed", runId, e);
            finish(runId, RunStatus.FAILED, "internal error: " + e.getMessage(), null);
        }
    }

    /** Docker stayed unavailable for the whole {@link #dockerWait} after a sandbox was lost. */
    private static final class DockerGoneException extends RuntimeException {
        DockerGoneException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Gets the replacement for a lost sandbox. The loss usually means Docker itself went away (Docker Desktop's
     * VM restarting), so acquire failures are part of the same outage: retry on {@link #dockerWait} until it is
     * back. Cancellation (user or shutdown) ends the wait with {@link CancelledException}.
     */
    private Sandbox acquireAfterLoss(long runId, String projectId, CancellationToken cancel) {
        for (int attempt = 0; ; attempt++) {
            cancel.throwIfCancelled();
            RuntimeException failure;
            try {
                return sandboxes.acquire(projectId);
            } catch (CancelledException e) {
                throw e;
            } catch (RuntimeException e) {
                failure = e;
            }
            if (attempt >= dockerWait.size()) {
                Duration waited = dockerWait.stream().reduce(Duration.ZERO, Duration::plus);
                throw new DockerGoneException("waited " + waited.toSeconds() + "s, last error: " + failure.getMessage(), failure);
            }
            Duration pause = dockerWait.get(attempt);
            log.warn("run {}: no replacement sandbox ({}); retrying in {}", runId, failure.getMessage(), pause);
            events.publish(runId, RunEventType.LOG, SYSTEM, redactor.redact(mapOf("message",
                    "等待 Docker 恢复…（" + pause.toSeconds() + " 秒后重试）", "error", failure.getMessage())));
            sleep(pause, cancel);
        }
    }

    /** Fails the step a run left RUNNING when the run ends without it (it was interrupted and won't resume). */
    private void failOpenStep(long runId, String reason) {
        for (Step s : store.listSteps(runId)) {
            if (s.getStatus() != StepStatus.RUNNING) continue;
            store.failStep(s.getId(), reason);
            events.publish(runId, RunEventType.STEP_FINISHED, SYSTEM,
                    mapOf("stepId", s.getId(), "status", StepStatus.FAILED, "error", reason));
        }
    }

    private void loop(Ctx ctx) {
        long runId = ctx.run().getId();
        while (true) {
            List<Step> history = store.listSteps(runId);
            PlanDecision decision = planner.next(history, ctx.run().getPipeline(), ctx.run().getContinueOf() != null,
                    ctx.run().continuesCode());
            if (decision instanceof Finish f) {
                String commit = f.status() == RunStatus.SUCCEEDED ? ctx.git().head().orElse(null) : null;
                if (f.status() == RunStatus.SUCCEEDED) archivePreview(ctx);
                finish(runId, f.status(), f.status() == RunStatus.SUCCEEDED ? null : f.reason(), commit);
                return;
            }
            ctx.cancel().throwIfCancelled();
            if (remainingRunBudget(ctx).isNegative() || remainingRunBudget(ctx).isZero()) {
                finish(runId, RunStatus.FAILED, "run timeout", null);
                return;
            }

            Execute ex = (Execute) decision;
            Step step = ex.resume() ? history.getLast() : store.startStep(runId, ex.type(), ex.round(), ex.trigger());
            events.publish(runId, RunEventType.STEP_STARTED, SYSTEM, mapOf("stepId", step.getId(), "type", ex.type(),
                    "round", ex.round(), "trigger", ex.trigger(), "resume", ex.resume()));
            Instant stepStarted = Instant.now();
            try {
                try {
                    runStep(ctx, step, history);
                } finally {
                    reportBlocked(ctx, stepStarted);
                }
                events.publish(runId, RunEventType.STEP_FINISHED, SYSTEM, mapOf("stepId", step.getId(), "status", StepStatus.DONE));
            } catch (CancelledException e) {
                if (!ctx.cancel().isShutdown()) {
                    store.failStep(step.getId(), "cancelled");
                    events.publish(runId, RunEventType.STEP_FINISHED, SYSTEM,
                            mapOf("stepId", step.getId(), "status", StepStatus.FAILED, "error", "cancelled"));
                }
                throw e;
            } catch (SandboxLostException e) {
                throw e;
            } catch (EngineException | RuntimeException e) {
                // A failure in a dead sandbox says nothing about the step: leave it RUNNING and move to a new sandbox.
                if (!ctx.sandbox().alive()) throw new SandboxLostException(step.getType() + " step lost its sandbox", e);
                keepPartialCode(ctx, step);
                store.failStep(step.getId(), e.getMessage());
                events.publish(runId, RunEventType.STEP_FINISHED, SYSTEM,
                        mapOf("stepId", step.getId(), "status", StepStatus.FAILED, "error", e.getMessage()));
            }
            ctx.cancel().throwIfCancelled();
        }
    }

    /**
     * A CODE or FIX step that failed (engine error, timeout) may have written most of the game already: copy the
     * sandbox's files to the workspace, uncommitted, so "接着写/接着修" can pick them up instead of starting over.
     * The next run that is not a continuation discards them. Best effort: a failed copy is only logged, the step
     * keeps its own failure.
     */
    private void keepPartialCode(Ctx ctx, Step step) {
        if (step.getType() != StepType.CODE && step.getType() != StepType.FIX) return;
        try {
            ctx.sandbox().syncOut(ctx.hostDir());
            protectGameNotes(ctx);
        } catch (RuntimeException e) {
            log.warn("run {}: could not keep the code of the failed {} step: {}", ctx.run().getId(), step.getType(), e.getMessage());
        }
    }

    /**
     * GAME.md is the platform's record, not the agents': an edit the coder made in the sandbox is put back to the
     * committed version (and the sandbox resynced), so a requirement can't be dropped by deleting its line.
     */
    private void protectGameNotes(Ctx ctx) {
        if (!ctx.git().revertPath(GameNotes.FILE)) return;
        log.info("run {}: the coder changed {}; reverted", ctx.run().getId(), GameNotes.FILE);
        events.publish(ctx.run().getId(), RunEventType.LOG, SYSTEM,
                mapOf("message", "写代码时改动了平台维护的 " + GameNotes.FILE + "，已还原"));
        ctx.sandbox().syncIn(ctx.hostDir());
    }

    /**
     * Rewrites GAME.md from the database just before the commit, so the version's commit carries the record with
     * this version in it. Best effort: without it the commit still goes ahead.
     */
    private void writeGameNotes(Ctx ctx) {
        try {
            String notes = GameNotes.build(store.listRuns(ctx.run().getProjectId()), ctx.run(), store::listSteps, json);
            java.nio.file.Files.writeString(ctx.hostDir().resolve(GameNotes.FILE), notes);
        } catch (java.io.IOException | RuntimeException e) {
            log.warn("run {}: could not write {}: {}", ctx.run().getId(), GameNotes.FILE, e.getMessage());
        }
    }

    /** Publishes what the sandbox network refused during the step; never fails the step. */
    private void reportBlocked(Ctx ctx, Instant since) {
        if (ctx.cancel().isShutdown()) return;
        List<BlockedRequest> blocked;
        try {
            blocked = ctx.sandbox().blockedSince(since);
        } catch (RuntimeException e) {
            log.warn("could not read refused requests of run {}: {}", ctx.run().getId(), e.getMessage());
            return;
        }
        if (blocked.isEmpty()) return;
        List<Map<String, Object>> requests = blocked.stream()
                .map(b -> mapOf("host", b.host(), "port", b.port(), "count", b.count())).toList();
        // Host names come from untrusted code: already reduced to plain domains, and redacted like all sandbox output.
        events.publish(ctx.run().getId(), RunEventType.NETWORK_BLOCKED, SYSTEM, redactor.redact(mapOf("requests", requests)));
    }

    private void runStep(Ctx ctx, Step step, List<Step> history) throws EngineException {
        String instruction = ctx.run().getInstruction();
        switch (step.getType()) {
            case CODE -> {
                // "接着写": the source run's half-written code is in the workspace (and so in the sandbox): write on from it.
                String prompt = ctx.run().continuesCode()
                        ? PromptTemplates.continueCode(instruction, store.getRun(ctx.run().getContinueOf()).getError(), artDirection)
                        : PromptTemplates.code(instruction, artDirection);
                AgentResult r = callEngine(ctx, engines.coder(), AgentRole.CODER, withMarkup(ctx, prompt));
                ctx.sandbox().syncOut(ctx.hostDir());
                protectGameNotes(ctx);
                store.completeStep(step.getId(), null, write(Map.of("finalText", r.finalText())));
            }
            case FIX -> {
                String prompt;
                if (step.getTrigger() == StepTrigger.PLAYTEST) {
                    PlaytestReport report = read(lastDone(history, StepType.PLAYTEST), PlaytestReport.class);
                    // The AI playthrough's script and log, so the fixer sees what was tested instead of guessing.
                    Map<?, ?> aiPlay = report.details() != null && report.details().get("aiPlay") instanceof Map<?, ?> m ? m : Map.of();
                    String script = aiPlay.get("script") instanceof String s ? s : null;
                    List<String> log = aiPlay.get("log") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of();
                    prompt = PromptTemplates.fixFromPlaytest(instruction, report.failures(), script, log);
                } else {
                    prompt = PromptTemplates.fixFromReview(instruction, read(lastDone(history, StepType.REVIEW), ReviewReport.class).blockers());
                }
                AgentResult r = callEngine(ctx, engines.coder(), AgentRole.CODER, withMarkup(ctx, prompt));
                ctx.sandbox().syncOut(ctx.hostDir());
                protectGameNotes(ctx);
                store.completeStep(step.getId(), null, write(Map.of("finalText", r.finalText())));
            }
            case REVIEW -> {
                String diff = ctx.git().diffWorkingTree(ctx.baseCommit());
                // After a fix (FULL), the next review checks the previous blockers and regressions instead of starting
                // over: full re-reviews of big games kept finding new details (7 → 3 → 4) and never converged.
                ReviewReport previous = step.getRound() > 0 && ctx.run().getPipeline() != Pipeline.SINGLE ? previousReview(history) : null;
                String reviewPrompt = previous == null ? PromptTemplates.review(instruction, diff)
                        : PromptTemplates.reReview(instruction, diff, previous.blockers());
                AgentResult r = callEngine(ctx, engines.reviewer(), AgentRole.REVIEWER, reviewPrompt);
                // The reviewer CLI can't be made read-only inside a container: discard anything it changed.
                ctx.sandbox().syncIn(ctx.hostDir());
                ReviewReport report = ReviewParser.parse(r.finalText());
                long runId = ctx.run().getId();
                if (!report.parsed()) {
                    events.publish(runId, RunEventType.REVIEW_UNPARSEABLE, SYSTEM, mapOf("raw", truncate(r.finalText(), 4000)));
                }
                Map<String, Object> result = mapOf("parsed", report.parsed(), "blockers", report.blockers().size(), "issues", report.issues());
                // SINGLE: the same review as FULL's first one, as an audit: recorded, never fixed (the planner commits next).
                if (ctx.run().getPipeline() == Pipeline.SINGLE) result.put("audit", true);
                events.publish(runId, RunEventType.REVIEW_RESULT, SYSTEM, result);
                store.completeStep(step.getId(), !report.hasBlockers(), write(report));
            }
            case PLAYTEST -> playtest(ctx, step, history);
            case COMMIT -> {
                writeGameNotes(ctx);
                String hash = ctx.git().commitAll("run " + ctx.run().getId() + ": " + firstLine(instruction, 72));
                store.completeStep(step.getId(), null, write(Map.of("commit", hash)));
            }
        }
    }

    /**
     * For a request with marked areas: copies the marked screenshot into the sandbox (again before every
     * coder step: a resumed run has a fresh sandbox) and appends the boxes in game-canvas pixels. When the
     * image can't be written the coordinates still go.
     */
    private String withMarkup(Ctx ctx, String prompt) {
        Markup markup = Markup.fromJson(ctx.run().getMarkup());
        if (markup == null) return prompt;
        return prompt + PromptTemplates.markup(markup, writeMarkedImage(ctx) ? MARKED_PATH : null);
    }

    private boolean writeMarkedImage(Ctx ctx) {
        Optional<byte[]> png = markupImages.load(ctx.run().getId());
        if (png.isEmpty()) return false;
        try {
            ExecResult r = ctx.sandbox().exec(WRITE_MARKED, Base64.getEncoder().encodeToString(png.get()),
                    Duration.ofSeconds(30), ctx.cancel(), line -> { });
            if (r.exitCode() == 0) return true;
            log.warn("run {}: could not write the marked screenshot: {}", ctx.run().getId(), r.stderrTail().strip());
        } catch (CancelledException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("run {}: could not write the marked screenshot", ctx.run().getId(), e);
        }
        return false;
    }

    /**
     * Hard checks, then (when they pass) an AI playthrough, then (when the game passes) the fun judge.
     * Gate: hard checks AND AI-play assertions; an inconclusive playthrough never fails a game, and once the
     * playtest fix budget is spent the objective hard checks arbitrate alone. The fun score is report only.
     * In a SINGLE run the whole step is report only: the same checks run and the step records the real verdict,
     * but the planner ignores it, and the build is exported (and judged) whatever it is.
     */
    private void playtest(Ctx ctx, Step step, List<Step> history) throws EngineException {
        long runId = ctx.run().getId();
        boolean reportOnly = ctx.run().getPipeline() == Pipeline.SINGLE;
        boolean ai = props.aiPlayEnabled() && playtester.supportsAiPlay();
        Map<String, Object> aiPlay = new LinkedHashMap<>();
        String script = null;
        if (ai) {
            // Before the build: the player may poke at files, and syncIn + the fresh build below undo that.
            script = cachedPlayScript(history);
            if (script == null) script = writePlayScript(ctx, aiPlay);
            if (script != null) aiPlay.put("script", script);
        }

        PlaytestReport hard = guarded(ctx, "playtest", t -> playtester.run(ctx.sandbox(), t));
        AiPlayResult played = null;
        boolean waived = false;
        if (ai && script != null && hard.passed()) {
            String s = script;
            try {
                played = guarded(ctx, "ai-play", t -> playtester.play(ctx.sandbox(), s, t));
            } catch (CancelledException e) {
                throw e;
            } catch (EngineException | RuntimeException e) {
                // Whatever broke around the playthrough (docker, a timeout), it says nothing about the game.
                played = new AiPlayResult(false, e.getMessage(), List.of(), List.of(), List.of(), 0);
            }
            int fixes = (int) history.stream().filter(h -> h.getType() == StepType.FIX && h.getTrigger() == StepTrigger.PLAYTEST).count();
            // Waiving is the gate giving up after its fixes; a report-only playtest has no gate, so nothing is waived.
            waived = !reportOnly && !played.inconclusive() && !played.allPassed() && fixes >= props.orchestration().maxPlaytestFixes();
            aiPlay.putAll(describe(played, waived));
        } else if (ai && script != null) {
            aiPlay.put("skipped", "hard checks failed");
        }

        List<String> failures = new ArrayList<>(hard.failures());
        if (played != null && !waived) failures.addAll(played.failures());
        boolean passed = hard.passed() && failures.isEmpty();

        Map<String, Object> details = new LinkedHashMap<>(hard.details());
        if (ai) details.put("aiPlay", aiPlay);
        Map<String, Object> payload = mapOf("passed", passed, "failures", failures, "checks", hard.details().getOrDefault("checks", List.of()));
        if (ai) payload.put("aiPlay", withoutLongScript(aiPlay));
        if (reportOnly) payload.put("reportOnly", true);
        events.publish(runId, RunEventType.PLAYTEST_RESULT, SYSTEM, redactor.redact(payload)); // carries AI-written text

        // Report only: the build is delivered whatever the checks found, so it is published and judged like one that passed.
        if (passed || reportOnly) {
            exportPreview(ctx); // before the judge: what gets published is exactly the build that passed
            if (played != null && !played.shots().isEmpty() && props.judgeEnabled()) {
                FunScore fun = judge(ctx, played);
                if (fun != null) details.put("funScore", fun);
            }
        }
        store.completeStep(step.getId(), passed, write(new PlaytestReport(passed, failures, details)));
    }

    /** The playthrough written in an earlier PLAYTEST step of this run: written once, reused after every fix. */
    private String cachedPlayScript(List<Step> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            Step s = history.get(i);
            if (s.getType() != StepType.PLAYTEST || s.getOutputJson() == null) continue;
            try {
                JsonNode script = json.readTree(s.getOutputJson()).path("details").path("aiPlay").path("script");
                if (script.isTextual() && !script.asText().isBlank()) return script.asText();
            } catch (JsonProcessingException e) {
                // ignore: an unreadable old output just means writing a new script
            }
        }
        return null;
    }

    /** Asks the player engine for a playthrough. Any problem skips AI play (recorded), never the step. */
    private String writePlayScript(Ctx ctx, Map<String, Object> aiPlay) {
        try {
            AgentResult r = callEngine(ctx, engines.player(), AgentRole.PLAYER, PromptTemplates.player(ctx.run().getInstruction()));
            Optional<String> script = PlayScripts.extract(r.finalText());
            if (script.isEmpty()) aiPlay.put("skipped", "the player replied with no playable script");
            return script.orElse(null);
        } catch (CancelledException e) {
            throw e;
        } catch (EngineException | RuntimeException e) {
            aiPlay.put("skipped", "player failed: " + e.getMessage());
            return null;
        } finally {
            ctx.sandbox().syncIn(ctx.hostDir()); // the player must not change the game
        }
    }

    /** Scores the playthrough's screenshots. Report only: failures are logged, never fail the step. */
    private FunScore judge(Ctx ctx, AiPlayResult played) {
        long runId = ctx.run().getId();
        try {
            AgentResult r = callEngine(ctx, engines.judge(), AgentRole.JUDGE,
                    PromptTemplates.judge(ctx.run().getInstruction(), played.shots(), played.assertions(), played.log()));
            FunScore fun = FunScoreParser.parse(r.finalText());
            if (!fun.parsed()) {
                events.publish(runId, RunEventType.LOG, SYSTEM, mapOf("message", "fun score unreadable: " + truncate(r.finalText(), 500)));
                return null;
            }
            List<Map<String, Object>> shots = played.shots().stream()
                    .map(s -> Map.<String, Object>of("file", s.file(), "label", s.label())).toList();
            events.publish(runId, RunEventType.FUN_SCORE, SYSTEM, redactor.redact(mapOf("scores", fun.scores(), "summary", fun.summary(),
                    "suggestions", fun.suggestions(), "shots", shots)));
            return fun;
        } catch (CancelledException e) {
            throw e;
        } catch (EngineException | RuntimeException e) {
            events.publish(runId, RunEventType.LOG, SYSTEM, mapOf("message", "fun judge failed: " + e.getMessage()));
            return null;
        } finally {
            ctx.sandbox().syncIn(ctx.hostDir()); // the judge must not change the game (dist is kept)
        }
    }

    private static Map<String, Object> describe(AiPlayResult r, boolean waived) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ran", r.ran());
        m.put("inconclusive", r.inconclusive());
        m.put("error", r.error());
        m.put("assertions", r.assertions().stream().map(a -> Map.<String, Object>of("message", a.message(), "passed", a.passed())).toList());
        m.put("shots", r.shots().stream().map(s -> Map.<String, Object>of("file", s.file(), "label", s.label())).toList());
        m.put("log", r.log());
        m.put("waived", waived);
        m.put("durationMs", r.durationMs());
        return m;
    }

    /** Events carry the script for the replay, capped so one event stays small. */
    private static Map<String, Object> withoutLongScript(Map<String, Object> aiPlay) {
        Map<String, Object> m = new LinkedHashMap<>(aiPlay);
        if (m.get("script") instanceof String s && s.length() > 6000) m.put("script", s.substring(0, 6000) + "\n// …");
        return m;
    }

    /** Publishes the build for /preview. Best effort: a failed export is logged, never fails the run. */
    private void exportPreview(Ctx ctx) {
        Path target = props.previewDir().resolve(ctx.run().getProjectId());
        try {
            ctx.sandbox().exportDir("dist", target);
            exportFailed.remove(ctx.run().getId());
        } catch (RuntimeException e) {
            exportFailed.add(ctx.run().getId());
            log.warn("run {}: preview export failed: {}", ctx.run().getId(), e.getMessage());
            events.publish(ctx.run().getId(), RunEventType.LOG, SYSTEM,
                    mapOf("message", "preview export failed: " + e.getMessage()));
        }
    }

    /**
     * Keeps a copy of this version's build so it can be restored later. Best effort: failures are only logged.
     * Skipped when this run's export failed: the live build is then an older version's.
     */
    private void archivePreview(Ctx ctx) {
        Run run = ctx.run();
        if (exportFailed.remove(run.getId())) {
            log.warn("run {}: preview export failed, so there is no build to archive", run.getId());
            return;
        }
        try {
            if (!archive.archiveLive(run.getProjectId(), run.getId())) {
                log.warn("run {}: no preview build to archive", run.getId());
            }
        } catch (RuntimeException e) {
            log.warn("run {}: preview archive failed: {}", run.getId(), e.getMessage());
        }
    }

    /** Calls an engine, retrying retryable failures with exponential backoff. */
    private AgentResult callEngine(Ctx ctx, AgentEngine engine, AgentRole role, String prompt) throws EngineException {
        PlayforgeProperties.Orchestration o = props.orchestration();
        long runId = ctx.run().getId();
        AgentRequest req = new AgentRequest(role, prompt, o.stepTimeout());
        for (int attempt = 1; ; attempt++) {
            ctx.cancel().throwIfCancelled();
            try {
                return guarded(ctx, engine.name(),
                        t -> engine.run(req, ctx.sandbox(), (type, payload) -> events.publish(runId, type, engine.name(), redactor.redact(payload)), t));
            } catch (EngineException e) {
                // Retrying in a dead container only burns the backoff: let the run move to a new sandbox now.
                if (!ctx.sandbox().alive()) throw new SandboxLostException(engine.name() + " call lost its sandbox", e);
                if (!e.retryable() || attempt > o.maxEngineRetries()) throw e;
                Duration delay = e.retryAfter().orElse(o.retryBaseDelay().multipliedBy(1L << (attempt - 1)));
                events.publish(runId, RunEventType.RETRY_SCHEDULED, engine.name(),
                        mapOf("attempt", attempt, "delayMs", delay.toMillis(), "error", e.getMessage()));
                sleep(delay, ctx.cancel());
            }
        }
    }

    @FunctionalInterface
    private interface GuardedCall<T> {
        T call(CancellationToken stepToken) throws EngineException;
    }

    /**
     * Runs an engine/playtester call on its own virtual thread with a hard deadline of
     * min(stepTimeout, remaining run budget). The call gets a step-scoped token that is cancelled on
     * timeout or when the run is cancelled/shut down; if the call ignores it, we stop waiting anyway.
     * A timeout is a non-retryable failure, not a cancellation.
     */
    private <T> T guarded(Ctx ctx, String what, GuardedCall<T> call) throws EngineException {
        Duration stepTimeout = props.orchestration().stepTimeout();
        Duration remaining = remainingRunBudget(ctx);
        Duration budget = remaining.compareTo(stepTimeout) < 0 ? remaining : stepTimeout;
        if (budget.isNegative() || budget.isZero()) budget = Duration.ofMillis(1);

        CancellationToken stepToken = new CancellationToken();
        Future<T> future = watchdog.submit(() -> call.call(stepToken));
        ctx.cancel().onCancel(() -> {
            if (ctx.cancel().isShutdown()) stepToken.shutdown();
            else stepToken.cancel();
            future.cancel(true);
        });
        try {
            return future.get(budget.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            stepToken.cancel();
            future.cancel(true);
            if (ctx.cancel().isCancelled()) throw new CancelledException();
            throw new EngineException(what + " timed out after " + budget.toMillis() + " ms", false, null);
        } catch (CancellationException e) {
            throw new CancelledException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancelledException();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof EngineException ee) throw ee;
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw new IllegalStateException(what + " failed", cause);
        }
    }

    private Duration remainingRunBudget(Ctx ctx) {
        return props.orchestration().runTimeout().minus(Duration.between(ctx.execStart(), Instant.now()));
    }

    @PreDestroy
    void closeWatchdog() {
        watchdog.shutdownNow();
    }

    private static void sleep(Duration d, CancellationToken cancel) {
        long until = System.nanoTime() + d.toNanos();
        while (System.nanoTime() < until) {
            cancel.throwIfCancelled();
            try {
                Thread.sleep(Math.min(50, Math.max(1, (until - System.nanoTime()) / 1_000_000)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancelledException();
            }
        }
    }

    private void finish(long runId, RunStatus status, String reason, String commit) {
        exportFailed.remove(runId);
        store.finishRun(runId, status, reason, commit);
        events.publish(runId, RunEventType.RUN_FINISHED, SYSTEM, mapOf("status", status, "reason", reason, "commit", commit));
    }

    /** The latest completed review of this run, or null when there is none (then the review starts afresh). */
    private ReviewReport previousReview(List<Step> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            Step s = history.get(i);
            if (s.getType() == StepType.REVIEW && s.getStatus() == StepStatus.DONE) return read(s, ReviewReport.class);
        }
        return null;
    }

    private static Step lastDone(List<Step> history, StepType type) {
        for (int i = history.size() - 1; i >= 0; i--) {
            Step s = history.get(i);
            if (s.getType() == type && s.getStatus() == StepStatus.DONE) return s;
        }
        throw new IllegalStateException("no completed " + type + " step to fix from");
    }

    private <T> T read(Step step, Class<T> type) {
        try {
            return json.readValue(step.getOutputJson(), type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("corrupt output of step " + step.getId(), e);
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String firstLine(String s, int max) {
        String line = s.lines().findFirst().orElse("");
        return line.length() <= max ? line : line.substring(0, max);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** Map.of that tolerates null values (event payloads often carry optional fields). */
    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
