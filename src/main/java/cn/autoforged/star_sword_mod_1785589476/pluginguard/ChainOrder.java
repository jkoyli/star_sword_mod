package cn.autoforged.star_sword_mod_1785589476.pluginguard;

/**
 * <b>链序前提（chain-order）</b>：pluginguard 只在“已经武装 + 自证链尾 + premain”时才允许动手。
 *
 * <p>三个前提：
 * <ol>
 *   <li>{@code attachguard=block}（运行期附加拦截已武装，见 {@code PolicyCatalog}）；</li>
 *   <li>自证链尾（{@code chainTailProven}：我方 transformer/service 确实排在链尾）；</li>
 *   <li>premain：系统属性 {@code star_sword.agent.entry} 必须是
 *       {@value #ENTRY_PREMAIN}，否则说明进场太晚，只能记
 *       {@code unavailable reason=no-premain} 并标记 late hollow。</li>
 * </ol>
 *
 * <p>{@code force} 只绕过前两条，不能把“非 premain”变成 premain：晚进场仍然
 * {@link GuardState#UNAVAILABLE}。
 */
public final class ChainOrder {

    /** 进场方式系统属性（与 agent 侧同名）。 */
    public static final String PROP_ENTRY = "star_sword.agent.entry";

    /** 唯一认可的 premain 进场值（native 早附加）。 */
    public static final String ENTRY_PREMAIN = "STARTUP_AGENTPATH";

    /** attachguard 的武装档位。 */
    public static final String ATTACHGUARD_ARMED = "block";

    private ChainOrder() {
    }

    /** 判定结果。 */
    public record Decision(boolean allowed, String reason, GuardState state, boolean lateHollow,
                           boolean forced) {

        /** 供日志/诊断的固定线格式。 */
        public String wire() {
            if (lateHollow) {
                return "unavailable reason=no-premain";
            }
            if (!allowed) {
                return "refuse reason=chain-order";
            }
            return forced ? "allow reason=force" : "allow reason=chain-order";
        }

        /** 人类可读细节（不进稳定断言）。 */
        public String detail() {
            return "state=" + state.wire() + " forced=" + forced + " lateHollow=" + lateHollow;
        }
    }

    /** 当前进程的系统属性入口。 */
    public static Decision evaluateCurrent(String attachguardMode, boolean chainTailProven,
                                           boolean force) {
        return evaluate(System.getProperty(PROP_ENTRY, ""), attachguardMode, chainTailProven,
                force);
    }

    /**
     * 判定。
     *
     * @param agentEntry      {@code star_sword.agent.entry} 的值；null/空视为非 premain
     * @param attachguardMode attachguard 当前档位（{@code off|audit|log|block}）
     * @param chainTailProven 是否已自证链尾
     * @param force           管理员 {@code --force}
     */
    public static Decision evaluate(String agentEntry, String attachguardMode,
                                    boolean chainTailProven, boolean force) {
        if (!isPremain(agentEntry)) {
            return new Decision(false, "no-premain", GuardState.UNAVAILABLE, true, force);
        }
        boolean armed = ATTACHGUARD_ARMED.equals(attachguardMode);
        if (armed && chainTailProven) {
            return new Decision(true, force ? "force" : "chain-order", GuardState.REPORT, false,
                    force);
        }
        if (force) {
            return new Decision(true, "force", GuardState.REPORT, false, true);
        }
        return new Decision(false, "chain-order", GuardState.CONTESTED, false, false);
    }

    /** 布尔便捷入口（用当前进程的 {@code star_sword.agent.entry}）。 */
    public static boolean allows(String attachguardMode, boolean chainTailProven, boolean force) {
        return evaluateCurrent(attachguardMode, chainTailProven, force).allowed();
    }

    /** 布尔便捷入口（显式进场值）。 */
    public static boolean allows(String agentEntry, String attachguardMode, boolean chainTailProven,
                                 boolean force) {
        return evaluate(agentEntry, attachguardMode, chainTailProven, force).allowed();
    }

    /** 是否 premain 进场：当前规格只认 {@value #ENTRY_PREMAIN}。 */
    public static boolean isPremain(String agentEntry) {
        return ENTRY_PREMAIN.equals(agentEntry == null ? "" : agentEntry.strip());
    }
}
