package actrt.mixin;

import actrt.WorldGeometry;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 客户端方块变化（服务器同步 / 本地预测）时，立即通知光追世界几何（WorldGeometry）
 * 标脏并重建受影响的 16³ 段，避免旧树桩等被挖掉后阴影残留。
 */
@Mixin(ClientLevel.class)
public class ClientLevelMixin {
    @Inject(method = "setServerVerifiedBlockState(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)V",
            at = @At("TAIL"))
    private void actrt$onServerBlock(BlockPos pos, BlockState state, int flags, CallbackInfo ci) {
        WorldGeometry.onBlockChanged(pos, state);
    }

    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
            at = @At("RETURN"))
    private void actrt$onSetBlock(BlockPos pos, BlockState state, int flags, int recursionLeft,
                                  CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValue()) {
            WorldGeometry.onBlockChanged(pos, state);
        }
    }
}
