package s3fixture.attacker;

import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/**
 * 任务 0 的 attacker fixture：注册一个把 {@code fixture.Subject.getHealth} 换成常量 1
 * 的 transformer，并每 500ms retransform 一次（模拟持续覆盖）。
 *
 * <p>它是<b>第二个</b> {@code -javaagent}，因此它所在的 JPLIS 环境创建时间晚于 defense，
 * 在 hook 链上排在后面——这正是真机"对手后附加 agent 覆盖我方注入"的最小复现。
 */
public final class AttackerAgent {

    private static final byte[] VARIANT = readVariant();

    public static void premain(String args, Instrumentation instrumentation) {
        System.out.println("[fixture-attacker] premain variantBytes="
                + (VARIANT == null ? "null" : VARIANT.length));
        instrumentation.addTransformer(new VariantTransformer(), true);
        Thread thread = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(500L);
                    retransform(instrumentation);
                } catch (InterruptedException interrupted) {
                    return;
                } catch (Throwable t) {
                    System.out.println("[fixture-attacker] retransform failed: " + t);
                }
            }
        }, "fixture-attacker-reapply");
        thread.setDaemon(true);
        thread.start();
    }

    private static void retransform(Instrumentation instrumentation) {
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if ("fixture.Subject".equals(loaded.getName())
                    && instrumentation.isModifiableClass(loaded)) {
                try {
                    instrumentation.retransformClasses(loaded);
                } catch (Exception ignored) {
                    // fixture best-effort: retried on the next tick
                }
                return;
            }
        }
    }

    private static byte[] readVariant() {
        try (InputStream in = AttackerAgent.class
                .getResourceAsStream("/s3fixture/attacker/Subject.class")) {
            return in == null ? null : in.readAllBytes();
        } catch (Throwable t) {
            return null;
        }
    }

    private static final class VariantTransformer implements ClassFileTransformer {
        @Override
        public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                ProtectionDomain protectionDomain, byte[] classfileBuffer) {
            if (!"fixture/Subject".equals(className) || VARIANT == null) {
                return null;
            }
            System.out.println("[fixture-attacker] overwrite fixture.Subject (" + VARIANT.length
                    + " bytes, redefined=" + (classBeingRedefined != null) + ")");
            return VARIANT;
        }
    }
}
