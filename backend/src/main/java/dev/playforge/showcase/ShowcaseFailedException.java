package dev.playforge.showcase;

/** The export script failed or timed out (answered with 500); {@link #output()} is the tail of its output. */
public class ShowcaseFailedException extends RuntimeException {

    private final String output;

    public ShowcaseFailedException(String message, String output) {
        super(output.isEmpty() ? message : message + "\n" + output);
        this.output = output;
    }

    public String output() {
        return output;
    }
}
