import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * E2 槽 0 直写离线回归（纯 JDK，不依赖 Minecraft/Forge）。
 *
 * <p>做法：从 {@code AntiDisarm.java} 源码里抽出 {@code ensureInSlot0} 与
 * {@code handleOccupiedSlot0} 两个方法体，配上最小 stub（Inventory/ServerPlayer/ItemStack）
 * 现场编译并执行。这样验证的是仓库里的真实方法体，而不是测试里另抄一份实现。
 *
 * <p>覆盖：槽 0 直写、{@code selected=0}、菜单广播、覆盖档不丢旧物、toss 档只丢旧物；
 * 静态断言恢复路径不含 {@code add(}/{@code addToNonZeroSlots}/{@code drop(}/
 * {@code ItemEntity}/{@code pickup}；{@code getPersistentData()} 只出现在
 * {@code migrateLegacy} 且同块内有 {@code remove(}。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test tools/AntiDisarmRestoreTest.java
 * java -cp build/tools-test AntiDisarmRestoreTest .
 * </pre>
 */
public final class AntiDisarmRestoreTest {

    private static int checks;
    private static int failures;
    private static Path root;

    public static void main(String[] args) throws Exception {
        root = args.length > 0 ? Paths.get(args[0]).toAbsolutePath().normalize() : Paths.get(".").toAbsolutePath();
        Path source = root.resolve(
                "src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/AntiDisarm.java");
        check("AntiDisarm.java 存在", Files.isRegularFile(source));
        if (!Files.isRegularFile(source)) {
            finish();
            return;
        }
        String text = Files.readString(source, StandardCharsets.UTF_8);
        String ensureBody = extractMethod(text, "public static void ensureInSlot0(");
        String handleBody = extractMethod(text, "private static void handleOccupiedSlot0(");

        staticRestorePathAssertions(text, ensureBody);
        behaviorHarness(ensureBody, handleBody);
        persistentDataAudit(text);

        finish();
    }

    // ===================== 1. 恢复路径源码静态断言 =====================

    private static void staticRestorePathAssertions(String text, String ensureBody) {
        check("找到 ensureInSlot0 方法体", ensureBody != null && ensureBody.length() > 50);
        if (ensureBody == null) {
            return;
        }
        check("槽 0 直写：inv.items.set(0, sword)", ensureBody.contains("inv.items.set(0, sword)"));
        check("选中槽 0：inv.selected = 0", ensureBody.contains("inv.selected = 0"));
        check("广播槽位：inventoryMenu.broadcastChanges", ensureBody.contains("broadcastChanges"));
        check("恢复路径不含 add(", !ensureBody.contains("add("));
        check("恢复路径不含 addToNonZeroSlots", !ensureBody.contains("addToNonZeroSlots"));
        check("恢复路径不含 drop(", !ensureBody.contains("drop("));
        check("恢复路径不含 ItemEntity", !ensureBody.contains("ItemEntity"));
        check("恢复路径不含 pickup", !ensureBody.toLowerCase().contains("pickup"));
        check("AntiDisarm 全文已移除 addToNonZeroSlots", !text.contains("addToNonZeroSlots"));
    }

    // ===================== 2. 方法体行为（stub 现场编译） =====================

    private static void behaviorHarness(String ensureBody, String handleBody) throws Exception {
        if (ensureBody == null || handleBody == null) {
            check("找到 handleOccupiedSlot0 方法体", false);
            return;
        }
        String harness = HARNESS_TEMPLATE
                .replace("__HANDLE__", handleBody)
                .replace("__ENSURE__", ensureBody);
        Path work = Files.createTempDirectory("antidisarm-restore-");
        Path javaFile = work.resolve("Slot0Harness.java");
        Files.writeString(javaFile, harness, StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        int rc = compiler.run(null, null, null, "-encoding", "UTF-8", "-d", work.toString(),
                javaFile.toString());
        check("stub 夹具编译成功", rc == 0);
        if (rc != 0) {
            return;
        }
        try (URLClassLoader loader = new URLClassLoader(new URL[]{work.toUri().toURL()},
                AntiDisarmRestoreTest.class.getClassLoader())) {
            Class<?> harnessClass = Class.forName("Slot0Harness", true, loader);
            Method run = harnessClass.getMethod("run");
            @SuppressWarnings("unchecked")
            List<String> results = (List<String>) run.invoke(null);
            for (String result : results) {
                if (result.startsWith("ok ")) {
                    check(result.substring(3), true);
                } else {
                    check(result.replaceFirst("^FAIL\\s+", ""), false);
                }
            }
        } catch (InvocationTargetException e) {
            check("夹具执行异常: " + e.getCause(), false);
        }
    }

    // ===================== 3. PersistentData 审计 =====================

    private static void persistentDataAudit(String text) {
        String migrate = extractMethod(text, "private static boolean migrateLegacy(");
        check("找到 migrateLegacy 方法体", migrate != null);
        int all = count(text, "getPersistentData()");
        int inMigrate = migrate == null ? -1 : count(migrate, "getPersistentData()");
        check("getPersistentData() 全文出现次数 = " + all + "，且全部在 migrateLegacy（" + inMigrate + "）",
                all >= 1 && all == inMigrate);
        check("migrateLegacy 块内同时有 remove(", migrate != null && migrate.contains(".remove("));
        check("migrateLegacy 迁移块含 migrateLegacyData", migrate != null && migrate.contains("migrateLegacyData("));

        for (String entry : new String[]{"public static ItemStack getBackup(", "public static boolean replenish(",
                "public static void ensureInSlot0("}) {
            String block = extractMethod(text, entry);
            check(entry.substring(0, entry.length() - 1).trim() + " 不碰 getPersistentData",
                    block != null && !block.contains("getPersistentData"));
        }
    }

    // ===================== harness 模板 =====================

    private static final String HARNESS_TEMPLATE = """
            import java.util.*;

            public final class Slot0Harness {
                static final List<String> RESULTS = new ArrayList<>();
                static final List<String> LOGS = new ArrayList<>();
                static boolean OCCUPIED_TOSS;
                static int SYNCS;

                static final class ItemStack {
                    static final ItemStack EMPTY = new ItemStack("");
                    final String id;
                    final boolean empty;
                    ItemStack(String id) { this.id = id == null ? "" : id; this.empty = this.id.isEmpty(); }
                    ItemStack copy() { return new ItemStack(id); }
                    boolean isEmpty() { return empty; }
                    String getItem() { return id; }
                }

                static final class Inventory {
                    final List<ItemStack> items = new ArrayList<>();
                    final List<ItemStack> offhand = new ArrayList<>(List.of(ItemStack.EMPTY));
                    int selected;
                    boolean changed;
                    void setChanged() { changed = true; }
                }

                static final class InventoryMenu {
                    int broadcasts;
                    void broadcastChanges() { broadcasts++; }
                }

                static final class ServerPlayer {
                    final Inventory inv;
                    final InventoryMenu inventoryMenu = new InventoryMenu();
                    final List<ItemStack> dropped = new ArrayList<>();
                    ServerPlayer(Inventory inv) { this.inv = inv; }
                    Inventory getInventory() { return inv; }
                    ItemStack drop(ItemStack stack, boolean dropAround) { dropped.add(stack); return null; }
                }

                static final class SwordGuard {
                    static boolean isStarSword(ItemStack stack) {
                        return stack != null && !stack.isEmpty() && stack.id.startsWith("star");
                    }
                }

                static final class ModLog {
                    static void inventory(String message, Object player, String detail) {
                        LOGS.add(message);
                    }
                }

                static void persistBackup(ServerPlayer player, ItemStack sword) { }
                static void syncSlot(ServerPlayer player, int slot) { SYNCS++; }

                __HANDLE__

                __ENSURE__

                public static List<String> run() {
                    // 1) 覆盖档：槽 0 的普通物品被覆盖，不丢出
                    Inventory inv1 = new Inventory();
                    ItemStack dirt = new ItemStack("minecraft:dirt");
                    inv1.items.add(dirt);
                    ServerPlayer p1 = new ServerPlayer(inv1);
                    ItemStack sword = new ItemStack("star_sword");
                    OCCUPIED_TOSS = false;
                    LOGS.clear();
                    ensureInSlot0(p1, sword);
                    check("直写后槽 0 就是传入的剑", inv1.items.get(0) == sword);
                    check("selected 被置 0", inv1.selected == 0);
                    check("调用了 inventoryMenu.broadcastChanges", p1.inventoryMenu.broadcasts == 1);
                    check("调用了 setChanged", inv1.changed);
                    check("同步了槽 0", SYNCS == 1);
                    check("覆盖档不 player.drop 旧物", p1.dropped.isEmpty());
                    check("覆盖有 antidisarm.slot0.overwrite 日志",
                            LOGS.stream().anyMatch(l -> l.startsWith("antidisarm.slot0.overwrite item=minecraft:dirt")));

                    // 2) toss 档：只丢旧物
                    Inventory inv2 = new Inventory();
                    inv2.items.add(new ItemStack("minecraft:cobblestone"));
                    ServerPlayer p2 = new ServerPlayer(inv2);
                    OCCUPIED_TOSS = true;
                    LOGS.clear();
                    SYNCS = 0;
                    ensureInSlot0(p2, new ItemStack("star_sword"));
                    check("toss 档丢出的只有旧物", p2.dropped.size() == 1
                            && "minecraft:cobblestone".equals(p2.dropped.get(0).getItem()));
                    check("toss 档槽 0 仍是剑", inv2.items.get(0).getItem().startsWith("star"));

                    // 3) 空槽：无覆盖日志、无丢弃
                    Inventory inv3 = new Inventory();
                    inv3.items.add(ItemStack.EMPTY);
                    ServerPlayer p3 = new ServerPlayer(inv3);
                    OCCUPIED_TOSS = false;
                    LOGS.clear();
                    SYNCS = 0;
                    ensureInSlot0(p3, new ItemStack("star_sword"));
                    check("空槽不产生 overwrite 日志", LOGS.stream().noneMatch(l -> l.contains("slot0.overwrite")));
                    check("空槽不丢物", p3.dropped.isEmpty());

                    // 4) 同一把剑重复写：不当作“占用旧物”
                    Inventory inv4 = new Inventory();
                    ServerPlayer p4 = new ServerPlayer(inv4);
                    ItemStack same = new ItemStack("star_sword");
                    inv4.items.add(same);
                    OCCUPIED_TOSS = true;
                    LOGS.clear();
                    ensureInSlot0(p4, same);
                    check("槽 0 已是该剑时不丢出", p4.dropped.isEmpty());
                    check("槽 0 已是该剑时无覆盖日志",
                            LOGS.stream().noneMatch(l -> l.contains("slot0.overwrite")));

                    // 5) 空/null 入参：直接返回，不改背包
                    Inventory inv5 = new Inventory();
                    inv5.items.add(new ItemStack("minecraft:dirt"));
                    ServerPlayer p5 = new ServerPlayer(inv5);
                    ensureInSlot0(p5, ItemStack.EMPTY);
                    check("空剑入参不覆盖槽 0",
                            "minecraft:dirt".equals(inv5.items.get(0).getItem()));
                    ensureInSlot0(null, new ItemStack("star_sword"));
                    check("null 玩家不抛异常", true);
                    return RESULTS;
                }

                static void check(String name, boolean ok) {
                    RESULTS.add((ok ? "ok " : "FAIL ") + name);
                }
            }
            """;

    // ===================== helpers =====================

    /** 从方法签名起做花括号匹配（本文件方法体里没有会被误判的字符串/注释花括号）。 */
    private static String extractMethod(String text, String signatureStart) {
        int start = text.indexOf(signatureStart);
        if (start < 0) {
            return null;
        }
        int brace = text.indexOf('{', start);
        if (brace < 0) {
            return null;
        }
        int depth = 0;
        for (int i = brace; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return text.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private static int count(String text, String needle) {
        int n = 0;
        int idx = 0;
        while ((idx = text.indexOf(needle, idx)) >= 0) {
            n++;
            idx += needle.length();
        }
        return n;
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

    private static void finish() {
        System.out.println();
        System.out.println("AntiDisarmRestoreTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.out.println("ANTI DISARM RESTORE TEST FAILED");
            System.exit(1);
        }
        System.out.println("ANTI DISARM RESTORE TEST OK (" + checks + " checks)");
    }
}
