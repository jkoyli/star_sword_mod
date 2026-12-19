package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.File;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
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
 *   watchdog=<s>              method-layer repair interval in seconds; 0 = off (default 15)
 *   watchdogprobe=<ms>        cheap probe period in milliseconds (default 1500, range 200..60000);
 *                             0 = probe at the repair interval (the old single-period behaviour)
 *   watchdogprobe.active=<ms> probe period while demand is active (default 500, range 200..watchdogprobe);
 *                             ignored when watchdogprobe=0
 *   demandwindow=<ms>         demand window: two ADVANCING samples within it are required to
 *                             consider the hook "in demand" (default 120000; 0 = legacy `armed`
 *                             semantics, only for reverse validation)
 *   reclaimmax=<n>            max number of tail-environment reclaim attempts per process
 *                             (default 3; 0 = never reclaim)
 *   tickgatetimeoutms=<ms>    no-tick-advance repair gate timeout before degrading to allow
 *                             repairs (default 60000; <=0 disables the degradation)
 *   exitblock=off|scan|log|block   JVM exit-call neutralisation for third-party mod classes
 *                             (default log: records and rewrites; block neutralises;
 *                             log: rewrite + record then run the original exit; block: record
 *                             and suppress; off: panic, no transformer)
 *   exitblock.allow=<prefix>  extra exempt package prefixes (test fixtures only)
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

    /** 初始装载时传入的 {@code mapping=} 路径；reclaim helper 要带同一张表。 */
    private static volatile String mappingOption;

    /** 是否已成功附加过"链尾 reclaim 环境"（之后再修复只需 arm + retransform）。 */
    private static volatile boolean reclaimEnvInstalled;

    /**
     * reclaim 环境的生效窗口（{@link System#nanoTime()}）。
     *
     * <p>为什么不是常驻生效：常驻会把对手**每一次** retransform 都顺手治好，钩子不再停滞，
     * watchdog 就观测不到"持续覆盖"（S4 实测：第二次 tamper 消失）。只在 watchdog 决定修复时
     * 打开一个短窗口，修复结束自动失效——这样"谁在改字节"仍然可观测，退避/告警语义不变。
     */
    private static volatile long reclaimArmedUntilNanos;

    private static void armReclaim(long millis) {
        reclaimArmedUntilNanos = System.nanoTime() + millis * 1_000_000L;
    }

    private static boolean reclaimArmed() {
        return System.nanoTime() < reclaimArmedUntilNanos;
    }

    /**
     * 探针用的桥接句柄缓存：{@code AgentHooks} 的 {@link Class} 与两个 {@link Method}
     * 按<b>类加载器</b>缓存。
     *
     * <p>为什么要缓存：旧探针每个周期都 {@code getAllLoadedClasses()} 全量枚举 + {@code Class.forName}
     * + 两次 {@code getMethod}。探针从 1500ms 提速到 500ms 后，枚举成为主要成本；缓存命中后
     * 稳态每探针只剩两次 {@code Method.invoke}（hook/tick 两个计数），不再枚举。
     *
     * <p><b>失效条件</b>：
     * <ul>
     *   <li>反射调用抛异常（例如目标类被换 loader 重新加载、桥接方法被删除/改名、模块访问被改）——
     *       清空缓存并在本探针回退到一次全量枚举重新发现；</li>
     *   <li>探针发现某 loader 的句柄不可用——只保留仍可用的 loader 句柄（按 loader 身份去重）。</li>
     * </ul>
     * 类被 retransform/redefine 不会换 {@link Class} 对象，因此修复动作不会使缓存失效。
     * 缓存强引用 bridge 的 Class/Method，会阻止该 loader 卸载；模组类加载器本身随进程存活，
     * 属可接受代价（与旧实现每次 {@code Class.forName} 得到的类对象相同）。
     */
    private static volatile BridgeHolder[] bridgeHolders = new BridgeHolder[0];

    /** 一个类加载器对应的桥接句柄；不可变，发布后只读。 */
    private static final class BridgeHolder {
        final ClassLoader loader;
        final Class<?> hooks;
        final Method hookCount;
        final Method tickCount;
        /** {@code consumeContractDumpTarget()}；老版本模组没有该方法时是 {@code null}。 */
        final Method dumpRequest;
        /** {@code consumeContractL2Rollback()}；老版本模组没有该方法时是 {@code null}。 */
        final Method l2Request;
        /** {@code contractReplacedCount()}；S3′ 的 L0 触发事实，老版本模组为 {@code null}。 */
        final Method contractReplaced;

        BridgeHolder(ClassLoader loader, Class<?> hooks, Method hookCount, Method tickCount,
                     Method dumpRequest, Method l2Request, Method contractReplaced) {
            this.loader = loader;
            this.hooks = hooks;
            this.hookCount = hookCount;
            this.tickCount = tickCount;
            this.dumpRequest = dumpRequest;
            this.l2Request = l2Request;
            this.contractReplaced = contractReplaced;
        }
    }

    /** Upper bound for a single watchdog round; the remainder of the round is deferred. */
    private static final long ROUND_BUDGET_NANOS = 3_000_000_000L;

    /** Backoff cap for the quiet period. */
    private static final int MAX_INTERVAL_SECONDS = WatchdogGate.MAX_REPAIR_INTERVAL_SECONDS;

    /** Default cheap-probe period. Fast enough to see an overwrite, cheap enough to run often. */
    private static final int DEFAULT_PROBE_MILLIS = 1_500;

    /** 有需求时的探针周期（默认 500ms）；需求消失后回到 {@link #DEFAULT_PROBE_MILLIS}。 */
    private static final int DEFAULT_ACTIVE_PROBE_MILLIS = 500;

    /** 每个进程最多尝试几次"链尾环境 reclaim"（可用 {@code reclaimmax} 覆盖；0 = 禁止）。 */
    private static final int DEFAULT_RECLAIM_MAX = 3;

    /** {@code reclaim} 达到上限后上报的原因名（{@code AgentStatus.FailureReason} 同名）。 */
    static final String TAMPER_REASON_RECLAIM_EXHAUSTED = "RECLAIM_EXHAUSTED";

    /** Lower bound: below this the probe itself (class enumeration) dominates. */
    private static final int MIN_PROBE_MILLIS = 200;

    /** Upper bound: a probe this slow is indistinguishable from the old repair-only watchdog. */
    private static final int MAX_PROBE_MILLIS = 60_000;

    /**
     * How many probes after a repair are used to decide whether it actually restored the hook.
     *
     * <p>A repair that throws no exception is not evidence of success: a transformer registered
     * later (by another java agent) can still overwrite the result. Three probes at the default
     * 1.5s period is long enough to see {@code getHealth} traffic resume, and short enough that a
     * permanently ineffective path is switched before the next repair interval doubles.
     */
    private static final int VERIFY_PROBES = 3;

    /**
     * "加载期只探测、不修复"的日志限频：同一 phase 最多每 30s 一行 {@code repair.deferred}。
     *
     * <p>加载期可能持续几分钟（mod 注册/数据包加载），每 500ms 一个探针会把日志刷满；
     * 但也不能只打一次——"探针还在跑"本身是可观测事实。
     */
    private static final long DEFER_LOG_INTERVAL_MILLIS = 30_000L;

    /** 与 {@code AgentStatus.PROP_AGENT_ENTRY} 同一个属性名（agent 侧不能引用 mod 类）。 */
    static final String ENTRY_PROP = "star_sword.agent.entry";
    /** 与 {@code AgentStatus.PROP_AGENT_ATTACHED} 同一个属性名。 */
    static final String ATTACHED_PROP = "star_sword.agent.attached";

    /** 与 {@code AgentStatus.PROP_AGENT_MODE} 同一个属性名：本次启动期 agent 的运行模式。 */
    static final String MODE_PROP = "star_sword.agent.mode";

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

    /**
     * {@code mode=reclaim}：<b>只</b>把自己重新挂到一个“更晚创建的 JPLIS 环境”里，然后对目标类
     * retransform 一次，装完即走（不建规则表之外的状态、不装 watchdog、不再拉 native）。
     *
     * <p>为什么需要它：JVMTI 的 {@code ClassFileLoadHook} 是<b>按环境创建顺序</b>依次调用的，
     * 每个运行期加载的 java agent 都是一个新的 JPLIS 环境。对手后附加时，它的环境永远排在我们
     * 之后——在<u>我们自己的环境里</u> remove/add transformer、甚至 {@code redefineClasses}，
     * 都只是改变我们自己环境内部的顺序，或仍然触发整条 hook 链（实测：redefine 也会进链，
     * 且 hook 的返回值会被采纳），所以修复结果还是被对手最后写掉。
     *
     * <p>唯一与链序无关的写回方式：<b>再附加一次自己的 agent jar</b>，得到一个创建时间晚于
     * 对手的新环境，再在新环境里写回我们缓存的、只改方法体的字节。只作用于我方 target 集合，
     * 只写我们自己产出的字节；不删除/替换任何别人的 transformer。
     */
    static final String RECLAIM_MODE = "reclaim";

    /**
     * ⑩ attachguard 的 Java 侧初始化：发布档位、生成 per-boot {@code sskey} 并落到
     * "仅本用户可读"的临时文件（helper / reclaim 读它）。
     *
     * <p>只做一次（reclaim 环境是第二次 init，不能重新生成 key 把 native 侧比对的 key 换掉）。
     */
    private static void initAttachGuard(Map<String, String> options, TrustAnchor trust) {
        try {
            warnLegacyAttachGuardAllow(options);
            attachGuardTrust(trust);
            String optionMode = options == null ? null : options.get("attachguard");
            String modeSource = AttachGuard.configuredSource(optionMode);
            AttachGuard.Mode requested = AttachGuard.resolveConfiguredMode(optionMode);
            System.setProperty(AttachGuard.PROP_MODE, AttachGuard.modeName(requested));
            AgentLog.infoAlways("attachguard.mode source=" + modeSource
                    + " value=" + AttachGuard.modeName(requested));

            // 1) 凭据：reclaim 环境不重新生成 key；但**总是**把 key 落到文件，native 用
            //    sskeyfile= 读它（否则 block 档第一条自己人的 attach 就会被误伤）。
            String key = System.getProperty(AttachGuard.PROP_KEY);
            if (key == null || key.isEmpty()) {
                key = AttachGuard.newKey();
                System.setProperty(AttachGuard.PROP_KEY, key);
                AgentLog.infoAlways("attachguard key=generated");
            }
            Path keyFile;
            String existingKeyFile = System.getProperty(AttachGuard.PROP_KEY_FILE);
            if (existingKeyFile != null && !existingKeyFile.isBlank()) {
                keyFile = Path.of(existingKeyFile);
            } else {
                keyFile = AttachGuard.writeKeyFile(
                        Path.of(System.getProperty("java.io.tmpdir", "."),
                                "star-sword-attachguard"), key);
                if (keyFile != null) {
                    System.setProperty(AttachGuard.PROP_KEY_FILE,
                            keyFile.toAbsolutePath().toString());
                }
            }
            AgentLog.infoAlways("attachguard key file="
                    + (keyFile == null ? "<none>" : keyFile.toAbsolutePath())
                    + "（注意：sskey 不是安全边界——同用户能读这个文件就能伪造；它只防误伤自己）");

            // 2) trust.jsonl → 紧凑 TSV（只含 sha256 + 规范化绝对路径）；native 只读 TSV。
            Path root = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
            Path trustCache = AttachGuard.writeTrustCache(trust, root);
            if (trustCache != null) {
                System.setProperty(AttachGuard.PROP_TRUST_FILE,
                        trustCache.toAbsolutePath().toString());
                AgentLog.infoAlways("attachguard.trust.cache file="
                        + trustCache.toAbsolutePath()
                        + " entries=" + AttachGuard.readTrustCache(trustCache).size()
                        + "（native 只按路径匹配，SHA 复核在 Java 侧异步做）");
            } else {
                AgentLog.infoAlways("attachguard.trust.unavailable reason="
                        + (trust == null || !trust.valid()
                        ? (trust == null ? "anchor-null" : trust.error())
                        : "empty-or-write-failed")
                        + " action=path-match-off（只剩 sskey；绝不默认拒绝）");
            }

            // 3) 武装前自检：用与 native 同一份向量表跑一遍；失败只报告（native 会再自检并
            //    拒绝武装）。绝不因为自检失败就改成默认拒绝。
            AttachGuard.SelfCheckResult selfCheck = AttachGuard.selfCheck(requested, key, trustCache);
            System.setProperty(AttachGuard.PROP_SELFCHECK,
                    selfCheck.ok() ? "ok" : "fail:" + selfCheck.reason());
            if (selfCheck.ok()) {
                AgentLog.infoAlways("attachguard.selfcheck.ok " + selfCheck.describe());
            } else {
                AgentLog.infoAlways("attachguard.selfcheck.fail reason=" + selfCheck.reason()
                        + " " + selfCheck.describe() + " action=do-not-arm");
            }

            // 4) 就绪文件：TSV 已写、sskey 已落盘、自检已跑完之后才原子落盘。
            //    native 在启动期 -agentpath 先于 Java 武装时按它决定"audit 还是 block"；
            //    文件缺失/skew/超时一律保持 audit（fail-open，不拒绝）。
            Path readyRoot = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
            Path readyFile = null;
            if (requested == AttachGuard.Mode.OFF) {
                boolean removed = AttachGuard.deleteReadyFile(readyRoot);
                AgentLog.infoAlways("attachguard.ready cleared reason=mode-off removed=" + removed);
            } else {
                AttachGuard.Mode readyMode = selfCheck.ok() ? requested : AttachGuard.Mode.AUDIT;
                readyFile = AttachGuard.writeReadyFile(readyRoot, key, readyMode);
                if (readyFile != null) {
                    System.setProperty(AttachGuard.PROP_READY_FILE,
                            readyFile.toAbsolutePath().toString());
                    AgentLog.infoAlways("attachguard.ready file=" + readyFile.toAbsolutePath()
                            + " mode=" + AttachGuard.modeName(readyMode)
                            + " key=" + (key.isEmpty() ? "<none>" : "<set>")
                            + (selfCheck.ok() ? "" : " reason=selfcheck-fail（降级为 audit 就绪）"));
                } else {
                    AgentLog.warn("attachguard.ready.fail reason=write-failed"
                            + " action=startup-block-stays-audit");
                }
            }

            // 5) 把信任事实交给 native：attachguard.trust= / sskeyfile= / attachguardstatus= /
            //    attachguardready= / attachguard=。NativeChannel 读系统属性（AgentConfig 系统属性优先），
            //    NativeEarlyAttach 读 config 文件；本方法保证前一条路径自动带上。
            Path statusFile = AttachGuard.statusFile();
            String nativeOptions = System.getProperty(AttachGuard.PROP_NATIVE_OPTIONS, "");
            String wired = AttachGuard.nativeOptionsWithTrust(nativeOptions, requested,
                    trustCache, keyFile, statusFile, readyFile);
            if (!wired.equals(nativeOptions)) {
                System.setProperty(AttachGuard.PROP_NATIVE_OPTIONS, wired);
                AgentLog.infoAlways("attachguard.native.wired mode=" + AttachGuard.modeName(requested)
                        + " trust=" + (trustCache == null ? "<none>" : trustCache.getFileName())
                        + " sskeyfile=" + (keyFile == null ? "<none>" : "<set>")
                        + " status=" + (statusFile == null ? "<none>" : statusFile.getFileName())
                        + " ready=" + (readyFile == null ? "<none>" : readyFile.getFileName()));
            }

            // 6) SHA 复核异步做：只告警，绝不回滚放行决定。
            startTrustShaVerifier(trustCache);

            // 7) 候选行：每次 attachguard.blocked 都产出可粘贴的 trust 行（只写候选文件，
            //    绝不自动信任）。读 native 日志尾，不新增 JNI/事件通道。
            TrustCandidate.start(TrustCandidate.resolveNativeLog(root, options),
                    TrustCandidate.rejectedFile(root), root);
        } catch (Throwable t) {
            AgentLog.warn("attachguard init failed (fail-open, guard stays off in java layer)", t);
        }
    }

    /** SHA 复核只启动一次（agentmain 双入口/重入时不要起两个线程）。 */
    private static volatile boolean trustShaVerifierStarted;

    private static void startTrustShaVerifier(Path trustCache) {
        if (trustCache == null || trustShaVerifierStarted) {
            return;
        }
        synchronized (StarSwordAgent.class) {
            if (trustShaVerifierStarted) {
                return;
            }
            trustShaVerifierStarted = true;
        }
        Thread worker = new Thread(() -> {
            long started = System.nanoTime();
            try {
                var mismatches = AttachGuard.verifyTrustCacheSha(trustCache);
                for (var mismatch : mismatches) {
                    AgentLog.warn("attachguard.trust.changed " + mismatch.describe()
                            + "（只告警：不回滚放行决定；native 仍按路径放行）");
                }
                long tookMs = (System.nanoTime() - started) / 1_000_000L;
                AgentLog.infoAlways("attachguard.trust.sha.done entries="
                        + AttachGuard.readTrustCache(trustCache).size()
                        + " changed=" + mismatches.size() + " tookMs=" + tookMs);
            } catch (Throwable t) {
                AgentLog.warn("attachguard.trust.sha.failed " + t);
            }
        }, "ss-attachguard-trust-sha");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * 旧的独立 allowlist 已废弃：只提示、不读取、<b>不自动合并</b>。
     *
     * <p>两套来源长期并存会让"到底哪份在生效"不可判定；迁移必须由运行者显式完成。
     */
    private static void warnLegacyAttachGuardAllow(Map<String, String> options) {
        try {
            boolean option = options != null && options.containsKey("attachguard.allow");
            boolean file = java.nio.file.Files.exists(
                    java.nio.file.Path.of("config", "star_sword", "attachguard.allow"))
                    || java.nio.file.Files.exists(
                    java.nio.file.Path.of("config", "star_sword", "attachguard.allow.txt"));
            if (option || file) {
                AgentLog.warn("attachguard.allow 已废弃，请迁移到 trust.jsonl"
                        + "（本启动不读取、不自动合并旧 allowlist；source="
                        + (option ? "option" : "file") + "）");
            }
        } catch (Throwable ignored) {
            // 迁移提示失败不影响启动
        }
    }

    /**
     * 把 trust.jsonl 的可用条目数发布给状态行（只读事实，不是密码学证明）。
     *
     * <p>文件缺失/坏行时不是“静默失败”：逐条打印自身 E2/E1 条目（路径 + SHA-12）和明确的
     * fail behavior（只剩 sskey，或在有自身条目时仍可凭自身路径武装；无任何身份时 block 降级
     * audit）。自身条目不写回 trust.jsonl，也不伪造运营者条目。
     */
    private static void attachGuardTrust(TrustAnchor trust) {
        int trusted = trust != null && trust.valid() ? trust.size() : 0;
        int fileEntries = trust == null ? 0 : trust.fileEntryCount();
        int self = trust == null ? 0 : trust.selfCount();
        boolean fileValid = trust != null && trust.fileValid();
        try {
            // 属性契约是“trust.jsonl 的可用条目数”，不应把运行时自身条目混进运营者计数。
            System.setProperty(AttachGuard.PROP_TRUSTED, Integer.toString(fileEntries));
        } catch (Throwable ignored) {
            // 只影响展示
        }
        AgentLog.infoAlways("attachguard trust.file="
                + (trust == null ? "<none>" : trust.file())
                + " valid=" + (trust != null && trust.valid())
                + " fileValid=" + fileValid
                + " trusted=" + trusted
                + " fileEntries=" + fileEntries
                + " self=" + self
                + (fileValid ? "" : " reason="
                + (trust == null ? "not-loaded" : trust.error())));
        if (trust != null) {
            for (TrustAnchor.Entry entry : trust.selfEntries()) {
                String sha12 = entry.sha256() == null ? "-"
                        : entry.sha256().substring(0, Math.min(12, entry.sha256().length()));
                AgentLog.infoAlways("attachguard.trust.self path=" + entry.path()
                        + " sha12=" + sha12 + " source=auto-e2");
            }
        }
        if (!fileValid) {
            String failBehavior = self > 0
                    ? "self-trust-only; block-with-self-identity-may-arm; without-self-or-sskey-degrades-audit"
                    : "sskey-only; block-without-any-trusted-identity-degrades-audit";
            AgentLog.warn("attachguard.trust.unavailable file="
                    + (trust == null ? "<none>" : trust.file())
                    + " reason=" + (trust == null ? "not-loaded" : trust.error())
                    + " self=" + self
                    + " failBehavior=" + failBehavior);
        }
    }

    /** 供 reclaim helper / Attacher 取本进程的 sskey（没有则空串）。 */
    static String attachGuardKey() {
        try {
            String key = System.getProperty(AttachGuard.PROP_KEY);
            return key == null ? "" : key;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** reclaim 主循环跑的 3 个路径阶段；失败一次才前进，成功则记住。 */
    private static final int PATH_REDEFINE = 0;
    private static final int PATH_RECLAIM = 1;
    private static final int PATH_RETRANSFORM = 2;

    private static synchronized void init(String source, String args, Instrumentation instrumentation) {
        // Same recursion guard as NativeEarlyAttach: a helper JVM we spawn may inherit
        // JAVA_TOOL_OPTIONS=-javaagent:... from a launcher and run premain on itself. The marker
        // property is on the helper's own command line, never on the game process.
        if (Boolean.getBoolean(NativeEarlyAttach.HELPER_PROP)) {
            AgentLog.infoAlways("agent init skipped: helper process (" + source + ")");
            return;
        }
        Map<String, String> options = parse(args);
        mappingOption = options.get("mapping");
        String requestedMode = options.getOrDefault("mode", DEFAULT_MODE).trim();
        publishEntryMode(source, requestedMode, options);
        boolean patchOnly = PATCH_MODE.equalsIgnoreCase(requestedMode);
        boolean nativeOnly = NATIVE_MODE.equalsIgnoreCase(requestedMode);
        boolean reclaimOnly = RECLAIM_MODE.equalsIgnoreCase(requestedMode);
        boolean skipGuard = patchOnly || nativeOnly;

        // ⓪ 启动完整性与准入（只读 + 判定 + 埋点；不隔离、不拦截、不阻塞主路径）。
        // 顺序：先启动异步清单，再做进程内快照；快照必须在注册任何我方 transformer 之前。
        // reclaim 是本进程自己的第二次 init：不重新做启动判定，也不重复扫 mods。
        TrustAnchor trust = null;
        if (!reclaimOnly) {
            ModJarManifest.startAsync();
            // 运营者 trust.jsonl + 运行时合成的自身 E2/E1 内存条目；自身条目不写回 trust.jsonl。
            trust = TrustAnchor.loadDefaultWithSelf();
            AgentLog.infoAlways(trust.describe());
            TransformerAttribution.Snapshot attribution =
                    TransformerAttribution.snapshot(instrumentation, trust);
            // refuse 是 opt-in；默认 observe。清单未完成时 begin() 不会提前 refuse。
            StartupIntegrity.begin(source, options, attribution, "premain".equals(source));
        }
        GuardTransformer.Mode mode = null;
        if (!skipGuard && !reclaimOnly) {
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
                for (String target : requestedTargets.split("[,;]")) {
                    String trimmed = target.trim();
                    if (!trimmed.isEmpty()) {
                        targets.add(trimmed);
                    }
                }
            }
        }
        if (reclaimOnly) {
            // 新环境只做一次写回；绝不在这里启动 watchdog / native 早附加 / patchdir。
            reclaimLatestEnvironment(instrumentation, targets, options);
            markAgentInitDone();
            return;
        }

        // ⑩ attachguard：默认 block（独立拦截基线）。这里只发布档位 + 生成本进程的 sskey；
        // 真正的 inline hook 在 native（instrument.dll!Agent_OnAttach）。Phase A 的 native
        // 会把 log/block 降级成 audit，并在日志/状态文件里明说，不假装已封堵。
        initAttachGuard(options, trust);

        // exitblock 与方法层模式正交：默认 scan（只读：记录含 exit/halt 的类与位置，零改写）；
        // log 才改写+记录不拦，block 拦截。只处理"启动 classpath 之外"的模组类。
        String policyExit = PolicyStateView.value("exitblock");
        ExitBlock.Mode exitMode = ExitBlock.parse(policyExit != null ? policyExit
                : options.getOrDefault("exitblock",
                System.getProperty(ExitBlock.PROP_MODE, "log")));
        ExitBlock.publish(exitMode);
        List<String> exitAllow = new ArrayList<>();
        String exitAllowRaw = options.get("exitblock.allow");
        if (exitAllowRaw != null && !exitAllowRaw.isBlank()) {
            for (String prefix : exitAllowRaw.split("[,;]")) {
                if (prefix != null && !prefix.isBlank()) {
                    exitAllow.add(prefix.trim());
                }
            }
        }
        if (exitMode != ExitBlock.Mode.OFF) {
            instrumentation.addTransformer(
                    new ExitBlockTransformer(new ExitBlockScope(exitAllow)), true);
            AgentLog.infoAlways("exitblock mode=" + exitMode.name().toLowerCase(java.util.Locale.ROOT)
                    + " allow=" + exitAllow
                    + " (只改写启动 classpath 之外的模组类；MC/Forge/JDK 不动)");
        } else {
            AgentLog.infoAlways("exitblock mode=off (panic：不注册变换器)");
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

        // 死亡页加速器 C1：复用 S3′ 的基线/改写件，按 spec 取消一个指定方法。
        // 默认关（没有 methodcancel= 就不注册）；spec 为空/指纹不符/类不可 modify 一律 fail-open。
        MethodCancel.install(instrumentation, options.get("methodcancel"), options.get("mapping"));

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
            markAgentInitDone();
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
        // B3：dispatch 点名 jar 后，后续新加载的类在链上直接打空。
        // 默认没开属性时每次 transform 只做一次 1s 缓存检查；不触发现有类。
        // native CFLH 可用时（模组侧写 star_sword.dispatch.loadhollow.native=true）本 transformer
        // 在链上自行跳过，避免同一份字节被逐层改写。
        instrumentation.addTransformer(new DispatchLoadTransformer(), false);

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
        int watchdogProbeMillis = parseProbeMillis(options.get("watchdogprobe"));
        int activeProbeMillis = parseActiveProbeMillis(options.get("watchdogprobe.active"),
                watchdogProbeMillis);
        long demandWindowMillis = parseDemandWindowMillis(options.get("demandwindow"));
        long tickGateTimeoutMillis = parseTickGateTimeoutMillis(options.get("tickgatetimeoutms"));
        int reclaimMax = parseReclaimMax(options.get("reclaimmax"));
        S3Quarantine s3 = createS3(instrumentation, trust, options);
        if (watchdogSeconds > 0) {
            startWatchdog(instrumentation, transformer, targets, watchdogSeconds,
                    watchdogProbeMillis, activeProbeMillis, demandWindowMillis, reclaimMax,
                    tickGateTimeoutMillis, mode, mapping, s3);
        } else {
            AgentLog.info("watchdog disabled");
        }
        markAgentInitDone();
    }

    /**
     * 进场识别（B3）：把"premain 还是 agentmain、有没有启动期 native"写成一条系统属性，
     * 供 mod 侧 {@code AgentStatus.EntryMode} 读取（跨类加载器只共享系统属性，不共享类）。
     *
     * <p>只用已有信息：入口名 + {@code nativeattach} 选项。{@code mode=native} 在没显式给
     * {@code nativeattach} 时按 {@code auto} 处理（与 init 后续逻辑一致）。
     */
    private static void publishEntryMode(String source, String requestedMode,
                                         Map<String, String> options) {
        String entry;
        if (!"premain".equals(source)) {
            entry = "RUNTIME_ATTACH";
        } else {
            String nativeAttach = options.get("nativeattach");
            boolean nativeRequested = false;
            if (nativeAttach != null && !nativeAttach.isBlank()) {
                String value = nativeAttach.trim().toLowerCase(Locale.ROOT);
                nativeRequested = !("off".equals(value) || "none".equals(value)
                        || "0".equals(value) || "false".equals(value));
            } else if (NATIVE_MODE.equalsIgnoreCase(requestedMode)) {
                nativeRequested = true;
            }
            entry = nativeRequested ? "STARTUP_AGENTPATH" : "STARTUP_JAVAAGENT";
        }
        try {
            System.setProperty(ENTRY_PROP, entry);
            System.setProperty(MODE_PROP, requestedMode.toUpperCase(Locale.ROOT));
        } catch (Throwable ignored) {
            // 安全管理器拒绝写属性：只影响状态展示，不影响通道
        }
        AgentLog.infoAlways("agent.entrymode=" + entry + " source=" + source
                + " mode=" + requestedMode);
    }

    /** agent 初始化完成事实（mod 侧据此补 {@code AgentHooks.reportAttached()}，避免误报未附加）。 */
    private static void markAgentInitDone() {
        try {
            System.setProperty(ATTACHED_PROP, "true");
        } catch (Throwable ignored) {
            // 同上：只影响状态展示
        }
    }

    /**
     * {@code mode=reclaim} 的实现：在新的 JPLIS 环境里注册我方 transformer，并对目标类做一次
     * retransform。新环境创建时间晚于对手的环境，因此它的 hook 在链尾，拿到的最终字节由我们决定。
     *
     * <p>只处理 {@code targets} 集合内、已加载且可修改的类；只返回 {@link GuardTransformer}
     * 缓存的、已验证"只改方法体"的字节。不遍历或删除任何别人的 transformer。
     */
    private static void reclaimLatestEnvironment(Instrumentation instrumentation, Set<String> targets,
                                                 Map<String, String> options) {
        MappingTable mapping = mappingFrom(options);
        GuardTransformer transformer = new GuardTransformer(GuardTransformer.Mode.BRIDGE, targets, mapping);
        instrumentation.addTransformer(new GatedReclaimTransformer(transformer), true);
        reclaimEnvInstalled = true;
        AgentLog.infoAlways("reclaim env installed (JPLIS environment created last, gate=closed):"
                + " targets=" + targets.size() + " " + AgentLog.sinceAttach());
    }

    /**
     * 链尾环境里的"按需生效"包装：只有 watchdog 打开了修复窗口才委托给真正的
     * {@link GuardTransformer}，其余时间返回 {@code null}（不改变任何字节）。
     *
     * <p>这样对手自己的 retransform 不会被顺手治好——停滞仍可被探针观测到，第二次 tamper
     * 仍会出现，退避与"修复是否有效"的判定才有意义。
     */
    private static final class GatedReclaimTransformer implements java.lang.instrument.ClassFileTransformer {
        private final GuardTransformer delegate;

        GatedReclaimTransformer(GuardTransformer delegate) {
            this.delegate = delegate;
        }

        @Override
        public byte[] transform(Module module, ClassLoader loader, String className,
                                Class<?> classBeingRedefined,
                                java.security.ProtectionDomain protectionDomain,
                                byte[] classfileBuffer) {
            if (!reclaimArmed() || className == null) {
                return null;
            }
            // Restore our *whole* cached patch instead of re-running Javassist on the incoming
            // bytes: the opponent's output usually still contains our other HEAD injections, and
            // injecting them again would double the hook calls / side effects. The cached bytes
            // were already structure-checked when they were produced.
            String binaryName = className.replace('/', '.');
            byte[] cached = GuardTransformer.redefinableBytes(binaryName);
            if (cached != null) {
                return cached;
            }
            return delegate.transform(module, loader, className, classBeingRedefined,
                    protectionDomain, classfileBuffer);
        }
    }

    /** 与 {@link #init} 相同的 mapping 解析；reclaim 也要用同一张表，否则规则名对不上。 */
    private static MappingTable mappingFrom(Map<String, String> options) {
        String mappingPath = options.get("mapping");
        if (mappingPath != null && !mappingPath.isBlank()) {
            return MappingTable.load(new File(mappingPath));
        }
        return MappingTable.fallback();
    }

    /**
     * 尝试一次"链尾环境 reclaim"：先做上限门与失败分类，再拉起 helper。
     *
     * <p><b>上限语义</b>：每个进程最多 {@code reclaimmax} 次。计数只在"对手又创建了更新的
     * JPLIS 环境、导致我们重新尝试 reclaim"时递增；已经存在的链尾环境上做普通
     * {@code armReclaim + retransform} <b>不</b>计数。到上限后不再拉起 helper，只 WARN 一次
     * 并上报 {@link #TAMPER_REASON_RECLAIM_EXHAUSTED}——语义是"对手环境持续晚于我方，重挂不可赢"。
     *
     * <p>每次尝试都留一行聚合日志：{@code [reclaim] attempt=i/n ok=... tookMs=... targets=...}；
     * 失败/超时/缺 {@code jdk.attach} 各自有独立 WARN，不只留一句通用失败。
     *
     * @return helper 是否成功退出（不代表 reclaim 一定生效，生效由随后的探针验证）
     */
    private static boolean requestReclaim(Set<String> targets, int attempt, int max) {
        MetricsLog.increment(MetricsLog.RECLAIM_CALL);
        long startNanos = System.nanoTime();
        boolean ok = spawnReclaimHelper(targets);
        long tookMillis = (System.nanoTime() - startNanos) / 1_000_000L;
        AgentLog.infoAlways("[reclaim] attempt=" + attempt + "/" + max
                + " ok=" + ok + " tookMs=" + tookMillis
                + " targets=" + targets.size() + " " + AgentLog.sinceAttach());
        return ok;
    }

    /**
     * 真正拉起 helper 的部分；每一种失败都落到一条<b>可区分</b>的 WARN。
     *
     * <p>不在这里判断上限：上限与聚合日志由 {@link #requestReclaim} 负责，避免两个地方
     * 各自维护计数。
     */
    private static boolean spawnReclaimHelper(Set<String> targets) {
        String javaExe = javaExecutable();
        String agentJar = agentJarPath();
        if (javaExe == null) {
            AgentLog.warn("reclaim failed: java executable not found under java.home"
                    + " (jdk.attach helper cannot be launched)");
            return false;
        }
        if (agentJar == null) {
            AgentLog.warn("reclaim failed: agent jar path not resolvable from the code source"
                    + " (helper has nothing to attach)");
            return false;
        }
        StringBuilder options = new StringBuilder("mode=").append(RECLAIM_MODE)
                // The agent option string itself is comma separated, so the target list uses ';'
                // here (`targets=a;b;c`); init accepts both separators.
                .append(",targets=").append(String.join(";", targets));
        if (mappingOption != null && !mappingOption.isBlank()) {
            options.append(",mapping=").append(mappingOption);
        }
        // ⑩ 豁免凭据：reclaim 是"我方运行期附加"，必须带 per-boot sskey，
        // 否则 Phase B 的 block 档会把自己的唯一修复路径一起封死。
        String sskey = attachGuardKey();
        if (!sskey.isEmpty()) {
            options.append(',').append(AttachGuard.SSKEY_NAME).append('=').append(sskey);
        }
        long pid = ProcessHandle.current().pid();
        File logFile = new File("logs", "starsword-agent-reclaim.log");
        try {
            ProcessBuilder builder = new ProcessBuilder(
                    javaExe, "-Dstar_sword.premain.helper=true",
                    "-cp", agentJar, Attacher.class.getName(),
                    Long.toString(pid), agentJar, options.toString());
            // Do not let the helper inherit a launcher's -javaagent injection (see
            // NativeEarlyAttach). Without this a helper would load our agent into itself and
            // start a second watchdog before attaching to the real process.
            builder.environment().remove("JAVA_TOOL_OPTIONS");
            builder.environment().remove("_JAVA_OPTIONS");
            builder.environment().remove("JDK_JAVA_OPTIONS");
            builder.redirectErrorStream(true);
            builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));
            AgentLog.infoAlways("reclaim: spawning helper pid=" + pid + " jar=" + agentJar
                    + " log=" + logFile.getAbsolutePath() + " " + AgentLog.sinceAttach());
            Process process = builder.start();
            if (!process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                AgentLog.warn("reclaim failed: helper timed out after 20s"
                        + " (log=" + logFile + ")");
                return false;
            }
            int exit = process.exitValue();
            if (exit == 3) {
                // Attacher exit 3 = the runtime it runs on has no jdk.attach module.
                AgentLog.warn("reclaim failed: jdk.attach unavailable in the helper JVM"
                        + " (exit=3; use a full JDK, not a stripped JRE; log=" + logFile + ")");
                return false;
            }
            if (exit != 0) {
                AgentLog.warn("reclaim helper exited " + exit
                        + " (attach/load failed; log=" + logFile + ")");
                return false;
            }
            AgentLog.infoAlways("reclaim helper exited 0 " + AgentLog.sinceAttach());
            return true;
        } catch (Throwable t) {
            AgentLog.warn("reclaim failed: helper spawn error: " + t);
            return false;
        }
    }

    /**
     * 对 target 集合做一次 retransform（调用方已按需 arm reclaim 窗口）。
     *
     * @return 成功 retransform 的类数
     */
    private static int retransformTargets(Instrumentation instrumentation, Set<String> targets) {        int ok = 0;
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (!targets.contains(loaded.getName()) || !instrumentation.isModifiableClass(loaded)) {
                continue;
            }
            try {
                instrumentation.retransformClasses(loaded);
                ok++;
            } catch (Throwable t) {
                AgentLog.warn("retransform failed for " + loaded.getName() + " during repair: " + t);
            }
        }
        return ok;
    }

    /**
     * L0 取证：对模组侧排队的类做一次 retransform，让 native 的
     * {@code dumpdir}/{@code dumpclasses} 把 hook 收到的<b>当前字节</b>落盘。
     *
     * <p><b>不新增 native 代码</b>：dump 完全由既有 native agent 的 options 驱动
     * （{@code PROTOCOL.md §4.3}）。这里只负责"制造一次类变换"——native 的
     * {@code ClassFileLoadHook} 在链上看到的输入就是当前已应用的字节，与链序无关。
     *
     * <p><b>副作用说明</b>：retransform 同时会走我方 transformer，所以它可能顺带把注入写回
     * （与 watchdog 的修复路径相同）。这不是"L0 处置"——判定本身不写任何字节；取证只是复用
     * 既有重变换通道，且调用方已确认"游戏稳定运行"（加载期门）。
     *
     * <p>失败只记日志，绝不影响判定。
     */
    private static void triggerContractDump(Instrumentation instrumentation, String className) {
        try {
            for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
                if (!className.equals(loaded.getName())) {
                    continue;
                }
                if (!instrumentation.isModifiableClass(loaded)) {
                    AgentLog.infoAlways("contract.dump agent.take class=" + className
                            + " ok=0 reason=not-modifiable");
                    return;
                }
                instrumentation.retransformClasses(loaded);
                AgentLog.infoAlways("contract.dump agent.take class=" + className
                        + " ok=1 action=retransform (bytes are written by native dumpdir)"
                        + " " + AgentLog.sinceAttach());
                return;
            }
            AgentLog.infoAlways("contract.dump agent.take class=" + className
                    + " ok=0 reason=not-loaded");
        } catch (Throwable t) {
            AgentLog.infoAlways("contract.dump agent.take class=" + className
                    + " ok=0 reason=" + t.getClass().getSimpleName());
        }
    }

    /** 本进程内 L2 触发的 reclaim 尝试次数（与 tamper 修复的计数分开，便于分别设上限）。 */
    private static int l2ReclaimTries = 0;

    /**
     * L2 执行（agent 侧）：只在 reclaim 能力可用且未到上限时，写回
     * {@link GuardTransformer} 缓存的、结构校验过的整类字节。
     *
     * <p>不改别人的 transformer、不遍历别人的类；只对请求里的这一个类做一次
     * {@code armReclaim(15s) + retransform}。写回后由模组侧下一轮 L0 探针验证生效。
     */
    private static void handleL2Request(Instrumentation instrumentation, Set<String> targets,
                                        String request, int reclaimMax, MappingTable mapping) {
        String[] parts = request.split("\u0000", -1);
        String token = parts.length > 0 ? parts[0] : "-";
        String className = parts.length > 1 ? parts[1] : "";
        String method = parts.length > 2 ? parts[2] : "";
        String desc = parts.length > 3 ? parts[3] : "";
        String appliedSha = parts.length > 4 ? parts[4] : "-";
        if (className.isBlank()) {
            AgentLog.warn("contract.l2 apply ok=0 reason=badRequest token=" + token);
            reportL2Result(instrumentation, targets, false, "badRequest");
            return;
        }
        MetricsLog.increment(MetricsLog.L2_ROLLBACK);
        byte[] cached = GuardTransformer.redefinableBytes(className);
        if (cached == null || cached.length == 0) {
            AgentLog.warn("contract.l2 apply ok=0 class=" + className
                    + " reason=noCachedBytes (该类尚未被本 transformer 产出过，拒绝猜测)");
            reportL2Result(instrumentation, targets, false, "noCachedBytes");
            return;
        }
        if (!reclaimEnvInstalled) {
            if (l2ReclaimTries >= reclaimMax) {
                AgentLog.warn("contract.l2 apply ok=0 class=" + className
                        + " reason=noReclaim (attempts=" + l2ReclaimTries + "/" + reclaimMax
                        + ") action=escalateL1");
                reportL2Result(instrumentation, targets, false, "noReclaim");
                return;
            }
            l2ReclaimTries++;
            if (!requestReclaim(Set.of(className), l2ReclaimTries, reclaimMax)) {
                AgentLog.warn("contract.l2 apply ok=0 class=" + className
                        + " reason=reclaimHelperFailed attempts=" + l2ReclaimTries
                        + "/" + reclaimMax);
                reportL2Result(instrumentation, targets, false, "reclaimHelperFailed");
                return;
            }
            reclaimEnvInstalled = true;
        }
        armReclaim(15_000L);
        int written = retransformTargets(instrumentation, Set.of(className));
        boolean ok = written > 0;
        if (ok) {
            MetricsLog.increment(MetricsLog.L2_EFFECTIVE);
        }
        AgentLog.infoAlways("contract.l2 apply class=" + className + " method=" + method
                + " desc=" + desc + " token=" + token
                + " payloadBytes=" + cached.length + " payloadSha12=" + sha12(cached)
                + " appliedSha12=" + appliedSha
                + " written=" + written + " path=reclaim ok=" + (ok ? 1 : 0)
                + " " + AgentLog.sinceAttach());
        reportL2Result(instrumentation, targets, ok, ok ? "reclaim" : "retransformFailed");
    }

    /** 把 L2 写回结果回报给模组侧（跨类加载器，反射；失败只记日志）。 */
    private static void reportL2Result(Instrumentation instrumentation, Set<String> targets,
                                       boolean ok, String detail) {
        boolean reported = bridgeCall(instrumentation, targets, "reportContractL2Applied",
                new Class<?>[]{boolean.class, String.class},
                new Object[]{ok, detail});
        if (!reported) {
            AgentLog.warn("contract.l2 result report failed (mod bridge not found): ok=" + ok
                    + " detail=" + detail);
        }
    }

    /** 缓存字节的 SHA-256 前 12 位（只做日志关联，不作为判定）。 */
    private static String sha12(byte[] data) {
        try {
            java.security.MessageDigest digest =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data);
            StringBuilder sb = new StringBuilder(12);
            for (int i = 0; i < 6; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "-";
        }
    }

    private static String javaExecutable() {        try {
            String home = System.getProperty("java.home");
            if (home == null || home.isBlank()) {
                return null;
            }
            String name = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                    ? "java.exe" : "java";
            File exe = new File(new File(home, "bin"), name);
            return exe.isFile() ? exe.getAbsolutePath() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String agentJarPath() {
        try {
            java.security.CodeSource source = StarSwordAgent.class.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) {
                return null;
            }
            File jar = new File(source.getLocation().toURI());
            return jar.isFile() ? jar.getAbsolutePath() : null;
        } catch (Throwable t) {
            return null;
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
     * <p><b>Why two periods.</b> Restoring an overwrite is expensive: it may re-register our
     * transformer and retransforms every target (bounded by {@link #ROUND_BUDGET_NANOS}).
     * Detection is almost free: one reflective counter read plus an idempotent bridge check.
     * Running both at the repair interval made detection needlessly slow (up to two repair
     * periods); running both fast would burn CPU. So the probe runs every {@code watchdogprobe}
     * ms, and only a probe that confirms a stall (or a repair that is due) pays the repair cost.
     *
     * <p><b>First round.</b> The thread runs one round immediately instead of sleeping first.
     * At attach time the target classes or the bridge may not be loaded yet; that round is then
     * a cheap no-op and must not count as a tamper.
     *
     * <p><b>Why the tick counter.</b> A stalled hook is not by itself evidence of tampering:
     * on a dedicated server with nobody online, or while every player is AFK, the injected
     * {@code getHealth} call is simply not needed. Counting that as a tamper made the fast probe
     * (1.5s) produce a {@code [tamper]} line, a tamper counter increment, a new transformer and a
     * full retransform every three seconds. The mod now increments
     * {@code AgentHooks.serverTickCount()} once per server tick; only "tick advanced, hook did
     * not" is allowed to accumulate STALLED. See {@link WatchdogGate} for the pure rules and for
     * what this signal <b>cannot</b> replace (it cannot distinguish a real overwrite from a
     * legitimately idle hook, so the bytecode/health checks remain necessary).
     *
     * <p><b>Cost control.</b> A repair is still a full re-application (retransform is the only
     * way to restore), but it is bounded twice: a per-round time budget aborts the remainder of
     * the round, and each repair doubles the repair interval (15→30→60→120s,
     * {@link #MAX_INTERVAL_SECONDS}). A skipped round falls back to the configured base.
     *
     * <p><b>Demand window + stall latch.</b> A single isolated ADVANCING is not enough:
     * the startup phase calls {@code getHealth} a handful of times and then stops for good
     * (measured: 0 players, 7 calls, then a flat counter for 5.5 minutes). Demand therefore
     * requires two ADVANCING samples inside {@code demandwindow} (default 120s); once a stall
     * starts while demand is live it is <b>latched</b> until the hook advances again, so an
     * opponent cannot "block the hook and wait for the window to expire". See
     * {@link WatchdogGate#decide} for the full decision table.
     *
     * <p><b>Adaptive probe.</b> While demand is live (or a stall is latched) the probe runs at
     * {@code watchdogprobe.active} (default 500ms); otherwise at {@code watchdogprobe}
     * (default 1500ms). This is how S3 latency is reduced: by making the probe cheaper
     * (cached bridge handles, no per-probe class enumeration) and then probing faster — not by
     * loosening the detection criterion. Probes remain zero-retransform / zero-redefinition /
     * zero-transformer-registration.
     */
    /**
     * S3′ 接线：解析配置 + 继承 ⓪ 的可用性判定。
     *
     * <p>不洁净启动（快照时已有 UNKNOWN）或归属快照不可用时，S3′ <b>不进入</b>
     * enforce/audit；即使运行者请求 enforce 也降级为 dryrun（只记录"将会隔离谁"）。
     * 这不是 fail-open 的借口：状态行会明确写出 {@code s3: unavailable(...)}。
     */
    private static S3Quarantine createS3(Instrumentation instrumentation, TrustAnchor trust,
                                         Map<String, String> options) {
        S3QuarantinePolicy.Config config = S3Quarantine.parseConfig(options);
        StartupIntegrity.State state = StartupIntegrity.state();
        boolean available = state != null
                && state.verdict() == StartupIntegrity.Verdict.CLEAN
                && state.attributionAvailable();
        String reason;
        if (state == null) {
            reason = "startupintegrity-unavailable";
        } else if (state.verdict() == StartupIntegrity.Verdict.UNCLEAN) {
            reason = "unclean-start";
        } else if (!state.attributionAvailable()) {
            reason = "attribution-unavailable";
        } else {
            reason = "";
        }
        S3Quarantine s3 = new S3Quarantine(instrumentation, trust, config, available, reason,
                S3Quarantine.parseEscalateCommand(options));
        AgentLog.infoAlways("s3 mode=" + s3.mode().name().toLowerCase(Locale.ROOT)
                + " available=" + available
                + (available ? "" : " reason=" + reason)
                + " window=" + s3.policy().config().windowSeconds() + "s"
                + " maxperhour=" + s3.policy().config().maxPerSourcePerHour()
                + " escalate=" + s3.policy().config().escalate().name().toLowerCase(Locale.ROOT)
                + " baseline=" + (S3Baseline.appliedConfigured() ? "applydump" : "none")
                + "（默认 dryrun；enforce 必须显式开启）");
        return s3;
    }

    private static void startWatchdog(Instrumentation instrumentation, GuardTransformer transformer,
                                      Set<String> targets, int baseIntervalSeconds, int probeMillis,
                                      int activeProbeMillis, long demandWindowMillis, int reclaimMax,
                                      long tickGateTimeoutMillis,
                                      GuardTransformer.Mode mode, MappingTable mapping,
                                      S3Quarantine s3) {
        Thread thread = new Thread(() -> {
            GuardTransformer active = transformer;
            int repairInterval = baseIntervalSeconds;
            long previousHookCalls = -1L;
            long previousTickCalls = -1L;
            int stalledRounds = 0;
            // 需求窗口的两个时间点：最近/上一次 ADVANCING 的探针时间（单调毫秒）。
            // 两次都在窗口内才算"当前有调用需求"；单次前进只是候选（启动期一次性调用）。
            long lastAdvanceMs = -1L;
            long prevAdvanceMs = -1L;
            // 停滞锁存：有需求期间开始累计 STALLED 后置 true，只有再次 ADVANCING 才解除。
            boolean stallLatched = false;
            // 下一轮睡眠周期：有需求/已锁存用 activeProbe，否则用 probe。
            long nextSleepMillis = probeMillis;
            WatchdogGate.HookState lastState = WatchdogGate.HookState.UNKNOWN;
            long lastRepairMs = System.nanoTime() / 1_000_000L;
            boolean firstRound = true;
            boolean tamperDeferLogged = false;
            String lastReclaimReport = "";
            // "加载期不修复"的门（⑥ 遗留缺陷）：tick 心跳还没开始/还没前进前，只探测不修。
            // 启动期 -javaagent + watchdog=15 的第一轮正好落在 mod 加载期，旧实现会在那里
            // retransform 目标类并打挂 Forge EventBus（LivingEvent.<init>）。
            String lastDeferPhase = null;
            long lastDeferLogMs = 0L;
            // "门第一次打开"只记一行：S1 的起算点就是这里（不是 attach）。
            // 为什么需要它：加载期（tick=0）可能持续十几秒，把 attach→首轮当成判据会把
            // "合法的加载期等待"算成修复延迟；真正该量的是"门打开后多久出现首轮"。
            boolean gateOpened = false;
            // 3-5：tick 门控持续关闭的起点；超过 tickGateTimeoutMillis 后降级允许修复。
            long gateClosedSinceMs = -1L;
            boolean gateDegradedLogged = false;
            // 初始整轮应用（bootstrap）还没做：它同样是 retransform，必须等同一道门打开。
            boolean initialApplyPending = true;
            // Repair path order: redefine -> reclaim a fresh agent env -> retransform.
            // The verification loop advances to the next path only when the current one is
            // measured ineffective, so the same path is never retried silently.
            int preferredPath = PATH_REDEFINE;
            String lastRepairPath = "none";
            int repairAttempts = 0;
            // "对手新环境导致 reclaim 重新尝试"的次数；普通 arm+retransform 不计。
            int reclaimTries = 0;
            boolean reclaimCapWarned = false;
            int verifyProbesRemaining = 0;
            int verifyProbesSeen = 0;
            long verifyBaselineHooks = -1L;
            long verifyBaselineTicks = -1L;
            // Earliest moment at which a *confirmed* tamper may trigger the next repair.
            // Detection stays immediate; only the expensive repair is spaced by repairInterval
            // (R-EOL-12: 15→30→60→120), even after a repair was verified effective.
            long tamperNotBeforeMs = 0L;
            while (true) {
                if (!firstRound) {
                    // probeMillis == 0 means "probe at the repair interval", i.e. the old
                    // single-period behaviour. The first round still runs without waiting.
                    long sleepMillis = probeMillis > 0 ? nextSleepMillis : repairInterval * 1000L;
                    try {
                        Thread.sleep(sleepMillis);
                    } catch (InterruptedException interrupted) {
                        return;
                    }
                }
                boolean bootstrapRound = firstRound;
                firstRound = false;
                long roundStart = System.nanoTime();
                long nowMs = System.nanoTime() / 1_000_000L;

                // Cheap probe only: idempotent bridge check + two reflective counter reads.
                // No retransform and no transformer re-registration may happen on this path.
                installModBridge(instrumentation);
                // 修复门的基线必须是"上一次采样"的 tick：decide() 会在本探针里更新基线，
                // 所以先在更新前把旧值取出来（否则永远判成"没前进"）。
                long gateBaselineTick = previousTickCalls;
                ProbeSample sample = readProbe(instrumentation, targets);
                WatchdogGate.RepairGate baseGate =
                        WatchdogGate.repairGate(sample.tickCalls, gateBaselineTick);
                if (baseGate.allowRepair) {
                    gateClosedSinceMs = -1L;
                    gateDegradedLogged = false;
                } else if (gateClosedSinceMs < 0L) {
                    gateClosedSinceMs = nowMs;
                }
                WatchdogGate.RepairGate repairGate = WatchdogGate.repairGateWithTimeout(
                        sample.tickCalls, gateBaselineTick, gateClosedSinceMs, nowMs,
                        tickGateTimeoutMillis);
                if (repairGate.allowRepair && !baseGate.allowRepair && !gateDegradedLogged) {
                    gateDegradedLogged = true;
                    AgentLog.infoAlways("repair.gate.degraded phase=" + baseGate.reason
                            + " waited=" + Math.max(0L, nowMs - gateClosedSinceMs)
                            + "ms timeout=" + tickGateTimeoutMillis
                            + " action=allowRepair tickCalls=" + sample.tickCalls
                            + " " + AgentLog.sinceAttach());
                }
                boolean gateJustOpened = false;
                if (repairGate.allowRepair && !gateOpened) {
                    gateOpened = true;
                    gateJustOpened = true;
                    AgentLog.infoAlways("repair.gate.open phase=" + repairGate.reason
                            + " tickCalls=" + sample.tickCalls
                            + " hookCalls=" + sample.hookCalls
                            + " (the loading gate just allowed repairs; S1 clock starts here)"
                            + " " + AgentLog.sinceAttach());
                }

                // reclaim 能力读数回报（只在变化时做一次全量枚举，稳态零额外成本）。
                int effectiveReclaimTries = Math.max(reclaimTries, l2ReclaimTries);
                boolean reclaimExhausted = !reclaimEnvInstalled
                        && effectiveReclaimTries >= reclaimMax;
                String reclaimReport = reclaimEnvInstalled + ":" + effectiveReclaimTries + ":"
                        + reclaimMax + ":" + reclaimExhausted;
                if (!reclaimReport.equals(lastReclaimReport)) {
                    lastReclaimReport = reclaimReport;
                    bridgeCall(instrumentation, targets, "reportReclaimState",
                            new Class<?>[]{boolean.class, int.class, int.class, boolean.class},
                            new Object[]{reclaimEnvInstalled, effectiveReclaimTries,
                                    reclaimMax, reclaimExhausted});
                }

                // L0 取证：模组侧只排队一个类名，这里用一次 retransform 让 native 的
                // dumpdir/ClassFileLoadHook 把"当前字节"落盘。它同样是一次类变换，因此
                // 与修复共用同一道加载期门（加载期只记 repair.deferred / 取证 deferred）。
                if (sample.dumpTarget != null) {
                    if (repairGate.allowRepair) {
                        triggerContractDump(instrumentation, sample.dumpTarget);
                    } else {
                        AgentLog.infoAlways("contract.dump agent.take class=" + sample.dumpTarget
                                + " ok=0 reason=phase-" + repairGate.reason
                                + " (loading gate: probe only)");
                    }
                }

                // L2 执行：模组侧只发"回滚这个类"的请求；这里做能力/上限门 + reclaim 写回。
                if (sample.l2Request != null) {
                    if (repairGate.allowRepair) {
                        handleL2Request(instrumentation, targets, sample.l2Request, reclaimMax,
                                mapping);
                    } else {
                        AgentLog.infoAlways("contract.l2 agent.take ok=0 reason=phase-"
                                + repairGate.reason + " (loading gate: probe only)");
                        reportL2Result(instrumentation, targets, false,
                                "phase-" + repairGate.reason);
                    }
                }

                // ---- post-repair effectiveness check (runs on every probe while pending) ----
                // A repair is only "effective" if the injected counter moves again. Without this,
                // "applied=6 / no exception" was repeatedly mistaken for a successful repair.
                if (verifyProbesRemaining > 0) {
                    boolean hookAdvanced = sample.hookCalls >= 0 && verifyBaselineHooks >= 0
                            && sample.hookCalls > verifyBaselineHooks;
                    boolean tickAdvanced = sample.tickCalls >= 0 && verifyBaselineTicks >= 0
                            && sample.tickCalls > verifyBaselineTicks;
                    if (hookAdvanced) {
                        verifyProbesSeen++;
                        AgentLog.infoAlways("repair effective after " + verifyProbesSeen
                                + " probe(s): hookCalls " + verifyBaselineHooks + " -> "
                                + sample.hookCalls + " path=" + lastRepairPath
                                + " attempts=" + repairAttempts
                                + " " + AgentLog.sinceAttach());
                        verifyProbesRemaining = 0;
                        // The cycle proved itself: the attempt counter starts over.
                        repairAttempts = 0;
                        if (preferredPath == PATH_RECLAIM) {
                            // The fresh environment is now the tail of the hook chain, so a plain
                            // retransform (no extra agent attach) is enough from now on.
                            preferredPath = PATH_RETRANSFORM;
                        }
                    } else if (tickAdvanced) {
                        verifyProbesSeen++;
                        verifyProbesRemaining--;
                        if (verifyProbesRemaining == 0) {
                            AgentLog.warn("repair ineffective after " + verifyProbesSeen
                                    + " probe(s): hookCalls still " + sample.hookCalls
                                    + ", path=" + lastRepairPath
                                    + " attempts=" + repairAttempts
                                    + "; switching repair path");
                            // Keep the mod-side reason truthful: the injection is still overwritten.
                            bridgeCall(instrumentation, targets, "reportTamper",
                                    new Class<?>[]{long.class, String.class},
                                    new Object[]{(long) stalledRounds,
                                            WatchdogGate.TAMPER_REASON_INJECTION_OVERWRITTEN});
                            if (preferredPath == PATH_RECLAIM) {
                                // The reclaim environment itself was measured ineffective
                                // (the opponent attached an even newer one). Use the chain
                                // path this time; a later failure will retry reclaim, bounded.
                                preferredPath = PATH_RETRANSFORM;
                            } else {
                                // redefine / retransform failed -> (re)attach a newer JPLIS
                                // environment. Only *here* does the reclaim counter move;
                                // arm+retransform on an existing environment stays free.
                                if (reclaimTries >= reclaimMax) {
                                    if (!reclaimCapWarned) {
                                        reclaimCapWarned = true;
                                        AgentLog.warn("reclaim cap reached (attempts="
                                                + reclaimTries + "/" + reclaimMax + "): the"
                                                + " opponent keeps creating later JPLIS"
                                                + " environments, so re-attaching cannot win."
                                                + " Not reclaiming again; retransform only."
                                                + " (raise/disable with reclaimmax)");
                                        bridgeCall(instrumentation, targets, "reportTamper",
                                                new Class<?>[]{long.class, String.class},
                                                new Object[]{(long) stalledRounds,
                                                        TAMPER_REASON_RECLAIM_EXHAUSTED});
                                    }
                                    preferredPath = PATH_RETRANSFORM;
                                } else if (!repairGate.allowRepair) {
                                    // reclaim 也是运行期附加 + retransform：加载期/暂停期一律不做。
                                    AgentLog.infoAlways("repair.deferred phase="
                                            + repairGate.reason + " item=reclaim"
                                            + " (probe only; reclaim is a class rewrite)"
                                            + " " + AgentLog.sinceAttach());
                                } else {
                                    reclaimTries++;
                                    if (requestReclaim(targets, reclaimTries, reclaimMax)) {
                                        reclaimEnvInstalled = true;
                                        // The fresh environment is last; open a short repair
                                        // window and write our cached bytes once from the main
                                        // environment.
                                        armReclaim(15_000L);
                                        int written = retransformTargets(instrumentation, targets);
                                        AgentLog.infoAlways("[repair] reclaim write-back:"
                                                + " retransformed=" + written + " window=15s "
                                                + AgentLog.sinceAttach());
                                        repairAttempts++;
                                        lastRepairPath = "reclaim";
                                        verifyProbesRemaining = VERIFY_PROBES;
                                        verifyProbesSeen = 0;
                                        verifyBaselineHooks = sample.hookCalls;
                                        verifyBaselineTicks = sample.tickCalls;
                                        continue;
                                    }
                                    preferredPath = PATH_RETRANSFORM;
                                    AgentLog.warn("reclaim failed; falling back to retransform"
                                            + " (known ineffective while a later agent is attached)");
                                }
                            }
                        }
                    }
                }

                WatchdogGate.Decision decision = WatchdogGate.decide(
                        previousHookCalls, sample.hookCalls,
                        previousTickCalls, sample.tickCalls,
                        stalledRounds, stallLatched, lastAdvanceMs, prevAdvanceMs,
                        nowMs, lastRepairMs, probeMillis,
                        WatchdogGate.DEFAULT_STALL_THRESHOLD, demandWindowMillis, repairGate);
                // S3′ 可逆隔离：与 L1 的修复正交。触发事实 = L0 SEMANTIC_REPLACED 或本轮
                // tamper；执行层只改 UNKNOWN 的 transformer 类 transform 方法体，窗口到期/
                // 攻击停止即 redefine 还原。它跑在本 watchdog 线程里，绝不在 transform 回调里。
                if (s3 != null) {
                    S3Quarantine.TickResult s3Result = s3.tick(nowMs,
                            Math.max(0, sample.contractReplaced), decision.tampered,
                            repairGate.allowRepair);
                    if (s3Result.reapplyTargets() && repairGate.allowRepair) {
                        // 攻击源刚被隔离（或刚还原）：立刻对我方 target 做一次 retransform，
                        // 让"被覆盖的注入"回来。这条 re-apply 是隔离的配套动作，不是 L2。
                        if (reclaimEnvInstalled) {
                            armReclaim(15_000L);
                        }
                        int s3Applied = retransformTargets(instrumentation, targets);
                        AgentLog.infoAlways("s3.reapply retransformed=" + s3Applied
                                + " targets=" + targets.size() + " " + AgentLog.sinceAttach());
                    }
                }
                if (decision.updateBaseline) {
                    previousHookCalls = sample.hookCalls;
                    previousTickCalls = sample.tickCalls;
                }
                stalledRounds = decision.stalledRounds;
                stallLatched = decision.stallLatched;
                WatchdogGate.HookState state = decision.state;
                if (state == WatchdogGate.HookState.ADVANCING) {
                    // 前进样本进入需求窗口：记住最近两个时间点。单次前进只是候选，
                    // 两次落在 demandWindowMs 内才算"当前有调用需求"（见 WatchdogGate）。
                    prevAdvanceMs = lastAdvanceMs;
                    lastAdvanceMs = nowMs;
                }
                if (state != lastState) {
                    // 门刚打开的这一轮不记 probe 状态迁移：首轮修复必须仍然满足
                    // "出现在任何 watchdog probe 行之前"（S1 的结构性质），否则
                    // 一个纯 debug 的状态行会抢在首轮前面，让性质断言失去意义。
                    if (!bootstrapRound && !gateJustOpened) {
                        // Debug level: one line per transition, never one per probe.
                        AgentLog.info("watchdog probe: " + lastState + " -> " + state
                                + " (" + decision.reason + ") hookCalls=" + sample.hookCalls
                                + " tickCalls=" + sample.tickCalls
                                + " stalled=" + stalledRounds
                                + " latched=" + stallLatched
                                + " demand=" + decision.demandActive
                                + " " + AgentLog.sinceAttach());
                    }
                    lastState = state;
                }
                if (bootstrapRound && state == WatchdogGate.HookState.UNKNOWN) {
                    // Expected at attach time; do not count it towards the tamper streak.
                    AgentLog.info("probe.notReady: " + decision.reason
                            + " on the first round (target class or bridge not loaded yet);"
                            + " not counted as a tamper");
                }

                // 自适应探针：有需求（或停滞已锁存）时用 active 周期，否则回到普通周期。
                // 只在周期真正切换时打一行 DEBUG（限频），不每个探针刷屏。
                if (probeMillis > 0) {
                    long wanted = (decision.demandActive || decision.stallLatched)
                            ? activeProbeMillis : probeMillis;
                    if (wanted != nextSleepMillis) {
                        AgentLog.info("watchdog probe period " + nextSleepMillis + "ms -> "
                                + wanted + "ms (demand=" + decision.demandActive
                                + ", latched=" + decision.stallLatched + ")");
                        nextSleepMillis = wanted;
                    }
                }

                // ---- 加载期门：tick 还没开始/还没前进 → 只探测、只记录（限频），不修复 ----
                // 必须在下面"最小间隔/退避"之前判：门关着的时候 tampered 可以为真，
                // 但 repairDue 一定是 false；用门自己的 phase 记一行 repair.deferred。
                if (decision.repairDeferred) {
                    long deferLogAt = nowMs;
                    if (!repairGate.reason.equals(lastDeferPhase)
                            || deferLogAt - lastDeferLogMs >= DEFER_LOG_INTERVAL_MILLIS) {
                        lastDeferPhase = repairGate.reason;
                        lastDeferLogMs = deferLogAt;
                        AgentLog.infoAlways("repair.deferred phase=" + repairGate.reason
                                + " tampered=1 stalled=" + stalledRounds
                                + " hookCalls=" + sample.hookCalls
                                + " tickCalls=" + sample.tickCalls
                                + " (probe only; waiting for a stable tick advance)"
                                + " " + AgentLog.sinceAttach());
                    }
                    continue;
                }
                lastDeferPhase = null;

                // A detected tamper still has to wait for the minimum repair interval; doing
                // otherwise turns a 200ms probe into a 200ms retransform loop. After a *successful*
                // repair the backoff interval is enforced too, so repeated overwrites are repaired
                // at 30→60→120s instead of every probe cycle (R-EOL-12).
                boolean backoffBlocked = decision.tampered && nowMs < tamperNotBeforeMs;
                if (decision.tampered && (!decision.repairDue || backoffBlocked)) {
                    if (!tamperDeferLogged) {
                        tamperDeferLogged = true;
                        AgentLog.infoAlways("[tamper] detected but repair deferred: "
                                + (backoffBlocked
                                        ? "backoff remaining=" + (tamperNotBeforeMs - nowMs) + "ms"
                                        : "min interval="
                                                + WatchdogGate.minRepairIntervalMillis(probeMillis)
                                                + "ms elapsed=" + (nowMs - lastRepairMs) + "ms")
                                + " " + AgentLog.sinceAttach());
                    }
                    continue;
                }
                tamperDeferLogged = false;

                boolean tamperThisRound = decision.tampered;
                // Timer re-application runs only while no tamper is already pending; when a
                // stall is latched, detection (and the tamper schedule) owns the timing.
                boolean timerDue = nowMs - lastRepairMs >= repairInterval * 1000L;
                boolean repairDue = initialApplyPending || tamperThisRound || timerDue;
                if (!repairDue) {
                    continue;
                }
                // 加载期门（非 tamper 路径）：初始整轮应用与"静默期重放"同样是 retransform，
                // 必须等 tick 心跳开始并前进过。tamper 路径已在上面用 decision.repairDeferred
                // 拦过一次；这里再挡一次，保证没有任何一条修复路径能绕开这道门。
                if (!repairGate.allowRepair) {
                    if (!repairGate.reason.equals(lastDeferPhase)
                            || nowMs - lastDeferLogMs >= DEFER_LOG_INTERVAL_MILLIS) {
                        lastDeferPhase = repairGate.reason;
                        lastDeferLogMs = nowMs;
                        AgentLog.infoAlways("repair.deferred phase=" + repairGate.reason
                                + " item=" + (initialApplyPending ? "initial-apply" : "timer")
                                + " hookCalls=" + sample.hookCalls
                                + " tickCalls=" + sample.tickCalls
                                + " (probe only; waiting for a stable tick advance)"
                                + " " + AgentLog.sinceAttach());
                    }
                    continue;
                }
                lastDeferPhase = null;

                int applied = 0;
                int skipped = 0;
                int redefined = 0;
                int retransformed = 0;
                boolean diagRound = false;
                // "初始整轮应用"与普通修复走不同路径选择：首次必须用链上 retransform，
                // 之后才优先 redefine。initialApplyPending 可能推迟到第 2+ 个探针（等门打开），
                // 因此不能再用"第一轮"这个标志来判断。
                boolean bootstrapRepair = initialApplyPending;
                // A repair prefers redefineClasses: it applies our cached bytes directly and does
                // not walk the transformer chain, so a transformer registered later by *another*
                // java agent (its own JPLIS environment always runs after ours) cannot overwrite
                // the result inside the same pass.
                boolean useRedefine = !bootstrapRepair && preferredPath == PATH_REDEFINE;
                Set<String> needsRetransform = new LinkedHashSet<>();
                String pathUsed = useRedefine ? "redefine" : "retransform";
                // If a tail reclaim environment exists, every chain write-back must happen inside
                // its armed window; otherwise the opponent's later hook wins again.
                if (reclaimEnvInstalled) {
                    armReclaim(15_000L);
                }
                AgentLog.setQuiet(true);
                try {
                    if (tamperThisRound) {
                        AgentDiagnostics.beginRound("tamper-repair");
                        diagRound = true;
                        // The stall is a behavioural fact regardless of the repair path.
                        String reason = WatchdogGate.TAMPER_REASON_INJECTION_OVERWRITTEN;
                        AgentLog.infoAlways("[tamper] hook counter stalled at " + sample.hookCalls
                                + " for " + stalledRounds + " probe(s), tickCalls="
                                + sample.tickCalls + " reason=" + reason + " -> re-applying"
                                + " " + AgentLog.sinceAttach());
                        // 新签名带原因；老 mod 侧没有这个重载时退回旧签名，避免 NoSuchMethod。
                        boolean reported = bridgeCall(instrumentation, targets, "reportTamper",
                                new Class<?>[]{long.class, String.class},
                                new Object[]{(long) stalledRounds, reason});
                        if (!reported) {
                            bridgeCall(instrumentation, targets, "reportTamper",
                                    new Class<?>[]{long.class},
                                    new Object[]{(long) stalledRounds});
                        }
                    }

                    // ---- path 1: redefine with our own last produced bytes (preferred) ----
                    if (useRedefine) {
                        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
                            String name = loaded.getName();
                            if (!targets.contains(name) || !instrumentation.isModifiableClass(loaded)) {
                                continue;
                            }
                            if (System.nanoTime() - roundStart > ROUND_BUDGET_NANOS) {
                                skipped++;
                                needsRetransform.add(name);
                                continue;
                            }
                            byte[] cached = GuardTransformer.redefinableBytes(name);
                            if (cached == null) {
                                // No structure-safe patch for this class (or none yet): only the
                                // chain path can re-apply it.
                                needsRetransform.add(name);
                                continue;
                            }
                            try {
                                instrumentation.redefineClasses(new ClassDefinition(loaded, cached));
                                applied++;
                                redefined++;
                            } catch (Throwable t) {
                                // UnsupportedOperationException / UnmodifiableClassException and
                                // anything else: never swallow it, degrade to the chain path.
                                needsRetransform.add(name);
                                AgentLog.warn("redefine failed for " + name + " ("
                                        + t.getClass().getSimpleName()
                                        + (t.getMessage() == null ? "" : ": " + t.getMessage())
                                        + "); falling back to re-register + retransform");
                            }
                        }
                        if (redefined > 0) {
                            pathUsed = needsRetransform.isEmpty() ? "redefine" : "redefine+retransform";
                        } else {
                            // Redefine bought us nothing this round; the verification step will
                            // advance to the next path if the hook does not come back.
                            pathUsed = "retransform";
                            AgentLog.warn("redefine restored no target class this round;"
                                    + " the chain path is used as this round's fallback");
                        }
                    }

                    // ---- path 2: chain re-application (bootstrap, or redefine fallback) ----
                    boolean retransformAll = !useRedefine;
                    if (retransformAll || !needsRetransform.isEmpty()) {
                        if (retransformAll) {
                            needsRetransform.clear();
                            for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
                                if (targets.contains(loaded.getName())) {
                                    needsRetransform.add(loaded.getName());
                                }
                            }
                        }
                        if (tamperThisRound && !needsRetransform.isEmpty()) {
                            boolean removed = instrumentation.removeTransformer(active);
                            if (!removed) {
                                // Different failure mode: the instance is gone from the list.
                                bridgeCall(instrumentation, targets, "reportTamper",
                                        new Class<?>[]{long.class, String.class},
                                        new Object[]{(long) stalledRounds,
                                                WatchdogGate.TAMPER_REASON_TRANSFORMER_REMOVED});
                                AgentLog.warn("our transformer was no longer registered"
                                        + " (removed=false); re-registering a fresh instance");
                            }
                            active = new GuardTransformer(mode, targets, mapping);
                            instrumentation.addTransformer(active, true);
                            // canary 排在"重新注册的我方实例"之后，看到的才是链尾（最终）字节。
                            AgentDiagnostics.installCanary(instrumentation, targets);
                            AgentLog.infoAlways("[tamper] transformer re-registered (removed="
                                    + removed + ") " + AgentLog.sinceAttach());
                        }
                        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
                            String name = loaded.getName();
                            if (!needsRetransform.contains(name)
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
                                retransformed++;
                            } catch (Throwable ignored) {
                                // a busy or unmodifiable class is simply retried next round
                            }
                        }
                    }
                } finally {
                    AgentLog.setQuiet(false);
                    if (diagRound) {
                        AgentDiagnostics.endRound();
                    }
                }

                long tookMillis = (System.nanoTime() - roundStart) / 1_000_000L;
                // Only warn when the budget actually cut the round short: a full six-class round
                // naturally costs ~0.5s, and warning on that alone is pure noise.
                if (skipped > 0) {
                    AgentLog.warn("watchdog round hit its budget: took=" + tookMillis
                            + "ms skipped=" + skipped);
                }
                if (tamperThisRound) {
                    AgentLog.infoAlways("[repair] tamper path=" + pathUsed
                            + " redefined=" + redefined
                            + " retransformed=" + retransformed
                            + " fallback=" + needsRetransform.size()
                            + " " + AgentLog.sinceAttach());
                }
                AgentLog.infoAlways("watchdog round: applied=" + applied + " skipped=" + skipped
                        + " took=" + tookMillis + "ms hookCalls=" + sample.hookCalls
                        + " tickCalls=" + sample.tickCalls
                        + " probeMs=" + probeMillis
                        + " repairInterval=" + repairInterval + "s"
                        + " path=" + pathUsed + " redefined=" + redefined
                        + " retransformed=" + retransformed
                        + (tamperThisRound ? " (tamper)" : "")
                        + " " + AgentLog.sinceAttach());
                bridgeCall(instrumentation, targets, "reportReplay",
                        new Class<?>[]{int.class, long.class},
                        new Object[]{applied, tookMillis});
                // 每轮都重新对账一次：降级/重放之后，mod 侧的“哪些入口由 agent 接管”必须跟着变。
                reportAppliedInjections(instrumentation, targets, active);

                lastRepairMs = System.nanoTime() / 1_000_000L;
                // Interval used for *this* repair round; the next tamper repair waits this long.
                long tamperSpacingSeconds = repairInterval;
                // 首次整轮应用是初始化，不消耗退避档位；之后每次修复（tamper 或静默期）按
                // 15→30→60→120s 倍增。只有预算截断（skipped>0）回落到 base，避免慢轮继续拉长。
                if (skipped > 0) {
                    repairInterval = baseIntervalSeconds;
                } else if (!bootstrapRepair) {
                    repairInterval = WatchdogGate.nextRepairIntervalSeconds(
                            repairInterval, baseIntervalSeconds, false);
                }
                // 初始整轮应用已经完成：之后的轮次按普通修复/退避语义处理。
                initialApplyPending = false;
                // 修复不解除停滞锁存：修复是否真的生效由后续探针验证（hook 恢复增长才会
                // ADVANCING 并清锁存）。否则对手可以"等我们修一次"就把判定逃掉。
                if (tamperThisRound) {
                    // A repair is one attempt, not a permanent state: require another two
                    // stalled probes before paying the expensive path again.
                    stalledRounds = 0;
                    // Space out consecutive tamper repairs by the (already doubled) backoff.
                    tamperNotBeforeMs = lastRepairMs + tamperSpacingSeconds * 1000L;
                    // Closed loop: a repair is not "successful" because it threw no exception.
                    // Watch the next probes and only then declare it effective (R-EOL-12).
                    repairAttempts++;
                    lastRepairPath = pathUsed;
                    verifyProbesRemaining = VERIFY_PROBES;
                    verifyProbesSeen = 0;
                    verifyBaselineHooks = sample.hookCalls;
                    verifyBaselineTicks = sample.tickCalls;
                }
            }
        }, "ss-agent-watchdog");
        thread.setDaemon(true);
        thread.start();
        AgentLog.infoAlways("watchdog started (base interval=" + baseIntervalSeconds + "s, probe="
                + (probeMillis > 0 ? probeMillis + "ms" : "at repair interval")
                + ", probeActive=" + (probeMillis > 0 ? activeProbeMillis + "ms" : "off")
                + ", demandWindow=" + demandWindowMillis + "ms"
                + ", reclaimMax=" + reclaimMax
                + ", max " + MAX_INTERVAL_SECONDS + "s, round budget "
                + (ROUND_BUDGET_NANOS / 1_000_000L) + "ms, tamper min interval="
                + WatchdogGate.minRepairIntervalMillis(probeMillis) + "ms)"
                + " " + AgentLog.sinceAttach());
    }

    /** 一次探针读到的两个计数器 + 一条可选的 L0 取证请求；{@code -1} = 读不到。 */
    private static final class ProbeSample {
        final long hookCalls;
        final long tickCalls;
        /** 模组侧排队的"取证用 retransform"目标类名；{@code null} = 没有请求。 */
        final String dumpTarget;
        /** 模组侧排队的 L2 回滚请求（token\0class\0method\0desc\0sha12）；{@code null} = 没有。 */
        final String l2Request;
        /** L0 当前判为 {@code SEMANTIC_REPLACED} 的项数；{@code -1} = 桥接不可用。 */
        final int contractReplaced;

        ProbeSample(long hookCalls, long tickCalls) {
            this(hookCalls, tickCalls, null, null, -1);
        }

        ProbeSample(long hookCalls, long tickCalls, String dumpTarget) {
            this(hookCalls, tickCalls, dumpTarget, null, -1);
        }

        ProbeSample(long hookCalls, long tickCalls, String dumpTarget, String l2Request) {
            this(hookCalls, tickCalls, dumpTarget, l2Request, -1);
        }

        ProbeSample(long hookCalls, long tickCalls, String dumpTarget, String l2Request,
                    int contractReplaced) {
            this.hookCalls = hookCalls;
            this.tickCalls = tickCalls;
            this.dumpTarget = dumpTarget;
            this.l2Request = l2Request;
            this.contractReplaced = contractReplaced;
        }
    }

    /**
     * Reflective read of {@code AgentHooks.hookCallCount()} and
     * {@code AgentHooks.serverTickCount()} through a target class's loader.
     *
     * <p><b>Steady state = two reflective calls, zero class enumeration.</b> The bridge
     * {@link Class} and both {@link Method} handles are cached per class loader
     * ({@link #bridgeHolders}). Only a cache miss (never populated, or an invocation threw)
     * pays {@link Instrumentation#getAllLoadedClasses()} + {@code Class.forName} + two
     * {@code getMethod}s. This is what makes the 500ms active probe affordable.
     *
     * <p><b>Cache invalidation</b>: an invocation failure (loader replaced, method removed or
     * renamed, access changed) drops the cached holder set and re-discovers it in the same
     * probe. A retransform/redefine keeps the same {@link Class} object, so repairs do not
     * invalidate the cache.
     */
    private static ProbeSample readProbe(Instrumentation instrumentation, Set<String> targets) {
        BridgeHolder[] cached = bridgeHolders;
        boolean stale = false;
        for (BridgeHolder holder : cached) {
            try {
                return new ProbeSample(
                        ((Long) holder.hookCount.invoke(null)).longValue(),
                        ((Long) holder.tickCount.invoke(null)).longValue(),
                        pollDumpTarget(holder),
                        pollL2Request(holder),
                        pollContractReplaced(holder));
            } catch (Throwable failed) {
                // 这个 loader 的句柄不可用了：标记失效，本探针回退到一次全量枚举。
                stale = true;
            }
        }
        if (stale) {
            bridgeHolders = new BridgeHolder[0];
        }
        LinkedHashMap<ClassLoader, BridgeHolder> found = new LinkedHashMap<>();
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (!targets.contains(loaded.getName())) {
                continue;
            }
            ClassLoader loader = loaded.getClassLoader();
            if (loader == null || found.containsKey(loader)) {
                continue;
            }
            try {
                Class<?> hooks = Class.forName(BRIDGE_CLASS, false, loader);
                Method hookCount = hooks.getMethod("hookCallCount");
                Method tickCount = hooks.getMethod("serverTickCount");
                BridgeHolder holder = new BridgeHolder(loader, hooks, hookCount, tickCount,
                        optionalMethod(hooks, "consumeContractDumpTarget"),
                        optionalMethod(hooks, "consumeContractL2Rollback"),
                        optionalMethod(hooks, "contractReplacedCount"));
                // 先试读一次：读得到才放进缓存，避免把"类在但桥接未初始化"的 loader 固化。
                ProbeSample sample = new ProbeSample(
                        ((Long) hookCount.invoke(null)).longValue(),
                        ((Long) tickCount.invoke(null)).longValue(),
                        pollDumpTarget(holder),
                        pollL2Request(holder),
                        pollContractReplaced(holder));
                found.put(loader, holder);
                bridgeHolders = found.values().toArray(new BridgeHolder[0]);
                return sample;
            } catch (Throwable ignored) {
                // 这个 loader 看不到桥接类（或还没有可用方法）：继续找下一个。
            }
        }
        bridgeHolders = found.values().toArray(new BridgeHolder[0]);
        return new ProbeSample(-1L, -1L);
    }

    /** 可选桥接方法：老版本模组没有它就返回 {@code null}（不刷日志、不重试）。 */
    private static Method optionalMethod(Class<?> hooks, String name) {
        try {
            return hooks.getMethod(name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 取走模组侧排队的 L0 取证请求；没有请求 / 老版本模组 / 调用失败都返回 {@code null}。
     *
     * <p>这是每个探针<b>唯一</b>可能多付的反射调用（老版本模组连这一条都没有）。它只取一个字符串，
     * 不触发任何类变换；真正的 retransform 由主循环按"加载期不修复"的门决定。
     */
    private static String pollDumpTarget(BridgeHolder holder) {
        if (holder.dumpRequest == null) {
            return null;
        }
        try {
            Object value = holder.dumpRequest.invoke(null);
            return value instanceof String name && !name.isBlank() ? name : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 取走模组侧排队的 L2 回滚请求；没有请求/老版本模组/失败都返回 {@code null}。 */
    private static String pollL2Request(BridgeHolder holder) {
        if (holder.l2Request == null) {
            return null;
        }
        try {
            Object value = holder.l2Request.invoke(null);
            return value instanceof String request && !request.isBlank() ? request : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 取 L0 的"语义被替换项数"；老版本模组/失败返回 -1（S3′ 只用 tamper 触发）。 */
    private static int pollContractReplaced(BridgeHolder holder) {
        if (holder.contractReplaced == null) {
            return -1;
        }
        try {
            Object value = holder.contractReplaced.invoke(null);
            return value instanceof Integer count ? count : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /**
     * Best-effort reflective call into the mod-side bridge, so the agent can report its own
     * state (tamper / replay) for {@code /starsword agent status} and the in-game notice.
     *
     * @return {@code true} if a bridge class accepted the call
     */
    private static boolean bridgeCall(Instrumentation instrumentation, Set<String> targets,
                                      String method, Class<?>[] types, Object[] args) {
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (!targets.contains(loaded.getName())) {
                continue;
            }
            try {
                Class<?> hooks = Class.forName(BRIDGE_CLASS, false, loaded.getClassLoader());
                hooks.getMethod(method, types).invoke(null, args);
                return true;
            } catch (Throwable ignored) {
                // the mod may not be initialised yet; reporting is best-effort
            }
        }
        return false;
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

    /**
     * Parse {@code watchdogprobe}. {@code 0} is a legal "no separate probe" value; anything else
     * is clamped into the supported range so a typo cannot turn the probe into a hot loop or
     * silently disable it.
     */
    private static int parseProbeMillis(String value) {
        int millis = parseInt(value, DEFAULT_PROBE_MILLIS);
        if (millis == 0) {
            return 0;
        }
        return Math.max(MIN_PROBE_MILLIS, Math.min(millis, MAX_PROBE_MILLIS));
    }

    /**
     * Parse {@code watchdogprobe.active}。范围 200..{@code watchdogprobe}；当普通探针为
     * {@code 0}（与修复同周期）时自适应无意义，返回 {@code 0}。
     */
    private static int parseActiveProbeMillis(String value, int normalProbeMillis) {
        if (normalProbeMillis <= 0) {
            return 0;
        }
        int millis = parseInt(value, DEFAULT_ACTIVE_PROBE_MILLIS);
        return Math.max(MIN_PROBE_MILLIS, Math.min(millis, normalProbeMillis));
    }

    /** Parse {@code demandwindow}。{@code 0} 保留为"退化旧 armed 语义"（只用于反向验证）。 */
    private static long parseDemandWindowMillis(String value) {
        long millis = parseInt(value, (int) WatchdogGate.DEFAULT_DEMAND_WINDOW_MILLIS);
        return Math.max(0L, millis);
    }

    /** Parse {@code tickgatetimeoutms}。{@code <=0} 关闭超时降级。 */
    private static long parseTickGateTimeoutMillis(String value) {
        long millis = parseInt(value, (int) WatchdogGate.DEFAULT_TICK_GATE_TIMEOUT_MILLIS);
        return Math.max(0L, millis);
    }

    /** Parse {@code reclaimmax}。{@code 0} = 禁止 reclaim；负数按 0 处理。 */
    private static int parseReclaimMax(String value) {
        int max = parseInt(value, DEFAULT_RECLAIM_MAX);
        return Math.max(0, max);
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
