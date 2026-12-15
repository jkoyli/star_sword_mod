package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentConfig;
import cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks;
import cn.autoforged.star_sword_mod_1785589476.util.ReflectionHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.Zombie;

import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>L0 行为探针执行器</b>（白名单全量覆盖，默认开、低频、只观测）。
 *
 * <h2>一句话</h2>
 * 每 {@code contractprobe=<ms>}（默认 60s）在服务端跑一轮：用一组<b>行为探针</b>直接回答
 * "共享契约的语义是否还被替换"，结果只进 {@link AgentStatus} 与日志（新维度
 * {@code FailureReason.SEMANTIC_REPLACED}），<b>不自动处置</b>（处置属于 ⑧ 的 L2）。
 *
 * <h2>为什么是行为探针（设计文档 §3 的修订）</h2>
 * 字节锚点要解析 {@code Code} + 常量池，成本高且能被"锚点保留 + 行为改变"绕过；
 * 行为探针直接测语义，而且判据可以在纯 JDK 下离线断言（见 {@link ContractProbePolicy} 与
 * {@code tools/ContractProbeTest.java}）。字节级取证降级为"判定可疑时才做"
 * （{@link ContractProbeDump}，每项每小时最多一次）。
 *
 * <h2>副作用边界（硬约束）</h2>
 * <ul>
 *   <li>写探针（{@code getHealth} 往返、{@code setHealth}、{@code hurt}、{@code remove}）只落在
 *       <b>沙箱实体</b>上：一个不加入世界的 {@link Zombie}，和一个"加入 → 查询 → 摘除"的临时实体；</li>
 *   <li>玩家只读：只比 {@code isDeadOrDying()/isAlive()} 与字段直读的真实血量；**不做写探针**；</li>
 *   <li>名册只读：只比对存在性权威表与 {@code PlayerList}，**不真的移除**；</li>
 *   <li>所有沙箱实体在<b>同一 tick</b> 内清理，并打 {@code contract.probe.sandbox} 标记
 *       （名字 {@code [contract-probe]}），供清理脚本识别异常残留；</li>
 *   <li>单项异常吞掉并记 {@code contract.probe.error item=...}，不影响其它项。</li>
 * </ul>
 *
 * <h2>频率与预算</h2>
 * 默认 60s 一轮；只在服务端、且至少有一名在线玩家时跑（没有玩家就没有"服务端 tick 稳态"，
 * 也不该在空服上创建临时实体）。单轮总耗时 &gt; {@value ContractProbePolicy#SLOW_ROUND_MILLIS}ms
 * 会打 WARN 并把下一轮周期倍增（最多 8 倍），恢复后自动回到配置值。
 *
 * <p><b>它不做什么</b>：不写别人的字段、不改别人的类、不夺权、不自动修复。
 * L1 的结果裁决（权威血量、存在性账本、移除看门狗、E0–E6）照常独立工作。
 */
public final class ContractProbe {

    /** 探针周期（毫秒）；{@code 0} = 关闭。主配置键。 */
    public static final String PROP_INTERVAL = "star_sword.contractprobe";

    /** 兼容旧前缀（{@code poc} 时代）的别名。 */
    public static final String PROP_INTERVAL_LEGACY = "star_sword.poc.contractprobe";

    /** 单 tick 探针预算（毫秒）：分帧后每 tick 只做预算内的原子步。 */
    public static final String PROP_BUDGET = "star_sword.contractprobe.budget";

    /** 兼容旧前缀的预算别名。 */
    public static final String PROP_BUDGET_LEGACY = "star_sword.poc.contractprobe.budget";

    /** 初始化时读一次（运行期改属性不再生效，与其它开关一致）。 */
    private static final long CONFIGURED_INTERVAL = ContractProbePolicy.parseIntervalMillis(
            firstNonBlank(System.getProperty(PROP_INTERVAL),
                    System.getProperty(PROP_INTERVAL_LEGACY)));

    /** 初始化时读一次的预算（{@code contractprobe.budget}）。 */
    private static final long CONFIGURED_BUDGET = ContractProbePolicy.parseBudgetMillis(
            firstNonBlank(System.getProperty(PROP_BUDGET),
                    System.getProperty(PROP_BUDGET_LEGACY)));

    /** 当前实际周期（可能因超预算被降频）；由 {@code tick} 维护。 */
    private static volatile long intervalMillis = CONFIGURED_INTERVAL;

    /** 下一轮允许执行的时间（{@link System#nanoTime()} 折算的毫秒）；0 = 还没有跑过。 */
    private static final AtomicLong NEXT_ROUND_AT = new AtomicLong(0L);

    // ---- 分帧运行时（只有服务端主线程读写） --------------------------------

    /** 进行中的一轮；{@code null} = 当前没有在跑。 */
    private static volatile ContractProbePolicy.Framer framer;

    /** 进行中一轮的中间结果（完成前绝不 publish）。 */
    private static Map<String, ContractProbePolicy.Judgement> roundResults =
            new LinkedHashMap<>();
    private static Map<String, String> roundDetails = new LinkedHashMap<>();

    /** 进行中一轮使用的世界/内存沙箱（跨 tick 存活，但不加入世界、不参与 tick）。 */
    private static ServerLevel roundLevel;
    private static Zombie memorySandbox;
    private static boolean memoryCreated;
    private static ContractProbePolicy.Cleanup roundMemoryCleanup =
            ContractProbePolicy.Cleanup.NOT_CREATED;
    private static ContractProbePolicy.Cleanup roundWorldCleanup =
            ContractProbePolicy.Cleanup.NOT_CREATED;

    private static long roundStartNanos;
    private static long roundMaxMillis;
    /** 本轮所有原子步的 CPU 耗时之和（毫秒）；用于降频判据，不含跨 tick 的墙钟等待。 */
    private static long roundWorkMillis;
    /** 最近一次被安全丢弃的轮（状态行用）。 */
    private static volatile String lastAbort = "";
    /** 冷启动一次预热点（把类初始化/事件链/实体注册的"首调用"成本挪到无玩家的启动 tick）。 */
    private static volatile boolean warmupDone = false;
    private static volatile long warmupTookMillis = -1L;

    /** L2 限次账本（本会话；不落盘）。 */
    private static final ContractL2Policy.LimitLedger L2_LIMITS =
            new ContractL2Policy.LimitLedger();
    /** 最近一次 L2 计划结果（状态行/测试用）。 */
    private static volatile String lastL2Plan = "尚未计划";
    /** L2 本会话内已停用的类（第一次 ineffective 即停，不重复瞎试）。 */
    private static final java.util.Set<String> L2_STOPPED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 已发出、等生效验证的 L2 写回。 */
    private static volatile String l2PendingItem;
    private static volatile String l2PendingClass;
    private static volatile String l2PendingMethod;
    private static volatile long l2IssuedAt;
    private static volatile long l2IssuedRound;
    private static volatile String l2AgentResult = "";

    private static final AtomicLong ROUNDS = new AtomicLong();
    private static final AtomicLong REPLACEMENTS = new AtomicLong();
    private static final AtomicLong UNREADABLE = new AtomicLong();
    private static final AtomicLong ERRORS = new AtomicLong();

    private static volatile long lastRoundAt;
    private static volatile long lastElapsedMillis;
    private static volatile long lastStartEpochMillis;
    private static volatile Map<String, ContractProbePolicy.Judgement> lastJudgements =
            Collections.emptyMap();
    private static volatile Map<String, String> lastDetails = Collections.emptyMap();
    private static volatile List<String> lastAbnormal = List.of();
    private static volatile String rosterStatus = "未采样";
    private static volatile ContractProbePolicy.Cleanup lastSandbox =
            ContractProbePolicy.Cleanup.NOT_CREATED;

    /** 健康往返写探针使用的已知值（两个不同值，避免"恒等于原值"被误判成正常）。 */
    private static final float ROUNDTRIP_VALUE = 13.0F;
    private static final float SET_HEALTH_VALUE = 9.0F;
    private static final float HURT_BASE = 10.0F;
    private static final float HURT_AMOUNT = 1.0F;

    private ContractProbe() {
    }

    /** 是否启用（{@code contractprobe=0} = 关闭）。 */
    public static boolean enabled() {
        return !ContractProbePolicy.disabled(CONFIGURED_INTERVAL);
    }

    /** 初始化时解析出的配置周期（毫秒）；0 = 关闭。 */
    public static long configuredIntervalMillis() {
        return CONFIGURED_INTERVAL;
    }

    /** 当前实际周期（含降频）。 */
    public static long intervalMillis() {
        return intervalMillis;
    }

    /** 单 tick 预算（毫秒）；配置值被夹到 [{@code MIN_BUDGET_MILLIS}, {@code MAX_BUDGET_MILLIS}]。 */
    public static long budgetMillis() {
        return CONFIGURED_BUDGET;
    }

    /**
     * 每个服务端 tick 调用一次（由 {@code ProtectedEntityWatchdog.tick} 转发，不新增 tick 源）。
     *
     * <p><b>分帧（任务 0）</b>：一轮扫描被拆成 {@link ContractProbePolicy#framedSteps()} 里的
     * 原子步，每个 tick 只做"预算内能装下的步"；一轮可以跨多个 tick，但<b>语义周期</b>
     * 仍由 {@link #CONFIGURED_INTERVAL} 控制。没有在线玩家时：不在跑的轮不会启动，
     * 在跑的轮立即<b>安全丢弃</b>（不 publish 半轮）。
     */
    public static void tick(MinecraftServer server) {
        if (CONFIGURED_INTERVAL <= 0L || server == null) {
            return;
        }
        // 只在服务端主线程跑：探针会 addFreshEntity / remove，跨线程调用会破坏实体表。
        // （本入口由 ProtectedEntityWatchdog 的服务器 tick 转发，native 冗余触发也只声明服务端线程。）
        try {
            if (!server.isSameThread()) {
                return;
            }
        } catch (Throwable t) {
            return;
        }
        // applied 取证结果是非阻塞的：每个 tick 只 stat 一次结果文件（没有 pending 时零成本）。
        try {
            ContractProbeDump.poll();
            l2AgentResult = AgentHooks.consumeContractL2Result();
        } catch (Throwable ignored) {
            // 取证失败绝不影响 L0 判定
        }
        long now = System.nanoTime() / 1_000_000L;
        // 冷启动预热点：第一次在服务端线程上跑探针时，把"类初始化 + 受伤事件链 + 实体注册"
        // 这些首调用成本一次性做掉。它发生在有玩家之前（服务端 tick 已开始、但还没有轮次），
        // 因此**不占用玩家的 tick 预算**；失败只记日志，不影响后续轮次。
        if (!warmupDone) {
            runWarmup(server);
            return;
        }
        ContractProbePolicy.Framer active = framer;
        if (active == null) {
            long next = NEXT_ROUND_AT.get();
            if (next > 0L && now < next) {
                return;
            }
            // O(1) 门：没有在线玩家就不该跑（也就不该构造玩家列表快照）。
            if (onlineCount(server) <= 0) {
                return;
            }
            // 只有一个线程会跑（服务端主线程），CAS 只是防"同一 tick 被两个触发源各调一次"。
            if (!NEXT_ROUND_AT.compareAndSet(next, Long.MAX_VALUE)) {
                return;
            }
            startRound(server, now);
            active = framer;
            if (active == null) {
                return;
            }
        } else {
            // 进行中的轮：玩家全部下线/服务端在停 -> 安全丢弃（保留上一轮的完整结果）。
            if (onlineCount(server) <= 0) {
                abortRound("players-offline");
                return;
            }
        }

        // 新 tick：清零本 tick 的预算计数，并检查整轮是否超时。
        if (!active.beginTick(now, roundMaxMillis)) {
            abortRound(active.abortReason() == null ? "round-timeout" : active.abortReason());
            return;
        }
        try {
            runSlice(server, now);
        } catch (Throwable t) {
            ERRORS.incrementAndGet();
            ModLog.log(ModLog.DEFENSE, "contract.probe.error item=round error="
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
            abortRound("exception");
        }
    }

    /** 当前进行中一轮的 tick 数（0 = 没在跑）；状态行用。 */
    public static int roundTicks() {
        ContractProbePolicy.Framer active = framer;
        return active == null ? 0 : active.ticks();
    }

    /** 最近一次被安全丢弃的轮（{@code players-offline}/{@code round-timeout}/…）；空串 = 无。 */
    public static String lastAbort() {
        return lastAbort;
    }

    // ===================== 分帧执行 =====================

    /**
     * 一次性预热：创建/伤害/清理内存沙箱 + 走一遍世界结构管线，把首调用开销吃掉。
     *
     * <p>发生在启动期（还没有轮次、通常也还没有玩家），因此不会把 40ms 的冷启动
     * 落到第一个玩家 tick 上。只碰沙箱实体；异常只记日志。
     */
    private static void runWarmup(MinecraftServer server) {
        warmupDone = true;
        long start = System.nanoTime();
        ServerLevel level = pickLevel(server);
        Zombie sandbox = null;
        boolean created = false;
        try {
            if (level != null) {
                sandbox = createSandbox(level, "warmup");
                created = sandbox != null;
                if (sandbox != null) {
                    sandbox.invulnerableTime = 0;
                    sandbox.hurtTime = 0;
                    sandbox.hurt(level.damageSources().generic(), 1.0F);
                }
            }
            if (level != null) {
                // 世界结构步的首调用（addFreshEntity / readStructure）也在无玩家时热身。
                probeEntityPipeline(level, new LinkedHashMap<>(), new LinkedHashMap<>());
            }
            // publish 步的冷路径（配置读取/描述字符串/日志格式化）一并预热。
            ContractL2Policy.configuredMode();
            ContractProbeDump.appliedConfigured();
            ContractProbeDump.describeSnapshots();
            AgentHooks.reclaimStatus();
        } catch (Throwable t) {
            ModLog.log(ModLog.DEFENSE, "contract.probe.error item=warmup error="
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            if (sandbox != null) {
                cleanup(level, sandbox, created, "warmup");
            }
            warmupTookMillis = (System.nanoTime() - start) / 1_000_000L;
            ModLog.log(ModLog.DEFENSE, "contract.probe.warmup tookMs=" + warmupTookMillis
                    + " (冷启动一次性；不占玩家 tick 预算)");
        }
    }

    private static void startRound(MinecraftServer server, long nowMs) {
        roundResults = new LinkedHashMap<>();
        roundDetails = new LinkedHashMap<>();
        roundLevel = pickLevel(server);
        memorySandbox = null;
        memoryCreated = false;
        roundMemoryCleanup = ContractProbePolicy.Cleanup.NOT_CREATED;
        roundWorldCleanup = ContractProbePolicy.Cleanup.NOT_CREATED;
        roundStartNanos = System.nanoTime();
        roundWorkMillis = 0L;
        lastStartEpochMillis = System.currentTimeMillis();
        lastAbort = "";
        // 整轮最多允许跨 interval（最少 30s）：超过说明调度/服务端出了别的问题，丢弃重来，
        // 不能让半轮永远挂在内存里。
        roundMaxMillis = Math.max(30_000L, CONFIGURED_INTERVAL);
        framer = ContractProbePolicy.Framer.start(nowMs, CONFIGURED_BUDGET);
    }

    /** 安全丢弃进行中的一轮：清理沙箱、不 publish、安排下一轮。 */
    private static void abortRound(String reason) {
        ContractProbePolicy.Framer active = framer;
        String step = active == null ? "-" : String.valueOf(active.current());
        int done = active == null ? 0 : active.index();
        cleanupMemorySandbox();
        framer = null;
        roundResults = new LinkedHashMap<>();
        roundDetails = new LinkedHashMap<>();
        roundLevel = null;
        lastAbort = (reason == null ? "unknown" : reason) + "@step=" + step
                + " done=" + done + "/" + ContractProbePolicy.framedSteps().size();
        ModLog.log(ModLog.DEFENSE, "contract.probe.abort reason="
                + (reason == null ? "unknown" : reason)
                + " step=" + step + " done=" + done
                + " ticks=" + (active == null ? 0 : active.ticks())
                + " (半轮结果已丢弃，不 publish)");
        NEXT_ROUND_AT.set(System.nanoTime() / 1_000_000L + intervalMillis);
    }

    /** 在当前 tick 内按预算推进若干原子步。 */
    private static void runSlice(MinecraftServer server, long nowMs) {
        ContractProbePolicy.Framer active = framer;
        if (active == null) {
            return;
        }
        while (active.canStartStep()) {
            String step = active.current();
            long stepStart = System.nanoTime();
            try {
                executeStep(server, step);
            } catch (Throwable t) {
                ERRORS.incrementAndGet();
                ModLog.log(ModLog.DEFENSE, "contract.probe.error item=step:" + step
                        + " error=" + t.getClass().getSimpleName()
                        + (t.getMessage() == null ? "" : ": " + t.getMessage()));
                markStepUnreadable(step, "error:" + t.getClass().getSimpleName());
            }
            long took = (System.nanoTime() - stepStart) / 1_000_000L;
            roundWorkMillis += took;
            active.completeStep(took);
            ModLog.log(ModLog.DEFENSE, ContractProbePolicy.stepLogLine(
                    step, took, active.budgetMillis()));
            if (active.complete() || !active.active()) {
                break;
            }
        }
        if (active.complete()) {
            finishRound(server, nowMs);
        } else if (!active.active()) {
            abortRound(active.abortReason());
        }
    }

    /** 执行一个原子步。一个步内部的探针在同一 tick 内开始并结束（见 policy 的注释）。 */
    private static void executeStep(MinecraftServer server, String step) {
        if (step == null) {
            return;
        }
        switch (step) {
            case ContractProbePolicy.STEP_MEMORY_SANDBOX -> {
                memorySandbox = roundLevel == null ? null : createSandbox(roundLevel, "memory");
                memoryCreated = memorySandbox != null;
                if (memorySandbox == null) {
                    markUnreadable(roundResults, roundDetails,
                            "getHealth", "setHealth", "hurt", "die", "isDeadOrDying", "isAlive");
                }
            }
            case ContractProbePolicy.STEP_HEALTH -> {
                if (memorySandbox == null) {
                    markUnreadable(roundResults, roundDetails, "getHealth", "setHealth");
                } else {
                    final Zombie sandbox = memorySandbox;
                    final ServerLevel world = roundLevel;
                    runGroup(roundResults, roundDetails,
                            new String[]{"getHealth", "setHealth"}, () -> {
                                probeHealthRoundTrip(world, sandbox, roundResults, roundDetails);
                                probeHealthWrite(world, sandbox, roundResults, roundDetails);
                            });
                }
            }
            case ContractProbePolicy.STEP_HURT -> {
                if (memorySandbox == null) {
                    markUnreadable(roundResults, roundDetails, "hurt");
                } else {
                    final Zombie sandbox = memorySandbox;
                    final ServerLevel world = roundLevel;
                    runGroup(roundResults, roundDetails, new String[]{"hurt"},
                            () -> probeHurt(world, sandbox, roundResults, roundDetails));
                }
            }
            case ContractProbePolicy.STEP_DEATH -> {
                if (memorySandbox == null) {
                    markUnreadable(roundResults, roundDetails,
                            "isDeadOrDying", "isAlive", "die");
                } else {
                    final Zombie sandbox = memorySandbox;
                    final ServerLevel world = roundLevel;
                    runGroup(roundResults, roundDetails,
                            new String[]{"isDeadOrDying", "isAlive"},
                            () -> probeDeathRead(world, sandbox, roundResults, roundDetails));
                    runGroup(roundResults, roundDetails, new String[]{"die"},
                            () -> probeDeathFields(sandbox, roundResults, roundDetails));
                }
            }
            case ContractProbePolicy.STEP_MEMORY_CLEANUP -> cleanupMemorySandbox();
            case ContractProbePolicy.STEP_PLAYER -> {
                List<ServerPlayer> players = currentPlayers(server);
                runGroup(roundResults, roundDetails, new String[]{"player.deathRead"},
                        () -> probePlayers(roundLevel, players, roundResults, roundDetails));
            }
            case ContractProbePolicy.STEP_ROSTER -> {
                List<ServerPlayer> players = currentPlayers(server);
                runGroup(roundResults, roundDetails,
                        new String[]{"playerList.remove", "playerList.removePlayer"},
                        () -> probeRoster(server, players, roundResults, roundDetails));
            }
            case ContractProbePolicy.STEP_WORLD_PIPELINE ->
                    roundWorldCleanup = probeEntityPipeline(roundLevel, roundResults, roundDetails);
            case ContractProbePolicy.STEP_PUBLISH -> publish(roundResults, roundDetails,
                    worse(roundMemoryCleanup, roundWorldCleanup),
                    (System.nanoTime() - roundStartNanos) / 1_000_000L);
            default -> ModLog.log(ModLog.DEFENSE,
                    "contract.probe.error item=step step=" + step + " reason=unknown-step");
        }
    }

    private static void finishRound(MinecraftServer server, long nowMs) {
        long elapsed = (System.nanoTime() - roundStartNanos) / 1_000_000L;
        long work = Math.max(0L, roundWorkMillis);
        lastElapsedMillis = work;
        // 降频判据只看"探针实际占用的 CPU"，不看跨 tick 的墙钟：分帧后一轮必然跨多 tick，
        // 用墙钟会把正常的分帧误判成"一轮很慢"并错误降频。
        long nextInterval = ContractProbePolicy.nextIntervalMillis(
                CONFIGURED_INTERVAL, work, intervalMillis);
        intervalMillis = nextInterval;
        NEXT_ROUND_AT.set(System.nanoTime() / 1_000_000L + nextInterval);
        if (work > ContractProbePolicy.SLOW_ROUND_MILLIS) {
            ModLog.log(ModLog.DEFENSE, "contract.probe.slow work=" + work
                    + "ms budget=" + ContractProbePolicy.SLOW_ROUND_MILLIS
                    + "ms elapsed=" + elapsed
                    + "ms -> nextInterval=" + nextInterval + "ms（降频）");
        }
        framer = null;
        roundResults = new LinkedHashMap<>();
        roundDetails = new LinkedHashMap<>();
        roundLevel = null;
        roundWorkMillis = 0L;
    }

    /** 清理内存沙箱（可重复调用；不加入世界，所以只需摘除引用）。 */
    private static void cleanupMemorySandbox() {
        Zombie sandbox = memorySandbox;
        if (sandbox != null) {
            roundMemoryCleanup = worse(roundMemoryCleanup,
                    cleanup(roundLevel, sandbox, memoryCreated, "memory"));
        }
        memorySandbox = null;
        memoryCreated = false;
    }

    private static void markStepUnreadable(String step, String reason) {
        for (String id : ContractProbePolicy.itemsOfStep(step)) {
            if (!roundResults.containsKey(id)) {
                roundResults.put(id, ContractProbePolicy.Judgement.UNREADABLE);
                roundDetails.put(id, reason);
            }
        }
    }

    private static int onlineCount(MinecraftServer server) {
        try {
            return server.getPlayerList().getPlayerCount();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static List<ServerPlayer> currentPlayers(MinecraftServer server) {
        try {
            List<ServerPlayer> players = server.getPlayerList().getPlayers();
            return players == null ? List.of() : players;
        } catch (Throwable t) {
            return List.of();
        }
    }

    private static void publish(Map<String, ContractProbePolicy.Judgement> results,
                                Map<String, String> details,
                                ContractProbePolicy.Cleanup sandbox,
                                long elapsedMillis) {
        // 计划表里没有真正执行到的项：DELEGATED 记"只报不判"，其它记"读不到"。
        for (ContractProbePolicy.Item item : ContractProbePolicy.enabledPlan()) {
            if (results.containsKey(item.id())) {
                continue;
            }
            if (item.kind() == ContractProbePolicy.Kind.DELEGATED) {
                results.put(item.id(), ContractProbePolicy.Judgement.DEFERRED);
                details.put(item.id(), "由 L1 结果裁决覆盖（L0 不重复造）");
            } else {
                results.put(item.id(), ContractProbePolicy.Judgement.UNREADABLE);
                details.put(item.id(), "本轮未采集（前置不满足）");
            }
        }

        int ok = 0;
        int unreadable = 0;
        int deferred = 0;
        List<String> abnormal = new ArrayList<>();
        for (Map.Entry<String, ContractProbePolicy.Judgement> entry : results.entrySet()) {
            switch (entry.getValue()) {
                case OK -> ok++;
                case UNREADABLE -> unreadable++;
                case DEFERRED, NOT_APPLICABLE -> deferred++;
                case SEMANTIC_REPLACED -> abnormal.add(entry.getKey());
            }
        }

        lastJudgements = Collections.unmodifiableMap(new LinkedHashMap<>(results));
        lastDetails = Collections.unmodifiableMap(new LinkedHashMap<>(details));
        lastAbnormal = Collections.unmodifiableList(abnormal);
        lastSandbox = sandbox;
        lastRoundAt = System.currentTimeMillis();
        lastElapsedMillis = elapsedMillis;
        ROUNDS.incrementAndGet();
        REPLACEMENTS.addAndGet(abnormal.size());
        UNREADABLE.addAndGet(unreadable);

        // L2 生效验证：写回后的"下一轮"看同一项是否恢复 OK。
        try {
            evaluateL2Outcome();
        } catch (Throwable t) {
            ModLog.log(ModLog.DEFENSE, "contract.l2 error item=verify error="
                    + t.getClass().getSimpleName());
        }

        for (String id : abnormal) {
            String detail = details.getOrDefault(id, "");
            ModLog.log(ModLog.DEFENSE, "contract.probe SEMANTIC_REPLACED item=" + id
                    + " detail=" + detail);
            requestDump(id);
        }

        // L2：默认 dryrun，只写计划（含原始证据）；mode=off 时一行 panic 后不再计划。
        try {
            runL2Plan(abnormal, details);
        } catch (Throwable t) {
            ModLog.log(ModLog.DEFENSE, "contract.l2 error item=plan error="
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
        }

        // 健康快照：L2 首批项的 applied 指纹必须在"被替换之前"捕获，否则 L2 永远没有合规来源。
        maybeSnapshotHealthy(results, details);

        ModLog.log(ModLog.DEFENSE, "contract.probe round items=" + results.size()
                + " ok=" + ok + " replaced=" + abnormal.size()
                + " unreadable=" + unreadable + " deferred=" + deferred
                + " work=" + roundWorkMillis + "ms wall=" + elapsedMillis
                + "ms ticks=" + (framer == null ? 0 : framer.ticks())
                + " interval=" + intervalMillis + "ms"
                + " sandbox=" + sandbox
                + (abnormal.isEmpty() ? "" : " abnormal=" + ContractProbePolicy.describeAbnormal(abnormal)));
    }

    private static void requestDump(String itemId) {
        ContractProbePolicy.Item item = ContractProbePolicy.item(itemId);
        String className = binaryNameOf(item);
        if (className == null) {
            ModLog.log(ModLog.DEFENSE, "contract.dump ok=0 item=" + itemId
                    + " reason=no-class-mapping");
            return;
        }
        ContractProbeDump.request(itemId, className, item == null ? "" : item.member(),
                ContractProbePolicy.descriptorOf(itemId),
                lastDetails.getOrDefault(itemId, ""));
    }

    // ===================== L2 计划（干跑默认） =====================

    /**
     * 对每个 L0 异常项生成 L2 计划（默认 dryrun：只写日志）。
     *
     * <p>顺序：先把"为什么判它被替换"的原始证据与 dump 路径记下来，再做准入判断；
     * 这样干跑数据才能用来评审误判。是否真正写回由 {@link ContractL2Policy.Mode} 决定，
     * 本方法在 {@link ContractL2Policy.Mode#DRYRUN} 下<b>不会</b>调用任何执行入口。
     */
    private static void runL2Plan(List<String> abnormal, Map<String, String> details) {
        ContractL2Policy.Mode mode;
        String modeSource;
        try {
            // policy.state 优先；运行时未启动时才用系统属性/agent 配置回退。
            String raw = null;
            modeSource = "policy.state";
            cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime runtime =
                    cn.autoforged.star_sword_mod_1785589476.policy.PolicyBootstrap.get();
            if (runtime != null && runtime.snapshot() != null) {
                raw = runtime.snapshot().value("contractl2");
            }
            if (raw == null || raw.isBlank()) {
                modeSource = "property";
                raw = System.getProperty(ContractL2Policy.PROP_MODE);
            }
            if (raw == null || raw.isBlank()) {
                modeSource = "agent-config";
                raw = AgentConfig.get(ContractL2Policy.PROP_MODE);
            }
            mode = ContractL2Policy.parseMode(raw);
        } catch (Throwable t) {
            mode = ContractL2Policy.DEFAULT_MODE;
            modeSource = "default";
        }
        ModLog.log(ModLog.DEFENSE, "contract.l2 mode=" + mode.name().toLowerCase(java.util.Locale.ROOT)
                + " source=" + modeSource);
        boolean panic = mode == ContractL2Policy.Mode.OFF;
        for (String itemId : abnormal) {
            ContractProbePolicy.Item item = ContractProbePolicy.item(itemId);
            String className = binaryNameOf(item);
            String method = item == null ? "" : item.member();
            String desc = ContractProbePolicy.descriptorOf(itemId);
            String evidence = "detail=" + details.getOrDefault(itemId, "")
                    + " dumpdir=" + ContractProbeDump.configuredDumpDir()
                    + " applied=" + ContractProbeDump.describeSnapshots();
            ContractProbeDump.Applied applied = ContractProbeDump.appliedOf(className, method);
            ContractL2Policy.AppliedBytes appliedBytes = applied == null ? null
                    : new ContractL2Policy.AppliedBytes(applied.sha12(), applied.length(),
                            ContractL2Policy.Source.APPLIED);
            boolean reclaim = AgentHooks.reclaimAvailable();
            ContractL2Policy.LimitState limits = L2_LIMITS.stateOf(className,
                    System.currentTimeMillis());
            if (className != null && L2_STOPPED.contains(className)) {
                limits = new ContractL2Policy.LimitState(limits.attemptsThisHour(),
                        limits.consecutiveIneffective(), true);
            }
            ContractL2Policy.Plan plan = ContractL2Policy.decide(mode, itemId,
                    lastJudgements.get(itemId), className, method, desc, appliedBytes,
                    reclaim, limits, panic, evidence);
            lastL2Plan = ContractL2Policy.planLine(plan);
            if (mode == ContractL2Policy.Mode.OFF) {
                ModLog.log(ModLog.DEFENSE, "contract.l2 panic=1 item=" + itemId
                        + " reason=contractl2=off (不计划、不执行)");
                return;
            }
            ModLog.log(ModLog.DEFENSE, lastL2Plan);
            ModLog.log(ModLog.DEFENSE, ContractL2Policy.evidenceLine(plan)
                    + " reclaim=" + AgentHooks.reclaimStatus());
            if (!plan.eligible()) {
                if ("noReclaim".equals(plan.reason())) {
                    ModLog.log(ModLog.DEFENSE, "contract.l2 EXHAUSTED item=" + itemId
                            + " reason=noReclaim action=escalateL1");
                }
                continue;
            }
            if (mode == ContractL2Policy.Mode.DRYRUN) {
                ModLog.log(ModLog.DEFENSE, "contract.l2 dryrun item=" + itemId
                        + " class=" + className + " method=" + method
                        + " (未写回任何字节；attacker 仍在生效)");
                continue;
            }
            // mode == BLOCK：把请求交给 agent 侧执行（写回 + 生效验证）。
            if (l2PendingItem != null) {
                ModLog.log(ModLog.DEFENSE, "contract.l2 skip item=" + itemId
                        + " reason=pending-verify pending=" + l2PendingItem);
                continue;
            }
            String token = AgentHooks.requestContractL2Rollback(className, method, desc,
                    plan.beforeSha12());
            long nowMs = System.currentTimeMillis();
            L2_LIMITS.recordAttempt(className, nowMs);
            l2PendingItem = itemId;
            l2PendingClass = className;
            l2PendingMethod = method;
            l2IssuedAt = nowMs;
            l2IssuedRound = ROUNDS.get();
            l2AgentResult = "";
            ModLog.log(ModLog.DEFENSE, "contract.l2 request item=" + itemId
                    + " class=" + className + " method=" + method
                    + " sha12=" + plan.beforeSha12() + " token=" + token
                    + " attempt=" + L2_LIMITS.attemptsThisHour(className, nowMs)
                    + " (经 reclaim 写回缓存字节；生效验证由下一轮探针给出)");
        }
    }

    /** 最近一次 L2 计划行（测试/状态展示用）。 */
    public static String lastL2Plan() {
        return lastL2Plan;
    }

    /**
     * L2 生效验证：写回请求发出后的下一轮，重跑对应 L0 项；通过才算 {@code effective}。
     *
     * <p>不通过（或 agent 明确失败、超时无结果）→ 记 {@code ineffective}。第一次只记
     * {@code action=retry-next-round}；同一项<b>连续 2 次</b>才停用该类的 L2（本会话不再重复
     * 尝试）。这是"与 attacker 的反复覆盖赛跑"的止损点，也是"一次失败可能只是 reclaim
     * 窗口竞态"的容错点（见 {@link ContractL2Policy#MAX_CONSECUTIVE_INEFFECTIVE}）。
     */
    private static void evaluateL2Outcome() {
        String item = l2PendingItem;
        if (item == null) {
            return;
        }
        String className = l2PendingClass;
        long now = System.currentTimeMillis();
        boolean appliedOk = l2AgentResult.startsWith("ok:");
        if (l2AgentResult.startsWith("fail:")) {
            l2Ineffective(item, className, "apply-failed:" + l2AgentResult.substring(5));
            return;
        }
        if (!appliedOk && now - l2IssuedAt > 30_000L) {
            l2Ineffective(item, className, "no-apply-result");
            return;
        }
        if (!appliedOk && now - l2IssuedAt < 5_000L) {
            return; // 给 agent 一点时间；下一轮再看
        }
        if (ROUNDS.get() <= l2IssuedRound) {
            return; // 还没到下一轮
        }
        ContractProbePolicy.Judgement judgement = lastJudgements.get(item);
        long probes = Math.max(1L, ROUNDS.get() - l2IssuedRound);
        if (judgement == ContractProbePolicy.Judgement.OK) {
            L2_LIMITS.noteEffective(className);
            ModLog.log(ModLog.DEFENSE, "contract.l2 effective item=" + item
                    + " class=" + className + " method=" + l2PendingMethod
                    + " after=" + probes + " probe(s)"
                    + " path=reclaim result=" + (appliedOk ? "agent-ok" : "probe-ok"));
            clearL2Pending();
        } else {
            l2Ineffective(item, className, "still-"
                    + (judgement == null ? "unread" : judgement.name().toLowerCase(
                            java.util.Locale.ROOT)));
        }
    }

    private static void l2Ineffective(String item, String className, String reason) {
        boolean disabledNow = L2_LIMITS.noteIneffective(className);
        if (disabledNow && className != null) {
            L2_STOPPED.add(className);
        }
        // 第一次 ineffective 只记"下一轮再试"：一次失败可能只是 reclaim 窗口竞态
        // （设计文档 §4.1 / ContractL2Policy.MAX_CONSECUTIVE_INEFFECTIVE=2）。
        ModLog.log(ModLog.DEFENSE, "contract.l2 ineffective item=" + item
                + " class=" + className + " method=" + l2PendingMethod
                + " reason=" + reason
                + " action=" + (disabledNow ? "disable-class" : "retry-next-round"));
        if (disabledNow) {
            ModLog.log(ModLog.DEFENSE, "contract.l2 disabled class=" + className
                    + " (本会话不再尝试；连续失败="
                    + L2_LIMITS.stateOf(className, System.currentTimeMillis())
                            .consecutiveIneffective()
                    + "/" + ContractL2Policy.MAX_CONSECUTIVE_INEFFECTIVE + ")");
        }
        clearL2Pending();
    }

    private static void clearL2Pending() {
        l2PendingItem = null;
        l2PendingClass = null;
        l2PendingMethod = null;
        l2IssuedAt = 0L;
        l2IssuedRound = 0L;
        l2AgentResult = "";
    }

    /**
     * 健康时给 L2 首批项做 applied 快照（每项每小时最多一次；已有快照则跳过）。
     *
     * <p>不在"可疑"时做：那时 GetBytecodes 读到的是对手的字节，不能当合规来源。
     */
    private static void maybeSnapshotHealthy(Map<String, ContractProbePolicy.Judgement> results,
                                             Map<String, String> details) {
        if (!ContractProbeDump.appliedConfigured()) {
            return;
        }
        for (ContractProbePolicy.Item item : ContractProbePolicy.enabledPlan()) {
            if (!ContractL2Policy.l2Eligible(item.id())) {
                continue;
            }
            if (results.get(item.id()) != ContractProbePolicy.Judgement.OK) {
                continue;
            }
            String className = binaryNameOf(item);
            if (className == null) {
                continue;
            }
            String method = item.member();
            if (ContractProbeDump.appliedOf(className, method) != null) {
                continue;
            }
            ContractProbeDump.requestHealthySnapshot(item.id(), className, method,
                    ContractProbePolicy.descriptorOf(item.id()),
                    "healthy:" + details.getOrDefault(item.id(), ""));
        }
    }

    // ===================== 单项探针 =====================

    /** {@code getHealth} 往返 + 写回原值。 */
    private static void probeHealthRoundTrip(ServerLevel level, Zombie sandbox,
                                             Map<String, ContractProbePolicy.Judgement> results,
                                             Map<String, String> details) {
        EntityDataAccessor<Float> key = ReflectionHelper.healthDataAccessor();
        float original = RawState.rawFloatOf(sandbox, key);
        boolean seeded = key != null && RawState.writeRawFloat(sandbox, key, ROUNDTRIP_VALUE);
        float read = sandbox.getHealth();
        results.put("getHealth", ContractProbePolicy.judgeHealthRoundTrip(
                seeded, read, ROUNDTRIP_VALUE));
        details.put("getHealth", "raw写入=" + ROUNDTRIP_VALUE + " getHealth()=" + read);
        // 写回原值（沙箱马上丢弃，但"探针不改玩家可见状态"包括不留中间态）。
        if (seeded && !Float.isNaN(original)) {
            RawState.writeRawFloat(sandbox, key, original);
        }
    }

    /** {@code setHealth(Y)} 是否真的写进字段。 */
    private static void probeHealthWrite(ServerLevel level, Zombie sandbox,
                                         Map<String, ContractProbePolicy.Judgement> results,
                                         Map<String, String> details) {
        EntityDataAccessor<Float> key = ReflectionHelper.healthDataAccessor();
        float original = RawState.rawFloatOf(sandbox, key);
        boolean seeded = key != null && RawState.writeRawFloat(sandbox, key, 5.0F);
        sandbox.setHealth(SET_HEALTH_VALUE);
        float after = RawState.rawFloatOf(sandbox, key);
        results.put("setHealth", ContractProbePolicy.judgeHealthWrite(
                seeded, after, SET_HEALTH_VALUE));
        details.put("setHealth", "setHealth(" + SET_HEALTH_VALUE + ") -> 字段=" + after);
        if (seeded && !Float.isNaN(original)) {
            RawState.writeRawFloat(sandbox, key, original);
        }
    }

    /** 对沙箱目标造成 1 点非致死伤害，检查真实血量下降与返回值。 */
    private static void probeHurt(ServerLevel level, Zombie sandbox,
                                  Map<String, ContractProbePolicy.Judgement> results,
                                  Map<String, String> details) {
        EntityDataAccessor<Float> key = ReflectionHelper.healthDataAccessor();
        boolean seeded = key != null && RawState.writeRawFloat(sandbox, key, HURT_BASE);
        // 清掉无敌帧/受击计时，避免第一次探针被"刚生成的无敌时间"吃掉。
        sandbox.invulnerableTime = 0;
        sandbox.hurtTime = 0;
        sandbox.setInvulnerable(false);
        float before = RawState.rawFloatOf(sandbox, key);
        boolean returned = sandbox.hurt(level.damageSources().generic(), HURT_AMOUNT);
        float after = RawState.rawFloatOf(sandbox, key);
        results.put("hurt", ContractProbePolicy.judgeHurt(
                seeded && !Float.isNaN(before), before, returned, after));
        details.put("hurt", "hurt(generic," + HURT_AMOUNT + ")=" + returned
                + " 真实血量 " + before + " -> " + after);
    }

    /** 真实血量与 {@code isDeadOrDying()/isAlive()} 是否自洽。 */
    private static void probeDeathRead(ServerLevel level, Zombie sandbox,
                                       Map<String, ContractProbePolicy.Judgement> results,
                                       Map<String, String> details) {
        EntityDataAccessor<Float> key = ReflectionHelper.healthDataAccessor();
        float original = RawState.rawFloatOf(sandbox, key);
        boolean seededZero = key != null && RawState.writeRawFloat(sandbox, key, 0.0F);
        boolean deadAtZero = sandbox.isDeadOrDying();
        boolean seededTen = key != null && RawState.writeRawFloat(sandbox, key, HURT_BASE);
        boolean deadAtTen = sandbox.isDeadOrDying();
        boolean aliveAtTen = sandbox.isAlive();

        ContractProbePolicy.Judgement dead = ContractProbePolicy.combine(List.of(
                seededZero ? ContractProbePolicy.judgeDeathRead(deadAtZero, 0.0F)
                        : ContractProbePolicy.Judgement.UNREADABLE,
                seededTen ? ContractProbePolicy.judgeDeathRead(deadAtTen, HURT_BASE)
                        : ContractProbePolicy.Judgement.UNREADABLE));
        ContractProbePolicy.Judgement alive = seededTen
                ? ContractProbePolicy.judgeAlive(aliveAtTen, HURT_BASE)
                : ContractProbePolicy.Judgement.UNREADABLE;
        results.put("isDeadOrDying", dead);
        results.put("isAlive", alive);
        details.put("isDeadOrDying", "真实血量=0 时=" + deadAtZero
                + "，真实血量=" + HURT_BASE + " 时=" + deadAtTen);
        details.put("isAlive", "真实血量=" + HURT_BASE + " 时 isAlive()=" + aliveAtTen);
        if (key != null && !Float.isNaN(original)) {
            RawState.writeRawFloat(sandbox, key, original);
        }
    }

    /**
     * {@code die}：<b>不做真实击杀</b>（副作用太大：掉落、死亡事件、移除、全服广播）。
     *
     * <p>这里只验证"死亡字段仍可读/可写"（沙箱实体自己，不碰玩家），结论固定是
     * {@code DEFERRED}（只报不判）。{@code die} 的写回语义由 L1 的 {@code HealthJudgement}
     * 三入口拦截与 {@code DeathWatchdog} 覆盖。
     */
    private static void probeDeathFields(Zombie sandbox,
                                         Map<String, ContractProbePolicy.Judgement> results,
                                         Map<String, String> details) {
        boolean writable = false;
        String detail;
        try {
            int before = sandbox.deathTime;
            sandbox.deathTime = before + 1;
            writable = sandbox.deathTime == before + 1;
            sandbox.deathTime = before;
            detail = "deathTime 可写=" + writable + "（不做真实击杀；写回语义由 L1 覆盖）";
        } catch (Throwable t) {
            detail = "deathTime 不可读/不可写：" + t.getClass().getSimpleName();
        }
        results.put("die", ContractProbePolicy.judgeDeathFields(writable));
        details.put("die", detail);
    }

    /** 玩家只读自洽（不做任何写探针）。 */
    private static void probePlayers(ServerLevel level, List<ServerPlayer> players,
                                     Map<String, ContractProbePolicy.Judgement> results,
                                     Map<String, String> details) {
        EntityDataAccessor<Float> key = ReflectionHelper.healthDataAccessor();
        List<ContractProbePolicy.Judgement> judgements = new ArrayList<>();
        StringBuilder detail = new StringBuilder();
        for (ServerPlayer player : players) {
            if (player == null) {
                continue;
            }
            float real = RawState.rawFloatOf(player, key);
            boolean dead = player.isDeadOrDying();
            boolean alive = player.isAlive();
            judgements.add(ContractProbePolicy.judgePlayerReadonly(real, dead, alive));
            if (detail.length() > 0) {
                detail.append("; ");
            }
            detail.append(nameOf(player)).append("(真实=").append(real)
                    .append(",deadOrDying=").append(dead)
                    .append(",alive=").append(alive).append(')');
        }
        results.put("player.deathRead", ContractProbePolicy.combine(judgements));
        details.put("player.deathRead", "只读：" + detail);
    }

    /** 名册自洽（只读）：权威表认为"应该存在"的 UUID 必须仍在 {@code PlayerList} 里。 */
    private static void probeRoster(MinecraftServer server, List<ServerPlayer> players,
                                    Map<String, ContractProbePolicy.Judgement> results,
                                    Map<String, String> details) {
        List<UUID> expected = new ArrayList<>();
        try {
            expected.addAll(ExistenceAuthority.expectedIds());
        } catch (Throwable ignored) {
            // 权威表不可用：本项记"读不到"，不影响其它项
        }
        List<ContractProbePolicy.Judgement> judgements = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (UUID id : expected) {
            boolean present;
            try {
                present = server.getPlayerList().getPlayer(id) != null;
            } catch (Throwable t) {
                present = false;
            }
            judgements.add(ContractProbePolicy.judgeRoster(true, present));
            if (!present) {
                missing.add(id.toString());
            }
        }
        ContractProbePolicy.Judgement verdict = ContractProbePolicy.combine(judgements);
        String summary = (verdict == ContractProbePolicy.Judgement.OK ? "OK" : verdict.name())
                + "（权威=" + expected.size() + "/在线=" + players.size()
                + (missing.isEmpty() ? "" : "，名册缺=" + String.join(",", missing)) + "）";
        rosterStatus = summary;
        results.put("playerList.remove", verdict);
        results.put("playerList.removePlayer", verdict);
        String detail = "只读比对 PlayerList × 存在性权威：" + summary;
        details.put("playerList.remove", detail);
        details.put("playerList.removePlayer", detail);
    }

    /**
     * 实体管线：加入 → 查询 → 摘除，检查 {@code addFreshEntity} / lookup / section /
     * {@code remove}/{@code setRemoved} 各层是否都生效。
     *
     * <p>用自己的沙箱实体，<b>同一 tick</b>内清理；返回清理结论。
     */
    private static ContractProbePolicy.Cleanup probeEntityPipeline(
            ServerLevel level, Map<String, ContractProbePolicy.Judgement> results,
            Map<String, String> details) {
        String[] items = {"level.addFreshEntity", "level.removeEntity", "entityLookup",
                "sectionManager.register", "remove", "setRemoved", "isRemoved", "discard"};
        if (level == null) {
            markUnreadable(results, details, items);
            return ContractProbePolicy.Cleanup.NOT_CREATED;
        }
        Zombie sandbox = createSandbox(level, "world");
        boolean created = sandbox != null;
        ContractProbePolicy.Cleanup cleanup = ContractProbePolicy.Cleanup.NOT_CREATED;
        if (!created) {
            markUnreadable(results, details, items);
            return ContractProbePolicy.Cleanup.NOT_CREATED;
        }
        try {
            runGroup(results, details,
                    new String[]{"level.addFreshEntity", "entityLookup", "sectionManager.register"},
                    () -> {
                        boolean added = level.addFreshEntity(sandbox);
                        EntityIntegrityProbe.Structure present =
                                EntityIntegrityProbe.readStructure(level, sandbox, true);
                        results.put("level.addFreshEntity", added
                                ? ContractProbePolicy.judgeStructure(present.inLookup(),
                                        present.inSection(), true)
                                : ContractProbePolicy.Judgement.SEMANTIC_REPLACED);
                        results.put("entityLookup", ContractProbePolicy.judgeStructure(
                                present.inLookup(), null, true));
                        results.put("sectionManager.register", ContractProbePolicy.judgeSection(
                                present.inSection(), true));
                        details.put("level.addFreshEntity", "addFreshEntity=" + added
                                + " inLookup=" + present.inLookup()
                                + " inSection=" + present.inSection());
                        details.put("entityLookup", "byId/byUuid 身份包含=" + present.inLookup());
                        details.put("sectionManager.register", "区块 section 包含="
                                + present.inSection());
                    });

            runGroup(results, details,
                    new String[]{"remove", "setRemoved", "isRemoved", "discard"},
                    () -> {
                        sandbox.remove(Entity.RemovalReason.DISCARDED);
                        EntityIntegrityProbe.Structure gone =
                                EntityIntegrityProbe.readStructure(level, sandbox, true);
                        String reasonName = EntityIntegrityProbe.removalReasonName(sandbox);
                        boolean readable = !"<字段不可用>".equals(reasonName);
                        boolean present = !"null".equals(reasonName);
                        ContractProbePolicy.Judgement removal =
                                ContractProbePolicy.judgeRemovalStorage(readable, present);
                        results.put("remove", removal);
                        results.put("setRemoved", removal);
                        results.put("discard", removal);
                        results.put("isRemoved", ContractProbePolicy.judgeRemovalStorage(
                                readable, sandbox.isRemoved()));
                        details.put("remove", "remove(DISCARDED) 后 removalReason=" + reasonName);
                        details.put("setRemoved", "remove() 委托 setRemoved；removalReason="
                                + reasonName);
                        details.put("discard", "discard() = remove(DISCARDED)；removalReason="
                                + reasonName);
                        details.put("isRemoved", "isRemoved()=" + sandbox.isRemoved());
                        results.put("entityLookup", ContractProbePolicy.judgeStructure(
                                gone.inLookup(), null, false));
                        details.put("entityLookup", details.get("entityLookup")
                                + "；摘除后 byId/byUuid 身份包含=" + gone.inLookup());
                    });

            Method removeEntity = ReflectionHelper.findMethodCompat(
                    ServerLevel.class, "removeEntity", "removeEntity", Entity.class);
            results.put("level.removeEntity", ContractProbePolicy.Judgement.NOT_APPLICABLE);
            details.put("level.removeEntity", removeEntity == null
                    ? "当前映射下无 ServerLevel.removeEntity（1.20.1 走 Entity.remove/setRemoved）"
                    : "方法存在，但摘除路径已由 Entity.remove 覆盖（不重复调用，避免二次移除）");
        } catch (Throwable t) {
            ERRORS.incrementAndGet();
            for (String item : items) {
                if (!results.containsKey(item)) {
                    results.put(item, ContractProbePolicy.Judgement.UNREADABLE);
                    details.put(item, "error:" + t.getClass().getSimpleName());
                }
            }
            ModLog.log(ModLog.DEFENSE, "contract.probe.error item=entity-pipeline error=" + t);
        } finally {
            cleanup = cleanup(level, sandbox, created, "world");
        }
        return cleanup;
    }

    // ===================== 沙箱 =====================

    /** 创建一个可丢弃的沙箱僵尸（不加入世界；调用方决定是否 add）。 */
    private static Zombie createSandbox(ServerLevel level, String tag) {
        try {
            Zombie zombie = EntityType.ZOMBIE.create(level);
            if (zombie == null) {
                return null;
            }
            BlockPos spawn = level.getSharedSpawnPos();
            zombie.moveTo(spawn.getX() + 0.5D, spawn.getY(), spawn.getZ() + 0.5D, 0.0F, 0.0F);
            zombie.setNoAi(true);
            zombie.setCustomName(Component.literal(ContractProbePolicy.SANDBOX_NAME + tag));
            zombie.setCustomNameVisible(false);
            zombie.setInvulnerable(false);
            zombie.setHealth(zombie.getMaxHealth());
            ModLog.log(ModLog.DEFENSE, ContractProbePolicy.sandboxLogLine(
                    "create", tag, zombie.getId(), ContractProbePolicy.Cleanup.NOT_CREATED));
            return zombie;
        } catch (Throwable t) {
            ModLog.log(ModLog.DEFENSE, "contract.probe.error item=sandbox-create tag=" + tag
                    + " error=" + t.getClass().getSimpleName());
            return null;
        }
    }

    /** 同一 tick 内摘除沙箱，并**再查一次**确认真的没了（"没抛异常"不等于"没了"）。 */
    private static ContractProbePolicy.Cleanup cleanup(ServerLevel level, Zombie sandbox,
                                                       boolean created, String tag) {
        if (!created || sandbox == null) {
            return ContractProbePolicy.Cleanup.NOT_CREATED;
        }
        boolean attempted = false;
        try {
            sandbox.discard();
            attempted = true;
        } catch (Throwable t) {
            ModLog.log(ModLog.DEFENSE, "contract.probe.error item=sandbox-cleanup tag=" + tag
                    + " error=" + t.getClass().getSimpleName());
        }
        Boolean present = null;
        try {
            if (level != null) {
                present = level.getEntity(sandbox.getId()) == sandbox;
            } else {
                present = !sandbox.isRemoved();
            }
        } catch (Throwable ignored) {
            present = null;
        }
        ContractProbePolicy.Cleanup cleanup =
                ContractProbePolicy.sandboxCleanup(true, attempted, present);
        ModLog.log(ModLog.DEFENSE, ContractProbePolicy.sandboxLogLine(
                "cleanup", tag, sandbox.getId(), cleanup));
        if (cleanup == ContractProbePolicy.Cleanup.RESIDUAL) {
            ModLog.log(ModLog.DEFENSE, "contract.probe.sandbox residual=1 tag=" + tag
                    + " id=" + sandbox.getId() + " name=" + ContractProbePolicy.SANDBOX_NAME
                    + "（清理脚本按 name 识别）");
        }
        return cleanup;
    }

    private static ContractProbePolicy.Cleanup worse(ContractProbePolicy.Cleanup a,
                                                     ContractProbePolicy.Cleanup b) {
        return rank(b) > rank(a) ? b : a;
    }

    private static int rank(ContractProbePolicy.Cleanup cleanup) {
        return switch (cleanup) {
            case NOT_CREATED -> 0;
            case CLEANED -> 1;
            case UNKNOWN -> 2;
            case RESIDUAL -> 3;
        };
    }

    // ===================== 展示 / 观测 =====================

    /** {@code /starsword agent status} 的 L0 行。 */
    public static String describe() {
        int normal = 0;
        int other = 0;
        for (ContractProbePolicy.Judgement judgement : lastJudgements.values()) {
            if (judgement == ContractProbePolicy.Judgement.OK) {
                normal++;
            } else {
                other++;
            }
        }
        return "轮次=" + ROUNDS.get()
                + " 上次=" + format(lastRoundAt)
                + " 用时=" + lastElapsedMillis + "ms"
                + " 周期=" + (intervalMillis / 1000L) + "s"
                + " 预算=" + CONFIGURED_BUDGET + "ms/tick"
                + " 项=" + lastJudgements.size() + "（正常=" + normal + " 其它=" + other + "）"
                + " 替换=" + REPLACEMENTS.get() + " 读不到=" + UNREADABLE.get()
                + " 异常轮=" + ERRORS.get()
                + " 沙箱=" + lastSandbox
                + (lastAbort.isEmpty() ? "" : " 丢弃=" + lastAbort)
                + " L2=" + lastL2Plan
                + (lastAbnormal.isEmpty() ? ""
                        : " 本次可疑=" + ContractProbePolicy.describeAbnormal(lastAbnormal));
    }

    /** 当前判定为语义被替换的项（{@code getHealth,hurt}）；空串 = 正常。 */
    public static String describeAbnormal() {
        return ContractProbePolicy.describeAbnormal(lastAbnormal);
    }

    /** 语义被替换的项数（用于 {@code FailureReason.SEMANTIC_REPLACED}）。 */
    public static int abnormalCount() {
        return lastAbnormal.size();
    }

    /** 名册自洽摘要（L1 补洞：{@code PlayerList} × 存在性权威）。 */
    public static String rosterStatus() {
        return rosterStatus;
    }

    /** 一项最近判定的明细（状态/日志用）；没采过返回空串。 */
    public static String detailOf(String item) {
        String detail = lastDetails.get(item);
        return detail == null ? "" : detail;
    }

    /** 一项最近判定；没采过返回 {@code null}。 */
    public static ContractProbePolicy.Judgement judgementOf(String item) {
        return lastJudgements.get(item);
    }

    /** 测试/换档清理。 */
    public static void reset() {
        framer = null;
        roundResults = new LinkedHashMap<>();
        roundDetails = new LinkedHashMap<>();
        roundLevel = null;
        memorySandbox = null;
        memoryCreated = false;
        roundMemoryCleanup = ContractProbePolicy.Cleanup.NOT_CREATED;
        roundWorldCleanup = ContractProbePolicy.Cleanup.NOT_CREATED;
        roundStartNanos = 0L;
        lastAbort = "";
        warmupDone = false;
        warmupTookMillis = -1L;
        L2_LIMITS.reset();
        L2_STOPPED.clear();
        clearL2Pending();
        lastL2Plan = "尚未计划";
        NEXT_ROUND_AT.set(0L);
        ROUNDS.set(0L);
        REPLACEMENTS.set(0L);
        UNREADABLE.set(0L);
        ERRORS.set(0L);
        lastRoundAt = 0L;
        lastElapsedMillis = 0L;
        lastJudgements = Collections.emptyMap();
        lastDetails = Collections.emptyMap();
        lastAbnormal = List.of();
        rosterStatus = "未采样";
        lastSandbox = ContractProbePolicy.Cleanup.NOT_CREATED;
    }

    // ===================== 小工具 =====================

    private static ServerLevel pickLevel(MinecraftServer server) {
        try {
            ServerLevel overworld = server.overworld();
            if (overworld != null) {
                return overworld;
            }
        } catch (Throwable ignored) {
            // 落到下面的枚举
        }
        try {
            for (ServerLevel level : server.getAllLevels()) {
                if (level != null) {
                    return level;
                }
            }
        } catch (Throwable ignored) {
            // 没有可用世界
        }
        return null;
    }

    private static String binaryNameOf(ContractProbePolicy.Item item) {
        if (item == null) {
            return null;
        }
        return switch (item.owner()) {
            case "LivingEntity" -> "net.minecraft.world.entity.LivingEntity";
            case "Entity" -> "net.minecraft.world.entity.Entity";
            case "Player/ServerPlayer" -> "net.minecraft.server.level.ServerPlayer";
            case "PlayerList" -> "net.minecraft.server.players.PlayerList";
            case "ServerLevel/Level" -> "net.minecraft.server.level.ServerLevel";
            case "PersistentEntitySectionManager" ->
                    "net.minecraft.world.level.entity.PersistentEntitySectionManager";
            case "EntityLookup" -> "net.minecraft.world.level.entity.EntityLookup";
            default -> null;
        };
    }

    private static String nameOf(ServerPlayer player) {
        try {
            return player.getGameProfile().getName();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String format(long epochMillis) {
        if (epochMillis <= 0L) {
            return "尚未";
        }
        return new SimpleDateFormat("HH:mm:ss").format(new Date(epochMillis));
    }

    private static void markUnreadable(Map<String, ContractProbePolicy.Judgement> results,
                                       Map<String, String> details, String... items) {
        for (String item : items) {
            results.put(item, ContractProbePolicy.Judgement.UNREADABLE);
            details.put(item, "前置不满足（沙箱/世界不可用）");
        }
    }

    /** 单项异常吞掉并记 {@code contract.probe.error item=<name>}，不影响其它项。 */
    private static void runGroup(Map<String, ContractProbePolicy.Judgement> results,
                                 Map<String, String> details, String[] items,
                                 ThrowingRunnable body) {
        try {
            body.run();
        } catch (Throwable t) {
            ERRORS.incrementAndGet();
            for (String item : items) {
                if (!results.containsKey(item)) {
                    results.put(item, ContractProbePolicy.Judgement.UNREADABLE);
                    details.put(item, "error:" + t.getClass().getSimpleName());
                }
                ModLog.log(ModLog.DEFENSE, "contract.probe.error item=" + item
                        + " error=" + t.getClass().getSimpleName()
                        + (t.getMessage() == null ? "" : ": " + t.getMessage()));
            }
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Throwable;
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second;
    }
}
