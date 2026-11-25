package dev.playforge.orchestration;

import dev.playforge.common.CancellationToken;
import dev.playforge.config.PlayforgeProperties;
import dev.playforge.engine.EngineException;
import dev.playforge.orchestration.OrchestrationTestConfig.ScriptedPlaytester;
import dev.playforge.process.ExecResult;
import dev.playforge.run.Pipeline;
import dev.playforge.run.Run;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import dev.playforge.run.Step;
import dev.playforge.run.StepType;
import dev.playforge.sandbox.Sandbox;
import dev.playforge.sandbox.SandboxProvider;
import dev.playforge.sandbox.docker.TarSync;
import dev.playforge.workspace.GitWorkspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static dev.playforge.orchestration.ScriptedEngine.text;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * P12: a CODE or FIX step that fails (engine error, step timeout) still brings the code it wrote out of the sandbox,
 * uncommitted, and "接着写" writes on from it. Uses a sandbox with its own directory (like Docker): the local
 * sandbox works in the workspace itself, so it could not tell a synced file from one that never left the sandbox.
 */
@SpringBootTest(properties = {"playforge.engines.coder=scripted", "playforge.engines.reviewer=scripted",
        "playforge.orchestration.step-timeout=2s"})
@ActiveProfiles("test")
@Import({OrchestrationTestConfig.class, PartialCodeTest.CopyingSandboxConfig.class})
class PartialCodeTest {

    static volatile boolean failSyncOut;

    /** A sandbox in its own temporary directory, mirrored to and from the workspace like the Docker one. */
    @TestConfiguration
    static class CopyingSandboxConfig {
        @Bean
        @Primary
        SandboxProvider copyingSandboxProvider() {
            return projectId -> {
                Path dir;
                try {
                    dir = Files.createTempDirectory("playforge-sandbox-");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return new Sandbox() {
                    @Override public Path workdir() { return dir; }
                    @Override public void syncIn(Path hostDir) { mirror(hostDir, dir); }
                    @Override public void syncOut(Path hostDir) {
                        if (failSyncOut) throw new IllegalStateException("docker cp failed");
                        mirror(dir, hostDir);
                    }
                    @Override public ExecResult exec(List<String> cmd, String stdin, Duration timeout,
                                                     CancellationToken cancel, Consumer<String> out) {
                        throw new UnsupportedOperationException();
                    }
                    @Override public void exportDir(String rel, Path hostDir) {
                        throw new IllegalStateException("no such directory in sandbox: " + rel);
                    }
                    @Override public void close() { }
                };
            };
        }

        static void mirror(Path from, Path to) {
            ByteArrayOutputStream tar = new ByteArrayOutputStream();
            TarSync.pack(from, tar);
            TarSync.unpackMirror(new ByteArrayInputStream(tar.toByteArray()), to);
        }
    }

    @Autowired RunOrchestrator orchestrator;
    @Autowired RunStore store;
    @Autowired PlayforgeProperties props;
    @Autowired ScriptedEngine scriptedCoder;
    @Autowired ScriptedEngine scriptedReviewer;
    @Autowired ScriptedPlaytester playtester;

    @BeforeEach
    void reset() {
        scriptedCoder.reset();
        scriptedReviewer.reset();
        playtester.reset();
        failSyncOut = false;
    }

    Run execute(Run run) throws Exception {
        CompletableFuture.runAsync(() -> orchestrator.execute(run.getId(), new CancellationToken()))
                .get(20, TimeUnit.SECONDS);
        return store.getRun(run.getId());
    }

    Run newRun() {
        return store.createRun(store.createProject("t", "蛊途").getId(), "做一个 3D 体素蛊虫游戏");
    }

    Path workspace(Run run) {
        return props.workspaceDir().resolve(run.getProjectId());
    }

    List<StepType> stepTypes(Run run) {
        return store.listSteps(run.getId()).stream().map(Step::getType).toList();
    }

    /** Ignores interruption and its token for a while, like a CLI still busy when the step time runs out. */
    static void hang() {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (System.nanoTime() < until) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
                // deliberately ignored
            }
        }
    }

    @Test
    void codeThatTimesOutStillLeavesItsFilesInTheWorkspace() throws Exception {
        scriptedCoder.script.add((r, s, k, c) -> {
            Files.writeString(s.workdir().resolve("voxel-world.js"), "// most of a 3D game");
            hang();
            return text("too late");
        });
        Run run = execute(newRun());

        assertThat(run.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(run.getError()).contains("CODE step failed").contains("timed out");
        assertThat(workspace(run).resolve("voxel-world.js")).hasContent("// most of a 3D game");
        try (GitWorkspace git = GitWorkspace.openOrInit(workspace(run))) {
            assertThat(git.hasUncommittedChanges()).isTrue(); // kept, not committed
            assertThat(git.head()).isEmpty();
        }
    }

    @Test
    void codeEngineErrorStillLeavesItsFilesInTheWorkspace() throws Exception {
        scriptedCoder.script.add((r, s, k, c) -> {
            Files.writeString(s.workdir().resolve("partial.js"), "half a game");
            throw new EngineException("claude exited with code 1", false, null);
        });
        Run run = execute(newRun());

        assertThat(run.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(run.getError()).contains("claude exited with code 1");
        assertThat(workspace(run).resolve("partial.js")).hasContent("half a game");
    }

    @Test
    void failedFixStepLeavesWhatItWroteInTheWorkspace() throws Exception {
        scriptedReviewer.script.add((r, s, k, c) -> text(RunOrchestratorTest.BLOCKER));
        scriptedCoder.script.add((r, s, k, c) -> {
            Files.writeString(s.workdir().resolve("game.js"), "first version");
            return text("done");
        });
        scriptedCoder.script.add((r, s, k, c) -> {
            Files.writeString(s.workdir().resolve("game.js"), "half fixed");
            throw new EngineException("claude timed out", false, null);
        });
        Run run = execute(newRun());

        assertThat(run.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(stepTypes(run)).containsExactly(StepType.CODE, StepType.REVIEW, StepType.FIX);
        assertThat(workspace(run).resolve("game.js")).hasContent("half fixed");
    }

    @Test
    void aFailingSyncKeepsTheStepsOwnFailure() throws Exception {
        failSyncOut = true;
        scriptedCoder.script.add((r, s, k, c) -> {
            throw new EngineException("claude exited with code 1", false, null);
        });
        Run run = execute(newRun());

        assertThat(run.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(run.getError()).contains("claude exited with code 1").doesNotContain("docker cp");
        assertThat(store.listSteps(run.getId())).singleElement()
                .satisfies(s -> assertThat(s.getError()).isEqualTo("claude exited with code 1"));
    }

    @Test
    void cancelledCodeStepDoesNotSyncItsFiles() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        scriptedCoder.script.add((r, s, k, c) -> {
            Files.writeString(s.workdir().resolve("cancelled.js"), "x");
            started.countDown();
            CountDownLatch cancelled = new CountDownLatch(1);
            c.onCancel(cancelled::countDown);
            cancelled.await(10, TimeUnit.SECONDS);
            c.throwIfCancelled();
            return text("unreachable");
        });
        Run run = newRun();
        CancellationToken token = new CancellationToken();
        CompletableFuture<Void> f = CompletableFuture.runAsync(() -> orchestrator.execute(run.getId(), token));
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        token.cancel();
        f.get(10, TimeUnit.SECONDS);

        assertThat(store.getRun(run.getId()).getStatus()).isEqualTo(RunStatus.CANCELLED);
        assertThat(workspace(run).resolve("cancelled.js")).doesNotExist();
    }

    @Test
    void continueCodeRunWritesOnFromTheHalfWrittenCode() throws Exception {
        Run first = execute(newRun()); // committed baseline
        assertThat(first.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        Path ws = workspace(first);
        scriptedCoder.script.add((r, s, k, c) -> {
            Files.writeString(s.workdir().resolve("half.js"), "half a boss");
            throw new EngineException("claude timed out after 1200000 ms", false, null);
        });
        Run failed = execute(store.createRun(first.getProjectId(), "加个 Boss"));
        assertThat(failed.getStatus()).isEqualTo(RunStatus.FAILED);

        StringBuilder seen = new StringBuilder();
        scriptedCoder.script.add((r, s, k, c) -> {
            seen.append(Files.readString(s.workdir().resolve("half.js"))); // the coder starts from it
            Files.writeString(s.workdir().resolve("boss.js"), "the rest");
            return text("done");
        });
        Run continued = execute(store.createRun(first.getProjectId(), "加个 Boss", null, Pipeline.FULL, failed.getId(), true));

        assertThat(continued.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(continued.continuesCode()).isTrue();
        assertThat(seen).hasToString("half a boss");
        assertThat(stepTypes(continued)).containsExactly(StepType.CODE, StepType.REVIEW, StepType.PLAYTEST, StepType.COMMIT);
        assertThat(scriptedCoder.calls.getLast().prompt()).contains("加个 Boss").contains("half-finished")
                .contains("claude timed out after 1200000 ms");
        assertThat(scriptedReviewer.calls.getLast().prompt()).contains("half.js").contains("boss.js");
        assertThat(continued.getBaseCommit()).isEqualTo(first.getResultCommit());
        try (GitWorkspace git = GitWorkspace.openOrInit(ws)) {
            assertThat(git.hasUncommittedChanges()).isFalse();
            assertThat(git.head().orElseThrow()).isEqualTo(continued.getResultCommit());
        }
        assertThat(ws.resolve("half.js")).hasContent("half a boss");
        assertThat(ws.resolve("boss.js")).hasContent("the rest");
    }
}
