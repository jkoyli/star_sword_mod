import cn.autoforged.star_sword_mod_1785589476.agent.ClassStructure;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * 任务 0（C 方案）的证据回归：为什么"构建期原版基线"不能用于 L3。
 *
 * <p>真实运行期类经过 Mixin 后会多出 {@code handler$…} 方法；JVMTI redefine 禁止删除方法。
 * 本测试用两个合成类验证 {@link ClassStructure} 的结构指纹确实能看出这个差异：
 * <ul>
 *   <li>基线：只有 {@code value()}；运行期：多一个 {@code handler$zza000$extra()} → 结构不同；</li>
 *   <li>只改方法体（不增删方法）→ 结构相同（这才是 L2 可用的形态）；</li>
 *   <li>基线可复现：同一份源码编译两次，SHA-256 一致；</li>
 *   <li>缺类/坏字节 → 指纹 {@code null}，调用方必须拒绝而不是猜（fail-open = 不执行）。</li>
 * </ul>
 *
 * <p>真实 MC 类的 redefine 试写结果见 {@code docs/l3-decision.md}；本测试不启动游戏。
 */
public final class L3BaselineTest {

    private static int checks;
    private static final List<String> FAILURES = new ArrayList<>();

    private L3BaselineTest() {
    }

    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory("l3-baseline-");
        try {
            byte[] baseline = compile(work.resolve("baseline"),
                    "public class Fixture { public int value() { return 1; } }");
            byte[] runtime = compile(work.resolve("runtime"),
                    "public class Fixture { public int value() { return 1; } "
                            + "private void handler$zza000$extra() { } }");
            byte[] sameShape = compile(work.resolve("sameShape"),
                    "public class Fixture { public int value() { return 2; } }");

            String baselineFp = ClassStructure.fingerprint(baseline);
            String runtimeFp = ClassStructure.fingerprint(runtime);
            check("基线指纹可计算", baselineFp != null);
            check("运行期指纹可计算", runtimeFp != null);
            check("运行期多出 Mixin 方法 → 结构不同",
                    !ClassStructure.sameStructure(baseline, runtime));
            check("基线指纹不含 handler$",
                    baselineFp != null && !baselineFp.contains("handler$"));
            check("运行期指纹含 handler$",
                    runtimeFp != null && runtimeFp.contains("handler$"));
            check("只改方法体 → 结构相同",
                    ClassStructure.sameStructure(baseline, sameShape));

            byte[] baselineAgain = compile(work.resolve("baseline-again"),
                    "public class Fixture { public int value() { return 1; } }");
            eq("同一源码两次编译 SHA-256 一致", sha256(baseline), sha256(baselineAgain));

            check("null 基线 → 指纹 null", ClassStructure.fingerprint(null) == null);
            check("空字节 → 指纹 null", ClassStructure.fingerprint(new byte[0]) == null);
            check("null 基线 → sameStructure=false",
                    !ClassStructure.sameStructure(null, runtime));
            check("坏字节 → sameStructure=false",
                    !ClassStructure.sameStructure(new byte[]{1, 2, 3}, runtime));
        } finally {
            try (var files = Files.walk(work)) {
                files.sorted((a, b) -> b.getNameCount() - a.getNameCount())
                        .forEach(path -> {
                            try {
                                Files.deleteIfExists(path);
                            } catch (Exception ignored) {
                                // 临时目录清理失败不影响断言
                            }
                        });
            }
        }

        if (FAILURES.isEmpty()) {
            System.out.println("L3 BASELINE OK (" + checks + " checks)");
        } else {
            System.out.println("L3 BASELINE FAIL (" + FAILURES.size() + "/" + checks + ")");
            for (String failure : FAILURES) {
                System.out.println("  - " + failure);
            }
            System.exit(1);
        }
    }

    private static byte[] compile(Path dir, String source) throws Exception {
        Files.createDirectories(dir);
        Path file = dir.resolve("Fixture.java");
        Files.writeString(file, source, StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("需要 JDK（javax.tools.JavaCompiler 不可用）");
        }
        int rc = compiler.run(null, null, null,
                "-encoding", "UTF-8", "-d", dir.toString(), file.toString());
        if (rc != 0) {
            throw new IllegalStateException("javac failed rc=" + rc + " source=" + source);
        }
        return Files.readAllBytes(dir.resolve("Fixture.class"));
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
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
