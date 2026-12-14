package cn.autoforged.star_sword_mod_1785589476.admission;

import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;
import cn.autoforged.star_sword_mod_1785589476.pluginguard.PluginGuardScanner;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * <b>P3 准入扫描器</b>：扫描 {@code mods/}、算哈希、判白名单、列类名、生成向量计划。
 *
 * <p>触发时机（由 {@link AdmissionRuntime} 调度）：
 * <ul>
 *   <li>启动后第一轮；</li>
 *   <li>之后每 {@value #SCAN_INTERVAL_MS}ms；</li>
 *   <li>扫描时发现新 jar（路径没出现过，或 SHA 变了）就立即建新档案。</li>
 * </ul>
 *
 * <p>日志格式固定：
 * <pre>{@code
 * admission.deny jar=<绝对路径> sha12=<12位> reason=not-whitelisted vectors=V9,V8,...
 * admission.allow jar=<绝对路径> sha12=<12位> reason=W2
 * }</pre>
 *
 * <p>扫描只读：不写 jar、不写盘。类清单用 jar entry + 常量池解析（{@link PluginGuardScanner#parse}），
 * 解析失败只丢引用、不丢类名，弱化对坏 class 的依赖。
 *
 * <p>纯 JDK；不引用 Minecraft/Forge。
 */
public final class AdmissionScanner {

    /** 两轮扫描的最小间隔（60s）。 */
    public static final long SCAN_INTERVAL_MS = 60_000L;

    /** jar 内容：类内部名、services 声明、类→引用。 */
    public record JarContents(List<String> classes, List<String> services,
                              Map<String, List<String>> references) {
        public JarContents {
            classes = List.copyOf(classes);
            services = List.copyOf(services);
            Map<String, List<String>> copy = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> entry : references.entrySet()) {
                copy.put(entry.getKey(), List.copyOf(entry.getValue()));
            }
            references = Collections.unmodifiableMap(copy);
        }

        public static JarContents empty() {
            return new JarContents(List.of(), List.of(), Map.of());
        }
    }

    /** 可注入的 jar 读取器（测试可伪造类清单，不必写合法 class 字节）。 */
    @FunctionalInterface
    public interface JarReader {
        JarContents read(Path jar) throws IOException;
    }

    /** 一次扫描的结果。 */
    public record ScanReport(long at, List<AdmissionRecord> scanned,
                             List<AdmissionRecord> denied, List<AdmissionRecord> newJars,
                             List<String> failures) {
        public ScanReport {
            scanned = List.copyOf(scanned);
            denied = List.copyOf(denied);
            newJars = List.copyOf(newJars);
            failures = List.copyOf(failures);
        }

        public int deniedCount() {
            return denied.size();
        }
    }

    private final Path modsDir;
    private final AdmissionWhitelist.Probe probe;
    private final JarReader reader;
    private final Consumer<String> log;
    private final Map<String, AdmissionRecord> records = new LinkedHashMap<>();
    private final Set<String> denyLogged = new LinkedHashSet<>();
    private long lastScanAt;

    /** 默认构造：真实探针 + 真实 jar 读取器。 */
    public AdmissionScanner(Path modsDir) {
        this(modsDir, AdmissionWhitelist.DEFAULT, new DefaultJarReader(), System.err::println);
    }

    /** 全注入构造（运行时/测试共用）。 */
    public AdmissionScanner(Path modsDir, AdmissionWhitelist.Probe probe, JarReader reader,
                            Consumer<String> log) {
        this.modsDir = modsDir == null ? null : modsDir.toAbsolutePath().normalize();
        this.probe = probe == null ? AdmissionWhitelist.DEFAULT : probe;
        this.reader = reader == null ? new DefaultJarReader() : reader;
        this.log = log == null ? line -> { } : log;
    }

    /** 扫一轮 {@code mods/}（目录不存在也返回空报告，不抛异常）。 */
    public synchronized ScanReport scanOnce() {
        return scanOnce(null);
    }

    /** 带 loader 名的扫描（平台 loader 的 jar 归 W1）。 */
    public synchronized ScanReport scanOnce(String loaderName) {
        long now = System.currentTimeMillis();
        lastScanAt = now;
        List<String> failures = new ArrayList<>();
        if (modsDir == null || !Files.isDirectory(modsDir)) {
            failures.add("dir-missing:" + modsDir);
            return new ScanReport(now, List.of(), List.of(), List.of(), failures);
        }
        List<Path> jars = new ArrayList<>();
        try (var stream = Files.list(modsDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString()
                            .toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .sorted()
                    .forEach(jars::add);
        } catch (IOException io) {
            failures.add("dir-read:" + io.getMessage());
            return new ScanReport(now, List.of(), List.of(), List.of(), failures);
        }
        ScanReport report = scanJars(jars, loaderName, now);
        pruneMissing(jars);
        return new ScanReport(report.at(), report.scanned(), report.denied(),
                report.newJars(), failures.isEmpty() ? report.failures() : merge(report.failures(), failures));
    }

    /** 扫指定 jar（测试/单 jar 补扫）。 */
    public synchronized ScanReport scanJars(Collection<Path> jars, String loaderName, long now) {
        List<AdmissionRecord> scanned = new ArrayList<>();
        List<AdmissionRecord> denied = new ArrayList<>();
        List<AdmissionRecord> newJars = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        if (jars == null) {
            return new ScanReport(now, List.of(), List.of(), List.of(), List.of("jars-null"));
        }
        List<Path> sorted = new ArrayList<>(jars);
        sorted.sort((left, right) -> left.toString().compareToIgnoreCase(right.toString()));
        for (Path jar : sorted) {
            try {
                boolean isNew = !records.containsKey(key(jar));
                AdmissionRecord record = recordFor(jar, loaderName, now);
                if (record == null) {
                    continue;
                }
                if (isNew) {
                    newJars.add(record);
                }
                scanned.add(record);
                if (record.denied()) {
                    denied.add(record);
                }
            } catch (IOException | RuntimeException error) {
                failures.add("jar:" + jar.getFileName() + ":" + error.getMessage());
            }
        }
        return new ScanReport(now, scanned, denied, newJars, failures);
    }

    /** 单 jar 建档（不写盘；同一路径 + 同一 SHA 复用旧档案）。 */
    public synchronized AdmissionRecord recordFor(Path jar, String loaderName, long now)
            throws IOException {
        if (jar == null || !Files.isRegularFile(jar)) {
            throw new IOException("jar-missing:" + jar);
        }
        String sha = SelfExempt.sha256(jar);
        if (sha == null || sha.isBlank()) {
            throw new IOException("sha-unavailable:" + jar.getFileName());
        }
        String key = key(jar);
        AdmissionRecord existing = records.get(key);
        if (existing != null && existing.sha256().equals(sha)) {
            return existing;
        }
        AdmissionWhitelist.Decision decision =
                AdmissionWhitelist.classify(jar, loaderName, probe);
        JarContents contents;
        try {
            contents = reader.read(jar);
        } catch (IOException | RuntimeException error) {
            contents = JarContents.empty();
            log.accept("admission.scan.warn jar=" + jar.getFileName() + " reason="
                    + error.getClass().getSimpleName());
        }
        AdmissionPlan plan = AdmissionPlan.build(jar, sha, contents.classes(),
                contents.services(), contents.references());
        long modified;
        try {
            modified = Files.getLastModifiedTime(jar).toMillis();
        } catch (IOException ignored) {
            modified = 0L;
        }
        AdmissionRecord record = new AdmissionRecord(jar, safeSize(jar), modified, sha,
                loaderName, decision, contents.classes(), plan, now);
        records.put(key, record);
        if (decision.denied()) {
            if (denyLogged.add(sha)) {
                log.accept("admission.deny jar=" + jar.toAbsolutePath()
                        + " sha12=" + record.sha12()
                        + " reason=" + AdmissionWhitelist.NOT_WHITELISTED
                        + " vectors=" + plan.vectorsText());
            }
        } else {
            log.accept("admission.allow jar=" + jar.toAbsolutePath()
                    + " sha12=" + record.sha12()
                    + " reason=" + decision.reason());
        }
        return record;
    }

    /** trust 变化后重新判定某条档案（只读，不改档案）。 */
    public synchronized boolean isWhitelistedNow(AdmissionRecord record) {
        if (record == null || record.jar() == null) {
            return false;
        }
        return AdmissionWhitelist.classify(record.jar(), record.loaderName(), probe).allowed();
    }

    /** 按完整 SHA 或 sha12 前缀找档案（{@code admission.revoke <sha>}）。 */
    public synchronized List<AdmissionRecord> findBySha(String query) {
        List<AdmissionRecord> found = new ArrayList<>();
        if (query == null || query.isBlank()) {
            return found;
        }
        String needle = query.trim().toLowerCase(Locale.ROOT);
        for (AdmissionRecord record : records.values()) {
            if (record.sha256().equalsIgnoreCase(needle)
                    || (needle.length() >= 8 && record.sha256().startsWith(needle))) {
                found.add(record);
            }
        }
        return found;
    }

    public synchronized Collection<AdmissionRecord> records() {
        return List.copyOf(records.values());
    }

    public synchronized List<AdmissionRecord> deniedRecords() {
        List<AdmissionRecord> denied = new ArrayList<>();
        for (AdmissionRecord record : records.values()) {
            if (record.denied()) {
                denied.add(record);
            }
        }
        return denied;
    }

    public synchronized long lastScanAt() {
        return lastScanAt;
    }

    /** 是否到了下一轮扫描时间。 */
    public synchronized boolean due(long now) {
        return lastScanAt <= 0 || now - lastScanAt >= SCAN_INTERVAL_MS;
    }

    public Path modsDir() {
        return modsDir;
    }

    public AdmissionWhitelist.Probe probe() {
        return probe;
    }

    /** 测试/诊断：清空档案与去重日志。 */
    public synchronized void resetForTest() {
        records.clear();
        denyLogged.clear();
        lastScanAt = 0L;
    }

    private void pruneMissing(List<Path> present) {
        Set<String> keys = new LinkedHashSet<>();
        for (Path path : present) {
            keys.add(key(path));
        }
        records.keySet().removeIf(key -> !keys.contains(key));
    }

    private static List<String> merge(List<String> left, List<String> right) {
        List<String> merged = new ArrayList<>(left);
        merged.addAll(right);
        return merged;
    }

    private static String key(Path jar) {
        try {
            return jar.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
        } catch (RuntimeException ignored) {
            return jar.toString().toLowerCase(Locale.ROOT);
        }
    }

    private static long safeSize(Path jar) {
        try {
            return Files.size(jar);
        } catch (IOException ignored) {
            return 0L;
        }
    }

    /**
     * 默认 jar 读取器：entry 列表兜底，常量池解析只用于补引用。
     *
     * <p>坏 class / 合成测试 class 不会让整个 jar 变空；至少保留内部名清单。
     */
    public static final class DefaultJarReader implements JarReader {

        @Override
        public JarContents read(Path jar) throws IOException {
            List<String> classes = new ArrayList<>();
            List<String> services = new ArrayList<>();
            Map<String, List<String>> references = new LinkedHashMap<>();
            try (JarFile jarFile = new JarFile(jar.toFile(), false)) {
                for (JarEntry entry : Collections.list(jarFile.entries())) {
                    if (entry.isDirectory()) {
                        continue;
                    }
                    String name = entry.getName();
                    if (name.startsWith("META-INF/services/")) {
                        String service = name.substring("META-INF/services/".length());
                        if (!service.isBlank() && !service.endsWith("/")) {
                            services.add(service);
                        }
                        continue;
                    }
                    if (!name.endsWith(".class")) {
                        continue;
                    }
                    String internal = name.substring(0, name.length() - ".class".length());
                    // E3 hard exemption: our own classes never enter the unauthorized target set.
                if (SelfExempt.isSelfClass(internal)) {
                    continue;
                }
                classes.add(internal);
                    try (InputStream in = jarFile.getInputStream(entry)) {
                        PluginGuardScanner.ClassFileInfo info =
                                PluginGuardScanner.parse(in.readAllBytes());
                        if (info.references() != null && !info.references().isEmpty()) {
                            references.put(internal, info.references());
                        }
                    } catch (IOException | RuntimeException ignored) {
                        // 坏 class：保留内部名，不保留引用；准入仍可处置。
                    }
                }
            }
            return new JarContents(classes, services, references);
        }
    }

    /** 测试用：把 class 名清单拆成内部名（方便断言）。 */
    public static List<String> internalNames(List<String> binaryOrInternal) {
        List<String> out = new ArrayList<>();
        if (binaryOrInternal == null) {
            return out;
        }
        for (String name : binaryOrInternal) {
            out.add(AdmissionHold.internalName(name));
        }
        return out;
    }

    /** 日志行前缀（测试/门禁直接匹配）。 */
    public static boolean isDenyLine(String line) {
        return line != null && line.startsWith("admission.deny ");
    }

    /** 读 services 文件内容（测试辅助；真实读取只关心接口名）。 */
    public static List<String> readServiceLines(InputStream in) throws IOException {
        List<String> lines = new ArrayList<>();
        if (in == null) {
            return lines;
        }
        for (String raw : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
            String line = raw.strip();
            if (!line.isEmpty() && !line.startsWith("#")) {
                lines.add(line);
            }
        }
        return lines;
    }
}
