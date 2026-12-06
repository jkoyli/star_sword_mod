package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.util.ReflectionHelper;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

import javax.annotation.Nullable;

/**
 * 攻击侧「反射清零链」：把原本只存在于反射之符里的三步动作固化成一链，供多条调用链共用。
 *
 * <h2>两步（顺序不可颠倒）</h2>
 * <ol>
 *   <li><b>写血量</b>：{@link AttackHealthWriter#write} —— 受"直写血量"开关、改值与写层控制；</li>
 *   <li><b>清通道</b>：{@link ReflectionHelper#scanAndZeroSynchedData}（同步数据里落入血量量级的 Float）
 *       + {@link ReflectionHelper#zeroStateFields}（递归实体字段，跳过血量字段本身）。</li>
 * </ol>
 *
 * <h2>开关边界（A9 ↔ A14 重叠问题）</h2>
 * <p>早期这一链固定做"写血量 + 清通道"，于是关掉无差别清扫后就退化成"只写血量"，与直写开关重叠。
 * 现在由 {@link AttackOptions#zeroingMode(java.util.UUID)} 明确选：
 * <ul>
 *   <li>{@code both}：写 + 清（默认）；</li>
 *   <li>{@code write}：只写血量；</li>
 *   <li>{@code channels}：只清通道，不写血量（与直写开关彻底分开）。</li>
 * </ul>
 *
 * <h2>为什么整条链包在内部读上下文里（A15 ↔ A9 组合问题）</h2>
 * <p>读侧劫持开着时，{@code getHealth()} 返回的是折算值。清零链内部要靠真实读数判断"哪些是血量字段"，
 * 被劫持就会把判据打歪（历史上表现为：血量字段排除失效 → 字段清扫把真实血量扫成 0，
 * 并触发 {@code HealthFieldResolver} 的 5 秒负缓存）。所以整链在
 * {@link AttackReadSide#internal} 里执行。
 */
public final class ZeroingChain {

    private ZeroingChain() {
    }

    /** 完整链：按 {@link AttackOptions.ZeroingMode} 决定写血量 / 清通道。 */
    public static void apply(LivingEntity target, @Nullable Player actor, String reason) {
        if (!enabled(target, actor, reason)) {
            return;
        }
        AttackOptions.ZeroingMode mode = mode(actor);
        AttackReadSide.internal(() -> {
            if (mode != AttackOptions.ZeroingMode.CHANNELS_ONLY) {
                // 写不写由 AttackHealthWriter 自己的开关决定，这里只决定"这一步要不要参与"。
                AttackHealthWriter.write(target, actor, reason);
            }
            if (mode != AttackOptions.ZeroingMode.WRITE_ONLY) {
                zeroChannelsInternal(target, actor, reason);
            }
        });
    }

    /** 只做清通道这一步，供"自己已经单独写过血量"的调用方使用。 */
    public static void zeroChannels(LivingEntity target, @Nullable Player actor, String reason) {
        if (!enabled(target, actor, reason)) {
            return;
        }
        if (mode(actor) == AttackOptions.ZeroingMode.WRITE_ONLY) {
            ModLog.attack("ZeroingChain 跳过清通道：当前模式是只写血量", actor, target, "来源=" + reason);
            return;
        }
        AttackReadSide.internal(() -> zeroChannelsInternal(target, actor, reason));
    }

    private static AttackOptions.ZeroingMode mode(@Nullable Player actor) {
        return AttackOptions.zeroingMode(actor == null ? null : actor.getUUID());
    }

    /**
     * 总闸：<b>父开关（反射清零）或子开关（无差别清扫）任一打开，这条链就生效</b>。
     *
     * <p>父子是"集"而不是"与"：父开=整组生效，子开=只让这一项生效。
     * 所以父关掉时，子开关仍然可以单独把"按值清扫"这一步打开。
     */
    private static boolean enabled(LivingEntity target, @Nullable Player actor, String reason) {
        if (target == null) {
            return false;
        }
        if (!AttackOptions.reflectionZeroing() && !AttackOptions.blindZeroing()) {
            ModLog.attack("ZeroingChain 跳过：反射清零与无差别清扫都关闭", actor, target, "来源=" + reason);
            return false;
        }
        return true;
    }

    private static void zeroChannelsInternal(LivingEntity target, @Nullable Player actor, String reason) {
        if (!AttackOptions.blindZeroing() && !AttackOptions.reflectionZeroing()) {
            ModLog.attack("ZeroingChain 跳过无差别清零：开关关闭", actor, target, "来源=" + reason);
            return;
        }
        boolean synched = ReflectionHelper.scanAndZeroSynchedData(target);
        boolean fields = ReflectionHelper.zeroStateFields(target);
        ModLog.attack("ZeroingChain 反射清零", actor, target,
                "来源=" + reason + " 同步数据=" + synched + " 状态字段=" + fields);
    }
}
