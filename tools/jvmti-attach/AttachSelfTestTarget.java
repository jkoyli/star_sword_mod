import java.util.Locale;

/**
 * SelfTest 专用的 dummy 目标 JVM（<b>不是</b>产品代码，只用于自测 attach 器）。
 *
 * <h2>它模拟什么</h2>
 * <p>通用的"目标进程重启/启动握手"时序是：先启动 → 可能自我重启 → 在<b>新</b>进程里
 * 用 {@code System.setProperty} 设置一个"就绪"标记。本类用环境变量控制"启动时先设什么值"、
 * "过多久设置期望值"和"多久后退出"，用来验证 attach 器的：
 * <ul>
 *   <li>能 attach 并读到目标系统属性；</li>
 *   <li>能轮询等到标记变成期望值（而不是一次性读不到就失败）；</li>
 *   <li>原 PID 消失后能跟随到相同 displayName 的新 PID（自测里启动两个参数完全相同的
 *       dummy，靠环境变量区分行为，从而让 displayName 一致——这正是跟随逻辑的匹配依据）。</li>
 * </ul>
 *
 * <h2>环境变量（全部使用中性属性名/值）</h2>
 * <pre>
 *   ATTACH_SELFTEST_TOKEN             启动时立刻 setProperty("attach.selftest.token", ...)，用于确认"attach 到了正确的 JVM"
 *   ATTACH_SELFTEST_MARKER_PROP       延迟设置的标记属性名（默认 READY）
 *   ATTACH_SELFTEST_MARKER_VALUE      标记属性期望值（默认 1）
 *   ATTACH_SELFTEST_MARKER_INITIAL    启动时先设置一个"不等于期望值"的值（如 0；默认空=不设）
 *   ATTACH_SELFTEST_MARKER_DELAY_MS   启动后多久把标记设成期望值（默认 3000）
 *   ATTACH_SELFTEST_EXIT_AFTER_MS     启动后多久退出；0=一直活着直到被杀（默认 0）
 * </pre>
 *
 * <p>参数只用于制造 displayName（自测要求两个 dummy 的程序参数完全一致），本身不读取。
 */
public final class AttachSelfTestTarget {

    private AttachSelfTestTarget() {
    }

    public static void main(String[] args) throws Exception {
        String token = env("ATTACH_SELFTEST_TOKEN", "");
        String markerProp = env("ATTACH_SELFTEST_MARKER_PROP", "READY");
        String markerValue = env("ATTACH_SELFTEST_MARKER_VALUE", "1");
        String markerInitial = env("ATTACH_SELFTEST_MARKER_INITIAL", "");
        long markerDelayMs = parseLong(env("ATTACH_SELFTEST_MARKER_DELAY_MS", "3000"), 3000L);
        long exitAfterMs = parseLong(env("ATTACH_SELFTEST_EXIT_AFTER_MS", "0"), 0L);

        if (!token.isEmpty()) {
            System.setProperty("attach.selftest.token", token);
        }
        if (!markerInitial.isEmpty()) {
            System.setProperty(markerProp, markerInitial);
        }
        System.out.println("TARGET READY pid=" + ProcessHandle.current().pid()
                + " token=" + token
                + " markerProp=" + markerProp
                + " markerInitial=" + markerInitial
                + " markerDelayMs=" + markerDelayMs
                + " exitAfterMs=" + exitAfterMs);
        System.out.flush();

        long start = System.currentTimeMillis();
        long markerAt = start + markerDelayMs;
        long exitAt = exitAfterMs > 0L ? start + exitAfterMs : Long.MAX_VALUE;
        boolean markerSet = false;
        while (true) {
            long now = System.currentTimeMillis();
            if (!markerSet && now >= markerAt) {
                System.setProperty(markerProp, markerValue);
                markerSet = true;
                System.out.println("TARGET MARKER " + markerProp + "=" + markerValue + " at "
                        + (now - start) + "ms");
                System.out.flush();
            }
            if (now >= exitAt) {
                System.out.println("TARGET EXIT at " + (now - start) + "ms");
                System.out.flush();
                return;
            }
            if (markerSet && exitAt == Long.MAX_VALUE) {
                // 标记已设置且要求长期存活：此后只有被父进程 kill 才会结束
                Thread.sleep(60_000L);
                continue;
            }
            Thread.sleep(Math.min(100L, Math.max(10L, Math.min(markerAt - now, exitAt - now))));
        }
    }

    private static String env(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static long parseLong(String value, long defaultValue) {
        try {
            return Long.parseLong(value.trim().toLowerCase(Locale.ROOT));
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
