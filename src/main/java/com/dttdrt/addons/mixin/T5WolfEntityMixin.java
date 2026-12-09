package com.dttdrt.addons.mixin;

import com.dttdrt.addons.features.combat.T5WolfSolverFeature;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Pure client-side entity outline color override for T5 Wolf Slayer solver.
 */
@Mixin(Entity.class)
public abstract class T5WolfEntityMixin {

    @Inject(method = "getTeamColor()I", at = @At("HEAD"), cancellable = true, remap = false)
    private void dttdrt$onGetTeamColor(CallbackInfoReturnable<Integer> cir) {
        int rgb = T5WolfSolverFeature.getHighlightRgb((Entity) (Object) this);
        if (rgb >= 0) {
            cir.setReturnValue(rgb);
        }
    }
}
