package cn.autoforged.star_sword_mod_1785589476.editor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 编辑器侧的机制清单（与 mod 里的 {@code MechanicRegistry} 一一对应）。
 *
 * <p>为什么不共享 mod 的注册表类：本子工程有硬约束「只依赖 JDK，不碰 Minecraft」，
 * 一旦引用 {@code MechanicRegistry} 就会把 MC/Forge 拖进来，编辑器也就没法在游戏启动前独立跑了。
 * 所以这里保留一份纯数据声明，代价是加开关要改两处；{@link #all()} 的顺序与 mod 一致，
 * id 必须与 {@code MechanicRegistry} 完全相同（写错的话 mod 会当成未知项忽略，不会崩）。
 *
 * <p><b>分组与父子</b>：{@code group} 必须等于 mod 的组键（defense / attack / clear / health /
 * zeroing / ray），{@code parent} 与 mod 的 {@code Def#parent} 一致；子项在界面上缩进，
 * 且父项关闭时<strong>不会</strong>灰掉子项（父子是"集"，子项可独立开关）。
 */
final class SettingsCatalog {

    // ===================== 分组键（与 mod 的 MechanicRegistry.GROUP_* 一致） =====================

    static final String GROUP_DEFENSE = "defense";
    static final String GROUP_ATTACK = "attack";
    static final String GROUP_CLEAR = "clear";
    static final String GROUP_HEALTH = "health";
    static final String GROUP_ZEROING = "zeroing";
    static final String GROUP_RAY = "ray";

    /** 分组顺序 + 中文标题。 */
    private static final Map<String, String> GROUP_TITLES = new LinkedHashMap<>();

    static {
        GROUP_TITLES.put(GROUP_DEFENSE, "防御");
        GROUP_TITLES.put(GROUP_ATTACK, "攻击");
        GROUP_TITLES.put(GROUP_CLEAR, "清场");
        GROUP_TITLES.put(GROUP_HEALTH, "血量");
        GROUP_TITLES.put(GROUP_ZEROING, "清零");
        GROUP_TITLES.put(GROUP_RAY, "校验");
    }

    /** 一个开关的展示声明。 */
    static final class Def {
        /** 与 mod 的 MechanicRegistry id 一致。 */
        final String id;
        final String title;
        final String plain;
        final String detail;
        /** 分组键，见 {@code GROUP_*}。 */
        final String group;
        /** 父项 id；{@code null} 表示该组顶层项。 */
        final String parent;
        final boolean defaultValue;
        /** 是否需要 op2（全服项）。 */
        final boolean needsOp;

        // ===== 数值项专用 =====
        final boolean numeric;
        final double numDefault;
        final double numMin;
        final double numMax;
        final double numStep;

        Def(String id, String title, String plain, String detail,
            String group, String parent, boolean defaultValue, boolean needsOp) {
            this(id, title, plain, detail, group, parent, defaultValue, needsOp,
                    false, 0.0D, 0.0D, 0.0D, 0.0D);
        }

        Def(String id, String title, String plain, String detail,
            String group, String parent, double numDefault, double numMin, double numMax, double numStep) {
            this(id, title, plain, detail, group, parent, false, false,
                    true, numDefault, numMin, numMax, numStep);
        }

        private Def(String id, String title, String plain, String detail, String group, String parent,
                    boolean defaultValue, boolean needsOp,
                    boolean numeric, double numDefault, double numMin, double numMax, double numStep) {
            this.id = id;
            this.title = title;
            this.plain = plain;
            this.detail = detail;
            this.group = group;
            this.parent = parent;
            this.defaultValue = defaultValue;
            this.needsOp = needsOp;
            this.numeric = numeric;
            this.numDefault = numDefault;
            this.numMin = numMin;
            this.numMax = numMax;
            this.numStep = numStep;
        }

        /** 默认值（开关是 Boolean，数值项是 Double），供 {@code Map<String,Object>} 用。 */
        Object defaultObject() {
            return numeric ? (Object) numDefault : (Object) defaultValue;
        }
    }

    private static final List<Def> DEFS = new ArrayList<>();

    static {
        // ===================== 防御 =====================
        DEFS.add(new Def("anti_disarm", "防缴械", "拦截 Q 键丢出并自动回填星辉剑",
                "开启后：Q/其它主动丢出会被取消，剑回到背包；客户端断线重连的空窗期也会补剑。"
                        + "与原来的 Shift+Z 是同一个开关，快捷键已在 2.3.1 取消。",
                GROUP_DEFENSE, null, false, false));
        DEFS.add(new Def("counterattack", "反击之符", "受击时对攻击者反击 3 下",
                "开启后：受保护玩家被命中时，对攻击者连续反击（含绝对伤害）。"
                        + "对血量恒为 Infinity 的 Boss 无效，且可能堆出大量召唤物。",
                GROUP_DEFENSE, null, false, false));
        DEFS.add(new Def("reflection", "反射之符", "对视线内目标强制清血",
                "开启后：右键反射之符时，对 64 格内准星目标执行反射击杀（绕过 setHealth 下限）。",
                GROUP_DEFENSE, null, false, false));
        DEFS.add(new Def("spawn_prevention", "禁止生成", "全服阻止新实体生成（需 op2）",
                "开启后：新实体生成被拦下，并记录被禁的实体类型。它是全服静态开关，"
                        + "任何持剑且有 op2 的玩家都能改，影响所有人。",
                GROUP_DEFENSE, null, false, true));
        DEFS.add(new Def("health_lock_strict", "严格写入语义", "锁定值压过一切写入，治疗也突破不了",
                "开启后：只要存在权威血量，任何血量写入都会被替换成该权威值（治疗无法突破）；"
                        + "关闭则只拦减血与非法值，允许合法抬高。启动初值仍可由 "
                        + "-Dstar_sword.health.lockStrict 指定。",
                GROUP_DEFENSE, null, false, true));

        // ===================== 攻击（基础手感） =====================
        DEFS.add(new Def("attack_all_damage_types", "全部伤害类型轮打", "每次挥砍依次施加 30 种伤害",
                "开启后：能硬穿「对某类伤害免疫」的模组生物，代价是每次挥砍最多 30 次 hurt()"
                        + "与约 30 行日志，并会触发对方所有受击生成逻辑。",
                GROUP_ATTACK, null, false, false));
        DEFS.add(new Def("attack_death_lock", "死亡锁", "被限伤/被复活的目标持续压制到真正死亡",
                "开启后：命中目标会被写进死亡锁，每 tick 继续强制击杀，直到真正死亡。"
                        + "锁会记住是谁锁的，只按锁的人的开关继续压制。",
                GROUP_ATTACK, null, false, false));
        DEFS.add(new Def("attack_item_attraction", "远距离拾取", "Shift+右键时把范围内掉落物吸进背包",
                "开启后：Shift+右键清场的同时，把范围半径内的掉落物吸进背包。"
                        + "范围由「范围半径」决定。",
                GROUP_ATTACK, null, false, false));
        DEFS.add(new Def("attack_area_radius", "范围半径", "Shift+右键的作用半径（默认 128 格）",
                "同时决定三件事：AoE 打多远、落雷扫描多远、远距离拾取吸多远。",
                GROUP_ATTACK, null, 128.0D, 1.0D, 512.0D, 1.0D));
        DEFS.add(new Def("attack_projectile_splash", "投射物溅射", "投射物命中处的溅射半径（默认 6 格）",
                "投射物命中/被拦/飞满射程时在原地落雷，落点这个半径内的实体都会挨打。"
                        + "0 = 只打被直接撞到的那个实体。",
                GROUP_ATTACK, null, 6.0D, 0.0D, 512.0D, 1.0D));

        // ===================== 清场（remove 三档互斥） =====================
        DEFS.add(new Def("attack_blade_damage", "剑攻击力", "星辉剑本身的攻击力（物品属性）",
                "等价于物品的 ATTACK_DAMAGE：只有手持星辉剑时生效，换手即摘除，"
                        + "所以不会污染其它武器的手感。范围 0–4096。",
                GROUP_ATTACK, null, 2048.0D, 0.0D, 4096.0D, 1.0D));
        DEFS.add(new Def("attack_star_damage", "星辉伤害", "总开关：那一下 hurt 伤害要不要打",
                "关掉后整条伤害管道不执行（不消耗无敌帧、不触发对方受击逻辑），"
                        + "只剩「直写血量」那一条 set 写入。",
                GROUP_ATTACK, null, false, false));
        DEFS.add(new Def("attack_star_damage_value", "星辉伤害值", "0 = 满额一击必杀；1–2048 = 固定伤害",
                "0 沿用原来的 Float.MAX_VALUE；填固定值时走正常 hurt 管道，"
                        + "因此受无敌帧 / 吸收 / 伤害上限约束。",
                GROUP_ATTACK, "attack_star_damage", 0.0D, 0.0D, 2048.0D, 1.0D));
        DEFS.add(new Def("attack_clear_remove", "清场移除", "关闭后只打到归零血量，不摘实体",
                "开启后：清场把生物血量打到零并调用 remove(KILLED)（走原版移除流程）。"
                        + "走哪一档由下面的「移除深度」决定。",
                GROUP_CLEAR, null, false, false));
        DEFS.add(new Def("attack_clear_items", "清掉落物", "清场收尾抹掉范围内地上的物品",
                "开启后：清场结束时把范围内的掉落物 discard 掉（不分归属）。",
                GROUP_CLEAR, "attack_clear_remove", false, false));
        DEFS.add(new Def("attack_clear_xp", "清经验球", "清场收尾抹掉范围内的经验球",
                "开启后：清场结束时把范围内的经验球 discard 掉；不动玩家身上已有的经验值。",
                GROUP_CLEAR, "attack_clear_remove", false, false));
        DEFS.add(new Def("attack_remove_depth", "移除深度", "三档互斥：0 普通remove / 1 hardRemove / 2 清列表",
                "0 = 调 entity.remove（原版完整流程，副作用最小）；"
                        + "1 = 绕开 remove 调存储对象的方法；"
                        + "2 = 不调任何方法，直接清内部通用集合（能突破方法级防御，风险最高）。",
                GROUP_CLEAR, "attack_clear_remove", 0.0D, 0.0D, 2.0D, 1.0D));
        DEFS.add(new Def("attack_root_sever", "断根", "从外置静态容器里摘掉通往目标的引用",
                "重手段：单次扫描在真实整合包里可能数百毫秒到数秒，同步跑在服务端线程。"
                        + "关掉 = 不扫描、不写内存；建议先用「断根模式 = 只报告」确认根在哪。",
                GROUP_CLEAR, null, false, false));
        DEFS.add(new Def("attack_root_sever_mode", "断根模式", "0 只报告 / 1 执行断根",
                "0 = 只扫描并打命中日志，不写任何东西；1 = 真正做容器手术。",
                GROUP_CLEAR, "attack_root_sever", 0.0D, 0.0D, 1.0D, 1.0D));
        DEFS.add(new Def("attack_root_sever_remove_entity", "断根后移除实体", "断根成功后顺便移除实体",
                "断根只断掉外置引用；再开这个才会用「清列表」档把实体从世界移除。",
                GROUP_CLEAR, "attack_root_sever", true, false));
        DEFS.add(new Def("attack_root_sever_only_when_survives", "仅存活时断根", "已死目标跳过",
                "只在目标还活着/未被移除时动手，避免对尸体做重扫描。",
                GROUP_CLEAR, "attack_root_sever", true, false));
        DEFS.add(new Def("attack_remove_finish_hooks", "移除收尾", "硬摘除后补收尾动作",
                "开启后：HARD/LIST 两档（它们不调 remove()）会补上 stopRiding、"
                        + "乘客下车、Forge invalidateCaps。",
                GROUP_CLEAR, "attack_clear_remove", false, true));

        // ===================== 血量直写 / 读取 =====================
        DEFS.add(new Def("attack_set_health", "直写血量", "允许本模组直接改血量",
                "开启后：左键击杀、反射之符、延迟补刀、死亡锁里的直写都会执行；"
                        + "关闭后只剩伤害管道（hurt）与读侧能力。",
                GROUP_HEALTH, null, false, true));
        DEFS.add(new Def("attack_set_health_value", "写入血量值", "把目标当前血量写成这个值（0 = 判死）",
                "直写当前血量用的值，可自由输入（0–2048）。默认 0。"
                        + "用「写血量层」决定这一下是走字段、同步键还是 setHealth。",
                GROUP_HEALTH, "attack_set_health", 0.0D, 0.0D, 2048.0D, 1.0D));
        DEFS.add(new Def("attack_max_health", "血量上限", "独立开关：改写目标的血量上限",
                "与「直写血量」完全独立：开它才会动 MAX_HEALTH。属性写入不可逆，"
                        + "要恢复得再写回一个较大的值。",
                GROUP_HEALTH, null, false, false));
        DEFS.add(new Def("attack_max_health_value", "写入上限值", "把目标血量上限写成这个值（0 = 归零）",
                "血量上限直写用的值，可自由输入（0–2048）。",
                GROUP_HEALTH, "attack_max_health", 0.0D, 0.0D, 2048.0D, 1.0D));
        DEFS.add(new Def("attack_bytecode_health", "字节码定位字段", "写血量第 1 层：按字节码找真实字段",
                "开启后：用 HealthFieldResolver 分析 getHealth() 的字节码，定位它真正读取的字段并直接写。"
                        + "关掉则跳过第 1 层，直接落到同步数据键 / setHealth 兜底。",
                GROUP_HEALTH, "attack_set_health", false, true));
        DEFS.add(new Def("attack_shadow_write", "影子字段写入", "连同与血量同步的字段一起写",
                "开启后：写血量时先采样，再按判据把「与血量同步」的字段写成同一个值。"
                        + "替代无差别清扫，不会抹掉其它模组的合法状态。",
                GROUP_HEALTH, "attack_set_health", false, true));
        DEFS.add(new Def("attack_write_layer", "写血量层", "自动三层 / 只写同步键 / 只调 setHealth",
                "0 = 自动（字段 → 同步键 → setHealth）；1 = 只写同步数据键，拿不到键就失败；"
                        + "2 = 只调 setHealth，让模组自己的限伤/钩子生效。",
                GROUP_HEALTH, "attack_set_health", 0.0D, 0.0D, 2.0D, 1.0D));
        DEFS.add(new Def("attack_get_health", "读侧劫持", "把 getHealth 读数按累计伤害折算",
                "开启后：对非防御态实体的每次 getHealth() 按累计伤害折算，不改存储、不触发写侧防御。"
                        + "本模组自己的死亡判定不受影响。",
                GROUP_HEALTH, null, false, true));

        // ===================== 反射清零 =====================
        DEFS.add(new Def("attack_reflection_zeroing", "反射清零", "清同步数据 + 清状态字段的总闸",
                "开启后：左键 / 反射之符 / 死亡锁三条链上的「清同步数据 + 清状态字段」都会执行。"
                        + "关掉只影响清零，不影响 setHealth 直写。",
                GROUP_ZEROING, null, false, true));
        DEFS.add(new Def("attack_blind_zeroing", "无差别清扫", "按值清扫同步数据与字段",
                "开启后：扫 SynchedEntityData 里 0<v<=2048 的 Float 项、并递归扫实体字段。"
                        + "按值匹配会连带清掉其它模组的动画/计时/AI 参数。父项关闭时单独打开也生效。",
                GROUP_ZEROING, "attack_reflection_zeroing", false, true));

        // ===================== 射线校验 =====================
        DEFS.add(new Def("attack_zeroing_mode", "清零模式", "写血+清通道 / 只写血量 / 只清通道",
                "0 = 写血量 + 清通道（默认）；1 = 只写血量；2 = 只清通道，不写血量。"
                        + "把「反射清零」与「直写血量」两件事彻底分开。",
                GROUP_ZEROING, "attack_reflection_zeroing", 0.0D, 0.0D, 2.0D, 1.0D));
        DEFS.add(new Def("attack_ray_distance_check", "射线距离校验", "服务端自己量距离",
                "开启后：客户端声称打中某实体时，服务端自己量距离，超过上限直接拒绝。"
                        + "上限由 -Dstar_sword.attack.rayMaxDistance 指定（默认 80）。",
                GROUP_RAY, null, false, true));
        DEFS.add(new Def("attack_ray_los_check", "射线视线校验", "无视线直接拒绝命中",
                "开启后：hasLineOfSight 为假则拒绝这次命中。"
                        + "某些服务器对隐身/载具/半透明方块的判定有误报，需要时可单独关掉。",
                GROUP_RAY, "attack_ray_distance_check", false, true));
    }

    private SettingsCatalog() {
    }

    static List<Def> all() {
        return new ArrayList<>(DEFS);
    }

    /** 分组顺序（与 mod 的 GROUP_ORDER 一致）。 */
    static List<String> groups() {
        return new ArrayList<>(GROUP_TITLES.keySet());
    }

    /** 分组的中文标题。 */
    static String groupTitle(String group) {
        return GROUP_TITLES.getOrDefault(group, group);
    }

    static List<Def> ofGroup(String group) {
        List<Def> out = new ArrayList<>();
        for (Def def : DEFS) {
            if (def.group.equals(group)) {
                out.add(def);
            }
        }
        return out;
    }

    /** 全部默认值（id → 默认值：开关是 Boolean，数值项是 Double）。 */
    static Map<String, Object> defaults() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Def def : DEFS) {
            out.put(def.id, def.defaultObject());
        }
        return out;
    }

    static Def byId(String id) {
        for (Def def : DEFS) {
            if (def.id.equals(id)) {
                return def;
            }
        }
        return null;
    }
}
