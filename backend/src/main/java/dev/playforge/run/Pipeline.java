package dev.playforge.run;

/**
 * How a run is orchestrated. FULL: code, cross-review and fix loop, playtest gate with fixes, commit.
 * SINGLE: the control group for comparisons: one agent codes, the playtest only records, and the result is
 * committed whatever it says (what using a lone agent directly would hand over).
 */
public enum Pipeline {
    FULL, SINGLE;

    /** Null (rows and objects from before P10) means FULL. */
    public static Pipeline orDefault(Pipeline p) {
        return p == null ? FULL : p;
    }
}
