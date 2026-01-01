package com.straice.smoothdoors.client.anim;

import com.straice.smoothdoors.config.SddConfig;
import com.straice.smoothdoors.config.SddConfigManager;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.block.TrapdoorBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.render.block.BlockRenderManager;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RotationAxis;
import net.minecraft.util.math.Vec3d;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

public final class SddAnimator {

    private SddAnimator() {}

    private enum Kind { DOOR, TRAPDOOR, FENCE_GATE }

    private static final Map<BlockPos, Anim> ANIMS = new HashMap<>();
    private static long lastNs = -1;

    private static float frameDtSeconds() {
        long now = System.nanoTime();
        if (lastNs < 0) {
            lastNs = now;
            return 0f;
        }
        long d = now - lastNs;
        lastNs = now;

        float dt = d / 1_000_000_000f;
        if (dt > 0.1f) dt = 0.1f;
        if (dt < 0f) dt = 0f;
        return dt;
    }

    private static boolean isDoor(BlockState s) { return s.getBlock() instanceof DoorBlock; }
    private static boolean isTrapdoor(BlockState s) { return s.getBlock() instanceof TrapdoorBlock; }
    private static boolean isFenceGate(BlockState s) { return s.getBlock() instanceof FenceGateBlock; }

    private static Kind kindOf(BlockState s) {
        if (isDoor(s)) return Kind.DOOR;
        if (isTrapdoor(s)) return Kind.TRAPDOOR;
        if (isFenceGate(s)) return Kind.FENCE_GATE;
        return null;
    }

    private static boolean getOpen(BlockState s) {
        return s.contains(Properties.OPEN) && s.get(Properties.OPEN);
    }

    private static BlockState withOpen(BlockState s, boolean open) {
        return s.contains(Properties.OPEN) ? s.with(Properties.OPEN, open) : s;
    }

    private static float getSpeed(SddConfig cfg, Kind kind) {
        return switch (kind) {
            case DOOR -> cfg.doorSpeed;
            case TRAPDOOR -> cfg.trapdoorSpeed;
            case FENCE_GATE -> cfg.fenceGateSpeed;
        };
    }

    private static boolean isEnabled(SddConfig cfg, Kind kind) {
        return switch (kind) {
            case DOOR -> cfg.animateDoors;
            case TRAPDOOR -> cfg.animateTrapdoors;
            case FENCE_GATE -> cfg.animateFenceGates;
        };
    }

    public static void onBlockUpdate(BlockPos pos, BlockState oldState, BlockState newState) {
        SddConfig cfg = SddConfigManager.get();
        Kind kind = kindOf(newState);
        if (kind == null) return;
        if (!isEnabled(cfg, kind)) return;

        Block oldB = oldState.getBlock();
        Block newB = newState.getBlock();
        if (oldB != newB) return;

        boolean oldOpen = getOpen(oldState);
        boolean newOpen = getOpen(newState);
        if (oldOpen == newOpen) return;

        BlockState baseClosed = withOpen(newState, false);
        ANIMS.put(pos.toImmutable(), new Anim(kind, pos.toImmutable(), baseClosed, newOpen));
    }

    public static boolean shouldHideInChunk(BlockPos pos, BlockState state) {
        Anim a = ANIMS.get(pos);
        if (a == null) return false;

        SddConfig cfg = SddConfigManager.get();
        if (!isEnabled(cfg, a.kind)) return false;

        return kindOf(state) == a.kind;
    }

    public static void renderAll(Vec3d camPos) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null) {
            ANIMS.clear();
            lastNs = -1;
            return;
        }

        float dt = frameDtSeconds();
        if (dt <= 0f && ANIMS.isEmpty()) return;

        SddConfig cfg = SddConfigManager.get();
        var consumers = client.getBufferBuilders().getEntityVertexConsumers();
        BlockRenderManager brm = client.getBlockRenderManager();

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

    private static float smoothStep(float t) {
        return t * t * (3f - 2f * t);
    }

    private static void renderOne(MinecraftClient client,
                                  BlockRenderManager brm,
                                  net.minecraft.client.render.VertexConsumerProvider.Immediate consumers,
                                  Vec3d camPos,
                                  Anim a,
                                  float open01) {

        BlockState worldState = client.world.getBlockState(a.pos);
        if (kindOf(worldState) != a.kind) return;

        MatrixStack matrices = new MatrixStack();

        double rx = a.pos.getX() - camPos.x;
        double ry = a.pos.getY() - camPos.y;
        double rz = a.pos.getZ() - camPos.z;
        matrices.translate(rx, ry, rz);

        int light = WorldRenderer.getLightmapCoordinates(client.world, a.pos);

        switch (a.kind) {
            case DOOR -> applyDoorTransform(matrices, worldState, open01);
            case TRAPDOOR -> applyTrapdoorTransform(matrices, worldState, open01);
            case FENCE_GATE -> applyFenceGateTransform(matrices, worldState, open01);
        }

        brm.renderBlockAsEntity(a.baseClosed, matrices, consumers, light, OverlayTexture.DEFAULT_UV);
    }

    private static void applyDoorTransform(MatrixStack matrices, BlockState worldState, float open01) {
        float angle = 90f * open01;

        var facing = worldState.get(Properties.HORIZONTAL_FACING);
        var hinge = worldState.get(Properties.DOOR_HINGE);

        float dir = (hinge == net.minecraft.block.enums.DoorHinge.LEFT) ? 1f : -1f;

        float pivotX = 0f;
        float pivotZ = 0f;

        // FIX: switch completo para Direction (incluye UP/DOWN)
        switch (facing) {
            case NORTH -> pivotX = (hinge == net.minecraft.block.enums.DoorHinge.LEFT) ? 0f : 1f;
            case SOUTH -> pivotX = (hinge == net.minecraft.block.enums.DoorHinge.LEFT) ? 1f : 0f;
            case EAST  -> pivotZ = (hinge == net.minecraft.block.enums.DoorHinge.LEFT) ? 0f : 1f;
            case WEST  -> pivotZ = (hinge == net.minecraft.block.enums.DoorHinge.LEFT) ? 1f : 0f;
            case UP, DOWN -> {
                // No debería ocurrir en puertas, pero evita warning del compilador
            }
        }

        matrices.translate(pivotX, 0.0, pivotZ);
        matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(dir * angle));
        matrices.translate(-pivotX, 0.0, -pivotZ);
    }

    private static void applyTrapdoorTransform(MatrixStack matrices, BlockState worldState, float open01) {
        float angle = 90f * open01;

        var facing = worldState.get(Properties.HORIZONTAL_FACING);
        var half = worldState.get(Properties.BLOCK_HALF); // TOP/BOTTOM

        float sign = (half == net.minecraft.block.enums.BlockHalf.BOTTOM) ? -1f : 1f;
        float pivotY = (half == net.minecraft.block.enums.BlockHalf.BOTTOM) ? 0f : 1f;

        // Ya estaba completo, lo dejo igual
        switch (facing) {
            case NORTH -> {
                float pivotZ = 0f;
                matrices.translate(0, pivotY, pivotZ);
                matrices.multiply(RotationAxis.POSITIVE_X.rotationDegrees(sign * angle));
                matrices.translate(0, -pivotY, -pivotZ);
            }
            case SOUTH -> {
                float pivotZ = 1f;
                matrices.translate(0, pivotY, pivotZ);
                matrices.multiply(RotationAxis.POSITIVE_X.rotationDegrees(-sign * angle));
                matrices.translate(0, -pivotY, -pivotZ);
            }
            case WEST -> {
                float pivotX = 0f;
                matrices.translate(pivotX, pivotY, 0);
                matrices.multiply(RotationAxis.POSITIVE_Z.rotationDegrees(-sign * angle));
                matrices.translate(-pivotX, -pivotY, 0);
            }
            case EAST -> {
                float pivotX = 1f;
                matrices.translate(pivotX, pivotY, 0);
                matrices.multiply(RotationAxis.POSITIVE_Z.rotationDegrees(sign * angle));
                matrices.translate(-pivotX, -pivotY, 0);
            }
            case UP, DOWN -> {
                // No aplicable
            }
        }
    }

    private static void applyFenceGateTransform(MatrixStack matrices, BlockState worldState, float open01) {
        float angle = 90f * open01;
        var facing = worldState.get(Properties.HORIZONTAL_FACING);

        // FIX: switch completo para Direction (incluye UP/DOWN)
        float dir = switch (facing) {
            case NORTH, EAST -> 1f;
            case SOUTH, WEST -> -1f;
            case UP, DOWN -> 1f; // no debería ocurrir
        };

        matrices.translate(0.5, 0.0, 0.5);
        matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(dir * angle));
        matrices.translate(-0.5, 0.0, -0.5);
    }

    private static final class Anim {
        final Kind kind;
        final BlockPos pos;
        final BlockState baseClosed;
        final boolean toOpen;
        float time = 0f;

        Anim(Kind kind, BlockPos pos, BlockState baseClosed, boolean toOpen) {
            this.kind = kind;
            this.pos = pos;
            this.baseClosed = baseClosed;
            this.toOpen = toOpen;
        }
    }
}
