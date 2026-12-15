import cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport;
import cn.autoforged.star_sword_mod_1785589476.guard.InjectGuard;

import java.util.ArrayList;
import java.util.List;

/**
 * 批次 4-2：InjectGuard 路径规范化与 E7 out-of-scope 收紧的纯 JDK 离线验收。
 *
 * <p>不加载 Minecraft/Forge、不依赖 native。编译运行（测试类在默认包）：
 *
 * <pre>
 * javac -encoding UTF-8 -d build\batch4-path-test ^
 *   -cp "build\classes\java\main;build\tools-test" ^
 *   -sourcepath src\main\java tools\Batch4InjectGuardPathTest.java
 * java -cp "build\batch4-path-test;build\classes\java\main" Batch4InjectGuardPathTest
 * </pre>
 *
 * <p>覆盖：长路径前缀（含 UNC）、大小写、混合分隔符、成对引号、file URL、%20/坏百分号、
 * 结尾点/空格、.dll/.exe、乱码/不可解析路径、mods 路径段识别、out-of-scope 与
 * report/deny 的区分、事件与 reason 的可定位字段、状态追加字段与计数细分。
 */
public final class Batch4InjectGuardPathTest {

    private static final String GARBLED = "\u951F\u65A4\u62F7";

    private static int checks;
    private static int failures;

    private Batch4InjectGuardPathTest() {
    }

    public static void main(String[] args) {
        normalization();
        reliability();
        modsSegments();
        extensionAndNative();
        classifyOutOfScopeVsReport();
        decisionsAndEvents();
        countersAndStatus();

        System.out.println();
        if (failures > 0) {
            System.out.println("BATCH4 INJECTGUARD PATH TEST FAILED (" + checks + " checks, "
                    + failures + " failed)");
            System.exit(1);
        }
        System.out.println("BATCH4 INJECTGUARD PATH TEST OK (" + checks + " checks)");
    }

    // ==================================================================
    // 1) normalizeModulePath
    // ==================================================================

    private static void normalization() {
        section("normalizeModulePath");
        check("Windows 长路径前缀 \\\\?\\",
                "c:/mods/foo.jar".equals(
                        GuardSupport.normalizeModulePath("\\\\?\\C:\\Mods\\Foo.JAR")));
        check("Windows 长路径 UNC 前缀 \\\\?\\UNC\\",
                "//server/share/mods/foo.jar".equals(GuardSupport.normalizeModulePath(
                        "\\\\?\\UNC\\Server\\Share\\Mods\\Foo.JAR")));
        check("盘符大小写 + 混合分隔符 + 重复分隔符",
                "c:/games/mods/foo.jar".equals(GuardSupport.normalizeModulePath(
                        "c:\\\\Games/MODS////Foo.JAR")));
        check("成对引号（含首尾空白）",
                "c:/mods/foo.jar".equals(
                        GuardSupport.normalizeModulePath("  \"C:\\Mods\\Foo.JAR\"  ")));
        check("file URL + %20",
                "c:/program files/mods/foo.jar".equals(GuardSupport.normalizeModulePath(
                        "file:///C:/Program%20Files/Mods/Foo.jar")));
        check("file:/C:/ 形式",
                "c:/mods/foo.jar".equals(
                        GuardSupport.normalizeModulePath("file:/C:/Mods/Foo.jar")));
        check("file://localhost/C:/ 形式",
                "c:/mods/foo.jar".equals(
                        GuardSupport.normalizeModulePath("file://localhost/C:/Mods/Foo.jar")));
        check("普通路径里的 %20 也反转义",
                "c:/games/my mods/foo.jar".equals(GuardSupport.normalizeModulePath(
                        "C:\\Games\\My%20Mods\\foo.jar")));
        check("Windows 结尾点/空格被去掉",
                "c:/mods/foo.jar".equals(
                        GuardSupport.normalizeModulePath("C:\\Mods\\Foo.JAR. ")));
        check("目录段结尾点也按 Windows 规则去掉",
                "c:/mods/x.jar".equals(
                        GuardSupport.normalizeModulePath("C:\\Mods.\\x.jar")));
        check(". / .. 路径段被解析（不靠字符串包含）",
                "c:/games/libraries/x.jar".equals(GuardSupport.normalizeModulePath(
                        "C:\\Games\\mods\\..\\libraries\\x.jar")));
        check("null/空白安全返回空串",
                "".equals(GuardSupport.normalizeModulePath(null))
                        && "".equals(GuardSupport.normalizeModulePath("   ")));
        check("坏输入不抛异常",
                GuardSupport.normalizeModulePath("C:\\Mods\\\u0000???") != null);
    }

    // ==================================================================
    // 2) isReliablePath / pathConfidence
    // ==================================================================

    private static void reliability() {
        section("reliability");
        check("正常路径可靠",
                GuardSupport.isReliablePath("C:\\Libraries\\tool.jar")
                        && GuardSupport.pathConfidence("C:\\Libraries\\tool.jar") == 100);
        check("mods 路径可靠",
                GuardSupport.isReliablePath("C:\\Games\\mods\\evil.jar"));
        check("替换字符 \\uFFFD 判为不可靠",
                !GuardSupport.isReliablePath("C:\\Games\\mods\\\uFFFD\uFFFD.jar"));
        check("典型乱码 \u951F\u65A4\u62F7 判为不可靠",
                !GuardSupport.isReliablePath("C:\\Games\\mods\\" + GARBLED + ".jar")
                        && GuardSupport.pathConfidence(
                                "C:\\Games\\mods\\" + GARBLED + ".jar") == 0);
        check("残留通配符 ? 判为不可靠",
                !GuardSupport.isReliablePath("C:\\Games\\????\\evil.jar"));
        check("坏百分号转义判为不可靠",
                !GuardSupport.isReliablePath("C:\\Games\\100%.jar"));
        check("null/空白不可靠",
                !GuardSupport.isReliablePath(null) && !GuardSupport.isReliablePath("   "));
    }

    // ==================================================================
    // 3) isUnderMods（按路径段）
    // ==================================================================

    private static void modsSegments() {
        section("isUnderMods");
        check("普通 mods 路径", GuardSupport.isUnderMods("C:\\Games\\mods\\evil.jar"));
        check("长路径前缀 + 大写 MODS",
                GuardSupport.isUnderMods("\\\\?\\C:\\Games\\MODS\\evil.jar"));
        check("UNC 长路径 + Mods",
                GuardSupport.isUnderMods("\\\\?\\UNC\\Server\\Share\\Mods\\evil.jar"));
        check("file URL 中 %6D 解码后命中 mods",
                GuardSupport.isUnderMods("file:///C:/Games/%6Dods/evil.jar"));
        check("成对引号内的 mods",
                GuardSupport.isUnderMods("\"C:/Games/mods/evil.jar\""));
        check("结尾段就是 mods", GuardSupport.isUnderMods("C:\\Games\\MODS"));
        check("目录段结尾点仍视为 mods",
                GuardSupport.isUnderMods("C:\\Games\\mods.\\evil.jar"));
        check("仅目录名像 mods 不算（MyMods/xmods/modz）",
                !GuardSupport.isUnderMods("C:\\Games\\MyMods\\evil.jar")
                        && !GuardSupport.isUnderMods("C:\\Games\\xmods\\evil.jar")
                        && !GuardSupport.isUnderMods("C:\\Games\\modz\\evil.jar"));
        check("mods/.. 离开 mods 后不算",
                !GuardSupport.isUnderMods("C:\\Games\\mods\\..\\libraries\\evil.jar"));
        check("null/空白不算", !GuardSupport.isUnderMods(null)
                && !GuardSupport.isUnderMods("   "));
    }

    // ==================================================================
    // 4) extension / looksLikeNativeModule
    // ==================================================================

    private static void extensionAndNative() {
        section("extension / looksLikeNativeModule");
        check("扩展名小写", "dll".equals(GuardSupport.extension("C:\\Mods\\Foo.DLL")));
        check("结尾空格 + exe",
                "exe".equals(GuardSupport.extension("C:\\Mods\\Foo.EXE ")));
        check("结尾点不算扩展名",
                "".equals(GuardSupport.extension("C:\\Mods\\Foo.")));
        check("无扩展名返回空串",
                "".equals(GuardSupport.extension("C:\\Mods\\Foo")));
        check("多扩展名取最后一个",
                "gz".equals(GuardSupport.extension("C:\\Mods\\Foo.Tar.GZ")));
        check("file URL 中的 %2E 扩展名",
                "dll".equals(GuardSupport.extension("file:///C:/Mods/Foo%2Edll")));
        check("null/空白扩展名为空",
                "".equals(GuardSupport.extension(null))
                        && "".equals(GuardSupport.extension("   ")));

        check(".dll 是原生模块",
                GuardSupport.looksLikeNativeModule("C:\\Libraries\\injector.dll"));
        check(".exe 是原生模块",
                GuardSupport.looksLikeNativeModule("C:\\Libraries\\INJECTOR.EXE"));
        check("结尾点/空格 + 大小写仍识别 .dll",
                GuardSupport.looksLikeNativeModule("C:\\Libraries\\InJector.DlL. "));
        check("file URL + %2E 识别 .dll",
                GuardSupport.looksLikeNativeModule("file:///C:/Libraries/injector%2Edll"));
        check("长路径前缀识别 .exe",
                GuardSupport.looksLikeNativeModule("\\\\?\\C:\\Libraries\\injector.exe"));
        check(".jar / 无扩展名不是原生模块",
                !GuardSupport.looksLikeNativeModule("C:\\Libraries\\plugin.jar")
                        && !GuardSupport.looksLikeNativeModule("C:\\Libraries\\plugin"));
    }

    // ==================================================================
    // 5) classify：E7 out-of-scope 收紧
    // ==================================================================

    private static void classifyOutOfScopeVsReport() {
        section("classify out-of-scope vs report");
        InjectGuard.resetForTest();

        InjectGuard.Caller tool = InjectGuard.Caller.javaClass(
                "com.tool.Agent", "C:\\Libraries\\tool.jar");
        check("可靠的非 mods 外来 Java 类: OUT_OF_SCOPE",
                InjectGuard.classify(tool) == InjectGuard.Verdict.OUT_OF_SCOPE);
        check("长路径前缀的非 mods 外来 Java 类仍可 OUT_OF_SCOPE",
                InjectGuard.classify(InjectGuard.Caller.javaClass(
                        "com.tool.Agent", "\\\\?\\C:\\Libraries\\tool.jar"))
                        == InjectGuard.Verdict.OUT_OF_SCOPE);
        check("file URL 的非 mods 外来 Java 类仍可 OUT_OF_SCOPE",
                InjectGuard.classify(InjectGuard.Caller.javaClass(
                        "com.tool.Agent", "file:///C:/Libraries/tool.jar"))
                        == InjectGuard.Verdict.OUT_OF_SCOPE);

        InjectGuard.Caller mods = InjectGuard.Caller.javaClass(
                "evil.Agent", "C:\\Games\\mods\\evil.jar");
        check("mods 下的外来 Java 类: REPORT（不是 OUT_OF_SCOPE）",
                InjectGuard.classify(mods) == InjectGuard.Verdict.REPORT);
        check("长路径前缀 + 大写 MODS 仍进入 REPORT",
                InjectGuard.classify(InjectGuard.Caller.javaClass(
                        "evil.Agent", "\\\\?\\C:\\Games\\MODS\\evil.jar"))
                        == InjectGuard.Verdict.REPORT);
        check("UNC 长路径的 mods 仍进入 REPORT",
                InjectGuard.classify(InjectGuard.Caller.javaClass(
                        "evil.Agent", "\\\\?\\UNC\\Server\\Share\\Mods\\evil.jar"))
                        == InjectGuard.Verdict.REPORT);

        InjectGuard.Caller garbled = InjectGuard.Caller.javaClass(
                "evil.Agent", "C:\\Games\\mods\\" + GARBLED + ".jar");
        check("含 mods 段的乱码路径: REPORT（不得 OUT_OF_SCOPE）",
                InjectGuard.classify(garbled) == InjectGuard.Verdict.REPORT);
        check("乱码/不可解析路径: REPORT（不得 OUT_OF_SCOPE）",
                InjectGuard.classify(InjectGuard.Caller.javaClass(
                        "evil.Agent", "C:\\Games\\????\\evil.jar"))
                        == InjectGuard.Verdict.REPORT);
        check("坏百分号转义路径: REPORT（不得 OUT_OF_SCOPE）",
                InjectGuard.classify(InjectGuard.Caller.javaClass(
                        "evil.Agent", "C:\\Games\\100%.jar"))
                        == InjectGuard.Verdict.REPORT);

        check("JAVA_CLASS 路径是 .dll: REPORT（不得 OUT_OF_SCOPE）",
                InjectGuard.classify(InjectGuard.Caller.javaClass(
                        "evil.Agent", "C:\\Libraries\\injector.dll"))
                        == InjectGuard.Verdict.REPORT);
        check("JAVA_CLASS 路径是 .exe: REPORT（不得 OUT_OF_SCOPE）",
                InjectGuard.classify(InjectGuard.Caller.javaClass(
                        "evil.Agent", "C:\\Libraries\\injector.exe"))
                        == InjectGuard.Verdict.REPORT);
        check("JAVA_CLASS 路径是 file URL .dll: REPORT",
                InjectGuard.classify(InjectGuard.Caller.javaClass(
                        "evil.Agent", "file:///C:/Libraries/injector.dll"))
                        == InjectGuard.Verdict.REPORT);

        check("NATIVE_MODULE 非 mods 且非 dll/exe: REPORT（保持更严格）",
                InjectGuard.classify(InjectGuard.Caller.nativeModule(
                        "plugin.dat", "C:\\Libraries\\plugin.dat"))
                        == InjectGuard.Verdict.REPORT);
        check("NATIVE_MODULE 非 mods 的 .jar 也不 OUT_OF_SCOPE",
                InjectGuard.classify(InjectGuard.Caller.nativeModule(
                        "plugin.jar", "C:\\Libraries\\plugin.jar"))
                        == InjectGuard.Verdict.REPORT);
        check("NATIVE_MODULE 在 mods 下仍 REPORT",
                InjectGuard.classify(InjectGuard.Caller.nativeModule(
                        "injector.dll", "C:\\Games\\mods\\injector.dll"))
                        == InjectGuard.Verdict.REPORT);

        check("只给 Java 类名（无路径）仍是 REPORT",
                InjectGuard.classify(InjectGuard.Caller.javaClass("evil.Agent", null))
                        == InjectGuard.Verdict.REPORT);
        check("完全未知身份仍是 UNKNOWN",
                InjectGuard.classify(InjectGuard.Caller.unknown())
                        == InjectGuard.Verdict.UNKNOWN);
        check("E3 我方类仍是 SELF",
                InjectGuard.classify(InjectGuard.Caller.javaClass(
                        "cn.autoforged.star_sword_mod_1785589476.helper.ModLog", null))
                        == InjectGuard.Verdict.SELF);
        check("E6 平台类仍是 PLATFORM",
                InjectGuard.classify(InjectGuard.Caller.javaClass("java.lang.Thread", null))
                        == InjectGuard.Verdict.PLATFORM);
        check("E6 平台模块（System32 长路径）仍是 PLATFORM",
                InjectGuard.classify(InjectGuard.Caller.nativeModule(
                        "evil.dll", "\\\\?\\C:\\Windows\\System32\\evil.dll"))
                        == InjectGuard.Verdict.PLATFORM);
    }

    // ==================================================================
    // 6) evaluate：out-of-scope 允许、report/deny 拦截 + 事件细节
    // ==================================================================

    private static void decisionsAndEvents() {
        section("decisions / events");
        List<String> lines = new ArrayList<>();
        GuardSupport.setSink(lines::add);
        try {
            InjectGuard.resetForTest();

            InjectGuard.Decision out = InjectGuard.evaluate(
                    InjectGuard.Caller.javaClass("com.tool.Agent", "C:\\Libraries\\Tool.JAR"),
                    InjectGuard.Point.NT_MAP_VIEW_OF_SECTION, GuardSupport.Mode.ENFORCE);
            check("out-of-scope 在 deny 档也放行",
                    out.allowed() && out.verdict() == InjectGuard.Verdict.OUT_OF_SCOPE);
            check("out-of-scope reason 含判据/规范化路径/原始路径/扩展名/kind/模块名",
                    out.reason().contains("E7-mods-only")
                            && out.reason().contains("criterion=E7")
                            && out.reason().contains("reason=not-under-mods")
                            && out.reason().contains("path=c:/libraries/tool.jar")
                            && out.reason().contains("raw=C:\\Libraries\\Tool.JAR")
                            && out.reason().contains("ext=jar")
                            && out.reason().contains("kind=JAVA_CLASS")
                            && out.reason().contains("module=com.tool.Agent"));
            check("outofscope 事件含路径等可定位字段",
                    lines.size() == 1
                            && lines.get(0).startsWith("injectguard.outofscope ")
                            && lines.get(0).contains("point=nt_map_view_of_section")
                            && lines.get(0).contains("criterion=E7")
                            && lines.get(0).contains("reason=not-under-mods")
                            && lines.get(0).contains("path=c:/libraries/tool.jar")
                            && lines.get(0).contains("raw=C:\\Libraries\\Tool.JAR")
                            && lines.get(0).contains("ext=jar")
                            && lines.get(0).contains("kind=JAVA_CLASS")
                            && lines.get(0).contains("module=com.tool.Agent")
                            && lines.get(0).contains("reliable=true"));

            lines.clear();
            InjectGuard.resetForTest();
            InjectGuard.Decision report = InjectGuard.evaluate(
                    InjectGuard.Caller.javaClass("evil.Agent", "C:\\Games\\MODS\\evil.jar"),
                    InjectGuard.Point.CREATE_REMOTE_THREAD, GuardSupport.Mode.REPORT);
            check("mods 路径 report 档：放行但判定 REPORT",
                    report.allowed() && report.verdict() == InjectGuard.Verdict.REPORT);
            check("report reason 含 E7/under-mods 与路径",
                    report.reason().contains("foreign-report")
                            && report.reason().contains("criterion=E7")
                            && report.reason().contains("reason=under-mods")
                            && report.reason().contains("path=c:/games/mods/evil.jar")
                            && report.reason().contains("raw=C:\\Games\\MODS\\evil.jar")
                            && report.reason().contains("ext=jar")
                            && report.reason().contains("kind=JAVA_CLASS")
                            && report.reason().contains("module=evil.Agent"));
            check("report 事件含 allowed=1 与路径等细节",
                    lines.size() == 1
                            && lines.get(0).startsWith("injectguard.report ")
                            && lines.get(0).contains("allowed=1")
                            && lines.get(0).contains("path=c:/games/mods/evil.jar")
                            && lines.get(0).contains("raw=C:\\Games\\MODS\\evil.jar")
                            && lines.get(0).contains("ext=jar")
                            && lines.get(0).contains("kind=JAVA_CLASS")
                            && lines.get(0).contains("module=evil.Agent")
                            && lines.get(0).contains("criterion=E7")
                            && lines.get(0).contains("reason=under-mods"));

            lines.clear();
            InjectGuard.resetForTest();
            InjectGuard.Decision deny = InjectGuard.evaluate(
                    InjectGuard.Caller.javaClass("evil.Agent", "C:\\Games\\mods\\evil.jar"),
                    InjectGuard.Point.CREATE_REMOTE_THREAD, GuardSupport.Mode.ENFORCE);
            check("mods 路径 deny 档：拒绝",
                    !deny.allowed() && deny.verdict() == InjectGuard.Verdict.DENY
                            && deny.enforceable());
            check("deny 事件含 allowed=0 与路径等细节",
                    lines.size() == 1
                            && lines.get(0).startsWith("injectguard.deny ")
                            && lines.get(0).contains("allowed=0")
                            && lines.get(0).contains("path=c:/games/mods/evil.jar")
                            && lines.get(0).contains("ext=jar")
                            && lines.get(0).contains("kind=JAVA_CLASS")
                            && lines.get(0).contains("module=evil.Agent")
                            && lines.get(0).contains("criterion=E7")
                            && lines.get(0).contains("reason=under-mods"));

            lines.clear();
            InjectGuard.resetForTest();
            InjectGuard.Decision garbledDeny = InjectGuard.evaluate(
                    InjectGuard.Caller.javaClass("evil.Agent",
                            "C:\\Games\\mods\\" + GARBLED + ".jar"),
                    InjectGuard.Point.CREATE_REMOTE_THREAD, GuardSupport.Mode.ENFORCE);
            check("乱码路径在 deny 档进入 DENY，不是 OUT_OF_SCOPE",
                    !garbledDeny.allowed()
                            && garbledDeny.verdict() == InjectGuard.Verdict.DENY
                            && garbledDeny.reason().contains("reason=unreliable-path")
                            && garbledDeny.reason().contains("reliable=false"));
            check("乱码路径的 deny 事件带 unreliable-path 与路径",
                    lines.size() == 1
                            && lines.get(0).startsWith("injectguard.deny ")
                            && lines.get(0).contains("reason=unreliable-path")
                            && lines.get(0).contains("criterion=E7")
                            && lines.get(0).contains("path=c:/games/mods/" + GARBLED + ".jar"));

            lines.clear();
            InjectGuard.resetForTest();
            InjectGuard.Decision dllAsJava = InjectGuard.evaluate(
                    InjectGuard.Caller.javaClass("evil.Agent", "C:\\Libraries\\injector.dll"),
                    InjectGuard.Point.NT_WRITE_VIRTUAL_MEMORY, GuardSupport.Mode.ENFORCE);
            check("JAVA_CLASS + .dll 在 deny 档报 DENY 且 reason=native-extension",
                    !dllAsJava.allowed()
                            && dllAsJava.verdict() == InjectGuard.Verdict.DENY
                            && dllAsJava.reason().contains("reason=native-extension")
                            && dllAsJava.reason().contains("ext=dll")
                            && dllAsJava.reason().contains("kind=JAVA_CLASS"));

            lines.clear();
            InjectGuard.resetForTest();
            InjectGuard.Decision unknown = InjectGuard.evaluate(
                    InjectGuard.Caller.unknown(), InjectGuard.Point.NT_CREATE_THREAD,
                    GuardSupport.Mode.ENFORCE);
            check("unknown 仍 fail-open",
                    unknown.allowed() && unknown.verdict() == InjectGuard.Verdict.UNKNOWN);
            check("unknown 事件带 unknown 判据与空路径占位",
                    lines.size() == 1
                            && lines.get(0).startsWith("injectguard.unknown ")
                            && lines.get(0).contains("criterion=unknown")
                            && lines.get(0).contains("reason=no-identity")
                            && lines.get(0).contains("path=<none>")
                            && lines.get(0).contains("ext=<none>")
                            && lines.get(0).contains("kind=UNKNOWN")
                            && lines.get(0).contains("module=<none>"));

            lines.clear();
            InjectGuard.resetForTest();
            InjectGuard.Decision nativeUnknown = InjectGuard.decideNative(
                    "not_a_point", "evil.dll", "C:\\Libraries\\evil.dll");
            check("native 桥未知 point 仍 fail-open",
                    nativeUnknown.allowed()
                            && nativeUnknown.verdict() == InjectGuard.Verdict.UNKNOWN);
            check("native 桥未知 point 的 unknown 事件也含路径等可定位字段",
                    lines.size() == 1
                            && lines.get(0).startsWith("injectguard.unknown ")
                            && lines.get(0).contains("criterion=unknown")
                            && lines.get(0).contains("reason=unknown-point")
                            && lines.get(0).contains("path=c:/libraries/evil.dll")
                            && lines.get(0).contains("ext=dll")
                            && lines.get(0).contains("kind=NATIVE_MODULE")
                            && lines.get(0).contains("module=evil.dll"));
        } finally {
            GuardSupport.resetSinkForTest();
        }
    }

    // ==================================================================
    // 7) 计数细分 + status 追加字段
    // ==================================================================

    private static void countersAndStatus() {
        section("counters / status");
        InjectGuard.resetForTest();
        String emptyStatus = InjectGuard.status();
        int mode = emptyStatus.indexOf("mode=");
        int nativeField = emptyStatus.indexOf("native=");
        int coverage = emptyStatus.indexOf("coverage=");
        int outDetail = emptyStatus.indexOf("outofscopeDetail=");
        int exemptDetail = emptyStatus.indexOf("exemptDetail=");
        int lastReason = emptyStatus.indexOf("lastReason=");
        check("status 旧字段顺序/名字保持不变，新字段只追加在末尾",
                mode >= 0 && mode < nativeField && nativeField < coverage
                        && coverage < outDetail && outDetail < exemptDetail
                        && exemptDetail < lastReason);
        check("status 保留旧字段",
                emptyStatus.contains("points=12")
                        && emptyStatus.contains("injectApis=10")
                        && emptyStatus.contains("hooks=")
                        && emptyStatus.contains("report=")
                        && emptyStatus.contains("deny=")
                        && emptyStatus.contains("unknown=")
                        && emptyStatus.contains("exempt=")
                        && emptyStatus.contains("outofscope=")
                        && emptyStatus.contains("decisionOnly=")
                        && emptyStatus.contains("coverage=10-inject-api+Agent_OnAttach+GetEnv"));
        check("reset 后 lastReason 为空占位",
                emptyStatus.contains("lastReason=<none>"));
        check("reset 后明细为空占位",
                emptyStatus.contains("outofscopeDetail=<none>")
                        && emptyStatus.contains("exemptDetail=<none>"));

        InjectGuard.resetForTest();
        InjectGuard.evaluate(InjectGuard.Caller.javaClass(
                        "com.tool.Agent", "C:\\Libraries\\tool.jar"),
                InjectGuard.Point.NT_MAP_VIEW_OF_SECTION, GuardSupport.Mode.ENFORCE);
        check("outofscope 旧计数仍自增",
                InjectGuard.counters().get("outofscope") == 1);
        check("outofscope 细分计数自增",
                InjectGuard.counters().get("outofscope.not-under-mods") == 1);
        String outStatus = InjectGuard.status();
        check("status.outofscopeDetail 含细分计数",
                outStatus.contains("outofscopeDetail=outofscope.not-under-mods=1"));
        check("status.lastReason 含可解释 reason",
                outStatus.contains("lastReason=E7-mods-only criterion=E7 reason=not-under-mods")
                        && outStatus.contains("path=c:/libraries/tool.jar"));

        InjectGuard.resetForTest();
        InjectGuard.evaluate(InjectGuard.Caller.javaClass(
                        "cn.autoforged.star_sword_mod_1785589476.helper.ModLog", null),
                InjectGuard.Point.CREATE_REMOTE_THREAD, GuardSupport.Mode.ENFORCE);
        InjectGuard.evaluate(InjectGuard.Caller.javaClass(
                        "java.lang.Thread", null),
                InjectGuard.Point.AGENT_ON_ATTACH, GuardSupport.Mode.ENFORCE);
        check("exempt 旧计数仍自增",
                InjectGuard.counters().get("exempt") == 2
                        && InjectGuard.counters().get("exempt-self") == 1
                        && InjectGuard.counters().get("exempt-platform") == 1);
        check("exempt 细分计数按 verdict 自增",
                InjectGuard.counters().get("exempt.self") == 1
                        && InjectGuard.counters().get("exempt.platform") == 1);
        String exemptStatus = InjectGuard.status();
        check("status.exemptDetail 含细分计数",
                exemptStatus.contains("exemptDetail=exempt.platform=1,exempt.self=1"));
    }

    // ==================================================================
    // 工具
    // ==================================================================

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
}
