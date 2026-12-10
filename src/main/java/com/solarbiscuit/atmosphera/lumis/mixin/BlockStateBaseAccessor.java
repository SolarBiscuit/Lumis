package com.solarbiscuit.atmosphera.lumis.mixin;

import net.minecraft.world.level.block.state.BlockBehaviour;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 0.14.0 (R-1): the cached light emission of a block state, written by {@link com.solarbiscuit.atmosphera.lumis.coral.CoralLight}
 * once tags load (coral plants and fans give light). Common: it runs on a dedicated server too. Writing the cached
 * field costs nothing on the light engine's path, which reads the field as before.
 */
@Mixin(BlockBehaviour.BlockStateBase.class)
public interface BlockStateBaseAccessor {
    @Mutable
    @Accessor("lightEmission")
    void lumis$setLightEmission(int level);
}
