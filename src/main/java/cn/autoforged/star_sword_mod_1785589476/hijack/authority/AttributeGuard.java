package cn.autoforged.star_sword_mod_1785589476.hijack.authority;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.helper.SwordGuard;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 最大生命属性守卫：<b>记录基线、检测变化</b>，而不是每 tick 强行回滚。
 *
 * <h2>为什么是"检测"而不是"回滚"</h2>
 * <p>最大生命（{@code Attributes.MAX_HEALTH}）是合法的、会被正常玩法改动的东西：装备、药水、
 * 其它模组的被动都可能调整它。每 tick 强制写回会和这些合法改动硬冲突。因此默认策略是：
 * <b>记录首次观测到的基线，之后每 tick 比对，变化只告警</b>；需要回滚时由配置显式开启
 * （{@code -Dstar_sword.attributeGuard=restore}）。
 *
 * <h2>必须同时看 baseValue 和 modifier</h2>
 * <p>只比对 {@code getBaseValue()} 会漏掉一整类攻击：把有效上限压到接近 0 却不碰 baseValue，
 * 例如挂一个 {@code MULTIPLY_TOTAL = -1.0} 的 {@link AttributeModifier}。baseValue 一分不动，
 * 旧实现<b>完全看不见</b>，而"有效上限 = 0"会让 {@code setHealth} 把任何写入都夹成 0。
 * 所以这里同时采样 {@link AttributeInstance#getValue()}（有效值）与 modifier 集合。
 *
 * <p>即便如此，{@code warn} 模式对 modifier 也只记日志——移除别人的 modifier 比改 baseValue
 * 更容易误伤（药水、装备、其它模组的被动都用它）。唯一的例外是 {@link #restore} 模式下的
 * <b>安全线</b>：有效上限已经跌破 {@link #SAFETY_FLOOR}（连 1 点血都放不下、游戏实际上已经不可玩）
 * 时，才按"贡献最负"的顺序摘除 modifier，一旦回到安全线以上就立即停手。
 *
 * <h2>配置</h2>
 * <ul>
 *   <li>{@code warn}（默认）：检测到变化只记一行日志；</li>
 *   <li>{@code restore}：baseValue 变化立即写回基线；有效上限跌破安全线时摘除压低的 modifier；</li>
 *   <li>{@code off}：完全不检查。</li>
 * </ul>
 *
 * <p><b>Never throws</b>；只对"受保护 且 有可用权威血量"的玩家生效。
 */
// [DEFENSE-MARK] 防御：最大生命（baseValue + modifier）守卫。
public final class AttributeGuard {

    /** 策略：{@code warn} / {@code restore} / {@code off}。 */
    private static final String MODE = System.getProperty("star_sword.attributeGuard", "warn").trim();

    /**
     * 安全线：有效上限低于它就认为"已经被压到不可玩"。
     *
     * <p>取 1.0 而不是 0.0 的理由：{@code setHealth} 会把值夹到 {@code [0, max]}，上限 0 时
     * 任何写入都变成 0；上限 0.5 时连一次治疗都放不下。1.0 是"至少能留住 1 点血"的最小值，
     * 再低就没有讨论意义了。低于这条线才允许摘 modifier，避免和合法的属性改动作战。
     */
    private static final double SAFETY_FLOOR = 1.0D;

    /** 单轮最多摘几个 modifier（防止异常状态下死循环——正常最多一两个）。 */
    private static final int MAX_STRIPS_PER_TICK = 16;

    /** 一次观测到的状态快照。{@code modifiers} 是稳定的描述串，用于判断集合有没有变。 */
    private record Snapshot(double base, double effective, String modifiers) {
    }

    /** 玩家 UUID → 首次观测到的状态。 */
    private static final Map<UUID, Snapshot> BASELINE = new ConcurrentHashMap<>();

    /** 已经告警过的"玩家 + 状态"，避免每 tick 刷屏。 */
    private static final Map<UUID, String> LAST_REPORTED = new ConcurrentHashMap<>();

    private AttributeGuard() {
    }

    /** 当前策略（诊断用）。 */
    public static String mode() {
        return MODE;
    }

    /**
     * 每 tick 调用一次：记录基线并检测变化。
     *
     * @param player 目标玩家；未受保护或无权威血量时直接返回（不建立基线）
     */
    // [DEFENSE-MARK] 诊断：比对 baseValue / 有效值 / modifier 集合。
    public static void check(Player player) {
        if (player == null || "off".equalsIgnoreCase(MODE)) {
            return;
        }
        try {
            UUID id = player.getUUID();
            if (!SwordGuard.isProtected(player) || !HealthAuthority.isAuthoritative(player)) {
                // 保护结束：丢弃基线，下次保护重新采样（避免把"上一个保护周期"的旧值当基线）
                BASELINE.remove(id);
                LAST_REPORTED.remove(id);
                return;
            }
            AttributeInstance attribute = player.getAttribute(Attributes.MAX_HEALTH);
            if (attribute == null) {
                return;
            }
            double base = attribute.getBaseValue();
            double effective = attribute.getValue();
            String modifiers = describeModifiers(attribute);

            Snapshot baseline = BASELINE.putIfAbsent(id, new Snapshot(base, effective, modifiers));
            if (baseline == null) {
                return;
            }
            boolean baseChanged = !near(base, baseline.base());
            boolean modifiersChanged = !modifiers.equals(baseline.modifiers());
            if (!baseChanged && !modifiersChanged) {
                return;
            }
            String observed = base + "/" + effective + "/" + modifiers;
            if ("restore".equalsIgnoreCase(MODE)) {
                restore(player, attribute, baseline, baseChanged, base, effective, observed);
                return;
            }
            report(player, baseline, base, effective, modifiers, observed);
        } catch (Throwable ignored) {
            // Never throws
        }
    }

    /**
     * {@code restore} 模式：把 baseValue 写回基线；只有在有效上限跌破安全线时才动 modifier。
     *
     * <p>两条动作分开判断，是因为它们的风险完全不同：写回 baseValue 只影响被改了的那一个数字，
     * 而摘除 modifier 是在动别人挂上来的东西。
     */
    private static void restore(Player player, AttributeInstance attribute, Snapshot baseline,
                                boolean baseChanged, double baseBefore, double effectiveBefore,
                                String observed) {
        boolean acted = false;
        if (baseChanged) {
            attribute.setBaseValue(baseline.base());
            acted = true;
            ModLog.log(ModLog.HEALTH, "最大生命 baseValue 被改动，已写回基线：" + baseline.base()
                    + "（观测值=" + baseBefore + "）player=" + name(player));
        }
        // 写回 baseValue 之后要重新读有效值：上限可能因此已经回到安全线以上。
        double effective = attribute.getValue();
        if (effective < SAFETY_FLOOR) {
            acted |= stripReducingModifiers(player, attribute);
        }
        if (!acted) {
            return;
        }
        LAST_REPORTED.remove(player.getUUID());
        ModLog.log(ModLog.HEALTH, "最大生命恢复完成：有效上限 " + effectiveBefore + " → "
                + attribute.getValue() + "（基线 base=" + baseline.base() + "）player=" + name(player));
        // 观测串只在恢复后清理一次，避免同一次变化在下一 tick 又被当成"新变化"。
        LAST_REPORTED.put(player.getUUID(), observed);
    }

    /** {@code warn} 模式：只记日志，同一状态只记一次。 */
    private static void report(Player player, Snapshot baseline, double base, double effective,
                               String modifiers, String observed) {
        String last = LAST_REPORTED.get(player.getUUID());
        if (observed.equals(last)) {
            return;
        }
        LAST_REPORTED.put(player.getUUID(), observed);
        boolean critical = effective < SAFETY_FLOOR;
        ModLog.log(ModLog.HEALTH, (critical
                ? "最大生命被压到安全线以下（有效值 < " + SAFETY_FLOOR + "）"
                : "最大生命发生变化")
                + "：基线base=" + baseline.base() + " 基线有效值=" + baseline.effective()
                + " 当前base=" + base + " 当前有效值=" + effective
                + " modifier=[" + modifiers + "]"
                + (critical
                ? "；-Dstar_sword.attributeGuard=restore 会在这一状态下摘除压低的 modifier"
                : "；策略=warn，未回滚（-Dstar_sword.attributeGuard=restore 可开启回滚）")
                + " player=" + name(player));
    }

    /**
     * 按"贡献最负"的顺序摘除 modifier，直到有效上限回到 {@link #SAFETY_FLOOR} 以上。
     *
     * <p>为什么必须有"回到安全线就停"：一旦有效上限已经够用，继续摘就是在拆别人的合法改动。
     * 只摘估算贡献为负的那些，正贡献的（例如生命提升药水）永远不动。
     */
    private static boolean stripReducingModifiers(Player player, AttributeInstance attribute) {
        boolean changed = false;
        for (int attempt = 0; attempt < MAX_STRIPS_PER_TICK; attempt++) {
            if (attribute.getValue() >= SAFETY_FLOOR) {
                break;
            }
            AttributeModifier worst = null;
            double worstContribution = 0.0D;
            for (AttributeModifier modifier : new ArrayList<>(attribute.getModifiers())) {
                double contribution = estimateContribution(attribute, modifier);
                if (contribution < worstContribution) {
                    worst = modifier;
                    worstContribution = contribution;
                }
            }
            if (worst == null) {
                // 没有"负贡献"的 modifier 可摘：上限低是 baseValue 的问题，已由上面的写回处理。
                break;
            }
            attribute.removeModifier(worst);
            changed = true;
            ModLog.log(ModLog.HEALTH, "最大生命 modifier 把有效上限压到安全线以下，已摘除：name="
                    + worst.getName() + " op=" + worst.getOperation() + " amount=" + worst.getAmount()
                    + " id=" + worst.getId() + "（摘除后有效值=" + attribute.getValue()
                    + "）player=" + name(player));
        }
        return changed;
    }

    /**
     * 估算一个 modifier 对最终值的贡献（只为排序用，不要求精确）。
     *
     * <p>原版结算顺序是 {@code (base + ADDITION 之和) × (1 + MULTIPLY_BASE 之和) × (1 + MULTIPLY_TOTAL 之和)}，
     * 这里按"单独看这一项"近似，用来把最负的那一个排到前面。
     */
    private static double estimateContribution(AttributeInstance attribute, AttributeModifier modifier) {
        double base = attribute.getBaseValue();
        double additions = 0.0D;
        for (AttributeModifier other : attribute.getModifiers()) {
            if (other.getOperation() == AttributeModifier.Operation.ADDITION) {
                additions += other.getAmount();
            }
        }
        return switch (modifier.getOperation()) {
            case ADDITION -> modifier.getAmount();
            case MULTIPLY_BASE -> base * modifier.getAmount();
            case MULTIPLY_TOTAL -> (base + additions) * modifier.getAmount();
        };
    }

    /** 稳定描述 modifier 集合：排序后拼串，只用于"有没有变"的判断与日志。 */
    private static String describeModifiers(AttributeInstance attribute) {
        Set<AttributeModifier> modifiers = attribute.getModifiers();
        if (modifiers.isEmpty()) {
            return "-";
        }
        List<String> parts = new ArrayList<>(modifiers.size());
        for (AttributeModifier modifier : modifiers) {
            parts.add(modifier.getName() + "|" + modifier.getOperation() + "|"
                    + modifier.getAmount() + "|" + modifier.getId());
        }
        Collections.sort(parts);
        return String.join(",", parts);
    }

    private static boolean near(double a, double b) {
        return Math.abs(a - b) < 1.0E-6D;
    }

    private static String name(Player player) {
        try {
            return player.getName().getString();
        } catch (Throwable throwable) {
            return String.valueOf(player.getUUID());
        }
    }

    /** 清空某玩家的基线（退服/重生）。 */
    public static void forget(UUID id) {
        try {
            if (id != null) {
                BASELINE.remove(id);
                LAST_REPORTED.remove(id);
            }
        } catch (Throwable ignored) {
            // Never throws
        }
    }

    /** 当前记录基线的玩家数（诊断用）。 */
    public static int trackedCount() {
        try {
            return BASELINE.size();
        } catch (Throwable throwable) {
            return 0;
        }
    }
}
