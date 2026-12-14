import cn.autoforged.star_sword_mod_1785589476.guard.EventGate;
import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * <b>P4-F3 事件闸门离线回归</b>（纯 JDK，不启动 Minecraft/Forge/PolicyBootstrap）。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/p4-event-test -cp "build/classes/java/main;build/tools-test" ^
 *   -sourcepath src/main/java tools/EventGateTest.java
 * java -cp "build/p4-event-test;build/classes/java/main" EventGateTest
 * </pre>
 *
 * <p>刻意使用 {@link EventGate#shouldSkip(String, String, String, String)} 显式 mode 参数：
 * 判定结果不依赖进程里有没有策略运行时，避免测试受 PolicyBootstrap/策略文件影响。
 */
public final class EventGateTest {

    private static final String SELF = "cn.autoforged.star_sword_mod_1785589476.";
    private static final String FOREIGN = "com.foreign.Listener";
    private static final String FOREIGN_HANDLER = "com.foreign.Generated$Handler";

    private static int checks;
    private static int failures;

    private static Path root;
    private static Path mods;
    private static Path libraries;
    private static Path foreignJar;
    private static Path libraryJar;
    private static Path selfModule;
    private static final List<String> logs = new ArrayList<>();

    public static void main(String[] args) {
        try {
            root = Files.createTempDirectory("ss-eventgate");
            mods = Files.createDirectories(root.resolve("mods"));
            libraries = Files.createDirectories(root.resolve("libraries"));
            foreignJar = Files.writeString(mods.resolve("foreign.jar"), "foreign-listener",
                    StandardCharsets.UTF_8);
            libraryJar = Files.writeString(libraries.resolve("lib.jar"), "platform-lib",
                    StandardCharsets.UTF_8);
            selfModule = Files.writeString(mods.resolve("starsword_jvmti.dll"), "self-module",
                    StandardCharsets.UTF_8);

            reportOnlyCounts();
            enforceSkipsUnauthorized();
            exemptionsPass();
            unknownFailsOpen();
            trustAddReleasesImmediately();
            registrationEventsAlwaysPass();
            offAndReportFallback();
            handlerOwnershipRegistry();
            describeLine();
        } catch (Throwable throwable) {
            failures++;
            System.out.println("[FAIL] unexpected exception: " + throwable);
            throwable.printStackTrace(System.out);
        } finally {
            SelfExempt.resetForTest();
            EventGate.resetForTest();
        }
        finish();
    }

    // ===================== 1. report：只计数、不跳过、不写 skip 行 =====================

    private static void reportOnlyCounts() {
        resetAll();
        boolean skipped = EventGate.shouldSkip(FOREIGN, foreignJar.toString(), null, "report");
        check("report 不跳过", !skipped);
        check("report 计入 skipped=1", EventGate.skippedCount() == 1L);
        check("report 计入 seen=1", EventGate.seenCount() == 1L);
        check("report 不写 eventgate.skip", logs.isEmpty());
    }

    // ===================== 2. enforce：跳过未授权 + 每 owner 一行 =====================

    private static void enforceSkipsUnauthorized() {
        resetAll();
        boolean first = EventGate.shouldSkip(FOREIGN, foreignJar.toString(), null, "enforce");
        boolean second = EventGate.shouldSkip(FOREIGN, foreignJar.toString(), null, "enforce");
        check("enforce 第一次跳过", first);
        check("enforce 第二次仍跳过", second);
        check("enforce 计数 skipped=2", EventGate.skippedCount() == 2L);
        check("enforce 写一行 eventgate.skip", logs.size() == 1);
        check("eventgate.skip 行含 owner/jar", logs.get(0).startsWith("eventgate.skip owner=" + FOREIGN)
                && logs.get(0).contains("jar="));
    }

    // ===================== 3. E1–E7 / W3 永远放行 =====================

    private static void exemptionsPass() {
        resetAll();
        Path selfJar = SelfExempt.selfJar();
        check("自我 jar 路径可解析", selfJar != null);

        check("E1 本模组 jar", EventGate.classifyOwner(FOREIGN, selfJar.toString()) == EventGate.Exemption.E1);
        check("E2 agent 类", EventGate.classifyOwner(SELF + "agent.PocAgentBootstrap", null)
                == EventGate.Exemption.E2);
        check("E3 我方类", EventGate.classifyOwner(SELF + "guard.Fake", null)
                == EventGate.Exemption.E3);

        SelfExempt.registerSelfThread(Thread.currentThread());
        check("E4 我方线程", EventGate.classifyOwner(FOREIGN, null) == EventGate.Exemption.E4);
        SelfExempt.resetForTest();

        check("E5 我方模块路径", EventGate.classifyOwner(FOREIGN, selfModule.toString())
                == EventGate.Exemption.E5);
        check("E6 平台类", EventGate.classifyOwner("java.lang.String", null)
                == EventGate.Exemption.E6);
        check("E7 非 mods jar", EventGate.classifyOwner(FOREIGN, libraryJar.toString())
                == EventGate.Exemption.E7);

        resetAll();
        check("enforce 放行 E3", !EventGate.shouldSkip(SELF + "event.FakeListener", null, null, "enforce"));
        check("enforce 放行 E6", !EventGate.shouldSkip("net.minecraft.world.entity.LivingEntity",
                null, null, "enforce"));
        check("enforce 放行 E7", !EventGate.shouldSkip(FOREIGN, libraryJar.toString(), null, "enforce"));
        check("E3/E6/E7 三次 exempt", EventGate.exemptCount() == 3L);
        check("豁免不写 eventgate.skip", logs.isEmpty());
    }

    // ===================== 4. 未知 owner / 未知 jar：fail-open =====================

    private static void unknownFailsOpen() {
        resetAll();
        check("null owner fail-open", !EventGate.shouldSkip(null, null, null, "enforce"));
        check("空 owner fail-open", !EventGate.shouldSkip("", "", null, "enforce"));
        check("未知 owner 计数=2", EventGate.unknownCount() == 2L);
        check("未知 owner 不增加 skipped", EventGate.skippedCount() == 0L);

        check("已知类但 jar 未知 fail-open", !EventGate.shouldSkip(FOREIGN, null, null, "enforce"));
        check("未知 jar 计数=3", EventGate.unknownCount() == 3L);

        check("坏 jar 路径 fail-open", !EventGate.shouldSkip(FOREIGN, "::not-a-path::", null, "enforce"));
        check("异常路径不抛且计数", EventGate.unknownCount() == 4L);
    }

    // ===================== 5. trust.jsonl 新增后立即放行 =====================

    private static void trustAddReleasesImmediately() throws Exception {
        SelfExempt.resetForTest();
        EventGate.resetForTest();
        EventGate.setLogSink(logs::add);
        logs.clear();

        Path trust = root.resolve("trust.jsonl");
        Files.deleteIfExists(trust);
        SelfExempt.setTrustPath(trust);

        check("trust 前 enforce 跳过", EventGate.shouldSkip(FOREIGN, foreignJar.toString(), null, "enforce"));
        check("trust 前 skipped=1", EventGate.skippedCount() == 1L);

        String sha = SelfExempt.sha256(foreignJar);
        check("测试 jar 有 SHA", !sha.isEmpty());
        Files.writeString(trust, "{\"sha256\":\"" + sha + "\"}\n", StandardCharsets.UTF_8);

        boolean after = EventGate.shouldSkip(FOREIGN, foreignJar.toString(), null, "enforce");
        check("trust 新增后放行", !after);
        check("W3 计入 exempt", EventGate.exemptCount() == 1L);
        check("trust 放行不增加 skipped", EventGate.skippedCount() == 1L);
        check("W3 分类", EventGate.classifyOwner(FOREIGN, foreignJar.toString())
                == EventGate.Exemption.W3);

        // SelfExempt.reloadTrust 按 mtime 热加载：删除 trust 条目后也必须立刻恢复拦截。
        Files.deleteIfExists(trust);
        check("trust 移除后立即恢复拦截", EventGate.shouldSkip(FOREIGN, foreignJar.toString(), null, "enforce"));
        check("trust 移除后 skipped=2", EventGate.skippedCount() == 2L);

        SelfExempt.setTrustPath(root.resolve("no-trust.jsonl"));
    }

    // ===================== 6. 注册/平台生命周期事件永远放行 =====================

    private static void registrationEventsAlwaysPass() {
        resetAll();
        check("registries 注册事件放行", !EventGate.shouldSkip(FOREIGN, foreignJar.toString(),
                "net.minecraftforge.registries.RegisterEvent", "enforce"));
        check("fml 生命周期事件放行", !EventGate.shouldSkip(FOREIGN, foreignJar.toString(),
                "net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent", "enforce"));
        check("RegisterCommandsEvent 放行", !EventGate.shouldSkip(FOREIGN, foreignJar.toString(),
                "net.minecraftforge.event.RegisterCommandsEvent", "enforce"));
        check("注册事件计数=3", EventGate.registrationCount() == 3L);
        check("注册事件不增加 skipped", EventGate.skippedCount() == 0L);

        check("普通外来事件仍被拦", EventGate.shouldSkip(FOREIGN, foreignJar.toString(),
                "com.foreign.CustomEvent", "enforce"));
        check("普通事件 skipped=1", EventGate.skippedCount() == 1L);
    }

    // ===================== 7. off / report 回落（显式参数，不依赖运行时） =====================

    private static void offAndReportFallback() {
        resetAll();
        check("off 永不跳过", !EventGate.shouldSkip(FOREIGN, foreignJar.toString(), null, "off"));
        check("off seen 仍计数", EventGate.seenCount() == 1L);
        check("off 不增加 skipped", EventGate.skippedCount() == 0L);
        check("off 不写 skip 行", logs.isEmpty());

        resetAll();
        check("null mode 按 report", !EventGate.shouldSkip(FOREIGN, foreignJar.toString(), null, null));
        check("null mode 计入 skipped", EventGate.skippedCount() == 1L);

        resetAll();
        check("非法 mode 按 report", !EventGate.shouldSkip(FOREIGN, foreignJar.toString(), null, "banana"));
        check("非法 mode 计入 skipped", EventGate.skippedCount() == 1L);

        // 生产入口在策略运行时未启动时走 PolicyCatalog 代码默认（report）；
        // 这里断言“没有 tier/没有运行时”时仍然是保守的 report，不会误跳过。
        resetAll();
        check("PolicyGates 回落 mode=report", "report".equals(EventGate.mode()));
        check("生产入口默认不跳过", !EventGate.shouldSkip(FOREIGN, foreignJar.toString()));
        check("生产入口默认只计数", EventGate.skippedCount() == 1L && logs.isEmpty());
    }

    // ===================== 8. handler -> owner 归属登记 =====================

    private static void handlerOwnershipRegistry() {
        resetAll();
        check("空登记返回 null", EventGate.registerHandler(null, FOREIGN, null, null, "test") == null);

        EventGate.Ownership registered = EventGate.registerHandler(FOREIGN_HANDLER, FOREIGN,
                foreignJar.toString(), "com.foreign.Loader", "asm-handler");
        check("登记成功", registered != null);
        check("可反查归属", EventGate.ownershipOf(FOREIGN_HANDLER) != null);
        check("归属 owner 正确", FOREIGN.equals(EventGate.ownershipOf(FOREIGN_HANDLER).ownerClass()));
        check("按 handler 名判定也可拦", EventGate.shouldSkip(FOREIGN_HANDLER, null, null, "enforce"));
        check("归属判定 skipped=1", EventGate.skippedCount() == 1L);
    }

    // ===================== 9. describe 行 =====================

    private static void describeLine() {
        resetAll();
        EventGate.shouldSkip(FOREIGN, foreignJar.toString(), null, "report");
        String line = EventGate.describe();
        check("describe 以 eventgate: 开头", line.startsWith("eventgate: "));
        check("describe 含 skipped=", line.contains("skipped=1"));
        check("describe 含 seen=", line.contains("seen=1"));
        check("describe 含 mode=", line.contains("mode="));
    }

    // ===================== 工具 =====================

    private static void resetAll() {
        EventGate.resetForTest();
        EventGate.setLogSink(logs::add);
        logs.clear();
        SelfExempt.resetForTest();
        SelfExempt.setTrustPath(root.resolve("no-trust.jsonl"));
    }

    private static void check(String name, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("[ OK ] " + name);
            return;
        }
        failures++;
        System.out.println("[FAIL] " + name);
    }

    private static void finish() {
        if (failures == 0) {
            System.out.println("EVENT GATE TEST OK (" + checks + " checks)");
            return;
        }
        System.out.println("EVENT GATE TEST FAILED (" + checks + " checks, " + failures + " failures)");
        System.exit(1);
    }
}
