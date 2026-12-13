import cn.autoforged.star_sword_mod_1785589476.dispatch.DispatchPolicy;
import cn.autoforged.star_sword_mod_1785589476.helper.AttackOptions;
import cn.autoforged.star_sword_mod_1785589476.helper.AttackTargets;
import cn.autoforged.star_sword_mod_1785589476.helper.RemovalPolicy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.ToIntFunction;

/**
 * 危险区（面板可操控的三条能力）的离线回归（≥ 20 checks）。
 *
 * <p>验的是"面板上看着关、服务端却按开跑"这类偏差：默认值 / 分组 / 权限矩阵 / 目标筛选 /
 * 潜行门 / 限频 / "不豁免玩家"只影响移除层 / 320px 文案折行。
 *
 * <p>不启动 Minecraft、不 attach agent、不读存档。判据本身刻意做到"纯函数"，
 * 所以这里断了，运行期就一定是同一个结论。
 *
 * <pre>
 * # 先构建主类（javac 只需读 build/classes，不需要 MC 运行期）
 * gradlew compileJava -x createMinecraftArtifacts
 * javac -encoding UTF-8 -cp build\classes\java\main -d build\tools-test tools\MechanicDangerousTest.java
 * java -cp "build\tools-test;build\classes\java\main" MechanicDangerousTest
 * </pre>
 */
public final class MechanicDangerousTest {

    private static int checks;
    private static int failures;

    private MechanicDangerousTest() {
    }

    public static void main(String[] args) throws Exception {
        // 先设上"看起来能打开危险区"的启动属性：三条都不许读它们（默认全关是约束，不是默认值）。
        System.setProperty("star_sword.dispatch.hollowOnHit", "true");
        System.setProperty("star_sword.dispatch.swapOnHit", "true");
        System.setProperty("star_sword.attack.removeIncludingPlayers", "true");

        String hollowId = DispatchPolicy.Danger.ID_HOLLOW;
        String swapId = DispatchPolicy.Danger.ID_SWAP;
        String playersId = DispatchPolicy.Danger.ID_REMOVE_PLAYERS;

        // ===================== 1. 默认值（运行期口径） =====================
        check("默认值: attack_dispatch_hollow 默认关", !AttackOptions.dispatchHollow(null));
        check("默认值: attack_dispatch_swapcontainer 默认关", !AttackOptions.dispatchSwapContainer(null));
        check("默认值: attack_remove_including_players 默认关",
                !AttackOptions.removeIncludingPlayers(null));
        check("默认值: 未设置过的玩家仍然读到关",
                !AttackOptions.dispatchHollow(UUID.randomUUID())
                        && !AttackOptions.dispatchSwapContainer(UUID.randomUUID())
                        && !AttackOptions.removeIncludingPlayers(UUID.randomUUID()));
        check("默认值: -D 启动属性不能把危险区改成默认开（三条读的是写死 false）",
                !AttackOptions.dispatchHollowDefault()
                        && !AttackOptions.dispatchSwapContainerDefault()
                        && !AttackOptions.removeIncludingPlayersDefault());
        String attackOptionsSrc = read(
                "src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/AttackOptions.java");
        check("默认值: 危险区默认值不读系统属性",
                attackOptionsSrc.contains("DISPATCH_HOLLOW_DEFAULT = false;")
                        && attackOptionsSrc.contains("DISPATCH_SWAP_DEFAULT = false;")
                        && attackOptionsSrc.contains("REMOVE_INCLUDING_PLAYERS_DEFAULT = false;"));

        // ===================== 2. 注册/分组（源码接线） =====================
        check("注册: 三条 id 都被 isDangerous 认出",
                DispatchPolicy.Danger.isDangerous(hollowId)
                        && DispatchPolicy.Danger.isDangerous(swapId)
                        && DispatchPolicy.Danger.isDangerous(playersId));
        check("注册: 其它项不是危险项",
                !DispatchPolicy.Danger.isDangerous("attack_clear_remove")
                        && !DispatchPolicy.Danger.isDangerous(null));
        String registry = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/MechanicRegistry.java");
        check("注册: hollow 在攻击组",
                registry.contains("dangerousPlayer(DispatchPolicy.Danger.ID_HOLLOW, GROUP_ATTACK)"));
        check("注册: swapcontainer 在攻击组",
                registry.contains("dangerousPlayer(DispatchPolicy.Danger.ID_SWAP, GROUP_ATTACK)"));
        check("注册: remove_including_players 在移除(清场)组",
                registry.contains("dangerousPlayer(DispatchPolicy.Danger.ID_REMOVE_PLAYERS, GROUP_CLEAR)"));
        check("注册: 危险项默认值恒为 false（dangerousPlayer 里写死）",
                registry.contains("new Def(id, Kind.BOOL_PLAYER, false, null, null,")
                        && !registry.contains("dangerousPlayer(DispatchPolicy.Danger.ID_HOLLOW, GROUP_ATTACK, true)"));
        check("注册: 权限走配置覆盖而非 kind 默认 0",
                registry.contains("DispatchPolicy.Danger.opLevel()") && registry.contains("public int opLevel()"));

        // ===================== 3. 权限矩阵 =====================
        check("权限: 默认要求 OP2", DispatchPolicy.Danger.opLevel() == 2);
        check("权限: 0 = 任意玩家", DispatchPolicy.Danger.opLevel("0") == 0);
        check("权限: 非法值回落 2", DispatchPolicy.Danger.opLevel("abc") == 2);
        check("权限: 上限钳到 4", DispatchPolicy.Danger.opLevel("9") == 4);
        check("权限: op2 可用", DispatchPolicy.Danger.permitted(2, 2));
        check("权限: op1 不可用", !DispatchPolicy.Danger.permitted(2, 1));
        check("权限: op4 可用", DispatchPolicy.Danger.permitted(2, 4));
        check("权限: config=0 时普通玩家可用", DispatchPolicy.Danger.permitted(0, 0));
        check("权限: 要求 3 时 op0 不可用", !DispatchPolicy.Danger.permitted(3, 0));

        // ===================== 4. 处置范围 / 会话上限配置 =====================
        System.clearProperty(DispatchPolicy.Danger.PROP_SCOPE);
        check("范围: 默认 class", "class".equals(DispatchPolicy.Danger.scope()));
        System.setProperty(DispatchPolicy.Danger.PROP_SCOPE, "jar");
        boolean jarScope = "jar".equals(DispatchPolicy.Danger.scope());
        System.setProperty(DispatchPolicy.Danger.PROP_SCOPE, "something-else");
        boolean fallbackScope = "class".equals(DispatchPolicy.Danger.scope());
        System.clearProperty(DispatchPolicy.Danger.PROP_SCOPE);
        check("范围: 可配 jar", jarScope);
        check("范围: 非法值回落 class", fallbackScope);
        System.clearProperty(DispatchPolicy.Danger.PROP_MAX_PER_SESSION);
        check("会话上限: 默认 3", DispatchPolicy.Danger.maxPerSession() == 3);
        check("会话上限: 可配", DispatchPolicy.Danger.maxPerSession("7") == 7);
        check("会话上限: 负数钳到 0", DispatchPolicy.Danger.maxPerSession("-1") == 0);
        check("会话上限: 超大钳到 100", DispatchPolicy.Danger.maxPerSession("9999") == 100);

        // ===================== 5. 目标筛选 =====================
        check("筛选: 玩家被排除", "player".equals(DispatchPolicy.Danger.skipReason("x.Y", true, false)));
        check("筛选: 我方受保护实体被排除",
                "protected-entity".equals(DispatchPolicy.Danger.skipReason("x.Y", false, true)));
        check("筛选: 平台类被排除",
                "platform-class".equals(DispatchPolicy.Danger.skipReason("net.minecraft.world.entity.Entity", false, false)));
        check("筛选: 我方类被排除",
                "self-class".equals(DispatchPolicy.Danger.skipReason(
                        "cn.autoforged.star_sword_mod_1785589476.helper.ModLog", false, false)));
        check("筛选: 普通模组类放行",
                DispatchPolicy.Danger.skipReason("com.example.mod.Mob", false, false) == null);
        check("筛选: 缺类名算 unknown-class",
                "unknown-class".equals(DispatchPolicy.Danger.skipReason("", false, false)));

        // ===================== 6. 潜行门 =====================
        check("触发: 潜行才执行", DispatchPolicy.Danger.mustSneak(true));
        check("触发: 非潜行不执行", !DispatchPolicy.Danger.mustSneak(false));
        check("触发: armed 限频是 40t", DispatchPolicy.Danger.ARMED_LOG_TICKS == 40);

        // ===================== 7. 限频（30s 同类 / 会话上限） =====================
        UUID p1 = UUID.randomUUID();
        long t0 = 1_000_000L;
        check("限频: 首次放行", DispatchPolicy.Danger.Budget.rejectReason(p1, "A", t0, 3) == null);
        DispatchPolicy.Danger.Budget.commit(p1, "A", t0);
        check("限频: 同类 30s 内被拒",
                "class-window".equals(DispatchPolicy.Danger.Budget.rejectReason(p1, "A", t0 + 29_999L, 3)));
        check("限频: 同类满 30s 放行",
                DispatchPolicy.Danger.Budget.rejectReason(p1, "A", t0 + 30_000L, 3) == null);
        check("限频: 不同类不受同类窗口影响",
                DispatchPolicy.Danger.Budget.rejectReason(p1, "B", t0 + 1L, 3) == null);
        DispatchPolicy.Danger.Budget.commit(p1, "B", t0 + 1L);
        DispatchPolicy.Danger.Budget.commit(p1, "C", t0 + 2L);
        check("限频: 本会话已用 3 次",
                DispatchPolicy.Danger.Budget.used(p1) == 3);
        check("限频: 超过会话上限被拒",
                "session-cap".equals(DispatchPolicy.Danger.Budget.rejectReason(p1, "D", t0 + 100_000L, 3)));
        check("限频: 换玩家独立计数",
                DispatchPolicy.Danger.Budget.rejectReason(UUID.randomUUID(), "A", t0, 3) == null);
        DispatchPolicy.Danger.Budget.forget(p1);
        check("限频: 退服清理后归零", DispatchPolicy.Danger.Budget.used(p1) == 0);
        check("限频: tryAcquire 一步记账",
                DispatchPolicy.Danger.Budget.tryAcquire(p1, "A", t0, 3)
                        && !DispatchPolicy.Danger.Budget.tryAcquire(p1, "A", t0 + 1L, 3));
        DispatchPolicy.Danger.Budget.clearAll();

        // ===================== 8. 不豁免玩家：只影响移除层 =====================
        UUID remover = UUID.randomUUID();
        check("豁免: 默认不放宽", !RemovalPolicy.exemptionDisabled());
        check("豁免: 默认 KILLED 仍被拒",
                !RemovalPolicy.isAllowed(RemovalPolicy.Reason.KILLED, true));
        check("豁免: 打开后 KILLED 放行（只放宽移除）",
                RemovalPolicy.isAllowed(RemovalPolicy.Reason.KILLED, true, true));
        check("豁免: 旧实体仍然一律放行",
                RemovalPolicy.isAllowed(RemovalPolicy.Reason.KILLED, false, true));
        check("豁免: UNLOADED_WITH_PLAYER 基线仍放行",
                RemovalPolicy.isAllowed(RemovalPolicy.Reason.UNLOADED_WITH_PLAYER, true));
        check("豁免: CHANGED_DIMENSION 基线仍放行",
                RemovalPolicy.isAllowed(RemovalPolicy.Reason.CHANGED_DIMENSION, true));
        check("豁免: DISCARDED 基线仍被拒",
                !RemovalPolicy.isAllowed(RemovalPolicy.Reason.DISCARDED, true));

        List<String> audit = new ArrayList<>();
        RemovalPolicy.setAudit(audit::add);
        RemovalPolicy.setExemptDisabled(remover, true);
        check("豁免: 打开即全局放宽", RemovalPolicy.exemptionDisabled());
        check("豁免: 两参重载跟着放宽", RemovalPolicy.isAllowed(RemovalPolicy.Reason.KILLED, true));
        RemovalPolicy.setExemptDisabled(remover, false);
        check("豁免: 关闭立即恢复", !RemovalPolicy.exemptionDisabled()
                && !RemovalPolicy.isAllowed(RemovalPolicy.Reason.KILLED, true));
        RemovalPolicy.setAudit(audit::add);
        check("审计: 打开记 removal.exempt.disabled player=",
                audit.stream().anyMatch(l -> l.startsWith("removal.exempt.disabled player=" + remover)));
        check("审计: 关闭记 removal.exempt.restored",
                audit.stream().anyMatch(l -> l.startsWith("removal.exempt.restored player=" + remover)));

        audit.clear();
        RemovalPolicy.setExemptDisabled(remover, true);
        audit.clear();
        RemovalPolicy.isAllowed(RemovalPolicy.Reason.KILLED, true);
        check("审计: 每次放行玩家移除记 removal.player.removed reason=",
                audit.stream().anyMatch(l -> l.startsWith("removal.player.removed reason=KILLED")));
        RemovalPolicy.clearExemptions();
        check("豁免: 停机清理后恢复", !RemovalPolicy.exemptionDisabled());
        RemovalPolicy.setAudit(null);

        // ===================== 9. 最近命中（面板处置的唯一目标来源） =====================
        UUID attacker = UUID.randomUUID();
        UUID mob = UUID.randomUUID();
        check("命中: 无记录返回 null", AttackTargets.last(attacker) == null);
        AttackTargets.recordHit(attacker, mob, String.class);
        AttackTargets.Last last = AttackTargets.last(attacker);
        check("命中: 记录 UUID", last != null && mob.equals(last.targetId()));
        check("命中: 记录运行时类", last != null && last.type() == String.class);
        AttackTargets.forget(attacker);
        check("命中: 退服清理", AttackTargets.last(attacker) == null);
        AttackTargets.recordHit(attacker, mob, String.class);
        AttackTargets.clear();
        check("命中: 停机清空", AttackTargets.last(attacker) == null && AttackTargets.lastSize() == 0);

        // ===================== 10. 320px 文案折行（与面板同一个纯函数） =====================
        String zhJson = read("src/main/resources/assets/star_sword_mod_1785589476/lang/zh_cn.json");
        String enJson = read("src/main/resources/assets/star_sword_mod_1785589476/lang/en_us.json");
        String zhHollow = jsonValue(zhJson, "gui.star_sword_mod_1785589476.mech.attack_dispatch_hollow.desc");
        String zhSwap = jsonValue(zhJson, "gui.star_sword_mod_1785589476.mech.attack_dispatch_swapcontainer.desc");
        String zhPlayers = jsonValue(zhJson, "gui.star_sword_mod_1785589476.mech.attack_remove_including_players.desc");
        // 保守度量：CJK 12px / ASCII 6px（比实际字体宽），320px 都装得下就一定不溢出。
        ToIntFunction<Character> metric = ch -> ch < 0x2E80 ? 6 : 12;
        checkFits("文案: 打空目标类 <=320px", zhHollow, metric);
        checkFits("文案: 重建容器 <=320px", zhSwap, metric);
        checkFits("文案: 不豁免玩家 <=320px", zhPlayers, metric);
        checkFits("文案: 危险区副标 <=320px",
                jsonValue(zhJson, "gui.star_sword_mod_1785589476.mech.danger.subtitle.attack"), metric);
        checkFits("文案: 移除栏副标 <=320px",
                jsonValue(zhJson, "gui.star_sword_mod_1785589476.mech.danger.subtitle.clear"), metric);
        check("文案: 折行不丢字", String.join("", DispatchPolicy.Danger.fitLines(zhHollow, 320, metric))
                .equals(zhHollow));
        check("文案: 空串折成一行", DispatchPolicy.Danger.fitLines("", 320, metric).size() == 1);

        // ===================== 11. 面板/服务端接线（防止"画了但没接上"） =====================
        String panel = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/client/gui/MechanicPanelScreen.java");
        check("面板: 有「危险区」小节标题键", panel.contains("mech.danger.section"));
        check("面板: 有不可点的悬停提示键", panel.contains("mech.danger.op_needed"));
        check("面板: 危险区启用时用小节标题行",
                panel.contains("Row.header") && panel.contains("isDangerous()"));
        check("面板: 开启态红字 / 关闭态灰字",
                panel.contains("DANGER_RED") && panel.contains("value ? DANGER_RED : DESC"));
        check("面板: 折行用纯函数且宽度上限 320",
                panel.contains("DispatchPolicy") && panel.contains("DANGER_WRAP_MAX = 320"));

        String service = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/MechanicService.java");
        check("服务端: 快照按 def.opLevel() 判权限", service.contains("hasPermissions(def.opLevel())"));
        check("服务端: 写入二次校验按 def.opLevel()", service.contains("if (!player.hasPermissions(def.opLevel()))"));
        check("服务端: 危险开关写入留痕", service.contains("def.isDangerous()"));

        String events = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/event/ModForgeEvents.java");
        check("触发: 记录最近命中", events.contains("AttackTargets.recordHit("));
        check("触发: 潜行门", events.contains("DispatchPolicy.Danger.mustSneak("));
        check("触发: 非潜行只记 armed", events.contains("dispatch.auto.armed"));
        check("触发: 排除写 dispatch.auto.skip", events.contains("dispatch.auto.skip reason="));
        check("触发: 走 DispatchEngine 单一路径", events.contains("DispatchEngine.enqueueForEntity("));
        check("触发: 容器重建用目标维度", events.contains("ContainerSwap.swapEntities("));

        String state = read("src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/MechanicPlayerState.java");
        check("持久化: 危险三条写 NBT",
                state.contains("attack_dispatch_hollow") && state.contains("attack_dispatch_swapcontainer")
                        && state.contains("attack_remove_including_players"));
        check("持久化: 不豁免玩家接 RemovalPolicy", state.contains("RemovalPolicy.setExemptDisabled("));

        // ===================== 12. 两种语言的文案键齐全 =====================
        for (String key : List.of(
                "gui.star_sword_mod_1785589476.mech.danger.section",
                "gui.star_sword_mod_1785589476.mech.danger.subtitle.attack",
                "gui.star_sword_mod_1785589476.mech.danger.subtitle.clear",
                "gui.star_sword_mod_1785589476.mech.danger.op_needed",
                "gui.star_sword_mod_1785589476.mech.attack_dispatch_hollow",
                "gui.star_sword_mod_1785589476.mech.attack_dispatch_hollow.desc",
                "gui.star_sword_mod_1785589476.mech.attack_dispatch_swapcontainer",
                "gui.star_sword_mod_1785589476.mech.attack_dispatch_swapcontainer.desc",
                "gui.star_sword_mod_1785589476.mech.attack_remove_including_players",
                "gui.star_sword_mod_1785589476.mech.attack_remove_including_players.desc")) {
            check("文案键 zh_cn: " + key.substring(key.lastIndexOf('.') + 1), zhJson.contains("\"" + key + "\""));
            check("文案键 en_us: " + key.substring(key.lastIndexOf('.') + 1), enJson.contains("\"" + key + "\""));
        }
        check("文案: 危险区副标题为「危险区」", "危险区".equals(jsonValue(zhJson,
                "gui.star_sword_mod_1785589476.mech.danger.section")));
        check("文案: 非 OP 提示为「需要管理员权限」", "需要管理员权限".equals(jsonValue(zhJson,
                "gui.star_sword_mod_1785589476.mech.danger.op_needed")));

        System.out.println();
        if (failures == 0) {
            System.out.println("MECHANIC DANGEROUS TEST OK (" + checks + " checks)");
        } else {
            System.out.println("MECHANIC DANGEROUS TEST FAIL (" + failures + "/" + checks + ")");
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

    private static void checkFits(String name, String text, ToIntFunction<Character> metric) {
        List<String> lines = DispatchPolicy.Danger.fitLines(text, 320, metric);
        int max = 0;
        for (String line : lines) {
            int width = 0;
            for (int i = 0; i < line.length(); i++) {
                width += Math.max(0, metric.applyAsInt(line.charAt(i)));
            }
            max = Math.max(max, width);
        }
        check(name + " (max=" + max + "px, lines=" + lines.size() + ")", max <= 320);
    }

    /** 从语言文件里取一个简单字符串值（这里不做通用 JSON 解析，只接受无转义的值）。 */
    private static String jsonValue(String json, String key) {
        String needle = "\"" + key + "\": \"";
        int at = json.indexOf(needle);
        if (at < 0) {
            return "";
        }
        int start = at + needle.length();
        int end = json.indexOf('"', start);
        return end < 0 ? "" : json.substring(start, end);
    }

    private static String read(String relative) throws Exception {
        Path path = Path.of(System.getProperty("user.dir")).resolve(relative);
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException("找不到文件: " + path);
        }
        return Files.readString(path, StandardCharsets.UTF_8);
    }
}
