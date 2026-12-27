package actrt.mixin;

import actrt.VoxelWorld;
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
 * 客户端方块变化（服务器同步 / 本地预测）时，立即更新体素占用网格的对应单元。
 * 否则旧树桩等被挖掉后，阴影要等到下一次整张网格重建（最多 15 秒）才会消失。
 */
@Mixin(ClientLevel.class)
public class ClientLevelMixin {
    @Inject(method = "setServerVerifiedBlockState(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)V",
            at = @At("TAIL"))
    private void actrt$onServerBlock(BlockPos pos, BlockState state, int flags, CallbackInfo ci) {
        VoxelWorld.onBlockChanged(pos, state);
        WorldGeometry.onBlockChanged(pos, state);
    }

    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
            at = @At("RETURN"))
    private void actrt$onSetBlock(BlockPos pos, BlockState state, int flags, int recursionLeft,
                                  CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValue()) {
            VoxelWorld.onBlockChanged(pos, state);
            WorldGeometry.onBlockChanged(pos, state);
        }
    }
}
