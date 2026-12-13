import cn.autoforged.star_sword_mod_1785589476.agent.ExemptionPolicy;
import cn.autoforged.star_sword_mod_1785589476.agent.ExemptionPolicy.CallerKind;
import cn.autoforged.star_sword_mod_1785589476.agent.ExemptionPolicy.Decision;
import cn.autoforged.star_sword_mod_1785589476.agent.ExemptionPolicy.Facts;
import cn.autoforged.star_sword_mod_1785589476.agent.ExemptionPolicy.Reason;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Offline unit test for {@link ExemptionPolicy} (pure JDK, no JVM / no Minecraft).
 *
 * <p>Compile &amp; run exactly as the regression checklist says:
 * <pre>
 *   javac -encoding UTF-8 -d build\tools-test ^
 *       agent\src\main\java\...\agent\ExemptionPolicy.java tools\ExemptionPolicyTest.java
 *   java -cp build\tools-test ExemptionPolicyTest
 * </pre>
 * Prints {@code EXEMPTION POLICY TEST OK (N checks)} and exits 0 only when every check passes.
 *
 * <p>Why this exists: ⑩ (the attach guard) will reuse the same judgment. A wrong exemption locks
 * us out of the only counter-measure (runtime reclaim), so the "input → decision" table has to be
 * pinned by a test before any native code is allowed to arm it.
 */
public final class ExemptionPolicyTest {

    /** 我方 DLL（真实形态：提取到 config/star_sword/native/&lt;sha12&gt;/ 下）。 */
    private static final String OURS_DLL =
            "C:\\mcv\\server\\config\\star_sword\\native\\9f1c2e3d4a5b\\starsword_jvmti.dll";

    /** 我方 agent jar（真实形态：helper 从临时目录加载）。 */
    private static final String OURS_JAR =
            "C:\\Users\\luoxi\\AppData\\Local\\Temp\\star_sword_agent4721.jar";

    private static final Set<String> RECORDED = recorded(OURS_DLL, OURS_JAR);

    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        // ---- 1..6 路径命中：大小写 / 分隔符 / 尾分隔符 / 重复分隔符 / "." ".." 规范化 ----
        expect("recorded DLL path is exempt", facts(CallerKind.AGENT_DLL, OURS_DLL, ""),
                true, Reason.RECORDED_PATH);
        expect("Windows case-insensitive match", facts(CallerKind.AGENT_DLL, OURS_DLL.toUpperCase(), ""),
                true, Reason.RECORDED_PATH);
        expect("forward slashes are normalized", facts(CallerKind.AGENT_DLL, OURS_DLL.replace('\\', '/'), ""),
                true, Reason.RECORDED_PATH);
        expect("trailing separator is stripped", facts(CallerKind.AGENT_DLL, OURS_DLL + "\\", ""),
                true, Reason.RECORDED_PATH);
        expect("duplicate separators are collapsed",
                facts(CallerKind.AGENT_DLL, OURS_DLL.replace("\\", "\\\\"), ""),
                true, Reason.RECORDED_PATH);
        expect("'.' and '..' segments are resolved",
                facts(CallerKind.AGENT_DLL,
                        "C:\\mcv\\server\\config\\star_sword\\native\\9f1c2e3d4a5b\\..\\9f1c2e3d4a5b\\starsword_jvmti.dll",
                        ""),
                true, Reason.RECORDED_PATH);

        // ---- 7..8 伪装路径：只做相等比较，绝不前缀/包含 ----
        expect("suffix disguise 'our.dll.bak' is NOT exempt",
                facts(CallerKind.AGENT_DLL, OURS_DLL + ".bak", ""),
                false, Reason.NOT_OURS);
        expect("sibling-directory prefix is NOT exempt",
                facts(CallerKind.AGENT_DLL,
                        "C:\\mcv\\server\\config\\star_sword\\native\\9f1c2e3d4a5b2\\starsword_jvmti.dll",
                        ""),
                false, Reason.NOT_OURS);

        // ---- 9..10 相对路径一律不当作我方 ----
        expect("relative path is rejected",
                facts(CallerKind.AGENT_DLL, "mods\\starsword_jvmti.dll", ""),
                false, Reason.RELATIVE_OR_INVALID_PATH);
        expect("relative path with '.' prefix is rejected",
                facts(CallerKind.AGENT_DLL, ".\\config\\starsword_jvmti.dll", ""),
                false, Reason.RELATIVE_OR_INVALID_PATH);

        // ---- 11..13 档 4：agent jar + 空 options 的两个变体 ----
        expect("agent jar + options=null + recorded path is exempt",
                facts(CallerKind.AGENT_JAR, OURS_JAR, null),
                true, Reason.EMPTY_OPTIONS_AGENT_JAR);
        expect("agent jar + options=\"\" + recorded path is exempt",
                facts(CallerKind.AGENT_JAR, OURS_JAR, ""),
                true, Reason.EMPTY_OPTIONS_AGENT_JAR);
        expect("agent jar + non-empty options still exempt by recorded path",
                facts(CallerKind.AGENT_JAR, OURS_JAR, "mode=bridge"),
                true, Reason.RECORDED_PATH);
        expect("blank options are NOT 'empty' for the empty-options rule",
                facts(CallerKind.AGENT_JAR, OURS_JAR, " "),
                true, Reason.RECORDED_PATH);

        // ---- 14..16 未知调用者一律不豁免；启动期短路 ----
        expect("UNKNOWN caller is never exempt (even with a recorded path)",
                facts(CallerKind.UNKNOWN, OURS_DLL, ""),
                false, Reason.UNKNOWN_CALLER);
        expect("startup -agentpath short-circuits the guard",
                startupFacts(CallerKind.AGENT_DLL, OURS_DLL),
                true, Reason.STARTUP_AGENTPATH);
        expect("startup -agentpath is exempt even for an unknown caller",
                startupFacts(CallerKind.UNKNOWN, OURS_DLL),
                true, Reason.STARTUP_AGENTPATH);
        expect("valid absolute path that is not ours is NOT exempt",
                facts(CallerKind.AGENT_DLL, "C:\\other\\agent.dll", ""),
                false, Reason.NOT_OURS);

        // ---- 17..19 其余调用者形态 ----
        expect("helper command-line marker is exempt",
                markerFacts(CallerKind.HELPER, "relative\\helper.exe"),
                true, Reason.HELPER_CMDLINE_MARKER);
        expect("jcmd caller is exempt when it loads our DLL",
                facts(CallerKind.JCMD, OURS_DLL, ""),
                true, Reason.RECORDED_PATH);
        expect("self-attach caller is exempt when it loads our DLL",
                facts(CallerKind.SELF, OURS_DLL, ""),
                true, Reason.RECORDED_PATH);

        // ---- 20..21 空记录集 / 路径哈希不影响判定 ----
        expect("empty recorded set never exempts a jar",
                new Facts(CallerKind.AGENT_JAR, OURS_JAR, null, null, false, false, Set.of()),
                false, Reason.NOT_OURS);
        Facts withHash = new Facts(CallerKind.AGENT_DLL, OURS_DLL, "sha256:deadbeef",
                "", false, false, RECORDED);
        expect("pathHash alone does not change the decision", withHash, true, Reason.RECORDED_PATH);

        // ---- 22..24 ⑩ 的豁免自检钩子 ----
        ExemptionPolicy policy = new ExemptionPolicy(RECORDED);
        check("standard self-check passes on a healthy policy",
                ExemptionPolicy.armable(policy, ExemptionPolicy.standardSelfCheck()));
        check("self-check failure blocks arming (fail-open)",
                !ExemptionPolicy.armable(policy, p -> false));
        check("self-check exception blocks arming (fail-open)",
                !ExemptionPolicy.armable(policy, p -> {
                    throw new IllegalStateException("boom");
                }));
        check("self-check on an empty policy blocks arming",
                !ExemptionPolicy.armable(new ExemptionPolicy(Set.of()),
                        ExemptionPolicy.standardSelfCheck()));

        // ---- 25..27 normalizePath 的边界 ----
        check("normalizePath rejects null", ExemptionPolicy.normalizePath(null) == null);
        check("normalizePath rejects relative paths",
                ExemptionPolicy.normalizePath("mods\\x.dll") == null);
        check("normalizePath keeps a drive root stable",
                "C:\\".equals(ExemptionPolicy.normalizePath("C:\\")));

        // ---- 28..32 与 trust TSV 同一套路径规范化（只做相等比较） ----
        check("forward-slash and backslash forms normalize equal",
                ExemptionPolicy.normalizePath(OURS_DLL.replace('\\', '/'))
                        .equals(ExemptionPolicy.normalizePath(OURS_DLL)));
        check("trailing separator is normalized away",
                ExemptionPolicy.normalizePath(OURS_DLL + "\\")
                        .equals(ExemptionPolicy.normalizePath(OURS_DLL)));
        check("UNC path is accepted and normalized",
                "\\\\server\\share\\x.dll".equals(
                        ExemptionPolicy.normalizePath("\\\\server\\share\\x.dll")));
        check("path with spaces preserves the internal space",
                ExemptionPolicy.normalizePath("C:\\Program Files\\x\\a.dll")
                        .contains("program files"));
        check("normalizePath rejects an embedded NUL",
                ExemptionPolicy.normalizePath("C:\\x\\a\0.dll") == null);

        // ---- 33..35 自检矩阵：记录集必须真的有"我方"路径才允许武装 ----
        ExemptionPolicy multi = new ExemptionPolicy(Set.of(OURS_DLL, OURS_JAR));
        check("standard self-check passes with two recorded paths",
                ExemptionPolicy.armable(multi, ExemptionPolicy.standardSelfCheck()));
        check("self-check fails when every recorded path is relative",
                !ExemptionPolicy.armable(new ExemptionPolicy(Set.of("mods\\a.dll", "b.jar")),
                        ExemptionPolicy.standardSelfCheck()));
        check("armable(null, hook) fails closed",
                !ExemptionPolicy.armable(null, ExemptionPolicy.standardSelfCheck()));

        System.out.println();
        if (failures == 0) {
            System.out.println("EXEMPTION POLICY TEST OK (" + checks + " checks)");
            System.exit(0);
        }
        System.out.println("EXEMPTION POLICY TEST FAILED (" + failures + " of " + checks + " checks)");
        System.exit(1);
    }

    // ---------------------------------------------------------------- helpers

    private static void expect(String name, Facts facts, boolean exempt, Reason reason) {
        Decision decision = new ExemptionPolicy(RECORDED).evaluate(facts);
        boolean ok = decision.exempt() == exempt && decision.reason() == reason;
        check(name + " -> " + decision.describe(), ok);
        if (!ok) {
            System.out.println("        expected exempt=" + exempt + " reason=" + reason);
        }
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

    private static Facts facts(CallerKind kind, String path, String options) {
        return new Facts(kind, path, null, options, false, false, RECORDED);
    }

    private static Facts startupFacts(CallerKind kind, String path) {
        return new Facts(kind, path, null, "", false, true, RECORDED);
    }

    private static Facts markerFacts(CallerKind kind, String path) {
        return new Facts(kind, path, null, "", true, false, RECORDED);
    }

    private static Set<String> recorded(String... paths) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String path : paths) {
            set.add(path);
        }
        return Set.copyOf(set);
    }
}
