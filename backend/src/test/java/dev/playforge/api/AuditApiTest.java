package dev.playforge.api;

import dev.playforge.config.PlayforgeProperties;
import dev.playforge.engine.EngineException;
import dev.playforge.event.RunEvent;
import dev.playforge.event.RunEventPublisher;
import dev.playforge.event.RunEventType;
import dev.playforge.orchestration.OrchestrationTestConfig;
import dev.playforge.orchestration.ScriptedEngine;
import dev.playforge.run.Pipeline;
import dev.playforge.run.ProjectLocks;
import dev.playforge.run.Run;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import dev.playforge.workspace.GitWorkspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Auditing a finished SINGLE run after the fact: the same Codex review FULL's first round gets, report only,
 * appended to that run's event log. The workspace and the history are never touched.
 */
@SpringBootTest(properties = {"playforge.engines.coder=scripted", "playforge.engines.reviewer=scripted"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(OrchestrationTestConfig.class)
class AuditApiTest {

    static final String BLOCKER = "{\"issues\":[{\"severity\":\"BLOCKER\",\"file\":\"src/main.js\",\"line\":7,"
            + "\"message\":\"restart keeps the old score\"},{\"severity\":\"SUGGESTION\",\"file\":null,\"message\":\"add sound\"}]}";

    @Autowired MockMvc mvc;
    @Autowired RunStore store;
    @Autowired RunEventPublisher events;
    @Autowired PlayforgeProperties props;
    @Autowired ScriptedEngine scriptedReviewer;
    @Autowired ScriptedEngine scriptedCoder;
    @Autowired ProjectLocks locks;

    @BeforeEach
    void reset() {
        scriptedReviewer.reset();
        scriptedCoder.reset();
    }

    record Fixture(String projectId, long runId, String base, String result, Path dir) {}

    /**
     * A project with an earlier version, then a SUCCEEDED run (of {@code pipeline}) that changed main.js and added
     * extra.js. Steps and events are written as the orchestrator would, without running anything.
     */
    Fixture finished(Pipeline pipeline, boolean firstVersion) throws Exception {
        String projectId = store.createProject("t", "接金币").getId();
        Path dir = props.workspaceDir().resolve(projectId);
        String base = null;
        String result;
        try (GitWorkspace git = GitWorkspace.openOrInit(dir)) {
            Files.createDirectories(dir.resolve("src"));
            if (!firstVersion) {
                Files.writeString(dir.resolve("src/main.js"), "let score = 0;\n");
                base = git.commitAll("run 0: earlier version");
            }
            Files.writeString(dir.resolve("src/main.js"), "let score = 0;\nfunction restart() {}\n");
            Files.writeString(dir.resolve("extra.js"), "export const coins = 3;\n");
            result = git.commitAll("run 1: 接金币");
        }
        Run run = store.createRun(projectId, "接金币", null, pipeline);
        store.markRunStarted(run.getId(), base);
        store.finishRun(run.getId(), RunStatus.SUCCEEDED, null, result);
        events.publish(run.getId(), RunEventType.RUN_FINISHED, "system", Map.of("status", "SUCCEEDED", "commit", result));
        return new Fixture(projectId, run.getId(), base, result, dir);
    }

    ResultActions audit(long runId) throws Exception {
        return mvc.perform(post("/api/runs/" + runId + "/audit"));
    }

    List<RunEvent> after(long runId, RunEventType type) {
        return events.history(runId, 0).stream().filter(e -> e.type() == type).toList();
    }

    RunEvent awaitAuditResult(long runId) {
        await().atMost(Duration.ofSeconds(20)).until(() -> !after(runId, RunEventType.REVIEW_RESULT).isEmpty());
        return after(runId, RunEventType.REVIEW_RESULT).getFirst();
    }

    @Test
    void auditsAFinishedSingleRunAndAppendsTheResultToItsLog() throws Exception {
        Fixture f = finished(Pipeline.SINGLE, false);
        scriptedReviewer.script.add((r, s, k, c) -> ScriptedEngine.text(BLOCKER));
        long eventsBefore = events.history(f.runId(), 0).size();

        audit(f.runId()).andExpect(status().isAccepted());

        RunEvent result = awaitAuditResult(f.runId());
        assertThat(result.payload()).containsEntry("audit", true).containsEntry("parsed", true).containsEntry("blockers", 1);
        assertThat(result.payload().get("issues").toString()).contains("restart keeps the old score").contains("add sound");
        await().atMost(Duration.ofSeconds(5)).until(() -> after(f.runId(), RunEventType.LOG).stream()
                .anyMatch(e -> String.valueOf(e.payload().get("message")).startsWith("审计审查：")));
        List<RunEvent> all = events.history(f.runId(), 0);
        assertThat(all.get((int) eventsBefore - 1).type()).isEqualTo(RunEventType.RUN_FINISHED); // appended after the run's end
        assertThat(all.subList((int) eventsBefore, all.size())).noneMatch(e -> e.type() == RunEventType.STEP_STARTED
                || e.type() == RunEventType.RUN_FINISHED || e.type() == RunEventType.RUN_STARTED);

        // Same reviewer, same prompt as FULL's first review, over the diff from the run's base to its commit.
        assertThat(scriptedReviewer.calls).hasSize(1);
        String expectedDiff;
        try (GitWorkspace git = GitWorkspace.openOrInit(f.dir())) {
            expectedDiff = git.diffCommits(f.base(), f.result());
            assertThat(git.head()).contains(f.result()); // no commit made
        }
        assertThat(scriptedReviewer.calls.getFirst().prompt()).isEqualTo(dev.playforge.orchestration.PromptTemplates.review("接金币", expectedDiff));
        assertThat(expectedDiff).contains("+function restart() {}").contains("extra.js");
        assertThat(scriptedCoder.calls).isEmpty();
        assertThat(store.getRun(f.runId()).getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(store.listSteps(f.runId())).isEmpty(); // no steps: the run's history is unchanged
    }

    @Test
    void firstVersionIsAuditedAgainstTheWholeTree() throws Exception {
        Fixture f = finished(Pipeline.SINGLE, true);

        audit(f.runId()).andExpect(status().isAccepted());

        assertThat(awaitAuditResult(f.runId()).payload()).containsEntry("audit", true).containsEntry("blockers", 0);
        String prompt = scriptedReviewer.calls.getFirst().prompt();
        assertThat(prompt).contains("new file mode").contains("src/main.js").contains("extra.js");
    }

    @Test
    void auditsTheRunsOwnCommitEvenAfterLaterVersionsAndLeavesTheWorkspaceAlone() throws Exception {
        Fixture f = finished(Pipeline.SINGLE, false);
        String later;
        try (GitWorkspace git = GitWorkspace.openOrInit(f.dir())) {
            Files.writeString(f.dir().resolve("src/main.js"), "// a later version\n");
            later = git.commitAll("run 2: later");
        }
        Files.writeString(f.dir().resolve("scratch.txt"), "uncommitted");
        scriptedReviewer.script.add((r, s, k, c) -> {
            assertThat(r.prompt()).contains("+function restart() {}").doesNotContain("a later version");
            return ScriptedEngine.text("{\"issues\":[]}");
        });

        audit(f.runId()).andExpect(status().isAccepted());

        assertThat(awaitAuditResult(f.runId()).payload()).containsEntry("blockers", 0).containsEntry("parsed", true);
        try (GitWorkspace git = GitWorkspace.openOrInit(f.dir())) {
            assertThat(git.head()).contains(later);
        }
        assertThat(Files.readString(f.dir().resolve("src/main.js"))).isEqualTo("// a later version\n");
        assertThat(Files.readString(f.dir().resolve("scratch.txt"))).isEqualTo("uncommitted");
    }

    @Test
    void aFailingReviewerIsLoggedAndTheRunCanBeAuditedAgain() throws Exception {
        Fixture f = finished(Pipeline.SINGLE, false);
        scriptedReviewer.script.add((r, s, k, c) -> { throw new EngineException("codex down", false, null); });

        audit(f.runId()).andExpect(status().isAccepted());

        await().atMost(Duration.ofSeconds(20)).until(() -> after(f.runId(), RunEventType.LOG).stream()
                .anyMatch(e -> String.valueOf(e.payload().get("message")).contains("codex down")));
        assertThat(after(f.runId(), RunEventType.REVIEW_RESULT)).isEmpty();

        audit(f.runId()).andExpect(status().isAccepted());
        assertThat(awaitAuditResult(f.runId()).payload()).containsEntry("audit", true);
    }

    @Test
    void anAlreadyAuditedRunIsRefused() throws Exception {
        Fixture f = finished(Pipeline.SINGLE, false);
        audit(f.runId()).andExpect(status().isAccepted());
        awaitAuditResult(f.runId());

        audit(f.runId()).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("这一版已经审计过了"));
        assertThat(scriptedReviewer.calls).hasSize(1);
    }

    @Test
    void aRunAuditedInItsPipelineIsRefused() throws Exception {
        Fixture f = finished(Pipeline.SINGLE, false);
        events.publish(f.runId(), RunEventType.REVIEW_RESULT, "system",
                Map.of("audit", true, "parsed", true, "blockers", 0, "issues", List.of()));

        audit(f.runId()).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("这一版已经审计过了"));
    }

    @Test
    void anAuditInProgressIsNotStartedTwice() throws Exception {
        Fixture f = finished(Pipeline.SINGLE, false);
        CountDownLatch release = new CountDownLatch(1);
        scriptedReviewer.script.add((r, s, k, c) -> {
            release.await(10, TimeUnit.SECONDS);
            return ScriptedEngine.text("{\"issues\":[]}");
        });
        audit(f.runId()).andExpect(status().isAccepted());
        await().atMost(Duration.ofSeconds(10)).until(() -> scriptedReviewer.calls.size() == 1);

        audit(f.runId()).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("这一版正在审计"));
        release.countDown();
        awaitAuditResult(f.runId());
    }

    @Test
    void aFullRunIsRefused() throws Exception {
        Fixture f = finished(Pipeline.FULL, false);
        audit(f.runId()).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("只有单 Agent 对照组的版本需要审计"));
        assertThat(scriptedReviewer.calls).isEmpty();
    }

    @Test
    void aRunThatDidNotSucceedIsRefused() throws Exception {
        String projectId = store.createProject("t", "接金币").getId();
        long failed = store.createRun(projectId, "接金币", null, Pipeline.SINGLE).getId();
        store.finishRun(failed, RunStatus.FAILED, "boom", null);
        audit(failed).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("这一版没有生成成功，不能审计"));

        long noCommit = store.createRun(projectId, "接金币", null, Pipeline.SINGLE).getId();
        store.finishRun(noCommit, RunStatus.SUCCEEDED, null, null);
        audit(noCommit).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("这一版没有生成成功，不能审计"));
        assertThat(scriptedReviewer.calls).isEmpty();
    }

    @Test
    void aBusyProjectIsRefused() throws Exception {
        Fixture f = finished(Pipeline.SINGLE, false);
        store.createRun(f.projectId(), "再加点金币", null, Pipeline.SINGLE); // queued, never submitted

        audit(f.runId()).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("正在生成新版本，完成后再审计"));
        assertThat(scriptedReviewer.calls).isEmpty();
    }

    @Test
    void anUnknownRunIs404() throws Exception {
        audit(987654321L).andExpect(status().isNotFound());
    }
}
