package dev.playforge.orchestration;

import dev.playforge.common.CancellationToken;
import dev.playforge.config.PlayforgeProperties;
import dev.playforge.orchestration.OrchestrationTestConfig.ScriptedPlaytester;
import dev.playforge.playtest.PlaytestReport;
import dev.playforge.process.ExecResult;
import dev.playforge.run.PreviewArchive;
import dev.playforge.run.Run;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/** Every successful run leaves a copy of its build next to the preview root, so it can be restored later. */
@SpringBootTest(properties = {"playforge.engines.coder=scripted", "playforge.engines.reviewer=scripted"})
@ActiveProfiles("test")
@Import({OrchestrationTestConfig.class, PreviewArchiveTest.BuildingSandboxConfig.class})
class PreviewArchiveTest {

    static volatile String build = "v1";
    static volatile boolean failExport;

    @TestConfiguration
    static class BuildingSandboxConfig {
        @Bean
        @Primary
        SandboxProvider buildingSandboxProvider(LocalSandboxProvider local) {
            return projectId -> {
                Sandbox inner = local.acquire(projectId);
                return new Sandbox() {
                    @Override public Path workdir() { return inner.workdir(); }
                    @Override public void syncIn(Path hostDir) { }
                    @Override public void syncOut(Path hostDir) { }
                    @Override public ExecResult exec(List<String> c, String s, Duration t, CancellationToken k, Consumer<String> o) {
                        throw new UnsupportedOperationException();
                    }
                    @Override public void exportDir(String rel, Path hostDir) {
                        if (failExport) throw new IllegalStateException("no such directory in sandbox: dist");
                        try {
                            Files.createDirectories(hostDir.resolve("assets"));
                            Files.writeString(hostDir.resolve("index.html"), build);
                            Files.writeString(hostDir.resolve("assets/game.js"), "// " + build);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }
                    @Override public void close() { }
                };
            };
        }
    }

    @Autowired RunOrchestrator orchestrator;
    @Autowired RunStore store;
    @Autowired PlayforgeProperties props;
    @Autowired PreviewArchive archive;
    @Autowired ScriptedEngine scriptedCoder;
    @Autowired ScriptedEngine scriptedReviewer;
    @Autowired ScriptedPlaytester playtester;

    @BeforeEach
    void reset() {
        scriptedCoder.reset();
        scriptedReviewer.reset();
        playtester.reset();
        build = "v1";
        failExport = false;
    }

    Run execute(String projectId) {
        Run run = store.createRun(projectId, "p");
        orchestrator.execute(run.getId(), new CancellationToken());
        return store.getRun(run.getId());
    }

    @Test
    void successfulRunArchivesItsBuild() throws Exception {
        String projectId = store.createProject("t", "p").getId();
        Run first = execute(projectId);
        build = "v2";
        Run second = execute(projectId);

        assertThat(first.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(second.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        Path dir = archive.dir(projectId, first.getId());
        assertThat(dir.getParent().getParent().getFileName().toString())
                .isEqualTo(props.previewDir().getFileName() + "-versions");
        assertThat(archive.exists(projectId, first.getId())).isTrue();
        assertThat(Files.readString(dir.resolve("index.html"))).isEqualTo("v1");
        assertThat(Files.readString(dir.resolve("assets/game.js"))).isEqualTo("// v1");
        assertThat(Files.readString(archive.dir(projectId, second.getId()).resolve("index.html"))).isEqualTo("v2");
    }

    @Test
    void runWhoseExportFailedDoesNotArchiveTheOlderLiveBuild() {
        String projectId = store.createProject("t", "p").getId();
        execute(projectId);
        failExport = true;
        build = "v2";
        Run second = execute(projectId);
        assertThat(second.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(archive.exists(projectId, second.getId())).isFalse();
    }

    @Test
    void failedRunIsNotArchived() throws Exception {
        for (int i = 0; i < 3; i++) playtester.script.add(new PlaytestReport(false, List.of("probe: missing"), Map.of()));
        String projectId = store.createProject("t", "p").getId();
        Path live = Files.createDirectories(props.previewDir().resolve(projectId)); // an earlier version is live
        Files.writeString(live.resolve("index.html"), "older");
        Run run = execute(projectId);
        assertThat(run.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(archive.exists(projectId, run.getId())).isFalse();
        assertThat(archive.dir(projectId, run.getId())).doesNotExist();
    }
}
