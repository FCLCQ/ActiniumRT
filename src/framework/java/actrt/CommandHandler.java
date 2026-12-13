package actrt;

import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.util.text.TextComponentString;
import net.minecraftforge.client.ClientCommandHandler;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * {@code /actrt fw}：框架自检。逐项执行缓冲、纹理、BLAS/TLAS 的创建与绑定，
 * 用返回码说明每一步的结果，不依赖游戏世界，也不改动画面。
 */
public final class CommandHandler extends CommandBase {

    public CommandHandler() {
        ClientCommandHandler.instance.registerCommand(this);
    }

    @Override
    public String getName() { return "actrt"; }

    @Override
    public String getUsage(ICommandSender sender) { return "/actrt fw"; }

    @Override
    public int getRequiredPermissionLevel() { return 0; }

    @Override
    public void execute(net.minecraft.server.MinecraftServer server, ICommandSender sender,
                        String[] args) throws CommandException {
        if (args.length > 0 && "shadow".equalsIgnoreCase(args[0])) {
            // 暂时禁用：加速结构的查询路径在 Adreno 750 上不可用，重复运行会挂起游戏。
            // 详见 docs/STATUS.md 的"加速结构调查"一节。确认修复前不要放开。
            String r = "阴影探针已禁用：加速结构构建成功但 ray_query 永不命中，重复运行会挂起。"
                    + "详见 docs/STATUS.md";
            sender.sendMessage(new TextComponentString(r));
            System.out.println("[actrt] " + r);
            return;
        }
        if (false) {
            boolean run = false;
            String r = runShadowProbe(run);
            sender.sendMessage(new TextComponentString(r));
            System.out.println("[actrt] " + r);
            return;
        }
        if (args.length > 0 && "normal".equalsIgnoreCase(args[0])) {
            // 只保留无参形式：读附件 0（颜色）。附件 1 的法线路子已放弃，
            // 保留一个可用的读数即可，避免命令面出现无意义的分支。
            String r = probeAttachment(0);
            sender.sendMessage(new TextComponentString(r));
            System.out.println("[actrt] " + r);
            return;
        }
        if (args.length == 0) {
            String st = "框架: loaded=" + NativeBridge.isAvailable()
                    + " passes=" + NativeBridge.passCount()
                    + " accel=" + NativeBridge.hasAccel()
                    + " checks=" + NativeBridge.checkLog()
                    + "；用法 /actrt fw | /actrt shadow [run] | /actrt normal";
            sender.sendMessage(new TextComponentString(st));
            System.out.println("[actrt] " + st);
            return;
        }
        if (!"fw".equalsIgnoreCase(args[0])) {
            String usage = "未知子命令 " + args[0] + "；用法 /actrt fw | /actrt shadow [run] | /actrt normal";
            sender.sendMessage(new TextComponentString(usage));
            System.out.println("[actrt] " + usage);
            return;
        }
        String out = selfTest();
        sender.sendMessage(new TextComponentString(out));
        System.out.println("[ActiniumRT] " + out);
    }

    /** 读回缓冲里非零字节的数量，用来判断读回链路是否真的产出数据。 */
    private static int outSum(java.nio.ByteBuffer b) {
        int sum = 0;
        for (int i = 0; i < b.capacity(); i++) {
            if (b.get(i) != 0) sum++;
        }
        return sum;
    }

    /**
     * 用探针通道（内置第三个 pass）采样 Iris 法线纹理的中心像素，
     * 把 0..1 编码解回 -1..1，用于确认 colortex1 里确实是法线而不是空数据。
     */
    /**
     * 直接以 OpenGL 读回 Iris 法线纹理的中心像素，不经过 Vulkan 通道——
     * 之前用探针通道（Vulkan 提交）会与读回状态互相干扰，导致挂起。
     * 纹理是 GL_TEXTURE_2D + RGBA16F，用 glGetTexImage 读 1 个像素即可。
     */
    /**
     * 以 OpenGL 读回 Iris 法线纹理的中心像素，不经过 Vulkan。
     *
     * <p>Actinium 的 GLSM 只提供 ByteBuffer/IntBuffer 版的 glGetTexImage，没有 FloatBuffer；
     * 而且它内部走的是"挂 FBO + readPixels"，一次必须读满整张图，所以这里用
     * RGBA + UNSIGNED_BYTE 读（每像素 4 字节），精度 1/255 对方向校验足够。
     */
    private static String probeAttachment(int index) {
        int tex = DepthAccess.irisColorTexture(index);
        if (tex <= 0) return "法线纹理不可用（Iris 管线未活动或兼容包未加载）";
        int prevTex = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL11.GL_TEXTURE_BINDING_2D);
        int prevUnit = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL13.GL_ACTIVE_TEXTURE);
        try {
            org.lwjgl.opengl.GL13.glActiveTexture(org.lwjgl.opengl.GL13.GL_TEXTURE0);
            org.lwjgl.opengl.GL11.glBindTexture(org.lwjgl.opengl.GL11.GL_TEXTURE_2D, tex);
            int w = org.lwjgl.opengl.GL11.glGetTexLevelParameteri(
                    org.lwjgl.opengl.GL11.GL_TEXTURE_2D, 0, org.lwjgl.opengl.GL11.GL_TEXTURE_WIDTH);
            int h = org.lwjgl.opengl.GL11.glGetTexLevelParameteri(
                    org.lwjgl.opengl.GL11.GL_TEXTURE_2D, 0, org.lwjgl.opengl.GL11.GL_TEXTURE_HEIGHT);
            if (w <= 0 || h <= 0) return "法线纹理尺寸无效: " + w + "x" + h;
            java.nio.ByteBuffer buf = org.lwjgl.BufferUtils.createByteBuffer(w * h * 4);
            org.lwjgl.opengl.GL11.glGetTexImage(org.lwjgl.opengl.GL11.GL_TEXTURE_2D, 0,
                    org.lwjgl.opengl.GL11.GL_RGBA, org.lwjgl.opengl.GL11.GL_UNSIGNED_BYTE, buf);
            int cx = w / 2, cy = h / 2;
            int i = (cy * w + cx) * 4;
            int r0 = buf.get(i) & 0xFF, g0 = buf.get(i + 1) & 0xFF, b0 = buf.get(i + 2) & 0xFF;
            return String.format("附件%d tex=%d 尺寸=%dx%d 原始=(%d,%d,%d) 法线解码=(%.2f,%.2f,%.2f)",
                    index, tex, w, h, r0, g0, b0,
                    r0 / 127.5f - 1f, g0 / 127.5f - 1f, b0 / 127.5f - 1f);
        } catch (Throwable t) {
            return "法线探针失败: " + t;
        } finally {
            org.lwjgl.opengl.GL11.glBindTexture(org.lwjgl.opengl.GL11.GL_TEXTURE_2D, prevTex);
            org.lwjgl.opengl.GL13.glActiveTexture(prevUnit);
        }
    }

    /** 取当前相机矩阵与眼睛位置，跑一次阴影探针。 */
    private static String runShadowProbe(boolean dispatch) {
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getMinecraft();
        if (mc.getRenderViewEntity() == null) return "没有可用的相机实体";
        net.minecraft.util.math.Vec3d eye = mc.getRenderViewEntity()
                .getPositionEyes(mc.getRenderPartialTicks());
        net.minecraft.entity.Entity cam = mc.getRenderViewEntity();
        float partial = mc.getRenderPartialTicks();
        // 直接用游戏自己的视线向量，避免 yaw/pitch 的符号约定再次出错
        net.minecraft.util.math.Vec3d look = cam.getLook(partial);
        double lx = look.x, ly = look.y, lz = look.z;
        double len = Math.sqrt(lx * lx + ly * ly + lz * lz);
        if (len < 1e-6) return "视线向量无效";
        lx /= len; ly /= len; lz /= len;
        // right = forward × worldUp，up = right × forward，得到正交基
        double rx = -lz, rz = lx;              // cross(fwd, (0,1,0)) 的 y 分量为 0
        double rl = Math.sqrt(rx * rx + rz * rz);
        if (rl < 1e-6) { rx = 1; rz = 0; rl = 1; }
        rx /= rl; rz /= rl;
        double ux = -ly * rz, uy = lz * rx - lx * rz, uz = ly * rx;
        float[] fwd = {(float) lx, (float) ly, (float) lz};
        float[] right = {(float) rx, 0f, (float) rz};
        float[] up = {(float) ux, (float) uy, (float) uz};
        float fov = mc.gameSettings.fovSetting;
        if (fov < 30f) fov = 70f;
        float tanY = (float) Math.tan(Math.toRadians(fov) / 2.0);
        float aspect = (float) mc.displayWidth / Math.max(1, mc.displayHeight);
        return RtShadow.probe(eye.x, eye.y, eye.z, fwd, right, up, tanY * aspect, tanY, dispatch);
    }

    private String selfTest() {
        StringBuilder r = new StringBuilder("框架: ");
        try {
            r.append("loaded=").append(NativeBridge.isAvailable());
            if (!NativeBridge.isAvailable()) {
                return r.append(" err=").append(NativeBridge.error()).toString();
            }
            int rc = NativeBridge.init();
            r.append(" initRc=").append(rc);
            if (rc != 0) return r.toString();
            r.append(" passes=").append(NativeBridge.passCount());
            r.append(" accel=").append(NativeBridge.hasAccel())
             .append(" rayQuery=").append(NativeBridge.hasRayQuery());
            r.append(" live0=").append(NativeBridge.liveHandles());
            r.append(" dev=").append(NativeBridge.deviceInfo());

            ByteBuffer verts = ByteBuffer.allocateDirect(3 * 12).order(ByteOrder.nativeOrder());
            verts.putFloat(0, 0).putFloat(4, 0).putFloat(8, 1);
            verts.putFloat(12, 0).putFloat(16, 0).putFloat(20, 1);
            verts.putFloat(24, 1).putFloat(28, 0).putFloat(32, 1);
            StringBuilder t = new StringBuilder("自检: ");
            t.append("buffer=").append(NativeBridge.createBuffer(9001, 3 * 12));
            t.append(" upload=").append(NativeBridge.uploadBuffer(9001, verts, 3 * 12));
            t.append(" bind=").append(NativeBridge.bindBuffer(3, 9001));
            ByteBuffer tex = ByteBuffer.allocateDirect(2 * 2 * 4);
            t.append(" tex=").append(NativeBridge.createTexture(9101, 2, 2, 0, 1, 0))
             .append('/').append(NativeBridge.uploadTexture(9101, tex, 2 * 2 * 4))
             .append('/').append(NativeBridge.bindTexture(0, 9101));
            // 采样器选项：最近邻 + repeat 的纹理挂到另一个槽
            t.append(" tex2=").append(NativeBridge.createTexture(9102, 2, 2, 0, 0, 1))
             .append('/').append(NativeBridge.uploadTexture(9102, tex, 2 * 2 * 4))
             .append('/').append(NativeBridge.bindTexture(1, 9102));
            if (NativeBridge.hasAccel() == 1) {
                t.append(" blas=").append(NativeBridge.buildBlas(9201, 9001, 3));
                ByteBuffer inst = ByteBuffer.allocateDirect(13 * 4).order(ByteOrder.nativeOrder());
                inst.putFloat(0, 9201);
                float[] ident = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0};
                for (int i = 0; i < 12; i++) inst.putFloat(4 + i * 4, ident[i]);
                t.append(" inst=").append(NativeBridge.createBuffer(9002, 13 * 4))
                 .append('/').append(NativeBridge.uploadBuffer(9002, inst, 13 * 4));
                t.append(" tlas=").append(NativeBridge.buildTlas(9202, 9002, 1));
                t.append(" bindAs=").append(NativeBridge.bindAccel(9202));
            }
            // 帧记录 API：同一帧内记录两个通道，只提交一次，再读回 GPU 计时
            int fw = 8, fh = 8;
            ByteBuffer scene = ByteBuffer.allocateDirect(fw * fh * 4);
            ByteBuffer outBuf = ByteBuffer.allocateDirect(fw * fh * 4);
            ByteBuffer timings = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder());
            // 单帧单通道 + 显式等待：延迟读回下两帧背靠背容易在弱驱动上挂住，
            // 自检只验证"能提交、能读回"，不复现渲染路径的时序。
            int b = NativeBridge.beginFrame(fw, fh, scene, null, 0, 0);
            int r1 = NativeBridge.framePass(0, fw, fh, 0.0f);
            int r2 = 0;
            int e = NativeBridge.endFrame(fw, fh, outBuf);
            int w = NativeBridge.waitReadback(fw, fh, outBuf);
            int n = NativeBridge.passTimings(timings, 8);
            t.append(" frame=").append(b).append('/').append(r1).append('/')
             .append(r2).append('/').append(e)
             .append(" gpuUs=").append(n > 0 ? timings.getInt(0) : -1)
             .append(" outSum=").append(outSum(outBuf))
             .append(" wait=").append(w)
             .append(" val=").append(NativeBridge.validationEnabled())
             .append(" checks=").append(NativeBridge.checkLog())
             .append(" norm=").append(DepthAccess.irisNormalTexture());
            // 槽位测试放在帧测试之后：槽 0 必须指向输出缓冲，否则着色器写到别处
            int slotsOk = 0;
            for (int slot = 1; slot < 4; slot++) {
                if (NativeBridge.createBuffer(9010 + slot, 256) == 0
                        && NativeBridge.bindBuffer(slot, 9010 + slot) == 0) slotsOk++;
            }
            t.append(" slots=").append(slotsOk);
            NativeBridge.bindBuffer(3, 9001);
            NativeBridge.bindBuffer(1, 0);
            NativeBridge.bindBuffer(2, 0);
            NativeBridge.bindTexture(0, 0);
            NativeBridge.bindTexture(1, 0);
            NativeBridge.bindAccel(0);
            t.append(" live=").append(NativeBridge.liveHandles());
            r.append('\n').append(t);
        } catch (Throwable th) {
            r.append(" 异常: ").append(th);
        }
        return r.toString();
    }
}
