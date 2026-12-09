package com.dttdrt.addons.mixin;

import com.dttdrt.addons.features.combat.MuteGhastSoundsFeature;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.client.sounds.SoundManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = SoundManager.class, remap = false)
public class SoundManagerMixin {

    @Inject(
            method = "play(Lnet/minecraft/client/resources/sounds/SoundInstance;)Lnet/minecraft/client/sounds/SoundEngine$PlayResult;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private void dttdrt$onPlaySound(SoundInstance sound, CallbackInfoReturnable<SoundEngine.PlayResult> cir) {
        if (MuteGhastSoundsFeature.shouldMute(sound)) {
            cir.setReturnValue(SoundEngine.PlayResult.NOT_STARTED);
        }
    }

    @Inject(
            method = "playDelayed(Lnet/minecraft/client/resources/sounds/SoundInstance;I)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private void dttdrt$onPlayDelayedSound(SoundInstance sound, int delay, CallbackInfo ci) {
        if (MuteGhastSoundsFeature.shouldMute(sound)) {
            ci.cancel();
        }
    }
}
