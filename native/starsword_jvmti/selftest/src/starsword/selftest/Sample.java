package starsword.selftest;

/** M0 自测的采样类之一：在 agent hook 注册之后才被加载。 */
public final class Sample {

    private Sample() {
    }

    /** 通用布尔方法（M2 端到端验收会用补丁把返回值翻转）。 */
    public static boolean flag() {
        return false;
    }

    /**
     * 运行期字节回读（checkClasses/checkDelay）用的方法：方法体非空，
     * GetBytecodes 有稳定且非零的长度，便于断言 `check.bytecodes ... method=allow ... len=...`。
     */
    public static boolean allow() {
        int sum = 0;
        for (int i = 1; i <= 3; i++) {
            sum += i;
        }
        return sum == 6;
    }
}
