import cn.autoforged.star_sword_mod_1785589476.helper.RemovalTriage;

/**
 * {@link RemovalTriage} 的离线自测（纯 JDK，不需要启动游戏）。
 *
 * <p>运行方式：
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/RemovalTriage.java ^
 *   tools/RemovalTriageTest.java
 * java -cp build/tools-test RemovalTriageTest
 * </pre>
 *
 * <p>覆盖：分型表的每一行（移除/理由/结构摘除/被跳过/玩家列表/正常）、合法离场闸门、
 * 旧壳、读数不足（不误判）、恢复验证的必查项与"读不到不算失败"。
 */
public final class RemovalTriageTest {

    private static int failures;

    private RemovalTriageTest() {
    }

    public static void main(String[] args) {
        testDepartedGate();
        testSuperseded();
        testUnknown();
        testRemoved();
        testReasonOnly();
        testUnlinked();
        testSkippedByTickList();
        testSkippedByTickStall();
        testPlayerListLost();
        testConsistent();
        testVerifyOk();
        testVerifyFailures();

        System.out.println(failures == 0 ? "REMOVAL TRIAGE SELFTEST OK" : failures + " FAILURE(S)");
        if (failures != 0) {
            System.exit(1);
        }
    }

    private static void testDepartedGate() {
        RemovalTriage.Inputs in = full(false, false, false, false, false, true, true, true, true);
        RemovalTriage.Decision d = RemovalTriage.classify(in);
        check("合法离场：DEPARTED", d.verdict() == RemovalTriage.Verdict.DEPARTED);
        check("合法离场：只清记录不恢复", d.action() == RemovalTriage.Action.DROP_EXPECTATION);
    }

    private static void testSuperseded() {
        RemovalTriage.Inputs in = full(true, true, true, false, false, true, true, true, true);
        RemovalTriage.Decision d = RemovalTriage.classify(in);
        check("旧壳：SUPERSEDED", d.verdict() == RemovalTriage.Verdict.SUPERSEDED);
        check("旧壳：不恢复", d.action() == RemovalTriage.Action.RETRY_LATER);
    }

    private static void testUnknown() {
        // removalReason 读不到
        RemovalTriage.Decision noReason = RemovalTriage.classify(new RemovalTriage.Inputs(true, false,
                null, Boolean.TRUE, Boolean.TRUE, null, null, null, null));
        check("理由读不到：UNKNOWN", noReason.verdict() == RemovalTriage.Verdict.UNKNOWN);
        check("理由读不到：不动作", noReason.action() == RemovalTriage.Action.RETRY_LATER);
        // EntityLookup 读不到
        RemovalTriage.Decision noLookup = RemovalTriage.classify(new RemovalTriage.Inputs(true, false,
                Boolean.FALSE, null, Boolean.TRUE, null, null, null, null));
        check("结构读不到：UNKNOWN", noLookup.verdict() == RemovalTriage.Verdict.UNKNOWN);
        check("结构读不到：不动作", noLookup.action() == RemovalTriage.Action.RETRY_LATER);
        // tick 表读不到（其余正常）
        RemovalTriage.Decision noTick = RemovalTriage.classify(RemovalTriage.Inputs.core(
                true, false, Boolean.FALSE, Boolean.TRUE, null));
        check("tick 表读不到：UNKNOWN", noTick.verdict() == RemovalTriage.Verdict.UNKNOWN);
        check("tick 表读不到：不动作", noTick.action() == RemovalTriage.Action.RETRY_LATER);
    }

    private static void testRemoved() {
        RemovalTriage.Decision d = RemovalTriage.classify(RemovalTriage.Inputs.core(
                true, false, Boolean.TRUE, Boolean.FALSE, Boolean.FALSE));
        check("被移除：REMOVED", d.verdict() == RemovalTriage.Verdict.REMOVED);
        check("被移除：全链重挂", d.action() == RemovalTriage.Action.FULL_REATTACH);
    }

    private static void testReasonOnly() {
        RemovalTriage.Decision d = RemovalTriage.classify(RemovalTriage.Inputs.core(
                true, false, Boolean.TRUE, Boolean.TRUE, Boolean.TRUE));
        check("只写了理由：REASON_ONLY", d.verdict() == RemovalTriage.Verdict.REASON_ONLY);
        check("只写了理由：轻动作", d.action() == RemovalTriage.Action.RESTORE_REASON_ONLY);
    }

    private static void testUnlinked() {
        RemovalTriage.Decision d = RemovalTriage.classify(RemovalTriage.Inputs.core(
                true, false, Boolean.FALSE, Boolean.FALSE, Boolean.FALSE));
        check("结构摘但无理由：UNLINKED", d.verdict() == RemovalTriage.Verdict.UNLINKED);
        check("结构摘但无理由：全链重挂", d.action() == RemovalTriage.Action.FULL_REATTACH);
    }

    private static void testSkippedByTickList() {
        RemovalTriage.Decision d = RemovalTriage.classify(RemovalTriage.Inputs.core(
                true, false, Boolean.FALSE, Boolean.TRUE, Boolean.FALSE));
        check("不在 tick 表：SKIPPED", d.verdict() == RemovalTriage.Verdict.SKIPPED);
        check("不在 tick 表：只加回调度", d.action() == RemovalTriage.Action.ADD_TICK);
    }

    private static void testSkippedByTickStall() {
        RemovalTriage.Inputs in = full(true, false, false, true, true, true, true, true, false);
        RemovalTriage.Decision d = RemovalTriage.classify(in);
        check("tick 停滞：SKIPPED", d.verdict() == RemovalTriage.Verdict.SKIPPED);
        check("tick 停滞：只加回调度", d.action() == RemovalTriage.Action.ADD_TICK);
    }

    private static void testPlayerListLost() {
        RemovalTriage.Inputs notInPlayers = full(true, false, false, true, true, true, false, true, true);
        RemovalTriage.Decision d1 = RemovalTriage.classify(notInPlayers);
        check("不在 ServerLevel.players：PLAYER_LIST_LOST",
                d1.verdict() == RemovalTriage.Verdict.PLAYER_LIST_LOST);
        check("不在 ServerLevel.players：补玩家列表",
                d1.action() == RemovalTriage.Action.RESTORE_PLAYER_LIST);
        RemovalTriage.Inputs notSame = full(true, false, false, true, true, true, true, false, true);
        RemovalTriage.Decision d2 = RemovalTriage.classify(notSame);
        check("PlayerList 身份不一致：PLAYER_LIST_LOST",
                d2.verdict() == RemovalTriage.Verdict.PLAYER_LIST_LOST);
        check("PlayerList 身份不一致：补玩家列表",
                d2.action() == RemovalTriage.Action.RESTORE_PLAYER_LIST);
    }

    private static void testConsistent() {
        RemovalTriage.Inputs in = full(true, false, false, true, true, true, true, true, true);
        RemovalTriage.Decision d = RemovalTriage.classify(in);
        check("结构完整：CONSISTENT", d.verdict() == RemovalTriage.Verdict.CONSISTENT);
        check("结构完整：不动作", d.action() == RemovalTriage.Action.NONE);
        // tick 推进未知（首轮采样）不应误判成停滞
        RemovalTriage.Inputs unknownTick = full(true, false, false, true, true, true, true, true, null);
        check("tick 推进未知不误判",
                RemovalTriage.classify(unknownTick).verdict() == RemovalTriage.Verdict.CONSISTENT);
    }

    private static void testVerifyOk() {
        RemovalTriage.VerifyResult ok = RemovalTriage.verify(
                full(true, false, false, true, true, true, true, true, true));
        check("验证通过：ok", ok.ok());
        // section 读不到不算失败（反射缺失不扩大成"恢复失败"）
        RemovalTriage.VerifyResult unknownSection = RemovalTriage.verify(
                full(true, false, false, true, true, null, true, true, true));
        check("section 读不到不算失败", unknownSection.ok());
    }

    private static void testVerifyFailures() {
        RemovalTriage.VerifyResult reasonStill = RemovalTriage.verify(
                full(true, false, true, true, true, true, true, true, true));
        check("理由仍非 null：验证失败", !reasonStill.ok());
        RemovalTriage.VerifyResult noLookup = RemovalTriage.verify(
                full(true, false, false, false, true, true, true, true, true));
        check("不在查询表：验证失败", !noLookup.ok());
        RemovalTriage.VerifyResult noTick = RemovalTriage.verify(
                full(true, false, false, true, false, true, true, true, true));
        check("不在 tick 表：验证失败", !noTick.ok());
        RemovalTriage.VerifyResult noSection = RemovalTriage.verify(
                full(true, false, false, true, true, false, true, true, true));
        check("不在 section：验证失败", !noSection.ok());
        RemovalTriage.VerifyResult noPlayers = RemovalTriage.verify(
                full(true, false, false, true, true, true, false, true, true));
        check("不在 players：验证失败", !noPlayers.ok());
        RemovalTriage.VerifyResult noTickAdvance = RemovalTriage.verify(
                full(true, false, false, true, true, true, true, true, false));
        check("tick 未推进：验证失败", !noTickAdvance.ok());
        check("无读数：验证失败", !RemovalTriage.verify(null).ok());
    }

    // ---------------------------------------------------------------- 工具

    private static RemovalTriage.Inputs full(boolean expected, boolean superseded, boolean reason,
                                             boolean lookup, boolean tickList, Boolean section,
                                             Boolean players, Boolean playerListSame,
                                             Boolean tickAdvanced) {
        return new RemovalTriage.Inputs(expected, superseded, reason, lookup, tickList,
                section, players, playerListSame, tickAdvanced);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            System.out.println("PASS " + name);
        } else {
            failures++;
            System.out.println("FAIL " + name);
        }
    }
}
