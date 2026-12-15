package fixture;

/** 后续加载的目标类：native CFLH 应在 <clinit>/方法执行前把它打空。 */
public final class LateTarget {
    public static int initRan;

    static {
        initRan = 1;
    }

    public static int value() {
        return 42;
    }
}
