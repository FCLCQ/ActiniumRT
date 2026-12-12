package actrt;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.relauncher.Side;

/**
 * actrt 的模组入口（ActiniumRT 仅作为显示名出现在 mcmod.info）。
 *
 * <p>当前只承载框架：加载原生库、初始化 Vulkan 设备、注册 {@code /actrt} 命令用于自检。
 * 具体效果（光追等）会在框架之上重写后并入本构件。
 */
@Mod(modid = "actrt", name = "ActiniumRT", version = "0.1.0",
        acceptedMinecraftVersions = "[1.12.2]", clientSideOnly = true)
public final class ActrtMod {

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        if (event.getSide() != Side.CLIENT) return;
        boolean loaded = NativeBridge.ensureLoaded();
        System.out.println("[actrt] preInit loaded=" + loaded
                + (loaded ? "" : " err=" + NativeBridge.error()));
        if (loaded) {
            int rc = NativeBridge.init();
            System.out.println("[actrt] init rc=" + rc
                    + (rc == 0 ? " dev=" + NativeBridge.deviceInfo() : ""));
        }
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        if (event.getSide() != Side.CLIENT) return;
        MinecraftForge.EVENT_BUS.register(new CommandHandler());
        System.out.println("[actrt] command /actrt registered");
    }
}
