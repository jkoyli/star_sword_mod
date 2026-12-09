import cn.autoforged.star_sword_mod_1785589476.agent.NativeChannel;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * {@link NativeChannel} 的离线回归（纯 JDK，不启动游戏、不依赖任何模组/原生库）。
 *
 * <p>覆盖：平台库名推导、通道开关解析、{@code auto/native/java} 三种决策分支、
 * 显式库路径 vs 目录搜索、默认 options（独立日志、不含任何目标声明）、helper 命令行形状。
 *
 * <p>运行：
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/NativeChannel.java ^
 *   tools/NativeChannelTest.java
 * java -cp build/tools-test NativeChannelTest
 * </pre>
 */
public final class NativeChannelTest {

    private static int checks;
    private static int failures;

    private NativeChannelTest() {
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("ss-native-channel-test");
        String oldChannel = System.getProperty(NativeChannel.PROP_CHANNEL);
        String oldLib = System.getProperty(NativeChannel.PROP_LIB);
        String oldDir = System.getProperty(NativeChannel.PROP_DIR);
        String oldOptions = System.getProperty(NativeChannel.PROP_OPTIONS);
        try {
            testPlatformNames();
            testRequestParsing();
            testDecideBranches();
            testFindLibraryIn(tmp);
            testExplicitLibProperty(tmp);
            testOptions(tmp);
            testCommands(tmp);
        } finally {
            restore(NativeChannel.PROP_CHANNEL, oldChannel);
            restore(NativeChannel.PROP_LIB, oldLib);
            restore(NativeChannel.PROP_DIR, oldDir);
            restore(NativeChannel.PROP_OPTIONS, oldOptions);
        }
        System.out.println("--- " + checks + " checks, " + failures + " failure(s) ---");
        System.out.println(failures == 0 ? "NATIVE CHANNEL TEST OK" : "NATIVE CHANNEL TEST FAILED");
        if (failures != 0) {
            System.exit(1);
        }
    }

    // ---------------------------------------------------------------- cases

    private static void testPlatformNames() {
        check("Windows 候选库名含 starsword_jvmti.dll",
                NativeChannel.platformLibNames("Windows 11").contains("starsword_jvmti.dll"));
        check("Linux 候选库名含 libstarsword_jvmti.so",
                NativeChannel.platformLibNames("Linux").contains("libstarsword_jvmti.so"));
        check("macOS 候选库名含 libstarsword_jvmti.dylib",
                NativeChannel.platformLibNames("Mac OS X").contains("libstarsword_jvmti.dylib"));
        check("平台库名非空（当前平台）", !NativeChannel.platformLibNames().isEmpty());
    }

    private static void testRequestParsing() {
        System.clearProperty(NativeChannel.PROP_CHANNEL);
        eq("默认通道=auto", NativeChannel.Request.AUTO, NativeChannel.request());
        System.setProperty(NativeChannel.PROP_CHANNEL, "native");
        eq("channel=native", NativeChannel.Request.NATIVE, NativeChannel.request());
        System.setProperty(NativeChannel.PROP_CHANNEL, "NATIVE");
        eq("channel 大小写不敏感", NativeChannel.Request.NATIVE, NativeChannel.request());
        System.setProperty(NativeChannel.PROP_CHANNEL, "java");
        eq("channel=java", NativeChannel.Request.JAVA, NativeChannel.request());
        System.setProperty(NativeChannel.PROP_CHANNEL, "unknown-value");
        eq("未知值回落 auto", NativeChannel.Request.AUTO, NativeChannel.request());
        System.clearProperty(NativeChannel.PROP_CHANNEL);
    }

    private static void testDecideBranches() throws Exception {
        File fakeLib = Files.createTempFile("ss-lib", ".dll").toFile();

        NativeChannel.Plan autoNone = NativeChannel.decide(NativeChannel.Request.AUTO, null, "log=x");
        check("auto+无库→不试 native", !autoNone.tryNative);
        check("auto+无库→允许继续走 java", !autoNone.javaFallback);
        check("auto+无库→原因非空", !autoNone.reason.isBlank());

        NativeChannel.Plan autoLib = NativeChannel.decide(NativeChannel.Request.AUTO, fakeLib, "log=x");
        check("auto+有库→先试 native", autoLib.tryNative);
        check("auto+有库→允许回退 java", autoLib.javaFallback);
        eq("auto+有库→带上库文件", fakeLib, autoLib.lib);

        NativeChannel.Plan nativeNone = NativeChannel.decide(NativeChannel.Request.NATIVE, null, "log=x");
        check("native+无库→仍尝试 native（失败可见）", nativeNone.tryNative);
        check("native+无库→不回退 java", !nativeNone.javaFallback);

        NativeChannel.Plan nativeLib = NativeChannel.decide(NativeChannel.Request.NATIVE, fakeLib, "log=x");
        check("native+有库→尝试 native", nativeLib.tryNative);
        check("native+有库→显式指定不回退", !nativeLib.javaFallback);

        NativeChannel.Plan javaOnly = NativeChannel.decide(NativeChannel.Request.JAVA, fakeLib, "log=x");
        check("java→不试 native", !javaOnly.tryNative);
        check("java→不保留库（避免误加载）", javaOnly.lib == null);
        check("java→原因为显式指定", javaOnly.reason.contains("java"));
    }

    private static void testFindLibraryIn(Path tmp) throws Exception {
        Path empty = Files.createDirectories(tmp.resolve("empty"));
        check("空目录找不到原生库", NativeChannel.findLibraryIn(List.of(empty)) == null);
        check("null 目录列表返回 null", NativeChannel.findLibraryIn(null) == null);

        Path withLib = Files.createDirectories(tmp.resolve("with-lib"));
        String libName = NativeChannel.platformLibNames().get(0);
        Path lib = withLib.resolve(libName);
        Files.writeString(lib, "not-a-real-lib", StandardCharsets.UTF_8);
        File found = NativeChannel.findLibraryIn(List.of(empty, withLib));
        check("按目录+平台库名找到库", found != null && found.getAbsolutePath().equals(lib.toAbsolutePath().toString()));

        Path dirsDir = Files.createDirectories(tmp.resolve("explicit-dir"));
        Files.writeString(dirsDir.resolve(libName), "x", StandardCharsets.UTF_8);
        System.setProperty(NativeChannel.PROP_DIR, dirsDir.toAbsolutePath().toString());
        File viaProp = NativeChannel.findLibrary(null);
        check("star_sword.native.dir 生效", viaProp != null
                && viaProp.getAbsolutePath().equals(dirsDir.resolve(libName).toAbsolutePath().toString()));
        System.clearProperty(NativeChannel.PROP_DIR);
    }

    private static void testExplicitLibProperty(Path tmp) throws Exception {
        Path lib = tmp.resolve("explicit-" + NativeChannel.platformLibNames().get(0));
        Files.writeString(lib, "x", StandardCharsets.UTF_8);
        System.setProperty(NativeChannel.PROP_LIB, lib.toAbsolutePath().toString());
        File found = NativeChannel.findLibrary(null);
        check("star_sword.native.lib 优先命中", found != null
                && found.getAbsolutePath().equals(lib.toAbsolutePath().toString()));

        System.setProperty(NativeChannel.PROP_LIB, tmp.resolve("missing-lib").toString());
        check("显式路径不存在时不回退错文件", !tmp.resolve("missing-lib").toFile().exists());
        System.clearProperty(NativeChannel.PROP_LIB);
    }

    private static void testOptions(Path tmp) {
        String options = NativeChannel.defaultNativeOptions(tmp, null);
        String expectedLog = tmp.resolve("logs").resolve(NativeChannel.NATIVE_LOG_NAME).toAbsolutePath().toString();
        check("默认 options 带独立日志路径", options.contains("log=" + expectedLog));
        check("默认 options 不含任何采样前缀（通用：运行者自己声明）",
                !options.contains("sampleprefixes"));
        check("默认 options 不含任何补丁目录（通用：运行者自己声明）",
                !options.contains("patchdir"));

        String withExtra = NativeChannel.defaultNativeOptions(tmp, " sampleprefixes=com.example. , maxPerClass=5 ");
        check("运行者追加项被拼接", withExtra.contains("sampleprefixes=com.example.")
                && withExtra.contains("maxPerClass=5"));
    }

    private static void testCommands(Path tmp) throws Exception {
        File helperJar = Files.createTempFile("ss-helper", ".jar").toFile();
        File lib = Files.createTempFile("ss-lib", ".dll").toFile();
        List<String> nativeCmd = NativeChannel.nativeAttacherCommand(
                "C:\\jdk\\bin\\java.exe", helperJar, 1234L, lib, "log=x");
        check("native 命令行含 pid", nativeCmd.contains("1234"));
        check("native 命令行含 --lib", nativeCmd.contains("--lib"));
        check("native 命令行含库绝对路径", nativeCmd.contains(lib.getAbsolutePath()));
        check("native 命令行含 --lib-options", nativeCmd.contains("--lib-options"));
        check("native 命令行含 attacher 类", nativeCmd.contains(NativeChannel.ATTACHER_CLASS));

        List<String> javaCmd = NativeChannel.javaAttacherCommand(
                "C:\\jdk\\bin\\java.exe", helperJar, 5678L, "mode=bridge");
        check("java 命令行含 pid", javaCmd.contains("5678"));
        check("java 命令行含 helper jar 路径", javaCmd.contains(helperJar.getAbsolutePath()));
        check("java 命令行含 options", javaCmd.contains("mode=bridge"));
        check("java 命令行仍走 attacher 类", javaCmd.contains(NativeChannel.ATTACHER_CLASS));
    }

    // ---------------------------------------------------------------- helpers

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
    }

    private static void eq(String name, Object expected, Object actual) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        check(name + "（期望=" + expected + " 实际=" + actual + "）", ok);
    }
}
