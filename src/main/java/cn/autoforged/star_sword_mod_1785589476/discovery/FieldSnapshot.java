package cn.autoforged.star_sword_mod_1785589476.discovery;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import net.minecraft.world.entity.LivingEntity;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 某个 {@link LivingEntity} 在某一瞬间的<b>全部 float/double 实例字段快照</b>。
 *
 * <h2>P1 的边界：只扫实体自身</h2>
 * <p>本快照<b>只</b>沿实体的继承链（{@code entity.getClass() → ... → Object}）采集字段，不展开
 * 嵌套对象、不碰静态 Map/List。理由：
 * <ul>
 *   <li>P1 是"施加一次已知伤害 → 比对前后"的最短闭环，必须廉价、可在攻击路径上同步执行；</li>
 *   <li>"血量本体不在实体上"（静态 Map 项、守护者实体、外置血量表）由 P2 静态根扩散负责，
 *       那层需要深度/元素上限，不属于快照；</li>
 *   <li>快照只读值、不写值，纯粹是"测量"，可以被安全地缓存到一帧之后再比对。</li>
 * </ul>
 *
 * <h2>为什么键是 {@link Field} 而不是字段名</h2>
 * <p>字段名会被 obfuscation / SRG 重命名，也会在父子类之间重名（隐藏字段）。{@link Field} 对象
 * 唯一标识"哪个类声明的哪个槽位"，前后两次快照用同一个 {@code Field} 比对才是同一块内存。
 * 本组件的目标也刻意<b>不依赖字段名</b>：名字只作为评分里的一条弱证据（见 {@link HealthDiffer}）。
 *
 * <h2>线程</h2>
 * <p>只在服务端主线程采集与读取；快照本身不可变（内部 map 构建后不再修改），跨线程只读是安全的。
 */
public final class FieldSnapshot {

    /** 快照所属实体（弱语义：本对象只是它的只读观测结果）。 */
    private final LivingEntity entity;

    /** 采集瞬间的 {@code entity.getHealth()}，作为"这一帧的血量基准"；读不到为 {@link Float#NaN}。 */
    private final float healthAtSnapshot;

    /** 字段 → 读数。用 LinkedHashMap 保持"子类字段在前、父类字段在后"的稳定顺序，报告可复现。 */
    private final Map<Field, Float> values;

    /**
     * 采集一个实体。
     *
     * <p>构造过程<b>绝不抛异常</b>：单个字段读失败、类层次里出现不可访问成员，都只跳过该字段。
     *
     * @param entity 目标实体；{@code null} 时得到空快照（不抛异常）
     */
    public FieldSnapshot(LivingEntity entity) {
        this.entity = entity;
        Map<Field, Float> collected;
        float health = Float.NaN;
        if (entity == null) {
            collected = Collections.emptyMap();
        } else {
            collected = collect(entity);
            try {
                // 必须在"内部读"上下文里取血量：读侧劫持（attack_get_health）开着时，
                // entity.getHealth() 返回的是按累计伤害折算后的读数，拿它当差分基准会让
                // "实际掉了多少血"算错（折算后前后都是 0），候选全部丢失或错位。
                health = cn.autoforged.star_sword_mod_1785589476.helper.AttackReadSide
                        .internal(entity::getHealth);
            } catch (Throwable t) {
                // getHealth() 被模组改写炸掉时，不阻断快照；血量基准退化为 NaN，报告里会显示"?"
                health = Float.NaN;
            }
        }
        this.values = collected;
        this.healthAtSnapshot = health;
    }

    /** 语义化命名入口，等价于 {@code new FieldSnapshot(entity)}。 */
    public static FieldSnapshot capture(LivingEntity entity) {
        return new FieldSnapshot(entity);
    }

    /**
     * 沿继承链采集全部 float/double 实例字段。
     *
     * <p>跳过规则：
     * <ul>
     *   <li>{@code static}：静态字段是"类级状态"，不是这个实例的血量，且会被所有实例共享；</li>
     *   <li>非 float/double：int/Integer 之类不可能是被直接比对的连续血量，先不收，避免候选爆炸；</li>
     *   <li>读失败 / 非有限值（NaN、±Inf）：读不到就没有比对意义，跳过并在后续差分里自然消失。</li>
     * </ul>
     * <p>注意：<b>不</b>跳过 {@code final} 字段——final float 也能读，只是写侧会被
     * {@link ValueHandle#write(float)} 拒绝，这是写回阶段该处理的事，不属于快照。
     */
    private static Map<Field, Float> collect(LivingEntity entity) {
        Map<Field, Float> map = new LinkedHashMap<>();
        for (Class<?> clazz = entity.getClass(); clazz != null && clazz != Object.class; clazz = clazz.getSuperclass()) {
            Field[] declared;
            try {
                declared = clazz.getDeclaredFields();
            } catch (Throwable t) {
                // 某些动态生成/受限类不允许枚举字段：跳过这一层，继续父类
                continue;
            }
            for (Field field : declared) {
                try {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    Class<?> type = field.getType();
                    if (type != float.class && type != double.class) {
                        continue;
                    }
                    field.setAccessible(true);
                    float value = type == double.class ? (float) field.getDouble(entity) : field.getFloat(entity);
                    if (!Float.isFinite(value)) {
                        // NaN / 无穷：不是可比较的血量样本
                        continue;
                    }
                    map.put(field, value);
                } catch (Throwable ignored) {
                    // 单个字段不可读（模块隔离、final 常量、类型不符…）：只跳过这一个字段
                }
            }
        }
        return map;
    }

    /** 采集瞬间的读数；该字段没被采集到（或读失败）时返回 {@code null}。 */
    public Float get(Field field) {
        if (field == null) {
            return null;
        }
        return values.get(field);
    }

    /** 本次快照采集到的全部字段（不可变集合，顺序=从子类到父类）。 */
    public Set<Field> fields() {
        return Collections.unmodifiableSet(values.keySet());
    }

    /** 字段 → 读数 的只读视图。 */
    public Map<Field, Float> asMap() {
        return Collections.unmodifiableMap(values);
    }

    /** 快照字段数（诊断用）。 */
    public int size() {
        return values.size();
    }

    /** 采集瞬间的 {@code getHealth()}；读不到返回 {@link Float#NaN}。 */
    public float healthAtSnapshot() {
        return healthAtSnapshot;
    }

    /** 快照所属实体；{@code null} 快照时返回 {@code null}。 */
    public LivingEntity entity() {
        return entity;
    }

    /** 简短诊断串：实体 + 字段数 + 血量基准。 */
    public String describe() {
        String entityDesc;
        try {
            entityDesc = ModLog.describe(entity);
        } catch (Throwable t) {
            entityDesc = String.valueOf(entity);
        }
        return "快照[" + entityDesc + ", 字段数=" + values.size()
                + ", 血量=" + (Float.isFinite(healthAtSnapshot) ? healthAtSnapshot : "?") + "]";
    }

    @Override
    public String toString() {
        return describe();
    }

    /** 便捷：只关心"有没有采集到任何字段"。 */
    public boolean isEmpty() {
        return values.isEmpty();
    }

    /** 兼容性便利：把字段集合当成 {@link Collection} 用（与 {@link #fields()} 同一实例语义）。 */
    public Collection<Field> fieldSet() {
        return fields();
    }
}
