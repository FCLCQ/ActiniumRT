package actrt;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.relauncher.Side;

/**
 * ActiniumRT 的模组入口。
 *
 * <p>加载原生库、初始化 Vulkan 设备、注册 {@code /actrt} 自检命令，并注册
 * 硬件光线追踪太阳阴影（真实方块模型 BLAS/TLAS + alpha 裁剪，乘法叠加到世界画面）。
 */
@Mod(modid = "actrt", name = "ActiniumRT", version = "0.2.0",
        acceptedMinecraftVersions = "[1.12.2]", clientSideOnly = true)
public final class ActiniumRt {

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        if (event.getSide() != Side.CLIENT) return;
        boolean loaded = NativeBridge.ensureLoaded();
        System.out.println("[ActiniumRT] preInit loaded=" + loaded
                + (loaded ? "" : " err=" + NativeBridge.error()));
        if (loaded) {
            // 校验层开关必须在原生库加载之后、设备创建之前设置
            if ("1".equals(System.getProperty("actrt.validation"))
                    || "1".equals(System.getenv("ACTRT_VALIDATION"))) {
                NativeBridge.setValidation(1);
                System.out.println("[actrt] validation requested");
            }
            // 自定义 Vulkan ICD（例如 Turnip）：-Dactrt.icd=<json 绝对路径>
            try {
                String icd = System.getProperty("actrt.icd");
                if (icd != null && !icd.trim().isEmpty()
                        && NativeBridge.setVulkanIcd(icd.trim()) == 1) {
                    System.out.println("[actrt] 使用自定义 Vulkan ICD: " + icd);
                }
            } catch (Throwable t) {
                System.out.println("[actrt] 设置 ICD 失败: " + t);
            }
            int rc = NativeBridge.init();
            System.out.println("[ActiniumRT] init rc=" + rc
                    + (rc == 0 ? " dev=" + NativeBridge.deviceInfo() : ""));
            // 阴影需要 Iris 深度：安装兼容包，然后由 RtShadowRenderer 在 GUI 阶段取深度。
            CompatPack.install();
            if (rc != 0) {
                System.out.println("[ActiniumRT] 硬件光追不可用，阴影效果不会启用");
            } else if (NativeBridge.hasAccel() != 1 || NativeBridge.hasRayQuery() != 1) {
                System.out.println("[ActiniumRT] 设备不支持硬件光追 (accel=" + NativeBridge.hasAccel()
                        + " rayQuery=" + NativeBridge.hasRayQuery() + ")，阴影效果不会启用");
            }
        }
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        if (event.getSide() != Side.CLIENT) return;
        MinecraftForge.EVENT_BUS.register(new CommandHandler());
        if (NativeBridge.isAvailable() && NativeBridge.hasAccel() == 1 && NativeBridge.hasRayQuery() == 1) {
            MinecraftForge.EVENT_BUS.register(new RtShadowRenderer());
            System.out.println("[ActiniumRT] 硬件光追阴影已注册 (tick/世界事件)");
        } else {
            System.out.println("[ActiniumRT] 硬件光追不可用，未注册阴影渲染");
        }
        System.out.println("[ActiniumRT] command /actrt registered");
    }
}
