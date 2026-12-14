package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport.Counters;
import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * <b>B2/B3 兜底计划层（纯决策，不做任何恢复动作）</b>。
 *
 * <p>对应 {@code _research/07-其他模组拆解分析/echoes-of-legend/08-拦截点清单与取舍.md}
 * 的 B2（Instrumentation 句柄兜底）与 B3（native 200ms 守护）：
 * <ul>
 *   <li><b>B2</b>：对“堆/句柄里找到的 InstrumentationImpl 候选”做审计。默认只报告；
 *       {@code enforce} 也只有在归属能通过 {@link SelfExempt} 证明是“我方”时才生成恢复计划，
 *       否则明确 {@code refused}。<b>本类不反射、不遍历堆、不调用 JVMTI</b>——那是 native 的事，
 *       这里只保证“没有归属证明就永远不恢复”；</li>
 *   <li><b>B3</b>：200ms 重断言计划。只把 {@code own=true} 的目标放进计划，
 *       外来目标一律 {@code skipped}；{@code daemon=off} 时不生成计划。
 *       本类不启动线程、不重装 hook，只回答“这一拍该不该重断言、该重装谁”。</li>
 * </ul>
 *
 * <p>为什么必须这样切：B2 的真实动作（JVMTI 堆枚举 / 反射写私有字段）一旦做错会把
 * 整个 JVM 带崩，且“找到的句柄是不是自己的”在 Java 侧几乎无法证明。因此把“执行”留给
 * native 桥，Java 侧只产出可审计的计划，并在归属不明时 fail-closed（不恢复）——
 * 这是唯一与 fail-open 原则不冲突的写法：不动作本身就是安全的。
 *
 * <p>纯 JDK；可离线测试。
 */
public final class InstrumentationFallback {

    /** B3 重断言周期（规格：200ms）。 */
    public static final long DAEMON_PERIOD_MS = 200L;

    private static final Counters COUNTERS = new Counters();

    private InstrumentationFallback() {
    }

    /** B2 审计模式（无独立 policy 开关，默认 {@link #REPORT}）。 */
    public enum Mode {
        OFF,
        REPORT,
        ENFORCE
    }

    /** B2 结论。 */
    public enum Verdict {
        /** 默认：只记录。 */
        REPORT,
        /** enforce + 归属已验证：生成恢复计划（计划而已，未执行）。 */
        RECOVER_PLANNED,
        /** enforce + 归属未验证：拒绝恢复（安全侧 fail-closed）。 */
        REFUSED,
        /** 候选信息不足。 */
        UNKNOWN,
        /** 开关关闭。 */
        DISABLED
    }

    /**
     * 堆/句柄候选（由 native 枚举后传入；本类不自己找）。
     *
     * @param kind      候选类型，如 {@code InstrumentationImpl}
     * @param module    归属模块（DLL 路径或 Java 类名）；用于 {@link SelfExempt} 验证
     * @param className 候选类名（可空）
     * @param source    证据来源（日志用）
     */
    public record HandleCandidate(String kind, String module, String className, String source) {
    }

    /**
     * B2 审计结果。
     *
     * @param verdict          结论
     * @param recoveryPlanned  是否生成了“恢复计划”（true 也不代表已执行）
     * @param reportOnly       是否只报告
     * @param ownershipVerified 是否通过 SelfExempt 证明归属
     * @param reason           简短原因
     */
    public record Audit(Verdict verdict, boolean recoveryPlanned, boolean reportOnly,
                        boolean ownershipVerified, String reason) {
    }

    /** B3 重断言目标：{@code own=false} 的外来目标永不进入计划。 */
    public record Target(String name, boolean own) {
    }

    /**
     * B3 一拍计划。
     *
     * @param due            本拍是否该重断言
     * @param periodMillis   周期
     * @param nextDueMillis  下一次到期时间
     * @param reassert       本拍要重装的我方目标名
     * @param skippedForeign 被跳过的外来目标名
     * @param reason         {@code due}/{@code not-due}/{@code daemon-off}
     */
    public record Plan(boolean due, long periodMillis, long nextDueMillis,
                       List<String> reassert, List<String> skippedForeign, String reason) {
    }

    // ===================== B2 =====================

    /** 默认 report 档审计。 */
    public static Audit auditB2(HandleCandidate candidate) {
        return auditB2(candidate, Mode.REPORT);
    }

    /**
     * B2 审计：report 只记录；enforce 仅在归属经 SelfExempt 验证时生成恢复计划。
     *
     * <p>归属验证看 {@code candidate.module()}（DLL 路径走 E2/E5，Java 类名走 E3），
     * 不信任候选自报的任何“我是自己人”字段。
     */
    public static Audit auditB2(HandleCandidate candidate, Mode mode) {
        Mode effective = mode == null ? Mode.REPORT : mode;
        try {
            COUNTERS.inc("b2.audit");
            if (candidate == null) {
                COUNTERS.inc("b2.unknown");
                return new Audit(Verdict.UNKNOWN, false, true, false, "null-candidate");
            }
            boolean verified = ownershipVerified(candidate.module())
                    || (candidate.className() != null && SelfExempt.isSelfClass(candidate.className()));

            if (effective == Mode.OFF) {
                COUNTERS.inc("b2.disabled");
                return new Audit(Verdict.DISABLED, false, true, verified, "switch-off");
            }
            if (effective == Mode.REPORT) {
                COUNTERS.inc("b2.report");
                GuardSupport.emit("fallback.b2.report",
                        "kind=" + candidate.kind() + " module=" + GuardSupport.shortName(candidate.module())
                                + " verified=" + verified + " recovered=0");
                return new Audit(Verdict.REPORT, false, true, verified, "report-only");
            }
            if (!verified) {
                COUNTERS.inc("b2.refused");
                GuardSupport.emit("fallback.b2.refused",
                        "kind=" + candidate.kind() + " module="
                                + GuardSupport.shortName(candidate.module()) + " reason=no-ownership");
                return new Audit(Verdict.REFUSED, false, true, false, "refused-unverified-ownership");
            }
            COUNTERS.inc("b2.recover-planned");
            GuardSupport.emit("fallback.b2.plan",
                    "kind=" + candidate.kind() + " module=" + candidate.module() + " executed=0");
            return new Audit(Verdict.RECOVER_PLANNED, true, false, true,
                    "plan-only-native-executes");
        } catch (Throwable ignored) {
            COUNTERS.inc("b2.failed-open");
            return new Audit(Verdict.UNKNOWN, false, true, false, "audit-failed-open");
        }
    }

    /** 归属验证：DLL 路径走 {@link SelfExempt#isSelfModule}，Java 类名走 {@link SelfExempt#isSelfClass}。 */
    public static boolean ownershipVerified(String module) {
        if (module == null || module.isBlank()) {
            return false;
        }
        try {
            String value = module.trim();
            if (GuardSupport.looksLikePath(value)) {
                try {
                    Path path = Paths.get(value);
                    return SelfExempt.isSelfModule(path) || SelfExempt.isSelfJar(path);
                } catch (Throwable ignored) {
                    return false;
                }
            }
            return SelfExempt.isSelfClass(value);
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ===================== B3 =====================

    /** 策略开关 {@code daemon} 是否为 on（默认 on；读取失败也按 on，保持既有防护）。 */
    public static boolean daemonEnabled() {
        try {
            return !"off".equalsIgnoreCase(
                    cn.autoforged.star_sword_mod_1785589476.policy.PolicyGates.value("daemon"));
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** 用 {@code daemon} 开关生成一拍计划。 */
    public static Plan planB3(long nowMillis, long lastRunMillis, List<Target> targets) {
        return planB3(nowMillis, lastRunMillis, targets, daemonEnabled());
    }

    /**
     * 生成一拍 200ms 重断言计划：只放行我方目标，外来目标跳过。
     *
     * @param nowMillis     当前时间（ms）
     * @param lastRunMillis 上次执行时间；&lt;0 表示从未执行
     * @param targets       候选目标（可 null）
     * @param daemonOn      {@code daemon} 开关
     */
    public static Plan planB3(long nowMillis, long lastRunMillis, List<Target> targets, boolean daemonOn) {
        try {
            COUNTERS.inc("b3.plan");
            List<String> own = new ArrayList<>();
            List<String> foreign = new ArrayList<>();
            if (targets != null) {
                for (Target target : targets) {
                    if (target == null || target.name() == null || target.name().isBlank()) {
                        continue;
                    }
                    if (target.own()) {
                        own.add(target.name());
                    } else {
                        foreign.add(target.name());
                        COUNTERS.inc("b3.foreign-skipped");
                    }
                }
            }
            COUNTERS.add("b3.own", own.size());

            if (!daemonOn) {
                COUNTERS.inc("b3.daemon-off");
                return new Plan(false, DAEMON_PERIOD_MS, nextDue(nowMillis, lastRunMillis),
                        List.of(), List.copyOf(foreign), "daemon-off");
            }

            boolean clockWentBackwards = lastRunMillis >= 0 && nowMillis < lastRunMillis;
            boolean due = lastRunMillis < 0
                    || clockWentBackwards
                    || nowMillis - lastRunMillis >= DAEMON_PERIOD_MS;
            if (due) {
                COUNTERS.inc("b3.due");
            }
            return new Plan(due, DAEMON_PERIOD_MS, nextDue(nowMillis, lastRunMillis),
                    List.copyOf(own), List.copyOf(foreign), due ? "due" : "not-due");
        } catch (Throwable ignored) {
            COUNTERS.inc("b3.failed-open");
            return new Plan(false, DAEMON_PERIOD_MS, nextDue(nowMillis, lastRunMillis),
                    List.of(), List.of(), "failed-open");
        }
    }

    private static long nextDue(long nowMillis, long lastRunMillis) {
        if (lastRunMillis < 0 || nowMillis < lastRunMillis) {
            return nowMillis + DAEMON_PERIOD_MS;
        }
        return lastRunMillis + DAEMON_PERIOD_MS;
    }

    // ===================== 状态 =====================

    /** 一行状态：明确只出计划、从未真正恢复/重装。 */
    public static String status() {
        return "fallback b2.audit=" + COUNTERS.get("b2.audit")
                + " b2.report=" + COUNTERS.get("b2.report")
                + " b2.recover-planned=" + COUNTERS.get("b2.recover-planned")
                + " b2.refused=" + COUNTERS.get("b2.refused")
                + " b3.plan=" + COUNTERS.get("b3.plan")
                + " b3.due=" + COUNTERS.get("b3.due")
                + " b3.foreign-skipped=" + COUNTERS.get("b3.foreign-skipped")
                + " periodMs=" + DAEMON_PERIOD_MS
                + " daemon=" + (daemonEnabled() ? "on" : "off")
                + " executed=0 planOnly=true";
    }

    public static Counters counters() {
        return COUNTERS;
    }

    /** 测试隔离。 */
    public static void resetForTest() {
        COUNTERS.clear();
    }
}
