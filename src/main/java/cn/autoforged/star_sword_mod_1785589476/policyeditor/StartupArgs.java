package cn.autoforged.star_sword_mod_1785589476.policyeditor;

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
 * 生成“premain 优先”的启动参数文本：{@code -agentpath} 必须排第一。
 *
 * <p>顺序判据（与 {@code PolicyRuntime.detectOrderPremain()} / native
 * {@code ss_policy_premain_first()} 一致）：JVM 输入参数里有 {@code -agentpath}，
 * 或 {@code -Dstar_sword.agent.entry=STARTUP_AGENTPATH}，native 在
 * {@code Agent_OnLoad} 初始化 ⇒ {@code order.premain=first}；运行期 attach 只能得到
 * {@code later}。本类只打印，不修改游戏目录、不碰 {@code mods/*.jar}。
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
        Path dir = (gameDir == null ? Path.of(".") : gameDir).toAbsolutePath().normalize();
        String agentJar = resolveAgentJar();
        String nativeLib = resolveNativeLib();
        List<String> notes = new ArrayList<>();
        boolean agentJarExists = Files.isRegularFile(Path.of(agentJar));
        boolean nativeLibExists = Files.isRegularFile(Path.of(nativeLib));
        if (!agentJarExists) {
            notes.add("未找到发布 jar（可先 gradlew jar；或设置 -D"
                    + AGENT_JAR_PROPERTY + "=...）");
        }
        if (!nativeLibExists) {
            notes.add("未找到 native DLL（-javaagent 仍可作 fallback；设置 -D"
                    + NATIVE_LIB_PROPERTY + "=... 可覆盖）");
        }

        Path logs = dir.resolve("logs");
        Path config = dir.resolve(PolicyFiles.CONFIG_DIR);
        List<String> args = new ArrayList<>();
        args.add(quote("-agentpath:" + nativeLib + "=log=" + logs.resolve("starsword_jvmti.log")
                + ",selftest=1"));
        args.add(quote("-javaagent:" + agentJar + "=mode=probe"));
        args.add(quote("-Dstar_sword.policy.dir=" + config));
        args.add("-Dstar_sword.agent.entry=STARTUP_AGENTPATH");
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
        Map<String, String> propertyFor = Map.of(
                "attachguard", "star_sword.attachguard",
                "exitblock", "star_sword.exitblock",
                "deathtrap.counter", "star_sword.deathtrap.counter",
                "deathtrap.yield", "star_sword.deathtrap.yield",
                "contractl2", "star_sword.contractl2",
                "s3", "star_sword.s3");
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
        try {
            Path location = Path.of(StartupArgs.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            if (Files.isRegularFile(location) && location.toString().toLowerCase(Locale.ROOT)
                    .endsWith(".jar")) {
                return location.toAbsolutePath().normalize().toString();
            }
        } catch (URISyntaxException | RuntimeException ignored) {
            // 开发 classpath：继续找构建产物。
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
        String override = System.getProperty(NATIVE_LIB_PROPERTY);
        if (override != null && !override.isBlank()) {
            return Path.of(override.trim()).toAbsolutePath().normalize().toString();
        }
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = List.of(
                cwd.resolve("native/starsword_jvmti/build/Release/starsword_jvmti.dll"),
                cwd.resolve("native/starsword_jvmti/build/starsword_jvmti.dll"),
                cwd.resolve("build/native/starsword_jvmti.dll"));
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) {
                return candidate.normalize().toString();
            }
        }
        return candidates.get(0).normalize().toString();
    }

    private static String quote(String argument) {
        if (argument.indexOf(' ') >= 0 || argument.indexOf('\t') >= 0) {
            return '"' + argument.replace("\"", "\\\"") + '"';
        }
        return argument;
    }
}
