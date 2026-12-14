package cn.autoforged.star_sword_mod_1785589476.client;

import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapJudge;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>P1-B trap 集合</b>：运行时类名 → 到期 tick 与计数。
 *
 * <p>只在内存里；{@link #TTL_TICKS} 后自动解除；重启完全复位。所有方法线程安全，
 * 但调用方应只在客户端线程写。
 */
public final class TrapScreenRegistry {

    /** trap 集合 TTL：600 tick（约 30s）。 */
    public static final int TTL_TICKS = 600;

    private static final class Entry {
        int firstTick;
        int lastTick;
        int hits;
        int blocked;
        int hardClosed;
        long expireTick;
    }

    private static final Map<String, Entry> TRAPS = new LinkedHashMap<>();
    private static int sessionDetected;
    private static int sessionBlocked;
    private static long lastLogTick = Long.MIN_VALUE;

    private TrapScreenRegistry() {
    }

    /**
     * 记录一次 setScreen。
     *
     * @param className 运行时类名
     * @param tick      当前 client tick
     * @param hp        权威血量
     * @param verdict   本次判据
     * @return 当前窗口内的重复次数（含本次）
     */
    public static synchronized int record(String className, int tick, float hp,
                                          DeathTrapJudge.Verdict verdict) {
        if (className == null || className.isBlank()) {
            return 0;
        }
        Entry entry = TRAPS.computeIfAbsent(className, ignored -> new Entry());
        if (entry.firstTick == 0 && entry.lastTick == 0) {
            entry.firstTick = tick;
        }
        if (tick - entry.lastTick > DeathTrapJudge.REPEAT_WINDOW_TICKS) {
            // 窗口过期：重新计数，避免很久以前的一次正常 set 被误判为“重复”。
            entry.firstTick = tick;
            entry.hits = 0;
        }
        entry.lastTick = tick;
        entry.hits++;
        if (verdict != null && verdict.trap()) {
            entry.expireTick = (long) tick + TTL_TICKS;
            sessionDetected++;
        }
        return entry.hits;
    }

    /** 当前窗口内已记录次数（不增加计数）。 */
    public static synchronized int hits(String className, int tick) {
        Entry entry = TRAPS.get(className);
        if (entry == null) {
            return 0;
        }
        if (tick - entry.lastTick > DeathTrapJudge.REPEAT_WINDOW_TICKS) {
            return 0;
        }
        return entry.hits;
    }

    /** 是否在 trap 集合内（TTL 内）。 */
    public static synchronized boolean isTrap(String className, int tick) {
        Entry entry = TRAPS.get(className);
        if (entry == null) {
            return false;
        }
        if (entry.expireTick <= tick) {
            TRAPS.remove(className);
            return false;
        }
        return true;
    }

    /** 入口拦命中：计数 + 日志（每 tick 最多 1 条由调用方保证）。 */
    public static synchronized void noteBlocked(String className, int tick, String hp) {
        Entry entry = TRAPS.get(className);
        if (entry != null) {
            entry.blocked++;
        }
        sessionBlocked++;
        if (lastLogTick != tick) {
            lastLogTick = tick;
            ModLog.defense("deathtrap.block class=" + className + " hp=" + hp
                    + " blocked=" + sessionBlocked, null, "");
        }
    }

    public static synchronized void noteHardClosed(String className, int tick) {
        Entry entry = TRAPS.get(className);
        if (entry != null) {
            entry.hardClosed++;
        }
    }

    /** TTL 清理（每个 client tick 调一次；O(n) 但 trap 集合通常极小）。 */
    public static synchronized int sweep(int tick) {
        int removed = 0;
        var it = TRAPS.entrySet().iterator();
        while (it.hasNext()) {
            Entry entry = it.next().getValue();
            if (entry.expireTick > 0 && entry.expireTick <= tick) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    public static synchronized int size() {
        return TRAPS.size();
    }

    public static synchronized int detected() {
        return sessionDetected;
    }

    public static synchronized int blocked() {
        return sessionBlocked;
    }

    public static synchronized void reset() {
        TRAPS.clear();
        sessionDetected = 0;
        sessionBlocked = 0;
        lastLogTick = Long.MIN_VALUE;
    }

    /** 诊断行（agent status / HUD）。 */
    public static synchronized String describe() {
        List<String> items = new ArrayList<>();
        for (Map.Entry<String, Entry> entry : TRAPS.entrySet()) {
            items.add(entry.getKey() + ":hits=" + entry.getValue().hits
                    + ",blocked=" + entry.getValue().blocked
                    + ",closed=" + entry.getValue().hardClosed);
        }
        return "trap: classes=" + TRAPS.size() + " detected=" + sessionDetected
                + " blocked=" + sessionBlocked
                + (items.isEmpty() ? "" : " [" + String.join(";", items) + "]");
    }
}
