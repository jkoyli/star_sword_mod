package cn.autoforged.dispatchfixture;

/**
 * D4 专用"后加载类"：启动时不加载、没有任何静态引用，只有 dispatch 完成后由
 * {@code /starsword dispatch loadclass cn.autoforged.dispatchfixture.FixtureLate probe}
 * 通过目标 jar 的类加载器加载。
 *
 * <p>正常应返回 42；加载期打空命中后方法体为空，返回 0。
 */
public final class FixtureLate {
    private FixtureLate() {
    }

    public static int probe() {
        return 42;
    }

    public static String tag() {
        return "fixture-late";
    }
}
