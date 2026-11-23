package dev.playforge.orchestration;

/** A run can't be audited right now; the message is shown to the user as is. */
public class AuditRefusedException extends RuntimeException {
    public AuditRefusedException(String message) {
        super(message);
    }
}
