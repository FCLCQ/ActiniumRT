package actrt;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import org.lwjgl.PointerBuffer;
import org.lwjgl.vulkan.*;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;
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

            // 第一步：核对游戏设备真正启用的 FeatureSet（不是物理设备“声称支持”）。
            var enabled = ((actrt.mixin.VulkanDeviceAccessor) vd).actrt$getEnabledFeatures();
            var required = RtSupport.requiredFeatureSet();
            if (enabled == null) {
                return "硬件光追未启用：读不到游戏 VulkanDevice 的 enabledFeatures";
            }
            if (!enabled.contains(required)) {
                java.util.Set<String> missingExt = new java.util.TreeSet<>(required.extensions());
                missingExt.removeAll(enabled.extensions());
                java.util.Set<String> missingFeat = new java.util.TreeSet<>();
                for (var f : required.features()) {
                    if (!enabled.features().contains(f)) missingFeat.add(f.name());
                }
                return "硬件光追未启用：游戏设备缺少扩展" + missingExt + " 特性" + missingFeat
                        + "（物理设备不支持或 Renderpearl 未启用）";
            }

            // 第二步：用 createDevice 捕获的物理设备，而不是盲取枚举的第 0 个。
            long physAddr = RtSupport.physicalDeviceAddress;
            if (physAddr == 0) {
                return "硬件光追未启用：未能从游戏 createDevice 捕获物理设备";
            }
            // 必须用游戏的图形队列：引擎所有渲染都提交在 graphicsQueue，
            // 纹理按 EXCLUSIVE 共享创建；换到 computeQueue（另一个队列族）会违反队列族所有权。
            var queue = vd.graphicsQueue();
            long qaddr = queue.vkQueue().address();
            int qfam = queue.queueFamilyIndex();
            int rc = NativeBridge.setExternalDevice(vki.address(), physAddr, vk.address(), qaddr, qfam, true);
            if (rc != 1) return "登记借用设备失败 rc=" + rc;
            return "ok rc=" + rc + " device=0x" + Long.toHexString(vk.address()) + " qfam=" + qfam;
        } catch (Throwable t) {
            return "异常: " + t;
        }
    }

    /** 对照采样：颜色纹理与深度纹理各采一次，判断问题出在采样路径还是深度图本身。 */
    public static String probeGameDepth() {
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            var rt = mc.gameRenderer.mainRenderTarget();
            if (rt == null) return "没有主渲染目标";
            StringBuilder sb = new StringBuilder();
            sb.append(sampleOne("颜色", rt.getColorTextureView(), rt.getColorTexture(), rt))
              .append("\n");
            var capturedView = DepthCapture.view();
            if (capturedView == null) {
                sb.append("深度: 尚未捕获（进入世界后至少渲染一帧）");
            } else {
                sb.append(sampleOne("深度", capturedView, DepthCapture.texture(), rt));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "探针异常: " + t;
        }
    }

    private static String sampleOne(String tag, Object viewObj, Object texObj,
                                    com.mojang.blaze3d.pipeline.RenderTarget rt) {
        try {
            if (viewObj == null) return tag + ": 无视图";
            if (!(viewObj instanceof com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView v)) {
                return tag + ": 非 Vulkan 视图 " + viewObj.getClass().getName();
            }
            long view = v.vkImageView();
            long image = 0;
            int aspect = tag.startsWith("颜色") ? 0 : 1;
            String fmt = "";
            if (texObj instanceof com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture vt) {
                image = vt.vkImage();
                if (vt.getFormat() != null) fmt = String.valueOf(vt.getFormat());
                if (!tag.startsWith("颜色") && (fmt.contains("S8") || fmt.contains("STENCIL"))) aspect = 3;
            }
            int rc = NativeBridge.bindExternalTexture(0, view, image, aspect);
            if (rc != 0) return tag + ": 绑定失败 rc=" + rc;
            int pw = 64, ph = 36;
            ByteBuffer scene = ByteBuffer.allocateDirect(pw * ph * 4);
            ByteBuffer out = ByteBuffer.allocateDirect(pw * ph * 4);
            int b0 = NativeBridge.beginFrame(pw, ph, scene, null, 0, 0);
            int p0 = NativeBridge.framePass(2, pw, ph, 0f);
            int e0 = NativeBridge.endFrame(pw, ph, out);
            int wt = NativeBridge.waitReadback(pw, ph, out);
            NativeBridge.bindExternalTexture(0, 0, 0, 1);
            if (b0 != 0 || p0 != 0 || e0 != 0 || wt != 0) {
                return tag + ": 帧失败 " + b0 + "/" + p0 + "/" + e0 + "/" + wt;
            }
            int i = (ph / 2 * pw + pw / 2) * 4;
            int n = pw * ph, nz = 0, maxv = 0, minv = 255;
            for (int k = 0; k < n; k++) {
                int r = out.get(k * 4) & 0xFF;
                if (r != 0) nz++;
                if (r > maxv) maxv = r;
                if (r < minv) minv = r;
            }
            return String.format(
                    "%s 视图=0x%x 格式=%s 中心=(%d,%d,%d) 非零=%d/%d(%.0f%%) 范围=[%d,%d]",
                    tag, view, fmt, out.get(i) & 0xFF, out.get(i + 1) & 0xFF, out.get(i + 2) & 0xFF,
                    nz, n, 100.0 * nz / n, minv, maxv);
        } catch (Throwable t) {
            return tag + ": 异常 " + t;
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
