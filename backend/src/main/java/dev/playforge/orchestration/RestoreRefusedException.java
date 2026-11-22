package dev.playforge.orchestration;

/** A version can't be restored right now; the message is shown to the user as is. */
public class RestoreRefusedException extends RuntimeException {
    public RestoreRefusedException(String message) {
        super(message);
    }
}
