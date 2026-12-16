package cn.autoforged.star_sword_early;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Offline tests for {@link EarlyExecGuard} (experiment 2).
 *
 * Test class is deliberately in package {@code cn.autoforged.star_sword_early} so its own
 * frames count as "self" (our own code is allowed to spawn helper processes / exit).
 * A fake third-party class is compiled into a directory whose path contains {@code mods/}
 * and loaded with a URLClassLoader to simulate a mods-origin caller.
 *
 * Run: java -cp "build/tools-test;build/classes/java/early" \
 *          cn.autoforged.star_sword_early.EarlyExecGuardTest
 */
public final class EarlyExecGuardTest {

    private static int passed;
    private static int failed;

    private static void check(String label, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[PASS] " + label);
        } else {
            failed++;
            System.out.println("[FAIL] " + label);
        }
    }

    @SuppressWarnings("removal")
    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("starsword-earlyguard-test");
        Path mods = tmp.resolve("mods");
        Path fakeDir = mods.resolve("fake");
        Files.createDirectories(fakeDir);

        String source = "package fake;\n"
                + "@SuppressWarnings(\"removal\")\n"
                + "public final class FakeMod {\n"
                + "  public static String tryExec() {\n"
                + "    try {\n"
                + "      Process p = new ProcessBuilder(\"cmd.exe\", \"/c\", \"exit\", \"0\").start();\n"
                + "      p.waitFor();\n"
                + "      return \"allowed\";\n"
                + "    } catch (Throwable t) { return t.getClass().getName(); }\n"
                + "  }\n"
                + "  public static String tryExit() {\n"
                + "    try {\n"
                + "      SecurityManager sm = System.getSecurityManager();\n"
                + "      if (sm == null) { return \"no-sm\"; }\n"
                + "      sm.checkExit(0);\n"
                + "      return \"allowed\";\n"
                + "    } catch (Throwable t) { return t.getClass().getName(); }\n"
                + "  }\n"
                + "}\n";
        Path srcFile = fakeDir.resolve("FakeMod.java");
        Files.writeString(srcFile, source, StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        check("jdk compiler available", compiler != null);
        if (compiler != null) {
            int rc = compiler.run(null, null, null, "-d", mods.toString(), srcFile.toString());
            check("fake mod compiled", rc == 0);
        }

        String previousGameDir = System.getProperty("star_sword.gamedir");
        System.setProperty("star_sword.gamedir", tmp.toString());
        try {
            System.clearProperty(EarlyExecGuard.PROP_ENABLED);
            System.clearProperty(EarlyExecGuard.PROP_WINDOW_SEC);

            // 1) default is ON (protect by default); default window = 0 (no auto-disarm, whole session).
            check("default enabled", EarlyExecGuard.enabled());
            check("default window never auto-disarms", EarlyExecGuard.windowSeconds() == 0);
            check("no security manager before install", System.getSecurityManager() == null);
            EarlyExecGuard.installIfEnabled();
            check("default installs guard",
                    EarlyExecGuard.isInstalled() && System.getSecurityManager() != null);
            EarlyExecGuard.disarm("test-default");
            check("default guard can be disarmed",
                    System.getSecurityManager() == null && !EarlyExecGuard.isInstalled());

            // 1b) Java agent premain entry installs the same default guard.
            EarlyPremain.premain(null);
            check("premain installs guard",
                    EarlyExecGuard.isInstalled() && System.getSecurityManager() != null);
            EarlyExecGuard.disarm("test-premain");
            check("premain guard can be disarmed",
                    System.getSecurityManager() == null && !EarlyExecGuard.isInstalled());

            // 2) switch parsing (off/false/0/no disable; on/true/1 enable).
            System.setProperty(EarlyExecGuard.PROP_ENABLED, "on");
            check("enabled=on", EarlyExecGuard.enabled());
            System.setProperty(EarlyExecGuard.PROP_ENABLED, "true");
            check("enabled=true", EarlyExecGuard.enabled());
            System.setProperty(EarlyExecGuard.PROP_ENABLED, "1");
            check("enabled=1", EarlyExecGuard.enabled());
            System.setProperty(EarlyExecGuard.PROP_ENABLED, "false");
            check("enabled=false", !EarlyExecGuard.enabled());
            System.setProperty(EarlyExecGuard.PROP_ENABLED, "0");
            check("enabled=0", !EarlyExecGuard.enabled());
            System.setProperty(EarlyExecGuard.PROP_ENABLED, "off");
            check("enabled=off", !EarlyExecGuard.enabled());

            // 3) install with a long window.
            System.setProperty(EarlyExecGuard.PROP_ENABLED, "on");
            System.setProperty(EarlyExecGuard.PROP_WINDOW_SEC, "60");
            EarlyExecGuard.installIfEnabled();
            check("guard installed", EarlyExecGuard.isInstalled() && System.getSecurityManager() != null);
            check("window open", EarlyExecGuard.isWindowOpen());

            // 4) self (this package) may spawn processes and call checkExit.
            Process self = new ProcessBuilder("cmd.exe", "/c", "exit", "0").start();
            self.waitFor();
            check("self exec allowed", self.exitValue() == 0);
            boolean selfExitAllowed = true;
            try {
                System.getSecurityManager().checkExit(0);
            } catch (SecurityException denied) {
                selfExitAllowed = false;
            }
            check("self checkExit allowed", selfExitAllowed);

            // 5) mods-origin caller is blocked for exec and exit.
            URLClassLoader loader = new URLClassLoader(new URL[]{mods.toUri().toURL()},
                    EarlyExecGuardTest.class.getClassLoader());
            Class<?> fake = loader.loadClass("fake.FakeMod");
            Method tryExec = fake.getMethod("tryExec");
            Method tryExit = fake.getMethod("tryExit");
            String execResult = String.valueOf(tryExec.invoke(null));
            check("mods caller exec blocked", execResult.contains("SecurityException"));
            String exitResult = String.valueOf(tryExit.invoke(null));
            check("mods caller exit blocked", exitResult.contains("SecurityException"));

            // 6) blocked call stack is recorded.
            Path log = tmp.resolve(EarlyExecGuard.LOG_RELATIVE);
            check("guard log exists", Files.isRegularFile(log));
            String logText = Files.isRegularFile(log) ? Files.readString(log, StandardCharsets.UTF_8) : "";
            check("guard log records blocked exec", logText.contains("blocked=exec"));
            check("guard log records blocked exit", logText.contains("blocked=exit"));
            check("guard log records caller", logText.contains("caller=fake.FakeMod#"));

            // 7) install is idempotent.
            SecurityManager installed = System.getSecurityManager();
            EarlyExecGuard.installIfEnabled();
            check("install idempotent", System.getSecurityManager() == installed);

            // 8) disarm removes the guard and restores normal behavior.
            EarlyExecGuard.disarm("test");
            check("guard disarmed", System.getSecurityManager() == null && !EarlyExecGuard.isInstalled());
            String afterDisarm = String.valueOf(tryExec.invoke(null));
            check("mods caller exec allowed after disarm", "allowed".equals(afterDisarm));

            // 9) window auto-expiry.
            System.setProperty(EarlyExecGuard.PROP_WINDOW_SEC, "1");
            EarlyExecGuard.installIfEnabled();
            check("guard reinstalled", EarlyExecGuard.isInstalled());
            long deadline = System.currentTimeMillis() + 6000L;
            while (System.currentTimeMillis() < deadline && System.getSecurityManager() != null) {
                Thread.sleep(50L);
            }
            check("window auto-disarmed after expiry",
                    System.getSecurityManager() == null && !EarlyExecGuard.isInstalled());

            // 10) off switch does not install.
            System.setProperty(EarlyExecGuard.PROP_WINDOW_SEC, "60");
            System.setProperty(EarlyExecGuard.PROP_ENABLED, "off");
            EarlyExecGuard.installIfEnabled();
            check("off does not install", System.getSecurityManager() == null);

            // 11) earlyentry=off suppresses installation even when the guard switch is on.
            System.setProperty(EarlyExecGuard.PROP_ENABLED, "on");
            System.setProperty("star_sword.earlyentry", "off");
            EarlyExecGuard.installIfEnabled();
            check("earlyentry=off suppresses guard", System.getSecurityManager() == null);
            System.clearProperty("star_sword.earlyentry");
        } finally {
            EarlyExecGuard.disarm("test-cleanup");
            System.clearProperty(EarlyExecGuard.PROP_ENABLED);
            System.clearProperty(EarlyExecGuard.PROP_WINDOW_SEC);
            System.clearProperty("star_sword.earlyentry");
            if (previousGameDir == null) {
                System.clearProperty("star_sword.gamedir");
            } else {
                System.setProperty("star_sword.gamedir", previousGameDir);
            }
            try (Stream<Path> walk = Files.walk(tmp)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Throwable ignored) {
                        // best effort
                    }
                });
            } catch (Throwable ignored) {
                // best effort
            }
        }

        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }
}
