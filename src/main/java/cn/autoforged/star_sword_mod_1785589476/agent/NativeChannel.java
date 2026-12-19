package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.URL;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * 模组侧的"方法层通道"选择与原生库定位（<b>纯 JDK，不依赖 Minecraft</b>）。
 *
 * <p>背景：方法层有两条注入通道——现有的 <b>java agent</b>（自附加 jar，{@code java.lang.instrument}）
 * 与 <b>native agent</b>（JVMTI + 原生库，外部进程 attach 后 {@code loadAgentPath}）。两者都由
 * {@link PocAgentBootstrap} 起一个<b>外部 helper 进程</b>来完成（mod 不能改启动参数、也不能自附加）。
 * 本类只负责"选哪条、原生库在哪、helper 的命令行长什么样"，不碰任何游戏类型，便于离线回归。
 *
 * <h2>开关（系统属性或 config 文件，均由运行者显式设置；默认行为与旧版完全一致）</h2>
 * <ul>
 *   <li>{@value #PROP_CHANNEL} = {@code auto}（默认）/ {@code native} / {@code java}：
 *       {@code auto} = 找到原生库就先 native、失败自动回退 java；{@code native} = 只走 native；
 *       {@code java} = 保持旧行为（只走 java agent）。</li>
 *   <li>{@value #PROP_LIB}：原生库的<b>文件路径</b>（显式指定，优先级最高）。</li>
 *   <li>{@value #PROP_DIR}：额外的原生库搜索目录（等价于把库放进这个目录）。</li>
 *   <li>{@value #PROP_OPTIONS}：追加给原生 agent 的 options（逗号分隔，见 native agent 的协议）。</li>
 * </ul>
 * 以上 key 的取值统一经 {@link AgentConfig} 读取：<b>系统属性（显式设置）> config 文件
 * {@code <gameDir>/config/star_sword/agent.properties} > 默认值</b>。用 config 文件是因为
 * 某些对抗实现的自重启会重建命令行白名单、丢掉 {@code -Dstar_sword.*}；系统属性保留为开发期覆盖入口。
 * 环境变量 {@value #ENV_LIB} / {@value #ENV_DIR} 是同一语义的兜底入口（方便启动器/脚本注入）。
 *
 * <h2>原生库搜索顺序（通用，不绑定任何具体模组）</h2>
 * <ol>
 *   <li>显式 {@code star_sword.native.lib} / {@code STARSWORD_JVMTI_LIB}</li>
 *   <li>显式目录 {@code star_sword.native.dir} / {@code STARSWORD_JVMTI_DIR}</li>
 *   <li><b>jar 内嵌资源</b>：{@code starsword/native/<platform>/<libname>}（分发形态）。
 *       从本模组 jar 里读出来，提取到 {@code <gameDir>/config/star_sword/native/<sha256前12位>/<libname>}；
 *       已存在且哈希一致则复用（幂等），先写 {@code .tmp} 再原子 rename。</li>
 *   <li>游戏目录：{@code mods/star_sword_native/}、{@code config/star_sword/native/}、{@code star_sword_native/}</li>
 *   <li>工作目录（开发态）：{@code native/starsword_jvmti/build}、{@code .../build/Release}、
 *       {@code .../build/Debug}、{@code native/starsword_jvmti}</li>
 *   <li>本机原生工具链输出（可选，便于开发）：{@code %LOCALAPPDATA%/native-toolchain/out/starsword_jvmti}</li>
 * </ol>
 * 库名按平台推导（见 {@link #platformLibNames(String)}）：Windows {@code starsword_jvmti.dll}、
 * Linux {@code libstarsword_jvmti.so}、macOS {@code libstarsword_jvmti.dylib}；平台目录为
 * {@code win-x64} / {@code linux-x64} / {@code mac-arm64} 等（见 {@link #platformDir(String)}）。
 *
 * <p><b>为什么默认 auto 但原生库不存在时行为不变</b>：发布包若没有内嵌原生库、运行者也没有把库放到
 * 搜索路径，decide 自然落到 java agent；只有内嵌了资源（或有显式库）时才会启用 native。
 */
public final class NativeChannel {

    /** 通道选择：{@code auto}（默认）/ {@code native} / {@code java}。 */
    public static final String PROP_CHANNEL = "star_sword.agent.channel";
    /** 原生库文件路径（显式指定）。 */
    public static final String PROP_LIB = "star_sword.native.lib";
    /** 原生库搜索目录（显式指定）。 */
    public static final String PROP_DIR = "star_sword.native.dir";
    /** 追加给原生 agent 的 options。 */
    public static final String PROP_OPTIONS = "star_sword.native.options";
    /** 环境变量兜底：原生库文件路径。 */
    public static final String ENV_LIB = "STARSWORD_JVMTI_LIB";
    /** 环境变量兜底：原生库搜索目录。 */
    public static final String ENV_DIR = "STARSWORD_JVMTI_DIR";
    /**
     * 可选：显式指定"本模组 jar / 自身 jar"的路径（覆盖 code source 探测）。
     *
     * <p>正常分发不需要设置；它用于两侧兜底：启动器/特殊打包让
     * {@code ProtectionDomain.getCodeSource()} 不可用时，或者离线测试里指向一个合成 jar。
     */
    public static final String PROP_SELF_JAR = "star_sword.native.selfjar";

    /** jar 内原生库资源根目录：{@code starsword/native/<platform>/<libname>}。 */
    public static final String RESOURCE_ROOT = "starsword/native";

    /** 提取目录（相对 gameDir）：{@code config/star_sword/native/<sha256前12位>/<libname>}。 */
    public static final String EXTRACT_DIR = "config/star_sword/native";

    /** helper 进程的入口类（在 agent 子项目里；mod 内嵌该 jar 后解压运行）。 */
    public static final String ATTACHER_CLASS =
            "cn.autoforged.star_sword_mod_1785589476.agent.Attacher";

    /** 原生库基名（不带平台前后缀）。 */
    public static final String LIB_BASE = "starsword_jvmti";

    /** 原生 agent 日志文件名（放在游戏 {@code logs/} 下，独立于游戏日志）。 */
    public static final String NATIVE_LOG_NAME = "star_sword_jvmti.log";

    /**
     * 默认 watchdog 修复间隔（秒）——<b>唯一来源</b>：
     * {@link PocAgentBootstrap} 的 Java agent options 与 {@code tools/gen-launch-args.ps1}
     * 启动期参数都由 {@link #javaAgentOptions} 拼装，禁止在别处再写一遍 15。
     */
    public static final String DEFAULT_WATCHDOG_SECONDS = "15";

    /** 默认便宜探针周期（毫秒）——同上，唯一来源。 */
    public static final String DEFAULT_WATCHDOG_PROBE_MILLIS = "1500";

    /** 我方 agent jar 的文件名前缀（启动期 {@code -javaagent} 识别用）。 */
    public static final String AGENT_JAR_PREFIX = "star_sword_agent";

    /** 启动期进场识别结果（只从"已有信息"推断：JVM 输入参数里的 -agentpath/-javaagent）。 */
    public static final class StartupEntry {
        /** {@code -javaagent:<我方 agent jar>} 出现在启动参数里。 */
        public final boolean javaAgent;
        /**
         * 启动期 native：{@code -agentpath:<我方 DLL>}，或 {@code -javaagent} 的 options
         * 带非 off 的 {@code nativeattach=}（premain 里拉起 helper 早附加）。
         */
        public final boolean nativeAgentpath;

        StartupEntry(boolean javaAgent, boolean nativeAgentpath) {
            this.javaAgent = javaAgent;
            this.nativeAgentpath = nativeAgentpath;
        }

        /** 是否检测到任意一种启动期进场。 */
        public boolean any() {
            return javaAgent || nativeAgentpath;
        }

        @Override
        public String toString() {
            return "javaAgent=" + javaAgent + " nativeAgentpath=" + nativeAgentpath;
        }
    }

    /** 没有启动期进场。 */
    public static final StartupEntry NO_STARTUP_ENTRY = new StartupEntry(false, false);

    /** 通道选择。 */
    public enum Request {
        /** 默认：能找到原生库就先 native，失败回退 java。 */
        AUTO,
        /** 只走 native（失败不静默回退；由调用方把失败写进状态）。 */
        NATIVE,
        /** 只走现有 java agent（与旧版行为一致）。 */
        JAVA
    }

    /** 一次安装计划：选哪条通道、原生库在哪、helper 命令行怎么拼。 */
    public static final class Plan {
        public final Request request;
        /** 找到的原生库；{@code null} 表示没找到。 */
        public final File lib;
        /** 是否应该尝试 native 通道。 */
        public final boolean tryNative;
        /** native 失败后是否允许回退 java 通道。 */
        public final boolean javaFallback;
        /** 给原生 agent 的 options（{@code log=...} 等）。 */
        public final String libOptions;
        /** 人类可读的选择原因（写日志用）。 */
        public final String reason;
        /** 当前平台是否支持 native 通道；{@code false} 时不应走到 attach。 */
        public final boolean platformSupported;

        Plan(Request request, File lib, boolean tryNative, boolean javaFallback,
             String libOptions, String reason, boolean platformSupported) {
            this.request = request;
            this.lib = lib;
            this.tryNative = tryNative;
            this.javaFallback = javaFallback;
            this.libOptions = libOptions == null ? "" : libOptions;
            this.reason = reason == null ? "" : reason;
            this.platformSupported = platformSupported;
        }
    }

    private NativeChannel() {
    }

    /** 解析 {@value #PROP_CHANNEL}（大小写不敏感；未知值回落 {@link Request#AUTO}）。 */
    public static Request request() {
        String raw = AgentConfig.get(PROP_CHANNEL);
        if (raw == null || raw.isBlank()) {
            return Request.AUTO;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "native", "jvmti", "n" -> Request.NATIVE;
            case "java", "agent", "j" -> Request.JAVA;
            default -> Request.AUTO;
        };
    }

    /**
     * 制定安装计划（纯函数，只读系统属性/环境变量/文件系统，不做任何注入）。
     *
     * @param pid       当前进程 PID（helper 用它 attach 回来）
     * @param agentJar  内嵌 agent jar 解压后的文件（helper 的 classpath；native 模式也要用它跑 helper）
     * @param gameDir   游戏目录（用于找 {@code mods/}、{@code logs/}）；{@code null} 时退化为当前目录
     */
    public static Plan plan(long pid, File agentJar, Path gameDir) {
        // 定位 config 文件（<gameDir>/config/star_sword/agent.properties）；幂等，已加载则不动。
        AgentConfig.init(gameDir);
        Request request = request();
        File lib = findLibrary(gameDir);
        String options = defaultNativeOptions(gameDir, AgentConfig.get(PROP_OPTIONS));
        return decide(request, lib, options);
    }

    /**
     * 纯决策函数（把"选通道"从"找库/拼 options"里拆出来，便于离线测试全部分支）。
     *
     * @param request 通道请求
     * @param lib     已找到的原生库；{@code null} 表示没找到
     * @param options native agent options
     */
    public static Plan decide(Request request, File lib, String options) {
        boolean supported = platformSupported();
        if (request == Request.JAVA) {
            return new Plan(request, null, false, false, "",
                    "channel=java（运行者显式指定，只走 java agent）", supported);
        }
        if (request == Request.NATIVE) {
            if (!supported) {
                return new Plan(request, null, true, false, "",
                        "channel=native 但当前平台不支持（NATIVE_LIB_MISSING），不会尝试 attach",
                        false);
            }
            return new Plan(request, lib, true, false, options,
                    lib == null
                            ? "channel=native 但未找到原生库（NATIVE_LIB_MISSING），不会尝试 attach"
                            : "channel=native（运行者显式指定）",
                    true);
        }
        // AUTO
        if (!supported) {
            // 平台不支持时即使碰巧找到了库也不加载：直接保持 java 通道（不误报为“被挡”）。
            return new Plan(request, null, false, false, options,
                    "channel=auto：当前平台不支持 native（NATIVE_LIB_MISSING），保持 java agent 通道",
                    false);
        }
        if (lib == null) {
            return new Plan(request, null, false, false, options,
                    "channel=auto：未找到原生库（NATIVE_LIB_MISSING），保持 java agent 通道（与旧版行为一致）",
                    true);
        }
        return new Plan(request, lib, true, true, options,
                "channel=auto：找到原生库，先试 native，失败回退 java", true);
    }

    /**
     * 当前平台是否支持 native 通道（Windows / Linux / macOS 的 x86_64 或 arm64）。
     *
     * <p>只做保守判定：未知 OS/架构一律视为不支持，让 {@link PocAgentBootstrap} 在
     * 选通道阶段直接报 {@code NATIVE_LIB_MISSING}，不要等到 loadAgentPath 失败。
     */
    public static boolean platformSupported() {
        return platformSupported(System.getProperty("os.name"), System.getProperty("os.arch"));
    }

    /** 同 {@link #platformSupported()}，参数显式传入（离线测试用）。 */
    public static boolean platformSupported(String osName, String osArch) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        String arch = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT);
        boolean knownOs = os.contains("win") || os.contains("mac") || os.contains("darwin")
                || os.contains("linux");
        boolean knownArch = arch.contains("x86_64") || arch.contains("amd64")
                || arch.contains("x64") || arch.contains("aarch64") || arch.contains("arm64");
        return knownOs && knownArch;
    }

    /** 按平台推导候选库名（先平台专用名，再常见变体）。 */
    public static List<String> platformLibNames(String osName) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        List<String> names = new ArrayList<>(2);
        if (os.contains("win")) {
            names.add(LIB_BASE + ".dll");
            names.add("lib" + LIB_BASE + ".dll");
        } else if (os.contains("mac") || os.contains("darwin")) {
            names.add("lib" + LIB_BASE + ".dylib");
            names.add(LIB_BASE + ".dylib");
        } else {
            names.add("lib" + LIB_BASE + ".so");
            names.add(LIB_BASE + ".so");
        }
        return names;
    }

    /** 当前平台的候选库名。 */
    public static List<String> platformLibNames() {
        return platformLibNames(System.getProperty("os.name"));
    }

    /**
     * 平台子目录名（jar 内资源与提取目录共用）：{@code win-x64} / {@code win-arm64} /
     * {@code linux-x64} / {@code linux-arm64} / {@code mac-x64} / {@code mac-arm64}。
     */
    public static String platformDir(String osName) {
        return platformDir(osName, System.getProperty("os.arch"));
    }

    /** 同 {@link #platformDir(String)}，但架构显式传入（离线测试用）。 */
    public static String platformDir(String osName, String osArch) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        String arch = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT);
        String cpu = (arch.contains("aarch64") || arch.contains("arm64")) ? "arm64" : "x64";
        if (os.contains("win")) {
            return "win-" + cpu;
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return "mac-" + cpu;
        }
        return "linux-" + cpu;
    }

    /** jar 内某个平台库的资源路径：{@code starsword/native/<platform>/<libname>}（无前导斜杠）。 */
    public static String bundledResourcePath(String osName, String libName) {
        return RESOURCE_ROOT + "/" + platformDir(osName) + "/" + libName;
    }

    /** 一次"从 jar 内嵌资源提取原生库"的结果。 */
    public static final class BundledLibrary {
        /** 提取后的库文件（{@code config/star_sword/native/<sha12>/<libname>}）。 */
        public final File file;
        /** {@code true} = 目标已存在且哈希一致，直接复用（没有重写）。 */
        public final boolean reused;
        /** 资源字节的 SHA-256（也是父目录名前 12 位的来源）。 */
        public final String sha256;

        BundledLibrary(File file, boolean reused, String sha256) {
            this.file = file;
            this.reused = reused;
            this.sha256 = sha256;
        }

        @Override
        public String toString() {
            return file.getAbsolutePath() + " (sha256=" + sha256 + ", reused=" + reused + ")";
        }
    }

    /**
     * 从"本模组 jar"里提取内嵌原生库到 {@code <gameDir>/config/star_sword/native/<sha256前12位>/<libname>}。
     *
     * <p>资源读取顺序：{@code JarFile}（{@code jarFile} 显式给出时，支持大写 {@code .JAR} 路径）→
     * 本类 classloader 的 {@code getResourceAsStream}（Forge/SecureJar 等 code source 不是普通文件时兜底）。
     * 提取规则：目标已存在且 SHA-256 一致则复用；否则写 {@code .tmp} 再原子 rename。任一步失败都抛出
     * {@link IOException}，由 {@link #bundledLibrary(Path)} 捕获并回退到原有搜索链。
     *
     * @param gameDir 游戏目录（{@code null} 时无法落盘，返回 {@code null}）
     * @param jarFile 自身 jar（可为 {@code null}：仅用 classloader 资源）
     * @param osName  操作系统名（测试可指定；生产传 {@code os.name}）
     * @return 提取结果；jar 内没有当前平台的库资源时返回 {@code null}（不算错误）
     */
    public static BundledLibrary extractBundledLibrary(Path gameDir, File jarFile, String osName)
            throws IOException {
        if (gameDir == null) {
            return null;
        }
        String platform = platformDir(osName);
        for (String libName : platformLibNames(osName)) {
            String resourcePath = RESOURCE_ROOT + "/" + platform + "/" + libName;
            byte[] bytes = readBundledResource(resourcePath, jarFile);
            if (bytes == null || bytes.length == 0) {
                continue;
            }
            String sha256 = sha256Hex(bytes);
            Path dir = gameDir.resolve(EXTRACT_DIR).resolve(sha256.substring(0, 12));
            Path target = dir.resolve(libName);
            Files.createDirectories(dir);
            boolean reused = isSameContent(target, sha256);
            if (!reused) {
                writeAtomically(target, bytes);
                log("已从 " + (jarFile == null ? "<classpath>" : jarFile.getName()) + " 提取内嵌原生库 -> "
                        + target.toAbsolutePath() + " (sha256=" + sha256 + ")");
            } else {
                log("复用以提取的内嵌原生库 " + target.toAbsolutePath()
                        + " (sha256=" + sha256 + ")");
            }
            return new BundledLibrary(target.toFile(), reused, sha256);
        }
        return null;
    }

    /** 同 {@link #extractBundledLibrary(Path, File, String)}，操作系统用当前平台。 */
    public static BundledLibrary extractBundledLibrary(Path gameDir, File jarFile) throws IOException {
        return extractBundledLibrary(gameDir, jarFile, System.getProperty("os.name"));
    }

    /**
     * 生产入口：定位自身 jar → 提取内嵌原生库。**任何失败都只记日志并返回 {@code null}**，
     * 让调用方继续原有回退链（游戏目录 / 开发工具链 / java agent），绝不因为提取失败而中断。
     */
    public static File bundledLibrary(Path gameDir) {
        File self = locateSelfJar();
        try {
            BundledLibrary extracted = extractBundledLibrary(gameDir, self, System.getProperty("os.name"));
            if (extracted != null) {
                // 4-1 F6-lib：生产加载前的 LibGuard 判定（report 默认只计数/记录事件；我方 DLL 走 E5 白名单）。
                try {
                    cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport.Mode libMode =
                            cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport.policyMode(
                                    "libguard",
                                    cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport.Mode.REPORT);
                    cn.autoforged.star_sword_mod_1785589476.guard.LibGuard.Decision decision =
                            cn.autoforged.star_sword_mod_1785589476.guard.LibGuard.check(
                                    extracted.file.toPath(), libMode);
                    if (!decision.allowed()) {
                        log("[WARN] libguard 拒绝加载 " + extracted.file + " reason=" + decision.reason());
                        return null;
                    }
                } catch (Throwable ignored) {
                    // fail-open：判定异常不阻断自身原生库加载
                }
                return extracted.file;
            }
            if (self != null) {
                log("自身 jar 内没有当前平台的内嵌原生库（" + self.getName() + "），继续按目录搜索");
            }
            return null;
        } catch (Throwable t) {
            log("[WARN] 提取内嵌原生库失败：" + t + "；继续按目录搜索（分发形态需要 jar 内带 "
                    + RESOURCE_ROOT + "/" + platformDir(System.getProperty("os.name")) + "/<libname>）");
            return null;
        }
    }

    /**
     * 定位本模组自身 jar。
     *
     * <p>优先级：{@value #PROP_SELF_JAR} 显式路径 → {@code getProtectionDomain().getCodeSource()}
     * 的 {@code file:} URL。只接受"真实存在的普通文件"；开发态（code source 是
     * {@code build/classes} 目录）返回 {@code null}。**不校验扩展名**，因此大写 {@code .JAR} 也能命中。
     */
    public static File locateSelfJar() {
        File override = existingFile(System.getProperty(PROP_SELF_JAR));
        if (override != null) {
            return override;
        }
        try {
            ProtectionDomain domain = NativeChannel.class.getProtectionDomain();
            CodeSource codeSource = domain == null ? null : domain.getCodeSource();
            URL location = codeSource == null ? null : codeSource.getLocation();
            if (location == null || !"file".equalsIgnoreCase(location.getProtocol())) {
                return null;
            }
            Path path = Path.of(location.toURI());
            return Files.isRegularFile(path) ? path.toFile() : null;
        } catch (Throwable ignored) {
            // code source 不可用/被限制：交给 classloader 资源兜底
            return null;
        }
    }

    /** 读 jar 内资源：先 {@code JarFile}，再 classloader；都没有返回 {@code null}。 */
    private static byte[] readBundledResource(String resourcePath, File jarFile) throws IOException {
        if (jarFile != null && jarFile.isFile()) {
            try (JarFile jar = new JarFile(jarFile)) {
                JarEntry entry = jar.getJarEntry(resourcePath);
                if (entry != null) {
                    try (InputStream in = jar.getInputStream(entry)) {
                        return in.readAllBytes();
                    }
                }
            } catch (IOException e) {
                // 不是合法 jar / 被占用：退回 classloader 资源（仍可能从 Forge 的文件系统读到）
                log("[WARN] 无法按 jar 读取 " + jarFile + "（" + e.getMessage()
                        + "），改用 classloader 资源 " + resourcePath);
            }
        }
        try (InputStream in = NativeChannel.class.getResourceAsStream("/" + resourcePath)) {
            return in == null ? null : in.readAllBytes();
        }
    }

    /** 目标文件是否已存在且内容哈希与资源一致。 */
    private static boolean isSameContent(Path target, String expectedSha256) {
        if (!Files.isRegularFile(target)) {
            return false;
        }
        try {
            return expectedSha256.equals(sha256Hex(Files.readAllBytes(target)));
        } catch (IOException ignored) {
            return false;
        }
    }

    /** 先写同目录 {@code .tmp}，再原子 rename 到目标（不支持 ATOMIC_MOVE 时普通 move）。 */
    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path dir = target.toAbsolutePath().getParent();
        Path tmp = Files.createTempFile(dir, target.getFileName().toString(), ".tmp");
        try {
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // 残留 .tmp 无害，下次同前缀的临时文件会被清理
            }
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 提取/查找的日志（纯 JDK；不依赖 Minecraft 的日志实现）。 */
    private static void log(String message) {
        System.out.println("[NativeChannel] " + message);
    }

    /**
     * 找到原生库文件；找不到返回 {@code null}。
     *
     * <p>只做"存在 + 是普通文件"的判断，不检查符号/架构（加载失败会在 helper 日志里说清）。
     */
    public static File findLibrary(Path gameDir) {
        // 1) 显式文件路径
        File explicit = existingFile(AgentConfig.get(PROP_LIB));
        if (explicit != null) {
            return explicit;
        }
        explicit = existingFile(System.getenv(ENV_LIB));
        if (explicit != null) {
            return explicit;
        }
        // 1b) 显式配置了路径但文件不存在：**不要**静默改用内嵌/搜索到的另一份。
        //     否则"路径写错/文件被删"会被伪装成"加载成功"，A4 的"不存在"就永远报不出来。
        //     交给 PocAgentBootstrap 用 configuredLibraryPath() 进阶梯真实尝试一次。
        if (configuredLibraryPath() != null) {
            return null;
        }
        // 2) 显式目录（运行者覆盖：优先级高于分发内嵌库）
        File inExplicitDir = findLibraryIn(explicitDirs());
        if (inExplicitDir != null) {
            return inExplicitDir;
        }
        // 3) jar 内嵌资源（分发形态：DLL 打进 jar，运行时自提取）
        File bundled = bundledLibrary(gameDir);
        if (bundled != null) {
            return bundled;
        }
        // 4) 其余目录（游戏目录 / 开发工具链 / 本机工具链输出）
        return findLibraryIn(remainingDirs(gameDir));
    }

    /** 在给定目录列表里找当前平台的原生库（测试用入口，不读系统属性）。 */
    public static File findLibraryIn(List<Path> dirs) {
        if (dirs == null) {
            return null;
        }
        for (Path dir : dirs) {
            if (dir == null) {
                continue;
            }
            for (String name : platformLibNames()) {
                try {
                    Path candidate = dir.resolve(name);
                    if (Files.isRegularFile(candidate)) {
                        return candidate.toFile();
                    }
                } catch (Throwable ignored) {
                    // 非法路径：跳过
                }
            }
        }
        return null;
    }

    /** 原生库搜索目录（按优先级；可能含重复/不存在的目录，调用方自己判存在）。 */
    public static List<Path> searchDirs(Path gameDir) {
        List<Path> dirs = explicitDirs();
        dirs.addAll(remainingDirs(gameDir));
        return dirs;
    }

    /** 运行者显式指定的搜索目录（{@code star_sword.native.dir} / 环境变量），优先级最高。 */
    private static List<Path> explicitDirs() {
        List<Path> dirs = new ArrayList<>(2);
        addDir(dirs, AgentConfig.get(PROP_DIR));
        addDir(dirs, System.getenv(ENV_DIR));
        return dirs;
    }

    /** 其余搜索目录：游戏目录、开发工具链路径、本机原生工具链输出（内嵌库提取在它们之前）。 */
    private static List<Path> remainingDirs(Path gameDir) {
        List<Path> dirs = new ArrayList<>();
        Path root = gameDir;
        if (root != null) {
            dirs.add(root.resolve("mods").resolve("star_sword_native"));
            dirs.add(root.resolve("config").resolve("star_sword").resolve("native"));
            dirs.add(root.resolve("star_sword_native"));
        }
        String cwd = System.getProperty("user.dir");
        if (cwd != null && !cwd.isBlank()) {
            Path base = Path.of(cwd).resolve("native").resolve("starsword_jvmti");
            dirs.add(base.resolve("build"));
            dirs.add(base.resolve("build").resolve("Release"));
            dirs.add(base.resolve("build").resolve("Debug"));
            dirs.add(base);
        }
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            // 可选：本机原生工具链的输出目录（开发便利，不参与发布）
            dirs.add(Path.of(localAppData).resolve("native-toolchain").resolve("out")
                    .resolve("starsword_jvmti"));
        }
        return dirs;
    }

    /**
     * 默认的 native agent options：独立日志（{@code logs/star_sword_jvmti.log}）+ 运行者追加项。
     *
     * <p>不预置任何采样前缀 / 补丁目录——那些属于运行者的目标声明，必须显式提供。
     */
    public static String defaultNativeOptions(Path gameDir, String extra) {
        StringBuilder sb = new StringBuilder();
        Path logDir = gameDir != null ? gameDir.resolve("logs") : Path.of("logs");
        sb.append("log=").append(logDir.resolve(NATIVE_LOG_NAME).toAbsolutePath());
        // policy 的 attachguard 接线（运行期 fallback 通道也必须与启动期/编辑器一致）：
        // 读实际生效 policy.json（mods/config 兼容 override 优先）；缺失/损坏一律回落 block。
        Path game = gameDir == null
                ? cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore.resolveGameDir()
                : gameDir.toAbsolutePath().normalize();
        Path configDir = game.resolve("config").resolve("star_sword");
        Path policyFile = configDir.resolve("policy.json");
        try {
            String dirOverride = System.getProperty(
                    cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore.DIR_PROPERTY);
            if (dirOverride != null && !dirOverride.isBlank()) {
                policyFile = Path.of(dirOverride.trim()).toAbsolutePath().normalize()
                        .resolve("policy.json");
            } else {
                Path modsPolicy = cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore
                        .policyFileInModsDir(cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore
                                .modsDir(game));
                if (Files.isRegularFile(modsPolicy)) {
                    policyFile = modsPolicy;
                }
            }
        } catch (RuntimeException ignored) {
            // 路径解析失败保留 gameDir/config/star_sword/policy.json，下面按缺失回落 block
        }
        String attachguard = "block";
        String attachguardSource = "default";
        try {
            cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore store =
                    new cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore(
                            configDir, policyFile);
            cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore.LoadResult loaded =
                    store.load();
            String value = loaded.resolved() == null ? ""
                    : loaded.resolved().value("attachguard");
            if ("off".equals(value) || "audit".equals(value) || "log".equals(value)
                    || "block".equals(value)) {
                attachguard = value;
                if (!loaded.invalid() && !loaded.missing() && loaded.sourceExists()) {
                    attachguardSource = "policy";
                }
            }
        } catch (Throwable ignored) {
            // 任何失败都按默认 block 处理（绝不把 policy 失败当 off）
        }
        sb.append(",attachguard=").append(attachguard);
        sb.append(",attachguardsource=").append(attachguardSource);
        if (extra != null && !extra.isBlank()) {
            sb.append(',').append(extra.trim());
        }
        return sb.toString();
    }

    /**
     * Java agent options：<b>格式的唯一来源</b>（{@link PocAgentBootstrap} 运行时附加与
     * {@code tools/gen-launch-args.ps1} 启动期参数都用这一个方法拼，禁止在别处再写一套）。
     *
     * <p>顺序固定为 {@code mode -> targets -> mapping -> nativeattach -> watchdog -> watchdogprobe}，
     * 空值项整段省略（与旧版 PocAgentBootstrap 的输出逐字节一致）。
     *
     * @param mode          {@code bridge}（默认）/ {@code probe} / {@code guard} / {@code patch} / {@code native}
     * @param targets       逗号分隔的目标类；空 = agent 内置默认
     * @param mapping       离线 named→SRG 表路径；空 = 内置表
     * @param watchdog      修复间隔秒；空 = {@value #DEFAULT_WATCHDOG_SECONDS}
     * @param watchdogprobe 探针周期毫秒；空 = {@value #DEFAULT_WATCHDOG_PROBE_MILLIS}
     * @param nativeattach  启动期 native 早附加（{@code auto} / {@code off} / DLL 路径）；空 = 不传该参数
     */
    public static String javaAgentOptions(String mode, String targets, String mapping,
                                          String watchdog, String watchdogprobe, String nativeattach) {
        StringBuilder options = new StringBuilder();
        options.append("mode=").append(mode == null || mode.isBlank() ? "bridge" : mode.trim());
        if (targets != null && !targets.isBlank()) {
            options.append(",targets=").append(targets.trim());
        }
        if (mapping != null && !mapping.isBlank()) {
            options.append(",mapping=").append(mapping.trim());
        }
        if (nativeattach != null && !nativeattach.isBlank()) {
            options.append(",nativeattach=").append(nativeattach.trim());
        }
        options.append(",watchdog=").append(watchdog == null || watchdog.isBlank()
                ? DEFAULT_WATCHDOG_SECONDS : watchdog.trim());
        options.append(",watchdogprobe=").append(watchdogprobe == null || watchdogprobe.isBlank()
                ? DEFAULT_WATCHDOG_PROBE_MILLIS : watchdogprobe.trim());
        return options.toString();
    }

    /**
     * 运行者显式配置的原生库路径——<b>即使文件不存在也返回</b>（绝对化）。
     *
     * <p>与 {@link #findLibrary(Path)} 的分工：search 只认"存在的文件"；显式配置了路径却不存在时，
     * {@link PocAgentBootstrap} 会把它送进进场阶梯（tier 1/2）真实尝试一次，让失败原因可区分
     * （{@code NATIVE_LIB_NOT_FOUND} vs {@code BLOCKED_BY_JVMVE}），而不是在选通道阶段就吞掉。
     *
     * @return 显式路径（{@code null} = 没有配置）
     */
    public static File configuredLibraryPath() {
        String raw = AgentConfig.get(PROP_LIB);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(ENV_LIB);
        }
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new File(raw.trim()).getAbsoluteFile();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 当前 JVM 的启动期进场识别（读 {@code RuntimeMXBean.getInputArguments()}）。 */
    public static StartupEntry startupEntry() {
        try {
            return detectStartup(ManagementFactory.getRuntimeMXBean().getInputArguments());
        } catch (Throwable ignored) {
            // 极早期/受限运行时拿不到 input arguments：按"没有启动期进场"处理（UNKNOWN 兜底）。
            return NO_STARTUP_ENTRY;
        }
    }

    /**
     * 纯函数：从 JVM 输入参数里识别我方启动期进场（不启动进程、不读文件系统）。
     *
     * <p>只匹配"我方"路径：{@code -javaagent:} 的文件名含 {@value #AGENT_JAR_PREFIX}；
     * {@code -agentpath:} 的路径含 {@value #LIB_BASE}。别的模组的启动参数一律不认，避免把
     * 别人的进场方式当成我方进场（对方也只拦运行期 attach，不会拦启动参数）。
     */
    public static StartupEntry detectStartup(List<String> jvmArgs) {
        boolean javaAgent = false;
        boolean nativeAgentpath = false;
        if (jvmArgs == null) {
            return NO_STARTUP_ENTRY;
        }
        for (String raw : jvmArgs) {
            if (raw == null) {
                continue;
            }
            String arg = raw.trim();
            if (arg.regionMatches(true, 0, "-javaagent:", 0, 11)) {
                String rest = arg.substring(11);
                int eq = rest.indexOf('=');
                String path = eq < 0 ? rest : rest.substring(0, eq);
                String options = eq < 0 ? "" : rest.substring(eq + 1);
                if (looksLikeOurAgentJar(path)) {
                    javaAgent = true;
                    if (requestsNativeAttach(options)) {
                        nativeAgentpath = true;
                    }
                }
            } else if (arg.regionMatches(true, 0, "-agentpath:", 0, 11)) {
                String rest = arg.substring(11);
                int eq = rest.indexOf('=');
                String path = eq < 0 ? rest : rest.substring(0, eq);
                if (looksLikeOurNativeLib(path)) {
                    nativeAgentpath = true;
                }
            }
        }
        return new StartupEntry(javaAgent, nativeAgentpath);
    }

    private static boolean looksLikeOurAgentJar(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String name = path.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        String base = (slash >= 0 ? name.substring(slash + 1) : name).toLowerCase(Locale.ROOT);
        return base.contains(AGENT_JAR_PREFIX) && base.endsWith(".jar");
    }

    private static boolean looksLikeOurNativeLib(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String lower = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        return lower.contains(LIB_BASE) || lower.contains("star_sword_jvmti");
    }

    /** {@code nativeattach=auto|<dll>} 视为启动期 native；缺省/off/none 不算。 */
    private static boolean requestsNativeAttach(String options) {
        if (options == null || options.isBlank()) {
            return false;
        }
        for (String segment : options.split("[,;]")) {
            String trimmed = segment.trim();
            if (!trimmed.toLowerCase(Locale.ROOT).startsWith("nativeattach=")) {
                continue;
            }
            String value = trimmed.substring("nativeattach=".length()).trim();
            if (value.isEmpty()) {
                continue;
            }
            String lower = value.toLowerCase(Locale.ROOT);
            return !("off".equals(lower) || "none".equals(lower) || "0".equals(lower)
                    || "false".equals(lower));
        }
        return false;
    }

    /**
     * helper 的 jcmd 回退命令行（tier 6）：
     * {@code <jcmd> <pid> JVMTI.agent_load <dll> [options]}。
     *
     * @param jcmdExe jcmd 可执行文件（当前 JDK 的 {@code bin/jcmd}）
     */
    public static List<String> jcmdCommand(String jcmdExe, long pid, File lib, String options) {
        List<String> command = new ArrayList<>();
        command.add(jcmdExe);
        command.add(Long.toString(pid));
        command.add("JVMTI.agent_load");
        command.add(lib.getAbsolutePath());
        if (options != null && !options.isBlank()) {
            command.add(options);
        }
        return command;
    }

    /**
     * 工具入口：打印与运行时<b>完全一致</b>的 options 字符串，供
     * {@code tools/gen-launch-args.ps1} 生成启动期参数（只输出到 stdout，不写文件）。
     *
     * <pre>
     * java -cp &lt;mod jar&gt; ...NativeChannel --emit-options --game-dir &lt;dir&gt;
     *      [--native-extra "k=v,k2=v2"] [--mode bridge] [--targets a.b.C]
     *      [--mapping &lt;tsrg&gt;] [--watchdog 15] [--watchdogprobe 1500]
     *      [--nativeattach auto|off|&lt;dll&gt;]
     * </pre>
     *
     * <p>输出两行：{@code native.options=...} 与 {@code java.options=...}。运行期从不调用本方法。
     */
    public static void main(String[] args) {
        Path gameDir = null;
        String nativeExtra = null;
        String mode = null;
        String targets = null;
        String mapping = null;
        String watchdog = null;
        String probe = null;
        String nativeattach = null;
        boolean emit = false;
        for (int i = 0; i < args.length; i++) {
            String key = args[i];
            if (key == null) {
                continue;
            }
            if ("--emit-options".equals(key)) {
                emit = true;
                continue;
            }
            if (i + 1 >= args.length) {
                break;
            }
            String value = args[++i];
            if (value != null && value.startsWith("--")) {
                // 缺值：下一个 token 已经是另一个开关，不能把它吞成值（会造成参数串整体错位）。
                i--;
                continue;
            }
            switch (key) {
                case "--game-dir" -> gameDir = Path.of(value);
                case "--native-extra" -> nativeExtra = value;
                case "--mode" -> mode = value;
                case "--targets" -> targets = value;
                case "--mapping" -> mapping = value;
                case "--watchdog" -> watchdog = value;
                case "--watchdogprobe" -> probe = value;
                case "--nativeattach" -> nativeattach = value;
                default -> {
                    // 未知参数：跳过其值，保持工具可扩展
                }
            }
        }
        if (!emit) {
            System.out.println("usage: NativeChannel --emit-options --game-dir <dir> "
                    + "[--native-extra <opts>] [--mode <mode>] [--targets <a.b.C>] "
                    + "[--mapping <tsrg>] [--watchdog <s>] [--watchdogprobe <ms>] "
                    + "[--nativeattach auto|off|<dll>]");
            return;
        }
        if (gameDir == null) {
            gameDir = Path.of(System.getProperty("user.dir", "."));
        }
        System.out.println("native.options=" + defaultNativeOptions(gameDir, nativeExtra));
        System.out.println("java.options=" + javaAgentOptions(mode, targets, mapping,
                watchdog, probe, nativeattach));
    }

    /** helper 的 native 模式命令行：{@code <pid> --lib <file> --lib-options <options>}。 */
    public static List<String> nativeAttacherCommand(String javaExe, File agentJar, long pid,
                                                     File lib, String libOptions) {
        List<String> command = new ArrayList<>();
        command.add(javaExe);
        command.add("-cp");
        command.add(agentJar.getAbsolutePath());
        command.add(ATTACHER_CLASS);
        command.add(Long.toString(pid));
        command.add("--lib");
        command.add(lib.getAbsolutePath());
        command.add("--lib-options");
        command.add(libOptions == null ? "" : libOptions);
        return command;
    }

    /** helper 的 java agent 模式命令行（与旧版一致）：{@code <pid> <agentJar> <options>}。 */
    public static List<String> javaAttacherCommand(String javaExe, File helperJar, long pid,
                                                   String agentOptions) {
        List<String> command = new ArrayList<>();
        command.add(javaExe);
        command.add("-cp");
        command.add(helperJar.getAbsolutePath());
        command.add(ATTACHER_CLASS);
        command.add(Long.toString(pid));
        command.add(helperJar.getAbsolutePath());
        command.add(agentOptions == null ? "" : agentOptions);
        return command;
    }

    private static void addDir(List<Path> dirs, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            dirs.add(Path.of(raw.trim()));
        } catch (Throwable ignored) {
            // 非法路径：跳过
        }
    }

    private static File existingFile(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            File file = new File(raw.trim());
            return file.isFile() ? file.getAbsoluteFile() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
