package dev.playforge.orchestration;

/** A restore failed part-way and was rolled back; the message is shown to the user as is. */
public class RestoreFailedException extends RuntimeException {
    public RestoreFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}
