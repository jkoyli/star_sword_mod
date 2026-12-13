package cn.autoforged.star_sword_mod_1785589476.pluginguard;

import java.util.Locale;

/**
 * pluginguard 的五态（总规格里的四态，展开为五态）：<b>只记录 / 已中和 / 有争议 / 不可用</b>。
 *
 * <p>与 {@code policy}/native 的现成词汇保持一致：
 * <ul>
 *   <li>{@link #OFF} —— 开关 off，或没有可执行对象；</li>
 *   <li>{@link #REPORT} —— report 档：只产出计划与日志，字节未生效；</li>
 *   <li>{@link #NEUTRALIZED} —— neutralize 档下所有点名类都成功改写成默认返回（只在内存）；</li>
 *   <li>{@link #CONTESTED} —— 有类失败/结构指纹变化/依赖拒绝，不能宣称已中和；</li>
 *   <li>{@link #UNAVAILABLE} —— 运行前提不成立（非 premain、链序未自证）。</li>
 * </ul>
 */
public enum GuardState {

    OFF,
    REPORT,
    NEUTRALIZED,
    CONTESTED,
    UNAVAILABLE;

    /** 线格式（日志/TSV）：小写。 */
    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** 解析线格式；未知值返回 {@link #OFF}（安全默认）。 */
    public static GuardState fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            return OFF;
        }
        String normalized = raw.strip().toUpperCase(Locale.ROOT);
        for (GuardState state : values()) {
            if (state.name().equals(normalized)) {
                return state;
            }
        }
        return OFF;
    }

    /**
     * 由 {@code PolicyCatalog} 的 {@code pluginguard} 档位（{@code off|report|neutralize}）
     * 推出“意图状态”。注意 neutralize 是意图，是否真的 NEUTRALIZED 由批量结果决定。
     */
    public static GuardState fromPolicy(String pluginguard) {
        if (pluginguard == null) {
            return OFF;
        }
        return switch (pluginguard.strip().toLowerCase(Locale.ROOT)) {
            case "neutralize" -> NEUTRALIZED;
            case "report" -> REPORT;
            default -> OFF;
        };
    }

    /** 是否“已经动手改字节”。 */
    public boolean isActive() {
        return this == NEUTRALIZED;
    }

    /** 是否允许在日志里宣称处置成功。 */
    public boolean isConclusive() {
        return this == OFF || this == REPORT || this == NEUTRALIZED;
    }
}
