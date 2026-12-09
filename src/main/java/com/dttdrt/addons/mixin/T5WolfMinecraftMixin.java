package com.dttdrt.addons.mixin;

import com.dttdrt.addons.features.combat.T5WolfSolverFeature;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Pure client-side entity glowing outline hook for T5 Wolf Slayer solver.
 * Uses value = Minecraft.class intentionally so 26.2/26.3 build regex does not rewrite target to Gui.class.
 */
@Mixin(value = Minecraft.class)
public class T5WolfMinecraftMixin {

    @Inject(method = "shouldEntityAppearGlowing(Lnet/minecraft/world/entity/Entity;)Z", at = @At("HEAD"), cancellable = true, remap = false)
    private void dttdrt$onShouldEntityAppearGlowing(Entity entity, CallbackInfoReturnable<Boolean> cir) {
        if (T5WolfSolverFeature.shouldHighlightEntity(entity)) {
            cir.setReturnValue(true);
        }
    }
}
