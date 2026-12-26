package actrt;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.Level;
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
 * 相机移动超过 8 格或超过 15 秒才重建，避免每帧扫描 26 万格造成卡顿。
 */
public final class VoxelWorld {
    private static final int DIM = 64;
    private static final int HEADER = 6;
    private static final int BUFFER_ID = 4242;
    private static final int BYTES = (HEADER + DIM * DIM * DIM) * 4;
    private static final ByteBuffer DATA = ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);

    private static boolean built;
    private static int lastCx, lastCy, lastCz;
    private static int originX, originY, originZ;
    private static long lastBuildMs;
    private static int bufferId;
    private static boolean createFailed;
    private static boolean dirty;
    private static int hotChanges;
    private static Level lastLevel;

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
            boolean moved = Math.abs(cx - lastCx) > 8 || Math.abs(cy - lastCy) > 8 || Math.abs(cz - lastCz) > 8;
            if (built && level == lastLevel && !moved && now - lastBuildMs < 15000) {
                // 相机未移动：把期间发生的方块变化（ClientLevelMixin 标记）上传到 GPU
                if (dirty) upload(false);
                return;
            }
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
        originX = ox; originY = oy; originZ = oz;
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
        built = true;
        lastCx = cx; lastCy = cy; lastCz = cz;
        lastLevel = level;
        lastBuildMs = System.currentTimeMillis();
        dirty = false;
        hotChanges = 0;
        if (upload(true)) {
            Actrt.LOGGER.info("[actrt] 体素网格重建 实心={} 原点=({},{},{}) 耗时={}ms",
                    solid, ox, oy, oz, (System.nanoTime() - t0) / 1_000_000L);
        }
    }

    /** 上传当前 DATA 到 GPU。返回是否成功。 */
    private static boolean upload(boolean full) {
        int rc = NativeBridge.uploadBuffer(BUFFER_ID, DATA, BYTES);
        if (rc != 0) {
            Actrt.LOGGER.warn("[actrt] 体素缓冲上传失败 rc={}", rc);
            return false;
        }
        if (!full) {
            Actrt.LOGGER.info("[actrt] 体素热更新 变更={} 格", hotChanges);
            hotChanges = 0;
        }
        dirty = false;
        return true;
    }

    /**
     * 方块变化时立即更新 Java 缓冲里的对应体素，等下一个 tick 上传 GPU。
     * 由 ClientLevelMixin 在 setBlock / setServerVerifiedBlockState 后调用。
     */
    public static void onBlockChanged(BlockPos pos, BlockState state) {
        if (!built || bufferId == 0 || state == null) return;
        int x = pos.getX() - originX;
        int y = pos.getY() - originY;
        int z = pos.getZ() - originZ;
        if (x < 0 || y < 0 || z < 0 || x >= DIM || y >= DIM || z >= DIM) return;
        int v = (!state.isAir() && state.isSolidRender()) ? 1 : 0;
        int idx = HEADER + (z * DIM + y) * DIM + x;
        IntBuffer ib = DATA.asIntBuffer();
        if (ib.get(idx) != v) {
            ib.put(idx, v);
            dirty = true;
            hotChanges++;
        }
    }

    /** 0 表示还没有缓冲。 */
    public static int bufferId() { return bufferId; }
}
