package cn.autoforged.star_sword_mod_1785589476.sever;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 断根手术（<b>纯 JDK</b>）：绕过被重写/被保护的集合方法，直接操作底层存储。
 *
 * <p>三条路径（与外部研究工具 harness-agent-sever 一致）：
 * <ol>
 *   <li><b>ArrayList（含子类，如受保护的 ProtectedArrayList）</b>：直接改 {@code elementData/size}，
 *       把"目标那一条引用链"压缩摘掉；</li>
 *   <li><b>Map</b>：v1 不动内部 Node 链，只在"整表都只装目标相关条目"或"size 较小且只有一条相关条目"时，
 *       把静态字段替换成同类型空 Map；</li>
 *   <li><b>数组（静态字段值）</b>：重建一个更短的数组写回字段。</li>
 * </ol>
 *
 * <p><b>绝不写 null</b>：对方代码是按"容器一定存在"写的（每 tick 遍历自己的静态集合），置 null 会在下一 tick
 * 直接 NPE 打断服务端 tick 循环。替换一律用"同类型空容器"，并同时把旧容器就地清空，防"缓存了旧容器"的路径。
 *
 * <p><b>不替换任何方法体</b>：这里全部是 Unsafe 字段写 + 集合底层存储操作，不改字节码、不改方法。
 */
final class SeverSurgery {

    private SeverSurgery() {
    }

    // ---------------------------------------------------------------- 入口

    /**
     * 对扫描结果逐条执行手术。
     *
     * @return 成功执行的手术条数（按容器去重）
     */
    static int sever(SeverScan.Result r, Object target, SeverLog log) {
        SeverLog out = log == null ? SeverLog.NONE : log;
        if (r == null || target == null) {
            return 0;
        }
        out.info("sever begin: " + r.summary());
        int acted = 0;
        Set<String> done = new HashSet<>();
        for (SeverScan.Hit h : r.hits) {
            try {
                String id = h.container == null
                        ? "path:" + h.path
                        : "c:" + System.identityHashCode(h.container);
                if (!done.add(id)) {
                    continue;
                }
                if (severOne(h, r, target, out)) {
                    acted++;
                }
            } catch (Throwable t) {
                out.error("sever hit failed root=" + h.rootDesc + " : " + t);
            }
        }
        out.info("sever done: acted=" + acted + " / hits=" + r.hits.size());
        return acted;
    }

    private static boolean severOne(SeverScan.Hit h, SeverScan.Result r, Object target, SeverLog log) {
        Object c = h.container;
        if (c == null) {
            log.warn("cannot sever（路径上没有容器，只能报告）: root=" + h.rootDesc + " path=" + h.path);
            return false;
        }
        int before = SeverStorage.sizeOfContainer(c);
        log.hit("MATCH root=" + h.rootDesc + " container=" + SeverStorage.kind(c)
                + " size=" + before + " index=" + h.index + " key=" + SeverReflect.describe(h.key)
                + " element=" + SeverReflect.describe(h.element)
                + " path=" + h.path);

        if (SeverStorage.isArrayList(c)) {
            return severList(h, c, r, target, before, log);
        }
        if (c instanceof Map) {
            return severMap(h, (Map<?, ?>) c, r, target, log);
        }
        if (c instanceof Collection) {
            return severCollection(h, (Collection<?>) c, r, target, log);
        }
        if (c.getClass().isArray()) {
            return severArray(h, c, r, target, log);
        }
        log.warn("skip unsupported container " + SeverStorage.kind(c) + " root=" + h.rootDesc);
        return false;
    }

    // ---------------------------------------------------------------- ArrayList

    private static boolean severList(SeverScan.Hit h, Object list, SeverScan.Result r, Object target,
                                     int before, SeverLog log) {
        Object[] data = SeverStorage.listData(list);
        int size = SeverStorage.listSize(list);
        if (data == null || size < 0) {
            log.error("ArrayList 底层存储不可访问（elementData/size 都拿不到），跳过: type="
                    + list.getClass().getName() + " root=" + h.rootDesc);
            return false;
        }
        // 先做一次"写同值"探测，避免 size 写不进去却已经把数组移位，留下半坏状态
        if (!SeverStorage.listSetSize(list, size)) {
            log.error("ArrayList.size 不可写，跳过手术: type=" + list.getClass().getName()
                    + " root=" + h.rootDesc);
            return false;
        }

        int lim = Math.min(size, data.length);
        int w = 0;
        int removed = 0;
        StringBuilder removedIdx = new StringBuilder();
        for (int i = 0; i < lim; i++) {
            Object el = data[i];
            if (keep(el, r, target)) {
                data[w++] = el;
            } else {
                removed++;
                if (removedIdx.length() < 300) {
                    removedIdx.append(i).append(',');
                }
            }
        }
        for (int i = w; i < lim; i++) {
            data[i] = null;
        }
        boolean committed = SeverStorage.listSetSize(list, w);
        int after = SeverStorage.sizeOfContainer(list);
        log.info("LIST surgery root=" + h.rootDesc + " type=" + list.getClass().getName()
                + " before=" + size + " after=" + after + " removed=" + removed
                + " indices=[" + removedIdx + "] sizeWrite=" + committed);

        if (!committed) {
            log.error("LIST surgery failed: size 写回失败，数组已移位但 size 未变: root=" + h.rootDesc);
            return false;
        }
        if (w == 0) {
            if (list == h.rootValue) {
                return replaceField(h, list, "列表已清空，替换为同类型空容器", log);
            }
            log.info("LIST empty now but it is a nested container (not a static field value): root="
                    + h.rootDesc + " type=" + list.getClass().getName());
        }
        return true;
    }

    // ---------------------------------------------------------------- Map

    private static boolean severMap(SeverScan.Hit h, Map<?, ?> map, SeverScan.Result r, Object target, SeverLog log) {
        int total;
        int related = 0;
        try {
            total = map.size();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                // keep() 返回 true 表示"保留"，所以取反才是目标相关条目
                if (!keep(e.getKey(), r, target) || !keep(e.getValue(), r, target)) {
                    related++;
                }
            }
        } catch (Throwable t) {
            log.error("Map 遍历失败，跳过: type=" + map.getClass().getName() + " root=" + h.rootDesc + " : " + t);
            return false;
        }
        log.info("MAP inspect root=" + h.rootDesc + " type=" + map.getClass().getName()
                + " size=" + total + " related=" + related + " kind=" + SeverStorage.kind(map));

        if (related == 0) {
            log.warn("MAP 里找不到目标相关条目（扫描后已被改过？）root=" + h.rootDesc);
            return false;
        }
        if (map == h.rootValue && (related == total || (related == 1 && total <= 32))) {
            int collateral = total - related;
            if (collateral > 0) {
                log.warn("MAP 里还有 " + collateral + " 条与本目标无关的条目，按约定整体换空会一并丢弃: root="
                        + h.rootDesc + " type=" + map.getClass().getName());
            }
            return replaceField(h, map, "Map(size=" + total + ", related=" + related + ") 整体替换为空 Map", log);
        }
        if (related == total) {
            boolean cleared = tryClear(map);
            log.info("MAP nested clear root=" + h.rootDesc + " type=" + map.getClass().getName()
                    + " cleared=" + cleared + " size=" + SeverStorage.sizeOfContainer(map));
            return cleared;
        }
        log.warn("MAP surgery skipped（v1 只换静态字段上的小 Map / 整表相关）: root=" + h.rootDesc
                + " type=" + map.getClass().getName() + " size=" + total + " related=" + related
                + (total > 32 ? "（size>32）" : ""));
        return false;
    }

    // ---------------------------------------------------------------- 其它 Collection

    private static boolean severCollection(SeverScan.Hit h, Collection<?> coll, SeverScan.Result r,
                                           Object target, SeverLog log) {
        int total;
        int related = 0;
        try {
            total = coll.size();
            for (Object el : coll) {
                if (!keep(el, r, target)) {
                    related++;
                }
            }
        } catch (Throwable t) {
            log.error("Collection 遍历失败，跳过: type=" + coll.getClass().getName()
                    + " root=" + h.rootDesc + " : " + t);
            return false;
        }
        log.info("COLLECTION inspect root=" + h.rootDesc + " type=" + coll.getClass().getName()
                + " kind=" + SeverStorage.kind(coll) + " size=" + total + " related=" + related);

        if (SeverStorage.isFastutil(coll)) {
            log.info("FASTUTIL container: 只报告，不动内部哈希结构: type=" + coll.getClass().getName()
                    + " root=" + h.rootDesc + " size=" + total + " related=" + related);
            if (related == total && coll == h.rootValue) {
                return replaceField(h, coll, "fastutil 容器整体都是目标相关元素，替换静态字段（不动内部结构）", log);
            }
            return false;
        }
        if (related == 0) {
            log.warn("COLLECTION 里找不到目标相关元素 root=" + h.rootDesc);
            return false;
        }
        if (related == total) {
            if (coll == h.rootValue) {
                return replaceField(h, coll, "整个集合都只装目标相关元素，替换为同类型空容器", log);
            }
            boolean cleared = tryClear(coll);
            log.info("COLLECTION nested clear root=" + h.rootDesc + " type=" + coll.getClass().getName()
                    + " cleared=" + cleared + " size=" + SeverStorage.sizeOfContainer(coll));
            return cleared;
        }
        log.warn("COLLECTION surgery skipped（不处理混合集合）: root=" + h.rootDesc
                + " type=" + coll.getClass().getName() + " size=" + total + " related=" + related);
        return false;
    }

    // ---------------------------------------------------------------- 数组

    private static boolean severArray(SeverScan.Hit h, Object arr, SeverScan.Result r, Object target, SeverLog log) {
        if (arr != h.rootValue || h.rootField == null) {
            log.warn("数组不是静态字段的值（嵌套数组），跳过: root=" + h.rootDesc
                    + " type=" + arr.getClass().getName());
            return false;
        }
        int len;
        try {
            len = Array.getLength(arr);
        } catch (Throwable t) {
            log.error("数组长度读取失败: root=" + h.rootDesc + " : " + t);
            return false;
        }
        boolean[] drop = new boolean[len];
        int kept = 0;
        int removed = 0;
        for (int i = 0; i < len; i++) {
            Object el;
            try {
                el = Array.get(arr, i);
            } catch (Throwable t) {
                continue;
            }
            if (keep(el, r, target)) {
                kept++;
            } else {
                drop[i] = true;
                removed++;
            }
        }
        if (removed == 0) {
            log.warn("数组里没有目标相关元素: root=" + h.rootDesc);
            return false;
        }
        Class<?> comp = arr.getClass().getComponentType();
        Object shorter = Array.newInstance(comp, kept);
        int w = 0;
        for (int i = 0; i < len; i++) {
            if (drop[i]) {
                continue;
            }
            Array.set(shorter, w++, Array.get(arr, i));
        }
        boolean ok = SeverReflect.staticWrite(h.rootField, shorter);
        log.info("ARRAY rebuild root=" + h.rootDesc + " type=" + arr.getClass().getName()
                + " before=" + len + " after=" + kept + " removed=" + removed + " write=" + ok);
        return ok;
    }

    // ---------------------------------------------------------------- severclass（按类清静态容器）

    /**
     * {@code severclass}：把某个类上的<b>所有静态容器字段</b>换成同类型空容器。
     *
     * <p>适用场景："本体"不在实体上、甚至实体根本找不到——只知道持有类
     * （例如 Flashfur 的 {@code MetapotentFlashfurLevel.metapotentFlashfurList}）。
     * 与目标实体扫描互补：{@code find} 要求"静态根能到达目标实体"，本方法不要求。
     *
     * <p>安全约束：只动<b>静态字段</b>、只动容器（数组 / Collection / Map）、
     * 绝不写 null（构造不出同类型空容器时，ArrayList 系退化为就地清空，其余类型记失败）。
     *
     * @param targetClass 持有类
     * @param write       {@code false} 只报告（对应 {@code FIND} 模式），{@code true} 才写
     * @param log         日志出口
     * @return 成功替换/清空的静态容器数
     */
    static int severClass(Class<?> targetClass, boolean write, SeverLog log) {
        SeverLog out = log == null ? SeverLog.NONE : log;
        if (targetClass == null) {
            return 0;
        }
        out.info("severclass begin: " + targetClass.getName() + " write=" + write);
        int containers = 0;
        int replaced = 0;
        int failed = 0;
        int nonContainer = 0;
        Field[] fields;
        try {
            fields = targetClass.getDeclaredFields();
        } catch (Throwable t) {
            out.error("severclass: getDeclaredFields 失败: " + targetClass.getName() + " : " + t);
            return 0;
        }
        for (Field field : fields) {
            if (!Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            Class<?> fieldType;
            try {
                fieldType = field.getType();
            } catch (Throwable t) {
                continue;
            }
            if (fieldType.isPrimitive()) {
                continue;
            }
            Object value;
            try {
                value = SeverReflect.staticValue(field);
            } catch (Throwable t) {
                continue;
            }
            if (value == null) {
                continue;
            }
            if (!SeverStorage.isContainer(value)) {
                nonContainer++;
                continue;
            }
            containers++;
            String desc = targetClass.getName() + "#" + field.getName()
                    + " " + SeverStorage.kind(value)
                    + " size=" + SeverStorage.sizeOfContainer(value)
                    + " final=" + Modifier.isFinal(field.getModifiers());
            if (!write) {
                out.info("severclass FOUND " + desc);
                continue;
            }
            Object empty = containerReplacement(value, field);
            boolean ok;
            if (empty == null || !fieldType.isInstance(empty)) {
                if (SeverStorage.isArrayList(value)) {
                    ok = listClearInPlace(value);
                    out.info("severclass " + (ok ? "CLEARED" : "CLEAR-FAILED") + " " + desc
                            + " after=" + SeverStorage.sizeOfContainer(value));
                } else {
                    out.warn("severclass: 无法构造同类型空容器 " + desc);
                    ok = false;
                }
            } else {
                ok = SeverReflect.staticWrite(field, empty);
                // 关键：替换字段后**把旧容器就地清空**。
                // 只换字段不够——实测 Flashfur 的 tick/渲染循环仍按旧列表继续（静态 final 字段被 JIT 当常量、
                // 或别处缓存了旧容器引用），表现就是"列表 size=0 仍每 tick 重建代理"。
                // 旧容器清空后，任何还拿着旧引用的代码都只能迭代到空表。
                int oldSizeAfter = -1;
                if (ok) {
                    clearOldContainerInPlace(value);
                    oldSizeAfter = SeverStorage.sizeOfContainer(value);
                }
                out.info("severclass " + (ok ? "REPLACED" : "REPLACE-FAILED") + " " + desc
                        + " afterType=" + empty.getClass().getName()
                        + " afterSize=" + SeverStorage.sizeOfContainer(empty)
                        + " oldSizeAfter=" + oldSizeAfter);
            }
            if (ok) {
                replaced++;
            } else {
                failed++;
            }
        }
        out.info("severclass summary " + targetClass.getName()
                + " containers=" + containers + " replaced=" + replaced
                + " failed=" + failed + " nonContainers=" + nonContainer
                + " write=" + write);
        return replaced;
    }

    /**
     * 在 {@link #severClass} <b>之前</b>快照"这个类所有静态容器里的元素"。
     *
     * <p>用途：清空静态列表后，容器元素（例如 Flashfur 的 {@code MetapotentFlashfur}）里往往还持有
     * 真正的代理实体引用（{@code metapotentFlashfurProxy}）；必须先把元素抓出来，清完再顺着引用
     * 把代理实体也移除，否则会出现"渲染消失但碰撞箱/血条/粒子还在"的静止残影。
     *
     * @param targetClass 持有类
     * @param maxTotal    元素总数上限（防一次抓太多）
     */
    static List<Object> snapshotStaticContainerElements(Class<?> targetClass, int maxTotal) {
        List<Object> out = new ArrayList<>();
        if (targetClass == null || maxTotal <= 0) {
            return out;
        }
        Field[] fields;
        try {
            fields = targetClass.getDeclaredFields();
        } catch (Throwable t) {
            return out;
        }
        for (Field field : fields) {
            if (!Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            try {
                if (field.getType().isPrimitive()) {
                    continue;
                }
            } catch (Throwable t) {
                continue;
            }
            Object value;
            try {
                value = SeverReflect.staticValue(field);
            } catch (Throwable t) {
                continue;
            }
            if (value == null || !SeverStorage.isContainer(value)) {
                continue;
            }
            collectContainerElements(value, out, maxTotal);
            if (out.size() >= maxTotal) {
                break;
            }
        }
        return out;
    }

    private static void collectContainerElements(Object container, List<Object> out, int maxTotal) {
        if (container == null || out.size() >= maxTotal) {
            return;
        }
        try {
            if (container.getClass().isArray()) {
                int len = Math.min(Array.getLength(container), maxTotal - out.size());
                for (int i = 0; i < len; i++) {
                    Object el = Array.get(container, i);
                    if (el != null) {
                        out.add(el);
                    }
                }
            } else if (container instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (out.size() >= maxTotal) {
                        return;
                    }
                    if (e.getValue() != null) {
                        out.add(e.getValue());
                    }
                    if (out.size() < maxTotal && e.getKey() != null) {
                        out.add(e.getKey());
                    }
                }
            } else if (container instanceof Collection<?> collection) {
                for (Object el : collection) {
                    if (out.size() >= maxTotal) {
                        return;
                    }
                    if (el != null) {
                        out.add(el);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 替换静态字段

    /**
     * 把静态字段换成同类型的空容器。
     *
     * <p>绝不置 null：持有方 tick 循环会直接 NPE。构造不出来时，ArrayList 系退化为"就地清空"。
     */
    private static boolean replaceField(SeverScan.Hit h, Object old, String why, SeverLog log) {
        Field f = h.rootField;
        if (f == null) {
            log.error("replaceField: 没有静态字段引用: root=" + h.rootDesc);
            return false;
        }
        Object empty = containerReplacement(old, f);
        if (empty == null || !f.getType().isInstance(empty)) {
            if (SeverStorage.isArrayList(old)) {
                boolean ok = listClearInPlace(old);
                log.warn("EMPTY 构造失败（" + old.getClass().getName() + " 字段类型 " + f.getType().getName()
                        + "），改为就地清空 ArrayList: ok=" + ok + " root=" + h.rootDesc);
                return ok;
            }
            log.error("EMPTY 构造失败，无法替换: type=" + old.getClass().getName()
                    + " fieldType=" + f.getType().getName() + " root=" + h.rootDesc + "（" + why + "）");
            return false;
        }
        boolean ok = SeverReflect.staticWrite(f, empty);
        if (ok) {
            // 同 severclass：旧容器必须就地清空，防"旧列表继续被 tick/渲染"（Flashfur 实测）。
            clearOldContainerInPlace(old);
        }
        log.info((ok ? "REPLACED" : "REPLACE-FAILED") + " root=" + h.rootDesc
                + " beforeType=" + old.getClass().getName() + " beforeSize=" + SeverStorage.sizeOfContainer(old)
                + " afterType=" + empty.getClass().getName()
                + " afterSize=" + SeverStorage.sizeOfContainer(empty)
                + " containerMode=" + SeverOptions.containerMode().label
                + " final=" + Modifier.isFinal(f.getModifiers())
                + " reason=" + why);
        if (!ok && SeverStorage.isArrayList(old)) {
            boolean cleared = listClearInPlace(old);
            log.warn("REPLACE 写回失败，改为就地清空: ok=" + cleared + " root=" + h.rootDesc);
            return cleared;
        }
        return ok;
    }

    /**
     * 选择替换容器：
     * <ul>
     *   <li>默认 {@link SeverOptions.ContainerMode#EMPTY}：同类型空容器；</li>
     *   <li>{@link SeverOptions.ContainerMode#BLACKHOLE} 且<b>字段声明类型是接口</b>
     *       （{@code List/Collection/Set/Map}）时，用纯 JDK 黑洞容器（吞掉未来 add，防复活）；</li>
     *   <li>字段声明成具体类（如 {@code ProtectedArrayList}）：黑洞容器无法通过
     *       {@code isInstance}，仍回退同类型空容器。</li>
     * </ul>
     */
    private static Object containerReplacement(Object old, Field f) {
        if (SeverOptions.containerMode() == SeverOptions.ContainerMode.BLACKHOLE && f != null) {
            Class<?> fieldType = f.getType();
            if (fieldType.isInterface()) {
                if (Map.class.isAssignableFrom(fieldType)) {
                    return SeverSinkContainers.newMap();
                }
                if (Set.class.isAssignableFrom(fieldType)) {
                    return SeverSinkContainers.newSet();
                }
                if (Collection.class.isAssignableFrom(fieldType)) {
                    return SeverSinkContainers.newList();
                }
            }
        }
        return emptyLike(old, f);
    }

    /** 同类型空容器：先试值本身的类，再试字段声明类型。 */
    static Object emptyLike(Object old, Field f) {
        if (old == null) {
            return null;
        }
        Object v = newEmpty(old.getClass());
        if (v == null && f != null && f.getType() != old.getClass()) {
            v = newEmpty(f.getType());
        }
        return v;
    }

    private static Object newEmpty(Class<?> t) {
        if (t == null) {
            return null;
        }
        if (t.isArray()) {
            return Array.newInstance(t.getComponentType(), 0);
        }
        if (t.isInterface() || Modifier.isAbstract(t.getModifiers())) {
            return defaultImpl(t);
        }
        try {
            Constructor<?> k = t.getDeclaredConstructor();
            k.setAccessible(true);
            return k.newInstance();
        } catch (Throwable ignored) {
        }
        try {
            Constructor<?> k = t.getDeclaredConstructor(int.class);
            k.setAccessible(true);
            return k.newInstance(0);
        } catch (Throwable ignored) {
        }
        try {
            Constructor<?> k = t.getDeclaredConstructor(Collection.class);
            k.setAccessible(true);
            return k.newInstance(new ArrayList<>());
        } catch (Throwable ignored) {
        }
        try {
            Constructor<?> k = t.getDeclaredConstructor(Map.class);
            k.setAccessible(true);
            return k.newInstance(new java.util.HashMap<>());
        } catch (Throwable ignored) {
        }
        try {
            Constructor<?> k = t.getDeclaredConstructor(int.class, float.class);
            k.setAccessible(true);
            return k.newInstance(16, 0.75f);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object defaultImpl(Class<?> t) {
        try {
            if (Map.class.isAssignableFrom(t)) {
                return new java.util.HashMap<>();
            }
            if (Set.class.isAssignableFrom(t)) {
                return new LinkedHashSet<>();
            }
            if (List.class.isAssignableFrom(t)) {
                return new ArrayList<>();
            }
            if (Collection.class.isAssignableFrom(t)) {
                return new ArrayList<>();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 替换静态字段后，把<b>旧容器就地清空</b>（不依赖字段已换）。
     *
     * <p>为什么必须做：实测 Flashfur 的 {@code MetapotentFlashfurLevel#metapotentFlashfurList}
     * 被换空后，tick/渲染仍在按旧列表跑（静态 final 被 JIT 当成常量 / 别处缓存了旧容器引用）——
     * 表现就是"字段 size=0，但 Boss 仍每 tick 重建代理实体"。把旧容器 size 写成 0 后，
     * 任何还持有旧引用的代码都只能迭代到空表。
     */
    static boolean clearOldContainerInPlace(Object old) {
        if (old == null) {
            return false;
        }
        try {
            if (SeverStorage.isArrayList(old)) {
                return listClearInPlace(old);
            }
            return tryClear(old);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean listClearInPlace(Object list) {        Object[] data = SeverStorage.listData(list);
        int size = SeverStorage.listSize(list);
        if (data == null || size < 0) {
            return false;
        }
        if (!SeverStorage.listSetSize(list, size)) {
            return false;
        }
        int lim = Math.min(size, data.length);
        for (int i = 0; i < lim; i++) {
            data[i] = null;
        }
        return SeverStorage.listSetSize(list, 0);
    }

    private static boolean tryClear(Object c) {
        try {
            if (c instanceof Map<?, ?> m) {
                m.clear();
            } else if (c instanceof Collection<?> col) {
                col.clear();
            } else {
                return false;
            }
            return SeverStorage.sizeOfContainer(c) == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 该元素是不是"目标本身、或者目标引用链上的某个对象"；是则摘掉（返回 false）。 */
    private static boolean keep(Object el, SeverScan.Result r, Object target) {
        if (el == null) {
            return false;
        }
        return !(el == target || r.related.containsKey(el));
    }
}
