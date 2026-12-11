package starsword.selftest;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * E6 字段写闸门自测夹具（中性类名，无任何目标模组信息）。
 *
 * <p>模拟"受保护实体"：
 * <ul>
 *   <li>{@code payload} 是要被 watch 的私有对象字段（对应 removalReason/levelCallback 那类字段）；</li>
 *   <li>{@link #watchedEntities()} 是给 native 侧的"受保护对象来源"（fieldguard= 声明）；</li>
 *   <li>{@link #noteNativeRestore(String)} 是 native 回写后的回调（fieldreport= 声明），只计数；</li>
 *   <li>{@link #writePayload(Object)} 用<b>字节码字段写</b>（PUT）触发 JVMTI FieldModification 事件。</li>
 * </ul>
 */
public final class FWTarget {

    private Object payload;

    private static final List<FWTarget> WATCHED = new ArrayList<>();
    private static final AtomicLong RESTORES = new AtomicLong();
    private static final AtomicLong BACKUPS = new AtomicLong();

    public FWTarget(String name) {
        this.payload = null;
    }

    public static void register(FWTarget target) {
        synchronized (WATCHED) {
            WATCHED.add(target);
        }
    }

    /** native fieldguard= 调用：返回当前受保护对象数组。 */
    public static Object[] watchedEntities() {
        synchronized (WATCHED) {
            return WATCHED.toArray();
        }
    }

    /** native fieldreport= 调用：每次回写成功计数一次。 */
    public static void noteNativeRestore(String field) {
        RESTORES.incrementAndGet();
    }

    public static long restores() {
        return RESTORES.get();
    }

    /** 模拟"Java 侧受保护集合被对手清空"：自测里调用它然后断言 native 的 fieldbackup 把它灌回来。 */
    public static void clearRegistry() {
        synchronized (WATCHED) {
            WATCHED.clear();
        }
    }

    /**
     * native {@code fieldbackup=} 调用（agent 线程，周期级）：native 独立持有的受保护实例灌回 Java。
     * 自测里直接重新登记回来（真实实现是 NativeFieldGuard.noteNativeBackup）。
     */
    public static void backup(Object[] entities) {
        BACKUPS.incrementAndGet();
        if (entities == null) {
            return;
        }
        try {
            synchronized (WATCHED) {
                for (Object candidate : entities) {
                    if (candidate instanceof FWTarget target && !containsIdentity(WATCHED, target)) {
                        WATCHED.add(target);
                    }
                }
            }
        } catch (Throwable t) {
            System.err.println("BACKUP EXCEPTION: " + t);
            t.printStackTrace();
        }
    }

    private static boolean containsIdentity(List<FWTarget> list, FWTarget probe) {
        for (FWTarget candidate : list) {
            if (candidate == probe) {
                return true;
            }
        }
        return false;
    }

    public static long backups() {
        return BACKUPS.get();
    }

    /** 模拟攻击侧直写字段（字节码 PUT → FieldModification 事件）。 */
    public void writePayload(Object value) {
        this.payload = value;
    }

    /**
     * 读取 payload。**必须是 synchronized**：自测里用忙等轮询该 getter 测量回写延迟，
     * 非同步的简单 getter 会被 JIT 做循环不变量提升（把 load 提到循环外），
     * 导致"字段其实已被回写但 Java 侧一直读到旧值"的假失败（实测踩过）。
     */
    public synchronized Object readPayload() {
        return payload;
    }
}
