package actrt;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;

/**
 * 场景颜色的 GPU 降采样与读回。
 *
 * 每帧不在 CPU 上读取整个帧缓冲，而是把当前绘制帧缓冲以线性过滤的方式
 * blit 到特效分辨率的小 FBO，只读回这张小图，读回的像素量随之
 * 从全分辨率降到特效分辨率。
 * blit 不可用时改用全分辨率直接读取，再由 CPU 做最近邻降采样。
 */
public final class SceneCapture {
    private static int fbo = 0;
    private static int texture = 0;
    private static int w, h;
    private static ByteBuffer full;
    private static int fullW, fullH;
    private static boolean blitBroken = false;
    // 异步读回（双缓冲 PBO）
    private static boolean pboBroken = false;
    private static final int[] pbo = {0, 0};
    private static int pboSize = 0;
    private static int pboWrite = 0;
    private static boolean hasPrev = false;

    private SceneCapture() {}

    private static void ensure(int sw, int sh) {
        if (fbo != 0 && w == sw && h == sh) return;
        if (fbo == 0) {
            fbo = GL30.glGenFramebuffers();
            texture = GL11.glGenTextures();
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, sw, sh, 0,
                GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                GL11.GL_TEXTURE_2D, texture, 0);
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        w = sw; h = sh;
    }

    /**
     * 以特效分辨率把画面捕获到 {@code out}。
     *
     * @return 还没有可用画面时返回 false（尺寸变化后的第一帧）
     */
    public static boolean capture(int fw, int fh, int sw, int sh, ByteBuffer out) {
        out.clear();
        if (!blitBroken && !pboBroken) {
            try {
                int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
                int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
                ensure(sw, sh);
                int need = sw * sh * 4;
                if (pboSize != need) {
                    if (pbo[0] == 0) { pbo[0] = GL15.glGenBuffers(); pbo[1] = GL15.glGenBuffers(); }
                    for (int i = 0; i < 2; i++) {
                        GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbo[i]);
                        GL15.glBufferData(GL21.GL_PIXEL_PACK_BUFFER, need, GL15.GL_STREAM_READ);
                    }
                    GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
                    pboSize = need;
                    hasPrev = false;
                }
                // 把当前帧 blit 到小 FBO
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevDraw);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo);
                GL30.glBlitFramebuffer(0, 0, fw, fh, 0, 0, sw, sh,
                        GL11.GL_COLOR_BUFFER_BIT, GL11.GL_LINEAR);
                // 异步读入写入端的 PBO
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fbo);
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbo[pboWrite]);
                GL11.glReadPixels(0, 0, sw, sh, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
                // 映射上一帧的 PBO（不同步等待）
                int readIdx = 1 - pboWrite;
                boolean data = false;
                if (hasPrev) {
                    GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbo[readIdx]);
                    ByteBuffer mapped = GL15.glMapBuffer(GL21.GL_PIXEL_PACK_BUFFER, GL15.GL_READ_ONLY);
                    if (mapped != null) {
                        out.put(mapped);
                        GL15.glUnmapBuffer(GL21.GL_PIXEL_PACK_BUFFER);
                        data = true;
                    } else {
                        // 驱动无法映射 PBO 时 glMapBuffer 会返回 null（不抛异常）；
                        // 不处理这种情况，特效会一直静默地不渲染。
                        pboBroken = true;
                        FrameworkMod.LOG.warn("PBO map returned null, falling back to synchronous readback");
                    }
                    GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
                }
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
                hasPrev = true;
                pboWrite = readIdx;
                if (data) { out.flip(); return true; }
                return false;
            } catch (Throwable t) {
                pboBroken = true;
                FrameworkMod.LOG.warn("async scene readback unsupported, falling back", t);
            }
        }
        if (!blitBroken) {
            try {
                int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
                int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
                ensure(sw, sh);
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevDraw);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo);
                GL30.glBlitFramebuffer(0, 0, fw, fh, 0, 0, sw, sh,
                        GL11.GL_COLOR_BUFFER_BIT, GL11.GL_LINEAR);
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fbo);
                GL11.glReadPixels(0, 0, sw, sh, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, out);
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
                if (GL11.glGetError() == 0) { out.flip(); return true; }
                blitBroken = true;
                FrameworkMod.LOG.warn("scene blit unsupported, falling back to full readback");
            } catch (Throwable t) {
                blitBroken = true;
                FrameworkMod.LOG.warn("scene blit failed, falling back", t);
            }
        }
        // 备用路径：全量读取 + CPU 降采样
        if (full == null || fullW != fw || fullH != fh) {
            full = BufferUtils.createByteBuffer(fw * fh * 4);
            fullW = fw; fullH = fh;
        }
        full.clear();
        GL11.glReadPixels(0, 0, fw, fh, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, full);
        for (int y = 0; y < sh; y++) {
            int sy = Math.min(fh - 1, y * fh / sh);
            for (int x = 0; x < sw; x++) {
                int sx = Math.min(fw - 1, x * fw / sw);
                int si = (sy * fw + sx) * 4;
                out.put(full.get(si)).put(full.get(si + 1)).put(full.get(si + 2)).put((byte) 255);
            }
        }
        out.flip();
        return true;
    }
}
