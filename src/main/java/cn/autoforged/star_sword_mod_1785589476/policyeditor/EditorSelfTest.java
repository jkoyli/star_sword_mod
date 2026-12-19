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
        thirdTierActionChecks();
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
        Path lonelyDir = null;
        String previous = System.getProperty(ModsScanner.MODS_DIR_PROPERTY);
        try {
            gameDir = Files.createTempDirectory("ss-third-tier-selftest-");
            Path mods = gameDir.resolve("mods");
            Files.createDirectories(mods);
            writeJar(mods.resolve("star_sword_mod-9.9.9.jar"), "self");
            writeJar(mods.resolve("star_sword_early.jar"), "early-companion");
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
            check("第三档扫描到 mods/ 与 run/mods 的 6 个 jar", jars.size() == 6);
            Map<String, ModsScanner.ModJar> byName = jars.stream().collect(
                    Collectors.toMap(ModsScanner.ModJar::fileName, jar -> jar));
            Map<String, ModsScanner.Kind> kinds = jars.stream().collect(
                    Collectors.toMap(ModsScanner.ModJar::fileName, ModsScanner.ModJar::kind));
            check("W2 本模组按文件名识别",
                    kinds.get("star_sword_mod-9.9.9.jar") == ModsScanner.Kind.SELF);
            check("W2 同目录 star_sword_early.jar companion 判 W2（与 SelfExempt 对齐）",
                    kinds.get("star_sword_early.jar") == ModsScanner.Kind.SELF
                            && !byName.get("star_sword_early.jar").blocked());
            check("W1 平台按平台组件名识别",
                    kinds.get("forge-1.20.1-universal.jar") == ModsScanner.Kind.PLATFORM);
            check("W3 trust 按 SHA/路径识别",
                    kinds.get("trusted.jar") == ModsScanner.Kind.TRUST);
            check("未知 jar 判未授权（tier=3 才拦）",
                    kinds.get("evil.jar") == ModsScanner.Kind.UNAUTHORIZED);
            check("run/mods 下的 jar 也被扫描",
                    kinds.get("nested.jar") == ModsScanner.Kind.UNAUTHORIZED);
            check("未授权行 tier≠3 显示“未授权（tier=3 才拦）”",
                    "未授权（tier=3 才拦）".equals(byName.get("evil.jar").verdict(false))
                            && "未授权（tier=3 才拦）".equals(byName.get("nested.jar").verdict(false)));
            check("未授权行 tier=3 才显示“已拦截”",
                    "已拦截".equals(byName.get("evil.jar").verdict(true)));
            check("W1/W2/W3 行在任何 tier 都显示类别",
                    "W1 平台".equals(byName.get("forge-1.20.1-universal.jar").verdict(true))
                            && "W2 本模组".equals(byName.get("star_sword_early.jar").verdict(true))
                            && "W3 trust".equals(byName.get("trusted.jar").verdict(false))
                            && "W2 本模组".equals(byName.get("star_sword_mod-9.9.9.jar").verdict(false)));
            check("每个 jar 都有 12 位 SHA-12",
                    jars.stream().allMatch(jar -> jar.sha12().length() == 12));
            check("未授权 jar 数量 = 2（early companion 不在其中）",
                    jars.stream().filter(ModsScanner.ModJar::blocked).count() == 2);

            // 反例：单独放置、没有同目录主 jar 的 star_sword_early.jar 仍是未授权。
            lonelyDir = Files.createTempDirectory("ss-early-lonely-");
            Path lonelyMods = lonelyDir.resolve("mods");
            Files.createDirectories(lonelyMods);
            writeJar(lonelyMods.resolve("star_sword_early.jar"), "lonely-early");
            System.setProperty(ModsScanner.MODS_DIR_PROPERTY, lonelyMods.toString());
            List<ModsScanner.ModJar> lonely = ModsScanner.scan(gameDir, trust);
            check("反例：没有主 jar 同级的 star_sword_early.jar 判未授权",
                    lonely.size() == 1
                            && lonely.get(0).kind() == ModsScanner.Kind.UNAUTHORIZED);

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
            deleteTree(lonelyDir);
        }
    }

    private void thirdTierActionChecks() {
        Path gameDir = null;
        Path failDir = null;
        try {
            gameDir = Files.createTempDirectory("ss-third-tier-actions-");
            Path mods = gameDir.resolve("mods");
            Files.createDirectories(mods);
            writeJar(mods.resolve("star_sword_mod-9.9.9.jar"), "self");
            writeJar(mods.resolve("star_sword_early.jar"), "early-companion");
            writeJar(mods.resolve("forge-1.20.1-universal.jar"), "platform");
            writeJar(mods.resolve("approved.jar"), "approved");
            writeJar(mods.resolve("untrusted.jar"), "untrusted");
            writeJar(mods.resolve("super-steve.jar"), "super-steve");
            Path config = gameDir.resolve(PolicyFiles.CONFIG_DIR);
            Files.createDirectories(config);
            Path trustFile = config.resolve(PolicyFiles.TRUST_FILE);
            String approvedSha = ModsScanner.sha256(mods.resolve("approved.jar"));
            Files.writeString(trustFile,
                    "# header\n{\"path\":\"mods/approved.jar\",\"sha256\":\""
                            + approvedSha + "\"}\n",
                    StandardCharsets.UTF_8);
            PolicyFiles files = new PolicyFiles(gameDir);
            TrustFile trust = files.readTrust();

            List<ModsScanner.ModJar> jars = ModsScanner.scan(gameDir, trust);
            Map<String, ModsScanner.ModJar> byName = jars.stream().collect(
                    Collectors.toMap(ModsScanner.ModJar::fileName, jar -> jar));
            ModsScanner.ModJar self = byName.get("star_sword_mod-9.9.9.jar");
            ModsScanner.ModJar early = byName.get("star_sword_early.jar");
            ModsScanner.ModJar platform = byName.get("forge-1.20.1-universal.jar");
            ModsScanner.ModJar approved = byName.get("approved.jar");
            ModsScanner.ModJar untrusted = byName.get("untrusted.jar");
            ModsScanner.ModJar steve = byName.get("super-steve.jar");

            check("动作前置：W2 early companion 不是未授权",
                    early.kind() == ModsScanner.Kind.SELF && !early.blocked());
            check("取消黑名单只对未授权行可操作",
                    ThirdTierActions.canCancelBlacklist(untrusted)
                            && ThirdTierActions.canCancelBlacklist(steve)
                            && !ThirdTierActions.canCancelBlacklist(platform)
                            && !ThirdTierActions.canCancelBlacklist(self)
                            && !ThirdTierActions.canCancelBlacklist(early)
                            && !ThirdTierActions.canCancelBlacklist(approved));
            check("加入黑名单只对 W3 行可操作",
                    ThirdTierActions.canAddBlacklist(approved)
                            && !ThirdTierActions.canAddBlacklist(platform)
                            && !ThirdTierActions.canAddBlacklist(self)
                            && !ThirdTierActions.canAddBlacklist(early)
                            && !ThirdTierActions.canAddBlacklist(untrusted));
            check("W1/W2 加入黑名单被拒绝并提示平台/本模组受保护",
                    ThirdTierActions.rejectReason(platform, ThirdTierActions.Action.BLACKLIST)
                            .contains("平台/本模组受保护")
                            && ThirdTierActions.rejectReason(early, ThirdTierActions.Action.BLACKLIST)
                            .contains("平台/本模组受保护")
                            && ThirdTierActions.rejectReason(self, ThirdTierActions.Action.BLACKLIST)
                            .contains("平台/本模组受保护"));
            check("未授权行不能重复加入黑名单",
                    ThirdTierActions.rejectReason(untrusted, ThirdTierActions.Action.BLACKLIST)
                            .contains("已在黑名单/未授权"));
            check("W3 行不能重复加入白名单",
                    ThirdTierActions.rejectReason(approved, ThirdTierActions.Action.WHITELIST)
                            .contains("已在白名单"));

            // tier=3 时按钮可用（tier 不限制编辑，只影响是否执行拦截）。
            List<ModsScanner.ModJar> selectedUnauthorized = List.of(untrusted, steve, platform);
            check("tier=3 时“取消黑名单”按钮对未授权选中行可用",
                    ThirdTierActions.actionEnabled(selectedUnauthorized,
                            ThirdTierActions.Action.WHITELIST, true));
            check("tier=1 时同样可编辑 trust.jsonl",
                    ThirdTierActions.actionEnabled(selectedUnauthorized,
                            ThirdTierActions.Action.WHITELIST, false));
            check("tier=3 时“加入黑名单”按钮对 W3 选中行可用",
                    ThirdTierActions.actionEnabled(List.of(approved),
                            ThirdTierActions.Action.BLACKLIST, true));
            check("只选中 W1/W2 时两个按钮都不可用",
                    !ThirdTierActions.actionEnabled(List.of(platform, early),
                            ThirdTierActions.Action.WHITELIST, true)
                            && !ThirdTierActions.actionEnabled(List.of(platform, early),
                            ThirdTierActions.Action.BLACKLIST, true));

            // 确认框文案：jar 名、SHA-12、数量、操作后状态与运行中代价。
            String whiteConfirm = ThirdTierActions.confirmMessage(
                    ThirdTierActions.Action.WHITELIST, List.of(untrusted, steve), true);
            check("白名单确认框含 jar 名/SHA-12/数量/操作后状态",
                    whiteConfirm.contains("untrusted.jar")
                            && whiteConfirm.contains(untrusted.sha12())
                            && whiteConfirm.contains("super-steve.jar")
                            && whiteConfirm.contains("2 个")
                            && whiteConfirm.contains("操作后状态")
                            && whiteConfirm.contains("W3 白名单"));
            check("白名单确认框提示撤销 V2–V9/V11 与 V1 不可逆",
                    whiteConfirm.contains("V2–V9/V11") && whiteConfirm.contains("V1")
                            && whiteConfirm.contains("不可逆"));
            String blackConfirm = ThirdTierActions.confirmMessage(
                    ThirdTierActions.Action.BLACKLIST, List.of(approved), true);
            check("黑名单确认框提示 tier=3 下已加载类可能被处置、V1 不可逆、重启恢复",
                    blackConfirm.contains("approved.jar")
                            && blackConfirm.contains("已加载类可能开始被处置")
                            && blackConfirm.contains("V1 不可逆")
                            && blackConfirm.contains("重启进程才能完全恢复"));
            check("tier≠3 的确认框/提示写明只有 tier=3 才会拦",
                    ThirdTierActions.confirmMessage(ThirdTierActions.Action.WHITELIST,
                            List.of(untrusted), false).contains("只有 tier=3 才会拦")
                            && ThirdTierActions.tierNote(false).contains("只有 tier=3 才会拦"));
            check("tier=3 的提示写明未授权会被拦截",
                    ThirdTierActions.tierNote(true).contains("pluginguard.tier=3"));

            // 全选未授权：行下标与未授权数量一致。
            List<Integer> allUnauthorizedRows = ThirdTierActions.unauthorizedRows(jars);
            check("全选未授权返回全部未授权行",
                    allUnauthorizedRows.size() == 2
                            && jars.get(allUnauthorizedRows.get(0)).blocked()
                            && jars.get(allUnauthorizedRows.get(1)).blocked());

            // 多选取消黑名单：只处理未授权行，W1/W2 被拒绝/跳过。
            ThirdTierActions.Result white = ThirdTierActions.apply(
                    List.of(untrusted, steve, platform, early, approved),
                    ThirdTierActions.Action.WHITELIST, trust);
            check("多选取消黑名单：仅 2 个未授权行生效，W1/W2/W3 被跳过",
                    white.applied() == 2 && white.skipped() == 3
                            && white.appliedJars().contains(untrusted)
                            && white.appliedJars().contains(steve));
            try {
                TrustFile saved = trust.save();
                trust = saved;
            } catch (RuntimeException error) {
                fail("取消黑名单写入 trust.jsonl 失败: " + error);
                return;
            }
            String trustText = Files.readString(trustFile, StandardCharsets.UTF_8);
            check("trust.jsonl 增加了未授权 jar 的完整 SHA-256 与路径",
                    trustText.contains(untrusted.sha256())
                            && trustText.contains("mods/untrusted.jar")
                            && trustText.contains(steve.sha256())
                            && trustText.contains("mods/super-steve.jar"));
            check("原有 trust 条目与注释仍在",
                    trustText.contains(approvedSha) && trustText.startsWith("# header"));
            check("trust 保存后无临时文件残留", noTempFiles(config));
            List<ModsScanner.ModJar> afterWhite = ModsScanner.scan(gameDir, trust);
            Map<String, ModsScanner.ModJar> afterWhiteByName = afterWhite.stream().collect(
                    Collectors.toMap(ModsScanner.ModJar::fileName, jar -> jar));
            check("rescan 后未授权行变 W3",
                    afterWhiteByName.get("untrusted.jar").kind() == ModsScanner.Kind.TRUST
                            && afterWhiteByName.get("super-steve.jar").kind() == ModsScanner.Kind.TRUST);
            check("rescan 后 W1/W2/原有 W3 判定不变",
                    afterWhiteByName.get("forge-1.20.1-universal.jar").kind()
                            == ModsScanner.Kind.PLATFORM
                            && afterWhiteByName.get("star_sword_early.jar").kind()
                            == ModsScanner.Kind.SELF
                            && afterWhiteByName.get("approved.jar").kind()
                            == ModsScanner.Kind.TRUST);
            check("rescan 后未授权（黑名单）为空",
                    ThirdTierActions.unauthorizedRows(afterWhite).isEmpty());

            // 重复加入白名单不会重复写条目。
            ThirdTierActions.Result duplicate = ThirdTierActions.apply(
                    List.of(untrusted), ThirdTierActions.Action.WHITELIST, trust);
            check("重复取消黑名单不写重复条目",
                    duplicate.applied() == 0
                            && !duplicate.firstSkipReason().isBlank());

            // 多选加入黑名单：只移除选中的 W3 条目，W1/W2/未授权被跳过，其它 trust 条目保留。
            ModsScanner.ModJar steveW3 = afterWhiteByName.get("super-steve.jar");
            ModsScanner.ModJar untrustedW3 = afterWhiteByName.get("untrusted.jar");
            ModsScanner.ModJar platformW1 = afterWhiteByName.get("forge-1.20.1-universal.jar");
            ModsScanner.ModJar earlyW2 = afterWhiteByName.get("star_sword_early.jar");
            ThirdTierActions.Result black = ThirdTierActions.apply(
                    List.of(steveW3, untrustedW3, platformW1, earlyW2),
                    ThirdTierActions.Action.BLACKLIST, trust);
            check("多选加入黑名单：仅 2 个 W3 行生效，W1/W2 被跳过",
                    black.applied() == 2 && black.skipped() == 2);
            try {
                trust = trust.save();
            } catch (RuntimeException error) {
                fail("加入黑名单写入 trust.jsonl 失败: " + error);
                return;
            }
            String afterBlackText = Files.readString(trustFile, StandardCharsets.UTF_8);
            check("加入黑名单后条目已删除，其它 trust 条目保留",
                    !afterBlackText.contains(untrusted.sha256())
                            && !afterBlackText.contains("mods/untrusted.jar")
                            && !afterBlackText.contains(steve.sha256())
                            && afterBlackText.contains(approvedSha)
                            && afterBlackText.contains("mods/approved.jar"));
            List<ModsScanner.ModJar> afterBlack = ModsScanner.scan(gameDir, trust);
            Map<String, ModsScanner.ModJar> afterBlackByName = afterBlack.stream().collect(
                    Collectors.toMap(ModsScanner.ModJar::fileName, jar -> jar));
            check("rescan 后移出信任的行变回未授权",
                    afterBlackByName.get("untrusted.jar").kind() == ModsScanner.Kind.UNAUTHORIZED
                            && afterBlackByName.get("super-steve.jar").kind()
                            == ModsScanner.Kind.UNAUTHORIZED);
            check("rescan 后 approved.jar 仍是 W3 且 W2 early 不被拦",
                    afterBlackByName.get("approved.jar").kind() == ModsScanner.Kind.TRUST
                            && afterBlackByName.get("star_sword_early.jar").kind()
                            == ModsScanner.Kind.SELF);
            check("rescan 后所有未授权行重新出现在全选里",
                    ThirdTierActions.unauthorizedRows(afterBlack).size() == 2);

            // 写盘失败：trust.jsonl 位置是目录 -> 保存失败，不留半写/临时文件，磁盘状态不变。
            failDir = Files.createTempDirectory("ss-third-tier-writefail-");
            Path failMods = failDir.resolve("mods");
            Files.createDirectories(failMods);
            writeJar(failMods.resolve("pending.jar"), "pending");
            Path failConfig = failDir.resolve(PolicyFiles.CONFIG_DIR);
            Files.createDirectories(failConfig);
            Path failTrust = failConfig.resolve(PolicyFiles.TRUST_FILE);
            Files.createDirectories(failTrust); // 目录占位，模拟写盘失败
            PolicyFiles failFiles = new PolicyFiles(failDir);
            TrustFile failDraft = failFiles.readTrust();
            List<ModsScanner.ModJar> failJars = ModsScanner.scan(failDir, failDraft);
            ModsScanner.ModJar pending = failJars.stream()
                    .filter(jar -> jar.fileName().equals("pending.jar")).findFirst().orElse(null);
            ThirdTierActions.Result failResult = pending == null
                    ? null : ThirdTierActions.apply(List.of(pending),
                    ThirdTierActions.Action.WHITELIST, failDraft);
            boolean failedAsExpected = false;
            if (failResult != null && failResult.applied() == 1) {
                try {
                    failDraft.save();
                } catch (RuntimeException expected) {
                    failedAsExpected = true;
                }
            }
            check("写盘失败被拒绝（没有假装成功）", failedAsExpected);
            check("写盘失败不留半写且磁盘状态不变（原目录仍在、无临时文件、读回为空）",
                    Files.isDirectory(failTrust) && noTempFiles(failConfig)
                            && TrustFile.read(failTrust).validEntries().isEmpty()
                            && failFiles.readTrust().validEntries().isEmpty());
            check("写盘失败后按磁盘重读与内存草稿不一致（调用方必须回滚）",
                    failDraft.validEntries().size() == 1
                            && failFiles.readTrust().validEntries().isEmpty());
        } catch (Exception error) {
            fail("第三档白/黑名单操作自检异常: " + error);
        } finally {
            deleteTree(gameDir);
            deleteTree(failDir);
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
