package cn.autoforged.star_sword_mod_1785589476.agent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * S3′ 的<b>候选集与归属</b>（只读，无副作用）。
 *
 * <p>数据源是 {@link Instrumentation#getAllLoadedClasses()}——这是 JVMTI 的
 * {@code GetLoadedClasses}，<b>全局</b>视图，能看到其它 {@code -javaagent} 环境加载的
 * transformer 类（与 ⓪ 的 {@code TransformerManager} 列表不同，后者只看得到本环境）。
 * 因此本类能回答"进程里有哪些 {@link ClassFileTransformer} 实现类、它们从哪来"，
 * 但不能回答"某个实例注册在哪个环境"。
 *
 * <p>分类<b>只看 {@link CodeSource}</b>（复用 {@link TransformerAttribution#classifyDomain}）：
 * {@code PLATFORM} / {@code SELF} / {@code TRUSTED} / {@code UNKNOWN}。
 * 空 {@code CodeSource}（运行期 {@code defineClass}）按 {@code UNKNOWN} 处理，并在
 * {@code detail=code-source-null} 里注明。
 *
 * <p>输出（由 {@link #logInventory} 写）：
 * {@code s3.inventory candidates=N platform=a self=b trusted=c unknown=d}
 * + 每个 UNKNOWN 一行 {@code s3.candidate class=... source=... modifiable=1/0}。
 */
public final class TransformerInventory {

    public enum Kind {
        PLATFORM,
        SELF,
        TRUSTED,
        UNKNOWN
    }

    /** 一个候选 transformer 类的只读事实。{@code type} 供执行层做 redefine。 */
    public record Candidate(String className,
                            String loader,
                            String source,
                            String sourceSha256,
                            boolean modifiable,
                            String fingerprint,
                            Kind kind,
                            String detail,
                            CodeSource codeSource,
                            Class<?> type) {
        /** 归属去重键：同一来源 + 同类名只算一个（设计 §6.5 工程硬约束 4）。 */
        public String key() {
            return (source == null ? "<none>" : source) + "#" + className;
        }
    }

    /** 不可变快照。 */
    public record Snapshot(boolean available,
                           int candidates,
                           int platform,
                           int self,
                           int trusted,
                           int unknown,
                           long tookMs,
                           List<Candidate> items,
                           String error) {
        public Snapshot {
            items = Collections.unmodifiableList(new ArrayList<>(items));
        }

        public static Snapshot unavailable(String error) {
            return new Snapshot(false, 0, 0, 0, 0, 0, 0L, List.of(), error);
        }

        public List<Candidate> unknownCandidates() {
            List<Candidate> out = new ArrayList<>();
            for (Candidate item : items) {
                if (item.kind() == Kind.UNKNOWN) {
                    out.add(item);
                }
            }
            return out;
        }

        public String describe() {
            return "candidates=" + candidates
                    + " platform=" + platform
                    + " self=" + self
                    + " trusted=" + trusted
                    + " unknown=" + unknown;
        }
    }

    private static final Map<String, String> FILE_SHA_CACHE = new LinkedHashMap<>();

    private TransformerInventory() {
    }

    /** 全局枚举 + 分类；任何失败都 fail-open（{@code available=false}），绝不猜。 */
    public static Snapshot inventory(Instrumentation instrumentation, TrustAnchor trust) {
        long start = System.nanoTime();
        if (instrumentation == null) {
            return Snapshot.unavailable("instrumentation-null");
        }
        try {
            Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            List<Candidate> items = new ArrayList<>();
            int platform = 0;
            int self = 0;
            int trusted = 0;
            int unknown = 0;
            for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
                if (loaded == null || !seen.add(loaded)) {
                    continue;
                }
                if (!ClassFileTransformer.class.isAssignableFrom(loaded)) {
                    continue;
                }
                if (loaded.isInterface()
                        || java.lang.reflect.Modifier.isAbstract(loaded.getModifiers())) {
                    // 接口本身也满足 isAssignableFrom，但它不是"某个 transformer 实例的类"。
                    continue;
                }
                Candidate candidate = describe(loaded, instrumentation, trust);
                items.add(candidate);
                switch (candidate.kind()) {
                    case PLATFORM -> platform++;
                    case SELF -> self++;
                    case TRUSTED -> trusted++;
                    case UNKNOWN -> unknown++;
                }
            }
            return new Snapshot(true, items.size(), platform, self, trusted, unknown,
                    elapsedMillis(start), items, "");
        } catch (Throwable t) {
            return Snapshot.unavailable(t.getClass().getSimpleName() + ":"
                    + (t.getMessage() == null ? "" : t.getMessage()));
        }
    }

    /** 只描述一个类（测试可直接喂 fixture 类）。 */
    public static Candidate describe(Class<?> loaded, Instrumentation instrumentation,
                                     TrustAnchor trust) {
        String className;
        try {
            className = loaded.getName();
        } catch (Throwable t) {
            className = "<unreadable>";
        }
        ClassLoader loader = null;
        ProtectionDomain domain = null;
        try {
            loader = loaded.getClassLoader();
            domain = loaded.getProtectionDomain();
        } catch (Throwable ignored) {
            // 保持 null
        }
        TransformerAttribution.Source source = TransformerAttribution.classifyDomain(domain, trust);
        Kind kind = Kind.valueOf(source.kind().name());
        boolean modifiable = false;
        try {
            modifiable = instrumentation != null && instrumentation.isModifiableClass(loaded);
        } catch (Throwable ignored) {
            // 当成不可修改：隔离本来就会拒绝
        }
        CodeSource codeSource = domain == null ? null : domain.getCodeSource();
        String sourceSha = sourceSha(codeSource);
        String fingerprint = fingerprint(className, codeSource);
        return new Candidate(className, loaderLabel(loader), source.source(), sourceSha,
                modifiable, fingerprint, kind, source.detail(), codeSource, loaded);
    }

    /** 写 `s3.inventory` + 每个 UNKNOWN 的 `s3.candidate`；只读、无副作用。 */
    public static void logInventory(Snapshot snapshot) {
        if (snapshot == null) {
            AgentLog.warn("s3.inventory unavailable reason=null");
            return;
        }
        if (!snapshot.available()) {
            AgentLog.warn("s3.inventory unavailable reason=" + snapshot.error());
            return;
        }
        AgentLog.infoAlways("s3.inventory " + snapshot.describe()
                + " tookMs=" + snapshot.tookMs());
        for (Candidate candidate : snapshot.items()) {
            if (candidate.kind() != Kind.UNKNOWN) {
                continue;
            }
            AgentLog.infoAlways("s3.candidate class=" + candidate.className()
                    + " source=" + safe(candidate.source())
                    + " modifiable=" + (candidate.modifiable() ? "1" : "0")
                    + " sha256=" + safe(candidate.sourceSha256())
                    + " fp=" + safe(candidate.fingerprint())
                    + " detail=" + safe(candidate.detail()));
        }
    }

    /** 状态行一行摘要。 */
    public static String describe(Snapshot snapshot) {
        if (snapshot == null) {
            return "unavailable";
        }
        if (!snapshot.available()) {
            return "unavailable(" + snapshot.error() + ")";
        }
        return snapshot.describe();
    }

    // ---------------------------------------------------------------- helpers

    private static String loaderLabel(ClassLoader loader) {
        if (loader == null) {
            return "bootstrap";
        }
        return loader.getClass().getName() + "@"
                + Integer.toHexString(System.identityHashCode(loader));
    }

    /** CodeSource 文件的 SHA-256（尽力；读不到为 "-"），按路径缓存。 */
    private static String sourceSha(CodeSource codeSource) {
        try {
            if (codeSource == null || codeSource.getLocation() == null) {
                return "-";
            }
            if (!"file".equalsIgnoreCase(codeSource.getLocation().getProtocol())) {
                return "-";
            }
            Path path = Path.of(codeSource.getLocation().toURI()).toAbsolutePath().normalize();
            if (!Files.isRegularFile(path)) {
                return "-";
            }
            String key = path.toString();
            synchronized (FILE_SHA_CACHE) {
                String cached = FILE_SHA_CACHE.get(key);
                if (cached != null) {
                    return cached;
                }
            }
            String sha = TrustAnchor.sha256(path);
            synchronized (FILE_SHA_CACHE) {
                if (FILE_SHA_CACHE.size() > 128) {
                    FILE_SHA_CACHE.clear();
                }
                FILE_SHA_CACHE.put(key, sha);
            }
            return sha;
        } catch (Throwable t) {
            return "-";
        }
    }

    /** 类字节摘要（读 CodeSource 条目；读不到则用"来源 + 类名"的稳定摘要）。 */
    private static String fingerprint(String className, CodeSource codeSource) {
        try {
            byte[] bytes = S3Baseline.readClassForTest(className, codeSource);
            if (bytes != null) {
                String sha = S3Baseline.sha12(bytes);
                if (!"-".equals(sha)) {
                    return sha;
                }
            }
        } catch (Throwable ignored) {
            // fall through
        }
        return "-";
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

    /** 测试/诊断：按 kind 过滤。 */
    public static List<Candidate> of(Snapshot snapshot, Kind kind) {
        List<Candidate> out = new ArrayList<>();
        if (snapshot == null) {
            return out;
        }
        for (Candidate candidate : snapshot.items()) {
            if (candidate.kind() == kind) {
                out.add(candidate);
            }
        }
        return out;
    }
}
