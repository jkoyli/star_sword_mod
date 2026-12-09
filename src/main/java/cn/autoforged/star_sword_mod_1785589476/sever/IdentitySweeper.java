package cn.autoforged.star_sword_mod_1785589476.sever;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 通用"按引用身份清扫容器"工具（<b>纯 JDK</b>）：从任意根对象出发，把 <b>== target</b> 的引用
 * 从所有 Map/Collection/嵌套对象里删掉，<b>不调用任何 Minecraft 的 remove 方法</b>。
 *
 * <p>用途：目标模组把 {@code EntityLookup.remove} / {@code EntitySection.remove} /
 * {@code EntityTickList.remove} / {@code onRemove} 全用 mixin 封住时，唯一能绕过去的办法就是
 * 直接改这些存储对象内部的通用容器（它们只是 HashMap / ArrayList / fastutil map），
 * 再直写 {@code Entity.removalReason} 字段。
 *
 * <h2>匹配规则</h2>
 * <ul>
 *   <li>Map：value {@code == target} 或 <b>key {@code == target}</b> → 删这一项；value 是容器 → 递归进去删；
 *       删空的 value 容器顺手把 key 也删掉（典型：{@code ClassInstanceMultiMap.byClass: Map<Class,List<Entity>>}）；</li>
 *   <li>Collection：元素 {@code == target} → 删；元素是容器 → 递归进去删；</li>
 *   <li>普通对象：反射读所有实例字段，字段值递归（有 identity visited 防环、深度上限）；</li>
 *   <li>只做 {@code ==} 身份比较，不调 {@code equals}（防止被目标模组覆写影响）。</li>
 * </ul>
 *
 * <h2>为什么不用 {@code collection.remove()}</h2>
 * <p>常规集合（{@code ArrayList}/{@code HashMap}/{@code Int2ObjectMap}）的 {@code remove} 是 JDK/fastutil
 * 方法，目标模组没法按"实体表"识别；但如果它换成 {@code ProtectedArrayList} 这种重写
 * {@code remove()} 为 no-op 的容器，就删不动——此时退化为直接写
 * {@code ArrayList.elementData/size}（同 {@link SeverStorage} 的手术思路）。
 */
public final class IdentitySweeper {

    private IdentitySweeper() {
    }

    /**
     * 把 {@code target} 从 {@code root} 可达的容器里按身份删掉。
     *
     * @param root     根对象（容器或普通对象）
     * @param target   要删的引用（按 {@code ==} 比较）
     * @param maxDepth 最大递归深度（1 = 只看 root 的直接字段）
     * @param skip     不跟随的对象（如 Minecraft 的 Entity / Level，避免走进目标图）；可为 null
     * @return 删掉的引用条目数
     */
    public static int sweep(Object root, Object target, int maxDepth, Predicate<Object> skip) {
        if (root == null || target == null || maxDepth <= 0) {
            return 0;
        }
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return sweepRecursive(root, target, 0, maxDepth, skip, visited);
    }

    /** 只检查不修改：{@code target} 是否还从 {@code root} 可达（按身份）。 */
    public static boolean contains(Object root, Object target, int maxDepth, Predicate<Object> skip) {
        if (root == null || target == null || maxDepth <= 0) {
            return false;
        }
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return containsRecursive(root, target, 0, maxDepth, skip, visited);
    }

    // ---------------------------------------------------------------- 清扫

    private static int sweepRecursive(Object obj, Object target, int depth, int maxDepth,
                                      Predicate<Object> skip, Set<Object> visited) {
        if (obj == null || depth > maxDepth || !visited.add(obj)) {
            return 0;
        }
        if (skip != null && skip.test(obj)) {
            return 0;
        }
        if (obj instanceof Map<?, ?> map) {
            return sweepMap(map, target, depth, maxDepth, skip, visited);
        }
        if (obj instanceof Collection<?> collection) {
            return sweepCollection(collection, target, depth, maxDepth, skip, visited);
        }
        int removed = 0;
        for (Class<?> type = obj.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(obj);
                    if (value != null) {
                        removed += sweepRecursive(value, target, depth + 1, maxDepth, skip, visited);
                    }
                } catch (Throwable ignored) {
                    // 单个字段读不到不影响其它字段
                }
            }
        }
        return removed;
    }

    private static int sweepMap(Map<?, ?> map, Object target, int depth, int maxDepth,
                                Predicate<Object> skip, Set<Object> visited) {
        int removed = 0;
        try {
            for (Object entryObj : map.entrySet().toArray()) {
                if (!(entryObj instanceof Map.Entry<?, ?> entry)) {
                    continue;
                }
                Object value = entry.getValue();
                if (value == target || entry.getKey() == target) {
                    // key 命中也要删：目标模组可能把实体/包装对象当 map 的 key（如"每实体一张子表"）。
                    if (removeMapEntry(map, entry.getKey())) {
                        removed++;
                    }
                    continue;
                }
                if (value != null && depth < maxDepth) {
                    if (isContainer(value)) {
                        int n = sweepRecursive(value, target, depth + 1, maxDepth, skip, visited);
                        removed += n;
                        // byClass 这种 Map<Class,List<Entity>>：List 被清空后把 key 也删掉
                        if (n > 0 && value instanceof Collection<?> collection && collection.isEmpty()) {
                            if (removeMapEntry(map, entry.getKey())) {
                                // 删的是"空容器"这一条，不计入 removed（避免和元素计数混淆）
                            }
                        }
                    } else if (containsIdentity(value, target, depth + 1, maxDepth, skip)) {
                        // 通用"包装解包"：value 不是目标本身，但 value 的字段里引用了目标
                        // （典型：ChunkMap.entityMap 的 value 是 TrackedEntity{entity,...} 包装对象）。
                        // 不写死任何业务字段名，只按引用身份判断。
                        if (removeMapEntry(map, entry.getKey())) {
                            removed++;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // 迭代失败（并发修改等）：放弃这一张表
        }
        return removed;
    }

    private static int sweepCollection(Collection<?> collection, Object target, int depth, int maxDepth,
                                       Predicate<Object> skip, Set<Object> visited) {
        int removed = 0;
        try {
            for (Object element : collection.toArray()) {
                if (element == target) {
                    if (removeFromCollection(collection, element)) {
                        removed++;
                    }
                    continue;
                }
                if (element != null && depth < maxDepth) {
                    if (isContainer(element)) {
                        removed += sweepRecursive(element, target, depth + 1, maxDepth, skip, visited);
                    } else if (containsIdentity(element, target, depth + 1, maxDepth, skip)) {
                        // 同上：Collection 里放的是"引用目标的包装对象"时，把该元素删掉。
                        if (removeFromCollection(collection, element)) {
                            removed++;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // 迭代失败：放弃这一张表
        }
        return removed;
    }

    // ---------------------------------------------------------------- 检查

    private static boolean containsRecursive(Object obj, Object target, int depth, int maxDepth,
                                             Predicate<Object> skip, Set<Object> visited) {
        if (obj == null) {
            return false;
        }
        if (obj == target) {
            // 必须在 skip 之前：目标是 Entity 时 skip 会把它排除，包装对象判断需要能命中。
            return true;
        }
        if (depth > maxDepth || !visited.add(obj)) {
            return false;
        }
        if (skip != null && skip.test(obj)) {
            return false;
        }
        if (obj instanceof Map<?, ?> map) {
            try {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (entry.getKey() == target) {
                        return true;
                    }
                    Object value = entry.getValue();
                    if (value != null && depth < maxDepth
                            && containsRecursive(value, target, depth + 1, maxDepth, skip, visited)) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {
                return false;
            }
            return false;
        }
        if (obj instanceof Collection<?> collection) {
            try {
                for (Object element : collection) {
                    if (element != null && depth < maxDepth
                            && containsRecursive(element, target, depth + 1, maxDepth, skip, visited)) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {
                return false;
            }
            return false;
        }
        for (Class<?> type = obj.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(obj);
                    if (value != null
                            && containsRecursive(value, target, depth + 1, maxDepth, skip, visited)) {
                        return true;
                    }
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        }
        return false;
    }

    /** 只读判断：{@code root} 内部（含包装对象的字段）是否引用 {@code target}。 */
    private static boolean containsIdentity(Object root, Object target, int depth, int maxDepth,
                                            Predicate<Object> skip) {
        if (root == null) {
            return false;
        }
        Set<Object> checked = Collections.newSetFromMap(new IdentityHashMap<>());
        return containsRecursive(root, target, depth, maxDepth, skip, checked);
    }

    // ---------------------------------------------------------------- 删除原语

    private static boolean isContainer(Object o) {
        return o instanceof Map<?, ?> || o instanceof Collection<?>;
    }

    private static boolean removeMapEntry(Map<?, ?> map, Object key) {
        try {
            map.remove(key);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean removeFromCollection(Collection<?> collection, Object element) {
        try {
            if (collection.remove(element)) {
                return true;
            }
        } catch (Throwable ignored) {
            // 退化为底层字段写
        }
        return arrayListRemove(collection, element);
    }

    /**
     * 被重写/被保护的 {@code ArrayList}（例如目标的 {@code ProtectedArrayList.remove()} 永远返回 false）：
     * 直接写 {@code elementData/size}，不经过任何 {@code remove} 方法。
     */
    private static boolean arrayListRemove(Object collection, Object element) {
        if (!(collection instanceof ArrayList)) {
            return false;
        }
        Object[] data = SeverStorage.listData(collection);
        int size = SeverStorage.listSize(collection);
        if (data == null || size < 0) {
            return false;
        }
        int limit = Math.min(size, data.length);
        for (int i = 0; i < limit; i++) {
            if (data[i] == element) {
                for (int j = i; j < size - 1; j++) {
                    data[j] = data[j + 1];
                }
                data[size - 1] = null;
                return SeverStorage.listSetSize(collection, size - 1);
            }
        }
        return false;
    }
}
