package com.straice.smoothdoors.client.anim;

import com.straice.smoothdoors.config.SddConfig;
import com.straice.smoothdoors.config.SddConfigManager;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.block.TrapdoorBlock;
import net.minecraft.block.enums.BlockHalf;
import net.minecraft.block.enums.DoorHinge;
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

import java.util.ArrayList;

public final class SddAnimator {

    private static final Long2ObjectOpenHashMap<Anim> ANIMS = new Long2ObjectOpenHashMap<>();

    private SddAnimator() {}

    private enum Kind { DOOR, TRAPDOOR, FENCE_GATE }

    private static final class Anim {
        final BlockPos pos;
        final long startNanos;
        final long durationNanos;
        final float fromDeg;
        final float toDeg;

        Anim(BlockPos pos, long startNanos, long durationNanos, float fromDeg, float toDeg) {
            this.pos = pos;
            this.startNanos = startNanos;
            this.durationNanos = durationNanos;
            this.fromDeg = fromDeg;
            this.toDeg = toDeg;
        }
    }

    public static boolean isAnimating(BlockPos pos) {
        return ANIMS.containsKey(pos.asLong());
    }

    /** Called on client when a block state update happens. */
    public static void onBlockUpdate(BlockPos pos, BlockState oldState, BlockState newState) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null) return;

        Kind kind = getKind(oldState, newState);
        if (kind == null) return;

        SddConfig cfg = SddConfigManager.get();
        if (!isAnimEnabled(cfg, kind)) return;

        // Only animate OPEN changes
        Boolean oldOpen = getOpenNullable(oldState);
        Boolean newOpen = getOpenNullable(newState);
        if (oldOpen == null || newOpen == null) return;
        if (oldOpen.equals(newOpen)) return;

        float from = targetAngleDeg(kind, oldState);
        float to = targetAngleDeg(kind, newState);

        long now = System.nanoTime();
        long dur = (long) (baseDurationSeconds(kind) / getSpeed(cfg, kind) * 1_000_000_000L);
        if (dur < 30_000_000L) dur = 30_000_000L; // 30ms min

        ANIMS.put(pos.asLong(), new Anim(pos.toImmutable(), now, dur, from, to));

        // Force rerender so the chunk can "forget" the vanilla block draw (we'll hide it)
        client.worldRenderer.scheduleBlockRenders(pos.getX(), pos.getY(), pos.getZ(), pos.getX(), pos.getY(), pos.getZ());
    }

    /** Used by BlockRenderManagerMixin to hide the vanilla block while animating. */
    public static boolean shouldHideInChunk(BlockPos pos, BlockState state) {
        if (!isAnimating(pos)) return false;

        Kind k = getKind(state, state);
        if (k == null) return false;

        SddConfig cfg = SddConfigManager.get();
        return isAnimEnabled(cfg, k);
    }

    /** Render all active animations (called each frame from WorldRendererMixin). */
    public static void renderAll(Vec3d cameraPos, float tickDeltaIgnored) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null) {
            ANIMS.clear();
            return;
        }
        if (ANIMS.isEmpty()) return;

        VertexConsumerProvider.Immediate consumers = client.getBufferBuilders().getEntityVertexConsumers();
        BlockRenderManager brm = client.getBlockRenderManager();

        long now = System.nanoTime();
        ArrayList<Long> done = new ArrayList<>();

        for (var e : ANIMS.long2ObjectEntrySet()) {
            long key = e.getLongKey();
            Anim anim = e.getValue();

            BlockState state = client.world.getBlockState(anim.pos);
            Kind kind = getKind(state, state);
            if (kind == null) {
                done.add(key);
                continue;
            }

            SddConfig cfg = SddConfigManager.get();
            if (!isAnimEnabled(cfg, kind)) {
                done.add(key);
                client.worldRenderer.scheduleBlockRenders(anim.pos.getX(), anim.pos.getY(), anim.pos.getZ(),
                        anim.pos.getX(), anim.pos.getY(), anim.pos.getZ());
                continue;
            }

            float t = (float) (now - anim.startNanos) / (float) anim.durationNanos;
            if (t >= 1.0f) {
                done.add(key);
                client.worldRenderer.scheduleBlockRenders(anim.pos.getX(), anim.pos.getY(), anim.pos.getZ(),
                        anim.pos.getX(), anim.pos.getY(), anim.pos.getZ());
                continue;
            }

            float eased = smoothstep(clamp01(t));
            float angle = lerp(anim.fromDeg, anim.toDeg, eased);

            // Render the "closed" state model and rotate it ourselves
            BlockState renderState = forceClosed(state);

            int light = WorldRenderer.getLightmapCoordinates(client.world, anim.pos);

            MatrixStack ms = new MatrixStack();
            ms.push();

            ms.translate(anim.pos.getX() - cameraPos.x, anim.pos.getY() - cameraPos.y, anim.pos.getZ() - cameraPos.z);
            applyTransform(ms, renderState, kind, angle);

            brm.renderBlockAsEntity(renderState, ms, consumers, light, OverlayTexture.DEFAULT_UV);

            ms.pop();
        }

        consumers.draw();

        for (Long k : done) ANIMS.remove(k.longValue());
    }

    // =================== helpers ===================

    private static float clamp01(float v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }
    private static float lerp(float a, float b, float t) { return a + (b - a) * t; }
    private static float smoothstep(float t) { return t * t * (3f - 2f * t); }

    private static boolean isAnimEnabled(SddConfig cfg, Kind k) {
        return switch (k) {
            case DOOR -> cfg.animateDoors;
            case TRAPDOOR -> cfg.animateTrapdoors;
            case FENCE_GATE -> cfg.animateFenceGates;
        };
    }

    private static float getSpeed(SddConfig cfg, Kind k) {
        float v = switch (k) {
            case DOOR -> cfg.doorSpeed;
            case TRAPDOOR -> cfg.trapdoorSpeed;
            case FENCE_GATE -> cfg.fenceGateSpeed;
        };
        if (v < 0.2f) v = 0.2f;
        if (v > 3.0f) v = 3.0f;
        return v;
    }

    private static float baseDurationSeconds(Kind k) {
        return switch (k) {
            case DOOR -> 0.18f;
            case TRAPDOOR -> 0.16f;
            case FENCE_GATE -> 0.18f;
        };
    }

    private static Kind getKind(BlockState a, BlockState b) {
        if (a.getBlock() instanceof DoorBlock || b.getBlock() instanceof DoorBlock) return Kind.DOOR;
        if (a.getBlock() instanceof TrapdoorBlock || b.getBlock() instanceof TrapdoorBlock) return Kind.TRAPDOOR;
        if (a.getBlock() instanceof FenceGateBlock || b.getBlock() instanceof FenceGateBlock) return Kind.FENCE_GATE;
        return null;
    }

    private static Boolean getOpenNullable(BlockState s) {
        Block b = s.getBlock();
        if ((b instanceof DoorBlock || b instanceof TrapdoorBlock || b instanceof FenceGateBlock) && s.contains(Properties.OPEN)) {
            return s.get(Properties.OPEN);
        }
        return null;
    }

    private static BlockState forceClosed(BlockState s) {
        if (s.contains(Properties.OPEN)) return s.with(Properties.OPEN, false);
        return s;
    }

    /** Target angle for the given state (0 or +/- 90 degrees). */
    private static float targetAngleDeg(Kind k, BlockState state) {
        Boolean open = getOpenNullable(state);
        if (open == null || !open) return 0f;

        return switch (k) {
            case DOOR -> {
                DoorHinge hinge = state.get(Properties.DOOR_HINGE);
                yield (hinge == DoorHinge.LEFT) ? -90f : 90f;
            }
            case FENCE_GATE -> -90f;
            case TRAPDOOR -> trapdoorOpenAngle(state);
        };
    }

    private static float trapdoorOpenAngle(BlockState state) {
        Direction f = state.get(Properties.HORIZONTAL_FACING);
        BlockHalf half = state.get(Properties.BLOCK_HALF);

        float angle;
        switch (f) {
            case NORTH -> angle = -90f;
            case SOUTH -> angle = 90f;
            case WEST  -> angle = 90f;
            case EAST  -> angle = -90f;
            default -> angle = 90f;
        }

        if (half == BlockHalf.TOP) angle = -angle;
        return angle;
    }

    private static void applyTransform(MatrixStack ms, BlockState state, Kind kind, float angleDeg) {
        switch (kind) {
            case DOOR -> applyDoorTransform(ms, state, angleDeg);
            case TRAPDOOR -> applyTrapdoorTransform(ms, state, angleDeg);
            case FENCE_GATE -> applyFenceGateTransform(ms, state, angleDeg);
        }
    }

    private static void applyDoorTransform(MatrixStack ms, BlockState state, float angleDeg) {
        Direction facing = state.get(Properties.HORIZONTAL_FACING);
        DoorHinge hinge = state.get(Properties.DOOR_HINGE);

        Direction hingeDir = (hinge == DoorHinge.LEFT) ? facing.rotateYCounterclockwise() : facing.rotateYClockwise();

        double px = 0.5;
        double pz = 0.5;
        if (hingeDir == Direction.WEST)  px = 0.0;
        if (hingeDir == Direction.EAST)  px = 1.0;
        if (hingeDir == Direction.NORTH) pz = 0.0;
        if (hingeDir == Direction.SOUTH) pz = 1.0;

        ms.translate(px, 0.0, pz);
        ms.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(angleDeg));
        ms.translate(-px, 0.0, -pz);
    }

    private static void applyFenceGateTransform(MatrixStack ms, BlockState state, float angleDeg) {
        ms.translate(0.5, 0.0, 0.5);
        ms.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(angleDeg));
        ms.translate(-0.5, 0.0, -0.5);
    }

    private static void applyTrapdoorTransform(MatrixStack ms, BlockState state, float angleDeg) {
        Direction f = state.get(Properties.HORIZONTAL_FACING);
        BlockHalf half = state.get(Properties.BLOCK_HALF);

        double py = (half == BlockHalf.TOP) ? 1.0 : 0.0;

        double px = 0.5;
        double pz = 0.5;

        if (f == Direction.NORTH) pz = 0.0;
        if (f == Direction.SOUTH) pz = 1.0;
        if (f == Direction.WEST)  px = 0.0;
        if (f == Direction.EAST)  px = 1.0;

        ms.translate(px, py, pz);

        if (f == Direction.NORTH || f == Direction.SOUTH) {
            ms.multiply(RotationAxis.POSITIVE_X.rotationDegrees(angleDeg));
        } else {
            ms.multiply(RotationAxis.POSITIVE_Z.rotationDegrees(angleDeg));
        }

        ms.translate(-px, -py, -pz);
    }
}
