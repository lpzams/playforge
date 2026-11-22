package dev.playforge.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.playforge.config.PlayforgeProperties;
import dev.playforge.event.RunEvent;
import dev.playforge.event.RunEventPublisher;
import dev.playforge.event.RunEventType;
import dev.playforge.run.PreviewArchive;
import dev.playforge.run.RunStore;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** P8-3: going back to an earlier version is a new, instant RESTORE run. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RestoreApiTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired PlayforgeProperties props;
    @Autowired PreviewArchive archive;
    @Autowired RunStore store;
    @Autowired RunEventPublisher events;

    JsonNode getJson(String url) throws Exception {
        return json.readTree(mvc.perform(get(url)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    void awaitSucceeded(long runId) {
        await().atMost(Duration.ofSeconds(20))
                .until(() -> getJson("/api/runs/" + runId).get("status").asText().equals("SUCCEEDED"));
    }

    /** A project with two successful (demo) runs; returns {projectId, run1, run2}. */
    Object[] projectWithTwoVersions() throws Exception {
        String body = mvc.perform(post("/api/projects").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("prompt", "接金币"))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String projectId = json.readTree(body).get("projectId").asText();
        long run1 = json.readTree(body).get("runId").asLong();
        awaitSucceeded(run1);
        body = mvc.perform(post("/api/projects/" + projectId + "/runs").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("instruction", "篮子大一点"))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long run2 = json.readTree(body).get("runId").asLong();
        awaitSucceeded(run2);
        // The demo engines build nothing, so the builds are seeded by hand.
        writeBuild(archive.dir(projectId, run1), "v1");
        writeBuild(archive.dir(projectId, run2), "v2");
        writeBuild(props.previewDir().resolve(projectId), "v2");
        Files.writeString(props.previewDir().resolve(projectId).resolve("only-in-v2.js"), "x");
        return new Object[]{projectId, run1, run2};
    }

    static void writeBuild(Path dir, String version) throws Exception {
        Files.createDirectories(dir.resolve("assets"));
        Files.writeString(dir.resolve("index.html"), version);
        Files.writeString(dir.resolve("assets/game.js"), "// " + version);
    }

    ResultActions restore(String projectId, long runId) throws Exception {
        return mvc.perform(post("/api/projects/" + projectId + "/runs/" + runId + "/restore"));
    }

    JsonNode runView(String projectId, long runId) throws Exception {
        for (JsonNode r : getJson("/api/projects/" + projectId).get("runs")) {
            if (r.get("id").asLong() == runId) return r;
        }
        throw new AssertionError("run " + runId + " not in project " + projectId);
    }

    @Test
    void restoreCreatesASucceededRestoreRunAndPutsTheOldBuildBack() throws Exception {
        Object[] p = projectWithTwoVersions();
        String projectId = (String) p[0];
        long run1 = (long) p[1], run2 = (long) p[2];
        String commit1 = getJson("/api/runs/" + run1).get("resultCommit").asText();
        String commit2 = getJson("/api/runs/" + run2).get("resultCommit").asText();

        String body = restore(projectId, run1).andExpect(status().isCreated())
                .andExpect(jsonPath("$.projectId").value(projectId))
                .andReturn().getResponse().getContentAsString();
        long run3 = json.readTree(body).get("runId").asLong();

        JsonNode v = getJson("/api/runs/" + run3);
        assertThat(v.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(v.get("kind").asText()).isEqualTo("RESTORE");
        assertThat(v.get("restoredFrom").asLong()).isEqualTo(run1);
        assertThat(v.get("instruction").asText()).isEqualTo("回到第 1 版");
        assertThat(v.get("baseCommit").asText()).isEqualTo(commit2);
        assertThat(v.get("resultCommit").asText()).matches("[0-9a-f]{40}").isNotEqualTo(commit2);
        assertThat(v.get("startedAt").isNull()).isFalse();
        assertThat(v.get("finishedAt").isNull()).isFalse();
        assertThat(v.get("steps")).isEmpty();

        Path live = props.previewDir().resolve(projectId);
        assertThat(Files.readString(live.resolve("index.html"))).isEqualTo("v1");
        assertThat(Files.readString(live.resolve("assets/game.js"))).isEqualTo("// v1");
        assertThat(live.resolve("only-in-v2.js")).doesNotExist();
        assertThat(Files.readString(archive.dir(projectId, run3).resolve("index.html"))).isEqualTo("v1");

        try (Git git = Git.open(props.workspaceDir().resolve(projectId).toFile())) {
            RevCommit head = git.log().setMaxCount(1).call().iterator().next();
            assertThat(head.getName()).isEqualTo(v.get("resultCommit").asText());
            assertThat(head.getParent(0).getName()).isEqualTo(commit2);
            assertThat(head.getFullMessage()).isEqualTo("restore: 回到第 1 版");
            RevCommit old = git.getRepository().parseCommit(git.getRepository().resolve(commit1));
            assertThat(head.getTree().getId()).isEqualTo(old.getTree().getId());
        }

        List<RunEvent> history = events.history(run3, 0);
        assertThat(history).extracting(RunEvent::type).containsExactly(RunEventType.RUN_STARTED, RunEventType.RUN_FINISHED);
        assertThat(history.get(0).payload()).containsEntry("resumed", false).containsEntry("baseCommit", commit2);
        assertThat(history.get(1).payload()).containsEntry("status", "SUCCEEDED")
                .containsEntry("commit", v.get("resultCommit").asText());
        assertThat(((Number) history.get(1).payload().get("restoredFrom")).longValue()).isEqualTo(run1);

        // The new run is the live one; both older versions can now be restored.
        assertThat(runView(projectId, run3).get("restorable").asBoolean()).isFalse();
        assertThat(runView(projectId, run1).get("restorable").asBoolean()).isTrue();
        assertThat(runView(projectId, run2).get("restorable").asBoolean()).isTrue();
        assertThat(runView(projectId, run2).get("kind").asText()).isEqualTo("GENERATE");
        assertThat(runView(projectId, run2).get("restoredFrom").isNull()).isTrue();

        // And a follow-up from there works as usual.
        body = mvc.perform(post("/api/projects/" + projectId + "/runs").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("instruction", "再加点金币"))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        awaitSucceeded(json.readTree(body).get("runId").asLong());
    }

    @Test
    void restorableFlags() throws Exception {
        Object[] p = projectWithTwoVersions();
        String projectId = (String) p[0];
        long run1 = (long) p[1], run2 = (long) p[2];
        assertThat(runView(projectId, run1).get("restorable").asBoolean()).isTrue();
        assertThat(runView(projectId, run1).get("kind").asText()).isEqualTo("GENERATE");
        assertThat(runView(projectId, run2).get("restorable").asBoolean()).isFalse(); // live
        assertThat(getJson("/api/runs/" + run1).get("restorable").asBoolean()).isTrue();
        assertThat(getJson("/api/runs/" + run2).get("restorable").asBoolean()).isFalse();

        archive.delete(projectId, run1);
        assertThat(runView(projectId, run1).get("restorable").asBoolean()).isFalse(); // no archive
    }

    @Test
    void restoringTheLiveVersionIs409() throws Exception {
        Object[] p = projectWithTwoVersions();
        restore((String) p[0], (long) p[2]).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("已经是当前版本"));
    }

    @Test
    void restoringAVersionWithoutArchiveIs409() throws Exception {
        Object[] p = projectWithTwoVersions();
        archive.delete((String) p[0], (long) p[1]);
        restore((String) p[0], (long) p[1]).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("这一版没有留存构建产物，不能一键回到"));
        assertThat(getJson("/api/projects/" + p[0]).get("runs")).hasSize(2);
    }

    @Test
    void restoringWhileARunIsActiveIs409() throws Exception {
        Object[] p = projectWithTwoVersions();
        String projectId = (String) p[0];
        store.createRun(projectId, "queued, never submitted");
        restore(projectId, (long) p[1]).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("正在生成新版本，完成后再回退"));
    }

    @Test
    void restoringAFailedRunIs409() throws Exception {
        Object[] p = projectWithTwoVersions();
        String projectId = (String) p[0];
        long failed = store.createRun(projectId, "x").getId();
        store.finishRun(failed, dev.playforge.run.RunStatus.FAILED, "boom", null);
        restore(projectId, failed).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("这一版没有生成成功，不能回退"));
    }

    @Test
    void runOfAnotherProjectIs404() throws Exception {
        Object[] p = projectWithTwoVersions();
        String other = store.createProject("other", "other").getId();
        restore(other, (long) p[1]).andExpect(status().isNotFound()).andExpect(jsonPath("$.error").exists());
        restore("doesnotexist", (long) p[1]).andExpect(status().isNotFound());
        restore((String) p[0], 987654321L).andExpect(status().isNotFound());
    }
}
