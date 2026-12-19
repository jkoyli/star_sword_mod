package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 第三档页的只读扫描模型：{@code mods/}（以及 {@code run/mods}）下的每个 jar。
 *
 * <p>判定与运行时 {@code SelfExempt} 的 W1/W2/W3 口径对齐，但本类保持纯 JDK、
 * 不加载运行期 helper：
 * <ul>
 *   <li><b>W2 本模组</b>：文件名是 {@code star_sword_mod-*.jar}，或 SHA-256 与编辑器
 *       所在发布 jar 相同，或与主 jar 同目录的 companion {@code star_sword_early.jar}
 *       （与 {@code SelfExempt.isSelfJar} 的口径一致）；</li>
 *   <li><b>W1 平台</b>：文件名命中 Forge/FML/Mixin/ASM 等平台组件命名；</li>
 *   <li><b>W3 trust</b>：{@code config/star_sword/trust.jsonl} 的合法行里 SHA-256 或
 *       路径命中；</li>
 *   <li><b>未授权</b>：以上都不命中。第三档准入制下就是“将被拦”。</li>
 * </ul>
 *
 * <p><b>只读</b>：本类只列目录、算哈希，不打开/复制/改名/锁定任何 jar。
 * 目录可用 {@code -Dstar_sword.mods.dir=<dir>} 覆盖；否则依次扫描
 * {@code <gameDir>/mods} 与 {@code <gameDir>/run/mods}（同一绝对路径只扫一次）。
 */
public final class ModsScanner {

    /** 与运行期 {@code SelfExempt.PROP_MODS_DIR} 同名；编辑器只读扫描。 */
    public static final String MODS_DIR_PROPERTY = "star_sword.mods.dir";

    /**
     * 与运行期 {@code SelfExempt.SELF_EARLY_JAR} 同名：与主 jar 同目录的早期服务 companion。
     *
     * <p>编辑器不加载运行期 helper，因此在这里镜像同一常量；两者若改名必须同步。
     */
    public static final String SELF_EARLY_JAR = "star_sword_early.jar";

    /**
     * P3-E 后果段落（逐字固定；UI 确认框与测试都引用这同一个常量）。
     *
     * <p>任何改动都必须同步产品文案；测试会逐字比对。
     */
    public static final String CONSEQUENCE_TEXT =
            "第三档是准入制：开启后，mods/ 目录中所有不在白名单（平台/本模组/trust.jsonl）里的 jar "
                    + "都会被立即在内存中打空、拒绝后续接入并摘除其席位——包括你没有主动怀疑过的模组。"
                    + "该操作只对本次进程生效，重启完全恢复；已打空的类无法在进程内还原。"
                    + "开启即视为你已知情并接受该后果。把某个 jar 的 SHA 加入 trust.jsonl 即可放行它。";

    /** 白名单类别（顺序即 UI 优先级）。 */
    public enum Kind {
        SELF("W2 本模组", true),
        PLATFORM("W1 平台", true),
        TRUST("W3 trust", true),
        UNAUTHORIZED("未授权", false);

        private final String label;
        private final boolean whitelisted;

        Kind(String label, boolean whitelisted) {
            this.label = label;
            this.whitelisted = whitelisted;
        }

        public String label() {
            return label;
        }

        public boolean whitelisted() {
            return whitelisted;
        }
    }

    /** 一个被扫描到的 jar；{@code sha256} 是整文件哈希（可能为空，读失败时）。 */
    public record ModJar(Path path,
                         String relativePath,
                         String fileName,
                         String sha256,
                         String sha12,
                         Kind kind,
                         String reason) {

        public boolean blocked() {
            return kind == Kind.UNAUTHORIZED;
        }

        /** UI 判定列：W1/W2/W3 直接显示类别；未授权仅 tier=3 显示“已拦截”。 */
        public String verdict(boolean thirdTierActive) {
            if (!blocked()) {
                return kind.label();
            }
            return thirdTierActive ? "已拦截" : "未授权（tier=3 才拦）";
        }
    }

    private static final List<String> PLATFORM_PREFIXES = List.of(
            "forge-", "forge_", "fmlcore", "javafmllanguage", "lowcodelanguage",
            "mclanguage", "minecraft", "mcp-", "mcp_", "mixin-", "mixin_",
            "asm-", "asm_", "launchwrapper", "securejarhandler", "bootstraplauncher",
            "jarjar", "modlauncher", "accesstransformers", "lwjgl", "authlib",
            "brigadier", "datafixerupper", "eventbus");

    private ModsScanner() {
    }

    /**
     * 需要扫描的目录（已去重、保持顺序）。
     *
     * <p>{@code -Dstar_sword.mods.dir} 一旦有值就只扫它；否则扫 gameDir/mods
     * 与 gameDir/run/mods。
     */
    public static List<Path> modsDirs(Path gameDir) {
        Path base = (gameDir == null ? Path.of(".") : gameDir).toAbsolutePath().normalize();
        String override = System.getProperty(MODS_DIR_PROPERTY);
        List<Path> dirs = new ArrayList<>();
        if (override != null && !override.isBlank()) {
            dirs.add(Path.of(override.trim()).toAbsolutePath().normalize());
            return List.copyOf(dirs);
        }
        Set<Path> seen = new LinkedHashSet<>();
        for (Path candidate : List.of(base.resolve("mods"), base.resolve("run/mods"))) {
            Path normalized = candidate.toAbsolutePath().normalize();
            if (seen.add(normalized)) {
                dirs.add(normalized);
            }
        }
        return List.copyOf(dirs);
    }

    /** 所有 jar 文件（不哈希；供诊断页计数）。 */
    public static List<Path> jarFiles(Path gameDir) {
        List<Path> jars = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        for (Path dir : modsDirs(gameDir)) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> stream = Files.list(dir)) {
                stream.filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString()
                                .toLowerCase(Locale.ROOT).endsWith(".jar"))
                        .sorted((left, right) -> left.getFileName().toString()
                                .compareToIgnoreCase(right.getFileName().toString()))
                        .forEach(path -> {
                            Path absolute = path.toAbsolutePath().normalize();
                            if (seen.add(absolute)) {
                                jars.add(absolute);
                            }
                        });
            } catch (IOException ignored) {
                // 扫不动就跳过这个目录；UI 会显示实际扫到的数量。
            }
        }
        return List.copyOf(jars);
    }

    /** 扫描并判定（只读）。 */
    public static List<ModJar> scan(Path gameDir, TrustFile trust) {
        Path base = (gameDir == null ? Path.of(".") : gameDir).toAbsolutePath().normalize();
        Set<String> trustShas = new LinkedHashSet<>();
        List<String> trustPaths = new ArrayList<>();
        if (trust != null) {
            for (TrustFile.Entry entry : trust.validEntries()) {
                if (entry.sha256() != null && !entry.sha256().isBlank()) {
                    trustShas.add(entry.sha256().toLowerCase(Locale.ROOT));
                }
                String normalized = normalizePath(entry.path());
                if (!normalized.isEmpty()) {
                    trustPaths.add(normalized);
                }
            }
        }
        String selfSha = selfJarSha();
        List<ModJar> out = new ArrayList<>();
        for (Path jar : jarFiles(base)) {
            String name = jar.getFileName().toString();
            String sha256 = sha256(jar);
            String relative = relativePath(base, jar);
            Kind kind = classify(name, relative, jar, sha256, selfSha, trustShas, trustPaths,
                    isEarlyCompanion(jar));
            out.add(new ModJar(jar, relative, name, sha256, sha12(sha256), kind,
                    reason(kind, name)));
        }
        return List.copyOf(out);
    }

    private static Kind classify(String fileName,
                                 String relativePath,
                                 Path absolute,
                                 String sha256,
                                 String selfSha,
                                 Set<String> trustShas,
                                 List<String> trustPaths,
                                 boolean earlyCompanion) {
        String lowerName = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (lowerName.startsWith("star_sword_mod-")
                || (!selfSha.isEmpty() && selfSha.equals(sha256))
                || earlyCompanion) {
            return Kind.SELF;
        }
        for (String prefix : PLATFORM_PREFIXES) {
            if (lowerName.startsWith(prefix)) {
                return Kind.PLATFORM;
            }
        }
        if (sha256 != null && !sha256.isEmpty()
                && trustShas.contains(sha256.toLowerCase(Locale.ROOT))) {
            return Kind.TRUST;
        }
        if (trustPathMatches(relativePath, absolute, trustPaths)) {
            return Kind.TRUST;
        }
        return Kind.UNAUTHORIZED;
    }

    /**
     * 是否是 W2 本模组 companion：
     * {@code star_sword_early.jar} 且与主 jar 同目录，或与同一目录下的
     * {@code star_sword_mod-*.jar} 同级（对齐 {@code SelfExempt.isSelfJar} 的 E1 同目录判据）。
     *
     * <p>不按“名字像自己”放宽：单独放在别处、没有主 jar 同级的 early jar 仍是未授权。
     */
    static boolean isEarlyCompanion(Path jar) {
        if (jar == null || jar.getFileName() == null) {
            return false;
        }
        if (!jar.getFileName().toString().equalsIgnoreCase(SELF_EARLY_JAR)) {
            return false;
        }
        Path parent = jar.toAbsolutePath().normalize().getParent();
        if (parent == null) {
            return false;
        }
        Path self = selfJarPath();
        if (self != null && self.getParent() != null && parent.equals(self.getParent())) {
            return true;
        }
        try (Stream<Path> siblings = Files.list(parent)) {
            return siblings.filter(Files::isRegularFile).anyMatch(sibling -> {
                String name = sibling.getFileName().toString().toLowerCase(Locale.ROOT);
                return name.startsWith("star_sword_mod-") && name.endsWith(".jar");
            });
        } catch (IOException ignored) {
            return false;
        }
    }

    /**
     * trust 条目路径是否命中该 jar（供黑名单操作复用同一路径口径，避免误删其他条目）。
     */
    public static boolean trustEntryMatchesJar(String entryPath, String relativePath,
                                               Path absolute) {
        String entry = normalizePath(entryPath);
        if (entry.isEmpty()) {
            return false;
        }
        String normalizedRelative = normalizePath(relativePath);
        String full = normalizePath(absolute == null ? "" : absolute.toString());
        if (entry.equals(normalizedRelative) || entry.equals(full)) {
            return true;
        }
        if (!normalizedRelative.isEmpty() && entry.endsWith("/" + normalizedRelative)) {
            return true;
        }
        return !full.isEmpty() && full.endsWith("/" + entry);
    }

    private static boolean trustPathMatches(String relativePath, Path absolute,
                                            List<String> trustPaths) {
        for (String entry : trustPaths) {
            if (trustEntryMatchesJar(entry, relativePath, absolute)) {
                return true;
            }
        }
        return false;
    }

    private static String reason(Kind kind, String fileName) {
        return switch (kind) {
            case SELF -> "本模组发布 jar / 同目录 companion（W2），准入制不拦。";
            case PLATFORM -> "平台组件（W1：" + fileName + "），准入制不拦。";
            case TRUST -> "在 trust.jsonl 白名单（W3），准入制不拦。";
            case UNAUTHORIZED -> "不在 W1/W2/W3，tier=3 时会被准入拦截。";
        };
    }

    private static String relativePath(Path base, Path jar) {
        try {
            if (jar.startsWith(base)) {
                return base.relativize(jar).toString().replace('\\', '/');
            }
        } catch (RuntimeException ignored) {
            // 不同盘符等情况下退回绝对路径。
        }
        return jar.toString().replace('\\', '/');
    }

    private static String normalizePath(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.trim().replace('\\', '/').toLowerCase(Locale.ROOT);
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        return value;
    }

    /** 编辑器自身/发布 jar 的 SHA-256（用于 W2 判定）；拿不到返回空串。 */
    private static String selfJarSha() {
        resolveSelfJar();
        return SELF_SHA;
    }

    /** 编辑器自身/发布 jar 的路径（用于同目录 companion 判定）；拿不到返回 null。 */
    private static Path selfJarPath() {
        resolveSelfJar();
        return SELF_JAR_PATH;
    }

    private static void resolveSelfJar() {
        if (SELF_SHA_RESOLVED) {
            return;
        }
        synchronized (ModsScanner.class) {
            if (SELF_SHA_RESOLVED) {
                return;
            }
            String sha = "";
            Path path = null;
            try {
                Path candidate = Path.of(StartupArgs.resolveAgentJar()).toAbsolutePath().normalize();
                if (Files.isRegularFile(candidate)) {
                    path = candidate;
                    sha = sha256(candidate);
                }
            } catch (RuntimeException ignored) {
                sha = "";
            }
            SELF_SHA = sha;
            SELF_JAR_PATH = path;
            SELF_SHA_RESOLVED = true;
        }
    }

    private static volatile String SELF_SHA = "";
    private static volatile Path SELF_JAR_PATH;
    private static volatile boolean SELF_SHA_RESOLVED;

    /** 整数 SHA-256（小写 hex）；读不到返回空串。 */
    public static String sha256(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return "";
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            StringBuilder out = new StringBuilder(64);
            for (byte value : digest.digest()) {
                out.append(Character.forDigit((value >> 4) & 0xF, 16));
                out.append(Character.forDigit(value & 0xF, 16));
            }
            return out.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    /** SHA-256 前 12 位；空哈希返回 "—"。 */
    public static String sha12(String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            return "—";
        }
        return sha256.length() <= 12 ? sha256 : sha256.substring(0, 12);
    }

    /** 某目录扫描结果的简短摘要（UI 状态行）。 */
    public static String dirsText(Path gameDir) {
        List<Path> dirs = modsDirs(gameDir);
        StringBuilder out = new StringBuilder();
        for (Path dir : dirs) {
            if (!out.isEmpty()) {
                out.append("；");
            }
            out.append(dir).append(Files.isDirectory(dir) ? "" : "（不存在）");
        }
        return out.toString();
    }
}
