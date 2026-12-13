import cn.autoforged.star_sword_mod_1785589476.hijack.authority.DataItemNullGuard;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bug 1（absorption value==null → Player.getAbsorptionAmount NPE）的离线回归。
 *
 * <p>覆盖三层：
 * <ol>
 *   <li>{@link DataItemNullGuard} 的纯判据：null / 非 Float / 缺失 accessor / 安装后断言 /
 *       修复默认值 / 每轮与会话预算 / 栈帧抓取；</li>
 *   <li><b>生产类</b> {@code SanitizedFloatItemProxy} 的真实字节码（用最小 Minecraft stub 现场编译
 *       生产源码）：构造拒绝 null（值或 accessor）、getValue 出口把 null 收敛为 0、restore 写回 delegate；</li>
 *   <li>并发压测：N 线程 set/get + 反复 install/restore + 直写字段 null，
 *       断言任何一次读到的 getValue 都不是 null、不抛 NPE。</li>
 * </ol>
 *
 * <p><b>测试缝说明（不要把它说成真机）</b>：
 * <ul>
 *   <li>生产类：{@link DataItemNullGuard} 直接来自 {@code build/classes/java/main}；
 *       {@code SanitizedFloatItemProxy} 从 {@code src/main/java} 现场编译，依赖的
 *       {@code SynchedEntityData}/{@code DataItem}/{@code EntityDataAccessor}/{@code LivingEntity}
 *       是<b>最小 stub</b>（字段/方法签名与 1.20.1 同形，但不是 Minecraft 对象）；</li>
 *   <li>{@link Slot}/{@link SlotTable} 是<b>同算法测试缝</b>：把安装前拒绝、装后断言回滚、
 *       40t 巡逻修复（含 item 缺失补项）和预算按生产代码的判断顺序复跑，用于证明判据分支；
 *       它们不是生产安装器，也没有真实 {@code SynchedEntityData} 的写锁；</li>
 *   <li>真机死亡→复活→重进链路另见
 *       {@code _research/04-证据/logs/2026-12-13-dispatch与打包.md}；本轮<b>未跑</b>就不写通过。</li>
 * </ul>
 *
 * <pre>
 * gradlew compileJava --offline -x createMinecraftArtifacts
 * javac -encoding UTF-8 -cp build/classes/java/main -d build/tools-test tools/DataItemNullTest.java
 * java -cp "build/tools-test;build/classes/java/main" DataItemNullTest
 * </pre>
 */
public final class DataItemNullTest {

    private static int checks;
    private static int failures;

    private DataItemNullTest() {
    }

    public static void main(String[] args) throws Exception {
        policyChecks();
        slotChecks();
        ProxyHarness harness = ProxyHarness.compileAndLoad();
        proxyChecks(harness);
        concurrencyStress(harness);

        System.out.println("DataItemNullTest: " + checks + " checks, " + failures + " failure(s)");
        if (failures > 0) {
            System.exit(1);
        }
        System.out.println("DATA ITEM NULL TEST OK (" + checks + " checks)");
    }

    private static void policyChecks() {
        check("Float is wrappable", DataItemNullGuard.wrappable(1.0F));
        check("null is not wrappable", !DataItemNullGuard.wrappable(null));
        check("Double is not wrappable", !DataItemNullGuard.wrappable(1.0D));
        check("null item is broken", DataItemNullGuard.broken(null, 1.0F));
        check("null value is broken", DataItemNullGuard.broken(new Object(), null));
        check("valid slot is not broken", !DataItemNullGuard.broken(new Object(), 1.0F));
        check("absorption repair default is 0",
                DataItemNullGuard.repairDefault(41, 41) == 0.0F);
        check("health repair default is not 0 (0 means death)",
                DataItemNullGuard.repairDefault(14, 41) > 0.0F);
        check("post-install rejects null item",
                !DataItemNullGuard.postInstallOk(null, 1.0F));
        check("post-install rejects null value",
                !DataItemNullGuard.postInstallOk(new Object(), null));
        check("post-install accepts Float",
                DataItemNullGuard.postInstallOk(new Object(), 0.0F));

        check("skip: missing original -> missing-item",
                "missing-item".equals(DataItemNullGuard.skipReason(null, new Object(), 1.0F)));
        check("skip: missing accessor -> missing-accessor",
                "missing-accessor".equals(DataItemNullGuard.skipReason(new Object(), null, 1.0F)));
        check("skip: null value -> non-float",
                "non-float".equals(DataItemNullGuard.skipReason(new Object(), new Object(), null)));
        check("skip: String value -> non-float",
                "non-float".equals(DataItemNullGuard.skipReason(new Object(), new Object(), "oops")));
        check("valid slot wrappable via three-field precheck",
                DataItemNullGuard.wrappable(new Object(), new Object(), 1.0F));
        check("missing accessor not wrappable",
                !DataItemNullGuard.wrappable(new Object(), null, 1.0F));

        DataItemNullGuard.Budget budget = new DataItemNullGuard.Budget(2);
        check("budget first take", budget.take());
        check("budget second take", budget.take());
        check("budget exhausted", !budget.take());
        check("budget zero never takes", !new DataItemNullGuard.Budget(0).take());

        DataItemNullGuard.SessionBudget session = new DataItemNullGuard.SessionBudget(2);
        check("session budget first take", session.tryTake());
        check("session budget second take", session.tryTake());
        check("session budget exhausted", !session.tryTake());
        check("session budget used", session.used() == 2);
        session.reset();
        check("session budget reset", session.tryTake() && session.used() == 1);
        check("session budget zero never takes",
                !new DataItemNullGuard.SessionBudget(0).tryTake());

        check("dataprobe debug defaults on", DataItemNullGuard.debugEnabled());
        String stack = DataItemNullGuard.stack(6);
        check("stack capture non-empty", !stack.isEmpty());
        check("stack capture bounded to 6 frames",
                stack.split(" <- ", -1).length <= 6);
    }

    /**
     * 槽位模型：把安装/回滚/巡逻的判断按生产代码同口径跑一遍，证明 null 不会进入"已安装"状态。
     * 这不是 Minecraft 对象，失败时能精确定位是哪一个判断漏了。
     */
    private static void slotChecks() {
        Slot nullSlot = new Slot(null, null);
        check("install rejects null original", !nullSlot.install(null));
        check("rejected install leaves slot untouched", nullSlot.item == null && nullSlot.value == null);

        Slot nonFloatSlot = new Slot("item", "not-a-float");
        check("install rejects non-float", !nonFloatSlot.install(null));
        check("rejected non-float keeps original item", "item".equals(nonFloatSlot.item));

        Slot rollbackSlot = new Slot("item", 5.0F);
        check("post-assert detects missing item", !rollbackSlot.install(value -> null));
        check("rollback restores original item", "item".equals(rollbackSlot.item));
        check("rollback restores original value", Float.valueOf(5.0F).equals(rollbackSlot.value));

        Slot patrolSlot = new Slot("bare-item", null);
        DataItemNullGuard.Budget budget = new DataItemNullGuard.Budget(4);
        check("patrol sees null", DataItemNullGuard.broken(patrolSlot.item, patrolSlot.value));
        check("patrol has budget", budget.take());
        patrolSlot.repair(0.0F);
        check("patrol repairs null to 0", Float.valueOf(0.0F).equals(patrolSlot.value));
        check("patrol no longer broken",
                !DataItemNullGuard.broken(patrolSlot.item, patrolSlot.value));

        Slot missingSlot = new Slot(null, null);
        check("missing item is repaired", missingSlot.repair(0.0F));
        check("missing item gets a non-null value", missingSlot.value != null);

        // 同算法巡逻表：item 缺失补项、null 修 0、健康槽位不动、每轮/每会话预算。
        SlotTable table = new SlotTable();
        table.put(41, null, null);
        table.put(14, "bare-health", null);
        table.put(20, "healthy", 1.0F);
        DataItemNullGuard.Budget round = new DataItemNullGuard.Budget(4);
        DataItemNullGuard.SessionBudget session = new DataItemNullGuard.SessionBudget(256);
        int repaired = table.patrol(Set.of(41, 14, 20), 41, round, session);
        check("table patrol repairs two broken slots", repaired == 2);
        check("table patrol rebuilds missing item", table.items.get(41) != null);
        check("table patrol repairs missing absorption to 0",
                Float.valueOf(0.0F).equals(table.values.get(41)));
        check("table patrol repairs health null to 1",
                Float.valueOf(1.0F).equals(table.values.get(14)));
        check("table patrol leaves healthy slot untouched",
                "healthy".equals(table.items.get(20))
                        && Float.valueOf(1.0F).equals(table.values.get(20)));
        check("table patrol consumes session budget", session.used() == 2);

        SlotTable many = new SlotTable();
        for (int i = 0; i < 6; i++) {
            many.put(i, null, null);
        }
        DataItemNullGuard.Budget smallRound = new DataItemNullGuard.Budget(4);
        DataItemNullGuard.SessionBudget bigSession = new DataItemNullGuard.SessionBudget(256);
        int perRound = many.patrol(Set.of(0, 1, 2, 3, 4, 5), 41, smallRound, bigSession);
        check("per-round budget caps repairs at 4", perRound == 4);
        check("per-round budget exhausted", smallRound.remaining() == 0);
        check("per-round budget consumes 4 session slots", bigSession.used() == 4);

        SlotTable overSession = new SlotTable();
        for (int i = 0; i < 3; i++) {
            overSession.put(i, null, null);
        }
        DataItemNullGuard.SessionBudget tinySession = new DataItemNullGuard.SessionBudget(2);
        int capped = overSession.patrol(Set.of(0, 1, 2), 41,
                new DataItemNullGuard.Budget(4), tinySession);
        check("session budget caps repairs at 2", capped == 2);
        check("session budget exhausted after cap", tinySession.exhausted());
    }

    private static void proxyChecks(ProxyHarness h) throws Exception {
        Object accessor = h.newAccessor();
        Object valid = h.newItem(accessor, 5.0F);
        Object living = h.newLiving();

        Object proxy = h.newProxy(living, valid);
        check("proxy constructed from Float", proxy != null);
        check("proxy getValue keeps 5", Float.valueOf(5.0F).equals(h.getValue(proxy)));

        Object nullItem = h.newItem(accessor, null);
        boolean rejected = false;
        try {
            h.newProxy(living, nullItem);
        } catch (InvocationTargetException e) {
            rejected = e.getCause() instanceof IllegalArgumentException;
        }
        check("proxy constructor rejects null value", rejected);

        Object nonFloat = h.newItem(accessor, "oops");
        rejected = false;
        try {
            h.newProxy(living, nonFloat);
        } catch (InvocationTargetException e) {
            rejected = e.getCause() instanceof IllegalArgumentException;
        }
        check("proxy constructor rejects non-Float value", rejected);

        rejected = false;
        try {
            h.newProxy(living, null);
        } catch (InvocationTargetException e) {
            rejected = e.getCause() instanceof IllegalArgumentException;
        }
        check("proxy constructor rejects null original item", rejected);

        Object nullAccessor = h.newItem(null, 5.0F);
        rejected = false;
        try {
            h.newProxy(living, nullAccessor);
        } catch (InvocationTargetException e) {
            rejected = e.getCause() instanceof IllegalArgumentException;
        }
        check("proxy constructor rejects null accessor", rejected);

        h.setFieldValue(proxy, null);
        Object afterNull = h.getValue(proxy);
        check("proxy getValue never returns null", afterNull != null);
        check("proxy getValue repairs null to 0",
                Float.valueOf(0.0F).equals(afterNull));

        h.setValue(proxy, Float.NaN);
        check("proxy sanitizes NaN to 0", Float.valueOf(0.0F).equals(h.getValue(proxy)));
        h.setValue(proxy, -3.0F);
        check("proxy sanitizes negative to 0", Float.valueOf(0.0F).equals(h.getValue(proxy)));
        h.setValue(proxy, 4096.0F);
        check("proxy caps huge value", Float.valueOf(1024.0F).equals(h.getValue(proxy)));

        h.setValue(proxy, 9.0F);
        Object restored = h.restore(proxy);
        check("restore returns original delegate", restored == valid);
        check("restore writes current value into delegate",
                Float.valueOf(9.0F).equals(h.getValue(valid)));

        h.setFieldValue(proxy, null);
        h.restore(proxy);
        check("restore after null writes legal value",
                h.getValue(valid) != null);
    }

    private static void concurrencyStress(ProxyHarness h) throws Exception {
        Object accessor = h.newAccessor();
        Object valid = h.newItem(accessor, 1.0F);
        Object living = h.newLiving();
        AtomicReference<Object> proxyRef = new AtomicReference<>(h.newProxy(living, valid));

        int threads = 8;
        int iterations = 20_000;
        AtomicBoolean failed = new AtomicBoolean();
        AtomicReference<String> failure = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int index = i;
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    for (int n = 0; n < iterations; n++) {
                        Object proxy = proxyRef.get();
                        if (index == 0 && n % 500 == 0) {
                            // 反复 install/restore：与读线程并发，模拟换装窗口。
                            proxyRef.set(h.newProxy(living, h.newItem(accessor, 2.0F)));
                            h.restore(proxy);
                        } else if (index == 1 && n % 300 == 0) {
                            // 直接字段写 null：模拟外部绕过 setValue 的写者。
                            h.setFieldValue(proxy, null);
                        } else if (index % 2 == 0) {
                            Object value = h.getValue(proxy);
                            if (!(value instanceof Float)) {
                                failed.set(true);
                                failure.set("getValue returned " + value);
                            }
                        } else {
                            h.setValue(proxy, (float) (n % 32));
                        }
                    }
                } catch (Throwable t) {
                    failed.set(true);
                    failure.set(t.toString());
                }
            }, "data-item-stress-" + i);
            worker.setDaemon(true);
            workers.add(worker);
            worker.start();
        }
        start.countDown();
        for (Thread worker : workers) {
            worker.join(30_000);
        }
        for (Thread worker : workers) {
            check("stress thread finished: " + worker.getName(), !worker.isAlive());
        }
        check("stress never observed null/non-Float" + (failure.get() == null ? "" : ": " + failure.get()),
                !failed.get());
    }

    private static void check(String label, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("  [PASS] " + label);
            return;
        }
        failures++;
        System.out.println("  [FAIL] " + label);
    }

    /** 槽位模型：只用于离线判据回归，不替代真实 DataItem。 */
    private static final class Slot {
        private Object item;
        private Object value;

        private Slot(Object item, Object value) {
            this.item = item;
            this.value = value;
        }

        /** 返回 false 表示按生产口径拒绝安装；post 返回 null 时模拟安装后断言失败。 */
        private boolean install(java.util.function.Function<Object, Object> post) {
            if (DataItemNullGuard.skipReason(item, "accessor", value) != null) {
                return false;
            }
            Object originalItem = item;
            Object originalValue = value;
            item = "proxy:" + item;
            value = post == null ? originalValue : post.apply(originalValue);
            if (!DataItemNullGuard.postInstallOk(item, value)) {
                item = originalItem;
                value = originalValue;
                return false;
            }
            return true;
        }

        private boolean repair(float defaultValue) {
            if (item == null) {
                item = "rebuilt-item";
            }
            value = defaultValue;
            return value != null;
        }
    }

    /**
     * 同算法巡逻表：与生产 {@code patrolLocked} 的顺序一致（先判坏、再每轮预算、再会话预算、最后修）。
     * 不是生产安装器；只证明判据与预算分支。
     */
    private static final class SlotTable {
        private final Map<Integer, Object> items = new HashMap<>();
        private final Map<Integer, Object> values = new HashMap<>();

        private void put(int id, Object item, Object value) {
            items.put(id, item);
            values.put(id, value);
        }

        private int patrol(Set<Integer> ids, int absorptionId,
                           DataItemNullGuard.Budget round,
                           DataItemNullGuard.SessionBudget session) {
            int repaired = 0;
            for (Integer id : ids) {
                Object item = items.get(id);
                Object value = values.get(id);
                if (!DataItemNullGuard.broken(item, value)) {
                    continue;
                }
                if (!round.take()) {
                    break;
                }
                if (!session.tryTake()) {
                    break;
                }
                if (item == null) {
                    items.put(id, "rebuilt-item-" + id);
                }
                values.put(id, DataItemNullGuard.repairDefault(id, absorptionId));
                if (values.get(id) != null) {
                    repaired++;
                }
            }
            return repaired;
        }
    }

    /** 现场用最小 stub 编译真实 SanitizedFloatItemProxy，避免手写"看起来像"的替身。 */
    private static final class ProxyHarness {
        private final ClassLoader loader;
        private final Class<?> dataItem;
        private final Class<?> accessor;
        private final Class<?> living;
        private final Class<?> proxy;

        private ProxyHarness(ClassLoader loader, Class<?> dataItem, Class<?> accessor,
                             Class<?> living, Class<?> proxy) {
            this.loader = loader;
            this.dataItem = dataItem;
            this.accessor = accessor;
            this.living = living;
            this.proxy = proxy;
        }

        private static ProxyHarness compileAndLoad() throws Exception {
            Path root = Files.createTempDirectory("ss-dataitem-");
            Path src = root.resolve("src");
            Path out = root.resolve("classes");
            Files.createDirectories(out);
            write(src, "net/minecraft/network/syncher/EntityDataAccessor.java", """
                    package net.minecraft.network.syncher;
                    public class EntityDataAccessor<T> {
                        private final int id;
                        public EntityDataAccessor(int id) { this.id = id; }
                        public int getId() { return id; }
                    }
                    """);
            write(src, "net/minecraft/network/syncher/SynchedEntityData.java", """
                    package net.minecraft.network.syncher;
                    public class SynchedEntityData {
                        public static class DataItem<T> {
                            private final EntityDataAccessor<T> accessor;
                            private T value;
                            public DataItem(EntityDataAccessor<T> accessor, T value) {
                                this.accessor = accessor;
                                this.value = value;
                            }
                            public EntityDataAccessor<T> getAccessor() { return accessor; }
                            public T getValue() { return value; }
                            public void setValue(T value) { this.value = value; }
                            public boolean isSetToDefault() { return false; }
                            public SynchedEntityData.DataValue<T> value() {
                                return SynchedEntityData.DataValue.create(accessor, value);
                            }
                        }
                        public static class DataValue<T> {
                            private final EntityDataAccessor<T> accessor;
                            private final T value;
                            private DataValue(EntityDataAccessor<T> a, T v) {
                                this.accessor = a; this.value = v;
                            }
                            public static <T> DataValue<T> create(EntityDataAccessor<T> a, T v) {
                                return new DataValue<>(a, v);
                            }
                        }
                    }
                    """);
            write(src, "net/minecraft/world/entity/LivingEntity.java", """
                    package net.minecraft.world.entity;
                    public class LivingEntity { }
                    """);

            Path repo = Path.of(System.getProperty("user.dir"));
            Path guard = repo.resolve("build/classes/java/main");
            Path proxySource = repo.resolve("src/main/java/cn/autoforged/star_sword_mod_1785589476"
                    + "/hijack/authority/SanitizedFloatItemProxy.java");
            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            int rc = compiler.run(null, null, null,
                    "-encoding", "UTF-8",
                    "-cp", guard.toString(),
                    "-d", out.toString(),
                    src.resolve("net/minecraft/network/syncher/EntityDataAccessor.java").toString(),
                    src.resolve("net/minecraft/network/syncher/SynchedEntityData.java").toString(),
                    src.resolve("net/minecraft/world/entity/LivingEntity.java").toString(),
                    proxySource.toString());
            if (rc != 0) {
                throw new IllegalStateException("stub compilation failed rc=" + rc);
            }
            // child-first：build/classes 里已有真实（但依赖完整 MC）的代理类，父加载器会抢先加载并
            // 因缺少 net.minecraft 而失败。这里只让 stub 包与代理类走子加载器，策略类仍用父加载器。
            URLClassLoader loader = new URLClassLoader(
                    new URL[]{out.toUri().toURL()}, DataItemNullTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    boolean childFirst = name.startsWith("net.minecraft.")
                            || name.equals("cn.autoforged.star_sword_mod_1785589476.hijack.authority."
                                    + "SanitizedFloatItemProxy");
                    if (!childFirst) {
                        return super.loadClass(name, resolve);
                    }
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> loaded = findLoadedClass(name);
                        if (loaded == null) {
                            loaded = findClass(name);
                        }
                        if (resolve) {
                            resolveClass(loaded);
                        }
                        return loaded;
                    }
                }
            };
            return new ProxyHarness(loader,
                    Class.forName("net.minecraft.network.syncher.SynchedEntityData$DataItem", true, loader),
                    Class.forName("net.minecraft.network.syncher.EntityDataAccessor", true, loader),
                    Class.forName("net.minecraft.world.entity.LivingEntity", true, loader),
                    Class.forName("cn.autoforged.star_sword_mod_1785589476.hijack.authority."
                            + "SanitizedFloatItemProxy", true, loader));
        }

        private static void write(Path root, String relative, String text) throws Exception {
            Path file = root.resolve(relative);
            Files.createDirectories(file.getParent());
            Files.writeString(file, text, StandardCharsets.UTF_8);
        }

        private Object newAccessor() throws Exception {
            return accessor.getConstructor(int.class).newInstance(41);
        }

        private Object newItem(Object accessorObj, Object value) throws Exception {
            Constructor<?> constructor = dataItem.getConstructor(accessor, Object.class);
            return constructor.newInstance(accessorObj, value);
        }

        private Object newLiving() throws Exception {
            return living.getConstructor().newInstance();
        }

        private Object newProxy(Object owner, Object item) throws Exception {
            Constructor<?> constructor = proxy.getConstructor(living, dataItem);
            return constructor.newInstance(owner, item);
        }

        private Object getValue(Object item) throws Exception {
            Method method = dataItem.getMethod("getValue");
            return method.invoke(item);
        }

        private void setValue(Object item, float value) throws Exception {
            Method method = dataItem.getMethod("setValue", Object.class);
            method.invoke(item, value);
        }

        private Object restore(Object proxyObj) throws Exception {
            Method method = proxyObj.getClass().getMethod("restore");
            return method.invoke(proxyObj);
        }

        private void setFieldValue(Object item, Object value) throws Exception {
            Field field = dataItem.getDeclaredField("value");
            field.setAccessible(true);
            field.set(item, value);
        }
    }
}
