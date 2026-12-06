package cn.autoforged.star_sword_mod_1785589476.discovery;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import net.minecraft.world.entity.LivingEntity;

import java.lang.reflect.Field;
import java.util.List;

/**
 * 把 P1 差分定位的候选列表渲染成<b>人可读的多行报告</b>，并负责打到 {@link ModLog}。
 *
 * <h2>为什么单独一个类</h2>
 * <p>发现器只在开发期/排查期使用，结论是"给人看的"而不是"给代码用的"。把渲染从
 * {@link HealthDiffer} 里拆出来，好处是：
 * <ul>
 *   <li>日志格式可以独立演进而不动评分逻辑；</li>
 *   <li>报告只依赖 {@link HealthCandidate} 的公开字段，接线方/别的组件也能复用同一段格式；</li>
 *   <li>渲染失败不能影响发现流程本身——所以所有方法内部 try/catch，最差返回一行错误摘要。</li>
 * </ul>
 *
 * <p><b>纯只读</b>：只读候选与实体属性，不写任何血量字段。
 */
public final class DiscoveryReport {

    /** 结论行前缀，便于日志里 grep。 */
    private static final String CONCLUSION_PREFIX = "结论：";

    /** 报告分隔线宽度（纯排版）。 */
    private static final int WIDTH = 72;

    private DiscoveryReport() {
    }

    // ===================== 渲染 =====================

    /** 渲染一个实体的差分报告；实体为 {@code null} 时实体标签退化为 {@code "?"}。 */
    public static String render(LivingEntity entity, List<HealthCandidate> candidates) {
        String label;
        try {
            label = entity == null ? "?" : (ModLog.describe(entity) + " 类=" + entity.getClass().getName());
        } catch (Throwable t) {
            label = entity == null ? "?" : String.valueOf(entity);
        }
        return render(label, candidates);
    }

    /**
     * 渲染核心：实体标签可以随意给（"实体"、"玩家A"、完整描述串都行），便于非实体场景复用。
     *
     * <p>输出结构：
     * <pre>
     * ===== 差分发现报告（P1） =====
     * 实体：&lt;实体标签&gt;
     * 口径：总闸=... 差分=... 候选上限=...
     * 候选：N 个
     *   [1] score=8 kind=UNKNOWN polarity=HEALTH_LIKE
     *       字段：owner.field (origin)
     *       证据：...
     *   ...
     * 结论：最可能=...（score=8）
     * </pre>
     * <p>没有候选时明确说明"这次没有字段跟随伤害变化"，而不是留空——空报告最常见的原因是
     * 伤害根本没落地（被取消/被无敌帧吃掉），要让人一眼看出来。
     */
    public static String render(String entityLabel, List<HealthCandidate> candidates) {
        StringBuilder out = new StringBuilder(512);
        try {
            out.append("===== 差分发现报告（P1） ").append(repeat('=', 20)).append('\n');
            out.append("实体：").append(entityLabel == null || entityLabel.isBlank() ? "?" : entityLabel).append('\n');
            out.append("口径：").append(safeOptions()).append('\n');
            int count = candidates == null ? 0 : candidates.size();
            out.append("候选：").append(count).append(" 个").append('\n');
            if (count == 0) {
                out.append("  （空）本次没有字段跟随伤害变化：确认伤害真的落地、且不是被取消/免疫。\n");
            } else {
                int index = 1;
                for (HealthCandidate candidate : candidates) {
                    if (candidate == null) {
                        continue;
                    }
                    out.append("  [").append(index++).append("] score=").append(candidate.score)
                            .append(" kind=").append(candidate.kind)
                            .append(" polarity=").append(candidate.polarity).append('\n');
                    out.append("       字段：").append(describeHandle(candidate)).append('\n');
                    out.append("       证据：").append(candidate.evidence.isEmpty() ? "(无)" : candidate.evidence)
                            .append('\n');
                }
            }
            out.append(conclusion(candidates)).append('\n');
            out.append(repeat('-', WIDTH)).append('\n');
            out.append("说明：本报告由只读差分定位生成，未写入任何字段；极性/语义以其它组件的字节码与写入判定为准。");
        } catch (Throwable t) {
            return "===== 差分发现报告（P1） =====\n报告渲染失败：" + t;
        }
        return out.toString();
    }

    /**
     * 只给结论行（不含候选明细），供别处拼日志。
     *
     * <p>并列第一的情况会全部列出——同分候选通常是"血量存储字段 + 镜像副本"，只报一个会误导。
     */
    public static String conclusion(List<HealthCandidate> candidates) {
        try {
            if (candidates == null || candidates.isEmpty()) {
                return CONCLUSION_PREFIX + "未发现候选（可能是伤害未落地，或血量不在 float/double 字段上）";
            }
            int best = Integer.MIN_VALUE;
            for (HealthCandidate candidate : candidates) {
                if (candidate != null) {
                    best = Math.max(best, candidate.score);
                }
            }
            StringBuilder sb = new StringBuilder(CONCLUSION_PREFIX).append("最可能=");
            boolean first = true;
            boolean hasDerivedTop = false;
            for (HealthCandidate candidate : candidates) {
                if (candidate == null || candidate.score != best) {
                    continue;
                }
                if (!first) {
                    sb.append(" 或 ");
                }
                sb.append(describeHandle(candidate)).append("（score=").append(candidate.score).append('）');
                first = false;
                if (candidate.kind == HealthCandidate.Kind.DERIVED) {
                    hasDerivedTop = true;
                }
            }
            if (first) {
                return CONCLUSION_PREFIX + "未发现候选";
            }
            if (hasDerivedTop) {
                sb.append("；注意：最高分里含派生字段嫌疑（排队复核判定为 DERIVED），写入可能被下一 tick 覆盖");
            } else {
                sb.append("；仍需写入验证：若写后下一 tick 被覆盖，则它是派生字段");
            }
            return sb.toString();
        } catch (Throwable t) {
            return CONCLUSION_PREFIX + "结论生成失败：" + t;
        }
    }

    // ===================== 打日志 =====================

    /**
     * 把报告逐行打到 {@link ModLog}（分类 {@link ModLog#PARSE}）。
     *
     * <p>逐行输出而不是打一个多行大块：ModLog 每行都会带调用层信息、并按行写独立日志文件，
     * 多行字符串在 log4j 里会变成一条带换行的记录，反而不便于按行过滤/比对。
     */
    public static void log(LivingEntity entity, List<HealthCandidate> candidates) {
        try {
            String report = render(entity, candidates);
            for (String line : report.split("\n")) {
                if (!line.isBlank()) {
                    ModLog.log(ModLog.PARSE, line);
                }
            }
        } catch (Throwable t) {
            ModLog.log(ModLog.PARSE, "差分报告输出失败", t);
        }
    }

    /** 便捷重载：只要结论行打日志（候选明细已经由别处输出时用）。 */
    public static void logConclusion(String entityLabel, List<HealthCandidate> candidates) {
        try {
            ModLog.log(ModLog.PARSE, "差分结论 实体=" + (entityLabel == null ? "?" : entityLabel)
                    + " " + conclusion(candidates));
        } catch (Throwable t) {
            ModLog.log(ModLog.PARSE, "差分结论输出失败", t);
        }
    }

    // ===================== 内部工具 =====================

    /** {@code owner + kind + polarity + score + evidence} 里的 handle 部分（空值安全）。 */
    private static String describeHandle(HealthCandidate candidate) {
        if (candidate == null || candidate.handle == null) {
            return "?";
        }
        try {
            ValueHandle handle = candidate.handle;
            Field field = handle.field();
            Object owner = handle.owner();
            String ownerName = owner == null ? "?" : owner.getClass().getName();
            String fieldName = field == null ? "?" : field.getName();
            String origin = handle.origin() == null ? "" : handle.origin();
            return ownerName + "." + fieldName + (origin.isEmpty() ? "" : " (" + origin + ")");
        } catch (Throwable t) {
            return String.valueOf(candidate.handle);
        }
    }

    private static String safeOptions() {
        try {
            return DiscoveryOptions.describe();
        } catch (Throwable t) {
            return "开关读取失败：" + t;
        }
    }

    private static String repeat(char c, int times) {
        StringBuilder sb = new StringBuilder(times);
        for (int i = 0; i < times; i++) {
            sb.append(c);
        }
        return sb.toString();
    }
}
