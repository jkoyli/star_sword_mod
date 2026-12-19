import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.EditorPrefs;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.PolicyEditorMain;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.PolicyFiles;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 批次 1-1 的离线回归：policy.json / 机制配置保存路径校验、错放拒绝、读回审计。
 *
 * <p>编译/运行（在仓库根目录，JDK17；先确保 build 与 mechanic-editor build 有类）：
 * <pre>
 * javac -encoding UTF-8 -cp "build\classes\java\main;mechanic-editor\build\classes\java\main" ^
 *       -d build\tools-test tools\PolicyPathTest.java
 * java -cp "build\tools-test;build\classes\java\main;mechanic-editor\build\classes\java\main" PolicyPathTest
 * </pre>
 *
 * <p>PolicyFiles/EditorPrefs/PolicyEditorMain 是公共 API；mechanic-editor 的 SettingsFile 是包私有，
 * 这里只用反射做最小验证，不改变它的可见性。
 */
public final class PolicyPathTest {

    private static int checks;
    private static int failures;

    private PolicyPathTest() {
    }

    public static void main(String[] args) {
        Path root = null;
        try {
            root = Files.createTempDirectory("ss-policy-path-");
            policyFilesAndWrongDirChecks(root.resolve("policy"));
            noModsConfigFallbackCheck(root.resolve("fallback"));
            modsPolicyJsonChecks(root.resolve("mods-policy"));
            prefsAndDefaultDirChecks(root.resolve("prefs"), root.resolve("prefs-game"));
            mechanicEditorPathChecks(root.resolve("mechanic"));
        } catch (Throwable error) {
            failures++;
            System.out.println("[FAIL] 未捕获异常: " + error);
            error.printStackTrace(System.out);
        } finally {
            if (root != null) {
                deleteTree(root);
            }
        }
        System.out.println((failures == 0 ? "[PASS] " : "[FAIL] ")
                + (checks - failures) + "/" + checks + " checks (PolicyPathTest)");
        if (failures > 0) {
            System.exit(1);
        }
    }

    private static void policyFilesAndWrongDirChecks(Path root) throws Exception {
        Path game = root.resolve("game");
        Files.createDirectories(game);
        PolicyFiles files = new PolicyFiles(game);
        check("正常游戏目录通过", files.gameDirCheck().ok());
        check("PolicyFiles 目标恒为 <gameDir>/config/star_sword/policy.json",
                files.policyFile().equals(game.resolve("config/star_sword/policy.json")
                        .toAbsolutePath().normalize()));
        check("trust.jsonl 目标也必须位于同一 gameDir",
                PolicyFiles.isExpectedTrustFile(game, files.trustFile())
                        && !PolicyFiles.isExpectedTrustFile(game,
                        game.resolve("mods/config/star_sword/trust.jsonl")));
        PolicyDocument defend = PolicyDocument.defaults();
        defend.mode = "defend";
        files.save(defend);
        check("正常保存创建 policy.json", Files.isRegularFile(files.policyFile()));
        check("保存后读回 mode=defend", "defend".equals(files.load().document().mode));
        String okLine = PolicyFiles.auditLine("policy.save", files.gameDir(), files.policyFile(),
                true, "");
        check("成功审计行含 policy.save/gameDir/target/readback=ok",
                okLine.contains("policy.save gameDir=")
                        && okLine.contains("target=") && okLine.contains("readback=ok")
                        && okLine.contains("policy.json"));

        Path modsDir = game.resolve("mods");
        Files.createDirectories(modsDir);
        PolicyFiles badMods = new PolicyFiles(modsDir);
        check("mods 目录被拒绝", !badMods.gameDirCheck().ok()
                && "gameDir-is-mods".equals(badMods.gameDirCheck().reason()));
        check("mods 拒绝后目标仍是 <mods>/config/...（绝不写）",
                badMods.policyFile().equals(modsDir.resolve("config/star_sword/policy.json")
                        .toAbsolutePath().normalize()));
        boolean threw = false;
        try {
            badMods.save(PolicyDocument.defaults());
        } catch (PolicyStore.PolicyStoreException expected) {
            threw = true;
            check("拒绝时异常带实际目标路径", expected.targetPath() != null
                    && expected.targetPath().contains("mods"));
        }
        check("mods 保存被拒绝", threw);
        check("mods 下没有创建 policy.json",
                !Files.exists(modsDir.resolve("config/star_sword/policy.json")));

        Path configDir = game.resolve("config");
        PolicyFiles badConfig = new PolicyFiles(configDir);
        check("config 目录被拒绝", !badConfig.gameDirCheck().ok()
                && "gameDir-is-config".equals(badConfig.gameDirCheck().reason()));

        Path nested = game.resolve("mods/config/star_sword");
        PolicyFiles badNested = new PolicyFiles(nested);
        check("mods/config/... 嵌套错放被拒绝", !badNested.gameDirCheck().ok()
                && "misplaced-under-mods-config".equals(badNested.gameDirCheck().reason()));

        String failLine = PolicyFiles.auditLine("policy.save", modsDir, badMods.policyFile(),
                false, "gameDir-is-mods");
        check("失败审计行含 readback=fail 与原因",
                failLine.contains("readback=fail") && failLine.contains("reason=gameDir-is-mods"));
    }

    private static void noModsConfigFallbackCheck(Path root) throws Exception {
        Path game = root.resolve("game");
        Path misplaced = game.resolve("mods/config/star_sword/policy.json");
        Files.createDirectories(misplaced.getParent());
        Files.writeString(misplaced, "{\"version\":1,\"mode\":\"defend\"}\n", StandardCharsets.UTF_8);
        byte[] before = Files.readAllBytes(misplaced);

        PolicyFiles files = new PolicyFiles(game);
        check("只读 <gameDir>/config/...，不回退读 mods/config",
                files.load().missing());
        PolicyDocument doc = PolicyDocument.defaults();
        doc.mode = "defend";
        files.save(doc);
        check("写入真实 <gameDir>/config/star_sword/policy.json",
                Files.isRegularFile(game.resolve("config/star_sword/policy.json")));
        check("错放文件不被改写", java.util.Arrays.equals(before, Files.readAllBytes(misplaced)));
        check("保存后游戏读取路径是真实文件",
                "defend".equals(new PolicyFiles(game).load().document().mode));
    }

    private static void modsPolicyJsonChecks(Path root) throws Exception {
        String oldDir = System.getProperty(PolicyStore.DIR_PROPERTY);
        String oldMods = System.getProperty(PolicyStore.MODS_DIR_PROPERTY);
        String oldForge = System.getProperty("forge.gameDir");
        String oldCommand = System.getProperty("sun.java.command");
        try {
            System.clearProperty(PolicyStore.DIR_PROPERTY);
            System.clearProperty(PolicyStore.MODS_DIR_PROPERTY);
            System.setProperty("sun.java.command", "PolicyPathTest");
            Path game = root.resolve("game");
            Files.createDirectories(game.resolve("config/star_sword"));
            System.setProperty("forge.gameDir", game.toString());

            PolicyStore legacy = new PolicyStore();
            check("无 mods 策略文件时回退 <gameDir>/config/star_sword/policy.json",
                    legacy.policyFile().equals(game.resolve("config/star_sword/policy.json")
                            .toAbsolutePath().normalize()));

            Path modsPolicy = game.resolve("mods/config/star_sword/policy.json");
            Files.createDirectories(modsPolicy.getParent());
            Files.writeString(modsPolicy, "{\"version\":1,\"mode\":\"defend\"}\n",
                    StandardCharsets.UTF_8);
            PolicyStore store = new PolicyStore();
            check("存在 <mods>/config/star_sword/policy.json 时优先读取它",
                    store.policyFile().equals(modsPolicy.toAbsolutePath().normalize()));
            check("state/trust 仍在 <gameDir>/config/star_sword",
                    store.stateFile().equals(game.resolve("config/star_sword/policy.state.tsv")
                            .toAbsolutePath().normalize()));
            check("从 mods 策略文件读到 mode=defend",
                    "defend".equals(store.load().document().mode));

            System.setProperty(PolicyStore.DIR_PROPERTY, game.resolve("explicit").toString());
            check("显式 -Dstar_sword.policy.dir 优先于 mods 策略",
                    new PolicyStore().policyFile().equals(game.resolve("explicit/policy.json")
                            .toAbsolutePath().normalize()));
            System.clearProperty(PolicyStore.DIR_PROPERTY);

            PolicyFiles files = new PolicyFiles(game, modsPolicy);
            check("PolicyFiles 可指向 <mods>/config/star_sword/policy.json",
                    files.policyFile().equals(modsPolicy.toAbsolutePath().normalize()));
            check("PolicyFiles 的 state/trust 仍位于 gameDir/config",
                    files.stateFile().equals(game.resolve("config/star_sword/policy.state.tsv")
                            .toAbsolutePath().normalize())
                            && files.trustFile().equals(game.resolve("config/star_sword/trust.jsonl")
                            .toAbsolutePath().normalize()));
            PolicyDocument doc = PolicyDocument.defaults();
            doc.mode = "defend";
            files.save(doc);
            check("保存写入 mods 策略文件", Files.isRegularFile(modsPolicy));
            check("mods 策略文件读回 mode=defend",
                    "defend".equals(files.load().document().mode));
        } finally {
            restoreProperty(PolicyStore.DIR_PROPERTY, oldDir);
            restoreProperty(PolicyStore.MODS_DIR_PROPERTY, oldMods);
            restoreProperty("forge.gameDir", oldForge);
            restoreProperty("sun.java.command", oldCommand);
        }
    }

    private static void prefsAndDefaultDirChecks(Path root, Path game) throws Exception {
        Files.createDirectories(game);
        String oldHome = System.getProperty("user.home");
        String oldDir = System.getProperty("user.dir");
        Path home = root.resolve("home");
        Files.createDirectories(home);
        try {
            System.setProperty("user.home", home.toString());
            System.setProperty("user.dir", game.toString());
            Path remembered = game.toAbsolutePath().normalize();
            EditorPrefs.saveGameDir(remembered);
            check("合法游戏目录可记住", remembered.equals(EditorPrefs.loadGameDir()));

            Path wrong = game.resolve("mods");
            Files.createDirectories(wrong);
            EditorPrefs.saveGameDir(wrong);
            check("错误目录不会覆盖已记住目录", remembered.equals(EditorPrefs.loadGameDir()));

            Files.deleteIfExists(EditorPrefs.file());
            EditorPrefs.saveGameDir(wrong);
            check("错误目录不会被写入偏好", EditorPrefs.loadGameDir() == null);

            // 模拟旧版本已写入 mods 路径：读取时应忽略，默认目录回落到真正的 cwd。
            String legacy = "{\n  \"gameDir\": " + quote(wrong.toString()) + "\n}\n";
            PolicyFiles.writeAtomic(EditorPrefs.file(), legacy);
            check("旧偏好里的 mods 路径被 loadGameDir 忽略", EditorPrefs.loadGameDir() == null);
            Method defaultDir = PolicyEditorMain.class.getDeclaredMethod("defaultGameDir");
            defaultDir.setAccessible(true);
            Path chosen = (Path) defaultDir.invoke(null);
            check("defaultGameDir 不采用旧偏好里的 mods 路径", !wrong.equals(chosen));
            check("defaultGameDir 仍给出可保存的正常目录",
                    PolicyFiles.checkGameDir(chosen).ok());
        } finally {
            restoreProperty("user.home", oldHome);
            restoreProperty("user.dir", oldDir);
        }
    }

    private static void mechanicEditorPathChecks(Path root) throws Exception {
        Path game = root.resolve("game");
        Files.createDirectories(game);
        Class<?> settings = Class.forName(
                "cn.autoforged.star_sword_mod_1785589476.editor.SettingsFile");
        Method checkGameDir = settings.getDeclaredMethod("checkGameDir", Path.class);
        checkGameDir.setAccessible(true);
        Object ok = checkGameDir.invoke(null, game);
        check("机制编辑器正常游戏目录通过", Boolean.TRUE.equals(accessor(ok, "ok")));
        check("机制编辑器目标为 <gameDir>/config/<file>",
                game.resolve("config/star_sword_mod_1785589476_mechanics.json")
                        .toAbsolutePath().normalize().equals(accessor(ok, "file")));

        Path wrong = game.resolve("mods");
        Files.createDirectories(wrong);
        Object bad = checkGameDir.invoke(null, wrong);
        check("机制编辑器 mods 目录被拒绝",
                Boolean.FALSE.equals(accessor(bad, "ok"))
                        && "gameDir-is-mods".equals(accessor(bad, "reason")));
        Object nested = checkGameDir.invoke(null, game.resolve("mods/config/star_sword"));
        check("机制编辑器 mods/config 嵌套错放被拒绝",
                Boolean.FALSE.equals(accessor(nested, "ok")));

        Method audit = settings.getDeclaredMethod("auditLine", String.class, Path.class,
                Path.class, boolean.class, String.class);
        audit.setAccessible(true);
        String auditLine = (String) audit.invoke(null, "mechanic.save", wrong,
                accessor(bad, "file"), false, "gameDir-is-mods");
        check("机制保存审计行字段完整", auditLine.contains("mechanic.save gameDir=")
                && auditLine.contains("target=") && auditLine.contains("readback=fail")
                && auditLine.contains("reason=gameDir-is-mods"));

        Path target = game.resolve("config/star_sword_mod_1785589476_mechanics.json");
        Method save = settings.getDeclaredMethod("save", Path.class, Map.class);
        save.setAccessible(true);
        Method readBack = settings.getDeclaredMethod("readBackMatches", Path.class, Map.class);
        readBack.setAccessible(true);
        Map<String, Object> values = new LinkedHashMap<>();
        save.invoke(null, target, values);
        check("机制配置保存后可读回", Files.isRegularFile(target)
                && Boolean.TRUE.equals(readBack.invoke(null, target, values)));
    }

    private static Object accessor(Object target, String name) throws Exception {
        Method method = target.getClass().getDeclaredMethod(name);
        method.setAccessible(true);
        return method.invoke(target);
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static void check(String name, boolean condition) {
        checks++;
        if (!condition) {
            failures++;
            System.out.println("[FAIL] " + name);
        } else {
            System.out.println("[PASS] " + name);
        }
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }
}
