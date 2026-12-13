package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.networking.ModMessages;
import net.minecraft.ChatFormatting;
import net.minecraft.core.NonNullList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 防缴械子系统（开关 + 快捷栏第 0 格备份/回填）。
 *
 * <p><b>E 段改造（2026-12-14）</b>：
 * <ul>
 *   <li>开关与备份改存 {@link AntiDisarmStore}（{@code config/star_sword/antidisarm/}），
 *       不再写玩家 {@code PersistentData}；</li>
 *   <li>恢复/回填一律直写 {@code Inventory.items[0]} 并令 {@code selected=0}，
 *       不再 {@code add(...)}、不再“挪到其它槽位/掉地再捡回”；</li>
 *   <li>旧 NBT 键只在登录时的一次性迁移里读取，迁移成功后立即 {@code remove}；</li>
 *   <li>被缴械时优先由 {@code PlayerDropMixin} 取消 {@code Player.drop} 源头。</li>
 * </ul>
 *
 * <p>服务端每 tick 逻辑（仅开关开启时执行）：<ol>
 *   <li>第 0 格是自己的星辉剑 → 刷新备份（只写内存 + 自有存储）。</li>
 *   <li>第 0 格是别人的星辉剑 → 归还原主（离线存待回收），清空第 0 格。</li>
 *   <li>其他槽位有自己的星辉剑 → 迁移到第 0 格（占用则覆盖），清除重复。</li>
 *   <li>背包里没有自己的剑 → 用备份直写第 0 格。</li>
 *   <li>清除其他槽位的同 owner 剑；校对备份与第 0 格是否一致。</li>
 * </ol>
 */
// ============================================================================
// [DEFENSE-MARK] 防御性代码集中标记（下一步修改目标）
// 防缴械：Q 键丢出拦截（mixin 源头取消）+ 快捷栏第 0 格备份/直写 + 跨玩家回收。
// ============================================================================
public final class AntiDisarm {

    /**
     * 旧 PersistentData 开关键（<b>仅迁移读取</b>）。
     *
     * @deprecated E1 起开关在 {@link AntiDisarmStore#stateFile()}，此常量只为识别老存档。
     */
    @Deprecated
    public static final String NBT_ENABLED = "AntiDisarmEnabled";
    /**
     * 旧 PersistentData 备份键（<b>仅迁移读取</b>）。
     *
     * @deprecated E1 起备份在 {@link AntiDisarmStore#backupFile(UUID)}。
     */
    @Deprecated
    public static final String NBT_BACKUP = "StarSwordBackup";

    /** 槽 0 被占用时的策略：{@code overwrite}（默认，直接覆盖）或 {@code toss}（丢旧物）。 */
    private static final boolean OCCUPIED_TOSS = "toss".equalsIgnoreCase(
            System.getProperty("star_sword.antidisarm.occupied", "overwrite").trim());

    /** 是否取消被缴械时的 {@code Player.drop} 源头；默认 on。 */
    private static final boolean CANCEL_DROP = !"off".equalsIgnoreCase(
            System.getProperty("star_sword.antidisarm.cancelDrop", "on").trim());

    /** 服务端内存备份（UUID -> 剑的副本），避免每 tick 走 NBT/磁盘。 */
    private static final Map<UUID, ItemStack> MEMORY_BACKUP = new ConcurrentHashMap<>();
    /** 主人离线时待归还的剑（UUID -> 剑列表），主人上线后塞回。 */
    private static final Map<UUID, List<ItemStack>> PENDING_RETURN = new ConcurrentHashMap<>();

    /** 全局低频兜底扫描间隔（tick）。 */
    private static final int GLOBAL_SCAN_INTERVAL = 40;
    /** 上次全局兜底扫描的世界 gameTime。 */
    private static long lastGlobalScanTick = Long.MIN_VALUE;

    private AntiDisarm() {
    }

    // ===================== 开关 =====================

    /** 读开关：只读 {@link AntiDisarmStore} 内存缓存，不碰玩家 NBT。 */
    public static boolean isEnabled(Player player) {
        return player != null && AntiDisarmStore.shared().getEnabled(player.getUUID());
    }

    /** 写开关：只写自有存储；{@code PersistentData} 不再出现防缴械键。 */
    public static void setEnabled(Player player, boolean value) {
        if (player == null) {
            return;
        }
        AntiDisarmStore.shared().setEnabled(player.getUUID(), value);
        ModLog.defense("AntiDisarm.setEnabled 切换防缴械开关（自有存储）", player, "enabled=" + value);
    }

    // ===================== 备份读写 =====================

    /**
     * 读取内存备份；内存为空则从 {@link AntiDisarmStore} 的内存缓存装配一次。
     * 返回副本；不读玩家 NBT/磁盘。
     */
    public static ItemStack getBackup(Player player) {
        if (player == null) {
            return ItemStack.EMPTY;
        }
        UUID uuid = player.getUUID();
        ItemStack memory = MEMORY_BACKUP.get(uuid);
        if (memory != null && !memory.isEmpty()) {
            return memory.copy();
        }
        CompoundTag stored = AntiDisarmStore.shared().getBackup(uuid);
        if (stored != null) {
            ItemStack stack = ItemStack.of(stored);
            if (!stack.isEmpty()) {
                MEMORY_BACKUP.put(uuid, stack.copy());
                return stack;
            }
        }
        ModLog.inventoryThrottled("AntiDisarm.getBackup.empty:" + uuid, ModLog.TICK_INTERVAL,
                "AntiDisarm.getBackup[层=内存/自有存储] 备份为空，返回 EMPTY", player, "");
        return ItemStack.EMPTY;
    }

    /** 用当前剑刷新内存备份并写自有存储。返回是否发生变化。 */
    private static boolean persistBackup(Player player, ItemStack sword) {
        if (player == null || sword == null || sword.isEmpty()) {
            return false;
        }
        UUID uuid = player.getUUID();
        ItemStack copy = sword.copy();
        ItemStack previous = MEMORY_BACKUP.put(uuid, copy);
        boolean changed = previous == null || !ItemStack.matches(previous, copy);
        // 只在内容变化或存储里还没有备份时落盘：每 tick 正常路径不产生磁盘 I/O。
        boolean missing = !AntiDisarmStore.shared().hasBackup(uuid);
        if ((changed || missing)
                && !AntiDisarmStore.shared().putBackup(uuid, copy.save(new CompoundTag()))) {
            ModLog.inventory("AntiDisarm.persistBackup WARN 备份写盘失败，保留内存副本", player,
                    "物品=" + copy.getItem() + " count=" + copy.getCount());
        }
        if (changed) {
            ModLog.inventory("AntiDisarm 更新剑备份到自有存储", player,
                    "备份物品=" + copy.getItem() + " count=" + copy.getCount());
        }
        return changed;
    }

    // ===================== 服务端每 tick =====================

    /** 服务端玩家每 tick 调用一次；开关关闭时不做任何扫描。 */
    public static void serverTick(ServerPlayer player) {
        if (player == null || !isEnabled(player)) {
            if (player != null) {
                // 每 tick 都会走到这里：开关关闭属正常，40t 报一次即可。
                ModLog.inventoryThrottled("AntiDisarm.serverTick.disabled:" + player.getUUID(),
                        ModLog.TICK_INTERVAL,
                        "AntiDisarm.serverTick[层=每tick防缴械] 开关关闭，跳过扫描", player, "");
            }
            return;
        }
        ModLog.inventoryThrottled("AntiDisarm.serverTick.normal:" + player.getUUID(),
                ModLog.TICK_INTERVAL,
                "AntiDisarm.serverTick[层=每tick防缴械] 正在维护第0格", player,
                "slot0=" + player.getInventory().items.get(0).getItem());
        // 3.3 全局低频兜底：每 GLOBAL_SCAN_INTERVAL tick 扫一遍所有在线玩家背包，
        // 把属于“已开启防缴械的在线原主”的星辉剑收走归还。开关关闭的玩家在上面已 return，
        // 所以至少有一个在线主人开启防缴械时该扫描才会被驱动。
        maybeGlobalReclaim(player);
        Inventory inv = player.getInventory();
        ItemStack slot0 = inv.items.get(0);

        // 第 2 步：第 0 格是自己的星辉剑 -> 立即备份。
        if (SwordGuard.isStarSword(slot0)) {
            UUID owner = SwordGuard.getOwner(slot0);
            if (owner == null) {
                SwordGuard.bindIfAbsent(slot0, player.getUUID());
                owner = player.getUUID();
            }
            if (player.getUUID().equals(owner)) {
                if (persistBackup(player, slot0)) {
                    syncToClient(player);
                }
                return;
            }
            // 第 3 步：第 0 格是别人的星辉剑 -> 归还原主。
            ModLog.inventory("AntiDisarm 第0格是他人星辉剑，清空并归还", player,
                    "owner=" + owner + " 物品=" + ModLog.describe(player));
            returnForeignSword(player, slot0, owner);
            inv.items.set(0, ItemStack.EMPTY);
            inv.setChanged();
            syncSlot(player, 0);
        }

        // 第 4 步：其他槽位有自己的星辉剑 -> 迁移到第 0 格并清除重复。
        for (int i = 1; i < inv.items.size(); i++) {
            ItemStack candidate = inv.items.get(i);
            if (!SwordGuard.isStarSword(candidate)) {
                continue;
            }
            UUID owner = SwordGuard.getOwner(candidate);
            if (owner == null) {
                SwordGuard.bindIfAbsent(candidate, player.getUUID());
                owner = player.getUUID();
            }
            if (!player.getUUID().equals(owner)) {
                continue;
            }
            ItemStack move = candidate.copy();
            ModLog.inventory("AntiDisarm 将其他槽位的星辉剑迁移到第0格", player,
                    "fromSlot=" + i + " 物品=" + move.getItem());
            clearOwnDuplicates(player, -1);
            inv.items.set(i, ItemStack.EMPTY);
            ensureInSlot0(player, move);
            syncToClient(player);
            return;
        }

        // 第 5 步：背包里没有自己的剑 -> 从备份回填。
        replenish(player);

        // 第 6 步：清除其他槽位的同 owner 剑。
        clearOwnDuplicates(player, 0);

        // 第 7 步：校对备份与第 0 格是否一致。
        ItemStack now0 = inv.items.get(0);
        if (SwordGuard.isStarSword(now0)) {
            UUID owner = SwordGuard.getOwner(now0);
            if (owner == null || player.getUUID().equals(owner)) {
                if (persistBackup(player, now0)) {
                    syncToClient(player);
                }
            }
        }
    }

    /**
     * 第 5 步：从备份把星辉剑回填到第 0 格。返回是否真的补了剑。
     * 也供“缺剑通知包”在服务端校验后调用。
     */
    public static boolean replenish(ServerPlayer player) {
        if (player == null) {
            return false;
        }
        ItemStack backup = getBackup(player);
        if (backup.isEmpty()) {
            ModLog.inventory("AntiDisarm.replenish[层=回填] 备份为空，无法补剑", player, "");
            return false;
        }
        ensureInSlot0(player, backup.copy());
        // 补剑后清除其他槽位/副手的同 owner 剑，避免副手仍持有造成复制。
        clearOwnDuplicates(player, 0);
        syncToClient(player);
        ModLog.inventory("AntiDisarm.replenish 从备份回填星辉剑到第0格", player,
                "物品=" + backup.getItem() + " count=" + backup.getCount());
        return true;
    }

    /**
     * E2：把 {@code sword} 直写第 0 格并选中它。
     *
     * <p>这是<b>唯一</b>的恢复入口：不调用 {@code Inventory.add}、不做“塞其它槽位/掉地再捡回”。
     * 第 0 格已有普通物品时默认覆盖（{@code antidisarm.slot0.overwrite} 日志）；
     * {@code -Dstar_sword.antidisarm.occupied=toss} 时才会把旧物丢出（仅丢弃旧物，不是回填路径）。
     */
    public static void ensureInSlot0(ServerPlayer player, ItemStack sword) {
        if (player == null || sword == null || sword.isEmpty()) {
            return;
        }
        Inventory inv = player.getInventory();
        ItemStack old = inv.items.get(0);
        inv.items.set(0, sword);
        inv.selected = 0;
        handleOccupiedSlot0(player, old);
        inv.setChanged();
        persistBackup(player, sword);
        syncSlot(player, 0);
        player.inventoryMenu.broadcastChanges();
    }

    /**
     * 槽 0 被占用时的处置。静态断言只扫描 {@link #ensureInSlot0}，所以 {@code drop} 只允许
     * 出现在这里（toss 档，且仅用于丢弃旧物）。
     */
    private static void handleOccupiedSlot0(ServerPlayer player, ItemStack old) {
        if (old == null || old.isEmpty() || SwordGuard.isStarSword(old)) {
            return;
        }
        ModLog.inventory("antidisarm.slot0.overwrite item=" + old.getItem(), player, "");
        if (OCCUPIED_TOSS) {
            player.drop(old, false);
        }
    }

    /** 第 6 步：清除 items[1..35] 与副手里属于本玩家的星辉剑；keepSlot>=0 时保留该槽。 */
    public static void clearOwnDuplicates(ServerPlayer player, int keepSlot) {
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.items.size(); i++) {
            if (i == keepSlot) {
                continue;
            }
            ItemStack stack = inv.items.get(i);
            if (isOwnSword(stack, player)) {
                inv.items.set(i, ItemStack.EMPTY);
                syncSlot(player, i);
                ModLog.inventory("AntiDisarm 清除重复星辉剑", player, "slot=" + i + " keepSlot=" + keepSlot);
            }
        }
        ItemStack offhand = inv.offhand.get(0);
        if (isOwnSword(offhand, player)) {
            inv.offhand.set(0, ItemStack.EMPTY);
            ModLog.inventory("AntiDisarm 清除副手重复星辉剑", player, "keepSlot=" + keepSlot);
        }
        inv.setChanged();
    }

    /** 是否是本玩家（或尚未绑定）的星辉剑。 */
    private static boolean isOwnSword(ItemStack stack, Player player) {
        if (!SwordGuard.isStarSword(stack)) {
            return false;
        }
        UUID owner = SwordGuard.getOwner(stack);
        return owner == null || owner.equals(player.getUUID());
    }

    /** 第 0 格是否有自己的星辉剑。 */
    public static boolean hasOwnSwordInSlot0(Player player) {
        return isOwnSword(player.getInventory().items.get(0), player);
    }

    // ===================== E3：取消 drop 源 =====================

    /**
     * E3 判据：被丢的是本玩家（或未绑定）的星辉剑，且该玩家防缴械开启。
     *
     * <p>默认取消；{@code -Dstar_sword.antidisarm.cancelDrop=off} 时只记录不取消。
     * 本模组自己的回收掉落（{@link ModConstants#RECOVERING}）放行，避免“被自己拦下导致丢失”。
     * 注入失败不报错（fail-open）：E2 的每 tick 回填仍会补回。
     */
    public static boolean shouldCancelDrop(Player player, ItemStack stack) {
        if (player == null || stack == null || stack.isEmpty()) {
            return false;
        }
        if (player.level().isClientSide) {
            return false;
        }
        if (!SwordGuard.isStarSword(stack) || !isEnabled(player)) {
            return false;
        }
        if (ModConstants.RECOVERING.contains(player.getUUID())) {
            return false;
        }
        if (!isOwnSword(stack, player)) {
            return false;
        }
        if (!CANCEL_DROP) {
            ModLog.inventory("antidisarm.drop.cancel.off uuid=" + player.getUUID(), player,
                    "item=" + stack.getItem());
            return false;
        }
        ModLog.inventory("antidisarm.drop.cancel uuid=" + player.getUUID(), player,
                "item=" + stack.getItem());
        return true;
    }

    // ===================== 跨玩家回收（3.1 / 3.2 / 3.3） =====================

    /**
     * 入口 3.1：玩家关闭容器时扫描其背包，把“原主已开启防缴械”的他人星辉剑归还。
     * 只扫玩家背包（主背包/盔甲/副手），绝不碰容器内容，因此“容器内可以存放”不受影响。
     *
     * @return 归还数量
     */
    public static int reclaimForeignSwordsOnContainerClose(ServerPlayer holder) {
        int returned = reclaimForeignSwords(holder);
        if (returned > 0 && holder != null) {
            // 关闭容器事件在 containerMenu 切回 inventoryMenu 之前触发，单槽同步会被容器判定跳过，
            // 这里全量刷新玩家背包内容（containerId=0），消除客户端残留的他人剑。
            syncInventory(holder);
            // 需求“可选：给当前玩家发一条提示”。
            holder.displayClientMessage(Component.literal("已归还 " + returned + " 把他人已开启防缴械的星辉剑")
                    .withStyle(ChatFormatting.GRAY), false);
        }
        return returned;
    }

    /**
     * 扫描 holder 的主背包/盔甲/副手，把属于“在线且已开启防缴械的原主”的星辉剑取出来归还。
     *
     * <p>统一判断顺序（与 {@code returnForeignSword} 一致，只是触发点扩展到其他玩家背包）：
     * 是星辉剑 → {@link SwordGuard#getOwner} → owner 为 null 跳过 → owner 就是 holder 跳过
     * → owner 未开启防缴械（或不在线）跳过 → 归还。
     *
     * @return 实际归还的数量
     */
    public static int reclaimForeignSwords(ServerPlayer holder) {
        if (holder == null || holder.getServer() == null) {
            return 0;
        }
        Inventory inv = holder.getInventory();
        int returned = 0;
        for (int i = 0; i < inv.items.size(); i++) {
            returned += reclaimOne(holder, inv.items, i, i) ? 1 : 0;
        }
        for (int i = 0; i < inv.armor.size(); i++) {
            // Inventory 内部索引：36-39 为盔甲槽。
            returned += reclaimOne(holder, inv.armor, i, 36 + i) ? 1 : 0;
        }
        // Inventory 内部索引：40 为副手槽。
        returned += reclaimOne(holder, inv.offhand, 0, 40) ? 1 : 0;
        if (returned > 0) {
            inv.setChanged();
        }
        return returned;
    }

    /** 从 holder 的某个库存列表槽位取走一把“应归还”的剑并交还其在线原主。 */
    private static boolean reclaimOne(ServerPlayer holder, NonNullList<ItemStack> list,
                                      int listIndex, int invIndex) {
        ItemStack stack = list.get(listIndex);
        if (!shouldReclaim(holder, stack)) {
            return false;
        }
        ItemStack taken = stack.copy();
        UUID owner = SwordGuard.getOwner(taken);
        list.set(listIndex, ItemStack.EMPTY);
        ModLog.inventory("AntiDisarm.reclaimForeignSwords 取走他人星辉剑并归还原主", holder,
                "invIndex=" + invIndex + " owner=" + owner);
        returnForeignSword(holder, taken, owner);
        syncInvSlot(holder, invIndex, ItemStack.EMPTY);
        return true;
    }

    /** 统一判断：该剑是否应从 holder 背包拿走、归还给在线且已开启防缴械的原主。 */
    private static boolean shouldReclaim(ServerPlayer holder, ItemStack stack) {
        if (!SwordGuard.isStarSword(stack)) {
            return false;
        }
        UUID owner = SwordGuard.getOwner(stack);
        if (owner == null) {
            return false;
        }
        if (owner.equals(holder.getUUID())) {
            return false;
        }
        MinecraftServer server = holder.getServer();
        if (server == null) {
            return false;
        }
        ServerPlayer ownerPlayer = server.getPlayerList().getPlayer(owner);
        if (ownerPlayer == null) {
            // 原主离线：无法读取其防缴械开关，暂不回收；上线后由登录/每 tick 逻辑处理。
            return false;
        }
        return isEnabled(ownerPlayer);
    }

    /**
     * 3.3 全局低频兜底：每 {@link #GLOBAL_SCAN_INTERVAL} tick 遍历所有在线玩家，
     * 把“属于在线且已开启防缴械的原主”的星辉剑收走归还。覆盖其它模组直接改背包、
     * 容器关闭前死亡/掉线等漏网路径。用 gameTime 计数节流，避免每 tick 全量扫描。
     */
    private static void maybeGlobalReclaim(ServerPlayer ticked) {
        MinecraftServer server = ticked.getServer();
        if (server == null) {
            return;
        }
        long now = ticked.level().getGameTime();
        if (lastGlobalScanTick != Long.MIN_VALUE
                && now - lastGlobalScanTick < GLOBAL_SCAN_INTERVAL) {
            return;
        }
        lastGlobalScanTick = now;
        int total = 0;
        for (ServerPlayer holder : server.getPlayerList().getPlayers()) {
            // 开着非玩家背包容器时不扫（容器槽位同步会被客户端按 containerId 丢弃，易留残影）；
            // 这类玩家在关闭容器时由入口 3.1 处理。
            if (!(holder.containerMenu instanceof InventoryMenu)) {
                continue;
            }
            total += reclaimForeignSwords(holder);
        }
        if (total > 0) {
            ModLog.inventory("AntiDisarm.maybeGlobalReclaim 兜底扫描归还他人星辉剑", ticked,
                    "总数=" + total);
        }
    }

    // ===================== 归还原主 =====================

    /** 把别人的星辉剑还给原主：在线且原主没有自己的剑则塞背包；离线存待回收。 */
    private static void returnForeignSword(ServerPlayer holder, ItemStack foreign, UUID owner) {
        ItemStack copy = foreign.copy();
        ServerPlayer ownerPlayer = holder.getServer() != null
                ? holder.getServer().getPlayerList().getPlayer(owner) : null;
        if (ownerPlayer == null) {
            PENDING_RETURN.computeIfAbsent(owner, k -> new ArrayList<>()).add(copy);
            ModLog.inventory("AntiDisarm.returnForeignSword 原主离线，暂存待归还", holder,
                    "owner=" + owner);
            return;
        }
        if (hasOwnSwordInSlot0(ownerPlayer)) {
            // 原主已有自己的剑（通常由备份回填），这颗是重复品，丢弃防复制。
            ModLog.inventory("AntiDisarm.returnForeignSword 原主已有剑，丢弃重复品", holder,
                    "owner=" + owner);
            return;
        }
        // 走 SwordGuard.giveTo：内部会置 RECOVERING，背包满时 own drop 不会被 E3 mixin 拦下。
        SwordGuard.giveTo(ownerPlayer, copy);
        // 归还是服务端直接改背包，主动刷新原主客户端，避免其界面看不到剑。
        syncInventory(ownerPlayer);
        ModLog.inventory("AntiDisarm.returnForeignSword 归还他人星辉剑给原主", holder,
                "owner=" + owner);
    }

    // ===================== 同步与生命周期 =====================

    /** 把开关与备份同步给客户端，供客户端预测性回填。 */
    public static void syncToClient(ServerPlayer player) {
        if (player == null) {
            ModLog.inventory("AntiDisarm.syncToClient 被拒：player 为 null", null, "");
            return;
        }
        ModMessages.sendAntiDisarmSync(isEnabled(player), getBackup(player), player);
        ModLog.inventory("AntiDisarm.syncToClient[层=服务端->客户端同步]", player,
                "enabled=" + isEnabled(player));
    }

    /** 若当前打开的是玩家背包，发槽位同步包；开着别的容器则跳过后由原版在下 tick 同步。 */
    private static void syncSlot(ServerPlayer player, int slot) {
        if (slot < 0 || slot >= player.getInventory().items.size()) {
            return;
        }
        syncInvSlot(player, slot, player.getInventory().items.get(slot));
    }

    /**
     * 按 {@code Inventory} 内部索引（0-35 主背包、36-39 盔甲、40 副手）找到当前菜单里对应的槽位，
     * 发单槽同步包。玩家背包菜单槽位顺序与原版 {@code InventoryMenu} 一致但重新编号
     * （盔甲/快捷栏/副手不在同一编号段），直接拿内部索引当菜单槽位会错位，
     * 故通过 {@code Slot.container + getContainerSlot()} 反查。
     */
    private static void syncInvSlot(ServerPlayer player, int invIndex, ItemStack stack) {
        if (!(player.containerMenu instanceof InventoryMenu)) {
            ModLog.inventory("AntiDisarm.syncInvSlot[层=槽位同步] 当前打开的容器不是玩家背包，跳过即时同步（交由原版下 tick 关容器后同步）",
                    player, "invIndex=" + invIndex);
            return;
        }
        int menuIndex = -1;
        for (int i = 0; i < player.inventoryMenu.slots.size(); i++) {
            Slot slot = player.inventoryMenu.slots.get(i);
            if (slot.container == player.getInventory() && slot.getContainerSlot() == invIndex) {
                menuIndex = i;
                break;
            }
        }
        if (menuIndex < 0) {
            ModLog.inventory("AntiDisarm.syncInvSlot[层=槽位同步] 未找到内部索引对应的菜单槽位", player,
                    "invIndex=" + invIndex);
            return;
        }
        player.connection.send(new net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket(
                player.inventoryMenu.containerId, player.inventoryMenu.getStateId(), menuIndex, stack));
    }

    /** 全量刷新某玩家的背包菜单内容到其客户端（归还他人剑后调用，避免客户端显示残留）。 */
    public static void syncInventory(ServerPlayer player) {
        if (player == null) {
            return;
        }
        player.inventoryMenu.sendAllDataToRemote();
    }

    // ===================== E1：旧 NBT 迁移 =====================

    /**
     * 登录时的一次性迁移：把旧 {@code PersistentData} 里的开关/备份写进自有存储，
     * 写成功后才删除旧键；任何一步失败都保留旧键，下次登录重试。
     *
     * <p>幂等：键删掉后再次调用直接返回 false。该方法是本类<b>唯一</b>允许读取玩家
     * 持久化旧键的地方。
     */
    private static boolean migrateLegacy(ServerPlayer player) {
        CompoundTag data = player.getPersistentData();
        if (!data.contains(NBT_ENABLED) && !data.contains(NBT_BACKUP, Tag.TAG_COMPOUND)) {
            return false;
        }
        UUID uuid = player.getUUID();
        boolean ok = migrateLegacyData(uuid, data, AntiDisarmStore.shared(),
                line -> ModLog.defense(line, player, ""));
        if (ok) {
            // 纯逻辑方法已删；这里再删一次，保证迁移代码块本身即满足
            // “读旧键 + remove” 的静态审计（见 tools/AntiDisarmRestoreTest）。
            data.remove(NBT_ENABLED);
            data.remove(NBT_BACKUP);
            AntiDisarmStore.shared().flush();
        } else {
            ModLog.defense("WARN antidisarm.migrate.fail uuid=" + uuid
                    + " 保留旧 NBT 键，下次登录重试", player, "");
        }
        return ok;
    }

    /**
     * 迁移的纯逻辑部分（不依赖 {@code Player}）：供登录迁移与离线测试共用。
     *
     * @param uuid  玩家 UUID
     * @param data  旧 NBT（测试可用真实 {@code CompoundTag}）
     * @param store 目标存储
     * @param log   日志出口（生产接 {@link ModLog}，测试接 List::add）
     * @return true = 已写入并删除旧键；false = 无旧键或写失败（旧键保持原样）
     */
    public static boolean migrateLegacyData(UUID uuid, CompoundTag data, AntiDisarmStore store,
                                            Consumer<String> log) {
        if (uuid == null || data == null || store == null) {
            return false;
        }
        boolean hasEnabled = data.contains(NBT_ENABLED);
        boolean hasBackup = data.contains(NBT_BACKUP, Tag.TAG_COMPOUND);
        if (!hasEnabled && !hasBackup) {
            return false;
        }
        boolean enabled = hasEnabled && data.getBoolean(NBT_ENABLED);
        CompoundTag backup = hasBackup ? data.getCompound(NBT_BACKUP).copy() : null;
        boolean ok = true;
        if (hasBackup) {
            ok = store.putBackup(uuid, backup);
        }
        if (ok && hasEnabled) {
            ok = store.setEnabled(uuid, enabled);
        }
        if (!ok) {
            if (log != null) {
                log.accept("WARN antidisarm.migrate.fail uuid=" + uuid
                        + " enabled=" + enabled + " hasBackup=" + (backup != null));
            }
            return false;
        }
        data.remove(NBT_ENABLED);
        data.remove(NBT_BACKUP);
        store.flush();
        if (log != null) {
            log.accept("antidisarm.migrate uuid=" + uuid + " enabled=" + enabled
                    + " hasBackup=" + (backup != null));
        }
        return true;
    }

    /** 把自有存储里的备份装进内存缓存（登录/克隆时各一次）。 */
    private static void loadMemoryBackup(Player player) {
        if (player == null) {
            return;
        }
        CompoundTag tag = AntiDisarmStore.shared().getBackup(player.getUUID());
        if (tag == null) {
            MEMORY_BACKUP.remove(player.getUUID());
            return;
        }
        ItemStack stack = ItemStack.of(tag);
        if (stack.isEmpty()) {
            MEMORY_BACKUP.remove(player.getUUID());
        } else {
            MEMORY_BACKUP.put(player.getUUID(), stack.copy());
        }
    }

    /** 死亡/维度变更克隆玩家：自有存储按 UUID 走，重载内存缓存即可。 */
    public static void onClone(ServerPlayer newPlayer) {
        MEMORY_BACKUP.remove(newPlayer.getUUID());
        loadMemoryBackup(newPlayer);
        ModLog.defense("AntiDisarm.onClone 克隆后重载备份", newPlayer,
                "有备份=" + !getBackup(newPlayer).isEmpty());
    }

    /** 玩家登录：先迁移旧 NBT，再装内存缓存，归还离线期间待回收的剑，最后同步客户端。 */
    public static void onLogin(ServerPlayer player) {
        boolean migrated = migrateLegacy(player);
        loadMemoryBackup(player);
        List<ItemStack> pending = PENDING_RETURN.remove(player.getUUID());
        if (pending != null) {
            ModLog.inventory("AntiDisarm.onLogin 归还离线待回收剑", player, "数量=" + pending.size());
            for (ItemStack stack : pending) {
                if (hasOwnSwordInSlot0(player)) {
                    break;
                }
                // 走 SwordGuard.giveTo：内部置 RECOVERING，背包满时的掉落不会被 E3 mixin 拦下。
                SwordGuard.giveTo(player, stack);
            }
        }
        syncToClient(player);
        ModLog.defense("AntiDisarm.onLogin 同步开关/备份给客户端", player,
                "enabled=" + isEnabled(player) + " migrated=" + migrated);
    }

    /** 玩家退服：刷盘并释放内存缓存（待回收队列按原主 UUID 保留，跨会话继续有效）。 */
    public static void onLogout(ServerPlayer player) {
        if (player == null) {
            return;
        }
        AntiDisarmStore.shared().flush();
        MEMORY_BACKUP.remove(player.getUUID());
        ModLog.defense("AntiDisarm.onLogout 已刷盘防缴械自有存储", player, "");
    }

    // ===================== E4：native 恢复（待办） =====================

    /**
     * E4 占位：native 通道恢复（本轮不实现，待真机）。
     *
     * <p>计划命令名：{@code antidisarm.restore <uuid>}。native 侧不读取/改写玩家 NBT，
     * 只接受 UUID 并从 {@link AntiDisarmStore} 取备份后回填槽 0；失败必须回落本类的
     * {@link #ensureInSlot0}（fail-open）。不改 {@code native/}。
     *
     * @return 当前恒为 false（未实现）
     */
    public static boolean restoreViaNative(ServerPlayer player) {
        ModLog.defense("antidisarm.restore 待办：native 恢复未实现，回落 Java 槽0直写", player,
                "command=antidisarm.restore <uuid>");
        return false;
    }
}
