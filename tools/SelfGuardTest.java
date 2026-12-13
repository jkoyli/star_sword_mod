import cn.autoforged.star_sword_mod_1785589476.selfguard.ChannelMonitor;
import cn.autoforged.star_sword_mod_1785589476.selfguard.ClassBaseline;
import cn.autoforged.star_sword_mod_1785589476.selfguard.SelfGuard;
import cn.autoforged.star_sword_mod_1785589476.selfguard.SelfGuardRestorer;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * P4 selfguard 证据测试（纯 JDK，不需要 Minecraft）。
 *
 * <p>覆盖：
 * <ul>
 *   <li>{@link ClassBaseline}：字节/结构指纹、TSV 原子写往返、坏文件回落；</li>
 *   <li>{@link SelfGuard}：capture/check、report/restore/off、restore 后最终字节 == 标准字节、
 *       基线更新窗口、连续 5 次 contested、恢复后清零；</li>
 *   <li>{@link ChannelMonitor}：三通道 OK/degraded（native/agent/mod 三种唯一存活）、
 *       全死写 critical（含 at/pid）、原子追加、start/stop 幂等；</li>
 *   <li>{@link SelfGuardRestorer}：无 agent 时返回 false 且不抛。</li>
 * </ul>
 *
 * <p>运行：
 * {@code javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-test tools\SelfGuardTest.java}
 * 然后 {@code java -cp "build\tools-test;build\classes\java\main" SelfGuardTest}。
 */
public final class SelfGuardTest {

    private static int checks;
    private static final List<String> FAILURES = new ArrayList<>();

    private static final String CLASS_A = "fixture.GuardFixture";
    private static final String CLASS_B = "fixture.GuardOther";

    private SelfGuardTest() {
    }

    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory("selfguard-test-");
        try {
            byte[] v1 = compile(work.resolve("classes-a"), CLASS_A, body(1));
            byte[] v2 = compile(work.resolve("classes-a2"), CLASS_A, body(2));
            byte[] other = compile(work.resolve("classes-b"), CLASS_B, body(1));

            check("两份源码只改方法体 ⇒ 结构相同", ClassBaseline.structureEquals(v1, v2));
            check("不同字节 ⇒ SHA-256 不同", !sha256(v1).equals(sha256(v2)));

            classBaselinePart(work.resolve("baseline"), v1, v2);
            selfGuardPart(work.resolve("guard"), v1, v2, other);
            channelPart(work.resolve("channel"));
        } finally {
            deleteTree(work);
        }

        if (FAILURES.isEmpty()) {
            System.out.println("SELFGUARD OK (" + checks + " checks)");
        } else {
            System.out.println("SELFGUARD FAIL (" + FAILURES.size() + "/" + checks + ")");
            for (String failure : FAILURES) {
                System.out.println("  - " + failure);
            }
            System.exit(1);
        }
    }

    // ===================== ClassBaseline =====================

    private static void classBaselinePart(Path dir, byte[] v1, byte[] v2) throws Exception {
        Files.createDirectories(dir);
        long savedAt = 1_700_000_000_123L;
        ClassBaseline baseline = ClassBaseline.create(CLASS_A, v1, savedAt);

        eq("className 保留", CLASS_A, baseline.className());
        eq("标准字节 SHA-256", sha256(v1), baseline.byteHash());
        check("结构指纹为 64 位小写十六进制",
                baseline.structureHash() != null
                        && baseline.structureHash().matches("[0-9a-f]{64}"));
        eq("savedAt 保留", savedAt, baseline.savedAtMillis());
        check("标准字节 matches", baseline.matches(v1));
        check("改方法体后字节不 matches", !baseline.matches(v2));
        check("改方法体后结构 sameStructure", baseline.sameStructure(v2));
        check("坏字节结构不可解析", ClassBaseline.structureFingerprint(new byte[]{1, 2, 3}) == null);
        check("null 结构为 null", ClassBaseline.structureFingerprint(null) == null);
        check("空字节结构为 null", ClassBaseline.structureFingerprint(new byte[0]) == null);
        check("坏字节 sameStructure=false", !baseline.sameStructure(new byte[]{1, 2, 3}));

        Path file = dir.resolve("selfguard.baseline.tsv");
        baseline.save(file);
        check("单条基线文件存在", Files.isRegularFile(file));
        List<ClassBaseline> loaded = ClassBaseline.loadAll(file);
        eq("TSV 往返条数", 1, loaded.size());
        ClassBaseline roundtrip = loaded.get(0);
        eq("TSV 往返 className", baseline.className(), roundtrip.className());
        eq("TSV 往返 byteHash", baseline.byteHash(), roundtrip.byteHash());
        eq("TSV 往返 structureHash", baseline.structureHash(), roundtrip.structureHash());
        eq("TSV 往返 savedAt", baseline.savedAtMillis(), roundtrip.savedAtMillis());
        eq("load 取第一条", baseline.className(), ClassBaseline.load(file).className());

        ClassBaseline second = ClassBaseline.create(CLASS_B, v1, savedAt + 1);
        ClassBaseline.saveAll(file, List.of(baseline, second));
        List<ClassBaseline> both = ClassBaseline.loadAll(file);
        eq("多条 TSV 往返条数", 2, both.size());
        eq("多条 TSV 顺序 0", CLASS_A, both.get(0).className());
        eq("多条 TSV 顺序 1", CLASS_B, both.get(1).className());

        long tempFiles;
        try (var stream = Files.list(dir)) {
            tempFiles = stream.filter(path -> path.getFileName().toString().endsWith(".tmp")).count();
        }
        eq("原子写无 temp 残留", 0L, tempFiles);

        Path bad = dir.resolve("bad-baseline.tsv");
        Files.writeString(bad, "not\ta\tvalid\tbaseline\n", StandardCharsets.UTF_8);
        check("坏基线文件 loadAll 返回空", ClassBaseline.loadAll(bad).isEmpty());
        check("坏基线文件 load 返回 null", ClassBaseline.load(bad) == null);
        check("缺失基线文件 loadAll 返回空", ClassBaseline.loadAll(dir.resolve("missing.tsv")).isEmpty());
    }

    // ===================== SelfGuard =====================

    private static void selfGuardPart(Path dir, byte[] v1, byte[] v2, byte[] other) throws Exception {
        Files.createDirectories(dir);
        List<String> classes = List.of(CLASS_A, CLASS_B);

        MutableLoader loader = new MutableLoader();
        loader.put(CLASS_A, v1);
        loader.put(CLASS_B, v1);

        Path baselineFile = dir.resolve("selfguard.baseline.tsv");
        Path logFile = dir.resolve("star_sword_policy.log");
        List<String> logs = new ArrayList<>();
        SelfGuard guard = new SelfGuard(loader, baselineFile, logFile, logs::add,
                SelfGuard.MODE_REPORT, classes, null);

        eq("captureBaseline 抓取两类", 2, guard.captureBaseline(loader));
        check("captureBaseline 写出基线文件", Files.isRegularFile(baselineFile));
        eq("captureBaseline 内存基线数", 2, guard.baselines().size());
        eq("check 清洁时 checked", 2, guard.check().checked());
        eq("check 清洁时 tampered", 0, guard.check().tampered());

        loader.put(CLASS_A, v2);
        logs.clear();
        SelfGuard.CheckResult tampered = guard.check();
        eq("report 检测到 1 个 tampered", 1, tampered.tampered());
        eq("report 扫描 checked=2", 2, tampered.checked());
        eq("report 不执行 restore", 0, tampered.restored());
        contains("tamper 日志含 class", logs,
                "selfguard.tampered class=" + CLASS_A);
        contains("tamper 日志含 expected", logs, "expected=" + sha256(v1));
        contains("tamper 日志含 actual", logs, "actual=" + sha256(v2));
        check("report 模式不改字节", java.util.Arrays.equals(v2, loader.bytes(CLASS_A)));

        // ---- restore 模式：最终字节必须 == 标准字节 ----
        loader.put(CLASS_A, v1);
        loader.put(CLASS_B, v1);
        Path restoreBaseline = dir.resolve("restore.baseline.tsv");
        List<String> restoreLogs = new ArrayList<>();
        int[] restoreCalls = {0};
        SelfGuard.Restorer fakeRestorer = (className, standardBytes) -> {
            restoreCalls[0]++;
            loader.put(className, standardBytes);
            return true;
        };
        SelfGuard restoreGuard = new SelfGuard(loader, restoreBaseline, null, restoreLogs::add,
                SelfGuard.MODE_RESTORE, classes, fakeRestorer);
        eq("restore 前 capture", 2, restoreGuard.captureBaseline(loader));
        loader.put(CLASS_A, v2);
        SelfGuard.CheckResult restored = restoreGuard.check();
        eq("restore 检测到 tampered", 1, restored.tampered());
        eq("restore 成功计数", 1, restored.restored());
        eq("restorer 被调用一次", 1, restoreCalls[0]);
        check("restore 后最终字节 == 标准字节",
                java.util.Arrays.equals(v1, loader.bytes(CLASS_A)));
        contains("restore 日志含 restored", restoreLogs, "selfguard.restored class=" + CLASS_A);

        // ---- restore 失败：仍记 tampered，不谎报 restored ----
        loader.put(CLASS_A, v1);
        SelfGuard failingGuard = new SelfGuard(loader, dir.resolve("fail.baseline.tsv"), null, logs::add,
                SelfGuard.MODE_RESTORE, classes, (className, standardBytes) -> false);
        failingGuard.captureBaseline(loader);
        loader.put(CLASS_A, v2);
        logs.clear();
        SelfGuard.CheckResult failedRestore = failingGuard.check();
        eq("restore=false 时 restored=0", 0, failedRestore.restored());
        eq("restore=false 时仍记 tampered", 1, failedRestore.tampered());
        contains("restore=false 记 failed", logs, "selfguard.restore.failed class=" + CLASS_A);

        // ---- off 模式：不比较、不记日志 ----
        loader.put(CLASS_A, v1);
        SelfGuard offGuard = new SelfGuard(loader, dir.resolve("off.baseline.tsv"), null, logs::add,
                SelfGuard.MODE_OFF, classes, null);
        offGuard.captureBaseline(loader);
        logs.clear();
        loader.put(CLASS_A, v2);
        SelfGuard.CheckResult off = offGuard.check();
        check("off 模式 skipped", off.skipped());
        eq("off 模式 checked=0", 0, off.checked());
        check("off 模式不写 tamper 日志", logs.isEmpty());

        // ---- 合法自更新窗口 ----
        loader.put(CLASS_A, v1);
        loader.put(CLASS_B, v1);
        List<String> windowLogs = new ArrayList<>();
        SelfGuard windowGuard = new SelfGuard(loader, dir.resolve("window.baseline.tsv"), null,
                windowLogs::add, SelfGuard.MODE_REPORT, classes, null);
        windowGuard.captureBaseline(loader);
        windowGuard.beginBaselineUpdateWindow(60_000L);
        check("窗口打开", windowGuard.isUpdateWindowOpen());
        loader.put(CLASS_A, v2);
        SelfGuard.CheckResult windowResult = windowGuard.check();
        eq("窗口内变更不算 tampered", 0, windowResult.tampered());
        eq("窗口内变更计数 updated", 1, windowResult.updated());
        contains("窗口日志含 class", windowLogs, "selfguard.baseline.window class=" + CLASS_A);
        eq("窗口后基线更新为标准字节哈希", sha256(v2),
                windowGuard.baselines().get(CLASS_A).byteHash());
        eq("窗口后再次 check 仍干净", 0, windowGuard.check().tampered());
        windowGuard.endBaselineUpdateWindow();
        check("窗口关闭", !windowGuard.isUpdateWindowOpen());
        loader.put(CLASS_A, v1);
        eq("窗口关闭后旧字节重新变为 tampered", 1, windowGuard.check().tampered());

        loader.put(CLASS_A, v1);
        loader.put(CLASS_B, v1);
        SelfGuard expiredGuard = new SelfGuard(loader, dir.resolve("expired.baseline.tsv"), null,
                new ArrayList<>()::add, SelfGuard.MODE_REPORT, classes, null);
        expiredGuard.captureBaseline(loader);
        expiredGuard.beginBaselineUpdateWindow(0L);
        check("0ms 窗口立即关闭", !expiredGuard.isUpdateWindowOpen());
        loader.put(CLASS_A, v2);
        eq("0ms 窗口外变更记 tampered", 1, expiredGuard.check().tampered());

        // ---- 连续 5 次 tamper ⇒ contested ----
        loader.put(CLASS_A, v1);
        loader.put(CLASS_B, v1);
        List<String> contestedLogs = new ArrayList<>();
        SelfGuard contestedGuard = new SelfGuard(loader, dir.resolve("contested.baseline.tsv"), null,
                contestedLogs::add, SelfGuard.MODE_REPORT, classes, null);
        contestedGuard.captureBaseline(loader);
        loader.put(CLASS_A, v2);
        for (int i = 1; i <= 4; i++) {
            contestedGuard.check();
            check("第 " + i + " 次 tamper 未 contested", !contestedGuard.isContested(CLASS_A));
        }
        contestedGuard.check();
        check("第 5 次 tamper 进入 contested", contestedGuard.isContested(CLASS_A));
        eq("连续 tamper 计数=5", 5, contestedGuard.tamperCount(CLASS_A));
        contains("contested 日志", contestedLogs, "selfguard.contested class=" + CLASS_A);
        check("contestedClasses 含该类", contestedGuard.contestedClasses().contains(CLASS_A));

        loader.put(CLASS_A, v1);
        SelfGuard.CheckResult recovered = contestedGuard.check();
        eq("恢复后 tampered=0", 0, recovered.tampered());
        check("恢复后清除 contested", !contestedGuard.isContested(CLASS_A));
        eq("恢复后连续计数清零", 0, contestedGuard.tamperCount(CLASS_A));

        // ---- 坏基线文件回落：不产生半份基线 ----
        Path badBaseline = dir.resolve("bad.baseline.tsv");
        Files.writeString(badBaseline, "garbage\n", StandardCharsets.UTF_8);
        List<String> badLogs = new ArrayList<>();
        SelfGuard badGuard = new SelfGuard(loader, badBaseline, null, badLogs::add,
                SelfGuard.MODE_REPORT, classes, null);
        check("坏基线 loadBaseline=false", !badGuard.loadBaseline());
        eq("坏基线不产生基线", 0, badGuard.baselines().size());
        contains("坏基线日志", badLogs, "selfguard.baseline.invalid");
        eq("坏基线 check checked=0", 0, badGuard.check().checked());

        // ---- SelfGuardRestorer：无 agent 时返回 false 且不抛 ----
        boolean noAgent;
        try {
            noAgent = !new SelfGuardRestorer(loader).restore(CLASS_A, v1);
        } catch (Throwable thrown) {
            noAgent = false;
        }
        check("无 agent 时 SelfGuardRestorer 返回 false 且不抛", noAgent);
    }

    // ===================== ChannelMonitor =====================

    private static void channelPart(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path criticalFile = dir.resolve("logs").resolve("star_sword.critical.txt");
        List<String> logs = new ArrayList<>();
        AtomicLong nativeCounter = new AtomicLong(10L);
        AtomicLong heartbeat = new AtomicLong(20L);
        AtomicBoolean factSentinel = new AtomicBoolean(false);

        ChannelMonitor monitor = new ChannelMonitor(nativeCounter::get, factSentinel::get,
                heartbeat::get, criticalFile, dir.resolve("policy.log"), logs::add);

        factSentinel.set(true);
        nativeCounter.incrementAndGet();
        heartbeat.incrementAndGet();
        eq("三通道全活 ⇒ OK", ChannelMonitor.State.OK, monitor.evaluateNow());
        check("全活不写 critical 文件", !Files.exists(criticalFile));

        // 只有 native 活
        factSentinel.set(false);
        nativeCounter.incrementAndGet();
        eq("两死一活(native) ⇒ DEGRADED", ChannelMonitor.State.DEGRADED, monitor.evaluateNow());
        eq("degraded id=native", "native", monitor.lastAliveId());
        contains("degraded 日志 id=native", logs, "channel.degraded id=native");

        // 只有 agent 活
        factSentinel.set(true);
        eq("两死一活(agent) ⇒ DEGRADED", ChannelMonitor.State.DEGRADED, monitor.evaluateNow());
        eq("degraded id=agent", "agent", monitor.lastAliveId());
        contains("degraded 日志 id=agent", logs, "channel.degraded id=agent");

        // 只有 mod 活
        factSentinel.set(false);
        heartbeat.incrementAndGet();
        eq("两死一活(mod) ⇒ DEGRADED", ChannelMonitor.State.DEGRADED, monitor.evaluateNow());
        eq("degraded id=mod", "mod", monitor.lastAliveId());
        contains("degraded 日志 id=mod", logs, "channel.degraded id=mod");

        // 三条全死
        eq("三通道全死 ⇒ CRITICAL", ChannelMonitor.State.CRITICAL, monitor.evaluateNow());
        check("全死写出 critical 文件", Files.isRegularFile(criticalFile));
        List<String> criticalLines = Files.readAllLines(criticalFile, StandardCharsets.UTF_8);
        eq("critical 首行存在", 1, criticalLines.size());
        contains("critical 行含 at=", criticalLines.get(0), "at=");
        contains("critical 行含 pid=", criticalLines.get(0), "pid=");
        contains("critical 日志", logs, "channel.critical");

        monitor.evaluateNow();
        List<String> appended = Files.readAllLines(criticalFile, StandardCharsets.UTF_8);
        eq("再次全死原子追加一行", 2, appended.size());

        factSentinel.set(true);
        nativeCounter.incrementAndGet();
        heartbeat.incrementAndGet();
        eq("恢复三活 ⇒ OK", ChannelMonitor.State.OK, monitor.evaluateNow());

        // 幂等 start/stop
        monitor.start();
        monitor.start();
        check("start 幂等且正在运行", monitor.isRunning());
        check("监控线程为 daemon", monitor.workerIsDaemon());
        monitor.stop();
        monitor.stop();
        check("stop 幂等且已停止", !monitor.isRunning());

        // 信号本身抛异常 ⇒ 按死处理，不把异常抛给调用方
        Path throwingCritical = dir.resolve("throwing").resolve("critical.txt");
        List<String> throwingLogs = new ArrayList<>();
        ChannelMonitor throwing = new ChannelMonitor(
                () -> {
                    throw new IllegalStateException("native dead");
                },
                () -> {
                    throw new IllegalStateException("agent dead");
                },
                () -> {
                    throw new IllegalStateException("mod dead");
                },
                throwingCritical, null, throwingLogs::add);
        eq("信号抛异常 ⇒ CRITICAL", ChannelMonitor.State.CRITICAL, throwing.evaluateNow());
        check("抛异常场景也写 critical", Files.isRegularFile(throwingCritical));
    }

    // ===================== fixture / helpers =====================

    private static String body(int value) {
        return "    private int state = 1;\n"
                + "    public int value() { return " + value + "; }\n"
                + "    public String tag() { return \"" + (value == 1 ? "one" : "two") + "\"; }\n";
    }

    private static byte[] compile(Path dir, String className, String body) throws Exception {
        int dot = className.lastIndexOf('.');
        String packageName = className.substring(0, dot);
        String simpleName = className.substring(dot + 1);
        Path sourceFile = dir.resolve(packageName.replace('.', '/')).resolve(simpleName + ".java");
        Files.createDirectories(sourceFile.getParent());
        String source = "package " + packageName + ";\n\npublic class " + simpleName + " {\n"
                + body + "}\n";
        Files.writeString(sourceFile, source, StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("需要 JDK（javax.tools.JavaCompiler 不可用）");
        }
        int rc = compiler.run(null, null, null,
                "-encoding", "UTF-8", "-d", dir.toString(), sourceFile.toString());
        if (rc != 0) {
            throw new IllegalStateException("javac failed rc=" + rc + " source=" + source);
        }
        return Files.readAllBytes(dir.resolve(className.replace('.', '/') + ".class"));
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void deleteTree(Path root) {
        try (var stream = Files.walk(root)) {
            stream.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                    // 清理失败不影响断言
                }
            });
        } catch (Exception ignored) {
            // ignore
        }
    }

    private static void check(String what, boolean condition) {
        checks++;
        if (!condition) {
            FAILURES.add(what);
        }
    }

    private static void eq(String what, Object expected, Object actual) {
        checks++;
        if (expected == null ? actual != null : !expected.equals(actual)) {
            FAILURES.add(what + "：expected=" + expected + " actual=" + actual);
        }
    }

    private static void contains(String what, String line, String needle) {
        checks++;
        if (line == null || !line.contains(needle)) {
            FAILURES.add(what + "：未找到 `" + needle + "`，行=" + line);
        }
    }

    private static void contains(String what, List<String> lines, String needle) {
        checks++;
        for (String line : lines) {
            if (line != null && line.contains(needle)) {
                return;
            }
        }
        FAILURES.add(what + "：未找到 `" + needle + "`，日志=" + lines);
    }

    /** 可变的类资源加载器：测试直接改字节，不需要落盘到 classpath。 */
    private static final class MutableLoader extends ClassLoader {

        private final Map<String, byte[]> resources = new HashMap<>();

        private MutableLoader() {
            super(SelfGuardTest.class.getClassLoader());
        }

        private void put(String className, byte[] bytes) {
            resources.put(className.replace('.', '/') + ".class", bytes.clone());
        }

        private byte[] bytes(String className) {
            byte[] bytes = resources.get(className.replace('.', '/') + ".class");
            return bytes == null ? null : bytes.clone();
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            byte[] bytes = resources.get(name);
            if (bytes != null) {
                return new ByteArrayInputStream(bytes);
            }
            return super.getResourceAsStream(name);
        }
    }
}
