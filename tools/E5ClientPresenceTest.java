import cn.autoforged.star_sword_mod_1785589476.client.LocalPlayerPresenceLogic;
import cn.autoforged.star_sword_mod_1785589476.client.RemovalPacketFilter;

/**
 * E5 客户端兜底纯逻辑离线自测（纯 JDK，不需要启动游戏）。
 *
 * <p>运行方式：
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   src/main/java/.../client/RemovalPacketFilter.java ^
 *   src/main/java/.../client/LocalPlayerPresenceLogic.java ^
 *   tools/E5ClientPresenceTest.java
 * java -cp build/tools-test E5ClientPresenceTest
 * </pre>
 *
 * <p>覆盖：移除包过滤（本地玩家/受保护玩家被剔除、其余保留、全拦截→丢包、无变化→原数组）、
 * 本地玩家存在性决策（不受保护/断线/结构正常→不动作；被移除/被替换→挂回；有快照→挂回+回写）。
 */
public final class E5ClientPresenceTest {

    private static int failures;

    private E5ClientPresenceTest() {
    }

    public static void main(String[] args) {
        testFilterNoChange();
        testFilterLocalPlayer();
        testFilterProtectedOthers();
        testFilterAllBlocked();
        testFilterEmpty();
        testDecideGates();
        testDecideAbnormal();
        testDecideSnapshot();

        System.out.println(failures == 0 ? "E5 CLIENT PRESENCE SELFTEST OK" : failures + " FAILURE(S)");
        if (failures != 0) {
            System.exit(1);
        }
    }

    // ---------------------------------------------------------------- 包过滤

    private static void testFilterNoChange() {
        int[] ids = {1, 2, 3};
        RemovalPacketFilter.Result r = RemovalPacketFilter.filter(ids, id -> false);
        check("无拦截：changed=false", !r.changed());
        check("无拦截：返回原数组引用", r.kept() == ids && r.kept().length == 3);
    }

    private static void testFilterLocalPlayer() {
        RemovalPacketFilter.Result r = RemovalPacketFilter.filter(new int[]{7, 8, 9}, id -> id == 8);
        check("本地玩家被剔除", r.changed() && r.blockedCount() == 1);
        check("其余 id 保留且顺序不变", r.kept().length == 2 && r.kept()[0] == 7 && r.kept()[1] == 9);
        check("未空（部分拦截）", !r.emptyAfterFilter());
    }

    private static void testFilterProtectedOthers() {
        // 7=本地玩家、9=另一个受保护玩家、8=普通实体
        java.util.Set<Integer> blocked = java.util.Set.of(7, 9);
        RemovalPacketFilter.Result r = RemovalPacketFilter.filter(new int[]{7, 8, 9},
                blocked::contains);
        check("多命中：拦截计数", r.blockedCount() == 2);
        check("多命中：只保留普通实体", r.kept().length == 1 && r.kept()[0] == 8);
    }

    private static void testFilterAllBlocked() {
        RemovalPacketFilter.Result r = RemovalPacketFilter.filter(new int[]{5}, id -> true);
        check("全拦截：changed=true", r.changed());
        check("全拦截：空结果（调用方丢包）", r.emptyAfterFilter() && r.kept().length == 0);
    }

    private static void testFilterEmpty() {
        check("空输入：null 安全", !RemovalPacketFilter.filter(null, id -> true).changed());
        check("空输入：零长安全", !RemovalPacketFilter.filter(new int[0], id -> true).changed());
    }

    // ---------------------------------------------------------------- 存在性决策

    private static void testDecideGates() {
        check("不受保护：不动作", decide(false, true, true, false, false, true)
                == LocalPlayerPresenceLogic.Action.NONE);
        check("断线：不动作", decide(true, false, false, false, false, true)
                == LocalPlayerPresenceLogic.Action.NONE);
        check("结构正常：不动作", decide(true, true, true, false, false, true)
                == LocalPlayerPresenceLogic.Action.NONE);
    }

    private static void testDecideAbnormal() {
        check("不在世界里：挂回（无快照）", decide(true, true, false, false, false, false)
                == LocalPlayerPresenceLogic.Action.READD);
        check("被标 removed：挂回（无快照）", decide(true, true, true, true, false, false)
                == LocalPlayerPresenceLogic.Action.READD);
        check("被替换实例：挂回（无快照）", decide(true, true, true, false, true, false)
                == LocalPlayerPresenceLogic.Action.READD);
    }

    private static void testDecideSnapshot() {
        check("不在世界里 + 有快照：挂回并回写",
                decide(true, true, false, false, false, true)
                        == LocalPlayerPresenceLogic.Action.READD_AND_RESTORE);
        check("被标记 removed + 有快照：挂回并回写",
                decide(true, true, true, true, false, true)
                        == LocalPlayerPresenceLogic.Action.READD_AND_RESTORE);
    }

    // ---------------------------------------------------------------- 工具

    private static LocalPlayerPresenceLogic.Action decide(boolean protectedPlayer, boolean connected,
                                                          boolean inLevel, boolean removed,
                                                          boolean replaced, boolean hasSnapshot) {
        return LocalPlayerPresenceLogic.decide(new LocalPlayerPresenceLogic.State(
                protectedPlayer, connected, inLevel, removed, replaced, hasSnapshot));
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
