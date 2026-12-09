import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import starsword.attach.AttachApi;
import starsword.attach.AttachOptions;
import starsword.attach.Diag;
import starsword.attach.StarSwordAttach;

/**
 * tools/jvmti-attach 的本地自测（纯 JDK，无 JUnit）。
 *
 * <h2>为什么自测要自包含</h2>
 * <p>自测自己启动 dummy 目标 JVM（{@link AttachSelfTestTarget}），自己编译好自己的 classpath，
 * 然后用两种方式验证 attach 器：
 * <ul>
 *   <li><b>子进程</b>跑 {@code starsword.attach.StarSwordAttach}，断言真实退出码（0/2/3/4/5）；</li>
 *   <li><b>进程内</b>调用 {@link StarSwordAttach#run}，断言 self-attach 被拒（exit 4）等路径。</li>
 * </ul>
 *
 * <h2>覆盖项（全部使用中性属性名，不涉及任何具体目标进程/模组）</h2>
 * <ol>
 *   <li>a) {@code VirtualMachine.list()} 能找到 dummy PID，--list 输出候选清单；</li>
 *   <li>b) attach 成功并能读到目标系统属性（用启动 property 证明 attach 到了正确的 JVM）；</li>
 *   <li>c) <b>无 --marker 时立即 attach</b>（不等标记），且 --delay 生效；</li>
 *   <li>d) 有 --marker 时等待标记变成期望值：标记先等于其它值时不提前返回，最终命中；</li>
 *   <li>d') --once：标记未命中时只读一轮、立即 exit 3（不轮询）；</li>
 *   <li>d'') 标记永远不出现 → 等待超时 exit 3；</li>
 *   <li>e) native 加载失败路径：不存在的库/不合法库/库名三种 → exit 5，打印真实异常类型；</li>
 *   <li>e') 若本机有已构建的 native 库 → {@code --lib <路径>} 走 {@code mode=path} 成功（没有则 SKIP）；</li>
 *   <li>f) java agent 回退（{@code --java-agent-jar}）成功且日志 channel=java；</li>
 *   <li>g) 伪造 PID → exit 3；self-attach 被拒 → exit 4（权限类失败同归 4）；</li>
 *   <li>h) PID 跟随：目标换 PID 后继续等待并命中新进程的标记；</li>
 *   <li>i) 参数契约：未知选项 exit 2 / --help exit 0 / 旧写法 --marker-prop+--marker-value 仍可用。</li>
 *   <li>j) {@code --watch} 崩溃回退：窗口内目标死亡 → exit 7 + 日志 watch.died；
 *       窗口结束仍存活 → exit 0 + 日志 watch.ok；缺值/非法/越界 → exit 2。</li>
 *   <li>k) {@code --wait-target} 常驻等待目标出现：先起等待进程、再起目标 → 目标一出现就被发现并
 *       attach（日志 {@code wait.target.found at +Xms}，found→attach &lt; 2s）；目标已存在时立即继续；
 *       {@code --once} 只扫一次；超时 exit 3；参数非法 exit 2；{@code --help} 含本选项。</li>
 *   <li>l) P1 新参数契约（<b>可离线</b>）：{@code --marker-optional}/{@code --marker-wait} 解析与
 *       隐含关系、{@code --supervise} 解析、{@code --supervise} 与 {@code --watch}/{@code --list}
 *       互斥、参数错误 exit 2、{@code --help} 含新选项与退出码 8；以及
 *       {@link StarSwordAttach#superviseGiveUpReason} 状态机纯函数断言。</li>
 *   <li>m) {@code --marker-optional}/{@code --marker-wait}（跨进程）：目标永不设标记 / 标记晚于
 *       {@code --marker-wait} 出现 → 超时后仍注入 exit 0 + 日志 {@code marker.timeout action=continue}；
 *       不带本参数时仍按旧行为 exit 3。</li>
 *   <li>n) {@code --supervise}（跨进程）：注入成功后常驻监护，目标死亡 → {@code supervise.died} →
 *       发现新匹配 PID → {@code supervise.reattach.ok} 自动重附；重附次数耗尽 →
 *       {@code supervise.giveup reason=maxRestarts} + exit 8（与 {@code --watch} 的 exit 7 区分）；
 *       另测 {@code --once} → giveup reason=once、等不到新目标 → giveup reason=noTarget。</li>
 * </ol>
 *
 * <p>所有子进程都在 finally 里 {@code destroyForcibly}，不留残进程。自测产物（目标控制台日志、
 * attach 器日志）在 {@code tools/jvmti-attach/build/selftest/}，属构建产物、可随时删除。
 *
 * <h2>运行</h2>
 * <pre>
 * javac -encoding UTF-8 -d tools/jvmti-attach/build/classes \
 *       tools/jvmti-attach/src/starsword/attach/*.java \
 *       tools/jvmti-attach/SelfTest.java tools/jvmti-attach/AttachSelfTestTarget.java
 * java -Dfile.encoding=UTF-8 -cp tools/jvmti-attach/build/classes SelfTest
 * </pre>
 */
public final class SelfTest {

    /** 等 dummy 目标打印 TARGET READY 的上限。 */
    private static final long TARGET_READY_TIMEOUT_MS = 30_000L;

    /** 单次 CLI 子进程运行上限（含 PID 跟随用例的等待）。 */
    private static final long CLI_TIMEOUT_MS = 120_000L;

    /** 停目标进程的等待上限，超时强杀。 */
    private static final long TARGET_STOP_TIMEOUT_MS = 8_000L;

    /** attach 日志里的相对启动时间 {@code at +1234ms}。 */
    private static final Pattern RELATIVE_TIME_PATTERN = Pattern.compile("at \\+(\\d+)ms");

    private static final List<Process> TARGETS = new ArrayList<>();
    private static final List<String> FAILURES = new ArrayList<>();

    private static int passed;
    private static int failed;

    private static Path workspaceRoot;
    private static Path baseDir;
    private static Path logsDir;
    private static Path classesDir;
    private static String javaExecutable;
    private static Path agentJar;
    private static Path nativeLibrary;

    private SelfTest() {
    }

    public static void main(String[] args) {
        int code = 1;
        try {
            code = runAll();
        } catch (Throwable t) {
            failed++;
            FAILURES.add("自测框架异常: " + t);
            System.out.println("[FAIL] 自测框架异常，后续用例可能未执行:");
            t.printStackTrace(System.out);
        } finally {
            killTargets();
        }
        System.out.println();
        System.out.println("================================================================");
        if (failed == 0 && code == 0) {
            System.out.println("自测通过 " + passed + " 项");
            System.out.println("ATTACH SELFTEST OK");
            code = 0;
        } else {
            System.out.println("自测失败 " + failed + " 项 / 通过 " + passed + " 项");
            for (String failure : FAILURES) {
                System.out.println("  - " + failure);
            }
            System.out.println("ATTACH SELFTEST FAILED");
            code = 1;
        }
        System.out.println("自测产物目录: " + (logsDir == null ? "<未初始化>" : logsDir));
        System.exit(code);
    }

    private static int runAll() throws Exception {
        prepare();
        runTest("参数错误 / --help 退出码", SelfTest::testUsage);
        runTest("a/b: list() 发现目标 + attach 读取系统属性", SelfTest::testDiscoverAndAttach);
        runTest("c: 无 marker 时立即 attach + --delay", SelfTest::testNoMarkerImmediateAttach);
        runTest("d: 有 marker 时等待期望值（先不等于/后命中）+ --once + 超时", SelfTest::testWaitMarker);
        runTest("e: native 加载失败路径（不存在/不合法/库名）", SelfTest::testNativeLoadFailures);
        runTest("e': 已构建 native 库走 mode=path 加载", SelfTest::testNativeLibraryLoad);
        runTest("f: --java-agent-jar 回退（channel=java）", SelfTest::testJavaAgentFallback);
        runTest("g: 伪造 PID（exit 3）与 attach 被拒（exit 4）", SelfTest::testFailureExitCodes);
        runTest("h: PID 跟随：目标换 PID 后继续等待", SelfTest::testPidFollow);
        runTest("j: --watch 崩溃回退（died→exit 7 / 存活→exit 0 / 参数→exit 2）",
                SelfTest::testWatch);
        runTest("k: --wait-target 常驻等待目标出现（先等待再起目标 / once / 超时）",
                SelfTest::testWaitTarget);
        runTest("l: P1 新参数解析 / --help / --supervise 状态机（可离线跑）",
                SelfTest::testP1Options);
        runTest("m: --marker-optional/--marker-wait 超时后仍注入（跨进程）",
                SelfTest::testMarkerOptional);
        runTest("n: --supervise 常驻监护 + 换 PID 自动重附（跨进程）",
                SelfTest::testSupervise);
        return 0;
    }

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    private static void testUsage() throws Exception {
        CliResult bad = runCli("usage-bad", logsDir.resolve("usage-bad.log"), "--definitely-not-an-option");
        check("未知参数返回 exit=2", bad.exitCode == 2, "实际 exit=" + bad.exitCode);
        check("参数错误输出含用法提示", bad.consoleText.contains("--pid"), abbreviate(bad.consoleText));

        CliResult help = runCli("usage-help", logsDir.resolve("usage-help.log"), "--help");
        check("--help 返回 exit=0", help.exitCode == 0, "实际 exit=" + help.exitCode);
        check("--help 输出含 marker/delay/once 与退出码表",
                help.consoleText.contains("--marker") && help.consoleText.contains("--delay")
                        && help.consoleText.contains("--once") && help.consoleText.contains("退出码"),
                abbreviate(help.consoleText));
        check("--help 输出含 --watch 与退出码 7（watch.died）说明",
                help.consoleText.contains("--watch") && help.consoleText.contains("watch.died")
                        && help.consoleText.contains("7  --watch"),
                abbreviate(help.consoleText));
        check("--help 输出含 --wait-target 常驻等待说明",
                help.consoleText.contains("--wait-target")
                        && help.consoleText.contains("VirtualMachine.list()")
                        && help.consoleText.contains("--interval"),
                abbreviate(help.consoleText));

        CliResult badMarkerValue = runCli("usage-marker-value", logsDir.resolve("usage-marker-value.log"), "--marker-value", "1");
        check("--marker-value 缺少 --marker 时 exit=2", badMarkerValue.exitCode == 2,
                "实际 exit=" + badMarkerValue.exitCode);

        CliResult aliases = runCli("usage-alias-timeout",
                logsDir.resolve("usage-alias-timeout.log"),
                "--pid", String.valueOf(findAbsentPid()),
                "--attach-timeout", "3",
                "--poll-interval", "300",
                "--probe");
        check("--attach-timeout/--poll-interval 别名可用（解析后正常走目标发现）",
                aliases.exitCode == 3, "实际 exit=" + aliases.exitCode);
    }

    private static void testDiscoverAndAttach() throws Exception {
        String token = "selftest-token-" + System.nanoTime();
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("ATTACH_SELFTEST_TOKEN", token);
        environment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        Process target = startTarget("main", environment, "--selftest-target", "main");
        try {
            long pid = target.pid();
            AttachApi api = AttachApi.load();
            List<AttachApi.Candidate> candidates = api.list();
            check("list() 能找到目标 pid=" + pid, containsPid(candidates, pid), candidateSummary(candidates));

            try (AttachApi.Handle handle = api.attach(String.valueOf(pid))) {
                check("attach 成功 pid=" + pid, handle != null, "");
                Properties properties = handle.getSystemProperties();
                check("getSystemProperties 读到启动属性 attach.selftest.token",
                        token.equals(properties.getProperty("attach.selftest.token")),
                        "实际=" + properties.getProperty("attach.selftest.token"));
                check("未到时间时标记 READY 未设置",
                        properties.getProperty("READY") == null,
                        "实际=" + properties.getProperty("READY"));
            }

            CliResult listResult = runCli("list", logsDir.resolve("list.log"), "--list");
            check("--list 返回 exit=0", listResult.exitCode == 0, "实际 exit=" + listResult.exitCode);
            check("--list 输出含目标 pid 与候选清单",
                    listResult.consoleText.contains(String.valueOf(pid))
                            && listResult.consoleText.contains("候选 JVM"),
                    abbreviate(listResult.consoleText));
        } finally {
            stopTarget(target);
        }
    }

    private static void testNoMarkerImmediateAttach() throws Exception {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        Process target = startTarget("no-marker", environment, "--selftest-target", "no-marker");
        try {
            long pid = target.pid();
            Path log = logsDir.resolve("no-marker.log");
            long began = System.currentTimeMillis();
            CliResult result = runCli("no-marker", log,
                    "--pid", String.valueOf(pid),
                    "--probe",
                    "--props-prefix", "java.",
                    "--delay", "600");
            long elapsed = System.currentTimeMillis() - began;
            check("无 --marker 时立即 attach 成功 exit=0", result.exitCode == 0,
                    "实际 exit=" + result.exitCode + " " + abbreviate(result.text()));
            check("日志说明\"未配置 marker，立即注入\"",
                    result.logText.contains("未配置 --marker") && result.logText.contains("立即"),
                    abbreviate(result.logText));
            check("日志没有标记等待（没配置就不等）",
                    !result.logText.contains("等待标记"), abbreviate(result.logText));
            check("--delay 生效（总耗时 >= 600ms）", elapsed >= 600L, "实际耗时=" + elapsed + "ms");
            check("probe 正常输出快照且 --props-prefix 生效",
                    result.logText.contains("probe OK")
                            && result.logText.contains("命中 --props-prefix"),
                    abbreviate(result.logText));
        } finally {
            stopTarget(target);
        }
    }

    private static void testWaitMarker() throws Exception {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("ATTACH_SELFTEST_MARKER_PROP", "READY");
        environment.put("ATTACH_SELFTEST_MARKER_VALUE", "1");
        environment.put("ATTACH_SELFTEST_MARKER_INITIAL", "0");
        // 标记延迟取大一些：Windows 上 attach 有时要 1~2s，必须保证"先看到 READY=0"再变 1
        environment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "12000");
        Process target = startTarget("wait", environment, "--selftest-target", "wait");
        try {
            long pid = target.pid();
            AttachApi api = AttachApi.load();
            try (AttachApi.Handle handle = api.attach(String.valueOf(pid))) {
                check("等待前标记存在但值不是期望值（READY=0）",
                        "0".equals(handle.getSystemProperties().getProperty("READY")), "");
            }

            // --once：标记存在但值不符 → 只读一轮，不轮询，立即 exit 3
            long onceBegan = System.currentTimeMillis();
            CliResult once = runCli("wait-once", logsDir.resolve("wait-once.log"),
                    "--pid", String.valueOf(pid),
                    "--marker", "READY=1",
                    "--once",
                    "--probe",
                    "--timeout", "30");
            long onceElapsed = System.currentTimeMillis() - onceBegan;
            check("--once 标记未命中时 exit=3", once.exitCode == 3, "实际 exit=" + once.exitCode);
            check("--once 不轮询（耗时 < 4000ms，且日志无等待记录）",
                    onceElapsed < 4000L && !once.logText.contains("等待标记"),
                    "实际耗时=" + onceElapsed + "ms " + abbreviate(once.logText));
            check("--once 日志说明不轮询/立即退出",
                    once.logText.contains("--once") && once.logText.contains("不轮询"),
                    abbreviate(once.logText));

            // 正常等待：先看到 READY=0，再等到 READY=1
            Path log = logsDir.resolve("wait-marker.log");
            long began = System.currentTimeMillis();
            CliResult result = runCli("wait-marker", log,
                    "--pid", String.valueOf(pid),
                    "--marker", "READY=1",
                    "--probe",
                    "--interval", "200",
                    "--timeout", "60");
            long elapsed = System.currentTimeMillis() - began;
            check("等待标记命中后 --probe 返回 exit=0", result.exitCode == 0,
                    "实际 exit=" + result.exitCode + " " + abbreviate(result.text()));
            check("确实轮询等待了（>=3000ms）", elapsed >= 3000L, "实际耗时=" + elapsed + "ms");
            check("标记存在但值不符时没有提前返回（日志含 READY=0 的等待记录）",
                    result.logText.contains("READY=0") && result.logText.contains("期望 1"),
                    abbreviate(result.logText));
            check("日志含标记命中且值变成 1",
                    result.logText.contains("标记命中") && result.logText.contains("READY=1"),
                    abbreviate(result.logText));
            check("probe 打印 READY=1", result.logText.contains("probe: READY=1"),
                    abbreviate(result.logText));

            // 旧写法兼容 + 超时：永不出现的属性 + --marker-prop/--marker-value
            CliResult timeout = runCli("wait-timeout", logsDir.resolve("wait-timeout.log"),
                    "--pid", String.valueOf(pid),
                    "--marker-prop", "NEVER_READY",
                    "--marker-value", "1",
                    "--probe",
                    "--timeout", "2",
                    "--interval", "300");
            check("等待标记超时返回 exit=3", timeout.exitCode == 3, "实际 exit=" + timeout.exitCode);
            check("超时日志含'超时'与排查提示",
                    timeout.logText.contains("超时") && timeout.logText.contains("排查"),
                    abbreviate(timeout.logText));
            check("旧写法 --marker-prop/--marker-value 生效（日志含 NEVER_READY=1）",
                    timeout.logText.contains("NEVER_READY=1"), abbreviate(timeout.logText));
        } finally {
            stopTarget(target);
        }
    }

    private static void testNativeLoadFailures() throws Exception {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        Process target = startTarget("native-missing", environment, "--selftest-target", "native-missing");
        try {
            long pid = target.pid();
            Path missing = baseDir.resolve("no-such-native-dir")
                    .resolve("starsword_jvmti_absent.dll").toAbsolutePath().normalize();
            AttachApi api = AttachApi.load();

            // e-1: 两种加载 API 指向不存在的库都必须失败，并打印真实异常类型
            List<String> rawTypes = new ArrayList<>();
            try (AttachApi.Handle handle = api.attach(String.valueOf(pid))) {
                rawTypes.add(captureLoadFailure("loadAgentPath",
                        () -> handle.loadAgentPath(missing.toString(), "")));
                rawTypes.add(captureLoadFailure("loadAgentLibrary",
                        () -> handle.loadAgentLibrary(missing.toString(), "")));
            }
            System.out.println("[INFO] 不存在的库 → loadAgentPath 实际异常类型=" + rawTypes.get(0)
                    + "；loadAgentLibrary 实际异常类型=" + rawTypes.get(1));
            check("loadAgentPath 指向不存在的库会失败（抛出而非静默）",
                    !"<未抛出异常>".equals(rawTypes.get(0)), "实际=" + rawTypes.get(0));
            check("loadAgentLibrary 指向不存在的库会失败（抛出而非静默）",
                    !"<未抛出异常>".equals(rawTypes.get(1)), "实际=" + rawTypes.get(1));
            check("两种 API 的异常类型都属于预期家族",
                    isExpectedLoadFailure(rawTypes.get(0)) && isExpectedLoadFailure(rawTypes.get(1)),
                    "实际=" + rawTypes);

            // e-2: --lib 指向不存在的绝对路径 → exit 5
            CliResult result = runCli("native-missing", logsDir.resolve("native-missing.log"),
                    "--pid", String.valueOf(pid),
                    "--skip-wait",
                    "--lib", missing.toString());
            check("--lib 指向不存在的路径返回 exit=5", result.exitCode == 5,
                    "实际 exit=" + result.exitCode + " " + abbreviate(result.text()));
            check("日志说明库不存在并给出构建提示",
                    result.logText.contains("不存在") && result.logText.contains("build-win.ps1"),
                    abbreviate(result.logText));

            // e-3: 文件存在但不是 JVMTI agent → 真的走加载失败路径（mode=path 后 mode=library）
            Path fakeLib = baseDir.resolve("fake-library").resolve("starsword_jvmti_fake.dll");
            Files.createDirectories(fakeLib.getParent());
            Files.writeString(fakeLib, "this is not a valid JVMTI agent library",
                    StandardCharsets.UTF_8);
            CliResult invalid = runCli("native-invalid", logsDir.resolve("native-invalid.log"),
                    "--pid", String.valueOf(pid),
                    "--skip-wait",
                    "--lib", fakeLib.toAbsolutePath().toString());
            check("--lib 指向不合法库返回 exit=5", invalid.exitCode == 5,
                    "实际 exit=" + invalid.exitCode + " " + abbreviate(invalid.text()));
            check("日志打印实际异常类型与诊断",
                    invalid.logText.contains("实际异常:") && invalid.logText.contains("诊断:"),
                    abbreviate(invalid.logText));
            check("日志记录两种加载模式都试过",
                    invalid.logText.contains("mode=path") && invalid.logText.contains("mode=library")
                            && invalid.logText.contains("已尝试 2 种模式"),
                    abbreviate(invalid.logText));

            // e-4: 只给库名（不含路径分隔符）→ mode=library（走 java.library.path）
            CliResult byName = runCli("native-by-name", logsDir.resolve("native-by-name.log"),
                    "--pid", String.valueOf(pid),
                    "--skip-wait",
                    "--lib", "starsword_jvmti_selftest_absent_lib");
            check("--lib 只给库名且不存在时 exit=5", byName.exitCode == 5,
                    "实际 exit=" + byName.exitCode + " " + abbreviate(byName.text()));
            check("库名模式日志含 mode=library 与 java.library.path",
                    byName.logText.contains("mode=library")
                            && byName.logText.contains("java.library.path"),
                    abbreviate(byName.logText));

            try (AttachApi.Handle afterFailure = api.attach(String.valueOf(pid))) {
                check("失败的 native 加载不影响目标 JVM（仍可 attach）", afterFailure != null, "");
            }
        } finally {
            stopTarget(target);
        }
    }

    private static void testNativeLibraryLoad() throws Exception {
        if (nativeLibrary == null) {
            System.out.println("[SKIP] 未找到已构建的 native 库（可设 STARSWORD_JVMTI_LIB，或先构建 "
                    + "native/starsword_jvmti）：跳过 mode=path 成功用例（不算失败）");
            return;
        }
        System.out.println("[INFO] 使用已构建 native 库: " + nativeLibrary);
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        Process target = startTarget("native-load", environment, "--selftest-target", "native-load");
        try {
            long pid = target.pid();
            Path log = logsDir.resolve("native-load.log");
            CliResult result = runCli("native-load", log,
                    "--pid", String.valueOf(pid),
                    "--skip-wait",
                    "--lib", nativeLibrary.toString());
            check("已构建 native 库经 mode=path 加载成功 exit=0", result.exitCode == 0,
                    "实际 exit=" + result.exitCode + " " + abbreviate(result.text()));
            check("日志记录 load OK channel=native mode=path",
                    result.logText.contains("load OK channel=native mode=path"),
                    abbreviate(result.logText));
            AttachApi api = AttachApi.load();
            try (AttachApi.Handle handle = api.attach(String.valueOf(pid))) {
                check("native agent 加载后目标 JVM 仍可 attach（没有崩溃）", handle != null, "");
            }
            Path nativeSideLog = baseDir.resolve("target-native-load").resolve("starsword_jvmti.log");
            System.out.println("[INFO] native agent 侧日志 " + nativeSideLog + " 存在="
                    + Files.isRegularFile(nativeSideLog) + "（由 native agent 自己的配置决定，仅作参考）");
        } finally {
            stopTarget(target);
        }
    }

    private static void testJavaAgentFallback() throws Exception {
        boolean jarPresent = agentJar != null && Files.isRegularFile(agentJar);
        check("java agent 测试 jar 存在: " + agentJar, jarPresent,
                "缺失时无法验证 loadAgent 回退（先构建 agent/ 或确认 agent/build/libs/）");
        if (!jarPresent) {
            return;
        }
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        Process target = startTarget("java-agent", environment, "--selftest-target", "java-agent");
        try {
            long pid = target.pid();
            Path missing = baseDir.resolve("no-such-native-dir")
                    .resolve("starsword_jvmti_absent.dll").toAbsolutePath().normalize();
            Path log = logsDir.resolve("java-agent-fallback.log");
            CliResult result = runCli("java-agent-fallback", log,
                    "--pid", String.valueOf(pid),
                    "--skip-wait",
                    "--lib", missing.toString(),
                    "--fallback",
                    "--java-agent-jar", agentJar.toAbsolutePath().toString(),
                    "--agent-options", "mode=probe,watchdog=0");
            check("native 缺失 + --fallback 回退成功（exit=0）", result.exitCode == 0,
                    "实际 exit=" + result.exitCode + " " + abbreviate(result.text()));
            check("日志含 channel=native 失败原因",
                    result.logText.contains("channel=native")
                            && (result.logText.contains("找不到 native 库")
                            || result.logText.contains("没有可用的 native 库")),
                    abbreviate(result.logText));
            check("日志含 load OK channel=java", result.logText.contains("load OK channel=java"),
                    abbreviate(result.logText));
            Path agentSideLog = baseDir.resolve("target-java-agent").resolve("logs")
                    .resolve("starsword-agent.log");
            check("目标侧 agent 已初始化（logs/starsword-agent.log 存在）",
                    Files.isRegularFile(agentSideLog), "路径=" + agentSideLog);
        } finally {
            stopTarget(target);
        }
    }

    private static void testFailureExitCodes() throws Exception {
        long absent = findAbsentPid();
        CliResult fake = runCli("fake-pid", logsDir.resolve("fake-pid.log"),
                "--pid", String.valueOf(absent),
                "--probe",
                "--timeout", "3");
        check("伪造 PID " + absent + " 返回 exit=3", fake.exitCode == 3,
                "实际 exit=" + fake.exitCode + " " + abbreviate(fake.text()));
        check("伪造 PID 日志可读（PID 不在候选里）",
                fake.logText.contains("不在") || fake.logText.contains("不存在")
                        || fake.logText.contains("not found"),
                abbreviate(fake.logText));

        long selfPid = ProcessHandle.current().pid();
        InProcessResult selfResult = runInProcess("self-attach", logsDir.resolve("self-attach.log"),
                "--pid", String.valueOf(selfPid),
                "--probe",
                "--timeout", "5",
                "--interval", "200");
        check("attach 到自身（self-attach 被拒）返回 exit=4", selfResult.exitCode == 4,
                "实际 exit=" + selfResult.exitCode + " " + abbreviate(selfResult.text()));
        check("日志含 attach 失败与 self-attach 诊断",
                selfResult.logText.contains("attach 失败") && selfResult.logText.contains("self-attach"),
                abbreviate(selfResult.logText));
        check("权限类 attach 失败归入 exit=4",
                StarSwordAttach.classifyAttachFailure(new IOException("Access is denied")) == 4, "");
        check("权限失败诊断含'权限'线索",
                StarSwordAttach.describeAttachFailure(new IOException("Access is denied")).contains("权限"),
                StarSwordAttach.describeAttachFailure(new IOException("Access is denied")));
    }

    private static void testPidFollow() throws Exception {
        // displayName 必须"同一轮的两个 dummy 完全相同、与其它并行的测试轮次不同"：
        // 跟随逻辑靠 displayName 精确认领新 PID；如果参数写死，同机并行的其它自测进程可能被误认。
        String followTag = "pid-follow-" + Long.toHexString(System.nanoTime());
        Map<String, String> firstEnvironment = new LinkedHashMap<>();
        firstEnvironment.put("ATTACH_SELFTEST_TOKEN", "follow-target-1");
        firstEnvironment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        firstEnvironment.put("ATTACH_SELFTEST_EXIT_AFTER_MS", "8000");
        Process first = startTarget("follow-1", firstEnvironment, "--selftest-target", followTag);
        Process second = null;
        try {
            long firstPid = first.pid();
            Path log = logsDir.resolve("pid-follow.log");
            // 用显式 --pid 起手，避免同机并行的其它 JVM 被 --match 误选中；
            // 跟随阶段仍走 displayName（followTag 唯一）找回新 PID。
            CliHandle cli = startCli("pid-follow", log,
                    "--pid", String.valueOf(firstPid),
                    "--marker", "READY=1",
                    "--probe",
                    "--timeout", "60",
                    "--interval", "200",
                    "--max-restarts", "2");

            boolean attachedFirst = waitForFileContains(log, "attach OK", 10_000L);
            check("工具已 attach 到第一个 PID " + firstPid, attachedFirst,
                    "日志=" + abbreviate(readTextIfExists(log)));
            check("attach 日志里的 pid 与第一个目标一致", readTextIfExists(log).contains("attach OK pid=" + firstPid),
                    abbreviate(readTextIfExists(log)));

            boolean firstExited = first.waitFor(15, TimeUnit.SECONDS);
            check("第一个目标已退出（模拟目标进程自我重启）", firstExited,
                    "pid=" + firstPid + " 仍在运行");
            if (!firstExited) {
                first.destroyForcibly();
                first.waitFor(5, TimeUnit.SECONDS);
            }

            Map<String, String> secondEnvironment = new LinkedHashMap<>();
            secondEnvironment.put("ATTACH_SELFTEST_TOKEN", "follow-target-2");
            secondEnvironment.put("ATTACH_SELFTEST_MARKER_PROP", "READY");
            secondEnvironment.put("ATTACH_SELFTEST_MARKER_VALUE", "1");
            secondEnvironment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "500");
            second = startTarget("follow-2", secondEnvironment, "--selftest-target", followTag);
            long secondPid = second.pid();

            CliResult result = finishCli(cli);
            check("PID 跟随成功后返回 exit=0", result.exitCode == 0,
                    "实际 exit=" + result.exitCode + " " + abbreviate(result.text()));
            check("日志记录换 PID（含新旧 PID）",
                    result.logText.contains("目标换 PID")
                            && result.logText.contains(String.valueOf(firstPid))
                            && result.logText.contains(String.valueOf(secondPid)),
                    abbreviate(result.logText));
            check("日志记录 PID 跟随计数", result.logText.contains("PID 跟随 #"),
                    abbreviate(result.logText));
            check("probe 证明已 attach 到新 PID 的进程（token=follow-target-2）",
                    result.logText.contains("attach.selftest.token=follow-target-2"),
                    abbreviate(result.logText));
            check("新 PID 与旧 PID 不同", secondPid != firstPid,
                    "first=" + firstPid + " second=" + secondPid);
        } finally {
            stopTarget(first);
            if (second != null) {
                stopTarget(second);
            }
        }
    }

    /**
     * j) {@code --watch} 崩溃回退：
     * <ul>
     *   <li>参数契约：缺值 / 非整数 / 越界都 exit 2（在目标发现之前就失败）；</li>
     *   <li>窗口内目标自行退出 → exit 7 + 日志 {@code watch.died}（pid/aliveMs/action=abort）；</li>
     *   <li>窗口结束仍存活 → exit 0 + 日志 {@code watch.ok}（pid/aliveMs），且窗口真的等满。</li>
     * </ul>
     * "成功注入"优先用真实注入载体（已构建 native 库 / java agent jar），两者都没有时退回
     * {@code --probe}——监护逻辑本身不依赖注入通道，这样无 DLL 的机器也能跑完本用例。
     */
    private static void testWatch() throws Exception {
        // j-1: 参数契约（不依赖目标进程：parse 阶段就应失败）
        // 缺值必须用进程内调用：runCli 会在参数末尾自动补 "--log <路径>"，
        // 那样 "--watch" 会把 "--log" 当成值（得到的是"需要整数"而不是"缺少值"）。
        InProcessResult missingValue = runInProcess("watch-missing-value", null, "--watch");
        check("--watch 缺值返回 exit=2", missingValue.exitCode == 2,
                "实际 exit=" + missingValue.exitCode + " " + abbreviate(missingValue.text()));
        check("--watch 缺值输出用法错误（含\"缺少值\"）",
                missingValue.consoleText.contains("缺少值"),
                abbreviate(missingValue.consoleText));

        CliResult badValue = runCli("watch-bad-value",
                logsDir.resolve("watch-bad-value.log"), "--watch", "not-a-number");
        check("--watch 非整数返回 exit=2", badValue.exitCode == 2,
                "实际 exit=" + badValue.exitCode + " " + abbreviate(badValue.text()));
        check("--watch 非整数输出用法错误（含\"需要整数\"）",
                badValue.consoleText.contains("需要整数"),
                abbreviate(badValue.consoleText));

        CliResult outOfRange = runCli("watch-out-of-range",
                logsDir.resolve("watch-out-of-range.log"), "--watch", "86401");
        check("--watch 超出范围（86401）返回 exit=2", outOfRange.exitCode == 2,
                "实际 exit=" + outOfRange.exitCode + " " + abbreviate(outOfRange.text()));
        check("--watch 越界输出用法错误（含\"超出范围\"）",
                outOfRange.consoleText.contains("超出范围"),
                abbreviate(outOfRange.consoleText));

        // j-2: 窗口内目标死亡 → exit 7 + watch.died
        Map<String, String> dyingEnvironment = new LinkedHashMap<>();
        dyingEnvironment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        // 10s 后自行退出：给 attach/注入留足时间，又远小于 40s 监护窗口，专测"窗口内死亡"。
        dyingEnvironment.put("ATTACH_SELFTEST_EXIT_AFTER_MS", "10000");
        Process dying = startTarget("watch-died", dyingEnvironment, "--selftest-target", "watch-died");
        try {
            long pid = dying.pid();
            Path log = logsDir.resolve("watch-died.log");
            List<String> arguments = new ArrayList<>(List.of(watchSuccessArguments(String.valueOf(pid))));
            arguments.add("--watch");
            arguments.add("40");
            long began = System.currentTimeMillis();
            CliResult died = runCli("watch-died", log, arguments.toArray(new String[0]));
            long elapsed = System.currentTimeMillis() - began;
            check("watch 窗口内目标死亡返回 exit=7", died.exitCode == 7,
                    "实际 exit=" + died.exitCode + " " + abbreviate(died.text()));
            check("watch.died 日志含 pid/aliveMs/action=abort",
                    died.logText.contains("watch.died") && died.logText.contains("action=abort")
                            && died.logText.contains("aliveMs=") && died.logText.contains("pid=" + pid),
                    abbreviate(died.logText));
            check("watch.died 发生在 40s 窗口结束之前（耗时 < 30s）",
                    elapsed < 30_000L, "实际耗时=" + elapsed + "ms");
        } finally {
            stopTarget(dying);
        }

        // j-3: 窗口结束仍存活 → exit 0 + watch.ok
        Map<String, String> aliveEnvironment = new LinkedHashMap<>();
        aliveEnvironment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        Process alive = startTarget("watch-alive", aliveEnvironment, "--selftest-target", "watch-alive");
        try {
            long pid = alive.pid();
            Path log = logsDir.resolve("watch-alive.log");
            List<String> arguments = new ArrayList<>(List.of(watchSuccessArguments(String.valueOf(pid))));
            arguments.add("--watch");
            arguments.add("2");
            long began = System.currentTimeMillis();
            CliResult ok = runCli("watch-alive", log, arguments.toArray(new String[0]));
            long elapsed = System.currentTimeMillis() - began;
            check("watch 窗口结束仍存活返回 exit=0", ok.exitCode == 0,
                    "实际 exit=" + ok.exitCode + " " + abbreviate(ok.text()));
            check("watch.ok 日志含 pid/aliveMs",
                    ok.logText.contains("watch.ok") && ok.logText.contains("aliveMs=")
                            && ok.logText.contains("pid=" + pid),
                    abbreviate(ok.logText));
            check("参数摘要日志同步 watch=2s", ok.logText.contains("watch=2s"),
                    abbreviate(ok.logText));
            check("watch 窗口确实等满（总耗时 >= 1500ms）", elapsed >= 1500L,
                    "实际耗时=" + elapsed + "ms");
            check("watch.ok 后目标确实仍在运行", alive.isAlive(), "pid=" + pid);
        } finally {
            stopTarget(alive);
        }
    }

    /**
     * 为 --watch 用例选择"成功注入"的参数：优先已构建 native 库（真实注入），
     * 其次 java agent 回退（也是真实注入），两者都没有时退回 --probe（只验证监护逻辑）。
     *
     * <p>本机 DLL/jar 的可用性与 e/f 用例一致：e' 证明 native 库可加载，f 证明 jar 可加载，
     * 所以这里复用同一套载体，不会引入新的环境依赖。
     */
    private static String[] watchSuccessArguments(String pid) {
        List<String> arguments = new ArrayList<>();
        arguments.add("--pid");
        arguments.add(pid);
        if (nativeLibrary != null) {
            arguments.add("--lib");
            arguments.add(nativeLibrary.toAbsolutePath().toString());
            return arguments.toArray(new String[0]);
        }
        if (agentJar != null && Files.isRegularFile(agentJar)) {
            Path missing = baseDir.resolve("no-such-native-dir")
                    .resolve("starsword_jvmti_absent.dll").toAbsolutePath().normalize();
            arguments.add("--lib");
            arguments.add(missing.toString());
            arguments.add("--fallback");
            arguments.add("--java-agent-jar");
            arguments.add(agentJar.toAbsolutePath().toString());
            arguments.add("--agent-options");
            arguments.add("mode=probe,watchdog=0");
            return arguments.toArray(new String[0]);
        }
        arguments.add("--probe");
        return arguments.toArray(new String[0]);
    }

    // ------------------------------------------------------------------
    // k) --wait-target 常驻等待目标出现
    // ------------------------------------------------------------------

    /**
     * k) {@code --wait-target} 常驻等待目标出现（离线，不开 MC）：
     * <ul>
     *   <li><b>主场景</b>：先起"常驻等待"的 attach 进程（目标还不存在），再起一个 dummy 目标；
     *       断言等待进程在目标出现前一直存活并持续轮询，目标出现后
     *       {@code wait.target.found at +Xms} → {@code attach OK} 在 2s 内完成、退出码 0；</li>
     *   <li><b>目标已存在</b>：{@code --wait-target} 非 0 时首次 list() 即命中，立即继续原流程；</li>
     *   <li><b>{@code --once}</b>：只扫一次 list()，未命中立即 exit 3；</li>
     *   <li><b>超时</b>：{@code --wait-target 2} 等不到目标 → exit 3 + "等待目标出现超时"；</li>
     *   <li><b>参数契约</b>：非整数 → exit 2；{@code --help} 含本选项（在 testUsage 里断言）。</li>
     * </ul>
     *
     * <p>关于 "&lt;2s"：found→attach 的耗时里包含 JDK attach 握手本身；本机实测该握手本身
     * 常有 1.0~1.9s 抖动（与是否使用 --wait-target 无关：对一个已稳定运行 3s 的目标 attach
     * 同样需要 ~1.9s），所以单次抖动 &gt;= 2s 时把整个场景重跑（最多 3 次），断言"确实有一次
     * &lt; 2s"，既验证真实延迟又避免环境抖动造成假失败。
     */
    private static void testWaitTarget() throws Exception {
        // k-1: 参数契约（不依赖目标进程）
        InProcessResult badValue = runInProcess("wait-target-bad-value", null,
                "--wait-target", "not-a-number");
        check("--wait-target 非整数返回 exit=2", badValue.exitCode == 2,
                "实际 exit=" + badValue.exitCode + " " + abbreviate(badValue.text()));
        check("--wait-target 非整数输出用法错误（含\"需要整数\"）",
                badValue.consoleText.contains("需要整数"),
                abbreviate(badValue.consoleText));

        CliResult outOfRange = runCli("wait-target-out-of-range",
                logsDir.resolve("wait-target-out-of-range.log"),
                "--pid", "999999",
                "--wait-target", "86401");
        check("--wait-target 超出范围（86401）返回 exit=2", outOfRange.exitCode == 2,
                "实际 exit=" + outOfRange.exitCode + " " + abbreviate(outOfRange.text()));
        check("--wait-target 越界输出用法错误（含\"超出范围\"）",
                outOfRange.consoleText.contains("超出范围"),
                abbreviate(outOfRange.consoleText));

        // k-2: 主场景——先起等待进程，再起目标，验证"目标出现后 <2s 内完成 attach"
        LateTargetScenario late = runLateTargetScenario();
        check("目标出现前等待进程保持存活并持续轮询（未立即 exit 3）",
                late.polledBeforeTarget,
                "polledBeforeTarget=" + late.polledBeforeTarget + " exit=" + late.exitCode);
        check("目标出现后被发现（日志含 wait.target.found at +Xms）",
                late.foundAtMs >= 0L && late.logText.contains("wait.target.found at +"),
                "foundAt=+" + late.foundAtMs + "ms " + abbreviate(late.logText));
        check("wait.target 发现目标后 attach 在 2s 内完成", late.activatedWithin2s(),
                "foundAt=+" + late.foundAtMs + "ms attachAt=+" + late.attachAtMs
                        + "ms delta=" + late.attachDeltaMs + "ms");
        check("目标出现后 attach 成功退出 exit=0", late.exitCode == 0,
                "实际 exit=" + late.exitCode + " " + abbreviate(late.logText));
        check("参数摘要日志同步 waitTarget=30s", late.logText.contains("waitTarget=30s"),
                abbreviate(late.logText));

        // k-3: 目标已存在时 --wait-target 首次 list() 即命中，立即继续原流程
        Map<String, String> existingEnvironment = new LinkedHashMap<>();
        existingEnvironment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        Process existing = startTarget("wait-target-existing", existingEnvironment,
                "--selftest-target", "wait-target-existing");
        try {
            CliResult immediate = runCli("wait-target-existing",
                    logsDir.resolve("wait-target-existing.log"),
                    "--pid", String.valueOf(existing.pid()),
                    "--wait-target", "5",
                    "--probe");
            check("目标已存在时 --wait-target 首次尝试即命中（exit=0）", immediate.exitCode == 0,
                    "实际 exit=" + immediate.exitCode + " " + abbreviate(immediate.text()));
            check("目标已存在时日志含 wait.target.try #1 与 wait.target.found",
                    immediate.logText.contains("wait.target.try #1")
                            && immediate.logText.contains("wait.target.found"),
                    abbreviate(immediate.logText));
        } finally {
            stopTarget(existing);
        }

        // k-4: --once 时只扫一次（不轮询），未命中立即 exit 3
        String onceToken = "wait-once-" + Long.toHexString(System.nanoTime());
        CliResult once = runCli("wait-target-once", logsDir.resolve("wait-target-once.log"),
                "--match", onceToken,
                "--wait-target", "30",
                "--once",
                "--probe");
        check("--once + --wait-target 只扫一次后 exit=3", once.exitCode == 3,
                "实际 exit=" + once.exitCode + " " + abbreviate(once.text()));
        check("--once + --wait-target 日志说明只扫一次",
                once.logText.contains("只扫一次"),
                abbreviate(once.logText));
        check("--once 只出现 1 次 wait.target.try（确实没轮询）",
                countOccurrences(once.logText, "wait.target.try #") == 1,
                abbreviate(once.logText));

        // k-5: 超时 → exit 3 + 可读诊断
        String timeoutToken = "wait-timeout-" + Long.toHexString(System.nanoTime());
        CliResult timeout = runCli("wait-target-timeout", logsDir.resolve("wait-target-timeout.log"),
                "--match", timeoutToken,
                "--wait-target", "2",
                "--interval", "200",
                "--probe");
        check("--wait-target 等不到目标时超时 exit=3", timeout.exitCode == 3,
                "实际 exit=" + timeout.exitCode + " " + abbreviate(timeout.text()));
        check("超时日志含\"等待目标出现超时\"与排查提示",
                timeout.logText.contains("等待目标出现超时") && timeout.logText.contains("排查"),
                abbreviate(timeout.logText));
    }

    /**
     * 跑一次"先起等待进程、再起目标"的场景，返回关键时间点；单次 found→attach &gt;= 2s 时重跑
     * （环境 attach 握手抖动，详见 {@link #testWaitTarget()}），最多 3 次，返回最好（最后一次）结果。
     */
    private static LateTargetScenario runLateTargetScenario() throws Exception {
        LateTargetScenario best = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            String label = attempt == 1 ? "wait-target-late" : "wait-target-late-retry" + attempt;
            // displayName 里带唯一 token：只可能匹配本轮 dummy 目标（同时排除并行测试的干扰）。
            String token = "wait-late-" + Long.toHexString(System.nanoTime());
            Path log = logsDir.resolve(label + ".log");
            CliHandle cli = startCli(label, log,
                    "--match", token,
                    "--wait-target", "30",
                    "--interval", "200",
                    "--probe");
            Process target = null;
            LateTargetScenario scenario = new LateTargetScenario();
            try {
                // 先确认"等待进程还活着、已经轮询了至少 3 次"，再起目标：证明常驻等待生效。
                boolean polled = waitForFileContains(log, "wait.target.try #3", 15_000L);
                scenario.polledBeforeTarget = polled && cli.process.isAlive();
                Map<String, String> environment = new LinkedHashMap<>();
                environment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
                target = startTarget(label + "-target", environment, "--selftest-target", token);
                scenario.targetPid = target.pid();
                CliResult result = finishCli(cli);
                scenario.exitCode = result.exitCode;
                scenario.logText = result.logText.concat("\n").concat(result.consoleText);
                scenario.foundAtMs = parseRelativeMillis(result.logText, "wait.target.found");
                scenario.attachAtMs = parseRelativeMillis(result.logText, "attach OK");
                if (scenario.foundAtMs >= 0L && scenario.attachAtMs >= 0L) {
                    scenario.attachDeltaMs = scenario.attachAtMs - scenario.foundAtMs;
                }
            } finally {
                if (target != null) {
                    stopTarget(target);
                }
            }
            best = scenario;
            if (scenario.exitCode == 0 && scenario.instantEnough()) {
                return scenario;
            }
            System.out.println("[INFO] wait-target 第 " + attempt + " 次场景：exit="
                    + scenario.exitCode + " foundAt=+" + scenario.foundAtMs + "ms attachAt=+"
                    + scenario.attachAtMs + "ms delta=" + scenario.attachDeltaMs
                    + "ms（>=2000ms 或失败，重试）");
        }
        return best;
    }

    /** 从 attach 日志里取"某行 at +Xms"的相对启动毫秒数（取第一条匹配行；-1 表示没有）。 */
    private static long parseRelativeMillis(String logText, String marker) {
        if (logText == null || logText.isBlank()) {
            return -1L;
        }
        for (String line : logText.split("\\R")) {
            if (!line.contains(marker)) {
                continue;
            }
            Matcher lineMatcher = RELATIVE_TIME_PATTERN.matcher(line);
            if (lineMatcher.find()) {
                return Long.parseLong(lineMatcher.group(1));
            }
        }
        return -1L;
    }

    private static int countOccurrences(String text, String needle) {
        if (text == null || text.isEmpty() || needle == null || needle.isEmpty()) {
            return 0;
        }
        int count = 0;
        int from = 0;
        while (true) {
            int index = text.indexOf(needle, from);
            if (index < 0) {
                return count;
            }
            count++;
            from = index + needle.length();
        }
    }

    // ------------------------------------------------------------------
    // l) P1 新参数契约（可离线跑：全部在参数解析阶段结束，不依赖跨进程 attach）
    // ------------------------------------------------------------------

    /**
     * l) P1 新参数契约（<b>不需要目标进程/attach</b>，沙箱里也能跑）：
     * <ul>
     *   <li>{@code --marker-optional} / {@code --marker-wait} 的解析与默认上限关系；</li>
     *   <li>{@code --supervise} 解析、与 {@code --watch}/{@code --list} 的互斥；</li>
     *   <li>参数错误统一 exit 2（缺 --marker / 非整数 / 越界）；</li>
     *   <li>{@code --help} 含新选项与退出码 8；</li>
     *   <li>{@link StarSwordAttach#superviseGiveUpReason} 的状态机纯函数与退出码常量。</li>
     * </ul>
     */
    private static void testP1Options() throws Exception {
        // 1) 纯解析（进程内，不碰 attach API）
        AttachOptions optional = AttachOptions.parse(
                new String[]{"--marker", "READY=1", "--marker-optional"});
        check("--marker-optional 解析为 markerOptional=true", optional.markerOptional(), "");
        check("--marker-optional 默认上限沿用 --timeout（"
                        + AttachOptions.DEFAULT_TIMEOUT_SECONDS + "s）",
                optional.markerWaitLimitSeconds() == AttachOptions.DEFAULT_TIMEOUT_SECONDS,
                "实际=" + optional.markerWaitLimitSeconds() + "s");
        check("--marker-optional 不影响 marker 期望值解析",
                "READY".equals(optional.markerProp()) && "1".equals(optional.markerValue()), "");

        AttachOptions markerWait = AttachOptions.parse(
                new String[]{"--marker", "READY", "--marker-wait", "7"});
        check("--marker-wait 7 解析为上限 7s", markerWait.markerWaitLimitSeconds() == 7L,
                "实际=" + markerWait.markerWaitLimitSeconds() + "s");
        check("--marker-wait 隐含 --marker-optional 语义", markerWait.markerOptional(), "");
        check("--marker-wait 0 = 不等标记（上限 0s）",
                AttachOptions.parse(new String[]{"--marker", "R", "--marker-wait", "0"})
                        .markerWaitLimitSeconds() == 0L, "");

        AttachOptions supervise = AttachOptions.parse(
                new String[]{"--supervise", "--max-restarts", "2"});
        check("--supervise 解析成功且沿用 --max-restarts",
                supervise.supervise() && supervise.maxRestarts() == 2,
                "supervise=" + supervise.supervise() + " maxRestarts=" + supervise.maxRestarts());

        // 2) --supervise 状态机（纯函数，生产代码实际调用）
        check("supervise 状态机：未耗尽 continue",
                StarSwordAttach.superviseGiveUpReason(1, 2, false) == null, "");
        check("supervise 状态机：达到 --max-restarts 放弃（reason=maxRestarts）",
                "maxRestarts".equals(StarSwordAttach.superviseGiveUpReason(2, 2, false)), "");
        check("supervise 状态机：--once 时目标死亡即放弃（reason=once）",
                "once".equals(StarSwordAttach.superviseGiveUpReason(0, 9, true)), "");
        check("supervise 放弃退出码=8，且与 --watch 的 7 区分",
                StarSwordAttach.EXIT_SUPERVISE_GIVEUP == 8
                        && StarSwordAttach.EXIT_WATCH_DIED == 7,
                "giveup=" + StarSwordAttach.EXIT_SUPERVISE_GIVEUP
                        + " watch=" + StarSwordAttach.EXIT_WATCH_DIED);

        // 3) 参数错误（parse 阶段就结束，不需要目标进程）
        CliResult optionalWithoutMarker = runCli("p1-optional-no-marker",
                logsDir.resolve("p1-optional-no-marker.log"), "--marker-optional");
        check("--marker-optional 缺 --marker 时 exit=2", optionalWithoutMarker.exitCode == 2,
                "实际 exit=" + optionalWithoutMarker.exitCode);
        check("缺 --marker 的错误信息说明需要配合 --marker",
                optionalWithoutMarker.consoleText.contains("配合")
                        && optionalWithoutMarker.consoleText.contains("--marker"),
                abbreviate(optionalWithoutMarker.consoleText));

        CliResult waitWithoutMarker = runCli("p1-wait-no-marker",
                logsDir.resolve("p1-wait-no-marker.log"), "--marker-wait", "5");
        check("--marker-wait 缺 --marker 时 exit=2", waitWithoutMarker.exitCode == 2,
                "实际 exit=" + waitWithoutMarker.exitCode);

        CliResult badWait = runCli("p1-wait-bad-value",
                logsDir.resolve("p1-wait-bad-value.log"),
                "--marker", "READY", "--marker-wait", "not-a-number");
        check("--marker-wait 非整数 exit=2", badWait.exitCode == 2,
                "实际 exit=" + badWait.exitCode);
        check("--marker-wait 非整数输出'需要整数'",
                badWait.consoleText.contains("需要整数"), abbreviate(badWait.consoleText));

        CliResult outOfRangeWait = runCli("p1-wait-out-of-range",
                logsDir.resolve("p1-wait-out-of-range.log"),
                "--marker", "READY", "--marker-wait", "86401");
        check("--marker-wait 越界（86401）exit=2", outOfRangeWait.exitCode == 2,
                "实际 exit=" + outOfRangeWait.exitCode);
        check("--marker-wait 越界输出'超出范围'",
                outOfRangeWait.consoleText.contains("超出范围"), abbreviate(outOfRangeWait.consoleText));

        CliResult conflictWatch = runCli("p1-supervise-watch-conflict",
                logsDir.resolve("p1-supervise-watch-conflict.log"),
                "--supervise", "--watch", "5");
        check("--supervise 与 --watch 互斥 exit=2", conflictWatch.exitCode == 2,
                "实际 exit=" + conflictWatch.exitCode);
        check("互斥错误信息说明两种监护的区别",
                conflictWatch.consoleText.contains("不能同时使用")
                        && conflictWatch.consoleText.contains("--watch"),
                abbreviate(conflictWatch.consoleText));

        CliResult conflictList = runCli("p1-supervise-list-conflict",
                logsDir.resolve("p1-supervise-list-conflict.log"),
                "--supervise", "--list");
        check("--supervise 与 --list 互斥 exit=2", conflictList.exitCode == 2,
                "实际 exit=" + conflictList.exitCode);

        // 4) --help 说明
        CliResult help = runCli("p1-help", logsDir.resolve("p1-help.log"), "--help");
        check("--help 返回 exit=0", help.exitCode == 0, "实际 exit=" + help.exitCode);
        check("--help 含 --supervise 与 supervise.giveup / 退出码 8",
                help.consoleText.contains("--supervise")
                        && help.consoleText.contains("supervise.giveup")
                        && help.consoleText.contains("8  --supervise"),
                abbreviate(help.consoleText));
        check("--help 含 --marker-optional 与 --marker-wait",
                help.consoleText.contains("--marker-optional")
                        && help.consoleText.contains("--marker-wait")
                        && help.consoleText.contains("marker.timeout"),
                abbreviate(help.consoleText));
        check("--help 的退出码表同时列出 7（--watch）与 8（--supervise）",
                help.consoleText.contains("7  --watch") && help.consoleText.contains("8  --supervise"),
                abbreviate(help.consoleText));
    }

    // ------------------------------------------------------------------
    // m) --marker-optional / --marker-wait（跨进程）
    // ------------------------------------------------------------------

    /**
     * m) {@code --marker-optional} / {@code --marker-wait}：
     * <ul>
     *   <li>目标<b>永不</b>设置标记 → 等满 {@code --marker-wait} 后仍然注入（exit 0，
     *       日志 {@code marker.timeout action=continue}，probe 正常）；</li>
     *   <li>目标会设置标记但<b>晚于</b> {@code --marker-wait} → 同样超时后继续注入
     *       （证明是"超时仍注入"而不是"提前命中"）；</li>
     *   <li>对照：不带本参数时，同样目标仍按旧行为 exit 3（缺省不变）。</li>
     * </ul>
     */
    private static void testMarkerOptional() throws Exception {
        // m-1: 标记永不出现 → 超时后仍注入
        Map<String, String> neverEnvironment = new LinkedHashMap<>();
        neverEnvironment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        Process never = startTarget("marker-optional-never", neverEnvironment,
                "--selftest-target", "marker-optional-never");
        try {
            long pid = never.pid();
            Path log = logsDir.resolve("marker-optional-never.log");
            long began = System.currentTimeMillis();
            CliResult result = runCli("marker-optional-never", log,
                    "--pid", String.valueOf(pid),
                    "--marker", "READY=1",
                    "--marker-optional",
                    "--marker-wait", "2",
                    "--interval", "200",
                    "--probe");
            long elapsed = System.currentTimeMillis() - began;
            check("标记永不出现 + --marker-optional：仍注入成功 exit=0", result.exitCode == 0,
                    "实际 exit=" + result.exitCode + " " + abbreviate(result.text()));
            check("日志记录 marker.timeout action=continue",
                    result.logText.contains("marker.timeout")
                            && result.logText.contains("action=continue"),
                    abbreviate(result.logText));
            check("确实等满了 --marker-wait 窗口（总耗时 >= 1500ms）",
                    elapsed >= 1500L, "实际耗时=" + elapsed + "ms");
            check("超时后仍正常 probe（probe OK + pid 正确）",
                    result.logText.contains("probe OK") && result.logText.contains("pid=" + pid),
                    abbreviate(result.logText));
            check("参数摘要同步 markerOptional=true / markerWait=2s",
                    result.logText.contains("markerOptional=true")
                            && result.logText.contains("markerWait=2s"),
                    abbreviate(result.logText));
        } finally {
            stopTarget(never);
        }

        // m-2: 目标会设标记，但晚于 --marker-wait → 超时后继续注入；确认没有"标记命中"
        Map<String, String> lateEnvironment = new LinkedHashMap<>();
        lateEnvironment.put("ATTACH_SELFTEST_MARKER_PROP", "READY");
        lateEnvironment.put("ATTACH_SELFTEST_MARKER_VALUE", "1");
        lateEnvironment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "8000");
        Process late = startTarget("marker-optional-late", lateEnvironment,
                "--selftest-target", "marker-optional-late");
        try {
            long pid = late.pid();
            CliResult result = runCli("marker-optional-late",
                    logsDir.resolve("marker-optional-late.log"),
                    "--pid", String.valueOf(pid),
                    "--marker", "READY=1",
                    "--marker-wait", "1",
                    "--interval", "200",
                    "--probe");
            check("标记比 --marker-wait 晚出现：超时后仍注入 exit=0", result.exitCode == 0,
                    "实际 exit=" + result.exitCode + " " + abbreviate(result.text()));
            check("日志含 marker.timeout 且没有'标记命中'（证明不是提前命中）",
                    result.logText.contains("marker.timeout")
                            && !result.logText.contains("标记命中"),
                    abbreviate(result.logText));
        } finally {
            stopTarget(late);
        }

        // m-3: 对照——同样目标/参数，不带 --marker-optional/--marker-wait 仍是旧行为 exit 3
        Map<String, String> controlEnvironment = new LinkedHashMap<>();
        controlEnvironment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        Process control = startTarget("marker-optional-control", controlEnvironment,
                "--selftest-target", "marker-optional-control");
        try {
            CliResult result = runCli("marker-optional-control",
                    logsDir.resolve("marker-optional-control.log"),
                    "--pid", String.valueOf(control.pid()),
                    "--marker", "READY=1",
                    "--timeout", "1",
                    "--interval", "200",
                    "--probe");
            check("对照：不带 optional 开关时目标标记永不出现仍 exit=3（默认行为未变）",
                    result.exitCode == 3, "实际 exit=" + result.exitCode);
            check("对照：日志含'等待标记超时'、且没有 marker.timeout（没有走继续注入）",
                    result.logText.contains("等待标记超时")
                            && !result.logText.contains("marker.timeout"),
                    abbreviate(result.logText));
        } finally {
            stopTarget(control);
        }
    }

    // ------------------------------------------------------------------
    // n) --supervise（跨进程）
    // ------------------------------------------------------------------

    /**
     * n) {@code --supervise} 常驻监护 + 换 PID 自动重附：
     * <ul>
     *   <li><b>主场景</b>：注入成功后目标退出 → {@code supervise.died} → 起一个同 displayName 的
     *       新目标 → {@code supervise.reattach.ok}；再让新目标退出且已用满 {@code --max-restarts}
     *       → {@code supervise.giveup reason=maxRestarts} + <b>exit 8</b>（与 {@code --watch} 的 7 区分）；</li>
     *   <li>{@code --once}：目标退出即 giveup（{@code reason=once}），不重附；</li>
     *   <li><b>等不到新目标</b>：目标退出后没有新 PID → {@code supervise.giveup reason=noTarget}。</li>
     * </ul>
     * 注入载体优先用真实 native 库/ java agent，缺失时用 {@code --probe}（监护逻辑不依赖通道，
     * 与 {@code --watch} 用例同一套 {@link #watchSuccessArguments(String)} 思路）。
     */
    private static void testSupervise() throws Exception {
        // n-1: 主场景——died → 换 PID 重附 → 再 died 时已耗尽 --max-restarts → exit 8
        String token = "supervise-" + Long.toHexString(System.nanoTime());
        Map<String, String> firstEnvironment = new LinkedHashMap<>();
        firstEnvironment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        Process first = startTarget("supervise-1", firstEnvironment, "--selftest-target", token);
        Process second = null;
        CliHandle cli = null;
        try {
            long firstPid = first.pid();
            Path log = logsDir.resolve("supervise.log");
            List<String> arguments = new ArrayList<>(List.of(
                    "--match", token,
                    "--supervise",
                    "--max-restarts", "1",
                    "--timeout", "30",
                    "--interval", "200"));
            arguments.addAll(List.of(superviseSuccessArguments()));
            cli = startCli("supervise", log, arguments.toArray(new String[0]));

            check("注入成功后进入常驻监护（日志 supervise.start）",
                    waitForFileContains(log, "supervise.start", 30_000L),
                    "日志=" + abbreviate(readTextIfExists(log)));
            check("supervise 监护的是首次注入的 PID " + firstPid,
                    readTextIfExists(log).contains("supervise.start pid=" + firstPid),
                    abbreviate(readTextIfExists(log)));

            // 模拟目标进程退出（崩溃/被关）
            stopTarget(first);
            check("目标退出后记录 supervise.died",
                    waitForFileContains(log, "supervise.died", 20_000L),
                    "日志=" + abbreviate(readTextIfExists(log)));

            // 同 displayName 的新进程出现 → 应被自动发现并重附
            Map<String, String> secondEnvironment = new LinkedHashMap<>();
            secondEnvironment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
            second = startTarget("supervise-2", secondEnvironment, "--selftest-target", token);
            long secondPid = second.pid();
            check("发现新匹配 PID 并自动重附成功（supervise.reattach.ok）",
                    waitForFileContains(log, "supervise.reattach.ok", 30_000L),
                    "日志=" + abbreviate(readTextIfExists(log)));
            check("重附日志含新旧 PID（" + firstPid + " -> " + secondPid + "）",
                    readTextIfExists(log).contains("supervise.reattach oldPid=" + firstPid)
                            && readTextIfExists(log).contains("newPid=" + secondPid),
                    abbreviate(readTextIfExists(log)));
            check("重附后重新进入监护（supervise.monitor）",
                    waitForFileContains(log, "supervise.monitor pid=" + secondPid, 10_000L),
                    abbreviate(readTextIfExists(log)));

            // 再次死亡且已用满 --max-restarts=1 → giveup + exit 8
            stopTarget(second);
            CliResult result = finishCli(cli);
            cli = null;
            check("重附次数耗尽后 exit=8（与 --watch 的 exit 7 区分）", result.exitCode == 8,
                    "实际 exit=" + result.exitCode + " " + abbreviate(result.text()));
            check("日志含 supervise.giveup reason=maxRestarts",
                    result.logText.contains("supervise.giveup")
                            && result.logText.contains("reason=maxRestarts"),
                    abbreviate(result.logText));
            check("supervise 日志事件齐全（died/reattach/reattach.ok/giveup）",
                    result.logText.contains("supervise.died")
                            && result.logText.contains("supervise.reattach oldPid=")
                            && result.logText.contains("supervise.reattach.ok")
                            && result.logText.contains("supervise.giveup"),
                    abbreviate(result.logText));
            check("没有 --watch 的 watch.died（两种监护退出码/日志区分）",
                    !result.logText.contains("watch.died"), abbreviate(result.logText));
        } finally {
            stopTarget(first);
            if (second != null) {
                stopTarget(second);
            }
            stopCli(cli);
        }

        // n-2: --once：目标死亡即 giveup（reason=once），不重附
        String onceToken = "supervise-once-" + Long.toHexString(System.nanoTime());
        Map<String, String> onceEnvironment = new LinkedHashMap<>();
        onceEnvironment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        Process onceTarget = startTarget("supervise-once", onceEnvironment,
                "--selftest-target", onceToken);
        CliHandle onceCli = null;
        try {
            Path log = logsDir.resolve("supervise-once.log");
            List<String> arguments = new ArrayList<>(List.of(
                    "--match", onceToken,
                    "--supervise",
                    "--once",
                    "--interval", "200"));
            arguments.addAll(List.of(superviseSuccessArguments()));
            onceCli = startCli("supervise-once", log, arguments.toArray(new String[0]));
            check("--once + --supervise：注入成功后进入监护",
                    waitForFileContains(log, "supervise.start", 30_000L),
                    "日志=" + abbreviate(readTextIfExists(log)));
            stopTarget(onceTarget);
            CliResult result = finishCli(onceCli);
            onceCli = null;
            check("--once + --supervise：目标死亡后 exit=8", result.exitCode == 8,
                    "实际 exit=" + result.exitCode + " " + abbreviate(result.text()));
            check("--once + --supervise：giveup reason=once",
                    result.logText.contains("supervise.giveup")
                            && result.logText.contains("reason=once"),
                    abbreviate(result.logText));
        } finally {
            stopTarget(onceTarget);
            stopCli(onceCli);
        }

        // n-3: 目标退出后没有新 PID → 等 --timeout 后 giveup reason=noTarget
        String noTargetToken = "supervise-notarget-" + Long.toHexString(System.nanoTime());
        Map<String, String> noTargetEnvironment = new LinkedHashMap<>();
        noTargetEnvironment.put("ATTACH_SELFTEST_MARKER_DELAY_MS", "600000");
        Process noTarget = startTarget("supervise-notarget", noTargetEnvironment,
                "--selftest-target", noTargetToken);
        CliHandle noTargetCli = null;
        try {
            Path log = logsDir.resolve("supervise-notarget.log");
            List<String> arguments = new ArrayList<>(List.of(
                    "--match", noTargetToken,
                    "--supervise",
                    "--max-restarts", "2",
                    "--timeout", "2",
                    "--interval", "200"));
            arguments.addAll(List.of(superviseSuccessArguments()));
            noTargetCli = startCli("supervise-notarget", log, arguments.toArray(new String[0]));
            check("等不到新目标场景：注入成功后进入监护",
                    waitForFileContains(log, "supervise.start", 30_000L),
                    "日志=" + abbreviate(readTextIfExists(log)));
            stopTarget(noTarget);
            CliResult result = finishCli(noTargetCli);
            noTargetCli = null;
            check("等不到新目标：exit=8", result.exitCode == 8,
                    "实际 exit=" + result.exitCode + " " + abbreviate(result.text()));
            check("等不到新目标：giveup reason=noTarget + wait.timeout",
                    result.logText.contains("reason=noTarget")
                            && result.logText.contains("supervise.wait.timeout"),
                    abbreviate(result.logText));
        } finally {
            stopTarget(noTarget);
            stopCli(noTargetCli);
        }
    }

    /**
     * 为 --supervise 用例选择"成功注入"的参数（目标靠 {@code --match} 发现，所以<b>不能</b>带
     * {@code --pid}）：优先已构建 native 库（真实注入），其次 java agent 回退，两者都没有时退回
     * {@code --probe}——监护/重附逻辑本身不依赖注入通道，与 {@code --watch} 用例同思路。
     */
    private static String[] superviseSuccessArguments() {
        List<String> arguments = new ArrayList<>();
        if (nativeLibrary != null) {
            arguments.add("--lib");
            arguments.add(nativeLibrary.toAbsolutePath().toString());
            return arguments.toArray(new String[0]);
        }
        if (agentJar != null && Files.isRegularFile(agentJar)) {
            Path missing = baseDir.resolve("no-such-native-dir")
                    .resolve("starsword_jvmti_absent.dll").toAbsolutePath().normalize();
            arguments.add("--lib");
            arguments.add(missing.toString());
            arguments.add("--fallback");
            arguments.add("--java-agent-jar");
            arguments.add(agentJar.toAbsolutePath().toString());
            arguments.add("--agent-options");
            arguments.add("mode=probe,watchdog=0");
            return arguments.toArray(new String[0]);
        }
        arguments.add("--probe");
        return arguments.toArray(new String[0]);
    }

    // ------------------------------------------------------------------
    // 环境准备
    // ------------------------------------------------------------------

    private static void prepare() throws Exception {
        workspaceRoot = findWorkspaceRoot();
        Path toolDir = workspaceRoot.resolve("tools").resolve("jvmti-attach");
        // 每次自测用独立的产物目录 + 独立的 class 快照：
        //  - 同机可能同时有别的自测/构建在跑（会删除/重写 build/selftest、重编译 build/classes），
        //    共享目录会让两轮自测互相踩日志与 class，产生假失败；
        //  - 独立快照也让 dummy/CLI 子进程不受并发 javac 影响。
        Path selftestRoot = toolDir.resolve("build").resolve("selftest");
        cleanOldRuns(selftestRoot);
        baseDir = selftestRoot.resolve("run-"
                + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now())
                + "-" + ProcessHandle.current().pid());
        logsDir = baseDir.resolve("logs");
        Files.createDirectories(logsDir);
        classesDir = baseDir.resolve("classes");
        copyClassSnapshot(locateClassesDir(), classesDir);
        javaExecutable = Paths.get(System.getProperty("java.home"), "bin",
                isWindows() ? "java.exe" : "java").toString();
        agentJar = locateAgentJar();
        nativeLibrary = locateNativeLibrary();

        System.out.println("==================== tools/jvmti-attach 自测 ====================");
        System.out.println("workspace   : " + workspaceRoot);
        System.out.println("java        : " + javaExecutable + " (" + System.getProperty("java.version") + ")");
        System.out.println("jdk.attach  : " + (AttachApi.available() ? "present" : "MISSING"));
        System.out.println("classes     : " + classesDir);
        System.out.println("agent jar   : " + (agentJar == null ? "<缺失>" : agentJar));
        System.out.println("native lib  : " + (nativeLibrary == null ? "<未构建，相关用例 SKIP>" : nativeLibrary));
        System.out.println("工作目录    : " + baseDir);
        System.out.println("file.encoding=" + System.getProperty("file.encoding"));
        check("运行环境带 jdk.attach（完整 JDK）", AttachApi.available(),
                "当前运行时没有 attach API，自测无意义");
    }

    private static Path findWorkspaceRoot() {
        Path current = Paths.get("").toAbsolutePath().normalize();
        Path candidate = current;
        for (int depth = 0; depth < 10 && candidate != null; depth++) {
            if (Files.isRegularFile(candidate.resolve("settings.gradle"))
                    && Files.isDirectory(candidate.resolve("tools"))
                    && Files.isDirectory(candidate.resolve("agent"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        return current;
    }

    /** 删掉过期的历史运行目录（只删 1 天前的，避免并行实例互相踩）。 */
    private static void cleanOldRuns(Path selftestRoot) {
        if (!Files.isDirectory(selftestRoot)) {
            return;
        }
        long cutoff = System.currentTimeMillis() - 24L * 3600L * 1000L;
        try (Stream<Path> stream = Files.list(selftestRoot)) {
            for (Path child : stream.toList()) {
                try {
                    if (Files.isDirectory(child)
                            && Files.getLastModifiedTime(child).toMillis() < cutoff) {
                        deleteRecursively(child);
                    }
                } catch (IOException ignored) {
                    // 过期目录删不掉不影响本次运行
                }
            }
        } catch (IOException ignored) {
            // 同上
        }
    }

    /** 把当前 classpath 目录的 .class 复制成本次运行专属的快照，避免并发重编译干扰。 */
    private static void copyClassSnapshot(Path source, Path target) throws IOException {
        Files.createDirectories(target);
        try (Stream<Path> stream = Files.walk(source)) {
            for (Path path : stream.toList()) {
                if (!Files.isRegularFile(path) || !path.toString().endsWith(".class")) {
                    continue;
                }
                Path relative = source.relativize(path);
                Path destination = target.resolve(relative);
                Path parent = destination.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.copy(path, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** 直接用自己所在 classpath 目录启动子 JVM，保证 dummy/CLI 与 SelfTest 是同一份编译产物。 */
    private static Path locateClassesDir() {
        try {
            Path location = Paths.get(SelfTest.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            if (!Files.isDirectory(location)) {
                throw new IllegalStateException("SelfTest 需要以目录形式的 classpath 运行（实际: "
                        + location + "）");
            }
            return location.toAbsolutePath().normalize();
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException("无法定位 SelfTest 的 classpath 目录", e);
        }
    }

    private static Path locateAgentJar() {
        Path libs = workspaceRoot.resolve("agent").resolve("build").resolve("libs");
        Path preferred = libs.resolve("star_sword_agent-1.0.0.jar");
        if (Files.isRegularFile(preferred)) {
            return preferred.toAbsolutePath().normalize();
        }
        if (!Files.isDirectory(libs)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(libs)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(path -> {
                        String name = path.getFileName().toString();
                        return name.startsWith("star_sword_agent") && name.endsWith(".jar");
                    })
                    .sorted()
                    .findFirst()
                    .map(path -> path.toAbsolutePath().normalize())
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 找本机已构建的 native 库（找到才跑 mode=path 成功用例，找不到打印 SKIP）。
     *
     * <p>顺序：{@code STARSWORD_JVMTI_LIB}（文件）→ {@code STARSWORD_JVMTI_DIR}（目录）→
     * {@code STARSWORD_JVMTI_TOOLCHAIN_OUT}（工具链输出目录）→
     * {@code %LOCALAPPDATA%\native-toolchain\out\starsword_jvmti} →
     * 仓库内 {@code native/starsword_jvmti/build{,...}}。
     */
    private static Path locateNativeLibrary() {
        List<String> names = libraryFileNames();
        String envLibrary = System.getenv("STARSWORD_JVMTI_LIB");
        if (envLibrary != null && !envLibrary.isBlank()) {
            Path path = Paths.get(envLibrary).toAbsolutePath().normalize();
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        List<Path> directories = new ArrayList<>();
        String envDirectory = System.getenv("STARSWORD_JVMTI_DIR");
        if (envDirectory != null && !envDirectory.isBlank()) {
            directories.add(Paths.get(envDirectory));
        }
        String envToolchainOut = System.getenv("STARSWORD_JVMTI_TOOLCHAIN_OUT");
        if (envToolchainOut != null && !envToolchainOut.isBlank()) {
            directories.add(Paths.get(envToolchainOut));
        }
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            directories.add(Paths.get(localAppData, "native-toolchain", "out", "starsword_jvmti"));
        }
        Path nativeRoot = workspaceRoot.resolve("native").resolve("starsword_jvmti");
        directories.add(nativeRoot.resolve("build"));
        directories.add(nativeRoot.resolve("build").resolve("Release"));
        directories.add(nativeRoot.resolve("build").resolve("lib"));
        directories.add(nativeRoot);
        directories.add(workspaceRoot.resolve("tools").resolve("jvmti-attach").resolve("lib"));
        for (Path directory : directories) {
            for (String name : names) {
                Path candidate = directory.resolve(name).toAbsolutePath().normalize();
                if (Files.isRegularFile(candidate) && sizeOf(candidate) > 0L) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static List<String> libraryFileNames() {
        List<String> names = new ArrayList<>();
        names.add(System.mapLibraryName("starsword_jvmti"));
        String operatingSystem = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String extension;
        if (operatingSystem.contains("win")) {
            extension = ".dll";
        } else if (operatingSystem.contains("mac") || operatingSystem.contains("darwin")) {
            extension = ".dylib";
        } else {
            extension = ".so";
        }
        String plain = "starsword_jvmti" + extension;
        if (!names.contains(plain)) {
            names.add(plain);
        }
        return names;
    }

    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return -1L;
        }
    }

    // ------------------------------------------------------------------
    // 子进程 / 目标进程管理
    // ------------------------------------------------------------------

    private static Process startTarget(String label, Map<String, String> environment, String... args)
            throws Exception {
        Path targetDir = baseDir.resolve("target-" + label);
        Files.createDirectories(targetDir);
        Path consoleFile = targetDir.resolve("target.console.log");
        List<String> command = new ArrayList<>();
        command.add(javaExecutable);
        command.add("-Dfile.encoding=UTF-8");
        command.add("-cp");
        command.add(classesDir.toString());
        command.add("AttachSelfTestTarget");
        for (String arg : args) {
            command.add(arg);
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(targetDir.toFile());
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.to(consoleFile.toFile()));
        builder.environment().putAll(environment);
        Process process = builder.start();
        TARGETS.add(process);
        if (!waitForFileContains(consoleFile, "TARGET READY", TARGET_READY_TIMEOUT_MS)) {
            stopTarget(process);
            throw new IllegalStateException("目标 JVM 未在 " + TARGET_READY_TIMEOUT_MS
                    + "ms 内就绪，看 " + consoleFile);
        }
        System.out.println("[TARGET] " + label + " pid=" + process.pid() + " dir=" + targetDir);
        return process;
    }

    private static void stopTarget(Process process) {
        if (process == null) {
            return;
        }
        TARGETS.remove(process);
        try {
            if (!process.isAlive()) {
                return;
            }
            process.destroy();
            if (!process.waitFor(TARGET_STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        } catch (Throwable t) {
            process.destroyForcibly();
        }
    }

    /** 停掉一个 CLI 子进程（用例失败/异常时兜底，避免留下常驻的 --supervise 进程）。 */
    private static void stopCli(CliHandle handle) {
        if (handle == null) {
            return;
        }
        try {
            if (!handle.process.isAlive()) {
                return;
            }
            handle.process.destroyForcibly();
            handle.process.waitFor(5, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
            // best effort
        }
    }

    /** 兜底：任何路径退出都要把还活着的目标进程杀干净，不能留残进程。 */
    private static void killTargets() {
        List<Process> remaining = new ArrayList<>(TARGETS);
        TARGETS.clear();
        for (Process process : remaining) {
            try {
                process.destroyForcibly();
            } catch (Throwable ignored) {
                // best effort
            }
        }
        for (Process process : remaining) {
            try {
                process.waitFor(5, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
                // best effort
            }
        }
    }

    private static CliHandle startCli(String label, Path logFile, String... args) throws IOException {
        Path consoleFile = logsDir.resolve(label + ".console.log");
        List<String> command = new ArrayList<>();
        command.add(javaExecutable);
        command.add("-Dfile.encoding=UTF-8");
        command.add("-cp");
        command.add(classesDir.toString());
        command.add("starsword.attach.StarSwordAttach");
        for (String arg : args) {
            command.add(arg);
        }
        if (logFile != null) {
            command.add("--log");
            command.add(logFile.toAbsolutePath().toString());
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(workspaceRoot.toFile());
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.to(consoleFile.toFile()));
        Process process = builder.start();
        return new CliHandle(process, consoleFile, logFile);
    }

    private static CliResult finishCli(CliHandle handle) throws Exception {
        boolean finished = handle.process.waitFor(CLI_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        if (!finished) {
            handle.process.destroyForcibly();
            handle.process.waitFor(5, TimeUnit.SECONDS);
        }
        int exitCode = finished ? handle.process.exitValue() : -999;
        String console = readTextIfExists(handle.consoleFile);
        String log = handle.logFile == null ? "" : readTextIfExists(handle.logFile);
        if (!finished) {
            console += "\n[SelfTest] CLI 超过 " + CLI_TIMEOUT_MS + "ms 未结束，已强杀";
        }
        return new CliResult(exitCode, console, log);
    }

    private static CliResult runCli(String label, Path logFile, String... args) throws Exception {
        return finishCli(startCli(label, logFile, args));
    }

    private static InProcessResult runInProcess(String label, Path logFile, String... args)
            throws Exception {
        List<String> fullArguments = new ArrayList<>();
        for (String arg : args) {
            fullArguments.add(arg);
        }
        if (logFile != null) {
            fullArguments.add("--log");
            fullArguments.add(logFile.toAbsolutePath().toString());
        }
        ByteArrayOutputStream capture = new ByteArrayOutputStream();
        PrintStream stream = new PrintStream(capture, true, StandardCharsets.UTF_8);
        int exitCode;
        try {
            exitCode = StarSwordAttach.run(fullArguments.toArray(new String[0]), stream, stream);
        } finally {
            stream.flush();
        }
        String console = capture.toString(StandardCharsets.UTF_8);
        String log = logFile == null ? "" : readTextIfExists(logFile);
        System.out.println("[INFO] 进程内运行 " + label + " exit=" + exitCode);
        return new InProcessResult(exitCode, console, log);
    }

    // ------------------------------------------------------------------
    // 断言与文件工具
    // ------------------------------------------------------------------

    private static void check(String name, boolean condition, String detail) {
        if (condition) {
            passed++;
            System.out.println("[PASS] " + name);
            return;
        }
        failed++;
        String suffix = detail == null || detail.isBlank() ? "" : " | " + abbreviate(detail);
        FAILURES.add(name + suffix);
        System.out.println("[FAIL] " + name + suffix);
    }

    private static void runTest(String name, TestBody body) {
        System.out.println();
        System.out.println("---- " + name + " ----");
        try {
            body.run();
        } catch (Throwable t) {
            failed++;
            FAILURES.add(name + " 异常终止: " + t);
            System.out.println("[FAIL] " + name + " 异常终止: " + t);
            t.printStackTrace(System.out);
        }
    }

    private static boolean waitForFileContains(Path file, String text, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (Files.isRegularFile(file) && readTextIfExists(file).contains(text)) {
                return true;
            }
            Thread.sleep(100L);
        }
        return false;
    }

    private static String readTextIfExists(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return "";
        }
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "<读取失败: " + e + ">";
        }
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 删不掉（被占用）也不致命：prepare 会继续用已有目录
                }
            }
        } catch (IOException ignored) {
            // 同上
        }
    }

    private static long findAbsentPid() {
        long candidate = 999_999L;
        for (int attempt = 0; attempt < 50; attempt++, candidate++) {
            if (ProcessHandle.of(candidate).isEmpty()) {
                return candidate;
            }
        }
        return candidate;
    }

    private static boolean containsPid(List<AttachApi.Candidate> candidates, long pid) {
        String wanted = String.valueOf(pid);
        for (AttachApi.Candidate candidate : candidates) {
            if (candidate.pid().equals(wanted)) {
                return true;
            }
        }
        return false;
    }

    private static String candidateSummary(List<AttachApi.Candidate> candidates) {
        StringBuilder builder = new StringBuilder("候选: ");
        for (AttachApi.Candidate candidate : candidates) {
            if (builder.length() > 0) {
                builder.append("; ");
            }
            builder.append(candidate);
        }
        return builder.toString();
    }

    private static String captureLoadFailure(String methodName, LoadAction action) {
        try {
            action.run();
            return "<未抛出异常>";
        } catch (AttachApi.AttachException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            System.out.println("[INFO] " + methodName + " 实际异常类型=" + Diag.type(cause)
                    + " 消息=" + Diag.message(cause));
            return Diag.type(cause);
        } catch (Throwable t) {
            Throwable cause = Diag.unwrap(t);
            System.out.println("[INFO] " + methodName + " 实际异常类型=" + Diag.type(cause)
                    + " 消息=" + Diag.message(cause));
            return Diag.type(cause);
        }
    }

    private static boolean isExpectedLoadFailure(String type) {
        if (type == null) {
            return false;
        }
        String lower = type.toLowerCase(Locale.ROOT);
        return lower.contains("ioexception")
                || lower.contains("unsupportedoperation")
                || lower.contains("attach");
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        String singleLine = text.replace("\r", " ");
        return singleLine.length() <= 1500 ? singleLine : singleLine.substring(0, 1500) + "...";
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    // ------------------------------------------------------------------
    // 内部数据结构
    // ------------------------------------------------------------------

    @FunctionalInterface
    private interface TestBody {
        void run() throws Exception;
    }

    @FunctionalInterface
    private interface LoadAction {
        void run() throws AttachApi.AttachException;
    }

    private static final class CliHandle {
        private final Process process;
        private final Path consoleFile;
        private final Path logFile;

        private CliHandle(Process process, Path consoleFile, Path logFile) {
            this.process = process;
            this.consoleFile = consoleFile;
            this.logFile = logFile;
        }
    }

    private static final class CliResult {
        private final int exitCode;
        private final String consoleText;
        private final String logText;

        private CliResult(int exitCode, String consoleText, String logText) {
            this.exitCode = exitCode;
            this.consoleText = consoleText;
            this.logText = logText;
        }

        private String text() {
            return consoleText + "\n" + logText;
        }
    }

    private static final class InProcessResult {
        private final int exitCode;
        private final String consoleText;
        private final String logText;

        private InProcessResult(int exitCode, String consoleText, String logText) {
            this.exitCode = exitCode;
            this.consoleText = consoleText;
            this.logText = logText;
        }

        private String text() {
            return consoleText + "\n" + logText;
        }
    }

    /** --wait-target 主场景的观测结果（时间都是相对本工具 JVM 启动的毫秒数）。 */
    private static final class LateTargetScenario {
        private int exitCode = -1;
        private long foundAtMs = -1L;
        private long attachAtMs = -1L;
        private long attachDeltaMs = -1L;
        private long targetPid = -1L;
        private boolean polledBeforeTarget;
        private String logText = "";

        /** 是否退出码 0 且 found→attach 确实 < 2000ms。 */
        private boolean activatedWithin2s() {
            return exitCode == 0 && foundAtMs >= 0L && attachDeltaMs >= 0L && attachDeltaMs < 2000L;
        }

        private boolean instantEnough() {
            return activatedWithin2s();
        }
    }
}
