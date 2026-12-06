package cn.autoforged.star_sword_mod_1785589476.helper;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

import java.util.function.Supplier;

/**
 * 攻击侧「读侧劫持」：改写 {@code getHealth()} 的<b>返回值</b>，不改任何存储。
 *
 * <h2>为什么这样能"打死"一个实体</h2>
 * <p>原版把「活/死」的事实来源放在 {@code getHealth()} 上：{@code LivingEntity.tick} 里
 * {@code if (getHealth() <= 0) tickDeath()}、血条同步包、AI 的目标筛选、其它模组的存活判断，
 * 全都在读这个数。把读数换成 0，等于让所有读者认为它已经死了——真实血量一分没少。
 *
 * <h2>只做一件事</h2>
 * <p>本类没有"改值"能力：开关打开后一律返回 {@code 0.0F}，开关关闭原样放行。
 * 之所以不提供任意值，是因为读侧伪造成任意数字没有额外收益，却会让"读侧劫持"和
 * "写侧改值"两个概念混在一起，排查时无法区分是哪一层在起作用。
 *
 * <h2>安全边界</h2>
 * <ul>
 *   <li>受保护玩家（自己人）不劫持，否则等于把自己的 HUD/客户端判死；</li>
 *   <li>{@link #internal} 内的读不劫持：本模组自己的血量解析（{@code HealthFieldResolver} /
 *       {@code healthDataAccessor}）需要真实读数才能定位血量存储，被劫持后会解析失败。</li>
 * </ul>
 *
 * <p><b>与本模组死亡判定的相互作用</b>：{@code isDeadOrDying()} 已被 agent/Mixin 交给
 * {@code HealthJudgement}（按存储血量判），所以本模组在场时这条劫持不会推进原版死亡链，
 * 只影响其它读者（原版 HUD、同步包、AI、其它模组）。要让读数真正驱动死亡，
 * 需要在没有本模组 {@code isDeadOrDying} 替换的环境里。
 */
public final class AttackReadSide {

    /** 线程内的「内部读」标记：非 null 表示这次 getHealth() 是本模组自己发起的。 */
    private static final ThreadLocal<Boolean> INTERNAL = new ThreadLocal<>();

    private AttackReadSide() {
    }

    /** 当前是否处于本模组内部读取（内部读不劫持）。 */
    public static boolean isInternal() {
        return INTERNAL.get() != null;
    }

    /**
     * 在「内部读」上下文里执行一段逻辑。用于 {@code ReflectionHelper} 这类需要真实读数的解析路径。
     * 嵌套调用是安全的（只置位/复位，不计数）。
     */
    public static <T> T internal(Supplier<T> body) {
        boolean already = isInternal();
        INTERNAL.set(Boolean.TRUE);
        try {
            return body.get();
        } finally {
            if (already) {
                INTERNAL.set(Boolean.TRUE);
            } else {
                INTERNAL.remove();
            }
        }
    }

    /** {@code void} 版本。 */
    public static void internal(Runnable body) {
        internal(() -> {
            body.run();
            return null;
        });
    }

    /**
     * 读侧劫持入口：{@code current} 是原方法（或上一层）算出来的返回值。
     *
     * <p>开关打开后不再"一律返回 0"，而是交给 {@link ModifyHpDamageChannel}：
     * 按该实体在 {@code DATA_MODIFY_HP_DAMAGE_ID} 通道上的累计值折算
     * {@code min(真实读数, 最大值血量 × (1 − 累计))}。没挨过打的实体读数完全不变。
     *
     * @return 开关关闭 / 内部读 / 受保护玩家 → 原值；否则按通道折算后的读数
     */
    public static float apply(LivingEntity self, float current) {
        if (!AttackOptions.getHealthEnabled()) {
            return current;
        }
        if (isInternal()) {
            return current;
        }
        try {
            if (self instanceof Player player && SwordGuard.isProtected(player)) {
                // 不劫持自己人：受保护玩家的 getHealth 由防御侧（PlayerDefense）负责。
                return current;
            }
        } catch (Throwable ignored) {
            return current;
        }
        return ModifyHpDamageChannel.applyRead(self, current);
    }
}
