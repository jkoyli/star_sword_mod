package cn.autoforged.star_sword_mod_1785589476.client;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * <b>panic 通道</b>：默认 {@code RIGHT_SHIFT + RIGHT_CTRL + F9}（可配，公开写进 README）。
 *
 * <p>即使屏被钉住也必须可用：
 * <ol>
 *   <li>不经过 {@code Minecraft.setScreen}：直接写 {@code Minecraft.screen} 字段为 null；</li>
 *   <li>调旧屏 {@code removed()}、{@code mouseHandler.grabMouse()}、恢复启动时记住的窗口标题；</li>
 *   <li><b>自己</b>重新注册我方监听（不调对方任何 restore API）；</li>
 *   <li>检查并重建我方被杀的关键线程。</li>
 * </ol>
 *
 * <p>只依赖 vanilla 类与 {@link ClientScreenBypass} / {@link ClientGuardThreads}。
 */
public final class PanicKey {

    private static final Map<String, Integer> KEY_NAMES = new HashMap<>();
    private static volatile String cachedRaw;
    private static volatile int[] cachedCombo;

    static {
        KEY_NAMES.put("LEFT_SHIFT", GLFW.GLFW_KEY_LEFT_SHIFT);
        KEY_NAMES.put("RIGHT_SHIFT", GLFW.GLFW_KEY_RIGHT_SHIFT);
        KEY_NAMES.put("LEFT_CONTROL", GLFW.GLFW_KEY_LEFT_CONTROL);
        KEY_NAMES.put("LEFT_CTRL", GLFW.GLFW_KEY_LEFT_CONTROL);
        KEY_NAMES.put("RIGHT_CONTROL", GLFW.GLFW_KEY_RIGHT_CONTROL);
        KEY_NAMES.put("RIGHT_CTRL", GLFW.GLFW_KEY_RIGHT_CONTROL);
        KEY_NAMES.put("LEFT_ALT", GLFW.GLFW_KEY_LEFT_ALT);
        KEY_NAMES.put("RIGHT_ALT", GLFW.GLFW_KEY_RIGHT_ALT);
        KEY_NAMES.put("LEFT_SUPER", GLFW.GLFW_KEY_LEFT_SUPER);
        KEY_NAMES.put("RIGHT_SUPER", GLFW.GLFW_KEY_RIGHT_SUPER);
        KEY_NAMES.put("CAPS_LOCK", GLFW.GLFW_KEY_CAPS_LOCK);
        KEY_NAMES.put("SCROLL_LOCK", GLFW.GLFW_KEY_SCROLL_LOCK);
        for (int i = 1; i <= 24; i++) {
            KEY_NAMES.put("F" + i, GLFW.GLFW_KEY_F1 + i - 1);
        }
    }

    private PanicKey() {
    }

    /** 解析配置里的组合键；非法项忽略，结果为空时退回默认值。 */
    public static int[] combo() {
        String raw = cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapPolicy.panicComboRaw();
        if (raw.equals(cachedRaw) && cachedCombo != null) {
            return cachedCombo;
        }
        List<Integer> keys = new ArrayList<>();
        for (String part : raw.split("[,;+]")) {
            String name = part.trim().toUpperCase(Locale.ROOT);
            if (name.isEmpty()) {
                continue;
            }
            Integer code = KEY_NAMES.get(name);
            if (code == null && name.startsWith("KEY_")) {
                code = KEY_NAMES.get(name.substring(4));
            }
            if (code != null && !keys.contains(code)) {
                keys.add(code);
            }
        }
        if (keys.isEmpty()) {
            keys.add(GLFW.GLFW_KEY_RIGHT_SHIFT);
            keys.add(GLFW.GLFW_KEY_RIGHT_CONTROL);
            keys.add(GLFW.GLFW_KEY_F9);
        }
        int[] out = new int[keys.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = keys.get(i);
        }
        cachedRaw = raw;
        cachedCombo = out;
        return out;
    }

    /** 公开给离线测试：按下 {@code pressed} 时，组合键是否成立（其余键由 {@code down} 提供）。 */
    public static boolean matches(int[] combo, int pressed, boolean[] down) {
        if (combo == null || combo.length == 0) {
            return false;
        }
        if (combo[combo.length - 1] != pressed) {
            return false;
        }
        for (int i = 0; i < combo.length - 1; i++) {
            int code = combo[i];
            if (code < 0 || code >= down.length || !down[code]) {
                return false;
            }
        }
        return true;
    }

    /**
     * vanilla {@code Screen.keyPressed} HEAD 的入口。
     *
     * @return true 表示已执行 panic，调用方应 cancel 原页面处理
     */
    public static boolean onScreenKeyPressed(Minecraft mc, int keyCode, int scanCode, int modifiers) {
        if (mc == null || !cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapPolicy.enabled()
                || !cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapPolicy.panicEnabled()
                || !cn.autoforged.star_sword_mod_1785589476.policy.PolicyGates.panicEnabled()) {
            return false;
        }
        int[] combo = combo();
        if (combo.length == 0 || keyCode != combo[combo.length - 1]) {
            return false;
        }
        long window = 0L;
        try {
            window = mc.getWindow().getWindow();
        } catch (Throwable t) {
            return false;
        }
        for (int i = 0; i < combo.length - 1; i++) {
            if (!InputConstants.isKeyDown(window, combo[i])) {
                return false;
            }
        }
        trigger(mc, keyCode);
        return true;
    }

    /**
     * <b>P1-C 第一入口</b>：{@code KeyboardHandler.keyPress} HEAD 的原始按键。
     *
     * @return true = 已执行 panic，调用方应消费这次按键
     */
    public static boolean onRawKeyPressed(Minecraft mc, int keyCode, int scanCode, int modifiers) {
        if (mc == null || !cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapPolicy.enabled()
                || !cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapPolicy.panicEnabled()
                || !cn.autoforged.star_sword_mod_1785589476.policy.PolicyGates.panicEnabled()) {
            return false;
        }
        int[] combo = combo();
        if (combo.length == 0 || keyCode != combo[combo.length - 1]) {
            return false;
        }
        long window = 0L;
        try {
            window = mc.getWindow().getWindow();
        } catch (Throwable t) {
            return false;
        }
        for (int i = 0; i < combo.length - 1; i++) {
            if (!InputConstants.isKeyDown(window, combo[i])) {
                return false;
            }
        }
        HotkeyCheckpoints.mark(HotkeyCheckpoints.DETECT);
        trigger(mc, keyCode);
        return true;
    }

    /**
     * <b>OS 级热键的最后一跳</b>（由 native {@code panic} 命令调用）。
     *
     * <p>native agent 线程不能直接碰客户端状态：这里只把 panic 排到客户端线程执行，
     * 立即返回。非客户端/客户端未就绪返回 false，native 侧记
     * {@code nativecmd.panic ok=0 reason=not-client}。
     */
    public static boolean triggerFromNative() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return false;
        }
        try {
            mc.execute(() -> {
                try {
                    trigger(mc, -1);
                    ModLog.defense("deathtrap.panic source=os-hotkey key=-1", null, "");
                } catch (Throwable throwable) {
                    ModLog.defense("deathtrap.panic.error source=os-hotkey reason="
                            + throwable.getClass().getSimpleName(), null, "");
                }
            });
            return true;
        } catch (Throwable throwable) {
            return false;
        }
    }

    /** 执行解封（不经过 setScreen）。 */
    public static void trigger(Minecraft mc, int keyCode) {
        Screen old = ClientScreenBypass.current(mc);
        ClientScreenBypass.hardClose(mc, true);
        HotkeyCheckpoints.mark(HotkeyCheckpoints.WRITE);
        FakeDeathScreenGuard.notePanic();
        HotkeyCheckpoints.mark(HotkeyCheckpoints.PANIC);
        // 自己重注册监听（不调对方 restore）；只有确实静默时才重注册，避免重复监听。
        ClientGuardThreads.ensureAlive();
        boolean reRegistered = ClientGuardThreads.repairIfSilent("panic");
        ClientTitleMemory.restore(mc);
        ModLog.defense("deathtrap.panic key=" + keyCode
                + " screen=" + (old == null ? "null" : old.getClass().getName())
                + " reregister=" + (reRegistered ? 1 : 0)
                + " guardThread=" + (ClientGuardThreads.alive() ? 1 : 0), null, "");
    }
}
