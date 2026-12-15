package cn.autoforged.star_sword_mod_1785589476.dispatch;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.pluginguard.PluginGuardBatch;
import cn.autoforged.star_sword_mod_1785589476.pluginguard.PluginGuardScanner;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyBootstrap;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * {@code /starsword dispatch pluginguard} 的纯逻辑层（闸门 + jar 解析 + 批量下发）。
 *
 * <h2>闸门</h2>
 * <p>{@link PluginGuardBatch.Mode#NEUTRALIZE} 必须同时满足：
 * <ol>
 *   <li>策略 {@code pluginguard} 的值是 {@code neutralize}；</li>
 *   <li>策略 {@code pluginguardTargets} 非空，且目标 jar 的 SHA-256 命中其中一项；</li>
 *   <li>命令行带 {@code --confirm}。</li>
 * </ol>
 * 任一不满足都只打印 {@code refuse reason=...}，<b>绝不写字节</b>。
 * 默认档 {@code report} 下即使带 {@code --confirm} 也只跑报告计划。
 *
 * <h2>真实处置路径</h2>
 * <p>本类不调用 {@code redefine}、不修改 jar：{@link PluginGuardBatch} 只在内存里生成
 * 改写后的字节；真正写回由既有的 native 命令通道
 * （{@link NativeCmdClient#submit(String, String...)} + {@code hollow}）执行。
 * 一次最多 {@value NativeCmdClient#MAX_CLASSES} 个类，超出自动分批并逐批打印 seq。
 *
 * <p>闸门、模式归一化、jar 路径解析都是静态纯函数，可离线测试。
 */
public final class PluginGuardDispatch {

    /** 覆盖 mods 目录的系统属性（依赖检查与 SHA 定位用）。 */
    public static final String PROP_MODS_DIR = "star_sword.mods.dir";

    /** 无配置时尝试的 mods 目录（按顺序取第一个存在的）。 */
    private static final List<Path> DEFAULT_MODS_DIRS = List.of(
            Paths.get("run", "mods"),
            Paths.get("mods"));

    private PluginGuardDispatch() {
    }

    /** 一次闸门判定。{@code allowed} 仅表示“可以 neutralize”。 */
    public record Gate(boolean allowed, String reason, PluginGuardBatch.Mode mode) {
        public boolean reportOnly() {
            return mode == PluginGuardBatch.Mode.REPORT;
        }
    }

    /** 归一化策略档位：空白/非法一律 {@code report}（默认姿态）。 */
    public static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "report";
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "off" -> "off";
            case "neutralize" -> "neutralize";
            default -> "report";
        };
    }

    /** 归一化后的档位 → {@link PluginGuardBatch.Mode}。 */
    public static PluginGuardBatch.Mode modeOf(String raw) {
        return switch (normalizeMode(raw)) {
            case "off" -> PluginGuardBatch.Mode.OFF;
            case "neutralize" -> PluginGuardBatch.Mode.NEUTRALIZE;
            default -> PluginGuardBatch.Mode.REPORT;
        };
    }

    /** {@code off} 不扫描；其它档位需要扫描/计划。 */
    public static boolean shouldScan(String raw) {
        return modeOf(raw) != PluginGuardBatch.Mode.OFF;
    }

    /**
     * 4-7：neutralize 但策略没有点名任何目标时，必须显式告警并回落 report（只出计划、不写字节）。
     * 纯函数，供 run 与离线测试共用同一判据。
     */
    public static boolean fallbackFromNeutralizeEmpty(String rawMode, List<String> targets) {
        return "neutralize".equals(normalizeMode(rawMode))
                && (targets == null || targets.isEmpty());
    }

    /** 生效档位：neutralize + targets=[] 时回落 report。 */
    public static String effectiveMode(String rawMode, List<String> targets) {
        return fallbackFromNeutralizeEmpty(rawMode, targets) ? "report" : normalizeMode(rawMode);
    }

    /**
     * 闸门判定（纯函数）。
     *
     * @param policyValue 策略 {@code pluginguard} 原值（空白 = report）
     * @param targets     {@code pluginguardTargets}
     * @param jarSha      目标 jar 的实际 SHA-256（可为空）
     * @param confirm     命令行是否带 {@code --confirm}
     */
    public static Gate gate(String policyValue, List<String> targets, String jarSha,
                            boolean confirm) {
        PluginGuardBatch.Mode mode = modeOf(policyValue);
        if (mode == PluginGuardBatch.Mode.OFF) {
            return new Gate(false, "mode-off", mode);
        }
        if (mode == PluginGuardBatch.Mode.REPORT) {
            return new Gate(false, "report-only", mode);
        }
        if (targets == null || targets.isEmpty()) {
            return new Gate(false, "no-policy-targets", mode);
        }
        if (jarSha == null || jarSha.isBlank()
                || !matchesTarget(jarSha, targets)) {
            return new Gate(false, "sha-mismatch", mode);
        }
        if (!confirm) {
            return new Gate(false, "no-confirm", mode);
        }
        return new Gate(true, "ok", mode);
    }

    /** 策略里的 pluginguard 档位；策略未就绪/读失败回落 report。 */
    public static String readPolicyMode() {
        try {
            PolicyRuntime runtime = PolicyBootstrap.get();
            if (runtime != null) {
                PolicyRuntime.Snapshot snapshot = runtime.snapshot();
                if (snapshot != null) {
                    return normalizeMode(snapshot.value("pluginguard"));
                }
            }
        } catch (Throwable ignored) {
            // 策略未启动不是错误：按默认 report 处理
        }
        return "report";
    }

    /** 策略里的 pluginguardTargets；读不到返回空表。 */
    public static List<String> readPolicyTargets() {
        try {
            PolicyRuntime runtime = PolicyBootstrap.get();
            if (runtime != null) {
                PolicyRuntime.Snapshot snapshot = runtime.snapshot();
                if (snapshot != null && snapshot.document() != null) {
                    List<String> out = new ArrayList<>();
                    for (String target : snapshot.document().pluginguardTargets) {
                        if (target != null && !target.isBlank()) {
                            out.add(target.strip());
                        }
                    }
                    return List.copyOf(out);
                }
            }
        } catch (Throwable ignored) {
            // 回退空表：neutralize 会被闸门拒绝
        }
        return List.of();
    }

    // ===================== jar 路径 / SHA =====================

    /**
     * 解析 {@code <jar-sha|jar-path>}：
     * <ul>
     *   <li>先按字面路径解析（绝对/相对当前目录）；</li>
     *   <li>再按 {@code modsDir/<path>} 解析；</li>
     *   <li>最后按 SHA（≥8 位十六进制前缀）扫描 modsDir 下的 jar。</li>
     * </ul>
     *
     * @return 绝对规范化路径；找不到返回 {@code null}
     */
    public static Path resolveJar(String spec, Path modsDir) {
        if (spec == null || spec.isBlank()) {
            return null;
        }
        String needle = spec.strip();
        try {
            Path direct = Path.of(needle);
            if (Files.isRegularFile(direct)) {
                return direct.toAbsolutePath().normalize();
            }
            if (modsDir != null) {
                Path relative = modsDir.resolve(needle);
                if (Files.isRegularFile(relative)) {
                    return relative.toAbsolutePath().normalize();
                }
            }
        } catch (RuntimeException ignored) {
            // 非法路径继续按 SHA 尝试
        }
        if (!looksLikeSha(needle) || modsDir == null || !Files.isDirectory(modsDir)) {
            return null;
        }
        try (var stream = Files.list(modsDir)) {
            List<Path> jars = new ArrayList<>();
            stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString()
                            .toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .sorted()
                    .forEach(jars::add);
            for (Path jar : jars) {
                String sha = sha256(jar);
                if (matchesTarget(sha, List.of(needle))) {
                    return jar.toAbsolutePath().normalize();
                }
            }
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
        return null;
    }

    /** 目标 jar 所在 mods 目录（属性 → run/mods → mods → jar 父目录）。 */
    public static Path modsDir(Path jar) {
        String raw = null;
        try {
            raw = System.getProperty(PROP_MODS_DIR);
        } catch (SecurityException ignored) {
            // 回落默认
        }
        if (raw != null && !raw.isBlank()) {
            try {
                return Paths.get(raw.strip());
            } catch (RuntimeException ignored) {
                // 非法属性回落默认
            }
        }
        for (Path candidate : DEFAULT_MODS_DIRS) {
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        Path parent = jar == null ? null : jar.toAbsolutePath().getParent();
        return parent != null ? parent : Paths.get("mods");
    }

    /** 文件 SHA-256（64 位小写 hex）；读失败返回空串。 */
    public static String sha256(Path jar) {
        if (jar == null) {
            return "";
        }
        try {
            return PluginGuardScanner.sha256(Files.readAllBytes(jar));
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }

    /** 64 位/≥8 位十六进制前缀判断（与 dispatch 的 SHA 口径一致）。 */
    public static boolean looksLikeSha(String value) {
        if (value == null || value.length() < 8 || value.length() > 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    /**
     * SHA-256 目标匹配：完整 64 位或 ≥8 位前缀（大小写不敏感）。
     *
     * <p>本方法刻意不调用 {@link PluginGuardBatch#matchesTarget}：后者所在类会加载 ASM，
     * 而闸门必须能在纯 JDK 离线测试进程里独立运行。
     */
    public static boolean matchesTarget(String sha256, List<String> targets) {
        if (sha256 == null || targets == null) {
            return false;
        }
        String actual = sha256.toLowerCase(Locale.ROOT);
        for (String raw : targets) {
            if (raw == null) {
                continue;
            }
            String target = raw.strip().toLowerCase(Locale.ROOT);
            if (target.length() < 8) {
                continue;
            }
            if (actual.startsWith(target)) {
                return true;
            }
        }
        return false;
    }

    // ===================== 命令执行 =====================

    /**
     * 执行 {@code dispatch pluginguard}。
     *
     * @param out     聊天栏/日志输出接收器
     * @param rawArgs 命令参数（不含 {@code pluginguard}）
     * @return 1 = 已出计划/已下发；0 = 拒绝或失败
     */
    public static int run(Consumer<String> out, String rawArgs) {
        if (out == null) {
            out = ignored -> {
            };
        }
        String mode = readPolicyMode();
        List<String> targets = readPolicyTargets();
        // 4-7：neutralize 但策略没有点名任何目标时，显式告警并回落到 report（只出计划、不写字节），
        // 不能静默按 neutralize 继续，也不能把空 targets 当成"已配置"。
        if (fallbackFromNeutralizeEmpty(mode, targets)) {
            String warning = "pluginguard.batch warn reason=no-policy-targets"
                    + " requested=neutralize action=fallback-report（未写字节）";
            out.accept(warning);
            log(warning);
            mode = effectiveMode(mode, targets);
        }
        Args args = Args.parse(rawArgs);
        if (args.error != null) {
            out.accept("pluginguard.batch refuse reason=" + args.error);
            log("refuse reason=" + args.error);
            return 0;
        }
        out.accept("pluginguard.batch plan mode=" + mode + " targets=" + targets.size()
                + " target=" + args.target + " confirm=" + (args.confirm ? 1 : 0)
                + " force=" + (args.force ? 1 : 0)
                + " keepClinit=" + (args.keepClinit ? 1 : 0));
        log("plan mode=" + mode + " targets=" + targets.size()
                + " target=" + args.target + " confirm=" + (args.confirm ? 1 : 0));

        if (!shouldScan(mode)) {
            out.accept("pluginguard.batch state=off mode=off（不扫描、不写字节）");
            log("state=off");
            return 1;
        }

        Path jar = resolveJar(args.target, modsDir(null));
        if (jar == null) {
            out.accept("pluginguard.batch refuse reason=missing-jar target=" + args.target);
            log("refuse reason=missing-jar target=" + args.target);
            return 0;
        }
        String sha = sha256(jar);
        if (sha.isEmpty()) {
            out.accept("pluginguard.batch refuse reason=read-failed jar=" + jar);
            log("refuse reason=read-failed jar=" + jar);
            return 0;
        }
        out.accept("pluginguard.batch jar=" + jar + " sha256=" + sha);

        Gate gate = gate(mode, targets, sha, args.confirm);
        if (mode.equals("neutralize") && !gate.allowed()) {
            out.accept("pluginguard.batch refuse reason=" + gate.reason()
                    + " mode=neutralize sha=" + sha + " targets=" + targets.size()
                    + " confirm=" + (args.confirm ? 1 : 0));
            log("refuse reason=" + gate.reason() + " sha=" + sha
                    + " targets=" + targets.size());
            return 0;
        }

        List<String> batchTargets;
        if (gate.mode() == PluginGuardBatch.Mode.REPORT) {
            // report 档只出计划：策略没点名/点名的不是这个 jar 时，用实际 SHA 兜底，
            // 让扫描仍能给出候选清单（report 不写字节，兜底是安全的）。
            if (targets.isEmpty() || !matchesTarget(sha, targets)) {
                batchTargets = List.of(sha);
                out.accept("pluginguard.batch report-only reason="
                        + (targets.isEmpty() ? "no-policy-targets" : "not-targeted")
                        + " actual=" + sha + "（只计划，不写字节）");
            } else {
                batchTargets = targets;
            }
        } else {
            batchTargets = targets;
        }

        PluginGuardBatch.BatchResult result;
        try {
            result = PluginGuardBatch.runInDir(jar, modsDir(jar), batchTargets,
                    args.keepClinit, gate.mode(), args.force);
        } catch (Throwable failure) {
            out.accept("pluginguard.batch refuse reason=batch-error detail="
                    + failure.getClass().getSimpleName()
                    + (failure.getMessage() == null ? "" : ":" + failure.getMessage()));
            log("refuse reason=batch-error error=" + failure);
            return 0;
        }

        String summary = "pluginguard.batch state=" + result.state().wire()
                + " jar=" + jar.getFileName()
                + " classes=" + result.count(PluginGuardBatch.COUNT_CLASSES)
                + " plugin=" + result.count(PluginGuardBatch.COUNT_PLUGIN)
                + " eligible=" + result.count(PluginGuardBatch.COUNT_ELIGIBLE)
                + " patched=" + result.count(PluginGuardBatch.COUNT_PATCHED)
                + " planned=" + result.count(PluginGuardBatch.COUNT_PLANNED)
                + " skipped=" + result.count(PluginGuardBatch.COUNT_SKIPPED)
                + " failed=" + result.count(PluginGuardBatch.COUNT_FAILED)
                + " reasons=" + String.join(";", result.reasons());
        out.accept(summary);
        log(summary);

        for (String line : result.logLines()) {
            // finish() 的 summary 已经单独打印；候选行/拒绝行照常逐条展示。
            if (line.startsWith("pluginguard.batch state=")) {
                continue;
            }
            out.accept(line);
            log(line);
        }
        for (PluginGuardBatch.ClassPatch patch : result.perClass()) {
            String line = "pluginguard.patch class=" + binaryName(patch.className())
                    + " action=" + patch.action()
                    + " methods=" + patch.methods()
                    + " clinitCleared=" + (patch.clinitCleared() ? 1 : 0)
                    + " reason=" + patch.reason();
            out.accept(line);
            log(line);
        }

        if (gate.mode() != PluginGuardBatch.Mode.NEUTRALIZE) {
            out.accept("pluginguard.batch report-only 未写任何字节（mode=" + mode + "）");
            log("report-only mode=" + mode);
            return 1;
        }

        List<String> candidates = new ArrayList<>();
        for (PluginGuardBatch.ClassPatch patch : result.perClass()) {
            if ("patched".equals(patch.action()) && !patch.className().isBlank()) {
                candidates.add(binaryName(patch.className()));
            }
        }
        if (candidates.isEmpty()) {
            out.accept("pluginguard.batch neutralize 无候选类（未下发 native 命令）");
            log("neutralize no-candidates");
            return 0;
        }

        int max = NativeCmdClient.MAX_CLASSES;
        int batches = (candidates.size() + max - 1) / max;
        if (batches > 1) {
            out.accept("pluginguard.native 候选 " + candidates.size()
                    + " 类超过单批上限 " + max + "，分 " + batches + " 批下发");
            log("native batched classes=" + candidates.size() + " batches=" + batches);
        }
        boolean submittedAny = false;
        for (int batch = 0; batch < batches; batch++) {
            int from = batch * max;
            int to = Math.min(candidates.size(), from + max);
            String joined = String.join(",", candidates.subList(from, to));
            String invalid = NativeCmdClient.validate("hollow", joined);
            if (!invalid.isEmpty()) {
                out.accept("pluginguard.native reject batch=" + (batch + 1) + "/" + batches
                        + " reason=" + invalid);
                log("native reject batch=" + (batch + 1) + " reason=" + invalid);
                continue;
            }
            long seq = NativeCmdClient.submit("hollow", joined);
            if (seq <= 0L) {
                out.accept("pluginguard.native 下发失败 batch=" + (batch + 1) + "/" + batches
                        + "（查看 nativecmd.submit.fail）");
                log("native submit.fail batch=" + (batch + 1));
                continue;
            }
            submittedAny = true;
            out.accept("pluginguard.native seq=" + seq
                    + " batch=" + (batch + 1) + "/" + batches
                    + " classes=" + (to - from)
                    + " dir=" + NativeCmdClient.dir());
            log("native seq=" + seq + " batch=" + (batch + 1) + "/" + batches
                    + " classes=" + (to - from));
        }
        return submittedAny ? 1 : 0;
    }

    /** 内部名（{@code a/b/C}）→ 二进制名（{@code a.b.C}）。 */
    public static String binaryName(String internalName) {
        return internalName == null ? "" : internalName.replace('/', '.');
    }

    private static void log(String line) {
        try {
            String message = line != null && line.startsWith("pluginguard.")
                    ? line : "pluginguard.batch " + line;
            ModLog.log(ModLog.AGENT, message);
        } catch (Throwable ignored) {
            // 离线/早期启动没有日志后端不是错误
        }
    }

    /** 极简参数解析：一个目标 + 三个布尔开关。 */
    private static final class Args {
        String target;
        boolean confirm;
        boolean force;
        boolean keepClinit;
        String error;

        static Args parse(String raw) {
            Args out = new Args();
            if (raw == null || raw.isBlank()) {
                out.error = "missing-target";
                return out;
            }
            Set<String> seen = new LinkedHashSet<>();
            for (String token : raw.strip().split("\\s+")) {
                if (token.isBlank()) {
                    continue;
                }
                switch (token) {
                    case "--confirm" -> out.confirm = true;
                    case "--force" -> out.force = true;
                    case "--keep-clinit" -> out.keepClinit = true;
                    default -> {
                        if (token.startsWith("--")) {
                            out.error = "unknown-arg:" + token;
                            return out;
                        }
                        if (out.target != null) {
                            out.error = "extra-arg:" + token;
                            return out;
                        }
                        if (!seen.add(token)) {
                            out.error = "duplicate-target";
                            return out;
                        }
                        out.target = token;
                    }
                }
            }
            if (out.target == null) {
                out.error = "missing-target";
            }
            return out;
        }
    }
}
