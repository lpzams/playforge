package dev.playforge.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.playforge.run.Markup;
import dev.playforge.run.MarkupImages;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** P8-5: a failed or cancelled run can be retried as a new GENERATE run with the same request. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RetryApiTest {

    static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0, 0, 13, 42};

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired RunStore store;
    @Autowired MarkupImages images;

    JsonNode getJson(String url) throws Exception {
        return json.readTree(mvc.perform(get(url)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    void awaitFinished(long runId) {
        await().atMost(Duration.ofSeconds(20)).until(() -> !List.of("QUEUED", "RUNNING")
                .contains(getJson("/api/runs/" + runId).get("status").asText()));
    }

    /** A project whose first (demo) run has finished; returns its id. */
    String finishedProject(String prompt) throws Exception {
        String body = mvc.perform(post("/api/projects").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("prompt", prompt))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        awaitFinished(json.readTree(body).get("runId").asLong());
        return json.readTree(body).get("projectId").asText();
    }

    /** A finished, never-submitted run with the given status. */
    long finishedRun(String projectId, String instruction, Markup markup, RunStatus status) {
        long id = store.createRun(projectId, instruction, markup).getId();
        store.finishRun(id, status, status == RunStatus.FAILED ? "boom" : null, null);
        return id;
    }

    ResultActions retry(String projectId, long runId) throws Exception {
        return mvc.perform(post("/api/projects/" + projectId + "/runs/" + runId + "/retry"));
    }

    long retried(String projectId, long runId) throws Exception {
        String body = retry(projectId, runId).andExpect(status().isCreated())
                .andExpect(jsonPath("$.projectId").value(projectId))
                .andReturn().getResponse().getContentAsString();
        return json.readTree(body).get("runId").asLong();
    }

    @Test
    void retryingAFailedRunStartsANewGenerateRunWithTheSameInstruction() throws Exception {
        String projectId = finishedProject("接金币");
        long failed = finishedRun(projectId, "篮子大一点", null, RunStatus.FAILED);

        long run = retried(projectId, failed);
        assertThat(run).isGreaterThan(failed);
        JsonNode v = getJson("/api/runs/" + run);
        assertThat(v.get("instruction").asText()).isEqualTo("篮子大一点");
        assertThat(v.get("kind").asText()).isEqualTo("GENERATE");
        assertThat(v.get("status").asText()).isIn("QUEUED", "RUNNING", "SUCCEEDED");
        assertThat(v.get("markup").isNull()).isTrue();
        // It is queued like any follow-up: the executor picks it up and runs it.
        await().atMost(Duration.ofSeconds(20))
                .until(() -> getJson("/api/runs/" + run).get("status").asText().equals("SUCCEEDED"));
        assertThat(getJson("/api/runs/" + failed).get("status").asText()).isEqualTo("FAILED");
        assertThat(getJson("/api/projects/" + projectId).get("runs")).hasSize(3);
    }

    @Test
    void retryingACancelledRunIsAllowed() throws Exception {
        String projectId = finishedProject("躲陨石");
        long cancelled = finishedRun(projectId, "加快一点", null, RunStatus.CANCELLED);
        long run = retried(projectId, cancelled);
        assertThat(getJson("/api/runs/" + run).get("instruction").asText()).isEqualTo("加快一点");
        awaitFinished(run);
    }

    @Test
    void retryCopiesTheMarkupAndItsScreenshot() throws Exception {
        String projectId = finishedProject("打砖块");
        Markup markup = new Markup(new Markup.Canvas(480, 320), List.of(new Markup.Box(0.1, 0.2, 0.4, 0.3)));
        long failed = finishedRun(projectId, "框 1 里的砖块换颜色", markup, RunStatus.FAILED);
        images.save(failed, PNG);

        long run = retried(projectId, failed);
        JsonNode v = getJson("/api/runs/" + run);
        assertThat(v.at("/markup/canvas/width").asInt()).isEqualTo(480);
        assertThat(v.at("/markup/boxes/0/w").asDouble()).isEqualTo(0.4);
        mvc.perform(get("/api/runs/" + run + "/markup.png"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andExpect(content().bytes(PNG));
        awaitFinished(run);
    }

    @Test
    void retryKeepsTheSinglePipeline() throws Exception {
        String body = mvc.perform(post("/api/projects").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("prompt", "对照组", "pipeline", "SINGLE"))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        awaitFinished(json.readTree(body).get("runId").asLong());
        String projectId = json.readTree(body).get("projectId").asText();
        long failed = store.createRun(projectId, "再试一次", null, dev.playforge.run.Pipeline.SINGLE).getId();
        store.finishRun(failed, RunStatus.FAILED, "boom", null);

        long run = retried(projectId, failed);
        assertThat(getJson("/api/runs/" + run).get("pipeline").asText()).isEqualTo("SINGLE");
        awaitFinished(run);
    }

    @Test
    void retryingASucceededRunIs409() throws Exception {
        String projectId = finishedProject("贪吃蛇");
        long first = getJson("/api/projects/" + projectId).get("runs").get(0).get("id").asLong();
        assertThat(getJson("/api/runs/" + first).get("status").asText()).isEqualTo("SUCCEEDED");
        retry(projectId, first).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("只有失败或取消的版本可以重试"));
        assertThat(getJson("/api/projects/" + projectId).get("runs")).hasSize(1);
    }

    @Test
    void retryingWhileARunIsActiveIs409() throws Exception {
        String projectId = finishedProject("跳跃");
        long failed = finishedRun(projectId, "跳高一点", null, RunStatus.FAILED);
        store.createRun(projectId, "queued, never submitted");
        retry(projectId, failed).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("正在生成新版本，完成后再试"));
        assertThat(getJson("/api/projects/" + projectId).get("runs")).hasSize(3);
    }

    @Test
    void unknownOrForeignRunIs404() throws Exception {
        String projectId = finishedProject("射击");
        long failed = finishedRun(projectId, "子弹快一点", null, RunStatus.FAILED);
        String other = store.createProject("other", "other").getId();
        retry(other, failed).andExpect(status().isNotFound()).andExpect(jsonPath("$.error").exists());
        retry("doesnotexist", failed).andExpect(status().isNotFound()).andExpect(jsonPath("$.error").exists());
        retry(projectId, 987654321L).andExpect(status().isNotFound()).andExpect(jsonPath("$.error").exists());
        assertThat(getJson("/api/projects/" + other).get("runs")).isEmpty();
    }
}
