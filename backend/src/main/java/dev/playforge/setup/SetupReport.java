package dev.playforge.setup;

import java.util.List;

/** Result of {@code GET /api/setup}: {@code ready} is true when every applicable check passed. */
public record SetupReport(boolean ready, List<Check> checks) {

    /** One prerequisite; {@code fix} is null when it passed. */
    public record Check(String id, String label, boolean ok, String detail, String fix) {}

    public static SetupReport of(List<Check> checks) {
        return new SetupReport(checks.stream().allMatch(Check::ok), List.copyOf(checks));
    }
}
