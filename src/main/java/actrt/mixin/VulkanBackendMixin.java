package actrt.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import actrt.RtSupport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.lwjgl.vulkan.VkDevice;

import java.util.HashSet;
import java.util.Set;

/**
 * 在游戏创建设备时把光追扩展与特性加进它的 FeatureSet。
 *
 * 加速结构不仅需要 VK_KHR_acceleration_structure / VK_KHR_ray_query /
 * VK_KHR_deferred_host_operations，还依赖 bufferDeviceAddress 特性（BDA）。
 * Renderpearl 的基础 FeatureSet 已用 VkPhysicalDeviceVulkan12Features 这个 pNext 结构
 * 启用了 timelineSemaphore 等 1.2 特性，因此这里把 bufferDeviceAddress 也挂到同一个
 * VK12_FEATURES_STRUCT 上（不能另放一个独立的 VkPhysicalDeviceBufferDeviceAddressFeatures，
 * 否则与 VkPhysicalDeviceVulkan12Features 在 pNext 链里冲突）。
 *
 * 是否真的启用由 Minecraft 自己的 FeatureSet.isSupported 过滤决定；不支持的设备会自然跳过，
 * 之后由 ProbeDevice 检查 enabledFeatures 并明确拒绝进入光追状态。
 */
@Mixin(VulkanBackend.class)
public class VulkanBackendMixin {

    @Redirect(method = "createDevice(Ljava/lang/String;ILcom/mojang/renderpearl/api/device/GpuDebugOptions;)Lcom/mojang/renderpearl/api/device/GpuDevice;",
            at = @At(value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanFeatureSets;requiredIfExtensionsAvailableFeatureSets()Ljava/util/Set;"))
    private static Set<FeatureSet> actrt$injectRayTracing() {
        Set<FeatureSet> sets = new HashSet<>(VulkanFeatureSets.requiredIfExtensionsAvailableFeatureSets());
        sets.add(RtSupport.requiredFeatureSet());
        return sets;
    }

    /** createDevice 的参数里有引擎选中的物理设备；保存它，避免 ProbeDevice 盲取枚举第 0 个。 */
    @Inject(method = "createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;",
            at = @At("HEAD"))
    private static void actrt$capturePhysicalDevice(FeatureSet featureSet, VulkanPhysicalDevice physicalDevice,
                                                    CallbackInfoReturnable<VkDevice> cir) {
        if (physicalDevice != null) {
            RtSupport.physicalDeviceAddress = physicalDevice.vkPhysicalDevice().address();
        }
    }
}
