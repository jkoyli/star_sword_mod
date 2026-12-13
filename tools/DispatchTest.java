import cn.autoforged.star_sword_mod_1785589476.dispatch.DispatchPolicy;
import cn.autoforged.star_sword_mod_1785589476.dispatch.HollowPatcher;
import cn.autoforged.star_sword_mod_1785589476.dispatch.HollowStore;
import cn.autoforged.star_sword_mod_1785589476.dispatch.HollowStructure;
import cn.autoforged.star_sword_mod_1785589476.dispatch.HollowTargets;
import cn.autoforged.star_sword_mod_1785589476.dispatch.TargetPicker;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * dispatch 的离线回归（≥25 条）：目标分类 / 平台与我方拒绝 / launch 服务 force 门 /
 * 确认门 / 预算 / SHA / 类名解析 / 结构校验 / 真实 ASM 打空。
 *
 * <p>不启动 Minecraft，不 attach agent；{@link HollowPatcher} 用 JDK 自带编译器现场生成的
 * fixture 类验证"只改方法体、返回值默认值、构造器保留"。
 *
 * <pre>
 * # 需要 ASM 9.5（工程已有依赖，在 Gradle 缓存里）
 * javac -encoding UTF-8 -cp build/classes/java/main -d build/tools-test tools/DispatchTest.java
 * java -cp "build/tools-test;build/classes/java/main;&lt;asm-9.5.jar&gt;;&lt;asm-tree-9.5.jar&gt;" DispatchTest
 * </pre>
 */
public final class DispatchTest {

    private static int checks;
    private static int failures;

    private DispatchTest() {
    }

    public static void main(String[] args) throws Exception {
        policyChecks();
        hollowChecks();
        nativeTargetChecks();

        System.out.println("DispatchTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("DISPATCH TEST OK (" + checks + " checks)");
    }

    private static void policyChecks() {
        check("java.* is platform", DispatchPolicy.isPlatformClass("java.lang.String"));
        check("net.minecraft.* is platform", DispatchPolicy.isPlatformClass("net.minecraft.world.entity.Entity"));
        check("forge is platform", DispatchPolicy.isPlatformClass("net.minecraftforge.eventbus.api.Event"));
        check("modlauncher is platform", DispatchPolicy.isPlatformClass("cpw.mods.modlauncher.Launcher"));
        check("mixin is platform", DispatchPolicy.isPlatformClass("org.spongepowered.asm.mixin.Mixin"));
        check("third-party class is not platform",
                !DispatchPolicy.isPlatformClass("com.example.fixture.SelfHealer"));
        check("our class is self", DispatchPolicy.isSelfClass(
                "cn.autoforged.star_sword_mod_1785589476.StarSwordMod"));
        check("third-party is not self", !DispatchPolicy.isSelfClass("com.example.fixture.SelfHealer"));
        check("platform is refused", DispatchPolicy.isRefused("net.minecraft.world.entity.Entity"));
        check("self is refused", DispatchPolicy.isRefused(
                "cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense"));
        check("third-party is not refused", !DispatchPolicy.isRefused("com.example.fixture.SelfHealer"));

        check("launch service by direct interface", DispatchPolicy.isLaunchService(Set.of(
                "cpw.mods.modlauncher.api.ITransformationService")));
        check("launch service by hierarchy", DispatchPolicy.isLaunchService(Set.of(
                "com.example.FixtureService",
                "cpw.mods.modlauncher.api.ILaunchPluginService")));
        check("non-launch service", !DispatchPolicy.isLaunchService(Set.of(
                "com.example.Fixture", "java.lang.Object")));
        check("empty hierarchy is not launch service", !DispatchPolicy.isLaunchService(Set.of()));

        check("no confirm means dryrun", DispatchPolicy.dryRun(false, false));
        check("explicit dryrun wins even with confirm", DispatchPolicy.dryRun(true, true));
        check("confirm without dryrun may execute", DispatchPolicy.mayExecute(true, false));
        check("no confirm cannot execute", !DispatchPolicy.mayExecute(false, false));
        check("dryrun cannot execute", !DispatchPolicy.mayExecute(true, true));

        check("default tick budget", DispatchPolicy.tickBudget(0) == 20);
        check("tick budget clamps to 200", DispatchPolicy.tickBudget(9999) == 200);
        check("tick budget keeps positive value", DispatchPolicy.tickBudget(5) == 5);

        List<String> parsed = DispatchPolicy.parseClassList(" a.Foo, b.Bar ,a.Foo,, ");
        check("class list dedupes and trims", parsed.equals(List.of("a.Foo", "b.Bar")));
        check("empty class list", DispatchPolicy.parseClassList("  ").isEmpty());
        StringBuilder oversized = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            oversized.append("x.C").append(i).append(',');
        }
        check("oversized class list is rejected",
                DispatchPolicy.parseClassList(oversized.toString()).isEmpty());

        check("sha256 of abc", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
                .equals(DispatchPolicy.sha256("abc".getBytes(StandardCharsets.UTF_8))));
        check("looksLikeSha accepts 8 hex",
                DispatchPolicy.looksLikeSha("ba7816bf"));
        check("looksLikeSha rejects short/non-hex",
                !DispatchPolicy.looksLikeSha("xyz") && !DispatchPolicy.looksLikeSha("1234"));
        check("sha prefix matches",
                DispatchPolicy.shaMatches("ba7816bf", "ba7816bf8f01cfea"));
        check("sha mismatch",
                !DispatchPolicy.shaMatches("ba7816bf", "deadbeef"));
        check("shortSha truncates", DispatchPolicy.shortSha("0123456789abcdef").endsWith("…"));
        check("path normalization",
                "C:/mods/x.jar".equals(DispatchPolicy.normalizePath("c:\\mods\\x.jar")));
        check("describeTarget never empty", !DispatchPolicy.describeTarget(null).isEmpty());
        check("platform prefix table is non-trivial", DispatchPolicy.platformPrefixes().size() > 10);

        check("pickJar(null) returns null", TargetPicker.pickJar(null) == null);
        check("pickClasses rejects platform class",
                !TargetPicker.pickClasses("java.lang.String").rejected.isEmpty());
        check("hierarchy includes Object", TargetPicker.hierarchyNames(Fixture.class)
                .contains("java.lang.Object"));
    }

    private static void hollowChecks() throws Exception {
        byte[] original = compile("Fixture", """
                public class Fixture {
                    public int health = 7;
                    public Fixture() { health = 9; }
                    public int getHealth() { return 42; }
                    public String name() { return "x"; }
                    public void hurt(float amount) { health = 0; }
                    public static long counter() { return 5; }
                }
                """);
        byte[] bodyChanged = compile("Fixture", """
                public class Fixture {
                    public int health = 7;
                    public Fixture() { health = 9; }
                    public int getHealth() { return 0; }
                    public String name() { return null; }
                    public void hurt(float amount) { health = 0; }
                    public static long counter() { return 0; }
                }
                """);
        byte[] extraMethod = compile("Fixture", """
                public class Fixture {
                    public int health = 7;
                    public Fixture() { health = 9; }
                    public int getHealth() { return 42; }
                    public String name() { return "x"; }
                    public void hurt(float amount) { health = 0; }
                    public static long counter() { return 5; }
                    public void extra() { }
                }
                """);

        check("body-only change keeps structure", HollowStructure.sameStructure(original, bodyChanged));
        check("extra method changes structure", !HollowStructure.sameStructure(original, extraMethod));
        check("garbage fingerprint is null", HollowStructure.fingerprint(new byte[]{1, 2, 3}) == null);
        check("count hollowable methods", HollowPatcher.countMethods(original) == 4);
        check("invalid bytes produce zero methods", HollowPatcher.countMethods(new byte[]{1, 2, 3}) == 0);

        HollowPatcher.PatchResult patched = HollowPatcher.patch(Fixture.class, original);
        check("patch succeeds", patched.ok);
        check("patch reports method count", patched.methods == 4);
        check("patch keeps structure", patched.ok && HollowStructure.sameStructure(original, patched.bytes));

        ByteClassLoader loader = new ByteClassLoader(patched.bytes);
        Class<?> type = Class.forName("Fixture", true, loader);
        Object instance = type.getConstructor().newInstance();
        check("constructor still runs", ((Integer) type.getField("health").get(instance)) == 9);
        check("int method returns 0",
                ((Integer) type.getMethod("getHealth").invoke(instance)) == 0);
        check("object method returns null",
                type.getMethod("name").invoke(instance) == null);
        type.getMethod("hurt", float.class).invoke(instance, 3.0F);
        check("void method no longer mutates state",
                ((Integer) type.getField("health").get(instance)) == 9);
        check("static long method returns 0",
                ((Long) type.getMethod("counter").invoke(null)) == 0L);

        HollowPatcher.PatchResult bad = HollowPatcher.patch(Fixture.class, new byte[]{1, 2, 3});
        check("patch rejects malformed bytes", !bad.ok);

        byte[] onlyConstructor = compile("CtorOnly", """
                public class CtorOnly {
                    public CtorOnly() { }
                }
                """);
        HollowPatcher.PatchResult noMethods = HollowPatcher.patch(Object.class, onlyConstructor);
        check("class with only constructor is rejected", !noMethods.ok
                && "no-methods".equals(noMethods.reason));

        // 只有 static 入口（premain/agentmain）也算可打空：MyAgent 家族就是这种形状。
        byte[] agentLike = compile("AgentLike", """
                public class AgentLike {
                    private AgentLike() { }
                    public static void premain(String args, java.lang.instrument.Instrumentation inst) { }
                    public static void agentmain(String args, java.lang.instrument.Instrumentation inst) { }
                }
                """);
        check("static premain/agentmain count as hollowable",
                HollowPatcher.countMethods(agentLike) == 2);
        HollowPatcher.PatchResult agentPatched = HollowPatcher.patch((ClassLoader) null, agentLike);
        check("static-only class patches with two methods",
                agentPatched.ok && agentPatched.methods == 2);
    }

    /** B3 native 目标集合 / active.tsv PID 门 / 预生成管线的纯函数回归。 */
    private static void nativeTargetChecks() throws Exception {
        check("binary name to internal",
                "cn/autoforged/dispatchfixture/FixtureLate".equals(
                        HollowTargets.internalName("cn.autoforged.dispatchfixture.FixtureLate")));
        check("platform internal name refused",
                HollowTargets.refusedInternalName("net/minecraft/world/entity/Entity"));
        check("self internal name refused",
                HollowTargets.refusedInternalName(
                        "cn/autoforged/star_sword_mod_1785589476/dispatch/HollowStore"));
        check("path traversal internal name refused",
                HollowTargets.refusedInternalName("../../evil"));
        check("absolute internal name refused",
                HollowTargets.refusedInternalName("/etc/passwd"));
        check("fixture internal name allowed",
                !HollowTargets.refusedInternalName(
                        "cn/autoforged/dispatchfixture/FixtureLate"));
        check("union CodeSource parsed",
                "C:/mods/x.jar".equals(TargetPicker.parseUnionLocation(
                        "union:/C:/mods/x.jar%23115!/")));
        check("union CodeSource parsed without id",
                "C:/mods/x.jar".equals(TargetPicker.parseUnionLocation(
                        "union:/C:/mods/x.jar!/")));
        check("union CodeSource junk is null",
                TargetPicker.parseUnionLocation("union:") == null
                        && TargetPicker.parseUnionLocation(null) == null);

        long selfPid = ProcessHandle.current().pid();
        String tsv = HollowTargets.activeTsv(selfPid, "C:/mods/fixture.jar",
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                List.of("cn/autoforged/dispatchfixture/FixtureLate",
                        "cn/autoforged/dispatchfixture/FixtureOther"));
        check("active tsv has pid line", tsv.contains("pid\t" + selfPid));
        check("active tsv has jar line", tsv.contains("jar\tC:/mods/fixture.jar"));
        check("active tsv has count", tsv.contains("count\t2"));
        check("active tsv round-trips pid", HollowTargets.parsePid(tsv) == selfPid);
        check("active tsv pid matches current process",
                HollowTargets.pidMatches(tsv, selfPid));
        check("active tsv rejects other pid",
                !HollowTargets.pidMatches(tsv, selfPid + 1));
        List<String> names = HollowTargets.parseClassNames(tsv);
        check("active tsv keeps class order", names.size() == 2
                && names.get(0).endsWith("FixtureLate")
                && names.get(1).endsWith("FixtureOther"));
        check("active tsv missing pid is rejected",
                HollowTargets.parsePid("# none\njar\tx\n") == -1);
        check("active tsv with junk pid is rejected",
                HollowTargets.parsePid("pid\tabc\n") == -1);

        // 现场构建一个只含两个类的小 jar，验证 countClassEntries / Source / 预生成。
        Path dir = Files.createTempDirectory("ss-dispatch-jar-");
        Files.writeString(dir.resolve("FixtureLate.java"), """
                public class FixtureLate {
                    public static int probe() { return 42; }
                    public static String tag() { return "x"; }
                }
                """);
        Files.writeString(dir.resolve("FixtureOther.java"), """
                public class FixtureOther {
                    public static int other() { return 7; }
                }
                """);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler.run(null, null, null, "-encoding", "UTF-8", "-d", dir.toString(),
                dir.resolve("FixtureLate.java").toString(),
                dir.resolve("FixtureOther.java").toString()) != 0) {
            throw new IllegalStateException("native fixture compilation failed");
        }
        Path jar = dir.resolve("fixture.jar");
        try (OutputStream out = Files.newOutputStream(jar);
             JarOutputStream jarOut = new JarOutputStream(out)) {
            for (String name : List.of("FixtureLate.class", "FixtureOther.class")) {
                jarOut.putNextEntry(new JarEntry(name));
                jarOut.write(Files.readAllBytes(dir.resolve(name)));
                jarOut.closeEntry();
            }
        }
        check("countClassEntries counts jar classes",
                TargetPicker.countClassEntries(jar.toString()) == 2);
        check("countClassEntries on missing file is -1",
                TargetPicker.countClassEntries(dir.resolve("nope.jar").toString()) == -1);

        try (HollowStore.Source source = HollowStore.Source.open(jar.toString())) {
            check("pregen source opens jar", source != null);
            List<String> entries = source == null ? List.of() : source.names();
            check("pregen source lists both classes", entries.size() == 2);
            HollowStore.Generated generated = HollowStore.generate(source, "FixtureLate",
                    DispatchTest.class.getClassLoader());
            check("pregen generates late class", generated != null && generated.methods == 2);
            check("pregen keeps structure", generated != null
                    && HollowStructure.sameStructure(Files.readAllBytes(dir.resolve("FixtureLate.class")),
                    generated.bytes));
            if (generated != null) {
                Class<?> type = new ByteClassLoaderFor("FixtureLate", generated.bytes)
                        .loadClass("FixtureLate");
                check("pregen hollow makes probe return 0",
                        ((Integer) type.getMethod("probe").invoke(null)) == 0);
            } else {
                check("pregen hollow makes probe return 0", false);
            }
            check("pregen skips unknown class",
                    HollowStore.generate(source, "NoSuchClass", null) == null);
        }
        check("pregen source open on missing returns null",
                HollowStore.Source.open(dir.resolve("nope.jar").toString()) == null);

        // P1/P2：jar 组 / persist 格式 / persist 优先 / mismatch 拒绝。
        HollowTargets.JarGroup group = HollowStore.scanGroup(jar.toString());
        check("scanGroup sees single-jar group", group != null && group.jarCount() == 1);
        String persist = group == null ? "" : HollowTargets.persistTsv(
                group, List.of("FixtureLate"));
        check("persist file validates", HollowTargets.validatePersist(persist) == null);
        check("persist keeps outer sha", group != null
                && persist.contains("sha256\t" + group.sha256));
        check("persist class list round-trips",
                HollowTargets.parsePersistClassNames(persist)
                        .equals(List.of("FixtureLate")));
        String active = HollowTargets.activeTsv(selfPid, jar.toString(),
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                List.of("FixtureLate", "FixtureOther"));
        check("persist wins over active.tsv",
                HollowTargets.effectiveTargets(active, persist).equals(Set.of("FixtureLate")));
        check("invalid persist falls back to active.tsv",
                HollowTargets.effectiveTargets(active, "garbage").size() == 2);
        check("persist rejects bad version",
                "bad-version".equals(HollowTargets.validatePersist(
                        persist.replace("version\t1", "version\t0"))));
        check("persist rejects foreign CodeSource",
                HollowStore.persistMismatch(group, List.of("DispatchTest"),
                        List.of(DispatchTest.class)) != null);
        check("persist accepts empty loaded set",
                HollowStore.persistMismatch(group, List.of("FixtureLate"), List.of()) == null);

        // 无 Class 的字节入口（预生成就是走这条）也必须能过结构校验。
        byte[] original = Files.readAllBytes(dir.resolve("FixtureOther.class"));
        HollowPatcher.PatchResult byBytes = HollowPatcher.patch((ClassLoader) null, original);
        check("byte-only patch succeeds with null loader", byBytes.ok);
        check("byte-only patch keeps structure",
                byBytes.ok && HollowStructure.sameStructure(original, byBytes.bytes));
        check("null bytes rejected", !HollowPatcher.patch((ClassLoader) null, null).ok);
    }

    private static void check(String label, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("  [PASS] " + label);
            return;
        }
        failures++;
        System.out.println("  [FAIL] " + label);
    }

    private static byte[] compile(String className, String source) throws Exception {
        Path dir = Files.createTempDirectory("ss-dispatch-");
        Path javaFile = dir.resolve(className + ".java");
        Files.writeString(javaFile, source);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        int rc = compiler.run(null, null, null, "-encoding", "UTF-8",
                "-d", dir.toString(), javaFile.toString());
        if (rc != 0) {
            throw new IllegalStateException("fixture compilation failed: " + className);
        }
        return Files.readAllBytes(dir.resolve(className + ".class"));
    }

    /** 只用来让 policy 的 hierarchy 断言有一个非平台类。 */
    public static final class Fixture {
        public int health = 7;
    }

    /** 按名字加载单份字节（预生成测试用）。 */
    private static final class ByteClassLoaderFor extends ClassLoader {
        private final String name;
        private final byte[] bytes;

        private ByteClassLoaderFor(String name, byte[] bytes) {
            super(DispatchTest.class.getClassLoader());
            this.name = name;
            this.bytes = bytes;
        }

        @Override
        protected Class<?> findClass(String className) throws ClassNotFoundException {
            if (name.equals(className)) {
                return defineClass(className, bytes, 0, bytes.length);
            }
            return super.findClass(className);
        }
    }

    private static final class ByteClassLoader extends ClassLoader {
        private final byte[] bytes;

        private ByteClassLoader(byte[] bytes) {
            super(DispatchTest.class.getClassLoader());
            this.bytes = bytes;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if ("Fixture".equals(name)) {
                return defineClass(name, bytes, 0, bytes.length);
            }
            return super.findClass(name);
        }
    }
}
