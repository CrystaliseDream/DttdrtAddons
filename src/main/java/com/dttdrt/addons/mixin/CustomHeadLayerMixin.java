package com.dttdrt.addons.mixin;

import com.dttdrt.addons.features.custom.HideArmorFeature;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.layers.CustomHeadLayer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Cancels skull/player-head helmet rendering on matching players when helmet hiding is active.
 */
@Mixin(value = CustomHeadLayer.class, priority = 900, remap = false)
public class CustomHeadLayerMixin {

    @Inject(
            method = "submit(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;ILnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;FF)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dttdrt$hideCustomHead(
            PoseStack poseStack,
            SubmitNodeCollector submitNodeCollector,
            int packedLight,
            LivingEntityRenderState renderState,
            float yRot,
            float xRot,
            CallbackInfo ci
    ) {
        if (HideArmorFeature.shouldHideCustomHead(renderState)) {
            ci.cancel();
        }
    }
}
