package cn.autoforged.star_sword_mod_1785589476.mixin;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense;
import cn.autoforged.star_sword_mod_1785589476.hijack.authority.DataItemNullGuard;
import cn.autoforged.star_sword_mod_1785589476.hijack.authority.ForeignChannelGuard;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * 拦截 {@code SynchedEntityData.set} —— 实体同步数据的唯一写入口。
 *
 * <p>1.20.1 的 {@code SynchedEntityData} 私有持有创建它的实体（{@code mc-src/.../SynchedEntityData.java:30}），
 * 因此可以在 HEAD 处从一次 set 反查实体，判断是否是受保护玩家并拦截非法/减血的血量写入。
 *
 * <p>两个重载 {@code set(key, value)} / {@code set(key, value, force)} 中，两参版本会委托三参版本，
 * 故只注入三参版本的 HEAD 即可覆盖全部写入。命中时直接 {@code ci.cancel()}，值不会写进同步数据、
 * 也不会标记 dirty 发给客户端（原版 {@code set} 在 :132-140 才 setValue/markDirty）。
 */
// ============================================================================
// [DEFENSE-MARK] 防御性代码集中标记（下一步修改目标）
// 拦截受保护玩家血量同步数据的非法 / 减血写入。
// ============================================================================
@Mixin(SynchedEntityData.class)
public abstract class SynchedEntityDataMixin {

    // [DEFENSE-MARK] 防御：SynchedEntityData.set HEAD 血量写入拦截。
    @Shadow
    @Final
    private Entity entity;

    @Inject(
            method = "set(Lnet/minecraft/network/syncher/EntityDataAccessor;Ljava/lang/Object;Z)V",
            at = @At("HEAD"),
            cancellable = true)
    private void starSword$guardHealthWrite(EntityDataAccessor<?> key, Object value, boolean force,
                                            CallbackInfo ci) {
        // 打点只读不改：这里绝不能为了修 null 改变原版写入语义，否则会掩盖真正的写入者。
        // 先判 debug/null，再拼字符串；只有吸收量通道上的 null 才抓栈。
        try {
            if (ModLog.isEnabled() && DataItemNullGuard.debugEnabled()) {
                int keyId = key == null ? Integer.MIN_VALUE : key.getId();
                int absorptionId = ForeignChannelGuard.absorptionChannelId();
                boolean valueNull = value == null;
                boolean absorption = keyId != Integer.MIN_VALUE && keyId == absorptionId;
                // 记录所有 null 写入；吸收量通道额外记录合法写入（null=0），便于区分"写者一直写合法值"。
                if (valueNull || absorption) {
                    StringBuilder message = new StringBuilder("dataprobe.set id=").append(keyId)
                            .append(" null=").append(valueNull ? 1 : 0)
                            .append(" absorption=").append(absorption ? 1 : 0)
                            .append(" force=").append(force ? 1 : 0)
                            .append(" entity=").append(entity == null ? "null"
                                    : entity.getClass().getSimpleName());
                    if (valueNull && absorption) {
                        message.append(" stack=").append(DataItemNullGuard.stack(6));
                    }
                    ModLog.logThrottled("dataprobe.set.id." + keyId, ModLog.TICK_INTERVAL,
                            ModLog.HEALTH, message.toString());
                }
            }
        } catch (Throwable ignored) {
            // 纯诊断，失败不影响写侧闸门
        }
        // 执行者唯一：agent 已经在这个入口注入了同一判据时直接退出。否则同一次写入会被过滤两遍——
        // 拒绝计数翻倍（诊断失真），对手 100+ 次/秒的写入还要白跑两次。
        if (AgentHooks.hasAgentInjection("synched.set")) {
            return;
        }
        if (PlayerDefense.shouldBlockSynchedWrite(entity, key, value)) {
            ci.cancel();
        }
    }

    /**
     * 客户端收包走的是 {@code assignValues}（{@code ClientPacketListener.handleSetEntityData}），
     * **不经过 {@code set}**——所以 {@code set} 上的写侧闸门对“服务端同步下来的私有 Float 通道”
     * 完全无效。日志实测：客户端那个累加值一路涨到 9.85，而服务端写入早被我们拦住了。
     *
     * <p>这里在进入原版处理前把列表里的值改掉：血量项走既有纠正，白名单外的可疑累加项直接压回 0。
     */
    @ModifyVariable(method = "assignValues", at = @At("HEAD"), argsOnly = true)
    private List<SynchedEntityData.DataValue<?>> starSword$sanitizeAssignedValues(
            List<SynchedEntityData.DataValue<?>> entries) {
        // 打点只读：入口处记录哪些 id 收到了 null；吸收量 id 上出现 null 时抓前 6 个栈帧。
        try {
            if (ModLog.isEnabled() && DataItemNullGuard.debugEnabled()) {
                int absorptionId = ForeignChannelGuard.absorptionChannelId();
                boolean entriesNull = entries == null;
                StringBuilder nullIds = new StringBuilder();
                boolean absorptionNull = false;
                if (!entriesNull) {
                    for (int i = 0; i < entries.size(); i++) {
                        SynchedEntityData.DataValue<?> item = entries.get(i);
                        int id;
                        Object value;
                        if (item == null) {
                            id = Integer.MIN_VALUE;
                            value = null;
                        } else {
                            id = item.id();
                            try {
                                value = item.value();
                            } catch (Throwable ignored) {
                                value = null;
                            }
                        }
                        if (value == null) {
                            if (nullIds.length() > 0) {
                                nullIds.append(',');
                            }
                            nullIds.append(id);
                            if (id == absorptionId) {
                                absorptionNull = true;
                            }
                        }
                    }
                }
                if (entriesNull || nullIds.length() > 0) {
                    StringBuilder message = new StringBuilder("dataprobe.assign size=")
                            .append(entriesNull ? -1 : entries.size())
                            .append(" null=").append(entriesNull ? 1 : 0)
                            .append(" nullIds=[").append(nullIds).append(']')
                            .append(" absorptionNull=").append(absorptionNull ? 1 : 0);
                    if (absorptionNull) {
                        message.append(" stack=").append(DataItemNullGuard.stack(6));
                    }
                    ModLog.logThrottled("dataprobe.assign", ModLog.TICK_INTERVAL,
                            ModLog.HEALTH, message.toString());
                }
            }
        } catch (Throwable ignored) {
            // 纯诊断
        }
        return PlayerDefense.sanitizeAssignedValues(entity, entries);
    }
}
