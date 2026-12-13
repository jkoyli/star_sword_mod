import cn.autoforged.star_sword_mod_1785589476.selfguard.GuardRuntime;
import cn.autoforged.star_sword_mod_1785589476.selfguard.NativePulse;
import cn.autoforged.star_sword_mod_1785589476.selfguard.SelfGuard;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * GuardRuntime 离线证据测试（纯 JDK，不需要 Minecraft）。
 *
 * <p>覆盖：
 * <ul>
 *   <li>{@link NativePulse}：cflh 解析、缺失/非法回落、缓存 reset；</li>
 *   <li>{@link GuardRuntime}：tick 最小间隔节流、2s 线程名/daemon、start/stop 幂等；</li>
 *   <li>策略热读：{@code report ↔ restore} 热切换（restore 后最终字节 == 标准字节）；</li>
 *   <li>连续 5 次 tamper：contested 升级写策略日志 + alert 文件，且只升级一次；</li>
 *   <li>三通道 degraded / critical 文件与追加的 lastAlive/recentTampered 行；</li>
 *   <li>statusLine/recoverySummary 字段（selfguard/channels/contested/seat）。</li>
 * </ul>
 *
 * <p>运行：
 * {@code javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-test
 *   tools\GuardRuntimeTest.java src\main\java\...\selfguard\GuardRuntime.java
 *   src\main\java\...\selfguard\NativePulse.java}
 * 然后 {@code java -cp "build\tools-test;build\classes\java\main" GuardRuntimeTest}。
 */
public final class GuardRuntimeTest {

    private static int checks;
    private static final List<String> FAILURES = new ArrayList<>();

    private static final String CLASS_A = "fixture.GuardFixture";

    private static final long MIN = 1_000L;

    private GuardRuntimeTest() {
    }

    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory("guardruntime-test-");
        String originalMode = System.getProperty(SelfGuard.PROP_MODE);
        String originalHeartbeat = System.getProperty(NativePulse.PROP_HEARTBEAT_FILE);
        try {
            byte[] v1 = compile(work.resolve("classes-a"), CLASS_A, body(1));
            byte[] v2 = compile(work.resolve("classes-a2"), CLASS_A, body(2));

            nativePulsePart(work.resolve("pulse"));
            throttlePart(work.resolve("throttle"), v1);
            hotSwitchPart(work.resolve("hotswitch"), v1, v2);
            restoreBackoffPart(work.resolve("backoff"), v1, v2);
            contestedPart(work.resolve("contested"), v1, v2);
            channelPart(work.resolve("channel"), v1);
            lifecyclePart(work.resolve("lifecycle"), v1);
        } finally {
            restore(SelfGuard.PROP_MODE, originalMode);
            restore(NativePulse.PROP_HEARTBEAT_FILE, originalHeartbeat);
            deleteTree(work);
        }

        if (FAILURES.isEmpty()) {
            System.out.println("GUARDRUNTIME OK (" + checks + " checks)");
        } else {
            System.out.println("GUARDRUNTIME FAIL (" + FAILURES.size() + "/" + checks + ")");
            for (String failure : FAILURES) {
                System.out.println("  - " + failure);
            }
            System.exit(1);
        }
    }

    // ===================== NativePulse =====================

    private static void nativePulsePart(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path heartbeat = dir.resolve("star_sword.heartbeat");
        System.setProperty(NativePulse.PROP_HEARTBEAT_FILE, heartbeat.toString());
        NativePulse.reset();
        eq("心跳文件缺失 ⇒ MIN_VALUE", Long.MIN_VALUE, NativePulse.cflhCount());

        Files.writeString(heartbeat, "at=2026-01-01T00:00:00Z pid=42 cflh=123\n",
                StandardCharsets.UTF_8);
        NativePulse.reset();
        eq("解析 at/pid/cflh 行", 123L, NativePulse.cflhCount());

        Files.writeString(heartbeat, "cflh=7\ncflh=9\n", StandardCharsets.UTF_8);
        NativePulse.reset();
        eq("多行取最后一次 cflh", 9L, NativePulse.cflhCount());

        Files.writeString(heartbeat, "cflh=10\n", StandardCharsets.UTF_8);
        eq("500ms 内重复读取使用缓存", 9L, NativePulse.cflhCount());
        NativePulse.reset();
        eq("reset 后重新读盘", 10L, NativePulse.cflhCount());

        eq("parseCflh 支持前导空白", 5L, NativePulse.parseCflh("cflh=  5"));
        eq("parseCflh 非法数字返回 MIN", Long.MIN_VALUE, NativePulse.parseCflh("cflh=abc"));
        eq("parseCflh 缺失返回 MIN", Long.MIN_VALUE, NativePulse.parseCflh("no counter here"));
        eq("parseCflh null 返回 MIN", Long.MIN_VALUE, NativePulse.parseCflh(null));
        eq("parseCflh 溢出返回 MIN", Long.MIN_VALUE,
                NativePulse.parseCflh("cflh=99999999999999999999999"));

        System.setProperty(NativePulse.PROP_HEARTBEAT_FILE, dir.resolve("missing").toString());
        NativePulse.reset();
        eq("属性指向缺失文件 ⇒ MIN", Long.MIN_VALUE, NativePulse.cflhCount());

        long pid = ProcessHandle.current().pid();
        System.setProperty(NativePulse.PROP_HEARTBEAT_FILE, heartbeat.toString());
        Files.writeString(heartbeat, "pid=" + pid + "\nts=1111\ncflh=5\n",
                StandardCharsets.UTF_8);
        NativePulse.reset();
        eq("存活脉冲优先取 ts", 1111L, NativePulse.pulseCount());
        Files.writeString(heartbeat, "pid=" + pid + "\nts=2222\ncflh=5\n",
                StandardCharsets.UTF_8);
        NativePulse.reset();
        eq("ts 前进 ⇒ 脉冲前进（CFLH 不变）", 2222L, NativePulse.pulseCount());
        eq("脉冲读取不改变 cflh 计数", 5L, NativePulse.cflhCount());
        Files.writeString(heartbeat, "pid=" + (pid + 1L) + "\nts=3333\ncflh=5\n",
                StandardCharsets.UTF_8);
        NativePulse.reset();
        eq("别的进程的心跳 ⇒ MIN", Long.MIN_VALUE, NativePulse.pulseCount());
        Files.writeString(heartbeat, "pid=" + pid + "\ncflh=77\n",
                StandardCharsets.UTF_8);
        NativePulse.reset();
        eq("没有 ts/beat 时脉冲回落 cflh", 77L, NativePulse.pulseCount());

        long now = System.currentTimeMillis();
        Files.writeString(heartbeat, "pid=" + pid + "\nts=" + now + "\ncflh=1\n",
                StandardCharsets.UTF_8);
        NativePulse.reset();
        long fresh1 = NativePulse.freshPulse();
        long fresh2 = NativePulse.freshPulse();
        check("新鲜心跳 ⇒ 存活脉冲持续变化", fresh1 != fresh2 && fresh1 != Long.MIN_VALUE);
        Files.writeString(heartbeat, "pid=" + pid + "\nts=" + (now - 30_000L) + "\ncflh=1\n",
                StandardCharsets.UTF_8);
        NativePulse.reset();
        long stale1 = NativePulse.freshPulse();
        long stale2 = NativePulse.freshPulse();
        eq("过期心跳 ⇒ 脉冲冻结", stale1, stale2);
    }

    // ===================== tick 节流 =====================

    private static void throttlePart(Path root, byte[] v1) throws Exception {
        MutableLoader loader = new MutableLoader();
        loader.put(CLASS_A, v1);
        String[] mode = {"report"};
        long[] clock = {1_000L};
        AtomicLong nativeCounter = new AtomicLong();
        AtomicBoolean agent = new AtomicBoolean();
        AtomicLong modCounter = new AtomicLong();
        GuardRuntime runtime = runtime(root, loader, mode, clock, nativeCounter, agent, modCounter);

        runtime.tick();
        eq("首次 tick 执行一次", 1L, runtime.ticksExecuted());
        runtime.tick();
        eq("同一毫秒重复 tick 被节流", 1L, runtime.ticksExecuted());
        clock[0] += 500L;
        runtime.tick();
        eq("小于 900ms 的重复 tick 被节流", 1L, runtime.ticksExecuted());
        clock[0] += 1_000L;
        runtime.tick();
        eq("超过最小间隔后再次执行", 2L, runtime.ticksExecuted());

        runtime.start();
        runtime.start();
        check("start 幂等且正在运行", runtime.isRunning());
        check("监控线程为 daemon", runtime.workerIsDaemon());
        check("线程名为 StarSword-GuardRuntime", hasWorkerThread());
        runtime.stop();
        runtime.stop();
        check("stop 幂等且已停止", !runtime.isRunning());
    }

    // ===================== restore 退避 =====================

    private static void restoreBackoffPart(Path root, byte[] v1, byte[] v2) throws Exception {
        MutableLoader loader = new MutableLoader();
        loader.put(CLASS_A, v1);
        long[] clock = {1_000L};
        AtomicLong nativeCounter = new AtomicLong();
        AtomicLong modCounter = new AtomicLong();
        AtomicBoolean agent = new AtomicBoolean(true);
        GuardRuntime.Config config = new GuardRuntime.Config();
        config.baselineFile = root.resolve("config/star_sword/selfguard.baseline.tsv");
        config.policyLogFile = root.resolve("logs/star_sword_policy.log");
        config.alertFile = root.resolve("logs/star_sword.alert.txt");
        config.criticalFile = root.resolve("logs/star_sword.critical.txt");
        config.classLoader = loader;
        config.criticalClasses = List.of(CLASS_A);
        // 故意失败：restorer 返回 true 但字节没变，SelfGuard 会记 restore.mismatch；
        // 这里用 false 走“明确失败”分支，同样触发退避。
        config.restorer = (className, standardBytes) -> false;
        config.nativeAlive = nativeCounter::get;
        config.agentAlive = agent::get;
        config.modAlive = modCounter::get;
        config.policyMode = () -> "restore";
        config.clockMillis = () -> clock[0];
        config.minTickIntervalMillis = 0L;
        config.periodMillis = 60_000L;
        GuardRuntime runtime = new GuardRuntime(config);

        runtime.tick();
        loader.put(CLASS_A, v2);
        runtime.tick();
        String log = readAll(config.policyLogFile);
        check("restore 失败后写退避日志（15s）",
                log.contains("restore.backoff failures=1 backoffMs=15000"));
        eq("失败当次不算恢复", 0, runtime.restoredCount());
        int firstBackoff = countOccurrences(log, "restore.backoff");

        clock[0] += 2_000L;
        runtime.tick();
        log = readAll(config.policyLogFile);
        eq("退避窗口内不重复尝试", firstBackoff, countOccurrences(log, "restore.backoff"));

        clock[0] += 15_000L;
        runtime.tick();
        log = readAll(config.policyLogFile);
        check("第二次失败退避 60s", log.contains("restore.backoff failures=2 backoffMs=60000"));

        clock[0] += 60_000L;
        runtime.tick();
        log = readAll(config.policyLogFile);
        check("第三次失败退避 300s", log.contains("restore.backoff failures=3 backoffMs=300000"));

        clock[0] += 300_000L;
        runtime.tick();
        log = readAll(config.policyLogFile);
        check("退避上限保持 300s", log.contains("restore.backoff failures=4 backoffMs=300000"));
    }

    // ===================== report ↔ restore 热切换 =====================

    private static void hotSwitchPart(Path root, byte[] v1, byte[] v2) throws Exception {
        MutableLoader loader = new MutableLoader();
        loader.put(CLASS_A, v1);
        String[] mode = {"report"};
        long[] clock = {1_000L};
        AtomicLong nativeCounter = new AtomicLong();
        AtomicBoolean agent = new AtomicBoolean();
        AtomicLong modCounter = new AtomicLong();
        GuardRuntime runtime = runtime(root, loader, mode, clock, nativeCounter, agent, modCounter);
        runtime.tick();
        eq("初始档位 report", "report", runtime.currentSelfguardMode());
        check("初始状态行含 selfguard=report(0)", runtime.status().contains("selfguard=report(0)"));

        loader.put(CLASS_A, v2);
        clock[0] += MIN;
        runtime.tick();
        eq("report 档检测到 tampered", 1, runtime.lastTamperedCount());
        eq("report 档不恢复", 0, runtime.restoredCount());
        check("report 档不改字节", java.util.Arrays.equals(v2, loader.bytes(CLASS_A)));

        mode[0] = "restore";
        clock[0] += MIN;
        runtime.tick();
        eq("热切换到 restore", "restore", runtime.currentSelfguardMode());
        eq("restore 档检测到 tampered", 1, runtime.lastTamperedCount());
        eq("restore 档恢复计数", 1, runtime.restoredCount());
        check("restore 后最终字节 == 标准字节",
                java.util.Arrays.equals(v1, loader.bytes(CLASS_A)));
        check("状态行含 selfguard=restore(1)", runtime.status().contains("selfguard=restore(1)"));
        check("策略日志记录档位热切换",
                readAll(root.resolve("logs/star_sword_policy.log")).contains(
                        "guardruntime.selfguard.mode=restore"));

        mode[0] = "report";
        loader.put(CLASS_A, v2);
        clock[0] += MIN;
        runtime.tick();
        eq("切回 report 不再恢复", 1, runtime.restoredCount());
        check("切回 report 不改字节", java.util.Arrays.equals(v2, loader.bytes(CLASS_A)));
    }

    // ===================== contested 升级 =====================

    private static void contestedPart(Path root, byte[] v1, byte[] v2) throws Exception {
        MutableLoader loader = new MutableLoader();
        loader.put(CLASS_A, v1);
        String[] mode = {"report"};
        long[] clock = {1_000L};
        GuardRuntime runtime = runtime(root, loader, mode, clock,
                new AtomicLong(), new AtomicBoolean(), new AtomicLong());
        runtime.tick();

        loader.put(CLASS_A, v2);
        for (int i = 1; i <= 4; i++) {
            clock[0] += MIN;
            runtime.tick();
            check("第 " + i + " 次 tamper 尚未升级", !runtime.selfGuard().isContested(CLASS_A));
        }
        clock[0] += MIN;
        runtime.tick();
        check("第 5 次 tamper 进入 contested", runtime.selfGuard().isContested(CLASS_A));

        Path alert = root.resolve("logs/star_sword.alert.txt");
        String alertText = readAll(alert);
        check("alert 文件存在", Files.isRegularFile(alert));
        check("alert 含 at=", alertText.contains("at="));
        check("alert 含 class", alertText.contains("class=" + CLASS_A));
        check("alert 含 escalated", alertText.contains("selfguard.contested.escalated"));
        String policyLog = readAll(root.resolve("logs/star_sword_policy.log"));
        check("策略日志含 escalated",
                policyLog.contains("selfguard.contested.escalated class=" + CLASS_A));

        clock[0] += MIN;
        runtime.tick();
        String alertAgain = readAll(alert);
        eq("同一 contested 只升级一次", 1, occurrences(alertAgain,
                "selfguard.contested.escalated"));
        eq("contested 状态心跳为 tampered", "tampered", runtime.selfguardState());
    }

    // ===================== 三通道 =====================

    private static void channelPart(Path root, byte[] v1) throws Exception {
        MutableLoader loader = new MutableLoader();
        loader.put(CLASS_A, v1);
        String[] mode = {"report"};
        long[] clock = {1_000L};
        AtomicLong nativeCounter = new AtomicLong(10L);
        AtomicBoolean agent = new AtomicBoolean(true);
        AtomicLong modCounter = new AtomicLong(20L);
        GuardRuntime runtime = runtime(root, loader, mode, clock, nativeCounter, agent, modCounter);

        runtime.tick(); // 首次 tick 建立 ChannelMonitor 的基线读数
        nativeCounter.incrementAndGet();
        modCounter.incrementAndGet();
        clock[0] += MIN;
        runtime.tick();
        eq("三通道全活 channels=native", "native", runtime.channelState());
        check("状态行含 channels=native", runtime.status().contains("channels=native"));

        agent.set(false);
        modCounter.incrementAndGet();
        clock[0] += MIN;
        runtime.tick();
        eq("仅 mod 活 ⇒ degraded", "degraded", runtime.channelState());
        check("静态 heartbeatChannel 取值合法", List.of("native", "agent", "mod",
                "degraded", "critical").contains(GuardRuntime.heartbeatChannel()));

        agent.set(false);
        clock[0] += MIN;
        runtime.tick();
        eq("三通道全死 ⇒ critical", "critical", runtime.channelState());
        check("静态 heartbeatChannel 全死时为 critical",
                "critical".equals(GuardRuntime.heartbeatChannel()));

        Path critical = root.resolve("logs/star_sword.critical.txt");
        check("critical 文件存在", Files.isRegularFile(critical));
        List<String> lines = Files.readAllLines(critical, StandardCharsets.UTF_8);
        check("critical 含 ChannelMonitor 的 pid 行",
                lines.stream().anyMatch(line -> line.contains("pid=")));
        String detail = lines.stream()
                .filter(line -> line.contains("lastAlive="))
                .reduce((a, b) -> b)
                .orElse("");
        check("critical 追加行含 lastAlive=", detail.contains("lastAlive="));
        check("critical 追加行含 lastAliveAt=", detail.contains("lastAliveAt="));
        check("critical 追加行含 recentTampered=", detail.contains("recentTampered="));
        eq("最后成功通道记录为 mod", "mod", lastAliveValue(detail));

        clock[0] += MIN;
        runtime.tick();
        List<String> after = Files.readAllLines(critical, StandardCharsets.UTF_8);
        eq("持续 critical 不重复追加 detail", 1L, after.stream()
                .filter(line -> line.contains("lastAlive=")).count());

        check("status 含 contested=", runtime.status().contains("contested="));
        check("status 含 tampered=", runtime.status().contains("tampered="));
        check("recovery 含 channels=", runtime.recovery().contains("channels="));
        check("recovery 含 seat=", runtime.recovery().contains("seat="));
        check("静态 statusLine 可调用", GuardRuntime.statusLine().contains("selfguard="));
    }

    // ===================== start/stop（独立实例） =====================

    private static void lifecyclePart(Path root, byte[] v1) throws Exception {
        MutableLoader loader = new MutableLoader();
        loader.put(CLASS_A, v1);
        String[] mode = {"report"};
        long[] clock = {1_000L};
        GuardRuntime runtime = runtime(root, loader, mode, clock,
                new AtomicLong(), new AtomicBoolean(), new AtomicLong());
        runtime.start();
        runtime.start();
        check("start 后运行中", runtime.isRunning());
        check("worker 为 daemon", runtime.workerIsDaemon());
        runtime.stop();
        runtime.stop();
        check("stop 后已停止", !runtime.isRunning());
        eq("start/stop 不产生重复 tick", 0L, runtime.ticksExecuted());
    }

    // ===================== fixture / helpers =====================

    private static GuardRuntime runtime(Path root, MutableLoader loader, String[] mode,
                                        long[] clock, AtomicLong nativeCounter,
                                        AtomicBoolean agent, AtomicLong modCounter) {
        GuardRuntime.Config config = new GuardRuntime.Config();
        config.baselineFile = root.resolve("config/star_sword/selfguard.baseline.tsv");
        config.policyLogFile = root.resolve("logs/star_sword_policy.log");
        config.alertFile = root.resolve("logs/star_sword.alert.txt");
        config.criticalFile = root.resolve("logs/star_sword.critical.txt");
        config.classLoader = loader;
        config.criticalClasses = List.of(CLASS_A);
        config.restorer = (className, standardBytes) -> {
            loader.put(className, standardBytes);
            return true;
        };
        config.nativeAlive = nativeCounter::get;
        config.agentAlive = agent::get;
        config.modAlive = modCounter::get;
        config.policyMode = () -> mode[0];
        config.clockMillis = () -> clock[0];
        config.minTickIntervalMillis = 900L;
        config.periodMillis = 60_000L;
        return new GuardRuntime(config);
    }

    private static int countOccurrences(String text, String needle) {
        if (text == null || needle == null || needle.isEmpty()) {
            return 0;
        }
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    private static String body(int value) {        return "    private int state = 1;\n"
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

    private static String readAll(Path file) {
        try {
            return Files.isRegularFile(file)
                    ? Files.readString(file, StandardCharsets.UTF_8) : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        int from = 0;
        while (true) {
            int index = text.indexOf(needle, from);
            if (index < 0) {
                return count;
            }
            count++;
            from = index + needle.length();
        }
    }

    private static String lastAliveValue(String line) {
        int index = line.indexOf("lastAlive=");
        if (index < 0) {
            return "";
        }
        int start = index + "lastAlive=".length();
        int end = line.indexOf(' ', start);
        return end < 0 ? line.substring(start) : line.substring(start, end);
    }

    private static boolean hasWorkerThread() {
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (GuardRuntime.THREAD_NAME.equals(thread.getName()) && thread.isDaemon()) {
                return true;
            }
        }
        return false;
    }

    private static void restore(String key, String value) {
        try {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        } catch (SecurityException ignored) {
            // 测试结束清理失败不影响结果
        }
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
            // 清理失败不影响断言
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

    /** 可变的类资源加载器：测试直接改字节，不需要落盘到 classpath。 */
    private static final class MutableLoader extends ClassLoader {

        private final Map<String, byte[]> resources = new HashMap<>();

        private MutableLoader() {
            super(GuardRuntimeTest.class.getClassLoader());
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
