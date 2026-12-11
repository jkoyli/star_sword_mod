package cn.autoforged.star_sword_mod_1785589476.helper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <b>玩家"存在性权威"表（E0 的纯逻辑核心，不含任何 Minecraft 类型，可离线验证）</b>。
 *
 * <h2>为什么需要它</h2>
 * <p>"防移除"最难的不是恢复动作，而是<b>知道谁应该存在、身份是谁、最后合法状态是什么</b>。
 * 现有防御的枚举源是 {@code PlayerList.getPlayers()}——对手只要把玩家从玩家列表里摘掉，
 * 看门狗就"看不见"这个玩家了（这正是设计稿 §1 记的"枚举源单一"缺口）。本表回答三件事：
 * <ol>
 *   <li>这个 UUID <b>应该</b>存在吗（{@code expected}）？只有合法离场（退服/踢出/换维度/重生清理）
 *       才置 {@code false}，其余情况一律按"应该存在"处理；</li>
 *   <li>它<b>当前会话的实例</b>是哪一个？用引用身份（{@code ==}）比较，不重写 {@code equals}——
 *       玩家重生/重复登录会换一个同 UUID 的新实例，只比 UUID 会把"旧壳"当成"本体"；</li>
 *   <li>最后<b>合法状态</b>是什么（维度/坐标/姿态/最后有效 tick），供恢复时判定"挂回来该在哪"。</li>
 * </ol>
 *
 * <h2>和看门狗/完整性探针的分工</h2>
 * <p>本类只做数据与状态机（纯 JDK，{@code tools/ExistenceLedgerTest} 离线覆盖）；
 * 世界结构的读取在 {@link EntityIntegrityProbe}，分型/动作决策在 {@link RemovalTriage}，
 * 恢复动作在 {@code hijack/ProtectedEntityWatchdog}。三处共用同一个 UUID 键，判据只写一份。
 *
 * <h2>抗篡改（P2 的 Java 侧准备）</h2>
 * <p>本表是纯 Java 静态表，对手理论上可反射清空。所以这里把"最后合法状态"存成不可变快照
 * （{@link Snapshot}），恢复时即使对手改了表，也只会退化成"按最后一次观测恢复"；
 * native tag 备份（设计稿 §4.1 P2）留到 E6 再做。
 */
public final class ExistenceLedger {

    /** 单个玩家的权威记录（可变；只在服务端主线程改，读侧允许并发读）。 */
    public static final class Entry {

        private final UUID uuid;
        private final long firstSeenTick;
        private Object identity;
        private String dimension = "";
        private double x;
        private double y;
        private double z;
        private String pose = "";
        private long lastSeenTick;
        private long lastValidTick = -1L;
        private long lastRecoveryTick = -1L;
        private boolean expected = true;
        private String leaveReason = "";
        private int replacements;
        private int lostRounds;
        private int recoveries;
        private boolean instanceChanged;

        private Entry(UUID uuid, Object identity, long tick) {
            this.uuid = uuid;
            this.identity = identity;
            this.firstSeenTick = tick;
            this.lastSeenTick = tick;
        }

        public UUID uuid() {
            return uuid;
        }

        public Object identity() {
            return identity;
        }

        public String dimension() {
            return dimension;
        }

        public double x() {
            return x;
        }

        public double y() {
            return y;
        }

        public double z() {
            return z;
        }

        public String pose() {
            return pose;
        }

        public long firstSeenTick() {
            return firstSeenTick;
        }

        public long lastSeenTick() {
            return lastSeenTick;
        }

        public long lastValidTick() {
            return lastValidTick;
        }

        public long lastRecoveryTick() {
            return lastRecoveryTick;
        }

        public boolean expected() {
            return expected;
        }

        public String leaveReason() {
            return leaveReason;
        }

        public int replacements() {
            return replacements;
        }

        public int lostRounds() {
            return lostRounds;
        }

        public int recoveries() {
            return recoveries;
        }

        /** 上一次 {@link ExistenceLedger#observe} 是否发现"同 UUID 换了实例"。读后由调用方 {@link #consumeInstanceChanged()}。 */
        public boolean instanceChanged() {
            return instanceChanged;
        }

        /** 取走并清除"实例已替换"标记（保证只报一次）。 */
        public boolean consumeInstanceChanged() {
            boolean value = instanceChanged;
            instanceChanged = false;
            return value;
        }

        private void snapshotPosition(double x, double y, double z, String pose, String dimension) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.pose = pose == null ? "" : pose;
            this.dimension = dimension == null ? "" : dimension;
        }
    }

    /** 不可变状态快照（恢复/日志用；即使权威表被对手清空，也可以按它恢复）。 */
    public record Snapshot(UUID uuid, String dimension, double x, double y, double z,
                           String pose, long lastValidTick, boolean expected) {
    }

    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();

    /** 观测一次玩家（服务端 tick，玩家仍在玩家列表里时调用）。返回权威记录。 */
    public Entry observe(UUID uuid, Object identity, String dimension,
                         double x, double y, double z, String pose, long tick) {
        if (uuid == null) {
            return null;
        }
        Entry entry = entries.get(uuid);
        if (entry == null) {
            Entry created = new Entry(uuid, identity, tick);
            created.snapshotPosition(x, y, z, pose, dimension);
            created.lastSeenTick = tick;
            entries.put(uuid, created);
            return created;
        }
        if (identity != entry.identity) {
            // 同 UUID 换了实例：重生/重复登录/换维度克隆。合法场景由调用方用 onReplaced 转移身份，
            // 这里只记录并交给调用方判断（不能一律当成异常，也不能一律当成正常）。
            entry.replacements++;
            entry.instanceChanged = true;
            entry.identity = identity;
        }
        entry.snapshotPosition(x, y, z, pose, dimension);
        entry.lastSeenTick = tick;
        return entry;
    }

    /**
     * 玩家换了实例（重生/换维度/重复登录清理）：把权威记录平移到新实例。
     *
     * <p>与 {@link #observe} 的区别：这是<b>已知合法</b>的替换，不累计 {@link Entry#replacements()}，
     * 也不置"实例已替换"告警位。
     */
    public void onReplaced(UUID uuid, Object newIdentity, long tick) {
        if (uuid == null) {
            return;
        }
        Entry entry = entries.get(uuid);
        if (entry == null) {
            Entry created = new Entry(uuid, newIdentity, tick);
            created.lastSeenTick = tick;
            entries.put(uuid, created);
            return;
        }
        entry.identity = newIdentity;
        entry.instanceChanged = false;
        entry.expected = true;
        entry.leaveReason = "";
        entry.lastSeenTick = tick;
    }

    /**
     * native 备份灌回（抗篡改）：把"应该存在 + 当前实例"重新写回权威表，不改时间戳。
     *
     * <p>用途：对手清空 Java 侧表后，native 侧仍独立持有 armed 实例的全局引用；
     * native 的 {@code fieldbackup=} 周期把这些实例推回来，本方法负责把权威记录恢复成
     * "该 UUID 应该存在、实例就是它"。是否真的还该存在由调用方（在线会话检查）决定。
     */
    public void recoverExpected(UUID uuid, Object identity) {
        if (uuid == null) {
            return;
        }
        Entry entry = entries.get(uuid);
        if (entry == null) {
            entry = new Entry(uuid, identity, -1L);
            entries.put(uuid, entry);
        }
        entry.identity = identity;
        entry.expected = true;
        entry.leaveReason = "";
        entry.replacements = 0;
        entry.instanceChanged = false;
    }

    /** 结构完好（{@link RemovalTriage.Verdict#CONSISTENT}）时更新"最后合法 tick"。 */
    public void markStructurallyValid(UUID uuid, long tick) {
        Entry entry = entries.get(uuid);
        if (entry != null) {
            entry.lastValidTick = tick;
        }
    }

    /** 记录一次恢复动作（限频/统计用）。 */
    public void markRecovery(UUID uuid, long tick) {
        Entry entry = entries.get(uuid);
        if (entry != null) {
            entry.recoveries++;
            entry.lastRecoveryTick = tick;
        }
    }

    /** 记录一轮"应该存在但本轮没观测到"（玩家列表被摘的早期信号）。 */
    public void markMissing(UUID uuid) {
        Entry entry = entries.get(uuid);
        if (entry != null) {
            entry.lostRounds++;
        }
    }

    /**
     * 设置"应不应该存在"。只有合法离场（退服/踢出/换维度/重生清理）才置 {@code false}；
     * 重新登录/重生完成必须置回 {@code true}，否则该 UUID 会被永久当成"不该恢复"。
     */
    public void markExpected(UUID uuid, boolean expected, String reason) {
        if (uuid == null) {
            return;
        }
        Entry entry = entries.get(uuid);
        if (entry == null) {
            if (!expected) {
                return; // 没登记过又声明"不该存在"：无需建表
            }
            entry = new Entry(uuid, null, -1L);
            entries.put(uuid, entry);
        }
        entry.expected = expected;
        entry.leaveReason = expected ? "" : (reason == null ? "" : reason);
    }

    public boolean isExpected(UUID uuid) {
        Entry entry = uuid == null ? null : entries.get(uuid);
        return entry != null && entry.expected;
    }

    public Entry get(UUID uuid) {
        return uuid == null ? null : entries.get(uuid);
    }

    /** 当前应存在的 UUID 列表（快照；用于"玩家已不在 PlayerList，但权威表仍认为他该在"）。 */
    public List<UUID> expectedIds() {
        List<UUID> out = new ArrayList<>();
        for (Entry entry : entries.values()) {
            if (entry.expected) {
                out.add(entry.uuid);
            }
        }
        return out;
    }

    /** 全部记录（只读视图语义：调用方不要改 Entry）。 */
    public List<Entry> entries() {
        return new ArrayList<>(entries.values());
    }

    /** 合法离场、且最后观测时间早于 {@code olderThanTick} 的 UUID（清理用，防止表只增不减）。 */
    public List<UUID> departedIds(long olderThanTick) {
        List<UUID> out = new ArrayList<>();
        for (Entry entry : entries.values()) {
            if (!entry.expected && entry.lastSeenTick < olderThanTick) {
                out.add(entry.uuid);
            }
        }
        return out;
    }

    /** 取状态快照（恢复动作按它定位"最后合法位置"）。 */
    public Snapshot snapshot(UUID uuid) {
        Entry entry = uuid == null ? null : entries.get(uuid);
        if (entry == null) {
            return null;
        }
        return new Snapshot(entry.uuid, entry.dimension, entry.x, entry.y, entry.z,
                entry.pose, entry.lastValidTick, entry.expected);
    }

    public void forget(UUID uuid) {
        if (uuid != null) {
            entries.remove(uuid);
        }
    }

    public void clear() {
        entries.clear();
    }

    public int size() {
        return entries.size();
    }

    public String describe() {
        int expected = 0;
        int replacing = 0;
        int recoveries = 0;
        for (Entry entry : entries.values()) {
            if (entry.expected) {
                expected++;
            }
            replacing += entry.replacements;
            recoveries += entry.recoveries;
        }
        return "存在性权威表[登记=" + entries.size() + " 期望存在=" + expected
                + " 实例替换=" + replacing + " 恢复次数=" + recoveries + "]";
    }
}
