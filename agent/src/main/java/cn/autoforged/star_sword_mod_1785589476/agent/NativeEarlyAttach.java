package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Optional {@code nativeattach=...} premain feature: spawn the attach helper so the native (JVMTI)
 * agent is loaded at the <b>earliest possible</b> moment, before ModLauncher / any mod class loads.
 *
 * <p><b>Why a helper process instead of attaching in-process:</b> a JVM may not attach to itself
 * unless started with {@code -Djdk.attach.allowAttachSelf=true}, and a mod cannot add JVM arguments
 * to the launcher. {@link Attacher} (already the agent jar's {@code Main-Class}) is the proven path:
 * {@code java -cp <agent.jar> ...Attacher <pid> --lib <dll> --lib-options <opts>}.
 *
 * <p><b>Why native at all:</b> replacing a class inside the java agent's {@code ClassFileTransformer}
 * chain does not reliably survive for classes that another party rewrites later; the native JVMTI
 * {@code ClassFileLoadHook} path is what was measured to work for those. This feature therefore only
 * provides the earliest <em>trigger point</em>; the actual patching is done by the native agent with
 * its own (identical) {@code patchdir} contract.
 *
 * <p><b>DLL lookup order</b> ({@code nativeattach=auto}):
 * <ol>
 *   <li>explicit path in the option itself ({@code nativeattach=C:/path/starsword_jvmti.dll});</li>
 *   <li>{@code config/star_sword/agent.properties} -&gt; {@code star_sword.native.lib};</li>
 *   <li>{@code config/star_sword/agent.properties} -&gt; {@code star_sword.native.dir} (first
 *       {@code starsword_jvmti*.dll} in that directory);</li>
 *   <li>{@code mods/star_sword_mod-*.JAR} (zip) -&gt; embedded
 *       {@code starsword/native/win-x64/starsword_jvmti.dll}, extracted to
 *       {@code config/star_sword/premain/native/<sha12>/starsword_jvmti.dll} (the game dir is the
 *       JVM working directory, so this is launcher-layout agnostic).</li>
 * </ol>
 * The config file is parsed here with a minimal {@code key=value} reader on purpose: the agent jar
 * is loaded by the system class loader and must not touch mod-side classes.
 *
 * <p><b>Options precedence</b>: agent option {@code libOptions=...} (single token; agent options are
 * comma separated) &gt; config {@code star_sword.native.options} &gt; default
 * {@code log=<cwd>/logs/star_sword_jvmti.log}. Use the config file for multi-option strings.
 *
 * <p><b>Safety rules</b> (this runs inside {@code premain}; a hang or an exception here would break
 * the whole JVM startup, so every step is best-effort):
 * <ul>
 *   <li>never throws — all failures are logged as {@code premain.native.disabled} /
 *       {@code premain.native.failed} and premain continues;</li>
 *   <li>the spawned helper gets a <b>cleaned environment</b> ({@code JAVA_TOOL_OPTIONS} /
 *       {@code _JAVA_OPTIONS} / {@code JDK_JAVA_OPTIONS} removed) so it can never re-load this
 *       agent and spawn a helper of its own (that recursion was measured on a real client);</li>
 *   <li>the helper JVM gets explicit small memory flags ({@link #HELPER_JVM_ARGS}) and the marker
 *       property {@link #HELPER_PROP} (second recursion guard);</li>
 *   <li>the helper runs asynchronously in a daemon thread with a hard timeout; one retry on a
 *       failed attempt, so startup is not delayed and a broken helper can never keep the JVM alive;</li>
 *   <li>no application classes are loaded; the DLL extraction uses only {@code java.nio} /
 *       {@code java.util.zip}.</li>
 * </ul>
 *
 * <p><b>Log lines</b> (stable, greppable; asserted by
 * {@code agent/selftest/premain-nativeattach-selftest.ps1}):
 * <pre>
 *   premain.native.locate source=explicit|configLib|configDir|modsJar file=... sha12=...
 *   premain.native.extract sha12=... file=... bytes=N
 *   premain.native.helperEnv javaToolOptions=cleared removed=0|1
 *   premain.native.start pid=... dllSha12=... attachTimeoutMs=... attempt=N helperLog=...
 *   premain.native.retry attempt=N exit=... waitMs=... tookMs=...
 *   premain.native.spawned exit=0 tookMs=N attempt=N
 *   premain.native.failed exit=N|timeout|spawnError ... helperLog=...
 *   premain.native.disabled reason=...
 * </pre>
 */
public final class NativeEarlyAttach {

    /** 相对"游戏目录"（= JVM 工作目录）的配置路径，与 mod 侧 AgentConfig 读的是同一个文件。 */
    static final String CONFIG_FILE = "config/star_sword/agent.properties";

    /** 原生库显式路径（与 {@code NativeChannel.PROP_LIB} 同名，但这里独立解析）。 */
    static final String PROP_LIB = "star_sword.native.lib";
    /** 原生库搜索目录。 */
    static final String PROP_DIR = "star_sword.native.dir";
    /** 追加给原生 agent 的 options。 */
    static final String PROP_OPTIONS = "star_sword.native.options";

    /** 模组根目录（相对工作目录）。 */
    static final String MODS_DIR = "mods";
    /** 分发形态的模组 jar 名前缀（大小写不敏感匹配）。 */
    static final String MOD_JAR_PREFIX = "star_sword_mod-";
    /** jar 内嵌原生库资源路径。 */
    static final String EMBEDDED_LIB_ENTRY = "starsword/native/win-x64/starsword_jvmti.dll";
    /** 提取目录（相对工作目录）。 */
    static final String EXTRACT_DIR = "config/star_sword/premain/native";
    /** 提取出来的库文件名。 */
    static final String EXTRACT_LIB_NAME = "starsword_jvmti.dll";

    /** helper 入口类（在本 agent jar 里；用字面量避免 premain 里提前初始化它的静态状态）。 */
    static final String ATTACHER_CLASS =
            "cn.autoforged.star_sword_mod_1785589476.agent.Attacher";

    /**
     * helper 标记系统属性：spawn 出来的 helper JVM 带 {@code -Dstar_sword.premain.helper=true}。
     *
     * <p>这是防递归的<b>第二道</b>保险（第一道是 spawn 时清掉 {@code JAVA_TOOL_OPTIONS} 等环境变量）：
     * 即使 helper 因某种原因仍加载了本 agent，premain 看到这个属性就直接跳过 nativeattach，
     * 不会再 spawn 下一层。helper 的 pid 也不能被当成"游戏 JVM"去 attach。
     */
    static final String HELPER_PROP = "star_sword.premain.helper";

    /** 会被子 JVM 自动消费、导致 helper 再跑一遍本 agent 的环境变量（spawn 前必须移除）。 */
    static final String[] INHERITED_JVM_OPTION_ENV = {
            "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"
    };

    /**
     * helper JVM 的显式小内存参数：helper 只做一次 attach（加载 jdk.attach + DLL），
     * 不需要游戏那套堆。默认堆会让 spawn 的 JVM 预留大块虚拟地址空间，和 Xmx 很大的游戏 JVM
     * 叠加时可能触发原生 mmap 失败（真机踩过），所以这里给固定的小值。
     */
    static final String[] HELPER_JVM_ARGS = {
            "-Xms16m", "-Xmx64m", "-XX:MaxMetaspaceSize=96m", "-XX:ReservedCodeCacheSize=32m"
    };

    /** helper 硬超时：attach 正常 1~3s；超过这个时间强杀，绝不拖住启动。 */
    static final long ATTACH_TIMEOUT_MS = 15_000L;

    /** 首次 attach 失败（非 spawnError）后重试一次；重试前等待时间。 */
    static final int MAX_ATTEMPTS = 2;

    /** 重试间隔。 */
    static final long RETRY_DELAY_MS = 500L;

    /** 只有第一个请求生效（premain + agentmain 双入口时避免起两个 helper）。 */
    private static final AtomicBoolean STARTED = new AtomicBoolean();

    private NativeEarlyAttach() {
    }

    /**
     * 处理 {@code nativeattach=...}：未传该参数 = 不做任何事、不写任何日志（行为与旧版完全一致）。
     *
     * @param request          {@code nativeattach} 的原始值（{@code null} = 未传）
     * @param libOptionsOption {@code libOptions=} 的原始值（可空）
     */
    public static void startIfRequested(String request, String libOptionsOption) {
        if (request == null) {
            return;
        }
        try {
            // 防递归第二道保险：本 JVM 是 nativeattach spawn 出来的 helper 时，绝不再 spawn 下一层。
            if (isHelperProcess()) {
                AgentLog.infoAlways("premain.native.disabled reason=helperProcess");
                return;
            }
            String value = request.trim();
            if (value.isEmpty()) {
                AgentLog.infoAlways("premain.native.disabled reason=emptyValue");
                return;
            }
            String lower = value.toLowerCase(Locale.ROOT);
            if ("off".equals(lower) || "false".equals(lower) || "0".equals(lower)
                    || "no".equals(lower) || "none".equals(lower) || "disabled".equals(lower)) {
                AgentLog.infoAlways("premain.native.disabled reason=disabledByOption");
                return;
            }
            if (!STARTED.compareAndSet(false, true)) {
                AgentLog.infoAlways("premain.native.disabled reason=alreadyStarted");
                return;
            }
            doStart(value, libOptionsOption);
        } catch (Throwable t) {
            // premain 里任何异常都不允许影响启动：统一吞掉并记一条。
            try {
                AgentLog.warn("premain.native.failed exit=spawnError error=" + t);
            } catch (Throwable ignored) {
                // 日志失败也不能抛
            }
        }
    }

    // ------------------------------------------------------------------
    // main flow
    // ------------------------------------------------------------------

    private static void doStart(String request, String libOptionsOption) {
        Path cwd = workingDirectory();
        Map<String, String> config = loadConfig(cwd.resolve(CONFIG_FILE));

        Path dll;
        String source;
        String explicit = explicitPath(request);
        if (explicit != null) {
            Path candidate = resolveAgainst(cwd, explicit);
            if (!Files.isRegularFile(candidate)) {
                disabled("explicitLibNotFound", "path=" + candidate);
                return;
            }
            dll = candidate;
            source = "explicit";
        } else {
            dll = fromConfigLib(cwd, config);
            source = "configLib";
            if (dll == null) {
                dll = fromConfigDir(config);
                source = "configDir";
            }
            if (dll == null) {
                dll = fromModsJar(cwd);
                source = "modsJar";
            }
            if (dll == null) {
                disabled("libNotFound", "cwd=" + cwd);
                return;
            }
        }
        Path absoluteDll = dll.toAbsolutePath().normalize();
        String dllSha = PatchDirTransformer.sha256Hex(readAll(absoluteDll));
        String dllSha12 = shortSha(dllSha);
        AgentLog.infoAlways("premain.native.locate source=" + source
                + " file=" + absoluteDll + " sha12=" + dllSha12);

        Path agentJar = agentJarPath();
        if (agentJar == null) {
            disabled("noAgentJar", "hint=run-from-jar");
            return;
        }
        Path javaExe = javaExecutable();
        if (javaExe == null) {
            disabled("noJavaExe", "javaHome=" + System.getProperty("java.home"));
            return;
        }
        String options = resolveOptions(cwd, config, libOptionsOption);
        Path helperLog = cwd.resolve("logs").resolve("premain-attacher.log");
        try {
            Files.createDirectories(helperLog.getParent());
        } catch (Throwable t) {
            disabled("logsDirUnwritable", "path=" + helperLog.getParent() + " error=" + t);
            return;
        }

        long pid = ProcessHandle.current().pid();
        List<String> command = buildHelperCommand(javaExe, agentJar, pid, absoluteDll, options);

        // attempt 1 在 premain 线程里同步 spawn（最早进场）；等待与重试都在 daemon 线程里做。
        Process first = spawnHelper(command, cwd, helperLog, pid, dllSha12, 1);
        if (first == null) {
            return;
        }
        Thread worker = new Thread(
                () -> waitAndRetry(first, command, cwd, helperLog, pid, dllSha12),
                "ss-premain-native-attach");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * helper 命令行：
     * {@code <java> <小内存参数> -Dstar_sword.premain.helper=true -cp <agent jar> Attacher <pid>
     * --lib <dll> --lib-options <opts>}。
     */
    private static List<String> buildHelperCommand(Path javaExe, Path agentJar, long pid,
                                                  Path dll, String options) {
        List<String> command = new ArrayList<>();
        command.add(javaExe.toString());
        for (String arg : HELPER_JVM_ARGS) {
            command.add(arg);
        }
        command.add("-D" + HELPER_PROP + "=true");
        command.add("-cp");
        command.add(agentJar.toString());
        command.add(ATTACHER_CLASS);
        command.add(Long.toString(pid));
        command.add("--lib");
        command.add(dll.toString());
        command.add("--lib-options");
        command.add(options);
        return command;
    }

    /**
     * spawn 一个 helper 进程（attempt=1 在 premain 线程，attempt=2 在 daemon 线程）。
     *
     * <p>关键：<b>移除继承的 JVM options 环境变量</b>（{@code JAVA_TOOL_OPTIONS} / {@code _JAVA_OPTIONS}
     * / {@code JDK_JAVA_OPTIONS}）。游戏由启动器设置 {@code JAVA_TOOL_OPTIONS=-javaagent:...} 时，
     * 子进程默认继承它 → helper JVM 又跑一遍本 agent 的 premain → 再 spawn 下一层（递归），
     * 且 helper 里的 pid 是 helper 自己，native 就 attach 到错误的 JVM。其余环境变量保留。
     *
     * @return 启动成功的进程；spawnError 返回 {@code null}（已记日志，按设计不重试）
     */
    private static Process spawnHelper(List<String> command, Path cwd, Path helperLog,
                                       long targetPid, String dllSha12, int attempt) {
        Path logFile = helperLogFile(helperLog, attempt);
        boolean cleared = false;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(cwd.toFile());
            builder.redirectErrorStream(true);
            builder.redirectOutput(logFile.toFile());
            Map<String, String> environment = builder.environment();
            for (String name : INHERITED_JVM_OPTION_ENV) {
                cleared |= environment.remove(name) != null;
            }
            if (attempt == 1) {
                AgentLog.infoAlways("premain.native.helperEnv javaToolOptions=cleared"
                        + " removed=" + (cleared ? 1 : 0));
            }
            AgentLog.infoAlways("premain.native.start pid=" + targetPid + " dllSha12=" + dllSha12
                    + " attachTimeoutMs=" + ATTACH_TIMEOUT_MS + " attempt=" + attempt
                    + " helperLog=" + logFile);
            return builder.start();
        } catch (Throwable t) {
            AgentLog.infoAlways("premain.native.failed exit=spawnError attempt=" + attempt
                    + " error=" + t);
            return null;
        }
    }

    /**
     * 异步等待/重试：单次失败（超时或非 0 退出）后等待 {@link #RETRY_DELAY_MS} 再 spawn 一次；
     * 仍失败则最终记 {@code premain.native.failed}。成功/失败都只写日志，不抛异常。
     */
    private static void waitAndRetry(Process first, List<String> command, Path cwd,
                                     Path helperLog, long targetPid, String dllSha12) {
        Process current = first;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            long started = System.nanoTime();
            boolean finished;
            try {
                finished = current.waitFor(ATTACH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            long tookMillis = (System.nanoTime() - started) / 1_000_000L;
            Path logFile = helperLogFile(helperLog, attempt);
            String failure;
            if (!finished) {
                try {
                    current.destroyForcibly();
                } catch (Throwable ignored) {
                    // best effort
                }
                failure = "timeout";
            } else {
                int exit = exitCode(current);
                if (exit == 0) {
                    AgentLog.infoAlways("premain.native.spawned exit=0 tookMs=" + tookMillis
                            + " attempt=" + attempt);
                    return;
                }
                failure = Integer.toString(exit);
            }
            if (attempt >= MAX_ATTEMPTS) {
                AgentLog.infoAlways("premain.native.failed exit=" + failure + " tookMs=" + tookMillis
                        + " attempt=" + attempt + " attempts=" + MAX_ATTEMPTS
                        + " helperLog=" + logFile);
                return;
            }
            AgentLog.infoAlways("premain.native.retry attempt=" + attempt + " exit=" + failure
                    + " waitMs=" + RETRY_DELAY_MS + " tookMs=" + tookMillis);
            try {
                Thread.sleep(RETRY_DELAY_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            current = spawnHelper(command, cwd, helperLog, targetPid, dllSha12, attempt + 1);
            if (current == null) {
                return; // spawnError 已记日志；按设计不再重试
            }
        }
    }

    private static int exitCode(Process process) {
        try {
            return process.exitValue();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** attempt 1 用 base 名字；重试写独立文件，避免覆盖 attempt 1 的 helper 日志。 */
    static Path helperLogFile(Path base, int attempt) {
        if (attempt <= 1 || base.getFileName() == null) {
            return base;
        }
        String name = base.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String suffixed = dot > 0
                ? name.substring(0, dot) + ".attempt" + attempt + name.substring(dot)
                : name + ".attempt" + attempt;
        Path parent = base.getParent();
        return parent == null ? Path.of(suffixed) : parent.resolve(suffixed);
    }

    // ------------------------------------------------------------------
    // DLL lookup
    // ------------------------------------------------------------------

    /** 显式路径：{@code auto/1/true/yes/on} 视为"自动定位"，其余任何非空值都当作路径。 */
    private static String explicitPath(String request) {
        String lower = request.toLowerCase(Locale.ROOT);
        if ("auto".equals(lower) || "1".equals(lower) || "true".equals(lower)
                || "yes".equals(lower) || "on".equals(lower)) {
            return null;
        }
        return request;
    }

    private static Path fromConfigLib(Path cwd, Map<String, String> config) {
        String raw = config.get(PROP_LIB);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            Path candidate = resolveAgainst(cwd, raw.trim());
            return Files.isRegularFile(candidate) ? candidate : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Path fromConfigDir(Map<String, String> config) {
        String raw = config.get(PROP_DIR);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            Path dir = Path.of(raw.trim()).toAbsolutePath().normalize();
            if (!Files.isDirectory(dir)) {
                return null;
            }
            List<Path> candidates = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
                for (Path path : stream) {
                    if (isNativeLibName(path.getFileName().toString()) && Files.isRegularFile(path)) {
                        candidates.add(path);
                    }
                }
            }
            if (candidates.isEmpty()) {
                return null;
            }
            Collections.sort(candidates);
            return candidates.get(0);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 从 {@code mods/star_sword_mod-*.JAR} 里提取内嵌原生库。
     *
     * <p>分发形态把 DLL 打进模组 jar；premain 早于 ModLauncher，拿不到 mod 的类加载器，
     * 所以直接按 zip 读资源（不需要也不应该加载模组类）。
     */
    private static Path fromModsJar(Path cwd) {
        Path mods = cwd.resolve(MODS_DIR);
        if (!Files.isDirectory(mods)) {
            return null;
        }
        List<Path> jars = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(mods)) {
            for (Path path : stream) {
                String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
                if (name.startsWith(MOD_JAR_PREFIX) && name.endsWith(".jar")
                        && Files.isRegularFile(path)) {
                    jars.add(path);
                }
            }
        } catch (Throwable t) {
            return null;
        }
        Collections.sort(jars);
        for (Path jar : jars) {
            Path extracted = extractFromJar(cwd, jar);
            if (extracted != null) {
                return extracted;
            }
        }
        return null;
    }

    private static Path extractFromJar(Path cwd, Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry(EMBEDDED_LIB_ENTRY);
            if (entry == null) {
                // 宽松匹配：任一以 starsword_jvmti.dll 结尾的资源（不绑定具体平台目录）。
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry candidate = entries.nextElement();
                    String name = candidate.getName().toLowerCase(Locale.ROOT);
                    if (name.endsWith("/" + EXTRACT_LIB_NAME) || name.equals(EXTRACT_LIB_NAME)) {
                        entry = candidate;
                        break;
                    }
                }
            }
            if (entry == null || entry.isDirectory()) {
                return null;
            }
            byte[] bytes;
            try (InputStream input = zip.getInputStream(entry)) {
                bytes = input.readAllBytes();
            }
            if (bytes.length == 0) {
                return null;
            }
            String sha = PatchDirTransformer.sha256Hex(bytes);
            String sha12 = shortSha(sha);
            Path dir = cwd.resolve(EXTRACT_DIR).resolve(sha12);
            Files.createDirectories(dir);
            Path target = dir.resolve(EXTRACT_LIB_NAME);
            boolean reuse = false;
            if (Files.isRegularFile(target)) {
                byte[] existing = Files.readAllBytes(target);
                reuse = existing.length == bytes.length && sha.equals(PatchDirTransformer.sha256Hex(existing));
            }
            if (!reuse) {
                Path temp = dir.resolve(EXTRACT_LIB_NAME + ".tmp-" + ProcessHandle.current().pid());
                Files.write(temp, bytes);
                try {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                } catch (Throwable t) {
                    Files.deleteIfExists(temp);
                    throw t;
                }
            }
            AgentLog.infoAlways("premain.native.extract sha12=" + sha12 + " file=" + target
                    + " bytes=" + bytes.length);
            return target;
        } catch (Throwable t) {
            AgentLog.warn("premain.native.extract.failed jar=" + jar + " error=" + t);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // options / config
    // ------------------------------------------------------------------

    /**
     * native agent options：显式 {@code libOptions=} &gt; config &gt; 默认独立日志。
     *
     * <p>注意 agent 参数是逗号分隔的 {@code key=value}，所以 {@code libOptions=} 只能承载
     * <b>单个</b>选项；多选项（如 {@code log=...,patchdir=...}）请写 config 文件。
     */
    private static String resolveOptions(Path cwd, Map<String, String> config, String fromAgentArg) {
        if (fromAgentArg != null && !fromAgentArg.isBlank()) {
            return fromAgentArg.trim();
        }
        String fromConfig = config.get(PROP_OPTIONS);
        if (fromConfig != null && !fromConfig.isBlank()) {
            return fromConfig.trim();
        }
        return "log=" + cwd.resolve("logs").resolve("star_sword_jvmti.log").toAbsolutePath();
    }

    /** 最小 {@code key=value} 解析：空行/`#`/`;` 整行注释忽略；最后一个值覆盖前面的。 */
    static Map<String, String> loadConfig(Path file) {
        Map<String, String> values = new LinkedHashMap<>();
        try {
            if (!Files.isRegularFile(file)) {
                return values;
            }
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) {
                    continue;
                }
                int split = trimmed.indexOf('=');
                if (split <= 0) {
                    continue;
                }
                values.put(trimmed.substring(0, split).trim(), trimmed.substring(split + 1).trim());
            }
        } catch (Throwable t) {
            // 配置读失败 = 没有配置；后续按"找不到库"的路径记 disabled。
        }
        return values;
    }

    // ------------------------------------------------------------------
    // small helpers
    // ------------------------------------------------------------------

    private static Path workingDirectory() {
        try {
            String cwd = System.getProperty("user.dir");
            if (cwd != null && !cwd.isBlank()) {
                return Path.of(cwd).toAbsolutePath().normalize();
            }
        } catch (Throwable ignored) {
            // fall through
        }
        return Path.of(".").toAbsolutePath().normalize();
    }

    /**
     * 本 JVM 是否由 nativeattach spawn 出来的 helper（防递归第二道保险）。
     *
     * <p>helper 命令行里带 {@code -Dstar_sword.premain.helper=true}；如果 helper 因任何原因仍加载了
     * 本 agent，premain 命中这个属性就跳过 nativeattach，避免"helper 再 spawn helper"的递归链。
     */
    static boolean isHelperProcess() {
        try {
            return Boolean.getBoolean(HELPER_PROP);
        } catch (Throwable t) {
            return false;
        }
    }

    private static Path resolveAgainst(Path cwd, String raw) {
        Path path = Path.of(raw);
        return path.isAbsolute() ? path.normalize() : cwd.resolve(path).normalize();
    }

    /** 本 agent jar 的路径（helper 的 {@code -cp}）；从 {@link StarSwordAgent} 的 code source 取。 */
    private static Path agentJarPath() {
        try {
            java.security.CodeSource codeSource = StarSwordAgent.class.getProtectionDomain().getCodeSource();
            if (codeSource == null || codeSource.getLocation() == null) {
                return null;
            }
            Path path = Path.of(codeSource.getLocation().toURI());
            return Files.isRegularFile(path) ? path.toAbsolutePath().normalize() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Path javaExecutable() {
        try {
            String home = System.getProperty("java.home");
            if (home == null || home.isBlank()) {
                return null;
            }
            Path bin = Path.of(home, "bin");
            Path exe = bin.resolve(isWindows() ? "java.exe" : "java");
            return Files.isRegularFile(exe) ? exe : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isWindows() {
        String os = System.getProperty("os.name", "");
        return os.toLowerCase(Locale.ROOT).contains("windows");
    }

    private static boolean isNativeLibName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith("starsword_jvmti") && lower.endsWith(".dll");
    }

    private static byte[] readAll(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (Throwable t) {
            return new byte[0];
        }
    }

    private static String shortSha(String sha) {
        if (sha == null) {
            return "-";
        }
        return sha.length() <= 12 ? sha : sha.substring(0, 12);
    }

    private static void disabled(String reason, String detail) {
        AgentLog.infoAlways("premain.native.disabled reason=" + reason
                + (detail == null || detail.isBlank() ? "" : " " + detail));
    }
}
