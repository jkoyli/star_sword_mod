package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyResolver;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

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

    public PolicyFiles(Path gameDir) {
        this.gameDir = (gameDir == null ? Path.of(".") : gameDir).toAbsolutePath().normalize();
        this.configDir = this.gameDir.resolve(CONFIG_DIR).normalize();
        this.policyFile = this.configDir.resolve(POLICY_FILE);
        this.stateFile = this.configDir.resolve(STATE_FILE);
        this.trustFile = this.configDir.resolve(TRUST_FILE);
        this.store = new PolicyStore(this.configDir);
    }

    public Path gameDir() {
        return gameDir;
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
        return readBack.document();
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
