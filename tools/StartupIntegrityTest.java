import cn.autoforged.star_sword_mod_1785589476.agent.ModJarManifest;
import cn.autoforged.star_sword_mod_1785589476.agent.StartupIntegrity;
import cn.autoforged.star_sword_mod_1785589476.agent.TransformerAttribution;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * ⓪ 不洁净启动判定 / 三档 / refuse 门 / 状态发布离线回归（纯 JDK）。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test \
 *   agent/src/main/java/.../agent/{AgentLog,ModJarManifest,StartupIntegrity,
 *   TransformerAttribution,MetricsLog,TrustAnchor}.java tools/StartupIntegrityTest.java
 * java -cp build/tools-test StartupIntegrityTest
 * </pre>
 */
public final class StartupIntegrityTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("ss-startup-integrity-");
        System.setProperty("star_sword.metrics.file",
                temp.resolve("metrics.jsonl").toString());

        // ---------------- 1) 档位解析 ----------------
        expect("默认 = observe", StartupIntegrity.parseMode(null)
                == StartupIntegrity.Mode.OBSERVE);
        expect("空白 = observe", StartupIntegrity.parseMode("  ")
                == StartupIntegrity.Mode.OBSERVE);
        expect("observe 解析", StartupIntegrity.parseMode("OBSERVE")
                == StartupIntegrity.Mode.OBSERVE);
        expect("degrade 解析", StartupIntegrity.parseMode("degrade")
                == StartupIntegrity.Mode.DEGRADE);
        expect("refuse 解析", StartupIntegrity.parseMode("REFUSE")
                == StartupIntegrity.Mode.REFUSE);
        expect("非法档位回落 observe（绝不默认 refuse）",
                StartupIntegrity.parseMode("whatever") == StartupIntegrity.Mode.OBSERVE);
        expect("phase-a audit 别名 = observe",
                StartupIntegrity.parseMode("audit") == StartupIntegrity.Mode.OBSERVE);

        // ---------------- 2) 纯判据 ----------------
        TransformerAttribution.Snapshot clean = snapshot(true, 0);
        TransformerAttribution.Snapshot unclean = snapshot(true, 2);
        TransformerAttribution.Snapshot unavailable =
                TransformerAttribution.Snapshot.unavailable("unsafe-unavailable");
        TransformerAttribution.Snapshot empty = new TransformerAttribution.Snapshot(
                true, 0, 0, 0, 0, 0, 1L, List.of(), "");
        expect("0 UNKNOWN 且有快照条目 = CLEAN", StartupIntegrity.verdict(clean)
                == StartupIntegrity.Verdict.CLEAN);
        expect("4-4: total=0 不得 CLEAN（按 UNKNOWN/不完整处理）",
                StartupIntegrity.verdict(empty) == StartupIntegrity.Verdict.UNKNOWN);
        expect(">0 UNKNOWN = UNCLEAN", StartupIntegrity.verdict(unclean)
                == StartupIntegrity.Verdict.UNCLEAN);
        expect("快照不可用 = UNKNOWN（fail-open）", StartupIntegrity.verdict(unavailable)
                == StartupIntegrity.Verdict.UNKNOWN);
        expect("null 快照 = UNKNOWN", StartupIntegrity.verdict(null)
                == StartupIntegrity.Verdict.UNKNOWN);

        expect("refuse 门：清单未完成 → false",
                !StartupIntegrity.refuseAllowed(StartupIntegrity.Mode.REFUSE,
                        StartupIntegrity.Verdict.UNCLEAN, true, false));
        expect("refuse 门：非启动期 → false",
                !StartupIntegrity.refuseAllowed(StartupIntegrity.Mode.REFUSE,
                        StartupIntegrity.Verdict.UNCLEAN, false, true));
        expect("refuse 门：洁净 → false",
                !StartupIntegrity.refuseAllowed(StartupIntegrity.Mode.REFUSE,
                        StartupIntegrity.Verdict.CLEAN, true, true));
        expect("refuse 门：UNKNOWN → false",
                !StartupIntegrity.refuseAllowed(StartupIntegrity.Mode.REFUSE,
                        StartupIntegrity.Verdict.UNKNOWN, true, true));
        expect("refuse 门：opt-in + 启动期 + 不洁净 + 清单完成 → true",
                StartupIntegrity.refuseAllowed(StartupIntegrity.Mode.REFUSE,
                        StartupIntegrity.Verdict.UNCLEAN, true, true));
        expect("refuse 门：observe 永远 false",
                !StartupIntegrity.refuseAllowed(StartupIntegrity.Mode.OBSERVE,
                        StartupIntegrity.Verdict.UNCLEAN, true, true));

        // ---------------- 3) begin：洁净/不洁净 + 默认 observe ----------------
        StartupIntegrity.State cleanState = StartupIntegrity.begin(
                "premain", Map.of(), clean, true);
        expect("洁净 begin verdict=CLEAN",
                cleanState.verdict() == StartupIntegrity.Verdict.CLEAN);
        expect("洁净 begin s3=baseline-ready",
                cleanState.s3().startsWith("baseline-ready"));
        expect("洁净 begin 发布 PROP_VERDICT",
                "CLEAN".equals(System.getProperty(StartupIntegrity.PROP_VERDICT)));
        expect("默认 observe 下不洁净也不拒绝",
                StartupIntegrity.begin("premain", Map.of(), unclean, true)
                        .verdict() == StartupIntegrity.Verdict.UNCLEAN);
        expect("不洁净 s3=unavailable(unclean-start)",
                StartupIntegrity.begin("premain", Map.of(), unclean, true)
                        .s3().equals("unavailable(unclean-start)"));
        expect("不洁净发布 unknownAtSnapshot",
                "2".equals(System.getProperty(StartupIntegrity.PROP_UNKNOWN)));
        expect("不洁净不改变 L0/L1/L2（状态只声明 on，不做动作）",
                StartupIntegrity.begin("premain", Map.of(), unclean, true)
                        .describe().contains("s3=unavailable(unclean-start)"));

        StartupIntegrity.State degrade = StartupIntegrity.begin(
                "premain", Map.of("startupintegrity", "degrade"), unclean, true);
        expect("degrade 请求生效", degrade.effectiveMode()
                == StartupIntegrity.Mode.DEGRADE);
        expect("degrade 不洁净仍 s3 unavailable",
                degrade.s3().equals("unavailable(unclean-start)"));

        StartupIntegrity.State runtimeRefuse = StartupIntegrity.begin(
                "agentmain", Map.of("startupintegrity", "refuse"), unclean, false);
        expect("refuse 在运行期降级为 observe", runtimeRefuse.effectiveMode()
                == StartupIntegrity.Mode.OBSERVE);
        expect("运行期 refuse 原因可见", runtimeRefuse.reason()
                .contains("refuse-ignored"));

        StartupIntegrity.State cleanRefuse = StartupIntegrity.begin(
                "premain", Map.of("startupintegrity", "refuse"), clean, true);
        expect("洁净时 refuse 不触发", cleanRefuse.verdict()
                == StartupIntegrity.Verdict.CLEAN
                && cleanRefuse.effectiveMode() == StartupIntegrity.Mode.REFUSE);

        StartupIntegrity.State unknownRefuse = StartupIntegrity.begin(
                "premain", Map.of("startupintegrity", "refuse"), unavailable, true);
        expect("归属不可用时 refuse fail-open",
                unknownRefuse.verdict() == StartupIntegrity.Verdict.UNKNOWN
                        && unknownRefuse.s3().equals(
                        "unavailable(attribution-unavailable)"));

        // ---------------- 4) 清单完成后的 refuse 真路径 ----------------
        Path root = Files.createDirectories(temp.resolve("root"));
        Path mods = Files.createDirectories(root.resolve("mods"));
        Path cache = root.resolve("cache.jsonl");
        ModJarManifest.startAsync(mods, cache, root);
        boolean done = ModJarManifest.awaitDone(10_000L);
        expect("空 mods 清单在预算内完成", done && ModJarManifest.snapshot().done());
        expect("空 mods 清单 jars=0", ModJarManifest.snapshot().jars() == 0);
        boolean refused = false;
        try {
            StartupIntegrity.begin("premain",
                    Map.of("startupintegrity", "refuse"), unclean, true);
        } catch (StartupIntegrity.RefusedException expected) {
            refused = true;
            expect("refuse 异常信息含 unclean-start",
                    expected.getMessage().contains("unclean-start"));
        }
        expect("清单完成 + 不洁净 + opt-in → 真的拒绝", refused);

        // ---------------- 5) 指标埋点：五个固定计数器 + JSONL ----------------
        cn.autoforged.star_sword_mod_1785589476.agent.MetricsLog.increment(
                cn.autoforged.star_sword_mod_1785589476.agent.MetricsLog.L2_ROLLBACK);
        cn.autoforged.star_sword_mod_1785589476.agent.MetricsLog.increment(
                cn.autoforged.star_sword_mod_1785589476.agent.MetricsLog.L2_EFFECTIVE);
        cn.autoforged.star_sword_mod_1785589476.agent.MetricsLog.increment(
                cn.autoforged.star_sword_mod_1785589476.agent.MetricsLog.RECLAIM_CALL);
        expect("l2.rollback 进程内计数=1",
                cn.autoforged.star_sword_mod_1785589476.agent.MetricsLog
                        .count("l2.rollback") == 1L);
        expect("l2.effective 进程内计数=1",
                cn.autoforged.star_sword_mod_1785589476.agent.MetricsLog
                        .count("l2.effective") == 1L);
        expect("reclaim.call 进程内计数=1",
                cn.autoforged.star_sword_mod_1785589476.agent.MetricsLog
                        .count("reclaim.call") == 1L);
        expect("s3.isolation 未被冒充（本任务无隔离动作）",
                cn.autoforged.star_sword_mod_1785589476.agent.MetricsLog
                        .count("s3.isolation") == 0L);
        expect("状态摘要含五个指标名",
                cn.autoforged.star_sword_mod_1785589476.agent.MetricsLog.describe()
                        .contains("s3.isolation=0")
                        && cn.autoforged.star_sword_mod_1785589476.agent.MetricsLog
                        .describe().contains("reclaim.call=1"));
        expect("metrics.jsonl 已追加",
                Files.readAllLines(temp.resolve("metrics.jsonl")).size() >= 5);

        finish();
    }

    private static TransformerAttribution.Snapshot snapshot(boolean available, int unknown) {
        // 4-4：真实快照至少有一个平台 transformer；total=0 的"空快照"单独用 empty 断言。
        return new TransformerAttribution.Snapshot(available, unknown + 1, 1, 0, 0, unknown,
                1L, List.of(), "");
    }

    private static void expect(String label, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("  [PASS] " + label);
        } else {
            failures++;
            System.out.println("  [FAIL] " + label);
        }
    }

    private static void finish() {
        System.out.println("StartupIntegrityTest: " + checks + " checks, " + failures
                + " failure(s)");
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("STARTUP INTEGRITY TEST OK (" + checks + " checks)");
    }
}
