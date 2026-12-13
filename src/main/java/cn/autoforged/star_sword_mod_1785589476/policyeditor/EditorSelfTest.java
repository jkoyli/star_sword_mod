package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyResolver;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicySwitch;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code --self-test} 的全部断言。只用 JDK + policy 包，不初始化 Swing、
 * 不读用户目录、不碰真实游戏目录（全部在临时目录里）。
 */
public final class EditorSelfTest {

    public record Result(int total, int passed, List<String> failures) {
        public boolean ok() {
            return failures.isEmpty();
        }
    }

    private int total;
    private int passed;
    private final List<String> failures = new ArrayList<>();
    private final List<String> lines = new ArrayList<>();

    private EditorSelfTest() {
    }

    public static Result run() {
        EditorSelfTest test = new EditorSelfTest();
        test.runAll();
        return new Result(test.total, test.passed, List.copyOf(test.failures));
    }

    public static void main(String[] args) {
        Result result = run();
        for (String line : resultLines()) {
            System.out.println(line);
        }
        System.out.println((result.ok() ? "[PASS]" : "[FAIL]") + " "
                + result.passed() + "/" + result.total() + " checks");
        System.exit(result.ok() ? 0 : 1);
    }

    private static List<String> cachedLines = List.of();

    public static List<String> resultLines() {
        return cachedLines;
    }

    private void runAll() {
        tableChecks();
        targetsChecks();
        filesystemChecks();
        trustChecks();
        startupChecks();
        diagnosticsChecks();
    }

    private void tableChecks() {
        List<PolicySwitch> rows = PolicyEditorModel.tableRows();
        check("总表展示项数 == PolicyCatalog.switches()", rows.size() == PolicyCatalog.switches().size());
        check("总表展示 10 项", rows.size() == 10);
        check("分组顺序 == PolicyCatalog.groups()",
                PolicyEditorModel.groups().equals(PolicyCatalog.groups()));
        int grouped = 0;
        for (String group : PolicyEditorModel.groups()) {
            grouped += PolicyEditorModel.rowsForGroup(group).size();
        }
        check("按组求和 == 总项数", grouped == rows.size());
        boolean sameIds = true;
        boolean sameDefaults = true;
        boolean sameValues = true;
        boolean sameApply = true;
        for (int i = 0; i < rows.size(); i++) {
            PolicySwitch row = rows.get(i);
            PolicySwitch source = PolicyCatalog.switches().get(i);
            sameIds &= row.id().equals(source.id());
            sameDefaults &= row.defaultValue().equals(source.defaultValue());
            sameValues &= row.values().equals(source.values());
            sameApply &= row.apply() == source.apply();
        }
        check("逐项 id 相同", sameIds);
        check("逐项默认值相同", sameDefaults);
        check("逐项档位集相同", sameValues);
        check("逐项生效方式相同", sameApply);
        check("编辑器可编辑项 = 总表 - dispatch",
                countEditable(rows) == rows.size() - 1);
        check("dispatch 存在且不可编辑",
                PolicyCatalog.get("dispatch") != null
                        && !PolicyEditorModel.editable(PolicyCatalog.get("dispatch")));

        PolicySwitch attach = PolicyCatalog.get("attachguard");
        PolicySwitch exit = PolicyCatalog.get("exitblock");
        PolicySwitch plugin = PolicyCatalog.get("pluginguard");
        PolicySwitch seat = PolicyCatalog.get("seatguard");
        PolicySwitch counter = PolicyCatalog.get("deathtrap.counter");
        check("attachguard=restart", attach != null && attach.apply() == PolicySwitch.Apply.RESTART);
        check("exitblock=restart", exit != null && exit.apply() == PolicySwitch.Apply.RESTART);
        check("pluginguard=restart", plugin != null && plugin.apply() == PolicySwitch.Apply.RESTART);
        check("seatguard=hot", seat != null && seat.apply().isHot());
        check("deathtrap.counter=hot", counter != null && counter.apply().isHot());
        check("restart 行有“需要重启”标记",
                attach != null && PolicyEditorModel.restartBadge(attach).contains("需要重启"));
        check("hot 行没有“需要重启”标记",
                seat != null && PolicyEditorModel.restartBadge(seat).isEmpty());

        Map<String, String[]> purge = PolicyEditorModel.modeDelta("purge");
        check("purge modeDelta 非空", !purge.isEmpty());
        check("purge 会改 pluginguard -> neutralize",
                purge.containsKey("pluginguard")
                        && "neutralize".equals(purge.get("pluginguard")[1]));
        check("coexist modeDelta 为空（coexist 就是代码默认）",
                PolicyEditorModel.modeDelta("coexist").isEmpty());
        boolean accepted = true;
        for (String mode : PolicyCatalog.MODES) {
            for (Map.Entry<String, String> entry : PolicyCatalog.modeMap(mode).entrySet()) {
                PolicySwitch item = PolicyCatalog.get(entry.getKey());
                accepted &= item != null && item.accepts(entry.getValue());
            }
        }
        check("所有档位映射值都被对应开关接受", accepted);
        check("模式 delta 的 id 都存在于总表",
                purge.keySet().stream().allMatch(id -> PolicyCatalog.get(id) != null));
    }

    private static int countEditable(List<PolicySwitch> rows) {
        int count = 0;
        for (PolicySwitch row : rows) {
            if (PolicyEditorModel.editable(row)) {
                count++;
            }
        }
        return count;
    }

    private void targetsChecks() {
        String good = "A".repeat(63) + "b";
        PolicyEditorModel.Targets parsed = PolicyEditorModel.parseTargets(good + "\n");
        check("合法 64 hex 被接受", parsed.ok() && parsed.values().size() == 1);
        check("大写 hex 规范化成小写",
                parsed.values().get(0).equals(good.toLowerCase(Locale.ROOT)));
        check("非 64 hex 被拒绝",
                !PolicyEditorModel.parseTargets("not-a-sha").ok());
        check("63 hex 被拒绝",
                !PolicyEditorModel.parseTargets("a".repeat(63)).ok());
        check("注释行被忽略",
                PolicyEditorModel.parseTargets("# comment\n\n" + good).ok());
        check("purge 空 targets 阻止保存",
                !PolicyEditorModel.saveBlockReason("purge", List.of()).isEmpty());
        check("purge 有 targets 允许保存",
                PolicyEditorModel.saveBlockReason("purge", List.of(good)).isEmpty());
        check("coexist 空 targets 允许保存",
                PolicyEditorModel.saveBlockReason("coexist", List.of()).isEmpty());
    }

    private void filesystemChecks() {
        Path gameDir = null;
        try {
            gameDir = Files.createTempDirectory("ss-policy-editor-selftest-");
            Path config = gameDir.resolve(PolicyFiles.CONFIG_DIR);
            Files.createDirectories(config);
            Path policy = config.resolve(PolicyFiles.POLICY_FILE);
            String broken = "{ definitely not json";
            Files.writeString(policy, broken, StandardCharsets.UTF_8);

            PolicyFiles files = new PolicyFiles(gameDir);
            PolicyFiles.LoadResult loaded = files.load();
            check("坏 policy.json 被识别", loaded.invalid());
            check("坏 policy.json 回落 coexist",
                    "coexist".equals(loaded.resolved().mode));
            check("坏 policy.json 原文件未被覆盖",
                    Files.readString(policy, StandardCharsets.UTF_8).equals(broken));

            PolicyDocument badPurge = PolicyDocument.defaults();
            badPurge.mode = "purge";
            boolean rejectedPurge = false;
            try {
                files.save(badPurge);
            } catch (RuntimeException expected) {
                rejectedPurge = true;
            }
            check("purge 空 targets 保存被拒绝", rejectedPurge);
            check("拒绝后原文件仍未被覆盖",
                    Files.readString(policy, StandardCharsets.UTF_8).equals(broken));

            PolicyDocument good = PolicyDocument.defaults();
            good.mode = "defend";
            good.by = "PolicyEditorTest";
            PolicyDocument saved = files.save(good);
            check("合法文档保存成功", "defend".equals(saved.mode));
            PolicyFiles.LoadResult readBack = files.load();
            check("保存后读回有效", !readBack.invalid() && "defend".equals(readBack.mode()));
            check("保存后无临时文件残留", noTempFiles(config));

            PolicyDocument badValue = PolicyDocument.defaults();
            badValue.override.put("attachguard", "nonsense");
            boolean rejectedValue = false;
            try {
                files.save(badValue);
            } catch (RuntimeException expected) {
                rejectedValue = true;
            }
            check("非法 override 被拒绝", rejectedValue);
            check("非法 override 未产生半写",
                    files.load().resolved().value("attachguard").equals("block"));
        } catch (Exception error) {
            fail("文件系统自检异常: " + error);
        } finally {
            deleteTree(gameDir);
        }
    }

    private void trustChecks() {
        Path gameDir = null;
        try {
            gameDir = Files.createTempDirectory("ss-trust-selftest-");
            Path config = gameDir.resolve(PolicyFiles.CONFIG_DIR);
            Files.createDirectories(config);
            Path trustFile = config.resolve(PolicyFiles.TRUST_FILE);
            String sha = "c".repeat(64);
            String content = "# header\n"
                    + "{\"path\":\"mods/good.jar\",\"sha256\":\"" + sha + "\"}\n"
                    + "{\"path\":\"mods/bad.jar\",\"sha256\":\"bad\"}\n";
            Files.writeString(trustFile, content, StandardCharsets.UTF_8);
            PolicyFiles files = new PolicyFiles(gameDir);
            TrustFile trust = files.readTrust();
            check("trust 合法行计数", trust.validEntries().size() == 1);
            check("trust 坏行计数", trust.invalidCount() == 1);
            boolean badShaRejected = false;
            try {
                trust.add("mods/new.jar", "xyz", "n");
            } catch (IllegalArgumentException expected) {
                badShaRejected = true;
            }
            check("trust 新增坏 SHA 被拒绝", badShaRejected);
            trust.add("mods/new.jar", "d".repeat(64), "reviewed");
            check("trust 新增合法条目", trust.validEntries().size() == 2);
            check("trust render 不含坏行",
                    !trust.render().contains("mods/bad.jar"));
            TrustFile saved = trust.save();
            check("trust 保存后读回无坏行", saved.invalidCount() == 0
                    && saved.validEntries().size() == 2);
            check("trust 保存保留注释", Files.readString(trustFile).startsWith("# header"));
        } catch (Exception error) {
            fail("trust 自检异常: " + error);
        } finally {
            deleteTree(gameDir);
        }
    }

    private void startupChecks() {
        Path gameDir;
        try {
            gameDir = Files.createTempDirectory("ss-startup-selftest-");
        } catch (Exception error) {
            fail("无法创建启动参数临时目录: " + error);
            return;
        }
        try {
            System.setProperty(StartupArgs.AGENT_JAR_PROPERTY, "C:/tmp/star_sword_mod-2.5.0.jar");
            System.setProperty(StartupArgs.NATIVE_LIB_PROPERTY, "C:/tmp/starsword_jvmti.dll");
            PolicyDocument doc = PolicyDocument.defaults();
            PolicyResolver.Result resolved = PolicyResolver.resolve(doc);
            StartupArgs.Plan plan = StartupArgs.build(gameDir, resolved);
            check("首行是 -agentpath", plan.first().startsWith("-agentpath:"));
            check("包含 -javaagent", plan.text().contains("-javaagent:"));
            check("包含 -Dstar_sword.policy.dir",
                    plan.text().contains("-Dstar_sword.policy.dir="));
            check("包含 order.premain 判据",
                    StartupArgs.orderCriterion().contains("order.premain=first"));
            check("包含 attachguard 初始值",
                    plan.text().contains("-Dstar_sword.attachguard=audit"));
            check("包含 agent.entry=STARTUP_AGENTPATH",
                    plan.text().contains("-Dstar_sword.agent.entry=STARTUP_AGENTPATH"));
        } finally {
            System.clearProperty(StartupArgs.AGENT_JAR_PROPERTY);
            System.clearProperty(StartupArgs.NATIVE_LIB_PROPERTY);
            deleteTree(gameDir);
        }
    }

    private void diagnosticsChecks() {
        Path gameDir = null;
        try {
            gameDir = Files.createTempDirectory("ss-diag-selftest-");
            Path log = gameDir.resolve("logs/star_sword_early.marker");
            Files.createDirectories(log.getParent());
            Files.writeString(log, "early=1\n", StandardCharsets.UTF_8);
            Diagnostics.FileDigest digest = Diagnostics.digest(
                    "logs/star_sword_early.marker", log);
            check("诊断文件存在", digest.exists());
            check("诊断 sha12 长度 12", digest.sha12().length() == 12);
            check("诊断行数正确", digest.lines() == 1);
            check("诊断缺失文件标记 missing",
                    !Diagnostics.digest("missing", gameDir.resolve("nope")).exists());
            String render = Diagnostics.render(gameDir);
            check("诊断文本含 early marker", render.contains("star_sword_early.marker"));
        } catch (Exception error) {
            fail("诊断自检异常: " + error);
        } finally {
            deleteTree(gameDir);
        }
    }

    private void check(String name, boolean condition) {
        total++;
        if (condition) {
            passed++;
            lines.add("[PASS] " + name);
        } else {
            failures.add(name);
            lines.add("[FAIL] " + name);
        }
        cachedLines = List.copyOf(lines);
    }

    private void fail(String name) {
        check(name, false);
    }

    private static boolean noTempFiles(Path dir) {
        try (var stream = Files.list(dir)) {
            return stream.noneMatch(path -> path.getFileName().toString().endsWith(".tmp"));
        } catch (Exception error) {
            return false;
        }
    }

    private static void deleteTree(Path root) {
        if (root == null) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted((left, right) -> right.getNameCount() - left.getNameCount())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (Exception ignored) {
                            // 临时目录清理失败不影响断言。
                        }
                    });
        } catch (Exception ignored) {
            // 同上。
        }
    }
}
