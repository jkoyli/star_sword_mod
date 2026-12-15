package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import net.minecraftforge.eventbus.ASMEventHandler;
import net.minecraftforge.eventbus.ListenerList;
import net.minecraftforge.eventbus.api.Event;
import net.minecraftforge.eventbus.api.IEventListener;

import java.lang.reflect.Field;
import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 3-1：EventGate 的运行时挂点（替换不可达的 ASMEventHandler Mixin）。
 *
 * <p>实测证据：Forge/ModLauncher 在 Mixin 配置注册之前就加载了 eventbus
 * （启动日志：{@code FML found EventBus version} 早于
 * {@code Registering mixin config}），ASMEventHandler 属于启动层
 * {@code ModuleClassLoader}，不经过 Mixin 的 {@code TransformingClassLoader}，
 * 因此 {@code @Mixin(ASMEventHandler.class)} 永远得到
 * {@code MissingHandler: starSword$eventGate}。这里不再修改类字节，
 * 而是在模组加载完成后对已注册的 {@code ASMEventHandler} 反射包装其
 * {@code handler} 字段：事件分发到 {@code ASMEventHandler.invoke} 时，
 * 先经本包装调用 {@link EventGate#shouldSkip(String, String, String)}，
 * 再决定是否调用原 handler。
 *
 * <p>优点：不改监听器列表，不破坏 {@code EventBus.unregister} 的对象身份；
 * 已注册与后续注册的监听器都通过同一 {@link ListenerList#allLists}（反射读取）
 * 周期扫描覆盖。任何反射/判定失败都 fail-open。
 */
public final class EventGateBridge {

    private static final AtomicInteger WRAPPED = new AtomicInteger();
    private static final AtomicInteger SCANS = new AtomicInteger();
    private static final ConcurrentHashMap<String, Boolean> SEEN_LISTS = new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicBoolean INSTALLED =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static final long SCAN_INTERVAL_MS = 2_000L;

    private EventGateBridge() {
    }

    /** 幂等安装：模组加载完成后调用；启动周期扫描守护线程覆盖后注册的监听器。 */
    public static void install() {
        if (!INSTALLED.compareAndSet(false, true)) {
            return;
        }
        int wrapped = scanOnce();
        String errorPart = lastError == null || lastError.isBlank() ? "" : " error=" + lastError;
        String hookLine = "eventgate.hook kind=reflection-asmeventhandler-handler"
                + " eventClasses=" + SEEN_LISTS.size() + " wrapped=" + wrapped
                + " listeners=" + TOTAL_LISTENERS.get()
                + " reason=mixin-target-not-transformable" + errorPart;
        ModLog.log(ModLog.AGENT, hookLine);
        // 发布版 ModLog 默认静默；GuardSupport sink 在 StarSwordMod 中接到 policy 日志文件，
        // 保证该挂点状态在正式环境也可验证。
        GuardSupport.emit("eventgate.hook", "kind=reflection-asmeventhandler-handler"
                + " eventClasses=" + SEEN_LISTS.size() + " wrapped=" + wrapped
                + " listeners=" + TOTAL_LISTENERS.get()
                + " reason=mixin-target-not-transformable" + errorPart);
        EventGate.setLogSink(line -> GuardSupport.emit("eventgate", line));
        Thread thread = new Thread(() -> {
            long lastStatsAt = 0L;
            long lastSeen = -1L;
            while (true) {
                try {
                    Thread.sleep(SCAN_INTERVAL_MS);
                    scanOnce();
                    long now = System.currentTimeMillis();
                    long seen = EventGate.seenCount();
                    if (seen > 0L && seen != lastSeen && now - lastStatsAt >= 5_000L) {
                        lastSeen = seen;
                        lastStatsAt = now;
                        GuardSupport.emit("eventgate.stats", "seen=" + seen
                                + " skipped=" + EventGate.skippedCount()
                                + " exempt=" + EventGate.exemptCount()
                                + " registration=" + EventGate.registrationCount()
                                + " unknown=" + EventGate.unknownCount());
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Throwable ignored) {
                    // fail-open: a scan failure must never hurt the game
                }
            }
        }, "star-sword-eventgate-scan");
        thread.setDaemon(true);
        thread.start();
    }

    private static volatile String lastError = "";

    private static int scanOnce() {
        int wrapped = 0;
        try {
            if (!UnsafeAccess.AVAILABLE) {
                lastError = "unsafe-unavailable";
                return 0;
            }
            Field allField = ListenerList.class.getDeclaredField("allLists");
            Object raw = UnsafeAccess.getStatic(allField);
            if (!(raw instanceof List<?> allLists)) {
                lastError = "allLists-missing";
                return 0;
            }
            for (Object listObject : new java.util.ArrayList<>(allLists)) {
                if (!(listObject instanceof ListenerList listenerList)) {
                    continue;
                }
                wrapped += scanListenerList(listenerList);
            }
            SCANS.incrementAndGet();
        } catch (Throwable t) {
            lastError = t.getClass().getSimpleName();
            // fail-open; the log is rate-limited by install() only
        }
        return wrapped;
    }

    private static int scanListenerList(ListenerList listenerList) {
        int wrapped = 0;
        try {
            Field listsField = ListenerList.class.getDeclaredField("lists");
            Object rawLists = UnsafeAccess.getObject(listenerList, listsField);
            if (!(rawLists instanceof Object[] lists)) {
                return 0;
            }
            SEEN_LISTS.putIfAbsent(String.valueOf(System.identityHashCode(listenerList)), Boolean.TRUE);
            for (Object inst : lists) {
                if (inst == null) {
                    continue;
                }
                wrapped += scanInstance(inst);
            }
        } catch (Throwable t) {
            lastError = "scanInstance:" + t.getClass().getSimpleName();
            // fail-open
        }
        return wrapped;
    }

    private static int scanInstance(Object inst) {
        int wrapped = 0;
        try {
            Field prioritiesField = inst.getClass().getDeclaredField("priorities");
            Object rawPriorities = UnsafeAccess.getObject(inst, prioritiesField);
            List<?> priorities;
            if (rawPriorities instanceof List<?> list) {
                // eventbus 6.0.5: ArrayList<ArrayList<IEventListener>>
                priorities = list;
            } else if (rawPriorities instanceof Object[] array) {
                // eventbus 6.2.x: ArrayList<IEventListener>[]（原始数组，不是 List）
                priorities = java.util.Arrays.asList(array);
            } else {
                return 0;
            }
            for (Object rawList : priorities) {
                if (!(rawList instanceof List<?> list)) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                List<Object> mutable = (List<Object>) list;
                for (int i = 0; i < mutable.size(); i++) {
                    Object listener = mutable.get(i);
                    if (listener == null) {
                        continue;
                    }
                    TOTAL_LISTENERS.incrementAndGet();
                    if (!(listener instanceof ASMEventHandler asm)) {
                        String name = listener.getClass().getName();
                        if (name.contains("ASMEventHandler") && SAMPLE_TYPES.length() < 400) {
                            SAMPLE_TYPES = SAMPLE_TYPES + "unmatched-asm("
                                    + listener.getClass().getClassLoader() + ");";
                        } else if (SAMPLE_TYPES.length() < 400 && !name.contains("Priority")) {
                            SAMPLE_TYPES = SAMPLE_TYPES + name + ";";
                        }
                        continue;
                    }
                    if (wrapAsmHandler(asm)) {
                        wrapped++;
                    }
                }
            }
        } catch (Throwable t) {
            lastError = "scanInstance:" + t.getClass().getSimpleName();
            // fail-open
        }
        return wrapped;
    }

    private static final AtomicInteger TOTAL_LISTENERS = new AtomicInteger();
    private static volatile String SAMPLE_TYPES = "";

    private static boolean wrapAsmHandler(ASMEventHandler asm) {
        try {
            Field handlerField = findField(asm.getClass(), "handler");
            if (handlerField == null) {
                return false;
            }
            Object current = UnsafeAccess.getObject(asm, handlerField);
            if (!(current instanceof IEventListener delegate)
                    || current instanceof GatedHandler) {
                return false;
            }
            Owner owner = resolveOwner(asm, delegate);
            GatedHandler wrapper = new GatedHandler(delegate, owner.className, owner.jar);
            UnsafeAccess.putObject(asm, handlerField, wrapper);
            if (owner.className != null) {
                EventGate.registerHandler(delegate.getClass().getName(), owner.className,
                        owner.jar, owner.loaderName, "reflection-hook");
            }
            WRAPPED.incrementAndGet();
            return true;
        } catch (Throwable t) {
            lastError = "wrap:" + t.getClass().getSimpleName();
            return false;
        }
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> current = type; current != null && current != Object.class;
             current = current.getSuperclass()) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // continue
            }
        }
        return null;
    }

    private static Owner resolveOwner(ASMEventHandler asm, IEventListener delegate) {
        try {
            Object instance = read(delegate, "instance");
            if (instance == null) {
                instance = read(delegate, "owner");
            }
            if (instance != null) {
                Class<?> ownerType = instance.getClass();
                return new Owner(ownerType.getName(), jarOf(ownerType), loaderNameOf(ownerType));
            }
            Object handler = read(asm, "handler");
            if (handler instanceof IEventListener original && handler != delegate) {
                Object inner = read(original, "instance");
                if (inner != null) {
                    Class<?> ownerType = inner.getClass();
                    return new Owner(ownerType.getName(), jarOf(ownerType), loaderNameOf(ownerType));
                }
            }
            String readable = asString(read(asm, "readable"));
            String ownerName = parseReadableOwner(readable);
            if (ownerName != null) {
                Class<?> ownerType = tryLoad(ownerName, delegate);
                if (ownerType != null) {
                    return new Owner(ownerType.getName(), jarOf(ownerType), loaderNameOf(ownerType));
                }
                return new Owner(ownerName, null, null);
            }
        } catch (Throwable ignored) {
            // fall through to fail-open owner
        }
        return new Owner(null, null, null);
    }

    private static Object read(Object target, String name) {
        if (target == null) {
            return null;
        }
        try {
            Field field = findField(target.getClass(), name);
            if (field == null) {
                return null;
            }
            return UnsafeAccess.getObject(target, field);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String asString(Object value) {
        return value instanceof String string ? string : null;
    }

    private static String jarOf(Class<?> type) {
        try {
            CodeSource source = type.getProtectionDomain() == null
                    ? null : type.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) {
                return null;
            }
            String location = source.getLocation().toString();
            if (location.startsWith("jar:")) {
                location = location.substring(4);
                int bang = location.indexOf("!/");
                if (bang >= 0) {
                    location = location.substring(0, bang);
                }
            }
            if (location.startsWith("file:")) {
                Path path = Paths.get(URI.create(location)).toAbsolutePath().normalize();
                return path.toString();
            }
            return location;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String loaderNameOf(Class<?> type) {
        try {
            ClassLoader loader = type.getClassLoader();
            return loader == null ? "bootstrap" : loader.getClass().getName();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String parseReadableOwner(String readable) {
        if (readable == null || readable.isBlank()) {
            return null;
        }
        String value = readable.trim();
        int paren = value.indexOf('(');
        if (paren > 0) {
            value = value.substring(0, paren);
        }
        int hash = value.indexOf('#');
        if (hash > 0) {
            return value.substring(0, hash);
        }
        int dot = value.lastIndexOf('.');
        return dot > 0 ? value.substring(0, dot) : null;
    }

    private static Class<?> tryLoad(String className, Object handler) {
        ClassLoader[] candidates = new ClassLoader[]{
                Thread.currentThread().getContextClassLoader(),
                handler == null ? null : handler.getClass().getClassLoader(),
                EventGateBridge.class.getClassLoader()
        };
        for (ClassLoader loader : candidates) {
            try {
                return Class.forName(className, false, loader);
            } catch (Throwable ignored) {
                // try next
            }
        }
        return null;
    }

    /** eventbus 是带 module-info 的命名模块，private 字段不能 setAccessible；用 Unsafe 读写。 */
    private static final class UnsafeAccess {
        static final Object UNSAFE;
        static final java.lang.reflect.Method OBJECT_FIELD_OFFSET;
        static final java.lang.reflect.Method GET_OBJECT;
        static final java.lang.reflect.Method PUT_OBJECT;
        static final java.lang.reflect.Method STATIC_FIELD_BASE;
        static final java.lang.reflect.Method STATIC_FIELD_OFFSET;
        static final boolean AVAILABLE;

        static {
            Object unsafe = null;
            java.lang.reflect.Method offset = null;
            java.lang.reflect.Method get = null;
            java.lang.reflect.Method put = null;
            java.lang.reflect.Method base = null;
            java.lang.reflect.Method staticOffset = null;
            try {
                Class<?> type = Class.forName("sun.misc.Unsafe");
                Field field = type.getDeclaredField("theUnsafe");
                field.setAccessible(true);
                unsafe = field.get(null);
                offset = type.getMethod("objectFieldOffset", Field.class);
                get = type.getMethod("getObject", Object.class, long.class);
                put = type.getMethod("putObject", Object.class, long.class, Object.class);
                base = type.getMethod("staticFieldBase", Field.class);
                staticOffset = type.getMethod("staticFieldOffset", Field.class);
            } catch (Throwable ignored) {
                unsafe = null;
            }
            UNSAFE = unsafe;
            OBJECT_FIELD_OFFSET = offset;
            GET_OBJECT = get;
            PUT_OBJECT = put;
            STATIC_FIELD_BASE = base;
            STATIC_FIELD_OFFSET = staticOffset;
            AVAILABLE = unsafe != null && offset != null && get != null && put != null
                    && base != null && staticOffset != null;
        }

        private UnsafeAccess() {
        }

        static Object getObject(Object holder, Field field) throws Exception {
            long offset = (Long) OBJECT_FIELD_OFFSET.invoke(UNSAFE, field);
            return GET_OBJECT.invoke(UNSAFE, holder, offset);
        }

        static void putObject(Object holder, Field field, Object value) throws Exception {
            long offset = (Long) OBJECT_FIELD_OFFSET.invoke(UNSAFE, field);
            PUT_OBJECT.invoke(UNSAFE, holder, offset, value);
        }

        static Object getStatic(Field field) throws Exception {
            Object base = STATIC_FIELD_BASE.invoke(UNSAFE, field);
            long offset = (Long) STATIC_FIELD_OFFSET.invoke(UNSAFE, field);
            return GET_OBJECT.invoke(UNSAFE, base, offset);
        }
    }

    private static final class Owner {
        final String className;
        final String jar;
        final String loaderName;

        Owner(String className, String jar, String loaderName) {
            this.className = className;
            this.jar = jar;
            this.loaderName = loaderName;
        }
    }

    private static final class GatedHandler implements IEventListener {
        private final IEventListener delegate;
        private final String ownerClass;
        private final String ownerJar;

        GatedHandler(IEventListener delegate, String ownerClass, String ownerJar) {
            this.delegate = delegate;
            this.ownerClass = ownerClass;
            this.ownerJar = ownerJar;
        }

        @Override
        public void invoke(Event event) {
            String eventClass = event == null ? null : event.getClass().getName();
            try {
                if (ownerClass != null
                        && EventGate.shouldSkip(ownerClass, ownerJar, eventClass)) {
                    return;
                }
                if (ownerClass == null) {
                    EventGate.shouldSkip(null, null, eventClass);
                }
            } catch (Throwable ignored) {
                // fail-open: gate errors must not stop event dispatch
            }
            delegate.invoke(event);
        }
    }
}
