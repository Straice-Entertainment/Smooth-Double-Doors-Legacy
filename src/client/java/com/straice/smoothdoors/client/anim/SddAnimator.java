package com.straice.smoothdoors.client.anim;

import com.straice.smoothdoors.config.SddConfig;
import com.straice.smoothdoors.config.SddConfigManager;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.block.TrapdoorBlock;
import net.minecraft.block.enums.BlockHalf;
import net.minecraft.block.enums.DoorHinge;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.render.block.BlockRenderManager;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.RotationAxis;
import net.minecraft.util.math.Vec3d;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class SddAnimator {

    public enum Kind {
        DOOR,
        TRAPDOOR,
        FENCE_GATE
    }

    private static final Map<BlockPos, Anim> ANIMS = new ConcurrentHashMap<>();
    private static long lastNs = -1L;

    private SddAnimator() {}

    private static final class Anim {
        final BlockPos pos;
        final Kind kind;
        final boolean toOpen;
        float time; // seconds
        final BlockState baseClosed; // state renderizado (cerrado) al que aplicamos la rotación

        Anim(BlockPos pos, Kind kind, boolean toOpen, BlockState baseClosed) {
            this.pos = pos;
            this.kind = kind;
            this.toOpen = toOpen;
            this.baseClosed = baseClosed;
            this.time = 0f;
        }
    }

    // ========= API (llamada desde mixins) =========

    public static void onBlockUpdate(BlockPos pos, BlockState oldState, BlockState newState) {
        Kind kNew = kindOf(newState);
        if (kNew == null) {
            ANIMS.remove(pos);
            return;
        }
        if (!newState.contains(Properties.OPEN)) return;

        boolean oldOpen = oldState.contains(Properties.OPEN) && oldState.get(Properties.OPEN);
        boolean newOpen = newState.get(Properties.OPEN);
        if (oldOpen == newOpen) return;

        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null) return;

        // Door: animar lower+upper
        if (kNew == Kind.DOOR && newState.getBlock() instanceof DoorBlock && newState.contains(Properties.DOUBLE_BLOCK_HALF)) {
            DoubleBlockHalf half = newState.get(Properties.DOUBLE_BLOCK_HALF);
            BlockPos basePos = (half == DoubleBlockHalf.UPPER) ? pos.down() : pos;

            BlockState lower = client.world.getBlockState(basePos);
            BlockState upper = client.world.getBlockState(basePos.up());

            BlockState lowerClosed = (lower.getBlock() instanceof DoorBlock && lower.contains(Properties.OPEN))
                    ? lower.with(Properties.OPEN, false)
                    : newState.with(Properties.OPEN, false).with(Properties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER);

            BlockState upperClosed = (upper.getBlock() instanceof DoorBlock && upper.contains(Properties.OPEN))
                    ? upper.with(Properties.OPEN, false)
                    : newState.with(Properties.OPEN, false).with(Properties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER);

            startAnim(basePos, Kind.DOOR, newOpen, lowerClosed);
            startAnim(basePos.up(), Kind.DOOR, newOpen, upperClosed);
            return;
        }

        // Trapdoor / Fence gate
        startAnim(pos, kNew, newOpen, newState.with(Properties.OPEN, false));
    }

    /**
     * Si devuelve true, el mixin que renderiza chunks debe "ocultar" el bloque real para que
     * sólo se vea el animado.
     */
    public static boolean shouldHideInChunk(BlockPos pos, BlockState state) {
        Anim a = ANIMS.get(pos);
        if (a == null) return false;
        if (kindOf(state) != a.kind) return false;

        SddConfig cfg = SddConfigManager.get();
        return isEnabled(cfg, a.kind);
    }

    /**
     * Llamar cada frame desde WorldRendererMixin, pasando camera.getPos().
     */
    public static void renderAll(Vec3d camPos) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null) {
            ANIMS.clear();
            lastNs = -1L;
            return;
        }

        float dt = frameDtSeconds();
        if (ANIMS.isEmpty()) return;

        SddConfig cfg = SddConfigManager.get();
        BlockRenderManager brm = client.getBlockRenderManager();
        VertexConsumerProvider.Immediate consumers = client.getBufferBuilders().getEntityVertexConsumers();

        Iterator<Map.Entry<BlockPos, Anim>> it = ANIMS.entrySet().iterator();
        while (it.hasNext()) {
            Anim a = it.next().getValue();

            if (!isEnabled(cfg, a.kind)) {
                it.remove();
                continue;
            }

            float speed = getSpeed(cfg, a.kind);

            float baseDuration = switch (a.kind) {
                case DOOR -> 0.18f;
                case TRAPDOOR -> 0.16f;
                case FENCE_GATE -> 0.16f;
            };
            float dur = baseDuration / Math.max(0.05f, speed);

            a.time += dt;
            float t = (dur <= 0f) ? 1f : (a.time / dur);
            if (t > 1f) t = 1f;

            float eased = smoothStep(t);
            float open01 = a.toOpen ? eased : (1f - eased);

            renderOne(client, brm, consumers, camPos, a, open01);

            if (t >= 1f) it.remove();
        }

        consumers.draw();
    }

    // ========= Render =========

    private static void renderOne(MinecraftClient client,
                                  BlockRenderManager brm,
                                  VertexConsumerProvider.Immediate consumers,
                                  Vec3d camPos,
                                  Anim a,
                                  float open01) {

        BlockState worldState = client.world.getBlockState(a.pos);
        if (kindOf(worldState) != a.kind) return;

        MatrixStack matrices = new MatrixStack();

        // CLAVE: coordenadas relativas a cámara
        matrices.translate(
                a.pos.getX() - camPos.x,
                a.pos.getY() - camPos.y,
                a.pos.getZ() - camPos.z
        );

        int light = WorldRenderer.getLightmapCoordinates(client.world, a.pos);

        switch (a.kind) {
            case DOOR -> applyDoorTransform(matrices, worldState, open01);
            case TRAPDOOR -> applyTrapdoorTransform(matrices, worldState, open01);
            case FENCE_GATE -> applyFenceGateTransform(matrices, worldState, open01);
        }

        brm.renderBlockAsEntity(a.baseClosed, matrices, consumers, light, OverlayTexture.DEFAULT_UV);
    }

    // ========= Transforms =========

    private static void applyDoorTransform(MatrixStack m, BlockState worldState, float open01) {
        if (!(worldState.getBlock() instanceof DoorBlock)) return;

        Direction facing = worldState.get(Properties.HORIZONTAL_FACING);
        DoorHinge hinge = worldState.get(Properties.DOOR_HINGE);

        float pivotX = 0.5f;
        float pivotZ = 0.5f;

        switch (facing) {
            case NORTH -> pivotX = (hinge == DoorHinge.LEFT) ? 0.0f : 1.0f;
            case SOUTH -> pivotX = (hinge == DoorHinge.LEFT) ? 1.0f : 0.0f;
            case EAST  -> pivotZ = (hinge == DoorHinge.LEFT) ? 0.0f : 1.0f;
            case WEST  -> pivotZ = (hinge == DoorHinge.LEFT) ? 1.0f : 0.0f;
            default -> {}
        }

        float sign;
        switch (facing) {
            case NORTH -> sign = (hinge == DoorHinge.RIGHT) ? -1f : 1f;
            case SOUTH -> sign = (hinge == DoorHinge.RIGHT) ? 1f : -1f;
            case EAST  -> sign = (hinge == DoorHinge.RIGHT) ? 1f : -1f;
            case WEST  -> sign = (hinge == DoorHinge.RIGHT) ? -1f : 1f;
            default -> sign = 1f;
        }

        float yawDeg = open01 * 90.0f * sign;

        m.translate(pivotX, 0.0f, pivotZ);
        m.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(yawDeg));
        m.translate(-pivotX, 0.0f, -pivotZ);
    }

    private static void applyTrapdoorTransform(MatrixStack m, BlockState worldState, float open01) {
        if (!(worldState.getBlock() instanceof TrapdoorBlock)) return;

        Direction facing = worldState.get(Properties.HORIZONTAL_FACING);
        BlockHalf half = worldState.get(Properties.BLOCK_HALF);

        float sign = (half == BlockHalf.TOP) ? -1f : 1f;
        float angle = open01 * 90.0f * sign;

        float pivotX = 0.5f;
        float pivotY = 0.5f;
        float pivotZ = 0.5f;

        switch (facing) {
            case NORTH -> {
                pivotZ = 0.0f;
                m.translate(pivotX, pivotY, pivotZ);
                m.multiply(RotationAxis.POSITIVE_X.rotationDegrees(angle));
                m.translate(-pivotX, -pivotY, -pivotZ);
            }
            case SOUTH -> {
                pivotZ = 1.0f;
                m.translate(pivotX, pivotY, pivotZ);
                m.multiply(RotationAxis.NEGATIVE_X.rotationDegrees(angle));
                m.translate(-pivotX, -pivotY, -pivotZ);
            }
            case WEST -> {
                pivotX = 0.0f;
                m.translate(pivotX, pivotY, pivotZ);
                m.multiply(RotationAxis.NEGATIVE_Z.rotationDegrees(angle));
                m.translate(-pivotX, -pivotY, -pivotZ);
            }
            case EAST -> {
                pivotX = 1.0f;
                m.translate(pivotX, pivotY, pivotZ);
                m.multiply(RotationAxis.POSITIVE_Z.rotationDegrees(angle));
                m.translate(-pivotX, -pivotY, -pivotZ);
            }
            default -> {}
        }
    }

    private static void applyFenceGateTransform(MatrixStack m, BlockState worldState, float open01) {
        if (!(worldState.getBlock() instanceof FenceGateBlock)) return;

        Direction facing = worldState.get(Properties.HORIZONTAL_FACING);

        float sign;
        switch (facing) {
            case NORTH, WEST -> sign = 1f;
            case SOUTH, EAST -> sign = -1f;
            default -> sign = 1f;
        }

        float yawDeg = open01 * 90.0f * sign;

        m.translate(0.5f, 0.0f, 0.5f);
        m.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(yawDeg));
        m.translate(-0.5f, 0.0f, -0.5f);
    }

    // ========= Helpers =========

    private static Kind kindOf(BlockState s) {
        Block b = s.getBlock();
        if (b instanceof DoorBlock) return Kind.DOOR;
        if (b instanceof TrapdoorBlock) return Kind.TRAPDOOR;
        if (b instanceof FenceGateBlock) return Kind.FENCE_GATE;
        return null;
    }

    private static void startAnim(BlockPos pos, Kind kind, boolean toOpen, BlockState baseClosed) {
        ANIMS.put(pos.toImmutable(), new Anim(pos.toImmutable(), kind, toOpen, baseClosed));
    }

    private static boolean isEnabled(SddConfig cfg, Kind kind) {
        return switch (kind) {
            case DOOR -> cfg.animateDoors;
            case TRAPDOOR -> cfg.animateTrapdoors;
            case FENCE_GATE -> cfg.animateFenceGates;
        };
    }

    private static float getSpeed(SddConfig cfg, Kind kind) {
        return switch (kind) {
            case DOOR -> cfg.doorSpeed;
            case TRAPDOOR -> cfg.trapdoorSpeed;
            case FENCE_GATE -> cfg.fenceGateSpeed;
        };
    }

    private static float smoothStep(float t) {
        return t * t * (3f - 2f * t);
    }

    private static float frameDtSeconds() {
        long now = System.nanoTime();
        if (lastNs < 0L) {
            lastNs = now;
            return 0f;
        }
        long d = now - lastNs;
        lastNs = now;

        double sec = d / 1_000_000_000.0;
        if (sec < 0) sec = 0;
        if (sec > 0.1) sec = 0.1;
        return (float) sec;
    }
}
