package com.dttdrt.addons.features.combat;

import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ModConfig;
import com.dttdrt.addons.core.feature.Feature;
import com.dttdrt.addons.mixin.accessor.PlayerAccessor;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;

import java.util.Locale;
import java.util.Optional;

/**
 * Pure client-side port of Skytils' WitherShieldDisplay ("Wither Shield Cooldown Tracker").
 * Fixes MC 1.8.9 -> 26.2/26.3 API differences:
 * - Uses MultiPlayerGameMode.useItem / useItemOn instead of C08PacketPlayerBlockPlacement.
 * - Reads ability_scroll list from DataComponents.CUSTOM_DATA instead of legacy ExtraAttributes NBT.
 * - Uses PlayerAccessor.DATA_PLAYER_ABSORPTION_ID (plus absorption delta fallback) instead of hardcoded dataValueId == 17.
 */
public class WitherShieldFeature implements Feature {

    private static final Identifier HUD_ID =
            Identifier.fromNamespaceAndPath("dttdrtaddons", "wither_shield_hud");

    private static final int COLOR_PREFIX = 0xFFFF9000;   // Skytils CommonColors.ORANGE
    private static final int COLOR_COOLDOWN = 0xFFFF5656; // Skytils §c (nudged +1 against Hypixel shader)
    private static final int COLOR_READY = 0xFF56FF56;    // Skytils §a (nudged +1 against Hypixel shader)

    private static final long CONFIRM_WINDOW_MS = 500L;
    private static final long IMPACT_COOLDOWN_MS = 5000L;
    private static final long SHIELD_COOLDOWN_MS = 10000L;

    private static final float SHIELD_SOUND_PITCH = 0.6984127f;
    private static final float PITCH_EPSILON = 0.01f;
    private static final float VOLUME_EPSILON = 0.05f;
    private static final double MAX_SOUND_DIST_SQ = 20.25; // 4.5 blocks

    private static WitherShieldFeature instance;

    private static volatile long lastShieldUse = -1L;
    private static volatile long lastShieldClick = -1L;
    private static volatile float absorptionAtClick = 0f;

    public static WitherShieldFeature getInstance() {
        return instance;
    }

    @Override
    public String getId() {
        return "wither_shield";
    }

    @Override
    public String getName() {
        return "Wither Shield";
    }

    @Override
    public String getCategory() {
        return "Combat";
    }

    @Override
    public boolean isEnabled() {
        return WhitelistManager.isAuthorized() && ModConfig.getInstance().witherShieldEnabled;
    }

    @Override
    public void setEnabled(boolean enabled) {
        ModConfig.getInstance().witherShieldEnabled = enabled;
        if (!enabled) {
            resetState();
        }
        ModConfig.save();
    }

    @Override
    public void init() {
        instance = this;
        HudElementRegistry.attachElementAfter(
                VanillaHudElements.CHAT,
                HUD_ID,
                (graphics, deltaTracker) -> renderHud(graphics)
        );
    }

    @Override
    public void clientTick(Minecraft client) {
    }

    public static void resetState() {
        lastShieldUse = -1L;
        lastShieldClick = -1L;
        absorptionAtClick = 0f;
    }

    public static void onUseItem(Player player, InteractionHand hand) {
        if (!WhitelistManager.isAuthorized()
                || !ModConfig.getInstance().witherShieldEnabled
                || player == null
                || hand == null
                || lastShieldUse != -1L) {
            return;
        }
        ItemStack stack = player.getItemInHand(hand);
        if (stack != null && stack.is(Items.IRON_SWORD) && hasWitherShieldScroll(stack)) {
            lastShieldClick = System.currentTimeMillis();
            absorptionAtClick = player.getAbsorptionAmount();
        }
    }

    private static boolean hasWitherShieldScroll(ItemStack stack) {
        CustomData data = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY);
        if (data.isEmpty()) {
            return false;
        }
        Optional<ListTag> scrollsOpt = data.copyTag().getList("ability_scroll");
        if (scrollsOpt.isEmpty()) {
            return false;
        }
        ListTag scrolls = scrollsOpt.get();
        for (int i = 0; i < scrolls.size(); i++) {
            String s = scrolls.getString(i).orElse("");
            if ("WITHER_SHIELD_SCROLL".equals(s) || "ULTIMATE_WITHER_SCROLL".equals(s)) {
                return true;
            }
        }
        return false;
    }

    public static void onSoundPacket(ClientboundSoundPacket soundPacket) {
        if (!WhitelistManager.isAuthorized()
                || !ModConfig.getInstance().witherShieldEnabled
                || soundPacket == null
                || soundPacket.getSound() == null
                || lastShieldClick == -1L) {
            return;
        }
        SoundEvent sound = soundPacket.getSound().value();
        if (sound == null) {
            return;
        }
        String path = sound.location().getPath();
        if (!"entity.zombie_villager.cure".equals(path) && !"mob.zombie.remedy".equals(path)) {
            return;
        }
        if (Math.abs(soundPacket.getPitch() - SHIELD_SOUND_PITCH) > PITCH_EPSILON
                || Math.abs(soundPacket.getVolume() - 1.0f) > VOLUME_EPSILON) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastShieldClick > CONFIRM_WINDOW_MS) {
            lastShieldClick = -1L;
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) {
            return;
        }
        double sx = soundPacket.getX();
        double sy = soundPacket.getY();
        double sz = soundPacket.getZ();
        if ((sx != 0.0 || sy != 0.0 || sz != 0.0) && mc.player.distanceToSqr(sx, sy, sz) > MAX_SOUND_DIST_SQ) {
            return;
        }
        lastShieldUse = now;
        lastShieldClick = -1L;
    }

    public static void onEntityDataPacket(ClientboundSetEntityDataPacket dataPacket) {
        if (!WhitelistManager.isAuthorized()
                || !ModConfig.getInstance().witherShieldEnabled
                || dataPacket == null
                || lastShieldClick == -1L) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || dataPacket.id() != mc.player.getId()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastShieldClick > CONFIRM_WINDOW_MS) {
            lastShieldClick = -1L;
            return;
        }

        int absorptionDataId = PlayerAccessor.dttdrt$getAbsorptionId().id();
        boolean hasAbsorptionUpdate = false;
        for (SynchedEntityData.DataValue<?> entry : dataPacket.packedItems()) {
            if (entry != null && entry.id() == absorptionDataId) {
                hasAbsorptionUpdate = true;
                break;
            }
        }
        if (!hasAbsorptionUpdate && mc.player.getAbsorptionAmount() > absorptionAtClick + 0.01f) {
            hasAbsorptionUpdate = true;
        }
        if (hasAbsorptionUpdate) {
            lastShieldUse = now;
            lastShieldClick = -1L;
        }
    }

    private void renderHud(GuiGraphicsExtractor graphics) {
        Minecraft mc = Minecraft.getInstance();
        if (!WhitelistManager.isAuthorized()
                || mc == null
                || mc.player == null
                || mc.level == null
                || mc.options.hideGui
                || mc.screen != null) {
            return;
        }
        ModConfig cfg = ModConfig.getInstance();
        if (!cfg.witherShieldEnabled) {
            return;
        }
        renderHudAt(graphics, mc, cfg.witherShieldHudX, cfg.witherShieldHudY, cfg.witherShieldHudScale, false);
    }

    private Component buildDisplayComponent(boolean previewMode) {
        if (!previewMode && lastShieldUse != -1L) {
            long durationMs = ModConfig.getInstance().witherShieldAssumeImpact ? IMPACT_COOLDOWN_MS : SHIELD_COOLDOWN_MS;
            float diff = (lastShieldUse + durationMs - System.currentTimeMillis()) / 1000.0f;
            if (diff >= 0.0f) {
                return Component.literal("Shield: ").withStyle(Style.EMPTY.withColor(COLOR_PREFIX))
                        .append(Component.literal(String.format(Locale.ROOT, "%.2fs", diff))
                                .withStyle(Style.EMPTY.withColor(COLOR_COOLDOWN)));
            }
            lastShieldUse = -1L;
        }
        return Component.literal("Shield: ").withStyle(Style.EMPTY.withColor(COLOR_PREFIX))
                .append(Component.literal("READY").withStyle(Style.EMPTY.withColor(COLOR_READY)));
    }

    public int[] getHudBounds(Minecraft mc, float scale, boolean previewMode) {
        int baseH = 10;
        if (mc == null || mc.font == null) {
            return new int[]{Math.round(76 * scale), Math.round(baseH * scale)};
        }
        int baseW = Math.max(60, mc.font.width(buildDisplayComponent(true)));
        return new int[]{Math.round(baseW * scale), Math.round(baseH * scale)};
    }

    public void renderHudAt(GuiGraphicsExtractor graphics, Minecraft mc, int x, int y, float scale, boolean previewMode) {
        if (mc == null || mc.font == null) {
            return;
        }
        graphics.pose().pushMatrix();
        graphics.pose().translate((float) x, (float) y);
        graphics.pose().scale(scale, scale);
        graphics.text(mc.font, buildDisplayComponent(previewMode), 0, 0, 0xFFFFFFFF);
        graphics.pose().popMatrix();
    }
}
