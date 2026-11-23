package dev.playforge.orchestration;

import dev.playforge.common.CancellationToken;
import dev.playforge.common.CancelledException;
import dev.playforge.config.PlayforgeProperties;
import dev.playforge.engine.AgentEngine;
import dev.playforge.engine.AgentRequest;
import dev.playforge.engine.AgentResult;
import dev.playforge.engine.AgentRole;
import dev.playforge.engine.EngineException;
import dev.playforge.engine.EngineRegistry;
import dev.playforge.event.RunEventPublisher;
import dev.playforge.event.RunEventType;
import dev.playforge.review.ReviewParser;
import dev.playforge.review.ReviewReport;
import dev.playforge.run.Pipeline;
import dev.playforge.run.ProjectLocks;
import dev.playforge.run.Run;
import dev.playforge.run.RunKind;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import dev.playforge.sandbox.Sandbox;
import dev.playforge.sandbox.SandboxProvider;
import dev.playforge.workspace.GitWorkspace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Audits a finished SINGLE (control group) run after the fact: the same Codex review FULL's first round gets
 * (same reviewer, {@link PromptTemplates#review} over the diff from the run's base to its commit), report only.
 * The result is appended to that run's event log as step-less REVIEW_RESULT {audit:true} and LOG events. The
 * workspace is never written and nothing is committed: the diff and the files come from git history, and the
 * reviewer works on a copy of the run's commit in a sandbox that is thrown away.
 */
@Service
public class RunAuditor {

    private static final Logger log = LoggerFactory.getLogger(RunAuditor.class);
    private static final String SYSTEM = "system";

    static final String NOT_SINGLE = "只有单 Agent 对照组的版本需要审计";
    static final String NOT_SUCCEEDED = "这一版没有生成成功，不能审计";
    static final String ALREADY_AUDITED = "这一版已经审计过了";
    static final String IN_PROGRESS = "这一版正在审计";
    static final String BUSY = "正在生成新版本，完成后再审计";

    private final RunStore store;
    private final RunEventPublisher events;
    private final EngineRegistry engines;
    private final SandboxProvider sandboxes;
    private final PlayforgeProperties props;
    private final ProjectLocks locks;
    private final RunExecutor executor;
    /** Runs whose audit is under way (in this process). */
    private final Set<Long> auditing = ConcurrentHashMap.newKeySet();

    public RunAuditor(RunStore store, RunEventPublisher events, EngineRegistry engines, SandboxProvider sandboxes,
                      PlayforgeProperties props, ProjectLocks locks, RunExecutor executor) {
        this.store = store;
        this.events = events;
        this.engines = engines;
        this.sandboxes = sandboxes;
        this.props = props;
        this.locks = locks;
        this.executor = executor;
    }

    /**
     * Checks the run can be audited and starts the audit in the background.
     * @throws NoSuchElementException  unknown run
     * @throws AuditRefusedException   not a SUCCEEDED SINGLE run with a commit, already audited or being audited,
     *                                 or its project has an active run
     */
    public void start(long runId) {
        Run run = store.getRun(runId);
        locks.withLock(run.getProjectId(), () -> {
            if (Pipeline.orDefault(run.getPipeline()) != Pipeline.SINGLE || run.getKind() == RunKind.RESTORE) {
                throw new AuditRefusedException(NOT_SINGLE);
            }
            if (run.getStatus() != RunStatus.SUCCEEDED || run.getResultCommit() == null) {
                throw new AuditRefusedException(NOT_SUCCEEDED);
            }
            if (audited(runId)) throw new AuditRefusedException(ALREADY_AUDITED);
            boolean busy = store.listRuns(run.getProjectId()).stream()
                    .anyMatch(r -> r.getStatus() == RunStatus.QUEUED || r.getStatus() == RunStatus.RUNNING);
            if (busy) throw new AuditRefusedException(BUSY);
            if (!auditing.add(runId)) throw new AuditRefusedException(IN_PROGRESS);
            return null;
        });
        try {
            executor.submitTask("audit of run " + runId, token -> {
                try {
                    audit(run, token);
                } finally {
                    auditing.remove(runId);
                }
            });
        } catch (RuntimeException e) {
            auditing.remove(runId);
            throw e;
        }
    }

    /** Whether the run's log already has an audit result (from its pipeline or an earlier audit). */
    private boolean audited(long runId) {
        return events.history(runId, 0).stream()
                .anyMatch(e -> e.type() == RunEventType.REVIEW_RESULT && Boolean.TRUE.equals(e.payload().get("audit")));
    }

    private void audit(Run run, CancellationToken cancel) {
        long runId = run.getId();
        Path copy = null;
        try {
            copy = Files.createTempDirectory("playforge-audit-");
            String diff;
            try (GitWorkspace git = GitWorkspace.openExisting(props.workspaceDir().resolve(run.getProjectId()))
                    .orElseThrow(() -> new IllegalStateException("the project has no repository"))) {
                if (!git.hasCommit(run.getResultCommit())) {
                    throw new IllegalStateException("commit " + run.getResultCommit() + " is not in the repository");
                }
                // From history, not the working tree: later versions (or a run started meanwhile) don't matter.
                diff = git.diffCommits(run.getBaseCommit(), run.getResultCommit());
                git.checkoutTreeTo(run.getResultCommit(), copy);
            }
            AgentResult r;
            try (Sandbox sandbox = sandboxes.acquire(run.getProjectId())) {
                sandbox.syncIn(copy); // the run's version; whatever the reviewer changes is thrown away with the sandbox
                r = callReviewer(sandbox, PromptTemplates.review(run.getInstruction(), diff), cancel);
            }
            ReviewReport report = ReviewParser.parse(r.finalText());
            if (!report.parsed()) {
                events.publish(runId, RunEventType.REVIEW_UNPARSEABLE, SYSTEM, mapOf("raw", truncate(r.finalText(), 4000)));
            }
            events.publish(runId, RunEventType.REVIEW_RESULT, SYSTEM, mapOf("audit", true, "parsed", report.parsed(),
                    "blockers", report.blockers().size(), "issues", report.issues()));
            events.publish(runId, RunEventType.LOG, SYSTEM, mapOf("message", "审计审查：" + summary(report)));
            log.info("run {}: audited, {} issue(s), {} blocker(s)", runId, report.issues().size(), report.blockers().size());
        } catch (CancelledException e) {
            log.info("run {}: audit interrupted by shutdown", runId);
        } catch (EngineException | IOException | RuntimeException e) {
            log.warn("run {}: audit failed", runId, e);
            events.publish(runId, RunEventType.LOG, SYSTEM, mapOf("message", "审计审查失败：" + e.getMessage()));
        } finally {
            if (copy != null) {
                try {
                    FileSystemUtils.deleteRecursively(copy);
                } catch (IOException e) {
                    log.warn("could not delete {}: {}", copy, e.getMessage());
                }
            }
        }
    }

    static String summary(ReviewReport report) {
        if (!report.parsed()) return "审查结果无法解析（仅记录，不修复）";
        if (report.issues().isEmpty()) return "没有发现问题（仅记录，不修复）";
        return "发现 " + report.blockers().size() + " 个必须修改的问题，共 " + report.issues().size() + " 条意见（仅记录，不修复）";
    }

    /** One reviewer call; retryable failures are retried like a run's, and its stream is not published. */
    private AgentResult callReviewer(Sandbox sandbox, String prompt, CancellationToken cancel) throws EngineException {
        PlayforgeProperties.Orchestration o = props.orchestration();
        AgentEngine engine = engines.reviewer();
        AgentRequest req = new AgentRequest(AgentRole.REVIEWER, prompt, o.stepTimeout());
        for (int attempt = 1; ; attempt++) {
            cancel.throwIfCancelled();
            try {
                return engine.run(req, sandbox, (type, payload) -> { }, cancel);
            } catch (EngineException e) {
                if (!e.retryable() || attempt > o.maxEngineRetries()) throw e;
                sleep(e.retryAfter().orElse(o.retryBaseDelay().multipliedBy(1L << (attempt - 1))), cancel);
            }
        }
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

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
