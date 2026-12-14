package cn.autoforged.star_sword_mod_1785589476.admission;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * <b>P3 向量执行器</b>：按 {@link AdmissionVector#executionOrder()} 逐个执行，
 * <b>单个向量失败只记录并继续</b>，绝不让一个坏动作吞掉后面的向量。
 *
 * <p>三个硬约束：
 * <ol>
 *   <li>每个向量都必须拿到 {@link ActionResult}；{@code null}/异常一律判失败，
 *       不把“没有结果”写成成功；</li>
 *   <li>动作完成后<b>同 tick</b> 调 {@link VectorAction#verify}，把
 *       hollow 是否粘住 / attach 是否被拒 / 席位是否被再剔除 / 屏幕是否被挡
 *       四项事实合并；</li>
 *   <li>{@link AdmissionVector#V1} 只记录 {@code v1=irreversible}，trust 变化撤销时
 *       永远跳过 V1（其余已执行向量才回滚）。</li>
 * </ol>
 *
 * <p>测试可注入纯内存的 {@link VectorAction}，不需要 Minecraft、ASM 或原生通道。
 */
public final class AdmissionExecutor {

    /** 一个向量的执行请求；目标来自 {@link AdmissionPlan}。 */
    public record Request(AdmissionRecord record, AdmissionVector vector, List<String> targets,
                          boolean keepClinit) {
        public Request {
            targets = targets == null ? List.of() : List.copyOf(targets);
        }

        public Path jar() {
            return record == null ? null : record.jar();
        }

        public String sha256() {
            return record == null ? "" : record.sha256();
        }

        public String sha12() {
            return record == null ? "" : record.sha12();
        }

        public List<String> classes() {
            return record == null ? List.of() : record.classes();
        }

        public List<String> services() {
            return record == null ? List.of() : record.plan().services();
        }
    }

    /** 单向量结果；{@code ok=false} 会被计入 contested。 */
    public record ActionResult(boolean ok, String detail, int affected) {
        public static ActionResult ok(String detail, int affected) {
            return new ActionResult(true, detail == null ? "" : detail, Math.max(0, affected));
        }

        /** 没有可做的目标：成功，但明确记 0，不冒充“已处置”。 */
        public static ActionResult noop(String detail) {
            return new ActionResult(true, "noop:" + (detail == null ? "" : detail), 0);
        }

        public static ActionResult fail(String detail) {
            return new ActionResult(false, detail == null ? "" : detail, 0);
        }
    }

    /** 同 tick 四项校验。 */
    public record Verification(boolean hollowSticky, boolean attachRejected,
                               boolean seatRestripped, boolean screenBlocked) {
        public static Verification none() {
            return new Verification(false, false, false, false);
        }

        public Verification merge(Verification other) {
            if (other == null) {
                return this;
            }
            return new Verification(hollowSticky || other.hollowSticky,
                    attachRejected || other.attachRejected,
                    seatRestripped || other.seatRestripped,
                    screenBlocked || other.screenBlocked);
        }

        public boolean all() {
            return hollowSticky && attachRejected && seatRestripped && screenBlocked;
        }

        public int count() {
            int count = 0;
            if (hollowSticky) {
                count++;
            }
            if (attachRejected) {
                count++;
            }
            if (seatRestripped) {
                count++;
            }
            if (screenBlocked) {
                count++;
            }
            return count;
        }

        public String describe() {
            return "hollow=" + (hollowSticky ? 1 : 0)
                    + " attach=" + (attachRejected ? 1 : 0)
                    + " seat=" + (seatRestripped ? 1 : 0)
                    + " screen=" + (screenBlocked ? 1 : 0);
        }
    }

    /** 单向量执行事实。 */
    public record Outcome(AdmissionVector vector, boolean ok, boolean skipped,
                          String detail, int affected) {
        static Outcome done(AdmissionVector vector, ActionResult result) {
            return new Outcome(vector, result.ok(), false, result.detail(), result.affected());
        }

        static Outcome skipped(AdmissionVector vector, String detail) {
            return new Outcome(vector, false, true, detail, 0);
        }
    }

    /** 一次完整执行。 */
    public record Execution(List<Outcome> outcomes, Verification verification,
                            int ok, int failed, int skipped, boolean v1Hollowed, long tookMs) {
        public Execution {
            outcomes = List.copyOf(outcomes);
        }

        public boolean allOk() {
            return failed == 0;
        }

        /** 某向量是否成功（无记录返回 false）。 */
        public boolean ok(AdmissionVector vector) {
            for (Outcome outcome : outcomes) {
                if (outcome.vector() == vector) {
                    return outcome.ok();
                }
            }
            return false;
        }

        public List<AdmissionVector> executed() {
            List<AdmissionVector> vectors = new ArrayList<>();
            for (Outcome outcome : outcomes) {
                if (!outcome.skipped()) {
                    vectors.add(outcome.vector());
                }
            }
            return vectors;
        }
    }

    /** 一次撤销（trust 变化 / admission.revoke）。 */
    public record Revocation(List<Outcome> outcomes, int revoked, int failed,
                             boolean v1Irreversible, long tookMs) {
        public Revocation {
            outcomes = List.copyOf(outcomes);
        }

        public List<AdmissionVector> revokedVectors() {
            List<AdmissionVector> vectors = new ArrayList<>();
            for (Outcome outcome : outcomes) {
                if (outcome.ok()) {
                    vectors.add(outcome.vector());
                }
            }
            return vectors;
        }
    }

    /**
     * 可注入的向量动作。
     *
     * <p>默认 {@link #verify} 返回全 false、{@link #rollback} 返回失败：
     * 没实现的动作不会被当成“成功”。
     */
    public interface VectorAction {

        ActionResult execute(AdmissionVector vector, Request request);

        default Verification verify(AdmissionVector vector, Request request) {
            return Verification.none();
        }

        default ActionResult rollback(AdmissionVector vector, Request request) {
            return ActionResult.fail("rollback-not-implemented");
        }
    }

    private final VectorAction action;
    private final Consumer<String> log;
    private final boolean keepClinit;

    private final AtomicInteger executionCount = new AtomicInteger();
    private final AtomicInteger okCount = new AtomicInteger();
    private final AtomicInteger failedCount = new AtomicInteger();
    private final AtomicInteger verifyCount = new AtomicInteger();
    private final AtomicInteger revokeCount = new AtomicInteger();

    public AdmissionExecutor(VectorAction action, Consumer<String> log) {
        this(action, log, false);
    }

    public AdmissionExecutor(VectorAction action, Consumer<String> log, boolean keepClinit) {
        this.action = action;
        this.log = log == null ? line -> { } : log;
        this.keepClinit = keepClinit;
    }

    /** 运行时默认：真实反射动作（原生通道/ASM 不在线时如实失败）。 */
    public static AdmissionExecutor defaults() {
        Consumer<String> sink = System.err::println;
        return new AdmissionExecutor(new ReflectiveVectorAction(sink), sink);
    }

    public VectorAction action() {
        return action;
    }

    /**
     * 执行一个未授权 jar 的全部向量（V10 只记 record-only）。
     *
     * @return 执行事实；调用方据此更新 contested / v1 标志
     */
    public Execution execute(AdmissionRecord record) {
        long start = System.currentTimeMillis();
        if (record == null) {
            return new Execution(List.of(), Verification.none(), 0, 0, 0, false, 0L);
        }
        if (!record.denied()) {
            log.accept("admission.execute.skip sha12=" + record.sha12()
                    + " reason=" + record.whitelist().reason());
            return new Execution(List.of(), Verification.none(), 0, 0, 0, false, 0L);
        }
        List<Outcome> outcomes = new ArrayList<>();
        Verification verification = Verification.none();
        int ok = 0;
        int failed = 0;
        int skipped = 0;
        boolean v1Hollowed = false;

        for (AdmissionVector vector : AdmissionVector.executionOrder()) {
            if (vector.isRecordOnly()) {
                skipped++;
                outcomes.add(Outcome.skipped(vector, "record-only"));
                log.accept("admission.v10=record-only sha12=" + record.sha12());
                continue;
            }
            Request request = new Request(record, vector,
                    record.plan().targets(vector), keepClinit);
            ActionResult result;
            try {
                result = action == null ? null : action.execute(vector, request);
            } catch (Throwable error) {
                result = ActionResult.fail("exception:" + error.getClass().getSimpleName()
                        + ":" + safeMessage(error));
            }
            if (result == null) {
                result = ActionResult.fail("null-result");
            }
            if (result.ok()) {
                ok++;
                okCount.incrementAndGet();
                record.markExecuted(vector);
                outcomes.add(Outcome.done(vector, result));
                log.accept("admission.vector v=" + vector.id() + " ok=1 affected="
                        + result.affected() + " detail=" + result.detail()
                        + " sha12=" + record.sha12());
                if (vector == AdmissionVector.V1) {
                    v1Hollowed = true;
                    log.accept("admission.v1=irreversible sha12=" + record.sha12());
                }
            } else {
                failed++;
                failedCount.incrementAndGet();
                outcomes.add(Outcome.done(vector, result));
                log.accept("admission.vector.fail v=" + vector.id() + " detail="
                        + result.detail() + " sha12=" + record.sha12());
            }
            // 同 tick 校验：无论动作成功/失败都取样，避免“失败被后续动作掩盖”。
            try {
                Verification sample = action == null ? Verification.none()
                        : action.verify(vector, request);
                if (sample != null) {
                    verification = verification.merge(sample);
                    verifyCount.incrementAndGet();
                }
            } catch (Throwable error) {
                log.accept("admission.verify.fail v=" + vector.id() + " detail="
                        + error.getClass().getSimpleName());
            }
        }
        executionCount.incrementAndGet();
        log.accept("admission.verify " + verification.describe() + " sha12=" + record.sha12());
        return new Execution(outcomes, verification, ok, failed, skipped, v1Hollowed,
                System.currentTimeMillis() - start);
    }

    /**
     * 撤销一个已执行 jar 的准入标记（trust 变化 / {@code admission.revoke <sha>}）。
     *
     * <p>V1 永远跳过：只记 {@code v1=irreversible}，不伪造字节回滚。
     */
    public Revocation revoke(AdmissionRecord record) {
        long start = System.currentTimeMillis();
        if (record == null || record.revoked()) {
            return new Revocation(List.of(), 0, 0,
                    record != null && record.executed(AdmissionVector.V1),
                    System.currentTimeMillis() - start);
        }
        List<Outcome> outcomes = new ArrayList<>();
        int revoked = 0;
        int failed = 0;
        boolean v1Irreversible = false;
        for (AdmissionVector vector : AdmissionVector.executionOrder()) {
            if (vector.isRecordOnly() || !record.executed(vector)) {
                continue;
            }
            if (vector == AdmissionVector.V1) {
                v1Irreversible = true;
                log.accept("admission.v1=irreversible sha12=" + record.sha12()
                        + " reason=trust-revoke");
                continue;
            }
            Request request = new Request(record, vector,
                    record.plan().targets(vector), false);
            ActionResult result;
            try {
                result = action == null ? null : action.rollback(vector, request);
            } catch (Throwable error) {
                result = ActionResult.fail("exception:" + error.getClass().getSimpleName());
            }
            if (result == null) {
                result = ActionResult.fail("null-result");
            }
            if (result.ok()) {
                revoked++;
                outcomes.add(Outcome.done(vector, result));
            } else {
                failed++;
                failedCount.incrementAndGet();
                outcomes.add(Outcome.done(vector, result));
            }
            log.accept("admission.revoke.vector v=" + vector.id() + " ok="
                    + (result.ok() ? 1 : 0) + " detail=" + result.detail()
                    + " sha12=" + record.sha12());
        }
        record.markRevoked();
        revokeCount.incrementAndGet();
        return new Revocation(outcomes, revoked, failed, v1Irreversible,
                System.currentTimeMillis() - start);
    }

    public int executionCount() {
        return executionCount.get();
    }

    public int okCount() {
        return okCount.get();
    }

    public int failedCount() {
        return failedCount.get();
    }

    public int verifyCount() {
        return verifyCount.get();
    }

    public int revokeCount() {
        return revokeCount.get();
    }

    public String counters() {
        return "runs=" + executionCount.get() + " ok=" + okCount.get()
                + " failed=" + failedCount.get() + " verify=" + verifyCount.get()
                + " revoke=" + revokeCount.get();
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        if (message == null) {
            return "";
        }
        return message.length() > 120 ? message.substring(0, 120) : message;
    }
}
