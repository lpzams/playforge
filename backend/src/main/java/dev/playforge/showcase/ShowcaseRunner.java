package dev.playforge.showcase;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** Runs the showcase export script; a seam so tests never start node. */
@FunctionalInterface
public interface ShowcaseRunner {

    /** Never throws for a failed or timed-out command; the outcome says so. */
    Outcome run(List<String> command, Path workingDir, Duration timeout);

    /** @param output stdout lines followed by stderr lines (possibly only the last part of a long output) */
    record Outcome(int exitCode, List<String> output, boolean timedOut) {}
}
