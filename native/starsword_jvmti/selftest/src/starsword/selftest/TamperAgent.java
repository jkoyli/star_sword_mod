package starsword.selftest;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.ProtectionDomain;
import java.util.Arrays;

/**
 * M5 watchdog 反覆盖自测用的 java agent（"篡改者"）。
 *
 * <p>模拟第三方/外部代码绕过 patchDir 直接替换目标类的情况，支持两条覆盖路径：
 * <ul>
 *   <li>{@code mode=retransform}（默认）：向目标 JVM 注册一个 retransformable 的
 *       {@link ClassFileTransformer}，当被重转换的类就是目标类、且传入字节 != 磁盘原始字节
 *       （说明已被补丁改过）时返回磁盘原始字节，把补丁效果"覆盖"回未补丁版本；随后主动
 *       {@code retransformClasses(Class.forName(classDot))} 触发一次重转换。
 *       这条路径一定会经过 ClassFileLoadHook，所以 hook 的 {@code patch.reapply} 回放
 *       当场就能把补丁顶回去。</li>
 *   <li>{@code mode=redefine}：直接用 {@link Instrumentation#redefineClasses} 把目标类
 *       重定义为磁盘原始字节。这条路径在 HotSpot 上是否/何时经过 ClassFileLoadHook 是
 *       运行期事实（本自测就是用来验证它的）：如果 hook 没被触发，补丁会在 redefine 后
 *       <b>短暂失效</b>（目标行为变回原始值），只能等 watchdog 下个周期
 *       {@code RetransformClasses} 触发 hook 回放（{@code patch.reapply}）才恢复。</li>
 * </ul>
 *
 * <p>只篡改<b>一次</b>（one-shot）：无论哪条路径，覆盖完成后不再干预，这样 watchdog
 * 后续的 RetransformClasses 才能按正常路径回放补丁字节。
 *
 * <p>两种加载方式：
 * <ul>
 *   <li>外部 attach（{@code agentmain}，脚本用 TamperAttachMain 触发）：参数就绪后立即执行；</li>
 *   <li>{@code -javaagent} 启动期（{@code premain}）：premain 必须立刻返回（否则目标 main
 *       永远不跑），因此篡改动作放到 daemon 线程，等 marker 文件出现后执行
 *       （脚本在目标打印 RESULT=补丁值之后才写 marker，保证"先补丁、后覆盖"的时序）。</li>
 * </ul>
 *
 * <p>参数格式（分号分隔的 {@code key=value}，class 必须给；大小写不敏感）：
 * <pre>
 *   mode=retransform|redefine
 *   class=&lt;点号类名&gt;                    （必填）
 *   bytes=&lt;覆盖用的 class 文件绝对路径&gt;    （必填；正常=未补丁 class，控制组=补丁后 class）
 *   orig=&lt;同上&gt;                          （bytes 的兼容别名）
 *   marker=&lt;等待文件路径&gt;                （可选；给了就先等这个文件出现再动手）
 *   markerseconds=&lt;等待上限秒&gt;            （可选，默认 30）
 * </pre>
 * 兼容旧格式：{@code <classDot>;<origClassFileAbsPath>}（= mode=retransform、立即执行）。
 *
 * <p>成功打印 {@code TAMPER OK ...}；同时输出到目标 JVM 的 stdout（脚本据此断言）。
 */
public final class TamperAgent {

    private static final long MARKER_POLL_MS = 100L;

    private TamperAgent() {
    }

    /** {@code -javaagent} 启动期入口：必须立刻返回，动作放 daemon 线程等 marker。 */
    public static void premain(final String args, final Instrumentation inst) {
        System.out.println("TAMPER AGENT premain args=" + args);
        System.out.flush();
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    perform("premain", args, inst);
                } catch (Throwable t) {
                    System.out.println("TAMPER AGENT premain failed: " + t);
                    t.printStackTrace(System.out);
                    System.out.flush();
                }
            }
        }, "tamper-agent-worker");
        worker.setDaemon(true);
        worker.start();
    }

    /** JVMTI attach 时由 JVM 调用的入口（外部进程 TamperAttachMain loadAgent）。 */
    public static void agentmain(String args, Instrumentation inst) throws Exception {
        perform("agentmain", args, inst);
    }

    private static void perform(String entry, String args, Instrumentation inst) throws Exception {
        System.out.println("TAMPER AGENT " + entry + " perform args=" + args);
        System.out.flush();

        if (args == null) {
            throw new IllegalArgumentException("missing agent args: mode=..;class=..;orig=..");
        }
        final Spec spec = Spec.parse(args);

        Path orig = Paths.get(spec.origPath);
        if (!Files.isRegularFile(orig)) {
            throw new IllegalStateException("original class file missing: " + spec.origPath);
        }
        final byte[] origBytes = Files.readAllBytes(orig);
        System.out.println("TAMPER AGENT target=" + spec.classDot + " internal=" + spec.internalName
                + " mode=" + spec.mode + " origBytes=" + origBytes.length
                + " redefineSupported=" + inst.isRedefineClassesSupported()
                + " retransformSupported=" + inst.isRetransformClassesSupported());
        System.out.flush();

        if (spec.marker != null) {
            System.out.println("TAMPER AGENT waiting marker=" + spec.marker
                    + " maxSeconds=" + spec.markerSeconds);
            System.out.flush();
            if (!waitForMarker(Paths.get(spec.marker), spec.markerSeconds)) {
                System.out.println("TAMPER AGENT marker timeout, skip tamper");
                System.out.flush();
                return;
            }
            System.out.println("TAMPER AGENT marker seen, start tamper");
            System.out.flush();
        }

        if ("redefine".equals(spec.mode)) {
            doRedefine(spec, origBytes, inst);
        } else {
            doRetransform(spec, origBytes, inst);
        }

        System.out.println("TAMPER OK class=" + spec.classDot + " mode=" + spec.mode);
        System.out.flush();
    }

    /**
     * 覆盖路径 A：redefineClasses（不注册 transformer，直接换类定义）。
     *
     * <p>打印 redefine 前后的目标方法返回值：如果 watchdog/hook 当场回放补丁，前后的值会相同；
     * 如果 hook 没被 redefine 触发，after 会等于原始值（= 覆盖真的生效了）。
     */
    private static void doRedefine(Spec spec, byte[] origBytes, Instrumentation inst) throws Exception {
        Class<?> target = Class.forName(spec.classDot);
        String before = invokeBehavior(target, spec);
        inst.redefineClasses(new ClassDefinition[] { new ClassDefinition(target, origBytes) });
        String after = invokeBehavior(target, spec);
        System.out.println("TAMPER AGENT redefine name=" + spec.internalName
                + " outBytes=" + origBytes.length
                + " behaviorBefore=[" + before + "]"
                + " behaviorAfter=[" + after + "]");
        System.out.flush();
    }

    /** 覆盖路径 B：retransformable transformer 返回原始字节 + retransformClasses 触发。 */
    private static void doRetransform(Spec spec, byte[] origBytes, Instrumentation inst) throws Exception {
        // one-shot：只做一次覆盖，之后不再干预，让 watchdog 的回放路径可见。
        final boolean[] done = new boolean[] { false };

        ClassFileTransformer transformer = new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                if (!spec.internalName.equals(className)) {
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
            Class<?> target = Class.forName(spec.classDot);
            inst.retransformClasses(target);
        } finally {
            inst.removeTransformer(transformer);
        }
    }

    /** 反射调用目标类的 allow()/limit() 以便日志里记录"覆盖是否真的生效"。 */
    private static String invokeBehavior(Class<?> target, Spec spec) {
        try {
            Object allow = target.getMethod("allow").invoke(null);
            Object limit = target.getMethod("limit").invoke(null);
            return "allow=" + allow + " limit=" + limit;
        } catch (Throwable t) {
            return "unavailable(" + t.getClass().getSimpleName() + ")";
        }
    }

    private static boolean waitForMarker(Path marker, int maxSeconds) throws InterruptedException {
        long deadline = System.currentTimeMillis() + maxSeconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(marker)) {
                return true;
            }
            Thread.sleep(MARKER_POLL_MS);
        }
        return false;
    }

    /** 参数解析（key=value 列表；兼容旧格式 classDot;origPath）。 */
    private static final class Spec {
        String mode = "retransform";
        String classDot = "";
        String internalName = "";
        String origPath = "";
        String marker = null;
        int markerSeconds = 30;

        static Spec parse(String args) {
            Spec spec = new Spec();
            String trimmed = args.trim();
            if (trimmed.indexOf('=') < 0) {
                // 旧格式：<classDot>;<origClassFileAbsPath>（= retransform、立即执行）
                int sep = trimmed.indexOf(';');
                if (sep <= 0 || sep >= trimmed.length() - 1) {
                    throw new IllegalArgumentException(
                            "bad agent args (want <classDot>;<origClassFileAbsPath> or mode=..;class=..;orig=..): "
                                    + args);
                }
                spec.mode = "retransform";
                spec.classDot = trimmed.substring(0, sep).trim();
                spec.origPath = trimmed.substring(sep + 1).trim();
                spec.internalName = spec.classDot.replace('.', '/');
                return spec;
            }
            for (String seg : trimmed.split(";")) {
                String s = seg.trim();
                if (s.isEmpty()) {
                    continue;
                }
                int eq = s.indexOf('=');
                if (eq <= 0) {
                    throw new IllegalArgumentException("bad agent arg segment (want key=value): " + s);
                }
                String key = s.substring(0, eq).trim().toLowerCase(java.util.Locale.ROOT);
                String val = s.substring(eq + 1).trim();
                if ("mode".equals(key)) {
                    spec.mode = val.toLowerCase(java.util.Locale.ROOT);
                } else if ("class".equals(key)) {
                    spec.classDot = val;
                } else if ("orig".equals(key) || "bytes".equals(key)) {
                    spec.origPath = val;
                } else if ("marker".equals(key)) {
                    spec.marker = val;
                } else if ("markerseconds".equals(key)) {
                    spec.markerSeconds = Integer.parseInt(val);
                } else {
                    throw new IllegalArgumentException("unknown agent arg key: " + key);
                }
            }
            if (!"retransform".equals(spec.mode) && !"redefine".equals(spec.mode)) {
                throw new IllegalArgumentException("unsupported mode (want retransform|redefine): " + spec.mode);
            }
            if (spec.classDot.isEmpty() || spec.origPath.isEmpty()) {
                throw new IllegalArgumentException("agent args require class=<dot> and orig=<path>: " + args);
            }
            spec.internalName = spec.classDot.replace('.', '/');
            if (spec.marker != null && spec.marker.isEmpty()) {
                spec.marker = null;
            }
            return spec;
        }
    }
}
