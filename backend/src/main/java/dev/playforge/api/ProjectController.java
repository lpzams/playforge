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

@RestController
@RequestMapping("/api/projects")
public class ProjectController {

    private static final int TITLE_MAX = 40;
    static final String NOT_RETRYABLE = "只有失败或取消的版本可以重试";
    static final String BUSY = "正在生成新版本，完成后再试";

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
                startRun(projectId, req.instruction(), markup, image, null, pipeline(store.listRuns(projectId))));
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
                startRun(projectId, source.getInstruction(), Markup.fromJson(source.getMarkup()), png, runId,
                        Pipeline.orDefault(source.getPipeline())));
    }

    /**
     * Creates a queued GENERATE run (with its marked screenshot, if any) and submits it.
     * @param retryOf when retrying: the run being retried, checked under the lock to be FAILED or CANCELLED
     */
    private long startRun(String projectId, String instruction, Markup markup, byte[] png, Long retryOf,
                          Pipeline pipeline) {
        // Same lock as restoring a version: the busy check and the new run must not interleave with a restore.
        Run run = locks.withLock(projectId, () -> {
            if (retryOf != null) {
                RunStatus s = store.getRun(retryOf).getStatus();
                if (s != RunStatus.FAILED && s != RunStatus.CANCELLED) throw new ConflictException(NOT_RETRYABLE);
            }
            boolean busy = store.listRuns(projectId).stream()
                    .anyMatch(r -> r.getStatus() == RunStatus.QUEUED || r.getStatus() == RunStatus.RUNNING);
            if (busy) throw new ConflictException(BUSY);
            return store.createRun(projectId, instruction, markup, pipeline);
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
