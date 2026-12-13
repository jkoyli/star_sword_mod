import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Mixin 覆盖自检（纯 JDK，不启动游戏、不引入 ASM）。
 *
 * <p><b>为什么需要它</b>：{@code star_sword_mod_1785589476.mixins.json} 是
 * {@code defaultRequire: 1}，但注入失败会被 {@code StarSwordMixinErrorHandler} 收进 registry；
 * 如果 {@code MixinProbe.EXPECTED} 没有登记这条 handler，运行期自检不会报缺失，测试也不会红——
 * 2026-12-13 的 {@code ScreenKeyMixin#keyPressed}（{@code CallbackInfo} 写错）就是这样溜过去的。
 *
 * <p>本测试做三件事，任何一项不满足都 exit 1：
 * <ol>
 *   <li>解析 {@code mixins.json} 的 {@code mixins[]} / {@code client[]} / {@code server[]}；</li>
 *   <li>扫描 mixin 源码里的 {@code @Inject} / {@code @ModifyVariable} / {@code @Accessor} /
 *       {@code @Redirect} / {@code @Overwrite} handler：每个 mixin 文件必须在 json 里登记，
 *       每个 handler 必须在 {@code MixinProbe.EXPECTED} 里有对应项；</li>
 *   <li>反向检查：EXPECTED 里的每一项都必须能在源码里找到，避免登记过期的 handler。</li>
 * </ol>
 *
 * <p>解析方式是文本/正则扫描（项目约定：不引新依赖），只认本工程统一的
 * {@code starSword$} handler 前缀；注释行（{@code *} / {@code //} / {@code /*}）不参与扫描。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test tools/MixinCoverageTest.java
 * java -cp build/tools-test MixinCoverageTest [repoRoot]
 * </pre>
 */
public final class MixinCoverageTest {

    private static final String MIXIN_PACKAGE = "cn.autoforged.star_sword_mod_1785589476.mixin";
    private static final String MIXIN_PACKAGE_PATH =
            MIXIN_PACKAGE.replace('.', '/');
    private static final String MIXINS_JSON =
            "src/main/resources/star_sword_mod_1785589476.mixins.json";
    private static final String MIXIN_PROBE =
            "src/main/java/cn/autoforged/star_sword_mod_1785589476/mixinmon/MixinProbe.java";
    private static final String MIXIN_SOURCE_DIR =
            "src/main/java/" + MIXIN_PACKAGE_PATH;

    private static final Pattern ANNOTATION = Pattern.compile(
            "@(Inject|ModifyVariable|Accessor|Redirect|Overwrite|ModifyArg|ModifyArgs|ModifyConstant)\\s*\\(");
    private static final Pattern HANDLER_DECL = Pattern.compile(
            "(starSword\\$[A-Za-z0-9_$]+)\\s*\\(");
    private static final Pattern MIXIN_TARGET = Pattern.compile(
            "@Mixin\\s*\\(\\s*(?:value\\s*=\\s*)?([A-Za-z0-9_$.]+)\\.class");
    private static final Pattern EXPECTED_ENTRY = Pattern.compile(
            "e\\(\\s*\"([^\"]+)\"\\s*,\\s*\"([^\"]+)\"\\s*\\)");

    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    private MixinCoverageTest() {
    }

    public static void main(String[] args) throws Exception {
        Path root = args.length > 0 ? Paths.get(args[0]) : Paths.get(".");
        root = root.toAbsolutePath().normalize();
        System.out.println("MixinCoverageTest root=" + root);

        Path mixinsJson = root.resolve(MIXINS_JSON);
        Path probe = root.resolve(MIXIN_PROBE);
        Path sourceDir = root.resolve(MIXIN_SOURCE_DIR);
        require(Files.isRegularFile(mixinsJson), "mixins.json 存在: " + mixinsJson);
        require(Files.isRegularFile(probe), "MixinProbe.java 存在: " + probe);
        require(Files.isDirectory(sourceDir), "mixin 源码目录存在: " + sourceDir);
        if (!failures.isEmpty()) {
            finish();
            return;
        }

        Set<String> declared = parseMixinList(mixinsJson);
        require(!declared.isEmpty(), "mixins.json 至少声明一个 mixin（解析到 " + declared.size() + "）");

        Map<String, MixinSource> sources = scanSources(sourceDir);
        require(!sources.isEmpty(), "mixin 源码目录里至少有一个 .java（扫描到 " + sources.size() + "）");

        Set<String> expected = parseExpected(probe);
        require(!expected.isEmpty(), "MixinProbe.EXPECTED 至少有一条（解析到 " + expected.size() + "）");

        // ---- 1. json 声明的每个 mixin 都有源码，并被 EXPECTED 覆盖 ----
        for (String mixin : declared) {
            MixinSource source = sources.get(mixin);
            require(source != null, "mixins.json 声明的 " + mixin + " 有对应源码文件");
            if (source == null) {
                continue;
            }
            require(!source.handlers.isEmpty(),
                    mixin + " 至少扫描到一个注入 handler（@Inject/@ModifyVariable/@Accessor/...）");
            for (Handler handler : source.handlers) {
                String key = source.targetSimple + "#" + handler.name;
                require(expected.contains(key),
                        "EXPECTED 覆盖 " + mixin + " -> " + key + "（" + handler.annotation + "）");
            }
        }

        // ---- 2. 所有带注入 handler 的源码文件都必须在 json 里登记 ----
        for (Map.Entry<String, MixinSource> entry : sources.entrySet()) {
            MixinSource source = entry.getValue();
            if (source.handlers.isEmpty()) {
                continue;
            }
            require(declared.contains(entry.getKey()),
                    "带注入 handler 的 " + entry.getKey() + " 必须在 mixins.json 里登记");
        }

        // ---- 3. 反向：EXPECTED 每一条都必须能落到一个真实 handler 上 ----
        Set<String> actual = new LinkedHashSet<>();
        for (MixinSource source : sources.values()) {
            for (Handler handler : source.handlers) {
                actual.add(source.targetSimple + "#" + handler.name);
            }
        }
        for (String key : expected) {
            require(actual.contains(key), "EXPECTED 条目不是过期项: " + key);
        }

        // ---- 4. 统计并明确报出 @Inject 覆盖 ----
        int injectMixins = 0;
        int injectHandlers = 0;
        for (MixinSource source : sources.values()) {
            boolean hasInject = false;
            for (Handler handler : source.handlers) {
                if ("Inject".equals(handler.annotation)) {
                    hasInject = true;
                    injectHandlers++;
                }
            }
            if (hasInject) {
                injectMixins++;
            }
        }
        check(true, "@Inject mixin 覆盖统计: " + injectMixins + " 个 mixin / "
                + injectHandlers + " 个 @Inject handler（全部已登记）");

        System.out.println("declared=" + declared.size() + " sources=" + sources.size()
                + " expected=" + expected.size() + " actual=" + actual.size());
        finish();
    }

    // ===================== mixins.json =====================

    /** 读取 mixins / client / server 三个数组里的类名（不带包名）。 */
    private static Set<String> parseMixinList(Path json) throws IOException {
        String text = Files.readString(json, StandardCharsets.UTF_8);
        Set<String> out = new LinkedHashSet<>();
        for (String array : new String[]{"mixins", "client", "server"}) {
            Matcher arrayMatcher = Pattern.compile(
                    "\"" + array + "\"\\s*:\\s*\\[(.*?)\\]", Pattern.DOTALL).matcher(text);
            if (!arrayMatcher.find()) {
                continue;
            }
            Matcher nameMatcher = Pattern.compile("\"([^\"]+)\"").matcher(arrayMatcher.group(1));
            while (nameMatcher.find()) {
                out.add(nameMatcher.group(1));
            }
        }
        return out;
    }

    // ===================== 源码扫描 =====================

    private record Handler(String annotation, String name) {
    }

    private static final class MixinSource {
        final String mixin;
        final String targetSimple;
        final List<Handler> handlers = new ArrayList<>();

        MixinSource(String mixin, String targetSimple) {
            this.mixin = mixin;
            this.targetSimple = targetSimple;
        }
    }

    private static Map<String, MixinSource> scanSources(Path sourceDir) throws IOException {
        Map<String, MixinSource> out = new LinkedHashMap<>();
        try (Stream<Path> stream = Files.list(sourceDir)) {
            List<Path> files = stream
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .sorted()
                    .toList();
            for (Path file : files) {
                String name = file.getFileName().toString();
                name = name.substring(0, name.length() - ".java".length());
                MixinSource source = scanSource(name, Files.readString(file, StandardCharsets.UTF_8));
                out.put(name, source);
            }
        }
        return out;
    }

    private static MixinSource scanSource(String mixinName, String text) {
        String target = "?";
        Matcher targetMatcher = MIXIN_TARGET.matcher(text);
        if (targetMatcher.find()) {
            target = simpleName(targetMatcher.group(1));
        }
        MixinSource source = new MixinSource(mixinName, target);

        String pendingAnnotation = null;
        for (String rawLine : text.split("\\R")) {
            String line = rawLine.trim();
            if (line.startsWith("*") || line.startsWith("//") || line.startsWith("/*")) {
                continue;
            }
            Matcher annotationMatcher = ANNOTATION.matcher(line);
            if (annotationMatcher.find()) {
                pendingAnnotation = annotationMatcher.group(1);
            }
            if (pendingAnnotation == null) {
                continue;
            }
            Matcher handlerMatcher = HANDLER_DECL.matcher(line);
            if (handlerMatcher.find()) {
                source.handlers.add(new Handler(pendingAnnotation, handlerMatcher.group(1)));
                pendingAnnotation = null;
            }
        }
        return source;
    }

    // ===================== MixinProbe.EXPECTED =====================

    private static Set<String> parseExpected(Path probe) throws IOException {
        String text = Files.readString(probe, StandardCharsets.UTF_8);
        Set<String> out = new LinkedHashSet<>();
        Matcher matcher = EXPECTED_ENTRY.matcher(text);
        while (matcher.find()) {
            out.add(simpleName(matcher.group(1)) + "#" + matcher.group(2));
        }
        return out;
    }

    // ===================== 断言 =====================

    private static void check(boolean ok, String message) {
        checks++;
        if (ok) {
            System.out.println("[PASS] " + message);
        } else {
            System.out.println("[FAIL] " + message);
            failures.add(message);
        }
    }

    private static void require(boolean ok, String message) {
        check(ok, message);
    }

    private static void finish() {
        if (failures.isEmpty()) {
            System.out.println("MIXIN COVERAGE OK (" + checks + " checks)");
        } else {
            System.out.println("MIXIN COVERAGE FAIL (" + failures.size() + "/" + checks + " checks failed)");
            System.exit(1);
        }
    }

    private static String simpleName(String dotted) {
        int dot = dotted.lastIndexOf('.');
        return dot < 0 ? dotted : dotted.substring(dot + 1);
    }
}
