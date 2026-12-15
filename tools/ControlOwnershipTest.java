import cn.autoforged.star_sword_mod_1785589476.dispatch.NativeCmdClient;
import cn.autoforged.star_sword_mod_1785589476.helper.CtrlPlane;

import java.util.concurrent.atomic.AtomicInteger;

/** 1-3 控制表 pid 归属与快照监听器的离线回归。 */
public final class ControlOwnershipTest {

    private static int checks;
    private static int failures;

    private ControlOwnershipTest() {
    }

    public static void main(String[] args) {
        long self = ProcessHandle.current().pid();
        CtrlPlane.resetForTest();

        CtrlPlane.applySnapshotForTest(result(self));
        check("本进程 pid 的快照被识别为 own", CtrlPlane.hasOwnSnapshot());
        check("own 快照 mode 为 native", CtrlPlane.mode() == CtrlPlane.Mode.NATIVE);

        CtrlPlane.applySnapshotForTest(result(self + 1));
        check("非本进程 pid 的快照不被识别为 own", !CtrlPlane.hasOwnSnapshot());

        AtomicInteger calls = new AtomicInteger();
        CtrlPlane.addListener(snapshot -> calls.incrementAndGet());
        CtrlPlane.applySnapshotForTest(result(self));
        check("成功应用快照会通知监听器", calls.get() == 1);

        if (failures > 0) {
            System.out.println("CONTROL OWNERSHIP TEST FAIL (" + failures + "/" + checks + " checks failed)");
            System.exit(1);
        }
        System.out.println("CONTROL OWNERSHIP TEST OK (" + checks + " checks)");
    }

    private static NativeCmdClient.Result result(long pid) {
        String text = "seq=1\ncmd=ctrl.dump\nok=1\ncount=0\n"
                + "snapshot\t1\t" + pid + "\t1\t1700000000000\n"
                + "ctrl\tanti_disarm\tbool\t1\t1700000000000\tnative\n";
        return NativeCmdClient.parseResult(1L, text);
    }

    private static void check(String name, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("  ok   " + name);
        } else {
            failures++;
            System.out.println("  FAIL " + name);
        }
    }
}
