import cn.autoforged.star_sword_mod_1785589476.helper.ProtectedEntityShield;

import java.util.List;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * {@link ProtectedEntityShield} 的离线自测（纯 JDK，不需要启动游戏）。
 *
 * <p>运行方式：
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/ProtectedEntityShield.java ^
 *   tools/ProtectedEntityShieldTest.java
 * java -cp build/tools-test ProtectedEntityShieldTest
 * </pre>
 *
 * <p>覆盖：空快照不拦、受保护实体被剔除、全被剔除→丢包、无变化→原包不动、
 * 合法移除放行（登出/换维度/重生）、快照整体替换（旧 id 立即失效）、击杀包判定、
 * 未受保护实体不受影响（不误伤普通实体/其它玩家）。
 */
public final class ProtectedEntityShieldTest {

    private static int failures;

    private ProtectedEntityShieldTest() {
    }

    public static void main(String[] args) {
        testEmptySnapshotPassesEverything();
        testRemoveOneProtected();
        testRemoveAllProtectedDropsPacket();
        testNoChangeKeepsOriginalArray();
        testLegitimateRemovalPasses();
        testSnapshotReplaceInvalidatesOldIds();
        testKillDecision();
        testUnprotectedEntityUntouched();

        System.out.println(failures == 0 ? "SHIELD SELFTEST OK" : failures + " FAILURE(S)");
        if (failures != 0) {
            System.exit(1);
        }
    }

    // ---------------------------------------------------------------- 用例

    private static void testEmptySnapshotPassesEverything() {
        ProtectedEntityShield shield = new ProtectedEntityShield();
        ProtectedEntityShield.Filtered f = shield.filterRemoveIds(new int[]{1, 2, 3}, null);
        check("空快照：不拦截", !f.changed && f.blocked == 0);
        check("空快照：原数组保持不变", f.ids.length == 3 && f.ids[0] == 1 && f.ids[2] == 3);
    }

    private static void testRemoveOneProtected() {
        ProtectedEntityShield shield = shieldOf(7);
        ProtectedEntityShield.Filtered f = shield.filterRemoveIds(new int[]{7, 8, 9}, null);
        check("受保护id被剔除", f.changed && f.blocked == 1);
        check("其它 id 保留且顺序不变", f.ids.length == 2 && f.ids[0] == 8 && f.ids[1] == 9);
    }

    private static void testRemoveAllProtectedDropsPacket() {
        ProtectedEntityShield shield = shieldOf(7);
        ProtectedEntityShield.Filtered f = shield.filterRemoveIds(new int[]{7}, null);
        check("全被剔除 → 空结果（调用方据此丢包）", f.changed && f.isEmpty());
        check("blocked 计数正确", f.blocked == 1);
    }

    private static void testNoChangeKeepsOriginalArray() {
        ProtectedEntityShield shield = shieldOf(7);
        int[] ids = {1, 2, 3};
        ProtectedEntityShield.Filtered f = shield.filterRemoveIds(ids, null);
        check("无变化返回原数组引用（不重建包）", !f.changed && f.ids == ids);
    }

    private static void testLegitimateRemovalPasses() {
        ProtectedEntityShield shield = shieldOf(7);
        Set<Integer> legitimate = Set.of(7);
        IntPredicate isLegit = legitimate::contains;
        ProtectedEntityShield.Filtered f = shield.filterRemoveIds(new int[]{7}, isLegit);
        check("合法移除（登出/换维度/重生）放行，不丢包", !f.changed && f.blocked == 0);
        check("合法移除后 id 仍在", f.ids.length == 1 && f.ids[0] == 7);
    }

    private static void testSnapshotReplaceInvalidatesOldIds() {
        ProtectedEntityShield shield = shieldOf(7);
        shield.refresh(List.of(8));
        check("快照替换后旧 id 不再受保护", !shield.isProtectedAlive(7));
        check("快照替换后新 id 受保护", shield.isProtectedAlive(8));
        check("快照大小跟随替换", shield.snapshotSize() == 1);
        shield.clear();
        check("clear 后快照为空", shield.snapshotSize() == 0);
    }

    private static void testKillDecision() {
        ProtectedEntityShield shield = shieldOf(7);
        check("受保护目标击杀包应拦", shield.shouldBlock(7, null));
        check("合法死亡不拦", !shield.shouldBlock(7, id -> id == 7));
        check("未受保护目标击杀包不拦", !shield.shouldBlock(8, null));
    }

    private static void testUnprotectedEntityUntouched() {
        ProtectedEntityShield shield = shieldOf(7);
        IntPredicate never = id -> false;
        ProtectedEntityShield.Filtered f = shield.filterRemoveIds(new int[]{100, 200}, never);
        check("普通实体/其它玩家不受影响（不误伤）", !f.changed && f.ids.length == 2);
    }

    // ---------------------------------------------------------------- 工具

    private static ProtectedEntityShield shieldOf(int... ids) {
        ProtectedEntityShield shield = new ProtectedEntityShield();
        java.util.List<Integer> list = new java.util.ArrayList<>();
        for (int id : ids) {
            list.add(id);
        }
        shield.refresh(list);
        return shield;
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
