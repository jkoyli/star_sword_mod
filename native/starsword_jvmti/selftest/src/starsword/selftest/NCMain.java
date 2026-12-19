package starsword.selftest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-JVM fixture for the B-segment file-based native command channel.
 *
 * <p>Usage: {@code java ... starsword.selftest.NCMain <nativecmd-dir> [ctrl-state-file]}. The directory
 * must already exist before the JVM starts (the native agent records its baseline at
 * VMInit and disables itself when the directory is missing). The optional ctrl state
 * file is rewritten with this process's pid before the first command: native rejects
 * a stale pid and resets the switches to defaults (including the hollow switch).
 *
 * <p>The fixture drives commands only through the documented on-disk protocol:
 * atomic {@code <seq>.cmd.tsv} writes, then waits for the atomically published
 * {@code <seq>.res.tsv}. It asserts behaviour changes (hollow/restore), rejection
 * paths (pid mismatch, platform class) and per-class failure isolation.
 */
public final class NCMain {

    private static final long WAIT_MS = 20000L;

    private static Path dir;
    private static long nextSeq = 1;
    private static int checks;
    private static final List<String> FAILURES = new ArrayList<String>();

    private NCMain() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("FAIL usage: NCMain <nativecmd-dir>");
            System.exit(2);
        }
        dir = Paths.get(args[0]);
        long pid = ProcessHandle.current().pid();
        System.out.println("PID=" + pid);
        if (args.length >= 2) {
            refreshCtrlPid(Paths.get(args[1]), pid);
        }

        // Force the holder class to load (EXPECTED_LISTENERS is a compile-time constant
        // and would be inlined, so an explicit Class.forName is required).
        Class.forName("starsword.selftest.NCHolder");
        check("holder class loaded", NCHolder.EVENT_BUS != null
                && NCHolder.SERVER_LEVELS.length == 0);

        int warm = NCObserver.callTick(1);
        int warmCounter = NCObserver.counter();
        System.out.println("WARM_RET=" + warm + " WARM_COUNTER=" + warmCounter);
        check("warmup return is 101 (got " + warm + ")", warm == 101);
        check("warmup counter is 1 (got " + warmCounter + ")", warmCounter == 1);

        // ---- 1) status -----------------------------------------------------
        Result status = run("status");
        requireFields(status, "status");
        check("status ok=1", status.isOk());
        check("status cmd=status (got " + status.get("cmd") + ")",
                "status".equals(status.get("cmd")));
        check("status count=0", status.getInt("count") == 0);
        check("status done=0 failed=0",
                status.getInt("done") == 0 && status.getInt("failed") == 0);
        check("status has stat/cache line",
                status.statLine != null && status.statLine.contains("cache="));
        check("status pid matches fixture pid", String.valueOf(pid).equals(status.get("pid")));

        // ---- 2) hollow -----------------------------------------------------
        Result hollow = run("hollow\tstarsword.selftest.NCTarget");
        requireFields(hollow, "hollow");
        check("hollow ok=1", hollow.isOk());
        check("hollow count=1", hollow.getInt("count") == 1);
        check("hollow done=1 failed=0",
                hollow.getInt("done") == 1 && hollow.getInt("failed") == 0);
        Map<String, String> hollowClass =
                hollow.classLine("starsword.selftest.NCTarget");
        check("hollow has class line for NCTarget", hollowClass != null);
        check("hollow class line ok=1", hollowClass != null && "1".equals(hollowClass.get("ok")));
        check("hollow class line undo=available",
                hollowClass != null && "available".equals(hollowClass.get("undo")));

        int hollowRet = NCObserver.callTick(7);
        int hollowCounter = NCObserver.counter();
        int hollowRet2 = NCObserver.callTick(8);
        int hollowCounter2 = NCObserver.counter();
        System.out.println("HOLLOW_RET=" + hollowRet + " HOLLOW_COUNTER=" + hollowCounter
                + " HOLLOW_RET2=" + hollowRet2 + " HOLLOW_COUNTER2=" + hollowCounter2);
        check("hollow: tick returns default 0 (got " + hollowRet + ")", hollowRet == 0);
        check("hollow: counter frozen at 1 (got " + hollowCounter + ")", hollowCounter == 1);
        check("hollow: second tick still 0/frozen",
                hollowRet2 == 0 && hollowCounter2 == 1);

        // ---- 3) restore ----------------------------------------------------
        Result restore = run("restore\tstarsword.selftest.NCTarget");
        requireFields(restore, "restore");
        check("restore ok=1", restore.isOk());
        check("restore done=1 failed=0",
                restore.getInt("done") == 1 && restore.getInt("failed") == 0);
        Map<String, String> restoreClass =
                restore.classLine("starsword.selftest.NCTarget");
        check("restore class line ok=1", restoreClass != null && "1".equals(restoreClass.get("ok")));
        check("restore class line has bytes>0",
                restoreClass != null && parseInt(restoreClass.get("bytes")) > 0);

        int restoreRet = NCObserver.callTick(7);
        int restoreCounter = NCObserver.counter();
        System.out.println("RESTORE_RET=" + restoreRet + " RESTORE_COUNTER=" + restoreCounter);
        check("restore: tick returns 107 again (got " + restoreRet + ")", restoreRet == 107);
        check("restore: counter moved to 2 (got " + restoreCounter + ")", restoreCounter == 2);

        // ---- 4) wrong pid => whole file rejected ---------------------------
        Result pidMismatch = runWithHeader("pid=" + (pid + 1),
                "hollow\tstarsword.selftest.NCTarget");
        requireFields(pidMismatch, "pid-mismatch");
        check("pid-mismatch ok=0", !pidMismatch.isOk());
        check("pid-mismatch reason=pid-mismatch (got " + pidMismatch.get("reason") + ")",
                "pid-mismatch".equals(pidMismatch.get("reason")));
        check("pid-mismatch count=0 done=0 failed=0",
                pidMismatch.getInt("count") == 0
                        && pidMismatch.getInt("done") == 0
                        && pidMismatch.getInt("failed") == 0);
        check("pid-mismatch: no class line executed", pidMismatch.classLines.isEmpty());
        int pidRet = NCObserver.callTick(7);
        int pidCounter = NCObserver.counter();
        System.out.println("PID_MISMATCH_RET=" + pidRet + " PID_MISMATCH_COUNTER=" + pidCounter);
        check("pid-mismatch: target untouched (107/3)",
                pidRet == 107 && pidCounter == 3);

        // ---- 5) platform class rejected ------------------------------------
        Result platform = run("hollow\tjava.lang.String");
        requireFields(platform, "platform");
        check("platform ok=0", !platform.isOk());
        check("platform count=1", platform.getInt("count") == 1);
        check("platform done=0 failed=1",
                platform.getInt("done") == 0 && platform.getInt("failed") == 1);
        check("platform reason=platform-class (got " + platform.get("reason") + ")",
                "platform-class".equals(platform.get("reason")));
        Map<String, String> platformClass = platform.classLine("java.lang.String");
        check("platform class line reason=platform-class",
                platformClass != null && "platform-class".equals(platformClass.get("reason")));
        int platRet = NCObserver.callTick(7);
        int platCounter = NCObserver.counter();
        System.out.println("PLATFORM_RET=" + platRet + " PLATFORM_COUNTER=" + platCounter);
        check("platform: target untouched (107/4)", platRet == 107 && platCounter == 4);

        // ---- 6) one good class + one bad class in the same command ---------
        Result isolation = run(
                "hollow\tstarsword.selftest.NCTarget,starsword.selftest.NoSuchTarget");
        requireFields(isolation, "isolation");
        check("isolation ok=0 (overall fails)", !isolation.isOk());
        check("isolation count=2", isolation.getInt("count") == 2);
        check("isolation done=1 failed=1",
                isolation.getInt("done") == 1 && isolation.getInt("failed") == 1);
        check("isolation reason=not-loaded (got " + isolation.get("reason") + ")",
                "not-loaded".equals(isolation.get("reason")));
        Map<String, String> goodClass =
                isolation.classLine("starsword.selftest.NCTarget");
        Map<String, String> badClass =
                isolation.classLine("starsword.selftest.NoSuchTarget");
        check("isolation: good class succeeded", goodClass != null && "1".equals(goodClass.get("ok")));
        check("isolation: bad class failed with not-loaded",
                badClass != null
                        && "0".equals(badClass.get("ok"))
                        && "not-loaded".equals(badClass.get("reason")));
        int isoRet = NCObserver.callTick(7);
        int isoCounter = NCObserver.counter();
        System.out.println("ISOLATION_RET=" + isoRet + " ISOLATION_COUNTER=" + isoCounter);
        check("isolation: good class was still hollowed (0/4)",
                isoRet == 0 && isoCounter == 4);

        // ---- 7) restore clean state ---------------------------------------
        Result clean = run("restore\tstarsword.selftest.NCTarget");
        check("cleanup restore ok=1",
                clean.isOk() && clean.getInt("done") == 1);
        int cleanRet = NCObserver.callTick(7);
        int cleanCounter = NCObserver.counter();
        System.out.println("CLEAN_RET=" + cleanRet + " CLEAN_COUNTER=" + cleanCounter);
        check("cleanup restore: behaviour back (107/5)",
                cleanRet == 107 && cleanCounter == 5);
        int reregRet = NCObserver.callTick(7);
        int reregCounter = NCObserver.counter();
        check("cleanup: further calls still original (107/6)",
                reregRet == 107 && reregCounter == 6);

        // ---- 8) rereg on the fixture holder (no-op path) -------------------
        Result rereg = run("rereg");
        check("rereg ok=1 (already satisfied)", rereg.isOk());

        // ---- 9) classdigest: 运行期 GetBytecodes 聚合指纹 -------------------
        Result digestBase = run("classdigest\tstarsword.selftest.NCTarget");
        check("classdigest base ok=1", digestBase.isOk());
        check("classdigest base count/done/failed", digestBase.getInt("count") == 1
                && digestBase.getInt("done") == 1 && digestBase.getInt("failed") == 0);
        String baseDigest = digestOf(digestBase, "starsword.selftest.NCTarget");
        check("classdigest base has 64-hex digest (got " + baseDigest + ")",
                baseDigest.matches("[0-9a-f]{64}"));

        Result digestSame = run("classdigest\tstarsword.selftest.NCTarget");
        String sameDigest = digestOf(digestSame, "starsword.selftest.NCTarget");
        check("classdigest repeated read is stable", baseDigest.equals(sameDigest));

        Result hollow2 = run("hollow\tstarsword.selftest.NCTarget");
        check("classdigest test hollow ok=1", hollow2.isOk());
        Result digestHollow = run("classdigest\tstarsword.selftest.NCTarget");
        String hollowDigest = digestOf(digestHollow, "starsword.selftest.NCTarget");
        check("classdigest changes after hollow", !baseDigest.equals(hollowDigest));

        Result restore2 = run("restore\tstarsword.selftest.NCTarget");
        check("classdigest test restore ok=1", restore2.isOk());
        Result digestRestored = run("classdigest\tstarsword.selftest.NCTarget");
        String restoredDigest = digestOf(digestRestored, "starsword.selftest.NCTarget");
        check("classdigest returns to baseline after restore", baseDigest.equals(restoredDigest));
        System.out.println("DIGEST_BASE=" + baseDigest + " DIGEST_HOLLOW=" + hollowDigest
                + " DIGEST_RESTORED=" + restoredDigest);

        System.out.println("FIXTURE_CHECKS=" + checks + " FIXTURE_FAILURES=" + FAILURES.size());
        if (FAILURES.isEmpty()) {
            System.out.println("SS_JYMTI NATIVECMD FIXTURE OK (" + checks + " fixture checks)");
            System.exit(0);
        }
        System.out.println("SS_JYMTI NATIVECMD FIXTURE FAILED (" + FAILURES.size()
                + " fixture failures)");
        for (String f : FAILURES) {
            System.out.println("  - " + f);
        }
        System.exit(1);
    }

    // ---- protocol helpers --------------------------------------------------

    /**
     * The launcher writes the ctrl state before the JVM starts, so it can only know a
     * placeholder pid. Native treats a pid mismatch as stale and resets all switches;
     * rewrite it with the real pid (and make sure the hollow gate is on) before the
     * first command.
     */
    private static void refreshCtrlPid(Path ctrlState, long pid) throws IOException {
        if (!Files.isRegularFile(ctrlState)) {
            return;
        }
        List<String> lines = Files.readAllLines(ctrlState, StandardCharsets.UTF_8);
        List<String> out = new ArrayList<>();
        boolean sawPid = false;
        boolean sawHollow = false;
        for (String line : lines) {
            if (line.startsWith("pid ") || line.startsWith("pid=")) {
                out.add("pid " + pid);
                sawPid = true;
            } else if (line.startsWith("attack_dispatch_hollow\t")) {
                // Native resets a stale-pid file to defaults at agent startup; force the
                // dangerous test switch back on before the first hollow command.
                out.add("attack_dispatch_hollow\tbool\t1\t" + System.currentTimeMillis()
                        + "\tjava");
                sawHollow = true;
            } else {
                out.add(line);
            }
        }
        if (!sawPid) {
            out.add(1, "pid " + pid);
        }
        if (!sawHollow) {
            out.add("attack_dispatch_hollow\tbool\t1\t" + System.currentTimeMillis()
                    + "\tjava");
        }
        Files.write(ctrlState, out, StandardCharsets.UTF_8);
    }

    private static Result run(String body) throws Exception {
        return runWithHeader("pid=" + ProcessHandle.current().pid(), body);
    }

    private static Result runWithHeader(String header, String body) throws Exception {
        long seq = nextSeq++;
        StringBuilder sb = new StringBuilder();
        sb.append(header).append('\n');
        sb.append(body);
        if (!body.endsWith("\n")) {
            sb.append('\n');
        }
        Path tmp = dir.resolve(seq + ".cmd.tsv.tmp");
        Path dst = dir.resolve(seq + ".cmd.tsv");
        Files.write(tmp, sb.toString().getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp, dst, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
        }
        return waitResult(seq);
    }

    private static Result waitResult(long seq) throws Exception {
        Path res = dir.resolve(seq + ".res.tsv");
        long deadline = System.nanoTime() + WAIT_MS * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(res)) {
                try {
                    byte[] bytes = Files.readAllBytes(res);
                    if (bytes.length > 0) {
                        return Result.parse(new String(bytes, StandardCharsets.UTF_8));
                    }
                } catch (IOException ignored) {
                    // result is being replaced; retry
                }
            }
            Thread.sleep(10L);
        }
        throw new IllegalStateException("timeout waiting for " + res);
    }

    private static String digestOf(Result r, String className) {
        Map<String, String> line = r.classLine(className);
        return line == null ? "" : line.getOrDefault("digest", "");
    }

    private static void requireFields(Result r, String label) {
        String[] required = {"pid", "seq", "cmd", "ok", "count", "done", "failed",
                "reason", "ms"};
        StringBuilder missing = new StringBuilder();
        for (String key : required) {
            if (!r.fields.containsKey(key)) {
                if (missing.length() > 0) {
                    missing.append(',');
                }
                missing.append(key);
            }
        }
        check(label + " result fields parseable" + (missing.length() > 0
                ? " (missing " + missing + ")" : ""), missing.length() == 0);
    }

    private static int parseInt(String v) {
        try {
            return Integer.parseInt(v);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("[ ok ] " + name);
        } else {
            FAILURES.add(name);
            System.out.println("[FAIL] " + name);
        }
    }

    private static final class Result {
        final Map<String, String> fields = new LinkedHashMap<String, String>();
        final List<Map<String, String>> classLines =
                new ArrayList<Map<String, String>>();
        String statLine;

        static Result parse(String text) {
            Result r = new Result();
            String[] lines = text.split("\n", -1);
            for (String rawLine : lines) {
                String line = rawLine;
                if (line.endsWith("\r")) {
                    line = line.substring(0, line.length() - 1);
                }
                if (line.isEmpty()) {
                    continue;
                }
                if (line.startsWith("class=")) {
                    r.classLines.add(parseTabLine(line));
                } else if (line.startsWith("stat\t")) {
                    r.statLine = line;
                } else {
                    int eq = line.indexOf('=');
                    if (eq > 0) {
                        r.fields.put(line.substring(0, eq), line.substring(eq + 1));
                    }
                }
            }
            return r;
        }

        private static Map<String, String> parseTabLine(String line) {
            Map<String, String> m = new LinkedHashMap<String, String>();
            String[] parts = line.split("\t", -1);
            for (String part : parts) {
                int eq = part.indexOf('=');
                if (eq > 0) {
                    m.put(part.substring(0, eq), part.substring(eq + 1));
                }
            }
            return m;
        }

        String get(String key) {
            String v = fields.get(key);
            return v == null ? "" : v;
        }

        int getInt(String key) {
            return parseInt(get(key));
        }

        boolean isOk() {
            return "1".equals(get("ok"));
        }

        Map<String, String> classLine(String className) {
            for (Map<String, String> m : classLines) {
                if (className.equals(m.get("class"))) {
                    return m;
                }
            }
            return null;
        }
    }
}
