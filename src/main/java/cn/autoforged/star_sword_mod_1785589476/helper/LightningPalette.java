package cn.autoforged.star_sword_mod_1785589476.helper;

import java.util.Locale;
import java.util.UUID;

/**
 * 闪电配色：把「哪一道闪电」和「闪电上的哪一段高度」映射成 RGB。
 *
 * <p><b>为什么不需要写着色器</b>：1.20.1 的 {@code rendertype_lightning} 片元着色器只有
 * {@code vertexColor * ColorModulator * fog}，<b>没有任何贴图采样</b>
 * （见 client-extra 里的 {@code assets/minecraft/shaders/core/rendertype_lightning.fsh}）。
 * 原版 {@code LightningBoltRenderer} 逐顶点写的颜色是固定的灰白
 * {@code (0.45, 0.45, 0.5, 0.3)}。所以"把闪电画成彩色"等价于"把顶点色换掉"：
 * 不需要新的 {@code RenderType}、不需要 uniform、不需要资源包，也不会和光影的
 * 闪电管线抢渲染状态——顶点色是原版管线本来就吃的东西。
 *
 * <p><b>为什么放在 {@code helper/}</b>：本类只依赖 {@code java.*}，且**两端都会用到**——
 * 客户端渲染要色相，离线测试与预览工具也要同一份公式。放在 {@code client} 包里会让
 * 服务端侧（以及 {@code tools/}）编译时依赖一层客户端命名空间，没必要。
 * 断言见 {@code tools/LightningPaletteTest.java}，预览图由
 * {@code tools/LightningPalettePreview.java} 生成。
 *
 * <p><b>坐标约定</b>：原版 {@code quad()} 里的顶点 y 是 {@code index * 16}，
 * {@code index} 取 0..8，也就是**闪电自身高度方向固定映射到 0..128**（世界位置由
 * {@code PoseStack} 平移负责）。配色因此按 {@code y / 128} 取，跟闪电实际有多高、
 * 玩家站多远都无关，任何一道闪电的顶端都是同一种颜色关系。
 */
public final class LightningPalette {

    /** 总开关：{@code -Dstar_sword.fx.lightning=false} 退回原版灰白闪电。 */
    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("star_sword.fx.lightning", "true"));

    /** 闪电自身高度对应的顶点 y 上界（{@code index * 16}，index 最大 8）。 */
    public static final float BOLT_HEIGHT = 128.0F;

    /**
     * 着色模式。
     *
     * <p>{@code RAINBOW}（默认）：沿闪电高度铺开一段色相，同一道闪电从底到顶是渐变色，
     * 不同闪电的起始色相又不同——这是"彩色闪电"最直观的读法；
     * {@code SOLID}：整道闪电一个颜色，只按闪电编号变化。
     */
    public enum Mode {
        RAINBOW,
        SOLID
    }

    public static final Mode MODE = parseMode(System.getProperty("star_sword.fx.lightning.mode", "rainbow"));

    /** 沿高度铺开的色相跨度；1.0 = 整道闪电跨完整个色环。 */
    public static final float HUE_SPAN = floatProp("star_sword.fx.lightning.span", 1.0F, 0.0F, 4.0F);

    /** 饱和度：1.0 是纯色，0.0 会退回灰白（调试用）。 */
    public static final float SATURATION = floatProp("star_sword.fx.lightning.saturation", 0.85F, 0.0F, 1.0F);

    /** 亮度：原版顶点色最大分量是 0.5，这里给 0.9 让彩色更亮一档，但仍留有余量不糊成白。 */
    public static final float BRIGHTNESS = floatProp("star_sword.fx.lightning.brightness", 0.9F, 0.0F, 1.0F);

    /** 色相随游戏时间缓慢流动的速率（色相 / tick）；0 = 完全静止。 */
    public static final float SPEED = floatProp("star_sword.fx.lightning.speed", 0.02F, 0.0F, 0.5F);

    private LightningPalette() {
    }

    /**
     * 一道闪电的基准色相，由它的 UUID 决定。
     *
     * <p>用 UUID 而不是坐标：同一位置的多次落雷（本模组 128 格范围落雷会重复命中同一批点）
     * 才能出现不同颜色；而同一道闪电在整个渲染期间 UUID 不变，颜色不会闪来闪去。
     *
     * <p><b>两端都能算</b>：UUID 由 {@code ClientboundAddEntityPacket} 同步，服务端发标记时
     * 不需要额外带色相，客户端自己按同一个 UUID 算出同一个值。
     */
    public static float baseHue(UUID id) {
        long mixed = id == null
                ? 0L
                : mix64(id.getMostSignificantBits() ^ Long.rotateLeft(id.getLeastSignificantBits(), 31));
        // 取 24 位：float 尾数足够，且落在 [0,1) 不会因舍入变成 1.0
        return (float) ((mixed & 0xFFFFFFL) / 16777216.0D);
    }

    /**
     * 某个高度上的色相（默认风格：全色环）。
     *
     * @param baseHue        闪电基准色相（{@link #baseHue(UUID)}）
     * @param heightFraction 顶点高度 / {@link #BOLT_HEIGHT}，会被钳到 0..1
     * @param drift          随游戏时间累积的色相偏移（{@link #drift(float)}）
     */
    public static float hueAt(float baseHue, float heightFraction, float drift) {
        return DEFAULT.hueAt(baseHue, heightFraction, drift);
    }

    /**
     * 一种闪电类型的配色（色相带 / 跨度 / 饱和度）。
     *
     * <p>"不同类型的闪电要能区分"落地成三件可量化的事：色相**起点**不同（{@code hueOffset}）、
     * 高度**跨度**不同（{@code span}）、**饱和度**不同。全部仍受全局开关约束
     * （{@code -Dstar_sword.fx.lightning.span / .saturation}），所以关掉整条链路或做整体调节时
     * 三种闪电一起变，不会出现"调了全局但某一类不跟随"。
     */
    public static final class Style {

        public final float hueOffset;
        public final float hueJitter;
        public final float span;
        public final float saturation;

        Style(float hueOffset, float hueJitter, float span, float saturation) {
            this.hueOffset = hueOffset;
            this.hueJitter = hueJitter;
            this.span = span;
            this.saturation = saturation;
        }

        /**
         * 把 UUID 的 [0,1) 色相映射进本类闪电的色带。
         *
         * <p>两步缺一不可：先按 {@code hueJitter} 压缩抖动，再平移 {@code hueOffset}。
         * 只做其中一步的话，两个色带仍会随机落到色环任意位置，看起来就"分不出是哪一家的雷"。
         */
        public float baseHue(float uuidHue) {
            return frac(uuidHue * hueJitter + hueOffset);
        }

        public float hueAt(float baseHue, float heightFraction, float drift) {
            return frac(baseHue + span * clamp01(heightFraction) + drift);
        }

        public void rgb(float hue, float[] out) {
            LightningPalette.rgb(hue, out, saturation);
        }
    }

    /** 默认风格（无类型信息时的回退：整圈彩虹）。{@code MODE=SOLID} 时跨度为 0。 */
    private static final Style DEFAULT =
            new Style(0.0F, 1.0F, MODE == Mode.SOLID ? 0.0F : HUE_SPAN, SATURATION);

    private static final java.util.Map<LightningKind, Style> STYLES = new java.util.EnumMap<>(LightningKind.class);

    static {
        for (LightningKind kind : LightningKind.values()) {
            float span = MODE == Mode.SOLID ? 0.0F : HUE_SPAN * kind.spanFactor;
            STYLES.put(kind, new Style(kind.hueOffset, kind.hueJitter, span,
                    Math.max(0.0F, Math.min(1.0F, SATURATION * kind.saturationFactor))));
        }
    }

    /** 取某类闪电的配色；{@code null} 时回退默认风格（未知类型不猜色，直接用通用彩虹）。 */
    public static Style styleOf(LightningKind kind) {
        Style style = kind == null ? null : STYLES.get(kind);
        return style == null ? DEFAULT : style;
    }

    /**
     * 时间驱动的色相偏移：闪电只活几 tick，这里是长周期的慢流，让相邻几次落雷的渐变不完全一样。
     *
     * <p>先取模再返回：{@code gameTime} 在长期存档里能到百万级，直接乘会让 float 的有效位
     * 从 0.0001 掉到 0.002（渐变出现可数的台阶）。色相本来就只看小数部分，取模不改变结果。
     */
    public static float drift(float gameTime) {
        float drift = (gameTime * SPEED) % 1.0F;
        return drift < 0.0F ? drift + 1.0F : drift;
    }

    /**
     * 色相 → RGB，写进 {@code out[0..2]}（0..1）。
     *
     * <p>刻意不返回数组：一道闪电有上百个顶点，每次分配一个小数组纯属给 GC 添活。
     */
    public static void rgb(float hue, float[] out) {
        rgb(hue, out, SATURATION);
    }

    /** 同上，饱和度由调用方给（不同类型闪电的饱和带不同）。 */
    public static void rgb(float hue, float[] out, float saturation) {
        float h = hue - (float) Math.floor(hue);
        float s = clamp01(saturation);
        float v = BRIGHTNESS;
        float scaled = h * 6.0F;
        int sector = (int) scaled;
        float f = scaled - sector;
        float p = v * (1.0F - s);
        float q = v * (1.0F - s * f);
        float t = v * (1.0F - s * (1.0F - f));
        switch (sector % 6) {
            case 0 -> {
                out[0] = v;
                out[1] = t;
                out[2] = p;
            }
            case 1 -> {
                out[0] = q;
                out[1] = v;
                out[2] = p;
            }
            case 2 -> {
                out[0] = p;
                out[1] = v;
                out[2] = t;
            }
            case 3 -> {
                out[0] = p;
                out[1] = q;
                out[2] = v;
            }
            case 4 -> {
                out[0] = t;
                out[1] = p;
                out[2] = v;
            }
            default -> {
                out[0] = v;
                out[1] = p;
                out[2] = q;
            }
        }
        out[0] = clamp01(out[0]);
        out[1] = clamp01(out[1]);
        out[2] = clamp01(out[2]);
    }

    /** 打包成 {@code 0xRRGGBB}，给需要 int 颜色的一侧（预览图、日志）用。 */
    public static int rgbPacked(float hue) {
        float[] out = new float[3];
        rgb(hue, out);
        int r = Math.round(out[0] * 255.0F);
        int g = Math.round(out[1] * 255.0F);
        int b = Math.round(out[2] * 255.0F);
        return (r << 16) | (g << 8) | b;
    }

    /** 取小数部分并保证落在 [0,1)（负数、正好 1.0 都归一到 0）。 */
    public static float frac(float value) {
        float hue = value - (float) Math.floor(value);
        return hue >= 1.0F ? 0.0F : hue;
    }

    public static float clamp01(float value) {
        if (!(value > 0.0F)) {
            return 0.0F;
        }
        return value > 1.0F ? 1.0F : value;
    }

    /** splitmix64 的收官混合：低位也要参与，否则 UUID 相邻值会得到相邻色相。 */
    private static long mix64(long value) {
        long z = value + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static Mode parseMode(String raw) {
        if (raw == null) {
            return Mode.RAINBOW;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return "solid".equals(value) || "fixed".equals(value) ? Mode.SOLID : Mode.RAINBOW;
    }

    private static float floatProp(String key, float fallback, float min, float max) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            float value = Float.parseFloat(raw.trim());
            if (Float.isNaN(value)) {
                return fallback;
            }
            return Math.max(min, Math.min(max, value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
