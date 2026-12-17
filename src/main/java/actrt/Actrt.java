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

    @Override
    public void onInitialize() {
        LOGGER.info("actrt enabled");
    }

    @Override
    public void onInitializeClient() {
        String out;
        try {
            boolean loaded = NativeBridge.ensureLoaded();
            int rc = loaded ? NativeBridge.init() : -1;
            out = "loaded=" + loaded + " initRc=" + rc + " passes=" + NativeBridge.passCount()
                    + "\n驱动: " + NativeBridge.deviceInfo()
                    + "\n" + Probe.run();
        } catch (Throwable t) {
            out = "启动异常: " + t;
        }
        LOGGER.info("[actrt] {}", out);
        try {
            Files.write(RESULT.toPath(), out.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
        // 设备就绪后（客户端首帧）再打探游戏 Vulkan 设备：这是阶段一，只读不写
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
        });
    }
}
