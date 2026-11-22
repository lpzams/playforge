package dev.playforge.orchestration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.playforge.config.PlayforgeProperties;
import dev.playforge.run.PreviewArchive;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A restore that fails part-way leaves the repo, the live preview and the run list exactly as before. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RestoreRollbackTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired PlayforgeProperties props;
    @Autowired PreviewArchive archive;
    @Autowired RunRestorer restorer;

    @AfterEach
    void noFault() {
        restorer.fault = step -> { };
    }

    JsonNode getJson(String url) throws Exception {
        return json.readTree(mvc.perform(get(url)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    void awaitSucceeded(long runId) {
        await().atMost(Duration.ofSeconds(20))
                .until(() -> getJson("/api/runs/" + runId).get("status").asText().equals("SUCCEEDED"));
    }

    record Fixture(String projectId, long run1, long run2, String commit2) {}

    Fixture projectWithTwoVersions() throws Exception {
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
        writeBuild(archive.dir(projectId, run1), "v1");
        writeBuild(archive.dir(projectId, run2), "v2");
        writeBuild(live(projectId), "v2");
        Files.writeString(live(projectId).resolve("only-in-v2.js"), "x");
        return new Fixture(projectId, run1, run2, getJson("/api/runs/" + run2).get("resultCommit").asText());
    }

    Path live(String projectId) {
        return props.previewDir().resolve(projectId);
    }

    static void writeBuild(Path dir, String version) throws Exception {
        Files.createDirectories(dir.resolve("assets"));
        Files.writeString(dir.resolve("index.html"), version);
        Files.writeString(dir.resolve("assets/game.js"), "// " + version);
    }

    void failingRestoreLeavesEverythingAsBefore(String failingStep) throws Exception {
        Fixture f = projectWithTwoVersions();
        restorer.fault = step -> {
            if (step.equals(failingStep)) throw new IllegalStateException("injected failure at " + step);
        };

        mvc.perform(post("/api/projects/" + f.projectId() + "/runs/" + f.run1() + "/restore"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value(RunRestorer.FAILED));

        try (Git git = Git.open(props.workspaceDir().resolve(f.projectId()).toFile())) {
            assertThat(git.getRepository().resolve("HEAD").getName()).isEqualTo(f.commit2());
            assertThat(git.status().call().isClean()).isTrue();
        }
        Path live = live(f.projectId());
        assertThat(Files.readString(live.resolve("index.html"))).isEqualTo("v2");
        assertThat(Files.readString(live.resolve("assets/game.js"))).isEqualTo("// v2");
        assertThat(live.resolve("only-in-v2.js")).exists();
        assertThat(getJson("/api/projects/" + f.projectId()).get("runs")).hasSize(2);
        try (var s = Files.list(live.getParent())) {
            assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith(f.projectId())))
                    .containsExactly(f.projectId());
        }

        // Nothing is stuck: the same restore works once the failure is gone.
        restorer.fault = step -> { };
        mvc.perform(post("/api/projects/" + f.projectId() + "/runs/" + f.run1() + "/restore"))
                .andExpect(status().isCreated());
        assertThat(Files.readString(live.resolve("index.html"))).isEqualTo("v1");
    }

    @Test
    void failureAfterTheLivePreviewWasReplaced() throws Exception {
        failingRestoreLeavesEverythingAsBefore("put-live");
    }

    @Test
    void failureBetweenTheResets() throws Exception {
        failingRestoreLeavesEverythingAsBefore("between-resets");
    }

    @Test
    void failureAfterTheCommit() throws Exception {
        failingRestoreLeavesEverythingAsBefore("commit");
    }
}
