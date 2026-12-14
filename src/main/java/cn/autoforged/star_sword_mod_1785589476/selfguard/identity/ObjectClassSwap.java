package cn.autoforged.star_sword_mod_1785589476.selfguard.identity;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;

/**
 * 只通过 {@code sun.misc.Unsafe} 读写对象头 klass 指针的换类工具（原型，可重复调用，每次返回独立 token）。
 *
 * <p>为什么不用反射/Unsafe 直接写 {@code Class} 字段：对象实际类只能靠对象头 klass 指针改变。
 * 实现方式与外部换类同构：{@code allocateInstance(target)} 取目标类的 klass 值，再写到目标对象
 * 偏移 8 的位置。
 *
 * <p>安全门（调用前还会由 {@link IdentityGuardPolicy#checkLayout} 再判一次）：
 * <ul>
 *   <li>只支持 64 位 HotSpot；{@code sun.misc.Unsafe} 缺失直接不可用；</li>
 *   <li>目标类必须是正常类、非抽象/接口/数组，且<b>不能声明任何实例字段</b>（否则探针对象不干净）；</li>
 *   <li>任何一步失败都抛 {@link SwapException}，调用方只记录、不重试；</li>
 *   <li>{@link #restore(Object, Token)} 写回换类前保存的原始 klass 值并验证 {@code getClass()}。</li>
 * </ul>
 */
public final class ObjectClassSwap {

    private static final long KLASS_OFFSET = 8L;

    private static final Object UNSAFE;
    private static final Method ALLOCATE_INSTANCE;
    private static final Method ENSURE_CLASS_INITIALIZED;
    private static final Method GET_INT;
    private static final Method PUT_INT;
    private static final Method GET_LONG;
    private static final Method PUT_LONG;
    private static final boolean ADDRESS_64;
    private static final boolean COMPRESSED_POINTERS_DISABLED;

    static {
        Object unsafe = null;
        Method allocate = null;
        Method ensure = null;
        Method getInt = null;
        Method putInt = null;
        Method getLong = null;
        Method putLong = null;
        boolean address64 = false;
        try {
            Class<?> unsafeType = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeType.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            unsafe = theUnsafe.get(null);
            allocate = unsafeType.getMethod("allocateInstance", Class.class);
            ensure = unsafeType.getMethod("ensureClassInitialized", Class.class);
            getInt = unsafeType.getMethod("getInt", Object.class, long.class);
            putInt = unsafeType.getMethod("putInt", Object.class, long.class, int.class);
            getLong = unsafeType.getMethod("getLong", Object.class, long.class);
            putLong = unsafeType.getMethod("putLong", Object.class, long.class, long.class);
            Method addressSize = unsafeType.getMethod("addressSize");
            Object size = addressSize.invoke(unsafe);
            address64 = size instanceof Integer value && value == 8;
        } catch (Throwable ignored) {
            unsafe = null;
            allocate = null;
            ensure = null;
            getInt = null;
            putInt = null;
            getLong = null;
            putLong = null;
            address64 = false;
        }
        UNSAFE = unsafe;
        ALLOCATE_INSTANCE = allocate;
        ENSURE_CLASS_INITIALIZED = ensure;
        GET_INT = getInt;
        PUT_INT = putInt;
        GET_LONG = getLong;
        PUT_LONG = putLong;
        ADDRESS_64 = address64;
        COMPRESSED_POINTERS_DISABLED = commandLineDisablesCompressedClassPointers();
    }

    private ObjectClassSwap() {
    }

    public static boolean available() {
        return UNSAFE != null && ADDRESS_64 && ALLOCATE_INSTANCE != null
                && GET_INT != null && PUT_INT != null && GET_LONG != null && PUT_LONG != null;
    }

    /** 换类前保存的原始 klass 值。 */
    public static final class Token {
        private final Class<?> originalClass;
        private final long originalRaw;
        private final boolean compressed;

        private Token(Class<?> originalClass, long originalRaw, boolean compressed) {
            this.originalClass = originalClass;
            this.originalRaw = originalRaw;
            this.compressed = compressed;
        }

        public Class<?> originalClass() {
            return originalClass;
        }

        public boolean compressed() {
            return compressed;
        }
    }

    /** 换类失败（不包含 JVM 崩溃）。 */
    public static final class SwapException extends Exception {
        public SwapException(String message) {
            super(message);
        }

        public SwapException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * 把对象实际类换成 targetClass（不跑构造器、不复制字段）。
     *
     * @return 原始 klass 值 token；调用方可用 {@link #restore(Object, Token)} 还原
     */
    public static Token swap(Object object, Class<?> targetClass) throws SwapException {
        if (!available()) {
            throw new SwapException("unsafe-unavailable");
        }
        if (object == null || targetClass == null) {
            throw new SwapException("null-argument");
        }
        Class<?> originalClass = object.getClass();
        if (originalClass == targetClass) {
            throw new SwapException("already-target");
        }
        if (targetClass.isInterface() || targetClass.isPrimitive() || targetClass.isArray()
                || Modifier.isAbstract(targetClass.getModifiers())) {
            throw new SwapException("target-not-concrete-class");
        }
        List<Field> fields = IdentityGuardPolicy.declaredInstanceFields(targetClass);
        if (!fields.isEmpty()) {
            throw new SwapException("target-has-instance-fields");
        }
        try {
            ensureInitialized(targetClass);
            Object probe = ALLOCATE_INSTANCE.invoke(UNSAFE, targetClass);
            if (probe == null) {
                throw new SwapException("probe-null");
            }
            long probeLong = (Long) GET_LONG.invoke(UNSAFE, probe, KLASS_OFFSET);
            boolean compressed = !COMPRESSED_POINTERS_DISABLED && (probeLong >>> 32) == 0L;
            long originalRaw = readRaw(object, compressed);
            long targetRaw = compressed
                    ? (Integer) GET_INT.invoke(UNSAFE, probe, KLASS_OFFSET)
                    : probeLong;
            writeRaw(object, compressed, targetRaw);
            try {
                if (object.getClass() != targetClass) {
                    writeRaw(object, compressed, originalRaw);
                    throw new SwapException("verify-failed-after-write");
                }
            } catch (SwapException failure) {
                throw failure;
            } catch (Throwable failure) {
                writeRaw(object, compressed, originalRaw);
                throw new SwapException("verify-error-after-write", failure);
            }
            return new Token(originalClass, originalRaw, compressed);
        } catch (SwapException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new SwapException("unsafe-error", failure);
        }
    }

    /** 把对象实际类还原为 token 里的原始类并验证。 */
    public static void restore(Object object, Token token) throws SwapException {
        if (!available()) {
            throw new SwapException("unsafe-unavailable");
        }
        if (object == null || token == null) {
            throw new SwapException("null-argument");
        }
        try {
            writeRaw(object, token.compressed, token.originalRaw);
            if (object.getClass() != token.originalClass) {
                throw new SwapException("restore-verify-failed");
            }
        } catch (SwapException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new SwapException("unsafe-restore-error", failure);
        }
    }

    private static void ensureInitialized(Class<?> targetClass) throws Exception {
        if (ENSURE_CLASS_INITIALIZED != null) {
            try {
                ENSURE_CLASS_INITIALIZED.invoke(UNSAFE, targetClass);
                return;
            } catch (Throwable ignored) {
                // 回落 Class.forName 初始化
            }
        }
        Class.forName(targetClass.getName(), true, targetClass.getClassLoader());
    }

    private static long readRaw(Object object, boolean compressed) throws Exception {
        if (compressed) {
            Object value = GET_INT.invoke(UNSAFE, object, KLASS_OFFSET);
            return ((Integer) value) & 0xFFFFFFFFL;
        }
        return (Long) GET_LONG.invoke(UNSAFE, object, KLASS_OFFSET);
    }

    private static void writeRaw(Object object, boolean compressed, long raw) throws Exception {
        if (compressed) {
            PUT_INT.invoke(UNSAFE, object, KLASS_OFFSET, (int) raw);
        } else {
            PUT_LONG.invoke(UNSAFE, object, KLASS_OFFSET, raw);
        }
    }

    private static boolean commandLineDisablesCompressedClassPointers() {
        try {
            for (String argument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
                if (argument != null
                        && argument.startsWith("-XX:-UseCompressedClassPointers")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 取不到参数时按默认（压缩类指针）处理
        }
        return false;
    }
}
