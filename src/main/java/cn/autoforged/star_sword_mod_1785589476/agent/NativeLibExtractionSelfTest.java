package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 离线自测：{@link NativeChannel} 的"jar 内嵌原生库自提取"逻辑（纯 JDK，不启动游戏、不需要真实 DLL）。
 *
 * <p>覆盖：资源路径/平台目录推导、从（大写扩展名的）合成 jar 提取、目标目录 {@code <sha12>} 命名、
 * 幂等复用（不重写）、哈希不符重写、无资源 jar、缺失/损坏 jar 的异常回退、
 * {@code property 显式自身 jar} 覆盖、生产入口 {@link NativeChannel#bundledLibrary(Path)} 与
 * {@link NativeChannel#findLibrary(Path)} 的插入位置。
 *
 * <p>运行（离线，从仓库根目录）：
 * <pre>
 *   javac -encoding UTF-8 -d build/classes \
 *     src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/NativeChannel.java \
 *     src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/NativeLibExtractionSelfTest.java
 *   java -cp build/classes cn.autoforged.star_sword_mod_1785589476.agent.NativeLibExtractionSelfTest
 * </pre>
 *
 * <p>验证一个真实 jar（例如测试分发 jar）：
 * <pre>
 *   java -cp build/classes cn.autoforged.star_sword_mod_1785589476.agent.NativeLibExtractionSelfTest \
 *     &lt;jar&gt; &lt;临时 gameDir&gt;
 * </pre>
 */
public final class NativeLibExtractionSelfTest {

    private static final String OS_NAME = System.getProperty("os.name");
    private static final String PLATFORM = NativeChannel.platformDir(OS_NAME);
    private static final String LIB_NAME = NativeChannel.platformLibNames(OS_NAME).get(0);
    private static final String RESOURCE_PATH = NativeChannel.RESOURCE_ROOT + "/" + PLATFORM + "/" + LIB_NAME;
    private static final byte[] FAKE_DLL = "not-a-real-dll-but-bytes-must-round-trip".getBytes(StandardCharsets.UTF_8);

    private static int checks;
    private static int failures;

    private NativeLibExtractionSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2) {
            verifyRealJar(Path.of(args[0]), Path.of(args[1]));
        } else {
            runSyntheticSuite();
        }
        System.out.println("--- " + checks + " checks, " + failures + " failure(s) ---");
        if (failures == 0) {
            System.out.println("NATIVE LIB EXTRACTION SELFTEST OK");
        } else {
            System.out.println("NATIVE LIB EXTRACTION SELFTEST FAILED");
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------
    // synthetic suite (no real DLL / no game)
    // ------------------------------------------------------------------

    private static void runSyntheticSuite() throws Exception {
        Path tmp = Files.createTempDirectory("ss-native-extract-test");
        String oldSelfJar = System.getProperty(NativeChannel.PROP_SELF_JAR);
        try {
            platformPaths();

            Path jar = tmp.resolve("libs").resolve("star_sword_mod-test.JAR"); // 大写扩展名，分发形态
            writeJar(jar, RESOURCE_PATH, FAKE_DLL);
            check("合成 jar 使用大写 .JAR 扩展名", jar.getFileName().toString().endsWith(".JAR"));
            String expectedSha = sha256Hex(FAKE_DLL);

            Path gameDir = Files.createDirectories(tmp.resolve("game"));
            NativeChannel.BundledLibrary first = NativeChannel.extractBundledLibrary(gameDir, jar.toFile(), OS_NAME);
            check("从合成 jar 提取成功", first != null && first.file.isFile());
            check("提取结果未复用（首次写入）", first != null && !first.reused);
            check("提取文件内容与资源字节一致", first != null
                    && java.util.Arrays.equals(Files.readAllBytes(first.file.toPath()), FAKE_DLL));
            check("提取结果 SHA-256 等于资源哈希", expectedSha.equals(first == null ? null : first.sha256));
            String rel = gameDir.toAbsolutePath().normalize().relativize(first.file.toPath().toAbsolutePath().normalize())
                    .toString().replace('\\', '/');
            check("提取路径为 config/star_sword/native/<sha12>/<libname>",
                    rel.equals(NativeChannel.EXTRACT_DIR + "/" + expectedSha.substring(0, 12) + "/" + LIB_NAME));
            check("sha256 前 12 位目录名正确", first.file.getParentFile().getName().equals(expectedSha.substring(0, 12)));

            NativeChannel.BundledLibrary second = NativeChannel.extractBundledLibrary(gameDir, jar.toFile(), OS_NAME);
            check("二次调用幂等复用同一文件", second != null && second.reused
                    && second.file.getAbsolutePath().equals(first.file.getAbsolutePath()));
            long shaDirs;
            try (Stream<Path> shaDirStream = Files.list(gameDir.resolve(NativeChannel.EXTRACT_DIR))) {
                shaDirs = shaDirStream.count();
            }
            check("复用路径只生成一个 sha 前缀目录", shaDirs == 1);

            // 哈希不符 -> 重写
            Files.write(first.file.toPath(), "corrupted".getBytes(StandardCharsets.UTF_8));
            NativeChannel.BundledLibrary rewritten =
                    NativeChannel.extractBundledLibrary(gameDir, jar.toFile(), OS_NAME);
            check("目标哈希不符时重写（reused=false）", rewritten != null && !rewritten.reused);
            check("重写后内容恢复", java.util.Arrays.equals(Files.readAllBytes(rewritten.file.toPath()), FAKE_DLL));

            // jar 里没资源 -> 不算错误，返回 null
            Path emptyJar = tmp.resolve("empty.JAR");
            writeJar(emptyJar, "other/file.txt", "x".getBytes(StandardCharsets.UTF_8));
            check("jar 内无对应资源时返回 null",
                    NativeChannel.extractBundledLibrary(tmp.resolve("g-empty"), emptyJar.toFile(), OS_NAME) == null);

            // gameDir 未知 -> 无法落盘，返回 null
            check("gameDir=null 时返回 null（不抛异常）",
                    NativeChannel.extractBundledLibrary(null, jar.toFile(), OS_NAME) == null);

            // 缺失 jar -> 不抛异常、返回 null（生产入口同样安全回退）
            boolean missingHandled;
            try {
                missingHandled = NativeChannel.extractBundledLibrary(tmp.resolve("g-missing"),
                        tmp.resolve("does-not-exist.jar").toFile(), OS_NAME) == null;
            } catch (IOException e) {
                missingHandled = false;
            }
            check("jar 路径不存在时安全返回 null（生产入口据此回退）", missingHandled);

            // 损坏 jar -> 退回 classloader（无资源）-> null，且不抛异常
            Path brokenJar = tmp.resolve("broken.JAR");
            Files.write(brokenJar, "this is not a zip".getBytes(StandardCharsets.UTF_8));
            boolean brokenHandled;
            try {
                brokenHandled = NativeChannel.extractBundledLibrary(tmp.resolve("g-broken"),
                        brokenJar.toFile(), OS_NAME) == null;
            } catch (IOException e) {
                brokenHandled = false;
            }
            check("损坏 jar 被兜底处理（返回 null，不抛异常）", brokenHandled);

            // 显式自身 jar 路径 + 生产入口：locateSelfJar / bundledLibrary / findLibrary
            System.setProperty(NativeChannel.PROP_SELF_JAR, jar.toAbsolutePath().toString());
            File self = NativeChannel.locateSelfJar();
            check("star_sword.native.selfjar 覆盖生效", self != null && self.isFile()
                    && self.getAbsolutePath().equals(jar.toAbsolutePath().toString()));

            Path gameDir2 = Files.createDirectories(tmp.resolve("game2"));
            File viaProduction = NativeChannel.bundledLibrary(gameDir2);
            check("生产入口 bundledLibrary 完成提取", viaProduction != null && viaProduction.isFile()
                    && java.util.Arrays.equals(Files.readAllBytes(viaProduction.toPath()), FAKE_DLL));

            Path gameDir3 = Files.createDirectories(tmp.resolve("game3"));
            File viaFind = NativeChannel.findLibrary(gameDir3);
            Path expectedFind = gameDir3.resolve(NativeChannel.EXTRACT_DIR)
                    .resolve(expectedSha.substring(0, 12)).resolve(LIB_NAME);
            check("findLibrary 命中 jar 内嵌提取（插在目录搜索之前）",
                    viaFind != null && viaFind.getAbsolutePath()
                            .equals(expectedFind.toAbsolutePath().toString()));

            // 显式自身 jar 指向不存在/损坏文件 -> 生产入口必须安全回退
            System.setProperty(NativeChannel.PROP_SELF_JAR, tmp.resolve("missing-self.jar").toString());
            check("自身 jar 缺失时 bundledLibrary 返回 null（不抛异常）",
                    NativeChannel.bundledLibrary(tmp.resolve("game4")) == null);
            System.setProperty(NativeChannel.PROP_SELF_JAR, brokenJar.toAbsolutePath().toString());
            check("自身 jar 损坏时 bundledLibrary 返回 null（不抛异常）",
                    NativeChannel.bundledLibrary(tmp.resolve("game5")) == null);
            System.clearProperty(NativeChannel.PROP_SELF_JAR);
        } finally {
            restore(NativeChannel.PROP_SELF_JAR, oldSelfJar);
            deleteRecursively(tmp);
        }
    }

    private static void platformPaths() {
        check("平台目录 Windows=x64 推导", NativeChannel.platformDir("Windows 11", "amd64").equals("win-x64"));
        check("平台目录 Linux=arm64 推导", NativeChannel.platformDir("Linux", "aarch64").equals("linux-arm64"));
        check("平台目录 macOS=x64 推导", NativeChannel.platformDir("Mac OS X", "x86_64").equals("mac-x64"));
        check("Windows 资源路径为 starsword/native/win-x64/starsword_jvmti.dll",
                NativeChannel.bundledResourcePath("Windows 11", "starsword_jvmti.dll")
                        .equals("starsword/native/win-x64/starsword_jvmti.dll"));
        check("当前平台资源路径与库名一致",
                NativeChannel.bundledResourcePath(OS_NAME, LIB_NAME).equals(RESOURCE_PATH));
    }

    // ------------------------------------------------------------------
    // real jar verification (e.g. the distributed .JAR)
    // ------------------------------------------------------------------

    private static void verifyRealJar(Path jar, Path gameDir) throws Exception {
        System.out.println("== 真实 jar 内嵌原生库提取验证 ==");
        System.out.println("jar        : " + jar.toAbsolutePath());
        System.out.println("gameDir    : " + gameDir.toAbsolutePath());
        System.out.println("platform   : " + PLATFORM);
        System.out.println("resource   : " + RESOURCE_PATH);
        Files.createDirectories(gameDir);
        NativeChannel.BundledLibrary first = NativeChannel.extractBundledLibrary(gameDir, jar.toFile(), OS_NAME);
        if (first == null) {
            failures++;
            System.out.println("[FAIL] jar 内没有 " + RESOURCE_PATH);
            return;
        }
        byte[] bytes = Files.readAllBytes(first.file.toPath());
        System.out.println("extracted  : " + first.file.getAbsolutePath());
        System.out.println("sha256     : " + first.sha256);
        System.out.println("size       : " + bytes.length + " bytes");
        System.out.println("reused     : " + first.reused);
        check("提取文件存在且大小 > 0", first.file.isFile() && bytes.length > 0);
        check("提取文件 SHA-256 与资源一致", first.sha256.equals(sha256Hex(bytes)));
        check("落盘目录名为 sha256 前 12 位",
                first.file.getParentFile().getName().equals(first.sha256.substring(0, 12)));
        NativeChannel.BundledLibrary second = NativeChannel.extractBundledLibrary(gameDir, jar.toFile(), OS_NAME);
        System.out.println("second call: " + second);
        check("二次调用复用（不重写）", second != null && second.reused
                && second.file.getAbsolutePath().equals(first.file.getAbsolutePath()));
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static void writeJar(Path jar, String entryName, byte[] content) throws IOException {
        Path parent = jar.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(jar))) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(content);
            zos.closeEntry();
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 临时目录清理失败不影响结果
                }
            });
        } catch (IOException ignored) {
            // 同上
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
    }
}
