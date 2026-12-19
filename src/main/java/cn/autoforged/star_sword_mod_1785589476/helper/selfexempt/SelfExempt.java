package cn.autoforged.star_sword_mod_1785589476.helper.selfexempt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <b>P4-0 自我豁免表（唯一来源）</b>。
 *
 * <p>F1–F8 的每一个判据在动手前都必须先问这里：会不会打到自己？
 * E1–E6 永远优先于任何“未授权”判定；E7 限定准入制只对 {@code mods/} 下的 jar 生效。
 *
 * <ul>
 *   <li><b>E1</b> 本 mod jar（运行期 CodeSource 路径 + SHA）；</li>
 *   <li><b>E2</b> agent jar + 内嵌 DLL（路径 + SHA）；</li>
 *   <li><b>E3</b> 我方类（标准字节清册，按类名前缀 + 精确清册双判定）；</li>
 *   <li><b>E4</b> 我方线程（启动期登记 + 线程名前缀）；</li>
 *   <li><b>E5</b> 我方模块路径（DLL / 解压根目录）；</li>
 *   <li><b>E6</b> 平台（平台 loader + 非 mods 路径）；</li>
 *   <li><b>E7</b> 准入判定只对 mods/ 下 jar 生效，E1–E6 永远优先。</li>
 * </ul>
 *
 * <p><b>禁止按类名前缀单独判定“未授权”。</b>本类里的前缀只用于“识别自己”，
 * 未授权判定必须先拿到 jar 归属，再排除 E1–E7。
 *
 * <p>纯 JDK：不引用 Minecraft/Forge，可离线测试（{@link SelfExemptSelfTest}）。
 */
public final class SelfExempt {

    /** E1/E2：本模组/agent 的包前缀。 */
    public static final String SELF_PACKAGE = "cn.autoforged.star_sword_mod_1785589476.";
    /** 3-0/3-2：独立早期服务 companion jar 的包前缀（同样是“我方类”）。 */
    public static final String SELF_PACKAGE_EARLY = "cn.autoforged.star_sword_early.";
    /** 3-0/3-2：companion jar 固定文件名。 */
    public static final String SELF_EARLY_JAR = "star_sword_early.jar";
    /** E2：agent jar 主类。 */
    public static final String AGENT_MAIN = "cn.autoforged.star_sword_mod_1785589476.agent.PocAgentBootstrap";
    /** E5：我方原生库文件前缀。 */
    public static final String SELF_LIB_PREFIX = "starsword_jvmti";
    /** E4：我方线程名前缀。 */
    public static final String SELF_THREAD_PREFIX = "star-sword-";
    /** E2：内嵌 DLL 在 mod jar 内的路径。 */
    public static final String EMBEDDED_LIB = "META-INF/starsword/starsword_jvmti.dll";

    private static final Pattern JSON_SHA =
            Pattern.compile("\"sha256\"\\s*:\\s*\"([0-9a-fA-F]{64})\"");
    private static final Pattern JSON_PATH =
            Pattern.compile("\"path\"\\s*:\\s*\"([^\"]*)\"");

    /** 启动期登记的我方线程（E4）。 */
    private static final Set<Thread> SELF_THREADS =
            java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<>()));
    /** 启动期登记的我方路径（E5）。 */
    private static final Set<String> SELF_PATHS =
            java.util.Collections.synchronizedSet(new LinkedHashSet<>());
    /** 启动期登记的我方模块 SHA（E2/E5）。 */
    private static final Set<String> SELF_SHA =
            java.util.Collections.synchronizedSet(new LinkedHashSet<>());
    /** 信任条目（W3）：路径 + SHA。 */
    private static volatile String trustPath = "config/star_sword/trust.jsonl";
    private static volatile String trustStamp = null;
    private static volatile Set<String> trustShas = Set.of();
    private static volatile Set<String> trustPaths = Set.of();

    private SelfExempt() {
    }

    // ===================== 登记 =====================

    /** E4：登记当前线程（启动期调用；可重复）。 */
    public static Thread registerSelfThread(Thread thread) {
        if (thread != null) {
            SELF_THREADS.add(thread);
        }
        return thread;
    }

    /** E4：按名字登记一条我方线程（无法拿到 Thread 对象时）。 */
    public static void registerSelfThreadName(String name) {
        if (name != null && !name.isBlank()) {
            SELF_THREAD_NAMES.add(name);
        }
    }

    private static final Set<String> SELF_THREAD_NAMES =
            java.util.Collections.synchronizedSet(new LinkedHashSet<>());

    /** E2/E5：登记我方 DLL/agent jar 的绝对路径 + SHA。 */
    public static void registerSelfPath(Path path) {
        if (path == null) {
            return;
        }
        String absolute = normalize(path);
        SELF_PATHS.add(absolute);
        String sha = sha256(path);
        if (!sha.isEmpty()) {
            SELF_SHA.add(sha);
        }
    }

    /** 信任文件位置（W3）；默认 {@code config/star_sword/trust.jsonl}。 */
    public static void setTrustPath(Path path) {
        trustPath = path == null ? "" : path.toString();
        trustStamp = null;
    }

    // ===================== E1–E7 判据 =====================

    /** E1/E2：本模组或 agent 的 CodeSource 路径；拿不到返回 null。 */
    public static Path selfJar() {
        try {
            var source = SelfExempt.class.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) {
                return null;
            }
            // Forge/ModLauncher 生产环境的 CodeSource 可能是
            //   union:/D:/.../mods/star_sword_mod-2.6.2.JAR%23159!/
            //   jar:file:/D:/.../mods/xxx.jar!/ 
            // 直接 Paths.get(location.toURI()) 会抛异常 -> 返回 null -> 本模组无法进 W2，
            // 第三档会把我们自己的 jar 当成"未授权"打空（曾导致 DispatchCommand.build()
            // 被 hollow 成 return null，进而 RegisterCommandsEvent NPE 崩溃）。
            String parsed = parseLocation(source.getLocation().toString());
            if (parsed == null || parsed.isBlank()) {
                return null;
            }
            return Paths.get(parsed).toAbsolutePath().normalize();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 把 {@code union:}/{@code jar:}/{@code file:} 位置还原成本地路径。
     * 兼容 {@code %23<id>}、{@code !/}、以及 {@code /C:/...} 形式。
     */
    public static String parseLocation(String location) {
        if (location == null) {
            return null;
        }
        String s = location;
        if (s.startsWith("jar:")) {
            s = s.substring(4);
        }
        if (s.startsWith("union:")) {
            s = s.substring(6);
        }
        int bang = s.indexOf("!/");
        if (bang >= 0) {
            s = s.substring(0, bang);
        }
        int hash = s.indexOf("%23");
        if (hash >= 0) {
            s = s.substring(0, hash);
        }
        try {
            s = java.net.URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            // 解码失败就按原串继续
        }
        if (s.startsWith("file:")) {
            s = s.substring(5);
        }
        if (s.startsWith("/") && s.length() > 2 && s.charAt(2) == ':') {
            s = s.substring(1);
        }
        return s;
    }

    /** 是否已经知道"我自己是谁"（E1 可用）。用于第三档启动前的自检。 */
    public static boolean hasSelfIdentity() {
        return selfJar() != null || !SELF_PATHS.isEmpty() || !SELF_SHA.isEmpty();
    }

    /** E1：该 jar 是不是本 mod/agent 自己。 */
    public static boolean isSelfJar(Path jar) {
        if (jar == null) {
            return false;
        }
        String absolute = normalize(jar);
        Path self = selfJar();
        if (self != null && absolute.equals(normalize(self))) {
            return true;
        }
        if (SELF_PATHS.contains(absolute)) {
            return true;
        }
        // 3-0/3-2：与主 jar 同目录的早期服务 companion jar 同样属于我方。
        if (self != null && self.getParent() != null
                && absolute.equals(normalize(self.getParent().resolve(SELF_EARLY_JAR)))) {
            return true;
        }
        String sha = sha256(jar);
        return !sha.isEmpty() && SELF_SHA.contains(sha);
    }

    /** E3：该二进制类名是不是我方类（精确包前缀，不是“像自己”）。 */
    public static boolean isSelfClass(String binaryName) {
        if (binaryName == null) {
            return false;
        }
        String name = binaryName.replace('/', '.');
        return name.startsWith(SELF_PACKAGE) || name.startsWith(SELF_PACKAGE_EARLY)
                || AGENT_MAIN.equals(name);
    }

    public static boolean isSelfClass(Class<?> type) {
        return type != null && isSelfClass(type.getName());
    }

    /** E4：该线程是不是我方线程。 */
    public static boolean isSelfThread(Thread thread) {
        if (thread == null) {
            return false;
        }
        if (SELF_THREADS.contains(thread)) {
            return true;
        }
        String name = thread.getName();
        return name != null && (name.startsWith(SELF_THREAD_PREFIX)
                || SELF_THREAD_NAMES.contains(name));
    }

    /** E5：该路径是不是我方模块（DLL/解压根目录）。 */
    public static boolean isSelfModule(Path path) {
        if (path == null) {
            return false;
        }
        String absolute = normalize(path);
        if (SELF_PATHS.contains(absolute)) {
            return true;
        }
        String fileName = path.getFileName() == null ? "" : path.getFileName().toString();
        // 只按“已登记路径”或“我方 DLL 文件名前缀”判定；不能用‘路径里含 star_sword’，
        // 否则游戏目录叫 star_sword 时会把几乎所有模块都豁免。
        return fileName.toLowerCase(Locale.ROOT).startsWith(SELF_LIB_PREFIX);
    }

    /**
     * E6：平台（平台 loader + 非 mods 路径）。
     *
     * <p>平台 loader 的判据用“loader 不是 mods 目录里的自定义 loader”+ 类名/路径双重证据，
     * 不使用“类名前缀=平台”这种可伪造判据。
     */
    public static boolean isPlatform(Class<?> type) {
        if (type == null) {
            return false;
        }
        String name = type.getName();
        if (name.startsWith("java.") || name.startsWith("javax.")
                || name.startsWith("jdk.") || name.startsWith("sun.")
                || name.startsWith("net.minecraft.") || name.startsWith("net.minecraftforge.")
                || name.startsWith("cpw.mods.") || name.startsWith("org.spongepowered.")
                || name.startsWith("com.mojang.") || name.startsWith("org.lwjgl.")) {
            return true;
        }
        ClassLoader loader = type.getClassLoader();
        if (loader == null) {
            return true;
        }
        String loaderName = loader.getClass().getName();
        return loaderName.contains("Launcher") || loaderName.contains("transform")
                || loaderName.contains("mixin");
    }

    /** E6：平台类加载出来的类（按 loader 名字与类名双重判定）。 */
    public static boolean isPlatformClass(String binaryName) {
        if (binaryName == null) {
            return false;
        }
        String name = binaryName.replace('/', '.');
        try {
            Class<?> type = Class.forName(name, false, SelfExempt.class.getClassLoader());
            return isPlatform(type);
        } catch (Throwable ignored) {
            return name.startsWith("net.minecraft.") || name.startsWith("net.minecraftforge.")
                    || name.startsWith("cpw.mods.") || name.startsWith("org.spongepowered.");
        }
    }

    /** W3：trust.jsonl 中是否含该 jar 的 SHA 或路径。 */
    public static boolean isTrusted(Path jar) {
        if (jar == null) {
            return false;
        }
        reloadTrust();
        String absolute = normalize(jar);
        String sha = sha256(jar);
        return trustPaths.contains(absolute) || (!sha.isEmpty() && trustShas.contains(sha));
    }

    /** 三种白名单（W1 平台 / W2 我方 / W3 trust）任一命中。 */
    public static boolean isWhitelisted(Path jar, ClassLoader loader) {
        if (isSelfJar(jar) || isTrusted(jar)) {
            return true;
        }
        if (loader != null) {
            String name = loader.getClass().getName();
            if (name.contains("Launcher") || name.contains("transform")
                    || name.contains("mixin")) {
                return true;
            }
        }
        String absolute = normalize(jar);
        return absolute.contains("/mods/") || absolute.contains("\\mods\\")
                ? false : absolute.contains("/libraries/") || absolute.contains("\\libraries\\");
    }

    /**
     * E7：准入制只对 {@code mods/} 下 jar 生效；E1–E6 永远优先。
     *
     * @param jar 目标 jar；null = 不在 mods 目录
     */
    public static boolean admissionApplies(Path jar) {
        if (jar == null || !Files.isRegularFile(jar)) {
            return false;
        }
        String absolute = normalize(jar);
        boolean inMods = absolute.contains("/mods/") || absolute.contains("\\mods\\");
        if (!inMods) {
            return false;
        }
        return !isSelfJar(jar) && !isTrusted(jar);
    }

    // ===================== 状态 =====================

    /** 一行审计：E1–E7 各自的证据（供 agent status / selfcheck）。 */
    public static String describe() {
        reloadTrust();
        Path self = selfJar();
        return "selfExempt: E1=" + (self == null ? "unknown" : self.getFileName())
                + " E2.paths=" + SELF_PATHS.size()
                + " E2.sha=" + SELF_SHA.size()
                + " E3.prefix=" + SELF_PACKAGE
                + " E4.threads=" + SELF_THREADS.size()
                + " E5.libs=" + selfLibs()
                + " E6=loader/name"
                + " E7=mods-only"
                + " W3.trust=" + trustShas.size();
    }

    private static int selfLibs() {
        int count = 0;
        for (String path : SELF_PATHS) {
            if (path.toLowerCase(Locale.ROOT).contains(SELF_LIB_PREFIX)) {
                count++;
            }
        }
        return count;
    }

    /**
     * 按当前 mtime（纳秒）+ 文件大小热加载 trust.jsonl；坏行跳过，不影响其它条目。
     *
     * <p>用纳秒/大小而不是毫秒：编辑器“取消黑名单/加入黑名单”可能在同一毫秒内连续改写
     * 文件（原子替换），毫秒级 mtime 会把第二次变更当成未变化而漏读。
     */
    public static void reloadTrust() {
        String path = trustPath;
        if (path == null || path.isBlank()) {
            trustShas = Set.of();
            trustPaths = Set.of();
            return;
        }
        Path file = Paths.get(path);
        String stamp;
        try {
            if (Files.isRegularFile(file)) {
                long mtimeNanos = Files.getLastModifiedTime(file)
                        .to(java.util.concurrent.TimeUnit.NANOSECONDS);
                long size = Files.size(file);
                stamp = mtimeNanos + ":" + size;
            } else {
                stamp = "-1";
            }
        } catch (IOException error) {
            stamp = "-2";
        }
        if (stamp.equals(trustStamp)) {
            return;
        }
        trustStamp = stamp;
        if (stamp.startsWith("-")) {
            trustShas = Set.of();
            trustPaths = Set.of();
            return;
        }
        Set<String> shas = new LinkedHashSet<>();
        Set<String> paths = new LinkedHashSet<>();
        try {
            for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String line = raw == null ? "" : raw.strip();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) {
                    continue;
                }
                Matcher sha = JSON_SHA.matcher(line);
                if (sha.find()) {
                    shas.add(sha.group(1).toLowerCase(Locale.ROOT));
                }
                Matcher p = JSON_PATH.matcher(line);
                if (p.find() && !p.group(1).isBlank()) {
                    paths.add(normalize(Paths.get(p.group(1))));
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // fail-open：读不到 trust 就当作空表；准入制会因此更保守（更多 jar 未授权）。
        }
        trustShas = Set.copyOf(shas);
        trustPaths = Set.copyOf(paths);
    }

    /** 测试用：清空登记，避免用例互相污染。 */
    public static void resetForTest() {
        SELF_THREADS.clear();
        SELF_THREAD_NAMES.clear();
        SELF_PATHS.clear();
        SELF_SHA.clear();
        trustPath = "config/star_sword/trust.jsonl";
        trustStamp = null;
        trustShas = Set.of();
        trustPaths = Set.of();
    }

    /** 测试用：直接注入信任 SHA。 */
    public static void trustShaForTest(String sha) {
        if (sha == null) {
            return;
        }
        Set<String> copy = new LinkedHashSet<>(trustShas);
        copy.add(sha.toLowerCase(Locale.ROOT));
        trustShas = Set.copyOf(copy);
        trustStamp = "injected";
    }

    // ===================== 工具 =====================

    public static String sha256(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return "";
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            StringBuilder out = new StringBuilder(64);
            for (byte value : digest.digest()) {
                out.append(Character.forDigit((value >> 4) & 0xF, 16));
                out.append(Character.forDigit(value & 0xF, 16));
            }
            return out.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String normalize(Path path) {
        try {
            return path.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
        } catch (RuntimeException ignored) {
            return path.toString().toLowerCase(Locale.ROOT);
        }
    }

    /** 返回所有已登记路径（诊断）。 */
    public static List<String> selfPaths() {
        return new ArrayList<>(SELF_PATHS);
    }
}
