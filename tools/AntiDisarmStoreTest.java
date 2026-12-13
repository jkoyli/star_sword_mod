import cn.autoforged.star_sword_mod_1785589476.helper.AntiDisarm;
import cn.autoforged.star_sword_mod_1785589476.helper.AntiDisarmStore;
import net.minecraft.nbt.CompoundTag;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * E1 自有存储离线回归（纯 JDK + 仅使用 Minecraft 的 NBT 类，不启动游戏）。
 *
 * <p>覆盖：state.tsv 写读、原子写（无 .tmp 残留）、损坏行跳过、备份 NBT 二进制往返、
 * clear、旧 PersistentData 键迁移（真实 CompoundTag 当“假 NBT map”，断言 remove 后为空）、
 * 迁移写失败保留旧键（下次重试）、源码静态断言 {@code AntiDisarmStore} 不出现
 * {@code getPersistentData}。
 *
 * <pre>
 * javac -encoding UTF-8 -cp "build/classes/java/main;build/moddev/artifacts/forge-1.20.1-47.4.10.jar;$(cat build/tmp-cp.txt)" ^
 *   -d build/tools-test tools/AntiDisarmStoreTest.java
 * java -cp "build/tools-test;build/classes/java/main;build/moddev/artifacts/forge-1.20.1-47.4.10.jar;$(cat build/tmp-cp.txt)" ^
 *   AntiDisarmStoreTest .
 * </pre>
 */
public final class AntiDisarmStoreTest {

    private static final UUID A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID B = UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static int checks;
    private static int failures;
    private static Path root;

    public static void main(String[] args) throws Exception {
        root = args.length > 0 ? Paths.get(args[0]).toAbsolutePath().normalize() : Paths.get(".").toAbsolutePath();

        stateRoundTrip();
        atomicNoTempLeft();
        corruptLinesSkipped();
        backupRoundTrip();
        clearRemovesFiles();
        migrationSuccess();
        migrationFailureKeepsLegacyKeys();
        sourceDoesNotTouchPersistentData();

        System.out.println();
        System.out.println("AntiDisarmStoreTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.out.println("ANTI DISARM STORE TEST FAILED");
            System.exit(1);
        }
        System.out.println("ANTI DISARM STORE TEST OK (" + checks + " checks)");
    }

    // ===================== 1. state.tsv =====================

    private static void stateRoundTrip() throws Exception {
        Path dir = Files.createTempDirectory("antidisarm-state-");
        AntiDisarmStore store = new AntiDisarmStore(dir);
        store.load();
        check("setEnabled(true) 写盘成功", store.setEnabled(A, true));
        check("setEnabled(false) 写盘成功", store.setEnabled(B, false));

        Path state = dir.resolve(AntiDisarmStore.STATE_FILE);
        check("state.tsv 存在", Files.isRegularFile(state));
        List<String> lines = Files.readAllLines(state, StandardCharsets.UTF_8);
        check("首行是 version 1", !lines.isEmpty() && AntiDisarmStore.VERSION_HEADER.equals(lines.get(0)));
        check("恰好两条玩家行", lines.size() == 3);
        check("不写 pid 行", lines.stream().noneMatch(l -> l.toLowerCase().startsWith("pid")));
        check("A 行格式 <uuid>\\t1\\t<ms>",
                lines.stream().anyMatch(l -> l.startsWith(A + "\t1\t") && l.split("\t").length == 3));
        check("B 行格式 <uuid>\\t0\\t<ms>",
                lines.stream().anyMatch(l -> l.startsWith(B + "\t0\t") && l.split("\t").length == 3));

        AntiDisarmStore reloaded = new AntiDisarmStore(dir);
        check("重载后 A=true", reloaded.getEnabled(A));
        check("重载后 B=false", !reloaded.getEnabled(B));
        check("重载后 updatedAt>0", reloaded.getUpdatedAt(A) > 0L);
    }

    private static void atomicNoTempLeft() throws Exception {
        Path dir = Files.createTempDirectory("antidisarm-atomic-");
        AntiDisarmStore store = new AntiDisarmStore(dir);
        store.setEnabled(A, true);
        store.putBackup(A, tag("minecraft:stone", 3));
        long temps;
        try (var stream = Files.walk(dir)) {
            temps = stream.filter(p -> p.getFileName().toString().endsWith(".tmp")).count();
        }
        check("原子写完成后无 .tmp 残留（state + backup）", temps == 0);
    }

    private static void corruptLinesSkipped() throws Exception {
        Path dir = Files.createTempDirectory("antidisarm-corrupt-");
        Path state = dir.resolve(AntiDisarmStore.STATE_FILE);
        Files.createDirectories(dir);
        Files.writeString(state, String.join("\n",
                AntiDisarmStore.VERSION_HEADER,
                A + "\t1\t123",
                "this-is-not-a-valid-line",
                "not-a-uuid\t1\t5",
                B + "\tmaybe\t7",
                "33333333-3333-3333-3333-333333333333\t0\tnot-a-number",
                ""), StandardCharsets.UTF_8);
        AntiDisarmStore store = new AntiDisarmStore(dir);
        store.load();
        check("损坏行跳过：合法行仍生效", store.getEnabled(A) && store.getUpdatedAt(A) == 123L);
        check("损坏行跳过：坏行不产生玩家", !store.getEnabled(B));
        check("损坏行跳过：不抛异常", true);
    }

    // ===================== 2. 备份 =====================

    private static void backupRoundTrip() throws Exception {
        Path dir = Files.createTempDirectory("antidisarm-backup-");
        AntiDisarmStore store = new AntiDisarmStore(dir);
        CompoundTag original = tag("minecraft:diamond_sword", 1);
        original.putString("display", "星辉剑");
        original.putLong("owner", 42L);
        check("putBackup 写盘成功", store.putBackup(A, original));
        Path file = store.backupFile(A);
        check("backup/<uuid>.bin 存在", Files.isRegularFile(file));
        check("备份文件非空", Files.size(file) > 0L);

        AntiDisarmStore reloaded = new AntiDisarmStore(dir);
        CompoundTag got = reloaded.getBackup(A);
        check("NBT 二进制往返一致", original.equals(got));
        check("getBackup 返回副本（改返回不污染存储）", got != null
                && mutate(got) && !reloaded.getBackup(A).contains("mutated"));

        CompoundTag missing = reloaded.getBackup(UUID.randomUUID());
        check("无备份返回 null", missing == null);
    }

    private static void clearRemovesFiles() throws Exception {
        Path dir = Files.createTempDirectory("antidisarm-clear-");
        AntiDisarmStore store = new AntiDisarmStore(dir);
        store.setEnabled(A, true);
        store.putBackup(A, tag("minecraft:stone", 1));
        check("clear 成功", store.clear(A));
        check("clear 后备份文件删除", !Files.exists(store.backupFile(A)));
        check("clear 后开关回到 false", !store.getEnabled(A));
        String state = Files.readString(dir.resolve(AntiDisarmStore.STATE_FILE), StandardCharsets.UTF_8);
        check("clear 后 state.tsv 不含该 UUID", !state.contains(A.toString()));
    }

    // ===================== 3. 旧 NBT 迁移 =====================

    private static void migrationSuccess() throws Exception {
        Path dir = Files.createTempDirectory("antidisarm-migrate-");
        AntiDisarmStore store = new AntiDisarmStore(dir);
        CompoundTag data = legacyNbt();
        List<String> logs = new ArrayList<>();
        boolean ok = AntiDisarm.migrateLegacyData(A, data, store, logs::add);
        check("迁移写入成功", ok);
        check("迁移后旧键（AntiDisarmEnabled/StarSwordBackup）从假 NBT map 删除，map 为空",
                data.getAllKeys().isEmpty());
        check("迁移后开关=true", store.getEnabled(A));
        CompoundTag backup = store.getBackup(A);
        check("迁移后备份内容一致", backup != null && "minecraft:netherite_sword".equals(
                backup.getString("id")));
        check("迁移日志含 uuid/enabled/hasBackup",
                logs.stream().anyMatch(l -> l.startsWith("antidisarm.migrate uuid=" + A)
                        && l.contains("enabled=true") && l.contains("hasBackup=true")));

        List<String> second = new ArrayList<>();
        check("迁移幂等：已无旧键时返回 false",
                !AntiDisarm.migrateLegacyData(A, data, store, second::add)
                        && second.isEmpty());
    }

    private static void migrationFailureKeepsLegacyKeys() throws Exception {
        Path dir = Files.createTempDirectory("antidisarm-migrate-fail-");
        AntiDisarmStore failing = new FailingStore(dir);
        CompoundTag data = legacyNbt();
        List<String> logs = new ArrayList<>();
        boolean ok = AntiDisarm.migrateLegacyData(A, data, failing, logs::add);
        check("备份写失败 => 迁移返回 false", !ok);
        check("写失败时旧键保留（未删了没存）",
                data.contains("AntiDisarmEnabled") && data.contains("StarSwordBackup"));
        check("写失败时开关未写", !failing.getEnabled(A));
        check("写失败日志是 WARN antidisarm.migrate.fail",
                logs.stream().anyMatch(l -> l.startsWith("WARN antidisarm.migrate.fail uuid=" + A)));
    }

    private static CompoundTag legacyNbt() {
        CompoundTag data = new CompoundTag();
        data.putBoolean(AntiDisarm.NBT_ENABLED, true);
        CompoundTag backup = new CompoundTag();
        backup.putString("id", "minecraft:netherite_sword");
        backup.putByte("Count", (byte) 1);
        data.put(AntiDisarm.NBT_BACKUP, backup);
        return data;
    }

    // ===================== 4. 源码静态断言 =====================

    private static void sourceDoesNotTouchPersistentData() throws Exception {
        Path source = root.resolve("src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/AntiDisarmStore.java");
        check("AntiDisarmStore.java 存在", Files.isRegularFile(source));
        String text = Files.readString(source, StandardCharsets.UTF_8);
        check("AntiDisarmStore 不出现 getPersistentData", !text.contains("getPersistentData"));
        check("AntiDisarmStore 不出现 Player 类型（纯存储）",
                !text.contains("Player") && !text.contains("ServerPlayer"));
        check("AntiDisarmStore 使用 tmp + ATOMIC_MOVE",
                text.contains("ATOMIC_MOVE") && text.contains(".tmp"));
    }

    // ===================== helpers =====================

    private static CompoundTag tag(String id, int count) {
        CompoundTag tag = new CompoundTag();
        tag.putString("id", id);
        tag.putByte("Count", (byte) count);
        return tag;
    }

    private static boolean mutate(CompoundTag tag) {
        tag.putString("mutated", "1");
        return tag.contains("mutated");
    }

    /** 只让 putBackup 失败的 store，用来验证迁移“写失败保留旧键”。 */
    private static final class FailingStore extends AntiDisarmStore {
        FailingStore(Path root) {
            super(root);
            load();
        }

        @Override
        public boolean putBackup(UUID uuid, CompoundTag tag) {
            return false;
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (ok) {
            System.out.println("  ok " + checks + " - " + name);
        } else {
            failures++;
            System.out.println("  FAIL " + checks + " - " + name);
        }
    }
}
