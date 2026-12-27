package actrt;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;

/**
 * 把阴影遮罩（RGBA8，RGB 是阴影系数；1.0 = 不变，0.55 = 压暗）以乘法混合叠到世界画面。
 * 只有被真正遮挡的像素变暗，其余像素保持原样；绘制在 HUD 之前，不压暗界面。
 */
public final class ShadowComposite {
    private static int texture;
    private static int texW, texH;
    private static boolean warned;

    private ShadowComposite() {}

    public static void upload(int w, int h, byte[] rgba) {
        if (texture == 0) texture = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, 33071);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, 33071);
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(rgba);
        if (w != texW || h != texH) {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, bb);
            texW = w; texH = h;
        } else {
            GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, w, h,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, bb);
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
    }

    public static void draw() {
        if (texture == 0) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null || mc.player == null) return;
        boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean prevDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        int prevSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
        int prevDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
        int prevSrcA = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
        int prevDstA = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
        try {
            ScaledResolution sr = new ScaledResolution(mc);
            double w = sr.getScaledWidth_double();
            double h = sr.getScaledHeight_double();
            GlStateManager.disableDepth();
            GlStateManager.depthMask(false);
            GlStateManager.enableBlend();
            // RGB: dst * src（src = 阴影系数；加色混合的乘法等价式 ZERO/SRC_COLOR）
            // A: dst * 1
            GlStateManager.tryBlendFuncSeparate(GL11.GL_ZERO, GL11.GL_SRC_COLOR, GL11.GL_ZERO, GL11.GL_ONE);
            GlStateManager.color(1f, 1f, 1f, 1f);
            GlStateManager.bindTexture(texture);
            Tessellator tess = Tessellator.getInstance();
            BufferBuilder bb = tess.getBuffer();
            bb.begin(7, DefaultVertexFormats.POSITION_TEX);
            bb.pos(0, h, 0).tex(0, 0).endVertex();
            bb.pos(w, h, 0).tex(1, 0).endVertex();
            bb.pos(w, 0, 0).tex(1, 1).endVertex();
            bb.pos(0, 0, 0).tex(0, 1).endVertex();
            tess.draw();
            GlStateManager.tryBlendFuncSeparate(prevSrcRgb, prevDstRgb, prevSrcA, prevDstA);
            if (prevBlend) GlStateManager.enableBlend(); else GlStateManager.disableBlend();
            if (prevDepth) GlStateManager.enableDepth(); else GlStateManager.disableDepth();
            GlStateManager.depthMask(prevDepthMask);
        } catch (Throwable t) {
            if (!warned) { warned = true; FrameworkMod.LOG.warn("shadow composite failed", t); }
        }
    }
}
