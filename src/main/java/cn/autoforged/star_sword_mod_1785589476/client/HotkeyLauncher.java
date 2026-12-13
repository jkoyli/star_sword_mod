package cn.autoforged.star_sword_mod_1785589476.client;

import cn.autoforged.star_sword_mod_1785589476.dispatch.NativeCmdClient;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * <b>OS 级热键进程的启动器</b>（C 段）。
 *
 * <p>为什么需要独立进程：对手可以吞掉游戏内 {@code Screen.keyPressed}，但吞不掉 Windows 的
 * {@code RegisterHotKey}。进程命中后只写一条 {@code nativecmd/<seq>.cmd.tsv}（{@code panic}），
 * 由 native 命令通道执行“解封 + 重注册事件 + 关屏 + 恢复标题”。
 *
 * <p>安全边界：只识别按键、只写本机文件；不读游戏内存、不注入。启动失败只记 WARN，
 * 绝不影响游戏。
 *
 * <p>可配置：
 * <ul>
 *   <li>{@code -Dstar_sword.hotkey.bin=<exe>}：二进制路径（默认依次找
 *       {@code config/star_sword/hotkey.exe}、{@code tools/hotkey/build/hotkey.exe}）；</li>
 *   <li>{@code -Dstar_sword.hotkey.combo=ctrl+alt+shift+f9}：组合键（可选，默认由 exe 决定）；</li>
 *   <li>{@code -Dstar_sword.hotkey=off}：一键关闭外部热键进程（不影响游戏内 panic 键）。</li>
 * </ul>
 */
public final class HotkeyLauncher {

    public static final String PROP_BIN = "star_sword.hotkey.bin";
    public static final String PROP_COMBO = "star_sword.hotkey.combo";
    public static final String PROP_COMBO2 = "star_sword.hotkey.combo2";
    public static final String PROP_TOGGLE_ID = "star_sword.hotkey.toggleId";
    public static final String PROP_TOGGLE_VALUE = "star_sword.hotkey.toggleValue";
    public static final String PROP_ENABLED = "star_sword.hotkey";
    public static final String DEFAULT_COMBO = "ctrl+alt+shift+f9";
    public static final String DEFAULT_COMBO2 = "ctrl+alt+shift+f10";
    public static final String DEFAULT_TOGGLE_ID = "attack_dispatch_hollow";

    private static volatile Process process;
    private static volatile boolean started;

    private HotkeyLauncher() {
    }

    /** 客户端启动期调用一次；幂等。 */
    public static synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        String toggle = System.getProperty(PROP_ENABLED, "on");
        if ("off".equalsIgnoreCase(toggle) || "false".equalsIgnoreCase(toggle)) {
            ModLog.log(ModLog.AGENT, "hotkey.disabled reason=property");
            return;
        }
        Path binary = resolveBinary();
        if (binary == null) {
            ModLog.log(ModLog.AGENT, "hotkey.skip reason=no-binary"
                    + " hint=-D" + PROP_BIN + "=<path>");
            return;
        }
        try {
            List<String> command = new ArrayList<>();
            command.add(binary.toString());
            command.add("--parent");
            command.add(Long.toString(NativeCmdClient.currentPid()));
            command.add("--dir");
            command.add(NativeCmdClient.dir().toString());
            String combo = System.getProperty(PROP_COMBO, DEFAULT_COMBO);
            if (combo != null && !combo.isBlank()) {
                command.add("--combo");
                command.add(combo.trim());
            }
            String combo2 = System.getProperty(PROP_COMBO2, DEFAULT_COMBO2);
            if (combo2 != null && !combo2.isBlank()) {
                command.add("--combo2");
                command.add(combo2.trim());
            }
            command.add("--toggle-id");
            command.add(System.getProperty(PROP_TOGGLE_ID, DEFAULT_TOGGLE_ID).trim());
            command.add("--toggle-value");
            command.add(System.getProperty(PROP_TOGGLE_VALUE, "1").trim());
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(new File("."));
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process child = builder.start();
            process = child;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                Process current = process;
                if (current != null && current.isAlive()) {
                    current.destroy();
                }
            }, "starsword-hotkey-shutdown"));
            ModLog.log(ModLog.AGENT, "hotkey.start exe=" + binary
                    + " parent=" + NativeCmdClient.currentPid()
                    + " combo=" + combo + " combo2=" + combo2
                    + " toggle=" + System.getProperty(PROP_TOGGLE_ID, DEFAULT_TOGGLE_ID)
                    + " dir=" + NativeCmdClient.dir());
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "hotkey.start.fail exe=" + binary
                    + " error=" + throwable);
        }
    }

    /** 路径解析：显式配置优先，其次两个约定位置。 */
    public static Path resolveBinary() {
        String configured = System.getProperty(PROP_BIN);
        if (configured != null && !configured.isBlank()) {
            Path path = Paths.get(configured.trim());
            return Files.isRegularFile(path) ? path : null;
        }
        Path[] defaults = {
                Paths.get("config", "star_sword", "hotkey.exe"),
                Paths.get("tools", "hotkey", "build", "hotkey.exe")
        };
        for (Path path : defaults) {
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        return null;
    }

    /** 停机/测试：结束子进程（退出由 Job/父 PID 监视保证，这里只是加速）。 */
    public static synchronized void stop() {
        Process current = process;
        process = null;
        if (current != null && current.isAlive()) {
            current.destroy();
        }
    }

    public static boolean started() {
        return started;
    }
}
