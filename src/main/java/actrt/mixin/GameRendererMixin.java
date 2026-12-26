package actrt.mixin;

import actrt.DepthCapture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 在世界渲染（LevelRenderer.render）刚结束、3D HUD 清空主目标深度之前，复制一份世界深度。
 * renderLevel() 里紧接着的 render3dHud() 在没有后处理时会 clearDepthTexture(main 深度)，
 * 所以必须在这个时间点抓。
 */
@Mixin(GameRenderer.class)
public class GameRendererMixin {
    @Shadow
    @Final
    private RenderTarget mainRenderTarget;

    @Inject(method = "renderLevel()V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Z)V",
                    shift = At.Shift.AFTER))
    private void actrt$captureDepth(CallbackInfo ci) {
        DepthCapture.capture(this.mainRenderTarget);
    }
}
