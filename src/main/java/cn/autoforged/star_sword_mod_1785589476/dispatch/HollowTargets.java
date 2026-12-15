package cn.autoforged.star_sword_mod_1785589476.dispatch;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * B3 加载期打空的<b>纯数据格式层</b>：active.tsv / persist.tsv 的生成/解析、jar 组描述、
 * 内部名规范化与 native 侧拒绝规则。
 *
 * <p>不碰文件、不碰 Minecraft，可离线回归。native（{@code ss_hollow.c}）按同一份格式读：
 *
 * <pre>
 * # star_sword dispatch loadhollow active
 * pid    12345
 * jar    C:/mcv/server/mods/fixture.jar
 * sha256 0123...（64 hex）
 * count  2
 * class  cn/autoforged/dispatchfixture/FixtureRuntime
 * class  cn/autoforged/dispatchfixture/FixtureLate
 * </pre>
 *
 * <p>native 只要求 {@code pid} 行与自己的 PID 相同；其它行用于诊断与人工核对。类清单只是
 * 说明性内容——native 真正取字节时按类名直接打开 {@code classes/<internal>.class}，所以
 * "目录里存在且 PID 匹配"就是唯一生效条件。
 */
public final class HollowTargets {

    /** 与 native 侧一致的拒绝前缀（内部名用 '/'）。 */
    private static final String[] REFUSED_PREFIXES = {
            "java/", "javax/", "jdk/", "sun/", "com/sun/",
            "net/minecraft/", "net/minecraftforge/", "cpw/mods/", "org/spongepowered/",
            "com/mojang/", "org/objectweb/asm/", "org/slf4j/", "org/apache/logging/",
            "io/netty/", "it/unimi/", "org/lwjgl/", "com/google/",
            "cn/autoforged/star_sword_mod_1785589476/",
            "cn/autoforged/star_sword_early/"
    };

    private HollowTargets() {
    }

    /** 二进制类名 → 内部名（{@code a.b.C} → {@code a/b/C}）；null 返回空串。 */
    public static String internalName(String binaryName) {
        return binaryName == null ? "" : binaryName.replace('.', '/');
    }

    /**
     * 内部名是否允许出现在 hollow 目录里。
     *
     * <p>拒绝：空/数组类、绝对路径、盘符、反斜杠、{@code ..}、平台/我方前缀。
     * 与 native 的 {@code ss_hollow_refused} 保持同一套判据。
     */
    public static boolean refusedInternalName(String internalName) {
        if (internalName == null || internalName.isEmpty() || internalName.charAt(0) == '[') {
            return true;
        }
        if (internalName.charAt(0) == '/' || internalName.charAt(0) == '\\'
                || internalName.indexOf(':') >= 0
                || internalName.contains("..")
                || internalName.indexOf('\\') >= 0) {
            return true;
        }
        for (String prefix : REFUSED_PREFIXES) {
            if (internalName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 被跳过的内嵌 jar 条目（必须出现在 diag 里，不许静默丢）。 */
    public static final class SkippedJar {
        public final String relativePath;
        public final String reason;
        public final long bytes;

        public SkippedJar(String relativePath, String reason, long bytes) {
            this.relativePath = relativePath == null ? "" : relativePath;
            this.reason = reason == null ? "" : reason;
            this.bytes = bytes;
        }
    }

    /**
     * 一个 jar 组内的成员：外层 jar 或任意相对路径下的内嵌 jar（{@code assets/**}{@code /*.jar}、
     * {@code META-INF/jars/*.jar} 等）。
     *
     * <p>{@code relativePath} 外层为空串、内嵌为相对外层 jar 的路径（多层用 {@code !/} 连接）；
     * {@code sha256} 是<b>该成员文件字节</b>的 SHA-256（外层是磁盘文件，内嵌是 entry 字节）。
     * 成员身份以 SHA 为准，路径只用于显示与 CodeSource 的 path-only 降级匹配。
     */
    public static final class JarMember {
        public final String relativePath;
        public final String filePath;
        public final String sha256;
        public final int classCount;
        public final List<String> classes;
        public final boolean nested;

        public JarMember(String relativePath, String filePath, String sha256, int classCount,
                         List<String> classes, boolean nested) {
            this.relativePath = relativePath == null ? "" : relativePath;
            this.filePath = filePath == null ? "" : filePath;
            this.sha256 = sha256;
            this.classCount = classCount;
            this.classes = classes == null ? List.of() : List.copyOf(classes);
            this.nested = nested;
        }

        public String displayPath() {
            return nested ? relativePath : filePath;
        }
    }

    /** 由一个外层 jar（及递归内嵌 jar）展开出的目标身份。 */
    public static final class JarGroup {
        public final String path;
        public final String sha256;
        public final List<JarMember> members;
        public final List<String> classes;
        /** 扫描时跳过的内嵌 jar（too-large/too-deep/too-many/versioned/no-classes/read-failed）。 */
        public final List<SkippedJar> skipped;
        private final Set<String> classSet;
        private final List<String> nestedClasses;
        private final Map<String, JarMember> owners;

        public JarGroup(String path, String sha256, List<JarMember> members) {
            this(path, sha256, members, List.of());
        }

        public JarGroup(String path, String sha256, List<JarMember> members,
                        List<SkippedJar> skipped) {
            this.path = path;
            this.sha256 = sha256;
            this.members = members == null ? List.of() : List.copyOf(members);
            this.skipped = skipped == null ? List.of() : List.copyOf(skipped);
            LinkedHashSet<String> union = new LinkedHashSet<>();
            LinkedHashSet<String> nested = new LinkedHashSet<>();
            Map<String, JarMember> ownerMap = new LinkedHashMap<>();
            for (JarMember member : this.members) {
                for (String name : member.classes) {
                    union.add(name);
                    if (member.nested) {
                        nested.add(name);
                    }
                    ownerMap.putIfAbsent(name, member);
                }
            }
            this.classes = List.copyOf(union);
            this.classSet = Set.copyOf(union);
            this.nestedClasses = List.copyOf(nested);
            this.owners = Map.copyOf(ownerMap);
        }

        public boolean containsClass(String internalName) {
            return internalName != null && classSet.contains(internalName);
        }

        public boolean fromNested(String internalName) {
            JarMember member = internalName == null ? null : owners.get(internalName);
            return member != null && member.nested;
        }

        /** 类的归属成员；不在组内返回 null。外层永远优先。 */
        public JarMember owner(String internalName) {
            return internalName == null ? null : owners.get(internalName);
        }

        /** diag 的 identity 列：{@code outer} 或 {@code nested:<sha12>}。 */
        public String identity(String internalName) {
            JarMember member = owner(internalName);
            if (member == null) {
                return "unknown";
            }
            if (!member.nested) {
                return "outer";
            }
            return "nested:" + shortSha(member.sha256);
        }

        public int nestedCount() {
            int count = 0;
            for (JarMember member : members) {
                if (member.nested) {
                    count++;
                }
            }
            return count;
        }

        /** 外层 + 全部内嵌 jar 的成员数。 */
        public int jarCount() {
            return members.size();
        }
    }

    /** SHA-256 的前 12 位（用于 identity/日志）；空值返回 {@code unknown}。 */
    public static String shortSha(String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            return "unknown";
        }
        return sha256.length() <= 12 ? sha256 : sha256.substring(0, 12);
    }

    /**
     * 生成 active.tsv 文本（单 jar 兼容入口）。
     *
     * @param pid   {@link ProcessHandle#current()}.pid()；native 只认这个值
     * @param names 已预生成字节的内部名列表（只用于人工核对，可空）
     */
    public static String activeTsv(long pid, String jarPath, String sha256, List<String> names) {
        return activeTsv(pid, jarPath, sha256, List.of(), names);
    }

    /** 生成 active.tsv 文本（带 jar 组内嵌行）。 */
    public static String activeTsv(long pid, String jarPath, String sha256,
                                   List<JarMember> nestedMembers, List<String> names) {
        StringBuilder out = new StringBuilder(256);
        out.append("# star_sword dispatch loadhollow active\n");
        out.append("pid\t").append(pid).append('\n');
        out.append("jar\t").append(safe(jarPath)).append('\n');
        out.append("sha256\t").append(safe(sha256)).append('\n');
        List<JarMember> nested = nestedMembers == null ? List.of() : nestedMembers;
        for (JarMember member : nested) {
            if (member == null || !member.nested) {
                continue;
            }
            out.append("nested\t").append(safe(member.relativePath))
                    .append('\t').append(safe(member.sha256))
                    .append('\t').append(member.classCount).append('\n');
        }
        List<String> list = names == null ? List.of() : names;
        out.append("count\t").append(list.size()).append('\n');
        for (String name : list) {
            out.append("class\t").append(safe(name)).append('\n');
        }
        return out.toString();
    }

    /**
     * 生成持久化处置清单（P2）。native 在 {@code Agent_OnLoad/OnAttach} 初始化时读取，
     * 所以 CFLH 从第一个类加载起就能命中，不再等 active.tsv 的 PID 门/1 秒轮询。
     *
     * <pre>
     * # star_sword dispatch loadhollow persist
     * version 1
     * jar     C:/mods/outer.jar
     * sha256  &lt;outer sha&gt;
     * nested  META-INF/jars/inner.jar  &lt;inner sha&gt;  &lt;classCount&gt;
     * count   N
     * class   a/b/C
     * nclass  a/b/InnerClass        &lt;- 可选：标明该类来自内嵌 jar，native 软复核用
     * </pre>
     */
    public static String persistTsv(JarGroup group, List<String> names) {
        List<String> list = names == null ? List.of() : names;
        StringBuilder out = new StringBuilder(512);
        out.append("# star_sword dispatch loadhollow persist\n");
        out.append("version\t1\n");
        out.append("jar\t").append(safe(group == null ? "" : group.path)).append('\n');
        out.append("sha256\t").append(safe(group == null ? "" : group.sha256)).append('\n');
        if (group != null) {
            for (JarMember member : group.members) {
                if (member == null || !member.nested) {
                    continue;
                }
                out.append("nested\t").append(safe(member.relativePath))
                        .append('\t').append(safe(member.sha256))
                        .append('\t').append(member.classCount).append('\n');
            }
        }
        out.append("count\t").append(list.size()).append('\n');
        for (String name : list) {
            out.append("class\t").append(safe(name)).append('\n');
        }
        /*
         * nclass 是 v1 格式的可选扩展：native 读它来区分"外层类（硬校验）"与"内嵌类（可降级
         * 为 unverified）"。旧 native 忽略未知行；没有 nclass 的旧 persist 会把所有类按外层
         * 硬校验，保守但不会放宽。
         */
        if (group != null) {
            for (String name : list) {
                if (group.fromNested(name)) {
                    out.append("nclass\t").append(safe(name)).append('\n');
                }
            }
        }
        return out.toString();
    }

    /**
     * 校验 persist.tsv；合法返回 {@code null}，否则返回机器可读的原因（native 侧同判据）。
     *
     * <p>硬条件：{@code version=1}、外层 jar 路径非空、外层 SHA 是 64 位 hex、至少一个
     * {@code class} 行且都不是被拒绝的内部名、每个 {@code nested} 行的 SHA 也是 64 位 hex。
     */
    public static String validatePersist(String tsv) {
        if (tsv == null || tsv.isBlank()) {
            return "empty";
        }
        long version = -1L;
        String jar = "";
        String sha = "";
        int classes = 0;
        for (String raw : tsv.split("\n")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("version\t")) {
                try {
                    version = Long.parseLong(line.substring("version\t".length()).strip());
                } catch (NumberFormatException ignored) {
                    return "bad-version";
                }
            } else if (line.startsWith("jar\t")) {
                jar = line.substring(4).strip();
            } else if (line.startsWith("sha256\t")) {
                sha = line.substring(7).strip();
            } else if (line.startsWith("nested\t")) {
                String[] fields = line.split("\t", -1);
                if (fields.length < 4 || fields[1].isBlank() || !isSha256(fields[2])) {
                    return "bad-nested";
                }
                try {
                    if (Integer.parseInt(fields[3].strip()) < 0) {
                        return "bad-nested-count";
                    }
                } catch (NumberFormatException ignored) {
                    return "bad-nested-count";
                }
            } else if (line.startsWith("class\t")) {
                String name = line.substring(6).strip();
                if (name.isEmpty() || refusedInternalName(name)) {
                    return "bad-class";
                }
                classes++;
            } else if (line.startsWith("nclass\t")) {
                String name = line.substring(7).strip();
                if (name.isEmpty() || refusedInternalName(name)) {
                    return "bad-class";
                }
            }
        }
        if (version != 1L) {
            return "bad-version";
        }
        if (jar.isBlank()) {
            return "missing-jar";
        }
        if (!isSha256(sha)) {
            return "bad-sha256";
        }
        if (classes == 0) {
            return "no-classes";
        }
        return null;
    }

    /** persist 清单里的类名（保持文件顺序）；格式坏/为空返回空表。 */
    public static List<String> parsePersistClassNames(String tsv) {
        List<String> out = new ArrayList<>();
        if (tsv == null) {
            return out;
        }
        for (String raw : tsv.split("\n")) {
            String line = raw.strip();
            if (!line.startsWith("class\t")) {
                continue;
            }
            String name = line.substring(6).strip();
            if (!name.isEmpty()) {
                out.add(name);
            }
        }
        return out;
    }

    /** persist 的 {@code jar} 行；没有返回空串。 */
    public static String parsePersistJar(String tsv) {
        return parsePersistField(tsv, "jar\t");
    }

    /** persist 的 {@code sha256} 行；没有返回空串。 */
    public static String parsePersistSha(String tsv) {
        return parsePersistField(tsv, "sha256\t");
    }

    /**
     * 实际生效的目标集合：persist 合法时<b>只认 persist</b>（优先级高于 active.tsv），
     * persist 缺失/非法时才回落到 active.tsv。与 native CFLH 的顺序同一判据。
     */
    public static Set<String> effectiveTargets(String activeTsv, String persistTsv) {
        if (validatePersist(persistTsv) == null) {
            return new LinkedHashSet<>(parsePersistClassNames(persistTsv));
        }
        return new LinkedHashSet<>(parseClassNames(activeTsv));
    }

    /** persist 的 nested 行（相对路径 + SHA + 类数）；没有返回空表。 */
    public static List<JarMember> parsePersistNested(String tsv) {
        List<JarMember> out = new ArrayList<>();
        if (tsv == null) {
            return out;
        }
        for (String raw : tsv.split("\n")) {
            String line = raw.strip();
            if (!line.startsWith("nested\t")) {
                continue;
            }
            String[] fields = line.split("\t", -1);
            if (fields.length < 4) {
                continue;
            }
            int count = -1;
            try {
                count = Integer.parseInt(fields[3].strip());
            } catch (NumberFormatException ignored) {
                count = -1;
            }
            out.add(new JarMember(fields[1].strip(), fields[1].strip(), fields[2].strip(),
                    count, List.of(), true));
        }
        return out;
    }

    /** persist 的 {@code nclass} 行（来自内嵌 jar 的类名）；旧清单没有该行时返回空表。 */
    public static List<String> parsePersistNestedClasses(String tsv) {
        List<String> out = new ArrayList<>();
        if (tsv == null) {
            return out;
        }
        for (String raw : tsv.split("\n")) {
            String line = raw.strip();
            if (!line.startsWith("nclass\t")) {
                continue;
            }
            String name = line.substring(7).strip();
            if (!name.isEmpty()) {
                out.add(name);
            }
        }
        return out;
    }

    /**
     * 注意：这里<b>不再</b>计算 {@code uncovered}。diag 的结论只有四类：
     * discovered / eligible / rejected / missing；"已发现但未下发"不是拒绝理由，
     * 也不能算成扫描漏项。覆盖情况看 active.tsv/persist.tsv 的 {@code inActiveTsv/inPersist} 列。
     */

    /** 64 位小写/大写 hex。 */
    public static boolean isSha256(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return true;
    }

    private static String parsePersistField(String tsv, String prefix) {
        if (tsv == null) {
            return "";
        }
        for (String raw : tsv.split("\n")) {
            String line = raw.strip();
            if (line.startsWith(prefix)) {
                return line.substring(prefix.length()).strip();
            }
        }
        return "";
    }

    /** 解析 pid；没有合法 pid 行返回 -1。 */
    public static long parsePid(String tsv) {
        if (tsv == null) {
            return -1L;
        }
        for (String line : tsv.split("\n")) {
            String trimmed = line.strip();
            if (!trimmed.startsWith("pid\t")) {
                continue;
            }
            String value = trimmed.substring(4).strip();
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException ignored) {
                return -1L;
            }
        }
        return -1L;
    }

    /** 解析 class 行（内部名列表）；保持文件顺序。 */
    public static List<String> parseClassNames(String tsv) {
        List<String> out = new ArrayList<>();
        if (tsv == null) {
            return out;
        }
        for (String line : tsv.split("\n")) {
            String trimmed = line.strip();
            if (trimmed.startsWith("class\t")) {
                String value = trimmed.substring(6).strip();
                if (!value.isEmpty()) {
                    out.add(value);
                }
            }
        }
        return out;
    }

    /** PID 是否与本进程一致（native 的唯一生效条件）。 */
    public static boolean pidMatches(String tsv, long selfPid) {
        long pid = parsePid(tsv);
        return pid > 0 && pid == selfPid;
    }

    private static String safe(String value) {
        return value == null ? "" : value.replace('\t', ' ').replace('\n', ' ');
    }
}
