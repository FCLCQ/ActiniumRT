package actrt;

import com.mojang.blaze3d.vertex.QuadInstance;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 真实模型网格的光追世界几何。
 *
 * 用游戏自己的区块模型管线（BlockStateModelSet + ModelBlockRenderer.tesselateBlock）把相机附近
 * 16×16×16 方块段重新生成四边形，顶点三角化后上传为顶点缓冲，每段建一个 BLAS；
 * 再用这些 BLAS 建一个 TLAS（每个实例平移到该段的世界坐标）。
 * 这样遮挡形状来自方块的实际渲染模型（台阶、楼梯、栅栏、雪层、植物/冰晶等），
 * 而不是碰撞箱或轮廓箱；着色器用 ray_query 向太阳发射阴影射线查询 TLAS。
 *
 * 段窗口 5×5×3（水平 ±2 段 = ±32 格，垂直 ±1 段），窗口跟随相机所在段移动；
 * 已有段缓存复用，只有新进入窗口的段和方块变化影响的段（含边界处相邻段）才重建。
 * 每 tick 最多建 3 个新段/约 8ms，避免一次性卡顿；BLAS/TLAS 的 id 按槽位固定分配，
 * 槽位被回收后再分配给新段时 buildBlas/buildTlas 会替换旧对象，不会泄漏。
 */
public final class WorldGeometry {
    private static final int SEC = 16;
    private static final int RX = 2, RY = 1, RZ = 2;
    private static final int WINDOW = (RX * 2 + 1) * (RY * 2 + 1) * (RZ * 2 + 1); // 75
    private static final int MAX_SLOTS = 96;

    private static final int VBUF_BASE = 7000;
    private static final int BLAS_BASE = 8000;
    private static final int INST_BUF = 9000;
    private static final int TLAS = 9100;
    private static final int INST_BYTES = 13 * 4 * MAX_SLOTS;

    private static final ByteBuffer INST_DATA = ByteBuffer.allocateDirect(INST_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final Collector COLLECTOR = new Collector();
    private static final Deque<Integer> FREE_SLOTS = new ArrayDeque<>();
    private static final Map<Key, Integer> ACTIVE = new HashMap<>();
    private static final Set<Key> NEEDED = new HashSet<>();
    private static final LinkedHashSet<Key> PENDING = new LinkedHashSet<>();
    private static final LinkedHashSet<Key> DIRTY = new LinkedHashSet<>();

    private static final int[] SLOT_SX = new int[MAX_SLOTS];
    private static final int[] SLOT_SY = new int[MAX_SLOTS];
    private static final int[] SLOT_SZ = new int[MAX_SLOTS];
    private static final boolean[] SLOT_VALID = new boolean[MAX_SLOTS];
    private static final int[] SLOT_VERTICES = new int[MAX_SLOTS];

    private static boolean initialized;
    private static boolean instBufReady;
    private static boolean tlasReady;
    private static boolean tlasDirty;
    private static int tlasInstances;
    private static int lastCsX = Integer.MIN_VALUE, lastCsY, lastCsZ;
    private static Level lastLevel;
    private static BlockStateModelSet lastModelSet;
    private static ModelBlockRenderer renderer;
    private static long lastWarnMs;
    private static int builtSections;
    private static int totalVertices;

    private WorldGeometry() {}

    public static void tick() {
        if (!Actrt.isDeviceReady() || !NativeBridge.isAvailable()) return;
        try {
            Minecraft mc = Minecraft.getInstance();
            ClientLevel level = mc.level;
            if (level == null) {
                if (initialized) { resetAll(); initialized = false; }
                return;
            }
            BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
            if (modelSet == null) return;
            if (!initialized || modelSet != lastModelSet || level != lastLevel) {
                resetAll();
                lastModelSet = modelSet;
                lastLevel = level;
                renderer = new ModelBlockRenderer(false, true, mc.getBlockColors());
                initialized = true;
                lastCsX = Integer.MIN_VALUE;
                builtSections = 0;
                totalVertices = 0;
            }
            Vec3 cam = mc.gameRenderer.mainCamera().position();
            int csx = Math.floorDiv((int) Math.floor(cam.x), SEC);
            int csy = Math.floorDiv((int) Math.floor(cam.y), SEC);
            int csz = Math.floorDiv((int) Math.floor(cam.z), SEC);
            if (csx != lastCsX || csy != lastCsY || csz != lastCsZ) {
                updateWindow(csx, csy, csz);
            }
            long t0 = System.nanoTime();
            // 1) 方块变化触发的段重建优先
            if (!DIRTY.isEmpty()) {
                List<Key> todo = new ArrayList<>(DIRTY);
                DIRTY.clear();
                for (int i = 0; i < todo.size(); i++) {
                    Key k = todo.get(i);
                    Integer slot = ACTIVE.get(k);
                    if (slot != null) {
                        rebuildSlot(level, slot, k);
                        tlasDirty = true;
                    }
                    if (System.nanoTime() - t0 > 12_000_000L) {
                        for (int j = i + 1; j < todo.size(); j++) {
                            Key r = todo.get(j);
                            if (ACTIVE.containsKey(r)) DIRTY.add(r);
                        }
                        break;
                    }
                }
            }
            // 2) 新进入窗口的段（最近的优先），每个 tick 最多 3 段，控制单帧耗时
            int built = 0;
            while (!PENDING.isEmpty()) {
                if (built >= 3) break;
                if (built > 0 && System.nanoTime() - t0 > 8_000_000L) break;
                Iterator<Key> it = PENDING.iterator();
                Key k = it.next();
                it.remove();
                if (ACTIVE.containsKey(k) || !NEEDED.contains(k)) continue;
                Integer slot = FREE_SLOTS.poll();
                if (slot == null) break;
                ACTIVE.put(k, slot);
                SLOT_SX[slot] = k.x; SLOT_SY[slot] = k.y; SLOT_SZ[slot] = k.z;
                SLOT_VALID[slot] = false;
                rebuildSlot(level, slot, k);
                tlasDirty = true;
                built++;
            }
            if (tlasDirty) {
                tlasDirty = false;
                rebuildTlas();
            }
        } catch (Throwable t) {
            long now = System.currentTimeMillis();
            if (now - lastWarnMs > 5000) {
                lastWarnMs = now;
                Actrt.LOGGER.warn("[actrt] 世界几何更新失败: {}", t.toString());
            }
        }
    }

    private static void resetAll() {
        ACTIVE.clear();
        NEEDED.clear();
        PENDING.clear();
        DIRTY.clear();
        FREE_SLOTS.clear();
        for (int i = 0; i < MAX_SLOTS; i++) {
            FREE_SLOTS.add(i);
            SLOT_VALID[i] = false;
        }
        lastCsX = Integer.MIN_VALUE;
        tlasReady = false;
        tlasDirty = false;
        tlasInstances = 0;
    }

    private static void updateWindow(int csx, int csy, int csz) {
        lastCsX = csx; lastCsY = csy; lastCsZ = csz;
        Set<Key> nowNeeded = new HashSet<>();
        List<Key> order = new ArrayList<>(WINDOW);
        for (int dx = -RX; dx <= RX; dx++) {
            for (int dy = -RY; dy <= RY; dy++) {
                for (int dz = -RZ; dz <= RZ; dz++) {
                    Key k = new Key(csx + dx, csy + dy, csz + dz);
                    nowNeeded.add(k);
                    order.add(k);
                }
            }
        }
        // 离开窗口的段：回收槽位（BLAS/顶点缓冲留在 GPU，等槽位复用时替换）
        Iterator<Map.Entry<Key, Integer>> it = ACTIVE.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Key, Integer> e = it.next();
            if (!nowNeeded.contains(e.getKey())) {
                int slot = e.getValue();
                SLOT_VALID[slot] = false;
                FREE_SLOTS.add(slot);
                DIRTY.remove(e.getKey());
                it.remove();
                tlasDirty = true;
            }
        }
        NEEDED.clear();
        NEEDED.addAll(nowNeeded);
        DIRTY.removeIf(k -> !nowNeeded.contains(k));
        order.sort(Comparator.comparingInt(k -> (k.x - csx) * (k.x - csx) + (k.y - csy) * (k.y - csy) + (k.z - csz) * (k.z - csz)));
        PENDING.clear();
        for (Key k : order) {
            if (!ACTIVE.containsKey(k)) PENDING.add(k);
        }
    }

    private static void rebuildSlot(ClientLevel level, int slot, Key k) {
        long t0 = System.nanoTime();
        COLLECTOR.reset();
        int bx = k.x * SEC, by = k.y * SEC, bz = k.z * SEC;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int errors = 0;
        for (int y = 0; y < SEC; y++) {
            for (int z = 0; z < SEC; z++) {
                for (int x = 0; x < SEC; x++) {
                    pos.set(bx + x, by + y, bz + z);
                    BlockState st = level.getBlockState(pos);
                    if (st.isAir()) continue;
                    if (st.getRenderShape() != RenderShape.MODEL) continue;
                    BlockStateModel model = lastModelSet.get(st);
                    if (model == null) continue;
                    try {
                        // 与区块烘焙同一套管线；x/y/z 是段内局部坐标，顶点都落在 [0,16] 内
                        renderer.tesselateBlock(COLLECTOR, x, y, z, level, pos, st, model, st.getSeed(pos));
                    } catch (Throwable t) {
                        if (errors++ == 0) {
                            Actrt.LOGGER.warn("[actrt] 方块模型网格失败 {} @ {}: {}", st, pos, t.toString());
                        }
                    }
                }
            }
        }
        int floats = COLLECTOR.size;
        int vertexCount = floats / 3;
        if (vertexCount < 3) {
            SLOT_VALID[slot] = false;
            SLOT_VERTICES[slot] = 0;
            return;
        }
        ByteBuffer bb = ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.LITTLE_ENDIAN);
        bb.asFloatBuffer().put(COLLECTOR.data, 0, floats);
        int vbuf = VBUF_BASE + slot;
        int blas = BLAS_BASE + slot;
        int rc = NativeBridge.createBuffer(vbuf, floats * 4);
        if (rc == 0) rc = NativeBridge.uploadBuffer(vbuf, bb, floats * 4);
        if (rc == 0) rc = NativeBridge.buildBlas(blas, vbuf, vertexCount);
        if (rc != 0) {
            SLOT_VALID[slot] = false;
            SLOT_VERTICES[slot] = 0;
            Actrt.LOGGER.warn("[actrt] 世界几何 BLAS 构建失败 段=({},{},{}) rc={}", k.x, k.y, k.z, rc);
            return;
        }
        SLOT_VALID[slot] = true;
        SLOT_VERTICES[slot] = vertexCount;
        builtSections++;
        totalVertices += vertexCount;
        Actrt.LOGGER.info("[actrt] 世界几何 段=({},{},{}) 顶点={} 耗时={}ms",
                k.x, k.y, k.z, vertexCount, (System.nanoTime() - t0) / 1_000_000L);
    }

    private static boolean ensureInstanceBuffer() {
        if (instBufReady) return true;
        int rc = NativeBridge.createBuffer(INST_BUF, INST_BYTES);
        if (rc != 0) {
            Actrt.LOGGER.warn("[actrt] TLAS 实例缓冲创建失败 rc={}", rc);
            return false;
        }
        instBufReady = true;
        return true;
    }

    private static void rebuildTlas() {
        int count = 0;
        for (int slot = 0; slot < MAX_SLOTS; slot++) {
            if (!SLOT_VALID[slot]) continue;
            int off = count * 13;
            // 实例布局：[blasId(float), 3x4 行主序变换矩阵]，平移在每行最后一列
            INST_DATA.putFloat(off, (float) (BLAS_BASE + slot));
            int bx = SLOT_SX[slot] * SEC, by = SLOT_SY[slot] * SEC, bz = SLOT_SZ[slot] * SEC;
            INST_DATA.putFloat(off + 1, 1f); INST_DATA.putFloat(off + 2, 0f);
            INST_DATA.putFloat(off + 3, 0f); INST_DATA.putFloat(off + 4, bx);
            INST_DATA.putFloat(off + 5, 0f); INST_DATA.putFloat(off + 6, 1f);
            INST_DATA.putFloat(off + 7, 0f); INST_DATA.putFloat(off + 8, by);
            INST_DATA.putFloat(off + 9, 0f); INST_DATA.putFloat(off + 10, 0f);
            INST_DATA.putFloat(off + 11, 1f); INST_DATA.putFloat(off + 12, bz);
            count++;
        }
        if (count == 0) {
            tlasReady = false;
            tlasInstances = 0;
            return;
        }
        if (!ensureInstanceBuffer()) { tlasReady = false; return; }
        int bytes = count * 13 * 4;
        int rc = NativeBridge.uploadBuffer(INST_BUF, INST_DATA, bytes);
        if (rc == 0) rc = NativeBridge.buildTlas(TLAS, INST_BUF, count);
        if (rc != 0) {
            tlasReady = false;
            long now = System.currentTimeMillis();
            if (now - lastWarnMs > 5000) {
                lastWarnMs = now;
                Actrt.LOGGER.warn("[actrt] TLAS 构建失败 rc={} 实例={}", rc, count);
            }
            return;
        }
        boolean changed = count != tlasInstances;
        tlasReady = true;
        tlasInstances = count;
        if (changed) Actrt.LOGGER.info("[actrt] RT TLAS 实例={} 已建段={} 顶点={}", count, builtSections, totalVertices);
    }

    /**
     * 方块变化：标记其所在段（以及方块位于段边界时受面剔除/连接模型影响的相邻段）为脏，
     * 下个 tick 重建这些段。只在相机窗口内的段需要处理。
     */
    public static void onBlockChanged(BlockPos pos, BlockState state) {
        if (!initialized || ACTIVE.isEmpty() || pos == null) return;
        int sx = Math.floorDiv(pos.getX(), SEC);
        int sy = Math.floorDiv(pos.getY(), SEC);
        int sz = Math.floorDiv(pos.getZ(), SEC);
        Key k = new Key(sx, sy, sz);
        if (ACTIVE.containsKey(k)) DIRTY.add(k);
        if (!NEEDED.contains(k)) return;
        int lx = pos.getX() - sx * SEC;
        int ly = pos.getY() - sy * SEC;
        int lz = pos.getZ() - sz * SEC;
        if (lx == 0) markDirtyIfActive(sx - 1, sy, sz);
        if (lx == SEC - 1) markDirtyIfActive(sx + 1, sy, sz);
        if (ly == 0) markDirtyIfActive(sx, sy - 1, sz);
        if (ly == SEC - 1) markDirtyIfActive(sx, sy + 1, sz);
        if (lz == 0) markDirtyIfActive(sx, sy, sz - 1);
        if (lz == SEC - 1) markDirtyIfActive(sx, sy, sz + 1);
    }

    private static void markDirtyIfActive(int sx, int sy, int sz) {
        Key k = new Key(sx, sy, sz);
        if (ACTIVE.containsKey(k)) DIRTY.add(k);
    }

    public static boolean tlasReady() { return tlasReady; }
    public static int tlasId() { return TLAS; }
    public static int activeSections() { return ACTIVE.size(); }

    private static final class Key {
        final int x, y, z;
        Key(int x, int y, int z) { this.x = x; this.y = y; this.z = z; }
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Key k)) return false;
            return x == k.x && y == k.y && z == k.z;
        }
        @Override public int hashCode() { return (x * 31 + y) * 31 + z; }
    }

    /** 收集 ModelBlockRenderer 输出的四边形顶点（每个四边形拆成两个三角形、6 个顶点）。 */
    private static final class Collector implements BlockQuadOutput {
        float[] data = new float[16384];
        int size;
        void reset() { size = 0; }
        private void ensure(int add) {
            if (size + add > data.length) data = java.util.Arrays.copyOf(data, Math.max(data.length * 2, size + add));
        }
        private void vertex(float x, float y, float z, Vector3fc p) {
            ensure(3);
            data[size++] = x + p.x();
            data[size++] = y + p.y();
            data[size++] = z + p.z();
        }
        @Override
        public void put(float x, float y, float z, BakedQuad quad, QuadInstance instance) {
            Vector3fc p0 = quad.position0(), p1 = quad.position1(), p2 = quad.position2(), p3 = quad.position3();
            vertex(x, y, z, p0); vertex(x, y, z, p1); vertex(x, y, z, p2);
            vertex(x, y, z, p0); vertex(x, y, z, p2); vertex(x, y, z, p3);
        }
    }
}
