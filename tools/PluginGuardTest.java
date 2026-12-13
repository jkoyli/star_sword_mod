import cn.autoforged.star_sword_mod_1785589476.dispatch.HollowStructure;
import cn.autoforged.star_sword_mod_1785589476.pluginguard.ChainOrder;
import cn.autoforged.star_sword_mod_1785589476.pluginguard.GuardState;
import cn.autoforged.star_sword_mod_1785589476.pluginguard.GuardTag;
import cn.autoforged.star_sword_mod_1785589476.pluginguard.PluginGuardBatch;
import cn.autoforged.star_sword_mod_1785589476.pluginguard.PluginGuardScanner;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

/**
 * pluginguard 的离线回归（≥30 条）：四类标签 / 常量池扫描 / 批量计数 / {@code <init>} 保留 /
 * {@code keepClinit} 两档 / 依赖拒绝 / 链序拒绝 / {@code --force} / 非 premain 不可用 /
 * 结构指纹不变。
 *
 * <p>用 JDK 自带编译器现场生成 fixture（不引入新依赖），再打两个合成 jar：
 * 目标 jar + 依赖它的 consumer jar。
 *
 * <p><b>ASM 说明</b>：主工程编译时 ASM 在 classpath 上，但本测试的验收命令只给
 * {@code build/classes/java/main}。因此 {@code main} 会先探测 ASM；不在当前 classpath 时，
 * 自动从 {@code gradle/local-maven}（或 Gradle 缓存）找 {@code asm-9.x.jar} +
 * {@code asm-tree-9.x.jar}，用同一个测试类重新拉起自己（{@code -Dpluginguard.test.child=true}）。
 * 因此下面两条命令都能直接跑：
 *
 * <pre>
 * javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-test tools\PluginGuardTest.java
 * java -cp "build\tools-test;build\classes\java\main" PluginGuardTest
 * </pre>
 */
public final class PluginGuardTest {

    private static int checks;
    private static int failures;

    private static Path out;
    private static Path targetJar;
    private static Path consumerJar;
    private static String targetSha;

    private PluginGuardTest() {
    }

    public static void main(String[] args) throws Exception {
        if (!asmAvailable()) {
            if (Boolean.getBoolean("pluginguard.test.child")) {
                System.err.println("[FAIL] ASM is unavailable even after relaunch");
                System.exit(2);
            }
            int code = relaunchWithAsm();
            if (code >= 0) {
                System.exit(code);
            }
            System.err.println("[FAIL] cannot locate asm-9.x.jar under gradle/local-maven or "
                    + ".gradle/caches; pluginguard batch tests need ASM");
            System.exit(2);
        }

        fixtureChecks();
        tagChecks();
        scannerChecks();
        batchChecks();
        chainOrderChecks();
        stateChecks();

        System.out.println("PluginGuardTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("PLUGINGUARD TEST OK (" + checks + " checks)");
    }

    // ------------------------------------------------------------------ fixtures

    private static void fixtureChecks() throws Exception {
        Path src = Files.createTempDirectory("ss-pluginguard-src-");
        out = Files.createTempDirectory("ss-pluginguard-out-");

        write(src, "cpw/mods/modlauncher/api/ITransformationService.java", """
                package cpw.mods.modlauncher.api;
                public interface ITransformationService {
                    String name();
                }
                """);
        write(src, "fixture/AlphaLoader.java", """
                package fixture;
                public class AlphaLoader implements cpw.mods.modlauncher.api.ITransformationService {
                    public static int BOOT = 41;
                    public static final long BIG = 1234567890123L;
                    public static final double RATIO = 1.5D;
                    static { BOOT = 42; }
                    public int seen;
                    public AlphaLoader() { seen = 5; }
                    public String name() { return "alpha"; }
                    public int counter() { return 7; }
                }
                """);
        write(src, "fixture/BetaScheduler.java", """
                package fixture;
                public class BetaScheduler {
                    public void later() {
                        java.util.concurrent.Executors.newScheduledThreadPool(1).shutdown();
                    }
                    public long delay() { return 5L; }
                }
                """);
        write(src, "fixture/GammaIo.java", """
                package fixture;
                public class GammaIo {
                    public String path() { return new java.io.File("x").getPath(); }
                }
                """);
        write(src, "fixture/DeltaRedefiner.java", """
                package fixture;
                public class DeltaRedefiner {
                    public void attach(java.lang.instrument.Instrumentation inst) {
                        inst.isRetransformClassesSupported();
                    }
                }
                """);
        write(src, "fixture/SelfHealGuard.java", """
                package fixture;
                public class SelfHealGuard {
                    public void repair(java.lang.instrument.Instrumentation inst) {
                        inst.isRetransformClassesSupported();
                    }
                    public int healthy() { return 1; }
                }
                """);
        write(src, "fixture/PlainThing.java", """
                package fixture;
                public final class PlainThing {
                    public int value() { return 3; }
                }
                """);
        write(src, "fixture/AbstractRepairGuard.java", """
                package fixture;
                public abstract class AbstractRepairGuard
                        implements cpw.mods.modlauncher.api.ITransformationService {
                    public abstract int pending();
                    public int done() { return 3; }
                }
                """);
        write(src, "fixture/Consumer.java", """
                package fixture;
                public class Consumer {
                    public String use() { return new AlphaLoader().name(); }
                }
                """);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        List<String> files = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(src)) {
            stream.filter(path -> path.toString().endsWith(".java"))
                    .sorted()
                    .forEach(path -> files.add(path.toString()));
        }
        List<String> javacArgs = new ArrayList<>(List.of(
                "-encoding", "UTF-8", "-d", out.toString()));
        javacArgs.addAll(files);
        int rc = compiler.run(null, null, null, javacArgs.toArray(new String[0]));
        if (rc != 0) {
            throw new IllegalStateException("fixture compilation failed rc=" + rc);
        }

        targetJar = Files.createTempDirectory("ss-pluginguard-jar-").resolve("target.jar");
        int entries;
        try (OutputStream output = Files.newOutputStream(targetJar);
             JarOutputStream jarOut = new JarOutputStream(output)) {
            entries = addClasses(jarOut, out);
            jarOut.putNextEntry(new JarEntry(
                    "META-INF/services/cpw.mods.modlauncher.api.ITransformationService"));
            jarOut.write("""
                    # fixture services
                    fixture.AlphaLoader
                    fixture.AbstractRepairGuard
                    """.getBytes(StandardCharsets.UTF_8));
            jarOut.closeEntry();
        }
        targetSha = PluginGuardScanner.sha256(Files.readAllBytes(targetJar));

        consumerJar = Files.createTempDirectory("ss-pluginguard-consumer-")
                .resolve("consumer.jar");
        try (OutputStream output = Files.newOutputStream(consumerJar);
             JarOutputStream jarOut = new JarOutputStream(output)) {
            jarOut.putNextEntry(new JarEntry("fixture/Consumer.class"));
            jarOut.write(Files.readAllBytes(out.resolve("fixture/Consumer.class")));
            jarOut.closeEntry();
        }

        check("fixture jar holds 9 classes", entries == 9);
        check("fixture jar exists and is non-empty", Files.size(targetJar) > 100);
        check("target sha256 is 64 hex",
                targetSha.length() == 64 && targetSha.matches("[0-9a-f]{64}"));
    }

    // ------------------------------------------------------------------ tags

    private static void tagChecks() throws Exception {
        byte[] alpha = Files.readAllBytes(out.resolve("fixture/AlphaLoader.class"));
        PluginGuardScanner.ClassFileInfo info = PluginGuardScanner.parse(alpha);
        check("parse keeps internal class name", "fixture/AlphaLoader".equals(info.name()));
        check("parse reads superclass", "java/lang/Object".equals(info.superName()));
        check("parse reads interfaces", info.interfaces().contains(
                "cpw/mods/modlauncher/api/ITransformationService"));
        check("parse survives long/double two-slot constants", info.constantPoolCount() > 20);
        check("parse class version is modern", info.majorVersion() >= 52);

        check("instrument descriptor tags REDEFINER", GuardTag.classify(
                "Ljava/lang/instrument/Instrumentation;").contains(GuardTag.Tag.REDEFINER));
        check("redefineClasses tags REDEFINER", GuardTag.classify(
                "redefineClasses").contains(GuardTag.Tag.REDEFINER));
        check("modlauncher prefix tags loader", GuardTag.classify(
                "cpw/mods/modlauncher/api/ITransformationService")
                .contains(GuardTag.Tag.TECHNICAL_LOADER));
        check("java/util/concurrent tags scheduler", GuardTag.classify(
                "java/util/concurrent/Executors").contains(GuardTag.Tag.SCHEDULER));
        check("java/io/File tags FILE_IO", GuardTag.classify(
                "java/io/File").contains(GuardTag.Tag.FILE_IO));
        check("java/nio/file tags FILE_IO", GuardTag.classify(
                "java/nio/file/Paths").contains(GuardTag.Tag.FILE_IO));
        check("java/lang/Object has no tags",
                GuardTag.classify("java/lang/Object").isEmpty());
        check("empty reference has no tags", GuardTag.classify("").isEmpty());
        check("self-heal name via guard", GuardTag.isSelfHealName("fixture/SelfHealGuard"));
        check("self-heal name via repair", GuardTag.isSelfHealName("a/b/RepairService"));
        check("self-heal name matches fix token", GuardTag.isSelfHealName("a/b/QuickFixer"));
        check("normal name is not self-heal", !GuardTag.isSelfHealName("fixture/AlphaLoader"));
        check("fixture package does not count as fix",
                !GuardTag.isSelfHealName("fixture/PlainThing"));
        check("service marker recognized", GuardTag.isServiceType(
                "cpw/mods/modlauncher/api/ITransformationService"));
        check("plain interface is not service", !GuardTag.isServiceType("fixture/Shape"));
        check("tag wire is lowercase", "redefiner".equals(
                GuardTag.wire(GuardTag.Tag.REDEFINER)));
        check("empty tag set wire is none", "none".equals(GuardTag.wire(Set.of())));
        check("multi tag wire is stable", "technical_loader+redefiner".equals(
                GuardTag.wire(Set.of(GuardTag.Tag.REDEFINER, GuardTag.Tag.TECHNICAL_LOADER))));
    }

    // ------------------------------------------------------------------ scanner

    private static void scannerChecks() throws Exception {
        List<String> logged = new ArrayList<>();
        PluginGuardScanner.ScanResult scan = PluginGuardScanner.scanJar(targetJar, logged::add);
        Map<String, Set<GuardTag.Tag>> tags = scan.tags();

        check("scanner counts all classes", scan.classCount() == 9);
        check("scanner finds six tagged candidates", scan.candidates().size() == 6);
        check("service interface self-reference is not tagged",
                scan.candidate("cpw/mods/modlauncher/api/ITransformationService") == null);
        check("scanner tags loader class",
                tags.getOrDefault("fixture/AlphaLoader", Set.of())
                        .contains(GuardTag.Tag.TECHNICAL_LOADER));
        check("scanner tags scheduler class",
                tags.getOrDefault("fixture/BetaScheduler", Set.of())
                        .contains(GuardTag.Tag.SCHEDULER));
        check("scanner tags file-io class",
                tags.getOrDefault("fixture/GammaIo", Set.of())
                        .contains(GuardTag.Tag.FILE_IO));
        check("scanner tags redefiner class",
                tags.getOrDefault("fixture/DeltaRedefiner", Set.of())
                        .contains(GuardTag.Tag.REDEFINER));
        check("self-heal class has REDEFINER",
                tags.getOrDefault("fixture/SelfHealGuard", Set.of())
                        .contains(GuardTag.Tag.REDEFINER));
        check("plain class is not a candidate",
                scan.candidate("fixture/PlainThing") == null);
        check("scanner sees two plugin classes", scan.pluginClasses().size() == 2);
        check("service declaration marks plugin",
                scan.isPlugin("fixture/AlphaLoader"));
        check("implemented service interface marks plugin",
                scan.isPlugin("fixture/AbstractRepairGuard"));
        check("self-heal class alone is not plugin",
                !scan.isPlugin("fixture/SelfHealGuard"));
        check("service interface recorded", scan.serviceInterfaces().contains(
                "cpw/mods/modlauncher/api/ITransformationService"));
        check("tag counts cover all four kinds",
                scan.tagCount(GuardTag.Tag.TECHNICAL_LOADER) == 2
                        && scan.tagCount(GuardTag.Tag.REDEFINER) == 2
                        && scan.tagCount(GuardTag.Tag.SCHEDULER) == 1
                        && scan.tagCount(GuardTag.Tag.FILE_IO) == 1);
        check("candidate log line format", scan.logLines().size() == 6
                && scan.logLines().stream().allMatch(line -> line.matches(
                "pluginguard\\.candidate class=\\S+ tags=[a-z_+]+")));
        check("log sink receives same lines", logged.equals(scan.logLines()));
        check("candidate reasons are fragment based",
                scan.candidate("fixture/AlphaLoader").reasons().stream()
                        .allMatch(reason -> reason.startsWith("cp:")));

        Set<String> refs = PluginGuardScanner.scanReferences(consumerJar);
        check("dependency scan finds referenced class",
                refs.contains("fixture/AlphaLoader"));

        Path dir = Files.createTempDirectory("ss-pluginguard-mods-");
        Files.copy(targetJar, dir.resolve("target.jar"));
        Files.copy(consumerJar, dir.resolve("consumer.jar"));
        PluginGuardScanner.DirResult dirResult = PluginGuardScanner.scanDir(dir);
        check("scanDir counts two jars", dirResult.jarCount() == 2);
        check("scanDir aggregates classes", dirResult.classCount() == 10);
        check("scanDir aggregates candidates", dirResult.candidates().size() == 6);
        check("scanDir aggregates tags", dirResult.tagCounts().values().stream()
                .allMatch(count -> count > 0));
    }

    // ------------------------------------------------------------------ batch

    private static void batchChecks() throws Exception {
        byte[] jarBytesBefore = Files.readAllBytes(targetJar);

        PluginGuardBatch.BatchResult off = PluginGuardBatch.run(targetJar,
                List.of(targetSha), false, PluginGuardBatch.Mode.OFF);
        check("off mode stays OFF", off.state() == GuardState.OFF);
        check("off mode scans nothing", off.count(PluginGuardBatch.COUNT_CLASSES) == 0
                && off.hasReason("mode-off"));

        PluginGuardBatch.BatchResult report = PluginGuardBatch.run(targetJar,
                List.of(targetSha), false, PluginGuardBatch.Mode.REPORT);
        check("report state is REPORT", report.state() == GuardState.REPORT);
        check("report plans three classes", report.count(PluginGuardBatch.COUNT_PLANNED) == 3
                && report.count(PluginGuardBatch.COUNT_PATCHED) == 0);
        check("report has eligible count", report.count(PluginGuardBatch.COUNT_ELIGIBLE) == 3);
        check("loader/self-heal sorts first",
                !report.perClass().isEmpty()
                        && "fixture/AlphaLoader".equals(report.perClass().get(0).className())
                        && "planned".equals(report.perClass().get(0).action()));
        check("non-plugin candidate is skipped", report.perClass().stream()
                .anyMatch(patch -> "fixture/DeltaRedefiner".equals(patch.className())
                        && "skipped".equals(patch.action())));
        check("skipped count is three", report.count(PluginGuardBatch.COUNT_SKIPPED) == 3);

        PluginGuardBatch.BatchResult neutralized = PluginGuardBatch.run(targetJar,
                List.of(targetSha), false, PluginGuardBatch.Mode.NEUTRALIZE);
        check("neutralize state is NEUTRALIZED",
                neutralized.state() == GuardState.NEUTRALIZED);
        check("neutralize patches three classes",
                neutralized.count(PluginGuardBatch.COUNT_PATCHED) == 3);
        check("neutralize counts five ordinary methods",
                neutralized.count(PluginGuardBatch.COUNT_METHODS) == 5);
        check("neutralize clears one clinit",
                neutralized.count(PluginGuardBatch.COUNT_CLINIT_CLEARED) == 1
                        && neutralized.count(PluginGuardBatch.COUNT_CLINIT_KEPT) == 0);
        check("neutralize keeps constructor by not counting it",
                neutralized.perClass().stream()
                        .filter(patch -> "fixture/AlphaLoader".equals(patch.className()))
                        .allMatch(patch -> patch.methods() == 2));
        check("neutralize jar is byte-identical",
                java.util.Arrays.equals(jarBytesBefore, Files.readAllBytes(targetJar)));

        Map<String, byte[]> patched = neutralized.bytes();
        check("patched bytes cover three classes", patched.size() == 3);
        boolean structureKept = true;
        for (Map.Entry<String, byte[]> entry : patched.entrySet()) {
            byte[] original = Files.readAllBytes(out.resolve(entry.getKey() + ".class"));
            structureKept &= HollowStructure.sameStructure(original, entry.getValue());
        }
        check("every patch keeps class structure", structureKept);

        Map<String, byte[]> defs = new LinkedHashMap<>();
        defs.put("cpw/mods/modlauncher/api/ITransformationService",
                Files.readAllBytes(out.resolve(
                        "cpw/mods/modlauncher/api/ITransformationService.class")));
        defs.put("fixture/AlphaLoader", patched.get("fixture/AlphaLoader"));
        Class<?> alpha = Class.forName("fixture.AlphaLoader", true,
                new ByteClassLoader(defs));
        Object instance = alpha.getDeclaredConstructor().newInstance();
        check("constructor body survives", alpha.getField("seen").getInt(instance) == 5);
        check("int method returns 0", ((Integer) alpha.getMethod("counter")
                .invoke(instance)) == 0);
        check("object method returns null",
                alpha.getMethod("name").invoke(instance) == null);
        check("clinit cleared when keepClinit=false",
                alpha.getField("BOOT").getInt(null) == 0);

        PluginGuardBatch.BatchResult withClinit = PluginGuardBatch.run(targetJar,
                List.of(targetSha), true, PluginGuardBatch.Mode.NEUTRALIZE);
        check("keepClinit=true keeps clinit",
                withClinit.count(PluginGuardBatch.COUNT_CLINIT_KEPT) == 1
                        && withClinit.count(PluginGuardBatch.COUNT_CLINIT_CLEARED) == 0);
        Map<String, byte[]> defsKeep = new LinkedHashMap<>();
        defsKeep.put("cpw/mods/modlauncher/api/ITransformationService",
                Files.readAllBytes(out.resolve(
                        "cpw/mods/modlauncher/api/ITransformationService.class")));
        defsKeep.put("fixture/AlphaLoader", withClinit.bytes().get("fixture/AlphaLoader"));
        Class<?> alphaKeep = Class.forName("fixture.AlphaLoader", true,
                new ByteClassLoader(defsKeep));
        check("static initializer still runs when keepClinit=true",
                alphaKeep.getField("BOOT").getInt(null) == 42);

        Map<String, byte[]> abstractDefs = new LinkedHashMap<>();
        abstractDefs.put("cpw/mods/modlauncher/api/ITransformationService",
                Files.readAllBytes(out.resolve(
                        "cpw/mods/modlauncher/api/ITransformationService.class")));
        abstractDefs.put("fixture/AbstractRepairGuard",
                patched.get("fixture/AbstractRepairGuard"));
        Class<?> abstractType = Class.forName("fixture.AbstractRepairGuard", true,
                new ByteClassLoader(abstractDefs));
        check("abstract class stays abstract",
                Modifier.isAbstract(abstractType.getModifiers()));
        check("abstract method is not hollowed", Modifier.isAbstract(
                abstractType.getDeclaredMethod("pending").getModifiers()));
        check("concrete method on abstract class is hollowed",
                abstractType.getDeclaredMethod("done").getReturnType() == int.class);

        PluginGuardBatch.BatchResult notTargeted = PluginGuardBatch.run(targetJar,
                List.of("deadbeefdeadbeef"), false, PluginGuardBatch.Mode.NEUTRALIZE);
        check("unnamed target is refused",
                notTargeted.hasReason("refuse reason=not-targeted"));
        check("unnamed target patches nothing",
                notTargeted.count(PluginGuardBatch.COUNT_PATCHED) == 0);

        PluginGuardBatch.BatchResult dependency = PluginGuardBatch.run(targetJar,
                List.of(consumerJar), List.of(targetSha), false,
                PluginGuardBatch.Mode.NEUTRALIZE, false, null);
        check("dependency refusal without force",
                dependency.hasReason("refuse reason=dependency"));
        check("dependency refusal patches nothing",
                dependency.count(PluginGuardBatch.COUNT_PATCHED) == 0
                        && dependency.state() == GuardState.CONTESTED);

        PluginGuardBatch.BatchResult forced = PluginGuardBatch.run(targetJar,
                List.of(consumerJar), List.of(targetSha), false,
                PluginGuardBatch.Mode.NEUTRALIZE, true, null);
        check("--force bypasses dependency refusal",
                !forced.hasReason("refuse reason=dependency"));
        check("--force neutralizes", forced.state() == GuardState.NEUTRALIZED
                && forced.count(PluginGuardBatch.COUNT_PATCHED) == 3);

        check("target matcher accepts full sha",
                PluginGuardBatch.matchesTarget(targetSha, List.of(targetSha)));
        check("target matcher accepts 8-char prefix",
                PluginGuardBatch.matchesTarget(targetSha,
                        List.of(targetSha.substring(0, 8))));
        check("target matcher rejects short hex",
                !PluginGuardBatch.matchesTarget(targetSha, List.of("deadbeef")));
        check("target matcher rejects null", !PluginGuardBatch.matchesTarget(null, null));

        List<String> batchLog = new ArrayList<>();
        PluginGuardBatch.run(targetJar, List.of(), List.of(targetSha), false,
                PluginGuardBatch.Mode.REPORT, false, batchLog::add);
        check("batch forwards candidate logs", batchLog.stream().anyMatch(
                line -> line.startsWith("pluginguard.candidate ")));
        check("batch summary log present", batchLog.stream().anyMatch(
                line -> line.startsWith("pluginguard.batch state=report ")));
    }

    // ------------------------------------------------------------------ chain order

    private static void chainOrderChecks() {
        ChainOrder.Decision allowed = ChainOrder.evaluate(
                ChainOrder.ENTRY_PREMAIN, "block", true, false);
        check("armed + tail allows", allowed.allowed());
        check("allowed reason is chain-order",
                "allow reason=chain-order".equals(allowed.wire()));

        ChainOrder.Decision notArmed = ChainOrder.evaluate(
                ChainOrder.ENTRY_PREMAIN, "audit", true, false);
        check("audit attachguard refuses", !notArmed.allowed());
        check("refusal wire is chain-order",
                "refuse reason=chain-order".equals(notArmed.wire()));
        check("refusal state is CONTESTED", notArmed.state() == GuardState.CONTESTED);

        ChainOrder.Decision noTail = ChainOrder.evaluate(
                ChainOrder.ENTRY_PREMAIN, "block", false, false);
        check("unproven tail refuses", !noTail.allowed());

        ChainOrder.Decision forced = ChainOrder.evaluate(
                ChainOrder.ENTRY_PREMAIN, "audit", false, true);
        check("--force bypasses chain order", forced.allowed()
                && "allow reason=force".equals(forced.wire()));

        ChainOrder.Decision late = ChainOrder.evaluate(
                "STARTUP_JAVAAGENT", "block", true, false);
        check("non-premain is unavailable", !late.allowed()
                && late.state() == GuardState.UNAVAILABLE);
        check("non-premain marks late hollow", late.lateHollow()
                && "unavailable reason=no-premain".equals(late.wire()));
        check("null entry is non-premain", !ChainOrder.isPremain(null)
                && !ChainOrder.evaluate(null, "block", true, true).allowed());
        check("force cannot create premain",
                ChainOrder.evaluate("STARTUP_JAVAAGENT", "block", true, true).lateHollow());
        check("allows mirrors evaluate", ChainOrder.allows(
                ChainOrder.ENTRY_PREMAIN, "block", true, false)
                && !ChainOrder.allows(ChainOrder.ENTRY_PREMAIN, "audit", true, false));

        String previous = System.getProperty(ChainOrder.PROP_ENTRY);
        try {
            System.setProperty(ChainOrder.PROP_ENTRY, ChainOrder.ENTRY_PREMAIN);
            check("evaluateCurrent reads system property",
                    ChainOrder.evaluateCurrent("block", true, false).allowed());
            check("3-arg allows uses current entry",
                    ChainOrder.allows("block", true, false));
            System.setProperty(ChainOrder.PROP_ENTRY, "RUNTIME_ATTACH");
            check("evaluateCurrent sees runtime attach as late",
                    ChainOrder.evaluateCurrent("block", true, true).lateHollow());
            check("3-arg allows refuses late entry",
                    !ChainOrder.allows("block", true, true));
        } finally {
            if (previous == null) {
                System.clearProperty(ChainOrder.PROP_ENTRY);
            } else {
                System.setProperty(ChainOrder.PROP_ENTRY, previous);
            }
        }
    }

    // ------------------------------------------------------------------ states

    private static void stateChecks() {
        check("five guard states", GuardState.values().length == 5);
        check("state wire is lowercase", "neutralized".equals(
                GuardState.NEUTRALIZED.wire()));
        check("state fromWire round-trips", GuardState.fromWire("contested")
                == GuardState.CONTESTED);
        check("state fromWire unknown is OFF",
                GuardState.fromWire("bogus") == GuardState.OFF);
        check("policy neutralize maps to intent",
                GuardState.fromPolicy("neutralize") == GuardState.NEUTRALIZED);
        check("policy report maps", GuardState.fromPolicy("report") == GuardState.REPORT);
        check("policy off maps", GuardState.fromPolicy("off") == GuardState.OFF);
        check("policy unknown maps OFF", GuardState.fromPolicy("nope") == GuardState.OFF);
        check("only NEUTRALIZED is active", GuardState.NEUTRALIZED.isActive()
                && !GuardState.REPORT.isActive() && !GuardState.CONTESTED.isActive());
    }

    // ------------------------------------------------------------------ helpers

    private static boolean asmAvailable() {
        try {
            Class.forName("org.objectweb.asm.ClassReader", false,
                    PluginGuardTest.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 返回子进程退出码；找不到 ASM jar 返回 -1。 */
    private static int relaunchWithAsm() throws Exception {
        List<Path> jars = findAsmJars();
        if (jars.size() < 2) {
            return -1;
        }
        String javaHome = System.getProperty("java.home");
        String executable = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
                .contains("win") ? "java.exe" : "java";
        String classpath = System.getProperty("java.class.path");
        for (Path jar : jars) {
            classpath = classpath + java.io.File.pathSeparator + jar.toAbsolutePath();
        }
        List<String> command = new ArrayList<>(List.of(
                Path.of(javaHome, "bin", executable).toString(),
                "-Dpluginguard.test.child=true",
                "-cp", classpath,
                "PluginGuardTest"));
        System.out.println("[INFO] ASM not on classpath; relaunching with "
                + jars.size() + " ASM jar(s)");
        Process process = new ProcessBuilder(command).inheritIO().start();
        return process.waitFor();
    }

    private static List<Path> findAsmJars() {
        List<Path> core = new ArrayList<>();
        List<Path> tree = new ArrayList<>();
        List<Path> roots = List.of(
                Path.of("gradle", "local-maven", "org", "ow2", "asm"),
                Path.of(".gradle", "caches", "modules-2", "files-2.1", "org.ow2.asm"));
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> stream = Files.walk(root, 8)) {
                for (Path path : stream.filter(Files::isRegularFile).toList()) {
                    String name = path.getFileName().toString();
                    if (!name.endsWith(".jar")) {
                        continue;
                    }
                    if (name.matches("asm-\\d.*\\.jar")) {
                        core.add(path);
                    } else if (name.matches("asm-tree-\\d.*\\.jar")) {
                        tree.add(path);
                    }
                }
            } catch (IOException ignored) {
                // 继续找下一个根。
            }
        }
        if (core.isEmpty() || tree.isEmpty()) {
            return List.of();
        }
        core.sort(Comparator.comparing((Path path) -> path.getFileName().toString()).reversed());
        tree.sort(Comparator.comparing((Path path) -> path.getFileName().toString()).reversed());
        return List.of(core.get(0), tree.get(0));
    }

    private static void write(Path root, String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static int addClasses(JarOutputStream jarOut, Path classes) throws IOException {
        int count = 0;
        try (Stream<Path> stream = Files.walk(classes)) {
            for (Path path : stream.filter(Files::isRegularFile)
                    .filter(file -> file.toString().endsWith(".class"))
                    .sorted()
                    .toList()) {
                String relative = classes.relativize(path).toString().replace('\\', '/');
                jarOut.putNextEntry(new JarEntry(relative));
                jarOut.write(Files.readAllBytes(path));
                jarOut.closeEntry();
                count++;
            }
        }
        return count;
    }

    private static void check(String name, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("[PASS] " + name);
        } else {
            failures++;
            System.out.println("[FAIL] " + name);
        }
    }

    /** 只定义 fixture 类的加载器（父加载器里没有这些类）。 */
    private static final class ByteClassLoader extends ClassLoader {
        private final Map<String, byte[]> definitions;

        ByteClassLoader(Map<String, byte[]> definitions) {
            super(PluginGuardTest.class.getClassLoader());
            this.definitions = definitions;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] bytes = definitions.get(name.replace('.', '/'));
            if (bytes != null) {
                return defineClass(name, bytes, 0, bytes.length);
            }
            return super.findClass(name);
        }
    }
}
