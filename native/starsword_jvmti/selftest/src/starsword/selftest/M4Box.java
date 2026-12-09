package starsword.selftest;

/**
 * M4 jniops 自测的实例类夹具（纯 JDK，无第三方依赖）。
 *
 * 被 {@link M4TargetMain} 的静态字段 {@code box} 持有，作为 jniops
 * getinstancefield / setinstancefield / callinstance 的<b>实例</b>目标类：
 *   - 字段：{@code int value}（getinstancefield / setinstancefield）
 *   - 方法：{@code getValue()} / {@code setValue(int)} / {@code toString()}（callinstance）
 */
public final class M4Box {

    /** 实例字段：jniops 读写的目标。 */
    int value;

    public M4Box(int value) {
        this.value = value;
    }

    public int getValue() {
        return value;
    }

    public void setValue(int value) {
        this.value = value;
    }

    @Override
    public String toString() {
        return "M4Box(" + value + ")";
    }
}
