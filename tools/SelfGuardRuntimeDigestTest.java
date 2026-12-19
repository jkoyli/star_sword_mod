import cn.autoforged.star_sword_mod_1785589476.selfguard.SelfGuard;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SelfGuard 运行期指纹路径的纯 JDK 离线测试。
 *
 * <p>覆盖：
 * <ul>
 *   <li>首次 check 捕获运行期指纹基线；资源字节不变、运行期指纹变化可判 tamper；</li>
 *   <li>restore 模式：资源字节不变但运行期指纹恢复后才算 restored；</li>
 *   <li>ManagedServerPlayer 由 agent 修复：SelfGuard 只记录，restore 必须委托；</li>
 *   <li>默认关键类清册包含身份/数据层关键类；</li>
 *   <li>运行期来源不可用时回落到资源字节比较，不把“不可回读”误报为 tamper。</li>
 * </ul>
 *
 * <p>运行：
 * {@code javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-selfguard-digest tools\SelfGuardRuntimeDigestTest.java}
 * {@code java -cp "build\tools-selfguard-digest;build\classes\java\main" SelfGuardRuntimeDigestTest}
 */
public final class SelfGuardRuntimeDigestTest {

    private static final String FAKE = "fixture.Fake";
    private static final String MANAGED =
            "cn.autoforged.star_sword_mod_1785589476.selfguard.identity.ManagedServerPlayer";
    private static int checks;
    private static final List<String> FAILURES = new ArrayList<>();

    private SelfGuardRuntimeDigestTest() {
    }

    public static void main(String[] args) throws Exception {
        byte[] classBytes;
        try (InputStream in = SelfGuardRuntimeDigestTest.class
                .getResourceAsStream("SelfGuardRuntimeDigestTest.class")) {
            if (in == null) {
                throw new IllegalStateException("test class resource missing");
            }
            classBytes = in.readAllBytes();
        }
        Path work = Files.createTempDirectory("selfguard-runtime-digest-");
        try {
            runtimeTamperAndRestore(work, classBytes);
            managedIsAgentOwned(work, classBytes);
            unavailableSourceFallsBack(work, classBytes);
            defaultListCoversKeyClasses();
        } finally {
            deleteTree(work);
        }
        System.out.println("checks=" + checks + " failures=" + FAILURES.size());
        if (FAILURES.isEmpty()) {
            System.out.println("SELFGUARD RUNTIME DIGEST OK (" + checks + " checks)");
        } else {
            System.out.println("SELFGUARD RUNTIME DIGEST FAIL (" + FAILURES.size() + "/" + checks + ")");
            for (String failure : FAILURES) {
                System.out.println("  - " + failure);
            }
            System.exit(1);
        }
    }

    private static void runtimeTamperAndRestore(Path dir, byte[] classBytes) throws Exception {
        MapLoader loader = new MapLoader();
        loader.put(FAKE, classBytes);
        FakeSource source = new FakeSource();
        String baseDigest = "a".repeat(64);
        String tamperedDigest = "b".repeat(64);
        source.put(FAKE, baseDigest);

        List<String> logs = new ArrayList<>();
        SelfGuard guard = new SelfGuard(loader, dir.resolve("baseline.tsv"), null, logs::add,
                SelfGuard.MODE_REPORT, List.of(FAKE), null).runtimeDigestSource(source);
        eq("captureBaseline", 1, guard.captureBaseline(loader));
        eq("clean check", 0, guard.check().tampered());
        eq("runtime baseline captured", 1, guard.runtimeDigestBaselineCount());

        source.put(FAKE, tamperedDigest);
        SelfGuard.CheckResult tampered = guard.check();
        eq("runtime tamper detected while resource unchanged", 1, tampered.tampered());
        check("resource stayed unchanged", java.util.Arrays.equals(classBytes, loader.bytes(FAKE)));
        contains("runtime tamper source tagged", logs,
                "selfguard.tampered class=" + FAKE);
        contains("runtime tamper includes expected/actual", logs,
                "expected=" + baseDigest + " actual=" + tamperedDigest);

        // restore 通路：资源字节没变，但运行期指纹被 restorer 恢复成基线才算 restored。
        MapLoader restoreLoader = new MapLoader();
        restoreLoader.put(FAKE, classBytes);
        FakeSource restoreSource = new FakeSource();
        restoreSource.put(FAKE, baseDigest);
        List<String> restoreLogs = new ArrayList<>();
        int[] restoreCalls = {0};
        SelfGuard.Restorer restorer = (className, standardBytes) -> {
            restoreCalls[0]++;
            restoreSource.put(className, baseDigest);
            return true;
        };
        SelfGuard restoring = new SelfGuard(restoreLoader, dir.resolve("restore-baseline.tsv"), null,
                restoreLogs::add, SelfGuard.MODE_RESTORE, List.of(FAKE), restorer)
                .runtimeDigestSource(restoreSource);
        restoring.captureBaseline(restoreLoader);
        eq("restore baseline clean", 0, restoring.check().tampered());
        restoreSource.put(FAKE, tamperedDigest);
        SelfGuard.CheckResult restored = restoring.check();
        eq("restore sees tamper", 1, restored.tampered());
        eq("restore verified via runtime digest", 1, restored.restored());
        eq("restorer called once", 1, restoreCalls[0]);
        contains("restore success log", restoreLogs, "selfguard.restored class=" + FAKE);
    }

    private static void managedIsAgentOwned(Path dir, byte[] classBytes) throws Exception {
        MapLoader loader = new MapLoader();
        loader.put(MANAGED, classBytes);
        FakeSource source = new FakeSource();
        String baseDigest = "c".repeat(64);
        source.put(MANAGED, baseDigest);
        List<String> logs = new ArrayList<>();
        int[] restoreCalls = {0};
        SelfGuard guard = new SelfGuard(loader, dir.resolve("managed-baseline.tsv"), null, logs::add,
                SelfGuard.MODE_RESTORE, List.of(MANAGED), (name, bytes) -> {
                    restoreCalls[0]++;
                    return false;
                }).runtimeDigestSource(source);
        guard.captureBaseline(loader);
        eq("managed clean", 0, guard.check().tampered());
        source.put(MANAGED, "d".repeat(64));
        SelfGuard.CheckResult result = guard.check();
        eq("managed runtime tamper detected", 1, result.tampered());
        eq("managed restore delegated (not called)", 0, restoreCalls[0]);
        eq("managed not counted as restored", 0, result.restored());
        contains("managed delegated logged", logs, "selfguard.restore.delegated class=" + MANAGED);
    }

    private static void unavailableSourceFallsBack(Path dir, byte[] classBytes) throws Exception {
        MapLoader loader = new MapLoader();
        loader.put(FAKE, classBytes);
        List<String> logs = new ArrayList<>();
        FakeSource source = new FakeSource();
        SelfGuard guard = new SelfGuard(loader, dir.resolve("unavailable-baseline.tsv"), null,
                logs::add, SelfGuard.MODE_REPORT, List.of(FAKE), null)
                .runtimeDigestSource(source);
        guard.captureBaseline(loader);
        eq("unavailable source: resource clean", 0, guard.check().tampered());
        check("unavailable source logs fallback", logs.stream().anyMatch(
                line -> line.startsWith("selfguard.runtime.unavailable") || line.startsWith("selfguard.runtime.error")));
        contains("resource baseline still captured", logs, "selfguard.baseline.captured");
    }

    private static void defaultListCoversKeyClasses() {
        List<String> list = SelfGuard.DEFAULT_CRITICAL_CLASSES;
        for (String name : List.of(
                "cn.autoforged.star_sword_mod_1785589476.selfguard.identity.PlayerIdentityGuard",
                "cn.autoforged.star_sword_mod_1785589476.selfguard.identity.ObjectClassSwap",
                "cn.autoforged.star_sword_mod_1785589476.selfguard.identity.ManagedServerPlayer",
                "cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense",
                "cn.autoforged.star_sword_mod_1785589476.hijack.authority.HealthDataItemProxy",
                "cn.autoforged.star_sword_mod_1785589476.hijack.authority.HealthAuthority",
                "cn.autoforged.star_sword_mod_1785589476.helper.SwordGuard")) {
            check("default critical list contains " + name, list.contains(name));
        }
    }

    // ===================== fixtures =====================

    private static final class MapLoader extends ClassLoader {
        private final Map<String, byte[]> resources = new LinkedHashMap<>();

        MapLoader() {
            super(SelfGuardRuntimeDigestTest.class.getClassLoader());
        }

        void put(String className, byte[] bytes) {
            resources.put(className.replace('.', '/') + ".class", bytes);
        }

        byte[] bytes(String className) {
            return resources.get(className.replace('.', '/') + ".class");
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            byte[] bytes = resources.get(name);
            return bytes == null ? null : new ByteArrayInputStream(bytes);
        }
    }

    private static final class FakeSource implements SelfGuard.RuntimeDigestSource {
        private final Map<String, String> values = new LinkedHashMap<>();

        void put(String className, String digest) {
            values.put(className, digest);
        }

        @Override
        public Map<String, String> digests(Collection<String> classNames) {
            Map<String, String> out = new LinkedHashMap<>();
            for (String className : classNames) {
                String digest = values.get(className);
                if (digest != null) {
                    out.put(className, digest);
                }
            }
            return out;
        }
    }

    // ===================== assertions =====================

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            FAILURES.add(name);
            System.out.println("FAIL: " + name);
        }
    }

    private static void eq(String name, Object expected, Object actual) {
        check(name + " (expected=" + expected + ", actual=" + actual + ")",
                java.util.Objects.equals(expected, actual));
    }

    private static void contains(String name, List<String> lines, String needle) {
        check(name + " (needle=" + needle + ")", lines.stream().anyMatch(line -> line.contains(needle)));
    }

    private static void deleteTree(Path root) {
        try (var paths = Files.walk(root)) {
            paths.sorted((a, b) -> b.getNameCount() - a.getNameCount())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                        }
                    });
        } catch (IOException ignored) {
        }
    }
}
