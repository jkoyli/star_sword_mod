import cn.autoforged.star_sword_mod_1785589476.entry.EarlyEntryProbe;
import cn.autoforged.star_sword_mod_1785589476.entry.PluginJarScanner;
import cn.autoforged.star_sword_mod_1785589476.entry.ServiceSelfExcluder;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

/**
 * 进场层（P1）+ 抢跑者识别（P2）离线回归。
 *
 * <p>不启动游戏、不联网；合成 jar 全部写在临时目录，结束即删。
 * 入口层两个类通过隔离类加载器加载（需要 ModLauncher 的 jar），
 * 其余模块（PluginJarScanner / ServiceSelfExcluder / EarlyEntryProbe）直接引用。
 *
 * <p>运行：
 * <pre>
 * javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-test tools\EntryLayerTest.java
 * java -cp "build\tools-test;build\classes\java\main" EntryLayerTest
 * </pre>
 */
public final class EntryLayerTest {

    private static final String ENTRY_PKG =
            "cn.autoforged.star_sword_mod_1785589476.entry.";
    private static final String PROP_ENTRY = "star_sword.earlyentry";
    private static final String PROP_ORDER = "order.premain";
    private static final String PROP_SEEN = "star_sword.plugins.seen";
    private static final String PROP_GAME_DIR = "star_sword.gamedir";

    private static final Path SOURCE_DIR =
            Paths.get("src", "main", "java", "cn", "autoforged",
                    "star_sword_mod_1785589476", "entry");

    private static int checks;
    private static int failures;

    private static final String SAVED_ENTRY = System.getProperty(PROP_ENTRY);
    private static final String SAVED_ORDER = System.getProperty(PROP_ORDER);
    private static final String SAVED_SEEN = System.getProperty(PROP_SEEN);
    private static final String SAVED_GAME_DIR = System.getProperty(PROP_GAME_DIR);

    private EntryLayerTest() {
    }

    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("ss-entry-layer-test-");
        URLClassLoader isolated = null;
        try {
            isolated = interfaceLoader();
            scannerTests(temp.resolve("scanner"));
            excluderTests();
            interfaceTests(temp.resolve("entry"), isolated);
            sourceTests();
            probeTests();
        } finally {
            if (isolated != null) {
                try {
                    isolated.close();
                } catch (IOException ignored) {
                    // 测试收尾失败不影响结果。
                }
            }
            restoreProperties();
            deleteRecursively(temp);
        }

        System.out.println();
        System.out.println(checks + " checks, " + failures + " failures");
        if (failures > 0) {
            System.exit(1);
        }
    }

    // ==================================================================
    // P2.5 PluginJarScanner
    // ==================================================================

    private static void scannerTests(Path root) throws Exception {
        System.out.println("== PluginJarScanner ==");
        Path gameDir = root.resolve("game");
        Path mods = gameDir.resolve("mods");
        Files.createDirectories(mods);

        writeJar(mods.resolve("a-no-services.jar"), Map.of());
        writeJar(mods.resolve("b-single.jar"), ordered(PluginJarScanner.ITS, "com.example.Single"));
        Map<String, String> multi = new LinkedHashMap<>();
        multi.put(PluginJarScanner.ITS, "com.example.Its");
        multi.put(PluginJarScanner.LPS, "com.example.Lps");
        multi.put(PluginJarScanner.ITDS, "com.example.Itds");
        multi.put("com.example.api.IModLocator", "com.example.Loc");
        multi.put("com.example.UnknownService", "com.example.Unknown");
        writeJar(mods.resolve("c-multi.jar"), multi);
        writeJar(mods.resolve("d-unknown.jar"),
                ordered("com.example.UnknownService", "com.example.Unknown"));
        writeJar(mods.resolve("e-bad-services.jar"),
                ordered(PluginJarScanner.ITS, "not a class"));
        Path badZip = mods.resolve("f-bad.jar");
        Files.write(badZip, new byte[]{0x4D, 0x5A, 0x00, 0x01, 0x02, 0x03});
        Path text = mods.resolve("notes.txt");
        Files.writeString(text, "not a jar", StandardCharsets.UTF_8);
        Files.createDirectories(mods.resolve("folder.jar"));
        writeJar(mods.resolve("g-comments.jar"),
                ordered(PluginJarScanner.ITS,
                        "# leading comment\n\ncom.example.Impl  # trailing comment\n"));

        PluginJarScanner.ScanResult result = PluginJarScanner.scan(gameDir);

        check("entries include every readable jar", result.entries().size() == 5);
        check("bad jars are isolated", result.badJars().size() == 2);
        check("plugins() only plugin jars", result.plugins().size() == 3);
        check("pluginJars() count", result.pluginJars() == 3);
        check("summary format", "plugins jars=3".equals(result.summary()));
        check("published plugins.seen", "3".equals(System.getProperty(PROP_SEEN)));

        PluginJarScanner.Entry noServices = entry(result, "a-no-services.jar");
        check("no-services jar readable", noServices != null);
        check("no-services -> no interface",
                noServices != null && noServices.interfaces().isEmpty());
        check("no-services -> not a plugin",
                noServices != null && !noServices.isPlugin());

        PluginJarScanner.Entry single = entry(result, "b-single.jar");
        check("single-interface jar readable", single != null);
        check("single -> exactly ITS",
                single != null && single.interfaces().equals(List.of(PluginJarScanner.ITS)));
        check("sha12 length is 12",
                single != null && single.sha12() != null && single.sha12().length() == 12);
        check("sha12 is lowercase hex",
                single != null && single.sha12().matches("[0-9a-f]{12}"));
        check("sha12 matches file digest",
                single != null && single.sha12()
                        .equals(PluginJarScanner.sha12(mods.resolve("b-single.jar"))));
        check("sha12(byte[]) is stable",
                PluginJarScanner.sha12(new byte[]{1, 2, 3})
                        .equals(PluginJarScanner.sha12(new byte[]{1, 2, 3})));

        PluginJarScanner.Entry multiEntry = entry(result, "c-multi.jar");
        check("multi-interface jar readable", multiEntry != null);
        check("multi -> 4 plugin interfaces",
                multiEntry != null && multiEntry.interfaces().size() == 4);
        check("multi -> ITS found", contains(multiEntry, PluginJarScanner.ITS));
        check("multi -> LPS found", contains(multiEntry, PluginJarScanner.LPS));
        check("multi -> ITDS found", contains(multiEntry, PluginJarScanner.ITDS));
        check("multi -> IModLocator suffix found",
                multiEntry != null && multiEntry.interfaces().stream()
                        .anyMatch(name -> name.endsWith(".IModLocator")));
        check("multi -> unknown interface ignored",
                multiEntry != null && !contains(multiEntry, "com.example.UnknownService"));
        check("multi -> interfaces sorted",
                multiEntry != null && isSorted(multiEntry.interfaces()));

        PluginJarScanner.Entry unknown = entry(result, "d-unknown.jar");
        check("unknown-service jar counted but not plugin",
                unknown != null && !unknown.isPlugin());

        PluginJarScanner.Entry comments = entry(result, "g-comments.jar");
        check("comments/blank lines in services accepted",
                comments != null && comments.interfaces().equals(List.of(PluginJarScanner.ITS)));

        List<String> names = new ArrayList<>();
        for (PluginJarScanner.Entry item : result.entries()) {
            names.add(item.name());
        }
        check("entries sorted by jar name",
                names.equals(List.of("a-no-services.jar", "b-single.jar", "c-multi.jar",
                        "d-unknown.jar", "g-comments.jar")));

        Set<String> badNames = new LinkedHashSet<>();
        boolean badReasonsPresent = true;
        for (PluginJarScanner.BadJar bad : result.badJars()) {
            badNames.add(bad.name());
            badReasonsPresent &= bad.reason() != null && !bad.reason().isBlank();
        }
        check("bad-services jar classified bad", badNames.contains("e-bad-services.jar"));
        check("non-zip .jar classified bad", badNames.contains("f-bad.jar"));
        check("bad jar reasons present", badReasonsPresent);
        check("non-.jar file ignored", !names.contains("notes.txt"));
        check("directory named *.jar ignored", !names.contains("folder.jar"));

        check("scanMods works directly",
                PluginJarScanner.scanMods(mods).pluginJars() == 3);

        PluginJarScanner.ScanResult missing =
                PluginJarScanner.scanMods(gameDir.resolve("does-not-exist"));
        check("missing mods dir -> no entries", missing.entries().isEmpty());
        check("missing mods dir -> no bad jars", missing.badJars().isEmpty());
        check("missing mods dir -> summary zero",
                "plugins jars=0".equals(missing.summary()));
        check("missing mods dir -> published zero", "0".equals(System.getProperty(PROP_SEEN)));

        check("scan(null) safe", PluginJarScanner.scan(null).pluginJars() == 0);
        check("isPluginInterface ITS", PluginJarScanner.isPluginInterface(PluginJarScanner.ITS));
        check("isPluginInterface LPS", PluginJarScanner.isPluginInterface(PluginJarScanner.LPS));
        check("isPluginInterface ITDS", PluginJarScanner.isPluginInterface(PluginJarScanner.ITDS));
        check("isPluginInterface IModLocator",
                PluginJarScanner.isPluginInterface("some.other.api.IModLocator"));
        check("isPluginInterface rejects unknown",
                !PluginJarScanner.isPluginInterface("com.example.UnknownService"));
    }

    // ==================================================================
    // P1.3 ServiceSelfExcluder
    // ==================================================================

    private static void excluderTests() {
        System.out.println("== ServiceSelfExcluder ==");
        ServiceSelfExcluder.resetForTest();
        List<String> logs = new ArrayList<>();
        ServiceSelfExcluder.setLogSink(logs::add);
        long[] now = {1_000_000L};
        ServiceSelfExcluder.setClockForTest(() -> now[0]);

        ServiceSelfExcluder.ProviderRef own = new ServiceSelfExcluder.ProviderRef(
                "svc.A", ENTRY_PKG + "EarlyEntryService", "star_sword.jar");
        ServiceSelfExcluder.ProviderRef foreign = new ServiceSelfExcluder.ProviderRef(
                "svc.A", "com.other.Thing", "other.jar");
        ServiceSelfExcluder.ProviderRef ownNested = new ServiceSelfExcluder.ProviderRef(
                "svc.A", "cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense$Guard");
        ServiceSelfExcluder.ProviderRef ownMod = new ServiceSelfExcluder.ProviderRef(
                "svc.A", "star_sword_mod_1785589476.dispatch.DispatchPolicy");

        List<ServiceSelfExcluder.ProviderRef> filtered = ServiceSelfExcluder.stripOwn(
                List.of(own, foreign, ownNested, ownMod));
        check("own provider stripped", filtered.size() == 1);
        check("foreign provider preserved", filtered.contains(foreign));
        check("foreign ref identity preserved", filtered.get(0) == foreign);
        check("own nested class stripped", !filtered.contains(ownNested));
        check("modid-prefixed class stripped", !filtered.contains(ownMod));
        check("strip count", ServiceSelfExcluder.strippedCount() == 3);

        check("isOwnClass package", ServiceSelfExcluder.isOwnClass(
                ENTRY_PKG + "EarlyDiscoveryHook"));
        check("isOwnClass root package",
                ServiceSelfExcluder.isOwnClass("cn.autoforged.star_sword_mod_1785589476"));
        check("isOwnClass resource path", ServiceSelfExcluder.isOwnClass(
                "cn/autoforged/star_sword_mod_1785589476/entry/EarlyEntryService"));
        check("isOwnClass modid prefix",
                ServiceSelfExcluder.isOwnClass("star_sword_mod_1785589476.Foo"));
        check("isOwnClass rejects foreign",
                !ServiceSelfExcluder.isOwnClass("com.other.Thing"));
        check("isOwnClass rejects null", !ServiceSelfExcluder.isOwnClass(null));
        check("isOwnClass rejects empty", !ServiceSelfExcluder.isOwnClass(""));

        check("readd-own default is false", !ServiceSelfExcluder.readdOwnDefault());
        check("readd-own property defaults off", !ServiceSelfExcluder.readdOwnEnabled());

        check("one seat.stripped line for first strip", stripLines(logs) == 1);
        ServiceSelfExcluder.stripOwn(List.of(own, foreign));
        check("seat.stripped rate-limited within 60s", stripLines(logs) == 1);
        check("rate-limited strip still counts", ServiceSelfExcluder.strippedCount() == 4);

        now[0] += ServiceSelfExcluder.STRIP_LOG_WINDOW_MS;
        ServiceSelfExcluder.stripOwn(List.of(own, foreign));
        check("seat.stripped logged after 60s", stripLines(logs) == 2);

        ServiceSelfExcluder.ProviderRef otherService =
                new ServiceSelfExcluder.ProviderRef("svc.B", ENTRY_PKG + "EarlyDiscoveryHook");
        ServiceSelfExcluder.stripOwn(List.of(otherService, foreign));
        check("different service has its own window", stripLines(logs) == 3);

        check("null list safe", ServiceSelfExcluder.stripOwn(null).isEmpty());
        check("empty list safe", ServiceSelfExcluder.stripOwn(List.of()).isEmpty());
        List<ServiceSelfExcluder.ProviderRef> withNull = Arrays.asList(null, foreign);
        check("null element tolerated", ServiceSelfExcluder.stripOwn(withNull).size() == 1);
        check("filterOwn alias works",
                ServiceSelfExcluder.filterOwn(List.of(own, foreign)).size() == 1);
        check("excludeOwn alias works",
                ServiceSelfExcluder.excludeOwn(List.of(own, foreign)).size() == 1);

        ServiceSelfExcluder.ProviderRef firstForeign = new ServiceSelfExcluder.ProviderRef(
                "svc.C", "com.other.First");
        ServiceSelfExcluder.ProviderRef secondForeign = new ServiceSelfExcluder.ProviderRef(
                "svc.C", "com.other.Second");
        List<ServiceSelfExcluder.ProviderRef> ordered = ServiceSelfExcluder.stripOwn(
                List.of(firstForeign, own, secondForeign));
        check("foreign order preserved", ordered.equals(List.of(firstForeign, secondForeign)));
    }

    // ==================================================================
    // P1.1 / P1.2 / P1.4 接口层 + 探针
    // ==================================================================

    private static void interfaceTests(Path root, URLClassLoader loader) throws Exception {
        System.out.println("== Entry services ==");
        Path marker = root.resolve("logs").resolve("star_sword_early.marker");
        Files.createDirectories(root);
        System.setProperty(PROP_GAME_DIR, root.toString());

        if (loader == null) {
            System.out.println("[SKIP] modlauncher jar not found; "
                    + "interface checks skipped (source checks still run)");
            return;
        }

        Class<?> itdsType = Class.forName(ENTRY_PKG + "EarlyDiscoveryHook", true, loader);
        Object itds = itdsType.getConstructor().newInstance();
        check("ITDS class loadable", itdsType != null);
        check("ITDS candidates empty", candidates(itds, itdsType, root).isEmpty());

        // off：不写 marker、不覆盖属性。
        System.clearProperty(PROP_ENTRY);
        System.clearProperty(PROP_ORDER);
        Files.deleteIfExists(marker);
        System.setProperty(PROP_ENTRY, "off");
        earlyInitialization(itds, itdsType, root.toString());
        check("ITDS off -> no marker", !Files.exists(marker));
        check("ITDS off -> property stays off", "off".equals(System.getProperty(PROP_ENTRY)));
        check("ITDS off -> no order.premain", System.getProperty(PROP_ORDER) == null);

        // on：marker + 属性。
        System.clearProperty(PROP_ENTRY);
        System.clearProperty(PROP_ORDER);
        Files.deleteIfExists(marker);
        earlyInitialization(itds, itdsType, root.toString());
        check("ITDS on -> marker written", Files.exists(marker));
        String markerText = Files.exists(marker)
                ? Files.readString(marker, StandardCharsets.UTF_8) : "";
        check("marker has at=", markerText.contains("at="));
        check("marker has pid=", markerText.contains("pid="));
        check("marker has entry=itds", markerText.contains("entry=itds"));
        check("ITDS sets star_sword.earlyentry=itds",
                "itds".equals(System.getProperty(PROP_ENTRY)));
        check("ITDS sets order.premain=first",
                "first".equals(System.getProperty(PROP_ORDER)));

        // clinit 早进场：provider 实例化时（initialize 之前）就写 marker（pig2mod 可能在 onLoad/initialize 前摘席位）。
        System.clearProperty(PROP_ENTRY);
        System.clearProperty(PROP_ORDER);
        Files.deleteIfExists(marker);
        Class<?> itsType = Class.forName(ENTRY_PKG + "EarlyEntryService", true, loader);
        check("ITS clinit writes marker before initialize", Files.exists(marker));
        String clinitMarker = Files.exists(marker)
                ? Files.readString(marker, StandardCharsets.UTF_8) : "";
        check("ITS clinit marker entry=its", clinitMarker.contains("entry=its"));
        Object its = itsType.getConstructor().newInstance();
        check("ITS class loadable", itsType != null);
        check("ITS name", "star_sword_earlyentry".equals(noArg(its, "name")));
        Object transformers = itsType.getMethod("transformers").invoke(its);
        check("ITS transformers empty", transformers instanceof List<?> list && list.isEmpty());
        check("ITS onLoad no-throw", onLoad(its, itsType));

        // off：no-op。
        Files.deleteIfExists(marker);
        System.setProperty(PROP_ENTRY, "off");
        initialize(its, itsType);
        check("ITS off -> no marker", !Files.exists(marker));

        // on：marker entry=its。
        System.clearProperty(PROP_ENTRY);
        System.clearProperty(PROP_ORDER);
        Files.deleteIfExists(marker);
        initialize(its, itsType);
        check("ITS on -> marker written", Files.exists(marker));
        String itsMarker = Files.exists(marker)
                ? Files.readString(marker, StandardCharsets.UTF_8) : "";
        check("ITS marker entry=its", itsMarker.contains("entry=its"));
        check("ITS sets star_sword.earlyentry=its",
                "its".equals(System.getProperty(PROP_ENTRY)));
        check("ITS sets order.premain=first",
                "first".equals(System.getProperty(PROP_ORDER)));
    }

    private static void sourceTests() throws Exception {
        System.out.println("== Source invariants ==");
        String itds = Files.readString(SOURCE_DIR.resolve("EarlyDiscoveryHook.java"),
                StandardCharsets.UTF_8);
        String its = Files.readString(SOURCE_DIR.resolve("EarlyEntryService.java"),
                StandardCharsets.UTF_8);
        check("EarlyDiscoveryHook has no net.minecraft import", !hasMcImport(itds));
        check("EarlyDiscoveryHook has no net.minecraftforge import", !hasForgeImport(itds));
        check("EarlyEntryService has no net.minecraft import", !hasMcImport(its));
        check("EarlyEntryService has no net.minecraftforge import", !hasForgeImport(its));
        check("EarlyDiscoveryHook implements ITDS",
                itds.contains("implements ITransformerDiscoveryService"));
        check("EarlyEntryService implements ITS",
                its.contains("implements ITransformationService"));
    }

    private static void probeTests() {
        System.out.println("== EarlyEntryProbe ==");
        System.clearProperty(PROP_ENTRY);
        System.clearProperty(PROP_ORDER);
        System.clearProperty(PROP_SEEN);
        check("probe default entry", "off".equals(EarlyEntryProbe.entry()));
        check("probe default order", "later".equals(EarlyEntryProbe.orderPremain()));
        check("probe default pluginsSeen", EarlyEntryProbe.pluginsSeen() == 0);

        System.setProperty(PROP_ENTRY, "itds");
        System.setProperty(PROP_ORDER, "first");
        System.setProperty(PROP_SEEN, "7");
        check("probe reads entry", "itds".equals(EarlyEntryProbe.entry()));
        check("probe reads order", "first".equals(EarlyEntryProbe.orderPremain()));
        check("probe reads pluginsSeen", EarlyEntryProbe.pluginsSeen() == 7);
        String line = EarlyEntryProbe.statusLine();
        check("probe statusLine has entry", line.contains("entry=itds"));
        check("probe statusLine has order", line.contains("order.premain=first"));
        check("probe statusLine has pluginsSeen", line.contains("pluginsSeen=7"));
        check("probe marker path points at marker file",
                EarlyEntryProbe.markerPath().endsWith("star_sword_early.marker"));
    }

    // ==================================================================
    // 反射 / 加载辅助
    // ==================================================================

    /** 隔离加载器：父加载器用 platform，避免系统 classpath 缺 ModLauncher 时抢先链接失败。 */
    private static URLClassLoader interfaceLoader() {
        Path modlauncher = findModlauncherJar();
        if (modlauncher == null) {
            return null;
        }
        List<URL> urls = new ArrayList<>();
        try {
            // 私有编译输出优先（多人并行构建时 build/classes 可能被 clean 掉）。
            Path privateClasses = Paths.get("build", "tools-test", "entry-classes")
                    .toAbsolutePath();
            if (Files.isDirectory(privateClasses)) {
                urls.add(privateClasses.toUri().toURL());
            }
            Path classes = Paths.get("build", "classes", "java", "main").toAbsolutePath();
            urls.add(classes.toUri().toURL());
            urls.add(modlauncher.toUri().toURL());
            Path jopt = findJoptJar();
            if (jopt != null) {
                urls.add(jopt.toUri().toURL());
            }
            return new URLClassLoader(urls.toArray(new URL[0]),
                    ClassLoader.getPlatformClassLoader());
        } catch (IOException e) {
            System.out.println("[WARN] cannot build interface loader: " + e);
            return null;
        }
    }

    private static Path findModlauncherJar() {
        String explicit = System.getProperty("star_sword.test.modlauncher");
        if (explicit != null && !explicit.isBlank() && Files.isRegularFile(Paths.get(explicit))) {
            return Paths.get(explicit);
        }
        Path local = Paths.get("gradle", "local-maven", "cpw", "mods", "modlauncher");
        Path hit = findJarUnder(local, "modlauncher");
        if (hit != null) {
            return hit;
        }
        String home = System.getProperty("user.home", "");
        if (!home.isBlank()) {
            Path root = Paths.get(home, ".gradle", "caches", "neoformruntime", "artifacts",
                    "cpw", "mods", "modlauncher");
            hit = findJarUnder(root, "modlauncher");
            if (hit != null) {
                return hit;
            }
            Path modules = Paths.get(home, ".gradle", "caches", "modules-2", "files-2.1",
                    "cpw.mods", "modlauncher");
            hit = findJarUnder(modules, "modlauncher");
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    private static Path findJoptJar() {
        String home = System.getProperty("user.home", "");
        if (home.isBlank()) {
            return null;
        }
        return findJarUnder(Paths.get(home, ".gradle", "caches", "modules-2", "files-2.1",
                "net.sf.jopt-simple", "jopt-simple"), "jopt-simple");
    }

    private static Path findJarUnder(Path root, String prefix) {
        if (root == null || !Files.isDirectory(root)) {
            return null;
        }
        try (Stream<Path> stream = Files.walk(root, 6)) {
            return stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().startsWith(prefix))
                    .filter(path -> path.getFileName().toString().endsWith(".jar"))
                    .max(Comparator.comparing(path -> path.getFileName().toString()))
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private static List<?> candidates(Object instance, Class<?> type, Path gameDir)
            throws Exception {
        Method method = type.getMethod("candidates", Path.class);
        Object value = method.invoke(instance, gameDir);
        return value instanceof List<?> list ? list : List.of();
    }

    private static void earlyInitialization(Object instance, Class<?> type, String gameDir)
            throws Exception {
        Method method = type.getMethod("earlyInitialization", String.class, String[].class);
        method.invoke(instance, gameDir, new String[0]);
    }

    private static Object noArg(Object instance, String name) throws Exception {
        return instance.getClass().getMethod(name).invoke(instance);
    }

    private static boolean onLoad(Object instance, Class<?> type) {
        try {
            for (Method method : type.getMethods()) {
                if ("onLoad".equals(method.getName()) && method.getParameterCount() == 2) {
                    method.invoke(instance, null, Set.of());
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void initialize(Object instance, Class<?> type) throws Exception {
        for (Method method : type.getMethods()) {
            if ("initialize".equals(method.getName()) && method.getParameterCount() == 1) {
                method.invoke(instance, new Object[]{null});
                return;
            }
        }
        throw new IllegalStateException("initialize(IEnvironment) not found");
    }

    // ==================================================================
    // 合成 jar / 断言 / 文件辅助
    // ==================================================================

    private static Path writeJar(Path jar, Map<String, String> services) throws IOException {
        Files.createDirectories(jar.getParent());
        try (OutputStream raw = Files.newOutputStream(jar);
             JarOutputStream out = new JarOutputStream(raw)) {
            for (Map.Entry<String, String> item : services.entrySet()) {
                ZipEntry entry = new ZipEntry("META-INF/services/" + item.getKey());
                out.putNextEntry(entry);
                out.write(item.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return jar;
    }

    private static Map<String, String> ordered(String key, String value) {
        Map<String, String> map = new LinkedHashMap<>();
        map.put(key, value);
        return map;
    }

    private static PluginJarScanner.Entry entry(PluginJarScanner.ScanResult result, String name) {
        for (PluginJarScanner.Entry item : result.entries()) {
            if (item.name().equals(name)) {
                return item;
            }
        }
        return null;
    }

    private static boolean contains(PluginJarScanner.Entry entry, String value) {
        return entry != null && entry.interfaces().contains(value);
    }

    private static boolean isSorted(List<String> values) {
        List<String> copy = new ArrayList<>(values);
        copy.sort(Comparator.naturalOrder());
        return copy.equals(values);
    }

    private static long stripLines(List<String> logs) {
        return logs.stream().filter(line -> line.contains("seat.stripped")).count();
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("[PASS] " + name);
        } else {
            failures++;
            System.out.println("[FAIL] " + name);
        }
    }

    private static void restoreProperties() {
        restore(PROP_ENTRY, SAVED_ENTRY);
        restore(PROP_ORDER, SAVED_ORDER);
        restore(PROP_SEEN, SAVED_SEEN);
        restore(PROP_GAME_DIR, SAVED_GAME_DIR);
    }

    private static void restore(String key, String value) {
        try {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        } catch (Throwable ignored) {
            // 测试收尾尽力而为。
        }
    }

    private static boolean hasMcImport(String source) {
        return hasImport(source, "net.minecraft");
    }

    private static boolean hasForgeImport(String source) {
        return hasImport(source, "net.minecraftforge");
    }

    private static boolean hasImport(String source, String needle) {
        for (String line : source.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("import ") && trimmed.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时目录清理失败不影响断言。
                }
            });
        } catch (IOException ignored) {
            // 同上。
        }
    }
}
