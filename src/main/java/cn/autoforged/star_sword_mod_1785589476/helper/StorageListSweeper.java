package cn.autoforged.star_sword_mod_1785589476.helper;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 列表级清除器 —— {@link RemoveDepth#LIST} 的执行体。
 *
 * <h2>为什么不能按名字找字段</h2>
 * <p>目标结构（1.20.1）分布在三个不同的类里，且字段名随映射源（SRG / Mojmap）变化：
 * {@code EntityLookup.byId/byUuid}、{@code ClassInstanceMultiMap.all/byClass}、
 * {@code EntityTickList.active/passive}。写死字段名会在换映射时静默失效。
 *
 * <p>因此这里<b>按值的类型和"元素是不是目标实体"来匹配</b>：
 * <ul>
 *   <li>{@code Map}：逐项比较 value 是否就是目标实体（身份比较），是就删这一项；</li>
 *   <li>{@code Collection}：删掉所有"就是目标实体"的元素；</li>
 *   <li>其它对象：递归进去看一层（跳过 {@link Entity}/{@link Level}，避免跟随引用走出目标）。</li>
 * </ul>
 * 这样 {@code Int2ObjectMap}（fastutil，实现 {@code Map}）、{@code List}、{@code Set}
 * 都能被同一条规则覆盖，也不需要知道字段叫什么。
 *
 * <h2>边界</h2>
 * <ul>
 *   <li>只做身份比较（{@code ==}），不调 {@code equals}——实体没有覆写它，但避免被模组覆写影响；</li>
 *   <li>深度上限 {@value #MAX_DEPTH}，且带 visited 集合防环；</li>
 *   <li>不处理数组字段（实体索引表在 1.20.1 里都是集合，不是数组）；</li>
 *   <li>全程吞异常并计数，绝不把反射失败抛给调用方（清场不能因为一层失败就整段崩）。
 */
public final class StorageListSweeper {

    /** 递归深度上限：1 = 只看容器自身字段，2 = 再看一层嵌套（如 section → storage）。 */
    private static final int MAX_DEPTH = 2;

    private StorageListSweeper() {
    }

    /**
     * 从 {@code container} 及其一层嵌套里，把所有"持有目标实体"的集合项删掉。
     *
     * @return 删掉的条目总数（0 表示没找到或已被别人清掉）
     */
    public static int sweep(Object container, Entity target) {
        if (container == null || target == null) {
            return 0;
        }
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return sweepRecursive(container, target, 0, visited);
    }

    private static int sweepRecursive(Object obj, Entity target, int depth, Set<Object> visited) {
        if (obj == null || depth > MAX_DEPTH || !visited.add(obj)) {
            return 0;
        }
        if (obj instanceof Entity || obj instanceof Level) {
            // 不跟随实体/世界引用：那会走出目标，且代价不可控。
            return 0;
        }
        int removed = 0;
        for (Class<?> type = obj.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(obj);
                    if (value == null) {
                        continue;
                    }
                    if (value instanceof Map<?, ?> map) {
                        removed += sweepMap(map, target);
                    } else if (value instanceof Collection<?> collection) {
                        removed += sweepCollection(collection, target);
                    } else {
                        removed += sweepRecursive(value, target, depth + 1, visited);
                    }
                } catch (Throwable ignored) {
                    // 单个字段读不到/不可写不影响其它字段
                }
            }
        }
        return removed;
    }

    /** 删掉 value 就是目标实体的那些项。 */
    private static int sweepMap(Map<?, ?> map, Entity target) {
        int removed = 0;
        try {
            for (Object entryObj : map.entrySet().toArray()) {
                if (!(entryObj instanceof Map.Entry<?, ?> entry)) {
                    continue;
                }
                if (entry.getValue() == target) {
                    try {
                        map.remove(entry.getKey());
                        removed++;
                    } catch (Throwable ignored) {
                        // 不可变 Map / 并发限制：跳过
                    }
                }
            }
        } catch (Throwable ignored) {
            // 迭代失败（并发修改等）：放弃这一张表
        }
        return removed;
    }

    /** 删掉所有就是目标实体的元素。 */
    private static int sweepCollection(Collection<?> collection, Entity target) {
        int removed = 0;
        try {
            for (Object element : collection.toArray()) {
                if (element == target) {
                    try {
                        if (collection.remove(element)) {
                            removed++;
                        }
                    } catch (Throwable ignored) {
                        // 不可变集合：跳过
                    }
                }
            }
        } catch (Throwable ignored) {
            // 迭代失败：放弃这一张表
        }
        return removed;
    }
}
