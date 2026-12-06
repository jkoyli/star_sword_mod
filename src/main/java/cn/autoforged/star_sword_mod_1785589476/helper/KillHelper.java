package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.util.ReflectionHelper;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageSources;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

import javax.annotation.Nullable;
import java.util.*;

public final class KillHelper {

    public static class ScheduledKill {
        public final UUID entityId;
        public final UUID attackerId;
        public final ResourceKey<Level> dimension;
        public int retriesLeft;
        public int tickCounter;

        public static final int MAX_RETRIES = 10;
        public static final int RETRY_INTERVAL = 2;

        public ScheduledKill(UUID entityId, UUID attackerId, ResourceKey<Level> dimension) {
            this.entityId = entityId;
            this.attackerId = attackerId;
            this.dimension = dimension;
            this.retriesLeft = MAX_RETRIES;
            this.tickCounter = 0;
        }
    }

    /**
     * 单体全力一击。
     *
     * @param allowZeroing 是否允许执行"反射清零链"（清同步数据 + 清状态字段）。
     *                     左键传入 {@code true}；清场（Shift+右键）必须传 {@code false}——
     *                     清场只做伤害与移除，不做任何清零。
     */
    public static void executeFullAttack(LivingEntity target, Player player, Level level, boolean allowZeroing) {
        UUID targetId = target.getUUID();
        if (ModConstants.B1_PROCESSING.contains(targetId)) {
            ModLog.attack("executeFullAttack 被拒：B1_PROCESSING 防递归命中", player, target);
            return;
        }

        ModLog.attack("executeFullAttack 开始", player, target);
        lockTarget(target, player);
        // 记录本次档位：死亡锁之后只重放"这次真的用了的东西"。
        // 左键不做移除（remove=false）；是否清零 = 本次允许 且（反射之符 或 反射清零总闸）——
        // 总闸单独打开就应当立即生效，否则面板显示"开"而左键毫无变化（A9 与玩家级开关"与"的问题）。
        boolean zeroingRequested = allowZeroing && (reflectionSymbolOn(player) || AttackOptions.reflectionZeroing());
        setLockProfile(target, KillLockProfile.capture(player, zeroingRequested, false, null));
        ModConstants.B1_PROCESSING.add(targetId);
        AttackTargets.enter(targetId);
        try {
            // P1（发现器差分）：在伤害落地**之前**抓一份全字段快照，落地后比对，
            // 用"实际掉的血"当期望值（护甲/无敌帧会削减伤害）。开关关闭时零开销。
            cn.autoforged.star_sword_mod_1785589476.discovery.FieldSnapshot discoveryBefore =
                    cn.autoforged.star_sword_mod_1785589476.discovery.DiscoveryOptions.diffEnabled()
                            ? cn.autoforged.star_sword_mod_1785589476.discovery.HealthDiffer.snapshot(target)
                            : null;
            // 有些模组的 hurt() 会抛异常：单条伤害失败不能炸掉整条攻击链，否则后面的
            // setHealthDirectly / lockTarget 后续逻辑都不会执行。
            try {
                boolean hurt = applyStarDamage(target, player, level, "executeFullAttack");
                ModLog.attack("target.hurt(star_sword_absolute, 星辉伤害)", player, target,
                        "result=" + hurt + " health=" + safeHealth(target));
            } catch (Throwable ignored) {
                ModLog.attack("target.hurt(star_sword_absolute, 星辉伤害)", player, target,
                        "抛出异常=" + ignored);
            }
            if (discoveryBefore != null) {
                try {
                    // 同样要在"内部读"语境下取当前血量：读侧劫持开着时 getHealth() 是折算值，
                    // 与快照基准相减会得到错误的"实际落地伤害"，差分候选随之全错。
                    float applied = discoveryBefore.healthAtSnapshot()
                            - AttackReadSide.internal(target::getHealth);
                    var discovered = cn.autoforged.star_sword_mod_1785589476.discovery.HealthDiffer
                            .diff(discoveryBefore, target, applied);
                    cn.autoforged.star_sword_mod_1785589476.discovery.DiscoveryReport.log(target, discovered);
                    // 排队复核：每 tick 重算的派生字段会在几 tick 内被覆盖回去，届时降权/标 DERIVED。
                    cn.autoforged.star_sword_mod_1785589476.discovery.HealthDiffer
                            .recheck(target, discovered, 3);
                } catch (Throwable ignored) {
                    // 差分失败不影响攻击主流程
                }
            }

            // 读侧通道：命中一次就往 DATA_MODIFY_HP_DAMAGE_ID 累加一次。
            // 只在全局 getHealth 劫持打开时累加，避免开关关着还在悄悄记账。
            if (AttackOptions.getHealthEnabled()) {
                ModifyHpDamageChannel.addHit(target);
            }

            // 独立能力 1：直写当前血量。**与“反射清零/符咒”解耦**——旧实现把它埋在
            // ZeroingChain.apply 里，只有清零总闸（或反射之符）打开时才执行，导致面板上单独开
            // “写入血量值”对左键毫无作用（与 docs/attack-switch-fixes.md §13 的承诺矛盾）。
            // 现在它只受自己的开关 attack_set_health 控制（内部判定）。
            AttackHealthWriter.write(target, player, "executeFullAttack");

            // 独立能力 2：改写血量上限。同样有自己的开关 attack_max_health，与清零无关。
            AttackHealthWriter.applyMaxHealth(target, player);

            // 反射清零段（左键）：与反射之符共用 ZeroingChain —— 只负责“清通道/清状态字段”。
            // 闸门：本次调用允许（allowZeroing）&&（玩家级反射之符 或 反射清零总闸）；
            // 链内还会再按清零模式（both/write/channels）与各子开关细化。
            if (zeroingRequested) {
                ZeroingChain.zeroChannels(target, player, "executeFullAttack");
            } else if (!allowZeroing) {
                ModLog.attack("executeFullAttack 跳过反射清零：本次调用不允许（清场语义）", player, target);
            }

            // A2（可开关）：追加全部伤害类型轮打。默认关闭，见 {@link AttackOptions#allDamageTypes()}。
            // 单独吞异常：二十多条 hurt() 里任意一条抛异常都不能中断后面的 PREVENT_SPAWN 记录。
            if (AttackOptions.allDamageTypes(player.getUUID())) {
                try {
                    applyAllDamageTypes(target, player, level);
                } catch (Throwable ignored) {
                }
            }

            if (ModConstants.PREVENT_SPAWN_ENABLED) {
                ModConstants.PREVENTED_ENTITY_TYPES.add(target.getType());
            }
            ModLog.attack("executeFullAttack 完成", player, target,
                    "isDeadOrDying=" + safeBool(target) + " health=" + safeHealth(target));
        } finally {
            ModConstants.B1_PROCESSING.remove(targetId);
            AttackTargets.exit(targetId);
        }
        // 攻击侧接线（唯一一行）：目标"还杀不死"时按开关尝试断开它的静态根（开关默认关）。
        // 放在 B1/攻击窗口之外执行：断根后的实体移除可能触发原版回调，不应被视为递归攻击。
        cn.autoforged.star_sword_mod_1785589476.sever.SeverEngine.trySever(
                target, player,
                target.level() instanceof ServerLevel serverLevel ? serverLevel : null,
                "executeFullAttack");
    }

    /** 兼容入口：默认允许清零链（左键、AoE 等"主动攻击"语义）。 */
    /**
     * 星辉伤害的唯一出口：受 {@code attack_star_damage}（按玩家）与 {@code attack_star_damage_value} 控制。
     *
     * <p>关掉时这里直接返回 {@code false}，<b>整条伤害管道不执行</b>——这正是"只保留 set 写入"的前提：
     * 没有 {@code hurt()} 就没有后续的原版受击/死亡链、没有无敌帧消耗、也不会触发对方模组的受击逻辑。
     *
     * <p>伤害值 {@code 0} = 满额（{@code Float.MAX_VALUE}，保持旧行为）；{@code 1..512} = 固定伤害。
     */
    public static boolean applyStarDamage(LivingEntity target, @Nullable Player actor, Level level, String reason) {
        if (target == null) {
            return false;
        }
        java.util.UUID actorId = actor == null ? null : actor.getUUID();
        if (!AttackOptions.starDamageEnabled(actorId)) {
            ModLog.attack("applyStarDamage 跳过：星辉伤害开关关闭", actor, target, "来源=" + reason);
            return false;
        }
        float amount = AttackOptions.starDamageValue(actorId);
        if (amount <= 0.0F) {
            amount = Float.MAX_VALUE;
        }
        try {
            return target.hurt(ModConstants.createStarSwordAbsoluteDamageSource(level, actor), amount);
        } catch (Throwable t) {
            ModLog.attack("applyStarDamage 抛异常", actor, target, "来源=" + reason + " 伤害=" + amount + " 异常=" + t);
            return false;
        }
    }

    /** 玩家级「反射之符」是否开着。 */
    private static boolean reflectionSymbolOn(Player player) {
        return player != null && ModConstants.REFLECTION_ENABLED.getOrDefault(player.getUUID(), false);
    }

    /** 归属玩家此刻是否在线（离线时死亡锁按加锁记录继续重放）。 */
    private static boolean isOwnerOnline(MinecraftServer server, UUID ownerId) {
        return server != null && ownerId != null && server.getPlayerList().getPlayer(ownerId) != null;
    }

    public static void executeFullAttack(LivingEntity target, Player player, Level level) {
        executeFullAttack(target, player, level, true);
    }

    public static void executeFullAttackWithHealthZero(LivingEntity target, Player player, Level level) {
        executeFullAttackWithHealthZero(target, player, level, true);
    }

    /**
     * 归零血量 + 补刀。
     *
     * @param allowZeroing 是否允许执行反射清零链；清场（Shift+右键）传 {@code false}。
     */
    public static void executeFullAttackWithHealthZero(LivingEntity target, Player player, Level level,
                                                       boolean allowZeroing) {
        UUID targetId = target.getUUID();

        ModLog.attack("executeFullAttackWithHealthZero 开始", player, target);
        lockTarget(target, player);
        AttackTargets.enter(targetId);
        try {
            executeFullAttack(target, player, level, allowZeroing);

            boolean reflectionUsed = false;
            if (ModConstants.REFLECTION_ENABLED.getOrDefault(player.getUUID(), false)) {
                reflectionUsed = AttackHealthWriter.write(target, player, "executeFullAttackWithHealthZero");
                AttackHealthWriter.applyMaxHealth(target, player);
            }
            if (!reflectionUsed) {
                // 不经过 target.setHealth(0)（SRG m_21153_，会命中其它模组覆写的限伤实现），
                // 统一由 AttackHealthWriter 按全局开关与配置值直接写血量存储。
                AttackHealthWriter.applyMaxHealth(target, player);
                AttackHealthWriter.write(target, player, "executeFullAttackWithHealthZero.fallback");
            }

            // 主动驱动掉落：强制归零血量绕过 die()，血量≤0 后 hurt() 直接返回 false，
            // 不会再触发 die()→dropAllDeathLoot，必须在此补调（dropAllDeathLoot 覆盖
            // loot table + dropCustomDeathLoot 两条路径，兼容模组生物自定义掉落）。
            if (target.isDeadOrDying()) {
                ModLog.attack("LootHelper.dropDeathLoot", player, target);
                LootHelper.dropDeathLoot(target,
                        ModConstants.createStarSwordAbsoluteDamageSource(level, player));
            }
            ModLog.attack("executeFullAttackWithHealthZero 完成", player, target,
                    "isDeadOrDying=" + safeBool(target) + " health=" + safeHealth(target));
        } finally {
            AttackTargets.exit(targetId);
        }
    }

    public static void executeReflectionKill(LivingEntity target, Player player, Level level) {
        UUID targetId = target.getUUID();

        ModLog.attack("executeReflectionKill 开始", player, target);
        lockTarget(target, player);
        AttackTargets.enter(targetId);
        try {
            boolean first = AttackHealthWriter.write(target, player, "executeReflectionKill");
            boolean second = AttackHealthWriter.write(target, player, "executeReflectionKill.x2");
            ModLog.attack("AttackHealthWriter 双写血量", player, target,
                    "first=" + first + " second=" + second);

            boolean absolute = applyStarDamage(target, player, level, "executeReflectionKill");
            ModLog.attack("target.hurt(star_sword_absolute, Float.MAX_VALUE)", player, target,
                    "result=" + absolute + " health=" + safeHealth(target));

            // 读侧通道累加（与左键同一口径）。
            if (AttackOptions.getHealthEnabled()) {
                ModifyHpDamageChannel.addHit(target);
            }

            // 与左键同一条清零链的第 2、3 步（血量上面已单独写过两次，这里只清通道）。
            ZeroingChain.zeroChannels(target, player, "executeReflectionKill");

            if (!(target instanceof Player)) {
                scheduleDelayedKill(target, player, level);
            }

            // 主动驱动掉落：本方法先把血量直写为 0，之后的 hurt() 全部因 isDeadOrDying() 直接
            // 返回 false，die() 永不触发，必须在此补调 dropAllDeathLoot（覆盖 loot table +
            // dropCustomDeathLoot 两条路径）。
            if (target.isDeadOrDying()) {
                ModLog.attack("LootHelper.dropDeathLoot", player, target);
                LootHelper.dropDeathLoot(target,
                        ModConstants.createStarSwordAbsoluteDamageSource(level, player));
            }
            ModLog.attack("executeReflectionKill 完成", player, target,
                    "isDeadOrDying=" + safeBool(target) + " health=" + safeHealth(target));
        } finally {
            AttackTargets.exit(targetId);
        }
        // 攻击侧接线（唯一一行）：反射之符同样尝试断根（开关默认关）。
        cn.autoforged.star_sword_mod_1785589476.sever.SeverEngine.trySever(
                target, player,
                target.level() instanceof ServerLevel serverLevel ? serverLevel : null,
                "executeReflectionKill");
    }

    /**
     * A2（可开关，默认关）：依次对目标施加原版全部 30 种伤害类型，每条都用 {@code Integer.MAX_VALUE}。
     *
     * <p>用途：某些模组生物对特定伤害类型免疫（或按类型分流减伤），换伤害源能硬穿。
     * 由 {@link AttackOptions#allDamageTypes()} 决定是否调用；关掉时整段不执行。
     */
    public static void applyAllDamageTypes(LivingEntity target, Player player, Level level) {
        UUID targetId = target.getUUID();
        if (ModConstants.B1_PROCESSING.contains(targetId)) {
            ModLog.attack("applyAllDamageTypes 被拒：B1_PROCESSING 防递归命中", player, target);
            return;
        }
        ModConstants.B1_PROCESSING.add(targetId);
        try {
            ModLog.attack("applyAllDamageTypes 开始（依次施加全部伤害类型）", player, target);
            DamageSources sources = level.damageSources();
            float dmg = Integer.MAX_VALUE;
            hurtAndLog(target, player, sources.generic(), dmg);
            hurtAndLog(target, player, sources.fellOutOfWorld(), dmg);
            hurtAndLog(target, player, sources.genericKill(), dmg);
            hurtAndLog(target, player, sources.inFire(), dmg);
            hurtAndLog(target, player, sources.onFire(), dmg);
            hurtAndLog(target, player, sources.lava(), dmg);
            hurtAndLog(target, player, sources.hotFloor(), dmg);
            hurtAndLog(target, player, sources.inWall(), dmg);
            hurtAndLog(target, player, sources.cramming(), dmg);
            hurtAndLog(target, player, sources.drown(), dmg);
            hurtAndLog(target, player, sources.starve(), dmg);
            hurtAndLog(target, player, sources.cactus(), dmg);
            hurtAndLog(target, player, sources.fall(), dmg);
            hurtAndLog(target, player, sources.flyIntoWall(), dmg);
            hurtAndLog(target, player, sources.magic(), dmg);
            hurtAndLog(target, player, sources.wither(), dmg);
            hurtAndLog(target, player, sources.anvil(player), dmg);
            hurtAndLog(target, player, sources.fallingBlock(player), dmg);
            hurtAndLog(target, player, sources.dragonBreath(), dmg);
            hurtAndLog(target, player, sources.dryOut(), dmg);
            hurtAndLog(target, player, sources.sweetBerryBush(), dmg);
            hurtAndLog(target, player, sources.freeze(), dmg);
            hurtAndLog(target, player, sources.stalagmite(), dmg);
            hurtAndLog(target, player, sources.lightningBolt(), dmg);
            hurtAndLog(target, player, sources.mobAttack(player), dmg);
            hurtAndLog(target, player, sources.indirectMagic(player, null), dmg);
            hurtAndLog(target, player, sources.thorns(player), dmg);
            hurtAndLog(target, player, sources.sonicBoom(player), dmg);
            hurtAndLog(target, player, sources.badRespawnPointExplosion(player.position()), dmg);
            hurtAndLog(target, player, ModConstants.createStarSwordAbsoluteDamageSource(level, player), dmg);
            ModLog.attack("applyAllDamageTypes 完成", player, target, "health=" + safeHealth(target));
        } finally {
            ModConstants.B1_PROCESSING.remove(targetId);
        }
    }

    /** 记录一条 {@code target.hurt(source, dmg)} 调用（攻击“调用了什么”），并吞掉异常避免中断整条链。 */
    private static void hurtAndLog(LivingEntity target, Player player, DamageSource source, float dmg) {
        String sourceName;
        try {
            sourceName = source.getMsgId();
        } catch (Throwable t) {
            sourceName = "?";
        }
        try {
            boolean result = target.hurt(source, dmg);
            ModLog.attack("target.hurt(" + sourceName + ", " + dmg + ")", player, target,
                    "result=" + result + " health=" + safeHealth(target));
        } catch (Throwable t) {
            ModLog.attack("target.hurt(" + sourceName + ", " + dmg + ")", player, target, "抛出异常=" + t);
        }
    }

    private static String safeHealth(LivingEntity target) {
        try {
            return String.valueOf(target.getHealth());
        } catch (Throwable t) {
            return "?";
        }
    }

    private static boolean safeBool(LivingEntity target) {
        try {
            return target.isDeadOrDying();
        } catch (Throwable t) {
            return false;
        }
    }

    public static void scheduleDelayedKill(LivingEntity target, Player player, Level level) {
        UUID targetId = target.getUUID();
        ScheduledKill existing = ModConstants.SCHEDULED_KILLS.get(targetId);
        if (existing != null) {
            existing.retriesLeft = ScheduledKill.MAX_RETRIES;
            existing.tickCounter = 0;
            ModLog.attack("scheduleDelayedKill 重置", player, target);
            return;
        }
        ModConstants.SCHEDULED_KILLS.put(targetId,
                new ScheduledKill(targetId, player.getUUID(), level.dimension()));
        ModLog.attack("scheduleDelayedKill 注册延迟补刀", player, target);
    }

    public static void processScheduledKills(MinecraftServer server) {
        List<ScheduledKill> tasks = new ArrayList<>(ModConstants.SCHEDULED_KILLS.values());
        for (ScheduledKill task : tasks) {
            task.tickCounter++;
            if (task.tickCounter < ScheduledKill.RETRY_INTERVAL) continue;
            task.tickCounter = 0;

            ServerLevel level = server.getLevel(task.dimension);
            if (level == null) {
                ModLog.attack("processScheduledKills 丢弃任务：维度不存在", null, null,
                        "targetUuid=" + task.entityId + " dimension=" + task.dimension.location());
                ModConstants.SCHEDULED_KILLS.remove(task.entityId);
                continue;
            }

            Entity entity = level.getEntity(task.entityId);
            if (!(entity instanceof LivingEntity target)) {
                ModLog.attack("processScheduledKills 丢弃任务：目标实体不存在", null, null,
                        "targetUuid=" + task.entityId);
                ModConstants.SCHEDULED_KILLS.remove(task.entityId);
                continue;
            }

            task.retriesLeft--;
            // 归属玩家要在「转入死亡锁」之前解析：死亡锁是按玩家的开关，锁必须记名。
            Player scheduledAttacker = server.getPlayerList().getPlayer(task.attackerId);
            if (task.retriesLeft <= 0) {
                ModLog.attack("processScheduledKills 重试耗尽，转入死亡锁", scheduledAttacker, target,
                        "retriesLeft=" + task.retriesLeft);
                lockTarget(target, scheduledAttacker);
                ModConstants.SCHEDULED_KILLS.remove(task.entityId);
                continue;
            }

            AttackTargets.enter(task.entityId);
            try {
                Player attacker = scheduledAttacker;
                ModLog.attack("processScheduledKills 延迟补刀", attacker, target,
                        "retriesLeft=" + task.retriesLeft + " health=" + safeHealth(target));
                // 延迟补刀：血量直写统一走 AttackHealthWriter（全局 setHealth 开关 + 可改值），
                // 上限归零同口径。原先"反射/非反射"两个分支写的是同一组动作，已合并。
                AttackHealthWriter.write(target, attacker, "processScheduledKills");
                AttackHealthWriter.applyMaxHealth(target, attacker);

                boolean result = applyStarDamage(target, attacker, level, "processScheduledKills");
                ModLog.attack("processScheduledKills target.hurt(star_sword_absolute)", attacker, target,
                        "result=" + result + " health=" + safeHealth(target));

                lockTarget(target, attacker);
            } finally {
                AttackTargets.exit(task.entityId);
            }
            ModConstants.SCHEDULED_KILLS.remove(task.entityId);
        }
    }

    /** 死亡锁最长持续 tick 数：锁定后目标若迟迟不被移除/不真正死亡，观察窗口到期即自动解除。 */
    public static final int KILL_LOCK_MAX_TICKS = 120;
    /**
     * 单个目标“强制击杀（血量归零 + 伤害补刀）”的总调用上限。
     * 之前每 tick 无脑调用一次 setHealth(0)/补刀直到锁过期（120 tick），会造成持续卡顿；
     * 现在只有目标“仍活着”时才消耗一次该配额，配额用尽即解除锁，避免太多无谓触发。
     */
    public static final int KILL_LOCK_MAX_FORCE_HITS = 50;

    /**
     * 把目标加入“死亡锁”。KILLED_BY_STAR_SWORD 供 Mixin 在任意 setHealth 后兜底归零，
     * KILL_LOCK_TTL 是锁的剩余 tick，KILL_LOCK_FORCE_LEFT 是本锁剩余的强制击杀配额。
     * 玩家目标不锁定：玩家死亡重生使用同一 UUID，若锁定会在其重生后形成无休止的追逐压制。
     */
    public static void lockTarget(LivingEntity target) {
        lockTarget(target, null);
    }

    /**
     * 把目标加入“死亡锁”，并记下"是谁锁的"。KILLED_BY_STAR_SWORD 供 Mixin 在任意 setHealth 后
     * 兜底归零，KILL_LOCK_TTL 是锁的剩余 tick，KILL_LOCK_FORCE_LEFT 是本锁剩余的强制击杀配额。
     * 玩家目标不锁定：玩家死亡重生使用同一 UUID，若锁定会在其重生后形成无休止的追逐压制。
     *
     * <p>按玩家：闸门读 {@code owner} 的开关；{@code owner == null}（后台补刀/离线投掷者）
     * 回落到启动默认值。归属写进 {@link ModConstants#KILL_LOCK_OWNER}，每 tick 的
     * {@link #enforceDeathLocks} 靠它决定要不要继续压制。
     */
    public static void lockTarget(LivingEntity target, @Nullable Player owner) {
        UUID ownerId = owner == null ? null : owner.getUUID();
        // A7（可开关，按玩家）：关闭死亡锁时这里整段不生效——不写 KILL_LOCK_*、不写 KILLED_BY_STAR_SWORD，
        // 因此每 tick 的 enforceDeathLocks 也没有目标可维护。
        if (!AttackOptions.deathLock(ownerId)) {
            ModLog.attack("lockTarget 跳过：死亡锁开关已关闭", owner, target,
                    "归属玩家=" + (ownerId == null ? "无" : ownerId));
            return;
        }
        if (target == null || target.level().isClientSide || target instanceof Player) return;
        ModConstants.KILL_LOCK_TTL.put(target.getUUID(), KILL_LOCK_MAX_TICKS);
        ModConstants.KILL_LOCK_FORCE_LEFT.put(target.getUUID(), KILL_LOCK_MAX_FORCE_HITS);
        if (ownerId == null) {
            ModConstants.KILL_LOCK_OWNER.remove(target.getUUID());
        } else {
            ModConstants.KILL_LOCK_OWNER.put(target.getUUID(), ownerId);
        }
        ModConstants.KILLED_BY_STAR_SWORD.add(target.getUUID());
        // 先落一个最保守的档位（只打星辉伤害），真正"这次用了什么"由调用方随后用 setLockProfile 覆盖。
        ModConstants.KILL_LOCK_PROFILE.put(target.getUUID(), KillLockProfile.starSwordOnly());
        ModLog.attack("lockTarget 加入死亡锁", owner, target,
                "ttl=" + KILL_LOCK_MAX_TICKS + " forceHits=" + KILL_LOCK_MAX_FORCE_HITS
                        + " 归属=" + (ownerId == null ? "无" : ownerId));
    }

    /**
     * 记录"这次攻击到底用了哪些手段"，死亡锁之后每 tick 按它重放。
     *
     * <p>必须在 {@link #lockTarget} 之后调用；没上锁的目标调用它不会有副作用。
     * 典型用法：左键攻击记录"未移除 + 是否清零"，清场路径记录"会移除 + 用哪一档"。
     */
    public static void setLockProfile(LivingEntity target, KillLockProfile profile) {
        if (target == null || profile == null) {
            return;
        }
        UUID id = target.getUUID();
        if (!ModConstants.KILL_LOCK_TTL.containsKey(id)) {
            return;
        }
        ModConstants.KILL_LOCK_PROFILE.put(id, profile);
        ModLog.attack("setLockProfile 记录攻击档位", null, target, profile.describe());
    }

    /** 读当前锁的档位；没有记录时回落到"只打星辉伤害"。 */
    public static KillLockProfile lockProfile(UUID id) {
        return ModConstants.KILL_LOCK_PROFILE.getOrDefault(id, KillLockProfile.starSwordOnly());
    }

    private static void releaseLock(UUID id) {
        ModConstants.KILL_LOCK_TTL.remove(id);
        ModConstants.KILL_LOCK_FORCE_LEFT.remove(id);
        ModConstants.KILL_LOCK_OWNER.remove(id);
        ModConstants.KILL_LOCK_PROFILE.remove(id);
        ModConstants.KILLED_BY_STAR_SWORD.remove(id);
        ModConstants.LOOT_DROPPED.remove(id);
        ModLog.log(ModLog.ATTACK, "releaseLock 解除死亡锁 targetUuid=" + id);
    }

    /**
     * 每 tick 开头调用：对所有“死亡锁”目标做死亡压制。
     * 目标已被移除或锁定超时 → 解除锁；仍活着 → 消耗一次强制击杀配额重新处决。
     *
     * <p>归属玩家把死亡锁关掉时，他的锁在下一次 tick 就被释放（不必等观察窗口到期）。
     */
    public static void enforceDeathLocks(MinecraftServer server) {
        int locks = ModConstants.KILL_LOCK_TTL.size();
        if (locks > 0) {
            // 每 tick 都会跑：正常维持死亡锁时限频 40t 输出一次；单个目标的异常/回退另见 enforceLockedTarget。
            ModLog.attackThrottled("KillHelper.enforceDeathLocks", ModLog.TICK_INTERVAL,
                    "enforceDeathLocks[层=每tick死亡锁] 正在维护锁", null, null,
                    "锁定目标数=" + locks);
        }
        for (UUID id : new ArrayList<>(ModConstants.KILL_LOCK_TTL.keySet())) {
            UUID ownerId = ModConstants.KILL_LOCK_OWNER.get(id);
            // 归属玩家在线时才用他的开关裁决；离线（或取不到 player）时按加锁时的记录继续重放，
            // 否则玩家一下线，他的锁就永远停在那里（A2 与 A7 的组合失效）。
            if (ownerId != null && isOwnerOnline(server, ownerId) && !AttackOptions.deathLock(ownerId)) {
                ModLog.attack("enforceDeathLocks 归属玩家已关闭死亡锁，解除锁", null, null,
                        "targetUuid=" + id + " 归属=" + ownerId);
                releaseLock(id);
                continue;
            }
            LivingEntity target = findLockedEntity(server, id);
            if (target == null) {
                ModLog.attack("enforceDeathLocks 目标找不到，解除锁", null, null, "targetUuid=" + id);
                releaseLock(id);
                continue;
            }
            int remaining = ModConstants.KILL_LOCK_TTL.getOrDefault(id, 0) - 1;
            if (remaining <= 0) {
                ModLog.attack("enforceDeathLocks 锁观察窗口到期，解除锁", null, target,
                        "targetUuid=" + id + " health=" + safeHealth(target));
                releaseLock(id);
                continue;
            }
            ModConstants.KILL_LOCK_TTL.put(id, remaining);
            enforceLockedTarget(target, id);
        }
    }

    private static LivingEntity findLockedEntity(MinecraftServer server, UUID id) {
        for (ServerLevel level : server.getAllLevels()) {
            Entity entity = level.getEntity(id);
            if (entity instanceof LivingEntity living && !living.isRemoved()) {
                return living;
            }
        }
        return null;
    }

    /**
     * 单个锁定目标的死亡锁维护（每 tick 开头执行一次）：
     * 1) 血量已 ≤0（死亡流程/死亡动画进行中）：只释放锁，绝不删除实体。原版生物会由原版
     *    tickDeath 在 ~20 tick 内自行移除（mc-src LivingEntity.java:567-571）；模组生物若
     *    自己不移除就留着，等玩家 shift+右键清场。remove 的唯一入口是
     *    LootHelper.forceRemoveAndDrop（仅 clearMobsInRadius / shift+右键触发）。
     * 2) 血量仍 >0（首次击杀失败，或被其他模组复活/限伤顶住）：才消耗一次强制击杀配额，
     *    先走伤害管道触发正式 die()，伤害被吞再清复活字段并直写血量归零，交由原版死亡流程收尾。
     *    配额用尽（KILL_LOCK_MAX_FORCE_HITS=50）即解除本锁，避免每 tick 无限触发。
     */
    public static void enforceLockedTarget(LivingEntity target, UUID id) {
        // A7（可开关，按玩家）：与 enforceDeathLocks 同口径，供任何直接调用方保持一致。
        UUID ownerId = ModConstants.KILL_LOCK_OWNER.get(id);
        // 归属玩家在线时按他的开关裁决；离线时按加锁时的记录继续重放（否则玩家一下线锁就永久停住）。
        boolean ownerOnline = ownerId != null && isOwnerOnline(target.getServer(), ownerId);
        if (ownerOnline && !AttackOptions.deathLock(ownerId)) {
            return;
        }
        if (target.isRemoved()) {
            ModLog.attack("enforceLockedTarget 目标已移除，解绑", null, target);
            releaseLock(id);
            return;
        }
        if (target.getHealth() <= 0.0F) {
            // 血量已归零：只释放锁，绝不删除实体。原版生物会由原版 tickDeath 在 ~20 tick 内自行
            // 移除（mc-src LivingEntity.java:567-571）；模组生物若自己不移除就留着，等玩家
            // shift+右键清场。remove 的唯一入口是 LootHelper.forceRemoveAndDrop（仅 shift+右键触发）。
            ModLog.attack("enforceLockedTarget 血量已归零，释放锁（不删实体）", null, target,
                    "health=" + safeHealth(target));
            releaseLock(id);
            return;
        }

        int forceLeft = ModConstants.KILL_LOCK_FORCE_LEFT.getOrDefault(id, 0);
        if (forceLeft <= 0) {
            ModLog.attack("enforceLockedTarget 强制击杀配额用尽，释放锁", null, target);
            releaseLock(id);
            return;
        }
        ModConstants.KILL_LOCK_FORCE_LEFT.put(id, forceLeft - 1);

        // ============ 按"这次攻击的档位"重放（不再写死三件套） ============
        Player owner = null;
        MinecraftServer server = target.getServer();
        if (ownerId != null && server != null) {
            owner = server.getPlayerList().getPlayer(ownerId);
        }
        KillLockProfile profile = lockProfile(id);

        // 1) 伤害：星辉伤害恒定；原调用用过"全部伤害类型"、且玩家此刻仍开着，才重放那 30 种。
        boolean absoluteResult = applyStarDamage(target, owner, target.level(), "enforceLockedTarget");
        boolean allTypes = false;
        // owner 离线时按加锁时的记录重放（不再因为读不到玩家开关而退化）。
        if (profile.allDamageTypes && (owner == null || AttackOptions.allDamageTypes(ownerId))) {
            try {
                applyAllDamageTypes(target, owner, target.level());
                allTypes = true;
            } catch (Throwable ignored) {
                // 单条伤害异常不能打断压制
            }
        }

        // 2) 写血量：与原调用同口径（受 setHealth 全局开关与改值控制）。
        AttackHealthWriter.write(target, owner, "enforceLockedTarget");

        // 3) 反射清零：原调用做过才重放（总闸与无差别清零子闸都在链内自行判断）。
        if (profile.zeroing && target.getHealth() > 0.0F) {
            ZeroingChain.apply(target, owner, "enforceLockedTarget");
        }

        ModLog.attackThrottled("KillHelper.enforceLockedTarget:" + id, ModLog.TICK_INTERVAL,
                "enforceLockedTarget[层=每tick死亡锁] 按档位重放", null, target,
                "档位=" + profile.describe()
                        + " forceLeftAfter=" + (forceLeft - 1)
                        + " hurt(absolute)=" + absoluteResult + " 全部类型=" + allTypes
                        + " health=" + safeHealth(target));

        // 4) 移除：只有"原调用带移除"且玩家此刻仍开着移除时才做；做完即解锁（目标已不在）。
        // 攻击侧接线（唯一一行）：移除之前先按开关尝试断根（开关默认关；冷却防每 tick 重扫）。
        cn.autoforged.star_sword_mod_1785589476.sever.SeverEngine.trySever(
                target, owner,
                target.level() instanceof ServerLevel lockLevel ? lockLevel : null,
                "enforceLockedTarget");
        if (profile.wantsRemove(owner) && target.level() instanceof ServerLevel serverLevel) {
            RemoveDepth depth = profile.removeDepth;
            if (depth == RemoveDepth.LIST) {
                EntityRemover.clearFromLists(target, serverLevel);
            } else if (depth == RemoveDepth.HARD) {
                EntityRemover.hardRemove(target, serverLevel);
            } else {
                LootHelper.forceRemoveAndDrop(target, target.level());
            }
            ModLog.attack("enforceLockedTarget 按档位移除实体", null, target, "档位=" + depth.label());
            releaseLock(id);
        }
    }
}
