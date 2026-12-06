package cn.autoforged.star_sword_mod_1785589476.helper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 方法层<b>逐钩子存活率</b>观测（纯 JDK，可离线断言）。
 *
 * <h2>为什么不是"字节码哈希巡检"</h2>
 * <p>看起来更直接的做法是定期把类的字节码抓出来和基线比对。这条路<b>只能覆盖一半的覆盖</b>，
 * 把它当唯一手段就会出假绿灯（星-穹的 {@code MethodIntegrityGuard} 正是这个形态：登记表还恒空）。
 *
 * <p>准确语义（{@code java.lang.instrument.ClassFileTransformer} 的 javadoc）：重放的链首输入是
 * <b>上次 {@code defineClass} 的字节；若该类被 {@code redefineClasses} 过，则取最后一次重定义的字节</b>，
 * 再叠加不可重变换 transformer 的旧输出。于是：
 * <ul>
 *   <li>对手用 {@code redefineClasses} 覆盖 → <b>基线被改写</b>，输入哈希会变，能比对出来；</li>
 *   <li>对手用 {@code retransformClasses} + 自己的 transformer 覆盖 → 基线不变，改写只发生在链上，
 *       输入哈希恒等于基线，<b>看不出来</b>。</li>
 * </ul>
 * 前一种可以靠基线指纹抓，但它并不比行为指纹更通用；后一种只有行为信号能抓。
 *
 * <p>唯一可靠、且不需要 native 的信号是<b>行为</b>：我们的注入如果还在，对应方法每 tick 都会被调用、
 * 计数就会涨；一旦被整体替换，计数立刻停。因此这里按钩子分别计数，回答「<b>哪一个</b>注入没了、
 * 什么时候没的」，而 {@code AgentStatus} 已有的全局计数只能回答「有没有东西没了」。
 *
 * <h2>判读</h2>
 * <ul>
 *   <li>{@link #WATCHED} 里的钩子是「只要世界在跑就必然被调用」的那几个；</li>
 *   <li>某个受监控钩子<b>先涨过、随后整个窗口一次不涨</b> → 记为静默（{@link #silentHooks()}）；</li>
 *   <li>从未涨过（{@code everFired=false}）不算静默——注入可能压根没装上，由 {@code MixinProbe}
 *       与 agent 的注入日志负责那一段，这里不重复告警。</li>
 * </ul>
 *
 * <p>热路径开销：一次 {@link ConcurrentHashMap} 查表 + 一次 {@link LongAdder} 自增 + 一次普通 long 写，
 * 方法体里不做任何字符串拼接，也不打日志。
 */
public final class HookLiveness {

    /**
     * 「世界在跑就必然被调用」的钩子；只有这些参与静默判定。
     *
     * <p><b>为什么把 {@code isAlive} 移出监控（实测结论）：</b>正式环境日志出现过
     * {@code getHealth=+410016(共6480500) ... isAlive=+0(共9)} 并被判「疑似失真」。但 1.20.1 服务端
     * 主路径的大量判断用的是 {@code isRemoved()} / {@code isDeadOrDying()}，{@code Entity.isAlive()}
     * 在服务器 tick 里本来就很冷——“总共只调用 9 次”完全可能是<b>正常现象</b>，不能据此告警。
     * 现在 {@code isAlive} 仍计数、仍出现在快照与 {@link #describe()} 里，但不参与静默告警；
     * 若确实怀疑注入丢失，看 {@code AgentStatus} 的注入对账（"已应用/方法不存在/已剔除"）比看频率可靠。
     */
    private static final Set<String> WATCHED = new LinkedHashSet<>(List.of(
            "getHealth", "isDeadOrDying"));

    private static final Map<String, Slot> SLOTS = new ConcurrentHashMap<>();

    private HookLiveness() {
    }

    /** 一次钩子入口记账。Never throws。 */
    public static void mark(String hook) {
        try {
            Slot slot = SLOTS.computeIfAbsent(hook, k -> new Slot());
            slot.total.increment();
            slot.lastCallAt = System.currentTimeMillis();
        } catch (Throwable ignored) {
            // 观测失败绝不影响钩子本身
        }
    }

    /**
     * 推进一个观测窗口：把每个槽的累计值折算成「本窗口增量」，并维护静默标记。
     *
     * @return 本窗口内新进入静默的（受监控）钩子名
     */
    public static List<String> tickWindow() {
        List<String> newlySilent = new ArrayList<>();
        try {
            for (Map.Entry<String, Slot> entry : SLOTS.entrySet()) {
                Slot slot = entry.getValue();
                long total = slot.total.sum();
                long delta = total - slot.lastWindowTotal;
                slot.lastWindowTotal = total;
                slot.lastWindowDelta = delta;
                if (delta > 0) {
                    slot.everFired = true;
                    slot.silentWindows = 0;
                } else if (slot.everFired && WATCHED.contains(entry.getKey())) {
                    slot.silentWindows++;
                    if (slot.silentWindows == 1) {
                        newlySilent.add(entry.getKey());
                    }
                }
            }
        } catch (Throwable ignored) {
            // Never throws
        }
        return newlySilent;
    }

    /** 当前处于静默的受监控钩子（窗口增量为 0 且曾经涨过）。 */
    public static List<String> silentHooks() {
        List<String> silent = new ArrayList<>();
        try {
            for (Map.Entry<String, Slot> entry : SLOTS.entrySet()) {
                Slot slot = entry.getValue();
                if (slot.everFired && slot.lastWindowDelta == 0 && WATCHED.contains(entry.getKey())) {
                    silent.add(entry.getKey());
                }
            }
        } catch (Throwable ignored) {
            // Never throws
        }
        return silent;
    }

    /** 一条快照：{@code hook total=… delta=… everFired=… silentWindows=…}。 */
    public record Snapshot(String hook, long total, long windowDelta, boolean everFired, int silentWindows) {
    }

    /** 全部钩子的快照（诊断/状态命令用）。 */
    public static List<Snapshot> snapshot() {
        List<Snapshot> out = new ArrayList<>();
        try {
            for (Map.Entry<String, Slot> entry : SLOTS.entrySet()) {
                Slot slot = entry.getValue();
                out.add(new Snapshot(entry.getKey(), slot.total.sum(), slot.lastWindowDelta,
                        slot.everFired, slot.silentWindows));
            }
        } catch (Throwable ignored) {
            // Never throws
        }
        out.sort((a, b) -> a.hook().compareTo(b.hook()));
        return out;
    }

    /** 一行汇总：{@code getHealth=+123 isDeadOrDying=+456 …（静默：…；未观测：…）}。 */
    public static String describe() {
        try {
            List<Snapshot> all = snapshot();
            if (all.isEmpty()) {
                return "逐钩子计数：尚无调用（agent 未附加？）";
            }
            StringBuilder sb = new StringBuilder("逐钩子计数：");
            List<String> neverFired = new ArrayList<>();
            for (Snapshot snapshot : all) {
                sb.append(snapshot.hook()).append("=+").append(snapshot.windowDelta())
                        .append("(共").append(snapshot.total()).append(") ");
                if (!snapshot.everFired() && WATCHED.contains(snapshot.hook())) {
                    neverFired.add(snapshot.hook());
                }
            }
            List<String> silent = silentHooks();
            if (!silent.isEmpty()) {
                sb.append("｜疑似失真：").append(String.join("/", silent));
            }
            if (!neverFired.isEmpty()) {
                // 与“静默”分开：从未调用 => 可能注入未生效，也可能是进程刚启动还没到第一个窗口。
                // 真正的注入是否生效以 AgentStatus 的注入对账为准。
                sb.append("｜未观测到调用（可能未注入/尚未进入窗口）：")
                        .append(String.join("/", neverFired));
            }
            return sb.toString().trim();
        } catch (Throwable throwable) {
            return "逐钩子计数：不可读";
        }
    }

    /** 清空（停服/测试用）。 */
    public static void reset() {
        try {
            SLOTS.clear();
        } catch (Throwable ignored) {
            // Never throws
        }
    }

    private static final class Slot {
        final LongAdder total = new LongAdder();
        long lastWindowTotal;
        long lastWindowDelta;
        long lastCallAt;
        boolean everFired;
        int silentWindows;
    }
}
