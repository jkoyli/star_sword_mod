package cn.autoforged.star_sword_mod_1785589476.sever;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 静态根扫描（<b>纯 JDK</b>）：从所有已加载类的静态引用字段出发做对象图 BFS，
 * 找出"能（传递地）到达目标实体"的静态容器。
 *
 * <p>只扫描、不修改。所有上限都是硬上限，超限只标 {@code [truncated]} 并继续，绝不抛出到调用方：
 * 静态字段、BFS 节点、单次时间预算、单容器元素、路径深度、命中条数，全部由
 * {@link SeverOptions.Limits} 传入（离线自测可用更小的预算）。
 *
 * <h2>遍历范围（决定误报量与卡顿，沿用 agent 版断根工具的取舍）</h2>
 * <ul>
 *   <li><b>容器总是被查看</b>（数组 / {@code Collection} / {@code Map}，包括 JDK 集合）——
 *       这样才能穿过 {@code Map<X, List<Y>>} 这种结构；</li>
 *   <li>但只有<b>第三方/模组类对象</b>才会被深入反射字段；{@code net.minecraft.*}、
 *       {@code net.minecraftforge.*}、{@code cpw.mods.*}、{@code com.mojang.*}、JDK 类（除容器外）
 *       不深入；</li>
 *   <li>实体（{@code net.minecraft.world.entity.Entity} 及子类）与 {@code Level} 不深入，
 *       否则 {@code MinecraftServer -> ServerLevel -> 全部实体} 这张巨型图会把扫描拖死。</li>
 * </ul>
 *
 * <h2>两轮命中</h2>
 * <p>第一轮：BFS 中"某节点的直接子对象就是目标"→ 记命中，从根往下取<b>第一个容器</b>作为手术点。<br>
 * 第二轮：BFS 用 identity 去重，所以"同一个 controller 同时被 Map 和 List 装着"时第二个容器不会再次展开；
 * 因此把已发现路径上的对象记为 {@code related}，再扫一遍所有已访问容器，凡是直接装着 {@code related}
 * 对象（或目标）的容器都补一条命中。{@code related} 同时是手术时"该摘谁"的判据。
 */
final class SeverScan {

    private SeverScan() {
    }

    // ---------------------------------------------------------------- 数据结构

    /** 一条命中：某个静态根 -> ... -> 容器的引用链，以及"容器里通向目标的那一条"。 */
    static final class Hit {
        final String rootDesc;
        final Field rootField;
        final Object rootValue;
        final Object container;
        final String kind;
        final int containerSize;
        final Object element;
        final int index;
        final Object key;
        final String path;

        Hit(String rootDesc, Field rootField, Object rootValue, Object container, String kind,
                int containerSize, Object element, int index, Object key, String path) {
            this.rootDesc = rootDesc;
            this.rootField = rootField;
            this.rootValue = rootValue;
            this.container = container;
            this.kind = kind;
            this.containerSize = containerSize;
            this.element = element;
            this.index = index;
            this.key = key;
            this.path = path;
        }

        String summarize() {
            if (container == null) {
                return "root=" + rootDesc + " container=NONE index=-1 path=" + path;
            }
            return "root=" + rootDesc + " container=" + kind + " size=" + containerSize
                    + " index=" + index + " key=" + SeverReflect.describe(key)
                    + " element=" + SeverReflect.describe(element) + " path=" + path;
        }
    }

    /** 扫描结果 + 统计。 */
    static final class Result {
        final List<Hit> hits = new ArrayList<>();
        /** 出现在"根 -> 目标"路径上的所有对象（identity），断根时用来判断哪些元素该摘。 */
        final Map<Object, Boolean> related = new IdentityHashMap<>();
        final Map<Object, StringBuilder> rootDescs = new IdentityHashMap<>();

        SeverOptions.Limits limits;

        int classCount;
        int staticFields;
        int rootCount;
        int nodes;
        int containers;
        int skippedFields;
        int hitsDropped;
        boolean truncated;
        boolean timedOut;
        boolean depthLimited;
        long elapsedMs;
        String targetDesc = "null";

        String summary() {
            return "target=" + targetDesc + " classes=" + classCount
                    + " staticRefFields=" + staticFields
                    + " roots=" + rootCount + " nodes=" + nodes + " containers=" + containers
                    + " hits=" + hits.size() + " related=" + related.size()
                    + " elapsed=" + elapsedMs + "ms"
                    + " limits=[" + (limits == null ? "?" : limits) + "]"
                    + (truncated ? " [truncated]" : "")
                    + (timedOut ? " [timeout]" : "")
                    + (depthLimited ? " [depth-limit]" : "")
                    + (hitsDropped > 0 ? " [hits-dropped=" + hitsDropped + "]" : "");
        }
    }

    private static final class Node {
        final Object value;
        final Node parent;
        final Field field;
        final Object container;
        final Object key;
        final int index;
        final int depth;
        final String edge;
        final String rootDesc;
        final Field rootField;
        final Object rootValue;

        Node(Object value, Node parent, Field field, Object container, Object key, int index,
                int depth, String edge, String rootDesc, Field rootField, Object rootValue) {
            this.value = value;
            this.parent = parent;
            this.field = field;
            this.container = container;
            this.key = key;
            this.index = index;
            this.depth = depth;
            this.edge = edge;
            this.rootDesc = rootDesc;
            this.rootField = rootField;
            this.rootValue = rootValue;
        }
    }

    // ---------------------------------------------------------------- 入口

    /**
     * 扫描"能到达 target 的静态容器"。
     *
     * @param target        目标对象（通常是实体）
     * @param loadedClasses 当前 JVM 已加载类清单（来自 {@code LoadedClassProvider}）
     * @param limits        硬上限
     * @param log           日志出口
     */
    static Result scan(Object target, Class<?>[] loadedClasses, SeverOptions.Limits limits, SeverLog log) {
        return new Scan(target, loadedClasses, limits == null ? SeverOptions.Limits.defaults() : limits, log).run();
    }

    // ---------------------------------------------------------------- 实现

    private static final class Scan {
        private final Object target;
        private final Class<?>[] loadedClasses;
        private final SeverOptions.Limits limits;
        private final SeverLog log;
        private final Result r = new Result();
        private final Map<Object, Node> seen = new IdentityHashMap<>();
        private final ArrayDeque<Node> queue = new ArrayDeque<>();
        private final Set<String> hitKeys = ConcurrentHashMap.newKeySet();
        private long start;

        // 游戏基类只解析一次（每个对象都走一次 findClass 太贵）
        private Class<?> mcEntityClass;
        private Class<?> mcLevelClass;

        Scan(Object target, Class<?>[] loadedClasses, SeverOptions.Limits limits, SeverLog log) {
            this.target = target;
            this.loadedClasses = loadedClasses;
            this.limits = limits;
            this.log = log == null ? SeverLog.NONE : log;
        }

        Result run() {
            start = System.currentTimeMillis();
            r.limits = limits;
            r.targetDesc = SeverReflect.describe(target);
            if (target == null) {
                return r;
            }
            if (loadedClasses == null || loadedClasses.length == 0) {
                r.elapsedMs = System.currentTimeMillis() - start;
                log.warn("scan: 没有运行期类枚举能力（agent 未安装），无法扫描静态根");
                return r;
            }
            r.classCount = loadedClasses.length;
            resolveGameClasses();

            List<Class<?>> ordered = new ArrayList<>(loadedClasses.length);
            for (Class<?> c : loadedClasses) {
                if (c != null && priority(c) >= 0) {
                    ordered.add(c);
                }
            }
            ordered.sort((a, b) -> Integer.compare(priority(a), priority(b)));

            List<Node> roots = new ArrayList<>();
            for (Class<?> c : ordered) {
                if (r.staticFields >= limits.maxStaticFields) {
                    r.truncated = true;
                    break;
                }
                Field[] fs;
                try {
                    fs = c.getDeclaredFields();
                } catch (Throwable t) {
                    r.skippedFields++;
                    continue;
                }
                for (Field f : fs) {
                    if (!Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    if (r.staticFields >= limits.maxStaticFields) {
                        r.truncated = true;
                        break;
                    }
                    Class<?> fieldType;
                    try {
                        fieldType = f.getType();
                    } catch (Throwable t) {
                        // 字段类型是 dist-invalid 的客户端类等：跳过这个字段，不要整轮扫描失败。
                        r.skippedFields++;
                        continue;
                    }
                    if (fieldType.isPrimitive()) {
                        continue;
                    }
                    r.staticFields++;
                    Object v;
                    try {
                        v = SeverReflect.staticValue(f);
                    } catch (Throwable t) {
                        r.skippedFields++;
                        continue;
                    }
                    if (v == null || skipRootValue(v)) {
                        continue;
                    }
                    String desc = c.getName() + "#" + f.getName();
                    if (v == target) {
                        // 静态字段直接就是目标：路径上没有容器，只能报告
                        addHit(desc, f, v, null, target, -1, null,
                                desc + " : " + SeverReflect.describe(v) + " (静态字段 == 目标)");
                        continue;
                    }
                    if (!traversable(v)) {
                        continue;
                    }
                    StringBuilder sb = r.rootDescs.get(v);
                    if (sb == null) {
                        sb = new StringBuilder(desc);
                        r.rootDescs.put(v, sb);
                    } else if (sb.length() < 500) {
                        sb.append('|').append(desc);
                    }
                    roots.add(new Node(v, null, null, null, null, -1, 0, "", desc, f, v));
                }
            }
            r.rootCount = roots.size();

            for (Node n : roots) {
                if (seen.containsKey(n.value)) {
                    continue;
                }
                seen.put(n.value, n);
                queue.add(n);
            }

            while (!queue.isEmpty()) {
                if (r.hits.size() >= limits.maxHits) {
                    r.truncated = true;
                    break;
                }
                if ((r.nodes & 0x3F) == 0 && System.currentTimeMillis() - start > limits.scanBudgetMs) {
                    r.timedOut = true;
                    r.truncated = true;
                    break;
                }
                Node n = queue.poll();
                if (n == null) {
                    break;
                }
                if (++r.nodes > limits.maxNodes) {
                    r.truncated = true;
                    break;
                }
                try {
                    if (isContainer(n.value)) {
                        r.containers++;
                        visitContainer(n);
                    } else {
                        visitFields(n);
                    }
                } catch (Throwable t) {
                    log.warn("scan node failed " + SeverReflect.describe(n.value) + ": " + t);
                }
            }

            // 第二轮：BFS 的 identity 去重会让"同一个对象被多个静态容器共享"的容器漏报，
            // 这里把已发现路径上的对象当作"相关"，再扫一遍所有已访问容器补命中。
            if (!r.hits.isEmpty()) {
                secondPass();
            }

            r.elapsedMs = System.currentTimeMillis() - start;
            return r;
        }

        private void resolveGameClasses() {
            mcEntityClass = SeverReflect.findClass(loadedClasses, "net.minecraft.world.entity.Entity");
            mcLevelClass = SeverReflect.findClass(loadedClasses, "net.minecraft.world.level.Level");
        }

        // ------------------------------------------------------------ 第二轮命中

        private void secondPass() {
            List<Node> containers = new ArrayList<>();
            for (Node n : seen.values()) {
                if (isContainer(n.value)) {
                    containers.add(n);
                }
            }
            for (Node n : containers) {
                if (r.hits.size() >= limits.maxHits) {
                    r.truncated = true;
                    break;
                }
                if (System.currentTimeMillis() - start > limits.scanBudgetMs) {
                    r.timedOut = true;
                    r.truncated = true;
                    break;
                }
                Object c = n.value;
                forEachElement(c, (el, key, index, edge) -> {
                    if (el == null || el == c) {
                        return;
                    }
                    if (el == target || r.related.containsKey(el)) {
                        recordSyntheticHit(n, el, key, index, edge);
                    }
                });
            }
        }

        private void recordSyntheticHit(Node containerNode, Object el, Object key, int index, String edge) {
            List<Node> chain = new ArrayList<>();
            for (Node n = containerNode; n != null; n = n.parent) {
                chain.add(0, n);
            }
            if (chain.isEmpty()) {
                return;
            }
            Node root = chain.get(0);
            StringBuilder sb = new StringBuilder(192);
            sb.append(joinedRoot(root)).append(" : ").append(SeverReflect.describe(root.value));
            for (int i = 1; i < chain.size(); i++) {
                Node n = chain.get(i);
                sb.append(" -> ").append(n.edge).append(' ').append(SeverReflect.describe(n.value));
            }
            sb.append(" -> ").append(edge).append(' ').append(SeverReflect.describe(el))
              .append(" -> ... -> ").append(SeverReflect.describe(target)).append("(已发现路径)");
            addHit(joinedRoot(root), root.rootField, root.rootValue, containerNode.value, el, index, key,
                    cutPath(sb.toString()));
        }

        // ------------------------------------------------------------ 遍历

        private void visitFields(Node n) {
            Object o = n.value;
            Field[] fs = SeverReflect.instanceFields(o.getClass());
            for (Field f : fs) {
                Object v;
                try {
                    v = SeverReflect.instanceValue(o, f);
                } catch (Throwable t) {
                    r.skippedFields++;
                    continue;
                }
                if (v == null) {
                    continue;
                }
                child(n, v, f, null, null, -1, "." + f.getName());
            }
        }

        private void visitContainer(Node n) {
            Object c = n.value;
            forEachElement(c, (el, key, index, edge) -> child(n, el, null, c, key, index, edge));
        }

        /** 统一遍历容器元素；数组 / Map / ArrayList / 其它 Collection 的取法都在这里。 */
        private void forEachElement(Object c, ElemSink sink) {
            if (c == null) {
                return;
            }
            if (c.getClass().isArray()) {
                int len;
                try {
                    len = Array.getLength(c);
                } catch (Throwable t) {
                    return;
                }
                int lim = Math.min(len, limits.maxElements);
                if (len > limits.maxElements) {
                    r.truncated = true;
                }
                for (int i = 0; i < lim; i++) {
                    Object el;
                    try {
                        el = Array.get(c, i);
                    } catch (Throwable t) {
                        continue;
                    }
                    if (el != null) {
                        sink.accept(el, null, i, "[" + i + "]");
                    }
                }
                return;
            }
            if (c instanceof Map) {
                int count = 0;
                try {
                    for (Map.Entry<?, ?> e : ((Map<?, ?>) c).entrySet()) {
                        if (count++ >= limits.maxElements) {
                            r.truncated = true;
                            break;
                        }
                        Object key = e.getKey();
                        Object val = e.getValue();
                        if (key != null) {
                            sink.accept(key, key, -1, "{key=" + SeverReflect.describe(key) + "}");
                        }
                        if (val != null) {
                            sink.accept(val, key, -1, "[key=" + SeverReflect.describe(key) + "]");
                        }
                    }
                    return;
                } catch (Throwable t) {
                    log.warn("map iteration failed " + SeverReflect.describe(c) + ": " + t);
                    return;
                }
            }
            if (c instanceof Collection) {
                if (SeverStorage.isArrayList(c)) {
                    Object[] data = SeverStorage.listData(c);
                    int size = SeverStorage.listSize(c);
                    if (data != null && size >= 0) {
                        int lim = Math.min(Math.min(size, data.length), limits.maxElements);
                        if (size > limits.maxElements) {
                            r.truncated = true;
                        }
                        for (int i = 0; i < lim; i++) {
                            Object el = data[i];
                            if (el != null) {
                                sink.accept(el, null, i, "[" + i + "]");
                            }
                        }
                        return;
                    }
                    // 底层存储拿不到：退化到迭代器（iterator 通常没有被模组保护）
                }
                int count = 0;
                try {
                    for (Object el : (Collection<?>) c) {
                        if (count >= limits.maxElements) {
                            r.truncated = true;
                            break;
                        }
                        int idx = count++;
                        if (el != null) {
                            sink.accept(el, null, idx, "[" + idx + "]");
                        }
                    }
                } catch (Throwable t) {
                    log.warn("collection iteration failed " + SeverReflect.describe(c) + ": " + t);
                }
            }
        }

        private interface ElemSink {
            void accept(Object el, Object key, int index, String edge);
        }

        private void child(Node parent, Object v, Field field, Object container, Object key, int index, String edge) {
            int depth = parent.depth + 1;
            if (depth > limits.maxDepth) {
                r.depthLimited = true;
                return;
            }
            if (v == target) {
                recordHit(parent, v, container, key, index, edge);
                return;
            }
            if (!traversable(v)) {
                return;
            }
            if (seen.containsKey(v)) {
                return;
            }
            Node cn = new Node(v, parent, field, container, key, index, depth, edge,
                    parent.rootDesc, parent.rootField, parent.rootValue);
            seen.put(v, cn);
            queue.add(cn);
        }

        // ------------------------------------------------------------ 命中

        private void recordHit(Node parent, Object childValue, Object container, Object key, int index, String edge) {
            List<Node> chain = new ArrayList<>();
            for (Node n = parent; n != null; n = n.parent) {
                chain.add(0, n);
            }
            if (chain.isEmpty()) {
                return;
            }
            int ci = -1;
            for (int i = 0; i < chain.size(); i++) {
                if (isContainer(chain.get(i).value)) {
                    ci = i;
                    break;
                }
            }
            Object hitContainer = null;
            Object element;
            int hitIndex = -1;
            Object hitKey = null;
            if (ci >= 0) {
                hitContainer = chain.get(ci).value;
                if (ci == chain.size() - 1) {
                    element = childValue;
                    hitIndex = index;
                    hitKey = key;
                } else {
                    Node after = chain.get(ci + 1);
                    element = after.value;
                    hitIndex = after.index;
                    hitKey = after.key;
                }
            } else {
                element = chain.size() > 1 ? chain.get(1).value : childValue;
            }

            StringBuilder sb = new StringBuilder(192);
            Node root = chain.get(0);
            sb.append(joinedRoot(root)).append(" : ").append(SeverReflect.describe(root.value));
            for (int i = 1; i < chain.size(); i++) {
                Node n = chain.get(i);
                sb.append(" -> ").append(n.edge).append(' ').append(SeverReflect.describe(n.value));
            }
            sb.append(" -> ").append(edge).append(' ').append(SeverReflect.describe(childValue));

            for (Node n : chain) {
                r.related.put(n.value, Boolean.TRUE);
            }
            r.related.put(childValue, Boolean.TRUE);

            addHit(joinedRoot(root), root.rootField, root.rootValue, hitContainer, element,
                    hitIndex, hitKey, cutPath(sb.toString()));
        }

        private void addHit(String rootDesc, Field rootField, Object rootValue, Object container,
                Object element, int index, Object key, String path) {
            String k = System.identityHashCode(container) + ":" + System.identityHashCode(element)
                    + ":" + System.identityHashCode(rootValue);
            if (!hitKeys.add(k)) {
                return;
            }
            if (r.hits.size() >= limits.maxHits) {
                r.hitsDropped++;
                r.truncated = true;
                return;
            }
            String kind = container == null ? "NONE" : SeverStorage.kind(container);
            int size = container == null ? -1 : SeverStorage.sizeOfContainer(container);
            r.hits.add(new Hit(rootDesc, rootField, rootValue, container, kind, size, element, index, key, path));
        }

        private String joinedRoot(Node root) {
            StringBuilder sb = r.rootDescs.get(root.rootValue);
            return sb == null ? root.rootDesc : sb.toString();
        }

        // ------------------------------------------------------------ 判定

        private boolean isContainer(Object o) {
            if (o == null) {
                return false;
            }
            return o.getClass().isArray() || o instanceof Collection || o instanceof Map;
        }

        /** 该对象是否值得深入反射字段。 */
        private boolean traversable(Object v) {
            if (v == null) {
                return false;
            }
            Class<?> c = v.getClass();
            if (c.isArray() || v instanceof Collection || v instanceof Map) {
                return true;
            }
            if (isGameObject(v)) {
                return false;
            }
            return priority(c) == 0;
        }

        private boolean isGameObject(Object v) {
            if (mcEntityClass != null && mcEntityClass.isInstance(v)) {
                return true;
            }
            return mcLevelClass != null && mcLevelClass.isInstance(v);
        }
    }

    // ---------------------------------------------------------------- 公共判定（SeverSurgery 也复用）

    /** 该对象是一个容器（数组 / Collection / Map）。 */
    static boolean isContainerObject(Object o) {
        if (o == null) {
            return false;
        }
        return o.getClass().isArray() || o instanceof Collection || o instanceof Map;
    }

    /** 根枚举优先级：0 = 模组/第三方类（优先扫），1 = Minecraft/Forge 类（次之），-1 = 跳过。 */
    static int priority(Class<?> c) {
        if (c == null) {
            return -1;
        }
        try {
            if (c.isPrimitive() || c.isArray() || c.isInterface() || c.isEnum() || c.isAnnotation()) {
                return -1;
            }
            String n = c.getName();
            if (n.startsWith("java.") || n.startsWith("javax.") || n.startsWith("jdk.")
                    || n.startsWith("sun.") || n.startsWith("com.sun.")) {
                return -1;
            }
            if (n.startsWith("cn.autoforged.star_sword_mod_1785589476.sever.")) {
                return -1;
            }
            if (n.startsWith("org.objectweb.asm.") || n.startsWith("org.slf4j.")
                    || n.startsWith("org.apache.logging.") || n.startsWith("com.google.")
                    || n.startsWith("com.mojang.")) {
                return -1;
            }
            if (n.startsWith("net.minecraft.") || n.startsWith("net.minecraftforge.")
                    || n.startsWith("cpw.mods.")) {
                return 1;
            }
            return 0;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static boolean skipRootValue(Object v) {
        return v instanceof Class
                || v instanceof ClassLoader
                || v instanceof Thread
                || v instanceof String
                || v instanceof Module;
    }

    /** 最多 {@code limits.maxDepth} 跳，超出就截断（防御性，正常不会触发）。 */
    private static String cutPath(String p) {
        int count = 0;
        for (int i = 0; i + 4 <= p.length(); i++) {
            if (p.startsWith(" -> ", i)) {
                count++;
                if (count == 7) {
                    return p.substring(0, i) + " ...(more)";
                }
            }
        }
        return p;
    }
}
