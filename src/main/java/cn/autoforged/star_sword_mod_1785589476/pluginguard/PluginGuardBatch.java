package cn.autoforged.star_sword_mod_1785589476.pluginguard;

import cn.autoforged.star_sword_mod_1785589476.dispatch.HollowStructure;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 关闭抢跑者的<b>原子批量处置</b>：一次只处理一个被点名 SHA-256 的 jar。
 *
 * <p>流程（任何一步失败都不写盘，字节只留在内存里）：
 * <ol>
 *   <li>模式 {@code off} ⇒ {@link GuardState#OFF}，不扫描；</li>
 *   <li>neutralize 必须点名目标 SHA-256，否则 {@code refuse reason=not-targeted}；</li>
 *   <li>{@link PluginGuardScanner} 找出插件型类 + auto-selfheal 候选（类名含
 *       selfheal/repair/fix/guard 且引用 instrument/redefine）；</li>
 *   <li>依赖检查：目标类被其它 jar 常量池引用且没有 {@code --force} ⇒
 *       {@code refuse reason=dependency}；</li>
 *   <li>排序 loader/自愈类优先，逐个用 ASM 把方法体改成默认返回：
 *       {@code <init>} 保留，{@code <clinit>} 由 {@code keepClinit} 控制，
 *       abstract/native 跳过；</li>
 *   <li>每个产出都过 {@link HollowStructure#sameStructure}，结构变了就判失败并整批
 *       {@link GuardState#CONTESTED}。</li>
 * </ol>
 *
 * <p>“真实写字节”只发生在内存：{@link BatchResult#bytes()} 是给上层 transformer /
 * redefine 用的预览，本类从不改目标 jar。
 */
public final class PluginGuardBatch {

    /** 批量处置模式；与 {@code PolicyCatalog} 的 pluginguard 档位一一对应。 */
    public enum Mode {
        OFF,
        REPORT,
        NEUTRALIZE;

        public static Mode fromPolicy(String value) {
            if (value == null) {
                return OFF;
            }
            return switch (value.strip().toLowerCase(Locale.ROOT)) {
                case "neutralize" -> NEUTRALIZE;
                case "report" -> REPORT;
                default -> OFF;
            };
        }
    }

    /** 计数键（稳定，日志/diag 直接用）。 */
    public static final String COUNT_CLASSES = "classes";
    public static final String COUNT_PLUGIN = "plugin";
    public static final String COUNT_ELIGIBLE = "eligible";
    public static final String COUNT_PATCHED = "patched";
    public static final String COUNT_PLANNED = "planned";
    public static final String COUNT_SKIPPED = "skipped";
    public static final String COUNT_FAILED = "failed";
    public static final String COUNT_METHODS = "methods";
    public static final String COUNT_CLINIT_CLEARED = "clinitCleared";
    public static final String COUNT_CLINIT_KEPT = "clinitKept";

    private PluginGuardBatch() {
    }

    /** 便捷入口：不检查其它 jar、不许 force。 */
    public static BatchResult run(Path jar, List<String> targetSha256, boolean keepClinit,
                                  Mode mode) {
        return run(jar, List.of(), targetSha256, keepClinit, mode, false, null);
    }

    /** 便捷入口：带 force，不检查其它 jar。 */
    public static BatchResult run(Path jar, List<String> targetSha256, boolean keepClinit,
                                  Mode mode, boolean force) {
        return run(jar, List.of(), targetSha256, keepClinit, mode, force, null);
    }

    /** 便捷入口：检查同目录其它 jar 的依赖引用。 */
    public static BatchResult runInDir(Path jar, Path modsDir, List<String> targetSha256,
                                       boolean keepClinit, Mode mode, boolean force) {
        return run(jar, siblingJars(jar, modsDir), targetSha256, keepClinit, mode, force, null);
    }

    /** 核心入口。 */
    public static BatchResult run(Path jar, List<Path> otherJars, List<String> targetSha256,
                                  boolean keepClinit, Mode mode, boolean force) {
        return run(jar, otherJars, targetSha256, keepClinit, mode, force, null);
    }

    /**
     * 核心入口。
     *
     * @param jar         目标 jar（只读）
     * @param otherJars   同目录其它 jar（依赖证据；可为空）
     * @param targetSha256 管理员点名的 SHA-256 列表（完整 64 位或 ≥8 位前缀）
     * @param keepClinit  true = 保留 {@code <clinit>}；false（默认姿态）= 清成 RETURN
     * @param mode        off / report / neutralize
     * @param force       绕过依赖拒绝（链序前提另见 {@link ChainOrder}）
     * @param log         日志接收器（候选行 + 处置行）；null = 不打印
     */
    public static BatchResult run(Path jar, List<Path> otherJars, List<String> targetSha256,
                                  boolean keepClinit, Mode mode, boolean force,
                                  Consumer<String> log) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String key : List.of(COUNT_CLASSES, COUNT_PLUGIN, COUNT_ELIGIBLE, COUNT_PATCHED,
                COUNT_PLANNED, COUNT_SKIPPED, COUNT_FAILED, COUNT_METHODS,
                COUNT_CLINIT_CLEARED, COUNT_CLINIT_KEPT)) {
            counts.put(key, 0);
        }
        List<ClassPatch> perClass = new ArrayList<>();
        List<String> reasons = new ArrayList<>();
        List<String> logLines = new ArrayList<>();
        Map<String, byte[]> bytes = new LinkedHashMap<>();
        Mode effectiveMode = mode == null ? Mode.OFF : mode;

        if (effectiveMode == Mode.OFF) {
            reasons.add("mode-off");
            return finish(jar, "", GuardState.OFF, counts, perClass, reasons, bytes, logLines, log);
        }
        if (jar == null || !Files.isRegularFile(jar)) {
            reasons.add("refuse reason=missing-jar");
            return finish(jar, "", GuardState.UNAVAILABLE, counts, perClass, reasons, bytes,
                    logLines, log);
        }

        String sha256;
        try {
            sha256 = PluginGuardScanner.sha256(Files.readAllBytes(jar));
        } catch (IOException io) {
            reasons.add("refuse reason=read-failed detail=" + io.getMessage());
            return finish(jar, "", GuardState.UNAVAILABLE, counts, perClass, reasons, bytes,
                    logLines, log);
        }

        if (!matchesTarget(sha256, targetSha256)) {
            reasons.add("refuse reason=not-targeted sha=" + sha256);
            return finish(jar, sha256, GuardState.CONTESTED, counts, perClass, reasons, bytes,
                    logLines, log);
        }

        PluginGuardScanner.ScanResult scan;
        try {
            scan = PluginGuardScanner.scanJar(jar, line -> {
                logLines.add(line);
                if (log != null) {
                    log.accept(line);
                }
            });
        } catch (IOException io) {
            reasons.add("refuse reason=scan-failed detail=" + io.getMessage());
            return finish(jar, sha256, GuardState.UNAVAILABLE, counts, perClass, reasons, bytes,
                    logLines, log);
        }
        counts.put(COUNT_CLASSES, scan.classCount());
        counts.put(COUNT_PLUGIN, scan.pluginClasses().size());

        List<Selected> selected = select(scan);
        counts.put(COUNT_ELIGIBLE, selected.size());

        // 依赖拒绝：目标类被别的 jar 的常量池引用 ⇒ 中和它会让别人 NoClassDefFoundError。
        Set<String> plannedNames = new LinkedHashSet<>();
        for (Selected item : selected) {
            plannedNames.add(item.candidate.className());
        }
        List<String> dependents = dependents(otherJars, jar, plannedNames);
        if (!dependents.isEmpty() && !force) {
            reasons.add("refuse reason=dependency detail=" + String.join(",", dependents));
            for (String name : plannedNames) {
                perClass.add(new ClassPatch(name, scan.tags(name), "skipped", 0, false,
                        "dependency"));
                counts.merge(COUNT_SKIPPED, 1, Integer::sum);
            }
            return finish(jar, sha256, GuardState.CONTESTED, counts, perClass, reasons, bytes,
                    logLines, log);
        }

        int patched = 0;
        int failed = 0;
        for (Selected item : selected) {
            String name = item.candidate.className();
            byte[] original;
            try {
                original = PluginGuardScanner.readClassBytes(jar, name);
            } catch (IOException io) {
                original = null;
            }
            if (original == null) {
                failed++;
                perClass.add(new ClassPatch(name, item.candidate.tags(), "failed", 0, false,
                        "bytes-missing"));
                reasons.add("class-failure class=" + name + " reason=bytes-missing");
                continue;
            }
            PatchOutcome outcome = patchClass(original, keepClinit);
            if (!outcome.ok) {
                if (outcome.skipped) {
                    counts.merge(COUNT_SKIPPED, 1, Integer::sum);
                    perClass.add(new ClassPatch(name, item.candidate.tags(), "skipped", 0,
                            false, outcome.reason));
                } else {
                    failed++;
                    perClass.add(new ClassPatch(name, item.candidate.tags(), "failed", 0,
                            false, outcome.reason));
                    reasons.add("class-failure class=" + name + " reason=" + outcome.reason);
                }
                continue;
            }
            counts.merge(COUNT_METHODS, outcome.methods, Integer::sum);
            if (outcome.clinitCleared) {
                counts.merge(COUNT_CLINIT_CLEARED, 1, Integer::sum);
            }
            if (outcome.clinitKept) {
                counts.merge(COUNT_CLINIT_KEPT, 1, Integer::sum);
            }
            if (effectiveMode == Mode.NEUTRALIZE) {
                patched++;
                counts.merge(COUNT_PATCHED, 1, Integer::sum);
                bytes.put(name, outcome.bytes);
                perClass.add(new ClassPatch(name, item.candidate.tags(), "patched",
                        outcome.methods, outcome.clinitCleared, "ok"));
            } else {
                counts.merge(COUNT_PLANNED, 1, Integer::sum);
                bytes.put(name, outcome.bytes);
                perClass.add(new ClassPatch(name, item.candidate.tags(), "planned",
                        outcome.methods, outcome.clinitCleared, "ok"));
            }
        }

        // 未选中的类也进 perClass（action=skipped），保证“全类清单可解释”。
        for (GuardTag.Candidate candidate : scan.candidates()) {
            if (plannedNames.contains(candidate.className())) {
                continue;
            }
            perClass.add(new ClassPatch(candidate.className(), candidate.tags(), "skipped", 0,
                    false, "not-plugin-or-selfheal"));
            counts.merge(COUNT_SKIPPED, 1, Integer::sum);
        }
        for (String plugin : scan.pluginClasses()) {
            if (plannedNames.contains(plugin)) {
                continue;
            }
            perClass.add(new ClassPatch(plugin, scan.tags(plugin), "skipped", 0, false,
                    "no-tags"));
            counts.merge(COUNT_SKIPPED, 1, Integer::sum);
        }

        GuardState state;
        if (failed > 0) {
            state = GuardState.CONTESTED;
            reasons.add("contested failed=" + failed + " patched=" + patched);
        } else if (effectiveMode == Mode.REPORT) {
            state = GuardState.REPORT;
            if (patched == 0 && counts.get(COUNT_PLANNED) == 0) {
                reasons.add("no-eligible");
            }
        } else if (patched > 0) {
            state = GuardState.NEUTRALIZED;
        } else {
            state = GuardState.REPORT;
            reasons.add("no-eligible");
        }

        return finish(jar, sha256, state, counts, perClass, reasons, bytes, logLines, log);
    }

    private static BatchResult finish(Path jar, String sha256, GuardState state,
                                      Map<String, Integer> counts, List<ClassPatch> perClass,
                                      List<String> reasons, Map<String, byte[]> bytes,
                                      List<String> logLines, Consumer<String> log) {
        String summary = "pluginguard.batch state=" + state.wire()
                + " classes=" + counts.getOrDefault(COUNT_CLASSES, 0)
                + " eligible=" + counts.getOrDefault(COUNT_ELIGIBLE, 0)
                + " patched=" + counts.getOrDefault(COUNT_PATCHED, 0)
                + " planned=" + counts.getOrDefault(COUNT_PLANNED, 0)
                + " failed=" + counts.getOrDefault(COUNT_FAILED, 0)
                + " reasons=" + String.join(";", reasons);
        logLines.add(summary);
        if (log != null) {
            log.accept(summary);
        }
        return new BatchResult(jar, sha256, state, counts, perClass, reasons, bytes, logLines);
    }

    /** 候选选择 + 排序：loader/自愈优先，其余按类名稳定排序。 */
    private static List<Selected> select(PluginGuardScanner.ScanResult scan) {
        Map<String, GuardTag.Candidate> byName = new LinkedHashMap<>();
        for (GuardTag.Candidate candidate : scan.candidates()) {
            byName.put(candidate.className(), candidate);
        }
        List<Selected> selected = new ArrayList<>();
        for (String plugin : scan.pluginClasses()) {
            GuardTag.Candidate candidate = byName.get(plugin);
            if (candidate == null) {
                candidate = new GuardTag.Candidate(plugin, Set.of(), List.of("service-declared"));
            }
            selected.add(new Selected(candidate, priority(candidate)));
        }
        for (GuardTag.Candidate candidate : byName.values()) {
            if (scan.isPlugin(candidate.className())) {
                continue;
            }
            if (GuardTag.isSelfHealName(candidate.className())
                    && candidate.has(GuardTag.Tag.REDEFINER)) {
                selected.add(new Selected(candidate, priority(candidate)));
            }
        }
        selected.sort(Comparator.comparingInt(Selected::priority)
                .thenComparing(item -> item.candidate.className()));
        return selected;
    }

    private static int priority(GuardTag.Candidate candidate) {
        boolean selfHeal = GuardTag.isSelfHealName(candidate.className())
                && candidate.has(GuardTag.Tag.REDEFINER);
        return selfHeal || isLoaderName(candidate.className()) ? 0 : 1;
    }

    /** 类名像加载器/启动器（{@code loader}/{@code launcher}/{@code bootstrap}）。 */
    private static boolean isLoaderName(String internalName) {
        if (internalName == null) {
            return false;
        }
        String simple = internalName.substring(internalName.lastIndexOf('/') + 1)
                .toLowerCase(Locale.ROOT);
        return simple.contains("loader") || simple.contains("launcher")
                || simple.contains("bootstrap");
    }

    /** 其它 jar 中引用了 {@code planned} 的类（最多列出前 8 条证据）。 */
    private static List<String> dependents(List<Path> otherJars, Path self, Set<String> planned) {
        List<String> evidence = new ArrayList<>();
        if (otherJars == null || otherJars.isEmpty() || planned.isEmpty()) {
            return evidence;
        }
        String selfPath = absolute(self);
        for (Path other : otherJars) {
            if (other == null || !Files.isRegularFile(other)) {
                continue;
            }
            if (absolute(other).equals(selfPath)) {
                continue;
            }
            Set<String> refs = PluginGuardScanner.scanReferences(other);
            for (String name : planned) {
                if (refs.contains(name)) {
                    evidence.add(name + "<-" + other.getFileName());
                    if (evidence.size() >= 8) {
                        return evidence;
                    }
                }
            }
        }
        return evidence;
    }

    private static String absolute(Path path) {
        return path == null ? "" : path.toAbsolutePath().normalize().toString()
                .toLowerCase(Locale.ROOT);
    }

    private static List<Path> siblingJars(Path jar, Path modsDir) {
        List<Path> out = new ArrayList<>();
        if (modsDir == null || !Files.isDirectory(modsDir)) {
            return out;
        }
        try (var stream = Files.list(modsDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT)
                            .endsWith(".jar"))
                    .sorted()
                    .forEach(out::add);
        } catch (IOException ignored) {
            return out;
        }
        return out;
    }

    /** 目标点名匹配：完整 SHA 或 ≥8 位前缀（大小写不敏感）。 */
    public static boolean matchesTarget(String sha256, List<String> targets) {
        if (sha256 == null || targets == null) {
            return false;
        }
        String actual = sha256.toLowerCase(Locale.ROOT);
        for (String raw : targets) {
            if (raw == null) {
                continue;
            }
            String target = raw.strip().toLowerCase(Locale.ROOT);
            if (target.length() < 8) {
                continue;
            }
            if (actual.startsWith(target)) {
                return true;
            }
        }
        return false;
    }

    /** 单个类的处置记录。 */
    public record ClassPatch(String className, Set<GuardTag.Tag> tags, String action, int methods,
                             boolean clinitCleared, String reason) {
        public String logLine() {
            return "pluginguard.patch class=" + className + " action=" + action
                    + " methods=" + methods + " clinitCleared=" + clinitCleared
                    + " reason=" + reason;
        }
    }

    /** 整批结果。 */
    public static final class BatchResult {
        private final Path jar;
        private final String sha256;
        private final GuardState state;
        private final Map<String, Integer> counts;
        private final List<ClassPatch> perClass;
        private final List<String> reasons;
        private final Map<String, byte[]> bytes;
        private final List<String> logLines;

        BatchResult(Path jar, String sha256, GuardState state, Map<String, Integer> counts,
                    List<ClassPatch> perClass, List<String> reasons, Map<String, byte[]> bytes,
                    List<String> logLines) {
            this.jar = jar;
            this.sha256 = sha256 == null ? "" : sha256;
            this.state = state == null ? GuardState.OFF : state;
            this.counts = Collections.unmodifiableMap(new LinkedHashMap<>(counts));
            this.perClass = List.copyOf(perClass);
            this.reasons = List.copyOf(reasons);
            Map<String, byte[]> copy = new LinkedHashMap<>();
            for (Map.Entry<String, byte[]> entry : bytes.entrySet()) {
                copy.put(entry.getKey(), entry.getValue().clone());
            }
            this.bytes = Map.copyOf(copy);
            this.logLines = List.copyOf(logLines);
        }

        public Path jar() {
            return jar;
        }

        public String sha256() {
            return sha256;
        }

        public GuardState state() {
            return state;
        }

        public Map<String, Integer> counts() {
            return counts;
        }

        public int count(String key) {
            return counts.getOrDefault(key, 0);
        }

        public List<ClassPatch> perClass() {
            return perClass;
        }

        public List<String> reasons() {
            return reasons;
        }

        /** 内存里的改写结果（内部名 → 字节）；jar 本身没有变化。 */
        public Map<String, byte[]> bytes() {
            return bytes;
        }

        public byte[] bytes(String className) {
            return bytes.get(className);
        }

        public List<String> logLines() {
            return logLines;
        }

        public boolean hasReason(String prefix) {
            for (String reason : reasons) {
                if (reason.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }
    }

    private record Selected(GuardTag.Candidate candidate, int priority) {
    }

    private static final class PatchOutcome {
        final boolean ok;
        final boolean skipped;
        final String reason;
        final byte[] bytes;
        final int methods;
        final boolean clinitCleared;
        final boolean clinitKept;

        private PatchOutcome(boolean ok, boolean skipped, String reason, byte[] bytes, int methods,
                             boolean clinitCleared, boolean clinitKept) {
            this.ok = ok;
            this.skipped = skipped;
            this.reason = reason;
            this.bytes = bytes;
            this.methods = methods;
            this.clinitCleared = clinitCleared;
            this.clinitKept = clinitKept;
        }

        static PatchOutcome ok(byte[] bytes, int methods, boolean clinitCleared,
                               boolean clinitKept) {
            return new PatchOutcome(true, false, "ok", bytes, methods, clinitCleared, clinitKept);
        }

        static PatchOutcome skipped(String reason) {
            return new PatchOutcome(false, true, reason, null, 0, false, false);
        }

        static PatchOutcome fail(String reason) {
            return new PatchOutcome(false, false, reason, null, 0, false, false);
        }
    }

    private static PatchOutcome patchClass(byte[] original, boolean keepClinit) {
        if (original == null || original.length < 10) {
            return PatchOutcome.fail("no-class-bytes");
        }
        try {
            ClassNode node = new ClassNode(Opcodes.ASM9);
            new ClassReader(original).accept(node, 0);
            int methods = 0;
            boolean clinitCleared = false;
            boolean clinitKept = false;
            for (MethodNode method : node.methods) {
                if (method == null || method.name == null) {
                    continue;
                }
                if ("<init>".equals(method.name)) {
                    continue;
                }
                boolean inert = (method.access
                        & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0;
                if ("<clinit>".equals(method.name)) {
                    if (inert) {
                        continue;
                    }
                    if (keepClinit) {
                        clinitKept = true;
                        continue;
                    }
                    method.instructions = returnOnly(Type.VOID_TYPE);
                    clearBodyMeta(method);
                    clinitCleared = true;
                    continue;
                }
                if (inert) {
                    continue;
                }
                if ((method.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0) {
                    continue;
                }
                method.instructions = returnOnly(Type.getReturnType(method.desc));
                clearBodyMeta(method);
                methods++;
            }
            if (methods == 0 && !clinitCleared) {
                return PatchOutcome.skipped("no-methods");
            }
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            node.accept(writer);
            byte[] patched = writer.toByteArray();
            if (!HollowStructure.sameStructure(original, patched)) {
                return PatchOutcome.fail("structure-changed");
            }
            return PatchOutcome.ok(patched, methods, clinitCleared, clinitKept);
        } catch (Throwable throwable) {
            return PatchOutcome.fail("patch-exception:"
                    + throwable.getClass().getSimpleName()
                    + (throwable.getMessage() == null ? "" : ":" + throwable.getMessage()));
        }
    }

    private static void clearBodyMeta(MethodNode method) {
        method.tryCatchBlocks = new ArrayList<>();
        method.localVariables = null;
        method.visibleLocalVariableAnnotations = null;
        method.invisibleLocalVariableAnnotations = null;
        method.maxStack = 0;
        method.maxLocals = 0;
    }

    private static InsnList returnOnly(Type returnType) {
        InsnList instructions = new InsnList();
        switch (returnType.getSort()) {
            case Type.VOID -> instructions.add(new InsnNode(Opcodes.RETURN));
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> {
                instructions.add(new InsnNode(Opcodes.ICONST_0));
                instructions.add(new InsnNode(Opcodes.IRETURN));
            }
            case Type.FLOAT -> {
                instructions.add(new InsnNode(Opcodes.FCONST_0));
                instructions.add(new InsnNode(Opcodes.FRETURN));
            }
            case Type.LONG -> {
                instructions.add(new InsnNode(Opcodes.LCONST_0));
                instructions.add(new InsnNode(Opcodes.LRETURN));
            }
            case Type.DOUBLE -> {
                instructions.add(new InsnNode(Opcodes.DCONST_0));
                instructions.add(new InsnNode(Opcodes.DRETURN));
            }
            default -> {
                instructions.add(new InsnNode(Opcodes.ACONST_NULL));
                instructions.add(new InsnNode(Opcodes.ARETURN));
            }
        }
        return instructions;
    }
}
