import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapAttribution;
import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapCounter;
import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapPolicy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * A 段（取消礼让 + 归因 + 反击）的离线回归，纯 JDK、不依赖 Minecraft。
 *
 * <p>覆盖：
 * <ul>
 *   <li>默认值：{@code deathtrap.yield=off}、{@code deathtrap.counter=report}；</li>
 *   <li>限频但<b>永不停手</b>：关满 100 次仍然返回 CLOSE，不会切提示屏/静默；</li>
 *   <li>归因：跳过平台/己方帧，选第一个第三方 jar 帧；只有平台帧 ⇒ unknown；</li>
 *   <li>预算：每会话 8 类、每类 1 次；平台/我方/不可 modify/无来源都拒绝；</li>
 *   <li>真实 {@link DeathTrapAttribution#capture()} 能拿到本测试类（非平台、有 CodeSource）。</li>
 * </ul>
 *
 * <pre>
 * javac -encoding UTF-8 -cp build/classes/java/main -d build/tools-test tools/DeathTrapCounterTest.java
 * java -cp "build/tools-test;build/classes/java/main" DeathTrapCounterTest
 * </pre>
 */
public final class DeathTrapCounterTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        defaults();
        neverYields();
        attribution();
        counterTargetPick();
        guardMode();
        captureRealStack();
        budget();
        finish();
    }

    // ===================== 1. 默认值 =====================

    private static void defaults() {
        String oldYield = System.getProperty(DeathTrapPolicy.PROP_YIELD);
        String oldCounter = System.getProperty(DeathTrapPolicy.PROP_COUNTER);
        String oldMax = System.getProperty(DeathTrapPolicy.PROP_COUNTER_MAX_CLASSES);
        try {
            System.clearProperty(DeathTrapPolicy.PROP_YIELD);
            System.clearProperty(DeathTrapPolicy.PROP_COUNTER);
            System.clearProperty(DeathTrapPolicy.PROP_COUNTER_MAX_CLASSES);
            check("默认 deathtrap.yield=off", !DeathTrapPolicy.yieldEnabled());
            check("默认 noticeAfter=0（永不礼让）", DeathTrapPolicy.noticeAfter() == 0);
            check("默认 deathtrap.counter=report",
                    DeathTrapPolicy.counterMode() == DeathTrapCounter.Mode.REPORT);
            check("默认预算 8 类/每类 1 次",
                    DeathTrapCounter.DefaultLimits.maxClasses() == 8
                            && DeathTrapCounter.DefaultLimits.perClass() == 1);

            System.setProperty(DeathTrapPolicy.PROP_YIELD, "on");
            check("yield=on 才恢复旧提示屏语义", DeathTrapPolicy.yieldEnabled()
                    && DeathTrapPolicy.noticeAfter() > 0);
            System.setProperty(DeathTrapPolicy.PROP_YIELD, "off");
            System.setProperty(DeathTrapPolicy.PROP_COUNTER, "hollow");
            check("counter=hollow 可显式开启",
                    DeathTrapPolicy.counterMode() == DeathTrapCounter.Mode.HOLLOW);
            check("counter 非法值退回默认 report",
                    DeathTrapCounter.Mode.parse("banana") == DeathTrapCounter.Mode.REPORT);
            check("counter=off 可 panic",
                    DeathTrapCounter.Mode.parse("OFF") == DeathTrapCounter.Mode.OFF);
        } finally {
            restore(DeathTrapPolicy.PROP_YIELD, oldYield);
            restore(DeathTrapPolicy.PROP_COUNTER, oldCounter);
            restore(DeathTrapPolicy.PROP_COUNTER_MAX_CLASSES, oldMax);
        }
    }

    // ===================== 2. 限频但永不停手 =====================

    private static void neverYields() {
        // 显式 noticeAfter=0 = 默认档（yield off）。
        DeathTrapPolicy.FakeScreenGate gate = new DeathTrapPolicy.FakeScreenGate(1000, 0);
        int closes = 0;
        int rateLimited = 0;
        for (int i = 0; i < 100; i++) {
            long now = i * 100L; // 每 100ms 检测一次 => 9/10 被限频
            DeathTrapPolicy.ScreenAction action = gate.onFakeScreen(now);
            if (action == DeathTrapPolicy.ScreenAction.CLOSE) {
                closes++;
            } else if (action == DeathTrapPolicy.ScreenAction.RATE_LIMITED) {
                rateLimited++;
            } else {
                check("第 " + i + " 次不得切提示屏/静默（实际 " + action + "）", false);
                return;
            }
        }
        check("100 次检测后仍然没有礼让（无 SHOW_NOTICE/QUIET）", true);
        check("限频生效：只有约 1/秒真正关闭", closes == 10 && rateLimited == 90);
        check("关闭次数持续增长（永不停手）", gate.closes() == 10 && gate.detected() == 100);

        // 关满 100 次（每秒一次）仍然继续关，不会在第 3 次后切提示屏。
        DeathTrapPolicy.FakeScreenGate slow = new DeathTrapPolicy.FakeScreenGate(1000, 0);
        for (int i = 0; i <= 100; i++) {
            DeathTrapPolicy.ScreenAction action = slow.onFakeScreen(i * 1000L);
            if (action != DeathTrapPolicy.ScreenAction.CLOSE) {
                check("第 " + i + " 次（每秒一次）仍应 CLOSE，实际 " + action, false);
                return;
            }
        }
        check("每秒一次时 101 次全部 CLOSE", slow.closes() == 101);
        check("礼让开关 off 时 noticeShown 恒为 false", !slow.noticeShown());

        // 显式 yield=on 的旧行为仍然可选（回滚路径）。
        DeathTrapPolicy.FakeScreenGate legacy = new DeathTrapPolicy.FakeScreenGate(1000, 3);
        legacy.onFakeScreen(0);
        legacy.onFakeScreen(1000);
        legacy.onFakeScreen(2000);
        check("yield=on 旧路径：3 次后 SHOW_NOTICE",
                legacy.onFakeScreen(3000) == DeathTrapPolicy.ScreenAction.SHOW_NOTICE);
    }

    // ===================== 3. 归因 =====================

    private static void attribution() {
        // 从内到外：平台帧 -> 我方帧 -> 第三方帧 A -> 第三方帧 B。
        List<DeathTrapAttribution.Candidate> frames = new ArrayList<>();
        frames.add(frame("net.minecraft.client.Minecraft", "setScreen", null));
        frames.add(frame("cn.autoforged.star_sword_mod_1785589476.mixin.X", "hook",
                "C:\\mods\\self.jar"));
        frames.add(frame("com.example.bad.DeathPage", "open",
                "file:/C:/mods/evil-1.0.jar"));
        frames.add(frame("com.example.bad.Other", "call",
                "file:/C:/mods/evil-1.0.jar"));
        DeathTrapAttribution.Trigger trigger = DeathTrapAttribution.pick(frames);
        check("归因选第一个第三方 jar 帧", trigger != null
                && "com.example.bad.DeathPage".equals(trigger.className())
                && "open".equals(trigger.frame()));
        check("CodeSource 归一化为本地路径",
                trigger != null && "C:\\mods\\evil-1.0.jar".equals(trigger.source()));
        check("日志字段可解析", DeathTrapAttribution.describe(trigger)
                .contains("class=com.example.bad.DeathPage")
                && DeathTrapAttribution.describe(trigger).contains("source=")
                && DeathTrapAttribution.describe(trigger).contains("frame=open"));

        List<DeathTrapAttribution.Candidate> platformOnly = List.of(
                frame("java.lang.Thread", "run", null),
                frame("net.minecraft.client.Minecraft", "setScreen", "C:\\mc\\client.jar"),
                frame("cpw.mods.bootstraplauncher.BootstrapLauncher", "main", null));
        check("只有平台帧 => unknown", DeathTrapAttribution.pick(platformOnly) == null);
        check("unknown 日志", "unknown".equals(DeathTrapAttribution.describe(null)));

        List<DeathTrapAttribution.Candidate> selfOnly = List.of(
                frame("cn.autoforged.star_sword_mod_1785589476.client.FakeDeathScreenGuard",
                        "onDeathScreenRequested", "C:\\mods\\star_sword.jar"));
        check("只有我方帧 => unknown（不把己方当对手）",
                DeathTrapAttribution.pick(selfOnly) == null);

        List<DeathTrapAttribution.Candidate> noSource = List.of(
                frame("com.example.hidden.Dynamic", "invoke", null));
        check("第三方类名但无 CodeSource => unknown（无归属不乱打）",
                DeathTrapAttribution.pick(noSource) == null);

        check("平台分类", DeathTrapAttribution.isPlatformClass("net.minecraft.world.entity.Entity")
                && DeathTrapAttribution.isPlatformClass("org.spongepowered.asm.mixin.Mixin")
                && !DeathTrapAttribution.isPlatformClass("com.example.mod.Thing"));
        check("己方分类", DeathTrapAttribution.isSelfClass(
                "cn.autoforged.star_sword_mod_1785589476.client.PanicKey"));
        check("jrt 来源不算模组 jar",
                DeathTrapAttribution.normalizeSource("jrt:/java.base/java/lang/Object.class") == null);
        check("file 来源去掉协议头",
                "C:\\x\\mod.jar".equals(
                        DeathTrapAttribution.normalizeSource("file:/C:/x/mod.jar")));
    }

    /**
     * A3：若第一个第三方帧就是屏幕类本身，目标上移到调用者（kind=caller）；
     * 否则目标就是屏幕类（kind=screen）。
     */
    private static void counterTargetPick() {
        // 这个纯 pick 只看帧列表；Capture 版需要真实栈，这里直接复用 Candidate 列表逻辑。
        List<DeathTrapAttribution.Candidate> frames = List.of(
                frame("net.minecraft.client.Minecraft", "setScreen", null),
                frame("com.example.bad.ScreenPage", "open",
                        "C:\\mods\\evil.jar"),
                frame("com.example.bad.Caller", "trigger",
                        "C:\\mods\\evil.jar"));
        DeathTrapAttribution.Trigger first = DeathTrapAttribution.pick(frames);
        check("普通归因仍取第一个第三方帧",
                first != null && "com.example.bad.ScreenPage".equals(first.className()));

        // caller 选择是纯逻辑；用构造帧列表验证“跳过屏幕类后取上一层”。
        DeathTrapAttribution.TargetChoice caller = DeathTrapAttribution.pickTarget(List.of(
                frame("net.minecraft.client.Minecraft", "setScreen", null),
                frame("com.example.bad.ScreenPage", "open", "C:\\mods\\evil.jar"),
                frame("com.example.bad.Caller", "trigger", "C:\\mods\\evil.jar")),
                "com.example.bad.ScreenPage");
        check("屏幕类在栈里 => 目标上移到 caller",
                caller != null && "caller".equals(caller.kind())
                        && "com.example.bad.Caller".equals(caller.trigger().className()));
        DeathTrapAttribution.TargetChoice screenOnly = DeathTrapAttribution.pickTarget(List.of(
                frame("com.example.bad.ScreenPage", "open", "C:\\mods\\evil.jar")),
                "com.example.bad.ScreenPage");
        check("只有屏幕类可归因 => 目标仍是 screen",
                screenOnly != null && "screen".equals(screenOnly.kind())
                        && "com.example.bad.ScreenPage".equals(screenOnly.trigger().className()));
        DeathTrapAttribution.TargetChoice plain = DeathTrapAttribution.pickTarget(List.of(
                frame("com.example.bad.Caller", "trigger", "C:\\mods\\evil.jar")),
                "com.example.other.Screen");
        check("屏幕类不在栈里 => kind=screen",
                plain != null && "screen".equals(plain.kind()));

        // 真实抓栈：当前类当屏幕 => 只有屏幕类可归因 => screen。
        DeathTrapAttribution.CounterTarget target =
                DeathTrapAttribution.captureCounterTarget(DeathTrapCounterTest.class.getName());
        check("真实栈里屏幕类只剩自己时 kind=screen",
                target != null && "screen".equals(target.kind())
                        && target.trigger().className().equals(DeathTrapCounterTest.class.getName()));
        DeathTrapAttribution.CounterTarget self =
                DeathTrapAttribution.captureCounterTarget("com.example.not.TheScreen");
        check("屏幕类不是当前类时 kind=screen",
                self != null && "screen".equals(self.kind())
                        && self.trigger().className().equals(DeathTrapCounterTest.class.getName()));
    }

    // ===================== 3b. guard 模式（A4） =====================

    private static void guardMode() throws Exception {
        Path dir = java.nio.file.Files.createTempDirectory("ss-guard-mode-");
        Path status = dir.resolve(".deathtrap-native");
        String old = System.getProperty(cn.autoforged.star_sword_mod_1785589476.helper
                .DeathTrapGuardMode.PROP_STATUS);
        try {
            System.setProperty(cn.autoforged.star_sword_mod_1785589476.helper
                    .DeathTrapGuardMode.PROP_STATUS, status.toString());
            check("状态文件缺失 => java-fallback",
                    "java-fallback".equals(cn.autoforged.star_sword_mod_1785589476.helper
                            .DeathTrapGuardMode.mode()));
            java.nio.file.Files.writeString(status,
                    "pid=" + ProcessHandle.current().pid() + "\narmed=1\npath=native\nreason=ok\n",
                    java.nio.charset.StandardCharsets.UTF_8);
            check("pid 匹配 + armed=1 => native",
                    "native".equals(cn.autoforged.star_sword_mod_1785589476.helper
                            .DeathTrapGuardMode.mode()));
            java.nio.file.Files.writeString(status,
                    "pid=" + (ProcessHandle.current().pid() + 1) + "\narmed=1\n",
                    java.nio.charset.StandardCharsets.UTF_8);
            check("pid 不符（上一进程的旧文件）=> java-fallback",
                    "java-fallback".equals(cn.autoforged.star_sword_mod_1785589476.helper
                            .DeathTrapGuardMode.mode()));
            java.nio.file.Files.writeString(status,
                    "pid=" + ProcessHandle.current().pid() + "\narmed=0\n",
                    java.nio.charset.StandardCharsets.UTF_8);
            check("armed=0 => java-fallback",
                    "java-fallback".equals(cn.autoforged.star_sword_mod_1785589476.helper
                            .DeathTrapGuardMode.mode()));
            check("状态行带 deathtrap.guard=",
                    cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapGuardMode.describe()
                            .startsWith("deathtrap.guard="));
        } finally {
            if (old == null) {
                System.clearProperty(cn.autoforged.star_sword_mod_1785589476.helper
                        .DeathTrapGuardMode.PROP_STATUS);
            } else {
                System.setProperty(cn.autoforged.star_sword_mod_1785589476.helper
                        .DeathTrapGuardMode.PROP_STATUS, old);
            }
        }
    }

    /** 真实抓栈：本测试类不是平台类、也不是我方类，且从 build/tools-test 目录加载 => 可归因。 */
    private static void captureRealStack() {
        DeathTrapAttribution.Captured captured = DeathTrapAttribution.captureTrigger();
        check("真实抓栈能归因到非平台调用者", captured != null
                && captured.trigger().className().equals(DeathTrapCounterTest.class.getName()));
        check("抓栈同时带回运行期 Class", captured != null
                && captured.type() == DeathTrapCounterTest.class);
        // 离线日志样例（与线上 ModLog 的 deathtrap.trigger 行同格式）。
        System.out.println("  [deathtrap.trigger] " + DeathTrapAttribution.describe(
                captured == null ? null : captured.trigger()));
        System.out.println("  [deathtrap.trigger] "
                + DeathTrapAttribution.describe(DeathTrapAttribution.pick(List.of())));
    }

    // ===================== 4. 预算 / 护栏 =====================

    private static void budget() {
        DeathTrapCounter.Budget budget = new DeathTrapCounter.Budget(8, 1);
        String mod = "C:\\mods\\evil.jar";
        int accepted = 0;
        for (int i = 0; i < 8; i++) {
            if (budget.admit("com.example.bad.Class" + i, mod, true, false, false).accepted()) {
                accepted++;
            }
        }
        check("8 个不同类全部准入", accepted == 8 && budget.total() == 8);
        DeathTrapCounter.Decision ninth =
                budget.admit("com.example.bad.Class9", mod, true, false, false);
        check("第 9 个类被会话预算拒绝",
                !ninth.accepted() && "budget-classes".equals(ninth.reason()));

        DeathTrapCounter.Budget one = new DeathTrapCounter.Budget(8, 1);
        check("第一次准入", one.admit("com.example.bad.A", mod, true, false, false).accepted());
        DeathTrapCounter.Decision again = one.admit("com.example.bad.A", mod, true, false, false);
        check("同一个类第二次拒绝（每类 1 次）",
                !again.accepted() && "budget-class".equals(again.reason()));

        check("平台类拒绝", refuseReason(new DeathTrapCounter.Budget(), "platform"));
        check("我方类拒绝", refuseReason(new DeathTrapCounter.Budget(), "self"));
        check("无归属拒绝", refuseReason(new DeathTrapCounter.Budget(), "unknown"));

        DeathTrapCounter.Budget modifiable = new DeathTrapCounter.Budget();
        DeathTrapCounter.Decision unmodifiable =
                modifiable.admit("com.example.bad.B", mod, false, false, false);
        check("不可 modify 拒绝",
                !unmodifiable.accepted() && "unmodifiable".equals(unmodifiable.reason()));
        check("拒绝不占预算", modifiable.total() == 0);

        DeathTrapCounter.Budget max = new DeathTrapCounter.Budget(8, 1);
        check("maxClasses 可配", max.maxClasses() == 8 && max.perClass() == 1);
        check("状态行含 countered", max.describe().contains("countered=0/8"));
    }

    private static boolean refuseReason(DeathTrapCounter.Budget budget, String reason) {
        DeathTrapCounter.Decision decision;
        switch (reason) {
            case "platform" -> decision = budget.admit("net.minecraft.client.Minecraft",
                    "C:\\mc\\client.jar", true, true, false);
            case "self" -> decision = budget.admit(
                    "cn.autoforged.star_sword_mod_1785589476.client.X",
                    "C:\\mods\\star_sword.jar", true, false, true);
            default -> decision = budget.admit("com.example.bad.C", null, true, false, false);
        }
        return !decision.accepted() && reason.equals(decision.reason());
    }

    // ===================== harness =====================

    private static DeathTrapAttribution.Candidate frame(String className, String method,
                                                        String source) {
        return new DeathTrapAttribution.Candidate(className, method, source,
                DeathTrapAttribution.isPlatformClass(className),
                DeathTrapAttribution.isSelfClass(className));
    }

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

    private static void finish() {
        System.out.println();
        System.out.println("DeathTrapCounterTest: " + checks + " checks, " + failures
                + " failure(s)");
        if (failures > 0) {
            System.out.println("DEATHTRAP COUNTER TEST FAILED");
            System.exit(1);
        }
        System.out.println("DEATHTRAP COUNTER TEST OK (" + checks + " checks)");
    }
}
