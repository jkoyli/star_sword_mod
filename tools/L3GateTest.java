import cn.autoforged.star_sword_mod_1785589476.agent.ReclaimUnlock;
import cn.autoforged.star_sword_mod_1785589476.helper.L3Availability;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * L3 关闭路径（C 方案）的离线回归。
 *
 * <p>验收口径只有两条：<b>状态显示 unavailable</b> + <b>不执行任何动作</b>。
 * 因此本测试故意不构造"门二满足"的执行路径——代码里也没有这样的路径。
 */
public final class L3GateTest {

    private static int checks;
    private static final List<String> FAILURES = new ArrayList<>();

    private L3GateTest() {
    }

    public static void main(String[] args) throws Exception {
        statusLine();
        noExecutionSurface();
        gateOneUnlockedStillNoL3();
        sourceHasNoL3SwitchOrAction();

        if (FAILURES.isEmpty()) {
            System.out.println("L3 GATE OK (" + checks + " checks)");
        } else {
            System.out.println("L3 GATE FAIL (" + FAILURES.size() + "/" + checks + ")");
            for (String failure : FAILURES) {
                System.out.println("  - " + failure);
            }
            System.exit(1);
        }
    }

    private static void statusLine() {
        eq("状态行固定文案", "l3: unavailable(reason=no-baseline)", L3Availability.describe());
        eq("原因常量", "no-baseline", L3Availability.REASON);
        check("available() 恒为 false", !L3Availability.available());
        // 即使有人误设旧开关，也不得出现"可用"。
        System.setProperty("star_sword.l3", "on");
        try {
            check("设置 star_sword.l3=on 后仍不可用", !L3Availability.available());
        } finally {
            System.clearProperty("star_sword.l3");
        }
        // 有 MC classpath 时直接验 AgentStatus 的公开入口；纯 JDK 运行时跳过（不强制引入游戏类）。
        try {
            Class<?> status = Class.forName(
                    "cn.autoforged.star_sword_mod_1785589476.helper.AgentStatus");
            Object line = status.getMethod("describeL3").invoke(null);
            eq("AgentStatus.describeL3()", "l3: unavailable(reason=no-baseline)", line);
        } catch (ClassNotFoundException | NoClassDefFoundError missingGameClasses) {
            System.out.println("[skip] AgentStatus.describeL3()（当前 CP 无 MC 类；纯 JDK 分支不强制）");
        } catch (ReflectiveOperationException e) {
            checks++;
            FAILURES.add("AgentStatus.describeL3() 反射失败：" + e);
        }
    }

    private static void noExecutionSurface() {
        Method[] methods = L3Availability.class.getDeclaredMethods();
        for (Method method : methods) {
            String name = method.getName().toLowerCase(Locale.ROOT);
            check("无执行入口 " + method.getName(),
                    !(name.contains("apply") || name.contains("execute") || name.contains("request")
                            || name.contains("redefine") || name.contains("arm")
                            || name.contains("trigger")));
            eq("无执行入口参数 " + method.getName(), 0, method.getParameterCount());
        }
    }

    private static void gateOneUnlockedStillNoL3() {
        ReclaimUnlock unlock = new ReclaimUnlock();
        check("门一初始未解锁", !unlock.unlocked());
        check("门一未解锁时 L3 不可用", !L3Availability.available());
        for (int round = 1; round <= ReclaimUnlock.REQUIRED_SWITCHES; round++) {
            check("门一第 " + round + " 次切换", unlock.noteSwitch(round * 1000L, "test"));
            unlock.confirmHeartbeat(round * 1000L + 1, 100L + round);
            unlock.confirmHeartbeat(round * 1000L + 2, 200L + round);
        }
        check("门一已解锁（框架仍在，只服务 L2）", unlock.unlocked());
        check("门一解锁后 L3 仍不可用", !L3Availability.available());
        eq("门一解锁后状态行不变", "l3: unavailable(reason=no-baseline)",
                L3Availability.describe());
    }

    /**
     * "不执行任何动作"的代码级证据：
     * <ul>
     *   <li>agent 源码里没有 L3 标识（没有执行器、没有门二状态机）；</li>
     *   <li>全仓库没有 {@code star_sword.l3} 开关、没有 request/apply L3 的桥接方法；</li>
     *   <li>{@link L3Availability} 不引用 Instrumentation / ClassDefinition。</li>
     * </ul>
     */
    private static void sourceHasNoL3SwitchOrAction() throws Exception {
        Path agentSources = Path.of("agent/src/main/java");
        check("agent 源码目录存在", Files.isDirectory(agentSources));
        List<String> agentViolations = new ArrayList<>();
        if (Files.isDirectory(agentSources)) {
            try (Stream<Path> files = Files.walk(agentSources)) {
                for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    String text = Files.readString(file, StandardCharsets.UTF_8);
                    if (text.contains("L3") || text.contains("star_sword.l3")) {
                        agentViolations.add(file.getFileName().toString());
                    }
                }
            }
        }
        check("agent 无 L3 标识/开关: " + agentViolations, agentViolations.isEmpty());

        Path src = Path.of("src/main/java");
        check("模组源码目录存在", Files.isDirectory(src));
        List<String> switchViolations = new ArrayList<>();
        List<String> actionViolations = new ArrayList<>();
        if (Files.isDirectory(src)) {
            try (Stream<Path> files = Files.walk(src)) {
                for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    String text = Files.readString(file, StandardCharsets.UTF_8);
                    if (text.contains("star_sword.l3")) {
                        switchViolations.add(file.getFileName().toString());
                    }
                    if (text.contains("requestL3") || text.contains("applyL3")) {
                        actionViolations.add(file.getFileName().toString());
                    }
                }
            }
        }
        check("无 star_sword.l3 开关: " + switchViolations, switchViolations.isEmpty());
        check("无 L3 request/apply 入口: " + actionViolations, actionViolations.isEmpty());

        String availability = Files.readString(
                Path.of("src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/L3Availability.java"),
                StandardCharsets.UTF_8);
        check("L3Availability 不碰 Instrumentation", !availability.contains("Instrumentation"));
        check("L3Availability 不碰 ClassDefinition", !availability.contains("ClassDefinition"));
        check("L3Availability 不读配置/属性", !availability.contains("System.getProperty"));

        // 状态行确实接进了 AgentStatus（完整快照 + 最小安全快照各一处）。
        // 不直接加载 AgentStatus：它有 Minecraft 方法签名，纯 JDK 测试不应强制引入 MC classpath。
        String status = Files.readString(
                Path.of("src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/AgentStatus.java"),
                StandardCharsets.UTF_8);
        check("AgentStatus 暴露 describeL3()", status.contains("public static String describeL3()"));
        check("AgentStatus 引用 L3Availability.describe()",
                status.contains("lines.add(L3Availability.describe())"));
        int wired = count(status, "lines.add(L3Availability.describe())");
        check("L3 状态行同时进完整/最小快照（实际 " + wired + " 处）", wired >= 2);
    }

    private static int count(String haystack, String needle) {
        int count = 0;
        int index = 0;
        while ((index = haystack.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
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
