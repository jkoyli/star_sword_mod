package cn.autoforged.star_sword_mod_1785589476.admission;

/**
 * <b>P3 准入制四态</b>：{@code off / scan / enforced / contested}。
 *
 * <ul>
 *   <li>{@link #OFF}：{@code pluginguard.tier<3} 或 {@code learn=off}，不做任何新动作；</li>
 *   <li>{@link #SCAN}：已激活但首轮扫描还没落定，只建立名单；</li>
 *   <li>{@link #ENFORCED}：已按向量执行过处置；</li>
 *   <li>{@link #CONTESTED}：运行期出现向量失败/同 tick 校验不成立/被外部改写，需要人工看日志。</li>
 * </ul>
 *
 * <p>纯 JDK；状态只由 {@link AdmissionPolicy#state(boolean, boolean)} 计算，不自己读配置。
 */
public enum AdmissionState {

    OFF("off", "关闭：tier<3 或 learn=off，不做新动作"),
    SCAN("scan", "扫描：已激活，首轮名单尚未落定"),
    ENFORCED("enforced", "已执行：按向量表处置过未授权 jar"),
    CONTESTED("contested", "争议：向量失败或同 tick 校验不成立");

    private final String token;
    private final String description;

    AdmissionState(String token, String description) {
        this.token = token;
        this.description = description;
    }

    /** 状态行/日志里的稳定小写 token。 */
    public String token() {
        return token;
    }

    public String description() {
        return description;
    }

    /**
     * 由策略与运行期事实计算状态。
     *
     * <p>{@code contested} 优先于 {@code enforced}：出现争议时不能继续显示“一切正常”。
     */
    public static AdmissionState compute(boolean active, boolean contested, boolean scanned) {
        if (!active) {
            return OFF;
        }
        if (contested) {
            return CONTESTED;
        }
        return scanned ? ENFORCED : SCAN;
    }

    @Override
    public String toString() {
        return token;
    }
}
