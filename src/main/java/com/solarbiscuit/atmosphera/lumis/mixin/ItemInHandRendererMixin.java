package com.solarbiscuit.atmosphera.lumis.mixin;

import com.solarbiscuit.atmosphera.lumis.color.ColoredLight;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** First-person arms and held items (both hands) take the colour of the light at the camera. */
@Mixin(ItemInHandRenderer.class)
public abstract class ItemInHandRendererMixin {
    @ModifyVariable(method = "renderArmWithItem", at = @At("HEAD"), argsOnly = true)
    private MultiBufferSource lumis$tint(MultiBufferSource buffers) {
        MultiBufferSource out = ColoredLight.tintCamera(buffers);
        // 0.18.0 (B-020): whatever the item draws through the dispatchers uses the next tint instance.
        com.solarbiscuit.atmosphera.lumis.color.TintedBuffers.enter();
        return out;
    }

    @org.spongepowered.asm.mixin.injection.Inject(method = "renderArmWithItem", at = @At("RETURN"))
    private void lumis$drawn(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        com.solarbiscuit.atmosphera.lumis.color.TintedBuffers.exit();
    }
}
