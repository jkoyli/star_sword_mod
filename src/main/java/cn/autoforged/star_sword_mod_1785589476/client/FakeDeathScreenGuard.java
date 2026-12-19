package cn.autoforged.star_sword_mod_1785589476.client;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation;
import cn.autoforged.star_sword_mod_1785589476.dispatch.DispatchEngine;
import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapAttribution;
import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapCounter;
import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapJudge;
import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapPolicy;
import cn.autoforged.star_sword_mod_1785589476.helper.SwordGuard;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyGates;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense;
import cn.autoforged.star_sword_mod_1785589476.networking.ModMessages;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

import java.util.List;

/**
 * <b>客户端保证层：假死亡屏判定 + 归因 + 反击</b>（名字无关）。
 *
 * <p>唯一判据：{@code screen instanceof DeathScreen} <b>且</b>客户端权威血量 &gt; 0。
 * 判据里没有任何类名字符串比较；{@code instanceof DeathScreen} 天然覆盖所有子类。
 *
 * <p>行为（2026-12-14 起）：
 * <ol>
 *   <li><b>永不礼让</b>：关闭动作 ≤1 次/秒（防闪烁），但不会因为“关得太多”而停手；</li>
 *   <li><b>归因</b>：在 {@code Minecraft.setScreen} 的 HEAD 抓栈，取第一个第三方模组帧；</li>
 *   <li><b>反击</b>（默认 {@code deathtrap.counter=report} 只收集）：{@code hollow} 档只对
 *       归因到的那个类走 {@link DispatchEngine#enqueueForClasses} 本地入口，硬预算见
 *       {@link DeathTrapCounter}。</li>
 * </ol>
 */
public final class FakeDeathScreenGuard {

    private static volatile DeathTrapPolicy.FakeScreenGate GATE = new DeathTrapPolicy.FakeScreenGate();
    private static volatile DeathTrapCounter.Budget BUDGET = new DeathTrapCounter.Budget();
    private static volatile int gateYield = -1;
    private static volatile int gateNotice = -1;
    private static volatile int gateInterval = -1;

    private static long lastReportMs;
    private static int lastReportedFake = -1;
    private static int lastReportedPanic = -1;
    private static int lastReportedCounter = -1;
    private static long lastRateLimitedLogMs;
    private static int countered;

    private FakeDeathScreenGuard() {
    }

    /** 最近一次 setScreen 被 P1 入口拦判为 trap 的类（tick 兜底用）。 */
    private static volatile String lastTrapClass = "";
    private static volatile int lastTrapTick = Integer.MIN_VALUE;
    private static long lastHpInvalidLogMs;
    private static int closeAllCount;
    private static long lastCloseAllLogMs;
    private static String closeAllLastClass = "";

    /** policy.state 热更新 yield/notice/interval 后重建门，避免静态 GATE 沿用旧参数。 */
    private static void syncGateFromPolicy() {
        int yield = DeathTrapPolicy.yieldEnabled() ? 1 : 0;
        int notice = DeathTrapPolicy.noticeAfter();
        int interval = DeathTrapPolicy.closeIntervalMs();
        if (yield == gateYield && notice == gateNotice && interval == gateInterval) {
            return;
        }
        gateYield = yield;
        gateNotice = notice;
        gateInterval = interval;
        GATE = new DeathTrapPolicy.FakeScreenGate(interval, notice);
        ModLog.defense("deathtrap.yield.reload yield=" + (yield == 1 ? "on" : "off")
                + " noticeAfter=" + notice + " intervalMs=" + interval
                + " source=policy.state", null, "");
    }

    /** 客户端 tick END 调用：负责“关屏”（永不因次数停手）。 */
    public static void tick(Minecraft mc) {
        if (mc == null) {
            return;
        }
        int tick = clientTick(mc);
        TrapScreenRegistry.sweep(tick);
        LocalPlayer player = mc.player;
        Screen screen = mc.screen;
        if (player != null) {
            boolean protectedPlayer = SwordGuard.isProtected(player);
            boolean deathLike = screen != null && looksLikeDeathScreen(screen);
            // 只在确实出现“死亡语义屏”时归因并封锁重复载荷；单纯换类（例如 EOPL 的
            // SafeLocalPlayer 线程）不拿自定义包背锅，但仍会走下面的身份恢复。
            if (protectedPlayer && deathLike) {
                for (DeathPacketGuard.Signature signature : DeathPacketGuard.markHostileFromRecent()) {
                    ModLog.defenseThrottled("deathtrap.accel.auto-learn:" + signature, 20,
                            "死亡载荷自动识别并封锁重复签名", player, "signature=" + signature);
                }
            }
            if (protectedPlayer) {
                LocalPlayerIdentityGuard.repair(player);
            }
        }
        if (PolicyGates.closeAll()) {
            closeAllTick(mc, tick);
            return;
        }
        if (!DeathTrapPolicy.enabled()) {
            return;
        }
        syncGateFromPolicy();
        ClientTitleMemory.remember(mc);
        if (player == null) {
            return;
        }
        // A2：把本地权威血量发布给 native（NaN = 不可用 = native fail-open）。
        NativeDeathScreenBridge.update(mc);
        if (screen == null) {
            return;
        }
        float authority = effectiveAuthority(player);
        String runtimeClass = screen.getClass().getName();
        boolean deathScreen = looksLikeDeathScreen(screen);
        boolean trap = deathScreen
                ? DeathTrapPolicy.isFakeDeathScreen(true, authority)
                : (runtimeClass.equals(lastTrapClass)
                        && tick - lastTrapTick <= TrapScreenRegistry.TTL_TICKS
                        && TrapScreenRegistry.isTrap(runtimeClass, tick));
        if (!trap) {
            return;
        }
        long now = System.currentTimeMillis();
        DeathTrapPolicy.ScreenAction action = GATE.onFakeScreen(now);
        switch (action) {
            case CLOSE -> {
                ClientScreenBypass.hardClose(mc, true);
                TrapScreenRegistry.noteHardClosed(runtimeClass, tick);
                ModLog.defense("deathtrap.close count=" + GATE.closes() + " reason=normal path=java"
                        + " class=" + runtimeClass + " hp=" + authority
                        + " detected=" + GATE.detected(), null, "");
                if (DeathTrapPolicy.yieldEnabled()
                        && GATE.closes() >= DeathTrapPolicy.noticeAfter() && GATE.markNoticeShown()) {
                    // 仅在显式 yield=on（旧行为回滚）时显示我方提示屏。
                    showNotice(mc, runtimeClass, authority);
                }
                report(mc, false);
            }
            case SHOW_NOTICE -> {
                if (GATE.markNoticeShown()) {
                    showNotice(mc, runtimeClass, authority);
                }
                report(mc, false);
            }
            case QUIET -> report(mc, false);
            case RATE_LIMITED -> {
                // 限频不改变“继续关闭”的语义：本次不关只是防闪烁，下一秒继续关。
                if (now - lastRateLimitedLogMs >= DeathTrapPolicy.closeIntervalMs()) {
                    lastRateLimitedLogMs = now;
                    ModLog.defense("deathtrap.close count=" + GATE.closes()
                            + " reason=rate-limited path=java class=" + runtimeClass
                            + " hp=" + authority + " detected=" + GATE.detected(), null, "");
                }
                report(mc, false);
            }
        }
    }

    /**
     * P2：无条件关屏。只写 screen 字段，不关 HUD、不触发 deathtrap.counter。
     */
    private static void closeAllTick(Minecraft mc, int tick) {
        Screen old = ClientScreenBypass.current(mc);
        if (old == null) {
            return;
        }
        ClientScreenBypass.hardClose(mc, true);
        closeAllCount++;
        closeAllLastClass = old.getClass().getName();
        long now = System.currentTimeMillis();
        if (now - lastCloseAllLogMs >= 1000L) {
            lastCloseAllLogMs = now;
            ModLog.defense("deathtrap.closeall count=" + closeAllCount + " tick=" + tick
                    + " class=" + closeAllLastClass + " state=on", null, "");
        }
        FakeDeathScreenHud.noteCloseAll(closeAllLastClass);
    }

    /** 关闭开关后清掉 closeall 的展示计数（下一次开启重新计数）。 */
    public static void resetCloseAllCounters() {
        closeAllCount = 0;
        closeAllLastClass = "";
        lastCloseAllLogMs = 0L;
    }

    public static int closeAllCount() {
        return closeAllCount;
    }

    public static String closeAllLastClass() {
        return closeAllLastClass;
    }

    /**
     * P1-B 入口拦：{@code Minecraft.setScreen} HEAD 调用。
     *
     * @return true = 调用方应 {@code ci.cancel()}
     */
    public static boolean shouldBlockSet(Minecraft mc, Screen screen, int tick) {
        if (mc == null || screen == null) {
            return false;
        }
        if (PolicyGates.closeAll()) {
            // 总闸开着时任何换屏都拒绝；tick 再兜底清一次（防对手直接写字段）。
            TrapScreenRegistry.noteBlocked(screen.getClass().getName(), tick, "closeall");
            return true;
        }
        if (!DeathTrapPolicy.enabled()) {
            return false;
        }
        LocalPlayer player = mc.player;
        if (player == null) {
            // 登录期 DeathScreen 仍按旧规则拒绝（原版 init 会空指针）。
            return screen instanceof DeathScreen;
        }
        float hp = effectiveAuthority(player);
        DeathTrapJudge.Verdict verdict = judge(screen, hp, tick, true);
        if ("hp-invalid".equals(verdict.reason())) {
            long now = System.currentTimeMillis();
            if (now - lastHpInvalidLogMs >= 1000L) {
                lastHpInvalidLogMs = now;
                ModLog.defense("deathtrap.hp-invalid class="
                        + screen.getClass().getName() + " hp=" + hp
                        + " action=fail-open", null, "");
            }
        }
        if (verdict.trap()) {
            String className = screen.getClass().getName();
            lastTrapClass = className;
            lastTrapTick = tick;
            TrapScreenRegistry.noteBlocked(className, tick, String.valueOf(hp));
            FakeDeathScreenHud.note("已拦截陷阱屏 " + DeathTrapJudge.shortName(className)
                    + "（" + verdict.reason() + "）");
            ModLog.defense("deathtrap.block class=" + className + " reason=" + verdict.reason()
                    + " hp=" + hp + " tick=" + tick, null, "");
            return true;
        }
        return false;
    }

    /** 纯判据入口（也供离线测试）：先记录重复次数，再判 trap。 */
    public static DeathTrapJudge.Verdict judge(Screen screen, float hp, int tick,
                                               boolean record) {
        if (screen == null) {
            return new DeathTrapJudge.Verdict(false, false, false, "null-screen");
        }
        String className = screen.getClass().getName();
        boolean baseIsScreen = Screen.class.isAssignableFrom(screen.getClass());
        boolean pause = safePause(screen);
        boolean esc = safeCloseOnEsc(screen);
        int children = safeChildren(screen);
        boolean self = DeathTrapJudge.isSelfScreen(className);
        boolean essential = isVanillaEssential(screen);
        int previous = TrapScreenRegistry.hits(className, tick);
        DeathTrapJudge.Facts facts = new DeathTrapJudge.Facts(
                looksLikeDeathScreen(screen), className, baseIsScreen, pause, esc,
                children, hp, previous + 1, self, essential);
        DeathTrapJudge.Verdict verdict = DeathTrapJudge.judge(facts);
        if (record) {
            TrapScreenRegistry.record(className, tick, hp, verdict);
        }
        return verdict;
    }

    private static boolean safePause(Screen screen) {
        try {
            return screen.isPauseScreen();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeCloseOnEsc(Screen screen) {
        try {
            return screen.shouldCloseOnEsc();
        } catch (Throwable ignored) {
            return true; // fail-open：读不到就当作可 ESC，不关。
        }
    }

    private static int safeChildren(Screen screen) {
        try {
            return screen.children() == null ? 0 : screen.children().size();
        } catch (Throwable ignored) {
            return 1; // fail-open：读不到就当作有子控件，不关。
        }
    }

    private static boolean isVanillaEssential(Screen screen) {
        return screen instanceof net.minecraft.client.gui.screens.TitleScreen
                || screen instanceof net.minecraft.client.gui.screens.PauseScreen
                || screen instanceof net.minecraft.client.gui.screens.ChatScreen
                || screen instanceof net.minecraft.client.gui.screens.inventory.InventoryScreen;
    }

    /**
     * 是否是“死亡语义”的屏幕：原版 {@link DeathScreen}，或标题/按钮文案是
     * {@code deathScreen.*} 翻译键的自定义屏。
     *
     * <p>为什么不能只看 {@code instanceof DeathScreen}：外部实现会用继承 {@code Screen} 的
     * 自定义死亡屏（标题键仍是 {@code deathScreen.title}/{@code deathScreen.title.hardcore}，
     * 按钮仍是 respawn/titleScreen），并通过直接写 {@code Minecraft.screen} 字段绕过原版
     * {@code setScreen}。这里按 UI 语义而非类名识别，才能覆盖这种屏。
     */
    public static boolean looksLikeDeathScreen(Screen screen) {
        if (screen == null) {
            return false;
        }
        if (screen instanceof DeathScreen) {
            return true;
        }
        try {
            if (hasDeathText(screen.getTitle())) {
                return true;
            }
            for (var child : screen.children()) {
                if (child instanceof AbstractWidget widget && hasDeathText(widget.getMessage())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 读取屏组件失败：按非死亡屏处理，避免在渲染/输入路径抛异常。
        }
        return false;
    }

    private static boolean hasDeathText(Component component) {
        if (component == null) {
            return false;
        }
        try {
            if (component.getContents() instanceof TranslatableContents translatable) {
                String key = translatable.getKey();
                if (key != null && key.startsWith("deathScreen.")) {
                    return true;
                }
                for (Object arg : translatable.getArgs()) {
                    if (arg instanceof Component nested && hasDeathText(nested)) {
                        return true;
                    }
                }
            }
            for (Component sibling : component.getSiblings()) {
                if (hasDeathText(sibling)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 非翻译组件/异常组件：继续按 siblings 判断。
        }
        return false;
    }

    /** 当前 client tick（拿不到就 0；只用于 TTL/重复率，不参与权威判定）。 */
    public static int clientTick(Minecraft mc) {
        try {
            return mc.player == null ? 0 : mc.player.tickCount;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * <b>归因入口</b>：在 {@code Minecraft.setScreen} HEAD、确认是假死亡屏后调用。
     *
     * <p>与 {@link #tick(Minecraft)} 分开：setScreen 能拿到“是谁在调用”，tick 只能看到屏。
     * 这里只做归因 / 日志 / 可选反击，不关闭屏幕（关闭仍由 tick 的限频逻辑负责）。
     */
    public static void onDeathScreenRequested(Minecraft mc, Screen screen) {
        if (mc == null || !looksLikeDeathScreen(screen) || !DeathTrapPolicy.enabled()) {
            return;
        }
        LocalPlayer player = mc.player;
        if (player == null) {
            return; // 登录期空玩家：交给 MinecraftSetScreenGuardMixin 的早期守卫
        }
        float authority = effectiveAuthority(player);
        if (!DeathTrapPolicy.isFakeDeathScreen(true, authority)) {
            return;
        }
        attributeAndCounter(screen, authority, "java");
    }

    /**
     * native 命中并关屏后的回调（A3 衔接）：不再关屏，只做归因/反击。
     *
     * <p>native 在 MethodEntry 短路原方法后，Java 的 Mixin HEAD 不会执行；但调用栈仍在
     * {@code setScreen} 及其调用者上，所以这里归因与 Java 路径等价。
     */
    public static void onNativeClose(Screen screen) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || screen == null) {
            return;
        }
        LocalPlayer player = mc.player;
        float authority = effectiveAuthority(player);
        attributeAndCounter(screen, authority, "native");
    }

    private static void attributeAndCounter(Screen screen, float authority, String path) {
        DeathTrapAttribution.CounterTarget target =
                DeathTrapAttribution.captureCounterTarget(screen.getClass().getName());
        if (target == null) {
            ModLog.defense("deathtrap.trigger unknown screen=" + screen.getClass().getName()
                    + " hp=" + authority + " path=" + path, null, "");
            return;
        }
        DeathTrapAttribution.Trigger trigger = target.trigger();
        ModLog.defense("deathtrap.trigger " + DeathTrapAttribution.describe(trigger)
                + " screen=" + screen.getClass().getName()
                + " counter.target=" + target.kind()
                + " hp=" + authority + " path=" + path, null, "");

        DeathTrapCounter.Mode mode = DeathTrapPolicy.counterMode();
        if (mode == DeathTrapCounter.Mode.OFF || mode == DeathTrapCounter.Mode.REPORT) {
            return; // 默认 report：先把归因收集齐，不写任何字节
        }
        applyCounter(target, trigger, authority);
    }

    /** {@code counter=hollow}：只打空 A2 归因到的那个类（screen 本身或它的调用者）。 */
    private static void applyCounter(DeathTrapAttribution.CounterTarget target,
                                     DeathTrapAttribution.Trigger trigger,
                                     float authority) {
        Class<?> type = target.type();
        String className = trigger.className();
        if (type == null || !type.getName().equals(className)) {
            ModLog.defense("deathtrap.counter.refuse class=" + className
                    + " reason=unknown", null, "");
            return;
        }
        String actualSource = DeathTrapAttribution.sourceOf(type);
        if (actualSource == null || !actualSource.equalsIgnoreCase(trigger.source())) {
            ModLog.defense("deathtrap.counter.refuse class=" + className
                    + " reason=source-mismatch source=" + actualSource
                    + " attributed=" + trigger.source(), null, "");
            return;
        }
        boolean platform = DeathTrapAttribution.isPlatformClass(className);
        boolean self = DeathTrapAttribution.isSelfClass(className);
        boolean modifiable;
        try {
            modifiable = AgentInstrumentation.isModifiable(type);
        } catch (Throwable throwable) {
            modifiable = false;
        }
        DeathTrapCounter.Decision decision =
                BUDGET.admit(className, actualSource, modifiable, platform, self);
        if (!decision.accepted()) {
            ModLog.defense("deathtrap.counter.refuse class=" + className
                    + " source=" + actualSource + " reason=" + decision.reason(), null, "");
            report(Minecraft.getInstance(), true);
            return;
        }
        int job;
        try {
            job = DispatchEngine.enqueueForClasses("deathtrap", List.of(type), false);
        } catch (Throwable throwable) {
            job = 0;
            ModLog.defense("deathtrap.counter.error class=" + className
                    + " error=" + throwable.getClass().getSimpleName(), null, "");
        }
        if (job > 0) {
            countered++;
        }
        ModLog.defense("deathtrap.counter class=" + className
                + " source=" + actualSource
                + " counter.target=" + target.kind()
                + " ok=" + (job > 0 ? 1 : 0)
                + " job=" + job
                + " hp=" + authority
                + " " + BUDGET.describe(), null, "");
        report(Minecraft.getInstance(), true);
    }

    private static void showNotice(Minecraft mc, String runtimeClass, float authority) {
        // 2.6.0：不再 setScreen 一个 AnomalyNoticeScreen（对手正钉住 setScreen，且会额外换屏）。
        // 改成 HUD 提示：3s 淡出 + 计数，完全绕开 Screen 生命周期。
        FakeDeathScreenHud.note("已拦截假死屏 " + runtimeClass + "（hp=" + authority
                + "，closed=" + GATE.closes() + "）");
        ModLog.defense("deathtrap.fake-death-screen.notice.hud class=" + runtimeClass
                + " hp=" + authority + " reason=yield-on", null, "");
    }

    /** panic 计数 + 上报（不抢屏）。 */
    public static void notePanic() {
        GATE.notePanic();
        Minecraft mc = Minecraft.getInstance();
        report(mc, true);
    }

    /** 当前客户端权威血量（优先 SyncRealHealthPacket 一线的旁路值）。 */
    public static float authorityHealth(LocalPlayer player) {
        if (player == null) {
            return Float.NaN;
        }
        try {
            if (PlayerDefense.hasRealHealth(player)) {
                float real = PlayerDefense.getRealHealth(player, Float.NaN);
                if (!Float.isNaN(real)) {
                    return real;
                }
            }
            // 旁路尚未建立时，客户端数据项本身就是服务端同步来的值。
            return PlayerDefense.rawSyncedHealth(player);
        } catch (Throwable t) {
            return Float.NaN;
        }
    }

    /**
     * 用于假死屏判定的“有效血量”：权威值为 0/不可读时，受保护玩家仍视为存活。
     *
     * <p>外部实现可能连客户端数据项也压成 0；此时不能让 0 成为“死亡屏是真的”的依据。
     * 受保护状态来自服务端权威广播，优先于本地被污染的血量读数。
     */
    public static float effectiveAuthority(LocalPlayer player) {
        float authority = authorityHealth(player);
        if (!Float.isNaN(authority) && !Float.isInfinite(authority) && authority > 0.0F) {
            return authority;
        }
        if (player != null && SwordGuard.isProtected(player)) {
            try {
                float max = player.getMaxHealth();
                if (!Float.isNaN(max) && !Float.isInfinite(max) && max > 0.0F) {
                    return max;
                }
            } catch (Throwable ignored) {
                // 实体属性未就绪时使用保守正值。
            }
            return 1.0F;
        }
        return authority;
    }

    /** 换服/重连：新会话重新计数/重新给反击预算（panic 计数保留在日志里）。 */
    public static void resetSession() {
        GATE = new DeathTrapPolicy.FakeScreenGate();
        BUDGET = new DeathTrapCounter.Budget();
        countered = 0;
        lastReportMs = 0L;
        lastReportedFake = -1;
        lastReportedPanic = -1;
        lastReportedCounter = -1;
        lastRateLimitedLogMs = 0L;
        lastTrapClass = "";
        lastTrapTick = Integer.MIN_VALUE;
        lastHpInvalidLogMs = 0L;
        resetCloseAllCounters();
        TrapScreenRegistry.reset();
        DeathPacketGuard.reset();
        FakeDeathScreenHud.reset();
        HotkeyCheckpoints.reset();
    }

    /** 计数进 {@code agent status}（经上报包）。 */
    private static void report(Minecraft mc, boolean force) {
        if (mc == null || mc.getConnection() == null) {
            return;
        }
        long now = System.currentTimeMillis();
        int fake = GATE.detected();
        int panic = GATE.panicUsed();
        if (!force && fake == lastReportedFake && panic == lastReportedPanic
                && countered == lastReportedCounter) {
            return;
        }
        if (!force && now - lastReportMs < 1000L) {
            return;
        }
        lastReportMs = now;
        lastReportedFake = fake;
        lastReportedPanic = panic;
        lastReportedCounter = countered;
        ModMessages.sendDeathTrapReport(fake, GATE.closes(), panic,
                GATE.noticeShown(), countered);
    }

    /** 诊断行。 */
    public static String describe() {
        return DeathTrapPolicy.describe(GATE) + " " + BUDGET.describe();
    }

    /** 本次会话已成功入队的反击类数（测试/状态用）。 */
    public static int countered() {
        return countered;
    }
}
