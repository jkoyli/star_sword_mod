package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.util.ReflectionHelper;
import cn.autoforged.star_sword_mod_1785589476.util.ShadowFieldDetector;
import cn.autoforged.star_sword_mod_1785589476.util.ShadowFieldSampler;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

import javax.annotation.Nullable;

/**
 * 攻击侧「直接改血量」的唯一出口。两件事<b>完全独立</b>，各有自己的开关与数值：
 *
 * <table border="1">
 *   <caption>能力 → 开关 → 数值</caption>
 *   <tr><th>能力</th><th>开关</th><th>数值</th><th>写入方法</th></tr>
 *   <tr><td>写「当前血量」</td><td>{@code attack_set_health}</td>
 *       <td>{@code attack_set_health_value}（默认 0，可自由输入）</td>
 *       <td>{@link ReflectionHelper#setHealthDirectly(LivingEntity, float, AttackOptions.WriteLayer)}</td></tr>
 *   <tr><td>写「血量上限」</td><td>{@code attack_max_health}</td>
 *       <td>{@code attack_max_health_value}（默认 0，可自由输入）</td>
 *       <td>{@link ReflectionHelper#setMaxHealthDirectly}</td></tr>
 * </table>
 *
 * <p>为什么要拆：改当前血量是"这一下打掉多少"，改上限是"这个实体还能有多少"——
 * 后者不可逆（要写回才能恢复），跟着前者一起执行等于"想留 1 滴血却把上限归零"。
 *
 * <p><b>影子写入是修饰，不是触发</b>：{@link #shadowEnabled()} 只决定"写当前血量时要不要连带写影子字段"，
 * 不会自己触发写入，也不会碰上限。
 *
 * <p>数值与开关都按玩家：{@code owner == null}（后台补刀/离线投掷者）时回落到启动默认值。
 */
public final class AttackHealthWriter {

    private AttackHealthWriter() {
    }

    // ===================== 当前血量 =====================

    /** 该玩家是否允许直写当前血量。 */
    public static boolean writeEnabled(@Nullable Player actor) {
        return AttackOptions.setHealthEnabled(uuid(actor));
    }

    /** 兼容旧调用名（无玩家上下文，读启动默认值）。 */
    public static boolean writeEnabled() {
        return AttackOptions.setHealthEnabled();
    }

    /** 该玩家要写进去的当前血量值。 */
    public static float value(@Nullable Player actor) {
        return AttackOptions.setHealthValue(uuid(actor));
    }

    /** 兼容旧调用：启动默认值。 */
    public static float value() {
        return AttackOptions.setHealthValue();
    }

    /** 是否连带写影子字段（子开关，仅在真的写当前血量时起作用）。 */
    public static boolean shadowEnabled() {
        return AttackOptions.shadowWrite();
    }

    // ===================== 血量上限 =====================

    /** 该玩家是否允许改写目标血量上限（与 {@link #writeEnabled} 完全独立）。 */
    public static boolean maxHealthEnabled(@Nullable Player actor) {
        return AttackOptions.maxHealthEnabled(uuid(actor));
    }

    /** 该玩家要写进去的血量上限。 */
    public static float maxHealthValue(@Nullable Player actor) {
        return AttackOptions.maxHealthValue(uuid(actor));
    }

    // ===================== 写入 =====================

    /**
     * 把「当前血量」写成本玩家配置的值（按 {@link AttackOptions.WriteLayer} 选层）。
     *
     * @return 是否真的写成功；开关关闭时恒为 {@code false}，且不产生任何副作用
     */
    public static boolean write(LivingEntity target, @Nullable Player actor, String reason) {
        if (target == null) {
            return false;
        }
        if (!writeEnabled(actor)) {
            ModLog.attack("AttackHealthWriter 跳过：直写当前血量开关关闭", actor, target, "来源=" + reason);
            return false;
        }
        float value = value(actor);
        AttackOptions.WriteLayer layer = AttackOptions.writeLayer(uuid(actor));
        // P4（发现器写回）：血量不在实体上时（控制器 / 外置表 / 静态 Map 里的本体），
        // 常规三层全部无效。发现器命中并写成功就直接返回；没命中照常走下面的流程。
        if (cn.autoforged.star_sword_mod_1785589476.discovery.DiscoveryOptions.writeBackEnabled()) {
            try {
                if (cn.autoforged.star_sword_mod_1785589476.discovery.DiscoveryWriter
                        .tryWrite(target, actor, value)) {
                    return true;
                }
            } catch (Throwable ignored) {
                // 发现器失败不影响常规写入
            }
        }
        // 采样必须在写之前：要记的是"写入前"的同步状态。
        // 整段包在内部读上下文里——读侧劫持开着时这里必须读到真实血量，否则影子判定以 0 为基准，
        // 会把所有"恒定 0"的字段都误判成影子字段。
        if (shadowEnabled()) {
            AttackReadSide.internal(() -> {
                try {
                    ShadowFieldSampler.observe(target);
                } catch (Throwable ignored) {
                    // 采样失败不影响写入
                }
            });
        }
        boolean ok = ReflectionHelper.setHealthDirectly(target, value, layer);
        int shadows = 0;
        if (ok && shadowEnabled()) {
            shadows = AttackReadSide.internal(() -> {
                try {
                    return ShadowFieldDetector.writeShadows(target, value);
                } catch (Throwable ignored) {
                    return 0;
                }
            });
        }
        ModLog.attack("AttackHealthWriter 直写当前血量", actor, target,
                "来源=" + reason + " value=" + value + " 层=" + layer.label
                        + " result=" + ok + " 影子字段=" + shadows);
        return ok;
    }

    /**
     * 把「血量上限」写成本玩家配置的值。只看 {@link #maxHealthEnabled}，与当前血量开关无关。
     *
     * <p>属性写入不可逆：除非再次写回，目标会一直带着这个上限。
     */
    public static boolean applyMaxHealth(LivingEntity target, @Nullable Player actor) {
        if (target == null || !maxHealthEnabled(actor)) {
            return false;
        }
        float value = maxHealthValue(actor);
        boolean ok = ReflectionHelper.setMaxHealthDirectly(target, value);
        ModLog.attack("AttackHealthWriter 直写血量上限", actor, target,
                "value=" + value + " result=" + ok);
        return ok;
    }

    /**
     * 旧名兼容：以前这是"跟着 setHealth 一起把上限归零"，现在等价于 {@link #applyMaxHealth}。
     *
     * @deprecated 用 {@link #applyMaxHealth}（它有自己的开关与数值）
     */
    @Deprecated
    public static void zeroMaxHealth(LivingEntity target, @Nullable Player actor) {
        applyMaxHealth(target, actor);
    }

    private static java.util.UUID uuid(@Nullable Player actor) {
        return actor == null ? null : actor.getUUID();
    }
}
