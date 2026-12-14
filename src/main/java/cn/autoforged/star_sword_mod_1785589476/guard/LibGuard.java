package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport.Counters;
import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * <b>原生库守卫（决策层）</b>：哈希黑名单 + 路径子树 + 我方 DLL 白名单。
 *
 * <p>与 echoes 的默认全开路径判据相反，本实现默认<b>什么也不拦</b>：
 * <ul>
 *   <li>哈希黑名单默认为空；只能通过系统属性或配置文件显式加入；</li>
 *   <li>路径子树默认为空；只拦显式点名的子树；</li>
 *   <li>我方 DLL（{@code starsword_jvmti*} / 登记路径 / 本 mod 的 CodeSource）永远放行，
 *       即使它的哈希出现在黑名单里（避免“自己更新后哈希变了把自己锁死”）；</li>
 *   <li>哈希拿不到、配置读不到、路径为空一律 fail-open。</li>
 * </ul>
 *
 * <p>可配置项（系统属性优先于默认文件；两处条目取并集）：
 * <table>
 *   <caption>配置</caption>
 *   <tr><th>系统属性</th><th>含义</th></tr>
 *   <tr><td>{@code star_sword.libguard.file}</td><td>黑名单文件，默认 {@code config/star_sword/libguard-blacklist.txt}</td></tr>
 *   <tr><td>{@code star_sword.libguard.hashes}</td><td>逗号/分号分隔的 SHA-256（64 hex）</td></tr>
 *   <tr><td>{@code star_sword.libguard.subtrees}</td><td>分号分隔的路径子树</td></tr>
 * </table>
 * 文件行格式：{@code sha256=<64hex>}、裸 64 hex、{@code subtree=<path>}、{@code path=<path>}；
 * {@code #}/{@code //} 开头为注释，坏行跳过，不影响其它条目。
 *
 * <p><b>本类不加载/拦截任何 DLL</b>；真正的 {@code LoadLibraryExW}/{@code LdrLoadDll} hook
 * 在 native 侧。native 桥把已解析的路径 + SHA 传给 {@link #check(Path, String, GuardSupport.Mode)}
 * 即可得到同一份判定。纯 JDK，可离线测试。
 */
public final class LibGuard {

    /** 黑名单文件系统属性。 */
    public static final String PROP_FILE = "star_sword.libguard.file";
    /** 哈希系统属性。 */
    public static final String PROP_HASHES = "star_sword.libguard.hashes";
    /** 路径子树系统属性。 */
    public static final String PROP_SUBTREES = "star_sword.libguard.subtrees";

    /** 默认黑名单文件位置（默认不存在 ⇒ 空表）。 */
    public static final Path DEFAULT_FILE = Paths.get("config", "star_sword", "libguard-blacklist.txt");

    private static final Counters COUNTERS = new Counters();

    private static volatile long stamp = Long.MIN_VALUE;
    private static volatile Set<String> hashes = Set.of();
    private static volatile List<String> subtrees = List.of();

    private LibGuard() {
    }

    /** 决策结果。 */
    public enum Verdict {
        /** 我方 DLL（E2/E5 白名单）。 */
        SELF,
        /** 未命中任何黑名单。 */
        ALLOW,
        /** report 档：记录后放行。 */
        REPORT,
        /** deny 档：拒绝。 */
        DENY,
        /** 信息不足（路径/哈希/配置）⇒ fail-open。 */
        UNKNOWN,
        /** 开关关闭。 */
        DISABLED
    }

    /**
     * 单次判定。
     *
     * @param verdict  结论
     * @param allowed  true = 允许加载；false = 拒绝
     * @param reason   简短原因
     * @param path     规范化后的路径
     * @param sha256   小写 SHA-256；未知为空串
     */
    public record Decision(Verdict verdict, boolean allowed, String reason, String path, String sha256) {

        public String event() {
            return "libguard." + verdict.name().toLowerCase(Locale.ROOT);
        }
    }

    // ===================== 判定 =====================

    /** 用策略开关 {@code libguard} 当前档位判定。 */
    public static Decision check(Path path) {
        return check(path, null, GuardSupport.policyMode("libguard", GuardSupport.Mode.REPORT));
    }

    /** 显式计算哈希后判定。 */
    public static Decision check(Path path, GuardSupport.Mode mode) {
        return check(path, null, mode);
    }

    /** 字符串入口（native 桥只给路径时用）。 */
    public static Decision check(String path, String sha256, GuardSupport.Mode mode) {
        Path file;
        try {
            file = path == null || path.isBlank() ? null : Paths.get(path);
        } catch (Throwable ignored) {
            file = null;
        }
        return check(file, sha256, mode);
    }

    /**
     * 核心判定。
     *
     * @param path   被加载的 DLL 路径（可 null）
     * @param sha256 native 已算好的 SHA-256（可 null；null 时按需现算）
     * @param mode   report/deny（null ⇒ report）
     */
    public static Decision check(Path path, String sha256, GuardSupport.Mode mode) {
        GuardSupport.Mode effective = mode == null ? GuardSupport.Mode.REPORT : mode;
        try {
            COUNTERS.inc("checked");
            if (path == null) {
                COUNTERS.inc("unknown");
                return new Decision(Verdict.UNKNOWN, true, "fail-open-null-path", "", "");
            }
            String normalized = GuardSupport.normalizePath(path);

            // 白名单必须先于黑名单：我方 DLL 即使哈希在黑名单里也放行。
            if (isSelfLib(path)) {
                COUNTERS.inc("self");
                return new Decision(Verdict.SELF, true, "E2/E5-self-dll", normalized, safeSha(sha256));
            }

            reload();
            String sha = safeSha(sha256);
            boolean hashKnown = !sha.isEmpty();
            if (!hashKnown) {
                sha = SelfExempt.sha256(path);
                hashKnown = !sha.isEmpty();
            }

            boolean hashHit = hashKnown && hashes.contains(sha);
            boolean subtreeHit = underBlacklistedSubtree(normalized);
            String reason = hashHit && subtreeHit ? "hash+subtree"
                    : hashHit ? "hash" : subtreeHit ? "subtree" : "";

            if (!hashHit && !subtreeHit) {
                COUNTERS.inc("allow");
                if (!hashKnown) {
                    COUNTERS.inc("unknown-hash");
                    return new Decision(Verdict.UNKNOWN, true,
                            "fail-open-hash-unavailable", normalized, "");
                }
                return new Decision(Verdict.ALLOW, true, "not-listed", normalized, sha);
            }

            if (effective == GuardSupport.Mode.OFF) {
                COUNTERS.inc("disabled");
                return new Decision(Verdict.DISABLED, true, "switch-off:" + reason, normalized, sha);
            }
            if (effective == GuardSupport.Mode.REPORT) {
                COUNTERS.inc("report");
                COUNTERS.inc("report." + reason);
                GuardSupport.emit("libguard.report",
                        "path=\"" + normalized + "\" sha256=" + sha + " reason=" + reason);
                return new Decision(Verdict.REPORT, true, "report:" + reason, normalized, sha);
            }

            COUNTERS.inc("deny");
            COUNTERS.inc("deny." + reason);
            GuardSupport.emit("libguard.deny",
                    "path=\"" + normalized + "\" sha256=" + sha + " reason=" + reason);
            return new Decision(Verdict.DENY, false, "deny:" + reason, normalized, sha);
        } catch (Throwable ignored) {
            COUNTERS.inc("failed-open");
            return new Decision(Verdict.UNKNOWN, true, "decision-failed-open",
                    GuardSupport.normalizePath(path), safeSha(sha256));
        }
    }

    /** 我方 DLL 白名单：登记路径、{@code starsword_jvmti} 前缀、本 mod CodeSource。 */
    public static boolean isSelfLib(Path path) {
        if (path == null) {
            return false;
        }
        try {
            if (SelfExempt.isSelfModule(path) || SelfExempt.isSelfJar(path)) {
                return true;
            }
            String name = path.getFileName() == null ? "" : path.getFileName().toString();
            return name.toLowerCase(Locale.ROOT).startsWith(SelfExempt.SELF_LIB_PREFIX);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 路径是否位于某个显式黑名单子树下。 */
    public static boolean underBlacklistedSubtree(String normalizedPath) {
        if (normalizedPath == null || normalizedPath.isBlank()) {
            return false;
        }
        String path = normalizedPath.toLowerCase(Locale.ROOT);
        for (String subtree : subtrees) {
            if (subtree.isEmpty()) {
                continue;
            }
            if (path.equals(subtree) || path.startsWith(subtree + "\\")
                    || path.startsWith(subtree + "/")) {
                return true;
            }
        }
        return false;
    }

    // ===================== 配置 =====================

    /** 按文件 mtime 热加载；系统属性条目每次都并进来（启动参数，不会变）。 */
    public static void reload() {
        long current = stamp();
        if (current == stamp) {
            return;
        }
        stamp = current;
        Set<String> mergedHashes = new LinkedHashSet<>();
        List<String> mergedSubtrees = new ArrayList<>();
        readProperties(mergedHashes, mergedSubtrees);
        readFile(mergedHashes, mergedSubtrees);
        hashes = Set.copyOf(mergedHashes);
        subtrees = List.copyOf(mergedSubtrees);
    }

    /**
     * 缓存指纹 = 文件 mtime + 文件路径 + 两个系统属性。
     *
     * <p>把属性也算进去，运行期改 {@code -D} 属性（测试/热调试）也能触发重载，而不是只认文件。
     */
    private static long stamp() {
        Path file = blacklistFile();
        long fileStamp;
        try {
            fileStamp = Files.isRegularFile(file) ? Files.getLastModifiedTime(file).toMillis() : -1L;
        } catch (Throwable ignored) {
            fileStamp = -2L;
        }
        long propertyStamp = 31L * System.getProperty(PROP_HASHES, "").hashCode()
                + System.getProperty(PROP_SUBTREES, "").hashCode()
                + 17L * file.toString().hashCode();
        return 31L * fileStamp + propertyStamp;
    }

    private static Path blacklistFile() {
        String raw = System.getProperty(PROP_FILE);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_FILE;
        }
        try {
            return Paths.get(raw);
        } catch (Throwable ignored) {
            return DEFAULT_FILE;
        }
    }

    private static void readProperties(Set<String> outHashes, List<String> outSubtrees) {
        String propertyHashes = System.getProperty(PROP_HASHES);
        if (propertyHashes != null) {
            for (String token : propertyHashes.split("[,;\\s]+")) {
                addHash(outHashes, token);
            }
        }
        String propertySubtrees = System.getProperty(PROP_SUBTREES);
        if (propertySubtrees != null) {
            for (String token : propertySubtrees.split(";")) {
                addSubtree(outSubtrees, token);
            }
        }
    }

    private static void readFile(Set<String> outHashes, List<String> outSubtrees) {
        Path file = blacklistFile();
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String line = raw == null ? "" : raw.strip();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) {
                    continue;
                }
                String lower = line.toLowerCase(Locale.ROOT);
                if (lower.startsWith("sha256=")) {
                    addHash(outHashes, line.substring("sha256=".length()));
                } else if (lower.startsWith("hash=")) {
                    addHash(outHashes, line.substring("hash=".length()));
                } else if (lower.startsWith("subtree=")) {
                    addSubtree(outSubtrees, line.substring("subtree=".length()));
                } else if (lower.startsWith("path=")) {
                    addSubtree(outSubtrees, line.substring("path=".length()));
                } else {
                    // 裸 64 hex 视为哈希；其它无法识别的行直接跳过（fail-open）。
                    addHash(outHashes, line);
                }
            }
        } catch (Throwable ignored) {
            // 配置读失败 = 空表；不会因为坏文件误拦。
        }
    }

    private static void addHash(Set<String> target, String raw) {
        if (raw == null) {
            return;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.length() == 64 && value.chars().allMatch(c -> Character.digit(c, 16) >= 0)) {
            target.add(value);
        }
    }

    private static void addSubtree(List<String> target, String raw) {
        if (raw == null) {
            return;
        }
        String value = raw.trim().replace("\"", "");
        if (value.isEmpty()) {
            return;
        }
        String normalized = GuardSupport.normalizePath(value);
        if (!normalized.isEmpty()) {
            target.add(normalized);
        }
    }

    private static String safeSha(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return value.length() == 64 ? value : "";
    }

    // ===================== 状态 =====================

    /** 一行状态；不声称任何 DLL hook 已安装。 */
    public static String status() {
        reload();
        GuardSupport.Mode mode = GuardSupport.policyMode("libguard", GuardSupport.Mode.REPORT);
        return "libguard mode=" + GuardSupport.modeName(mode)
                + " hashes=" + hashes.size()
                + " subtrees=" + subtrees.size()
                + " checked=" + COUNTERS.get("checked")
                + " report=" + COUNTERS.get("report")
                + " deny=" + COUNTERS.get("deny")
                + " self=" + COUNTERS.get("self")
                + " allow=" + COUNTERS.get("allow")
                + " unknown=" + COUNTERS.get("unknown")
                + " file=" + blacklistFile()
                + " native=not-installed decisionOnly=true";
    }

    public static Counters counters() {
        return COUNTERS;
    }

    /** 当前黑名单哈希（测试/诊断只读）。 */
    public static Set<String> hashes() {
        reload();
        return hashes;
    }

    /** 当前黑名单子树（测试/诊断只读）。 */
    public static List<String> subtrees() {
        reload();
        return subtrees;
    }

    /** 测试隔离：清计数并强制下次 reload。 */
    public static void resetForTest() {
        COUNTERS.clear();
        stamp = Long.MIN_VALUE;
        hashes = Set.of();
        subtrees = List.of();
    }
}
