package cn.autoforged.star_sword_mod_1785589476.client;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.helper.SwordGuard;
import cn.autoforged.star_sword_mod_1785589476.selfguard.identity.IdentityGuardPolicy;
import cn.autoforged.star_sword_mod_1785589476.selfguard.identity.ObjectClassSwap;
import net.minecraft.client.player.LocalPlayer;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 客户端本地玩家对象身份守卫：把受保护玩家的实际类恢复到 {@link ManagedLocalPlayer}。
 *
 * <p>为什么客户端也要有这层：服务端的 {@code PlayerIdentityGuard} 只能修改
 * {@code ServerPlayer}。外部实现同样会在客户端把 {@code LocalPlayer} 换成
 * {@code DeathLocalPlayer}/{@code SafeLocalPlayer}，而子类覆写
 * {@code getHealth/isDeadOrDying/isAlive} 后，父类 Mixin/agent 注入不再执行。
 * 客户端 HUD 直接读 {@code getHealth()}，因此会显示 0 血。
 *
 * <p>限制：只处理受保护（{@link SwordGuard#isProtected}）的本地玩家；不保护非受保护玩家
 * 的正常死亡。每次客户端 tick 检查一次，外部若以更高频率重换类，仍是采样修复，不构成互斥。
 */
public final class LocalPlayerIdentityGuard {

    private static final AtomicLong REPAIRS = new AtomicLong();
    private static final AtomicLong FAILURES = new AtomicLong();
    private static volatile String lastError = "none";

    private LocalPlayerIdentityGuard() {
    }

    /** 实际类既不是原始 LocalPlayer 也不是我们的 ManagedLocalPlayer。 */
    public static boolean isForeign(LocalPlayer player) {
        if (player == null) {
            return false;
        }
        Class<?> actual = player.getClass();
        return actual != LocalPlayer.class && actual != ManagedLocalPlayer.class;
    }

    /**
     * 受保护本地玩家偏离 managed 时立即换回。
     *
     * @return true 表示本次执行了恢复（或已在 managed）
     */
    public static boolean repair(LocalPlayer player) {
        if (player == null || !SwordGuard.isProtected(player)) {
            return false;
        }
        Class<?> actual = player.getClass();
        if (actual == ManagedLocalPlayer.class) {
            return true;
        }
        IdentityGuardPolicy.LayoutCheck layout =
                IdentityGuardPolicy.checkLayout(actual, ManagedLocalPlayer.class, LocalPlayer.class);
        if (!layout.eligible()) {
            FAILURES.incrementAndGet();
            lastError = "layout:" + layout.reason();
            ModLog.defenseThrottled("client.identity.layout:" + safeKey(player), 20,
                    "客户端本地玩家身份恢复被拒绝", player,
                    "actual=" + actual.getName() + " reason=" + layout.reason());
            return false;
        }
        try {
            ObjectClassSwap.swap(player, ManagedLocalPlayer.class);
            if (player.getClass() != ManagedLocalPlayer.class) {
                FAILURES.incrementAndGet();
                lastError = "verify";
                ModLog.defenseThrottled("client.identity.verify:" + safeKey(player), 20,
                        "客户端本地玩家身份恢复校验失败", player,
                        "actual=" + player.getClass().getName());
                return false;
            }
            REPAIRS.incrementAndGet();
            ModLog.defenseThrottled("client.identity.repair:" + safeKey(player), 20,
                    "客户端本地玩家身份恢复", player,
                    "from=" + actual.getName() + " to=" + ManagedLocalPlayer.class.getName());
            return true;
        } catch (Throwable failure) {
            FAILURES.incrementAndGet();
            String reason = failure instanceof ObjectClassSwap.SwapException
                    ? failure.getMessage() : failure.getClass().getSimpleName();
            lastError = "swap:" + reason;
            ModLog.defenseThrottled("client.identity.fail:" + safeKey(player), 20,
                    "客户端本地玩家身份恢复失败", player,
                    "actual=" + actual.getName() + " reason=" + reason);
            return false;
        }
    }

    public static long repairCount() {
        return REPAIRS.get();
    }

    public static long failureCount() {
        return FAILURES.get();
    }

    public static String lastError() {
        return lastError;
    }

    private static String safeKey(LocalPlayer player) {
        try {
            return player.getUUID().toString();
        } catch (Throwable ignored) {
            return Integer.toHexString(System.identityHashCode(player));
        }
    }
}
