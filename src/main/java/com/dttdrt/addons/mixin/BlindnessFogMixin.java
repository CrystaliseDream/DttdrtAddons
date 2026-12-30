package com.dttdrt.addons.mixin;

import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ModConfig;
import net.minecraft.client.renderer.fog.environment.BlindnessFogEnvironment;
import net.minecraft.client.renderer.fog.environment.MobEffectFogEnvironment;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.material.FogType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = MobEffectFogEnvironment.class, remap = false)
public class BlindnessFogMixin {

    @Inject(
            method = "isApplicable(Lnet/minecraft/world/level/material/FogType;Lnet/minecraft/world/entity/Entity;)Z",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private void dttdrt$hideBlindnessFog(FogType fogType, Entity entity, CallbackInfoReturnable<Boolean> cir) {
        if (WhitelistManager.isAuthorized()
                && ModConfig.getInstance().disableBlindnessFog
                && ((Object) this) instanceof BlindnessFogEnvironment) {
            cir.setReturnValue(false);
        }
    }
}
