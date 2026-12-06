package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks;
import cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense;
import cn.autoforged.star_sword_mod_1785589476.util.ReflectionHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;

import java.util.ArrayList;
import java.util.List;

/**
 * 发包侧接管：包离开服务端之前<b>精确</b>改写血量显示，或（默认仅在“真正的攻击性移除”时）
 * 拦截针对受保护玩家的移除/击杀包。
 *
 * <h2>这一层只做“显示对齐”，不做“投递语义”</h2>
 * <p>旧实现把“受保护”当成丢包判据：只要目标背包里有星辉剑就丢弃 {@code ClientboundRemoveEntitiesPacket}。
 * 但玩家<b>正常退服</b>时，{@code PlayerList.remove} 先广播移除包、后把他从玩家列表摘掉，此刻背包还在、
 * 仍被判“受保护”，于是<b>合法移除包</b>被整包丢弃，观察者端产生幽灵实体（实测日志：
 * {@code OutgoingFilter ... 丢弃实体移除包 ... ids=[190]} 紧随玩家退服）。
 *
 * <p>现在默认使用 {@link RemovalGuardMode#LEGIT_ONLY}：只有同时满足
 * <b>目标仍受保护 + 有有效权威血量 + 不是合法移除/下线</b> 时才拦截。合法退服、踢出、换维度、重生
 * 都会被 {@link PlayerDefense#markLegitimateRemoval(int)} 标记后放行，因此不再产生幽灵；
 * 而“对手直接构造移除/击杀包硬删受保护玩家”的止损能力保留。
 *
 * <h2>可配置</h2>
 * <table border="1">
 *   <caption>出站拦截模式</caption>
 *   <tr><th>取值</th><th>行为</th></tr>
 *   <tr><td>{@code legit-only}（默认）</td><td>只拦“攻击性移除/击杀”，合法移除放行</td></tr>
 *   <tr><td>{@code legacy}</td><td>旧行为：受保护就拦（单机对抗测试用；会重新产生幽灵，<b>默认关闭</b>）</td></tr>
 *   <tr><td>{@code off}</td><td>完全不拦截</td></tr>
 * </table>
 *
 * <p><b>为什么默认关闭 {@code legacy}：</b>它无法区分“对手硬删”与“玩家正常退服”，而两者在发包层
 * 拿到的是同一种只带实体 id 的包；在多人环境里必然把合法移除一起吞掉（幽灵实体的直接原因）。
 * 需要旧语义时用 {@code -Dstar_sword.outbound.removalGuard=legacy} 显式打开。
 *
 * <p>血量改写也收窄为<b>只改血量 accessor 那一项</b>：旧实现会把这个数据包里所有低于权威值的 FLOAT 项
 * （吸收量、其它模组的浮点通道）都改成血量值，属于跨模组数据污染。其它 FLOAT 项现在原样通过。
 *
 * <p>边界：只覆盖 {@code Connection.send}。直接 {@code channel.writeAndFlush(...)}、或者把包
 * 塞进 {@code ClientboundBundlePacket} 的内层，都会绕过本过滤。
 */
// [DEFENSE-MARK] 防御：发包侧精确纠正血量显示；默认只拦“攻击性移除/击杀”。
public final class OutgoingFilter {

    /** 出站移除/击杀拦截模式。 */
    public enum RemovalGuardMode {
        /** 只拦“目标仍受保护 + 有权威血量 + 非法移除”的攻击性包（默认）。 */
        LEGIT_ONLY,
        /** 旧行为：受保护就拦（单机对抗测试用；多人会吞掉合法移除，见类注释）。 */
        LEGACY,
        /** 完全不拦截移除/击杀包。 */
        OFF
    }

    private static final RemovalGuardMode MODE = resolveMode();

    private OutgoingFilter() {
    }

    private static RemovalGuardMode resolveMode() {
        String raw = System.getProperty("star_sword.outbound.removalGuard", "legit-only");
        String value = raw == null ? "" : raw.trim();
        if ("off".equalsIgnoreCase(value) || "none".equalsIgnoreCase(value)) {
            return RemovalGuardMode.OFF;
        }
        if ("legacy".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value)
                || "true".equalsIgnoreCase(value)) {
            return RemovalGuardMode.LEGACY;
        }
        return RemovalGuardMode.LEGIT_ONLY;
    }

    /** 当前模式（诊断用）。 */
    public static String modeName() {
        return MODE.name().toLowerCase(java.util.Locale.ROOT);
    }

    /** 供注入代码调用：返回要真正发出去的包；返回 {@code null} 表示<b>丢包</b>（仅在拦截模式下）。 */
    // [DEFENSE-MARK] 防御：发包侧纠正血量 / 拦截攻击性移除与击杀包。
    public static Object filterOutgoing(Object connection, Object packet) {
        try {
            return computeFilterOutgoing(connection, packet);
        } catch (Throwable t) {
            // 这一层跑在发包路径上：任何意外都必须放行原包，绝不把异常带进 Connection.send。
            ModLog.health("OutgoingFilter 处理包失败，原样放行", null,
                    "包=" + (packet == null ? "null" : packet.getClass().getName()) + " 异常=" + t);
            return packet;
        }
    }

    private static Object computeFilterOutgoing(Object connection, Object packet) {
        if (!(connection instanceof Connection conn) || !(packet instanceof Packet<?> original)) {
            return packet;
        }
        if (original instanceof ClientboundSetHealthPacket healthPacket) {
            Player recipient = recipientOf(conn);
            if (recipient == null) {
                return packet;
            }
            float authoritative = AgentHooks.authoritativeHealthOf(recipient);
            if (Float.isNaN(authoritative)) {
                return packet;
            }
            if (ModLog.ENABLED) {
                ModLog.healthThrottled("OutgoingFilter.health:" + recipient.getUUID(),
                        ModLog.TICK_INTERVAL,
                        "OutgoingFilter[层=Connection.send] 观察到血量包", recipient,
                        "包内=" + healthPacket.getHealth() + " 权威=" + authoritative);
            }
            if (healthPacket.getHealth() == authoritative) {
                return packet;
            }
            ModLog.health("OutgoingFilter 改写血量包", recipient,
                    "原=" + healthPacket.getHealth() + " -> " + authoritative);
            return new ClientboundSetHealthPacket(authoritative,
                    healthPacket.getFood(), healthPacket.getSaturation());
        }

        if (original instanceof ClientboundSetEntityDataPacket dataPacket) {
            Player recipient = recipientOf(conn);
            if (recipient == null) {
                return packet;
            }
            Entity subject = recipient.level().getEntity(dataPacket.id());
            if (!(subject instanceof Player tracked)) {
                return packet;
            }
            float authoritative = AgentHooks.authoritativeHealthOf(tracked);
            if (Float.isNaN(authoritative)) {
                return packet;
            }
            List<SynchedEntityData.DataValue<?>> rewritten =
                    rewriteHealthItem(dataPacket.packedItems(), authoritative);
            if (rewritten == null) {
                return packet;
            }
            if (ModLog.ENABLED) {
                ModLog.healthThrottled("OutgoingFilter.entitydata:" + tracked.getUUID(),
                        ModLog.TICK_INTERVAL,
                        "OutgoingFilter[层=Connection.send] 改写实体数据包里的血量项", tracked,
                        "权威=" + authoritative);
            }
            return new ClientboundSetEntityDataPacket(dataPacket.id(), rewritten);
        }

        // 止损 1：实体移除包——默认只拦“攻击性移除”，合法移除（登出/踢出/换维度/重生）放行。
        if (original instanceof ClientboundRemoveEntitiesPacket removePacket) {
            if (MODE == RemovalGuardMode.OFF) {
                return packet;
            }
            Player recipient = recipientOf(conn);
            if (recipient == null) {
                return packet;
            }
            IntList source = removePacket.getEntityIds();
            IntList kept = new IntArrayList(source.size());
            boolean removedAny = false;
            for (int i = 0; i < source.size(); i++) {
                int entityId = source.getInt(i);
                if (shouldBlockRemoval(recipient, entityId)) {
                    removedAny = true;
                } else {
                    kept.add(entityId);
                }
            }
            if (!removedAny) {
                return packet;
            }
            if (kept.isEmpty()) {
                if (ModLog.ENABLED) {
                    ModLog.defenseThrottled("OutgoingFilter.removeEntities.drop:" + recipient.getUUID(),
                            ModLog.TICK_INTERVAL,
                            "OutgoingFilter[层=Connection.send] 丢弃实体移除包（攻击性移除受保护玩家）",
                            recipient, "ids=" + source);
                }
                return null;
            }
            if (ModLog.ENABLED) {
                ModLog.defenseThrottled("OutgoingFilter.removeEntities.rebuild:" + recipient.getUUID(),
                        ModLog.TICK_INTERVAL,
                        "OutgoingFilter[层=Connection.send] 重建实体移除包（剔除攻击性移除）",
                        recipient, "原=" + source + " -> " + kept);
            }
            return new ClientboundRemoveEntitiesPacket(kept);
        }

        // 止损 2：击杀包——默认只拦“目标仍受保护 + 有权威血量 + 非法死亡”。
        if (original instanceof ClientboundPlayerCombatKillPacket killPacket) {
            if (MODE == RemovalGuardMode.OFF) {
                return packet;
            }
            Player recipient = recipientOf(conn);
            if (recipient == null) {
                return packet;
            }
            if (!shouldBlockKill(recipient, killPacket.getPlayerId())) {
                return packet;
            }
            if (ModLog.ENABLED) {
                ModLog.defenseThrottled("OutgoingFilter.combatKill.drop:" + recipient.getUUID(),
                        ModLog.TICK_INTERVAL,
                        "OutgoingFilter[层=Connection.send] 丢弃击杀包（目标是受保护玩家）",
                        recipient, "targetId=" + killPacket.getPlayerId());
            }
            return null;
        }
        return packet;
    }

    /** 只替换“血量 accessor 对应的那一项”，其它 FLOAT 项原样保留；无变化返回 null。 */
    private static List<SynchedEntityData.DataValue<?>> rewriteHealthItem(
            List<SynchedEntityData.DataValue<?>> items, float authoritative) {
        if (items == null || items.isEmpty()) {
            return null;
        }
        EntityDataAccessor<Float> healthKey = ReflectionHelper.healthDataAccessor();
        if (healthKey == null) {
            return null;
        }
        int healthId = healthKey.getId();
        List<SynchedEntityData.DataValue<?>> out = null;
        for (int i = 0; i < items.size(); i++) {
            SynchedEntityData.DataValue<?> item = items.get(i);
            if (item.id() != healthId
                    || !(item.value() instanceof Float value)
                    || Float.isNaN(value) || Float.isInfinite(value)
                    || value >= authoritative) {
                if (out != null) {
                    out.add(item);
                }
                continue;
            }
            if (out == null) {
                out = new ArrayList<>(items.size());
                out.addAll(items.subList(0, i));
            }
            @SuppressWarnings({"unchecked", "rawtypes"})
            SynchedEntityData.DataValue<?> replacement = new SynchedEntityData.DataValue(
                    item.id(), item.serializer(), authoritative);
            out.add(replacement);
        }
        return out;
    }

    /** 这次移除是否属于“攻击性移除”（默认模式要求：仍受保护 + 有权威血量 + 非合法移除）。 */
    private static boolean shouldBlockRemoval(Player recipient, int entityId) {
        if (!isProtectedPlayer(recipient, entityId)) {
            return false;
        }
        if (MODE == RemovalGuardMode.LEGACY) {
            return true;
        }
        if (PlayerDefense.isLegitimateRemoval(entityId)) {
            // 登出/踢出/换维度/重生的合法移除：必须放行，否则客户端留下幽灵实体。
            return false;
        }
        Player target = findPlayerById(recipient, entityId);
        return target != null && AgentHooks.authoritativeHealthOf(target) > 0.0F;
    }

    /** 这次击杀包是否属于“攻击性击杀”。 */
    private static boolean shouldBlockKill(Player recipient, int entityId) {
        if (!isProtectedPlayer(recipient, entityId)) {
            return false;
        }
        if (MODE == RemovalGuardMode.LEGACY) {
            return true;
        }
        if (PlayerDefense.isLegitimateRemoval(entityId)) {
            return false;
        }
        Player target = findPlayerById(recipient, entityId);
        return target != null && AgentHooks.authoritativeHealthOf(target) > 0.0F;
    }

    /** 只把“真实的受保护玩家”当作拦截对象，绝不碰其它实体。 */
    private static boolean isProtectedPlayer(Player recipient, int entityId) {
        Player target = findPlayerById(recipient, entityId);
        return target != null && SwordGuard.isProtected(target);
    }

    /** 按实体 id 反查受保护玩家：先比接收者自己，再扫玩家列表，最后回退 level。 */
    private static Player findPlayerById(Player recipient, int entityId) {
        if (recipient.getId() == entityId) {
            return recipient;
        }
        if (recipient.level() instanceof ServerLevel serverLevel) {
            for (var candidate : serverLevel.players()) {
                if (candidate.getId() == entityId) {
                    return candidate;
                }
            }
        }
        Entity entity = recipient.level().getEntity(entityId);
        return entity instanceof Player player ? player : null;
    }

    /** {@code Connection.getPacketListener()} → {@code ServerGamePacketListenerImpl.player}。 */
    private static Player recipientOf(Connection connection) {
        try {
            PacketListener listener = connection.getPacketListener();
            if (listener instanceof ServerGamePacketListenerImpl game) {
                return game.player;
            }
        } catch (Throwable ignored) {
            // 非玩家连接（握手/状态阶段）直接放行
        }
        return null;
    }
}
