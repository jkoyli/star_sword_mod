package s3fixture.defense;

import cn.autoforged.star_sword_mod_1785589476.agent.ClassStructure;
import cn.autoforged.star_sword_mod_1785589476.agent.S3Baseline;
import cn.autoforged.star_sword_mod_1785589476.agent.S3QuarantinePatch;
import cn.autoforged.star_sword_mod_1785589476.agent.TransformerAttribution;
import cn.autoforged.star_sword_mod_1785589476.agent.TransformerInventory;

import java.io.InputStream;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.jar.JarFile;

/**
 * 任务 0 的 defense fixture：<b>第一个</b> {@code -javaagent}（链上在前）。
 *
 * <p>它做两件事：
 * <ol>
 *   <li>注册"我方注入"（{@code getHealth} → 100），随后被后附加的 attacker 覆盖；</li>
 *   <li>跑任务 0 的三段实验：
 *       <pre>
 * A. 本环境 TransformerManager 能不能看到 attacker 的实例（预期：看不到）
 * B. 用全局 getLoadedClasses 找到 attacker 的 transformer 类 → applydump 校验基线
 *    → 把 transform 改成 return null → retransform 后我方注入恢复
 * C. 用基线字节 redefine 回去 → attacker 覆盖恢复（可逆）
 *       </pre>
 *   </li>
 * </ol>
 */
public final class DefenseAgent {

    private static final byte[] VARIANT = readVariant();

    public static void premain(String args, Instrumentation instrumentation) {
        System.out.println("[fixture-defense] premain variantBytes="
                + (VARIANT == null ? "null" : VARIANT.length));
        instrumentation.addTransformer(new VariantTransformer(), true);
        Thread thread = new Thread(() -> experiment(instrumentation), "fixture-defense-task0");
        thread.setDaemon(true);
        thread.start();
    }

    private static void experiment(Instrumentation instrumentation) {
        try {
            waitUntilHealth(1, 12_000L, "attacker-overwrite");
            System.out.println("[fixture-A] own-environment TransformerManager: "
                    + TransformerAttribution.snapshot(instrumentation, null).describe());

            TransformerInventory.Snapshot inventory =
                    TransformerInventory.inventory(instrumentation, null);
            TransformerInventory.Candidate attacker = null;
            for (TransformerInventory.Candidate candidate : inventory.items()) {
                String source = candidate.source() == null ? "" : candidate.source();
                if (candidate.kind() == TransformerInventory.Kind.UNKNOWN
                        && source.toLowerCase(java.util.Locale.ROOT).contains("attacker")) {
                    attacker = candidate;
                    break;
                }
            }
            TransformerAttribution.Snapshot own = TransformerAttribution.snapshot(instrumentation, null);
            boolean attackerInOwn = false;
            if (attacker != null) {
                for (TransformerAttribution.Item item : own.items()) {
                    if (item.transformerClass().equals(attacker.className())) {
                        attackerInOwn = true;
                    }
                }
            }
            System.out.println("[fixture-A] global inventory " + inventory.describe()
                    + " attackerClass=" + (attacker == null ? "<none>" : attacker.className())
                    + " attackerInOwnManager=" + (attackerInOwn ? 1 : 0));
            if (attacker == null) {
                System.out.println("TASK0 FAIL reason=attacker-transformer-not-found");
                return;
            }

            Class<?> attackerType = attacker.type();
            S3Baseline.Result baseline = S3Baseline.acquire(attacker.className(),
                    attacker.codeSource());
            String baselineSource;
            if (baseline.ok()) {
                baselineSource = "applydump-verified sha12=" + baseline.sha12();
            } else {
                String why = baseline.reason();
                byte[] fallback = readFromCodeSource(attackerType,
                        attacker.className(), attacker.codeSource());
                if (fallback == null) {
                    System.out.println("TASK0 FAIL reason=no-baseline:" + why);
                    return;
                }
                baseline = new S3Baseline.Result(true, fallback, attacker.source(), "-",
                        "", "fixture-fallback");
                baselineSource = "code-source-fallback(reason=" + why + ")";
            }
            System.out.println("[fixture-B] baselineSource=" + baselineSource
                    + " bytes=" + baseline.classBytes().length);

            S3QuarantinePatch.Result patch = S3QuarantinePatch.patchTransformReturnNull(
                    baseline.classBytes());
            if (!patch.ok()) {
                System.out.println("TASK0 FAIL reason=patch-reject:" + patch.reason());
                return;
            }
            boolean same = ClassStructure.sameStructure(baseline.classBytes(), patch.patched());
            System.out.println("[fixture-B] patch ok=1 descriptors=" + patch.descriptors()
                    + " structureSame=" + same);
            if (!same) {
                System.out.println("TASK0 FAIL reason=structure-changed");
                return;
            }

            // ---- B: 把 attacker 的 transform 改成 return null ----
            instrumentation.redefineClasses(
                    new ClassDefinition(attackerType, patch.patched()));
            System.out.println("[fixture-B] attacker transform -> return null (redefined)");
            Thread.sleep(1200L);
            int phase2 = readHealth();
            System.out.println("[fixture-phase2] getHealth=" + phase2
                    + (phase2 == 100 ? " attackerNeutralized=1" : " attackerNeutralized=0"));

            // ---- C: 用基线字节还原 ----
            instrumentation.redefineClasses(
                    new ClassDefinition(attackerType, baseline.classBytes()));
            System.out.println("[fixture-C] attacker class restored from baseline");
            Thread.sleep(2000L);
            int phase3 = readHealth();
            System.out.println("[fixture-phase3] getHealth=" + phase3
                    + (phase3 == 1 ? " attackerRestored=1 reversible=1" : " reversible=0"));
            boolean ok = phase2 == 100 && phase3 == 1;
            System.out.println(ok
                    ? "TASK0 RESULT B=FEASIBLE REVERSIBLE=1 NEED_NATIVE_HEAP_ENUM=0"
                    : "TASK0 RESULT B=PARTIAL NEED_NATIVE_HEAP_ENUM=UNKNOWN phase2="
                    + phase2 + " phase3=" + phase3);
        } catch (Throwable t) {
            System.out.println("TASK0 FAIL reason=" + t);
            t.printStackTrace(System.out);
        }
    }

    private static void waitUntilHealth(int expected, long timeoutMs, String phase) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (readHealth() == expected) {
                System.out.println("[fixture-phase1] getHealth=" + expected + " phase=" + phase
                        + " (attacker overwrote the defense injection)");
                return;
            }
            sleep(200L);
        }
        System.out.println("[fixture-phase1] WARN expected " + expected + " not reached");
    }

    private static int readHealth() {
        try {
            Class<?> subject = Class.forName("fixture.Subject");
            Object instance = subject.getDeclaredConstructor().newInstance();
            Method method = subject.getMethod("getHealth");
            return ((Number) method.invoke(instance)).intValue();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static byte[] readFromCodeSource(Class<?> type, String className, CodeSource source) {
        try {
            URL location = source == null ? null : source.getLocation();
            if (location == null || !"file".equalsIgnoreCase(location.getProtocol())) {
                return null;
            }
            Path path = Paths.get(location.toURI());
            String entry = className.replace('.', '/') + ".class";
            if (Files.isDirectory(path)) {
                Path file = path.resolve(entry);
                return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
            }
            try (JarFile jar = new JarFile(path.toFile())) {
                var jarEntry = jar.getJarEntry(entry);
                if (jarEntry == null) {
                    return null;
                }
                try (InputStream in = jar.getInputStream(jarEntry)) {
                    return in.readAllBytes();
                }
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readVariant() {
        try (InputStream in = DefenseAgent.class
                .getResourceAsStream("/s3fixture/defense/Subject.class")) {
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
            return VARIANT;
        }
    }
}
