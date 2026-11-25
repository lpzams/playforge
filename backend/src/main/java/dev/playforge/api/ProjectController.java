package dev.playforge.api;

import dev.playforge.api.dto.CreateProjectRequest;
import dev.playforge.api.dto.CreateRunRequest;
import dev.playforge.api.dto.CreatedResponse;
import dev.playforge.api.dto.ProjectView;
import dev.playforge.api.dto.RunView;
import dev.playforge.config.PlayforgeProperties;
import dev.playforge.orchestration.RestoreRefusedException;
import dev.playforge.orchestration.RunExecutor;
import dev.playforge.orchestration.RunRestorer;
import dev.playforge.run.Markup;
import dev.playforge.run.MarkupImages;
import dev.playforge.run.Pipeline;
import dev.playforge.run.Project;
import dev.playforge.run.ProjectLocks;
import dev.playforge.run.Run;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import dev.playforge.run.StepStatus;
import dev.playforge.run.StepType;
import dev.playforge.workspace.GitWorkspace;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;

@RestController
@RequestMapping("/api/projects")
public class ProjectController {

    private static final int TITLE_MAX = 40;
    static final String NOT_RETRYABLE = "只有失败或取消的版本可以重试";
    static final String BUSY = "正在生成新版本，完成后再试";
    static final String NOT_CONTINUABLE = "只有失败或取消的版本可以接着修";
    static final String CONTINUE_SINGLE = "单 Agent 对照组的版本不能接着修，可以重试";
    static final String CONTINUE_NOT_LATEST = "只有最新一版可以接着修：之后已经有别的版本，工作区里不是它的代码了";
    static final String CONTINUE_NO_CODE = "这一版的代码没写完，也没留下任何代码，没法接着写，可以重试";
    static final String CONTINUE_NOTHING = "工作区里没有这一版留下的改动，没东西可接着修，可以重试";

    private final RunStore store;
    private final RunExecutor executor;
    private final PlayforgeProperties props;
    private final MarkupImages images;
    private final RunRestorer restorer;
    private final ProjectLocks locks;

    public ProjectController(RunStore store, RunExecutor executor, PlayforgeProperties props, MarkupImages images,
                             RunRestorer restorer, ProjectLocks locks) {
        this.props = props;
        this.images = images;
        this.store = store;
        this.executor = executor;
        this.restorer = restorer;
        this.locks = locks;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CreatedResponse create(@Valid @RequestBody CreateProjectRequest req) {
        Project p = store.createProject(title(req.prompt()), req.prompt());
        Run run = store.createRun(p.getId(), req.prompt(), null, req.pipeline());
        executor.submit(run.getId());
        return new CreatedResponse(p.getId(), run.getId());
    }

    @PostMapping("/{projectId}/runs")
    @ResponseStatus(HttpStatus.CREATED)
    public CreatedResponse createRun(@PathVariable String projectId, @Valid @RequestBody CreateRunRequest req) {
        store.getProject(projectId);
        Markup markup = null;
        byte[] image = null;
        if (req.markup() != null) {
            try {
                markup = req.markup().markup();
                image = MarkupImages.decode(req.markup().image());
            } catch (IllegalArgumentException e) {
                throw new BadRequestException(e.getMessage());
            }
        }
        // A follow-up keeps the project's pipeline: a control-group project stays one.
        return new CreatedResponse(projectId,
                startRun(projectId, req.instruction(), markup, image, null, null, pipeline(store.listRuns(projectId))));
    }

    /**
     * Tries a failed or cancelled run again: a new GENERATE run with the same instruction and markup (the marked
     * screenshot is copied to the new run).
     */
    @PostMapping("/{projectId}/runs/{runId}/retry")
    @ResponseStatus(HttpStatus.CREATED)
    public CreatedResponse retry(@PathVariable String projectId, @PathVariable long runId) {
        store.getProject(projectId);
        Run source = store.getRun(runId);
        if (!source.getProjectId().equals(projectId)) {
            throw new NoSuchElementException("run " + runId + " not found in project " + projectId);
        }
        byte[] png = source.getMarkup() == null ? null : images.load(runId).orElse(null);
        return new CreatedResponse(projectId,
                startRun(projectId, source.getInstruction(), Markup.fromJson(source.getMarkup()), png, runId, null,
                        Pipeline.orDefault(source.getPipeline())));
    }

    /**
     * Continues a failed or cancelled run without rewriting its code ("接着修"): a new GENERATE run with the same
     * instruction and markup that keeps the uncommitted code in the workspace, skips CODE and starts at the first
     * review with fresh budgets. Only for the project's latest run whose changes are still in the workspace; never
     * for a SINGLE (control-group) run. When that run never finished its CODE step (it timed out, its files were
     * kept), the new run starts with CODE instead and writes on from the half-written code ("接着写").
     */
    @PostMapping("/{projectId}/runs/{runId}/continue")
    @ResponseStatus(HttpStatus.CREATED)
    public CreatedResponse continueRun(@PathVariable String projectId, @PathVariable long runId) {
        store.getProject(projectId);
        Run source = store.getRun(runId);
        if (!source.getProjectId().equals(projectId)) {
            throw new NoSuchElementException("run " + runId + " not found in project " + projectId);
        }
        byte[] png = source.getMarkup() == null ? null : images.load(runId).orElse(null);
        return new CreatedResponse(projectId,
                startRun(projectId, source.getInstruction(), Markup.fromJson(source.getMarkup()), png, null, runId,
                        Pipeline.orDefault(source.getPipeline())));
    }

    /**
     * Under the project lock (after the busy check): refuses a continue whose code is gone. Returns whether the new
     * run must write on from half-written code ("接着写": the source never finished its code, e.g. CODE timed out
     * and its files were kept) rather than start at the review.
     */
    private boolean checkContinuable(String projectId, long sourceId, List<Run> runs) {
        if (runs.isEmpty() || runs.getLast().getId() != sourceId) throw new ConflictException(CONTINUE_NOT_LATEST);
        // A run that continued at the review has no CODE step of its own: its code is the one it carried over.
        Run source = store.getRun(sourceId);
        boolean coded = (source.getContinueOf() != null && !source.continuesCode()) || store.listSteps(sourceId).stream()
                .anyMatch(s -> s.getType() == StepType.CODE && s.getStatus() == StepStatus.DONE);
        Optional<GitWorkspace> ws = GitWorkspace.openExisting(props.workspaceDir().resolve(projectId));
        boolean changes = false;
        if (ws.isPresent()) {
            try (GitWorkspace git = ws.get()) {
                changes = git.hasUncommittedChanges();
            }
        }
        if (!changes) throw new ConflictException(coded ? CONTINUE_NOTHING : CONTINUE_NO_CODE);
        return !coded;
    }

    /**
     * Creates a queued GENERATE run (with its marked screenshot, if any) and submits it.
     * @param retryOf    when retrying: the run being retried, checked under the lock to be FAILED or CANCELLED
     * @param continueOf when continuing: the run whose code is kept, checked under the lock like retryOf and by
     *                   {@link #checkContinuable}
     */
    private long startRun(String projectId, String instruction, Markup markup, byte[] png, Long retryOf,
                          Long continueOf, Pipeline pipeline) {
        // Same lock as restoring a version: the busy check and the new run must not interleave with a restore.
        Run run = locks.withLock(projectId, () -> {
            if (retryOf != null) {
                RunStatus s = store.getRun(retryOf).getStatus();
                if (s != RunStatus.FAILED && s != RunStatus.CANCELLED) throw new ConflictException(NOT_RETRYABLE);
            }
            if (continueOf != null) {
                RunStatus s = store.getRun(continueOf).getStatus();
                if (s != RunStatus.FAILED && s != RunStatus.CANCELLED) throw new ConflictException(NOT_CONTINUABLE);
                if (pipeline == Pipeline.SINGLE) throw new ConflictException(CONTINUE_SINGLE);
            }
            List<Run> runs = store.listRuns(projectId);
            boolean busy = runs.stream()
                    .anyMatch(r -> r.getStatus() == RunStatus.QUEUED || r.getStatus() == RunStatus.RUNNING);
            if (busy) throw new ConflictException(BUSY);
            boolean continueCode = continueOf != null && checkContinuable(projectId, continueOf, runs);
            return store.createRun(projectId, instruction, markup, pipeline, continueOf, continueCode);
        });
        if (png != null) {
            try {
                images.save(run.getId(), png);
            } catch (RuntimeException e) {
                store.finishRun(run.getId(), RunStatus.FAILED, "could not store the marked screenshot", null);
                throw e;
            }
        }
        executor.submit(run.getId());
        return run.getId();
    }

    /** Goes back to an earlier version: a new RESTORE run, completed before the response. */
    @PostMapping("/{projectId}/runs/{runId}/restore")
    @ResponseStatus(HttpStatus.CREATED)
    public CreatedResponse restore(@PathVariable String projectId, @PathVariable long runId) {
        try {
            return new CreatedResponse(projectId, restorer.restore(projectId, runId).getId());
        } catch (RestoreRefusedException e) {
            throw new ConflictException(e.getMessage());
        }
    }

    @GetMapping
    public List<ProjectView> list() {
        return store.listProjects().stream().map(this::view).toList();
    }

    @GetMapping("/{projectId}")
    public ProjectView get(@PathVariable String projectId) {
        return view(store.getProject(projectId));
    }

    private ProjectView view(Project p) {
        List<Run> all = store.listRuns(p.getId());
        Long live = RunRestorer.liveRunId(all);
        List<RunView> runs = all.stream()
                .map(r -> RunView.of(r, store.listSteps(r.getId()), restorer.restorable(r, live)))
                .toList();
        boolean preview = Files.isRegularFile(props.previewDir().resolve(p.getId()).resolve("index.html"));
        return new ProjectView(p.getId(), p.getTitle(), p.getPrompt(), p.getCreatedAt(), preview, pipeline(all), runs);
    }

    /** A project's pipeline is its first run's (created with the project); runs are listed oldest first. */
    private static Pipeline pipeline(List<Run> runs) {
        return runs.isEmpty() ? Pipeline.FULL : Pipeline.orDefault(runs.getFirst().getPipeline());
    }

    private static String title(String prompt) {
        String line = prompt.strip().lines().findFirst().orElse("").strip();
        return line.length() <= TITLE_MAX ? line : line.substring(0, TITLE_MAX);
    }
}
