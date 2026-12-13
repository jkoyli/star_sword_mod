package cn.autoforged.star_sword_mod_1785589476.dispatch;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation;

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
