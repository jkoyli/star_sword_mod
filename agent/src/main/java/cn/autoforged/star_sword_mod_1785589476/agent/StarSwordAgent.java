package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.File;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Agent entry point, reachable both ways:
 * <ul>
 *   <li>{@code premain} – {@code -javaagent:star_sword_agent.jar=...} (standalone tests)</li>
 *   <li>{@code agentmain} – {@code VirtualMachine.loadAgent} from the helper process
 *       (how the mod installs it at runtime)</li>
 * </ul>
 *
 * <p>Options (comma separated, {@code key=value}):
 * <pre>
 *   mode=bridge|probe|guard|patch|native   default bridge (the real method-layer guards)
 *                                   patch  = install ONLY the patchDir transformer
 *                                   native = install ONLY patchDir + nativeattach (no java guards)
 *   targets=a.b.C,d.e.F       default net.minecraft.world.entity.LivingEntity
 *   mapping=C:/path/x.tsrg    offline named->SRG table; falls back to built-ins
 *   patchdir=C:/path/dir      offline patch directory (manifest.tsv + classes/), see
 *                             {@link PatchDirTransformer}; matched classes are replaced at class
 *                             load. May be combined with bridge/probe/guard: the patchDir
 *                             transformer is then registered first.
 *   nativeattach=auto|off|<dll path>   spawn the attach helper at premain so the native (JVMTI)
 *                             agent is loaded before any framework/mod class; see
 *                             {@link NativeEarlyAttach}. Default: off (option absent).
 *   libOptions=<one native option>     single native agent option for nativeattach; multi-option
 *                             strings belong in config/star_sword/agent.properties.
 * </pre>
 */
public final class StarSwordAgent {

    private StarSwordAgent() {
    }

    /** Bridge class the generated code calls; also polled for the tamper signal. */
    private static final String BRIDGE_CLASS = "cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks";

    /**
     * 模组侧的"运行期类枚举"桥接类。
     *
     * <p><b>只存在于主 jar，agent jar 里没有同名类</b>——agent jar 由 system 类加载器加载、
     * 模组由 ModLauncher 的 GAME 层加载，同名类会是两份互不相通的静态状态；如果 agent jar 里
     * 也放了它，{@link #modClassLoaders} 可能拿到空壳那一份。这里是它全限定名的唯一来源。
     */
    private static final String MOD_INSTRUMENTATION_CLASS =
            "cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation";

    /** 模组包前缀：用于从"已加载类"里反查模组类加载器。 */
    private static final String MOD_PACKAGE_PREFIX = "cn.autoforged.star_sword_mod_1785589476.";

    /**
     * 优先用这些"一定在主 jar 里"的类定位模组类加载器（按顺序尝试）。
     *
     * <p>为什么要锚点而不是"随便一个模组类"：模组 jar 与 agent jar 共用同一个包名，
     * agent 自己的 {@code StarSwordAgent} 也匹配包前缀、但它在 system 类加载器上，
     * 看不到模组 jar，拿它当锚点会白白多失败一次。
     */
    private static final String[] MOD_ANCHOR_CLASSES = {
            "cn.autoforged.star_sword_mod_1785589476.StarSwordMod",
            "cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks",
            "cn.autoforged.star_sword_mod_1785589476.discovery.LoadedClassProvider"
    };

    /** 桥接是否已成功安装（安装后不再重复枚举类清单）。 */
    private static volatile boolean modBridgeInstalled;

    /** 桥接安装尝试次数：只用于日志限频。 */
    private static int modBridgeAttempts;

    /** Upper bound for a single watchdog round; the remainder of the round is deferred. */
    private static final long ROUND_BUDGET_NANOS = 3_000_000_000L;

    /** Backoff cap for the quiet period. */
    private static final int MAX_INTERVAL_SECONDS = 120;

    public static void premain(String args, Instrumentation instrumentation) {
        init("premain", args, instrumentation);
    }

    public static void agentmain(String args, Instrumentation instrumentation) {
        init("agentmain", args, instrumentation);
    }

    /** 默认模式：{@code bridge}（真正注入防御）。只有显式 {@code mode=probe} 才退化成只读诊断。 */
    static final String DEFAULT_MODE = "bridge";

    /** {@code mode=patch}：只安装 patchDir 变换器，不装方法层守卫（纯加载期字节替换）。 */
    static final String PATCH_MODE = "patch";

    /** {@code mode=native}：不装 java 方法层守卫；nativeattach（缺省 auto）与 patchdir 仍可用。 */
    static final String NATIVE_MODE = "native";

    private static synchronized void init(String source, String args, Instrumentation instrumentation) {
        Map<String, String> options = parse(args);
        String requestedMode = options.getOrDefault("mode", DEFAULT_MODE).trim();
        boolean patchOnly = PATCH_MODE.equalsIgnoreCase(requestedMode);
        boolean nativeOnly = NATIVE_MODE.equalsIgnoreCase(requestedMode);
        boolean skipGuard = patchOnly || nativeOnly;
        GuardTransformer.Mode mode = null;
        if (!skipGuard) {
            try {
                mode = GuardTransformer.Mode.valueOf(requestedMode.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                // 写错模式名时也走 bridge：默认必须是“防”，而不是静默不防。
                AgentLog.warn("unknown mode '" + options.get("mode") + "', falling back to " + DEFAULT_MODE);
                mode = GuardTransformer.Mode.BRIDGE;
            }
        }
        Set<String> targets = new LinkedHashSet<>();
        if (!skipGuard) {
            String requestedTargets = options.get("targets");
            if (requestedTargets == null || requestedTargets.isBlank()) {
                targets.addAll(GuardTransformer.defaultTargets());
            } else {
                for (String target : requestedTargets.split(",")) {
                    String trimmed = target.trim();
                    if (!trimmed.isEmpty()) {
                        targets.add(trimmed);
                    }
                }
            }
        }

        // native 早附加：与 mode 正交（bridge/probe/guard/patch/native 都可以带它）。
        // 放在 patchdir 之前，让 helper 尽早开始 attach；不传 nativeattach 时这里什么都不做。
        // mode=native 未显式给 nativeattach 时默认 auto（"只做 native 早附加"）。
        String nativeAttach = options.get("nativeattach");
        if (nativeOnly && (nativeAttach == null || nativeAttach.isBlank())) {
            nativeAttach = "auto";
        }
        NativeEarlyAttach.startIfRequested(nativeAttach, options.get("libOptions"));

        // 加载期补丁：必须在 GuardTransformer 之前注册，这样同一个类若两边都命中，
        // patchDir 的整类替换先生效。premain 时这里早于任何应用类加载，是"预防"而非"事后恢复"。
        PatchDirTransformer.LoadResult patchDir = PatchDirTransformer.load(options.get("patchdir"));
        if (patchDir.transformer() != null) {
            instrumentation.addTransformer(patchDir.transformer(), true);
        }

        String modeLabel = patchOnly ? PATCH_MODE.toUpperCase(Locale.ROOT)
                : nativeOnly ? NATIVE_MODE.toUpperCase(Locale.ROOT) : mode.name();
        AgentLog.info("loaded via " + source
                + " | mode=" + modeLabel
                + " | targets=" + targets
                // Kept as a log line on purpose: HotSpot has supported retransformation
                // since Java 6, so this is diagnostics, not a meaningful POC gate.
                + " | retransformSupported=" + instrumentation.isRetransformClassesSupported()
                + " | redefineSupported=" + instrumentation.isRedefineClassesSupported()
                + " | patchEntries=" + patchDir.entries());

        if (skipGuard) {
            // 无 java 守卫模式（patch / native）：只做加载期替换与 native 早附加，
            // 不建规则表、不 retransform 守卫目标、不装 watchdog。
            int retransformed = patchDir.transformer() == null
                    ? 0 : patchDir.transformer().retransformLoaded(instrumentation);
            AgentLog.info("ready (" + (patchOnly ? "patch-only" : "native-only")
                    + ", patchEntries=" + patchDir.entries()
                    + ", retransformed=" + retransformed + ")");
            return;
        }

        MappingTable mapping;
        String mappingPath = options.get("mapping");
        String mappingSource;
        if (mappingPath != null && !mappingPath.isBlank()) {
            mapping = MappingTable.load(new File(mappingPath));
            mappingSource = "file(" + mappingPath + ")";
        } else {
            mapping = MappingTable.fallback();
            mappingSource = "builtin-fallback";
        }
        // 这一行必须显式打出来：生产环境没有 tsrg，走的是内置表；内置表一旦与真实 SRG 漂移，
        // 规则会在对账里表现为"方法不存在"，只看对账分不清"类里真没有"还是"名字写错了"。
        AgentLog.infoAlways("mapping=" + mappingSource + " classes=" + mapping.size());

        GuardTransformer transformer = new GuardTransformer(mode, targets, mapping);
        instrumentation.addTransformer(transformer, true);

        int retransformed = 0;
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (!targets.contains(loaded.getName())) {
                continue;
            }
            if (!instrumentation.isModifiableClass(loaded)) {
                AgentLog.warn("class " + loaded.getName() + " is not modifiable, skipped");
                continue;
            }
            try {
                instrumentation.retransformClasses(loaded);
                retransformed++;
                AgentLog.info("retransformed already-loaded " + loaded.getName()
                        + " (loader=" + loaded.getClassLoader() + ")");
            } catch (Throwable t) {
                AgentLog.warn("retransform failed for " + loaded.getName(), t);
                // 单类降级：失败只剔除这一个类的若干条注入，其它类与 watchdog 后续轮次不受影响。
                if (isolateFailure(loaded, instrumentation, transformer)) {
                    retransformed++;
                }
            }
        }
        // 组合模式（bridge/probe/guard + patchdir）：守卫目标之外的 patchDir 类如果已经加载，
        // 这里补一次 retransform；premain 场景下集合为空，等价于无操作。
        if (patchDir.transformer() != null) {
            patchDir.transformer().retransformLoaded(instrumentation);
        }
        if (retransformed == 0) {
            AgentLog.info("no target class loaded yet; the transformer will act when it is defined");
        }
        AgentLog.info("ready (retransformed=" + retransformed + ")");
        // 通知 mod 侧：方法层已就绪，避免 AgentStatus 在未附加时误报降级。
        bridgeCall(instrumentation, targets, "reportAttached", new Class<?>[0], new Object[0]);
        // 再上报模式：probe / guard 下我们没注入任何防御方法，钩子计数本来就不会增长，
        // mod 侧需要这个事实才能不把它误判成 DEGRADED（见 AgentHooks.methodLayerInjects）。
        bridgeCall(instrumentation, targets, "reportMode",
                new Class<?>[]{String.class}, new Object[]{mode.name()});
        reportAppliedInjections(instrumentation, targets, transformer);
        // P2 静态根扫描的前提：把 Instrumentation 交给模组侧（LoadedClassProvider 靠它拿已加载类清单）。
        // 正常 attach 路径下模组类此刻已加载，一次就能成功；若还没加载（-javaagent / premain 或极早 attach），
        // 由 watchdog 每轮重试，这里绝不死等。
        installModBridge(instrumentation);
        // 方法层就绪后再打一行对账横幅，`/starsword agent status` 展示的是同一份数据。

        int watchdogSeconds = parseInt(options.getOrDefault("watchdog", "15"), 15);
        if (watchdogSeconds > 0) {
            startWatchdog(instrumentation, transformer, targets, watchdogSeconds, mode, mapping);
        } else {
            AgentLog.info("watchdog disabled");
        }
    }

    /**
     * 单类降级：一个类失败不影响其它类，也不改写整张注入表。
     *
     * <p>顺序由细到粗——先逐条剔除定位（找到那一条坏的，其余全部保住），再退到“去掉 BODY”，
     * 再退到“只留 {@code getHealth} HEAD”，最后整体放弃、让这个类保持原样。粗粒度放在后面：
     * 它们一次性丢掉整个类的多数注入，只有在逐条定位也救不回来时才值得付这个代价。
     *
     * @return 该类的降级重试是否最终成功（成功即“这个类仍被改写”）
     */
    private static boolean isolateFailure(Class<?> loaded, Instrumentation instrumentation,
                                          GuardTransformer transformer) {
        String name = loaded.getName();
        int configured = transformer.ruleIdsFor(name).size();
        if (configured == 0) {
            AgentLog.warn("  no rules configured for " + name + ", nothing to degrade");
            return false;
        }

        // 1) 逐条试探：把问题定位到单条规则，其余保住（对应旧实现“一条坏注入拖垮整类”）。
        for (String ruleId : transformer.ruleIdsFor(name)) {
            if (transformer.suppressedFor(name).contains(ruleId)) {
                continue;
            }
            Set<String> snapshot = new HashSet<>(transformer.suppressedFor(name));
            if (transformer.suppress(name, ruleId) && retransform(loaded, instrumentation)) {
                AgentLog.infoAlways("degraded " + name + ": dropped rule " + ruleId
                        + ", remaining=" + remaining(transformer, name) + "/" + configured);
                return true;
            }
            transformer.restore(name, snapshot);
        }

        // 2) 粗粒度兜底：BODY 最容易在带分支 / try-catch 的方法上产出非法字节码。
        if (transformer.suppressAllBodies(name) && retransform(loaded, instrumentation)) {
            AgentLog.infoAlways("degraded " + name + ": dropped BODY injections, remaining="
                    + remaining(transformer, name) + "/" + configured);
            return true;
        }
        // 3) 最小可用补丁。
        if (transformer.keepOnlyGetHealthHead(name) && retransform(loaded, instrumentation)) {
            AgentLog.infoAlways("degraded " + name + ": kept getHealth HEAD only, remaining="
                    + remaining(transformer, name) + "/" + configured);
            return true;
        }
        // 4) 放弃：类保持原样，比装上一半更安全。
        transformer.suppressAll(name);
        AgentLog.warn("every injection failed on " + name
                + "; the class is left untouched and will not be retried");
        return false;
    }

    private static int remaining(GuardTransformer transformer, String name) {
        return transformer.ruleIdsFor(name).size() - transformer.suppressedFor(name).size();
    }

    /** 只重新变换这一个类；失败不抛，交由调用方继续降级。 */
    private static boolean retransform(Class<?> loaded, Instrumentation instrumentation) {
        try {
            instrumentation.retransformClasses(loaded);
            return true;
        } catch (Throwable t) {
            AgentLog.warn("  retry failed for " + loaded.getName() + ": " + t);
            return false;
        }
    }

    /**
     * 把“哪些入口真的被 agent 接管”同步给 mod 侧。
     *
     * <p>Mixin 侧的兜底（例如 {@code setHealth} 入参归一）靠它让路：只有当 agent 的注入确实
     * 生效时才跳过自己，否则两次过滤会让写入计数翻倍。
     */
    private static void reportAppliedInjections(Instrumentation instrumentation, Set<String> targets,
                                                GuardTransformer transformer) {
        Set<String> applied = GuardTransformer.appliedKeys();
        Set<String> suppressed = transformer.suppressedKeys();
        Set<String> notApplicable = GuardTransformer.notApplicableKeys();
        bridgeCall(instrumentation, targets, "reportInjectionState",
                new Class<?>[]{String[].class, String[].class, String[].class, int.class},
                new Object[]{applied.toArray(new String[0]),
                        suppressed.toArray(new String[0]),
                        notApplicable.toArray(new String[0]),
                        transformer.declaredCount()});
    }

    /**
     * Counter-measure against another agent re-defining our classes after us.
     *
     * <p><b>Why a behavioural probe instead of a byte fingerprint.</b> A byte fingerprint catches
     * only one of the two ways we can be overwritten. A retransform starts from the last
     * {@code defineClass} or the last {@code redefineClasses} bytes
     * ({@code ClassFileTransformer}), so an opponent that installs its version through
     * {@code redefineClasses} changes the baseline and is visible to a hash, while an opponent
     * that rewrites the method body on the transformer chain leaves the baseline untouched and is
     * invisible to one. The mod-side bridge therefore exposes {@code AgentHooks.hookCallCount()};
     * if that counter stops advancing between rounds while it previously advanced, our injected
     * call is demonstrably not running any more, whichever path removed it. That only costs a
     * reflective read, no redefinition.
     *
     * <p><b>Cost control.</b> A round is still a full re-application (retransform is the only
     * way to restore), but it is bounded twice: a per-round time budget aborts the remainder of
     * the round, and a quiet period doubles the interval (up to {@link #MAX_INTERVAL_SECONDS})
     * as long as no tamper is detected. A tamper, or a skipped round, resets the interval to the
     * configured base.
     */
    private static void startWatchdog(Instrumentation instrumentation, GuardTransformer transformer,
                                      Set<String> targets, int baseIntervalSeconds,
                                      GuardTransformer.Mode mode, MappingTable mapping) {
        Thread thread = new Thread(() -> {
            GuardTransformer active = transformer;
            int interval = baseIntervalSeconds;
            long previousHookCalls = -1L;
            int stalledRounds = 0;
            while (true) {
                try {
                    Thread.sleep(interval * 1000L);
                } catch (InterruptedException interrupted) {
                    return;
                }
                long roundStart = System.nanoTime();

                // 每轮都试一次运行期类枚举桥接：premain / 极早 attach 时模组类可能还没加载，
                // 一旦成功 modBridgeInstalled 置位，后续轮次只做一次 volatile 读，开销可忽略。
                installModBridge(instrumentation);

                long hookCalls = readHookCounter(instrumentation, targets);
                boolean advancing = hookCalls < 0 || previousHookCalls < 0 || hookCalls > previousHookCalls;
                stalledRounds = advancing ? 0 : stalledRounds + 1;
                boolean tampered = stalledRounds >= 2;
                if (tampered) {
                    AgentLog.infoAlways("[tamper] hook counter stalled at " + hookCalls
                            + " for " + stalledRounds + " round(s) -> re-applying");
                }
                previousHookCalls = hookCalls;
                if (tampered) {
                    bridgeCall(instrumentation, targets, "reportTamper",
                            new Class<?>[]{long.class}, new Object[]{(long) stalledRounds});
                }

                int applied = 0;
                int skipped = 0;
                AgentLog.setQuiet(true);
                try {
                    if (tampered) {
                        // JVMTI runs retransform-capable transformers in registration order and
                        // the last one wins. An attacker that registered after us therefore
                        // overwrites our injection inside the very same retransform pass.
                        // Re-adding the *same* instance turned out not to move it to the end in
                        // practice, so a fresh instance is registered: even if removing the old
                        // one fails, the new one is guaranteed to sit at the tail of the chain.
                        boolean removed = instrumentation.removeTransformer(active);
                        active = new GuardTransformer(mode, targets, mapping);
                        instrumentation.addTransformer(active, true);
                        AgentLog.infoAlways("[tamper] transformer re-registered to run last (removed="
                                + removed + ")");
                    }
                    for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
                        if (!targets.contains(loaded.getName())
                                || !instrumentation.isModifiableClass(loaded)) {
                            continue;
                        }
                        if (System.nanoTime() - roundStart > ROUND_BUDGET_NANOS) {
                            skipped++;
                            continue;
                        }
                        try {
                            instrumentation.retransformClasses(loaded);
                            applied++;
                        } catch (Throwable ignored) {
                            // a busy or unmodifiable class is simply retried next round
                        }
                    }
                } finally {
                    AgentLog.setQuiet(false);
                }

                long tookMillis = (System.nanoTime() - roundStart) / 1_000_000L;
                // Only warn when the budget actually cut the round short: a full six-class round
                // naturally costs ~0.5s, and warning on that alone is pure noise.
                if (skipped > 0) {
                    AgentLog.warn("watchdog round hit its budget: took=" + tookMillis
                            + "ms skipped=" + skipped);
                }
                AgentLog.infoAlways("watchdog round: applied=" + applied + " skipped=" + skipped
                        + " took=" + tookMillis + "ms hookCalls=" + hookCalls
                        + " interval=" + interval + "s" + (tampered ? " (tamper)" : ""));
                bridgeCall(instrumentation, targets, "reportReplay",
                        new Class<?>[]{int.class, long.class},
                        new Object[]{applied, tookMillis});
                // 每轮都重新对账一次：降级/重放之后，mod 侧的“哪些入口由 agent 接管”必须跟着变。
                reportAppliedInjections(instrumentation, targets, active);

                interval = (tampered || skipped > 0)
                        ? baseIntervalSeconds
                        : Math.min(interval * 2, MAX_INTERVAL_SECONDS);
            }
        }, "ss-agent-watchdog");
        thread.setDaemon(true);
        thread.start();
        AgentLog.infoAlways("watchdog started (base interval=" + baseIntervalSeconds + "s, max "
                + MAX_INTERVAL_SECONDS + "s, round budget "
                + (ROUND_BUDGET_NANOS / 1_000_000L) + "ms)");
    }

    /** Reflective read of {@code AgentHooks.hookCallCount()} through a target class's loader. */
    private static long readHookCounter(Instrumentation instrumentation, Set<String> targets) {
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (!targets.contains(loaded.getName())) {
                continue;
            }
            try {
                Class<?> hooks = Class.forName(BRIDGE_CLASS, false, loaded.getClassLoader());
                Object value = hooks.getMethod("hookCallCount").invoke(null);
                return value instanceof Long count ? count : -1L;
            } catch (Throwable ignored) {
                // fall through and try another loader
            }
        }
        return -1L;
    }

    /**
     * Best-effort reflective call into the mod-side bridge, so the agent can report its own
     * state (tamper / replay) for {@code /starsword agent status} and the in-game notice.
     */
    private static void bridgeCall(Instrumentation instrumentation, Set<String> targets,
                                   String method, Class<?>[] types, Object[] args) {
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (!targets.contains(loaded.getName())) {
                continue;
            }
            try {
                Class<?> hooks = Class.forName(BRIDGE_CLASS, false, loaded.getClassLoader());
                hooks.getMethod(method, types).invoke(null, args);
                return;
            } catch (Throwable ignored) {
                // the mod may not be initialised yet; reporting is best-effort
            }
        }
    }

    /**
     * 把 {@link Instrumentation} 交给模组侧的 {@code AgentInstrumentation}，让
     * {@code LoadedClassProvider} 能枚举已加载类（P2 静态根扫描的前提）。
     *
     * <p><b>为什么不能直接引用模组类</b>：agent jar 由 system 类加载器加载、模组由 ModLauncher 的
     * GAME 层加载，agent 代码 import 模组类要么编译期就拿不到（本模块不依赖主 jar），要么运行期
     * 解析到错误的一份。所以只能"扫描已加载类 → 找到模组类加载器 → 反射 Class.forName + invoke"。
     *
     * <p><b>为什么参数用 Object 传</b>：模组侧桥接类的主 jar 位于模块层，模块默认不读
     * {@code java.instrument}；它的 {@code install} 形参故意声明为 {@code Object}，由模组侧自己反射
     * 调 {@code getAllLoadedClasses()}。agent 这边传真实 {@link Instrumentation} 实例即可。
     *
     * <p><b>重试策略</b>：{@code init()} 里试一次，之后由 {@link #startWatchdog} 的每一轮重试，直到
     * 成功或 agent 生命周期结束；每次重试都要枚举一遍类清单，所以失败时自带日志限频，且成功一次后
     * 永久短路（{@link #modBridgeInstalled}）。绝不在启动路径上死循环/阻塞。
     *
     * @return 本次调用后桥接是否已可用
     */
    private static synchronized boolean installModBridge(Instrumentation instrumentation) {
        if (modBridgeInstalled) {
            return true;
        }
        modBridgeAttempts++;
        try {
            for (ClassLoader loader : modClassLoaders(instrumentation)) {
                try {
                    // initialize=true：保证桥接类的静态字段在模组侧完成初始化。
                    Class<?> bridge = Class.forName(MOD_INSTRUMENTATION_CLASS, true, loader);
                    Method install = bridge.getMethod("install", Object.class);
                    install.invoke(null, instrumentation);
                    Object available = bridge.getMethod("available").invoke(null);
                    if (Boolean.TRUE.equals(available)) {
                        modBridgeInstalled = true;
                        AgentLog.infoAlways("runtime class enumeration bridge installed"
                                + " (attempt=" + modBridgeAttempts + ", loader=" + loader + ")");
                        return true;
                    }
                } catch (Throwable ignored) {
                    // 这个加载器看不到模组桥接类（或版本不匹配）：换下一个加载器继续试。
                }
            }
            // 失败日志限频：前 3 次必打，之后每 10 次一行，避免 watchdog 长时间刷屏。
            if (modBridgeAttempts <= 3 || modBridgeAttempts % 10 == 0) {
                AgentLog.info("runtime class enumeration bridge not installed yet (attempt="
                        + modBridgeAttempts + "); mod classes not loaded yet, retrying in watchdog");
            }
        } catch (Throwable t) {
            AgentLog.warn("runtime class enumeration bridge install failed", t);
        }
        return false;
    }

    /**
     * 找出"可能加载了模组桥接类"的类加载器：从已加载类里挑模组包下的类，锚点类所在加载器排最前。
     *
     * <p>锚点（{@link #MOD_ANCHOR_CLASSES}）优先：agent jar 自己也有同包名的类（{@code StarSwordAgent}
     * 等），但它们由 system 类加载器加载，看不到模组 jar；把锚点排前面可以少走弯路。
     */
    private static List<ClassLoader> modClassLoaders(Instrumentation instrumentation) {
        List<ClassLoader> ordered = new ArrayList<>();
        ClassLoader anchor = null;
        Set<ClassLoader> all = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            String name;
            try {
                name = loaded.getName();
            } catch (Throwable ignored) {
                continue;
            }
            if (name == null || !name.startsWith(MOD_PACKAGE_PREFIX)) {
                continue;
            }
            ClassLoader loader = loaded.getClassLoader();
            if (loader == null) {
                continue;
            }
            if (anchor == null && isModAnchor(name)) {
                anchor = loader;
            }
            all.add(loader);
        }
        if (anchor != null) {
            ordered.add(anchor);
        }
        for (ClassLoader loader : all) {
            if (loader != anchor) {
                ordered.add(loader);
            }
        }
        return ordered;
    }

    /** 该类名是否是"一定在主 jar 里"的锚点类。 */
    private static boolean isModAnchor(String className) {
        for (String anchor : MOD_ANCHOR_CLASSES) {
            if (anchor.equals(className)) {
                return true;
            }
        }
        return false;
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Throwable t) {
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
}
