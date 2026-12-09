package cn.autoforged.star_sword_mod_1785589476.severtest;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 断根离线自测的夹具（<b>纯 JDK，不依赖 Minecraft</b>）。
 *
 * <p>包名故意<b>不以 {@code ...sever.} 开头</b>：{@link cn.autoforged.star_sword_mod_1785589476.sever.SeverScan}
 * 的 {@code priority} 会跳过断根模块自己的包，夹具放在 {@code ...severtest} 才不会被跳过。
 *
 * <p>每个 {@code ROOT_*} 静态容器对应一种手术路径，自测里用<b>各自独立的目标对象</b>逐个验证，
 * 避免"多个根同时指向同一个目标"导致谁先被 BFS 访问不确定。
 */
public final class SeverTestFixtures {

    private SeverTestFixtures() {
    }

    /** 目标"本体"（模拟 controller 持有的实体代理）。 */
    public static final class Boss {
        public final String id;

        public Boss(String id) {
            this.id = id;
        }

        @Override
        public String toString() {
            return "Boss(" + id + ")";
        }
    }

    /** 中间对象：持有目标（模拟 TesseractBeastController.proxyEntity）。 */
    public static final class Controller {
        public final Boss boss;

        public Controller(Boss boss) {
            this.boss = boss;
        }
    }

    /** 中间对象：持有 controller 列表（模拟 TesseractBeastHandler）。 */
    public static final class Handler {
        public final List<Object> controllers = new ArrayList<>();
    }

    /**
     * 同构"受保护集合"：所有 mutator 都静默失败（不抛异常、不改 size）。
     * 但 {@code ArrayList} 的 {@code elementData/size} 字段没有被保护 —— 断根手术正是从这里下手。
     */
    public static final class ProtectedArrayList extends ArrayList<Object> {
        /** 绕过受保护的方法，直接走父类 add —— 只给测试夹具准备初始内容用。 */
        public void seed(Object o) {
            super.add(o);
        }

        @Override
        public boolean add(Object o) {
            return false;
        }

        @Override
        public void add(int index, Object element) {
        }

        @Override
        public boolean remove(Object o) {
            return false;
        }

        @Override
        public Object remove(int index) {
            return null;
        }

        @Override
        public void clear() {
        }

        @Override
        public boolean removeIf(Predicate<? super Object> filter) {
            return false;
        }

        @Override
        public Object set(int index, Object element) {
            return null;
        }
    }

    /** 静态根容器（模拟模组的静态持有者类）。 */
    public static final class Roots {

        /** 1) 普通静态 List 直接装目标。 */
        public static final List<Object> LIST = new ArrayList<>();

        /** 2) 静态 Map -> Handler -> List -> Controller -> Boss（"本体外置"的典型形状）。 */
        public static final Map<String, Handler> MAP = new LinkedHashMap<>();

        /** 3) 静态数组。 */
        public static final Object[] ARRAY = new Object[2];

        /** 4) 受保护列表（方法被重写，底层存储没保护）。 */
        public static final ProtectedArrayList PROTECTED = new ProtectedArrayList();

        /** 5) 大 Map：42 条无关 + 1 条目标相关（验证 v1 "size>32 且混合条目跳过"）。 */
        public static final Map<String, Object> BIG = new LinkedHashMap<>();

        /** 6) 两个静态容器共享同一个 controller（验证第二轮回补会把两个根都摘掉）。 */
        public static final List<Object> ALT_LIST = new ArrayList<>();
        public static final Map<String, Object> ALT_MAP = new LinkedHashMap<>();

        /** 与目标无关的对象（用来验证"只摘目标那一条，其他保留"）。 */
        public static final Object OTHER = "unrelated";

        private Roots() {
        }
    }

    /**
     * 模拟 Flashfur 的持有类：静态容器 + 元素里再持有"代理"引用。
     * 用于验证 {@code SeverSurgery.snapshotStaticContainerElements} 能把元素抓出来（离线不造真 Entity）。
     */
    public static final class FlashfurLevelLike {
        public static final List<Object> LIST = new ArrayList<>();
        public static final Map<String, Object> MAP = new LinkedHashMap<>();

        private FlashfurLevelLike() {
        }
    }

    /** 模拟"元素里持有代理实体引用"的载体（离线用普通对象代替 Entity）。 */
    public static final class FlashfurLike {
        public final Object proxy;
        public final Object level;

        public FlashfurLike(Object proxy, Object level) {
            this.proxy = proxy;
            this.level = level;
        }
    }

    /** 模拟 {@code Entity$RemovalReason}（离线测 "void + RemovalReason + final" 方法解析）。 */
    public enum FakeRemovalReason {
        KILLED
    }

    /** 模拟 Entity 上的两个方法：final 的 remove（真删除）与可覆写的 setRemoved。 */
    public static class FakeRemovalBase {
        public final void remove(FakeRemovalReason reason) {
        }

        public void setRemoved(FakeRemovalReason reason) {
        }
    }

    /** 模拟 Flashfur 代理：把可覆写的 setRemoved 掏空成空方法，final remove 不能覆盖。 */
    public static final class FakeRemovalChild extends FakeRemovalBase {
        @Override
        public void setRemoved(FakeRemovalReason reason) {
            // 空实现：模拟 remove 防御
        }
    }

    /** 只有可覆写的 setRemoved（没有 final）：按名字兜底应能解析到它。 */
    public static final class NonFinalRemovalHolder {
        public void setRemoved(FakeRemovalReason reason) {
        }
    }

    /** 没有任何移除方法签名：解析应返回 null，让调用方回退。 */
    public static final class NoRemovalMethodHolder {
        public void other(FakeRemovalReason reason) {
        }
    }

    /** 没有 final 标记、但方法名是 remove：解析应走"按名字兜底"（兼容 coremod/mixin 改 final）。 */
    public static final class NonFinalRemoveNamedHolder {
        public void remove(FakeRemovalReason reason) {
        }
    }

    /** 具体类静态容器夹具：字段声明成 ArrayList/LinkedHashMap（黑洞模式不应替换成 sink）。 */
    public static final class ConcreteContainerHolder {
        public static ArrayList<Object> ARRAY_LIST = new ArrayList<>();
        public static LinkedHashMap<String, Object> LINKED_MAP = new LinkedHashMap<>();

        public static void reset() {
            ARRAY_LIST = new ArrayList<>();
            LINKED_MAP = new LinkedHashMap<>();
        }

        private ConcreteContainerHolder() {
        }
    }

    /**
     * 接口类型静态容器夹具：用于验证"黑洞容器"只替换接口声明类型的字段。
     * （具体类字段如 {@code ArrayList} 不在替换范围内，应回退空容器。）
     */
    public static final class InterfaceContainerHolder {
        public static List<Object> LIST = new ArrayList<>();
        public static Collection<Object> COLLECTION = new ArrayList<>();
        public static Set<Object> SET = new LinkedHashSet<>();
        public static Map<String, Object> MAP = new LinkedHashMap<>();

        public static void reset() {
            LIST = new ArrayList<>();
            COLLECTION = new ArrayList<>();
            SET = new LinkedHashSet<>();
            MAP = new LinkedHashMap<>();
        }

        private InterfaceContainerHolder() {
        }
    }

    /**
     * 模拟"目标模组自己的静态注册表"：用于验证 L7 的<b>身份隔离</b>三档
     * （换空容器 / 过滤式重建 / 保护容器退化为就地摘除）。
     *
     * <p>字段故意覆盖几种声明方式：接口 {@code List/Map}、具体 {@code ProtectedArrayList}、数组，
     * 以便同时验证"黑洞只对接口字段生效""受保护容器写不进去时不能重建"这些边界。
     */
    public static final class ModRegistryLike {
        /** 混合表：目标 + 无关条目（验证过滤式重建保留无关条目）。 */
        public static List<Object> LIVE = new ArrayList<>();
        /** 全表都相关（验证换空容器 + 旧容器就地清空）。 */
        public static List<Object> ONLY_TARGET = new ArrayList<>();
        /** 混合 Map：value 是引用目标的包装对象。 */
        public static Map<String, Object> BY_KEY = new LinkedHashMap<>();
        /** 混合 Map：目标作为 key（验证 key 身份命中）。 */
        public static Map<Object, Object> BY_ENTITY_KEY = new LinkedHashMap<>();
        /** 受保护容器：{@code add} 是空操作，重建会静默丢条目 → 必须退化为就地摘除。 */
        public static ProtectedArrayList PROTECTED = new ProtectedArrayList();
        /** 数组：重建更短数组 + 旧数组相关槽位置 null。 */
        public static Object[] ARRAY = new Object[4];
        /** 嵌套容器：Map<String, List<Object>>（条目本身要保留，只清内层引用）。 */
        public static Map<String, List<Object>> NESTED = new LinkedHashMap<>();
        /** 与目标无关的静态容器（验证 NOT_FOUND 时什么都不动）。 */
        public static List<Object> ABSENT = new ArrayList<>();

        public static void reset() {
            LIVE = new ArrayList<>();
            ONLY_TARGET = new ArrayList<>();
            BY_KEY = new LinkedHashMap<>();
            BY_ENTITY_KEY = new LinkedHashMap<>();
            PROTECTED = new ProtectedArrayList();
            ARRAY = new Object[4];
            NESTED = new LinkedHashMap<>();
            ABSENT = new ArrayList<>();
        }

        private ModRegistryLike() {
        }
    }

    /**
     * 模拟 Flashfur 的静态列表夹具：验证"静态字段被换成新空容器之后，**旧容器也必须就地清空**"。
     *
     * <p>背景（2026-12-06 实机）：只换字段时，旧 {@code ProtectedArrayList} 仍被 tick/渲染循环引用，
     * 表现是"字段 size=0 但 Boss 每 tick 重建代理实体"。{@code ProtectedArrayList.clear()} 在夹具里
     * 是 no-op，所以必须走 {@code elementData/size} 底层写才能清掉。
     */
    public static final class OldContainerHolder {
        public static ProtectedArrayList PROTECTED = new ProtectedArrayList();
        public static List<Object> LIST = new ArrayList<>();

        public static void reset() {
            PROTECTED = new ProtectedArrayList();
            PROTECTED.seed("seed");
            LIST = new ArrayList<>();
            LIST.add("seed");
        }

        private OldContainerHolder() {
        }
    }
}
