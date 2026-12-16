package cn.autoforged.star_sword_early;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * 进场层（Early Entry）的公共动作：<b>只做不依赖游戏类的事</b>。
 *
 * <p>两个服务实现（{@link EarlyDiscoveryHook} / {@link EarlyEntryService}）在 ModLauncher
 * 最早期被调用。此时代码还不能碰 Minecraft / Forge 的类，也不该因为本模组的任何异常阻断启动，
 * 因此这里只做四件事，每一步单独吞掉 {@link Throwable}：
 * <ol>
 *   <li>写 {@code logs/star_sword_early.marker}（at / pid / entry / order）；</li>
 *   <li>设置 {@code star_sword.earlyentry}；</li>
 *   <li>设置 {@code order.premain=first}；</li>
 *   <li>反射调用 {@code policy.PolicyBootstrap.start()}（进程内单例；类不存在时静默跳过）。</li>
 * </ol>
 *
 * <p>纯 JDK：不 import 任何 {@code net.minecraft*} / {@code net.minecraftforge*}。
 */
final class EntryActivation {

    /** 进场标记：{@code off} 时两个服务都退化成 no-op。 */
    static final String PROP_ENTRY = "star_sword.earlyentry";

    /** 进场顺序标记：{@code first} 表示我方在最早的 ITDS 阶段就已执行过。 */
    static final String PROP_ORDER = "order.premain";

    /** 本次实际选中的进场机制（its/itds+helper/premain-* / runtime-attach）。 */
    static final String PROP_SELECTED = EntryEarlyAttach.PROP_SELECTED;

    /** T-1 helper 预启动状态：pending/ok/fail/skipped/off。 */
    static final String PROP_PRESTART = EntryEarlyAttach.PROP_PRESTART;

    /** 预启动失败原因（回退到运行期 attach 时必写）。 */
    static final String PROP_FALLBACK = EntryEarlyAttach.PROP_FALLBACK;

    /** 固定布局：日志目录相对游戏目录。 */
    static final String MARKER_RELATIVE = "logs/star_sword_early.marker";

    /** 覆盖游戏目录（测试 / agent 诊断用）；缺省回落到 {@code user.dir}。 */
    static final String PROP_GAME_DIR = "star_sword.gamedir";

    static final String VALUE_OFF = "off";
    static final String ORDER_FIRST = "first";

    private static final String POLICY_BOOTSTRAP =
            "cn.autoforged.star_sword_mod_1785589476.policy.PolicyBootstrap";

    /** 每个入口只在真正的失败路径上打一行；正常缺省不产生噪声。 */
    private static final String WARN_PREFIX = "[star_sword:entry] WARN ";

    private EntryActivation() {
    }

    /** {@code -Dstar_sword.earlyentry=off} ⇒ 两个服务都只保留可加载的空实现。 */
    static boolean isOff() {
        try {
            String value = System.getProperty(PROP_ENTRY);
            return value != null && VALUE_OFF.equalsIgnoreCase(value.trim());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 执行一次进场动作。
     *
     * @param tag        标记值（{@code itds} / {@code its}）
     * @param gameDirArg 由服务接口传入的游戏目录；{@code null}/空时用 {@link #PROP_GAME_DIR}
     * @return 是否真正执行（off 或参数非法时返回 {@code false}）
     */
    /**
     * 幂等进场：本 JVM 已经进场过（{@code star_sword.earlyentry} 非空）就静默跳过。
     *
     * <p>供 provider {@code clinit} 与后置的 {@code initialize}/回调共用：谁先到谁激活，
     * 后来的调用不重复写 marker、不重复起 T-1 helper、也不打 duplicate 告警。
     * 这样即便后续 onLoad/initialize 被对手摘掉席位，clinit 里的 marker/预启动仍然保留。
     */
    static boolean activateOnce(String tag, String gameDirArg) {
        if (tag == null || tag.isBlank() || isOff()) {
            return false;
        }
        String previous = null;
        try {
            previous = System.getProperty(PROP_ENTRY);
        } catch (Throwable ignored) {
            // property read is best effort
        }
        if (previous != null && !previous.isBlank()) {
            return false;
        }
        return activate(tag, gameDirArg);
    }

    static boolean activate(String tag, String gameDirArg) {
        if (tag == null || tag.isBlank() || isOff()) {
            return false;
        }
        boolean wrote = false;
        String previous = null;
        try {
            previous = System.getProperty(PROP_ENTRY);
        } catch (Throwable ignored) {
            // property read is best effort
        }
        if (previous != null && !previous.isBlank()) {
            warn("entry.activate.duplicate tag=" + tag + " previous=" + previous);
        }

        try {
            System.setProperty(PROP_ENTRY, tag);
            System.setProperty(PROP_ORDER, ORDER_FIRST);
        } catch (Throwable t) {
            warn("set properties failed: " + t);
        }

        try {
            writeMarker(tag, gameDirArg);
            wrote = true;
        } catch (Throwable t) {
            warn("write marker failed: " + t);
        }

        // Timing verification (measurement only): emit one timestamped line to the
        // process stdout so the entry point can be ordered against other services'
        // stdout output in the same launch. No behaviour change.
        try {
            System.out.println("[star_sword:timing] at=" + Instant.now()
                    + " nano=" + System.nanoTime()
                    + " event=entry.activate tag=" + tag
                    + " order.premain=" + ORDER_FIRST
                    + " pid=" + currentPid());
        } catch (Throwable ignored) {
            // diagnostic only
        }

        startPolicy();
        // 3-0/3-2：服务层最早时机启动 T-1 helper 预启动（不要求改启动器参数）。
        // 异步执行；失败只写 entry.fallback，由运行期 attach 兜底。
        try {
            EntryEarlyAttach.startIfEnabled(tag);
        } catch (Throwable t) {
            warn("early prestart failed: " + t);
        }
        return wrote;
    }

    /** 标记文件路径（供 {@link EarlyEntryProbe} 与测试断言）。 */
    static Path markerPath() {
        return gameDir().resolve(MARKER_RELATIVE);
    }

    static Path gameDir() {
        try {
            String override = System.getProperty(PROP_GAME_DIR);
            if (override != null && !override.isBlank()) {
                return Paths.get(override.trim());
            }
            String userDir = System.getProperty("user.dir");
            if (userDir != null && !userDir.isBlank()) {
                return Paths.get(userDir);
            }
        } catch (Throwable ignored) {
            // 路径解析失败时退到相对路径，写入失败也只是告警。
        }
        return Paths.get(".");
    }

    private static void writeMarker(String tag, String gameDirArg) throws IOException {
        Path target = markerPath();
        try {
            String arg = gameDirArg;
            if (arg != null && !arg.isBlank()) {
                target = Paths.get(arg.trim()).resolve(MARKER_RELATIVE);
            }
        } catch (Throwable t) {
            warn("bad game dir '" + gameDirArg + "': " + t);
        }

        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        StringBuilder text = new StringBuilder(96);
        text.append("at=").append(Instant.now()).append(System.lineSeparator());
        text.append("pid=").append(currentPid()).append(System.lineSeparator());
        text.append("entry=").append(tag).append(System.lineSeparator());
        text.append("order.premain=").append(ORDER_FIRST).append(System.lineSeparator());
        text.append("entry.selected=").append(tag).append(System.lineSeparator());
        Files.writeString(target, text.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
    }

    private static long currentPid() {
        try {
            return ProcessHandle.current().pid();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    /**
     * 反射调用 {@code PolicyBootstrap.start()}（进程内唯一实例）。
     *
     * <p>为什么不是 {@code new PolicyRuntime().start()}：那会绕过单例，起两个 200ms
     * 轮询线程，并让 {@code AgentStatus} 读不到同一份快照。这里只认静态
     * {@code start()}，找不到类（极早的独立合入）时静默跳过。
     */
    static void startPolicy() {
        try {
            Class<?> type = Class.forName(POLICY_BOOTSTRAP);
            Method start = type.getMethod("start");
            if (!Modifier.isStatic(start.getModifiers())) {
                warn("PolicyBootstrap.start() is not static");
                return;
            }
            start.setAccessible(true);
            start.invoke(null);
        } catch (ClassNotFoundException notYetThere) {
            // 独立合入顺序兜底：不是错误。
        } catch (Throwable t) {
            warn("PolicyBootstrap.start() failed: " + t);
        }
    }

    static void warn(String message) {
        try {
            System.err.println(WARN_PREFIX + message);
        } catch (Throwable ignored) {
            // 连 stderr 都写不了时保持静默：绝不阻断启动。
        }
    }
}
