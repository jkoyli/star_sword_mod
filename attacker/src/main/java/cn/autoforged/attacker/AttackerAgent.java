package cn.autoforged.attacker;

import javassist.ClassPool;
import javassist.CtClass;
import javassist.CtMethod;
import javassist.LoaderClassPath;

import java.io.ByteArrayInputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The hostile agent of the TEST HARNESS.
 *
 * <p>It is installed <em>after</em> our agent (which has already injected its
 * {@code getHealth} guard), registers its own retransform-capable transformer and
 * then keeps re-applying. During a retransformation the JVM hands the initial
 * class file bytes to the first registered transformer and chains each output
 * into the next, so our attacker — registered last — sees the guard-injected
 * bytes and replaces the whole method body. That is how an opposing mod would
 * "win" against us and exactly what our watchdog has to notice and revert.
 *
 * <p>Options (comma separated {@code key=value}):
 * <pre>
 *   target=a.b.C        default net.minecraft.world.entity.LivingEntity
 *   intercept=getHealth default getHealth
 *   descriptor=()F      default ()F
 *   value=1.0           replace: float literal; replaceString: the string literal
 *   reapplySeconds=20   default 20 (0 disables the re-apply thread)
 *   stopAfterSeconds=0  default 0 (0 = never). After N seconds the transformer is
 *                       removed and the target is retransformed once, so the
 *                       original (pre-attack) body comes back. Used by the
 *                       "recover after the attacker leaves" assertion.
 *   mode=replace|nop|replaceString|returnDefault   default replace
 * </pre>
 *
 * <p>{@code replace} rebuilds the method body to {@code return <value>F;};
 * {@code replaceString} to {@code return "<value>";} (must match a String/char
 * sequence return type); {@code returnDefault} to {@code return <default>;}
 * for the descriptor's return type; {@code nop} returns the incoming classfile
 * bytes unchanged — a harmless redefinition that still replaces the currently
 * installed class version (and deoptimises its methods) without changing any
 * method body.
 *
 * <p>Chain order matters for {@code nop}: because our guard agent registers its
 * transformer first, the bytes this transformer receives during a retransform
 * already contain the guard injection, so {@code nop} keeps that injection. Use
 * {@code replace} when the test must actually overwrite the guard.
 *
 * <p>Nothing here ever throws out of {@code transform}: a transformer that
 * throws aborts class loading of the whole game, which would make the harness
 * useless for observing the watchdog.
 */
public final class AttackerAgent {

    private static final String TAG = "[attacker] ";

    private static final String DEFAULT_TARGET = "net.minecraft.world.entity.LivingEntity";
    private static final String DEFAULT_INTERCEPT = "getHealth";
    private static final String DEFAULT_DESCRIPTOR = "()F";
    private static final float DEFAULT_VALUE = 1.0F;
    private static final int DEFAULT_REAPPLY_SECONDS = 20;

    private AttackerAgent() {
    }

    public static void premain(String args, Instrumentation instrumentation) {
        init("premain", args, instrumentation);
    }

    public static void agentmain(String args, Instrumentation instrumentation) {
        init("agentmain", args, instrumentation);
    }

    private static synchronized void init(String source, String args, Instrumentation instrumentation) {
        Map<String, String> options = parse(args);
        String target = valueOrDefault(options, "target", DEFAULT_TARGET);
        String intercept = valueOrDefault(options, "intercept", DEFAULT_INTERCEPT);
        String descriptor = valueOrDefault(options, "descriptor", DEFAULT_DESCRIPTOR);
        String rawValue = valueOrDefault(options, "value", Float.toString(DEFAULT_VALUE));
        int reapplySeconds = parseInt(options.get("reapplySeconds"), DEFAULT_REAPPLY_SECONDS);
        int stopAfterSeconds = Math.max(0, parseInt(options.get("stopAfterSeconds"), 0));
        String stopFile = valueOrDefault(options, "stopFile", "");

        String requestedMode = valueOrDefault(options, "mode", "replace").toLowerCase(Locale.ROOT);
        Mode mode;
        switch (requestedMode) {
            case "nop" -> mode = Mode.NOP;
            case "replace" -> mode = Mode.REPLACE_FLOAT;
            case "replacestring" -> mode = Mode.REPLACE_STRING;
            case "returndefault" -> mode = Mode.RETURN_DEFAULT;
            default -> {
                log("unknown mode=" + requestedMode + ", falling back to replace");
                mode = Mode.REPLACE_FLOAT;
            }
        }

        log("loaded via " + source
                + " | target=" + target
                + " | intercept=" + intercept + descriptor
                + " | value=" + rawValue
                + " | mode=" + mode.label
                + " | reapplySeconds=" + reapplySeconds
                + " | stopAfterSeconds=" + stopAfterSeconds
                + " | stopFile=" + (stopFile.isEmpty() ? "<none>" : stopFile)
                + " | retransformSupported=" + instrumentation.isRetransformClassesSupported());

        Patcher patcher = new Patcher(target, intercept, descriptor, rawValue, mode);
        instrumentation.addTransformer(patcher, /* canRetransform = */ true);

        int applied = apply("initial", instrumentation, patcher);
        if (applied == 0) {
            // Not fatal: the transformer will fire when the class is defined later.
            log("target not loaded yet; the transformer will act on first definition of " + target);
        }

        if (reapplySeconds > 0) {
            startReapplyLoop(instrumentation, patcher, reapplySeconds);
        } else {
            log("re-apply thread disabled (reapplySeconds=" + reapplySeconds + ")");
        }
        if (stopAfterSeconds > 0) {
            startStopThread(instrumentation, patcher, stopAfterSeconds);
        }
        if (!stopFile.isEmpty()) {
            startStopFileThread(instrumentation, patcher, stopFile);
        }
        log("ready");
    }

    /**
     * One application round: retransform every already-loaded class named
     * {@code target}, which re-runs the transformer chain (our guard, then us).
     */
    private static int apply(String reason, Instrumentation instrumentation, Patcher patcher) {
        if (patcher.retired) {
            return 0;
        }
        int applied = 0;
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (!patcher.target.equals(loaded.getName())) {
                continue;
            }
            if (!instrumentation.isModifiableClass(loaded)) {
                log("class " + loaded.getName() + " is not modifiable, skipped");
                continue;
            }
            try {
                instrumentation.retransformClasses(loaded);
                applied++;
                log("applied to " + loaded.getName());
            } catch (Throwable t) {
                log("retransform FAILED for " + loaded.getName() + " (" + reason + "): " + t);
            }
        }
        return applied;
    }

    /**
     * Keeps the hijack alive: every round re-applies on top of whatever the other
     * agent restored in the meantime, so a passing watchdog test proves the
     * watchdog can out-race a persistent attacker.
     */
    private static void startReapplyLoop(Instrumentation instrumentation, Patcher patcher, int intervalSeconds) {
        Thread thread = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(intervalSeconds * 1000L);
                } catch (InterruptedException interrupted) {
                    return;
                }
                if (patcher.retired) {
                    return;
                }
                int applied = apply("reapply", instrumentation, patcher);
                if (applied == 0) {
                    log("re-apply round found no loaded class named " + patcher.target);
                }
            }
        }, "attacker-reapply");
        thread.setDaemon(true);
        thread.start();
        log("re-apply thread started (interval=" + intervalSeconds + "s)");
    }

    /**
     * The "attacker leaves" path of the harness: unregister our transformer and
     * retransform the target once. Because a retransform starts from the original
     * class file bytes and then walks the <em>remaining</em> transformer chain, the
     * victim class goes back to its pre-attack body (our guard transformer, if
     * still registered, re-applies its own injection — that is exactly right).
     */
    private static void startStopThread(Instrumentation instrumentation, Patcher patcher, int stopAfterSeconds) {
        Thread thread = new Thread(() -> {
            try {
                Thread.sleep(stopAfterSeconds * 1000L);
            } catch (InterruptedException interrupted) {
                return;
            }
            retire(instrumentation, patcher, "stopAfterSeconds=" + stopAfterSeconds);
        }, "attacker-stop");
        thread.setDaemon(true);
        thread.start();
        log("stop thread started (stopAfterSeconds=" + stopAfterSeconds + ")");
    }

    /**
     * File-triggered "attacker leaves" path. The harness drops a marker file when
     * it wants the attack to end, which keeps the timing under the harness'
     * control instead of guessing a sleep duration.
     */
    private static void startStopFileThread(Instrumentation instrumentation, Patcher patcher, String stopFile) {
        Thread thread = new Thread(() -> {
            java.nio.file.Path marker;
            try {
                marker = java.nio.file.Paths.get(stopFile);
            } catch (Throwable t) {
                log("stopFile is not a valid path: " + stopFile + " (" + t + ")");
                return;
            }
            while (true) {
                try {
                    if (java.nio.file.Files.exists(marker)) {
                        break;
                    }
                } catch (Throwable ignored) {
                    // unreadable path: keep polling, the harness may create it later
                }
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
            retire(instrumentation, patcher, "stopFile=" + stopFile);
        }, "attacker-stop-file");
        thread.setDaemon(true);
        thread.start();
        log("stop-file watcher started (stopFile=" + stopFile + ")");
    }

    private static void retire(Instrumentation instrumentation, Patcher patcher, String reason) {
        boolean removed;
        try {
            removed = instrumentation.removeTransformer(patcher);
        } catch (Throwable t) {
            log("removeTransformer FAILED: " + t);
            return;
        }
        log("transformer removed (" + reason + ", removed=" + removed
                + "); retransforming " + patcher.target + " to restore the original body");
        // The transformer is already unregistered, so its transform() cannot run
        // any more; retire it only AFTER the restore retransform (apply() refuses
        // to work on a retired patcher, which silently skipped the restore once).
        int restored = apply("restore", instrumentation, patcher);
        patcher.retired = true;
        log("restore round done, retransformed=" + restored
                + " (the class now runs whatever the remaining transformers produce)");
    }

    private static void log(String message) {
        // Always stdout, always tagged: the harness parses this from the game console.
        System.out.println(TAG + message);
    }

    // ------------------------------------------------------------------
    // Options
    // ------------------------------------------------------------------

    private static String valueOrDefault(Map<String, String> options, String key, String fallback) {
        String value = options.get(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static float parseFloat(String value, float fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            float parsed = Float.parseFloat(value.trim());
            if (!Float.isFinite(parsed)) {
                log("value=" + value + " is not finite, using " + fallback);
                return fallback;
            }
            return parsed;
        } catch (Throwable t) {
            log("value=" + value + " is not a float, using " + fallback);
            return fallback;
        }
    }

    private static Map<String, String> parse(String args) {
        Map<String, String> options = new LinkedHashMap<>();
        if (args == null || args.isBlank()) {
            return options;
        }
        for (String entry : args.split(",")) {
            int split = entry.indexOf('=');
            if (split <= 0) {
                continue;
            }
            options.put(entry.substring(0, split).trim(), entry.substring(split + 1).trim());
        }
        return options;
    }

    /** What the rebuilt body should do. */
    private enum Mode {
        REPLACE_FLOAT("replace"),
        NOP("nop"),
        REPLACE_STRING("replaceString"),
        RETURN_DEFAULT("returnDefault");

        final String label;

        Mode(String label) {
            this.label = label;
        }
    }

    // ------------------------------------------------------------------
    // Transformer
    // ------------------------------------------------------------------

    /**
     * Rewrites the configured method of the configured class. Only that one class
     * is touched; everything else returns {@code null} (no change).
     */
    private static final class Patcher implements ClassFileTransformer {

        /** Binary name, e.g. {@code net.minecraft.world.entity.LivingEntity}. */
        private final String target;
        private final String intercept;
        private final String descriptor;
        private final String rawValue;
        private final Mode mode;
        private final float floatValue;

        /** Set once the harness removes this transformer; a stale instance stays inert. */
        private volatile boolean retired;

        /** Body detail is reported once per class; each later round logs only "applied to". */
        private volatile boolean detailLogged;

        /** Rebuild failures are reported once per class to keep the console readable. */
        private volatile boolean failureLogged;

        private Patcher(String target, String intercept, String descriptor, String rawValue, Mode mode) {
            this.target = target;
            this.intercept = intercept;
            this.descriptor = descriptor;
            this.rawValue = rawValue;
            this.mode = mode;
            // Only the float mode parses a float: parsing eagerly made
            // mode=replaceString log a bogus "value=shelved is not a float".
            this.floatValue = mode == Mode.REPLACE_FLOAT ? parseFloat(rawValue, DEFAULT_VALUE) : DEFAULT_VALUE;
        }

        @Override
        public byte[] transform(Module module, ClassLoader loader, String className,
                                Class<?> classBeingRedefined, ProtectionDomain protectionDomain,
                                byte[] classfileBuffer) {
            // The JVM hands over the *internal* name (a/b/C); options use binary
            // names (a.b.C), so normalise before comparing.
            if (className == null || classfileBuffer == null || retired) {
                return null;
            }
            String binaryName = className.replace('/', '.');
            if (!binaryName.equals(target)) {
                return null;
            }
            try {
                if (mode == Mode.NOP) {
                    // Deliberate no-op rewrite: returning the bytes untouched still
                    // consumes this retransformation round (a fresh class version),
                    // which is all the harness needs to observe a redefinition.
                    return classfileBuffer;
                }
                byte[] patched = replaceBody(loader, binaryName, classfileBuffer);
                return patched; // may be null when nothing was replaced
            } catch (Throwable t) {
                log("transform of " + binaryName + " failed, leaving class untouched: " + t);
                return null;
            }
        }

        private byte[] replaceBody(ClassLoader loader, String binaryName, byte[] bytes) throws Exception {
            ClassPool pool = new ClassPool(false);
            if (loader != null) {
                // Only used to resolve super types while compiling the rebuilt body.
                pool.insertClassPath(new LoaderClassPath(loader));
            }
            // Build from the bytes handed to us, NOT from ClassPool.get(name):
            // in a ModLauncher environment the loader answers that lookup with the
            // untransformed (pre-Mixin, pre-guard) class file, which silently drops
            // the methods we are looking at and makes retransformation fail with
            // "attempted to delete a method".
            CtClass ctClass = pool.makeClass(new ByteArrayInputStream(bytes));
            try {
                CtMethod method = findMethod(ctClass, intercept, descriptor);
                if (method == null) {
                    if (!failureLogged) {
                        failureLogged = true;
                        log(binaryName + " has no method " + intercept + descriptor
                                + " (declared methods: " + ctClass.getDeclaredMethods().length + ")");
                        // Print every declared method with a matching descriptor:
                        // the runtime class is SRG-named, so the useful hint is
                        // "the same descriptor exists under m_XXXXX_".
                        StringBuilder candidates = new StringBuilder();
                        for (CtMethod candidate : ctClass.getDeclaredMethods()) {
                            if (candidate.getSignature().equals(descriptor)) {
                                candidates.append(candidates.length() == 0 ? "" : ", ")
                                        .append(candidate.getName());
                            }
                        }
                        log("declared methods with descriptor " + descriptor + ": "
                                + (candidates.length() == 0 ? "<none>" : candidates.toString()));
                        log("hint: wrong intercept/descriptor (SRG vs Mojang name), or the "
                                + "method is inherited from a superclass");
                    }
                    return null;
                }
                String body = bodyFor(method.getReturnType());
                method.setBody(body);
                byte[] patched = ctClass.toBytecode();
                if (!detailLogged) {
                    detailLogged = true;
                    log("rebuilt " + binaryName + "." + intercept + descriptor
                            + " | mode=" + mode.label
                            + " | body=" + body + " | bytes " + bytes.length + " -> " + patched.length);
                }
                return patched;
            } finally {
                ctClass.detach();
            }
        }

        /** Builds a one-line body for the configured mode and the method's return type. */
        private String bodyFor(CtClass returnType) {
            switch (mode) {
                case REPLACE_FLOAT:
                    return "{ return " + Float.toString(floatValue) + "F; }";
                case REPLACE_STRING: {
                    String simple = returnType.getName();
                    if (!"java.lang.String".equals(simple) && !"char".equals(simple)) {
                        log("replaceString requested but return type is " + simple
                                + "; emitting a String literal anyway (the JVM will reject it)");
                    }
                    return "{ return \"" + escapeJavaString(rawValue) + "\"; }";
                }
                case RETURN_DEFAULT:
                    return defaultBodyFor(returnType);
                default:
                    throw new IllegalStateException("unexpected mode " + mode);
            }
        }

        private String defaultBodyFor(CtClass returnType) {
            switch (returnType.getName()) {
                case "void":
                    return "{ }";
                case "boolean":
                case "byte":
                case "char":
                case "short":
                case "int":
                    return "{ return 0; }";
                case "long":
                    return "{ return 0L; }";
                case "float":
                    return "{ return 0.0F; }";
                case "double":
                    return "{ return 0.0D; }";
                default:
                    return "{ return null; }";
            }
        }

        private static CtMethod findMethod(CtClass ctClass, String name, String descriptor) {
            for (CtMethod method : ctClass.getDeclaredMethods()) {
                if (method.getName().equals(name) && method.getSignature().equals(descriptor)) {
                    return method;
                }
            }
            return null;
        }

        /** Minimal Java string-literal escaping for the injected constant. */
        private static String escapeJavaString(String value) {
            StringBuilder builder = new StringBuilder(value.length() + 8);
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                switch (c) {
                    case '\\' -> builder.append("\\\\");
                    case '"' -> builder.append("\\\"");
                    case '\n' -> builder.append("\\n");
                    case '\r' -> builder.append("\\r");
                    case '\t' -> builder.append("\\t");
                    default -> {
                        if (c < 0x20 || c > 0x7e) {
                            builder.append(String.format("\\u%04x", (int) c));
                        } else {
                            builder.append(c);
                        }
                    }
                }
            }
            return builder.toString();
        }
    }
}
