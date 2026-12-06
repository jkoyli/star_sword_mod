package cn.autoforged.star_sword_mod_1785589476.discovery;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * P2 静态根扩散：在<b>模组类的静态字段</b>里找"隐藏状态容器"，再交给
 * {@link ObjectGraphWalker} 展开成 {@link ValueHandle} 列表。
 *
 * <h2>要解决的现实问题</h2>
 * <p>有些实体的真实血量不在实体对象上，也不在任何能从实体走到的实例字段里，而是一个普通对象
 * 的字段，那个普通对象又塞在模组的静态容器里，例如：
 * <pre>
 *   static Map&lt;Level, Handler&gt; HANDLERS;      // 模组静态字段
 *   Handler.list : List&lt;Controller&gt;            // 容器
 *   Controller.soulDamage : float                // 真正的"被打到 1 就死"的字段
 * </pre>
 * 现有 {@code HealthFieldResolver} 只走实例字段、且主动跳过 Map/Collection/静态字段，永远到不了这里。
 * 本类负责把"静态字段这一层"展开出来。
 *
 * <h2>扫描流程</h2>
 * <ol>
 *   <li><b>拿类清单</b>：{@link LoadedClassProvider#loadedClasses()}（可能降级为空数组）；</li>
 *   <li><b>筛候选类</b>：只保留<b>模组包</b>（{@value #MOD_PACKAGE_PREFIX}）下的类，且<b>声明了至少一个
 *       "可能承载状态"的 static 字段</b>（非 primitive/数组/String/Class/Enum）。这一步是纯元数据预筛，
 *       不读静态值、不触发类初始化，成本很低；</li>
 *   <li><b>读静态字段</b>：值类型是 {@code Map}/{@code Collection} 就展开元素（每容器上限
 *       {@link DiscoveryOptions#maxElements()}）；值类型是普通对象就直接以它为根跑
 *       {@link ObjectGraphWalker#walk(Object, String)}；</li>
 *   <li><b>去重</b>：同一 {@code owner 对象 + Field} 只保留一次（不同静态根可能指向同一对象）；</li>
 *   <li><b>缓存</b>：见下。</li>
 * </ol>
 *
 * <h2>为什么"只扫模组包"</h2>
 * <p>原版/第三方类也有大量静态状态（注册表、缓存、日志器），但它们不是"被模组藏起来的真实血量"，
 * 扫它们只会制造噪声与开销。这里用与 {@link ObjectGraphWalker#isNoRecurseType(Class)} 完全相同的
 * 前缀口径排除 JDK/原版/第三方基础设施，再额外要求类名落在模组包下。
 *
 * <h2>缓存键与失效策略</h2>
 * <ul>
 *   <li>键 = {@code 已加载类清单的指纹}（类名 hash 的滚动值 + 数组长度）。类清单变化（新类加载）→
 *       指纹变化 → 自动重算；</li>
 *   <li>TTL = {@value #CACHE_TTL_NANOS} 纳秒（约 40 tick）。静态容器的<b>内容</b>可能在运行期变化
 *       （Map 条目被替换/清空），而 {@link ValueHandle} 绑定的是当时读到的 owner 对象，所以不能永久缓存；</li>
 *   <li>命中还要求<b>全部句柄 {@link ValueHandle#isStillValid()}</b>；任一失效则整批重算；</li>
 *   <li>{@link #invalidateCache()} 供"明确知道静态状态已变"的调用方强制刷新。</li>
 * </ul>
 *
 * <h2>硬约束</h2>
 * <p><b>纯只读</b>：不写任何字段（不调用 {@link ValueHandle#write(float)}）；全程 try/catch，
 * 任何异常只记日志；类/句柄数量都有硬上限。读取静态字段会触发 JVM 对声明类的初始化（这是
 * 反射读静态值不可避免的副作用），因此候选范围必须收紧到模组包，见上。
 */
public final class StaticRootWalker {

    /** 只扫这个包前缀下的类（本项目=模组包）；其它包一律视为非模组状态。 */
    public static final String MOD_PACKAGE_PREFIX = "cn.autoforged.star_sword_mod_1785589476.";

    /** 路径分隔符，与 {@link ObjectGraphWalker} 保持一致。 */
    private static final String ARROW = " → ";

    /** 单次扫描的候选类数量硬上限：防止 provider 返回超大类清单时把服务端扫穿。 */
    private static final int MAX_SCAN_CLASSES = 4096;

    /** 结果缓存 TTL：约 40 tick（2 秒）。 */
    private static final long CACHE_TTL_NANOS = 2_000_000_000L;

    /** 静态根结果缓存（只保留最新一份：静态状态是全局的，没必要多份）。 */
    private static volatile CacheEntry CACHE;

    private StaticRootWalker() {
    }

    // ===================== 公共入口 =====================

    /**
     * 从运行期类清单出发扫描静态根（受 {@link DiscoveryOptions#staticRootsEnabled()} 总开关约束）。
     *
     * @return 静态根扩散出的句柄列表；开关关闭 / 没有类枚举能力 / 无结果时返回 {@link List#of()}
     */
    public static List<ValueHandle> walk() {
        return walk((Class<?>) null);
    }

    /**
     * 以"某个实体类所属的 mod 包"为扫描范围做静态根扫描。
     *
     * <p>这是把静态根从"只扫我们自己"扩展到"扫目标实体所属模组"的关键入口：
     * 例如目标是 {@code com.foo.bar.entity.XxxProxyEntity}，就扫 {@code com.foo.bar}。
     * 只按类名前缀筛，仍然不递归进入原版/JDK 对象，副作用与原来同量级。
     *
     * @param scope 目标实体类（{@code null} 时只扫本模组包 + 显式白名单）
     */
    public static List<ValueHandle> walk(Class<?> scope) {
        if (!DiscoveryOptions.staticRootsEnabled()) {
            return List.of();
        }
        return walk(scope, LoadedClassProvider.loadedClasses());
    }

    /**
     * 给定一份类清单做静态根扫描（<b>不</b>检查开关：调用方若要走开关请用 {@link #walk(Class)}）。
     *
     * @param scope         目标实体类，用于推导扫描包（可为 {@code null}）
     * @param loadedClasses 已加载类清单；{@code null} 或空数组时返回空列表
     * @return 去重后的句柄列表
     */
    public static List<ValueHandle> walk(Class<?> scope, Class<?>[] loadedClasses) {
        if (loadedClasses == null || loadedClasses.length == 0) {
            logThrottled("StaticRootWalker.noClasses",
                    "静态根扫描被跳过：没有已加载类清单（运行期类枚举能力不可用）");
            return List.of();
        }
        List<String> prefixes = scanPrefixes(scope);
        long fingerprint = fingerprint(loadedClasses) * 31L + prefixes.hashCode();
        long now = System.nanoTime();
        CacheEntry cached = CACHE;
        if (cached != null
                && cached.fingerprint() == fingerprint
                && now - cached.expiresAt() < 0
                && allHandlesValid(cached.handles())) {
            return cached.handles();
        }
        List<ValueHandle> fresh = scan(loadedClasses, prefixes);
        CACHE = new CacheEntry(fingerprint, now + CACHE_TTL_NANOS, fresh);
        return fresh;
    }

    /**
     * 计算这次要扫哪些包前缀。
     *
     * <p>组成：① 本模组包（永远在）；② {@code scope} 类所属的包——但必须先通过
     * {@link #isTrustedScope(Class)}；③ {@link DiscoveryOptions#scanPackages()} 显式白名单。
     *
     * <p><b>为什么不直接扫所有已加载类</b>：读静态字段会触发类初始化，且第三方类里的静态容器
     * 可能是整个世界的数据结构。按"目标实体所属 mod 的包"收敛，既通用又把范围压到和该 mod 的
     * 类加载规模同级。
     */
    public static List<String> scanPrefixes(Class<?> scope) {
        Set<String> prefixes = new LinkedHashSet<>();
        prefixes.add(MOD_PACKAGE_PREFIX);
        if (scope != null && DiscoveryOptions.followEntityPackage() && isTrustedScope(scope)) {
            String pkg = scope.getPackageName();
            if (pkg != null && !pkg.isEmpty()) {
                prefixes.add(pkg + ".");
            }
        }
        for (String raw : DiscoveryOptions.scanPackages()) {
            String cleaned = raw.trim();
            if (cleaned.isEmpty()) {
                continue;
            }
            prefixes.add(cleaned.endsWith(".") ? cleaned : cleaned + ".");
        }
        return List.copyOf(prefixes);
    }

    /**
     * 该类所属的包是否"可信到可以扫它的静态字段"。
     *
     * <p>判据（都只是元数据，不读值、不初始化）：
     * <ol>
     *   <li>不在 JDK / 原版 / 常见基础设施前缀内；</li>
     *   <li>由非 bootstrap 类加载器加载（{@code getClassLoader() != null}）——bootstrap 类只能是平台类。</li>
     * </ol>
     */
    public static boolean isTrustedScope(Class<?> scope) {
        if (scope == null) {
            return false;
        }
        String name;
        try {
            name = scope.getName();
        } catch (Throwable t) {
            return false;
        }
        if (name == null || name.isEmpty()) {
            return false;
        }
        if (ObjectGraphWalker.isNoRecurseType(scope)) {
            return false;
        }
        for (String blocked : UNTRUSTED_PREFIXES) {
            if (name.startsWith(blocked)) {
                return false;
            }
        }
        try {
            return scope.getClassLoader() != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 明确不当作"可扫描 mod 包"的前缀（即使 scope 传进来也拒）。 */
    private static final String[] UNTRUSTED_PREFIXES = {
            "java.", "javax.", "jdk.", "sun.", "com.sun.",
            "net.minecraft.", "net.minecraftforge.", "cpw.mods.",
            "com.mojang.", "io.netty.", "it.unimi.", "org.apache.",
            "org.lwjgl.", "org.joml.", "com.google.", "org.slf4j.",
            "org.objectweb.asm.", "org.spongepowered."
    };

    /** 当前是否具备"能枚举已加载类"的能力（静态根扫描的前提）。 */
    public static boolean available() {
        return LoadedClassProvider.available();
    }

    /** 强制清空结果缓存：调用方明确知道静态容器内容已变化时使用。 */
    public static void invalidateCache() {
        CACHE = null;
    }

    // ===================== 扫描实现 =====================

    /** 核心扫描：筛类 → 读静态字段 → 展开 → 去重/截断。 */
    private static List<ValueHandle> scan(Class<?>[] loadedClasses, List<String> prefixes) {
        final int maxElements = DiscoveryOptions.maxElements();
        final int maxHandles = Math.max(64, maxElements * 8);
        List<ValueHandle> raw = new ArrayList<>();
        List<Class<?>> candidates = filterCandidates(loadedClasses, prefixes);
        int scanned = 0;
        boolean classCapHit = false;
        for (Class<?> type : candidates) {
            if (raw.size() >= maxHandles) {
                break;
            }
            if (scanned >= MAX_SCAN_CLASSES) {
                classCapHit = true;
                break;
            }
            scanned++;
            try {
                scanClass(type, raw, maxElements, maxHandles);
            } catch (Throwable t) {
                // 单个类坏掉（字段类型缺失、类初始化失败…）只跳过它。
                logThrottled("StaticRootWalker.class." + type.getName(),
                        "静态根扫描跳过异常类 | 类=" + type.getName() + " 异常=" + t);
            }
        }
        List<ValueHandle> deduped = dedupe(raw);
        if (deduped.size() > maxHandles) {
            deduped = List.copyOf(deduped.subList(0, maxHandles));
        }
        if (classCapHit) {
            logThrottled("StaticRootWalker.classCap",
                    "静态根扫描候选类数触发硬上限，结果被截断 | 候选=" + candidates.size()
                            + " 已扫=" + scanned + " 上限=" + MAX_SCAN_CLASSES);
        }
        logThrottled("StaticRootWalker.summary",
                "静态根扩散完成 | 已加载类=" + loadedClasses.length + " 候选类=" + candidates.size()
                        + " 已扫=" + scanned + " 句柄=" + deduped.size() + "（已去重）");
        return deduped;
    }

    /**
     * 筛候选类：模组包 + 非匿名/局部类 + 声明了至少一个"可能承载状态"的 static 字段。
     *
     * <p>同名类只保留第一个（同一个类名可能被不同类加载器各加载一份）。
     */
    private static List<Class<?>> filterCandidates(Class<?>[] loadedClasses, List<String> prefixes) {
        List<Class<?>> candidates = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Class<?> type : loadedClasses) {
            if (type == null) {
                continue;
            }
            try {
                if (!isCandidateClass(type, prefixes)) {
                    continue;
                }
                String name = type.getName();
                if (!seen.add(name)) {
                    continue;
                }
                candidates.add(type);
            } catch (Throwable ignored) {
                // 单个类元数据异常（NoClassDefFoundError 等）只跳过它。
            }
        }
        return candidates;
    }

    /** 单个类是否是静态根扫描候选（包前缀命中任意一个即可）。 */
    private static boolean isCandidateClass(Class<?> type, List<String> prefixes) {
        String name;
        try {
            name = type.getName();
        } catch (Throwable t) {
            return false;
        }
        if (name == null || name.isEmpty() || !matchesAnyPrefix(name, prefixes)) {
            return false;
        }
        // 跳过 lambda / 匿名类 / 局部类：它们的静态字段要么不存在，要么没有稳定语义。
        if (name.indexOf("$$") >= 0) {
            return false;
        }
        int lastDollar = name.lastIndexOf('$');
        if (lastDollar >= 0) {
            String after = name.substring(lastDollar + 1);
            if (after.isEmpty() || Character.isDigit(after.charAt(0))) {
                return false;
            }
        }
        if (ObjectGraphWalker.isNoRecurseType(type)) {
            return false;
        }
        return declaresStaticCandidateField(type);
    }

    /** 类名是否命中任意一个包前缀。 */
    private static boolean matchesAnyPrefix(String name, List<String> prefixes) {
        for (String prefix : prefixes) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 该类是否声明了至少一个"可能承载状态"的 static 字段。
     *
     * <p>纯元数据判断（{@code getDeclaredFields()}），不读值、不触发类初始化：
     * 排除 primitive/数组/String/Class/Enum——这些静态字段只可能是常量或标识，展开没有意义。
     */
    private static boolean declaresStaticCandidateField(Class<?> type) {
        Field[] fields;
        try {
            fields = type.getDeclaredFields();
        } catch (Throwable t) {
            return false;
        }
        for (Field field : fields) {
            try {
                if (!Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                Class<?> fieldType = field.getType();
                if (fieldType.isPrimitive() || fieldType.isArray()) {
                    continue;
                }
                if (fieldType == String.class || fieldType == Class.class || fieldType.isEnum()) {
                    continue;
                }
                return true;
            } catch (Throwable ignored) {
                // 单个字段异常忽略。
            }
        }
        return false;
    }

    /** 扫描一个候选类的全部 static 字段，把值展开进 {@code out}。 */
    private static void scanClass(Class<?> type, List<ValueHandle> out, int maxElements, int maxHandles) {
        Field[] fields;
        try {
            fields = type.getDeclaredFields();
        } catch (Throwable t) {
            return;
        }
        for (Field field : fields) {
            if (out.size() >= maxHandles) {
                return;
            }
            try {
                if (!Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                Class<?> declaredType = field.getType();
                if (declaredType.isPrimitive() || declaredType.isArray()) {
                    continue;
                }
                if (declaredType == String.class || declaredType == Class.class || declaredType.isEnum()) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                } catch (Throwable ignored) {
                    // 访问不到时下面的 get 会失败，直接按无值处理。
                }
                Object value;
                try {
                    value = field.get(null);
                } catch (Throwable t) {
                    // 类初始化失败 / 模块访问限制：这个静态字段读不到，跳过。
                    continue;
                }
                if (value == null) {
                    continue;
                }
                String rootPath = typeName(type) + "." + field.getName();
                if (value instanceof Map<?, ?> map) {
                    expandContainerRoot(map, rootPath, out, maxElements, maxHandles, true);
                } else if (value instanceof Collection<?> collection) {
                    expandContainerRoot(collection, rootPath, out, maxElements, maxHandles, false);
                } else {
                    walkSingleRoot(value, rootPath, out, maxHandles);
                }
            } catch (Throwable t) {
                logThrottled("StaticRootWalker.field." + type.getName(),
                        "静态根扫描字段异常，已跳过 | 类=" + type.getName() + " 字段=" + field.getName()
                                + " 异常=" + t);
            }
        }
    }

    /**
     * 展开一个静态容器（Map 或 Collection）的顶层元素。
     *
     * <p>元素上限 {@link DiscoveryOptions#maxElements()}；Map 只展开<b>值</b>，理由与
     * {@link ObjectGraphWalker} 一致（{@code Map<Level, Handler>} 的键是原版世界对象，展开只添噪声）。
     */
    private static void expandContainerRoot(Object container, String rootPath, List<ValueHandle> out,
                                            int maxElements, int maxHandles, boolean isMap) {
        int index = 0;
        try {
            if (isMap) {
                Map<?, ?> map = (Map<?, ?>) container;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (index >= maxElements || out.size() >= maxHandles) {
                        if (index >= maxElements) {
                            logThrottled("StaticRootWalker.mapCap",
                                    "静态根 Map 条目超过上限，已截断 | 根=" + rootPath
                                            + " 上限=" + maxElements);
                        }
                        break;
                    }
                    walkElement(entry.getValue(), rootPath + ARROW + "Map 值["
                            + safeLabel(entry.getKey()) + "]", out, maxHandles);
                    index++;
                }
            } else {
                Collection<?> collection = (Collection<?>) container;
                for (Object element : collection) {
                    if (index >= maxElements || out.size() >= maxHandles) {
                        if (index >= maxElements) {
                            logThrottled("StaticRootWalker.collectionCap",
                                    "静态根集合元素超过上限，已截断 | 根=" + rootPath
                                            + " 上限=" + maxElements);
                        }
                        break;
                    }
                    walkElement(element, rootPath + ARROW + "Collection 项[" + index + "]", out, maxHandles);
                    index++;
                }
            }
        } catch (Throwable t) {
            logThrottled("StaticRootWalker.container." + rootPath,
                    "静态根容器遍历异常，已截断 | 根=" + rootPath + " 异常=" + t);
        }
    }

    /**
     * 把"静态容器里的一个元素"当作根展开。
     *
     * <p>只接受两类元素：<b>嵌套容器</b>（交给 walker 继续展开）与<b>普通应用类型（模组类）</b>。
     * 原版/JDK 普通对象不作为根：从它们当根扩散会撕开整片原版对象图，而它们本身也不是
     * "模组藏起来的血量"。
     */
    private static void walkElement(Object value, String path, List<ValueHandle> out, int maxHandles) {
        if (value == null || out.size() >= maxHandles) {
            return;
        }
        Class<?> type = value.getClass();
        if (type.isArray()) {
            return;
        }
        boolean nestedContainer = value instanceof Collection<?> || value instanceof Map<?, ?>;
        if (!nestedContainer && ObjectGraphWalker.isNoRecurseType(type)) {
            return;
        }
        if (!nestedContainer && (type == String.class || type == Class.class || type.isEnum())) {
            return;
        }
        List<ValueHandle> walked = ObjectGraphWalker.walk(value, path);
        appendCapped(out, walked, maxHandles);
    }

    /** 静态字段直接持有一个普通对象时，以它为根展开。 */
    private static void walkSingleRoot(Object value, String rootPath, List<ValueHandle> out, int maxHandles) {
        if (value == null || out.size() >= maxHandles) {
            return;
        }
        Class<?> type = value.getClass();
        if (type.isArray() || type == String.class || type == Class.class || type.isEnum()) {
            return;
        }
        // 静态字段直接指向原版/JDK 对象：不是模组状态，且当根扩散会撕开原版对象图。
        if (ObjectGraphWalker.isNoRecurseType(type)) {
            return;
        }
        List<ValueHandle> walked = ObjectGraphWalker.walk(value, rootPath);
        appendCapped(out, walked, maxHandles);
    }

    // ===================== 去重 / 截断 / 校验 =====================

    /**
     * 去重：同一 {@code owner 对象身份 + Field} 只保留一次。
     *
     * <p>owner 用 {@link IdentityHashMap} 按身份比较；Field 用 {@code equals}（JDK 的
     * {@code Class#getDeclaredFields()} 每次可能返回新的 Field 副本，必须按"声明类+名字+类型"语义比较，
     * 不能按引用比较）。
     */
    private static List<ValueHandle> dedupe(List<ValueHandle> handles) {
        if (handles.isEmpty()) {
            return List.of();
        }
        Map<Object, Set<Field>> seen = new IdentityHashMap<>();
        List<ValueHandle> result = new ArrayList<>(handles.size());
        for (ValueHandle handle : handles) {
            if (handle == null || handle.owner() == null || handle.field() == null) {
                continue;
            }
            Set<Field> fields = seen.computeIfAbsent(handle.owner(), ignored -> new HashSet<>());
            if (fields.add(handle.field())) {
                result.add(handle);
            }
        }
        return List.copyOf(result);
    }

    /** 把一段遍历结果追加进汇总列表，遵守总量上限。 */
    private static void appendCapped(List<ValueHandle> out, List<ValueHandle> walked, int maxHandles) {
        if (walked == null || walked.isEmpty()) {
            return;
        }
        for (ValueHandle handle : walked) {
            if (out.size() >= maxHandles) {
                return;
            }
            if (handle != null) {
                out.add(handle);
            }
        }
    }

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

    /** 类清单指纹：类名 hash 的滚动值 + 数组长度。类集合变化时缓存自动失效。 */
    private static long fingerprint(Class<?>[] loadedClasses) {
        // 类枚举结果本身有快照缓存（AgentInstrumentation 约 1.5s 才重新枚举一次），
        // 所以"同一个数组实例"在绝大多数调用里都是同一份清单：直接命中上次指纹，
        // 避免每次攻击都遍历一两万个类名。
        if (loadedClasses == lastFingerprintArray) {
            return lastFingerprint;
        }
        long hash = 1125899906842597L;
        try {
            for (Class<?> type : loadedClasses) {
                if (type == null) {
                    continue;
                }
                hash = hash * 31 + type.getName().hashCode();
            }
        } catch (Throwable ignored) {
            // 极端情况下类元数据不可读：仍用已累计的部分，最多导致缓存命中率下降。
        }
        hash = hash * 31 + loadedClasses.length;
        lastFingerprintArray = loadedClasses;
        lastFingerprint = hash;
        return hash;
    }

    /** 最近一次算过指纹的类清单数组（只用于同一实例的快路径）。 */
    private static volatile Class<?>[] lastFingerprintArray;
    private static volatile long lastFingerprint;

    // ===================== 标签 / 日志 =====================

    /** 类名：优先简单名，匿名/局部类退回全名。 */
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

    /** Map 键的安全短标签：不对任意对象调 toString（可能慢/有副作用/抛异常）。 */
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

    /** 统一的限频日志入口（每 40 tick 最多一行）。 */
    private static void logThrottled(String key, String message) {
        ModLog.logThrottled(key, ModLog.TICK_INTERVAL, ModLog.PARSE, message);
    }

    /** 缓存条目：类清单指纹 + 过期时间 + 句柄列表。 */
    private record CacheEntry(long fingerprint, long expiresAt, List<ValueHandle> handles) {
    }
}
