package com.dttdrt.addons.features.combat;

import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ModConfig;
import com.dttdrt.addons.core.feature.Feature;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Pure client-side Skytils-style floating HUDs (no background box) for
 * Enderman Slayer (Voidgloom Seraph), Spider Slayer (Tarantula Broodfather / Conjoined Brood),
 * and Wolf Slayer (Sven Packmaster / Packmaster Soul).
 * Uses SlayerOwnerHelper for real-IGN + /nick ownership detection (immune to cosmetic name mods)
 * and optional 20-block-limited Force Nearest Boss mode.
 */
public class SlayerHudFeature implements Feature {

    public enum SlayerKind {
        ENDERMAN,
        SPIDER,
        WOLF
    }

    private static final Identifier ENDERMAN_HUD_ID =
            Identifier.fromNamespaceAndPath("dttdrtaddons", "enderman_slayer_hud");
    private static final Identifier SPIDER_HUD_ID =
            Identifier.fromNamespaceAndPath("dttdrtaddons", "spider_slayer_hud");
    private static final Identifier WOLF_HUD_ID =
            Identifier.fromNamespaceAndPath("dttdrtaddons", "wolf_slayer_hud");

    private static final double SCAN_RADIUS = 48.0;
    private static final double SCAN_RADIUS_SQ = SCAN_RADIUS * SCAN_RADIUS;
    private static final double STAND_SCAN_RADIUS_SQ = (SCAN_RADIUS + 4.0) * (SCAN_RADIUS + 4.0);
    private static final long OWNED_BOSS_MEMORY_TTL_MS = 15_000L;

    private static final Pattern TIMER_TIME_PATTERN = Pattern.compile("\\b\\d+:\\d{2}\\b");
    private static final Pattern ENDERMAN_HITS_PATTERN = Pattern.compile("(?i)\\b\\d+\\s+hits?\\b");

    private static final Component ENDERMAN_SHIELD_PHASE =
            Component.literal("Shield Phase").withStyle(Style.EMPTY.withColor(0xFF55FF));
    private static final Component ENDERMAN_DAMAGE_PHASE =
            Component.literal("Damage Phase").withStyle(Style.EMPTY.withColor(0xFFAA00));

    private static final Component ENDERMAN_PREVIEW_1 =
            Component.literal("02:59").withStyle(Style.EMPTY.withColor(0xFF5555));
    private static final Component ENDERMAN_PREVIEW_2 = Component.empty()
            .append(Component.literal("\u2620 ").withStyle(Style.EMPTY.withColor(0xFF5555)))
            .append(Component.literal("Voidgloom Seraph IV ").withStyle(Style.EMPTY.withColor(0x55FFFF)))
            .append(Component.literal("65 Hits").withStyle(Style.EMPTY.withColor(0xFF55FF).withBold(true)));

    private static final Component SPIDER_PREVIEW_1 =
            Component.literal("02:59").withStyle(Style.EMPTY.withColor(0xFF5555));
    private static final Component SPIDER_PREVIEW_2 = Component.empty()
            .append(Component.literal("\u2620 ").withStyle(Style.EMPTY.withColor(0xAA00AA)))
            .append(Component.literal("Tarantula Broodfather V ").withStyle(Style.EMPTY.withColor(0xAA0000)))
            .append(Component.literal("6.3M/10M").withStyle(Style.EMPTY.withColor(0x55FF55)))
            .append(Component.literal("\u2764").withStyle(Style.EMPTY.withColor(0xFF5555)));

    private static final Component WOLF_PREVIEW_1 = Component.empty()
            .append(Component.literal("Vulnerable (2s) ").withStyle(Style.EMPTY.withColor(0xFFFF55)))
            .append(Component.literal("1 ").withStyle(Style.EMPTY.withColor(0x55FF55)))
            .append(Component.literal("03:18").withStyle(Style.EMPTY.withColor(0xFF5555)));
    private static final Component WOLF_PREVIEW_2 = Component.empty()
            .append(Component.literal("\u2620 ").withStyle(Style.EMPTY.withColor(0xFF5555)))
            .append(Component.literal("Packmaster Soul ").withStyle(Style.EMPTY.withColor(0xFFFFFF)))
            .append(Component.literal("28.4M/40M").withStyle(Style.EMPTY.withColor(0x55FF55)))
            .append(Component.literal("\u2764").withStyle(Style.EMPTY.withColor(0xFF5555)));

    private static final class TrackedSlayer {
        final Entity mob;
        volatile ArmorStand nameStand;
        volatile ArmorStand timerStand;
        SlayerOwnerHelper.OwnerMatch ownerMatch = SlayerOwnerHelper.OwnerMatch.NONE;

        TrackedSlayer(Entity mob, ArmorStand nameStand) {
            this.mob = mob;
            this.nameStand = nameStand;
        }
    }

    private static final class KindState {
        volatile TrackedSlayer active;
        volatile int ownedEntityId = -1;
        volatile long lastOwnedSeenMs = 0L;

        void clear() {
            active = null;
            ownedEntityId = -1;
            lastOwnedSeenMs = 0L;
        }
    }

    private record StandEntry(ArmorStand stand, String clean) {}

    private record HudLines(Component line1, Component line2, Component line3) {}

    private static SlayerHudFeature instance;

    private final Map<SlayerKind, KindState> states = new EnumMap<>(SlayerKind.class);

    public SlayerHudFeature() {
        for (SlayerKind k : SlayerKind.values()) {
            states.put(k, new KindState());
        }
    }

    public static SlayerHudFeature getInstance() {
        return instance;
    }

    @Override
    public String getId() {
        return "slayer_huds";
    }

    @Override
    public String getName() {
        return "Slayer Status HUDs";
    }

    @Override
    public String getCategory() {
        return "Combat";
    }

    @Override
    public boolean isEnabled() {
        if (!WhitelistManager.isAuthorized()) {
            return false;
        }
        ModConfig cfg = ModConfig.getInstance();
        return cfg.endermanSlayerHudEnabled || cfg.spiderSlayerHudEnabled || cfg.wolfSlayerHudEnabled;
    }

    @Override
    public void setEnabled(boolean enabled) {
        ModConfig cfg = ModConfig.getInstance();
        cfg.endermanSlayerHudEnabled = enabled;
        cfg.spiderSlayerHudEnabled = enabled;
        cfg.wolfSlayerHudEnabled = enabled;
        if (!enabled) {
            clearAll();
        }
    }

    @Override
    public void init() {
        instance = this;
        HudElementRegistry.attachElementAfter(
                VanillaHudElements.OVERLAY_MESSAGE,
                ENDERMAN_HUD_ID,
                (graphics, deltaTracker) -> renderHud(SlayerKind.ENDERMAN, graphics)
        );
        HudElementRegistry.attachElementAfter(
                VanillaHudElements.OVERLAY_MESSAGE,
                SPIDER_HUD_ID,
                (graphics, deltaTracker) -> renderHud(SlayerKind.SPIDER, graphics)
        );
        HudElementRegistry.attachElementAfter(
                VanillaHudElements.OVERLAY_MESSAGE,
                WOLF_HUD_ID,
                (graphics, deltaTracker) -> renderHud(SlayerKind.WOLF, graphics)
        );
    }

    @Override
    public void clientTick(Minecraft mc) {
        if (mc == null || mc.level == null || mc.player == null || !isEnabled()) {
            clearAll();
            return;
        }
        scanAndUpdate(mc);
    }

    private void clearAll() {
        for (KindState st : states.values()) {
            st.clear();
        }
    }

    private void scanAndUpdate(Minecraft mc) {
        ClientLevel level = mc.level;
        if (level == null) {
            clearAll();
            return;
        }
        ModConfig cfg = ModConfig.getInstance();
        boolean wantEnderman = cfg.endermanSlayerHudEnabled;
        boolean wantSpider = cfg.spiderSlayerHudEnabled;
        boolean wantWolf = cfg.wolfSlayerHudEnabled;

        if (!wantEnderman) states.get(SlayerKind.ENDERMAN).clear();
        if (!wantSpider) states.get(SlayerKind.SPIDER).clear();
        if (!wantWolf) states.get(SlayerKind.WOLF).clear();

        Vec3 playerPos = mc.player.position();
        Set<String> selfNames = SlayerOwnerHelper.getSelfNames(mc);
        long nowMs = System.currentTimeMillis();

        List<Entity> endermen = new ArrayList<>();
        List<Entity> spiders = new ArrayList<>();
        List<Entity> wolves = new ArrayList<>();

        List<ArmorStand> endermanNameStands = new ArrayList<>();
        List<ArmorStand> spiderNameStands = new ArrayList<>();
        List<ArmorStand> wolfNameStands = new ArrayList<>();
        List<ArmorStand> timerStands = new ArrayList<>();
        List<StandEntry> ownerStands = new ArrayList<>();

        for (Entity entity : level.entitiesForRendering()) {
            if (entity == null || entity.isRemoved()) continue;

            if (entity instanceof ArmorStand stand) {
                if (!stand.hasCustomName()) continue;
                Component comp = stand.getCustomName();
                if (comp == null) continue;
                if (stand.position().distanceToSqr(playerPos) > STAND_SCAN_RADIUS_SQ) continue;

                String clean = SlayerOwnerHelper.stripFormatting(comp.getString()).trim();
                if (clean.isEmpty()) continue;

                if (SlayerOwnerHelper.isOwnerStandText(clean)) {
                    ownerStands.add(new StandEntry(stand, clean));
                    continue;
                }

                String lower = clean.toLowerCase(Locale.ROOT);
                if (wantEnderman && lower.contains("voidgloom seraph")) {
                    endermanNameStands.add(stand);
                }
                if (wantSpider && (lower.contains("tarantula broodfather") || lower.contains("conjoined brood"))) {
                    spiderNameStands.add(stand);
                }
                if (wantWolf && (lower.contains("sven packmaster") || lower.contains("packmaster soul"))) {
                    wolfNameStands.add(stand);
                }
                if (!clean.startsWith("[Lv") && isStatusOrTimerStand(clean, lower)) {
                    timerStands.add(stand);
                }
                continue;
            }

            if (entity.position().distanceToSqr(playerPos) > SCAN_RADIUS_SQ) continue;
            String typePath = SlayerOwnerHelper.getEntityTypePath(entity);
            if (wantEnderman && "enderman".equals(typePath)) {
                endermen.add(entity);
            } else if (wantSpider && ("spider".equals(typePath) || "cave_spider".equals(typePath))) {
                spiders.add(entity);
            } else if (wantWolf && "wolf".equals(typePath)) {
                wolves.add(entity);
            }
        }

        List<ArmorStand> ownerStandEntities = new ArrayList<>(ownerStands.size());
        for (StandEntry e : ownerStands) {
            ownerStandEntities.add(e.stand);
        }

        if (wantEnderman) {
            updateSlayerKind(level, states.get(SlayerKind.ENDERMAN), endermen, endermanNameStands,
                    SlayerHudFeature::isEndermanBossName,
                    timerStands, ownerStands, ownerStandEntities, selfNames, playerPos,
                    cfg.endermanSlayerForceNearest, nowMs);
        }
        if (wantSpider) {
            updateSlayerKind(level, states.get(SlayerKind.SPIDER), spiders, spiderNameStands,
                    SlayerHudFeature::isSpiderBossName,
                    timerStands, ownerStands, ownerStandEntities, selfNames, playerPos,
                    cfg.spiderSlayerForceNearest, nowMs);
        }
        if (wantWolf) {
            updateSlayerKind(level, states.get(SlayerKind.WOLF), wolves, wolfNameStands,
                    SlayerHudFeature::isWolfBossName,
                    timerStands, ownerStands, ownerStandEntities, selfNames, playerPos,
                    cfg.wolfSlayerForceNearest, nowMs);
        }
    }

    private static boolean isEndermanBossName(String clean) {
        return clean.toLowerCase(Locale.ROOT).contains("voidgloom seraph");
    }

    private static boolean isSpiderBossName(String clean) {
        String lower = clean.toLowerCase(Locale.ROOT);
        return lower.contains("tarantula broodfather") || lower.contains("conjoined brood");
    }

    private static boolean isWolfBossName(String clean) {
        String lower = clean.toLowerCase(Locale.ROOT);
        return lower.contains("sven packmaster") || lower.contains("packmaster soul");
    }

    private static boolean isStatusOrTimerStand(String clean) {
        if (clean.startsWith("[Lv") || SlayerOwnerHelper.isOwnerStandText(clean)) {
            return false;
        }
        return isStatusOrTimerStand(clean, clean.toLowerCase(Locale.ROOT));
    }

    private static boolean isStatusOrTimerStand(String clean, String lower) {
        return TIMER_TIME_PATTERN.matcher(clean).find()
                || lower.contains("calling the pups")
                || lower.contains("vulnerable")
                || lower.contains("protected");
    }

    private static List<ArmorStand> filterUnused(List<ArmorStand> list, Set<Integer> usedIds) {
        List<ArmorStand> out = new ArrayList<>(list.size());
        for (ArmorStand st : list) {
            if (!usedIds.contains(st.getId())) {
                out.add(st);
            }
        }
        return out;
    }

    private static void bindDirectLinkedStands(ClientLevel level, TrackedSlayer ts, Set<String> selfNames,
                                               Set<Integer> usedTimerIds, Set<Integer> usedOwnerIds) {
        Entity anchor = ts.nameStand != null ? ts.nameStand : ts.mob;
        int maxOff = ts.nameStand != null ? 3 : 4;
        if (ts.timerStand == null) {
            ArmorStand timer = SlayerOwnerHelper.findLinkedStandByIdOffset(level, anchor, maxOff,
                    SlayerHudFeature::isStatusOrTimerStand);
            if (timer != null) {
                ts.timerStand = timer;
                usedTimerIds.add(timer.getId());
            }
        }
        if (ts.ownerMatch == SlayerOwnerHelper.OwnerMatch.NONE) {
            ArmorStand owner = SlayerOwnerHelper.findLinkedStandByIdOffset(level, anchor, maxOff,
                    SlayerOwnerHelper::isOwnerStandText);
            if (owner != null) {
                usedOwnerIds.add(owner.getId());
                String clean = SlayerOwnerHelper.stripFormatting(owner.getCustomName().getString()).trim();
                ts.ownerMatch = SlayerOwnerHelper.classifyOwnerStand(clean, selfNames);
            }
        }
    }

    private static void updateSlayerKind(ClientLevel level,
                                         KindState state,
                                         List<Entity> mobs,
                                         List<ArmorStand> nameStands,
                                         Predicate<String> isBossNamePredicate,
                                         List<ArmorStand> timerStands,
                                         List<StandEntry> ownerEntries,
                                         List<ArmorStand> ownerStandEntities,
                                         Set<String> selfNames,
                                         Vec3 playerPos,
                                         boolean forceNearest,
                                         long nowMs) {
        if (mobs.isEmpty()) {
            if (forceNearest || (nowMs - state.lastOwnedSeenMs) > OWNED_BOSS_MEMORY_TTL_MS) {
                state.clear();
            } else {
                state.active = null;
            }
            return;
        }

        int prevOwnedId = state.ownedEntityId;
        Set<Integer> usedNameIds = new HashSet<>();
        Set<Integer> usedTimerIds = new HashSet<>();
        Set<Integer> usedOwnerIds = new HashSet<>();

        List<TrackedSlayer> candidates = new ArrayList<>();
        List<Entity> unmatchedMobs = new ArrayList<>();

        // Direct entity-ID binding first (excludes regular mobs with their own non-boss nametags)
        for (Entity mob : mobs) {
            ArmorStand direct = SlayerOwnerHelper.resolveDirectNameStand(level, mob);
            if (direct != null) {
                String clean = SlayerOwnerHelper.stripFormatting(direct.getCustomName().getString()).trim();
                if (isBossNamePredicate.test(clean)) {
                    TrackedSlayer ts = new TrackedSlayer(mob, direct);
                    usedNameIds.add(direct.getId());
                    bindDirectLinkedStands(level, ts, selfNames, usedTimerIds, usedOwnerIds);
                    candidates.add(ts);
                }
            } else {
                unmatchedMobs.add(mob);
            }
        }

        // Spatial fallback only for unmatched mobs with health compatibility check
        List<ArmorStand> availNames = filterUnused(nameStands, usedNameIds);
        int[] nameMatch = SlayerOwnerHelper.matchNameStandsToMobs(unmatchedMobs, availNames, 1.8, -0.5, 4.8);
        for (int i = 0; i < unmatchedMobs.size(); i++) {
            Entity mob = unmatchedMobs.get(i);
            ArmorStand ns = nameMatch[i] >= 0 ? availNames.get(nameMatch[i]) : null;
            if (ns != null || (!forceNearest && prevOwnedId != -1 && mob.getId() == prevOwnedId)) {
                TrackedSlayer ts = new TrackedSlayer(mob, ns);
                if (ns != null) {
                    usedNameIds.add(ns.getId());
                    bindDirectLinkedStands(level, ts, selfNames, usedTimerIds, usedOwnerIds);
                }
                candidates.add(ts);
            }
        }

        if (candidates.isEmpty()) {
            if (forceNearest || (nowMs - state.lastOwnedSeenMs) > OWNED_BOSS_MEMORY_TTL_MS) {
                state.clear();
            } else {
                state.active = null;
            }
            return;
        }

        // Spatial fallback only for candidates still missing timer/owner stands
        List<TrackedSlayer> needTimer = new ArrayList<>();
        List<Entity> needTimerEntities = new ArrayList<>();
        List<TrackedSlayer> needOwner = new ArrayList<>();
        List<Entity> needOwnerEntities = new ArrayList<>();
        for (TrackedSlayer ts : candidates) {
            if (ts.timerStand == null) {
                needTimer.add(ts);
                needTimerEntities.add(ts.mob);
            }
            if (ts.ownerMatch == SlayerOwnerHelper.OwnerMatch.NONE) {
                needOwner.add(ts);
                needOwnerEntities.add(ts.mob);
            }
        }
        if (!needTimer.isEmpty()) {
            List<ArmorStand> availTimers = filterUnused(timerStands, usedTimerIds);
            int[] timerMatch = SlayerOwnerHelper.matchStandsToMobs(needTimerEntities, availTimers, 1.8, -0.5, 5.2);
            for (int i = 0; i < needTimer.size(); i++) {
                if (timerMatch[i] >= 0) {
                    needTimer.get(i).timerStand = availTimers.get(timerMatch[i]);
                }
            }
        }
        if (!needOwner.isEmpty()) {
            List<StandEntry> availOwnerEntries = new ArrayList<>(ownerEntries.size());
            List<ArmorStand> availOwnerStands = new ArrayList<>(ownerStandEntities.size());
            for (StandEntry e : ownerEntries) {
                if (!usedOwnerIds.contains(e.stand.getId())) {
                    availOwnerEntries.add(e);
                    availOwnerStands.add(e.stand);
                }
            }
            int[] ownerMatch = SlayerOwnerHelper.matchStandsToMobs(needOwnerEntities, availOwnerStands, 1.8, -0.5, 5.8);
            for (int i = 0; i < needOwner.size(); i++) {
                if (ownerMatch[i] >= 0) {
                    needOwner.get(i).ownerMatch =
                            SlayerOwnerHelper.classifyOwnerStand(availOwnerEntries.get(ownerMatch[i]).clean, selfNames);
                }
            }
        }

        if (forceNearest) {
            // Force Nearest Boss mode: strictly within 20 blocks of the player
            TrackedSlayer best = null;
            double bestDistSq = SlayerOwnerHelper.FORCE_NEAREST_RADIUS_SQ;
            for (TrackedSlayer ts : candidates) {
                double dSq = ts.mob.position().distanceToSqr(playerPos);
                if (dSq <= SlayerOwnerHelper.FORCE_NEAREST_RADIUS_SQ && dSq < bestDistSq) {
                    bestDistSq = dSq;
                    best = ts;
                }
            }
            state.active = best;
            return;
        }

        // Strict Own Boss mode
        TrackedSlayer ownBoss = null;
        double ownDistSq = Double.MAX_VALUE;
        TrackedSlayer remembered = null;

        for (TrackedSlayer ts : candidates) {
            if (ts.ownerMatch == SlayerOwnerHelper.OwnerMatch.OTHER) {
                if (ts.mob.getId() == prevOwnedId) {
                    state.ownedEntityId = -1;
                }
                continue;
            }
            if (ts.ownerMatch == SlayerOwnerHelper.OwnerMatch.OWN) {
                double dSq = ts.mob.position().distanceToSqr(playerPos);
                if (dSq < ownDistSq) {
                    ownDistSq = dSq;
                    ownBoss = ts;
                }
            } else if (prevOwnedId != -1 && ts.mob.getId() == prevOwnedId) {
                remembered = ts;
            }
        }

        TrackedSlayer selected = ownBoss != null ? ownBoss : remembered;
        if (selected != null) {
            state.active = selected;
            state.ownedEntityId = selected.mob.getId();
            state.lastOwnedSeenMs = nowMs;
        } else {
            state.active = null;
            if ((nowMs - state.lastOwnedSeenMs) > OWNED_BOSS_MEMORY_TTL_MS) {
                state.ownedEntityId = -1;
            }
        }
    }

    private void renderHud(SlayerKind kind, GuiGraphicsExtractor graphics) {
        Minecraft mc = Minecraft.getInstance();
        if (!WhitelistManager.isAuthorized() || mc == null || mc.player == null || mc.level == null
                || mc.options.hideGui || mc.screen != null) {
            return;
        }
        ModConfig cfg = ModConfig.getInstance();
        boolean enabled = switch (kind) {
            case ENDERMAN -> cfg.endermanSlayerHudEnabled;
            case SPIDER -> cfg.spiderSlayerHudEnabled;
            case WOLF -> cfg.wolfSlayerHudEnabled;
        };
        if (!enabled) return;

        int x = switch (kind) {
            case ENDERMAN -> cfg.endermanSlayerHudX;
            case SPIDER -> cfg.spiderSlayerHudX;
            case WOLF -> cfg.wolfSlayerHudX;
        };
        int y = switch (kind) {
            case ENDERMAN -> cfg.endermanSlayerHudY;
            case SPIDER -> cfg.spiderSlayerHudY;
            case WOLF -> cfg.wolfSlayerHudY;
        };
        float scale = switch (kind) {
            case ENDERMAN -> cfg.endermanSlayerHudScale;
            case SPIDER -> cfg.spiderSlayerHudScale;
            case WOLF -> cfg.wolfSlayerHudScale;
        };
        renderHudAt(kind, graphics, mc, x, y, scale, false);
    }

    private HudLines resolveHudLines(SlayerKind kind, boolean previewMode) {
        KindState state = states.get(kind);
        TrackedSlayer ts = state != null ? state.active : null;
        Component line1 = null;
        Component line2 = null;
        Component line3 = null;

        if (ts != null) {
            if (isLiveNamedStand(ts.timerStand)) {
                line1 = ts.timerStand.getCustomName();
            }
            if (isLiveNamedStand(ts.nameStand)) {
                line2 = ts.nameStand.getCustomName();
            }
            if (kind == SlayerKind.ENDERMAN && line2 != null) {
                String clean = SlayerOwnerHelper.stripFormatting(line2.getString());
                line3 = ENDERMAN_HITS_PATTERN.matcher(clean).find()
                        ? ENDERMAN_SHIELD_PHASE
                        : ENDERMAN_DAMAGE_PHASE;
            }
        }

        if (line1 == null && line2 == null) {
            if (!previewMode) {
                return null;
            }
            return switch (kind) {
                case ENDERMAN -> new HudLines(ENDERMAN_PREVIEW_1, ENDERMAN_PREVIEW_2, ENDERMAN_SHIELD_PHASE);
                case SPIDER -> new HudLines(SPIDER_PREVIEW_1, SPIDER_PREVIEW_2, null);
                case WOLF -> new HudLines(WOLF_PREVIEW_1, WOLF_PREVIEW_2, null);
            };
        }
        return new HudLines(line1, line2, line3);
    }

    private static boolean isLiveNamedStand(ArmorStand stand) {
        return stand != null && !stand.isRemoved() && stand.hasCustomName() && stand.getCustomName() != null;
    }

    public int[] getHudBounds(SlayerKind kind, Minecraft mc, float scale, boolean previewMode) {
        HudLines lines = resolveHudLines(kind, previewMode);
        int baseH = kind == SlayerKind.ENDERMAN ? 30 : 20;
        if (lines == null || mc == null || mc.font == null) {
            return new int[]{Math.round(120 * scale), Math.round(baseH * scale)};
        }
        int w1 = lines.line1() != null ? mc.font.width(lines.line1()) : 0;
        int w2 = lines.line2() != null ? mc.font.width(lines.line2()) : 0;
        int w3 = lines.line3() != null ? mc.font.width(lines.line3()) : 0;
        int baseW = Math.max(80, Math.max(w1, Math.max(w2, w3)));
        return new int[]{Math.round(baseW * scale), Math.round(baseH * scale)};
    }

    public void renderHudAt(SlayerKind kind, GuiGraphicsExtractor graphics, Minecraft mc,
                            int x, int y, float scale, boolean previewMode) {
        HudLines lines = resolveHudLines(kind, previewMode);
        if (lines == null || mc == null || mc.font == null) return;

        // Skytils-style floating transparent text: no background fill, no outline
        graphics.pose().pushMatrix();
        graphics.pose().translate((float) x, (float) y);
        graphics.pose().scale(scale, scale);

        if (lines.line1() != null) {
            graphics.text(mc.font, lines.line1(), 0, 0, 0xFFFFFFFF);
        }
        if (lines.line2() != null) {
            graphics.text(mc.font, lines.line2(), 0, 10, 0xFFFFFFFF);
        }
        if (lines.line3() != null) {
            graphics.text(mc.font, lines.line3(), 0, 20, 0xFFFFFFFF);
        }

        graphics.pose().popMatrix();
    }
}
