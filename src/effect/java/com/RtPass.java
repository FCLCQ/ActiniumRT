package com.example.actrt;

import net.minecraft.client.Minecraft;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.BufferUtils;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.Arrays;

/**
 * 每帧的 ray_query 通道。
 *
 * <p>为相机周围的方块与实体构建三角面片场景，
 * 在原生后端追踪主射线与阴影射线，
 * 并把得到的可见性缓冲排入合成队列。
 * 该流程不需要 Actinium 的世界深度：主射线自行重建可见性。
 */
public final class RtPass {
    private static final Logger LOG = LogManager.getLogger("ActiniumRT");

    /** 上一次的可见性缓冲（RGBA，255 = 完全受光）及其在阴影通道下的像素尺寸。 */
    public static byte[] lastShadow;
    public static int lastShadowW, lastShadowH;

    private static FloatBuffer shadowDepthDummy;
    private static FloatBuffer shadowCam;
    private static ByteBuffer shadowOut;
    private static ByteBuffer lightOut;
    private static FloatBuffer vpBuf;

    private static boolean shadowFailLogged;
    private static boolean sceneLogged;
    private static int lastLoggedVertices;
    private static boolean modelDiagDone;
    private static boolean nativeLogged;
    private static boolean failedOnce;

    private static int lastCamSig;
    private static int rtFrame;
    private static int lightLog;
    private static int depthLog;
    private static int worldGrace;

    private static byte[] neutral;
    private static byte[] neutralLight;
    private static byte[] rgbaBuf;
    private static byte[] lightBuf;
    private static Object lastWorld;

    private static long perfBuildNs, perfNativeNs;
    private static int lastSlowLogFrame;
    private static boolean lastAnyLight;
    /** 每个 pass 的结局：用于判断"阴影不跟着动"是否因为这一帧根本没跑。 */
    private static final int R_NONE = 0, R_NO_CONTENT = 1, R_SAME_CAM_SKIP = 2,
            R_EMPTY_SCENE = 3, R_NATIVE_FAIL = 4, R_RAN = 5;
    private static int lastOutcome = R_NONE;
    /** 自上次输出以来的各分支计数与移动帧数。 */
    private static final int[] outcomeCount = new int[6];
    private static int movingFrames;
    private static int sampledFrames;
    private static String lastDetail = "";
    private static int lastLoggedOutcome = -2;
    /** 自适应 AO：高于上限降样本，低于下限回升，带滞回避免抖动。 */
    private static final long AO_HIGH_NS = 9_000_000L;
    private static final long AO_LOW_NS = 5_500_000L;
    private static final int AO_LOW_SAMPLES = 4;
    private static int adaptiveAoSamples;
    private static int lastAdaptiveFrame;
    /** 当前实际生效的 AO 样本数，供 report 与日志使用。 */
    public static int effectiveAoSamples() {
        return adaptiveAoSamples > 0 ? adaptiveAoSamples : RtConfig.aoSamples;
    }

    private static String outcomeName(int o) {
        switch (o) {
            case R_NO_CONTENT: return "noContent";
            case R_SAME_CAM_SKIP: return "sameCamSkip";
            case R_EMPTY_SCENE: return "emptyScene";
            case R_NATIVE_FAIL: return "nativeFail";
            case R_RAN: return "ran";
            default: return "none";
        }
    }

    private static void adaptAoSamples() {
        if (!RtConfig.adaptiveAo || RtConfig.aoStrength <= 0) {
            adaptiveAoSamples = 0;
            return;
        }
        if (rtFrame - lastAdaptiveFrame < 120) return;   // 每 120 帧最多调整一次
        lastAdaptiveFrame = rtFrame;
        int base = RtConfig.aoSamples;
        if (lastNativeNs > AO_HIGH_NS && adaptiveAoSamples != AO_LOW_SAMPLES) {
            adaptiveAoSamples = AO_LOW_SAMPLES;
            System.out.println("[ActiniumRT] adaptiveAO: native=" + (lastNativeNs / 1000000)
                    + "ms -> samples=" + adaptiveAoSamples);
        } else if (lastNativeNs < AO_LOW_NS && adaptiveAoSamples == AO_LOW_SAMPLES
                && base > AO_LOW_SAMPLES) {
            adaptiveAoSamples = 0;   // 回到配置值
            System.out.println("[ActiniumRT] adaptiveAO: native=" + (lastNativeNs / 1000000)
                    + "ms -> samples=" + base);
        }
    }
    /** 最近一帧的场景构建与原生调用耗时（纳秒），不受 debugStats 影响。 */
    public static long lastBuildNs, lastNativeNs;
    /** rtSetLightGrid 的最近返回码与累计上传次数；-1 表示尚未调用。 */
    public static int lastGridUploadRc = -1;
    public static int gridUploads;
    private static int perfFrames;

    private RtPass() {}

    /** 每帧由 GUI 阶段（RenderGameOverlayEvent.Pre）调用一次。 */
    public static void renderShadowNow() {
        if (!RtConfig.enabled || !RtConfig.compositeDebug) return;
        // 与 Actinium 的调试栈对接（DEBUG 产物才有），正式环境是空操作：
        // JGDT 出时间轴，capture 出带过程值的日志。
        RtCapture.Scope capture = RtCapture.openPass(rtFrame);
        try (RtJgdt.Scope ignored = RtJgdt.zone("actrt.pass")) {
            renderShadowNowInner();
        } finally {
            if (capture != null) capture.close();
        }
    }

    private static void renderShadowNowInner() {
        if (!RtNative.isAvailable()) return;
        if (!RtCapability.nativeUsable()) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null || mc.player == null) return;
        if (mc.world != lastWorld) {
            lastWorld = mc.world;
            worldGrace = 30;
            lastShadow = null;
            LightComposite.reset();
            SceneGeometry.resetCache();
        }
        if (mc.currentScreen instanceof net.minecraft.client.gui.GuiDownloadTerrain) {
            worldGrace = Math.max(worldGrace, 10);
            return;
        }
        if (worldGrace > 0) {
            worldGrace--;
            return;
        }
        int w = mc.displayWidth, h = mc.displayHeight;
        if (w <= 0 || h <= 0) return;
        int d = Math.max(1, RtConfig.downscale);
        int hw = Math.max(1, w / d), hh = Math.max(1, h / d);
        int n = hw * hh;
        try {
            if (shadowOut == null || shadowOut.capacity() < n * 4) {
                shadowDepthDummy = BufferUtils.createFloatBuffer(n);
                shadowCam = BufferUtils.createFloatBuffer(24);
                shadowOut = BufferUtils.createByteBuffer(n * 4);
                lightOut = BufferUtils.createByteBuffer(n * 4);
            }
            shadowDepthDummy.clear(); // 填零：着色器自行追踪主射线
            float[] cam = SceneInput.camera(mc);
            if (!RtConfig.sunShadows) {
                cam[23] = 0.0f; // 关闭太阳/月亮阴影；AO 与点光源仍然工作
            }
            shadowCam.clear();
            shadowCam.put(cam);
            shadowCam.flip();
            int camSig = 1;
            for (int i = 0; i < 19; i++) camSig = camSig * 31 + Float.floatToIntBits(cam[i]);
            boolean sameCam = camSig == lastCamSig;
            lastCamSig = camSig;
            rtFrame++;
            if (vpBuf == null) vpBuf = BufferUtils.createFloatBuffer(16);
            vpBuf.clear();
            vpBuf.put(SceneInput.lastVP);
            vpBuf.flip();
            // 光源枚举只读缓存与手持物品，开销小；放在跳过判定之前，既能尽早退出，
            // 又不会像之前那样把光源检测本身也挡在 return 之后。
            SceneLights.build(mc.player, mc.getRenderPartialTicks());
            lastAnyLight = RtConfig.dynamicLights && RtConfig.lightStrength > 0
                    && SceneLights.count > 0;
            if (cam[23] <= 0.001f && RtConfig.aoStrength <= 0 && !lastAnyLight) {
                lastOutcome = R_NO_CONTENT;
                if (lastShadow != neutral || lastShadowW != hw || lastShadowH != hh) {
                    if (neutral == null || neutral.length != n * 4) neutral = new byte[n * 4];
                    Arrays.fill(neutral, (byte) 255);
                    lastShadow = neutral;
                    lastShadowW = hw;
                    lastShadowH = hh;
                }
                queueEmptyLight(hw, hh);
                return;
            }
            // 相机静止时每隔一帧追踪一次，其余帧复用上一张贴图
            if (sameCam && (rtFrame & 1) == 1) { lastOutcome = R_SAME_CAM_SKIP; return; }
            int rc;
            {
                long t0 = System.nanoTime();
                FloatBuffer verts;
                try (RtJgdt.Scope ignored2 = RtJgdt.zone("actrt.build")) {
                    verts = SceneGeometry.build(mc);
                }
                long t1 = System.nanoTime();
                // 只在规模明显变化时打印：一次性打印会让日志长期停在首帧的数字上，
                // 与后来的配置（例如改过阴影半径）对不上。
                if (!sceneLogged || Math.abs(SceneGeometry.vertexCount - lastLoggedVertices)
                        > Math.max(2048, lastLoggedVertices / 5)) {
                    sceneLogged = true;
                    lastLoggedVertices = SceneGeometry.vertexCount;
                    System.out.println("[ActiniumRT] scene(models): vertices=" + SceneGeometry.vertexCount
                            + " thirdPerson=" + mc.gameSettings.thirdPersonView
                            + " radius=" + RtConfig.shadowRadius);
                }
                if (SceneGeometry.vertexCount <= 0) { lastOutcome = R_EMPTY_SCENE; return; }
                // 光照网格只在静态几何重建后变化，单独上传一次。
                if (SceneGeometry.takeLightGridDirty()) {
                    FloatBuffer grid = SceneGeometry.lightGrid();
                    if (grid != null) {
                        try {
                            lastGridUploadRc = RtNative.rtSetLightGrid(
                                    grid, SceneGeometry.lightGridCellCount() + 8);
                            gridUploads++;
                            RtJgdt.mark("actrt.gridUpload");
                            if (lastGridUploadRc != 0) SceneGeometry.markLightGridDirty();
                        } catch (Throwable t) {
                            // 旧版 .so 没有该符号：保持原有行为，下次构建再试。
                            SceneGeometry.markLightGridDirty();
                        }
                    }
                }
                shadowOut.clear();
                lightOut.clear();
                rc = RtNative.rtShadowWorldTri(hw, hh, shadowDepthDummy, verts,
                        SceneGeometry.vertexCount, SceneGeometry.transVertices,
                        SceneGeometry.transVertexCount, SceneGeometry.dynVertices,
                        SceneGeometry.dynVertexCount, SceneGeometry.shadowVertices,
                        SceneGeometry.shadowVertexCount, RtConfig.aoStrength,
                        effectiveAoSamples() | (RtConfig.lightShadows ? 0x100 : 0)
                                | (mc.gameSettings.thirdPersonView != 0 ? 0x200 : 0),
                        vpBuf, shadowCam, shadowOut, SceneLights.buffer(), SceneLights.count,
                        lightOut, SceneGeometry.staticRevision());
                lastOutcome = R_RAN;
                long t2 = System.nanoTime();
                lastDetail = SceneGeometry.lightGridCellCount() > 0
                        ? ("grid=" + SceneGeometry.lightGridCellCount() + " rev=" + SceneGeometry.staticRevision())
                        : "grid=none";
                outcomeCount[lastOutcome]++;
                sampledFrames++;
                if (!sameCam) movingFrames++;
                if (sampledFrames >= 120) {
                    StringBuilder sb = new StringBuilder("[ActiniumRT] pass 120f: ran=")
                            .append(outcomeCount[R_RAN])
                            .append(" skip=").append(outcomeCount[R_SAME_CAM_SKIP])
                            .append(" empty=").append(outcomeCount[R_EMPTY_SCENE])
                            .append(" fail=").append(outcomeCount[R_NATIVE_FAIL])
                            .append(" noContent=").append(outcomeCount[R_NO_CONTENT])
                            .append(" moving=").append(movingFrames)
                            .append(" nativeMs=").append(lastNativeNs / 1000000L)
                            .append(" ").append(lastDetail);
                    System.out.println(sb);
                    java.util.Arrays.fill(outcomeCount, 0);
                    sampledFrames = 0; movingFrames = 0;
                }
                lastBuildNs = t1 - t0;
                lastNativeNs = t2 - t1;
                adaptAoSamples();
                // 原生耗时明显偏高时隔一段时间提示一次，不必开 debugStats 才能发现回归。
                if (lastNativeNs > 8_000_000L && (rtFrame - lastSlowLogFrame) > 300) {
                    lastSlowLogFrame = rtFrame;
                    System.out.println(String.format(java.util.Locale.US,
                            "[ActiniumRT] slow native frame: native=%.2fms build=%.2fms %dx%d"
                                    + " ao=%d sun=%s samples=%d",
                            lastNativeNs / 1e6, lastBuildNs / 1e6, hw, hh,
                            RtConfig.aoSamples, RtConfig.sunShadows, RtConfig.samples));
                }
                if (RtConfig.debugStats) {
                    perfBuildNs += t1 - t0;
                    perfNativeNs += t2 - t1;
                    perfFrames++;
                    if (perfFrames >= 60) {
                        System.out.println("[ActiniumRT] perf: build="
                                + String.format("%.2f", perfBuildNs / 1e6 / perfFrames)
                                + "ms native=" + String.format("%.2f", perfNativeNs / 1e6 / perfFrames)
                                + "ms " + hw + "x" + hh);
                        perfBuildNs = 0;
                        perfNativeNs = 0;
                        perfFrames = 0;
                    }
                }
            }
            if (rc != 0) {
                if (!shadowFailLogged) {
                    shadowFailLogged = true;
                    System.out.println("[ActiniumRT] rtShadowWorld rc=" + rc);
                }
                RtCapability.reportNativeRc(rc);
                return;
            }
            if (rgbaBuf == null || rgbaBuf.length != n * 4) rgbaBuf = new byte[n * 4];
            byte[] rgba = rgbaBuf;
            shadowOut.get(rgba);
            if (lightOut != null) {
                if (lightBuf == null || lightBuf.length != n * 4) lightBuf = new byte[n * 4];
                byte[] lightRgba = lightBuf;
                lightOut.get(lightRgba);
                if (RtConfig.debugStats && (lightLog++ % 120) == 0) {
                    int max = 0, nz = 0;
                    for (int i = 0; i < n; i++) {
                        int v = Math.max(lightRgba[i * 4] & 0xFF,
                                Math.max(lightRgba[i * 4 + 1] & 0xFF, lightRgba[i * 4 + 2] & 0xFF));
                        if (v > max) max = v;
                        if (v > 8) nz++;
                    }
                    System.out.println("[ActiniumRT] light px: max=" + max + " lit=" + nz + "/" + n
                            + " lights=" + SceneLights.count);
                }
                LightComposite.queue(hw, hh, lightRgba);
            }
            lastShadow = rgba;
            lastShadowW = hw;
            lastShadowH = hh;
            if (!nativeLogged) {
                nativeLogged = true;
                System.out.println("[ActiniumRT] primary-ray shadow active " + hw + "x" + hh
                        + " cam=" + SceneInput.matrixSource);
            }
        } catch (Throwable t) {
            once("renderShadowNow failed: " + t);
        } finally {
            RtJgdt.plot("actrt.buildUs", lastBuildNs / 1000L);
            RtJgdt.plot("actrt.nativeUs", lastNativeNs / 1000L);
            RtJgdt.plot("actrt.frameUs", (lastBuildNs + lastNativeNs) / 1000L);
            RtJgdt.plot("actrt.vertices", SceneGeometry.vertexCount);
            RtJgdt.plot("actrt.lights", SceneLights.count);
            RtJgdt.plot("actrt.gridCells", SceneGeometry.lightGridCellCount());
            // 原生侧拆分：dispatch 与回读各占多少，只有原生知道
            try {
                long t = RtNative.rtTimings();
                if (t != 0) {
                    RtJgdt.plot("actrt.dispatchUs", (t >>> 32) & 0xFFFF_FFFFL);
                    RtJgdt.plot("actrt.readbackUs", t & 0xFFFF_FFFFL);
                }
            } catch (Throwable ignored) {
                // 旧版 .so 没有该符号
            }
            long dispatchUs = 0, readbackUs = 0;
            try {
                long t = RtNative.rtTimings();
                if (t != 0) {
                    dispatchUs = (t >>> 32) & 0xFFFF_FFFFL;
                    readbackUs = t & 0xFFFF_FFFFL;
                }
            } catch (Throwable ignored) {
            }
            RtCapture.emit(lastBuildNs / 1000L, lastNativeNs / 1000L, dispatchUs, readbackUs,
                    SceneGeometry.vertexCount, SceneLights.count);
        }
    }

    /** 清空加性光照贴图，避免残留光晕固定在屏幕上。 */
    /** 一帧的规模与耗时摘要，供 /actrt report 使用。 */
    public static String frameSummary() {
        return String.format(java.util.Locale.US,
                "buildMs=%.2f nativeMs=%.2f shadowTex=%dx%d frame=%d",
                lastBuildNs / 1e6, lastNativeNs / 1e6,
                lastShadowW, lastShadowH, rtFrame);
    }

    private static void queueEmptyLight(int hw, int hh) {
        int n = hw * hh;
        if (neutralLight == null || neutralLight.length != n * 4) neutralLight = new byte[n * 4];
        java.util.Arrays.fill(neutralLight, (byte) 0);
        for (int i = 3; i < neutralLight.length; i += 4) neutralLight[i] = (byte) 255;
        LightComposite.queue(hw, hh, neutralLight);
    }

    private static void once(String msg) {
        if (failedOnce) return;
        failedOnce = true;
        LOG.warn(msg);
        System.out.println("[ActiniumRT] " + msg);
    }
}
