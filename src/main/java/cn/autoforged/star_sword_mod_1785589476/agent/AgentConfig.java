package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Agent 通道开关的<b>配置文件读取层</b>（纯 JDK，不依赖 Minecraft/Forge/日志实现）。
 *
 * <h2>为什么需要 config 文件</h2>
 * <p>本模组原先用系统属性（{@code -Dstar_sword.agent.channel=...} 等）控制方法层通道。
 * 但某些对抗实现的自重启逻辑会**重建命令行白名单**，把 {@code -Dstar_sword.*} 全部丢掉——
 * 重启后的进程里这些开关就失效了，通道会退化成默认值。把开关落到
 * {@code <gameDir>/config/star_sword/agent.properties} 之后，重启只是新进程重新读同一个文件，
 * 开关依旧生效；系统属性继续保留，作为开发期临时覆盖。
 *
 * <h2>文件</h2>
 * <ul>
 *   <li>路径：{@code <gameDir>/config/star_sword/agent.properties}（{@link #configPath(Path)}）；</li>
 *   <li>格式：UTF-8 文本，每行 {@code key=value}；{@code #} 或 {@code ;} 开头的整行是注释；
 *       空行忽略；key/value 两侧空白会被 trim；同一个 key 出现多次时<b>后值覆盖前值</b>；</li>
 *   <li>非法行（没有 '='、key 为空）只记日志并跳过，不影响其它行，也不抛异常；</li>
 *   <li>文件不存在 / 读失败 = 与"没有这个功能"完全一致（全部走系统属性与默认值）。</li>
 * </ul>
 *
 * <h2>优先级</h2>
 * <ol>
 *   <li><b>系统属性</b>（{@code System.getProperty(key)} 非 {@code null}，即运行者显式设置）——
 *       开发期覆盖用；</li>
 *   <li><b>config 文件</b>里的同名 key；</li>
 *   <li>调用方传入的默认值（{@link #getBoolean(String, boolean)}）。</li>
 * </ol>
 * 文件内容在进程内**首次读取后缓存**（不改磁盘即不变）；系统属性每次调用实时读取，
 * 因此可以用 {@code -D} 临时覆盖 config。{@code key} 区分大小写（与系统属性一致）。
 *
 * <h2>日志</h2>
 * <p>本类保持纯 JDK：不直接引用 {@code ModLog}。生产入口用 {@link #setLogSink(Consumer)}
 * 把日志接到模组日志；离线自测没接 sink 时静默（默认 no-op）。
 *
 * <p>与 {@link NativeChannel} / {@link HybridChannelPolicy} 的关系：常量仍定义在两处
 * （{@code NativeChannel.PROP_*} / {@code HybridChannelPolicy.PROP_HOOKS}），本类只负责
 * "这个 key 的值从哪来"，不重新定义 key 名。
 */
public final class AgentConfig {

    /** 配置目录（相对 gameDir）。 */
    public static final String CONFIG_DIR = "config/star_sword";
    /** 配置文件名。 */
    public static final String CONFIG_FILE = "agent.properties";

    private static final Object LOCK = new Object();

    /** 文件是否已加载过（进程内只读一次）。 */
    private static volatile boolean loaded;
    /** 文件里的 key -> value（只读快照；未加载时为空 Map）。 */
    private static volatile Map<String, String> fileValues = Map.of();
    /** 显式指定的 gameDir（生产入口在 attach 前用 FMLPaths.GAMEDIR 设置一次）。 */
    private static volatile Path gameDirOverride;
    /** 日志出口（默认 no-op；生产接到 ModLog）。 */
    private static volatile Consumer<String> logSink = message -> {
    };

    private AgentConfig() {
    }

    // ------------------------------------------------------------------
    // 生命周期 / 测试钩子
    // ------------------------------------------------------------------

    /**
     * 指定 gameDir（配置文件在它下面的 {@value #CONFIG_DIR}/{@value #CONFIG_FILE}）。
     *
     * <p>幂等：文件尚未读取时反复调用只更新 gameDir；文件已读取（缓存已建立）后不再改变。
     * 生产入口在 attach 之前调用一次；{@link NativeChannel#plan} 也会兜底调用。
     *
     * @param gameDir 游戏目录；{@code null} 表示拿不到（退化为 {@code user.dir}）
     */
    public static void init(Path gameDir) {
        if (gameDir == null) {
            return;
        }
        if (!loaded) {
            gameDirOverride = gameDir;
        }
    }

    /** 设置日志出口（生产接到 {@code ModLog.agent}；离线自测可为 no-op 或收集器）。 */
    public static void setLogSink(Consumer<String> sink) {
        logSink = sink == null ? message -> {
        } : sink;
    }

    /** 清空所有缓存与覆盖（**仅供离线自测**；生产进程内不要调用）。 */
    static void resetForTest() {
        synchronized (LOCK) {
            loaded = false;
            fileValues = Map.of();
            gameDirOverride = null;
            logSink = message -> {
            };
        }
    }

    // ------------------------------------------------------------------
    // 路径
    // ------------------------------------------------------------------

    /**
     * 配置文件路径：{@code <gameDir>/config/star_sword/agent.properties}。
     *
     * @param gameDir 游戏目录；{@code null} 时返回 {@code null}（无法定位配置文件）
     */
    public static Path configPath(Path gameDir) {
        if (gameDir == null) {
            return null;
        }
        return gameDir.resolve(CONFIG_DIR).resolve(CONFIG_FILE);
    }

    // ------------------------------------------------------------------
    // 读取
    // ------------------------------------------------------------------

    /**
     * 读取一个配置项：系统属性（显式设置）> config 文件 > {@code null}。
     *
     * @param key 配置 key（区分大小写），如 {@code star_sword.agent.channel}
     * @return 原始值（字符串，未做 trim 之外的改写）；两处都没有返回 {@code null}
     */
    public static String get(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        // 1) 系统属性优先：非 null = 运行者显式设置（开发期覆盖）
        String system = System.getProperty(key);
        if (system != null) {
            return system;
        }
        // 2) config 文件
        return fileValues().get(key);
    }

    /**
     * 读取布尔配置项：系统属性 > config 文件 > {@code def}。
     *
     * <p>真值：{@code 1/true/yes/on}；假值：{@code 0/false/no/off}（大小写不敏感、两侧空白忽略）。
     * 未配置 / 空串 / 无法识别的值 → 返回 {@code def}（与既有 truthy 约定一致，不静默改语义）。
     *
     * @param key 配置 key
     * @param def 默认值
     */
    public static boolean getBoolean(String key, boolean def) {
        String raw = get(key);
        if (raw == null) {
            return def;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return def;
        }
        return switch (value) {
            case "1", "true", "yes", "on" -> true;
            case "0", "false", "no", "off" -> false;
            default -> def;
        };
    }

    // ------------------------------------------------------------------
    // 内部：文件定位 / 解析 / 缓存
    // ------------------------------------------------------------------

    private static Map<String, String> fileValues() {
        if (loaded) {
            return fileValues;
        }
        synchronized (LOCK) {
            if (loaded) {
                return fileValues;
            }
            LoadResult result = load(resolveGameDir());
            fileValues = result.values;
            loaded = true;
            for (String message : result.messages) {
                logSink.accept(message);
            }
            return fileValues;
        }
    }

    private static Path resolveGameDir() {
        Path override = gameDirOverride;
        if (override != null) {
            return override;
        }
        // 生产入口会先 init(gameDir)；这里兜底与 PocAgentBootstrap.gameDir() 一致（user.dir）。
        try {
            String cwd = System.getProperty("user.dir");
            return cwd == null || cwd.isBlank() ? null : Path.of(cwd);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 一次加载的结果：解析出的键值 + 需要写日志的行。 */
    private static final class LoadResult {
        final Map<String, String> values;
        final List<String> messages;

        LoadResult(Map<String, String> values, List<String> messages) {
            this.values = values;
            this.messages = messages;
        }
    }

    /**
     * 读取并解析配置文件。**任何失败都不抛异常**：IO 失败只记日志并返回空表，
     * 这样"没有配置文件 = 行为不变"的兼容承诺不会被文件系统问题打破。
     */
    private static LoadResult load(Path gameDir) {
        Map<String, String> values = new LinkedHashMap<>();
        List<String> messages = new ArrayList<>(2);
        Path path = configPath(gameDir);
        if (path == null) {
            return new LoadResult(values, messages);
        }
        if (!Files.isRegularFile(path)) {
            // 文件不存在 = 正常回退（不写日志，避免每次启动都刷一行）
            return new LoadResult(values, messages);
        }
        String text;
        try {
            byte[] bytes = Files.readAllBytes(path);
            text = new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            messages.add("[AgentConfig] 读取配置失败 path=" + path.toAbsolutePath()
                    + " error=" + e + "；按无配置处理（全部走系统属性/默认值）");
            return new LoadResult(values, messages);
        }
        // 去掉 UTF-8 BOM（Windows 记事本另存常有）
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        int badLines = 0;
        int lineNo = 0;
        for (String raw : text.split("\r?\n", -1)) {
            lineNo++;
            String line = raw.trim();
            if (line.isEmpty() || line.charAt(0) == '#' || line.charAt(0) == ';') {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                badLines++;
                messages.add("[AgentConfig] 忽略非法行 line=" + lineNo + "（缺少 key=value 形式）");
                continue;
            }
            String key = line.substring(0, eq).trim();
            if (key.isEmpty()) {
                badLines++;
                messages.add("[AgentConfig] 忽略非法行 line=" + lineNo + "（key 为空）");
                continue;
            }
            values.put(key, line.substring(eq + 1).trim());
        }
        messages.add("[AgentConfig] 已加载配置 path=" + path.toAbsolutePath()
                + " keys=" + values.size()
                + (badLines > 0 ? " badLines=" + badLines : ""));
        return new LoadResult(values, messages);
    }
}
