import cn.autoforged.star_sword_mod_1785589476.selfguard.ChannelMonitor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 批次 4 接线/语义离线自测：4-0/4-1/4-3/4-4/4-5/4-7 的可离线断言部分。
 * 纯 JDK；不启动 Minecraft。
 */
public final class Batch4WiringTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("ss-batch4");
        criticalBeforeServerTickDoesNotSayModDead(root);
        sourceAssertions();
        System.out.println("Batch4WiringTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("BATCH4 WIRING TEST OK (" + checks + " checks)");
    }

    private static void criticalBeforeServerTickDoesNotSayModDead(Path root) throws Exception {
        Path critical = root.resolve("critical-before.txt");
        ChannelMonitor monitor = new ChannelMonitor(
                () -> 0L, () -> false, () -> 0L,
                critical, null, null, () -> false);
        ChannelMonitor.State state = monitor.evaluateNow();
        check("4-4: server tick 前不进入 CRITICAL", state != ChannelMonitor.State.CRITICAL);
        check("4-4: server tick 前不写 critical.txt", !Files.isRegularFile(critical));

        Path criticalAfter = root.resolve("critical-after.txt");
        ChannelMonitor after = new ChannelMonitor(
                () -> 0L, () -> false, () -> 0L,
                criticalAfter, null, null, () -> true);
        ChannelMonitor.State stateAfter = after.evaluateNow();
        check("4-4: 进入 server tick 后全死仍判 CRITICAL",
                stateAfter == ChannelMonitor.State.CRITICAL);
        String text = Files.readString(criticalAfter, StandardCharsets.UTF_8);
        check("4-4: server tick 后才写 mod=dead", text.contains("mod=dead"));
    }

    private static void sourceAssertions() throws Exception {
        String guardService = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/guard/GuardService.java");
        check("4-1: GuardService 调用 GuardProbe.tick", guardService.contains("GuardProbe.tick()"));
        check("4-1: GuardService 调用 ServiceTableAdapter.removeUnauthorized",
                guardService.contains("ServiceTableAdapter.removeUnauthorized(plan)"));
        check("4-1: GuardService 落盘 logs/star_sword_guards.status",
                guardService.contains("star_sword_guards.status"));
        String probe = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/guard/GuardProbe.java");
        check("4-1: F4 MixinHandlerEraser 生产调用", probe.contains("MIXIN.verify(")
                && probe.contains("MIXIN.transform("));
        check("4-1: F6 FieldWriteGuard 生产调用", probe.contains("FIELD.analyze("));
        check("4-1: F6 ThreadGuard 生产调用", probe.contains("ThreadGuard.evaluate(thread"));
        check("4-1: F7 RenderGuard 生产调用", probe.contains("RenderGuard.evaluateAll("));
        String clientEvents = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/client/ModClientForgeEvents.java");
        check("4-1: 客户端 tick 调用 RenderGuardProbe.tick",
                clientEvents.contains("RenderGuardProbe.tick(mc)"));
        String nativeChannel = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/NativeChannel.java");
        check("4-1: F6 LibGuard 生产调用", nativeChannel.contains("LibGuard.check("));
        String adapter = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/guard/ServiceTableAdapter.java");
        check("4-1: F2 adapter 反射摘除 serviceLookup/plugins",
                adapter.contains("serviceLookup") && adapter.contains("\"plugins\""));
        String deployer = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/entry/EarlyCompanionDeployer.java");
        check("4-0b: 首次/更新部署明确提示本次 fallback、下次生效",
                deployer.contains("本次启动=fallback/runtime-attach") && deployer.contains("下次启动=early-ITS-active"));
        String entryAttach = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/entry/EntryEarlyAttach.java");
        check("4-0a: ready 等待上限已缩短", entryAttach.contains("READY_WAIT_MS = \"30000\""));
        String diag = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/entry/StartupDiagnostics.java");
        check("4-0c: 退出钩子写 logs/star_sword_entry.log",
                diag.contains("jvm.shutdown.start") && diag.contains("star_sword_entry.log"));
        String hookC = read("native/starsword_jvmti/src/ss_hook.c");
        check("4-0a: pending 窗口阻止外部 attach（bootstrap allow）",
                hookC.contains("attachguard.pending.blocked")
                        && hookC.contains("ss_attachguard_is_bootstrap_agent_path"));
        check("4-0a: pending 日志含 window/waitMs 且 promotion 含 tookMs",
                hookC.contains("window=open") && hookC.contains("tookMs=%llu"));
        check("4-3: attachguard.status 含 state/peak/window/waitedMs",
                hookC.contains("state=%s peak=%s peakArmed=%d waitMs=%d waitedMs=%llu window=%s"));
        String guardC = read("native/starsword_jvmti/src/ss_guardhooks.c");
        check("4-3: guards-native.status 含 state/peak",
                guardC.contains("state=%s peakNative=%s") && guardC.contains("peakHooks=%d"));
        String heartbeatC = read("native/starsword_jvmti/src/ss_heartbeat.c");
        check("4-3: heartbeat 含 peakTicks 且保留 state=stopped",
                heartbeatC.contains("peakTicks=%lld") && heartbeatC.contains("state=%s"));
        String modLog = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/ModLog.java");
        check("4-5: ModLog 保留显式开关 star_sword.log 与文件落点",
                modLog.contains("\"star_sword.log\"")
                        && modLog.contains("\"star_sword_mod_1785589476.log\""));
        String plugin = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/dispatch/PluginGuardDispatch.java");
        check("4-7: neutralize targets=[] 显式告警并回落 report",
                plugin.contains("reason=no-policy-targets")
                        && plugin.contains("requested=neutralize action=fallback-report"));
        check("4-7: 纯函数回落判据（neutralize+[] -> report）",
                cn.autoforged.star_sword_mod_1785589476.dispatch.PluginGuardDispatch
                        .fallbackFromNeutralizeEmpty("neutralize", java.util.List.of())
                        && "report".equals(cn.autoforged.star_sword_mod_1785589476.dispatch.PluginGuardDispatch
                        .effectiveMode("neutralize", java.util.List.of()))
                        && !cn.autoforged.star_sword_mod_1785589476.dispatch.PluginGuardDispatch
                        .fallbackFromNeutralizeEmpty("neutralize", java.util.List.of("abc"))
                        && "report".equals(cn.autoforged.star_sword_mod_1785589476.dispatch.PluginGuardDispatch
                        .effectiveMode("report", java.util.List.of())));
        String build = read("build.gradle");
        check("4-0b: build/ 双 jar 开发包任务（不改 dist）",
                build.contains("tasks.register('devDualJar')") && build.contains("buildDir, 'dev-dual'"));
        String startup = read("agent/src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/StartupIntegrity.java");
        check("4-4: total<=0 不输出 CLEAN", startup.contains("attribution.total() <= 0")
                && startup.contains("Verdict.UNKNOWN"));
    }

    private static String read(String relative) throws Exception {
        return Files.readString(Path.of(relative), StandardCharsets.UTF_8);
    }

    private static void check(String label, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("  [PASS] " + label);
        } else {
            failures++;
            System.out.println("  [FAIL] " + label);
        }
    }
}
