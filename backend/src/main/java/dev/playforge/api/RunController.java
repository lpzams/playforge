package dev.playforge.api;

import dev.playforge.api.dto.RunView;
import dev.playforge.orchestration.AuditRefusedException;
import dev.playforge.orchestration.RunAuditor;
import dev.playforge.orchestration.RunExecutor;
import dev.playforge.orchestration.RunRestorer;
import dev.playforge.run.Run;
import dev.playforge.run.MarkupImages;
import dev.playforge.run.RunStore;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/api/runs")
public class RunController {

    static final String ALREADY_FINISHED = "这一版已经结束，不能取消";

    private final RunStore store;
    private final RunExecutor executor;
    private final MarkupImages images;
    private final RunRestorer restorer;
    private final RunAuditor auditor;

    public RunController(RunStore store, RunExecutor executor, MarkupImages images, RunRestorer restorer,
                         RunAuditor auditor) {
        this.auditor = auditor;
        this.restorer = restorer;
        this.store = store;
        this.executor = executor;
        this.images = images;
    }

    @GetMapping("/{runId}")
    public RunView get(@PathVariable long runId) {
        Run run = store.getRun(runId);
        boolean restorable = restorer.restorable(run, RunRestorer.liveRunId(store.listRuns(run.getProjectId())));
        return RunView.of(run, store.listSteps(runId), restorable);
    }

    /** The marked screenshot of a follow-up run (immutable once stored). */
    @GetMapping("/{runId}/markup.png")
    public ResponseEntity<byte[]> markup(@PathVariable long runId) {
        store.getRun(runId); // 404 if unknown
        byte[] png = images.load(runId).orElseThrow(() -> new NoSuchElementException("run " + runId + " has no marked screenshot"));
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG)
                .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePrivate())
                .header("X-Content-Type-Options", "nosniff")
                .body(png);
    }

    @PostMapping("/{runId}/cancel")
    public ResponseEntity<Void> cancel(@PathVariable long runId) {
        store.getRun(runId); // 404 if unknown
        if (!executor.cancel(runId)) throw new ConflictException(ALREADY_FINISHED);
        return ResponseEntity.accepted().build();
    }

    /**
     * Audits a finished single-agent run after the fact: the same Codex review the full pipeline's first round
     * gets, report only. Runs in the background; the result is appended to the run's events (REVIEW_RESULT with
     * audit:true, then a LOG).
     */
    @PostMapping("/{runId}/audit")
    public ResponseEntity<Void> audit(@PathVariable long runId) {
        try {
            auditor.start(runId);
        } catch (AuditRefusedException e) {
            throw new ConflictException(e.getMessage());
        }
        return ResponseEntity.accepted().build();
    }
}
