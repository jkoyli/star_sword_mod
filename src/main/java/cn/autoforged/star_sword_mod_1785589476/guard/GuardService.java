package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.helper.AgentStatus;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;

/**
 * <b>P4 常驻拦截面调度</b>：只启动我们自己的 daemon 线程，登记 E4/E5，接日志与状态。
 *
 * <p>真正的 hook（JVMTI 47 槽 / 注入 API / SwapBuffers）由 native 侧安装；本类不假装安装。
 * 默认 report 档只统计，不做破坏性动作。
 */
public final class GuardService {

    public static final String THREAD_NAME = "star-sword-guards";
    public static final long PERIOD_MS = 5_000L;

    private static volatile Thread worker;
    private static volatile boolean running;
    private static volatile long ticks;
    private static volatile long lastTickAt;

    private GuardService() {
    }

    public static synchronized void startGlobal() {
        if (running) {
            return;
        }
        registerSelf();
        running = true;
        Thread thread = new Thread(GuardService::loop, THREAD_NAME);
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        worker = thread;
        SelfExempt.registerSelfThread(thread);
        thread.start();
        ModLog.log(ModLog.AGENT, "guards.start periodMs=" + PERIOD_MS + " " + statusLine());
    }

    private static void registerSelf() {
        try {
            SelfExempt.registerSelfThread(Thread.currentThread());
            java.nio.file.Path self = SelfExempt.selfJar();
            if (self != null) {
                SelfExempt.registerSelfPath(self);
            }
            // 内嵌 DLL 解压路径：启动期由 NativeChannel 生成；这里登记常见解压根。
            SelfExempt.registerSelfPath(java.nio.file.Path.of(
                    System.getProperty("java.io.tmpdir", "."), "starsword_jvmti.dll"));
        } catch (Throwable ignored) {
            // 登记失败不阻断；E1/E3 仍可用。
        }
    }

    private static void loop() {
        while (running) {
            try {
                tick();
            } catch (Throwable error) {
                ModLog.log(ModLog.AGENT, "guards.tick.error " + error.getClass().getSimpleName());
            }
            try {
                Thread.sleep(PERIOD_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void tick() {
        ticks++;
        lastTickAt = System.currentTimeMillis();
        // F2：每 5s 扫一次服务表；enforce 时通过 ModLauncher 适配器真正摘掉未授权条目。
        try {
            GuardSupport.Mode mode = GuardSupport.policyMode(
                    "serviceGuard", GuardSupport.Mode.REPORT);
            Plan plan = ServiceTableGuard.scanGlobal(mode == GuardSupport.Mode.ENFORCE
                    ? ServiceTableGuard.Mode.ENFORCE : ServiceTableGuard.Mode.REPORT);
            if (mode == GuardSupport.Mode.ENFORCE) {
                ServiceTableAdapter.removeUnauthorized(plan);
            }
        } catch (Throwable ignored) {
            // fail-open
        }
        // 4-1：F4/F6/F7 生产扫描（report 档只计数/落盘，不改字节）；ThreadGuard 默认 off。
        try {
            GuardProbe.tick();
        } catch (Throwable ignored) {
            // fail-open：扫描异常不阻断守卫线程
        }
        // 状态汇总只读；enforce 动作由各 guard 在真实入口执行。
        if (ticks == 1 || ticks % 12 == 0) {
            ModLog.log(ModLog.AGENT, "guards.status " + statusLine());
        }
        // 4-1：计数始终落盘（不依赖 ModLog 开关），report 档也有证据；每 tick 覆盖写。
        writeStatusFile();
    }

    /** 4-1：把一行状态写入 logs/star_sword_guards.status（始终落盘，发布版 ModLog 静默也可读）。 */
    private static void writeStatusFile() {
        try {
            java.nio.file.Path gameDir =
                    cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore.resolveGameDir();
            java.nio.file.Path file = gameDir.resolve("logs").resolve("star_sword_guards.status");
            java.nio.file.Path parent = file.getParent();
            if (parent != null) {
                java.nio.file.Files.createDirectories(parent);
            }
            String line = "at=" + System.currentTimeMillis() + " " + statusLine() + "\n";
            java.nio.file.Files.writeString(file, line,
                    java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                    java.nio.file.StandardOpenOption.WRITE);
        } catch (Throwable ignored) {
            // 状态落盘失败不影响守卫运行
        }
    }

    /** 给 {@code agent status} 的一行。 */
    public static String statusLine() {
        return "guards: ticks=" + ticks + " last=" + lastTickAt
                + " event={" + EventGate.describe() + "}"
                + " service={" + summary(ServiceTableGuard.status()) + "}"
                + " inject={" + InjectGuard.status() + "}"
                + " lib={" + LibGuard.status() + "}"
                + " thread={" + summary(ThreadGuard.status()) + "}"
                + " render={" + RenderGuard.status() + "}"
                + " fallback={" + InstrumentationFallback.status() + "}"
                + " jvmti={" + JvmtiLock.describe() + "}"
                + " probe={" + GuardProbe.status() + "}"
                + " serviceEnforceRemoved=" + ServiceTableAdapter.removedTotal()
                + " attachguard={" + AgentStatus.attachGuardSummary() + "}"
                + " native=not-installed decisionOnly=true";
    }

    private static String summary(String raw) {
        if (raw == null) {
            return "";
        }
        String line = raw.replace('\n', ' ').trim();
        return line.length() > 160 ? line.substring(0, 160) : line;
    }

    public static synchronized void stopGlobal() {
        running = false;
        Thread thread = worker;
        worker = null;
        if (thread != null) {
            thread.interrupt();
        }
    }
}
