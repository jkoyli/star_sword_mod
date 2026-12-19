package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import java.awt.GraphicsEnvironment;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * 双击 jar 的入口，同时提供三种无界面模式：
 * <ul>
 *   <li>无参数：打开 Swing 编辑器；</li>
 *   <li>{@code --self-test}：headless 断言，退出码 0/1；</li>
 *   <li>{@code --check <gameDir>}：打印有效值表后退出；</li>
 *   <li>{@code --game-dir <dir>}：指定 GUI 的游戏目录。</li>
 * </ul>
 *
 * <p>本类及 {@code policyeditor} 包全部为零 MC/Forge import 的纯 JDK 代码，
 * 因此发布 jar 里的 Minecraft 类不会被加载。
 */
public final class PolicyEditorMain {

    public static final String TITLE = "星辉剑 2.6.0 · 策略编辑器";

    private PolicyEditorMain() {
    }

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != 0) {
            System.exit(code);
        }
    }

    /**
     * 可测试入口：不调用 {@link System#exit(int)}。
     *
     * @return 0 正常/自检通过；1 自检失败/检查失败；2 参数错误；3 无 GUI 环境
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        boolean selfTest = false;
        Path gameDir = null;
        String check = null;
        for (int i = 0; args != null && i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--self-test" -> selfTest = true;
                case "--help", "-h", "/?" -> {
                    printUsage(out);
                    return 0;
                }
                case "--game-dir" -> {
                    if (i + 1 >= args.length) {
                        err.println("--game-dir 缺少目录参数");
                        return 2;
                    }
                    gameDir = Path.of(args[++i]).toAbsolutePath().normalize();
                }
                case "--check" -> {
                    if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                        check = args[++i];
                    } else {
                        check = ".";
                    }
                }
                default -> {
                    if (arg.startsWith("--game-dir=")) {
                        gameDir = Path.of(arg.substring("--game-dir=".length()))
                                .toAbsolutePath().normalize();
                    } else if (arg.startsWith("--check=")) {
                        check = arg.substring("--check=".length());
                    } else {
                        err.println("未知参数: " + arg);
                        printUsage(err);
                        return 2;
                    }
                }
            }
        }

        if (selfTest) {
            EditorSelfTest.Result result = EditorSelfTest.run();
            for (String line : EditorSelfTest.resultLines()) {
                out.println(line);
            }
            out.println((result.ok() ? "[PASS]" : "[FAIL]") + " "
                    + result.passed() + "/" + result.total() + " checks (self-test)");
            return result.ok() ? 0 : 1;
        }

        if (check != null) {
            Path dir = Path.of(check).toAbsolutePath().normalize();
            try {
                out.print(PolicyEditorModel.formatForCheck(dir));
                return 0;
            } catch (RuntimeException error) {
                err.println("check failed: " + error);
                return 1;
            }
        }

        Path target = gameDir != null ? gameDir : defaultGameDir();
        if (GraphicsEnvironment.isHeadless()) {
            err.println("当前环境没有图形界面；使用 --self-test 或 --check <gameDir>。");
            return 3;
        }
        launchGui(target, out, err);
        return 0;
    }

    static Path defaultGameDir() {
        Path remembered = EditorPrefs.loadGameDir();
        if (remembered != null && !isWindowsSystemDir(remembered)
                && PolicyFiles.checkGameDir(remembered).ok()) {
            return remembered;
        }
        // 本 jar 位于 <gameDir>/mods 时，父目录就是游戏目录；优先于 cwd（双击 jar 时 cwd 常是 System32）。
        Path fromModsJar = modsGameDirFromJar();
        if (fromModsJar != null) {
            return fromModsJar;
        }
        // 旧版本记住的目录可能就是 C:\Windows\System32；不能只修 cwd 的回退而继续采用坏偏好。
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        // 双击 jar / 从资源管理器启动时，user.dir 可能是 C:\Windows\System32，直接当游戏目录会误导。
        // 这种情况下回退到"本 jar 所在目录"，至少不会指向系统目录。
        if (isWindowsSystemDir(cwd) || !PolicyFiles.checkGameDir(cwd).ok()) {
            Path parent = selfJarDir();
            if (parent != null) {
                if (!isWindowsSystemDir(parent) && PolicyFiles.checkGameDir(parent).ok()) {
                    return parent;
                }
            }
        }
        return cwd;
    }

    /** 正在运行的编辑器的代码源所在目录（已打包时通常是 mods/）。 */
    static Path selfJarDir() {
        try {
            Path self = Path.of(PolicyEditorMain.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            return Files.isDirectory(self)
                    ? self.toAbsolutePath().normalize()
                    : self.toAbsolutePath().normalize().getParent();
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 模组所在目录（mods）：优先 {@code -Dstar_sword.mods.dir}；其次编辑器 jar 本身就在
     * 名为 {@code mods} 的目录里时用它；否则用当前游戏目录下的 {@code mods/}；最后退回 jar 目录。
     */
    static Path modsDirForEditor() {
        return modsDirForEditor(null);
    }

    static Path modsDirForEditor(Path gameDir) {
        String override = System.getProperty(PolicyStore.MODS_DIR_PROPERTY);
        if (override != null && !override.isBlank()) {
            return Path.of(override.trim()).toAbsolutePath().normalize();
        }
        Path selfDir = selfJarDir();
        if (selfDir != null && selfDir.getFileName() != null
                && "mods".equalsIgnoreCase(selfDir.getFileName().toString())) {
            return selfDir;
        }
        Path base = gameDir != null ? gameDir : defaultGameDir();
        if (base != null) {
            Path mods = base.toAbsolutePath().normalize().resolve("mods");
            if (Files.isDirectory(mods)) {
                return mods;
            }
        }
        if (selfDir != null) {
            return selfDir;
        }
        return PolicyStore.modsDir();
    }

    /** jar 在 {@code <gameDir>/mods} 时返回其父目录（游戏目录），否则 null。 */
    static Path modsGameDirFromJar() {
        Path mods = selfJarDir();
        if (mods == null || mods.getFileName() == null
                || !"mods".equalsIgnoreCase(mods.getFileName().toString())) {
            return null;
        }
        Path parent = mods.getParent();
        if (parent != null && !isWindowsSystemDir(parent)
                && PolicyFiles.checkGameDir(parent).ok()) {
            return parent.toAbsolutePath().normalize();
        }
        return null;
    }

    /** Windows 系统目录（大小写不敏感，忽略末尾分隔符）。 */
    static boolean isWindowsSystemDir(Path dir) {
        if (dir == null) {
            return false;
        }
        String s = dir.toAbsolutePath().normalize().toString()
                .replace('/', '\\').toLowerCase(Locale.ROOT);
        while (s.length() > 1 && s.endsWith("\\")) {
            s = s.substring(0, s.length() - 1);
        }
        return s.endsWith("\\system32") || s.endsWith("\\syswow64") || s.endsWith("\\windows");
    }

    private static void launchGui(Path gameDir, PrintStream out, PrintStream err) {
        PolicyFiles.GameDirCheck check = PolicyFiles.checkGameDir(gameDir);
        if (!check.ok()) {
            err.println("WARN 游戏目录无效（" + check.reason() + "）：" + check.message()
                    + "；目标=" + check.target());
        }
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception ignored) {
                // 系统外观不可用时保持 Swing 默认外观。
            }
            try {
                PolicyEditorFrame frame = new PolicyEditorFrame(gameDir);
                frame.setVisible(true);
                EditorPrefs.saveGameDir(frame.gameDir());
                out.println("policy editor: " + frame.gameDir());
            } catch (Throwable error) {
                err.println("policy editor failed: " + error);
                showError(error);
            }
        });
    }

    private static void showError(Throwable error) {
        if (GraphicsEnvironment.isHeadless()) {
            return;
        }
        try {
            JOptionPane.showMessageDialog(null,
                    "策略编辑器启动失败：\n" + error
                            + "\n\n可以改用 --self-test / --check <gameDir> 诊断。",
                    TITLE, JOptionPane.ERROR_MESSAGE);
        } catch (Throwable ignored) {
            // 连弹窗都失败时只剩 stderr。
        }
    }

    private static void printUsage(PrintStream out) {
        out.println("用法: java -jar star_sword_mod-2.6.0.jar [options]");
        out.println("  (无参数)              打开 Swing 编辑器（默认当前目录/上次目录）");
        out.println("  --game-dir <dir>      指定游戏目录");
        out.println("  --self-test           headless 自检并退出（0=全部通过）");
        out.println("  --check <gameDir>     打印有效值表后退出");
        out.println("  --help                显示本帮助");
        out.println();
        out.println("只读写 <gameDir>/config/star_sword/*，不修改 mods/*.jar。");
        out.println("游戏目录不能是名为 mods 或 config 的目录；<gameDir>/mods/config/... 属于错放，保存会被拒绝。");
        out.println("判据: " + StartupArgs.orderCriterion());
    }
}
