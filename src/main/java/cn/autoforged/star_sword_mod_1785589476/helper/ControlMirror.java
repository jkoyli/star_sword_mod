package cn.autoforged.star_sword_mod_1785589476.helper;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.server.ServerLifecycleHooks;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * <b>1-3 控制面镜像</b>：把 native 权威控制表（{@code mechanic.state.tsv}）的变化推到
 * Java 执行层。
 *
 * <p>数据方向固定为 native → Java：{@link #onSnapshot} 只调用
 * {@link MechanicRegistry#applyControlBool} / {@link MechanicRegistry#applyControlNumber}，
 * 不会回调 {@code ctrl.set}，所以不会形成命令自激。面板的显式改档仍走
 * {@code MechanicRegistry.set}，由它同时写 native 与 Java。
 *
 * <p><b>启动值合并（不让编译期默认静默覆盖 -D/NBT）：</b>
 * <ul>
 *   <li>native 条目的 {@code by=default} 表示“本进程还没显式设置过它”。第一次快照时，
 *       全局项用 Java 当前值（可能来自 {@code -D}）灌回 native，玩家项保留 NBT/既有执行值；</li>
 *   <li>玩家登录后，在 NBT 回填完成时若 native 仍是 {@code by=default}，把该玩家的当前值
 *       灌入 native 表（native 表是全局表，按已确认的 D1 语义从此可覆盖其他玩家）；</li>
 *   <li>一旦 native 被显式写入（面板/命令/手工表，{@code by!=default}），它重新成为权威值。</li>
 * </ul>
 *
 * <p><b>线程：</b>dump 回调来自 {@code star-sword-ctrl} 守护线程。凡是会写玩家 NBT、
 * 发同步包或改运行期静态表的动作，统一投递到服务端主线程（{@link MinecraftServer#execute}）；
 * 没有服务端实例时（离线/极早期）只应用线程安全的全局项，玩家项留待登录路径。
 */
public final class ControlMirror {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static final AtomicBoolean FIRST_SNAPSHOT = new AtomicBoolean(true);
    /** 最近一次看到的 native 值（含 by），用于只处理变化项。 */
    private static final Map<String, String> LAST_SEEN = new ConcurrentHashMap<>();
    private static final Set<String> UNKNOWN_LOGGED = ConcurrentHashMap.newKeySet();

    private record Change(String id, boolean numeric, boolean boolValue, double numberValue) {
    }

    private ControlMirror() {
    }

    /** 幂等安装：注册 dump 监听者，并启动后台轮询（不要求状态文件此刻已存在）。 */
    public static void install() {
        if (!INSTALLED.compareAndSet(false, true)) {
            return;
        }
        CtrlPlane.addListener(ControlMirror::onSnapshot);
        CtrlPlane.startPolling();
        // 如果监听安装前已经拿到过一次快照（例如启动顺序变化），补应用一次。
        CtrlPlane.Snapshot current = CtrlPlane.snapshot();
        if (current != null && CtrlPlane.isNative()) {
            onSnapshot(current);
        }
    }

    /**
     * 玩家登录/NBT 回填后调用。
     *
     * <p>native 显式设置（by!=default）覆盖该玩家；native 仍是默认时，先保留玩家 NBT 值，
     * 并把该值灌入 native 表，之后由 dump 路径统一生效。
     */
    public static void applyToPlayer(Player player) {
        if (player == null) {
            return;
        }
        CtrlPlane.Snapshot snapshot = CtrlPlane.snapshot();
        if (snapshot == null || !CtrlPlane.isNative()) {
            return;
        }
        for (MechanicRegistry.Def def : MechanicRegistry.all()) {
            CtrlPlane.Item item = snapshot.item(def.id);
            if (item == null) {
                continue;
            }
            try {
                if (isDefaultBy(item)) {
                    seedPlayerDefault(player, def, item);
                    continue;
                }
                if (def.isNumeric()) {
                    if (!item.isBool()) {
                        MechanicRegistry.applyControlNumber(player, def.id, item.number());
                    }
                } else if (item.isBool()) {
                    MechanicRegistry.applyControlBool(player, def.id, item.bool());
                }
            } catch (Throwable throwable) {
                ModLog.log(ModLog.AGENT, "control.mirror.player.fail id=" + def.id
                        + " error=" + throwable.getClass().getSimpleName());
            }
        }
    }

    private static synchronized void onSnapshot(CtrlPlane.Snapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        boolean first = FIRST_SNAPSHOT.compareAndSet(true, false);
        List<Change> changes = new ArrayList<>();
        for (MechanicRegistry.Def def : MechanicRegistry.all()) {
            CtrlPlane.Item item = snapshot.item(def.id);
            if (item == null) {
                continue;
            }
            String key = stateKey(item);
            String previous = LAST_SEEN.put(def.id, key);
            if (key.equals(previous)) {
                continue;
            }
            boolean defaultBy = isDefaultBy(item);
            if (first && defaultBy) {
                // 首次快照的编译期默认值不是“操作者决策”：全局项用 Java 当前值灌回 native，
                // 玩家项先保留 NBT/既有执行值，等玩家登录时再灌入。
                if (!def.isPlayerScoped()) {
                    seedGlobalDefault(def, item);
                }
                continue;
            }
            if (def.isNumeric()) {
                if (!item.isBool()) {
                    changes.add(new Change(def.id, true, false, item.number()));
                }
            } else if (item.isBool()) {
                changes.add(new Change(def.id, false, item.bool(), 0.0D));
            }
        }
        for (String id : snapshot.items().keySet()) {
            if (MechanicRegistry.byId(id) == null && UNKNOWN_LOGGED.add(id)) {
                ModLog.log(ModLog.AGENT, "control.mirror.unknown id=" + id + " action=skip");
            }
        }
        if (changes.isEmpty()) {
            return;
        }
        Runnable apply = () -> applyChanges(changes, snapshot.pid);
        // dump 线程不能直接写玩家 NBT/发同步包：有服务端实例时统一切到主线程。
        MinecraftServer server = currentServer();
        if (server == null) {
            apply.run();
        } else {
            try {
                server.execute(apply);
            } catch (Throwable throwable) {
                ModLog.log(ModLog.AGENT, "control.mirror.schedule.fail error="
                        + throwable.getClass().getSimpleName() + " n=" + changes.size());
            }
        }
    }

    private static void applyChanges(List<Change> changes, long pid) {
        int applied = 0;
        for (Change change : changes) {
            try {
                if (change.numeric()) {
                    MechanicRegistry.applyControlNumber(change.id(), change.numberValue());
                } else {
                    MechanicRegistry.applyControlBool(change.id(), change.boolValue());
                }
                applied++;
                ModLog.log(ModLog.AGENT, "control.mirror id=" + change.id()
                        + " value=" + (change.numeric() ? Double.toString(change.numberValue())
                        : (change.boolValue() ? "1" : "0"))
                        + " pid=" + pid + " thread=" + Thread.currentThread().getName());
            } catch (Throwable throwable) {
                ModLog.log(ModLog.AGENT, "control.mirror.fail id=" + change.id()
                        + " error=" + throwable.getClass().getSimpleName());
            }
        }
        if (applied > 0) {
            ModLog.log(ModLog.AGENT, "control.mirror.applied n=" + applied + " pid=" + pid);
        }
    }

    private static void seedGlobalDefault(MechanicRegistry.Def def, CtrlPlane.Item item) {
        if (def.isPlayerScoped() || def.isNumeric() || def.globalGetter == null
                || !item.isBool()) {
            return;
        }
        try {
            boolean javaValue = def.globalGetter.getAsBoolean();
            if (javaValue != item.bool()) {
                CtrlPlane.setBool(def.id, javaValue);
                ModLog.log(ModLog.AGENT, "control.mirror.seed id=" + def.id
                        + " source=java value=" + (javaValue ? "1" : "0")
                        + " native=" + (item.bool() ? "1" : "0"));
            }
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "control.mirror.seed.fail id=" + def.id
                    + " error=" + throwable.getClass().getSimpleName());
        }
    }

    private static void seedPlayerDefault(Player player, MechanicRegistry.Def def,
                                          CtrlPlane.Item item) {
        if (!def.isPlayerScoped()) {
            return;
        }
        try {
            if (def.isNumeric()) {
                if (item.isBool()) {
                    return;
                }
                double current = MechanicPlayerState.getNumber(player, def.id);
                if (!Double.isFinite(current)) {
                    return;
                }
                current = Math.max(def.numMin, Math.min(def.numMax, current));
                if (Double.compare(current, item.number()) != 0) {
                    CtrlPlane.setNumber(def.id, current);
                    ModLog.log(ModLog.AGENT, "control.mirror.seed id=" + def.id
                            + " source=nbt value=" + current + " native=" + item.number());
                }
            } else {
                if (!item.isBool()) {
                    return;
                }
                boolean current = MechanicPlayerState.get(player, def.id);
                if (current != item.bool()) {
                    CtrlPlane.setBool(def.id, current);
                    ModLog.log(ModLog.AGENT, "control.mirror.seed id=" + def.id
                            + " source=nbt value=" + (current ? "1" : "0")
                            + " native=" + (item.bool() ? "1" : "0"));
                }
            }
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "control.mirror.seed.fail id=" + def.id
                    + " error=" + throwable.getClass().getSimpleName());
        }
    }

    private static boolean isDefaultBy(CtrlPlane.Item item) {
        if (item == null || item.by == null || item.by.isBlank()) {
            return true;
        }
        return "default".equalsIgnoreCase(item.by.trim());
    }

    private static MinecraftServer currentServer() {
        try {
            return ServerLifecycleHooks.getCurrentServer();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String stateKey(CtrlPlane.Item item) {
        return (item.isBool() ? "b:" + (item.bool() ? "1" : "0")
                : "n:" + item.number()) + "|by:" + item.by;
    }

    /** 测试隔离：清掉“已见值”缓存（不卸载监听者）。 */
    public static void resetForTest() {
        LAST_SEEN.clear();
        UNKNOWN_LOGGED.clear();
        FIRST_SNAPSHOT.set(true);
    }
}
