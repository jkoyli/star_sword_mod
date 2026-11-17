import cn.autoforged.star_sword_mod_1785589476.helper.LightningKind;
import cn.autoforged.star_sword_mod_1785589476.helper.LightningPalette;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/**
 * 离线预览：把三种触发方式的彩色闪电各画几道，输出 PNG。
 *
 * <p>不启动游戏就能判断三件事：颜色对不对、三种方式**能不能一眼区分**、
 * 亮度在夜间背景下够不够。
 *
 * <p>两处必须和实现保持一致：
 * <ul>
 *   <li>颜色：直接调用 {@link LightningPalette#styleOf(LightningKind)}——不是复制一份公式；</li>
 *   <li>透明度：原版 {@code LightningBoltRenderer} 每道闪电叠 4 层四边形，顶点 alpha 固定 0.3，
 *       半宽 0.7 / 0.5 / 0.3 / 0.1（{@code quad()} 里的 {@code f10}/{@code f11}）。</li>
 * </ul>
 *
 * <p>用法：{@code java tools/LightningPalettePreview.java}，输出
 * {@code tools/preview/lightning_palette.png}。
 */
public final class LightningPalettePreview {

    private static final Path OUT = Path.of("tools/preview/lightning_palette.png");

    private static final int STRIP_W = 26;
    private static final int STRIP_H = 128;
    private static final int GAP = 8;
    /** 每组几道闪电（同组 = 同一触发方式，色相带相同、基准色相不同）。 */
    private static final int PER_KIND = 4;
    /** 组与组之间的间距比组内大，一眼能看出"三组不同的雷"。 */
    private static final int GROUP_GAP = 28;
    private static final int ZOOM = 3;

    private static final float[] HALF_WIDTHS = {0.7F, 0.5F, 0.3F, 0.1F};
    private static final float LAYER_ALPHA = 0.3F;
    private static final int BACKGROUND = 0xFF0E1218;

    private LightningPalettePreview() {
    }

    public static void main(String[] args) throws Exception {
        LightningKind[] kinds = LightningKind.values();
        int width = GAP + kinds.length * (PER_KIND * STRIP_W + (PER_KIND - 1) * GAP + GROUP_GAP);
        int height = STRIP_H + 2 * GAP;
        int[] canvas = new int[width * height];
        java.util.Arrays.fill(canvas, BACKGROUND);

        int left = GAP;
        for (LightningKind kind : kinds) {
            LightningPalette.Style style = LightningPalette.styleOf(kind);
            for (int i = 0; i < PER_KIND; i++) {
                UUID id = new UUID(0x1785589476L, (long) kind.ordinal() * 104729L + i * 7919L);
                float baseHue = style.baseHue(LightningPalette.baseHue(id));
                drawBolt(canvas, width, left, GAP, style, baseHue, 0.0F);
                left += STRIP_W + GAP;
            }
            left += GROUP_GAP - GAP;
        }

        BufferedImage image = new BufferedImage(width * ZOOM, height * ZOOM, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < height * ZOOM; y++) {
            for (int x = 0; x < width * ZOOM; x++) {
                image.setRGB(x, y, canvas[(y / ZOOM) * width + (x / ZOOM)]);
            }
        }
        Files.createDirectories(OUT.getParent());
        ImageIO.write(image, "png", OUT.toFile());
        System.out.println("wrote " + OUT + " (" + image.getWidth() + "x" + image.getHeight() + ")");
        for (LightningKind kind : kinds) {
            LightningPalette.Style style = LightningPalette.styleOf(kind);
            System.out.println("  " + kind + ": 锚点=" + style.hueOffset + " 抖动=" + style.hueJitter
                    + " 跨度=" + style.span + " 饱和度=" + style.saturation);
        }
    }

    private static void drawBolt(int[] canvas, int canvasWidth, int left, int top,
                                 LightningPalette.Style style, float baseHue, float drift) {
        float[] rgb = new float[3];
        for (int y = 0; y < STRIP_H; y++) {
            float heightFraction = (float) y / (float) (STRIP_H - 1);
            style.rgb(style.hueAt(baseHue, heightFraction, drift), rgb);
            for (int x = 0; x < STRIP_W; x++) {
                float unit = ((float) x / (float) (STRIP_W - 1)) * 1.4F - 0.7F;
                float alpha = 0.0F;
                for (float halfWidth : HALF_WIDTHS) {
                    if (Math.abs(unit) <= halfWidth) {
                        alpha = alpha + LAYER_ALPHA * (1.0F - alpha);
                    }
                }
                int index = (top + y) * canvasWidth + left + x;
                canvas[index] = blend(canvas[index], rgb, alpha);
            }
        }
    }

    private static int blend(int dst, float[] rgb, float alpha) {
        if (alpha <= 0.0F) {
            return dst;
        }
        int dr = (dst >> 16) & 0xFF;
        int dg = (dst >> 8) & 0xFF;
        int db = dst & 0xFF;
        int r = Math.round(rgb[0] * 255.0F * alpha + dr * (1.0F - alpha));
        int g = Math.round(rgb[1] * 255.0F * alpha + dg * (1.0F - alpha));
        int b = Math.round(rgb[2] * 255.0F * alpha + db * (1.0F - alpha));
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }
}
