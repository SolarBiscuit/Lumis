package com.solarbiscuit.atmosphera.lumis.color;

import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * 0.13.0: the block another block holds, for light colours. Amendments' wall lantern (and other Moonlight "mimic"
 * block entities) keeps the lantern it shows in a block entity with {@code BlockState getHeldBlock()}; its own id says
 * only "wall lantern", so every one was the neutral flame colour. Found by reflection (no compile-time dependency),
 * looked up once per block entity class. Render thread.
 */
final class HeldBlocks {
    private static final MethodHandle NONE = MethodHandles.constant(Object.class, null);

    /** One looked-up handle per block entity class; NONE once it failed. */
    private static final class Slot {
        volatile MethodHandle handle;

        Slot(MethodHandle handle) {
            this.handle = handle;
        }
    }

    /**
     * 0.14.0 (TA-15.4): a {@link ClassValue} instead of a map keyed by class, so a block entity class of a mod is not
     * kept alive by Lumis (and the lookup needs no map hashing).
     */
    private static final ClassValue<Slot> HANDLES = new ClassValue<>() {
        @Override
        protected Slot computeValue(Class<?> type) {
            return new Slot(find(type));
        }
    };

    private HeldBlocks() {
    }

    /** The held block, or null when the block entity holds none (or is not a holder). */
    static BlockState held(BlockEntity entity) {
        if (entity == null) {
            return null;
        }
        Slot slot = HANDLES.get(entity.getClass());
        MethodHandle handle = slot.handle;
        if (handle == NONE) {
            return null;
        }
        try {
            Object value = handle.invoke(entity);
            return value instanceof BlockState state && !state.isAir() ? state : null;
        } catch (Throwable t) {
            slot.handle = NONE;
            return null;
        }
    }

    private static MethodHandle find(Class<?> type) {
        try {
            var method = type.getMethod("getHeldBlock");
            if (!BlockState.class.isAssignableFrom(method.getReturnType())) {
                return NONE;
            }
            return MethodHandles.publicLookup().unreflect(method)
                    .asType(MethodType.methodType(Object.class, BlockEntity.class));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return NONE;
        }
    }
}
