package dev.playforge.showcase;

import dev.playforge.process.EchoMain;
import dev.playforge.process.ProcessRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The real runner, driven with a small Java child process instead of node. */
class ProcessShowcaseRunnerTest {

    @TempDir Path dir;

    final ProcessShowcaseRunner runner = new ProcessShowcaseRunner(new ProcessRunner());

    static List<String> child(String... args) {
        List<String> cmd = new ArrayList<>(List.of(
                ProcessHandle.current().info().command().orElse("java"),
                "-cp", System.getProperty("java.class.path"),
                EchoMain.class.getName()));
        cmd.addAll(List.of(args));
        return cmd;
    }

    @Test
    void collectsStdoutAndStderr() {
        ShowcaseRunner.Outcome o = runner.run(child("both", "4"), dir, Duration.ofSeconds(30));
        assertThat(o.exitCode()).isEqualTo(4);
        assertThat(o.timedOut()).isFalse();
        assertThat(o.output()).containsExactly("to stdout", "to stderr");
    }

    @Test
    void runsInTheWorkingDirectory() throws Exception {
        ShowcaseRunner.Outcome o = runner.run(child("cwd"), dir, Duration.ofSeconds(30));
        assertThat(o.exitCode()).isZero();
        assertThat(Path.of(o.output().getFirst()).toRealPath()).isEqualTo(dir.toRealPath());
    }

    @Test
    void timeoutIsReported() {
        ShowcaseRunner.Outcome o = runner.run(child("sleep"), dir, Duration.ofMillis(1500));
        assertThat(o.timedOut()).isTrue();
        assertThat(o.output()).hasSize(1); // the pid printed before sleeping
    }

    @Test
    void missingCommandIsAFailureNotAnException() {
        ShowcaseRunner.Outcome o = runner.run(List.of("definitely-not-a-command-pf"), dir, Duration.ofSeconds(5));
        assertThat(o.exitCode()).isNotZero();
        assertThat(o.output()).isNotEmpty();
    }
}
