import cn.autoforged.star_sword_mod_1785589476.guard.JvmtiLock;

/** P4-F1 47 槽判定层离线夹具。 */
public final class JvmtiLockTest {
    private static int checks;
    private static int failed;

    public static void main(String[] args) {
        check("slots=47", JvmtiLock.slots().size() == 47);
        check("slot.redefine", JvmtiLock.slots().contains("RedefineClasses"));
        check("slot.retransform", JvmtiLock.slots().contains("RetransformClasses"));
        check("slot.getbytecodes", JvmtiLock.slots().contains("GetBytecodes"));
        check("slot.setcallbacks", JvmtiLock.slots().contains("SetEventCallbacks"));

        JvmtiLock.resetForTest();
        check("self.class.exempt", JvmtiLock.isExempt(
                "cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks"));
        check("self.platform.exempt", JvmtiLock.isExempt("net.minecraft.client.Minecraft"));
        check("foreign.notExempt", !JvmtiLock.isExempt("com.example.foreign.Agent"));
        check("empty.notExempt", !JvmtiLock.isExempt(""));

        check("report.allows", JvmtiLock.check("RedefineClasses", "com.example.foreign.Agent",
                "report").action() == JvmtiLock.Action.RECORD);
        check("report.notDenied", !JvmtiLock.check("RedefineClasses",
                "com.example.foreign.Agent", "report").denied());
        check("error.denies", JvmtiLock.check("RedefineClasses",
                "com.example.foreign.Agent", "error").denied());
        check("silent.denies", JvmtiLock.check("RetransformClasses",
                "com.example.foreign.Agent", "silent").denied());
        check("off.allows", JvmtiLock.check("RetransformClasses",
                "com.example.foreign.Agent", "off").action() == JvmtiLock.Action.ALLOW);
        check("self.allows", JvmtiLock.check("GetBytecodes",
                "cn.autoforged.star_sword_mod_1785589476.guard.JvmtiLock", "error")
                .action() == JvmtiLock.Action.ALLOW);
        check("unknown.slot.failopen", JvmtiLock.check("NoSuchSlot",
                "com.example.foreign.Agent", "error").action() == JvmtiLock.Action.ALLOW);
        check("status", JvmtiLock.describe().contains("slots=47"));

        System.out.println((failed == 0 ? "JVMTI LOCK TEST OK" : "JVMTI LOCK TEST FAILED")
                + " (" + checks + " checks, " + failed + " failed)");
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (!ok) {
            failed++;
        }
    }
}
