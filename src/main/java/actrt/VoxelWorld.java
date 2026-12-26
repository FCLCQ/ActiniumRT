package actrt;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

/**
 * 以相机为中心的世界体素占用网格（64×64×64，1 格 = 1 方块），上传到框架的存储缓冲。
 *
 * 布局（uint32，小端）：
 *   [0..2] 原点 block 坐标；[3..5] 尺寸（本版固定 64）；
 *   [6..] 体素，非 0 表示遮光（!isAir && isSolidRender）。
 *
 * 只用于光追/体积光的遮挡遍历（DDA），取代为世界几何逐个建 BLAS 的高成本路径。
 * 相机移动超过 8 格或超过 5 秒才重建，避免每帧扫描 26 万格造成卡顿。
 */
public final class VoxelWorld {
    private static final int DIM = 64;
    private static final int HEADER = 6;
    private static final int BUFFER_ID = 4242;
    private static final int BYTES = (HEADER + DIM * DIM * DIM) * 4;
    private static final ByteBuffer DATA = ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);

    private static boolean built;
    private static int lastCx, lastCy, lastCz;
    private static long lastBuildMs;
    private static int bufferId;
    private static boolean createFailed;

    private VoxelWorld() {}

    public static void tick() {
        if (!Actrt.isDeviceReady() || !NativeBridge.isAvailable()) return;
        try {
            Minecraft mc = Minecraft.getInstance();
            ClientLevel level = mc.level;
            if (level == null) { built = false; return; }
            Vec3 cam = mc.gameRenderer.mainCamera().position();
            int cx = (int) Math.floor(cam.x);
            int cy = (int) Math.floor(cam.y);
            int cz = (int) Math.floor(cam.z);
            long now = System.currentTimeMillis();
            if (built && Math.abs(cx - lastCx) <= 8 && Math.abs(cy - lastCy) <= 8
                    && Math.abs(cz - lastCz) <= 8 && now - lastBuildMs < 5000) return;
            rebuild(level, cx, cy, cz);
        } catch (Throwable t) {
            Actrt.LOGGER.warn("[actrt] 体素网格更新失败: {}", t.toString());
        }
    }

    private static void rebuild(ClientLevel level, int cx, int cy, int cz) {
        if (createFailed) return;
        long t0 = System.nanoTime();
        int ox = cx - DIM / 2;
        int oy = cy - DIM / 2;
        int oz = cz - DIM / 2;
        IntBuffer ib = DATA.asIntBuffer();
        ib.put(0, ox);
        ib.put(1, oy);
        ib.put(2, oz);
        ib.put(3, DIM);
        ib.put(4, DIM);
        ib.put(5, DIM);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int solid = 0;
        int idx = HEADER;
        for (int z = 0; z < DIM; z++) {
            for (int y = 0; y < DIM; y++) {
                for (int x = 0; x < DIM; x++) {
                    pos.set(ox + x, oy + y, oz + z);
                    BlockState st = level.getBlockState(pos);
                    boolean s = !st.isAir() && st.isSolidRender();
                    if (s) solid++;
                    ib.put(idx++, s ? 1 : 0);
                }
            }
        }
        if (bufferId == 0) {
            int rc = NativeBridge.createBuffer(BUFFER_ID, BYTES);
            if (rc != 0) { createFailed = true; Actrt.LOGGER.warn("[actrt] 体素缓冲创建失败 rc={}", rc); return; }
            bufferId = BUFFER_ID;
        }
        int rc = NativeBridge.uploadBuffer(BUFFER_ID, DATA, BYTES);
        if (rc != 0) { Actrt.LOGGER.warn("[actrt] 体素缓冲上传失败 rc={}", rc); return; }
        built = true;
        lastCx = cx; lastCy = cy; lastCz = cz;
        lastBuildMs = System.currentTimeMillis();
        Actrt.LOGGER.info("[actrt] 体素网格重建 实心={} 原点=({},{},{}) 耗时={}ms",
                solid, ox, oy, oz, (System.nanoTime() - t0) / 1_000_000L);
    }

    /** 0 表示还没有缓冲。 */
    public static int bufferId() { return bufferId; }
}
