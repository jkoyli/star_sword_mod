import cn.autoforged.star_sword_mod_1785589476.admission.AdmissionWhitelist;
import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.ModsScanner;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.PolicyFiles;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.ThirdTierActions;
import cn.autoforged.star_sword_mod_1785589476.policyeditor.TrustFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 第三档页写 trust.jsonl → 运行期 SelfExempt 热读 → AdmissionWhitelist 判定 的离线闭环。
 *
 * <p>运行：
 * <pre>
 * javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-test tools\ThirdTierTrustRuntimeTest.java
 * java -cp "build\tools-test;build\classes\java\main" ThirdTierTrustRuntimeTest
 * </pre>
 */
public final class ThirdTierTrustRuntimeTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        Path gameDir = Files.createTempDirectory("ss-third-tier-runtime-");
        try {
            Path mods = gameDir.resolve("mods");
            Files.createDirectories(mods);
            Path jar = mods.resolve("evil.jar");
            Files.writeString(jar, "evil", StandardCharsets.UTF_8);
            Path config = gameDir.resolve(PolicyFiles.CONFIG_DIR);
            Files.createDirectories(config);
            Path trustFile = config.resolve(PolicyFiles.TRUST_FILE);
            SelfExempt.setTrustPath(trustFile);

            TrustFile trust = TrustFile.read(trustFile);
            List<ModsScanner.ModJar> before = ModsScanner.scan(gameDir, trust);
            check("初始：evil.jar 是未授权", before.size() == 1
                    && before.get(0).kind() == ModsScanner.Kind.UNAUTHORIZED);
            check("初始：SelfExempt 不信任", !SelfExempt.isTrusted(jar));
            AdmissionWhitelist.Decision denied = AdmissionWhitelist.classify(jar, "forge");
            check("初始：准入判定为拒绝", denied.denied());

            ThirdTierActions.Result white = ThirdTierActions.apply(
                    before, ThirdTierActions.Action.WHITELIST, trust);
            check("取消黑名单在内存写入 1 条", white.applied() == 1);
            trust = trust.save();

            // 写盘后（原子替换）运行期按 mtime 热读 trust.jsonl。
            check("写 trust 后 SelfExempt 热读为信任", SelfExempt.isTrusted(jar));
            AdmissionWhitelist.Decision allowed = AdmissionWhitelist.classify(jar, "forge");
            check("写 trust 后准入判定为 W3 放行",
                    !allowed.denied() && "W3".equals(allowed.reason()));

            List<ModsScanner.ModJar> afterWhite = ModsScanner.scan(gameDir, trust);
            check("rescan 后行变 W3",
                    afterWhite.size() == 1 && afterWhite.get(0).kind() == ModsScanner.Kind.TRUST);
            ThirdTierActions.Result black = ThirdTierActions.apply(
                    afterWhite, ThirdTierActions.Action.BLACKLIST, trust);
            check("加入黑名单在内存移除 1 条", black.applied() == 1);
            trust = trust.save();
            check("trust 条目删除后文件为空行", trust.validEntries().isEmpty());

            check("移出 trust 后 SelfExempt 热读为不信任", !SelfExempt.isTrusted(jar));
            AdmissionWhitelist.Decision deniedAgain = AdmissionWhitelist.classify(jar, "forge");
            check("移出 trust 后准入判定重新拒绝", deniedAgain.denied());
            List<ModsScanner.ModJar> afterBlack = ModsScanner.scan(gameDir, trust);
            check("rescan 后行变回未授权",
                    afterBlack.size() == 1
                            && afterBlack.get(0).kind() == ModsScanner.Kind.UNAUTHORIZED);
        } finally {
            SelfExempt.setTrustPath(Path.of("config/star_sword/trust.jsonl"));
            deleteTree(gameDir);
        }

        System.out.println(failures == 0
                ? "THIRD TIER TRUST RUNTIME TEST OK (" + checks + " checks)"
                : "THIRD TIER TRUST RUNTIME TEST FAILED (" + failures + " failures, " + checks + " checks)");
        if (failures > 0) {
            System.exit(1);
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("[ ok ] " + name);
        } else {
            failures++;
            System.out.println("[FAIL] " + name);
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
                            // 清理失败不影响断言。
                        }
                    });
        } catch (Exception ignored) {
            // 同上。
        }
    }
}
