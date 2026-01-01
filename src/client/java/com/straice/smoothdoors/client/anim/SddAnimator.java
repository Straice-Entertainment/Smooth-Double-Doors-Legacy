package com.straice.smoothdoors.client.anim;

import com.straice.smoothdoors.config.SddConfig;
import com.straice.smoothdoors.config.SddConfigManager;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.block.*;
import net.minecraft.block.enums.BlockHalf;
import net.minecraft.block.enums.DoorHinge;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.*;
import net.minecraft.util.math.RotationAxis;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.BlockRenderView;

public final class SddAnimator {

    private static final MinecraftClient MC = MinecraftClient.getInstance();

    // Duración base (segundos) a speed=1.0x
    private static final float BASE_DURATION_S = 0.35f;

    private static final Long2ObjectOpenHashMap<Anim> ANIMS = new Long2ObjectOpenHashMap<>();

    private static boolean hooksInit = false;
    private static long lastNs = 0L;

    private SddAnimator() {}

    // === Hook de render (NO mixin a WorldRenderer) ===
    public static void initClientHooks() {
        if (hooksInit) return;
        hooksInit = true;

        WorldRenderEvents.LAST.register(ctx -> {
            if (MC.world == null) return;
            Vec3d camPos = ctx.camera().getPos();
            renderAll(camPos);
        });
    }

    // === API usada por mixins ===

    /** Se usa en BlockRenderManagerMixin para ocultar el bloque vanilla mientras animamos. */
    public static boolean shouldHideInChunk(BlockPos pos, BlockState state) {
        return ANIMS.containsKey(pos.asLong());
    }

    /** Se usa en ClientWorldMixin para arrancar/parar animaciones al cambiar OPEN. */
    public static void onBlockUpdate(BlockPos pos, BlockState oldState, BlockState newState) {
        Kind kind = kindOf(oldState, newState);
        if (kind == null) {
            ANIMS.remove(pos.asLong());
            return;
        }

        boolean oldOpen = isOpen(oldState);
        boolean newOpen = isOpen(newState);
        if (oldOpen == newOpen) return;

        SddConfig cfg = SddConfigManager.get();
        if (!isAnimationEnabled(cfg, kind)) {
            ANIMS.remove(pos.asLong());
            return;
        }

        float speed = speedFor(cfg, kind);
        if (speed <= 0.001f) speed = 1.0f;

        // Renderizamos SIEMPRE el modelo "cerrado" y aplicamos rotación nosotros.
        BlockState base = forceClosedModel(newState, kind);

        Anim anim = new Anim(pos.toImmutable(), base, kind, oldOpen, newOpen, speed);
        ANIMS.put(pos.asLong(), anim);
    }

    // === Render ===

    /** Render por frame (se llama desde WorldRenderEvents). */
    public static void renderAll(Vec3d camPos) {
        if (ANIMS.isEmpty() || MC.world == null) return;

        tickByTime();

        VertexConsumerProvider.Immediate consumers = MC.getBufferBuilders().getEntityVertexConsumers();
        MatrixStack matrices = new MatrixStack();

        for (Anim a : ANIMS.values()) {
            renderOne(a, camPos, matrices, consumers);
        }

        consumers.draw(); // flush
        cleanupFinished();
    }

    // === Interno ===

    private static void tickByTime() {
        long now = System.nanoTime();
        if (lastNs == 0L) lastNs = now;
        float dt = (now - lastNs) / 1_000_000_000.0f;
        lastNs = now;

        // cap por si hay alt-tab / lag
        dt = MathHelper.clamp(dt, 0.0f, 0.10f);

        for (Anim a : ANIMS.values()) {
            float duration = BASE_DURATION_S / a.speed;
            if (duration < 0.05f) duration = 0.05f;

            float step = dt / duration;
            a.t = MathHelper.clamp(a.t + step, 0.0f, 1.0f);
        }
    }

    private static void cleanupFinished() {
        ANIMS.long2ObjectEntrySet().removeIf(e -> e.getValue().t >= 1.0f);
    }

    private static void renderOne(Anim anim, Vec3d camPos, MatrixStack matrices, VertexConsumerProvider consumers) {
        if (MC.world == null) return;

        BlockPos pos = anim.pos;
        BlockState state = anim.baseState;

        matrices.push();

        // Fijo al bloque (no “pegado” a la cámara): worldPos - camPos
        matrices.translate(
                pos.getX() - camPos.x,
                pos.getY() - camPos.y,
                pos.getZ() - camPos.z
        );

        float eased = easeInOut(anim.t);
        float angleDeg = lerpAngleDeg(anim.fromOpen, anim.toOpen, eased, anim.kind, state);
        applyTransform(anim.kind, state, angleDeg, matrices);

        int light = WorldRenderer.getLightmapCoordinates((BlockRenderView) MC.world, pos);
        MC.getBlockRenderManager().renderBlockAsEntity(state, matrices, consumers, light, OverlayTexture.DEFAULT_UV);

        matrices.pop();
    }

    private static float lerpAngleDeg(boolean fromOpen, boolean toOpen, float t, Kind kind, BlockState state) {
        float a = angleFor(kind, state, fromOpen);
        float b = angleFor(kind, state, toOpen);
        return MathHelper.lerp(t, a, b);
    }

    private static float angleFor(Kind kind, BlockState state, boolean open) {
        if (!open) return 0.0f;

        switch (kind) {
            case DOOR -> {
                DoorHinge hinge = state.get(DoorBlock.HINGE);
                return (hinge == DoorHinge.RIGHT) ? -90.0f : 90.0f;
            }
            case TRAPDOOR -> {
                BlockHalf half = state.get(TrapdoorBlock.HALF);
                return (half == BlockHalf.TOP) ? -90.0f : 90.0f;
            }
            case FENCE_GATE -> {
                return 90.0f;
            }
        }
        return 0.0f;
    }

    private static void applyTransform(Kind kind, BlockState state, float angleDeg, MatrixStack matrices) {
        switch (kind) {
            case DOOR -> transformDoor(state, angleDeg, matrices);
            case TRAPDOOR -> transformTrapdoor(state, angleDeg, matrices);
            case FENCE_GATE -> transformFenceGate(state, angleDeg, matrices);
        }
    }

    private static void transformDoor(BlockState state, float angleDeg, MatrixStack matrices) {
        Direction facing = state.get(DoorBlock.FACING);
        DoorHinge hinge = state.get(DoorBlock.HINGE);

        Direction hingeSide = (hinge == DoorHinge.RIGHT) ? facing.rotateYClockwise() : facing.rotateYCounterclockwise();
        float pivotX = hingeSide.getOffsetX() == 1 ? 1.0f : (hingeSide.getOffsetX() == -1 ? 0.0f : 0.5f);
        float pivotZ = hingeSide.getOffsetZ() == 1 ? 1.0f : (hingeSide.getOffsetZ() == -1 ? 0.0f : 0.5f);

        matrices.translate(pivotX, 0.0f, pivotZ);
        matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(angleDeg));
        matrices.translate(-pivotX, 0.0f, -pivotZ);
    }

    private static void transformTrapdoor(BlockState state, float angleDeg, MatrixStack matrices) {
        Direction facing = state.get(TrapdoorBlock.FACING);

        float pivotX = facing.getOffsetX() == 1 ? 1.0f : (facing.getOffsetX() == -1 ? 0.0f : 0.5f);
        float pivotZ = facing.getOffsetZ() == 1 ? 1.0f : (facing.getOffsetZ() == -1 ? 0.0f : 0.5f);

        matrices.translate(pivotX, 0.5f, pivotZ);

        if (facing == Direction.NORTH || facing == Direction.SOUTH) {
            matrices.multiply(RotationAxis.POSITIVE_X.rotationDegrees(angleDeg));
        } else {
            matrices.multiply(RotationAxis.POSITIVE_Z.rotationDegrees(-angleDeg));
        }

        matrices.translate(-pivotX, -0.5f, -pivotZ);
    }

    private static void transformFenceGate(BlockState state, float angleDeg, MatrixStack matrices) {
        matrices.translate(0.5f, 0.0f, 0.5f);
        matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(angleDeg));
        matrices.translate(-0.5f, 0.0f, -0.5f);
    }

    private static BlockState forceClosedModel(BlockState s, Kind kind) {
        return switch (kind) {
            case DOOR -> s.with(DoorBlock.OPEN, false);
            case TRAPDOOR -> s.with(TrapdoorBlock.OPEN, false);
            case FENCE_GATE -> s.with(FenceGateBlock.OPEN, false);
        };
    }

    private static boolean isOpen(BlockState s) {
        Block b = s.getBlock();
        if (b instanceof DoorBlock) return s.get(DoorBlock.OPEN);
        if (b instanceof TrapdoorBlock) return s.get(TrapdoorBlock.OPEN);
        if (b instanceof FenceGateBlock) return s.get(FenceGateBlock.OPEN);
        return false;
    }

    private static Kind kindOf(BlockState oldState, BlockState newState) {
        Block b = newState.getBlock();
        if (b instanceof DoorBlock) return Kind.DOOR;
        if (b instanceof TrapdoorBlock) return Kind.TRAPDOOR;
        if (b instanceof FenceGateBlock) return Kind.FENCE_GATE;

        b = oldState.getBlock();
        if (b instanceof DoorBlock) return Kind.DOOR;
        if (b instanceof TrapdoorBlock) return Kind.TRAPDOOR;
        if (b instanceof FenceGateBlock) return Kind.FENCE_GATE;

        return null;
    }

    private static boolean isAnimationEnabled(SddConfig cfg, Kind kind) {
        return switch (kind) {
            case DOOR -> cfg.animateDoors;
            case TRAPDOOR -> cfg.animateTrapdoors;
            case FENCE_GATE -> cfg.animateFenceGates;
        };
    }

    private static float speedFor(SddConfig cfg, Kind kind) {
        return switch (kind) {
            case DOOR -> cfg.doorSpeed;
            case TRAPDOOR -> cfg.trapdoorSpeed;
            case FENCE_GATE -> cfg.fenceGateSpeed;
        };
    }

    private static float easeInOut(float t) {
        return t * t * (3.0f - 2.0f * t);
    }

    public enum Kind { DOOR, TRAPDOOR, FENCE_GATE }

    private static final class Anim {
        final BlockPos pos;
        final BlockState baseState;
        final Kind kind;
        final boolean fromOpen;
        final boolean toOpen;
        final float speed;

        float t; // 0..1

        Anim(BlockPos pos, BlockState baseState, Kind kind, boolean fromOpen, boolean toOpen, float speed) {
            this.pos = pos;
            this.baseState = baseState;
            this.kind = kind;
            this.fromOpen = fromOpen;
            this.toOpen = toOpen;
            this.speed = speed;
            this.t = 0.0f;
        }
    }
}
