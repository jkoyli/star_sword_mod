import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P5 “黏性夹具”的纯内存模型（离线，无 MC / Forge / native / 真实 class 文件）。
 *
 * <p>它只模拟 P5 需要证明的时序性质：
 * <ul>
 *   <li>{@link Env}：jvmti env，按创建顺序登记；后创建的 env 的 transformer
 *       在链上更晚说话（{@code 最后说话 = 最后创建者赢}）。</li>
 *   <li>{@link TransformerChain}：{@code redefine(className, bytes)} 依次跑所有
 *       env 的 hook，最后一个返回非 null 的 env 赢，返回“最终生效字节”。</li>
 *   <li>{@link TargetClass}：用 byte[] 模拟 original（对手 jar 快照）与 standard
 *       （我方标准字节），不要求真实 class 文件。</li>
 *   <li>{@link Neutralizer}：只作用于“目标全部插件型类 + 自愈类”，把方法体改成
 *       默认返回（{@link TargetClass#hollowBytes()}）。</li>
 *   <li>{@link FreshLoader}：每 tick 从 jar 快照重载 original 字节，模拟对手
 *       约 5s 一轮的刷新。</li>
 *   <li>{@link World#attachLate(String)}：更晚创建 env，可把链尾改回对手
 *       （{@code chainTail=false}）；attachguard=block 后拒绝该 attach。</li>
 *   <li>{@link Guard}：CFLH 开关 + 四态归约（OFF/REPORT/NEUTRALIZED/CONTESTED/
 *       UNAVAILABLE）。</li>
 *   <li>{@link SelfGuard}：夹具 hollow 我方类时，report 只记录
 *       {@code selfguard.tampered}，restore 把 standard 字节顶回。</li>
 * </ul>
 *
 * <p>本文件只供 {@code tools/StickyFixtureTest.java} 使用，不接入产品代码。
 */
public final class BootTimingFixture {

    /** 我方 env 的 owner 名。 */
    public static final String OWNER_OURS = "ours";

    public static final String EVENT_ATTACH_BLOCKED = "attachguard.blocked";
    public static final String EVENT_SELF_TAMPERED = "selfguard.tampered";
    public static final String EVENT_SELF_RESTORED = "selfguard.restored";

    private BootTimingFixture() {
    }

    /** P5 验收口径里的状态机（四态之外另保留未武装 OFF / 只记录 REPORT）。 */
    public enum GuardState {
        OFF,
        REPORT,
        NEUTRALIZED,
        CONTESTED,
        UNAVAILABLE
    }

    /** 一个 env 的 transformer hook；返回 null 表示本 env 不发言。 */
    @FunctionalInterface
    public interface Hook {
        byte[] transform(TargetClass target, byte[] incoming);
    }

    public static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    public static String text(byte[] raw) {
        return raw == null ? "<null>" : new String(raw, StandardCharsets.UTF_8);
    }

    public static boolean same(byte[] left, byte[] right) {
        return Arrays.equals(left, right);
    }

    /** 证据用短哈希（前 12 个 hex）。 */
    public static String sha12(byte[] raw) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw);
            StringBuilder out = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                out.append(Character.forDigit((b >>> 4) & 0x0f, 16));
                out.append(Character.forDigit(b & 0x0f, 16));
            }
            return out.substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 missing", e);
        }
    }

    // ------------------------------------------------------------------
    // TargetClass：original（对手 jar 快照）/ standard（我方标准）/ hollow
    // ------------------------------------------------------------------

    public static final class TargetClass {
        private final String name;
        private final byte[] original;
        private final byte[] standard;
        private final boolean pluginType;
        private final boolean selfHeal;
        private final boolean ours;
        private byte[] current;

        private TargetClass(String name, byte[] original, byte[] standard,
                            boolean pluginType, boolean selfHeal, boolean ours) {
            this.name = name;
            this.original = original.clone();
            this.standard = standard.clone();
            this.pluginType = pluginType;
            this.selfHeal = selfHeal;
            this.ours = ours;
            this.current = this.original.clone();
        }

        public String name() {
            return name;
        }

        public boolean pluginType() {
            return pluginType;
        }

        public boolean selfHeal() {
            return selfHeal;
        }

        public boolean ours() {
            return ours;
        }

        public byte[] originalBytes() {
            return original.clone();
        }

        public byte[] standardBytes() {
            return standard.clone();
        }

        public byte[] currentBytes() {
            return current.clone();
        }

        /** 方法体全部改成默认返回后的模拟字节（每类稳定、可逐字节比较）。 */
        public byte[] hollowBytes() {
            return bytes("class " + name + " {\n"
                    + "  // star_sword neutralize: every method body -> return default;\n"
                    + "  // original/standard bodies are gone from memory\n"
                    + "}\n");
        }

        public boolean isHollow() {
            return same(current, hollowBytes());
        }

        public boolean isOriginal() {
            return same(current, original);
        }

        public boolean isStandard() {
            return same(current, standard);
        }

        public String currentText() {
            return text(current);
        }

        private void setCurrentBytes(byte[] next) {
            this.current = next.clone();
        }
    }

    // ------------------------------------------------------------------
    // Env / TransformerChain
    // ------------------------------------------------------------------

    public static final class Env {
        private final int seq;
        private final String owner;
        private final boolean trusted;
        private final Hook hook;
        private boolean disabled;

        private Env(int seq, String owner, boolean trusted, Hook hook) {
            this.seq = seq;
            this.owner = owner;
            this.trusted = trusted;
            this.hook = hook;
        }

        public int seq() {
            return seq;
        }

        public String owner() {
            return owner;
        }

        public boolean trusted() {
            return trusted;
        }

        public boolean disabled() {
            return disabled;
        }

        private byte[] transform(TargetClass target, byte[] incoming) {
            if (disabled || hook == null) {
                return null;
            }
            return hook.transform(target, incoming);
        }
    }

    public static final class TransformerChain {
        private final List<Env> envs = new ArrayList<>();
        private int sequence;
        private boolean cflh = true;
        private Env lastWriter;

        /** 按创建顺序追加 env；后创建的 env 在链上更晚执行。 */
        public Env newEnv(String owner, boolean trusted, Hook hook) {
            Env env = new Env(++sequence, owner, trusted, hook);
            envs.add(env);
            return env;
        }

        public List<Env> envs() {
            return Collections.unmodifiableList(envs);
        }

        public Env tail() {
            for (int i = envs.size() - 1; i >= 0; i--) {
                Env env = envs.get(i);
                if (!env.disabled()) {
                    return env;
                }
            }
            return null;
        }

        public boolean tailOwnedBy(String owner) {
            Env tail = tail();
            return tail != null && owner.equals(tail.owner());
        }

        public void setCflhEnabled(boolean enabled) {
            this.cflh = enabled;
        }

        public boolean cflhEnabled() {
            return cflh;
        }

        public Env lastWriter() {
            return lastWriter;
        }

        /**
         * 模拟一次 ClassFileLoadHook 链：从 {@code incoming} 开始，按 env 创建顺序
         * 依次询问；最后一个返回非 null 的 env 决定最终生效字节。
         *
         * @return 最终生效字节（同时写回 target.current）
         */
        public byte[] redefine(TargetClass target, byte[] incoming) {
            byte[] effective = incoming.clone();
            lastWriter = null;
            if (cflh) {
                for (Env env : envs) {
                    byte[] out = env.transform(target, effective);
                    if (out != null) {
                        effective = out.clone();
                        lastWriter = env;
                    }
                }
            }
            target.setCurrentBytes(effective);
            return target.currentBytes();
        }
    }

    // ------------------------------------------------------------------
    // World：把目标类、链、neutralizer、fresh loader、guard 装在一起
    // ------------------------------------------------------------------

    public static final class World {
        private final String label;
        private final Map<String, TargetClass> classes = new LinkedHashMap<>();
        private final Map<String, byte[]> jarSnapshot = new LinkedHashMap<>();
        private final TransformerChain chain = new TransformerChain();
        private final Neutralizer neutralizer = new Neutralizer();
        private final Guard guard = new Guard();
        private final SelfGuard selfGuard = new SelfGuard();
        private final FreshLoader freshLoader = new FreshLoader();
        private final List<String> events = new ArrayList<>();
        private int reloadRounds;

        public World(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        public TargetClass addClass(String name, String originalText, String standardText,
                                    boolean pluginType, boolean selfHeal, boolean ours) {
            if (classes.containsKey(name)) {
                throw new IllegalArgumentException("duplicate target class: " + name);
            }
            TargetClass target = new TargetClass(name, bytes(originalText), bytes(standardText),
                    pluginType, selfHeal, ours);
            classes.put(name, target);
            jarSnapshot.put(name, target.originalBytes());
            return target;
        }

        /** 对手 jar 里的插件型类（neutralize 目标）。 */
        public TargetClass addPluginClass(String name) {
            return addClass(name,
                    "original jar bytes for " + name + ": invoke System.exit(0);",
                    "standard bytes for " + name + ": invoke return;",
                    true, false, false);
        }

        /** 自愈类（neutralize 的第二个目标集合）。 */
        public TargetClass addSelfHealClass(String name) {
            return addClass(name,
                    "shipped self-heal bytes for " + name + ": repair();",
                    "standard self-heal bytes for " + name + ": repair(); verify();",
                    false, true, true);
        }

        /** 我方普通类（T5 selfguard 的被篡改对象，不属于 neutralize 目标）。 */
        public TargetClass addOwnClass(String name) {
            return addClass(name,
                    "shipped own bytes for " + name + ": guard();",
                    "standard own bytes for " + name + ": guard(); verify();",
                    false, false, true);
        }

        public Collection<TargetClass> classes() {
            return Collections.unmodifiableCollection(classes.values());
        }

        public TargetClass classNamed(String name) {
            TargetClass target = classes.get(name);
            if (target == null) {
                throw new IllegalArgumentException("unknown target class: " + name);
            }
            return target;
        }

        public TransformerChain chain() {
            return chain;
        }

        public Neutralizer neutralizer() {
            return neutralizer;
        }

        public Guard guard() {
            return guard;
        }

        public SelfGuard selfGuard() {
            return selfGuard;
        }

        public FreshLoader freshLoader() {
            return freshLoader;
        }

        public List<String> events() {
            return Collections.unmodifiableList(events);
        }

        public void clearEvents() {
            events.clear();
        }

        public boolean hasEventPrefix(String prefix) {
            for (String event : events) {
                if (event.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }

        public int reloadRounds() {
            return reloadRounds;
        }

        public byte[] snapshotBytes(String name) {
            byte[] snapshot = jarSnapshot.get(name);
            return snapshot == null ? null : snapshot.clone();
        }

        /** 我方 env：链上最后创建者（链尾），hook = neutralize。 */
        public Env attachOurs() {
            return chain.newEnv(OWNER_OURS, true, neutralizer::apply);
        }

        /**
         * 更晚创建 env（对手）。若 attachguard=block 已武装，则拒绝并记录
         * {@code attachguard.blocked}；否则新 env 成为链尾（chainTail=false），
         * 其 hook 把类恢复成 original 字节。
         */
        public Env attachLate(String owner) {
            if (!guard.allowAttach(owner)) {
                events.add(EVENT_ATTACH_BLOCKED + " owner=" + owner);
                return null;
            }
            Env env = chain.newEnv(owner, false, (target, incoming) -> target.originalBytes());
            guard.observe();
            return env;
        }

        /** FreshLoader 的一轮：从 jar 快照重载 original，再跑整条 transformer 链。 */
        public void reloadAll() {
            reloadRounds++;
            for (TargetClass target : classes.values()) {
                byte[] snapshot = jarSnapshot.get(target.name());
                chain.redefine(target, snapshot == null ? target.originalBytes() : snapshot);
            }
            guard.afterReload();
        }

        /** 立即重新施加 neutralize（不经过 jar reload）。 */
        public void reassertNeutralization() {
            for (TargetClass target : classes.values()) {
                chain.redefine(target, target.currentBytes());
            }
        }

        /** 夹具动作：模拟对手把“我方类”hollow 掉。 */
        public void fixtureHollow(TargetClass target) {
            target.setCurrentBytes(target.hollowBytes());
        }

        // ------------------------------------------------------------------
        // Neutralizer / FreshLoader
        // ------------------------------------------------------------------

        public final class Neutralizer {
            private int applications;
            private final Map<String, Integer> perClass = new LinkedHashMap<>();

            /** 目标集合 = 目标全部插件型类 + 自愈类。 */
            public boolean isTarget(TargetClass target) {
                return target.pluginType() || target.selfHeal();
            }

            public byte[] apply(TargetClass target, byte[] incoming) {
                if (!isTarget(target)) {
                    return null;
                }
                applications++;
                perClass.merge(target.name(), 1, Integer::sum);
                return target.hollowBytes();
            }

            public int applications() {
                return applications;
            }

            public int applicationsFor(String name) {
                return perClass.getOrDefault(name, 0);
            }

            public Map<String, Integer> perClass() {
                return Collections.unmodifiableMap(perClass);
            }
        }

        public final class FreshLoader {
            public void tick() {
                world().reloadAll();
            }

            public void run(int rounds) {
                for (int i = 0; i < rounds; i++) {
                    tick();
                }
            }

            public int rounds() {
                return reloadRounds;
            }

            private World world() {
                return World.this;
            }
        }

        // ------------------------------------------------------------------
        // Guard：CFLH 开关 + 状态机
        // ------------------------------------------------------------------

        public final class Guard {
            private GuardState state = GuardState.OFF;
            private final List<GuardState> history = new ArrayList<>();
            private String attachguard = "audit";
            private String pluginguard = "report";
            private boolean cflh = true;

            public GuardState state() {
                return state;
            }

            public String attachguardMode() {
                return attachguard;
            }

            public String pluginguardMode() {
                return pluginguard;
            }

            public boolean cflhEnabled() {
                return cflh;
            }

            public List<GuardState> stateHistory() {
                return Collections.unmodifiableList(history);
            }

            public int stateHistorySize() {
                return history.size();
            }

            /** 武装 neutralize（pluginguard=neutralize）并立即观察一次。 */
            public GuardState enableNeutralize() {
                pluginguard = "neutralize";
                world().reassertNeutralization();
                return observe();
            }

            /** 关/开 CFLH；关掉后即使 neutralize 已武装也只能是 UNAVAILABLE。 */
            public GuardState setCflhEnabled(boolean enabled) {
                cflh = enabled;
                world().chain().setCflhEnabled(enabled);
                return observe();
            }

            /** attachguard=block。这里没有 key/trust 自检，只模拟“拒绝晚到 env”的结果。 */
            public boolean armAttachGuardBlock() {
                attachguard = "block";
                observe();
                return true;
            }

            public boolean allowAttach(String owner) {
                if (!"block".equals(attachguard)) {
                    return true;
                }
                return OWNER_OURS.equals(owner);
            }

            GuardState afterReload() {
                return observe();
            }

            public GuardState observe() {
                state = computeState();
                history.add(state);
                return state;
            }

            private GuardState computeState() {
                if (!cflh) {
                    return GuardState.UNAVAILABLE;
                }
                if (!"neutralize".equals(pluginguard)) {
                    return GuardState.REPORT;
                }
                Env tail = world().chain().tail();
                if (tail == null || !tail.trusted() || !OWNER_OURS.equals(tail.owner())) {
                    return GuardState.CONTESTED;
                }
                for (TargetClass target : world().classes.values()) {
                    if (world().neutralizer().isTarget(target) && !target.isHollow()) {
                        return GuardState.CONTESTED;
                    }
                }
                return GuardState.NEUTRALIZED;
            }

            private World world() {
                return World.this;
            }
        }

        // ------------------------------------------------------------------
        // SelfGuard：fixture hollow 我方类时 report / restore
        // ------------------------------------------------------------------

        public final class SelfGuard {
            public enum Mode {
                REPORT,
                RESTORE
            }

            private Mode mode = Mode.REPORT;
            private int scans;
            private int tamperedCount;
            private int restoredCount;
            private final List<String> findings = new ArrayList<>();

            public Mode mode() {
                return mode;
            }

            public void setMode(Mode mode) {
                this.mode = mode;
            }

            public int scans() {
                return scans;
            }

            public int tamperedCount() {
                return tamperedCount;
            }

            public int restoredCount() {
                return restoredCount;
            }

            public List<String> findings() {
                return Collections.unmodifiableList(findings);
            }

            public List<SelfGuardResult> scanOwnClasses() {
                List<SelfGuardResult> results = new ArrayList<>();
                for (TargetClass target : world().classes.values()) {
                    if (target.ours()) {
                        results.add(scan(target));
                    }
                }
                return results;
            }

            public SelfGuardResult scan(TargetClass target) {
                scans++;
                boolean tampered = !target.isStandard();
                boolean restored = false;
                if (tampered) {
                    tamperedCount++;
                    String tamperedEvent = EVENT_SELF_TAMPERED + " class=" + target.name();
                    findings.add(tamperedEvent);
                    world().events.add(tamperedEvent);
                    if (mode == Mode.RESTORE) {
                        target.setCurrentBytes(target.standardBytes());
                        restored = true;
                        restoredCount++;
                        String restoredEvent = EVENT_SELF_RESTORED + " class=" + target.name();
                        findings.add(restoredEvent);
                        world().events.add(restoredEvent);
                    }
                }
                return new SelfGuardResult(target.name(), tampered, restored);
            }

            private World world() {
                return World.this;
            }
        }
    }

    public static final class SelfGuardResult {
        private final String className;
        private final boolean tampered;
        private final boolean restored;

        public SelfGuardResult(String className, boolean tampered, boolean restored) {
            this.className = className;
            this.tampered = tampered;
            this.restored = restored;
        }

        public String className() {
            return className;
        }

        public boolean tampered() {
            return tampered;
        }

        public boolean restored() {
            return restored;
        }
    }
}
