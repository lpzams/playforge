package dev.playforge.sandbox;

/** The sandbox died under a run (its container is gone); the run continues in a new one. */
public class SandboxLostException extends RuntimeException {
    public SandboxLostException(String message, Throwable cause) {
        super(message, cause);
    }
}
