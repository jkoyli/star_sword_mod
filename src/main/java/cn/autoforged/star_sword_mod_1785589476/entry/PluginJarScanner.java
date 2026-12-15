package cn.autoforged.star_sword_mod_1785589476.entry;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * <b>抢跑者识别器（P2）</b>：只读扫描 {@code <gameDir>/mods/*.jar} 的
 * {@code META-INF/services/*}，识别会进入 ModLauncher 启动序列的四个接口：
 * <ul>
 *   <li>{@code cpw.mods.modlauncher.api.ITransformationService}</li>
 *   <li>{@code cpw.mods.modlauncher.serviceapi.ILaunchPluginService}</li>
 *   <li>{@code cpw.mods.modlauncher.serviceapi.ITransformerDiscoveryService}</li>
 *   <li>任何以 {@code .IModLocator} 结尾的接口</li>
 * </ul>
 *
 * <p>输出 {@link ScanResult}：每个可读 jar 一条 {@link Entry}（{@code sha12} + 命中的接口），
 * 坏 jar / 坏 services 记入 {@link ScanResult#badJars()}，<b>不抛异常</b>。
 * 最近一次扫描的 pluginJars 数写入系统属性 {@code star_sword.plugins.seen}。
 *
 * <p>硬约束：只读；不打开/不修改/不改名对手 jar；纯 JDK，无 MC/Forge import。
 */
public final class PluginJarScanner {

    public static final String ITS = "cpw.mods.modlauncher.api.ITransformationService";
    public static final String LPS = "cpw.mods.modlauncher.serviceapi.ILaunchPluginService";
    public static final String ITDS = "cpw.mods.modlauncher.serviceapi.ITransformerDiscoveryService";
    public static final String MOD_LOCATOR_SUFFIX = ".IModLocator";

    /** 四个识别规则的稳定顺序（诊断输出用）。 */
    public static final List<String> INTERFACE_RULES = List.of(ITS, LPS, ITDS, MOD_LOCATOR_SUFFIX);

    /** 最近一次扫描的 pluginJars 计数。 */
    public static final String PROP_PLUGINS_SEEN = "star_sword.plugins.seen";

    private static final String SERVICES_PREFIX = "META-INF/services/";

    /** 单个 services 文件上限，防止压缩炸弹把扫描拖死。 */
    private static final int MAX_SERVICE_BYTES = 1 << 20;

    private static final Pattern PROVIDER_NAME =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+");

    private PluginJarScanner() {
    }

    /** 一个成功读取的 jar；{@code interfaces} 为命中规则的有序去重列表。 */
    public record Entry(Path jar, String sha12, List<String> interfaces) {

        public Entry {
            interfaces = interfaces == null ? List.of()
                    : Collections.unmodifiableList(new ArrayList<>(interfaces));
        }

        public String name() {
            return jar == null || jar.getFileName() == null ? "" : jar.getFileName().toString();
        }

        /** 是否提供至少一个启动服务接口。 */
        public boolean isPlugin() {
            return !interfaces.isEmpty();
        }
    }

    /** 无法读取的 jar / 无法解析的 services。 */
    public record BadJar(Path jar, String reason) {

        public BadJar {
            reason = reason == null ? "" : reason;
        }

        public String name() {
            return jar == null || jar.getFileName() == null ? "" : jar.getFileName().toString();
        }
    }

    /** 一次扫描的完整结果（entries 含“无 services”的普通 jar，plugins 只是其中命中规则的子集）。 */
    public static final class ScanResult {

        private final Path modsDir;
        private final List<Entry> entries;
        private final List<BadJar> badJars;

        ScanResult(Path modsDir, List<Entry> entries, List<BadJar> badJars) {
            this.modsDir = modsDir;
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
            this.badJars = Collections.unmodifiableList(new ArrayList<>(badJars));
        }

        public Path modsDir() {
            return modsDir;
        }

        public List<Entry> entries() {
            return entries;
        }

        public List<BadJar> badJars() {
            return badJars;
        }

        /** 命中至少一个启动服务接口的 jar。 */
        public List<Entry> plugins() {
            List<Entry> out = new ArrayList<>();
            for (Entry entry : entries) {
                if (entry.isPlugin()) {
                    out.add(entry);
                }
            }
            return Collections.unmodifiableList(out);
        }

        /** 本次实际扫描到的 jar 总数（含没有服务声明的 jar）。 */
        public int jarsScanned() {
            return entries.size();
        }

        /** 抢跑者 jar 数（= 提供任一启动服务接口的 jar 数）。 */
        public int pluginJars() {
            int count = 0;
            for (Entry entry : entries) {
                if (entry.isPlugin()) {
                    count++;
                }
            }
            return count;
        }

        /** 验收口径：{@code plugins jars=N}。 */
        public String summary() {
            return "plugins jars=" + pluginJars();
        }
    }

    /** 扫 {@code <gameDir>/mods}。 */
    public static ScanResult scan(Path gameDir) {
        if (gameDir == null) {
            return publish(new ScanResult(null, List.of(), List.of()));
        }
        return scanMods(gameDir.resolve("mods"));
    }

    /** 直接扫给定的 mods 目录；目录不存在或不可读时返回空结果（不抛）。 */
    public static ScanResult scanMods(Path modsDir) {
        List<Entry> entries = new ArrayList<>();
        List<BadJar> badJars = new ArrayList<>();
        try {
            if (modsDir == null || !Files.isDirectory(modsDir)) {
                return publish(new ScanResult(modsDir, entries, badJars));
            }
            List<Path> jars = listJars(modsDir);
            for (Path jar : jars) {
                try {
                    // 本模组自己的 jar 现在也带两个 service 文件；pluginJars 只统计“外来抢跑者”。
                    if (isOwnArchive(jar)) {
                        continue;
                    }
                    entries.add(scanJar(jar));
                } catch (Throwable t) {
                    badJars.add(new BadJar(jar, describe(t)));
                }
            }
        } catch (Throwable t) {
            badJars.add(new BadJar(modsDir, describe(t)));
        }
        return publish(new ScanResult(modsDir, entries, badJars));
    }

    /** 本模组自身 jar（CodeSource 比对）；目录形态（开发期 classes/）不匹配任何 jar。 */
    public static boolean isOwnArchive(Path jar) {
        if (jar == null) {
            return false;
        }
        try {
            java.security.CodeSource source = PluginJarScanner.class.getProtectionDomain()
                    .getCodeSource();
            if (source == null || source.getLocation() == null) {
                return false;
            }
            Path own = Path.of(source.getLocation().toURI()).toAbsolutePath().normalize();
            return own.equals(jar.toAbsolutePath().normalize());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 读取单个 jar；坏 jar 抛 {@link IOException}，由调用方归类。 */
    public static Entry scanJar(Path jar) throws IOException {        if (jar == null) {
            throw new IOException("null jar");
        }
        String sha = sha12(jar);
        Set<String> interfaces = new LinkedHashSet<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> enumeration = zip.entries();
            while (enumeration.hasMoreElements()) {
                ZipEntry item = enumeration.nextElement();
                if (item == null || item.isDirectory()) {
                    continue;
                }
                String name = item.getName();
                if (name == null || !name.startsWith(SERVICES_PREFIX)) {
                    continue;
                }
                String service = name.substring(SERVICES_PREFIX.length());
                if (service.isEmpty() || service.indexOf('/') >= 0) {
                    continue;
                }
                if (!isPluginInterface(service)) {
                    continue;
                }
                List<String> providers = readProviders(zip, item, name);
                if (providers.isEmpty()) {
                    throw new IOException("bad-services: " + name + ": no provider");
                }
                interfaces.add(service);
            }
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("bad-jar: " + describe(e), e);
        }
        List<String> normalized = new ArrayList<>(interfaces);
        normalized.sort(Comparator.naturalOrder());
        return new Entry(jar, sha, normalized);
    }

    /** 四个启动服务接口规则之一。 */
    public static boolean isPluginInterface(String name) {
        if (name == null) {
            return false;
        }
        String service = name.trim();
        return ITS.equals(service)
                || LPS.equals(service)
                || ITDS.equals(service)
                || service.endsWith(MOD_LOCATOR_SUFFIX);
    }

    /** 文件 SHA-256 前 12 位小写十六进制。 */
    public static String sha12(Path file) throws IOException {
        if (file == null) {
            throw new IOException("null file");
        }
        MessageDigest digest = newDigest();
        byte[] buffer = new byte[8192];
        try (InputStream in = Files.newInputStream(file)) {
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
        }
        return first12(digest.digest());
    }

    /** 字节数组 SHA-256 前 12 位（测试与内存快照用）。 */
    public static String sha12(byte[] bytes) {
        MessageDigest digest = newDigest();
        if (bytes != null && bytes.length > 0) {
            digest.update(bytes);
        }
        return first12(digest.digest());
    }

    /** 当前生效的 {@code pluginJars=N} 计数（含未扫描时的 0）。 */
    public static int publishedPluginsSeen() {
        try {
            return Math.max(Integer.parseInt(
                    System.getProperty(PROP_PLUGINS_SEEN, "0").trim()), 0);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static List<Path> listJars(Path modsDir) throws IOException {
        try (Stream<Path> stream = Files.list(modsDir)) {
            return stream.filter(Files::isRegularFile)
                    .filter(PluginJarScanner::looksLikeJar)
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()
                            .toLowerCase(Locale.ROOT)))
                    .toList();
        }
    }

    private static boolean looksLikeJar(Path path) {
        return path != null && path.getFileName() != null
                && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar");
    }

    private static List<String> readProviders(ZipFile zip, ZipEntry item, String displayName)
            throws IOException {
        long declared = item.getSize();
        if (declared > MAX_SERVICE_BYTES) {
            throw new IOException("bad-services: " + displayName + ": too large");
        }
        byte[] bytes;
        try (InputStream in = zip.getInputStream(item)) {
            bytes = in.readNBytes(MAX_SERVICE_BYTES + 1);
        }
        if (bytes.length > MAX_SERVICE_BYTES) {
            throw new IOException("bad-services: " + displayName + ": too large");
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (text.indexOf('\u0000') >= 0) {
            throw new IOException("bad-services: " + displayName + ": NUL byte");
        }
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        List<String> providers = new ArrayList<>();
        for (String raw : text.split("\\R")) {
            String line = raw;
            int hash = line.indexOf('#');
            if (hash >= 0) {
                line = line.substring(0, hash);
            }
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (!PROVIDER_NAME.matcher(line).matches()) {
                throw new IOException("bad-services: " + displayName
                        + ": invalid provider '" + line + "'");
            }
            providers.add(line);
        }
        return providers;
    }

    private static ScanResult publish(ScanResult result) {
        try {
            System.setProperty(PROP_PLUGINS_SEEN, Integer.toString(result.pluginJars()));
        } catch (Throwable ignored) {
            // 属性写失败不影响扫描结果。
        }
        return result;
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String first12(byte[] digest) {
        StringBuilder out = new StringBuilder(12);
        for (int i = 0; i < digest.length && out.length() < 12; i++) {
            out.append(Character.forDigit((digest[i] >> 4) & 0xF, 16));
            if (out.length() < 12) {
                out.append(Character.forDigit(digest[i] & 0xF, 16));
            }
        }
        return out.toString();
    }

    private static String describe(Throwable t) {
        if (t == null) {
            return "unknown";
        }
        String message = t.getMessage();
        String text = t.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ": " + message);
        return text.length() <= 240 ? text : text.substring(0, 240);
    }
}
