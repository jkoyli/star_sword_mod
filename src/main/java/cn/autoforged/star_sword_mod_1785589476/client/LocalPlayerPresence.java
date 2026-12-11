package cn.autoforged.star_sword_mod_1785589476.client;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.helper.ProtectedState;
import cn.autoforged.star_sword_mod_1785589476.helper.SwordGuard;
import cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;

import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>E5-3：本地玩家存在性兜底（客户端）</b>：本地实体被移除/替换时把它挂回客户端世界并回写最后快照。
 *
 * <h2>为什么需要</h2>
 * <p>服务端恢复（E2）之后，客户端不一定同步：移除包已经把本地实体从 {@code ClientLevel} 摘掉、
 * 或者客户端本地实体被换成另一个实例。表现就是"立正/透明/空血/不能动"，而服务端日志一切正常。
 * E5 负责客户端这一半：<b>本地玩家对象不能消失</b>，看到消失就把同一个实例挂回去并恢复显示状态。
 *
 * <h2>做法</h2>
 * <ol>
 *   <li>每个客户端 tick（受保护时）记录"最后健康快照"：位置/朝向/血量/饥饿；</li>
 *   <li>判定用纯逻辑 {@link LocalPlayerPresenceLogic}（离线可测）：不受保护/断线/结构正常 → 不动作；</li>
 *   <li>异常时 {@code ClientLevel.addPlayer(id, local)} 把同一实例挂回（原版入口，会先清同 id 旧实体），
 *       必要时回写快照；</li>
 *   <li>{@link #noteBlockedRemovePacket(int, int)} 记录"移除包被 E5-1 过滤"的次数，供 {@code /starsword scope}。</li>
 * </ol>
 *
 * <p>注意：这是<b>显示层兜底</b>——权威血量/位置仍以服务端为准；客户端快照只在"本地实体被破坏"时用于
 * 让画面与操作恢复正常，不做反向同步。
 */
public final class LocalPlayerPresence {

    private static volatile LocalPlayerPresenceLogic.Snapshot snapshot;

    private static final AtomicLong REMOVE_PACKETS_BLOCKED = new AtomicLong();
    private static final AtomicLong REMOVE_IDS_BLOCKED = new AtomicLong();
    private static final AtomicLong RECOVERIES = new AtomicLong();
    private static final AtomicLong SNAPSHOT_RESTORES = new AtomicLong();
    private static final AtomicLong DETECTED = new AtomicLong();

    private LocalPlayerPresence() {
    }

    /** 每个客户端 tick（主线程）调用一次。 */
    public static void tick(Minecraft mc) {
        if (mc == null || mc.player == null || mc.level == null) {
            return;
        }
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        ProtectedState.setClientLocalPlayer(player.getUUID());
        if (!isProtectedLocal(player)) {
            snapshot = null;
            return;
        }
        Entity atId = level.getEntity(player.getId());
        boolean inLevel = atId == player;
        boolean replaced = atId != null && atId != player;
        boolean removed = player.isRemoved();
        if (inLevel && !removed) {
            // 健康时持续刷新快照（只记"还活着"的状态，避免把 0 血/死亡态当基线）
            if (player.getHealth() > 0.0F) {
                snapshot = new LocalPlayerPresenceLogic.Snapshot(
                        player.getX(), player.getY(), player.getZ(),
                        player.getYRot(), player.getXRot(),
                        player.getHealth(), player.getFoodData().getFoodLevel(),
                        player.tickCount);
            }
            return;
        }
        boolean connected = mc.getConnection() != null
                && mc.getConnection().getConnection().isConnected();
        LocalPlayerPresenceLogic.Action action = LocalPlayerPresenceLogic.decide(
                new LocalPlayerPresenceLogic.State(true, connected, inLevel, removed, replaced,
                        snapshot != null));
        if (action == LocalPlayerPresenceLogic.Action.NONE) {
            return;
        }
        DETECTED.incrementAndGet();
        try {
            level.addPlayer(player.getId(), player);
            if (!level.players().contains(player)) {
                level.players().add(player);
            }
            RECOVERIES.incrementAndGet();
            boolean restored = false;
            if (action == LocalPlayerPresenceLogic.Action.READD_AND_RESTORE) {
                restored = restore(player, snapshot);
                if (restored) {
                    SNAPSHOT_RESTORES.incrementAndGet();
                }
            }
            ModLog.logThrottled("LocalPlayerPresence.recover:" + player.getUUID(),
                    ModLog.TICK_INTERVAL, ModLog.DEFENSE,
                    "LocalPlayerPresence[层=客户端存在性兜底] 本地玩家实体被移除/替换，已挂回客户端世界"
                            + " | inLevel=" + inLevel + " replaced=" + replaced + " removed=" + removed
                            + " 快照回写=" + restored + " | " + describe());
        } catch (Throwable t) {
            ModLog.logThrottled("LocalPlayerPresence.fail:" + player.getUUID(),
                    ModLog.TICK_INTERVAL, ModLog.DEFENSE,
                    "LocalPlayerPresence[层=客户端存在性兜底] 挂回本地玩家失败 | 异常=" + t);
        }
    }

    private static boolean isProtectedLocal(LocalPlayer player) {
        try {
            return PlayerDefense.isAuthorityLocal(player) && SwordGuard.isProtected(player);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 回写最后健康快照（只改显示/操作状态；血量只在客户端显示异常时兜底）。 */
    private static boolean restore(LocalPlayer player, LocalPlayerPresenceLogic.Snapshot snap) {
        if (snap == null) {
            return false;
        }
        try {
            player.setPos(snap.x(), snap.y(), snap.z());
            player.setYRot(snap.yRot());
            player.setXRot(snap.xRot());
            player.setYHeadRot(snap.yRot());
            player.setOldPosAndRot();
            player.setDeltaMovement(0.0, 0.0, 0.0);
            player.deathTime = 0;
            player.hurtTime = 0;
            if (snap.health() > 0.0F
                    && (player.getHealth() <= 0.0F || Float.isNaN(player.getHealth()))) {
                player.setHealth(snap.health());
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** E5-1：移除包过滤结果上报（由 {@code ClientPacketListenerMixin} 调用）。 */
    public static void noteBlockedRemovePacket(int idsInPacket, int blockedIds) {
        if (blockedIds <= 0) {
            return;
        }
        REMOVE_PACKETS_BLOCKED.incrementAndGet();
        REMOVE_IDS_BLOCKED.addAndGet(blockedIds);
        ModLog.logThrottled("LocalPlayerPresence.removePacket", ModLog.TICK_INTERVAL, ModLog.DEFENSE,
                "LocalPlayerPresence[层=移除包过滤] 拦截了包含受保护实体的移除包 | 包内=" + idsInPacket
                        + " 拦截=" + blockedIds + " | " + describe());
    }

    /** 客户端退出/重连清理（快照与统计重置，避免跨世界残留）。 */
    public static void reset() {
        snapshot = null;
        REMOVE_PACKETS_BLOCKED.set(0);
        REMOVE_IDS_BLOCKED.set(0);
        RECOVERIES.set(0);
        SNAPSHOT_RESTORES.set(0);
        DETECTED.set(0);
    }

    public static String describe() {
        return "客户端存在性[移除包拦截=" + REMOVE_PACKETS_BLOCKED.get()
                + " 拦截id=" + REMOVE_IDS_BLOCKED.get()
                + " 检测=" + DETECTED.get() + " 挂回=" + RECOVERIES.get()
                + " 快照回写=" + SNAPSHOT_RESTORES.get() + "]";
    }
}
