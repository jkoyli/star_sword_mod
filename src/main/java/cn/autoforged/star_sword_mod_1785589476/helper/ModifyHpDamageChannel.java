package cn.autoforged.star_sword_mod_1785589476.helper;

import net.minecraft.world.entity.LivingEntity;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 读侧「修饰血量伤害」通道 —— 攻击侧 getHealth 劫持的弹药。
 *
 * <h2>它是什么</h2>
 * <p>一条<b>独立于原版血量</b>的伤害累计通道：命中时往里累加，{@code getHealth()} 的返回值按
 * {@code 最大值血量 × (1 − 累加值)} 计算，再与真实读数取小。累加值越过 1.0 后公式自然为负，
 * 所有读 {@code getHealth()} 的系统都会认为目标已死——而真实血量一点没动。
 *
 * <p>通道标识常量 {@link #DATA_MODIFY_HP_DAMAGE_ID} 就是这条通道的名字：日志、{@link #describe()}
 * 与排查时对外只用它。语义是「被修改掉的血量份额」，1.0 表示读数被压到 0。
 *
 * <h2>为什么不做成 {@code EntityDataAccessor}</h2>
 * <p>真同步数据项需要先把 DataItem 塞进每个实体的 {@code itemsById} 才能 {@code set}，
 * 而客户端收到未注册 id 的行为依版本/实现而异。这里先用「服务端权威 + 按 UUID 累计」的最简形态，
 * 保证不会因为注入失败拖垮实体同步；要升级成"其它模组在 {@code SynchedEntityData} 里能看见的通道"，
 * 需要同时在 {@code HealthDataItemInstaller} 同一把写锁内注入 DataItem 并做双端注册。
 *
 * <h2>没有自由改值</h2>
 * <p>与 {@link AttackOptions#setHealthValue()} 不同，这条通道<b>不接受任意设定值</b>：
 * 唯一输入是命中次数（{@link #PER_HIT} 为每次命中的累加量）。这样"读侧伪造"就只有一个变量，
 * 排查时不会和"写侧改值"混在一起。
 */
public final class ModifyHpDamageChannel {

    /** 通道标识（对外唯一定名）。 */
    public static final String DATA_MODIFY_HP_DAMAGE_ID = "DATA_MODIFY_HP_DAMAGE_ID";

    /**
     * 每次命中的累加量。<b>1.0</b> 表示命中一次就把读数压到 0（{@code 1 − 1 = 0}）。
     *
     * <p>刻意做成常量而不是配置项：本通道的语义是"挨几下"，不是"读到多少"。
     */
    private static final float PER_HIT = 1.0F;

    /** 服务端权威累计：实体 UUID → 累加值。 */
    private static final Map<UUID, Float> DAMAGE = new ConcurrentHashMap<>();

    private ModifyHpDamageChannel() {
    }

    /** 命中一次：累加 {@link #PER_HIT}。仅服务端生效。 */
    public static void addHit(LivingEntity target) {
        add(target, PER_HIT);
    }

    /** 按给定增量累加（预留给"一次命中打多段"的场景）。仅服务端生效。 */
    public static void add(LivingEntity target, float amount) {
        if (target == null || target.level().isClientSide || Float.isNaN(amount) || amount <= 0.0F) {
            return;
        }
        float now = DAMAGE.merge(target.getUUID(), amount, Float::sum);
        ModLog.attack("ModifyHpDamageChannel 累加", null, target,
                "通道=" + DATA_MODIFY_HP_DAMAGE_ID + " 增量=" + amount + " 累计=" + now);
    }

    /** 当前累计值；无记录返回 0。 */
    public static float damage(LivingEntity target) {
        if (target == null) {
            return 0.0F;
        }
        return DAMAGE.getOrDefault(target.getUUID(), 0.0F);
    }

    /** 清掉某个实体的累计（复活/重生/重新开始计数时用）。 */
    public static void reset(LivingEntity target) {
        if (target == null) {
            return;
        }
        if (DAMAGE.remove(target.getUUID()) != null) {
            ModLog.attack("ModifyHpDamageChannel 清零", null, target, "通道=" + DATA_MODIFY_HP_DAMAGE_ID);
        }
    }

    /** 停机时整体清零（跨存档/跨世界不残留）。 */
    public static void resetAll() {
        int size = DAMAGE.size();
        DAMAGE.clear();
        if (size > 0) {
            ModLog.attack("ModifyHpDamageChannel 停机清零", null, null,
                    "通道=" + DATA_MODIFY_HP_DAMAGE_ID + " 清掉=" + size);
        }
    }

    /**
     * 读侧折算：{@code min(真实读数, 最大值血量 × (1 − 累计值))}。
     *
     * <p>没有累计（{@code <= 0}）时原样返回，保证"没打过"的实体行为完全不变。
     * 累加值越过 1.0 后结果为负——这是刻意的：负读数会被原版 {@code <= 0} 判死，
     * 也会被 {@code SetHealthPacket} 原样发给客户端。
     */
    public static float applyRead(LivingEntity self, float vanilla) {
        float damage = damage(self);
        if (damage <= 0.0F) {
            return vanilla;
        }
        // 目标已经真的死了（或正在死亡）：累计值到此为止，清掉。
        // 否则复活/重生后会沿用"上次挨打的份额"，一开开关就显示成 0 血。
        if (vanilla <= 0.0F) {
            reset(self);
            return vanilla;
        }
        float max;
        try {
            max = self.getMaxHealth();
        } catch (Throwable throwable) {
            return vanilla;
        }
        if (Float.isNaN(max) || max <= 0.0F) {
            return vanilla;
        }
        float modified = max * (1.0F - damage);
        return Math.min(vanilla, modified);
    }

    /** 当前状态快照，供状态输出使用。 */
    public static String describe() {
        return "通道=" + DATA_MODIFY_HP_DAMAGE_ID + " 跟踪实体=" + DAMAGE.size() + " 每命中增量=" + PER_HIT;
    }
}
