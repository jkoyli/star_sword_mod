import cn.autoforged.star_sword_mod_1785589476.agent.WatchdogGate;

/**
 * {@link WatchdogGate} 的纯 JDK 离线回归（不启动 JVM agent、不依赖 Minecraft / native 库）。
 *
 * <p>覆盖旧判据：tick 不涨不判 tamper、未见前进不判 tamper、正常覆盖 2 探针判 tamper、
 * 修复后需重新积累、最小修复间隔、UNKNOWN 不推进不清零、探针周期 0 的退路、stalled 上限、
 * 退避序列单调。
 *
 * <p>覆盖 ⑤B 的<b>需求窗口 + 停滞锁存</b>：
 * <ul>
 *   <li>启动期只被调用一次然后静止 5 分钟 → 0 tamper；</li>
 *   <li>窗口内持续调用（两次 ADVANCING）后停滞 → 立即按阈值判；</li>
 *   <li>停滞中途需求窗口过期 → 仍判（锁存）；</li>
 *   <li>锁存只在再次 ADVANCING 时解除；</li>
 *   <li>从未调用 → 不判；</li>
 *   <li>{@code demandwindow=0} 的退化语义 = 旧 {@code armed}（见过一次即永久有需求）；</li>
 *   <li>可选：把锁存去掉（{@code stallLatched=false}）后同样的"先停滞后过期"序列应不再判。</li>
 * </ul>
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   agent/src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/WatchdogGate.java ^
 *   tools/WatchdogGateTest.java
 * java -cp build/tools-test WatchdogGateTest
 * </pre>
 */
public final class WatchdogGateTest {

    private static final int THRESHOLD = WatchdogGate.DEFAULT_STALL_THRESHOLD;
    private static final long PROBE = 1500L;
    private static final long BASE_REPAIR_MS = 15_000L;
    private static final long DEMAND = WatchdogGate.DEFAULT_DEMAND_WINDOW_MILLIS;

    private static int checks;
    private static int failures;

    private WatchdogGateTest() {
    }

    public static void main(String[] args) {
        testTickNotAdvancingIsUnknown();
        testNoDemandIsUnknown();
        testTwoStalledProbesAreTamper();
        testRepairKeepsLatchUntilAdvancing();
        testMinRepairInterval();
        testUnknownKeepsStreak();
        testProbeZeroFallback();
        testStalledCap();
        testBaselineAndAdvancing();
        testTamperReasonMapping();

        testBackoffSequenceMonotonic();
        testBackoffSequenceNeverWraps();

        // ⑤B 新增：需求窗口 + 停滞锁存
        testStartupSingleCallThenIdleFiveMinutes();
        testSustainedDemandStallIsImmediate();
        testLatchSurvivesWindowExpiry();
        testLatchClearsOnlyOnAdvancing();
        testDemandExpiryWithoutLatchDoesNotJudge();
        testNeverCalledNeverTampered();
        testDemandWindowZeroIsLegacyArmed();
        testNoLatchMeansNoJudgementAfterExpiry();

        // ⑥ 遗留缺陷：加载期不修复（tick 心跳门）
        testRepairGatePhases();
        testLoadingGateBlocksRepairButNotJudgement();
        testLoadingTickZeroCannotAccumulate();
        testTickAdvanceOpensRepairOnNextRound();

        // 3-5: no-tick-advance gate timeout/degradation
        testRepairGateTimeoutDegrades();

        System.out.println("--- " + checks + " checks, " + failures + " failure(s) ---");
        System.out.println(failures == 0 ? "WATCHDOG GATE TEST OK" : "WATCHDOG GATE TEST FAILED");
        if (failures != 0) {
            System.exit(1);
        }
    }

    /** 1) tick 不涨（暂停/未启动）→ UNKNOWN，不判 tamper，也不清零停滞计数。 */
    private static void testTickNotAdvancingIsUnknown() {
        WatchdogGate.Decision paused = decide(
                10, 10, 100, 100, 1, true, 1_000, 500, 10_000, 0, PROBE, THRESHOLD, DEMAND);
        eq("tick 不涨 → UNKNOWN", WatchdogGate.HookState.UNKNOWN, paused.state);
        check("tick 不涨 → 不判 tamper", !paused.tampered);
        eq("tick 不涨 → 停滞计数不清零", 1, paused.stalledRounds);
        check("tick 不涨 → 锁存不清零", paused.stallLatched);
        eq("tick 不涨原因", WatchdogGate.Reason.NO_TICK_ADVANCE, paused.reason);

        WatchdogGate.Decision tickUnreadable = decide(
                10, 10, 100, -1, 1, false, 1_000, 500, 10_000, 0, PROBE, THRESHOLD, DEMAND);
        eq("tick 读不到 → UNKNOWN", WatchdogGate.HookState.UNKNOWN, tickUnreadable.state);
        check("tick 读不到 → 不判 tamper", !tickUnreadable.tampered);
        eq("tick 读不到原因", WatchdogGate.Reason.TICK_UNREADABLE, tickUnreadable.reason);
    }

    /** 2) tick 在涨、hook 不涨，但从未 ADVANCING（无需求）→ 不判 tamper。 */
    private static void testNoDemandIsUnknown() {
        WatchdogGate.Decision first = decide(
                5, 5, 100, 110, 0, false, -1, -1, 10_000, 0, PROBE, THRESHOLD, DEMAND);
        eq("从未前进 → UNKNOWN", WatchdogGate.HookState.UNKNOWN, first.state);
        check("从未前进 → 不判 tamper", !first.tampered);
        eq("从未前进原因", WatchdogGate.Reason.NO_DEMAND, first.reason);
        eq("从未前进 → 停滞不复位也不累计", 0, first.stalledRounds);
    }

    /** 3) tick 在涨、hook 不涨、需求在：连续 2 探针判 tamper。 */
    private static void testTwoStalledProbesAreTamper() {
        WatchdogGate.Decision one = decide(
                5, 5, 100, 110, 0, false, 2_000, 1_000, 5_000, 0, PROBE, THRESHOLD, DEMAND);
        eq("第 1 个停滞探针 → STALLED", WatchdogGate.HookState.STALLED, one.state);
        eq("第 1 个停滞探针计数=1", 1, one.stalledRounds);
        check("第 1 个停滞探针不修复", !one.tampered);
        check("第 1 个停滞探针置锁存", one.stallLatched);

        WatchdogGate.Decision two = decide(
                5, 5, 110, 120, 1, true, 2_000, 1_000, 6_000, 0, PROBE, THRESHOLD, DEMAND);
        eq("第 2 个停滞探针仍 STALLED", WatchdogGate.HookState.STALLED, two.state);
        check("第 2 个停滞探针判 tamper", two.tampered);
        check("第 2 个停滞探针允许修复", two.repairDue);
        eq("第 2 个停滞探针计数=2", 2, two.stalledRounds);
    }

    /** 4) 修复动作本身不解除锁存（否则对手"等我们修一次"即可逃逸）；只有 ADVANCING 解除。 */
    private static void testRepairKeepsLatchUntilAdvancing() {
        WatchdogGate.Decision afterRepair = decide(
                5, 5, 200, 210, 0, true, 2_000, 1_000, 60_000, 59_000, PROBE, THRESHOLD, 10_000);
        eq("修复后锁存仍在 → STALLED", WatchdogGate.HookState.STALLED, afterRepair.state);
        check("修复后锁存仍在 → 继续累计", afterRepair.stalledRounds == 1);

        WatchdogGate.Decision advancing = decide(
                5, 6, 210, 220, 0, true, 2_000, 1_000, 61_000, 59_000, PROBE, THRESHOLD, 10_000);
        eq("再次前进 → ADVANCING", WatchdogGate.HookState.ADVANCING, advancing.state);
        check("再次前进 → 解除锁存", !advancing.stallLatched);
        eq("再次前进 → 清零停滞", 0, advancing.stalledRounds);
    }

    /** 5) tamper 修复最小间隔：max(2000ms, probeMillis*2)。 */
    private static void testMinRepairInterval() {
        eq("probe=1500 → 最小间隔 3000ms", 3_000L, WatchdogGate.minRepairIntervalMillis(1500));
        eq("probe=200 → 最小间隔 2000ms", 2_000L, WatchdogGate.minRepairIntervalMillis(200));
        eq("probe=5000 → 最小间隔 10000ms", 10_000L, WatchdogGate.minRepairIntervalMillis(5000));

        WatchdogGate.Decision tooEarly = decide(
                5, 5, 100, 110, 1, true, 2_000, 1_000, 10_000, 9_000, PROBE, THRESHOLD, DEMAND);
        check("最小间隔未到 → 已确认 tamper", tooEarly.tampered);
        check("最小间隔未到 → 不修复", !tooEarly.repairDue);

        WatchdogGate.Decision due = decide(
                5, 5, 110, 120, 1, true, 2_000, 1_000, 12_999, 10_000, PROBE, THRESHOLD, DEMAND);
        check("差 1ms 仍不修复", !due.repairDue);
        WatchdogGate.Decision due2 = decide(
                5, 5, 120, 130, 1, true, 2_000, 1_000, 13_000, 10_000, PROBE, THRESHOLD, DEMAND);
        check("到 3000ms 允许修复", due2.repairDue);
    }

    /** 6) UNKNOWN 不推进也不清零：读不到时 stalled/锁存原样保留。 */
    private static void testUnknownKeepsStreak() {
        WatchdogGate.Decision hookUnreadable = decide(
                -1, -1, 100, 110, 4, true, 2_000, 1_000, 10_000, 0, PROBE, THRESHOLD, DEMAND);
        eq("hook 读不到 → UNKNOWN", WatchdogGate.HookState.UNKNOWN, hookUnreadable.state);
        eq("hook 读不到 → 停滞计数不变", 4, hookUnreadable.stalledRounds);
        check("hook 读不到 → 锁存不变", hookUnreadable.stallLatched);
        check("hook 读不到 → 不判 tamper", !hookUnreadable.tampered);

        WatchdogGate.Decision baseline = decide(
                -1, 10, -1, 100, 2, true, -1, -1, 10_000, 0, PROBE, THRESHOLD, DEMAND);
        eq("首次有效采样 → UNKNOWN", WatchdogGate.HookState.UNKNOWN, baseline.state);
        eq("首次采样原因", WatchdogGate.Reason.BASELINE, baseline.reason);
        check("首次采样写回基线", baseline.updateBaseline);
        eq("首次采样不推进", 2, baseline.stalledRounds);
    }

    /** 7) probeMillis=0（探针=修复周期）时仍有 2000ms 退路。 */
    private static void testProbeZeroFallback() {
        eq("probe=0 → 最小间隔 2000ms", 2_000L, WatchdogGate.minRepairIntervalMillis(0));
        WatchdogGate.Decision notDue = decide(
                5, 5, 100, 110, 1, true, 2_000, 1_000, 1_999, 0, 0, THRESHOLD, DEMAND);
        check("probe=0 且 1999ms → 不修复", !notDue.repairDue);
        WatchdogGate.Decision due = decide(
                5, 5, 110, 120, 1, true, 2_000, 1_000, 2_000, 0, 0, THRESHOLD, DEMAND);
        check("probe=0 且 2000ms → 修复", due.repairDue);
    }

    /** 8) 停滞计数有上限，长时间降级不会无限增长。 */
    private static void testStalledCap() {
        WatchdogGate.Decision capped = decide(
                5, 5, 100, 110, WatchdogGate.MAX_STALLED_ROUNDS, true,
                2_000, 1_000, 10_000, 0, PROBE, THRESHOLD, DEMAND);
        eq("stalled 截断到上限", WatchdogGate.MAX_STALLED_ROUNDS, capped.stalledRounds);
        check("到上限仍判 tamper", capped.tampered);

        WatchdogGate.Decision overLimit = decide(
                5, 5, 100, 110, WatchdogGate.MAX_STALLED_ROUNDS + 999, true,
                2_000, 1_000, 10_000, 0, PROBE, THRESHOLD, DEMAND);
        eq("超过上限也截断", WatchdogGate.MAX_STALLED_ROUNDS, overLimit.stalledRounds);
    }

    /** 附加：ADVANCING 清停滞/锁存；BASELINE 不判 tamper。 */
    private static void testBaselineAndAdvancing() {
        WatchdogGate.Decision adv = decide(
                7, 8, 100, 110, 9, true, 2_000, 1_000, 10_000, 0, PROBE, THRESHOLD, DEMAND);
        eq("hook 增长 → ADVANCING", WatchdogGate.HookState.ADVANCING, adv.state);
        eq("ADVANCING 清零停滞", 0, adv.stalledRounds);
        check("ADVANCING 解除锁存", !adv.stallLatched);
        check("ADVANCING 不判 tamper", !adv.tampered);
    }

    /** 附加：两种"被摘"的原因名与 mod 侧枚举同名。 */
    private static void testTamperReasonMapping() {
        eq("removeTransformer=false → TRANSFORMER_REMOVED",
                WatchdogGate.TAMPER_REASON_TRANSFORMER_REMOVED,
                WatchdogGate.tamperReason(false));
        eq("removeTransformer=true → INJECTION_OVERWRITTEN",
                WatchdogGate.TAMPER_REASON_INJECTION_OVERWRITTEN,
                WatchdogGate.tamperReason(true));
    }

    /** 9) 退避序列单调 15→30→60→120，到顶不回绕；预算截断回落 base。 */
    private static void testBackoffSequenceMonotonic() {
        int base = 15;
        int current = base;
        int[] expected = {30, 60, 120, 120, 120};
        for (int i = 0; i < expected.length; i++) {
            current = WatchdogGate.nextRepairIntervalSeconds(current, base, false);
            eq("退避第 " + (i + 1) + " 步", expected[i], current);
        }
        eq("预算截断回落 base", base,
                WatchdogGate.nextRepairIntervalSeconds(120, base, true));
        eq("上限常量=120", 120, WatchdogGate.MAX_REPAIR_INTERVAL_SECONDS);
    }

    /** 10) 退避序列在长时间衰减后也不会越过上限。 */
    private static void testBackoffSequenceNeverWraps() {
        int current = 120;
        for (int i = 0; i < 10; i++) {
            current = WatchdogGate.nextRepairIntervalSeconds(current, 15, false);
            if (current != 120) {
                check("退避到顶后保持 120", false);
                return;
            }
        }
        check("退避到顶后保持 120", true);
    }

    // ---------------------------------------------------------------- ⑤B：需求窗口 + 锁存

    /** 11) 启动期只被调用一次（单个 ADVANCING），随后静止 5 分钟：0 tamper。 */
    private static void testStartupSingleCallThenIdleFiveMinutes() {
        // 启动期一次调用：hook 0 -> 7，随后永久冻结；tick 每探针 +1000。
        WatchdogGate.Decision firstAdvance = decide(
                0, 7, 0, 10, 0, false, -1, -1, 1_000, 0, PROBE, THRESHOLD, DEMAND);
        eq("启动期单次调用 → ADVANCING", WatchdogGate.HookState.ADVANCING, firstAdvance.state);
        check("单次前进不建立需求", !firstAdvance.demandActive);
        check("单次前进不锁存", !firstAdvance.stallLatched);

        int stalled = 0;
        boolean latched = false;
        long lastAdvance = 1_000L;
        long prevAdvance = -1L;
        long now = 1_000L;
        boolean tampered = false;
        // 200 个探针 × 1500ms ≈ 5 分钟。
        for (int i = 1; i <= 200; i++) {
            long tick = 10L + i;
            WatchdogGate.Decision d = decide(
                    7, 7, tick - 1, tick, stalled, latched,
                    lastAdvance, prevAdvance, now + PROBE, 0, PROBE, THRESHOLD, DEMAND);
            now += PROBE;
            stalled = d.stalledRounds;
            latched = d.stallLatched;
            if (d.state == WatchdogGate.HookState.ADVANCING) {
                prevAdvance = lastAdvance;
                lastAdvance = now;
            }
            if (d.tampered) {
                tampered = true;
                break;
            }
        }
        check("启动期一次调用后静止 5 分钟 → 0 tamper", !tampered);
        eq("空闲期间停滞计数保持 0", 0, stalled);
        check("空闲期间不锁存", !latched);
    }

    /** 12) 窗口内持续调用（两次 ADVANCING）后停滞：第 1 探针 STALLED，第 2 探针 tamper。 */
    private static void testSustainedDemandStallIsImmediate() {
        WatchdogGate.Decision adv1 = decide(
                10, 11, 100, 110, 0, false, -1, -1, 2_000, 0, PROBE, THRESHOLD, DEMAND);
        check("第一次前进不建立需求", !adv1.demandActive);
        WatchdogGate.Decision adv2 = decide(
                11, 12, 110, 120, 0, false, 2_000, -1, 3_000, 0, PROBE, THRESHOLD, DEMAND);
        check("第二次前进（窗口内）建立需求", adv2.demandActive);

        WatchdogGate.Decision stall1 = decide(
                12, 12, 120, 130, 0, false, 3_000, 2_000, 4_000, 0, PROBE, THRESHOLD, DEMAND);
        eq("有持续需求 + 停滞 → STALLED", WatchdogGate.HookState.STALLED, stall1.state);
        check("第 1 个停滞即锁存", stall1.stallLatched);
        check("第 1 个停滞不判 tamper", !stall1.tampered);

        WatchdogGate.Decision stall2 = decide(
                12, 12, 130, 140, 1, true, 3_000, 2_000, 5_500, 0, PROBE, THRESHOLD, DEMAND);
        check("第 2 个停滞判 tamper（立即判）", stall2.tampered);
    }

    /** 13) 停滞中途需求窗口过期：锁存让判定继续有效。 */
    private static void testLatchSurvivesWindowExpiry() {
        long window = 3_000L;
        // 需求由 2 次前进建立：t=1000 / t=2000；窗口到 t=5000 截止。
        WatchdogGate.Decision stall1 = decide(
                12, 12, 200, 210, 0, false, 2_000, 1_000, 4_000, 0, PROBE, THRESHOLD, window);
        eq("窗口内停滞 → STALLED", WatchdogGate.HookState.STALLED, stall1.state);
        check("窗口内停滞 → 锁存", stall1.stallLatched);
        check("窗口内停滞 → 需求在", stall1.demandActive);

        WatchdogGate.Decision afterExpiry = decide(
                12, 12, 210, 220, 1, true, 2_000, 1_000, 9_000, 0, PROBE, THRESHOLD, window);
        check("窗口过期后需求已不在", !afterExpiry.demandActive);
        eq("窗口过期后锁存仍 → STALLED", WatchdogGate.HookState.STALLED, afterExpiry.state);
        eq("窗口过期后仍继续累计", 2, afterExpiry.stalledRounds);
        check("窗口过期后仍判 tamper", afterExpiry.tampered);
    }

    /** 14) 锁存只在再次 ADVANCING 时解除；窗口过期本身不解除。 */
    private static void testLatchClearsOnlyOnAdvancing() {
        WatchdogGate.Decision stillLatched = decide(
                12, 12, 200, 210, 5, true, 2_000, 1_000, 60_000, 0, PROBE, THRESHOLD, 3_000);
        eq("需求早已过期但锁存 → STALLED", WatchdogGate.HookState.STALLED, stillLatched.state);
        check("窗口过期不解除锁存", stillLatched.stallLatched);

        WatchdogGate.Decision cleared = decide(
                12, 13, 210, 220, 5, true, 2_000, 1_000, 61_000, 0, PROBE, THRESHOLD, 3_000);
        eq("再次前进 → ADVANCING", WatchdogGate.HookState.ADVANCING, cleared.state);
        check("再次前进解除锁存", !cleared.stallLatched);
        eq("再次前进清零停滞", 0, cleared.stalledRounds);

        // 锁存解除后长期空闲：不再因"曾经停滞过"而判。
        WatchdogGate.Decision later = decide(
                13, 13, 1_000, 1_010, 0, false, 61_000, 2_000, 200_000, 0,
                PROBE, THRESHOLD, 3_000);
        eq("解除后长期空闲 → NO_DEMAND", WatchdogGate.Reason.NO_DEMAND, later.reason);
        check("解除后长期空闲不判 tamper", !later.tampered);
    }

    /** 15) 需求窗口过期但从未开始停滞：不复位锁存、不判 tamper，停滞计数复位。 */
    private static void testDemandExpiryWithoutLatchDoesNotJudge() {
        WatchdogGate.Decision d = decide(
                12, 12, 200, 210, 1, false, 2_000, 1_000, 9_000, 0, PROBE, THRESHOLD, 3_000);
        eq("无锁存 + 窗口过期 → UNKNOWN", WatchdogGate.HookState.UNKNOWN, d.state);
        eq("原因 NO_DEMAND", WatchdogGate.Reason.NO_DEMAND, d.reason);
        eq("未锁存的停滞计数复位", 0, d.stalledRounds);
        check("未锁存不判 tamper", !d.tampered);
    }

    /** 16) 从未调用（桥接未加载/无流量）：永远不判。 */
    private static void testNeverCalledNeverTampered() {
        int stalled = 0;
        boolean tampered = false;
        for (int i = 0; i < 100; i++) {
            WatchdogGate.Decision d = decide(
                    0, 0, i, i + 1, stalled, false, -1, -1,
                    i * PROBE, 0, PROBE, THRESHOLD, DEMAND);
            stalled = d.stalledRounds;
            if (d.tampered) {
                tampered = true;
                break;
            }
        }
        check("从未调用 → 100 探针 0 tamper", !tampered);
        eq("从未调用 → 停滞计数 0", 0, stalled);
    }

    /**
     * 17) {@code demandwindow=0} 退化语义 = 旧 armed：见过一次 ADVANCING 即永久有需求，
     * 因此启动期一次调用后静止会再次被判 tamper（这是反向验证"新判据有判别力"的钩子）。
     */
    private static void testDemandWindowZeroIsLegacyArmed() {
        WatchdogGate.Decision adv = decide(
                0, 7, 0, 10, 0, false, -1, -1, 1_000, 0, PROBE, THRESHOLD, 0);
        eq("window=0 单次前进 → ADVANCING", WatchdogGate.HookState.ADVANCING, adv.state);
        check("window=0 单次前进即视为有需求", adv.demandActive);

        WatchdogGate.Decision stall1 = decide(
                7, 7, 10, 20, 0, false, 1_000, -1, 2_000, 0, PROBE, THRESHOLD, 0);
        check("window=0 空闲停滞 → 需求仍在", stall1.demandActive);
        eq("window=0 停滞 → STALLED", WatchdogGate.HookState.STALLED, stall1.state);

        WatchdogGate.Decision stall2 = decide(
                7, 7, 20, 30, 1, true, 1_000, -1, 3_500, 0, PROBE, THRESHOLD, 0);
        check("window=0 启动期一次调用后 → 重新判 tamper（S2 应变红）", stall2.tampered);
    }

    /**
     * 18) 反向验证的另一半：保留 demandwindow 但去掉锁存，同样的"先停滞、后窗口过期"
     * 序列在窗口过期后不再继续判——证明 S2 转绿/转红确实由锁存决定。
     */
    private static void testNoLatchMeansNoJudgementAfterExpiry() {
        long window = 3_000L;
        WatchdogGate.Decision withoutLatch = decide(
                12, 12, 210, 220, 1, false, 2_000, 1_000, 9_000, 0, PROBE, THRESHOLD, window);
        check("去掉锁存后窗口过期 → 不再累计", withoutLatch.stalledRounds == 0);
        check("去掉锁存后窗口过期 → 不判 tamper", !withoutLatch.tampered);
        eq("去掉锁存后原因 NO_DEMAND", WatchdogGate.Reason.NO_DEMAND, withoutLatch.reason);
    }

    // ---------------------------------------------------------------- ⑥：加载期不修复

    /**
     * 纯门函数：{@code tick == 0} = 加载期；{@code > 0} 且相对上次采样前进过才允许修复。
     */
    private static void testRepairGatePhases() {
        WatchdogGate.RepairGate loading = WatchdogGate.repairGate(0, 0);
        eq("加载期 tick=0 → 不允许修复", false, loading.allowRepair);
        eq("加载期 phase", WatchdogGate.Phase.LOADING, loading.phase);
        eq("加载期日志 phase=loading", "loading", loading.reason);

        WatchdogGate.RepairGate loadingNoBaseline = WatchdogGate.repairGate(0, -1);
        eq("加载期（还没有 tick 基线）→ 不允许修复", false, loadingNoBaseline.allowRepair);
        eq("加载期（还没有 tick 基线）phase", WatchdogGate.Phase.LOADING,
                loadingNoBaseline.phase);

        WatchdogGate.RepairGate unreadable = WatchdogGate.repairGate(-1, 5);
        eq("tick 读不到 → 不允许修复", false, unreadable.allowRepair);
        eq("tick 读不到 phase", WatchdogGate.Phase.TICK_UNREADABLE, unreadable.phase);

        WatchdogGate.RepairGate notAdvanced = WatchdogGate.repairGate(100, 100);
        eq("tick 没前进 → 不允许修复", false, notAdvanced.allowRepair);
        eq("tick 没前进 phase", WatchdogGate.Phase.NOT_ADVANCED, notAdvanced.phase);

        WatchdogGate.RepairGate noBaseline = WatchdogGate.repairGate(100, -1);
        eq("有读数但还没有基线 → 先不允许修复（保守）", false, noBaseline.allowRepair);
        eq("有读数但还没有基线 phase", WatchdogGate.Phase.NOT_ADVANCED, noBaseline.phase);

        WatchdogGate.RepairGate stable = WatchdogGate.repairGate(101, 100);
        eq("tick 已前进 → 允许修复", true, stable.allowRepair);
        eq("tick 已前进 phase", WatchdogGate.Phase.STABLE, stable.phase);
        eq("tick 已前进日志 phase=stable", "stable", stable.reason);

        eq("第一个 tick（1 → 0）也算前进", true, WatchdogGate.repairGate(1, 0).allowRepair);
    }

    /**
     * 门只关"修复"，不关"判定"：同样的停滞样本，门关着时 tampered 仍成立、repairDue 必须为 false；
     * 换回允许修复的门后同一份输入立刻允许修复（证明差异只来自门）。
     */
    /** 3-5: no-tick-advance / loading gate degrades to allow repairs after timeout. */
    private static void testRepairGateTimeoutDegrades() {
        long timeout = 60_000L;
        WatchdogGate.RepairGate early = WatchdogGate.repairGateWithTimeout(
                100, 100, 1_000, 30_000, timeout);
        check("timeout: not yet -> still blocked", !early.allowRepair);
        eq("timeout: not yet phase=NOT_ADVANCED", WatchdogGate.Phase.NOT_ADVANCED, early.phase);
        eq("timeout: not yet reason", "no-tick-advance", early.reason);
        WatchdogGate.RepairGate degraded = WatchdogGate.repairGateWithTimeout(
                100, 100, 1_000, 61_000, timeout);
        check("timeout: no-tick-advance degrades to allow", degraded.allowRepair);
        eq("timeout: degraded phase=STABLE", WatchdogGate.Phase.STABLE, degraded.phase);
        eq("timeout: degraded reason", "no-tick-advance-timeout-degraded", degraded.reason);
        WatchdogGate.RepairGate loading = WatchdogGate.repairGateWithTimeout(
                0, 0, 1_000, 61_000, timeout);
        check("timeout: loading degrades to allow", loading.allowRepair);
        eq("timeout: loading degraded reason", "loading-timeout-degraded", loading.reason);
        WatchdogGate.RepairGate unreadable = WatchdogGate.repairGateWithTimeout(
                -1, 100, 1_000, 999_999, timeout);
        check("timeout: tick-unreadable stays blocked", !unreadable.allowRepair);
        eq("timeout: tick-unreadable phase", WatchdogGate.Phase.TICK_UNREADABLE, unreadable.phase);
        WatchdogGate.RepairGate stable = WatchdogGate.repairGateWithTimeout(
                101, 100, 1_000, 1_001, timeout);
        check("timeout: advancing allows", stable.allowRepair);
        eq("timeout: advancing reason=stable", "stable", stable.reason);
        WatchdogGate.RepairGate disabled = WatchdogGate.repairGateWithTimeout(
                100, 100, 1_000, 999_999, 0L);
        check("timeout: timeout<=0 disables degradation", !disabled.allowRepair);
    }

    private static void testLoadingGateBlocksRepairButNotJudgement() {
        WatchdogGate.RepairGate loading = WatchdogGate.repairGate(0, 0);
        WatchdogGate.Decision gated = WatchdogGate.decide(
                5, 5, 100, 110, 1, true, 2_000, 1_000, 10_000, 0, PROBE,
                THRESHOLD, DEMAND, loading);
        check("加载期门 + 已累计停滞 → tamper 仍成立", gated.tampered);
        check("加载期门 + tamper → repairDue 必须 false", !gated.repairDue);
        check("加载期门 + tamper → repairDeferred 为真", gated.repairDeferred);
        eq("加载期门 phase 透传到 Decision", WatchdogGate.Phase.LOADING, gated.repairGate.phase);
        eq("加载期门关闭也继续累计停滞", 2, gated.stalledRounds);

        WatchdogGate.Decision open = WatchdogGate.decide(
                5, 5, 100, 110, 1, true, 2_000, 1_000, 10_000, 0, PROBE,
                THRESHOLD, DEMAND, WatchdogGate.REPAIR_ALLOWED);
        check("允许修复的门 + 同一输入 → tamper 成立", open.tampered);
        check("允许修复的门 + 同一输入 → repairDue 成立", open.repairDue);
        check("允许修复的门 → repairDeferred 为假", !open.repairDeferred);
    }

    /**
     * 真实的加载期样本：tick 恒为 0、hook 有需求，decide 只回 {@code NO_TICK_ADVANCE}。
     *
     * <p>这是"tick 不涨不判 tamper"的既有语义（R-EOL-11），加载期门只是再叠一层保险：
     * 连停滞计数都不推进，更不会修复。
     */
    private static void testLoadingTickZeroCannotAccumulate() {
        WatchdogGate.RepairGate loading = WatchdogGate.repairGate(0, 0);
        int stalled = 0;
        boolean tampered = false;
        for (int i = 0; i < 10; i++) {
            WatchdogGate.Decision d = WatchdogGate.decide(
                    7, 7, 0, 0, stalled, true, 1_000, 500, 2_000 + i * PROBE, 0,
                    PROBE, THRESHOLD, DEMAND, loading);
            eq("加载期 tick=0 第 " + i + " 轮 → UNKNOWN",
                    WatchdogGate.HookState.UNKNOWN, d.state);
            eq("加载期 tick=0 第 " + i + " 轮原因",
                    WatchdogGate.Reason.NO_TICK_ADVANCE, d.reason);
            check("加载期 tick=0 第 " + i + " 轮不修复", !d.repairDue);
            stalled = d.stalledRounds;
            tampered = tampered || d.tampered;
        }
        check("加载期 tick=0 十轮都不判 tamper", !tampered);
        eq("加载期 tick=0 不累计停滞", 0, stalled);
    }

    /** tick 从 0 开始前进后：先建立基线，再允许累计，达到阈值的那一轮必须允许修复。 */
    private static void testTickAdvanceOpensRepairOnNextRound() {
        WatchdogGate.RepairGate loading = WatchdogGate.repairGate(0, -1);
        WatchdogGate.Decision baseline = WatchdogGate.decide(
                -1, 7, -1, 0, 0, false, -1, -1, 1_000, 0, PROBE, THRESHOLD, DEMAND, loading);
        eq("tick=0 首探 → 只建基线", WatchdogGate.Reason.BASELINE, baseline.reason);
        check("tick=0 首探不修复", !baseline.repairDue);
        check("tick=0 首探写回基线", baseline.updateBaseline);

        // 第一个 tick 到达：门打开；但只累计 1 个停滞探针（阈值 2）。
        WatchdogGate.RepairGate firstTick = WatchdogGate.repairGate(1, 0);
        WatchdogGate.Decision stall1 = WatchdogGate.decide(
                7, 7, 0, 1, 0, false, 1_000, 500, 2_500, 0, PROBE,
                THRESHOLD, DEMAND, firstTick);
        eq("tick 开始前进 → STALLED", WatchdogGate.HookState.STALLED, stall1.state);
        check("第 1 个停滞探针还不修复", !stall1.repairDue);
        check("tick 开始前进后不再 repairDeferred", !stall1.repairDeferred);

        WatchdogGate.RepairGate secondTick = WatchdogGate.repairGate(2, 1);
        WatchdogGate.Decision stall2 = WatchdogGate.decide(
                7, 7, 1, 2, 1, true, 1_000, 500, 4_000, 0, PROBE,
                THRESHOLD, DEMAND, secondTick);
        check("下一轮（tick 继续前进）→ tamper 成立", stall2.tampered);
        check("下一轮（tick 继续前进）→ 允许修复", stall2.repairDue);
        check("下一轮不再 repairDeferred", !stall2.repairDeferred);
    }

    // ---------------------------------------------------------------- helpers

    private static WatchdogGate.Decision decide(long lastHook, long curHook,
                                                long lastTick, long curTick,
                                                int stalled, boolean stallLatched,
                                                long lastAdvanceMs, long prevAdvanceMs,
                                                long nowMs, long lastRepairMs,
                                                long probeMillis, int threshold,
                                                long demandWindowMs) {
        return WatchdogGate.decide(lastHook, curHook, lastTick, curTick, stalled, stallLatched,
                lastAdvanceMs, prevAdvanceMs, nowMs, lastRepairMs, probeMillis,
                threshold, demandWindowMs);
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
    }

    private static void eq(String name, Object expected, Object actual) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        check(name + "（期望=" + expected + " 实际=" + actual + "）", ok);
    }
}
