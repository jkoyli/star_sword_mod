import cn.autoforged.star_sword_mod_1785589476.helper.ExistenceLedger;

import java.util.UUID;

/**
 * {@link ExistenceLedger} 的离线自测（纯 JDK，不需要启动游戏）。
 *
 * <p>运行方式：
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/ExistenceLedger.java ^
 *   tools/ExistenceLedgerTest.java
 * java -cp build/tools-test ExistenceLedgerTest
 * </pre>
 *
 * <p>覆盖：登记/身份比较、同 UUID 换实例（告警 vs 已知替换）、expected 生命周期闸门、
 * 最后合法状态快照、恢复/缺失计数、合法离场记录清理。
 */
public final class ExistenceLedgerTest {

    private static int failures;

    private ExistenceLedgerTest() {
    }

    public static void main(String[] args) {
        testObserveCreatesExpectedEntry();
        testSameInstanceKeepsIdentity();
        testDifferentInstanceFlagsChangeOnce();
        testKnownReplacementDoesNotFlag();
        testExpectedGateTransitions();
        testLastValidAndRecoveryCounters();
        testSnapshot();
        testExpectedIdsAndDepartedCleanup();
        testForgetAndDescribe();

        System.out.println(failures == 0 ? "EXISTENCE LEDGER SELFTEST OK" : failures + " FAILURE(S)");
        if (failures != 0) {
            System.exit(1);
        }
    }

    private static void testObserveCreatesExpectedEntry() {
        ExistenceLedger ledger = new ExistenceLedger();
        UUID id = UUID.randomUUID();
        Object instance = new Object();
        ExistenceLedger.Entry entry = ledger.observe(id, instance, "minecraft:overworld",
                1.5, 64.0, -2.5, "STANDING", 100L);
        check("首次观测建登记", entry != null && ledger.size() == 1);
        check("默认 expected=true", ledger.isExpected(id));
        check("身份是传入实例", entry != null && entry.identity() == instance);
        check("维度/坐标/姿态记住", entry != null && entry.dimension().equals("minecraft:overworld")
                && entry.x() == 1.5 && entry.y() == 64.0 && entry.z() == -2.5
                && entry.pose().equals("STANDING"));
        check("lastSeenTick 更新", entry != null && entry.lastSeenTick() == 100L);
    }

    private static void testSameInstanceKeepsIdentity() {
        ExistenceLedger ledger = new ExistenceLedger();
        UUID id = UUID.randomUUID();
        Object instance = new Object();
        ledger.observe(id, instance, "minecraft:overworld", 0, 0, 0, "STANDING", 1L);
        ExistenceLedger.Entry entry = ledger.observe(id, instance, "minecraft:overworld", 1, 1, 1,
                "CROUCHING", 2L);
        check("同实例不算替换", entry != null && entry.replacements() == 0);
        check("同实例告警位不置", entry != null && !entry.instanceChanged());
        check("坐标被刷新", entry != null && entry.x() == 1 && entry.pose().equals("CROUCHING"));
        check("lastSeenTick 推进", entry != null && entry.lastSeenTick() == 2L);
    }

    private static void testDifferentInstanceFlagsChangeOnce() {
        ExistenceLedger ledger = new ExistenceLedger();
        UUID id = UUID.randomUUID();
        Object first = new Object();
        Object second = new Object();
        ledger.observe(id, first, "", 0, 0, 0, "", 1L);
        ExistenceLedger.Entry entry = ledger.observe(id, second, "", 0, 0, 0, "", 2L);
        check("同 UUID 换实例计数", entry != null && entry.replacements() == 1);
        check("换实例置告警位", entry != null && entry.instanceChanged());
        check("告警位只报一次", entry != null && entry.consumeInstanceChanged()
                && !entry.consumeInstanceChanged());
        check("身份已换成新实例", entry != null && entry.identity() == second);
    }

    private static void testKnownReplacementDoesNotFlag() {
        ExistenceLedger ledger = new ExistenceLedger();
        UUID id = UUID.randomUUID();
        Object first = new Object();
        Object second = new Object();
        ledger.observe(id, first, "", 0, 0, 0, "", 1L);
        ledger.markExpected(id, false, "logout");
        ledger.onReplaced(id, second, 5L);
        ExistenceLedger.Entry entry = ledger.get(id);
        check("已知替换不累计 replace", entry != null && entry.replacements() == 0);
        check("已知替换不置告警位", entry != null && !entry.instanceChanged());
        check("已知替换恢复 expected=true", entry != null && entry.expected() && ledger.isExpected(id));
        check("已知替换清离场理由", entry != null && entry.leaveReason().isEmpty());
    }

    private static void testExpectedGateTransitions() {
        ExistenceLedger ledger = new ExistenceLedger();
        UUID id = UUID.randomUUID();
        ledger.observe(id, new Object(), "", 0, 0, 0, "", 1L);
        ledger.markExpected(id, false, "logout");
        check("合法离场后 expected=false", !ledger.isExpected(id));
        check("离场理由记录", ledger.get(id) != null && "logout".equals(ledger.get(id).leaveReason()));
        ledger.markExpected(id, true, "");
        check("重新登录恢复 expected=true", ledger.isExpected(id));
        // 未登记又声明"不该存在"：不应建表（避免登出后表只增不减）
        UUID unknown = UUID.randomUUID();
        ledger.markExpected(unknown, false, "logout");
        check("未知 UUID 声明不该存在不建表", ledger.get(unknown) == null);
        // 未登记但声明"应该存在"：建表（供看门狗继续巡检）
        ledger.markExpected(unknown, true, "");
        check("未知 UUID 声明该存在会建表", ledger.isExpected(unknown));
    }

    private static void testLastValidAndRecoveryCounters() {
        ExistenceLedger ledger = new ExistenceLedger();
        UUID id = UUID.randomUUID();
        ledger.observe(id, new Object(), "", 0, 0, 0, "", 1L);
        ledger.markStructurallyValid(id, 7L);
        check("最后合法 tick 更新", ledger.get(id) != null && ledger.get(id).lastValidTick() == 7L);
        ledger.markRecovery(id, 9L);
        check("恢复计数", ledger.get(id) != null && ledger.get(id).recoveries() == 1);
        check("最后恢复 tick", ledger.get(id) != null && ledger.get(id).lastRecoveryTick() == 9L);
        ledger.markMissing(id);
        ledger.markMissing(id);
        check("缺失轮次计数", ledger.get(id) != null && ledger.get(id).lostRounds() == 2);
    }

    private static void testSnapshot() {
        ExistenceLedger ledger = new ExistenceLedger();
        UUID id = UUID.randomUUID();
        ledger.observe(id, new Object(), "minecraft:the_nether", 10, 20, 30, "FALL_FLYING", 3L);
        ledger.markStructurallyValid(id, 4L);
        ExistenceLedger.Snapshot snapshot = ledger.snapshot(id);
        check("快照非空", snapshot != null);
        check("快照维度/坐标/姿态", snapshot != null
                && snapshot.dimension().equals("minecraft:the_nether")
                && snapshot.x() == 10 && snapshot.y() == 20 && snapshot.z() == 30
                && snapshot.pose().equals("FALL_FLYING"));
        check("快照最后合法 tick", snapshot != null && snapshot.lastValidTick() == 4L);
        check("未知 UUID 快照为 null", ledger.snapshot(UUID.randomUUID()) == null);
    }

    private static void testExpectedIdsAndDepartedCleanup() {
        ExistenceLedger ledger = new ExistenceLedger();
        UUID stay = UUID.randomUUID();
        UUID gone = UUID.randomUUID();
        ledger.observe(stay, new Object(), "", 0, 0, 0, "", 10L);
        ledger.observe(gone, new Object(), "", 0, 0, 0, "", 10L);
        ledger.markExpected(gone, false, "logout");
        check("expectedIds 只含该存在的", ledger.expectedIds().size() == 1
                && ledger.expectedIds().get(0).equals(stay));
        // departedIds(olderThanTick)：返回"离场且最后观测 tick 早于阈值"的记录。
        check("离场记录按时间清理（阈值内不删）", ledger.departedIds(5L).isEmpty());
        check("离场记录按时间清理（超过阈值删）", ledger.departedIds(11L).size() == 1
                && ledger.departedIds(11L).get(0).equals(gone));
    }

    private static void testForgetAndDescribe() {
        ExistenceLedger ledger = new ExistenceLedger();
        UUID id = UUID.randomUUID();
        ledger.observe(id, new Object(), "", 0, 0, 0, "", 1L);
        check("describe 含登记数", ledger.describe().contains("登记=1"));
        ledger.forget(id);
        check("forget 后查不到", ledger.get(id) == null && ledger.size() == 0);
        ledger.observe(id, new Object(), "", 0, 0, 0, "", 1L);
        ledger.clear();
        check("clear 清空", ledger.size() == 0);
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
