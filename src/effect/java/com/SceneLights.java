package com.example.actrt;

import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.util.math.BlockPos;
import org.lwjgl.BufferUtils;

import java.nio.FloatBuffer;

/**
 * 光追通道使用的附近点光源：玩家周围的发光方块，以及任一只手持有的
 * 光源（火把、灯笼、荧石等）。
 *
 * <p>每个光源的布局：{@code x, y, z, signedRadius, r, g, b, intensity}。
 * 半径幅值表示光照范围；正号表示方块光源，负号表示手持或掉落物光源。
 */
public final class SceneLights {
    public static final int MAX_LIGHTS = 8;
    private static final int MAX_BLOCKS = 4;

    private static final FloatBuffer BUFFER = BufferUtils.createFloatBuffer(MAX_LIGHTS * 8);
    public static int count = 0;

    private static final int[] bx = new int[MAX_BLOCKS];
    private static final int[] by = new int[MAX_BLOCKS];
    private static final int[] bz = new int[MAX_BLOCKS];
    private static final int[] blev = new int[MAX_BLOCKS];
    private static final float[] br = new float[MAX_BLOCKS];
    private static final float[] bg = new float[MAX_BLOCKS];
    private static final float[] bb = new float[MAX_BLOCKS];
    private static final float[] bdist = new float[MAX_BLOCKS];
    private static int blocks = 0;
    private static double px, py, pz;
    private static int logCounter;
    private static final java.util.List<float[]> FRAME_LIGHTS = new java.util.ArrayList<float[]>();
    private static final java.util.List<float[]> CANDIDATES = new java.util.ArrayList<float[]>();

    private SceneLights() {}

    public static void resetBlocks() {
        blocks = 0;
    }

    /** 每帧在场景（实体部分）重建之前调用一次。 */
    public static void beginFrame() {
        FRAME_LIGHTS.clear();
    }

    /** 掉落在地上、本身会发光的物品（火把、荧石等）。 */
    public static void offerItemEntity(net.minecraft.entity.item.EntityItem item) {
        if (!RtConfig.dynamicLights || !RtConfig.itemLight || item == null
                || FRAME_LIGHTS.size() >= 6) return;
        ItemStack st = item.getItem();
        if (st == null || st.isEmpty() || !(st.getItem() instanceof ItemBlock)) return;
        Block block = ((ItemBlock) st.getItem()).getBlock();
        int level = block.getDefaultState().getLightValue();
        if (level <= 0) return;
        float[] c = colorFor(block);
        FRAME_LIGHTS.add(new float[]{(float) item.posX, (float) item.posY + 0.25f, (float) item.posZ,
                level, c[0], c[1], c[2]});
    }

    public static void setPlayer(double x, double y, double z) {
        px = x;
        py = y;
        pz = z;
    }

    /** 静态方块几何重建时（方块集合发生变化）调用。 */
    public static void offerBlock(IBlockState state, BlockPos pos) {
        if (!RtConfig.dynamicLights || state == null) return;
        int level = state.getLightValue();
        if (level <= 0) return;
        float dx = (float) (pos.getX() + 0.5 - px);
        float dy = (float) (pos.getY() + 0.5 - py);
        float dz = (float) (pos.getZ() + 0.5 - pz);
        float d2 = dx * dx + dy * dy + dz * dz;
        int slot = -1;
        if (blocks < MAX_BLOCKS) {
            slot = blocks++;
        } else {
            float worst = -1.0f;
            int worstSlot = -1;
            for (int i = 0; i < MAX_BLOCKS; i++) {
                if (bdist[i] > worst) {
                    worst = bdist[i];
                    worstSlot = i;
                }
            }
            if (d2 < worst) slot = worstSlot;
        }
        if (slot < 0) return;
        bx[slot] = pos.getX();
        by[slot] = pos.getY();
        bz[slot] = pos.getZ();
        blev[slot] = level;
        float[] c = colorFor(state.getBlock());
        br[slot] = c[0];
        bg[slot] = c[1];
        bb[slot] = c[2];
        bdist[slot] = d2;
    }

    /** 填充每帧的光源缓冲（手持光源 + 缓存的方块光源）。 */
    public static void build(EntityPlayer player, float pt) {
        BUFFER.clear();
        count = 0;
        if (!RtConfig.dynamicLights || player == null || RtConfig.lightStrength <= 0) {
            BUFFER.flip();
            return;
        }
        float strength = RtConfig.lightStrength / 100.0f;
        // 必须用插值位置：实体的渲染位置是 lastTick + (pos - lastTick) * pt，
        // 直接用 posX 会让光源每 tick 跳一次，而画面是连续的，于是光斑相对地形滑动。
        double ipx = player.lastTickPosX + (player.posX - player.lastTickPosX) * pt;
        double ipy = player.lastTickPosY + (player.posY - player.lastTickPosY) * pt;
        double ipz = player.lastTickPosZ + (player.posZ - player.lastTickPosZ) * pt;
        double eyeY = ipy + player.getEyeHeight();
        CANDIDATES.clear();
        if (RtConfig.heldLight) {
            addHeld(player, player.getHeldItemMainhand(), ipx, eyeY, ipz, pt, strength, 1.0);
            addHeld(player, player.getHeldItemOffhand(), ipx, eyeY, ipz, pt, strength, -1.0);
        }
        for (int i = 0; i < blocks; i++) {
            float t = Math.min(1.0f, blev[i] / 15.0f);
            float radius = 3.5f + blev[i] * 0.7f;
            float intensity = (0.35f + 0.65f * t) * t * strength;
            offer(bx[i] + 0.5, by[i] + 0.5, bz[i] + 0.5, radius, br[i], bg[i], bb[i], intensity);
        }
        for (int i = 0; i < FRAME_LIGHTS.size(); i++) {
            float[] l = FRAME_LIGHTS.get(i);
            float t = Math.min(1.0f, l[3] / 15.0f);
            offer(l[0], l[1], l[2], -(4.0f + l[3] * 0.75f), l[4], l[5], l[6],
                    (0.35f + 0.65f * t) * t * strength);
        }
        // The shader spends its four per-pixel occlusion rays on the first four lights.
        // Rank candidates by their estimated contribution at the player so distant, dim
        // lights cannot evict a nearby bright light or leave it without an occlusion ray.
        final double ex = ipx, ey = eyeY, ez = ipz;
        java.util.Collections.sort(CANDIDATES, new java.util.Comparator<float[]>() {
            @Override
            public int compare(float[] a, float[] b) {
                return Float.compare(score(b, ex, ey, ez), score(a, ex, ey, ez));
            }
        });
        for (int i = 0; i < CANDIDATES.size() && count < MAX_LIGHTS; i++) {
            float[] l = CANDIDATES.get(i);
            BUFFER.put(l[0]).put(l[1]).put(l[2]).put(l[3]);
            BUFFER.put(l[4]).put(l[5]).put(l[6]).put(l[7]);
            count++;
        }
        BUFFER.flip();
        if (RtConfig.debugStats && (logCounter++ % 120) == 0) {
            String first = count == 0 ? "-" : String.format(java.util.Locale.US,
                    "(%.2f,%.2f,%.2f) r=%.1f rgb=(%.2f,%.2f,%.2f) i=%.2f",
                    BUFFER.get(0), BUFFER.get(1), BUFFER.get(2), Math.abs(BUFFER.get(3)),
                    BUFFER.get(4), BUFFER.get(5), BUFFER.get(6), BUFFER.get(7));
            System.out.println("[ActiniumRT] lights: count=" + count + " blockLights=" + blocks
                    + " first=" + first
                    + " held=" + (player.getHeldItemMainhand().getItem().getRegistryName()));
        }
    }

    public static FloatBuffer buffer() {
        return BUFFER;
    }

    private static float interp(float prev, float cur, float pt) {
        float d = cur - prev;
        while (d < -180.0F) d += 360.0F;
        while (d >= 180.0F) d -= 360.0F;
        return prev + pt * d;
    }

    private static void addHeld(EntityPlayer player, ItemStack stack,
                                double px, double eyeY, double pz, float pt,
                                float strength, double side) {
        if (stack == null || stack.isEmpty() || !(stack.getItem() instanceof ItemBlock)) return;
        Block block = ((ItemBlock) stack.getItem()).getBlock();
        IBlockState state = block.getDefaultState();
        int level = state.getLightValue();
        if (level <= 0) return;

        // 光源要落在实际渲染出来的手的位置上，第一人称与第三人称的差别很大：
        // 第一人称的手是随视角（偏航加俯仰）摆动的，放在视线前方偏右下；
        // 第三人称的手随身体朝向（renderYawOffset），不跟相机俯仰。
        // 两种都使用插值角度，否则光源会在 tick 边界上跳。
        boolean firstPerson = net.minecraft.client.Minecraft.getMinecraft().gameSettings.thirdPersonView == 0;
        double x, y, z;
        if (firstPerson) {
            float yawDeg = interp(player.prevRotationYaw, player.rotationYaw, pt);
            float pitchDeg = interp(player.prevRotationPitch, player.rotationPitch, pt);
            double yaw = Math.toRadians(yawDeg);
            double pitch = Math.toRadians(pitchDeg);
            double cp = Math.cos(pitch);
            double fx = -Math.sin(yaw) * cp, fy = -Math.sin(pitch), fz = Math.cos(yaw) * cp;
            double rx = -Math.cos(yaw), rz = -Math.sin(yaw);
            x = px + fx * 0.55 + rx * 0.32 * side;
            y = eyeY + fy * 0.55 - 0.26;
            z = pz + fz * 0.55 + rz * 0.32 * side;
        } else {
            float bodyYaw = interp(player.prevRenderYawOffset, player.renderYawOffset, pt);
            double yaw = Math.toRadians(bodyYaw);
            double fx = -Math.sin(yaw), fz = Math.cos(yaw);
            double rx = -Math.cos(yaw), rz = -Math.sin(yaw);
            x = px + fx * 0.28 + rx * 0.30 * side;
            y = eyeY - 0.35;
            z = pz + fz * 0.28 + rz * 0.30 * side;
        }

        float[] c = colorFor(block);
        float t = Math.min(1.0f, level / 15.0f);
        // A hand or dropped item can be inside a chest or wall. A negative radius tells
        // the shader not to exempt a whole block around these non-block light sources.
        offer(x, y, z, -(4.0f + level * 0.75f), c[0], c[1], c[2],
                (0.4f + 0.6f * t) * t * strength);
    }

    /** Estimated contribution at the player: intensity with the shader's squared falloff. */
    private static float score(float[] l, double px, double py, double pz) {
        double dx = l[0] - px, dy = l[1] - py, dz = l[2] - pz;
        float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        float att = Math.max(0.0f, 1.0f - dist / Math.abs(l[3]));
        return l[7] * att * att;
    }

    private static void offer(double x, double y, double z, float radius,
                              float r, float g, float b, float intensity) {
        if (intensity <= 0.0f || radius == 0.0f) return;
        CANDIDATES.add(new float[]{(float) x, (float) y, (float) z, radius, r, g, b, intensity});
    }

    /** 首个候选光源的位置、半径与强度，供 /actrt report 记录。 */
    public static String describeFirst() {
        if (CANDIDATES.isEmpty()) return "none";
        float[] l = CANDIDATES.get(0);
        return String.format(java.util.Locale.US,
                "count=%d first=(%.2f,%.2f,%.2f) r=%.1f i=%.2f",
                CANDIDATES.size(), l[0], l[1], l[2], Math.abs(l[3]), l[7]);
    }

    private static float[] colorFor(Block block) {
        String name = block.getRegistryName() == null ? "" : block.getRegistryName().getPath();
        if (name.contains("torch") || name.contains("lantern") || name.contains("campfire")) {
            return new float[]{1.0f, 0.72f, 0.42f};
        }
        if (name.contains("glowstone")) {
            return new float[]{1.0f, 0.92f, 0.72f};
        }
        if (name.contains("sea_lantern")) {
            return new float[]{0.72f, 0.92f, 1.0f};
        }
        if (name.contains("lava") || name.contains("fire") || name.contains("magma")) {
            return new float[]{1.0f, 0.45f, 0.18f};
        }
        if (name.contains("redstone")) {
            return new float[]{1.0f, 0.62f, 0.42f};
        }
        return new float[]{1.0f, 0.85f, 0.65f};
    }
}
