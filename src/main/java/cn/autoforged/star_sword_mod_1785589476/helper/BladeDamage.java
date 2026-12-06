package cn.autoforged.star_sword_mod_1785589476.helper;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;

import java.util.UUID;

/**
 * 星辉剑「本身的攻击力」的运行期落地：把面板上的数值变成玩家身上的
 * {@code ATTACK_DAMAGE} 瞬态 modifier。
 *
 * <h2>为什么用玩家 modifier，而不是改物品属性</h2>
 * <p>物品的属性 modifier 是<b>全局共享</b>的（同一个 {@code Item} 实例，所有玩家、所有副本）。
 * 而面板上的数值是<b>按玩家</b>的，直接改物品属性会让"我调了 20，你手里那把也变成 20"。
 * 因此物品只提供一个默认值（{@link AttackOptions#bladeDamageDefault()}），
 * 每个玩家的差额由这里以<b>瞬态</b> modifier 补上：
 *
 * <pre>
 *   最终攻击力 = 玩家基础 1 + 物品默认值 + (本玩家配置值 − 物品默认值)
 *              = 1 + 本玩家配置值
 * </pre>
 *
 * <p>瞬态 modifier（{@code addTransientModifier}）不会被写进存档，也不参与 {@code save}/{@code load}，
 * 所以它必须每 tick 校准一次——这正是本类 {@link #serverTick(ServerPlayer)} 的职责。
 *
 * <h2>边界</h2>
 * <ul>
 *   <li>只在<b>手持</b>星辉剑时挂；换手/收起来立刻摘掉，不污染其它武器的手感；</li>
 *   <li>数值没有变化时不碰属性（避免每 tick 触发一次属性重算与同步包）；</li>
 *   <li>任何异常只记日志，绝不影响 tick。</li>
 * </ul>
 */
public final class BladeDamage {

    /** 固定 UUID：同一个玩家身上只允许存在一份，方便"改值"时原地替换。 */
    private static final UUID MODIFIER_ID = UUID.fromString("9b1f4d0e-5c1a-4a72-9a3b-0c5d7e8f1a20");

    /** modifier 名字（日志与调试用）。 */
    private static final String MODIFIER_NAME = "star_sword_blade_damage";

    private BladeDamage() {
    }

    /** 服务端每 tick 校准一次：手持就补齐差额，不手持就摘掉。 */
    public static void serverTick(ServerPlayer player) {
        if (player == null) {
            return;
        }
        try {
            AttributeInstance attribute = player.getAttribute(Attributes.ATTACK_DAMAGE);
            if (attribute == null) {
                return;
            }
            if (!ModConstants.isHoldingSword(player)) {
                if (attribute.getModifier(MODIFIER_ID) != null) {
                    attribute.removeModifier(MODIFIER_ID);
                }
                return;
            }
            double delta = AttackOptions.bladeDamage(player.getUUID())
                    - AttackOptions.bladeDamageDefault();
            AttributeModifier existing = attribute.getModifier(MODIFIER_ID);
            if (existing != null && Math.abs(existing.getAmount() - delta) < 1.0E-4D) {
                return;
            }
            if (existing != null) {
                attribute.removeModifier(MODIFIER_ID);
            }
            if (Math.abs(delta) < 1.0E-4D) {
                return;
            }
            attribute.addTransientModifier(new AttributeModifier(
                    MODIFIER_ID, MODIFIER_NAME, delta, AttributeModifier.Operation.ADDITION));
            ModLog.log(ModLog.ATTACK, "BladeDamage 校准 玩家=" + player.getUUID()
                    + " 剑攻击力=" + AttackOptions.bladeDamage(player.getUUID())
                    + " 差额=" + delta);
        } catch (Throwable t) {
            ModLog.log(ModLog.ATTACK, "BladeDamage 校准失败，本 tick 跳过 | 异常=" + t);
        }
    }

    /** 玩家登出时清掉残留（防御性：瞬态 modifier 本来会随实体卸载消失）。 */
    public static void forget(ServerPlayer player) {
        if (player == null) {
            return;
        }
        try {
            AttributeInstance attribute = player.getAttribute(Attributes.ATTACK_DAMAGE);
            if (attribute != null && attribute.getModifier(MODIFIER_ID) != null) {
                attribute.removeModifier(MODIFIER_ID);
            }
        } catch (Throwable ignored) {
            // 不掉线也要能登出
        }
    }
}
