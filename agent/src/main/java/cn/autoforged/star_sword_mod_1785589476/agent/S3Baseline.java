package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.File;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.CodeSource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * S3′ 的<b>基线来源</b>：拿"隔离前这一类当前生效的整类字节"，拿不到就不执行。
 *
 * <h2>为什么不是直接读 applydump</h2>
 * <p>native {@code applydump}（{@code PROTOCOL.md §4.13}）返回的是<b>方法粒度</b>的
 * {@code GetBytecodes} 字节，<b>不是</b>能直接喂给 {@code redefineClasses} 的整类文件。
 * 所以基线由两部分组成：
 * <ol>
 *   <li><b>整类字节</b>：从该类的 {@code CodeSource}（jar 条目 / 目录文件）只读读出；</li>
 *   <li><b>有效性证明</b>：用 applydump 取该类 {@code transform} 的"当前已应用字节"，
 *       与磁盘整类里同一方法的 {@code Code} 逐字节比对。<b>只有比对一致</b>才认为
 *       磁盘字节就是当前基线；不一致（类在加载期被别的 transformer 改过、或磁盘文件
 *       在加载后被替换）一律记 {@code s3.patch.noBaseline} 并放弃。</li>
 * </ol>
 *
 * <h2>失败语义</h2>
 * <ul>
 *   <li>native 没开 {@code applydump=1} / 没配 {@code dumpdir} → 不执行（没有证据就不改）；</li>
 *   <li>超时（默认 3s）、结果失败、读不到 {@code .applied.bin} → 不执行；</li>
 *   <li>{@code CodeSource} 为空（运行期 {@code defineClass}）或不是 file: 协议 → 不执行。</li>
 * </ul>
 *
 * <p>本类只读文件、只走 native 已有的 applied 请求通道，<b>不改任何字节</b>。
 */
public final class S3Baseline {

    public static final String APPLIED_REQUEST = "applied-request.tsv";
    public static final String APPLIED_RESULT = "applied-result.tsv";
    public static final long APPLIED_TIMEOUT_MILLIS = 3_000L;

    /** 基线结果；{@code ok=false} 时 {@code reason} 可直接写日志。 */
    public record Result(boolean ok, byte[] classBytes, String source, String sha12,
                         String methodDesc, String reason) {
        public static Result reject(String reason) {
            return new Result(false, null, "<none>", "-", "", reason);
        }
    }

    private S3Baseline() {
    }

    /**
     * 取一个候选 transformer 类的可回滚基线。
     *
     * @param className  二进制类名（点号）
     * @param codeSource 该类 protection domain 的 CodeSource（可空）
     */
    public static Result acquire(String className, CodeSource codeSource) {
        byte[] whole = readWhole(className, codeSource);
        if (whole == null) {
            return Result.reject("no-class-bytes");
        }
        if (S3QuarantinePatch.transformDescriptors(whole).isEmpty()) {
            return Result.reject("no-transform-method");
        }
        String desc = S3QuarantinePatch.DESC_LEGACY;
        if (S3QuarantinePatch.methodCode(whole, "transform", desc) == null) {
            desc = S3QuarantinePatch.DESC_MODULE;
        }
        return verifyBaseline(className, codeSource, whole, "transform", desc);
    }

    /**
     * <b>通用扩展（死亡页加速器复用 S3′ 原语）</b>：为"取消任意一个方法"取可回滚基线。
     *
     * <p>规则与 S3′ 完全一致，没有放松：
     * <ol>
     *   <li>整类字节来自 {@code CodeSource}（jar 条目 / 目录文件）；</li>
     *   <li>native {@code applydump=1} 取该方法的"当前已应用字节"；</li>
     *   <li>与磁盘整类里同一方法的 {@code Code} <b>逐字节相等</b>才算基线有效；</li>
     *   <li>applydump/dumpdir 未配置、超时、失败、不一致 → {@code ok=false}，<b>不执行</b>。</li>
     * </ol>
     */
    public static Result acquire(String className, CodeSource codeSource,
                                 String methodName, String descriptor) {
        byte[] whole = readWhole(className, codeSource);
        if (whole == null) {
            return Result.reject("no-class-bytes");
        }
        return verifyBaseline(className, codeSource, whole, methodName, descriptor);
    }

    private static byte[] readWhole(String className, CodeSource codeSource) {
        try {
            URL location = codeSource == null ? null : codeSource.getLocation();
            return readClassBytes(className, location);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Result verifyBaseline(String className, CodeSource codeSource, byte[] whole,
                                         String methodName, String descriptor) {
        if (whole == null || whole.length == 0) {
            return Result.reject("no-class-bytes");
        }
        String source = codeSource == null || codeSource.getLocation() == null
                ? "<none>" : codeSource.getLocation().toExternalForm();
        if (methodName == null || methodName.isBlank() || descriptor == null || descriptor.isBlank()) {
            return Result.reject("bad-target");
        }
        String sha12 = sha12(whole);
        byte[] diskCode = S3QuarantinePatch.methodCode(whole, methodName, descriptor);
        if (diskCode == null) {
            return Result.reject("no-method-code");
        }
        if (!applyDumpConfigured()) {
            return Result.reject("applydump-not-configured");
        }
        String dumpDir = configuredDumpDir();
        if (dumpDir == null || dumpDir.isBlank()) {
            return Result.reject("dumpdir-not-configured");
        }
        Applied applied = requestApplied(className, methodName, descriptor, Paths.get(dumpDir));
        if (applied == null) {
            return Result.reject("applydump-timeout");
        }
        if (!applied.ok()) {
            return Result.reject("applydump-" + applied.reason());
        }
        if (applied.bytes() == null) {
            return Result.reject("applied-bytes-unreadable");
        }
        if (!java.util.Arrays.equals(diskCode, applied.bytes())) {
            return Result.reject("applied-mismatch");
        }
        return new Result(true, whole, source, sha12, descriptor, "");
    }

    /** 整类字节的完整 SHA-256（小写 hex），给 spec 的版本锁用。 */
    public static String sha256Hex(byte[] data) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "-";
        }
    }

    /** 取 CodeSource 里的整类字节（不做 applydump 校验），给"加载期指纹"路径用。 */
    public static byte[] readWholeClass(String className, CodeSource codeSource) {
        return readWhole(className, codeSource);
    }

    /** 从 jar 条目或目录读整类字节；读不到返回 {@code null}。 */
    private static byte[] readClassBytes(String className, URL location) throws Exception {
        if (location == null || !"file".equalsIgnoreCase(location.getProtocol())) {
            return null;
        }
        Path path = Paths.get(location.toURI());
        String entry = className.replace('.', '/') + ".class";
        if (Files.isDirectory(path)) {
            Path file = path.resolve(entry);
            return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
        }
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try (JarFile jar = new JarFile(path.toFile())) {
            JarEntry found = jar.getJarEntry(entry);
            if (found == null) {
                // 有些加载器把 jar 位置指到 BOOT-INF/classes 之类；退一步按后缀唯一匹配。
                java.util.Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry candidate = entries.nextElement();
                    if (candidate.getName().endsWith("/" + entry)) {
                        if (found != null) {
                            return null; // 多个同后缀候选：不猜
                        }
                        found = candidate;
                    }
                }
            }
            if (found == null) {
                return null;
            }
            try (InputStream in = jar.getInputStream(found)) {
                return in.readAllBytes();
            }
        }
    }

    // ------------------------------------------------------------- applydump

    private record Applied(boolean ok, byte[] bytes, String reason) {
    }

    /**
     * 走 native 既有的 applied 请求通道：写 {@code applied-request.tsv}（临时文件 + 原子改名），
     * 轮询 {@code applied-result.tsv}，成功后读结果里的 {@code .applied.bin}。
     *
     * <p>超时/失败返回 {@code null} 或 {@code ok=false}；<b>绝不</b>退回"用磁盘字节猜"。
     */
    private static Applied requestApplied(String className, String methodName, String desc, Path dir) {
        String token = Long.toHexString(System.nanoTime()) + "-s3";
        try {
            Files.createDirectories(dir);
            Path target = dir.resolve(APPLIED_REQUEST);
            Path temp = dir.resolve(APPLIED_REQUEST + ".tmp");
            String body = "token=" + token + "\nclass=" + className + "\nmethod=" + methodName
                    + "\ndesc=" + desc + "\n";
            Files.writeString(temp, body, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable t) {
            return new Applied(false, null, "request-write:" + t.getClass().getSimpleName());
        }

        Path result = dir.resolve(APPLIED_RESULT);
        long deadline = System.nanoTime() + APPLIED_TIMEOUT_MILLIS * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(result)) {
                try {
                    Map<String, String> kv = parseKv(Files.readString(result, StandardCharsets.UTF_8));
                    if (token.equals(kv.getOrDefault("token", ""))) {
                        String ok = kv.getOrDefault("ok", "0");
                        String file = kv.getOrDefault("file", "");
                        String reason = kv.getOrDefault("reason", "");
                        deleteQuietly(result);
                        if (!"1".equals(ok)) {
                            return new Applied(false, null, reason.isBlank() ? "failed" : reason);
                        }
                        Path bin = dir.resolve(file);
                        if (!file.isBlank() && Files.isRegularFile(bin)) {
                            return new Applied(true, Files.readAllBytes(bin), "");
                        }
                        return new Applied(false, null, "bin-missing");
                    }
                } catch (Throwable t) {
                    // 结果文件可能正被 native 写：下一轮再读
                }
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (Throwable ignored) {
            // 删不掉不影响结论
        }
    }

    private static Map<String, String> parseKv(String text) {
        Map<String, String> map = new LinkedHashMap<>();
        if (text == null) {
            return map;
        }
        for (String line : text.split("\\R")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                map.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        }
        return map;
    }

    private static boolean applyDumpConfigured() {
        String options = nativeOptions();
        if (options == null) {
            return false;
        }
        String lower = options.toLowerCase(Locale.ROOT);
        return lower.contains("applydump=1") || lower.contains("applydump=on")
                || lower.contains("applydump=true") || lower.contains("applydump=yes");
    }

    private static String configuredDumpDir() {
        String options = nativeOptions();
        if (options == null) {
            return null;
        }
        for (String part : options.split("[,;]")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).trim().equalsIgnoreCase("dumpdir")) {
                String value = part.substring(eq + 1).trim();
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    /** native options：系统属性优先，其次启动命令行的 {@code -agentpath:...=...}。 */
    private static String nativeOptions() {
        try {
            String value = System.getProperty("star_sword.native.options");
            if (value != null && !value.isBlank()) {
                return value;
            }
        } catch (Throwable ignored) {
            // fall through
        }
        try {
            List<String> args = ManagementFactory.getRuntimeMXBean().getInputArguments();
            for (String arg : args) {
                if (arg != null && arg.startsWith("-agentpath:")) {
                    int eq = arg.indexOf('=');
                    if (eq > 0) {
                        return arg.substring(eq + 1);
                    }
                }
            }
        } catch (Throwable ignored) {
            // 拿不到启动参数 = 视为未配置
        }
        return null;
    }

    /** 类字节 SHA-256 前 12 位（日志关联用）。 */
    static String sha12(byte[] data) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data);
            StringBuilder sb = new StringBuilder(12);
            for (int i = 0; i < 6; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "-";
        }
    }

    /** 给测试/诊断：applydump 是否已配置。 */
    public static boolean appliedConfigured() {
        return applyDumpConfigured();
    }

    /** 给测试/诊断：配置的 dumpdir（可能为 null）。 */
    public static String dumpDir() {
        return configuredDumpDir();
    }

    /** 测试用：读 jar/目录里的类字节（不做 applydump 校验）。 */
    static byte[] readClassForTest(String className, CodeSource codeSource) {
        try {
            return readClassBytes(className,
                    codeSource == null ? null : codeSource.getLocation());
        } catch (Throwable t) {
            return null;
        }
    }
}
