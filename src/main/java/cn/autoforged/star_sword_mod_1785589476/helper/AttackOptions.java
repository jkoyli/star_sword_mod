package cn.autoforged.star_sword_mod_1785589476.helper;

import javax.annotation.Nullable;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 攻击侧开关集中地 —— 面板上每个攻击项的唯一声明处（与 {@link MechanicRegistry} 一一对应）。
 *
 * <h2>约定</h2>
 * <ul>
 *   <li>每一条可裁决的攻击能力都必须在这里有一个开关，<b>不删代码、只加闸门</b>；</li>
 *   <li>启动默认值来自系统属性 {@code -D...}，开发运行由 {@code build.gradle} 里的 {@code -P...} 注入；</li>
 *   <li>运行期可改，且<b>按玩家</b>记录：闸门读的是"打这一下的那个玩家"的设置，
 *       没有显式设置时才回落到启动默认值；</li>
 *   <li>少数"能力本身"级别的开关（读/写血量）是全局的，见文件后半段。</li>
 * </ul>
 *
 * <h2>为什么攻击项按玩家而不是全局</h2>
 * <p>这些项描述的是"我的剑怎么打"：我的范围半径、我的掉落物吸附、我的目标要不要继续压制。
 * 做成全局会出现"别的玩家改了死亡锁，把我的手感一起改掉"，而面板上那一行又挂着玩家自己的名字。
 * 因此取值一律带一个 {@link UUID}：{@code null} 表示"没有玩家上下文"（离线投掷者、后台维护逻辑），
 * 此时回落到启动默认值。
 *
 * <p>存储分两层，与 {@link ModConstants#COUNTERATTACK_ENABLED} 同一套路：
 * 玩家存档（NBT）是持久化真身，这里的映射表是运行期镜像——战斗逻辑在每 tick 的热路径上，
 * 不能每次都去读 NBT。登录/克隆时由 {@link MechanicPlayerState#syncFromNbt} 回填。
 *
 * <p>纯 JDK 实现：只读系统属性 + 静态字段 + {@link UUID}，不引用任何 Minecraft 类型，
 * 可脱离游戏离线断言。
 */
public final class AttackOptions {

    // ===================== 按玩家：布尔开关 =====================

    /**
     * A2：该玩家挥砍时是否追加"依次施加全部 30 种伤害类型"。
     *
     * <p><b>默认关闭</b>：裁决要求"只保留星辉伤害的 MAX 伤害"。打开后对"对某类伤害免疫"的
     * 模组生物能硬穿，代价是每次挥砍最多 30 次 {@code hurt()} 与约 30 行攻击日志，并且会触发
     * 对方所有的受击生成逻辑（历史上曾因同样的原因堆出 9,100 个实体）。
     */
    public static final String PROP_ALL_DAMAGE_TYPES = "star_sword.attack.allDamageTypes";

    /**
     * A7：死亡锁（{@code lockTarget} + 每 tick 的 {@code enforceDeathLocks} / {@code enforceLockedTarget}）。
     *
     * <p><b>默认关闭</b>（2.3.11 起统一默认关闭，需要时手动打开）。关掉后：不再把目标写进 {@code KILL_LOCK_*} /
     * {@code KILLED_BY_STAR_SWORD}，每 tick 驱动直接返回，因此也不再有"被限伤/被复活 →
     * 每 tick 反复强杀 50 次"的压制；代价是 {@code LivingEntityMixin} 里依赖
     * {@code KILLED_BY_STAR_SWORD} 的 hurt/setHealth 兜底随之失效，能不能杀死完全取决于单次攻击那一下。
     *
     * <p>按玩家：锁会记住"是谁锁的"，每 tick 用那个玩家的开关决定要不要继续压制。
     */
    public static final String PROP_DEATH_LOCK = "star_sword.attack.deathLock";

    /**
     * A11：右键时把范围内的掉落物吸进背包（{@code attractItemsInRadius}）。
     *
     * <p><b>默认关闭</b>（2.3.11 起统一默认关闭，需要时手动打开）。关掉后右键只做范围攻击/清场，不再远程拾取；
     * 清场里"顺带 discard 掉落物"是清场语义的一部分，不归本开关管（见 {@link #PROP_CLEAR_ITEMS}）。
     */
    public static final String PROP_ITEM_ATTRACTION = "star_sword.attack.itemAttraction";

    /**
     * 清场（Shift+右键）时是否<b>真的移除</b>范围内的生物。
     *
     * <p><b>默认关闭</b>（2.3.11 起统一默认关闭，需要时手动打开）。关掉后清场仍会把生物打到归零血量，但不调用
     * {@code remove}/硬摘除，尸体留由原版死亡流程处理——适合"只杀不留痕"或排障时观察。
     */
    public static final String PROP_CLEAR_REMOVE = "star_sword.attack.clearRemove";

    /**
     * 旧「硬摘除」开关（历史，已废弃）：2.3.14 起"要不要摘"由 {@code attack_clear_remove} 决定，
     * "怎么摘"由 {@code attack_remove_depth} 决定；2.3.25 起深度只剩两档（普通 remove / 清列表），
     * 旧 HARD 已并入清列表。老存档开过这里，登录时会迁移成「清场移除 + 清列表」。
     * 本方法只是为了兼容旧调用/NBT 而保留，攻击路径已无读者。
     */
    public static final String PROP_CLEAR_HARD_REMOVE = "star_sword.attack.clearHardRemove";

    /**
     * 清场时是否<b>清掉范围内的掉落物</b>（{@code ItemEntity.discard()}）。
     *
     * <p><b>默认关闭</b>（2.3.11 起统一默认关闭，需要时手动打开）。注意这是"把地上的物品直接抹掉"，不分归属，
     * 也会带走玩家自己刚丢出的东西；关掉它只影响掉落物，不影响生物移除。
     */
    public static final String PROP_CLEAR_ITEMS = "star_sword.attack.clearItems";

    /**
     * 清场时是否<b>清掉范围内的经验球</b>（{@code ExperienceOrb.discard()}）。
     *
     * <p><b>默认关闭</b>：这是新增能力，默认不动经验；打开后与 {@link #PROP_CLEAR_ITEMS} 同范围。
     * 只处理已经掉在地上的经验球，不动玩家身上已有的经验值。
     */
    public static final String PROP_CLEAR_XP = "star_sword.attack.clearXp";

    // ===================== 按玩家：危险区（默认全关） =====================

    // 危险区三条**不提供** `-D...` 启动默认值：默认值在结构上恒为 false，
    // 只能由面板（或等价的机制写入入口）在 OP 校验通过后打开。
    // 理由：这三条一旦能被启动参数打开，"默认全关 / 默认要 OP"就不再是硬约束。

    /**
     * 危险区①：攻击时对<b>命中实体的运行时类</b>做方法层打空（{@code redefine}：方法体→默认返回）。
     *
     * <p><b>恒默认关闭</b>，且默认要求 OP level ≥ 2（{@code -Dstar_sword.mechanic.dangerousOpLevel}）。
     * 只对本次进程生效，重启恢复；它会连带废掉该类所属模组的全部功能，所以必须逐类日志。
     */
    public static final String ID_DISPATCH_HOLLOW = "attack_dispatch_hollow";

    /**
     * 危险区②：攻击时重建目标所在维度的实体容器（{@code ContainerSwap}）。
     *
     * <p><b>恒默认关闭</b>。用来打断"把我加回来"型自愈；容器是<b>共享结构</b>，其它模组也会看到新容器，
     * 只对本次进程生效，重启恢复。
     */
    public static final String ID_DISPATCH_SWAP = "attack_dispatch_swapcontainer";

    /**
     * 危险区③：移除时不再跳过玩家（含受保护玩家）。
     *
     * <p><b>恒默认关闭</b>。打开后只放宽 {@code RemovalPolicy} 的玩家豁免这一层，
     * 血量 / 死亡 / 存在性恢复逻辑<b>一律不动</b>；关闭立即恢复豁免（无需重启）。
     * 可能导致对方客户端卡死/掉线、与复活类模组冲突，且不可撤销（需重启或重进）。
     */
    public static final String ID_REMOVE_INCLUDING_PLAYERS = "attack_remove_including_players";


    // ===================== 按玩家：数值项 =====================

    /**
     * 移除深度：清场时"把实体从世界里拿掉"做到哪一层。
     *
     * <p>取值为 {@link RemoveDepth} 的两档：{@code VANILLA}（默认，原版 {@code remove()}，副作用最全）/
     * {@code LIST}（清列表：不依赖任何 remove 方法，按引用身份清扫 {@code EntityLookup/EntitySection/
     * EntityTickList} 的底层容器 + 直写 {@code removalReason/levelCallback} + 回读验证，能突破
     * "所有 remove 方法都被 mixin 封死"的目标模组）。旧的 HARD 已并入 LIST。
     *
     * <p>默认 {@code -Dstar_sword.attack.removeDepth=vanilla}；面板/存档里的
     * {@code attack_remove_depth} 0/1（旧编码 2 也兼容）继续可用。档位含义与风险写死在
     * {@link RemoveDepth} 的类注释里。
     */
    public static final String PROP_REMOVE_DEPTH = "star_sword.attack.removeDepth";

    /**
     * Shift+右键的范围半径（方块）：既决定 AoE 打多远，也决定"落雷扫描多远"。
     *
     * <p>可调而不是写死：面板滑杆与编辑器都读写这一项，所有调用方只许走
     * {@link #areaRadius(UUID)}，不许再写 {@code 100} / {@code 128} 这类字面量。
     */
    public static final String PROP_AREA_RADIUS = "star_sword.attack.areaRadius";

    /** 右键投射物的速度（方块 / tick）。默认 8：一 tick 横跨 8 格，肉眼只看到一道残影。 */
    public static final String PROP_PROJECTILE_SPEED = "star_sword.attack.projectileSpeed";

    /** 右键投射物的最大飞行距离（方块）：飞满就自毁并在原地落雷，避免一路飞到世界边界。 */
    public static final String PROP_PROJECTILE_RANGE = "star_sword.attack.projectileRange";

    /** 投射物命中处的溅射半径（方块）：0 = 只打命中点上的那一个实体。 */
    public static final String PROP_PROJECTILE_SPLASH = "star_sword.attack.projectileSplash";

    // ===================== 数值项的合法区间（面板滑杆与编辑器共用） =====================

    /** 范围半径下限（方块）。 */
    public static final double AREA_RADIUS_MIN = 1.0D;
    /** 范围半径上限（方块）。 */
    public static final double AREA_RADIUS_MAX = 512.0D;
    /** 范围半径滑杆步长（方块）。 */
    public static final double AREA_RADIUS_STEP = 1.0D;

    /** 投射物溅射下限（方块），0 = 只打命中点那个实体。 */
    public static final double PROJECTILE_SPLASH_MIN = 0.0D;
    /** 投射物溅射上限（方块）。 */
    public static final double PROJECTILE_SPLASH_MAX = 512.0D;
    /** 投射物溅射滑杆步长（方块）。 */
    public static final double PROJECTILE_SPLASH_STEP = 1.0D;

    // ===================== 全局：布尔开关（"能力本身"级别） =====================

    /**
     * 全局 setHealth 直写开关（写侧攻击）。
     *
     * <p><b>默认关闭</b>（2.3.11 起统一默认关闭，需要时手动打开）。关闭后本模组所有"直接改血量"的动作都不执行：
     * 左键击杀、反射之符、延迟补刀、死亡锁、反击之符里的直写全部跳过，只剩伤害管道
     * （{@code hurt()}）与读侧能力。{@code MAX_HEALTH} 归零也一并受此开关控制。
     *
     * <p>与防御侧无关：防御侧的写过滤（{@code PlayerDefense.filterHealthWrite}）是另一条链。
     */
    public static final String PROP_SET_HEALTH = "star_sword.attack.setHealth";

    /**
     * setHealth 直写使用的值，<b>自由改值</b>。默认 {@code 0.0}（= 现状：直接归零）。
     *
     * <p>该值会被写进实体的血量存储（字段 / 同步数据键 / setHealth 兜底三层），
     * <b>不经过原版 clamp</b>。常见取值：{@code 0} 直接判死；{@code 1} 留 1 点血；
     * {@code 20} 反向"回血"。仅当 {@link #setHealthEnabled()} 为真时生效；
     * 取值 {@code > 0} 时 {@code MAX_HEALTH} 归零会自动跳过。
     */
    public static final String PROP_SET_HEALTH_VALUE = "star_sword.attack.setHealthValue";

    /** 血量上限直写开关（与"当前血量"完全独立：各自一个开关、各自一个数值）。 */
    public static final String PROP_MAX_HEALTH = "star_sword.attack.maxHealth";
    /** 写进 MAX_HEALTH 的值；默认 0（= 归零上限）。 */
    public static final String PROP_MAX_HEALTH_VALUE = "star_sword.attack.maxHealthValue";

    /**
     * 星辉伤害总开关：左键 / 投射物 / 清场 / 死亡锁补刀里那一下
     * {@code hurt(star_sword_absolute, 伤害值)} 要不要打。
     *
     * <p><b>默认关闭</b>（与其它开关一致）。关掉后整条"伤害管道"不再执行，
     * 只剩下 {@code attack_set_health} 的直写——这正是"只想做一次 set 写入、不要别的干扰"的形态。
     */
    public static final String PROP_STAR_DAMAGE = "star_sword.attack.starDamage";

    /**
     * 星辉伤害的数值。{@code 0} = 满额（沿用原来的 {@code Float.MAX_VALUE}，一击必杀）；
     * {@code 1..2048} = 固定伤害值（走 {@code hurt} 管道，因此受无敌帧 / 吸收 / 伤害上限等常规规则约束）。
     */
    public static final String PROP_STAR_DAMAGE_VALUE = "star_sword.attack.starDamageValue";

    /**
     * <b>剑本身的攻击力</b>（物品 ATTACK_DAMAGE 属性），按玩家可调。
     *
     * <p>改动前物品属性里写死的是 {@code Double.POSITIVE_INFINITY}（任何近战必杀）。现在改成
     * "面板上的数值"：物品默认给 {@link #BLADE_DAMAGE_DEFAULT}，玩家各自的差额由
     * {@code BladeDamage} 以瞬态 modifier 补上，所以 <b>不影响其它玩家、也不影响别的武器</b>。
     */
    public static final String PROP_BLADE_DAMAGE = "star_sword.attack.bladeDamage";

    /** 剑攻击力的默认值（物品属性里注册的那个数）。 */
    public static final double BLADE_DAMAGE_DEFAULT = 2048.0D;
    /** 剑攻击力的区间与步长。 */
    public static final double BLADE_DAMAGE_MIN = 0.0D;
    public static final double BLADE_DAMAGE_MAX = 4096.0D;
    public static final double BLADE_DAMAGE_STEP = 1.0D;

    /** 星辉伤害值的区间与步长（面板滑杆）。 */
    public static final double STAR_DAMAGE_MIN = 0.0D;
    public static final double STAR_DAMAGE_MAX = 2048.0D;
    public static final double STAR_DAMAGE_STEP = 1.0D;

    /** 当前血量的合法区间（面板文本输入会按它夹取）。 */
    public static final double HEALTH_VALUE_MIN = 0.0D;
    public static final double HEALTH_VALUE_MAX = 2048.0D;
    /** 血量上限的合法区间。 */
    public static final double MAX_HEALTH_MIN = 0.0D;
    public static final double MAX_HEALTH_MAX = 2048.0D;

    /**
     * getHealth 读侧劫持开关（"把血量读数换成表达式"），<b>没有改值能力</b>。
     *
     * <p><b>默认关闭</b>。打开后对<b>非防御态</b>实体的每一次 {@code getHealth()} 都按
     * {@link ModifyHpDamageChannel} 的累计值折算：{@code min(真实读数, 最大值血量 × (1 − 累计值))}。
     * 累计值越过 1.0 后结果为负，所有以它为事实来源的读者（HUD、{@code SetHealthPacket}、AI、
     * 其它模组）都会认为目标已死。
     *
     * <p><b>不改存储</b>：真实血量与同步数据项都不动，所以不会触发写侧防御。
     * <b>已知相互作用</b>：本模组的 {@code isDeadOrDying()} 已交给 {@code HealthJudgement}
     * （按存储血量判），因此本模组在场时它不会推进原版死亡链，只影响其它读者。
     */
    public static final String PROP_GET_HEALTH = "star_sword.attack.getHealth";

    /**
     * 反射清零总闸（"清同步数据 + 清状态字段"这套能力本身）。
     *
     * <p><b>默认关闭</b>（2.3.11 起统一默认关闭，需要时手动打开）。关掉后 {@link ZeroingChain} 的<b>任何</b>入口都不执行：
     * 左键、反射之符、死亡锁三条链上的"清同步数据 / 清状态字段"全部停止，
     * 只保留伤害管道与 setHealth 直写（后者由 {@link #PROP_SET_HEALTH} 单独管）。
     *
     * <p>意义：清零是"把目标身上任意模组状态一起抹掉"的重手段，此前死亡锁那条链在没有任何开关的
     * 情况下就会调用它。现在它必须有独立开关，且开关不开就等于这项能力不存在。
     */
    public static final String PROP_REFLECTION_ZEROING = "star_sword.attack.reflectionZeroing";

    /**
     * 移除收尾补齐开关：清列表档<b>不调</b> {@code Entity.remove()}，因此原版
     * {@code setRemoved} 里的收尾不会执行 —— {@code stopRiding()}、把乘客放下
     * （{@code getPassengers().forEach(stopRiding)}）、以及 Forge 的 {@code invalidateCaps()}。
     *
     * <p><b>默认关闭</b>。关闭后回到"纯手工摘除"（表现为：打掉载具时乘客不会下车，
     * 依赖 Forge capability 的实体被清后能力不会失效）。{@code VANILLA} 档走完整
     * {@code remove()}，不受本开关影响。
     */
    public static final String PROP_REMOVE_FINISH_HOOKS = "star_sword.attack.removeFinishHooks";

    /**
     * 服务端射线距离校验：客户端声称打中某实体时，服务端自己量距离。
     *
     * <p><b>默认关闭</b>。客户端那侧的 80 格 pick 只是自我约束，服务端此前完全不校验，
     * 改过的客户端可以对任意已加载实体点名。
     */
    public static final String PROP_RAY_DISTANCE_CHECK = "star_sword.attack.rayDistanceCheck";

    /** 射线距离上限（方块），只有 {@code -D} 可调。默认 80（与客户端 pick 一致）。 */
    public static final String PROP_RAY_MAX_DISTANCE = "star_sword.attack.rayMaxDistance";

    /**
     * 服务端视线校验：{@code hasLineOfSight} 为假则拒绝这次命中。
     *
     * <p><b>默认关闭</b>。某些服务器对隐身/载具/半透明方块的判定有误报，需要时可单独关掉。
     */
    public static final String PROP_RAY_LOS_CHECK = "star_sword.attack.rayLosCheck";

    /**
     * 影子字段一并写入开关。
     *
     * <p><b>默认关闭</b>。打开后 {@code AttackHealthWriter} 每次写血量时会：① 采样一次"血量 + 各候选字段"；
     * ② 用 {@code ShadowFieldDetector} 判定哪些字段与血量同步（常量同值 / 皮尔逊 ≥0.98）；
     * ③ 把这些影子字段一起写成同一个值。
     *
     * <p>它替代的是"无差别清零"：只写判据成立的字段，且写的是目标值而不是 0，
     * 所以不会把目标身上其它模组的合法状态抹掉。代价是每次写入多读几个字段（反射）。
     */
    public static final String PROP_SHADOW_WRITE = "star_sword.attack.shadowWrite";

    /**
     * 无差别清零开关（反射清零里的"扫描清扫"部分）。
     *
     * <p><b>默认关闭</b>。它是 {@code ZeroingChain} 第 2、3 步的总闸：
     * 扫 {@code SynchedEntityData} 里所有 {@code 0 < v <= 2048} 的 Float 项、以及递归扫实体字段。
     * 这两步按<b>值</b>匹配、不认来源，所以会连带清掉目标身上其它模组的合法状态（动画/计时/AI 参数）。
     *
     * <p>关掉后仍保留"写血量"这一步（由 {@code attack_set_health} 与
     * {@code attack_bytecode_health} 管），只是不再做无差别清扫。
     */
    public static final String PROP_BLIND_ZEROING = "star_sword.attack.blindZeroing";

    /**
     * 字节码解析血量字段开关（写血量的第 1 层）。
     *
     * <p><b>默认关闭</b>。开启时 {@code setHealthDirectly} 会先用
     * {@code HealthFieldResolver} 分析 {@code getHealth()} 的字节码，定位它真正读取的那个
     * float/double 字段并直接写——绕开所有被模组覆写的 {@code setHealth} 与同步数据键。
     *
     * <p>关掉后跳过第 1 层，直接落到"实体实际使用的同步数据键"（第 2 层）→ {@code setHealth}（第 3 层）。
     * 适用场景：怀疑字节码路径把血量写到了错误字段（例如模组把 getHealth 委托给别的方法）。
     * 代价是对"血量存在自定义同步键"的实体仍有效，但对"只存在普通字段"的实体退化。
     */
    public static final String PROP_BYTECODE_HEALTH = "star_sword.attack.bytecodeHealth";

    /**
     * 写血量用哪一层（对应「A14 只能关层 1、层 2 几乎必成功」的问题）。
     *
     * <p>三层原本是"依次尝试"：字段路径 → 同步数据键 → setHealth。它的问题是
     * <b>没法只用某一层</b>：想温和写入（只调 setHealth，让模组的限伤/钩子生效）做不到，
     * 想只走同步键也做不到，因为上一层会先成功。
     *
     * <p>取值见 {@link WriteLayer}：{@code auto}（默认，三层依次）、{@code synced}（只写同步数据键）、
     * {@code sethealth}（只调 setHealth）。
     */
    public static final String PROP_WRITE_LAYER = "star_sword.attack.writeLayer";

    /**
     * 反射清零链做哪几步（对应「A9 与 A14 重叠、边界不清」的问题）。
     *
     * <p>清零链原本固定"写血量 + 清同步数据 + 清状态字段"，于是关掉无差别清扫后它退化成
     * "只写血量"，与直写开关重叠。取值见 {@link ZeroingMode}：
     * {@code both}（默认）、{@code write}（只写血量）、{@code channels}（只清通道，不写血量）。
     */
    public static final String PROP_ZEROING_MODE = "star_sword.attack.zeroingMode";

    /** 写血量用哪一层。 */
    public enum WriteLayer {
        /** 自动：字段路径 → 同步数据键 → setHealth（改动前行为）。 */
        AUTO(0, "自动"),
        /** 只写同步数据键；拿不到键就失败，不回退（让上层开关真正可控）。 */
        SYNCED(1, "只写同步键"),
        /** 只调 setHealth，让模组自己的限伤/钩子生效。 */
        SETHEALTH(2, "只调 setHealth");

        public final int code;
        public final String label;

        WriteLayer(int code, String label) {
            this.code = code;
            this.label = label;
        }

        public static WriteLayer fromCode(int code) {
            for (WriteLayer layer : values()) {
                if (layer.code == code) {
                    return layer;
                }
            }
            return AUTO;
        }

        public static WriteLayer parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return AUTO;
            }
            String v = raw.trim();
            return switch (v.toLowerCase(java.util.Locale.ROOT)) {
                case "synced", "sync", "data" -> SYNCED;
                case "sethealth", "set_health", "vanilla" -> SETHEALTH;
                default -> {
                    try {
                        yield fromCode(Integer.parseInt(v));
                    } catch (NumberFormatException ignored) {
                        yield AUTO;
                    }
                }
            };
        }
    }

    /** 反射清零链做哪几步。 */
    public enum ZeroingMode {
        /** 写血量 + 清通道（改动前行为）。 */
        BOTH(0, "写血+清通道"),
        /** 只写血量，不清通道。 */
        WRITE_ONLY(1, "只写血量"),
        /** 只清通道，不写血量（与直写开关彻底分开）。 */
        CHANNELS_ONLY(2, "只清通道");

        public final int code;
        public final String label;

        ZeroingMode(int code, String label) {
            this.code = code;
            this.label = label;
        }

        public static ZeroingMode fromCode(int code) {
            for (ZeroingMode mode : values()) {
                if (mode.code == code) {
                    return mode;
                }
            }
            return BOTH;
        }

        public static ZeroingMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return BOTH;
            }
            String v = raw.trim();
            return switch (v.toLowerCase(java.util.Locale.ROOT)) {
                case "write", "writeonly" -> WRITE_ONLY;
                case "channels", "channel", "zero" -> CHANNELS_ONLY;
                default -> {
                    try {
                        yield fromCode(Integer.parseInt(v));
                    } catch (NumberFormatException ignored) {
                        yield BOTH;
                    }
                }
            };
        }
    }

    // ===================== 启动默认值（-D 注入；按玩家设置缺失时使用） =====================

    private static final boolean ALL_DAMAGE_TYPES_DEFAULT =
            truthy(System.getProperty(PROP_ALL_DAMAGE_TYPES, "false"));
    private static final boolean DEATH_LOCK_DEFAULT =
            truthy(System.getProperty(PROP_DEATH_LOCK, "false"));
    private static final boolean ITEM_ATTRACTION_DEFAULT =
            truthy(System.getProperty(PROP_ITEM_ATTRACTION, "false"));
    private static final boolean CLEAR_REMOVE_DEFAULT =
            truthy(System.getProperty(PROP_CLEAR_REMOVE, "false"));
    private static final boolean CLEAR_HARD_REMOVE_DEFAULT =
            truthy(System.getProperty(PROP_CLEAR_HARD_REMOVE, "false"));
    private static final boolean CLEAR_ITEMS_DEFAULT =
            truthy(System.getProperty(PROP_CLEAR_ITEMS, "false"));
    private static final boolean CLEAR_XP_DEFAULT =
            truthy(System.getProperty(PROP_CLEAR_XP, "false"));

    private static final double AREA_RADIUS_DEFAULT =
            doubleProp(PROP_AREA_RADIUS, 128.0D, AREA_RADIUS_MIN, AREA_RADIUS_MAX);
    /** 写血量层默认档。 */
    private static final WriteLayer WRITE_LAYER_DEFAULT =
            WriteLayer.parse(System.getProperty(PROP_WRITE_LAYER, "auto"));
    /** 反射清零模式默认档。 */
    private static final ZeroingMode ZEROING_MODE_DEFAULT =
            ZeroingMode.parse(System.getProperty(PROP_ZEROING_MODE, "both"));
    /** 移除深度默认档：解析 {@code api/list/both} 或 {@code 0/1/2}，非法值回落到 {@code API}。 */
    private static final RemoveDepth REMOVE_DEPTH_DEFAULT =
            RemoveDepth.parse(System.getProperty(PROP_REMOVE_DEPTH, "vanilla"));
    private static final double PROJECTILE_SPLASH_DEFAULT =
            doubleProp(PROP_PROJECTILE_SPLASH, 6.0D, PROJECTILE_SPLASH_MIN, PROJECTILE_SPLASH_MAX);

    /** 投射物速度/射程没有面板项，只有启动参数。 */
    private static final double PROJECTILE_SPEED =
            doubleProp(PROP_PROJECTILE_SPEED, 8.0D, 1.0D, 64.0D);
    private static final double PROJECTILE_RANGE =
            doubleProp(PROP_PROJECTILE_RANGE, 128.0D, 4.0D, 512.0D);

    /** 全局项默认值（只认 -D，没有按玩家设置）。 */
    private static final boolean SET_HEALTH_DEFAULT =
            truthy(System.getProperty(PROP_SET_HEALTH, "false"));
    private static final float SET_HEALTH_VALUE_DEFAULT =
            number(System.getProperty(PROP_SET_HEALTH_VALUE, "0"), 0.0F);
    private static final boolean GET_HEALTH_DEFAULT =
            truthy(System.getProperty(PROP_GET_HEALTH, "false"));
    private static final boolean REFLECTION_ZEROING_DEFAULT =
            truthy(System.getProperty(PROP_REFLECTION_ZEROING, "false"));
    private static final boolean REMOVE_FINISH_HOOKS_DEFAULT =
            truthy(System.getProperty(PROP_REMOVE_FINISH_HOOKS, "false"));
    private static final boolean RAY_DISTANCE_CHECK_DEFAULT =
            truthy(System.getProperty(PROP_RAY_DISTANCE_CHECK, "false"));
    private static final boolean RAY_LOS_CHECK_DEFAULT =
            truthy(System.getProperty(PROP_RAY_LOS_CHECK, "false"));
    private static final boolean BLIND_ZEROING_DEFAULT =
            truthy(System.getProperty(PROP_BLIND_ZEROING, "false"));
    private static final boolean BYTECODE_HEALTH_DEFAULT =
            truthy(System.getProperty(PROP_BYTECODE_HEALTH, "false"));
    private static final boolean SHADOW_WRITE_DEFAULT =
            truthy(System.getProperty(PROP_SHADOW_WRITE, "false"));
    // 危险区三条：默认值写死 false，不读任何系统属性（否则"默认全关"就只是默认值而不是约束）。
    private static final boolean DISPATCH_HOLLOW_DEFAULT = false;
    private static final boolean DISPATCH_SWAP_DEFAULT = false;
    private static final boolean REMOVE_INCLUDING_PLAYERS_DEFAULT = false;
    private static final boolean STAR_DAMAGE_DEFAULT =
            truthy(System.getProperty(PROP_STAR_DAMAGE, "false"));
    private static final double BLADE_DAMAGE_DEFAULT_VALUE =
            doubleProp(PROP_BLADE_DAMAGE, BLADE_DAMAGE_DEFAULT, BLADE_DAMAGE_MIN, BLADE_DAMAGE_MAX);
    private static final float STAR_DAMAGE_VALUE_DEFAULT =
            (float) doubleProp(PROP_STAR_DAMAGE_VALUE, 0.0D, STAR_DAMAGE_MIN, STAR_DAMAGE_MAX);
    private static final boolean MAX_HEALTH_DEFAULT =
            truthy(System.getProperty(PROP_MAX_HEALTH, "false"));
    private static final float MAX_HEALTH_VALUE_DEFAULT =
            (float) doubleProp(PROP_MAX_HEALTH_VALUE, 0.0D, MAX_HEALTH_MIN, MAX_HEALTH_MAX);
    /** 射线距离上限（方块）：解析失败回落到 80。 */
    private static final double RAY_MAX_DISTANCE =
            doubleProp(PROP_RAY_MAX_DISTANCE, 80.0D, 1.0D, 512.0D);

    // ===================== 运行期镜像（按玩家） =====================

    private static final Map<UUID, Boolean> ALL_DAMAGE_TYPES = new ConcurrentHashMap<>();
    private static final Map<UUID, Boolean> DEATH_LOCK = new ConcurrentHashMap<>();
    private static final Map<UUID, Boolean> ITEM_ATTRACTION = new ConcurrentHashMap<>();
    private static final Map<UUID, Boolean> CLEAR_REMOVE = new ConcurrentHashMap<>();
    private static final Map<UUID, Boolean> CLEAR_HARD_REMOVE = new ConcurrentHashMap<>();
    private static final Map<UUID, Boolean> CLEAR_ITEMS = new ConcurrentHashMap<>();
    private static final Map<UUID, Boolean> CLEAR_XP = new ConcurrentHashMap<>();
    private static final Map<UUID, Double> AREA_RADIUS = new ConcurrentHashMap<>();
    private static final Map<UUID, RemoveDepth> REMOVE_DEPTH = new ConcurrentHashMap<>();
    private static final Map<UUID, WriteLayer> WRITE_LAYER = new ConcurrentHashMap<>();
    private static final Map<UUID, ZeroingMode> ZEROING_MODE = new ConcurrentHashMap<>();
    private static final Map<UUID, Double> PROJECTILE_SPLASH = new ConcurrentHashMap<>();
    // 当前血量 / 血量上限：开关与数值都按玩家（"我的剑把目标写成多少"是玩家口径）。
    private static final Map<UUID, Boolean> SET_HEALTH = new ConcurrentHashMap<>();
    private static final Map<UUID, Double> SET_HEALTH_VALUE = new ConcurrentHashMap<>();
    private static final Map<UUID, Boolean> MAX_HEALTH = new ConcurrentHashMap<>();
    private static final Map<UUID, Boolean> STAR_DAMAGE = new ConcurrentHashMap<>();
    private static final Map<UUID, Double> STAR_DAMAGE_VALUE = new ConcurrentHashMap<>();
    private static final Map<UUID, Double> BLADE_DAMAGE = new ConcurrentHashMap<>();
    private static final Map<UUID, Double> MAX_HEALTH_VALUE = new ConcurrentHashMap<>();
    // 危险区三条：默认全关（{@link #DISPATCH_HOLLOW_DEFAULT} 等都是 false）。
    private static final Map<UUID, Boolean> DISPATCH_HOLLOW = new ConcurrentHashMap<>();
    private static final Map<UUID, Boolean> DISPATCH_SWAP = new ConcurrentHashMap<>();
    private static final Map<UUID, Boolean> REMOVE_INCLUDING_PLAYERS = new ConcurrentHashMap<>();

    // ===================== 运行期镜像（全局） =====================
    private static volatile boolean getHealth = GET_HEALTH_DEFAULT;
    private static volatile boolean reflectionZeroing = REFLECTION_ZEROING_DEFAULT;
    private static volatile boolean removeFinishHooks = REMOVE_FINISH_HOOKS_DEFAULT;
    private static volatile boolean rayDistanceCheck = RAY_DISTANCE_CHECK_DEFAULT;
    private static volatile boolean rayLosCheck = RAY_LOS_CHECK_DEFAULT;
    private static volatile boolean blindZeroing = BLIND_ZEROING_DEFAULT;
    private static volatile boolean bytecodeHealth = BYTECODE_HEALTH_DEFAULT;
    private static volatile boolean shadowWrite = SHADOW_WRITE_DEFAULT;

    private AttackOptions() {
    }

    // ===================== 按玩家：布尔开关读写 =====================

    /** A2：该玩家挥砍时是否追加全部伤害类型轮打。 */
    public static boolean allDamageTypes(@Nullable UUID playerId) {
        return playerId == null ? ALL_DAMAGE_TYPES_DEFAULT
                : ALL_DAMAGE_TYPES.getOrDefault(playerId, ALL_DAMAGE_TYPES_DEFAULT);
    }

    /** 运行期改一项；{@code null} 玩家表示改启动默认值本局内的取值（不存在"改 -D"）。 */
    public static void setAllDamageTypes(@Nullable UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        ALL_DAMAGE_TYPES.put(playerId, enabled);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期切换 玩家=" + playerId + " 全部伤害类型轮打=" + enabled);
    }

    /** A7：该玩家的死亡锁与每 tick 死亡压制是否生效。 */
    public static boolean deathLock(@Nullable UUID playerId) {
        return playerId == null ? DEATH_LOCK_DEFAULT
                : DEATH_LOCK.getOrDefault(playerId, DEATH_LOCK_DEFAULT);
    }

    public static void setDeathLock(@Nullable UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        DEATH_LOCK.put(playerId, enabled);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期切换 玩家=" + playerId + " 死亡锁=" + enabled);
    }

    /** A11：该玩家右键时是否把范围内的掉落物吸进背包。 */
    public static boolean itemAttraction(@Nullable UUID playerId) {
        return playerId == null ? ITEM_ATTRACTION_DEFAULT
                : ITEM_ATTRACTION.getOrDefault(playerId, ITEM_ATTRACTION_DEFAULT);
    }

    public static void setItemAttraction(@Nullable UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        ITEM_ATTRACTION.put(playerId, enabled);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期切换 玩家=" + playerId + " 远距离拾取=" + enabled);
    }

    /** 清场时该玩家是否真的移除生物。 */
    public static boolean clearRemove(@Nullable UUID playerId) {
        return playerId == null ? CLEAR_REMOVE_DEFAULT
                : CLEAR_REMOVE.getOrDefault(playerId, CLEAR_REMOVE_DEFAULT);
    }

    public static void setClearRemove(@Nullable UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        CLEAR_REMOVE.put(playerId, enabled);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期切换 玩家=" + playerId + " 清场移除=" + enabled);
    }

    /**
     * 旧「硬摘除」开关的读取口。
     *
     * @deprecated 2.3.14 起清场只认 {@code attack_clear_remove} + {@code attack_remove_depth}；
     *             本方法仅为旧存档迁移保留。
     */
    @Deprecated
    public static boolean clearHardRemove(@Nullable UUID playerId) {
        return playerId == null ? CLEAR_HARD_REMOVE_DEFAULT
                : CLEAR_HARD_REMOVE.getOrDefault(playerId, CLEAR_HARD_REMOVE_DEFAULT);
    }

    public static void setClearHardRemove(@Nullable UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        CLEAR_HARD_REMOVE.put(playerId, enabled);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期切换 玩家=" + playerId + " 清场硬摘除=" + enabled);
    }

    /** 清场时该玩家是否清掉范围内的掉落物。 */
    public static boolean clearItems(@Nullable UUID playerId) {
        return playerId == null ? CLEAR_ITEMS_DEFAULT
                : CLEAR_ITEMS.getOrDefault(playerId, CLEAR_ITEMS_DEFAULT);
    }

    public static void setClearItems(@Nullable UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        CLEAR_ITEMS.put(playerId, enabled);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期切换 玩家=" + playerId + " 清场清掉落物=" + enabled);
    }

    /** 清场时该玩家是否清掉范围内的经验球。 */
    public static boolean clearXp(@Nullable UUID playerId) {
        return playerId == null ? CLEAR_XP_DEFAULT
                : CLEAR_XP.getOrDefault(playerId, CLEAR_XP_DEFAULT);
    }

    public static void setClearXp(@Nullable UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        CLEAR_XP.put(playerId, enabled);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期切换 玩家=" + playerId + " 清场清经验球=" + enabled);
    }

    // ===================== 按玩家：危险区三条（默认全关） =====================

    /** 危险区①：该玩家攻击命中后，是否对命中实体的运行时类做方法层打空。 */
    public static boolean dispatchHollow(@Nullable UUID playerId) {
        return playerId == null ? DISPATCH_HOLLOW_DEFAULT
                : DISPATCH_HOLLOW.getOrDefault(playerId, DISPATCH_HOLLOW_DEFAULT);
    }

    public static void setDispatchHollow(@Nullable UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        DISPATCH_HOLLOW.put(playerId, enabled);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期切换 玩家=" + playerId
                + " 危险区:攻击打空目标类=" + enabled);
    }

    /** 危险区②：该玩家攻击命中后，是否重建目标所在维度的实体容器。 */
    public static boolean dispatchSwapContainer(@Nullable UUID playerId) {
        return playerId == null ? DISPATCH_SWAP_DEFAULT
                : DISPATCH_SWAP.getOrDefault(playerId, DISPATCH_SWAP_DEFAULT);
    }

    public static void setDispatchSwapContainer(@Nullable UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        DISPATCH_SWAP.put(playerId, enabled);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期切换 玩家=" + playerId
                + " 危险区:攻击重建容器=" + enabled);
    }

    /** 危险区③：该玩家是否要求"移除不豁免玩家"。 */
    public static boolean removeIncludingPlayers(@Nullable UUID playerId) {
        return playerId == null ? REMOVE_INCLUDING_PLAYERS_DEFAULT
                : REMOVE_INCLUDING_PLAYERS.getOrDefault(playerId, REMOVE_INCLUDING_PLAYERS_DEFAULT);
    }

    public static void setRemoveIncludingPlayers(@Nullable UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        REMOVE_INCLUDING_PLAYERS.put(playerId, enabled);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期切换 玩家=" + playerId
                + " 危险区:移除不豁免玩家=" + enabled);
    }

    /** 危险区三条的启动默认值（自检/日志用；面板默认关由注册表与镜像共同保证）。 */
    public static boolean dispatchHollowDefault() {
        return DISPATCH_HOLLOW_DEFAULT;
    }

    public static boolean dispatchSwapContainerDefault() {
        return DISPATCH_SWAP_DEFAULT;
    }

    public static boolean removeIncludingPlayersDefault() {
        return REMOVE_INCLUDING_PLAYERS_DEFAULT;
    }

    // ===================== 按玩家：数值项读写 =====================

    /** 该玩家的移除深度（清场时用）。 */
    public static RemoveDepth removeDepth(@Nullable UUID playerId) {
        return playerId == null ? REMOVE_DEPTH_DEFAULT
                : REMOVE_DEPTH.getOrDefault(playerId, REMOVE_DEPTH_DEFAULT);
    }

    public static void setRemoveDepth(@Nullable UUID playerId, RemoveDepth depth) {
        if (playerId == null) {
            return;
        }
        RemoveDepth actual = depth == null ? RemoveDepth.LIST : depth;
        REMOVE_DEPTH.put(playerId, actual);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期改值 玩家=" + playerId + " 移除深度=" + actual.label());
    }

    /** 该玩家写血量用哪一层。 */
    public static WriteLayer writeLayer(@Nullable UUID playerId) {
        return playerId == null ? WRITE_LAYER_DEFAULT
                : WRITE_LAYER.getOrDefault(playerId, WRITE_LAYER_DEFAULT);
    }

    public static void setWriteLayer(@Nullable UUID playerId, WriteLayer layer) {
        if (playerId == null) {
            return;
        }
        WRITE_LAYER.put(playerId, layer == null ? WriteLayer.AUTO : layer);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期改值 玩家=" + playerId + " 写血量层="
                + writeLayer(playerId).label);
    }

    /** 该玩家反射清零链做哪几步。 */
    public static ZeroingMode zeroingMode(@Nullable UUID playerId) {
        return playerId == null ? ZEROING_MODE_DEFAULT
                : ZEROING_MODE.getOrDefault(playerId, ZEROING_MODE_DEFAULT);
    }

    public static void setZeroingMode(@Nullable UUID playerId, ZeroingMode mode) {
        if (playerId == null) {
            return;
        }
        ZEROING_MODE.put(playerId, mode == null ? ZeroingMode.BOTH : mode);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期改值 玩家=" + playerId + " 清零模式="
                + zeroingMode(playerId).label);
    }

    /** 该玩家的范围半径（方块）。 */
    public static double areaRadius(@Nullable UUID playerId) {
        return playerId == null ? AREA_RADIUS_DEFAULT
                : AREA_RADIUS.getOrDefault(playerId, AREA_RADIUS_DEFAULT);
    }

    public static void setAreaRadius(@Nullable UUID playerId, double radius) {
        if (playerId == null) {
            return;
        }
        double clamped = clamp(radius, AREA_RADIUS_MIN, AREA_RADIUS_MAX);
        AREA_RADIUS.put(playerId, clamped);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期改值 玩家=" + playerId + " 范围半径=" + clamped);
    }

    /** 该玩家的投射物溅射半径（方块）。 */
    public static double projectileSplash(@Nullable UUID playerId) {
        return playerId == null ? PROJECTILE_SPLASH_DEFAULT
                : PROJECTILE_SPLASH.getOrDefault(playerId, PROJECTILE_SPLASH_DEFAULT);
    }

    public static void setProjectileSplash(@Nullable UUID playerId, double splash) {
        if (playerId == null) {
            return;
        }
        double clamped = clamp(splash, PROJECTILE_SPLASH_MIN, PROJECTILE_SPLASH_MAX);
        PROJECTILE_SPLASH.put(playerId, clamped);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期改值 玩家=" + playerId + " 投射物溅射=" + clamped);
    }

    // ===================== 只由启动参数决定的项 =====================

    /** 投射物速度（方块 / tick）。没有面板项，只有 -D。 */
    public static double projectileSpeed() {
        return PROJECTILE_SPEED;
    }

    /** 投射物最大飞行距离（方块）。没有面板项，只有 -D。 */
    public static double projectileRange() {
        return PROJECTILE_RANGE;
    }

    // ===================== 全局开关读写 =====================

    // ===================== 星辉伤害（按玩家） =====================

    /** 该玩家挥砍时要不要打那一下"星辉伤害"（伤害管道总开关）。 */
    public static boolean starDamageEnabled(@Nullable UUID playerId) {
        return playerId == null ? STAR_DAMAGE_DEFAULT : STAR_DAMAGE.getOrDefault(playerId, STAR_DAMAGE_DEFAULT);
    }

    /** 兼容旧调用：启动默认值。 */
    public static boolean starDamageEnabled() {
        return STAR_DAMAGE_DEFAULT;
    }

    public static void setStarDamageEnabled(@Nullable UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        STAR_DAMAGE.put(playerId, enabled);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期切换 玩家=" + playerId + " 星辉伤害=" + enabled);
    }

    /** 该玩家的星辉伤害值；{@code 0} 表示满额（{@code Float.MAX_VALUE}）。 */
    public static float starDamageValue(@Nullable UUID playerId) {
        return (float) (playerId == null ? (double) STAR_DAMAGE_VALUE_DEFAULT
                : STAR_DAMAGE_VALUE.getOrDefault(playerId, (double) STAR_DAMAGE_VALUE_DEFAULT));
    }

    public static float starDamageValue() {
        return STAR_DAMAGE_VALUE_DEFAULT;
    }

    public static void setStarDamageValue(@Nullable UUID playerId, double value) {
        if (playerId == null || Double.isNaN(value) || Double.isInfinite(value)) {
            return;
        }
        double clamped = clamp(value, STAR_DAMAGE_MIN, STAR_DAMAGE_MAX);
        STAR_DAMAGE_VALUE.put(playerId, clamped);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期改值 玩家=" + playerId + " 星辉伤害值=" + clamped);
    }

    // ===================== 剑本身的攻击力（按玩家） =====================

    /** 该玩家用星辉剑时的最终攻击力（物品属性 + 玩家差额）。 */
    public static double bladeDamage(@Nullable UUID playerId) {
        return playerId == null ? BLADE_DAMAGE_DEFAULT_VALUE
                : BLADE_DAMAGE.getOrDefault(playerId, BLADE_DAMAGE_DEFAULT_VALUE);
    }

    /** 物品属性里注册的默认值（所有玩家共用）。 */
    public static double bladeDamageDefault() {
        return BLADE_DAMAGE_DEFAULT_VALUE;
    }

    public static void setBladeDamage(@Nullable UUID playerId, double value) {
        if (playerId == null || Double.isNaN(value) || Double.isInfinite(value)) {
            return;
        }
        double clamped = clamp(value, BLADE_DAMAGE_MIN, BLADE_DAMAGE_MAX);
        BLADE_DAMAGE.put(playerId, clamped);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期改值 玩家=" + playerId + " 剑攻击力=" + clamped);
    }

    // ===================== 当前血量直写（按玩家） =====================

    /** 该玩家是否允许"把目标当前血量写成指定值"。 */
    public static boolean setHealthEnabled(@Nullable UUID playerId) {
        return playerId == null ? SET_HEALTH_DEFAULT : SET_HEALTH.getOrDefault(playerId, SET_HEALTH_DEFAULT);
    }

    /** 兼容旧调用：无玩家上下文时读默认值。 */
    public static boolean setHealthEnabled() {
        return SET_HEALTH_DEFAULT;
    }

    public static void setSetHealthEnabled(@Nullable UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        SET_HEALTH.put(playerId, enabled);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期切换 玩家=" + playerId + " setHealth直写=" + enabled);
    }

    /** 该玩家写进去的"当前血量"值。 */
    public static float setHealthValue(@Nullable UUID playerId) {
        return (float) (playerId == null ? SET_HEALTH_VALUE_DEFAULT
                : SET_HEALTH_VALUE.getOrDefault(playerId, (double) SET_HEALTH_VALUE_DEFAULT));
    }

    public static float setHealthValue() {
        return SET_HEALTH_VALUE_DEFAULT;
    }

    public static void setSetHealthValue(@Nullable UUID playerId, double value) {
        if (playerId == null || Double.isNaN(value) || Double.isInfinite(value)) {
            return;
        }
        double clamped = clamp(value, HEALTH_VALUE_MIN, HEALTH_VALUE_MAX);
        SET_HEALTH_VALUE.put(playerId, clamped);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期改值 玩家=" + playerId + " setHealthValue=" + clamped);
    }

    // ===================== 血量上限直写（按玩家，与当前血量完全独立） =====================

    /** 该玩家是否允许"改写目标血量上限"。 */
    public static boolean maxHealthEnabled(@Nullable UUID playerId) {
        return playerId == null ? MAX_HEALTH_DEFAULT : MAX_HEALTH.getOrDefault(playerId, MAX_HEALTH_DEFAULT);
    }

    public static boolean maxHealthEnabled() {
        return MAX_HEALTH_DEFAULT;
    }

    public static void setMaxHealthEnabled(@Nullable UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        MAX_HEALTH.put(playerId, enabled);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期切换 玩家=" + playerId + " 血量上限直写=" + enabled);
    }

    /** 该玩家写进去的"血量上限"值。 */
    public static float maxHealthValue(@Nullable UUID playerId) {
        return (float) (playerId == null ? (double) MAX_HEALTH_VALUE_DEFAULT
                : MAX_HEALTH_VALUE.getOrDefault(playerId, (double) MAX_HEALTH_VALUE_DEFAULT));
    }

    public static float maxHealthValue() {
        return MAX_HEALTH_VALUE_DEFAULT;
    }

    public static void setMaxHealthValue(@Nullable UUID playerId, double value) {
        if (playerId == null || Double.isNaN(value) || Double.isInfinite(value)) {
            return;
        }
        double clamped = clamp(value, MAX_HEALTH_MIN, MAX_HEALTH_MAX);
        MAX_HEALTH_VALUE.put(playerId, clamped);
        ModLog.log(ModLog.ATTACK, "AttackOptions 运行期改值 玩家=" + playerId + " 血量上限=" + clamped);
    }


    /** getHealth 读侧劫持开关（无改值能力，只有累计通道）。 */
    public static boolean getHealthEnabled() {
        return getHealth;
    }

    public static void setGetHealthEnabled(boolean enabled) {
        getHealth = enabled;
        ModLog.log(ModLog.ATTACK, "AttackOptions 全局切换 getHealth劫持=" + enabled);
        if (!enabled) {
            // 关掉读侧劫持时把"已累计的伤害份额"一起清掉：否则下次再打开会沿用旧累计，
            // 表现成"刚开就被读成 0 血"（A15 状态管理问题）。
            ModifyHpDamageChannel.resetAll();
        }
    }

    /** 反射清零总闸：清同步数据 + 清状态字段这套能力是否可用。 */
    public static boolean reflectionZeroing() {
        return reflectionZeroing;
    }

    public static void setReflectionZeroing(boolean enabled) {
        reflectionZeroing = enabled;
        ModLog.log(ModLog.ATTACK, "AttackOptions 全局切换 反射清零=" + enabled);
    }

    /** 移除收尾补齐（stopRiding / 乘客下车 / invalidateCaps）。 */
    public static boolean removeFinishHooks() {
        return removeFinishHooks;
    }

    public static void setRemoveFinishHooks(boolean enabled) {
        removeFinishHooks = enabled;
        ModLog.log(ModLog.ATTACK, "AttackOptions 全局切换 移除收尾补齐=" + enabled);
    }

    /** 服务端射线距离校验开关。 */
    public static boolean rayDistanceCheck() {
        return rayDistanceCheck;
    }

    public static void setRayDistanceCheck(boolean enabled) {
        rayDistanceCheck = enabled;
        ModLog.log(ModLog.ATTACK, "AttackOptions 全局切换 射线距离校验=" + enabled);
    }

    /** 无差别清零（扫描清扫同步数据 + 字段）。 */
    public static boolean blindZeroing() {
        return blindZeroing;
    }

    public static void setBlindZeroing(boolean enabled) {
        blindZeroing = enabled;
        ModLog.log(ModLog.ATTACK, "AttackOptions 全局切换 无差别清零=" + enabled);
    }

    /** 字节码解析血量字段（写血量第 1 层）。 */
    public static boolean bytecodeHealth() {
        return bytecodeHealth;
    }

    public static void setBytecodeHealth(boolean enabled) {
        bytecodeHealth = enabled;
        ModLog.log(ModLog.ATTACK, "AttackOptions 全局切换 字节码解析血量字段=" + enabled);
    }

    /** 影子字段一并写入。 */
    public static boolean shadowWrite() {
        return shadowWrite;
    }

    public static void setShadowWrite(boolean enabled) {
        shadowWrite = enabled;
        ModLog.log(ModLog.ATTACK, "AttackOptions 全局切换 影子字段写入=" + enabled);
    }

    /** 射线距离上限（方块），只有 -D 可调。 */
    public static double rayMaxDistance() {
        return RAY_MAX_DISTANCE;
    }

    /** 服务端视线校验开关。 */
    public static boolean rayLosCheck() {
        return rayLosCheck;
    }

    public static void setRayLosCheck(boolean enabled) {
        rayLosCheck = enabled;
        ModLog.log(ModLog.ATTACK, "AttackOptions 全局切换 射线视线校验=" + enabled);
    }

    // ===================== 删除存档项 / 登录回填 =====================

    /** 丢弃该玩家的运行期覆盖，回到启动默认值（面板「删档」）。 */
    public static void clear(@Nullable UUID playerId, String id) {
        if (playerId == null || id == null) {
            return;
        }
        switch (id) {
            case "attack_all_damage_types" -> ALL_DAMAGE_TYPES.remove(playerId);
            case "attack_death_lock" -> DEATH_LOCK.remove(playerId);
            case "attack_item_attraction" -> ITEM_ATTRACTION.remove(playerId);
            case "attack_clear_remove" -> CLEAR_REMOVE.remove(playerId);
            case "attack_clear_hard_remove" -> CLEAR_HARD_REMOVE.remove(playerId);
            case "attack_clear_items" -> CLEAR_ITEMS.remove(playerId);
            case "attack_clear_xp" -> CLEAR_XP.remove(playerId);
            case "attack_area_radius" -> AREA_RADIUS.remove(playerId);
            case "attack_remove_depth" -> REMOVE_DEPTH.remove(playerId);
            case "attack_write_layer" -> WRITE_LAYER.remove(playerId);
            case "attack_zeroing_mode" -> ZEROING_MODE.remove(playerId);
            case "attack_set_health" -> SET_HEALTH.remove(playerId);
            case "attack_set_health_value" -> SET_HEALTH_VALUE.remove(playerId);
            case "attack_max_health" -> MAX_HEALTH.remove(playerId);
            case "attack_max_health_value" -> MAX_HEALTH_VALUE.remove(playerId);
            case "attack_star_damage" -> STAR_DAMAGE.remove(playerId);
            case "attack_star_damage_value" -> STAR_DAMAGE_VALUE.remove(playerId);
            case "attack_blade_damage" -> BLADE_DAMAGE.remove(playerId);
            case "attack_projectile_splash" -> PROJECTILE_SPLASH.remove(playerId);
            // 危险区三条：删档 = 回到"默认关"，运行期镜像一并清掉。
            case "attack_dispatch_hollow" -> DISPATCH_HOLLOW.remove(playerId);
            case "attack_dispatch_swapcontainer" -> DISPATCH_SWAP.remove(playerId);
            case "attack_remove_including_players" -> REMOVE_INCLUDING_PLAYERS.remove(playerId);
            default -> {
            }
        }
    }

    /** 当前启动默认口径快照，供日志/自检使用。 */
    public static String describe() {
        return "默认: 全部伤害类型轮打=" + ALL_DAMAGE_TYPES_DEFAULT
                + " 死亡锁=" + DEATH_LOCK_DEFAULT
                + " 远距离拾取=" + ITEM_ATTRACTION_DEFAULT
                + " 清场移除=" + CLEAR_REMOVE_DEFAULT
                + " 清场硬摘除=" + CLEAR_HARD_REMOVE_DEFAULT
                + " 清场清掉落物=" + CLEAR_ITEMS_DEFAULT
                + " 清场清经验球=" + CLEAR_XP_DEFAULT
                + " | 危险区默认: 打空目标类=" + DISPATCH_HOLLOW_DEFAULT
                + " 重建容器=" + DISPATCH_SWAP_DEFAULT
                + " 移除不豁免玩家=" + REMOVE_INCLUDING_PLAYERS_DEFAULT
                + " 范围半径=" + AREA_RADIUS_DEFAULT
                + " 投射物溅射=" + PROJECTILE_SPLASH_DEFAULT
                + " 投射物速度=" + PROJECTILE_SPEED
                + " 投射物射程=" + PROJECTILE_RANGE
                + " | 全局: 反射清零=" + reflectionZeroing
                + " setHealth默认开=" + SET_HEALTH_DEFAULT + "(值=" + SET_HEALTH_VALUE_DEFAULT + ")"
                + " 血量上限默认开=" + MAX_HEALTH_DEFAULT + "(值=" + MAX_HEALTH_VALUE_DEFAULT + ")"
                + " getHealth劫持=" + getHealth;
    }

    private static double clamp(double value, double min, double max) {
        if (Double.isNaN(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    /** 数值型系统属性：解析失败 / 缺省都回退，并钳到合法区间。 */
    private static double doubleProp(String key, double fallback, double min, double max) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return clamp(Double.parseDouble(raw.trim()), min, max);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /** 宽松的浮点解析：解析失败 / 缺省 / 非法值时返回 {@code fallback}，绝不抛异常。 */
    static float number(String raw, float fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            String v = raw.trim();
            if (v.isEmpty()) {
                return fallback;
            }
            float parsed = Float.parseFloat(v);
            if (Float.isNaN(parsed) || Float.isInfinite(parsed)) {
                return fallback;
            }
            return parsed;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /**
     * 宽松的布尔解析：{@code 1/true/on/yes} 为真（大小写不敏感），其余为假。
     * 与 {@code ModForgeEvents} 里测试钩子的 {@code truthy} 同口径，避免两套写法。
     */
    static boolean truthy(String raw) {
        if (raw == null) {
            return false;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        return "1".equals(v) || "true".equals(v) || "on".equals(v) || "yes".equals(v);
    }
}
