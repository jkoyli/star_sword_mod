import java.util.List;

/**
 * P5 黏性夹具验收（离线，纯 JDK）。
 *
 * <pre>
 * javac -encoding UTF-8 -d build\tools-test tools\BootTimingFixture.java tools\StickyFixtureTest.java
 * java -cp build\tools-test StickyFixtureTest
 * </pre>
 *
 * <p>断言 T1–T5：
 * <ol>
 *   <li>T1 链尾 + neutralize：5 次 FreshLoader reload 后最终字节仍是打空版，状态
 *       NEUTRALIZED；</li>
 *   <li>T2 不在链尾：reload 后我方补丁被顶掉，状态 CONTESTED，且绝不显示
 *       NEUTRALIZED；</li>
 *   <li>T3 attachguard=block：拒绝晚到 env 后，T2 场景恢复 NEUTRALIZED（同时
 *       证明 block 不会追溯移除已附加 env，不伪造恢复）；</li>
 *   <li>T4 关 CFLH：状态 UNAVAILABLE，reload 只能拿到 original；</li>
 *   <li>T5 夹具 hollow 我方类：report 只记录 {@code selfguard.tampered} 不改字节，
 *       restore 把 standard 字节顶回。</li>
 * </ol>
 *
 * <p>控制台标签用 ASCII，避免 Windows 代码页把中文标签显示成乱码；判定逻辑与
 * 中文任务书一一对应。
 */
public final class StickyFixtureTest {

    private static final String PLUGIN_A = "com.opponent.PluginA";
    private static final String PLUGIN_B = "com.opponent.PluginB";
    private static final String SELF_HEAL =
            "cn.autoforged.star_sword_mod_1785589476.selfheal.SelfHeal";
    private static final String OWN_CLASS =
            "cn.autoforged.star_sword_mod_1785589476.selfguard.SelfGuard";

    private static final BootTimingFixture.GuardState OFF =
            BootTimingFixture.GuardState.OFF;
    private static final BootTimingFixture.GuardState NEUTRALIZED =
            BootTimingFixture.GuardState.NEUTRALIZED;
    private static final BootTimingFixture.GuardState CONTESTED =
            BootTimingFixture.GuardState.CONTESTED;
    private static final BootTimingFixture.GuardState UNAVAILABLE =
            BootTimingFixture.GuardState.UNAVAILABLE;
    private static final BootTimingFixture.World.SelfGuard.Mode REPORT =
            BootTimingFixture.World.SelfGuard.Mode.REPORT;
    private static final BootTimingFixture.World.SelfGuard.Mode RESTORE =
            BootTimingFixture.World.SelfGuard.Mode.RESTORE;

    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        System.out.println("StickyFixtureTest: P5 offline model (chain tail / neutralize / attachguard / CFLH / selfguard)");
        testT1();
        testT2();
        testT3();
        testT4();
        testT5();
        finish();
    }

    // ------------------------------------------------------------------
    // T1: chain tail + neutralize, 5 FreshLoader reloads stay hollow
    // ------------------------------------------------------------------
    private static void testT1() {
        System.out.println();
        System.out.println("T1 chain tail + neutralize: 5 FreshLoader reloads stay hollow");
        var world = stickyWorld("T1");
        var a = world.classNamed(PLUGIN_A);
        var b = world.classNamed(PLUGIN_B);
        var heal = world.classNamed(SELF_HEAL);

        var ours = world.attachOurs();
        expect("T1 our env is the last created (chain tail)",
                world.chain().tail() == ours && world.chain().tailOwnedBy("ours"));
        expect("T1 guard state before arming = OFF", world.guard().state() == OFF);
        expect("T1 no target is hollow before neutralize",
                !a.isHollow() && !b.isHollow() && !heal.isHollow());

        var state = world.guard().enableNeutralize();
        expect("T1 state after neutralize = NEUTRALIZED", state == NEUTRALIZED);
        expect("T1 neutralize covers every plugin-type target + self-heal class",
                allHollow(a, b, heal));

        for (int round = 1; round <= 5; round++) {
            world.freshLoader().tick();
            expect("T1 FreshLoader reload #" + round + " leaves hollow bytes",
                    allHollow(a, b, heal));
            expect("T1 reload #" + round + " state = NEUTRALIZED",
                    world.guard().state() == NEUTRALIZED);
        }

        expect("T1 FreshLoader ran exactly 5 rounds", world.freshLoader().rounds() == 5);
        expect("T1 state is still NEUTRALIZED after 5 rounds",
                world.guard().state() == NEUTRALIZED);
        expect("T1 chain tail is still ours after 5 rounds",
                world.chain().tailOwnedBy("ours"));
        expect("T1 neutralizer writes = 3 initial + 5x3 reloads = 18",
                world.neutralizer().applications() == 18);
        expect("T1 hollow bytes != original and != standard",
                !same(a.currentBytes(), a.originalBytes())
                        && !same(a.currentBytes(), a.standardBytes()));
        expect("T1 whole state history is NEUTRALIZED (never CONTESTED)",
                world.guard().stateHistory().stream().allMatch(s -> s == NEUTRALIZED));
        System.out.println("     evidence: final sha12=" + BootTimingFixture.sha12(a.currentBytes())
                + " reloads=" + world.freshLoader().rounds()
                + " neutralizerWrites=" + world.neutralizer().applications());
    }

    // ------------------------------------------------------------------
    // T2: late env takes the tail, our patch is displaced -> CONTESTED
    // ------------------------------------------------------------------
    private static void testT2() {
        System.out.println();
        System.out.println("T2 not at chain tail: patch displaced after reload -> CONTESTED");
        var world = stickyWorld("T2");
        var a = world.classNamed(PLUGIN_A);
        var b = world.classNamed(PLUGIN_B);
        var heal = world.classNamed(SELF_HEAL);

        world.attachOurs();
        world.guard().enableNeutralize();
        expect("T2 precondition: chain tail + neutralize = NEUTRALIZED",
                world.guard().state() == NEUTRALIZED);

        var late = world.attachLate("opponent");
        expect("T2 attachLate creates a later env", late != null);
        expect("T2 the later env owns the tail (chainTail=false)",
                world.chain().tail() == late && !world.chain().tailOwnedBy("ours"));
        expect("T2 state becomes CONTESTED as soon as the tail is lost",
                world.guard().state() == CONTESTED);

        int mark = world.guard().stateHistorySize();
        for (int round = 1; round <= 5; round++) {
            world.freshLoader().tick();
            expect("T2 reload #" + round + " state = CONTESTED",
                    world.guard().state() == CONTESTED);
            expect("T2 reload #" + round + " displaces our patch (final == original)",
                    allOriginal(a, b, heal));
        }

        expect("T2 last writer is the later opponent env",
                world.chain().lastWriter() != null
                        && "opponent".equals(world.chain().lastWriter().owner()));
        expect("T2 final state = CONTESTED", world.guard().state() == CONTESTED);
        expect("T2 tail still belongs to the later opponent env",
                !world.chain().tailOwnedBy("ours"));
        expect("T2 never shows NEUTRALIZED during the 5 post-loss rounds",
                world.guard().stateHistory()
                        .subList(mark, world.guard().stateHistorySize())
                        .stream()
                        .noneMatch(s -> s == NEUTRALIZED));
        System.out.println("     evidence: final sha12=" + BootTimingFixture.sha12(a.currentBytes())
                + " lastWriter=" + world.chain().lastWriter().owner()
                + " state=" + world.guard().state());
    }

    // ------------------------------------------------------------------
    // T3: attachguard=block denies late env and recovers the T2 scenario
    // ------------------------------------------------------------------
    private static void testT3() {
        System.out.println();
        System.out.println("T3 attachguard=block: deny late env / recover T2 scenario");
        var armedLate = stickyWorld("T3-existing-late");
        armedLate.classNamed(PLUGIN_A);
        armedLate.classNamed(PLUGIN_B);
        armedLate.classNamed(SELF_HEAL);

        armedLate.attachOurs();
        armedLate.guard().enableNeutralize();
        armedLate.attachLate("opponent");
        expect("T3 precondition (T2 replay): late env attached -> CONTESTED",
                armedLate.guard().state() == CONTESTED);

        boolean armed = armedLate.guard().armAttachGuardBlock();
        expect("T3 attachguard=block armed",
                armed && "block".equals(armedLate.guard().attachguardMode()));
        expect("T3 block does not retroactively remove an attached env (tail is still opponent)",
                !armedLate.chain().tailOwnedBy("ours"));
        expect("T3 no fake recovery for an already-attached env: state = CONTESTED",
                armedLate.guard().state() == CONTESTED);
        armedLate.freshLoader().run(5);
        expect("T3 already-attached scenario stays CONTESTED after 5 reloads (honest boundary)",
                armedLate.guard().state() == CONTESTED);

        var recovered = stickyWorld("T3-recovered");
        var ra = recovered.classNamed(PLUGIN_A);
        var rb = recovered.classNamed(PLUGIN_B);
        var rh = recovered.classNamed(SELF_HEAL);
        recovered.attachOurs();
        recovered.guard().enableNeutralize();
        expect("T3 recovery precondition: chain tail + neutralize = NEUTRALIZED",
                recovered.guard().state() == NEUTRALIZED);

        recovered.guard().armAttachGuardBlock();
        int envCount = recovered.chain().envs().size();
        var denied = recovered.attachLate("opponent");
        expect("T3 with block armed, attachLate is denied", denied == null);
        expect("T3 denied attach does not change env count",
                recovered.chain().envs().size() == envCount);
        expect("T3 denied attach leaves our env at the chain tail",
                recovered.chain().tailOwnedBy("ours"));
        expect("T3 records an attachguard.blocked event",
                recovered.hasEventPrefix("attachguard.blocked"));

        recovered.freshLoader().run(5);
        expect("T3 T2 scenario recovers to NEUTRALIZED once block is armed",
                recovered.guard().state() == NEUTRALIZED);
        expect("T3 recovered final bytes are hollow", allHollow(ra, rb, rh));
        System.out.println("     evidence: blockedEnv=null envs="
                + recovered.chain().envs().size()
                + " reloads=" + recovered.freshLoader().rounds()
                + " state=" + recovered.guard().state());
    }

    // ------------------------------------------------------------------
    // T4: CFLH off -> UNAVAILABLE
    // ------------------------------------------------------------------
    private static void testT4() {
        System.out.println();
        System.out.println("T4 CFLH off: state UNAVAILABLE, reload can only restore original");
        var world = stickyWorld("T4");
        var a = world.classNamed(PLUGIN_A);
        var b = world.classNamed(PLUGIN_B);
        var heal = world.classNamed(SELF_HEAL);

        world.attachOurs();
        world.guard().enableNeutralize();
        expect("T4 precondition: CFLH on + neutralize = NEUTRALIZED",
                world.guard().state() == NEUTRALIZED);

        var state = world.guard().setCflhEnabled(false);
        expect("T4 state after disabling CFLH = UNAVAILABLE", state == UNAVAILABLE);
        int mark = world.guard().stateHistorySize();
        world.freshLoader().run(5);

        expect("T4 state after 5 reloads = UNAVAILABLE",
                world.guard().state() == UNAVAILABLE);
        expect("T4 without CFLH reloads can only yield original bytes",
                allOriginal(a, b, heal));
        expect("T4 never shows NEUTRALIZED while UNAVAILABLE",
                world.guard().stateHistory()
                        .subList(mark, world.guard().stateHistorySize())
                        .stream()
                        .noneMatch(s -> s == NEUTRALIZED));
        expect("T4 enableNeutralize with CFLH off still = UNAVAILABLE",
                world.guard().enableNeutralize() == UNAVAILABLE);

        world.guard().setCflhEnabled(true);
        var recovered = world.guard().enableNeutralize();
        expect("T4 enabling CFLH again + neutralize recovers NEUTRALIZED",
                recovered == NEUTRALIZED);
        expect("T4 recovered final bytes are hollow", allHollow(a, b, heal));
    }

    // ------------------------------------------------------------------
    // T5: fixture hollows our classes -> report records / restore puts back
    // ------------------------------------------------------------------
    private static void testT5() {
        System.out.println();
        System.out.println("T5 fixture hollows our classes: report records / restore puts standard back");
        var world = new BootTimingFixture.World("T5");
        var own = world.addOwnClass(OWN_CLASS);
        var heal = world.addSelfHealClass(SELF_HEAL);
        var plugin = world.addPluginClass(PLUGIN_A);
        world.attachOurs();
        var selfGuard = world.selfGuard();

        expect("T5 selfguard defaults to report mode", selfGuard.mode() == REPORT);
        byte[] pluginBefore = plugin.currentBytes();
        world.fixtureHollow(own);
        world.fixtureHollow(heal);
        expect("T5 fixture hollowed both of our classes",
                own.isHollow() && heal.isHollow());

        List<BootTimingFixture.SelfGuardResult> reported = selfGuard.scanOwnClasses();
        expect("T5 report mode scans 2 of our classes", reported.size() == 2);
        expect("T5 report records exactly selfguard.tampered (2 events)",
                world.events().size() == 2
                        && world.events().stream().allMatch(
                                e -> e.startsWith("selfguard.tampered")));
        expect("T5 report leaves own bytes hollow", own.isHollow());
        expect("T5 report leaves selfHeal bytes hollow", heal.isHollow());
        expect("T5 report performs no restore action", selfGuard.restoredCount() == 0);
        expect("T5 report does not touch non-own classes",
                same(plugin.currentBytes(), pluginBefore));
        expect("T5 report tampered count = 2", selfGuard.tamperedCount() == 2);

        selfGuard.setMode(RESTORE);
        world.clearEvents();
        world.fixtureHollow(own);
        world.fixtureHollow(heal);
        List<BootTimingFixture.SelfGuardResult> restored = selfGuard.scanOwnClasses();

        expect("T5 restore mode scans 2 of our classes", restored.size() == 2);
        expect("T5 restore puts own back to standard (final == standard)",
                own.isStandard());
        expect("T5 restore puts selfHeal back to standard (final == standard)",
                heal.isStandard());
        expect("T5 restored bytes are byte-for-byte standard",
                same(own.currentBytes(), own.standardBytes())
                        && same(heal.currentBytes(), heal.standardBytes()));
        expect("T5 restored classes are no longer hollow",
                !own.isHollow() && !heal.isHollow());
        expect("T5 restore records 2 selfguard.restored events",
                world.events().stream()
                        .filter(e -> e.startsWith("selfguard.restored"))
                        .count() == 2);
        expect("T5 restore still records 2 selfguard.tampered events (detected first)",
                world.events().stream()
                        .filter(e -> e.startsWith("selfguard.tampered"))
                        .count() == 2);
        expect("T5 restore count = 2", selfGuard.restoredCount() == 2);
        System.out.println("     evidence: reportEvents=2 restoreEvents=4 ownSha12="
                + BootTimingFixture.sha12(own.currentBytes()));
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------
    private static BootTimingFixture.World stickyWorld(String label) {
        BootTimingFixture.World world = new BootTimingFixture.World(label);
        world.addPluginClass(PLUGIN_A);
        world.addPluginClass(PLUGIN_B);
        world.addSelfHealClass(SELF_HEAL);
        return world;
    }

    private static boolean allHollow(BootTimingFixture.TargetClass... targets) {
        for (BootTimingFixture.TargetClass target : targets) {
            if (!target.isHollow()) {
                return false;
            }
        }
        return true;
    }

    private static boolean allOriginal(BootTimingFixture.TargetClass... targets) {
        for (BootTimingFixture.TargetClass target : targets) {
            if (!target.isOriginal()) {
                return false;
            }
        }
        return true;
    }

    private static boolean same(byte[] left, byte[] right) {
        return BootTimingFixture.same(left, right);
    }

    private static void expect(String label, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("  [PASS] " + label);
        } else {
            failures++;
            System.out.println("  [FAIL] " + label);
        }
    }

    private static void finish() {
        System.out.println();
        System.out.println("StickyFixtureTest: " + checks + " checks, "
                + failures + " failure(s)");
        if (failures > 0) {
            System.out.println("STICKY FIXTURE FAILED (" + checks + " checks)");
            System.exit(1);
        }
        System.out.println("STICKY FIXTURE OK (" + checks + " checks)");
    }
}
