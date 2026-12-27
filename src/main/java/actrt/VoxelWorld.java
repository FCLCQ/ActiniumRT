package actrt;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 以相机为中心的世界体素占用网格（64×64×64 格，1 格 = 1 方块），上传到框架的存储缓冲。
 *
 * 布局（uint32，小端）：
 *   [0..2] 原点 block 坐标；[3..5] 尺寸（固定 64）；
 *   [6..] 每格的值：0 = 空；1 = 完整方块（快速路径）；>=2 = 形状表索引 + 2。
 *
 * 形状表（第二个存储缓冲，float 小端，前 8 个 float 保留）：
 *   每项 49 个 float = 盒子数 + 最多 8 个 AABB（各 6 个 float，方块局部坐标 0..1）。
 *   这样台阶、楼梯、栅栏、雪层、植物等非完整方块也能按真实轮廓投影，
 *   而不是只把 isSolidRender() 的完整方块当作遮挡物。
 * 相机移动超过 8 格或超过 15 秒整张重建；方块变化通过 ClientLevelMixin 热更新（含相邻 6 格，
 * 因为栅栏/墙等的轮廓取决于邻居）。
 */
public final class VoxelWorld {
    private static final int DIM = 64;
    private static final int HEADER = 6;
    private static final int BUFFER_ID = 4242;
    private static final int BYTES = (HEADER + DIM * DIM * DIM) * 4;

    private static final int SHAPE_BUFFER_ID = 4243;
    private static final int SHAPE_BYTES = 1 << 20;
    private static final int SHAPE_OFFSET = 8;              // 前 8 个 float 保留（与着色器一致）
    private static final int MAX_BOXES = 8;
    private static final int SHAPE_STRIDE = 1 + MAX_BOXES * 6; // 盒子数 + 8*6 = 49
    private static final int MAX_SHAPES = (SHAPE_BYTES / 4 - SHAPE_OFFSET) / SHAPE_STRIDE;

    private static final ByteBuffer DATA = ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final ByteBuffer SHAPE_DATA = ByteBuffer.allocateDirect(SHAPE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final Map<String, Integer> SHAPES = new HashMap<>();

    private static boolean built;
    private static int lastCx, lastCy, lastCz;
    private static int originX, originY, originZ;
    private static long lastBuildMs;
    private static int bufferId;
    private static int shapeBufferId;
    private static int shapeCount;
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

    private static boolean ensureBuffers() {
        if (createFailed) return false;
        if (bufferId == 0) {
            int rc = NativeBridge.createBuffer(BUFFER_ID, BYTES);
            if (rc != 0) {
                createFailed = true;
                Actrt.LOGGER.warn("[actrt] 体素缓冲创建失败 rc={}", rc);
                return false;
            }
            bufferId = BUFFER_ID;
        }
        if (shapeBufferId == 0) {
            int rc = NativeBridge.createBuffer(SHAPE_BUFFER_ID, SHAPE_BYTES);
            if (rc == 0) shapeBufferId = SHAPE_BUFFER_ID;
            else Actrt.LOGGER.warn("[actrt] 形状缓冲创建失败 rc={}，非完整方块回退为完整方块", rc);
        }
        return true;
    }

    private static void rebuild(ClientLevel level, int cx, int cy, int cz) {
        if (createFailed) return;
        long t0 = System.nanoTime();
        if (!ensureBuffers()) return;
        int ox = cx - DIM / 2;
        int oy = cy - DIM / 2;
        int oz = cz - DIM / 2;
        originX = ox; originY = oy; originZ = oz;
        SHAPES.clear();
        shapeCount = 0;
        IntBuffer ib = DATA.asIntBuffer();
        ib.put(0, ox);
        ib.put(1, oy);
        ib.put(2, oz);
        ib.put(3, DIM);
        ib.put(4, DIM);
        ib.put(5, DIM);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int full = 0, partial = 0;
        int idx = HEADER;
        for (int z = 0; z < DIM; z++) {
            for (int y = 0; y < DIM; y++) {
                for (int x = 0; x < DIM; x++) {
                    pos.set(ox + x, oy + y, oz + z);
                    BlockState st = level.getBlockState(pos);
                    int v = encode(level, st, pos);
                    if (v == 1) full++;
                    else if (v > 1) partial++;
                    ib.put(idx++, v);
                }
            }
        }
        built = true;
        lastCx = cx; lastCy = cy; lastCz = cz;
        lastLevel = level;
        lastBuildMs = System.currentTimeMillis();
        dirty = false;
        hotChanges = 0;
        if (upload(true)) {
            Actrt.LOGGER.info("[actrt] 体素网格重建 占格={} 完整方块={} 非完整={} 形状数={} 原点=({},{},{}) 耗时={}ms",
                    full + partial, full, partial, shapeCount, ox, oy, oz, (System.nanoTime() - t0) / 1_000_000L);
        }
    }

    /** 把一个方块状态编码成占用格的值：0 空，1 完整方块，>=2 形状表索引+2。 */
    private static int encode(Level level, BlockState st, BlockPos pos) {
        if (st == null || st.isAir()) return 0;
        if (st.isSolidRender()) return 1;
        if (shapeBufferId == 0) return st.isSolid() ? 1 : 0; // 形状缓冲不可用时的保守回退
        VoxelShape shape = st.getShape(level, pos);
        if (shape == null || shape.isEmpty()) return 0;
        List<AABB> boxes = shape.toAabbs();
        if (boxes.isEmpty()) return 0;
        // 量化到 1/16 方块，保证同一类方块形状共用一条记录
        int[] q = new int[MAX_BOXES * 6];
        int cnt = 0;
        for (int i = 0; i < boxes.size() && cnt < MAX_BOXES; i++) {
            AABB b = boxes.get(i);
            int x0 = q16(b.minX), y0 = q16(b.minY), z0 = q16(b.minZ);
            int x1 = q16(b.maxX), y1 = q16(b.maxY), z1 = q16(b.maxZ);
            if (x0 >= x1 || y0 >= y1 || z0 >= z1) continue;
            int o = cnt * 6;
            q[o] = x0; q[o + 1] = y0; q[o + 2] = z0;
            q[o + 3] = x1; q[o + 4] = y1; q[o + 5] = z1;
            cnt++;
        }
        if (cnt == 0) return 0;
        StringBuilder key = new StringBuilder(64);
        key.append(cnt);
        for (int i = 0; i < cnt * 6; i++) key.append(',').append(q[i]);
        String k = key.toString();
        Integer idx = SHAPES.get(k);
        if (idx == null) {
            if (shapeCount >= MAX_SHAPES) return 1; // 表满的安全回退
            idx = shapeCount++;
            SHAPES.put(k, idx);
            FloatBuffer fb = SHAPE_DATA.asFloatBuffer();
            int base = SHAPE_OFFSET + idx * SHAPE_STRIDE;
            fb.put(base, (float) cnt);
            for (int i = 0; i < cnt * 6; i++) fb.put(base + 1 + i, q[i] / 16.0f);
        }
        return idx + 2;
    }

    private static int q16(double v) {
        int i = (int) Math.round(v * 16.0);
        return i < 0 ? 0 : (i > 16 ? 16 : i);
    }

    /** 上传当前 DATA / SHAPE_DATA 到 GPU。返回是否成功。 */
    private static boolean upload(boolean full) {
        int rc = NativeBridge.uploadBuffer(BUFFER_ID, DATA, BYTES);
        if (rc != 0) {
            Actrt.LOGGER.warn("[actrt] 体素缓冲上传失败 rc={}", rc);
            return false;
        }
        if (shapeBufferId != 0 && shapeCount > 0) {
            int used = (SHAPE_OFFSET + shapeCount * SHAPE_STRIDE) * 4;
            int sr = NativeBridge.uploadBuffer(SHAPE_BUFFER_ID, SHAPE_DATA, used);
            if (sr != 0) {
                Actrt.LOGGER.warn("[actrt] 形状缓冲上传失败 rc={}", sr);
                return false;
            }
        }
        dirty = false;
        if (!full) {
            Actrt.LOGGER.info("[actrt] 体素热更新 变更={} 格 形状数={}", hotChanges, shapeCount);
            hotChanges = 0;
        }
        return true;
    }

    /**
     * 方块变化时立即更新 Java 缓冲里的对应体素（及 6 个邻居，栅栏/墙等形状依赖邻居），
     * 等下一个 tick 上传 GPU。由 ClientLevelMixin 在 setBlock / setServerVerifiedBlockState 后调用。
     */
    public static void onBlockChanged(BlockPos pos, BlockState state) {
        if (!built || bufferId == 0 || pos == null) return;
        Level level = Minecraft.getInstance().level;
        if (level == null) return;
        updateCell(level, pos);
        for (Direction d : Direction.values()) updateCell(level, pos.relative(d));
    }

    private static void updateCell(Level level, BlockPos pos) {
        int x = pos.getX() - originX;
        int y = pos.getY() - originY;
        int z = pos.getZ() - originZ;
        if (x < 0 || y < 0 || z < 0 || x >= DIM || y >= DIM || z >= DIM) return;
        BlockState st = level.getBlockState(pos);
        int v = encode(level, st, pos);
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
    /** 形状表缓冲；0 表示未创建。 */
    public static int shapeBufferId() { return shapeBufferId; }
}
