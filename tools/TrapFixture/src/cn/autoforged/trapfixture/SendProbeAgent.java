package cn.autoforged.trapfixture;

import javassist.ClassPool;
import javassist.CtClass;
import javassist.CtMethod;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Test-only send-side probe for the accelerator evidence (NOT shipped).
 *
 * <p>It is a second {@code -javaagent} loaded AFTER the product agent. It only
 * instruments the spec target class's {@code sendKnellTheater} entry with a
 * counter that prints {@code methodcancel.hit site=<caller>}. It never changes
 * the method body, so it works in both control groups:
 *
 * <ul>
 *   <li>accel=on: product agent already replaced the body with return; this probe
 *       still proves the method was entered (send attempted, cancelled).</li>
 *   <li>accel=off: product agent installs nothing; this probe proves the method
 *       executed normally (and the bot receives the packet).</li>
 * </ul>
 *
 * <p>The target class/method strings live only in this test tool, not in src/.
 */
public final class SendProbeAgent {

    private static final String TARGET_CLASS = "cn/blockforge/generated/mc120110/ModNetwork";
    private static final String TARGET_METHOD = "sendKnellTheater";
    private static final String TARGET_DESC =
            "(Lnet/minecraft/server/level/ServerPlayer;Ljava/lang/String;)V";

    public static void premain(String args, Instrumentation instrumentation) {
        instrumentation.addTransformer(new Transformer(), true);
        System.out.println("[sendprobe] armed target=" + TARGET_CLASS + "#" + TARGET_METHOD);
    }

    public static void agentmain(String args, Instrumentation instrumentation) {
        premain(args, instrumentation);
    }

    private static final AtomicLong HITS = new AtomicLong();

    public static void hit(String target) {
        long n = HITS.incrementAndGet();
        if (n <= 20 || n % 20 == 0) {
            System.out.println("[sendprobe] methodcancel.hit site=" + callerSite()
                    + " target=" + target + " count=" + n);
            System.out.flush();
        }
    }

    private static String callerSite() {
        try {
            return StackWalker.getInstance().walk(frames -> frames
                    .map(f -> f.getClassName() + "." + f.getMethodName())
                    .filter(n -> !n.startsWith("cn.autoforged.trapfixture.SendProbeAgent"))
                    .filter(n -> !n.startsWith("java.lang.reflect."))
                    .filter(n -> !n.startsWith("jdk.internal.reflect."))
                    .filter(n -> !n.startsWith("java.lang.Class."))
                    .findFirst().orElse("unknown"));
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private static final class Transformer implements ClassFileTransformer {
        @Override
        public byte[] transform(ClassLoader loader, String className, Class<?> redefined,
                                ProtectionDomain domain, byte[] bytes) {
            if (!TARGET_CLASS.equals(className)) {
                return null;
            }
            try {
                ClassPool pool = ClassPool.getDefault();
                pool.insertClassPath(new javassist.ClassClassPath(SendProbeAgent.class));
                CtClass cc = pool.makeClass(new java.io.ByteArrayInputStream(bytes));
                try {
                    CtMethod method = cc.getMethod(TARGET_METHOD, TARGET_DESC);
                    method.insertBefore("{ try { java.lang.Class.forName(\"cn.autoforged.trapfixture.SendProbeAgent\", true, java.lang.ClassLoader.getSystemClassLoader())"
                            + ".getMethod(\"hit\", new java.lang.Class[]{java.lang.String.class})"
                            + ".invoke(null, new java.lang.Object[]{\"" + TARGET_CLASS.replace('/', '.')
                            + "#" + TARGET_METHOD + "\"}); } catch (java.lang.Throwable t) {} }");
                    System.out.println("[sendprobe] injected target=" + className);
                    return cc.toBytecode();
                } finally {
                    cc.detach();
                }
            } catch (Throwable t) {
                System.err.println("[sendprobe] transform failed: " + t);
                return null;
            }
        }
    }
}
