package cn.autoforged.star_sword_mod_1785589476.dispatch;

import cn.autoforged.star_sword_mod_1785589476.agent.NativeChannel;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * B3 的<b>落盘/下发</b>层：把目标 jar 的类逐个预生成打空字节，写进
 * {@code config/star_sword/hollow/classes/}，并把 PID + jar + SHA-256 + 类清单写进
 * {@code active.tsv}，供 native CFLH 在加载期按类名取用。
 *
 * <p>为什么预生成而不是 native 生成：native 侧只承担"加载期顶回去"的时机，方法体生成、
 * 结构校验完全复用 Java 的 ASM + {@link HollowStructure}，两套实现不会漂移。
 *
 * <p>写入位置：<b>当前进程工作目录</b>下的 {@code config/star_sword/hollow}（native 默认值，
 * {@code ss_hollow.c} 用相对路径打开）；如果 Forge 的 gameDir 与工作目录不同，再额外写一份到
 * gameDir，保证两边至少有一边能对上。active.tsv 里的 PID 是唯一生效条件；进程重启后旧文件
 * 自动失效。
 */
public final class HollowStore {

    /** 与 native {@code hollowdir=} 默认值一致。 */
    public static final String RELATIVE_DIR = "config/star_sword/hollow";

    public static final String PROP_DIR = "star_sword.dispatch.hollow.dir";
    public static final String PROP_NATIVE_ACTIVE = "star_sword.dispatch.loadhollow.native";

    /** 单个 jar 最多预生成多少个类（防止误点名超大 jar 把内存/磁盘打满）。 */
    public static final int MAX_CLASSES = 4000;
    /** 单个 jar 预生成字节总量上限。 */
    public static final long MAX_TOTAL_BYTES = 64L * 1024L * 1024L;

    private HollowStore() {
    }

    /** 一个已预生成的类。 */
    public static final class Generated {
        public final String internalName;
        public final byte[] bytes;
        public final int methods;

        public Generated(String internalName, byte[] bytes, int methods) {
            this.internalName = internalName;
            this.bytes = bytes;
            this.methods = methods;
        }
    }

    /** 发布结果。 */
    public static final class PublishResult {
        public final boolean ok;
        public final int classes;
        public final boolean nativeActive;
        public final String detail;

        PublishResult(boolean ok, int classes, boolean nativeActive, String detail) {
            this.ok = ok;
            this.classes = classes;
            this.nativeActive = nativeActive;
            this.detail = detail;
        }
    }

    /** 目标来源（jar 文件或 classes 目录）；预生成阶段按 tick 逐类读取。 */
    public static final class Source implements AutoCloseable {
        final String jarPath;
        final ZipFile zip;
        final Map<String, Path> directoryFiles;

        private Source(String jarPath, ZipFile zip, Map<String, Path> directoryFiles) {
            this.jarPath = jarPath;
            this.zip = zip;
            this.directoryFiles = directoryFiles;
        }

        /** 打开 jar/目录；失败返回 null（调用方记 fail，不中断已完成的 redefine）。 */
        public static Source open(String jarPath) {
            if (jarPath == null || jarPath.isBlank()) {
                return null;
            }
            try {
                Path path = Path.of(jarPath);
                if (Files.isRegularFile(path)) {
                    return new Source(jarPath, new ZipFile(path.toFile()), null);
                }
                if (Files.isDirectory(path)) {
                    Map<String, Path> files = new LinkedHashMap<>();
                    try (var stream = Files.walk(path)) {
                        stream.filter(Files::isRegularFile)
                                .filter(file -> file.getFileName().toString().endsWith(".class"))
                                .sorted()
                                .forEach(file -> {
                                    String relative = path.relativize(file).toString()
                                            .replace('\\', '/');
                                    files.put(relative.substring(0,
                                            relative.length() - ".class".length()), file);
                                });
                    }
                    return new Source(jarPath, null, files);
                }
            } catch (Throwable throwable) {
                ModLog.log(ModLog.AGENT, "dispatch.loadhollow source-open-fail path="
                        + DispatchPolicy.describeTarget(jarPath) + " error=" + throwable);
            }
            return null;
        }

        /** 可打空的候选内部名（已过滤平台/我方/非 class 条目）。 */
        public List<String> names() {
            List<String> out = new ArrayList<>();
            if (zip != null) {
                var entries = zip.entries();
                while (entries.hasMoreElements() && out.size() < MAX_CLASSES) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (entry.isDirectory() || !name.endsWith(".class")) {
                        continue;
                    }
                    String internal = name.substring(0, name.length() - ".class".length());
                    if (internal.startsWith("META-INF/")) {
                        continue;
                    }
                    if (HollowTargets.refusedInternalName(internal)) {
                        continue;
                    }
                    out.add(internal);
                }
            } else if (directoryFiles != null) {
                for (String name : directoryFiles.keySet()) {
                    if (out.size() >= MAX_CLASSES) {
                        break;
                    }
                    if (!HollowTargets.refusedInternalName(name)) {
                        out.add(name);
                    }
                }
            }
            return out;
        }

        /** 读取某个类的原始字节；失败返回 null。 */
        public byte[] read(String internalName) {
            try {
                if (zip != null) {
                    ZipEntry entry = zip.getEntry(internalName + ".class");
                    if (entry == null) {
                        return null;
                    }
                    try (InputStream in = zip.getInputStream(entry)) {
                        return in.readAllBytes();
                    }
                }
                if (directoryFiles != null) {
                    Path file = directoryFiles.get(internalName);
                    return file == null ? null : Files.readAllBytes(file);
                }
            } catch (Throwable ignored) {
                // 单类读取失败按"这一类没有字节"处理
            }
            return null;
        }

        @Override
        public void close() {
            if (zip != null) {
                try {
                    zip.close();
                } catch (IOException ignored) {
                    // 关闭失败不影响已读出的字节
                }
            }
        }
    }

    /** 预生成一个类；结构不通过/没有可打空方法返回 null（该 jar 条目跳过，不算失败）。 */
    public static Generated generate(Source source, String internalName, ClassLoader loader) {
        if (source == null || internalName == null) {
            return null;
        }
        byte[] original = source.read(internalName);
        if (original == null) {
            return null;
        }
        HollowPatcher.PatchResult result = HollowPatcher.patch(loader, original);
        if (!result.ok) {
            return null;
        }
        return new Generated(internalName, result.bytes, result.methods);
    }

    /**
     * 落盘并下发。写 classes/ + active.tsv，设置系统属性。失败返回 ok=false，不抛异常。
     *
     * @param nativeActive 是否认定 native CFLH 通道可用；true 时 agent fallback 会跳过
     */
    public static PublishResult publish(String jarPath, String jarSha, List<Generated> generated,
                                        boolean nativeActive) {
        if (generated == null || generated.isEmpty()) {
            return new PublishResult(false, 0, false, "no-generated-classes");
        }
        long pid = ProcessHandle.current().pid();
        List<String> names = new ArrayList<>(generated.size());
        for (Generated value : generated) {
            names.add(value.internalName);
        }
        byte[] tsv = HollowTargets.activeTsv(pid, jarPath, jarSha, names)
                .getBytes(StandardCharsets.UTF_8);
        StringBuilder detail = new StringBuilder();
        int writtenDirs = 0;
        for (Path dir : targetDirs()) {
            try {
                writeTo(dir, generated, tsv);
                writtenDirs++;
                detail.append(dir).append(' ');
            } catch (Throwable throwable) {
                detail.append("FAILED:").append(dir).append("(").append(throwable).append(") ");
                ModLog.log(ModLog.AGENT, "dispatch.loadhollow.publish.fail dir=" + dir
                        + " error=" + throwable);
            }
        }
        boolean ok = writtenDirs > 0;
        try {
            System.setProperty(PROP_DIR, targetDirs().get(0).toAbsolutePath().toString());
            System.setProperty("star_sword.dispatch.loadhollow.path", jarPath == null ? "" : jarPath);
            System.setProperty("star_sword.dispatch.loadhollow.sha", jarSha == null ? "" : jarSha);
            System.setProperty("star_sword.dispatch.loadhollow.enabled", ok ? "true" : "false");
            System.setProperty(PROP_NATIVE_ACTIVE, nativeActive ? "true" : "false");
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "dispatch.loadhollow.publish.prop-fail error=" + throwable);
        }
        if (ok) {
            ModLog.log(ModLog.AGENT, "dispatch.loadhollow publish ok=1 pid=" + pid
                    + " jar=" + DispatchPolicy.describeTarget(jarPath)
                    + " sha256=" + DispatchPolicy.shortSha(jarSha)
                    + " classes=" + generated.size()
                    + " native=" + (nativeActive ? 1 : 0)
                    + " dirs=[" + detail.toString().trim() + "]");
        }
        return new PublishResult(ok, generated.size(), nativeActive,
                detail.toString().trim());
    }

    /**
     * native CFLH 通道是否可用。
     *
     * <p>判据：显式属性 {@value #PROP_NATIVE_ACTIVE}=true（测试/运维强制），或启动参数里有我方
     * {@code -agentpath:...star_sword_jvmti...}。运行期 attach 的情形保守返回 false：
     * 让 agent fallback 继续兜底，宁可双重覆盖也不让加载期出现空窗。
     */
    public static boolean nativeChannelAvailable() {
        try {
            if (truthy(System.getProperty(PROP_NATIVE_ACTIVE))) {
                return true;
            }
            NativeChannel.StartupEntry entry = NativeChannel.startupEntry();
            return entry != null && entry.nativeAgentpath;
        } catch (Throwable throwable) {
            return false;
        }
    }

    /**
     * 只武装 agent fallback（不写盘/无 native 时用）：把路径 + SHA 写进系统属性，
     * 让 agent 的 {@code DispatchLoadTransformer} 在链上现场生成打空字节。
     */
    public static void armFallback(String jarPath, String jarSha) {
        try {
            System.setProperty("star_sword.dispatch.loadhollow.path", jarPath == null ? "" : jarPath);
            System.setProperty("star_sword.dispatch.loadhollow.sha", jarSha == null ? "" : jarSha);
            System.setProperty("star_sword.dispatch.loadhollow.enabled", "true");
            System.setProperty(PROP_NATIVE_ACTIVE, "false");
            ModLog.log(ModLog.AGENT, "dispatch.loadhollow fallback-arm path="
                    + DispatchPolicy.describeTarget(jarPath)
                    + " sha256=" + DispatchPolicy.shortSha(jarSha));
        } catch (Throwable throwable) {
            ModLog.log(ModLog.AGENT, "dispatch.loadhollow fallback-arm-fail error=" + throwable);
        }
    }

    /** status 命令的加载期一行（active.tsv 是否存在、PID 是否匹配、预生成类数）。 */
    public static String statusLine() {
        try {
            Path active = targetDirs().get(0).resolve("active.tsv");
            if (!Files.isRegularFile(active)) {
                return "加载期打空: 未下发（无 native / 未点名 jar）";
            }
            String tsv = Files.readString(active, StandardCharsets.UTF_8);
            long pid = HollowTargets.parsePid(tsv);
            long self = ProcessHandle.current().pid();
            int count = HollowTargets.parseClassNames(tsv).size();
            return "加载期打空: pid=" + pid + (pid == self ? "(本进程)" : "(已失效)")
                    + " 预生成类=" + count + " native=" + (nativeChannelAvailable() ? 1 : 0)
                    + " dir=" + active.getParent();
        } catch (Throwable throwable) {
            return "加载期打空: 读取失败 " + throwable;
        }
    }

    /** 停机清理：删掉 active.tsv（进程内撤销）；classes 留作诊断，PID 门保证下个进程不生效。 */
    public static void clear() {
        for (Path dir : targetDirs()) {
            try {
                Files.deleteIfExists(dir.resolve("active.tsv"));
            } catch (Throwable ignored) {
                // 清理失败只影响诊断；PID 门仍然是最终保障
            }
        }
        try {
            System.clearProperty(PROP_DIR);
            System.clearProperty(PROP_NATIVE_ACTIVE);
        } catch (Throwable ignored) {
            // 进程退出后属性自然消失
        }
    }

    /** 写入目录：先清掉旧 classes，再逐类写文件，最后原子替换 active.tsv（PID 门最后生效）。 */
    private static void writeTo(Path dir, List<Generated> generated, byte[] tsv) throws IOException {
        Path classes = dir.resolve("classes");
        deleteRecursively(classes);
        Files.createDirectories(classes);
        for (Generated value : generated) {
            Path file = classes.resolve(value.internalName + ".class");
            Files.createDirectories(file.getParent());
            Files.write(file, value.bytes);
        }
        Path active = dir.resolve("active.tsv");
        Path temp = dir.resolve("active.tsv.tmp");
        Files.write(active.getParent().resolve("active.tsv.tmp"), tsv);
        try {
            Files.move(temp, active, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (Throwable atomicFailed) {
            Files.move(temp, active, StandardCopyOption.REPLACE_EXISTING);
        }
        ModLog.log(ModLog.AGENT, "dispatch.loadhollow.write dir=" + dir
                + " classes=" + generated.size());
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }

    /** native 默认读工作目录；同时覆盖 gameDir（两者通常相同）。 */
    private static List<Path> targetDirs() {
        List<Path> out = new ArrayList<>(2);
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize()
                .resolve(RELATIVE_DIR);
        out.add(cwd);
        Path game = gameDir();
        if (game != null) {
            Path candidate = game.toAbsolutePath().normalize().resolve(RELATIVE_DIR);
            if (!candidate.equals(cwd)) {
                out.add(candidate);
            }
        }
        return out;
    }

    /** Forge gameDir；拿不到时返回 null（只用工作目录）。用反射避免离线测试链接 Forge。 */
    private static Path gameDir() {
        try {
            Class<?> loader = Class.forName("net.minecraftforge.fml.loading.FMLLoader");
            Object result = loader.getMethod("getGamePath").invoke(null);
            return result instanceof Path path ? path : null;
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static boolean truthy(String value) {
        return value != null && ("1".equals(value) || "true".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value));
    }
}
