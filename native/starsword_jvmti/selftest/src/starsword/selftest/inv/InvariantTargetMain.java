package starsword.selftest.inv;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * M-E-b invariant selftest target JVM (pure JDK, no third-party dependencies).
 *
 * <p>Behavior:
 * <ol>
 *   <li>print {@code PID} / {@code READY};</li>
 *   <li>wait for a marker file (the script writes it only after the native agent is installed so
 *       the invariant thread polls a loaded target class);</li>
 *   <li>initialize {@link Holder} and print one {@code BASELINE marker=.. mapSize=.. counter=..}
 *       line (the runner-declared invariants must match this state);</li>
 *   <li>keep printing {@code STATE marker=.. mapSize=.. counter=..} every 250 ms;</li>
 *   <li>optionally mutate the holder state when {@code go.mutate} appears (simulated external
 *       structural tampering: replace marker with a B instance, add a map entry, zero the
 *       counter) and revert it when {@code go.restore} appears;</li>
 *   <li>optionally <b>replace</b> the holder state when {@code go.replace} appears (M-E-c:
 *       marker -> B instance, whole map reference -> a different implementation (empty HashMap),
 *       counter -> 0); the agent's M-E-c restore column is expected to push the declared
 *       baselines back, so this variant is never reverted by the target itself;</li>
 *   <li>print {@code DONE} at the end and stay alive briefly so the script can assert the log.</li>
 * </ol>
 *
 * <p>Arguments:
 * {@code <loadMarker> <waitSeconds> <stateSeconds> [<mutateMarker>] [<restoreMarker>] [<replaceMarker>]}
 */
public final class InvariantTargetMain {

    private static final long STATE_INTERVAL_MS = 250L;

    private InvariantTargetMain() {
    }

    public static void main(String[] args) throws Exception {
        Path loadMarker = Paths.get(args.length > 0 ? args[0] : "go.load");
        int waitSeconds = (args.length > 1) ? Integer.parseInt(args[1]) : 30;
        int stateSeconds = (args.length > 2) ? Integer.parseInt(args[2]) : 20;
        Path mutateMarker = (args.length > 3 && !args[3].isEmpty()) ? Paths.get(args[3]) : null;
        Path restoreMarker = (args.length > 4 && !args[4].isEmpty()) ? Paths.get(args[4]) : null;
        Path replaceMarker = (args.length > 5 && !args[5].isEmpty()) ? Paths.get(args[5]) : null;

        System.out.println("PID=" + ProcessHandle.current().pid());
        System.out.println("READY");
        System.out.flush();

        waitForMarker(loadMarker, waitSeconds);

        // Force Holder initialization after the native agent is live.
        System.out.println("BASELINE " + Holder.state());
        System.out.flush();

        long deadline = System.currentTimeMillis() + stateSeconds * 1000L;
        boolean mutated = false;
        boolean restored = false;
        boolean replaced = false;
        while (System.currentTimeMillis() < deadline) {
            System.out.println("STATE " + Holder.state());
            System.out.flush();

            if (mutateMarker != null && !mutated && Files.exists(mutateMarker)) {
                mutate();
                mutated = true;
                System.out.println("MUTATED " + Holder.state());
                System.out.flush();
            }
            if (restoreMarker != null && !restored && Files.exists(restoreMarker)) {
                restore();
                restored = true;
                System.out.println("RESTORED " + Holder.state());
                System.out.flush();
            }
            if (replaceMarker != null && !replaced && Files.exists(replaceMarker)) {
                replace();
                replaced = true;
                System.out.println("REPLACED " + Holder.state());
                System.out.flush();
            }
            Thread.sleep(STATE_INTERVAL_MS);
        }

        System.out.println("DONE");
        System.out.flush();

        // Keep alive briefly so the script can finish its log assertions / cleanup.
        Thread.sleep(15000L);
    }

    /** Simulated external structural tampering: all three invariants should flip to drift. */
    private static void mutate() {
        Holder.marker = new B();
        Holder.map.put("k3", new A());
        Holder.counter = 0;
    }

    /** M-E-c tamper: replace the whole structural references; the native agent should restore them. */
    private static void replace() {
        Holder.marker = new B();
        Holder.map = new java.util.HashMap<String, Object>();
        Holder.counter = 0;
    }

    /** Revert the tampering: the invariants should flip back (drift -> recovered). */
    private static void restore() {
        Holder.marker = new A();
        Holder.map.remove("k3");
        Holder.counter = 7;
    }

    private static void waitForMarker(Path marker, int maxSeconds) throws Exception {
        long deadline = System.currentTimeMillis() + maxSeconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(marker)) {
                return;
            }
            Thread.sleep(100L);
        }
        System.out.println("TIMEOUT waiting for marker: " + marker);
        System.out.flush();
        System.exit(3);
    }
}
