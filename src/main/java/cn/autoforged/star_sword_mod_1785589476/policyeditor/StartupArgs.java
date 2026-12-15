package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import cn.autoforged.star_sword_mod_1785589476.agent.NativeChannel;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyResolver;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicySwitch;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 生成“premain 优先”的启动参数文本。
 *
 * <p>有可加载的 native DLL 时，{@code -agentpath} 必须排第一；找不到 DLL 时不输出
 * {@code -agentpath}，只保留 {@code -javaagent}（否则 JVM 会在初始化阶段因 agentpath
 * 加载失败直接退出，连 Minecraft 都不会启动）。
 *
 * <p>顺序判据（与 {@code PolicyRuntime.detectOrderPremain()} / native
 * {@code ss_policy_premain_first()} 一致）：JVM 输入参数里有 {@code -agentpath}，
 * 或 {@code -Dstar_sword.agent.entry=STARTUP_AGENTPATH}，native 在
 * {@code Agent_OnLoad} 初始化 ⇒ {@code order.premain=first}；运行期 attach 只能得到
 * {@code later}。本类不碰 {@code mods/*.jar}；为生成有效路径可能把内嵌原生库提取到
 * {@code <gameDir>/config/star_sword/native/}。
 */
public final class StartupArgs {

    public static final String AGENT_JAR_PROPERTY = "star_sword.editor.agentjar";
    public static final String NATIVE_LIB_PROPERTY = "star_sword.editor.nativelib";

    public record Plan(Path gameDir,
                       String agentJar,
                       String nativeLib,
                       boolean agentJarExists,
                       boolean nativeLibExists,
                       List<String> arguments,
                       List<String> notes,
                       String text) {
        public String first() {
            return arguments.isEmpty() ? "" : arguments.get(0);
        }

        /**
         * {@code -agentpath:<dll>=} 之后的选项串（不含等号与路径），供单独复制。
         * 例如 {@code log=...\starsword_jvmti.log,selftest=1}。
         */
        public String agentPathOptions() {
            String first = first();
            if (first.startsWith("\"")) {
                first = first.substring(1);
            }
            if (!first.startsWith("-agentpath:")) {
                return "";
            }
            int marker = first.indexOf("=log=");
            int equals = marker >= 0 ? marker : first.indexOf('=');
            if (equals < 0 || equals + 1 >= first.length()) {
                return "";
            }
            String options = first.substring(equals + 1);
            if (options.endsWith("\"")) {
                options = options.substring(0, options.length() - 1);
            }
            return options;
        }
    }

    private StartupArgs() {
    }

    /** 按游戏目录 + 默认查找规则生成。 */
    public static Plan build(Path gameDir) {
        return build(gameDir, null);
    }

    /** 按游戏目录 + 当前有效策略生成 {@code -Dstar_sword.*} 初始值。 */
    public static Plan build(Path gameDir, PolicyResolver.Result resolved) {
        return build(gameDir, resolved, true);
    }

    /**
     * 可测试入口：{@code allowNativeExtract=false} 时不做“从自身 jar 提取内嵌 DLL”。
     * 生产路径用 {@link #build(Path, PolicyResolver.Result)}（允许提取）。
     */
    static Plan build(Path gameDir, PolicyResolver.Result resolved, boolean allowNativeExtract) {
        Path dir = (gameDir == null ? Path.of(".") : gameDir).toAbsolutePath().normalize();
        String agentJar = resolveAgentJar();
        String nativeLib = resolveNativeLib(dir, allowNativeExtract);
        List<String> notes = new ArrayList<>();
        boolean agentJarExists = Files.isRegularFile(Path.of(agentJar));
        boolean nativeLibExists = !nativeLib.isBlank() && Files.isRegularFile(Path.of(nativeLib));
        if (!agentJarExists) {
            notes.add("未找到发布 jar（可先 gradlew jar；或设置 -D"
                    + AGENT_JAR_PROPERTY + "=...）");
        }
        if (!nativeLibExists) {
            notes.add("未找到可用的 native DLL：不输出 -agentpath，只保留 -javaagent 启动"
                    + "（避免 JVM 在初始化阶段因 agentpath 加载失败直接退出）；可设置 -D"
                    + NATIVE_LIB_PROPERTY + "=... 手动指定");
        }

        Path logs = dir.resolve("logs");
        Path config = dir.resolve(PolicyFiles.CONFIG_DIR);
        List<String> args = new ArrayList<>();
        String attachguard = resolved == null ? null : resolved.value("attachguard");
        String exitblock = resolved == null ? null : resolved.value("exitblock");
        String jvmtilock = resolved == null ? null : resolved.value("jvmtilock.mode");
        if (nativeLibExists) {
            String nativeOptions = "log=" + logs.resolve("starsword_jvmti.log") + ",selftest=1";
            if (attachguard != null && !attachguard.isBlank()) {
                nativeOptions += ",attachguard=" + attachguard;
            }
            if (jvmtilock != null && !jvmtilock.isBlank()) {
                nativeOptions += ",jvmtilock=" + jvmtilock;
            }
            args.add(quote("-agentpath:" + nativeLib + "=" + nativeOptions));
        }
        String javaOptions = "mode=probe";
        if (attachguard != null && !attachguard.isBlank()) {
            javaOptions += ",attachguard=" + attachguard;
        }
        if (exitblock != null && !exitblock.isBlank()) {
            javaOptions += ",exitblock=" + exitblock;
        }
        args.add(quote("-javaagent:" + agentJar + "=" + javaOptions));
        args.add(quote("-Dstar_sword.policy.dir=" + config));
        args.add("-Dstar_sword.agent.entry="
                + (nativeLibExists ? "STARTUP_AGENTPATH" : "STARTUP_JAVAAGENT"));
        args.add("-Dstar_sword.earlyentry=on");
        args.add("-Djdk.attach.allowAttachSelf=true");
        addPolicyProperties(args, resolved);

        StringBuilder text = new StringBuilder();
        for (String arg : args) {
            text.append(arg).append('\n');
        }
        return new Plan(dir, agentJar, nativeLib, agentJarExists, nativeLibExists,
                List.copyOf(args), List.copyOf(notes), text.toString());
    }

    private static void addPolicyProperties(List<String> args, PolicyResolver.Result resolved) {
        if (resolved == null) {
            return;
        }
        Map<String, String> propertyFor = Map.ofEntries(
                Map.entry("attachguard", "star_sword.attachguard"),
                Map.entry("exitblock", "star_sword.exitblock"),
                Map.entry("pluginguard", "star_sword.pluginguard"),
                Map.entry("jvmtilock.mode", "star_sword.jvmtilock.mode"),
                Map.entry("daemon", "star_sword.daemon"),
                Map.entry("deathtrap.counter", "star_sword.deathtrap.counter"),
                Map.entry("deathtrap.yield", "star_sword.deathtrap.yield"),
                Map.entry("contractl2", "star_sword.contractl2"),
                Map.entry("s3", "star_sword.s3"));
        for (PolicySwitch item : PolicyCatalog.switches()) {
            String property = propertyFor.get(item.id());
            if (property == null) {
                continue;
            }
            String value = resolved.value(item.id());
            if (value != null && !value.isBlank()) {
                args.add("-D" + property + "=" + value);
            }
        }
    }

    /** 判据文本（GUI 直接展示）。 */
    public static String orderCriterion() {
        return "order.premain=first 判据：JVM 输入参数含 -agentpath（或属性 "
                + "-Dstar_sword.agent.entry=STARTUP_AGENTPATH），native 在 Agent_OnLoad "
                + "初始化；运行期 attach 只能是 later。";
    }

    /** 打包 jar 自身位置优先；开发环境退回 build/libs / dist 里最新的 2.6.0 jar。 */
    public static String resolveAgentJar() {
        String override = System.getProperty(AGENT_JAR_PROPERTY);
        if (override != null && !override.isBlank()) {
            return Path.of(override.trim()).toAbsolutePath().normalize().toString();
        }
        Path self = selfJarPath();
        if (self != null) {
            return self.toString();
        }
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        for (Path candidate : List.of(
                cwd.resolve("build/libs/star_sword_mod-2.6.0.jar"),
                cwd.resolve("dist/star_sword_mod-2.6.0.JAR"),
                cwd.resolve("dist/star_sword_mod-2.6.0.jar"))) {
            if (Files.isRegularFile(candidate)) {
                return candidate.normalize().toString();
            }
        }
        // 版本号还没同步时（例如发布前 gradle.properties 仍是上一版），退回最新的发布 jar，
        // 避免启动参数页指向一个已经不存在的旧文件名。
        for (Path base : List.of(cwd.resolve("build/libs"), cwd.resolve("dist"))) {
            Path newest = newestJar(base);
            if (newest != null) {
                return newest.toString();
            }
        }
        return cwd.resolve("build/libs/star_sword_mod-2.6.0.jar").normalize().toString();
    }

    private static Path newestJar(Path dir) {
        if (!Files.isDirectory(dir)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.filter(Files::isRegularFile)
                    .filter(path -> {
                        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
                        return name.startsWith("star_sword_mod-") && name.endsWith(".jar");
                    })
                    .sorted(Comparator.comparingLong((Path path) -> path.toFile().lastModified())
                            .reversed())
                    .findFirst()
                    .orElse(null);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static String resolveNativeLib() {
        return resolveNativeLib(null, true);
    }

    /**
     * 找可加载的原生库：显式属性 → 工作目录 → 自身 jar 所在目录/仓库根 → 游戏目录 → 从自身 jar 提取内嵌库。
     * 找不到返回空串；调用方不会输出一个指向不存在文件的 {@code -agentpath}（JVM 会因此直接退出）。
     */
    static String resolveNativeLib(Path gameDir, boolean allowNativeExtract) {
        String override = System.getProperty(NATIVE_LIB_PROPERTY);
        if (override != null && !override.isBlank()) {
            Path path = Path.of(override.trim()).toAbsolutePath().normalize();
            return Files.isRegularFile(path) ? path.toString() : "";
        }
        List<Path> roots = new ArrayList<>();
        roots.add(Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize());
        Path self = selfJarPath();
        if (self != null && self.getParent() != null) {
            roots.add(self.getParent());
            if (self.getParent().getParent() != null) {
                roots.add(self.getParent().getParent());
            }
        }
        if (gameDir != null) {
            roots.add(gameDir.toAbsolutePath().normalize());
        }
        for (Path root : roots) {
            Path found = findNativeLib(root);
            if (found != null) {
                return found.toAbsolutePath().normalize().toString();
            }
        }
        if (allowNativeExtract && gameDir != null && self != null) {
            try {
                NativeChannel.BundledLibrary extracted = NativeChannel.extractBundledLibrary(
                        gameDir, self.toFile(), System.getProperty("os.name"));
                if (extracted != null && extracted.file != null
                        && Files.isRegularFile(extracted.file.toPath())) {
                    return extracted.file.toPath().toAbsolutePath().normalize().toString();
                }
            } catch (Throwable ignored) {
                // 提取失败按“没有 DLL”处理：只保留 -javaagent，绝不让生成的 agentpath 打挂 JVM。
            }
        }
        return "";
    }

    private static Path findNativeLib(Path root) {
        if (root == null) {
            return null;
        }
        for (Path candidate : List.of(
                root.resolve("native/starsword_jvmti/build/Release/starsword_jvmti.dll"),
                root.resolve("native/starsword_jvmti/build/starsword_jvmti.dll"),
                root.resolve("build/native/starsword_jvmti.dll"))) {
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        Path found = findDllUnder(root.resolve("native/starsword_jvmti"));
        if (found != null) {
            return found;
        }
        return findDllUnder(root.resolve(PolicyFiles.CONFIG_DIR).resolve("native"));
    }

    private static Path findDllUnder(Path base) {
        if (base == null || !Files.isDirectory(base)) {
            return null;
        }
        try (Stream<Path> stream = Files.walk(base, 2)) {
            return stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().equalsIgnoreCase("starsword_jvmti.dll"))
                    .max(Comparator.comparingLong(path -> path.toFile().lastModified()))
                    .orElse(null);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 自身 jar（仅当确实以文件形式运行时）；开发 classpath/目录运行返回 null。 */
    private static Path selfJarPath() {
        try {
            Path location = Path.of(StartupArgs.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            if (Files.isRegularFile(location)
                    && location.toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                return location.toAbsolutePath().normalize();
            }
        } catch (URISyntaxException | RuntimeException ignored) {
            // 开发 classpath：按目录搜索结果处理。
        }
        return null;
    }

    private static String quote(String argument) {
        if (argument.indexOf(' ') >= 0 || argument.indexOf('\t') >= 0) {
            return '"' + argument.replace("\"", "\\\"") + '"';
        }
        return argument;
    }
}
