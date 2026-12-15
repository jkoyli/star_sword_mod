package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyResolver;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicySwitch;

import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * {@code --self-test} 的全部断言。只用 JDK + policy 包，不初始化 Swing、
 * 不读用户目录、不碰真实游戏目录（全部在临时目录里）。
 */
public final class EditorSelfTest {

    /** P3-E 后果段落的独立副本：用于逐字断言 UI 常量没有被改写。 */
    static final String EXPECTED_CONSEQUENCE =
            "第三档是准入制：开启后，mods/ 目录中所有不在白名单（平台/本模组/trust.jsonl）里的 jar "
                    + "都会被立即在内存中打空、拒绝后续接入并摘除其席位——包括你没有主动怀疑过的模组。"
                    + "该操作只对本次进程生效，重启完全恢复；已打空的类无法在进程内还原。"
                    + "开启即视为你已知情并接受该后果。把某个 jar 的 SHA 加入 trust.jsonl 即可放行它。";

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
        documentationChecks();
        thirdTierUiChecks();
        modsScannerChecks();
        targetsChecks();
        filesystemChecks();
        trustChecks();
        startupChecks();
        diagnosticsChecks();
        defaultGameDirChecks();
    }

    private void tableChecks() {
        List<PolicySwitch> rows = PolicyEditorModel.tableRows();
        check("总表展示项数 == PolicyCatalog.switches()", rows.size() == PolicyCatalog.switches().size());
        check("总表至少 24 项（2.6.0 新增 14 项）", rows.size() >= 24);
        check("总表项数派生自 PolicyCatalog，不写死",
                rows.size() == PolicyCatalog.switches().size() && rows.size() > 11);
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
        PolicySwitch self = PolicyCatalog.get("selfguard");
        PolicySwitch counter = PolicyCatalog.get("deathtrap.counter");
        check("attachguard=restart", attach != null && attach.apply() == PolicySwitch.Apply.RESTART);
        check("exitblock=restart", exit != null && exit.apply() == PolicySwitch.Apply.RESTART);
        check("pluginguard=restart", plugin != null && plugin.apply() == PolicySwitch.Apply.RESTART);
        check("seatguard=hot", seat != null && seat.apply().isHot());
        check("selfguard=hot 且默认 report",
                self != null && self.apply().isHot() && "report".equals(self.defaultValue()));
        check("seatguard 默认 readd-own",
                seat != null && "readd-own".equals(seat.defaultValue()));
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

    private void documentationChecks() {
        for (String mode : PolicyCatalog.MODES) {
            List<String> docs = PolicyCatalog.modeDocs(mode);
            check("模式 " + mode + " 有 3–5 行说明", docs.size() >= 3 && docs.size() <= 5);
            String joined = String.join("\n", docs);
            check("模式 " + mode + " 文案非空", !joined.isBlank());
            check("模式 " + mode + " 文案包含“代价”", joined.contains("代价"));
            check("模式 " + mode + " 文案包含“做什么”", joined.contains("做什么"));
        }
        for (PolicySwitch item : PolicyCatalog.switches()) {
            Map<String, String> docs = PolicyCatalog.valueDocs(item.id());
            check("开关 " + item.id() + " 有 scopeDoc",
                    !PolicyCatalog.scopeDoc(item.id()).isBlank());
            for (String value : item.values()) {
                String doc = docs.get(value);
                check("开关 " + item.id() + " 档位 " + value + " 有中文说明",
                        doc != null && !doc.isBlank() && containsHan(doc));
            }
        }

        String block = PolicyEditorFrame.saveBlockText("purge", List.of());
        check("purge 空 targets 保存禁用原因为中文",
                !block.isBlank() && block.contains("至少") && block.contains("targets"));
        check("purge 有 targets 不阻止保存",
                PolicyEditorFrame.saveBlockText("purge", List.of("a".repeat(64))).isEmpty());
        check("coexist 空 targets 不阻止保存",
                PolicyEditorFrame.saveBlockText("coexist", List.of()).isEmpty());

        PolicyDocument purge = PolicyDocument.defaults();
        purge.mode = "purge";
        List<PolicyDocument.PolicyError> errors = PolicyEditorFrame.structuredErrors(purge);
        check("purge 空 targets 报结构化 code",
                errors.stream().anyMatch(e -> "purge_requires_targets".equals(e.code())));
        check("结构化错误带 targets=0 参数",
                errors.stream().anyMatch(e -> "purge_requires_targets".equals(e.code())
                        && "0".equals(e.param("targets"))));
        check("中文映射不是英文原串",
                PolicyEditorFrame.errorMessage(errors.get(0)).contains("purge 档必须先指定")
                        && !PolicyEditorFrame.errorMessage(errors.get(0))
                        .startsWith("purge requires"));
        check("修复建议可操作",
                PolicyEditorFrame.errorRepair(errors.get(0)).contains("targets")
                        && PolicyEditorFrame.errorRepair(errors.get(0)).contains("defend"));

        PolicyDocument defend = PolicyEditorFrame.forceDefend(purge);
        check("改为 defend 只改档位", "defend".equals(defend.mode)
                && defend.pluginguardTargets.isEmpty());
        check("改为 defend 后结构化错误清空",
                PolicyEditorFrame.structuredErrors(defend).isEmpty());
    }

    private void thirdTierUiChecks() {
        check("页签数量 = 6", PolicyEditorFrame.TAB_TITLES.size() == 6);
        check("第三档页签存在", PolicyEditorFrame.TAB_TITLES.contains(PolicyEditorFrame.TAB_THIRD_TIER));
        int switches = PolicyEditorFrame.TAB_TITLES.indexOf(PolicyEditorFrame.TAB_SWITCHES);
        int third = PolicyEditorFrame.TAB_TITLES.indexOf(PolicyEditorFrame.TAB_THIRD_TIER);
        int targets = PolicyEditorFrame.TAB_TITLES.indexOf(PolicyEditorFrame.TAB_TARGETS);
        check("第三档页签在“开关总表”与“targets”之间",
                switches >= 0 && third == switches + 1 && targets == third + 1);
        check("第三档后果段落逐字一致",
                EXPECTED_CONSEQUENCE.equals(PolicyEditorFrame.THIRD_TIER_CONSEQUENCE));
        check("第三档后果段落与扫描器同源",
                PolicyEditorFrame.THIRD_TIER_CONSEQUENCE.equals(ModsScanner.CONSEQUENCE_TEXT));

        String reason = PolicyEditorFrame.saveFailureReason(
                new PolicyStore.PolicyStoreException(
                        "cannot write C:/game/config/star_sword/policy.json: AccessDeniedException"));
        check("保存失败原因是中文", containsHan(reason));
        check("保存失败原因不含英文异常原串",
                !reason.contains("cannot write") && !reason.contains("AccessDeniedException"));
        check("保存失败修复建议是中文",
                containsHan(PolicyEditorFrame.saveFailureRepair(
                        new PolicyStore.PolicyStoreException("read-back mismatch: wrote x but read y"))));
        check("保存失败原因不是验证异常的英文原串",
                !PolicyEditorFrame.saveFailureReason(
                                new PolicyStore.PolicyStoreException("invalid policy: bad value"))
                        .contains("invalid policy"));

        Path failedPolicy = Path.of("C:/game/config/star_sword/policy.json");
        String deniedWithPath = PolicyEditorFrame.saveFailureReason(
                new PolicyStore.PolicyStoreException(
                        "cannot write " + failedPolicy + ": AccessDeniedException",
                        new AccessDeniedException(failedPolicy.toString()), failedPolicy));
        check("没有写入权限原因带出实际 policy.json 路径",
                deniedWithPath.contains("没有写入权限")
                        && deniedWithPath.contains(failedPolicy.toString()));
        String deniedFallback = PolicyEditorFrame.saveFailureReason(
                new AccessDeniedException("denied"), failedPolicy);
        check("异常未携带目标时仍用当前 policy.json 补全路径",
                deniedFallback.contains("没有写入权限")
                        && deniedFallback.contains(failedPolicy.toString()));
    }

    private void modsScannerChecks() {
        Path gameDir = null;
        Path overrideDir = null;
        String previous = System.getProperty(ModsScanner.MODS_DIR_PROPERTY);
        try {
            gameDir = Files.createTempDirectory("ss-third-tier-selftest-");
            Path mods = gameDir.resolve("mods");
            Files.createDirectories(mods);
            writeJar(mods.resolve("star_sword_mod-9.9.9.jar"), "self");
            writeJar(mods.resolve("forge-1.20.1-universal.jar"), "platform");
            writeJar(mods.resolve("trusted.jar"), "trusted");
            writeJar(mods.resolve("evil.jar"), "evil");
            Path runMods = gameDir.resolve("run/mods");
            Files.createDirectories(runMods);
            writeJar(runMods.resolve("nested.jar"), "nested");
            String trustedSha = ModsScanner.sha256(mods.resolve("trusted.jar"));
            Path config = gameDir.resolve(PolicyFiles.CONFIG_DIR);
            Files.createDirectories(config);
            Files.writeString(config.resolve(PolicyFiles.TRUST_FILE),
                    "{\"path\":\"mods/trusted.jar\",\"sha256\":\"" + trustedSha + "\"}\n",
                    StandardCharsets.UTF_8);
            TrustFile trust = TrustFile.read(config.resolve(PolicyFiles.TRUST_FILE));
            List<ModsScanner.ModJar> jars = ModsScanner.scan(gameDir, trust);
            check("第三档扫描到 mods/ 与 run/mods 的 5 个 jar", jars.size() == 5);
            Map<String, ModsScanner.Kind> kinds = jars.stream().collect(
                    Collectors.toMap(ModsScanner.ModJar::fileName, ModsScanner.ModJar::kind));
            check("W2 本模组按文件名识别",
                    kinds.get("star_sword_mod-9.9.9.jar") == ModsScanner.Kind.SELF);
            check("W1 平台按平台组件名识别",
                    kinds.get("forge-1.20.1-universal.jar") == ModsScanner.Kind.PLATFORM);
            check("W3 trust 按 SHA/路径识别",
                    kinds.get("trusted.jar") == ModsScanner.Kind.TRUST);
            check("未知 jar 判未授权（将被拦）",
                    kinds.get("evil.jar") == ModsScanner.Kind.UNAUTHORIZED);
            check("run/mods 下的 jar 也被扫描",
                    kinds.get("nested.jar") == ModsScanner.Kind.UNAUTHORIZED);
            check("每个 jar 都有 12 位 SHA-12",
                    jars.stream().allMatch(jar -> jar.sha12().length() == 12));
            check("未授权 jar 数量 = 2",
                    jars.stream().filter(ModsScanner.ModJar::blocked).count() == 2);

            overrideDir = Files.createTempDirectory("ss-mods-dir-override-");
            Path custom = overrideDir.resolve("mods");
            Files.createDirectories(custom);
            writeJar(custom.resolve("only.jar"), "only");
            System.setProperty(ModsScanner.MODS_DIR_PROPERTY, custom.toString());
            List<ModsScanner.ModJar> only = ModsScanner.scan(gameDir, trust);
            check("-Dstar_sword.mods.dir 覆盖后只扫该目录",
                    only.size() == 1 && only.get(0).fileName().equals("only.jar"));
        } catch (Exception error) {
            fail("第三档扫描自检异常: " + error);
        } finally {
            if (previous == null) {
                System.clearProperty(ModsScanner.MODS_DIR_PROPERTY);
            } else {
                System.setProperty(ModsScanner.MODS_DIR_PROPERTY, previous);
            }
            deleteTree(gameDir);
            deleteTree(overrideDir);
        }
    }

    private static void writeJar(Path file, String content) throws Exception {
        Files.writeString(file, content, StandardCharsets.UTF_8);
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
            var mtimeBefore = Files.getLastModifiedTime(policy);
            boolean rejectedPurge = false;
            try {
                files.save(badPurge);
            } catch (RuntimeException expected) {
                rejectedPurge = true;
            }
            check("purge 空 targets 保存被拒绝", rejectedPurge);
            check("拒绝后原文件仍未被覆盖",
                    Files.readString(policy, StandardCharsets.UTF_8).equals(broken));
            check("拒绝后 policy.json mtime 不变",
                    Files.getLastModifiedTime(policy).equals(mtimeBefore));

            PolicyDocument defendRescue = PolicyEditorFrame.forceDefend(badPurge);
            PolicyDocument savedRescue = files.save(defendRescue);
            check("改为 defend 并保存成功", "defend".equals(savedRescue.mode)
                    && Files.readString(policy, StandardCharsets.UTF_8).contains("\"defend\""));
            check("改为 defend 后可读回", "defend".equals(files.load().mode()));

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
            Path fakeJar = gameDir.resolve("star_sword_mod-test.jar");
            Path fakeDll = gameDir.resolve("starsword_jvmti.dll");
            Files.write(fakeJar, new byte[]{1});
            Files.write(fakeDll, new byte[]{1});
            System.setProperty(StartupArgs.AGENT_JAR_PROPERTY, fakeJar.toString());
            System.setProperty(StartupArgs.NATIVE_LIB_PROPERTY, fakeDll.toString());
            PolicyDocument doc = PolicyDocument.defaults();
            PolicyResolver.Result resolved = PolicyResolver.resolve(doc);
            StartupArgs.Plan plan = StartupArgs.build(gameDir, resolved);
            check("首行是 -agentpath", plan.first().startsWith("-agentpath:"));
            check("选项串可单独复制且包含 log/selftest",
                    plan.agentPathOptions().contains("log=")
                            && plan.agentPathOptions().contains("selftest=1"));
            check("包含 -javaagent", plan.text().contains("-javaagent:"));
            check("包含 -Dstar_sword.policy.dir",
                    plan.text().contains("-Dstar_sword.policy.dir="));
            check("包含 order.premain 判据",
                    StartupArgs.orderCriterion().contains("order.premain=first"));
            check("包含 attachguard 初始值",
                    plan.text().contains("-Dstar_sword.attachguard=block"));
            check("包含 agent.entry=STARTUP_AGENTPATH",
                    plan.text().contains("-Dstar_sword.agent.entry=STARTUP_AGENTPATH"));
            Path spacedDir = gameDir.resolve("dir with space");
            Files.createDirectories(spacedDir);
            Path spacedDll = spacedDir.resolve("starsword_jvmti.dll");
            Files.write(spacedDll, new byte[]{1});
            System.setProperty(StartupArgs.NATIVE_LIB_PROPERTY, spacedDll.toString());
            StartupArgs.Plan spaced = StartupArgs.build(gameDir, resolved);
            check("带空格路径时选项串仍可单独复制",
                    spaced.agentPathOptions().contains("log=")
                            && spaced.agentPathOptions().contains("selftest=1"));
            // 显式指定一个不存在的 DLL：不得输出 -agentpath（否则 JVM 初始化直接退出）。
            System.setProperty(StartupArgs.NATIVE_LIB_PROPERTY,
                    gameDir.resolve("missing/starsword_jvmti.dll").toString());
            StartupArgs.Plan fallback = StartupArgs.build(gameDir, resolved, false);
            check("DLL 不存在时不输出 -agentpath", !fallback.text().contains("-agentpath:"));
            check("DLL 不存在时仍输出 -javaagent", fallback.text().contains("-javaagent:"));
            check("DLL 不存在时进场标记降为 STARTUP_JAVAAGENT",
                    fallback.text().contains("-Dstar_sword.agent.entry=STARTUP_JAVAAGENT"));
        } catch (Exception error) {
            fail("启动参数自测失败: " + error);
        } finally {
            System.clearProperty(StartupArgs.AGENT_JAR_PROPERTY);
            System.clearProperty(StartupArgs.NATIVE_LIB_PROPERTY);
            deleteTree(gameDir);
        }
    }

    private void defaultGameDirChecks() {
        String previousHome = System.getProperty("user.home");
        Path home = null;
        Path valid = null;
        try {
            home = Files.createTempDirectory("ss-prefs-home-");
            valid = Files.createTempDirectory("ss-prefs-valid-");
            System.setProperty("user.home", home.toString());

            EditorPrefs.saveGameDir(Path.of("C:\\WINDOWS\\system32"));
            Path badRemembered = EditorPrefs.loadGameDir();
            check("偏好文件里的 System32 路径可复现",
                    badRemembered != null && PolicyEditorMain.isWindowsSystemDir(badRemembered));
            Path chosen = PolicyEditorMain.defaultGameDir();
            check("记住的 System32 不被 defaultGameDir 采用",
                    chosen != null && !PolicyEditorMain.isWindowsSystemDir(chosen));

            EditorPrefs.saveGameDir(Path.of("c:\\windows\\system32\\"));
            check("偏好里大小写/末尾分隔符不同的 System32 也被拒绝",
                    !PolicyEditorMain.isWindowsSystemDir(PolicyEditorMain.defaultGameDir()));
            check("isWindowsSystemDir 识别 system32/syswow64/windows 并忽略大小写",
                    PolicyEditorMain.isWindowsSystemDir(Path.of("C:\\Windows\\System32"))
                            && PolicyEditorMain.isWindowsSystemDir(Path.of("C:\\Windows\\SysWOW64\\"))
                            && PolicyEditorMain.isWindowsSystemDir(Path.of("c:\\WINDOWS")));

            EditorPrefs.saveGameDir(valid);
            check("合法记忆目录仍优先采用",
                    valid.toAbsolutePath().normalize().equals(PolicyEditorMain.defaultGameDir()));
            check("普通目录不被判成系统目录",
                    !PolicyEditorMain.isWindowsSystemDir(valid));
        } catch (Exception error) {
            fail("默认游戏目录自检异常: " + error);
        } finally {
            if (previousHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", previousHome);
            }
            deleteTree(home);
            deleteTree(valid);
        }
    }

    private void diagnosticsChecks() {
        Path gameDir = null;
        try {
            gameDir = Files.createTempDirectory("ss-diag-selftest-");
            Path log = gameDir.resolve("logs/star_sword_early.marker");
            Files.createDirectories(log.getParent());
            Files.writeString(log, "early=1\n", StandardCharsets.UTF_8);
            Path heartbeat = gameDir.resolve("logs/star_sword.heartbeat");
            Files.writeString(heartbeat, "pid=1 ts=2 cflh=3\n", StandardCharsets.UTF_8);
            Path mods = gameDir.resolve("mods");
            Files.createDirectories(mods);
            writeJar(mods.resolve("plugin.jar"), "plugin");
            Diagnostics.FileDigest digest = Diagnostics.digest(
                    "logs/star_sword_early.marker", log);
            check("诊断文件存在", digest.exists());
            check("诊断 sha12 长度 12", digest.sha12().length() == 12);
            check("诊断行数正确", digest.lines() == 1);
            check("诊断缺失文件标记 missing",
                    !Diagnostics.digest("missing", gameDir.resolve("nope")).exists());
            check("诊断插件 jar 数 = 1", Diagnostics.pluginJarCount(gameDir) == 1);
            String render = Diagnostics.render(gameDir);
            check("诊断文本含 early marker", render.contains("star_sword_early.marker"));
            check("诊断文本含 heartbeat", render.contains("star_sword.heartbeat"));
            check("诊断文本含插件 jar 数", render.contains("plugin jars: 1"));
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

    private static boolean containsHan(String text) {
        return text != null && text.codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF);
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
