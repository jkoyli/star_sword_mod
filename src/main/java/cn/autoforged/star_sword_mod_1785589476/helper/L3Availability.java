package cn.autoforged.star_sword_mod_1785589476.helper;

/**
 * <b>L3（字节还原）的可用性结论：不实现（C 方案）</b>。
 *
 * <p>任务 0 的结论是：<b>拿不到可用的"原版字节"</b>。构建期可以从 SRG 产物生成
 * "原版 + 我方注入"的整类字节（生成本身可复现），但真实运行期类先经过 Mixin，
 * 目标类上会多出 {@code handler$…} 方法；JVMTI {@code RedefineClasses} 明确禁止
 * 删除方法，因此用构建期整类基线 redefine 会稳定失败：
 * <pre>
 *   UnsupportedOperationException: class redefinition failed: attempted to delete a method
 * </pre>
 * 证据与复现命令见 {@code docs/l3-decision.md}。
 *
 * <p>本类只提供<b>状态</b>，没有任何执行入口、开关或状态机：
 * <ul>
 *   <li>没有对应的系统属性开关；</li>
 *   <li>没有 request/apply/execute 方法；</li>
 *   <li>{@link #available()} 恒为 {@code false}；</li>
 *   <li>状态行固定为 {@code l3: unavailable(reason=no-baseline)}。</li>
 * </ul>
 *
 * <p>替代组合：L2 回滚（运行期 applied 字节）+ S3′ 可逆隔离 + attachguard。
 * L3 的"双门"不落地；门一 {@code ReclaimUnlock} 仍保留（已有回归），但<b>不接任何执行动作</b>。
 * L2 的开关是 {@code contractl2}，与本类无关。
 */
public final class L3Availability {

    /** 不可用原因：没有可用于整类 redefine 的原版基线。 */
    public static final String REASON = "no-baseline";

    /** {@code /starsword agent status} 的固定状态行。 */
    public static final String STATUS = "l3: unavailable(reason=" + REASON + ")";

    private L3Availability() {
    }

    /** L3 是否可用：恒为 {@code false}（C 方案，不实现）。 */
    public static boolean available() {
        return false;
    }

    /** 状态行（不带任何操作入口）。 */
    public static String describe() {
        return STATUS;
    }
}
