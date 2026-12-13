import cn.autoforged.star_sword_mod_1785589476.dispatch.PluginGuardDispatch;
import cn.autoforged.star_sword_mod_1785589476.pluginguard.PluginGuardBatch;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * {@code dispatch pluginguard} 闸门/路径解析的离线证据测试（纯 JDK）。
 *
 * <p>覆盖：
 * <ul>
 *   <li>默认 {@code report}：即使 {@code --confirm} 也不允许 neutralize；</li>
 *   <li>{@code neutralize} 但策略没有 targets ⇒ 拒绝；</li>
 *   <li>targets 非空但 jar SHA 不命中 ⇒ 拒绝；</li>
 *   <li>targets 命中 + {@code --confirm} ⇒ 才允许；</li>
 *   <li>{@code off} ⇒ 不扫描；</li>
 *   <li>jar 字面路径/{@code modsDir} 相对路径/SHA 前缀解析；</li>
 *   <li>内部名 → 二进制名。</li>
 * </ul>
 *
 * <p>运行：
 * {@code javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-test
 *   tools\PluginGuardDispatchTest.java
 *   src\main\java\...\dispatch\PluginGuardDispatch.java}
 * 然后 {@code java -cp "build\tools-test;build\classes\java\main" PluginGuardDispatchTest}。
 */
public final class PluginGuardDispatchTest {

    private static int checks;
    private static final List<String> FAILURES = new ArrayList<>();

    private static final String SHA_A =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String SHA_B =
            "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    private PluginGuardDispatchTest() {
    }

    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory("pluginguard-dispatch-test-");
        try {
            gatePart();
            pathPart(work.resolve("mods"));
        } finally {
            deleteTree(work);
        }

        if (FAILURES.isEmpty()) {
            System.out.println("PLUGINGUARD DISPATCH OK (" + checks + " checks)");
        } else {
            System.out.println("PLUGINGUARD DISPATCH FAIL (" + FAILURES.size() + "/" + checks + ")");
            for (String failure : FAILURES) {
                System.out.println("  - " + failure);
            }
            System.exit(1);
        }
    }

    // ===================== 闸门 =====================

    private static void gatePart() {
        eq("空策略值归一化为 report", "report", PluginGuardDispatch.normalizeMode(null));
        eq("非法策略值回落 report", "report", PluginGuardDispatch.normalizeMode("bogus"));
        eq("neutralize 归一化", "neutralize", PluginGuardDispatch.normalizeMode(" NEUTRALIZE "));
        check("off 不扫描", !PluginGuardDispatch.shouldScan("off"));
        check("report 需要扫描", PluginGuardDispatch.shouldScan("report"));
        check("neutralize 需要扫描", PluginGuardDispatch.shouldScan("neutralize"));

        PluginGuardDispatch.Gate defaultReport = PluginGuardDispatch.gate(
                null, List.of(SHA_A), SHA_A, true);
        check("默认 report 即使 --confirm 也不允许", !defaultReport.allowed());
        eq("默认 report 理由", "report-only", defaultReport.reason());
        eq("默认 report 模式", PluginGuardBatch.Mode.REPORT, defaultReport.mode());

        PluginGuardDispatch.Gate reportConfirm = PluginGuardDispatch.gate(
                "report", List.of(SHA_A), SHA_A, true);
        check("显式 report + --confirm 也只报告", !reportConfirm.allowed());
        eq("显式 report 理由", "report-only", reportConfirm.reason());

        PluginGuardDispatch.Gate off = PluginGuardDispatch.gate(
                "off", List.of(SHA_A), SHA_A, true);
        check("off 不允许 neutralize", !off.allowed());
        eq("off 理由", "mode-off", off.reason());
        eq("off 模式", PluginGuardBatch.Mode.OFF, off.mode());

        PluginGuardDispatch.Gate noTargets = PluginGuardDispatch.gate(
                "neutralize", List.of(), SHA_A, true);
        check("neutralize 无 targets ⇒ 拒绝", !noTargets.allowed());
        eq("无 targets 理由", "no-policy-targets", noTargets.reason());

        PluginGuardDispatch.Gate mismatch = PluginGuardDispatch.gate(
                "neutralize", List.of(SHA_B), SHA_A, true);
        check("targets 不匹配 SHA ⇒ 拒绝", !mismatch.allowed());
        eq("不匹配理由", "sha-mismatch", mismatch.reason());

        PluginGuardDispatch.Gate noConfirm = PluginGuardDispatch.gate(
                "neutralize", List.of(SHA_A), SHA_A, false);
        check("neutralize 无 --confirm ⇒ 拒绝", !noConfirm.allowed());
        eq("无 --confirm 理由", "no-confirm", noConfirm.reason());

        PluginGuardDispatch.Gate allowed = PluginGuardDispatch.gate(
                "neutralize", List.of(SHA_A), SHA_A, true);
        check("neutralize + targets 命中 + --confirm ⇒ 允许", allowed.allowed());
        eq("允许理由", "ok", allowed.reason());
        eq("允许模式", PluginGuardBatch.Mode.NEUTRALIZE, allowed.mode());

        PluginGuardDispatch.Gate shortTarget = PluginGuardDispatch.gate(
                "neutralize", List.of(SHA_A.substring(0, 12)), SHA_A, true);
        check("targets 支持 ≥8 位前缀", shortTarget.allowed());

        eq("内部名转二进制名", "com.example.Foo",
                PluginGuardDispatch.binaryName("com/example/Foo"));
    }

    // ===================== jar 路径 =====================

    private static void pathPart(Path modsDir) throws Exception {
        Files.createDirectories(modsDir);
        Path jar = modsDir.resolve("alpha.jar");
        byte[] bytes = "fake-jar-content".getBytes(StandardCharsets.UTF_8);
        Files.write(jar, bytes);
        Path absolute = jar.toAbsolutePath().normalize();

        eq("绝对路径解析", absolute, PluginGuardDispatch.resolveJar(
                absolute.toString(), modsDir));
        eq("modsDir 相对路径解析", absolute, PluginGuardDispatch.resolveJar("alpha.jar", modsDir));
        check("不存在的路径返回 null",
                PluginGuardDispatch.resolveJar("missing.jar", modsDir) == null);
        check("空参数返回 null", PluginGuardDispatch.resolveJar("", modsDir) == null);

        String sha = sha256(bytes);
        eq("SHA 前缀解析", absolute,
                PluginGuardDispatch.resolveJar(sha.substring(0, 16), modsDir));
        check("SHA 不匹配返回 null", PluginGuardDispatch.resolveJar(SHA_B, modsDir) == null);
        check("非法路径不抛异常", PluginGuardDispatch.resolveJar("bad\u0000name", modsDir) == null);

        Path nested = modsDir.resolve("nested").resolve("beta.jar");
        Files.createDirectories(nested.getParent());
        Files.write(nested, "other".getBytes(StandardCharsets.UTF_8));
        eq("modsDir 子路径解析", nested.toAbsolutePath().normalize(),
                PluginGuardDispatch.resolveJar("nested/beta.jar", modsDir));
    }

    // ===================== helpers =====================

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void deleteTree(Path root) {
        try (var stream = Files.walk(root)) {
            stream.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                    // 清理失败不影响断言
                }
            });
        } catch (Exception ignored) {
            // 清理失败不影响断言
        }
    }

    private static void check(String what, boolean condition) {
        checks++;
        if (!condition) {
            FAILURES.add(what);
        }
    }

    private static void eq(String what, Object expected, Object actual) {
        checks++;
        if (expected == null ? actual != null : !expected.equals(actual)) {
            FAILURES.add(what + "：expected=" + expected + " actual=" + actual);
        }
    }
}
