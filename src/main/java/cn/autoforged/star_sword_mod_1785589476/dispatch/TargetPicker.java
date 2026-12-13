package cn.autoforged.star_sword_mod_1785589476.dispatch;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation;
import org.objectweb.asm.ClassReader;

import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Manifest;

/**
 * 从运行期已加载类里挑出 dispatch 候选：按 {@link CodeSource} 分组，排除平台/我方。
 *
 * <p>只读：不 retransform、不写任何类。{@link #pickJar(String)} 返回的类集合是后续
 * hollow 的唯一输入；路径/SHA 不匹配时宁可返回空，也不"猜一个看起来像的 jar"。
 */
public final class TargetPicker {

    private TargetPicker() {
    }

    /** 一个 jar / 目录来源下的已加载类。 */
    public static final class JarGroup {
        public final String path;
        public final String sha256;
        public final List<Class<?>> classes;
        /** jar 内 class 条目总数（未加载也算）；目录/读取失败时为 -1。 */
        public final int totalClasses;

        JarGroup(String path, String sha256, List<Class<?>> classes, int totalClasses) {
            this.path = path;
            this.sha256 = sha256;
            this.classes = classes;
            this.totalClasses = totalClasses;
        }

        public String displayPath() {
            return path == null || path.isEmpty() ? "(unknown)" : path;
        }
    }

    /** 运行期快照；native/agent 未接通时为空表。 */
    public static List<Class<?>> loadedClasses() {
        Class<?>[] classes = AgentInstrumentation.loadedClasses();
        if (classes == null || classes.length == 0) {
            return List.of();
        }
        List<Class<?>> out = new ArrayList<>(classes.length);
        for (Class<?> type : classes) {
            if (type != null) {
                out.add(type);
            }
        }
        return out;
    }

    /** 按 CodeSource 分组；不含平台/我方类。 */
    public static List<JarGroup> groups() {
        Map<String, List<Class<?>>> bySource = new LinkedHashMap<>();
        String ownSource = sourcePath(TargetPicker.class);
        for (Class<?> type : loadedClasses()) {
            String name = type.getName();
            if (DispatchPolicy.isRefused(name)) {
                continue;
            }
            String source = sourcePath(type);
            if (source == null) {
                continue;
            }
            // CodeSource 也要排除：agent jar 里还有 shaded javassist，那些类名不带我方前缀；
            // 只按类名过滤会把"我方 agent 的实现库"列成可处置目标。
            if (source.equals(ownSource) || isAgentJar(source)) {
                continue;
            }
            bySource.computeIfAbsent(source, ignored -> new ArrayList<>()).add(type);
        }
        List<JarGroup> out = new ArrayList<>();
        for (Map.Entry<String, List<Class<?>>> entry : bySource.entrySet()) {
            List<Class<?>> classes = entry.getValue();
            classes.sort(Comparator.comparing(Class::getName));
            out.add(new JarGroup(entry.getKey(), sha256OfFile(entry.getKey()), classes,
                    countClassEntries(entry.getKey())));
        }
        out.sort(Comparator.comparing(group -> group.path));
        return out;
    }

    /**
     * 按 jar 路径或 SHA 选一个来源。SHA 支持至少 8 位前缀。
     *
     * @return 匹配的来源；找不到/匹配到多个（理论上 SHA 不会）时返回 {@code null}
     */
    public static JarGroup pickJar(String spec) {
        if (spec == null || spec.isBlank()) {
            return null;
        }
        String needle = DispatchPolicy.normalizePath(spec.trim());
        List<JarGroup> matches = new ArrayList<>();
        for (JarGroup group : groups()) {
            if (DispatchPolicy.looksLikeSha(needle)) {
                if (DispatchPolicy.shaMatches(needle, group.sha256)) {
                    matches.add(group);
                }
            } else if (DispatchPolicy.normalizePath(group.path).equals(needle)
                    || DispatchPolicy.normalizePath(group.path).endsWith("/" + needle)) {
                matches.add(group);
            }
        }
        return matches.size() == 1 ? matches.get(0) : null;
    }

    /** 按显式类名（逗号分隔）取类；平台/我方与找不到的类单独返回在 {@link ClassPick#rejected}。 */
    public static ClassPick pickClasses(String csv) {
        List<String> names = DispatchPolicy.parseClassList(csv);
        List<Class<?>> accepted = new ArrayList<>();
        List<String> rejected = new ArrayList<>();
        Map<String, Class<?>> loaded = new LinkedHashMap<>();
        for (Class<?> type : loadedClasses()) {
            loaded.put(type.getName(), type);
        }
        for (String name : names) {
            Class<?> type = loaded.get(name);
            if (type == null) {
                rejected.add(name + "(not-loaded)");
            } else if (DispatchPolicy.isRefused(name)) {
                rejected.add(name + "(platform-or-self)");
            } else {
                accepted.add(type);
            }
        }
        return new ClassPick(accepted, rejected);
    }

    /** 类名模式的选择结果。 */
    public static final class ClassPick {
        public final List<Class<?>> accepted;
        public final List<String> rejected;

        ClassPick(List<Class<?>> accepted, List<String> rejected) {
            this.accepted = accepted;
            this.rejected = rejected;
        }
    }

    /** {@code --jar} 展开后的目标：外层 + 内嵌 jar 组，以及归属该组的已加载类。 */
    public static final class TargetSelection {
        public final HollowTargets.JarGroup group;
        public final List<Class<?>> classes;
        public final List<String> notes;

        TargetSelection(HollowTargets.JarGroup group, List<Class<?>> classes, List<String> notes) {
            this.group = group;
            this.classes = classes == null ? List.of() : List.copyOf(classes);
            this.notes = notes == null ? List.of() : List.copyOf(notes);
        }
    }

    /**
     * 把 {@code --jar <sha|path>} 展开成 jar 组：
     * <ul>
     *   <li>SHA 先匹配外层 jar，再匹配任一内嵌 jar；</li>
     *   <li>路径匹配已加载来源，或直接指向磁盘 jar/目录（未加载也能诊断）；</li>
     *   <li>已加载类按 CodeSource 归属 {@link HollowStore#belongsToGroup} 补捞——即使类来自
     *       内嵌 jar 的伪 URL / 单独解出的文件，也不依赖"jar 扫描恰好覆盖"。</li>
     * </ul>
     */
    public static TargetSelection resolveJar(String spec) {
        if (spec == null || spec.isBlank()) {
            return null;
        }
        String needle = DispatchPolicy.normalizePath(spec.trim());
        List<String> notes = new ArrayList<>();
        List<JarGroup> loadedGroups = groups();
        String resolvedPath = null;

        if (DispatchPolicy.looksLikeSha(needle)) {
            for (JarGroup group : loadedGroups) {
                if (DispatchPolicy.shaMatches(needle, group.sha256)) {
                    resolvedPath = group.path;
                    break;
                }
            }
            if (resolvedPath == null) {
                for (JarGroup group : loadedGroups) {
                    HollowTargets.JarGroup scanned = HollowStore.scanGroup(group.path);
                    if (scanned == null) {
                        continue;
                    }
                    for (HollowTargets.JarMember member : scanned.members) {
                        if (member.nested && DispatchPolicy.shaMatches(needle, member.sha256)) {
                            resolvedPath = scanned.path;
                            notes.add("nested-sha-match=" + member.relativePath);
                            break;
                        }
                    }
                    if (resolvedPath != null) {
                        break;
                    }
                }
            }
        } else {
            for (JarGroup group : loadedGroups) {
                String path = DispatchPolicy.normalizePath(group.path);
                if (path.equals(needle) || path.endsWith("/" + needle)
                        || needle.endsWith("/" + path)) {
                    resolvedPath = group.path;
                    break;
                }
            }
            if (resolvedPath == null) {
                try {
                    Path file = Path.of(spec.trim());
                    if (Files.isRegularFile(file) || Files.isDirectory(file)) {
                        resolvedPath = file.toAbsolutePath().normalize().toString();
                    }
                } catch (Throwable ignored) {
                    // 不是合法路径，继续按已加载来源查找
                }
            }
        }
        if (resolvedPath == null) {
            return null;
        }
        HollowTargets.JarGroup group = HollowStore.scanGroup(resolvedPath);
        if (group == null) {
            return null;
        }
        Map<String, Class<?>> loaded = loadedByName();
        List<Class<?>> classes = new ArrayList<>();
        List<String> unverified = new ArrayList<>();
        for (Class<?> type : loaded.values()) {
            String internal = HollowTargets.internalName(type.getName());
            if (!group.containsClass(internal)) {
                continue;
            }
            String source = sourcePath(type);
            HollowStore.SourceMatch match = HollowStore.classifySource(source, group, internal);
            if (match == HollowStore.SourceMatch.MISMATCH) {
                continue;
            }
            if (match == HollowStore.SourceMatch.UNVERIFIED) {
                unverified.add(internal);
            }
            classes.add(type);
        }
        if (!unverified.isEmpty()) {
            notes.add("nested-source-unverified count=" + unverified.size()
                    + " sample=" + sample(unverified));
        }
        // 兜底：伪 URL 解析失败（source=null）但类名确实在 jar 组清单里的，不静默丢掉，记一条说明。
        for (Class<?> type : loaded.values()) {
            if (classes.contains(type)) {
                continue;
            }
            String internal = HollowTargets.internalName(type.getName());
            if (group.containsClass(internal)) {
                notes.add("name-in-group-but-source-unresolved=" + internal);
            }
        }
        classes.sort(Comparator.comparing(Class::getName));
        return new TargetSelection(group, classes, notes);
    }

    /** 已加载类按二进制名索引（诊断用；未接通时为空）。 */
    public static Map<String, Class<?>> loadedByName() {
        Map<String, Class<?>> out = new LinkedHashMap<>();
        for (Class<?> type : loadedClasses()) {
            if (type != null) {
                out.put(type.getName(), type);
            }
        }
        return out;
    }

    /**
     * 一个类在 diag / dryrun 计划里的结论。
     *
     * <p>{@code reason == null} 表示 eligible（有可打空方法）；否则是被拒原因：
     * {@code no-code|no-methods|platform|launch-service|bad-bytes|unmodifiable}。
     * {@code forceRequired=1} 只出现在 launch 服务实现上：diag 不带 {@code --force} 时被拒，
     * 真正处置必须显式 {@code --force}。
     */
    public static final class ClassVerdict {
        public final String internalName;
        public final int methods;
        public final String reason;
        public final boolean forceRequired;
        public final Class<?> loaded;
        public final boolean modifiable;

        private ClassVerdict(String internalName, int methods, String reason,
                             boolean forceRequired, Class<?> loaded, boolean modifiable) {
            this.internalName = internalName;
            this.methods = methods;
            this.reason = reason;
            this.forceRequired = forceRequired;
            this.loaded = loaded;
            this.modifiable = modifiable;
        }

        public boolean eligible() {
            return reason == null;
        }
    }

    /**
     * 按字节给单个类下结论。不加载类、不写字节；{@code type} 可空（未加载时只有字节）。
     *
     * <p>判据顺序（先命中者生效）：平台/我方 → 无字节 → 坏字节 → 无可打空方法 →
     * unmodifiable（仅当 {@code type != null} 且 JVM 明确拒绝）→ launch 服务（需 force）。
     * launch 服务识别同时看字节里的直接父类/接口和已加载类的完整继承链，避免离线
     * diag 因为枚举不到类而漏判。
     */
    public static ClassVerdict verdict(byte[] bytes, String internalName, Class<?> type,
                                       boolean force) {
        String internal = internalName == null ? "" : internalName;
        String binary = internal.replace('/', '.');
        if (internal.isEmpty() || HollowTargets.refusedInternalName(internal)
                || DispatchPolicy.isRefused(binary)) {
            return new ClassVerdict(internal, 0, "platform", false, type, false);
        }
        if (bytes == null || bytes.length < 10) {
            return new ClassVerdict(internal, 0, "no-code", false, type, false);
        }
        Set<String> hierarchy = byteHierarchy(bytes);
        if (hierarchy.isEmpty()) {
            return new ClassVerdict(internal, 0, "bad-bytes", false, type, false);
        }
        int methods = HollowPatcher.countMethods(bytes);
        boolean modifiable = type == null || isModifiable(type);
        if (methods == 0) {
            return new ClassVerdict(internal, 0, "no-methods", false, type, modifiable);
        }
        if (!modifiable) {
            return new ClassVerdict(internal, methods, "unmodifiable", false, type, false);
        }
        if (type != null) {
            hierarchy.addAll(hierarchyNames(type));
        }
        boolean launch = DispatchPolicy.isLaunchService(hierarchy);
        if (launch && !force) {
            return new ClassVerdict(internal, methods, "launch-service", true, type, modifiable);
        }
        return new ClassVerdict(internal, methods, null, launch, type, modifiable);
    }

    /**
     * 对一个 jar 组做全量分类（diag 与 {@code hollow --dryrun} 共用同一判据）。
     *
     * <p>只读：{@link HollowStore.Source} 打开目标一次，逐类读字节；已加载类只用于补充
     * loader/CodeSource 与完整继承链。返回 null 表示来源打不开（调用方必须显式告警）。
     */
    public static List<ClassVerdict> verdicts(TargetSelection selection, String prefix,
                                              boolean force) {
        if (selection == null) {
            return null;
        }
        Map<String, Class<?>> loaded = loadedByName();
        // 只有 agent 接通时 isModifiable 才有意义；未接通时不让 "false" 把整组误判成 unmodifiable。
        boolean instrumentationReady = !loaded.isEmpty();
        List<ClassVerdict> out = new ArrayList<>();
        try (HollowStore.Source source = HollowStore.Source.open(selection.group.path)) {
            if (source == null) {
                return null;
            }
            for (String internal : selection.group.classes) {
                if (prefix != null && !prefix.isBlank()) {
                    String dotted = internal.replace('/', '.');
                    if (!dotted.startsWith(prefix) && !internal.startsWith(prefix)) {
                        continue;
                    }
                }
                Class<?> type = loaded.get(internal.replace('/', '.'));
                Class<?> verdictType = instrumentationReady ? type : null;
                out.add(verdict(source.read(internal), internal, verdictType, force));
            }
        }
        return out;
    }

    /** 字节里的类名 + 直接父类 + 直接接口；解析失败返回空集（bad-bytes）。 */
    private static Set<String> byteHierarchy(byte[] bytes) {
        Set<String> names = new LinkedHashSet<>();
        try {
            ClassReader reader = new ClassReader(bytes);
            names.add(reader.getClassName().replace('/', '.'));
            if (reader.getSuperName() != null) {
                names.add(reader.getSuperName().replace('/', '.'));
            }
            for (String iface : reader.getInterfaces()) {
                names.add(iface.replace('/', '.'));
            }
        } catch (Throwable ignored) {
            names.clear();
        }
        return names;
    }

    /**
     * {@code dispatch diag} 的只读输出：jar 组展开、逐类归属/可改性/处置清单命中、
     * 四个指标（discovered / eligible / rejected / missing）与逐类拒绝理由，
     * 以及按加载器与 CodeSource 判断的 premain/bootstrap/LPS 载体。
     *
     * <p>不 retransform、不写任何字节；只读 active.tsv / persist.tsv / classes 目录。
     * {@code missing} 必须恒为 0：扫描到的每个类都必须落进 eligible 或 rejected。
     */
    public static List<String> diag(String spec, String prefix) {
        return diag(spec, prefix, true);
    }

    /**
     * 同 {@link #diag(String, String)}；{@code loadProbe=false} 时保持"完全不加载新类"的只读语义。
     *
     * <p>{@code loadProbe=true} 且 agent 已接通时，对尚未加载的目标类做一次
     * {@code Class.forName(name, false, loader)}：只解析/定义，<b>不执行静态初始化</b>，
     * 用来补齐 loader / CodeSource / {@code isModifiableClass}。没有 agent 时该步自动跳过
     * （没有 Instrumentation 也无法回答 modifiable，加载只会制造无意义的副作用）。
     */
    public static List<String> diag(String spec, String prefix, boolean loadProbe) {
        List<String> lines = new ArrayList<>();
        TargetSelection selection = resolveJar(spec);
        if (selection == null) {
            lines.add("dispatch.diag 未找到目标来源：" + spec);
            return lines;
        }
        HollowTargets.JarGroup group = selection.group;
        lines.add("dispatch.diag 目标=" + group.path
                + " sha256=" + DispatchPolicy.shortSha(group.sha256)
                + " jars=" + group.jarCount() + " nested=" + group.nestedCount()
                + " skipped=" + group.skipped.size());
        for (HollowTargets.JarMember member : group.members) {
            lines.add("jar  " + (member.nested ? "nested " : "outer  ")
                    + member.displayPath()
                    + " identity=" + (member.nested
                    ? "nested:" + HollowTargets.shortSha(member.sha256) : "outer")
                    + " sha256=" + DispatchPolicy.shortSha(member.sha256)
                    + " classes=" + member.classCount);
        }
        for (HollowTargets.SkippedJar skipped : group.skipped) {
            lines.add("skip nested " + skipped.relativePath
                    + " reason=" + skipped.reason
                    + " bytes=" + skipped.bytes);
        }
        for (String note : selection.notes) {
            lines.add("note " + note);
        }

        String activeTsv = HollowStore.readActiveTsv();
        String persistTsv = HollowStore.readPersistTsv();
        Set<String> active = new LinkedHashSet<>(HollowTargets.parseClassNames(activeTsv));
        Set<String> persist = new LinkedHashSet<>();
        String persistInvalid = HollowTargets.validatePersist(persistTsv);
        if (persistInvalid == null) {
            persist.addAll(HollowTargets.parsePersistClassNames(persistTsv));
        } else if (!persistTsv.isBlank()) {
            lines.add("warn persist.tsv 非法 reason=" + persistInvalid + "（按未生成处理）");
        }

        Map<String, Class<?>> loaded = loadedByName();
        LoadProbe loadProbeResult = loadProbe && AgentInstrumentation.available()
                ? loadGroupClasses(group, loaded) : LoadProbe.NONE;
        if (loadProbeResult.attempted > 0) {
            lines.add("dispatch.diag probe.load attempted=" + loadProbeResult.attempted
                    + " loaded=" + loadProbeResult.loaded
                    + " failed=" + loadProbeResult.failedCount
                    + "（Class.forName initialize=false；不执行静态初始化。"
                    + "agent 未接通或目标类一个都没加载时自动跳过）");
            for (String failure : loadProbeResult.failed) {
                lines.add("dispatch.diag probe.load.fail " + failure);
            }
        }
        boolean instrumentationReady = !loaded.isEmpty();
        int discovered = 0;
        int eligibleCount = 0;
        int rejectedCount = 0;
        int eligibleLoaded = 0;
        int eligibleNotLoaded = 0;
        int listed = 0;
        int hidden = 0;
        List<ClassVerdict> rejected = new ArrayList<>();
        List<String> bootstrap = new ArrayList<>();
        List<String> premain = new ArrayList<>();
        List<String> lps = new ArrayList<>();
        List<String> lpsLaunch = new ArrayList<>();
        List<String> mod = new ArrayList<>();

        try (HollowStore.Source source = HollowStore.Source.open(group.path)) {
            if (source == null) {
                lines.add("warn 无法重新打开目标来源，discovered/eligible/rejected 不可用");
            } else {
                for (String internal : group.classes) {
                    if (prefix != null && !prefix.isBlank()) {
                        String dotted = internal.replace('/', '.');
                        if (!dotted.startsWith(prefix) && !internal.startsWith(prefix)) {
                            continue;
                        }
                    }
                    Class<?> type = loaded.get(internal.replace('/', '.'));
                    ClassVerdict verdict = verdict(source.read(internal), internal,
                            instrumentationReady ? type : null, false);
                    discovered++;
                    boolean loadedHere = type != null;
                    if (verdict.eligible()) {
                        eligibleCount++;
                        if (loadedHere) {
                            eligibleLoaded++;
                        } else {
                            eligibleNotLoaded++;
                        }
                    } else {
                        rejectedCount++;
                        rejected.add(verdict);
                    }
                    String loaderName = type == null ? "-" : loaderName(type);
                    String codeSource = type == null ? "-" : sourcePath(type);
                    String identity = group.identity(internal);
                    String sourceMatch = "-";
                    if (type != null) {
                        if (group.fromNested(internal)) {
                            HollowStore.SourceMatch match = HollowStore.classifySource(
                                    codeSource, group, internal);
                            sourceMatch = switch (match) {
                                case EXACT -> "exact";
                                case PATH_ONLY -> "path-only";
                                case UNVERIFIED -> "unverified";
                                case MISMATCH -> "refused";
                            };
                        } else {
                            sourceMatch = HollowStore.sourceIsOuter(codeSource, group)
                                    ? "exact" : "refused";
                        }
                    }
                    String modifiableReason = !loadedHere ? "not-loaded"
                            : (verdict.modifiable ? "ok" : "unmodifiable");
                    String kind = type == null ? "" : carrierKind(type);
                    if ("bootstrap".equals(kind)) {
                        bootstrap.add(internal);
                    } else if ("premain".equals(kind)) {
                        premain.add(internal);
                    } else if ("lps".equals(kind)) {
                        lps.add(internal);
                        if (verdict.forceRequired) {
                            // launch 服务实现是 dispatch 最关心的 lps 类，放到最前面，
                            // 避免被 sample() 的 20 条上限截掉后"看起来 carrier 里没有它"。
                            lpsLaunch.add(internal);
                        }
                    } else if ("mod".equals(kind)) {
                        mod.add(internal);
                    }
                    if (listed < 200) {
                        lines.add("class " + internal
                                + " loader=" + loaderName
                                + " codeSource=" + (codeSource == null ? "-" : codeSource)
                                + " identity=" + identity
                                + " sourceMatch=" + sourceMatch
                                + " loaded=" + (loadedHere ? 1 : 0)
                                + " modifiable=" + (loadedHere && verdict.modifiable ? 1 : 0)
                                + " modifiableReason=" + modifiableReason
                                + " inActiveTsv=" + (active.contains(internal) ? 1 : 0)
                                + " inPersist=" + (persist.contains(internal) ? 1 : 0)
                                + " fromNested=" + (group.fromNested(internal) ? 1 : 0)
                                + " methods=" + verdict.methods
                                + " eligible=" + (verdict.eligible() ? 1 : 0)
                                + " reason=" + (verdict.reason == null ? "-" : verdict.reason)
                                + " forceRequired=" + (verdict.forceRequired ? 1 : 0));
                        listed++;
                    } else {
                        hidden++;
                    }
                }
            }
        }
        if (hidden > 0) {
            lines.add("class … 其余 " + hidden + " 类省略（如需全量请看日志）");
        }

        for (ClassVerdict verdict : rejected) {
            lines.add("dispatch.diag reject class=" + verdict.internalName
                    + " reason=" + verdict.reason
                    + (verdict.forceRequired ? " forceRequired=1" : ""));
        }
        int missing = discovered - eligibleCount - rejectedCount;
        lines.add("dispatch.diag discovered=" + discovered
                + " eligible=" + eligibleCount
                + " rejected=" + rejectedCount
                + " missing=" + missing);
        lines.add("dispatch.diag modifiable eligible=" + eligibleCount
                + " loaded=" + eligibleLoaded
                + " modifiable=1:" + eligibleLoaded
                + " not-loaded=" + eligibleNotLoaded
                + "（not-loaded 没有 Class 对象，JVM 无法判定 isModifiableClass；"
                + "该类加载后再判定，不能据此断言不可改）");
        // 载体按加载器/CodeSource 判定；内嵌 agent jar 的 Premain-Class 是清单声明，
        // 只有 pig2 自己的 TransformationService 起来后才会真的以 premain 身份加载，
        // 因此单独用 "(manifest)" 标注，不把它冒充成"已加载"。
        List<String> premainDisplay = new ArrayList<>(premain);
        List<String> manifestPremain = manifestPremainClasses(group);
        for (String candidate : manifestPremain) {
            if (!premain.contains(candidate)) {
                premainDisplay.add(candidate + "(manifest)");
            }
        }
        List<String> lpsDisplay = new ArrayList<>(lpsLaunch);
        for (String name : lps) {
            if (!lpsDisplay.contains(name)) {
                lpsDisplay.add(name);
            }
        }
        lines.add("carrier bootstrap=" + sample(bootstrap)
                + " premain=" + sample(premainDisplay)
                + " lps=" + sample(lpsDisplay)
                + " mod=" + sample(mod)
                + "（按加载器与 CodeSource 判断；"
                + "premain 的 (manifest) 项来自内嵌 agent jar 的 Premain-Class，未加载）");
        if (!lpsLaunch.isEmpty()) {
            lines.add("carrier.lps.launch=" + sample(lpsLaunch)
                    + "（ModLauncher 的 launch 服务实现；diag 默认以 launch-service 拒绝，"
                    + "处置需显式 --force）");
        }
        if (!manifestPremain.isEmpty()) {
            List<String> described = new ArrayList<>();
            for (String candidate : manifestPremain) {
                HollowTargets.JarMember member = group.owner(candidate);
                described.add(candidate + "@"
                        + (member == null ? "unknown"
                        : (member.nested ? "nested:" + HollowTargets.shortSha(member.sha256)
                        : "outer")));
            }
            lines.add("carrier.manifest premain=" + sample(described)
                    + "（清单声明；不等于已加载，真实载体以加载器列为准）");
        }
        return lines;
    }

    /**
     * 内嵌 agent jar 清单里声明的 {@code Premain-Class}。
     *
     * <p>只读：按 jar 组结构重新打开外层/内嵌 jar 读 {@code META-INF/MANIFEST.MF}，
     * 不加载类、不写字节。返回的内部名必须同时出现在该 jar 组的 class 清单里。
     */
    private static List<String> manifestPremainClasses(HollowTargets.JarGroup group) {
        Set<String> out = new LinkedHashSet<>();
        for (HollowTargets.JarMember member : group.members) {
            try {
                Manifest manifest = readMemberManifest(group, member);
                if (manifest == null) {
                    continue;
                }
                String declared = manifest.getMainAttributes().getValue("Premain-Class");
                if (declared == null || declared.isBlank()) {
                    continue;
                }
                for (String token : declared.split(",")) {
                    String internal = token.trim().replace('.', '/');
                    if (!internal.isEmpty() && group.containsClass(internal)) {
                        out.add(internal);
                    }
                }
            } catch (Throwable ignored) {
                // 某个成员清单读不到不影响其它成员；diag 不因取证失败而整体失败。
            }
        }
        return new ArrayList<>(out);
    }

    /** 读一个 jar 成员的 MANIFEST.MF；外层直接读磁盘，内嵌按 {@code !/} 路径逐层解出字节。 */
    private static Manifest readMemberManifest(HollowTargets.JarGroup group,
                                               HollowTargets.JarMember member) throws Exception {
        byte[] jarBytes;
        if (member.nested) {
            jarBytes = readNestedBytes(group.path, member.relativePath);
        } else {
            jarBytes = Files.readAllBytes(Path.of(group.path));
        }
        if (jarBytes == null || jarBytes.length == 0) {
            return null;
        }
        try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(
                new java.io.ByteArrayInputStream(jarBytes))) {
            java.util.zip.ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if ("META-INF/MANIFEST.MF".equalsIgnoreCase(entry.getName())) {
                    return new Manifest(new java.io.ByteArrayInputStream(zip.readAllBytes()));
                }
            }
        }
        return null;
    }

    /** 从外层 jar 按 {@code a.jar!/b.jar} 路径取出某个内嵌 jar 的字节；找不到返回 null。 */
    private static byte[] readNestedBytes(String outerPath, String relativePath) throws Exception {
        if (relativePath == null || relativePath.isBlank()) {
            return null;
        }
        byte[] current = Files.readAllBytes(Path.of(outerPath));
        for (String part : relativePath.split("!/")) {
            if (part.isEmpty()) {
                continue;
            }
            byte[] next = null;
            try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(
                    new java.io.ByteArrayInputStream(current))) {
                java.util.zip.ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    if (part.equals(entry.getName())) {
                        next = zip.readAllBytes();
                        break;
                    }
                }
            }
            if (next == null) {
                return null;
            }
            current = next;
        }
        return current;
    }

    /** 一次 diag 的加载探针统计；{@link #NONE} 表示没有执行（agent 未接通或没有可用的目标类加载器）。 */
    private static final class LoadProbe {
        static final LoadProbe NONE = new LoadProbe(0, 0, 0, List.of());
        final int attempted;
        final int loaded;
        final int failedCount;
        final List<String> failed;

        LoadProbe(int attempted, int loaded, int failedCount, List<String> failed) {
            this.attempted = attempted;
            this.loaded = loaded;
            this.failedCount = failedCount;
            this.failed = failed == null ? List.of() : List.copyOf(failed);
        }
    }

    /**
     * 用目标 jar 已在 JVM 中的那个类加载器，把组内尚未加载的类<b>只定义、不初始化</b>。
     *
     * <p>只用于诊断可执行性：{@code initialize=false} 不会执行用户 {@code <clinit>}；
     * 失败（缺可选依赖、client-only 类等）不会中断 diag，逐条记 {@code probe.load.fail}。
     * 没有可用的目标类加载器（目标类一个都没加载）时不做任何事，返回 {@link LoadProbe#NONE}。
     */
    private static LoadProbe loadGroupClasses(HollowTargets.JarGroup group,
                                              Map<String, Class<?>> loaded) {
        ClassLoader loader = null;
        for (Class<?> type : loaded.values()) {
            if (type == null || type.getClassLoader() == null) {
                continue;
            }
            if (group.containsClass(HollowTargets.internalName(type.getName()))) {
                loader = type.getClassLoader();
                break;
            }
        }
        if (loader == null) {
            return LoadProbe.NONE;
        }
        int attempted = 0;
        int ok = 0;
        int failedCount = 0;
        List<String> failed = new ArrayList<>();
        for (String internal : group.classes) {
            String binary = internal.replace('/', '.');
            if (loaded.containsKey(binary)) {
                continue;
            }
            attempted++;
            try {
                Class<?> type = Class.forName(binary, false, loader);
                if (type != null) {
                    loaded.put(binary, type);
                    ok++;
                }
            } catch (Throwable throwable) {
                failedCount++;
                if (failed.size() < 20) {
                    failed.add(internal + " reason=" + throwable.getClass().getSimpleName()
                            + (throwable.getMessage() == null ? "" : ":" + throwable.getMessage()));
                }
            }
        }
        return new LoadProbe(attempted, ok, failedCount, failed);
    }

    private static String sample(List<String> names) {
        if (names.isEmpty()) {
            return "[]";
        }
        int limit = Math.min(names.size(), 20);
        return "[" + String.join(",", names.subList(0, limit))
                + (names.size() > limit ? ",…" : "") + "]";
    }

    private static String loaderName(Class<?> type) {
        ClassLoader loader = type.getClassLoader();
        return loader == null ? "bootstrap" : loader.getClass().getName();
    }

    private static boolean isModifiable(Class<?> type) {
        try {
            return cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation
                    .isModifiable(type);
        } catch (Throwable throwable) {
            return false;
        }
    }

    /**
     * 载体分类：bootstrap（加载器为 null）/ premain（系统类加载器或 AppClassLoader）/
     * lps（ModLauncher 的 transform / LaunchPlugin 加载层）/ mod（其余）。
     */
    public static String carrierKind(Class<?> type) {
        if (type == null) {
            return "unknown";
        }
        ClassLoader loader = type.getClassLoader();
        if (loader == null) {
            return "bootstrap";
        }
        String loaderClass = loader.getClass().getName();
        if (loader == ClassLoader.getSystemClassLoader()
                || loaderClass.contains("AppClassLoader")) {
            return "premain";
        }
        String source = sourcePath(type);
        String haystack = (loaderClass + " " + (source == null ? "" : source))
                .toLowerCase(java.util.Locale.ROOT);
        // Forge 1.20.1 的 GAME 层由 cpw.mods.cl.ModuleClassLoader 加载（modlauncher 的模块层）；
        // 早期/其它布局可能显示 TransformingClassLoader 或 LaunchPlugin 字样，一并归到 lps。
        if (haystack.contains("modlauncher") || haystack.contains("launchplugin")
                || haystack.contains("transformingclassloader")
                || haystack.contains("moduleclassloader")) {
            return "lps";
        }
        return "mod";
    }

    /** 类自身 + 全部父类/接口名（launch 服务判定用）。 */
    public static Set<String> hierarchyNames(Class<?> type) {
        Set<String> names = new LinkedHashSet<>();
        try {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                names.add(current.getName());
                for (Class<?> iface : current.getInterfaces()) {
                    collectInterface(iface, names);
                }
            }
        } catch (Throwable ignored) {
            // 反射失败按"不是 launch 服务"处理，由后续 modifiable/结构检查兜底
        }
        return names;
    }

    private static void collectInterface(Class<?> iface, Set<String> names) {
        if (iface == null || !names.add(iface.getName())) {
            return;
        }
        for (Class<?> parent : iface.getInterfaces()) {
            collectInterface(parent, names);
        }
    }

    /** 类的 CodeSource 文件路径；没有来源（bootstrap/动态定义）返回 {@code null}。 */
    public static String sourcePath(Class<?> type) {
        try {
            ProtectionDomain domain = type.getProtectionDomain();
            if (domain == null) {
                return null;
            }
            CodeSource source = domain.getCodeSource();
            if (source == null || source.getLocation() == null) {
                return null;
            }
            URL url = source.getLocation();
            String protocol = url.getProtocol();
            if ("file".equalsIgnoreCase(protocol)) {
                return DispatchPolicy.normalizePath(Path.of(url.toURI()).toAbsolutePath().toString());
            }
            // Forge 1.20.1 的 SecureJar 把模组类暴露成 union:/<jar>%23<id>!/ 伪 URL；
            // 这不是普通文件 URL，但路径段就是磁盘上的 jar，必须还原后再分组/算 SHA。
            if ("union".equalsIgnoreCase(protocol)) {
                return parseUnionLocation(url.toString());
            }
            return null;
        } catch (Throwable throwable) {
            return null;
        }
    }

    /**
     * 把 {@code union:/C:/mods/x.jar%23115!/} 还原成 {@code C:/mods/x.jar}。
     *
     * <p>兼容有无 {@code %23<id>} 后缀、有无尾部 {@code !/} 两种形态；解析失败返回 null。
     */
    public static String parseUnionLocation(String location) {
        if (location == null) {
            return null;
        }
        String value = location;
        if (value.regionMatches(true, 0, "union:", 0, 6)) {
            value = value.substring(6);
        }
        int bang = value.indexOf("!/");
        if (bang >= 0) {
            value = value.substring(0, bang);
        }
        int encoded = value.indexOf("%23");
        if (encoded < 0) {
            encoded = value.indexOf('#');
        }
        if (encoded >= 0) {
            value = value.substring(0, encoded);
        }
        if (value.isEmpty()) {
            return null;
        }
        // union: 后面通常是 "/C:/..."（多一个前导斜杠），去掉后才是 Windows 绝对路径。
        if (value.length() >= 3 && value.charAt(0) == '/' && value.charAt(2) == ':') {
            value = value.substring(1);
        }
        return DispatchPolicy.normalizePath(value);
    }

    /** 我方 agent jar（运行期解压到临时目录）；按文件名识别，避免把 shaded javassist 当目标。 */
    private static boolean isAgentJar(String source) {
        String normalized = DispatchPolicy.normalizePath(source).toLowerCase(java.util.Locale.ROOT);
        String file = normalized.substring(normalized.lastIndexOf('/') + 1);
        return file.startsWith("star_sword_agent") || file.contains("star_sword_agent");
    }

    /** 读取类的磁盘字节；用于 hollow 的输入。 */
    public static byte[] classBytes(Class<?> type) {
        if (type == null) {
            return null;
        }
        String resource = type.getName().replace('.', '/') + ".class";
        try (InputStream in = type.getResourceAsStream("/" + resource)) {
            if (in != null) {
                return in.readAllBytes();
            }
        } catch (Throwable ignored) {
            // 继续尝试 loader
        }
        try (InputStream in = type.getClassLoader() == null
                ? ClassLoader.getSystemResourceAsStream(resource)
                : type.getClassLoader().getResourceAsStream(resource)) {
            return in == null ? null : in.readAllBytes();
        } catch (Throwable throwable) {
            return null;
        }
    }

    /**
     * 统计 jar/目录里的 class 条目总数（用于 list 的"类数 / 已加载数"两列）。
     *
     * <p>只数文件名，不读内容、不加载类；jar 损坏/目录不可读返回 -1。
     */
    public static int countClassEntries(String path) {
        if (path == null || path.isEmpty()) {
            return -1;
        }
        Path file = Path.of(path);
        try {
            if (Files.isRegularFile(file)) {
                int count = 0;
                try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(file.toFile())) {
                    var entries = zip.entries();
                    while (entries.hasMoreElements()) {
                        String name = entries.nextElement().getName();
                        if (name.endsWith(".class") && !name.startsWith("META-INF/")) {
                            count++;
                        }
                    }
                }
                return count;
            }
            if (Files.isDirectory(file)) {
                try (var stream = Files.walk(file)) {
                    return (int) stream.filter(Files::isRegularFile)
                            .filter(value -> value.getFileName().toString().endsWith(".class"))
                            .count();
                }
            }
        } catch (Throwable throwable) {
            return -1;
        }
        return -1;
    }

    /** 文件 SHA-256；目录/不可读/不存在返回 {@code null}。 */
    public static String sha256OfFile(String path) {        if (path == null || path.isEmpty()) {
            return null;
        }
        Path file = Path.of(path);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            StringBuilder out = new StringBuilder(64);
            for (byte b : digest.digest()) {
                out.append(String.format("%02x", b));
            }
            return out.toString();
        } catch (Throwable throwable) {
            return null;
        }
    }
}
