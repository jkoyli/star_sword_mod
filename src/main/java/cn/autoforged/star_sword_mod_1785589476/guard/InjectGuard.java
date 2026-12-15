package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport.Counters;
import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * <b>注入 API 守卫（决策层）</b>：覆盖 echoes 的 10 条注入 API + agent 注入两个入口。
 *
 * <p>覆盖的 {@value #ENTRY_POINT_COUNT} 个入口（与
 * {@code _research/07-其他模组拆解分析/echoes-of-legend/08-拦截点清单与取舍.md} 对齐）：
 * <ol>
 *   <li>{@code QueueUserAPC}（kernel32）</li>
 *   <li>{@code NtQueueApcThread}（ntdll）</li>
 *   <li>{@code SetThreadContext}（kernel32）</li>
 *   <li>{@code NtWriteVirtualMemory}（ntdll）</li>
 *   <li>{@code NtProtectVirtualMemory}（ntdll）</li>
 *   <li>{@code NtMapViewOfSection}（ntdll）</li>
 *   <li>{@code RtlCreateUserThread}（ntdll）</li>
 *   <li>{@code NtCreateThread}（ntdll）</li>
 *   <li>{@code CreateRemoteThread}（kernel32）</li>
 *   <li>{@code SetWinEventHook}（user32）</li>
 *   <li>{@code instrument.dll!Agent_OnAttach}（运行期 java agent 入口）</li>
 *   <li>{@code jvm!GetEnv}（取 JVMTI 环境的入口）</li>
 * </ol>
 *
 * <p>本类保留纯 Java 决策语义；真实 native hook 由
 * {@code native/starsword_jvmti/src/ss_guardhooks.c} 安装（10 条注入 API + GetEnv +
 * Agent_OnAttach）。native 用同一套 E1–E7 判定并写状态文件；
 * {@link #status()} 在 native 已安装时显示 native 的真实计数与 {@code native=installed}，
 * 装不上/读不到状态就显示 {@code native=not-installed}。第三档白名单不参与本判定。
 *
 * <h2>调用方身份（E1–E7）</h2>
 * <ul>
 *   <li>E1/E2/E5：调用方模块路径 = 本 mod/agent jar、我方 DLL、{@code starsword_jvmti} 前缀；</li>
 *   <li>E3：调用方 Java 类名命中本 mod/agent 精确包前缀；</li>
 *   <li>E4：调用发生在登记过的我方线程上；</li>
 *   <li>E6：平台模块（{@code java.home}、System32/WinSxS、jvm/kernel32 等）；</li>
 *   <li>E7：准入制只对 {@code mods/} 下的 jar 生效；不在 mods/ 的已识别外来 Java 类按
 *       “超出准入范围”放行并计数（{@code injectguard.outofscope}），不误伤工具/调试器。</li>
 * </ul>
 *
 * <p>身份不明（模块名/路径都拿不到）⇒ <b>fail-open</b>，放行并记 {@code injectguard.unknown}。
 * 配置了明确的外来模块后，{@code report} 只记录、{@code deny} 才拒绝。纯 JDK，可离线测试。
 */
public final class InjectGuard {

    /** 10 条注入 API（native 侧 hook 的最小集合）。 */
    public static final List<Point> INJECTION_APIS = List.of(
            Point.QUEUE_USER_APC,
            Point.NT_QUEUE_APC_THREAD,
            Point.SET_THREAD_CONTEXT,
            Point.NT_WRITE_VIRTUAL_MEMORY,
            Point.NT_PROTECT_VIRTUAL_MEMORY,
            Point.NT_MAP_VIEW_OF_SECTION,
            Point.RTL_CREATE_USER_THREAD,
            Point.NT_CREATE_THREAD,
            Point.CREATE_REMOTE_THREAD,
            Point.SET_WIN_EVENT_HOOK);

    /** 12 个受管入口 = 10 条注入 API + Agent_OnAttach + GetEnv。 */
    public static final List<Point> ENTRY_POINTS = List.of(
            Point.QUEUE_USER_APC,
            Point.NT_QUEUE_APC_THREAD,
            Point.SET_THREAD_CONTEXT,
            Point.NT_WRITE_VIRTUAL_MEMORY,
            Point.NT_PROTECT_VIRTUAL_MEMORY,
            Point.NT_MAP_VIEW_OF_SECTION,
            Point.RTL_CREATE_USER_THREAD,
            Point.NT_CREATE_THREAD,
            Point.CREATE_REMOTE_THREAD,
            Point.SET_WIN_EVENT_HOOK,
            Point.AGENT_ON_ATTACH,
            Point.GET_ENV);

    public static final int ENTRY_POINT_COUNT = 12;

    private static final Counters COUNTERS = new Counters();
    private static final String SELF_LIB_PREFIX = "starsword_jvmti";
    /** 最近一次决策的完整可解释原因（status 末尾展示；resetForTest 清空）。 */
    private static volatile String lastReason = "";

    /** native 函数名集（平台模块；不是第三方黑名单）。 */
    private static final Set<String> PLATFORM_MODULES = Set.of(
            "jvm.dll", "java.dll", "instrument.dll", "ntdll.dll", "kernel32.dll",
            "kernelbase.dll", "user32.dll", "advapi32.dll", "ucrtbase.dll", "msvcp140.dll");

    private InjectGuard() {
    }

    // ===================== 覆盖点 =====================

    /** 12 个入口；{@link #UNKNOWN} 仅用于未知/空 point id。 */
    public enum Point {
        QUEUE_USER_APC("queue_user_apc", "kernel32!QueueUserAPC", true),
        NT_QUEUE_APC_THREAD("nt_queue_apc_thread", "ntdll!NtQueueApcThread", true),
        SET_THREAD_CONTEXT("set_thread_context", "kernel32!SetThreadContext", true),
        NT_WRITE_VIRTUAL_MEMORY("nt_write_virtual_memory", "ntdll!NtWriteVirtualMemory", true),
        NT_PROTECT_VIRTUAL_MEMORY("nt_protect_virtual_memory", "ntdll!NtProtectVirtualMemory", true),
        NT_MAP_VIEW_OF_SECTION("nt_map_view_of_section", "ntdll!NtMapViewOfSection", true),
        RTL_CREATE_USER_THREAD("rtl_create_user_thread", "ntdll!RtlCreateUserThread", true),
        NT_CREATE_THREAD("nt_create_thread", "ntdll!NtCreateThread", true),
        CREATE_REMOTE_THREAD("create_remote_thread", "kernel32!CreateRemoteThread", true),
        SET_WIN_EVENT_HOOK("set_win_event_hook", "user32!SetWinEventHook", true),
        AGENT_ON_ATTACH("agent_on_attach", "instrument.dll!Agent_OnAttach", false),
        GET_ENV("get_env", "jvm!GetEnv", false),
        UNKNOWN("unknown", "unknown", false);

        private final String id;
        private final String symbol;
        private final boolean injectionApi;

        Point(String id, String symbol, boolean injectionApi) {
            this.id = id;
            this.symbol = symbol;
            this.injectionApi = injectionApi;
        }

        public String id() {
            return id;
        }

        /** 形如 {@code ntdll!NtWriteVirtualMemory}；日志/状态用。 */
        public String symbol() {
            return symbol;
        }

        public boolean injectionApi() {
            return injectionApi;
        }

        /** 按 id 或 symbol 查找；未知返回 {@link #UNKNOWN}（调用方随后 fail-open）。 */
        public static Point byId(String raw) {
            if (raw == null || raw.isBlank()) {
                return UNKNOWN;
            }
            String value = raw.trim().toLowerCase(Locale.ROOT);
            for (Point point : values()) {
                if (point.id.equals(value) || point.symbol.toLowerCase(Locale.ROOT).equals(value)) {
                    return point;
                }
            }
            return UNKNOWN;
        }
    }

    /** 调用方类型：Java 类（可带 CodeSource 路径）/ 原生模块 / 完全未知。 */
    public enum Kind {
        JAVA_CLASS,
        NATIVE_MODULE,
        UNKNOWN
    }

    /** 身份判定结果。 */
    public enum Verdict {
        /** E1–E4：我方。 */
        SELF,
        /** E6：平台/框架。 */
        PLATFORM,
        /** fail-open：身份不明。 */
        UNKNOWN,
        /** E7：已识别外来 Java 类，但不在 mods/，准入制不适用。 */
        OUT_OF_SCOPE,
        /** report 档：记录后放行。 */
        REPORT,
        /** deny 档：拒绝。 */
        DENY,
        /** 开关关闭。 */
        DISABLED
    }

    /**
     * 分类的中间结果：verdict + 命中判据（E1..E7/none）+ 范围原因（用于可解释日志与计数细分）。
     */
    private record Classification(Verdict verdict, String criterion, String scopeReason) {
    }

    /**
     * 决策结果；未来 native 桥只读 {@link #allowed()}。
     *
     * @param point      入口
     * @param verdict    判定
     * @param allowed    true = 放行原调用；false = 拒绝
     * @param enforceable 该判定是否具备执行条件（目前只有 {@link Verdict#DENY} 为 true）
     * @param reason     简短原因（日志字段）
     * @param caller     调用方描述（模块名/路径）
     */
    public record Decision(Point point, Verdict verdict, boolean allowed, boolean enforceable,
                           String reason, String caller) {

        /** 对应的事件名，例如 {@code injectguard.deny}。 */
        public String event() {
            return "injectguard." + verdict.name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * 调用方身份。
     *
     * @param name 模块名或 Java 类名；未知为空串
     * @param path 模块/CodeSource 路径；未知为 null
     * @param kind 类型
     */
    public record Caller(String name, String path, Kind kind) {

        public Caller {
            name = name == null ? "" : name;
            kind = kind == null ? Kind.UNKNOWN : kind;
        }

        public static Caller unknown() {
            return new Caller("", null, Kind.UNKNOWN);
        }

        public static Caller javaClass(String binaryName, String codeSourcePath) {
            return new Caller(binaryName, codeSourcePath, Kind.JAVA_CLASS);
        }

        public static Caller nativeModule(String moduleName, String modulePath) {
            return new Caller(moduleName, modulePath, Kind.NATIVE_MODULE);
        }

        /** 按“像不像路径”猜测类型；JNI 桥只给字符串时用。 */
        public static Caller guess(String name, String path) {
            if ((name == null || name.isBlank()) && (path == null || path.isBlank())) {
                return unknown();
            }
            if (path != null && !path.isBlank()) {
                return nativeModule(name, path);
            }
            if (GuardSupport.looksLikePath(name)) {
                return nativeModule(name, name);
            }
            return javaClass(name, null);
        }

        public String describe() {
            String module = GuardSupport.shortName(name);
            if (path == null || path.isBlank()) {
                return module;
            }
            return module + "(" + GuardSupport.fileName(path) + ")";
        }
    }

    // ===================== 决策 =====================

    /** 用策略开关 {@code injectguard} 的当前档位决策。 */
    public static Decision evaluate(Caller caller, Point point) {
        return evaluate(caller, point, GuardSupport.policyMode("injectguard", GuardSupport.Mode.ENFORCE));
    }

    /**
     * 显式档位决策。
     *
     * <p>顺序：E4 线程豁免 → E1/E2/E3/E5 自我 → E6 平台 → E7 范围 → unknown fail-open →
     * report/deny。任何异常都回落为放行。
     */
    public static Decision evaluate(Caller caller, Point point, GuardSupport.Mode mode) {
        Point target = point == null ? Point.UNKNOWN : point;
        GuardSupport.Mode effective = mode == null ? GuardSupport.Mode.ENFORCE : mode;
        try {
            COUNTERS.inc("evaluated");

            Caller source = caller == null ? Caller.unknown() : caller;
            String callerText = source.describe();

            if (SelfExempt.isSelfThread(Thread.currentThread())) {
                COUNTERS.inc("exempt-thread");
                COUNTERS.inc("exempt.self");
                COUNTERS.inc("exempt.thread");
                // 旧测试断言 reason 精确等于 E4-self-thread，细节放到 status.lastReason。
                lastReason = "E4-self-thread " + detail(source, "E4", "self-thread");
                return new Decision(target, Verdict.SELF, true, false,
                        "E4-self-thread", callerText);
            }

            Classification classification = classifyDetailed(source);
            Verdict verdict = classification.verdict();
            String info = detail(source, classification);

            if (effective == GuardSupport.Mode.OFF) {
                COUNTERS.inc("disabled");
                String reason = "switch-off " + info;
                lastReason = reason;
                return new Decision(target, Verdict.DISABLED, true, false, reason, callerText);
            }

            switch (verdict) {
                case SELF:
                case PLATFORM:
                    COUNTERS.inc("exempt");
                    if (verdict == Verdict.SELF) {
                        COUNTERS.inc("exempt-self");
                        COUNTERS.inc("exempt.self");
                    } else {
                        COUNTERS.inc("exempt-platform");
                        COUNTERS.inc("exempt.platform");
                    }
                    String exemptReason = (verdict == Verdict.SELF ? "E1-E5-self" : "E6-platform")
                            + " " + info;
                    lastReason = exemptReason;
                    return new Decision(target, verdict, true, false, exemptReason, callerText);
                case UNKNOWN:
                    COUNTERS.inc("unknown");
                    COUNTERS.inc("unknown." + classification.scopeReason());
                    String unknownReason = "fail-open-unknown " + info;
                    lastReason = unknownReason;
                    GuardSupport.emit("injectguard.unknown",
                            "point=" + target.id() + " caller=" + callerText + " " + info);
                    return new Decision(target, Verdict.UNKNOWN, true, false,
                            unknownReason, callerText);
                case OUT_OF_SCOPE:
                    COUNTERS.inc("outofscope");
                    COUNTERS.inc("outofscope." + classification.scopeReason());
                    String outReason = "E7-mods-only " + info;
                    lastReason = outReason;
                    GuardSupport.emit("injectguard.outofscope",
                            "point=" + target.id() + " caller=" + callerText + " " + info);
                    return new Decision(target, Verdict.OUT_OF_SCOPE, true, false,
                            outReason, callerText);
                default:
                    break;
            }

            if (effective == GuardSupport.Mode.REPORT) {
                COUNTERS.inc("report");
                COUNTERS.inc("report." + classification.scopeReason());
                String reportReason = "foreign-report " + info;
                lastReason = reportReason;
                GuardSupport.emit("injectguard.report",
                        "point=" + target.id() + " caller=" + callerText + " allowed=1 " + info);
                return new Decision(target, Verdict.REPORT, true, false,
                        reportReason, callerText);
            }

            COUNTERS.inc("deny");
            COUNTERS.inc("deny." + target.id());
            COUNTERS.inc("deny." + classification.scopeReason());
            String denyReason = "foreign-deny " + info;
            lastReason = denyReason;
            GuardSupport.emit("injectguard.deny",
                    "point=" + target.id() + " caller=" + callerText + " allowed=0 " + info);
            return new Decision(target, Verdict.DENY, false, true, denyReason, callerText);
        } catch (Throwable ignored) {
            // 任何判定异常都必须放行（fail-open），并留下计数。
            COUNTERS.inc("failed-open");
            lastReason = "decision-failed-open";
            return new Decision(target, Verdict.UNKNOWN, true, false,
                    "decision-failed-open", caller == null ? "<none>" : caller.describe());
        }
    }

    /**
     * 未来 native 桥的唯一入口：只传字符串，不依赖 Java 对象。
     *
     * <p>该方法不做任何 native 调用、不安装 hook；它只是把 native 已经看到的
     * {@code point} 与调用方模块映射到同一套决策。未知 point 一律 fail-open。
     */
    public static Decision decideNative(String pointId, String callerModuleName, String callerModulePath) {
        Point point = Point.byId(pointId);
        Caller caller = Caller.guess(callerModuleName, callerModulePath);
        if (point == Point.UNKNOWN) {
            COUNTERS.inc("unknown-point");
            String info = detail(caller, "unknown", "unknown-point");
            String reason = "fail-open-unknown-point " + info;
            lastReason = reason;
            GuardSupport.emit("injectguard.unknown",
                    "point=" + GuardSupport.shortName(pointId) + " caller=" + caller.describe()
                            + " " + info);
            return new Decision(Point.UNKNOWN, Verdict.UNKNOWN, true, false,
                    reason, caller.describe());
        }
        return evaluate(caller, point);
    }

    // ===================== 身份判据 =====================

    /**
     * 用 {@link StackWalker} 取“直接调用决策层的那个 Java 类”。
     *
     * <p>跳过 {@code guard} 包自己的帧，避免把 {@link InjectGuard} 当成调用方；取不到
     * （native 线程、反射、栈遍历失败）返回 {@link Caller#unknown()}，由决策层 fail-open。
     * 只读类名 + CodeSource 路径，不触发类初始化。
     */
    public static Caller callerFromStack() {
        try {
            return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                    .walk(frames -> frames
                            .filter(frame -> !frame.getClassName()
                                    .startsWith(GuardSupport.GUARD_PACKAGE))
                            .findFirst()
                            .map(frame -> {
                                Class<?> type = frame.getDeclaringClass();
                                return Caller.javaClass(type.getName(), codeSource(type));
                            })
                            .orElseGet(Caller::unknown));
        } catch (Throwable ignored) {
            return Caller.unknown();
        }
    }

    private static String codeSource(Class<?> type) {
        try {
            var source = type.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) {
                return null;
            }
            return Paths.get(source.getLocation().toURI()).toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 按 E1–E7 分类调用方；未知/异常返回 {@link Verdict#UNKNOWN}。 */
    public static Verdict classify(Caller caller) {
        return classifyDetailed(caller).verdict();
    }

    /**
     * 分类并给出命中判据/原因。E7 只在“Java 类 + 路径可靠 + 确实不在 mods”时成立：
     * 乱码/不可解析路径、带 .dll/.exe 的 Java 类路径、原生模块都不得走 out-of-scope，
     * 必须进入 report/deny（非 mods 原生模块维持更严格行为）。
     */
    private static Classification classifyDetailed(Caller caller) {
        if (caller == null) {
            return new Classification(Verdict.UNKNOWN, "unknown", "no-caller");
        }
        String name = caller.name();
        String path = caller.path();
        boolean hasName = name != null && !name.isBlank();
        boolean hasPath = path != null && !path.isBlank();
        if (!hasName && !hasPath) {
            return new Classification(Verdict.UNKNOWN, "unknown", "no-identity");
        }

        try {
            // E3：我方 Java 类（精确包前缀）。
            if (caller.kind() == Kind.JAVA_CLASS && hasName && SelfExempt.isSelfClass(name)) {
                return new Classification(Verdict.SELF, "E3", "self-class");
            }
            // E4 例外之后，先看我方类/模块名，避免 isPlatformClass 把 agent 类误判。
            if (hasName && isSelfName(name)) {
                return new Classification(Verdict.SELF, "E3", "self-name");
            }

            String normalizedPath = hasPath ? GuardSupport.normalizeModulePath(path) : "";
            boolean reliable = hasPath && GuardSupport.isReliablePath(path);
            boolean nativeExtension = hasPath && GuardSupport.looksLikeNativeModule(path);
            boolean nativeKind = caller.kind() == Kind.NATIVE_MODULE || nativeExtension;

            // E1/E2/E5：路径命中我方 jar / 我方 DLL。
            if (hasPath) {
                Path module = safePath(path);
                if (module == null && !normalizedPath.isEmpty()) {
                    module = safePath(normalizedPath);
                }
                if (module != null && SelfExempt.isSelfJar(module)) {
                    return new Classification(Verdict.SELF, "E1/E2", "self-jar");
                }
                if (module != null && SelfExempt.isSelfModule(module)) {
                    return new Classification(Verdict.SELF, "E5", "self-module");
                }
                // E6：平台模块（规范化后的路径/文件名，不依赖类加载器）。
                if (isPlatformModule(path, name)) {
                    return new Classification(Verdict.PLATFORM, "E6", "platform-module");
                }
            }

            // E6：平台/框架 Java 类。
            if (caller.kind() == Kind.JAVA_CLASS && hasName && SelfExempt.isPlatformClass(name)) {
                return new Classification(Verdict.PLATFORM, "E6", "platform-class");
            }

            // E7：准入制只对 mods/ 下的外来 Java 类生效。必须先确认路径可靠，
            // 且不是伪装成 Java 类的原生模块；否则任何“不可靠/带扩展名/乱码”的路径
            // 都进入 report/deny，不能借 out-of-scope 隐身。
            if (caller.kind() == Kind.JAVA_CLASS && hasPath) {
                if (!reliable) {
                    return new Classification(Verdict.REPORT, "E7", "unreliable-path");
                }
                if (nativeExtension) {
                    return new Classification(Verdict.REPORT, "E7", "native-extension");
                }
                if (!GuardSupport.isUnderMods(path)) {
                    return new Classification(Verdict.OUT_OF_SCOPE, "E7", "not-under-mods");
                }
                return new Classification(Verdict.REPORT, "E7", "under-mods");
            }

            if (nativeKind) {
                return new Classification(Verdict.REPORT, "E7", "native-module");
            }

            // 已知外来模块：进入 report/deny 分支。
            return new Classification(Verdict.REPORT, "none", "in-scope");
        } catch (Throwable ignored) {
            return new Classification(Verdict.UNKNOWN, "unknown", "classify-error");
        }
    }

    private static boolean isSelfName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith(SELF_LIB_PREFIX)
                || lower.contains("star_sword")
                || name.equals(SelfExempt.AGENT_MAIN)
                || name.startsWith(SelfExempt.SELF_PACKAGE);
    }

    /**
     * 组装可解释细节：规范化路径、原始路径（不同才带）、扩展名、kind、模块名、命中判据/原因。
     * 同时用于 Decision.reason 和事件行。
     */
    private static String detail(Caller source, Classification classification) {
        return detail(source, classification.criterion(), classification.scopeReason());
    }

    private static String detail(Caller source, String criterion, String scopeReason) {
        String raw = source.path() == null ? "" : source.path();
        String normalized = GuardSupport.normalizeModulePath(raw);
        String extension = GuardSupport.extension(raw);
        StringBuilder out = new StringBuilder();
        out.append("criterion=").append(fieldValue(criterion));
        out.append(" reason=").append(fieldValue(scopeReason));
        out.append(" path=").append(fieldValue(normalized.isEmpty() ? "<none>" : normalized));
        if (!raw.isEmpty() && !raw.equals(normalized)) {
            out.append(" raw=").append(fieldValue(raw));
        }
        out.append(" ext=").append(fieldValue(extension.isEmpty() ? "<none>" : extension));
        out.append(" kind=").append(source.kind().name());
        out.append(" module=").append(fieldValue(source.name().isEmpty() ? "<none>" : source.name()));
        out.append(" reliable=").append(GuardSupport.isReliablePath(raw));
        return out.toString();
    }

    /** 单行日志字段值：去掉换行；含空白时加引号，避免事件字段被空格截断。 */
    private static String fieldValue(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "<none>";
        }
        StringBuilder out = new StringBuilder(raw.length());
        boolean quote = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t') {
                out.append(' ');
                quote = true;
            } else if (Character.isWhitespace(c)) {
                out.append(' ');
                quote = true;
            } else if (c == '"') {
                out.append('\'');
                quote = true;
            } else {
                out.append(c);
            }
        }
        String text = out.toString();
        return quote ? "\"" + text + "\"" : text;
    }

    private static String lastSegment(String normalizedPath) {
        int slash = normalizedPath.lastIndexOf('/');
        return slash >= 0 ? normalizedPath.substring(slash + 1) : normalizedPath;
    }

    /** 状态行单行化：不改变值内容用于检索，只把换行/制表替换成空格。 */
    private static String singleLine(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "<none>";
        }
        return raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
    }

    private static boolean isPlatformModule(String rawPath, String rawName) {
        String path = GuardSupport.normalizeModulePath(rawPath);
        if (!path.isEmpty()) {
            if (path.contains("/windows/system32") || path.contains("/windows/syswow64")
                    || path.contains("/windows/winsxs")) {
                return true;
            }
            String normalizedHome = GuardSupport.normalizeModulePath(System.getProperty("java.home"));
            if (!normalizedHome.isEmpty()
                    && (path.equals(normalizedHome) || path.startsWith(normalizedHome + "/"))) {
                return true;
            }
        }
        String moduleName = lastSegment(path);
        if (moduleName.isEmpty()) {
            moduleName = GuardSupport.fileName(rawPath).toLowerCase(Locale.ROOT);
        }
        if (PLATFORM_MODULES.contains(moduleName)) {
            return true;
        }
        String name = rawName == null ? "" : rawName.trim().toLowerCase(Locale.ROOT);
        return PLATFORM_MODULES.contains(name);
    }

    private static Path safePath(String raw) {
        try {
            return Paths.get(raw);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ===================== 状态 =====================

    /**
     * 一行状态；{@code native=installed|not-installed} 明确 native hook 是否真的装上。
     *
     * <p>装不上/没有状态文件一律写 {@code not-installed}；native 状态文件存在且
     * {@code native=installed} 时，计数取自 native（真实拦截面），否则退回 Java 决策层计数。
     */
    public static String status() {
        GuardSupport.Mode mode = GuardSupport.policyMode("injectguard", GuardSupport.Mode.ENFORCE);
        boolean nativeInstalled = "installed".equals(
                NativeGuardStatus.value("injectguard", "native", "not-installed"));
        long shownReport = nativeInstalled
                ? NativeGuardStatus.number("injectguard", "report") : COUNTERS.get("report");
        long shownDeny = nativeInstalled
                ? NativeGuardStatus.number("injectguard", "deny") : COUNTERS.get("deny");
        long shownUnknown = nativeInstalled
                ? NativeGuardStatus.number("injectguard", "unknown") : COUNTERS.get("unknown");
        long shownExempt = nativeInstalled
                ? NativeGuardStatus.number("injectguard", "exempt") : COUNTERS.get("exempt");
        long shownOutOfScope = nativeInstalled
                ? NativeGuardStatus.number("injectguard", "outofscope") : COUNTERS.get("outofscope");
        String hooks = NativeGuardStatus.value("injectguard", "hooks",
                nativeInstalled ? "12/12" : "0/12");
        String outOfScopeDetail = COUNTERS.describePrefix("outofscope.");
        String exemptDetail = COUNTERS.describePrefix("exempt.");
        return "injectguard mode=" + GuardSupport.modeName(mode)
                + " points=" + ENTRY_POINT_COUNT
                + " injectApis=" + INJECTION_APIS.size()
                + " hooks=" + hooks
                + " report=" + shownReport
                + " deny=" + shownDeny
                + " unknown=" + shownUnknown
                + " exempt=" + shownExempt
                + " outofscope=" + shownOutOfScope
                + " native=" + (nativeInstalled ? "installed" : "not-installed")
                + " decisionOnly=" + (!nativeInstalled)
                + " coverage=10-inject-api+Agent_OnAttach+GetEnv"
                + " outofscopeDetail=" + (outOfScopeDetail.isEmpty() ? "<none>" : outOfScopeDetail)
                + " exemptDetail=" + (exemptDetail.isEmpty() ? "<none>" : exemptDetail)
                + " lastReason=" + singleLine(lastReason);
    }

    /** 计数器（测试/状态页用）。 */
    public static Counters counters() {
        return COUNTERS;
    }

    /** 测试隔离。 */
    public static void resetForTest() {
        COUNTERS.clear();
        lastReason = "";
    }
}
