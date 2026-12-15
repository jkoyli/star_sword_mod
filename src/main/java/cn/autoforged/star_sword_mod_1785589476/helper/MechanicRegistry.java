package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.dispatch.DispatchPolicy;
import cn.autoforged.star_sword_mod_1785589476.sever.SeverOptions;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.server.ServerLifecycleHooks;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 机制开关注册表 —— 面板上每个开关的唯一声明处。
 *
 * <p>读值/写值只是转调既有的公开入口
 * （{@link AntiDisarm#isEnabled}/{@link RemoveMode#isEnabled}、
 * {@link ModConstants#COUNTERATTACK_ENABLED}、{@link ModConstants#PREVENT_SPAWN_ENABLED} 等），
 * 与符咒右键切换共用同一批副作用；玩家的开关状态写 {@link MechanicPlayerState}（NBT），
 * 全服项由 {@link MechanicService} 记进世界存档。
 *
 * <h2>父子集（2.3.11）</h2>
 * <p>每个声明都带 {@link Def#group 分组}、可选的 {@link Def#parent 父项} 与
 * 可选的 {@link Def#exclusive 互斥组}：
 * <ul>
 *   <li><b>父子是"集"不是"与"</b>：父开关表达"这一组能力整体可用"，子开关表达"只让这一项生效"。
 *       父关掉时子仍可单独打开并生效——闸门判定统一写成 {@code 父 || 子}，
 *       所以父子之间不会互相压制；</li>
 *   <li><b>互斥</b>：同一 {@code exclusive} 组里的开关同时只能开一个，由 {@link #set} 在写入时
 *       自动把同组其它项置为关（机制保留给以后需要"单选"的组）。当前 remove 的
 *       <b>两档互斥</b>不需要它——{@code attack_remove_depth} 本身就是
 *       {@link RemoveDepth} 的二选一（0 普通remove / 1 清列表），
 *       任意时刻只能是其中一档。</li>
 * </ul>
 *
 * <p>之所以要一层注册表，是因为要展示「当前是开还是关」必须有一份服务端权威快照；
 * 这些开关散在多个包里、其中两个没有回同步，没有统一入口就没法一次性发给面板。
 */
public final class MechanicRegistry {

    // ===================== 分组键（面板/编辑器的分页标签） =====================

    /** 防御：缴械/移除模式/符咒/禁生/写入语义。 */
    public static final String GROUP_DEFENSE = "defense";
    /** 攻击：伤害类型/死亡锁/拾取/范围半径/溅射。 */
    public static final String GROUP_ATTACK = "attack";
    /** 清场：移除/硬摘除/掉落物/经验球/移除深度/收尾。 */
    public static final String GROUP_CLEAR = "clear";
    /** 血量：直写/字节码/影子字段/读侧劫持。 */
    public static final String GROUP_HEALTH = "health";
    /** 清零：反射清零/无差别清扫。 */
    public static final String GROUP_ZEROING = "zeroing";
    /** 校验：射线距离/视线。 */
    public static final String GROUP_RAY = "ray";

    /** 分组顺序。 */
    public static final List<String> GROUP_ORDER = List.of(
            GROUP_DEFENSE, GROUP_ATTACK, GROUP_CLEAR, GROUP_HEALTH, GROUP_ZEROING, GROUP_RAY);

    /** 互斥组名：remove 三项只能选一个。 */
    private static final String EXCLUSIVE_REMOVE = "remove";

    /** 开关类型：决定存哪儿、谁能改。 */
    public enum Kind {
        /** 按玩家存储（玩家 NBT 或按 UUID 的内存表），持剑即可切换。 */
        BOOL_PLAYER(0),
        /** 全服共享（静态字段），需要 op2。 */
        BOOL_GLOBAL(2),
        /** 按玩家的数值项（玩家 NBT 的 DoubleTag），持剑即可调；与布尔项同一套鉴权。 */
        NUM_PLAYER(0);

        /** 修改该项所需的最低权限等级。 */
        public final int opLevel;

        Kind(int opLevel) {
            this.opLevel = opLevel;
        }

        /** 是否是数值项（面板/编辑器据此决定画滑杆还是开关）。 */
        public boolean isNumeric() {
            return this == NUM_PLAYER;
        }
    }

    /** 一个开关的声明。 */
    public static final class Def {
        public final String id;
        public final Kind kind;
        public final boolean defaultValue;
        /** 语言键后缀：界面用 {@code gui.<modid>.mech.<id>} 取显示名。 */
        public final BooleanSupplier globalGetter;
        public final Consumer<Boolean> globalSetter;

        // ===== 数值项专用（布尔项忽略这些字段） =====
        public final double defaultNumber;
        public final double numMin;
        public final double numMax;
        public final double numStep;

        // ===== 层级 =====
        /** 分组键（见 {@code GROUP_*}）。 */
        public final String group;
        /** 父项 id；{@code null} 表示这一组的顶层项。 */
        public final String parent;
        /** 互斥组名；同组内同时只能有一个为开。 */
        public final String exclusive;

        /**
         * 是否属于面板「危险区」：默认关、需要额外权限、开启后画红色警示。
         *
         * <p>只有 {@link DispatchPolicy.Danger#IDS} 这三条为真。面板据此插入「危险区」小节标题，
         * 并把说明行在开启时画成红色。
         */
        public final boolean dangerous;

        /** 覆盖 {@link Kind#opLevel} 的最低权限等级；{@code -1} = 用 kind 自带的等级。 */
        public final int opLevelOverride;

        Def(String id, Kind kind, boolean defaultValue,
            BooleanSupplier globalGetter, Consumer<Boolean> globalSetter,
            double defaultNumber, double numMin, double numMax, double numStep,
            String group, String parent, String exclusive) {
            this(id, kind, defaultValue, globalGetter, globalSetter,
                    defaultNumber, numMin, numMax, numStep, group, parent, exclusive, false, -1);
        }

        Def(String id, Kind kind, boolean defaultValue,
            BooleanSupplier globalGetter, Consumer<Boolean> globalSetter,
            double defaultNumber, double numMin, double numMax, double numStep,
            String group, String parent, String exclusive, boolean dangerous, int opLevelOverride) {
            this.id = id;
            this.kind = kind;
            this.defaultValue = defaultValue;
            this.globalGetter = globalGetter;
            this.globalSetter = globalSetter;
            this.defaultNumber = defaultNumber;
            this.numMin = numMin;
            this.numMax = numMax;
            this.numStep = numStep;
            this.group = group == null ? GROUP_ATTACK : group;
            this.parent = parent;
            this.exclusive = exclusive;
            this.dangerous = dangerous;
            this.opLevelOverride = opLevelOverride;
        }

        /** 改这一项所需的实际权限等级：危险项用配置值覆盖，其余走 {@link Kind#opLevel}。 */
        public int opLevel() {
            return this.opLevelOverride >= 0 ? this.opLevelOverride : this.kind.opLevel;
        }

        public boolean isDangerous() {
            return this.dangerous;
        }

        public boolean isPlayerScoped() {
            return this.kind == Kind.BOOL_PLAYER || this.kind == Kind.NUM_PLAYER;
        }

        public boolean isNumeric() {
            return this.kind.isNumeric();
        }

        /**
         * 数值项是不是"自由输入"型：区间 ≥ 1024 的（血量/上限这类）用文本输入而不是滑杆——
         * 0..2048 的滑杆每像素好几滴血，根本调不准。
         */
        public boolean isTextInput() {
            return isNumeric() && this.numMax >= 1024.0D;
        }

        /** 是否是某一组的顶层项（面板上不缩进）。 */
        public boolean isTopLevel() {
            return this.parent == null;
        }
    }

    private static final Map<String, Def> DEFS = new LinkedHashMap<>();

    static {
        // ===================== 防御 =====================

        // 玩家级：四项都写玩家 NBT；快捷键（Shift+Z / Shift+C）已取消，只能从面板切换。
        player("anti_disarm", GROUP_DEFENSE, null, false);
        player("counterattack", GROUP_DEFENSE, null, ModConstants.COUNTERATTACK_DEFAULT_ENABLED);
        player("reflection", GROUP_DEFENSE, null, false);

        // 全服级：对应「禁生之符」右键。它是全局静态字段，所以必须限权。
        global("spawn_prevention", GROUP_DEFENSE, null, false,
                () -> ModConstants.PREVENT_SPAWN_ENABLED,
                value -> {
                    ModConstants.PREVENT_SPAWN_ENABLED = value;
                    if (!value) {
                        ModConstants.PREVENTED_ENTITY_TYPES.clear();
                    }
                });

        // 全服级：防御的血量「写入语义」策略（宽松 / 严格）。
        global("health_lock_strict", GROUP_DEFENSE, null, HealthWritePolicy.isStrict(),
                HealthWritePolicy::isStrict,
                HealthWritePolicy::setStrict);

        // ===================== 攻击（基础手感） =====================

        // 剑本身的攻击力（物品 ATTACK_DAMAGE）：按玩家可调，用输入框打字。
        number("attack_blade_damage", GROUP_ATTACK, null, AttackOptions.bladeDamage(null),
                AttackOptions.BLADE_DAMAGE_MIN, AttackOptions.BLADE_DAMAGE_MAX, AttackOptions.BLADE_DAMAGE_STEP);

        // 星辉伤害：总开关 + 数值（0 = 满额，1..2048 = 固定伤害）。关掉它就只剩 set 写入。
        player("attack_star_damage", GROUP_ATTACK, null, AttackOptions.starDamageEnabled(null));
        number("attack_star_damage_value", GROUP_ATTACK, "attack_star_damage",
                AttackOptions.starDamageValue(null),
                AttackOptions.STAR_DAMAGE_MIN, AttackOptions.STAR_DAMAGE_MAX, AttackOptions.STAR_DAMAGE_STEP);
        player("attack_all_damage_types", GROUP_ATTACK, null, AttackOptions.allDamageTypes(null));
        player("attack_death_lock", GROUP_ATTACK, null, AttackOptions.deathLock(null));
        player("attack_item_attraction", GROUP_ATTACK, null, AttackOptions.itemAttraction(null));
        number("attack_area_radius", GROUP_ATTACK, null, AttackOptions.areaRadius(null),
                AttackOptions.AREA_RADIUS_MIN, AttackOptions.AREA_RADIUS_MAX, AttackOptions.AREA_RADIUS_STEP);
        number("attack_projectile_splash", GROUP_ATTACK, null, AttackOptions.projectileSplash(null),
                AttackOptions.PROJECTILE_SPLASH_MIN, AttackOptions.PROJECTILE_SPLASH_MAX,
                AttackOptions.PROJECTILE_SPLASH_STEP);

        // 危险区（攻击栏）：默认关、默认要求 OP；处置目标 = 本次攻击命中的实体。
        // 两者都必须潜行攻击才执行，且各自有"同玩家同类 30s 一次 / 每会话最多 3 次"的限频。
        dangerousPlayer(DispatchPolicy.Danger.ID_HOLLOW, GROUP_ATTACK);
        dangerousPlayer(DispatchPolicy.Danger.ID_SWAP, GROUP_ATTACK);

        // ===================== 清场（remove 三项互斥） =====================

        // 父：清场要不要真的移除生物。子：硬摘除（父关时子单独开也生效）。
        player("attack_clear_remove", GROUP_CLEAR, null, AttackOptions.clearRemove(null));
        // 断根（RootSever）：目标本体被外置在静态容器里时，直接从容器底层摘掉通往它的引用。
        // 总闸默认关；关掉 = 不扫描、不写内存。子项：模式 / 断根后是否移除实体 / 是否只对存活目标动手。
        player("attack_root_sever", GROUP_CLEAR, null, SeverOptions.enabled(null));
        number("attack_root_sever_mode", GROUP_CLEAR, "attack_root_sever", SeverOptions.mode(null).code,
                0.0D, 1.0D, 1.0D);
        player("attack_root_sever_remove_entity", GROUP_CLEAR, "attack_root_sever",
                SeverOptions.removeEntity(null));
        player("attack_root_sever_only_when_survives", GROUP_CLEAR, "attack_root_sever",
                SeverOptions.onlyWhenSurvives(null));
        player("attack_clear_items", GROUP_CLEAR, "attack_clear_remove", AttackOptions.clearItems(null));
        player("attack_clear_xp", GROUP_CLEAR, "attack_clear_remove", AttackOptions.clearXp(null));
        // 移除深度两档：0=普通 remove / 1=清列表（含义与风险见 helper/RemoveDepth；旧 HARD 已并入 1）。
        number("attack_remove_depth", GROUP_CLEAR, "attack_clear_remove", AttackOptions.removeDepth(null).code(),
                RemoveDepth.minCode(), RemoveDepth.maxCode(), 1.0D);
        // 移除收尾补齐：清列表档不调 remove()，需手工补 stopRiding / 乘客下车 / invalidateCaps。
        // （该项是全局静态开关，所以登记为全服级、需要 op2。）
        global("attack_remove_finish_hooks", GROUP_CLEAR, "attack_clear_remove",
                AttackOptions.removeFinishHooks(),
                AttackOptions::removeFinishHooks,
                AttackOptions::setRemoveFinishHooks);

        // 危险区（移除栏）：只放宽 RemovalPolicy 的玩家豁免这一层。
        // 血量 / 死亡 / 存在性恢复逻辑一律不动；关闭立即恢复豁免（无需重启）。
        dangerousPlayer(DispatchPolicy.Danger.ID_REMOVE_PLAYERS, GROUP_CLEAR);

        // ===================== 血量直写 / 读取 =====================

        // 当前血量：开关 + 数值（数值可在面板里直接输入）。
        player("attack_set_health", GROUP_HEALTH, null, AttackOptions.setHealthEnabled(null));
        number("attack_set_health_value", GROUP_HEALTH, "attack_set_health",
                AttackOptions.setHealthValue(null),
                AttackOptions.HEALTH_VALUE_MIN, AttackOptions.HEALTH_VALUE_MAX, 1.0D);
        // 血量上限：独立开关 + 独立数值（与当前血量互不影响）。
        player("attack_max_health", GROUP_HEALTH, null, AttackOptions.maxHealthEnabled(null));
        number("attack_max_health_value", GROUP_HEALTH, "attack_max_health",
                AttackOptions.maxHealthValue(null),
                AttackOptions.MAX_HEALTH_MIN, AttackOptions.MAX_HEALTH_MAX, 1.0D);
        // 字节码解析血量字段：写血量的第 1 层（父关时仍可单独开，届时由影子写入触发写入）。
        global("attack_bytecode_health", GROUP_HEALTH, "attack_set_health", AttackOptions.bytecodeHealth(),
                AttackOptions::bytecodeHealth,
                AttackOptions::setBytecodeHealth);
        // 影子字段一并写入：只写"与血量同步"的字段，替代无差别清扫。
        global("attack_shadow_write", GROUP_HEALTH, "attack_set_health", AttackOptions.shadowWrite(),
                AttackOptions::shadowWrite,
                AttackOptions::setShadowWrite);
        // 写血量用哪一层（自动 / 只写同步键 / 只调 setHealth）：父项关掉时也可单独调。
        number("attack_write_layer", GROUP_HEALTH, "attack_set_health",
                AttackOptions.writeLayer(null).code, 0.0D, 2.0D, 1.0D);
        global("attack_get_health", GROUP_HEALTH, null, AttackOptions.getHealthEnabled(),
                AttackOptions::getHealthEnabled,
                AttackOptions::setGetHealthEnabled);

        // ===================== 反射清零 =====================

        global("attack_reflection_zeroing", GROUP_ZEROING, null, AttackOptions.reflectionZeroing(),
                AttackOptions::reflectionZeroing,
                AttackOptions::setReflectionZeroing);
        // 无差别清扫是子项：父关时单独打开仍会执行"清同步数据 + 清状态字段"。
        global("attack_blind_zeroing", GROUP_ZEROING, "attack_reflection_zeroing", AttackOptions.blindZeroing(),
                AttackOptions::blindZeroing,
                AttackOptions::setBlindZeroing);

        // ===================== 射线校验 =====================

        // 清零链做哪几步（写血+清通道 / 只写血 / 只清通道）。
        number("attack_zeroing_mode", GROUP_ZEROING, "attack_reflection_zeroing",
                AttackOptions.zeroingMode(null).code, 0.0D, 2.0D, 1.0D);
        global("attack_ray_distance_check", GROUP_RAY, null, AttackOptions.rayDistanceCheck(),
                AttackOptions::rayDistanceCheck,
                AttackOptions::setRayDistanceCheck);
        global("attack_ray_los_check", GROUP_RAY, "attack_ray_distance_check", AttackOptions.rayLosCheck(),
                AttackOptions::rayLosCheck,
                AttackOptions::setRayLosCheck);
    }

    private MechanicRegistry() {
    }

    private static void player(String id, String group, String parent, boolean def) {
        player(id, group, parent, def, null);
    }

    private static void player(String id, String group, String parent, boolean def, String exclusive) {
        DEFS.put(id, new Def(id, Kind.BOOL_PLAYER, def, null, null,
                0.0D, 0.0D, 0.0D, 0.0D, group, parent, exclusive));
    }

    private static void global(String id, String group, String parent, boolean def,
                               BooleanSupplier getter, Consumer<Boolean> setter) {
        DEFS.put(id, new Def(id, Kind.BOOL_GLOBAL, def, getter, setter,
                0.0D, 0.0D, 0.0D, 0.0D, group, parent, null));
    }

    private static void number(String id, String group, String parent,
                               double def, double min, double max, double step) {
        DEFS.put(id, new Def(id, Kind.NUM_PLAYER, false, null, null,
                def, min, max, step, group, parent, null));
    }

    /**
     * 注册一条<b>危险区</b>玩家级布尔开关：默认关、默认要求 OP（{@code star_sword.mechanic.dangerousOpLevel}，
     * 默认 2；设 0 = 任意玩家）。
     *
     * <p>规范上"默认关 + 需要 OP"写死在这里，任何单条注册都改不掉：
     * {@code defaultValue} 恒为 {@code false}，权限恒为配置值。
     */
    private static void dangerousPlayer(String id, String group) {
        DEFS.put(id, new Def(id, Kind.BOOL_PLAYER, false, null, null,
                0.0D, 0.0D, 0.0D, 0.0D, group, null, null,
                true, DispatchPolicy.Danger.opLevel()));
    }

    public static List<Def> all() {
        return new ArrayList<>(DEFS.values());
    }

    /** 某一组里的项（保持声明顺序：父在前、子在后）。 */
    public static List<Def> ofGroup(String group) {
        List<Def> out = new ArrayList<>();
        for (Def def : DEFS.values()) {
            if (def.group.equals(group)) {
                out.add(def);
            }
        }
        return out;
    }

    /** 按分组顺序返回所有分组键（只含真实存在的组）。 */
    public static List<String> groups() {
        Set<String> present = new LinkedHashSet<>();
        for (Def def : DEFS.values()) {
            present.add(def.group);
        }
        List<String> out = new ArrayList<>();
        for (String group : GROUP_ORDER) {
            if (present.contains(group)) {
                out.add(group);
            }
        }
        // 兜底：不在 GROUP_ORDER 里的组（以后新增忘了登记）也照样显示，不丢项。
        for (String group : present) {
            if (!out.contains(group)) {
                out.add(group);
            }
        }
        return out;
    }

    public static Def byId(String id) {
        return id == null ? null : DEFS.get(id);
    }

    // ===================== 读 =====================

    /**
     * 读取开关当前值；玩家级委托既有状态，全服级读静态字段。数值项请用 {@link #getNumber}。
     *
     * <p>控制面为 {@link CtrlPlane.Mode#NATIVE} 且快照里有该 id 时以快照为准（native 权威）；
     * 其余情况一律走既有 Java 逻辑，不缓存、不推断。
     */
    public static boolean get(Player player, Def def) {
        if (def == null || def.isNumeric()) {
            return false;
        }
        if (CtrlPlane.isNative()) {
            Boolean snapshotValue = CtrlPlane.snapshotBool(def.id);
            if (snapshotValue != null) {
                return snapshotValue;
            }
        }
        if (!def.isPlayerScoped()) {
            return def.globalGetter != null && def.globalGetter.getAsBoolean();
        }
        if (player == null) {
            return def.defaultValue;
        }
        return MechanicPlayerState.get(player, def.id);
    }

    /** 读取数值项当前值；native 快照优先，缺失/nulls 一律回落到该声明的默认值。 */
    public static double getNumber(Player player, Def def) {
        if (def == null || !def.isNumeric()) {
            return 0.0D;
        }
        if (CtrlPlane.isNative()) {
            Double snapshotValue = CtrlPlane.snapshotNumber(def.id);
            if (snapshotValue != null) {
                return snapshotValue;
            }
        }
        if (player == null) {
            return def.defaultNumber;
        }
        double value = MechanicPlayerState.getNumber(player, def.id);
        return Double.isNaN(value) ? def.defaultNumber : clamp(value, def.numMin, def.numMax);
    }

    /**
     * 写入数值项（钳到该声明的合法区间）。
     *
     * <p>native 模式下先发 {@code ctrl.set}；成功或失败都继续把同一个值落到既有 Java 状态
     * （机制执行面仍读 Java 状态，两条路径必须同值同步）。失败时 {@link CtrlPlane} 已标 degraded。
     */
    public static void setNumber(Player player, Def def, double value) {
        if (def == null || !def.isNumeric() || player == null) {
            return;
        }
        double clamped = clamp(value, def.numMin, def.numMax);
        if (CtrlPlane.isNative()) {
            CtrlPlane.setNumber(def.id, clamped);
        }
        MechanicPlayerState.setNumber(player, def.id, clamped);
    }

    /**
     * 删除数值项的存档记录并回落到默认值，返回删除后的实际值。
     *
     * <p>native 模式下 reset 也要把“默认值”通过 {@code ctrl.set} 落到控制面。
     */
    public static double resetNumber(Player player, Def def) {
        if (def == null || !def.isNumeric()) {
            return 0.0D;
        }
        if (CtrlPlane.isNative()) {
            CtrlPlane.setNumber(def.id, def.defaultNumber);
        }
        if (player != null) {
            MechanicPlayerState.clearNumber(player, def.id);
        }
        return def.defaultNumber;
    }

    private static double clamp(double value, double min, double max) {
        if (Double.isNaN(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    // ===================== 写 =====================

    /**
     * 写入开关。玩家级与既有 toggle 入口保持一致（同样的 NBT 键 / 内存表 / 日志），
     * 只是从「取反」变成「设成指定值」，避免界面与服务端不同步时点一次得到相反结果。
     *
     * <p>互斥组：打开某一项时，同组的其它项会被自动置为关（例如 remove 三档），
     * 这样"同时开着两种移除档位"这种自相矛盾的状态不可能出现。
     */
    public static void set(Player player, Def def, boolean value) {
        if (def == null || def.isNumeric()) {
            return;
        }
        // native 模式：先让控制面接受同一条命令；成功/失败都把同值落到 Java 状态。
        // 面板与服务端因此都不能绕过 ctrl.set 直接改状态；失败时 CtrlPlane 已标 degraded。
        if (CtrlPlane.isNative()) {
            CtrlPlane.setBool(def.id, value);
        }
        if (value && def.exclusive != null) {
            for (Def other : new ArrayList<>(DEFS.values())) {
                if (other != def && def.exclusive.equals(other.exclusive) && !other.isNumeric()) {
                    writeOne(player, other, false);
                }
            }
        }
        writeOne(player, def, value);
    }

    /** 真正落一项的值（不含互斥处理，避免互斥递归）。 */
    private static void writeOne(Player player, Def def, boolean value) {
        if (!def.isPlayerScoped()) {
            if (def.globalSetter != null) {
                def.globalSetter.accept(value);
            }
            return;
        }
        if (player == null) {
            return;
        }
        if ("anti_disarm".equals(def.id)) {
            AntiDisarm.setEnabled(player, value);
            // 补齐既有 toggle 入口的副作用：写完 NBT 之后还要把「开关 + 备份」同步给客户端。
            // 客户端那半条防缴械（本地预判回填、缺剑通知包）以这份同步为总闸
            // （ModClientForgeEvents#handleAntiDisarmClientRestore）；漏掉就会出现
            // 「面板显示已开、客户端逻辑仍按关闭跑」。
            if (player instanceof ServerPlayer serverPlayer) {
                AntiDisarm.syncToClient(serverPlayer);
            }
            return;
        }
        // 其余玩家级开关（移除模式 / 反击 / 反射 / 攻击侧）统一走 NBT 持久化。
        MechanicPlayerState.set(player, def.id, value);
    }

    // ===================== native 控制表 → Java 执行层镜像 =====================

    /**
     * 把 native 控制表的一项布尔值落到 Java 执行层（1-3）。
     *
     * <p>这里刻意<b>不</b>再回调 {@code CtrlPlane.set*}：数据方向只有 native → Java，
     * 否则一次 ctrl.dump 会反向写回 ctrl.set，形成命令自激。面板显式改档仍走
     * {@link #set(Player, Def, boolean)}，并继续同时写 native 和 Java。
     *
     * <p>native 控制表是全局表；玩家级 id 在这里应用到所有在线玩家。新登录玩家由
     * {@code ControlMirror.applyToPlayer} 在 NBT 回填后再次应用，避免执行层退回旧 NBT。
     */
    public static void applyControlBool(String id, boolean value) {
        Def def = byId(id);
        if (def == null || def.isNumeric()) {
            return;
        }
        if (!def.isPlayerScoped()) {
            if (def.globalSetter != null) {
                def.globalSetter.accept(value);
            }
            return;
        }
        for (ServerPlayer player : onlinePlayers()) {
            writeOne(player, def, value);
        }
    }

    /** 把 native 控制表的一项布尔值应用到指定玩家（登录回填路径）。 */
    public static void applyControlBool(Player player, String id, boolean value) {
        Def def = byId(id);
        if (def == null || def.isNumeric()) {
            return;
        }
        if (!def.isPlayerScoped()) {
            if (def.globalSetter != null) {
                def.globalSetter.accept(value);
            }
            return;
        }
        if (player != null) {
            writeOne(player, def, value);
        }
    }

    /** 把 native 控制表的一项数值落到 Java 执行层（同样不反向 ctrl.set）。 */
    public static void applyControlNumber(String id, double value) {
        Def def = byId(id);
        if (def == null || !def.isNumeric()) {
            return;
        }
        double clamped = clamp(value, def.numMin, def.numMax);
        for (ServerPlayer player : onlinePlayers()) {
            MechanicPlayerState.setNumber(player, def.id, clamped);
        }
    }

    /** 把 native 控制表的一项数值应用到指定玩家（登录回填路径）。 */
    public static void applyControlNumber(Player player, String id, double value) {
        Def def = byId(id);
        if (def == null || !def.isNumeric()) {
            return;
        }
        if (player != null) {
            MechanicPlayerState.setNumber(player, def.id, clamp(value, def.numMin, def.numMax));
        }
    }

    private static List<ServerPlayer> onlinePlayers() {
        try {
            net.minecraft.server.MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
            if (server == null || server.getPlayerList() == null) {
                return List.of();
            }
            return server.getPlayerList().getPlayers();
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    /**
     * 删除该项的存档记录，并把本局的值改回默认（面板上的「删除存档项」）。
     *
     * @return 删除后的实际值（即该声明的 {@link Def#defaultValue}）
     */
    public static boolean reset(Player player, Def def) {
        if (def == null || def.isNumeric()) {
            return false;
        }
        // native 模式：reset 等价于把默认值写回控制面，再走既有删档逻辑。
        if (CtrlPlane.isNative()) {
            CtrlPlane.setBool(def.id, def.defaultValue);
        }
        if (def.isPlayerScoped()) {
            MechanicPlayerState.clear(player, def.id);
            if ("anti_disarm".equals(def.id) && player instanceof ServerPlayer serverPlayer) {
                // 客户端那半条防缴械以服务端同步为总闸，删档后要让它立刻知道「已关闭」。
                AntiDisarm.syncToClient(serverPlayer);
            }
            return def.defaultValue;
        }
        if (player != null) {
            MechanicGlobalState.forget(player.getServer(), def.id);
        }
        if (def.globalSetter != null) {
            // 本局立即回到默认（例如严格写入语义回到启动时的 -D 值），不等下次重启。
            def.globalSetter.accept(def.defaultValue);
        }
        return def.defaultValue;
    }
}
