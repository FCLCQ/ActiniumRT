package com.example.actrt;

import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentString;
import net.minecraftforge.fml.common.Loader;

import fw.DepthAccess;
import fw.ProjectionInfo;

import java.io.File;
import java.io.PrintWriter;
import java.util.Collections;
import java.util.List;

/**
 * 客户端命令 {@code /actrt report}：把当前渲染状态写成 JSON，代替截图反馈。
 *
 * <p>报告包含环境判定、设备信息、配置、上一帧的耗时、场景规模、阴影与点光源缓冲区的数值统计、
 * Iris 深度纹理编号与原生返回值。这些都是数字或枚举，不依赖对画面的主观描述。
 */
public final class RtReportCommand extends CommandBase {

    public static final String NAME = "actrt";

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public String getUsage(ICommandSender sender) {
        return "/actrt report | /actrt geom | /actrt fw";
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 0;
    }

    @Override
    public boolean checkPermission(MinecraftServer server, ICommandSender sender) {
        return true;
    }

    @Override
    public List<String> getAliases() {
        return Collections.singletonList("actrtreport");
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender,
                                          String[] args, BlockPos pos) {
        return Collections.emptyList();
    }

    @Override
    public boolean isUsernameIndex(String[] args, int index) {
        return false;
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args)
            throws CommandException {
        if (args.length > 0 && "fw".equalsIgnoreCase(args[0])) {
            // 框架（fw.*）是本仓库的最高优先维护对象，这里做一次真实设备的冒烟测试：
            // 加载原生库、初始化设备、读回内置 pass 数量，不注册任何渲染事件。
            StringBuilder sb = new StringBuilder("框架: ");
            try {
                boolean loaded = fw.NativeBridge.ensureLoaded();
                sb.append("loaded=").append(loaded);
                if (loaded) {
                    int rc = fw.NativeBridge.init();
                    sb.append(" initRc=").append(rc);
                    if (rc == 0) {
                        sb.append(" passes=").append(fw.NativeBridge.passCount());
                        sb.append(" accel=").append(fw.NativeBridge.hasAccel())
                          .append(" rayQuery=").append(fw.NativeBridge.hasRayQuery());
                        sb.append(" live0=").append(fw.NativeBridge.liveHandles());
                        sb.append(" dev=").append(fw.NativeBridge.deviceInfo());
                        sb.append('\n').append(selfTest());
                    }
                } else {
                    sb.append(" err=").append(fw.NativeBridge.error());
                }
            } catch (Throwable t) {
                sb.append(" 失败: ").append(t);
            }
            sender.sendMessage(new TextComponentString(sb.toString()));
            System.out.println("[ActiniumRT] " + sb);
            return;
        }
        if (args.length > 0 && "geom".equalsIgnoreCase(args[0])) {
            // 统计准星所指方块在静态几何中的三角形与各面分布，用来判断是否缺面。
            net.minecraft.util.math.RayTraceResult hit =
                    net.minecraft.client.Minecraft.getMinecraft().objectMouseOver;
            if (hit == null || hit.getBlockPos() == null) {
                sender.sendMessage(new TextComponentString("准星没有指向方块"));
                return;
            }
            net.minecraft.util.math.BlockPos p = hit.getBlockPos();
            String line = "block=" + p + " " + SceneGeometry.countTrianglesInBlock(p.getX(), p.getY(), p.getZ());
            sender.sendMessage(new TextComponentString(line));
            System.out.println("[ActiniumRT] geom: " + line);
            return;
        }
        if (args.length == 0 || !"report".equalsIgnoreCase(args[0])) {
            sender.sendMessage(new TextComponentString("用法：" + getUsage(sender)));
            return;
        }
        try {
            File out = writeReport();
            sender.sendMessage(new TextComponentString("ActiniumRT 报告已写入 " + out.getAbsolutePath()));
            System.out.println("[ActiniumRT] report -> " + out.getAbsolutePath());
        } catch (Throwable t) {
            sender.sendMessage(new TextComponentString("报告写入失败：" + t));
        }
    }

    /** 生成报告文件并返回路径；内容为扁平 JSON，便于直接贴到 issue。 */
    public static File writeReport() throws Exception {
        File dir = Loader.instance().getConfigDir();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IllegalStateException("无法创建 " + dir);
        }
        File out = new File(dir, "actrt-report.json");
        StringBuilder b = new StringBuilder();
        b.append("{\n");
        field(b, "version", ActiniumRt.VERSION, true);
        field(b, "capability", RtCapability.summaryLine(), true);
        field(b, "device", RtCapability.deviceSummary(), true);
        field(b, "config", configSummary(), true);
        field(b, "scene", sceneSummary(), true);
        field(b, "frame", RtPass.frameSummary(), true);
        field(b, "shadowStats", bufferSummary(RtPass.lastShadow, RtPass.lastShadowW, RtPass.lastShadowH), true);
        field(b, "lightStats", LightComposite.lastStats(), true);
        field(b, "lights", SceneLights.describeFirst(), true);
        field(b, "depth", depthSummary(), true);
        field(b, "native", nativeSummary(), false);
        b.append("}\n");
        try (PrintWriter w = new PrintWriter(out, "UTF-8")) {
            w.print(b);
        }
        return out;
    }

    /**
     * 框架自检：缓冲上传、纹理上传、BLAS/TLAS 构建、描述符绑定各跑一次，
     * 用返回码说明每一步的结果。不依赖游戏世界，也不改动画面。
     */
    private static String selfTest() {
        StringBuilder r = new StringBuilder("自检: ");
        try {
            java.nio.ByteBuffer verts = java.nio.ByteBuffer.allocateDirect(3 * 12)
                    .order(java.nio.ByteOrder.nativeOrder());
            verts.putFloat(0, 0); verts.putFloat(4, 0); verts.putFloat(8, 1);
            verts.putFloat(12, 0); verts.putFloat(16, 0); verts.putFloat(20, 1);
            verts.putFloat(24, 1); verts.putFloat(28, 0); verts.putFloat(32, 1);
            r.append("buffer=").append(fw.NativeBridge.createBuffer(9001, 3 * 12));
            r.append(" upload=").append(fw.NativeBridge.uploadBuffer(9001, verts, 3 * 12));
            r.append(" bind=").append(fw.NativeBridge.bindBuffer(0, 9001));

            java.nio.ByteBuffer tex = java.nio.ByteBuffer.allocateDirect(2 * 2 * 4);
            r.append(" tex=").append(fw.NativeBridge.createTexture(9101, 2, 2, 0))
             .append('/').append(fw.NativeBridge.uploadTexture(9101, tex, 2 * 2 * 4))
             .append('/').append(fw.NativeBridge.bindTexture(9101));

            if (fw.NativeBridge.hasAccel() == 1) {
                r.append(" blas=").append(fw.NativeBridge.buildBlas(9201, 9001, 3));
                java.nio.ByteBuffer inst = java.nio.ByteBuffer.allocateDirect(13 * 4)
                        .order(java.nio.ByteOrder.nativeOrder());
                inst.putFloat(0, 9201);
                float[] ident = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0};
                for (int i = 0; i < 12; i++) inst.putFloat(4 + i * 4, ident[i]);
                r.append(" inst=").append(fw.NativeBridge.createBuffer(9002, 13 * 4))
                 .append('/').append(fw.NativeBridge.uploadBuffer(9002, inst, 13 * 4));
                r.append(" tlas=").append(fw.NativeBridge.buildTlas(9202, 9002, 1));
                r.append(" bindAs=").append(fw.NativeBridge.bindAccel(9202));
            }
            fw.NativeBridge.bindBuffer(0, 0);
            fw.NativeBridge.bindTexture(0);
            fw.NativeBridge.bindAccel(0);
            r.append(" live=").append(fw.NativeBridge.liveHandles());
        } catch (Throwable t) {
            r.append(" 异常: ").append(t);
        }
        System.out.println("[ActiniumRT] " + r);
        return r.toString();
    }

    private static void field(StringBuilder b, String key, String value, boolean comma) {
        b.append("  \"").append(key).append("\": \"").append(escape(value)).append('"');
        b.append(comma ? ",\n" : "\n");
    }

    private static String escape(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': b.append("\\\\"); break;
                case '"': b.append("\\\""); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.toString();
    }

    private static String configSummary() {
        return "enabled=" + RtConfig.enabled
                + " sunShadows=" + RtConfig.sunShadows
                + " strength=" + RtConfig.strengthPct
                + " samples=" + RtConfig.samples
                + " downscale=" + RtConfig.downscale
                + " radius=" + RtConfig.shadowRadius
                + " ao=" + RtConfig.aoStrength + "/" + RtConfig.aoSamples
                + " aoEffective=" + RtPass.effectiveAoSamples()
                + " adaptive=" + RtConfig.adaptiveAo
                + " plants=" + RtConfig.plantShadows
                + " player=" + RtConfig.playerShadow
                + " lights=" + RtConfig.dynamicLights + "/" + RtConfig.lightShadows
                + "/" + RtConfig.lightStrength
                + " depthMask=" + RtConfig.depthMask + "/" + RtConfig.depthTolerance
                + " upsample=" + RtConfig.depthUpsample
                + " cache=" + RtConfig.geometryCache
                + " debugStats=" + RtConfig.debugStats;
    }

    private static String sceneSummary() {
        return "vertices=" + SceneGeometry.vertexCount
                + " translucent=" + SceneGeometry.transVertexCount
                + " dynamic=" + SceneGeometry.dynVertexCount
                + " shadowOnly=" + SceneGeometry.shadowVertexCount
                + " staticRevision=" + SceneGeometry.staticRevision()
                + " gridCells=" + SceneGeometry.lightGridCellCount()
                + " matrixSource=" + SceneInput.matrixSource;
    }

    private static String nativeSummary() {
        return "available=" + RtNative.isAvailable()
                + " loadError=" + (RtNative.loadError() == null ? "-" : RtNative.loadError())
                + " gridUploadRc=" + RtPass.lastGridUploadRc
                + " gridUploads=" + RtPass.gridUploads;
    }

    private static String depthSummary() {
        return "irisDepthTexture=" + DepthAccess.irisDepthTexture()
                + " near=" + ProjectionInfo.near
                + " far=" + ProjectionInfo.far;
    }

    /** 可见度缓冲区的统计：均值、最小值、暗像素占比与直方图，用数字表达"影子多黑"。 */
    private static String bufferSummary(byte[] rgba, int w, int h) {
        if (rgba == null || w <= 0 || h <= 0) return "unavailable";
        int n = Math.min(rgba.length / 4, w * h);
        int[] hist = new int[8];
        long sum = 0;
        int min = 255, dark = 0;
        for (int i = 0; i < n; i++) {
            int v = rgba[i * 4] & 0xFF;
            sum += v;
            if (v < min) min = v;
            if (v < 128) dark++;
            hist[Math.min(7, v / 32)]++;
        }
        return String.format(java.util.Locale.US,
                "w=%d h=%d mean=%.1f min=%d darkPct=%.1f hist=%d/%d/%d/%d/%d/%d/%d/%d",
                w, h, sum / (double) n, min, dark * 100.0 / n,
                hist[0], hist[1], hist[2], hist[3], hist[4], hist[5], hist[6], hist[7]);
    }
}
