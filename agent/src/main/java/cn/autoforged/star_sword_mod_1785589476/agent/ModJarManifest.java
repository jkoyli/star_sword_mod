package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * ⓪ 的磁盘 jar 清单：{@code mods/*.jar}（含一层子目录）→ 路径 + 大小 + mtime + SHA-256。
 *
 * <p><b>异步</b>：{@link #startAsync()} 立即返回，启动主路径绝不等哈希。缓存
 * {@code config/star_sword/manifest-cache.jsonl} 以 {@code (path,size,mtime)} 为键复用
 * 上一次的 SHA-256；不把"缓存命中"伪装成"重新计算过"。
 *
 * <p>日志：{@code manifest.pending} / {@code manifest.cache hit} / {@code manifest.error} /
 * {@code manifest.done jars=… hashed=… cacheHit=… errors=… tookMs=…}。
 *
 * <p>只读磁盘；唯一的写是本类自己的缓存文件（原子替换）。不修改任何 jar，不删除任何缓存之外的文件。
 */
public final class ModJarManifest {

    /** 系统属性：mods 目录（默认相对工作目录的 {@code mods}）。 */
    public static final String PROP_MODS_DIR = "star_sword.mods.dir";

    /** 系统属性：清单缓存文件。 */
    public static final String PROP_CACHE_FILE = "star_sword.manifest.cache";

    /** 默认缓存位置。 */
    public static final String DEFAULT_CACHE = "config/star_sword/manifest-cache.jsonl";

    /** 一条 jar 事实。{@code path} 是相对工作目录的正斜杠路径（不可能时用绝对路径）。 */
    public record Entry(String path, long size, long mtime, String sha256, boolean fromCache) {
    }

    /** 一个不可变快照；{@code done=false} 表示后台仍在算。 */
    public record Snapshot(boolean done,
                           int jars,
                           int hashed,
                           int cacheHits,
                           int errors,
                           long tookMs,
                           List<Entry> entries,
                           String error) {
        public Snapshot {
            entries = Collections.unmodifiableList(new ArrayList<>(entries));
        }

        public static Snapshot pending() {
            return new Snapshot(false, 0, 0, 0, 0, 0L, List.of(), "");
        }
    }

    private static final AtomicBoolean STARTED = new AtomicBoolean();
    private static volatile Snapshot snapshot = Snapshot.pending();
    private static volatile CountDownLatch latch = new CountDownLatch(1);

    private ModJarManifest() {
    }

    /** 本进程只启动一次；重复调用返回 {@code false}。 */
    public static boolean startAsync() {
        Path root = Paths.get("").toAbsolutePath();
        String dirRaw = System.getProperty(PROP_MODS_DIR);
        Path mods = (dirRaw == null || dirRaw.isBlank())
                ? root.resolve("mods") : Paths.get(dirRaw.trim());
        if (!mods.isAbsolute()) {
            mods = root.resolve(mods);
        }
        String cacheRaw = System.getProperty(PROP_CACHE_FILE);
        Path cache = (cacheRaw == null || cacheRaw.isBlank())
                ? Paths.get(DEFAULT_CACHE) : Paths.get(cacheRaw.trim());
        if (!cache.isAbsolute()) {
            cache = root.resolve(cache);
        }
        return startAsync(mods, cache, root);
    }

    /** 测试/运维入口：指定目录与缓存文件。 */
    public static boolean startAsync(Path mods, Path cache, Path workingRoot) {
        if (!STARTED.compareAndSet(false, true)) {
            return false;
        }
        Path finalMods = (mods == null ? Paths.get("mods") : mods).toAbsolutePath().normalize();
        Path finalCache = (cache == null ? Paths.get(DEFAULT_CACHE) : cache)
                .toAbsolutePath().normalize();
        Path finalRoot = (workingRoot == null ? Paths.get("") : workingRoot)
                .toAbsolutePath().normalize();
        Thread worker = new Thread(() -> scan(finalMods, finalCache, finalRoot),
                "star-sword-manifest");
        worker.setDaemon(true);
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
        return true;
    }

    /** 当前快照（永不阻塞）。 */
    public static Snapshot snapshot() {
        return snapshot;
    }

    /** 等待后台完成；返回是否已完成。{@code 0} = 不等待。 */
    public static boolean awaitDone(long millis) {
        try {
            if (millis <= 0L) {
                return latch.getCount() == 0L;
            }
            return latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return latch.getCount() == 0L;
        }
    }

    private static void scan(Path mods, Path cache, Path root) {
        long startNanos = System.nanoTime();
        int hashed = 0;
        int cacheHits = 0;
        int errors = 0;
        String fatal = "";
        List<Entry> entries = new ArrayList<>();
        try {
            Map<String, CacheEntry> cached = readCache(cache);
            List<Path> jars = discover(mods);
            AgentLog.infoAlways("manifest.pending jars=" + jars.size() + " dir=" + mods);
            for (Path jar : jars) {
                String rel = relative(jar, root);
                long size;
                long mtime;
                try {
                    size = Files.size(jar);
                    FileTime modified = Files.getLastModifiedTime(jar);
                    mtime = modified.toMillis();
                } catch (Throwable t) {
                    errors++;
                    AgentLog.warn("manifest.error path=" + rel + " reason=stat:"
                            + t.getClass().getSimpleName());
                    continue;
                }
                CacheEntry hit = cached.get(cacheKey(rel, size, mtime));
                if (hit != null && hit.sha256 != null && hit.sha256.matches("[0-9a-f]{64}")) {
                    entries.add(new Entry(rel, size, mtime, hit.sha256, true));
                    cacheHits++;
                    AgentLog.infoAlways("manifest.cache hit path=" + rel
                            + " sha256=" + hit.sha256);
                    continue;
                }
                try {
                    String sha = TrustAnchor.sha256(jar);
                    entries.add(new Entry(rel, size, mtime, sha, false));
                    hashed++;
                } catch (Throwable t) {
                    errors++;
                    AgentLog.warn("manifest.error path=" + rel + " reason=hash:"
                            + t.getClass().getSimpleName());
                }
            }
            entries.sort(Comparator.comparing(Entry::path));
            snapshot = new Snapshot(true, entries.size(), hashed, cacheHits, errors,
                    elapsedMillis(startNanos), entries, fatal);
            publishProperties(snapshot);
            try {
                writeCache(cache, snapshot.entries());
            } catch (Throwable t) {
                AgentLog.warn("manifest.error reason=cache-write:"
                        + t.getClass().getSimpleName());
            }
            AgentLog.infoAlways("manifest.done jars=" + entries.size()
                    + " hashed=" + hashed
                    + " cacheHit=" + cacheHits
                    + " errors=" + errors
                    + " tookMs=" + snapshot.tookMs());
        } catch (Throwable t) {
            fatal = t.getClass().getSimpleName();
            snapshot = new Snapshot(true, entries.size(), hashed, cacheHits, errors + 1,
                    elapsedMillis(startNanos), entries, fatal);
            publishProperties(snapshot);
            AgentLog.warn("manifest.error reason=" + fatal + " action=done-with-error", t);
        } finally {
            latch.countDown();
        }
    }

    /** 让模组侧状态行直接读到清单完成事实（跨类加载器只共享系统属性）。 */
    private static void publishProperties(Snapshot value) {
        try {
            System.setProperty("star_sword.manifest.done", value.done() ? "1" : "0");
            System.setProperty("star_sword.manifest.jars", Integer.toString(value.jars()));
            System.setProperty("star_sword.manifest.cacheHit", Integer.toString(value.cacheHits()));
            System.setProperty("star_sword.manifest.errors", Integer.toString(value.errors()));
            System.setProperty("star_sword.manifest.tookMs", Long.toString(value.tookMs()));
        } catch (Throwable ignored) {
            // 只影响展示
        }
    }

    private static long elapsedMillis(long startNanos) {
        long elapsed = System.nanoTime() - startNanos;
        return elapsed < 0L ? 0L : elapsed / 1_000_000L;
    }

    private static List<Path> discover(Path mods) throws IOException {
        if (!Files.isDirectory(mods)) {
            return List.of();
        }
        List<Path> jars = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(mods, 2)) {
            walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString()
                            .toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .forEach(jars::add);
        }
        jars.sort(Comparator.comparing(Path::toString, String.CASE_INSENSITIVE_ORDER));
        return jars;
    }

    private static String relative(Path file, Path root) {
        try {
            if (file.startsWith(root)) {
                return root.relativize(file).toString().replace('\\', '/');
            }
        } catch (RuntimeException ignored) {
            // 不同盘符/不同 root：退回绝对路径
        }
        return file.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    private static String cacheKey(String path, long size, long mtime) {
        return path + "\u0000" + size + "\u0000" + mtime;
    }

    private record CacheEntry(String path, long size, long mtime, String sha256) {
    }

    private static Map<String, CacheEntry> readCache(Path cache) {
        Map<String, CacheEntry> out = new LinkedHashMap<>();
        if (!Files.isRegularFile(cache)) {
            return out;
        }
        try {
            for (String line : Files.readAllLines(cache, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                CacheEntry entry = parseCacheLine(trimmed);
                out.put(cacheKey(entry.path, entry.size, entry.mtime), entry);
            }
        } catch (Throwable t) {
            AgentLog.warn("manifest.error reason=cache-read:"
                    + t.getClass().getSimpleName() + " action=ignore-cache");
            out.clear();
        }
        return out;
    }

    private static CacheEntry parseCacheLine(String line) {
        String path = jsonString(line, "path");
        String sha = jsonString(line, "sha256");
        long size = jsonLong(line, "size");
        long mtime = jsonLong(line, "mtime");
        if (path == null || sha == null) {
            throw new IllegalArgumentException("cache-field-missing");
        }
        return new CacheEntry(path, size, mtime, sha);
    }

    private static String jsonString(String line, String field) {
        String needle = "\"" + field + "\":";
        int at = line.indexOf(needle);
        if (at < 0) {
            return null;
        }
        int i = at + needle.length();
        while (i < line.length() && Character.isWhitespace(line.charAt(i))) {
            i++;
        }
        if (i >= line.length() || line.charAt(i) != '"') {
            return null;
        }
        i++;
        StringBuilder out = new StringBuilder();
        while (i < line.length()) {
            char c = line.charAt(i++);
            if (c == '"') {
                return out.toString();
            }
            if (c == '\\' && i < line.length()) {
                char esc = line.charAt(i++);
                switch (esc) {
                    case '"', '\\', '/' -> out.append(esc);
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    default -> out.append(esc);
                }
            } else {
                out.append(c);
            }
        }
        return null;
    }

    private static long jsonLong(String line, String field) {
        String needle = "\"" + field + "\":";
        int at = line.indexOf(needle);
        if (at < 0) {
            return Long.MIN_VALUE;
        }
        int i = at + needle.length();
        while (i < line.length() && Character.isWhitespace(line.charAt(i))) {
            i++;
        }
        int start = i;
        while (i < line.length() && (Character.isDigit(line.charAt(i)) || line.charAt(i) == '-')) {
            i++;
        }
        try {
            return Long.parseLong(line.substring(start, i));
        } catch (NumberFormatException bad) {
            return Long.MIN_VALUE;
        }
    }

    private static void writeCache(Path cache, List<Entry> entries) throws IOException {
        Path parent = cache.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        StringBuilder out = new StringBuilder();
        out.append("# star_sword manifest cache (path,size,mtime -> sha256); safe to delete\n");
        for (Entry entry : entries) {
            if (entry.sha256() == null) {
                continue;
            }
            out.append("{\"path\":\"").append(escape(entry.path()))
                    .append("\",\"size\":").append(entry.size())
                    .append(",\"mtime\":").append(entry.mtime())
                    .append(",\"sha256\":\"").append(entry.sha256()).append("\"}\n");
        }
        Path temp = cache.resolveSibling(cache.getFileName() + ".tmp");
        Files.writeString(temp, out, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        try {
            Files.move(temp, cache, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(temp, cache, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
