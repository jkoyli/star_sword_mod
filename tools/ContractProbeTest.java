import cn.autoforged.star_sword_mod_1785589476.helper.ContractProbePolicy;
import cn.autoforged.star_sword_mod_1785589476.helper.ContractProbePolicy.Cleanup;
import cn.autoforged.star_sword_mod_1785589476.helper.ContractProbePolicy.Item;
import cn.autoforged.star_sword_mod_1785589476.helper.ContractProbePolicy.Judgement;
import cn.autoforged.star_sword_mod_1785589476.helper.ContractProbePolicy.Kind;
import cn.autoforged.star_sword_mod_1785589476.helper.ContractProbePolicy.SideEffect;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * {@link ContractProbePolicy} 的纯 JDK 离线回归（L0 行为探针的"计划 + 判据"）。
 *
 * <p>覆盖四类分支（任务要求）：<b>正常 / 被替换 / 读不到 / 沙箱清理</b>，另外把
 * "写探针绝不命中玩家""频率与降频""取证限频与文件名"这些硬约束也变成断言。
 *
 * <p>本测试<b>不</b>启动 Minecraft：执行器 {@code ContractProbe} 负责真正调方法/建实体，
 * 策略层只接收"观测到的数字/布尔"。这正是"把探测计划与实际执行分离"的目的。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/ContractProbePolicy.java ^
 *   tools/ContractProbeTest.java
 * java -cp build/tools-test ContractProbeTest
 * </pre>
 */
public final class ContractProbeTest {

    private static int checks;
    private static int failures;

    private static final float EPS = ContractProbePolicy.EPSILON;

    private ContractProbeTest() {
    }

    public static void main(String[] args) {
        // 计划表 / 副作用边界
        testPlanCoversWhitelist();
        testNoWriteProbeTouchesPlayers();
        testSandboxBoundaries();

        // 正常分支
        testNormalJudgements();
        // 被替换分支
        testReplacedJudgements();
        // 读不到分支（绝不能当成"被替换"）
        testUnreadableIsNotReplaced();
        // die 只报不判
        testDieIsDeferred();

        // 组合 / 状态展示
        testCombineSeverity();
        testAbnormalDescription();

        // 频率 / 预算 / 取证
        testIntervalParsing();
        testSlowRoundBackoff();
        testDumpThrottle();
        testDumpFileNaming();

        // 沙箱清理
        testSandboxCleanup();

        // 任务 0：分帧状态机
        testBudgetParsing();
        testFramedStepsCoverWhitelist();
        testFramerSuspendsAndResumes();
        testFramerLearnsStepCost();
        testFramerAbortDiscardsRound();
        testFramerTimeout();
        testFramerEmptyRound();

        System.out.println("--- " + checks + " checks, " + failures + " failure(s) ---");
        System.out.println(failures == 0 ? "CONTRACT PROBE TEST OK" : "CONTRACT PROBE TEST FAILED");
        if (failures != 0) {
            System.exit(1);
        }
    }

    // ---------------------------------------------------------------- 计划表

    /** 白名单每一类都要有探测项；数量与 id 稳定（防"加了白名单忘了加探针"）。 */
    private static void testPlanCoversWhitelist() {
        List<Item> plan = ContractProbePolicy.plan();
        check("计划表至少 20 项（实际 " + plan.size() + "）", plan.size() >= 20);

        Set<String> ids = new LinkedHashSet<>();
        for (Item item : plan) {
            ids.add(item.id());
        }
        String[] required = {
                "getHealth", "setHealth", "hurt", "actuallyHurt", "die", "isDeadOrDying", "isAlive",
                "remove", "setRemoved", "isRemoved", "discard",
                "player.deathRead", "player.hurt", "player.die", "player.tick",
                "playerList.remove", "playerList.removePlayer",
                "level.addFreshEntity", "level.removeEntity",
                "sectionManager.register", "entityLookup"
        };
        for (String id : required) {
            check("计划表包含 " + id, ids.contains(id));
        }
        eq("计划表有按 id 的索引", true, ContractProbePolicy.item("getHealth") != null);
        eq("未知 id 返回 null", null, ContractProbePolicy.item("不存在的项"));
        eq("默认启用的项 = 全部计划项", plan.size(), ContractProbePolicy.enabledPlan().size());
        eq("默认周期 60000ms", 60_000L, ContractProbePolicy.DEFAULT_INTERVAL_MILLIS);
    }

    /** 硬约束：任何写游戏状态的探针都不允许命中玩家；玩家项一律只读。 */
    private static void testNoWriteProbeTouchesPlayers() {
        List<String> violations = new ArrayList<>();
        for (Item item : ContractProbePolicy.plan()) {
            if (!ContractProbePolicy.writesGameState(item)) {
                continue;
            }
            if (ContractProbePolicy.touchesPlayer(item)) {
                violations.add(item.id());
            }
            if (item.sideEffect() == SideEffect.NONE) {
                violations.add(item.id() + "(写探针却声称无副作用)");
            }
        }
        check("没有写探针作用到玩家：" + violations, violations.isEmpty());

        List<String> playerItems = new ArrayList<>();
        for (Item item : ContractProbePolicy.plan()) {
            if (ContractProbePolicy.touchesPlayer(item)) {
                playerItems.add(item.id());
                check(item.id() + " 是只读项（NONE）", item.sideEffect() == SideEffect.NONE);
                check(item.id() + " 不是写探针", !ContractProbePolicy.writesGameState(item));
            }
        }
        check("玩家项存在（至少 3 项，实际 " + playerItems.size() + "）", playerItems.size() >= 3);
    }

    /** 沙箱边界：内存项只碰未加入世界的实体；世界项必须允许同 tick 摘除。 */
    private static void testSandboxBoundaries() {
        int memory = 0;
        int world = 0;
        for (Item item : ContractProbePolicy.plan()) {
            if (item.sideEffect() == SideEffect.IN_MEMORY_ENTITY) {
                memory++;
                check(item.id() + " 内存沙箱不需要世界", !ContractProbePolicy.needsWorld(item));
                check(item.id() + " 内存沙箱需要可丢弃实体",
                        ContractProbePolicy.requiresSandbox(item));
            } else if (item.sideEffect() == SideEffect.TEMP_WORLD_ENTITY) {
                world++;
                check(item.id() + " 世界沙箱需要清理", ContractProbePolicy.requiresSandbox(item));
                check(item.id() + " 世界沙箱是结构/移除项",
                        item.kind() == Kind.STRUCTURE || item.kind() == Kind.REMOVAL_STORAGE);
            }
        }
        check("存在内存沙箱项（实际 " + memory + "）", memory >= 4);
        check("存在世界沙箱项（实际 " + world + "）", world >= 5);
        eq("沙箱实体名是稳定标记", "[contract-probe]", ContractProbePolicy.SANDBOX_NAME);
    }

    // ---------------------------------------------------------------- 正常

    private static void testNormalJudgements() {
        eq("getHealth 往返一致 → OK", Judgement.OK,
                ContractProbePolicy.judgeHealthRoundTrip(true, 13.0F, 13.0F));
        eq("getHealth 往返在容差内 → OK", Judgement.OK,
                ContractProbePolicy.judgeHealthRoundTrip(true, 13.0F + EPS / 2, 13.0F));
        eq("setHealth 字段变成期望值 → OK", Judgement.OK,
                ContractProbePolicy.judgeHealthWrite(true, 9.0F, 9.0F));
        eq("hurt 返回 true 且掉血 → OK", Judgement.OK,
                ContractProbePolicy.judgeHurt(true, 10.0F, true, 9.0F));
        eq("真实血量 > 0 且未判死 → OK", Judgement.OK,
                ContractProbePolicy.judgeDeathRead(false, 10.0F));
        eq("真实血量 = 0 且判死 → OK", Judgement.OK,
                ContractProbePolicy.judgeDeathRead(true, 0.0F));
        eq("真实血量 > 0 且 isAlive → OK", Judgement.OK,
                ContractProbePolicy.judgeAlive(true, 10.0F));
        eq("removalReason 被写入 → OK", Judgement.OK,
                ContractProbePolicy.judgeRemovalStorage(true, true));
        eq("加入后 inLookup/inSection 都在 → OK", Judgement.OK,
                ContractProbePolicy.judgeStructure(Boolean.TRUE, Boolean.TRUE, true));
        eq("摘除后 inLookup 不在 → OK", Judgement.OK,
                ContractProbePolicy.judgeStructure(Boolean.FALSE, Boolean.FALSE, false));
        eq("玩家真实血量 > 0、未判死、存活 → OK", Judgement.OK,
                ContractProbePolicy.judgePlayerReadonly(20.0F, false, true));
        eq("权威表认为应在且名册在 → OK", Judgement.OK,
                ContractProbePolicy.judgeRoster(true, true));
        eq("已合法离场（expected=false）→ 不判", Judgement.OK,
                ContractProbePolicy.judgeRoster(false, false));
    }

    // ---------------------------------------------------------------- 被替换

    private static void testReplacedJudgements() {
        eq("getHealth 返回常量 → SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgeHealthRoundTrip(true, 20.0F, 13.0F));
        eq("getHealth 返回负常量 → SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgeHealthRoundTrip(true, -1.0F, 13.0F));
        eq("setHealth 不写字段 → SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgeHealthWrite(true, 5.0F, 9.0F));
        eq("hurt 无条件 cancel（返回 false 且不掉血）→ SEMANTIC_REPLACED",
                Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgeHurt(true, 10.0F, false, 10.0F));
        eq("hurt 返回 true 但没掉血 → SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgeHurt(true, 10.0F, true, 10.0F));
        eq("真实血量 > 0 却判死 → SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgeDeathRead(true, 10.0F));
        eq("真实血量 = 0 却活着 → SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgeDeathRead(false, 0.0F));
        eq("真实血量 > 0 却不 alive → SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgeAlive(false, 10.0F));
        eq("setRemoved 没写 removalReason → SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgeRemovalStorage(true, false));
        eq("加入后查不到（addFreshEntity 被空壳）→ SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgeStructure(Boolean.FALSE, null, true));
        eq("加入后在 lookup 但不在 section → SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgeStructure(Boolean.TRUE, Boolean.FALSE, true));
        eq("摘除后仍在 lookup → SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgeStructure(Boolean.TRUE, null, false));
        eq("玩家真实血量 > 0 却判死 → SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgePlayerReadonly(20.0F, true, true));
        eq("玩家真实血量 > 0 却 not alive → SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgePlayerReadonly(20.0F, false, false));
        eq("名册缺人 → SEMANTIC_REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.judgeRoster(true, false));
    }

    // ---------------------------------------------------------------- 读不到

    /** "读不到"必须显式区别于"被替换"：误报会比漏报更伤（会触发误处置）。 */
    private static void testUnreadableIsNotReplaced() {
        float nan = Float.NaN;
        eq("getHealth 读回 NaN → UNREADABLE", Judgement.UNREADABLE,
                ContractProbePolicy.judgeHealthRoundTrip(true, nan, 13.0F));
        eq("getHealth 字段没写进去 → UNREADABLE", Judgement.UNREADABLE,
                ContractProbePolicy.judgeHealthRoundTrip(false, 13.0F, 13.0F));
        eq("setHealth 基线没写进去 → UNREADABLE", Judgement.UNREADABLE,
                ContractProbePolicy.judgeHealthWrite(false, nan, 9.0F));
        eq("hurt 伤害前血量读不到 → UNREADABLE", Judgement.UNREADABLE,
                ContractProbePolicy.judgeHurt(false, nan, true, 9.0F));
        eq("hurt 伤害后血量读不到 → UNREADABLE", Judgement.UNREADABLE,
                ContractProbePolicy.judgeHurt(true, 10.0F, true, nan));
        eq("死亡读数血量读不到 → UNREADABLE", Judgement.UNREADABLE,
                ContractProbePolicy.judgeDeathRead(true, nan));
        eq("isAlive 血量读不到 → UNREADABLE", Judgement.UNREADABLE,
                ContractProbePolicy.judgeAlive(false, nan));
        eq("removalReason 字段读不到 → UNREADABLE", Judgement.UNREADABLE,
                ContractProbePolicy.judgeRemovalStorage(false, false));
        eq("结构读数读不到 → UNREADABLE", Judgement.UNREADABLE,
                ContractProbePolicy.judgeStructure(null, Boolean.TRUE, true));
        eq("玩家血量读不到 → UNREADABLE", Judgement.UNREADABLE,
                ContractProbePolicy.judgePlayerReadonly(nan, true, false));

        // 汇总断言：所有"读不到"的输入都不产生替换结论（防止某个判据写反）。
        List<Judgement> unreadable = List.of(
                ContractProbePolicy.judgeHealthRoundTrip(true, nan, 13.0F),
                ContractProbePolicy.judgeHealthWrite(true, nan, 9.0F),
                ContractProbePolicy.judgeHurt(true, 10.0F, true, nan),
                ContractProbePolicy.judgeDeathRead(true, nan),
                ContractProbePolicy.judgeAlive(true, nan),
                ContractProbePolicy.judgeRemovalStorage(false, true),
                ContractProbePolicy.judgeStructure(null, null, true),
                ContractProbePolicy.judgePlayerReadonly(nan, true, false));
        check("读不到分支里没有 SEMANTIC_REPLACED",
                !ContractProbePolicy.hasReplacement(unreadable));
        eq("读不到分支合并结论是 UNREADABLE", Judgement.UNREADABLE,
                ContractProbePolicy.combine(unreadable));
    }

    private static void testDieIsDeferred() {
        eq("die 死亡字段可读 → 只报不判 DEFERRED", Judgement.DEFERRED,
                ContractProbePolicy.judgeDeathFields(true));
        eq("die 死亡字段读不到 → UNREADABLE", Judgement.UNREADABLE,
                ContractProbePolicy.judgeDeathFields(false));
        check("die 永远不产生 SEMANTIC_REPLACED 判定",
                ContractProbePolicy.judgeDeathFields(true) != Judgement.SEMANTIC_REPLACED
                        && ContractProbePolicy.judgeDeathFields(false) != Judgement.SEMANTIC_REPLACED);
    }

    // ---------------------------------------------------------------- 组合 / 展示

    private static void testCombineSeverity() {
        eq("只有 OK → OK", Judgement.OK, ContractProbePolicy.combine(List.of(Judgement.OK)));
        eq("空列表 → OK", Judgement.OK, ContractProbePolicy.combine(List.of()));
        eq("null → OK", Judgement.OK, ContractProbePolicy.combine(null));
        eq("OK + DEFERRED → DEFERRED", Judgement.DEFERRED,
                ContractProbePolicy.combine(List.of(Judgement.OK, Judgement.DEFERRED)));
        eq("DEFERRED + UNREADABLE → UNREADABLE", Judgement.UNREADABLE,
                ContractProbePolicy.combine(List.of(Judgement.DEFERRED, Judgement.UNREADABLE)));
        eq("UNREADABLE + REPLACED → REPLACED", Judgement.SEMANTIC_REPLACED,
                ContractProbePolicy.combine(List.of(Judgement.UNREADABLE,
                        Judgement.SEMANTIC_REPLACED)));
        eq("NOT_APPLICABLE 不盖过 OK 之外的东西", Judgement.DEFERRED,
                ContractProbePolicy.combine(List.of(Judgement.DEFERRED,
                        Judgement.NOT_APPLICABLE)));
        check("含替换项 → hasReplacement=true",
                ContractProbePolicy.hasReplacement(List.of(Judgement.OK,
                        Judgement.SEMANTIC_REPLACED)));
        check("不含替换项 → hasReplacement=false",
                !ContractProbePolicy.hasReplacement(List.of(Judgement.OK, Judgement.DEFERRED)));
    }

    private static void testAbnormalDescription() {
        eq("异常项去重保序", "getHealth,hurt",
                ContractProbePolicy.describeAbnormal(List.of("getHealth", "hurt", "getHealth")));
        eq("空列表 → 空串", "", ContractProbePolicy.describeAbnormal(List.of()));
        eq("null → 空串", "", ContractProbePolicy.describeAbnormal(null));
    }

    // ---------------------------------------------------------------- 频率 / 取证

    private static void testIntervalParsing() {
        eq("null → 默认", 60_000L, ContractProbePolicy.parseIntervalMillis(null));
        eq("空白 → 默认", 60_000L, ContractProbePolicy.parseIntervalMillis("  "));
        eq("非法 → 默认", 60_000L, ContractProbePolicy.parseIntervalMillis("abc"));
        eq("0 → 关闭", 0L, ContractProbePolicy.parseIntervalMillis("0"));
        eq("负数 → 关闭", 0L, ContractProbePolicy.parseIntervalMillis("-5"));
        eq("过小被夹到最小周期", ContractProbePolicy.MIN_INTERVAL_MILLIS,
                ContractProbePolicy.parseIntervalMillis("5000"));
        eq("120000 原样", 120_000L, ContractProbePolicy.parseIntervalMillis("120000"));
        eq("过大被夹到最大周期", ContractProbePolicy.MAX_INTERVAL_MILLIS,
                ContractProbePolicy.parseIntervalMillis("99999999"));
        check("0 表示关闭", ContractProbePolicy.disabled(0L));
        check("60000 表示开启", !ContractProbePolicy.disabled(60_000L));
    }

    private static void testSlowRoundBackoff() {
        long base = 60_000L;
        eq("快轮次 → 回到配置周期", base,
                ContractProbePolicy.nextIntervalMillis(base, 5L, 0L));
        eq("正好 20ms 不降频", base,
                ContractProbePolicy.nextIntervalMillis(base,
                        ContractProbePolicy.SLOW_ROUND_MILLIS, base));
        eq("超预算 → 倍增", base * 2,
                ContractProbePolicy.nextIntervalMillis(base, 21L, base));
        eq("连续超预算 → 继续倍增", base * 4,
                ContractProbePolicy.nextIntervalMillis(base, 21L, base * 2));
        eq("连续超预算到 8 倍封顶", base * 8,
                ContractProbePolicy.nextIntervalMillis(base, 21L, base * 4));
        eq("8 倍后不再增长", base * 8,
                ContractProbePolicy.nextIntervalMillis(base, 21L, base * 8));
        eq("关闭时一直是 0", 0L, ContractProbePolicy.nextIntervalMillis(0L, 21L, 0L));
        eq("单轮预算常量是 20ms", 20L, ContractProbePolicy.SLOW_ROUND_MILLIS);
    }

    private static void testDumpThrottle() {
        long hour = ContractProbePolicy.DUMP_INTERVAL_MILLIS;
        eq("取证间隔是 1 小时", 3_600_000L, hour);
        check("从未取证 → 到期", ContractProbePolicy.dumpDue(1_000_000L, 0L));
        check("刚取过证 → 未到期", !ContractProbePolicy.dumpDue(1_000_000L, 1_000_000L));
        check("差 1ms 未到期", !ContractProbePolicy.dumpDue(1_000_000L + hour - 1, 1_000_000L));
        check("满 1 小时 → 到期", ContractProbePolicy.dumpDue(1_000_000L + hour, 1_000_000L));
    }

    private static void testDumpFileNaming() {
        long epoch = 1_765_540_301_000L; // 2025-12-12T…Z，只用于格式断言
        String name = ContractProbePolicy.dumpMarkerName(epoch, "getHealth", ZoneId.of("UTC"));
        check("取证文件名带时间戳前缀：" + name, name.startsWith("contract-dump-"));
        check("取证文件名带项名：" + name, name.endsWith("-getHealth.tsv"));
        String sanitized = ContractProbePolicy.dumpMarkerName(epoch, "a/b\\c:d", ZoneId.of("UTC"));
        check("非法字符被替换：" + sanitized, !sanitized.contains("/")
                && !sanitized.contains("\\") && !sanitized.contains(":"));
        eq("同一时刻同项文件名稳定", name,
                ContractProbePolicy.dumpMarkerName(epoch, "getHealth", ZoneId.of("UTC")));

        String line = ContractProbePolicy.dumpIndexLine(epoch, "hurt",
                "net.minecraft.world.entity.LivingEntity", "hurt", "logs/contract-dump", true, "");
        String[] columns = line.split("\t", -1);
        eq("索引行 7 列", 7, columns.length);
        eq("索引行时间戳", String.valueOf(epoch), columns[0]);
        eq("索引行项名", "hurt", columns[1]);
        eq("索引行 ok=1", "1", columns[5]);
        String failed = ContractProbePolicy.dumpIndexLine(epoch, "hurt", "C", "m", "d", false,
                "native-not-attached");
        check("失败索引行带原因", failed.endsWith("native-not-attached"));
    }

    // ---------------------------------------------------------------- 沙箱清理

    private static void testSandboxCleanup() {
        eq("没有创建沙箱", Cleanup.NOT_CREATED,
                ContractProbePolicy.sandboxCleanup(false, false, null));
        eq("创建了但没尝试清理", Cleanup.UNKNOWN,
                ContractProbePolicy.sandboxCleanup(true, false, false));
        eq("清理后确认消失", Cleanup.CLEANED,
                ContractProbePolicy.sandboxCleanup(true, true, false));
        eq("清理后仍存在 → 残留", Cleanup.RESIDUAL,
                ContractProbePolicy.sandboxCleanup(true, true, true));
        eq("清理后再查不到（null）→ 不确定", Cleanup.UNKNOWN,
                ContractProbePolicy.sandboxCleanup(true, true, null));

        String line = ContractProbePolicy.sandboxLogLine("cleanup", "world", 123, Cleanup.RESIDUAL);
        check("沙箱日志有稳定前缀 contract.probe.sandbox：" + line,
                line.startsWith("contract.probe.sandbox "));
        check("沙箱日志带 tag/id/cleanup：" + line,
                line.contains("tag=world") && line.contains("id=123")
                        && line.contains("cleanup=RESIDUAL"));
    }

    // ---------------------------------------------------------------- 分帧（任务 0）

    private static void testBudgetParsing() {
        eq("预算默认 5ms", 5L, ContractProbePolicy.DEFAULT_BUDGET_MILLIS);
        eq("空值 → 默认", 5L, ContractProbePolicy.parseBudgetMillis(null));
        eq("非法 → 默认", 5L, ContractProbePolicy.parseBudgetMillis("abc"));
        eq("0 → 默认（0 无法推进）", 5L, ContractProbePolicy.parseBudgetMillis("0"));
        eq("正常值保留", 3L, ContractProbePolicy.parseBudgetMillis("3"));
        eq("下限 1ms", 1L, ContractProbePolicy.parseBudgetMillis("1"));
        eq("负值 → 默认", 5L, ContractProbePolicy.parseBudgetMillis("-7"));
        eq("上限 50ms", 50L, ContractProbePolicy.parseBudgetMillis("999"));
    }

    /** 分帧的原子步必须覆盖每一个需要真正执行的项，且每项只出现一次。 */
    private static void testFramedStepsCoverWhitelist() {
        List<String> steps = ContractProbePolicy.framedSteps();
        check("至少 5 个原子步（实际 " + steps.size() + "）", steps.size() >= 5);
        eq("首步是创建内存沙箱", ContractProbePolicy.STEP_MEMORY_SANDBOX, steps.get(0));
        eq("末步是 publish", ContractProbePolicy.STEP_PUBLISH, steps.get(steps.size() - 1));
        check("内存沙箱清理在 world 之前",
                steps.indexOf(ContractProbePolicy.STEP_MEMORY_CLEANUP)
                        < steps.indexOf(ContractProbePolicy.STEP_WORLD_PIPELINE));

        Set<String> seen = new LinkedHashSet<>();
        for (String step : steps) {
            for (String id : ContractProbePolicy.itemsOfStep(step)) {
                check("项 " + id + " 只出现在一个原子步里", seen.add(id));
            }
        }
        for (Item item : ContractProbePolicy.enabledPlan()) {
            if (item.kind() == Kind.DELEGATED) {
                check("DELEGATED 项 " + item.id() + " 不占原子步（由 publish 填）",
                        !seen.contains(item.id()));
            } else {
                check("可执行项 " + item.id() + " 被原子步覆盖", seen.contains(item.id()));
            }
        }
    }

    private static void testFramerSuspendsAndResumes() {
        ContractProbePolicy.Framer framer = ContractProbePolicy.Framer.of(
                List.of("a", "b", "c"), 5L, 1_000L);
        check("新轮 active", framer.active());
        check("新 tick 可以开始", framer.beginTick(1_000L, 60_000L));
        eq("当前步 a", "a", framer.current());
        framer.completeStep(3L);
        eq("走完 a 后 estimate=3", 3L, framer.estimateMillis("a"));
        // 3 + 1(b 的首次估计) = 4 <= 5 → 还能再走一步
        check("预算内可以再走一步", framer.canStartStep());
        framer.completeStep(4L);
        eq("两步后 index=2", 2, framer.index());
        check("已用 7ms 超过预算 → 本 tick 挂起", !framer.canStartStep());
        check("挂起时仍未完成", !framer.complete());
        eq("挂起时当前步是 c", "c", framer.current());

        // 下一 tick 续跑：tick 计数增加，但从 c 继续，不回退
        check("下一 tick 恢复", framer.beginTick(1_050L, 60_000L));
        eq("恢复后 tick 数 = 2", 2, framer.ticks());
        eq("恢复后仍从 c 继续", "c", framer.current());
        check("新 tick 可以开始", framer.canStartStep());
        framer.completeStep(1L);
        check("三步走完 → complete", framer.complete());
        eq("完成后 current=null", null, framer.current());
    }

    private static void testFramerLearnsStepCost() {
        // 同一个步名重复出现：第二份的估计来自第一份的实际耗时。
        ContractProbePolicy.Framer framer = ContractProbePolicy.Framer.of(
                List.of("heavy", "heavy"), 5L, 0L);
        framer.beginTick(0L, 60_000L);
        framer.completeStep(20L);
        eq("学到的耗时 = 20ms", 20L, framer.estimateMillis("heavy"));
        check("20ms 已超预算，本 tick 不再开始同名步", !framer.canStartStep());
        check("下一 tick 仍会执行它（不让超预算步饥饿）", framer.beginTick(1L, 60_000L)
                && framer.canStartStep());
    }

    private static void testFramerAbortDiscardsRound() {
        ContractProbePolicy.Framer framer = ContractProbePolicy.Framer.of(
                List.of("a", "b", "c"), 5L, 0L);
        framer.beginTick(0L, 60_000L);
        framer.completeStep(1L);
        framer.abort("players-offline");
        check("丢弃后不再 active", !framer.active());
        check("丢弃后不算完成（不会 publish）", !framer.complete());
        eq("丢弃原因保留", "players-offline", framer.abortReason());
        eq("丢弃后 current=null", null, framer.current());

        // 下一轮从 0 开始，不继承上次的半轮下标
        ContractProbePolicy.Framer next = ContractProbePolicy.Framer.of(
                List.of("a", "b", "c"), 5L, 100L);
        eq("新轮从第一步开始", "a", next.current());
        eq("新轮 index=0", 0, next.index());
    }

    private static void testFramerTimeout() {
        ContractProbePolicy.Framer framer = ContractProbePolicy.Framer.of(
                List.of("a", "b"), 5L, 1_000L);
        framer.beginTick(1_000L, 60_000L);
        framer.completeStep(1L);
        check("整轮超时 → beginTick 返回 false", !framer.beginTick(61_001L, 60_000L));
        check("超时被记为丢弃", !framer.active());
        eq("超时原因", "round-timeout", framer.abortReason());
    }

    private static void testFramerEmptyRound() {
        ContractProbePolicy.Framer empty = ContractProbePolicy.Framer.of(List.of(), 5L, 0L);
        check("空步序列不 active", !empty.active());
        check("空步序列视为已完成", empty.complete());
        eq("空步序列 current=null", null, empty.current());
        check("空步序列 beginTick=false", !empty.beginTick(0L, 60_000L));
    }

    // ---------------------------------------------------------------- helpers

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
    }

    private static void eq(String name, Object expected, Object actual) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        check(name + "（期望=" + expected + " 实际=" + actual + "）", ok);
    }
}
