package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport.Counters;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * <b>渲染层守卫（决策层，GDI 等效）</b>：hook 注册 / overlay 检测 / 恢复原入口。
 *
 * <p>目标与 echoes 的“清屏白屏”相反：
 * <ul>
 *   <li><b>report</b>：只记录“某个入口被换掉了”，不动渲染；</li>
 *   <li><b>enforce</b>：把该入口的对象换回原值（{@link HookSlot#restore()}），
 *       只做“恢复原函数指针”这一件事；</li>
 *   <li><b>绝不清屏</b>：本类没有、也不会调用 {@code glClear}/{@code clearScreen}/
 *       {@code SwapBuffers} 之类操作。清屏是攻击/恶心人，不是防御。</li>
 * </ul>
 *
 * <p>真实渲染入口（{@code SwapBuffers}/{@code wglSwapBuffers}）在 native 侧；本类只对
 * Java 可见的“入口槽”做登记与判定。{@link HookSlot} 用对象身份比较判断是否被换：
 * {@code current != original} 即视为被 hook/覆盖。恢复就是把 {@code current} 写回
 * {@code original}，不重建、不清屏、不阻塞。
 *
 * <p>开关：{@code renderguard} = {@code report}/{@code enforce}。纯 JDK，可离线测试。
 */
public final class RenderGuard {

    private static final Counters COUNTERS = new Counters();
    private static final CopyOnWriteArrayList<HookSlot> REGISTRY = new CopyOnWriteArrayList<>();

    private RenderGuard() {
    }

    /**
     * 一个可恢复的渲染入口槽。
     *
     * <p>{@code original} 是启动期拿到的原入口；{@code current} 是运行期实际会调用的入口。
     * 只允许用 {@link #restore()} 恢复，不提供任何“清屏/置空”的写入口。
     */
    public static final class HookSlot {

        private final String id;
        private final Object original;
        private volatile Object current;

        public HookSlot(String id, Object original) {
            this.id = id == null || id.isBlank() ? "render-entry" : id;
            this.original = original;
            this.current = original;
        }

        public String id() {
            return id;
        }

        public Object original() {
            return original;
        }

        public Object current() {
            return current;
        }

        /** 入口是否已偏离原值（对象身份比较）。 */
        public boolean hooked() {
            return current != original;
        }

        /** 安装/替换入口；{@code null} 视为无效并拒绝（fail-open，保持原值）。 */
        public boolean swap(Object replacement) {
            if (replacement == null) {
                return false;
            }
            current = replacement;
            return true;
        }

        /** 恢复原入口；返回是否发生了恢复。 */
        public boolean restore() {
            if (current == original) {
                return false;
            }
            current = original;
            return true;
        }

        @Override
        public String toString() {
            return id + (hooked() ? "[hooked]" : "[clean]");
        }
    }

    /** 判定结论。 */
    public enum Verdict {
        /** 入口未被替换。 */
        CLEAN,
        /** report 档：记录，不恢复。 */
        REPORT,
        /** enforce 档：已恢复原入口。 */
        RESTORED,
        /** 恢复失败/槽无效 ⇒ fail-open，不动渲染。 */
        FAIL_OPEN,
        /** 开关关闭（renderguard 无 off 档，防御性保留）。 */
        DISABLED
    }

    /**
     * 单次判定。
     *
     * @param id       入口 id
     * @param verdict  结论
     * @param hooked   判定时入口是否已被替换
     * @param restored 是否真的恢复了原入口
     * @param reason   简短原因
     */
    public record Decision(String id, Verdict verdict, boolean hooked, boolean restored, String reason) {
    }

    // ===================== 登记 =====================

    /** 登记一个入口槽（重复 id 覆盖旧登记，便于测试/热重载）。 */
    public static HookSlot register(HookSlot slot) {
        if (slot == null) {
            return null;
        }
        REGISTRY.removeIf(existing -> existing.id().equals(slot.id()));
        REGISTRY.add(slot);
        return slot;
    }

    /** 已登记入口（只读快照）。 */
    public static List<HookSlot> registered() {
        return List.copyOf(REGISTRY);
    }

    /** 只检测、不处置：返回当前被替换的入口 id。 */
    public static List<String> detectOverlays() {
        List<String> hooked = new ArrayList<>();
        for (HookSlot slot : REGISTRY) {
            if (slot.hooked()) {
                hooked.add(slot.id());
            }
        }
        return hooked;
    }

    // ===================== 判定 =====================

    /** 用策略开关 {@code renderguard} 当前档位判定。 */
    public static Decision evaluate(HookSlot slot) {
        return evaluate(slot, GuardSupport.policyMode("renderguard", GuardSupport.Mode.REPORT));
    }

    /**
     * 核心判定：未 hook ⇒ CLEAN；report ⇒ 只记录；enforce ⇒ 恢复原入口。
     *
     * <p>恢复动作只有 {@link HookSlot#restore()} 一种，绝不触碰帧缓冲/清屏。
     */
    public static Decision evaluate(HookSlot slot, GuardSupport.Mode mode) {
        GuardSupport.Mode effective = mode == null ? GuardSupport.Mode.REPORT : mode;
        try {
            COUNTERS.inc("checked");
            if (slot == null) {
                COUNTERS.inc("unknown");
                return new Decision("<none>", Verdict.FAIL_OPEN, false, false, "null-slot");
            }
            if (!slot.hooked()) {
                COUNTERS.inc("clean");
                return new Decision(slot.id(), Verdict.CLEAN, false, false, "entry-clean");
            }
            if (effective == GuardSupport.Mode.OFF) {
                COUNTERS.inc("disabled");
                return new Decision(slot.id(), Verdict.DISABLED, true, false, "switch-off");
            }
            if (effective == GuardSupport.Mode.REPORT) {
                COUNTERS.inc("report");
                GuardSupport.emit("renderguard.report", "entry=" + slot.id() + " restored=0");
                return new Decision(slot.id(), Verdict.REPORT, true, false, "hooked-report");
            }

            boolean restored;
            try {
                restored = slot.restore();
            } catch (Throwable ignored) {
                restored = false;
            }
            if (!restored) {
                COUNTERS.inc("failed-open");
                return new Decision(slot.id(), Verdict.FAIL_OPEN, true, false,
                        "restore-failed-fail-open");
            }
            COUNTERS.inc("restored");
            GuardSupport.emit("renderguard.restored", "entry=" + slot.id() + " restored=1");
            return new Decision(slot.id(), Verdict.RESTORED, true, true, "original-entry-restored");
        } catch (Throwable ignored) {
            COUNTERS.inc("failed-open");
            return new Decision(slot == null ? "<none>" : slot.id(), Verdict.FAIL_OPEN,
                    slot != null && slot.hooked(), false, "decision-failed-open");
        }
    }

    /** 对全部登记入口判定一次；返回非 CLEAN 的结果。 */
    public static List<Decision> evaluateAll(GuardSupport.Mode mode) {
        List<Decision> findings = new ArrayList<>();
        for (HookSlot slot : REGISTRY) {
            Decision decision = evaluate(slot, mode);
            if (decision.verdict() != Verdict.CLEAN) {
                findings.add(decision);
            }
        }
        return findings;
    }

    /** 一行状态；明确“绝不清屏”。 */
    public static String status() {
        GuardSupport.Mode mode = GuardSupport.policyMode("renderguard", GuardSupport.Mode.REPORT);
        return "renderguard mode=" + GuardSupport.modeName(mode)
                + " registered=" + REGISTRY.size()
                + " hooked=" + detectOverlays().size()
                + " report=" + COUNTERS.get("report")
                + " restored=" + COUNTERS.get("restored")
                + " clean=" + COUNTERS.get("clean")
                + " screenClear=never decisionOnly=true";
    }

    public static Counters counters() {
        return COUNTERS;
    }

    /** 测试隔离：清计数与登记。 */
    public static void resetForTest() {
        COUNTERS.clear();
        REGISTRY.clear();
    }
}
