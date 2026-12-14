package cn.autoforged.star_sword_mod_1785589476.selfguard.identity;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.helper.RawState;
import cn.autoforged.star_sword_mod_1785589476.helper.SwordGuard;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerPlayer;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 玩家对象身份守卫（服务端适配层）。
 *
 * <p><b>固定开启，不提供档位修改</b>：没有 off/report/repair 开关，也没有可切换的系统属性。
 * <ul>
 *   <li>只读观察受保护玩家的实际类与 {@code SynchedEntityData} 实际类，按状态变化记日志；</li>
 *   <li>只要受保护玩家的实际类偏离 {@link ManagedServerPlayer}（exact {@code ServerPlayer} 或任意
 *       foreign 子类），每个 tick 立即恢复到 managed 子类；不设次数预算；</li>
 *   <li>目标 managed 必须无实例字段且布局一致；失败只记录/限频告警，下一 tick 继续尝试。</li>
 * </ul>
 *
 * <p>不碰客户端 LocalPlayer（单独设计）；不把本能力当作 MPatch/JCplrMsg 的解决方案。
 */
public final class PlayerIdentityGuard {

    private static final Map<String, String> LAST_OBSERVATION = new ConcurrentHashMap<>();

    private static final AtomicLong CHECKED = new AtomicLong();
    private static final AtomicLong EXACT = new AtomicLong();
    private static final AtomicLong MANAGED = new AtomicLong();
    private static final AtomicLong FOREIGN = new AtomicLong();
    private static final AtomicLong ENTITY_DATA_FOREIGN = new AtomicLong();
    private static final AtomicLong REPAIR_OK = new AtomicLong();
    private static final AtomicLong REPAIR_FAILED = new AtomicLong();
    private static final AtomicLong RESTORE_OK = new AtomicLong();
    private static final AtomicLong RESTORE_FAILED = new AtomicLong();

    private static volatile String lastEvent = "none";
    private static volatile String lastError = "none";

    private PlayerIdentityGuard() {
    }

    /** 由服务端玩家 tick 每 tick 调用（固定开启；内部先判保护态）。 */
    public static void serverTick(ServerPlayer player) {
        if (player == null) {
            return;
        }
        try {
            if (!SwordGuard.isProtected(player)) {
                return;
            }
            Class<?> actualClass = player.getClass();
            SynchedEntityData data = RawState.dataOf(player);
            Class<?> dataClass = data == null ? null : data.getClass();
            IdentityGuardPolicy.Decision decision = IdentityGuardPolicy.evaluate(
                    actualClass, ServerPlayer.class, ManagedServerPlayer.class,
                    dataClass, SynchedEntityData.class, true, false);
            if (decision.skipped()) {
                return;
            }

            CHECKED.incrementAndGet();
            switch (decision.state()) {
                case EXACT_BASE -> EXACT.incrementAndGet();
                case MANAGED -> MANAGED.incrementAndGet();
                case FOREIGN_SUBCLASS -> FOREIGN.incrementAndGet();
                default -> {
                    // LOCAL_PLAYER/UNKNOWN：只计数 checked
                }
            }
            if (decision.entityDataForeign()) {
                ENTITY_DATA_FOREIGN.incrementAndGet();
            }
            lastEvent = decision.logLine();
            observeOnChange(player, decision);

            if (decision.action() == IdentityGuardPolicy.Action.SWAP_TO_MANAGED) {
                attemptRepair(player, decision);
            }
        } catch (Throwable failure) {
            String message = failure.getClass().getSimpleName()
                    + (failure.getMessage() == null ? "" : ":" + failure.getMessage());
            lastError = message;
            try {
                ModLog.defenseThrottled("identity.error:" + System.identityHashCode(player),
                        600, "身份守卫异常", player, "identity.error error=" + message);
            } catch (Throwable ignored) {
                // 日志失败绝不影响 tick
            }
        }
    }

    private static void observeOnChange(ServerPlayer player, IdentityGuardPolicy.Decision decision) {
        String key = playerKey(player);
        String fingerprint = decision.logLine();
        String previous = LAST_OBSERVATION.put(key, fingerprint);
        if (fingerprint != null && !fingerprint.equals(previous)) {
            ModLog.defense("身份观察", player, fingerprint);
        }
    }

    private static void attemptRepair(ServerPlayer player, IdentityGuardPolicy.Decision decision) {
        Class<?> actualClass = player.getClass();
        if (actualClass == ManagedServerPlayer.class) {
            return;
        }
        String playerKey = playerKey(player);
        if (!ServerPlayer.class.isAssignableFrom(actualClass)) {
            REPAIR_FAILED.incrementAndGet();
            lastEvent = "identity.repair.failed stage=precheck reason=source-not-serverplayer";
            ModLog.defenseThrottled("identity.repair.failed:" + playerKey, 20,
                    "身份修复失败", player, lastEvent);
            return;
        }
        IdentityGuardPolicy.LayoutCheck layout = IdentityGuardPolicy.checkLayout(
                actualClass, ManagedServerPlayer.class, ServerPlayer.class);
        if (!layout.eligible()) {
            REPAIR_FAILED.incrementAndGet();
            lastEvent = "identity.repair.failed stage=layout reason=" + layout.reason();
            ModLog.defenseThrottled("identity.repair.failed:" + playerKey, 20,
                    "身份修复失败", player, lastEvent);
            return;
        }
        ObjectClassSwap.Token token;
        try {
            token = ObjectClassSwap.swap(player, ManagedServerPlayer.class);
        } catch (Throwable failure) {
            REPAIR_FAILED.incrementAndGet();
            String reason = failure instanceof ObjectClassSwap.SwapException
                    ? failure.getMessage() : failure.getClass().getSimpleName();
            lastEvent = "identity.repair.failed stage=swap reason=" + safe(reason);
            ModLog.defenseThrottled("identity.repair.failed:" + playerKey, 20,
                    "身份修复失败", player, lastEvent);
            return;
        }

        if (player.getClass() != ManagedServerPlayer.class) {
            REPAIR_FAILED.incrementAndGet();
            lastEvent = "identity.repair.failed stage=verify reason=class-mismatch action=restore";
            ModLog.defenseThrottled("identity.repair.failed:" + playerKey, 20,
                    "身份修复失败", player, lastEvent);
            try {
                ObjectClassSwap.restore(player, token);
                RESTORE_OK.incrementAndGet();
                lastEvent = "identity.repair.restore ok=1 reason=verify-failed";
                ModLog.defenseThrottled("identity.repair.restore:" + playerKey, 20,
                        "身份修复恢复", player, lastEvent);
            } catch (Throwable restoreFailure) {
                RESTORE_FAILED.incrementAndGet();
                String reason = restoreFailure.getMessage() == null
                        ? restoreFailure.getClass().getSimpleName() : restoreFailure.getMessage();
                lastEvent = "identity.repair.restore ok=0 reason=" + safe(reason);
                ModLog.defenseThrottled("identity.repair.restore:" + playerKey, 20,
                        "身份修复恢复失败", player, lastEvent);
            }
            return;
        }

        REPAIR_OK.incrementAndGet();
        lastEvent = "identity.repair.ok from=" + actualClass.getName()
                + " to=" + ManagedServerPlayer.class.getName()
                + " reason=" + decision.reason();
        ModLog.defenseThrottled("identity.repair.ok:" + playerKey, 20,
                "身份修复", player, lastEvent);
    }

    private static String playerKey(ServerPlayer player) {
        try {
            return player.getUUID().toString();
        } catch (Throwable ignored) {
            return Integer.toHexString(System.identityHashCode(player));
        }
    }

    /**
     * 状态行（供 {@code /starsword agent status} 通过反射读取；不加载额外类）。
     */
    public static String statusLine() {
        return "enabled=1 fixed=1"
                + " checked=" + CHECKED.get()
                + " exact=" + EXACT.get()
                + " managed=" + MANAGED.get()
                + " foreign=" + FOREIGN.get()
                + " entityDataForeign=" + ENTITY_DATA_FOREIGN.get()
                + " repairOk=" + REPAIR_OK.get()
                + " repairFailed=" + REPAIR_FAILED.get()
                + " restoreOk=" + RESTORE_OK.get()
                + " restoreFailed=" + RESTORE_FAILED.get()
                + " last=" + safe(lastEvent)
                + " lastError=" + safe(lastError);
    }

    private static String safe(String value) {
        if (value == null || value.isBlank()) {
            return "none";
        }
        String oneLine = value.replace('\r', ' ').replace('\n', ' ').trim();
        return oneLine.length() <= 180 ? oneLine : oneLine.substring(0, 180) + "…";
    }
}
