package starsword.selftest;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.ProtectionDomain;
import java.util.Arrays;

/**
 * M5 watchdog 反覆盖自测用的 java agent（"篡改者"）。
 *
 * <p>模拟第三方/外部代码绕过 patchDir 直接替换目标类的情况：
 * 它向目标 JVM 注册一个 retransformable 的 {@link ClassFileTransformer}，
 * 当被重转换的类就是目标类、且传入字节 != 磁盘原始字节（说明已被补丁改过）时，
 * 返回磁盘原始字节，把补丁效果"覆盖"回未补丁版本；随后主动
 * {@code retransformClasses(Class.forName(classDot))} 触发一次重转换。
 *
 * <p>只篡改**一次**（one-shot）：重转换完成后立刻让 transformer 不再替换，
 * 这样 watchdong 后续的 RetransformClasses 才能按正常路径回放补丁字节（patch.reapply），
 * 否则每次重转换都会被本 transformer 再次覆盖，无法验证"再次覆盖"这一点。
 *
 * <p>attach 参数格式：{@code <classDot>;<origClassFileAbsPath>}，例如
 * {@code starsword.selftest.Guard;D:\...\build\classes\starsword\selftest\Guard.class}。
 * 成功打印 {@code TAMPER OK}（同时也会输出到目标 JVM 的 stdout）。
 */
public final class TamperAgent {

    private TamperAgent() {
    }

    /** JVMTI attach 时由 JVM 调用的入口。 */
    public static void agentmain(String args, Instrumentation inst) throws Exception {
        System.out.println("TAMPER AGENT agentmain args=" + args);
        System.out.flush();

        if (args == null) {
            throw new IllegalArgumentException("missing agent args: <classDot>;<origClassFileAbsPath>");
        }
        int sep = args.indexOf(';');
        if (sep <= 0 || sep >= args.length() - 1) {
            throw new IllegalArgumentException("bad agent args (want <classDot>;<origClassFileAbsPath>): " + args);
        }
        final String classDot = args.substring(0, sep).trim();
        final String origPath = args.substring(sep + 1).trim();
        final String internalName = classDot.replace('.', '/');

        Path orig = Paths.get(origPath);
        if (!Files.isRegularFile(orig)) {
            throw new IllegalStateException("original class file missing: " + origPath);
        }
        final byte[] origBytes = Files.readAllBytes(orig);

        System.out.println("TAMPER AGENT target=" + classDot + " internal=" + internalName
                + " origBytes=" + origBytes.length
                + " retransformSupported=" + inst.isRetransformClassesSupported());
        System.out.flush();

        // one-shot：只做一次覆盖，之后不再干预，让 watchdog 的回放路径可见。
        final boolean[] done = new boolean[] { false };

        ClassFileTransformer transformer = new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                if (!internalName.equals(className)) {
                    return null;
                }
                int inLen = (classfileBuffer == null) ? -1 : classfileBuffer.length;
                synchronized (done) {
                    if (done[0]) {
                        System.out.println("TAMPER AGENT skip (already tampered once) name=" + className
                                + " inBytes=" + inLen);
                        System.out.flush();
                        return null;
                    }
                    if (classfileBuffer != null && Arrays.equals(classfileBuffer, origBytes)) {
                        // 当前已经是磁盘原始字节：无需篡改，不计入 one-shot。
                        System.out.println("TAMPER AGENT noop (already original) name=" + className
                                + " inBytes=" + inLen);
                        System.out.flush();
                        return null;
                    }
                    done[0] = true;
                }
                System.out.println("TAMPER AGENT replace name=" + className + " inBytes=" + inLen
                        + " outBytes=" + origBytes.length);
                System.out.flush();
                return origBytes;
            }
        };

        inst.addTransformer(transformer, true);
        try {
            Class<?> target = Class.forName(classDot);
            inst.retransformClasses(target);
        } finally {
            inst.removeTransformer(transformer);
        }

        System.out.println("TAMPER OK class=" + classDot);
        System.out.flush();
    }
}
