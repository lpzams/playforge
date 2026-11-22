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
import java.util.function.Consumer;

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
    public static final String FAILED = "回退没有成功，项目还是回退前的样子，可以再试一次";

    /** Called at named steps of a restore ("put-live", "between-resets", "commit"); tests make it throw. */
    volatile Consumer<String> fault = step -> { };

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
            Run run;
            try (GitWorkspace git = GitWorkspace.openOrInit(props.workspaceDir().resolve(projectId))) {
                git.discardUncommittedChanges(); // leftovers of a failed run must not end up in the restore commit
                base = git.head().orElse(null);
                // Live preview first, then the commit, then the run: a failure at any step puts back the live
                // preview and the original HEAD, so the next run builds on the version the user actually has.
                PreviewArchive.LiveBackup taken;
                try {
                    taken = archive.backupLive(projectId);
                } catch (RuntimeException e) { // nothing changed yet
                    throw new RestoreFailedException(FAILED, e);
                }
                try (PreviewArchive.LiveBackup backup = taken) {
                    try {
                        archive.putLive(projectId, runId);
                        fault.accept("put-live");
                        commit = git.restoreTree(source.getResultCommit(), "restore: " + label,
                                () -> fault.accept("between-resets"));
                        fault.accept("commit");
                        run = store.recordRestore(projectId, runId, label, base, commit, started);
                    } catch (RuntimeException e) {
                        rollBack(projectId, git, base, backup, e);
                        log.warn("project {}: restoring run {} failed, rolled back", projectId, runId, e);
                        throw new RestoreFailedException(FAILED, e);
                    }
                }
            }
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

    /** Puts the live preview and the repo back as they were before the restore; failures are attached to {@code e}. */
    private void rollBack(String projectId, GitWorkspace git, String base, PreviewArchive.LiveBackup backup,
                          RuntimeException e) {
        try {
            archive.restoreLive(projectId, backup);
        } catch (RuntimeException r) {
            e.addSuppressed(r);
        }
        if (base == null) return;
        try {
            git.resetHard(base);
        } catch (RuntimeException r) {
            e.addSuppressed(r);
        }
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
