import cn.autoforged.star_sword_mod_1785589476.helper.LightningPalette;

import java.util.UUID;

/**
 * {@link LightningPalette} 的离线断言（不启动游戏）。
 *
 * <p>编译与运行：
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test ^
 *   src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/LightningPalette.java ^
 *   tools/LightningPaletteTest.java
 * java -cp build/tools-test LightningPaletteTest
 * </pre>
 *
 * <p>覆盖：色相范围与确定性、高度渐变的方向与跨度、SOLID/RAINBOW 的差异、
 * HSV→RGB 的主色顺序、亮度/饱和度边界、UUID 分散度。
 */
public final class LightningPaletteTest {

    private static int failures;

    public static void main(String[] args) {
        baseHueIsDeterministicAndInRange();
        differentBoltsGetDifferentHues();
        hueFollowsHeight();
        solidModeDropsTheHeightGradient();
        rgbPrimaryOrder();
        rgbRespectsSaturationAndBrightness();
        clampHandlesGarbage();
        kindsUseDistinctBands();
        driftStaysBounded();
        highlightSpread();
        report();
    }

    private static void baseHueIsDeterministicAndInRange() {
        UUID id = UUID.fromString("6f9619ff-8b86-d011-b42d-00c04fc964ff");
        float first = LightningPalette.baseHue(id);
        float second = LightningPalette.baseHue(id);
        check("同一 UUID 两次调用结果一致", first == second);
        check("空 UUID 不抛异常且落在 [0,1)", inRange(LightningPalette.baseHue(null)));
        for (int i = 0; i < 200; i++) {
            float hue = LightningPalette.baseHue(new UUID(i, (long) i * 7919L));
            if (!inRange(hue)) {
                check("第 " + i + " 个 UUID 的色相 " + hue + " 落在 [0,1)", false);
                return;
            }
        }
        check("200 个随机 UUID 的色相都在 [0,1)", true);
    }

    private static void differentBoltsGetDifferentHues() {
        float a = LightningPalette.baseHue(new UUID(1L, 2L));
        float b = LightningPalette.baseHue(new UUID(1L, 3L));
        check("只差一位的 UUID 也会得到不同色相（不会都挤在同一色区）",
                Math.abs(a - b) > 0.001F);
    }

    private static void hueFollowsHeight() {
        float base = 0.25F;
        float bottom = LightningPalette.hueAt(base, 0.0F, 0.0F);
        float top = LightningPalette.hueAt(base, 1.0F, 0.0F);
        check("底端色相 = 基准色相（无错位偏移）", near(bottom, base));
        if (LightningPalette.MODE == LightningPalette.Mode.RAINBOW) {
            // 不用 0 / 1 两个端点：span=1（默认）时顶端正好绕回底端，断言会退化成 0 == 0。
            // 取 1/4 与 1/2 高度，得到 0.25×span / 0.5×span 两个有区分度的位移。
            float quarter = wrap(LightningPalette.hueAt(base, 0.25F, 0.0F) - bottom);
            float half = wrap(LightningPalette.hueAt(base, 0.5F, 0.0F) - bottom);
            check("RAINBOW：1/4 高度处的色相位移 = 0.25×span（实测 " + quarter
                    + "，期望 " + wrap(0.25F * LightningPalette.HUE_SPAN) + "）",
                    near(quarter, wrap(0.25F * LightningPalette.HUE_SPAN)));
            check("RAINBOW：1/2 高度处的色相位移 = 0.5×span（实测 " + half
                    + "，期望 " + wrap(0.5F * LightningPalette.HUE_SPAN) + "）",
                    near(half, wrap(0.5F * LightningPalette.HUE_SPAN)));
        }
        check("高度 0..1 的色相都在 [0,1)", inRange(bottom) && inRange(top));
        check("高度参数超出范围会被钳住（2.0 等价于 1.0）",
                near(LightningPalette.hueAt(base, 2.0F, 0.0F), LightningPalette.hueAt(base, 1.0F, 0.0F)));
        check("负高度被钳到 0", near(LightningPalette.hueAt(base, -3.0F, 0.0F), LightningPalette.hueAt(base, 0.0F, 0.0F)));
        check("drift 参与色相（0.5 的偏移必须能被看出）",
                !near(LightningPalette.hueAt(base, 0.0F, 0.0F), LightningPalette.hueAt(base, 0.0F, 0.5F)));
    }

    private static void solidModeDropsTheHeightGradient() {
        float base = 0.4F;
        // 与 hueFollowsHeight 同理：0/1 两端在 span=1 时会绕回，改用 1/2 高度。
        float half = wrap(LightningPalette.hueAt(base, 0.5F, 0.0F) - LightningPalette.hueAt(base, 0.0F, 0.0F));
        if (LightningPalette.MODE == LightningPalette.Mode.SOLID) {
            check("SOLID：整道闪电同色（高度不改变色相）", near(half, 0.0F));
        } else {
            check("RAINBOW：高度确实改变色相（1/2 高度位移 " + half + "）", !near(half, 0.0F));
        }
    }

    private static void rgbPrimaryOrder() {
        float v = LightningPalette.BRIGHTNESS;
        float[] out = new float[3];
        LightningPalette.rgb(0.0F, out);
        check("hue=0 → 红色通道最大", out[0] >= out[1] && out[0] >= out[2]);
        check("hue=0 的红色通道等于亮度", near(out[0], v));
        LightningPalette.rgb(1.0F / 3.0F, out);
        check("hue=1/3 → 绿色通道最大", out[1] >= out[0] && out[1] >= out[2]);
        LightningPalette.rgb(2.0F / 3.0F, out);
        check("hue=2/3 → 蓝色通道最大", out[2] >= out[0] && out[2] >= out[1]);
    }

    private static void rgbRespectsSaturationAndBrightness() {
        float[] out = new float[3];
        LightningPalette.rgb(0.37F, out);
        boolean allInRange = true;
        for (float channel : out) {
            allInRange &= channel >= 0.0F && channel <= 1.0F;
            allInRange &= channel <= LightningPalette.BRIGHTNESS + 1e-6F;
        }
        check("RGB 三个通道都在 [0,1] 且不超过亮度", allInRange);
        if (LightningPalette.SATURATION < 1e-6F) {
            check("饱和度 0 时三通道相等（灰白）", near(out[0], out[1]) && near(out[1], out[2]));
        } else {
            check("饱和度 > 0 时三通道不相等（确实是彩色）",
                    !(near(out[0], out[1]) && near(out[1], out[2])));
        }
        int packed = LightningPalette.rgbPacked(0.37F);
        check("rgbPacked 与 rgb 一致",
                ((packed >> 16) & 0xFF) == Math.round(out[0] * 255.0F)
                        && ((packed >> 8) & 0xFF) == Math.round(out[1] * 255.0F)
                        && (packed & 0xFF) == Math.round(out[2] * 255.0F));
    }

    /**
     * 三种触发方式必须真的"看起来不一样"：同一 UUID、同一高度下，三个色带的色相要拉开，
     * 且跨度/饱和度按设计区分（窄带 = 一种颜色，全环 = 彩虹）。
     */
    private static void kindsUseDistinctBands() {
        float base = 0.2F;
        float height = 0.5F;
        var rayStyle = LightningPalette.styleOf(cn.autoforged.star_sword_mod_1785589476.helper.LightningKind.RAY);
        var projectileStyle = LightningPalette.styleOf(cn.autoforged.star_sword_mod_1785589476.helper.LightningKind.PROJECTILE);
        var areaStyle = LightningPalette.styleOf(cn.autoforged.star_sword_mod_1785589476.helper.LightningKind.AREA);
        float ray = rayStyle.hueAt(rayStyle.baseHue(base), height, 0.0F);
        float projectile = projectileStyle.hueAt(projectileStyle.baseHue(base), height, 0.0F);
        float area = areaStyle.hueAt(areaStyle.baseHue(base), height, 0.0F);
        check("RAY / PROJECTILE / AREA 三者色相互不相同（" + ray + " / " + projectile + " / " + area + "）",
                distance(ray, projectile) > 0.05F
                        && distance(ray, area) > 0.05F
                        && distance(projectile, area) > 0.05F);

        check("RAY 是窄色带（跨度小于全环）", rayStyle.span < areaStyle.span);
        check("AREA 铺满整圈（跨度 = 全局 span）", near(areaStyle.span, LightningPalette.HUE_SPAN));
        check("AREA 的饱和度系数更低（更柔和的彩虹）", areaStyle.saturation <= rayStyle.saturation);
        check("未知类型回退默认风格（不抛异常）",
                LightningPalette.styleOf(null) != null);
    }

    private static float distance(float a, float b) {
        float d = Math.abs(a - b);
        return Math.min(d, 1.0F - d);
    }

    private static void clampHandlesGarbage() {
        check("clamp01(NaN) = 0", LightningPalette.clamp01(Float.NaN) == 0.0F);
        check("clamp01(-1) = 0", LightningPalette.clamp01(-1.0F) == 0.0F);
        check("clamp01(5) = 1", LightningPalette.clamp01(5.0F) == 1.0F);
        check("clamp01(0.25) = 0.25", near(LightningPalette.clamp01(0.25F), 0.25F));
    }

    /**
     * UUID → 色相必须散得开：否则 121 道范围落雷会看起来像是同一种颜色。
     * 把 [0,1) 切成 10 段，2000 个顺序 UUID 至少要命中 9 段。
     */
    /**
     * drift 必须始终落在 [0,1)：长期存档的 gameTime 能到百万级，若直接相乘，
     * float 有效位不够，高度渐变会出现可数的台阶。
     */
    private static void driftStaysBounded() {
        check("drift(0) = 0", LightningPalette.drift(0.0F) == 0.0F);
        boolean bounded = true;
        for (float tick : new float[]{1.0F, 12345.0F, 1_000_000.0F, 50_000_000.0F}) {
            float drift = LightningPalette.drift(tick);
            bounded &= drift >= 0.0F && drift < 1.0F;
        }
        check("drift 在任意大的 gameTime 下都落在 [0,1)（不丢梯度精度）", bounded);
    }

    private static void highlightSpread() {
        int[] buckets = new int[10];
        for (int i = 0; i < 2000; i++) {
            float hue = LightningPalette.baseHue(new UUID(0x1785589476L, i));
            int bucket = Math.min(9, (int) (hue * 10.0F));
            buckets[bucket]++;
        }
        int hit = 0;
        for (int count : buckets) {
            if (count > 0) {
                hit++;
            }
        }
        check("2000 个顺序 UUID 至少覆盖 9/10 个色相区段（实测 " + hit + "/10）", hit >= 9);
    }

    private static boolean inRange(float hue) {
        return hue >= 0.0F && hue < 1.0F;
    }

    private static boolean near(float a, float b) {
        return Math.abs(a - b) < 1e-4F;
    }

    private static float wrap(float value) {
        return value - (float) Math.floor(value);
    }

    private static void check(String what, boolean ok) {
        if (ok) {
            System.out.println("  ok   " + what);
        } else {
            failures++;
            System.out.println("  FAIL " + what);
        }
    }

    private static void report() {
        if (failures == 0) {
            System.out.println("LightningPaletteTest: ALL PASS");
            return;
        }
        System.out.println("LightningPaletteTest: " + failures + " FAILED");
        System.exit(1);
    }
}
