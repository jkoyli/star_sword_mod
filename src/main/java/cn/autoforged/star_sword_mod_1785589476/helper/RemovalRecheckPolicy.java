package cn.autoforged.star_sword_mod_1785589476.helper;

/**
 * <b>L5 第 4 档补刀策略（纯逻辑，离线可测）</b>：深度移除之后的"延迟复扫 + 判据升级"调度。
 *
 * <h2>为什么需要</h2>
 * <p>对照三份深度移除样本（kkkkkillgan / MoreAvaritia / 本模组）的结论：容器清扫只能证明
 * "此刻清干净了"。目标若属于"本体外置 / 代理重建"型（持有者每 tick 把实体重新塞回世界、
 * 或持有代理对象反复重建），单次同步清扫会"扫完又被加回"。MoreAvaritia 的做法是
 * <b>两段式补刀</b>（先记名单、每 tick 再收尾）；我们把它泛化成"<b>有限次延迟复扫</b>"：
 * 移除后按 {@link #backoffTicks()} 的节奏再扫/再验证几次，每次都用升级后的判据（L7）确认；
 * 全部失败时<b>显式记 FAILED</b>，不假装成功。
 *
 * <h2>判定</h2>
 * <ul>
 *   <li>复扫后判据通过 → {@link Verdict#DONE}（停止）；</li>
 *   <li>还有下一次计划 → {@link Verdict#RETRY}；</li>
 *   <li>计划用完仍不干净 → {@link Verdict#FAILED}（记日志，不掩盖）。</li>
 * </ul>
 *
 * <p>{@link #backoffTicks()} 的取值参考"目标补刀窗口"：第 1 次很快（同 tick 之后 2 tick，
 * 覆盖"移除回调立刻加回"），第 2/3 次逐渐拉长（覆盖延迟重建/代理重建），总窗口约 1 秒。
 */
public final class RemovalRecheckPolicy {

    /** 复扫延迟（tick，相对上一次尝试）；长度即最多复扫次数。 */
    private static final int[] BACKOFF_TICKS = {2, 10, 40};

    /** 一次复扫的结论。 */
    public enum Verdict {
        /** 判据通过：移除已完成（停止复扫）。 */
        DONE,
        /** 判据仍不干净，但还有下一次复扫机会。 */
        RETRY,
        /** 复扫计划用完仍不干净：记 FAILED（不掩盖）。 */
        FAILED
    }

    private RemovalRecheckPolicy() {
    }

    /** 复扫延迟表（拷贝，避免外部修改）。 */
    public static int[] backoffTicks() {
        return BACKOFF_TICKS.clone();
    }

    /** 最多复扫次数。 */
    public static int maxAttempts() {
        return BACKOFF_TICKS.length;
    }

    /**
     * 本次复扫之后怎么走。
     *
     * @param attempt 1 基的尝试序号（第 1 次复扫 = 1）
     * @param clean   本次复扫后判据是否通过
     */
    public static Verdict afterAttempt(int attempt, boolean clean) {
        if (clean) {
            return Verdict.DONE;
        }
        return attempt >= BACKOFF_TICKS.length ? Verdict.FAILED : Verdict.RETRY;
    }

    /** 第 {@code attempt}（1 基）次复扫的延迟 tick；越界回落到最后一个。 */
    public static int delayForAttempt(int attempt) {
        if (attempt <= 0) {
            return BACKOFF_TICKS[0];
        }
        int index = Math.min(attempt, BACKOFF_TICKS.length) - 1;
        return BACKOFF_TICKS[index];
    }

    /** 日志用摘要。 */
    public static String describe() {
        StringBuilder sb = new StringBuilder("复扫计划[最多=").append(BACKOFF_TICKS.length).append(" 次 延迟=");
        for (int i = 0; i < BACKOFF_TICKS.length; i++) {
            if (i > 0) {
                sb.append('/');
            }
            sb.append(BACKOFF_TICKS[i]);
        }
        return sb.append("t]").toString();
    }
}
