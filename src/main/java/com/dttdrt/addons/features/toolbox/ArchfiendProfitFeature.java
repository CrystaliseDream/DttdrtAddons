package com.dttdrt.addons.features.toolbox;

import com.dttdrt.addons.api.CoflnetAhApi;
import com.dttdrt.addons.api.HypixelBazaarApi;
import com.dttdrt.addons.api.ItemDatabase;
import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ConfigPaths;
import com.dttdrt.addons.core.config.ModConfig;
import com.dttdrt.addons.core.feature.Feature;
import com.dttdrt.addons.core.lang.ModLang;
import com.dttdrt.addons.features.market.model.SkyblockItem;
import com.dttdrt.addons.features.mining.CrystalHollowsTracker;
import com.dttdrt.addons.features.mining.MiningProfitHudEditScreen;
import com.dttdrt.addons.features.mining.profit.MiningItemTable;
import com.dttdrt.addons.gui.TorusFontRenderer;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.resources.Identifier;

import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * High Class Archfiend Helmet Profit Tracker (under Toolbox).
 * Silently records doubled ("JACKPOT! You just DOUBLED ...") and deleted
 * ("WOMP WOMP! You just DELETED ...") drops at all times, prices Bazaar items
 * by average buy/sell order and AH items by Lowest BIN, excludes soulbound
 * or unpriced items, and renders top-10 gains above / top-10 losses below.
 */
public class ArchfiendProfitFeature implements Feature {

    private static ArchfiendProfitFeature instance;

    private static final Identifier HUD_ID =
            Identifier.fromNamespaceAndPath("dttdrtaddons", "archfiend_profit_hud");

    private static final String DATA_FILE_NAME = "archfiend-profit.json";
    private static final int CURRENT_SCHEMA_VERSION = 2;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type ITEMS_MAP_TYPE = new TypeToken<Map<String, ItemRecord>>() {}.getType();

    private static final Pattern LEADING_TIMESTAMP = Pattern.compile("^\\[\\d{2}:\\d{2}:\\d{2}\\]\\s+");
    private static final Pattern DOUBLE_PATTERN =
            Pattern.compile("^JACKPOT!\\s+You just DOUBLED\\s+(?:(?:a|an)\\s+)?(.+?)!?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DELETE_PATTERN =
            Pattern.compile("^WOMP WOMP!\\s+You just DELETED\\s+(?:(?:a|an)\\s+)?(.+?)!?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern QTY_SUFFIX_PATTERN =
            Pattern.compile("^(.+?)\\s+x([0-9][0-9,]*)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern QTY_PREFIX_PATTERN =
            Pattern.compile("^([0-9][0-9,]*)x\\s+(.+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern LEADING_GLYPH_PATTERN =
            Pattern.compile("^[^\\p{L}\\p{N}\\[(]+");

    private static final long PRICE_REFRESH_INTERVAL_MS = 60_000L;
    private static final long NEW_ITEM_DEBOUNCE_MS = 2_000L;
    private static final long AUTOSAVE_INTERVAL_MS = 10_000L;
    private static final long HUD_AUTO_HIDE_TIMEOUT_MS = 60_000L;
    private static final int MAX_SIDE_ROWS = 9;
    private static final int HUD_BASE_WIDTH = 224;
    private static final int HUD_ROW_HEIGHT = 12;
    private static final float HUD_BASE_CJK_SIZE = 9.0f;

    private static final Object LOCK = new Object();
    private static final Map<String, ItemRecord> RECORDS = new LinkedHashMap<>();
    private static final Map<String, Double> UNIT_PRICES = new ConcurrentHashMap<>();

    private static volatile boolean loaded = false;
    private static volatile boolean dirty = false;
    private static volatile boolean savingAsync = false;
    private static volatile boolean priceRefreshInFlight = false;
    private static volatile long lastPriceRefreshMs = 0L;
    private static volatile long pendingPriceRefreshAtMs = 0L;
    private static volatile long lastSaveMs = 0L;
    private static volatile long lastDataActivityMs = 0L;
    private static ClientLevel lastLevel = null;
    private static String lastServerId = "";
    private static volatile HudSnapshot cachedSnapshot = HudSnapshot.EMPTY;
    private static volatile boolean snapshotDirty = true;

    public static final class ItemRecord {
        public String displayName;
        public String itemId;
        public int colorRgb = 0xFFFFFFFF;
        public long doubledCount = 0L;
        public long deletedCount = 0L;
    }

    private static final class StoragePayload {
        int schemaVersion = CURRENT_SCHEMA_VERSION;
        Map<String, ItemRecord> items = new LinkedHashMap<>();
    }

    private record DisplayRow(String name, int colorRgb, long count, double coins) {}

    private record HudSnapshot(List<DisplayRow> topGains, List<DisplayRow> topLosses, double totalNetCoins) {
        static final HudSnapshot EMPTY = new HudSnapshot(Collections.emptyList(), Collections.emptyList(), 0.0);
    }

    public static ArchfiendProfitFeature getInstance() {
        return instance;
    }

    public static boolean isHudVisible(long nowMs) {
        long last = lastDataActivityMs;
        return last > 0L && (nowMs - last) < HUD_AUTO_HIDE_TIMEOUT_MS;
    }

    public static void hideHud() {
        lastDataActivityMs = 0L;
    }

    @Override
    public String getId() {
        return "archfiend_profit";
    }

    @Override
    public String getName() {
        return "Archfiend Profit";
    }

    @Override
    public String getCategory() {
        return "Toolbox";
    }

    @Override
    public boolean isEnabled() {
        // Forced always-on silent tracking (HUD visibility is gated separately)
        return true;
    }

    @Override
    public void setEnabled(boolean enabled) {
        // Forced always-on silent tracking; intentionally ignores disable requests
    }

    @Override
    public void init() {
        instance = this;
        loadData();
        HudElementRegistry.attachElementAfter(VanillaHudElements.OVERLAY_MESSAGE, HUD_ID, (graphics, deltaTracker) -> {
            Minecraft mc = Minecraft.getInstance();
            if (!WhitelistManager.isAuthorized()) return;
            ModConfig cfg = ModConfig.getInstance();
            if (!cfg.archfiendProfitHudEnabled) return;
            if (mc.player == null || mc.level == null || mc.options.hideGui) return;
            if (mc.screen instanceof MiningProfitHudEditScreen) return;
            if (!isHudVisible(System.currentTimeMillis())) return;
            renderHudAt(graphics, mc, cfg.archfiendProfitHudX, cfg.archfiendProfitHudY, cfg.archfiendProfitHudScale, false);
        });
    }

    @Override
    public void clientTick(Minecraft client) {
        if (!WhitelistManager.isAuthorized()) return;
        long now = System.currentTimeMillis();

        if (client == null || client.player == null || client.level == null) {
            if (lastLevel != null) {
                lastLevel = null;
                lastServerId = "";
                hideHud();
            }
            return;
        }
        String curServer = CrystalHollowsTracker.getCurrentServerId();
        if (curServer == null) {
            curServer = "";
        }
        if (client.level != lastLevel) {
            lastLevel = client.level;
            lastServerId = curServer;
            hideHud();
        } else if (!lastServerId.isEmpty() && !curServer.isEmpty() && !Objects.equals(curServer, lastServerId)) {
            lastServerId = curServer;
            hideHud();
        } else if (lastServerId.isEmpty() && !curServer.isEmpty()) {
            lastServerId = curServer;
        }

        if (dirty && (now - lastSaveMs) >= AUTOSAVE_INTERVAL_MS) {
            saveAsync();
        }

        boolean hasRecords;
        synchronized (LOCK) {
            hasRecords = !RECORDS.isEmpty();
        }
        if (!hasRecords) return;

        boolean debouncedDue = pendingPriceRefreshAtMs > 0L && now >= pendingPriceRefreshAtMs;
        boolean periodicDue = (now - lastPriceRefreshMs) >= PRICE_REFRESH_INTERVAL_MS;
        if ((debouncedDue || periodicDue) && !priceRefreshInFlight) {
            triggerPriceRefreshAsync();
        }
    }

    public static void onChatComponent(Component message) {
        if (!WhitelistManager.isAuthorized() || message == null) return;
        String rawText = message.getString();
        if (rawText == null || rawText.isEmpty()) return;
        // Zero-allocation fast pre-filter for irrelevant chat lines
        if (!containsIgnoreCase(rawText, "DOUBLED") && !containsIgnoreCase(rawText, "DELETED")) {
            return;
        }

        StringBuilder plainBuf = new StringBuilder(rawText.length());
        List<Integer> colorBuf = new ArrayList<>(rawText.length());
        extractVisibleTextAndColors(message, plainBuf, colorBuf);

        int len = plainBuf.length();
        int start = 0;
        int end = len;
        while (start < end && Character.isWhitespace(plainBuf.charAt(start))) {
            start++;
        }
        while (end > start && Character.isWhitespace(plainBuf.charAt(end - 1))) {
            end--;
        }
        if (start >= end) return;

        String trimmed = plainBuf.substring(start, end);
        Matcher tsMatcher = LEADING_TIMESTAMP.matcher(trimmed);
        if (tsMatcher.find()) {
            start += tsMatcher.end();
            trimmed = plainBuf.substring(start, end);
        }

        boolean isDouble;
        Matcher matcher = DOUBLE_PATTERN.matcher(trimmed);
        if (matcher.matches()) {
            isDouble = true;
        } else {
            matcher = DELETE_PATTERN.matcher(trimmed);
            if (!matcher.matches()) {
                return;
            }
            isDouble = false;
        }

        String group = matcher.group(1);
        if (group == null || group.isEmpty()) return;
        int itemOffsetInBuf = start + matcher.start(1);

        // Trim leading whitespace inside capture group while tracking exact buffer index
        int gStart = 0;
        int gEnd = group.length();
        while (gStart < gEnd && Character.isWhitespace(group.charAt(gStart))) {
            gStart++;
            itemOffsetInBuf++;
        }
        while (gEnd > gStart && (Character.isWhitespace(group.charAt(gEnd - 1)) || group.charAt(gEnd - 1) == '!')) {
            gEnd--;
        }
        if (gStart >= gEnd) return;

        String rawItemPart = group.substring(gStart, gEnd);
        String itemName = rawItemPart;
        long qty = 1L;

        Matcher qtyMatcher = QTY_SUFFIX_PATTERN.matcher(rawItemPart);
        if (qtyMatcher.matches()) {
            String parsedName = qtyMatcher.group(1).trim();
            if (!parsedName.isEmpty()) {
                itemName = parsedName;
                qty = parseQuantity(qtyMatcher.group(2));
            }
        } else {
            Matcher prefixQtyMatcher = QTY_PREFIX_PATTERN.matcher(rawItemPart);
            if (prefixQtyMatcher.matches()) {
                String parsedName = prefixQtyMatcher.group(2).trim();
                if (!parsedName.isEmpty()) {
                    itemName = parsedName;
                    qty = parseQuantity(prefixQtyMatcher.group(1));
                    itemOffsetInBuf += prefixQtyMatcher.start(2);
                }
            }
        }

        // Strip decorative leading glyphs (e.g. gemstone icons) while advancing color index
        Matcher glyphMatcher = LEADING_GLYPH_PATTERN.matcher(itemName);
        if (glyphMatcher.find()) {
            int strippedLen = glyphMatcher.end();
            itemName = itemName.substring(strippedLen).trim();
            itemOffsetInBuf += strippedLen;
        }
        itemName = itemName.replaceAll("\\s+", " ").trim();
        if (itemName.isEmpty()) return;

        int resolvedColor = (itemOffsetInBuf >= 0 && itemOffsetInBuf < colorBuf.size())
                ? colorBuf.get(itemOffsetInBuf)
                : MiningItemTable.LEGACY_WHITE;

        SkyblockItem sbItem = resolveItem(itemName);
        if (resolvedColor == MiningItemTable.LEGACY_WHITE && sbItem != null) {
            int tierColor = nudgeColorForHud(sbItem.getTierColor());
            if (tierColor != MiningItemTable.LEGACY_WHITE) {
                resolvedColor = tierColor;
            }
        }

        recordDrop(itemName, sbItem, resolvedColor, isDouble, qty);
    }

    private static void recordDrop(String displayName, SkyblockItem sbItem, int colorRgb, boolean isDouble, long qty) {
        String key = normalizeKey(displayName);
        if (key.isEmpty() || qty <= 0L) return;

        synchronized (LOCK) {
            ensureLoadedSync();
            ItemRecord rec = RECORDS.get(key);
            if (rec == null) {
                rec = new ItemRecord();
                rec.displayName = displayName;
                rec.colorRgb = colorRgb;
                RECORDS.put(key, rec);
            } else {
                if (rec.displayName == null || rec.displayName.isEmpty()) {
                    rec.displayName = displayName;
                }
                if (colorRgb != MiningItemTable.LEGACY_WHITE || rec.colorRgb == 0) {
                    rec.colorRgb = colorRgb;
                }
            }
            if (sbItem != null && (rec.itemId == null || rec.itemId.isEmpty())) {
                rec.itemId = sbItem.getId();
            }
            if (isDouble) {
                rec.doubledCount += qty;
            } else {
                rec.deletedCount += qty;
            }
            dirty = true;
            snapshotDirty = true;
            if (sbItem == null || !sbItem.isSoulbound()) {
                lastDataActivityMs = System.currentTimeMillis();
            }
            pendingPriceRefreshAtMs = System.currentTimeMillis() + NEW_ITEM_DEBOUNCE_MS;
        }
    }

    private static void triggerPriceRefreshAsync() {
        if (priceRefreshInFlight) return;
        priceRefreshInFlight = true;
        pendingPriceRefreshAtMs = 0L;
        lastPriceRefreshMs = System.currentTimeMillis();

        List<String> keysSnapshot;
        Map<String, String> nameByKey = new HashMap<>();
        synchronized (LOCK) {
            keysSnapshot = new ArrayList<>(RECORDS.keySet());
            for (String key : keysSnapshot) {
                ItemRecord rec = RECORDS.get(key);
                if (rec != null) {
                    nameByKey.put(key, rec.displayName);
                }
            }
        }

        Set<String> bzIds = new HashSet<>();
        Set<String> ahIds = new HashSet<>();
        Map<String, String> keyToResolvedId = new HashMap<>();
        Set<String> soulboundKeys = new HashSet<>();

        for (String key : keysSnapshot) {
            String displayName = nameByKey.get(key);
            if (displayName == null) continue;
            SkyblockItem sb = resolveItem(displayName);
            String resolvedId = null;
            if (sb != null) {
                if (sb.isSoulbound()) {
                    soulboundKeys.add(key);
                    continue;
                }
                resolvedId = sb.getId();
                synchronized (LOCK) {
                    ItemRecord rec = RECORDS.get(key);
                    if (rec != null && (rec.itemId == null || rec.itemId.isEmpty())) {
                        rec.itemId = resolvedId;
                        dirty = true;
                    }
                }
                keyToResolvedId.put(key, resolvedId);
                if (sb.isBazaarEligible()) {
                    bzIds.add(resolvedId);
                } else {
                    ahIds.add(resolvedId);
                }
            } else {
                MiningItemTable.Entry tableEntry = MiningItemTable.get(displayName);
                if (tableEntry != null && tableEntry.key() != null && !tableEntry.key().isEmpty()) {
                    resolvedId = tableEntry.key().toUpperCase(Locale.ROOT);
                    keyToResolvedId.put(key, resolvedId);
                    bzIds.add(resolvedId);
                    ahIds.add(resolvedId);
                }
            }
        }

        for (String sbKey : soulboundKeys) {
            UNIT_PRICES.remove(sbKey);
        }

        CompletableFuture<Map<String, Double>> ahFuture = ahIds.isEmpty()
                ? CompletableFuture.completedFuture(Collections.emptyMap())
                : CoflnetAhApi.getLowestBinBatchAsync(ahIds).exceptionally(e -> Collections.emptyMap());

        if (bzIds.isEmpty()) {
            ahFuture.thenAccept(ahMap -> applyFetchedPrices(keyToResolvedId, Collections.emptyMap(), ahMap))
                    .whenComplete((v, ex) -> priceRefreshInFlight = false);
            return;
        }

        HypixelBazaarApi.getBatchPricesAsync(bzIds)
                .exceptionally(e -> Collections.emptyMap())
                .thenAcceptBoth(ahFuture, (bzMap, ahMap) -> applyFetchedPrices(keyToResolvedId, bzMap, ahMap))
                .whenComplete((v, ex) -> priceRefreshInFlight = false);
    }

    private static void applyFetchedPrices(
            Map<String, String> keyToId, Map<String, double[]> bzMap, Map<String, Double> ahMap) {
        boolean anyChanged = false;
        for (Map.Entry<String, String> entry : keyToId.entrySet()) {
            String key = entry.getKey();
            String id = entry.getValue();
            if (id == null || id.isEmpty()) continue;

            double price = 0.0;
            double[] bz = bzMap.get(id);
            if (bz != null && bz.length >= 2) {
                double buyOffer = bz[0];
                double sellOrder = bz[1];
                if (buyOffer > 0.0 && sellOrder > 0.0) {
                    price = (buyOffer + sellOrder) * 0.5;
                } else {
                    price = Math.max(buyOffer, sellOrder);
                }
            }
            if (price <= 0.0) {
                Double ahPrice = ahMap.get(id);
                if (ahPrice != null && ahPrice > 0.0) {
                    price = ahPrice;
                }
            }

            if (price > 0.0) {
                Double prev = UNIT_PRICES.put(key, price);
                if (prev == null || Math.abs(prev - price) > 0.005) {
                    anyChanged = true;
                }
            } else {
                if (UNIT_PRICES.remove(key) != null) {
                    anyChanged = true;
                }
            }
        }
        if (anyChanged) {
            snapshotDirty = true;
        }
    }

    private static SkyblockItem resolveItem(String displayName) {
        SkyblockItem sb = ItemDatabase.findBestByDisplayName(displayName);
        if (sb != null) return sb;
        MiningItemTable.Entry entry = MiningItemTable.get(displayName);
        if (entry != null && entry.key() != null && !entry.key().isEmpty()) {
            return ItemDatabase.getItemById(entry.key());
        }
        return null;
    }

    private static HudSnapshot getHudSnapshot(boolean previewMode) {
        if (!snapshotDirty) {
            HudSnapshot snap = cachedSnapshot;
            if (!previewMode || !snap.topGains().isEmpty() || !snap.topLosses().isEmpty()) {
                return snap;
            }
        }

        List<DisplayRow> gains = new ArrayList<>();
        List<DisplayRow> losses = new ArrayList<>();
        double totalNet = 0.0;

        synchronized (LOCK) {
            ensureLoadedSync();
            for (Map.Entry<String, ItemRecord> entry : RECORDS.entrySet()) {
                String key = entry.getKey();
                ItemRecord rec = entry.getValue();
                if (rec == null || rec.displayName == null || rec.displayName.isEmpty()) continue;

                SkyblockItem sb = resolveItem(rec.displayName);
                if (sb != null && sb.isSoulbound()) continue;

                Double unitPrice = UNIT_PRICES.get(key);
                if (unitPrice == null || unitPrice <= 0.0) continue;

                long doubled = Math.max(0L, rec.doubledCount);
                long deleted = Math.max(0L, rec.deletedCount);
                if (doubled == 0L && deleted == 0L) continue;

                int color = rec.colorRgb != 0 ? rec.colorRgb : MiningItemTable.LEGACY_WHITE;
                if (color == MiningItemTable.LEGACY_WHITE && sb != null) {
                    color = nudgeColorForHud(sb.getTierColor());
                }

                if (doubled > 0L) {
                    double gainCoins = doubled * unitPrice;
                    if (gainCoins >= 0.005) {
                        totalNet += gainCoins;
                        gains.add(new DisplayRow(rec.displayName, color, doubled, gainCoins));
                    }
                }
                if (deleted > 0L) {
                    double lossCoins = deleted * unitPrice;
                    if (lossCoins >= 0.005) {
                        totalNet -= lossCoins;
                        losses.add(new DisplayRow(rec.displayName, color, deleted, -lossCoins));
                    }
                }
            }
        }

        gains.sort(Comparator.comparingDouble(DisplayRow::coins).reversed());
        losses.sort(Comparator.comparingDouble(DisplayRow::coins));

        List<DisplayRow> topGains = gains.size() > MAX_SIDE_ROWS
                ? new ArrayList<>(gains.subList(0, MAX_SIDE_ROWS))
                : gains;
        List<DisplayRow> topLosses = losses.size() > MAX_SIDE_ROWS
                ? new ArrayList<>(losses.subList(0, MAX_SIDE_ROWS))
                : losses;

        HudSnapshot computed = new HudSnapshot(topGains, topLosses, totalNet);
        cachedSnapshot = computed;
        snapshotDirty = false;

        if (previewMode && topGains.isEmpty() && topLosses.isEmpty()) {
            return new HudSnapshot(
                    List.of(
                            new DisplayRow("Great White Shark Tooth", MiningItemTable.LEGACY_GOLD, 2L, 1_850_000.0),
                            new DisplayRow("Wolf Tooth", MiningItemTable.LEGACY_GREEN, 150L, 75_000.0)
                    ),
                    List.of(
                            new DisplayRow("Golden Tooth", MiningItemTable.LEGACY_GREEN, 1L, -420_300.0),
                            new DisplayRow("Wolf Tooth", MiningItemTable.LEGACY_GREEN, 153L, -76_500.0)
                    ),
                    1_428_200.0
            );
        }
        return computed;
    }

    private static int computeBaseHeight(int gainLines, int lossLines, boolean showChineseLines) {
        // Header (20) + optional double note (12) + gains + mid divider (6)
        // + optional delete note (12) + losses + footer divider (5) + profit row (12) + optional profit note (12) + bottom pad (4)
        int chineseRows = showChineseLines ? 3 : 0;
        return 20 + gainLines * HUD_ROW_HEIGHT + 6
                + lossLines * HUD_ROW_HEIGHT + 5
                + HUD_ROW_HEIGHT + chineseRows * HUD_ROW_HEIGHT + 4;
    }

    private static int getMaxDisplayRows() {
        int raw = ModConfig.getInstance().archfiendProfitMaxRows;
        if (raw == 3 || raw == 5 || raw == 7 || raw == 9) {
            return raw;
        }
        int step = (int) Math.round((raw - 3.0) / 2.0);
        return 3 + Math.max(0, Math.min(3, step)) * 2;
    }

    public int[] getHudBounds(Minecraft mc, float scale, boolean previewMode) {
        HudSnapshot snap = getHudSnapshot(previewMode);
        int maxRows = getMaxDisplayRows();
        int gainCount = Math.min(maxRows, snap.topGains().size());
        int lossCount = Math.min(maxRows, snap.topLosses().size());
        int gainLines = Math.max(1, gainCount);
        int lossLines = Math.max(1, lossCount);
        boolean showChineseLines = !ModConfig.getInstance().archfiendProfitHideChinese;
        int baseH = computeBaseHeight(gainLines, lossLines, showChineseLines);
        return new int[]{Math.round(HUD_BASE_WIDTH * scale), Math.round(baseH * scale)};
    }

    public void renderHudAt(GuiGraphicsExtractor graphics, Minecraft mc, int x, int y, float scale, boolean previewMode) {
        HudSnapshot snap = getHudSnapshot(previewMode);
        ModConfig cfg = ModConfig.getInstance();
        boolean showChineseLines = !cfg.archfiendProfitHideChinese;
        float cjkScale = Math.max(0.50f, Math.min(1.00f, cfg.archfiendProfitCjkScale));
        float cjkSize = HUD_BASE_CJK_SIZE * cjkScale;
        float cjkYOffset = -0.5f + (1.0f - cjkScale) * 4.0f;

        int maxRows = getMaxDisplayRows();
        int gainCount = Math.min(maxRows, snap.topGains().size());
        int lossCount = Math.min(maxRows, snap.topLosses().size());
        int gainLines = Math.max(1, gainCount);
        int lossLines = Math.max(1, lossCount);
        int baseH = computeBaseHeight(gainLines, lossLines, showChineseLines);

        graphics.pose().pushMatrix();
        graphics.pose().translate((float) x, (float) y);
        graphics.pose().scale(scale, scale);

        graphics.fill(0, 0, HUD_BASE_WIDTH, baseH, 0xB8101218);
        graphics.outline(0, 0, HUD_BASE_WIDTH, baseH, 0xFF2D3646);

        // Header: title only
        TorusFontRenderer.drawMixedText(graphics, mc, ModLang.tr("dttdrtaddons.hud.archfiend_profit.title"),
                6, 5, MiningItemTable.LEGACY_GOLD, cjkSize, cjkYOffset);
        graphics.fill(5, 16, HUD_BASE_WIDTH - 5, 17, 0x663A4659);

        int curY = 20;

        // Optional custom line above Double section
        if (showChineseLines) {
            String doubleHeader = ModLang.tr("dttdrtaddons.hud.archfiend_profit.double_header");
            if (!doubleHeader.isEmpty()) {
                TorusFontRenderer.drawMixedText(graphics, mc, doubleHeader, 6, curY, MiningItemTable.LEGACY_GREEN, cjkSize, cjkYOffset);
            }
            curY += HUD_ROW_HEIGHT;
        }

        if (gainCount == 0) {
            TorusFontRenderer.drawMixedText(graphics, mc, ModLang.tr("dttdrtaddons.hud.archfiend_profit.no_gains"),
                    6, curY, MiningItemTable.LEGACY_GRAY, cjkSize, cjkYOffset);
            curY += HUD_ROW_HEIGHT;
        } else {
            for (int i = 0; i < gainCount; i++) {
                renderRow(graphics, mc, snap.topGains().get(i), curY, MiningItemTable.LEGACY_GREEN, cjkSize, cjkYOffset);
                curY += HUD_ROW_HEIGHT;
            }
        }

        // Middle split separator between Double and Delete sections
        graphics.fill(5, curY + 1, HUD_BASE_WIDTH - 5, curY + 2, 0x9952607A);
        curY += 6;

        // Optional custom line above Delete section
        if (showChineseLines) {
            String deleteHeader = ModLang.tr("dttdrtaddons.hud.archfiend_profit.delete_header");
            if (!deleteHeader.isEmpty()) {
                TorusFontRenderer.drawMixedText(graphics, mc, deleteHeader, 6, curY, MiningItemTable.LEGACY_RED, cjkSize, cjkYOffset);
            }
            curY += HUD_ROW_HEIGHT;
        }

        if (lossCount == 0) {
            TorusFontRenderer.drawMixedText(graphics, mc, ModLang.tr("dttdrtaddons.hud.archfiend_profit.no_losses"),
                    6, curY, MiningItemTable.LEGACY_GRAY, cjkSize, cjkYOffset);
            curY += HUD_ROW_HEIGHT;
        } else {
            for (int i = 0; i < lossCount; i++) {
                renderRow(graphics, mc, snap.topLosses().get(i), curY, MiningItemTable.LEGACY_RED, cjkSize, cjkYOffset);
                curY += HUD_ROW_HEIGHT;
            }
        }

        // Bottom footer divider + Profit row + optional conditional custom note line
        graphics.fill(5, curY + 1, HUD_BASE_WIDTH - 5, curY + 2, 0x663A4659);
        curY += 5;

        String profitLabel = ModLang.tr("dttdrtaddons.hud.archfiend_profit.profit_label");
        String profitVal = formatSignedCoins(snap.totalNetCoins());
        boolean profitPositive = snap.totalNetCoins() >= 0.0;
        int profitValColor = profitPositive ? MiningItemTable.LEGACY_GREEN : MiningItemTable.LEGACY_RED;
        TorusFontRenderer.drawMixedText(graphics, mc, profitLabel, 6, curY, MiningItemTable.LEGACY_GOLD, cjkSize, cjkYOffset);
        int profitValW = Math.round(TorusFontRenderer.measureMixedWidth(mc, profitVal, cjkSize));
        TorusFontRenderer.drawMixedText(graphics, mc, profitVal, HUD_BASE_WIDTH - profitValW - 6, curY, profitValColor, cjkSize, cjkYOffset);
        curY += HUD_ROW_HEIGHT;

        if (showChineseLines) {
            String noteKey = profitPositive
                    ? "dttdrtaddons.hud.archfiend_profit.profit_positive_note"
                    : "dttdrtaddons.hud.archfiend_profit.profit_negative_note";
            String profitNote = ModLang.tr(noteKey);
            if (!profitNote.isEmpty()) {
                TorusFontRenderer.drawMixedText(graphics, mc, profitNote, 6, curY, profitValColor, cjkSize, cjkYOffset);
            }
        }

        graphics.pose().popMatrix();
    }

    private static void renderRow(GuiGraphicsExtractor graphics, Minecraft mc, DisplayRow row, int curY,
                                  int priceColor, float cjkSize, float cjkYOffset) {
        String right = formatSignedCoins(row.coins());
        int rightW = mc.font.width(right);
        String qtyStr = " x" + String.format(Locale.ROOT, "%,d", row.count());
        int qtyW = mc.font.width(qtyStr);
        int maxNameW = Math.max(12, HUD_BASE_WIDTH - 22 - rightW - qtyW);
        String name = row.name();
        while (TorusFontRenderer.measureMixedWidth(mc, name, cjkSize) > maxNameW && name.length() > 4) {
            name = name.substring(0, name.length() - 4) + "...";
        }
        TorusFontRenderer.drawMixedText(graphics, mc, name, 6, curY, row.colorRgb(), cjkSize, cjkYOffset);
        int nameW = Math.round(TorusFontRenderer.measureMixedWidth(mc, name, cjkSize));
        graphics.text(mc.font, qtyStr, 6 + nameW, curY, MiningItemTable.LEGACY_GRAY);
        graphics.text(mc.font, right, HUD_BASE_WIDTH - rightW - 6, curY, priceColor);
    }

    public static String formatSignedCoins(double coins) {
        double abs = Math.abs(coins);
        String sign = (coins < 0.0 && abs >= 0.005) ? "-" : "+";
        if (abs < 0.005) {
            return "+0.00";
        }
        if (abs >= 1_000_000_000.0) {
            return sign + String.format(Locale.ROOT, "%.2fB", abs / 1_000_000_000.0);
        }
        if (abs >= 1_000_000.0) {
            return sign + String.format(Locale.ROOT, "%.2fM", abs / 1_000_000.0);
        }
        if (abs >= 1_000.0) {
            return sign + String.format(Locale.ROOT, "%.2fK", abs / 1_000.0);
        }
        return sign + String.format(Locale.ROOT, "%.2f", abs);
    }

    private static void extractVisibleTextAndColors(Component message, StringBuilder plainOut, List<Integer> colorOut) {
        message.visit((style, content) -> {
            if (content == null || content.isEmpty()) return Optional.empty();
            TextColor tc = style != null ? style.getColor() : null;
            int styleColor = tc != null ? nudgeColorForHud(tc.getValue() | 0xFF000000) : MiningItemTable.LEGACY_WHITE;
            int activeColor = styleColor;

            int len = content.length();
            for (int i = 0; i < len; i++) {
                char c = content.charAt(i);
                if (c == '\u00A7' && i + 1 < len) {
                    char code = Character.toLowerCase(content.charAt(i + 1));
                    if (code == 'r') {
                        activeColor = styleColor;
                    } else {
                        int mapped = legacyCodeColor(code);
                        if (mapped != 0) {
                            activeColor = mapped;
                        }
                    }
                    i++;
                    continue;
                }
                if (c == '\r' || c == '\n') {
                    c = ' ';
                }
                plainOut.append(c);
                colorOut.add(activeColor);
            }
            return Optional.empty();
        }, Style.EMPTY);
    }

    private static int legacyCodeColor(char code) {
        return switch (code) {
            case '0' -> MiningItemTable.LEGACY_BLACK;
            case '1' -> MiningItemTable.LEGACY_DARK_BLUE;
            case '2' -> MiningItemTable.LEGACY_DARK_GREEN;
            case '3' -> MiningItemTable.LEGACY_DARK_AQUA;
            case '4' -> MiningItemTable.LEGACY_DARK_RED;
            case '5' -> MiningItemTable.LEGACY_DARK_PURPLE;
            case '6' -> MiningItemTable.LEGACY_GOLD;
            case '7' -> MiningItemTable.LEGACY_GRAY;
            case '8' -> MiningItemTable.LEGACY_DARK_GRAY;
            case '9' -> MiningItemTable.LEGACY_BLUE;
            case 'a' -> MiningItemTable.LEGACY_GREEN;
            case 'b' -> MiningItemTable.LEGACY_AQUA;
            case 'c' -> MiningItemTable.LEGACY_RED;
            case 'd' -> MiningItemTable.LEGACY_LIGHT_PURPLE;
            case 'e' -> MiningItemTable.LEGACY_YELLOW;
            case 'f' -> MiningItemTable.LEGACY_WHITE;
            default -> 0;
        };
    }

    private static int nudgeColorForHud(int argb) {
        return switch (argb | 0xFF000000) {
            case 0xFF0000AA -> MiningItemTable.LEGACY_DARK_BLUE;
            case 0xFFAA0000 -> MiningItemTable.LEGACY_DARK_RED;
            case 0xFFAA00AA -> MiningItemTable.LEGACY_DARK_PURPLE;
            case 0xFFFFAA00 -> MiningItemTable.LEGACY_GOLD;
            case 0xFFAAAAAA -> MiningItemTable.LEGACY_GRAY;
            case 0xFF555555 -> MiningItemTable.LEGACY_DARK_GRAY;
            case 0xFF5555FF -> MiningItemTable.LEGACY_BLUE;
            case 0xFFFFFF55 -> MiningItemTable.LEGACY_YELLOW;
            default -> argb | 0xFF000000;
        };
    }

    private static long parseQuantity(String rawDigits) {
        if (rawDigits == null || rawDigits.isEmpty()) return 1L;
        StringBuilder sb = new StringBuilder(rawDigits.length());
        for (int i = 0; i < rawDigits.length(); i++) {
            char c = rawDigits.charAt(i);
            if (c >= '0' && c <= '9') {
                sb.append(c);
            }
        }
        if (sb.isEmpty()) return 1L;
        try {
            return Math.max(1L, Long.parseLong(sb.toString()));
        } catch (NumberFormatException e) {
            return 1L;
        }
    }

    private static String normalizeKey(String name) {
        if (name == null) return "";
        return name.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        if (haystack == null || needle == null) return false;
        int nLen = needle.length();
        int max = haystack.length() - nLen;
        for (int i = 0; i <= max; i++) {
            if (haystack.regionMatches(true, i, needle, 0, nLen)) {
                return true;
            }
        }
        return false;
    }

    private static Path getDataFile() {
        return ConfigPaths.getConfigPath().resolve(DATA_FILE_NAME);
    }

    private static void ensureLoadedSync() {
        if (!loaded) {
            loadData();
        }
    }

    private static void loadData() {
        boolean resetLegacyToV2 = false;
        synchronized (LOCK) {
            if (loaded) return;
            loaded = true;
            Path file = getDataFile();
            if (!Files.exists(file)) {
                return;
            }
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                JsonElement rootEl = JsonParser.parseReader(reader);
                if (rootEl != null && rootEl.isJsonObject()) {
                    JsonObject obj = rootEl.getAsJsonObject();
                    if (obj.has("schemaVersion")
                            && obj.get("schemaVersion").isJsonPrimitive()
                            && obj.get("schemaVersion").getAsInt() >= CURRENT_SCHEMA_VERSION
                            && obj.has("items")
                            && obj.get("items").isJsonObject()) {
                        Map<String, ItemRecord> parsed = GSON.fromJson(obj.get("items"), ITEMS_MAP_TYPE);
                        if (parsed != null) {
                            for (Map.Entry<String, ItemRecord> entry : parsed.entrySet()) {
                                if (entry.getKey() == null || entry.getValue() == null) continue;
                                ItemRecord rec = entry.getValue();
                                if (rec.displayName == null || rec.displayName.isEmpty()) continue;
                                String cleanedName = LEADING_GLYPH_PATTERN.matcher(rec.displayName)
                                        .replaceFirst("").replaceAll("\\s+", " ").trim();
                                if (cleanedName.isEmpty()) continue;
                                if (!cleanedName.equals(rec.displayName)) {
                                    rec.displayName = cleanedName;
                                    dirty = true;
                                }
                                String cleanKey = normalizeKey(cleanedName);
                                ItemRecord existing = RECORDS.get(cleanKey);
                                if (existing == null) {
                                    RECORDS.put(cleanKey, rec);
                                } else {
                                    existing.doubledCount += rec.doubledCount;
                                    existing.deletedCount += rec.deletedCount;
                                    if (existing.colorRgb == 0 || existing.colorRgb == MiningItemTable.LEGACY_WHITE) {
                                        existing.colorRgb = rec.colorRgb;
                                    }
                                    dirty = true;
                                }
                            }
                            if (!RECORDS.isEmpty()) {
                                snapshotDirty = true;
                                pendingPriceRefreshAtMs = System.currentTimeMillis() + 1_000L;
                            }
                        }
                        return;
                    }
                }
                // Pre-1.2.2 legacy format: automatically reset stats once
                RECORDS.clear();
                dirty = true;
                snapshotDirty = true;
                resetLegacyToV2 = true;
            } catch (Exception e) {
                RECORDS.clear();
                dirty = true;
                snapshotDirty = true;
                resetLegacyToV2 = true;
                e.printStackTrace();
            }
        }
        if (resetLegacyToV2) {
            saveSync();
        }
    }

    private static void saveAsync() {
        if (savingAsync) return;
        savingAsync = true;
        lastSaveMs = System.currentTimeMillis();
        CompletableFuture.runAsync(() -> {
            try {
                saveSync();
            } finally {
                savingAsync = false;
            }
        });
    }

    public static void saveSync() {
        StoragePayload payload;
        synchronized (LOCK) {
            if (!dirty) return;
            payload = new StoragePayload();
            payload.schemaVersion = CURRENT_SCHEMA_VERSION;
            for (Map.Entry<String, ItemRecord> entry : RECORDS.entrySet()) {
                ItemRecord src = entry.getValue();
                if (src == null) continue;
                ItemRecord clone = new ItemRecord();
                clone.displayName = src.displayName;
                clone.itemId = src.itemId;
                clone.colorRgb = src.colorRgb;
                clone.doubledCount = src.doubledCount;
                clone.deletedCount = src.deletedCount;
                payload.items.put(entry.getKey(), clone);
            }
            dirty = false;
        }

        try {
            Path file = getDataFile();
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(DATA_FILE_NAME + ".tmp");
            try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(payload, writer);
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            lastSaveMs = System.currentTimeMillis();
        } catch (Exception e) {
            dirty = true;
            e.printStackTrace();
        }
    }
}
