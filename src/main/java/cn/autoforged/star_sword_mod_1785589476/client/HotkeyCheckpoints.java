package cn.autoforged.star_sword_mod_1785589476.client;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * <b>P1-C 外部热键 5 检查点</b>。
 *
 * <p>排查顺序约定：{@code hotkey.proc → hotkey.detect → hotkey.write →
 * nativecmd.consume → deathtrap.panic}。任何一环缺失，{@code agent status} 会显示
 * “缺哪行=断在哪”，而不是只报一个笼统的 dead。
 */
public final class HotkeyCheckpoints {

    public static final String PROC = "hotkey.proc";
    public static final String DETECT = "hotkey.detect";
    public static final String WRITE = "hotkey.write";
    public static final String CONSUME = "nativecmd.consume";
    public static final String PANIC = "deathtrap.panic";

    private static final String[] ORDER = {PROC, DETECT, WRITE, CONSUME, PANIC};
    private static final Map<String, Long> LAST = new LinkedHashMap<>();
    private static final Map<String, Integer> COUNT = new LinkedHashMap<>();

    private HotkeyCheckpoints() {
    }

    public static synchronized void mark(String name) {
        if (name == null) {
            return;
        }
        LAST.put(name, System.currentTimeMillis());
        COUNT.merge(name, 1, Integer::sum);
    }

    public static synchronized boolean alive() {
        for (String name : ORDER) {
            if (!LAST.containsKey(name)) {
                return false;
            }
        }
        return true;
    }

    /** 第一处缺失（按固定顺序）；全在返回空串。 */
    public static synchronized String firstMissing() {
        long previous = -1L;
        for (String name : ORDER) {
            Long at = LAST.get(name);
            if (at == null) {
                return name;
            }
            if (at < previous) {
                return name + "(out-of-order)";
            }
            previous = at;
        }
        return "";
    }

    /** 一行状态：{@code hotkey=alive|dead missing=...}。 */
    public static synchronized String describe() {
        String missing = firstMissing();
        StringBuilder counts = new StringBuilder();
        for (String name : ORDER) {
            if (counts.length() > 0) {
                counts.append(',');
            }
            counts.append(name.substring(name.indexOf('.') + 1))
                    .append('=').append(COUNT.getOrDefault(name, 0));
        }
        return "hotkey=" + (missing.isEmpty() ? "alive" : "dead")
                + (missing.isEmpty() ? "" : " missing=" + missing)
                + " " + counts;
    }

    /** 5 检查点排查表（进 docs / status）。 */
    public static String troubleshootingTable() {
        return "| 缺哪行 | 断在哪 | 先看 |\n"
                + "|---|---|---|\n"
                + "| hotkey.proc | 键盘事件没到我们（Mixin 未加载/被更高优先级吞） | MixinProbe + KeyboardHandlerKeyMixin |\n"
                + "| hotkey.detect | 到了但组合键没匹配（键码/修饰键） | 配置 deathtrap.panic.key + InputConstants |\n"
                + "| hotkey.write | 匹配了但 hardClose 没执行（异常/线程） | ClientScreenBypass / 客户端线程 |\n"
                + "| nativecmd.consume | native 命令没被消费（目录/PID/权限） | nativecmd 目录 + 进程 PID |\n"
                + "| deathtrap.panic | 消费了但计数/日志没落（异常被吞） | FakeDeathScreenGuard.notePanic + 日志 |\n";
    }

    public static synchronized void reset() {
        LAST.clear();
        COUNT.clear();
    }
}
