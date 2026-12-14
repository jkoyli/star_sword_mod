package cn.autoforged.star_sword_mod_1785589476.mixin;

import cn.autoforged.star_sword_mod_1785589476.guard.EventGate;
import net.minecraftforge.eventbus.ASMEventHandler;
import net.minecraftforge.eventbus.api.Event;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <b>P4-F3 事件闸门（S4）注入点</b>：{@code ASMEventHandler.invoke} HEAD。
 *
 * <p>Forge 6.x 的 {@code ASMEventHandler} 字段布局：
 * <ul>
 *   <li>{@code factory}：{@code IEventListenerFactory}；</li>
 *   <li>{@code handler}：ASM 生成的包装 {@code IEventListener}，其 {@code instance} 字段是真正
 *       注册监听器的 mod 对象；静态 handler 时 {@code instance == null}；</li>
 *   <li>{@code readable}：{@code owner.method(desc)} 形式的人类可读串，作为 owner 的兜底证据。</li>
 * </ul>
 *
 * <p>本类只做“取归属 + 问 {@link EventGate}”，判据全部在纯 JDK 层；
 * 所有反射/判定异常都在这里吞掉（fail-open），<b>绝不让异常穿进 {@code invoke}</b>，
 * 否则一条坏监听器会把整个事件总线打挂。
 *
 * <p>不加 {@code priority}：事件闸门必须在 HEAD 先于原方法体执行，但不需要和别的 HEAD 注入
 * 抢顺序；{@code cancellable = true} 用于放行/跳过二选一。
 */
@Mixin(value = ASMEventHandler.class, remap = false)
public abstract class ASMEventHandlerMixin {

    private static final Map<String, Field> FIELD_CACHE = new ConcurrentHashMap<>();

    /** owner 解析结果；{@code null} 表示 fail-open。 */
    private record Owner(String className, String jar, String loaderName) {
    }

    @Inject(method = "invoke", at = @At("HEAD"), cancellable = true)
    private void starSword$eventGate(Event event, CallbackInfo ci) {
        String eventClass = null;
        try {
            eventClass = event == null ? null : event.getClass().getName();
            Owner owner = resolveOwner(this);
            if (owner == null || owner.className() == null) {
                // 归属不明：交给 EventGate 记 unknown 并放行，绝不 cancel。
                EventGate.shouldSkip(null, null, eventClass);
                return;
            }
            EventGate.registerHandler(handlerClassName(this), owner.className(), owner.jar(),
                    owner.loaderName(), "asm-handler");
            if (EventGate.shouldSkip(owner.className(), owner.jar(), eventClass)) {
                ci.cancel();
            }
        } catch (Throwable ignored) {
            // 最外层 fail-open：闸门自身出错不能影响事件分发。
            try {
                EventGate.shouldSkip(null, null, eventClass);
            } catch (Throwable ignoredAgain) {
                // 连计数都失败时也保持放行。
            }
        }
    }

    // ===================== 归属解析 =====================

    private static Owner resolveOwner(Object asmHandler) {
        Object handler = read(asmHandler, "handler");
        String readable = asString(read(asmHandler, "readable"));
        // factory 目前不参与归属判定，但显式读一次：字段布局变化时会走到 readable 兜底。
        read(asmHandler, "factory");

        // 1) handler 包装对象的 instance/owner 字段（递归一层）。
        Object instance = handler == null ? null : read(handler, "instance");
        if (instance == null && handler != null) {
            instance = read(handler, "owner");
        }
        if (instance != null) {
            Class<?> ownerType = instance.getClass();
            return ownerOf(ownerType);
        }

        // 2) handler 本身就是监听器（未包装/静态 handler 的兼容路径）。
        if (handler != null && !isGeneratedHandler(handler.getClass().getName())) {
            return ownerOf(handler.getClass());
        }

        // 3) readable：pkg.Owner.method(desc) / pkg.Owner#method(desc)。
        String ownerName = parseReadableOwner(readable);
        if (ownerName != null) {
            Class<?> ownerType = tryLoad(ownerName, handler);
            if (ownerType != null) {
                return ownerOf(ownerType);
            }
            // 类加载不到也保留类名：E3/E6 判据按名字仍可放行；jar 未知时 EventGate fail-open。
            return new Owner(ownerName, null, null);
        }
        return null;
    }

    private static Owner ownerOf(Class<?> ownerType) {
        if (ownerType == null) {
            return null;
        }
        return new Owner(ownerType.getName(), jarOf(ownerType), loaderNameOf(ownerType));
    }

    private static String handlerClassName(Object asmHandler) {
        Object handler = read(asmHandler, "handler");
        if (handler != null) {
            return handler.getClass().getName();
        }
        return asmHandler == null ? "unknown" : asmHandler.getClass().getName();
    }

    // ===================== 反射 =====================

    private static Object read(Object target, String name) {
        if (target == null || name == null) {
            return null;
        }
        Field field = field(target.getClass(), name);
        if (field == null) {
            return null;
        }
        try {
            return field.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field field(Class<?> type, String name) {
        String key = type.getName() + "#" + name;
        Field cached = FIELD_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        for (Class<?> current = type; current != null && current != Object.class;
             current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                FIELD_CACHE.put(key, field);
                return field;
            } catch (NoSuchFieldException ignored) {
                // 继续往父类找。
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static String asString(Object value) {
        return value instanceof String string ? string : null;
    }

    // ===================== CodeSource / 类名 =====================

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
                ASMEventHandlerMixin.class.getClassLoader()
        };
        for (ClassLoader loader : candidates) {
            try {
                return Class.forName(className, false, loader);
            } catch (Throwable ignored) {
                // 换下一个 loader；全失败由调用方按类名兜底。
            }
        }
        return null;
    }

    private static boolean isGeneratedHandler(String className) {
        return className == null
                || className.contains("ClassLoaderFactory$")
                || className.contains("eventbus")
                || className.contains("$$");
    }
}
