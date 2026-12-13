import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicySwitch;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.EditorSelfTest;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.PolicyEditorMain;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.PolicyEditorModel;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * P6 编辑器离线验收。
 *
 * <p>运行：
 * <pre>
 * javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-test tools\PolicyEditorTest.java
 * java -cp "build\tools-test;build\classes\java\main" PolicyEditorTest
 * </pre>
 *
 * <p>前 58 项来自编辑器自身的 headless 自检（{@code --self-test} 同源），
 * 这里再补 CLI 退出码、--check 输出与“源码无 MC import”等外部断言。
 */
public final class PolicyEditorTest {

    private static int checks;
    private static int passed;
    private static final StringBuilder log = new StringBuilder();

    public static void main(String[] args) {
        EditorSelfTest.Result result = EditorSelfTest.run();
        for (String line : EditorSelfTest.resultLines()) {
            System.out.println(line);
        }
        checks += result.total();
        passed += result.passed();
        if (!result.ok()) {
            log.append("[FAIL] 编辑器内建自检全部通过\n");
        } else {
            log.append("[PASS] 编辑器内建自检全部通过（").append(result.total()).append(" 项）\n");
        }

        check("内建自检项数 >= 30", result.total() >= 30);
        check("编辑器展示项数 == PolicyCatalog 总表项数",
                PolicyEditorModel.tableRowCount() == PolicyCatalog.switches().size());
        check("总表仍是 10 项", PolicyCatalog.switches().size() == 10);
        PolicySwitch attach = PolicyCatalog.get("attachguard");
        PolicySwitch exit = PolicyCatalog.get("exitblock");
        PolicySwitch plugin = PolicyCatalog.get("pluginguard");
        PolicySwitch counter = PolicyCatalog.get("deathtrap.counter");
        PolicySwitch seat = PolicyCatalog.get("seatguard");
        check("attachguard/exitblock/pluginguard 是 restart",
                attach != null && exit != null && plugin != null
                        && attach.apply() == PolicySwitch.Apply.RESTART
                        && exit.apply() == PolicySwitch.Apply.RESTART
                        && plugin.apply() == PolicySwitch.Apply.RESTART);
        check("deathtrap.counter / seatguard 是 hot",
                counter != null && seat != null
                        && counter.apply().isHot() && seat.apply().isHot());
        check("源码无 net.minecraft/net.minecraftforge import", noMinecraftImports());
        check("PolicyEditorMain --self-test 返回 0", selfTestExitZero());

        String checkText = checkOutput();
        check("--check 打印 10 行开关",
                countOccurrences(checkText, "\n") >= 10 && checkText.contains("attachguard"));
        check("--check 对坏 policy.json 回落 coexist",
                checkText.contains("fallback coexist") || checkText.contains("INVALID"));

        System.out.print(log);
        System.out.println((checks == passed ? "[PASS]" : "[FAIL]")
                + " " + passed + "/" + checks + " checks");
        if (checks != passed) {
            System.exit(1);
        }
    }

    private static boolean noMinecraftImports() {
        Path root = Path.of("src/main/java/cn/autoforged/star_sword_mod_1785589476");
        List<Path> dirs = List.of(root.resolve("policy"), root.resolve("policyeditor"));
        try {
            for (Path dir : dirs) {
                if (!Files.isDirectory(dir)) {
                    return false;
                }
                try (var stream = Files.list(dir)) {
                    for (Path file : stream.filter(path -> path.toString().endsWith(".java")).toList()) {
                        String text = Files.readString(file, StandardCharsets.UTF_8);
                        if (text.contains("import net.minecraft")
                                || text.contains("import net.minecraftforge")
                                || text.contains("net.minecraft.")) {
                            return false;
                        }
                    }
                }
            }
            return true;
        } catch (Exception error) {
            return false;
        }
    }

    private static boolean selfTestExitZero() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
             PrintStream err = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            return PolicyEditorMain.run(new String[]{"--self-test"}, out, err) == 0;
        }
    }

    private static String checkOutput() {
        Path temp = null;
        try {
            temp = Files.createTempDirectory("ss-check-cli-");
            Path config = temp.resolve("config/star_sword");
            Files.createDirectories(config);
            Files.writeString(config.resolve("policy.json"), "{ bad json",
                    StandardCharsets.UTF_8);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
                 PrintStream err = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
                int code = PolicyEditorMain.run(new String[]{"--check", temp.toString()}, out, err);
                if (code != 0) {
                    return "";
                }
            }
            return bytes.toString(StandardCharsets.UTF_8);
        } catch (Exception error) {
            return "";
        } finally {
            if (temp != null) {
                try (var stream = Files.walk(temp)) {
                    stream.sorted((a, b) -> b.getNameCount() - a.getNameCount())
                            .forEach(path -> {
                                try {
                                    Files.deleteIfExists(path);
                                } catch (Exception ignored) {
                                    // 清理失败不影响断言。
                                }
                            });
                } catch (Exception ignored) {
                    // 同上。
                }
            }
        }
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    private static void check(String name, boolean condition) {
        checks++;
        if (condition) {
            passed++;
            log.append("[PASS] ").append(name).append('\n');
        } else {
            log.append("[FAIL] ").append(name).append('\n');
        }
    }
}
