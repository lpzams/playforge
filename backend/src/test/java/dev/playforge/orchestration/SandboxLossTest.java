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
import dev.playforge.sandbox.docker.DockerUnavailableException;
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
import java.util.concurrent.atomic.AtomicInteger;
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
    /** Acquires after the first that fail as if Docker Desktop were still restarting. */
    static final AtomicInteger UNAVAILABLE = new AtomicInteger();
    /** Runs when the first sandbox is closed (after it died), before the run reacts to the loss. */
    static volatile Runnable onFirstClose;
    /** The orchestrator's configured Docker wait, before the tests shorten it. */
    static List<Duration> configuredWait;

    @TestConfiguration
    static class DyingSandboxConfig {
        @Bean
        @Primary
        SandboxProvider dyingSandboxProvider(LocalSandboxProvider local) {
            return projectId -> {
                if (!SANDBOXES.isEmpty() && UNAVAILABLE.getAndDecrement() > 0) {
                    LOG.add("unavailable");
                    throw new DockerUnavailableException("Docker is not available");
                }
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
                        Runnable hook = onFirstClose;
                        if (n == 1 && hook != null) hook.run();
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
        UNAVAILABLE.set(0);
        onFirstClose = null;
        if (configuredWait == null) configuredWait = orchestrator.dockerWait;
        orchestrator.dockerWait = List.of(Duration.ofMillis(10), Duration.ofMillis(20), Duration.ofMillis(30));
    }

    Run run() {
        return run(new CancellationToken());
    }

    Run run(CancellationToken token) {
        Run run = store.createRun(store.createProject("t", "p").getId(), "p");
        orchestrator.execute(run.getId(), token);
        return store.getRun(run.getId());
    }

    void coderKillsItsSandbox() {
        scriptedCoder.script.add((r, s, k, c) -> {
            SANDBOXES.getLast().set(false);
            throw new IllegalStateException("No such container");
        });
    }

    void assertNoStepLeftRunning(Run run) {
        assertThat(store.listSteps(run.getId())).extracting(s -> s.getStatus()).doesNotContain(StepStatus.RUNNING);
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
        assertNoStepLeftRunning(run);
    }

    @Test
    void theConfiguredDockerWaitAddsUpToAboutThreeMinutes() {
        Duration total = configuredWait.stream().reduce(Duration.ZERO, Duration::plus);
        assertThat(total).isBetween(Duration.ofMinutes(2), Duration.ofMinutes(4));
    }

    @Test
    void aReplacementWaitsForDockerToComeBack() {
        coderKillsItsSandbox();
        UNAVAILABLE.set(2); // Docker Desktop is still restarting for the first two attempts
        Run run = run();

        assertThat(run.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(LOG).containsSubsequence("acquire 1", "close 1", "unavailable", "unavailable", "acquire 2");
        assertThat(store.listSteps(run.getId())).filteredOn(s -> s.getType() == StepType.CODE)
                .extracting(s -> s.getStatus()).containsOnly(StepStatus.DONE);
        List<RunEvent> all = events.history(run.getId(), 0);
        assertThat(all).anyMatch(e -> e.type() == RunEventType.LOG
                && String.valueOf(e.payload().get("message")).contains("等待 Docker 恢复"));
        assertThat(all).filteredOn(e -> e.type() == RunEventType.STEP_STARTED)
                .anyMatch(e -> Boolean.TRUE.equals(e.payload().get("resume")));
    }

    @Test
    void dockerThatNeverComesBackFailsTheRunAndTheStep() {
        coderKillsItsSandbox();
        UNAVAILABLE.set(1000);
        Run run = run();

        assertThat(run.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(run.getError()).startsWith("sandbox lost");
        assertThat(SANDBOXES).hasSize(1);
        assertThat(LOG.stream().filter("unavailable"::equals)).hasSize(orchestrator.dockerWait.size() + 1);
        assertNoStepLeftRunning(run);
        assertThat(events.history(run.getId(), 0)).anyMatch(e -> e.type() == RunEventType.STEP_FINISHED
                && "FAILED".equals(String.valueOf(e.payload().get("status"))));
    }

    @Test
    void aShutdownThatKillsTheSandboxLeavesTheRunForRecovery() {
        CancellationToken token = new CancellationToken();
        coderKillsItsSandbox();
        onFirstClose = token::shutdown; // the process is stopping: it killed the containers
        Run run = run(token);

        assertThat(run.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(SANDBOXES).hasSize(1);
        assertThat(store.listSteps(run.getId())).filteredOn(s -> s.getType() == StepType.CODE)
                .extracting(s -> s.getStatus()).containsOnly(StepStatus.RUNNING);
    }

    @Test
    void aUserCancelDuringASandboxLossCancelsTheRun() {
        CancellationToken token = new CancellationToken();
        coderKillsItsSandbox();
        onFirstClose = token::cancel;
        Run run = run(token);

        assertThat(run.getStatus()).isEqualTo(RunStatus.CANCELLED);
        assertThat(SANDBOXES).hasSize(1);
        assertNoStepLeftRunning(run);
    }

    @Test
    void aUserCancelWhileWaitingForDockerCancelsTheRun() {
        CancellationToken token = new CancellationToken();
        coderKillsItsSandbox();
        UNAVAILABLE.set(1000);
        orchestrator.dockerWait = List.of(Duration.ofSeconds(30));
        // Cancel shortly after the first failed attempt, while the run waits before the next one.
        Thread.ofVirtual().start(() -> {
            try {
                for (int i = 0; i < 200 && !LOG.contains("unavailable"); i++) Thread.sleep(10);
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
                // cancel anyway
            }
            token.cancel();
        });
        long t0 = System.nanoTime();
        Run run = run(token);

        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(10));
        assertThat(run.getStatus()).isEqualTo(RunStatus.CANCELLED);
        assertNoStepLeftRunning(run);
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
