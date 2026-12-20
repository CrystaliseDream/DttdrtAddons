package com.dttdrt.addons.mixin;

import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ModConfig;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Consumer;

@Mixin(value = KeyMapping.class, remap = false)
public class KeyMappingMixin {

    @Inject(
            method = "forAllKeyMappings(Lcom/mojang/blaze3d/platform/InputConstants$Key;Ljava/util/function/Consumer;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private static void dttdrt$blockUnboundKeyTrigger(
            InputConstants.Key key,
            Consumer<KeyMapping> consumer,
            CallbackInfo ci
    ) {
        if (key == null || key.equals(InputConstants.UNKNOWN)) {
            if (WhitelistManager.isAuthorized() && ModConfig.getInstance().blockUnboundKeyTrigger) {
                ci.cancel();
            }
        }
    }
}
