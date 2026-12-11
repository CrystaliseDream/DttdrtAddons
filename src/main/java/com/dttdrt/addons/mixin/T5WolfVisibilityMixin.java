package com.dttdrt.addons.mixin;

import com.dttdrt.addons.features.combat.T5WolfSolverFeature;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Pure client-side entity visibility filter for hiding fake T5 Wolf Slayer chiefs and their nametags.
 */
@Mixin(LevelExtractor.class)
public class T5WolfVisibilityMixin {

    @Inject(
            method = "isEntityVisible(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDD)Z",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private void dttdrt$onIsEntityVisible(Entity entity, Frustum frustum, double camX, double camY, double camZ, CallbackInfoReturnable<Boolean> cir) {
        if (T5WolfSolverFeature.shouldHideEntity(entity)) {
            cir.setReturnValue(false);
        }
    }
}
