package actrt;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import org.lwjgl.opengl.GL11;

/** 在 Minecraft 的 GUI 阶段以全屏 alpha 混合四边形绘制特效纹理。 */
public final class EffectComposite {
    private static int texture = 0;
    private static int texW, texH;
    private static boolean warned = false;

    private EffectComposite() {}

    public static void upload(int w, int h, byte[] rgba) {
        if (texture == 0) texture = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, 33071);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, 33071);
        if (w != texW || h != texH) {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(rgba));
            texW = w; texH = h;
        } else {
            GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, w, h,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(rgba));
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
    }

    public static void draw() {
        if (texture == 0) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null || mc.player == null) return;
        // 所有状态都通过 GlStateManager 设置并恢复：把裸 GL 调用与
        // GlStateManager 混用会让它的状态缓存不一致，进而破坏后面的绘制。
        boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean prevDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        int prevSrcRgb = GL11.glGetInteger(org.lwjgl.opengl.GL14.GL_BLEND_SRC_RGB);
        int prevDstRgb = GL11.glGetInteger(org.lwjgl.opengl.GL14.GL_BLEND_DST_RGB);
        int prevSrcA = GL11.glGetInteger(org.lwjgl.opengl.GL14.GL_BLEND_SRC_ALPHA);
        int prevDstA = GL11.glGetInteger(org.lwjgl.opengl.GL14.GL_BLEND_DST_ALPHA);
        try {
            ScaledResolution sr = new ScaledResolution(mc);
            double w = sr.getScaledWidth_double();
            double h = sr.getScaledHeight_double();
            GlStateManager.disableDepth();
            GlStateManager.depthMask(false);
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, 1, 0);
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
            if (!warned) { warned = true; System.out.println("[actfx] composite failed: " + t); }
        }
    }
}
