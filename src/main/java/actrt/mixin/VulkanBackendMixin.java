package actrt.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.HashSet;
import java.util.Set;

/**
 * 阶段二：在游戏创建设备时把光追扩展与特性加进它的 FeatureSet。
 * 是否真的启用由 Minecraft 自己的 FeatureSet.isSupported 过滤决定，
 * 因此不支持的设备会自然跳过，不会崩。
 */
@Mixin(VulkanBackend.class)
public class VulkanBackendMixin {

    private static FeatureSet actrt$rayTracingSet() {
        VulkanPNextStruct as = new VulkanPNextStruct(VkPhysicalDeviceAccelerationStructureFeaturesKHR.class);
        VulkanPNextStruct rq = new VulkanPNextStruct(VkPhysicalDeviceRayQueryFeaturesKHR.class);
        return new FeatureSet("ActiniumRT ray tracing",
                Set.of("VK_KHR_acceleration_structure", "VK_KHR_ray_query", "VK_KHR_deferred_host_operations"),
                Set.of(new VulkanFeature(as, "accelerationStructure"),
                        new VulkanFeature(rq, "rayQuery")));
    }

    @Redirect(method = "createDevice(Ljava/lang/String;ILcom/mojang/renderpearl/api/device/GpuDebugOptions;)Lcom/mojang/renderpearl/api/device/GpuDevice;",
            at = @At(value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanFeatureSets;requiredIfExtensionsAvailableFeatureSets()Ljava/util/Set;"))
    private static Set<FeatureSet> actrt$injectRayTracing() {
        Set<FeatureSet> sets = new HashSet<>(VulkanFeatureSets.requiredIfExtensionsAvailableFeatureSets());
        sets.add(actrt$rayTracingSet());
        return sets;
    }
}
