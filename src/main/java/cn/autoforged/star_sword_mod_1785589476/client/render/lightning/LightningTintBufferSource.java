package cn.autoforged.star_sword_mod_1785589476.client.render.lightning;

import cn.autoforged.star_sword_mod_1785589476.helper.LightningPalette;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.joml.Matrix4f;

/**
 * 鎶婂師鐗堥棯鐢电殑椤剁偣鑹叉崲鎴愬僵鑹诧紝鍏朵綑涓€寰嬪師鏍疯浆鍙戙€? *
 * <p><b>涓轰粈涔堝寘涓€灞傝€屼笉鏄鍒?{@code LightningBoltRenderer}</b>锛氶棯鐢电殑鍑犱綍鏄竴娈? * 甯﹂殢鏈哄亸绉荤殑閿娇鍥涜竟褰紝鍘熺増 {@code render()} 閲屾湁 4 灞備寒搴?脳 3 娈靛垎鍙夈€? * 鍗佸嚑涓瓟鏁般€傚鍒讳竴浠藉氨绛変簬鎶婅繖娈靛嚑浣曟妱杩涙湰妯＄粍锛屼互鍚庡師鐗堜竴鏀癸紙鎴栧厜褰辨敼锛? * 褰㈢姸灏变細璧版牱銆傝繖閲屽彧鏇挎崲 {@code RenderType.lightning()} 鐨勯《鐐硅壊鍐欏叆锛? * 椤剁偣浣嶇疆銆佸眰鏁般€佸垎鍙夈€佸搴﹀叏閮ㄨ繕鏄師鐗堢畻鐨勶細**褰㈢姸鐢卞師鐗堣礋璐ｏ紝棰滆壊鐢辨垜浠礋璐?*銆? *
 * <p><b>涓轰粈涔堝彧鎷?{@code color()}</b>锛歿@code rendertype_lightning} 鐨勯《鐐规牸寮忔槸
 * {@code POSITION_COLOR}锛岀墖鍏冪潃鑹插櫒鐩存帴杈撳嚭椤剁偣鑹诧紙娌℃湁璐村浘锛夈€傛墍浠ユ敼 {@code color} 鏄? * 鍞竴闇€瑕佺殑鍔ㄤ綔锛屾敼鍒殑锛坲v / 娉曠嚎 / 鍏夌収锛夊弽鑰屼細閿欌€斺€旇繖濂楁牸寮忔牴鏈笉甯﹂偅浜涘睘鎬с€? *
 * <p>鍖呰鏄?*鎸?RenderType 绮剧‘鍖归厤**鐨勶細鍙湁 {@code RenderType.lightning()} 璧板僵鑹诧紝
 * 鍚屼竴涓?{@code MultiBufferSource} 涓婂叾瀹冪被鍨嬬殑缂撳啿鍘熸牱杩斿洖锛? * 涓嶄細褰卞搷鍚屼竴娆℃覆鏌撻噷鍒殑涓滆タ銆? */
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

    /** 閫愰《鐐规崲鑹诧細淇濈暀鍘熺増 alpha锛?.3锛夛紝鍙妸 RGB 鎹㈡垚璋冭壊鏉跨畻鍑烘潵鐨勫€笺€?*/
    private static final class TintedVertexConsumer implements VertexConsumer {

        private final VertexConsumer delegate;
        private final float baseHue;
        private final float drift;
        private final LightningPalette.Style style;
        /** 澶嶇敤鐨?RGB 鏆傚瓨锛岄伩鍏嶆瘡涓《鐐瑰垎閰嶄竴涓皬鏁扮粍銆?*/
        private final float[] rgb = new float[3];
        /** 褰撳墠椤剁偣鐨勯珮搴︼紙鍘熺増鍐欒繘鏉ョ殑 y 鏄?{@code index * 16}锛岃 {@link LightningPalette})銆?*/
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
            // 蹇呴』璁?*鍙樻崲鍓?*鐨?y锛歮atrix 閲屽甫鐫€瀹炰綋浣嶇Щ锛屽彉鎹㈠悗鐨?y 鏄笘鐣岄珮搴︼紝
            // 鍐嶉櫎浠?BOLT_HEIGHT 灏卞畬鍏ㄤ笉鏄?闂數鑷韩鐨勯珮搴?浜嗐€?            this.vertexY = y;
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
