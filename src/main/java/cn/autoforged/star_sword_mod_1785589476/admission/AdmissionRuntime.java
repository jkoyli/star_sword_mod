package cn.autoforged.star_sword_mod_1785589476.admission;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * <b>P3 准入运行时</b>：daemon 调度 + 扫描 + 限速 + 执行 + trust 撤销 + 状态行。
 *
 * <p>线程模型：
 * <ul>
 *   <li>{@link #start()} 幂等；只创建一个 daemon 线程（{@value #THREAD_NAME}），
 *       每 {@value #SCAN_INTERVAL_MS}ms 跑一轮 {@link #runOnce()}；</li>
 *   <li>{@link #runOnce()} 是同步入口，测试可手动拨轮（不启动线程）；</li>
 *   <li>{@link #stop()} 中断并 join，重复调用无副作用。</li>
 * </ul>
 *
 * <p>关键行为：
 * <ul>
 *   <li>只有 {@code tier=3 && learn!=off} 才执行新动作；{@code learn=off} 只停新动作，不还原已有 hollow；</li>
 *   <li>限速溢出的 jar 进 pending，<b>下一轮优先补做</b>；</li>
 *   <li>trust 变化（{@link #onTrustChanged()} / 下一轮扫描）立即撤销该 SHA 已执行的
 *       V2–V9/V11，V1 只记 {@code v1=irreversible}；</li>
 *   <li>{@code admission.revoke <sha>} 走 {@link #revoke(String)}；</li>
 *   <li>状态行固定含 {@code state= denied= ratelimit= held= v1=}。</li>
 * </ul>
 *
 * <p>纯 JDK；不引用 Minecraft/Forge。
 */
public final class AdmissionRuntime implements AutoCloseable {

    /** 扫描间隔（60s）。 */
    public static final long SCAN_INTERVAL_MS = AdmissionScanner.SCAN_INTERVAL_MS;

    /** daemon 线程名（不含 {@code star-sword-} 前缀，避免被 E4 误识别为我方业务线程）。 */
    public static final String THREAD_NAME = "admission-scheduler";

    /** 一轮扫描/执行的结果。 */
    public record RunReport(long at, boolean active, int scanned, int denied, int executed,
                            int deferred, int revoked, int failed, String state) {
    }

    private final AdmissionScanner scanner;
    private final AdmissionExecutor executor;
    private final AdmissionPolicy policy;
    private final AdmissionRateLimiter limiter;
    private final Consumer<String> log;
    private final LongSupplier clock;

    /** sha → 已执行档案。 */
    private final Map<String, AdmissionRecord> enforced = new LinkedHashMap<>();
    /** sha → 限速溢出、等待下一轮的档案。 */
    private final Map<String, AdmissionRecord> pending = new LinkedHashMap<>();
    /** 已撤销的 SHA。 */
    private final Set<String> revokedShas = new LinkedHashSet<>();

    private final AtomicInteger deniedTotal = new AtomicInteger();
    private final AtomicInteger executedTotal = new AtomicInteger();
    private final AtomicInteger revokedTotal = new AtomicInteger();
    private final AtomicInteger deferredTotal = new AtomicInteger();

    private volatile boolean contested;
    private volatile String contestedReason = "";
    private volatile boolean v1Hollowed;
    private volatile long lastRunAt;
    private volatile boolean running;
    private volatile Thread worker;

    /** 进程级单例（由 {@code StarSwordMod} 装配；状态行/命令面共用）。 */
    private static volatile AdmissionRuntime shared;

    public AdmissionRuntime(AdmissionScanner scanner, AdmissionExecutor executor,
                            AdmissionPolicy policy, AdmissionRateLimiter limiter,
                            Consumer<String> log, LongSupplier clock) {
        this.scanner = scanner;
        this.executor = executor;
        this.policy = policy == null ? AdmissionPolicy.of(1, "auto") : policy;
        this.limiter = limiter == null ? new AdmissionRateLimiter() : limiter;
        this.log = log == null ? line -> { } : log;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /** 运行时默认装配（真实探针 + 反射动作）。 */
    public static AdmissionRuntime createDefault(Path modsDir) {
        Consumer<String> sink = System.err::println;
        AdmissionScanner scanner = new AdmissionScanner(modsDir);
        AdmissionPolicy policy = AdmissionPolicy.current();
        AdmissionExecutor executor = new AdmissionExecutor(
                new ReflectiveVectorAction(sink), sink, policy.keepClinit());
        return new AdmissionRuntime(scanner, executor, policy, new AdmissionRateLimiter(),
                sink, System::currentTimeMillis);
    }

    /**
     * 启动进程级单例（幂等）。
     *
     * <p>供 {@code StarSwordMod} 一次接线；{@code AgentStatus}/{@code admission.revoke}
     * 通过 {@link #sharedStatusLine()}/{@link #revokeShared(String)} 读取，不再各自 new。
     */
    public static synchronized AdmissionRuntime startShared(Path modsDir) {
        if (shared == null) {
            shared = createDefault(modsDir);
        }
        shared.start();
        return shared;
    }

    /** 当前进程级实例；未接线返回 null。 */
    public static AdmissionRuntime shared() {
        return shared;
    }

    /**
     * 共享接线的兼容入口（{@code StarSwordMod} 已按此名接线）。
     *
     * <p>等价于 {@link #startShared(Path)}；保留两个名字是为了不与既有调用方打架。
     */
    public static synchronized AdmissionRuntime startGlobal(Path modsDir) {
        return startShared(modsDir);
    }

    /**
     * 共享状态行，<b>不带</b> {@code admission: } 前缀（{@code AgentStatus} 自己拼前缀）。
     */
    public static String statusLineGlobal() {
        String line = sharedStatusLine();
        return line.startsWith("admission: ") ? line.substring("admission: ".length()) : line;
    }

    /** 兼容别名。 */
    public static AdmissionRuntime global() {
        return shared;
    }

    /** 兼容别名。 */
    public static synchronized void stopGlobal() {
        stopShared();
    }

    /** 停止并清空进程级实例（服务器停止/测试）。 */
    public static synchronized void stopShared() {
        AdmissionRuntime current = shared;
        shared = null;
        if (current != null) {
            current.stop();
        }
    }

    /** {@code /starsword admission revoke <sha>} 的单例入口。 */
    public static boolean revokeShared(String shaQuery) {
        AdmissionRuntime current = shared;
        return current != null && current.revoke(shaQuery);
    }

    /**
     * 状态行（未接线时也返回稳定字段，不显示“一切正常”）。
     *
     * <p>建议 {@code AgentStatus.buildStatusLines()} 直接 {@code lines.add(...)}。
     */
    public static String sharedStatusLine() {
        AdmissionRuntime current = shared;
        if (current != null) {
            return current.statusLine();
        }
        return "admission: state=off denied=0 ratelimit=0 held=" + AdmissionHold.heldCount()
                + " v1=none tier=1 learn=auto pending=0 enforced=0 scanned=0 started=0";
    }

    // ===================== 调度 =====================

    /** 幂等启动 daemon 调度；已有线程在跑时直接返回。 */
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        // 3-4：启动先写一次空/当前持有快照，避免上一进程 PID 的 admission.tsv 残留。
        try {
            AdmissionNativeHold.sync(policy.keepClinit(), log);
        } catch (Throwable ignored) {
            // file sync is best-effort; native CFLH ignores stale PID
        }
        Thread thread = new Thread(this::loop, THREAD_NAME);
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        worker = thread;
        thread.start();
        log.accept("admission.start interval=" + SCAN_INTERVAL_MS
                + " tier=" + policy.tier() + " learn=" + policy.learn());
    }

    /** 幂等停止；中断并 join（最多 2s）。 */
    public synchronized void stop() {
        running = false;
        Thread thread = worker;
        worker = null;
        if (thread == null) {
            return;
        }
        thread.interrupt();
        try {
            thread.join(2_000L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        log.accept("admission.stop");
    }

    public boolean running() {
        return running;
    }

    private void loop() {
        while (running) {
            try {
                runOnce();
            } catch (Throwable error) {
                log.accept("admission.run.fail reason=" + error.getClass().getSimpleName()
                        + ":" + safeMessage(error));
            }
            // 分片睡眠：stop() 能在一秒内响应，而不是等满 60s。
            long slept = 0L;
            while (running && slept < SCAN_INTERVAL_MS) {
                try {
                    Thread.sleep(1_000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                slept += 1_000L;
            }
        }
    }

    // ===================== 一轮 =====================

    /**
     * 跑一轮：扫描 → 新 jar 入队 → 限速 → 执行 → trust 撤销。
     *
     * <p>可重复调用；已执行的 SHA 不会重复执行。
     */
    public synchronized RunReport runOnce() {
        long now = clock.getAsLong();
        lastRunAt = now;
        policy.refresh();
        AdmissionScanner.ScanReport report;
        try {
            report = scanner.scanOnce();
        } catch (Throwable error) {
            log.accept("admission.scan.fail reason=" + error.getClass().getSimpleName());
            return new RunReport(now, policy.active(), 0, 0, 0, pending.size(), 0, 1,
                    policy.state(contested, scanner.lastScanAt() > 0).token());
        }
        deniedTotal.set(scanner.deniedRecords().size());

        if (!policy.active()) {
            int executedNow = 0;
            // learn=off：连 pending 里的旧账也不再推进；已 hollow 的类不还原。
            log.accept("admission.skip state=off tier=" + policy.tier()
                    + " learn=" + policy.learn()
                    + " denied=" + report.deniedCount()
                    + " pending=" + pending.size());
            return new RunReport(now, false, report.scanned().size(), report.deniedCount(),
                    executedNow, pending.size(), 0, 0,
                    AdmissionState.OFF.token());
        }

        // 自保前提：识别不出"我们自己"时拒绝执行第三档，避免把本模组当未授权打空。
        // （生产环境 CodeSource 是 union: URL 时，selfJar() 曾返回 null -> W2 失效 ->
        //   DispatchCommand.build() 被 hollow 成 return null -> RegisterCommandsEvent NPE。）
        if (!cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt.hasSelfIdentity()) {
            log.accept("admission.self-exempt.failed action=refuse tier=" + policy.tier());
            return new RunReport(now, false, report.scanned().size(), report.deniedCount(),
                    0, pending.size(), 0, 0, AdmissionState.SCAN.token());
        }

        List<AdmissionRecord> queue = new ArrayList<>();
        // 1) 上一轮被限速的 jar 优先补做。
        List<AdmissionRecord> waiting = new ArrayList<>(pending.values());
        pending.clear();
        for (AdmissionRecord record : waiting) {
            if (record == null) {
                continue;
            }
            if (scanner.isWhitelistedNow(record)) {
                log.accept("admission.pending.drop sha12=" + record.sha12()
                        + " reason=whitelisted");
                continue;
            }
            if (!enforced.containsKey(record.sha256()) && !revokedShas.contains(record.sha256())) {
                queue.add(record);
            }
        }
        // 2) 本轮新出现的未授权 jar。
        for (AdmissionRecord record : report.denied()) {
            if (enforced.containsKey(record.sha256()) || revokedShas.contains(record.sha256())) {
                continue;
            }
            boolean queued = false;
            for (AdmissionRecord item : queue) {
                if (item.sha256().equals(record.sha256())) {
                    queued = true;
                    break;
                }
            }
            if (!queued) {
                queue.add(record);
            }
        }

        int executed = 0;
        int deferred = 0;
        int failed = 0;
        for (AdmissionRecord record : queue) {
            AdmissionRateLimiter.Decision decision = limiter.acquire(now);
            if (!decision.allowed()) {
                pending.put(record.sha256(), record);
                deferred++;
                deferredTotal.incrementAndGet();
                log.accept("admission.ratelimit jar=" + record.jar()
                        + " sha12=" + record.sha12()
                        + " reason=" + decision.reason()
                        + " overflow=" + decision.overflow()
                        + " next=" + decision.retryAt());
                continue;
            }
            AdmissionExecutor.Execution execution = executor.execute(record);
            executed++;
            executedTotal.incrementAndGet();
            if (execution.v1Hollowed()) {
                v1Hollowed = true;
            }
            if (!execution.allOk()) {
                contested = true;
                contestedReason = "vectors-failed ok=" + execution.ok()
                        + " failed=" + execution.failed();
            }
            failed += execution.failed();
            String detail = "vectors=" + record.plan().vectorsText()
                    + " ok=" + execution.ok() + " failed=" + execution.failed();
            record.markEnforced(detail, now);
            enforced.put(record.sha256(), record);
            log.accept("admission.enforce jar=" + record.jar()
                    + " sha12=" + record.sha12()
                    + " vectors=" + execution.ok()
                    + " failed=" + execution.failed()
                    + " v1=" + (execution.v1Hollowed() ? "irreversible" : "none"));
        }

        int revoked = revokeTrustedInternal();
        // 3-4：把 V1 持有类同步给 native CFLH（后续加载的类也能被拦）。
        try {
            AdmissionNativeHold.sync(policy.keepClinit(), log);
        } catch (Throwable ignored) {
            // best-effort; native reads the previous snapshot if write fails
        }
        AdmissionState state = policy.state(contested, !enforced.isEmpty());
        return new RunReport(now, true, report.scanned().size(), report.deniedCount(),
                executed, deferred, revoked, failed, state.token());
    }

    // ===================== trust / 撤销 =====================

    /**
     * trust 变化后立即撤销：对每个已执行、但当前已命中的 jar 撤销 V2–V9/V11。
     *
     * @return 撤销的向量数（V1 不计入，只记 v1=irreversible）
     */
    public synchronized int onTrustChanged() {
        return revokeTrustedInternal();
    }

    private int revokeTrustedInternal() {
        int revoked = 0;
        List<AdmissionRecord> trusted = new ArrayList<>();
        for (AdmissionRecord record : enforced.values()) {
            if (scanner.isWhitelistedNow(record)) {
                trusted.add(record);
            }
        }
        for (AdmissionRecord record : trusted) {
            AdmissionExecutor.Revocation revocation = executor.revoke(record);
            enforced.remove(record.sha256());
            revokedShas.add(record.sha256());
            revoked += revocation.revoked();
            revokedTotal.addAndGet(revocation.revoked());
            if (revocation.v1Irreversible()) {
                v1Hollowed = true;
            }
            log.accept("admission.revoke sha12=" + record.sha12()
                    + " revoked=" + revocation.revoked()
                    + " failed=" + revocation.failed()
                    + " v1=" + (revocation.v1Irreversible() ? "irreversible" : "none")
                    + " source=trust");
        }
        return revoked;
    }

    /**
     * {@code admission.revoke <sha>}：按完整 SHA-256 或 ≥8 位前缀撤销。
     *
     * @return 是否找到并撤销
     */
    public synchronized boolean revoke(String shaQuery) {
        if (shaQuery == null || shaQuery.isBlank()) {
            return false;
        }
        List<AdmissionRecord> candidates = new ArrayList<>();
        for (AdmissionRecord record : enforced.values()) {
            if (matches(record, shaQuery)) {
                candidates.add(record);
            }
        }
        if (candidates.isEmpty()) {
            for (AdmissionRecord record : scanner.findBySha(shaQuery)) {
                if (record.denied()) {
                    candidates.add(record);
                }
            }
        }
        int count = 0;
        for (AdmissionRecord record : candidates) {
            if (record.revoked()) {
                continue;
            }
            AdmissionExecutor.Revocation revocation = executor.revoke(record);
            enforced.remove(record.sha256());
            pending.remove(record.sha256());
            revokedShas.add(record.sha256());
            if (revocation.v1Irreversible()) {
                v1Hollowed = true;
            }
            revokedTotal.addAndGet(revocation.revoked());
            log.accept("admission.revoke sha12=" + record.sha12()
                    + " revoked=" + revocation.revoked()
                    + " failed=" + revocation.failed()
                    + " v1=" + (revocation.v1Irreversible() ? "irreversible" : "none")
                    + " source=command");
            count++;
        }
        return count > 0;
    }

    private static boolean matches(AdmissionRecord record, String query) {
        String needle = query.trim().toLowerCase(Locale.ROOT);
        if (record == null || record.sha256().isEmpty() || needle.length() < 8) {
            return false;
        }
        return record.sha256().equals(needle) || record.sha256().startsWith(needle);
    }

    // ===================== 状态 =====================

    /**
     * 状态行（可直接拼进 {@code /starsword agent status}）：
     * <pre>{@code
     * admission: state=enforced denied=1 ratelimit=0 held=12 v1=irreversible tier=3 learn=auto ...
     * }</pre>
     */
    public String statusLine() {
        AdmissionState state = policy.state(contested, !enforced.isEmpty());
        StringBuilder out = new StringBuilder("admission: state=");
        out.append(state.token())
                .append(" denied=").append(scanner.deniedRecords().size())
                .append(" ratelimit=").append(limiter.overflow())
                .append(" held=").append(AdmissionHold.heldCount())
                .append(" v1=").append(v1Hollowed ? "irreversible" : "none")
                .append(" tier=").append(policy.tier())
                .append(" learn=").append(policy.learn())
                .append(" pending=").append(pending.size())
                .append(" enforced=").append(enforced.size())
                .append(" scanned=").append(scanner.lastScanAt() > 0 ? 1 : 0)
                .append(" executor={").append(executor.counters()).append('}');
        if (contested && !contestedReason.isEmpty()) {
            out.append(" contested=").append(contestedReason);
        }
        return out.toString();
    }

    public boolean contested() {
        return contested;
    }

    /** 运行期人工/校验失败标记（同 tick 校验不成立时由装配层调用）。 */
    public void markContested(String reason) {
        contested = true;
        contestedReason = reason == null ? "manual" : reason;
        log.accept("admission.contested reason=" + contestedReason);
    }

    public boolean v1Hollowed() {
        return v1Hollowed;
    }

    public int deniedCount() {
        return deniedTotal.get();
    }

    public int executedCount() {
        return executedTotal.get();
    }

    public int revokedCount() {
        return revokedTotal.get();
    }

    public int deferredCount() {
        return pending.size();
    }

    public int pendingCount() {
        return pending.size();
    }

    public int enforcedCount() {
        return enforced.size();
    }

    public long lastRunAt() {
        return lastRunAt;
    }

    public AdmissionPolicy policy() {
        return policy;
    }

    public AdmissionScanner scanner() {
        return scanner;
    }

    public AdmissionExecutor executor() {
        return executor;
    }

    public AdmissionRateLimiter limiter() {
        return limiter;
    }

    @Override
    public void close() {
        stop();
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null ? "" : (message.length() > 160
                ? message.substring(0, 160) : message);
    }
}
