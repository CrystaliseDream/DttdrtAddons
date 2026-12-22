package com.dttdrt.addons.mixin;

import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ModConfig;
import com.dttdrt.addons.features.nametag.NametagFeature;
import com.dttdrt.addons.render.HideArmorStateAccess;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.player.AvatarRenderer;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.entity.Avatar;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(AvatarRenderer.class)
public abstract class NametagAvatarRendererMixin {

    @Inject(
            method = "extractRenderState(Lnet/minecraft/world/entity/Avatar;Lnet/minecraft/client/renderer/entity/state/AvatarRenderState;F)V",
            at = @At("TAIL")
    )
    private void dttdrt$captureHideArmorIdentity(Avatar entity, AvatarRenderState state, float partialTick, CallbackInfo ci) {
        ModConfig cfg = ModConfig.getInstance();
        Minecraft mc = Minecraft.getInstance();
        boolean isSelf = entity instanceof LocalPlayer
                || (entity != null && mc != null && mc.player != null && entity.getId() == mc.player.getId());

        if (isSelf && cfg.hideSelfHealthTag && WhitelistManager.isAuthorized()) {
            state.scoreText = null;
        }

        if (!cfg.hideArmorEnabled) {
            return;
        }
        if (state instanceof HideArmorStateAccess access) {
            boolean isPlayer = entity instanceof Player;
            boolean isNpc = !isSelf && (!isPlayer || entity == null || entity.getUUID().version() != 4);
            access.dttdrt$setHideArmorIdentity(isPlayer, isSelf, isNpc);
        }
    }

    @Inject(method = "shouldShowName(Lnet/minecraft/world/entity/Avatar;D)Z", at = @At("HEAD"), cancellable = true)
    private void dttdrt_onShouldShowNameHead(Avatar entity, double distanceToCameraSq, CallbackInfoReturnable<Boolean> cir) {
        if (NametagFeature.isBypassingShouldShowName()) {
            return;
        }
        if (entity instanceof Player player && NametagFeature.shouldSuppressVanillaNametag(player)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(
            method = "submitNameDisplay(Lnet/minecraft/client/renderer/entity/state/AvatarRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dttdrt_onSubmitNameDisplay(
            AvatarRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            CameraRenderState cameraRenderState,
            CallbackInfo ci
    ) {
        ModConfig cfg = ModConfig.getInstance();
        Minecraft mc = Minecraft.getInstance();
        if (cfg.hideSelfHealthTag && WhitelistManager.isAuthorized()
                && mc != null && mc.player != null && state.id == mc.player.getId()) {
            state.scoreText = null;
        }
        if (!cfg.nametagEnabled) {
            return;
        }
        if (mc != null && mc.level != null && mc.level.getEntity(state.id) instanceof Player player) {
            if (NametagFeature.shouldSuppressVanillaNametag(player)) {
                ci.cancel();
            }
        }
    }
}
