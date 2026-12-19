package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * ⑩ attachguard 的 <b>Java 侧纯逻辑 + 凭据文件</b>（无游戏依赖、可纯 JDK 单测）。
 *
 * <p>native 侧的守卫只认一个导出（{@code instrument.dll!Agent_OnAttach}）；本类负责三件事：
 * <ol>
 *   <li><b>档位</b>：{@code off|audit|log|block}，默认 {@link Mode#AUDIT}。Phase B：
 *       {@code log} 识别放行，{@code block} 拒绝未豁免的 Java agent；本类保留完整档位表，
 *       供 {@code tools/AttachGuardSimTest} 离线穷举。</li>
 *   <li><b>凭据</b>：每次启动生成一把随机 {@code sskey}，写到"仅本用户可读"的临时文件，
 *       供 helper / reclaim 在 attach options 里带上；native 侧比对。</li>
 *   <li><b>判据表</b>：{@link #specDecide} 是"options + key → 结论"的唯一纯函数；
 *       {@link #decideWithTrust} 在其上叠加 {@code trust.jsonl} 的路径 + SHA-256 命中
 *       （{@code sskey} <b>或</b> trust 命中即豁免）。</li>
 * </ol>
 *
 * <p><b>allowlist 只有一份</b>：{@code config/star_sword/trust.jsonl}。本类不再读取/维护
 * {@code attachguard.allow}；旧文件只由 {@code StarSwordAgent} 打迁移提示，不自动合并。
 * 运行时自身 E2/E1 条目由 {@link TrustAnchor} 在内存合成并随同一份 native trust cache 下发，
 * 不写回运营者 {@code trust.jsonl}。
 * Phase B 的 native 也按 {@code sskey OR trust 路径} 判定；Java 侧负责把 trust 归一化成
 * TSV 并异步复核 SHA。
 *
 * <h2>这不是安全边界（必须写进文档）</h2>
 * 同一个 OS 用户能读那个临时文件，也就能伪造 {@code sskey}。它只防止"我方自己的 helper /
 * reclaim 被自己的守卫误伤"，<b>不防人类 attacker</b>。真正的边界是"同用户=同权限"，
 * 那个边界我们给不了。
 *
 * <h2>绝不按"空 options"判自己人</h2>
 * echoes 的 attach 守卫有一个已知 bug：{@code options_is_ours()} 把空 options 直接放行。
 * 攻击者只要调 {@code loadAgent(path)} 不传 options 就能绕过。本类与 native 侧一样：
 * <b>key 缺失/为空/不匹配一律不是自己人</b>（见 {@link #extractSskey}）。
 */
public final class AttachGuard {

    /** 系统属性：{@code off|audit|log|block}（agent 启动时发布，状态行与 panic 都读它）。 */
    public static final String PROP_MODE = "star_sword.attachguard";

    /** 系统属性：本进程的 {@code sskey}（helper/reclaim 从这里取，或读 key 文件）。 */
    public static final String PROP_KEY = "star_sword.attachguard.sskey";

    /** 系统属性：key 文件绝对路径（仅本用户可读；helper 读它）。 */
    public static final String PROP_KEY_FILE = "star_sword.attachguard.keyfile";

    /** 系统属性：native 状态文件路径（native 武装/摘除时写；状态行读它）。 */
    public static final String PROP_STATUS_FILE = "star_sword.attachguard.status";

    /** 系统属性：本次启动 trust.jsonl 的可用条目数（status 行用；不是密码学证明）。 */
    public static final String PROP_TRUSTED = "star_sword.attachguard.trusted";

    /** 系统属性：归一化后的 trust TSV 绝对路径（native 的 {@code attachguard.trust=} 同值）。 */
    public static final String PROP_TRUST_FILE = "star_sword.attachguard.trustfile";

    /** 系统属性：Java 侧武装前自检结果（{@code ok}/{@code fail:<reason>}）。 */
    public static final String PROP_SELFCHECK = "star_sword.attachguard.selfcheck";

    /** trust.jsonl 归一化后的固定落点（相对工作目录）；native 只读这个 TSV。 */
    public static final String TRUST_CACHE_RELATIVE = "config/star_sword/.trust-cache.tsv";

    /**
     * attachguard 就绪文件的固定落点（相对工作目录）。native 在启动期 {@code -agentpath}
     * 先于 Java 武装时按这个默认值轮询；Java 侧写"TSV + sskey + 自检"都完成后才落盘。
     */
    public static final String READY_FILE_RELATIVE = "config/star_sword/.attachguard-ready";

    /** 系统属性：就绪文件绝对路径（native 的 {@code attachguardready=} 同值）。 */
    public static final String PROP_READY_FILE = "star_sword.attachguard.readyfile";

    /** 拒绝候选行落点（相对工作目录）；内容可直接粘贴进 trust.jsonl。 */
    public static final String REJECTED_CANDIDATES_RELATIVE = "logs/attach-rejected.jsonl";

    /** native 侧一次最多读入的 TSV 行数（C 侧 SS_ATTACHGUARD_TRUST_MAX 同值）。 */
    public static final int TRUST_CACHE_MAX_ENTRIES = 512;

    /** 与 NativeChannel 同名的 native options 属性（只读，用来推导默认状态文件路径）。 */
    public static final String PROP_NATIVE_OPTIONS = "star_sword.native.options";

    /** 默认档位：block（独立拦截基线；只有显式 override 或自检失败才降级）。 */
    public static final Mode DEFAULT_MODE = Mode.BLOCK;

    /**
     * 用户可见的覆盖边界：本守卫只 hook {@code instrument.dll!Agent_OnAttach}（Java agent jar
     * 入口）。启动期 {@code -agentpath}、运行期 {@code loadAgentPath}/{@code loadAgentLibrary}
     * 由 AttachListener 直接对目标 DLL 调用，进程注入完全不走 JVMTI attach——都不覆盖。
     * 这句话必须原样出现在状态行/README/设计文档里，不能只说"可挡外部 attach"。
     */
    public static final String COVERAGE =
            "covers=java-agent only; native loadAgentPath/-agentpath NOT covered";

    /** options 里的 key 名（大小写不敏感；与 native 的解析一致）。 */
    public static final String SSKEY_NAME = "sskey";

    /** key 的最大长度（Native 侧 SS_ATTACHGUARD_KEY_LEN-1；超出按不匹配处理）。 */
    public static final int KEY_MAX_LEN = 95;

    private static final SecureRandom RANDOM = new SecureRandom();

    /** 档位（数值顺序 = 干预强度：off < audit < log < block）。 */
    public enum Mode {
        OFF,
        AUDIT,
        LOG,
        BLOCK
    }

    /** 判据结论。 */
    public enum Verdict {
        /** 放行，且认定为我方。 */
        PASS_TRUSTED,
        /** 放行，但不是我方（audit/log 的常态；block 下不会出现）。 */
        PASS_UNTRUSTED,
        /** 拒绝（只有 block 档 + 非我方才会出现；Phase B 才接进 native）。 */
        DENY_UNTRUSTED
    }

    private AttachGuard() {
    }

    // ---------------------------------------------------------------- 档位

    /** 解析档位；空/非法 = {@link #DEFAULT_MODE}（block 基线）。 */
    public static Mode parseMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MODE;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "off", "0", "false", "no", "disable", "disabled", "panic" -> Mode.OFF;
            case "audit", "record" -> Mode.AUDIT;
            case "log" -> Mode.LOG;
            case "block", "1", "true", "yes", "on", "enforce" -> Mode.BLOCK;
            default -> DEFAULT_MODE;
        };
    }

    /** 当前进程档位（读系统属性；每次调用都读，panic 立即生效）。 */
    public static Mode currentMode() {
        try {
            return parseMode(System.getProperty(PROP_MODE));
        } catch (Throwable ignored) {
            return DEFAULT_MODE;
        }
    }

    /**
     * 启动时的有效档位（单点解析，Java 侧 ready 文件/native options/系统属性共用同一值）。
     *
     * <p>优先级：{@code -Dstar_sword.attachguard}（命令行 panic / StartupArgs 最高优先）
     * &gt; agent option {@code attachguard=} &gt; 主 mod 写出的
     * {@code policy.state.tsv} 的 attachguard 有效值 &gt; 默认 block。
     * 任何读取失败/非法值都经 {@link #parseMode(String)} 回落 block（绝不当成 off）。
     */
    public static Mode resolveConfiguredMode(String optionValue) {
        try {
            String prop = System.getProperty(PROP_MODE);
            if (prop != null && !prop.isBlank()) {
                return parseMode(prop);
            }
        } catch (Throwable ignored) {
            // fall through to option/policy/default
        }
        if (optionValue != null && !optionValue.isBlank()) {
            return parseMode(optionValue);
        }
        try {
            String fromPolicy = PolicyStateView.value("attachguard");
            if (fromPolicy != null && !fromPolicy.isBlank()) {
                return parseMode(fromPolicy);
            }
        } catch (Throwable ignored) {
            // fall through to default
        }
        return DEFAULT_MODE;
    }

    /** 与 {@link #resolveConfiguredMode(String)} 对应的来源名（诊断日志用）。 */
    public static String configuredSource(String optionValue) {
        try {
            String prop = System.getProperty(PROP_MODE);
            if (prop != null && !prop.isBlank()) {
                return "-D";
            }
        } catch (Throwable ignored) {
            // ignore
        }
        if (optionValue != null && !optionValue.isBlank()) {
            return "option";
        }
        try {
            String fromPolicy = PolicyStateView.value("attachguard");
            if (fromPolicy != null && !fromPolicy.isBlank()) {
                return "policy.state";
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return "default";
    }

    /**
     * Phase B 的实际档位：不再降级。{@code log}/{@code block} 由 native 如实执行；
     * 调用方仍必须先过 {@link #selfCheck} 才允许武装（见 {@code StarSwordAgent}）。
     *
     * <p>保留这个函数是为了让"请求档位 vs 实际档位"的边界继续只有一个入口；返回
     * {@code null} 时按默认 audit 处理。
     */
    public static Mode effectiveMode(Mode mode) {
        return mode == null ? DEFAULT_MODE : mode;
    }

    /** 档位名（小写；状态行用）。 */
    public static String modeName(Mode mode) {
        return (mode == null ? DEFAULT_MODE : mode).name().toLowerCase(Locale.ROOT);
    }

    // ---------------------------------------------------------------- 判据表

    /**
     * ⑩ 的"options → 结论"纯函数（<b>Phase B 判据表</b>；native 已接同一套判据）。
     *
     * <table border="1">
     *   <caption>输入 → 结论</caption>
     *   <tr><th>档位</th><th>key</th><th>结论</th></tr>
     *   <tr><td>OFF</td><td>任意</td><td>PASS_UNTRUSTED（根本不装 hook）</td></tr>
     *   <tr><td>AUDIT</td><td>任意</td><td>命中→PASS_TRUSTED，否则 PASS_UNTRUSTED（永远放行）</td></tr>
     *   <tr><td>LOG</td><td>任意</td><td>同 AUDIT（只记录，不拒绝）</td></tr>
     *   <tr><td>BLOCK</td><td>命中</td><td>PASS_TRUSTED</td></tr>
     *   <tr><td>BLOCK</td><td>缺失/为空/不匹配</td><td>DENY_UNTRUSTED</td></tr>
     * </table>
     */
    public static Verdict specDecide(Mode mode, String options, String expectedKey) {
        return specDecide(mode, options, expectedKey, false);
    }

    /**
     * 与 {@link #specDecide(Mode, String, String)} 相同，额外接受"trust.jsonl 命中"作为
     * 与 {@code sskey} 并列的豁免来源（OR 关系）。
     *
     * <p>{@code trustHit=true} 只应由 {@link #trustMatches(String, TrustAnchor)} 给出；
     * 它证明"这次加载请求的 jar 路径 + SHA-256 在运营 allowlist 里"，而不是证明调用者身份。
     * 两份 allowlist 已统一：{@code attachguard} 不再读取/维护 {@code attachguard.allow}。
     */
    public static Verdict specDecide(Mode mode, String options, String expectedKey,
                                     boolean trustHit) {
        Mode effective = mode == null ? DEFAULT_MODE : mode;
        if (effective == Mode.OFF) {
            return Verdict.PASS_UNTRUSTED;
        }
        boolean trusted = keyMatches(options, expectedKey) || trustHit;
        if (trusted) {
            return Verdict.PASS_TRUSTED;
        }
        return effective == Mode.BLOCK ? Verdict.DENY_UNTRUSTED : Verdict.PASS_UNTRUSTED;
    }

    /**
     * 从 attach options 的 JPLIS 前缀里取 agent jar 路径（没有返回 {@code null}）。
     *
     * <p>与 {@link #unwrapAgentPath(String)} 用同一套"像路径"判据；这里额外要求前缀真的是
     * 绝对路径，避免把 {@code a.jar=...} 这种普通键值当成路径。
     */
    public static String agentPathFromOptions(String options) {
        if (options == null) {
            return null;
        }
        int eq = options.indexOf('=');
        if (eq <= 0) {
            return null;
        }
        String prefix = options.substring(0, eq).trim();
        String lower = prefix.toLowerCase(Locale.ROOT);
        if (!lower.contains(".jar") && !lower.contains(".dll")) {
            return null;
        }
        if (prefix.indexOf('/') < 0 && prefix.indexOf('\\') < 0 && prefix.indexOf(':') < 0) {
            return null;
        }
        try {
            // 去掉外围引号（JPLIS 在部分启动器下会加）。
            if (prefix.length() >= 2 && prefix.charAt(0) == '"'
                    && prefix.charAt(prefix.length() - 1) == '"') {
                prefix = prefix.substring(1, prefix.length() - 1);
            }
            return Path.of(prefix).isAbsolute() ? prefix : null;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    /**
     * 路径 + SHA-256 是否命中 {@link TrustAnchor}。
     *
     * <p>路径命中但哈希不同（{@link TrustAnchor.Match#CHANGED}）不是命中；锚点文件坏/缺失
     * 也一样（全 UNKNOWN，绝不部分信任）。本方法只读，不追加条目。
     */
    public static boolean trustMatches(String options, TrustAnchor trust) {
        if (trust == null) {
            return false;
        }
        String path = agentPathFromOptions(options);
        if (path == null) {
            return false;
        }
        try {
            return trust.lookup(Path.of(path)).match() == TrustAnchor.Match.TRUSTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 带 trust 锚点的完整判定：{@code sskey} 命中 <b>或</b> trust 命中 → trusted。
     *
     * <p>Phase B 的 native 侧也按同一判据（sskey OR trust 路径）判定；两边共享同一份
     * {@code trust.jsonl} 事实源。
     */
    public static Verdict decideWithTrust(Mode mode, String options, String expectedKey,
                                          TrustAnchor trust) {
        return specDecide(mode, options, expectedKey, trustMatches(options, trust));
    }

    // ---------------------------------------------------------------- trust TSV（native 只读）

    /** TSV 的一行：{@code <sha256>\t<规范化绝对路径>}。 */
    public record TrustCacheEntry(String sha256, String path) {
    }

    /** TSV 路径命中的结果（只给日志/状态用；不改变放行决定）。 */
    public record TrustShaMismatch(String path, String expected, String actual) {
        public String describe() {
            return "path=" + path + " expected=" + expected + " actual=" + actual;
        }
    }

    /** TSV 的固定落点（{@code <root>/config/star_sword/.trust-cache.tsv}）。 */
    public static Path trustCachePath(Path root) {
        Path base = root == null ? Path.of("").toAbsolutePath() : root;
        return base.resolve("config").resolve("star_sword").resolve(".trust-cache.tsv");
    }

    /** 就绪文件的固定落点（{@code <root>/config/star_sword/.attachguard-ready}）。 */
    public static Path readyFilePath(Path root) {
        Path base = root == null ? Path.of("").toAbsolutePath() : root;
        return base.resolve("config").resolve("star_sword").resolve(".attachguard-ready");
    }

    /**
     * 写就绪文件（任务 2 的唯一握手面）。
     *
     * <p>内容固定三行：{@code ts=<epoch ms>} / {@code key=<sskey>} / {@code mode=<block|audit|...>}。
     * native 只在"ts 不早于本进程启动 + 自检通过 + mode=block"时才把它从 audit 提升为 block；
     * 文件缺失/skew/超时一律保持 audit（fail-open，不拒绝）。
     *
     * <p>写法与 trust TSV 相同：先写 {@code .tmp-<pid>} 再原子 move，native 不会读到半行。
     * 失败只返回 {@code null}（调用方记 WARN，不阻断启动）。
     */
    public static Path writeReadyFile(Path root, String key, Mode mode) {
        Path ready = readyFilePath(root);
        try {
            StringBuilder text = new StringBuilder(96);
            text.append("ts=").append(System.currentTimeMillis()).append('\n');
            if (key != null && !key.isEmpty()) {
                text.append("key=").append(key).append('\n');
            }
            text.append("mode=").append(modeName(mode == null ? DEFAULT_MODE : mode)).append('\n');
            Path parent = ready.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temp = ready.resolveSibling(ready.getFileName() + ".tmp-"
                    + ProcessHandle.current().pid());
            Files.writeString(temp, text, StandardCharsets.UTF_8);
            try {
                Files.move(temp, ready, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(temp, ready, StandardCopyOption.REPLACE_EXISTING);
            }
            return ready;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 删除就绪文件（panic/off 时用）。删除失败只返回 false；native 侧还有 ts-skew 兜底，
     * 所以"删不掉"不会把 block 悄悄打开。
     */
    public static boolean deleteReadyFile(Path root) {
        try {
            return Files.deleteIfExists(readyFilePath(root));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 把 {@link TrustAnchor} 归一化成 native 能读的紧凑 TSV（只保留 sha256 + 规范化路径）。
     *
     * <p>为什么由 Java 做：native 里不写 JSON 解析器（多一个解析面就多一类崩溃/注入面）。
     * 写失败/锚点无效/条目为空时<b>删除旧缓存</b>，返回 {@code null}；native 侧据此把 trust
     * 视为 unavailable（只剩 sskey），绝不拿上一次的旧文件继续信任。
     *
     * <p>写文件是原子的（先写 tmp 再 move），native 不会读到半截 TSV。
     */
    public static Path writeTrustCache(TrustAnchor trust, Path root) {
        Path cache = trustCachePath(root);
        try {
            if (trust == null || !trust.valid() || trust.entries().isEmpty()) {
                Files.deleteIfExists(cache);
                return null;
            }
            StringBuilder text = new StringBuilder(trust.entries().size() * 160);
            for (TrustAnchor.Entry entry : trust.entries()) {
                String normalized = TrustAnchor.pathKey(entry.path(), trust.root());
                if (normalized == null) {
                    Files.deleteIfExists(cache);
                    return null;
                }
                text.append(entry.sha256()).append('\t').append(normalized).append('\n');
            }
            Path parent = cache.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temp = cache.resolveSibling(cache.getFileName() + ".tmp-"
                    + ProcessHandle.current().pid());
            Files.writeString(temp, text, StandardCharsets.UTF_8);
            try {
                Files.move(temp, cache, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(temp, cache, StandardCopyOption.REPLACE_EXISTING);
            }
            return cache;
        } catch (Throwable ignored) {
            try {
                Files.deleteIfExists(cache);
            } catch (Throwable ignoredToo) {
                // best effort
            }
            return null;
        }
    }

    /**
     * 读 TSV（严格）：任意一行不是 {@code <64hex>\t<绝对路径>} 就当作整个缓存不可用。
     *
     * <p>与 native 的 {@code ss_attachguard_trust_load()} 同一语义：缺失/空/坏行 = 0 条。
     * native 侧只按路径匹配；SHA 列在 native 里只做格式校验，不参与判定。
     */
    public static List<TrustCacheEntry> readTrustCache(Path cache) {
        List<TrustCacheEntry> entries = new ArrayList<>();
        if (cache == null || !Files.isRegularFile(cache)) {
            return entries;
        }
        try {
            for (String rawLine : Files.readAllLines(cache, StandardCharsets.UTF_8)) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int tab = line.indexOf('\t');
                if (tab <= 0 || tab == line.length() - 1) {
                    return List.of();
                }
                String sha = line.substring(0, tab).trim().toLowerCase(Locale.ROOT);
                String path = line.substring(tab + 1).trim();
                if (!sha.matches("[0-9a-f]{64}")
                        || TrustAnchor.pathKey(path, Path.of("").toAbsolutePath()) == null) {
                    return List.of();
                }
                entries.add(new TrustCacheEntry(sha, path.replace('\\', '/')));
                if (entries.size() > TRUST_CACHE_MAX_ENTRIES) {
                    return List.of();
                }
            }
        } catch (Throwable ignored) {
            return List.of();
        }
        return entries;
    }

    /** 从 options 里取"这次加载的 jar/DLL 路径"；没有返回 {@code null}。 */
    public static String loadedArtifactPath(String options) {
        String path = agentPathFromOptions(options);
        if (path != null) {
            return path;
        }
        if (options == null) {
            return null;
        }
        String trimmed = options.trim();
        if (trimmed.isEmpty() || trimmed.indexOf('=') >= 0) {
            return null;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".jar") && !lower.endsWith(".dll")) {
            return null;
        }
        try {
            return Path.of(trimmed).isAbsolute() ? trimmed : null;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    /** 路径是否在 TSV 里（只做规范化后的相等比较；不算 SHA）。 */
    public static boolean trustCacheMatches(String options, Path cache) {
        String path = loadedArtifactPath(options);
        if (path == null) {
            return false;
        }
        String key = TrustAnchor.pathKey(path, Path.of("").toAbsolutePath());
        if (key == null) {
            return false;
        }
        for (TrustCacheEntry entry : readTrustCache(cache)) {
            if (key.equals(entry.path().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** 带 TSV 的判据：{@code sskey} 命中 <b>或</b> TSV 路径命中即 trusted。 */
    public static Verdict decideWithTrustCache(Mode mode, String options, String expectedKey,
                                               Path cache) {
        return specDecide(mode, options, expectedKey, trustCacheMatches(options, cache));
    }

    /**
     * Java 侧异步 SHA 复核（不回滚放行决定）。
     *
     * <p>native 侧只按路径匹配（hook 现场算哈希会拖慢/卡住 attach）；真正的 SHA 复核在这里
     * 异步做：读 TSV 里的每个文件 → 算 SHA → 与期望值比。不一致只返回给调用方写日志
     * {@code attachguard.trust.changed}，<b>绝不改变已经做出的放行决定</b>。
     *
     * <p>文件缺失记为 {@code actual=<missing>}；TSV 缺失/空返回空列表。
     */
    public static List<TrustShaMismatch> verifyTrustCacheSha(Path cache) {
        List<TrustShaMismatch> mismatches = new ArrayList<>();
        for (TrustCacheEntry entry : readTrustCache(cache)) {
            String actual;
            try {
                Path file = Path.of(entry.path());
                actual = Files.isRegularFile(file) ? TrustAnchor.sha256(file) : "<missing>";
            } catch (Throwable t) {
                actual = "<error:" + t.getClass().getSimpleName() + ">";
            }
            if (!entry.sha256().equalsIgnoreCase(actual)) {
                mismatches.add(new TrustShaMismatch(entry.path(), entry.sha256(), actual));
            }
        }
        return mismatches;
    }

    // ---------------------------------------------------------------- 武装前自检

    /** 自检结果；{@code reason} 是稳定的短原因（写日志/断言用）。 */
    public record SelfCheckResult(boolean ok, String reason, int vectors, List<String> failures) {
        public String describe() {
            return "ok=" + ok + " vectors=" + vectors + " reason=" + reason
                    + (failures.isEmpty() ? "" : " failed=" + String.join(",", failures));
        }
    }

    /**
     * 武装前豁免自检（Java 侧同一份向量表；native 侧用同一规则再跑一遍）。
     *
     * <p>硬规则：凡是"应当豁免"的向量没豁免 → {@code ok=false}，调用方必须<b>不武装</b>。
     * 当前能称为"应当豁免"的只有两类：配置了 sskey 时的 helper options；TSV 里的 jar 路径
     * （含运行时自身 E2/E1 条目、JPLIS 的 {@code "<路径>="} 形态与空 options 变体）。
     *
     * <p>{@code block} 档下如果两类身份都不存在，自检失败（没有任何自己能豁免 →
     * 一武装就把 reclaim 锁死）。{@code audit}/{@code log} 不拒绝，允许以
     * {@code identity=none} 通过（保留默认档的可观测能力）。
     */
    public static SelfCheckResult selfCheck(Mode mode, String expectedKey, Path cache) {
        Mode effective = mode == null ? DEFAULT_MODE : mode;
        List<String> failures = new ArrayList<>();
        int vectors = 0;
        boolean hasKey = expectedKey != null && !expectedKey.isEmpty();
        List<TrustCacheEntry> entries = readTrustCache(cache);

        if (hasKey) {
            vectors++;
            if (specDecide(Mode.BLOCK, "sskey=" + expectedKey, expectedKey)
                    != Verdict.PASS_TRUSTED) {
                failures.add("helper-sskey");
            }
            vectors++;
            if (specDecide(Mode.BLOCK, "mode=reclaim,sskey=" + expectedKey, expectedKey)
                    != Verdict.PASS_TRUSTED) {
                failures.add("helper-sskey-reclaim");
            }
        }
        int trustVectors = Math.min(entries.size(), 4);
        for (int i = 0; i < trustVectors; i++) {
            String path = entries.get(i).path();
            vectors++;
            if (specDecide(Mode.BLOCK, path + "=", "", true) != Verdict.PASS_TRUSTED
                    || !trustCacheMatches(path + "=", cache)) {
                failures.add("trust-path-empty-options[" + i + "]");
            }
            vectors++;
            if (specDecide(Mode.BLOCK, path + "=mode=reclaim", "", true)
                    != Verdict.PASS_TRUSTED
                    || !trustCacheMatches(path + "=mode=reclaim", cache)) {
                failures.add("trust-path-reclaim[" + i + "]");
            }
        }

        // 负向向量：不能出现"碰到就信"的前缀/包含匹配，也不能把空 options 当自己人。
        vectors++;
        if (trustCacheMatches("C:/not-ours/foreign-agent.jar=", cache)) {
            failures.add("foreign-path-false-positive");
        }
        vectors++;
        if (specDecide(Mode.BLOCK, "", expectedKey, trustCacheMatches("", cache))
                != Verdict.DENY_UNTRUSTED) {
            failures.add("empty-options-not-denied-in-block");
        }

        if (effective == Mode.BLOCK && !hasKey && entries.isEmpty()) {
            failures.add("no-trusted-identity");
        }

        if (!failures.isEmpty()) {
            return new SelfCheckResult(false, failures.get(0), vectors, List.copyOf(failures));
        }
        String reason = hasKey ? (entries.isEmpty() ? "identity=sskey" : "identity=sskey+trust")
                : (entries.isEmpty() ? "identity=none" : "identity=trust");
        return new SelfCheckResult(true, reason, vectors, List.of());
    }

    // ---------------------------------------------------------------- 把信任事实接进 native options

    /**
     * 往 native options 里追加/替换一个 key（同一 key 只保留一个；大小写不敏感）。
     *
     * <p>agent options 本身是逗号分隔，所以这里只处理<b>单个</b> {@code key=value}；
     * 值里不能有逗号（Windows 临时路径/配置路径满足）。
     */
    public static String withNativeOption(String options, String key, String value) {
        StringBuilder out = new StringBuilder();
        if (options != null && !options.isBlank()) {
            for (String segment : options.split("[,;]")) {
                String trimmed = segment.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                String name = (eq < 0 ? trimmed : trimmed.substring(0, eq)).trim();
                if (name.equalsIgnoreCase(key)) {
                    continue;
                }
                if (out.length() > 0) {
                    out.append(',');
                }
                out.append(trimmed);
            }
        }
        if (value != null && !value.isBlank()) {
            if (out.length() > 0) {
                out.append(',');
            }
            out.append(key).append('=').append(value.trim());
        }
        return out.toString();
    }

    /**
     * 把 trust TSV / 状态文件 / sskey 文件 / 档位接进 native options（Phase B 的唯一接线点）。
     *
     * <p>顺序固定：先保留运行者已有 options，再覆盖我们这四项。native 端只认
     * {@code attachguard.trust=}、{@code attachguardstatus=}、{@code sskeyfile=}、
     * {@code attachguard=}；不在这里塞别的。
     */
    public static String nativeOptionsWithTrust(String options, Mode mode, Path cache,
                                                Path keyFile, Path statusFile) {
        return nativeOptionsWithTrust(options, mode, cache, keyFile, statusFile, null);
    }

    /**
     * 完整接线：在 {@link #nativeOptionsWithTrust(String, Mode, Path, Path, Path)} 之上再发布
     * 就绪文件路径（{@code attachguardready=}）。启动期 {@code -agentpath} 读不到这个选项时，
     * native 会回落到 {@link #READY_FILE_RELATIVE}，所以两条路径都能用。
     */
    public static String nativeOptionsWithTrust(String options, Mode mode, Path cache,
                                                Path keyFile, Path statusFile, Path readyFile) {
        String out = options == null ? "" : options;
        if (cache != null) {
            out = withNativeOption(out, "attachguard.trust", cache.toAbsolutePath().toString());
        }
        if (statusFile != null) {
            out = withNativeOption(out, "attachguardstatus", statusFile.toAbsolutePath().toString());
        }
        if (keyFile != null) {
            out = withNativeOption(out, "sskeyfile", keyFile.toAbsolutePath().toString());
        }
        if (readyFile != null) {
            out = withNativeOption(out, "attachguardready", readyFile.toAbsolutePath().toString());
        }
        out = withNativeOption(out, "attachguard", modeName(mode));
        return out;
    }

    // ---------------------------------------------------------------- sskey 解析/比对

    /**
     * 剥掉 JPLIS 给 {@code Agent_OnAttach} 加的 {@code "<agent jar 路径>="} 前缀。
     *
     * <p>实测：Java agent jar 的 attach 走 {@code instrument.dll!Agent_OnAttach}，收到的
     * options 是 {@code "C:/.../x.jar=<用户 options>"}，不是裸 options；native 库的
     * {@code Agent_OnAttach} 收裸 options。不剥这一层，{@code sskey} 永远藏在"值"里找不到。
     * 只有"第一个 {@code =} 之前像路径（含 .jar/.dll 且有分隔符）"才剥，避免误伤普通键值。
     */
    public static String unwrapAgentPath(String options) {
        if (options == null) {
            return null;
        }
        int eq = options.indexOf('=');
        if (eq < 0) {
            return options;
        }
        String prefix = options.substring(0, eq).toLowerCase(Locale.ROOT);
        if (!prefix.contains(".jar") && !prefix.contains(".dll")) {
            return options;
        }
        if (prefix.indexOf('/') < 0 && prefix.indexOf('\\') < 0 && prefix.indexOf(':') < 0) {
            return options;
        }
        return options.substring(eq + 1);
    }

    /**
     * 从 attach options 里取 {@code sskey=} 的值；没有返回 {@code null}。
     *
     * <p>语义与 native 侧一致（{@code ss_hook.c} 的 {@code ss_attachguard_extract_sskey}）：
     * <ul>
     *   <li>先剥掉 JPLIS 的 {@code "<jar 路径>="} 前缀（见 {@link #unwrapAgentPath}）；</li>
     *   <li>段分隔符是 {@code ,} 或 {@code ;}；key 名大小写不敏感、允许 {@code ss_} 前缀；</li>
     *   <li>值两侧空白去掉、成对双引号去掉；<b>值本身大小写敏感</b>；</li>
     *   <li>{@code options == null} 或空串 → {@code null}（空 options 永远不是"自己人"）。</li>
     * </ul>
     */
    public static String extractSskey(String options) {
        String unwrapped = unwrapAgentPath(options);
        if (unwrapped == null) {
            return null;
        }
        int i = 0;
        int length = unwrapped.length();
        while (i <= length) {
            int end = i;
            while (end < length && unwrapped.charAt(end) != ',' && unwrapped.charAt(end) != ';') {
                end++;
            }
            String segment = unwrapped.substring(i, end);
            int eq = segment.indexOf('=');
            if (eq >= 0) {
                String rawKey = segment.substring(0, eq).trim();
                if (rawKey.length() >= 3
                        && rawKey.charAt(0) == 's' && rawKey.charAt(1) == 's'
                        && rawKey.charAt(2) == '_') {
                    rawKey = rawKey.substring(3);
                }
                if (rawKey.equalsIgnoreCase(SSKEY_NAME)) {
                    String value = segment.substring(eq + 1).trim();
                    if (value.length() >= 2 && value.charAt(0) == '"'
                            && value.charAt(value.length() - 1) == '"') {
                        value = value.substring(1, value.length() - 1);
                    }
                    return value;
                }
            }
            if (end >= length) {
                break;
            }
            i = end + 1;
        }
        return null;
    }

    /**
     * options 是否带了我方 key。
     *
     * <p><b>expectedKey 为空 = 永远 false</b>：没有配凭据就没人是我方，绝不回落到
     * "空 options 放行"（echoes 的 bug）。presented 超长（> {@value #KEY_MAX_LEN}）同样不匹配。
     */
    public static boolean keyMatches(String options, String expectedKey) {
        if (expectedKey == null || expectedKey.isEmpty()) {
            return false;
        }
        String presented = extractSskey(options);
        if (presented == null || presented.isEmpty() || presented.length() > KEY_MAX_LEN) {
            return false;
        }
        return presented.equals(expectedKey);
    }

    /** 把 {@code sskey=} 追加进 options（已有则替换）；key 为空时原样返回。 */
    public static String appendSskey(String options, String key) {
        if (key == null || key.isEmpty()) {
            return options == null ? "" : options;
        }
        StringBuilder sb = new StringBuilder();
        if (options != null && !options.isBlank()) {
            for (String segment : options.split("[,;]")) {
                if (segment.isBlank()) {
                    continue;
                }
                int eq = segment.indexOf('=');
                String rawKey = (eq >= 0 ? segment.substring(0, eq) : "").trim();
                if (rawKey.equalsIgnoreCase(SSKEY_NAME) || rawKey.equalsIgnoreCase("ss_" + SSKEY_NAME)) {
                    continue; // 丢掉旧的，避免出现两个 sskey
                }
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(segment.trim());
            }
        }
        if (sb.length() > 0) {
            sb.append(',');
        }
        return sb.append(SSKEY_NAME).append('=').append(key).toString();
    }

    // ---------------------------------------------------------------- 凭据文件

    /** 生成一把 32 个 hex 字符的 per-boot 随机 key。 */
    public static String newKey() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    /**
     * 把 key 写进"仅本用户可读"的文件（先建目录，再收紧权限）。
     *
     * <p>Windows 上没有 POSIX 权限位：先用 {@link Files#createFile} 建空文件，再
     * {@code setReadable(false,false)+setReadable(true,true)} + {@code setWritable(false,false)}
     * + {@code setWritable(true,true)}（best-effort；失败只记日志，不影响主流程）。
     * POSIX 平台尽量设 0600。
     *
     * @return 写成功的文件路径；失败返回 {@code null}
     */
    public static Path writeKeyFile(Path dir, String key) {
        if (dir == null || key == null || key.isEmpty()) {
            return null;
        }
        try {
            Files.createDirectories(dir);
            Path file = dir.resolve("sskey.txt");
            Files.writeString(file, key, StandardCharsets.UTF_8);
            try {
                Set<PosixFilePermission> perms = Set.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE);
                Files.setPosixFilePermissions(file, perms);
            } catch (Throwable ignored) {
                // Windows：用 java.io.File 权限 API 尽力收紧
            }
            java.io.File f = file.toFile();
            boolean ok = f.setReadable(false, false) & f.setReadable(true, true)
                    & f.setWritable(false, false) & f.setWritable(true, true);
            if (!ok) {
                // 只影响"其它用户能不能读"，不影响功能
                return file;
            }
            return file;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 从文件读 key（第一行、去行尾空白）；失败返回 {@code null}。 */
    public static String readKeyFile(Path file) {
        if (file == null) {
            return null;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            int lineEnd = text.indexOf('\n');
            String line = (lineEnd >= 0 ? text.substring(0, lineEnd) : text).trim();
            return line.isEmpty() ? null : line;
        } catch (IOException | RuntimeException t) {
            return null;
        }
    }

    // ---------------------------------------------------------------- 状态行

    /**
     * native 状态文件路径：显式属性 > 从 {@code star_sword.native.options} 的 {@code log=}
     * 推导（native 默认写在日志同目录的 {@code attachguard.status}）。
     */
    public static Path statusFile() {
        String explicit = System.getProperty(PROP_STATUS_FILE);
        if (explicit != null && !explicit.isBlank()) {
            return Path.of(explicit.trim());
        }
        String nativeOptions = System.getProperty(PROP_NATIVE_OPTIONS);
        if (nativeOptions == null || nativeOptions.isBlank()) {
            // 启动期 -agentpath 的 native options 在命令行里，不在系统属性里；native 的
            // 默认状态文件是"与日志同目录"的 attachguard.status（工作目录/logs）。
            // 这里回落到这个默认落点，状态行才不会把"已武装"误报成"未知"。
            Path fallback = Path.of(System.getProperty("user.dir", "."))
                    .resolve("logs").resolve("attachguard.status").toAbsolutePath();
            return Files.isRegularFile(fallback) ? fallback : null;
        }
        for (String segment : nativeOptions.split("[,;]")) {
            String trimmed = segment.trim();
            if (!trimmed.regionMatches(true, 0, "log=", 0, 4)) {
                continue;
            }
            String logPath = trimmed.substring(4).trim();
            int slash = Math.max(logPath.lastIndexOf('/'), logPath.lastIndexOf('\\'));
            if (slash < 0) {
                continue;
            }
            return Path.of(logPath.substring(0, slash + 1) + "attachguard.status");
        }
        return null;
    }

    /**
     * 一行状态（{@code /starsword agent status} 用）。
     *
     * <p>读 native 写的状态文件；读不到时诚实地说"未知"，**绝不假装已武装**。
     *
     * <p>三种可辨识的形态（任务 2 的验收点）：
     * <ul>
     *   <li>{@code block armed (native mode=block ...)}：运行期/启动期都已提升为 block；</li>
     *   <li>{@code block requested -> audit degraded(ready-timeout)}：请求 block，但就绪文件
     *       缺失/skew/超时，native 保持 audit（fail-open，不拒绝），原因原样显示；</li>
     *   <li>{@code block unavailable(selfcheck-fail:...)}：自检失败、不武装。</li>
     * </ul>
     */
    public static String describeStatus() {
        Mode mode = currentMode();
        String head = modeName(mode);
        if (mode == Mode.OFF) {
            return head + "（panic：不装 hook）; " + COVERAGE;
        }
        Path file = statusFile();
        if (file == null || !Files.isRegularFile(file)) {
            return head + "（native 状态未知：未加载 native 或未传 attachguardstatus）; "
                    + COVERAGE;
        }
        try {
            String line = Files.readString(file, StandardCharsets.UTF_8).trim();
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("mode=(\\w+)\\s+(?:request=\\w+\\s+)?armed=(\\d+)\\s+reason=(\\S+)")
                    .matcher(line);
            if (matcher.find()) {
                boolean armed = "1".equals(matcher.group(2));
                String nativeMode = matcher.group(1);
                String reason = matcher.group(3);
                if (!armed) {
                    return head + " unavailable(" + reason + "); " + COVERAGE;
                }
                if ("block".equals(nativeMode) && head.equals(nativeMode)) {
                    return head + " armed (native mode=" + nativeMode
                            + " target=Agent_OnAttach); " + COVERAGE;
                }
                // 请求 block、native 仍是 audit：把"降级原因"原样顶到用户面前。
                // （即使 Java 侧属性后来被运行期 agent 覆盖成 audit，也以 native 的
                //   request=block 为准，否则会把"降级"误报成"audit 正常"。）
                if ("block".equals(nativeMode) || reason.startsWith("degraded")) {
                    return "block requested -> " + nativeMode + " " + reason + "; " + COVERAGE;
                }
                if (head.equals(nativeMode)) {
                    return head + " armed (native mode=" + nativeMode
                            + " target=Agent_OnAttach); " + COVERAGE;
                }
                return head + "（native mode=" + nativeMode + " reason=" + reason + "）; "
                        + COVERAGE;
            }
            return head + "（状态文件格式未识别：" + line + "）; " + COVERAGE;
        } catch (Throwable t) {
            return head + "（状态文件读失败：" + t.getClass().getSimpleName() + "）; "
                    + COVERAGE;
        }
    }
}
