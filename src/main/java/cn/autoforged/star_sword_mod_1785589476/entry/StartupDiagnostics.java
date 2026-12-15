package cn.autoforged.star_sword_mod_1785589476.entry;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * 4-0c：启动期诊断（纯 JDK + 始终落盘，不依赖 ModLog 开关）。
 *
 * <p>目标：加载期偶发退出（无 crash report）时，至少留下“最后一个阶段 + 进场/预启动/回退
 * 状态 + 退出钩子被调用”的证据，用于区分 early companion 并行 attach、重复加载与退出清理。
 * 写入 {@code logs/star_sword_entry.log}（与 EntryEarlyAttach 共用）；任何异常都吞掉，绝不
 * 影响游戏启动。
 */
public final class StartupDiagnostics {

    private static final String ENTRY_LOG = "logs/star_sword_entry.log";
    private static final String PROP_GAME_DIR = "star_sword.gamedir";
    private static final String HOOK_NAME = "star-sword-shutdown-diag";
    private static volatile boolean installed;
    private static volatile String lastPhase = "none";

    private StartupDiagnostics() {
    }

    /** 幂等安装：一个 JVM 只注册一次退出钩子。 */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        phase("mod-construct-start");
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                write("jvm.shutdown.start pid=" + pid() + " phase=" + lastPhase
                        + " entry=" + prop("star_sword.earlyentry")
                        + " selected=" + prop("star_sword.entry.selected")
                        + " prestart=" + prop("star_sword.entry.prestart")
                        + " fallback=" + prop("star_sword.entry.fallback")
                        + " companion=" + prop("star_sword.entry.companion"));
            }, HOOK_NAME));
        } catch (Throwable ignored) {
            // 退出钩子注册失败不影响启动；phase 日志仍可定位最后阶段。
        }
    }

    /** 记录启动阶段；可在 EntryEarlyAttach 失败路径调用。 */
    public static void phase(String name) {
        lastPhase = name == null ? "unknown" : name;
        write("mod.phase name=" + lastPhase + " pid=" + pid());
    }

    private static String prop(String key) {
        try {
            String value = System.getProperty(key);
            return value == null || value.isBlank() ? "<unset>" : value.trim();
        } catch (Throwable ignored) {
            return "<error>";
        }
    }

    private static long pid() {
        try {
            return ProcessHandle.current().pid();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static void write(String message) {
        try {
            Path gameDir;
            String override = System.getProperty(PROP_GAME_DIR);
            if (override != null && !override.isBlank()) {
                gameDir = Paths.get(override.trim());
            } else {
                gameDir = Paths.get(System.getProperty("user.dir", "."));
            }
            Path file = gameDir.resolve(ENTRY_LOG);
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, "at=" + Instant.now() + " " + message + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND, StandardOpenOption.WRITE);
        } catch (Throwable ignored) {
            // 诊断写入失败不得影响启动。
        }
    }
}
