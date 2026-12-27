package actrt;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** ActiniumRT 在 26.4 上的试验入口：启动时跑一次 Vulkan 光追探针，结果写入文件。 */
public class Actrt implements ModInitializer, ClientModInitializer {
    public static final String MOD_ID = "actrt";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    private static final File RESULT = new File(
            "/storage/emulated/0/FCL/.minecraft/actrt-probe.txt");
    private static final File DEVICE = new File(
            "/storage/emulated/0/FCL/.minecraft/actrt-device.txt");
    private static boolean deviceProbed;
    public static volatile boolean deviceReady;
    private static int depthTicks;

    public static boolean isDeviceReady() {
        return deviceReady;
    }

    @Override
    public void onInitialize() {
        LOGGER.info("actrt enabled");
    }

    @Override
    public void onInitializeClient() {
        // 只加载原生库；设备等游戏的首帧渲染器就绪后再借（见下方 tick 监听）。
        boolean loaded = NativeBridge.ensureLoaded();
        LOGGER.info("[actrt] loaded={}", loaded);
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (deviceProbed) return;
            String r = ProbeDevice.probe();
            if (r.contains("尚未就绪")) return;
            deviceProbed = true;
            LOGGER.info("[actrt] {}", r);
            try {
                Files.write(DEVICE.toPath(), r.getBytes(StandardCharsets.UTF_8));
            } catch (Throwable ignored) {
            }
            // 阶段三：把游戏的 VkDevice 借给框架，然后在它上面跑一次光追探针
            try {
                String attach = ProbeDevice.attachGameDevice();
                LOGGER.info("[actrt] 借用设备: {}", attach);
                if (!attach.startsWith("ok")) {
                    // 严格门禁：借不到游戏设备/光追未启用时不初始化，也不走任何软件或自建设备回退。
                    deviceReady = false;
                    String msg = "硬件光追不可用，效果已禁用：" + attach;
                    LOGGER.warn("[actrt] {}", msg);
                    try {
                        Files.write(new File("/storage/emulated/0/FCL/.minecraft/actrt-game.txt").toPath(),
                                msg.getBytes(StandardCharsets.UTF_8));
                    } catch (Throwable ignored) {
                    }
                    return;
                }
                int rc = NativeBridge.init();
                int rtReady = NativeBridge.rtReady();
                String initError = NativeBridge.initError();
                deviceReady = rc == 0 && rtReady == 1;
                String out2 = "借用设备 initRc=" + rc + " rtReady=" + rtReady + " initError=" + initError
                        + " passes=" + NativeBridge.passCount()
                        + "\n" + NativeBridge.deviceInfo() + "\n\n" + Probe.run();
                Files.write(new File("/storage/emulated/0/FCL/.minecraft/actrt-game.txt").toPath(),
                        out2.getBytes(StandardCharsets.UTF_8));
                LOGGER.info("[actrt] 游戏设备自检: {}", out2);
                if (rc != 0 || rtReady != 1) {
                    LOGGER.warn("[actrt] 初始化失败或硬件光追未就绪，效果禁用: initRc={} rtReady={} error={}",
                            rc, rtReady, initError);
                    return;
                }
                // 读游戏主渲染目标的深度纹理
                String depth = ProbeDevice.probeGameDepth();
                Files.write(new File("/storage/emulated/0/FCL/.minecraft/actrt-depth.txt").toPath(),
                        depth.getBytes(StandardCharsets.UTF_8));
                LOGGER.info("[actrt] 深度探针: {}", depth);
            } catch (Throwable t) {
                LOGGER.warn("[actrt] 借用设备失败: {}", t.toString());
            }
        });
        // 进入世界后周期性地重跑深度探针（每 120 tick 一次），覆盖 actrt-depth.txt
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (!deviceProbed || !deviceReady) return;
            WorldGeometry.tick();
            if (++depthTicks < 120) return;
            depthTicks = 0;
            try {
                String depth = ProbeDevice.probeGameDepth();
                Files.write(new File("/storage/emulated/0/FCL/.minecraft/actrt-depth.txt").toPath(),
                        depth.getBytes(StandardCharsets.UTF_8));
                LOGGER.info("[actrt] 深度探针: {}", depth);
            } catch (Throwable t) {
                LOGGER.warn("[actrt] 深度探针失败: {}", t.toString());
            }
        });
    }
}
