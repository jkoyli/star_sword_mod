package cn.autoforged.star_sword_mod_1785589476.helper;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 防缴械自有存储（E1）：开关与备份不再写玩家 {@code PersistentData}。
 *
 * <p>目录布局（相对游戏根目录）：
 * <pre>
 * config/star_sword/antidisarm/
 *   state.tsv              # 首行可选 "version 1"；随后每行 &lt;uuid&gt;\t&lt;0|1&gt;\t&lt;updatedAtMs&gt;
 *   backup/&lt;uuid&gt;.bin     # ItemStack 的 CompoundTag，NbtIo.write 的未压缩 NBT 字节
 * </pre>
 *
 * <p><b>热路径约束</b>：本类所有 getter 只读内存缓存；NBT 只在 {@link #putBackup} 与
 * {@link #load()} 时碰。{@link AntiDisarm} 的每 tick 校验/恢复路径只调用内容缓存。
 *
 * <p><b>写盘</b>：state.tsv 与每个 backup 都走 "tmp + {@code Files.move(ATOMIC_MOVE)}"，
 * 损坏行/损坏备份文件只记日志并跳过，绝不抛出到调用方（迁移失败用返回值表达）。
 *
 * <p>本类刻意不引用玩家实体类型，也不读取玩家存档数据，便于离线测试直接构造。
 */
public class AntiDisarmStore {

    /** state.tsv 的版本头；读侧缺省也接受（老文件/手写文件）。 */
    public static final String VERSION_HEADER = "version 1";
    public static final String STATE_FILE = "state.tsv";
    public static final String BACKUP_DIR = "backup";

    private static final Logger LOG = Logger.getLogger("star_sword.antidisarm.store");
    private static final String TMP_SUFFIX = ".tmp";

    private static volatile AntiDisarmStore shared;

    private final Path root;
    private final Path stateFile;
    private final Path backupDir;
    private final Object ioLock = new Object();

    private final Map<UUID, Boolean> enabled = new ConcurrentHashMap<>();
    private final Map<UUID, Long> updatedAt = new ConcurrentHashMap<>();
    private final Map<UUID, CompoundTag> backups = new ConcurrentHashMap<>();

    private volatile boolean loaded;

    /** 生产入口：{@code config/star_sword/antidisarm/}。 */
    public static AntiDisarmStore shared() {
        AntiDisarmStore local = shared;
        if (local == null) {
            synchronized (AntiDisarmStore.class) {
                local = shared;
                if (local == null) {
                    local = new AntiDisarmStore(Path.of("config", "star_sword", "antidisarm"));
                    local.load();
                    shared = local;
                }
            }
        }
        return local;
    }

    /** 测试/嵌入用：显式指定根目录；构造后需自行 {@link #load()}（或首次 getter 时懒加载）。 */
    public AntiDisarmStore(Path root) {
        this.root = root;
        this.stateFile = root.resolve(STATE_FILE);
        this.backupDir = root.resolve(BACKUP_DIR);
    }

    public Path root() {
        return root;
    }

    public Path stateFile() {
        return stateFile;
    }

    public Path backupFile(UUID uuid) {
        return backupDir.resolve(uuid + ".bin");
    }

    // ===================== 读 =====================

    public boolean getEnabled(UUID uuid) {
        if (uuid == null) {
            return false;
        }
        ensureLoaded();
        return Boolean.TRUE.equals(enabled.get(uuid));
    }

    /** 返回备份副本；没有备份返回 {@code null}。只读内存，不碰磁盘/NBT。 */
    public CompoundTag getBackup(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        ensureLoaded();
        CompoundTag tag = backups.get(uuid);
        return tag == null ? null : tag.copy();
    }

    public long getUpdatedAt(UUID uuid) {
        if (uuid == null) {
            return 0L;
        }
        ensureLoaded();
        return updatedAt.getOrDefault(uuid, 0L);
    }

    /** 内存里是否有该 UUID 的备份（不复制 NBT）。 */
    public boolean hasBackup(UUID uuid) {
        if (uuid == null) {
            return false;
        }
        ensureLoaded();
        return backups.containsKey(uuid);
    }

    // ===================== 写 =====================

    /**
     * 写开关并立即原子落盘。
     *
     * @return 是否成功写盘；失败时内存值仍然更新（本局行为以内存为准），调用方可用返回值
     *         决定是否保留旧 NBT 键（迁移场景）。
     */
    public boolean setEnabled(UUID uuid, boolean value) {
        if (uuid == null) {
            return false;
        }
        ensureLoaded();
        enabled.put(uuid, value);
        updatedAt.put(uuid, System.currentTimeMillis());
        return writeState();
    }

    /**
     * 写备份并立即原子落盘。
     *
     * @return 是否成功写盘；失败时内存备份仍然保留（运行期回填不受影响）。
     */
    public boolean putBackup(UUID uuid, CompoundTag tag) {
        if (uuid == null) {
            return false;
        }
        ensureLoaded();
        if (tag == null) {
            clear(uuid);
            return true;
        }
        CompoundTag copy = tag.copy();
        backups.put(uuid, copy);
        synchronized (ioLock) {
            try {
                writeBackup(uuid, copy);
                return true;
            } catch (IOException e) {
                LOG.log(Level.WARNING, "antidisarm.store.backup.write.fail uuid=" + uuid
                        + " error=" + e.getMessage());
                return false;
            }
        }
    }

    /** 删除某 UUID 的开关与备份（用于面板删档/迁移清理）。 */
    public boolean clear(UUID uuid) {
        if (uuid == null) {
            return false;
        }
        ensureLoaded();
        enabled.remove(uuid);
        updatedAt.remove(uuid);
        backups.remove(uuid);
        boolean ok = true;
        synchronized (ioLock) {
            try {
                Files.deleteIfExists(backupFile(uuid));
                Files.deleteIfExists(backupFile(uuid).resolveSibling(uuid + ".bin" + TMP_SUFFIX));
            } catch (IOException e) {
                LOG.log(Level.WARNING, "antidisarm.store.clear.backup.fail uuid=" + uuid
                        + " error=" + e.getMessage());
                ok = false;
            }
        }
        return writeState() && ok;
    }

    /** 退服/停机时刷盘（备份写已即时落盘，这里主要刷 state.tsv）。 */
    public boolean flush() {
        ensureLoaded();
        return writeState();
    }

    // ===================== 加载 =====================

    /** 幂等加载；损坏行/损坏备份只记日志并跳过。 */
    public synchronized void load() {
        if (loaded) {
            return;
        }
        try {
            Files.createDirectories(backupDir);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "antidisarm.store.mkdir.fail dir=" + backupDir
                    + " error=" + e.getMessage());
        }
        loadState();
        loadBackups();
        loaded = true;
    }

    private void ensureLoaded() {
        if (!loaded) {
            load();
        }
    }

    private void loadState() {
        if (!Files.isRegularFile(stateFile)) {
            return;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(stateFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "antidisarm.store.state.read.fail path=" + stateFile
                    + " error=" + e.getMessage());
            return;
        }
        int lineNo = 0;
        for (String raw : lines) {
            lineNo++;
            String line = raw == null ? "" : raw.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("version")
                    || line.startsWith("pid")) {
                continue;
            }
            String[] parts = line.split("\t");
            if (parts.length != 3) {
                LOG.log(Level.WARNING, "antidisarm.store.state.skip line=" + lineNo
                        + " reason=field-count value=" + line);
                continue;
            }
            UUID uuid;
            try {
                uuid = UUID.fromString(parts[0].trim());
            } catch (IllegalArgumentException e) {
                LOG.log(Level.WARNING, "antidisarm.store.state.skip line=" + lineNo
                        + " reason=bad-uuid value=" + line);
                continue;
            }
            Boolean value;
            String flag = parts[1].trim();
            if ("1".equals(flag) || "true".equalsIgnoreCase(flag)) {
                value = Boolean.TRUE;
            } else if ("0".equals(flag) || "false".equalsIgnoreCase(flag)) {
                value = Boolean.FALSE;
            } else {
                LOG.log(Level.WARNING, "antidisarm.store.state.skip line=" + lineNo
                        + " reason=bad-enabled value=" + line);
                continue;
            }
            long stamp;
            try {
                stamp = Long.parseLong(parts[2].trim());
            } catch (NumberFormatException e) {
                LOG.log(Level.WARNING, "antidisarm.store.state.skip line=" + lineNo
                        + " reason=bad-timestamp value=" + line);
                continue;
            }
            enabled.put(uuid, value);
            updatedAt.put(uuid, stamp);
        }
    }

    private void loadBackups() {
        if (!Files.isDirectory(backupDir)) {
            return;
        }
        List<Path> files = new ArrayList<>();
        try (var stream = Files.list(backupDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".bin"))
                    .forEach(files::add);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "antidisarm.store.backup.list.fail dir=" + backupDir
                    + " error=" + e.getMessage());
            return;
        }
        for (Path file : files) {
            String name = file.getFileName().toString();
            String id = name.substring(0, name.length() - ".bin".length());
            UUID uuid;
            try {
                uuid = UUID.fromString(id);
            } catch (IllegalArgumentException e) {
                LOG.log(Level.WARNING, "antidisarm.store.backup.skip file=" + name
                        + " reason=bad-uuid");
                continue;
            }
            try {
                CompoundTag tag = NbtIo.read(file.toFile());
                if (tag == null) {
                    LOG.log(Level.WARNING, "antidisarm.store.backup.skip file=" + name
                            + " reason=empty");
                    continue;
                }
                backups.put(uuid, tag);
            } catch (IOException e) {
                LOG.log(Level.WARNING, "antidisarm.store.backup.skip file=" + name
                        + " reason=read-error error=" + e.getMessage());
            }
        }
    }

    // ===================== 原子写 =====================

    private boolean writeState() {
        ensureLoaded();
        StringBuilder sb = new StringBuilder();
        sb.append(VERSION_HEADER).append('\n');
        List<UUID> ids = new ArrayList<>(enabled.keySet());
        ids.sort(Comparator.comparing(UUID::toString));
        for (UUID uuid : ids) {
            boolean value = Boolean.TRUE.equals(enabled.get(uuid));
            long stamp = updatedAt.getOrDefault(uuid, 0L);
            sb.append(uuid).append('\t').append(value ? '1' : '0').append('\t')
                    .append(stamp).append('\n');
        }
        synchronized (ioLock) {
            try {
                Files.createDirectories(root);
                atomicWrite(stateFile, tmp -> Files.writeString(tmp, sb.toString(),
                        StandardCharsets.UTF_8));
                return true;
            } catch (IOException e) {
                LOG.log(Level.WARNING, "antidisarm.store.state.write.fail path=" + stateFile
                        + " error=" + e.getMessage());
                return false;
            }
        }
    }

    private void writeBackup(UUID uuid, CompoundTag tag) throws IOException {
        Files.createDirectories(backupDir);
        Path target = backupFile(uuid);
        Path tmp = target.resolveSibling(target.getFileName() + TMP_SUFFIX);
        try {
            NbtIo.write(tag, tmp.toFile());
            moveAtomic(tmp, target);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // 忽略清理失败，原始异常更有价值
            }
            throw e;
        }
    }

    private interface PathWriter {
        void write(Path path) throws IOException;
    }

    private static void atomicWrite(Path target, PathWriter writer) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + TMP_SUFFIX);
        try {
            writer.write(tmp);
            moveAtomic(tmp, target);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // 忽略清理失败
            }
            throw e;
        }
    }

    private static void moveAtomic(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
