package cn.autoforged.star_sword_mod_1785589476.helper;

import java.util.Locale;
import java.util.Set;

/**
 * <b>P1-A 假死屏/陷阱屏判据（纯 JDK）</b>。
 *
 * <p>两条路径，满足任一条才允许动作：
 * <ol>
 *   <li><b>快速命中</b>：死亡语义屏（由调用方按原版类或 {@code deathScreen.*} 标题/按钮判定），
 *       是否放行由权威血量决定；</li>
 *   <li><b>行为判据 + 重复率</b>：屏幕最终基类为 {@code Screen}，且
 *       {@code !isPauseScreen() && !shouldCloseOnEsc() && children().isEmpty()} 至少满足 2 项，
 *       同一运行时类在 60 tick 内被 set ≥3 次，且权威血量 &gt; 0。</li>
 * </ol>
 *
 * <p>排除：null/TitleScreen、我方屏、原版必要屏（背包/暂停/聊天/标题）。
 * 血量不可用（NaN/Inf）时<b>不关屏</b>并返回 {@code hp-invalid}，绝不因为“可能误伤”跳过实现。
 */
public final class DeathTrapJudge {

    public static final int REPEAT_WINDOW_TICKS = 60;
    public static final int REPEAT_THRESHOLD = 3;

    /** 原版必要屏（类名精确匹配；子类由 instanceof/调用方补充判定）。 */
    private static final Set<String> VANILLA_ESSENTIAL = Set.of(
            "net.minecraft.client.gui.screens.TitleScreen",
            "net.minecraft.client.gui.screens.PauseScreen",
            "net.minecraft.client.gui.screens.inventory.InventoryScreen",
            "net.minecraft.client.gui.screens.ChatScreen",
            "net.minecraft.client.gui.screens.ConnectScreen",
            "net.minecraft.client.gui.screens.LevelLoadingScreen",
            "net.minecraft.client.gui.screens.ProgressScreen",
            "net.minecraft.client.gui.screens.ReceivingLevelScreen");

    private DeathTrapJudge() {
    }

    /** 一次判定的输入；全部是原始事实，调用方不预判。 */
    public record Facts(
            boolean deathScreen,
            String runtimeClass,
            boolean baseIsScreen,
            boolean pauseScreen,
            boolean closeOnEsc,
            int children,
            float authorityHealth,
            int repeatCount,
            boolean selfScreen,
            boolean vanillaEssential) {
    }

    /** 判定结果：是否 trap、走哪条路径、原因串（用于日志/计数）。 */
    public record Verdict(boolean trap, boolean quickHit, boolean behavior, String reason) {
    }

    /** 快速命中：DeathScreen + 权威血量 > 0。 */
    public static boolean quickHit(boolean deathScreen, float hp) {
        return deathScreen && healthy(hp);
    }

    /** 行为判据：只回答“像不像被钉死的屏”，重复率由调用方另算。 */
    public static boolean behaviorLike(boolean baseIsScreen, boolean pauseScreen,
                                       boolean closeOnEsc, int children) {
        if (!baseIsScreen) {
            return false;
        }
        int hits = 0;
        if (!pauseScreen) {
            hits++;
        }
        if (!closeOnEsc) {
            hits++;
        }
        if (children <= 0) {
            hits++;
        }
        return hits >= 2;
    }

    /**
     * 主判据。
     *
     * <p>快速命中不需要重复率；行为判据必须同时满足重复率。两者都要求 hp &gt; 0 且非 NaN。
     */
    public static Verdict judge(Facts facts) {
        if (facts == null) {
            return new Verdict(false, false, false, "null");
        }
        if (!healthy(facts.authorityHealth())) {
            return new Verdict(false, false, false, "hp-invalid");
        }
        if (facts.deathScreen()) {
            return new Verdict(true, true, false, "quick-death-screen");
        }
        String name = facts.runtimeClass() == null ? "" : facts.runtimeClass();
        if (name.isBlank() || name.endsWith("TitleScreen")) {
            return new Verdict(false, false, false, "title-or-null");
        }
        if (facts.selfScreen()) {
            return new Verdict(false, false, false, "self-screen");
        }
        if (facts.vanillaEssential() || VANILLA_ESSENTIAL.contains(name)) {
            return new Verdict(false, false, false, "vanilla-essential");
        }
        boolean behavior = behaviorLike(facts.baseIsScreen(), facts.pauseScreen(),
                facts.closeOnEsc(), facts.children());
        boolean repeat = facts.repeatCount() >= REPEAT_THRESHOLD;
        if (behavior && repeat) {
            return new Verdict(true, false, true, "behavior-repeat");
        }
        if (behavior) {
            return new Verdict(false, false, true, "behavior-no-repeat");
        }
        return new Verdict(false, false, false, "not-trap");
    }

    private static boolean healthy(float hp) {
        return !Float.isNaN(hp) && !Float.isInfinite(hp) && hp > 0.0F;
    }

    /** 测试/日志用：类名归一化（不用于“像自己”的授权判定）。 */
    public static String shortName(String className) {
        if (className == null) {
            return "";
        }
        int dot = className.lastIndexOf('.');
        return dot < 0 ? className : className.substring(dot + 1);
    }

    /** 我方屏：包前缀精确匹配（只用于排除，不用于授权）。 */
    public static boolean isSelfScreen(String binaryName) {
        return binaryName != null
                && binaryName.toLowerCase(Locale.ROOT)
                .startsWith("cn.autoforged.star_sword_mod_1785589476.");
    }
}
