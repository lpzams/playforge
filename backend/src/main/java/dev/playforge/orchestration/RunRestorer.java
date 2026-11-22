package dev.playforge.orchestration;

import dev.playforge.config.PlayforgeProperties;
import dev.playforge.event.RunEventPublisher;
import dev.playforge.event.RunEventType;
import dev.playforge.run.PreviewArchive;
import dev.playforge.run.ProjectLocks;
import dev.playforge.run.Run;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import dev.playforge.workspace.GitWorkspace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Going back to an earlier version (P8-3): a new RESTORE run whose commit has the old version's tree and whose
 * build is the old version's archived build. Synchronous, no sandbox, no model calls.
 */
@Service
public class RunRestorer {

    private static final Logger log = LoggerFactory.getLogger(RunRestorer.class);
    private static final String SYSTEM = "system";

    static final String BUSY = "正在生成新版本，完成后再回退";
    static final String NOT_SUCCEEDED = "这一版没有生成成功，不能回退";
    static final String NO_ARCHIVE = "这一版没有留存构建产物，不能一键回到";
    static final String ALREADY_LIVE = "已经是当前版本";

    private final RunStore store;
    private final PreviewArchive archive;
    private final ProjectLocks locks;
    private final RunEventPublisher events;
    private final PlayforgeProperties props;

    public RunRestorer(RunStore store, PreviewArchive archive, ProjectLocks locks, RunEventPublisher events,
                       PlayforgeProperties props) {
        this.store = store;
        this.archive = archive;
        this.locks = locks;
        this.events = events;
        this.props = props;
    }

    /** The run whose build is live: the project's last SUCCEEDED run (runs ordered by id); null if none. */
    public static Long liveRunId(List<Run> runs) {
        Long live = null;
        for (Run r : runs) if (r.getStatus() == RunStatus.SUCCEEDED) live = r.getId();
        return live;
    }

    /** Whether {@code run} can be restored instantly, given the project's live run. */
    public boolean restorable(Run run, Long liveRunId) {
        return refusal(run, liveRunId) == null;
    }

    private String refusal(Run run, Long liveRunId) {
        if (run.getStatus() != RunStatus.SUCCEEDED || run.getResultCommit() == null) return NOT_SUCCEEDED;
        if (run.getId().equals(liveRunId)) return ALREADY_LIVE;
        if (!archive.exists(run.getProjectId(), run.getId())) return NO_ARCHIVE;
        return null;
    }

    /**
     * @return the new RESTORE run
     * @throws NoSuchElementException   unknown project or run, or the run belongs to another project
     * @throws RestoreRefusedException  a run is active, or this version can't be restored
     */
    public Run restore(String projectId, long runId) {
        store.getProject(projectId);
        return locks.withLock(projectId, () -> {
            List<Run> runs = store.listRuns(projectId);
            int index = -1;
            for (int i = 0; i < runs.size(); i++) if (runs.get(i).getId() == runId) index = i;
            if (index < 0) throw new NoSuchElementException("run " + runId + " not found in project " + projectId);
            if (runs.stream().anyMatch(r -> r.getStatus() == RunStatus.QUEUED || r.getStatus() == RunStatus.RUNNING)) {
                throw new RestoreRefusedException(BUSY);
            }
            Run source = runs.get(index);
            String refusal = refusal(source, liveRunId(runs));
            if (refusal != null) throw new RestoreRefusedException(refusal);

            String label = "回到第 " + (index + 1) + " 版";
            Instant started = Instant.now();
            String base;
            String commit;
            try (GitWorkspace git = GitWorkspace.openOrInit(props.workspaceDir().resolve(projectId))) {
                git.discardUncommittedChanges(); // leftovers of a failed run must not end up in the restore commit
                base = git.head().orElse(null);
                commit = git.restoreTree(source.getResultCommit(), "restore: " + label);
            }
            archive.putLive(projectId, runId);
            Run run = store.recordRestore(projectId, runId, label, base, commit, started);
            try {
                archive.copy(projectId, runId, run.getId());
            } catch (RuntimeException e) {
                log.warn("run {}: preview archive failed: {}", run.getId(), e.getMessage());
            }
            events.publish(run.getId(), RunEventType.RUN_STARTED, SYSTEM, mapOf("resumed", false, "baseCommit", base));
            events.publish(run.getId(), RunEventType.RUN_FINISHED, SYSTEM,
                    mapOf("status", RunStatus.SUCCEEDED, "commit", commit, "restoredFrom", runId));
            log.info("project {}: restored run {} as run {} ({})", projectId, runId, run.getId(), commit);
            return run;
        });
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
