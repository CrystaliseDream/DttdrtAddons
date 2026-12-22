package com.dttdrt.addons.features.toolbox;

import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ModConfig;
import com.dttdrt.addons.core.feature.Feature;
import com.dttdrt.addons.gui.OsuUiRenderer;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Built-in NoammAddons-style one-step mutual Slot Binding for InventoryScreen,
 * with optional once-per-inventory-open pair locking (pure client-side zero-packet cancel).
 *
 * Binding UX:
 * - Hover first slot and press bind key (default R) to start linking.
 * - Hover second slot (one must be hotbar 36..44, the other non-hotbar) and press bind key to mutually bind.
 * - Pressing bind key on an already-bound slot immediately unbinds it.
 * - Shift+Left-Click on either end executes a single vanilla ContainerInput.SWAP packet.
 * - When "Limit Once Per Open" is enabled, swapping a pair locks only that pair until inventory closes/reopens.
 */
public class SlotBindFeature implements Feature {

    private static final int HOTBAR_START = 36;
    private static final int HOTBAR_END = 44;
    private static final int MAX_SLOT_INDEX = 45;

    private static final int BORDER_COLOR = 0xFFFF66AA;
    private static final int LINE_COLOR = 0xE6FFFFFF;
    private static final int LOCKED_BORDER_COLOR = 0xAA888888;
    private static final int LOCKED_LINE_COLOR = 0x77AAAAAA;
    private static final int PENDING_BORDER_COLOR = 0xFF66EEFF;
    private static final int PENDING_LINE_COLOR = 0xCC66EEFF;

    private static Integer pendingBindSlot = null;
    private static final Set<Integer> lockedSlotsThisOpen = new HashSet<>();

    @Override
    public String getId() {
        return "slot_binding";
    }

    @Override
    public String getName() {
        return "Slot Binding";
    }

    @Override
    public String getCategory() {
        return "Toolbox";
    }

    @Override
    public boolean isEnabled() {
        return ModConfig.getInstance().slotBindEnabled;
    }

    @Override
    public void setEnabled(boolean enabled) {
        ModConfig.getInstance().slotBindEnabled = enabled;
        ModConfig.save();
    }

    @Override
    public void init() {
    }

    @Override
    public void clientTick(Minecraft client) {
    }

    public static void onScreenChanged(Screen oldScreen, Screen newScreen) {
        if (oldScreen instanceof InventoryScreen || newScreen instanceof InventoryScreen) {
            pendingBindSlot = null;
            lockedSlotsThisOpen.clear();
        }
    }

    public static void onContainerClosed(AbstractContainerScreen<?> screen) {
        if (screen instanceof InventoryScreen) {
            pendingBindSlot = null;
            lockedSlotsThisOpen.clear();
        }
    }

    public static void clearAllBindings() {
        ModConfig.getInstance().slotBindings.clear();
        pendingBindSlot = null;
        lockedSlotsThisOpen.clear();
        ModConfig.save();
    }

    private static boolean isHotbarSlot(int slotId) {
        return slotId >= HOTBAR_START && slotId <= HOTBAR_END;
    }

    private static Integer findPartner(Map<Integer, Integer> binds, int slotId) {
        Integer direct = binds.get(slotId);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<Integer, Integer> entry : binds.entrySet()) {
            Integer val = entry.getValue();
            if (val != null && val == slotId) {
                return entry.getKey();
            }
        }
        return null;
    }

    private static boolean isBindKeyName(String keyName) {
        if (keyName == null || keyName.isEmpty()) {
            return false;
        }
        String bound = ModConfig.getInstance().slotBindKey;
        if (bound == null || bound.isEmpty() || "key.keyboard.unknown".equals(bound)) {
            return false;
        }
        return bound.equals(keyName);
    }

    private static void handleBindKeyOnSlot(int slotId) {
        if (slotId < 0 || slotId > MAX_SLOT_INDEX) {
            return;
        }
        Map<Integer, Integer> binds = ModConfig.getInstance().slotBindings;
        if (pendingBindSlot != null) {
            int first = pendingBindSlot;
            pendingBindSlot = null;
            if (first == slotId) {
                return;
            }
            boolean firstIsHb = isHotbarSlot(first);
            boolean secondIsHb = isHotbarSlot(slotId);
            if (firstIsHb != secondIsHb) {
                int inv = firstIsHb ? slotId : first;
                int hb = firstIsHb ? first : slotId;
                binds.put(inv, hb);
                ModConfig.save();
            }
            return;
        }

        Integer existing = findPartner(binds, slotId);
        if (existing != null) {
            if (binds.containsKey(slotId)) {
                binds.remove(slotId);
            } else {
                binds.entrySet().removeIf(e -> e.getValue() != null && e.getValue() == slotId);
            }
            ModConfig.save();
        } else {
            pendingBindSlot = slotId;
        }
    }

    public static boolean onKeyPressed(AbstractContainerScreen<?> screen, Slot hoveredSlot, KeyEvent input) {
        if (!WhitelistManager.isAuthorized()
                || !ModConfig.getInstance().slotBindEnabled
                || !(screen instanceof InventoryScreen)
                || hoveredSlot == null
                || input == null) {
            return false;
        }
        InputConstants.Key pressed = InputConstants.getKey(input);
        if (pressed != null && isBindKeyName(pressed.getName())) {
            handleBindKeyOnSlot(hoveredSlot.index);
            return true;
        }
        return false;
    }

    public static boolean onMouseClicked(AbstractContainerScreen<?> screen, Slot clickedSlot, MouseButtonEvent click) {
        if (!WhitelistManager.isAuthorized()
                || !ModConfig.getInstance().slotBindEnabled
                || !(screen instanceof InventoryScreen)
                || clickedSlot == null
                || click == null) {
            return false;
        }

        try {
            String mouseKeyName = InputConstants.Type.MOUSE.getOrCreate(click.button()).getName();
            if (isBindKeyName(mouseKeyName)) {
                handleBindKeyOnSlot(clickedSlot.index);
                return true;
            }
        } catch (Throwable ignored) {
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || mc.gameMode == null) {
            return false;
        }
        if (!mc.hasShiftDown() || click.button() != InputConstants.MOUSE_BUTTON_LEFT) {
            return false;
        }

        int slotId = clickedSlot.index;
        Map<Integer, Integer> binds = ModConfig.getInstance().slotBindings;
        Integer partner = findPartner(binds, slotId);
        if (partner == null) {
            return false;
        }

        int invSlot = isHotbarSlot(slotId) ? partner : slotId;
        int hbSlot = isHotbarSlot(slotId) ? slotId : partner;
        int hotbarIndex = hbSlot - HOTBAR_START;
        AbstractContainerMenu menu = mc.player.containerMenu;
        if (menu == null || hotbarIndex < 0 || hotbarIndex > 8 || invSlot < 0 || invSlot >= menu.slots.size()) {
            return false;
        }

        ModConfig cfg = ModConfig.getInstance();
        if (cfg.slotBindOncePerOpen
                && (lockedSlotsThisOpen.contains(invSlot) || lockedSlotsThisOpen.contains(hbSlot))) {
            return true;
        }

        if (cfg.slotBindOncePerOpen) {
            lockedSlotsThisOpen.add(invSlot);
            lockedSlotsThisOpen.add(hbSlot);
        }

        mc.gameMode.handleContainerInput(menu.containerId, invSlot, hotbarIndex, ContainerInput.SWAP, mc.player);
        return true;
    }

    public static boolean shouldCancelSlotClick(AbstractContainerScreen<?> screen, Slot slot, int slotId,
                                                int buttonNum, ContainerInput containerInput) {
        if (!WhitelistManager.isAuthorized()) {
            return false;
        }
        ModConfig cfg = ModConfig.getInstance();
        if (!cfg.slotBindEnabled || !cfg.slotBindOncePerOpen || !(screen instanceof InventoryScreen)) {
            return false;
        }
        if (containerInput == ContainerInput.QUICK_MOVE && buttonNum == 0) {
            int idx = slot != null ? slot.index : slotId;
            return lockedSlotsThisOpen.contains(idx);
        }
        return false;
    }

    public static void renderOverlay(AbstractContainerScreen<?> screen, GuiGraphicsExtractor g,
                                     int leftPos, int topPos, Slot hoveredSlot, int mouseX, int mouseY) {
        if (!WhitelistManager.isAuthorized() || !(screen instanceof InventoryScreen)) {
            return;
        }
        ModConfig cfg = ModConfig.getInstance();
        if (!cfg.slotBindEnabled) {
            return;
        }
        AbstractContainerMenu menu = screen.getMenu();
        if (menu == null) {
            return;
        }
        boolean hasBindsToShow = cfg.slotBindShowOverlay && !cfg.slotBindings.isEmpty();
        boolean hasPending = pendingBindSlot != null;
        if (!hasBindsToShow && !hasPending) {
            return;
        }

        int slotCount = menu.slots.size();
        int hoveredIdx = hoveredSlot != null ? hoveredSlot.index : -1;

        g.nextStratum();

        if (hasBindsToShow) {
            for (Map.Entry<Integer, Integer> entry : cfg.slotBindings.entrySet()) {
                Integer invObj = entry.getKey();
                Integer hbObj = entry.getValue();
                if (invObj == null || hbObj == null) {
                    continue;
                }
                int inv = invObj;
                int hb = hbObj;
                if (cfg.slotBindHoverOnly && hoveredIdx != inv && hoveredIdx != hb) {
                    continue;
                }
                if (inv < 0 || inv >= slotCount || hb < 0 || hb >= slotCount) {
                    continue;
                }
                Slot s1 = menu.slots.get(inv);
                Slot s2 = menu.slots.get(hb);
                int x1 = leftPos + s1.x;
                int y1 = topPos + s1.y;
                int x2 = leftPos + s2.x;
                int y2 = topPos + s2.y;

                boolean pairLocked = cfg.slotBindOncePerOpen
                        && (lockedSlotsThisOpen.contains(inv) || lockedSlotsThisOpen.contains(hb));
                int borderCol = pairLocked ? LOCKED_BORDER_COLOR : BORDER_COLOR;
                int lineCol = pairLocked ? LOCKED_LINE_COLOR : LINE_COLOR;

                drawSlotBorder(g, x1, y1, borderCol);
                drawSlotBorder(g, x2, y2, borderCol);
                OsuUiRenderer.drawLineSegment(g, x1 + 8f, y1 + 8f, x2 + 8f, y2 + 8f, 1.5f, lineCol);
            }
        }

        if (hasPending && pendingBindSlot >= 0 && pendingBindSlot < slotCount) {
            Slot ps = menu.slots.get(pendingBindSlot);
            int px = leftPos + ps.x;
            int py = topPos + ps.y;
            drawSlotBorder(g, px, py, PENDING_BORDER_COLOR);
            OsuUiRenderer.drawLineSegment(g, px + 8f, py + 8f, mouseX, mouseY, 1.5f, PENDING_LINE_COLOR);
        }
    }

    private static void drawSlotBorder(GuiGraphicsExtractor g, int x, int y, int color) {
        g.fill(x, y, x + 16, y + 1, color);
        g.fill(x, y + 15, x + 16, y + 16, color);
        g.fill(x, y + 1, x + 1, y + 15, color);
        g.fill(x + 15, y + 1, x + 16, y + 15, color);
    }
}
