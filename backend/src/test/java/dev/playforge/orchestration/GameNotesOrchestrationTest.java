package dev.playforge.orchestration;

import dev.playforge.common.CancellationToken;
import dev.playforge.config.PlayforgeProperties;
import dev.playforge.event.RunEvent;
import dev.playforge.event.RunEventPublisher;
import dev.playforge.event.RunEventType;
import dev.playforge.orchestration.OrchestrationTestConfig.ScriptedPlaytester;
import dev.playforge.playtest.AiPlayResult;
import dev.playforge.run.Run;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static dev.playforge.orchestration.ScriptedEngine.text;
import static org.assertj.core.api.Assertions.assertThat;

/** GAME.md: written by the platform at every commit, read by the agents, reverted when the coder edits it. */
@SpringBootTest(properties = {"playforge.engines.coder=scripted", "playforge.engines.reviewer=scripted"})
@ActiveProfiles("test")
@Import(OrchestrationTestConfig.class)
class GameNotesOrchestrationTest {

    @Autowired RunOrchestrator orchestrator;
    @Autowired RunStore store;
    @Autowired RunEventPublisher events;
    @Autowired PlayforgeProperties props;
    @Autowired ScriptedEngine scriptedCoder;
    @Autowired ScriptedEngine scriptedReviewer;
    @Autowired ScriptedEngine scriptedPlayer;
    @Autowired ScriptedEngine scriptedJudge;
    @Autowired ScriptedPlaytester playtester;

    @BeforeEach
    void reset() {
        scriptedCoder.reset();
        scriptedReviewer.reset();
        scriptedPlayer.reset();
        scriptedJudge.reset();
        playtester.reset();
        playtester.aiPlay = true;
    }

    Run execute(Run run) {
        orchestrator.execute(run.getId(), new CancellationToken());
        return store.getRun(run.getId());
    }

    /** GAME.md as committed in the run's result commit. */
    String committedNotes(Run run) throws Exception {
        try (Git git = Git.open(props.workspaceDir().resolve(run.getProjectId()).toFile())) {
            Repository repo = git.getRepository();
            try (TreeWalk walk = TreeWalk.forPath(repo, GameNotes.FILE, repo.resolve(run.getResultCommit() + "^{tree}"))) {
                assertThat(walk).as("GAME.md in the commit").isNotNull();
                return new String(repo.open(walk.getObjectId(0)).getBytes(), StandardCharsets.UTF_8);
            }
        }
    }

    @Test
    void everyVersionsCommitCarriesTheRecordUpToIt() throws Exception {
        Run first = execute(store.createRun(store.createProject("t", "接金币").getId(), "接金币：左右移动篮子接住金币"));
        assertThat(first.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(committedNotes(first)).contains("## 第 1 版", "> 接金币：左右移动篮子接住金币", "- coins can be caught")
                .doesNotContain("第 2 版");

        playtester.plays.add(new AiPlayResult(true, null, List.of(new AiPlayResult.Assertion("炸弹落地会爆炸", true)),
                List.of(), List.of(), 10));
        scriptedReviewer.script.add((req, sb, sink, c) ->
                text("{\"issues\":[{\"severity\":\"SUGGESTION\",\"file\":\"src/bomb.js\",\"message\":\"爆炸加震屏\"}]}"));
        Run second = execute(store.createRun(first.getProjectId(), "加炸弹，接到扣一条命"));

        assertThat(second.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(committedNotes(second)).contains("## 第 1 版", "- coins can be caught", "## 第 2 版", "> 加炸弹，接到扣一条命",
                "- 炸弹落地会爆炸", "- [建议] src/bomb.js 爆炸加震屏");
        // the second version's agents worked on a tree that had the first version's record
        assertThat(scriptedCoder.calls.getLast().prompt()).contains("If GAME.md exists, read it first");
        assertThat(scriptedPlayer.calls.getLast().prompt()).contains("GAME.md");
        assertThat(scriptedReviewer.calls.getLast().prompt()).contains("GAME.md");
    }

    @Test
    void theCodersEditOfTheRecordIsRevertedBeforeTheReview() throws Exception {
        Run first = execute(store.createRun(store.createProject("t", "接金币").getId(), "接金币"));
        Path dir = props.workspaceDir().resolve(first.getProjectId());
        String committed = Files.readString(dir.resolve(GameNotes.FILE));

        scriptedCoder.script.add((req, sb, sink, c) -> {
            Files.writeString(sb.workdir().resolve(GameNotes.FILE), "# 需求记录\n\n(删掉了难做的需求)\n");
            Files.writeString(sb.workdir().resolve("bomb.js"), "// bomb");
            return text("done");
        });
        Run second = execute(store.createRun(first.getProjectId(), "加炸弹"));

        assertThat(second.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        String reviewed = scriptedReviewer.calls.getLast().prompt();
        assertThat(reviewed).contains("bomb.js").doesNotContain("删掉了难做的需求");
        assertThat(events.history(second.getId(), 0)).map(RunEvent::type).contains(RunEventType.LOG);
        assertThat(events.history(second.getId(), 0).toString()).contains("已还原");
        assertThat(committedNotes(second)).startsWith(committed.substring(0, committed.indexOf("## 第 1 版")))
                .contains("> 接金币", "## 第 2 版", "> 加炸弹").doesNotContain("删掉了难做的需求");
    }
}
