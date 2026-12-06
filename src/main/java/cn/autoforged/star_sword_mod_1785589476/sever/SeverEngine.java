package cn.autoforged.star_sword_mod_1785589476.sever;

import cn.autoforged.star_sword_mod_1785589476.discovery.LoadedClassProvider;
import cn.autoforged.star_sword_mod_1785589476.helper.EntityRemover;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraftforge.server.ServerLifecycleHooks;

import javax.annotation.Nullable;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 断根能力的<b>运行时门面</b>：开关裁决 → 能力探测 → 扫描 → 手术 → 可选实体移除 → 限频/冷却 → 日志。
 *
 * <p>这是模组侧唯一引用 Minecraft 类型的断根类；{@link SeverScan} / {@link SeverSurgery} /
 * {@link SeverReflect} / {@link SeverStorage} / {@link SeverOptions} 都是纯 JDK，可离线自测。
 *
 * <h2>调用位置（攻击侧，全部在服务端主线程）</h2>
 * <ul>
 *   <li>{@code KillHelper.executeFullAttack}：左键 / 投射物 / 清场的内层攻击完成之后；</li>
 *   <li>{@code KillHelper.enforceLockedTarget}：死亡锁每 tick 重放时（有 {@code cooldownTicks} 限频）；</li>
 *   <li>{@code /starsword root}、{@code /starsword rootclass}：调试/验收入口。</li>
 * </ul>
 *
 * <h2>为什么同步执行（不丢线程）</h2>
 * <p>扫描是<b>只读</b>的，但会遍历服务端正在 tick 的对象图；放到别的线程跑会有
 * {@code ConcurrentModificationException} / 读到半更新状态的风险，而手术（改容器）更必须在服务端线程。
 * 所以这里同步执行，用 {@link SeverOptions#scanBudgetMs()} 做硬预算（默认 1 秒），并靠
 * {@link SeverOptions#cooldownTicks()} 与"每 tick 扫描配额"避免重复扫描。
 *
 * <h2>实体移除（重要）</h2>
 * <p>断根只断"存在定义 / 调度根"；真正移除实体必须：
 * ① 直调 {@code Entity} 上 <b>final 的 {@code setRemoved(RemovalReason)}</b>（可覆写的
 * {@code remove} 可能被目标模组掏空成空方法——Flashfur 的代理就是这样；它的 {@code discard()}
 * 又会走这个空 {@code remove}，所以 {@code discard()} 对代理也是空操作）；
 * ② {@code EntityRemover.clearFromLists} 做字段级身份清扫兜底（L1 {@code EntityLookup} + L2
 * {@code EntityTickList} + L3 {@code EntitySection} 的 all/byClass + L4 knownUuids/loadingInbox +
 * 直写 removalReason/levelCallback + **回读验证**）；**不依赖任何 remove 方法**，目标模组全封也能删；
 * ③ 清理可达的 {@code ServerBossEvent}（否则客户端 BOSS 血条残留）；
 * ④ 调持有类自己的清存档目录入口（{@code clearDirectory}），否则"空列表跳过保存"会让旧文件残留、
 * 重进世界从文件重建。
 */
public final class SeverEngine {

    /** 同一目标两次断根尝试之间的最小间隔（毫秒）：由 {@link SeverOptions#cooldownTicks()} 换算。 */
    private static final long NANOS_PER_TICK = 50_000_000L;

    /** 日志里最多逐条打印多少条命中（其余只计数，避免刷屏）。 */
    private static final int MAX_LOGGED_HITS = 10;

    /** 顺着容器元素找代理实体时的 BFS 节点上限（防对象图过大）。 */
    private static final int MAX_REACHABLE_NODES = 8_192;

    /** 目标 UUID -> 上次尝试的 {@link System#nanoTime()}。 */
    private static final Map<UUID, Long> LAST_ATTEMPT = new ConcurrentHashMap<>();

    /**
     * 自动持有类探测缓存：{@code 包名|实体家族 stem -> 持有类}。
     *
     * <p>为什么需要缓存：Flashfur 第一次探测成功后列表会被换成空表，之后同种实体再出现时
     * "静态容器里装着同名前缀对象"这个条件已经不成立（列表 size=0），但它的根仍然是同一个
     * {@code MetapotentFlashfurLevel}。缓存住第一次的探测结果，后续就能直接走 rootclass 的
     * 同包孤儿实体扫描，而不是干等 10s 冷却后重新扫描。
     *
     * <p>缓存写入点：① 自动探测成功；② <b>任何一次 {@code trySeverClass} 成功</b>
     * （包括手敲 {@code /starsword rootclass}）——否则"手动清过一次之后，剑攻击再也探测不到"
     * 是必然结果（列表空、容器匹配失败、缓存也没有）。
     */
    private static final Map<String, Class<?>> AUTO_HOLDER_CACHE = new ConcurrentHashMap<>();

    /**
     * "冷却期快速兜底"的限频（tick）：不可杀目标在 {@code cooldownTicks} 内再次被攻击时，
     * 仍允许直接走<b>缓存的持有类</b>清一次（跳过昂贵的 BFS 扫描），但同一个目标 UUID
     * 至少隔这么多 tick 才跑一次，避免死亡锁每 tick 重放时把同包孤儿扫描打满。
     */
    private static final Map<UUID, Long> FAST_HOLDER_ATTEMPT = new ConcurrentHashMap<>();
    private static final int FAST_HOLDER_COOLDOWN_TICKS = 20;

    /** 持有类常见名字后缀：容器为空时按类名约定兜底探测（MetapotentFlashfurLevel → MetapotentFlashfur）。 */
    private static final String[] HOLDER_SUFFIXES = {
            "Level", "Manager", "Handler", "Registry", "Holder", "Tracker", "Store", "Controller"
    };

    /**
     * "断根后清理窗口"：一次成功的 rootclass 之后，在接下来 {@link #PURGE_WINDOW_TICKS} 个 tick 内
     * 每 tick 再清一次同一个持有类 + 同包孤儿实体。
     *
     * <p>为什么需要：实测 Flashfur 的 Boss 本体每 tick 都会把代理实体重建出来（哪怕列表字段已被换空），
     * 单次 rootclass 只是"清掉此刻能看见的那一只"——用户看到的就是"剑清不掉 / 命令要点两次"。
     * 窗口期内持续清，直到重建停止或窗口结束。
     */
    private static final int PURGE_WINDOW_TICKS = 60;
    private static final long PURGE_LOG_INTERVAL_TICKS = 20;
    private static volatile Class<?> PURGE_HOLDER;
    private static volatile long PURGE_UNTIL_TICK = -1;
    private static volatile long PURGE_LAST_LOG_TICK = -1;

    /** 当前 tick 与"本 tick 已扫描次数"：保护 AoE 清场（几十只怪不能每只都扫一遍）。 */
    private static long currentGameTick = Long.MIN_VALUE;
    private static int scansThisTick;

    /** 累计统计（面板/日志排查用）。 */
    private static final AtomicLong ATTEMPTS = new AtomicLong();
    private static final AtomicLong HITS = new AtomicLong();
    private static final AtomicLong ACTED = new AtomicLong();
    private static final AtomicLong UNAVAILABLE = new AtomicLong();
    /** rootclass 顺带真正移除的实体数（代理实体/同包孤儿实体）。 */
    private static final AtomicLong ENTITIES_REMOVED = new AtomicLong();

    /** 能力不可用时的限频日志标记。 */
    private static final String KEY_NO_CAPABILITY = "SeverEngine.noCapability";

    private static final SeverLog MOD_LOG = new SeverLog() {
        @Override
        public void info(String message) {
            ModLog.log(ModLog.ATTACK, "RootSever " + message);
        }

        @Override
        public void warn(String message) {
            ModLog.log(ModLog.ATTACK, "RootSever[WARN] " + message);
        }

        @Override
        public void error(String message) {
            ModLog.log(ModLog.ATTACK, "RootSever[ERROR] " + message);
        }

        @Override
        public void hit(String message) {
            ModLog.log(ModLog.ATTACK, "RootSever[HIT] " + message);
        }
    };

    private SeverEngine() {
    }

    // ===================== 入口 =====================

    /**
     * 尝试对目标执行一次断根（是否真的执行由 {@link SeverOptions} 决定）。
     *
     * <p>本方法<b>绝不抛异常</b>：任何失败只记日志并返回 {@code false}，不能影响攻击主流程。
     *
     * @param target 目标实体（通常是本次攻击/死亡锁的目标）
     * @param player 发起攻击的玩家；{@code null} 表示没有玩家上下文（按全局默认值裁决）
     * @param level  目标所在的服务端世界；{@code null} / 客户端世界直接跳过
     * @param reason 调用来源，写日志用（如 {@code executeFullAttack} / {@code enforceLockedTarget}）
     * @return 是否真的执行了至少一次容器手术 / 兜底清类（{@code FIND} 模式下恒为 {@code false}）
     */
    public static boolean trySever(Entity target, @Nullable Player player,
                                   @Nullable ServerLevel level, String reason) {
        try {
            return trySever0(target, player, level, reason);
        } catch (Throwable t) {
            ModLog.log(ModLog.ATTACK, "RootSever[ERROR] 断根流程抛异常，已吞掉 | 来源=" + reason + " 异常=" + t);
            return false;
        }
    }

    private static boolean trySever0(Entity target, @Nullable Player player,
                                     @Nullable ServerLevel level, String reason) {
        if (target == null || level == null || level.isClientSide) {
            return false;
        }
        UUID playerId = player == null ? null : player.getUUID();
        if (!SeverOptions.enabled(playerId)) {
            // 总闸关时静默返回会让玩家以为"打了没反应"（实测有 25s 的误解）——
            // 这里限频打一条，说明是开关没开，而不是断根失败。
            ModLog.logThrottled("SeverEngine.disabled:" + (playerId == null ? "console" : playerId),
                    ModLog.TICK_INTERVAL, ModLog.ATTACK,
                    "RootSever 跳过：断根总闸关闭（面板 attack_root_sever=false 或 -Dstar_sword.sever.enabled=false）"
                            + " | 来源=" + reason);
            return false;
        }
        if (SeverOptions.onlyWhenSurvives(playerId) && !survives(target)) {
            ModLog.logThrottled("SeverEngine.skipDead:" + target.getUUID(), ModLog.TICK_INTERVAL,
                    ModLog.ATTACK, "RootSever 跳过：目标已不存活 | uuid=" + target.getUUID()
                            + " 来源=" + reason);
            return false;
        }
        // 冷却：同一目标在 cooldownTicks 内不重复扫描（死亡锁每 tick 调用的关键保护）。
        // 例外：不可杀目标（血量 Infinity / 超大）在冷却期内仍允许走"缓存持有类"的快速兜底，
        //       否则同一个 UUID 被连续攻击时 10 秒内只有第一下真正生断根——但限频 20 tick，
        //       避免死亡锁每 tick 重放把同包孤儿扫描打满。
        long now = System.nanoTime();
        long cooldownNanos = Math.max(0L, SeverOptions.cooldownTicks()) * NANOS_PER_TICK;
        Long last = LAST_ATTEMPT.get(target.getUUID());
        if (last != null && cooldownNanos > 0 && now - last < cooldownNanos) {
            if (isUnkillableSuspect(target) && tryFastHolderFallback(target, player, reason, now)) {
                ModLog.log(ModLog.ATTACK, "RootSever 冷却期快速兜底完成（缓存持有类） | 来源=" + reason
                        + " uuid=" + target.getUUID() + " health=" + safeHealth(target));
                return true;
            }
            ModLog.logThrottled("SeverEngine.cooldown:" + target.getUUID(), ModLog.TICK_INTERVAL,
                    ModLog.ATTACK, "RootSever 冷却中跳过 | uuid=" + target.getUUID()
                            + " 剩余≈" + ((cooldownNanos - (now - last)) / NANOS_PER_TICK) + "t"
                            + " 来源=" + reason);
            return false;
        }
        Class<?>[] classes = LoadedClassProvider.loadedClasses();
        if (classes.length == 0) {
            UNAVAILABLE.incrementAndGet();
            ModLog.logThrottled(KEY_NO_CAPABILITY, ModLog.TICK_INTERVAL, ModLog.ATTACK,
                    "RootSever 不可用：没有运行期类枚举能力（agent 未安装/未接通），断根被跳过");
            return false;
        }
        if (!allowScanThisTick(level)) {
            ModLog.logThrottled("SeverEngine.scanPerTick", ModLog.TICK_INTERVAL, ModLog.ATTACK,
                    "RootSever 跳过：本 tick 的扫描配额已用完（"
                            + SeverOptions.maxScansPerTick() + " 次/tick）");
            return false;
        }
        LAST_ATTEMPT.put(target.getUUID(), now);
        ATTEMPTS.incrementAndGet();
        ModLog.log(ModLog.ATTACK, "RootSever 开始 | 来源=" + reason
                + " uuid=" + target.getUUID() + " type=" + target.getClass().getName()
                + " 口径=" + SeverOptions.describe(playerId));

        SeverOptions.Mode mode = SeverOptions.mode(playerId);
        SeverScan.Result result = SeverScan.scan(target, classes, SeverOptions.limits(), MOD_LOG);
        HITS.addAndGet(result.hits.size());
        ModLog.log(ModLog.ATTACK, "RootSever 扫描 | 来源=" + reason + " " + result.summary());
        int logged = 0;
        for (SeverScan.Hit hit : result.hits) {
            if (logged++ >= MAX_LOGGED_HITS) {
                ModLog.log(ModLog.ATTACK, "RootSever 其余命中省略 " + (result.hits.size() - MAX_LOGGED_HITS) + " 条");
                break;
            }
            MOD_LOG.hit("FIND " + hit.summarize());
        }
        if (result.hits.isEmpty()) {
            // "根容器装的对象完全不回指实体"的兜底（典型：Flashfur 的静态列表）。
            int fallbackActed = fallbackToHolder(target, classes, player, reason);
            if (fallbackActed > 0) {
                ACTED.addAndGet(fallbackActed);
                // 目标本身也走一次完整移除（可能它就是被清掉的持有者/代理）。
                if (SeverOptions.removeEntity(playerId)) {
                    hardRemoveEntity(target, reason + "/fallback");
                }
                ModLog.log(ModLog.ATTACK, "RootSever 完成（兜底清持有类） | 来源=" + reason
                        + " acted=" + fallbackActed + " hits=0"
                        + " 已走实体移除=" + SeverOptions.removeEntity(playerId));
                return true;
            }
            ModLog.log(ModLog.ATTACK, "RootSever 没有命中静态容器（根可能不在静态字段里，或持有类还没加载） | 来源=" + reason);
            // 不可杀目标（血量 Infinity / 超大）连静态根都找不到时，不能等 10s 冷却后的下一次攻击：
            // 直接走实体移除，至少先把它从世界里拿掉；若之后被隐藏的根重建，下一轮会再处理。
            if (SeverOptions.removeEntity(playerId) && isUnkillableSuspect(target)) {
                hardRemoveEntity(target, reason + "/no-root-unkillable");
                ModLog.log(ModLog.ATTACK, "RootSever 未找到根但目标疑似不可杀（health="
                        + safeHealth(target) + "），已直接移除 | 来源=" + reason);
                return true;
            }
            return false;
        }
        if (mode == SeverOptions.Mode.FIND) {
            ModLog.log(ModLog.ATTACK, "RootSever 只报告模式：不执行手术 | 来源=" + reason
                    + " hits=" + result.hits.size());
            return false;
        }

        int acted = SeverSurgery.sever(result, target, MOD_LOG);
        if (acted == 0) {
            // 手术被跳过（v1 门槛：混合大 Map / 命中不是真正的根 / 容器被保护等）。
            // 以前这里直接返回、把目标留着等 10s 冷却后的下一次攻击——实测会出现 20s+ 的
            // "打了没反应"。现在：先试兜底持有类；仍不行就按"不可杀目标"直接移除实体。
            int fallbackActed = fallbackToHolder(target, classes, player, reason + "/surgery-skipped");
            if (fallbackActed > 0) {
                ACTED.addAndGet(fallbackActed);
                if (SeverOptions.removeEntity(playerId)) {
                    hardRemoveEntity(target, reason + "/surgery-skipped/fallback");
                }
                ModLog.log(ModLog.ATTACK, "RootSever 手术被跳过，改走兜底持有类成功 | 来源=" + reason
                        + " acted=" + fallbackActed + " hits=" + result.hits.size());
                return true;
            }
            if (SeverOptions.removeEntity(playerId)) {
                hardRemoveEntity(target, reason + "/surgery-skipped");
            }
            ModLog.log(ModLog.ATTACK, "RootSever 手术被跳过（hits=" + result.hits.size()
                    + " acted=0），已直接移除目标（根若仍在可能被重建） | 来源=" + reason);
            return true;
        }
        ACTED.addAndGet(acted);
        // BFS 命中时 SeverSurgery 只摘"通向本次目标的那一条引用链"（其它 boss 元素、落盘、
        // 同包代理都不动），而 /starsword rootclass 是整表替换 + 同包孤儿 + 清落盘。
        // 如果命中的静态根属于"目标同包的持有类"，这里补一次完整 rootclass，让剑攻击与命令语义对齐；
        // 否则就是"剑只摘一条链、命令清干净"的差异来源。
        Class<?> holderFromHits = holderClassFromHits(result, target);
        if (holderFromHits != null) {
            int holderActed = trySeverClass(holderFromHits.getName(), player, reason + "/post-surgery-holder");
            if (holderActed > 0) {
                ACTED.addAndGet(holderActed);
                ModLog.log(ModLog.ATTACK, "RootSever BFS 后补清持有类 | holder="
                        + holderFromHits.getName() + " acted=" + holderActed + " 来源=" + reason);
            }
        }
        if (SeverOptions.removeEntity(playerId)) {
            // 断根做完后，目标往往已是"空壳"：final remove(RemovalReason) + 清列表档
            // （字段级身份清扫 L1/L2/L3/L4 + 直写 removalReason/levelCallback + 回读验证 + 客户端移除包）。
            // 关键：Flashfur 代理把可覆写的 remove/setRemoved 掏空，必须直调 final 的那个；
            // 正确性不依赖它——真正的兜底是 EntityRemover 的字段清扫。
            hardRemoveEntity(target, reason + "/post-sever");
        }
        ModLog.log(ModLog.ATTACK, "RootSever 完成 | 来源=" + reason + " acted=" + acted
                + " hits=" + result.hits.size()
                + " 已走实体移除=" + SeverOptions.removeEntity(playerId)
                + " health=" + safeHealth(target));
        return true;
    }

    /**
     * {@code severclass} / {@code rootclass}：按"持有类"清静态容器（目标实体可能根本不存在时的兜底）。
     *
     * <p>典型用例：Flashfur 的根是 {@code MetapotentFlashfurLevel.metapotentFlashfurList}
     * （静态 final 受保护列表），而静态根 BFS 要求"能到达目标实体"——如果列表里装的是
     * 控制器对象且不直接引用实体，{@link #trySever} 会 hits=0；此时用"按类清静态容器"。
     *
     * <p>清完容器后还会（默认开）：
     * ① 顺着被清元素引用移除同包代理实体；② 同包孤儿实体扫描兜底；
     * ③ 调持有类的 {@code clearDirectory(MinecraftServer, String)} 清存档目录。
     *
     * @param classNameToken 全限定名，或能唯一匹配的类名子串（如 {@code MetapotentFlashfurLevel}）
     * @param player         发起者；{@code null} 表示控制台/无玩家上下文（按全局默认值）
     * @param reason         调用来源，写日志用
     * @return 成功替换/清空的静态容器数（{@code FIND} 模式下恒为 0，只打印 FOUND）
     */
    public static int trySeverClass(String classNameToken, @Nullable Player player, String reason) {
        try {
            if (classNameToken == null || classNameToken.isBlank()) {
                return 0;
            }
            UUID playerId = player == null ? null : player.getUUID();
            if (!SeverOptions.enabled(playerId)) {
                ModLog.logThrottled("SeverEngine.classDisabled", ModLog.TICK_INTERVAL, ModLog.ATTACK,
                        "RootSever rootclass 跳过：断根总闸关闭");
                return 0;
            }
            Class<?>[] classes = LoadedClassProvider.loadedClasses();
            if (classes.length == 0) {
                ModLog.logThrottled(KEY_NO_CAPABILITY, ModLog.TICK_INTERVAL, ModLog.ATTACK,
                        "RootSever 不可用：没有运行期类枚举能力（agent 未安装/未接通），rootclass 被跳过");
                return 0;
            }
            String token = classNameToken.trim();
            Class<?> target = SeverReflect.findClassByToken(classes, token);
            if (target == null) {
                ModLog.log(ModLog.ATTACK, "RootSever rootclass 找不到唯一类 | token=" + token
                        + " 候选=" + SeverReflect.classNamesContaining(classes, token, 10)
                        + "（换成全限定名或更精确的子串再试）");
                return 0;
            }
            boolean write = SeverOptions.mode(playerId) == SeverOptions.Mode.SEVER;
            // 无论这次清空是否成功（列表可能早已为空），都把"持有类 ↔ 实体家族 stem"登记进自动探测缓存：
            // 手动 /starsword rootclass 之后，剑攻击的 autoHolderFallback 才能继续命中（否则容器空 + 无缓存
            // → 自动探测必然失败，表现就是"命令能清、剑清不掉"）。
            if (write) {
                registerAutoHolderCache(target);
            }
            // 先快照容器元素：清空列表后，元素里持有的代理实体引用是移除"静止残影"的唯一线索。
            List<Object> containerElements = write
                    ? SeverSurgery.snapshotStaticContainerElements(target, 512)
                    : List.of();
            ModLog.log(ModLog.ATTACK, "RootSever rootclass 开始 | 来源=" + reason
                    + " token=" + token + " class=" + target.getName() + " write=" + write
                    + " 容器元素快照=" + containerElements.size());
            int replaced = SeverSurgery.severClass(target, write, MOD_LOG);
            int removedEntities = 0;
            if (write && SeverOptions.removeOrphanEntities()) {
                removedEntities += removeReachableEntities(containerElements, target, reason);
                removedEntities += removeOrphanEntities(target, reason);
                if (removedEntities > 0) {
                    ENTITIES_REMOVED.addAndGet(removedEntities);
                }
            }
            if (write && SeverOptions.clearHolderPersistence()) {
                clearHolderPersistence(target, reason);
            }
            if (write && replaced > 0) {
                ACTED.addAndGet(replaced);
            }
            if (write && (replaced > 0 || removedEntities > 0)) {
                scheduleHolderPurge(target);
            }
            ModLog.log(ModLog.ATTACK, "RootSever rootclass 完成 | class=" + target.getName()
                    + " write=" + write + " replaced=" + replaced
                    + " 清理实体=" + removedEntities + " 来源=" + reason);
            return replaced;
        } catch (Throwable t) {
            ModLog.log(ModLog.ATTACK, "RootSever[ERROR] rootclass 流程抛异常，已吞掉 | token="
                    + classNameToken + " 异常=" + t);
            return 0;
        }
    }

    // ===================== 断根后清理窗口 =====================

    /**
     * 成功 rootclass 后开启/续期"断根后清理窗口"：窗口期内每 server tick 再清一次同一持有类
     * （字段 + 旧容器就地清空）并移除同包孤儿实体。
     *
     * <p>解决实测问题：Flashfur 的 Boss 本体每 tick 都会重建代理实体，单次 rootclass 只清掉
     * "此刻看得见的那一只"，所以剑攻击/第一次命令看起来"没清干净、要两次"。
     */
    private static void scheduleHolderPurge(Class<?> holder) {
        if (holder == null) {
            return;
        }
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        long now = server == null ? -1L : server.getTickCount();
        PURGE_HOLDER = holder;
        PURGE_UNTIL_TICK = now < 0 ? -1L : now + PURGE_WINDOW_TICKS;
        PURGE_LAST_LOG_TICK = -1L;
        ModLog.log(ModLog.ATTACK, "RootSever 开启断根后清理窗口 | holder=" + holder.getName()
                + " ticks=" + PURGE_WINDOW_TICKS
                + (now < 0 ? "（拿不到服务端 tick，窗口禁用）" : ""));
    }

    /**
     * 每 server tick 调一次（{@code ModForgeEvents.onServerTickStart}）。
     * 窗口期内持续清持有类 + 同包孤儿实体；没有重建时开销只有一次容器替换 + 一次实体遍历。
     */
    public static void tickPostSeverPurge(@Nullable MinecraftServer server) {
        Class<?> holder = PURGE_HOLDER;
        if (holder == null || server == null) {
            return;
        }
        long now = server.getTickCount();
        if (PURGE_UNTIL_TICK >= 0 && now > PURGE_UNTIL_TICK) {
            PURGE_HOLDER = null;
            ModLog.log(ModLog.ATTACK, "RootSever 断根后清理窗口结束 | holder=" + holder.getName());
            return;
        }
        int replaced;
        int removed;
        try {
            replaced = SeverSurgery.severClass(holder, true, SeverLog.NONE);
            removed = removeOrphanEntities(holder, "post-sever-purge");
        } catch (Throwable t) {
            PURGE_HOLDER = null;
            ModLog.log(ModLog.ATTACK, "RootSever 断根后清理窗口异常，已停止 | holder=" + holder.getName()
                    + " 异常=" + t);
            return;
        }
        if (replaced > 0 || removed > 0) {
            if (removed > 0) {
                ENTITIES_REMOVED.addAndGet(removed);
            }
            long lastLog = PURGE_LAST_LOG_TICK;
            if (lastLog < 0 || now - lastLog >= PURGE_LOG_INTERVAL_TICKS) {
                PURGE_LAST_LOG_TICK = now;
                ModLog.log(ModLog.ATTACK, "RootSever 断根后清理窗口：又清了一轮 | holder=" + holder.getName()
                        + " replaced=" + replaced + " 清理实体=" + removed
                        + " 剩余t=" + (PURGE_UNTIL_TICK < 0 ? "?" : PURGE_UNTIL_TICK - now));
            }
        }
    }

    // ===================== 状态 / 统计 =====================

    /** 当前是否具备运行期类枚举能力（只读状态，不触发全量枚举）。 */
    public static boolean capabilityAvailable() {
        return LoadedClassProvider.available();
    }

    /** 主动探测一次"能否枚举已加载类"（会触发一次枚举 + 1.5s 快照缓存）。 */
    public static boolean probeCapability() {
        return LoadedClassProvider.loadedClasses().length > 0;
    }

    /** 服务端停止时清空冷却表与统计（避免换存档后旧 UUID 残留）。 */
    public static void clearState() {
        LAST_ATTEMPT.clear();
        FAST_HOLDER_ATTEMPT.clear();
        AUTO_HOLDER_CACHE.clear();
        PURGE_HOLDER = null;
        PURGE_UNTIL_TICK = -1L;
        PURGE_LAST_LOG_TICK = -1L;
        currentGameTick = Long.MIN_VALUE;
        scansThisTick = 0;
        ATTEMPTS.set(0L);
        HITS.set(0L);
        ACTED.set(0L);
        UNAVAILABLE.set(0L);
        ENTITIES_REMOVED.set(0L);
    }

    /** 统计快照，写状态/调试用。 */
    public static String stats() {
        return "尝试=" + ATTEMPTS.get() + " 命中合计=" + HITS.get()
                + " 手术合计=" + ACTED.get() + " 清理实体=" + ENTITIES_REMOVED.get()
                + " 能力缺失跳过=" + UNAVAILABLE.get();
    }

    /** 组合描述：能力 + 开关口径 + 统计。 */
    public static String describe(@Nullable Player player) {
        UUID playerId = player == null ? null : player.getUUID();
        return "能力=" + capabilityAvailable()
                + " " + SeverOptions.describe(playerId)
                + " stats={" + stats() + "}";
    }

    // ===================== 内部 =====================

    /**
     * 每 tick 扫描配额：同一服务端 tick 内最多 {@link SeverOptions#maxScansPerTick()} 次扫描。
     *
     * <p>保护场景：Shift+右键清场会在同一个 tick 里对半径内所有生物逐个调用 {@code executeFullAttack}，
     * 如果每只都扫一遍静态根，服务端会卡死。默认 1 次/tick；需要更强覆盖时用
     * {@code -Dstar_sword.sever.maxScansPerTick=...} 调大。
     */
    private static boolean allowScanThisTick(ServerLevel level) {
        long tick;
        try {
            tick = level.getGameTime();
        } catch (Throwable t) {
            return true;
        }
        if (tick != currentGameTick) {
            currentGameTick = tick;
            scansThisTick = 0;
        }
        if (scansThisTick >= SeverOptions.maxScansPerTick()) {
            return false;
        }
        scansThisTick++;
        return true;
    }

    /**
     * {@code find} 无命中时，按 {@link SeverOptions#fallbackClassTokens()} 逐个执行 {@code rootclass}。
     *
     * <p>用途：像 Flashfur 这种"静态根容器里装的对象不引用实体"的形态，BFS 永远到不了实体；
     * 只能按持有类清静态容器。默认 token 列表为空，不会误伤。
     */
    private static int severFallbackClassTokens(@Nullable Player player, String reason) {
        String[] tokens = SeverOptions.fallbackClassTokens();
        if (tokens.length == 0) {
            return 0;
        }
        int acted = 0;
        for (String token : tokens) {
            try {
                ModLog.log(ModLog.ATTACK, "RootSever 兜底：尝试按持有类清静态容器 token=" + token
                        + " 来源=" + reason);
                acted += trySeverClass(token, player, reason + "/fallback");
            } catch (Throwable t) {
                ModLog.log(ModLog.ATTACK, "RootSever 兜底 rootclass 失败 token=" + token + " 异常=" + t);
            }
        }
        return acted;
    }

    /**
     * 兜底清持有类：显式 token 优先；没配 token 时自动探测同包持有类（{@code autoHolderFallback}）。
     *
     * <p>命中后返回实际清掉的容器数；0 表示没有可用持有类（调用方可以决定"直接移除实体"）。
     */
    private static int fallbackToHolder(Entity target, Class<?>[] classes,
                                        @Nullable Player player, String reason) {
        int acted = severFallbackClassTokens(player, reason);
        if (acted == 0 && SeverOptions.autoHolderFallback()) {
            Class<?> holder = autoHolderClass(target, classes);
            if (holder != null) {
                acted += trySeverClass(holder.getName(), player, reason + "/auto-holder");
            }
        }
        return acted;
    }

    /**
     * 冷却期快速兜底：<b>不可杀目标</b>在 {@code cooldownTicks} 内再次被攻击时，不跑 BFS，
     * 只用自动探测缓存（或名字/容器启发式）拿持有类，直接执行一次 {@code trySeverClass}。
     *
     * <p>解决"同一个 UUID 被连续攻击/死亡锁重放时，10s 冷却内剑只有第一下真正断根"的问题；
     * 用 {@link #FAST_HOLDER_COOLDOWN_TICKS} 限频，避免每 tick 重跑同包孤儿扫描。
     *
     * @return 是否真的执行了清持有类（或至少移除了本次目标）
     */
    private static boolean tryFastHolderFallback(Entity target, @Nullable Player player,
                                                 String reason, long now) {
        UUID playerId = player == null ? null : player.getUUID();
        if (!SeverOptions.enabled(playerId)) {
            return false;
        }
        if (!isUnkillableSuspect(target)) {
            return false;
        }
        Long lastFast = FAST_HOLDER_ATTEMPT.get(target.getUUID());
        long throttleNanos = Math.max(1, FAST_HOLDER_COOLDOWN_TICKS) * NANOS_PER_TICK;
        if (lastFast != null && now - lastFast < throttleNanos) {
            return false;
        }
        Class<?>[] classes = LoadedClassProvider.loadedClasses();
        if (classes.length == 0) {
            return false;
        }
        Class<?> holder = autoHolderClass(target, classes);
        if (holder == null) {
            return false;
        }
        FAST_HOLDER_ATTEMPT.put(target.getUUID(), now);
        int replaced = trySeverClass(holder.getName(), player, reason + "/fast-holder");
        boolean removed = false;
        if (SeverOptions.removeEntity(playerId)) {
            removed = hardRemoveEntity(target, reason + "/fast-holder");
        }
        if (replaced > 0) {
            ACTED.addAndGet(replaced);
        }
        if (replaced > 0 || removed) {
            ModLog.log(ModLog.ATTACK, "RootSever 快速兜底：持有类已清 | holder=" + holder.getName()
                    + " replaced=" + replaced + " 已移除目标=" + removed + " 来源=" + reason);
            return true;
        }
        return false;
    }

    /**
     * 把持有类登记进自动探测缓存：
     * <ul>
     *   <li>按静态容器字段的<b>泛型实参</b>取元素类型（{@code ProtectedArrayList<MetapotentFlashfur>}
     *       → {@code MetapotentFlashfur}）；</li>
     *   <li>按类名约定兜底（{@code MetapotentFlashfurLevel} → {@code MetapotentFlashfur}）。</li>
     * </ul>
     *
     * <p>这样即使容器已经被清空（列表 size=0），后续同种实体的剑攻击也能直接命中缓存。
     */
    private static void registerAutoHolderCache(Class<?> holder) {
        if (holder == null) {
            return;
        }
        String pkg;
        try {
            pkg = holder.getPackageName();
        } catch (Throwable t) {
            return;
        }
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        int registered = 0;
        try {
            for (Field field : holder.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                Class<?> element = elementClassOf(field);
                if (element == null || element.isPrimitive()) {
                    continue;
                }
                // 只登记"同包家族"元素类型，避免把 List<String>/Map<UUID,…> 之类当成实体家族缓存键。
                String elementPkg;
                try {
                    elementPkg = element.getPackageName();
                } catch (Throwable t) {
                    continue;
                }
                if (!pkg.equals(elementPkg)) {
                    continue;
                }
                String stem = targetStem(element);
                if (stem.length() < 4) {
                    continue;
                }
                AUTO_HOLDER_CACHE.putIfAbsent(pkg + "|" + stem, holder);
                registered++;
            }
        } catch (Throwable ignored) {
        }
        try {
            String simple = holder.getSimpleName();
            for (String suffix : HOLDER_SUFFIXES) {
                if (simple.endsWith(suffix) && simple.length() > suffix.length() + 3) {
                    AUTO_HOLDER_CACHE.putIfAbsent(
                            pkg + "|" + simple.substring(0, simple.length() - suffix.length()), holder);
                    registered++;
                }
            }
        } catch (Throwable ignored) {
        }
        if (registered > 0) {
            ModLog.log(ModLog.ATTACK, "RootSever 持有类探测缓存已登记 | holder=" + holder.getName()
                    + " 条目=" + registered);
        }
    }

    /** 静态容器字段的"元素类型"：数组取 componentType，Collection/Map 取第一个泛型实参。 */
    private static Class<?> elementClassOf(Field field) {
        try {
            Class<?> type = field.getType();
            if (type.isArray()) {
                return type.getComponentType();
            }
            if (Collection.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type)) {
                Type generic = field.getGenericType();
                if (generic instanceof ParameterizedType parameterized) {
                    for (Type arg : parameterized.getActualTypeArguments()) {
                        if (arg instanceof Class<?> argClass) {
                            return argClass;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 自动探测"持有类"：在<b>目标实体同包</b>的已加载类里找"静态容器装着与实体同名前缀对象"的类。
     *
     * <p>典型：{@code MetapotentFlashfurEntity}（同包）→ {@code MetapotentFlashfurLevel} 的静态列表里
     * 装着 {@code MetapotentFlashfur}；这就是它的存在定义根。唯一命中才执行，多个候选只记日志不猜。
     *
     * <p>容器非空匹配失败时，再按<b>类名约定</b>兜底（同包 + 名字以 stem 开头 + 后缀在白名单 +
     * 有静态容器字段），例如列表已空时仍能认出 {@code MetapotentFlashfurLevel}。
     *
     * <p>会缓存探测结果：列表被清空后"容器里装着同名前缀对象"不再成立，但根类仍是同一个；
     * 同种实体再次出现时直接用缓存执行 rootclass（同包孤儿扫描会清掉新代理）。
     * 缓存也由 {@link #trySeverClass}（含手动 {@code /starsword rootclass}）写入。
     */
    private static Class<?> autoHolderClass(Entity target, Class<?>[] classes) {
        if (target == null || classes == null || classes.length == 0) {
            return null;
        }
        String pkg = target.getClass().getPackageName();
        String stem = targetStem(target.getClass());
        if (pkg == null || pkg.isEmpty() || stem.length() < 4) {
            return null;
        }
        String cacheKey = pkg + "|" + stem;
        Class<?> cached = AUTO_HOLDER_CACHE.get(cacheKey);
        if (cached != null) {
            ModLog.log(ModLog.ATTACK, "RootSever 自动持有类探测命中（缓存） | target="
                    + target.getClass().getName() + " holder=" + cached.getName() + " stem=" + stem);
            return cached;
        }
        Class<?> found = null;
        List<String> candidates = new ArrayList<>();
        for (Class<?> candidate : classes) {
            if (candidate == null || candidate == target.getClass()) {
                continue;
            }
            String candidatePkg;
            try {
                candidatePkg = candidate.getPackageName();
            } catch (Throwable t) {
                continue;
            }
            if (!pkg.equals(candidatePkg)) {
                continue;
            }
            if (!staticContainerMatches(candidate, stem)) {
                continue;
            }
            if (found == null) {
                found = candidate;
            } else if (found != candidate) {
                if (candidates.isEmpty()) {
                    candidates.add(found.getName());
                }
                candidates.add(candidate.getName());
            }
        }
        if (found == null) {
            Class<?> named = holderByNamingConvention(target.getClass(), stem, classes);
            if (named != null) {
                ModLog.log(ModLog.ATTACK, "RootSever 自动持有类探测命中（命名约定） | target="
                        + target.getClass().getName() + " holder=" + named.getName() + " stem=" + stem);
                AUTO_HOLDER_CACHE.put(cacheKey, named);
                return named;
            }
            return null;
        }
        if (!candidates.isEmpty()) {
            ModLog.log(ModLog.ATTACK, "RootSever 自动持有类探测：同包有多个候选，不猜 | stem=" + stem
                    + " 候选=" + candidates);
            return null;
        }
        ModLog.log(ModLog.ATTACK, "RootSever 自动持有类探测命中 | target=" + target.getClass().getName()
                + " holder=" + found.getName() + " stem=" + stem);
        AUTO_HOLDER_CACHE.put(cacheKey, found);
        return found;
    }

    /** 该类的某个静态容器里，是否存在"简单名与实体同名前缀一致"的元素。 */
    private static boolean staticContainerMatches(Class<?> holder, String stem) {
        Field[] fields;
        try {
            fields = holder.getDeclaredFields();
        } catch (Throwable t) {
            return false;
        }
        for (Field field : fields) {
            if (!Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            try {
                if (field.getType().isPrimitive()) {
                    continue;
                }
            } catch (Throwable t) {
                continue;
            }
            Object value;
            try {
                value = SeverReflect.staticValue(field);
            } catch (Throwable t) {
                continue;
            }
            if (value == null || !SeverStorage.isContainer(value)) {
                continue;
            }
            int size = SeverStorage.sizeOfContainer(value);
            if (size <= 0) {
                continue;
            }
            for (Object element : sampleElements(value, 32)) {
                if (element == null) {
                    continue;
                }
                String simple;
                try {
                    simple = element.getClass().getSimpleName();
                } catch (Throwable t) {
                    continue;
                }
                if (simple.isEmpty()) {
                    continue;
                }
                if (simple.equals(stem) || simple.startsWith(stem) || stem.startsWith(simple)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 按类名约定找持有类（容器已空时的兜底）：同包 + simpleName 以 stem 开头 + 后缀在
     * {@link #HOLDER_SUFFIXES} 白名单 + 至少有一个静态容器字段。唯一命中才返回，多个只记日志不猜。
     */
    private static Class<?> holderByNamingConvention(Class<?> targetClass, String stem, Class<?>[] classes) {
        if (targetClass == null || stem == null || stem.length() < 4 || classes == null) {
            return null;
        }
        String pkg;
        try {
            pkg = targetClass.getPackageName();
        } catch (Throwable t) {
            return null;
        }
        if (pkg == null || pkg.isEmpty()) {
            return null;
        }
        List<Class<?>> matches = new ArrayList<>();
        for (Class<?> candidate : classes) {
            if (candidate == null || candidate == targetClass) {
                continue;
            }
            String candidatePkg;
            String simple;
            try {
                candidatePkg = candidate.getPackageName();
                simple = candidate.getSimpleName();
            } catch (Throwable t) {
                continue;
            }
            if (!pkg.equals(candidatePkg) || simple.isEmpty() || simple.length() <= stem.length()) {
                continue;
            }
            if (!simple.startsWith(stem)) {
                continue;
            }
            if (!isHolderSuffix(simple.substring(stem.length()))) {
                continue;
            }
            if (!hasStaticContainer(candidate)) {
                continue;
            }
            if (!matches.contains(candidate)) {
                matches.add(candidate);
            }
        }
        if (matches.size() == 1) {
            return matches.get(0);
        }
        if (matches.size() > 1) {
            List<String> names = new ArrayList<>();
            for (Class<?> match : matches) {
                names.add(match.getName());
            }
            ModLog.log(ModLog.ATTACK, "RootSever 自动持有类命名约定：同包有多个候选，不猜 | stem=" + stem
                    + " 候选=" + names);
        }
        return null;
    }

    private static boolean isHolderSuffix(String suffix) {
        for (String allowed : HOLDER_SUFFIXES) {
            if (allowed.equals(suffix)) {
                return true;
            }
        }
        return false;
    }

    /** 类上是否声明了"静态容器字段"（数组 / Collection / Map），用于把候选限制在真正像持有类的那几个。 */
    private static boolean hasStaticContainer(Class<?> holder) {
        Field[] fields;
        try {
            fields = holder.getDeclaredFields();
        } catch (Throwable t) {
            return false;
        }
        for (Field field : fields) {
            try {
                if (!Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                Class<?> type = field.getType();
                if (type.isArray() || Collection.class.isAssignableFrom(type)
                        || Map.class.isAssignableFrom(type)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /**
     * 从 BFS 命中里推断"持有类"：静态根字段的声明类，若与目标实体同包、名字与 stem 有前缀关系，
     * 就认为它是持有类（典型：{@code MetapotentFlashfurLevel#metapotentFlashfurList}）。
     * 用于 BFS 手术成功后补一次完整 rootclass（整表 + 同包孤儿 + 落盘）。
     */
    private static Class<?> holderClassFromHits(SeverScan.Result result, Entity target) {
        if (result == null || target == null) {
            return null;
        }
        String pkg;
        try {
            pkg = target.getClass().getPackageName();
        } catch (Throwable t) {
            return null;
        }
        if (pkg == null || pkg.isEmpty()) {
            return null;
        }
        String stem = targetStem(target.getClass());
        Class<?> holder = null;
        for (SeverScan.Hit hit : result.hits) {
            Field rootField = hit.rootField;
            if (rootField == null || !Modifier.isStatic(rootField.getModifiers())) {
                continue;
            }
            Class<?> declaring;
            try {
                declaring = rootField.getDeclaringClass();
            } catch (Throwable t) {
                continue;
            }
            if (declaring == null || declaring == target.getClass()) {
                continue;
            }
            String declaringPkg;
            String simple;
            try {
                declaringPkg = declaring.getPackageName();
                simple = declaring.getSimpleName();
            } catch (Throwable t) {
                continue;
            }
            if (!pkg.equals(declaringPkg) || simple.isEmpty()) {
                continue;
            }
            if (!(simple.startsWith(stem) || stem.startsWith(simple))) {
                continue;
            }
            // 只认"真的声明了静态容器字段"的同包类，避免把随便一个同前缀的辅助类当成持有类去清。
            if (!hasStaticContainer(declaring)) {
                continue;
            }
            if (holder == null) {
                holder = declaring;
            } else if (holder != declaring) {
                ModLog.log(ModLog.ATTACK, "RootSever BFS 命中多个同包候选持有类，取第一个 | first="
                        + holder.getName() + " another=" + declaring.getName());
                break;
            }
        }
        return holder;
    }

    /** 实体类简单名去掉常见后缀，得到"家族 stem"（MetapotentFlashfurEntity → MetapotentFlashfur）。 */
    private static String targetStem(Class<?> targetClass) {
        String simple = targetClass.getSimpleName();
        for (String suffix : new String[]{"ProxyEntity", "LivingEntity", "Entity", "Proxy", "Mob"}) {
            if (simple.endsWith(suffix) && simple.length() > suffix.length() + 2) {
                return simple.substring(0, simple.length() - suffix.length());
            }
        }
        return simple;
    }

    /** 取样容器元素（数组 / Map values / Collection），最多 max 个。 */
    private static List<Object> sampleElements(Object container, int max) {
        List<Object> out = new ArrayList<>();
        if (container == null || max <= 0) {
            return out;
        }
        try {
            if (container.getClass().isArray()) {
                int len = Math.min(Array.getLength(container), max);
                for (int i = 0; i < len; i++) {
                    Object element = Array.get(container, i);
                    if (element != null) {
                        out.add(element);
                    }
                }
            } else if (container instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (out.size() >= max) {
                        break;
                    }
                    if (entry.getValue() != null) {
                        out.add(entry.getValue());
                    }
                }
            } else if (container instanceof java.util.Collection<?> collection) {
                for (Object element : collection) {
                    if (out.size() >= max) {
                        break;
                    }
                    if (element != null) {
                        out.add(element);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * 从实体对象图里找 {@link ServerBossEvent} 并清玩家列表（Flashfur：entity.metapotentFlashfur.bossEvent）。
     * 只遍历字段、不跟随其它实体/Level，节点与深度都有限，避免把对象图走穿。
     */
    private static void cleanupBossEventsAround(Object seed, int maxDepth, String reason) {
        if (seed == null) {
            return;
        }
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<BossBfsNode> queue = new ArrayDeque<>();
        queue.add(new BossBfsNode(seed, 0));
        boolean cleaned = false;
        while (!queue.isEmpty() && visited.size() < 512) {
            BossBfsNode node = queue.poll();
            if (node == null || node.value == null || !visited.add(node.value)) {
                continue;
            }
            Object o = node.value;
            if (o instanceof ServerBossEvent bossEvent) {
                try {
                    bossEvent.removeAllPlayers();
                    bossEvent.setVisible(false);
                    cleaned = true;
                } catch (Throwable ignored) {
                }
                continue;
            }
            if (node.depth >= maxDepth) {
                continue;
            }
            if (o instanceof Level || o instanceof Class || o instanceof ClassLoader
                    || o instanceof String || o instanceof MinecraftServer) {
                continue;
            }
            if (o instanceof Entity && o != seed) {
                // 不跟随到别的实体
                continue;
            }
            try {
                for (Field field : SeverReflect.instanceFields(o.getClass())) {
                    Object value = SeverReflect.instanceValue(o, field);
                    if (value != null) {
                        queue.add(new BossBfsNode(value, node.depth + 1));
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (cleaned) {
            ModLog.log(ModLog.ATTACK, "RootSever 已清理 BOSS 血条（对象图，removeAllPlayers+setVisible false）"
                    + " | 来源=" + reason);
        }
    }

    private static final class BossBfsNode {
        final Object value;
        final int depth;

        BossBfsNode(Object value, int depth) {
            this.value = value;
            this.depth = depth;
        }
    }

    /**
     * 顺着"被清空容器的元素"引用，找出真正的代理实体并移除。
     *
     * <p>Flashfur：列表元素 {@code MetapotentFlashfur} 里有 {@code metapotentFlashfurProxy}
     * （{@code MetapotentFlashfurEntity}）——清列表只会让渲染消失，代理实体还在世界里
     * （碰撞箱/血条/粒子残留）。这里只移除<b>与持有类同包</b>的非玩家实体，避免误伤别的模组。
     * 同时会清理途中遇到的 {@link ServerBossEvent}（BOSS 血条）。
     */
    private static int removeReachableEntities(List<Object> seeds, Class<?> holder, String reason) {
        if (seeds == null || seeds.isEmpty() || holder == null) {
            return 0;
        }
        String pkg = holder.getPackageName();
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Object> queue = new ArrayDeque<>(seeds);
        List<Entity> found = new ArrayList<>();
        while (!queue.isEmpty() && visited.size() < MAX_REACHABLE_NODES) {
            Object o = queue.poll();
            if (o == null || !visited.add(o)) {
                continue;
            }
            if (o instanceof Entity entity) {
                // 走到实体就停：只收同包、非玩家的代理实体。
                // 不用 isRemoved() 过滤——目标模组可能把"逻辑已移除但物理还在"的实体标成 isRemoved，
                // 用它做闸门会漏掉真正需要清理的静止残影。
                if (!(entity instanceof Player) && pkg.equals(entity.getClass().getPackageName())) {
                    found.add(entity);
                }
                continue;
            }
            if (o instanceof ServerBossEvent bossEvent) {
                // Flashfur 的 {@code MetapotentFlashfur.bossEvent} 是 ServerBossEvent：
                // 实体移除后如果不清玩家列表，客户端 BOSS 血条会一直留着。
                try {
                    bossEvent.removeAllPlayers();
                    bossEvent.setVisible(false);
                    ModLog.log(ModLog.ATTACK, "RootSever 已清理 BOSS 血条（removeAllPlayers+setVisible false）"
                            + " | 来源=" + reason);
                } catch (Throwable t) {
                    ModLog.log(ModLog.ATTACK, "RootSever 清理 BOSS 血条失败 | 异常=" + t);
                }
                continue;
            }
            if (o instanceof Level || o instanceof Class || o instanceof ClassLoader
                    || o instanceof String || o instanceof MinecraftServer) {
                continue;
            }
            try {
                for (Field field : SeverReflect.instanceFields(o.getClass())) {
                    Object value = SeverReflect.instanceValue(o, field);
                    if (value != null) {
                        queue.add(value);
                    }
                }
            } catch (Throwable ignored) {
                // 单个对象反射失败不影响其它元素
            }
        }
        int removed = 0;
        for (Entity entity : found) {
            if (hardRemoveEntity(entity, reason + "/reachable")) {
                removed++;
            }
        }
        if (removed > 0) {
            ModLog.log(ModLog.ATTACK, "RootSever rootclass 顺着容器元素移除了代理实体 " + removed
                    + " 个 | class=" + holder.getName() + " 来源=" + reason);
        }
        return removed;
    }

    /**
     * 兜底：清掉"与持有类同包"的孤儿实体。
     *
     * <p>用于清理<b>已经被清空列表、但代理实体还卡在世界里</b>的场面（用户实测的静止透明实体）：
     * 此时容器元素快照为空，只能按包扫描。默认开（{@code star_sword.sever.removeOrphanEntities}）。
     */
    private static int removeOrphanEntities(Class<?> holder, String reason) {
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null || holder == null) {
            return 0;
        }
        String pkg = holder.getPackageName();
        int removed = 0;
        for (ServerLevel level : server.getAllLevels()) {
            List<Entity> candidates = new ArrayList<>();
            try {
                for (Entity entity : level.getAllEntities()) {
                    if (entity instanceof Player) {
                        continue;
                    }
                    if (pkg.equals(entity.getClass().getPackageName())) {
                        candidates.add(entity);
                    }
                }
            } catch (Throwable t) {
                ModLog.log(ModLog.ATTACK, "RootSever 孤儿实体扫描失败 level=" + level + " 异常=" + t);
                continue;
            }
            for (Entity entity : candidates) {
                if (hardRemoveEntity(entity, reason + "/orphan")) {
                    removed++;
                }
            }
        }
        if (removed > 0) {
            ModLog.log(ModLog.ATTACK, "RootSever rootclass 清理同包孤儿实体 " + removed
                    + " 个 | package=" + pkg + " 来源=" + reason);
        }
        return removed;
    }

    /**
     * 用实体移除层把实体真正移除：先 best-effort 直调 final {@code setRemoved}（只为止副作用），
     * 再走 {@link EntityRemover} 的<b>字段级身份清扫 L1/L2/L3/L4 + 回读验证</b>（不依赖任何 remove 方法）。
     * 非 LivingEntity 退化为 final remove。
     */
    private static boolean hardRemoveEntity(Entity entity, String reason) {
        if (entity == null) {
            return false;
        }
        // 先清掉实体对象图里能到达的 BOSS 血条（Flashfur：entity.metapotentFlashfur.bossEvent）。
        cleanupBossEventsAround(entity, 3, reason);
        // final setRemoved 只为尽量触发原版副作用（stopRiding/乘客等）；它可能被目标模组再加 mixin 封掉，
        // 所以正确性不依赖它——真正的兜底是 EntityRemover 的字段清扫 + 回读验证。
        boolean finalRemovalCalled = invokeFinalRemoval(entity);
        try {
            if (entity instanceof LivingEntity living && entity.level() instanceof ServerLevel serverLevel) {
                // 字段级身份清扫 + 直写 removalReason/levelCallback + 回读验证（不依赖 remove 方法）。
                EntityRemover.clearFromLists(living, serverLevel);
                ModLog.log(ModLog.ATTACK, "RootSever 移除代理实体 | uuid=" + entity.getUUID()
                        + " type=" + entity.getClass().getName()
                        + " finalRemove=" + finalRemovalCalled + " 来源=" + reason);
                return true;
            }
            if (!finalRemovalCalled) {
                entity.remove(Entity.RemovalReason.KILLED);
            }
            ModLog.log(ModLog.ATTACK, "RootSever 移除非 LivingEntity | uuid=" + entity.getUUID()
                    + " type=" + entity.getClass().getName()
                    + " finalRemove=" + finalRemovalCalled + " 来源=" + reason);
            return true;
        } catch (Throwable t) {
            ModLog.log(ModLog.ATTACK, "RootSever 移除实体失败 | uuid=" + entity.getUUID()
                    + " 异常=" + t + " 来源=" + reason);
            return false;
        }
    }

    /**
     * 反射调用 {@code Entity} 上"void + 1 个 RemovalReason 参数 + final"的方法
     * （1.20.1 里是 {@code m_142467_}，= mojmap {@code remove(RemovalReason)}）。
     *
     * <p>为什么不用 {@code entity.remove(KILLED)}：Flashfur 的代理把可覆写的
     * {@code m_142687_(setRemoved)} 掏空了；final 的 {@code m_142467_} 没被覆写，直调才会生效。
     */
    private static boolean invokeFinalRemoval(Entity entity) {
        Method method = finalRemovalMethod();
        if (method == null) {
            return false;
        }
        try {
            method.invoke(entity, Entity.RemovalReason.KILLED);
            return true;
        } catch (Throwable t) {
            ModLog.log(ModLog.ATTACK, "RootSever 直调 final remove(RemovalReason) 失败 | uuid="
                    + entity.getUUID() + " 异常=" + t);
            return false;
        }
    }

    private static volatile Method finalRemovalMethod;
    private static volatile boolean finalRemovalResolved;

    private static Method finalRemovalMethod() {
        if (finalRemovalResolved) {
            return finalRemovalMethod;
        }
        synchronized (SeverEngine.class) {
            if (finalRemovalResolved) {
                return finalRemovalMethod;
            }
            try {
                // 通用解析：Entity 上 "void + 精确 RemovalReason 参数 + final" 的方法。
                // 1.20.1 生产 SRG = m_142467_（final），开发映射 = remove(RemovalReason)；
                // 可覆写的 setRemoved/m_142687_ 不选（Flashfur 代理把它掏空成空方法）。
                finalRemovalMethod = SeverReflect.findFinalRemovalMethod(
                        Entity.class, Entity.RemovalReason.class);
                if (finalRemovalMethod != null) {
                    ModLog.log(ModLog.ATTACK, "RootSever 已解析 final remove(RemovalReason) | method="
                            + finalRemovalMethod.getDeclaringClass().getName() + "#"
                            + finalRemovalMethod.getName()
                            + " final=" + Modifier.isFinal(finalRemovalMethod.getModifiers()));
                } else {
                    ModLog.log(ModLog.ATTACK, "RootSever 没有找到 final remove(RemovalReason)，"
                            + "实体移除将只走 EntityRemover 的手工 L1/L2/L3 | 候选="
                            + SeverReflect.describeRemovalCandidates(Entity.class,
                                    Entity.RemovalReason.class));
                }
            } catch (Throwable t) {
                ModLog.log(ModLog.ATTACK, "RootSever 解析 final remove(RemovalReason) 失败 | 异常=" + t);
            }
            finalRemovalResolved = true;
            return finalRemovalMethod;
        }
    }

    /**
     * 调用持有类自己的"清存档目录"入口（按签名 {@code static void clearDirectory(MinecraftServer, String)}）。
     *
     * <p>Flashfur：列表为空时 {@code saveMetapotentFlashfurs} 跳过保存，旧文件残留会导致
     * 重进世界时 {@code loadMetapotentFlashfurs} 从文件重建。它提供了官方清理方法，用反射找。
     */
    private static void clearHolderPersistence(Class<?> holder, String reason) {
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null || holder == null) {
            return;
        }
        try {
            Method method = holder.getDeclaredMethod("clearDirectory", MinecraftServer.class, String.class);
            if (!Modifier.isStatic(method.getModifiers())) {
                return;
            }
            method.setAccessible(true);
            method.invoke(null, server, persistenceExtension(holder));
            ModLog.log(ModLog.ATTACK, "RootSever 已调用 " + holder.getName()
                    + ".clearDirectory 清存档目录 | 来源=" + reason);
        } catch (NoSuchMethodException ignored) {
            // 该持有类没有清目录入口：正常（大多数类没有持久化）
        } catch (Throwable t) {
            ModLog.log(ModLog.ATTACK, "RootSever 清持有类存档目录失败 | class="
                    + holder.getName() + " 异常=" + t);
        }
    }

    /**
     * 取持有类的文件扩展名，供 {@code clearDirectory(server, extension)} 使用。
     *
     * <p>Flashfur 的 `clearDirectory` 内部判据是 `fileName.endsWith("." + arg)`（javap 常量池
     * `BootstrapMethods #8 = ".\u0001"`），所以必须传扩展名（`omnimob`），传空字符串不会删任何文件。
     * 优先读持有类的 `FILE_EXTENSION` 静态字段；读不到时回退 {@code omnimob}。
     */
    private static String persistenceExtension(Class<?> holder) {
        try {
            Field field = holder.getDeclaredField("FILE_EXTENSION");
            if (Modifier.isStatic(field.getModifiers()) && field.getType() == String.class) {
                field.setAccessible(true);
                Object value = field.get(null);
                if (value instanceof String extension && !extension.isBlank()) {
                    return extension;
                }
            }
        } catch (Throwable ignored) {
        }
        return "omnimob";
    }

    /** 目标是否"疑似不可杀"（血量 Infinity 或异常大）：用于找不到根时的直接移除兜底。 */
    private static boolean isUnkillableSuspect(Entity target) {
        if (!(target instanceof LivingEntity living)) {
            return false;
        }
        try {
            float health = living.getHealth();
            return Float.isInfinite(health) || health >= 1.0e6F;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 目标是否还"活着"（用于 onlyWhenSurvives）。
     *
     * <p><b>不用 {@code isRemoved()}、也不看 {@code isDeadOrDying()}</b>：
     * 目标模组可能把"不可杀"目标标成 removed / deadOrDying，但实体其实还在、血量是 Infinity；
     * 这时候正是最需要断根的。只看"血量是否 > 0"：
     * 普通已死实体通常已归零 → 跳过；Flashfur 这类 Infinity 血量 → 继续处理。
     */
    private static boolean survives(Entity target) {
        if (target instanceof LivingEntity living) {
            try {
                return living.getHealth() > 0.0F;
            } catch (Throwable t) {
                return true;
            }
        }
        return true;
    }

    private static String safeHealth(Entity target) {
        try {
            if (target instanceof LivingEntity living) {
                return String.valueOf(living.getHealth());
            }
            return "n/a";
        } catch (Throwable t) {
            return "?";
        }
    }
}
