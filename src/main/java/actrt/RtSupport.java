package actrt;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR;

import java.util.Set;

/**
 * 硬件光追特性的唯一来源（普通类，不放进 Mixin 类，避免外部直接调用 Mixin 类静态方法）。
 *
 * BDA（bufferDeviceAddress）挂在 VkPhysicalDeviceVulkan12Features 上：Renderpearl 的
 * REQUIRED_FEATURESET 已经用这个 pNext 结构启用了 timelineSemaphore 等 1.2 特性，
 * 把 bufferDeviceAddress 加到同一个结构上可以并入它的 pNext 链；不能再放独立的
 * VkPhysicalDeviceBufferDeviceAddressFeatures（与 Vulkan12Features 冲突）。
 */
public final class RtSupport {
    /** 设备创建时由 VulkanBackendMixin 写入的 VkPhysicalDevice 原始地址；0 = 尚未捕获。 */
    public static volatile long physicalDeviceAddress;

    private RtSupport() {}

    public static FeatureSet requiredFeatureSet() {
        VulkanPNextStruct as = new VulkanPNextStruct(VkPhysicalDeviceAccelerationStructureFeaturesKHR.class);
        VulkanPNextStruct rq = new VulkanPNextStruct(VkPhysicalDeviceRayQueryFeaturesKHR.class);
        return new FeatureSet("ActiniumRT ray tracing",
                Set.of("VK_KHR_acceleration_structure", "VK_KHR_ray_query",
                        "VK_KHR_deferred_host_operations", "VK_KHR_buffer_device_address"),
                Set.of(new VulkanFeature(as, "accelerationStructure"),
                        new VulkanFeature(rq, "rayQuery"),
                        new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress")));
    }
}
