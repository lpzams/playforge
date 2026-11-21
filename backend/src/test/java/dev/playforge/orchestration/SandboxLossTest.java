package dev.playforge.orchestration;

import dev.playforge.common.CancellationToken;
import dev.playforge.event.RunEvent;
import dev.playforge.event.RunEventPublisher;
import dev.playforge.event.RunEventType;
import dev.playforge.orchestration.OrchestrationTestConfig.ScriptedPlaytester;
import dev.playforge.process.ExecResult;
import dev.playforge.run.Run;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import dev.playforge.run.StepStatus;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static dev.playforge.orchestration.ScriptedEngine.text;
import static org.assertj.core.api.Assertions.assertThat;

/** A sandbox container that dies mid-run (e.g. Docker Desktop restarts) is replaced and the run resumes. */
@SpringBootTest(properties = {"playforge.engines.coder=scripted", "playforge.engines.reviewer=scripted"})
@ActiveProfiles("test")
@Import({OrchestrationTestConfig.class, SandboxLossTest.DyingSandboxConfig.class})
class SandboxLossTest {

    /** One flag per sandbox handed out; a test kills one by setting it to false. */
    static final List<AtomicBoolean> SANDBOXES = new CopyOnWriteArrayList<>();
    static final List<String> LOG = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class DyingSandboxConfig {
        @Bean
        @Primary
        SandboxProvider dyingSandboxProvider(LocalSandboxProvider local) {
            return projectId -> {
                Sandbox inner = local.acquire(projectId);
                AtomicBoolean alive = new AtomicBoolean(true);
                SANDBOXES.add(alive);
                int n = SANDBOXES.size();
                LOG.add("acquire " + n);
                return new Sandbox() {
                    @Override public Path workdir() { return inner.workdir(); }
                    @Override public void syncIn(Path hostDir) {
                        if (!alive.get()) throw new IllegalStateException("No such container");
                        inner.syncIn(hostDir);
                    }
                    @Override public void syncOut(Path hostDir) { inner.syncOut(hostDir); }
                    @Override public ExecResult exec(List<String> cmd, String stdin, Duration timeout,
                                                     CancellationToken cancel, Consumer<String> out) {
                        return inner.exec(cmd, stdin, timeout, cancel, out);
                    }
                    @Override public void exportDir(String rel, Path hostDir) { inner.exportDir(rel, hostDir); }
                    @Override public boolean alive() { return alive.get(); }
                    @Override public void close() {
                        LOG.add("close " + n);
                        inner.close();
                    }
                };
            };
        }
    }

    @Autowired RunOrchestrator orchestrator;
    @Autowired RunStore store;
    @Autowired RunEventPublisher events;
    @Autowired ScriptedEngine scriptedCoder;
    @Autowired ScriptedEngine scriptedReviewer;
    @Autowired ScriptedPlaytester playtester;

    @BeforeEach
    void reset() {
        scriptedCoder.reset();
        scriptedReviewer.reset();
        playtester.reset();
        SANDBOXES.clear();
        LOG.clear();
    }

    Run run() {
        Run run = store.createRun(store.createProject("t", "p").getId(), "p");
        orchestrator.execute(run.getId(), new CancellationToken());
        return store.getRun(run.getId());
    }

    @Test
    void aSandboxThatDiesMidStepIsReplacedAndTheStepRunsAgain() {
        // The container dies while the coder works: the CLI call fails because the container is gone.
        scriptedCoder.script.add((r, s, k, c) -> {
            SANDBOXES.getFirst().set(false);
            throw new IllegalStateException("Error response from daemon: No such exec instance");
        });
        Run run = run();

        assertThat(run.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(LOG).containsSubsequence("acquire 1", "close 1", "acquire 2");
        assertThat(store.listSteps(run.getId())).filteredOn(s -> s.getType() == StepType.CODE)
                .extracting(s -> s.getStatus()).containsOnly(StepStatus.DONE);
        List<RunEvent> all = events.history(run.getId(), 0);
        assertThat(all).anyMatch(e -> e.type() == RunEventType.LOG
                && String.valueOf(e.payload().get("message")).contains("沙箱容器意外退出"));
        assertThat(all).filteredOn(e -> e.type() == RunEventType.STEP_STARTED)
                .anyMatch(e -> Boolean.TRUE.equals(e.payload().get("resume")));
    }

    @Test
    void sandboxesThatKeepDyingEndTheRunWithAClearReason() {
        for (int i = 0; i < 5; i++) {
            scriptedCoder.script.add((r, s, k, c) -> {
                SANDBOXES.getLast().set(false);
                throw new IllegalStateException("No such container");
            });
        }
        Run run = run();

        assertThat(run.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(run.getError()).startsWith("sandbox lost");
        assertThat(SANDBOXES).hasSize(1 + RunOrchestrator.MAX_SANDBOX_REPLACEMENTS);
    }

    @Test
    void aStepThatFailsInALiveSandboxStillFailsAsBefore() {
        scriptedCoder.script.add((r, s, k, c) -> {
            throw new IllegalStateException("the coder broke");
        });
        Run run = run();

        assertThat(run.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(run.getError()).contains("CODE step failed");
        assertThat(SANDBOXES).hasSize(1);
    }
}
