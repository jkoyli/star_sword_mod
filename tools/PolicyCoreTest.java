import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyResolver;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyStatus;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicySwitch;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * P0 离线自检：总表 / 默认值 / 优先级 / 坏文件回落 / coexist 强制回落 /
 * purge 降级 / 200ms 热加载 / state.tsv 往返 / order.premain / 原子写。
 *
 * <p>编译：{@code javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-test tools\PolicyCoreTest.java}
 * <p>运行：{@code java -cp "build\tools-test;build\classes\java\main" PolicyCoreTest}
 */
public final class PolicyCoreTest {

    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);

    private static int checks;
    private static int failures;
    private static Path root;

    public static void main(String[] args) throws Exception {
        root = Files.createTempDirectory("policy-core-test");
        System.setProperty("star_sword.policy.log", root.resolve("logs/star_sword_policy.log").toString());
        try {
            catalog();
            defaults();
            precedence();
            baseline();
            loadFallback();
            forcedCoexist();
            purge();
            stateRoundTrip();
            atomicSave();
            orderAndPlugins();
            hotReload();
            status();
            shippedConfig();
        } finally {
            System.clearProperty("star_sword.policy.log");
            System.clearProperty("star_sword.agent.entry");
            System.clearProperty("star_sword.plugins.seen");
            deleteTree(root);
        }
        System.out.println();
        System.out.println(checks + " checks (" + failures + " failed)");
        if (failures > 0) {
            System.exit(1);
        }
    }

    // ---------------------------------------------------------------- catalog

    private static void catalog() {
        section("catalog");
        List<PolicySwitch> switches = PolicyCatalog.switches();
        check("catalog.size>=24", switches.size() >= 24);

        Set<String> expected = new LinkedHashSet<>(List.of(
                "policy.mode", "attachguard", "exitblock", "pluginguard", "seatguard",
                "selfguard", "deathtrap.counter", "deathtrap.yield", "contractl2", "s3",
                "dispatch", "pluginguard.tier", "learn", "deathtrap.closeall",
                "deathtrap.panic", "jvmtilock.mode", "serviceGuard", "eventgate",
                "mixinguard", "injectguard", "fieldguard", "libguard", "threadguard",
                "daemon", "renderguard"));
        eq("catalog.ids.exact", expected, new LinkedHashSet<>(PolicyCatalog.ids()));
        eq("catalog.modes", List.of("coexist", "defend", "purge"), PolicyCatalog.MODES);
        eq("catalog.defaultMode", "coexist", PolicyCatalog.DEFAULT_MODE);

        for (PolicySwitch item : switches) {
            check("catalog.defaultInValues." + item.id(), item.values().contains(item.defaultValue()));
            Map<String, String> docs = PolicyCatalog.valueDocs(item.id());
            eq("catalog.valueDocs.count." + item.id(), item.values().size(), docs.size());
            check("catalog.scopeDoc." + item.id(),
                    !PolicyCatalog.scopeDoc(item.id()).isBlank());
            for (String value : item.values()) {
                String doc = docs.get(value);
                check("catalog.valueDoc." + item.id() + "." + value,
                        doc != null && !doc.isBlank() && doc.chars().anyMatch(
                                c -> c >= 0x4E00 && c <= 0x9FFF));
            }
        }
        for (String mode : PolicyCatalog.MODES) {
            List<String> docs = PolicyCatalog.modeDocs(mode);
            check("catalog.modeDocs.range." + mode, docs.size() >= 3 && docs.size() <= 5);
            String joined = String.join("\n", docs);
            check("catalog.modeDocs.nonEmpty." + mode, !joined.isBlank());
            check("catalog.modeDocs.cost." + mode, joined.contains("代价"));
        }
        for (String mode : PolicyCatalog.MODES) {
            Map<String, String> map = PolicyCatalog.modeMap(mode);
            eq("catalog.modeMap.entries." + mode,
                    switches.size() - 1 - PolicyCatalog.BASELINE_IDS.size(), map.size());
            for (Map.Entry<String, String> entry : map.entrySet()) {
                PolicySwitch item = PolicyCatalog.get(entry.getKey());
                check("catalog.modeMap.valid." + mode + "." + entry.getKey(),
                        item != null && item.accepts(entry.getValue()));
            }
        }

        // 席位：默认从 off 改成 readd-own，coexist 也必须给 readd-own（只加回我方）。
        PolicySwitch seat = PolicyCatalog.get("seatguard");
        check("catalog.seatguard.present", seat != null);
        if (seat != null) {
            eq("catalog.seatguard.default", "readd-own", seat.defaultValue());
            eq("catalog.seatguard.values", List.of("off", "readd-own", "strip-foreign"),
                    seat.values());
            check("catalog.seatguard.hot", seat.apply().isHot());
            check("catalog.seatguard.stripForeign.destructive", seat.destructive("strip-foreign"));
            check("catalog.seatguard.readdOwn.notDestructive", !seat.destructive("readd-own"));
        }
        eq("catalog.coexist.seatguard", "readd-own",
                PolicyCatalog.coexistSafeValue("seatguard"));

        // 自保护：11 项里的新开关；默认 report，三个档位映射全给保守的 report。
        PolicySwitch self = PolicyCatalog.get("selfguard");
        check("catalog.selfguard.present", self != null);
        if (self != null) {
            eq("catalog.selfguard.values", List.of("off", "report", "restore"), self.values());
            eq("catalog.selfguard.default", "report", self.defaultValue());
            check("catalog.selfguard.hot", self.apply().isHot());
            check("catalog.selfguard.report.notDestructive", !self.destructive("report"));
            // restore 是用户显式同意的能力，不是 coexist 要强制回落的“主动清除档”。
            check("catalog.selfguard.restore.notCoexistForced", !self.destructive("restore"));
        }
        eq("catalog.selfguard.group", "selfguard", self == null ? null : self.group());
        eq("catalog.selfguard.groupTitle", "自保护", PolicyCatalog.groupTitle("selfguard"));
        for (String mode : PolicyCatalog.MODES) {
            eq("catalog.selfguard.mode." + mode, "report",
                    PolicyCatalog.modeMap(mode).get("selfguard"));
        }
    }

    // --------------------------------------------------------------- defaults

    private static void defaults() {
        section("defaults");
        PolicyDocument document = PolicyDocument.defaults();
        eq("defaults.validate.empty", List.of(), document.validate());
        eq("defaults.validateStructured.empty", List.of(), document.validateStructured());
        eq("defaults.override.empty", 0, document.override.size());
        eq("defaults.targets.empty", 0, document.pluginguardTargets.size());
        eq("defaults.mode", "coexist", document.mode);

        PolicyResolver.Result resolved = PolicyResolver.resolve(document);
        eq("defaults.resolved.mode", "coexist", resolved.mode);
        check("defaults.resolved.noForced", !resolved.forcedCoexist);
        eq("defaults.resolved.errors", List.of(), resolved.errors);
        for (PolicySwitch item : PolicyCatalog.switches()) {
            eq("defaults.value." + item.id(), item.defaultValue(), resolved.value(item.id()));
        }
        for (String mode : PolicyCatalog.MODES) {
            for (Map.Entry<String, String> entry : PolicyCatalog.modeMap(mode).entrySet()) {
                check("catalog.coexistSafe.valid." + entry.getKey(),
                        PolicyCatalog.get(entry.getKey()).accepts(PolicyCatalog.coexistSafeValue(entry.getKey())));
            }
        }

        PolicyDocument bad = PolicyDocument.defaults();
        bad.version = 0;
        bad.mode = "bogus";
        bad.override.put("no_such_switch", "x");
        bad.override.put("attachguard", "nonsense");
        bad.pluginguardTargets.add("not-sha");
        Set<String> codes = new LinkedHashSet<>();
        for (PolicyDocument.PolicyError error : bad.validateStructured()) {
            codes.add(error.code());
        }
        check("structured.version", codes.contains("version_not_positive"));
        check("structured.mode", codes.contains("unknown_mode"));
        check("structured.unknownSwitch", codes.contains("unknown_switch"));
        check("structured.badValue", codes.contains("bad_value"));
        check("structured.badTarget", codes.contains("bad_target_sha"));
    }

    // ------------------------------------------------------------- precedence

    private static void precedence() {
        section("precedence");
        PolicyDocument document = PolicyDocument.defaults();
        document.override.put("s3", "audit");
        PolicyResolver.Result resolved = PolicyResolver.resolve(document);
        eq("precedence.override.value.s3", "audit", resolved.value("s3"));
        eq("precedence.override.source.s3", PolicyResolver.Source.OVERRIDE, resolved.source("s3"));
        eq("precedence.mode.map.s3", "dryrun", PolicyCatalog.modeMap("coexist").get("s3"));
        check("precedence.override.beats.mode", !"dryrun".equals(resolved.value("s3")));

        PolicyDocument defend = PolicyDocument.defaults();
        defend.mode = "defend";
        PolicyResolver.Result defended = PolicyResolver.resolve(defend);
        eq("precedence.mode.value.attachguard", "block", defended.value("attachguard"));
        eq("precedence.mode.source.attachguard", PolicyResolver.Source.BASELINE,
                defended.source("attachguard"));
        eq("precedence.mode.noOverride.contractl2", "dryrun", defended.value("contractl2"));
        check("precedence.baseline.notInModeMap",
                !PolicyCatalog.modeMap("defend").containsKey("attachguard"));

        PolicyDocument withOverride = defend.copy();
        withOverride.override.put("attachguard", "off");
        PolicyResolver.Result overridden = PolicyResolver.resolve(withOverride);
        eq("precedence.overrideBeatsMode.value", "off", overridden.value("attachguard"));
        eq("precedence.overrideBeatsMode.source", PolicyResolver.Source.OVERRIDE,
                overridden.source("attachguard"));
    }

    // ------------------------------------------------------------- baseline

    private static void baseline() {
        section("baseline");
        for (String mode : PolicyCatalog.MODES) {
            PolicyDocument document = PolicyDocument.defaults();
            document.mode = mode;
            PolicyResolver.Result resolved = PolicyResolver.resolve(document);
            eq("baseline." + mode + ".attachguard", "block", resolved.value("attachguard"));
            eq("baseline." + mode + ".jvmtilock", "error", resolved.value("jvmtilock.mode"));
            eq("baseline." + mode + ".injectguard", "deny", resolved.value("injectguard"));
            eq("baseline." + mode + ".attachguard.source", PolicyResolver.Source.BASELINE,
                    resolved.source("attachguard"));
            eq("baseline." + mode + ".jvmtilock.source", PolicyResolver.Source.BASELINE,
                    resolved.source("jvmtilock.mode"));
            eq("baseline." + mode + ".injectguard.source", PolicyResolver.Source.BASELINE,
                    resolved.source("injectguard"));
        }
    }

    // ------------------------------------------------------------- load errors

    private static void loadFallback() throws IOException {
        section("loadFallback");
        Path dir = root.resolve("fallback");
        Files.createDirectories(dir);
        Path file = dir.resolve("policy.json");
        PolicyStore store = new PolicyStore(dir);

        PolicyStore.LoadResult missing = store.load();
        check("load.missing.notInvalid", !missing.invalid());
        eq("load.missing.mode", "coexist", missing.document().mode);
        check("load.missing.isMissing", missing.missing());
        check("load.missing.noForced", !missing.forcedCoexist());

        Files.writeString(file, "{ \"mode\": ", StandardCharsets.UTF_8);
        PolicyStore.LoadResult broken = store.load();
        check("load.badJson.invalid", broken.invalid());
        eq("load.badJson.mode", "coexist", broken.document().mode);
        eq("load.badJson.resolvedMode", "coexist", broken.resolved().mode);
        check("load.badJson.hasError", broken.error() != null && !broken.error().isBlank());

        write(file, "{\"version\":1,\"mode\":\"pwn\",\"override\":{},\"pluginguardTargets\":[]}");
        PolicyStore.LoadResult badMode = store.load();
        check("load.badMode.invalid", badMode.invalid());
        eq("load.badMode.fallback", "coexist", badMode.document().mode);

        write(file, "{\"mode\":\"coexist\",\"override\":{\"attachguard\":\"explode\"}}");
        PolicyStore.LoadResult badValue = store.load();
        check("load.badOverrideValue.invalid", badValue.invalid());

        // 旧 exitblock=scan：兼容为 log，不整份回落，并产生 deprecated-scan diff。
        write(file, "{\"version\":1,\"mode\":\"coexist\",\"override\":{\"exitblock\":\"scan\"}}");
        PolicyStore.LoadResult legacyScan = store.load();
        check("load.legacyScan.notInvalid", !legacyScan.invalid());
        eq("load.legacyScan.effective", "log", legacyScan.resolved().value("exitblock"));
        check("load.legacyScan.diff", legacyScan.diffs().stream().anyMatch(d ->
                "exitblock".equals(d.id()) && "scan".equals(d.declared())
                        && "log".equals(d.effective())
                        && "deprecated-scan".equals(d.reason())));
        check("load.legacyScan.accepted", PolicyCatalog.get("exitblock").accepts("log")
                && !PolicyCatalog.get("exitblock").accepts("scan"));

        write(file, "{\"mode\":\"coexist\",\"override\":{\"nope\":\"on\"}}");
        check("load.badOverrideId.invalid", store.load().invalid());

        write(file, "{\"mode\":\"coexist\",\"pluginguardTargets\":[\"abc\"]}");
        check("load.badTarget.invalid", store.load().invalid());

        write(file, "{\"mode\":\"coexist\",\"override\":[]}");
        check("load.badOverrideType.invalid", store.load().invalid());

        write(file, "{\"version\":1,\"mode\":\"defend\",\"override\":{\"s3\":\"audit\"},"
                + "\"pluginguardTargets\":[],\"updatedAt\":\"2026-12-14T00:00:00Z\",\"by\":\"test\"}");
        PolicyStore.LoadResult valid = store.load();
        check("load.valid.notInvalid", !valid.invalid());
        eq("load.valid.mode", "defend", valid.document().mode);
        eq("load.valid.override", "audit", valid.resolved().value("s3"));
        eq("load.valid.source", PolicyResolver.Source.OVERRIDE, valid.resolved().source("s3"));
    }

    // ---------------------------------------------------------- forced coexist

    private static void forcedCoexist() {
        section("forcedCoexist");
        Map<String, String> dangerous = new LinkedHashMap<>();
        dangerous.put("pluginguard", "neutralize");
        dangerous.put("seatguard", "strip-foreign");
        dangerous.put("deathtrap.counter", "hollow");
        dangerous.put("contractl2", "block");
        dangerous.put("s3", "enforce");

        for (Map.Entry<String, String> entry : dangerous.entrySet()) {
            String id = entry.getKey();
            PolicyDocument document = PolicyDocument.defaults();
            document.override.put(id, entry.getValue());
            document.pluginguardTargets.add(SHA_A);
            PolicyResolver.Result resolved = PolicyResolver.resolve(document);

            String safe = PolicyCatalog.coexistSafeValue(id);
            check("forced.coexist.isForced." + id, resolved.isForced(id));
            eq("forced.coexist.value." + id, safe, resolved.value(id));
            eq("forced.coexist.notOriginal." + id, false, resolved.value(id).equals(entry.getValue()));
            PolicyResolver.Forced event = findForced(resolved, id);
            check("forced.coexist.event." + id, event != null);
            if (event != null) {
                eq("forced.coexist.event.from." + id, entry.getValue(), event.from());
                eq("forced.coexist.event.to." + id, safe, event.to());
                check("forced.coexist.event.reason." + id,
                        event.reason() != null && !event.reason().isBlank());
            }
            check("forced.coexist.flag." + id, resolved.forcedCoexist);
        }

        PolicyDocument harmless = PolicyDocument.defaults();
        harmless.override.put("s3", "audit");
        PolicyResolver.Result noForce = PolicyResolver.resolve(harmless);
        check("forced.coexist.safeOverride.notForced", !noForce.forcedCoexist);

        // 独立基线的显式降级是 override，不被 coexist 强制回落/改写；exitblock block 也可显式开启。
        PolicyDocument baselineOverride = PolicyDocument.defaults();
        baselineOverride.override.put("attachguard", "audit");
        baselineOverride.override.put("exitblock", "block");
        PolicyResolver.Result baselineResult = PolicyResolver.resolve(baselineOverride);
        eq("baseline.override.attachguard", "audit", baselineResult.value("attachguard"));
        eq("baseline.override.attachguard.source", PolicyResolver.Source.OVERRIDE,
                baselineResult.source("attachguard"));
        eq("baseline.override.exitblock", "block", baselineResult.value("exitblock"));
        check("baseline.override.notForced", !baselineResult.forcedCoexist);

        PolicyDocument defend = PolicyDocument.defaults();
        defend.mode = "defend";
        PolicyResolver.Result defended = PolicyResolver.resolve(defend);
        check("forced.defend.destructiveAllowed", !defended.forcedCoexist);
        eq("forced.defend.attachguard", "block", defended.value("attachguard"));

        PolicyDocument purge = PolicyDocument.defaults();
        purge.mode = "purge";
        purge.pluginguardTargets.add(SHA_B);
        PolicyResolver.Result purged = PolicyResolver.resolve(purge);
        check("forced.purge.targeted.notForced", !purged.forcedCoexist);
        eq("forced.purge.pluginguard", "neutralize", purged.value("pluginguard"));
        // 同意模型：selfguard=restore 是用户显式选择，coexist 不强制回落成 report。
        eq("forced.purge.selfguard.value", "report", purged.value("selfguard"));

        PolicyDocument consent = PolicyDocument.defaults();
        consent.override.put("selfguard", "restore");
        PolicyResolver.Result consented = PolicyResolver.resolve(consent);
        eq("consent.selfguardRestore.value", "restore", consented.value("selfguard"));
        eq("consent.selfguardRestore.source", PolicyResolver.Source.OVERRIDE,
                consented.source("selfguard"));
        check("consent.selfguardRestore.notForced", !consented.isForced("selfguard"));
    }

    // ------------------------------------------------------------------- purge

    private static void purge() throws IOException {
        section("purge");
        PolicyDocument document = PolicyDocument.defaults();
        document.mode = "purge";
        PolicyResolver.Result resolved = PolicyResolver.resolve(document);
        eq("purge.noTargets.mode", "coexist", resolved.mode);
        eq("purge.noTargets.value", "coexist", resolved.value("policy.mode"));
        check("purge.noTargets.forced", resolved.forcedCoexist);
        PolicyResolver.Forced event = findForced(resolved, "policy.mode");
        check("purge.noTargets.event", event != null);
        List<PolicyDocument.PolicyError> structured = document.validateStructured();
        check("purge.noTargets.structured", structured.stream()
                .anyMatch(error -> "purge_requires_targets".equals(error.code())
                        && "0".equals(error.param("targets"))));
        check("purge.noTargets.legacyCompatible", document.validate().stream()
                .anyMatch(text -> text.startsWith("purge requires at least one")));
        if (event != null) {
            eq("purge.noTargets.event.from", "purge", event.from());
            eq("purge.noTargets.event.to", "coexist", event.to());
            eq("purge.noTargets.event.reason", "no-targets", event.reason());
        }

        Path dir = root.resolve("purge-load");
        Files.createDirectories(dir);
        write(dir.resolve("policy.json"),
                "{\"mode\":\"purge\",\"override\":{},\"pluginguardTargets\":[]}");
        PolicyStore.LoadResult loaded = new PolicyStore(dir).load();
        check("purge.load.notInvalid", !loaded.invalid());
        eq("purge.load.downgradedMode", "coexist", loaded.resolved().mode);
        check("purge.load.forced", loaded.forcedCoexist());

        PolicyStore store = new PolicyStore(root.resolve("purge-save"));
        boolean rejected = false;
        try {
            store.saveAtomic(document);
        } catch (PolicyStore.PolicyStoreException expected) {
            rejected = true;
        }
        check("purge.save.rejected", rejected);
        check("purge.save.noFile", !Files.exists(store.policyFile()));
        check("purge.save.noTemp", countTemp(store.configDir()) == 0);

        PolicyDocument targeted = PolicyDocument.defaults();
        targeted.mode = "purge";
        targeted.pluginguardTargets.add(SHA_B);
        store.saveAtomic(targeted);
        check("purge.save.withTargets.ok", Files.isRegularFile(store.policyFile()));
        eq("purge.save.roundTrip.mode", "purge", store.load().document().mode);
    }

    // ---------------------------------------------------------------- state.tsv

    private static void stateRoundTrip() {
        section("state");
        PolicyStore store = new PolicyStore(root.resolve("state"));
        PolicyDocument document = PolicyDocument.defaults();
        document.mode = "defend";
        document.override.put("attachguard", "off");
        document.pluginguardTargets.add(SHA_A);
        PolicyResolver.Result resolved = PolicyResolver.resolve(document);
        store.writeState(document, resolved, PolicyRuntime.ORDER_FIRST, 7);

        Map<String, String> state = store.readState();
        eq("state.keys", PolicyCatalog.switches().size() + 6, state.size());
        eq("state.version", "1", state.get("version"));
        eq("state.mode", "defend", state.get("mode"));
        eq("state.policyMode", "defend", state.get("policy.mode"));
        eq("state.orderPremain", "first", state.get("order.premain"));
        eq("state.pluginsSeen", "7", state.get("pluginsSeen"));
        eq("state.forced.binary", "0", state.get("forced"));
        eq("state.updatedAt", document.updatedAt, state.get("updatedAt"));
        for (PolicySwitch item : PolicyCatalog.switches()) {
            eq("state.value." + item.id(), resolved.value(item.id()), state.get(item.id()));
        }
        check("state.noTemp", countTemp(store.configDir()) == 0);

        PolicyDocument forced = PolicyDocument.defaults();
        forced.override.put("s3", "enforce");
        PolicyResolver.Result forcedResult = PolicyResolver.resolve(forced);
        store.writeState(forced, forcedResult, PolicyRuntime.ORDER_LATER, 3);
        Map<String, String> forcedState = store.readState();
        eq("state.forced.wire", "1", forcedState.get("forced"));
        eq("state.mode.coexist", "coexist", forcedState.get("mode"));
        eq("state.order.later", "later", forcedState.get("order.premain"));
        eq("state.pluginsSeen.updated", "3", forcedState.get("pluginsSeen"));
        check("state.forced.noTemp", countTemp(store.configDir()) == 0);

        Path missingDir = root.resolve("state-missing");
        check("state.missing.empty", new PolicyStore(missingDir).readState().isEmpty());
    }

    // --------------------------------------------------------------- atomic IO

    private static void atomicSave() throws IOException {
        section("atomic");
        PolicyStore store = new PolicyStore(root.resolve("atomic"));
        PolicyDocument good = PolicyDocument.defaults();
        good.mode = "defend";
        good.by = "test";
        PolicyDocument saved = store.saveAtomic(good);
        check("atomic.file.exists", Files.isRegularFile(store.policyFile()));
        eq("atomic.saved.mode", "defend", saved.mode);
        eq("atomic.reload.mode", "defend", store.load().document().mode);
        check("atomic.noTemp", countTemp(store.configDir()) == 0);

        String before = Files.readString(store.policyFile(), StandardCharsets.UTF_8);
        PolicyDocument badPurge = PolicyDocument.defaults();
        badPurge.mode = "purge";
        boolean rejected = false;
        try {
            store.saveAtomic(badPurge);
        } catch (PolicyStore.PolicyStoreException expected) {
            rejected = true;
        }
        check("atomic.badPurge.rejected", rejected);
        eq("atomic.badPurge.fileUnchanged", before,
                Files.readString(store.policyFile(), StandardCharsets.UTF_8));
        check("atomic.badPurge.noTemp", countTemp(store.configDir()) == 0);

        PolicyDocument badValue = PolicyDocument.defaults();
        badValue.override.put("attachguard", "nope");
        boolean rejectedValue = false;
        try {
            store.saveAtomic(badValue);
        } catch (PolicyStore.PolicyStoreException expected) {
            rejectedValue = true;
        }
        check("atomic.badValue.rejected", rejectedValue);
        check("atomic.badValue.noTemp", countTemp(store.configDir()) == 0);

        PolicyDocument badId = PolicyDocument.defaults();
        badId.override.put("nope", "on");
        boolean rejectedId = false;
        try {
            store.saveAtomic(badId);
        } catch (PolicyStore.PolicyStoreException expected) {
            rejectedId = true;
        }
        check("atomic.badId.rejected", rejectedId);
        check("atomic.badId.noTemp", countTemp(store.configDir()) == 0);

        PolicyDocument dirty = PolicyDocument.defaults();
        dirty.mode = "  DEFEND ";
        dirty.override.put("attachguard", " OFF ");
        dirty.pluginguardTargets.add("  " + SHA_A.toUpperCase() + "  ");
        PolicyDocument normalized = store.saveAtomic(dirty);
        eq("atomic.normalized.mode", "defend", normalized.mode);
        eq("atomic.normalized.override", "off", normalized.override.get("attachguard"));
        eq("atomic.normalized.target", SHA_A, normalized.pluginguardTargets.get(0));
    }

    // ------------------------------------------------------- order/pluginsSeen

    private static void orderAndPlugins() {
        section("order");
        System.clearProperty(PolicyRuntime.ENTRY_PROPERTY);
        System.clearProperty(PolicyRuntime.PLUGINS_SEEN_PROPERTY);

        System.setProperty(PolicyRuntime.ENTRY_PROPERTY, "STARTUP_AGENTPATH");
        eq("order.agentpath.first", PolicyRuntime.ORDER_FIRST, PolicyRuntime.detectOrderPremain());
        System.setProperty(PolicyRuntime.ENTRY_PROPERTY, "runtime-attach");
        eq("order.attach.later", PolicyRuntime.ORDER_LATER, PolicyRuntime.detectOrderPremain());
        System.clearProperty(PolicyRuntime.ENTRY_PROPERTY);
        eq("order.plain.later", PolicyRuntime.ORDER_LATER, PolicyRuntime.detectOrderPremain());

        eq("pluginsSeen.default", 0, PolicyRuntime.readPluginsSeen());
        System.setProperty(PolicyRuntime.PLUGINS_SEEN_PROPERTY, "3");
        eq("pluginsSeen.property", 3, PolicyRuntime.readPluginsSeen());

        PolicyRuntime runtime = new PolicyRuntime(new PolicyStore(root.resolve("plugins")));
        eq("pluginsSeen.snapshot.property", 3, runtime.snapshot().pluginsSeen());
        runtime.markPluginsSeen(5);
        eq("pluginsSeen.mark.snapshot", 5, runtime.snapshot().pluginsSeen());
        eq("pluginsSeen.mark.state", "5",
                runtime.store().readState().get("pluginsSeen"));
        System.clearProperty(PolicyRuntime.PLUGINS_SEEN_PROPERTY);
    }

    // ------------------------------------------------------------- hot reload

    private static void hotReload() throws Exception {
        section("hotReload");
        PolicyStore store = new PolicyStore(root.resolve("hot"));
        store.saveAtomic(PolicyDocument.defaults());

        PolicyRuntime runtime = new PolicyRuntime(store);
        int[] notifications = {0};
        runtime.addListener(s -> notifications[0]++);
        runtime.start();
        runtime.start();
        check("hot.start.idempotent.running", runtime.isRunning());
        Thread.sleep(500);
        eq("hot.initial.mode", "coexist", runtime.snapshot().mode());
        check("hot.state.written", Files.isRegularFile(store.stateFile()));
        check("hot.log.written", Files.isRegularFile(store.logFile()));
        check("hot.listener.firstLoad", notifications[0] > 0);

        PolicyDocument defend = PolicyDocument.defaults();
        defend.mode = "defend";
        store.saveAtomic(defend);
        Thread.sleep(600);
        eq("hot.200ms.mode", "defend", runtime.snapshot().mode());
        eq("hot.200ms.attachguard", "block", runtime.snapshot().value("attachguard"));
        eq("hot.state.mode", "defend", store.readState().get("mode"));
        String logText = Files.readString(store.logFile(), StandardCharsets.UTF_8);
        check("hot.log.loaded", logText.contains("policy.loaded mode=defend"));
        check("hot.log.singleLine", logText.lines().allMatch(line -> !line.isBlank()));

        PolicyDocument forced = PolicyDocument.defaults();
        forced.override.put("s3", "enforce");
        store.saveAtomic(forced);
        PolicyRuntime.Snapshot snap = runtime.reloadNow();
        eq("hot.reloadNow.mode", "coexist", snap.mode());
        eq("hot.reloadNow.forcedValue", "dryrun", snap.value("s3"));
        check("hot.reloadNow.forced", snap.forcedCoexist());
        eq("hot.reloadNow.forcedSource", "forced", snap.source("s3"));
        String forcedLog = Files.readString(store.logFile(), StandardCharsets.UTF_8);
        check("hot.log.forcedEvent", forcedLog.contains(
                "policy.forced coexist id=s3 from=enforce to=dryrun reason=coexist-no-active-clear"));

        runtime.stop();
        check("hot.stop.stopped", !runtime.isRunning());
        runtime.stop();
        check("hot.stop.idempotent", !runtime.isRunning());

        PolicyDocument purge = PolicyDocument.defaults();
        purge.mode = "purge";
        purge.pluginguardTargets.add(SHA_B);
        store.saveAtomic(purge);
        PolicyRuntime.Snapshot manual = runtime.reloadNow();
        eq("hot.reloadNow.afterStop.mode", "purge", manual.mode());
        eq("hot.reloadNow.afterStop.pluginguard", "neutralize", manual.value("pluginguard"));
        runtime.close();
    }

    // ------------------------------------------------------------------ status

    private static void status() {
        section("status");
        PolicyRuntime runtime = new PolicyRuntime(new PolicyStore(root.resolve("status")));
        List<String> lines = new PolicyStatus(runtime).describe();
        check("status.firstLine", lines.get(0).startsWith("policy: mode=coexist source="));
        eq("status.switchLines", (long) PolicyCatalog.switches().size(), lines.stream()
                .filter(line -> line.contains("="))
                .filter(line -> PolicyCatalog.get(line.substring(0, line.indexOf('='))) != null)
                .count());
        for (PolicySwitch item : PolicyCatalog.switches()) {
            String prefix = item.id() + "=";
            check("status.switch." + item.id(), lines.stream().anyMatch(line -> line.startsWith(prefix)));
        }
        check("status.order", lines.stream().anyMatch(line -> line.startsWith("order.premain=")));
        check("status.pluginsSeen", lines.stream().anyMatch(line -> line.startsWith("pluginsSeen=")));
        eq("status.noForcedLine", 0L, lines.stream().filter(line -> line.startsWith("forced=")).count());

        PolicyDocument downgraded = PolicyDocument.defaults();
        downgraded.override.put("attachguard", "audit");
        runtime.store().saveAtomic(downgraded);
        PolicyRuntime.Snapshot snap = runtime.reloadNow();
        List<String> overrideLines = PolicyStatus.describe(snap);
        check("status.baseline.override.value", overrideLines.contains("attachguard=audit(override)"));
        check("status.baseline.override.notForced", snap.source("attachguard").equals("override"));

        PolicyDocument forced = PolicyDocument.defaults();
        forced.override.put("s3", "enforce");
        runtime.store().saveAtomic(forced);
        PolicyRuntime.Snapshot forcedSnap = runtime.reloadNow();
        List<String> forcedLines = PolicyStatus.describe(forcedSnap);
        check("status.forced.line", forcedLines.stream().anyMatch(line -> line.startsWith("forced=")));
        check("status.forced.value", forcedLines.contains("s3=dryrun(forced)"));

        List<String> fallback = PolicyStatus.describe((PolicyRuntime.Snapshot) null);
        check("status.nullRuntime.lines", fallback.size() >= 13);
        eq("status.nullRuntime.first", "policy: mode=coexist source=default", fallback.get(0));
        runtime.stop();
    }

    // ---------------------------------------------------------- shipped config

    private static void shippedConfig() {
        section("shippedConfig");
        Path file = Path.of("config", "star_sword", "policy.json");
        check("shipped.file.exists", Files.isRegularFile(file));
        if (!Files.isRegularFile(file)) {
            return;
        }
        PolicyStore.LoadResult loaded = new PolicyStore(file.getParent()).load();
        check("shipped.load.notInvalid", !loaded.invalid());
        eq("shipped.mode", "coexist", loaded.document().mode);
        eq("shipped.mode.default", PolicyCatalog.DEFAULT_MODE, loaded.document().mode);
        eq("shipped.override.empty", 0, loaded.document().override.size());
        eq("shipped.targets.empty", 0, loaded.document().pluginguardTargets.size());
        check("shipped.noForced", !loaded.forcedCoexist());
        eq("shipped.validate", List.of(), loaded.document().validate());
    }

    // ----------------------------------------------------------------- helpers

    private static PolicyResolver.Forced findForced(PolicyResolver.Result result, String id) {
        for (PolicyResolver.Forced forced : result.forced) {
            if (forced.id().equals(id)) {
                return forced;
            }
        }
        return null;
    }

    private static long countTemp(Path dir) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.filter(path -> path.getFileName().toString().endsWith(".tmp")).count();
        } catch (IOException ignored) {
            return -1;
        }
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private static void section(String name) {
        System.out.println("== " + name + " ==");
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("[PASS] " + name);
        } else {
            failures++;
            System.out.println("[FAIL] " + name);
        }
    }

    private static void eq(String name, Object expected, Object actual) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        check(name, ok);
        if (!ok) {
            System.out.println("       expected=" + expected + " actual=" + actual);
        }
    }

    private static void deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(dir)) {
            List<Path> paths = new ArrayList<>(stream.sorted(Comparator.reverseOrder()).toList());
            for (Path path : paths) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 尽力清理。
                }
            }
        } catch (IOException ignored) {
            // 临时目录清理失败不影响测试结论。
        }
    }
}
