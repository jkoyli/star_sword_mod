package cn.autoforged.star_sword_mod_1785589476.helper;

/**
 * 闪电的"触发方式"。同一个按键对应一套攻击逻辑，也对应一个色系：
 *
 * <table border="1">
 *   <caption>三种触发</caption>
 *   <tr><th>类型</th><th>触发</th><th>攻击逻辑</th><th>色相带</th></tr>
 *   <tr><td>{@link #RAY}</td><td>左键命中实体（近战或 80 格射线）</td><td>单体攻击</td>
 *       <td>青 → 蓝</td></tr>
 *   <tr><td>{@link #PROJECTILE}</td><td>右键投掷的投射物命中 / 被改变</td><td>落点溅射</td>
 *       <td>品红 → 红</td></tr>
 *   <tr><td>{@link #AREA}</td><td>Shift + 右键扫描</td><td>逐实体清场</td>
 *       <td>全色环</td></tr>
 * </table>
 *
 * <p><b>为什么要这个枚举</b>：闪电在客户端只是一次顶点着色，客户端并不知道这道雷是谁放的；
 * 服务端必须把"类型"随实体 id 一起发过去（{@code LightningTintPacket}），
 * 客户端才能按类型配色。服务端这边，类型同时决定落雷后执行哪套攻击逻辑——
 * <b>一份类型同时管"看起来是哪一家的"和"打起来是哪一家的"</b>，两处不会漂移。
 *
 * <p><b>色带三要素</b>（缺一不可，否则两类闪电会撞色）：
 * <ul>
 *   <li>{@code hueOffset}：整类闪电的锚点色相；</li>
 *   <li>{@code hueJitter}：单道闪电在锚点附近能偏多少（0 = 一类完全同色，1 = 全色环随机）；</li>
 *   <li>{@code spanFactor}：一道闪电从底到顶的色相跨度。</li>
 * </ul>
 * 只有锚点 + 抖动都收紧，才能做到"青蓝的雷"和"品红的雷"一眼区分；
 * 只收紧跨度的话，两个色带仍会随机落在色环任意位置。
 *
 * <p>纯 JDK 实现（常量 + 查表），可离线断言，也不受物理端限制。
 */
public enum LightningKind {

    /** 左键：命中实体处降雷，单体攻击。色带 = 青 → 蓝（锚点 0.50，抖动 ±0.10）。 */
    RAY(0, 0.50F, 0.10F, 0.14F, 1.00F),

    /** 右键投射物：命中/被改变处降雷，落点溅射。色带 = 品红 → 红（锚点 0.92，抖动 ±0.10）。 */
    PROJECTILE(1, 0.92F, 0.10F, 0.14F, 1.00F),

    /** Shift + 右键：半径内逐实体降雷，逐实体清场。色带 = 全色环（锚点 0，抖动 1.0）。 */
    AREA(2, 0.00F, 1.00F, 1.00F, 0.85F);

    /** 网络编码用的稳定序号（<b>不要复用</b>：老客户端会按老序号解码）。 */
    public final int id;

    /** 整类闪电的锚点色相。 */
    public final float hueOffset;

    /** 单道闪电在锚点附近的色相抖动幅度（1.0 = 全色环）。 */
    public final float hueJitter;

    /** 高度渐变跨度系数（相对全局 {@code span}）：窄带更像"一种颜色"，1.0 才是整圈彩虹。 */
    public final float spanFactor;

    /** 饱和度系数（相对全局 {@code saturation}）。 */
    public final float saturationFactor;

    LightningKind(int id, float hueOffset, float hueJitter, float spanFactor, float saturationFactor) {
        this.id = id;
        this.hueOffset = hueOffset;
        this.hueJitter = hueJitter;
        this.spanFactor = spanFactor;
        this.saturationFactor = saturationFactor;
    }

    /** 按网络序号还原；未知序号返回 {@code null}（调用方按"不上色"处理，不猜）。 */
    public static LightningKind byId(int id) {
        for (LightningKind kind : values()) {
            if (kind.id == id) {
                return kind;
            }
        }
        return null;
    }
}
