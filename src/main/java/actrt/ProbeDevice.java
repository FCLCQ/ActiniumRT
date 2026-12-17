package actrt;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import org.lwjgl.PointerBuffer;
import org.lwjgl.vulkan.*;
import org.lwjgl.system.MemoryStack;

import java.nio.IntBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;

/** 阶段一：只打探，不修改游戏设备。确认能否拿到 VkDevice 以及设备支持哪些光追扩展。 */
public final class ProbeDevice {
    private ProbeDevice() {}

    /** 阶段三：把游戏设备句柄交给原生框架；返回 "ok ..." 或失败原因。 */
    public static String attachGameDevice() {
        try {
            GpuDevice dev = RenderSystem.tryGetDevice();
            if (dev == null) return "设备尚未就绪";
            GpuDeviceBackend backend = ((actrt.mixin.FrontendGpuDeviceAccessor) dev).actrt$getBackend();
            if (!(backend instanceof VulkanDevice vd)) return "不是 Vulkan 后端";
            VkDevice vk = vd.vkDevice();
            VkInstance vki = vd.instance().vkInstance();
            int[] qfam = new int[1];
            long qaddr = 0;
            try (MemoryStack stack = stackPush()) {
                IntBuffer n = stack.ints(0);
                VK10.vkEnumeratePhysicalDevices(vki, n, null);
                PointerBuffer pds = stack.mallocPointer(n.get(0));
                VK10.vkEnumeratePhysicalDevices(vki, n, pds);
                long physAddr = pds.get(0);
                var queue = vd.computeQueue();
                qaddr = queue.vkQueue().address();
                qfam[0] = queue.queueFamilyIndex();
                int rc = NativeBridge.setExternalDevice(vki.address(), physAddr, vk.address(), qaddr, qfam[0]);
                return "ok rc=" + rc + " device=0x" + Long.toHexString(vk.address()) + " qfam=" + qfam[0];
            }
        } catch (Throwable t) {
            return "异常: " + t;
        }
    }

    public static String probe() {
        try {
            GpuDevice dev = RenderSystem.tryGetDevice();
            if (dev == null) return "设备尚未就绪";
            StringBuilder sb = new StringBuilder("GpuDevice=" + dev.getClass().getName());
            GpuDeviceBackend backend = ((actrt.mixin.FrontendGpuDeviceAccessor) dev).actrt$getBackend();
            sb.append("\nbackend=").append(backend.getClass().getName());
            if (!(backend instanceof VulkanDevice vd)) {
                return sb.append("\n（不是 Vulkan 后端）").toString();
            }
            sb.append("\n已启用特性集: ")
              .append(((actrt.mixin.VulkanDeviceAccessor) vd).actrt$getEnabledFeatures());
            VkDevice vk = vd.vkDevice();
            VulkanInstance inst = vd.instance();
            VkInstance vki = inst.vkInstance();
            sb.append("\nVkDevice=0x").append(Long.toHexString(vk.address()))
              .append(" VkInstance=0x").append(Long.toHexString(vki.address()));
            sb.append("\n已启用实例扩展: ").append(inst.getEnabledExtensions());
            try (MemoryStack stack = stackPush()) {
                IntBuffer n = stack.ints(0);
                VK10.vkEnumeratePhysicalDevices(vki, n, null);
                int count = n.get(0);
                sb.append("\n物理设备数: ").append(count);
                PointerBuffer pds = stack.mallocPointer(count);
                VK10.vkEnumeratePhysicalDevices(vki, n, pds);
                for (int i = 0; i < count; i++) {
                    VkPhysicalDevice pd = new VkPhysicalDevice(pds.get(i), vki);
                    VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
                    VK10.vkGetPhysicalDeviceProperties(pd, props);
                    sb.append("\n[").append(i).append("] ").append(props.deviceNameString())
                      .append(" api=").append(VK10.VK_API_VERSION_MAJOR(props.apiVersion()))
                      .append('.').append(VK10.VK_API_VERSION_MINOR(props.apiVersion()));
                    VK10.vkEnumerateDeviceExtensionProperties(pd, (CharSequence) null, n, null);
                    int ec = n.get(0);
                    VkExtensionProperties.Buffer exts = VkExtensionProperties.calloc(ec, stack);
                    VK10.vkEnumerateDeviceExtensionProperties(pd, (CharSequence) null, n, exts);
                    boolean rq = false, as = false, dho = false, bda = false;
                    for (int e = 0; e < ec; e++) {
                        String name = exts.get(e).extensionNameString();
                        if (name.equals("VK_KHR_ray_query")) rq = true;
                        if (name.equals("VK_KHR_acceleration_structure")) as = true;
                        if (name.equals("VK_KHR_deferred_host_operations")) dho = true;
                        if (name.equals("VK_KHR_buffer_device_address")) bda = true;
                    }
                    sb.append("\n    扩展数=").append(ec)
                      .append(" rayQuery=").append(rq)
                      .append(" accelStruct=").append(as)
                      .append(" deferredHost=").append(dho)
                      .append(" bufferAddr=").append(bda);
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return "异常: " + t;
        }
    }
}
