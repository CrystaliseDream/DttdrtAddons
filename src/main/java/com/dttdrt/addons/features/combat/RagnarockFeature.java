package com.dttdrt.addons.features.combat;

import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ModConfig;
import com.dttdrt.addons.core.feature.Feature;
import com.dttdrt.addons.util.NotificationUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ragnarock Axe cast & cancel alerts using Odin's exact strength formula ((int)(loreStrength * 1.5)),
 * title style, and chat format, with fixes for MC 26.2/26.3:
 * - Strips literal formatting codes from item lore before matching "Strength: +<N>".
 * - Matches all wolf death variants (entity.wolf.death, entity.wolf_*.death) plus legacy mob.wolf_howl*.
 * - Applies pitch epsilon tolerance and distance guard so nearby players do not trigger false alerts.
 * - Executes HUD title & sound playback safely on the main client thread.
 * - Detects both chat cancellation messages and Action Bar "CANCELLED" interruptions.
 */
public class RagnarockFeature implements Feature {

    private static final Pattern CANCEL_CHAT_PATTERN = Pattern.compile(
            "Ragnarock was cancelled due to (?:being hit|taking damage)!"
    );
    private static final Pattern STRENGTH_LINE_PATTERN = Pattern.compile("Strength:\\s*\\+([0-9,]+)");
    private static final Pattern FORMATTING_CODE_PATTERN = Pattern.compile("\u00A7.");

    private static final float RAGNAROCK_PITCH = 1.4920635f;
    private static final float PITCH_EPSILON = 0.005f;
    private static final double MAX_SOUND_DIST_SQ = 20.25; // 4.5 blocks
    private static final long DEBOUNCE_MS = 1500L;
    private static final long ACTION_BAR_WINDOW_MS = 3500L;

    private static long lastHeldRagMs = 0L;
    private static long lastCastAlertMs = 0L;
    private static long lastCancelAlertMs = 0L;

    @Override
    public String getId() {
        return "ragnarock";
    }

    @Override
    public String getName() {
        return "Ragnarock";
    }

    @Override
    public String getCategory() {
        return "Combat";
    }

    @Override
    public boolean isEnabled() {
        return ModConfig.getInstance().ragnarockEnabled;
    }

    @Override
    public void setEnabled(boolean enabled) {
        ModConfig.getInstance().ragnarockEnabled = enabled;
        ModConfig.save();
    }

    @Override
    public void init() {
    }

    @Override
    public void clientTick(Minecraft client) {
        if (!WhitelistManager.isAuthorized() || !ModConfig.getInstance().ragnarockEnabled) {
            return;
        }
        if (client != null && client.player != null && isRagnarockAxe(client.player.getMainHandItem())) {
            lastHeldRagMs = System.currentTimeMillis();
        }
    }

    public static void onSoundPacket(ClientboundSoundPacket soundPacket) {
        if (!WhitelistManager.isAuthorized()
                || !ModConfig.getInstance().ragnarockEnabled
                || soundPacket == null
                || soundPacket.getSound() == null) {
            return;
        }
        SoundEvent sound = soundPacket.getSound().value();
        if (sound == null || !isWolfCastSound(sound.location())) {
            return;
        }
        if (Math.abs(soundPacket.getPitch() - RAGNAROCK_PITCH) > PITCH_EPSILON) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) {
            return;
        }
        double sx = soundPacket.getX();
        double sy = soundPacket.getY();
        double sz = soundPacket.getZ();
        if (!mc.isSameThread()) {
            mc.execute(() -> handleCastSoundOnMainThread(mc, sx, sy, sz));
        } else {
            handleCastSoundOnMainThread(mc, sx, sy, sz);
        }
    }

    private static void handleCastSoundOnMainThread(Minecraft mc, double sx, double sy, double sz) {
        if (mc.player == null || !ModConfig.getInstance().ragnarockEnabled) {
            return;
        }
        if ((sx != 0.0 || sy != 0.0 || sz != 0.0) && mc.player.distanceToSqr(sx, sy, sz) > MAX_SOUND_DIST_SQ) {
            return;
        }
        ItemStack mainHand = mc.player.getMainHandItem();
        if (!isRagnarockAxe(mainHand)) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastCastAlertMs < DEBOUNCE_MS) {
            return;
        }
        lastCastAlertMs = now;

        ModConfig cfg = ModConfig.getInstance();
        if (cfg.ragnarockCastAlert) {
            showOdinTitleAlert(mc, "\u00A7aCasted Rag");
        }
        int strengthGained = (int) (extractOdinStrength(mainHand) * 1.5);
        if (cfg.ragnarockStrengthMessage) {
            NotificationUtils.sendClientChatMessage(
                    Component.literal("\u00A77Gained strength: \u00A74" + strengthGained)
            );
            if (cfg.ragnarockAnnounceParty && mc.getConnection() != null) {
                mc.getConnection().sendCommand("pc Gained strength from Ragnarock: " + strengthGained);
            }
        }
    }

    public static void onChatMessage(String rawMsg, boolean overlay) {
        if (!WhitelistManager.isAuthorized() || rawMsg == null || rawMsg.isEmpty()) {
            return;
        }
        ModConfig cfg = ModConfig.getInstance();
        if (!cfg.ragnarockEnabled || !cfg.ragnarockCancelAlert) {
            return;
        }
        String clean = stripFormatting(rawMsg).trim();
        if (clean.isEmpty()) {
            return;
        }
        if (!overlay) {
            if (CANCEL_CHAT_PATTERN.matcher(clean).find()) {
                triggerCancelAlert();
            }
        } else {
            long now = System.currentTimeMillis();
            if (now - lastHeldRagMs <= ACTION_BAR_WINDOW_MS
                    && clean.toUpperCase(Locale.ROOT).contains("CANCELLED")) {
                triggerCancelAlert();
            }
        }
    }

    private static void triggerCancelAlert() {
        long now = System.currentTimeMillis();
        if (now - lastCancelAlertMs < DEBOUNCE_MS) {
            return;
        }
        lastCancelAlertMs = now;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return;
        }
        if (!mc.isSameThread()) {
            mc.execute(() -> showOdinTitleAlert(mc, "\u00A7cRagnarock Cancelled!"));
        } else {
            showOdinTitleAlert(mc, "\u00A7cRagnarock Cancelled!");
        }
    }

    private static void showOdinTitleAlert(Minecraft mc, String titleText) {
        if (mc.gui != null && mc.gui.hud != null) {
            mc.gui.hud.setTimes(0, 20, 5);
            mc.gui.hud.setTitle(Component.literal(titleText));
            mc.gui.hud.setSubtitle(Component.empty());
        }
        if (mc.getSoundManager() != null) {
            try {
                mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 1.0f));
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isWolfCastSound(Identifier soundId) {
        if (soundId == null) {
            return false;
        }
        String path = soundId.getPath();
        return "entity.wolf.death".equals(path)
                || (path.startsWith("entity.wolf_") && path.endsWith(".death"))
                || path.startsWith("mob.wolf_howl");
    }

    private static boolean isRagnarockAxe(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        CustomData data = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY);
        if (data.isEmpty()) {
            return false;
        }
        String id = data.copyTag().getString("id").orElse("");
        return "RAGNAROCK_AXE".equals(id);
    }

    private static int extractOdinStrength(ItemStack stack) {
        ItemLore lore = stack.getOrDefault(DataComponents.LORE, ItemLore.EMPTY);
        List<Component> lines = lore.styledLines();
        if (lines.isEmpty()) {
            lines = lore.lines();
        }
        for (Component line : lines) {
            if (line == null) {
                continue;
            }
            String clean = stripFormatting(line.getString()).trim();
            if (clean.startsWith("Strength:")) {
                Matcher matcher = STRENGTH_LINE_PATTERN.matcher(clean);
                if (matcher.find()) {
                    String num = matcher.group(1).replace(",", "");
                    try {
                        return Integer.parseInt(num);
                    } catch (NumberFormatException ignored) {
                        return 0;
                    }
                }
            }
        }
        return 0;
    }

    private static String stripFormatting(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        return FORMATTING_CODE_PATTERN.matcher(input).replaceAll("");
    }
}
