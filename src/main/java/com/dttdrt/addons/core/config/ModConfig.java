package com.dttdrt.addons.core.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class ModConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final File CONFIG_DIR = ConfigPaths.getConfigDir();
    private static final File CONFIG_FILE = new File(CONFIG_DIR, "config.json");

    private static ModConfig instance;

    public String lastSelectedCategory = "AH / BZ";
    public String lastMode = "AH";

    // Separate AH and BZ last searched items (empty on fresh startup)
    public String lastAhQuery = "";
    public String lastAhItemId = "";
    public String lastBzQuery = "";
    public String lastBzItemId = "";

    // Alert settings
    public boolean alertEnabled = false;
    public String alertMinPriceInput = "";
    public String alertMaxPriceInput = "";

    // Notification channels
    public boolean notifyChat = true;
    public boolean notifySound = true;
    public boolean notifyTitle = true;

    public int refreshIntervalSeconds = 30;

    // Crystal Hollows Map
    public boolean crystalHollowsMapEnabled = true;
    public boolean chChatCoordsEnabled = true;
    public int chMapX = 8;
    public int chMapY = 8;
    public float chMapScale = 0.20f;

    // Custom Menu Background & Display
    public boolean uiSoundsEnabled = true;
    public boolean autoUpdateEnabled = true;
    public boolean showMarketHud = true;
    public float marketHudScale = 1.0f;  // 0.60 .. 1.50 overall Market HUD scale
    public int drawerTopLineColor = 0xFFFF66AA; // Customizable top accent line color
    public String customBackgroundPath = "";
    public int backgroundDarkness = 165; // 0 .. 242 alpha overlay
    public float bgScale = 1.0f;         // 0.25 .. 3.0
    public int bgOffsetX = 0;            // -300 .. 300
    public int bgOffsetY = 0;            // -300 .. 300
    public int uiPanelOpacity = 215;     // 40 .. 245 alpha for cards/panels
    public float uiScale = 1.0f;         // Preset scale: 0.6, 0.75, 0.85, 1.0, 1.15, 1.25

    // Gemstone ESP (MelodySky-style)
    public boolean gemstoneEspEnabled = false;
    public String gemstoneEspKey = "key.keyboard.unknown";
    public int gemstoneEspRadius = 100;           // 1 .. 500 blocks
    public int gemstoneEspScanIntervalMs = 100;   // 100 .. 5000 ms

    // Temple Waypoint (Crystal Hollows Jungle Temple helper)
    public String templeWaypointRenderStyle = "NEU"; // NEU, Skytils
    public boolean gemstoneJade = true;
    public boolean gemstoneAmber = true;
    public boolean gemstoneTopaz = true;
    public boolean gemstoneSapphire = true;
    public boolean gemstoneAmethyst = true;
    public boolean gemstoneJasper = true;
    public boolean gemstoneRuby = true;
    public boolean gemstoneOpal = true;
    public boolean gemstoneOnyx = true;
    public boolean gemstoneAquamarine = true;
    public boolean gemstoneCitrine = true;
    public boolean gemstonePeridot = true;

    // Glacite Mineshaft Corpse & LittleFoot ESP
    public boolean corpseEspEnabled = false;
    public boolean corpseLapis = true;
    public boolean corpseUmber = true;
    public boolean corpseTungsten = true;
    public boolean littleFootEspEnabled = false;

    // Mining Profit Tracker
    public boolean miningProfitEnabled = false;
    public String miningProfitPriceMode = "NPC"; // NPC, BZ_SELL_OFFER, BZ_BUY_ORDER
    public String miningProfitDisplayMode = "PERSISTENT"; // PERSISTENT, SESSION
    public int miningProfitHudX = 12;
    public int miningProfitHudY = 140;
    public float miningProfitHudScale = 1.0f;

    // Scatha Mining Profit Tracker
    public boolean scathaProfitEnabled = false;
    public String scathaProfitPriceMode = "BZ_SELL_OFFER"; // NPC, BZ_SELL_OFFER, BZ_BUY_ORDER
    public String scathaProfitDisplayMode = "PERSISTENT"; // PERSISTENT, SESSION
    public int scathaProfitHudX = 12;
    public int scathaProfitHudY = 260;
    public float scathaProfitHudScale = 1.0f;

    // Nucleus Run Profit Tracker
    public boolean nucleusProfitEnabled = false;
    public String nucleusProfitPriceMode = "BZ_SELL_OFFER"; // NPC, BZ_SELL_OFFER, BZ_BUY_ORDER
    public String nucleusProfitDisplayMode = "PERSISTENT"; // PERSISTENT, SESSION
    public int nucleusProfitHudX = 12;
    public int nucleusProfitHudY = 380;
    public float nucleusProfitHudScale = 1.0f;

    // Party !vote Command
    public boolean partyVoteEnabled = true;

    // Custom Keybinds (InputConstants translation key names)
    public String openMenuKey = "key.keyboard.m";
    public String quickVoteKey = "key.keyboard.unknown";
    public String quickVoteYesKey = "key.keyboard.unknown";
    public String quickVoteNoKey = "key.keyboard.unknown";

    // Mineshaft !vote Streak Tracker (Party >= 5)
    public static final String DEFAULT_STREAK_MESSAGE = "";
    public boolean mineshaftStreakEnabled = false;
    public String mineshaftStreakMessage = "";
    public int mineshaftStreak = 0;

    // Cached last known Bazaar Buy Order prices for mining cost/key items
    public Map<String, Double> lastCostBzPrices = new ConcurrentHashMap<>();

    // Storage (EC/BP) Preview Overlay
    public boolean storageOverlayEnabled = true;
    public int storageOverlayColumns = 3;
    public int storageOverlayHeight = 3 * 18 * 6;
    public boolean storageOverlayRetainScroll = true;
    public int storageOverlayScrollSpeed = 10;
    public boolean storageOverlayInverseScroll = false;
    public boolean storageOverlayItemsBlockScroll = true;
    public boolean storageOverlayHighlightSearch = true;
    public boolean storageOverlayShowInactiveTooltips = true;
    public boolean storageOverlayOutlineActivePage = false;

    // Nametag (other players only: show nametag, distance, color palette)
    public boolean nametagEnabled = false;
    public boolean nametagShowDistance = false;
    public int nametagColor = 0xFFFF69B4;

    // Combat
    public boolean damageTrackerEnabled = false;
    public boolean muteGhastSoundsEnabled = false;
    public boolean t5WolfSolverEnabled = false;
    public boolean t5WolfShowTracer = true;
    public boolean t5WolfShowHighlight = true;
    public boolean t5WolfHideFakeWolves = true;
    public int t5WolfTracerColor = 0xFF22FF66;
    public int t5WolfHighlightColor = 0xFF22FF66;
    public boolean t5WolfForceNearestBoss = false;

    // Blaze Slayer (pure client-side 3D attunement box + Skytils-style floating HUD)
    public boolean blazeSlayerBoxEnabled = false;
    public boolean blazeSlayerHudEnabled = false;
    public int blazeSlayerHudX = 150;
    public int blazeSlayerHudY = 20;
    public float blazeSlayerHudScale = 1.0f;
    public boolean blazeSlayerForceNearest = false;

    // Enderman / Spider / Wolf Slayer Skytils-style floating HUDs
    public boolean endermanSlayerHudEnabled = false;
    public boolean endermanSlayerForceNearest = false;
    public int endermanSlayerHudX = 150;
    public int endermanSlayerHudY = 52;
    public float endermanSlayerHudScale = 1.0f;

    public boolean spiderSlayerHudEnabled = false;
    public boolean spiderSlayerForceNearest = false;
    public int spiderSlayerHudX = 150;
    public int spiderSlayerHudY = 90;
    public float spiderSlayerHudScale = 1.0f;

    public boolean wolfSlayerHudEnabled = false;
    public boolean wolfSlayerForceNearest = false;
    public int wolfSlayerHudX = 150;
    public int wolfSlayerHudY = 120;
    public float wolfSlayerHudScale = 1.0f;

    // Ragnarock Axe (Odin strength formula & title/chat alerts)
    public boolean ragnarockEnabled = false;
    public boolean ragnarockCastAlert = true;
    public boolean ragnarockCancelAlert = true;
    public boolean ragnarockStrengthMessage = true;
    public boolean ragnarockAnnounceParty = false;

    // Wither Shield Cooldown Tracker (Skytils port)
    public boolean witherShieldEnabled = false;
    public boolean witherShieldAssumeImpact = true;
    public int witherShieldHudX = 240;
    public int witherShieldHudY = 160;
    public float witherShieldHudScale = 1.0f;

    // Disable Blindness Fog (fog-only suppression; keeps MobEffects.BLINDNESS for IQ/PA timers)
    public boolean disableBlindnessFog = false;

    // Toolbox
    public boolean archfiendLaughEnabled = false;
    public boolean sifengRareDropSoundEnabled = false;
    public int archfiendLaughVolume = 50; // 0 .. 500 (50 = 1.0x native file volume, 500 = 10.0x)
    public boolean archfiendProfitHudEnabled = false;
    public int archfiendProfitHudX = 12;
    public int archfiendProfitHudY = 140;
    public float archfiendProfitHudScale = 1.0f;
    public float archfiendProfitCjkScale = 0.70f;
    public boolean archfiendProfitHideChinese = false;
    public int archfiendProfitMaxRows = 9; // 3, 5, 7, or 9 items per side
    public boolean blockUnboundKeyTrigger = true;

    // Slot Binding (NoammAddons one-step mutual bind + optional once-per-open pair lock)
    public boolean slotBindEnabled = false;
    public boolean slotBindOncePerOpen = true;
    public String slotBindKey = "key.keyboard.r";
    public boolean slotBindShowOverlay = true;
    public boolean slotBindHoverOnly = false;
    public Map<Integer, Integer> slotBindings = new ConcurrentHashMap<>();

    // FreeCam (100% pure client-side detached camera)
    public String freecamKey = "key.keyboard.unknown";
    public float freecamSpeed = 1.5f;
    public boolean freecamShowHud = true;

    // Chroma Shader (§z dynamic rainbow text)
    public boolean chromaEnabled = true;
    public float chromaSize = 30.0f;       // 5 .. 100
    public float chromaSpeed = 6.0f;       // 0.5 .. 20.0
    public float chromaSaturation = 0.75f; // 0.0 .. 1.0
    public String chromaDirection = "FORWARD_RIGHT"; // FORWARD_RIGHT, FORWARD_LEFT, BACKWARD_RIGHT, BACKWARD_LEFT

    // Custom Name (visual client-side name replacement)
    public boolean customNameEnabled = false;
    public String customNameText = "";
    public String customNameColorMode = "CHROMA"; // CHROMA, SOLID
    public int customNameColor = 0xFFFF55FF;
    public boolean customNameBold = false;
    public boolean customNameItalic = false;
    public boolean customNameUnderlined = false;

    // Hide own below-name health tag (scoreText) and drop nametag down into its slot
    public boolean hideSelfHealthTag = false;

    // Hide Armor (pure client-side render cancel; does not affect capes)
    public boolean hideArmorEnabled = false;
    public boolean hideArmorSelfOnly = true;
    public boolean hideArmorHelmet = true;
    public boolean hideArmorChestplate = true;
    public boolean hideArmorLeggings = true;
    public boolean hideArmorBoots = true;

    public static ModConfig getInstance() {
        if (instance == null) {
            load();
        }
        return instance;
    }

    public static void load() {
        if (CONFIG_FILE.exists()) {
            try (FileReader reader = new FileReader(CONFIG_FILE)) {
                instance = GSON.fromJson(reader, ModConfig.class);
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
        if (instance == null) {
            instance = new ModConfig();
            save();
        }
        if (instance.openMenuKey == null || instance.openMenuKey.isEmpty()) {
            instance.openMenuKey = "key.keyboard.m";
        }
        if (instance.quickVoteKey == null || instance.quickVoteKey.isEmpty()) {
            instance.quickVoteKey = "key.keyboard.unknown";
        }
        if (instance.quickVoteYesKey == null || instance.quickVoteYesKey.isEmpty()) {
            instance.quickVoteYesKey = "key.keyboard.unknown";
        }
        if (instance.quickVoteNoKey == null || instance.quickVoteNoKey.isEmpty()) {
            instance.quickVoteNoKey = "key.keyboard.unknown";
        }
        if (instance.nametagColor == 0) {
            instance.nametagColor = 0xFFFF69B4;
        } else {
            instance.nametagColor |= 0xFF000000;
        }
        if (instance.freecamKey == null || instance.freecamKey.isEmpty()) {
            instance.freecamKey = "key.keyboard.unknown";
        }
        if (instance.gemstoneEspKey == null || instance.gemstoneEspKey.isEmpty()) {
            instance.gemstoneEspKey = "key.keyboard.unknown";
        }
        if (!"Skytils".equalsIgnoreCase(instance.templeWaypointRenderStyle)) {
            instance.templeWaypointRenderStyle = "NEU";
        } else {
            instance.templeWaypointRenderStyle = "Skytils";
        }
        if (instance.freecamSpeed < 0.25f || instance.freecamSpeed > 6.0f || Float.isNaN(instance.freecamSpeed)) {
            instance.freecamSpeed = 1.5f;
        }
        if (instance.mineshaftStreakMessage == null) {
            instance.mineshaftStreakMessage = "";
        }
        if (instance.mineshaftStreak < 0) {
            instance.mineshaftStreak = 0;
        }
        if (!"SESSION".equalsIgnoreCase(instance.miningProfitDisplayMode)) {
            instance.miningProfitDisplayMode = "PERSISTENT";
        } else {
            instance.miningProfitDisplayMode = "SESSION";
        }
        if (!"SESSION".equalsIgnoreCase(instance.scathaProfitDisplayMode)) {
            instance.scathaProfitDisplayMode = "PERSISTENT";
        } else {
            instance.scathaProfitDisplayMode = "SESSION";
        }
        if (instance.scathaProfitPriceMode == null || instance.scathaProfitPriceMode.isBlank()) {
            instance.scathaProfitPriceMode = "BZ_SELL_OFFER";
        }
        if (!"SESSION".equalsIgnoreCase(instance.nucleusProfitDisplayMode)) {
            instance.nucleusProfitDisplayMode = "PERSISTENT";
        } else {
            instance.nucleusProfitDisplayMode = "SESSION";
        }
        if (instance.nucleusProfitPriceMode == null || instance.nucleusProfitPriceMode.isBlank()) {
            instance.nucleusProfitPriceMode = "BZ_SELL_OFFER";
        }
        if (instance.lastCostBzPrices == null) {
            instance.lastCostBzPrices = new ConcurrentHashMap<>();
        } else if (!(instance.lastCostBzPrices instanceof ConcurrentHashMap)) {
            instance.lastCostBzPrices = new ConcurrentHashMap<>(instance.lastCostBzPrices);
        }
        if (instance.chromaSize < 5.0f || instance.chromaSize > 100.0f || Float.isNaN(instance.chromaSize)) {
            instance.chromaSize = 30.0f;
        }
        if (instance.chromaSpeed < 0.5f || instance.chromaSpeed > 20.0f || Float.isNaN(instance.chromaSpeed)) {
            instance.chromaSpeed = 6.0f;
        }
        if (instance.chromaSaturation < 0.0f || instance.chromaSaturation > 1.0f || Float.isNaN(instance.chromaSaturation)) {
            instance.chromaSaturation = 0.75f;
        }
        if (instance.chromaDirection == null || instance.chromaDirection.isBlank()) {
            instance.chromaDirection = "FORWARD_RIGHT";
        }
        if (instance.customNameText == null) {
            instance.customNameText = "";
        }
        if (!"SOLID".equalsIgnoreCase(instance.customNameColorMode)) {
            instance.customNameColorMode = "CHROMA";
        } else {
            instance.customNameColorMode = "SOLID";
        }
        if (instance.customNameColor == 0) {
            instance.customNameColor = 0xFFFF55FF;
        } else {
            instance.customNameColor |= 0xFF000000;
        }
        if (instance.t5WolfTracerColor == 0) {
            instance.t5WolfTracerColor = 0xFF22FF66;
        } else {
            instance.t5WolfTracerColor |= 0xFF000000;
        }
        if (instance.t5WolfHighlightColor == 0) {
            instance.t5WolfHighlightColor = 0xFF22FF66;
        } else {
            instance.t5WolfHighlightColor |= 0xFF000000;
        }
        if (instance.archfiendLaughVolume < 0 || instance.archfiendLaughVolume > 500) {
            instance.archfiendLaughVolume = 50;
        }
        if (instance.archfiendProfitHudScale < 0.50f || instance.archfiendProfitHudScale > 2.00f) {
            instance.archfiendProfitHudScale = 1.0f;
        }
        if (instance.archfiendProfitCjkScale < 0.50f || instance.archfiendProfitCjkScale > 1.00f) {
            instance.archfiendProfitCjkScale = 0.70f;
        }
        if (instance.archfiendProfitMaxRows != 3
                && instance.archfiendProfitMaxRows != 5
                && instance.archfiendProfitMaxRows != 7
                && instance.archfiendProfitMaxRows != 9) {
            if (instance.archfiendProfitMaxRows <= 0) {
                instance.archfiendProfitMaxRows = 9;
            } else {
                int step = (int) Math.round((instance.archfiendProfitMaxRows - 3.0) / 2.0);
                instance.archfiendProfitMaxRows = 3 + Math.max(0, Math.min(3, step)) * 2;
            }
        }
        if (instance.blazeSlayerHudScale < 0.50f || instance.blazeSlayerHudScale > 2.00f || Float.isNaN(instance.blazeSlayerHudScale)) {
            instance.blazeSlayerHudScale = 1.0f;
        }
        if (instance.endermanSlayerHudScale < 0.50f || instance.endermanSlayerHudScale > 2.00f || Float.isNaN(instance.endermanSlayerHudScale)) {
            instance.endermanSlayerHudScale = 1.0f;
        }
        if (instance.spiderSlayerHudScale < 0.50f || instance.spiderSlayerHudScale > 2.00f || Float.isNaN(instance.spiderSlayerHudScale)) {
            instance.spiderSlayerHudScale = 1.0f;
        }
        if (instance.wolfSlayerHudScale < 0.50f || instance.wolfSlayerHudScale > 2.00f || Float.isNaN(instance.wolfSlayerHudScale)) {
            instance.wolfSlayerHudScale = 1.0f;
        }
        if (instance.witherShieldHudScale < 0.50f || instance.witherShieldHudScale > 2.00f || Float.isNaN(instance.witherShieldHudScale)) {
            instance.witherShieldHudScale = 1.0f;
        }
        if (instance.slotBindKey == null || instance.slotBindKey.isEmpty()) {
            instance.slotBindKey = "key.keyboard.r";
        }
        if (instance.slotBindings == null) {
            instance.slotBindings = new ConcurrentHashMap<>();
        } else {
            Map<Integer, Integer> cleaned = new ConcurrentHashMap<>();
            for (Map.Entry<Integer, Integer> entry : instance.slotBindings.entrySet()) {
                Integer inv = entry.getKey();
                Integer hb = entry.getValue();
                if (inv != null && hb != null && inv >= 0 && inv <= 45 && hb >= 36 && hb <= 44 && !inv.equals(hb)) {
                    cleaned.put(inv, hb);
                }
            }
            instance.slotBindings = cleaned;
        }
    }

    public static synchronized void save() {
        try {
            if (!CONFIG_DIR.exists()) {
                CONFIG_DIR.mkdirs();
            }
            try (FileWriter writer = new FileWriter(CONFIG_FILE)) {
                GSON.toJson(getInstance(), writer);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
