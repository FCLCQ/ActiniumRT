package actrt;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import net.minecraft.client.renderer.state.level.CameraRenderState;

import java.io.File;
import java.nio.ByteBuffer;

/**
 * 每帧在世界渲染完成、HUD 清深度之前运行：
 * 1) 把引擎已记录的渲染命令提交出去；
 * 2) 在游戏自己的图形队列上运行原生 compute 效果（只读主深度 + 硬件光追 TLAS）；
 * 3) 用原生 graphics pass 把结果写回主颜色（合成）。
 *
 * 严格硬件光追：TLAS 未就绪/设备能力不足时直接停止效果并报告原因，没有体素/软件回退。
 * 同步等待本帧完成，属于最小可用实现；之后可改为延迟一帧/异步。
 * 紧急关闭：在 .minecraft 目录放一个 actrt-effect-off 文件。
 */
public final class EffectRunner {
    private static final File OFF_FILE = new File("/storage/emulated/0/FCL/.minecraft/actrt-effect-off");
    private static final int PASS_WORLD_EFFECT = 4;
    private static final int PASS_PATHTRACE = 5;
    // M2a 开关：存在此文件时用全屏 pathtrace 直接光（纹理材质 + 太阳阴影 + 染色玻璃 RGB 透射）
    // 覆盖世界画面；不创建则保持原来的半分辨率光追阴影遮罩。
    private static final File PT_DEBUG_FILE = new File("/storage/emulated/0/FCL/.minecraft/actrt-pt-debug");
    private static final double SCALE = 0.5;
    // 与探针保持 64x36：避免每帧在 1x1 与 64x36 之间重建场景上传纹理。
    private static final int DUMMY_W = 64, DUMMY_H = 36;
    private static final ByteBuffer DUMMY_SCENE = ByteBuffer.allocateDirect(DUMMY_W * DUMMY_H * 4);
    private static boolean disabled;
    private static boolean loggedOn;
    private static int loggedMode = -1;
    private static int failCount;
    private static long lastLogMs;
    private static long lastUnavailableLogMs;

    private EffectRunner() {}

    public static boolean enabled() {
        return !disabled && !OFF_FILE.exists() && Actrt.isDeviceReady()
                && NativeBridge.isAvailable() && NativeBridge.rtReady() == 1;
    }

    /** 光追未就绪时明确报告原因，绝不在没有 TLAS 的情况下伪造效果。 */
    private static void unavailable(String reason) {
        long now = System.currentTimeMillis();
        if (now - lastUnavailableLogMs > 5000) {
            lastUnavailableLogMs = now;
            Actrt.LOGGER.warn("[actrt] 硬件光追未就绪，已暂停效果: {}", reason);
        }
    }

    public static void frame(RenderTarget rt, CameraRenderState camera, float sunAngle) {
        if (!enabled() || rt == null) return;
        if (!WorldGeometry.tlasReady() || WorldGeometry.tlasId() == 0) {
            unavailable("TLAS 尚未构建完成（等待世界几何/加速结构）");
            return;
        }
        boolean opened = false;
        try {
            Object cv = rt.getColorTextureView();
            Object ct = rt.getColorTexture();
            Object dv = rt.getDepthTextureView();
            Object dt = rt.getDepthTexture();
            if (!(cv instanceof VulkanGpuTextureView colorView) || !(ct instanceof VulkanGpuTexture colorTex)
                    || !(dv instanceof VulkanGpuTextureView depthView) || !(dt instanceof VulkanGpuTexture depthTex)) {
                return;
            }
            int mainW = rt.width, mainH = rt.height;
            if (mainW <= 0 || mainH <= 0) return;
            if (!CameraData.update(camera, sunAngle)) return;
            boolean debugPrimary = PT_DEBUG_FILE.exists();
            int ew = debugPrimary ? mainW : Math.max(1, (int) (mainW * SCALE));
            int eh = debugPrimary ? mainH : Math.max(1, (int) (mainH * SCALE));

            // 世界渲染和深度捕获的命令还在引擎的命令缓冲里；先提交，后面的合成才会排在它们之后。
            RenderSystem.getDevice().createCommandEncoder().submit();

            int rc = NativeBridge.setFrameCamera(CameraData.params(), mainW, mainH);
            if (rc != 0) throw new IllegalStateException("setFrameCamera rc=" + rc);
            NativeBridge.bindExternalTexture(0, colorView.vkImageView(), colorTex.vkImage(), 0);
            NativeBridge.bindExternalTexture(1, depthView.vkImageView(), depthTex.vkImage(), 1);
            NativeBridge.bindBuffer(4, WorldGeometry.auxHeaderBufferId());
            NativeBridge.bindBuffer(5, WorldGeometry.auxVertexBufferId());
            int accelRc = NativeBridge.bindAccel(WorldGeometry.tlasId());
            if (accelRc != 0) throw new IllegalStateException("bindAccel rc=" + accelRc);
            int b = NativeBridge.beginFrame(DUMMY_W, DUMMY_H, DUMMY_SCENE, null, 0, 0);
            if (b != 0) throw new IllegalStateException("beginFrame rc=" + b);
            opened = true;
            float t = (float) (System.nanoTime() * 1e-9);
            if (debugPrimary) {
                // M2a：全屏主射线 + 材质直接光 + 彩色透射，输出最终颜色覆盖主颜色
                int p = NativeBridge.framePass(PASS_PATHTRACE, mainW, mainH, t);
                if (p != 0) throw new IllegalStateException("framePass(pathtrace) rc=" + p);
                int e = NativeBridge.endFrameComposeRaw(colorView.vkImageView(), mainW, mainH, mainW, mainH);
                opened = false;
                if (e != 0) throw new IllegalStateException("endFrameComposeRaw rc=" + e);
                if (loggedMode != 1) {
                    loggedMode = 1;
                    loggedOn = true;
                    Actrt.LOGGER.info("[actrt] Pathtrace M2 直接光已启用 分辨率={}x{} 路径=硬件光追(TLAS+ray_query+材质)",
                            mainW, mainH);
                }
            } else {
                int p = NativeBridge.framePass(PASS_WORLD_EFFECT, ew, eh, t);
                if (p != 0) throw new IllegalStateException("framePass rc=" + p);
                int e = NativeBridge.endFrameCompose(colorView.vkImageView(), mainW, mainH, ew, eh);
                opened = false;
                if (e != 0) throw new IllegalStateException("endFrameCompose rc=" + e);
                if (loggedMode != 0) {
                    loggedMode = 0;
                    loggedOn = true;
                    Actrt.LOGGER.info("[actrt] 世界效果合成已启用 效果={}x{} 主目标={}x{} 阴影路径=硬件光追(TLAS)",
                            ew, eh, mainW, mainH);
                }
            }
            failCount = 0;
        } catch (Throwable t) {
            if (opened) {
                try { NativeBridge.abortFrame(); } catch (Throwable ignored) {}
            }
            failCount++;
            long now = System.currentTimeMillis();
            if (now - lastLogMs > 5000) {
                lastLogMs = now;
                Actrt.LOGGER.warn("[actrt] 世界效果失败({}): {}", failCount, t.toString());
            }
            if (failCount >= 10) {
                disabled = true;
                Actrt.LOGGER.warn("[actrt] 世界效果连续失败，已禁用（重启可恢复）");
            }
        } finally {
            try {
                NativeBridge.bindExternalTexture(0, 0, 0, 1);
                NativeBridge.bindExternalTexture(1, 0, 0, 1);
                NativeBridge.bindBuffer(4, 0);
                NativeBridge.bindBuffer(5, 0);
                NativeBridge.bindAccel(0);
            } catch (Throwable ignored) {}
        }
    }
}
