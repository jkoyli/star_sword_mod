package cn.autoforged.star_sword_mod_1785589476.mixin;

import cn.autoforged.star_sword_mod_1785589476.StarSwordMod;
import cn.autoforged.star_sword_mod_1785589476.client.DeathPacketGuard;
import cn.autoforged.star_sword_mod_1785589476.client.LocalPlayerPresence;
import cn.autoforged.star_sword_mod_1785589476.client.ModClientForgeEvents;
import cn.autoforged.star_sword_mod_1785589476.client.RemovalPacketFilter;
import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapSpec;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.helper.ProtectedState;
import cn.autoforged.star_sword_mod_1785589476.helper.SwordGuard;
import cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense;
import cn.autoforged.star_sword_mod_1785589476.hijack.authority.VanillaStateLock;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 客户端死亡界面 / 血量包拦截（仅客户端加载，见 mixins.json 的 client 列表）。
 *
 * <h2>线程模型（本次修复重点）</h2>
 * <p>1.20.1 的客户端包处理方法“方法体第一句才做线程跳转”
 * （{@code PacketUtils.ensureRunningOnSameThread}）。旧实现用 {@code @Inject(HEAD)} 在跳转<b>之前</b>
 * 直接改 {@code LocalPlayer}/食物/血量，并 {@code ci.cancel()} 连原版线程跳转一起跳过——整段处理跑在
 * netty 线程上：与渲染/主线程竞态，且任何异常直接冒到 netty 线程 → {@code Connection.exceptionCaught}
 * → 客户端瞬间断线。
 *
 * <p>现在：
 * <ul>
 *   <li>需要取消的入口先显式调用 {@code ensureRunningOnSameThread}：netty 线程上它会把包重新排到
 *       主线程并抛 {@code RunningOnDifferentThreadException}，{@code Connection.channelRead0} 会吞掉
 *       （与原版行为一致）；主线程上返回后继续执行；</li>
 *   <li>血量包不再取消原版，改为 {@code @At("TAIL")} 在原版（主线程）应用之后做权威覆盖；</li>
 *   <li>实体数据包不再在 netty 线程上做包级过滤，统一交给主线程的
 *       {@code SynchedEntityDataMixin.assignValues}（同一份判据）。</li>
 * </ul>
 */
// ============================================================================
// [DEFENSE-MARK] 防御性代码集中标记（下一步修改目标）
// [REVIVE-MARK] 复活 / [RESPAWN-MARK] 重生：客户端死亡界面与血量包拦截。
// ============================================================================
@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {

    /** 本 mixin 实例（{@code ClientPacketListener}）：线程跳转与 PacketListener 参数用。 */
    private ClientPacketListener starSword$self() {
        return (ClientPacketListener) (Object) this;
    }

    // [DEFENSE-MARK] 防御 / [REVIVE-MARK] 复活 / [RESPAWN-MARK] 重生：取消死亡界面与客户端重生。
    @Inject(method = "handlePlayerCombatKill", at = @At("HEAD"), cancellable = true)
    private void starSword$blockDeathScreen(ClientboundPlayerCombatKillPacket packet, CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        // 必须先做原版的线程跳转：netty 线程上直接改 LocalPlayer / 调 setScreen 会竞态，异常即断线。
        PacketUtils.ensureRunningOnSameThread(packet, starSword$self(), mc);
        LocalPlayer player = mc.player;
        if (player != null) {
            // 标记本地玩家身份，使 isProtected 的“本地玩家”判定在收包路径上也成立。
            ProtectedState.setClientLocalPlayer(player.getUUID());
        }
        if (player != null
                && PlayerDefense.isAuthorityLocal(player)
                && SwordGuard.isProtected(player)) {
            // 直接取消整个包处理：原版下面的 setScreen(DeathScreen) / respawn() 都跳过（此时已在主线程）。
            ci.cancel();
            // 需求：把客户端血量、死亡状态清掉，别让 LocalPlayer 自认为死了。
            PlayerDefense.clientClearDeathState(player);
            // 关屏必须走死亡态安全入口：死亡态下裸调 setScreen(null) 会被 Forge 换成
            // 新的 DeathScreen 并再次 post Opening，和 Opening handler 形成自递归。
            ModClientForgeEvents.safeCloseScreen(mc);
            ModLog.defense("ClientPacketListenerMixin 取消死亡界面/客户端重生并清空本地死亡态", player);
        }
    }

    /**
     * 日常血量同步：日常同步走 {@code ClientboundSetEntityDataPacket}（{@code assignValues}），
     * 只有自己的血量/食物/饱和度走 {@code ClientboundSetHealthPacket}。
     *
     * <p>旧实现在 HEAD 取消原版并手工写食物/血量；现在改成 <b>TAIL 事后纠正</b>：
     * 原版先在自己的线程上完成标准应用，我们再在<b>主线程</b>用权威值覆盖血量、按状态锁钉食物。
     */
    @Inject(method = "handleSetHealth", at = @At("TAIL"))
    private void starSword$overrideHealth(ClientboundSetHealthPacket packet, CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (player == null) {
            return;
        }
        ProtectedState.setClientLocalPlayer(player.getUUID());
        if (!PlayerDefense.isAuthorityLocal(player) || !SwordGuard.isProtected(player)) {
            return;
        }
        // 旁路已有真实血量则用它；尚未收到同步包时兜底用当前/最大血量，绝不让扣血值留在客户端。
        float real = PlayerDefense.getRealHealth(player, player.getMaxHealth());
        player.getFoodData().setFoodLevel(packet.getFood());
        player.getFoodData().setSaturation(packet.getSaturation());
        // 状态锁（仅客户端作用域）：食物/饱和度不跟随服务端包，钉在锁定值上。
        // 放在原版处理之后，包一到就会被改回服务端的值——所以这里必须再钉一次。
        if (VanillaStateLock.appliesOn(true)) {
            player.getFoodData().setFoodLevel(VanillaStateLock.LOCK_FOOD);
            player.getFoodData().setSaturation(VanillaStateLock.LOCK_SATURATION);
        }
        PlayerDefense.acceptSyncedRealHealth(player, real);
        ModLog.healthThrottled("ClientPacketListenerMixin.overrideHealth:" + player.getUUID(),
                ModLog.TICK_INTERVAL,
                "ClientPacketListenerMixin[层=handleSetHealth TAIL] 用旁路真实血量覆盖原版血量包",
                player, "包内血量=" + packet.getHealth() + " -> " + real);
    }

    /**
     * <b>E5-1：移除包过滤（客户端）</b>。
     *
     * <p>受保护本地玩家（以及已知受保护玩家）的实体 id 不允许被移除包摘掉：
     * 全部命中 → 直接丢包；部分命中 → 用过滤后的 id 重建包再交给原版处理。
     *
     * <p>线程模型：沿用本类既有约定——先在 HEAD 显式 {@code ensureRunningOnSameThread}，
     * netty 线程上它会把包重新排到主线程并抛出（由 Connection 吞掉），主线程上继续执行。
     */
    // [DEFENSE-MARK] 防御：客户端移除包过滤，本地/受保护玩家不能被摘出客户端世界。
    @Inject(method = "handleRemoveEntities", at = @At("HEAD"), cancellable = true)
    private void starSword$filterProtectedRemoval(ClientboundRemoveEntitiesPacket packet, CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        PacketUtils.ensureRunningOnSameThread(packet, starSword$self(), mc);
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null) {
            return;
        }
        ProtectedState.setClientLocalPlayer(player.getUUID());
        if (!PlayerDefense.isAuthorityLocal(player) || !SwordGuard.isProtected(player)) {
            return;
        }
        int[] ids = packet.getEntityIds().toIntArray();
        RemovalPacketFilter.Result result = RemovalPacketFilter.filter(ids, id -> {
            if (id == player.getId()) {
                return true;
            }
            Entity entity = mc.level.getEntity(id);
            if (entity instanceof Player other) {
                return SwordGuard.isProtected(other) || ProtectedState.clientIsProtected(other.getUUID());
            }
            return false;
        });
        if (!result.changed()) {
            return;
        }
        ci.cancel();
        LocalPlayerPresence.noteBlockedRemovePacket(ids.length, result.blockedCount());
        if (!result.emptyAfterFilter()) {
            // 主线程上重新交给原版处理（过滤后的 id 不再命中受保护判据，不会递归）。
            starSword$self().handleRemoveEntities(new ClientboundRemoveEntitiesPacket(result.kept()));
        }
    }

    /**
     * <b>加速器 C2：客户端按 spec 丢包</b>（默认关）。
     *
     * <p>只丢 spec 里 {@code channel + packetId} 同时命中的那一类包；其它包（同通道的其它消息）
     * 不受影响。通道名与包序号只存在于 spec 文件，{@code src/} 里没有它们。
     *
     * <p>在 HEAD 取消：包不会进入 Forge 的 {@code SimpleChannel} 派发，因此对应的客户端
     * {@code setScreen}/engage 根本不会发生。
     */
    // [DEFENSE-MARK] 防御（加速器）：按 spec 丢弃指定自定义包。
    @Inject(method = "handleCustomPayload", at = @At("HEAD"), cancellable = true)
    private void starSword$dropAccelPacket(ClientboundCustomPayloadPacket packet, CallbackInfo ci) {
        String channel = "";
        int packetId = -1;
        byte[] prefix = new byte[0];
        try {
            channel = packet.getIdentifier().toString();
            FriendlyByteBuf data = new FriendlyByteBuf(packet.getData().copy());
            packetId = data.readVarInt();
            int rest = Math.min(data.readableBytes(), DeathTrapSpec.MAX_PREFIX_BYTES);
            prefix = new byte[Math.max(0, rest)];
            if (prefix.length > 0) {
                data.readBytes(prefix);
            }
        } catch (Throwable ignored) {
            // 解析失败仍保留 channel；没有合法 id 时自动/手动丢包都会跳过（fail-open）。
        }

        // 自动过滤：同一 channel+id 在确认会换本地玩家类/死亡屏后被标记为 hostile。
        // 这是针对“ForceGui 类空载荷按 10ms 重放”的止血，不依赖任何对手类名。
        if (DeathPacketGuard.shouldDrop(channel, packetId)) {
            ci.cancel();
            ModLog.logThrottled("deathtrap.accel.auto-drop:" + channel + ":" + packetId, 20,
                    ModLog.NETWORK,
                    "deathtrap.accel.auto-drop channel=" + channel + " id=" + packetId);
            return;
        }

        boolean capture = DeathTrapSpec.captureEnabled();
        boolean dropped = false;
        if (capture || DeathTrapSpec.dropConfigured()) {
            try {
                if (capture) {
                    // 抓包模式：只记日志、不丢包。运行者据此确认 id/前缀后，才在 spec 写 c2=on。
                    ModLog.logThrottled("deathtrap.accel.capture:" + channel + ":" + packetId, 20,
                            ModLog.NETWORK,
                            "deathtrap.accel.capture channel=" + channel
                                    + " id=" + packetId
                                    + " class-spec-configured=" + (DeathTrapSpec.packetClass().isEmpty() ? 0 : 1)
                                    + " head=" + toHex(prefix));
                }
                if (!capture && DeathTrapSpec.shouldDrop(channel, packetId, prefix)) {
                    ci.cancel();
                    dropped = true;
                    ModLog.logThrottled("deathtrap.accel.drop-packet:" + channel, 20,
                            ModLog.NETWORK,
                            "deathtrap.accel.drop-packet channel=" + channel + " id=" + packetId
                                    + " prefixBytes=" + prefix.length);
                }
            } catch (Throwable ignored) {
                // 解析失败 = 不丢（fail-open），绝不因为过滤而断线
            }
        }
        if (!dropped && autoFilterable(channel)) {
            DeathPacketGuard.noteCandidate(channel, packetId);
        }
    }

    /**
     * 自动学习只记录第三方自定义通道：跳过原版通道与我方通道，避免把自身/原版载荷
     * 在死亡屏窗口内标成 hostile。
     */
    private static boolean autoFilterable(String channel) {
        if (channel == null || channel.isBlank()) {
            return false;
        }
        return !channel.startsWith("minecraft:")
                && !channel.startsWith(StarSwordMod.MOD_ID + ":");
    }

    private static String toHex(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "-";
        }
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
