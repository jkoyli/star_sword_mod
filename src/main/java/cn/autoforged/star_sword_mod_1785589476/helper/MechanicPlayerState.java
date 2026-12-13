package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.sever.SeverOptions;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.player.Player;

import java.util.UUID;

/**
 * 玩家级机制开关的持久化：写玩家 {@code PersistentData}（跟存档走、跨死亡克隆、跨重启）。
 *
 * <p>改造前只有防缴械与移除模式是 NBT 的，反击/反射存在 {@code ModConstants} 的
 * {@code Map<UUID,Boolean>} 里（重启即丢、重登即丢）。现在四项统一：
 * <ul>
 *   <li>{@code anti_disarm} 仍委托 {@link AntiDisarm}（移除相关的旧键见 {@link #syncFromNbt} 里的迁移），
 *       沿用原有 NBT 键，老存档无需迁移；</li>
 *   <li>{@code counterattack} / {@code reflection} 新增独立 NBT 键，并镜像进
 *       {@link ModConstants} 的内存表——战斗逻辑读的是那张表，改它的成本高于写两份；</li>
 *   <li>{@link #syncFromNbt(Player)} 在登录/克隆时把 NBT 灌回内存表。</li>
 * </ul>
 */
public final class MechanicPlayerState {

    /** 反击之符（新增 NBT 键）。 */
    public static final String NBT_COUNTERATTACK = "StarSwordCounterAttack";
    /** 反射之符（新增 NBT 键）。 */
    public static final String NBT_REFLECTION = "StarSwordReflection";

    private MechanicPlayerState() {
    }

    static {
        // 危险区③ 的审计出口：RemovalPolicy 刻意保持"零 Minecraft 依赖"（可离线断言），
        // 日志由这里接到 ModLog。任何移除放行都会留下 removal.player.removed。
        RemovalPolicy.setAudit(line -> ModLog.defense(line, null));
    }

    /** 读取玩家当前值。 */
    public static boolean get(Player player, String id) {
        if (player == null) {
            return false;
        }
        UUID uuid = player.getUUID();
        CompoundTag data = player.getPersistentData();
        return switch (id) {
            case "anti_disarm" -> AntiDisarm.isEnabled(player);
            case "counterattack" -> ModConstants.COUNTERATTACK_ENABLED.getOrDefault(uuid,
                    data.getBoolean(NBT_COUNTERATTACK));
            case "reflection" -> ModConstants.REFLECTION_ENABLED.getOrDefault(uuid,
                    data.getBoolean(NBT_REFLECTION));
            // 攻击侧开关：面板要显示的值必须与闸门实际读的值同源，所以读运行期镜像而不是 NBT。
            case "attack_all_damage_types" -> AttackOptions.allDamageTypes(uuid);
            case "attack_death_lock" -> AttackOptions.deathLock(uuid);
            case "attack_item_attraction" -> AttackOptions.itemAttraction(uuid);
            case "attack_clear_remove" -> AttackOptions.clearRemove(uuid);
            case "attack_clear_items" -> AttackOptions.clearItems(uuid);
            case "attack_clear_xp" -> AttackOptions.clearXp(uuid);
            case "attack_set_health" -> AttackOptions.setHealthEnabled(uuid);
            case "attack_max_health" -> AttackOptions.maxHealthEnabled(uuid);
            case "attack_star_damage" -> AttackOptions.starDamageEnabled(uuid);
            case "attack_root_sever" -> SeverOptions.enabled(uuid);
            case "attack_root_sever_remove_entity" -> SeverOptions.removeEntity(uuid);
            case "attack_root_sever_only_when_survives" -> SeverOptions.onlyWhenSurvives(uuid);
            // 危险区三条：与攻击侧其它项同源，读运行期镜像（闸门读的也是它）。
            case "attack_dispatch_hollow" -> AttackOptions.dispatchHollow(uuid);
            case "attack_dispatch_swapcontainer" -> AttackOptions.dispatchSwapContainer(uuid);
            case "attack_remove_including_players" -> AttackOptions.removeIncludingPlayers(uuid);
            default -> data.getBoolean(persistKey(id));
        };
    }

    /** 写入玩家当前值（NBT + 内存表双写，保证战斗逻辑与下次登录都一致）。 */
    public static void set(Player player, String id, boolean value) {
        if (player == null) {
            return;
        }
        UUID uuid = player.getUUID();
        CompoundTag data = player.getPersistentData();
        switch (id) {
            case "anti_disarm" -> AntiDisarm.setEnabled(player, value);
            case "counterattack" -> {
                data.putBoolean(NBT_COUNTERATTACK, value);
                ModConstants.COUNTERATTACK_ENABLED.put(uuid, value);
            }
            case "reflection" -> {
                data.putBoolean(NBT_REFLECTION, value);
                ModConstants.REFLECTION_ENABLED.put(uuid, value);
            }
            // 攻击侧：NBT 是持久化真身，AttackOptions 里的表是运行期镜像（闸门读它）。
            case "attack_all_damage_types" -> {
                data.putBoolean(persistKey(id), value);
                AttackOptions.setAllDamageTypes(uuid, value);
            }
            case "attack_death_lock" -> {
                data.putBoolean(persistKey(id), value);
                AttackOptions.setDeathLock(uuid, value);
            }
            case "attack_item_attraction" -> {
                data.putBoolean(persistKey(id), value);
                AttackOptions.setItemAttraction(uuid, value);
            }
            case "attack_clear_remove" -> {
                data.putBoolean(persistKey(id), value);
                AttackOptions.setClearRemove(uuid, value);
            }
            case "attack_clear_items" -> {
                data.putBoolean(persistKey(id), value);
                AttackOptions.setClearItems(uuid, value);
            }
            case "attack_clear_xp" -> {
                data.putBoolean(persistKey(id), value);
                AttackOptions.setClearXp(uuid, value);
            }
            case "attack_set_health" -> {
                data.putBoolean(persistKey(id), value);
                AttackOptions.setSetHealthEnabled(uuid, value);
            }
            case "attack_max_health" -> {
                data.putBoolean(persistKey(id), value);
                AttackOptions.setMaxHealthEnabled(uuid, value);
            }
            case "attack_star_damage" -> {
                data.putBoolean(persistKey(id), value);
                AttackOptions.setStarDamageEnabled(uuid, value);
            }
            case "attack_root_sever" -> {
                data.putBoolean(persistKey(id), value);
                SeverOptions.setEnabled(uuid, value);
            }
            case "attack_root_sever_remove_entity" -> {
                data.putBoolean(persistKey(id), value);
                SeverOptions.setRemoveEntity(uuid, value);
            }
            case "attack_root_sever_only_when_survives" -> {
                data.putBoolean(persistKey(id), value);
                SeverOptions.setOnlyWhenSurvives(uuid, value);
            }
            // 危险区：NBT 是持久化真身，AttackOptions 表是闸门读的运行期镜像。
            case "attack_dispatch_hollow" -> {
                data.putBoolean(persistKey(id), value);
                AttackOptions.setDispatchHollow(uuid, value);
            }
            case "attack_dispatch_swapcontainer" -> {
                data.putBoolean(persistKey(id), value);
                AttackOptions.setDispatchSwapContainer(uuid, value);
            }
            case "attack_remove_including_players" -> {
                data.putBoolean(persistKey(id), value);
                AttackOptions.setRemoveIncludingPlayers(uuid, value);
                // 只放宽 RemovalPolicy 的玩家豁免这一层；血量/死亡/存在性逻辑一概不动。
                RemovalPolicy.setExemptDisabled(uuid, value);
            }
            default -> data.putBoolean(persistKey(id), value);
        }
    }

    /**
     * 登录/克隆后把 NBT 灌回内存表。
     *
     * <p>只在 NBT 里已有显式记录时才写，避免把「从没设置过」的默认值硬塞进表里，
     * 那属于 {@link ModConstants#COUNTERATTACK_DEFAULT_ENABLED} 的职责。
     */
    public static void syncFromNbt(Player player) {
        if (player == null) {
            return;
        }
        UUID uuid = player.getUUID();
        CompoundTag data = player.getPersistentData();
        if (data.contains(NBT_COUNTERATTACK)) {
            ModConstants.COUNTERATTACK_ENABLED.put(uuid, data.getBoolean(NBT_COUNTERATTACK));
        }
        if (data.contains(NBT_REFLECTION)) {
            ModConstants.REFLECTION_ENABLED.put(uuid, data.getBoolean(NBT_REFLECTION));
        }
        // 攻击侧：NBT -> 运行期镜像。缺键不写，让闸门回落到启动默认值。
        // 2.3.14 迁移：旧的「移除模式」(Shift+C) 与「硬摘除」已并入「移除深度」。
        // 老存档里开过其中任意一个，就等价于"清场移除 + 清列表档"，行为保持不变。
        boolean legacyRemoveMode = data.contains(RemoveMode.NBT_ENABLED)
                && data.getBoolean(RemoveMode.NBT_ENABLED);
        String legacyHardKey = persistKey("attack_clear_hard_remove");
        boolean legacyHardRemoved = data.contains(legacyHardKey) && data.getBoolean(legacyHardKey);
        if ((legacyRemoveMode || legacyHardRemoved) && !data.contains(persistKey("attack_remove_depth"))) {
            data.putDouble(persistKey("attack_remove_depth"), RemoveDepth.LIST.code());
            AttackOptions.setRemoveDepth(uuid, RemoveDepth.LIST);
            data.putBoolean(persistKey("attack_clear_remove"), true);
            AttackOptions.setClearRemove(uuid, true);
            ModLog.log(ModLog.DEFENSE, "MechanicPlayerState 迁移旧移除开关 -> 深度=清列表 玩家=" + uuid);
        }
        if (data.contains(persistKey("attack_all_damage_types"))) {
            AttackOptions.setAllDamageTypes(uuid, data.getBoolean(persistKey("attack_all_damage_types")));
        }
        if (data.contains(persistKey("attack_death_lock"))) {
            AttackOptions.setDeathLock(uuid, data.getBoolean(persistKey("attack_death_lock")));
        }
        if (data.contains(persistKey("attack_item_attraction"))) {
            AttackOptions.setItemAttraction(uuid, data.getBoolean(persistKey("attack_item_attraction")));
        }
        if (data.contains(persistKey("attack_clear_remove"))) {
            AttackOptions.setClearRemove(uuid, data.getBoolean(persistKey("attack_clear_remove")));
        }
        if (data.contains(persistKey("attack_clear_items"))) {
            AttackOptions.setClearItems(uuid, data.getBoolean(persistKey("attack_clear_items")));
        }
        if (data.contains(persistKey("attack_clear_xp"))) {
            AttackOptions.setClearXp(uuid, data.getBoolean(persistKey("attack_clear_xp")));
        }
        if (data.contains(NBT_AREA_RADIUS)) {
            AttackOptions.setAreaRadius(uuid, data.getDouble(NBT_AREA_RADIUS));
        }
        if (data.contains(NBT_PROJECTILE_SPLASH)) {
            AttackOptions.setProjectileSplash(uuid, data.getDouble(NBT_PROJECTILE_SPLASH));
        }
        if (data.contains(NBT_REMOVE_DEPTH)) {
            AttackOptions.setRemoveDepth(uuid, RemoveDepth.fromCode((int) Math.round(data.getDouble(NBT_REMOVE_DEPTH))));
        }
        // 危险区三条：缺键不写（保持"默认关"）；存档里显式开过的要原样恢复，
        // 否则重登后"面板显示开、闸门却按关跑"。
        if (data.contains(persistKey("attack_dispatch_hollow"))) {
            AttackOptions.setDispatchHollow(uuid, data.getBoolean(persistKey("attack_dispatch_hollow")));
        }
        if (data.contains(persistKey("attack_dispatch_swapcontainer"))) {
            AttackOptions.setDispatchSwapContainer(uuid,
                    data.getBoolean(persistKey("attack_dispatch_swapcontainer")));
        }
        if (data.contains(persistKey("attack_remove_including_players"))) {
            boolean enabled = data.getBoolean(persistKey("attack_remove_including_players"));
            AttackOptions.setRemoveIncludingPlayers(uuid, enabled);
            // 存档里开着 = 本次会话继续放宽玩家豁免（关闭保存的则保持默认的"豁免"）。
            RemovalPolicy.setExemptDisabled(uuid, enabled);
        }
    }

    // ===================== 数值项 =====================

    /** 攻击侧数值项的 NBT 键（显式命名，方便在存档里一眼认出）。 */
    public static final String NBT_AREA_RADIUS = "StarSwordMechanic.attack_area_radius";
    /** 投射物溅射半径的 NBT 键。 */
    public static final String NBT_PROJECTILE_SPLASH = "StarSwordMechanic.attack_projectile_splash";
    /** 移除深度的 NBT 键（0=普通remove / 1=清列表；旧存档的 1(HARD)、2(LIST) 都映射到清列表）。 */
    public static final String NBT_REMOVE_DEPTH = "StarSwordMechanic.attack_remove_depth";

    /** 读取玩家当前的数值项；未知 id 返回 {@link Double#NaN}，由调用方回落到注册表默认值。 */
    public static double getNumber(Player player, String id) {
        if (player == null) {
            return Double.NaN;
        }
        UUID uuid = player.getUUID();
        return switch (id) {
            case "attack_area_radius" -> AttackOptions.areaRadius(uuid);
            case "attack_projectile_splash" -> AttackOptions.projectileSplash(uuid);
            case "attack_remove_depth" -> AttackOptions.removeDepth(uuid).code();
            case "attack_write_layer" -> AttackOptions.writeLayer(uuid).code;
            case "attack_zeroing_mode" -> AttackOptions.zeroingMode(uuid).code;
            case "attack_set_health_value" -> AttackOptions.setHealthValue(uuid);
            case "attack_max_health_value" -> AttackOptions.maxHealthValue(uuid);
            case "attack_star_damage_value" -> AttackOptions.starDamageValue(uuid);
            case "attack_blade_damage" -> AttackOptions.bladeDamage(uuid);
            case "attack_root_sever_mode" -> SeverOptions.mode(uuid).code;
            default -> player.getPersistentData().contains(persistKey(id))
                    ? player.getPersistentData().getDouble(persistKey(id))
                    : Double.NaN;
        };
    }

    /** 写入数值项（NBT + 运行期镜像双写）。 */
    public static void setNumber(Player player, String id, double value) {
        if (player == null) {
            return;
        }
        UUID uuid = player.getUUID();
        CompoundTag data = player.getPersistentData();
        switch (id) {
            case "attack_area_radius" -> {
                data.putDouble(NBT_AREA_RADIUS, value);
                AttackOptions.setAreaRadius(uuid, value);
            }
            case "attack_remove_depth" -> {
                data.putDouble(persistKey(id), value);
                AttackOptions.setRemoveDepth(uuid, RemoveDepth.fromCode((int) Math.round(value)));
            }
            case "attack_write_layer" -> {
                data.putDouble(persistKey(id), value);
                AttackOptions.setWriteLayer(uuid, AttackOptions.WriteLayer.fromCode((int) Math.round(value)));
            }
            case "attack_zeroing_mode" -> {
                data.putDouble(persistKey(id), value);
                AttackOptions.setZeroingMode(uuid, AttackOptions.ZeroingMode.fromCode((int) Math.round(value)));
            }
            case "attack_set_health_value" -> {
                data.putDouble(persistKey(id), value);
                AttackOptions.setSetHealthValue(uuid, value);
            }
            case "attack_max_health_value" -> {
                data.putDouble(persistKey(id), value);
                AttackOptions.setMaxHealthValue(uuid, value);
            }
            case "attack_star_damage_value" -> {
                data.putDouble(persistKey(id), value);
                AttackOptions.setStarDamageValue(uuid, value);
            }
            case "attack_blade_damage" -> {
                data.putDouble(persistKey(id), value);
                AttackOptions.setBladeDamage(uuid, value);
            }
            case "attack_root_sever_mode" -> {
                data.putDouble(persistKey(id), value);
                SeverOptions.setMode(uuid, SeverOptions.Mode.fromCode((int) Math.round(value)));
            }
            case "attack_projectile_splash" -> {
                data.putDouble(NBT_PROJECTILE_SPLASH, value);
                AttackOptions.setProjectileSplash(uuid, value);
            }
            default -> data.putDouble(persistKey(id), value);
        }
    }

    /** 删除数值项的存档记录，并清掉运行期镜像（面板「删档」）。 */
    public static void clearNumber(Player player, String id) {
        if (player == null) {
            return;
        }
        CompoundTag data = player.getPersistentData();
        switch (id) {
            case "attack_area_radius" -> data.remove(NBT_AREA_RADIUS);
            case "attack_projectile_splash" -> data.remove(NBT_PROJECTILE_SPLASH);
            case "attack_remove_depth" -> data.remove(persistKey(id));
            case "attack_write_layer" -> data.remove(persistKey(id));
            case "attack_zeroing_mode" -> data.remove(persistKey(id));
            case "attack_set_health_value" -> data.remove(persistKey(id));
            case "attack_max_health_value" -> data.remove(persistKey(id));
            case "attack_star_damage_value" -> data.remove(persistKey(id));
            case "attack_blade_damage" -> data.remove(persistKey(id));
            case "attack_root_sever_mode" -> data.remove(persistKey(id));
            default -> data.remove(persistKey(id));
        }
        AttackOptions.clear(player.getUUID(), id);
    }

    /** 一批玩家级开关键，供克隆时整体搬运。 */
    public static void copyTo(CompoundTag from, CompoundTag to) {
        if (from == null || to == null) {
            return;
        }
        for (String key : new String[]{NBT_COUNTERATTACK, NBT_REFLECTION}) {
            if (from.contains(key)) {
                to.putBoolean(key, from.getBoolean(key));
            }
        }
        // 攻击侧（开关 + 数值）统一用 StarSwordMechanic. 前缀，整类搬运，新增项不用再改这里。
        for (String key : from.getAllKeys()) {
            if (key.startsWith(PERSIST_PREFIX)) {
                to.put(key, from.get(key).copy());
            }
        }
    }

    /**
     * 删除这一项在玩家存档里的记录（面板上的「删除存档项」）。
     *
     * <p>删掉之后 {@link #get} 会回落到注册表默认值，所以效果是「回到默认」而不是「设为相反值」。
     * 内存表里的镜像项一并移除，避免删除存档了、本局却还按旧值跑。
     */
    public static void clear(Player player, String id) {
        if (player == null) {
            return;
        }
        UUID uuid = player.getUUID();
        CompoundTag data = player.getPersistentData();
        switch (id) {
            case "anti_disarm" -> data.remove(AntiDisarm.NBT_ENABLED);
            case "counterattack" -> {
                data.remove(NBT_COUNTERATTACK);
                ModConstants.COUNTERATTACK_ENABLED.remove(uuid);
            }
            case "reflection" -> {
                data.remove(NBT_REFLECTION);
                ModConstants.REFLECTION_ENABLED.remove(uuid);
            }
            // 攻击侧：NBT 与运行期镜像一起清，删完闸门立刻回落到启动默认值。
            case "attack_all_damage_types", "attack_death_lock", "attack_item_attraction",
                 "attack_clear_remove", "attack_clear_items",
                 "attack_clear_xp",
                 "attack_dispatch_hollow", "attack_dispatch_swapcontainer" -> {
                data.remove(persistKey(id));
                AttackOptions.clear(uuid, id);
            }
            // 危险区③删档 = 回到"豁免玩家"：运行期放宽必须同时收回。
            case "attack_remove_including_players" -> {
                data.remove(persistKey(id));
                AttackOptions.clear(uuid, id);
                RemovalPolicy.setExemptDisabled(uuid, false);
            }
            default -> data.remove(persistKey(id));
        }
    }

    private static final String PERSIST_PREFIX = "StarSwordMechanic.";

    private static String persistKey(String id) {
        return PERSIST_PREFIX + id;
    }
}
