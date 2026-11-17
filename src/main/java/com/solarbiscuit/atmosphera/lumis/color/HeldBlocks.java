package com.solarbiscuit.atmosphera.lumis.color;

import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.HashMap;
import java.util.Map;

/**
 * 0.13.0: the block another block holds, for light colours. Amendments' wall lantern (and other Moonlight "mimic"
 * block entities) keeps the lantern it shows in a block entity with {@code BlockState getHeldBlock()}; its own id says
 * only "wall lantern", so every one was the neutral flame colour. Found by reflection (no compile-time dependency),
 * looked up once per block entity class. Render thread.
 */
final class HeldBlocks {
    private static final Map<Class<?>, MethodHandle> HANDLES = new HashMap<>();
    private static final MethodHandle NONE = MethodHandles.constant(Object.class, null);

    private HeldBlocks() {
    }

    /** The held block, or null when the block entity holds none (or is not a holder). */
    static BlockState held(BlockEntity entity) {
        if (entity == null) {
            return null;
        }
        MethodHandle handle = HANDLES.computeIfAbsent(entity.getClass(), HeldBlocks::find);
        if (handle == NONE) {
            return null;
        }
        try {
            Object value = handle.invoke(entity);
            return value instanceof BlockState state && !state.isAir() ? state : null;
        } catch (Throwable t) {
            HANDLES.put(entity.getClass(), NONE);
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
