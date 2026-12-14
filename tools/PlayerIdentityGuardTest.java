import cn.autoforged.star_sword_mod_1785589476.selfguard.identity.IdentityGuardPolicy;
import cn.autoforged.star_sword_mod_1785589476.selfguard.identity.ObjectClassSwap;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 玩家对象身份守卫的离线测试（纯 JDK + 合成的“玩家类层级”夹具，不需要 Minecraft）。
 *
 * <p>覆盖：
 * <ul>
 *   <li>{@link IdentityGuardPolicy}：固定开启（无档位）、实际类状态、
 *       SynchedEntityData 实际类观察、LocalPlayer 单独处理、foreign 立即恢复、布局不匹配拒绝；</li>
 *   <li>{@link ObjectClassSwap}：真实对象头换类/恢复、字段保持、foreign→managed 重复恢复、带实例字段目标拒绝；</li>
 *   <li>整个测试进程不崩溃（真实 Unsafe 换类在测试 JVM 内完成）。</li>
 * </ul>
 *
 * <p>运行（先编译主代码）：
 * {@code javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-identity tools\PlayerIdentityGuardTest.java}
 * {@code java -cp "build\tools-identity;build\classes\java\main" PlayerIdentityGuardTest}
 */
public final class PlayerIdentityGuardTest {

    private static int checks;
    private static final List<String> FAILURES = new ArrayList<>();

    private PlayerIdentityGuardTest() {
    }

    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory("player-identity-test-");
        try {
            Path classesDir = work.resolve("classes");
            compileFixtures(classesDir);
            try (URLClassLoader loader = new URLClassLoader(
                    new URL[]{classesDir.toUri().toURL()},
                    PlayerIdentityGuardTest.class.getClassLoader())) {
                fixtureChecks(loader);
            }
            swapChecks();
        } finally {
            deleteTree(work);
        }

        System.out.println("checks=" + checks + " failures=" + FAILURES.size());
        if (FAILURES.isEmpty()) {
            System.out.println("PLAYER IDENTITY OK (" + checks + " checks)");
        } else {
            System.out.println("PLAYER IDENTITY FAIL (" + FAILURES.size() + "/" + checks + ")");
            for (String failure : FAILURES) {
                System.out.println("  - " + failure);
            }
            System.exit(1);
        }
    }

    // ===================== fixtures =====================

    private static void fixtureChecks(ClassLoader loader) throws Exception {
        Class<?> base = loader.loadClass("fixture.BasePlayer");
        Class<?> good = loader.loadClass("fixture.GoodManaged");
        Class<?> bad = loader.loadClass("fixture.BadManaged");
        Class<?> death = loader.loadClass("fixture.DeathPlayer");
        Class<?> grand = loader.loadClass("fixture.GrandManaged");
        Class<?> notManaged = loader.loadClass("fixture.NotManaged");
        Class<?> entityBase = loader.loadClass("fixture.EntityDataBase");
        Class<?> entityForeign = loader.loadClass("fixture.FakeEntityData");

        IdentityGuardPolicy.LayoutCheck goodLayout =
                IdentityGuardPolicy.checkLayout(base, good, base);
        check("exact base + 无字段 managed ⇒ 布局通过", goodLayout.eligible());
        eq("布局通过原因", "layout-ok", goodLayout.reason());
        eq("无字段 managed 的实例字段数=0", 0, goodLayout.targetInstanceFields());

        IdentityGuardPolicy.LayoutCheck badLayout =
                IdentityGuardPolicy.checkLayout(base, bad, base);
        check("带实例字段的 managed 被拒", !badLayout.eligible());
        eq("带字段拒绝原因", "target-has-instance-fields", badLayout.reason());
        eq("带字段拒绝字段数", 1, badLayout.targetInstanceFields());
        eq("declaredInstanceFields(bad)=1", 1,
                IdentityGuardPolicy.declaredInstanceFields(bad).size());
        eq("declaredInstanceFields(good)=0", 0,
                IdentityGuardPolicy.declaredInstanceFields(good).size());

        IdentityGuardPolicy.LayoutCheck foreignSource =
                IdentityGuardPolicy.checkLayout(death, good, base);
        check("foreign 子类允许恢复到无字段 managed", foreignSource.eligible());
        eq("foreign 恢复布局原因", "layout-ok", foreignSource.reason());

        IdentityGuardPolicy.LayoutCheck unrelatedSource =
                IdentityGuardPolicy.checkLayout(notManaged, good, base);
        check("非 ServerPlayer 层级的 source 被拒", !unrelatedSource.eligible());
        eq("非层级 source 拒绝原因", "source-not-base-subclass",
                unrelatedSource.reason());

        IdentityGuardPolicy.LayoutCheck notChild =
                IdentityGuardPolicy.checkLayout(base, notManaged, base);
        check("非直接子类目标被拒", !notChild.eligible());
        eq("非直接子类拒绝原因", "target-not-direct-subclass", notChild.reason());

        IdentityGuardPolicy.LayoutCheck grandChild =
                IdentityGuardPolicy.checkLayout(base, grand, base);
        check("孙类目标被拒（必须直接子类）", !grandChild.eligible());
        eq("孙类拒绝原因", "target-not-direct-subclass", grandChild.reason());

        IdentityGuardPolicy.LayoutCheck baseTarget =
                IdentityGuardPolicy.checkLayout(base, base, base);
        check("目标不能等于基类", !baseTarget.eligible());
        eq("目标=基类拒绝原因", "target-is-base", baseTarget.reason());

        // ---- 非受保护：跳过 ----
        IdentityGuardPolicy.Decision notProtected = IdentityGuardPolicy.evaluate(
                base, base, good, entityBase, entityBase, false, false);
        check("非受保护玩家跳过", notProtected.skipped());
        check("非受保护玩家不产生日志", notProtected.logLine() == null);

        // ---- 固定开启（无档位）：exact 立即换到 managed ----
        IdentityGuardPolicy.Decision exact = IdentityGuardPolicy.evaluate(
                base, base, good, entityBase, entityBase, true, false);
        check("exact 不跳过", !exact.skipped());
        eq("exact 状态", IdentityGuardPolicy.State.EXACT_BASE, exact.state());
        eq("exact 立即换到 managed", IdentityGuardPolicy.Action.SWAP_TO_MANAGED,
                exact.action());
        eq("exact 原因", "layout-ok", exact.reason());
        check("exact 有观察日志", exact.logLine() != null);
        contains("观察日志含 identity.observe", exact.logLine(), "identity.observe");
        contains("观察日志含 state=exact_base", exact.logLine(), "state=exact_base");
        contains("观察日志含 action=swap_to_managed", exact.logLine(),
                "action=swap_to_managed");
        contains("观察日志含 entityDataState=exact", exact.logLine(), "entityDataState=exact");

        IdentityGuardPolicy.Decision managed = IdentityGuardPolicy.evaluate(
                good, base, good, entityBase, entityBase, true, false);
        eq("managed 状态", IdentityGuardPolicy.State.MANAGED, managed.state());
        eq("managed 无动作", IdentityGuardPolicy.Action.NONE, managed.action());

        IdentityGuardPolicy.Decision foreign = IdentityGuardPolicy.evaluate(
                death, base, good, entityBase, entityBase, true, false);
        eq("foreign 状态", IdentityGuardPolicy.State.FOREIGN_SUBCLASS, foreign.state());
        eq("foreign 立即恢复到 managed", IdentityGuardPolicy.Action.SWAP_TO_MANAGED,
                foreign.action());
        eq("foreign 原因", "foreign-layout-ok", foreign.reason());
        contains("foreign 日志含 state=foreign_subclass", foreign.logLine(),
                "state=foreign_subclass");

        IdentityGuardPolicy.Decision dataForeign = IdentityGuardPolicy.evaluate(
                base, base, good, entityForeign, entityBase, true, false);
        check("SynchedEntityData 实际类被标记", dataForeign.entityDataForeign());
        contains("数据对象 foreign 日志", dataForeign.logLine(), "entityDataState=foreign");

        IdentityGuardPolicy.Decision local = IdentityGuardPolicy.evaluate(
                base, base, good, entityBase, entityBase, true, true);
        eq("LocalPlayer 单独状态", IdentityGuardPolicy.State.LOCAL_PLAYER, local.state());
        eq("LocalPlayer 不走服务器修复", IdentityGuardPolicy.Action.NONE, local.action());
        eq("LocalPlayer 原因", "local-player-separate", local.reason());
        contains("LocalPlayer 日志", local.logLine(), "localPlayer=true");

        // ---- 布局不匹配拒绝 ----
        IdentityGuardPolicy.Decision badTarget = IdentityGuardPolicy.evaluate(
                base, base, bad, entityBase, entityBase, true, false);
        eq("exact + 带字段目标 ⇒ 拒绝换类", IdentityGuardPolicy.Action.NONE,
                badTarget.action());
        eq("带字段目标拒绝原因", "target-has-instance-fields", badTarget.reason());

        IdentityGuardPolicy.Decision foreignBadTarget = IdentityGuardPolicy.evaluate(
                death, base, bad, entityBase, entityBase, true, false);
        eq("foreign + 带字段目标 ⇒ 拒绝", IdentityGuardPolicy.Action.NONE,
                foreignBadTarget.action());
        eq("foreign 带字段目标拒绝原因", "target-has-instance-fields",
                foreignBadTarget.reason());
    }

    // ===================== real class-pointer swap =====================

    private static void swapChecks() throws Exception {
        check("当前 JVM 支持对象头换类工具", ObjectClassSwap.available());
        if (!ObjectClassSwap.available()) {
            return;
        }

        // 使用已编译的测试夹具（同一个类加载器里再加载会重复定义，这里直接用本进程的嵌套夹具）。
        Object original = new SwapBase();
        ((SwapBase) original).hp = 7;
        ((SwapBase) original).name = "p";
        Field hp = SwapBase.class.getField("hp");
        Field name = SwapBase.class.getField("name");

        ObjectClassSwap.Token token = ObjectClassSwap.swap(original, SwapManaged.class);
        check("换类后实际类=managed", original.getClass() == SwapManaged.class);
        eq("换类后字段 hp 保持", 7, hp.get(original));
        eq("换类后字段 name 保持", "p", name.get(original));
        eq("managed 覆写方法委托 super", 7.0F,
                ((SwapBase) original).getHealth());

        ObjectClassSwap.restore(original, token);
        check("恢复后实际类=原类", original.getClass() == SwapBase.class);
        eq("恢复后字段 hp 保持", 7, hp.get(original));
        eq("恢复后字段 name 保持", "p", name.get(original));

        // 布局不匹配拒绝：目标带实例字段，不应尝试写对象头。
        Object sample = new SwapBase();
        boolean rejected = false;
        try {
            ObjectClassSwap.swap(sample, SwapBadManaged.class);
        } catch (ObjectClassSwap.SwapException expected) {
            rejected = "target-has-instance-fields".equals(expected.getMessage());
        }
        check("带实例字段目标在 swap 层被拒", rejected);
        check("拒绝后对象实际类未变", sample.getClass() == SwapBase.class);

        // 模拟“其他模组把玩家类换成 foreign 子类”后，每个 tick 可立即恢复到 managed，且可重复恢复。
        Object victim = new SwapBase();
        ((SwapBase) victim).hp = 9;
        ObjectClassSwap.swap(victim, SwapDeath.class);
        check("模拟外模换类后实际类=foreign", victim.getClass() == SwapDeath.class);
        IdentityGuardPolicy.Decision foreignDecision = IdentityGuardPolicy.evaluate(
                victim.getClass(), SwapBase.class, SwapManaged.class, null, null, true, false);
        eq("对外模换类立即给出恢复动作",
                IdentityGuardPolicy.Action.SWAP_TO_MANAGED, foreignDecision.action());
        eq("外模换类恢复原因", "foreign-layout-ok", foreignDecision.reason());

        ObjectClassSwap.swap(victim, SwapManaged.class);
        check("foreign → managed 立即恢复", victim.getClass() == SwapManaged.class);
        eq("恢复后字段 hp 保持", 9, hp.get(victim));

        // 对手再次换类：没有预算限制，仍能再次恢复。
        ObjectClassSwap.swap(victim, SwapDeath.class);
        check("再次被换为 foreign", victim.getClass() == SwapDeath.class);
        ObjectClassSwap.swap(victim, SwapManaged.class);
        check("第二次立即恢复 managed", victim.getClass() == SwapManaged.class);
        eq("第二次恢复后字段 hp 保持", 9, hp.get(victim));

        // 外模换上的子类即使带自己的实例字段，也按“偏离即恢复”处理（基类字段偏移不变）。
        SwapBadManaged foreignWithFields = new SwapBadManaged();
        foreignWithFields.hp = 11;
        IdentityGuardPolicy.Decision fieldDecision = IdentityGuardPolicy.evaluate(
                foreignWithFields.getClass(), SwapBase.class, SwapManaged.class,
                null, null, true, false);
        eq("foreign 带字段子类也立即恢复", IdentityGuardPolicy.Action.SWAP_TO_MANAGED,
                fieldDecision.action());
        ObjectClassSwap.swap(foreignWithFields, SwapManaged.class);
        check("带字段 foreign → managed 成功", foreignWithFields.getClass().equals(SwapManaged.class));
        eq("带字段 foreign 恢复后基类字段保持", 11, hp.get(foreignWithFields));
    }

    // ===================== fixture classes =====================

    public static class SwapBase {
        public int hp;
        public String name = "";

        public float getHealth() {
            return hp;
        }

        public boolean isAlive() {
            return hp > 0;
        }

        public boolean isDeadOrDying() {
            return hp <= 0;
        }
    }

    public static final class SwapManaged extends SwapBase {
        @Override
        public float getHealth() {
            return super.getHealth();
        }

        @Override
        public boolean isAlive() {
            return super.isAlive();
        }

        @Override
        public boolean isDeadOrDying() {
            return super.isDeadOrDying();
        }
    }

    public static final class SwapBadManaged extends SwapBase {
        @SuppressWarnings("unused")
        private int extra;
    }

    /** 模拟外部实现换上的 foreign 子类（无实例字段，覆写读侧方法）。 */
    public static final class SwapDeath extends SwapBase {
        @Override
        public float getHealth() {
            return 0.0F;
        }

        @Override
        public boolean isAlive() {
            return false;
        }

        @Override
        public boolean isDeadOrDying() {
            return true;
        }
    }

    private static void compileFixtures(Path dir) throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("fixture/BasePlayer.java", """
                package fixture;
                public class BasePlayer {
                    public int hp = 20;
                    public String name = "";
                    public float getHealth() { return hp; }
                    public boolean isAlive() { return hp > 0; }
                    public boolean isDeadOrDying() { return hp <= 0; }
                    public String tag() { return "base"; }
                }
                """);
        sources.put("fixture/GoodManaged.java", """
                package fixture;
                public class GoodManaged extends BasePlayer {
                    @Override public float getHealth() { return super.getHealth(); }
                    @Override public boolean isAlive() { return super.isAlive(); }
                    @Override public boolean isDeadOrDying() { return super.isDeadOrDying(); }
                }
                """);
        sources.put("fixture/BadManaged.java", """
                package fixture;
                public class BadManaged extends BasePlayer {
                    private int extra;
                    public int extra() { return extra; }
                }
                """);
        sources.put("fixture/DeathPlayer.java", """
                package fixture;
                public class DeathPlayer extends BasePlayer {
                    @Override public float getHealth() { return 0.0f; }
                    @Override public boolean isAlive() { return false; }
                    @Override public boolean isDeadOrDying() { return true; }
                }
                """);
        sources.put("fixture/GrandManaged.java", """
                package fixture;
                public class GrandManaged extends GoodManaged {
                }
                """);
        sources.put("fixture/NotManaged.java", """
                package fixture;
                public class NotManaged {
                    public int x;
                }
                """);
        sources.put("fixture/EntityDataBase.java", """
                package fixture;
                public class EntityDataBase {
                    public int id;
                }
                """);
        sources.put("fixture/FakeEntityData.java", """
                package fixture;
                public class FakeEntityData extends EntityDataBase {
                    public int hurtOffset;
                }
                """);

        List<String> files = new ArrayList<>();
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            Path file = dir.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
            files.add(file.toString());
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("需要 JDK（javax.tools.JavaCompiler 不可用）");
        }
        List<String> args = new ArrayList<>();
        args.add("-encoding");
        args.add("UTF-8");
        args.add("-d");
        args.add(dir.toString());
        args.addAll(files);
        int rc = compiler.run(null, null, null, args.toArray(new String[0]));
        if (rc != 0) {
            throw new IllegalStateException("javac failed rc=" + rc);
        }
    }

    // ===================== helpers =====================

    private static void deleteTree(Path root) {
        try (var stream = Files.walk(root)) {
            stream.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                    // ignore
                }
            });
        } catch (Exception ignored) {
            // ignore
        }
    }

    private static void check(String what, boolean condition) {
        checks++;
        if (!condition) {
            FAILURES.add(what);
        }
    }

    private static void eq(String what, Object expected, Object actual) {
        checks++;
        if (expected == null ? actual != null : !expected.equals(actual)) {
            FAILURES.add(what + "：expected=" + expected + " actual=" + actual);
        }
    }

    private static void contains(String what, String line, String needle) {
        checks++;
        if (line == null || !line.contains(needle)) {
            FAILURES.add(what + "：未找到 `" + needle + "`，行=" + line);
        }
    }
}
