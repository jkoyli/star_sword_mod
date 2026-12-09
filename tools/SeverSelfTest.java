package cn.autoforged.star_sword_mod_1785589476.sever;

import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.Boss;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.ConcreteContainerHolder;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.Controller;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.FakeRemovalBase;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.FakeRemovalChild;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.FakeRemovalReason;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.FlashfurLevelLike;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.FlashfurLike;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.Handler;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.InterfaceContainerHolder;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.ModRegistryLike;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.NonFinalRemovalHolder;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.NonFinalRemoveNamedHolder;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.NoRemovalMethodHolder;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.OldContainerHolder;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.ProtectedArrayList;
import cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.Roots;
import cn.autoforged.star_sword_mod_1785589476.sever.SeverOptions.ContainerMode;
import cn.autoforged.star_sword_mod_1785589476.helper.RemoveDepth;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 断根模块的<b>离线自测</b>（纯 JDK，不需要启动游戏 / 不需要 agent）。
 *
 * <p>运行方式：
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/sever/SeverOptions.java ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/sever/SeverLog.java ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/sever/SeverReflect.java ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/sever/SeverStorage.java ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/sever/IdentitySweeper.java ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/sever/StaticContainerIsolator.java ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/sever/SeverScan.java ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/sever/SeverSurgery.java ^
 *   tools/SeverTestFixtures.java tools/SeverSelfTest.java
 * java -cp build/tools-test cn.autoforged.star_sword_mod_1785589476.sever.SeverSelfTest
 * </pre>
 *
 * <p>覆盖：受保护集合的公开 API 失效但底层手术有效；静态 List / Map / 数组的摘除与
 * "同类型空容器"替换；大 Map + 无关条目按 v1 约定跳过；共享 controller 的第二轮回补；
 * 断根后复查 hits=0（BIG 那条故意保留）；开关表读写与默认值。
 */
public final class SeverSelfTest {

    private static final List<String> LOG_LINES = new ArrayList<>();
    private static int failures;

    private static final SeverLog CAPTURE = new SeverLog() {
        @Override
        public void info(String message) {
            LOG_LINES.add("INFO " + message);
        }

        @Override
        public void warn(String message) {
            LOG_LINES.add("WARN " + message);
        }

        @Override
        public void error(String message) {
            LOG_LINES.add("ERROR " + message);
        }

        @Override
        public void hit(String message) {
            LOG_LINES.add("HIT " + message);
        }
    };

    private static final Class<?>[] CLASSES = {
            Roots.class,
            Handler.class,
            Controller.class,
            Boss.class,
            cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.ProtectedArrayList.class
    };

    private static final SeverOptions.Limits LIMITS =
            new SeverOptions.Limits(20_000, 200_000, 5_000, 5_000, 6, 200);

    private SeverSelfTest() {
    }

    public static void main(String[] args) {
        try {
            testOptions();
            testClassTokenResolution();
            testFinalRemovalResolution();
            testBlackholeContainers();
            testSeverClassSnapshot();
            testPlainList();
            testMapToHandlerToController();
            testArray();
            testProtectedList();
            testBigMapSkipped();
            testSharedController();
            testSeverClass();
        testSeverClassClearsOldContainer();
        testIdentitySweeper();
        testIdentitySweeperUnwrap();
        testStaticContainerIsolation();
        testRemoveDepthCompat();
            testNoCapability();
        } catch (Throwable t) {
            failures++;
            System.out.println("FAIL 自测抛出异常: " + t);
            t.printStackTrace(System.out);
        }

        if (!LOG_LINES.isEmpty() && failures > 0) {
            System.out.println("---- sever log ----");
            for (String line : LOG_LINES) {
                System.out.println(line);
            }
        }
        System.out.println(failures == 0 ? "SELFTEST OK" : failures + " FAILURE(S)");
        if (failures != 0) {
            System.exit(1);
        }
    }

    // ---------------------------------------------------------------- 开关表

    private static void testOptions() {
        check("总闸默认关闭", !SeverOptions.enabled(null));
        check("模式默认 sever", SeverOptions.mode(null) == SeverOptions.Mode.SEVER);
        check("移除实体默认开", SeverOptions.removeEntity(null));
        check("仅存活时默认开", SeverOptions.onlyWhenSurvives(null));
        check("Mode.parse(find)", SeverOptions.Mode.parse("find") == SeverOptions.Mode.FIND);
        check("Mode.parse(?)=sever", SeverOptions.Mode.parse("?") == SeverOptions.Mode.SEVER);

        SeverOptions.Limits limits = SeverOptions.limits();
        check("静态字段上限>0", limits.maxStaticFields > 0);
        check("节点上限>0", limits.maxNodes > 0);
        check("扫描预算>0", limits.scanBudgetMs > 0);
        check("深度>0", limits.maxDepth > 0);
        check("命中上限>0", limits.maxHits > 0);
        check("每 tick 扫描上限>=1", SeverOptions.maxScansPerTick() >= 1);
        check("describe 非空", SeverOptions.describe() != null && !SeverOptions.describe().isBlank());
        check("兜底 token 默认空", SeverOptions.fallbackClassTokens().length == 0);
        SeverOptions.setFallbackClassTokens(" A , B ,, ");
        String[] fallback = SeverOptions.fallbackClassTokens();
        check("兜底 token 逗号解析", fallback.length == 2
                && "A".equals(fallback[0]) && "B".equals(fallback[1]));
        SeverOptions.setFallbackClassTokens("");
        check("兜底 token 可清空", SeverOptions.fallbackClassTokens().length == 0);

        UUID player = UUID.randomUUID();
        check("按玩家默认回落 false", !SeverOptions.enabled(player));
        SeverOptions.setEnabled(player, true);
        check("按玩家开", SeverOptions.enabled(player));
        SeverOptions.setMode(player, SeverOptions.Mode.FIND);
        check("按玩家模式 FIND", SeverOptions.mode(player) == SeverOptions.Mode.FIND);
        SeverOptions.setRemoveEntity(player, false);
        check("按玩家移除实体关", !SeverOptions.removeEntity(player));
        SeverOptions.setOnlyWhenSurvives(player, false);
        check("按玩家仅存活时关", !SeverOptions.onlyWhenSurvives(player));
        check("severAllowed 在 FIND 下为 false", !SeverOptions.severAllowed(player));
        SeverOptions.setMode(player, SeverOptions.Mode.SEVER);
        check("severAllowed 在 SEVER 下为 true", SeverOptions.severAllowed(player));
        SeverOptions.clear(player);
        check("clear 后回落到默认 false", !SeverOptions.enabled(player));
        SeverOptions.clearAll();
    }

    // ---------------------------------------------------------------- 类名 token 解析（rootclass）

    /**
     * 用 2026-12-04 客户端实机的真实候选名做回归：token {@code MetapotentFlashfurLevel}
     * 同时命中 4 个 lambda + 3 个生成桥类 + 1 个真类，旧实现会因"多个候选"放弃（replaced=0）。
     */
    private static void testClassTokenResolution() {
        String real = "flashfur.omnimobs.entities.metapotent_flashfur.MetapotentFlashfurLevel";
        List<String> flashfurCandidates = List.of(
                "flashfur.omnimobs.entities.metapotent_flashfur.MetapotentFlashfurLevel$$Lambda$26074/0x000001fba8388000",
                "flashfur.omnimobs.entities.metapotent_flashfur.MetapotentFlashfurLevel$$Lambda$26073/0x000001fba834aa88",
                "flashfur.omnimobs.entities.metapotent_flashfur.MetapotentFlashfurLevel$$Lambda$26072/0x000001fba834a840",
                "flashfur.omnimobs.entities.metapotent_flashfur.MetapotentFlashfurLevel$$Lambda$26070/0x000001fba834a398",
                "flashfur.omnimobs.entities.metapotent_flashfur.__MetapotentFlashfurLevel_unloadLevel_Unload",
                "flashfur.omnimobs.entities.metapotent_flashfur.__MetapotentFlashfurLevel_tickMetapotentFlashfursEvent_ServerTickEvent",
                "flashfur.omnimobs.entities.metapotent_flashfur.__MetapotentFlashfurLevel_renderMetapotentFlashfursEvent_RenderLevelStageEvent",
                real);
        eq("token 简单名命中真类（不选 lambda）", real,
                SeverReflect.findClassNameByToken(flashfurCandidates, "MetapotentFlashfurLevel"));
        eq("token 全限定名精确命中", real,
                SeverReflect.findClassNameByToken(flashfurCandidates, real));
        eq("token 更短子串仍命中唯一正常类", real,
                SeverReflect.findClassNameByToken(flashfurCandidates, "MetapotentFlashfur"));
        eq("不同包同名类不猜", null, SeverReflect.findClassNameByToken(
                List.of("a.FooHandler", "b.FooHandler"), "FooHandler"));
        eq("唯一生成类候选兜底", "x.Y$$Lambda$1/0x1",
                SeverReflect.findClassNameByToken(List.of("x.Y$$Lambda$1/0x1"), "Y$$Lambda"));
        eq("无候选返回 null", null,
                SeverReflect.findClassNameByToken(flashfurCandidates, "NoSuchClassToken"));
        List<String> hints = SeverReflect.classNamesContaining(
                new Class<?>[]{cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures.class},
                "SeverTestFixtures", 5);
        check("提示列表能列出正常类", hints != null && hints.contains(
                "cn.autoforged.star_sword_mod_1785589476.severtest.SeverTestFixtures"));
    }

    // ---------------------------------------------------------------- final remove 方法解析

    /**
     * 回归"通用方法解析"：Entity 上 {@code void + RemovalReason + final} 的方法。
     * 夹具模拟：可覆写的 setRemoved 被掏空，final remove 不能覆盖。
     */
    private static void testFinalRemovalResolution() throws Exception {
        java.lang.reflect.Method fromBase = SeverReflect.findFinalRemovalMethod(
                FakeRemovalBase.class, FakeRemovalReason.class);
        check("final remove 解析成功", fromBase != null
                && java.lang.reflect.Modifier.isFinal(fromBase.getModifiers())
                && "remove".equals(fromBase.getName()));
        java.lang.reflect.Method fromChild = SeverReflect.findFinalRemovalMethod(
                FakeRemovalChild.class, FakeRemovalReason.class);
        check("子类仍解析到基类 final remove",
                fromChild != null && fromChild.getDeclaringClass() == FakeRemovalBase.class);
        check("错误 RemovalReason 类型不会误命中",
                SeverReflect.findFinalRemovalMethod(FakeRemovalBase.class, String.class) == null);
        java.lang.reflect.Method setRemovedFallback = SeverReflect.findFinalRemovalMethod(
                NonFinalRemovalHolder.class, FakeRemovalReason.class);
        check("final 缺失时按 setRemoved 名字兜底",
                setRemovedFallback != null && "setRemoved".equals(setRemovedFallback.getName()));
        check("完全没有移除方法签名时返回 null（回退手工移除）",
                SeverReflect.findFinalRemovalMethod(NoRemovalMethodHolder.class, FakeRemovalReason.class) == null);
        java.lang.reflect.Method named = SeverReflect.findFinalRemovalMethod(
                NonFinalRemoveNamedHolder.class, FakeRemovalReason.class);
        check("final 标记缺失时按方法名兜底（remove）",
                named != null && "remove".equals(named.getName())
                        && !java.lang.reflect.Modifier.isFinal(named.getModifiers()));
    }

    // ---------------------------------------------------------------- 黑洞容器（接口类型字段）

    /**
     * 验证 {@link ContainerMode#BLACKHOLE}：
     * 接口声明类型的静态容器换成"吞掉写入"的恒空容器（防重新 add 复活）；
     * 具体类字段（ArrayList）仍回退空容器；默认 EMPTY 时行为不变。
     */
    private static void testBlackholeContainers() {
        // ① 默认 EMPTY：接口字段清空后是真实空 ArrayList，add 能加回去
        InterfaceContainerHolder.reset();
        InterfaceContainerHolder.LIST.add("seed");
        SeverOptions.setContainerMode(ContainerMode.EMPTY);
        int emptyReplaced = SeverSurgery.severClass(InterfaceContainerHolder.class, true, CAPTURE);
        check("EMPTY 模式接口字段被替换", emptyReplaced >= 4);
        InterfaceContainerHolder.LIST.add("x");
        check("EMPTY 模式允许重新 add（这是黑洞要解决的复活）",
                InterfaceContainerHolder.LIST.size() == 1);

        // ② BLACKHOLE：add/put 被吞，size 恒 0
        InterfaceContainerHolder.reset();
        InterfaceContainerHolder.LIST.add("seed");
        SeverOptions.setContainerMode(ContainerMode.BLACKHOLE);
        try {
            int bhReplaced = SeverSurgery.severClass(InterfaceContainerHolder.class, true, CAPTURE);
            check("BLACKHOLE 模式替换接口字段数一致", bhReplaced == emptyReplaced);
            boolean listAdd = InterfaceContainerHolder.LIST.add("x");
            check("黑洞 List add 返回 true 但不生效",
                    listAdd && InterfaceContainerHolder.LIST.isEmpty()
                            && !InterfaceContainerHolder.LIST.contains("x"));
            check("黑洞 List iterator 为空",
                    !InterfaceContainerHolder.LIST.iterator().hasNext());
            check("黑洞 Set add 被吞",
                    InterfaceContainerHolder.SET.add("x") && InterfaceContainerHolder.SET.isEmpty());
            check("黑洞 Map put 被吞",
                    InterfaceContainerHolder.MAP.put("k", "v") == null
                            && InterfaceContainerHolder.MAP.isEmpty()
                            && !InterfaceContainerHolder.MAP.containsKey("k"));
        } finally {
            SeverOptions.setContainerMode(ContainerMode.EMPTY);
            InterfaceContainerHolder.reset();
        }

        // ③ 具体类字段（ArrayList / ProtectedArrayList）不在黑洞范围：仍回退空容器
        ConcreteContainerHolder.reset();
        ConcreteContainerHolder.ARRAY_LIST.add("seed");
        SeverOptions.setContainerMode(ContainerMode.BLACKHOLE);
        try {
            SeverSurgery.severClass(ConcreteContainerHolder.class, true, CAPTURE);
            ConcreteContainerHolder.ARRAY_LIST.add("x");
            check("具体类字段在 BLACKHOLE 下仍走空容器（add 可加回）",
                    ConcreteContainerHolder.ARRAY_LIST.size() == 1);
        } finally {
            SeverOptions.setContainerMode(ContainerMode.EMPTY);
            ConcreteContainerHolder.reset();
        }
    }

    // ---------------------------------------------------------------- rootclass 快照（清列表前抓元素）

    /**
     * 模拟 Flashfur：清静态列表前必须先快照元素，才能顺着元素引用去移除"代理实体"。
     * 离线用普通对象代替 Entity，只验证快照能抓到元素。
     */
    private static void testSeverClassSnapshot() {
        Object fakeProxy = new Object();
        Object fakeLevel = new Object();
        FlashfurLike flashfur = new FlashfurLike(fakeProxy, fakeLevel);
        FlashfurLevelLike.LIST.add(flashfur);
        FlashfurLevelLike.MAP.put("k", flashfur);

        java.util.List<Object> snapshot =
                SeverSurgery.snapshotStaticContainerElements(FlashfurLevelLike.class, 100);
        check("snapshot 抓到静态 List 元素", snapshot.contains(flashfur));
        check("snapshot 抓到静态 Map 元素", snapshot.size() >= 2);

        int replaced = SeverSurgery.severClass(FlashfurLevelLike.class, true, CAPTURE);
        check("severClass 替换了 2 个静态容器", replaced == 2);
        check("清空后 List 为空", FlashfurLevelLike.LIST.isEmpty());
        check("清空后 Map 为空", FlashfurLevelLike.MAP.isEmpty());
        check("removeOrphanEntities 默认开", SeverOptions.removeOrphanEntities());
        check("clearHolderPersistence 默认开", SeverOptions.clearHolderPersistence());
        check("autoHolderFallback 默认开", SeverOptions.autoHolderFallback());
        check("describe 含清孤儿实体口径", SeverOptions.describe().contains("清孤儿实体"));
    }

    // ---------------------------------------------------------------- 各容器路径

    /** 1) 普通静态 List 直接装目标：压缩摘除，保留无关元素。 */
    private static void testPlainList() {
        Boss target = new Boss("list-target");
        Roots.LIST.add(Roots.OTHER);
        Roots.LIST.add(target);

        SeverScan.Result result = scan(target);
        check("List: 找到命中", result.hits.size() >= 1);
        check("List: 命中根是 LIST", containsRoot(result, "#LIST"));

        int acted = SeverSurgery.sever(result, target, CAPTURE);
        check("List: 执行手术", acted > 0);
        check("List: 只剩无关元素", Roots.LIST.size() == 1);
        check("List: 保留的是无关元素", Roots.LIST.get(0) == Roots.OTHER);
        check("List: 断根后复查 hits=0", scan(target).hits.isEmpty());
    }

    /** 2) 静态 Map -> Handler -> List -> Controller -> Boss：整个小 Map 换成同类型空 Map。 */
    private static void testMapToHandlerToController() {
        Boss target = new Boss("map-target");
        Controller controller = new Controller(target);
        Handler handler = new Handler();
        handler.controllers.add(controller);
        Roots.MAP.put("overworld", handler);

        SeverScan.Result result = scan(target);
        check("Map: 找到命中", result.hits.size() >= 1);
        check("Map: 命中根是 MAP", containsRoot(result, "#MAP"));

        int acted = SeverSurgery.sever(result, target, CAPTURE);
        check("Map: 执行手术", acted > 0);
        check("Map: 静态字段被换成空 Map（不是 null）", Roots.MAP.isEmpty());
        check("Map: 字段仍是非 null（没有写成 null）", Roots.MAP != null);
        check("Map: 断根后复查 hits=0", scan(target).hits.isEmpty());
    }

    /** 3) 静态数组：重建更短的数组写回字段。 */
    private static void testArray() {
        Boss target = new Boss("array-target");
        Roots.ARRAY[0] = target;
        Roots.ARRAY[1] = Roots.OTHER;

        SeverScan.Result result = scan(target);
        check("Array: 找到命中", result.hits.size() >= 1);

        int acted = SeverSurgery.sever(result, target, CAPTURE);
        check("Array: 执行手术", acted > 0);
        check("Array: 重建后长度 1", Roots.ARRAY.length == 1);
        check("Array: 保留无关元素", Roots.ARRAY[0] == Roots.OTHER);
        check("Array: 断根后复查 hits=0", scan(target).hits.isEmpty());
    }

    /** 4) 受保护列表：公开 mutator 全是坏的，底层 elementData/size 手术仍有效。 */
    private static void testProtectedList() {
        Boss target = new Boss("protected-target");
        Roots.PROTECTED.seed(Roots.OTHER);
        Roots.PROTECTED.seed(target);

        // 先证明"保护"是真实存在的：所有 mutator 静默失败
        check("Protected: add 失败", !Roots.PROTECTED.add("x"));
        check("Protected: remove 失败", !Roots.PROTECTED.remove(target));
        check("Protected: size 仍为 2", Roots.PROTECTED.size() == 2);

        SeverScan.Result result = scan(target);
        check("Protected: 找到命中", result.hits.size() >= 1);

        int acted = SeverSurgery.sever(result, target, CAPTURE);
        check("Protected: 执行手术", acted > 0);
        check("Protected: 压缩后只剩无关元素", Roots.PROTECTED.size() == 1);
        check("Protected: 保留的是无关元素", Roots.PROTECTED.get(0) == Roots.OTHER);
        check("Protected: 断根后复查 hits=0", scan(target).hits.isEmpty());
    }

    /** 5) 大 Map（42 无关 + 1 相关）：v1 约定跳过，只报告。 */
    private static void testBigMapSkipped() {
        Boss target = new Boss("big-target");
        for (int i = 0; i < 42; i++) {
            Roots.BIG.put("unrelated-" + i, "value-" + i);
        }
        Roots.BIG.put("target", target);

        SeverScan.Result result = scan(target);
        check("BigMap: 找到命中", result.hits.size() >= 1);
        check("BigMap: 命中根是 BIG", containsRoot(result, "#BIG"));

        SeverSurgery.sever(result, target, CAPTURE);
        check("BigMap: 按 v1 约定跳过（size 不变）", Roots.BIG.size() == 43);
        check("BigMap: 目标相关条目仍在", Roots.BIG.containsValue(target));
        check("BigMap: 断根后复查仍只剩它", scan(target).hits.size() == 1);
    }

    /** 6) 两个静态容器共享同一个 controller：第二轮回补要能把两个根都摘掉。 */
    private static void testSharedController() {
        Boss target = new Boss("shared-target");
        Controller controller = new Controller(target);
        Roots.ALT_LIST.add(Roots.OTHER);
        Roots.ALT_LIST.add(controller);
        Roots.ALT_MAP.put("key", controller);

        SeverScan.Result result = scan(target);
        check("Shared: 找到 >=2 条命中", result.hits.size() >= 2);

        SeverSurgery.sever(result, target, CAPTURE);
        check("Shared: List 只剩无关元素", Roots.ALT_LIST.size() == 1);
        check("Shared: 保留的是无关元素", Roots.ALT_LIST.get(0) == Roots.OTHER);
        check("Shared: Map 被换成空 Map", Roots.ALT_MAP.isEmpty());
        check("Shared: 断根后复查 hits=0", scan(target).hits.isEmpty());
    }

    /** 7) severclass：按"持有类"把所有静态容器换成同类型空容器（Flashfur 兜底路径）。 */
    private static void testSeverClass() {
        int replaced = SeverSurgery.severClass(Roots.class, true, CAPTURE);
        System.out.println("severclass replaced=" + replaced);
        check("SeverClass: 有替换", replaced > 0);
        check("SeverClass: LIST 空", Roots.LIST.isEmpty());
        check("SeverClass: MAP 空", Roots.MAP.isEmpty());
        check("SeverClass: ARRAY 空", Roots.ARRAY.length == 0);
        check("SeverClass: PROTECTED 空", Roots.PROTECTED.isEmpty());
        check("SeverClass: BIG 空", Roots.BIG.isEmpty());
        check("SeverClass: ALT_LIST 空", Roots.ALT_LIST.isEmpty());
        check("SeverClass: ALT_MAP 空", Roots.ALT_MAP.isEmpty());
        // 只报告模式：不写（重建两个静态容器后验证）
        Roots.LIST.add("x");
        int fake = SeverSurgery.severClass(Roots.class, false, CAPTURE);
        check("SeverClass(FIND): 不写、replaced=0", fake == 0 && Roots.LIST.size() == 1);
        Roots.LIST.clear();
    }

    /** 7b) 换字段后旧容器必须就地清空（Flashfur"字段 size=0 但仍每 tick 重建"的回归）。 */
    private static void testSeverClassClearsOldContainer() {
        OldContainerHolder.reset();
        List<Object> oldList = OldContainerHolder.LIST;
        ProtectedArrayList oldProtected = OldContainerHolder.PROTECTED;
        int replaced = SeverSurgery.severClass(OldContainerHolder.class, true, CAPTURE);
        check("SeverClass(旧容器): 替换次数>=2", replaced >= 2);
        check("SeverClass(旧容器): 旧 List 就地清空（不是只换字段）", oldList.isEmpty());
        check("SeverClass(旧容器): 旧 ProtectedArrayList 就地清空（clear() 被保护也能清）",
                oldProtected.isEmpty());
    }

    /**
     * 7c) 通用身份清扫器（实体移除的新底层）：嵌套 byClass 的 List 要递归清、byClass 空 key 要删；
     * 被保护 ArrayList（remove() no-op）要能走 elementData/size 底层写删掉。
     */
    private static void testIdentitySweeper() {
        Object target = new Object();
        Map<Class<?>, List<Object>> byClass = new HashMap<>();
        byClass.put(Object.class, new ArrayList<>(List.of(target)));
        List<Object> allInstances = new ArrayList<>(List.of(target));
        SweeperFixture holder = new SweeperFixture(byClass, allInstances);

        int swept = IdentitySweeper.sweep(holder, target, 4, o -> false);
        check("IdentitySweeper: 嵌套 byClass/all 都命中（>=2）", swept >= 2);
        check("IdentitySweeper: all 列表已清空", allInstances.isEmpty());
        boolean classKeyGone = byClass.get(Object.class) == null || byClass.get(Object.class).isEmpty();
        check("IdentitySweeper: byClass 的 List 已清空/空 key 已删", classKeyGone);
        check("IdentitySweeper: contains=false", !IdentitySweeper.contains(holder, target, 4, o -> false));

        // 被保护 ArrayList：remove() 返回 false，必须走 elementData/size 底层写
        ProtectedArrayList protectedList = new ProtectedArrayList();
        protectedList.seed(target);
        int n = IdentitySweeper.sweep(protectedList, target, 2, o -> false);
        check("IdentitySweeper: 保护集合底层清空（remove() no-op 也能删）",
                n == 1 && protectedList.isEmpty());
    }

    /** 模拟 {@code EntitySection → ClassInstanceMultiMap} 的嵌套结构。 */
    private static final class SweeperFixture {
        final Map<Class<?>, List<Object>> byClass;
        final List<Object> allInstances;

        SweeperFixture(Map<Class<?>, List<Object>> byClass, List<Object> allInstances) {
            this.byClass = byClass;
            this.allInstances = allInstances;
        }
    }

    /**
     * 7e) 包装解包：Map value / Collection 元素不是目标本身、但内部字段引用目标 → 删该条目。
     * （对应 ChunkMap.entityMap 的 value 是 TrackedEntity{entity,...} 这类包装。）
     */
    private static void testIdentitySweeperUnwrap() {
        Object target = new Object();
        Map<String, Object> map = new HashMap<>();
        map.put("tracked", new Wrapper(target));
        List<Object> list = new ArrayList<>();
        list.add(new Wrapper(target));

        check("IdentitySweeper(解包): contains 能识别包装对象",
                IdentitySweeper.contains(map, target, 3, o -> false)
                        && IdentitySweeper.contains(list, target, 3, o -> false));
        int swept = IdentitySweeper.sweep(map, target, 3, o -> false)
                + IdentitySweeper.sweep(list, target, 3, o -> false);
        check("IdentitySweeper(解包): 包装条目被删（>=2）", swept >= 2);
        check("IdentitySweeper(解包): 删后不含目标",
                !IdentitySweeper.contains(map, target, 3, o -> false)
                        && !IdentitySweeper.contains(list, target, 3, o -> false));
    }

    /** 模拟 TrackedEntity 这种"包着实体的包装对象"。 */
    private static final class Wrapper {
        final Object value;

        Wrapper(Object value) {
            this.value = value;
        }
    }

    /**
     * 7f) L7 静态容器<b>身份隔离</b>的三档回归：
     * <ol>
     *   <li>整表相关 → 换空容器 + <b>旧容器就地清空</b>（O(1)，不复制）；</li>
     *   <li>混合表 → 过滤式重建（换新容器 + 保留无关条目 + 旧容器清空）；</li>
     *   <li>受保护容器（{@code add()} 是空操作）→ 探测失败 → <b>就地摘除</b>，不换字段、不丢附带条目。</li>
     * </ol>
     * 另外覆盖：Map 的"值是包装对象 / 目标作 key"、数组重建、NOT_FOUND 不动、黑洞模式吞后续写入。
     */
    private static void testStaticContainerIsolation() {
        Boss target = new Boss("iso-target");
        Boss otherBoss = new Boss("iso-other");
        Object plain = "plain";
        FlashfurLike wrapper = new FlashfurLike(target, "level");

        // ① 全表相关（目标 + 引用目标的包装对象）→ CLEAR_SWAP
        ModRegistryLike.reset();
        ModRegistryLike.ONLY_TARGET.add(target);
        ModRegistryLike.ONLY_TARGET.add(wrapper);
        List<Object> oldOnly = ModRegistryLike.ONLY_TARGET;
        StaticContainerIsolator.Result r = isolate("ONLY_TARGET", target);
        check("L7隔离: 全表相关走换空(CLEAR_SWAP)",
                r.outcome == StaticContainerIsolator.Outcome.CLEAR_SWAP);
        check("L7隔离: 字段已换成新容器且为空",
                ModRegistryLike.ONLY_TARGET != oldOnly && ModRegistryLike.ONLY_TARGET.isEmpty());
        check("L7隔离: 旧容器就地清空(oldSizeAfter=0)",
                oldOnly.isEmpty() && r.oldSizeAfter == 0);
        check("L7隔离: 换空后回读 contains=false",
                !StaticContainerIsolator.contains(field("ONLY_TARGET"), target, 2, o -> false));

        // ② 混合表 → FILTER_REBUILD：保留无关条目、清掉目标/包装条目、旧容器清空
        ModRegistryLike.reset();
        ModRegistryLike.LIVE.add(plain);
        ModRegistryLike.LIVE.add(target);
        ModRegistryLike.LIVE.add(wrapper);
        ModRegistryLike.LIVE.add(otherBoss);
        List<Object> oldLive = ModRegistryLike.LIVE;
        r = isolate("LIVE", target);
        check("L7隔离: 混合表走过滤重建(FILTER_REBUILD)",
                r.outcome == StaticContainerIsolator.Outcome.FILTER_REBUILD);
        check("L7隔离: 无关条目全部保留",
                ModRegistryLike.LIVE.size() == 2
                        && ModRegistryLike.LIVE.get(0) == plain
                        && ModRegistryLike.LIVE.get(1) == otherBoss);
        check("L7隔离: 目标与包装条目已清掉",
                !ModRegistryLike.LIVE.contains(target) && !ModRegistryLike.LIVE.contains(wrapper));
        check("L7隔离: 字段换成新容器、旧容器清空",
                ModRegistryLike.LIVE != oldLive && oldLive.isEmpty() && r.oldSizeAfter == 0);

        // ③ Map：值是包装对象 / 目标作 key → 两种都清；无关条目保留
        ModRegistryLike.reset();
        ModRegistryLike.BY_KEY.put("keep", plain);
        ModRegistryLike.BY_KEY.put("drop-wrapper", wrapper);
        ModRegistryLike.BY_ENTITY_KEY.put(target, "owned");
        ModRegistryLike.BY_ENTITY_KEY.put("keep-key", otherBoss);
        r = isolate("BY_KEY", target);
        check("L7隔离(Map): 混合 Map 走过滤重建",
                r.outcome == StaticContainerIsolator.Outcome.FILTER_REBUILD);
        check("L7隔离(Map): 只保留无关 key",
                ModRegistryLike.BY_KEY.size() == 1
                        && ModRegistryLike.BY_KEY.get("keep") == plain);
        StaticContainerIsolator.Result byKey = isolate("BY_ENTITY_KEY", target);
        check("L7隔离(Map): 目标是 key 的条目也被清",
                byKey.related == 1 && ModRegistryLike.BY_ENTITY_KEY.size() == 1
                        && ModRegistryLike.BY_ENTITY_KEY.get("keep-key") == otherBoss);

        // ④ 受保护容器：add() 被重写成空操作 → 不能重建（会静默丢条目）→ 就地摘除
        ModRegistryLike.reset();
        ModRegistryLike.PROTECTED.seed(plain);
        ModRegistryLike.PROTECTED.seed(target);
        ProtectedArrayList oldProtected = ModRegistryLike.PROTECTED;
        r = isolate("PROTECTED", target);
        check("L7隔离(受保护): 退化为就地摘除(INPLACE)",
                r.outcome == StaticContainerIsolator.Outcome.INPLACE);
        check("L7隔离(受保护): 不换字段（同一个受保护容器）",
                ModRegistryLike.PROTECTED == oldProtected);
        check("L7隔离(受保护): 目标已摘、无关元素保留",
                ModRegistryLike.PROTECTED.size() == 1
                        && ModRegistryLike.PROTECTED.get(0) == plain);

        // ⑤ 数组：重建更短数组，旧数组相关槽位置 null
        ModRegistryLike.reset();
        Object[] oldArray = ModRegistryLike.ARRAY;
        ModRegistryLike.ARRAY[0] = plain;
        ModRegistryLike.ARRAY[1] = target;
        ModRegistryLike.ARRAY[2] = wrapper;
        ModRegistryLike.ARRAY[3] = otherBoss;
        r = isolate("ARRAY", target);
        check("L7隔离(数组): ARRAY_REBUILD",
                r.outcome == StaticContainerIsolator.Outcome.ARRAY_REBUILD);
        check("L7隔离(数组): 新数组只保留无关项",
                ModRegistryLike.ARRAY.length == 2
                        && ModRegistryLike.ARRAY[0] == plain
                        && ModRegistryLike.ARRAY[1] == otherBoss);
        check("L7隔离(数组): 旧数组相关槽位已置 null",
                oldArray[1] == null && oldArray[2] == null);

        // ⑥ 嵌套容器（Map<K, List<Entity>>）：条目保留，只清内层引用（不换容器，避免丢条目）
        ModRegistryLike.reset();
        ModRegistryLike.NESTED.put("keep-key", new ArrayList<>(List.of(plain, target)));
        Map<String, List<Object>> nestedMap = ModRegistryLike.NESTED;
        r = isolate("NESTED", target);
        check("L7隔离(嵌套): 走就地清理而不是换容器",
                r.outcome == StaticContainerIsolator.Outcome.INPLACE);
        check("L7隔离(嵌套): 条目本身保留",
                ModRegistryLike.NESTED == nestedMap && nestedMap.size() == 1);
        check("L7隔离(嵌套): 内层列表里的目标已清、无关元素保留",
                nestedMap.get("keep-key").size() == 1
                        && nestedMap.get("keep-key").get(0) == plain);

        // ⑦ 与目标无关 → NOT_FOUND，什么都不动
        ModRegistryLike.reset();
        ModRegistryLike.LIVE.add(plain);
        List<Object> untouched = ModRegistryLike.LIVE;
        r = isolate("LIVE", new Boss("stranger"));
        check("L7隔离: 无关目标返回 NOT_FOUND",
                r.outcome == StaticContainerIsolator.Outcome.NOT_FOUND);
        check("L7隔离: NOT_FOUND 时字段与容器都没变",
                ModRegistryLike.LIVE == untouched && ModRegistryLike.LIVE.size() == 1);

        // ⑧ 黑洞模式：接口字段 + 全表相关 → 换 sink，后续 add 被吞（不会复活）
        ModRegistryLike.reset();
        ModRegistryLike.ONLY_TARGET.add(target);
        SeverOptions.setContainerMode(ContainerMode.BLACKHOLE);
        try {
            r = isolate("ONLY_TARGET", target);
            check("L7隔离(黑洞): 全表相关走换空",
                    r.outcome == StaticContainerIsolator.Outcome.CLEAR_SWAP);
            boolean added = ModRegistryLike.ONLY_TARGET.add("reborn");
            check("L7隔离(黑洞): 换上的容器吞掉后续 add（不会复活）",
                    added && ModRegistryLike.ONLY_TARGET.isEmpty());
        } finally {
            SeverOptions.setContainerMode(ContainerMode.EMPTY);
            ModRegistryLike.reset();
        }
    }

    private static StaticContainerIsolator.Result isolate(String fieldName, Object target) {
        return StaticContainerIsolator.isolate(field(fieldName), target, 2, o -> false);
    }

    private static java.lang.reflect.Field field(String fieldName) {
        try {
            java.lang.reflect.Field f = ModRegistryLike.class.getDeclaredField(fieldName);
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            throw new IllegalStateException("取夹具字段失败: " + fieldName, t);
        }
    }

    /** 7d) 移除深度只有两档；旧 HARD（编码 1）/旧 LIST（编码 2）都兼容映射到 LIST。 */
    private static void testRemoveDepthCompat() {
        check("RemoveDepth: 0=vanilla", RemoveDepth.fromCode(0) == RemoveDepth.VANILLA);
        check("RemoveDepth: 1(旧HARD)=list", RemoveDepth.fromCode(1) == RemoveDepth.LIST);
        check("RemoveDepth: 2(旧LIST)=list", RemoveDepth.fromCode(2) == RemoveDepth.LIST);
        check("RemoveDepth: parse(hard)=list", RemoveDepth.parse("hard") == RemoveDepth.LIST);
        check("RemoveDepth: parse(vanilla)=vanilla", RemoveDepth.parse("vanilla") == RemoveDepth.VANILLA);
        check("RemoveDepth: 面板只有 0..1", RemoveDepth.minCode() == 0 && RemoveDepth.maxCode() == 1);
    }

    /** 8) 没有运行期类枚举能力时：不抛异常、hits=0。 */
    private static void testNoCapability() {
        Boss target = new Boss("no-classes");
        SeverScan.Result result = SeverScan.scan(target, new Class<?>[0],
                new SeverOptions.Limits(1000, 1000, 100, 100, 3, 10), CAPTURE);
        check("NoCapability: 不抛异常且 hits=0", result.hits.isEmpty());
    }

    // ---------------------------------------------------------------- 工具

    private static SeverScan.Result scan(Boss target) {
        return SeverScan.scan(target, CLASSES, LIMITS, CAPTURE);
    }

    private static boolean containsRoot(SeverScan.Result result, String fieldName) {
        for (SeverScan.Hit hit : result.hits) {
            if (hit.rootDesc.contains(fieldName)) {
                return true;
            }
        }
        return false;
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            System.out.println("PASS " + name);
        } else {
            failures++;
            System.out.println("FAIL " + name);
        }
    }

    private static void eq(String name, String expected, String actual) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        check(name + (ok ? "" : "（期望=" + expected + " 实际=" + actual + "）"), ok);
    }
}
