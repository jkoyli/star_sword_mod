package cn.autoforged.star_sword_mod_1785589476.client;

import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.Minecraft;

/**
 * 启动时记住原始窗口标题，panic/关屏时恢复。
 *
 * <p>1.20.1 的 {@link Window} 只有 {@code setTitle}、没有 getter；因此由
 * {@code WindowTitleMixin} 在 vanilla {@code Window.setTitle} 的 HEAD 捕获<b>第一次</b>调用
 * （游戏启动时设置的那个标题），之后不再覆盖。恢复时只调 vanilla {@code setTitle}。
 */
public final class ClientTitleMemory {

    private static volatile String originalTitle;

    private ClientTitleMemory() {
    }

    /** 由 {@code WindowTitleMixin} 调用：只记第一次，避免把对手改的标题当成原始标题。 */
    public static void capture(String title) {
        if (originalTitle != null || title == null || title.isBlank()) {
            return;
        }
        originalTitle = title;
    }

    /** 保留入口：窗口还没被 mixin 捕获时不做任何事（下一次 setTitle 会捕获）。 */
    public static void remember(Minecraft mc) {
        // 标题由 WindowTitleMixin 捕获，这里不读窗口（1.20.1 Window 没有 getter）。
    }

    /** 恢复标题（尽力而为：对手可能把 {@code setTitle} 变成 no-op）。 */
    public static void restore(Minecraft mc) {
        String title = originalTitle;
        if (title == null || mc == null) {
            return;
        }
        try {
            Window window = mc.getWindow();
            if (window != null) {
                window.setTitle(title);
            }
        } catch (Throwable ignored) {
            // 改不回去也不影响解封
        }
    }

    public static String originalTitle() {
        return originalTitle;
    }

    /** 换服/重连：下一次 Window.setTitle 重新捕获。 */
    public static void reset() {
        originalTitle = null;
    }
}
