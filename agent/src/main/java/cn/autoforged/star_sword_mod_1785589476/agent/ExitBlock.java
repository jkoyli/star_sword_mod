package cn.autoforged.star_sword_mod_1785589476.agent;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@code exitblock} 的运行档位与统计（agent 侧）。
 *
 * <p>四个档位：
 * <ul>
 *   <li>{@link Mode#OFF}：不注册变换器，任何类都不改写（panic）。</li>
 *   <li>{@link Mode#SCAN}（<b>默认</b>）：<b>唯一零改写档</b>——类加载时只记录"含
 *       exit/halt 调用点"的类名与位置，<b>一个字节都不写</b>；不安装桥接、不改常量池。</li>
 *   <li>{@link Mode#LOG}：把调用点改写成我方桥接调用；桥接记录命中后<b>照常执行</b>
 *       原来的 {@code System.exit}/{@code Runtime.halt}。用户看到"谁在退出 JVM"，行为不变。</li>
 *   <li>{@link Mode#BLOCK}：同样的改写；桥接记录 WARN 后<b>不执行</b>原调用，只返回默认值。</li>
 * </ul>
 *
 * <p><b>为什么默认改成 scan</b>：log/block 都会改写第三方模组的字节（log 也是改写），
 * 一旦对方对自己的 class 字节做校验就可能出现兼容性问题。scan 是"只看不动"的档，
 * 默认值必须是最小干预的那一档（⑨ 遗留账，2026-12-12 统一）。
 *
 * <p><b>panic</b>：系统属性 {@value #PROP_MODE} 是唯一事实来源。agent 启动时把
 * {@code exitblock=} 参数写进该属性；运行期把它改成 {@code off}，桥接会在下一次命中时
 * 立即放行原调用。已改写的类不需要还原（桥接按属性决定行为）。
 */
public final class ExitBlock {

    /** 系统属性：{@code off|log|block}。agent 参数与 panic 都写这里。 */
    public static final String PROP_MODE = "star_sword.exitblock";

    /** 已改写类数（agent 侧，供状态行读取）。 */
    public static final String PROP_REWRITTEN = "star_sword.exitblock.rewritten";

    /** 已改写调用点数（agent 侧）。 */
    public static final String PROP_SITES = "star_sword.exitblock.sites";

    /** 已扫描到的调用点数（scan 档；agent 侧）。 */
    public static final String PROP_SCANNED_SITES = "star_sword.exitblock.scannedSites";

    /** 扫描命中过 exit/halt 调用点的类（`|` 分隔；只保留最近 N 个，供状态行展示）。 */
    public static final String PROP_SCANNED_CLASSES = "star_sword.exitblock.scannedClasses";

    /** 桥接类（模组侧 {@code AgentHooks}）；生成代码只调用它。 */
    public static final String BRIDGE_CLASS =
            "cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks";

    /** 我方包前缀：一律不改写（豁免）。 */
    public static final String OWN_PREFIX = "cn.autoforged.star_sword_mod_1785589476.";

    public enum Mode {
        OFF,
        LOG,
        BLOCK
    }

    private static final AtomicLong REWRITTEN_CLASSES = new AtomicLong();
    private static volatile Mode lastObservedMode;
    private static final AtomicLong REWRITTEN_SITES = new AtomicLong();
    private static final AtomicLong SCANNED_SITES = new AtomicLong();
    private static final java.util.Set<String> SCANNED_CLASSES =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    private ExitBlock() {
    }

    /** 解析档位；空/非法 = {@link Mode#LOG}（默认开启、只记录；scan 已删除）。 */
    public static Mode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Mode.LOG;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "off", "0", "false", "no", "disable", "disabled", "panic" -> Mode.OFF;
            case "block", "1", "true", "yes", "on", "enforce" -> Mode.BLOCK;
            case "scan", "readonly", "read-only", "audit", "log", "record", "dryrun", "dry-run" -> Mode.LOG;
            default -> Mode.LOG;
        };
    }

    /** 当前档位（读系统属性；每次调用都读，panic 立即生效）。 */
    public static Mode current() {
        try {
            // policy.state 优先；agent option/-D 只在策略运行时尚未写出 state 时回退。
            String fromPolicy = PolicyStateView.value("exitblock");
            Mode mode = parse(fromPolicy != null ? fromPolicy : System.getProperty(PROP_MODE));
            Mode previous = lastObservedMode;
            if (previous != mode) {
                lastObservedMode = mode;
                if (previous != null) {
                    AgentLog.infoAlways("exitblock.mode.reload old="
                            + previous.name().toLowerCase(Locale.ROOT)
                            + " new=" + mode.name().toLowerCase(Locale.ROOT)
                            + " source=" + currentSource()
                            + " scope=new-classes");
                }
            }
            return mode;
        } catch (Throwable ignored) {
            return Mode.LOG;
        }
    }

    /** 当前档位来源（诊断日志）：policy.state / -D / default。 */
    public static String currentSource() {
        try {
            if (PolicyStateView.value("exitblock") != null) {
                return "policy.state";
            }
            String prop = System.getProperty(PROP_MODE);
            return prop == null || prop.isBlank() ? "default" : "-D";
        } catch (Throwable ignored) {
            return "default";
        }
    }

    /** 当前档位名（小写；状态展示用）。 */
    public static String modeName() {
        return current().name().toLowerCase(Locale.ROOT);
    }

    /** 由 {@link StarSwordAgent} 在初始化时发布档位；桥接与状态行都读这个属性。 */
    public static void publish(Mode mode) {
        Mode effective = mode == null ? Mode.LOG : mode;
        try {
            System.setProperty(PROP_MODE, effective.name().toLowerCase(Locale.ROOT));
        } catch (Throwable ignored) {
            // 安全管理器拒绝写属性：桥接回落到默认 scan（零改写），不影响任何字节
        }
    }

    /** 记录一次成功改写（一个类 + 若干调用点）。 */
    static void noteRewrite(int sites) {
        if (sites <= 0) {
            return;
        }
        long classes = REWRITTEN_CLASSES.incrementAndGet();
        long totalSites = REWRITTEN_SITES.addAndGet(sites);
        try {
            System.setProperty(PROP_REWRITTEN, Long.toString(classes));
            System.setProperty(PROP_SITES, Long.toString(totalSites));
        } catch (Throwable ignored) {
            // 只影响状态展示
        }
    }

    /**
     * 记录一次 scan 命中（scan 档：<b>不写任何字节</b>，只记录类名与调用点位置）。
     *
     * <p>与 {@link #noteRewrite} 严格分离：scan 的计数绝不能混进"已改写类数"，
     * 否则状态行会把"只看不动"谎报成"改了 N 个类"。
     */
    public static void noteScan(String binaryName, int sites) {
        if (sites <= 0) {
            return;
        }
        SCANNED_SITES.addAndGet(sites);
        if (binaryName != null && SCANNED_CLASSES.size() < 64) {
            SCANNED_CLASSES.add(binaryName);
        }
        try {
            System.setProperty(PROP_SCANNED_SITES, Long.toString(SCANNED_SITES.get()));
            System.setProperty(PROP_SCANNED_CLASSES, String.join("|", SCANNED_CLASSES));
        } catch (Throwable ignored) {
            // 只影响状态展示
        }
    }

    /** 已改写类数（本进程）。 */
    public static long rewrittenClasses() {
        return REWRITTEN_CLASSES.get();
    }

    /** 已改写调用点数（本进程）。 */
    public static long rewrittenSites() {
        return REWRITTEN_SITES.get();
    }

    /** 已扫描到的调用点数（scan 档；本进程）。 */
    public static long scannedSites() {
        return SCANNED_SITES.get();
    }

    /** 扫描命中过 exit/halt 的类数（scan 档；最多保留 64 个类名）。 */
    public static int scannedClasses() {
        return SCANNED_CLASSES.size();
    }

    /** 测试/换档清理。 */
    public static void resetStats() {
        REWRITTEN_CLASSES.set(0L);
        REWRITTEN_SITES.set(0L);
        SCANNED_SITES.set(0L);
        SCANNED_CLASSES.clear();
        try {
            System.setProperty(PROP_REWRITTEN, "0");
            System.setProperty(PROP_SITES, "0");
            System.setProperty(PROP_SCANNED_SITES, "0");
            System.setProperty(PROP_SCANNED_CLASSES, "");
        } catch (Throwable ignored) {
            // 只影响状态展示
        }
    }
}
