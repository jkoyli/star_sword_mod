package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.ProtectionDomain;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 诊断开关（默认关）：把"修复轮到底发生了什么"从"看起来 applied=6"变成可判定的证据。
 *
 * <p>为什么需要它：真机上 tamper 修复轮打印 {@code applied=6 / removed=true}，但被注入方法的
 * 行为没有回来。仅凭"6 个 retransform 没抛异常"无法区分三种完全不同的故障：
 * <ol>
 *   <li><b>a 链序</b>：我们的 transformer 跑了并产出了注入字节，但随后链上另一个 transformer
 *       在同一次 retransform 里把方法体改写掉（最后写入者获胜）；</li>
 *   <li><b>b 未应用</b>：我们产出了正确字节，但 JVM 没有应用它；</li>
 *   <li><b>c 没跑</b>：transformer 根本没被调用，或规则判定"无需注入"（没有产出）。</li>
 * </ol>
 *
 * <p>本类提供两件事，<b>只在 {@code -Dstar_sword.agent.diag=true} 时生效</b>：
 * <ul>
 *   <li>每个目标类的 transform 结果计数（请求 / 复用缓存 / 无注入 / 产出且含我方标记），
 *       在修复轮结束时打<b>一行聚合</b>（不逐类逐轮刷）；</li>
 *   <li>一个只在修复轮注册、<b>只读不改</b>的 canary transformer。它排在我们重新注册的实例之后，
 *       因此看到的是"链上最后一个 transformer 交出去的字节"＝最终会被应用的字节；把命中的目标类
 *       字节 dump 到 {@code star_sword.agent.diag.dir}，可用 {@code javap} 直接检查方法体里
 *       还有没有我方调用点（{@code AgentHooks}）。</li>
 * </ul>
 *
 * <p><b>边界</b>：canary 只读（{@code return null}）、只对 target 集合内的类记录、只 dump
 * 目标类；不遍历/删除/替换任何 transformer，不碰 JVM 内部结构。默认关闭时零注册、零行为变化。
 */
public final class AgentDiagnostics {

    /** 诊断总开关（系统属性，默认关）。 */
    static final String PROP_ENABLE = "star_sword.agent.diag";

    /** 运行期字节 dump 目录（ASCII 路径；缺省则不落盘，只打日志）。 */
    static final String PROP_DIR = "star_sword.agent.diag.dir";

    private static final boolean ENABLED = truthy(readProperty(PROP_ENABLE));
    private static final String DUMP_DIR = readProperty(PROP_DIR);
    private static final long DUMP_LIMIT_BYTES = 4L * 1024 * 1024;

    private static final Object ROUND_LOCK = new Object();
    private static volatile boolean roundActive;
    private static volatile String roundLabel = "";
    private static final Set<String> requested = ConcurrentHashMap.newKeySet();
    /** 本轮我们真正交出去的字节（类名 -> 输出字节哈希）。 */
    private static final java.util.Map<String, Long> outputs = new ConcurrentHashMap<>();
    private static final Set<String> reused = ConcurrentHashMap.newKeySet();
    private static final Set<String> noInjection = ConcurrentHashMap.newKeySet();
    private static final Set<String> alreadyInjected = ConcurrentHashMap.newKeySet();
    private static final Set<String> canaryClasses = ConcurrentHashMap.newKeySet();
    /** canary 看到的最终字节 == 我们自己交出去的字节。 */
    private static final Set<String> canaryMatches = ConcurrentHashMap.newKeySet();
    private static final LongAdder canaryCalls = new LongAdder();
    private static final LongAdder canaryDumps = new LongAdder();

    /** 最近一次自产出的字节（跨轮保留，用于诊断"最终字节是不是我们的"）。 */
    private static final java.util.Map<String, Long> LAST_OUTPUT = new ConcurrentHashMap<>();

    private AgentDiagnostics() {
    }

    /** 诊断是否开启。所有记录/注册都由它短路，关闭时开销只有一次 volatile 读。 */
    public static boolean enabled() {
        return ENABLED;
    }

    private static String readProperty(String key) {
        try {
            String value = System.getProperty(key);
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        } catch (Throwable ignored) {
            // 安全管理器/属性不可读：当成关闭
        }
        try {
            String env = System.getenv("STAR_SWORD_AGENT_DIAG");
            if (PROP_ENABLE.equals(key) && truthy(env)) {
                return "true";
            }
            String dir = System.getenv("STAR_SWORD_AGENT_DIAG_DIR");
            if (PROP_DIR.equals(key) && dir != null && !dir.isBlank()) {
                return dir.trim();
            }
        } catch (Throwable ignored) {
            // 无环境变量即关闭
        }
        return null;
    }

    private static boolean truthy(String value) {
        return value != null && ("1".equals(value) || "true".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value));
    }

    // ---------------------------------------------------------------- round accounting

    static void noteRequested(String binaryName) {
        if (ENABLED) {
            requested.add(binaryName);
        }
    }

    static void noteReused(String binaryName) {
        if (ENABLED) {
            reused.add(binaryName);
        }
    }

    static void noteNoInjection(String binaryName) {
        if (ENABLED) {
            noInjection.add(binaryName);
        }
    }

    static void noteAlreadyInjected(String binaryName) {
        if (ENABLED) {
            alreadyInjected.add(binaryName);
        }
    }

    /**
     * 记录"我们这一轮真正交出去的字节"。
     *
     * <p>用<b>字节哈希</b>而不是"常量池里有 AgentHooks 类名"来判定：Mixin 自己也会引用
     * {@code AgentHooks.hasAgentInjection} / {@code filterSetHealthArg}，用类名匹配会把
     * "只有 Mixin 的原始字节"误判成"我方已注入"（本轮第一次诊断就踩了这个假阳性）。
     */
    static void noteOutput(String binaryName, byte[] patched) {
        if (!ENABLED || patched == null) {
            return;
        }
        long value = hash(patched);
        outputs.put(binaryName, value);
        LAST_OUTPUT.put(binaryName, value);
    }

    private static long hash(byte[] bytes) {
        long value = 0xcbf29ce484222325L;
        for (byte b : bytes) {
            value ^= (b & 0xff);
            value *= 0x100000001b3L;
        }
        return value;
    }

    /** 开始一个聚合窗口（修复轮）。 */
    static void beginRound(String label) {
        if (!ENABLED) {
            return;
        }
        synchronized (ROUND_LOCK) {
            requested.clear();
            outputs.clear();
            reused.clear();
            noInjection.clear();
            alreadyInjected.clear();
            canaryClasses.clear();
            canaryMatches.clear();
            canaryCalls.reset();
            canaryDumps.reset();
            roundLabel = label;
            roundActive = true;
        }
    }

    /**
     * 结束聚合窗口并打一行聚合日志。
     *
     * <p>三个数字连起来读就是 a/b/c 的判据：
     * <pre>
     *   produced == 0                                  → c（transformer 没跑 / 规则判定无需注入）
     *   produced &gt; 0 且 finalOurs &lt; produced           → a（我们交出了字节，链尾看到的已被别人改写）
     *   produced &gt; 0 且 finalOurs == produced          → 结尾就是我们的字节（若行为仍错，落 b）
     * </pre>
     */
    static void endRound() {
        if (!ENABLED) {
            return;
        }
        String label;
        int req;
        int prod;
        int reusedCount;
        int none;
        int already;
        int canaryCount;
        int finalOurs;
        int calls;
        int dumps;
        Set<String> overwritten = new LinkedHashSet<>();
        synchronized (ROUND_LOCK) {
            if (!roundActive) {
                return;
            }
            roundActive = false;
            label = roundLabel;
            req = requested.size();
            prod = outputs.size();
            reusedCount = reused.size();
            none = noInjection.size();
            already = alreadyInjected.size();
            canaryCount = canaryClasses.size();
            finalOurs = canaryMatches.size();
            calls = (int) canaryCalls.sum();
            dumps = (int) canaryDumps.sum();
            for (String name : outputs.keySet()) {
                if (!canaryMatches.contains(name)) {
                    overwritten.add(name);
                }
            }
        }
        String verdict;
        if (prod == 0) {
            verdict = "c(no-output)";
        } else if (finalOurs < prod) {
            verdict = "a(chain-order)";
        } else {
            verdict = "tail-is-ours";
        }
        AgentLog.infoAlways("diag transform round=" + label
                + " requested=" + req
                + " produced=" + prod
                + " canaryCalls=" + calls
                + " canaryClasses=" + canaryCount
                + " finalOurs=" + finalOurs
                + " reused=" + reusedCount
                + " noInjection=" + none
                + " alreadyInjected=" + already
                + " dumps=" + dumps
                + " verdict=" + verdict
                + " " + AgentLog.sinceAttach());
        if (!overwritten.isEmpty()) {
            AgentLog.infoAlways("diag chain mismatch: our bytes were replaced before the chain tail: "
                    + joinShort(overwritten));
        }
        AgentLog.infoAlways("diag dump dir=" + (DUMP_DIR == null ? "<none>" : DUMP_DIR)
                + " files=" + dumps);
    }

    private static String joinShort(Set<String> names) {
        StringBuilder builder = new StringBuilder();
        int shown = 0;
        for (String name : names) {
            if (shown > 0) {
                builder.append(", ");
            }
            if (++shown > 8) {
                builder.append("...");
                break;
            }
            int dot = name.lastIndexOf('.');
            builder.append(dot < 0 ? name : name.substring(dot + 1));
        }
        return builder.toString();
    }

    // ---------------------------------------------------------------- canary

    /**
     * 在修复轮里、<b>重新注册我方 transformer 之后</b>注册一个只读 canary。
     *
     * <p>每次修复都新建一个实例：HotSpot 可能复用被移除 transformer 释放的槽位，复用同一个实例
     * 可能又落回旧位置；新实例没有旧槽位，才能可靠地排在链尾。canary 永远返回 {@code null}，
     * 不改变任何类；只有诊断目录可用时把命中的目标类字节 dump 出来（供 javap 检查）。
     */
    static void installCanary(Instrumentation instrumentation, Set<String> targets) {
        if (!ENABLED || instrumentation == null || targets == null) {
            return;
        }
        try {
            instrumentation.addTransformer(new ChainCanary(new LinkedHashSet<>(targets)), true);
            AgentLog.infoAlways("diag canary registered (read-only, tail of chain, targets="
                    + targets.size() + ") " + AgentLog.sinceAttach());
        } catch (Throwable t) {
            AgentLog.warn("diag canary registration failed", t);
        }
    }

    private static void recordCanary(String binaryName, byte[] bytes) {
        if (!ENABLED) {
            return;
        }
        canaryCalls.increment();
        canaryClasses.add(binaryName);
        Long ours = outputs.get(binaryName);
        if (ours == null) {
            ours = LAST_OUTPUT.get(binaryName);
        }
        if (ours != null && ours == hash(bytes)) {
            canaryMatches.add(binaryName);
        }
        if (roundActive) {
            dump(binaryName, bytes);
        }
    }

    private static void dump(String binaryName, byte[] bytes) {
        if (DUMP_DIR == null || bytes == null || bytes.length == 0 || bytes.length > DUMP_LIMIT_BYTES) {
            return;
        }
        try {
            Path dir = Paths.get(DUMP_DIR);
            Files.createDirectories(dir);
            String safe = binaryName.replace('/', '.').replace('\\', '.');
            Path file = dir.resolve(safe + ".canary.class");
            Files.write(file, bytes);
            canaryDumps.increment();
        } catch (IOException | RuntimeException e) {
            AgentLog.warn("diag dump failed for " + binaryName + ": " + e);
        }
    }

    /** 链尾只读观察者；对所有类都返回 null（不改变字节）。 */
    private static final class ChainCanary implements ClassFileTransformer {
        private final Set<String> targets;

        ChainCanary(Set<String> targets) {
            this.targets = targets;
        }

        @Override
        public byte[] transform(Module module, ClassLoader loader, String className,
                                Class<?> classBeingRedefined, ProtectionDomain protectionDomain,
                                byte[] classfileBuffer) {
            try {
                if (className == null || classfileBuffer == null) {
                    return null;
                }
                String binaryName = className.replace('/', '.');
                if (!targets.contains(binaryName)) {
                    return null;
                }
                recordCanary(binaryName, classfileBuffer);
            } catch (Throwable ignored) {
                // 观察者绝不把异常抛给 JVM
            }
            return null;
        }
    }
}
