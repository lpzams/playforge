package dev.playforge.orchestration;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.playforge.run.Run;
import dev.playforge.run.RunKind;
import dev.playforge.run.RunStatus;
import dev.playforge.run.Step;
import dev.playforge.run.StepStatus;
import dev.playforge.run.StepType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GameNotesTest {

    final ObjectMapper json = new ObjectMapper();
    final List<Run> runs = new ArrayList<>();
    final Map<Long, List<Step>> steps = new HashMap<>();

    Run run(String instruction, RunStatus status) {
        Run r = new Run();
        r.setId((long) runs.size() + 100);
        r.setInstruction(instruction);
        r.setStatus(status);
        r.setKind(RunKind.GENERATE);
        runs.add(r);
        steps.put(r.getId(), new ArrayList<>());
        return r;
    }

    Run restore(Run to) {
        Run r = run("回到第 x 版", RunStatus.SUCCEEDED);
        r.setKind(RunKind.RESTORE);
        r.setRestoredFrom(to.getId());
        return r;
    }

    void step(Run r, StepType type, String output) {
        Step s = new Step();
        s.setType(type);
        s.setStatus(StepStatus.DONE);
        s.setOutputJson(output);
        steps.get(r.getId()).add(s);
    }

    static String played(String... passedThenFailed) {
        StringBuilder a = new StringBuilder();
        for (int i = 0; i < passedThenFailed.length; i++) {
            if (i > 0) a.append(',');
            boolean passed = !passedThenFailed[i].startsWith("!");
            a.append("{\"message\":\"").append(passedThenFailed[i].replace("!", "")).append("\",\"passed\":").append(passed).append('}');
        }
        return "{\"passed\":true,\"failures\":[],\"details\":{\"aiPlay\":{\"assertions\":[" + a + "]}}}";
    }

    String build(Run current) {
        return GameNotes.build(runs, current, steps::get, json);
    }

    @Test
    void listsEveryVersionsRequestAndWhatItsPlaytestVerified() {
        Run v1 = run("躲陨石", RunStatus.SUCCEEDED);
        step(v1, StepType.PLAYTEST, played("按 ← 键飞船向左移动", "!撞到陨石后游戏结束"));
        Run v2 = run("加一个护盾道具\n持续 5 秒", RunStatus.RUNNING);
        step(v2, StepType.PLAYTEST, played("吃到护盾后撞陨石不死"));

        String md = build(v2);

        assertThat(md).contains("## 第 1 版", "> 躲陨石", "- 按 ← 键飞船向左移动", "## 第 2 版",
                "> 加一个护盾道具\n> 持续 5 秒", "- 吃到护盾后撞陨石不死");
        assertThat(md).doesNotContain("撞到陨石后游戏结束"); // failed assertions are not "verified"
        assertThat(md.indexOf("第 1 版")).isLessThan(md.indexOf("第 2 版"));
    }

    @Test
    void failedVersionsAreLeftOutButKeepTheirNumber() {
        run("躲陨石", RunStatus.SUCCEEDED);
        run("加商店", RunStatus.FAILED);
        Run v3 = run("加音效", RunStatus.RUNNING);

        String md = build(v3);

        assertThat(md).contains("## 第 1 版", "## 第 3 版", "> 加音效").doesNotContain("加商店", "## 第 2 版");
    }

    @Test
    void aRestoreUndoesTheVersionsAfterTheOneItPutBack() {
        Run v1 = run("躲陨石", RunStatus.SUCCEEDED);
        run("加护盾", RunStatus.SUCCEEDED);
        run("改成横版", RunStatus.SUCCEEDED);
        restore(v1); // 第 4 版：回到第 1 版
        Run v5 = run("加音效", RunStatus.RUNNING);

        String md = build(v5);

        assertThat(md).contains("> 躲陨石", "## 第 4 版：回到第 1 版", "> 加音效").doesNotContain("加护盾", "改成横版");
    }

    @Test
    void restoringALaterVersionBringsItsRequestsBack() {
        Run v1 = run("躲陨石", RunStatus.SUCCEEDED);
        Run v2 = run("加护盾", RunStatus.SUCCEEDED);
        restore(v1);
        restore(v2); // 第 4 版：回到第 2 版
        Run v5 = run("加音效", RunStatus.RUNNING);

        assertThat(build(v5)).contains("> 躲陨石", "> 加护盾", "## 第 4 版：回到第 2 版", "> 加音效");
    }

    @Test
    void theCurrentVersionsLastReviewIsWhatIsStillOpen() {
        Run v1 = run("躲陨石", RunStatus.SUCCEEDED);
        step(v1, StepType.REVIEW, "{\"parsed\":true,\"issues\":[{\"severity\":\"SUGGESTION\",\"file\":\"a.js\",\"message\":\"old\"}]}");
        Run v2 = run("加护盾", RunStatus.RUNNING);
        step(v2, StepType.REVIEW, "{\"parsed\":true,\"issues\":[{\"severity\":\"BLOCKER\",\"file\":\"x.js\",\"message\":\"fixed later\"}]}");
        step(v2, StepType.REVIEW, "{\"parsed\":true,\"issues\":[{\"severity\":\"BLOCKER\",\"file\":\"src/shield.js\",\"line\":12,"
                + "\"message\":\"护盾结束后无敌状态没清掉\"},{\"severity\":\"SUGGESTION\",\"message\":\"加个护盾音效\"}]}");

        String md = build(v2);

        assertThat(md).contains("## 最新一版遗留的问题", "- [必须修改，未修完] src/shield.js:12 护盾结束后无敌状态没清掉",
                "- [建议] 加个护盾音效").doesNotContain("old", "fixed later");
    }

    @Test
    void nothingOpenMeansNoSection() {
        Run v1 = run("躲陨石", RunStatus.RUNNING);
        step(v1, StepType.REVIEW, "{\"parsed\":true,\"issues\":[]}");
        assertThat(build(v1)).doesNotContain("遗留");
    }

    @Test
    void unreadableOutputsAreSkipped() {
        Run v1 = run("躲陨石", RunStatus.RUNNING);
        step(v1, StepType.PLAYTEST, "not json");
        step(v1, StepType.REVIEW, "{");
        assertThat(build(v1)).contains("> 躲陨石").doesNotContain("试玩验证过", "遗留");
    }
}
