package cn.autoforged.star_sword_mod_1785589476.dispatch;

import cn.autoforged.star_sword_mod_1785589476.agent.NativeChannel;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * B3 的<b>落盘/下发</b>层：把目标 jar（含 {@code META-INF/jars/*.jar} 内嵌 jar）的类逐个
 * 预生成打空字节，写进 {@code config/star_sword/hollow/classes/}，并把 PID + jar + SHA-256 +
 * 类清单写进 {@code active.tsv}，供 native CFLH 在加载期按类名取用。
 *
 * <p>P2 起额外支持 {@code --persist}：把同一份清单原子写成 {@code persist.tsv}，native 在
 * {@code Agent_OnLoad/OnAttach} 初始化时加载，于是 CFLH 从<b>第一个类</b>起就能命中；清单带
 * 外层/内嵌 jar 的 SHA-256，native 命中时用 CodeSource 复核归属，不一致记
 * {@code dispatch.persist.mismatch} 并拒绝。
 *
 * <p>为什么预生成而不是 native 生成：native 侧只承担"加载期顶回去"的时机，方法体生成、
 * 结构校验完全复用 Java 的 ASM + {@link HollowStructure}，两套实现不会漂移。
 */
public final class HollowStore {

    /** 与 native {@code hollowdir=} 默认值一致。 */
    public static final String RELATIVE_DIR = "config/star_sword/hollow";

    public static final String PROP_DIR = "star_sword.dispatch.hollow.dir";
    public static final String PROP_NATIVE_ACTIVE = "star_sword.dispatch.loadhollow.native";

    /** 单个 jar 组最多预生成多少个类（防止误点名超大 jar 把内存/磁盘打满）。 */
    public static final int MAX_CLASSES = 4000;
    /** 单个 jar 组预生成字节总量上限。 */
    public static final long MAX_TOTAL_BYTES = 64L * 1024L * 1024L;
    /** 内嵌 jar 递归深度上限（外层=0）。 */
    public static final int MAX_NESTED_DEPTH = 4;
    /** 单个内嵌 jar 字节上限。 */
    public static final long MAX_NESTED_JAR_BYTES = 32L * 1024L * 1024L;
    /** 整个 jar 组最多接受多少个内嵌 jar（含多层嵌套）。 */
    public static final int MAX_NESTED_JARS = 8;

    private HollowStore() {
    }

    /** 一个已预生成的类。 */
    public static final class Generated {
        public final String internalName;
        public final byte[] bytes;
        public final int methods;

        public Generated(String internalName, byte[] bytes, int methods) {
            this.internalName = internalName;
            this.bytes = bytes;
            this.methods = methods;
        }
    }

    /** 发布结果。 */
    public static final class PublishResult {
        public final boolean ok;
        public final int classes;
        public final boolean nativeActive;
        public final boolean persisted;
        public final String detail;

        PublishResult(boolean ok, int classes, boolean nativeActive, boolean persisted, String detail) {
            this.ok = ok;
            this.classes = classes;
            this.nativeActive = nativeActive;
            this.persisted = persisted;
            this.detail = detail;
        }
    }

    /** 目标来源（jar 组或 classes 目录）；预生成阶段按 tick 逐类读取。 */
    public static final class Source implements AutoCloseable {
        final String jarPath;
        final HollowTargets.JarGroup group;
        private final Map<String, Part> owners;
        private final List<String> names;

        private Source(String jarPath, HollowTargets.JarGroup group,
                       Map<String, Part> owners, List<String> names) {
            this.jarPath = jarPath;
            this.group = group;
            this.owners = owners;
            this.names = List.copyOf(names);
        }

        private static final class Part {
            final HollowTargets.JarMember member;
            final ZipFile zip;
            final Map<String, byte[]> memory;

            Part(HollowTargets.JarMember member, ZipFile zip, Map<String, byte[]> memory) {
                this.member = member;
                this.zip = zip;
                this.memory = memory;
            }

            byte[] read(String internalName) {
                try {
                    if (memory != null) {
                        return memory.get(internalName);
                    }
                    if (zip != null) {
                        ZipEntry entry = zip.getEntry(internalName + ".class");
                        if (entry == null) {
                            return null;
                        }
                        try (InputStream in = zip.getInputStream(entry)) {
                            return in.readAllBytes();
                        }
                    }
                } catch (Throwable ignored) {
                    // 单类读取失败按"这一类没有字节"处理
                }
                return null;
            }
        }

        /** 打开 jar/目录；失败返回 null（调用方记 fail，不中断已完成的 redefine）。 */
        public static Source open(String jarPath) {
            if (jarPath == null || jarPath.isBlank()) {
                return null;
            }
            try {
                Path path = Path.of(jarPath);
                if (Files.isDirectory(path)) {
                    return openDirectory(jarPath, path);
                }
                if (!Files.isRegularFile(path)) {
                    return null;
                }
                String sha = TargetPicker.sha256OfFile(path.toString());
                ZipFile outer = new ZipFile(path.toFile());
                List<HollowTargets.JarMember> members = new ArrayList<>();
                Map<String, Part> owners = new LinkedHashMap<>();
                LinkedHashSet<String> names = new LinkedHashSet<>();
                Map<String, byte[]> outerClasses = new LinkedHashMap<>();
                List<byte[]> pendingNested = new ArrayList<>();
                List<String> pendingRel = new ArrayList<>();
                List<HollowTargets.SkippedJar> skipped = new ArrayList<>();
                int[] nestedTotal = {0};
                try {
                    var entries = outer.entries();
                    while (entries.hasMoreElements() && names.size() < MAX_CLASSES) {
                        ZipEntry entry = entries.nextElement();
                        if (entry.isDirectory()) {
                            continue;
                        }
                        String entryName = entry.getName();
                        if (entryName.endsWith(".class") && !entryName.startsWith("META-INF/")) {
                            String internal = entryName.substring(0,
                                    entryName.length() - ".class".length());
                            if (!HollowTargets.refusedInternalName(internal)
                                    && !owners.containsKey(internal)) {
                                outerClasses.put(internal, null);
                                names.add(internal);
                            }
                        } else if (isNestedJarEntry(entryName)) {
                            if (isVersionedJar(entryName)) {
                                skipped.add(new HollowTargets.SkippedJar(entryName,
                                        "versioned-jar", entry.getSize()));
                                continue;
                            }
                            if (entry.getSize() > MAX_NESTED_JAR_BYTES) {
                                skipped.add(new HollowTargets.SkippedJar(entryName,
                                        "too-large", entry.getSize()));
                                continue;
                            }
                            if (nestedTotal[0] >= MAX_NESTED_JARS) {
                                skipped.add(new HollowTargets.SkippedJar(entryName,
                                        "too-many", entry.getSize()));
                                continue;
                            }
                            byte[] bytes = readEntry(outer, entry, MAX_NESTED_JAR_BYTES);
                            if (bytes == null) {
                                skipped.add(new HollowTargets.SkippedJar(entryName,
                                        "too-large", entry.getSize()));
                                continue;
                            }
                            pendingNested.add(bytes);
                            pendingRel.add(entryName);
                        }
                    }
                    HollowTargets.JarMember outerMember = new HollowTargets.JarMember(
                            "", DispatchPolicy.normalizePath(path.toAbsolutePath().toString()),
                            sha, countClassEntries(outer), new ArrayList<>(outerClasses.keySet()), false);
                    members.add(outerMember);
                    owners.putAll(outerPart(outerMember, outer, outerClasses));
                    for (int i = 0; i < pendingNested.size() && names.size() < MAX_CLASSES; i++) {
                        scanNested(pendingNested.get(i), pendingRel.get(i), pendingRel.get(i),
                                1, members, owners, names, skipped, nestedTotal);
                    }
                    HollowTargets.JarGroup group = new HollowTargets.JarGroup(
                            outerMember.filePath, sha, members, skipped);
                    return new Source(jarPath, group, owners, new ArrayList<>(names));
                } catch (Throwable throwable) {
                    try {
                        outer.close();
                    } catch (IOException ignored) {
                        // 关闭失败不影响已读出的字节
                    }
                    throw throwable;
                }
            } catch (Throwable throwable) {
                log("dispatch.loadhollow source-open-fail path="
                        + DispatchPolicy.describeTarget(jarPath) + " error=" + throwable);
            }
            return null;
        }

        private static Source openDirectory(String jarPath, Path path) throws IOException {
            Map<String, Path> files = new LinkedHashMap<>();
            try (var stream = Files.walk(path)) {
                stream.filter(Files::isRegularFile)
                        .filter(file -> file.getFileName().toString().endsWith(".class"))
                        .sorted()
                        .forEach(file -> {
                            String relative = path.relativize(file).toString()
                                    .replace('\\', '/');
                            files.put(relative.substring(0,
                                    relative.length() - ".class".length()), file);
                        });
            }
            Map<String, Part> owners = new LinkedHashMap<>();
            Map<String, byte[]> memory = new LinkedHashMap<>();
            List<String> names = new ArrayList<>();
            for (Map.Entry<String, Path> entry : files.entrySet()) {
                if (names.size() >= MAX_CLASSES) {
                    break;
                }
                if (HollowTargets.refusedInternalName(entry.getKey())) {
                    continue;
                }
                memory.put(entry.getKey(), Files.readAllBytes(entry.getValue()));
                names.add(entry.getKey());
            }
            HollowTargets.JarMember member = new HollowTargets.JarMember(
                    "", DispatchPolicy.normalizePath(path.toAbsolutePath().toString()),
                    null, memory.size(), names, false);
            Part part = new Part(member, null, memory);
            for (String name : names) {
                owners.put(name, part);
            }
            HollowTargets.JarGroup group = new HollowTargets.JarGroup(
                    member.filePath, null, List.of(member));
            return new Source(jarPath, group, owners, names);
        }

        /** 可打空的候选内部名（已过滤平台/我方/非 class 条目）；外层在前、内嵌在后。 */
        public List<String> names() {
            return names;
        }

        /** 这个来源对应的 jar 组（单 jar 时只有外层成员）。 */
        public HollowTargets.JarGroup group() {
            return group;
        }

        /** 读取某个类的原始字节；失败返回 null。 */
        public byte[] read(String internalName) {
            Part part = owners.get(internalName);
            return part == null ? null : part.read(internalName);
        }

        @Override
        public void close() {
            for (Part part : owners.values()) {
                if (part.zip != null) {
                    try {
                        part.zip.close();
                    } catch (IOException ignored) {
                        // 关闭失败不影响已读出的字节
                    }
                }
            }
        }
    }

    /** 扫描一个 jar 组（外层 + 递归内嵌 jar）；不可读返回 null。 */
    public static HollowTargets.JarGroup scanGroup(String jarPath) {
        try (Source source = Source.open(jarPath)) {
            return source == null ? null : source.group();
        }
    }

    /** 预生成一个类；结构不通过/没有可打空方法返回 null（该 jar 条目跳过，不算失败）。 */
    public static Generated generate(Source source, String internalName, ClassLoader loader) {
        if (source == null || internalName == null) {
            return null;
        }
        byte[] original = source.read(internalName);
        if (original == null) {
            return null;
        }
        HollowPatcher.PatchResult result = HollowPatcher.patch(loader, original);
        if (!result.ok) {
            return null;
        }
        return new Generated(internalName, result.bytes, result.methods);
    }

    /**
     * 落盘并下发。写 classes/ + active.tsv（+ 可选 persist.tsv），设置系统属性。
     * 失败返回 ok=false，不抛异常。
     *
     * @param nativeActive 是否认定 native CFLH 通道可用；true 时 agent fallback 会跳过
     * @param persist      是否原子写持久化清单（调用方必须已过 {@code --confirm}）
     * @param loadedClasses 供 persist 写盘前做 CodeSource 归属校验（可空）
     */
    public static PublishResult publish(HollowTargets.JarGroup group, List<Generated> generated,
                                        boolean nativeActive, boolean persist,
                                        List<Class<?>> loadedClasses) {
        if (generated == null || generated.isEmpty()) {
            return new PublishResult(false, 0, false, false, "no-generated-classes");
        }
        if (group == null) {
            return new PublishResult(false, 0, false, false, "no-jar-group");
        }
        long pid = ProcessHandle.current().pid();
        List<String> names = new ArrayList<>(generated.size());
        for (Generated value : generated) {
            names.add(value.internalName);
        }

        byte[] persistBytes = null;
        if (persist) {
            String mismatch = persistMismatch(group, names, loadedClasses);
            if (mismatch != null) {
                log("dispatch.persist.mismatch " + mismatch);
                return new PublishResult(false, generated.size(), nativeActive, false, mismatch);
            }
            String invalid = HollowTargets.validatePersist(
                    HollowTargets.persistTsv(group, names));
            if (invalid != null) {
                log("dispatch.persist.reject reason=" + invalid
                        + " classes=" + names.size() + " jars=" + group.jarCount());
                return new PublishResult(false, generated.size(), nativeActive, false, invalid);
            }
            persistBytes = HollowTargets.persistTsv(group, names).getBytes(StandardCharsets.UTF_8);
        }

        byte[] tsv = HollowTargets.activeTsv(pid, group.path, group.sha256, group.members, names)
                .getBytes(StandardCharsets.UTF_8);
        StringBuilder detail = new StringBuilder();
        int writtenDirs = 0;
        int persistedDirs = 0;
        for (Path dir : targetDirs()) {
            try {
                writeTo(dir, generated, tsv, persistBytes);
                writtenDirs++;
                if (persistBytes != null) {
                    persistedDirs++;
                }
                detail.append(dir).append(' ');
            } catch (Throwable throwable) {
                detail.append("FAILED:").append(dir).append("(").append(throwable).append(") ");
                log("dispatch.loadhollow.publish.fail dir=" + dir
                        + " error=" + throwable);
            }
        }
        boolean ok = writtenDirs > 0;
        try {
            System.setProperty(PROP_DIR, targetDirs().get(0).toAbsolutePath().toString());
            System.setProperty("star_sword.dispatch.loadhollow.path", group.path == null ? "" : group.path);
            System.setProperty("star_sword.dispatch.loadhollow.sha", group.sha256 == null ? "" : group.sha256);
            System.setProperty("star_sword.dispatch.loadhollow.enabled", ok ? "true" : "false");
            System.setProperty(PROP_NATIVE_ACTIVE, nativeActive ? "true" : "false");
            if (persistBytes != null) {
                System.setProperty("star_sword.dispatch.persist.enabled",
                        persistedDirs > 0 ? "true" : "false");
            }
        } catch (Throwable throwable) {
            log("dispatch.loadhollow.publish.prop-fail error=" + throwable);
        }
        if (ok) {
            log("dispatch.loadhollow publish ok=1 pid=" + pid
                    + " jar=" + DispatchPolicy.describeTarget(group.path)
                    + " sha256=" + DispatchPolicy.shortSha(group.sha256)
                    + " classes=" + generated.size()
                    + " jars=" + group.jarCount()
                    + " nested=" + group.nestedCount()
                    + " native=" + (nativeActive ? 1 : 0)
                    + " persist=" + (persistedDirs > 0 ? 1 : 0)
                    + " dirs=[" + detail.toString().trim() + "]");
        }
        if (persistBytes != null && persistedDirs > 0) {
            log("dispatch.persist.saved path="
                    + primaryDir().resolve("persist.tsv")
                    + " classes=" + names.size()
                    + " jars=" + group.jarCount()
                    + " sha256=" + DispatchPolicy.shortSha(group.sha256)
                    + " 重启后自动生效");
        }
        return new PublishResult(ok, generated.size(), nativeActive, persistedDirs > 0,
                detail.toString().trim());
    }

    /** 兼容入口：按单 jar 扫描成组后发布。 */
    public static PublishResult publish(String jarPath, String jarSha, List<Generated> generated,
                                        boolean nativeActive) {
        HollowTargets.JarGroup group = scanGroup(jarPath);
        if (group == null) {
            return new PublishResult(false, 0, nativeActive, false, "no-jar-group");
        }
        return publish(group, generated, nativeActive, false, List.of());
    }

    /** CodeSource 与 jar 组身份的匹配等级（Java/native 同判据）。 */
    public enum SourceMatch {
        /** 外层路径相等，或内嵌相对路径/SHA 精确命中。 */
        EXACT,
        /** 内嵌相对路径/文件名看起来命中，但拿不到 SHA 或 SHA 不一致。 */
        PATH_ONLY,
        /** 临时解包路径/无扩展名/无法归到任何已知 jar，但类名在内嵌清单里。 */
        UNVERIFIED,
        /** 外层类不匹配，或类名不在组内。 */
        MISMATCH
    }

    private static final java.util.concurrent.atomic.AtomicLong SOURCE_UNVERIFIED_LOGS =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * persist 写盘前的 CodeSource 归属校验：只检查<b>当前已加载</b>的目标类。
     *
     * <p>分级（与 native CFLH 的 persist 复核同一判据）：
     * <ul>
     *   <li>外层类：必须 {@code EXACT}（CodeSource 归一化后等于外层 jar），否则拒绝；</li>
     *   <li>内嵌类：{@code EXACT}/{@code PATH_ONLY} 放行；{@code UNVERIFIED}（临时解包路径/
     *       无 CodeSource，但类名在清单里）放行并记 {@code dispatch.persist.sourceUnverified}
     *       （限频）；类名不在清单里根本不会进入这里。</li>
     * </ul>
     *
     * @return {@code null}=通过；否则返回一行机器可读的 mismatch 描述
     */
    public static String persistMismatch(HollowTargets.JarGroup group, List<String> names,
                                         List<Class<?>> loadedClasses) {
        if (group == null || names == null || names.isEmpty() || loadedClasses == null) {
            return null;
        }
        Set<String> wanted = Set.copyOf(names);
        for (Class<?> type : loadedClasses) {
            if (type == null) {
                continue;
            }
            String internal = HollowTargets.internalName(type.getName());
            if (!wanted.contains(internal)) {
                continue;
            }
            String source = TargetPicker.sourcePath(type);
            SourceMatch match = classifySource(source, group, internal);
            if (group.fromNested(internal)) {
                if (match == SourceMatch.EXACT || match == SourceMatch.PATH_ONLY) {
                    continue;
                }
                if (match == SourceMatch.UNVERIFIED) {
                    logSourceUnverified(internal, source);
                    continue;
                }
                return "class=" + internal + " source="
                        + DispatchPolicy.describeTarget(source)
                        + " expected=nested-in-group action=refusePersist";
            }
            // 外层类只认 CodeSource 归一化后等于外层 jar；不接受内嵌路径/SHA 兜底。
            if (!sourceIsOuter(source, group)) {
                return "class=" + internal + " source="
                        + DispatchPolicy.describeTarget(source)
                        + " expected=" + DispatchPolicy.describeTarget(group.path)
                        + " action=refusePersist";
            }
        }
        return null;
    }

    /**
     * CodeSource 是否<b>严格</b>归属外层 jar（外层类的唯一放行判据）。
     * 归一化 {@code union:/...} 后要求路径等于外层 jar；不接受内嵌相对路径或 SHA。
     */
    public static boolean sourceIsOuter(String sourcePath, HollowTargets.JarGroup group) {
        if (sourcePath == null || group == null || group.path == null) {
            return false;
        }
        String raw = DispatchPolicy.normalizePath(sourcePath);
        if (raw.regionMatches(true, 0, "union:", 0, 6)) {
            String parsed = TargetPicker.parseUnionLocation(raw);
            if (parsed == null) {
                return false;
            }
            raw = DispatchPolicy.normalizePath(parsed);
        }
        String outer = DispatchPolicy.normalizePath(group.path);
        return !outer.isEmpty() && (raw.equals(outer) || raw.startsWith(outer + "!")
                || raw.startsWith(outer + "/"));
    }

    /**
     * CodeSource 路径相对 jar 组的归属等级（纯函数，diag/persist/测试共用）。
     *
     * <p>SHA 优先：文件名像内嵌 jar 但 SHA 对不上时不会只凭名字放行；只有拿不到 SHA
     * （目录/不可读）才降级为 {@code PATH_ONLY}。外层永远只认路径相等。
     */
    public static SourceMatch classifySource(String sourcePath, HollowTargets.JarGroup group,
                                             String internalName) {
        if (group == null || internalName == null || !group.containsClass(internalName)) {
            return SourceMatch.MISMATCH;
        }
        boolean nested = group.fromNested(internalName);
        if (sourcePath == null || sourcePath.isBlank()) {
            return nested ? SourceMatch.UNVERIFIED : SourceMatch.MISMATCH;
        }
        String raw = DispatchPolicy.normalizePath(sourcePath);
        if (raw.regionMatches(true, 0, "union:", 0, 6)) {
            String parsed = TargetPicker.parseUnionLocation(raw);
            if (parsed == null) {
                return nested ? SourceMatch.UNVERIFIED : SourceMatch.MISMATCH;
            }
            raw = DispatchPolicy.normalizePath(parsed);
        }
        if (sourceIsOuter(raw, group)) {
            return SourceMatch.EXACT;
        }
        // 外层类只认外层路径；下面的内嵌路径/SHA 兜底只对内嵌类生效。
        if (!nested) {
            return SourceMatch.MISMATCH;
        }

        HollowTargets.JarMember pathMember = null;
        HollowTargets.JarMember nameMember = null;
        for (HollowTargets.JarMember member : group.members) {
            if (!member.nested) {
                continue;
            }
            String rel = DispatchPolicy.normalizePath(member.relativePath);
            if (!rel.isEmpty() && (raw.equals(rel) || raw.endsWith("/" + rel))) {
                pathMember = member;
                break;
            }
            String base = rel.substring(rel.lastIndexOf('/') + 1);
            if (!base.isEmpty() && raw.endsWith("/" + base)) {
                nameMember = member;
            }
        }
        String sha = fileSha(sourcePath);
        if (sha != null) {
            for (HollowTargets.JarMember member : group.members) {
                if (member.nested && sha.equalsIgnoreCase(member.sha256)) {
                    return SourceMatch.EXACT; // SHA 身份优先，文件名可以任意
                }
            }
        }
        if (pathMember != null || nameMember != null) {
            return SourceMatch.PATH_ONLY;
        }
        return nested ? SourceMatch.UNVERIFIED : SourceMatch.MISMATCH;
    }

    /** CodeSource 路径是否属于 jar 组（外层、内嵌路径或 SHA 命中；不按类名猜）。 */
    public static boolean belongsToGroup(String sourcePath, HollowTargets.JarGroup group) {
        if (sourcePath == null || group == null) {
            return false;
        }
        String raw = DispatchPolicy.normalizePath(sourcePath);
        if (raw.regionMatches(true, 0, "union:", 0, 6)) {
            String parsed = TargetPicker.parseUnionLocation(raw);
            if (parsed == null) {
                return false;
            }
            raw = DispatchPolicy.normalizePath(parsed);
        }
        String outer = DispatchPolicy.normalizePath(group.path);
        if (!outer.isEmpty() && (raw.equals(outer) || raw.startsWith(outer + "!")
                || raw.startsWith(outer + "/"))) {
            return true;
        }
        for (HollowTargets.JarMember member : group.members) {
            if (!member.nested) {
                continue;
            }
            String rel = DispatchPolicy.normalizePath(member.relativePath);
            if (!rel.isEmpty() && (raw.equals(rel) || raw.endsWith("/" + rel))) {
                return true;
            }
            String base = rel.substring(rel.lastIndexOf('/') + 1);
            if (!base.isEmpty() && raw.endsWith("/" + base)) {
                return true;
            }
        }
        String sha = fileSha(sourcePath);
        if (sha != null) {
            for (HollowTargets.JarMember member : group.members) {
                if (member.nested && sha.equalsIgnoreCase(member.sha256)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String fileSha(String sourcePath) {
        try {
            Path file = Path.of(sourcePath);
            if (Files.isRegularFile(file)) {
                return TargetPicker.sha256OfFile(file.toString());
            }
        } catch (Throwable ignored) {
            // 路径不可解析/文件被锁：按拿不到 SHA 处理
        }
        return null;
    }

    private static void logSourceUnverified(String internal, String source) {
        long count = SOURCE_UNVERIFIED_LOGS.incrementAndGet();
        if (count <= 20 || (count % 100) == 0) {
            log("dispatch.persist.sourceUnverified class=" + internal
                    + " source=" + DispatchPolicy.describeTarget(source)
                    + " action=allow count=" + count);
        }
    }

    /**
     * native CFLH 通道是否可用。
     *
     * <p>判据：显式属性 {@value #PROP_NATIVE_ACTIVE}=true（测试/运维强制），或启动参数里有我方
     * {@code -agentpath:...star_sword_jvmti...}。运行期 attach 的情形保守返回 false：
     * 让 agent fallback 继续兜底，宁可双重覆盖也不让加载期出现空窗。
     */
    public static boolean nativeChannelAvailable() {
        try {
            if (truthy(System.getProperty(PROP_NATIVE_ACTIVE))) {
                return true;
            }
            NativeChannel.StartupEntry entry = NativeChannel.startupEntry();
            return entry != null && entry.nativeAgentpath;
        } catch (Throwable throwable) {
            return false;
        }
    }

    /**
     * 只武装 agent fallback（不写盘/无 native 时用）：把路径 + SHA 写进系统属性，
     * 让 agent 的 {@code DispatchLoadTransformer} 在链上现场生成打空字节。
     */
    public static void armFallback(String jarPath, String jarSha) {
        try {
            System.setProperty("star_sword.dispatch.loadhollow.path", jarPath == null ? "" : jarPath);
            System.setProperty("star_sword.dispatch.loadhollow.sha", jarSha == null ? "" : jarSha);
            System.setProperty("star_sword.dispatch.loadhollow.enabled", "true");
            System.setProperty(PROP_NATIVE_ACTIVE, "false");
            log("dispatch.loadhollow fallback-arm path="
                    + DispatchPolicy.describeTarget(jarPath)
                    + " sha256=" + DispatchPolicy.shortSha(jarSha));
        } catch (Throwable throwable) {
            log("dispatch.loadhollow fallback-arm-fail error=" + throwable);
        }
    }

    /** status 命令的加载期一行（active.tsv 是否存在、PID 是否匹配、预生成类数）。 */
    public static String statusLine() {
        try {
            Path active = primaryDir().resolve("active.tsv");
            if (!Files.isRegularFile(active)) {
                return "加载期打空: 未下发（无 native / 未点名 jar）";
            }
            String tsv = Files.readString(active, StandardCharsets.UTF_8);
            long pid = HollowTargets.parsePid(tsv);
            long self = ProcessHandle.current().pid();
            int count = HollowTargets.parseClassNames(tsv).size();
            return "加载期打空: pid=" + pid + (pid == self ? "(本进程)" : "(已失效)")
                    + " 预生成类=" + count + " native=" + (nativeChannelAvailable() ? 1 : 0)
                    + " dir=" + active.getParent();
        } catch (Throwable throwable) {
            return "加载期打空: 读取失败 " + throwable;
        }
    }

    /**
     * status 命令的持久化一行：persist.tsv 是否存在/合法、native 是否已加载、命中计数。
     *
     * <p>命中计数来自 native 写的 {@code persist.status}（初始化时写 loaded/classes/jars，
     * 每 100 次命中与 VMDeath 时刷新 hits）。
     */
    public static String persistStatusLine() {
        try {
            Path persist = primaryDir().resolve("persist.tsv");
            if (!Files.isRegularFile(persist)) {
                return "持久化: 未生成/未加载（hollow --persist --confirm 后写入；重启后自动生效）";
            }
            String tsv = Files.readString(persist, StandardCharsets.UTF_8);
            String invalid = HollowTargets.validatePersist(tsv);
            if (invalid != null) {
                return "持久化: 文件非法 reason=" + invalid + " path=" + persist;
            }
            int count = HollowTargets.parsePersistClassNames(tsv).size();
            int jars = 1 + HollowTargets.parsePersistNested(tsv).size();
            Map<String, String> status = readStatus(primaryDir().resolve("persist.status"));
            boolean loadedNow = "1".equals(status.get("loaded"))
                    && String.valueOf(ProcessHandle.current().pid()).equals(status.get("pid"));
            return "持久化: classes=" + count + " jars=" + jars
                    + " sha256=" + DispatchPolicy.shortSha(HollowTargets.parsePersistSha(tsv))
                    + " native=" + (loadedNow ? "已加载" : "未加载/未重启")
                    + " hits=" + status.getOrDefault("hits", "0")
                    + " exact=" + status.getOrDefault("exact", "0")
                    + " unverified=" + status.getOrDefault("unverified", "0")
                    + " refused=" + status.getOrDefault("refused", status.getOrDefault("mismatch", "0"))
                    + " path=" + persist;
        } catch (Throwable throwable) {
            return "持久化: 读取失败 " + throwable;
        }
    }

    /** persist clear：删掉持久化清单与 native 状态文件；不影响本次进程的 active.tsv/classes。 */
    public static int clearPersist() {
        int removed = 0;
        for (Path dir : targetDirs()) {
            for (String name : List.of("persist.tsv", "persist.tsv.tmp", "persist.status",
                    "persist.status.tmp")) {
                try {
                    if (Files.deleteIfExists(dir.resolve(name))) {
                        removed++;
                    }
                } catch (Throwable ignored) {
                    // 清理失败只影响诊断；下次 clear 会再试
                }
            }
        }
        try {
            System.clearProperty("star_sword.dispatch.persist.enabled");
        } catch (Throwable ignored) {
            // 进程退出后属性自然消失
        }
        log("dispatch.persist.clear removed=" + removed);
        return removed;
    }

    /** 主工作目录下的 hollow 目录（native 默认读这里）。 */
    public static Path primaryDir() {
        return targetDirs().get(0);
    }

    /** 读 active.tsv 原文（诊断用）；不存在返回空串。 */
    public static String readActiveTsv() {
        return readQuietly(primaryDir().resolve("active.tsv"));
    }

    /** 读 persist.tsv 原文（诊断用）；不存在返回空串。 */
    public static String readPersistTsv() {
        return readQuietly(primaryDir().resolve("persist.tsv"));
    }

    /** 停机清理：删掉 active.tsv（进程内撤销）；classes/persist 留作诊断与重启生效。 */
    public static void clear() {
        for (Path dir : targetDirs()) {
            try {
                Files.deleteIfExists(dir.resolve("active.tsv"));
            } catch (Throwable ignored) {
                // 清理失败只影响诊断；PID 门仍然是最终保障
            }
        }
        try {
            System.clearProperty(PROP_DIR);
            System.clearProperty(PROP_NATIVE_ACTIVE);
        } catch (Throwable ignored) {
            // 进程退出后属性自然消失
        }
    }

    /** 写入目录：先清掉旧 classes，再逐类写文件，最后原子替换 active.tsv / persist.tsv。 */
    private static void writeTo(Path dir, List<Generated> generated, byte[] tsv,
                                byte[] persistBytes) throws IOException {
        Path classes = dir.resolve("classes");
        deleteRecursively(classes);
        Files.createDirectories(classes);
        for (Generated value : generated) {
            Path file = classes.resolve(value.internalName + ".class");
            Files.createDirectories(file.getParent());
            Files.write(file, value.bytes);
        }
        atomicWrite(dir.resolve("active.tsv"), tsv);
        if (persistBytes != null) {
            atomicWrite(dir.resolve("persist.tsv"), persistBytes);
        }
        log("dispatch.loadhollow.write dir=" + dir
                + " classes=" + generated.size() + " persist=" + (persistBytes != null ? 1 : 0));
    }

    /** 同目录 tmp + 原子 rename；ATOMIC_MOVE 不支持时退化为普通替换。 */
    private static void atomicWrite(Path target, byte[] bytes) throws IOException {
        Files.createDirectories(target.getParent());
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(temp, bytes);
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (Throwable atomicFailed) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }

    /** native 默认读工作目录；同时覆盖 gameDir（两者通常相同）。 */
    private static List<Path> targetDirs() {
        List<Path> out = new ArrayList<>(2);
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize()
                .resolve(RELATIVE_DIR);
        out.add(cwd);
        Path game = gameDir();
        if (game != null) {
            Path candidate = game.toAbsolutePath().normalize().resolve(RELATIVE_DIR);
            if (!candidate.equals(cwd)) {
                out.add(candidate);
            }
        }
        return out;
    }

    /** Forge gameDir；拿不到时返回 null（只用工作目录）。用反射避免离线测试链接 Forge。 */
    private static Path gameDir() {
        try {
            Class<?> loader = Class.forName("net.minecraftforge.fml.loading.FMLLoader");
            Object result = loader.getMethod("getGamePath").invoke(null);
            return result instanceof Path path ? path : null;
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static Map<String, String> readStatus(Path file) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            if (!Files.isRegularFile(file)) {
                return out;
            }
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                out.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip());
            }
        } catch (Throwable ignored) {
            // 状态文件只是诊断
        }
        return out;
    }

    private static String readQuietly(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
        } catch (Throwable throwable) {
            return "";
        }
    }

    private static boolean truthy(String value) {
        return value != null && ("1".equals(value) || "true".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value));
    }

    /** 日志通道不可用（离线回归/早期类加载）时绝不让 dispatch 本身失败。 */
    private static void log(String message) {
        try {
            ModLog.log("agent", message);
        } catch (Throwable ignored) {
            // 没有 log4j/Forge 时只是不写日志
        }
    }

    // ---------- 内嵌 jar 扫描辅助 ----------

    private static boolean isNestedJarEntry(String entryName) {
        return entryName != null && entryName.length() > 4
                && !entryName.endsWith("/")
                && entryName.toLowerCase(java.util.Locale.ROOT).endsWith(".jar");
    }

    /** {@code META-INF/versions/**} 里的 jar 是 JDK 多版本资源，不是模组内嵌 jar。 */
    private static boolean isVersionedJar(String entryName) {
        return entryName != null
                && entryName.toLowerCase(java.util.Locale.ROOT)
                .startsWith("meta-inf/versions/");
    }

    private static byte[] readEntry(ZipFile zip, ZipEntry entry, long maxBytes) {
        try (InputStream in = zip.getInputStream(entry)) {
            return readLimited(in, maxBytes);
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static byte[] readLimited(InputStream in, long maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) > 0) {
            total += read;
            if (total > maxBytes) {
                return null;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static int countClassEntries(ZipFile zip) {
        int count = 0;
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            String name = entries.nextElement().getName();
            if (name.endsWith(".class") && !name.startsWith("META-INF/")) {
                count++;
            }
        }
        return count;
    }

    private static Map<String, Source.Part> outerPart(HollowTargets.JarMember member, ZipFile zip,
                                               Map<String, byte[]> classNames) {
        Map<String, Source.Part> out = new LinkedHashMap<>();
        Source.Part part = new Source.Part(member, zip, null);
        for (String name : classNames.keySet()) {
            out.put(name, part);
        }
        return out;
    }

    /**
     * 递归扫描内嵌 jar（任意相对路径，只要条目名以 {@code .jar} 结尾）：class entry 读进内存，
     * 内嵌 jar 继续下一层。单层字节/深度/总个数超限只跳过该内嵌 jar，不影响外层；
     * 所有跳过都写入 {@code skipped}，由 diag 列出。
     */
    private static void scanNested(byte[] jarBytes, String relativePath, String displayPath,
                                   int depth, List<HollowTargets.JarMember> members,
                                   Map<String, Source.Part> owners, Set<String> names,
                                   List<HollowTargets.SkippedJar> skipped, int[] nestedTotal) {
        if (jarBytes == null) {
            return;
        }
        if (depth > MAX_NESTED_DEPTH) {
            skipped.add(new HollowTargets.SkippedJar(relativePath, "too-deep", jarBytes.length));
            return;
        }
        if (nestedTotal[0] >= MAX_NESTED_JARS) {
            skipped.add(new HollowTargets.SkippedJar(relativePath, "too-many", jarBytes.length));
            return;
        }
        if (names.size() >= MAX_CLASSES) {
            skipped.add(new HollowTargets.SkippedJar(relativePath, "class-limit", jarBytes.length));
            return;
        }
        Map<String, byte[]> classes = new LinkedHashMap<>();
        List<byte[]> childJars = new ArrayList<>();
        List<String> childPaths = new ArrayList<>();
        int totalClasses = 0;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(jarBytes))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null && names.size() + classes.size() < MAX_CLASSES) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (name.endsWith(".class") && !name.startsWith("META-INF/")) {
                    totalClasses++;
                    String internal = name.substring(0, name.length() - ".class".length());
                    if (!HollowTargets.refusedInternalName(internal) && !owners.containsKey(internal)
                            && !names.contains(internal)) {
                        byte[] bytes = readLimited(in, MAX_NESTED_JAR_BYTES);
                        if (bytes != null) {
                            classes.put(internal, bytes);
                        }
                    }
                } else if (isNestedJarEntry(name)) {
                    String childRel = relativePath + "!/" + name;
                    if (isVersionedJar(name)) {
                        skipped.add(new HollowTargets.SkippedJar(childRel, "versioned-jar",
                                entry.getSize()));
                        continue;
                    }
                    if (entry.getSize() > MAX_NESTED_JAR_BYTES) {
                        skipped.add(new HollowTargets.SkippedJar(childRel, "too-large",
                                entry.getSize()));
                        continue;
                    }
                    if (nestedTotal[0] >= MAX_NESTED_JARS) {
                        skipped.add(new HollowTargets.SkippedJar(childRel, "too-many",
                                entry.getSize()));
                        continue;
                    }
                    byte[] bytes = readLimited(in, MAX_NESTED_JAR_BYTES);
                    if (bytes == null) {
                        skipped.add(new HollowTargets.SkippedJar(childRel, "too-large",
                                entry.getSize()));
                        continue;
                    }
                    childJars.add(bytes);
                    childPaths.add(childRel);
                }
            }
        } catch (Throwable throwable) {
            log("dispatch.loadhollow nested-scan-fail path="
                    + DispatchPolicy.describeTarget(displayPath) + " error=" + throwable);
            skipped.add(new HollowTargets.SkippedJar(relativePath, "read-failed", jarBytes.length));
            return;
        }
        if (classes.isEmpty() && childJars.isEmpty()) {
            skipped.add(new HollowTargets.SkippedJar(relativePath, "no-classes", jarBytes.length));
            return;
        }
        String sha = DispatchPolicy.sha256(jarBytes);
        HollowTargets.JarMember member = new HollowTargets.JarMember(
                relativePath, relativePath, sha, totalClasses, new ArrayList<>(classes.keySet()), true);
        members.add(member);
        nestedTotal[0]++;
        Source.Part part = new Source.Part(member, null, classes);
        for (String name : classes.keySet()) {
            owners.put(name, part);
            names.add(name);
        }
        for (int i = 0; i < childJars.size(); i++) {
            scanNested(childJars.get(i), childPaths.get(i), childPaths.get(i), depth + 1,
                    members, owners, names, skipped, nestedTotal);
        }
    }
}
