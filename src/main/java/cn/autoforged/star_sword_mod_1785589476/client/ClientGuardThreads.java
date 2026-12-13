package cn.autoforged.star_sword_mod_1785589476.client;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import net.minecraft.client.Minecraft;
import net.minecraftforge.common.MinecraftForge;

/**
 * 我方关键线程 + 监听自愈（只操作我方类）。
 *
 * <p>对手 engage 会摘外来监听、并在 1.2 秒后杀"看起来是外来"的线程。这里：
 * <ul>
 *   <li>维持一个明确的 daemon 线程 {@code starsword-client-guard}；被杀了由 panic 或 tick 重建；</li>
 *   <li>{@link ClientGuardSentinel} 的 tick 时间戳超过 {@link #STALE_MS} 没前进 ⇒ 判定监听被摘，
 *       由我们<b>自己</b>重新 {@code register} 我方类（不调用任何对方 restore API）。</li>
 * </ul>
 */
public final class ClientGuardThreads {

    private static final long STALE_MS = 3_000L;
    private static final long TICK_MS = 1_000L;

    private static volatile Thread guardThread;
    private static volatile boolean sentinelRegistered;

    private ClientGuardThreads() {
    }

    /** 确保线程与探针监听都在（幂等）。 */
    public static void ensureAlive() {
        ensureSentinelRegistered();
        Thread existing = guardThread;
        if (existing != null && existing.isAlive()) {
            return;
        }
        synchronized (ClientGuardThreads.class) {
            existing = guardThread;
            if (existing != null && existing.isAlive()) {
                return;
            }
            Thread thread = new Thread(ClientGuardThreads::loop, "starsword-client-guard");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY);
            thread.start();
            guardThread = thread;
            ModLog.defense("deathtrap.thread.start name=starsword-client-guard", null, "");
        }
    }

    public static boolean alive() {
        Thread thread = guardThread;
        return thread != null && thread.isAlive();
    }

    /**
     * 只在"探针已静默"时重注册，避免重复监听。
     *
     * @return true 表示确实执行了重注册
     */
    public static boolean repairIfSilent(String reason) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        long last = ClientGuardSentinel.lastTickMillis();
        if (last != 0L && now - last < STALE_MS) {
            return false;
        }
        reRegister(now, reason);
        return true;
    }

    private static void reRegister(long now, String reason) {
        int ok = 0;
        try {
            MinecraftForge.EVENT_BUS.register(ModClientForgeEvents.class);
            ok++;
        } catch (Throwable ignored) {
        }
        try {
            MinecraftForge.EVENT_BUS.register(ClientGuardSentinel.class);
            ok++;
            sentinelRegistered = true;
        } catch (Throwable ignored) {
        }
        // 给刚注册的监听一个宽限期，避免同一秒内重复注册。
        ClientGuardSentinel.noteTick(now);
        ModLog.defense("deathtrap.reregister reason=" + reason + " listeners=" + ok, null, "");
    }

    private static void ensureSentinelRegistered() {
        if (sentinelRegistered) {
            return;
        }
        synchronized (ClientGuardThreads.class) {
            if (sentinelRegistered) {
                return;
            }
            try {
                MinecraftForge.EVENT_BUS.register(ClientGuardSentinel.class);
                sentinelRegistered = true;
            } catch (Throwable ignored) {
                // 下一次 ensureAlive 再试
            }
        }
    }

    private static void loop() {
        while (true) {
            try {
                Thread.sleep(TICK_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                repairIfSilent("watchdog");
            } catch (Throwable ignored) {
                // 自愈失败不能拖垮线程
            }
        }
    }
}
