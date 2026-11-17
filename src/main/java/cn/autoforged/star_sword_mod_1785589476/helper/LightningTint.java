package cn.autoforged.star_sword_mod_1785589476.helper;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 客户端缓存："这道闪电是本模组放的，而且是哪种触发方式"。
 *
 * <p><b>为什么需要一个标记表</b>：渲染器按 {@code EntityType.LIGHTNING_BOLT} 全局接管，
 * 自然雷暴、别的模组、{@code /summon} 的闪电都会走同一个渲染器。要区分只能靠服务端告知。
 *
 * <p><b>为什么只传 id 和类型、不传颜色</b>：色相由实体 UUID 派生
 * （{@link LightningPalette#baseHue(java.util.UUID)}），UUID 已在
 * {@code ClientboundAddEntityPacket} 里同步；类型只是一次查表。包体只有几个 varint。
 *
 * <p><b>为什么用"到期时间"而不是"渲染一次就删"</b>：一道闪电要渲染 3~4 帧，第一帧就删会让
 * 后面几帧退回灰白；而实体 id 会被复用，永久保留又会让之后某个**非本模组**的闪电意外变色。
 * 折中是 1.5 秒的存活窗口——远大于一次闪电的渲染时长，又远小于 id 被复用的现实间隔。
 *
 * <p>本类不引用任何 {@code net.minecraft} 类型：包处理器在服务端也会被类加载，
 * 保持纯净才能物理服务端安全。
 */
public final class LightningTint {

    /** 标记存活窗口（纳秒）。闪电实体的实际存活约 3 tick = 150ms，这里给 10 倍余量。 */
    private static final long TTL_NANOS = 1_500_000_000L;

    /** 超过这个条数就顺手清一次过期项，避免只标记不渲染（例如闪电在视野外）时无限增长。 */
    private static final int PRUNE_THRESHOLD = 512;

    /** 防御性上限：客户端不接受一条包标记多于这么多的实体（正常一次范围清场最多几千道）。 */
    public static final int MAX_IDS_PER_PACKET = 4096;

    /** 一条标记：类型 + 到期时刻。 */
    private record Mark(LightningKind kind, long deadlineNanos) {
    }

    private static final Map<Integer, Mark> MARKED = new ConcurrentHashMap<>();

    private LightningTint() {
    }

    /** 标记一批实体 id（服务端 → 客户端的包处理器调用）。{@code kind} 为 null 时整批忽略。 */
    public static void mark(int[] entityIds, LightningKind kind) {
        if (kind == null || entityIds == null || entityIds.length == 0) {
            return;
        }
        if (MARKED.size() > PRUNE_THRESHOLD) {
            prune();
        }
        long deadline = System.nanoTime() + TTL_NANOS;
        Mark mark = new Mark(kind, deadline);
        for (int id : entityIds) {
            MARKED.put(id, mark);
        }
    }

    /**
     * 这个实体 id 对应的闪电类型；不在窗口内（或从未标记）返回 {@code null}。
     *
     * <p>{@code null} 是"按原版渲染"的唯一信号，调用方不要把它当成默认类型。
     */
    public static LightningKind kindOf(int entityId) {
        Mark mark = MARKED.get(entityId);
        if (mark == null) {
            return null;
        }
        if (System.nanoTime() - mark.deadlineNanos() > 0L) {
            MARKED.remove(entityId, mark);
            return null;
        }
        return mark.kind();
    }

    /** 是否仍在本模组的标记窗口内（等价于 {@code kindOf != null}）。 */
    public static boolean isMarked(int entityId) {
        return kindOf(entityId) != null;
    }

    public static void clear() {
        MARKED.clear();
    }

    /** 仅用于诊断/日志：当前窗口内的标记数。 */
    public static int size() {
        return MARKED.size();
    }

    private static void prune() {
        long now = System.nanoTime();
        MARKED.entrySet().removeIf(entry -> now - entry.getValue().deadlineNanos() > 0L);
    }
}
