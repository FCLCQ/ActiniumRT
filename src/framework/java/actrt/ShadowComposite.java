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
    private static boolean loggedState;

    private ShadowComposite() {}

    public static void upload(int w, int h, byte[] rgba) {
        if (texture == 0) texture = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, 33071);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, 33071);
        // 调用方可能改过像素解包状态（Angelica/Iris 上传纹理时会用），显式恢复默认再上传。
        int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
        int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
        int prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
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
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
    }

    public static void draw() {
        if (texture == 0) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null || mc.player == null) return;
        boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean prevDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        java.nio.IntBuffer scissorBox = org.lwjgl.BufferUtils.createIntBuffer(4);
        GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, scissorBox);
        java.nio.IntBuffer viewport = org.lwjgl.BufferUtils.createIntBuffer(4);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        int prevSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
        int prevDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
        int prevSrcA = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
        int prevDstA = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
        try {
            ScaledResolution sr = new ScaledResolution(mc);
            double w = sr.getScaledWidth_double();
            double h = sr.getScaledHeight_double();
            if (!loggedState) {
                loggedState = true;
                FrameworkMod.LOG.info("[actrt] 阴影合成状态 gui={}x{} effect={}x{} viewport=[{},{},{},{}] scissorEn={} box=[{},{},{},{}]",
                        (int) w, (int) h, texW, texH, viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3),
                        prevScissor, scissorBox.get(0), scissorBox.get(1), scissorBox.get(2), scissorBox.get(3));
            }
            // 不依赖调用方留下的投影与裁剪状态：自己设置 GUI 正交投影并关闭 scissor。
            // 1.12.2 + Angelica 的 HUD 阶段有可能残留裁剪框，之前只覆盖屏幕下方一条。
            if (prevScissor) GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GlStateManager.disableDepth();
            GlStateManager.depthMask(false);
            GlStateManager.enableBlend();
            GlStateManager.matrixMode(GL11.GL_PROJECTION);
            GlStateManager.pushMatrix();
            GlStateManager.loadIdentity();
            GlStateManager.ortho(0.0D, w, h, 0.0D, 1000.0D, 3000.0D);
            GlStateManager.matrixMode(GL11.GL_MODELVIEW);
            GlStateManager.pushMatrix();
            GlStateManager.loadIdentity();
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
            GlStateManager.matrixMode(GL11.GL_PROJECTION);
            GlStateManager.popMatrix();
            GlStateManager.matrixMode(GL11.GL_MODELVIEW);
            GlStateManager.popMatrix();
            GlStateManager.tryBlendFuncSeparate(prevSrcRgb, prevDstRgb, prevSrcA, prevDstA);
            if (prevBlend) GlStateManager.enableBlend(); else GlStateManager.disableBlend();
            if (prevDepth) GlStateManager.enableDepth(); else GlStateManager.disableDepth();
            GlStateManager.depthMask(prevDepthMask);
            if (prevScissor) GL11.glEnable(GL11.GL_SCISSOR_TEST);
        } catch (Throwable t) {
            if (!warned) { warned = true; FrameworkMod.LOG.warn("shadow composite failed", t); }
        }
    }
}
