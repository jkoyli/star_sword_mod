package cn.autoforged.star_sword_mod_1785589476.discovery;

/**
 * 一个"候选血量字段"及其证据。
 *
 * <h2>两个必须分开的维度</h2>
 * <ul>
 *   <li>{@link Kind}：这个字段是<b>存储</b>（伤害直接写它）、<b>计算</b>（getHealth 返回表达式）、
 *       还是<b>派生</b>（每 tick 从别处同步的副本）；</li>
 *   <li>{@link Polarity}：数值方向。<b>health 型</b>越小越死（写 0 = 死），
 *       <b>damage 型</b>越大越死（写 0 = 满血/无敌）。</li>
 * </ul>
 *
 * <p><b>极性判不出时的约定（已裁定）</b>：{@link Polarity#UNKNOWN} 一律<b>按 health 型写入</b>
 * （即写 {@code setHealthValue()}，默认 0），不因为"判不出"而放弃写入。
 * 也就是说"判不出"只影响日志与置信度，不影响是否动手。
 *
 * <p>{@link #score} 是证据强度（差分命中 + 字节码读点 + 死亡分支比较），越大越可信；
 * 同分时存储型优先、health 型优先。
 */
public final class HealthCandidate {

    /** 字段的语义类型。 */
    public enum Kind {
        /** 存储型：伤害路径直接写这个字段。 */
        STORAGE,
        /** 计算型：{@code getHealth()} 返回由它参与计算的表达式。 */
        COMPUTED,
        /** 派生型：每 tick 从别处同步过来的副本（写了会被覆盖）。 */
        DERIVED,
        /** 判不出。 */
        UNKNOWN
    }

    /** 数值方向。 */
    public enum Polarity {
        /** 越小越死（正常血量）。 */
        HEALTH_LIKE,
        /** 越大越死（伤害/侵蚀计数器，例如 soulDamage 累计到 1 就死）。 */
        DAMAGE_LIKE,
        /** 判不出 —— <b>按 {@link #HEALTH_LIKE} 处理</b>。 */
        UNKNOWN
    }

    public final ValueHandle handle;
    public final Kind kind;
    public final Polarity polarity;
    public final int score;
    public final String evidence;

    public HealthCandidate(ValueHandle handle, Kind kind, Polarity polarity, int score, String evidence) {
        this.handle = handle;
        this.kind = kind == null ? Kind.UNKNOWN : kind;
        this.polarity = polarity == null ? Polarity.UNKNOWN : polarity;
        this.score = score;
        this.evidence = evidence == null ? "" : evidence;
    }

    /** 写入时应采用的"死亡值"：damage 型写 1.0（越过常见阈值），其余用调用方给的值。 */
    public float deathValue(float configuredValue) {
        return polarity == Polarity.DAMAGE_LIKE ? 1.0F : configuredValue;
    }

    /** 是否值得动手写：只要 handle 有效就写（判不出极性也写）。 */
    public boolean writable() {
        return handle != null && handle.isStillValid();
    }

    @Override
    public String toString() {
        return handle + "｜" + kind + "/" + polarity + " score=" + score + (evidence.isEmpty() ? "" : "｜" + evidence);
    }
}
