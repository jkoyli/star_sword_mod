import cn.autoforged.star_sword_mod_1785589476.admission.AdmissionExecutor;
import cn.autoforged.star_sword_mod_1785589476.admission.AdmissionHold;
import cn.autoforged.star_sword_mod_1785589476.admission.AdmissionPolicy;
import cn.autoforged.star_sword_mod_1785589476.admission.AdmissionRateLimiter;
import cn.autoforged.star_sword_mod_1785589476.admission.AdmissionRecord;
import cn.autoforged.star_sword_mod_1785589476.admission.AdmissionRuntime;
import cn.autoforged.star_sword_mod_1785589476.admission.AdmissionScanner;
import cn.autoforged.star_sword_mod_1785589476.admission.AdmissionVector;
import cn.autoforged.star_sword_mod_1785589476.admission.AdmissionWhitelist;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * P3 准入制离线回归（T1–T8，纯 JDK）。
 *
 * <p>用合成 jar（zip 里写最小 entry，class 字节故意不是合法 class）验证：
 * 扫描/哈希/白名单/向量计划/执行顺序/同 tick 校验/限速/trust 撤销/learn=off。
 * 动作全部通过 {@link FakeAction} 注入，不碰原生通道、ASM、Minecraft。
 *
 * <pre>
 * javac -encoding UTF-8 -d build\admission-test -cp "build\classes\java\main;build\tools-test" ^
 *       -sourcepath src\main\java tools\AdmissionTest.java
 * java -cp "build\admission-test;build\classes\java\main" AdmissionTest
 * </pre>
 */
public final class AdmissionTest {

    private static int checks;
    private static int failures;
    private static Path root;

    private AdmissionTest() {
    }

    public static void main(String[] args) throws Exception {
        root = Files.createTempDirectory("star-sword-admission");
        AdmissionHold.resetForTest();
        try {
            t1UnauthorizedJarRunsAllVectors();
            t2WhitelistZeroAction();
            t3PlatformLoaderZeroAction();
            t4TrustRevokesV2ToV9ButV1Stays();
            t5RateLimitThreeThenNextRound();
            t6SameTickVerificationAndIsolation();
            t7LearnOffStopsNewActions();
            t8SelfAndPlatformNegative();
        } finally {
            AdmissionHold.resetForTest();
        }

        System.out.println("AdmissionTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("ADMISSION TEST OK (" + checks + " checks)");
    }

    // ---------------------------------------------------------------- T1

    private static void t1UnauthorizedJarRunsAllVectors() throws Exception {
        Path mods = modsDir("t1");
        Path jar = syntheticJar(mods, "evil.jar",
                List.of("com/evil/ReflectAgent", "com/evil/TickLoop", "com/evil/DeathScreen",
                        "com/evil/EntityEntry", "com/evil/EventHandler",
                        "com/evil/TransformerAgent"),
                Map.of("META-INF/services/com.example.Service", "com.evil.Provider"));
        List<String> lines = new ArrayList<>();
        FakeProbe probe = new FakeProbe();
        AdmissionScanner scanner = scanner(mods, probe, lines);
        AdmissionScanner.ScanReport report = scanner.scanOnce();

        check("T1 扫描出 1 个未授权 jar", report.deniedCount() == 1);
        AdmissionRecord record = report.denied().get(0);
        check("T1 类清单非空", record.classes().size() >= 6);
        check("T1 向量计划 11 项", record.plan().vectors().size() == 11);
        check("T1 deny 日志字段完整", lines.stream().anyMatch(line ->
                line.startsWith("admission.deny jar=")
                        && line.contains(" sha12=" + record.sha12() + " ")
                        && line.contains("reason=not-whitelisted ")
                        && line.contains("vectors=" + AdmissionVector.planIds())));
        check("T1 sha12 是 sha256 前 12 位",
                record.sha256().startsWith(record.sha12()) && record.sha12().length() == 12);

        FakeAction action = new FakeAction();
        AdmissionExecutor executor = new AdmissionExecutor(action, lines::add);
        AdmissionExecutor.Execution execution = executor.execute(record);

        check("T1 按固定顺序执行 10 个动作向量", execution.executed().equals(
                List.of(AdmissionVector.V9, AdmissionVector.V8, AdmissionVector.V4,
                        AdmissionVector.V5, AdmissionVector.V1, AdmissionVector.V2,
                        AdmissionVector.V3, AdmissionVector.V6, AdmissionVector.V7,
                        AdmissionVector.V11)));
        check("T1 V10 只记 RECORD_ONLY", execution.skipped() == 1
                && !record.executed(AdmissionVector.V10));
        check("T1 全部向量无失败", execution.failed() == 0 && execution.ok() == 10);
        check("T1 V1 标记为进程内不可逆", execution.v1Hollowed()
                && AdmissionVector.V1.irreversibleInProcess());
        check("T1 V1 回滚文本存在", !AdmissionVector.V1.rollback().isBlank()
                && !AdmissionVector.V1.irreversibleReason().isBlank());
    }

    // ---------------------------------------------------------------- T2

    private static void t2WhitelistZeroAction() throws Exception {
        Path mods = modsDir("t2");
        Path w2 = syntheticJar(mods, "self.jar", List.of("com/self/Agent"), Map.of());
        Path w1 = syntheticJar(mods, "platform.jar", List.of("com/plat/LauncherThing"), Map.of());
        Path w3 = syntheticJar(mods, "trusted.jar", List.of("com/trusted/Thing"), Map.of());

        FakeProbe probe = new FakeProbe();
        probe.self.add(file(w2));
        probe.platformJars.add(file(w1));
        probe.trusted.add(file(w3));
        List<String> lines = new ArrayList<>();
        AdmissionScanner scanner = scanner(mods, probe, lines);
        scanner.scanOnce();

        Map<String, AdmissionRecord> byName = new LinkedHashMap<>();
        for (AdmissionRecord record : scanner.records()) {
            byName.put(record.jar().getFileName().toString(), record);
        }
        check("T2 W1 平台命中", byName.containsKey("platform.jar")
                && byName.get("platform.jar").whitelist().reason().equals("W1"));
        check("T2 W2 自我命中", byName.containsKey("self.jar")
                && byName.get("self.jar").whitelist().reason().equals("W2"));
        check("T2 W3 信任命中", byName.containsKey("trusted.jar")
                && byName.get("trusted.jar").whitelist().reason().equals("W3"));
        check("T2 白名单 jar 不产生未授权", scanner.deniedRecords().isEmpty());

        FakeAction action = new FakeAction();
        AdmissionExecutor executor = new AdmissionExecutor(action, lines::add);
        AdmissionRuntime runtime = runtime(scanner, executor, AdmissionPolicy.of(3, "auto"),
                new AdmissionRateLimiter(), lines, () -> System.currentTimeMillis());
        AdmissionRuntime.RunReport run = runtime.runOnce();
        check("T2 W1/W2/W3 零动作", run.executed() == 0 && action.executed.isEmpty());
    }

    // ---------------------------------------------------------------- T3

    private static void t3PlatformLoaderZeroAction() throws Exception {
        Path mods = modsDir("t3");
        syntheticJar(mods, "platform-in-mods.jar",
                List.of("net/minecraft/client/gui/screens/DeathScreen"), Map.of());
        List<String> lines = new ArrayList<>();
        AdmissionScanner scanner = new AdmissionScanner(mods, AdmissionWhitelist.DEFAULT,
                new AdmissionScanner.DefaultJarReader(), lines::add);
        AdmissionScanner.ScanReport report = scanner.scanOnce(
                "cpw.mods.bootstraplauncher.BootstrapLauncher");
        check("T3 mods 里的平台类不产生未授权", report.deniedCount() == 0);
        AdmissionRecord record = report.scanned().get(0);
        check("T3 平台 loader 记为 W1", record.whitelist().allowed()
                && record.whitelist().reason().equals("W1"));

        FakeAction action = new FakeAction();
        AdmissionRuntime runtime = runtime(scanner,
                new AdmissionExecutor(action, lines::add), AdmissionPolicy.of(3, "auto"),
                new AdmissionRateLimiter(), lines, () -> System.currentTimeMillis());
        AdmissionRuntime.RunReport run = runtime.runOnce();
        check("T3 平台 loader 零动作", run.executed() == 0 && action.executed.isEmpty());
    }

    // ---------------------------------------------------------------- T4

    private static void t4TrustRevokesV2ToV9ButV1Stays() throws Exception {
        Path mods = modsDir("t4");
        Path jar = syntheticJar(mods, "evil.jar", List.of("com/evil/ReflectAgent"), Map.of());
        FakeProbe probe = new FakeProbe();
        List<String> lines = new ArrayList<>();
        AdmissionScanner scanner = scanner(mods, probe, lines);
        FakeAction action = new FakeAction();
        AdmissionExecutor executor = new AdmissionExecutor(action, lines::add);
        AdmissionRuntime runtime = runtime(scanner, executor, AdmissionPolicy.of(3, "auto"),
                new AdmissionRateLimiter(), lines, () -> System.currentTimeMillis());

        AdmissionRuntime.RunReport first = runtime.runOnce();
        check("T4 首次扫描执行未授权 jar", first.executed() == 1
                && runtime.executedCount() == 1);
        AdmissionRecord record = scanner.records().iterator().next();
        check("T4 V1 已执行", record.executed(AdmissionVector.V1) && runtime.v1Hollowed());
        check("T4 状态行 v1=irreversible", runtime.statusLine().contains("v1=irreversible"));

        probe.trusted.add(file(jar));
        int revoked = runtime.onTrustChanged();
        List<AdmissionVector> expectedRevoked = List.of(AdmissionVector.V2, AdmissionVector.V3,
                AdmissionVector.V4, AdmissionVector.V5, AdmissionVector.V6, AdmissionVector.V7,
                AdmissionVector.V8, AdmissionVector.V9, AdmissionVector.V11);
        check("T4 trust 撤销 V2–V9/V11", revoked == 9
                && action.rollbacks.containsAll(expectedRevoked));
        check("T4 V1 不被撤销", !action.rollbacks.contains(AdmissionVector.V1));
        check("T4 V1 仍保持 hollow 事实", runtime.v1Hollowed()
                && action.hollowed.contains(record.sha12()));
        check("T4 档案标记 revoked", record.revoked());
        check("T4 撤销日志含 v1=irreversible", lines.stream().anyMatch(line ->
                line.startsWith("admission.revoke sha12=") && line.contains("v1=irreversible")));
    }

    // ---------------------------------------------------------------- T5

    private static void t5RateLimitThreeThenNextRound() throws Exception {
        Path mods = modsDir("t5");
        for (int i = 0; i < 4; i++) {
            syntheticJar(mods, "evil" + i + ".jar", List.of("com/evil/Agent" + i), Map.of());
        }
        FakeProbe probe = new FakeProbe();
        List<String> lines = new ArrayList<>();
        AdmissionScanner scanner = scanner(mods, probe, lines);
        FakeAction action = new FakeAction();
        AdmissionExecutor executor = new AdmissionExecutor(action, lines::add);
        AdmissionRateLimiter limiter = new AdmissionRateLimiter();
        long[] now = {System.currentTimeMillis()};
        AdmissionRuntime runtime = runtime(scanner, executor, AdmissionPolicy.of(3, "auto"),
                limiter, lines, () -> now[0]);

        AdmissionRuntime.RunReport first = runtime.runOnce();
        check("T5 第一轮只执行 3 个", first.executed() == 3 && runtime.executedCount() == 3);
        check("T5 第 4 个被限速", runtime.deferredCount() == 1 && limiter.overflow() == 1);
        check("T5 四个都被记录为未授权", scanner.deniedRecords().size() == 4);
        check("T5 ratelimit 日志出现", lines.stream().anyMatch(line ->
                line.startsWith("admission.ratelimit ") && line.contains("reason=window")));
        check("T5 状态行含限速计数", runtime.statusLine().contains("ratelimit=1")
                && runtime.statusLine().contains("denied=4"));

        now[0] += AdmissionRateLimiter.WINDOW_MS + 1_000L;
        AdmissionRuntime.RunReport second = runtime.runOnce();
        check("T5 下一轮补做 1 个", second.executed() == 1 && runtime.executedCount() == 4);
        check("T5 无新增限速", runtime.deferredCount() == 0 && limiter.overflow() == 1);
    }

    // ---------------------------------------------------------------- T6

    private static void t6SameTickVerificationAndIsolation() throws Exception {
        Path mods = modsDir("t6");
        Path jar = syntheticJar(mods, "evil.jar",
                List.of("com/evil/DeathScreen", "com/evil/ReflectAgent"), Map.of());
        List<String> lines = new ArrayList<>();
        FakeProbe probe = new FakeProbe();
        AdmissionScanner scanner = scanner(mods, probe, lines);
        AdmissionRecord record = scanner.scanOnce().denied().get(0);

        FakeAction action = new FakeAction();
        AdmissionExecutor executor = new AdmissionExecutor(action, lines::add);
        AdmissionExecutor.Execution execution = executor.execute(record);
        AdmissionExecutor.Verification verification = execution.verification();
        check("T6 同 tick：hollow 粘住", verification.hollowSticky());
        check("T6 同 tick：attach 被拒", verification.attachRejected());
        check("T6 同 tick：席位被再剔除", verification.seatRestripped());
        check("T6 同 tick：屏幕被挡", verification.screenBlocked());
        check("T6 同 tick 四项齐全", verification.all() && verification.count() == 4);
        check("T6 每个执行向量都做了即时校验",
                action.verifyCalls == execution.executed().size());

        // 失败隔离：V4 抛错不影响后续向量继续执行。
        AdmissionRecord secondRecord = scanner.scanJars(List.of(jar), null,
                System.currentTimeMillis()).denied().get(0);
        FakeAction failing = new FakeAction();
        failing.overrides.put(AdmissionVector.V4,
                AdmissionExecutor.ActionResult.fail("seat-strip-failed"));
        AdmissionExecutor failingExecutor = new AdmissionExecutor(failing, lines::add);
        AdmissionExecutor.Execution mixed = failingExecutor.execute(secondRecord);
        check("T6 单向量失败被隔离并继续", mixed.failed() == 1 && mixed.ok() == 9
                && mixed.executed().size() == 10
                && mixed.ok(AdmissionVector.V6));
    }

    // ---------------------------------------------------------------- T7

    private static void t7LearnOffStopsNewActions() throws Exception {
        Path mods = modsDir("t7");
        syntheticJar(mods, "evil.jar", List.of("com/evil/ReflectAgent"), Map.of());
        List<String> lines = new ArrayList<>();
        FakeProbe probe = new FakeProbe();
        AdmissionScanner scanner = scanner(mods, probe, lines);
        FakeAction action = new FakeAction();
        AdmissionRuntime runtime = runtime(scanner,
                new AdmissionExecutor(action, lines::add), AdmissionPolicy.of(3, "off"),
                new AdmissionRateLimiter(), lines, () -> System.currentTimeMillis());

        AdmissionRuntime.RunReport run = runtime.runOnce();
        check("T7 learn=off 停止新动作", run.executed() == 0 && action.executed.isEmpty());
        check("T7 learn=off 状态为 off", runtime.statusLine().contains("state=off "));
        check("T7 tier<3 也关闭", !AdmissionPolicy.of(2, "auto").active()
                && AdmissionPolicy.of(3, "auto").active());
        check("T7 状态行五个必备字段", runtime.statusLine().contains("state=")
                && runtime.statusLine().contains(" denied=")
                && runtime.statusLine().contains(" ratelimit=")
                && runtime.statusLine().contains(" held=")
                && runtime.statusLine().contains(" v1="));
        check("T7 未接线状态行仍稳定", AdmissionRuntime.sharedStatusLine()
                .startsWith("admission: state=off denied=0 ratelimit=0 held=")
                && AdmissionRuntime.sharedStatusLine().contains(" v1="));
        check("T7 AgentStatus 兼容行不带前缀", AdmissionRuntime.statusLineGlobal()
                .startsWith("state=off ") && !AdmissionRuntime.statusLineGlobal()
                .startsWith("admission:"));
    }

    // ---------------------------------------------------------------- T8

    private static void t8SelfAndPlatformNegative() throws Exception {
        Path mods = modsDir("t8");
        Path platform = syntheticJar(mods, "platform.jar",
                List.of("net/minecraft/client/gui/screens/DeathScreen"), Map.of());
        Path self = syntheticJar(mods, "self.jar", List.of("com/self/Agent"), Map.of());
        FakeProbe probe = new FakeProbe();
        probe.self.add(file(self));
        List<String> lines = new ArrayList<>();
        AdmissionScanner scanner = scanner(mods, probe, lines);
        AdmissionScanner.ScanReport report = scanner.scanOnce(
                "cpw.mods.bootstraplauncher.BootstrapLauncher");
        check("T8 自己/平台都不算未授权", report.deniedCount() == 0);

        FakeAction action = new FakeAction();
        AdmissionRuntime runtime = runtime(scanner,
                new AdmissionExecutor(action, lines::add), AdmissionPolicy.of(3, "auto"),
                new AdmissionRateLimiter(), lines, () -> System.currentTimeMillis());
        runtime.runOnce();
        check("T8 自己/平台零动作", action.executed.isEmpty());
        check("T8 平台类没有被持有",
                !AdmissionHold.isHeld("net/minecraft/client/gui/screens/DeathScreen"));
        check("T8 持有表为空", AdmissionHold.heldCount() == 0);
        check("T8 平台档案为 W1", scanner.records().stream().anyMatch(record ->
                record.jar().getFileName().toString().equals("platform.jar")
                        && record.whitelist().reason().equals("W1")));
    }

    // ---------------------------------------------------------------- helpers

    private static Path modsDir(String name) throws IOException {
        Path dir = root.resolve(name).resolve("mods");
        Files.createDirectories(dir);
        return dir;
    }

    private static AdmissionScanner scanner(Path mods, AdmissionWhitelist.Probe probe,
                                            List<String> lines) {
        return new AdmissionScanner(mods, probe, new AdmissionScanner.DefaultJarReader(),
                lines::add);
    }

    private static AdmissionRuntime runtime(AdmissionScanner scanner, AdmissionExecutor executor,
                                            AdmissionPolicy policy, AdmissionRateLimiter limiter,
                                            List<String> lines, java.util.function.LongSupplier clock) {
        return new AdmissionRuntime(scanner, executor, policy, limiter, lines::add, clock);
    }

    /** 合成 jar：class entry 用 8 字节假 class（解析失败只丢引用，不丢类名）。 */
    private static Path syntheticJar(Path dir, String fileName, List<String> classes,
                                     Map<String, String> textEntries) throws IOException {
        Path jar = dir.resolve(fileName);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (String className : classes) {
                out.putNextEntry(new JarEntry(className + ".class"));
                out.write(new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE,
                        0, 0, 0, 0});
                out.closeEntry();
            }
            for (Map.Entry<String, String> entry : textEntries.entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return jar;
    }

    private static String file(Path path) {
        return path.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
    }

    private static void check(String name, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("[ok] " + name);
            return;
        }
        failures++;
        System.out.println("[FAIL] " + name);
    }

    /** 假探针：只控制 W1/W2/W3，不碰真实 SelfExempt/trust.jsonl。 */
    private static final class FakeProbe implements AdmissionWhitelist.Probe {
        final Set<String> self = new HashSet<>();
        final Set<String> trusted = new HashSet<>();
        final Set<String> platformJars = new HashSet<>();

        @Override
        public boolean isSelfJar(Path jar) {
            return self.contains(file(jar));
        }

        @Override
        public boolean isTrusted(Path jar) {
            return trusted.contains(file(jar));
        }

        @Override
        public boolean isPlatformLoader(String loaderName) {
            return AdmissionWhitelist.isPlatformLoaderName(loaderName);
        }

        @Override
        public boolean isPlatformPath(Path jar) {
            return platformJars.contains(file(jar));
        }
    }

    /** 假动作：记录执行/回滚/校验，不写盘、不碰原生通道。 */
    private static final class FakeAction implements AdmissionExecutor.VectorAction {
        final List<AdmissionVector> executed = new ArrayList<>();
        final List<AdmissionVector> rollbacks = new ArrayList<>();
        final Set<String> hollowed = new HashSet<>();
        final Map<AdmissionVector, AdmissionExecutor.ActionResult> overrides =
                new EnumMap<>(AdmissionVector.class);
        boolean hollowSticky = true;
        boolean attachRejected = true;
        boolean seatRestripped = true;
        boolean screenBlocked = true;
        int verifyCalls;

        @Override
        public AdmissionExecutor.ActionResult execute(AdmissionVector vector,
                                                      AdmissionExecutor.Request request) {
            executed.add(vector);
            AdmissionExecutor.ActionResult override = overrides.get(vector);
            if (override != null) {
                return override;
            }
            if (vector == AdmissionVector.V1) {
                hollowed.add(request.sha12());
            }
            return AdmissionExecutor.ActionResult.ok("fake", request.targets().size());
        }

        @Override
        public AdmissionExecutor.Verification verify(AdmissionVector vector,
                                                     AdmissionExecutor.Request request) {
            verifyCalls++;
            return switch (vector) {
                case V1, V5, V7, V8, V9 -> new AdmissionExecutor.Verification(
                        hollowSticky, false, false, false);
                case V2 -> new AdmissionExecutor.Verification(
                        false, attachRejected, false, false);
                case V4 -> new AdmissionExecutor.Verification(
                        false, false, seatRestripped, false);
                case V6 -> new AdmissionExecutor.Verification(
                        false, false, false, screenBlocked);
                default -> AdmissionExecutor.Verification.none();
            };
        }

        @Override
        public AdmissionExecutor.ActionResult rollback(AdmissionVector vector,
                                                       AdmissionExecutor.Request request) {
            rollbacks.add(vector);
            return AdmissionExecutor.ActionResult.ok("fake-rollback", 0);
        }
    }
}
