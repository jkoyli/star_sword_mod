package cn.autoforged.star_sword_mod_1785589476.sever;

import java.lang.reflect.Field;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 断根模块的纯反射工具箱（<b>纯 JDK</b>：不 import 任何 Minecraft / 模组类型）。
 *
 * <h2>两个实现要点（沿用外部研究工具 harness-agent-sever 的经验）</h2>
 * <ol>
 *   <li><b>静态字段读取优先走 {@code sun.misc.Unsafe}</b>：{@code Field.get(null)} 会触发目标类初始化，
 *       在有上万个已加载类的服务端上逐个初始化是灾难；Unsafe 读<b>不会</b>初始化类。</li>
 *   <li><b>实例字段先 {@code setAccessible}，失败降级 Unsafe</b>：{@code java.base} 里的集合内部字段
 *       （{@code ArrayList.elementData} / {@code size}）默认不 open，会抛
 *       {@code InaccessibleObjectException}，这时用 {@code Unsafe.objectFieldOffset} 绕过。</li>
 * </ol>
 *
 * <p>与 agent 版的区别：<b>不持有 {@code Instrumentation}</b>。类清单由调用方从
 * {@code LoadedClassProvider} 取到后传进来（{@link #findClass(Class[], String)}），
 * 这样本类可以脱离游戏/agent 离线测试。
 */
final class SeverReflect {

    private SeverReflect() {
    }

    private static volatile boolean unsafeTried;
    private static volatile Object unsafe;

    private static Method mStaticFieldBase;
    private static Method mStaticFieldOffset;
    private static Method mObjectFieldOffset;
    private static Method mGetObject;
    private static Method mPutObject;
    private static Method mGetInt;
    private static Method mPutInt;

    private static final Map<String, Field> FIELDS = new ConcurrentHashMap<>();
    private static final Map<Field, Long> OFFSETS = new ConcurrentHashMap<>();
    private static final Set<Field> UNSAFE_ONLY = ConcurrentHashMap.newKeySet();
    private static final Map<Class<?>, Field[]> INSTANCE_FIELDS = new ConcurrentHashMap<>();
    private static final Map<Class<?>, Method[]> DECLARED_METHODS = new ConcurrentHashMap<>();
    private static final Map<String, Class<?>> CLASS_BY_NAME = new ConcurrentHashMap<>();

    // ---------------------------------------------------------------- 初始化

    private static synchronized void initUnsafe() {
        if (unsafeTried) {
            return;
        }
        unsafeTried = true;
        try {
            Class<?> uc = Class.forName("sun.misc.Unsafe");
            Field f = uc.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            unsafe = f.get(null);
            mStaticFieldBase = uc.getMethod("staticFieldBase", Field.class);
            mStaticFieldOffset = uc.getMethod("staticFieldOffset", Field.class);
            mObjectFieldOffset = uc.getMethod("objectFieldOffset", Field.class);
            mGetObject = uc.getMethod("getObject", Object.class, long.class);
            mPutObject = uc.getMethod("putObject", Object.class, long.class, Object.class);
            mGetInt = uc.getMethod("getInt", Object.class, long.class);
            mPutInt = uc.getMethod("putInt", Object.class, long.class, int.class);
        } catch (Throwable t) {
            unsafe = null;
        }
    }

    // ---------------------------------------------------------------- 类查找

    /**
     * 在"已加载类清单"里按全限定名找类。
     *
     * <p>只扫一次并做负缓存：同名类不会被加载两次（JVM 保证），但清单会变（agent attach 之后才有）。
     * 负结果不缓存，避免"第一次扫时类还没加载"导致永久失败。
     */
    static Class<?> findClass(Class<?>[] loadedClasses, String name) {
        if (loadedClasses == null || loadedClasses.length == 0 || name == null) {
            return null;
        }
        Class<?> cached = CLASS_BY_NAME.get(name);
        if (cached != null) {
            return cached;
        }
        for (Class<?> candidate : loadedClasses) {
            if (candidate != null && candidate.getName().equals(name)) {
                CLASS_BY_NAME.put(name, candidate);
                return candidate;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- 字段

    /** 沿继承链按名字找字段（第一个匹配），失败返回 null。 */
    static Field findField(Class<?> c, String... names) {
        if (c == null || names == null || names.length == 0) {
            return null;
        }
        String key = c.getName() + "#" + String.join("|", names);
        Field cached = FIELDS.get(key);
        if (cached != null) {
            return cached;
        }
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            for (String n : names) {
                try {
                    Field f = k.getDeclaredField(n);
                    try {
                        f.setAccessible(true);
                    } catch (Throwable ignored) {
                    }
                    FIELDS.put(key, f);
                    return f;
                } catch (NoSuchFieldException ignored) {
                    // 继续找
                } catch (Throwable ignored) {
                    // 安全异常之类：继续
                }
            }
        }
        return null;
    }

    /** 静态引用字段读取：优先 Unsafe（不触发类初始化），失败退化 {@code Field.get}。 */
    static Object staticValue(Field f) {
        if (f == null || f.getType().isPrimitive()) {
            return null;
        }
        initUnsafe();
        if (unsafe != null) {
            long off = offset(f);
            if (off >= 0) {
                try {
                    Object base = mStaticFieldBase.invoke(unsafe, f);
                    return mGetObject.invoke(unsafe, base, off);
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 静态引用字段写入：Unsafe 可直接写 {@code static final}（普通反射不行）。 */
    static boolean staticWrite(Field f, Object v) {
        if (f == null || f.getType().isPrimitive()) {
            return false;
        }
        initUnsafe();
        if (unsafe != null) {
            long off = offset(f);
            if (off >= 0) {
                try {
                    Object base = mStaticFieldBase.invoke(unsafe, f);
                    mPutObject.invoke(unsafe, base, off, v);
                    return true;
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            f.setAccessible(true);
            f.set(null, v);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static Object instanceValue(Object o, Field f) {
        if (o == null || f == null) {
            return null;
        }
        if (!UNSAFE_ONLY.contains(f)) {
            try {
                f.setAccessible(true);
                return f.get(o);
            } catch (InaccessibleObjectException e) {
                UNSAFE_ONLY.add(f);
            } catch (Throwable t) {
                UNSAFE_ONLY.add(f);
            }
        }
        initUnsafe();
        if (unsafe != null) {
            long off = offset(f);
            if (off >= 0) {
                try {
                    return mGetObject.invoke(unsafe, o, off);
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    static int instanceInt(Object o, Field f) {
        if (o == null || f == null) {
            return -1;
        }
        if (!UNSAFE_ONLY.contains(f)) {
            try {
                f.setAccessible(true);
                return f.getInt(o);
            } catch (InaccessibleObjectException e) {
                UNSAFE_ONLY.add(f);
            } catch (Throwable t) {
                UNSAFE_ONLY.add(f);
            }
        }
        initUnsafe();
        if (unsafe != null) {
            long off = offset(f);
            if (off >= 0) {
                try {
                    return (Integer) mGetInt.invoke(unsafe, o, off);
                } catch (Throwable ignored) {
                }
            }
        }
        return -1;
    }

    static boolean instanceIntWrite(Object o, Field f, int v) {
        if (o == null || f == null) {
            return false;
        }
        if (!UNSAFE_ONLY.contains(f)) {
            try {
                f.setAccessible(true);
                f.setInt(o, v);
                return true;
            } catch (InaccessibleObjectException e) {
                UNSAFE_ONLY.add(f);
            } catch (Throwable t) {
                UNSAFE_ONLY.add(f);
            }
        }
        initUnsafe();
        if (unsafe != null) {
            long off = offset(f);
            if (off >= 0) {
                try {
                    mPutInt.invoke(unsafe, o, off, v);
                    return true;
                } catch (Throwable ignored) {
                }
            }
        }
        return false;
    }

    static boolean instanceWrite(Object o, Field f, Object v) {
        if (o == null || f == null) {
            return false;
        }
        if (!Modifier.isFinal(f.getModifiers())) {
            try {
                f.setAccessible(true);
                f.set(o, v);
                return true;
            } catch (Throwable ignored) {
                // 模块不可开 / 权限问题：降级 Unsafe
            }
        }
        initUnsafe();
        if (unsafe != null) {
            long off = offset(f);
            if (off >= 0) {
                try {
                    mPutObject.invoke(unsafe, o, off, v);
                    return true;
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            f.setAccessible(true);
            f.set(o, v);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static long offset(Field f) {
        Long cached = OFFSETS.get(f);
        if (cached != null) {
            return cached;
        }
        initUnsafe();
        if (unsafe == null) {
            return -1L;
        }
        try {
            long off = Modifier.isStatic(f.getModifiers())
                    ? (Long) mStaticFieldOffset.invoke(unsafe, f)
                    : (Long) mObjectFieldOffset.invoke(unsafe, f);
            OFFSETS.put(f, off);
            return off;
        } catch (Throwable t) {
            return -1L;
        }
    }

    /**
     * 按"全限定名精确匹配优先、简单名精确、唯一非生成类子串、唯一任意子串"找类。
     *
     * <p>用途：{@code severclass} 场景——目标实体可能根本不存在（只有持有类），
     * 操作者通常只记得类名的一部分（例如 {@code MetapotentFlashfurLevel}）。
     *
     * <p><b>为什么不能只做"唯一子串"</b>（2026-12-04 客户端实机踩到）：
     * {@code MetapotentFlashfurLevel} 这个 token 还会命中 4 个 {@code $$Lambda$}、3 个
     * {@code __MetapotentFlashfurLevel_*} 生成桥类，于是候选变成 8 个、旧实现直接放弃（replaced=0）。
     * 现在的优先级：全限定名完全相等 → <b>简单名完全相等</b> → 排除生成类后唯一子串 → 唯一任意子串。
     */
    static Class<?> findClassByToken(Class<?>[] loadedClasses, String token) {
        if (loadedClasses == null || loadedClasses.length == 0 || token == null || token.isBlank()) {
            return null;
        }
        List<String> names = new ArrayList<>(loadedClasses.length);
        for (Class<?> candidate : loadedClasses) {
            if (candidate != null) {
                try {
                    names.add(candidate.getName());
                } catch (Throwable ignored) {
                }
            }
        }
        String chosen = findClassNameByToken(names, token);
        return chosen == null ? null : findClass(loadedClasses, chosen);
    }

    /**
     * {@link #findClassByToken} 的纯字符串实现（不加载类，便于离线自测用真实候选名回归）。
     *
     * @param names 候选类全限定名（可含生成类/lambda）
     * @param token 操作者输入（全限定名或类名子串）
     * @return 选定的类名；0 个或多个候选时不猜，返回 {@code null}
     */
    static String findClassNameByToken(Iterable<String> names, String token) {
        if (names == null || token == null || token.isBlank()) {
            return null;
        }
        String needle = token.trim();
        String simpleMatch = null;
        int simpleCount = 0;
        String normalMatch = null;
        int normalCount = 0;
        String anyMatch = null;
        int anyCount = 0;
        for (String name : names) {
            if (name == null) {
                continue;
            }
            if (name.equals(needle)) {
                // 1) 全限定名精确命中，直接返回（最可信）。
                return name;
            }
            String simple = simpleNameOf(name);
            if (needle.equals(simple)) {
                // 2) 简单名精确命中（排除 __xxx 生成桥类/匿名类）。
                simpleCount++;
                if (simpleCount == 1) {
                    simpleMatch = name;
                }
            }
            if (name.contains(needle)) {
                anyCount++;
                if (anyCount == 1) {
                    anyMatch = name;
                }
                if (!isGeneratedClassName(name, simple)) {
                    normalCount++;
                    if (normalCount == 1) {
                        normalMatch = name;
                    }
                }
            }
        }
        if (simpleCount == 1) {
            return simpleMatch;
        }
        if (simpleCount > 1) {
            return null; // 不同包下的同名类：不猜
        }
        // 3) 排除生成类后唯一子串。
        if (normalCount == 1) {
            return normalMatch;
        }
        if (normalCount > 1) {
            return null;
        }
        // 4) 兼容旧行为：只剩唯一一个候选（哪怕是生成类）时接受。
        return anyCount == 1 ? anyMatch : null;
    }

    /** 取类名的"简单名"：去掉包名与外部类前缀（不加载类）。 */
    private static String simpleNameOf(String name) {
        int dot = name.lastIndexOf('.');
        String tail = dot >= 0 ? name.substring(dot + 1) : name;
        int dollar = tail.lastIndexOf('$');
        return dollar >= 0 ? tail.substring(dollar + 1) : tail;
    }

    /**
     * 是否是 javac/Forge 生成的类（lambda、匿名、事件桥、hidden class）——
     * 这些也可能"名字里包含 token"，但不是持有状态的类，不应作为 {@code rootclass} 候选。
     */
    private static boolean isGeneratedClassName(String name, String simple) {
        if (name.contains("$$Lambda$") || name.contains("$$") || name.contains("/0x")) {
            return true;
        }
        if (simple == null || simple.isEmpty() || simple.startsWith("lambda$")) {
            return true;
        }
        return simple.startsWith("__");
    }

    /** 列出名字里包含 token 的类（最多 limit 条，正常类优先），用于"找不到唯一类"时提示操作者。 */
    static List<String> classNamesContaining(Class<?>[] loadedClasses, String token, int limit) {
        List<String> normal = new ArrayList<>();
        List<String> generated = new ArrayList<>();
        if (loadedClasses == null || token == null || token.isBlank() || limit <= 0) {
            return normal;
        }
        String needle = token.trim();
        for (Class<?> candidate : loadedClasses) {
            if (candidate == null) {
                continue;
            }
            try {
                String name = candidate.getName();
                if (!name.contains(needle)) {
                    continue;
                }
                String simple = simpleNameOf(name);
                if (isGeneratedClassName(name, simple)) {
                    if (generated.size() < limit) {
                        generated.add(name);
                    }
                } else {
                    if (normal.size() < limit) {
                        normal.add(name);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        normal.addAll(generated);
        return normal.size() > limit ? new ArrayList<>(normal.subList(0, limit)) : normal;
    }

    /**
     * 某实例的所有<b>引用型实例字段</b>（含继承链），缓存。
     * 跳过静态字段（静态字段在 {@link SeverScan} 的根枚举里统一处理）与原始类型字段。
     */
    static Field[] instanceFields(Class<?> c) {
        if (c == null) {
            return new Field[0];
        }
        Field[] cached = INSTANCE_FIELDS.get(c);
        if (cached != null) {
            return cached;
        }
        List<Field> out = new ArrayList<>();
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            Field[] fs;
            try {
                fs = k.getDeclaredFields();
            } catch (Throwable t) {
                break;
            }
            for (Field f : fs) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                Class<?> ft;
                try {
                    ft = f.getType();
                } catch (Throwable t) {
                    // 字段类型是 dist-invalid 的客户端类等：跳过这个字段，不影响整个类。
                    continue;
                }
                if (ft.isPrimitive()) {
                    continue;
                }
                out.add(f);
            }
        }
        Field[] arr = out.toArray(new Field[0]);
        INSTANCE_FIELDS.put(c, arr);
        return arr;
    }

    // ---------------------------------------------------------------- 方法

    /**
     * 找 {@code Entity} 上"真正执行移除"的那个方法：
     * <b>{@code void}({@code RemovalReason}) + {@code final}</b>（1.20.1 生产 SRG 是
     * {@code m_142467_}，开发映射是 {@code remove(RemovalReason)}）。
     *
     * <h2>为什么这样找是通用的</h2>
     * <ul>
     *   <li>参数类型用<b>精确类匹配</b>（{@code reasonType}），不按名字/包名猜——SRG 与 mojmap
     *       的方法名不同，但参数类（{@code Entity$RemovalReason}）是同一个；</li>
     *   <li>只认 <b>final</b>：可覆写的那个（1.20.1 的 {@code remove}/{@code m_142687_}）
     *       可能被子类掏空成空方法（Flashfur 代理就是），final 的 {@code setRemoved} 不能被覆写；</li>
     *   <li>跳过 static/bridge/synthetic，避免泛型桥方法误命中；</li>
     *   <li>同一签名在 JVM 里唯一，所以最多只有一个候选；找不到就返回 {@code null}，
     *       调用方回退到"手工摘 L1/L2/L3"而不是盲猜。</li>
     * </ul>
     *
     * <p>纯 JDK：参数是 {@code Class} 对象，可离线用夹具类测试。
     */
    static Method findFinalRemovalMethod(Class<?> base, Class<?> reasonType) {
        if (base == null || reasonType == null) {
            return null;
        }
        for (Class<?> k = base; k != null && k != Object.class; k = k.getSuperclass()) {
            for (Method m : declaredMethods(k)) {
                if (Modifier.isStatic(m.getModifiers()) || m.isBridge() || m.isSynthetic()) {
                    continue;
                }
                if (m.getReturnType() != void.class || m.getParameterCount() != 1) {
                    continue;
                }
                if (m.getParameterTypes()[0] != reasonType) {
                    continue;
                }
                if (!Modifier.isFinal(m.getModifiers())) {
                    continue;
                }
                try {
                    m.setAccessible(true);
                } catch (Throwable ignored) {
                }
                return m;
            }
        }
        // 兜底：某些环境（Forge 客户端 coremod / mixin / 本模组 agent 变换）可能把 final 标记改掉。
        // 此时按 1.20.1 的已知方法名找：真正执行移除链的是 final 的 setRemoved
        // （生产 SRG = m_142467_，开发映射 = setRemoved）；remove（SRG m_142687_）是
        // 可被覆写的壳，Flashfur 代理就把它掏空成空方法，不能优先选。
        return findRemovalMethodByName(base, reasonType);
    }

    /** 按已知的"真正执行移除链"的方法名解析（final 标记缺失时的兜底）。 */
    static Method findRemovalMethodByName(Class<?> base, Class<?> reasonType) {
        if (base == null || reasonType == null) {
            return null;
        }
        String[] preferred = {"m_142467_", "setRemoved", "m_142687_", "remove"};
        for (Class<?> k = base; k != null && k != Object.class; k = k.getSuperclass()) {
            Method[] methods = declaredMethods(k);
            for (String name : preferred) {
                for (Method m : methods) {
                    if (!name.equals(m.getName())) {
                        continue;
                    }
                    if (Modifier.isStatic(m.getModifiers()) || m.isBridge() || m.isSynthetic()) {
                        continue;
                    }
                    if (m.getReturnType() != void.class || m.getParameterCount() != 1) {
                        continue;
                    }
                    if (m.getParameterTypes()[0] != reasonType) {
                        continue;
                    }
                    try {
                        m.setAccessible(true);
                    } catch (Throwable ignored) {
                    }
                    return m;
                }
            }
        }
        return null;
    }

    /** 诊断用：列出 Entity 上所有 {@code void}(RemovalReason) 候选方法（含 final 标记）。 */
    static String describeRemovalCandidates(Class<?> base, Class<?> reasonType) {
        if (base == null || reasonType == null) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (Class<?> k = base; k != null && k != Object.class; k = k.getSuperclass()) {
            for (Method m : declaredMethods(k)) {
                if (Modifier.isStatic(m.getModifiers()) || m.isBridge() || m.isSynthetic()) {
                    continue;
                }
                if (m.getReturnType() != void.class || m.getParameterCount() != 1) {
                    continue;
                }
                if (m.getParameterTypes()[0] != reasonType) {
                    continue;
                }
                if (sb.length() > 1) {
                    sb.append(", ");
                }
                sb.append(k.getSimpleName()).append('#').append(m.getName())
                        .append("(final=").append(Modifier.isFinal(m.getModifiers()))
                        .append(",private=").append(Modifier.isPrivate(m.getModifiers()))
                        .append(")");
            }
        }
        return sb.append(']').toString();
    }

    static Method[] declaredMethods(Class<?> c) {
        if (c == null) {
            return new Method[0];
        }
        Method[] cached = DECLARED_METHODS.get(c);
        if (cached != null) {
            return cached;
        }
        Method[] arr;
        try {
            arr = c.getDeclaredMethods();
        } catch (Throwable t) {
            arr = new Method[0];
        }
        DECLARED_METHODS.put(c, arr);
        return arr;
    }

    /** 无参且返回值恰好是 ret 的方法（跨映射找 getUUID 之类，不写死方法名）。 */
    static Method methodNoArgReturning(Class<?> c, Class<?> ret) {
        if (c == null) {
            return null;
        }
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            for (Method m : declaredMethods(k)) {
                if (m.getParameterCount() == 0 && m.getReturnType() == ret) {
                    try {
                        m.setAccessible(true);
                    } catch (Throwable ignored) {
                    }
                    return m;
                }
            }
        }
        return null;
    }

    static Object invoke(Object target, Method m, Object... args) {
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(target, args);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 取对象的 UUID（无参返回 {@code java.util.UUID} 的方法），取不到返回 null。 */
    static UUID uuidOf(Object o) {
        if (o == null) {
            return null;
        }
        Object v = invoke(o, methodNoArgReturning(o.getClass(), UUID.class));
        return v instanceof UUID uuid ? uuid : null;
    }

    /** 按字段类型名后缀找字段（跨 SRG 名字，例如 {@code EntityTickList}）。 */
    static Field findFieldByTypeSuffix(Class<?> c, String suffix) {
        if (c == null || suffix == null) {
            return null;
        }
        String key = c.getName() + "#type:" + suffix;
        Field cached = FIELDS.get(key);
        if (cached != null) {
            return cached;
        }
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            Field[] fs;
            try {
                fs = k.getDeclaredFields();
            } catch (Throwable t) {
                return null;
            }
            for (Field f : fs) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                String tn;
                try {
                    tn = f.getType().getName();
                } catch (Throwable t) {
                    continue;
                }
                if (tn.endsWith(suffix)) {
                    try {
                        f.setAccessible(true);
                    } catch (Throwable ignored) {
                    }
                    FIELDS.put(key, f);
                    return f;
                }
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- 描述

    static String describe(Object o) {
        if (o == null) {
            return "null";
        }
        String n;
        try {
            n = o.getClass().getName();
        } catch (Throwable t) {
            return "?";
        }
        if (o instanceof String s) {
            String v = s.length() > 40 ? s.substring(0, 40) + "..." : s;
            return "String(\"" + v + "\")";
        }
        if (o instanceof Number || o instanceof Boolean || o instanceof Character) {
            return n + "(" + o + ")";
        }
        if (o instanceof UUID u) {
            return n + "(" + u + ")";
        }
        return n + "@" + Integer.toHexString(System.identityHashCode(o));
    }
}
