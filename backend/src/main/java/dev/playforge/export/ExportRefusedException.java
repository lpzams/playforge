package dev.playforge.export;

/** A version can't be downloaded; the message is shown to the user as is. */
public class ExportRefusedException extends RuntimeException {
    public ExportRefusedException(String message) {
        super(message);
    }
}
