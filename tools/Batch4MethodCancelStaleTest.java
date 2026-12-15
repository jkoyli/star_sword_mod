import cn.autoforged.star_sword_mod_1785589476.agent.MethodCancel;
import cn.autoforged.star_sword_mod_1785589476.agent.MethodCancelSpec;
import cn.autoforged.star_sword_mod_1785589476.agent.S3Baseline;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Batch 4-8 离线回归：methodcancel spec 指向已禁用/缺失 jar、类找不到基线、或整类 sha 不符时，
 * 必须输出可解释的 {@code methodcancel.spec.stale}（expected/actual/reason），且不破坏旧的
 * {@code methodcancel.skip} 行；未加载条目只报 {@code methodcancel.spec.pending ... action=wait}。
 *
 * <p>纯 JDK，不依赖 Minecraft/Forge；同时校验 MethodCancel.java 源码中的日志字段与真实格式化函数。
 *
 * <pre>
 * javac -encoding UTF-8 -cp "agent/build/classes/java/main" -d build/tools-batch4 tools/Batch4MethodCancelStaleTest.java
 * java -cp "build/tools-batch4;agent/build/classes/java/main;&lt;javassist.jar&gt;" Batch4MethodCancelStaleTest
 * </pre>
 */
public final class Batch4MethodCancelStaleTest {

    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String ACTUAL = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        Path root = args.length > 0 ? Paths.get(args[0]).toAbsolutePath().normalize()
                : Paths.get(".").toAbsolutePath().normalize();
        sourceAssertions(root);
        formatterAssertions();
        unavailableBaselinePaths();
        specPaths();
        finish();
    }

    // ===================== 1. 源码断言 =====================

    private static void sourceAssertions(Path root) throws Exception {
        Path source = root.resolve(
                "agent/src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/MethodCancel.java");
        check("MethodCancel.java 存在", Files.isRegularFile(source));
        if (!Files.isRegularFile(source)) {
            return;
        }
        String text = Files.readString(source, StandardCharsets.UTF_8);
        check("源码含 methodcancel.spec.stale 前缀", text.contains("methodcancel.spec.stale"));
        check("stale 行含 expected= 字段", text.contains("\" expected=\""));
        check("stale 行含 actual= 字段", text.contains("\" actual=\""));
        check("sha 不符 stale 行含 reason=sha-mismatch 与 classfileShaMatch=false",
                text.contains("reason=sha-mismatch classfileShaMatch=false"));
        check("基线失败 stale 行含 action=skip", text.contains("\" action=skip\""));
        check("源码含 methodcancel.spec.pending 前缀", text.contains("methodcancel.spec.pending"));
        check("pending 行含 notLoaded-until-class-load 与 action=wait",
                text.contains("reason=notLoaded-until-class-load action=wait"));
        check("applyToLoaded 的 sha 不符调用 stale 行",
                text.contains("AgentLog.warn(shaMismatchStaleLine(entry.className(), method,"));
        check("transform 的 sha 不符调用 stale 行",
                text.contains("AgentLog.warn(shaMismatchStaleLine(dot, entry.method(),"));
        check("基线失败调用 stale 行并带 baseline.reason()",
                text.contains("AgentLog.warn(baselineStaleLine(entry.className(), entry.method(),")
                        && text.contains("baselineStaleActual(baseline), baseline.reason()));"));
        check("旧 methodcancel.skip sha-mismatch 行仍保留",
                text.contains("\" reason=sha-mismatch shaMatch=false\""));
        check("旧 methodcancel.skip noBaseline 行仍保留",
                text.contains("\" reason=noBaseline:\" + baseline.reason()"));
        check("旧 methodcancel.pending 行仍保留",
                text.contains("\"methodcancel.pending class=\""));
    }

    // ===================== 2. 固定日志格式（纯函数） =====================

    private static void formatterAssertions() {
        String shaStale = MethodCancel.shaMismatchStaleLine(
                "example.Target", "sendSomething", SHA, ACTUAL);
        check("sha-mismatch stale 行格式严格匹配",
                ("methodcancel.spec.stale class=example.Target method=sendSomething"
                        + " expected=" + SHA + " actual=" + ACTUAL
                        + " reason=sha-mismatch classfileShaMatch=false").equals(shaStale));

        String baselineStale = MethodCancel.baselineStaleLine(
                "example.Target", "sendSomething", SHA, "none", "no-class-bytes");
        check("baseline stale 行格式严格匹配（actual=none）",
                ("methodcancel.spec.stale class=example.Target method=sendSomething"
                        + " expected=" + SHA + " actual=none reason=no-class-bytes"
                        + " action=skip").equals(baselineStale));

        String pending = MethodCancel.pendingWaitLine("example.Target");
        check("pending 行格式严格匹配",
                ("methodcancel.spec.pending class=example.Target"
                        + " reason=notLoaded-until-class-load action=wait").equals(pending));

        check("stale 行不误用 skip 前缀", !shaStale.contains("methodcancel.skip")
                && !baselineStale.contains("methodcancel.skip"));
    }

    // ===================== 3. S3Baseline 不可用路径 =====================

    private static void unavailableBaselinePaths() {
        S3Baseline.Result rejected = S3Baseline.Result.reject("no-class-bytes");
        check("S3Baseline.reject 返回 ok=false", !rejected.ok());
        check("S3Baseline.reject 保留 reason", "no-class-bytes".equals(rejected.reason()));
        check("S3Baseline.reject 没有整类字节", rejected.classBytes() == null);
        check("无字节时 actual=none", "none".equals(MethodCancel.baselineStaleActual(rejected)));

        // 类来源为空（类不存在 / jar 未提供 / CodeSource 缺失）=> 必然拿不到基线且不抛异常。
        S3Baseline.Result missing = S3Baseline.acquire(
                "no.such.ClassForStaleTest", null, "sendSomething", "(Ljava/lang/String;)V");
        check("类不存在/来源不可用 => 基线失败", !missing.ok());
        check("类不存在/来源不可用 => reason=no-class-bytes",
                "no-class-bytes".equals(missing.reason()));
        check("类不存在/来源不可用 => actual=none",
                "none".equals(MethodCancel.baselineStaleActual(missing)));

        String line = MethodCancel.baselineStaleLine(
                "no.such.ClassForStaleTest", "sendSomething", SHA,
                MethodCancel.baselineStaleActual(missing), missing.reason());
        check("类不存在时 stale 行带 action=skip 与 no-class-bytes",
                line.contains("methodcancel.spec.stale class=no.such.ClassForStaleTest")
                        && line.contains("method=sendSomething")
                        && line.contains("expected=" + SHA)
                        && line.contains("actual=none")
                        && line.contains("reason=no-class-bytes")
                        && line.contains("action=skip"));
    }

    // ===================== 4. spec 解析结果接入 stale 行 =====================

    private static void specPaths() {
        String spec = "class=example.Target\tmethod=sendSomething\tdesc=(Ljava/lang/String;)V"
                + "\tsha256=" + SHA + "\tmode=cancel\n";
        MethodCancelSpec.LoadResult loaded = MethodCancelSpec.parse(spec);
        check("spec 解析出 1 个启用条目", loaded.enabled() && loaded.entries().size() == 1);
        if (loaded.entries().size() == 1) {
            MethodCancelSpec.Entry entry = loaded.entries().get(0);
            String stale = MethodCancel.shaMismatchStaleLine(
                    entry.className(), entry.method(), entry.sha256(), ACTUAL);
            check("spec 条目的 class/method/expected 原样进入 stale 行",
                    stale.contains("class=example.Target")
                            && stale.contains("method=sendSomething")
                            && stale.contains("expected=" + entry.sha256())
                            && stale.contains("actual=" + ACTUAL));
        }
        MethodCancelSpec.LoadResult empty = MethodCancelSpec.LoadResult.empty("spec-not-found");
        check("空 LoadResult 不启用且保留原因",
                !empty.enabled() && "spec-not-found".equals(empty.reason()));
    }

    // ===================== 收尾 =====================

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
    }

    private static void finish() {
        System.out.println((failures == 0 ? "[PASS] " : "[FAIL] ")
                + (checks - failures) + "/" + checks
                + " checks (Batch4MethodCancelStaleTest)");
        if (failures != 0) {
            System.exit(1);
        }
    }
}
