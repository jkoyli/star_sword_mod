package cn.autoforged.star_sword_mod_1785589476.sever;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * 集合底层存储访问（<b>纯 JDK</b>）：绕过被重写的公共方法，直接动
 * {@code ArrayList.elementData / size} 与 {@code HashMap.table / size}。
 *
 * <p>之所以可行：模组只保护了集合的<b>方法</b>（{@code remove/clear/...} 被重写并在第一句检查调用栈），
 * 没有保护集合的<b>底层字段</b>。字段是 {@code java.base} 里的 private，{@code setAccessible}
 * 会被模块系统拒绝，此时自动走 {@code sun.misc.Unsafe} 的 fieldOffset 路径（见 {@link SeverReflect}）。
 */
final class SeverStorage {

    private static final Field LIST_DATA = SeverReflect.findField(ArrayList.class, "elementData");
    private static final Field LIST_SIZE = SeverReflect.findField(ArrayList.class, "size");
    private static final Field MAP_TABLE = SeverReflect.findField(HashMap.class, "table");
    private static final Field MAP_SIZE = SeverReflect.findField(HashMap.class, "size");

    private SeverStorage() {
    }

    static boolean isArrayList(Object o) {
        return o instanceof ArrayList;
    }

    static boolean isHashMap(Object o) {
        return o instanceof HashMap;
    }

    static boolean isFastutil(Object o) {
        if (o == null) {
            return false;
        }
        try {
            return o.getClass().getName().startsWith("it.unimi.dsi.fastutil.");
        } catch (Throwable t) {
            return false;
        }
    }

    static Object[] listData(Object list) {
        Object v = SeverReflect.instanceValue(list, LIST_DATA);
        return v instanceof Object[] arr ? arr : null;
    }

    /** 失败返回 {@code -1}。 */
    static int listSize(Object list) {
        return SeverReflect.instanceInt(list, LIST_SIZE);
    }

    static boolean listSetSize(Object list, int size) {
        return SeverReflect.instanceIntWrite(list, LIST_SIZE, size);
    }

    /** 底层 table（HashMap 的 Node[]），拿不到返回 null。 */
    static Object[] mapTable(Object map) {
        Object v = SeverReflect.instanceValue(map, MAP_TABLE);
        return v instanceof Object[] arr ? arr : null;
    }

    static int mapSize(Object map) {
        int v = SeverReflect.instanceInt(map, MAP_SIZE);
        if (v >= 0) {
            return v;
        }
        try {
            return ((Map<?, ?>) map).size();
        } catch (Throwable t) {
            return -1;
        }
    }

    static boolean isContainer(Object o) {
        if (o == null) {
            return false;
        }
        if (o.getClass().isArray()) {
            return true;
        }
        return o instanceof Collection || o instanceof Map;
    }

    /** 容器元素个数；失败返回 {@code -1}。 */
    static int sizeOfContainer(Object o) {
        if (o == null) {
            return -1;
        }
        try {
            if (o.getClass().isArray()) {
                return Array.getLength(o);
            }
            if (o instanceof ArrayList) {
                int s = listSize(o);
                if (s >= 0) {
                    return s;
                }
            }
            if (o instanceof HashMap) {
                int s = mapSize(o);
                if (s >= 0) {
                    return s;
                }
            }
            if (o instanceof Collection) {
                return ((Collection<?>) o).size();
            }
            if (o instanceof Map) {
                return ((Map<?, ?>) o).size();
            }
        } catch (Throwable t) {
            return -1;
        }
        return -1;
    }

    /** 容器类型标签，写日志用。 */
    static String kind(Object o) {
        if (o == null) {
            return "NULL";
        }
        Class<?> c = o.getClass();
        String n = c.getName();
        if (c.isArray()) {
            return "ARRAY[" + c.getComponentType().getName() + "]";
        }
        if (o instanceof ArrayList) {
            return "ARRAYLIST:" + n;
        }
        if (isFastutil(o)) {
            return "FASTUTIL:" + n;
        }
        if (o instanceof Map) {
            return "MAP:" + n;
        }
        if (o instanceof Collection) {
            return "COLLECTION:" + n;
        }
        return "OTHER:" + n;
    }
}
