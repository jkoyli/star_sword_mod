import cn.autoforged.star_sword_mod_1785589476.helper.ContractL2Policy;
import cn.autoforged.star_sword_mod_1785589476.helper.ContractL2Policy.AppliedBytes;
import cn.autoforged.star_sword_mod_1785589476.helper.ContractL2Policy.LimitLedger;
import cn.autoforged.star_sword_mod_1785589476.helper.ContractL2Policy.LimitState;
import cn.autoforged.star_sword_mod_1785589476.helper.ContractL2Policy.Mode;
import cn.autoforged.star_sword_mod_1785589476.helper.ContractL2Policy.Plan;
import cn.autoforged.star_sword_mod_1785589476.helper.ContractL2Policy.Source;
import cn.autoforged.star_sword_mod_1785589476.helper.ContractL2Policy.Verdict;
import cn.autoforged.star_sword_mod_1785589476.helper.ContractProbePolicy.Judgement;

/**
 * {@link ContractL2Policy} 的纯 JDK 离线回归（L2 干跑/执行门的策略部分）。
 *
 * <p>覆盖：默认档位、误判评审表、applied 来源硬约束、限次、panic、计划行格式。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   src/main/java/.../helper/ContractProbePolicy.java ^
 *   src/main/java/.../helper/ContractL2Policy.java ^
 *   tools/ContractL2Test.java
 * java -cp build/tools-test ContractL2Test
 * </pre>
 */
public final class ContractL2Test {

    private static int checks;
    private static int failures;

    private static final String CLASS = "net.minecraft.world.entity.LivingEntity";
    private static final AppliedBytes APPLIED = new AppliedBytes("0123456789ab", 209, Source.APPLIED);
    private static final AppliedBytes BASELINE =
            new AppliedBytes("0123456789ab", 209, Source.BASELINE);

    private ContractL2Test() {
    }

    public static void main(String[] args) {
        testModeParsing();
        testReviewTable();
        testHealthChannelGuard();
        testDryRunPlan();
        testAppliedSourceIsMandatory();
        testReportOnlyNeverEligible();
        testPanicAndOff();
        testPreconditions();
        testLimits();
        testPlanLine();
        testLimitLedger();
        testLimitLedgerDisableAndReset();

        System.out.println("--- " + checks + " checks, " + failures + " failure(s) ---");
        System.out.println(failures == 0 ? "CONTRACT L2 TEST OK" : "CONTRACT L2 TEST FAILED");
        if (failures != 0) {
            System.exit(1);
        }
    }

    // ---------------------------------------------------------------- 档位

    private static void testModeParsing() {
        eq("默认档位 = dryrun", Mode.DRYRUN, ContractL2Policy.DEFAULT_MODE);
        eq("空值 = dryrun", Mode.DRYRUN, ContractL2Policy.parseMode(null));
        eq("非法值 = dryrun", Mode.DRYRUN, ContractL2Policy.parseMode("banana"));
        eq("off", Mode.OFF, ContractL2Policy.parseMode("off"));
        eq("block", Mode.BLOCK, ContractL2Policy.parseMode("block"));
        eq("dry-run", Mode.DRYRUN, ContractL2Policy.parseMode("dry-run"));
        eq("大写 BLOCK", Mode.BLOCK, ContractL2Policy.parseMode("BLOCK"));
        eq("panic 别名 = off", Mode.OFF, ContractL2Policy.parseMode("panic"));
        eq("每类次数默认 2", 2, ContractL2Policy.DEFAULT_MAX_PER_CLASS_PER_HOUR);
        eq("次数非法 = 默认", 2, ContractL2Policy.parseMaxPerClassPerHour("x"));
        eq("次数下限 1", 1, ContractL2Policy.parseMaxPerClassPerHour("0"));
        eq("次数上限 20", 20, ContractL2Policy.parseMaxPerClassPerHour("999"));
        eq("次数正常值", 5, ContractL2Policy.parseMaxPerClassPerHour("5"));
    }

    private static void testReviewTable() {
        eq("getHealth 进入 L2", Verdict.ENTER_L2, ContractL2Policy.verdict("getHealth"));
        eq("isDeadOrDying 进入 L2", Verdict.ENTER_L2,
                ContractL2Policy.verdict("isDeadOrDying"));
        check("getHealth l2Eligible", ContractL2Policy.l2Eligible("getHealth"));
        eq("die 只报不判", Verdict.REPORT_ONLY, ContractL2Policy.verdict("die"));
        check("die 不可进 L2", !ContractL2Policy.l2Eligible("die"));
        eq("die 原因", "report-only-die", ContractL2Policy.verdictReason("die"));
        eq("player.hurt 只报不判", Verdict.REPORT_ONLY,
                ContractL2Policy.verdict("player.hurt"));
        eq("hurt 首批不接", Verdict.REPORT_ONLY, ContractL2Policy.verdict("hurt"));
        eq("hurt 原因", "reliable-but-not-first-batch",
                ContractL2Policy.verdictReason("hurt"));
        eq("isAlive 不接（Entity 太宽）", Verdict.REPORT_ONLY,
                ContractL2Policy.verdict("isAlive"));
        eq("未知项 fail-closed", Verdict.REPORT_ONLY,
                ContractL2Policy.verdict("made.up.Item"));
    }

    private static void testHealthChannelGuard() {
        check("SynchedEntityData 是血量通道类",
                ContractL2Policy.isHealthChannelClass(
                        "net.minecraft.network.syncher.SynchedEntityData"));
        check("DataItem 是血量通道类",
                ContractL2Policy.isHealthChannelClass("net.minecraft.network.syncher.DataItem"));
        check("LivingEntity 不是血量通道类",
                !ContractL2Policy.isHealthChannelClass(CLASS));
        check("null 不是血量通道类", !ContractL2Policy.isHealthChannelClass(null));
    }

    // ---------------------------------------------------------------- 决策

    private static void testDryRunPlan() {
        Plan plan = ContractL2Policy.decide(Mode.DRYRUN, "getHealth",
                Judgement.SEMANTIC_REPLACED, CLASS, "getHealth", "()F",
                APPLIED, true, LimitState.FREE, false,
                "raw写入=13.0 getHealth()=1.0 dump=" + CLASS);
        check("dryrun 也产出计划（供评审）", plan != null);
        check("计划 eligible=true", plan.eligible());
        eq("计划 action=ROLLBACK", "ROLLBACK", plan.action());
        eq("计划来源 applied", Source.APPLIED, plan.source());
        eq("计划 before 指纹", "0123456789ab", plan.beforeSha12());
        eq("计划 bytelen", 209, plan.bytelen());
        eq("计划类", CLASS, plan.targetClass());
        eq("计划证据保留原始读数", true,
                plan.evidence().contains("getHealth()=1.0"));
    }

    private static void testAppliedSourceIsMandatory() {
        Plan baseline = ContractL2Policy.decide(Mode.BLOCK, "getHealth",
                Judgement.SEMANTIC_REPLACED, CLASS, "getHealth", "()F",
                BASELINE, true, LimitState.FREE, false, "");
        check("baseline 来源不能执行", !baseline.eligible());
        eq("baseline 拒绝原因", "no-applied-bytes", baseline.reason());
        eq("baseline 拒绝保留来源标注", Source.BASELINE, baseline.source());

        Plan none = ContractL2Policy.decide(Mode.BLOCK, "getHealth",
                Judgement.SEMANTIC_REPLACED, CLASS, "getHealth", "()F",
                null, true, LimitState.FREE, false, "");
        check("没有 applied 字节 → 拒绝", !none.eligible());
        eq("没有 applied 字节原因", "no-applied-bytes", none.reason());
        eq("没有字节时 source=none", Source.NONE, none.source());
    }

    private static void testReportOnlyNeverEligible() {
        Plan die = ContractL2Policy.decide(Mode.BLOCK, "die", Judgement.DEFERRED,
                CLASS, "die", "(Lnet/minecraft/world/damagesource/DamageSource;)V",
                APPLIED, true, LimitState.FREE, false, "deathTime 可写");
        check("die 在 block 档也不可执行", !die.eligible());
        check("die 拒绝原因是只报不判", die.reason().contains("report-only"));
        Plan player = ContractL2Policy.decide(Mode.BLOCK, "player.hurt",
                Judgement.SEMANTIC_REPLACED, "net.minecraft.server.level.ServerPlayer",
                "hurt", "()Z", APPLIED, true, LimitState.FREE, false, "");
        check("player.* 不可执行", !player.eligible());
    }

    private static void testPanicAndOff() {
        Plan panic = ContractL2Policy.decide(Mode.BLOCK, "getHealth",
                Judgement.SEMANTIC_REPLACED, CLASS, "getHealth", "()F",
                APPLIED, true, LimitState.FREE, true, "");
        check("panic 关掉 L2", !panic.eligible());
        eq("panic 原因", "panic-off", panic.reason());
        Plan off = ContractL2Policy.decide(Mode.OFF, "getHealth",
                Judgement.SEMANTIC_REPLACED, CLASS, "getHealth", "()F",
                APPLIED, true, LimitState.FREE, false, "");
        check("off 档不计划", !off.eligible());
        eq("off 原因", "panic-off", off.reason());
    }

    private static void testPreconditions() {
        Plan notReplaced = ContractL2Policy.decide(Mode.BLOCK, "getHealth",
                Judgement.OK, CLASS, "getHealth", "()F", APPLIED, true,
                LimitState.FREE, false, "");
        check("L0 没判替换 → 拒绝", !notReplaced.eligible());
        eq("没判替换原因", "not-replaced", notReplaced.reason());

        Plan noReclaim = ContractL2Policy.decide(Mode.BLOCK, "getHealth",
                Judgement.SEMANTIC_REPLACED, CLASS, "getHealth", "()F",
                APPLIED, false, LimitState.FREE, false, "");
        check("没有 reclaim 能力 → 拒绝", !noReclaim.eligible());
        eq("没有 reclaim 原因", "noReclaim", noReclaim.reason());

        Plan noMapping = ContractL2Policy.decide(Mode.BLOCK, "getHealth",
                Judgement.SEMANTIC_REPLACED, null, "getHealth", "()F",
                APPLIED, true, LimitState.FREE, false, "");
        check("没有类映射 → 拒绝", !noMapping.eligible());
        eq("没有类映射原因", "no-class-mapping", noMapping.reason());

        Plan disabled = ContractL2Policy.decide(Mode.BLOCK, "getHealth",
                Judgement.SEMANTIC_REPLACED, CLASS, "getHealth", "()F",
                APPLIED, true, new LimitState(0, 3, true), false, "");
        check("该类本会话停用 → 拒绝", !disabled.eligible());
        eq("停用原因", "class-disabled", disabled.reason());

        Plan limited = ContractL2Policy.decide(Mode.BLOCK, "getHealth",
                Judgement.SEMANTIC_REPLACED, CLASS, "getHealth", "()F",
                APPLIED, true, new LimitState(2, 0, false), false, "");
        check("达到每小时上限 → 拒绝", !limited.eligible());
        eq("限次原因", "rate-limited", limited.reason());
    }

    private static void testLimits() {
        LimitLedger ledger = new LimitLedger(2);
        long now = 1_000_000L;
        check("初始可以尝试", ledger.canAttempt(CLASS, now));
        ledger.recordAttempt(CLASS, now);
        eq("记一次后小时内次数=1", 1, ledger.attemptsThisHour(CLASS, now));
        ledger.recordAttempt(CLASS, now + 10L);
        check("两次后不能再尝试", !ledger.canAttempt(CLASS, now + 20L));
        check("另一类不受影响", ledger.canAttempt("other", now));
        eq("状态快照次数=2", 2, ledger.stateOf(CLASS, now + 30L).attemptsThisHour());
        check("满 1 小时后恢复", ledger.canAttempt(CLASS, now + LimitLedger.HOUR_MILLIS + 10L));
        eq("过期后次数清零", 0,
                ledger.attemptsThisHour(CLASS, now + LimitLedger.HOUR_MILLIS + 10L));
    }

    private static void testPlanLine() {
        Plan plan = ContractL2Policy.decide(Mode.DRYRUN, "getHealth",
                Judgement.SEMANTIC_REPLACED, CLASS, "getHealth", "()F",
                APPLIED, true, LimitState.FREE, false, "raw写入=13.0 getHealth()=1.0");
        String line = ContractL2Policy.planLine(plan);
        check("计划行有 contract.l2 plan 前缀", line.startsWith("contract.l2 plan "));
        check("计划行有 item", line.contains("item=getHealth"));
        check("计划行有 class", line.contains("class=" + CLASS));
        check("计划行有 method", line.contains("method=getHealth"));
        check("计划行有 source=applied", line.contains("source=applied"));
        check("计划行有 bytelen", line.contains("bytelen=209"));
        check("计划行有 action=ROLLBACK", line.contains("action=ROLLBACK"));
        check("计划行有 eligible=true", line.contains("eligible=true"));

        Plan die = ContractL2Policy.decide(Mode.DRYRUN, "die", Judgement.DEFERRED,
                CLASS, "die", "()V", null, true, LimitState.FREE, false, "");
        String dieLine = ContractL2Policy.planLine(die);
        check("只报不判项显示 eligible=false", dieLine.contains("eligible=false"));
        check("只报不判项显示 reason", dieLine.contains("reason=report-only-die"));

        String evidence = ContractL2Policy.evidenceLine(plan);
        check("证据行单独记录原始读数", evidence.contains("getHealth()=1.0"));
    }

    private static void testLimitLedger() {
        LimitLedger ledger = new LimitLedger(3);
        long now = 5_000_000L;
        check("初始不 disabled", !ledger.classDisabled(CLASS));
        check("第 1 次 ineffective 不停用", !ledger.noteIneffective(CLASS));
        eq("连续失败=1", 1, ledger.stateOf(CLASS, now).consecutiveIneffective());
        check("第 2 次 ineffective 触发停用", ledger.noteIneffective(CLASS));
        check("停用后 classDisabled", ledger.classDisabled(CLASS));
        check("停用后不能再尝试", !ledger.canAttempt(CLASS, now));
        eq("停用原因进状态", true, ledger.stateOf(CLASS, now).classDisabled());

        LimitLedger other = new LimitLedger(2);
        other.noteIneffective("c");
        other.noteEffective("c");
        eq("生效后连续失败清零", 0, other.stateOf("c", now).consecutiveIneffective());
    }

    private static void testLimitLedgerDisableAndReset() {
        LimitLedger ledger = new LimitLedger(2);
        long now = 9_000_000L;
        ledger.recordAttempt(CLASS, now);
        ledger.noteIneffective(CLASS);
        ledger.reset();
        check("reset 后可以尝试", ledger.canAttempt(CLASS, now));
        eq("reset 后次数清零", 0, ledger.attemptsThisHour(CLASS, now));
        check("reset 后不停用", !ledger.classDisabled(CLASS));
        check("null 类名不能尝试", !ledger.canAttempt(null, now));
        eq("null 类名状态为 FREE", LimitState.FREE, ledger.stateOf(null, now));
    }

    // ---------------------------------------------------------------- helpers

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
