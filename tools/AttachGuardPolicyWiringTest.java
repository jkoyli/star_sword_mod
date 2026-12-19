import cn.autoforged.star_sword_mod_1785589476.agent.AttachGuard;
import cn.autoforged.star_sword_mod_1785589476.agent.NativeChannel;
import cn.autoforged.star_sword_mod_1785589476.agent.PolicyStateView;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.PolicyFiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * attachguard policy 接线（Java 侧）离线验收：
 *  - PolicyEditor 保存时同步 policy.state.tsv（消除 JSON 已改、state 仍旧的窗口）；
 *  - NativeChannel.defaultNativeOptions 从实际生效 policy.json 带入 attachguard；
 *  - agent 解析优先级：-D > option > policy.state > 默认 block，非法/失败回落 block。
 */
public final class AttachGuardPolicyWiringTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        editorStateSyncChecks();
        nativeOptionsPolicyChecks();
        agentPriorityChecks();
        System.out.println("AttachGuardPolicyWiringTest: " + checks + " checks, " + failures
                + " failure(s)");
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("ATTACHGUARD POLICY WIRING TEST OK");
    }

    private static void editorStateSyncChecks() throws Exception {
        Path game = Files.createTempDirectory("ss-attachguard-editor-");
        String oldDir = System.getProperty("star_sword.policy.dir");
        String oldMods = System.getProperty("star_sword.mods.dir");
        try {
            System.clearProperty("star_sword.policy.dir");
            System.clearProperty("star_sword.mods.dir");
            PolicyFiles files = new PolicyFiles(game);
            PolicyDocument doc = PolicyDocument.defaults();
            doc.override.put("attachguard", "off");
            files.save(doc);

            Path policy = game.resolve("config/star_sword/policy.json");
            Path state = game.resolve("config/star_sword/policy.state.tsv");
            check("保存创建 policy.json", Files.isRegularFile(policy));
            check("保存同步创建 policy.state.tsv", Files.isRegularFile(state));
            String stateText = Files.readString(state, StandardCharsets.UTF_8);
            check("state 里 attachguard=off（与 JSON 一致）",
                    stateText.contains("attachguard\toff\n"));
            PolicyFiles.LoadResult back = files.load();
            check("读回 policy 有效值 off", "off".equals(back.resolved().value("attachguard")));
            check("state 与读回一致",
                    stateText.equals(Files.readString(state, StandardCharsets.UTF_8)));

            PolicyDocument block = back.document().copy();
            block.override.put("attachguard", "block");
            files.save(block);
            String stateBlock = Files.readString(state, StandardCharsets.UTF_8);
            check("再次保存 state 更新为 block", stateBlock.contains("attachguard\tblock\n"));
            check("state 不产生 .tmp 残留", noTemp(state.getParent()));
        } finally {
            restore("star_sword.policy.dir", oldDir);
            restore("star_sword.mods.dir", oldMods);
            deleteTree(game);
        }
    }

    private static void nativeOptionsPolicyChecks() throws Exception {
        Path game = Files.createTempDirectory("ss-attachguard-nativeopts-");
        String oldDir = System.getProperty("star_sword.policy.dir");
        String oldMods = System.getProperty("star_sword.mods.dir");
        try {
            System.clearProperty("star_sword.policy.dir");
            System.clearProperty("star_sword.mods.dir");
            Path policy = game.resolve("config/star_sword/policy.json");
            Files.createDirectories(policy.getParent());
            Files.writeString(policy,
                    "{\"version\":1,\"mode\":\"coexist\",\"override\":{\"attachguard\":\"off\"}}",
                    StandardCharsets.UTF_8);
            String options = NativeChannel.defaultNativeOptions(game, null);
            check("native options 带入 attachguard=off", options.contains("attachguard=off"));
            check("native options 带入 source=policy",
                    options.contains("attachguardsource=policy"));

            Path modsPolicy = game.resolve("mods/config/star_sword/policy.json");
            Files.createDirectories(modsPolicy.getParent());
            Files.writeString(modsPolicy,
                    "{\"version\":1,\"mode\":\"coexist\",\"override\":{\"attachguard\":\"audit\"}}",
                    StandardCharsets.UTF_8);
            String modsOptions = NativeChannel.defaultNativeOptions(game, null);
            check("mods/config 兼容 override 优先 => audit",
                    modsOptions.contains("attachguard=audit"));

            Files.writeString(modsPolicy, "{ broken", StandardCharsets.UTF_8);
            Files.deleteIfExists(policy);
            String brokenOptions = NativeChannel.defaultNativeOptions(game, null);
            check("policy 损坏 => 回落 block",
                    brokenOptions.contains("attachguard=block")
                            && brokenOptions.contains("attachguardsource=default"));

            String withExtra = NativeChannel.defaultNativeOptions(game, " sampleprefixes=com.example. ");
            check("运行者追加项仍被拼接", withExtra.contains("sampleprefixes=com.example."));
        } finally {
            restore("star_sword.policy.dir", oldDir);
            restore("star_sword.mods.dir", oldMods);
            deleteTree(game);
        }
    }

    private static void agentPriorityChecks() throws Exception {
        Path dir = Files.createTempDirectory("ss-attachguard-agent-");
        String oldDir = System.getProperty("star_sword.policy.dir");
        String oldMods = System.getProperty("star_sword.mods.dir");
        String oldMode = System.getProperty(AttachGuard.PROP_MODE);
        try {
            System.setProperty("star_sword.policy.dir", dir.toString());
            System.clearProperty("star_sword.mods.dir");
            System.clearProperty(AttachGuard.PROP_MODE);
            Path state = dir.resolve("policy.state.tsv");
            Files.writeString(state, "version\t1\nmode\tcoexist\nattachguard\toff\n",
                    StandardCharsets.UTF_8);
            PolicyStateView.reloadNow();
            check("无 -D/option 时用 policy.state => off",
                    AttachGuard.resolveConfiguredMode(null) == AttachGuard.Mode.OFF
                            && "policy.state".equals(AttachGuard.configuredSource(null)));

            check("option 优先于 policy.state => audit",
                    AttachGuard.resolveConfiguredMode("audit") == AttachGuard.Mode.AUDIT
                            && "option".equals(AttachGuard.configuredSource("audit")));

            System.setProperty(AttachGuard.PROP_MODE, "off");
            check("-D 最高优先（off 压过 option=block）",
                    AttachGuard.resolveConfiguredMode("block") == AttachGuard.Mode.OFF
                            && "-D".equals(AttachGuard.configuredSource("block")));

            System.setProperty(AttachGuard.PROP_MODE, "nonsense");
            check("-D 非法值回落 block",
                    AttachGuard.resolveConfiguredMode("audit") == AttachGuard.Mode.BLOCK);

            System.clearProperty(AttachGuard.PROP_MODE);
            Files.deleteIfExists(state);
            PolicyStateView.reloadNow();
            check("无任何来源 => 默认 block",
                    AttachGuard.resolveConfiguredMode(null) == AttachGuard.Mode.BLOCK
                            && "default".equals(AttachGuard.configuredSource(null)));
        } finally {
            restore("star_sword.policy.dir", oldDir);
            restore("star_sword.mods.dir", oldMods);
            restore(AttachGuard.PROP_MODE, oldMode);
            deleteTree(dir);
        }
    }

    private static boolean noTemp(Path dir) {
        try (var stream = Files.list(dir)) {
            return stream.noneMatch(p -> p.getFileName().toString().endsWith(".tmp"));
        } catch (Exception ignored) {
            return false;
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

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
    }
}
