package cn.autoforged.star_sword_mod_1785589476.policy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * {@code policy.json} / {@code policy.state.tsv} 的唯一磁盘入口（纯 JDK）。
 *
 * <p>默认路径（相对游戏目录）：
 * <ul>
 *   <li>{@code config/star_sword/policy.json}</li>
 *   <li>{@code config/star_sword/policy.state.tsv}</li>
 *   <li>{@code logs/star_sword_policy.log}</li>
 * </ul>
 * 可用系统属性 {@code -Dstar_sword.policy.dir=<dir>} 覆盖配置目录，
 * {@code -Dstar_sword.policy.log=<file>} 覆盖日志文件（测试/编辑器用）。
 *
 * <p><b>加载绝不抛异常</b>：坏文件一律回落 {@link PolicyDocument#defaults()} + coexist，
 * 并在 {@link LoadResult} 里留下 {@code invalid=true} 与错误原因。
 * <b>保存先校验再落盘</b>：先 {@code normalized().validate()}，任何错误直接抛
 * {@link PolicyStoreException}，随后才创建临时文件，因此坏输入不会产生半写文件或临时残留。
 *
 * <p>本类不引用 Minecraft / Forge。
 */
public final class PolicyStore {

    public static final String DIR_PROPERTY = "star_sword.policy.dir";
    public static final String LOG_PROPERTY = "star_sword.policy.log";
    /** 模组所在目录（mods）覆盖属性；与 ModsScanner / SelfExempt 复用同一个名字。 */
    public static final String MODS_DIR_PROPERTY = "star_sword.mods.dir";
    public static final String DEFAULT_DIR = "config/star_sword";
    public static final String POLICY_FILE = "policy.json";
    public static final String STATE_FILE = "policy.state.tsv";
    public static final String DEFAULT_LOG = "logs/star_sword_policy.log";

    /** 保存/写状态失败（校验错误或 IO 错误）。 */
    public static final class PolicyStoreException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /** 实际尝试写入的目标文件（可空）；供界面提示“写到哪里失败”。 */
        private final String targetPath;

        public PolicyStoreException(String message) {
            this(message, null, null);
        }

        public PolicyStoreException(String message, Throwable cause) {
            this(message, cause, null);
        }

        public PolicyStoreException(String message, Throwable cause, Path targetPath) {
            super(message, cause);
            this.targetPath = targetPath == null ? null : targetPath.toString();
        }

        public String targetPath() {
            return targetPath;
        }
    }

    /**
     * 一次加载中“声明值 → 实际有效值”的差异。
     *
     * <p>用于日志/状态展示，不改变 {@link PolicyResolver} 的判定：
     * {@code id=policy.mode} 表示总档位，其余为开关 id。{@code reason} 是稳定短码
     * （如 {@code bad-value}、{@code coexist-no-active-clear}、{@code no-targets}）。
     */
    public record FieldDiff(String id, String declared, String effective, String reason) {
        public FieldDiff {
            id = id == null ? "" : id;
            declared = declared == null ? "" : declared;
            effective = effective == null ? "" : effective;
            reason = reason == null ? "" : reason;
        }
    }

    /**
     * 一次加载的结果。
     *
     * <p>{@code invalid=true} 表示磁盘内容不可用（IOException / JSON 错 / 字段非法），
     * 此时 {@link #document()} 是 {@link PolicyDocument#defaults()}，{@link #resolved()}
     * 是默认文档的解析结果；调用方不得把它当成“用户配置为空”。
     *
     * <p>来源字段用于运行时日志与 {@code policy.state.tsv}：
     * {@code sourcePath} 是实际读取路径（绝对、规范化），{@code sourceExists} 表示
     * 该路径当时是否存在，{@code sourceMtimeMillis} 为文件 mtime（不存在为 0）。
     * 四参构造器保留给旧的合成结果/测试，新增字段为空值。
     */
    public record LoadResult(PolicyDocument document, PolicyResolver.Result resolved,
                             boolean invalid, String error,
                             Path sourcePath, boolean sourceExists, long sourceMtimeMillis,
                             Path misplacedPath, List<FieldDiff> diffs) {

        public LoadResult {
            diffs = diffs == null ? List.of() : List.copyOf(diffs);
        }

        /** 兼容旧调用方：不携带来源信息。 */
        public LoadResult(PolicyDocument document, PolicyResolver.Result resolved,
                          boolean invalid, String error) {
            this(document, resolved, invalid, error, null, false, 0L, null, List.of());
        }

        public boolean forcedCoexist() {
            return resolved != null && resolved.forcedCoexist;
        }

        public boolean missing() {
            return !invalid && "missing".equals(error);
        }
    }

    private final Path configDir;
    private final Path policyFile;

    public PolicyStore() {
        this(defaultConfigDir(), defaultPolicyFile());
    }

    public PolicyStore(Path configDir) {
        this(configDir, null);
    }

    /**
     * @param configDir  状态/信任等文件所在目录（默认 gameDir/config/star_sword）
     * @param policyFile 策略 JSON 的完整路径；null = configDir/policy.json
     */
    public PolicyStore(Path configDir, Path policyFile) {
        this.configDir = (configDir == null ? defaultConfigDir() : configDir).toAbsolutePath();
        this.policyFile = (policyFile == null
                ? this.configDir.resolve(POLICY_FILE)
                : policyFile).toAbsolutePath().normalize();
    }

    public static Path defaultConfigDir() {
        String override = System.getProperty(DIR_PROPERTY);
        if (override != null && !override.isBlank()) {
            return Paths.get(override.trim());
        }
        return resolveGameDir().resolve(DEFAULT_DIR);
    }

    /**
     * 默认策略 JSON：优先模组目录下的 {@code <mods>/config/star_sword/policy.json}
     * （存在时；模组与策略编辑器都从这里读/写），否则保留旧的
     * {@code <gameDir>/config/star_sword/policy.json}。
     *
     * <p>{@code -Dstar_sword.policy.dir} 是显式覆盖：此时仍以该目录下的 policy.json 为准。
     */
    public static Path defaultPolicyFile() {
        String override = System.getProperty(DIR_PROPERTY);
        if (override != null && !override.isBlank()) {
            return defaultConfigDir().resolve(POLICY_FILE);
        }
        Path modsPolicy = modsPolicyFile(resolveGameDir());
        if (Files.isRegularFile(modsPolicy)) {
            return modsPolicy;
        }
        return defaultConfigDir().resolve(POLICY_FILE);
    }

    /** 模组目录（mods）；可用 {@code -Dstar_sword.mods.dir} 覆盖，默认 {@code <gameDir>/mods}。 */
    public static Path modsDir(Path gameDir) {
        String override = System.getProperty(MODS_DIR_PROPERTY);
        if (override != null && !override.isBlank()) {
            return Paths.get(override.trim()).toAbsolutePath().normalize();
        }
        Path game = (gameDir == null ? resolveGameDir() : gameDir).toAbsolutePath().normalize();
        return game.resolve("mods").normalize();
    }

    /** 当前运行环境的模组目录。 */
    public static Path modsDir() {
        return modsDir(resolveGameDir());
    }

    /** 任意“mods 目录”下的约定策略文件：{@code <mods>/config/star_sword/policy.json}。 */
    public static Path policyFileInModsDir(Path modsDir) {
        return modsDir.toAbsolutePath().normalize().resolve(DEFAULT_DIR).resolve(POLICY_FILE);
    }

    /** {@code <gameDir>/mods/config/star_sword/policy.json}。 */
    public static Path modsPolicyFile(Path gameDir) {
        return policyFileInModsDir(modsDir(gameDir));
    }

    /**
     * 实际游戏目录解析：{@code -Dstar_sword.policy.dir} 由调用方优先处理；
     * 这里按 {@code sun.java.command} 的 {@code --gameDir}（Forge/ModLauncher 启动参数）、
     * {@code -Dforge.gameDir}、{@code user.dir} 顺序回退，避免 HMCL 版本隔离/启动器工作目录
     * 与游戏目录不一致时把 state 写到别处。
     */
    public static Path resolveGameDir() {
        try {
            String fromCommand = gameDirFromCommand(System.getProperty("sun.java.command", ""));
            if (fromCommand != null && !fromCommand.isBlank()) {
                return Paths.get(fromCommand.trim()).toAbsolutePath().normalize();
            }
        } catch (RuntimeException ignored) {
            // 继续回退。
        }
        String forge = System.getProperty("forge.gameDir");
        if (forge != null && !forge.isBlank()) {
            try {
                return Paths.get(forge.trim()).toAbsolutePath().normalize();
            } catch (RuntimeException ignored) {
                // 回退 user.dir。
            }
        }
        return Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    }

    /** 游戏目录解析来源（诊断日志）。 */
    public static String gameDirSource() {
        if (System.getProperty(DIR_PROPERTY) != null
                && !System.getProperty(DIR_PROPERTY).isBlank()) {
            return "property:" + DIR_PROPERTY;
        }
        try {
            String fromCommand = gameDirFromCommand(System.getProperty("sun.java.command", ""));
            if (fromCommand != null && !fromCommand.isBlank()) {
                return "sun.java.command:--gameDir";
            }
        } catch (RuntimeException ignored) {
            // ignore
        }
        String forge = System.getProperty("forge.gameDir");
        if (forge != null && !forge.isBlank()) {
            return "property:forge.gameDir";
        }
        return "user.dir";
    }

    /** 从 {@code sun.java.command} 提取 {@code --gameDir}（支持引号路径）。 */
    public static String gameDirFromCommand(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (quoted) {
                if (c == quote) {
                    quoted = false;
                } else {
                    current.append(c);
                }
            } else if (c == '"' || c == '\'') {
                quoted = true;
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        for (int i = 0; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if ("--gameDir".equals(token) || "--gamedir".equalsIgnoreCase(token)) {
                return i + 1 < tokens.size() ? tokens.get(i + 1) : null;
            }
            if (token.regionMatches(true, 0, "--gameDir=", 0, "--gameDir=".length())) {
                return token.substring("--gameDir=".length());
            }
        }
        return null;
    }

    /** 默认日志路径；{@code -Dstar_sword.policy.log} 优先。 */
    public static Path defaultLogFile() {
        String override = System.getProperty(LOG_PROPERTY);
        if (override != null && !override.isBlank()) {
            return Paths.get(override.trim());
        }
        return Paths.get(DEFAULT_LOG);
    }

    public Path configDir() {
        return configDir;
    }

    public Path policyFile() {
        return policyFile;
    }

    public Path stateFile() {
        return configDir.resolve(STATE_FILE);
    }

    public Path logFile() {
        return defaultLogFile();
    }

    /**
     * 读取策略文件。任何失败都回落默认文档，绝不抛。
     *
     * <p>{@code purge} 但缺 targets 属于“可降级”状态：这里放行给
     * {@link PolicyResolver} 记录 {@code policy.forced coexist}，而不是整份文件作废。
     * 其余未知 mode / 未知开关 / 非法档位 / 非法 SHA-256 一律视为坏文件。
     */
    public LoadResult load() {
        Path file = policyFile().toAbsolutePath().normalize();
        boolean exists = Files.isRegularFile(file);
        long mtime = exists ? mtimeMillis(file) : 0L;
        Path misplaced = misplacedPolicyFile();
        if (!exists) {
            return fallbackRead("missing", false, file, false, mtime, misplaced, List.of());
        }
        PolicyDocument parsed = null;
        List<FieldDiff> migrationDiffs = new ArrayList<>();
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            // 注意：normalized() 会丢弃未知 override id，因此字段校验必须先看原始键。
            parsed = PolicyDocument.fromJson(text);
            migrateLegacyValues(parsed, migrationDiffs);
            List<String> unknown = unknownOverrideIds(parsed);
            if (!unknown.isEmpty()) {
                return invalidResult(parsed, "invalid: unknown switch: "
                        + String.join(", ", unknown), file, true, mtime, misplaced);
            }
            PolicyDocument document = parsed.normalized();
            List<String> errors = loadBlockingErrors(document.validate());
            if (!errors.isEmpty()) {
                return invalidResult(document, "invalid: " + String.join("; ", errors),
                        file, true, mtime, misplaced);
            }
            PolicyResolver.Result resolved = PolicyResolver.resolve(document);
            List<FieldDiff> diffs = new ArrayList<>(resolverDiffs(resolved));
            diffs.addAll(migrationDiffs);
            return new LoadResult(document, resolved, false, "", file, true, mtime, misplaced,
                    diffs);
        } catch (IOException | RuntimeException error) {
            String message = "invalid: " + describe(error);
            // JSON 本身解析失败时没有可靠声明值可比较；字段校验失败时 parsed 可用。
            List<FieldDiff> diffs = parsed == null ? List.of()
                    : invalidDiffs(parsed, PolicyResolver.resolve(PolicyDocument.defaults()));
            return fallbackRead(message, true, file, true, mtime, misplaced, diffs);
        }
    }

    /**
     * 旧值兼容：{@code exitblock=scan} 已删除，按 {@code log} 处理并记一条差异，
     * 不把整份旧配置判成 invalid。只迁移不会让配置更激进的值。
     */
    private static void migrateLegacyValues(PolicyDocument document, List<FieldDiff> diffs) {
        if (document == null || document.override == null || diffs == null) {
            return;
        }
        String raw = document.override.get("exitblock");
        if (raw != null && "scan".equalsIgnoreCase(raw.trim())) {
            document.override.put("exitblock", "log");
            diffs.add(new FieldDiff("exitblock", "scan", "log", "deprecated-scan"));
        }
    }

    private static LoadResult invalidResult(PolicyDocument declared, String error, Path file,
                                            boolean exists, long mtime, Path misplaced) {
        PolicyDocument defaults = PolicyDocument.defaults();
        PolicyResolver.Result resolved = PolicyResolver.resolve(defaults);
        return new LoadResult(defaults, resolved, true, error, file, exists, mtime, misplaced,
                invalidDiffs(declared, resolved));
    }

    /** 明确列出“请求读取路径”与常见误放路径；只用于诊断，不改变读取源。 */
    public Path misplacedPolicyFile() {
        Path expected = policyFile().toAbsolutePath().normalize();
        LinkedHashSet<Path> candidates = new LinkedHashSet<>();
        Path cwd = Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        candidates.add(cwd.resolve("mods").resolve(DEFAULT_DIR).resolve(POLICY_FILE).normalize());
        Path config = configDir.toAbsolutePath().normalize();
        if (isStarSwordConfigDir(config)) {
            Path gameDir = config.getParent().getParent();
            candidates.add(gameDir.resolve("mods").resolve(DEFAULT_DIR).resolve(POLICY_FILE)
                    .normalize());
        }
        for (Path candidate : candidates) {
            if (!candidate.equals(expected) && Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean isStarSwordConfigDir(Path configDir) {
        Path name = configDir.getFileName();
        Path parent = configDir.getParent();
        if (name == null || parent == null || parent.getFileName() == null
                || parent.getParent() == null) {
            return false;
        }
        return "star_sword".equalsIgnoreCase(name.toString())
                && "config".equalsIgnoreCase(parent.getFileName().toString());
    }

    /** resolver 的强制回落（声明值 → 有效值）；无效整文件的字段回落由 {@link #invalidDiffs} 给出。 */
    private static List<FieldDiff> resolverDiffs(PolicyResolver.Result resolved) {
        if (resolved == null || resolved.forced.isEmpty()) {
            return List.of();
        }
        List<FieldDiff> out = new ArrayList<>();
        for (PolicyResolver.Forced forced : resolved.forced) {
            out.add(new FieldDiff(forced.id(), forced.from(), forced.to(), forced.reason()));
        }
        return List.copyOf(out);
    }

    /**
     * 无效文件的字段级说明：坏文件整体回落默认文档，但日志仍需指出哪些声明字段被丢弃。
     */
    private static List<FieldDiff> invalidDiffs(PolicyDocument declared,
                                                PolicyResolver.Result fallback) {
        if (declared == null) {
            return List.of();
        }
        LinkedHashMap<String, FieldDiff> out = new LinkedHashMap<>();
        if (declared.version <= 0) {
            out.put("version", new FieldDiff("version", String.valueOf(declared.version),
                    String.valueOf(PolicyDocument.CURRENT_VERSION), "bad-version"));
        }
        String rawMode = declared.mode == null ? "" : declared.mode.trim();
        String normalizedMode = rawMode.toLowerCase(Locale.ROOT);
        if (!PolicyCatalog.isMode(normalizedMode)
                || !Objects.equals(normalizedMode, fallback.mode)) {
            String reason = PolicyCatalog.isMode(normalizedMode) ? "invalid-file" : "unknown-mode";
            out.put("policy.mode", new FieldDiff("policy.mode", declared.mode, fallback.mode,
                    reason));
        }
        for (Map.Entry<String, String> entry : declared.override.entrySet()) {
            String id = entry.getKey();
            if ("policy.mode".equals(id)) {
                continue; // 总档位已按 mode 字段单独比较，避免 override 覆盖同一差异项。
            }
            String declaredValue = entry.getValue() == null ? "" : entry.getValue();
            String normalized = declaredValue.trim().toLowerCase(Locale.ROOT);
            PolicySwitch item = PolicyCatalog.get(id);
            if (item == null) {
                out.put(id, new FieldDiff(id, declaredValue, "-", "unknown-switch"));
                continue;
            }
            String effective = fallback.value(id);
            String reason = null;
            if (!item.accepts(normalized)) {
                reason = "bad-value";
            } else if (!Objects.equals(normalized, effective)) {
                reason = "invalid-file";
            }
            if (reason != null) {
                out.put(id, new FieldDiff(id, declaredValue, effective, reason));
            }
        }
        return List.copyOf(out.values());
    }

    /**
     * purge 缺 targets 不阻塞加载：交给 resolver 降级并记强制回落事件。
     * 保存时 {@link #saveAtomic} 仍然会拒绝这种文档。
     */
    private static List<String> loadBlockingErrors(List<String> errors) {
        List<String> blocking = new ArrayList<>();
        for (String error : errors) {
            if (error.startsWith("purge requires at least one")) {
                continue;
            }
            blocking.add(error);
        }
        return blocking;
    }

    /** {@code PolicyDocument.normalized()} 会丢掉未知开关，故校验前单独收集。 */
    private static List<String> unknownOverrideIds(PolicyDocument document) {
        List<String> unknown = new ArrayList<>();
        for (String id : document.override.keySet()) {
            if (PolicyCatalog.get(id) == null && !unknown.contains(id)) {
                unknown.add(id);
            }
        }
        return unknown;
    }

    private static LoadResult fallbackRead(String error, boolean invalid, Path sourcePath,
                                           boolean sourceExists, long sourceMtimeMillis,
                                           Path misplacedPath, List<FieldDiff> diffs) {
        PolicyDocument defaults = PolicyDocument.defaults();
        return new LoadResult(defaults, PolicyResolver.resolve(defaults), invalid, error,
                sourcePath, sourceExists, sourceMtimeMillis, misplacedPath, diffs);
    }

    private static long mtimeMillis(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException ignored) {
            return 0L;
        }
    }

    private static String describe(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    /**
     * 校验后原子保存。返回写入磁盘的规范化文档。
     *
     * @throws PolicyStoreException 校验失败或 IO 失败；失败时目标文件保持原样
     */
    public PolicyDocument saveAtomic(PolicyDocument document) {
        if (document == null) {
            throw new PolicyStoreException("document is null");
        }
        // normalized() 会静默丢弃未知 id；保存前先按原样拒绝，避免“看起来保存成功”。
        List<String> unknown = unknownOverrideIds(document);
        if (!unknown.isEmpty()) {
            throw new PolicyStoreException("invalid policy: unknown switch: " + String.join(", ", unknown));
        }
        PolicyDocument normalized = document.normalized();
        List<String> errors = normalized.validate();
        if (!errors.isEmpty()) {
            throw new PolicyStoreException("invalid policy: " + String.join("; ", errors));
        }
        try {
            atomicWrite(policyFile(), normalized.toJson());
        } catch (IOException error) {
            throw new PolicyStoreException("cannot write " + policyFile() + ": " + describe(error),
                    error, policyFile());
        }
        return normalized;
    }

    /**
     * 原子写 {@code policy.state.tsv}（native 每 200ms 轮询）。
     *
     * <p>行格式：{@code key<TAB>value}，键依次为
     * {@code version, mode, <每个开关 id>, order.premain, pluginsSeen, forced, updatedAt}；
     * 带来源信息的重载再追加 {@code source.path / source.exists / source.mtime}。
     * {@code forced} 与 native {@code ss_policy.c} 对齐，只写 {@code 0|1}；回落明细
     * （id/from/to/reason）在 {@link PolicyRuntime} 日志的 {@code policy.forced} 行里。
     */
    public Path writeState(PolicyDocument document, PolicyResolver.Result resolved,
                           String orderPremain, int pluginsSeen) {
        return writeState(document, resolved, orderPremain, pluginsSeen, null, false, 0L, false);
    }

    /**
     * 带来源信息的写状态（运行时使用）。在旧格式后追加
     * {@code source.path} / {@code source.exists} / {@code source.mtime}；native 的
     * {@code ss_policy.c} 只读取已知键，未知键会被忽略。
     *
     * <p>旧四参重载保持原字段数，避免已有离线测试/旧调用方被新增键破坏。
     */
    public Path writeState(PolicyDocument document, PolicyResolver.Result resolved,
                           String orderPremain, int pluginsSeen, Path sourcePath,
                           boolean sourceExists, long sourceMtimeMillis) {
        return writeState(document, resolved, orderPremain, pluginsSeen, sourcePath,
                sourceExists, sourceMtimeMillis, true);
    }

    private Path writeState(PolicyDocument document, PolicyResolver.Result resolved,
                            String orderPremain, int pluginsSeen, Path sourcePath,
                            boolean sourceExists, long sourceMtimeMillis, boolean includeSource) {
        PolicyDocument doc = document == null ? PolicyDocument.defaults() : document;
        PolicyResolver.Result result = resolved == null ? PolicyResolver.resolve(doc) : resolved;
        String updatedAt = doc.updatedAt == null || doc.updatedAt.isBlank()
                ? PolicyDocument.now() : doc.updatedAt;

        StringBuilder out = new StringBuilder();
        line(out, "version", String.valueOf(doc.version));
        line(out, "mode", result.mode);
        for (PolicySwitch item : PolicyCatalog.switches()) {
            line(out, item.id(), result.value(item.id()));
        }
        line(out, "order.premain", orderPremain);
        line(out, "pluginsSeen", String.valueOf(Math.max(0, pluginsSeen)));
        line(out, "forced", result.forcedCoexist ? "1" : "0");
        line(out, "updatedAt", updatedAt);
        if (includeSource) {
            line(out, "source.path", sourcePath == null ? ""
                    : sourcePath.toAbsolutePath().normalize().toString());
            line(out, "source.exists", sourceExists ? "1" : "0");
            line(out, "source.mtime", String.valueOf(Math.max(0L, sourceMtimeMillis)));
        }

        try {
            atomicWrite(stateFile(), out.toString());
            return stateFile();
        } catch (IOException error) {
            throw new PolicyStoreException("cannot write " + stateFile() + ": " + describe(error),
                    error, stateFile());
        }
    }

    private static void line(StringBuilder out, String key, String value) {
        out.append(key).append('\t').append(value == null ? "" : value).append('\n');
    }

    /**
     * 读回 {@code policy.state.tsv}。不存在/坏行返回已解析部分，绝不抛。
     * 键为 {@code version/mode/<id>/order.premain/pluginsSeen/forced/updatedAt}，
     * 运行时写入还会带 {@code source.path/source.exists/source.mtime}。
     */
    public Map<String, String> readState() {
        Map<String, String> state = new LinkedHashMap<>();
        Path file = stateFile();
        if (!Files.isRegularFile(file)) {
            return state;
        }
        try {
            for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                int tab = line.indexOf('\t');
                if (tab <= 0) {
                    continue;
                }
                state.put(line.substring(0, tab), line.substring(tab + 1));
            }
        } catch (IOException ignored) {
            // 状态文件只是 native 的下行通道，坏了就当没写；不要让运行时崩溃。
        }
        return state;
    }

    /** 解析后回读策略文件（测试/编辑器便捷入口；坏文件仍然回落，不抛）。 */
    public PolicyDocument loadDocument() {
        return load().document();
    }

    /** 临时文件 + ATOMIC_MOVE；失败时清理临时文件。 */
    private static void atomicWrite(Path target, String content) throws IOException {
        Path absolute = target.toAbsolutePath();
        Path dir = absolute.getParent();
        if (dir != null) {
            Files.createDirectories(dir);
        }
        Path temp = Files.createTempFile(dir, "." + absolute.getFileName() + ".", ".tmp");
        boolean moved = false;
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                Files.deleteIfExists(temp);
            }
        }
    }
}
