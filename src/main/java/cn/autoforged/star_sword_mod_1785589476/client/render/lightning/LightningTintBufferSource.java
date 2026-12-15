package cn.autoforged.star_sword_mod_1785589476.client.render.lightning;

import cn.autoforged.star_sword_mod_1785589476.helper.LightningPalette;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.joml.Matrix4f;

/**
 * 把原版闪电的顶点色换成彩色，其余一律原样转发。
 *
 * <p><b>为什么包一层而不是复刻 {@code LightningBoltRenderer}</b>：闪电的几何是一段
 * 带随机偏移的锯齿四边形，原版 {@code render()} 里有 4 层亮度×3 段分叉、
 * 十几个魔数。复刻一份就等于把这段几何抄进本模组，以后原版一改（或光影改）
 * 形状就会走样。这里只替换 {@code RenderType.lightning()} 的顶点色写入，
 * 顶点位置、层数、分叉、宽度全部还是原版算的：**形状由原版负责，颜色由我们负责**。
 *
 * <p><b>为什么只改 {@code color()}</b>：{@code rendertype_lightning} 的顶点格式是
 * {@code POSITION_COLOR}，片元着色器直接输出顶点色（没有贴图）。所以改 {@code color} 是
 * 唯一需要的动作，改别的（uv / 法线 / 光照）反而会错——这套格式根本不带那些属性。
 *
 * <p>包装是**按 RenderType 精确匹配**的：只有 {@code RenderType.lightning()} 走彩色，
 * 同一个 {@code MultiBufferSource} 上其它类型的缓冲原样返回，
 * 不会影响同一次渲染里别的东西。
 */
public final class LightningTintBufferSource implements MultiBufferSource {

    private final MultiBufferSource delegate;
    private final float baseHue;
    private final float drift;
    private final LightningPalette.Style style;

    public LightningTintBufferSource(MultiBufferSource delegate, float baseHue, float drift,
                                     LightningPalette.Style style) {
        this.delegate = delegate;
        this.baseHue = baseHue;
        this.drift = drift;
        this.style = style;
    }

    @Override
    public VertexConsumer getBuffer(RenderType type) {
        VertexConsumer consumer = delegate.getBuffer(type);
        if (consumer == null || type != RenderType.lightning()) {
            return consumer;
        }
        return new TintedVertexConsumer(consumer, baseHue, drift, style);
    }

    /** 逐顶点换色：保留原版 alpha（0.3），只把 RGB 换成调色板算出来的值。*/
    private static final class TintedVertexConsumer implements VertexConsumer {

        private final VertexConsumer delegate;
        private final float baseHue;
        private final float drift;
        private final LightningPalette.Style style;
        /** 复用的 RGB 暂存，避免每个顶点分配一个小数组。*/
        private final float[] rgb = new float[3];
        /** 当前顶点的高度（原版写进来的 y 是 {@code index * 16}，见 {@link LightningPalette})。*/
        private float vertexY;

        private TintedVertexConsumer(VertexConsumer delegate, float baseHue, float drift,
                                     LightningPalette.Style style) {
            this.delegate = delegate;
            this.baseHue = baseHue;
            this.drift = drift;
            this.style = style;
        }

        @Override
        public VertexConsumer vertex(double x, double y, double z) {
            this.vertexY = (float) y;
            delegate.vertex(x, y, z);
            return this;
        }

        @Override
        public VertexConsumer vertex(Matrix4f matrix, float x, float y, float z) {
            // 必须记**变换前**的 y：matrix 里带着实体位移，变换后的 y 是世界高度，
            // 再除以 BOLT_HEIGHT 就完全不是闪电自身的高度了。
            this.vertexY = y;
            delegate.vertex(matrix, x, y, z);
            return this;
        }

        @Override
        public VertexConsumer color(int red, int green, int blue, int alpha) {
            style.rgb(hue(), rgb);
            delegate.color(toByte(rgb[0]), toByte(rgb[1]), toByte(rgb[2]), alpha);
            return this;
        }

        @Override
        public VertexConsumer color(float red, float green, float blue, float alpha) {
            style.rgb(hue(), rgb);
            delegate.color(rgb[0], rgb[1], rgb[2], alpha);
            return this;
        }

        private float hue() {
            return style.hueAt(baseHue, vertexY / LightningPalette.BOLT_HEIGHT, drift);
        }

        private static int toByte(float channel) {
            int value = Math.round(LightningPalette.clamp01(channel) * 255.0F);
            return value;
        }

        @Override
        public VertexConsumer uv(float u, float v) {
            delegate.uv(u, v);
            return this;
        }

        @Override
        public VertexConsumer overlayCoords(int u, int v) {
            delegate.overlayCoords(u, v);
            return this;
        }

        @Override
        public VertexConsumer uv2(int u, int v) {
            delegate.uv2(u, v);
            return this;
        }

        @Override
        public VertexConsumer normal(float x, float y, float z) {
            delegate.normal(x, y, z);
            return this;
        }

        @Override
        public void endVertex() {
            delegate.endVertex();
        }

        @Override
        public void defaultColor(int red, int green, int blue, int alpha) {
            delegate.defaultColor(red, green, blue, alpha);
        }

        @Override
        public void unsetDefaultColor() {
            delegate.unsetDefaultColor();
        }
    }
}
