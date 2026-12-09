package starsword.patch;

/**
 * Tool failure carrying a process exit code.
 *
 * <p>Exit code contract (also printed by the tool):
 * <ul>
 *   <li>0  success</li>
 *   <li>2  usage error</li>
 *   <li>3  VERSION MISMATCH -- class fingerprint (whole-class SHA-256) differs from baseline;
 *          patch is refused (task requirement)</li>
 *   <li>4  target method missing or method-level fingerprint differs from baseline</li>
 *   <li>5  baseline / target table missing or malformed</li>
 *   <li>6  verify failed (patched bytes do not match expectations; javap check failed)</li>
 *   <li>7  I/O or class-file parse error</li>
 * </ul>
 */
public final class PatchException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public final int exitCode;

    public PatchException(int exitCode, String message) {
        super(message);
        this.exitCode = exitCode;
    }

    public PatchException(int exitCode, String message, Throwable cause) {
        super(message, cause);
        this.exitCode = exitCode;
    }

    public static PatchException io(String message, Throwable cause) {
        return new PatchException(7, message, cause);
    }
}
