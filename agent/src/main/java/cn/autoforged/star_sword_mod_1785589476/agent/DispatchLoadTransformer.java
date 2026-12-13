package cn.autoforged.star_sword_mod_1785589476.agent;

import javassist.ClassPool;
import javassist.CtClass;
import javassist.CtMethod;
import javassist.Modifier;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.ProtectionDomain;
import java.util.Locale;

/**
 * B3 的 Java 侧加载期兜底：dispatch 点名某个 jar 后，<b>该 jar 后续新加载的类</b>在
 * {@code ClassFileTransformer} 里直接返回打空后的字节。
 *
 * <p>为什么需要它：打空只覆盖"已经加载的类"；目标自己的 LPS/线程只要还活着，它完全可以在
 * 之后用新的 ClassLoader 加载 jar 里尚未加载的类。加载期兜住之后，它新加载的类同样是空的。
 *
 * <p><b>边界</b>：这是 agent 的 {@code ClassFileTransformer}，不是 native CFLH；native 侧的
 * “目标集合 + 同规则生成”本轮未实现（见报告“未做与风险”）。行为等价的部分是：
 * 只改方法体、结构校验、失败原样返回。
 *
 * <p>开关由模组侧 dispatch 写系统属性；没有属性时零成本返回 {@code null}。
 */
public final class DispatchLoadTransformer implements ClassFileTransformer {

    public static final String PROP_PATH = "star_sword.dispatch.loadhollow.path";
    public static final String PROP_SHA = "star_sword.dispatch.loadhollow.sha";
    public static final String PROP_ENABLED = "star_sword.dispatch.loadhollow.enabled";
    /** native CFLH 已接管时由模组侧置 true；agent 侧看到后跳过，避免双重改写。 */
    public static final String PROP_NATIVE = "star_sword.dispatch.loadhollow.native";

    private static final long CACHE_TTL_NANOS = 1_000_000_000L;

    private static volatile String cachedPath = "";
    private static volatile String cachedSha = "";
    private static volatile long cachedAt;
    private static volatile boolean cachedEnabled;

    private static final String[] REFUSED_PREFIXES = {
            "java.", "javax.", "jdk.", "sun.", "com.sun.",
            "net.minecraft.", "net.minecraftforge.", "cpw.mods.", "org.spongepowered.",
            "com.mojang.", "org.objectweb.asm.", "org.slf4j.", "org.apache.logging.",
            "io.netty.", "it.unimi.", "org.lwjgl.", "com.google.",
            "cn.autoforged.star_sword_mod_1785589476."
    };

    @Override
    public byte[] transform(Module module, ClassLoader loader, String className,
                            Class<?> classBeingRedefined, ProtectionDomain protectionDomain,
                            byte[] classfileBuffer) throws IllegalClassFormatException {
        try {
            if (className == null || classfileBuffer == null || classfileBuffer.length < 10) {
                return null;
            }
            String binaryName = className.replace('/', '.');
            if (refused(binaryName) || !enabledAndMatches(protectionDomain)) {
                return null;
            }
            byte[] hollowed = hollow(classfileBuffer);
            if (hollowed != null) {
                AgentLog.infoAlways("dispatch.loadhollow class=" + binaryName
                        + " bytes=" + classfileBuffer.length + "->" + hollowed.length);
            }
            return hollowed;
        } catch (Throwable throwable) {
            // fail-open：生成失败原样返回，绝不让目标类的加载因为我们崩掉。
            AgentLog.infoAlways("dispatch.loadhollow.fail class=" + className
                    + " error=" + throwable.getClass().getSimpleName()
                    + (throwable.getMessage() == null ? "" : ":" + throwable.getMessage()));
            return null;
        }
    }

    /** 只处理 target jar；路径 + SHA 双匹配，SHA 不可得时拒绝。 */
    private static boolean enabledAndMatches(ProtectionDomain protectionDomain) {
        refresh();
        if (!cachedEnabled || cachedPath.isEmpty() || cachedSha.isEmpty()) {
            return false;
        }
        try {
            if (protectionDomain == null || protectionDomain.getCodeSource() == null) {
                return false;
            }
            CodeSource source = protectionDomain.getCodeSource();
            URL location = source.getLocation();
            if (location == null) {
                return false;
            }
            String path;
            if ("file".equalsIgnoreCase(location.getProtocol())) {
                path = Path.of(location.toURI()).toAbsolutePath().toString().replace('\\', '/');
            } else if ("union".equalsIgnoreCase(location.getProtocol())) {
                // Forge SecureJar：union:/C:/mods/x.jar%23115!/
                path = parseUnion(location.toString());
            } else {
                return false;
            }
            if (path == null || !path.equalsIgnoreCase(cachedPath)) {
                return false;
            }
            String sha = sha256(Path.of(path));
            return sha != null && sha.equalsIgnoreCase(cachedSha);
        } catch (Throwable throwable) {
            return false;
        }
    }

    /** union: 伪 URL → 磁盘 jar 路径；解析失败返回 null（fail-open）。 */
    private static String parseUnion(String location) {
        String value = location;
        if (value.regionMatches(true, 0, "union:", 0, 6)) {
            value = value.substring(6);
        }
        int bang = value.indexOf("!/");
        if (bang >= 0) {
            value = value.substring(0, bang);
        }
        int encoded = value.indexOf("%23");
        if (encoded < 0) {
            encoded = value.indexOf('#');
        }
        if (encoded >= 0) {
            value = value.substring(0, encoded);
        }
        if (value.length() >= 3 && value.charAt(0) == '/' && value.charAt(2) == ':') {
            value = value.substring(1);
        }
        return value.isEmpty() ? null : value.replace('\\', '/');
    }

    /** 每秒采样一次系统属性；dispatch 是低频操作，不需要每类都读属性。 */
    private static void refresh() {
        long now = System.nanoTime();
        if (now - cachedAt < CACHE_TTL_NANOS) {
            return;
        }
        synchronized (DispatchLoadTransformer.class) {
            now = System.nanoTime();
            if (now - cachedAt < CACHE_TTL_NANOS) {
                return;
            }
            cachedEnabled = truthy(System.getProperty(PROP_ENABLED))
                    && !truthy(System.getProperty(PROP_NATIVE));
            String path = System.getProperty(PROP_PATH, "");
            cachedPath = path.replace('\\', '/');
            cachedSha = System.getProperty(PROP_SHA, "").toLowerCase(Locale.ROOT);
            cachedAt = now;
        }
    }

    private static boolean truthy(String value) {
        return value != null && ("1".equals(value) || "true".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value));
    }

    private static boolean refused(String binaryName) {
        for (String prefix : REFUSED_PREFIXES) {
            if (binaryName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 用 Javassist 只改方法体；结构不通过则返回 null（原样加载）。 */
    private static byte[] hollow(byte[] original) {
        CtClass type = null;
        try {
            ClassPool pool = new ClassPool(true);
            type = pool.makeClass(new java.io.ByteArrayInputStream(original));
            int methods = 0;
            for (CtMethod method : type.getDeclaredMethods()) {
                int access = method.getModifiers();
                if (Modifier.isAbstract(access) || Modifier.isNative(access)
                        || (access & 0x1000) != 0   // ACC_SYNTHETIC
                        || (access & 0x0040) != 0) { // ACC_BRIDGE
                    continue;
                }
                method.setBody(returnStatement(method.getReturnType()));
                methods++;
            }
            // 构造器/<clinit> 不动：Javassist 的 getDeclaredMethods 不包含它们。
            if (methods == 0) {
                return null;
            }
            byte[] patched = type.toBytecode();
            if (!ClassStructure.sameStructure(original, patched)) {
                AgentLog.infoAlways("dispatch.loadhollow.fail reason=structure-changed");
                return null;
            }
            return patched;
        } catch (Throwable throwable) {
            return null;
        } finally {
            if (type != null) {
                try {
                    type.detach();
                } catch (Throwable ignored) {
                    // 不影响结果
                }
            }
        }
    }

    private static String returnStatement(CtClass type) {
        if (type == CtClass.voidType) {
            return "{}";
        }
        if (type == CtClass.booleanType || type == CtClass.byteType
                || type == CtClass.charType || type == CtClass.shortType
                || type == CtClass.intType) {
            return "{ return 0; }";
        }
        if (type == CtClass.longType) {
            return "{ return 0L; }";
        }
        if (type == CtClass.floatType) {
            return "{ return 0.0F; }";
        }
        if (type == CtClass.doubleType) {
            return "{ return 0.0D; }";
        }
        return "{ return null; }";
    }

    private static String sha256(Path file) {
        try (java.io.InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            StringBuilder out = new StringBuilder(64);
            for (byte b : digest.digest()) {
                out.append(String.format("%02x", b));
            }
            return out.toString();
        } catch (Throwable throwable) {
            return null;
        }
    }
}
