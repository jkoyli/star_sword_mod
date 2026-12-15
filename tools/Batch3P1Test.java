import cn.autoforged.star_sword_mod_1785589476.entry.EarlyEntryProbe;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Batch 3 P-1 acceptance: independent interception baseline + T-1 prestart fallback.
 *
 * <pre>
 * javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-batch3 tools\Batch3P1Test.java
 * java -cp "build\tools-batch3;build\classes\java\main" Batch3P1Test
 * </pre>
 */
public final class Batch3P1Test {

    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        try {
            policyBaseline();
            prestartFallback();
        } catch (Throwable t) {
            failures++;
            System.out.println("[FAIL] unexpected: " + t);
            t.printStackTrace(System.out);
        }
        System.out.println((failures == 0 ? "[PASS] " : "[FAIL] ")
                + (checks - failures) + "/" + checks + " checks (Batch3P1Test)");
        if (failures != 0) {
            System.exit(1);
        }
    }

    private static void policyBaseline() {
        check("PolicyCatalog.assertDefaults empty", PolicyCatalog.assertDefaults().isEmpty());
        check("attachguard default block", "block".equals(PolicyCatalog.get("attachguard").defaultValue()));
        check("jvmtilock.mode default error",
                "error".equals(PolicyCatalog.get("jvmtilock.mode").defaultValue()));
        check("injectguard default deny",
                "deny".equals(PolicyCatalog.get("injectguard").defaultValue()));
        check("exitblock default log", "log".equals(PolicyCatalog.get("exitblock").defaultValue()));
        check("deathtrap.yield default off",
                "off".equals(PolicyCatalog.get("deathtrap.yield").defaultValue()));
        check("pluginguard.tier default 1",
                "1".equals(PolicyCatalog.get("pluginguard.tier").defaultValue()));
        for (String mode : PolicyCatalog.MODES) {
            Map<String, String> map = PolicyCatalog.modeMap(mode);
            for (String id : PolicyCatalog.BASELINE_IDS) {
                check("mode " + mode + " does not override baseline " + id, !map.containsKey(id));
            }
            check("mode " + mode + " leaves pluginguard.tier=1",
                    "1".equals(map.getOrDefault("pluginguard.tier", "1")));
            check("mode " + mode + " leaves deathtrap.yield=off",
                    "off".equals(map.getOrDefault("deathtrap.yield", "off")));
        }
    }

    private static void prestartFallback() throws Exception {
        Path tmp = Files.createTempDirectory("ss-batch3-prestart-");
        String oldDir = System.getProperty("star_sword.gamedir");
        String oldPrestart = System.getProperty("star_sword.entry.prestart");
        String oldSelected = System.getProperty("star_sword.entry.selected");
        String oldFallback = System.getProperty("star_sword.entry.fallback");
        String oldEarly = System.getProperty("star_sword.earlyentry");
        String oldOrder = System.getProperty("order.premain");
        try {
            System.setProperty("star_sword.gamedir", tmp.toString());
            System.setProperty("order.premain", "first");
            System.clearProperty("star_sword.entry.prestart");
            System.clearProperty("star_sword.entry.selected");
            System.clearProperty("star_sword.entry.fallback");
            System.setProperty("star_sword.earlyentry", "its");
            Class<?> type = Class.forName(
                    "cn.autoforged.star_sword_mod_1785589476.entry.EntryEarlyAttach");
            Method start = type.getDeclaredMethod("startIfEnabled", String.class);
            start.setAccessible(true);
            start.invoke(null, "its");
            long deadline = System.currentTimeMillis() + 4000L;
            String state = System.getProperty("star_sword.entry.prestart", "");
            while (System.currentTimeMillis() < deadline && !"fail".equals(state)) {
                Thread.sleep(50L);
                state = System.getProperty("star_sword.entry.prestart", "");
            }
            check("prestart reaches fail without mods/main jar", "fail".equals(state));
            check("prestart selected=its", "its".equals(System.getProperty("star_sword.entry.selected")));
            String fallback = System.getProperty("star_sword.entry.fallback", "");
            check("prestart writes fallback reason", !fallback.isBlank());
            check("fallback reason is main-jar-not-found",
                    "main-jar-not-found".equals(fallback));
            String status = EarlyEntryProbe.statusLine();
            check("probe status has entry.selected=its", status.contains("entry.selected=its"));
            check("probe status has entry.fallback", status.contains("entry.fallback=" + fallback));
            check("probe status order.premain=first", status.contains("order.premain=first"));
            Path log = tmp.resolve("logs/star_sword_entry.log");
            check("entry log written", Files.isRegularFile(log));
            if (Files.isRegularFile(log)) {
                String text = Files.readString(log, StandardCharsets.UTF_8);
                check("entry log records selected=its", text.contains("entry.selected=its"));
                check("entry log records fallback reason=",
                        text.contains("entry.fallback reason=" + fallback));
            }
        } finally {
            restore("star_sword.gamedir", oldDir);
            restore("star_sword.entry.prestart", oldPrestart);
            restore("star_sword.entry.selected", oldSelected);
            restore("star_sword.entry.fallback", oldFallback);
            restore("star_sword.earlyentry", oldEarly);
            restore("order.premain", oldOrder);
            deleteTree(tmp);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static void deleteTree(Path root) {
        try (var stream = Files.walk(root)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Throwable ignored) {
                    // best effort cleanup
                }
            });
        } catch (Throwable ignored) {
            // best effort cleanup
        }
    }

    private static void check(String name, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("[ OK ] " + name);
        } else {
            failures++;
            System.out.println("[FAIL] " + name);
        }
    }
}
