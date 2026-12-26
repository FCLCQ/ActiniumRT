package actrt.mixin;

import actrt.CameraData;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 记录最近一次上传到 ProjectionMatrixBuffer 的投影矩阵（世界渲染用的就是它）。 */
@Mixin(ProjectionMatrixBuffer.class)
public class ProjectionMatrixBufferMixin {
    @Inject(method = "getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;",
            at = @At("HEAD"))
    private void actrt$captureProjection(Matrix4f projectionMatrix, CallbackInfoReturnable<GpuBufferSlice> cir) {
        CameraData.setProjection(projectionMatrix);
    }
}
