import cn.autoforged.star_sword_mod_1785589476.agent.ClassStructure;
import cn.autoforged.star_sword_mod_1785589476.agent.ExitBlock;
import cn.autoforged.star_sword_mod_1785589476.agent.ExitBlockScope;
import cn.autoforged.star_sword_mod_1785589476.agent.ExitBlockTransformer;
import cn.autoforged.star_sword_mod_1785589476.client.ExitBlockTakeover;

import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@code exitblock} 的纯 JDK 离线回归：常量池快筛、三条调用识别、常量/变量实参、
 * 内部类/lambda、结构不变、fail-open、豁免与"真的不退出"。
 *
 * <p>测试夹具在 {@code %TEMP%} 里现场编译，不依赖 MC；用自定义类加载器把改写后的字节
 * 真正 define 出来并执行，因此 block 档"进程没有退出"是行为断言，不是看日志猜。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   agent/src/main/java/.../agent/ExitBlock.java ^
 *   agent/src/main/java/.../agent/ExitBlockScope.java ^
 *   agent/src/main/java/.../agent/ExitBlockTransformer.java ^
 *   agent/src/main/java/.../agent/ClassStructure.java ^
 *   agent/src/main/java/.../agent/AgentLog.java ^
 *   tools/ExitBlockTest.java
 * java -cp "build/tools-test;agent/build/libs/star_sword_agent-1.0.0.jar" ExitBlockTest
 * </pre>
 * （发布/验收时把 agent jar 里的 javassist 一起放进 {@code build/tools-test} 即可用
 * {@code java -cp build/tools-test ExitBlockTest}，见证据文档。）
 */
public final class ExitBlockTest {

    private static int checks;
    private static int failures;
    private static String oldPolicyDir;

    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory("ss-exitblock-");
        oldPolicyDir = System.getProperty("star_sword.policy.dir");
        // 隔离宿主仓库旧的 policy.state.tsv，避免 policy.state > -D 优先级影响纯 -D 单测。
        System.setProperty("star_sword.policy.dir", work.resolve("no-state").toString());
        Map<String, byte[]> classes = compileFixtures(work);

        byte[] caller = classes.get("ExitCaller");
        ExitBlockTransformer.Rewrite rewrite = ExitBlockTransformer.rewrite(
                caller, "ExitCaller", "ExitBlockTest$Bridge", ExitBlockTest.class.getClassLoader());
        check("rewrite of a class with exit/halt/destroy call sites succeeds", rewrite != null);
        if (rewrite == null) {
            finish();
            return;
        }
        check("static System.exit is recognized",
                rewrite.calls().contains("System.exit"));
        check("virtual Runtime.halt is recognized",
                rewrite.calls().contains("Runtime.halt"));
        check("ProcessHandle.destroy is recognized",
                rewrite.calls().contains("ProcessHandle.destroy"));
        check("ProcessHandle.destroyForcibly is recognized",
                rewrite.calls().contains("ProcessHandle.destroyForcibly"));
        check("lambda body is rewritten too (>= 6 sites)",
                rewrite.sites().size() >= 6);
        check("rewritten bytes differ from the input",
                !java.util.Arrays.equals(caller, rewrite.bytes()));
        check("rewrite keeps class structure (ClassStructure)",
                ClassStructure.sameStructure(caller, rewrite.bytes()));
        check("rewritten bytes reference the bridge class",
                contains(rewrite.bytes(), "ExitBlockTest$Bridge"));

        // 常量池快筛：命中与不命中。
        check("quick screen hits System.exit",
                ExitBlockTransformer.quickScreen(compileOnly(work, "QuickExit",
                        "public class QuickExit { void f() { System.exit(1); } }")));
        check("quick screen hits Runtime.halt",
                ExitBlockTransformer.quickScreen(compileOnly(work, "QuickHalt",
                        "public class QuickHalt { void f() { Runtime.getRuntime().halt(1); } }")));
        check("quick screen hits ProcessHandle.destroy",
                ExitBlockTransformer.quickScreen(compileOnly(work, "QuickDestroy",
                        "public class QuickDestroy { boolean f() { return ProcessHandle.current().destroy(); } }")));
        byte[] plain = compileOnly(work, "Plain",
                "public class Plain { int f() { return 1; } }");
        check("quick screen misses a plain class", !ExitBlockTransformer.quickScreen(plain));
        check("rewrite of a class without target calls is a no-op",
                ExitBlockTransformer.rewrite(plain, "Plain", "ExitBlockTest$Bridge", null) == null);
        check("malformed bytes fail open",
                ExitBlockTransformer.rewrite(new byte[]{1, 2, 3}, "Bad", "ExitBlockTest$Bridge", null) == null);

        // 归属/豁免。
        ExitBlockScope scope = new ExitBlockScope();
        check("our own package is exempt",
                scope.isExempt("cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks"));
        check("explicit allow-list exempts the fixture package",
                new ExitBlockScope(java.util.List.of("exitfixture."))
                        .isExempt("exitfixture.ExitFixture"));
        check("MC class is official",
                scope.isOfficial("net.minecraft.world.entity.LivingEntity", null, null));
        check("JDK class is official", scope.isOfficial("java.lang.System", null, null));
        check("bootstrap classes are never transformed",
                !scope.shouldTransform("java.lang.System", null, null, null));
        check("third-party class without code source fails open",
                !scope.shouldTransform("com.example.Mod", ExitBlockTest.class.getClassLoader(),
                        null, null));

        // 模式解析（默认 log；scan 已删除，旧值兼容为 log）。
        check("default mode is log", ExitBlock.parse(null) == ExitBlock.Mode.LOG);
        check("legacy scan maps to log", ExitBlock.parse("scan") == ExitBlock.Mode.LOG);
        check("mode log parses", ExitBlock.parse("log") == ExitBlock.Mode.LOG);
        check("mode block parses", ExitBlock.parse("block") == ExitBlock.Mode.BLOCK);
        check("mode off parses", ExitBlock.parse("off") == ExitBlock.Mode.OFF);
        check("unknown mode falls back to log", ExitBlock.parse("nonsense") == ExitBlock.Mode.LOG);

        // scan 档：只读。必须能列出调用点，且**不产生任何字节**（纯函数，不返回字节）。
        java.util.List<String> scanned = ExitBlockTransformer.scanSites(
                caller, ExitBlockTest.class.getClassLoader());
        check("scan finds the same call sites as rewrite would (>= 6)", scanned.size() >= 6);
        check("scan reports System.exit site",
                scanned.stream().anyMatch(s -> s.contains("java.lang.System.exit")));
        check("scan reports Runtime.halt site",
                scanned.stream().anyMatch(s -> s.contains("java.lang.Runtime.halt")));
        check("scan reports ProcessHandle.destroy site",
                scanned.stream().anyMatch(s -> s.contains("destroy")));
        check("scan of a plain class finds nothing",
                ExitBlockTransformer.scanSites(plain, null).isEmpty());
        check("scan of malformed bytes fails open (empty, no throw)",
                ExitBlockTransformer.scanSites(new byte[]{1, 2, 3}, null).isEmpty());
        ExitBlock.resetStats();
        ExitBlock.noteScan("com.example.ExitFixture", 3);
        check("scan counters are separate from rewrite counters",
                ExitBlock.scannedSites() == 3 && ExitBlock.scannedClasses() == 1
                        && ExitBlock.rewrittenClasses() == 0 && ExitBlock.rewrittenSites() == 0);
        ExitBlock.resetStats();

        // 内部类单独改写。
        byte[] inner = classes.get("ExitCaller$Inner");
        ExitBlockTransformer.Rewrite innerRewrite = ExitBlockTransformer.rewrite(
                inner, "ExitCaller$Inner", "ExitBlockTest$Bridge", ExitBlockTest.class.getClassLoader());
        check("inner class is rewritten", innerRewrite != null);
        check("inner class structure is unchanged", innerRewrite != null
                && ClassStructure.sameStructure(inner, innerRewrite.bytes()));

        // 真的不退出：block 档执行改写后的类。
        System.setProperty(ExitBlock.PROP_MODE, "block");
        Bridge.reset();
        ByteLoader loader = new ByteLoader(Map.of(
                "ExitCaller", rewrite.bytes(),
                "ExitCaller$Inner", innerRewrite == null ? inner : innerRewrite.bytes()));
        Class<?> loaded = Class.forName("ExitCaller", true, loader);
        Object instance = loaded.getConstructor().newInstance();
        loaded.getMethod("constExit").invoke(instance);
        check("block: System.exit(1) returned instead of killing the JVM",
                Bridge.exitCalls.get() == 1);
        check("block: constant argument is classified as const",
                Bridge.lastConst && Bridge.lastArg == 1);
        loaded.getMethod("varExit", int.class).invoke(instance, 42);
        check("variable argument is passed at runtime",
                Bridge.exitCalls.get() == 2 && Bridge.lastArg == 42);
        check("variable argument is classified as var", !Bridge.lastConst);
        loaded.getMethod("haltConst").invoke(instance);
        check("block: Runtime.halt returned instead of killing the JVM",
                Bridge.haltCalls.get() == 1 && Bridge.lastArg == 2);
        Object destroyed = loaded.getMethod("destroy").invoke(instance);
        check("block: ProcessHandle.destroy returns false", Boolean.FALSE.equals(destroyed));
        Object forcibly = loaded.getMethod("destroyForcibly").invoke(instance);
        check("block: ProcessHandle.destroyForcibly returns false",
                Boolean.FALSE.equals(forcibly));

        // log 档：字节同样改写，但桥接会执行原调用；这里只验证模式与桥接读取。
        System.setProperty(ExitBlock.PROP_MODE, "log");
        check("bridge observes log mode at runtime", "log".equals(ExitBlock.modeName()));
        System.setProperty(ExitBlock.PROP_MODE, "off");
        check("panic off is observed at runtime", "off".equals(ExitBlock.modeName()));
        System.clearProperty(ExitBlock.PROP_MODE);

        // 二次改写幂等：不再出现新的目标调用点。
        ExitBlockTransformer.Rewrite again = ExitBlockTransformer.rewrite(
                rewrite.bytes(), "ExitCaller", "ExitBlockTest$Bridge", ExitBlockTest.class.getClassLoader());
        check("second rewrite finds no target call (idempotent)", again == null);

        // ===================== 关停接管（任务 0） =====================
        // 来源判据只依赖线程名 + 原版关停阶段，不依赖任何第三方模组标识。
        check("'Render thread' is recognized as the render thread",
                ExitBlockTakeover.isRenderThread("Render thread"));
        check("'Server thread' is not the render thread",
                !ExitBlockTakeover.isRenderThread("Server thread"));
        java.util.List<String> closeFrames = java.util.List.of(
                "net.minecraft.client.Minecraft#close",
                "cn.example.Opponent#onWindowClose",
                "cn.example.Opponent#halt");
        check("halt inside Minecraft.close on the render thread is the exit path",
                ExitBlockTakeover.isExitPath("Render thread", closeFrames, false, true));
        check("direct Minecraft.close (window still open) is still the exit path",
                ExitBlockTakeover.isExitPath("Render thread", closeFrames, false, false));
        check("business halt on the render thread is NOT the exit path",
                !ExitBlockTakeover.isExitPath("Render thread",
                        java.util.List.of("cn.example.Business#tick"), false, true));
        check("Minecraft.close on the server thread is NOT the exit path",
                !ExitBlockTakeover.isExitPath("Server thread", closeFrames, true, false));
        check("runTick + window.shouldClose is the exit path",
                ExitBlockTakeover.isExitPath("Render thread",
                        java.util.List.of("net.minecraft.client.Minecraft#runTick"), true, true));
        check("runTick without window.shouldClose is NOT the exit path",
                !ExitBlockTakeover.isExitPath("Render thread",
                        java.util.List.of("net.minecraft.client.Minecraft#runTick"), false, true));

        // 接管执行：成功 / 异常 / 超时 / 强制失败；本测试绝不退出自身 JVM。
        AtomicInteger shutdownRuns = new AtomicInteger();
        ExitBlockTakeover.Result cleanTakeover = ExitBlockTakeover.execute(
                shutdownRuns::incrementAndGet, 2_000L, false);
        check("takeover clean: outcome is CLEAN", cleanTakeover.outcome()
                == ExitBlockTakeover.Outcome.CLEAN && shutdownRuns.get() == 1);
        check("takeover clean: log has shutdown=clean ok=1 tookMs=",
                cleanTakeover.logLine().startsWith("exitblock.takeover shutdown=clean ok=1 tookMs="));
        ExitBlockTakeover.Result failedTakeover = ExitBlockTakeover.execute(
                () -> { throw new IllegalStateException("boom"); }, 2_000L, false);
        check("takeover exception: outcome FAILED with reason=exception",
                failedTakeover.outcome() == ExitBlockTakeover.Outcome.FAILED
                        && "exception".equals(failedTakeover.reason()));
        check("takeover exception: log is explicit (shutdown=failed)",
                failedTakeover.logLine().contains("shutdown=failed ok=0 reason=exception"));
        ExitBlockTakeover.Result timedOut = ExitBlockTakeover.execute(
                () -> Thread.sleep(5_000L), 100L, false);
        check("takeover timeout: outcome FAILED with reason=timeout",
                timedOut.outcome() == ExitBlockTakeover.Outcome.FAILED
                        && "timeout".equals(timedOut.reason()));
        ExitBlockTakeover.Result forced = ExitBlockTakeover.execute(() -> { }, 2_000L, true);
        check("forced-failure hook: outcome FAILED with reason=forced",
                forced.outcome() == ExitBlockTakeover.Outcome.FAILED
                        && "forced".equals(forced.reason()));

        // 统计只增不减。
        long before = ExitBlock.rewrittenClasses();
        ExitBlock.resetStats();
        check("stats reset works", ExitBlock.rewrittenClasses() == 0);
        check("stats were non-negative before reset", before >= 0);

        finish();
    }

    private static void check(String label, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("  [PASS] " + label);
        } else {
            failures++;
            System.out.println("  [FAIL] " + label);
        }
    }

    private static void finish() {
        if (oldPolicyDir == null) {
            System.clearProperty("star_sword.policy.dir");
        } else {
            System.setProperty("star_sword.policy.dir", oldPolicyDir);
        }
        System.out.println("ExitBlockTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("EXIT BLOCK TEST OK (" + checks + " checks)");
    }

    private static Map<String, byte[]> compileFixtures(Path dir) throws Exception {
        String caller = """
                public class ExitCaller {
                    public void constExit() { System.exit(1); }
                    public void varExit(int code) { System.exit(code); }
                    public void haltConst() { Runtime.getRuntime().halt(2); }
                    public void haltVar(int code) { Runtime.getRuntime().halt(code); }
                    public boolean destroy() { return ProcessHandle.current().destroy(); }
                    public boolean destroyForcibly() { return ProcessHandle.current().destroyForcibly(); }
                    public void plain() { System.out.println("no exit here"); }
                    public void processBuilder() throws Exception { new ProcessBuilder("x").start(); }
                    public Runnable lambda() { return () -> System.exit(3); }
                    public static class Inner { public void run() { System.exit(4); } }
                }
                """;
        Files.writeString(dir.resolve("ExitCaller.java"), caller, StandardCharsets.UTF_8);
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-encoding", "UTF-8", "-d", dir.toString(),
                dir.resolve("ExitCaller.java").toString());
        if (rc != 0) {
            throw new IllegalStateException("fixture compilation failed");
        }
        return Map.of(
                "ExitCaller", Files.readAllBytes(dir.resolve("ExitCaller.class")),
                "ExitCaller$Inner", Files.readAllBytes(dir.resolve("ExitCaller$Inner.class")));
    }

    private static byte[] compileOnly(Path dir, String name, String source) throws Exception {
        Path file = dir.resolve(name + ".java");
        Files.writeString(file, source, StandardCharsets.UTF_8);
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-encoding", "UTF-8", "-d", dir.toString(), file.toString());
        if (rc != 0) {
            throw new IllegalStateException("fixture compilation failed: " + name);
        }
        return Files.readAllBytes(dir.resolve(name + ".class"));
    }

    private static boolean contains(byte[] haystack, String needle) {
        byte[] pattern = needle.getBytes(StandardCharsets.ISO_8859_1);
        outer:
        for (int i = 0; i <= haystack.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (haystack[i + j] != pattern[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private static final class ByteLoader extends ClassLoader {
        private final Map<String, byte[]> definitions;

        ByteLoader(Map<String, byte[]> definitions) {
            super(ExitBlockTest.class.getClassLoader());
            this.definitions = definitions;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] bytes = definitions.get(name);
            if (bytes == null) {
                throw new ClassNotFoundException(name);
            }
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    /** 测试桥接：与 agent 生成代码的签名一致；block 档只记录、不执行原退出。 */
    public static final class Bridge {
        static final AtomicInteger exitCalls = new AtomicInteger();
        static final AtomicInteger haltCalls = new AtomicInteger();
        static volatile int lastArg;
        static volatile boolean lastConst;
        static volatile String lastCall = "";
    
        private Bridge() {
        }
    
        static void reset() {
            exitCalls.set(0);
            haltCalls.set(0);
            lastArg = 0;
            lastConst = false;
            lastCall = "";
        }
    
        public static void onExit(int code, String owner, String method, String call, boolean constArg) {
            exitCalls.incrementAndGet();
            lastArg = code;
            lastConst = constArg;
            lastCall = call;
        }
    
        public static void onHalt(Runtime runtime, int code, String owner, String method, String call,
                                  boolean constArg) {
            haltCalls.incrementAndGet();
            lastArg = code;
            lastConst = constArg;
            lastCall = call;
        }
    
        public static boolean onDestroy(ProcessHandle handle, String owner, String method,
                                        String call, boolean constArg) {
            lastCall = call;
            return false;
        }
    
        public static boolean onDestroyForcibly(ProcessHandle handle, String owner, String method,
                                                String call, boolean constArg) {
            lastCall = call;
            return false;
        }
    }
}
