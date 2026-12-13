import cn.autoforged.star_sword_mod_1785589476.dispatch.DispatchPolicy;
import cn.autoforged.star_sword_mod_1785589476.dispatch.HollowPatcher;
import cn.autoforged.star_sword_mod_1785589476.dispatch.HollowStore;
import cn.autoforged.star_sword_mod_1785589476.dispatch.HollowStructure;
import cn.autoforged.star_sword_mod_1785589476.dispatch.HollowTargets;
import cn.autoforged.star_sword_mod_1785589476.dispatch.TargetPicker;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipFile;

/**
 * P1/P2 离线回归（≥20 条）：jar 组递归内嵌 jar、jar 组 SHA、{@code union:} 归一化、
 * diag 的 uncovered 计算、persist 文件格式与校验拒绝路径、写盘前 CodeSource 归属校验。
 *
 * <p>不启动 Minecraft、不 attach agent：合成一个"外层 jar + 内嵌 jar + 内嵌的内嵌 jar"
 * 的夹具，把所有判据在纯文件/纯函数层断言一遍。
 *
 * <pre>
 * javac -encoding UTF-8 -cp "build/classes/java/main;&lt;asm-9.5.jar&gt;;&lt;asm-tree-9.5.jar&gt;" \
 *       -d build/tools-test tools/HollowCoverageTest.java
 * java -cp "build/tools-test;build/classes/java/main;&lt;asm-9.5.jar&gt;;&lt;asm-tree-9.5.jar&gt;" \
 *       HollowCoverageTest
 * </pre>
 */
public final class HollowCoverageTest {

    private static int checks;
    private static int failures;
    private static Fixture cachedFixture;

    private HollowCoverageTest() {
    }

    public static void main(String[] args) throws Exception {
        try {
            jarGroupChecks();
            persistChecks();
            coverageChecks();
            sourceChecks();
            identityChecks();
            skipLimitChecks();
            publishChecks();
        } finally {
            System.out.println("HollowCoverageTest: " + checks + " checks, "
                    + failures + " failure(s)");
        }
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("HOLLOW COVERAGE TEST OK (" + checks + " checks)");
    }

    private static Fixture fixture() throws Exception {
        if (cachedFixture == null) {
            cachedFixture = buildFixture();
        }
        return cachedFixture;
    }

    private static void jarGroupChecks() throws Exception {
        Fixture fixture = fixture();
        HollowTargets.JarGroup group = HollowStore.scanGroup(fixture.outer.toString());
        check("scanGroup opens synthetic jar", group != null);
        if (group == null) {
            return;
        }
        check("group has outer + 2 accepted nested jars", group.jarCount() == 3);
        check("group reports 2 nested jars", group.nestedCount() == 2);
        check("outer sha is file sha",
                DispatchPolicy.sha256(Files.readAllBytes(fixture.outer)).equals(group.sha256));
        check("outer class count", group.members.get(0).classCount == 3);
        HollowTargets.JarMember inner = findMember(group, "assets/fixture/libs/inner.jar");
        check("arbitrary-path inner jar listed", inner != null);
        check("inner sha is entry sha", inner != null
                && DispatchPolicy.sha256(fixture.innerBytes).equals(inner.sha256));
        check("inner class count", inner != null && inner.classCount == 2);
        HollowTargets.JarMember deep = findMember(group,
                "assets/fixture/libs/inner.jar!/nested/deep.jar");
        check("recursive inner jar listed", deep != null);
        check("deep sha is entry sha", deep != null
                && DispatchPolicy.sha256(fixture.deepBytes).equals(deep.sha256));
        check("versioned jar is listed as skipped",
                hasSkip(group, "META-INF/versions/9/versioned.jar", "versioned-jar"));
        check("empty nested jar is listed as skipped",
                hasSkip(group, "assets/fixture/libs/empty.jar", "no-classes"));
        check("group identity is outer by SHA", group.identity("OuterA").equals("outer"));
        check("nested identity is nested:<sha12>", group.identity("NestedLate")
                .equals("nested:" + HollowTargets.shortSha(inner.sha256)));
        check("union contains outer class", group.containsClass("OuterA"));
        check("union contains nested late class", group.containsClass("NestedLate"));
        check("union contains deeply nested class", group.containsClass("DeepLate"));
        check("versioned jar class is not in union",
                !group.containsClass("VersionedOnly"));
        check("refused platform class is not in union", !group.containsClass("java/lang/String"));
        check("fromNested marks nested classes", group.fromNested("NestedLate")
                && !group.fromNested("OuterA"));
        check("ctor-only class still in group", group.containsClass("OuterCtorOnly"));

        // active.tsv：外层 jar 行 + nested 行；native 按类名集合匹配，不依赖路径。
        String tsv = HollowTargets.activeTsv(4242L, group.path, group.sha256,
                group.members, List.of("OuterA", "NestedLate", "DeepLate"));
        check("active tsv keeps outer jar line", tsv.contains("jar\t" + group.path));
        check("active tsv has nested rel+sha lines",
                tsv.contains("nested\tassets/fixture/libs/inner.jar\t" + inner.sha256));
        check("active tsv keeps class count", tsv.contains("count\t3"));
        check("active tsv round-trips pid", HollowTargets.parsePid(tsv) == 4242L);
        check("active tsv round-trips classes", HollowTargets.parseClassNames(tsv).size() == 3);
    }

    private static void persistChecks() throws Exception {
        Fixture fixture = fixture();
        HollowTargets.JarGroup group = HollowStore.scanGroup(fixture.outer.toString());
        List<String> names = List.of("OuterA", "NestedLate", "DeepLate");
        String tsv = HollowTargets.persistTsv(group, names);
        check("persist validate accepts produced file",
                HollowTargets.validatePersist(tsv) == null);
        check("persist version is 1", tsv.contains("version\t1"));
        check("persist jar line is outer", tsv.contains("jar\t" + group.path));
        check("persist sha line is outer sha", tsv.contains("sha256\t" + group.sha256));
        check("persist nested line carries sha",
                tsv.contains("nested\tassets/fixture/libs/inner.jar\t"
                        + findMember(group, "assets/fixture/libs/inner.jar").sha256));
        check("persist classes round-trip",
                HollowTargets.parsePersistClassNames(tsv).equals(names));
        check("persist nested count is 2", HollowTargets.parsePersistNested(tsv).size() == 2);
        check("persist nclass marks nested classes",
                HollowTargets.parsePersistNestedClasses(tsv)
                        .equals(List.of("NestedLate", "DeepLate")));
        check("persist nclass does not mark outer classes",
                !HollowTargets.parsePersistNestedClasses(tsv).contains("OuterA"));

        check("persist rejects missing version", "bad-version".equals(
                HollowTargets.validatePersist(
                        "jar\tx\nsha256\t" + "0".repeat(64) + "\nclass\ta/B\n")));
        check("persist rejects wrong version", "bad-version".equals(
                HollowTargets.validatePersist(tsv.replace("version\t1", "version\t2"))));
        check("persist rejects bad sha", "bad-sha256".equals(
                HollowTargets.validatePersist(tsv.replace(group.sha256, "xyz"))));
        check("persist rejects missing jar", "missing-jar".equals(
                HollowTargets.validatePersist(tsv.replace("jar\t" + group.path, "jar\t"))));
        check("persist rejects no classes", "no-classes".equals(
                HollowTargets.validatePersist(
                        "version\t1\njar\tx\nsha256\t" + "0".repeat(64) + "\n")));
        check("persist rejects bad nested sha", "bad-nested".equals(
                HollowTargets.validatePersist(tsv.replace(
                        findMember(group, "assets/fixture/libs/inner.jar").sha256, "nothex"))));
        check("persist rejects refused class", "bad-class".equals(
                HollowTargets.validatePersist(tsv + "class\tjava/lang/String\n")));
        check("persist rejects empty text", "empty".equals(HollowTargets.validatePersist("")));

        // 写盘前 CodeSource 归属：测试类来自 build/tools-test 目录，不属于合成 jar 组。
        String mismatch = HollowStore.persistMismatch(group,
                List.of("HollowCoverageTest"), List.of(HollowCoverageTest.class));
        check("persist mismatch rejects foreign CodeSource",
                mismatch != null && mismatch.contains("action=refusePersist"));
        check("persist mismatch accepts own source", acceptsOwnSource());
        check("belongsToGroup accepts outer path",
                HollowStore.belongsToGroup(group.path, group));
        check("belongsToGroup rejects foreign path",
                !HollowStore.belongsToGroup("C:/other/foreign.jar", group));
        check("belongsToGroup accepts union pseudo url",
                HollowStore.belongsToGroup("union:" + group.path + "%23123!/", group));
    }

    private static void coverageChecks() throws Exception {
        Fixture fixture = fixture();
        try (HollowStore.Source source = HollowStore.Source.open(fixture.outer.toString())) {
            check("verdict outer class is eligible",
                    isEligible(TargetPicker.verdict(source.read("OuterA"), "OuterA", null, false)));
            check("verdict outer class method count",
                    TargetPicker.verdict(source.read("OuterA"), "OuterA", null, false).methods == 1);
            check("verdict late class is eligible",
                    isEligible(TargetPicker.verdict(source.read("FixtureLate"), "FixtureLate",
                            null, false)));
            check("verdict nested class is eligible",
                    isEligible(TargetPicker.verdict(source.read("NestedLate"),
                            "NestedLate", null, false)));
            check("verdict deeply nested class is eligible",
                    isEligible(TargetPicker.verdict(source.read("DeepLate"),
                            "DeepLate", null, false)));
            check("verdict ctor-only outer class is no-methods",
                    "no-methods".equals(TargetPicker.verdict(source.read("OuterCtorOnly"),
                            "OuterCtorOnly", null, false).reason));
            check("verdict ctor-only nested class is no-methods",
                    "no-methods".equals(TargetPicker.verdict(source.read("NestedCtorOnly"),
                            "NestedCtorOnly", null, false).reason));
        }
        check("verdict missing bytes is no-code",
                "no-code".equals(TargetPicker.verdict(null, "a/B", null, false).reason));
        check("verdict malformed bytes is bad-bytes",
                "bad-bytes".equals(TargetPicker.verdict(new byte[32],
                        "a/B", null, false).reason));
        check("verdict platform name is platform",
                "platform".equals(TargetPicker.verdict(null, "java/lang/String",
                        null, false).reason));

        // 只有 static 方法（premain/agentmain）也必须算可打空；这正是 MyAgent 家族的判据。
        byte[] agentLike = compileClass("AgentLike", """
                public class AgentLike {
                    private AgentLike() { }
                    public static void premain(String args, java.lang.instrument.Instrumentation inst) { }
                    public static void agentmain(String args, java.lang.instrument.Instrumentation inst) { }
                }
                """);
        check("static premain/agentmain are hollowable",
                HollowPatcher.countMethods(agentLike) == 2);
        check("static-only class verdict is eligible",
                isEligible(TargetPicker.verdict(agentLike, "AgentLike", null, false)));

        // launch 服务：只靠字节里的直接接口也要判出来，不依赖类是否已加载。
        byte[] launchService = compileLaunchService();
        TargetPicker.ClassVerdict launch = TargetPicker.verdict(
                launchService, "xform/LaunchService", null, false);
        check("launch service bytes rejected without force",
                "launch-service".equals(launch.reason) && launch.forceRequired);
        TargetPicker.ClassVerdict forced = TargetPicker.verdict(
                launchService, "xform/LaunchService", null, true);
        check("launch service eligible with force",
                forced.eligible() && forced.forceRequired);

        check("union parse with id", "C:/mods/x.jar".equals(
                TargetPicker.parseUnionLocation("union:/C:/mods/x.jar%23115!/")));
        check("union parse without id", "C:/mods/x.jar".equals(
                TargetPicker.parseUnionLocation("union:/C:/mods/x.jar!/")));
        check("union parse junk is null", TargetPicker.parseUnionLocation("union:") == null);
        check("carrier bootstrap by loader",
                "bootstrap".equals(TargetPicker.carrierKind(String.class)));
        check("carrier premain by system loader",
                "premain".equals(TargetPicker.carrierKind(HollowCoverageTest.class)));
    }

    private static void sourceChecks() throws Exception {
        Fixture fixture = fixture();
        try (HollowStore.Source source = HollowStore.Source.open(fixture.outer.toString())) {
            check("source opens nested fixture", source != null);
            if (source == null) {
                return;
            }
            check("source names include nested classes",
                    source.names().contains("NestedLate") && source.names().contains("DeepLate"));
            check("source excludes ctor-only? no, it lists all class entries",
                    source.names().contains("OuterCtorOnly"));
            check("source excludes versioned jar classes",
                    !source.names().contains("VersionedOnly"));
            HollowStore.Generated generated = HollowStore.generate(source, "NestedLate",
                    HollowCoverageTest.class.getClassLoader());
            check("pregen generates nested class", generated != null && generated.methods == 2);
            check("pregen keeps structure for nested class", generated != null
                    && HollowStructure.sameStructure(fixture.nestedLateBytes, generated.bytes));
            HollowStore.Generated deep = HollowStore.generate(source, "DeepLate",
                    HollowCoverageTest.class.getClassLoader());
            check("pregen generates deeply nested class", deep != null && deep.methods == 1);
            check("pregen skips unknown nested class",
                    HollowStore.generate(source, "NoSuchNested", null) == null);
            check("scanGroup direct equals source group",
                    source.group().members.size() == 3);
        }
        check("source open on missing jar is null",
                HollowStore.Source.open(fixture.dir.resolve("missing.jar").toString()) == null);
        try (ZipFile zip = new ZipFile(fixture.outer.toFile())) {
            check("nested entry really present",
                    zip.getEntry("assets/fixture/libs/inner.jar") != null);
        }
    }

    /** SHA 身份优先 / 临时解包路径 unverified / 外层仍硬校验 / diag 三列。 */
    private static void identityChecks() throws Exception {
        Fixture fixture = fixture();
        HollowTargets.JarGroup group = HollowStore.scanGroup(fixture.outer.toString());
        HollowTargets.JarMember inner = findMember(group,
                "assets/fixture/libs/inner.jar");
        check("classify outer path is exact",
                HollowStore.classifySource(group.path, group, "OuterA")
                        == HollowStore.SourceMatch.EXACT);
        check("classify outer union url is exact",
                HollowStore.classifySource("union:" + group.path + "%231!/", group, "OuterA")
                        == HollowStore.SourceMatch.EXACT);
        check("classify nested relative path without file is path-only",
                HollowStore.classifySource("assets/fixture/libs/inner.jar", group, "NestedLate")
                        == HollowStore.SourceMatch.PATH_ONLY);
        Path copiedInner = Files.createTempFile("ss-inner-copy-", ".jar");
        Files.write(copiedInner, fixture.innerBytes);
        check("classify renamed nested jar by SHA is exact",
                HollowStore.classifySource(copiedInner.toString(), group, "NestedLate")
                        == HollowStore.SourceMatch.EXACT);
        check("outer class cannot be allowed by a nested SHA",
                HollowStore.classifySource(copiedInner.toString(), group, "OuterA")
                        == HollowStore.SourceMatch.MISMATCH);
        Path copiedDeep = Files.createTempFile("ss-deep-copy-", ".jar");
        Files.write(copiedDeep, fixture.deepBytes);
        check("classify deep nested jar by SHA is exact",
                HollowStore.classifySource(copiedDeep.toString(), group, "DeepLate")
                        == HollowStore.SourceMatch.EXACT);
        Path foreign = Files.createTempFile("ss-foreign-", ".tmp");
        Files.writeString(foreign, "not a jar");
        check("classify nested temp path is unverified",
                HollowStore.classifySource(foreign.toString(), group, "NestedLate")
                        == HollowStore.SourceMatch.UNVERIFIED);
        check("classify outer temp path is mismatch (hard gate)",
                HollowStore.classifySource(foreign.toString(), group, "OuterA")
                        == HollowStore.SourceMatch.MISMATCH);
        check("classify class outside group is mismatch",
                HollowStore.classifySource(group.path, group, "not/InGroup")
                        == HollowStore.SourceMatch.MISMATCH);
        check("sourceIsOuter rejects nested path",
                !HollowStore.sourceIsOuter("assets/fixture/libs/inner.jar", group));

        // persistMismatch：内嵌类临时解包路径放行（unverified），外层同样路径仍拒绝。
        Path extracted = Files.createTempDirectory("ss-extracted-");
        Files.write(extracted.resolve("NestedLate.class"), fixture.nestedLateBytes);
        try (URLClassLoader loader = new URLClassLoader(
                new URL[]{extracted.toUri().toURL()}, null)) {
            Class<?> nested = Class.forName("NestedLate", true, loader);
            HollowTargets.JarMember nestedMember = new HollowTargets.JarMember(
                    "assets/fixture/libs/inner.jar", "assets/fixture/libs/inner.jar",
                    inner.sha256, 1, List.of("NestedLate"), true);
            HollowTargets.JarMember outerMember = new HollowTargets.JarMember(
                    "", "C:/nonexistent/outer.jar", "0".repeat(64), 0, List.of(), false);
            HollowTargets.JarGroup nestedGroup = new HollowTargets.JarGroup(
                    "C:/nonexistent/outer.jar", "0".repeat(64),
                    List.of(outerMember, nestedMember));
            check("persist mismatch allows nested unverified source",
                    HollowStore.persistMismatch(nestedGroup, List.of("NestedLate"),
                            List.of(nested)) == null);
            HollowTargets.JarMember outerOnly = new HollowTargets.JarMember(
                    "", "C:/nonexistent/outer.jar", "0".repeat(64), 1,
                    List.of("NestedLate"), false);
            HollowTargets.JarGroup outerGroup = new HollowTargets.JarGroup(
                    "C:/nonexistent/outer.jar", "0".repeat(64), List.of(outerOnly));
            String outerMismatch = HollowStore.persistMismatch(outerGroup,
                    List.of("NestedLate"), List.of(nested));
            check("persist mismatch still refuses outer with temp source",
                    outerMismatch != null && outerMismatch.contains("action=refusePersist"));
        }

        List<String> diag = TargetPicker.diag(fixture.outer.toString(), null);
        String joined = String.join("\n", diag);
        check("diag reports outer + 2 nested", joined.contains("jars=3")
                && joined.contains("nested=2"));
        check("diag reports skipped count", joined.contains("skipped=2"));
        check("diag lists skipped versioned jar",
                joined.contains("skip nested META-INF/versions/9/versioned.jar reason=versioned-jar"));
        check("diag lists skipped empty jar",
                joined.contains("skip nested assets/fixture/libs/empty.jar reason=no-classes"));
        check("diag jar line carries identity", joined.contains("identity=nested:"));
        check("diag class lines carry identity column", joined.contains("identity=outer"));
        check("diag class lines carry sourceMatch column", joined.contains("sourceMatch="));
        check("diag class lines carry methods column", joined.contains("methods="));
        check("diag has four-metric summary",
                joined.contains("dispatch.diag discovered=6 eligible=4 rejected=2 missing=0"));
        check("diag rejects ctor-only class with reason",
                joined.contains("dispatch.diag reject class=OuterCtorOnly reason=no-methods"));
        check("diag no longer reports uncovered", !joined.contains("uncovered="));
    }

    /** 总个数 / 深度 / 单层大小上限：超限条目必须进 skipped 而不是静默丢。 */
    private static void skipLimitChecks() throws Exception {
        Fixture fixture = fixture();
        check("nested jar limits are bounded", HollowStore.MAX_NESTED_JARS == 8
                && HollowStore.MAX_NESTED_DEPTH == 4
                && HollowStore.MAX_NESTED_JAR_BYTES == 32L * 1024L * 1024L);

        Map<String, byte[]> many = new LinkedHashMap<>();
        for (int i = 0; i < 10; i++) {
            many.put("libs/n" + i + ".jar",
                    jarWithEntries(Map.of("N" + i + ".class", fixture.outerABytes)));
        }
        Path manyJar = fixture.dir.resolve("many.jar");
        writeJar(manyJar, many);
        HollowTargets.JarGroup manyGroup = HollowStore.scanGroup(manyJar.toString());
        check("total nested jar cap keeps 8", manyGroup != null
                && manyGroup.nestedCount() == HollowStore.MAX_NESTED_JARS);
        check("total nested jar cap reports too-many", countSkip(manyGroup, "too-many") == 2);

        byte[] level = jarWithClass(fixture.outerABytes);
        for (int i = 0; i < 5; i++) {
            level = jarWithBytes("nested/l" + (5 - i) + ".jar", level);
        }
        Path deepJar = fixture.dir.resolve("deep-chain.jar");
        Files.write(deepJar, level);
        HollowTargets.JarGroup deepGroup = HollowStore.scanGroup(deepJar.toString());
        check("depth cap keeps 4 levels", deepGroup != null
                && deepGroup.nestedCount() == HollowStore.MAX_NESTED_DEPTH);
        check("depth cap reports too-deep", countSkip(deepGroup, "too-deep") == 1);

        byte[] huge = new byte[(int) HollowStore.MAX_NESTED_JAR_BYTES + 1024];
        Path hugeJar = fixture.dir.resolve("huge-nested.jar");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("assets/huge.jar", huge);
        writeJar(hugeJar, entries);
        HollowTargets.JarGroup hugeGroup = HollowStore.scanGroup(hugeJar.toString());
        check("size cap reports too-large", hugeGroup != null
                && countSkip(hugeGroup, "too-large") == 1);
    }


    /** Java 侧 publish/clear 持久化写盘路径 + 写前 mismatch 拒绝（user.dir 指向临时目录）。 */
    private static void publishChecks() throws Exception {
        Fixture fixture = fixture();
        HollowTargets.JarGroup group = HollowStore.scanGroup(fixture.outer.toString());
        String oldUserDir = System.getProperty("user.dir");
        Path work = Files.createTempDirectory("ss-hollow-publish-");
        try (URLClassLoader loader = new URLClassLoader(
                new URL[]{fixture.outer.toUri().toURL()}, null)) {
            Class<?> loaded = Class.forName("FixtureLate", true, loader);
            try (HollowStore.Source source = HollowStore.Source.open(fixture.outer.toString())) {
                HollowStore.Generated generated = HollowStore.generate(source, "FixtureLate",
                        loader);
                check("publish fixture generated", generated != null);
                System.setProperty("user.dir", work.toString());
                HollowStore.PublishResult result = HollowStore.publish(group,
                        List.of(generated), false, true, List.of(loaded));
                check("publish with persist returns ok", result.ok && result.persisted);
                Path persist = work.resolve(HollowStore.RELATIVE_DIR).resolve("persist.tsv");
                Path active = work.resolve(HollowStore.RELATIVE_DIR).resolve("active.tsv");
                check("publish writes persist.tsv", Files.isRegularFile(persist));
                check("publish writes active.tsv", Files.isRegularFile(active));
                check("published persist validates", HollowTargets.validatePersist(
                        Files.readString(persist, StandardCharsets.UTF_8)) == null);
                check("published persist keeps jar group count",
                        HollowTargets.parsePersistNested(Files.readString(persist,
                                StandardCharsets.UTF_8)).size() == 2);

                HollowStore.Generated foreign = new HollowStore.Generated(
                        "HollowCoverageTest", generated.bytes, 1);
                HollowStore.PublishResult rejected = HollowStore.publish(group,
                        List.of(foreign), false, true, List.of(HollowCoverageTest.class));
                check("publish rejects foreign CodeSource", !rejected.ok && !rejected.persisted);
                check("publish mismatch leaves old persist intact",
                        Files.isRegularFile(persist));

                int removed = HollowStore.clearPersist();
                check("persist clear removes files", removed >= 1 && !Files.exists(persist));
                check("persist clear keeps active.tsv", Files.isRegularFile(active));
            } finally {
                if (oldUserDir == null) {
                    System.clearProperty("user.dir");
                } else {
                    System.setProperty("user.dir", oldUserDir);
                }
            }
        }
    }

    private static boolean acceptsOwnSource() {
        try {
            String source = TargetPicker.sourcePath(HollowCoverageTest.class);
            if (source == null) {
                return false;
            }
            HollowTargets.JarMember member = new HollowTargets.JarMember(
                    "", source, "0".repeat(64), 1, List.of(), false);
            HollowTargets.JarGroup group = new HollowTargets.JarGroup(
                    source, "0".repeat(64), List.of(member));
            return HollowStore.persistMismatch(group,
                    List.of("HollowCoverageTest"), List.of(HollowCoverageTest.class)) == null;
        } catch (Throwable throwable) {
            return false;
        }
    }

    private static boolean isEligible(TargetPicker.ClassVerdict verdict) {
        return verdict.reason == null && verdict.methods > 0;
    }

    private static byte[] compileClass(String className, String source) throws Exception {
        Path dir = Files.createTempDirectory("ss-verdict-");
        Path file = dir.resolve(className + ".java");
        Files.writeString(file, source);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler.run(null, null, null, "-encoding", "UTF-8", "-d", dir.toString(),
                file.toString()) != 0) {
            throw new IllegalStateException("verdict fixture compilation failed: " + className);
        }
        return Files.readAllBytes(dir.resolve(className + ".class"));
    }

    /** 编译一个只出现在字节里的 launch 服务实现（接口类本身不进目标 jar）。 */
    private static byte[] compileLaunchService() throws Exception {
        Path dir = Files.createTempDirectory("ss-launch-");
        Path api = dir.resolve("cpw/mods/modlauncher/api/ITransformationService.java");
        Files.createDirectories(api.getParent());
        Files.writeString(api, """
                package cpw.mods.modlauncher.api;
                public interface ITransformationService { }
                """);
        Path impl = dir.resolve("xform/LaunchService.java");
        Files.createDirectories(impl.getParent());
        Files.writeString(impl, """
                package xform;
                public class LaunchService
                        implements cpw.mods.modlauncher.api.ITransformationService {
                    public int run() { return 1; }
                }
                """);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler.run(null, null, null, "-encoding", "UTF-8", "-d", dir.toString(),
                api.toString(), impl.toString()) != 0) {
            throw new IllegalStateException("launch-service fixture compilation failed");
        }
        return Files.readAllBytes(dir.resolve("xform/LaunchService.class"));
    }

    private static HollowTargets.JarMember findMember(HollowTargets.JarGroup group, String rel) {
        for (HollowTargets.JarMember member : group.members) {
            if (rel.equals(member.relativePath)) {
                return member;
            }
        }
        return null;
    }

    // ---------- 合成夹具：外层 jar + 内嵌 jar + 内嵌的内嵌 jar ----------

    private static final class Fixture {
        Path dir;
        Path outer;
        byte[] innerBytes;
        byte[] deepBytes;
        byte[] nestedLateBytes;
        byte[] outerABytes;
    }

    private static Fixture buildFixture() throws Exception {
        Path dir = Files.createTempDirectory("ss-hollow-coverage-");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("OuterA", """
                public class OuterA {
                    public int value() { return 42; }
                }
                """);
        sources.put("FixtureLate", """
                public class FixtureLate {
                    public static int probe() { return 42; }
                }
                """);
        sources.put("OuterCtorOnly", """
                public class OuterCtorOnly {
                    public OuterCtorOnly() { }
                }
                """);
        sources.put("NestedLate", """
                public class NestedLate {
                    public static int probe() { return 42; }
                    public static String tag() { return "late"; }
                }
                """);
        sources.put("NestedCtorOnly", """
                public class NestedCtorOnly {
                    public NestedCtorOnly() { }
                }
                """);
        sources.put("DeepLate", """
                public class DeepLate {
                    public static int deep() { return 7; }
                }
                """);
        sources.put("VersionedOnly", """
                public class VersionedOnly {
                    public static int version() { return 9; }
                }
                """);
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            Files.writeString(dir.resolve(entry.getKey() + ".java"), entry.getValue());
        }
        List<String> arguments = new ArrayList<>(List.of("-encoding", "UTF-8",
                "-d", dir.toString()));
        for (String name : sources.keySet()) {
            arguments.add(dir.resolve(name + ".java").toString());
        }
        if (compiler.run(null, null, null, arguments.toArray(new String[0])) != 0) {
            throw new IllegalStateException("fixture compilation failed");
        }

        Fixture fixture = new Fixture();
        fixture.dir = dir;
        fixture.outerABytes = Files.readAllBytes(dir.resolve("OuterA.class"));
        fixture.nestedLateBytes = Files.readAllBytes(dir.resolve("NestedLate.class"));
        fixture.deepBytes = jarWithEntries(Map.of(
                "DeepLate.class", Files.readAllBytes(dir.resolve("DeepLate.class"))));
        fixture.innerBytes = jarWithEntries(Map.of(
                "NestedLate.class", Files.readAllBytes(dir.resolve("NestedLate.class")),
                "NestedCtorOnly.class", Files.readAllBytes(dir.resolve("NestedCtorOnly.class")),
                "nested/deep.jar", fixture.deepBytes));
        byte[] emptyBytes = jarWithEntries(Map.of());
        byte[] versionedBytes = jarWithEntries(Map.of(
                "VersionedOnly.class", Files.readAllBytes(dir.resolve("VersionedOnly.class"))));
        fixture.outer = dir.resolve("outer.jar");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("OuterA.class", fixture.outerABytes);
        entries.put("OuterCtorOnly.class", Files.readAllBytes(dir.resolve("OuterCtorOnly.class")));
        entries.put("FixtureLate.class", Files.readAllBytes(dir.resolve("FixtureLate.class")));
        entries.put("assets/fixture/libs/inner.jar", fixture.innerBytes);
        entries.put("assets/fixture/libs/empty.jar", emptyBytes);
        entries.put("META-INF/versions/9/versioned.jar", versionedBytes);
        writeJar(fixture.outer, entries);
        return fixture;
    }

    private static byte[] jarWithClass(byte[] classBytes) throws Exception {
        return jarWithEntries(Map.of("OuterA.class", classBytes));
    }

    private static byte[] jarWithBytes(String name, byte[] bytes) throws Exception {
        return jarWithEntries(Map.of(name, bytes));
    }

    private static byte[] jarWithEntries(Map<String, byte[]> entries) throws Exception {
        Path temp = Files.createTempFile("ss-nested-", ".jar");
        writeJar(temp, entries);
        return Files.readAllBytes(temp);
    }

    private static void writeJar(Path path, Map<String, byte[]> entries) throws Exception {
        try (OutputStream out = Files.newOutputStream(path);
             JarOutputStream jarOut = new JarOutputStream(out)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                JarEntry jarEntry = new JarEntry(entry.getKey());
                jarOut.putNextEntry(jarEntry);
                jarOut.write(entry.getValue());
                jarOut.closeEntry();
            }
        }
    }

    private static boolean hasSkip(HollowTargets.JarGroup group, String rel, String reason) {
        if (group == null) {
            return false;
        }
        for (HollowTargets.SkippedJar skipped : group.skipped) {
            if (rel.equals(skipped.relativePath) && reason.equals(skipped.reason)) {
                return true;
            }
        }
        return false;
    }

    private static int countSkip(HollowTargets.JarGroup group, String reason) {
        if (group == null) {
            return -1;
        }
        int count = 0;
        for (HollowTargets.SkippedJar skipped : group.skipped) {
            if (reason.equals(skipped.reason)) {
                count++;
            }
        }
        return count;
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
}
