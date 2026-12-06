package cn.autoforged.star_sword_mod_1785589476.discovery;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 从任意对象出发的<b>只读</b>对象图遍历器：做受限 BFS，收集图中所有 {@code float}/{@code double} 字段的
 * {@link ValueHandle}（每个句柄带一条人可读的路径 {@code origin}）。
 *
 * <h2>为什么需要它</h2>
 * <p>真实血量经常不在实体对象上，而是藏在"普通对象"里，那个对象又藏在模组的静态
 * {@code Map}/{@code List} 里。{@code HealthFieldResolver} 只走实例字段、并主动跳过
 * Map/Collection/静态字段，因此永远找不到这种结构。本类负责"把对象图展开到有界深度"，
 * 由上层决定哪些浮点字段才是血量。
 *
 * <h2>遍历语义（重要，逐条对应实现）</h2>
 * <ul>
 *   <li><b>深度上限</b>：{@link DiscoveryOptions#staticDepth()}。根对象 depth=0，
 *       只在 {@code depth < 上限} 时才继续入队子对象，因此最多访问到 depth=上限 的对象。</li>
 *   <li><b>每个对象只访问一次</b>：{@code Collections.newSetFromMap(new IdentityHashMap<>())}
 *       按<b>对象身份</b>（不是 {@code equals}）防环；同一个对象在多个路径下被引用时只展开一次。</li>
 *   <li><b>收集规则</b>：只要一个对象被访问，就把它<b>自身声明（含父类继承）的非静态 float/double 字段</b>
 *       全部收成 {@link ValueHandle}，句柄的 owner 就是这个对象本身。</li>
 *   <li><b>容器展开</b>：{@code Collection} 展开元素、{@code Map} 展开值；Map 的键只在"键本身是
 *       普通应用类型（本项目=模组类）"时展开，避免把 {@code Map<Level, Handler>} 里的一堆 Level
 *       键都走一遍（既慢又会把原版世界对象拖进图里）。</li>
 *   <li><b>跳过数组</b>：数组既不收集也不展开（数组元素的身份/长度不稳定，且不是"对象里藏字段"的形态）。</li>
 *   <li><b>跳过 null 字段值</b>：值为 null 的引用字段直接不跟进。</li>
 *   <li><b>跳过静态字段</b>：实例遍历<b>不</b>跟进 static 字段——静态根由
 *       {@link StaticRootWalker} 单独负责，混在一起会重复扫描、也会把全局状态误当成"实体状态"。</li>
 *   <li><b>跳过"值对象"</b>：String/Class/Enum/包装数字等不进入，它们不可能持有可写浮点字段。</li>
 * </ul>
 *
 * <h2>包前缀跳过规则与取舍</h2>
 * <p>以下前缀的类型<b>不递归进入</b>（{@code java.*}/{@code javax.*}/{@code sun.*}/{@code jdk.*}、
 * {@code net.minecraft.*}/{@code cpw.*}/{@code com.mojang.*}/{@code io.netty.*}/{@code it.unimi.*}/
 * {@code org.apache.*}），另外补充了一批同性质的"值/基础设施"前缀（{@code org.lwjgl.*}/
 * {@code org.joml.*}/{@code com.google.*}/{@code org.slf4j.*}/{@code org.objectweb.asm.*}），
 * 它们进入后只会产生噪声与开销。
 *
 * <p><b>取舍（"允许读它们作为持有者"）</b>：不递归进入 ≠ 完全无视。一个原版/JDK 对象如果
 * <b>自己声明了 float/double 字段</b>，它仍然会作为"持有者"被访问一次（只读它自己的字段，
 * 不再从它继续扩散）。否则"实体的血量字段恰好声明在原版父类里"这类情况会被误杀。
 *
 * <p><b>根对象是例外</b>：P2 的入口经常<b>就是</b>一个 {@code net.minecraft} 实体，若根也套用
 * "原版类型不扩散"，从实体出发这条主路径直接失效。因此 depth=0 的根对象<b>永远允许</b>跟进
 * 它的引用字段，只有 depth≥1 的对象才套用前缀规则。
 *
 * <p><b>已知盲区</b>：原版/JDK 对象内部若通过 {@code Object}/接口字段间接持有模组对象，
 * 由于我们不再从原版对象扩散，这类间接引用会被漏掉。这是为了把开销限制在"模组自己的对象图"
 * 而接受的代价。
 *
 * <h2>性能硬上限</h2>
 * <ul>
 *   <li>容器元素：每个容器最多 {@link DiscoveryOptions#maxElements()} 个（默认 64）；</li>
 *   <li>访问节点总数：{@code max(64, maxElements * 8)}（默认 512）；</li>
 *   <li>产出句柄总数：{@code max(64, maxElements * 4)}（默认 256）。</li>
 * </ul>
 * 任一上限触发都只截断并打一条限频日志，不抛异常。
 *
 * <h2>缓存策略（键与失效）</h2>
 * <ul>
 *   <li><b>类级字段元数据缓存</b>（{@link #FIELD_CACHE}）：{@code Class -> List<Field>}，
 *       反射结果与实例无关，<b>永久有效</b>。这才是"每个实体类最多反射一次"的真正收益。</li>
 *   <li><b>句柄级短缓存</b>（{@link #walkCached}）：键 = (根对象身份, 作用域对象身份)——<b>不</b>只按
 *       类缓存。原因是 {@link ValueHandle} 绑定的是<b>具体 owner 实例</b>，若按"实体类 + level"跨实例复用，
 *       会把玩家 A 的血量句柄发给玩家 B（写错对象）。入口是弱引用（{@link WeakReference}），
 *       TTL {@value #CACHE_TTL_NANOS} 纳秒（约 40 tick）；命中要求"TTL 未过期 + 全部句柄
 *       {@link ValueHandle#isStillValid()} 通过"，否则重新遍历。需要跨实例复用时应缓存"字段路径骨架"
 *       而不是句柄，本组件不做。</li>
 * </ul>
 *
 * <h2>硬约束</h2>
 * <p><b>纯只读</b>：全类不调用 {@link ValueHandle#write(float)}，也不写任何一个反射字段。
 * 全程 try/catch，任何异常只记限频日志，绝不向外抛。
 */
public final class ObjectGraphWalker {

    /** 路径分隔符：统一用箭头，日志里一眼能看出"从哪走过来的"。 */
    private static final String ARROW = " → ";

    /**
     * 不递归进入的类型前缀。
     *
     * <p>前 10 项是需求明确列出的 JDK/原版/第三方基础设施；后 5 项是同性质的补充（图形/数学/工具/日志/
     * 字节码库），它们内部要么是值对象、要么是框架对象，递归进去只会有噪声和开销。
     */
    private static final String[] NO_RECURSE_PREFIXES = {
            "java.", "javax.", "sun.", "jdk.",
            "net.minecraft.", "cpw.", "com.mojang.",
            "io.netty.", "it.unimi.", "org.apache.",
            "org.lwjgl.", "org.joml.", "com.google.", "org.slf4j.", "org.objectweb.asm."
    };

    /** 每个类（含父类继承）的非静态字段元数据缓存：反射结果与实例无关，永久有效。 */
    private static final Map<Class<?>, List<Field>> FIELD_CACHE = new ConcurrentHashMap<>();

    /** "该类是否声明了 float/double 字段"的缓存：用于决定原版/JDK 持有者值不值得入队。 */
    private static final Map<Class<?>, Boolean> FLOAT_FIELD_CACHE = new ConcurrentHashMap<>();

    /** 句柄级短缓存的 TTL：约 40 tick（2 秒）。见类注释"缓存策略"。 */
    private static final long CACHE_TTL_NANOS = 2_000_000_000L;

    /** 句柄级短缓存最多保留的条目数（防止长期运行后无限增长）。 */
    private static final int CACHE_MAX_ENTRIES = 32;

    /**
     * 句柄级短缓存：按<b>对象身份</b>建键，LRU 淘汰。
     *
     * <p>值里存的是具体 owner 的 {@link ValueHandle}，所以键必须绑定具体对象身份（而不是类），
     * 详见类注释"缓存策略"。
     */
    private static final Map<WalkCacheKey, CachedWalk> WALK_CACHE =
            new LinkedHashMap<>(16, 0.75F, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<WalkCacheKey, CachedWalk> eldest) {
                    return size() > CACHE_MAX_ENTRIES;
                }
            };

    private ObjectGraphWalker() {
    }

    // ===================== 公共入口 =====================

    /** 从对象出发遍历；根路径描述默认取运行时类名。 */
    public static List<ValueHandle> walk(Object root) {
        return walk(root, null);
    }

    /**
     * 从对象出发遍历，收集所有 float/double 字段句柄。
     *
     * @param root            根对象；为 {@code null} 时返回空列表
     * @param rootDescription 根节点在路径里的名字（如"实体"、"静态 Map"）；空白时取运行时类名
     * @return 不可变句柄列表；无结果时返回 {@link List#of()}
     */
    public static List<ValueHandle> walk(Object root, String rootDescription) {
        if (root == null) {
            return List.of();
        }
        final int maxDepth = DiscoveryOptions.staticDepth();
        final int maxElements = DiscoveryOptions.maxElements();
        final int maxNodes = Math.max(64, maxElements * 8);
        final int maxHandles = Math.max(64, maxElements * 4);

        List<ValueHandle> handles = new ArrayList<>();
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Frame> queue = new ArrayDeque<>();
        String rootPath = rootDescription == null || rootDescription.isBlank()
                ? typeName(root.getClass())
                : rootDescription;
        queue.add(new Frame(root, rootPath, 0));

        int nodes = 0;
        boolean nodeCapHit = false;
        boolean handleCapHit = false;

        while (!queue.isEmpty()) {
            Frame frame = queue.poll();
            Object object = frame.object;
            if (object == null || visited.contains(object)) {
                continue;
            }
            if (nodes >= maxNodes) {
                nodeCapHit = true;
                break;
            }
            nodes++;
            visited.add(object);

            Class<?> type = object.getClass();
            try {
                // 容器：展开元素，本身没有"字段"语义（HashMap 的内部 table 之类不该被当成业务字段）。
                if (object instanceof Collection<?> collection) {
                    expandCollection(collection, frame, queue, visited, maxDepth, maxElements);
                    continue;
                }
                if (object instanceof Map<?, ?> map) {
                    expandMap(map, frame, queue, visited, maxDepth, maxElements);
                    continue;
                }

                List<Field> fields = fieldsOf(type);

                // 1) 先收本对象自身的浮点字段（这就是"允许读它们作为持有者"）。
                for (Field field : fields) {
                    if (handles.size() >= maxHandles) {
                        handleCapHit = true;
                        break;
                    }
                    Class<?> fieldType = field.getType();
                    if (fieldType == float.class || fieldType == double.class) {
                        handles.add(new ValueHandle(object, field, frame.path + "." + field.getName()));
                    }
                }
                if (handleCapHit) {
                    break;
                }
                if (frame.depth >= maxDepth) {
                    continue;
                }
                // 2) 原版/JDK 类型只在 depth=0（根）时允许继续扩散，depth≥1 时只当"持有者"读一层。
                boolean canSpread = frame.depth == 0 || !isNoRecurseType(type);
                if (!canSpread) {
                    continue;
                }
                // 3) 跟进引用字段（静态字段不在这里处理，见类注释）。
                for (Field field : fields) {
                    Class<?> declaredType = field.getType();
                    if (declaredType.isPrimitive() || declaredType.isArray()) {
                        continue;
                    }
                    Object value;
                    try {
                        value = field.get(object);
                    } catch (Throwable ignored) {
                        continue;
                    }
                    enqueue(queue, visited, value, frame.path + ARROW + field.getName(),
                            frame.depth + 1, maxDepth);
                }
            } catch (Throwable t) {
                // 单个坏节点（字段类型缺失、模块访问限制、getter 副作用…）只跳过它，不中断整次遍历。
                logThrottled("ObjectGraphWalker.node." + type.getName(),
                        "ObjectGraphWalker 遍历节点异常，已跳过该节点 | 类=" + type.getName() + " 异常=" + t);
            }
        }

        if (nodeCapHit) {
            logThrottled("ObjectGraphWalker.nodeCap",
                    "ObjectGraphWalker 访问节点数触发硬上限，结果被截断 | 节点=" + nodes + "/" + maxNodes
                            + " 句柄=" + handles.size() + "/" + maxHandles);
        } else if (handleCapHit) {
            logThrottled("ObjectGraphWalker.handleCap",
                    "ObjectGraphWalker 句柄数触发硬上限，结果被截断 | 句柄=" + handles.size() + "/" + maxHandles);
        }
        return handles.isEmpty() ? List.of() : List.copyOf(handles);
    }

    /**
     * 带短缓存的遍历入口（见类注释"缓存策略"）。同一个根对象在 TTL 内重复调用只遍历一次。
     *
     * @param root  根对象
     * @param scope 作用域对象（建议传 {@code Level} 或实体所属世界），用于区分"同一对象在不同世界/上下文"；
     *              可为 {@code null}
     */
    public static List<ValueHandle> walkCached(Object root, Object scope) {
        return walkCached(root, null, scope);
    }

    /**
     * 带短缓存的遍历入口。
     *
     * @param root            根对象
     * @param rootDescription 根节点路径描述；为 {@code null} 时取运行时类名
     * @param scope           作用域对象，可为 {@code null}
     */
    public static List<ValueHandle> walkCached(Object root, String rootDescription, Object scope) {
        if (root == null) {
            return List.of();
        }
        WalkCacheKey key = new WalkCacheKey(root, scope);
        long now = System.nanoTime();
        synchronized (WALK_CACHE) {
            CachedWalk cached = WALK_CACHE.get(key);
            if (cached != null) {
                if (now - cached.expiresAt() < 0 && allHandlesValid(cached.handles())) {
                    return cached.handles();
                }
                // 过期 / 句柄失效：整批作废，重新遍历；否则会把旧 owner 的句柄继续发出去。
                WALK_CACHE.remove(key);
            }
        }
        List<ValueHandle> fresh = walk(root, rootDescription);
        synchronized (WALK_CACHE) {
            WALK_CACHE.put(key, new CachedWalk(now + CACHE_TTL_NANOS, fresh));
        }
        return fresh;
    }

    /** 清空句柄级短缓存（排查 / 单测用）。类级字段元数据缓存不在这里清：它本就与实例无关。 */
    public static void clearCache() {
        synchronized (WALK_CACHE) {
            WALK_CACHE.clear();
        }
    }

    // ===================== 扩散规则 =====================

    /**
     * 一个类型是否属于"不递归进入"的 JDK/原版/第三方基础设施类型。
     *
     * <p>公开给 {@link StaticRootWalker} 复用同一套前缀口径，避免两处规则漂移。
     */
    public static boolean isNoRecurseType(Class<?> type) {
        if (type == null) {
            return true;
        }
        String name = type.getName();
        for (String prefix : NO_RECURSE_PREFIXES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 一个实例引用值是否值得入队。
     *
     * <p>三条规则：
     * <ol>
     *   <li>容器必进（否则 {@code Map<Level, Handler>} 这类静态根根本展不开）；</li>
     *   <li>普通应用类型（本项目=模组类）必进；</li>
     *   <li>原版/JDK 等"不递归类型"：只有它自己声明了 float/double 字段时才进——
     *       作为"持有者"读一层浮点字段，然后不再扩散（"允许读它们作为持有者"的落点）。</li>
     * </ol>
     */
    private static void enqueue(Deque<Frame> queue, Set<Object> visited, Object value,
                                String path, int depth, int maxDepth) {
        if (value == null || depth > maxDepth) {
            return;
        }
        if (visited.contains(value)) {
            return;
        }
        Class<?> type = value.getClass();
        if (type.isArray() || isValueLike(type)) {
            return;
        }
        if (!(value instanceof Collection<?>) && !(value instanceof Map<?, ?>) && isNoRecurseType(type)
                && !declaresFloatField(type)) {
            return;
        }
        queue.add(new Frame(value, path, depth));
    }

    /** 值对象：不可能持有可写浮点字段，进入只会白跑。 */
    private static boolean isValueLike(Class<?> type) {
        if (type == null) {
            return true;
        }
        return type == String.class
                || type == Class.class
                || type.isEnum()
                || Number.class.isAssignableFrom(type)
                || type == Boolean.class
                || type == Character.class;
    }

    /** 普通应用类型（本项目=模组类）：非 JDK/原版/已列第三方、非值对象、非数组。 */
    private static boolean isAppType(Class<?> type) {
        return type != null && !type.isArray() && !isValueLike(type) && !isNoRecurseType(type);
    }

    // ===================== 容器展开 =====================

    /** 展开 {@code Collection}：元素上限 {@code maxElements}；深度到顶则不展开。 */
    private static void expandCollection(Collection<?> collection, Frame frame, Deque<Frame> queue,
                                         Set<Object> visited, int maxDepth, int maxElements) {
        if (frame.depth >= maxDepth) {
            return;
        }
        int index = 0;
        try {
            for (Object element : collection) {
                if (index >= maxElements) {
                    logThrottled("ObjectGraphWalker.collectionCap",
                            "ObjectGraphWalker 集合元素超过上限，" + "已截断 | 容器="
                                    + typeName(collection.getClass()) + " 上限=" + maxElements);
                    break;
                }
                enqueue(queue, visited, element,
                        frame.path + ARROW + "Collection 项[" + index + "]",
                        frame.depth + 1, maxDepth);
                index++;
            }
        } catch (Throwable t) {
            logThrottled("ObjectGraphWalker.collection." + collection.getClass().getName(),
                    "ObjectGraphWalker 遍历集合异常，已截断该集合 | 容器="
                            + typeName(collection.getClass()) + " 异常=" + t);
        }
    }

    /**
     * 展开 {@code Map}：只取<b>值</b>（以及"键本身是普通应用类型"时的键），条目上限 {@code maxElements}。
     *
     * <p>为什么不展开全部键：{@code Map<Level, Handler>} 的键是原版世界对象，展开它们既慢又会把大片
     * 原版状态拖进图里；而 {@code Map<Controller, ?>} 这种反向表里的模组键仍是值得走的，所以只放行
     * 普通应用类型作为键。
     */
    private static void expandMap(Map<?, ?> map, Frame frame, Deque<Frame> queue,
                                  Set<Object> visited, int maxDepth, int maxElements) {
        if (frame.depth >= maxDepth) {
            return;
        }
        int index = 0;
        try {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (index >= maxElements) {
                    logThrottled("ObjectGraphWalker.mapCap",
                            "ObjectGraphWalker Map 条目超过上限，已截断 | 容器="
                                    + typeName(map.getClass()) + " 上限=" + maxElements);
                    break;
                }
                String entryLabel = safeLabel(entry.getKey());
                enqueue(queue, visited, entry.getValue(),
                        frame.path + ARROW + "Map 值[" + entryLabel + "]",
                        frame.depth + 1, maxDepth);
                Object key = entry.getKey();
                if (key != null && isAppType(key.getClass())) {
                    enqueue(queue, visited, key,
                            frame.path + ARROW + "Map 键[" + entryLabel + "]",
                            frame.depth + 1, maxDepth);
                }
                index++;
            }
        } catch (Throwable t) {
            logThrottled("ObjectGraphWalker.map." + map.getClass().getName(),
                    "ObjectGraphWalker 遍历 Map 异常，已截断该 Map | 容器="
                            + typeName(map.getClass()) + " 异常=" + t);
        }
    }

    // ===================== 反射元数据（类级缓存） =====================

    /**
     * 一个类（含父类继承）的全部<b>非静态、非 synthetic</b> 字段，并尽量 {@code setAccessible}。
     *
     * <p>按类永久缓存：字段结构不会在运行期改变，这是"每个实体类最多反射一次"的落点。
     * 返回顺序是"子类字段在前、父类字段在后"，路径可读性更好。
     */
    private static List<Field> fieldsOf(Class<?> type) {
        if (type == null) {
            return List.of();
        }
        List<Field> cached = FIELD_CACHE.get(type);
        if (cached != null) {
            return cached;
        }
        List<Field> collected = new ArrayList<>();
        Class<?> current = type;
        try {
            while (current != null && current != Object.class) {
                Field[] declared;
                try {
                    declared = current.getDeclaredFields();
                } catch (Throwable t) {
                    break;
                }
                for (Field field : declared) {
                    try {
                        if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                            continue;
                        }
                        try {
                            field.setAccessible(true);
                        } catch (Throwable ignored) {
                            // 模块系统限制：读不到时 ValueHandle.read() 返回 NaN，不影响流程。
                        }
                        collected.add(field);
                    } catch (Throwable ignored) {
                        // 单个字段异常不影响其它字段。
                    }
                }
                current = current.getSuperclass();
            }
        } catch (Throwable ignored) {
            // 类层次异常（NoClassDefFoundError 等）：用已收集到的部分。
        }
        List<Field> result = collected.isEmpty() ? List.of() : List.copyOf(collected);
        FIELD_CACHE.put(type, result);
        return result;
    }

    /** 该类（含父类继承）是否声明了非静态 float/double 字段；缓存判定结果。 */
    private static boolean declaresFloatField(Class<?> type) {
        if (type == null) {
            return false;
        }
        Boolean cached = FLOAT_FIELD_CACHE.get(type);
        if (cached != null) {
            return cached;
        }
        boolean found = false;
        Class<?> current = type;
        try {
            while (current != null && current != Object.class) {
                Field[] declared;
                try {
                    declared = current.getDeclaredFields();
                } catch (Throwable t) {
                    break;
                }
                for (Field field : declared) {
                    if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                        continue;
                    }
                    Class<?> fieldType = field.getType();
                    if (fieldType == float.class || fieldType == double.class) {
                        found = true;
                        break;
                    }
                }
                if (found) {
                    break;
                }
                current = current.getSuperclass();
            }
        } catch (Throwable ignored) {
            // 保守按 false 处理：不值得入队。
        }
        FLOAT_FIELD_CACHE.put(type, found);
        return found;
    }

    // ===================== 路径标签 =====================

    /** 类名：优先简单名，匿名/局部类没有简单名时退回全名。 */
    private static String typeName(Class<?> type) {
        if (type == null) {
            return "?";
        }
        try {
            String simple = type.getSimpleName();
            return simple == null || simple.isEmpty() ? type.getName() : simple;
        } catch (Throwable t) {
            return "?";
        }
    }

    /**
     * Map 键的<b>安全</b>短标签。
     *
     * <p>不直接对所有键调 {@code toString()}：任意对象的 toString 可能很慢、可能有副作用、可能抛异常；
     * 只对确定安全的类型做具体渲染，其余只给类型名。
     */
    private static String safeLabel(Object key) {
        if (key == null) {
            return "null";
        }
        try {
            if (key instanceof String text) {
                return text.length() > 32 ? "\"" + text.substring(0, 32) + "…\"" : "\"" + text + "\"";
            }
            if (key instanceof Enum<?> enumKey) {
                return enumKey.getDeclaringClass().getSimpleName() + "." + enumKey.name();
            }
            if (key instanceof Class<?> clazz) {
                return "Class[" + typeName(clazz) + "]";
            }
            if (key instanceof UUID uuid) {
                return uuid.toString();
            }
            if (key instanceof Number || key instanceof Boolean || key instanceof Character) {
                return String.valueOf(key);
            }
            return "<" + typeName(key.getClass()) + ">";
        } catch (Throwable t) {
            return "?";
        }
    }

    // ===================== 缓存辅助 =====================

    /** 缓存命中要求"所有句柄仍有效"；任一失效就整批重算。 */
    private static boolean allHandlesValid(List<ValueHandle> handles) {
        if (handles == null) {
            return false;
        }
        for (ValueHandle handle : handles) {
            if (handle == null || !handle.isStillValid()) {
                return false;
            }
        }
        return true;
    }

    /** 统一的限频日志入口（每 40 tick 最多一行）。 */
    private static void logThrottled(String key, String message) {
        ModLog.logThrottled(key, ModLog.TICK_INTERVAL, ModLog.PARSE, message);
    }

    /** BFS 队列节点：对象 + 到它的路径描述 + 深度。 */
    private static final class Frame {
        private final Object object;
        private final String path;
        private final int depth;

        private Frame(Object object, String path, int depth) {
            this.object = object;
            this.path = path;
            this.depth = depth;
        }
    }

    /**
     * 句柄级缓存键：按对象<b>身份</b>比较，用弱引用持有，避免把实体/世界对象永久钉在内存里。
     *
     * <p>弱引用被 GC 后 {@code get() == null}，键不再可能命中，最终由 LRU 淘汰清理。
     */
    private static final class WalkCacheKey {
        private final WeakReference<Object> root;
        private final WeakReference<Object> scope;
        private final int hash;

        private WalkCacheKey(Object root, Object scope) {
            this.root = new WeakReference<>(root);
            this.scope = new WeakReference<>(scope);
            this.hash = System.identityHashCode(root) * 31 + System.identityHashCode(scope);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof WalkCacheKey key)) {
                return false;
            }
            Object thisRoot = root.get();
            Object otherRoot = key.root.get();
            // 根已回收则这个键视为永不相等（条目只剩被淘汰一条路）。
            return thisRoot != null && thisRoot == otherRoot && scope.get() == key.scope.get();
        }
    }

    /** 缓存值：过期时间 + 句柄列表。 */
    private record CachedWalk(long expiresAt, List<ValueHandle> handles) {
    }
}
