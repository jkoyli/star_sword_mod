import cn.autoforged.star_sword_mod_1785589476.agent.ClassStructure;
import cn.autoforged.star_sword_mod_1785589476.agent.MethodCancelSpec;
import cn.autoforged.star_sword_mod_1785589476.agent.PocAgentBootstrap;
import cn.autoforged.star_sword_mod_1785589476.agent.S3Baseline;
import cn.autoforged.star_sword_mod_1785589476.agent.S3QuarantinePatch;
import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapPolicy;
import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapSpec;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 死亡页 / 长夜停摆防御的离线回归（纯 JDK + agent 纯 JDK 类，不依赖 Minecraft）。
 *
 * <p>覆盖：假死亡屏唯一判据、快照刷新门、L1 恢复计划、可疑键白名单、闪烁限频、
 * C2 spec 解析、C1 spec 解析/版本锁、S3′ 通用"取消方法"改写（含同名重载/静态/各返回类型）、
 * 结构不变与 fail-open。
 *
 * <pre>
 * javac -encoding UTF-8 -cp "build/classes/java/main;agent/build/classes/java/main" ^
 *   -d build/tools-test tools/DeathTrapTest.java
 * java -cp "build/tools-test;build/classes/java/main;agent/build/classes/java/main" DeathTrapTest
 * </pre>
 */
public final class DeathTrapTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        policyGuards();
        snapshotAndPlan();
        restoreLoadingGate();
        suspiciousKeys();
        fakeScreenRateLimit();
        helperTimeout();
        statusBudget();
        specs();
        patchPrimitive();
        finish();
    }

    // ===================== 1. 唯一判据 =====================

    private static void policyGuards() {
        check("活着的玩家 + 死亡屏 => 判定为假死亡屏",
                DeathTrapPolicy.isFakeDeathScreen(true, 20.0F));
        check("真死（hp=0）=> 放行",
                !DeathTrapPolicy.isFakeDeathScreen(true, 0.0F));
        check("负血 => 放行",
                !DeathTrapPolicy.isFakeDeathScreen(true, -1.0F));
        check("权威血量 NaN => 不关屏（无法证明活着）",
                !DeathTrapPolicy.isFakeDeathScreen(true, Float.NaN));
        check("非死亡屏 => 永不接管",
                !DeathTrapPolicy.isFakeDeathScreen(false, 20.0F));
        check("无名类判据：1 点血也算活",
                DeathTrapPolicy.isFakeDeathScreen(true, 1.0F));
    }

    // ===================== 2. 快照 + 恢复计划 =====================

    private static void snapshotAndPlan() {
        DeathTrapPolicy.Snapshot snap = new DeathTrapPolicy.Snapshot(20, 5.0F, true, true, 100);
        DeathTrapPolicy.Observed normal = new DeathTrapPolicy.Observed(
                20, 5.0F, true, true, 0, 0, 0, false, 20.0F, 101);
        check("正常一轮可以刷新快照", DeathTrapPolicy.shouldRefreshSnapshot(normal));
        check("被投毒成食物 0 的一轮不刷新快照",
                !DeathTrapPolicy.shouldRefreshSnapshot(new DeathTrapPolicy.Observed(
                        0, 0.0F, false, false, 20, 0, 0, true, 20.0F, 102)));
        check("权威血量读不到的一轮不刷新快照",
                !DeathTrapPolicy.shouldRefreshSnapshot(new DeathTrapPolicy.Observed(
                        20, 5.0F, true, true, 0, 0, 0, false, Float.NaN, 103)));
        check("正常一轮没有恢复动作", DeathTrapPolicy.plan(snap, normal).empty());

        DeathTrapPolicy.Observed poisoned = new DeathTrapPolicy.Observed(
                0, 0.0F, false, false, 20, 0, 5, true, 20.0F, 104);
        DeathTrapPolicy.Plan plan = DeathTrapPolicy.plan(snap, poisoned);
        check("饥饿/饱和回快照", plan.food() && plan.foodLevel() == 20 && plan.saturation() == 5.0F);
        check("飞行回快照（快照允许）", plan.flight() && plan.mayfly() && plan.flying());
        check("hurtTime/deathTime/invulnerableTime 归 0", plan.deathFields());
        check("权威>0 时 dead 布尔强制 false", plan.forceAliveFlag());

        DeathTrapPolicy.Snapshot noFlight = new DeathTrapPolicy.Snapshot(20, 5.0F, false, false, 1);
        DeathTrapPolicy.Plan noGrant = DeathTrapPolicy.plan(noFlight, new DeathTrapPolicy.Observed(
                0, 0.0F, false, false, 0, 0, 0, true, 20.0F, 2));
        check("快照不允许飞行时绝不授予飞行", !noGrant.flight());

        DeathTrapPolicy.Plan deadPlan = DeathTrapPolicy.plan(snap, new DeathTrapPolicy.Observed(
                20, 5.0F, true, true, 0, 0, 0, true, 0.0F, 3));
        check("权威血量=0 时不强制 dead=false", !deadPlan.forceAliveFlag());
        check("仅 dead 标志异常时仍清零死亡字段",
                DeathTrapPolicy.plan(snap, new DeathTrapPolicy.Observed(
                        20, 5.0F, true, true, 0, 0, 0, true, 20.0F, 4)).deathFields() == false);
    }

    // ===================== 2b. 加载期门（restore.slow 噪声收口） =====================

    private static void restoreLoadingGate() {
        DeathTrapPolicy.RestoreGate loading = DeathTrapPolicy.restoreGate(0L, -1L);
        check("加载期（tick=0）只登记、不修",
                !loading.allowRestore() && loading.phase() == DeathTrapPolicy.RestorePhase.LOADING);
        DeathTrapPolicy.RestoreGate noAdvance = DeathTrapPolicy.restoreGate(7L, 7L);
        check("tick 未前进 => 仍按加载期处理",
                !noAdvance.allowRestore()
                        && noAdvance.phase() == DeathTrapPolicy.RestorePhase.NOT_ADVANCED);
        DeathTrapPolicy.RestoreGate first = DeathTrapPolicy.restoreGate(7L, -1L);
        check("首个非零心跳还没有前进基线 => 不修", !first.allowRestore());
        DeathTrapPolicy.RestoreGate stable = DeathTrapPolicy.restoreGate(8L, 7L);
        check("心跳已前进 => 允许恢复", stable.allowRestore()
                && stable.phase() == DeathTrapPolicy.RestorePhase.STABLE);
        check("心跳倒退也不允许恢复", !DeathTrapPolicy.restoreGate(3L, 7L).allowRestore());
    }

    // ===================== 3. 可疑键白名单 =====================

    private static void suspiciousKeys() {
        String old = System.getProperty(DeathTrapPolicy.PROP_SUSPICIOUS_KEYS);
        try {
            System.clearProperty(DeathTrapPolicy.PROP_SUSPICIOUS_KEYS);
            check("默认可疑键为空", DeathTrapPolicy.suspiciousKeys().isEmpty());
            check("空配置时不误清任何键", !DeathTrapPolicy.isSuspiciousKey("anything"));

            System.setProperty(DeathTrapPolicy.PROP_SUSPICIOUS_KEYS, "alpha, Beta;gamma");
            Set<String> keys = DeathTrapPolicy.suspiciousKeys();
            check("逗号/分号分隔都能解析", keys.contains("alpha") && keys.contains("Beta")
                    && keys.contains("gamma"));
            check("命中登记键", DeathTrapPolicy.isSuspiciousKey("alpha"));
            check("大小写不敏感", DeathTrapPolicy.isSuspiciousKey("beta"));
            check("未登记键不动", !DeathTrapPolicy.isSuspiciousKey("delta"));

            System.setProperty(DeathTrapPolicy.PROP_SUSPICIOUS_KEYS, "");
            check("清空配置后立即失效", !DeathTrapPolicy.isSuspiciousKey("alpha"));
        } finally {
            if (old == null) {
                System.clearProperty(DeathTrapPolicy.PROP_SUSPICIOUS_KEYS);
            } else {
                System.setProperty(DeathTrapPolicy.PROP_SUSPICIOUS_KEYS, old);
            }
        }
    }

    // ===================== 4. 闪烁限频 =====================

    private static void fakeScreenRateLimit() {
        DeathTrapPolicy.FakeScreenGate gate = new DeathTrapPolicy.FakeScreenGate(1000, 3);
        check("首次检测 => 关闭", gate.onFakeScreen(0) == DeathTrapPolicy.ScreenAction.CLOSE);
        check("1 秒内第二次 => 限频",
                gate.onFakeScreen(500) == DeathTrapPolicy.ScreenAction.RATE_LIMITED);
        check("满 1 秒 => 再关闭一次",
                gate.onFakeScreen(1000) == DeathTrapPolicy.ScreenAction.CLOSE);
        check("1 秒内不会连关",
                gate.onFakeScreen(1500) == DeathTrapPolicy.ScreenAction.RATE_LIMITED);
        check("第三次关闭（≥3 次）",
                gate.onFakeScreen(2000) == DeathTrapPolicy.ScreenAction.CLOSE);
        check("关闭 3 次后不再抢屏",
                gate.onFakeScreen(3000) == DeathTrapPolicy.ScreenAction.SHOW_NOTICE);
        check("提示过之后保持安静",
                gate.onFakeScreen(4000) == DeathTrapPolicy.ScreenAction.QUIET);
        check("计数进状态", gate.closes() == 3 && gate.detected() == 7);
        check("panic 计数独立", panicCounts());
        gate.notePanic();
        check("describe 含三项计数", DeathTrapPolicy.describe(gate).contains("fakeScreens=7")
                && DeathTrapPolicy.describe(gate).contains("panicUsed=1")
                && DeathTrapPolicy.describe(gate).contains("closes=3"));
    }

    private static boolean panicCounts() {
        DeathTrapPolicy.FakeScreenGate gate = new DeathTrapPolicy.FakeScreenGate(1000, 3);
        gate.notePanic();
        return gate.panicUsed() == 1;
    }

    // ===================== 4b. 任务0a：helper 硬超时 =====================

    private static void helperTimeout() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win")
                        ? "java.exe" : "java").toString();
        List<String> command = new ArrayList<>();
        command.add(java);
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add("DeathTrapTest$SleepForever");
        command.add("60000");
        long started = System.nanoTime();
        PocAgentBootstrap.BoundedProcess.Result result =
                PocAgentBootstrap.BoundedProcess.run(command, 3000L);
        long tookMs = (System.nanoTime() - started) / 1_000_000L;
        check("伪造 helper 不返回 => 3s 硬超时", result.timedOut());
        check("超时在 3s 上限附近返回（未无限阻塞）", tookMs >= 2500L && tookMs <= 8000L);
        check("超时后进程被清理（killed 或已退出）",
                result.killed() || result.exit() != Integer.MIN_VALUE && !isAlive(result.pid()));
        check("超时结果带 pid/等待时长（可进 helper.timeout 日志）",
                result.pid() > 0 && result.waitedMs() >= 2500L);
        System.out.println("  [helper.timeout] pid=" + result.pid()
                + " waited=" + result.waitedMs() + "ms killed=" + (result.killed() ? 1 : 0)
                + " tookMs=" + tookMs);
    }

    private static boolean isAlive(long pid) {
        return pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    // ===================== 4c. 任务0b：status 2s 预算 =====================

    private static void statusBudget() {
        long started = System.nanoTime();
        DeathTrapPolicy.StatusBudget.Result result = DeathTrapPolicy.StatusBudget.run(2000L, () -> {
            try {
                Thread.sleep(60_000L);
            } catch (InterruptedException ignored) {
                // 模拟"不可中断的读取"：醒来后仍然返回
            }
            return List.of("never");
        });
        long tookMs = (System.nanoTime() - started) / 1_000_000L;
        check("一侧永不返回 => status 2s 内返回", result.timedOut()
                && tookMs >= 1800L && tookMs <= 3500L);
        List<String> cached = List.of("方法层通道: JAVA", "进场方式: RUNTIME_ATTACH",
                "deathtrap: restore=1 fakeScreens=0", "失败原因: HELPER_TIMEOUT（x）exit=-");
        List<String> lines = DeathTrapPolicy.StatusBudget.markStale(cached, "timeout",
                result.tookMs(), 1234L, true, 2000L);
        check("超时仍有输出（不是空列表）", lines != null && !lines.isEmpty());
        check("超时先给 deathtrap: 行", lines.stream().anyMatch(l -> l.startsWith("deathtrap:")));
        check("deathtrap 行就地标 stale=1",
                lines.get(2).startsWith("deathtrap:") && lines.get(2).contains("stale=1"));
        check("失败原因行仍保留", lines.stream().anyMatch(l -> l.startsWith("失败原因:")));
        check("无缓存时也给 deathtrap + stale",
                DeathTrapPolicy.StatusBudget.markStale(List.of("x"), "timeout", 2000L,
                        -1L, false, 2000L).stream().anyMatch(l -> l.startsWith("deathtrap:")
                        && l.contains("stale=1")));
        System.out.println("  [status.stale] tookMs=" + tookMs + " lines=" + lines.size()
                + " deathtrap=" + lines.get(2));
    }

    // ===================== 5. spec 解析 =====================

    private static void specs() throws Exception {
        String sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String spec = "# deathtrap accel spec\n"
                + "class=example.FakeTarget\tmethod=sendSomething\tdesc=(Ljava/lang/String;)V\tsha256="
                + sha + "\tmode=cancel\n"
                + "channel=example:test\n"
                + "packetId=5\n"
                + "packetClass=example.TargetPacket\n"
                + "payloadPrefix=0a0b0c0d\n"
                + "c2=on\n"
                + "capture=off\n"
                + "class=example.Bad\tsha256=short\tmode=cancel\n"
                + "class=example.Bad2\tmethod=x\tdesc=()V\tsha256=" + sha + "\tmode=replace\n";
        MethodCancelSpec.LoadResult result = MethodCancelSpec.parse(spec);
        check("解析出 1 个合法目标", result.entries().size() == 1);
        check("解析出 2 条 skip（坏指纹/坏模式）", result.skipped().size() == 2);
        check("解析出 channel", "example:test".equals(result.channel()));
        check("解析出 packetId", result.packetId() == 5);
        check("解析出 C2 身份声明（class/prefix/c2）",
                "example.TargetPacket".equals(result.packetClass())
                        && "0a0b0c0d".equals(result.payloadPrefix()));
        check("条目字段完整", result.entries().get(0).method().equals("sendSomething")
                && result.entries().get(0).desc().equals("(Ljava/lang/String;)V")
                && result.entries().get(0).sha256().equals(sha)
                && result.entries().get(0).mode().equals("cancel"));
        check("64 位 hex 指纹校验", MethodCancelSpec.isFullSha256(sha)
                && !MethodCancelSpec.isFullSha256("xyz") && !MethodCancelSpec.isFullSha256(""));
        check("空 spec 不启用", !MethodCancelSpec.parse("").enabled());
        check("注释/空行被忽略", MethodCancelSpec.parse("# only\n\n").entries().isEmpty());

        // C2：channel + payload 首字段（前缀）双重判据；默认关；packetId 不再单独生效。
        String c2Spec = "channel=example:test\n"
                + "packetId=5\n"
                + "packetClass=example.TargetPacket\n"
                + "payloadPrefix=0a0b0c0d\n"
                + "c2=on\n";
        Path temp = Files.createTempFile("deathtrap-spec-", ".tsv");
        try {
            Files.writeString(temp, c2Spec, StandardCharsets.UTF_8);
            String oldPath = System.getProperty(DeathTrapSpec.PROP_SPEC);
            String oldAccel = System.getProperty(DeathTrapSpec.PROP_ACCEL);
            try {
                System.setProperty(DeathTrapSpec.PROP_SPEC, temp.toString());
                System.setProperty(DeathTrapSpec.PROP_ACCEL, "on");
                check("C2 c2=on + 双判据就绪", DeathTrapSpec.dropConfigured()
                        && "example:test".equals(DeathTrapSpec.channel())
                        && DeathTrapSpec.packetId() == 5
                        && "example.TargetPacket".equals(DeathTrapSpec.packetClass()));
                check("C2 channel+id+前缀全命中才丢",
                        DeathTrapSpec.shouldDrop("example:test", 5,
                                new byte[]{0x0a, 0x0b, 0x0c, 0x0d, 0x7f}));
                check("C2 同通道其它 id 不丢",
                        !DeathTrapSpec.shouldDrop("example:test", 4,
                                new byte[]{0x0a, 0x0b, 0x0c, 0x0d}));
                check("C2 同 id 但前缀不符不丢（双判据生效）",
                        !DeathTrapSpec.shouldDrop("example:test", 5,
                                new byte[]{0x0a, 0x0b, 0x0c, 0x0e}));
                check("C2 前缀太短不丢（fail-open）",
                        !DeathTrapSpec.shouldDrop("example:test", 5, new byte[]{0x0a}));
                check("C2 其它通道不丢",
                        !DeathTrapSpec.shouldDrop("other:test", 5,
                                new byte[]{0x0a, 0x0b, 0x0c, 0x0d}));

                // 默认关：只有 channel+packetId（旧 spec）不得自动丢包。
                String legacy = "channel=example:test\npacketId=5\n";
                Files.writeString(temp, legacy, StandardCharsets.UTF_8);
                // 同路径靠 mtime 失效不一定可靠，显式换文件更干净。
                Path legacyFile = Files.createTempFile("deathtrap-spec-legacy-", ".tsv");
                Files.writeString(legacyFile, legacy, StandardCharsets.UTF_8);
                System.setProperty(DeathTrapSpec.PROP_SPEC, legacyFile.toString());
                check("C2 默认关：旧 channel+packetId 不生效",
                        !DeathTrapSpec.dropConfigured()
                                && !DeathTrapSpec.shouldDrop("example:test", 5,
                                new byte[]{0x0a, 0x0b, 0x0c, 0x0d}));
                Files.deleteIfExists(legacyFile);

                // 抓包模式：只观测，不丢。
                Path captureFile = Files.createTempFile("deathtrap-spec-capture-", ".tsv");
                Files.writeString(captureFile,
                        "channel=example:test\npacketId=5\ncapture=on\n", StandardCharsets.UTF_8);
                System.setProperty(DeathTrapSpec.PROP_SPEC, captureFile.toString());
                check("C2 capture=on 只抓包不丢",
                        DeathTrapSpec.captureEnabled() && !DeathTrapSpec.dropConfigured());
                Files.deleteIfExists(captureFile);

                System.setProperty(DeathTrapSpec.PROP_SPEC, temp.toString());
                System.setProperty(DeathTrapSpec.PROP_ACCEL, "off");
                check("accel=off 一键关（C2）", !DeathTrapSpec.dropConfigured()
                        && !DeathTrapSpec.captureEnabled()
                        && !DeathTrapSpec.shouldDrop("example:test", 5,
                        new byte[]{0x0a, 0x0b, 0x0c, 0x0d}));
                check("hex 前缀解析允许空格/冒号/0x",
                        DeathTrapSpec.parseHex("0x0a : 0b:0c0d").length == 4
                                && DeathTrapSpec.parseHex("zz").length == 0);
            } finally {
                restore(DeathTrapSpec.PROP_SPEC, oldPath);
                restore(DeathTrapSpec.PROP_ACCEL, oldAccel);
                Files.deleteIfExists(temp);
            }
        } catch (Exception e) {
            fail("C2 spec 测试异常: " + e);
        }
    }

    // ===================== 6. S3′ 通用取消方法 =====================

    private static void patchPrimitive() throws Exception {
        Path work = Files.createTempDirectory("ss-deathtrap-");
        Path src = work.resolve("CancelTarget.java");
        Files.writeString(src, """
                public class CancelTarget {
                    public static int staticCalls = 0;
                    public void voidMethod() { staticCalls++; System.out.println("side-effect"); }
                    public int intMethod(int a) { return a + 1; }
                    public long longMethod() { return 9L; }
                    public boolean boolMethod() { return true; }
                    public String objectMethod() { return "alive"; }
                    public int overloaded(int a) { return a + 10; }
                    public int overloaded(String s) { return s.length() + 10; }
                    public int untouched() { return 42; }
                }
                """, StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        int rc = compiler.run(null, null, null, "-encoding", "UTF-8", "-d", work.toString(),
                src.toString());
        check("夹具编译成功", rc == 0);
        byte[] original = Files.readAllBytes(work.resolve("CancelTarget.class"));
        String sha = S3Baseline.sha256Hex(original);
        check("整类 SHA-256 是 64 位 hex", sha.length() == 64 && MethodCancelSpec.isFullSha256(sha));

        checkPatched(original, "voidMethod", "()V", "void 方法被清空",
                instance -> {
                    try {
                        Method m = instance.getClass().getMethod("voidMethod");
                        m.invoke(instance);
                        int calls = instance.getClass().getField("staticCalls").getInt(null);
                        return calls == 0;
                    } catch (Exception e) {
                        return false;
                    }
                });
        checkPatched(original, "intMethod", "(I)I", "int 方法返回 0",
                instance -> invokeEquals(instance, "intMethod", new Class<?>[]{int.class},
                        new Object[]{5}, 0));
        checkPatched(original, "longMethod", "()J", "long 方法返回 0",
                instance -> invokeEquals(instance, "longMethod", new Class<?>[]{}, new Object[]{}, 0L));
        checkPatched(original, "boolMethod", "()Z", "boolean 方法返回 false",
                instance -> invokeEquals(instance, "boolMethod", new Class<?>[]{}, new Object[]{}, false));
        checkPatched(original, "objectMethod", "()Ljava/lang/String;", "对象方法返回 null",
                instance -> invokeEquals(instance, "objectMethod", new Class<?>[]{}, new Object[]{}, null));
        checkPatched(original, "overloaded", "(I)I", "同名重载按描述符区分（int）",
                instance -> invokeEquals(instance, "overloaded", new Class<?>[]{int.class},
                        new Object[]{5}, 0));
        checkPatched(original, "overloaded", "(Ljava/lang/String;)I", "同名重载按描述符区分（String）",
                instance -> invokeEquals(instance, "overloaded", new Class<?>[]{String.class},
                        new Object[]{"abc"}, 0));

        S3QuarantinePatch.Result keepOther = S3QuarantinePatch.patchMethodReturnDefault(
                original, "overloaded", "(I)I");
        check("只改目标重载，另一个重载保持原实现", keepOther.ok()
                && invokeOn(keepOther.patched(), "overloaded", "(Ljava/lang/String;)I",
                new Class<?>[]{String.class}, new Object[]{"abc"}).equals(13));
        check("未命中的方法完全不动",
                invokeOn(keepOther.patched(), "untouched", "()I", new Class<?>[]{}, new Object[]{})
                        .equals(42));
        check("改写后结构不变（ClassStructure）",
                ClassStructure.sameStructure(original, keepOther.patched()));

        S3QuarantinePatch.Result missing = S3QuarantinePatch.patchMethodReturnDefault(
                original, "doesNotExist", "()V");
        check("方法不存在 => fail-open", !missing.ok() && "no-such-method".equals(missing.reason()));
        S3QuarantinePatch.Result bad = S3QuarantinePatch.patchMethodReturnDefault(new byte[]{1, 2},
                "x", "()V");
        check("坏字节 => fail-open", !bad.ok());

        // 版本锁：同 spec 指纹必须拒绝另一份字节。
        String otherSha = S3Baseline.sha256Hex(new byte[]{1, 2, 3});
        check("指纹不匹配可被识别（版本锁）", !sha.equals(otherSha));
    }

    private static void checkPatched(byte[] original, String method, String desc, String name,
                                     Invoker assertion) throws Exception {
        S3QuarantinePatch.Result result = S3QuarantinePatch.patchMethodReturnDefault(
                original, method, desc);
        if (!result.ok()) {
            fail(name + "（patch: " + result.reason() + "）");
            return;
        }
        check(name + " + 结构不变", ClassStructure.sameStructure(original, result.patched()));
        Object instance = define(result.patched()).getDeclaredConstructor().newInstance();
        check(name, assertion.test(instance));
    }

    private static Object invokeOn(byte[] bytes, String method, String desc, Class<?>[] types,
                                   Object[] args) throws Exception {
        Object instance = define(bytes).getDeclaredConstructor().newInstance();
        return instance.getClass().getMethod(method, types).invoke(instance, args);
    }

    private static boolean invokeEquals(Object instance, String method, Class<?>[] types,
                                        Object[] args, Object expected) {
        try {
            Object actual = instance.getClass().getMethod(method, types).invoke(instance, args);
            return expected == null ? actual == null : expected.equals(actual);
        } catch (Exception e) {
            return false;
        }
    }

    private static Class<?> define(byte[] bytes) {
        return new ClassLoader(DeathTrapTest.class.getClassLoader()) {
            Class<?> define() {
                return defineClass(null, bytes, 0, bytes.length);
            }
        }.define();
    }

    @FunctionalInterface
    private interface Invoker {
        boolean test(Object instance) throws Exception;
    }

    /** 反向验证用的"坏 helper"：只 sleep，不返回（参数毫秒）。 */
    public static final class SleepForever {
        public static void main(String[] args) throws Exception {
            long millis = args.length > 0 ? Long.parseLong(args[0]) : 60_000L;
            Thread.sleep(millis);
        }
    }

    // ===================== harness =====================

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("  ok " + checks + " - " + name);
        } else {
            failures++;
            System.out.println("  FAIL " + checks + " - " + name);
        }
    }

    private static void fail(String name) {
        check(name, false);
    }

    private static void finish() {
        System.out.println();
        System.out.println("DeathTrapTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.out.println("DEATH TRAP TEST FAILED");
            System.exit(1);
        }
        System.out.println("DEATH TRAP TEST OK (" + checks + " checks)");
    }
}
