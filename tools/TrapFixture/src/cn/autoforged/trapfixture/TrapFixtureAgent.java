package cn.autoforged.trapfixture;

import javassist.ClassPool;
import javassist.CtClass;
import javassist.CtMethod;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/**
 * TrapFixture 的 Java agent 入口：只注入 vanilla {@code Minecraft} 的三个点。
 *
 * <ul>
 *   <li>{@code setScreen(Screen)} HEAD：{@code TrapFixture.onSetScreen(this, $1); return;}
 *       —— 钉住所有换屏；</li>
 *   <li>{@code runTick(Z)} HEAD：{@code TrapFixture.onTick(this);} —— 每 5 tick 再弹一次；</li>
 *   <li>{@code close()} HEAD：{@code TrapFixture.onWindowClose();} —— 关窗 halt。</li>
 * </ul>
 *
 * <p>方法名同时尝试 dev（{@code setScreen}/{@code runTick}/{@code close}）与 SRG
 * （{@code m_91152_}/{@code m_91307_}/{@code m_91383_}），找不到就跳过该点并打印日志。
 */
public final class TrapFixtureAgent {

    public static void premain(String args, Instrumentation instrumentation) {
        TrapFixture.setInstrumentation(instrumentation);
        instrumentation.addTransformer(new Transformer(), true);
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if ("net.minecraft.client.Minecraft".equals(loaded.getName())) {
                try {
                    instrumentation.retransformClasses(loaded);
                } catch (Throwable t) {
                    System.err.println("[trapfixture] retransform failed: " + t);
                }
            }
        }
        System.out.println("[trapfixture] armed (setScreen pin + runTick pop + close halt)");
    }

    public static void agentmain(String args, Instrumentation instrumentation) {
        premain(args, instrumentation);
    }

    private static final java.util.concurrent.atomic.AtomicBoolean injected =
            new java.util.concurrent.atomic.AtomicBoolean();

    private static final class Transformer implements ClassFileTransformer {
        @Override
        public byte[] transform(ClassLoader loader, String className, Class<?> redefined,
                                ProtectionDomain domain, byte[] bytes) {
            if ("net/minecraft/client/renderer/entity/ItemRenderer".equals(className)) {
                return instrumentItemRenderer(bytes);
            }
            if ("cn/autoforged/star_sword_mod_1785589476/client/FakeDeathScreenGuard".equals(className)) {
                return instrumentGuard(bytes);
            }
            if (!"net/minecraft/client/Minecraft".equals(className)) {
                return null;
            }
            try {
                ClassPool pool = ClassPool.getDefault();
                // The fixture agent jar is loaded by the system loader; javassist's
                // default pool does not automatically see it, so the injected call to
                // cn.autoforged.trapfixture.TrapFixture would fail to compile.
                // Append the loader that owns this agent class explicitly.
                pool.insertClassPath(new javassist.ClassClassPath(TrapFixture.class));
                pool.insertClassPath(new javassist.ClassClassPath(TrapFixtureAgent.class));
                CtClass cc = pool.makeClass(new java.io.ByteArrayInputStream(bytes));
                boolean any = false;
                // Inject via reflection instead of a direct static call. javassist's
                // source compiler resolves class names against its pool and, in this
                // shaded/agent setup, mangles a dotted package into cn$autoforged…
                // Reflection only needs java.lang.Class/Class.forName, which javassist
                // always knows; the fixture class name stays a plain string.
                String fixture = "cn.autoforged.trapfixture.TrapFixture";
                CtMethod setScreen = find(cc, "setScreen", "m_91152_",
                        "(Lnet/minecraft/client/gui/screens/Screen;)V");
                if (setScreen != null) {
                    setScreen.insertBefore("{ try { java.lang.Class.forName(\"" + fixture + "\", true, java.lang.ClassLoader.getSystemClassLoader())"
                            + ".getMethod(\"onSetScreen\", new java.lang.Class[]{java.lang.Object.class, java.lang.Object.class})"
                            + ".invoke(null, new java.lang.Object[]{$0, $1}); } catch (java.lang.Throwable t) {} }");
                    any = true;
                }
                // 1.20.1 SRG: runTick(boolean) is m_91383_; close() keeps its name.
                CtMethod runTick = find(cc, "runTick", "m_91383_", "(Z)V");
                if (runTick != null) {
                    runTick.insertBefore("{ try { java.lang.Class.forName(\"" + fixture + "\", true, java.lang.ClassLoader.getSystemClassLoader())"
                            + ".getMethod(\"onTick\", new java.lang.Class[]{java.lang.Object.class})"
                            + ".invoke(null, new java.lang.Object[]{$0}); } catch (java.lang.Throwable t) {} }");
                    // Test-only: re-assert client authority after the client tick's
                    // acceptSyncedRealHealth() (which runs late in runTick), so the
                    // next tick's FakeDeathScreenGuard sees the forced value.
                    runTick.insertAfter("{ try { java.lang.Class.forName(\"" + fixture + "\", true, java.lang.ClassLoader.getSystemClassLoader())"
                            + ".getMethod(\"afterTick\", new java.lang.Class[]{java.lang.Object.class})"
                            + ".invoke(null, new java.lang.Object[]{$0}); } catch (java.lang.Throwable t) {} }");
                    any = true;
                }
                CtMethod close = find(cc, "close", "m_91383_", "()V");
                if (close != null) {
                    close.insertBefore("{ try { java.lang.Class.forName(\"" + fixture + "\", true, java.lang.ClassLoader.getSystemClassLoader())"
                            + ".getMethod(\"onWindowClose\", new java.lang.Class[0])"
                            + ".invoke(null, new java.lang.Object[0]); } catch (java.lang.Throwable t) {} }");
                    any = true;
                }
                if (!any) {
                    System.err.println("[trapfixture] no injection point found");
                    return null;
                }
                if (injected.compareAndSet(false, true)) {
                    System.out.println("[trapfixture] injected setScreen=" + (setScreen != null)
                            + " runTick=" + (runTick != null) + " close=" + (close != null));
                }
                byte[] out = cc.toBytecode();
                cc.detach();
                return out;
            } catch (Throwable t) {
                System.err.println("[trapfixture] transform failed: " + t);
                return null;
            }
        }

        /**
         * Test-only e hook: immediately before the product guard compares
         * authoritative health, re-assert the fixture's forced 0. This closes the
         * race with the server's per-tick real-health sync (which legitimately
         * writes 20 between our runTick hooks).
         */
        private static byte[] instrumentGuard(byte[] bytes) {
            try {
                ClassPool pool = ClassPool.getDefault();
                pool.insertClassPath(new javassist.ClassClassPath(TrapFixture.class));
                CtClass cc = pool.makeClass(new java.io.ByteArrayInputStream(bytes));
                CtMethod tick = null;
                for (CtMethod method : cc.getDeclaredMethods()) {
                    if ("tick".equals(method.getName()) && method.getParameterTypes().length == 1) {
                        tick = method;
                        break;
                    }
                }
                if (tick == null) {
                    cc.detach();
                    return null;
                }
                tick.insertBefore("{ try { java.lang.Class.forName(\"cn.autoforged.trapfixture.TrapFixture\", true, java.lang.ClassLoader.getSystemClassLoader())"
                        + ".getMethod(\"beforeGuard\", new java.lang.Class[]{java.lang.Object.class})"
                        + ".invoke(null, new java.lang.Object[]{$1}); } catch (java.lang.Throwable t) {} }");
                byte[] out = cc.toBytecode();
                cc.detach();
                System.out.println("[trapfixture] guard hook installed");
                return out;
            } catch (Throwable t) {
                System.err.println("[trapfixture] guard transform failed: " + t);
                return null;
            }
        }

        /**
         * 诊断点：ItemRenderer.getModel(ItemStack,...) 的 HEAD。把"这次渲染实际拿到哪个
         * BakedModel、它的 getOverrides() 是不是 null"打到日志里，用于 r285
         * ItemOverrides NPE 的归属对照。只在 -Dtrapfixture.dumpmodels=true 时输出。
         */
        private static byte[] instrumentItemRenderer(byte[] bytes) {
            try {
                ClassPool pool = ClassPool.getDefault();
                pool.insertClassPath(new javassist.ClassClassPath(TrapFixture.class));
                CtClass cc = pool.makeClass(new java.io.ByteArrayInputStream(bytes));
                CtMethod getModel = find(cc, "getModel", "m_174264_",
                        "(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/Level;"
                                + "Lnet/minecraft/world/entity/LivingEntity;I)"
                                + "Lnet/minecraft/client/resources/model/BakedModel;");
                if (getModel == null) {
                    cc.detach();
                    return null;
                }
                getModel.insertBefore("{ try { java.lang.Class.forName(\"cn.autoforged.trapfixture.TrapFixture\", true, java.lang.ClassLoader.getSystemClassLoader())"
                        + ".getMethod(\"noteModel\", new java.lang.Class[]{java.lang.Object.class, java.lang.Object.class})"
                        + ".invoke(null, new java.lang.Object[]{$0, $1}); } catch (java.lang.Throwable t) {} }");
                byte[] out = cc.toBytecode();
                cc.detach();
                return out;
            } catch (Throwable t) {
                System.err.println("[trapfixture] itemrenderer transform failed: " + t);
                return null;
            }
        }

        private static CtMethod find(CtClass cc, String devName, String srgName, String desc) {
            for (String name : new String[]{devName, srgName}) {
                try {
                    return cc.getMethod(name, desc);
                } catch (Throwable ignored) {
                    // try next
                }
            }
            return null;
        }
    }
}
