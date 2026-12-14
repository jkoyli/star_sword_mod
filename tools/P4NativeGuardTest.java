import cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport;
import cn.autoforged.star_sword_mod_1785589476.guard.InjectGuard;
import cn.autoforged.star_sword_mod_1785589476.guard.InstrumentationFallback;
import cn.autoforged.star_sword_mod_1785589476.guard.LibGuard;
import cn.autoforged.star_sword_mod_1785589476.guard.RenderGuard;
import cn.autoforged.star_sword_mod_1785589476.guard.ThreadGuard;
import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * P4 原生拦截面（Java 决策层）纯 JDK 验收：不加载 Minecraft/Forge、不触碰 native。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/p4-native-test ^
 *   -cp "build/classes/java/main;build/tools-test" ^
 *   -sourcepath src/main/java tools/P4NativeGuardTest.java
 * java -cp "build/p4-native-test;build/classes/java/main;build/tools-test" P4NativeGuardTest
 * </pre>
 *
 * <p>覆盖：12 个注入入口与 10 条注入 API 清单；调用方 E1–E7 豁免；report/deny；
 * unknown fail-open；自 DLL/自线程豁免；render 只恢复绝不清屏；B2 归属验证；
 * B3 200ms 只重装自己；全链路计数；以及 {@code Thread.stop} / 清屏源码扫描。
 */
public final class P4NativeGuardTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        injectGuard();
        libGuard();
        threadGuard();
        renderGuard();
        instrumentationFallback();
        policyWiring();

        System.out.println();
        if (failures > 0) {
            System.out.println("P4 NATIVE GUARD TEST FAILED (" + checks + " checks, "
                    + failures + " failed)");
            System.exit(1);
        }
        System.out.println("P4 NATIVE GUARD TEST OK (" + checks + " checks)");
    }

    // ==================================================================
    // 1) InjectGuard
    // ==================================================================

    private static void injectGuard() throws Exception {
        section("InjectGuard");
        InjectGuard.resetForTest();
        SelfExempt.resetForTest();

        check("注入 API 清单 = 10 条", InjectGuard.INJECTION_APIS.size() == 10);
        check("受管入口 = 12（10 API + Agent_OnAttach + GetEnv）",
                InjectGuard.ENTRY_POINTS.size() == 12
                        && InjectGuard.ENTRY_POINT_COUNT == 12);
        check("10 条注入 API 名称全部在册",
                hasPoint(InjectGuard.Point.QUEUE_USER_APC)
                        && hasPoint(InjectGuard.Point.NT_QUEUE_APC_THREAD)
                        && hasPoint(InjectGuard.Point.SET_THREAD_CONTEXT)
                        && hasPoint(InjectGuard.Point.NT_WRITE_VIRTUAL_MEMORY)
                        && hasPoint(InjectGuard.Point.NT_PROTECT_VIRTUAL_MEMORY)
                        && hasPoint(InjectGuard.Point.NT_MAP_VIEW_OF_SECTION)
                        && hasPoint(InjectGuard.Point.RTL_CREATE_USER_THREAD)
                        && hasPoint(InjectGuard.Point.NT_CREATE_THREAD)
                        && hasPoint(InjectGuard.Point.CREATE_REMOTE_THREAD)
                        && hasPoint(InjectGuard.Point.SET_WIN_EVENT_HOOK));
        check("agent 注入两个入口在册",
                hasPoint(InjectGuard.Point.AGENT_ON_ATTACH)
                        && hasPoint(InjectGuard.Point.GET_ENV));
        check("入口符号与文档一致（ntdll/instrument.dll/jvm）",
                InjectGuard.Point.NT_PROTECT_VIRTUAL_MEMORY.symbol()
                        .equals("ntdll!NtProtectVirtualMemory")
                        && InjectGuard.Point.AGENT_ON_ATTACH.symbol()
                        .equals("instrument.dll!Agent_OnAttach")
                        && InjectGuard.Point.GET_ENV.symbol().equals("jvm!GetEnv"));
        check("point id 唯一", uniquePointIds());

        // StackWalker：直接调用方识别（跳过 guard 自己的决策帧）。
        InjectGuard.Caller stackCaller = callerFromStackProbe();
        check("StackWalker 取到直接调用方类名",
                stackCaller.kind() == InjectGuard.Kind.JAVA_CLASS
                        && "P4NativeGuardTest".equals(stackCaller.name()));
        check("StackWalker 调用方不是 unknown",
                InjectGuard.classify(stackCaller) != InjectGuard.Verdict.UNKNOWN);

        // E3：我方 Java 类。
        InjectGuard.Decision selfClass = InjectGuard.evaluate(
                InjectGuard.Caller.javaClass(
                        "cn.autoforged.star_sword_mod_1785589476.helper.ModLog", null),
                InjectGuard.Point.CREATE_REMOTE_THREAD, GuardSupport.Mode.ENFORCE);
        check("E3 我方类在 deny 档也放行",
                selfClass.allowed() && selfClass.verdict() == InjectGuard.Verdict.SELF);
        check("E3 计入 exempt", InjectGuard.counters().get("exempt") >= 1);

        // E1/E2/E5：我方 DLL 路径。
        Path temp = Files.createTempDirectory("p4-inject-");
        Path selfDll = temp.resolve("starsword_jvmti_p4.dll");
        Files.writeString(selfDll, "self", StandardCharsets.UTF_8);
        InjectGuard.Decision selfModule = InjectGuard.evaluate(
                InjectGuard.Caller.nativeModule(selfDll.getFileName().toString(),
                        selfDll.toString()),
                InjectGuard.Point.NT_WRITE_VIRTUAL_MEMORY, GuardSupport.Mode.ENFORCE);
        check("E5 我方 DLL 在 deny 档也放行",
                selfModule.allowed() && selfModule.verdict() == InjectGuard.Verdict.SELF);

        // E6：平台模块（java.home 子树）。
        Path jvm = Path.of(System.getProperty("java.home"), "bin", "server", "jvm.dll");
        InjectGuard.Decision platformModule = InjectGuard.evaluate(
                InjectGuard.Caller.nativeModule("jvm.dll", jvm.toString()),
                InjectGuard.Point.GET_ENV, GuardSupport.Mode.ENFORCE);
        check("E6 平台模块放行",
                platformModule.allowed()
                        && platformModule.verdict() == InjectGuard.Verdict.PLATFORM);
        InjectGuard.Decision platformClass = InjectGuard.evaluate(
                InjectGuard.Caller.javaClass("java.lang.Thread", null),
                InjectGuard.Point.AGENT_ON_ATTACH, GuardSupport.Mode.ENFORCE);
        check("E6 平台 Java 类放行",
                platformClass.allowed()
                        && platformClass.verdict() == InjectGuard.Verdict.PLATFORM);

        // 外来 mods/ jar：report 放行、deny 拒绝。
        Path modsJar = temp.resolve("mods").resolve("evil-agent.jar");
        Files.createDirectories(modsJar.getParent());
        Files.writeString(modsJar, "evil", StandardCharsets.UTF_8);
        InjectGuard.Caller foreign = InjectGuard.Caller.javaClass("evil.Agent", modsJar.toString());
        InjectGuard.Decision report = InjectGuard.evaluate(
                foreign, InjectGuard.Point.CREATE_REMOTE_THREAD, GuardSupport.Mode.REPORT);
        check("report 档：外来模块只记录、放行",
                report.allowed() && report.verdict() == InjectGuard.Verdict.REPORT);
        check("report 计数 +1", InjectGuard.counters().get("report") >= 1);
        InjectGuard.Decision deny = InjectGuard.evaluate(
                foreign, InjectGuard.Point.CREATE_REMOTE_THREAD, GuardSupport.Mode.ENFORCE);
        check("deny 档：外来模块拒绝",
                !deny.allowed() && deny.verdict() == InjectGuard.Verdict.DENY
                        && deny.enforceable());
        check("deny 计数 +1", InjectGuard.counters().get("deny") >= 1);
        check("deny 按入口计数", InjectGuard.counters().get("deny.create_remote_thread") >= 1);

        // unknown：fail-open。
        InjectGuard.Decision unknown = InjectGuard.evaluate(
                InjectGuard.Caller.unknown(), InjectGuard.Point.NT_CREATE_THREAD,
                GuardSupport.Mode.ENFORCE);
        check("unknown 调用方 fail-open（deny 档也放行）",
                unknown.allowed() && unknown.verdict() == InjectGuard.Verdict.UNKNOWN);
        check("unknown 计数 injectguard.unknown",
                InjectGuard.counters().get("unknown") >= 1);

        // E7：不在 mods/ 的外来 Java 类不进入准入。
        Path toolJar = temp.resolve("libraries").resolve("tool.jar");
        Files.createDirectories(toolJar.getParent());
        Files.writeString(toolJar, "tool", StandardCharsets.UTF_8);
        InjectGuard.Decision outOfScope = InjectGuard.evaluate(
                InjectGuard.Caller.javaClass("com.tool.Agent", toolJar.toString()),
                InjectGuard.Point.NT_MAP_VIEW_OF_SECTION, GuardSupport.Mode.ENFORCE);
        check("E7 准入只对 mods/ 生效：libraries 外来类放行",
                outOfScope.allowed()
                        && outOfScope.verdict() == InjectGuard.Verdict.OUT_OF_SCOPE);
        check("E7 outofscope 计数", InjectGuard.counters().get("outofscope") >= 1);

        // 外来原生 DLL（非平台、非我方）进入 deny。
        Path evilDll = temp.resolve("injector.dll");
        Files.writeString(evilDll, "injector", StandardCharsets.UTF_8);
        InjectGuard.Decision foreignNative = InjectGuard.evaluate(
                InjectGuard.Caller.nativeModule("injector.dll", evilDll.toString()),
                InjectGuard.Point.NT_PROTECT_VIRTUAL_MEMORY, GuardSupport.Mode.ENFORCE);
        check("外来原生模块在 deny 档被拒绝",
                !foreignNative.allowed()
                        && foreignNative.verdict() == InjectGuard.Verdict.DENY);

        // E4：我方线程永远豁免（即使调用方是外来模块）。
        SelfExempt.registerSelfThread(Thread.currentThread());
        InjectGuard.Decision selfThread = InjectGuard.evaluate(
                foreign, InjectGuard.Point.CREATE_REMOTE_THREAD, GuardSupport.Mode.ENFORCE);
        check("E4 我方线程豁免优先于外来调用方",
                selfThread.allowed()
                        && "E4-self-thread".equals(selfThread.reason()));
        check("E4 线程豁免计数", InjectGuard.counters().get("exempt-thread") >= 1);
        SelfExempt.resetForTest();

        // 未来 native 桥入口：字符串 API，unknown point fail-open。
        InjectGuard.Decision nativeDecision = InjectGuard.decideNative(
                "create_remote_thread", "injector.dll", evilDll.toString());
        check("native 桥入口能用 point id 命中",
                nativeDecision.point() == InjectGuard.Point.CREATE_REMOTE_THREAD);
        InjectGuard.Decision nativeUnknown = InjectGuard.decideNative(
                "not_a_point", "whatever.dll", null);
        check("native 桥未知 point fail-open",
                nativeUnknown.allowed()
                        && nativeUnknown.verdict() == InjectGuard.Verdict.UNKNOWN);

        String status = InjectGuard.status();
        check("状态明确 native 未安装", status.contains("native=not-installed"));
        check("状态是 decisionOnly", status.contains("decisionOnly=true"));
        check("状态含 12 个入口", status.contains("points=12"));
        check("状态含 deny/unknown 计数",
                status.contains("deny=") && status.contains("unknown="));
    }

    // ==================================================================
    // 2) LibGuard
    // ==================================================================

    private static void libGuard() throws Exception {
        section("LibGuard");
        LibGuard.resetForTest();
        Path temp = Files.createTempDirectory("p4-lib-");
        Path evil = temp.resolve("evil.dll");
        Files.writeString(evil, "evil-payload", StandardCharsets.UTF_8);
        String evilSha = sha256(evil);
        Path selfDll = temp.resolve("starsword_jvmti_guard.dll");
        Files.writeString(selfDll, "evil-payload", StandardCharsets.UTF_8);
        Path sub = temp.resolve("blocked-subtree");
        Files.createDirectories(sub);
        Path subDll = sub.resolve("bad.dll");
        Files.writeString(subDll, "subtree-payload", StandardCharsets.UTF_8);
        Path clean = temp.resolve("clean.dll");
        Files.writeString(clean, "clean-payload", StandardCharsets.UTF_8);

        Path blacklist = temp.resolve("libguard-blacklist.txt");
        Files.writeString(blacklist,
                "# P4 test blacklist\n"
                        + "sha256=" + evilSha + "\n"
                        + "subtree=" + sub + "\n"
                        + "this-is-a-bad-line\n",
                StandardCharsets.UTF_8);

        String oldFile = System.getProperty(LibGuard.PROP_FILE);
        String oldHashes = System.getProperty(LibGuard.PROP_HASHES);
        String oldSubtrees = System.getProperty(LibGuard.PROP_SUBTREES);
        try {
            System.setProperty(LibGuard.PROP_FILE, blacklist.toString());
            LibGuard.resetForTest();

            check("黑名单哈希被加载", LibGuard.hashes().contains(evilSha));
            check("黑名单子树被加载", LibGuard.subtrees().size() == 1);

            LibGuard.Decision deny = LibGuard.check(evil, GuardSupport.Mode.ENFORCE);
            check("deny 档：命中哈希拒绝",
                    !deny.allowed() && deny.verdict() == LibGuard.Verdict.DENY);
            check("deny 原因为 hash", deny.reason().contains("hash"));
            check("deny 计数 +1", LibGuard.counters().get("deny") >= 1);

            LibGuard.Decision report = LibGuard.check(evil, GuardSupport.Mode.REPORT);
            check("report 档：命中哈希只记录、放行",
                    report.allowed() && report.verdict() == LibGuard.Verdict.REPORT);
            check("report 计数 +1", LibGuard.counters().get("report") >= 1);

            LibGuard.Decision self = LibGuard.check(selfDll, GuardSupport.Mode.ENFORCE);
            check("我方 DLL 白名单：即使哈希被列黑也放行",
                    self.allowed() && self.verdict() == LibGuard.Verdict.SELF);
            check("self 计数 +1", LibGuard.counters().get("self") >= 1);

            LibGuard.Decision subtree = LibGuard.check(subDll, GuardSupport.Mode.ENFORCE);
            check("路径子树命中拒绝",
                    !subtree.allowed() && subtree.verdict() == LibGuard.Verdict.DENY
                            && subtree.reason().contains("subtree"));

            LibGuard.Decision allowed = LibGuard.check(clean, GuardSupport.Mode.ENFORCE);
            check("未列名单的 DLL 放行",
                    allowed.allowed() && allowed.verdict() == LibGuard.Verdict.ALLOW);

            LibGuard.Decision nullPath = LibGuard.check((Path) null, GuardSupport.Mode.ENFORCE);
            check("空路径 fail-open",
                    nullPath.allowed() && nullPath.verdict() == LibGuard.Verdict.UNKNOWN);

            // 系统属性哈希源（不依赖文件）。
            System.setProperty(LibGuard.PROP_FILE, temp.resolve("missing.txt").toString());
            System.setProperty(LibGuard.PROP_HASHES, evilSha);
            LibGuard.resetForTest();
            LibGuard.Decision propertyDeny = LibGuard.check(evil, GuardSupport.Mode.ENFORCE);
            check("系统属性哈希也能命中（无文件）",
                    !propertyDeny.allowed());

            // 配置缺失 = 空表 = 全放行（fail-open）。
            System.clearProperty(LibGuard.PROP_HASHES);
            System.setProperty(LibGuard.PROP_FILE, temp.resolve("missing.txt").toString());
            LibGuard.resetForTest();
            LibGuard.Decision noConfig = LibGuard.check(evil, GuardSupport.Mode.ENFORCE);
            check("配置缺失时默认不拦（fail-open）",
                    noConfig.allowed() && noConfig.verdict() == LibGuard.Verdict.ALLOW);

            String status = LibGuard.status();
            check("状态含 native=not-installed",
                    status.contains("native=not-installed"));
            check("状态含 hashes/subtrees/deny",
                    status.contains("hashes=") && status.contains("subtrees=")
                            && status.contains("deny="));
        } finally {
            restoreProperty(LibGuard.PROP_FILE, oldFile);
            restoreProperty(LibGuard.PROP_HASHES, oldHashes);
            restoreProperty(LibGuard.PROP_SUBTREES, oldSubtrees);
            LibGuard.resetForTest();
        }
    }

    // ==================================================================
    // 3) ThreadGuard
    // ==================================================================

    private static void threadGuard() throws Exception {
        section("ThreadGuard");
        ThreadGuard.resetForTest();
        SelfExempt.resetForTest();

        RecordingCleanup selfCleanup = new RecordingCleanup();
        Thread selfThread = new Thread(() -> { }, "star-sword-p4-test");
        ThreadGuard.Decision self = ThreadGuard.evaluate(
                selfThread, GuardSupport.Mode.ENFORCE, selfCleanup);
        check("E4 线程名前缀豁免：不动作",
                !self.acted() && selfCleanup.interrupts == 0 && selfCleanup.hollows == 0);
        check("E4 豁免计数", ThreadGuard.counters().get("exempt-self") >= 1);

        Thread registered = new Thread(() -> { }, "foreign-but-registered");
        SelfExempt.registerSelfThread(registered);
        ThreadGuard.Decision registeredDecision = ThreadGuard.evaluate(
                registered, GuardSupport.Mode.ENFORCE, new RecordingCleanup());
        check("E4 登记对象豁免（不靠线程名）",
                !registeredDecision.acted()
                        && "exempt-self".equals(registeredDecision.verdict()));
        SelfExempt.resetForTest();

        Thread reportTarget = new Thread(() -> { }, "evil-report-thread");
        ThreadGuard.Decision report = ThreadGuard.evaluate(
                reportTarget, GuardSupport.Mode.REPORT, new RecordingCleanup());
        check("report 档只记录、不 interrupt",
                !report.acted() && !reportTarget.isInterrupted()
                        && "report".equals(report.verdict()));
        check("report 计数 +1", ThreadGuard.counters().get("report") >= 1);

        Thread offTarget = new Thread(() -> { }, "evil-off-thread");
        ThreadGuard.Decision off = ThreadGuard.evaluate(
                offTarget, GuardSupport.Mode.OFF, new RecordingCleanup());
        check("off 档不动作", !off.acted() && !offTarget.isInterrupted());

        Thread defaultTarget = new Thread(() -> { }, "evil-default-thread");
        ThreadGuard.Decision enforced = ThreadGuard.evaluate(
                defaultTarget, GuardSupport.Mode.ENFORCE);
        check("interrupt 档：默认动作真的中断目标",
                enforced.acted() && defaultTarget.isInterrupted());
        check("interrupt 计数 +1", ThreadGuard.counters().get("interrupt") >= 1);

        RecordingCleanup injected = new RecordingCleanup();
        Thread hollowTarget = new Thread(() -> { }, "evil-hollow-thread");
        ThreadGuard.Decision hollowed = ThreadGuard.evaluate(
                hollowTarget, GuardSupport.Mode.ENFORCE, injected);
        check("可注入 hollow 动作被调用一次",
                hollowed.acted() && injected.interrupts == 1 && injected.hollows == 1);

        ThreadGuard.Decision nullTarget = ThreadGuard.evaluate(
                (Thread) null, GuardSupport.Mode.ENFORCE, new RecordingCleanup());
        check("空 target fail-open 不抛",
                !nullTarget.acted() && "skip-null".equals(nullTarget.verdict()));

        ThreadGuard.Decision current = ThreadGuard.evaluate(
                Thread.currentThread(), GuardSupport.Mode.ENFORCE);
        check("绝不 interrupt 清理线程自己",
                !current.acted() && "skip-current".equals(current.verdict()));

        String source = readSource(
                "src/main/java/cn/autoforged/star_sword_mod_1785589476/guard/ThreadGuard.java");
        boolean noStop = source == null || !STOP_CALL.matcher(source).find();
        check("源码扫描：没有任何 Thread.stop 调用", noStop);
        check("状态声明 threadStop=never",
                ThreadGuard.status().contains("threadStop=never"));
        check("状态含 interrupt/hollow 计数",
                ThreadGuard.status().contains("interrupt=")
                        && ThreadGuard.status().contains("hollow="));
    }

    // ==================================================================
    // 4) RenderGuard
    // ==================================================================

    private static void renderGuard() throws Exception {
        section("RenderGuard");
        RenderGuard.resetForTest();

        Runnable original = () -> { };
        Runnable overlay = () -> { };
        RenderGuard.HookSlot slot = new RenderGuard.HookSlot("SwapBuffers", original);
        check("新槽默认 clean", !slot.hooked());
        check("换入口后 hooked", slot.swap(overlay) && slot.hooked()
                && slot.current() == overlay);
        check("swap(null) 被拒绝（不会把入口置空）",
                !slot.swap(null) && slot.current() == overlay);

        RenderGuard.Decision report = RenderGuard.evaluate(
                slot, GuardSupport.Mode.REPORT);
        check("report 档只记录、不恢复",
                report.verdict() == RenderGuard.Verdict.REPORT
                        && !report.restored() && slot.current() == overlay);
        check("report 计数 +1", RenderGuard.counters().get("report") >= 1);

        RenderGuard.Decision enforce = RenderGuard.evaluate(
                slot, GuardSupport.Mode.ENFORCE);
        check("enforce 档恢复原入口",
                enforce.restored() && slot.current() == original);
        check("restored 计数 +1", RenderGuard.counters().get("restored") >= 1);

        RenderGuard.Decision clean = RenderGuard.evaluate(
                slot, GuardSupport.Mode.ENFORCE);
        check("恢复后再次判定为 CLEAN",
                clean.verdict() == RenderGuard.Verdict.CLEAN);

        RenderGuard.HookSlot other = new RenderGuard.HookSlot("wglSwapBuffers", original);
        other.swap(overlay);
        RenderGuard.register(slot);
        RenderGuard.register(other);
        check("overlay 检测只报被换的入口",
                RenderGuard.detectOverlays().size() == 1
                        && RenderGuard.detectOverlays().contains("wglSwapBuffers"));
        check("evaluateAll 只返回非 CLEAN",
                RenderGuard.evaluateAll(GuardSupport.Mode.REPORT).size() == 1);

        check("没有任何 clear* 公开方法",
                noClearMethod(RenderGuard.class) && noClearMethod(RenderGuard.HookSlot.class));
        String source = readSource(
                "src/main/java/cn/autoforged/star_sword_mod_1785589476/guard/RenderGuard.java");
        boolean noClearCall = source == null
                || (!CLEAR_CALL.matcher(source).find() && !SWAP_CALL.matcher(source).find());
        check("源码扫描：没有 glClear/clearScreen/SwapBuffers 调用", noClearCall);
        check("状态声明 screenClear=never",
                RenderGuard.status().contains("screenClear=never"));

        RenderGuard.Decision empty = RenderGuard.evaluate(null, GuardSupport.Mode.ENFORCE);
        check("空槽 fail-open",
                empty.verdict() == RenderGuard.Verdict.FAIL_OPEN);
        check("状态含 registered/hooked", RenderGuard.status().contains("registered=")
                && RenderGuard.status().contains("hooked="));
    }

    // ==================================================================
    // 5) InstrumentationFallback
    // ==================================================================

    private static void instrumentationFallback() throws Exception {
        section("InstrumentationFallback");
        InstrumentationFallback.resetForTest();
        Path temp = Files.createTempDirectory("p4-fallback-");
        Path selfDll = temp.resolve("starsword_jvmti_b2.dll");
        Files.writeString(selfDll, "self", StandardCharsets.UTF_8);
        Path foreignDll = temp.resolve("foreign-handle.dll");
        Files.writeString(foreignDll, "foreign", StandardCharsets.UTF_8);

        check("我方 DLL 归属验证通过",
                InstrumentationFallback.ownershipVerified(selfDll.toString()));
        check("外来 DLL 归属验证失败",
                !InstrumentationFallback.ownershipVerified(foreignDll.toString()));
        check("我方 Java 类归属验证通过",
                InstrumentationFallback.ownershipVerified(
                        "cn.autoforged.star_sword_mod_1785589476.helper.ModLog"));
        check("外来 Java 类归属验证失败",
                !InstrumentationFallback.ownershipVerified("evil.Agent"));

        InstrumentationFallback.HandleCandidate selfCandidate =
                new InstrumentationFallback.HandleCandidate(
                        "InstrumentationImpl", selfDll.toString(), null, "heap-scan");
        InstrumentationFallback.Audit report = InstrumentationFallback.auditB2(
                selfCandidate, InstrumentationFallback.Mode.REPORT);
        check("B2 report：只报告、不生成恢复计划",
                report.verdict() == InstrumentationFallback.Verdict.REPORT
                        && report.reportOnly() && !report.recoveryPlanned());
        check("B2 report 计数 +1",
                InstrumentationFallback.counters().get("b2.report") >= 1);

        InstrumentationFallback.Audit planned = InstrumentationFallback.auditB2(
                selfCandidate, InstrumentationFallback.Mode.ENFORCE);
        check("B2 enforce + 我方归属：只生成计划（未执行）",
                planned.verdict() == InstrumentationFallback.Verdict.RECOVER_PLANNED
                        && planned.recoveryPlanned() && planned.ownershipVerified());
        check("B2 recover-planned 计数 +1",
                InstrumentationFallback.counters().get("b2.recover-planned") >= 1);

        InstrumentationFallback.Audit refused = InstrumentationFallback.auditB2(
                new InstrumentationFallback.HandleCandidate(
                        "InstrumentationImpl", foreignDll.toString(), null, "heap-scan"),
                InstrumentationFallback.Mode.ENFORCE);
        check("B2 enforce + 归属不明：拒绝恢复（不误动）",
                refused.verdict() == InstrumentationFallback.Verdict.REFUSED
                        && !refused.recoveryPlanned() && refused.reportOnly());
        check("B2 refused 计数 +1",
                InstrumentationFallback.counters().get("b2.refused") >= 1);

        InstrumentationFallback.Audit unknown = InstrumentationFallback.auditB2(
                null, InstrumentationFallback.Mode.ENFORCE);
        check("B2 空候选 fail-open（只报告）",
                unknown.verdict() == InstrumentationFallback.Verdict.UNKNOWN
                        && !unknown.recoveryPlanned());

        List<InstrumentationFallback.Target> targets = new ArrayList<>();
        targets.add(new InstrumentationFallback.Target("attachguard-hook", true));
        targets.add(new InstrumentationFallback.Target("jvmtilock", true));
        targets.add(new InstrumentationFallback.Target("echoes-hook", false));

        InstrumentationFallback.Plan early = InstrumentationFallback.planB3(
                1_000L, 900L, targets, true);
        check("B3 200ms 周期内不重断言",
                !early.due() && "not-due".equals(early.reason())
                        && early.nextDueMillis() == 1_100L);
        check("B3 只列出我方目标",
                early.reassert().size() == 2
                        && early.reassert().contains("attachguard-hook")
                        && !early.reassert().contains("echoes-hook"));
        check("B3 外来目标被跳过并记录",
                early.skippedForeign().size() == 1
                        && early.skippedForeign().contains("echoes-hook")
                        && InstrumentationFallback.counters().get("b3.foreign-skipped") >= 1);

        InstrumentationFallback.Plan due = InstrumentationFallback.planB3(
                1_000L, 700L, targets, true);
        check("B3 满 200ms 到期", due.due() && "due".equals(due.reason()));

        InstrumentationFallback.Plan first = InstrumentationFallback.planB3(
                1_000L, -1L, targets, true);
        check("B3 首次执行立即到期", first.due()
                && first.nextDueMillis() == 1_200L);

        InstrumentationFallback.Plan backwards = InstrumentationFallback.planB3(
                100L, 500L, targets, true);
        check("B3 时钟回拨也到期（不永久停摆）", backwards.due());

        InstrumentationFallback.Plan daemonOff = InstrumentationFallback.planB3(
                1_000L, 700L, targets, false);
        check("B3 daemon=off 不生成计划",
                !daemonOff.due() && "daemon-off".equals(daemonOff.reason())
                        && daemonOff.reassert().isEmpty());

        check("B3 默认 daemon 开关为 on（策略默认）",
                InstrumentationFallback.daemonEnabled());
        String status = InstrumentationFallback.status();
        check("状态声明只出计划、未执行",
                status.contains("executed=0") && status.contains("planOnly=true"));
        check("状态含 200ms 周期", status.contains("periodMs=200"));
    }

    // ==================================================================
    // 6) 与 PolicyCatalog 的接线
    // ==================================================================

    private static void policyWiring() {
        section("Policy wiring");
        check("injectguard 默认 report",
                "report".equals(PolicyCatalog.get("injectguard").defaultValue()));
        check("libguard 默认 report",
                "report".equals(PolicyCatalog.get("libguard").defaultValue()));
        check("threadguard 默认 off",
                "off".equals(PolicyCatalog.get("threadguard").defaultValue()));
        check("renderguard 默认 report",
                "report".equals(PolicyCatalog.get("renderguard").defaultValue()));
        check("daemon 默认 on",
                "on".equals(PolicyCatalog.get("daemon").defaultValue()));
        check("injectguard 支持 report/deny",
                PolicyCatalog.get("injectguard").values().containsAll(List.of("report", "deny")));
        check("libguard 支持 report/deny",
                PolicyCatalog.get("libguard").values().containsAll(List.of("report", "deny")));
        check("threadguard 支持 off/report/interrupt",
                PolicyCatalog.get("threadguard").values()
                        .containsAll(List.of("off", "report", "interrupt")));
        check("renderguard 支持 report/enforce",
                PolicyCatalog.get("renderguard").values()
                        .containsAll(List.of("report", "enforce")));
        check("GuardSupport 档位别名解析",
                GuardSupport.parseMode("deny", GuardSupport.Mode.OFF) == GuardSupport.Mode.ENFORCE
                        && GuardSupport.parseMode("interrupt", GuardSupport.Mode.OFF)
                        == GuardSupport.Mode.ENFORCE
                        && GuardSupport.parseMode("enforce", GuardSupport.Mode.OFF)
                        == GuardSupport.Mode.ENFORCE
                        && GuardSupport.parseMode("report", GuardSupport.Mode.OFF)
                        == GuardSupport.Mode.REPORT
                        && GuardSupport.parseMode("unknown", GuardSupport.Mode.OFF)
                        == GuardSupport.Mode.OFF);
    }

    // ==================================================================
    // 工具
    // ==================================================================

    private static final Pattern STOP_CALL =
            Pattern.compile("\\bThread\\s*\\.\\s*stop\\s*\\(|\\.\\s*stop\\s*\\(\\s*\\)");
    private static final Pattern CLEAR_CALL =
            Pattern.compile("\\b(glClear|glClearColor|clearScreen|ClearScreen)\\s*\\(");
    private static final Pattern SWAP_CALL =
            Pattern.compile("\\b(SwapBuffers|wglSwapBuffers)\\s*\\(");

    private static boolean hasPoint(InjectGuard.Point point) {
        return InjectGuard.ENTRY_POINTS.contains(point);
    }

    /** 单独一层，确保 StackWalker 看到的“直接调用方”是测试类而不是 guard 自己。 */
    private static InjectGuard.Caller callerFromStackProbe() {
        return InjectGuard.callerFromStack();
    }

    private static boolean uniquePointIds() {
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (InjectGuard.Point point : InjectGuard.Point.values()) {
            if (!ids.add(point.id())) {
                return false;
            }
        }
        return true;
    }

    private static boolean noClearMethod(Class<?> type) {
        for (java.lang.reflect.Method method : type.getMethods()) {
            if (method.getName().toLowerCase(Locale.ROOT).contains("clear")) {
                return false;
            }
        }
        return true;
    }

    private static String readSource(String relative) {
        try {
            Path source = Path.of(relative);
            return Files.isRegularFile(source)
                    ? Files.readString(source, StandardCharsets.UTF_8) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] bytes = Files.readAllBytes(file);
        StringBuilder out = new StringBuilder(64);
        for (byte value : digest.digest(bytes)) {
            out.append(Character.forDigit((value >> 4) & 0xF, 16));
            out.append(Character.forDigit(value & 0xF, 16));
        }
        return out.toString();
    }

    private static void restoreProperty(String key, String oldValue) {
        if (oldValue == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, oldValue);
        }
    }

    private static void section(String title) {
        System.out.println();
        System.out.println("== " + title + " ==");
    }

    private static void check(String label, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("  [PASS] " + label);
        } else {
            failures++;
            System.out.println("  [FAIL] " + label);
        }
    }

    /** 记录型清理动作：只计数，不真的动目标（除测试自己的 interrupt）。 */
    private static final class RecordingCleanup implements ThreadGuard.Cleanup {
        int interrupts;
        int hollows;

        @Override
        public void interrupt(Thread target) {
            interrupts++;
            target.interrupt();
        }

        @Override
        public void hollow(Thread target) {
            hollows++;
        }
    }
}
