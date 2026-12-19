package cn.autoforged.star_sword_mod_1785589476.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 重复“换类/死亡屏”自定义载荷的通用自动识别（不硬编码模组名或类名）。
 *
 * <p>为什么需要它：客户端死亡屏守卫每 tick 只能修复一次，而对手可以在 10ms 级重复发送
 * 一个空载荷的 ForceGui 类消息，每次都把本地玩家类换成死亡子类。只修不挡会变成拉锯，
 * HUD 一直在 0 与正常之间闪。本类在 {@code handleCustomPayload} 入口记录
 * {@code channel + varint packetId}；当客户端确实观察到“受保护玩家类被换 / 死亡语义屏”
 * 时，把最近窗口内出现次数最多的签名（至少 2 次）标记为 host，后续同签名 packet 直接丢弃。
 *
 * <p>只读/只做内存状态，线程安全；不读取 Minecraft 类型，可在离线测试中单测。
 */
public final class DeathPacketGuard {

    /** 归因窗口：覆盖客户端 tick（50ms）内的重复包，也容忍 10ms 级重放。 */
    public static final long WINDOW_MS = 1_500L;

    /** 至少有两次相同签名出现在窗口内才封锁，避免一次随机自定义包被误判。 */
    public static final int MIN_REPEAT = 2;

    private static final int MAX_RECENT = 256;

    private static final Set<Signature> BLOCKED = ConcurrentHashMap.newKeySet();
    private static final Deque<Candidate> RECENT = new ArrayDeque<>();

    private DeathPacketGuard() {
    }

    /** 自定义载荷的协议身份：channel + SimpleChannel message id。 */
    public record Signature(String channel, int id) {
        public Signature {
            channel = channel == null ? "" : channel;
        }

        @Override
        public String toString() {
            return "channel=" + channel + " id=" + id;
        }
    }

    private record Candidate(Signature signature, long atMillis) {
    }

    /** 该签名是否已被自动封锁。 */
    public static synchronized boolean shouldDrop(String channel, int id) {
        if (channel == null || channel.isBlank() || id < 0) {
            return false;
        }
        return BLOCKED.contains(new Signature(channel, id));
    }

    /** 记录一个即将交给 Forge/原版处理的自定义载荷候选。 */
    public static synchronized void noteCandidate(String channel, int id) {
        noteCandidate(channel, id, System.currentTimeMillis());
    }

    /** 测试/确定性回放用入口：允许显式指定时间。 */
    public static synchronized void noteCandidate(String channel, int id, long nowMillis) {
        if (channel == null || channel.isBlank() || id < 0) {
            return;
        }
        prune(nowMillis);
        RECENT.addLast(new Candidate(new Signature(channel, id), nowMillis));
        while (RECENT.size() > MAX_RECENT) {
            RECENT.removeFirst();
        }
    }

    /**
     * 在确认“受保护玩家出现假死亡/换类”之后调用：找出最近窗口内重复次数最多的签名并封锁。
     *
     * @return 本次新封锁的签名（空表 = 没有足够重复，或没有候选）
     */
    public static synchronized List<Signature> markHostileFromRecent() {
        return markHostileFromRecent(System.currentTimeMillis());
    }

    /** 测试用确定性入口。 */
    public static synchronized List<Signature> markHostileFromRecent(long nowMillis) {
        prune(nowMillis);
        if (RECENT.isEmpty()) {
            return List.of();
        }
        Map<Signature, Integer> counts = new LinkedHashMap<>();
        for (Candidate candidate : RECENT) {
            counts.merge(candidate.signature(), 1, Integer::sum);
        }
        int max = 0;
        int maxCount = 0;
        for (int count : counts.values()) {
            if (count > max) {
                max = count;
                maxCount = 1;
            } else if (count == max) {
                maxCount++;
            }
        }
        // 只有“唯一最多”才自动封锁：若两个签名并列，宁可不学，避免误伤同时出现的正常通道。
        if (max < MIN_REPEAT || maxCount != 1) {
            return List.of();
        }
        List<Signature> marked = new ArrayList<>();
        for (Map.Entry<Signature, Integer> entry : counts.entrySet()) {
            if (entry.getValue() == max && BLOCKED.add(entry.getKey())) {
                marked.add(entry.getKey());
            }
        }
        RECENT.clear();
        return marked;
    }

    public static synchronized Set<Signature> blockedSignatures() {
        return Set.copyOf(BLOCKED);
    }

    public static synchronized void reset() {
        BLOCKED.clear();
        RECENT.clear();
    }

    private static void prune(long nowMillis) {
        while (!RECENT.isEmpty() && nowMillis - RECENT.peekFirst().atMillis > WINDOW_MS) {
            RECENT.removeFirst();
        }
    }
}
