package cn.autoforged.star_sword_mod_1785589476.sever;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 目标模组"静态容器"的<b>身份隔离</b>（<b>纯 JDK</b>）：把某个静态字段装着的容器，
 * 升级成"<b>换容器 + 清旧容器</b>"，而不只是"就地删条目"。
 *
 * <h2>为什么"就地删条目"不够</h2>
 * <p>假设目标模组有 {@code static final List<X> REGEN}，并且每 tick 重新登记实体。
 * 我们在原地把它里面的目标删掉后，{@code REGEN} 指向的<b>还是同一个容器对象</b>——
 * 它下一 tick 再 {@code add()}，加进去的就是"当前生效的那张表"，等于白删。
 * 换成新容器后，它手里的旧引用指向一个已经作废（且被清空）的容器，世界读到的新表仍然是空的。
 * 这就是 2.3.23 在 {@code SeverSurgery} 里验证过的结论（只换字段不清旧容器 → "字段 size=0 但 Boss 仍每 tick 重建"）。
 *
 * <h2>三档策略（按"附带损失"决定，代价逐档升高）</h2>
 * <ol>
 *   <li><b>{@link Outcome#CLEAR_SWAP}</b>：整张表都与目标相关 → 换成同类型空容器（或黑洞容器）
 *       + 旧容器就地清空。<b>O(1)，不复制任何条目</b>；</li>
 *   <li><b>{@link Outcome#FILTER_REBUILD}</b>：混合表 → 新建同类型容器、复制全部条目、换字段，
 *       再在新容器上做一次身份清扫（等于"过滤式重建"）。<b>保留无关条目</b>，代价 O(N)；</li>
 *   <li><b>{@link Outcome#INPLACE}</b>：容器构造不出来 / 写入被保护（{@code add} 无效）/ 验证失败
 *       → 退回"就地删条目"（等价于旧行为，至少不会丢附带条目）。</li>
 * </ol>
 *
 * <h2>相对"整体重建"的取舍（不照抄现成实现）</h2>
 * <ul>
 *   <li><b>能不清就复制</b>：只有"混合表"才 O(N) 复制，"全表相关"直接换空，省掉复制与内存峰值；</li>
 *   <li><b>换完必须清旧</b>：只换字段时，JIT/别处缓存的旧容器引用仍能看到目标（实测过），
 *       所以旧容器一定就地清空，并在结果里回读 {@code oldSizeAfter}；</li>
 *   <li><b>先探测再写</b>：受保护容器（如 {@code ProtectedArrayList}）的 {@code add/put} 是空操作，
 *       直接往里复制会<b>静默丢条目</b>。所以先加一个哨兵对象探测"真能写进去"，不能写就退化为就地摘除；</li>
 *   <li><b>验证在换字段之后</b>：先 {@code staticWrite}，再在<b>新容器</b>上清扫并回读；
 *       新容器里还有目标就把字段写回旧容器（旧容器此刻还没清空，可完整回滚）；</li>
 *   <li><b>只按结构判断，不点名模组类/字段</b>（遵守 {@code docs/attack-handover.md} §5 约束）。</li>
 * </ul>
 *
 * <p>本类不依赖 Minecraft 类型，可离线自测（见 {@code tools/SeverSelfTest}）；
 * 目标模组的静态字段由调用方给出，扫描/前缀推导在模组侧（{@code EntityRemover}）。
 */
public final class StaticContainerIsolator {

    /**
     * 过滤式重建的条目上限：超过它就只在原地摘除，避免为了一张巨表复制 O(N) 并制造内存峰值。
     * 20k 条的一次性复制在服务端主线程是亚毫秒~毫秒级；再大就不值得。
     */
    public static final int MAX_REBUILD_ENTRIES = 20_000;

    /** 隔离结果。 */
    public enum Outcome {
        /** 不是"静态 + 非原始类型"的字段。 */
        NOT_A_FIELD,
        /** 字段值不是容器（Collection / Map / 数组）。 */
        NOT_CONTAINER,
        /** 容器里没有与目标相关的条目（无需处理）。 */
        NOT_FOUND,
        /** 整表相关：换空容器（或黑洞容器）+ 旧容器就地清空。 */
        CLEAR_SWAP,
        /** 混合表：新建同类型容器 + 复制条目 + 换字段 + 在新容器上清扫 + 旧容器清空。 */
        FILTER_REBUILD,
        /** 数组：重建更短的数组 + 旧数组相关槽位置 null。 */
        ARRAY_REBUILD,
        /** 兜底：就地把目标从容器里摘掉（不换容器，不复制）。 */
        INPLACE,
        /** 尝试过但没成功（构造/写入/验证失败）。 */
        FAILED
    }

    /** 一次隔离的结果（只报告，不抛异常）。 */
    public static final class Result {
        public final Outcome outcome;
        /** 容器原有条目数。 */
        public final int total;
        /** 其中"会因目标被整条丢掉"的条目数（直接是目标 / 目标作 key / 引用目标的包装对象）。 */
        public final int related;
        /** 处理后的条目数（数组/换空为保留条数；就地档为 -1）。 */
        public final int kept;
        /** 旧容器处理后的条目数：{@code 0} 表示已清空，{@code >0} 表示没清干净，{@code -1} 表示未处理。 */
        public final int oldSizeAfter;
        /** 补充说明（容器类型、降级原因等），可能为空。 */
        public final String note;

        Result(Outcome outcome, int total, int related, int kept, int oldSizeAfter, String note) {
            this.outcome = outcome;
            this.total = total;
            this.related = related;
            this.kept = kept;
            this.oldSizeAfter = oldSizeAfter;
            this.note = note == null ? "" : note;
        }

        /** 是否真的动过容器（含就地摘除）。 */
        public boolean acted() {
            return outcome == Outcome.CLEAR_SWAP || outcome == Outcome.FILTER_REBUILD
                    || outcome == Outcome.ARRAY_REBUILD || outcome == Outcome.INPLACE;
        }

        /** 是否换掉了静态字段（容器对象身份变了）。 */
        public boolean fieldReplaced() {
            return outcome == Outcome.CLEAR_SWAP || outcome == Outcome.FILTER_REBUILD
                    || outcome == Outcome.ARRAY_REBUILD;
        }

        @Override
        public String toString() {
            return outcome + "(total=" + total + " related=" + related + " kept=" + kept
                    + " oldSizeAfter=" + oldSizeAfter + (note.isEmpty() ? "" : " note=" + note) + ")";
        }
    }

    private StaticContainerIsolator() {
    }

    /**
     * 对静态字段装着的容器做一次身份隔离。
     *
     * @param field    静态字段；非静态 / 原始类型直接返回 {@code NOT_A_FIELD}
     * @param target   要隔离的目标对象（按 {@code ==} 身份比较）
     * @param maxDepth 递归深度（与 {@link IdentitySweeper} 一致；调用方 L7 用 2）
     * @param skip     不跟随的对象（如 Minecraft 的 Entity / Level）；可为 null
     */
    public static Result isolate(Field field, Object target, int maxDepth, Predicate<Object> skip) {
        if (field == null || target == null || maxDepth <= 0) {
            return new Result(Outcome.NOT_A_FIELD, 0, 0, -1, -1, "field/target/深度为空");
        }
        try {
            if (!Modifier.isStatic(field.getModifiers())) {
                return new Result(Outcome.NOT_A_FIELD, 0, 0, -1, -1, "非静态字段");
            }
            if (field.getType().isPrimitive()) {
                return new Result(Outcome.NOT_A_FIELD, 0, 0, -1, -1, "原始类型字段");
            }
        } catch (Throwable t) {
            return new Result(Outcome.NOT_A_FIELD, 0, 0, -1, -1, "字段信息读取失败");
        }
        Object container;
        try {
            container = SeverReflect.staticValue(field);
        } catch (Throwable t) {
            return new Result(Outcome.NOT_A_FIELD, 0, 0, -1, -1, "静态字段读取失败");
        }
        if (!SeverStorage.isContainer(container)) {
            return new Result(Outcome.NOT_CONTAINER, 0, 0, -1, -1, "");
        }
        try {
            if (container.getClass().isArray()) {
                return isolateArray(field, container, target, maxDepth, skip);
            }
            int total = SeverStorage.sizeOfContainer(container);
            if (total <= 0) {
                return new Result(Outcome.NOT_FOUND, Math.max(total, 0), 0, -1, -1, "");
            }
            int related = countWouldDrop(container, target, maxDepth, skip);
            if (related == 0) {
                // 没有"整条可丢"的条目，但嵌套容器（如 Map<K, List<Entity>>）里仍可能引用目标：
                // 这种情况条目本身要保留，只把嵌套容器里的引用就地清掉（与旧的"就地清扫"行为一致，
                // 不能换容器——换了会丢条目）。
                if (!IdentitySweeper.contains(container, target, maxDepth, skip)) {
                    return new Result(Outcome.NOT_FOUND, total, 0, -1, -1, "");
                }
                int swept = IdentitySweeper.sweep(container, target, maxDepth, skip);
                return new Result(swept > 0 ? Outcome.INPLACE : Outcome.FAILED,
                        total, 0, SeverStorage.sizeOfContainer(container), -1,
                        "只清理嵌套容器里的引用（条目本身保留）");
            }
            String kind = SeverStorage.kind(container);
            if (related >= total) {
                Result swapped = clearSwap(field, container, total, related, target, maxDepth, skip);
                if (swapped != null) {
                    return swapped;
                }
                // 换容器失败：不复制（复制 0 条没有意义），直接走就地兜底。
                return inPlace(container, target, maxDepth, skip, total, related,
                        kind + "；换空容器失败");
            }
            if (total <= MAX_REBUILD_ENTRIES) {
                Result rebuilt = filterRebuild(field, container, total, related, target, maxDepth, skip);
                if (rebuilt != null) {
                    return rebuilt;
                }
            }
            return inPlace(container, target, maxDepth, skip, total, related,
                    kind + (total > MAX_REBUILD_ENTRIES
                            ? "；条目数=" + total + " 超过重建上限，就地摘除"
                            : "；过滤重建失败（构造/写入/探测/验证），就地摘除"));
        } catch (Throwable t) {
            return new Result(Outcome.FAILED, 0, 0, -1, -1, "隔离抛异常: " + t);
        }
    }

    /**
     * 只读检查：静态字段当前装着的容器里是否还引用目标（供调用方做"回读验证"）。
     *
     * <p>和 {@link #isolate} 用同一套深度/身份语义，但<b>绝不修改</b>任何东西。
     */
    public static boolean contains(Field field, Object target, int maxDepth, Predicate<Object> skip) {
        if (field == null || target == null || maxDepth <= 0) {
            return false;
        }
        try {
            if (!Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                return false;
            }
            Object container = SeverReflect.staticValue(field);
            if (container == null) {
                return false;
            }
            if (container.getClass().isArray()) {
                int len = Array.getLength(container);
                for (int i = 0; i < len; i++) {
                    Object el = Array.get(container, i);
                    if (el == target) {
                        return true;
                    }
                    if (el != null && !isTrivial(el)
                            && IdentitySweeper.contains(el, target, maxDepth, skip)) {
                        return true;
                    }
                }
                return false;
            }
            if (!(container instanceof Collection<?>) && !(container instanceof Map<?, ?>)) {
                return false;
            }
            return IdentitySweeper.contains(container, target, maxDepth, skip);
        } catch (Throwable t) {
            // 读不到就不算残留（与 EntityRemover 其它层一致：验证失败不制造假阳性）
            return false;
        }
    }

    // ---------------------------------------------------------------- 第一档：换空容器

    /**
     * 整表都与目标相关：换同类型空容器（或黑洞容器）+ 旧容器就地清空。
     *
     * @return 成功返回结果；构造/写入/验证失败返回 {@code null}（调用方转就地兜底）
     */
    private static Result clearSwap(Field field, Object old, int total, int related,
                                    Object target, int maxDepth, Predicate<Object> skip) {
        Object replacement = replacementContainer(old, field);
        if (replacement == null || !field.getType().isInstance(replacement)) {
            return null;
        }
        if (!SeverReflect.staticWrite(field, replacement)) {
            return null;
        }
        Object now = SeverReflect.staticValue(field);
        if (now != replacement || IdentitySweeper.contains(now, target, maxDepth, skip)) {
            // 写回没生效 / 新容器里居然还有目标：回滚到旧容器，交给就地兜底
            SeverReflect.staticWrite(field, old);
            return null;
        }
        boolean cleared = SeverSurgery.clearOldContainerInPlace(old);
        int oldSizeAfter = SeverStorage.sizeOfContainer(old);
        String note = replacement.getClass().getName()
                + (cleared && oldSizeAfter == 0 ? "" : "；旧容器未清空(oldSizeAfter=" + oldSizeAfter + ")");
        return new Result(Outcome.CLEAR_SWAP, total, related, 0, oldSizeAfter, note);
    }

    /** 换空容器时的选择：黑洞模式 + 接口声明类型 → sink 容器；否则同类型空容器。 */
    private static Object replacementContainer(Object old, Field field) {
        try {
            Class<?> fieldType = field.getType();
            if (SeverOptions.containerMode() == SeverOptions.ContainerMode.BLACKHOLE
                    && fieldType.isInterface()) {
                if (Map.class.isAssignableFrom(fieldType)) {
                    return SeverSinkContainers.newMap();
                }
                if (java.util.Set.class.isAssignableFrom(fieldType)) {
                    return SeverSinkContainers.newSet();
                }
                if (Collection.class.isAssignableFrom(fieldType)) {
                    return SeverSinkContainers.newList();
                }
                return null;
            }
        } catch (Throwable ignored) {
            // 落到下面同类型空容器
        }
        return SeverSurgery.emptyLike(old, field);
    }

    // ---------------------------------------------------------------- 第二档：过滤式重建

    /**
     * 混合表：新建同类型容器 → 复制全部条目 → 换字段 → 在<b>新容器</b>上身份清扫 → 旧容器清空。
     *
     * <p>先复制再清扫（而不是边复制边过滤）：这样"嵌套容器里的目标、包装对象"等边界情形
     * 仍然走 {@link IdentitySweeper} 的同一套语义，和 L1~L6 的行为保持一致。
     *
     * @return 成功返回结果；任何一步不满足（构造/探测/回读）返回 {@code null}
     */
    private static Result filterRebuild(Field field, Object old, int total, int related,
                                        Object target, int maxDepth, Predicate<Object> skip) {
        Object rebuilt = SeverSurgery.emptyLike(old, field);
        if (rebuilt == null || !field.getType().isInstance(rebuilt)) {
            return null;
        }
        // 受保护容器：add/put 是空操作，直接复制会静默丢条目 → 不重建，退回就地摘除
        if (!acceptsWrites(rebuilt)) {
            return null;
        }
        int copied = copyEntries(old, rebuilt);
        if (copied != total) {
            // 复制不全（有人在复制途中改了表 / 个别 put 失败）：不冒丢数据的风险
            return null;
        }
        if (!SeverReflect.staticWrite(field, rebuilt)) {
            return null;
        }
        int swept = IdentitySweeper.sweep(rebuilt, target, maxDepth, skip);
        if (IdentitySweeper.contains(rebuilt, target, maxDepth, skip)) {
            // 新容器里还有目标（容器方法被拦？）：回滚到旧容器（旧容器还没清空，内容完整）
            SeverReflect.staticWrite(field, old);
            return null;
        }
        boolean cleared = SeverSurgery.clearOldContainerInPlace(old);
        int oldSizeAfter = SeverStorage.sizeOfContainer(old);
        int kept = SeverStorage.sizeOfContainer(rebuilt);
        boolean collateralOk = kept == total - related;
        String note = rebuilt.getClass().getName() + " 复制=" + copied + " 清扫=" + swept
                + (collateralOk ? "" : "；附带条目数不符(期望=" + (total - related) + " 实际=" + kept + ")")
                + (cleared && oldSizeAfter == 0 ? "" : "；旧容器未清空(oldSizeAfter=" + oldSizeAfter + ")");
        return new Result(Outcome.FILTER_REBUILD, total, related, kept, oldSizeAfter, note);
    }

    /** 探测"这个新容器真的能写进去吗"（受保护容器会静默吞掉 add/put）。 */
    @SuppressWarnings("unchecked")
    private static boolean acceptsWrites(Object container) {
        Object sentinel = new Object();
        try {
            if (container instanceof Map<?, ?> map) {
                ((Map<Object, Object>) map).put(sentinel, sentinel);
                boolean wrote = SeverStorage.sizeOfContainer(container) == 1;
                IdentitySweeper.sweep(container, sentinel, 1, null);
                return wrote && SeverStorage.sizeOfContainer(container) == 0;
            }
            if (container instanceof Collection<?> coll) {
                boolean added = ((Collection<Object>) coll).add(sentinel);
                boolean wrote = added && SeverStorage.sizeOfContainer(container) == 1;
                IdentitySweeper.sweep(container, sentinel, 1, null);
                return wrote && SeverStorage.sizeOfContainer(container) == 0;
            }
        } catch (Throwable ignored) {
            // 视为不可写
        }
        return false;
    }

    /** 把 {@code from} 的全部顶层条目复制进 {@code to}；返回实际复制条数。 */
    @SuppressWarnings("unchecked")
    private static int copyEntries(Object from, Object to) {
        int copied = 0;
        try {
            if (from instanceof Map<?, ?> src && to instanceof Map) {
                Map<Object, Object> dst = (Map<Object, Object>) to;
                for (Object entryObj : src.entrySet().toArray()) {
                    if (!(entryObj instanceof Map.Entry<?, ?> entry)) {
                        continue;
                    }
                    try {
                        dst.put(entry.getKey(), entry.getValue());
                        copied++;
                    } catch (Throwable ignored) {
                        // 单条失败：由 copied != total 让调用方放弃重建
                    }
                }
                return copied;
            }
            if (from instanceof Collection<?> src && to instanceof Collection) {
                Collection<Object> dst = (Collection<Object>) to;
                for (Object el : src.toArray()) {
                    try {
                        dst.add(el);
                        copied++;
                    } catch (Throwable ignored) {
                        // 同上
                    }
                }
            }
        } catch (Throwable ignored) {
            // 遍历失败：按"复制不全"处理
        }
        return copied;
    }

    // ---------------------------------------------------------------- 第三档：就地摘除

    private static Result inPlace(Object container, Object target, int maxDepth, Predicate<Object> skip,
                                  int total, int related, String note) {
        int swept = IdentitySweeper.sweep(container, target, maxDepth, skip);
        int after = SeverStorage.sizeOfContainer(container);
        return new Result(swept > 0 ? Outcome.INPLACE : Outcome.FAILED,
                total, related, after, -1, note + "；就地清扫=" + swept);
    }

    // ---------------------------------------------------------------- 数组

    /**
     * 数组：重建一个只包含"无关条目"的更短数组写回字段，并把旧数组里相关槽位置 {@code null}。
     *
     * <p>旧数组没法"就地清空"（长度固定），所以把相关位置的引用置 {@code null}：
     * 缓存了旧数组的地方再读也只能拿到 null，不会重新登记目标。
     */
    private static Result isolateArray(Field field, Object array, Object target,
                                       int maxDepth, Predicate<Object> skip) {
        int len = Array.getLength(array);
        boolean[] drop = new boolean[len];
        int related = 0;
        for (int i = 0; i < len; i++) {
            Object el = Array.get(array, i);
            if (wouldDropEntry(el, target, maxDepth, skip)) {
                drop[i] = true;
                related++;
            }
        }
        // 数组里"保留但内部引用目标"的容器元素：就地清内容（重建不会深入容器内部）
        boolean nestedCleaned = false;
        for (int i = 0; i < len; i++) {
            if (drop[i]) {
                continue;
            }
            Object el = Array.get(array, i);
            if (el != null && isContainerLike(el)
                    && IdentitySweeper.contains(el, target, maxDepth, skip)) {
                IdentitySweeper.sweep(el, target, maxDepth, skip);
                nestedCleaned = true;
            }
        }
        if (related == 0) {
            return new Result(nestedCleaned ? Outcome.INPLACE : Outcome.NOT_FOUND,
                    len, 0, -1, -1, nestedCleaned ? "只清理了数组元素内部的容器" : "");
        }
        int kept = len - related;
        Class<?> component = array.getClass().getComponentType();
        Object shorter = Array.newInstance(component, kept);
        int w = 0;
        for (int i = 0; i < len; i++) {
            if (drop[i]) {
                continue;
            }
            Array.set(shorter, w++, Array.get(array, i));
        }
        if (!SeverReflect.staticWrite(field, shorter)) {
            return inPlace(array, target, maxDepth, skip, len, related, "数组写回失败");
        }
        // 旧数组的相关槽位置 null：缓存了旧数组引用的代码不会再看到目标
        if (!component.isPrimitive()) {
            for (int i = 0; i < len; i++) {
                if (!drop[i]) {
                    continue;
                }
                try {
                    Array.set(array, i, null);
                } catch (Throwable ignored) {
                    // 个别组件类型不允许写 null：忽略
                }
            }
        }
        return new Result(Outcome.ARRAY_REBUILD, len, related, kept, Array.getLength(array),
                component.getName());
    }

    // ---------------------------------------------------------------- 判定

    /**
     * 统计"会被整条丢掉"的顶层条目数：
     * <ul>
     *   <li>Map：value 是目标 / <b>key 是目标</b> / value 是引用目标的包装对象；</li>
     *   <li>Collection：元素是目标 / 元素是引用目标的包装对象；</li>
     *   <li>嵌套容器<b>不算</b>（清扫会清它的内容，但条目本身保留）。</li>
     * </ul>
     */
    private static int countWouldDrop(Object container, Object target, int maxDepth, Predicate<Object> skip) {
        int related = 0;
        try {
            if (container instanceof Map<?, ?> map) {
                for (Object entryObj : map.entrySet().toArray()) {
                    if (!(entryObj instanceof Map.Entry<?, ?> entry)) {
                        continue;
                    }
                    if (entry.getKey() == target
                            || wouldDropEntry(entry.getValue(), target, maxDepth, skip)) {
                        related++;
                    }
                }
            } else if (container instanceof Collection<?> coll) {
                for (Object el : coll.toArray()) {
                    if (wouldDropEntry(el, target, maxDepth, skip)) {
                        related++;
                    }
                }
            }
        } catch (Throwable ignored) {
            // 遍历失败：按 0 处理（调用方会认为无需处理）
        }
        return related;
    }

    /** 单条"值/元素"是否会被整条丢掉（嵌套容器不算，交给就地清扫）。 */
    private static boolean wouldDropEntry(Object value, Object target, int maxDepth, Predicate<Object> skip) {
        if (value == null || isTrivial(value)) {
            return false;
        }
        if (value == target) {
            return true;
        }
        if (isContainerLike(value)) {
            return false;
        }
        return IdentitySweeper.contains(value, target, maxDepth, skip);
    }

    /** 容器/数组判断（与 {@link SeverStorage#isContainer} 一致，但不碰反射）。 */
    private static boolean isContainerLike(Object o) {
        return o instanceof Collection<?> || o instanceof Map<?, ?> || o.getClass().isArray();
    }

    /** 平凡值（字符串/数字/枚举/UUID 等）快速排除，避免为它们走对象图反射。 */
    private static boolean isTrivial(Object o) {
        return o instanceof String || o instanceof Number || o instanceof Boolean
                || o instanceof Character || o instanceof Enum<?> || o instanceof java.util.UUID;
    }
}
