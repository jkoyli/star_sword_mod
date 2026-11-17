import cn.autoforged.star_sword_mod_1785589476.helper.LightningKind;
import cn.autoforged.star_sword_mod_1785589476.helper.LightningTint;

/**
 * {@link LightningTint} 的离线断言：标记窗口 + 类型区分的语义。
 *
 * <p>编译与运行：
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/LightningKind.java ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/LightningTint.java ^
 *   tools/LightningTintTest.java
 * java -cp build/tools-test LightningTintTest
 * </pre>
 */
public final class LightningTintTest {

    private static int failures;

    public static void main(String[] args) throws Exception {
        unmarkedIsVanilla();
        markedIsColored();
        kindIsPreserved();
        bulkMarking();
        expireWindow();
        packetBounds();
        kindWireFormat();
        report();
    }

    private static void unmarkedIsVanilla() {
        LightningTint.clear();
        check("未标记的实体不算本模组闪电", !LightningTint.isMarked(1));
        check("未标记的实体没有类型", LightningTint.kindOf(1) == null);
        check("不存在的 id 查询不抛异常", LightningTint.kindOf(Integer.MAX_VALUE) == null);
    }

    private static void markedIsColored() {
        LightningTint.clear();
        LightningTint.mark(new int[]{42}, LightningKind.RAY);
        check("被标记的实体算本模组闪电", LightningTint.isMarked(42));
        check("没有误伤相邻 id", !LightningTint.isMarked(43));
    }

    private static void kindIsPreserved() {
        LightningTint.clear();
        LightningTint.mark(new int[]{1}, LightningKind.RAY);
        LightningTint.mark(new int[]{2}, LightningKind.PROJECTILE);
        LightningTint.mark(new int[]{3}, LightningKind.AREA);
        check("左键闪电记得自己是 RAY", LightningTint.kindOf(1) == LightningKind.RAY);
        check("投射物闪电记得自己是 PROJECTILE", LightningTint.kindOf(2) == LightningKind.PROJECTILE);
        check("范围闪电记得自己是 AREA", LightningTint.kindOf(3) == LightningKind.AREA);
    }

    private static void bulkMarking() {
        LightningTint.clear();
        int[] ids = new int[121];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = 1000 + i;
        }
        LightningTint.mark(ids, LightningKind.AREA);
        check("一次范围清场的 121 道全部标记成功", LightningTint.size() == 121);
        boolean all = true;
        for (int id : ids) {
            all &= LightningTint.kindOf(id) == LightningKind.AREA;
        }
        check("121 道里每一道都能查到且类型一致", all);
        LightningTint.clear();
        check("clear 之后全部失效", LightningTint.kindOf(1000) == null);
    }

    /**
     * 标记必须会过期：否则实体 id 被复用之后，某个**别的来源**的闪电会意外变成彩色。
     * 窗口是 1.5s，这里等到 1.8s 再查。
     */
    private static void expireWindow() throws Exception {
        LightningTint.clear();
        LightningTint.mark(new int[]{7}, LightningKind.PROJECTILE);
        check("刚标记时有效", LightningTint.isMarked(7));
        Thread.sleep(1800L);
        check("窗口外自动失效（实体 id 复用不会染色）", !LightningTint.isMarked(7));
        check("窗口外也查不到类型", LightningTint.kindOf(7) == null);
    }

    private static void packetBounds() {
        check("客户端接受的上限是 4096", LightningTint.MAX_IDS_PER_PACKET == 4096);
        LightningTint.clear();
        LightningTint.mark(new int[0], LightningKind.AREA);
        check("空标记数组不产生任何条目", LightningTint.size() == 0);
        LightningTint.mark(null, LightningKind.AREA);
        check("null 标记数组不抛异常", LightningTint.size() == 0);
        LightningTint.mark(new int[]{9}, null);
        check("类型为 null 时整批忽略（宁可不染色也不猜）", LightningTint.size() == 0);
    }

    /** 网络用序号必须稳定且可逆：老客户端按老序号解码。 */
    private static void kindWireFormat() {
        check("RAY 序号稳定", LightningKind.RAY.id == 0);
        check("PROJECTILE 序号稳定", LightningKind.PROJECTILE.id == 1);
        check("AREA 序号稳定", LightningKind.AREA.id == 2);
        boolean roundTrip = true;
        for (LightningKind kind : LightningKind.values()) {
            roundTrip &= LightningKind.byId(kind.id) == kind;
        }
        check("序号 <-> 类型 可逆", roundTrip);
        check("未知序号返回 null", LightningKind.byId(99) == null);
    }

    private static void check(String what, boolean ok) {
        if (ok) {
            System.out.println("  ok   " + what);
        } else {
            failures++;
            System.out.println("  FAIL " + what);
        }
    }

    private static void report() {
        if (failures == 0) {
            System.out.println("LightningTintTest: ALL PASS");
            return;
        }
        System.out.println("LightningTintTest: " + failures + " FAILED");
        System.exit(1);
    }
}
