import cn.autoforged.star_sword_mod_1785589476.agent.ReclaimUnlock;
import cn.autoforged.star_sword_mod_1785589476.agent.ReclaimUnlock.State;

import java.util.ArrayList;
import java.util.List;

/**
 * {@link ReclaimUnlock} 的纯 JDK 离线回归（门一：隐藏解锁状态机）。
 *
 * <p>覆盖：序列错误不推进、确认不足不推进、重复来源不推进、跨重启失效、
 * 解锁后不被重复触发、日志不泄露全称/不提供帮助文本。
 */
public final class ReclaimUnlockTest {

    private static int checks;
    private static int failures;

    private ReclaimUnlockTest() {
    }

    public static void main(String[] args) {
        testInitialState();
        testSwitchStartsCounting();
        testSingleConfirmationDoesNotAdvance();
        testDuplicateConfirmationDoesNotAdvance();
        testTwoDistinctConfirmationsCompleteOneSwitch();
        testSequenceErrorResets();
        testThreeSwitchesUnlock();
        testHeartbeatRounds();
        testUnlockedIsTerminal();
        testConfirmWithoutSwitch();
        testAbortReturnsToLocked();
        testCrossRestartLosesState();
        testReset();
        testLogsDoNotLeakFullName();

        System.out.println("--- " + checks + " checks, " + failures + " failure(s) ---");
        System.out.println(failures == 0 ? "RECLAIM UNLOCK TEST OK" : "RECLAIM UNLOCK TEST FAILED");
        if (failures != 0) {
            System.exit(1);
        }
    }

    private static void testInitialState() {
        ReclaimUnlock unlock = new ReclaimUnlock();
        eq("初始未解锁", State.LOCKED, unlock.state());
        check("初始 unlocked=false", !unlock.unlocked());
        eq("初始完成切换数=0", 0, unlock.completedSwitches());
        eq("初始无待确认", 0, unlock.pendingConfirmations());
        check("状态行不提供帮助", !unlock.describe().contains("使用方法"));
    }

    private static void testSwitchStartsCounting() {
        ReclaimUnlock unlock = new ReclaimUnlock();
        check("第 1 次切换开启待确认", unlock.noteSwitch(1_000L, "cmd:a"));
        eq("状态变为 COUNTING", State.COUNTING, unlock.state());
        eq("完成切换数仍为 0", 0, unlock.completedSwitches());
        eq("待确认 0", 0, unlock.pendingConfirmations());
    }

    private static void testSingleConfirmationDoesNotAdvance() {
        ReclaimUnlock unlock = new ReclaimUnlock();
        unlock.noteSwitch(1_000L, "cmd:a");
        check("一个确认不解锁", !unlock.confirm(1_001L, "entry:a"));
        eq("完成切换数仍 0", 0, unlock.completedSwitches());
        eq("待确认 1", 1, unlock.pendingConfirmations());
        eq("状态仍 COUNTING", State.COUNTING, unlock.state());
    }

    private static void testDuplicateConfirmationDoesNotAdvance() {
        ReclaimUnlock unlock = new ReclaimUnlock();
        unlock.noteSwitch(1_000L, "cmd:a");
        unlock.confirm(1_001L, "entry:a");
        check("同一来源重复确认不算第二票", !unlock.confirm(1_002L, "entry:a"));
        eq("待确认仍是 1", 1, unlock.pendingConfirmations());
        eq("完成切换数仍 0", 0, unlock.completedSwitches());
        check("原因记录为重复来源", unlock.lastReason().contains("duplicate"));
    }

    private static void testTwoDistinctConfirmationsCompleteOneSwitch() {
        ReclaimUnlock unlock = new ReclaimUnlock();
        unlock.noteSwitch(1_000L, "cmd:a");
        unlock.confirm(1_001L, "entry:a");
        check("第二个不同确认完成本次切换", !unlock.confirm(1_002L, "heartbeat:7"));
        eq("完成切换数=1", 1, unlock.completedSwitches());
        eq("完成一次后待确认清空", 0, unlock.pendingConfirmations());
        eq("还没到 3 次，状态 COUNTING", State.COUNTING, unlock.state());
    }

    private static void testSequenceErrorResets() {
        ReclaimUnlock unlock = new ReclaimUnlock();
        unlock.noteSwitch(1_000L, "cmd:a");
        unlock.confirm(1_001L, "entry:a"); // 只有 1 票
        check("未凑齐确认就再次切换：忽略并回退", !unlock.noteSwitch(1_002L, "cmd:a"));
        eq("序列错误后回未解锁", State.LOCKED, unlock.state());
        eq("序列错误后计数清零", 0, unlock.completedSwitches());
        eq("序列错误原因", "switch-without-confirmation", unlock.lastReason());
        eq("总切换次数仍被记录", 2, unlock.totalSwitches());
    }

    private static void testThreeSwitchesUnlock() {
        ReclaimUnlock unlock = new ReclaimUnlock();
        check("第 1 次切换", unlock.noteSwitch(1_000L, "cmd:a"));
        unlock.confirm(1_001L, "entry:a");
        unlock.confirm(1_002L, "entry:b");
        check("第 2 次切换", unlock.noteSwitch(1_010L, "cmd:a"));
        unlock.confirm(1_011L, "entry:a");
        unlock.confirm(1_012L, "entry:b");
        eq("两次后仍 COUNTING", State.COUNTING, unlock.state());
        eq("完成 2/3", 2, unlock.completedSwitches());
        check("第 3 次切换", unlock.noteSwitch(1_020L, "cmd:a"));
        unlock.confirm(1_021L, "entry:a");
        check("第 3 次切换的第二个确认触发解锁",
                unlock.confirm(1_022L, "entry:b"));
        eq("状态 UNLOCKED", State.UNLOCKED, unlock.state());
        check("unlocked=true", unlock.unlocked());
        eq("完成 3/3", 3, unlock.completedSwitches());
    }

    private static void testHeartbeatRounds() {
        ReclaimUnlock unlock = new ReclaimUnlock();
        unlock.noteSwitch(1_000L, "cmd:a");
        unlock.confirmHeartbeat(1_001L, 10L);
        check("同一轮心跳重复确认不算", !unlock.confirmHeartbeat(1_002L, 10L));
        eq("同一轮只算一票", 1, unlock.pendingConfirmations());
        check("不同轮心跳完成本次切换", !unlock.confirmHeartbeat(1_003L, 11L));
        eq("完成切换数=1", 1, unlock.completedSwitches());
    }

    private static void testUnlockedIsTerminal() {
        ReclaimUnlock unlock = unlockedInstance();
        eq("前置：已解锁", State.UNLOCKED, unlock.state());
        check("解锁后再切换被忽略", !unlock.noteSwitch(2_000L, "cmd:a"));
        eq("解锁后状态不变", State.UNLOCKED, unlock.state());
        check("解锁后再确认被忽略", !unlock.confirm(2_001L, "entry:z"));
        eq("解锁后待确认仍 0", 0, unlock.pendingConfirmations());
        eq("解锁后原因", "already-unlocked", unlock.lastReason());
    }

    private static void testConfirmWithoutSwitch() {
        ReclaimUnlock unlock = new ReclaimUnlock();
        check("没有切换就确认 → 忽略", !unlock.confirm(1_000L, "entry:a"));
        eq("状态仍 LOCKED", State.LOCKED, unlock.state());
        eq("原因", "confirm-without-switch", unlock.lastReason());
        eq("总切换次数 0", 0, unlock.totalSwitches());
    }

    private static void testAbortReturnsToLocked() {
        ReclaimUnlock unlock = new ReclaimUnlock();
        unlock.noteSwitch(1_000L, "cmd:a");
        unlock.confirm(1_001L, "entry:a");
        check("中断返回 true", unlock.abort("player-offline"));
        eq("中断后 LOCKED", State.LOCKED, unlock.state());
        eq("中断后计数清零", 0, unlock.completedSwitches());
        eq("中断原因", "player-offline", unlock.lastReason());
        check("已锁定再中断返回 false", !unlock.abort("again"));
    }

    private static void testCrossRestartLosesState() {
        ReclaimUnlock first = unlockedInstance();
        check("重启前已解锁", first.unlocked());
        ReclaimUnlock second = new ReclaimUnlock();
        check("新实例（跨重启）回到未解锁", !second.unlocked());
        eq("新实例状态 LOCKED", State.LOCKED, second.state());
        eq("新实例完成切换数 0", 0, second.completedSwitches());
    }

    private static void testReset() {
        ReclaimUnlock unlock = new ReclaimUnlock();
        unlock.noteSwitch(1_000L, "cmd:a");
        unlock.reset();
        eq("reset 后 LOCKED", State.LOCKED, unlock.state());
        eq("reset 后计数 0", 0, unlock.completedSwitches());
        eq("reset 后总切换数 0", 0, unlock.totalSwitches());
    }

    private static void testLogsDoNotLeakFullName() {
        List<String> logs = new ArrayList<>();
        ReclaimUnlock unlock = new ReclaimUnlock(logs::add);
        unlock.noteSwitch(1_000L, "cmd:a");
        unlock.confirm(1_001L, "entry:a");
        unlock.confirm(1_002L, "entry:b");
        unlock.abort("x");
        check("产生了日志", !logs.isEmpty());
        boolean leaks = false;
        for (String line : logs) {
            if (line.contains("L3") || line.toLowerCase().contains("help")
                    || line.contains("帮助") || line.contains("用法")) {
                leaks = true;
            }
        }
        check("日志不出现该层全称/帮助文本：" + logs, !leaks);
        check("日志有稳定前缀 reclaim.unlock", logs.get(0).startsWith("reclaim.unlock "));
    }

    private static ReclaimUnlock unlockedInstance() {
        ReclaimUnlock unlock = new ReclaimUnlock();
        for (int round = 0; round < 3; round++) {
            unlock.noteSwitch(1_000L + round * 10L, "cmd:a");
            unlock.confirm(1_001L + round * 10L, "entry:a");
            unlock.confirm(1_002L + round * 10L, "entry:b");
        }
        return unlock;
    }

    // ---------------------------------------------------------------- helpers

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
    }

    private static void eq(String name, Object expected, Object actual) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        check(name + "（期望=" + expected + " 实际=" + actual + "）", ok);
    }
}
