package cn.autoforged.star_sword_mod_1785589476.agent;

import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * ⓪ 的进程内 transformer 快照 + {@code CodeSource} 归属（只读）。
 *
 * <p>在 premain/agentmain 拿到 {@link Instrumentation} 后<b>立即</b>调用，
 * 用 {@code sun.misc.Unsafe} 读取 {@code InstrumentationImpl.mTransformerManager} /
 * {@code mRetransfomableTransformerManager} 的 transformer 列表实例。全程 try/catch：
 * 拿不到就 {@code attribution.unavailable reason=…} 并 fail-open，绝不猜、绝不隔离。
 *
 * <p>分类<b>只看 {@code CodeSource}</b>（不看 transformer 类名/包名）：
 * <ul>
 *   <li>{@link Kind#PLATFORM}：{@code jrt:/}，或框架代码源（Forge/ModLauncher/Mixin/
 *       securejarhandler 等库路径）；</li>
 *   <li>{@link Kind#SELF}：与我方 agent 的 {@code CodeSource} 相同；</li>
 *   <li>{@link Kind#TRUSTED}：路径 + SHA-256 命中 {@link TrustAnchor}；</li>
 *   <li>{@link Kind#UNKNOWN}：其余。快照时已存在即"不洁净启动"的来源。</li>
 * </ul>
 *
 * <p>输出：{@code attribution.snapshot total=… platform=… self=… trusted=… unknown=…}
 * + 每个 UNKNOWN 一行 {@code attribution.unknown source=… class=…}。
 */
public final class TransformerAttribution {

    public enum Kind {
        PLATFORM,
        SELF,
        TRUSTED,
        UNKNOWN
    }

    /** 一个 transformer 实例的只读归属。{@code source} 是 CodeSource 的 external form。 */
    public record Item(String transformerClass, String source, Kind kind, String detail) {
    }

    /**
     * 只按 {@link ProtectionDomain}/{@link CodeSource} 的归属结果。
     *
     * <p>S3′ 与 ⓪ 必须用同一套规则；单独暴露出来是为了让
     * {@code TransformerInventory}（全局类枚举，拿不到实例）复用同一份判据，
     * 避免两套分类漂移。<b>本方法不看类名/包名。</b>
     */
    public record Source(Kind kind, String source, String detail) {
    }

    /** 不可变快照。 */
    public record Snapshot(boolean available,
                           int total,
                           int platform,
                           int self,
                           int trusted,
                           int unknown,
                           long tookMs,
                           List<Item> items,
                           String error) {
        public Snapshot {
            items = Collections.unmodifiableList(new ArrayList<>(items));
        }

        public static Snapshot unavailable(String error) {
            return new Snapshot(false, 0, 0, 0, 0, 0, 0L, List.of(), error);
        }

        /** 快照时已存在的未知来源数量（不洁净判定的唯一输入）。 */
        public int unknownAtSnapshot() {
            return unknown;
        }

        public String describe() {
            return "total=" + total
                    + " platform=" + platform
                    + " self=" + self
                    + " trusted=" + trusted
                    + " unknown=" + unknown;
        }
    }

    private static final Object UNSAFE;
    private static final Method OBJECT_FIELD_OFFSET;
    private static final Method ARRAY_BASE_OFFSET;
    private static final Method ARRAY_INDEX_SCALE;
    private static final Method GET_OBJECT;
    private static final String SELF_SOURCE = selfSource();

    static {
        Object unsafe = null;
        Method fieldOffset = null;
        Method baseOffset = null;
        Method scale = null;
        Method getObject = null;
        try {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            unsafe = theUnsafe.get(null);
            fieldOffset = unsafeClass.getMethod("objectFieldOffset", Field.class);
            baseOffset = unsafeClass.getMethod("arrayBaseOffset", Class.class);
            scale = unsafeClass.getMethod("arrayIndexScale", Class.class);
            getObject = unsafeClass.getMethod("getObject", Object.class, long.class);
        } catch (Throwable ignored) {
            // 运行时不开放 Unsafe：snapshot() 会返回 attribution.unavailable，fail-open。
        }
        UNSAFE = unsafe;
        OBJECT_FIELD_OFFSET = fieldOffset;
        ARRAY_BASE_OFFSET = baseOffset;
        ARRAY_INDEX_SCALE = scale;
        GET_OBJECT = getObject;
    }

    private TransformerAttribution() {
    }

    /** 只读快照；任何失败都返回 available=false，不抛出。 */
    public static Snapshot snapshot(Instrumentation instrumentation, TrustAnchor trust) {
        long start = System.nanoTime();
        List<Item> items = new ArrayList<>();
        if (instrumentation == null) {
            return logAndReturn(Snapshot.unavailable("instrumentation-null"), 0L);
        }
        if (UNSAFE == null) {
            return logAndReturn(Snapshot.unavailable("unsafe-unavailable"), start);
        }
        try {
            Class<?> impl = instrumentation.getClass();
            long managerOffset = fieldOffset(impl, "mTransformerManager");
            long retransformableOffset = fieldOffset(impl, "mRetransfomableTransformerManager");
            Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            readManager(readObject(instrumentation, managerOffset), seen, items, trust);
            readManager(readObject(instrumentation, retransformableOffset), seen, items, trust);
            // 每个 -javaagent 是独立的 JPLIS 环境/InstrumentationImpl；本环境列表看不到更早
            // agent 注册的 transformer。启动命令行的前置 -javaagent 是唯一可只读获得的补充证据：
            // 只把"在我方之前启动、路径不在 trust.jsonl"的 agent 记为 UNKNOWN，不猜类名。
            addEarlierPremainAgents(trust, items);
            int platform = 0;
            int self = 0;
            int trusted = 0;
            int unknown = 0;
            for (Item item : items) {
                switch (item.kind()) {
                    case PLATFORM -> platform++;
                    case SELF -> self++;
                    case TRUSTED -> trusted++;
                    case UNKNOWN -> unknown++;
                }
            }
            Snapshot snapshot = new Snapshot(true, items.size(), platform, self, trusted,
                    unknown, elapsedMillis(start), items, "");
            AgentLog.infoAlways("attribution.snapshot " + snapshot.describe()
                    + " state=" + (snapshot.total() <= 0 ? "incomplete" : "complete")
                    + " tookMs=" + snapshot.tookMs());
            for (Item item : items) {
                if (item.kind() == Kind.UNKNOWN) {
                    AgentLog.infoAlways("attribution.unknown source="
                            + safe(item.source()) + " class=" + safe(item.transformerClass())
                            + " reason=" + safe(item.detail()));
                }
            }
            return snapshot;
        } catch (Throwable t) {
            return logAndReturn(Snapshot.unavailable(t.getClass().getSimpleName()
                    + ":" + safe(t.getMessage())), start);
        }
    }

    private static Snapshot logAndReturn(Snapshot snapshot, long start) {
        if (start != 0L) {
            snapshot = new Snapshot(false, 0, 0, 0, 0, 0, elapsedMillis(start),
                    List.of(), snapshot.error());
        }
        AgentLog.warn("attribution.unavailable reason=" + snapshot.error()
                + " action=fail-open");
        return snapshot;
    }

    private static void readManager(Object manager, Set<Object> seen, List<Item> items,
                                    TrustAnchor trust) throws Exception {
        if (manager == null) {
            return;
        }
        long listOffset = fieldOffset(manager.getClass(), "mTransformerList");
        Object list = readObject(manager, listOffset);
        if (list == null || !list.getClass().isArray()) {
            return;
        }
        Class<?> infoType = list.getClass().getComponentType();
        long infoTransformerOffset = fieldOffset(infoType, "mTransformer");
        int length = java.lang.reflect.Array.getLength(list);
        long base = ((Number) ARRAY_BASE_OFFSET.invoke(UNSAFE, list.getClass())).longValue();
        long scale = ((Number) ARRAY_INDEX_SCALE.invoke(UNSAFE, list.getClass())).longValue();
        for (int i = 0; i < length; i++) {
            Object info = readObjectAt(list, base + (long) i * scale);
            if (info == null) {
                continue;
            }
            Object transformer = readObject(info, infoTransformerOffset);
            if (transformer == null || !seen.add(transformer)) {
                continue;
            }
            items.add(classify(transformer, trust));
        }
    }

    /**
     * 前置 {@code -javaagent} 补充证据。
     *
     * <p>为什么需要：实测每个 {@code -javaagent} 有独立的 {@code InstrumentationImpl}，
     * 本环境的 {@code TransformerManager} 看不到更早 agent 的实例。这不是"隔离动作"，只是
     * 从只读的 JVM 启动参数里取"在我方之前启动的 Java agent"作为 UNKNOWN 来源；仍按
     * 路径 + SHA-256 判 trust，不按类名/包名。
     *
     * <p>只在能找到"我方自己的 {@code -javaagent} 条目"时启用；运行期 attach 没有命令行顺序，
     * 不据此推断。
     */
    private static void addEarlierPremainAgents(TrustAnchor trust, List<Item> items) {
        try {
            RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
            List<String> args = runtime.getInputArguments();
            if (args == null || args.isEmpty()) {
                return;
            }
            String self = selfFilePath();
            if (self == null) {
                return;
            }
            int selfIndex = -1;
            for (int i = 0; i < args.size(); i++) {
                String path = javaAgentPath(args.get(i));
                if (path != null && samePath(path, self)) {
                    selfIndex = i;
                    break;
                }
            }
            if (selfIndex <= 0) {
                return;
            }
            Set<String> seen = new LinkedHashSet<>();
            for (int i = 0; i < selfIndex; i++) {
                String raw = args.get(i);
                String path = javaAgentPath(raw);
                if (path == null || !seen.add(path.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                if (samePath(path, self)) {
                    continue;
                }
                Path file = Paths.get(path);
                Kind kind = Kind.UNKNOWN;
                String detail = "premain-agent-untrusted";
                if (trust != null) {
                    TrustAnchor.Lookup lookup = trust.lookup(file);
                    if (lookup.match() == TrustAnchor.Match.TRUSTED) {
                        kind = Kind.TRUSTED;
                        detail = "premain-agent-trust.jsonl";
                    } else if (lookup.match() == TrustAnchor.Match.CHANGED) {
                        detail = "premain-agent-trust-sha256-changed";
                    }
                }
                items.add(new Item("<premain-javaagent>", path, kind, detail));
            }
        } catch (Throwable t) {
            AgentLog.warn("attribution.premain failed: " + t.getClass().getSimpleName()
                    + ":" + t.getMessage());
        }
    }

    /** 从 {@code -javaagent:<path>=<options>} 取路径；不是该形态返回 null。 */
    private static String javaAgentPath(String arg) {
        if (arg == null || !arg.startsWith("-javaagent:")) {
            return null;
        }
        String value = arg.substring("-javaagent:".length()).trim();
        if (value.length() >= 2 && value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"') {
            value = value.substring(1, value.length() - 1);
        }
        int eq = value.indexOf('=');
        if (eq >= 0) {
            value = value.substring(0, eq);
        }
        return value.isBlank() ? null : value;
    }

    /** 我方 agent 的磁盘路径（CodeSource 为 file: 时）；否则 null。 */
    private static String selfFilePath() {
        try {
            ProtectionDomain domain = TransformerAttribution.class.getProtectionDomain();
            CodeSource codeSource = domain == null ? null : domain.getCodeSource();
            URL location = codeSource == null ? null : codeSource.getLocation();
            if (location == null || !"file".equalsIgnoreCase(location.getProtocol())) {
                return null;
            }
            Path path = Paths.get(location.toURI());
            return Files.isRegularFile(path) ? path.toAbsolutePath().normalize().toString() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean samePath(String left, String right) {
        try {
            String a = Paths.get(left).toAbsolutePath().normalize().toString()
                    .replace('\\', '/').toLowerCase(Locale.ROOT);
            String b = Paths.get(right).toAbsolutePath().normalize().toString()
                    .replace('\\', '/').toLowerCase(Locale.ROOT);
            return a.equals(b);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Item classify(Object transformer, TrustAnchor trust) {
        String className = transformer.getClass().getName();
        Source source;
        try {
            source = classifyDomain(transformer.getClass().getProtectionDomain(), trust);
        } catch (Throwable failed) {
            source = new Source(Kind.UNKNOWN, null,
                    "classify-error:" + failed.getClass().getSimpleName());
        }
        return new Item(className, source.source(), source.kind(), source.detail());
    }

    /**
     * 只按 CodeSource 分类：{@code jrt:}/{@code 框架库}=PLATFORM、我方 CodeSource=SELF、
     * {@code trust.jsonl} 命中=TRUSTED、其余=UNKNOWN（含 {@code CodeSource} 为空）。
     *
     * <p>空 CodeSource 的含义是"运行期 {@code defineClass} / 加载器没给来源"；它<b>不能</b>
     * 被当成可信，也不能被当成平台——S3′ 按 UNKNOWN 处理（但另行要求"有可读整类字节"
     * 才能隔离，见 {@code S3Baseline}）。
     */
    public static Source classifyDomain(ProtectionDomain domain, TrustAnchor trust) {
        String source = null;
        Kind kind = Kind.UNKNOWN;
        String detail = "code-source-untrusted";
        try {
            CodeSource codeSource = domain == null ? null : domain.getCodeSource();
            URL location = codeSource == null ? null : codeSource.getLocation();
            source = location == null ? null : location.toExternalForm();
            if (source == null) {
                detail = "code-source-null";
            } else if (source.startsWith("jrt:")) {
                kind = Kind.PLATFORM;
                detail = "jrt";
            } else if (isFrameworkSource(source)) {
                kind = Kind.PLATFORM;
                detail = "framework";
            } else if (SELF_SOURCE != null && source.equals(SELF_SOURCE)) {
                kind = Kind.SELF;
                detail = "self-code-source";
            } else {
                Path path = filePath(location);
                if (path != null && trust != null) {
                    TrustAnchor.Lookup lookup = trust.lookup(path);
                    if (lookup.match() == TrustAnchor.Match.TRUSTED) {
                        kind = Kind.TRUSTED;
                        detail = "trust.jsonl";
                    } else if (lookup.match() == TrustAnchor.Match.CHANGED) {
                        detail = "trust-sha256-changed";
                    }
                }
            }
        } catch (Throwable failed) {
            detail = "classify-error:" + failed.getClass().getSimpleName();
        }
        return new Source(kind, source, detail);
    }

    /** 我方 agent jar 的 CodeSource external form（测试/状态用）。 */
    public static String selfCodeSource() {
        return SELF_SOURCE;
    }

    private static boolean isFrameworkSource(String source) {
        String lower = source.toLowerCase(Locale.ROOT).replace('\\', '/');
        if (lower.startsWith("jrt:")) {
            return true;
        }
        return lower.contains("/libraries/net/minecraftforge/")
                || lower.contains("/net/minecraftforge/")
                || lower.contains("/cpw/mods/")
                || lower.contains("modlauncher")
                || lower.contains("securejarhandler")
                || lower.contains("bootstraplauncher")
                || lower.contains("/mixin/")
                || lower.contains("mixin-")
                || lower.contains("forge-");
    }

    private static Path filePath(URL location) {
        if (location == null) {
            return null;
        }
        try {
            if (!"file".equalsIgnoreCase(location.getProtocol())) {
                return null;
            }
            URI uri = location.toURI();
            Path path = Paths.get(uri);
            return Files.isRegularFile(path) ? path.toAbsolutePath().normalize() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String selfSource() {
        try {
            ProtectionDomain domain = TransformerAttribution.class.getProtectionDomain();
            CodeSource codeSource = domain == null ? null : domain.getCodeSource();
            URL location = codeSource == null ? null : codeSource.getLocation();
            return location == null ? null : location.toExternalForm();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long fieldOffset(Class<?> type, String name) throws Exception {
        for (Class<?> cursor = type; cursor != null; cursor = cursor.getSuperclass()) {
            try {
                Field field = cursor.getDeclaredField(name);
                return ((Number) OBJECT_FIELD_OFFSET.invoke(UNSAFE, field)).longValue();
            } catch (NoSuchFieldException ignored) {
                // 继续找父类
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object readObject(Object base, long offset) throws Exception {
        return GET_OBJECT.invoke(UNSAFE, base, offset);
    }

    private static Object readObjectAt(Object array, long offset) throws Exception {
        return GET_OBJECT.invoke(UNSAFE, array, offset);
    }

    private static long elapsedMillis(long startNanos) {
        long elapsed = System.nanoTime() - startNanos;
        return elapsed < 0L ? 0L : elapsed / 1_000_000L;
    }

    private static String safe(String value) {
        if (value == null || value.isBlank()) {
            return "<none>";
        }
        return value.replace('\n', '_').replace('\r', '_').replace(' ', '_');
    }

    /** 状态行摘要（unknown 明细由调用方按需输出）。 */
    public static String describe(Snapshot snapshot) {
        if (snapshot == null) {
            return "unavailable";
        }
        if (!snapshot.available()) {
            return "unavailable(" + snapshot.error() + ")";
        }
        return snapshot.describe();
    }

    /** 只保留给定 kind 的项（测试/运维用）。 */
    public static List<Item> itemsOf(Snapshot snapshot, Kind kind) {
        List<Item> out = new ArrayList<>();
        for (Item item : snapshot.items()) {
            if (item.kind() == kind) {
                out.add(item);
            }
        }
        return out;
    }

    /** 给状态行用的 unknown 来源列表（去重，最多 {@code max} 条）。 */
    public static List<String> unknownSources(Snapshot snapshot, int max) {
        Set<String> out = new LinkedHashSet<>();
        for (Item item : snapshot.items()) {
            if (item.kind() != Kind.UNKNOWN) {
                continue;
            }
            out.add(safe(item.source()) + " / " + safe(item.transformerClass()));
            if (out.size() >= Math.max(0, max)) {
                break;
            }
        }
        return new ArrayList<>(out);
    }
}
