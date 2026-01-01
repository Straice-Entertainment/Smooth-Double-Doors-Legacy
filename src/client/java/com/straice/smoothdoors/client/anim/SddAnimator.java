package com.straice.smoothdoors.client.anim;

import com.straice.smoothdoors.config.SddConfig;
import com.straice.smoothdoors.config.SddConfigManager;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.block.*;
import net.minecraft.block.enums.BlockHalf;
import net.minecraft.block.enums.DoorHinge;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.*;
import net.minecraft.util.math.RotationAxis;
import net.minecraft.world.BlockRenderView;
import net.minecraft.world.World;

public final class SddAnimator {

    private static final MinecraftClient MC = MinecraftClient.getInstance();

    // Duración base (segundos) a speed=1.0x
    private static final float BASE_DURATION_S = 0.35f;
    private static final float MIN_DURATION_S  = 0.05f;

    private static final Long2ObjectOpenHashMap<Anim> ANIMS = new Long2ObjectOpenHashMap<>();
    private static boolean hooksInit = false;

    private SddAnimator() {}

    /**
     * Llamar desde SmoothDoubleDoorsClient.onInitializeClient()
     * (evita mixins a WorldRenderer y firmas rotas).
     */
    public static void initClientHooks() {
        if (hooksInit) return;
        hooksInit = true;

        // Render cada frame
        WorldRenderEvents.END.register(ctx -> {
            if (MC.world == null || ANIMS.isEmpty()) return;

            Vec3d camPos = ctx.camera().getPos();
            float tickDelta = MC.getRenderTickCounter().getTickProgress(true);

            renderAll(camPos, tickDelta);
        });
    }

    // === API que usan tus mixins ===

    /** Se usa en BlockRenderManagerMixin para NO meter el modelo vanilla en el chunk mientras animamos. */
    public static boolean shouldHideInChunk(BlockPos pos, BlockState state) {
        return ANIMS.containsKey(pos.asLong());
    }

    /**
     * Se llama desde tu WorldMixin (scheduleBlockRerenderIfNeeded).
     * Arranca/actualiza animaciones.
     */
    public static void onBlockUpdate(BlockPos pos, BlockState oldState, BlockState newState) {
        if (MC.world == null) return;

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
            // por seguridad, limpia este pos y (si es puerta) también su otra mitad
            removeWithPairIfDoor(pos, newState);
            return;
        }

        float speed = speedFor(cfg, kind);
        if (speed <= 0.001f) speed = 1.0f;

        long startNs = System.nanoTime();

        if (kind == Kind.DOOR) {
            // IMPORTANTÍSIMO:
            // 1) animar SIEMPRE LAS 2 MITADES (upper+lower) para que no quede “puerta vanilla” encima
            // 2) si cfg.connectDoors está ON, arrancar también la puerta gemela con el MISMO startNs para que vayan a la vez
            startDoorAnimationWithPairs(cfg, pos, oldOpen, newOpen, speed, startNs);
            return;
        }

        // Trapdoor / Fence gate (1 bloque)
        BlockState base = forceClosedModel(newState, kind);
        putOrReplaceAnim(pos, base, kind, oldOpen, newOpen, speed, startNs);
        ensureRerender(pos);
    }

    // === Render ===

    public static void renderAll(Vec3d camPos, float tickDelta) {
        if (MC.world == null || ANIMS.isEmpty()) return;

        VertexConsumerProvider.Immediate consumers = MC.getBufferBuilders().getEntityVertexConsumers();
        MatrixStack matrices = new MatrixStack();

        long nowNs = System.nanoTime();

        for (Anim a : ANIMS.values()) {
            float t = a.progress01(nowNs);
            renderOne(a, t, camPos, matrices, consumers);
        }

        consumers.draw();
        cleanupFinished(nowNs);
    }

    // === Interno ===

    private static void renderOne(Anim anim, float t, Vec3d camPos, MatrixStack matrices, VertexConsumerProvider consumers) {
        if (MC.world == null) return;

        BlockPos pos = anim.pos;
        BlockState state = anim.baseState;

        matrices.push();

        // Fijado al bloque (NO a la cámara): world -> camera-relative
        matrices.translate(
                pos.getX() - camPos.x,
                pos.getY() - camPos.y,
                pos.getZ() - camPos.z
        );

        float eased = easeInOut(t);
        float angleDeg = lerpAngleDeg(anim.fromOpen, anim.toOpen, eased, anim.kind, state);
        applyTransform(anim.kind, state, angleDeg, matrices);

        int light = WorldRenderer.getLightmapCoordinates((BlockRenderView) MC.world, pos);
        MC.getBlockRenderManager().renderBlockAsEntity(state, matrices, consumers, light, OverlayTexture.DEFAULT_UV);

        matrices.pop();
    }

    private static void cleanupFinished(long nowNs) {
        if (ANIMS.isEmpty() || MC.world == null) return;

        // Cuando termina una animación, hay que forzar rerender para que el chunk vuelva a incluir el bloque vanilla final.
        ANIMS.long2ObjectEntrySet().removeIf(e -> {
            Anim a = e.getValue();
            if (!a.isFinished(nowNs)) return false;

            ensureRerender(a.pos);
            return true;
        });
    }

    private static void putOrReplaceAnim(BlockPos pos, BlockState base, Kind kind,
                                         boolean fromOpen, boolean toOpen,
                                         float speed, long startNs) {

        Anim anim = new Anim(pos.toImmutable(), base, kind, fromOpen, toOpen, speed, startNs);
        ANIMS.put(pos.asLong(), anim);
    }

    private static void removeWithPairIfDoor(BlockPos pos, BlockState state) {
        ANIMS.remove(pos.asLong());

        if (!(state.getBlock() instanceof DoorBlock) || MC.world == null) return;
        BlockPos other = otherDoorHalfPos(pos, state);
        if (other != null) ANIMS.remove(other.asLong());
    }

    private static void startDoorAnimationWithPairs(SddConfig cfg, BlockPos anyHalfPos,
                                                    boolean fromOpen, boolean toOpen,
                                                    float speed, long startNs) {
        if (MC.world == null) return;

        // Normaliza a LOWER para encontrar gemela de doble puerta de forma estable
        BlockPos lowerPos = anyHalfPos;
        BlockState anyStateNow = MC.world.getBlockState(anyHalfPos);

        if (!(anyStateNow.getBlock() instanceof DoorBlock)) return;

        if (anyStateNow.get(DoorBlock.HALF) == DoubleBlockHalf.UPPER) {
            lowerPos = anyHalfPos.down();
        }

        BlockState lowerState = MC.world.getBlockState(lowerPos);
        if (!(lowerState.getBlock() instanceof DoorBlock)) {
            // fallback: al menos animar la mitad recibida
            putOrReplaceAnim(anyHalfPos, forceClosedModel(anyStateNow, Kind.DOOR), Kind.DOOR, fromOpen, toOpen, speed, startNs);
            ensureRerender(anyHalfPos);
            return;
        }

        // 1) Esta puerta: lower + upper
        startDoorBothHalves(lowerPos, lowerState, fromOpen, toOpen, speed, startNs);

        // 2) Doble puerta (gemela), sincronizada
        if (cfg.connectDoors) {
            BlockPos otherLower = findDoubleDoorOtherLower(lowerPos, lowerState);
            if (otherLower != null) {
                BlockState otherLowerState = MC.world.getBlockState(otherLower);
                // Solo si sigue siendo puerta
                if (otherLowerState.getBlock() instanceof DoorBlock) {
                    startDoorBothHalves(otherLower, otherLowerState, fromOpen, toOpen, speed, startNs);

                    // Forzamos rerender ya, aunque la gemela cambie un tick después: evita ver la puerta vanilla encima.
                    ensureRerender(otherLower);
                    BlockPos otherUpper = otherLower.up();
                    ensureRerender(otherUpper);
                }
            }
        }

        // Forzamos rerender de esta puerta ya
        ensureRerender(lowerPos);
        ensureRerender(lowerPos.up());
    }

    private static void startDoorBothHalves(BlockPos lowerPos, BlockState lowerState,
                                            boolean fromOpen, boolean toOpen,
                                            float speed, long startNs) {
        if (MC.world == null) return;

        // LOWER
        BlockState baseLower = forceClosedModel(lowerState, Kind.DOOR);
        putOrReplaceAnim(lowerPos, baseLower, Kind.DOOR, fromOpen, toOpen, speed, startNs);

        // UPPER (si existe)
        BlockPos upperPos = lowerPos.up();
        BlockState upperState = MC.world.getBlockState(upperPos);
        if (upperState.getBlock() instanceof DoorBlock) {
            BlockState baseUpper = forceClosedModel(upperState, Kind.DOOR);
            putOrReplaceAnim(upperPos, baseUpper, Kind.DOOR, fromOpen, toOpen, speed, startNs);
        }
    }

    /**
     * Encuentra la otra puerta (LOWER) de una doble puerta.
     * Regla:
     * - misma FACING
     * - hinge opuesto
     * - vecina en el lado “no bisagra” (donde se juntan)
     */
    private static BlockPos findDoubleDoorOtherLower(BlockPos lowerPos, BlockState lowerState) {
        if (MC.world == null) return null;

        if (!(lowerState.getBlock() instanceof DoorBlock)) return null;
        if (lowerState.get(DoorBlock.HALF) != DoubleBlockHalf.LOWER) return null;

        Direction facing = lowerState.get(DoorBlock.FACING);
        DoorHinge hinge  = lowerState.get(DoorBlock.HINGE);

        // Si mi bisagra está a la IZQ, mi “lado de unión” es a la DCHA (clockwise), y viceversa.
        Direction joinSide = (hinge == DoorHinge.LEFT) ? facing.rotateYClockwise()
                                                      : facing.rotateYCounterclockwise();

        BlockPos otherLower = lowerPos.offset(joinSide);
        BlockState other = MC.world.getBlockState(otherLower);

        if (!(other.getBlock() instanceof DoorBlock)) return null;
        if (other.get(DoorBlock.HALF) != DoubleBlockHalf.LOWER) return null;
        if (other.get(DoorBlock.FACING) != facing) return null;

        DoorHinge otherHinge = other.get(DoorBlock.HINGE);
        if (otherHinge == hinge) return null; // deben ser opuestas

        return otherLower;
    }

    private static BlockPos otherDoorHalfPos(BlockPos pos, BlockState state) {
        if (!(state.getBlock() instanceof DoorBlock)) return null;
        return (state.get(DoorBlock.HALF) == DoubleBlockHalf.UPPER) ? pos.down() : pos.up();
    }

    private static void ensureRerender(BlockPos pos) {
        if (MC.world == null) return;

        // Esta existe (la estás mixineando). Esto fuerza al motor a reconstruir el chunk.
        World w = MC.world;
        BlockState s = w.getBlockState(pos);
        w.scheduleBlockRerenderIfNeeded(pos, s, s);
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
                Direction facing = state.get(DoorBlock.FACING);
                DoorHinge hinge = state.get(DoorBlock.HINGE);

                // Igual que vanilla (en shapes): al abrir, la “dirección efectiva” rota ±90 según hinge.
                Direction openDir = (hinge == DoorHinge.LEFT) ? facing.rotateYClockwise()
                                                              : facing.rotateYCounterclockwise();

                float yawClosed = Direction.getHorizontalDegreesOrThrow(facing);
                float yawOpen   = Direction.getHorizontalDegreesOrThrow(openDir);

                return MathHelper.wrapDegrees(yawOpen - yawClosed); // +90 o -90
            }
            case TRAPDOOR -> {
                // (lo afinamos luego) 90º
                return 90.0f;
            }
            case FENCE_GATE -> {
                // (lo afinamos luego) 90º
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
        DoorHinge hinge  = state.get(DoorBlock.HINGE);

        // Bisagra en el borde IZQ/DCHA relativo a facing
        Direction hingeSide = (hinge == DoorHinge.LEFT) ? facing.rotateYCounterclockwise()
                                                        : facing.rotateYClockwise();

        float pivotX = (hingeSide == Direction.EAST) ? 1.0f : (hingeSide == Direction.WEST ? 0.0f : 0.5f);
        float pivotZ = (hingeSide == Direction.SOUTH) ? 1.0f : (hingeSide == Direction.NORTH ? 0.0f : 0.5f);

        matrices.translate(pivotX, 0.0f, pivotZ);
        matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(angleDeg));
        matrices.translate(-pivotX, 0.0f, -pivotZ);
    }

    private static void transformTrapdoor(BlockState state, float angleDeg, MatrixStack matrices) {
        Direction facing = state.get(TrapdoorBlock.FACING);

        float pivotX = (facing == Direction.EAST) ? 1.0f : (facing == Direction.WEST ? 0.0f : 0.5f);
        float pivotZ = (facing == Direction.SOUTH) ? 1.0f : (facing == Direction.NORTH ? 0.0f : 0.5f);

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
        return t * t * (3.0f - 2.0f * t); // smoothstep
    }

    public enum Kind { DOOR, TRAPDOOR, FENCE_GATE }

    private static final class Anim {
        final BlockPos pos;
        final BlockState baseState;
        final Kind kind;
        final boolean fromOpen;
        final boolean toOpen;
        final float speed;
        final long startNs;
        final long durationNs;

        Anim(BlockPos pos, BlockState baseState, Kind kind,
             boolean fromOpen, boolean toOpen, float speed, long startNs) {

            this.pos = pos;
            this.baseState = baseState;
            this.kind = kind;
            this.fromOpen = fromOpen;
            this.toOpen = toOpen;
            this.speed = speed;
            this.startNs = startNs;

            float dur = BASE_DURATION_S / Math.max(0.001f, speed);
            if (dur < MIN_DURATION_S) dur = MIN_DURATION_S;
            this.durationNs = (long) (dur * 1_000_000_000L);
        }

        float progress01(long nowNs) {
            long dt = nowNs - startNs;
            if (dt <= 0) return 0.0f;
            if (dt >= durationNs) return 1.0f;
            return (float) dt / (float) durationNs;
        }

        boolean isFinished(long nowNs) {
            return nowNs - startNs >= durationNs;
        }
    }
}
