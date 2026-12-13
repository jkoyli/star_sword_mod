/** B3 native 集成测试夹具：原始 probe() 返回 42，打空后应为 0。 */
public class LateTarget {

    public static int probe() {
        return 42;
    }

    public static void noop() {
        System.out.println("original noop");
    }
}
