package cn.autoforged.star_sword_mod_1785589476.helper;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;

import java.util.UUID;

/**
 * <b>存在性权威（E0）的服务端落点</b>：把"谁应该存在、身份是谁、最后合法状态"记进
 * {@link ExistenceLedger}，供 {@code ProtectedEntityWatchdog} 做"合法离场闸门"与"按预期恢复"。
 *
 * <h2>为什么枚举源要变成它</h2>
 * <p>旧看门狗只从 {@code PlayerList.getPlayers()} 枚举。对手把玩家从玩家列表里摘掉后，
 * 看门狗就再也看不到这个玩家（设计稿 §1 的"枚举源单一"缺口）。权威表按 UUID 记录实例引用，
 * 即使玩家掉出玩家列表，只要实例还没被 GC、权威表仍认为"应该存在"，就能继续巡检/恢复。
 *
 * <h2>合法离场（expected=false）的置位点（必须成对）</h2>
 * <ul>
 *   <li>置 false：退服 / 踢出（{@code ModForgeEvents.onPlayerLoggedOut}）、换维度/重生清理
 *       （{@code PlayerEvent.Clone} 的旧实体）；</li>
 *   <li>置 true：登录（{@code onPlayerLoggedIn}）、重生/换维度完成（{@code PlayerEvent.Clone} 的新实体）。</li>
 * </ul>
 * <p>漏置 false → 合法离场会被当成"被抹除"去恢复（制造幽灵实体）；
 * 漏置 true → 玩家重登后永远不会被恢复。两边都必须写，判据只写一份（本节）。
 */
public final class ExistenceAuthority {

    private static final ExistenceLedger LEDGER = new ExistenceLedger();

    private static volatile int instanceChangeLogged;

    private ExistenceAuthority() {
    }

    /** 每个服务端 tick 观测一次（玩家仍在玩家列表里时调用）。返回权威记录，可能为 null。 */
    public static ExistenceLedger.Entry observe(ServerPlayer player, long tick) {
        if (player == null) {
            return null;
        }
        String dimension = "";
        String pose = "";
        try {
            dimension = player.level().dimension().location().toString();
            pose = player.getPose().name();
        } catch (Throwable ignored) {
            // 读不到维度/姿态不影响"存在性"判定
        }
        ExistenceLedger.Entry entry = LEDGER.observe(player.getUUID(), player, dimension,
                player.getX(), player.getY(), player.getZ(), pose, tick);
        if (entry != null && entry.consumeInstanceChanged()) {
            // 未知来源的实例替换：合法替换走 markReplaced，不会到这里。
            if (instanceChangeLogged < 20) {
                instanceChangeLogged++;
                ModLog.defense("ExistenceAuthority[层=存在性权威] 同 UUID 实例被替换（未声明来源）",
                        player, "替换次数=" + entry.replacements() + " " + LEDGER.describe());
            }
        }
        return entry;
    }

    /** 结构完好时刷新"最后合法状态"（由看门狗在 CONSISTENT 时调用）。 */
    public static void markStructurallyValid(UUID uuid, long tick) {
        LEDGER.markStructurallyValid(uuid, tick);
    }

    /** 合法离场：退服/踢出/换维度/重生清理。 */
    public static void markLeaving(Player player, String reason) {
        if (player == null) {
            return;
        }
        LEDGER.markExpected(player.getUUID(), false, reason);
    }

    /** 登录/重生/换维度完成：恢复"应该存在"，并把身份平移到新实例。 */
    public static void markPresent(Player player, long tick) {
        if (player == null) {
            return;
        }
        LEDGER.onReplaced(player.getUUID(), player, tick);
    }

    /** 玩家换了实体实例（{@code PlayerEvent.Clone}）：权威记录平移到新实例，不算异常替换。 */
    public static void markReplaced(Player previous, Player current, long tick) {
        if (previous == null && current == null) {
            return;
        }
        Player target = current != null ? current : previous;
        LEDGER.onReplaced(target.getUUID(), current != null ? current : previous, tick);
    }

    /**
     * native 侧备份灌回（抗篡改）：重新标记"该玩家应该存在、实例是它"。
     *
     * <p>调用方必须自己确认"仍是真实在线会话"（连接在、PlayerList 认它），否则会把旧壳复活。
     */
    public static void recoverFromNative(ServerPlayer player) {
        if (player == null) {
            return;
        }
        LEDGER.recoverExpected(player.getUUID(), player);
    }

    /** 当前是否是"应该存在"的玩家。未登记返回 false（调用方应先用 observe 建立登记）。 */
    public static boolean isExpected(UUID uuid) {
        return LEDGER.isExpected(uuid);
    }

    /** 权威表持有的实例引用（可能是旧实例/已成"旧壳"，调用方必须再读结构确认）。 */
    public static Object instance(UUID uuid) {
        ExistenceLedger.Entry entry = LEDGER.get(uuid);
        return entry == null ? null : entry.identity();
    }

    /** 最后合法状态快照（恢复定位用；表被清空时返回 null）。 */
    public static ExistenceLedger.Snapshot snapshot(UUID uuid) {
        return LEDGER.snapshot(uuid);
    }

    /** 应该存在、但本轮可能掉出玩家列表的 UUID 列表。 */
    public static java.util.List<UUID> expectedIds() {
        return LEDGER.expectedIds();
    }

    /** 合法离场、且最后观测时间早于 {@code olderThanTick} 的 UUID（看门狗清理记录用）。 */
    public static java.util.List<UUID> departedIds(long olderThanTick) {
        return LEDGER.departedIds(olderThanTick);
    }

    /** 记录一次恢复（限频/统计）。 */
    public static void noteRecovery(UUID uuid, long tick) {
        LEDGER.markRecovery(uuid, tick);
    }

    /** 记录一轮"应该存在但没观测到"（玩家列表被摘的早期信号）。 */
    public static void noteMissing(UUID uuid) {
        LEDGER.markMissing(uuid);
    }

    public static void forget(UUID uuid) {
        LEDGER.forget(uuid);
    }

    public static String describe() {
        return LEDGER.describe();
    }

    /** 停机/换存档清理（权威表只与本次运行相关）。 */
    public static void clearAll() {
        LEDGER.clear();
        instanceChangeLogged = 0;
    }
}
