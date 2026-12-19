package cn.autoforged.star_sword_early;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicySwitch;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 早进场层 attachguard policy 解析的离线验收：
 * 默认 block；合法 override 生效；任何解析失败/缺失/整文件非法一律回落 block。
 */
public final class EarlyAttachGuardPolicyTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        resolveChecks();
        parityWithPolicyCatalogChecks();
        pathChecks();
        System.out.println("EarlyAttachGuardPolicyTest: " + checks + " checks, " + failures
                + " failure(s)");
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("EARLY ATTACHGUARD POLICY TEST OK");
    }

    private static void resolveChecks() {
        eq("默认（无 override）=> block", "block",
                EarlyAttachGuardPolicy.resolve("{\"version\":1,\"mode\":\"coexist\",\"override\":{}}"));
        eq("override off => off", "off",
                EarlyAttachGuardPolicy.resolve("{\"version\":1,\"mode\":\"coexist\",\"override\":{\"attachguard\":\"off\"}}"));
        eq("override 大写/空格归一 => audit", "audit",
                EarlyAttachGuardPolicy.resolve("{\"version\":1,\"mode\":\"coexist\",\"override\":{\"attachguard\":\" AUDIT \"}}"));
        eq("mode=defend 不改 attachguard 基线 => block", "block",
                EarlyAttachGuardPolicy.resolve("{\"version\":1,\"mode\":\"defend\",\"override\":{}}"));
        eq("坏 JSON => null（回落 block）", null,
                EarlyAttachGuardPolicy.resolve("{ not json"));
        eq("未知 mode => null", null,
                EarlyAttachGuardPolicy.resolve("{\"version\":1,\"mode\":\"wat\",\"override\":{\"attachguard\":\"off\"}}"));
        eq("未知开关 => null（整文件 invalid）", null,
                EarlyAttachGuardPolicy.resolve("{\"version\":1,\"mode\":\"coexist\",\"override\":{\"nope\":\"x\",\"attachguard\":\"off\"}}"));
        eq("非法档位 => null", null,
                EarlyAttachGuardPolicy.resolve("{\"version\":1,\"mode\":\"coexist\",\"override\":{\"attachguard\":\"nonsense\"}}"));
        eq("坏 target => null", null,
                EarlyAttachGuardPolicy.resolve("{\"version\":1,\"mode\":\"coexist\",\"pluginguardTargets\":[\"zz\"],\"override\":{\"attachguard\":\"off\"}}"));
        eq("purge 空 targets 不阻塞，仍读 attachguard", "off",
                EarlyAttachGuardPolicy.resolve("{\"version\":1,\"mode\":\"purge\",\"override\":{\"attachguard\":\"off\"}}"));
        eq("exitblock=scan 旧值兼容为 log", "off",
                EarlyAttachGuardPolicy.resolve("{\"version\":1,\"mode\":\"coexist\",\"override\":{\"exitblock\":\"scan\",\"attachguard\":\"off\"}}"));
    }

    /**
     * 单一事实来源防漂移：早进场层复制的档位表必须与主代码 {@link PolicyCatalog} 完全一致
     * （每个合法档位被接受，非法档位被整文件拒绝），否则测试直接失败。
     */
    private static void parityWithPolicyCatalogChecks() {
        for (PolicySwitch item : PolicyCatalog.switches()) {
            for (String value : item.values()) {
                String json = "{\"version\":1,\"mode\":\"coexist\",\"override\":{\""
                        + item.id() + "\":\"" + value + "\"}}";
                String resolved = EarlyAttachGuardPolicy.resolve(json);
                boolean ok = resolved != null
                        && (!"attachguard".equals(item.id()) || value.equals(resolved));
                check("早进场表接受 " + item.id() + "=" + value, ok);
            }
            String badJson = "{\"version\":1,\"mode\":\"coexist\",\"override\":{\""
                    + item.id() + "\":\"__bad__\"}}";
            check("早进场表拒绝 " + item.id() + "=__bad__",
                    EarlyAttachGuardPolicy.resolve(badJson) == null);
        }
    }

    private static void pathChecks() throws Exception {
        Path game = Files.createTempDirectory("ss-early-policy-");
        String oldDir = System.getProperty("star_sword.policy.dir");
        String oldMods = System.getProperty("star_sword.mods.dir");
        try {
            System.clearProperty("star_sword.policy.dir");
            System.clearProperty("star_sword.mods.dir");
            Path configPolicy = game.resolve("config/star_sword/policy.json");
            Files.createDirectories(configPolicy.getParent());
            Files.writeString(configPolicy,
                    "{\"version\":1,\"mode\":\"coexist\",\"override\":{\"attachguard\":\"audit\"}}",
                    StandardCharsets.UTF_8);
            EarlyAttachGuardPolicy.Effective base =
                    EarlyAttachGuardPolicy.effectiveAttachguard(game);
            eq("config 路径读取 audit", "audit", base.value());
            eq("来源 policy", "policy", base.source());

            Path modsPolicy = game.resolve("mods/config/star_sword/policy.json");
            Files.createDirectories(modsPolicy.getParent());
            Files.writeString(modsPolicy,
                    "{\"version\":1,\"mode\":\"coexist\",\"override\":{\"attachguard\":\"off\"}}",
                    StandardCharsets.UTF_8);
            EarlyAttachGuardPolicy.Effective mods =
                    EarlyAttachGuardPolicy.effectiveAttachguard(game);
            eq("mods/config 兼容 override 优先 => off", "off", mods.value());
            eq("mods override 路径被选中", modsPolicy.toAbsolutePath().normalize(), mods.path());

            Path explicitDir = Files.createTempDirectory("ss-early-policy-dir-");
            Files.writeString(explicitDir.resolve("policy.json"),
                    "{\"version\":1,\"mode\":\"coexist\",\"override\":{\"attachguard\":\"log\"}}",
                    StandardCharsets.UTF_8);
            System.setProperty("star_sword.policy.dir", explicitDir.toString());
            EarlyAttachGuardPolicy.Effective explicit =
                    EarlyAttachGuardPolicy.effectiveAttachguard(game);
            eq("显式 policy.dir 覆盖 => log", "log", explicit.value());

            Files.writeString(explicitDir.resolve("policy.json"), "{ broken", StandardCharsets.UTF_8);
            EarlyAttachGuardPolicy.Effective broken =
                    EarlyAttachGuardPolicy.effectiveAttachguard(game);
            eq("损坏 policy => 回落 block", "block", broken.value());
            eq("损坏 policy 来源 default", "default", broken.source());
            check("损坏 policy 标记 fallback", broken.fallback());

            Files.deleteIfExists(explicitDir.resolve("policy.json"));
            EarlyAttachGuardPolicy.Effective missing =
                    EarlyAttachGuardPolicy.effectiveAttachguard(game);
            eq("缺失 policy => 回落 block", "block", missing.value());
        } finally {
            restore("star_sword.policy.dir", oldDir);
            restore("star_sword.mods.dir", oldMods);
            deleteTree(game);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static void deleteTree(Path root) {
        try (var stream = Files.walk(root)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    private static void eq(String name, Object expected, Object actual) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        check(name + "（期望=" + expected + " 实际=" + actual + "）", ok);
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
    }
}
