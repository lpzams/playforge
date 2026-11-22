package dev.playforge.showcase;

import dev.playforge.common.CancellationToken;
import dev.playforge.process.ExecResult;
import dev.playforge.process.ProcessRunner;
import dev.playforge.process.ProcessTimeoutException;
import org.springframework.stereotype.Component;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

@Component
public class ProcessShowcaseRunner implements ShowcaseRunner {

    private static final int KEEP_LINES = 200;

    private final ProcessRunner processes;

    public ProcessShowcaseRunner(ProcessRunner processes) {
        this.processes = processes;
    }

    @Override
    public Outcome run(List<String> command, Path workingDir, Duration timeout) {
        Deque<String> stdout = new ArrayDeque<>();
        try {
            ExecResult r = processes.run(command, workingDir, Map.of(), null, timeout, new CancellationToken(), line -> {
                synchronized (stdout) {
                    stdout.addLast(line);
                    if (stdout.size() > KEEP_LINES) stdout.removeFirst();
                }
            });
            List<String> out = snapshot(stdout);
            if (!r.stderrTail().isEmpty()) out.addAll(r.stderrTail().lines().toList());
            return new Outcome(r.exitCode(), out, false);
        } catch (ProcessTimeoutException e) {
            return new Outcome(-1, snapshot(stdout), true);
        } catch (UncheckedIOException e) {
            String cause = e.getCause() == null ? "" : ": " + e.getCause().getMessage();
            return new Outcome(-1, List.of(e.getMessage() + cause), false);
        }
    }

    private static List<String> snapshot(Deque<String> lines) {
        synchronized (lines) {
            return new ArrayList<>(lines);
        }
    }
}
