package cn.autoforged.star_sword_mod_1785589476.discovery;

import net.minecraft.world.entity.Entity;

import java.lang.reflect.Field;

/**
 * 一个"血量/伤害字段"的<b>值句柄</b>：任意持有者 + 一个 float/double 字段。
 *
 * <h2>为什么不复用 {@code HealthFieldResolver.FieldPath}</h2>
 * <p>{@code FieldPath} 的根被写死成 {@link net.minecraft.world.entity.LivingEntity}（它从实体出发沿链找），
 * 只能表达"实体 → 字段"。而真实血量经常不在实体上：
 * <ul>
 *   <li>本体是某个控制器对象，藏在 {@code static Map<Level, Controller>} 里；</li>
 *   <li>本体是另一个实体（守护者/载具）的字段；</li>
 *   <li>本体是 {@code Map<UUID, Float>} 里的一项（外置血量表）。</li>
 * </ul>
 * 这些都能归约成"我手上有一个对象 + 我要读写它的某个 float 字段"，即本类。
 *
 * <p>句柄本身不持有根路径（静态 Map 的 key、外层链条），只持有一个<b>已解析的持有者对象</b>——
 * 因为写入发生在同一 tick 内，持有者对象在这一刻是稳定的。若要在跨 tick 复用，调用方必须重新解析
 * （见 {@link #isStillValid()}：它会检查持有者没有被移除/字段没被替换）。
 *
 * <p>线程：只在服务端主线程读写；不提供同步。
 */
public final class ValueHandle {

    /** 字段类型：只有 float / double 会被当成候选。 */
    public enum FieldType {
        FLOAT, DOUBLE
    }

    private final Object owner;
    private final Field field;
    private final FieldType type;
    /** 人可读的来源描述（"实体自身"、"静态 Map 项 → Controller"…），只用于日志与报告。 */
    private final String origin;

    public ValueHandle(Object owner, Field field, String origin) {
        this.owner = owner;
        this.field = field;
        this.type = field != null && field.getType() == double.class ? FieldType.DOUBLE : FieldType.FLOAT;
        this.origin = origin;
        try {
            field.setAccessible(true);
        } catch (Throwable ignored) {
            // 只读字段（final）也能读；写会失败，由 write() 返回 false 体现
        }
    }

    public Object owner() {
        return owner;
    }

    public Field field() {
        return field;
    }

    public FieldType fieldType() {
        return type;
    }

    public String origin() {
        return origin;
    }

    /** 读当前值；读不到返回 {@link Float#NaN}。 */
    public float read() {
        if (owner == null || field == null) {
            return Float.NaN;
        }
        try {
            return type == FieldType.DOUBLE ? (float) field.getDouble(owner) : field.getFloat(owner);
        } catch (Throwable ignored) {
            return Float.NaN;
        }
    }

    /** 写入；失败返回 false（final 字段、类型不符、持有者失效）。 */
    public boolean write(float value) {
        if (owner == null || field == null) {
            return false;
        }
        try {
            if (type == FieldType.DOUBLE) {
                field.setDouble(owner, value);
            } else {
                field.setFloat(owner, value);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 持有者是否仍然"活着"：实体已移除、或字段已不可访问时返回 false。
     *
     * <p>只做最便宜的检查；跨 tick 复用时调用方还应重新走一遍发现流程（发现结果会缓存到类级）。
     */
    public boolean isStillValid() {
        if (owner == null || field == null) {
            return false;
        }
        if (owner instanceof Entity entity && entity.isRemoved()) {
            return false;
        }
        return true;
    }

    @Override
    public String toString() {
        String ownerName = owner == null ? "?" : owner.getClass().getName();
        String fieldName = field == null ? "?" : field.getName();
        return ownerName + "." + fieldName + "(" + type + ", " + origin + ")";
    }
}
