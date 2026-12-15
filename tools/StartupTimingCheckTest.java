import cn.autoforged.star_sword_mod_1785589476.entry.StartupTimingCheck;

import java.util.List;

/** 1-5 启动时序/pluginsSeen 自检的离线回归（纯 JDK）。 */
public final class StartupTimingCheckTest {

    private static int checks;
    private static int failures;

    private StartupTimingCheckTest() {
    }

    public static void main(String[] args) {
        testMissingAgentWarns();
        testStartupAgentsSuppressWarning();
        testEarlyEntrySuppressesWarning();
        testPluginsSeenReconcile();
        if (failures > 0) {
            System.out.println("STARTUP TIMING TEST FAIL (" + failures + "/" + checks + " checks failed)");
            System.exit(1);
        }
        System.out.println("STARTUP TIMING TEST OK (" + checks + " checks)");
    }

    private static void testMissingAgentWarns() {
        String line = StartupTimingCheck.agentWarning(List.of(), null, null);
        check("无启动 agent 时给 WARN", line.startsWith("policy.startup WARN"));
        check("告警说明 order.premain=later", line.contains("order.premain=later"));
        check("告警给出补参数入口", line.contains("add-startup-agent")
                && line.contains("policy-editor-startup-page"));
        String noArgs = StartupTimingCheck.agentWarning(null, "off", "RUNTIME_ATTACH");
        check("空参数/off 仍告警", noArgs.startsWith("policy.startup WARN"));
    }

    private static void testStartupAgentsSuppressWarning() {
        check("有 -javaagent 不告警",
                StartupTimingCheck.agentWarning(
                        List.of("-javaagent:C:/x/star_sword_mod.jar"), null, null).isEmpty());
        check("有 -agentpath 不告警",
                StartupTimingCheck.agentWarning(
                        List.of("-agentpath:C:/x/starsword_jvmti.dll=log=x"), null, null).isEmpty());
        check("别家 -javaagent 仍告警（不能证明我方先手）",
                !StartupTimingCheck.agentWarning(
                        List.of("-javaagent:C:/x/other-agent.jar"), null, null).isEmpty());
        check("别家 -agentpath 仍告警",
                !StartupTimingCheck.agentWarning(
                        List.of("-agentpath:C:/x/other.dll=log=x"), null, null).isEmpty());
    }

    private static void testEarlyEntrySuppressesWarning() {
        check("ITDS 已执行不告警",
                StartupTimingCheck.agentWarning(List.of(), "itds", null).isEmpty());
        check("ITS 已执行不告警",
                StartupTimingCheck.agentWarning(List.of(), "ITS", null).isEmpty());
    }

    private static void testPluginsSeenReconcile() {
        String mismatch = StartupTimingCheck.pluginsLine(0, 3, 12, 0);
        check("pluginsSeen 不一致为 WARN", mismatch.startsWith("policy.pluginsSeen WARN"));
        check("带 before/actual/jarsScanned",
                mismatch.contains("before=0") && mismatch.contains("actual=3")
                        && mismatch.contains("jarsScanned=12"));
        String ok = StartupTimingCheck.pluginsLine(3, 3, 12, 0);
        check("pluginsSeen 一致为 ok", ok.startsWith("policy.pluginsSeen ok"));
        String bad = StartupTimingCheck.pluginsLine(3, 3, 12, 1);
        check("坏 jar 也是 WARN", bad.startsWith("policy.pluginsSeen WARN")
                && bad.contains("reason=bad-jar"));
    }

    private static void check(String name, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("  ok   " + name);
        } else {
            failures++;
            System.out.println("  FAIL " + name);
        }
    }
}
