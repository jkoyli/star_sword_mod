import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicySwitch;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.EditorSelfTest;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.PolicyEditorFrame;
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
 * <p>内建自检项全部来自编辑器自身的 headless 自检（{@code --self-test} 同源），
 * 这里再补 CLI 退出码、--check 输出、页签/第三档文案与“源码无 MC import”等外部断言。
 */
public final class PolicyEditorTest {

    /** P3-E 后果段落的独立副本（与编辑器常量逐字比对）。 */
    private static final String EXPECTED_CONSEQUENCE =
            "第三档是准入制：开启后，mods/ 目录中所有不在白名单（平台/本模组/trust.jsonl）里的 jar "
                    + "都会被立即在内存中打空、拒绝后续接入并摘除其席位——包括你没有主动怀疑过的模组。"
                    + "该操作只对本次进程生效，重启完全恢复；已打空的类无法在进程内还原。"
                    + "开启即视为你已知情并接受该后果。把某个 jar 的 SHA 加入 trust.jsonl 即可放行它。";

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
        check("总表至少 24 项（2.6.0 新增）", PolicyCatalog.switches().size() >= 24);
        check("每个开关都在总表占一行（行数 == catalog size）",
                PolicyEditorModel.tableRowCount() == PolicyCatalog.switches().size()
                        && PolicyEditorModel.tableRows().size() == PolicyCatalog.switches().size());
        check("页签数量 = 6", PolicyEditorFrame.TAB_TITLES.size() == 6);
        check("第三档页签存在", PolicyEditorFrame.TAB_TITLES.contains(PolicyEditorFrame.TAB_THIRD_TIER));
        int switchesTab = PolicyEditorFrame.TAB_TITLES.indexOf(PolicyEditorFrame.TAB_SWITCHES);
        int thirdTab = PolicyEditorFrame.TAB_TITLES.indexOf(PolicyEditorFrame.TAB_THIRD_TIER);
        int targetsTab = PolicyEditorFrame.TAB_TITLES.indexOf(PolicyEditorFrame.TAB_TARGETS);
        check("第三档页签在开关总表与 targets 之间",
                switchesTab >= 0 && thirdTab == switchesTab + 1 && targetsTab == thirdTab + 1);
        check("P3-E 后果段落逐字一致",
                EXPECTED_CONSEQUENCE.equals(PolicyEditorFrame.THIRD_TIER_CONSEQUENCE));
        check("P3-E 段落与 ModsScanner 同源",
                PolicyEditorFrame.THIRD_TIER_CONSEQUENCE
                        .equals(cn.autoforged.star_sword_mod_1785589476.policyeditor
                                .ModsScanner.CONSEQUENCE_TEXT));
        check("ModsScanner 的 early companion 文件名与 SelfExempt 一致",
                cn.autoforged.star_sword_mod_1785589476.policyeditor.ModsScanner.SELF_EARLY_JAR
                        .equals(cn.autoforged.star_sword_mod_1785589476.helper.selfexempt
                                .SelfExempt.SELF_EARLY_JAR));
        check("保存失败原因是中文且不含英文异常原串", saveFailureLocalized());
        check("build.gradle 的 Main-Class 指向 PolicyEditorMain", mainClassConfigured());
        PolicySwitch attach = PolicyCatalog.get("attachguard");
        PolicySwitch exit = PolicyCatalog.get("exitblock");
        PolicySwitch plugin = PolicyCatalog.get("pluginguard");
        PolicySwitch counter = PolicyCatalog.get("deathtrap.counter");
        PolicySwitch seat = PolicyCatalog.get("seatguard");
        PolicySwitch self = PolicyCatalog.get("selfguard");
        check("attachguard/exitblock/pluginguard 是 restart",
                attach != null && exit != null && plugin != null
                        && attach.apply() == PolicySwitch.Apply.RESTART
                        && exit.apply() == PolicySwitch.Apply.RESTART
                        && plugin.apply() == PolicySwitch.Apply.RESTART);
        check("deathtrap.counter / seatguard 是 hot",
                counter != null && seat != null
                        && counter.apply().isHot() && seat.apply().isHot());
        check("selfguard 行存在且默认 report/hot",
                self != null && "report".equals(self.defaultValue()) && self.apply().isHot());
        check("seatguard 默认 readd-own",
                seat != null && "readd-own".equals(seat.defaultValue()));

        boolean docsCovered = true;
        for (PolicySwitch item : PolicyCatalog.switches()) {
            docsCovered &= PolicyCatalog.valueDocs(item.id()).size() == item.values().size()
                    && !PolicyCatalog.scopeDoc(item.id()).isBlank();
        }
        check("每个开关每个档位都有 valueDocs + scopeDoc", docsCovered);
        boolean modeDocsOk = true;
        for (String mode : PolicyCatalog.MODES) {
            List<String> docs = PolicyCatalog.modeDocs(mode);
            modeDocsOk &= docs.size() >= 3 && docs.size() <= 5
                    && String.join("\n", docs).contains("代价");
        }
        check("三个模式都有含“代价”的 modeDocs", modeDocsOk);
        check("purge 空 targets 保存禁用为中文",
                PolicyEditorFrame.saveBlockText("purge", List.of()).contains("至少"));
        PolicyDocument purge = PolicyDocument.defaults();
        purge.mode = "purge";
        check("purge 空 targets 结构化错误",
                PolicyEditorFrame.structuredErrors(purge).stream()
                        .anyMatch(e -> "purge_requires_targets".equals(e.code())));
        check("改为 defend 后校验通过",
                PolicyEditorFrame.structuredErrors(
                        PolicyEditorFrame.forceDefend(purge)).isEmpty());
        check("源码无 net.minecraft/net.minecraftforge import", noMinecraftImports());
        check("PolicyEditorMain --self-test 返回 0", selfTestExitZero());

        String checkText = checkOutput();
        check("--check 打印全部开关",
                countOccurrences(checkText, "\n") >= PolicyCatalog.switches().size()
                        && checkText.contains("attachguard")
                        && checkText.contains("selfguard"));
        check("--check 含第三档/拦截面新开关",
                checkText.contains("pluginguard.tier")
                        && checkText.contains("renderguard")
                        && checkText.contains("threadguard"));
        check("--check 对坏 policy.json 回落 coexist",
                checkText.contains("fallback coexist") || checkText.contains("INVALID"));

        System.out.print(log);
        System.out.println((checks == passed ? "[PASS]" : "[FAIL]")
                + " " + passed + "/" + checks + " checks");
        if (checks != passed) {
            System.exit(1);
        }
    }

    private static boolean saveFailureLocalized() {
        String reason = PolicyEditorFrame.saveFailureReason(
                new cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore
                        .PolicyStoreException("cannot write C:/x/policy.json: AccessDeniedException"));
        return reason.codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF)
                && !reason.contains("cannot write")
                && !reason.contains("AccessDeniedException");
    }

    private static boolean mainClassConfigured() {
        try {
            String gradle = Files.readString(Path.of("build.gradle"), StandardCharsets.UTF_8);
            return gradle.contains("Main-Class")
                    && gradle.contains("cn.autoforged.star_sword_mod_1785589476"
                            + ".policyeditor.PolicyEditorMain");
        } catch (Exception error) {
            return false;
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
