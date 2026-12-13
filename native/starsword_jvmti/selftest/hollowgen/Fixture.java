/**
 * B3 native 打空生成器的 fixture。
 *
 * 覆盖要求：构造器、int、String、void、long、static 方法；额外覆盖 float/double/boolean。
 * 构造器必须仍然执行（设置 base/state），可打空方法必须返回类型默认值，
 * void 方法不得再改状态。
 */
public class Fixture {

    public static int state = 0;

    private final int base;

    public Fixture(int base) {
        this.base = base;
        state = 7;
    }

    public int intValue() {
        return base + 42;
    }

    public String text() {
        return "v" + base;
    }

    public void bump() {
        state = 99;
    }

    public long longValue() {
        return 123456789L;
    }

    public double doubleValue() {
        return 2.5d;
    }

    public float floatValue() {
        return 3.5f;
    }

    public boolean flag() {
        return true;
    }

    public static int staticValue() {
        return 123;
    }

    public static void staticBump() {
        state = 55;
    }
}
