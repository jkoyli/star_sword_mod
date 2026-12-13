package cn.autoforged.star_sword_mod_1785589476.helper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;

/**
 * 死亡页加速器 <b>C2（客户端丢包）</b> 的 spec 读取。
 *
 * <h2>为什么不再是"packetId 单判据"</h2>
 * 旧实现只看 {@code channel + packetId}，而 {@code packetId=5} 是从 Forge {@code SimpleChannel}
 * 的 varint 前缀<b>推断</b>出来的，从未在真实客户端上抓包证实。推断错时最多"丢不到"（fail-open），
 * 但它把"未证实"写成了"已配置"，违反"不把没跑写成通过"。
 *
 * <p>现在改成 <b>channel + payload 首字段</b>双重判据：
 * <ul>
 *   <li>{@code channel=} —— 自定义载荷通道；</li>
 *   <li>{@code packetClass=} —— 运行者从真实目标里确认的包类名，<b>只存在于 spec</b>，
 *       {@code src/} 里不出现；它是"这个 spec 指的是哪一个包"的人工身份声明；</li>
 *   <li>{@code payloadPrefix=} —— varint 之后的 payload 前若干字节（hex）。这是<b>线上可验证</b>
 *       的那一半判据：只有真实抓过包、把前缀抄进 spec，丢包才会生效。</li>
 * </ul>
 *
 * <h2>默认关 + 抓包模式</h2>
 * <ul>
 *   <li>C2 默认 <b>off</b>：spec 里必须显式写 {@code c2=on} 才可能丢包；旧的
 *       {@code channel+packetId} spec 不会自动生效。</li>
 *   <li>{@code capture=on}：只记日志、不丢包。客户端会按
 *       {@code deathtrap.accel.capture channel=… id=… size=… head=<hex>} 打印真实包，
 *       运行者据此确认 id/前缀后再写 {@code c2=on}。</li>
 *   <li>在真实抓包确认前，文档与本类的诊断行都写 <b>未证实</b>。</li>
 * </ul>
 *
 * <p>spec 路径：{@code -Dstar_sword.deathtrap.spec=<path>}，默认
 * {@code config/star_sword/deathtrap-accel.spec}（不存在 = 加速器关）。
 */
public final class DeathTrapSpec {

    public static final String PROP_SPEC = "star_sword.deathtrap.spec";
    public static final String PROP_ACCEL = "star_sword.deathtrap.accel";
    public static final String DEFAULT_SPEC = "config/star_sword/deathtrap-accel.spec";

    /** 线上判据最多比较的前缀字节数（避免为一个包把整段 payload 读进内存）。 */
    public static final int MAX_PREFIX_BYTES = 16;

    private static volatile String cachedPath;
    private static volatile long cachedStamp = Long.MIN_VALUE;
    private static volatile String channel = "";
    private static volatile int packetId = -1;
    private static volatile String packetClass = "";
    private static volatile byte[] payloadPrefix = new byte[0];
    private static volatile boolean c2Enabled;
    private static volatile boolean captureEnabled;

    private DeathTrapSpec() {
    }

    /** 加速器是否被总开关关闭（默认开，但 spec 缺失时同样不生效）。 */
    public static boolean accelOff() {
        String value = System.getProperty(PROP_ACCEL, "on");
        return "off".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)
                || "0".equals(value);
    }

    /** spec 文件路径（可被系统属性覆盖）。 */
    public static String specPath() {
        String configured = System.getProperty(PROP_SPEC);
        return configured == null || configured.isBlank() ? DEFAULT_SPEC : configured.trim();
    }

    /**
     * 是否配置了一个<b>可执行</b>的丢包目标。
     *
     * <p>必须同时满足：{@code c2=on} + channel + packetId + packetClass + payloadPrefix。
     * 缺任何一项都不丢——宁可漏丢（fail-open），也不拿推断值误丢同通道的其它包。
     */
    public static boolean dropConfigured() {
        refresh();
        return c2Enabled
                && !accelOff()
                && !channel.isEmpty()
                && packetId >= 0
                && !packetClass.isEmpty()
                && payloadPrefix.length > 0;
    }

    /** 是否处于"只抓包、不丢包"的诊断模式。 */
    public static boolean captureEnabled() {
        refresh();
        return captureEnabled && !accelOff();
    }

    /** C2 是否被显式打开（不代表身份已证实）。 */
    public static boolean c2Enabled() {
        refresh();
        return c2Enabled && !accelOff();
    }

    /** spec 里的 channel（未配置返回空串）。 */
    public static String channel() {
        refresh();
        return channel;
    }

    /** spec 里的包序号（未配置返回 -1）。 */
    public static int packetId() {
        refresh();
        return packetId;
    }

    /** spec 里的包类名（未配置返回空串；只用于诊断行/身份声明，不参与字节匹配）。 */
    public static String packetClass() {
        refresh();
        return packetClass;
    }

    /** 已配置的线上前缀副本（未配置返回空数组）。 */
    public static byte[] payloadPrefix() {
        refresh();
        return payloadPrefix.clone();
    }

    /**
     * 该 channel + 包序号 + payload 前缀是否命中"只丢这一类包"的目标。
     *
     * @param payloadAfterId varint 之后的 payload 字节（可为空；空时永不命中）
     */
    public static boolean shouldDrop(String packetChannel, int id, byte[] payloadAfterId) {
        if (!dropConfigured() || packetChannel == null || payloadAfterId == null) {
            return false;
        }
        if (!packetChannel.equals(channel) || id != packetId) {
            return false;
        }
        byte[] expected = payloadPrefix;
        if (payloadAfterId.length < expected.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if (payloadAfterId[i] != expected[i]) {
                return false;
            }
        }
        return true;
    }

    /** 读文件；按路径 + mtime 缓存，避免热路径反复读盘。 */
    private static void refresh() {
        String path = specPath();
        if (accelOff()) {
            reset();
            return;
        }
        try {
            Path file = Paths.get(path);
            if (!Files.isRegularFile(file)) {
                reset();
                cachedPath = path;
                cachedStamp = Long.MIN_VALUE;
                return;
            }
            long stamp = Files.getLastModifiedTime(file).toMillis();
            if (path.equals(cachedPath) && stamp == cachedStamp) {
                return;
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            parse(text);
            cachedPath = path;
            cachedStamp = stamp;
        } catch (Throwable t) {
            reset();
        }
    }

    private static void reset() {
        channel = "";
        packetId = -1;
        packetClass = "";
        payloadPrefix = new byte[0];
        c2Enabled = false;
        captureEnabled = false;
    }

    private static void parse(String text) {
        String foundChannel = "";
        int foundId = -1;
        String foundClass = "";
        byte[] foundPrefix = new byte[0];
        boolean foundC2 = false;
        boolean foundCapture = false;
        if (text != null) {
            for (String raw : text.split("\\R")) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                for (String token : line.split("\\t")) {
                    int eq = token.indexOf('=');
                    if (eq <= 0) {
                        continue;
                    }
                    String key = token.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                    String value = token.substring(eq + 1).trim();
                    switch (key) {
                        case "channel" -> foundChannel = value;
                        case "packetid" -> foundId = parseInt(value, -1);
                        case "packetclass" -> foundClass = value;
                        case "payloadprefix" -> foundPrefix = parseHex(value);
                        case "c2" -> foundC2 = truthy(value);
                        case "capture" -> foundCapture = truthy(value);
                        default -> {
                            // 未知键忽略：spec 可以带注释性字段（例如 sha256/source），不影响 C2。
                        }
                    }
                }
            }
        }
        channel = foundChannel;
        packetId = foundId;
        packetClass = foundClass;
        payloadPrefix = foundPrefix;
        c2Enabled = foundC2;
        captureEnabled = foundCapture;
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static boolean truthy(String value) {
        return "1".equals(value) || "true".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value);
    }

    /** 解析 hex 前缀（允许空格/冒号/0x；遇到非 hex 立即截断）。 */
    public static byte[] parseHex(String value) {
        if (value == null) {
            return new byte[0];
        }
        String cleaned = value.trim().toLowerCase(Locale.ROOT)
                .replace("0x", "").replaceAll("[^0-9a-f]", "");
        int maxChars = MAX_PREFIX_BYTES * 2;
        int usable = Math.min(cleaned.length(), maxChars) & ~1;
        byte[] out = new byte[usable / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(cleaned.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    /** 十进制的"包序号"不是身份证明，诊断行必须把"是否已证实"说出来。 */
    public static String describe() {
        if (accelOff()) {
            return "accel=off";
        }
        if (!c2Enabled) {
            return "accel=on c2=off(default) capture=" + (captureEnabled ? "on" : "off");
        }
        if (!dropConfigured()) {
            return "accel=on c2=on drop=off(spec-incomplete: channel/packetId/packetClass/payloadPrefix)"
                    + " capture=" + (captureEnabled ? "on" : "off");
        }
        return "accel=on c2=on drop=on class-configured=1 packetId=" + packetId
                + " prefixBytes=" + payloadPrefix.length
                + " capture=" + (captureEnabled ? "on" : "off");
    }
}
