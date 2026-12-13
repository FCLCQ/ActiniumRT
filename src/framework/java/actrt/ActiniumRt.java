package actrt;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.relauncher.Side;

/**
 * ActiniumRT 的模组入口。
 *
 * <p>当前只承载框架：加载原生库、初始化 Vulkan 设备、注册 {@code /actrt} 命令用于自检。
 * 具体效果（光追等）会在框架之上重写后并入本构件。
 */
@Mod(modid = "actrt", name = "ActiniumRT", version = "0.1.0",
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
            // 若之前用 /actrt turnip 准备过自定义驱动，这里在建设备之前启用它
            try {
                java.io.File icdTxt = new java.io.File(
                        java.io.File.listRoots()[0], "/storage/emulated/0/FCL/.minecraft/actrt-turnip/icd.txt");
                if (icdTxt.isFile()) {
                    String p = new String(java.nio.file.Files.readAllBytes(icdTxt.toPath()),
                            java.nio.charset.StandardCharsets.UTF_8).trim();
                    if (!p.isEmpty() && NativeBridge.setVulkanIcd(p) == 1) {
                        System.out.println("[actrt] 使用自定义 Vulkan ICD: " + p);
                    }
                }
            } catch (Throwable t) {
                System.out.println("[actrt] 读取 ICD 配置失败: " + t);
            }
            int rc = NativeBridge.init();
            System.out.println("[ActiniumRT] init rc=" + rc
                    + (rc == 0 ? " dev=" + NativeBridge.deviceInfo() : ""));
        }
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        if (event.getSide() != Side.CLIENT) return;
        MinecraftForge.EVENT_BUS.register(new CommandHandler());
        System.out.println("[ActiniumRT] command /actrt registered");
    }
}
