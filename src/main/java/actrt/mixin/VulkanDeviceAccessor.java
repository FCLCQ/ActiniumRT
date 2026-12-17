package actrt.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 读取 VulkanDevice 已启用的特性集，用来确认光追扩展是否真的被注入成功。 */
@Mixin(VulkanDevice.class)
public interface VulkanDeviceAccessor {
    @Accessor("enabledFeatures")
    FeatureSet actrt$getEnabledFeatures();
}
