package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.File;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * S3′ 的<b>执行层</b>：候选枚举 → 可逆隔离（补丁 {@code transform} → 缓存基线 → 有界窗口
 * → 还原）→ 生效复测 → 限次/退避/抖动 → panic → 指标。
 *
 * <h2>动作边界（硬约束）</h2>
 * <ul>
 *   <li>只处理 {@code UNKNOWN} 来源（平台/我方/trust 一律不碰）；</li>
 *   <li>只把目标类 {@code transform} 的方法体改成 {@code return null}，必须过
 *       {@link ClassStructure}（由 {@link S3QuarantinePatch} 保证）；</li>
 *   <li>改前必须有基线（{@link S3Baseline}：整类字节 + applydump 逐字节校验），
 *       没有就记 {@code s3.patch.noBaseline} 并放弃；</li>
 *   <li>只在<b>我们自己的 watchdog 线程</b>里执行（{@link #tick} 不会在 transformer
 *       回调中调用）；</li>
 *   <li>窗口到期 / 攻击停止 / panic → {@code redefineClasses} 还原原字节；还原失败进退避，
 *       <b>不反复重试</b>。</li>
 * </ul>
 *
 * <p>本类不删除/替换任何人的 transformer 实例，不改全局 JVMTI 表，不碰对方字段/线程，
 * 不执行 shell（{@code s3.escalate=command} 只运行运行者显式声明的外部命令）。
 */
public final class S3Quarantine {

    public static final String PROP_MODE = "star_sword.s3";
    public static final String PROP_ESCALATE = "star_sword.s3.escalate";
    public static final String PROP_STATE = "star_sword.s3.state";
    public static final String PROP_SUMMARY = "star_sword.s3.summary";

    /** 一个已隔离实例的完整状态（含还原所需基线）。 */
    private static final class ActivePatch {
        final String key;
        final String className;
        final String source;
        final Class<?> type;
        final byte[] baselineBytes;
        final byte[] patchedBytes;
        final String baselineSha12;
        final long startedAtMs;
        final boolean l0Triggered;
        final boolean tamperTriggered;
        int probes;
        boolean effectiveReported;
        int replacedSeen;
        int restoreFailures;
        long restoreNotBeforeMs;

        ActivePatch(String key, String className, String source, Class<?> type,
                    byte[] baselineBytes, byte[] patchedBytes, String baselineSha12,
                    long startedAtMs, boolean l0Triggered, boolean tamperTriggered) {
            this.key = key;
            this.className = className;
            this.source = source;
            this.type = type;
            this.baselineBytes = baselineBytes;
            this.patchedBytes = patchedBytes;
            this.baselineSha12 = baselineSha12;
            this.startedAtMs = startedAtMs;
            this.l0Triggered = l0Triggered;
            this.tamperTriggered = tamperTriggered;
        }
    }

    /** 一次 tick 的结果：是否需要执行层顺带 re-apply 我方注入。 */
    public record TickResult(boolean changed, boolean reapplyTargets, String action) {
        static TickResult none() {
            return new TickResult(false, false, "");
        }
    }

    private final Instrumentation instrumentation;
    private final TrustAnchor trust;
    private final S3QuarantinePolicy policy;
    private final boolean available;
    private final String unavailableReason;
    private final String escalateCommand;
    private final boolean modeRequestedEnforce;
    private final Map<String, ActivePatch> active = new LinkedHashMap<>();
    private final Map<String, Long> lastInventoryAt = new HashMap<>();
    /**
     * 检查点差分（设计 §6.5 硬条件 1）：构造时（攻击之前）已存在的 transformer 类不可能是
     * "运行期附加的攻击源"，一律不隔离。键是 {@code source#class}；拿不到检查点时保持空集合，
     * 但此时会额外要求"来源不在启动期磁盘清单里"，避免把既有第三方 transformer 当攻击源。
     */
    private final Set<String> checkpointKeys = new java.util.LinkedHashSet<>();
    private boolean checkpointReady;
    private String checkpointError = "";

    private TransformerInventory.Snapshot lastInventory;
    private final Set<String> manifestJarNames = new java.util.LinkedHashSet<>();
    private long lastCheckpointSkipLogAt;
    private long lastDeferredLogAt;
    private long lastPanicLogAt;
    private long lastSkipLogAt;
    private long lastDryrunLogAt;
    private boolean panicRestoreDone;
    private int tickCount;

    public S3Quarantine(Instrumentation instrumentation, TrustAnchor trust,
                        S3QuarantinePolicy.Config config, boolean available,
                        String unavailableReason, String escalateCommand) {
        this.instrumentation = instrumentation;
        this.trust = trust;
        this.escalateCommand = escalateCommand == null ? "" : escalateCommand.trim();
        boolean enforceRequested = config != null && config.mode() == S3QuarantinePolicy.Mode.ENFORCE;
        this.modeRequestedEnforce = enforceRequested;
        if (!available && enforceRequested && config != null) {
            AgentLog.warn("s3.enforce-declined reason=" + unavailableReason
                    + " action=fallback-dryrun（不洁净启动只影响 S3′；L0/L1/L2 照常）");
            config = config.withMode(S3QuarantinePolicy.Mode.DRYRUN);
        }
        this.policy = new S3QuarantinePolicy(config);
        this.available = available;
        this.unavailableReason = unavailableReason == null ? "" : unavailableReason;
        captureCheckpoint();
        publishState();
    }

    /**
     * 启动检查点：只读枚举一次，记下"攻击之前就存在"的 transformer 类键。
     *
     * <p>没有它，S3′ 会把所有 {@code UNKNOWN} 第三方 transformer 当成嫌疑（默认
     * {@code trust.jsonl} 为空时每个第三方 mod 都是 UNKNOWN），一次 tamper 就可能误隔离
     * 合法模组。差分是设计 §6.5 的"检查点快照"硬条件，不是可选优化。
     */
    private void captureCheckpoint() {
        if (instrumentation == null) {
            checkpointError = "instrumentation-null";
            return;
        }
        try {
            TransformerInventory.Snapshot snapshot =
                    TransformerInventory.inventory(instrumentation, trust);
            if (!snapshot.available()) {
                checkpointError = snapshot.error();
                AgentLog.warn("s3.checkpoint unavailable reason=" + snapshot.error()
                        + " action=fail-closed（无检查点不隔离）");
                return;
            }
            for (TransformerInventory.Candidate candidate : snapshot.items()) {
                checkpointKeys.add(candidate.key());
            }
            checkpointReady = true;
            AgentLog.infoAlways("s3.checkpoint classes=" + snapshot.candidates()
                    + " unknown=" + snapshot.unknown()
                    + " tookMs=" + snapshot.tookMs()
                    + "（只有此后新增的 UNKNOWN 才可能被隔离）");
        } catch (Throwable t) {
            checkpointError = t.getClass().getSimpleName();
            AgentLog.warn("s3.checkpoint failed reason=" + checkpointError
                    + " action=fail-closed（无检查点不隔离）");
        }
    }

    public S3QuarantinePolicy policy() {
        return policy;
    }

    /** policy.state 热更新 s3 档位；其余窗口/限流参数仍由启动参数决定。 */
    private void reloadModeFromPolicy() {
        try {
            String raw = PolicyStateView.value("s3");
            if (raw == null || raw.isBlank()) {
                return;
            }
            S3QuarantinePolicy.Mode next = S3QuarantinePolicy.parseMode(raw);
            if (next == policy.config().mode()) {
                return;
            }
            S3QuarantinePolicy.Mode previous = policy.config().mode();
            policy.updateMode(next);
            AgentLog.infoAlways("s3.config.reload old="
                    + previous.name().toLowerCase(java.util.Locale.ROOT)
                    + " new=" + next.name().toLowerCase(java.util.Locale.ROOT)
                    + " source=policy.state");
            publishState();
        } catch (Throwable ignored) {
            // 热读失败保持当前档位。
        }
    }

    public S3QuarantinePolicy.Mode mode() {
        return policy.config().mode();
    }

    public boolean available() {
        return available;
    }

    public String unavailableReason() {
        return unavailableReason;
    }

    /**
     * 每个 watchdog 探针调用一次（我们自己的线程）。
     *
     * @param nowMs        单调毫秒
     * @param l0Replaced   模组侧 L0 本轮"语义被替换"的项数（读不到为 0）
     * @param tampered     watchdog 本轮是否判定 tamper
     * @param gateAllowed  加载期门（false = 只观察，不改字节）
     */
    public TickResult tick(long nowMs, int l0Replaced, boolean tampered, boolean gateAllowed) {
        tickCount++;
        reloadModeFromPolicy();
        S3QuarantinePolicy.Trigger trigger =
                S3QuarantinePolicy.Trigger.of(l0Replaced > 0, tampered);
        boolean panic = S3QuarantinePolicy.panicFromProperty()
                || policy.config().mode() == S3QuarantinePolicy.Mode.OFF;

        // panic：立即停止并还原所有窗口内补丁（还原是 redefine，仍受加载期门约束）。
        if (panic) {
            if (!active.isEmpty()) {
                if (!gateAllowed) {
                    logDeferred(nowMs, "panic");
                    return TickResult.none();
                }
                int restored = 0;
                int pending = 0;
                for (ActivePatch patch : new ArrayList<>(active.values())) {
                    if (patch.restoreNotBeforeMs > nowMs) {
                        pending++;
                        continue;
                    }
                    if (restore(patch, nowMs, "panic")) {
                        restored++;
                    }
                }
                if (!panicRestoreDone) {
                    panicRestoreDone = true;
                    AgentLog.warn("s3.panic action=restore-all restored=" + restored
                            + " pending=" + pending + " remaining=" + active.size()
                            + "（-Dstar_sword.s3=off；不新增隔离）");
                }
            }
            publishState();
            return TickResult.none();
        }
        panicRestoreDone = false;

        // 攻击事实停止：已隔离实例先复测，再决定是否提前还原。
        boolean reapply = false;
        int effectiveNow = 0;
        if (!active.isEmpty()) {
            if (!gateAllowed) {
                logDeferred(nowMs, "probe");
                publishState();
                return TickResult.none();
            }
            for (ActivePatch patch : new ArrayList<>(active.values())) {
                patch.probes++;
                if (l0Replaced > 0) {
                    patch.replacedSeen++;
                }
                // 生效证据：补丁后 tick 继续前进（watchdog 不再 tamper）且 L0 读数为 0。
                // 触发来源可以是 L0 或 tamper；两者都算"覆盖已解除"的可观测证据。
                boolean cleared = !tampered && l0Replaced == 0 && patch.probes >= 2;
                // 提前还原只认"L0 转 ok"：触发时 L0 曾报替换、或窗口内见过 replaced>0，
                // 之后回到 0。仅 tamper 触发且 L0 一直为 0 时，按有界窗口到期还原。
                boolean l0TurnedOk = cleared && (patch.l0Triggered || patch.replacedSeen > 0);
                if (cleared && !patch.effectiveReported) {
                    patch.effectiveReported = true;
                    effectiveNow++;
                    MetricsLog.increment(MetricsLog.S3_EFFECTIVE);
                    AgentLog.infoAlways("s3.effective item=" + patch.className
                            + " after=" + patch.probes + " probe(s)"
                            + " l0=" + l0Replaced + " tamper=" + (tampered ? 1 : 0)
                            + " " + AgentLog.sinceAttach());
                }
                S3QuarantinePolicy.Window window = new S3QuarantinePolicy.Window(
                        patch.key, patch.source, patch.startedAtMs);
                if (policy.shouldRestore(window, nowMs, l0TurnedOk)
                        && nowMs >= patch.restoreNotBeforeMs) {
                    String reason = l0TurnedOk ? "l0-ok" : "window";
                    if (restore(patch, nowMs, reason)) {
                        reapply = true;
                    }
                }
            }
        }

        // 没有攻击事实：dryrun 不枚举（省一次全局扫描）；enforce/audit 只在有触发时枚举。
        if (!trigger.active()) {
            publishState();
            return effectiveNow > 0 || reapply
                    ? new TickResult(true, reapply, "effective/restore")
                    : TickResult.none();
        }

        if (!gateAllowed) {
            logDeferred(nowMs, "isolate");
            publishState();
            return TickResult.none();
        }

        TransformerInventory.Snapshot snapshot = inventory(nowMs, trigger.active());
        if (snapshot == null || !snapshot.available()) {
            publishState();
            return TickResult.none();
        }

        Set<String> activeKeys = new LinkedHashSet<>(active.keySet());
        List<S3QuarantinePolicy.CandidateView> candidates = new ArrayList<>();
        Map<String, TransformerInventory.Candidate> byKey = new LinkedHashMap<>();
        for (TransformerInventory.Candidate candidate : snapshot.items()) {
            S3QuarantinePolicy.CandidateView view = new S3QuarantinePolicy.CandidateView(
                    candidate.key(), candidate.className(), candidate.source(),
                    candidate.kind(), candidate.modifiable());
            candidates.add(view);
            byKey.put(view.key(), candidate);
        }

        boolean changed = false;
        for (S3QuarantinePolicy.CandidateView view : policy.eligible(candidates, trigger,
                !available, false, activeKeys, nowMs)) {
            TransformerInventory.Candidate candidate = byKey.get(view.key());
            if (candidate == null) {
                continue;
            }
            if (!checkpointReady) {
                if (nowMs - lastCheckpointSkipLogAt >= 10_000L) {
                    lastCheckpointSkipLogAt = nowMs;
                    AgentLog.infoAlways("s3.checkpoint-missing reason=" + safe(checkpointError)
                            + " action=no-isolation（没有攻击前检查点就不隔离）");
                }
                continue;
            }
            if (checkpointKeys.contains(view.key())) {
                continue; // 攻击前已存在：第三方合法 transformer，不是本次攻击源
            }
            if (isManifestJarSource(view.source())) {
                // 启动期磁盘清单里的 jar：即使检查点没赶上加载，也排除既有模组来源。
                if (nowMs - lastCheckpointSkipLogAt >= 10_000L) {
                    lastCheckpointSkipLogAt = nowMs;
                    AgentLog.infoAlways("s3.candidate.skip class=" + view.className()
                            + " source=" + safe(view.source())
                            + " reason=startup-manifest-jar（既有模组来源不隔离）");
                }
                continue;
            }
            S3QuarantinePolicy.Assessment assessment = policy.assess(view, trigger, !available,
                    false, activeKeys, nowMs);
            if (assessment.action() == S3QuarantinePolicy.Action.PLAN) {
                if (nowMs - lastDryrunLogAt >= 10_000L) {
                    lastDryrunLogAt = nowMs;
                    AgentLog.infoAlways("s3.dryrun would-quarantine class=" + view.className()
                            + " source=" + safe(view.source())
                            + " reason=" + trigger.name().toLowerCase(Locale.ROOT)
                            + " window=" + policy.config().windowSeconds() + "s"
                            + " (dryrun: 零补丁；attacker 仍生效)");
                }
                continue;
            }
            if (assessment.action() != S3QuarantinePolicy.Action.ISOLATE) {
                continue;
            }
            if (isolate(candidate, nowMs, trigger)) {
                changed = true;
                reapply = true;
                break; // 一 tick 最多隔离一个，避免一次攻击被记成 N 个实例
            }
        }
        // 限次/退避必须可观测：攻击仍成立但没有隔离动作时，限频打一行原因，
        // 让运维（与 s8 场景）能区分"没检测到"和"检测到但被限次"。
        if (!changed && nowMs - lastSkipLogAt >= 10_000L) {
            for (S3QuarantinePolicy.CandidateView view : candidates) {
                S3QuarantinePolicy.Assessment skip = policy.assess(view, trigger, !available,
                        false, activeKeys, nowMs);
                String reason = skip.reason();
                if (skip.action() == S3QuarantinePolicy.Action.SKIP
                        && (reason.startsWith("rate-limited") || reason.startsWith("backoff"))) {
                    lastSkipLogAt = nowMs;
                    AgentLog.infoAlways("s3.skip class=" + view.className()
                            + " source=" + safe(view.source()) + " reason=" + reason
                            + "（隔离仍受触发/限次约束）");
                    break;
                }
            }
        }
        publishState();
        return changed || effectiveNow > 0 || reapply
                ? new TickResult(true, reapply, "isolation")
                : TickResult.none();
    }

    // ------------------------------------------------------------- isolation

    private boolean isolate(TransformerInventory.Candidate candidate, long nowMs,
                            S3QuarantinePolicy.Trigger trigger) {
        String className = candidate.className();
        String source = candidate.source();
        if (!candidate.modifiable()) {
            AgentLog.infoAlways("s3.patch.reject class=" + className
                    + " reason=not-modifiable");
            return false;
        }
        S3Baseline.Result baseline = S3Baseline.acquire(className, candidate.codeSource());
        if (!baseline.ok()) {
            AgentLog.infoAlways("s3.patch.noBaseline class=" + className
                    + " source=" + safe(source) + " reason=" + baseline.reason()
                    + " action=skip（没有基线就不改）");
            return false;
        }
        S3QuarantinePatch.Result patch = S3QuarantinePatch.patchTransformReturnNull(
                baseline.classBytes());
        if (!patch.ok()) {
            AgentLog.infoAlways("s3.patch.reject class=" + className
                    + " reason=" + patch.reason());
            return false;
        }
        if (!ClassStructure.sameStructure(baseline.classBytes(), patch.patched())) {
            AgentLog.infoAlways("s3.patch.reject class=" + className
                    + " reason=structure-changed");
            return false;
        }
        try {
            instrumentation.redefineClasses(new ClassDefinition(candidate.type(), patch.patched()));
        } catch (Throwable failed) {
            AgentLog.infoAlways("s3.patch.reject class=" + className
                    + " reason=redefine:" + failed.getClass().getSimpleName()
                    + (failed.getMessage() == null ? "" : ":" + failed.getMessage()));
            return false;
        }

        ActivePatch state = new ActivePatch(candidate.key(), className, source,
                candidate.type(), baseline.classBytes(), patch.patched(),
                baseline.sha12(), nowMs, trigger == S3QuarantinePolicy.Trigger.L0_REPLACED
                || trigger == S3QuarantinePolicy.Trigger.BOTH,
                trigger == S3QuarantinePolicy.Trigger.TAMPER
                        || trigger == S3QuarantinePolicy.Trigger.BOTH);
        active.put(candidate.key(), state);
        MetricsLog.increment(MetricsLog.S3_ISOLATION);
        MetricsLog.event("s3.isolation", "class=" + className + " source=" + safe(source)
                + " reason=" + trigger.name().toLowerCase(Locale.ROOT)
                + " window=" + policy.config().windowSeconds() + "s"
                + " baselineSha12=" + baseline.sha12());
        AgentLog.infoAlways("s3.quarantine class=" + className
                + " source=" + safe(source)
                + " reason=" + trigger.name().toLowerCase(Locale.ROOT)
                + " window=" + policy.config().windowSeconds() + "s"
                + " baselineSha12=" + baseline.sha12()
                + " patched=" + patch.descriptors().size() + " method(s)"
                + " " + AgentLog.sinceAttach());

        S3QuarantinePolicy.Flap flap = policy.noteIsolated(source, nowMs);
        if (flap.flapping()) {
            MetricsLog.increment(MetricsLog.S3_FLAPPING);
            MetricsLog.event("s3.flapping", "source=" + safe(source)
                    + " count=" + policy.flapCount(source) + " level=" + flap.level()
                    + " backoff=" + flap.backoffSeconds() + "s");
            AgentLog.warn("s3.flapping source=" + safe(source)
                    + " count=" + policy.flapCount(source)
                    + " backoff=" + flap.backoffSeconds() + "s"
                    + " action=stop-isolating-temporarily");
            escalate(source, flap.backoffSeconds());
        } else {
            long remaining = policy.backoffRemainingSeconds(source, nowMs);
            if (remaining > 0) {
                AgentLog.infoAlways("s3.backoff source=" + safe(source)
                        + " remaining=" + remaining + "s（窗口内不再新增隔离）");
            }
        }
        return true;
    }

    /** 还原原字节；成功/失败都只做一次，失败进退避。 */
    private boolean restore(ActivePatch patch, long nowMs, String reason) {
        long spanSeconds = Math.max(0L, (nowMs - patch.startedAtMs) / 1000L);
        try {
            instrumentation.redefineClasses(
                    new ClassDefinition(patch.type, patch.baselineBytes));
        } catch (Throwable failed) {
            // 不许"还原失败就永久留着补丁"：保留窗口，按指数退避重试（不热循环），
            // 每次失败都留一条可区分的日志与指标事件。
            long backoff = policy.noteFailure(patch.source, nowMs);
            patch.restoreFailures++;
            patch.restoreNotBeforeMs = nowMs + backoff * 1000L;
            AgentLog.warn("s3.restore.fail class=" + patch.className
                    + " source=" + safe(patch.source)
                    + " reason=" + failed.getClass().getSimpleName()
                    + (failed.getMessage() == null ? "" : ":" + failed.getMessage())
                    + " attempt=" + patch.restoreFailures
                    + " retryIn=" + backoff + "s action=retry-backoff"
                    + " " + AgentLog.sinceAttach());
            MetricsLog.event("s3.restore", "ok=0 class=" + patch.className
                    + " source=" + safe(patch.source) + " reason=" + reason
                    + " attempt=" + patch.restoreFailures);
            return false;
        }
        active.remove(patch.key);
        MetricsLog.increment(MetricsLog.S3_RESTORE);
        MetricsLog.event("s3.restore", "ok=1 class=" + patch.className
                + " source=" + safe(patch.source) + " reason=" + reason
                + " span=" + spanSeconds + "s");
        AgentLog.infoAlways("s3.restore ok=1 class=" + patch.className
                + " source=" + safe(patch.source)
                + " reason=" + reason
                + " span=" + spanSeconds + "s"
                + " baselineSha12=" + patch.baselineSha12
                + " " + AgentLog.sinceAttach());
        return true;
    }

    // ---------------------------------------------------------- escalation

    private void escalate(String source, long backoffSeconds) {
        if (!policy.escalationAllowed()) {
            return;
        }
        if (policy.config().escalate() == S3QuarantinePolicy.Escalate.ALERT) {
            writeAlert(source, backoffSeconds);
            return;
        }
        if (policy.config().escalate() == S3QuarantinePolicy.Escalate.COMMAND) {
            writeAlert(source, backoffSeconds);
            runCommand(source, backoffSeconds);
        }
    }

    private void writeAlert(String source, long backoffSeconds) {
        try {
            Path file = Paths.get("logs", "star_sword", "s3-alert.jsonl");
            Files.createDirectories(file.getParent());
            String line = "{\"ts\":\"" + Instant.now()
                    + "\",\"event\":\"s3.flapping\",\"source\":\"" + escape(source)
                    + "\",\"backoffSeconds\":" + backoffSeconds
                    + ",\"action\":\"stop-isolating-temporarily\"}\n";
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable t) {
            AgentLog.warn("s3.alert.write failed: " + t.getClass().getSimpleName());
        }
    }

    /** 只运行运行者显式声明的命令（不做 shell 展开）；失败只告警。 */
    private void runCommand(String source, long backoffSeconds) {
        if (escalateCommand.isEmpty()) {
            AgentLog.warn("s3.escalate command requested but s3.escalate.command is empty");
            return;
        }
        try {
            List<String> command = splitCommand(escalateCommand);
            command.replaceAll(arg -> arg.replace("{source}", source)
                    .replace("{backoff}", Long.toString(backoffSeconds)));
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            Path log = Paths.get("logs", "star_sword", "s3-escalate.log");
            Files.createDirectories(log.getParent());
            builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
            Process process = builder.start();
            if (!process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                AgentLog.warn("s3.escalate command timed out after 15s");
            } else {
                AgentLog.infoAlways("s3.escalate command exit=" + process.exitValue()
                        + " log=" + log.toAbsolutePath());
            }
        } catch (Throwable t) {
            AgentLog.warn("s3.escalate command failed: " + t.getClass().getSimpleName());
        }
    }

    private static List<String> splitCommand(String raw) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '"') {
                quoted = !quoted;
            } else if (Character.isWhitespace(c) && !quoted) {
                if (current.length() > 0) {
                    out.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            out.add(current.toString());
        }
        return out;
    }

    // ------------------------------------------------------------- inventory

    private TransformerInventory.Snapshot inventory(long nowMs, boolean triggerActive) {
        long last = lastInventoryAt.getOrDefault("all", 0L);
        boolean due = lastInventory == null || nowMs - last >= 5_000L || triggerActive;
        if (!due) {
            return lastInventory;
        }
        lastInventory = TransformerInventory.inventory(instrumentation, trust);
        lastInventoryAt.put("all", nowMs);
        refreshManifestJars();
        if (lastInventory.available()) {
            TransformerInventory.logInventory(lastInventory);
        } else {
            AgentLog.warn("s3.inventory unavailable reason=" + lastInventory.error()
                    + " action=fail-open");
        }
        return lastInventory;
    }

    // ---------------------------------------------------------------- state

    /** 启动期磁盘清单里的 jar 文件名（小写）；来源命中即既有模组，不作为攻击源候选。 */
    private void refreshManifestJars() {
        try {
            if (!manifestJarNames.isEmpty()) {
                return; // 清单只增不减，缓存一份即可
            }
            ModJarManifest.Snapshot manifest = ModJarManifest.snapshot();
            if (manifest == null || !manifest.done()) {
                return;
            }
            for (ModJarManifest.Entry entry : manifest.entries()) {
                String path = entry.path() == null ? "" : entry.path();
                int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
                String name = slash >= 0 ? path.substring(slash + 1) : path;
                if (!name.isBlank()) {
                    manifestJarNames.add(name.toLowerCase(Locale.ROOT));
                }
            }
            if (!manifestJarNames.isEmpty()) {
                AgentLog.infoAlways("s3.manifest-filter jars=" + manifestJarNames.size()
                        + "（启动期 mods/*.jar 来源不作为 S3′ 攻击源候选）");
            }
        } catch (Throwable t) {
            AgentLog.warn("s3.manifest-filter failed: " + t.getClass().getSimpleName());
        }
    }

    private boolean isManifestJarSource(String source) {
        if (source == null || manifestJarNames.isEmpty()) {
            return false;
        }
        String lower = source.toLowerCase(Locale.ROOT).replace('\\', '/');
        for (String name : manifestJarNames) {
            if (lower.contains(name)) {
                return true;
            }
        }
        return false;
    }

    private void publishState() {
        set(PROP_MODE, policy.config().mode().name().toLowerCase(Locale.ROOT));
        String state;
        if (!available) {
            state = "unavailable(" + unavailableReason + ")";
        } else if (policy.config().mode() == S3QuarantinePolicy.Mode.OFF) {
            state = "off(panic)";
        } else {
            state = policy.config().mode().name().toLowerCase(Locale.ROOT)
                    + " windows=" + active.size()
                    + " max=" + policy.config().maxPerSourcePerHour() + "/h"
                    + " window=" + policy.config().windowSeconds() + "s";
        }
        set(PROP_STATE, state);
        String inventory = lastInventory == null ? "unavailable" : lastInventory.describe();
        set(PROP_SUMMARY, state + " | " + inventory + " | " + MetricsLog.describe());
    }

    private static void set(String key, String value) {
        try {
            System.setProperty(key, value == null ? "" : value);
        } catch (Throwable ignored) {
            // 只影响状态展示
        }
    }

    private void logDeferred(long nowMs, String stage) {
        if (nowMs - lastDeferredLogAt >= 10_000L) {
            lastDeferredLogAt = nowMs;
            AgentLog.infoAlways("s3.deferred phase=loading stage=" + stage
                    + "（加载期只观察，不改字节）");
        }
    }

    private static String safe(String value) {
        if (value == null || value.isBlank()) {
            return "<none>";
        }
        return value.replace('\n', '_').replace('\r', '_').replace(' ', '_');
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    // ------------------------------------------------------------- config

    /** 从 agent option / 系统属性拼配置。 */
    public static S3QuarantinePolicy.Config parseConfig(Map<String, String> options) {
        Map<String, String> opts = options == null ? Map.of() : options;
        String modeRaw = PolicyStateView.value("s3");
        if (modeRaw == null || modeRaw.isBlank()) {
            modeRaw = opts.get("s3");
        }
        if (modeRaw == null || modeRaw.isBlank()) {
            modeRaw = System.getProperty(PROP_MODE, "dryrun");
        }
        S3QuarantinePolicy.Mode mode = S3QuarantinePolicy.parseMode(modeRaw);
        String escalateRaw = opts.get("s3.escalate");
        if (escalateRaw == null || escalateRaw.isBlank()) {
            escalateRaw = System.getProperty(PROP_ESCALATE, "off");
        }
        S3QuarantinePolicy.Config config = S3QuarantinePolicy.Config.defaults()
                .withMode(mode)
                .withWindowSeconds(parseInt(option(opts, "s3.window",
                        "star_sword.s3.window"), 60))
                .withMaxPerSourcePerHour(parseInt(option(opts, "s3.maxperhour",
                        "star_sword.s3.maxperhour"), 2));
        long flapWindow = parseLong(option(opts, "s3.flapwindow",
                "star_sword.s3.flapwindow"), 10 * 60_000L);
        int flapThreshold = parseInt(option(opts, "s3.flapthreshold",
                "star_sword.s3.flapthreshold"), 3);
        long[] backoff = parseBackoff(option(opts, "s3.backoff",
                "star_sword.s3.backoff"));
        config = new S3QuarantinePolicy.Config(config.mode(),
                S3QuarantinePolicy.parseEscalate(escalateRaw),
                config.windowSeconds(), config.maxPerSourcePerHour(),
                flapThreshold, flapWindow, backoff);
        return config;
    }

    /** 升级命令：只接受显式声明；空 = 不执行。 */
    public static String parseEscalateCommand(Map<String, String> options) {
        if (options == null) {
            return "";
        }
        String command = options.get("s3.escalate.command");
        return command == null ? "" : command.trim();
    }

    /** option 优先，其次系统属性；都没有返回 {@code null}。 */
    private static String option(Map<String, String> options, String key, String property) {
        String value = options == null ? null : options.get(key);
        if (value != null && !value.isBlank()) {
            return value;
        }
        try {
            String fromProperty = System.getProperty(property);
            return fromProperty == null || fromProperty.isBlank() ? null : fromProperty;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long[] parseBackoff(String raw) {
        if (raw == null || raw.isBlank()) {
            return new long[]{60L, 300L, 900L};
        }
        List<Long> values = new ArrayList<>();
        for (String part : raw.split("[,;]")) {
            try {
                long value = Long.parseLong(part.trim());
                if (value > 0) {
                    values.add(value);
                }
            } catch (NumberFormatException ignored) {
                // 忽略坏段
            }
        }
        if (values.isEmpty()) {
            return new long[]{60L, 300L, 900L};
        }
        long[] out = new long[values.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = values.get(i);
        }
        return out;
    }

    private static int parseInt(String raw, int fallback) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static long parseLong(String raw, long fallback) {
        try {
            return Long.parseLong(raw.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    /** 测试/状态：当前窗口数。 */
    public int activeWindows() {
        return active.size();
    }

    /** 测试/状态：最近一次 inventory。 */
    public TransformerInventory.Snapshot lastInventory() {
        return lastInventory;
    }

    /** 测试：直接拿一个已隔离类的补丁字节（不暴露给生产调用方）。 */
    byte[] patchedBytesForTest(String className) {
        for (ActivePatch patch : active.values()) {
            if (patch.className.equals(className)) {
                return patch.patchedBytes;
            }
        }
        return null;
    }

    /** 测试：强制清空窗口（不还原字节，仅供单测复位）。 */
    void clearWindowsForTest() {
        active.clear();
    }
}
