import cn.autoforged.star_sword_mod_1785589476.client.HotkeyCheckpoints;
import cn.autoforged.star_sword_mod_1785589476.client.TrapScreenRegistry;
import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapJudge;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;

/**
 * P1/P2 纯 JDK 离线验收：判据矩阵、重复率、TTL、默认档、closeall、5 检查点。
 * 不加载 Minecraft。
 *
 * javac -encoding UTF-8 -proc:none -d build/p1-test -cp "build/p1-check;build/classes/java/main" tools/TrapGuardTest.java
 * java -cp "build/p1-test;build/p1-check;build/classes/java/main" TrapGuardTest
 */
public final class TrapGuardTest {
    private static int checks;
    private static int failed;

    public static void main(String[] args) {
        // 快速命中：DeathScreen + hp>0，不看 children/ESC/pause。
        check("quick.hit", DeathTrapJudge.quickHit(true, 20.0F));
        check("quick.zero", !DeathTrapJudge.quickHit(true, 0.0F));
        check("quick.nan", !DeathTrapJudge.quickHit(true, Float.NaN));

        // 行为判据：三项中 ≥2。
        check("behavior.two", DeathTrapJudge.behaviorLike(true, false, true, 0));
        check("behavior.none", !DeathTrapJudge.behaviorLike(true, true, true, 2));
        check("behavior.notScreen", !DeathTrapJudge.behaviorLike(false, false, false, 0));
        check("behavior.one", !DeathTrapJudge.behaviorLike(true, false, true, 3));

        // 行为 + 重复率才 trap。
        DeathTrapJudge.Facts base = facts(false, "x.Y", true, false, true, 0, 20F, 3,
                false, false);
        check("judge.behaviorRepeat", DeathTrapJudge.judge(base).trap());
        check("judge.behaviorNoRepeat", !DeathTrapJudge.judge(facts(false, "x.Y", true,
                false, true, 0, 20F, 2, false, false)).trap());
        check("judge.quick", DeathTrapJudge.judge(facts(true, "x.Death", true,
                false, true, 0, 5F, 0, false, false)).trap());
        check("judge.quick.dead", !DeathTrapJudge.judge(facts(true, "x.Death", true,
                false, true, 0, 0F, 0, false, false)).trap());
        check("judge.hpNaN", "hp-invalid".equals(DeathTrapJudge.judge(facts(true,
                "x.Death", true, false, true, 0, Float.NaN, 9, false, false)).reason()));
        check("judge.title", !DeathTrapJudge.judge(facts(false, "net.minecraft.client.gui.screens.TitleScreen",
                true, false, false, 0, 20F, 9, false, false)).trap());
        check("judge.selfScreen", !DeathTrapJudge.judge(facts(false,
                "cn.autoforged.star_sword_mod_1785589476.client.gui.CommandPanelScreen",
                true, false, false, 0, 20F, 9, true, false)).trap());
        check("judge.essential", !DeathTrapJudge.judge(facts(false,
                "net.minecraft.client.gui.screens.inventory.InventoryScreen",
                true, false, true, 0, 20F, 9, false, true)).trap());

        // 重复率：60 tick 窗口内 3 次；窗口外重新计数。
        TrapScreenRegistry.reset();
        check("repeat.1", TrapScreenRegistry.hits("x.Repeat", 10) == 0);
        DeathTrapJudge.Verdict block = new DeathTrapJudge.Verdict(true, false, true, "behavior-repeat");
        TrapScreenRegistry.record("x.Repeat", 10, 20F, block);
        check("repeat.after1", TrapScreenRegistry.hits("x.Repeat", 10) == 1);
        TrapScreenRegistry.record("x.Repeat", 20, 20F, block);
        TrapScreenRegistry.record("x.Repeat", 30, 20F, block);
        check("repeat.3", TrapScreenRegistry.hits("x.Repeat", 30) == 3);
        check("ttl.inside", TrapScreenRegistry.isTrap("x.Repeat", 629));
        TrapScreenRegistry.sweep(631);
        check("ttl.expired", !TrapScreenRegistry.isTrap("x.Repeat", 631));
        TrapScreenRegistry.reset();
        TrapScreenRegistry.record("x.Repeat", 10, 20F, block);
        check("repeat.windowReset", TrapScreenRegistry.hits("x.Repeat", 200) == 0);

        // 默认档 & closeall。
        check("default.coexist", "coexist".equals(PolicyCatalog.DEFAULT_MODE));
        check("default.tier", "1".equals(PolicyCatalog.get("pluginguard.tier").defaultValue()));
        check("default.learn", "auto".equals(PolicyCatalog.get("learn").defaultValue()));
        check("default.closeall", "off".equals(PolicyCatalog.get("deathtrap.closeall").defaultValue()));
        check("default.panic", "on".equals(PolicyCatalog.get("deathtrap.panic").defaultValue()));
        check("default.threadguard", "off".equals(PolicyCatalog.get("threadguard").defaultValue()));
        check("defaults.assert", PolicyCatalog.assertDefaults().isEmpty());
        check("catalog.size", PolicyCatalog.switches().size() >= 24);
        for (String mode : PolicyCatalog.MODES) {
            check("mode.closeall.notMapped." + mode,
                    "off".equals(PolicyCatalog.modeMap(mode).get("deathtrap.closeall")));
            check("mode.tier.notMapped." + mode,
                    "1".equals(PolicyCatalog.modeMap(mode).get("pluginguard.tier")));
        }

        // 5 检查点：顺序缺失可定位。
        HotkeyCheckpoints.reset();
        check("hotkey.dead", !HotkeyCheckpoints.alive());
        HotkeyCheckpoints.mark(HotkeyCheckpoints.PROC);
        check("hotkey.missing.detect", HotkeyCheckpoints.firstMissing().startsWith("hotkey.detect"));
        HotkeyCheckpoints.mark(HotkeyCheckpoints.DETECT);
        HotkeyCheckpoints.mark(HotkeyCheckpoints.WRITE);
        HotkeyCheckpoints.mark(HotkeyCheckpoints.CONSUME);
        HotkeyCheckpoints.mark(HotkeyCheckpoints.PANIC);
        check("hotkey.alive", HotkeyCheckpoints.alive());
        check("hotkey.status", HotkeyCheckpoints.describe().contains("hotkey=alive"));
        check("hotkey.table", HotkeyCheckpoints.troubleshootingTable().contains("hotkey.write"));

        System.out.println((failed == 0 ? "TRAP GUARD TEST OK" : "TRAP GUARD TEST FAILED")
                + " (" + checks + " checks, " + failed + " failed)");
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static DeathTrapJudge.Facts facts(boolean death, String name, boolean screen,
                                              boolean pause, boolean esc, int children,
                                              float hp, int repeat, boolean self,
                                              boolean essential) {
        return new DeathTrapJudge.Facts(death, name, screen, pause, esc, children, hp,
                repeat, self, essential);
    }

    private static void check(String name, boolean ok) {
        checks++;
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (!ok) {
            failed++;
        }
    }
}
