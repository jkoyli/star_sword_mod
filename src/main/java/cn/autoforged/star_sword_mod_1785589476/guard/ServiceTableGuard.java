package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * <b>P4-F2 服务表闸门</b>：在 ModLauncher 的 ITS/LPS 服务表里区分“自己的 / 平台的 /
 * FML、Mixin、AT 的 / 未授权外来 jar 的”条目，report 只统计，enforce 只给出
 * <em>要摘掉的外来条目 + 要重新补回的我方条目</em>，不自己动 ModLauncher 内部表。
 *
 * <p>输入有两种来源，效果完全一致：
 * <ul>
 *   <li>{@link ServiceView}：测试或上层注入的只读视图（推荐，离线可回归）；</li>
 *   <li>{@link #reflective()}：真实环境适配器 —— 先走 {@link ServiceLoader}，再对
 *       {@code cpw.mods.modlauncher.Launcher} 单例做受控反射遍历，取
 *       {@link java.security.CodeSource} 作为 owner jar。拿不到就返回空表（fail-open）。</li>
 * </ul>
 *
 * <h2>判定顺序（E1–E7 永远优先）</h2>
 * <ol>
 *   <li>E3/E1/E2/E5 → {@code SELF}：类名属于本模组包，或 owner jar 就是本 jar/agent；</li>
 *   <li>W3 → {@code TRUSTED}：trust.jsonl 命中；</li>
 *   <li>FML / Mixin / AT → {@code PROTECTED_*}：按 provider 包名、owner jar 名或注入的
 *       {@code marker} 判定，<b>任何模式下都不摘</b>；</li>
 *   <li>E6 → {@code PLATFORM}：平台包前缀或 {@code libraries/} 下的 owner；</li>
 *   <li>E7 → {@code UNAUTHORIZED}：只有 owner 位于 {@code mods/}、且 E1–E6/W3 都不命中时；</li>
 *   <li>其余 → {@code UNKNOWN}：信息不足，保持原样。</li>
 * </ol>
 *
 * <h2>contested 与退避</h2>
 * <p>enforce 摘掉一条外来 provider 后，如果下一次扫描它又出现，记一次 contested，并按
 * <b>5s → 15s → 60s</b>（封顶 60s）退避；退避窗口内只报告不摘除，窗口结束后再执行。
 * 反复出现则逐级升级。时钟可注入（{@link #ServiceTableGuard(ServiceView, LongSupplier)}）。
 *
 * <h2>fail-open</h2>
 * <p>视图抛异常、单条分类抛异常、日志失败，都只计入 failures/skipped，返回“全部保留”的
 * plan；绝不因为本闸门让启动失败或误删条目。
 *
 * <p>纯 JDK + {@link SelfExempt}；不 import 任何 Minecraft/Forge 类。
 */
public final class ServiceTableGuard {

    /** ModLauncher 的 transformation service 接口。 */
    public static final String ITS = "cpw.mods.modlauncher.api.ITransformationService";
    /** ModLauncher 的 launch plugin service 接口。 */
    public static final String LPS = "cpw.mods.modlauncher.serviceapi.ILaunchPluginService";

    /** 策略/系统属性名（与其它 guard 的命名一致）。 */
    public static final String PROP_MODE = "star_sword.servicetable";

    /** contested 退避序列：5s → 15s → 60s，之后保持 60s。 */
    public static final long[] CONTESTED_BACKOFF_MS = {5_000L, 15_000L, 60_000L};

    /** 平台 provider 包前缀（E6）。 */
    private static final String[] PLATFORM_PREFIXES = {
            "java/", "javax/", "jdk/", "sun/",
            "net/minecraft/", "net/minecraftforge/", "cpw/mods/",
            "org/spongepowered/", "com/mojang/", "org/lwjgl/"
    };

    /** FML 相关 provider 包前缀：即使在 mods/ 里也保留。 */
    private static final String[] FML_PREFIXES = {
            "net/minecraftforge/fml/", "cpw/mods/fml/",
            "net/minecraftforge/eventbus/", "net/minecraftforge/registries/",
            "net/minecraftforge/network/"
    };

    /** Mixin 相关 provider 包前缀：即使在 mods/ 里也保留。 */
    private static final String[] MIXIN_PREFIXES = {
            "org/spongepowered/asm/mixin/", "org/spongepowered/mixin/"
    };

    /** AccessTransformer 相关 provider 包前缀：即使在 mods/ 里也保留。 */
    private static final String[] AT_PREFIXES = {
            "net/minecraftforge/accesstransformer/", "cpw/mods/accesstransformer/"
    };

    /** 反射遍历上限，防止把整个对象图拖进来。 */
    private static final int MAX_REFLECT_OBJECTS = 512;
    private static final int MAX_REFLECT_DEPTH = 2;

    private final ServiceView view;
    private final LongSupplier clock;

    private final Object scanLock = new Object();
    private final Map<String, Contest> contests = new LinkedHashMap<>();
    private final Set<String> removedKeys = new LinkedHashSet<>();

    private final AtomicLong scans = new AtomicLong();
    private final AtomicLong entriesSeen = new AtomicLong();
    private final AtomicLong removedTotal = new AtomicLong();
    private final AtomicLong readdPlanned = new AtomicLong();
    private final AtomicLong contestedTotal = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong skipped = new AtomicLong();

    private volatile Mode lastMode = Mode.REPORT;
    private volatile Plan lastPlan;

    /** 一个服务条目（只读投影）。 */
    public record ServiceEntry(String service, String providerClass, Path ownerJar,
                               String loader, String marker) {

        public ServiceEntry {
            service = service == null ? "" : service.trim();
            providerClass = providerClass == null ? ""
                    : providerClass.trim().replace('.', '/');
            loader = loader == null ? "" : loader;
            marker = marker == null ? "" : marker.trim().toLowerCase(Locale.ROOT);
        }

        public ServiceEntry(String service, String providerClass, Path ownerJar) {
            this(service, providerClass, ownerJar, "", "");
        }

        public ServiceEntry(String service, String providerClass, Path ownerJar, String marker) {
            this(service, providerClass, ownerJar, "", marker);
        }

        /** 稳定键：service + provider + owner 路径。 */
        public String key() {
            return service + "#" + providerClass + "#"
                    + (ownerJar == null ? "" : normalize(ownerJar.toString()));
        }

        public String simpleProvider() {
            int slash = providerClass.lastIndexOf('/');
            return slash < 0 ? providerClass : providerClass.substring(slash + 1);
        }

        public String ownerName() {
            if (ownerJar == null || ownerJar.getFileName() == null) {
                return "";
            }
            return ownerJar.getFileName().toString();
        }
    }

    /** 可注入的服务表视图。允许抛异常：调用方会 fail-open。 */
    public interface ServiceView {
        List<ServiceEntry> entries() throws Exception;
    }

    /** 运行模式。 */
    public enum Mode {
        REPORT, ENFORCE;

        public static Mode normalize(String raw) {
            if (raw == null) {
                return REPORT;
            }
            return "enforce".equalsIgnoreCase(raw.trim()) ? ENFORCE : REPORT;
        }
    }

    /** 条目归属分类。 */
    public enum Classification {
        SELF, TRUSTED, PLATFORM, PROTECTED_FML, PROTECTED_MIXIN, PROTECTED_AT,
        UNAUTHORIZED, UNKNOWN
    }

    public ServiceTableGuard(ServiceView view) {
        this(view, System::currentTimeMillis);
    }

    public ServiceTableGuard(ServiceView view, LongSupplier clock) {
        this.view = view;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    // ===================== 扫描 / 决策 =====================

    /** 按模式扫描一次。永不抛异常。 */
    public Plan scan(Mode mode) {
        Mode effective = mode == null ? Mode.REPORT : mode;
        long now = nowMillis();
        Plan plan = new Plan(effective, now);
        synchronized (scanLock) {
            lastMode = effective;
            List<ServiceEntry> entries;
            try {
                if (view == null) {
                    throw new IllegalStateException("no service view");
                }
                List<ServiceEntry> raw = view.entries();
                entries = raw == null ? List.of() : raw;
            } catch (Throwable failure) {
                failures.incrementAndGet();
                plan.failOpen("view: " + describe(failure));
                lastPlan = plan;
                return plan;
            }

            scans.incrementAndGet();
            Set<String> servicesWithRemovals = new LinkedHashSet<>();
            for (ServiceEntry entry : entries) {
                if (entry == null) {
                    skipped.incrementAndGet();
                    continue;
                }
                try {
                    entriesSeen.incrementAndGet();
                    plan.addEntry(entry);
                    Classification classification = classify(entry);
                    Set<String> codes = exemptCodes(entry, classification);
                    GuardDecision decision = decide(entry, classification, codes,
                            effective, plan, now);
                    plan.addDecision(decision);
                    if (decision.action() == GuardDecision.Action.REMOVE) {
                        servicesWithRemovals.add(entry.service());
                    }
                } catch (Throwable failure) {
                    failures.incrementAndGet();
                    skipped.incrementAndGet();
                    plan.addDecision(GuardDecision.keep(entry,
                            Classification.UNKNOWN, Set.of(), "fail-open: "
                                    + describe(failure)));
                }
            }

            // enforce 的“重新补回我方条目”计划：只针对发生过摘除的 service，
            // 把该 service 下属于我方的 provider 列出来交给上层重新注册。
            if (effective == Mode.ENFORCE && !servicesWithRemovals.isEmpty()) {
                for (GuardDecision decision : plan.decisions()) {
                    if (decision.classification() == Classification.SELF
                            && servicesWithRemovals.contains(decision.entry().service())) {
                        plan.addReAdd(decision.entry());
                    }
                }
            }
            if (plan.reAddOwn()) {
                readdPlanned.addAndGet(plan.ownEntriesToReAdd().size());
            }
            lastPlan = plan;
        }
        return plan;
    }

    /** report 模式扫描。 */
    public Plan report() {
        return scan(Mode.REPORT);
    }

    /** enforce 模式扫描。 */
    public Plan enforce() {
        return scan(Mode.ENFORCE);
    }

    private GuardDecision decide(ServiceEntry entry, Classification classification,
                                 Set<String> codes, Mode mode, Plan plan, long now) {
        if (classification != Classification.UNAUTHORIZED) {
            return GuardDecision.keep(entry, classification, codes,
                    reasonFor(classification));
        }

        String key = entry.key();
        Contest contest = contests.computeIfAbsent(key, ignored -> new Contest());
        boolean reappeared = removedKeys.contains(key);

        if (mode == Mode.REPORT) {
            return GuardDecision.wouldRemove(entry, classification, codes,
                    "E7 mods-only, report");
        }

        // 摘过一次后又出现：记 contested，并按级别设置下一次可执行时间。
        if (reappeared && contest.awaitingContest) {
            contest.level = Math.min(contest.level + 1, CONTESTED_BACKOFF_MS.length);
            contest.untilMillis = now + backoffMillis(contest.level);
            contest.awaitingContest = false;
            contestedTotal.incrementAndGet();
            plan.contested(contest.level, contest.untilMillis - now, now);
        }
        if (now < contest.untilMillis) {
            plan.backoffActive(true);
            plan.backoff(contest.untilMillis - now);
            return GuardDecision.hold(entry, classification, codes,
                    "contested backoff", contest.untilMillis);
        }

        removedKeys.add(key);
        contest.awaitingContest = true;
        contest.untilMillis = 0L;
        removedTotal.incrementAndGet();
        return GuardDecision.remove(entry, classification, codes, "E7 mods-only");
    }

    private static String reasonFor(Classification classification) {
        return switch (classification) {
            case SELF -> "E1/E2/E3/E5 self";
            case TRUSTED -> "W3 trust";
            case PLATFORM -> "E6 platform";
            case PROTECTED_FML -> "preserve FML";
            case PROTECTED_MIXIN -> "preserve Mixin";
            case PROTECTED_AT -> "preserve AT";
            case UNAUTHORIZED -> "E7 mods-only";
            case UNKNOWN -> "insufficient evidence";
        };
    }

    // ===================== 分类（SelfExempt E1–E7） =====================

    /** 单条归属分类；纯函数，不读写实例状态。 */
    public static Classification classify(ServiceEntry entry) {
        if (entry == null) {
            return Classification.UNKNOWN;
        }
        String provider = entry.providerClass();
        Path jar = entry.ownerJar();

        // E1/E2/E3/E5：自己的类或自己的 jar（路径或 SHA 命中）。
        if (SelfExempt.isSelfClass(provider)) {
            return Classification.SELF;
        }
        if (jar != null && SelfExempt.isSelfJar(jar)) {
            return Classification.SELF;
        }
        // E5 只认我方原生库文件名，不按路径里出现 "star_sword" 这种可伪造的弱证据。
        if (jar != null && jar.getFileName() != null
                && jar.getFileName().toString().toLowerCase(Locale.ROOT)
                .startsWith(SelfExempt.SELF_LIB_PREFIX)) {
            return Classification.SELF;
        }
        // W3：显式信任。
        if (jar != null && SelfExempt.isTrusted(jar)) {
            return Classification.TRUSTED;
        }
        // FML / Mixin / AT：显式 marker 优先，其次 provider 包名。
        // 刻意不按 owner jar 文件名豁免（"evil-mixin.jar" 这种命名可伪造）。
        String marker = entry.marker().toLowerCase(Locale.ROOT);
        if (marker.contains("mixin") || isProtected(MIXIN_PREFIXES, provider)) {
            return Classification.PROTECTED_MIXIN;
        }
        if (marker.contains("at") || marker.contains("access")
                || isProtected(AT_PREFIXES, provider)) {
            return Classification.PROTECTED_AT;
        }
        if (marker.contains("fml") || isProtected(FML_PREFIXES, provider)) {
            return Classification.PROTECTED_FML;
        }
        // E6：平台包 / libraries 下的 owner。
        if (isProtected(PLATFORM_PREFIXES, provider) || isLibraryJar(jar)) {
            return Classification.PLATFORM;
        }
        // E7：只有 mods/ 下的外来 jar 才进入准入判定。
        if (jar != null && SelfExempt.admissionApplies(jar)) {
            return Classification.UNAUTHORIZED;
        }
        return Classification.UNKNOWN;
    }

    /** 该条目命中的 E/W 证据码（诊断/状态行）。 */
    public static Set<String> exemptCodes(ServiceEntry entry, Classification classification) {
        Set<String> codes = new LinkedHashSet<>();
        if (entry == null || classification == null) {
            return codes;
        }
        Path jar = entry.ownerJar();
        switch (classification) {
            case SELF -> {
                if (jar != null && SelfExempt.isSelfJar(jar)) {
                    codes.add("E1");
                    codes.add("E2");
                }
                if (SelfExempt.isSelfClass(entry.providerClass())) {
                    codes.add("E3");
                }
                if (entry.ownerJar() != null && entry.ownerJar().getFileName() != null
                        && entry.ownerJar().getFileName().toString().toLowerCase(Locale.ROOT)
                        .startsWith(SelfExempt.SELF_LIB_PREFIX)) {
                    codes.add("E5");
                }
            }
            case TRUSTED -> codes.add("W3");
            case PLATFORM -> codes.add("E6");
            case PROTECTED_FML -> codes.add("FML");
            case PROTECTED_MIXIN -> codes.add("MIXIN");
            case PROTECTED_AT -> codes.add("AT");
            case UNAUTHORIZED -> codes.add("E7");
            case UNKNOWN -> {
                // 没有足够证据：不做任何豁免声明。
            }
        }
        return Collections.unmodifiableSet(codes);
    }

    private static boolean isProtected(String[] prefixes, String provider) {
        if (provider == null) {
            return false;
        }
        for (String prefix : prefixes) {
            if (provider.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLibraryJar(Path jar) {
        if (jar == null) {
            return false;
        }
        String path = normalize(jar.toString());
        return (path.contains("/libraries/") || path.contains("\\libraries\\"))
                && !path.contains("/mods/") && !path.contains("\\mods\\");
    }

    // ===================== contested 退避 =====================

    /** 第 {@code level} 次 contested 的退避毫秒数：5s → 15s → 60s（之后保持 60s）。 */
    public static long backoffMillis(int level) {
        if (level <= 1) {
            return CONTESTED_BACKOFF_MS[0];
        }
        if (level == 2) {
            return CONTESTED_BACKOFF_MS[1];
        }
        return CONTESTED_BACKOFF_MS[2];
    }

    private static final class Contest {
        int level;
        long untilMillis;
        boolean awaitingContest;
    }

    // ===================== 状态 =====================

    public long scans() {
        return scans.get();
    }

    public long entriesSeen() {
        return entriesSeen.get();
    }

    public long removedTotal() {
        return removedTotal.get();
    }

    public long readdPlannedTotal() {
        return readdPlanned.get();
    }

    public long contestedTotal() {
        return contestedTotal.get();
    }

    public long failures() {
        return failures.get();
    }

    public long skipped() {
        return skipped.get();
    }

    public Mode lastMode() {
        return lastMode;
    }

    public Plan lastPlan() {
        return lastPlan;
    }

    /** 测试钩子：清空 contested / 计数。 */
    public void resetForTest() {
        synchronized (scanLock) {
            contests.clear();
            removedKeys.clear();
            scans.set(0);
            entriesSeen.set(0);
            removedTotal.set(0);
            readdPlanned.set(0);
            contestedTotal.set(0);
            failures.set(0);
            skipped.set(0);
            lastMode = Mode.REPORT;
            lastPlan = null;
        }
    }

    /** 单行状态：给 AgentStatus / 策略日志。 */
    public String statusLine() {
        Plan plan = lastPlan;
        long backoff = plan == null ? 0L : plan.backoffMillis();
        return "servicetable mode=" + lastMode.name().toLowerCase(Locale.ROOT)
                + " scans=" + scans.get()
                + " entries=" + entriesSeen.get()
                + " remove=" + removedTotal.get()
                + " readd=" + readdPlanned.get()
                + " contested=" + contestedTotal.get()
                + " backoffMs=" + backoff
                + " failures=" + failures.get();
    }

    // ===================== 真实环境适配器 =====================

    /** 真实环境只读视图：ServiceLoader + ModLauncher 单例反射；拿不到返回空表。 */
    public static ServiceView reflective() {
        return new ReflectiveView();
    }

    /** 进程级默认实例（报告视图）；真正扫描由上层 tick/策略驱动。 */
    public static ServiceTableGuard global() {
        ServiceTableGuard current = global;
        if (current != null) {
            return current;
        }
        synchronized (GLOBAL_LOCK) {
            if (global == null) {
                global = new ServiceTableGuard(reflective());
            }
            return global;
        }
    }

    private static final Object GLOBAL_LOCK = new Object();
    private static volatile ServiceTableGuard global;

    /** 用默认反射视图扫描一次（给 GuardService.tick 直接调用）。 */
    public static Plan scanGlobal(Mode mode) {
        return global().scan(mode);
    }

    /** 给 {@code GuardService}/{@code AgentStatus} 的静态状态行（未扫描时给出稳定零值）。 */
    public static String status() {
        ServiceTableGuard current = global;
        return current == null
                ? "servicetable mode=report scans=0 entries=0 remove=0 readd=0 contested=0"
                + " backoffMs=0 failures=0"
                : current.statusLine();
    }

    /** {@link #status()} 的语义别名（与其它 guard 的 describe 约定一致）。 */
    public static String describe() {
        return status();
    }

    /** 测试/上层注入：固定列表。 */
    public static ServiceView of(List<ServiceEntry> entries) {
        List<ServiceEntry> copy = entries == null ? List.of() : List.copyOf(entries);
        return () -> copy;
    }

    private static final class ReflectiveView implements ServiceView {

        @Override
        public List<ServiceEntry> entries() {
            List<ServiceEntry> out = new ArrayList<>();
            Set<String> keys = new HashSet<>();
            try {
                addServiceLoader(out, keys, ITS);
            } catch (Throwable ignored) {
                // fail-open：这一路拿不到就换下一路。
            }
            try {
                addServiceLoader(out, keys, LPS);
            } catch (Throwable ignored) {
                // 同上。
            }
            try {
                addLauncherGraph(out, keys);
            } catch (Throwable ignored) {
                // 没有 ModLauncher（单元测试/策略编辑器进程）时正常回落空表。
            }
            return Collections.unmodifiableList(out);
        }

        private static void addServiceLoader(List<ServiceEntry> out, Set<String> keys,
                                             String serviceName) throws Exception {
            ClassLoader loader = ServiceTableGuard.class.getClassLoader();
            Class<?> service = Class.forName(serviceName, false, loader);
            for (Object provider : ServiceLoader.load(service, loader)) {
                add(out, keys, serviceName, provider);
            }
        }

        private static void addLauncherGraph(List<ServiceEntry> out, Set<String> keys) {
            ClassLoader loader = ServiceTableGuard.class.getClassLoader();
            Class<?> launcher;
            try {
                launcher = Class.forName("cpw.mods.modlauncher.Launcher", false, loader);
            } catch (Throwable missing) {
                return;
            }
            Object root = staticInstance(launcher);
            if (root == null) {
                return;
            }
            Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            ArrayDeque<Node> queue = new ArrayDeque<>();
            queue.add(new Node(root, 0));
            int budget = MAX_REFLECT_OBJECTS;
            while (!queue.isEmpty() && budget-- > 0) {
                Node node = queue.removeFirst();
                Object value = node.value;
                if (value == null || !visited.add(value)) {
                    continue;
                }
                String matched = matchedService(value.getClass());
                if (matched != null) {
                    add(out, keys, matched, value);
                }
                if (node.depth >= MAX_REFLECT_DEPTH) {
                    continue;
                }
                for (Object child : children(value)) {
                    if (child != null) {
                        queue.addLast(new Node(child, node.depth + 1));
                    }
                }
            }
        }

        private static Object staticInstance(Class<?> type) {
            for (Field field : type.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (!type.isAssignableFrom(field.getType())) {
                    continue;
                }
                try {
                    field.trySetAccessible();
                    Object value = field.get(null);
                    if (value != null) {
                        return value;
                    }
                } catch (Throwable ignored) {
                    // 下一个字段。
                }
            }
            return null;
        }

        private static Iterable<Object> children(Object value) {
            List<Object> out = new ArrayList<>();
            if (value instanceof Map<?, ?> map) {
                out.addAll(map.values());
            } else if (value instanceof Iterable<?> iterable) {
                for (Object item : iterable) {
                    if (out.size() >= 128) {
                        break;
                    }
                    out.add(item);
                }
            } else if (value instanceof Object[] array) {
                Collections.addAll(out, array);
            } else {
                Class<?> type = value.getClass();
                if (!type.getName().startsWith("cpw.mods.modlauncher")) {
                    return out;
                }
                for (Field field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    try {
                        field.trySetAccessible();
                        out.add(field.get(value));
                    } catch (Throwable ignored) {
                        // 单个字段不可读不影响其它字段。
                    }
                }
            }
            return out;
        }

        private static String matchedService(Class<?> type) {
            if (implementsNamed(type, ITS)) {
                return ITS;
            }
            if (implementsNamed(type, LPS)) {
                return LPS;
            }
            return null;
        }

        private static boolean implementsNamed(Class<?> type, String interfaceName) {
            Class<?> current = type;
            while (current != null) {
                for (Class<?> iface : current.getInterfaces()) {
                    if (interfaceName.equals(iface.getName())
                            || implementsNamed(iface, interfaceName)) {
                        return true;
                    }
                }
                current = current.getSuperclass();
            }
            return false;
        }

        private static void add(List<ServiceEntry> out, Set<String> keys,
                                String service, Object provider) {
            if (provider == null) {
                return;
            }
            Class<?> type = provider.getClass();
            Path owner = codeSource(type);
            ServiceEntry entry = new ServiceEntry(service, type.getName(), owner,
                    type.getClassLoader() == null ? "" : type.getClassLoader().getName(), "");
            if (keys.add(entry.key())) {
                out.add(entry);
            }
        }

        private static Path codeSource(Class<?> type) {
            try {
                var source = type.getProtectionDomain().getCodeSource();
                if (source == null || source.getLocation() == null) {
                    return null;
                }
                return Path.of(source.getLocation().toURI()).toAbsolutePath().normalize();
            } catch (Throwable ignored) {
                return null;
            }
        }

        private record Node(Object value, int depth) {
        }
    }

    // ===================== 工具 =====================

    private long nowMillis() {
        try {
            return clock.getAsLong();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private static String normalize(String value) {
        return value == null ? "" : value.replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    private static String describe(Throwable failure) {
        if (failure == null) {
            return "unknown";
        }
        String message = failure.getMessage();
        String text = failure.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ": " + message);
        return text.length() <= 180 ? text : text.substring(0, 180);
    }

    /** 供测试/诊断：当前 contested 条目数。 */
    public int contestedEntries() {
        synchronized (scanLock) {
            return contests.size();
        }
    }

    /** 供测试/诊断：某条目的当前退避级别。 */
    public int contestLevel(ServiceEntry entry) {
        if (entry == null) {
            return 0;
        }
        synchronized (scanLock) {
            Contest contest = contests.get(entry.key());
            return contest == null ? 0 : contest.level;
        }
    }
}
