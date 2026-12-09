package com.dttdrt.addons.features.combat;

import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ModConfig;
import com.dttdrt.addons.core.feature.Feature;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.resources.Identifier;

import java.util.Locale;

/**
 * Pure client-side toggle that suppresses vanilla Ghast / Ghastling / Happy Ghast
 * sound effects locally without altering any network packets or server state.
 */
public class MuteGhastSoundsFeature implements Feature {

    @Override
    public String getId() {
        return "mute_ghast_sounds";
    }

    @Override
    public String getName() {
        return "Mute Ghast Sounds";
    }

    @Override
    public String getCategory() {
        return "combat";
    }

    @Override
    public void init() {
    }

    @Override
    public void clientTick(Minecraft client) {
    }

    @Override
    public boolean isEnabled() {
        return ModConfig.getInstance().muteGhastSoundsEnabled;
    }

    @Override
    public void setEnabled(boolean enabled) {
        ModConfig.getInstance().muteGhastSoundsEnabled = enabled;
        ModConfig.save();
    }

    public static boolean shouldMute(SoundInstance sound) {
        if (sound == null || !WhitelistManager.isAuthorized() || !ModConfig.getInstance().muteGhastSoundsEnabled) {
            return false;
        }
        Identifier id = sound.getIdentifier();
        if (id == null) {
            return false;
        }
        String path = id.getPath().toLowerCase(Locale.ROOT);
        return path.startsWith("entity.ghast.")
                || path.startsWith("entity.ghastling.")
                || path.startsWith("entity.happy_ghast.")
                || "entity.parrot.imitate.ghast".equals(path);
    }
}
