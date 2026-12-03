package com.dttdrt.addons.features.custom;

import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ModConfig;
import com.dttdrt.addons.core.feature.Feature;
import com.dttdrt.addons.core.log.ModLogManager;
import com.dttdrt.addons.render.HideArmorStateAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.HumanoidRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.world.entity.EquipmentSlot;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure client-side armor hiding feature for players/avatars.
 * Cancels armor and skull-helmet rendering at layer level without altering
 * render state equipment fields, leaving capes and third-party cape mods intact.
 */
public class HideArmorFeature implements Feature {

    private static final AtomicBoolean LOGGED_ARMOR_CANCEL = new AtomicBoolean(false);
    private static final AtomicBoolean LOGGED_HEAD_CANCEL = new AtomicBoolean(false);

    @Override
    public String getId() {
        return "hide_armor";
    }

    @Override
    public String getName() {
        return "Hide Armor";
    }

    @Override
    public String getCategory() {
        return "Custom";
    }

    @Override
    public boolean isEnabled() {
        return ModConfig.getInstance().hideArmorEnabled;
    }

    @Override
    public void setEnabled(boolean enabled) {
        ModConfig.getInstance().hideArmorEnabled = enabled;
        ModConfig.save();
    }

    @Override
    public void init() {
        // Driven purely by AvatarRenderStateMixin, NametagAvatarRendererMixin,
        // HumanoidArmorLayerMixin, and CustomHeadLayerMixin.
    }

    @Override
    public void clientTick(Minecraft client) {
        // No per-tick logic needed.
    }

    public static boolean shouldHidePlayer(LivingEntityRenderState state) {
        if (!WhitelistManager.isAuthorized()) {
            return false;
        }
        ModConfig cfg = ModConfig.getInstance();
        if (!cfg.hideArmorEnabled) {
            return false;
        }
        if (!(state instanceof AvatarRenderState avatarState)) {
            return false;
        }

        if (avatarState instanceof HideArmorStateAccess access && access.dttdrt$hasHideArmorIdentity()) {
            if (cfg.hideArmorSelfOnly) {
                return access.dttdrt$isHideArmorSelf();
            }
            return access.dttdrt$isHideArmorSelf()
                    || (access.dttdrt$isHideArmorPlayer() && !access.dttdrt$isHideArmorNpc());
        }

        if (cfg.hideArmorSelfOnly) {
            Minecraft mc = Minecraft.getInstance();
            return mc != null && mc.player != null && avatarState.id == mc.player.getId();
        }
        return true;
    }

    public static boolean shouldHideSlot(HumanoidRenderState state, EquipmentSlot slot) {
        if (slot == null || !shouldHidePlayer(state)) {
            return false;
        }
        ModConfig cfg = ModConfig.getInstance();
        boolean hide = switch (slot) {
            case HEAD -> cfg.hideArmorHelmet;
            case CHEST -> cfg.hideArmorChestplate;
            case LEGS -> cfg.hideArmorLeggings;
            case FEET -> cfg.hideArmorBoots;
            default -> false;
        };
        if (hide && LOGGED_ARMOR_CANCEL.compareAndSet(false, true)) {
            ModLogManager.info("HideArmor", "HumanoidArmorLayer cancel active (slot=" + slot.name()
                    + ", selfOnly=" + cfg.hideArmorSelfOnly + ")");
        }
        return hide;
    }

    public static boolean shouldHideCustomHead(LivingEntityRenderState state) {
        ModConfig cfg = ModConfig.getInstance();
        boolean hide = cfg.hideArmorHelmet && shouldHidePlayer(state);
        if (hide && LOGGED_HEAD_CANCEL.compareAndSet(false, true)) {
            ModLogManager.info("HideArmor", "CustomHeadLayer cancel active (selfOnly=" + cfg.hideArmorSelfOnly + ")");
        }
        return hide;
    }
}
