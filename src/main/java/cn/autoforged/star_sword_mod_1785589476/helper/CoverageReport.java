package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks;
import cn.autoforged.star_sword_mod_1785589476.mixinmon.MixinFailureRegistry;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code /starsword scope}：把"现在到底防住了哪些入口"讲清楚。
 *
 * <h2>为什么需要它</h2>
 * <p>{@code /starsword agent status} 是给开发者看的长快照（十几行，含注入对账、逐钩子存活、趋势），
 * 它回答的是"机制是否在跑"。但玩家/管理员真正会问的是另一个问题：<b>这一局里，我的哪些操作被守住了，
 * 哪些没有？</b>两者不能共用一份输出。
 *
 * <p>这里刻意<b>按能力分组</b>而不是按规则逐条列：25 条规则逐条打印会把聊天栏刷满，而分组后
 * 一眼就能看出"哪一类没生效"。
 *
 * <h2>这张表是手写的，所以必须自带漂移检测</h2>
 * <p>规则表在 agent 侧（{@code Rules.bridge()}），与 mod 侧不在同一个类加载器里，<b>无法引用</b>。
 * 所以本表的规则 id 只能手抄一份，规则表增删时它不会自动跟着变。对策是运行时对账：
 * 把本表条数与 agent 上报的"声明条数"并排打出来，不一致就直接说"本表可能过期"——
 * 表悄悄变成绿灯是这类"覆盖率报告"最典型的失效形态。
 *
 * <h2>读数口径</h2>
 * <ul>
 *   <li><b>生效</b>：该组全部规则都被 agent 真正注入（{@link AgentHooks#hasAgentInjection}，
 *       即 agent 上报的 applied 集合里有这一条）；</li>
 *   <li><b>部分 k/n</b>：只有一部分注入成功（另一部分被单类降级剔除，或目标方法不存在）；</li>
 *   <li><b>未生效</b>：一条都没有。若 agent 本身没在注入（{@code probe} / 未附加），
 *       这里会明确写"未注入"，避免把"没开"读成"被对手打掉了"。</li>
 * </ul>
 *
 * <p>注意这条命令<b>只描述 agent 的覆盖范围</b>，不是"防御强度"的证明：Mixin 兜底层的状态单独一行给出。
 * 两者合起来才是当前这一局的真实覆盖。
 */
// [DEFENSE-MARK] 诊断：给玩家看的"生效范围"报告（/starsword scope）。
public final class CoverageReport {

    /**
     * 一组能力：{@code title} 是聊天栏里的类别名，{@code members} 是人读的方法清单，
     * {@code rules} 是 agent 侧规则 id（与 {@code Rules.bridge()} 一致）。
     */
    private record Group(String title, String members, List<String> rules) {
    }

    /**
     * 手写覆盖表，**共 25 条**，与 {@code Rules.bridge()} 逐条对应。
     *
     * <p>改 agent 侧规则表时这里必须同步；不同步不会崩，但 {@link #describe} 会多打一行
     * "本表可能过期"。这是刻意的：宁可多一行不好看的告警，也不要一份永远全绿的表。
     */
    private static final List<Group> GROUPS = List.of(
            new Group("读取", "getHealth ×4", List.of(
                    "living.getHealth",
                    "player.getHealth",
                    "server_player.getHealth",
                    "local_player.getHealth")),
            new Group("写入", "setHealth 归一 / 同步项写闸门", List.of(
                    "living.setHealth",
                    "synched.set")),
            new Group("伤害", "hurt / 死亡掉落", List.of(
                    "living.hurt",
                    "living.dropAllDeathLoot")),
            new Group("死亡", "判定 ×4 / tickDeath ×2 / die ×3", List.of(
                    "living.isDeadOrDying",
                    "player.isDeadOrDying",
                    "server_player.isDeadOrDying",
                    "local_player.isDeadOrDying",
                    "living.tickDeath",
                    "local_player.tickDeath",
                    "living.die",
                    "player.die",
                    "server_player.die")),
            new Group("移除", "remove / setRemoved / isRemoved / isAlive", List.of(
                    "entity.remove",
                    "entity.setRemoved",
                    "entity.isRemoved",
                    "entity.isAlive")),
            new Group("存档", "save / load", List.of(
                    "living.save",
                    "living.load")),
            new Group("发包", "send ×1（只注入两参重载，一参委派）", List.of(
                    "connection.send2")));

    /** 本表声明的规则条数（漂移检测的分母）。 */
    private static final int TABLE_RULES = GROUPS.stream().mapToInt(group -> group.rules().size()).sum();

    private CoverageReport() {
    }

    /**
     * 生成聊天栏输出（每个元素一行）。
     *
     * @param viewer 发起命令的玩家；控制台调用时为 {@code null}（此时省略"你当前"那一行）
     */
    // [DEFENSE-MARK] 诊断：组装 /starsword scope 的多行输出。
    public static List<String> describe(ServerPlayer viewer) {
        List<String> lines = new ArrayList<>();
        boolean injects = AgentHooks.methodLayerInjects();
        boolean attached = AgentHooks.agentAttached();
        String mode = AgentHooks.agentMode();
        AgentStatus.Channel channel = AgentStatus.channel();
        // 混合通道（native + Java 钩子）必须继续按 Java 注入对账；只有 native-only 才跳过。
        boolean hybrid = AgentStatus.hybrid();
        boolean nativeOnly = channel == AgentStatus.Channel.NATIVE && !hybrid;

        String agentLabel = nativeOnly
                ? "native（仅反腐蚀）"
                : (hybrid ? "native+java钩子" : (attached ? (mode.isEmpty() ? "已附加" : mode) : "未附加"));
        lines.add("方法层生效范围（agent=" + agentLabel + "，状态=" + AgentStatus.state() + "）");
        lines.add(" 方法层通道: " + channel
                + (AgentStatus.channelDetail().isEmpty() ? "" : "（" + AgentStatus.channelDetail() + "）"));
        if (nativeOnly) {
            lines.add(" native 通道（仅反腐蚀）：字节码由 JVMTI 原生 agent 接管，Java 钩子未附加，下表规则仅供参考");
        } else if (hybrid) {
            lines.add(" hybrid 通道：native 反腐蚀 + Java 钩子，下表按 Java 注入对账（状态="
                    + AgentStatus.state() + "）");
        } else if (!injects) {
            // probe / 未附加：这不是"被对手打掉了"，而是本来就没开。两者必须能区分。
            lines.add(" agent 未注入字节码：下列「未生效」表示本层空着，实际防御由 Mixin 兜底承担");
        }

        int active = 0;
        for (Group group : GROUPS) {
            int hit = 0;
            for (String rule : group.rules()) {
                if (AgentHooks.hasAgentInjection(rule)) {
                    hit++;
                }
            }
            active += hit;
            lines.add(" " + group.title() + " " + group.members() + " → " + status(hit, group.rules().size(), injects));
        }

        lines.add(" 对账: " + AgentHooks.describeInjectionState());
        int declared = AgentHooks.declaredInjectionCount();
        if (declared >= 0 && declared != TABLE_RULES) {
            lines.add(" 注意: 本表 " + TABLE_RULES + " 条 / agent 声明 " + declared
                    + " 条，本表可能已过期（规则表增删后需同步 CoverageReport）");
        }

        lines.add(" Mixin 兜底: " + MixinFailureRegistry.describe());

        if (viewer == null) {
            lines.add(" 你当前: 控制台调用（无玩家上下文）");
        } else {
            boolean guarded = false;
            try {
                guarded = SwordGuard.isProtected(viewer);
            } catch (Throwable ignored) {
                // 判定失败按"未受保护"显示：宁可低估，也不要让人以为被防住了。
            }
            lines.add(" 你当前: " + (guarded ? "受保护（持有星辉剑）" : "未受保护（不持剑 / 剑丢失超时）"));
        }
        return lines;
    }

    /** 一组的读数：{@code 生效} / {@code 部分 k/n} / {@code 未生效}。 */
    private static String status(int hit, int total, boolean injects) {
        if (hit == total) {
            return "生效";
        }
        if (hit == 0) {
            return injects ? "未生效" : "未生效（本层未注入）";
        }
        return "部分 " + hit + "/" + total;
    }
}
