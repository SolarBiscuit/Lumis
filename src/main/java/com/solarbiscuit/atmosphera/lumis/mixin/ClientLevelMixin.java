package com.solarbiscuit.atmosphera.lumis.mixin;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Block changes on the client (packets and the player's own), for the light-colour emitter index (the sun-shadow
 * heightfield is AtmospheraLib's column field since Lumis 0.7.0); and sections whose light arrived from the server (light packets), for the light-colour volume.
 */
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {
    @Inject(method = "sendBlockUpdated", at = @At("HEAD"))
    private void lumis$blockChanged(BlockPos pos, BlockState oldState, BlockState newState, int flags, CallbackInfo ci) {
        // 0.18.0 (B-012): only the world being played (a mod may tick a second client level), on the render thread.
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        if ((Object) this != mc.level) {
            return;
        }
        if (com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread()) {
            lumis$changed(pos, oldState, newState);
        } else {
            BlockPos at = pos.immutable();
            mc.execute(() -> lumis$changed(at, oldState, newState));
        }
    }

    @org.spongepowered.asm.mixin.Unique
    private static void lumis$changed(BlockPos pos, BlockState oldState, BlockState newState) {
        com.solarbiscuit.atmosphera.lumis.color.ColoredLight.onBlockChanged(pos, oldState, newState);
        // 0.12.0: the near-field occupancy volume (sun through windows).
        com.solarbiscuit.atmosphera.lumis.shadow.OccupancyVolume.onBlockChanged(pos, oldState, newState);
    }

    @Inject(method = "setSectionDirtyWithNeighbors", at = @At("HEAD"))
    private void lumis$lightArrived(int x, int y, int z, CallbackInfo ci) {
        if ((Object) this == net.minecraft.client.Minecraft.getInstance().level) {
            com.solarbiscuit.atmosphera.lumis.color.ColoredLight.onLightChanged(x, y, z, true);
        }
    }
}
