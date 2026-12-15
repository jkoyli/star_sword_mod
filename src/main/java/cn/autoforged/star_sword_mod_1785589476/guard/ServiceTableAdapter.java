package cn.autoforged.star_sword_mod_1785589476.guard;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 4-1：F2 serviceGuard enforce 的 ModLauncher 适配器（真的从服务表摘除条目）。
 *
 * <p>默认 {@code serviceGuard=report} 不会调用本类；只有显式 {@code enforce} 才执行。
 * 适配器通过受控反射修改 ModLauncher 的：
 * <ul>
 *   <li>{@code Launcher.transformationServicesHandler.serviceLookup}（ITS 表）；</li>
 *   <li>{@code Launcher.launchPlugins.plugins}（LPS 表）。</li>
 * </ul>
 * 只移除 {@link Plan#entriesToRemove()} 中点名的 provider 类；找不到 ModLauncher
 * （离线/测试/编辑器进程）或任何反射失败都 fail-open 并记日志，绝不抛到调用方。
 *
 * <p>边界（如实声明）：已经注册进 {@code TransformStore} 的 transform 链不会撤销，
 * 也不会重跑已完成的转换；本适配器只把条目从运行期服务表摘掉，并记录移除数量。
 */
public final class ServiceTableAdapter {

    private static final AtomicLong REMOVED_TOTAL = new AtomicLong();
    private static final AtomicLong FAILURES = new AtomicLong();
    private static volatile String lastDetail = "";

    private ServiceTableAdapter() {
    }

    /** 按 plan 移除未授权服务表条目；返回本次实际移除数。任何异常 fail-open。 */
    public static int removeUnauthorized(Plan plan) {
        if (plan == null || plan.entriesToRemove().isEmpty()) {
            return 0;
        }
        try {
            ClassLoader loader = ServiceTableAdapter.class.getClassLoader();
            Class<?> launcherType = Class.forName("cpw.mods.modlauncher.Launcher", false, loader);
            Object root = fieldValue(null, launcherType, "INSTANCE");
            if (root == null) {
                return 0;
            }
            List<String> removed = new ArrayList<>();
            Object servicesHandler = fieldValue(root, root.getClass(), "transformationServicesHandler");
            if (servicesHandler != null) {
                Object lookup = fieldValue(servicesHandler, servicesHandler.getClass(), "serviceLookup");
                if (lookup instanceof Map<?, ?> map) {
                    removeFromServiceMap(map, plan, removed);
                }
            }
            Object launchPlugins = fieldValue(root, root.getClass(), "launchPlugins");
            if (launchPlugins != null) {
                Object plugins = fieldValue(launchPlugins, launchPlugins.getClass(), "plugins");
                if (plugins instanceof Map<?, ?> map) {
                    removeFromPluginMap(map, plan, removed);
                }
            }
            if (!removed.isEmpty()) {
                REMOVED_TOTAL.addAndGet(removed.size());
                lastDetail = "removed=" + removed.size() + " entries=" + String.join(",", removed);
                GuardSupport.emit("service.enforce.removed", "count=" + removed.size()
                        + " entries=" + String.join(",", removed)
                        + " note=transform-store-not-unwound");
            }
            return removed.size();
        } catch (Throwable t) {
            FAILURES.incrementAndGet();
            lastDetail = "adapter-failed " + t.getClass().getSimpleName();
            GuardSupport.emit("service.enforce.adapter.fail",
                    "reason=" + t.getClass().getSimpleName() + " action=failOpen");
            return 0;
        }
    }

    private static void removeFromServiceMap(Map<?, ?> map, Plan plan, List<String> removed) {
        List<Object> keys = new ArrayList<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Object value = entry.getValue();
            if (value == null) {
                continue;
            }
            Object service = fieldValue(value, value.getClass(), "service");
            String className = service == null ? value.getClass().getName()
                    : service.getClass().getName();
            if (matches(plan, className)) {
                keys.add(entry.getKey());
                removed.add("its:" + className);
            }
        }
        for (Object key : keys) {
            map.remove(key);
        }
    }

    private static void removeFromPluginMap(Map<?, ?> map, Plan plan, List<String> removed) {
        List<Object> keys = new ArrayList<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Object value = entry.getValue();
            if (value == null) {
                continue;
            }
            String className = value.getClass().getName();
            if (matches(plan, className)) {
                keys.add(entry.getKey());
                removed.add("lps:" + className);
            }
        }
        for (Object key : keys) {
            map.remove(key);
        }
    }

    private static boolean matches(Plan plan, String className) {
        if (className == null) {
            return false;
        }
        for (ServiceTableGuard.ServiceEntry entry : plan.entriesToRemove()) {
            if (entry != null && className.equals(entry.providerClass())) {
                return true;
            }
        }
        return false;
    }

    private static Object fieldValue(Object target, Class<?> type, String name) {
        Class<?> current = type;
        while (current != null) {
            try {
                Field field = current.getDeclaredField(name);
                field.trySetAccessible();
                return field.get(target);
            } catch (NoSuchFieldException missing) {
                current = current.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    public static long removedTotal() {
        return REMOVED_TOTAL.get();
    }

    public static long failures() {
        return FAILURES.get();
    }

    public static String status() {
        return "adapter removed=" + REMOVED_TOTAL.get() + " failures=" + FAILURES.get()
                + (lastDetail.isEmpty() ? "" : " last=\"" + lastDetail + "\"");
    }

    /** 测试隔离。 */
    public static void resetForTest() {
        REMOVED_TOTAL.set(0);
        FAILURES.set(0);
        lastDetail = "";
    }
}
