package cn.autoforged.star_sword_mod_1785589476.helper;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>E6 字段写闸门（native FieldModification watch）的 Java 侧登记表</b>。
 *
 * <h2>解决的缺口（防御设计稿 §5.3 的关键结论）</h2>
 * <p>{@code Entity.removalReason} / {@code Entity.levelCallback} 是 private 字段，<b>没有方法边界</b>：
 * 对手用 {@code Field.set} / {@code Unsafe} / {@code MethodHandle} 直写时，Mixin 与 java agent 都拦不住。
 * 唯一能在"写发生的那一刻"介入的是 JVMTI {@code FieldModification}（native 侧 {@code ss_fieldwatch.c}）。
 * 本类只做两件事：
 * <ol>
 *   <li><b>提供受保护对象集合</b>：native 的 {@code fieldguard=} 周期调用 {@link #watchedEntities()}，
 *       拿到的对象会被 arm（打 JVMTI watch），字段被写时由 native 侧立即回写；</li>
 *   <li><b>接收恢复回调</b>：native 的 {@code fieldreport=} 在每次回写后调用
 *       {@link #noteNativeRestore(String)}，让 {@code /starsword scope} 能显示"原生回写了几次"。</li>
 * </ol>
 *
 * <h2>为什么用"引用身份"集合</h2>
 * <p>受保护玩家就是"当前会话的实体实例"。用 {@link IdentityHashMap} 语义（{@code ==}）而不是
 * {@code equals}：玩家重生/换维度会换实例，旧壳不该继续 arm；{@link Entity#equals} 也不代表同一实体。
 *
 * <h2>安全</h2>
 * <ul>
 *   <li>只登记服务端受保护玩家（由看门狗在 {@code CONSISTENT} / 恢复验证通过后 arm）；</li>
 *   <li>退服/合法离场/停机必须 {@link #disarm}/{@link #clearAll}，否则 native 侧会持有全局引用；</li>
 *   <li>本类不做任何恢复动作，只登记与计数；恢复由 native 完成（逻辑不散在两边）。</li>
 * </ul>
 *
 * <p>开关：{@code -Dstar_sword.defense.fieldGuard=false} 关闭登记（native 侧自然 arm 不到对象）。
 */
public final class NativeFieldGuard {

    private static final String PROP_ENABLED = "star_sword.defense.fieldGuard";
    private static final boolean ENABLED = truthy(System.getProperty(PROP_ENABLED, "true"));

    /** 受保护对象集合（引用身份语义）。 */
    private static final Set<Entity> WATCHED = Collections.synchronizedSet(
            Collections.newSetFromMap(new IdentityHashMap<>()));

    private static final AtomicLong NATIVE_RESTORES = new AtomicLong();
    private static final AtomicLong NATIVE_BACKUPS = new AtomicLong();

    private NativeFieldGuard() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    private static boolean truthy(String raw) {
        if (raw == null) {
            return false;
        }
        String v = raw.trim();
        return v.equalsIgnoreCase("true") || v.equalsIgnoreCase("1") || v.equalsIgnoreCase("yes")
                || v.equalsIgnoreCase("on");
    }

    /** 把受保护玩家登记给 native（幂等；同一实例重复调用无副作用）。 */
    public static void arm(Entity entity) {
        if (!ENABLED || entity == null) {
            return;
        }
        WATCHED.add(entity);
    }

    /** 撤销登记（退服/合法离场/不再受保护）。 */
    public static void disarm(Entity entity) {
        if (entity == null) {
            return;
        }
        WATCHED.remove(entity);
    }

    public static void clearAll() {
        WATCHED.clear();
    }

    /**
     * native {@code fieldguard=} 调用的入口（<b>agent 线程</b>）：
     * 返回当前受保护对象数组。返回快照，调用方（native）负责在对象不再出现时删除全局引用。
     */
    public static Object[] watchedEntities() {
        if (!ENABLED) {
            return new Object[0];
        }
        synchronized (WATCHED) {
            List<Object> out = new ArrayList<>(WATCHED.size());
            for (Entity entity : WATCHED) {
                if (entity != null) {
                    out.add(entity);
                }
            }
            return out.toArray();
        }
    }

    /**
     * native {@code fieldreport=} 调用的入口（<b>写字段的那个线程</b>，通常就是游戏主线程）：
     * 只做计数 + 限频日志，不触碰世界状态。
     */
    public static void noteNativeRestore(String field) {
        long total = NATIVE_RESTORES.incrementAndGet();
        ModLog.logThrottled("NativeFieldGuard.restore", ModLog.TICK_INTERVAL, ModLog.DEFENSE,
                "NativeFieldGuard[层=native字段闸门] 原生侧回写了受保护玩家的字段写 | 字段=" + field
                        + " 累计=" + total);
    }

    /**
     * native {@code fieldbackup=} 调用的入口（<b>agent 线程</b>，周期 5s 级）：
     * 把 native 侧独立持有的受保护实例集合灌回 Java（抗"对手清空 Java 侧表"）。
     *
     * <p>只恢复"仍是真实在线会话"的玩家（连接在且 PlayerList 认它），避免把已退服/已换实例的旧壳复活；
     * 同时重新 arm，保证 native 下一轮 fieldguard 又能看到它。
     */
    public static void noteNativeBackup(Object[] entities) {
        if (!ENABLED || entities == null || entities.length == 0) {
            return;
        }
        int restored = 0;
        for (Object candidate : entities) {
            if (!(candidate instanceof ServerPlayer player)) {
                continue;
            }
            try {
                if (player.connection == null || !player.connection.connection.isConnected()) {
                    continue;
                }
                if (player.serverLevel().getServer() == null
                        || player.serverLevel().getServer().getPlayerList().getPlayer(player.getUUID()) != player) {
                    continue;
                }
            } catch (Throwable ignored) {
                continue;
            }
            ExistenceAuthority.recoverFromNative(player);
            if (WATCHED.add(player)) {
                restored++;
            }
        }
        if (restored > 0) {
            long total = NATIVE_BACKUPS.incrementAndGet();
            ModLog.logThrottled("NativeFieldGuard.backup", ModLog.TICK_INTERVAL, ModLog.DEFENSE,
                    "NativeFieldGuard[层=原生备份] native 侧把受保护实例灌回 Java（抗表被清） | 恢复="
                            + restored + " 累计批次=" + total);
        }
    }

    public static long nativeRestores() {
        return NATIVE_RESTORES.get();
    }

    public static int armedCount() {
        return WATCHED.size();
    }

    /** 一行摘要（{@code /starsword scope} / {@code agent status} 用）。 */
    public static String describe() {
        return "native字段闸门[启用=" + ENABLED + " 已登记=" + armedCount()
                + " 原生回写=" + nativeRestores() + " 原生灌回批次=" + NATIVE_BACKUPS.get() + "]";
    }

    /** 停机清理（native 侧下次同步会 disarm 全部）。 */
    public static void clearTransientState() {
        clearAll();
    }
}
