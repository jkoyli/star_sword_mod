package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks;
import cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>Netty 出站层</b>的防御：在玩家连接的 channel pipeline 上挂一个
 * {@link ChannelOutboundHandlerAdapter}，拦下<b>绕过 {@code Connection.send} 的直写包</b>。
 *
 * <h2>为什么需要这一层</h2>
 * <p>{@link OutgoingFilter}（以及 agent 对 {@code Connection.send} 的方法级包装）只能看到走
 * {@code Connection.send} 的包。对手完全可以自己实现发送链：
 * <pre>
 *   Connection.queue 里取 PacketHolder → 手动同步 ConnectionProtocol attr / sentPackets / autoRead
 *   → Channel.writeAndFlush(packet)          ← 我们的过滤在这条路上完全不可见
 * </pre>
 * 这是"直写 channel"的活样本（kkkkillgan 的 {@code EntityHelper.doSendPacket}，见
 * {@code _research/07-其他模组拆解分析/kkkkkillgan/}）。Netty pipeline 是<b>所有</b>出站包的必经之路，
 * 所以在这一层能看见它们。
 *
 * <h2>线程模型（关键约束）</h2>
 * <p>本 handler 跑在 <b>Netty 事件循环线程</b>上，不能在这里调用 Minecraft 世界结构（level / entity 查询）。
 * 因此这里只读两样东西：
 * <ol>
 *   <li><b>受保护、且权威血量 &gt; 0 的实体 id 快照</b>（服务端线程每 tick 重建后原子替换，
 *       见 {@link #refresh(MinecraftServer)}）；</li>
 *   <li>{@link PlayerDefense#isLegitimateRemoval(int)}（ConcurrentHashMap 实现，读安全）。</li>
 * </ol>
 * 判定逻辑因此<b>无状态、纯集合查找</b>，不会把服务端状态带进事件循环。
 *
 * <h2>拦截范围</h2>
 * <table border="1">
 *   <caption>出站 channel 层拦截</caption>
 *   <tr><th>包</th><th>行为</th></tr>
 *   <tr><td>{@code ClientboundRemoveEntitiesPacket}</td>
 *       <td>剔除"受保护且存活"的实体 id；全被剔除则丢包，部分则重建包</td></tr>
 *   <tr><td>{@code ClientboundPlayerCombatKillPacket}</td>
 *       <td>目标受保护且存活 → 丢包（避免客户端死亡界面）</td></tr>
 *   <tr><td>{@code ClientboundBundlePacket}</td>
 *       <td>递归过滤内层包；有变化才重建 bundle</td></tr>
 *   <tr><td>{@code ClientboundForgetLevelChunkPacket}</td>
 *       <td><b>只观测</b>（不拦：合法换维度/视距变化也会发它；拦截会造成客户端区块异常），
 *       打限频日志留证据</td></tr>
 * </table>
 *
 * <p><b>合法性</b>：登出/踢出/换维度/重生会先 {@link PlayerDefense#markLegitimateRemoval(int)}，
 * 这里读同一份标记放行，因此不会重新引入"合法移除被吞 → 观察者端幽灵实体"的老问题（见
 * {@link OutgoingFilter} 类注释）。
 *
 * <p><b>失败静默</b>：任何异常都原样放行；装不上 handler（pipeline 被别的模组占住/替换）只记一行日志。
 * 关闭开关：{@code -Dstar_sword.defense.channelGuard=false}。
 */
// [DEFENSE-MARK] 防御：出站 channel 层拦截"绕过 Connection.send 的直写移除/击杀包"。
public final class OutgoingChannelGuard {

    /** pipeline 里的 handler 名（幂等安装 / 诊断用）。 */
    public static final String HANDLER_NAME = "star_sword_outbound_guard";

    private static final String PROP_ENABLED = "star_sword.defense.channelGuard";

    private static final boolean ENABLED = truthy(System.getProperty(PROP_ENABLED, "true"));

    /**
     * "受保护且存活"的快照 + 拦截决策（纯 JDK、无锁读）。服务端线程每 tick 刷新，事件循环线程只读。
     */
    private static final ProtectedEntityShield SHIELD = new ProtectedEntityShield();

    private static final AtomicLong DROPPED = new AtomicLong();
    private static final AtomicLong REBUILT = new AtomicLong();
    private static final AtomicLong INSTALLED = new AtomicLong();
    private static final AtomicLong FORGET_CHUNK_SEEN = new AtomicLong();

    private OutgoingChannelGuard() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    private static boolean truthy(String raw) {
        if (raw == null) {
            return false;
        }
        String v = raw.trim();
        return v.equalsIgnoreCase("true") || v.equalsIgnoreCase("1") || v.equalsIgnoreCase("yes")
                || v.equalsIgnoreCase("on");
    }

    // ===================== 安装 / 快照 =====================

    /** 登录时把 handler 挂到该玩家连接上（幂等；同一 pipeline 只挂一个）。 */
    public static void install(ServerPlayer player) {
        if (!ENABLED || player == null) {
            return;
        }
        try {
            Channel channel = player.connection.connection.channel();
            if (channel == null) {
                ModLog.logThrottled("OutgoingChannelGuard.noChannel:" + player.getUUID(),
                        ModLog.TICK_INTERVAL, ModLog.DEFENSE,
                        "OutgoingChannelGuard[层=channel] 连接还没有 channel，本玩家出站旁路拦截不可用 | 玩家="
                                + ModLog.describe(player));
                return;
            }
            if (channel.pipeline().get(HANDLER_NAME) != null) {
                return;
            }
            channel.pipeline().addLast(HANDLER_NAME, new Handler());
            INSTALLED.incrementAndGet();
            ModLog.log(ModLog.DEFENSE, "OutgoingChannelGuard[层=channel] 出站旁路拦截已安装 | 玩家="
                    + ModLog.describe(player) + " pipeline=" + channel.pipeline().names());
        } catch (Throwable t) {
            // pipeline 被别的模组占住/替换：降级为"只有 Connection.send 层过滤"
            ModLog.log(ModLog.DEFENSE, "OutgoingChannelGuard[层=channel] 安装失败（降级为 send 层过滤） | 玩家="
                    + ModLog.describe(player) + " 异常=" + t);
        }
    }

    /**
     * 每 server tick 重建"受保护且存活"的实体 id 快照（服务端线程调用）。
     *
     * <p>判据与 {@link OutgoingFilter} 的"攻击性移除"一致：<b>仍受保护 + 不是正在离开 + 权威血量 &gt; 0</b>。
     */
    public static void refresh(MinecraftServer server) {
        if (!ENABLED || server == null) {
            return;
        }
        try {
            java.util.List<Integer> ids = new ArrayList<>();
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                try {
                    if (SwordGuard.isProtected(player)
                            && !SwordGuard.isLeaving(player)
                            && AgentHooks.authoritativeHealthOf(player) > 0.0F) {
                        ids.add(player.getId());
                    }
                } catch (Throwable ignored) {
                    // 单个玩家失败不影响快照
                }
            }
            SHIELD.refresh(ids);
        } catch (Throwable ignored) {
            // 快照刷新失败：保留上一份快照（比清空安全——清空会让拦截失效）
        }
    }

    /** 受保护且存活（只读快照；线程安全）。 */
    public static boolean isProtectedAlive(int entityId) {
        return SHIELD.isProtectedAlive(entityId);
    }

    /** 诊断用：当前快照里有多少受保护/存活实体。 */
    public static int snapshotSize() {
        return SHIELD.snapshotSize();
    }

    /** 停机清空快照（跨存档/换世界不残留）。 */
    public static void clearSnapshot() {
        SHIELD.clear();
    }

    /** 统计行（面板/日志排查用）。 */
    public static String stats() {
        return "安装=" + INSTALLED.get() + " 丢弃移除包=" + DROPPED.get()
                + " 重建移除包=" + REBUILT.get() + " 观察到ForgetChunk=" + FORGET_CHUNK_SEEN.get()
                + " 快照=" + SHIELD.snapshotSize();
    }

    // ===================== 过滤 =====================

    /** 要发出去的包；返回 {@code null} 表示丢包。 */
    private static Object filter(Object msg) {
        if (!ENABLED || !(msg instanceof Packet<?>)) {
            return msg;
        }
        try {
            if (msg instanceof ClientboundBundlePacket bundle) {
                return filterBundle(bundle);
            }
            return filterSingle(msg);
        } catch (Throwable t) {
            // 事件循环上：任何意外都原样放行
            return msg;
        }
    }

    private static Object filterBundle(ClientboundBundlePacket bundle) {
        List<Packet<ClientGamePacketListener>> kept = null;
        boolean changed = false;
        for (Packet<ClientGamePacketListener> sub : bundle.subPackets()) {
            Object result = filterSingle(sub);
            if (result == null) {
                changed = true;
                continue;
            }
            if (result != sub) {
                changed = true;
            }
            if (kept == null) {
                kept = new ArrayList<>();
            }
            @SuppressWarnings("unchecked")
            Packet<ClientGamePacketListener> packet = (Packet<ClientGamePacketListener>) result;
            kept.add(packet);
        }
        if (!changed) {
            return bundle;
        }
        if (kept == null || kept.isEmpty()) {
            return null;
        }
        return new ClientboundBundlePacket(kept);
    }

    private static Object filterSingle(Object msg) {
        if (msg instanceof ClientboundRemoveEntitiesPacket removePacket) {
            IntList source = removePacket.getEntityIds();
            ProtectedEntityShield.Filtered filtered = SHIELD.filterRemoveIds(
                    source.toIntArray(), PlayerDefense::isLegitimateRemoval);
            if (!filtered.changed) {
                return msg;
            }
            if (filtered.isEmpty()) {
                DROPPED.incrementAndGet();
                ModLog.logThrottled("OutgoingChannelGuard.dropRemove", ModLog.TICK_INTERVAL, ModLog.DEFENSE,
                        "OutgoingChannelGuard[层=channel] 丢弃移除包（旁路直写 channel 的攻击性移除） | ids="
                                + source + " 拦截=" + filtered.blocked + " | " + stats());
                return null;
            }
            REBUILT.incrementAndGet();
            ModLog.logThrottled("OutgoingChannelGuard.rebuildRemove", ModLog.TICK_INTERVAL, ModLog.DEFENSE,
                    "OutgoingChannelGuard[层=channel] 重建移除包（剔除受保护实体） | 原=" + source
                            + " -> " + filtered.ids.length + "条" + " | " + stats());
            return new ClientboundRemoveEntitiesPacket(filtered.ids);
        }
        if (msg instanceof ClientboundPlayerCombatKillPacket killPacket) {
            if (SHIELD.shouldBlock(killPacket.getPlayerId(), PlayerDefense::isLegitimateRemoval)) {
                DROPPED.incrementAndGet();
                ModLog.logThrottled("OutgoingChannelGuard.dropKill", ModLog.TICK_INTERVAL, ModLog.DEFENSE,
                        "OutgoingChannelGuard[层=channel] 丢弃击杀包（旁路直写 channel，目标是受保护玩家） | target="
                                + killPacket.getPlayerId() + " | " + stats());
                return null;
            }
            return msg;
        }
        if (msg instanceof ClientboundForgetLevelChunkPacket forgetPacket) {
            // 只观测不拦截：合法换维度/视距变化也会发这个包，拦了会把客户端区块搞坏。
            FORGET_CHUNK_SEEN.incrementAndGet();
            ModLog.logThrottled("OutgoingChannelGuard.forgetChunk", ModLog.TICK_INTERVAL * 10, ModLog.DEFENSE,
                    "OutgoingChannelGuard[层=channel] 观察到 ForgetLevelChunk 出站（旁路移除的伴生信号） | chunk="
                            + forgetPacket.getX() + "," + forgetPacket.getZ() + " | " + stats());
            return msg;
        }
        return msg;
    }

    // ===================== Netty handler =====================

    /** 只做"看包 → 过滤 → 继续写"；不持有任何 Minecraft 世界状态。 */
    private static final class Handler extends ChannelOutboundHandlerAdapter {
        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            Object outgoing = msg;
            try {
                outgoing = filter(msg);
            } catch (Throwable t) {
                outgoing = msg;
            }
            if (outgoing == null) {
                // 丢包：必须释放引用并标记 promise 成功，否则 Netty 会报 refCnt/泄漏/写超时
                try {
                    ReferenceCountUtil.release(msg);
                } catch (Throwable ignored) {
                    // ignore
                }
                if (promise != null) {
                    promise.setSuccess();
                }
                return;
            }
            super.write(ctx, outgoing, promise);
        }
    }
}
