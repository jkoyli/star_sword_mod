package cn.autoforged.star_sword_mod_1785589476.hijack.authority;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.helper.RawState;
import cn.autoforged.star_sword_mod_1785589476.util.ReflectionHelper;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReadWriteLock;

/**
 * 安装 / 还原血量数据项代理。移植自星-穹工程 {@code DataItemReplacer}。
 *
 * <p>职责严格单一：只做「把某实体的血量 {@code DataItem} 换成 {@link HealthDataItemProxy}」和
 * 「装回去」。不决定策略、不订阅事件、不判「什么时候该装」——那是调用方（
 * {@code PlayerDefense.serverTick} 与客户端 tick）的事。
 *
 * <p>装过一次的实体会记在 {@link #INSTALLED} 里，因此每 tick 调用是 O(1) 的
 * {@code ConcurrentHashMap.containsKey}；实体被移除/换世界时由 {@link #forget(UUID)} 清掉。
 *
 * <p>装过之后每次调用都**重新校验**「这个实体当前的血量数据项是不是代理项」，而不是按 UUID 记忆：
 * 玩家死亡重生 / 换维度会新建 {@code ServerPlayer} 与全新的 {@code SynchedEntityData}，UUID 却不变；
 * 按 UUID 缓存会让新实体上永远不再装代理（整套收口静默失效）。
 *
 * <p><b>Never throws</b>：失败原因每玩家只记一次日志（静默失败正是最糟糕的形态）。
 */
public final class HealthDataItemInstaller {

    /** 已经装过代理的玩家 UUID（只用于避免重复反射查找）。 */
    private static final Map<UUID, Boolean> INSTALLED = new ConcurrentHashMap<>();

    /** 安装失败过的玩家：只记一次日志，避免每 tick 刷屏。 */
    private static final Map<UUID, Boolean> FAILED_ONCE = new ConcurrentHashMap<>();

    /** 我方代理过的数据项 id（只记 id，不保存实体引用；实体换新后靠每 tick 重新校验）。 */
    private static final Map<UUID, Set<Integer>> PROXIED_IDS = new ConcurrentHashMap<>();

    /** 巡逻节流：UUID -> 上次巡逻的实体 tickCount。 */
    private static final Map<UUID, Integer> LAST_PATROL_TICK = new ConcurrentHashMap<>();

    /** 每会话修复预算：超过后只记一次 {@code dataprobe.repair.budget}。 */
    private static final DataItemNullGuard.SessionBudget SESSION_BUDGET =
            new DataItemNullGuard.SessionBudget(DataItemNullGuard.DEFAULT_SESSION_BUDGET);

    /** 会话预算耗尽日志只打一次。 */
    private static final AtomicBoolean SESSION_BUDGET_LOGGED = new AtomicBoolean();

    /** 吸收量代理开关关闭时的 skip 日志只打一次。 */
    private static final AtomicBoolean SWITCH_OFF_LOGGED = new AtomicBoolean();

    /** 吸收量净化代理开关；默认关（现场出现 value==null 崩溃后，先止血再逐步放量）。 */
    public static final String PROP_ABSORPTION_PROXY = "star_sword.health.absorptionProxy";

    /** 巡逻间隔：每 40 tick 一次。 */
    public static final int PATROL_INTERVAL_TICKS = 40;

    private HealthDataItemInstaller() {
    }

    /** 吸收量代理是否启用；每次读取系统属性，便于真机不重启就做灰度/panic。 */
    public static boolean absorptionProxyEnabled() {
        return DataItemNullGuard.truthy(System.getProperty(PROP_ABSORPTION_PROXY, "false"));
    }

    /**
     * 幂等安装：已经装过直接返回 {@code true}。
     *
     * @return true 表示该 player 的血量数据项当前是代理项（本次装上或之前已装）
     */
    public static boolean ensureInstalled(LivingEntity player) {
        if (player == null) {
            return false;
        }
        try {
            EntityDataAccessor<Float> healthKey = ReflectionHelper.healthDataAccessor();
            if (healthKey == null) {
                fail(player, "原版血量数据键解析失败（ReflectionHelper.healthDataAccessor() == null）");
                return false;
            }
            if (RawState.dataOf(player) == null) {
                fail(player, "Entity.entityData 反射不可用；RawState 缺失字段=" + RawState.describeMissing());
                return false;
            }
            // 换装必须在 SynchedEntityData 自己的写锁内做：itemsById 不是并发容器，
            // 原版的 set/assignValues/get 全靠这把锁互斥（1.20.1：lock = f_135346_）。
            boolean installed = underItemsLock(player, () -> installLocked(player, healthKey));
            // 健康代理也可能被外部直写字段置 null；40t 巡逻与吸收量共用同一套节拍/预算。
            patrolIfDue(player);
            return installed;
        } catch (Throwable throwable) {
            fail(player, "安装异常=" + throwable);
            return false;
        }
    }

    /** 已持写锁的安装主体：表在锁内<b>重新读取</b>，避免与并发替换产生 TOCTOU。 */
    private static boolean installLocked(LivingEntity player, EntityDataAccessor<Float> healthKey) {
        try {
            Map<Integer, SynchedEntityData.DataItem<?>> items = RawState.itemsOf(player);
            if (items == null) {
                fail(player, "itemsById 反射不可用；RawState 缺失字段=" + RawState.describeMissing());
                return false;
            }
            SynchedEntityData.DataItem<?> current = items.get(healthKey.getId());
            if (current == null) {
                fail(player, "同步数据表里没有 id=" + healthKey.getId() + " 的项");
                return false;
            }
            Object currentValue = readValue(current);
            EntityDataAccessor<?> currentAccessor = accessorOf(current);
            if (current instanceof HealthDataItemProxy) {
                if (!DataItemNullGuard.postInstallOk(current, currentValue)) {
                    // 代理还在但值被直接写坏：先尝试原地修复；修不好就回滚到代理保存的原始项。
                    if (!repair(healthKey.getId(), current, currentAccessor, player)) {
                        items.put(healthKey.getId(), ((HealthDataItemProxy) current).restore());
                        ModLog.log(ModLog.HEALTH, "proxy.rollback kind=health id=" + healthKey.getId()
                                + " player=" + player.getName().getString()
                                + " reason=existing-proxy-not-repairable");
                    }
                }
                INSTALLED.put(player.getUUID(), Boolean.TRUE);
                rememberProxied(player.getUUID(), healthKey.getId());
                return true;
            }
            String skip = DataItemNullGuard.skipReason(current, currentAccessor, currentValue);
            if (skip != null) {
                logSkip("health", healthKey.getId(), current, currentValue, skip);
                fail(player, "血量项不可包装（reason=" + skip + " value="
                        + describeValue(currentValue) + "），拒绝安装");
                return false;
            }
            logProxyPre("health", healthKey.getId(), current, currentValue);
            SynchedEntityData.DataItem<?> installed;
            try {
                installed = new HealthDataItemProxy(player, current);
            } catch (IllegalArgumentException invalid) {
                // 构造器自己的防御性校验：安装方判过仍不合法，说明状态在两次判断之间变了。
                logSkip("health", healthKey.getId(), current, currentValue, "non-float");
                fail(player, "血量代理构造被拒绝=" + invalid.getMessage());
                return false;
            }
            items.put(healthKey.getId(), installed);
            // 装后断言：表里必须还是我们刚放的项，且读出来非 null/Float。
            // 不通过就回滚到原项并留 proxy.rollback 证据，绝不让一个半坏代理留在表里。
            if (!DataItemNullGuard.postInstallOk(items.get(healthKey.getId()),
                    readValue(items.get(healthKey.getId())))) {
                items.put(healthKey.getId(), current);
                ModLog.log(ModLog.HEALTH, "proxy.rollback kind=health id=" + healthKey.getId()
                        + " player=" + player.getName().getString()
                        + " reason=post-install-null");
                return false;
            }
            INSTALLED.put(player.getUUID(), Boolean.TRUE);
            rememberProxied(player.getUUID(), healthKey.getId());
            FAILED_ONCE.remove(player.getUUID());
            // 每个玩家只打一次：这是"数据项代理真的装上了"的唯一直接证据（否则只能靠"没报错"推断）。
            ModLog.log(ModLog.HEALTH, "血量数据项已换成代理项：读/写/发包三处收口 player="
                    + player.getName().getString() + " id=" + healthKey.getId());
            dumpFloatChannels(player, healthKey.getId(), absorptionChannelId());
            return true;
        } catch (Throwable throwable) {
            fail(player, "安装异常=" + throwable);
            return false;
        }
    }

    // ===================== 原版写锁（SynchedEntityData.lock / f_135346_） =====================

    /** {@code SynchedEntityData.lock}：原版用它保护 {@code itemsById} 的全部读写。 */
    private static final Field ITEMS_LOCK =
            ReflectionHelper.findFieldCompat(SynchedEntityData.class, "f_135346_", "lock");

    /** 是否拿到了原版写锁（诊断用：false 表示退回无锁换装）。 */
    public static boolean lockAvailable() {
        return ITEMS_LOCK != null;
    }

    /**
     * 在 {@code SynchedEntityData} 的写锁内执行一次操作；拿不到锁字段时退化为直接执行。
     *
     * <p>为什么必须是<b>同一把</b>锁：原版 {@code set} 在写锁下"先取项、再写值"，若我们在两者之间
     * 把表里的项换成代理，它会写进即将被丢弃的旧项——这次写入就丢了；{@code assignValues} 在写锁下
     * 遍历这张表，我们并发 put 还可能让它看到结构性改动。用 {@code synchronized} 不行：那是另一把锁，
     * 与原版互不排除。
     */
    private static <T> T underItemsLock(LivingEntity player, java.util.function.Supplier<T> action) {
        ReadWriteLock lock = lockOf(player);
        if (lock == null) {
            return action.get();
        }
        lock.writeLock().lock();
        try {
            return action.get();
        } finally {
            lock.writeLock().unlock();
        }
    }

    private static ReadWriteLock lockOf(LivingEntity player) {
        if (ITEMS_LOCK == null) {
            return null;
        }
        try {
            SynchedEntityData data = RawState.dataOf(player);
            if (data == null) {
                return null;
            }
            Object value = ITEMS_LOCK.get(data);
            return value instanceof ReadWriteLock readWriteLock ? readWriteLock : null;
        } catch (Throwable throwable) {
            return null;
        }
    }

    /**
     * 一次性把玩家身上所有 Float 同步项列出来。
     *
     * <p>为什么需要：日志里的 `id=` 不是原版常量——Forge 的 id 池按继承链单调递增，任何多定义几个
     * 同步项的模组都会把后续 id 整体推移（实测血量键=14、吸收量=41）。没有这张清单，
     * "id=8 被中和"这类行只能靠猜是谁的通道。
     */
    private static void dumpFloatChannels(LivingEntity player, int healthId, int absorptionId) {
        try {
            Map<Integer, SynchedEntityData.DataItem<?>> items = RawState.itemsOf(player);
            if (items == null || items.isEmpty()) {
                return;
            }
            EntityDataAccessor<Float> healthKey = ReflectionHelper.healthDataAccessor();
            EntityDataAccessor<?> absorptionKey = ForeignChannelGuard.absorptionAccessor();
            StringBuilder floats = new StringBuilder();
            for (Map.Entry<Integer, SynchedEntityData.DataItem<?>> entry : items.entrySet()) {
                Object value;
                try {
                    value = entry.getValue() == null ? null : entry.getValue().getValue();
                } catch (Throwable t) {
                    value = "<?>";
                }
                if (!(value instanceof Float)) {
                    continue;
                }
                if (floats.length() > 0) {
                    floats.append(", ");
                }
                EntityDataAccessor<?> slot = entry.getValue() == null ? null : entry.getValue().getAccessor();
                // 标注"这一项是不是我们认定的血量/吸收键"，判据是 **accessor 对象身份**，不是 id。
                String tag = slot == healthKey ? "/血量键"
                        : (absorptionKey != null && slot == absorptionKey ? "/吸收键" : "");
                floats.append(entry.getKey()).append('=').append(value)
                        .append('(').append(serializerName(slot)).append(tag).append(')');
            }
            ModLog.log(ModLog.HEALTH, "同步项清单 player=" + player.getName().getString()
                    + " 血量键=" + healthId + " 吸收键=" + absorptionId
                    + " Float项=[" + floats + "]");
            logHealthKeySelfCheck(player, items, healthId, healthKey);
        } catch (Throwable ignored) {
            // 纯诊断，失败不影响安装
        }
    }

    /**
     * 血量键自检：回答"我们认定的血量键，是不是这个实体真正在读的那一项"。
     *
     * <p>四项证据，少一项都不足以定性（这也是被用户追问过一轮之后补的）：
     * <ul>
     *   <li>{@code 字段=}：反射命中的静态字段名（生产 {@code f_20961_} / 开发 {@code DATA_HEALTH_ID}）；</li>
     *   <li>{@code 同一对象=}：槽位里的 accessor 与字段值是否<b>同一个对象</b>——这是唯一能排除
     *       "字段被别的模组换成了另一个 accessor"的判据；</li>
     *   <li>{@code 类型=}：该槽位的 serializer（血量必须是 FLOAT）；</li>
     *   <li>{@code raw=} / {@code getHealth=}：槽位原始值与 {@code getHealth()} 是否一致。
     *       注意 {@code getHealth()} 可能已被 agent 整体替换成权威值，所以"不一致"只说明两侧读的不是同一个
     *       来源，要配合"同一对象"一起看。</li>
     * </ul>
     */
    private static void logHealthKeySelfCheck(LivingEntity player,
                                              Map<Integer, SynchedEntityData.DataItem<?>> items,
                                              int healthId, EntityDataAccessor<Float> healthKey) {
        try {
            SynchedEntityData.DataItem<?> healthItem = items.get(healthId);
            EntityDataAccessor<?> slotAccessor = healthItem == null ? null : healthItem.getAccessor();
            boolean sameObject = slotAccessor != null && slotAccessor == healthKey;
            float raw = healthKey == null ? Float.NaN : RawState.rawFloatOf(player, healthKey);
            float health = player.getHealth();
            boolean equal = !Float.isNaN(raw) && Math.abs(raw - health) < 1.0E-3F;
            ModLog.log(ModLog.HEALTH, "血量键自检 player=" + player.getName().getString()
                    + " 实体=" + player.getClass().getSimpleName()
                    + " 字段=" + ReflectionHelper.healthFieldName()
                    + " id=" + healthId
                    + " 反射accessor=#" + System.identityHashCode(healthKey)
                    + " 槽位accessor=#" + System.identityHashCode(slotAccessor)
                    + " 同一对象=" + sameObject
                    + " 类型=" + serializerName(slotAccessor)
                    + " raw=" + raw + " getHealth=" + health
                    + " 差=" + (Float.isNaN(raw) ? "?" : Math.abs(raw - health))
                    + " 判定=" + (sameObject && equal ? "一致"
                            : sameObject ? "同对象但读数不同（getHealth 被接管？）"
                            : "不一致——血量键可能认错"));
        } catch (Throwable ignored) {
            // 诊断失败静默
        }
    }

    /** serializer 的注册名（诊断用）：转调 RawState，避免两处各写一套映射。 */
    private static String serializerName(EntityDataAccessor<?> accessor) {
        return RawState.serializerName(accessor);
    }

    private static int absorptionChannelId() {
        EntityDataAccessor<?> accessor = absorptionAccessor();
        return accessor == null ? Integer.MIN_VALUE : accessor.getId();
    }

    /** 每玩家只报一次失败原因：静默失败正是上一轮"代理没装上却看不出来"的根源。 */
    private static void fail(LivingEntity player, String reason) {
        try {
            UUID id = player.getUUID();
            if (id != null && FAILED_ONCE.putIfAbsent(id, Boolean.TRUE) == null) {
                ModLog.log(ModLog.HEALTH, "数据项代理安装失败（每玩家只报一次）：" + reason);
            }
        } catch (Throwable ignored) {
            // Never throws
        }
    }

    // ===================== 吸收量净化代理（开关默认关） =====================

    /**
     * 给「另一个原版浮点通道」（玩家吸收量）装上净化代理。
     *
     * <p>开关默认 <b>false</b>：吸收量代理本身不是崩溃根因，但"多一个会写表项的代理"会扩大第一次
     * null 写入后的爆炸半径。关闭时<b>不 new 代理、不改表</b>，只保留每 40 tick 的内部巡逻
     * （仅针对曾经装过代理的玩家/id）。
     *
     * @return true 表示该通道当前是净化代理
     */
    public static boolean ensureAbsorptionSanitized(Player player) {
        if (player == null) {
            return false;
        }
        try {
            if (!absorptionProxyEnabled()) {
                // 默认路径：一次性说明为什么没有装；不得每 tick 刷屏。
                logSwitchOffOnce(player);
                patrolIfDue(player);
                return false;
            }
            EntityDataAccessor<?> absorption = absorptionAccessor();
            if (absorption == null) {
                return false;
            }
            // 与血量安装同口径：必须在 SynchedEntityData 自己的写锁内换表项并重新取项。
            boolean installed = underItemsLock(player,
                    () -> installAbsorptionLocked(player, absorption));
            // 开关打开时才做"每 tick 看一次槽位"的热路径守卫：关闭时不得改表。
            guardAbsorptionNull(player);
            patrolIfDue(player);
            return installed;
        } catch (Throwable throwable) {
            ModLog.log(ModLog.HEALTH, "proxy.install kind=absorption ok=0 reason=" + throwable);
            return false;
        }
    }

    /** 开关关闭时只记一次 skip，避免每 tick 输出。 */
    private static void logSwitchOffOnce(Player player) {
        if (!DataItemNullGuard.debugEnabled() || !ModLog.isEnabled()) {
            return;
        }
        if (SWITCH_OFF_LOGGED.compareAndSet(false, Boolean.TRUE)) {
            ModLog.log(ModLog.HEALTH, "proxy.skip kind=absorption reason=switch-off"
                    + " property=" + PROP_ABSORPTION_PROXY + "=" + absorptionProxyEnabled()
                    + " player=" + safeName(player) + "（只巡逻已代理过的 id）");
        }
    }

    /** 已持写锁的吸收量安装主体。 */
    private static boolean installAbsorptionLocked(LivingEntity player, EntityDataAccessor<?> absorption) {
        try {
            Map<Integer, SynchedEntityData.DataItem<?>> items = RawState.itemsOf(player);
            if (items == null) {
                return false;
            }
            SynchedEntityData.DataItem<?> current = items.get(absorption.getId());
            if (current == null) {
                logSkip("absorption", absorption.getId(), null, null, "missing-item");
                return false;
            }
            Object value = readValue(current);
            EntityDataAccessor<?> currentAccessor = accessorOf(current);
            if (current instanceof SanitizedFloatItemProxy) {
                if (!DataItemNullGuard.postInstallOk(current, value)) {
                    repair(absorption.getId(), current, currentAccessor, player);
                }
                rememberProxied(player.getUUID(), absorption.getId());
                return true;
            }
            String skip = DataItemNullGuard.skipReason(current, currentAccessor, value);
            if (skip != null) {
                logSkip("absorption", absorption.getId(), current, value, skip);
                return false;
            }
            logProxyPre("absorption", absorption.getId(), current, value);
            SynchedEntityData.DataItem<?> installed;
            try {
                installed = new SanitizedFloatItemProxy(player, current);
            } catch (IllegalArgumentException invalid) {
                logSkip("absorption", absorption.getId(), current, value, "non-float");
                return false;
            }
            items.put(absorption.getId(), installed);
            if (!DataItemNullGuard.postInstallOk(items.get(absorption.getId()),
                    readValue(items.get(absorption.getId())))) {
                items.put(absorption.getId(), current);
                ModLog.log(ModLog.HEALTH, "proxy.rollback kind=absorption id=" + absorption.getId()
                        + " player=" + player.getName().getString()
                        + " reason=post-install-null");
                return false;
            }
            rememberProxied(player.getUUID(), absorption.getId());
            ModLog.log(ModLog.HEALTH, "吸收量通道已装净化代理：id=" + absorption.getId()
                    + " player=" + player.getName().getString());
            return true;
        } catch (Throwable throwable) {
            ModLog.log(ModLog.HEALTH, "proxy.install kind=absorption ok=0 reason=" + throwable);
            return false;
        }
    }

    /**
     * 吸收量热路径守卫：开关打开时每 tick 检查一次，发现 null 立即写回 0。
     *
     * <p>为什么不能只靠 40t 巡逻：崩溃点是 HUD / 伤害结算的即时拆箱，2 秒窗口足够炸很多次。
     * 这里不装代理、不净化合法值，只处理"项不存在或值读不出"这一种坏状态。
     */
    private static void guardAbsorptionNull(LivingEntity player) {
        try {
            EntityDataAccessor<?> absorption = absorptionAccessor();
            if (absorption == null) {
                return;
            }
            underItemsLock(player, () -> {
                Map<Integer, SynchedEntityData.DataItem<?>> items = RawState.itemsOf(player);
                if (items == null) {
                    return 0;
                }
                SynchedEntityData.DataItem<?> item = items.get(absorption.getId());
                Object value = readValue(item);
                Object raw = RawState.rawValue(RawState.dataOf(player), absorption);
                boolean broken = item == null || value == null || raw == null;
                if (!broken) {
                    return 0;
                }
                if (!takeSessionBudget("hotpath")) {
                    return 0;
                }
                EntityDataAccessor<?> accessor = accessorOf(item);
                if (accessor == null) {
                    accessor = absorption;
                }
                if (repair(absorption.getId(), item, accessor, player)) {
                    ModLog.log(ModLog.HEALTH, "dataprobe.repair id=" + absorption.getId()
                            + " wasNull=1 mode=hotpath itemMissing=" + (item == null ? 1 : 0)
                            + " player=" + player.getName().getString());
                    return 1;
                }
                return 0;
            });
        } catch (Throwable ignored) {
            // 热路径守卫自身绝不影响 tick
        }
    }

    // ===================== 数据项巡逻（每 40 tick） =====================

    /**
     * 每 40 tick 检查一次「我方代理过的 id」：项不存在或值为 null ⇒ 写回合法默认值。
     *
     * <p>这是 Bug 1 的自愈层：即使外部实现绕过 {@code setValue} 直接写字段，最坏情况下
     * 下一次巡逻也会把 {@code DataItem.value} 从 null 拉回 {@code 0.0F}（吸收量），
     * 而不是等原版 {@code Player.getAbsorptionAmount()} 拆箱炸掉。
     *
     * <p>巡逻不受吸收量代理开关约束，但只处理 {@link #PROXIED_IDS} 里登记过的 id；
     * 从未装过代理的通道不会被它改写。
     *
     * @return 本轮实际修好的槽位数
     */
    public static int patrol(LivingEntity player) {
        if (player == null) {
            return 0;
        }
        try {
            Set<Integer> ids = PROXIED_IDS.get(player.getUUID());
            if (ids == null || ids.isEmpty()) {
                return 0;
            }
            Integer repaired = underItemsLock(player, () -> patrolLocked(player, ids));
            return repaired == null ? 0 : repaired;
        } catch (Throwable throwable) {
            // 巡逻是兜底，自身绝不影响 tick。
            return 0;
        }
    }

    private static void patrolIfDue(LivingEntity player) {
        try {
            UUID id = player.getUUID();
            if (id == null) {
                return;
            }
            int tick = player.tickCount;
            Integer last = LAST_PATROL_TICK.get(id);
            if (last != null && tick >= last && tick - last < PATROL_INTERVAL_TICKS) {
                return;
            }
            LAST_PATROL_TICK.put(id, tick);
            patrol(player);
        } catch (Throwable ignored) {
            // 继续 tick
        }
    }

    /** 已持写锁的巡逻主体；每轮预算 4、每会话预算 256，异常单个吞掉。 */
    private static int patrolLocked(LivingEntity player, Set<Integer> ids) {
        Map<Integer, SynchedEntityData.DataItem<?>> items = RawState.itemsOf(player);
        if (items == null) {
            return 0;
        }
        DataItemNullGuard.Budget round = new DataItemNullGuard.Budget(
                DataItemNullGuard.DEFAULT_PATROL_BUDGET);
        int absorptionId = absorptionChannelId();
        int repaired = 0;
        for (Integer id : ids) {
            if (id == null) {
                continue;
            }
            try {
                SynchedEntityData.DataItem<?> item = items.get(id);
                EntityDataAccessor<?> accessor = accessorForId(id);
                // 既看 getValue()，也看反射直读的字段：代理的 getValue 会把 null 收敛成合法值，
                // 但字段仍是 null，下一条绕过代理的读路径照样会炸。
                Object value = readValue(item);
                Object raw = accessor == null ? null : RawState.rawValue(RawState.dataOf(player), accessor);
                boolean rawNull = item != null && accessor != null && raw == null;
                if (!DataItemNullGuard.broken(item, value) && !rawNull) {
                    continue;
                }
                if (!round.take()) {
                    logSessionBudget("round");
                    break;
                }
                if (!takeSessionBudget("session")) {
                    break;
                }
                boolean itemMissing = item == null;
                float defaultValue = DataItemNullGuard.repairDefault(id, absorptionId);
                if (repair(id, item, accessor, player)) {
                    repaired++;
                    ModLog.log(ModLog.HEALTH, "dataprobe.repair id=" + id + " wasNull=1"
                            + " itemMissing=" + (itemMissing ? 1 : 0)
                            + " default=" + defaultValue
                            + " player=" + player.getName().getString());
                } else {
                    ModLog.log(ModLog.HEALTH, "dataprobe.repair id=" + id + " wasNull=1 ok=0"
                            + " itemMissing=" + (itemMissing ? 1 : 0));
                }
            } catch (Throwable throwable) {
                ModLog.log(ModLog.HEALTH, "dataprobe.repair id=" + id + " wasNull=1 ok=0 reason="
                        + throwable);
            }
        }
        return repaired;
    }

    /**
     * 修一个槽位：有项就 {@code setValue}，项丢了就按 accessor 新建一个普通 DataItem。
     *
     * @return true 表示修完后 {@code getValue()!=null}
     */
    private static boolean repair(int id, SynchedEntityData.DataItem<?> item,
                                  EntityDataAccessor<?> accessor, LivingEntity player) {
        float value = DataItemNullGuard.repairDefault(id, absorptionChannelId());
        try {
            Map<Integer, SynchedEntityData.DataItem<?>> items = RawState.itemsOf(player);
            if (items == null) {
                return false;
            }
            if (item == null) {
                if (accessor == null) {
                    return false;
                }
                item = newDataItem(accessor, value);
                if (item == null) {
                    return false;
                }
                items.put(id, item);
            } else {
                // DataItem<?> 的 setValue 捕获通配符，float 不能直接传给 CAP#1；
                // 这里按 raw 类型调用，槽位 id 已由调用方限定为 FLOAT 通道。
                @SuppressWarnings({"unchecked", "rawtypes"})
                SynchedEntityData.DataItem rawItem = item;
                rawItem.setValue(value);
            }
            return readValue(items.get(id)) != null;
        } catch (Throwable throwable) {
            return false;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static SynchedEntityData.DataItem<?> newDataItem(EntityDataAccessor<?> accessor, float value) {
        try {
            return new SynchedEntityData.DataItem(accessor, value);
        } catch (Throwable throwable) {
            return null;
        }
    }

    /** 该 id 对应的原版访问器；只支持我们代理过的两个已知通道。 */
    private static EntityDataAccessor<?> accessorForId(int id) {
        EntityDataAccessor<Float> health = ReflectionHelper.healthDataAccessor();
        if (health != null && health.getId() == id) {
            return health;
        }
        EntityDataAccessor<?> absorption = absorptionAccessor();
        return absorption != null && absorption.getId() == id ? absorption : null;
    }

    /** 读 {@code DataItem.getValue()}，异常按 null 处理（null 正是要修的状态）。 */
    private static Object readValue(SynchedEntityData.DataItem<?> item) {
        if (item == null) {
            return null;
        }
        try {
            return item.getValue();
        } catch (Throwable throwable) {
            return null;
        }
    }

    /** 安全取 accessor：项为 null、类型不符或方法抛异常时返回 null。 */
    private static EntityDataAccessor<?> accessorOf(SynchedEntityData.DataItem<?> item) {
        if (item == null) {
            return null;
        }
        try {
            Object accessor = item.getAccessor();
            return accessor instanceof EntityDataAccessor<?> dataAccessor ? dataAccessor : null;
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static String describeValue(Object value) {
        return value == null ? "null" : value.getClass().getName() + "(" + value + ")";
    }

    private static String safeName(LivingEntity player) {
        try {
            return player.getName().getString();
        } catch (Throwable throwable) {
            return "?";
        }
    }

    // ===================== 打点 =====================

    /** 安装拒绝：不可包装的项/值/accessor。 */
    private static void logSkip(String kind, int id, SynchedEntityData.DataItem<?> item,
                                Object value, String reason) {
        ModLog.logThrottled("proxy.skip." + kind + "." + id, PATROL_INTERVAL_TICKS, ModLog.HEALTH,
                "proxy.skip kind=" + kind + " id=" + id + " reason=" + reason
                        + " value=" + describeValue(value)
                        + " item=" + (item == null ? "null" : item.getClass().getName()));
    }

    /** 代理构造前：原项 class + 原值是否 null。默认 debug、40t 限频。 */
    private static void logProxyPre(String kind, int id, SynchedEntityData.DataItem<?> item,
                                    Object value) {
        if (!DataItemNullGuard.debugEnabled() || !ModLog.isEnabled()) {
            return;
        }
        ModLog.logThrottled("proxy.pre." + kind + "." + id, PATROL_INTERVAL_TICKS, ModLog.HEALTH,
                "proxy.pre kind=" + kind + " id=" + id
                        + " class=" + (item == null ? "null" : item.getClass().getName())
                        + " null=" + (value == null ? 1 : 0));
    }

    /** restoreLocked 前后：id + 是否还原成功。默认 debug、40t 限频。 */
    private static void logRestore(String phase, String kind, int id, boolean restored, Object value) {
        if (!DataItemNullGuard.debugEnabled() || !ModLog.isEnabled()) {
            return;
        }
        ModLog.logThrottled("proxy.restore." + phase + "." + kind + "." + id,
                PATROL_INTERVAL_TICKS, ModLog.HEALTH,
                "proxy.restore." + phase + " kind=" + kind + " id=" + id
                        + " restored=" + (restored ? 1 : 0)
                        + " value=" + describeValue(value));
    }

    /** 会话/每轮预算耗尽：只打一次。 */
    private static void logSessionBudget(String scope) {
        if (SESSION_BUDGET_LOGGED.compareAndSet(false, Boolean.TRUE)) {
            ModLog.log(ModLog.HEALTH, "dataprobe.repair.budget scope=" + scope
                    + " limit=" + SESSION_BUDGET.limit()
                    + " used=" + SESSION_BUDGET.used());
        }
    }

    /** 占用一次会话预算；耗尽时记一次预算日志并返回 false。 */
    private static boolean takeSessionBudget(String scope) {
        if (SESSION_BUDGET.tryTake()) {
            return true;
        }
        logSessionBudget(scope);
        return false;
    }

    private static void rememberProxied(UUID player, int id) {
        try {
            if (player != null) {
                PROXIED_IDS.computeIfAbsent(player, ignored -> ConcurrentHashMap.newKeySet()).add(id);
            }
        } catch (Throwable ignored) {
            // 诊断登记失败不影响安装
        }
    }

    private static void forgetProxied(UUID player, int id) {
        try {
            if (player == null) {
                return;
            }
            Set<Integer> ids = PROXIED_IDS.get(player);
            if (ids != null) {
                ids.remove(id);
                if (ids.isEmpty()) {
                    PROXIED_IDS.remove(player);
                }
            }
        } catch (Throwable ignored) {
            // Never throws
        }
    }

    /** 缓存吸收量访问器：热路径每 tick 查询，不能每次都重新反射找字段。 */
    private static volatile EntityDataAccessor<?> cachedAbsorptionAccessor;

    /** 原版吸收量访问器；解析失败返回 {@code null}（下次调用仍会重试）。 */
    private static EntityDataAccessor<?> absorptionAccessor() {
        EntityDataAccessor<?> cached = cachedAbsorptionAccessor;
        if (cached != null) {
            return cached;
        }
        try {
            java.lang.reflect.Field field = ReflectionHelper.findFieldCompat(
                    Player.class, "f_36107_", "DATA_PLAYER_ABSORPTION_ID");
            if (field == null) {
                return null;
            }
            field.setAccessible(true);
            Object value = field.get(null);
            if (value instanceof EntityDataAccessor<?> accessor) {
                cachedAbsorptionAccessor = accessor;
                return accessor;
            }
            return null;
        } catch (Throwable throwable) {
            return null;
        }
    }

    /** 还原成原始数据项（退服 / 清保护状态时用）。 */
    public static boolean restore(LivingEntity player) {
        if (player == null) {
            return false;
        }
        try {
            UUID id = player.getUUID();
            INSTALLED.remove(id);
            if (id != null) {
                LAST_PATROL_TICK.remove(id);
            }
            if (RawState.dataOf(player) == null) {
                return false;
            }
            EntityDataAccessor<Float> healthKey = ReflectionHelper.healthDataAccessor();
            // 与安装同口径：换表项必须在原版写锁内，且锁内重新取项（并发下可能已被换过）。
            // healthKey 为 null 时仍尝试还原吸收量代理，不能因为血量键解析失败就漏还原。
            return underItemsLock(player, () -> restoreLocked(player, healthKey));
        } catch (Throwable throwable) {
            return false;
        }
    }

    /** 已持写锁的还原主体：同时还原血量与吸收量，成功一个就算成功。 */
    private static boolean restoreLocked(LivingEntity player, EntityDataAccessor<Float> healthKey) {
        boolean restored = false;
        try {
            Map<Integer, SynchedEntityData.DataItem<?>> items = RawState.itemsOf(player);
            if (items == null) {
                return false;
            }
            if (healthKey != null) {
                try {
                    SynchedEntityData.DataItem<?> current = items.get(healthKey.getId());
                    if (current instanceof HealthDataItemProxy proxy) {
                        logRestore("before", "health", healthKey.getId(), false, readValue(proxy));
                        // 还原前把「代理里当前的值」写回原始项，避免还原后血量跳回安装时的旧值。
                        items.put(healthKey.getId(), proxy.restore());
                        forgetProxied(player.getUUID(), healthKey.getId());
                        restored = true;
                        logRestore("after", "health", healthKey.getId(), true,
                                readValue(items.get(healthKey.getId())));
                    }
                } catch (Throwable ignored) {
                    // 血量还原失败不能阻断吸收量还原（下面独立执行）。
                }
            }
            // 吸收量还原与血量 key 解析失败解耦：不能因为 healthKey==null 就跳过。
            EntityDataAccessor<?> absorption = absorptionAccessor();
            if (absorption != null) {
                try {
                    SynchedEntityData.DataItem<?> current = items.get(absorption.getId());
                    if (current instanceof SanitizedFloatItemProxy proxy) {
                        logRestore("before", "absorption", absorption.getId(), false, readValue(proxy));
                        items.put(absorption.getId(), proxy.restore());
                        forgetProxied(player.getUUID(), absorption.getId());
                        restored = true;
                        logRestore("after", "absorption", absorption.getId(), true,
                                readValue(items.get(absorption.getId())));
                    }
                } catch (Throwable ignored) {
                    // 单个代理还原失败不影响另一个。
                }
            }
            return restored;
        } catch (Throwable throwable) {
            return restored;
        }
    }

    /** 忘记某玩家（实体移除 / 退服）。 */
    public static void forget(UUID id) {
        try {
            if (id != null) {
                INSTALLED.remove(id);
                FAILED_ONCE.remove(id);
                PROXIED_IDS.remove(id);
                LAST_PATROL_TICK.remove(id);
                // 顺带清掉读取侧"最近合法值"，避免同一 UUID 复用/重进时带着上一份基线。
                HealthAuthority.forget(id);
            }
        } catch (Throwable ignored) {
            // Never throws
        }
    }

    /**
     * 清空全部登记（服务器停机用）。
     *
     * <p>停机时代理项会随实体一起消失，不需要逐个还原；只需把静态登记清掉，否则同一 JVM
     * 里换存档/重开世界时会残留上一局的 UUID，{@link #isInstalled} 与诊断计数都会说谎。
     */
    public static void forgetAll() {
        try {
            INSTALLED.clear();
            FAILED_ONCE.clear();
            PROXIED_IDS.clear();
            LAST_PATROL_TICK.clear();
            SESSION_BUDGET.reset();
            SESSION_BUDGET_LOGGED.set(false);
            SWITCH_OFF_LOGGED.set(false);
            HealthAuthority.forgetAll();
        } catch (Throwable ignored) {
            // Never throws
        }
    }

    /** 当前已装代理的玩家数（诊断用）。 */
    public static int installedCount() {
        try {
            return INSTALLED.size();
        } catch (Throwable throwable) {
            return 0;
        }
    }

    /** 某个玩家是否已装（诊断用，不触发安装）。 */
    public static boolean isInstalled(UUID id) {
        try {
            return id != null && INSTALLED.containsKey(id);
        } catch (Throwable throwable) {
            return false;
        }
    }
}
