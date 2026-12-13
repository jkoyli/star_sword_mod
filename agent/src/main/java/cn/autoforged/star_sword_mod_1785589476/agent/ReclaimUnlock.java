package cn.autoforged.star_sword_mod_1785589476.agent;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;

/**
 * <b>「门一」：隐藏解锁状态机</b>（设计文档 §4 的第一道门）。
 *
 * <h2>它是什么（代码里写清楚，界面/帮助里不写）</h2>
 * <p>这是<b>更高一层能力</b>的第一道门：只有"开关被连续切换 3 次、且每次切换都拿到 2 个
 * <b>不同来源</b>的显式确认"之后，才把状态推进到 {@link State#UNLOCKED}。它本身
 * <b>不执行任何动作</b>；执行动作是第二道门的事，不在本类范围内。
 *
 * <h2>状态机</h2>
 * <pre>
 *   LOCKED ──(第 1 次切换)──▶ COUNTING(1)
 *   COUNTING(n) ──(两个不同确认)──▶ COUNTING(n+1)   （n+1 == 3 时 → UNLOCKED）
 *   COUNTING(n) ──(序列错误/中断)──▶ LOCKED
 * </pre>
 *
 * <h2>硬约束</h2>
 * <ul>
 *   <li><b>只存内存</b>：不落盘、不写配置；进程重启自然回到 {@link State#LOCKED}；</li>
 *   <li><b>两次确认必须不同源</b>：同一入口连点两次不算（{@code heartbeat:100} 与
 *       {@code heartbeat:120} 算两轮，因为它们是不同心跳轮次）；</li>
 *   <li><b>序列错误不推进</b>：上一次切换还没凑齐确认就发生下一次切换 → 计数不涨、确认清空；</li>
 *   <li><b>解锁后不再触发</b>：{@link State#UNLOCKED} 是终态，后续切换/确认一律忽略；</li>
 *   <li><b>不提供命令帮助文本</b>：本类只回调日志；日志文案不出现该层的全称。</li>
 * </ul>
 *
 * <p>线程安全：所有入口 {@code synchronized}；调用方通常在服务端主线程，但两轮心跳/两个入口
 * 可能来自不同线程，不能假设单线程。
 */
public final class ReclaimUnlock {

    /** 需要连续切换的次数（门一的"3 次"）。 */
    public static final int REQUIRED_SWITCHES = 3;

    /** 每次切换需要的确认数（门一的"2 次显式确认"）。 */
    public static final int REQUIRED_CONFIRMATIONS = 2;

    /** 状态。 */
    public enum State {
        /** 未解锁。 */
        LOCKED,
        /** 计数中（1..{@link #REQUIRED_SWITCHES}）。 */
        COUNTING,
        /** 已解锁（终态；本会话内有效）。 */
        UNLOCKED
    }

    private final Consumer<String> logger;
    private final Set<String> confirmations = new LinkedHashSet<>();
    private State state = State.LOCKED;
    /** 已完成"切换 + 确认"的次数；{@link #REQUIRED_SWITCHES} 时解锁。 */
    private int completedSwitches;
    /** 是否有一次切换正在等确认。 */
    private boolean pendingSwitch;
    private long pendingSinceMillis;
    private int totalSwitches;
    private String lastReason = "";

    public ReclaimUnlock() {
        this(null);
    }

    public ReclaimUnlock(Consumer<String> logger) {
        this.logger = logger;
    }

    /** 当前状态。 */
    public synchronized State state() {
        return state;
    }

    /** 已完成的切换次数（0..3）。 */
    public synchronized int completedSwitches() {
        return completedSwitches;
    }

    /** 当前是否已解锁。 */
    public synchronized boolean unlocked() {
        return state == State.UNLOCKED;
    }

    /** 正在等确认的切换的已收确认数。 */
    public synchronized int pendingConfirmations() {
        return pendingSwitch ? confirmations.size() : 0;
    }

    /** 最近一次被重置/忽略的原因（状态展示用）。 */
    public synchronized String lastReason() {
        return lastReason;
    }

    /**
     * 一次"开关切换"。
     *
     * <p>只有"没有正在等确认的切换"时才开启新的一次；否则视为序列错误：
     * 不推进、清空已收确认、回到 {@link State#LOCKED}。
     *
     * @return 本次是否开启了一次待确认的切换
     */
    public synchronized boolean noteSwitch(long nowMillis, String source) {
        if (state == State.UNLOCKED) {
            lastReason = "already-unlocked";
            return false;
        }
        totalSwitches++;
        if (pendingSwitch) {
            resetLocked("switch-without-confirmation");
            return false;
        }
        pendingSwitch = true;
        pendingSinceMillis = nowMillis;
        confirmations.clear();
        state = State.COUNTING;
        log("reclaim.unlock stage=switch source=" + safe(source)
                + " completed=" + completedSwitches + "/" + REQUIRED_SWITCHES
                + " needConfirm=" + REQUIRED_CONFIRMATIONS);
        return true;
    }

    /**
     * 一次显式确认。
     *
     * @param source 确认来源（不同入口给不同字符串；心跳轮次给 {@code heartbeat:<tick>}）
     * @return 本次确认是否让状态前进到 {@link State#UNLOCKED}
     */
    public synchronized boolean confirm(long nowMillis, String source) {
        if (state == State.UNLOCKED) {
            lastReason = "already-unlocked";
            return false;
        }
        if (!pendingSwitch) {
            lastReason = "confirm-without-switch";
            log("reclaim.unlock stage=confirm source=" + safe(source)
                    + " action=ignored reason=confirm-without-switch");
            return false;
        }
        String normalized = source == null || source.isBlank() ? "unknown" : source.trim();
        if (!confirmations.add(normalized)) {
            lastReason = "duplicate-confirmation";
            log("reclaim.unlock stage=confirm source=" + safe(normalized)
                    + " action=ignored reason=duplicate-source");
            return false;
        }
        log("reclaim.unlock stage=confirm source=" + safe(normalized)
                + " pending=" + confirmations.size() + "/" + REQUIRED_CONFIRMATIONS);
        if (confirmations.size() < REQUIRED_CONFIRMATIONS) {
            return false;
        }
        // 一次切换凑齐两个不同来源的确认：完成这一次切换。
        completedSwitches++;
        pendingSwitch = false;
        confirmations.clear();
        if (completedSwitches >= REQUIRED_SWITCHES) {
            state = State.UNLOCKED;
            lastReason = "unlocked";
            log("reclaim.unlock stage=armed completed=" + completedSwitches
                    + "/" + REQUIRED_SWITCHES + " (本会话有效；不落盘)");
            return true;
        }
        log("reclaim.unlock stage=counted completed=" + completedSwitches
                + "/" + REQUIRED_SWITCHES);
        return false;
    }

    /**
     * 两轮心跳确认的便捷入口：{@code round} 必须不同（同一轮重复调用会被当作重复来源）。
     */
    public synchronized boolean confirmHeartbeat(long nowMillis, long round) {
        return confirm(nowMillis, "heartbeat:" + round);
    }

    /**
     * 中断/失败：回到 {@link State#LOCKED}，清空计数与确认。
     *
     * <p>用于"解锁过程中被打断（玩家下线、开关被关、异常）"：宁可回到未解锁，
     * 也不能保留半程状态。
     *
     * @return 是否真的从非 LOCKED 状态回退
     */
    public synchronized boolean abort(String reason) {
        if (state == State.LOCKED) {
            lastReason = reason == null ? "aborted" : reason;
            return false;
        }
        resetLocked(reason == null ? "aborted" : reason);
        return true;
    }

    /** 彻底复位（测试/换档；跨进程本来就不保留）。 */
    public synchronized void reset() {
        resetLocked("reset");
        totalSwitches = 0;
    }

    private void resetLocked(String reason) {
        state = State.LOCKED;
        completedSwitches = 0;
        pendingSwitch = false;
        pendingSinceMillis = 0L;
        confirmations.clear();
        lastReason = reason;
        log("reclaim.unlock stage=reset reason=" + safe(reason) + " state=locked");
    }

    /** 状态行（不带命令帮助；给 AgentStatus 用）。 */
    public synchronized String describe() {
        if (state == State.UNLOCKED) {
            return "armed（本会话）";
        }
        if (state == State.COUNTING) {
            return "counting " + completedSwitches + "/" + REQUIRED_SWITCHES
                    + "（本次确认 " + confirmations.size() + "/" + REQUIRED_CONFIRMATIONS + "）";
        }
        return "locked";
    }

    /** 总共发生过多少次切换（只用于诊断，不参与判定）。 */
    public synchronized int totalSwitches() {
        return totalSwitches;
    }

    /** 待确认切换的开始时间；0 = 没有待确认切换。 */
    public synchronized long pendingSinceMillis() {
        return pendingSinceMillis;
    }

    private void log(String line) {
        if (logger != null) {
            try {
                logger.accept(line);
            } catch (Throwable ignored) {
                // 日志失败绝不影响状态机
            }
        }
    }

    private static String safe(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        return value.replace(' ', '_');
    }
}

