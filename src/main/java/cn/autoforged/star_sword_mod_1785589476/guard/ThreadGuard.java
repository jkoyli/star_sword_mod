package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport.Counters;
import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;

/**
 * <b>线程清理（等效）决策层</b>：interrupt + 可注入的“打空循环体”，<b>绝不调用 {@code Thread.stop}</b>。
 *
 * <p>{@code Thread.stop} 会异步抛 {@code ThreadDeath}、释放目标持有的锁，可能把整个 JVM
 * 带进不一致状态；本实现从设计上排除它（源码中不出现该调用，测试会做源码扫描）。
 * 真实可用的“清空循环体”是 native 能力（改目标线程的字节码/栈帧），Java 侧无法安全实现，
 * 因此这里把它抽象成 {@link Cleanup}：native 桥实现真正的 hollow，纯 JDK 默认实现只做
 * {@code interrupt()}（并明确记录 {@code hollow=noop}）。
 *
 * <p>E4 永远优先：{@link SelfExempt#isSelfThread(Thread)} 为 true 的线程（登记过的对象、
 * {@code star-sword-} 前缀、登记过的名字）在任何档位下都不碰。开关：{@code threadguard}
 * = {@code off}/{@code report}/{@code interrupt}（{@code interrupt} 归 {@link GuardSupport.Mode#ENFORCE}）。
 *
 * <p>纯 JDK；可离线测试。
 */
public final class ThreadGuard {

    private static final Counters COUNTERS = new Counters();

    private ThreadGuard() {
    }

    /**
     * 清理动作。<b>禁止</b>在这里调用 {@code Thread.stop}；实现方只能做 interrupt 与
     * “打空目标循环体”的等效操作。
     */
    public interface Cleanup {

        /** 中断目标线程（默认实现调用 {@link Thread#interrupt()}）。 */
        void interrupt(Thread target);

        /** 等效清空目标线程的循环体；纯 JDK 默认 no-op，native 桥可覆盖。 */
        void hollow(Thread target);

        /** 默认动作：只 interrupt，hollow 记录为不可用。 */
        Cleanup DEFAULT = new Cleanup() {
            @Override
            public void interrupt(Thread target) {
                target.interrupt();
            }

            @Override
            public void hollow(Thread target) {
                // 纯 JDK 无法安全清空别人的循环体；native 桥覆盖此方法。
                COUNTERS.inc("hollow-noop");
            }
        };
    }

    /**
     * 单次判定。
     *
     * @param verdict 结论：{@code off}/{@code report}/{@code exempt-self}/{@code skip-null}/
     *                {@code skip-current}/{@code interrupted}
     * @param acted   是否真的执行了动作
     * @param target  目标线程名
     * @param reason  简短原因
     */
    public record Decision(String verdict, boolean acted, String target, String reason) {
    }

    /** 用策略开关 {@code threadguard} 当前档位判定，使用默认清理动作。 */
    public static Decision evaluate(Thread target) {
        return evaluate(target, GuardSupport.policyMode("threadguard", GuardSupport.Mode.OFF), Cleanup.DEFAULT);
    }

    /** 显式档位 + 默认清理动作。 */
    public static Decision evaluate(Thread target, GuardSupport.Mode mode) {
        return evaluate(target, mode, Cleanup.DEFAULT);
    }

    /**
     * 核心判定：E4 → 自身 → off → report → interrupt+hollow。
     *
     * <p>任何动作异常都被吞掉并计 {@code failed}，绝不向外抛。
     */
    public static Decision evaluate(Thread target, GuardSupport.Mode mode, Cleanup cleanup) {
        GuardSupport.Mode effective = mode == null ? GuardSupport.Mode.OFF : mode;
        Cleanup action = cleanup == null ? Cleanup.DEFAULT : cleanup;
        try {
            COUNTERS.inc("evaluated");
            if (target == null) {
                COUNTERS.inc("skip-null");
                return new Decision("skip-null", false, "<none>", "null-target");
            }
            String name = target.getName();

            // E4：我方线程永不触碰（先于任何档位判断）。
            if (SelfExempt.isSelfThread(target)) {
                COUNTERS.inc("exempt-self");
                return new Decision("exempt-self", false, name, "E4-self-thread");
            }
            // 当前线程正在执行清理逻辑时不允许 interrupt 自己（会把清理线程自己打上中断位）。
            if (target == Thread.currentThread()) {
                COUNTERS.inc("skip-current");
                return new Decision("skip-current", false, name, "target-is-caller");
            }
            if (effective == GuardSupport.Mode.OFF) {
                COUNTERS.inc("off");
                return new Decision("off", false, name, "switch-off");
            }
            if (effective == GuardSupport.Mode.REPORT) {
                COUNTERS.inc("report");
                GuardSupport.emit("threadguard.report", "thread=\"" + name + "\" acted=0");
                return new Decision("report", false, name, "report-only");
            }

            boolean acted = false;
            try {
                action.interrupt(target);
                COUNTERS.inc("interrupt");
                acted = true;
            } catch (Throwable ignored) {
                COUNTERS.inc("failed.interrupt");
            }
            try {
                action.hollow(target);
                COUNTERS.inc("hollow");
                acted = true;
            } catch (Throwable ignored) {
                COUNTERS.inc("failed.hollow");
            }
            if (acted) {
                GuardSupport.emit("threadguard.interrupt", "thread=\"" + name + "\" hollow=called");
                return new Decision("interrupted", true, name, "interrupt+hollow");
            }
            COUNTERS.inc("failed");
            return new Decision("failed", false, name, "all-actions-failed");
        } catch (Throwable ignored) {
            COUNTERS.inc("failed");
            return new Decision("failed", false, target == null ? "<none>" : target.getName(),
                    "decision-failed-open");
        }
    }

    /** 一行状态；{@code threadStop=never} 是硬约束，不是开关。 */
    public static String status() {
        GuardSupport.Mode mode = GuardSupport.policyMode("threadguard", GuardSupport.Mode.OFF);
        return "threadguard mode=" + GuardSupport.modeName(mode)
                + " report=" + COUNTERS.get("report")
                + " interrupt=" + COUNTERS.get("interrupt")
                + " hollow=" + COUNTERS.get("hollow")
                + " exempt=" + COUNTERS.get("exempt-self")
                + " skipped=" + (COUNTERS.get("skip-null") + COUNTERS.get("skip-current"))
                + " failed=" + COUNTERS.get("failed")
                + " threadStop=never decisionOnly=true";
    }

    public static Counters counters() {
        return COUNTERS;
    }

    /** 测试隔离。 */
    public static void resetForTest() {
        COUNTERS.clear();
    }
}
