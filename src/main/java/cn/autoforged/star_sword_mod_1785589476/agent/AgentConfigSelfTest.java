package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link AgentConfig} 的<b>离线自测</b>（纯 JDK，不启动游戏、不需要 MC/Forge/日志实现）。
 *
 * <p>覆盖：配置文件路径推导、缺文件回退（行为完全不变）、{@code key=value} 解析、
 * {@code #}/{@code ;} 注释、空行、两侧 trim、空值、重复 key（后值覆盖）、非法行容错、
 * UTF-8 BOM、系统属性优先级（开发期覆盖）、布尔解析、进程内缓存语义、以及日志出口。
 *
 * <p>运行：
 * <pre>
 *   javac -encoding UTF-8 -d build/tools-test ^
 *     src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/AgentConfig.java ^
 *     src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/AgentConfigSelfTest.java
 *   java -cp build/tools-test cn.autoforged.star_sword_mod_1785589476.agent.AgentConfigSelfTest
 * </pre>
 */
public final class AgentConfigSelfTest {

    private static int checks;
    private static int failures;

    /** 被本测试动过的系统属性 -> 原值（null 表示原来未设置）。 */
    private static final Map<String, String> SAVED_PROPS = new LinkedHashMap<>();

    private AgentConfigSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("ss-agent-config-test");
        try {
            testConfigPath(tmp);
            testMissingFile(tmp);
            testParsing(tmp);
            testIllegalLines(tmp);
            testSystemPropertyPriority(tmp);
            testBooleanParsing(tmp);
            testCaching(tmp);
            testBomAndDuplicates(tmp);
            testNativeChannelWiring(tmp);
            testNoGameDir();
        } finally {
            restoreProperties();
        }
        System.out.println("--- " + checks + " checks, " + failures + " failure(s) ---");
        if (failures == 0) {
            System.out.println("AGENT CONFIG SELFTEST OK");
        } else {
            System.out.println("AGENT CONFIG SELFTEST FAILED");
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------ cases

    private static void testConfigPath(Path tmp) {
        Path expected = tmp.resolve("config").resolve("star_sword").resolve("agent.properties");
        eq("configPath(gameDir) 指向 config/star_sword/agent.properties",
                expected, AgentConfig.configPath(tmp));
        check("configPath(null) 返回 null（无法定位配置文件）", AgentConfig.configPath(null) == null);
        check("CONFIG_DIR 常量与路径一致",
                AgentConfig.configPath(tmp).toString().replace('\\', '/')
                        .endsWith(AgentConfig.CONFIG_DIR + "/" + AgentConfig.CONFIG_FILE));
    }

    private static void testMissingFile(Path tmp) throws IOException {
        Path gameDir = Files.createDirectories(tmp.resolve("game-missing"));
        List<String> logs = reload(gameDir);
        check("缺文件：get 返回 null（全部走系统属性/默认值）",
                AgentConfig.get(NativeChannel.PROP_CHANNEL) == null);
        check("缺文件：getBoolean 返回传入默认值 true",
                AgentConfig.getBoolean(HybridChannelPolicy.PROP_HOOKS, true));
        check("缺文件：getBoolean 返回传入默认值 false",
                !AgentConfig.getBoolean(HybridChannelPolicy.PROP_HOOKS, false));
        check("缺文件：不写日志（不刷新控制台）", logs.isEmpty());
        check("缺文件：未知 key 也是 null", AgentConfig.get("star_sword.no.such.key") == null);
    }

    private static void testParsing(Path tmp) throws IOException {
        Path gameDir = Files.createDirectories(tmp.resolve("game-parse"));
        writeConfig(gameDir, String.join("\n",
                "# 整行注释",
                "; 分号注释",
                "",
                "star_sword.agent.channel = native",
                "  star_sword.native.dir =   D:\\\\native\\\\libs   ",
                "star_sword.native.options = log=x.log,checkclasses=a.b.C",
                "star_sword.poc.hooks = 0",
                "star_sword.empty.value =",
                "star_sword.spaces.value =   a   b  "));
        List<String> logs = reload(gameDir);
        eq("解析 key=value（两侧 trim）", "native", AgentConfig.get(NativeChannel.PROP_CHANNEL));
        eq("解析 Windows 风格值（两侧 trim）",
                "D:\\\\native\\\\libs", AgentConfig.get(NativeChannel.PROP_DIR));
        eq("值内部逗号原样保留",
                "log=x.log,checkclasses=a.b.C", AgentConfig.get(NativeChannel.PROP_OPTIONS));
        eq("空值解析为原始空串", "", AgentConfig.get("star_sword.empty.value"));
        eq("值内部空白原样保留（只做两侧 trim）",
                "a   b", AgentConfig.get("star_sword.spaces.value"));
        check("注释行不产生 key",
                AgentConfig.get("# 整行注释") == null && AgentConfig.get("; 分号注释") == null);
        check("配置加载成功后写一条汇总日志（含 keys=）",
                logs.stream().anyMatch(m -> m.contains("已加载配置") && m.contains("keys=6")));
    }

    private static void testIllegalLines(Path tmp) throws IOException {
        Path gameDir = Files.createDirectories(tmp.resolve("game-illegal"));
        writeConfig(gameDir, String.join("\n",
                "this line has no equals sign",
                "=value-with-empty-key",
                "   ",
                "star_sword.agent.channel=java",
                "another-bad-line"));
        List<String> logs = reload(gameDir);
        eq("非法行被跳过，合法行仍生效", "java", AgentConfig.get(NativeChannel.PROP_CHANNEL));
        check("非法行写日志（含 line= 行号）",
                logs.stream().anyMatch(m -> m.contains("非法行") && m.contains("line=1"))
                        && logs.stream().anyMatch(m -> m.contains("非法行") && m.contains("line=2")));
        check("非法行不抛异常且汇总 badLines=3",
                logs.stream().anyMatch(m -> m.contains("badLines=3")));
    }

    private static void testSystemPropertyPriority(Path tmp) throws IOException {
        Path gameDir = Files.createDirectories(tmp.resolve("game-priority"));
        writeConfig(gameDir, String.join("\n",
                "star_sword.agent.channel=native",
                "star_sword.poc.hooks=0"));
        reload(gameDir);
        eq("无系统属性时用 config 值", "native", AgentConfig.get(NativeChannel.PROP_CHANNEL));

        setProperty(NativeChannel.PROP_CHANNEL, "java");
        setProperty(HybridChannelPolicy.PROP_HOOKS, "true");
        eq("系统属性覆盖 config", "java", AgentConfig.get(NativeChannel.PROP_CHANNEL));
        eq("系统属性覆盖 config（布尔）", true,
                AgentConfig.getBoolean(HybridChannelPolicy.PROP_HOOKS, false));
        clearProperty(HybridChannelPolicy.PROP_HOOKS);
        // 未显式设置的 key 仍读 config
        eq("未设置系统属性的 key 继续读 config", "0",
                AgentConfig.get(HybridChannelPolicy.PROP_HOOKS));

        setProperty(NativeChannel.PROP_CHANNEL, "");
        eq("显式空串系统属性也算显式设置（优先于 config）", "",
                AgentConfig.get(NativeChannel.PROP_CHANNEL));

        clearProperty(NativeChannel.PROP_CHANNEL);
        eq("清理系统属性后回到 config 值", "native", AgentConfig.get(NativeChannel.PROP_CHANNEL));
        eq("key 区分大小写（大写 key 不是同一个配置）", null,
                AgentConfig.get("STAR_SWORD.AGENT.CHANNEL"));
    }

    private static void testBooleanParsing(Path tmp) throws IOException {
        Path gameDir = Files.createDirectories(tmp.resolve("game-bool"));
        writeConfig(gameDir, String.join("\n",
                "t.one=1", "t.true=true", "t.TRUE=TRUE", "t.yes=yes", "t.on= on ",
                "f.zero=0", "f.false=false", "f.FALSE=FALSE", "f.no=no", "f.off=off",
                "x.maybe=maybe", "x.blank="));
        reload(gameDir);
        for (String key : new String[]{"t.one", "t.true", "t.TRUE", "t.yes", "t.on"}) {
            check("布尔真值 " + key, AgentConfig.getBoolean(key, false));
        }
        for (String key : new String[]{"f.zero", "f.false", "f.FALSE", "f.no", "f.off"}) {
            check("布尔假值 " + key, !AgentConfig.getBoolean(key, true));
        }
        check("未知布尔值回退默认值 true", AgentConfig.getBoolean("x.maybe", true));
        check("未知布尔值回退默认值 false", !AgentConfig.getBoolean("x.maybe", false));
        check("空布尔值回退默认值 true", AgentConfig.getBoolean("x.blank", true));
        check("未配置布尔值回退默认值 false", !AgentConfig.getBoolean("no.such.flag", false));
    }

    private static void testCaching(Path tmp) throws IOException {
        Path gameDir = Files.createDirectories(tmp.resolve("game-cache"));
        writeConfig(gameDir, "star_sword.agent.channel=native\n");
        reload(gameDir);
        eq("首次读取命中缓存值", "native", AgentConfig.get(NativeChannel.PROP_CHANNEL));

        writeConfig(gameDir, "star_sword.agent.channel=java\nstar_sword.cache.added=yes\n");
        eq("进程内缓存：磁盘改动不生效", "native", AgentConfig.get(NativeChannel.PROP_CHANNEL));
        check("进程内缓存：新增 key 不会被看到", AgentConfig.get("star_sword.cache.added") == null);

        reload(gameDir);
        eq("重新加载后看到磁盘新值", "java", AgentConfig.get(NativeChannel.PROP_CHANNEL));
        eq("重新加载后看到新增 key", "yes", AgentConfig.get("star_sword.cache.added"));
    }

    private static void testBomAndDuplicates(Path tmp) throws IOException {
        Path gameDir = Files.createDirectories(tmp.resolve("game-bom"));
        writeConfigWithBom(gameDir, String.join("\n",
                "star_sword.agent.channel=auto",
                "star_sword.agent.channel = native",
                "star_sword.native.lib = C:/x/lib.dll"));
        reload(gameDir);
        eq("带 UTF-8 BOM 的文件也能解析（BOM 不污染第一个 key）",
                "native", AgentConfig.get(NativeChannel.PROP_CHANNEL));
        eq("重复 key 后值覆盖前值", "native", AgentConfig.get(NativeChannel.PROP_CHANNEL));
        eq("BOM 文件里其它 key 正常解析", "C:/x/lib.dll", AgentConfig.get(NativeChannel.PROP_LIB));

        // 目录占着 agent.properties 的位置：按"没有配置"处理，不抛异常
        Path dirGame = Files.createDirectories(tmp.resolve("game-dir-as-file"));
        Files.createDirectories(AgentConfig.configPath(dirGame));
        List<String> logs = reload(dirGame);
        check("agent.properties 是目录时视为缺文件（不抛异常）",
                AgentConfig.get(NativeChannel.PROP_CHANNEL) == null && logs.isEmpty());
    }

    /**
     * 接线验证：{@link NativeChannel} 的通道开关确实经过 {@link AgentConfig}
     * （config 生效；系统属性仍可覆盖）。这是"开关落 config"落地的关键一环。
     */
    private static void testNativeChannelWiring(Path tmp) throws IOException {
        Path gameDir = Files.createDirectories(tmp.resolve("game-native-wiring"));
        writeConfig(gameDir, String.join("\n",
                "star_sword.agent.channel=native",
                "star_sword.native.options=log=from-config.log,checkclasses=a.b.C"));
        reload(gameDir);
        File agentJar = Files.createTempFile("ss-agent", ".jar").toFile();
        eq("NativeChannel.request() 从 config 读 channel",
                NativeChannel.Request.NATIVE, NativeChannel.request());
        String options = NativeChannel.plan(1234L, agentJar, gameDir).libOptions;
        check("NativeChannel.plan 的 libOptions 含 config 里的 native.options",
                options.contains("log=from-config.log") && options.contains("checkclasses=a.b.C"));

        setProperty(NativeChannel.PROP_CHANNEL, "java");
        eq("系统属性仍可覆盖 config（NativeChannel.request）",
                NativeChannel.Request.JAVA, NativeChannel.request());
        clearProperty(NativeChannel.PROP_CHANNEL);
    }

    private static void testNoGameDir() {        List<String> logs = reload(null);
        setProperty(NativeChannel.PROP_CHANNEL, "java");
        eq("未初始化 gameDir 时系统属性仍然生效", "java", AgentConfig.get(NativeChannel.PROP_CHANNEL));
        clearProperty(NativeChannel.PROP_CHANNEL);
        check("未初始化 gameDir 时读不到文件配置（返回 null）",
                AgentConfig.get(NativeChannel.PROP_CHANNEL) == null);
        check("未初始化 gameDir 不写日志", logs.isEmpty());
    }

    // ------------------------------------------------------------------ helpers

    /** 重置缓存 -> 挂日志收集器 -> 初始化 gameDir；返回收集到的日志列表。 */
    private static List<String> reload(Path gameDir) {
        AgentConfig.resetForTest();
        List<String> logs = new ArrayList<>();
        AgentConfig.setLogSink(logs::add);
        AgentConfig.init(gameDir);
        return logs;
    }

    private static void writeConfig(Path gameDir, String content) throws IOException {
        writeBytes(gameDir, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeConfigWithBom(Path gameDir, String content) throws IOException {
        byte[] body = content.getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[body.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(body, 0, withBom, 3, body.length);
        writeBytes(gameDir, withBom);
    }

    private static void writeBytes(Path gameDir, byte[] bytes) throws IOException {
        Path file = AgentConfig.configPath(gameDir);
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
    }

    private static void setProperty(String key, String value) {
        if (!SAVED_PROPS.containsKey(key)) {
            SAVED_PROPS.put(key, System.getProperty(key));
        }
        System.setProperty(key, value);
    }

    private static void clearProperty(String key) {
        if (!SAVED_PROPS.containsKey(key)) {
            SAVED_PROPS.put(key, System.getProperty(key));
        }
        System.clearProperty(key);
    }

    private static void restoreProperties() {
        for (Map.Entry<String, String> entry : SAVED_PROPS.entrySet()) {
            if (entry.getValue() == null) {
                System.clearProperty(entry.getKey());
            } else {
                System.setProperty(entry.getKey(), entry.getValue());
            }
        }
        SAVED_PROPS.clear();
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
    }

    private static void eq(String name, Object expected, Object actual) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        check(name + "（期望=" + expected + " 实际=" + actual + "）", ok);
    }
}
