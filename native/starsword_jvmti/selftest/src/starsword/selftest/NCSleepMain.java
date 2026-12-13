package starsword.selftest;

/**
 * Tiny JVM that only gives the nativecmd polling thread time to run.
 *
 * <p>Used by the baseline regression: the directory is pre-filled with 260
 * historical {@code .cmd.tsv} files before the JVM starts. A correct agent must
 * record {@code baselineSeq=260} and replay none of them (no {@code .res.tsv}).
 */
public final class NCSleepMain {

    private NCSleepMain() {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("SLEEP_PID=" + ProcessHandle.current().pid());
        Thread.sleep(400L);
        System.out.println("SLEEP_DONE=1");
    }
}
