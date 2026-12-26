package actrt;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;

/**
 * 世界渲染结束后、深度被清空之前，把主渲染目标的深度纹理复制到自己的持久纹理里。
 *
 * 26.4 的 GameRenderer 会在 render3dHud 里（没有后处理时）清空 mainRenderTarget 的深度，
 * 帧末又会再清一次；所以帧后/下一 tick 去读主目标深度永远只能读到 0。
 * 这里在 LevelRenderer.render 返回后立刻复制一份，主目标之后怎么清都不影响。
 */
public final class DepthCapture {
    private static GpuTexture texture;
    private static GpuTextureView view;
    private static int width;
    private static int height;

    private DepthCapture() {}

    public static void capture(RenderTarget main) {
        try {
            GpuTexture source = main.getDepthTexture();
            if (source == null) return;
            int w = main.width;
            int h = main.height;
            if (w <= 0 || h <= 0) return;
            if (texture == null || width != w || height != h) {
                if (view != null) { view.close(); view = null; }
                if (texture != null) { texture.close(); texture = null; }
                texture = RenderSystem.getDevice().createTexture(
                        () -> "actrt / DepthCapture", 15, GpuFormat.D32_FLOAT, w, h, 1, 1);
                view = RenderSystem.getDevice().createTextureView(texture);
                width = w;
                height = h;
            }
            RenderSystem.getDevice().createCommandEncoder()
                    .copyTextureToTexture(source, texture, 0, 0, 0, 0, 0, w, h);
        } catch (Throwable t) {
            Actrt.LOGGER.warn("[actrt] 深度捕获失败: {}", t.toString());
        }
    }

    public static GpuTexture texture() { return texture; }
    public static GpuTextureView view() { return view; }
}
