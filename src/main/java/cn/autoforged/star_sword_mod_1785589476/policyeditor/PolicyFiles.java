package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyResolver;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 编辑器唯一的磁盘入口：只读写游戏目录下的 {@code config/star_sword/*}。
 *
 * <p>硬边界：本类不打开、不复制、不锁定、不改名 {@code mods/*.jar}。所有保存都经过
 * {@link PolicyDocument#normalized()} + {@link PolicyDocument#validate()}，校验失败时
 * 在创建临时文件之前就拒绝，因此坏输入不会产生半写文件；成功写入后会立刻读回并按
 * {@link PolicyDocument#contentKey()} 比对。
 *
 * <p>坏 {@code policy.json}（坏 JSON / 未知档位 / 非 64 hex targets）不会覆盖原文件：
 * {@link #load()} 返回 {@code invalid=true} 与 coexist 默认文档，GUI 必须提示用户，
 * 只有用户明确点保存才会写回。
 *
 * <p>纯 JDK：不引用 Minecraft / Forge。
 */
public final class PolicyFiles {

    public static final String CONFIG_DIR = "config/star_sword";
    public static final String POLICY_FILE = "policy.json";
    public static final String STATE_FILE = "policy.state.tsv";
    public static final String TRUST_FILE = "trust.jsonl";

    /**
     * 游戏目录校验结果。
     *
     * <p>{@code target} 始终是 {@code <gameDir>/config/star_sword/policy.json} 的绝对规范化路径；
     * 校验失败时只是不写盘，绝不把目标改到 {@code mods/config} 或其它位置。
     */
    public record GameDirCheck(boolean ok, boolean warning, Path gameDir, Path target,
                               String reason, String message) {

        public GameDirCheck {
            gameDir = gameDir == null ? Path.of(".").toAbsolutePath().normalize()
                    : gameDir.toAbsolutePath().normalize();
            target = target == null ? gameDir.resolve(CONFIG_DIR).resolve(POLICY_FILE).normalize()
                    : target.toAbsolutePath().normalize();
            reason = reason == null ? "" : reason;
            message = message == null ? "" : message;
        }
    }

    /** 一次读取的结果。 */
    public record LoadResult(PolicyDocument document,
                             PolicyResolver.Result resolved,
                             boolean invalid,
                             boolean missing,
                             String error,
                             String rawJson) {

        public boolean forcedCoexist() {
            return resolved != null && resolved.forcedCoexist();
        }

        /** 磁盘上是否有坏文件（存在但不可用）。 */
        public boolean hasBrokenFile() {
            return invalid;
        }

        public String mode() {
            return resolved == null ? PolicyDocument.defaults().mode : resolved.mode;
        }
    }

    private final Path gameDir;
    private final Path configDir;
    private final Path policyFile;
    private final Path stateFile;
    private final Path trustFile;
    private final PolicyStore store;

    /**
     * 校验传入的游戏目录。拒绝把名为 {@code mods} / {@code config} 的目录当游戏目录，
     * 也拒绝明显位于 {@code mods/config/...} 下的错放路径；正常目录返回 {@code ok=true}。
     *
     * <p>该方法只做路径判断，不改任何文件；{@link #save(PolicyDocument)} 会再次调用，
     * 因此即使 GUI 绕过按钮直接触发保存也不会写错位置。
     */
    public static GameDirCheck checkGameDir(Path gameDir) {
        Path dir = (gameDir == null ? Path.of(".") : gameDir).toAbsolutePath().normalize();
        Path target = dir.resolve(CONFIG_DIR).resolve(POLICY_FILE).normalize();
        String leaf = dir.getFileName() == null ? ""
                : dir.getFileName().toString().toLowerCase(Locale.ROOT);
        String targetSlash = target.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        if ("mods".equals(leaf)) {
            return new GameDirCheck(false, true, dir, target, "gameDir-is-mods",
                    "游戏目录不能是名为 mods 的目录；正确目标应是 <gameDir>/config/star_sword/policy.json，"
                            + "而不是 <gameDir>/mods/config/star_sword/policy.json");
        }
        if ("config".equals(leaf)) {
            return new GameDirCheck(false, true, dir, target, "gameDir-is-config",
                    "游戏目录不能是名为 config 的目录；请选择 config 的上一级游戏目录");
        }
        if (targetSlash.contains("/mods/config/")) {
            return new GameDirCheck(false, true, dir, target, "misplaced-under-mods-config",
                    "目标路径仍位于 mods/config/... 下，属于错放；请选择真正的游戏目录，"
                            + "目标应为 <gameDir>/config/star_sword/policy.json");
        }
        if (!target.equals(dir.resolve(CONFIG_DIR).resolve(POLICY_FILE).normalize())) {
            return new GameDirCheck(false, true, dir, target, "target-not-under-gameDir",
                    "目标路径不是 <gameDir>/config/star_sword/policy.json，拒绝保存");
        }
        return new GameDirCheck(true, false, dir, target, "ok", "");
    }

    /** 一行保存审计：{@code policy.save gameDir=... target=... readback=ok|fail}。 */
    public static String auditLine(String event, Path gameDir, Path target, boolean readbackOk,
                                   String detail) {
        String name = event == null || event.isBlank() ? "policy.save" : event;
        Path dir = (gameDir == null ? Path.of(".") : gameDir).toAbsolutePath().normalize();
        Path file = (target == null ? dir : target).toAbsolutePath().normalize();
        StringBuilder line = new StringBuilder()
                .append(name)
                .append(" gameDir=").append(oneLine(dir.toString()))
                .append(" target=").append(oneLine(file.toString()))
                .append(" readback=").append(readbackOk ? "ok" : "fail");
        if (!readbackOk && detail != null && !detail.isBlank()) {
            line.append(" reason=").append(oneLine(detail));
        }
        return line.toString();
    }

    private static String oneLine(String raw) {
        return raw == null ? "" : raw.replace('\r', ' ').replace('\n', ' ').trim();
    }

    public PolicyFiles(Path gameDir) {
        this(gameDir, null);
    }

    /**
     * @param gameDir            游戏目录（state/trust 仍在 gameDir/config/star_sword）
     * @param policyFileOverride 策略 JSON 的完整路径；null = gameDir/config/star_sword/policy.json
     */
    public PolicyFiles(Path gameDir, Path policyFileOverride) {
        this.gameDir = (gameDir == null ? Path.of(".") : gameDir).toAbsolutePath().normalize();
        this.configDir = this.gameDir.resolve(CONFIG_DIR).normalize();
        this.policyFile = (policyFileOverride == null
                ? this.configDir.resolve(POLICY_FILE)
                : policyFileOverride).toAbsolutePath().normalize();
        this.stateFile = this.configDir.resolve(STATE_FILE);
        this.trustFile = this.configDir.resolve(TRUST_FILE);
        this.store = new PolicyStore(this.configDir, this.policyFile);
    }

    public Path gameDir() {
        return gameDir;
    }

    /** 当前实例的目录校验结果；{@code target} 已固定为 {@code <gameDir>/config/star_sword/policy.json}。 */
    public GameDirCheck gameDirCheck() {
        return checkGameDir(gameDir);
    }

    /** trust.jsonl 也必须落在 {@code <gameDir>/config/star_sword/trust.jsonl}，不能跟着错的 gameDir 跑。 */
    public static boolean isExpectedTrustFile(Path gameDir, Path trustFile) {
        if (gameDir == null || trustFile == null) {
            return false;
        }
        Path expected = gameDir.toAbsolutePath().normalize()
                .resolve(CONFIG_DIR).resolve(TRUST_FILE).normalize();
        return expected.equals(trustFile.toAbsolutePath().normalize());
    }

    public Path configDir() {
        return configDir;
    }

    public Path policyFile() {
        return policyFile;
    }

    public Path stateFile() {
        return stateFile;
    }

    public Path trustFile() {
        return trustFile;
    }

    /** 读策略；任何坏输入都回落 coexist，绝不覆盖原文件。 */
    public LoadResult load() {
        String raw = null;
        try {
            if (Files.isRegularFile(policyFile)) {
                raw = Files.readString(policyFile, StandardCharsets.UTF_8);
            }
        } catch (IOException ignored) {
            raw = null;
        }
        PolicyStore.LoadResult loaded = store.load();
        return new LoadResult(loaded.document(), loaded.resolved(), loaded.invalid(),
                loaded.missing(), loaded.error(), raw);
    }

    /**
     * 保存并读回校验。
     *
     * @throws PolicyStore.PolicyStoreException 校验失败 / IO 失败 / 读回不一致
     */
    public PolicyDocument save(PolicyDocument document) {
        GameDirCheck check = gameDirCheck();
        if (!check.ok()) {
            throw new PolicyStore.PolicyStoreException(
                    "gameDir rejected (" + check.reason() + "): " + check.message()
                            + " target=" + check.target(),
                    null, check.target());
        }
        PolicyDocument saved = store.saveAtomic(document);
        PolicyStore.LoadResult readBack;
        try {
            readBack = store.load();
        } catch (RuntimeException error) {
            throw new PolicyStore.PolicyStoreException("read-back failed: " + error.getMessage(),
                    error, policyFile);
        }
        if (readBack.invalid()) {
            throw new PolicyStore.PolicyStoreException("read-back invalid: " + readBack.error(),
                    null, policyFile);
        }
        if (!saved.contentKey().equals(readBack.document().contentKey())) {
            throw new PolicyStore.PolicyStoreException("read-back mismatch: wrote "
                    + saved.contentKey() + " but read " + readBack.document().contentKey(),
                    null, policyFile);
        }
        List<String> errors = readBack.document().validate();
        if (!errors.isEmpty()) {
            throw new PolicyStore.PolicyStoreException("read-back validation failed: "
                    + String.join("; ", errors), null, policyFile);
        }
        syncStateFromResolved(readBack.document(), readBack.resolved());
        return readBack.document();
    }

    /**
     * 用与运行时同一个 {@link PolicyResolver} 结果同步写 {@code config/star_sword/policy.state.tsv}。
     *
     * <p>不加这一步会出现“JSON 已改成 off、state 还是旧值 block”的窗口（native 侧按旧
     * state 消费）。保留 state 里已有的 {@code order.premain} / {@code pluginsSeen}，
     * 写入后立刻回读并校验有效 attachguard 与解析结果一致；失败如实抛错。
     */
    private void syncStateFromResolved(PolicyDocument document,
                                       PolicyResolver.Result resolved) {
        Map<String, String> previous = store.readState();
        String orderPremain = previous.getOrDefault("order.premain", "later");
        if (!"first".equals(orderPremain) && !"later".equals(orderPremain)) {
            orderPremain = "later";
        }
        int pluginsSeen = 0;
        try {
            pluginsSeen = Math.max(0, Integer.parseInt(previous.getOrDefault("pluginsSeen", "0")));
        } catch (NumberFormatException ignored) {
            pluginsSeen = 0;
        }
        long sourceMtime = 0L;
        try {
            if (Files.isRegularFile(policyFile)) {
                sourceMtime = Files.getLastModifiedTime(policyFile).toMillis();
            }
        } catch (IOException ignored) {
            sourceMtime = 0L;
        }
        try {
            store.writeState(document, resolved, orderPremain, pluginsSeen,
                    policyFile, true, sourceMtime);
        } catch (RuntimeException error) {
            throw new PolicyStore.PolicyStoreException("state write failed: " + error.getMessage(),
                    error, stateFile);
        }
        Map<String, String> verify = store.readState();
        String expectedAttachguard = resolved.value("attachguard");
        String actualAttachguard = verify.getOrDefault("attachguard", "");
        if (!expectedAttachguard.equals(actualAttachguard)) {
            throw new PolicyStore.PolicyStoreException("state read-back mismatch: attachguard expected="
                    + expectedAttachguard + " actual=" + actualAttachguard, null, stateFile);
        }
        if (!resolved.mode.equals(verify.getOrDefault("mode", ""))) {
            throw new PolicyStore.PolicyStoreException("state read-back mismatch: mode expected="
                    + resolved.mode + " actual=" + verify.getOrDefault("mode", ""),
                    null, stateFile);
        }
    }

    /** 编辑器只做模型校验，不落盘；供保存按钮预检。 */
    public static List<String> validateForSave(PolicyDocument document) {
        if (document == null) {
            return List.of("document is null");
        }
        return document.normalized().validate();
    }

    /** trust.jsonl 只在这个目录内；解析/写回由 {@link TrustFile} 负责。 */
    public TrustFile readTrust() {
        return TrustFile.read(trustFile);
    }

    /** 原子写工具（UTF-8 + temp + ATOMIC_MOVE）；失败清理临时文件。 */
    public static void writeAtomic(Path target, String text) throws IOException {
        Path absolute = target.toAbsolutePath();
        Path dir = absolute.getParent();
        if (dir != null) {
            Files.createDirectories(dir);
        }
        Path temp = Files.createTempFile(dir, "." + absolute.getFileName() + ".", ".tmp");
        boolean moved = false;
        try {
            Files.writeString(temp, text == null ? "" : text, StandardCharsets.UTF_8);
            try {
                Files.move(temp, absolute, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, absolute, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                Files.deleteIfExists(temp);
            }
        }
    }
}
