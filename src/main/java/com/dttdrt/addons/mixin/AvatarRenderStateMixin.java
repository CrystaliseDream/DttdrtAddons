package com.dttdrt.addons.mixin;

import com.dttdrt.addons.render.HideArmorStateAccess;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Attaches player/self/NPC identity flags directly onto AvatarRenderState.
 */
@Mixin(value = AvatarRenderState.class, remap = false)
public class AvatarRenderStateMixin implements HideArmorStateAccess {

    @Unique
    private boolean dttdrt$hideArmorCaptured = false;

    @Unique
    private boolean dttdrt$hideArmorPlayer = false;

    @Unique
    private boolean dttdrt$hideArmorSelf = false;

    @Unique
    private boolean dttdrt$hideArmorNpc = false;

    @Override
    public void dttdrt$setHideArmorIdentity(boolean isPlayer, boolean isSelf, boolean isNpc) {
        this.dttdrt$hideArmorCaptured = true;
        this.dttdrt$hideArmorPlayer = isPlayer;
        this.dttdrt$hideArmorSelf = isSelf;
        this.dttdrt$hideArmorNpc = isNpc;
    }

    @Override
    public boolean dttdrt$hasHideArmorIdentity() {
        return this.dttdrt$hideArmorCaptured;
    }

    @Override
    public boolean dttdrt$isHideArmorPlayer() {
        return this.dttdrt$hideArmorPlayer;
    }

    @Override
    public boolean dttdrt$isHideArmorSelf() {
        return this.dttdrt$hideArmorSelf;
    }

    @Override
    public boolean dttdrt$isHideArmorNpc() {
        return this.dttdrt$hideArmorNpc;
    }
}
