package com.dttdrt.addons.render;

/**
 * Duck interface implemented on AvatarRenderState via Mixin to preserve
 * player/self/NPC identity across state extraction and layer rendering.
 */
public interface HideArmorStateAccess {

    void dttdrt$setHideArmorIdentity(boolean isPlayer, boolean isSelf, boolean isNpc);

    boolean dttdrt$hasHideArmorIdentity();

    boolean dttdrt$isHideArmorPlayer();

    boolean dttdrt$isHideArmorSelf();

    boolean dttdrt$isHideArmorNpc();
}
