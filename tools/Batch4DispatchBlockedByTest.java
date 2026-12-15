import cn.autoforged.star_sword_mod_1785589476.dispatch.DispatchPolicy;
import cn.autoforged.star_sword_mod_1785589476.helper.AttackOptions;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 批次 4-6：dispatch 条件链 blockedBy 可观测 + 玩家纳入清场移除的离线回归。
 *
 * <p>只验证纯函数与源码接线：
 * <ul>
 *   <li>{@link DispatchPolicy.Danger#blockedBy} 及其同组纯函数覆盖全部条件 id；</li>
 *   <li>危险区三条开关默认仍为关闭，{@code -D} 不能把默认改成开；</li>
 *   <li>玩家纳入清场移除的规则（clear_remove + remove_including_players）在
 *       area / clearMobsInRadius / KillLockProfile 三处一致。</li>
 * </ul>
 *
 * <p>不启动 Minecraft、不读存档。带 MC 类型的路径用源码字符串断言，不直接加载类。
 *
 * <pre>
 * # 先构建主类（javac 只需读 build/classes，不需要 MC 运行期）
 * gradlew compileJava -x createMinecraftArtifacts
 * javac -encoding UTF-8 -cp build\classes\java\main -d build\tools-batch4 tools\Batch4DispatchBlockedByTest.java
 * java -cp "build\tools-batch4;build\classes\java\main" Batch4DispatchBlockedByTest
 * </pre>
 */
public final class Batch4DispatchBlockedByTest {

    private static int checks;
    private static int failures;

    private Batch4DispatchBlockedByTest() {
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("star_sword.dispatch.hollowOnHit", "true");
        System.setProperty("star_sword.dispatch.swapOnHit", "true");
        System.setProperty("star_sword.attack.removeIncludingPlayers", "true");
        System.clearProperty(DispatchPolicy.Danger.PROP_OP_LEVEL);

        // ===================== 1. 条件 id 清单（互斥 / 可读 / 稳定） =====================
        List<String> ids = DispatchPolicy.Danger.BLOCKED_IDS;
        check("id 清单: 共 14 条", ids.size() == 14);
        Set<String> unique = new HashSet<>(ids);
        check("id 清单: 互不重复", unique.size() == ids.size());
        check("id 清单: 非空且可读", ids.stream().allMatch(s -> s != null && !s.isBlank()
                && s.matches("[a-z][a-z0-9-]*")));
        check("id 清单: switches-off", DispatchPolicy.Danger.BLOCKED_SWITCHES_OFF.equals("switches-off"));
        check("id 清单: no-permission", DispatchPolicy.Danger.BLOCKED_NO_PERMISSION.equals("no-permission"));
        check("id 清单: not-sneaking", DispatchPolicy.Danger.BLOCKED_NOT_SNEAKING.equals("not-sneaking"));
        check("id 清单: player-target", DispatchPolicy.Danger.BLOCKED_PLAYER_TARGET.equals("player-target"));
        check("id 清单: protected-entity",
                DispatchPolicy.Danger.BLOCKED_PROTECTED_ENTITY.equals("protected-entity"));
        check("id 清单: platform-class",
                DispatchPolicy.Danger.BLOCKED_PLATFORM_CLASS.equals("platform-class"));
        check("id 清单: self-class", DispatchPolicy.Danger.BLOCKED_SELF_CLASS.equals("self-class"));
        check("id 清单: unknown-class",
                DispatchPolicy.Danger.BLOCKED_UNKNOWN_CLASS.equals("unknown-class"));
        check("id 清单: stale-target", DispatchPolicy.Danger.BLOCKED_STALE_TARGET.equals("stale-target"));
        check("id 清单: session-cap", DispatchPolicy.Danger.BLOCKED_SESSION_CAP.equals("session-cap"));
        check("id 清单: class-window", DispatchPolicy.Danger.BLOCKED_CLASS_WINDOW.equals("class-window"));
        check("id 清单: no-server-level",
                DispatchPolicy.Danger.BLOCKED_NO_SERVER_LEVEL.equals("no-server-level"));
        check("id 清单: no-player", DispatchPolicy.Danger.BLOCKED_NO_PLAYER.equals("no-player"));
        check("id 清单: plan-empty", DispatchPolicy.Danger.BLOCKED_PLAN_EMPTY.equals("plan-empty"));

        // ===================== 2. blockedBy：开关 / 权限 / 潜行 / 目标 =====================
        check("blockedBy: 开关全关 → switches-off，且优先于权限/潜行/目标",
                "switches-off".equals(DispatchPolicy.Danger.blockedBy(false, 0, false, "player")));
        check("blockedBy: 权限不足 → no-permission（默认 OP2，实际 OP1）",
                "no-permission".equals(DispatchPolicy.Danger.blockedBy(true, 1, true, null)));
        check("blockedBy: 非潜行 → not-sneaking",
                "not-sneaking".equals(DispatchPolicy.Danger.blockedBy(true, 2, false, null)));
        check("blockedBy: 全部通过 → null",
                DispatchPolicy.Danger.blockedBy(true, 2, true, null) == null);
        check("blockedBy: 目标玩家（原始 reason=player）→ player-target",
                "player-target".equals(DispatchPolicy.Danger.blockedBy(true, 2, true, "player")));
        check("blockedBy: 受保护实体 → protected-entity",
                "protected-entity".equals(DispatchPolicy.Danger.blockedBy(true, 2, true, "protected-entity")));
        check("blockedBy: 平台类 → platform-class",
                "platform-class".equals(DispatchPolicy.Danger.blockedBy(true, 2, true, "platform-class")));
        check("blockedBy: 我方类 → self-class",
                "self-class".equals(DispatchPolicy.Danger.blockedBy(true, 2, true, "self-class")));
        check("blockedBy: 类名未知 → unknown-class",
                "unknown-class".equals(DispatchPolicy.Danger.blockedBy(true, 2, true, "unknown-class")));
        check("blockedBy: 顺序固定（非潜行优先于目标筛选）",
                "not-sneaking".equals(DispatchPolicy.Danger.blockedBy(true, 2, false, "player")));
        check("blockedBy: 权限优先于潜行",
                "no-permission".equals(DispatchPolicy.Danger.blockedBy(true, 1, false, "player")));

        // ===================== 3. blockedByTarget 映射 =====================
        check("blockedByTarget: null 放行", DispatchPolicy.Danger.blockedByTarget(null) == null);
        check("blockedByTarget: player → player-target",
                "player-target".equals(DispatchPolicy.Danger.blockedByTarget("player")));
        check("blockedByTarget: protected-entity 原样",
                "protected-entity".equals(DispatchPolicy.Danger.blockedByTarget("protected-entity")));
        check("blockedByTarget: platform-class 原样",
                "platform-class".equals(DispatchPolicy.Danger.blockedByTarget("platform-class")));
        check("blockedByTarget: self-class 原样",
                "self-class".equals(DispatchPolicy.Danger.blockedByTarget("self-class")));
        check("blockedByTarget: unknown-class 原样",
                "unknown-class".equals(DispatchPolicy.Danger.blockedByTarget("unknown-class")));
        check("skipReason 与 blockedBy 一致（玩家）",
                "player".equals(DispatchPolicy.Danger.skipReason("x.Y", true, false))
                        && "player-target".equals(DispatchPolicy.Danger.blockedByTarget(
                        DispatchPolicy.Danger.skipReason("x.Y", true, false))));
        check("skipReason 与 blockedBy 一致（平台类）",
                "platform-class".equals(DispatchPolicy.Danger.skipReason(
                        "net.minecraft.world.entity.Entity", false, false))
                        && "platform-class".equals(DispatchPolicy.Danger.blockedByTarget(
                        DispatchPolicy.Danger.skipReason(
                                "net.minecraft.world.entity.Entity", false, false))));

        // ===================== 4. 后续条件纯函数 =====================
        check("rejectReason: session-cap → session-cap",
                "session-cap".equals(DispatchPolicy.Danger.blockedByRejectReason("session-cap")));
        check("rejectReason: class-window → class-window",
                "class-window".equals(DispatchPolicy.Danger.blockedByRejectReason("class-window")));
        check("rejectReason: no-player → no-player",
                "no-player".equals(DispatchPolicy.Danger.blockedByRejectReason("no-player")));
        check("rejectReason: null 放行", DispatchPolicy.Danger.blockedByRejectReason(null) == null);
        check("staleTarget: true → stale-target",
                "stale-target".equals(DispatchPolicy.Danger.blockedByStaleTarget(true)));
        check("staleTarget: false 放行", DispatchPolicy.Danger.blockedByStaleTarget(false) == null);
        check("serverLevel: false → no-server-level",
                "no-server-level".equals(DispatchPolicy.Danger.blockedByServerLevel(false)));
        check("serverLevel: true 放行", DispatchPolicy.Danger.blockedByServerLevel(true) == null);
        check("plan: 0 → plan-empty", "plan-empty".equals(DispatchPolicy.Danger.blockedByPlan(0)));
        check("plan: 负数 → plan-empty", "plan-empty".equals(DispatchPolicy.Danger.blockedByPlan(-1)));
        check("plan: 正数放行", DispatchPolicy.Danger.blockedByPlan(7) == null);

        // ===================== 5. 默认仍关闭（不扩大） =====================
        System.clearProperty(DispatchPolicy.Danger.PROP_OP_LEVEL);
        System.clearProperty(DispatchPolicy.Danger.PROP_SCOPE);
        System.clearProperty(DispatchPolicy.Danger.PROP_MAX_PER_SESSION);
        UUID fresh = UUID.randomUUID();
        check("默认值: hollow 默认关", !AttackOptions.dispatchHollow(null) && !AttackOptions.dispatchHollow(fresh));
        check("默认值: swap 默认关",
                !AttackOptions.dispatchSwapContainer(null) && !AttackOptions.dispatchSwapContainer(fresh));
        check("默认值: remove_including_players 默认关",
                !AttackOptions.removeIncludingPlayers(null) && !AttackOptions.removeIncludingPlayers(fresh));
        check("默认值: 启动属性改不动默认关",
                !AttackOptions.dispatchHollowDefault()
                        && !AttackOptions.dispatchSwapContainerDefault()
                        && !AttackOptions.removeIncludingPlayersDefault());

        // ===================== 6. 源码接线：maybeDangerousDispatch =====================
        String events = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/event/ModForgeEvents.java");
        check("条件链: 使用 blockedBy 纯函数", events.contains("DispatchPolicy.Danger.blockedBy("));
        check("条件链: 目标筛选用 blockedByTarget", events.contains("DispatchPolicy.Danger.blockedByTarget("));
        check("条件链: 限频用 blockedByRejectReason",
                events.contains("DispatchPolicy.Danger.blockedByRejectReason("));
        check("条件链: 过时目标用 blockedByStaleTarget",
                events.contains("DispatchPolicy.Danger.blockedByStaleTarget("));
        check("条件链: 维度用 blockedByServerLevel",
                events.contains("DispatchPolicy.Danger.blockedByServerLevel("));
        check("条件链: 计划为空用 blockedByPlan", events.contains("DispatchPolicy.Danger.blockedByPlan("));
        check("条件链: 默认全关不再静默 return",
                !events.contains("if (!hollow && !swap) {"));
        check("条件链: switches-off 用 40t 限频日志",
                events.contains("dispatch.auto.blocked:\" + player.getUUID() + \":switches-off\"")
                        && events.contains("dispatch.auto.blocked blockedBy=")
                        && events.contains("ModLog.TICK_INTERVAL"));
        check("条件链: 保留原有权限日志 key 与间隔",
                events.contains("\"dispatch.danger.op:\" + player.getUUID(), ModLog.TICK_INTERVAL"));
        check("条件链: 保留原有 armed 日志 key 与间隔",
                events.contains("\"dispatch.auto.armed:\" + player.getUUID(),")
                        && events.contains("DispatchPolicy.Danger.ARMED_LOG_TICKS"));
        check("条件链: 每个 early return 日志都带 blockedBy",
                count(events, "blockedBy=") >= 9);

        // ===================== 7. 源码接线：玩家纳入清场移除 =====================
        String attack = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/StarSwordAttack.java");
        check("area: 读取 attack_remove_including_players",
                attack.contains("AttackOptions.removeIncludingPlayers(player.getUUID())"));
        check("area: 清场规则走 KillLockProfile.removalBlockedBy",
                attack.contains("KillLockProfile.removalBlockedBy("));
        check("area: 玩家与生物共用 clearTarget",
                attack.contains("clearTarget(\"StarSwordAttack.area\""));
        check("area: 玩家保持普通全力一击（不做清零/归零）",
                attack.contains("KillHelper.executeFullAttack(target, player, level, false);"));
        check("area: 玩家移除仍记录 KillLockProfile 档位",
                attack.contains("KillLockProfile.capture(player, false, remove, depth, playerTarget)"));
        check("area: 移除走 EntityRemover / LootHelper 既有路径",
                attack.contains("EntityRemover.clearFromLists(target, serverLevel)")
                        && attack.contains("LootHelper.forceRemoveAndDrop(target, level)"));
        check("area: 玩家移除记录日志", attack.contains("清场移除纳入玩家"));

        String search = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/EntitySearchHelper.java");
        check("clearMobsInRadius: 读取玩家纳入开关",
                search.contains("AttackOptions.removeIncludingPlayers(player.getUUID())"));
        check("clearMobsInRadius: 玩家仅在开关开启时纳入目标",
                search.contains("(e instanceof Player) || includePlayers"));
        check("clearMobsInRadius: 与 area 共用 clearTarget",
                search.contains("StarSwordAttack.clearTarget(\"clearMobsInRadius\""));
        check("clearMobsInRadius: 闸门记录 blockedBy",
                search.contains("blockedBy=\" + gateBlocked"));

        String lock = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/KillLockProfile.java");
        check("KillLockProfile: 规则函数含 clear-remove-off",
                lock.contains("BLOCKED_CLEAR_REMOVE_OFF = \"clear-remove-off\"")
                        && lock.contains("if (!clearRemove)"));
        check("KillLockProfile: 玩家未开启时不摘",
                lock.contains("BLOCKED_PLAYER_REMOVE_OFF = \"player-remove-off\"")
                        && lock.contains("if (playerTarget && !includePlayers)"));
        check("KillLockProfile: 玩家锁每 tick 重新核对开关",
                lock.contains("AttackOptions.removeIncludingPlayers(owner.getUUID())"));
        check("KillLockProfile: capture 有玩家目标重载",
                lock.contains("return capture(owner, zeroing, remove, removeDepth, false);")
                        && lock.contains("boolean playerTarget) {"));

        System.out.println();
        if (failures == 0) {
            System.out.println("BATCH4 DISPATCH BLOCKEDBY TEST OK (" + checks + " checks)");
        } else {
            System.out.println("BATCH4 DISPATCH BLOCKEDBY TEST FAIL (" + failures + "/" + checks + ")");
            System.exit(1);
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL " + name);
        }
    }

    private static int count(String text, String needle) {
        int n = 0;
        int at = 0;
        while ((at = text.indexOf(needle, at)) >= 0) {
            n++;
            at += needle.length();
        }
        return n;
    }

    private static String read(String relative) throws Exception {
        Path path = Path.of(System.getProperty("user.dir")).resolve(relative);
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException("找不到文件: " + path);
        }
        return Files.readString(path, StandardCharsets.UTF_8);
    }
}
