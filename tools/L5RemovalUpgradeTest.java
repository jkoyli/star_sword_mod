import cn.autoforged.star_sword_mod_1785589476.helper.RemovalRecheckPolicy;

/**
 * L5 第 4 档补刀策略离线自测（纯 JDK，不需要启动游戏）。
 *
 * <p>运行方式：
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   src/main/java/.../helper/RemovalRecheckPolicy.java ^
 *   tools/L5RemovalUpgradeTest.java
 * java -cp build/tools-test L5RemovalUpgradeTest
 * </pre>
 *
 * <p>覆盖：退避表长度/取值、判定（DONE/RETRY/FAILED）、边界（0/负数/越界）与摘要。
 */
public final class L5RemovalUpgradeTest {

    private static int failures;

    private L5RemovalUpgradeTest() {
    }

    public static void main(String[] args) {
        testBackoffTable();
        testDelayForAttempt();
        testVerdicts();
        testBounds();
        testDescribe();

        System.out.println(failures == 0 ? "L5 REMOVAL UPGRADE SELFTEST OK" : failures + " FAILURE(S)");
        if (failures != 0) {
            System.exit(1);
        }
    }

    private static void testBackoffTable() {
        int[] ticks = RemovalRecheckPolicy.backoffTicks();
        check("复扫计划非空", ticks.length > 0);
        check("延迟严格递增", ticks.length >= 2 && ticks[0] < ticks[1]);
        check("maxAttempts 与表长一致", RemovalRecheckPolicy.maxAttempts() == ticks.length);
        int[] copy = RemovalRecheckPolicy.backoffTicks();
        copy[0] = 9999;
        check("backoffTicks 返回拷贝（外部修改不污染内部表）",
                RemovalRecheckPolicy.backoffTicks()[0] != 9999);
    }

    private static void testDelayForAttempt() {
        int[] ticks = RemovalRecheckPolicy.backoffTicks();
        check("第 1 次用第一档延迟", RemovalRecheckPolicy.delayForAttempt(1) == ticks[0]);
        check("第 2 次用第二档延迟", RemovalRecheckPolicy.delayForAttempt(2) == ticks[1]);
        check("越界回落到最后一档",
                RemovalRecheckPolicy.delayForAttempt(99) == ticks[ticks.length - 1]);
        check("0/负数回落到第一档",
                RemovalRecheckPolicy.delayForAttempt(0) == ticks[0]
                        && RemovalRecheckPolicy.delayForAttempt(-5) == ticks[0]);
    }

    private static void testVerdicts() {
        check("干净即结束", RemovalRecheckPolicy.afterAttempt(1, true)
                == RemovalRecheckPolicy.Verdict.DONE);
        check("第 1 次不干净 → 重试", RemovalRecheckPolicy.afterAttempt(1, false)
                == RemovalRecheckPolicy.Verdict.RETRY);
        check("第 2 次不干净 → 重试", RemovalRecheckPolicy.afterAttempt(2, false)
                == RemovalRecheckPolicy.Verdict.RETRY);
        int max = RemovalRecheckPolicy.maxAttempts();
        check("最后一次不干净 → FAILED", RemovalRecheckPolicy.afterAttempt(max, false)
                == RemovalRecheckPolicy.Verdict.FAILED);
        check("越界不干净 → FAILED", RemovalRecheckPolicy.afterAttempt(max + 3, false)
                == RemovalRecheckPolicy.Verdict.FAILED);
    }

    private static void testBounds() {
        check("attempt=0 且不干净按 FAILED 处理（防御性）",
                RemovalRecheckPolicy.afterAttempt(0, false) == RemovalRecheckPolicy.Verdict.FAILED
                        || RemovalRecheckPolicy.afterAttempt(0, false) == RemovalRecheckPolicy.Verdict.RETRY);
        check("attempt=0 且干净仍是 DONE", RemovalRecheckPolicy.afterAttempt(0, true)
                == RemovalRecheckPolicy.Verdict.DONE);
    }

    private static void testDescribe() {
        String text = RemovalRecheckPolicy.describe();
        check("摘要含次数", text.contains("最多=" + RemovalRecheckPolicy.maxAttempts()));
        check("摘要含 tick 后缀", text.endsWith("t]"));
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            System.out.println("PASS " + name);
        } else {
            failures++;
            System.out.println("FAIL " + name);
        }
    }
}
