package cn.autoforged.star_sword_mod_1785589476.admission;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <b>P3 准入持有表（进程内持久）</b>：被拒绝 jar 的类在这里登记，
 * ClassFileLoadHook 侧只需问 {@link #isHeld(String)} 就能“不加载/不生效”。
 *
 * <p>登记项带 <b>来源标记</b>（{@code sha12|Vn}）：trust 变化撤销 V2–V9/V11 时，
 * 只摘掉对应向量的标记；V1 的标记永远保留（{@link AdmissionVector#V1} 是进程内不可逆）。
 * 这样既不会把 V1 的持有误删，也不会让回滚变成“假撤销”。
 *
 * <p>其它向量（V3/V4/V5/V6/V7/V8/V9/V11）的“标记表”也放在这里：
 * 它们不是字节操作，而是准入层的登记，供 CFLH / 事件入口 / 状态行读取。
 *
 * <p>纯 JDK；不写盘。
 */
public final class AdmissionHold {

    /** 类内部名 → 来源标记集合（{@code sha12|Vn}）。 */
    private static final Map<String, Set<String>> HELD = new ConcurrentHashMap<>();

    private static final Set<String> SERVICES = ConcurrentHashMap.newKeySet();
    private static final Set<String> CFT = ConcurrentHashMap.newKeySet();
    private static final Set<String> EVENT_LISTENERS = ConcurrentHashMap.newKeySet();
    private static final Set<String> TRAP_SCREENS = ConcurrentHashMap.newKeySet();
    private static final Set<String> ENTITY_ENTRIES = ConcurrentHashMap.newKeySet();
    private static final Set<String> SCHEDULING = ConcurrentHashMap.newKeySet();
    private static final Set<String> REFLECTION_ENTRIES = ConcurrentHashMap.newKeySet();
    private static final Set<String> PLATFORM_STRUCTURES = ConcurrentHashMap.newKeySet();

    private static volatile boolean attachDenied;

    private AdmissionHold() {
    }

    // ===================== 类持有 =====================

    /** 登记一个被持有的类；{@code vectorId} 为空时按 {@code V1} 处理（持久不可撤销）。 */
    public static void hold(String className, String sha12, String vectorId) {
        String key = internalName(className);
        if (key.isEmpty()) {
            return;
        }
        String sha = sha12 == null ? "" : sha12.toLowerCase(Locale.ROOT);
        String vector = vectorId == null || vectorId.isBlank() ? "V1" : vectorId.trim();
        HELD.computeIfAbsent(key, ignored -> ConcurrentHashMap.newKeySet())
                .add(sha + "|" + vector);
    }

    /** 该内部名是否被持有（CFLH 的唯一查询入口）。 */
    public static boolean isHeld(String className) {
        Set<String> markers = HELD.get(internalName(className));
        return markers != null && !markers.isEmpty();
    }

    /** 持有来源（{@code sha12|Vn}）；未持有返回空集。 */
    public static Set<String> holders(String className) {
        Set<String> markers = HELD.get(internalName(className));
        return markers == null ? Set.of() : Set.copyOf(markers);
    }

    public static int heldCount() {
        return HELD.size();
    }

    public static List<String> heldNames() {
        return List.copyOf(HELD.keySet());
    }

    /** 撤销某个 jar 的某个向量的持有标记（V1 调用方永远不会传）。 */
    public static int release(String sha12, String vectorId) {
        if (sha12 == null || vectorId == null) {
            return 0;
        }
        String marker = sha12.toLowerCase(Locale.ROOT) + "|" + vectorId.trim();
        int removed = 0;
        for (Map.Entry<String, Set<String>> entry : HELD.entrySet()) {
            Set<String> markers = entry.getValue();
            if (markers.remove(marker)) {
                removed++;
            }
            if (markers.isEmpty()) {
                HELD.remove(entry.getKey(), markers);
            }
        }
        return removed;
    }

    // ===================== 向量标记表 =====================

    public static void markServices(Collection<String> services) {
        addAll(SERVICES, services);
    }

    public static void clearServices(Collection<String> services) {
        removeAll(SERVICES, services);
    }

    public static Set<String> services() {
        return Set.copyOf(SERVICES);
    }

    public static boolean hasAllServices(Collection<String> services) {
        return services != null && !services.isEmpty() && SERVICES.containsAll(services);
    }

    public static void markCft(Collection<String> classes) {
        addAll(CFT, classes);
    }

    public static void clearCft(Collection<String> classes) {
        removeAll(CFT, classes);
    }

    public static Set<String> cft() {
        return Set.copyOf(CFT);
    }

    public static void markEventListeners(Collection<String> classes) {
        addAll(EVENT_LISTENERS, classes);
    }

    public static void clearEventListeners(Collection<String> classes) {
        removeAll(EVENT_LISTENERS, classes);
    }

    public static Set<String> eventListeners() {
        return Set.copyOf(EVENT_LISTENERS);
    }

    /** {@link TrapScreenSink} 的单条入口。 */
    public static void markTrapScreen(String className, String sha12) {
        if (className != null && !className.isBlank()) {
            TRAP_SCREENS.add(className);
        }
    }

    public static void markTrapScreens(Collection<String> classes) {
        addAll(TRAP_SCREENS, classes);
    }

    public static void clearTrapScreens(Collection<String> classes) {
        removeAll(TRAP_SCREENS, classes);
    }

    public static Set<String> trapScreens() {
        return Set.copyOf(TRAP_SCREENS);
    }

    public static boolean hasAllTrapScreens(Collection<String> classes) {
        return classes != null && !classes.isEmpty() && TRAP_SCREENS.containsAll(classes);
    }

    public static void markEntityEntries(Collection<String> classes) {
        addAll(ENTITY_ENTRIES, classes);
    }

    public static void clearEntityEntries(Collection<String> classes) {
        removeAll(ENTITY_ENTRIES, classes);
    }

    public static Set<String> entityEntries() {
        return Set.copyOf(ENTITY_ENTRIES);
    }

    public static void markScheduling(Collection<String> classes) {
        addAll(SCHEDULING, classes);
    }

    public static void clearScheduling(Collection<String> classes) {
        removeAll(SCHEDULING, classes);
    }

    public static Set<String> scheduling() {
        return Set.copyOf(SCHEDULING);
    }

    public static void markReflectionEntries(Collection<String> classes) {
        addAll(REFLECTION_ENTRIES, classes);
    }

    public static void clearReflectionEntries(Collection<String> classes) {
        removeAll(REFLECTION_ENTRIES, classes);
    }

    public static Set<String> reflectionEntries() {
        return Set.copyOf(REFLECTION_ENTRIES);
    }

    public static void markPlatformStructures(Collection<String> targets) {
        addAll(PLATFORM_STRUCTURES, targets);
    }

    public static void clearPlatformStructures(Collection<String> targets) {
        removeAll(PLATFORM_STRUCTURES, targets);
    }

    public static Set<String> platformStructures() {
        return Set.copyOf(PLATFORM_STRUCTURES);
    }

    // ===================== V2 =====================

    public static void denyAttach(boolean denied) {
        attachDenied = denied;
    }

    /** V2 是否已登记“拒绝 attach”（执行器/状态行读取）。 */
    public static boolean attachDenied() {
        return attachDenied;
    }

    // ===================== 诊断 =====================

    public static String describe() {
        return "held=" + HELD.size()
                + " services=" + SERVICES.size()
                + " cft=" + CFT.size()
                + " listeners=" + EVENT_LISTENERS.size()
                + " traps=" + TRAP_SCREENS.size()
                + " entities=" + ENTITY_ENTRIES.size()
                + " scheduling=" + SCHEDULING.size()
                + " reflect=" + REFLECTION_ENTRIES.size()
                + " structures=" + PLATFORM_STRUCTURES.size()
                + " attachDeny=" + (attachDenied ? 1 : 0);
    }

    /** 测试/重载用：清空所有登记。 */
    public static void resetForTest() {
        HELD.clear();
        SERVICES.clear();
        CFT.clear();
        EVENT_LISTENERS.clear();
        TRAP_SCREENS.clear();
        ENTITY_ENTRIES.clear();
        SCHEDULING.clear();
        REFLECTION_ENTRIES.clear();
        PLATFORM_STRUCTURES.clear();
        attachDenied = false;
    }

    private static void addAll(Set<String> target, Collection<String> values) {
        if (values == null) {
            return;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                target.add(value);
            }
        }
    }

    private static void removeAll(Set<String> target, Collection<String> values) {
        if (values == null) {
            return;
        }
        for (String value : values) {
            if (value != null) {
                target.remove(value);
            }
        }
    }

    /** 内部名归一化：{@code a.b.C} / {@code a/b/C} 都接受。 */
    public static String internalName(String className) {
        if (className == null) {
            return "";
        }
        String value = className.trim().replace('.', '/');
        return value.startsWith("/") ? value.substring(1) : value;
    }

    /** 内部名 → 点分名（native 通道要求）。 */
    public static String dottedName(String className) {
        return internalName(className).replace('/', '.');
    }

    /** 当前所有被持有的类名（内部名，去重）。 */
    public static List<String> snapshotHeld() {
        return new ArrayList<>(new LinkedHashSet<>(HELD.keySet()));
    }
}
