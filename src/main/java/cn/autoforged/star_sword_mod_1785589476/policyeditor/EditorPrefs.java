package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * 编辑器自己的偏好（不是游戏配置）：记住上次选的游戏目录。
 *
 * <p>文件固定在 {@code ~/.starsword-policy-editor.json}；坏文件静默回落当前目录，
 * 不写游戏目录，也不影响 policy.json。
 */
public final class EditorPrefs {

    public static final String FILE_NAME = ".starsword-policy-editor.json";

    private EditorPrefs() {
    }

    public static Path file() {
        String home = System.getProperty("user.home");
        Path base = home == null || home.isBlank() ? Path.of(".") : Path.of(home);
        return base.resolve(FILE_NAME).toAbsolutePath().normalize();
    }

    public static Path loadGameDir() {
        Path file = file();
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            Map<String, Object> root = PolicyJson.parseObject(
                    Files.readString(file, StandardCharsets.UTF_8));
            Object value = root.get("gameDir");
            if (value == null || String.valueOf(value).isBlank()) {
                return null;
            }
            Path remembered = Path.of(String.valueOf(value)).toAbsolutePath().normalize();
            return PolicyFiles.checkGameDir(remembered).ok() ? remembered : null;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    public static void saveGameDir(Path gameDir) {
        if (gameDir == null) {
            return;
        }
        PolicyFiles.GameDirCheck check = PolicyFiles.checkGameDir(gameDir);
        if (!check.ok()) {
            // 不把 mods/config 这类错误目录记住，否则下次启动还会继续误导。
            return;
        }
        try {
            Path file = file();
            String json = "{\n  \"gameDir\": "
                    + PolicyJson.write(String.valueOf(gameDir.toAbsolutePath().normalize()))
                    + "}\n";
            PolicyFiles.writeAtomic(file, json);
        } catch (IOException | RuntimeException ignored) {
            // 偏好不是关键路径。
        }
    }
}
