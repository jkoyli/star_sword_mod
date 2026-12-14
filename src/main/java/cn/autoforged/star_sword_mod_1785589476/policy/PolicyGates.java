package cn.autoforged.star_sword_mod_1785589476.policy;

import java.util.Locale;

/**
 * 运行时开关读取的<b>唯一薄入口</b>（P1–P5 共用）。
 *
 * <p>所有能力都必须经过这里读值，而不是自己解析系统属性/JSON：
 * <ul>
 *   <li>策略运行时未启动（编辑器自检、早期 mixin、测试）⇒ 用 {@link PolicyCatalog} 的代码默认；</li>
 *   <li>启动成功后 ⇒ 200ms 热加载的 {@link PolicyRuntime.Snapshot}；</li>
 *   <li>读取异常 ⇒ fail-open 到保守默认，并把原因计数交给调用方。</li>
 * </ul>
 *
 * <p>纯 JDK，无 Minecraft/Forge import。
 */
public final class PolicyGates {

    private PolicyGates() {
    }

    /** 当前值；运行时不可用/为空/非法时返回该开关的代码默认。 */
    public static String value(String id) {
        PolicySwitch item = PolicyCatalog.get(id);
        String fallback = item == null ? "" : item.defaultValue();
        try {
            PolicyRuntime runtime = PolicyBootstrap.get();
            if (runtime != null) {
                PolicyRuntime.Snapshot snapshot = runtime.snapshot();
                if (snapshot != null) {
                    String value = snapshot.value(id);
                    if (value != null && !value.isBlank() && (item == null || item.accepts(value))) {
                        return value;
                    }
                }
            }
        } catch (Throwable ignored) {
            // fail-open：按代码默认继续，调用方不应因为策略文件坏掉而崩溃。
        }
        return fallback;
    }

    public static boolean is(String id, String expected) {
        return expected != null && expected.equalsIgnoreCase(value(id));
    }

    public static boolean on(String id) {
        return "on".equalsIgnoreCase(value(id));
    }

    /** P2：无条件关屏总闸。 */
    public static boolean closeAll() {
        return on("deathtrap.closeall");
    }

    /** P1：panic 键盘入口。 */
    public static boolean panicEnabled() {
        return on("deathtrap.panic");
    }

    /** P3：准入档位（1/2/3）；非法值回落 1。 */
    public static int admissionTier() {
        String raw = value("pluginguard.tier");
        try {
            int tier = Integer.parseInt(raw.trim());
            return tier >= 1 && tier <= 3 ? tier : 1;
        } catch (RuntimeException ignored) {
            return 1;
        }
    }

    /** P3：学习/准入调度只在 tier=3 且 learn != off 时生效。 */
    public static boolean admissionEnabled() {
        return admissionTier() >= 3 && !is("learn", "off");
    }

    /** P3：运行时四态（off/scan/enforced/contested）。 */
    public static String admissionState(boolean contested) {
        if (admissionTier() < 3 || is("learn", "off")) {
            return "off";
        }
        if (contested) {
            return "contested";
        }
        return "enforced";
    }

    /** P4：某能力是否处于 enforce（report 返回 false）。 */
    public static boolean enforce(String id) {
        String value = value(id).toLowerCase(Locale.ROOT);
        return "enforce".equals(value) || "deny".equals(value) || "interrupt".equals(value);
    }

    /** P4：某能力是否只记录。 */
    public static boolean report(String id) {
        return "report".equalsIgnoreCase(value(id));
    }
}
