package cn.autoforged.star_sword_mod_1785589476.pluginguard;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import cn.autoforged.star_sword_mod_1785589476.pluginguard.GuardTag.Candidate;

/**
 * 对手 jar 的<b>常量池扫描器</b>：不加载类、不执行代码，逐 {@code .class} 走一遍
 * classfile constant_pool，用 {@link GuardTag} 的片段规则打标。
 *
 * <p>常量池 walker 自己写（支持 long/double 占两个槽），不依赖 ASM；因此可在游戏未启动、
 * 甚至目标 jar 的依赖全部缺失时离线跑。
 *
 * <p>插件型类判定有两条线：
 * <ol>
 *   <li>{@code META-INF/services/<service>} 里被声明的实现类；</li>
 *   <li>{@code super} 或接口命中已知服务接口前缀（{@link GuardTag#isServiceType}）。</li>
 * </ol>
 */
public final class PluginGuardScanner {

    /** 日志行前缀；批量与测试共用。 */
    public static final String CANDIDATE_LOG_PREFIX = "pluginguard.candidate ";

    private PluginGuardScanner() {
    }

    /** 扫一个 jar。 */
    public static ScanResult scanJar(Path jar) throws IOException {
        return scanJar(jar, null);
    }

    /**
     * 扫一个 jar。
     *
     * @param log 候选日志行接收器（null = 不打印）；每行形如
     *            {@code pluginguard.candidate class=a/b/C tags=loader}
     */
    public static ScanResult scanJar(Path jar, Consumer<String> log) throws IOException {
        if (jar == null) {
            throw new IOException("jar-null");
        }
        if (!Files.isRegularFile(jar)) {
            throw new IOException("jar-missing:" + jar);
        }
        String sha256 = sha256(Files.readAllBytes(jar));
        List<Candidate> candidates = new ArrayList<>();
        Map<String, Set<GuardTag.Tag>> tags = new LinkedHashMap<>();
        List<String> failures = new ArrayList<>();
        List<String> logLines = new ArrayList<>();
        Set<String> declared = new LinkedHashSet<>();
        Set<String> serviceInterfaces = new LinkedHashSet<>();
        Map<String, ClassFileInfo> infos = new LinkedHashMap<>();

        try (JarFile jarFile = new JarFile(jar.toFile(), false)) {
            for (JarEntry entry : Collections.list(jarFile.entries())) {
                String entryName = entry.getName();
                if (entry.isDirectory()) {
                    continue;
                }
                if (entryName.startsWith("META-INF/services/")) {
                    String service = entryName.substring("META-INF/services/".length());
                    if (service.isEmpty() || service.endsWith("/")) {
                        continue;
                    }
                    serviceInterfaces.add(service.replace('.', '/'));
                    try (InputStream in = jarFile.getInputStream(entry)) {
                        for (String line : readServiceLines(in)) {
                            declared.add(line);
                        }
                    } catch (IOException io) {
                        failures.add("services:" + entryName + ":" + io.getMessage());
                    }
                    continue;
                }
                if (!entryName.endsWith(".class")) {
                    continue;
                }
                String internal = entryName.substring(0, entryName.length() - ".class".length());
                try (InputStream in = jarFile.getInputStream(entry)) {
                    ClassFileInfo info = parse(in.readAllBytes());
                    if (info.name().isEmpty()) {
                        info = info.withName(internal);
                    }
                    infos.put(info.name(), info);
                } catch (IOException | RuntimeException ex) {
                    failures.add("class:" + internal + ":" + ex.getClass().getSimpleName());
                }
            }
        }

        Set<String> plugins = new LinkedHashSet<>();
        for (ClassFileInfo info : infos.values()) {
            // 打标时排除类对自己的引用：否则服务接口自己的名字会把自己打成“加载器”。
            List<String> tagRefs = new ArrayList<>(info.references().size());
            for (String reference : info.references()) {
                if (!info.name().equals(reference)) {
                    tagRefs.add(reference);
                }
            }
            Set<GuardTag.Tag> classTags = GuardTag.classify(tagRefs);
            if (!classTags.isEmpty()) {
                tags.put(info.name(), classTags);
                Candidate candidate = new Candidate(info.name(), classTags,
                        GuardTag.reasons(tagRefs));
                candidates.add(candidate);
                logLines.add(candidate.logLine());
            }
            boolean plugin = declared.contains(info.name())
                    || GuardTag.isServiceType(info.superName())
                    || info.interfaces().stream().anyMatch(GuardTag::isServiceType);
            if (plugin) {
                plugins.add(info.name());
            }
        }
        // services 里声明了但 jar 内没有对应 .class 的实现类也要显示（可能是内嵌/拆包）。
        for (String name : declared) {
            if (!infos.containsKey(name)) {
                failures.add("service-missing-class:" + name);
            }
        }
        if (log != null) {
            for (String line : logLines) {
                log.accept(line);
            }
        }
        return new ScanResult(jar, sha256, infos.size(), candidates, List.copyOf(plugins),
                List.copyOf(serviceInterfaces), tags, logLines, failures);
    }

    /**
     * 扫一个目录下的所有 {@code *.jar}（非递归；mods 目录形态）。
     * 目录不存在或没 jar 时返回空结果，不抛异常。
     */
    public static DirResult scanDir(Path dir) {
        return scanDir(dir, null);
    }

    /** 扫目录并透传每个候选日志行。 */
    public static DirResult scanDir(Path dir, Consumer<String> log) {
        List<ScanResult> results = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        if (dir != null && Files.isDirectory(dir)) {
            try (var stream = Files.list(dir)) {
                List<Path> jars = stream
                        .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT)
                                .endsWith(".jar"))
                        .filter(Files::isRegularFile)
                        .sorted()
                        .toList();
                for (Path jar : jars) {
                    try {
                        results.add(scanJar(jar, null));
                    } catch (IOException | RuntimeException ex) {
                        failures.add("jar:" + jar.getFileName() + ":" + ex.getMessage());
                    }
                }
            } catch (IOException io) {
                failures.add("dir:" + dir + ":" + io.getMessage());
            }
        }
        if (log != null) {
            for (ScanResult result : results) {
                for (String line : result.logLines()) {
                    log.accept(line);
                }
            }
        }
        return new DirResult(results, failures);
    }

    /**
     * 只取一个 jar 里所有被引用的内部名（其它 jar 的常量池 = 依赖证据）。
     * jar 打不开时返回空集合。
     */
    public static Set<String> scanReferences(Path jar) {
        Set<String> refs = new LinkedHashSet<>();
        if (jar == null || !Files.isRegularFile(jar)) {
            return refs;
        }
        try (JarFile jarFile = new JarFile(jar.toFile(), false)) {
            for (JarEntry entry : Collections.list(jarFile.entries())) {
                if (entry.isDirectory() || !entry.getName().endsWith(".class")) {
                    continue;
                }
                try (InputStream in = jarFile.getInputStream(entry)) {
                    refs.addAll(parse(in.readAllBytes()).classRefs());
                } catch (IOException | RuntimeException ignored) {
                    // 坏 entry 跳过：依赖扫描是保守判定，不因单个坏类阻断整个流程。
                }
            }
        } catch (IOException ignored) {
            return refs;
        }
        return refs;
    }

    /** 读 classfile：常量池 + 类头（this/super/interfaces）。 */
    public static ClassFileInfo parse(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < 10) {
            throw new IOException("class-too-short");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != 0xCAFEBABE) {
                throw new IOException("bad-magic");
            }
            in.readUnsignedShort(); // minor
            int major = in.readUnsignedShort();
            int constantPoolCount = in.readUnsignedShort();
            String[] utf8 = new String[constantPoolCount];
            int[] classNameIndex = new int[constantPoolCount];
            for (int i = 1; i < constantPoolCount; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf8[i] = readModifiedUtf8(in);
                    case 3, 4 -> in.skipNBytes(4);           // Integer / Float
                    case 5, 6 -> {                            // Long / Double：占两个槽
                        in.skipNBytes(8);
                        i++;
                    }
                    case 7 -> classNameIndex[i] = in.readUnsignedShort(); // Class
                    case 8, 16, 19, 20 -> in.skipNBytes(2);   // String/MethodType/Module/Package
                    case 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);
                    case 15 -> in.skipNBytes(3);              // MethodHandle
                    default -> throw new IOException("unsupported constant pool tag " + tag);
                }
            }
            int access = in.readUnsignedShort();
            String thisName = resolveClass(utf8, classNameIndex, in.readUnsignedShort());
            int superIndex = in.readUnsignedShort();
            String superName = superIndex == 0
                    ? "" : resolveClass(utf8, classNameIndex, superIndex);
            int interfaceCount = in.readUnsignedShort();
            List<String> interfaces = new ArrayList<>(interfaceCount);
            for (int i = 0; i < interfaceCount; i++) {
                interfaces.add(resolveClass(utf8, classNameIndex, in.readUnsignedShort()));
            }

            Set<String> classRefs = new LinkedHashSet<>();
            for (int i = 1; i < constantPoolCount; i++) {
                if (classNameIndex[i] > 0) {
                    String name = utf8At(utf8, classNameIndex[i]);
                    if (!name.isEmpty()) {
                        classRefs.add(name);
                    }
                }
            }
            Set<String> references = new LinkedHashSet<>(classRefs);
            for (String text : utf8) {
                if (text == null) {
                    continue;
                }
                references.add(text);
                references.addAll(typeRefs(text));
            }
            return new ClassFileInfo(thisName, superName, List.copyOf(interfaces), major,
                    access, List.copyOf(classRefs), List.copyOf(references), constantPoolCount);
        }
    }

    /** 文件 SHA-256（64 位小写 hex）。 */
    public static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes == null ? new byte[0] : bytes);
            StringBuilder out = new StringBuilder(64);
            for (byte value : hash) {
                out.append(Character.forDigit((value >> 4) & 0xF, 16));
                out.append(Character.forDigit(value & 0xF, 16));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("sha-256 unavailable", ex);
        }
    }

    /** 服务文件：忽略 {@code #} 注释与空行，类名二进制 → 内部名。 */
    private static List<String> readServiceLines(InputStream in) throws IOException {
        String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        List<String> out = new ArrayList<>();
        for (String raw : text.split("\\R")) {
            String line = raw;
            int hash = line.indexOf('#');
            if (hash >= 0) {
                line = line.substring(0, hash);
            }
            line = line.strip();
            if (line.isEmpty()) {
                continue;
            }
            out.add(line.replace('.', '/'));
        }
        return out;
    }

    /** 从描述符/签名/泛型文本里抽 {@code L...;} 类型。 */
    private static List<String> typeRefs(String text) {
        if (text == null || text.indexOf('L') < 0) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        int index = 0;
        while (index < text.length()) {
            int start = text.indexOf('L', index);
            if (start < 0) {
                break;
            }
            int end = start + 1;
            while (end < text.length()) {
                char c = text.charAt(end);
                if (c == ';' || c == '<') {
                    break;
                }
                end++;
            }
            if (end < text.length() && text.charAt(end) == ';') {
                String candidate = text.substring(start + 1, end);
                if (candidate.indexOf('/') > 0 && !candidate.contains(".")) {
                    out.add(candidate);
                }
            }
            index = end + 1;
        }
        return out;
    }

    private static String utf8At(String[] utf8, int index) {
        if (index <= 0 || index >= utf8.length || utf8[index] == null) {
            return "";
        }
        return utf8[index];
    }

    /** 常量池 {@code CONSTANT_Class} 索引 → 内部名（两跳：Class → Utf8）。 */
    private static String resolveClass(String[] utf8, int[] classNameIndex, int classIndex) {
        if (classIndex <= 0 || classIndex >= classNameIndex.length) {
            return "";
        }
        return utf8At(utf8, classNameIndex[classIndex]);
    }

    private static String readModifiedUtf8(DataInputStream in) throws IOException {
        int length = in.readUnsignedShort();
        byte[] raw = new byte[length];
        in.readFully(raw);
        return new String(raw, StandardCharsets.UTF_8);
    }

    /** 单个 classfile 的解析结果。 */
    public static final class ClassFileInfo {
        private final String name;
        private final String superName;
        private final List<String> interfaces;
        private final int majorVersion;
        private final int access;
        private final List<String> classRefs;
        private final List<String> references;
        private final int constantPoolCount;

        ClassFileInfo(String name, String superName, List<String> interfaces, int majorVersion,
                      int access, List<String> classRefs, List<String> references,
                      int constantPoolCount) {
            this.name = name == null ? "" : name;
            this.superName = superName == null ? "" : superName;
            this.interfaces = interfaces == null ? List.of() : List.copyOf(interfaces);
            this.majorVersion = majorVersion;
            this.access = access;
            this.classRefs = classRefs == null ? List.of() : List.copyOf(classRefs);
            this.references = references == null ? List.of() : List.copyOf(references);
            this.constantPoolCount = constantPoolCount;
        }

        ClassFileInfo withName(String other) {
            return new ClassFileInfo(other, superName, interfaces, majorVersion, access,
                    classRefs, references, constantPoolCount);
        }

        public String name() {
            return name;
        }

        public String superName() {
            return superName;
        }

        public List<String> interfaces() {
            return interfaces;
        }

        public int majorVersion() {
            return majorVersion;
        }

        public int access() {
            return access;
        }

        /** {@code Class} 常量引用的内部名。 */
        public List<String> classRefs() {
            return classRefs;
        }

        /** 打标用引用集合：类引用 + 全部 UTF8 + 描述符里抽出的类型。 */
        public List<String> references() {
            return references;
        }

        public int constantPoolCount() {
            return constantPoolCount;
        }

        public Set<GuardTag.Tag> tags() {
            return GuardTag.classify(references);
        }
    }

    /** 一个 jar 的扫描结果。 */
    public static final class ScanResult {
        private final Path jar;
        private final String sha256;
        private final int classCount;
        private final List<Candidate> candidates;
        private final List<String> pluginClasses;
        private final List<String> serviceInterfaces;
        private final Map<String, Set<GuardTag.Tag>> tags;
        private final List<String> logLines;
        private final List<String> failures;

        ScanResult(Path jar, String sha256, int classCount, List<Candidate> candidates,
                   List<String> pluginClasses, List<String> serviceInterfaces,
                   Map<String, Set<GuardTag.Tag>> tags, List<String> logLines,
                   List<String> failures) {
            this.jar = jar;
            this.sha256 = sha256 == null ? "" : sha256;
            this.classCount = classCount;
            this.candidates = candidates == null ? List.of() : List.copyOf(candidates);
            this.pluginClasses = pluginClasses == null ? List.of() : List.copyOf(pluginClasses);
            this.serviceInterfaces = serviceInterfaces == null
                    ? List.of() : List.copyOf(serviceInterfaces);
            this.tags = tags == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(tags));
            this.logLines = logLines == null ? List.of() : List.copyOf(logLines);
            this.failures = failures == null ? List.of() : List.copyOf(failures);
        }

        public Path jar() {
            return jar;
        }

        public String sha256() {
            return sha256;
        }

        /** jar 内实际解析成功的 .class 数。 */
        public int classCount() {
            return classCount;
        }

        public List<Candidate> candidates() {
            return candidates;
        }

        /** 插件型类（services 声明或实现已知服务接口）。 */
        public List<String> pluginClasses() {
            return pluginClasses;
        }

        public List<String> serviceInterfaces() {
            return serviceInterfaces;
        }

        public Map<String, Set<GuardTag.Tag>> tags() {
            return tags;
        }

        public List<String> logLines() {
            return logLines;
        }

        public List<String> failures() {
            return failures;
        }

        public Set<GuardTag.Tag> tags(String internalName) {
            return tags.getOrDefault(internalName, Set.of());
        }

        public Candidate candidate(String internalName) {
            for (Candidate candidate : candidates) {
                if (candidate.className().equals(internalName)) {
                    return candidate;
                }
            }
            return null;
        }

        public boolean isPlugin(String internalName) {
            return internalName != null && pluginClasses.contains(internalName);
        }

        public boolean hasTag(String internalName, GuardTag.Tag tag) {
            return tags(internalName).contains(tag);
        }

        /** 命中某标签的类数。 */
        public int tagCount(GuardTag.Tag tag) {
            int count = 0;
            for (Set<GuardTag.Tag> value : tags.values()) {
                if (value.contains(tag)) {
                    count++;
                }
            }
            return count;
        }
    }

    /** 一个目录的聚合结果。 */
    public static final class DirResult {
        private final List<ScanResult> jars;
        private final List<String> failures;

        DirResult(List<ScanResult> jars, List<String> failures) {
            this.jars = jars == null ? List.of() : List.copyOf(jars);
            this.failures = failures == null ? List.of() : List.copyOf(failures);
        }

        public List<ScanResult> jars() {
            return jars;
        }

        public List<String> failures() {
            return failures;
        }

        public int jarCount() {
            return jars.size();
        }

        public int classCount() {
            int count = 0;
            for (ScanResult result : jars) {
                count += result.classCount();
            }
            return count;
        }

        public List<Candidate> candidates() {
            List<Candidate> out = new ArrayList<>();
            for (ScanResult result : jars) {
                out.addAll(result.candidates());
            }
            return List.copyOf(out);
        }

        public List<String> pluginClasses() {
            List<String> out = new ArrayList<>();
            for (ScanResult result : jars) {
                out.addAll(result.pluginClasses());
            }
            return List.copyOf(out);
        }

        public List<String> logLines() {
            List<String> out = new ArrayList<>();
            for (ScanResult result : jars) {
                out.addAll(result.logLines());
            }
            return List.copyOf(out);
        }

        /** 每个标签各命中多少个类（跨 jar 求和）。 */
        public Map<GuardTag.Tag, Integer> tagCounts() {
            Map<GuardTag.Tag, Integer> counts = new EnumMap<>(GuardTag.Tag.class);
            for (GuardTag.Tag tag : GuardTag.Tag.values()) {
                counts.put(tag, 0);
            }
            for (ScanResult result : jars) {
                for (GuardTag.Tag tag : GuardTag.Tag.values()) {
                    counts.merge(tag, result.tagCount(tag), Integer::sum);
                }
            }
            return counts;
        }
    }

    /** 从 jar 里读一个类的字节（批量用；不存在返回 null）。 */
    static byte[] readClassBytes(Path jarPath, String internalName) throws IOException {
        if (jarPath == null || internalName == null || internalName.isEmpty()) {
            return null;
        }
        String entryName = internalName + ".class";
        try (JarFile jarFile = new JarFile(jarPath.toFile(), false)) {
            JarEntry entry = jarFile.getJarEntry(entryName);
            if (entry == null) {
                return null;
            }
            try (InputStream in = jarFile.getInputStream(entry);
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                in.transferTo(out);
                return out.toByteArray();
            }
        }
    }
}
