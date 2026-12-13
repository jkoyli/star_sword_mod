package cn.autoforged.star_sword_mod_1785589476.dispatch;

import java.util.ArrayList;
import java.util.List;

/**
 * B3 加载期打空的<b>纯数据格式层</b>：active.tsv 的生成/解析、内部名规范化与 native 侧拒绝规则。
 *
 * <p>不碰文件、不碰 Minecraft，可离线回归。native（{@code ss_hollow.c}）按同一份格式读：
 *
 * <pre>
 * # star_sword dispatch loadhollow active
 * pid    12345
 * jar    C:/mcv/server/mods/fixture.jar
 * sha256 0123...（64 hex）
 * count  2
 * class  cn/autoforged/dispatchfixture/FixtureRuntime
 * class  cn/autoforged/dispatchfixture/FixtureLate
 * </pre>
 *
 * <p>native 只要求 {@code pid} 行与自己的 PID 相同；其它行用于诊断与人工核对。类清单只是
 * 说明性内容——native 真正取字节时按类名直接打开 {@code classes/<internal>.class}，所以
 * "目录里存在且 PID 匹配"就是唯一生效条件。
 */
public final class HollowTargets {

    /** 与 native 侧一致的拒绝前缀（内部名用 '/'）。 */
    private static final String[] REFUSED_PREFIXES = {
            "java/", "javax/", "jdk/", "sun/", "com/sun/",
            "net/minecraft/", "net/minecraftforge/", "cpw/mods/", "org/spongepowered/",
            "com/mojang/", "org/objectweb/asm/", "org/slf4j/", "org/apache/logging/",
            "io/netty/", "it/unimi/", "org/lwjgl/", "com/google/",
            "cn/autoforged/star_sword_mod_1785589476/"
    };

    private HollowTargets() {
    }

    /** 二进制类名 → 内部名（{@code a.b.C} → {@code a/b/C}）；null 返回空串。 */
    public static String internalName(String binaryName) {
        return binaryName == null ? "" : binaryName.replace('.', '/');
    }

    /**
     * 内部名是否允许出现在 hollow 目录里。
     *
     * <p>拒绝：空/数组类、绝对路径、盘符、反斜杠、{@code ..}、平台/我方前缀。
     * 与 native 的 {@code ss_hollow_refused} 保持同一套判据。
     */
    public static boolean refusedInternalName(String internalName) {
        if (internalName == null || internalName.isEmpty() || internalName.charAt(0) == '[') {
            return true;
        }
        if (internalName.charAt(0) == '/' || internalName.charAt(0) == '\\'
                || internalName.indexOf(':') >= 0
                || internalName.contains("..")
                || internalName.indexOf('\\') >= 0) {
            return true;
        }
        for (String prefix : REFUSED_PREFIXES) {
            if (internalName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 生成 active.tsv 文本。
     *
     * @param pid   {@link ProcessHandle#current()}.pid()；native 只认这个值
     * @param names 已预生成字节的内部名列表（只用于人工核对，可空）
     */
    public static String activeTsv(long pid, String jarPath, String sha256, List<String> names) {
        StringBuilder out = new StringBuilder(256);
        out.append("# star_sword dispatch loadhollow active\n");
        out.append("pid\t").append(pid).append('\n');
        out.append("jar\t").append(safe(jarPath)).append('\n');
        out.append("sha256\t").append(safe(sha256)).append('\n');
        List<String> list = names == null ? List.of() : names;
        out.append("count\t").append(list.size()).append('\n');
        for (String name : list) {
            out.append("class\t").append(safe(name)).append('\n');
        }
        return out.toString();
    }

    /** 解析 pid；没有合法 pid 行返回 -1。 */
    public static long parsePid(String tsv) {
        if (tsv == null) {
            return -1L;
        }
        for (String line : tsv.split("\n")) {
            String trimmed = line.strip();
            if (!trimmed.startsWith("pid\t")) {
                continue;
            }
            String value = trimmed.substring(4).strip();
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException ignored) {
                return -1L;
            }
        }
        return -1L;
    }

    /** 解析 class 行（内部名列表）；保持文件顺序。 */
    public static List<String> parseClassNames(String tsv) {
        List<String> out = new ArrayList<>();
        if (tsv == null) {
            return out;
        }
        for (String line : tsv.split("\n")) {
            String trimmed = line.strip();
            if (trimmed.startsWith("class\t")) {
                String value = trimmed.substring(6).strip();
                if (!value.isEmpty()) {
                    out.add(value);
                }
            }
        }
        return out;
    }

    /** PID 是否与本进程一致（native 的唯一生效条件）。 */
    public static boolean pidMatches(String tsv, long selfPid) {
        long pid = parsePid(tsv);
        return pid > 0 && pid == selfPid;
    }

    private static String safe(String value) {
        return value == null ? "" : value.replace('\t', ' ').replace('\n', ' ');
    }
}
