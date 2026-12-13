import cn.autoforged.star_sword_mod_1785589476.watchdog.WatchdogLauncher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Offline test for {@link WatchdogLauncher} (I2-B, pure JDK).
 *
 * <p>No game, no PowerShell watchdog script from the repo: a fake
 * {@code StarSwordWatchdog.ps1} is written into a temp GameDir, it appends one
 * {@code launch ...} line per invocation and then sleeps until it is destroyed.
 * That lets us prove:
 * <ul>
 *   <li>{@code start()} really launches {@code powershell.exe} with the script;</li>
 *   <li>{@code -GameDir} is {@code user.dir} and {@code -ParentPid} is this JVM's pid;</li>
 *   <li>stdout/stderr are redirected into {@code logs/star_sword.watchdog.out.log};</li>
 *   <li>{@code start()} is idempotent (a second call starts no second process);</li>
 *   <li>{@code statusLine()} reports running / stopped;</li>
 *   <li>a missing script makes {@code start()} return {@code false} without throwing.</li>
 * </ul>
 *
 * <p>Run:
 * <pre>
 * javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-test ^
 *     tools\WatchdogLauncherTest.java src\main\java\...\watchdog\WatchdogLauncher.java
 * java -cp "build\tools-test;build\classes\java\main" WatchdogLauncherTest
 * </pre>
 */
public final class WatchdogLauncherTest {

    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        String originalUserDir = System.getProperty("user.dir");
        String originalScript = System.getProperty(WatchdogLauncher.PROP_SCRIPT);
        String originalEnabled = System.getProperty(WatchdogLauncher.PROP_ENABLED);

        Path root = Files.createTempDirectory("ss-watchdog-launcher-");
        Path gameDir = root.resolve("game");
        Path logs = gameDir.resolve("logs");
        Files.createDirectories(logs);
        Path script = gameDir.resolve("tools").resolve("watchdog").resolve("StarSwordWatchdog.ps1");
        Files.createDirectories(script.getParent());
        Files.writeString(script, FAKE_SCRIPT, StandardCharsets.UTF_8);

        Path marker = logs.resolve("watchdog.marker");
        Path launches = logs.resolve("watchdog.launches.txt");
        Path outLog = logs.resolve("star_sword.watchdog.out.log");

        try {
            System.setProperty("user.dir", gameDir.toString());
            System.setProperty(WatchdogLauncher.PROP_SCRIPT, script.toString());
            System.clearProperty(WatchdogLauncher.PROP_ENABLED);

            // ---- 1) 正常拉起 ---------------------------------------------------
            check(WatchdogLauncher.resolveScript() != null, "resolveScript finds the configured script");
            boolean started = WatchdogLauncher.start();
            check(started, "start() returns true");
            check(WatchdogLauncher.started(), "started() reflects the launched state");

            boolean markerSeen = waitFor(marker, 15_000L);
            check(markerSeen, "fake watchdog wrote its marker file");
            check(Files.isRegularFile(outLog), "stdout/stderr log file created");

            String firstLaunch = read(launches);
            check(!firstLaunch.isBlank(), "fake watchdog recorded a launch line");
            long selfPid = ProcessHandle.current().pid();
            check(firstLaunch.contains("parentPid=" + selfPid),
                    "launched with -ParentPid=<this JVM pid> (" + selfPid + ")");
            check(firstLaunch.contains("gameDir=" + gameDir),
                    "launched with -GameDir=<user.dir>");
            String childPid = tokenAfter(firstLaunch, "childPid=");
            check(!childPid.isBlank() && !childPid.equals(Long.toString(selfPid)),
                    "child process pid is a different process (" + childPid + ")");
            check(firstLaunch.contains("launch "), "launch line has expected prefix");

            String running = WatchdogLauncher.statusLine();
            check(running.startsWith("watchdog=running pid="), "statusLine reports running: " + running);
            check(running.contains("StarSwordWatchdog.ps1"), "statusLine includes the script path");

            // ---- 2) 幂等：第二次 start() 不再起进程 ------------------------------
            check(WatchdogLauncher.start(), "second start() returns true (idempotent)");
            Thread.sleep(1_500L);
            String afterSecond = read(launches);
            check(launchCount(afterSecond) == 1,
                    "second start() did not launch a second process (launches="
                            + launchCount(afterSecond) + ")");
            check(markerSeen && read(marker).contains("parentPid=" + selfPid),
                    "marker still carries the original parent pid");

            // ---- 3) stop() -----------------------------------------------------
            WatchdogLauncher.stop();
            Thread.sleep(1_000L);
            String stopped = WatchdogLauncher.statusLine();
            check(stopped.startsWith("watchdog=stopped"), "statusLine reports stopped: " + stopped);
            check(!WatchdogLauncher.started(), "started() is false after stop()");

            // ---- 4) 脚本缺失：返回 false，不抛 --------------------------------
            Path missing = root.resolve("does-not-exist").resolve("StarSwordWatchdog.ps1");
            System.setProperty(WatchdogLauncher.PROP_SCRIPT, missing.toString());
            check(WatchdogLauncher.resolveScript() == null, "resolveScript returns null for a missing script");
            boolean missingResult;
            try {
                missingResult = WatchdogLauncher.start();
            } catch (Throwable unexpected) {
                missingResult = true;
                failures.add("start() threw for a missing script: " + unexpected);
            }
            check(!missingResult, "start() returns false when the script is missing (no throw)");
            check(WatchdogLauncher.statusLine().contains("lastError=script-missing"),
                    "statusLine reports lastError=script-missing: " + WatchdogLauncher.statusLine());

            // ---- 5) 关闭开关 ---------------------------------------------------
            System.setProperty(WatchdogLauncher.PROP_SCRIPT, script.toString());
            System.setProperty(WatchdogLauncher.PROP_ENABLED, "off");
            check(!WatchdogLauncher.start(), "start() returns false when " + WatchdogLauncher.PROP_ENABLED + "=off");

            // ---- 6) stop() 之后可以重新拉起 -----------------------------------
            System.clearProperty(WatchdogLauncher.PROP_ENABLED);
            check(WatchdogLauncher.start(), "start() works again after stop()");
            check(WatchdogLauncher.statusLine().startsWith("watchdog=running pid="),
                    "statusLine running again");
            WatchdogLauncher.stop();
        } finally {
            try {
                WatchdogLauncher.stop();
            } catch (Throwable ignored) {
                // 测试收尾
            }
            restore("user.dir", originalUserDir);
            restore(WatchdogLauncher.PROP_SCRIPT, originalScript);
            restore(WatchdogLauncher.PROP_ENABLED, originalEnabled);
            deleteRecursively(root);
        }

        System.out.println();
        if (failures.isEmpty()) {
            System.out.println("WATCHDOG LAUNCHER OK (" + checks + " checks)");
            System.exit(0);
        }
        System.out.println("WATCHDOG LAUNCHER FAILED (" + failures.size() + " of " + checks + " checks)");
        for (String failure : failures) {
            System.out.println("  FAIL " + failure);
        }
        System.exit(1);
    }

    // ===================== 假看门狗脚本 =====================

    /**
     * 假脚本：每次启动追加一行 launch（用来证明“只起了一个进程”），写 marker，
     * 然后长睡到被 destroy。参数名与真实脚本一致。
     */
    private static final String FAKE_SCRIPT = String.join("\n",
            "param(",
            "    [string]$GameDir = '',",
            "    [int]$ParentPid = 0",
            ")",
            "$dir = Join-Path $GameDir 'logs'",
            "New-Item -ItemType Directory -Force -Path $dir | Out-Null",
            "$line = 'launch childPid=' + $PID + ' parentPid=' + $ParentPid + ' gameDir=' + $GameDir",
            "[System.IO.File]::AppendAllText((Join-Path $dir 'watchdog.launches.txt'), $line + \"`n\")",
            "[System.IO.File]::WriteAllText((Join-Path $dir 'watchdog.marker'), $line + \"`n\")",
            "Start-Sleep -Seconds 60",
            "");

    // ===================== 小工具 =====================

    private static void deleteRecursively(Path path) {
        try {
            if (path == null || !Files.exists(path)) {
                return;
            }
            try (java.util.stream.Stream<Path> walk = Files.walk(path)) {
                java.util.List<Path> entries = new ArrayList<>();
                walk.forEach(entries::add);
                entries.sort((a, b) -> b.getNameCount() - a.getNameCount());
                for (Path entry : entries) {
                    try {
                        Files.deleteIfExists(entry);
                    } catch (IOException ignored) {
                        // 子进程句柄未释放时忽略，交给临时目录清理。
                    }
                }
            }
        } catch (Throwable ignored) {
            // 清理失败不影响测试结论。
        }
    }

    private static void restore(String key, String value) {        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static void check(boolean condition, String name) {
        checks++;
        if (condition) {
            System.out.println("  ok " + checks + " - " + name);
        } else {
            failures.add(name);
            System.out.println("  FAIL " + checks + " - " + name);
        }
    }

    private static boolean waitFor(Path path, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (Files.isRegularFile(path)) {
                return true;
            }
            Thread.sleep(100L);
        }
        return Files.isRegularFile(path);
    }

    private static String read(Path path) {
        try {
            return Files.isRegularFile(path)
                    ? Files.readString(path, StandardCharsets.UTF_8)
                    : "";
        } catch (IOException ignored) {
            return "";
        }
    }

    private static int launchCount(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        int count = 0;
        for (String line : text.split("\\R")) {
            if (line.startsWith("launch ")) {
                count++;
            }
        }
        return count;
    }

    private static String tokenAfter(String text, String token) {
        int index = text.indexOf(token);
        if (index < 0) {
            return "";
        }
        int start = index + token.length();
        int end = start;
        while (end < text.length()) {
            char c = text.charAt(end);
            if (c == ' ' || c == '\r' || c == '\n' || c == '\t') {
                break;
            }
            end++;
        }
        return text.substring(start, end);
    }

}
