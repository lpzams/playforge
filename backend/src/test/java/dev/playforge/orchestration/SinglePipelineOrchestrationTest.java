package dev.playforge.orchestration;

import dev.playforge.common.CancellationToken;
import dev.playforge.config.PlayforgeProperties;
import dev.playforge.engine.EngineException;
import dev.playforge.event.RunEvent;
import dev.playforge.event.RunEventPublisher;
import dev.playforge.event.RunEventType;
import dev.playforge.orchestration.OrchestrationTestConfig.ScriptedPlaytester;
import dev.playforge.playtest.PlaytestReport;
import dev.playforge.process.ExecResult;
import dev.playforge.run.Pipeline;
import dev.playforge.run.Run;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import dev.playforge.run.Step;
import dev.playforge.run.StepType;
import dev.playforge.sandbox.Sandbox;
import dev.playforge.sandbox.SandboxProvider;
import dev.playforge.sandbox.local.LocalSandboxProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static dev.playforge.orchestration.OrchestrationTestConfig.ScriptedPlaytester.failingPlay;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The SINGLE pipeline (control group): CODE -> PLAYTEST (report only) -> COMMIT. No review, no fix; whatever the
 * checks say, the build is committed and exported, because that is what a lone agent would hand over.
 */
@SpringBootTest(properties = {"playforge.engines.coder=scripted", "playforge.engines.reviewer=scripted"})
@ActiveProfiles("test")
@Import({OrchestrationTestConfig.class, SinglePipelineOrchestrationTest.RecordingSandboxConfig.class})
class SinglePipelineOrchestrationTest {

    static final List<String> EXPORTS = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class RecordingSandboxConfig {
        @Bean
        @Primary
        SandboxProvider singlePipelineSandboxProvider(LocalSandboxProvider local) {
            return projectId -> {
                Sandbox inner = local.acquire(projectId);
                return new Sandbox() {
                    @Override public Path workdir() { return inner.workdir(); }
                    @Override public void syncIn(Path hostDir) { }
                    @Override public void syncOut(Path hostDir) { inner.syncOut(hostDir); }
                    @Override public ExecResult exec(List<String> c, String s, Duration t, CancellationToken k, Consumer<String> o) {
                        throw new UnsupportedOperationException();
                    }
                    @Override public void exportDir(String rel, Path hostDir) { EXPORTS.add(rel + " -> " + hostDir); }
                    @Override public void close() { inner.close(); }
                };
            };
        }
    }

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
        EXPORTS.clear();
    }

    Run run() {
        Run run = store.createRun(store.createProject("t", "接金币").getId(), "接金币", null, Pipeline.SINGLE);
        orchestrator.execute(run.getId(), new CancellationToken());
        return store.getRun(run.getId());
    }

    List<StepType> stepTypes(Run run) {
        return store.listSteps(run.getId()).stream().map(Step::getType).toList();
    }

    List<RunEvent> events(Run run, RunEventType type) {
        return events.history(run.getId(), 0).stream().filter(e -> e.type() == type).toList();
    }

    void assertDelivered(Run run) {
        assertThat(run.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.getError()).isNull();
        assertThat(run.getResultCommit()).matches("[0-9a-f]{40}");
        assertThat(stepTypes(run)).containsExactly(StepType.CODE, StepType.PLAYTEST, StepType.COMMIT);
        assertThat(scriptedReviewer.calls).isEmpty();
        assertThat(scriptedCoder.calls).hasSize(1);
        assertThat(EXPORTS).containsExactly("dist -> " + props.previewDir().resolve(run.getProjectId()));
        assertThat(events(run, RunEventType.RUN_FINISHED).getLast().payload().get("status").toString()).isEqualTo("SUCCEEDED");
    }

    @Test
    void passingGameIsDeliveredWithoutReview() {
        Run run = run();

        assertDelivered(run);
        assertThat(store.getRun(run.getId()).getPipeline()).isEqualTo(Pipeline.SINGLE);
        assertThat(events(run, RunEventType.PLAYTEST_RESULT).getLast().payload()).containsEntry("passed", true);
        assertThat(scriptedJudge.calls).hasSize(1);
    }

    @Test
    void failingHardChecksAreRecordedButStillCommittedAndExported() {
        playtester.script.add(new PlaytestReport(false, List.of("no canvas"), Map.of()));
        Run run = run();

        assertDelivered(run);
        Step playtest = store.listSteps(run.getId()).get(1);
        assertThat(playtest.getOk()).isFalse();
        assertThat(playtest.getOutputJson()).contains("no canvas");
        RunEvent result = events(run, RunEventType.PLAYTEST_RESULT).getLast();
        assertThat(result.payload()).containsEntry("passed", false);
        assertThat(result.payload().get("failures").toString()).contains("no canvas");
        assertThat(playtester.calls).hasValue(1);
        assertThat(playtester.playedScripts).isEmpty(); // same as FULL: no AI play on a game failing hard checks
    }

    @Test
    void failingAiPlayIsRecordedNotWaivedAndTheGameIsStillJudged() {
        playtester.plays.add(failingPlay("coins should be catchable"));
        Run run = run();

        assertDelivered(run);
        RunEvent result = events(run, RunEventType.PLAYTEST_RESULT).getLast();
        assertThat(result.payload()).containsEntry("passed", false);
        assertThat(result.payload().get("failures").toString()).contains("ai-play: coins should be catchable");
        @SuppressWarnings("unchecked")
        Map<String, Object> ai = (Map<String, Object>) result.payload().get("aiPlay");
        assertThat(ai).containsEntry("waived", false);
        assertThat(scriptedJudge.calls).hasSize(1);
        assertThat(events(run, RunEventType.FUN_SCORE)).hasSize(1);
    }

    @Test
    void failedCodeStepFailsTheRun() {
        scriptedCoder.script.add((r, s, k, c) -> { throw new EngineException("coder crashed", false, null); });
        Run run = run();

        assertThat(run.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(stepTypes(run)).containsExactly(StepType.CODE);
        assertThat(EXPORTS).isEmpty();
    }
}
