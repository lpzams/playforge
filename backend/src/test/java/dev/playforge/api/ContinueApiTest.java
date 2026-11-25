package dev.playforge.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.playforge.config.PlayforgeProperties;
import dev.playforge.run.Markup;
import dev.playforge.run.MarkupImages;
import dev.playforge.run.Pipeline;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import dev.playforge.run.Step;
import dev.playforge.run.StepTrigger;
import dev.playforge.run.StepType;
import dev.playforge.workspace.GitWorkspace;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** P11: "接着修" continues a failed run with the code it left in the workspace, starting at the review. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ContinueApiTest {

    static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0, 0, 13, 7};

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired RunStore store;
    @Autowired MarkupImages images;
    @Autowired PlayforgeProperties props;

    JsonNode getJson(String url) throws Exception {
        return json.readTree(mvc.perform(get(url)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    void awaitFinished(long runId) {
        await().atMost(Duration.ofSeconds(20)).until(() -> !List.of("QUEUED", "RUNNING")
                .contains(getJson("/api/runs/" + runId).get("status").asText()));
    }

    String finishedProject(String prompt, String pipeline) throws Exception {
        String body = mvc.perform(post("/api/projects").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("prompt", prompt, "pipeline", pipeline))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        awaitFinished(json.readTree(body).get("runId").asLong());
        return json.readTree(body).get("projectId").asText();
    }

    String finishedProject(String prompt) throws Exception {
        return finishedProject(prompt, "FULL");
    }

    Path workspace(String projectId) {
        return props.workspaceDir().resolve(projectId);
    }

    /** A finished, never-submitted run; with {@code coded} its CODE step is DONE (and a REVIEW step failed after it). */
    long finishedRun(String projectId, String instruction, Markup markup, RunStatus status, boolean coded, Pipeline pipeline) {
        long id = store.createRun(projectId, instruction, markup, pipeline).getId();
        Step code = store.startStep(id, StepType.CODE, 0, StepTrigger.NONE);
        if (coded) {
            store.completeStep(code.getId(), null, "{\"finalText\":\"done\"}");
            Step review = store.startStep(id, StepType.REVIEW, 0, StepTrigger.NONE);
            store.failStep(review.getId(), "usage limit reached");
        } else {
            store.failStep(code.getId(), "claude timed out after 1200000 ms");
        }
        String error = coded ? "REVIEW step failed" : "CODE step failed: claude timed out after 1200000 ms";
        store.finishRun(id, status, status == RunStatus.FAILED ? error : null, null);
        return id;
    }

    long failedRun(String projectId, String instruction) {
        return finishedRun(projectId, instruction, null, RunStatus.FAILED, true, Pipeline.FULL);
    }

    /** What the failed run's coder left behind: uncommitted code in the workspace. */
    void leaveCode(String projectId, String file) throws Exception {
        Files.writeString(workspace(projectId).resolve(file), "// written by the failed run\n");
    }

    ResultActions continueRun(String projectId, long runId) throws Exception {
        return mvc.perform(post("/api/projects/" + projectId + "/runs/" + runId + "/continue"));
    }

    void conflict(String projectId, long runId, String error, int runsAfter) throws Exception {
        continueRun(projectId, runId).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value(error));
        assertThat(getJson("/api/projects/" + projectId).get("runs")).hasSize(runsAfter);
    }

    @Test
    void continuingKeepsTheCodeSkipsCodeAndCommits() throws Exception {
        String projectId = finishedProject("接金币");
        long failed = failedRun(projectId, "篮子大一点");
        leaveCode(projectId, "kept.js");

        String body = continueRun(projectId, failed).andExpect(status().isCreated())
                .andExpect(jsonPath("$.projectId").value(projectId))
                .andReturn().getResponse().getContentAsString();
        long run = json.readTree(body).get("runId").asLong();
        assertThat(run).isGreaterThan(failed);
        JsonNode v = getJson("/api/runs/" + run);
        assertThat(v.get("instruction").asText()).isEqualTo("篮子大一点");
        assertThat(v.get("kind").asText()).isEqualTo("GENERATE");
        assertThat(v.get("continueOf").asLong()).isEqualTo(failed);

        await().atMost(Duration.ofSeconds(20))
                .until(() -> getJson("/api/runs/" + run).get("status").asText().equals("SUCCEEDED"));
        List<String> types = new ArrayList<>();
        getJson("/api/runs/" + run).get("steps").forEach(s -> types.add(s.get("type").asText()));
        assertThat(types).containsExactly("REVIEW", "PLAYTEST", "COMMIT");
        assertThat(workspace(projectId).resolve("kept.js")).exists();
        try (GitWorkspace git = GitWorkspace.openOrInit(workspace(projectId))) {
            assertThat(git.hasUncommittedChanges()).isFalse(); // the kept code went into the new version's commit
        }
        assertThat(getJson("/api/runs/" + failed).get("status").asText()).isEqualTo("FAILED");
        assertThat(getJson("/api/runs/" + failed).get("continueOf").isNull()).isTrue();
    }

    @Test
    void continuingACancelledRunCopiesTheMarkup() throws Exception {
        String projectId = finishedProject("打砖块");
        Markup markup = new Markup(new Markup.Canvas(480, 320), List.of(new Markup.Box(0.1, 0.2, 0.4, 0.3)));
        long cancelled = finishedRun(projectId, "框 1 换颜色", markup, RunStatus.CANCELLED, true, Pipeline.FULL);
        images.save(cancelled, PNG);
        leaveCode(projectId, "bricks.js");

        String body = continueRun(projectId, cancelled).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long run = json.readTree(body).get("runId").asLong();
        assertThat(getJson("/api/runs/" + run).at("/markup/boxes/0/w").asDouble()).isEqualTo(0.4);
        mvc.perform(get("/api/runs/" + run + "/markup.png"))
                .andExpect(status().isOk()).andExpect(content().bytes(PNG));
        awaitFinished(run);
    }

    @Test
    void continuingAContinuedRunIsAllowed() throws Exception {
        // A continued run has no CODE step of its own: its code is the one it carried over.
        String projectId = finishedProject("跑酷");
        long first = failedRun(projectId, "跳高一点");
        long second = store.createRun(projectId, "跳高一点", null, Pipeline.FULL, first).getId();
        store.failStep(store.startStep(second, StepType.REVIEW, 0, StepTrigger.NONE).getId(), "usage limit reached");
        store.finishRun(second, RunStatus.FAILED, "REVIEW step failed", null);
        leaveCode(projectId, "jump.js");

        String body = continueRun(projectId, second).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        awaitFinished(json.readTree(body).get("runId").asLong());
    }

    @Test
    void succeededRunIs409() throws Exception {
        String projectId = finishedProject("贪吃蛇");
        long first = getJson("/api/projects/" + projectId).get("runs").get(0).get("id").asLong();
        leaveCode(projectId, "snake.js");
        conflict(projectId, first, "只有失败或取消的版本可以接着修", 1);
    }

    @Test
    void notTheLatestRunIs409() throws Exception {
        String projectId = finishedProject("射击");
        long failed = failedRun(projectId, "子弹快一点");
        failedRun(projectId, "子弹再快一点");
        leaveCode(projectId, "shoot.js");
        conflict(projectId, failed, "只有最新一版可以接着修：之后已经有别的版本，工作区里不是它的代码了", 3);
    }

    @Test
    void codeNotFinishedWithLeftCodeContinuesWritingIt() throws Exception {
        String projectId = finishedProject("消消乐");
        long failed = finishedRun(projectId, "多一种颜色", null, RunStatus.FAILED, false, Pipeline.FULL);
        leaveCode(projectId, "half.js");

        String body = continueRun(projectId, failed).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long run = json.readTree(body).get("runId").asLong();
        JsonNode v = getJson("/api/runs/" + run);
        assertThat(v.get("continueOf").asLong()).isEqualTo(failed);
        assertThat(v.get("continueCode").asBoolean()).isTrue();
        assertThat(getJson("/api/runs/" + failed).get("continueCode").asBoolean()).isFalse();

        await().atMost(Duration.ofSeconds(20))
                .until(() -> getJson("/api/runs/" + run).get("status").asText().equals("SUCCEEDED"));
        List<String> types = new ArrayList<>();
        getJson("/api/runs/" + run).get("steps").forEach(s -> types.add(s.get("type").asText()));
        assertThat(types).containsExactly("CODE", "REVIEW", "PLAYTEST", "COMMIT");
        assertThat(workspace(projectId).resolve("half.js")).exists(); // kept, not thrown away
    }

    @Test
    void codeNotFinishedWithoutLeftCodeIs409() throws Exception {
        String projectId = finishedProject("消消乐");
        long failed = finishedRun(projectId, "多一种颜色", null, RunStatus.FAILED, false, Pipeline.FULL);
        conflict(projectId, failed, "这一版的代码没写完，也没留下任何代码，没法接着写，可以重试", 2);
    }

    @Test
    void continueCodeRunWhoseCodeFailedAgainContinuesWritingAgain() throws Exception {
        String projectId = finishedProject("塔防");
        long first = finishedRun(projectId, "加一种塔", null, RunStatus.FAILED, false, Pipeline.FULL);
        long second = store.createRun(projectId, "加一种塔", null, Pipeline.FULL, first, true).getId();
        store.failStep(store.startStep(second, StepType.CODE, 0, StepTrigger.NONE).getId(), "claude timed out");
        store.finishRun(second, RunStatus.FAILED, "CODE step failed: claude timed out", null);
        leaveCode(projectId, "tower.js");

        String body = continueRun(projectId, second).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long run = json.readTree(body).get("runId").asLong();
        assertThat(getJson("/api/runs/" + run).get("continueCode").asBoolean()).isTrue();
        awaitFinished(run);
    }

    @Test
    void nothingUncommittedIs409() throws Exception {
        String projectId = finishedProject("俄罗斯方块");
        long failed = failedRun(projectId, "下落快一点");
        conflict(projectId, failed, "工作区里没有这一版留下的改动，没东西可接着修，可以重试", 2);
    }

    @Test
    void activeRunIs409() throws Exception {
        String projectId = finishedProject("跳跃");
        long failed = failedRun(projectId, "跳高一点");
        leaveCode(projectId, "jump.js");
        store.createRun(projectId, "queued, never submitted");
        conflict(projectId, failed, "正在生成新版本，完成后再试", 3);
    }

    @Test
    void singlePipelineIs409() throws Exception {
        String projectId = finishedProject("对照组", "SINGLE");
        long failed = finishedRun(projectId, "再来", null, RunStatus.FAILED, true, Pipeline.SINGLE);
        leaveCode(projectId, "single.js");
        conflict(projectId, failed, "单 Agent 对照组的版本不能接着修，可以重试", 2);
    }

    @Test
    void unknownOrForeignRunIs404() throws Exception {
        String projectId = finishedProject("赛车");
        long failed = failedRun(projectId, "快一点");
        String other = store.createProject("other", "other").getId();
        continueRun(other, failed).andExpect(status().isNotFound());
        continueRun("doesnotexist", failed).andExpect(status().isNotFound());
        continueRun(projectId, 987654321L).andExpect(status().isNotFound());
        assertThat(getJson("/api/projects/" + other).get("runs")).isEmpty();
    }
}
