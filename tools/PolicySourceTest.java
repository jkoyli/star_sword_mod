import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyResolver;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyStatus;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 批次 1-2 独立离线自测：policy.json 来源路径/mtime、缺失/坏 JSON/未知档位、
 * 字段回落 {@code policy.diff}、{@code mods/config} 误放提示，以及 state.tsv 的来源键。
 *
 * <p>编译：{@code javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-test tools\PolicySourceTest.java}
 * <br>运行：{@code java -cp "build\tools-test;build\classes\java\main" PolicySourceTest}
 */
public final class PolicySourceTest {

    private static int checks;
    private static int failures;
    private static Path root;
    private static Path logFile;
    private static String previousLogProperty;

    public static void main(String[] args) throws Exception {
        root = Files.createTempDirectory("policy-source-test");
        logFile = root.resolve("logs/star_sword_policy.log");
        previousLogProperty = System.getProperty("star_sword.policy.log");
        System.setProperty("star_sword.policy.log", logFile.toString());
        try {
            missing();
            badJson();
            unknownMode();
            uppercaseModeWithUnknownSwitch();
            fieldFallback();
            badValue();
            misplacedModsConfig();
            legacyStateCompatibility();
        } finally {
            if (previousLogProperty == null) {
                System.clearProperty("star_sword.policy.log");
            } else {
                System.setProperty("star_sword.policy.log", previousLogProperty);
            }
            deleteTree(root);
        }
        System.out.println();
        System.out.println(checks + " checks (" + failures + " failed)");
        if (failures > 0) {
            System.exit(1);
        }
    }

    private static void missing() throws Exception {
        section("missing");
        resetLog();
        PolicyStore store = store("missing");
        PolicyStore.LoadResult loaded = store.load();
        check("missing.notInvalid", !loaded.invalid());
        check("missing.flag", loaded.missing());
        eq("missing.sourceExists", false, loaded.sourceExists());
        eq("missing.sourcePath", store.policyFile().toAbsolutePath().normalize(),
                loaded.sourcePath());
        eq("missing.mtime", 0L, loaded.sourceMtimeMillis());

        PolicyRuntime.Snapshot snapshot = reload(store);
        eq("missing.snapshot.sourceExists", false, snapshot.sourceExists());
        String log = readLog();
        check("missing.log.path", log.contains("policy.source.missing path="
                + policyPath(store) + " action=use-defaults"));
        check("missing.log.sourceLine", log.contains("policy.source path=" + policyPath(store)
                + " exists=0 mtime=0 state=missing"));

        Map<String, String> state = store.readState();
        eq("missing.state.source.path", policyPath(store), state.get("source.path"));
        eq("missing.state.source.exists", "0", state.get("source.exists"));
        eq("missing.state.source.mtime", "0", state.get("source.mtime"));
    }

    private static void badJson() throws Exception {
        section("badJson");
        resetLog();
        PolicyStore store = store("bad-json");
        writePolicy(store, "{this is not json");
        PolicyStore.LoadResult loaded = store.load();
        check("badJson.invalid", loaded.invalid());
        check("badJson.sourceExists", loaded.sourceExists());
        check("badJson.noDiff", loaded.diffs().isEmpty());

        PolicyRuntime.Snapshot snapshot = reload(store);
        check("badJson.snapshotInvalid", snapshot.invalid());
        String log = readLog();
        check("badJson.log.invalid", log.contains("policy.invalid path=" + policyPath(store))
                && log.contains("error=") && log.contains("fallback=coexist"));
        check("badJson.log.sourceState", log.contains("state=invalid"));
    }

    private static void unknownMode() throws Exception {
        section("unknownMode");
        resetLog();
        PolicyStore store = store("unknown-mode");
        writePolicy(store, "{\"version\":1,\"mode\":\"chaos\",\"override\":{},"
                + "\"pluginguardTargets\":[]}");
        PolicyStore.LoadResult loaded = store.load();
        check("unknownMode.invalid", loaded.invalid());
        check("unknownMode.diffMode", hasDiff(loaded.diffs(), "policy.mode", "chaos", "coexist",
                "unknown-mode"));

        PolicyRuntime.Snapshot snapshot = reload(store);
        check("unknownMode.snapshotDiff", hasDiff(snapshot.diffs(), "policy.mode", "chaos",
                "coexist", "unknown-mode"));
        String log = readLog();
        check("unknownMode.log.diff", log.contains(
                "policy.diff id=policy.mode declared=chaos effective=coexist reason=unknown-mode"));
    }

    private static void uppercaseModeWithUnknownSwitch() throws Exception {
        section("uppercaseMode+unknownSwitch");
        resetLog();
        PolicyStore store = store("uppercase-mode-unknown-switch");
        writePolicy(store, "{\"version\":1,\"mode\":\"COEXIST\","
                + "\"override\":{\"not_a_switch\":\"1\"},\"pluginguardTargets\":[]}");
        PolicyStore.LoadResult loaded = store.load();
        check("uppercaseMode.invalid", loaded.invalid());
        check("uppercaseMode.notReportedAsUnknownMode",
                loaded.diffs().stream().noneMatch(d -> "policy.mode".equals(d.id())));
        PolicyRuntime.Snapshot snapshot = reload(store);
        check("uppercaseMode.snapshotNotUnknownMode",
                snapshot.diffs().stream().noneMatch(d -> "policy.mode".equals(d.id())));
    }

    private static void fieldFallback() throws Exception {
        section("fieldFallback");
        resetLog();
        PolicyStore store = store("field-fallback");
        writePolicy(store, "{\"version\":1,\"mode\":\"coexist\","
                + "\"override\":{\"s3\":\"enforce\"},\"pluginguardTargets\":[]}");
        PolicyStore.LoadResult loaded = store.load();
        check("fieldFallback.notInvalid", !loaded.invalid());
        check("fieldFallback.diff", hasDiff(loaded.diffs(), "s3", "enforce", "dryrun",
                "coexist-no-active-clear"));

        PolicyRuntime.Snapshot snapshot = reload(store);
        eq("fieldFallback.value", "dryrun", snapshot.value("s3"));
        check("fieldFallback.snapshotDiff", hasDiff(snapshot.diffs(), "s3", "enforce",
                "dryrun", "coexist-no-active-clear"));
        String log = readLog();
        check("fieldFallback.log.diff", log.contains(
                "policy.diff id=s3 declared=enforce effective=dryrun reason=coexist-no-active-clear"));
        List<String> status = PolicyStatus.describe(snapshot);
        check("fieldFallback.status.diff", status.stream().anyMatch(line ->
                line.startsWith("policy.diff id=s3 ")));
        check("fieldFallback.status.source", status.stream().anyMatch(line ->
                line.startsWith("policy.source=" + policyPath(store) + " exists=1 ")));

        Map<String, String> state = store.readState();
        eq("fieldFallback.state.source.path", policyPath(store), state.get("source.path"));
        eq("fieldFallback.state.source.exists", "1", state.get("source.exists"));
        eq("fieldFallback.state.source.mtime", String.valueOf(loaded.sourceMtimeMillis()),
                state.get("source.mtime"));
    }

    private static void badValue() throws Exception {
        section("badValue");
        resetLog();
        PolicyStore store = store("bad-value");
        writePolicy(store, "{\"version\":1,\"mode\":\"coexist\","
                + "\"override\":{\"attachguard\":\"banana\"},\"pluginguardTargets\":[]}");
        PolicyStore.LoadResult loaded = store.load();
        check("badValue.invalid", loaded.invalid());
        check("badValue.diff", hasDiff(loaded.diffs(), "attachguard", "banana", "audit",
                "bad-value"));

        PolicyRuntime.Snapshot snapshot = reload(store);
        check("badValue.snapshotDiff", hasDiff(snapshot.diffs(), "attachguard", "banana",
                "audit", "bad-value"));
        String log = readLog();
        check("badValue.log.diff", log.contains(
                "policy.diff id=attachguard declared=banana effective=audit reason=bad-value"));
    }

    private static void misplacedModsConfig() throws Exception {
        section("misplacedModsConfig");
        resetLog();
        Path gameDir = root.resolve("misplaced");
        PolicyStore store = new PolicyStore(gameDir.resolve("config/star_sword"));
        Path misplaced = gameDir.resolve("mods/config/star_sword/policy.json");
        Files.createDirectories(misplaced.getParent());
        Files.writeString(misplaced, PolicyDocument.defaults().toJson(), StandardCharsets.UTF_8);

        PolicyStore.LoadResult loaded = store.load();
        eq("misplaced.path", misplaced.toAbsolutePath().normalize(), loaded.misplacedPath());
        check("misplaced.expectedMissing", loaded.missing());
        reload(store);
        String log = readLog();
        check("misplaced.log", log.contains("policy.source misplaced found="
                + misplaced.toAbsolutePath().normalize() + " expected=" + policyPath(store)
                + " action=not-read"));
    }

    private static void legacyStateCompatibility() throws Exception {
        section("legacyState");
        PolicyStore store = store("legacy-state");
        PolicyDocument document = PolicyDocument.defaults();
        PolicyResolver.Result resolved = PolicyResolver.resolve(document);
        store.writeState(document, resolved, PolicyRuntime.ORDER_LATER, 0);
        Map<String, String> state = store.readState();
        check("legacy.noSourceKeys", !state.containsKey("source.path")
                && !state.containsKey("source.mtime"));
    }

    // ---------------------------------------------------------------- helpers

    private static PolicyStore store(String name) {
        return new PolicyStore(root.resolve(name).resolve("config/star_sword"));
    }

    private static String policyPath(PolicyStore store) {
        return store.policyFile().toAbsolutePath().normalize().toString();
    }

    private static void writePolicy(PolicyStore store, String text) throws IOException {
        Path file = store.policyFile();
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private static PolicyRuntime.Snapshot reload(PolicyStore store) {
        PolicyRuntime runtime = new PolicyRuntime(store);
        try {
            return runtime.reloadNow();
        } finally {
            runtime.stop();
        }
    }

    private static void resetLog() throws IOException {
        Files.deleteIfExists(logFile);
    }

    private static String readLog() throws IOException {
        return Files.isRegularFile(logFile)
                ? Files.readString(logFile, StandardCharsets.UTF_8) : "";
    }

    private static boolean hasDiff(List<PolicyStore.FieldDiff> diffs, String id, String declared,
                                   String effective, String reason) {
        for (PolicyStore.FieldDiff diff : diffs) {
            if (id.equals(diff.id()) && declared.equals(diff.declared())
                    && effective.equals(diff.effective()) && reason.equals(diff.reason())) {
                return true;
            }
        }
        return false;
    }

    private static void section(String name) {
        System.out.println("== " + name + " ==");
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL " + name);
        }
    }

    private static void eq(String name, Object expected, Object actual) {
        checks++;
        if (!java.util.Objects.equals(expected, actual)) {
            failures++;
            System.out.println("FAIL " + name + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // best effort temp cleanup
                }
            });
        }
    }
}
