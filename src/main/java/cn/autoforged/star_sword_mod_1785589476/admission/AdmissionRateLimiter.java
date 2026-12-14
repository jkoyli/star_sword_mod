package cn.autoforged.star_sword_mod_1785589476.admission;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * <b>P3 准入限速</b>：{@value #MAX_PER_WINDOW} 个 jar / {@value #WINDOW_MS}ms，
 * 整会话最多 {@value #MAX_PER_SESSION} 个。
 *
 * <p>为什么需要：第三档是“一个 jar 全向量处置”，短时间连开多个未授权 jar 会把
 * 主线程/原生 redefine 预算打满。溢出不是丢弃：调用方把它放进 pending，
 * <b>下一轮扫描优先补做</b>；本类只负责计数和给出可重试时间。
 *
 * <p>时间由调用方传入（{@link #acquire(long)}），离线测试可以随意拨钟。
 */
public final class AdmissionRateLimiter {

    /** 单窗口最多处置的 jar 数。 */
    public static final int MAX_PER_WINDOW = 3;

    /** 窗口长度。 */
    public static final long WINDOW_MS = 60_000L;

    /** 单次进程会话最多处置的 jar 数。 */
    public static final int MAX_PER_SESSION = 20;

    /** 已放行的时间戳（单调递增）。 */
    private final Deque<Long> window = new ArrayDeque<>();

    private int sessionCount;
    private int overflow;
    private long nextWindowAt;

    /**
     * 申请一个处置名额。
     *
     * @param now 当前毫秒（调用方时钟）
     * @return 允许/拒绝 + 原因 + 当前窗口/会话计数
     */
    public synchronized Decision acquire(long now) {
        prune(now);
        if (sessionCount >= MAX_PER_SESSION) {
            overflow++;
            return new Decision(false, "session", window.size(), sessionCount, overflow,
                    Long.MAX_VALUE);
        }
        if (window.size() >= MAX_PER_WINDOW) {
            overflow++;
            nextWindowAt = window.isEmpty() ? now + WINDOW_MS : window.peekFirst() + WINDOW_MS;
            return new Decision(false, "window", window.size(), sessionCount, overflow,
                    nextWindowAt);
        }
        window.addLast(now);
        sessionCount++;
        return new Decision(true, "ok", window.size(), sessionCount, overflow, 0L);
    }

    /** 当前窗口内已放行数量（不改变状态）。 */
    public synchronized int windowCount() {
        prune(System.currentTimeMillis());
        return window.size();
    }

    /** 会话内已放行总数。 */
    public synchronized int sessionCount() {
        return sessionCount;
    }

    /** 因限速被推迟的累计次数（含窗口与会话两种原因）。 */
    public synchronized int overflow() {
        return overflow;
    }

    /** 本轮窗口最早可重试时间；0 = 现在就可试。 */
    public synchronized long nextWindowAt() {
        return nextWindowAt;
    }

    public synchronized String describe() {
        return "window=" + window.size() + "/" + MAX_PER_WINDOW
                + " session=" + sessionCount + "/" + MAX_PER_SESSION
                + " overflow=" + overflow
                + (nextWindowAt > 0 ? " next=" + nextWindowAt : "");
    }

    /** 测试/重载用：清空窗口与会话计数。 */
    public synchronized void reset() {
        window.clear();
        sessionCount = 0;
        overflow = 0;
        nextWindowAt = 0L;
    }

    private void prune(long now) {
        while (!window.isEmpty() && now - window.peekFirst() >= WINDOW_MS) {
            window.removeFirst();
        }
        if (!window.isEmpty()) {
            nextWindowAt = window.peekFirst() + WINDOW_MS;
        }
    }

    /** 一次申请的结果；{@code reason} 为 {@code ok/window/session}。 */
    public record Decision(boolean allowed, String reason, int inWindow, int session,
                           int overflow, long retryAt) {
    }
}
