package com.dttdrt.addons.features.combat;

import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ModConfig;
import com.dttdrt.addons.core.feature.Feature;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.skeleton.AbstractSkeleton;
import net.minecraft.world.entity.monster.zombie.ZombifiedPiglin;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure client-side Blaze Slayer helper combining:
 * - Zero-delay attunement-colored 3D boxes (outline + translucent fill, depth-tested, hidden when IMMUNE)
 *   for the nearest Inferno Demonlord and its nearby Quazii / Typhoeus demons.
 * - Skytils-style floating transparent text HUD (no background box) displaying live boss status/HP.
 * Uses nearest-entity matching instead of player name binding and does not read custom scoreboards.
 */
public class BlazeSlayerFeature implements Feature {

    private static final Identifier HUD_ID =
            Identifier.fromNamespaceAndPath("dttdrtaddons", "blaze_slayer_hud");

    private static final double SCAN_RADIUS = 48.0;
    private static final double SCAN_RADIUS_SQ = SCAN_RADIUS * SCAN_RADIUS;
    private static final double STAND_SCAN_RADIUS_SQ = (SCAN_RADIUS + 4.0) * (SCAN_RADIUS + 4.0);
    private static final double DEMON_BOSS_RADIUS_SQ = 28.0 * 28.0;
    private static final long OWNED_BOSS_MEMORY_TTL_MS = 15_000L;
    private static final float BOX_LINE_WIDTH = 2.5f;

    // Circled uppercase letters used by Hypixel for Quazii / Typhoeus nametags
    private static final String QUAZII_FANCY = "\u24C6\u24CA\u24B6\u24CF\u24BE\u24BE";
    private static final String TYPHOEUS_FANCY = "\u24C9\u24CE\u24C5\u24BD\u24C4\u24BA\u24CA\u24C8";

    private static final Pattern FORMATTING_CODE = Pattern.compile("\u00A7[0-9a-fk-orA-FK-OR]");
    private static final Pattern TIMER_TIME_PATTERN = Pattern.compile("\\b\\d+:\\d{2}\\b");

    private enum Attunement {
        ASHEN(0xFF707070, 0x45555555),
        CRYSTAL(0xFF55FFFF, 0x4555FFFF),
        AURIC(0xFFFFFF55, 0x45FFFF55),
        SPIRIT(0xFFFFFFFF, 0x45FFFFFF),
        IMMUNE(0, 0);

        final int strokeArgb;
        final int fillArgb;

        Attunement(int strokeArgb, int fillArgb) {
            this.strokeArgb = strokeArgb;
            this.fillArgb = fillArgb;
        }
    }

    private enum MobRole {
        BOSS,
        QUAZII,
        TYPHOEUS
    }

    private static final class TrackedMob {
        final Entity mob;
        final MobRole role;
        volatile ArmorStand nameStand;
        volatile ArmorStand timerStand;
        ArmorStand ownerStand;
        SlayerOwnerHelper.OwnerMatch ownerMatch = SlayerOwnerHelper.OwnerMatch.NONE;

        TrackedMob(Entity mob, MobRole role, ArmorStand nameStand, ArmorStand timerStand) {
            this.mob = mob;
            this.role = role;
            this.nameStand = nameStand;
            this.timerStand = timerStand;
        }
    }

    private record StandInfo(ArmorStand stand, String clean, boolean isBossName, boolean isQuaziiName,
                             boolean isTyphoeusName, boolean isTimer, boolean isOwner) {}

    private record PairCandidate(int mobIdx, int standIdx, double score) {}

    private record HudLines(Component line1, Component line2) {}

    private static BlazeSlayerFeature instance;

    private volatile TrackedMob activeBoss;
    private volatile TrackedMob activeQuazii;
    private volatile TrackedMob activeTyphoeus;
    private volatile Vec3 lastBossPos;
    private volatile int ownedBossEntityId = -1;
    private volatile long lastOwnedBossSeenMs = 0L;

    private static final Component PREVIEW_LINE_1 = Component.empty()
            .append(Component.literal("CRYSTAL").withStyle(Style.EMPTY.withColor(0x55FFFF).withBold(true)))
            .append(Component.literal(" \u26682 ").withStyle(Style.EMPTY.withColor(0x55FFFF)))
            .append(Component.literal("02:59").withStyle(Style.EMPTY.withColor(0xFF5555)));

    private static final Component PREVIEW_LINE_2 = Component.empty()
            .append(Component.literal("\u2620 ").withStyle(Style.EMPTY.withColor(0xFF5555)))
            .append(Component.literal("Inferno Demonlord ").withStyle(Style.EMPTY.withColor(0x55FFFF)))
            .append(Component.literal("150M").withStyle(Style.EMPTY.withColor(0x55FF55)))
            .append(Component.literal("\u2764").withStyle(Style.EMPTY.withColor(0xFF5555)));

    public static BlazeSlayerFeature getInstance() {
        return instance;
    }

    @Override
    public String getId() {
        return "blaze_slayer";
    }

    @Override
    public String getName() {
        return "Blaze Slayer";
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
        return cfg.blazeSlayerBoxEnabled || cfg.blazeSlayerHudEnabled;
    }

    @Override
    public void setEnabled(boolean enabled) {
        ModConfig cfg = ModConfig.getInstance();
        cfg.blazeSlayerBoxEnabled = enabled;
        cfg.blazeSlayerHudEnabled = enabled;
        if (!enabled) {
            clearTracked();
        }
    }

    @Override
    public void init() {
        instance = this;
        LevelRenderEvents.BEFORE_GIZMOS.register(context -> renderBoxes());
        HudElementRegistry.attachElementAfter(
                VanillaHudElements.OVERLAY_MESSAGE,
                HUD_ID,
                (graphics, deltaTracker) -> renderHud(graphics)
        );
    }

    @Override
    public void clientTick(Minecraft mc) {
        if (mc == null || mc.level == null || mc.player == null || !isEnabled()) {
            clearTracked();
            return;
        }
        scanAndBindEntities(mc);
    }

    private void clearTracked() {
        activeBoss = null;
        activeQuazii = null;
        activeTyphoeus = null;
        lastBossPos = null;
        ownedBossEntityId = -1;
        lastOwnedBossSeenMs = 0L;
    }

    private void scanAndBindEntities(Minecraft mc) {
        ClientLevel level = mc.level;
        Vec3 playerPos = mc.player.position();
        if (level == null) {
            clearTracked();
            return;
        }

        long nowMs = System.currentTimeMillis();
        boolean forceNearest = ModConfig.getInstance().blazeSlayerForceNearest;
        Set<String> selfNames = SlayerOwnerHelper.getSelfNames(mc);

        List<Blaze> blazes = new ArrayList<>();
        List<AbstractSkeleton> skeletons = new ArrayList<>();
        List<ZombifiedPiglin> piglins = new ArrayList<>();
        List<StandInfo> bossNameStands = new ArrayList<>();
        List<StandInfo> quaziiNameStands = new ArrayList<>();
        List<StandInfo> typhoeusNameStands = new ArrayList<>();
        List<StandInfo> timerStands = new ArrayList<>();
        List<StandInfo> ownerStands = new ArrayList<>();

        for (Entity entity : level.entitiesForRendering()) {
            if (entity == null || entity.isRemoved()) continue;

            if (entity instanceof ArmorStand stand) {
                if (!stand.hasCustomName()) continue;
                Component comp = stand.getCustomName();
                if (comp == null) continue;
                double dSq = stand.position().distanceToSqr(playerPos);
                if (dSq > STAND_SCAN_RADIUS_SQ) continue;

                String clean = stripFormatting(comp.getString()).trim();
                if (clean.isEmpty()) continue;

                String lower = clean.toLowerCase(Locale.ROOT);
                boolean isOwner = SlayerOwnerHelper.isOwnerStandText(clean);
                boolean isBossName = !isOwner && lower.contains("inferno demonlord");
                boolean isQuaziiName = !isOwner && (clean.contains(QUAZII_FANCY) || lower.contains("quazii"));
                boolean isTyphoeusName = !isOwner && (clean.contains(TYPHOEUS_FANCY) || lower.contains("typhoeus"));
                boolean isTimer = !isOwner
                        && !clean.startsWith("[Lv")
                        && (parseAttunement(clean) != null || TIMER_TIME_PATTERN.matcher(clean).find());

                if (isOwner || isBossName || isQuaziiName || isTyphoeusName || isTimer) {
                    StandInfo info = new StandInfo(stand, clean, isBossName, isQuaziiName, isTyphoeusName, isTimer, isOwner);
                    if (isOwner) ownerStands.add(info);
                    if (isBossName) bossNameStands.add(info);
                    if (isQuaziiName) quaziiNameStands.add(info);
                    if (isTyphoeusName) typhoeusNameStands.add(info);
                    if (isTimer) timerStands.add(info);
                }
            } else if (entity instanceof Blaze blaze) {
                if (blaze.position().distanceToSqr(playerPos) <= SCAN_RADIUS_SQ) {
                    blazes.add(blaze);
                }
            } else if (entity instanceof AbstractSkeleton skeleton) {
                if (skeleton.position().distanceToSqr(playerPos) <= SCAN_RADIUS_SQ) {
                    skeletons.add(skeleton);
                }
            } else if (entity instanceof ZombifiedPiglin piglin) {
                if (piglin.position().distanceToSqr(playerPos) <= SCAN_RADIUS_SQ) {
                    piglins.add(piglin);
                }
            }
        }

        // Preserve existing boss reference during split phase when boss becomes invisible
        int prevOwnedId = ownedBossEntityId;
        TrackedMob prevBoss = activeBoss;
        int keepBossId = forceNearest
                ? ((prevBoss != null && prevBoss.mob != null && !prevBoss.mob.isRemoved()
                    && prevBoss.mob.position().distanceToSqr(playerPos) <= SlayerOwnerHelper.FORCE_NEAREST_RADIUS_SQ)
                    ? prevBoss.mob.getId() : -1)
                : prevOwnedId;

        List<TrackedMob> allCandidates = new ArrayList<>();
        Set<Integer> usedNameStandIds = new HashSet<>();
        Set<Integer> usedTimerStandIds = new HashSet<>();
        Set<Integer> usedOwnerStandIds = new HashSet<>();

        // 1. Direct entity-ID binding for Blazes (excludes regular mobs like Millennia-Aged Blaze)
        List<TrackedMob> bossCandidates = new ArrayList<>();
        List<Blaze> unmatchedBlazes = new ArrayList<>();
        for (Blaze b : blazes) {
            ArmorStand direct = SlayerOwnerHelper.resolveDirectNameStand(level, b);
            if (direct != null) {
                String directClean = stripFormatting(direct.getCustomName().getString()).trim();
                if (isBossNameText(directClean)) {
                    TrackedMob tm = new TrackedMob(b, MobRole.BOSS, direct, null);
                    usedNameStandIds.add(direct.getId());
                    bindDirectLinkedStands(level, tm, selfNames, usedTimerStandIds, usedOwnerStandIds);
                    bossCandidates.add(tm);
                    allCandidates.add(tm);
                }
                // If direct nametag belongs to a different mob, exclude b completely from boss matching
            } else {
                unmatchedBlazes.add(b);
            }
        }
        List<ArmorStand> availBossStands = collectUnusedStands(bossNameStands, usedNameStandIds);
        int[] bossFallback = SlayerOwnerHelper.matchNameStandsToMobs(unmatchedBlazes, availBossStands, 1.6, -0.5, 4.5);
        for (int i = 0; i < unmatchedBlazes.size(); i++) {
            Blaze b = unmatchedBlazes.get(i);
            ArmorStand ns = bossFallback[i] >= 0 ? availBossStands.get(bossFallback[i]) : null;
            if (ns != null || (keepBossId != -1 && b.getId() == keepBossId)) {
                TrackedMob tm = new TrackedMob(b, MobRole.BOSS, ns, null);
                if (ns != null) {
                    usedNameStandIds.add(ns.getId());
                    bindDirectLinkedStands(level, tm, selfNames, usedTimerStandIds, usedOwnerStandIds);
                }
                bossCandidates.add(tm);
                allCandidates.add(tm);
            }
        }

        // 2. Direct entity-ID binding for Quazii (AbstractSkeleton)
        List<TrackedMob> quaziiCandidates = new ArrayList<>();
        List<AbstractSkeleton> unmatchedSkeletons = new ArrayList<>();
        for (AbstractSkeleton s : skeletons) {
            ArmorStand direct = SlayerOwnerHelper.resolveDirectNameStand(level, s);
            if (direct != null) {
                String directClean = stripFormatting(direct.getCustomName().getString()).trim();
                if (isQuaziiNameText(directClean)) {
                    TrackedMob tm = new TrackedMob(s, MobRole.QUAZII, direct, null);
                    usedNameStandIds.add(direct.getId());
                    bindDirectLinkedStands(level, tm, selfNames, usedTimerStandIds, usedOwnerStandIds);
                    quaziiCandidates.add(tm);
                    allCandidates.add(tm);
                }
            } else {
                unmatchedSkeletons.add(s);
            }
        }
        List<ArmorStand> availQuaziiStands = collectUnusedStands(quaziiNameStands, usedNameStandIds);
        int[] quaziiFallback = SlayerOwnerHelper.matchNameStandsToMobs(unmatchedSkeletons, availQuaziiStands, 1.6, -0.5, 4.5);
        for (int i = 0; i < unmatchedSkeletons.size(); i++) {
            if (quaziiFallback[i] >= 0) {
                ArmorStand ns = availQuaziiStands.get(quaziiFallback[i]);
                TrackedMob tm = new TrackedMob(unmatchedSkeletons.get(i), MobRole.QUAZII, ns, null);
                usedNameStandIds.add(ns.getId());
                bindDirectLinkedStands(level, tm, selfNames, usedTimerStandIds, usedOwnerStandIds);
                quaziiCandidates.add(tm);
                allCandidates.add(tm);
            }
        }

        // 3. Direct entity-ID binding for Typhoeus (ZombifiedPiglin)
        List<TrackedMob> typhoeusCandidates = new ArrayList<>();
        List<ZombifiedPiglin> unmatchedPiglins = new ArrayList<>();
        for (ZombifiedPiglin p : piglins) {
            ArmorStand direct = SlayerOwnerHelper.resolveDirectNameStand(level, p);
            if (direct != null) {
                String directClean = stripFormatting(direct.getCustomName().getString()).trim();
                if (isTyphoeusNameText(directClean)) {
                    TrackedMob tm = new TrackedMob(p, MobRole.TYPHOEUS, direct, null);
                    usedNameStandIds.add(direct.getId());
                    bindDirectLinkedStands(level, tm, selfNames, usedTimerStandIds, usedOwnerStandIds);
                    typhoeusCandidates.add(tm);
                    allCandidates.add(tm);
                }
            } else {
                unmatchedPiglins.add(p);
            }
        }
        List<ArmorStand> availTyphoeusStands = collectUnusedStands(typhoeusNameStands, usedNameStandIds);
        int[] typhoeusFallback = SlayerOwnerHelper.matchNameStandsToMobs(unmatchedPiglins, availTyphoeusStands, 1.6, -0.5, 4.5);
        for (int i = 0; i < unmatchedPiglins.size(); i++) {
            if (typhoeusFallback[i] >= 0) {
                ArmorStand ns = availTyphoeusStands.get(typhoeusFallback[i]);
                TrackedMob tm = new TrackedMob(unmatchedPiglins.get(i), MobRole.TYPHOEUS, ns, null);
                usedNameStandIds.add(ns.getId());
                bindDirectLinkedStands(level, tm, selfNames, usedTimerStandIds, usedOwnerStandIds);
                typhoeusCandidates.add(tm);
                allCandidates.add(tm);
            }
        }

        // 4. Spatial fallback ONLY for candidates still missing timer or owner stands
        List<TrackedMob> needTimer = new ArrayList<>();
        List<Entity> needTimerEntities = new ArrayList<>();
        List<TrackedMob> needOwner = new ArrayList<>();
        List<Entity> needOwnerEntities = new ArrayList<>();
        for (TrackedMob tm : allCandidates) {
            if (tm.timerStand == null) {
                needTimer.add(tm);
                needTimerEntities.add(tm.mob);
            }
            if (tm.ownerStand == null) {
                needOwner.add(tm);
                needOwnerEntities.add(tm.mob);
            }
        }
        if (!needTimer.isEmpty()) {
            List<ArmorStand> availTimers = collectUnusedStands(timerStands, usedTimerStandIds);
            int[] timerMatch = SlayerOwnerHelper.matchStandsToMobs(needTimerEntities, availTimers, 1.6, -0.5, 4.8);
            for (int i = 0; i < needTimer.size(); i++) {
                if (timerMatch[i] >= 0) {
                    needTimer.get(i).timerStand = availTimers.get(timerMatch[i]);
                }
            }
        }
        if (!needOwner.isEmpty()) {
            List<ArmorStand> availOwners = collectUnusedStands(ownerStands, usedOwnerStandIds);
            int[] ownerMatch = SlayerOwnerHelper.matchStandsToMobs(needOwnerEntities, availOwners, 1.8, -0.5, 5.5);
            for (int i = 0; i < needOwner.size(); i++) {
                if (ownerMatch[i] >= 0) {
                    ArmorStand os = availOwners.get(ownerMatch[i]);
                    TrackedMob tm = needOwner.get(i);
                    tm.ownerStand = os;
                    String clean = stripFormatting(os.getCustomName().getString()).trim();
                    tm.ownerMatch = SlayerOwnerHelper.classifyOwnerStand(clean, selfNames);
                }
            }
        }

        if (forceNearest) {
            // Force Nearest Boss mode: strictly within 20 blocks of the player
            TrackedMob nearestBoss = pickNearestWithin(bossCandidates, playerPos,
                    SlayerOwnerHelper.FORCE_NEAREST_RADIUS_SQ, null, 0.0);
            Vec3 bossAnchor = nearestBoss != null ? nearestBoss.mob.position() : null;
            if (bossAnchor != null) {
                lastBossPos = bossAnchor;
            } else {
                lastBossPos = null;
            }
            TrackedMob nearestQuazii = pickNearestWithin(quaziiCandidates, playerPos,
                    SlayerOwnerHelper.FORCE_NEAREST_RADIUS_SQ, bossAnchor, DEMON_BOSS_RADIUS_SQ);
            TrackedMob nearestTyphoeus = pickNearestWithin(typhoeusCandidates, playerPos,
                    SlayerOwnerHelper.FORCE_NEAREST_RADIUS_SQ, bossAnchor, DEMON_BOSS_RADIUS_SQ);
            activeBoss = nearestBoss;
            activeQuazii = nearestQuazii;
            activeTyphoeus = nearestTyphoeus;
            return;
        }

        // Strict Own Boss mode: match Spawned by: / <name>'s SLAYER BOSS against real IGN + /nick
        List<Vec3> otherBossPositions = new ArrayList<>();
        TrackedMob ownBoss = null;
        double ownBossDistSq = Double.MAX_VALUE;
        TrackedMob rememberedBoss = null;

        for (TrackedMob tm : bossCandidates) {
            if (tm.ownerMatch == SlayerOwnerHelper.OwnerMatch.OTHER) {
                otherBossPositions.add(tm.mob.position());
                if (tm.mob.getId() == prevOwnedId) {
                    ownedBossEntityId = -1;
                }
                continue;
            }
            if (tm.ownerMatch == SlayerOwnerHelper.OwnerMatch.OWN) {
                double dSq = tm.mob.position().distanceToSqr(playerPos);
                if (dSq < ownBossDistSq) {
                    ownBossDistSq = dSq;
                    ownBoss = tm;
                }
            } else if (prevOwnedId != -1 && tm.mob.getId() == prevOwnedId) {
                rememberedBoss = tm;
            }
        }

        TrackedMob selectedBoss = ownBoss != null ? ownBoss : rememberedBoss;
        Vec3 bossAnchor = null;
        if (selectedBoss != null) {
            ownedBossEntityId = selectedBoss.mob.getId();
            bossAnchor = selectedBoss.mob.position();
            lastBossPos = bossAnchor;
            lastOwnedBossSeenMs = nowMs;
        } else if (lastBossPos != null && (nowMs - lastOwnedBossSeenMs) <= OWNED_BOSS_MEMORY_TTL_MS) {
            bossAnchor = lastBossPos;
        } else {
            ownedBossEntityId = -1;
            lastBossPos = null;
            lastOwnedBossSeenMs = 0L;
        }

        TrackedMob selectedQuazii = pickOwnedDemon(quaziiCandidates, playerPos, bossAnchor, otherBossPositions);
        TrackedMob selectedTyphoeus = pickOwnedDemon(typhoeusCandidates, playerPos, bossAnchor, otherBossPositions);

        activeBoss = selectedBoss;
        activeQuazii = selectedQuazii;
        activeTyphoeus = selectedTyphoeus;
    }

    private static TrackedMob pickOwnedDemon(List<TrackedMob> candidates, Vec3 playerPos,
                                             Vec3 ownBossAnchor, List<Vec3> otherBossPositions) {
        if (candidates.isEmpty()) return null;

        // 1. Direct owner match on demon itself
        TrackedMob directOwn = null;
        double directDistSq = Double.MAX_VALUE;
        for (TrackedMob tm : candidates) {
            if (tm.ownerMatch == SlayerOwnerHelper.OwnerMatch.OWN) {
                double dSq = tm.mob.position().distanceToSqr(playerPos);
                if (dSq < directDistSq) {
                    directDistSq = dSq;
                    directOwn = tm;
                }
            }
        }
        if (directOwn != null) {
            return directOwn;
        }

        // 2. Voronoi association with own boss anchor (excluding demons owned by others or closer to other bosses)
        if (ownBossAnchor == null) {
            return null;
        }
        TrackedMob best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (TrackedMob tm : candidates) {
            if (tm.ownerMatch == SlayerOwnerHelper.OwnerMatch.OTHER) continue;
            Vec3 pos = tm.mob.position();
            double distToOwnSq = pos.distanceToSqr(ownBossAnchor);
            if (distToOwnSq > DEMON_BOSS_RADIUS_SQ) continue;

            boolean closerToOther = false;
            for (Vec3 otherPos : otherBossPositions) {
                if (pos.distanceToSqr(otherPos) < distToOwnSq) {
                    closerToOther = true;
                    break;
                }
            }
            if (closerToOther) continue;

            if (distToOwnSq < bestDistSq) {
                bestDistSq = distToOwnSq;
                best = tm;
            }
        }
        return best;
    }

    private static TrackedMob pickNearestWithin(List<TrackedMob> list, Vec3 playerPos, double maxPlayerDistSq,
                                                Vec3 anchor, double anchorRadiusSq) {
        if (list.isEmpty()) return null;
        TrackedMob best = null;
        double bestDistSq = Double.MAX_VALUE;
        if (anchor != null) {
            for (TrackedMob tm : list) {
                double dSq = tm.mob.position().distanceToSqr(playerPos);
                if (dSq > maxPlayerDistSq) continue;
                if (tm.mob.position().distanceToSqr(anchor) > anchorRadiusSq) continue;
                if (dSq < bestDistSq) {
                    bestDistSq = dSq;
                    best = tm;
                }
            }
            if (best != null) {
                return best;
            }
        }
        for (TrackedMob tm : list) {
            double dSq = tm.mob.position().distanceToSqr(playerPos);
            if (dSq <= maxPlayerDistSq && dSq < bestDistSq) {
                bestDistSq = dSq;
                best = tm;
            }
        }
        return best;
    }

    private static int[] matchStandsToMobs(List<? extends Entity> mobs, List<StandInfo> stands,
                                           double maxHoriz, double minDy, double maxDy) {
        int[] result = new int[mobs.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = -1;
        }
        if (mobs.isEmpty() || stands.isEmpty()) {
            return result;
        }

        List<PairCandidate> pairs = new ArrayList<>();
        for (int mi = 0; mi < mobs.size(); mi++) {
            Entity mob = mobs.get(mi);
            double mx = mob.getX();
            double my = mob.getY();
            double mz = mob.getZ();
            int mid = mob.getId();
            for (int si = 0; si < stands.size(); si++) {
                ArmorStand st = stands.get(si).stand;
                double dx = st.getX() - mx;
                double dz = st.getZ() - mz;
                double horiz = Math.hypot(dx, dz);
                if (horiz > maxHoriz) continue;
                double dy = st.getY() - my;
                if (dy < minDy || dy > maxDy) continue;

                int idDiff = st.getId() - mid;
                double idPenalty = (idDiff >= 1 && idDiff <= 8)
                        ? (idDiff * 0.25)
                        : (25.0 + Math.min(50.0, Math.abs(idDiff) * 0.1));
                double score = horiz * 10.0 + Math.abs(dy - 2.0) * 1.5 + idPenalty;
                pairs.add(new PairCandidate(mi, si, score));
            }
        }

        if (pairs.isEmpty()) {
            return result;
        }
        pairs.sort(Comparator.comparingDouble(PairCandidate::score));
        Set<Integer> usedStands = new HashSet<>();
        for (PairCandidate p : pairs) {
            if (result[p.mobIdx] != -1 || usedStands.contains(p.standIdx)) continue;
            result[p.mobIdx] = p.standIdx;
            usedStands.add(p.standIdx);
        }
        return result;
    }

    private static boolean isBossNameText(String clean) {
        return clean.toLowerCase(Locale.ROOT).contains("inferno demonlord");
    }

    private static boolean isQuaziiNameText(String clean) {
        return clean.contains(QUAZII_FANCY) || clean.toLowerCase(Locale.ROOT).contains("quazii");
    }

    private static boolean isTyphoeusNameText(String clean) {
        return clean.contains(TYPHOEUS_FANCY) || clean.toLowerCase(Locale.ROOT).contains("typhoeus");
    }

    private static boolean isTimerStandText(String clean) {
        return !clean.startsWith("[Lv")
                && !SlayerOwnerHelper.isOwnerStandText(clean)
                && (parseAttunement(clean) != null || TIMER_TIME_PATTERN.matcher(clean).find());
    }

    private static List<ArmorStand> collectUnusedStands(List<StandInfo> list, Set<Integer> usedIds) {
        List<ArmorStand> out = new ArrayList<>(list.size());
        for (StandInfo info : list) {
            if (!usedIds.contains(info.stand.getId())) {
                out.add(info.stand);
            }
        }
        return out;
    }

    private static void bindDirectLinkedStands(ClientLevel level, TrackedMob tm, Set<String> selfNames,
                                               Set<Integer> usedTimerIds, Set<Integer> usedOwnerIds) {
        Entity anchor = tm.nameStand != null ? tm.nameStand : tm.mob;
        int maxOff = tm.nameStand != null ? 3 : 4;
        if (tm.timerStand == null) {
            ArmorStand ts = SlayerOwnerHelper.findLinkedStandByIdOffset(level, anchor, maxOff,
                    BlazeSlayerFeature::isTimerStandText);
            if (ts != null) {
                tm.timerStand = ts;
                usedTimerIds.add(ts.getId());
            }
        }
        if (tm.ownerStand == null) {
            ArmorStand os = SlayerOwnerHelper.findLinkedStandByIdOffset(level, anchor, maxOff,
                    SlayerOwnerHelper::isOwnerStandText);
            if (os != null) {
                tm.ownerStand = os;
                usedOwnerIds.add(os.getId());
                String clean = stripFormatting(os.getCustomName().getString()).trim();
                tm.ownerMatch = SlayerOwnerHelper.classifyOwnerStand(clean, selfNames);
            }
        }
    }

    private static ArmorStand findImmediateTimerStand(ClientLevel level, TrackedMob tm) {
        if (level == null || tm == null || tm.mob == null || tm.mob.isRemoved()) return null;
        if (tm.nameStand != null && !tm.nameStand.isRemoved()) {
            ArmorStand direct = SlayerOwnerHelper.findLinkedStandByIdOffset(level, tm.nameStand, 3,
                    BlazeSlayerFeature::isTimerStandText);
            if (direct != null) {
                return direct;
            }
        }
        Entity mob = tm.mob;
        AABB search = mob.getBoundingBox().inflate(1.6, 3.2, 1.6);
        List<ArmorStand> nearby = level.getEntitiesOfClass(ArmorStand.class, search);
        ArmorStand best = null;
        double bestScore = Double.MAX_VALUE;
        for (ArmorStand st : nearby) {
            if (st == null || st.isRemoved() || !st.hasCustomName()) continue;
            Component comp = st.getCustomName();
            if (comp == null) continue;
            String clean = stripFormatting(comp.getString()).trim();
            if (clean.isEmpty()) continue;
            String lower = clean.toLowerCase(Locale.ROOT);
            if (clean.startsWith("[Lv") || SlayerOwnerHelper.isOwnerStandText(clean)) continue;
            if (parseAttunement(clean) == null && !TIMER_TIME_PATTERN.matcher(clean).find()) continue;

            double horiz = Math.hypot(st.getX() - mob.getX(), st.getZ() - mob.getZ());
            if (horiz > 1.6) continue;
            double dy = st.getY() - mob.getY();
            if (dy < -0.5 || dy > 4.8) continue;
            int idDiff = st.getId() - mob.getId();
            double idPenalty = (idDiff >= 1 && idDiff <= 8)
                    ? (idDiff * 0.25)
                    : (25.0 + Math.min(50.0, Math.abs(idDiff) * 0.1));
            double score = horiz * 10.0 + Math.abs(dy - 2.0) * 1.5 + idPenalty;
            if (score < bestScore) {
                bestScore = score;
                best = st;
            }
        }
        return best;
    }

    private void renderBoxes() {
        if (!WhitelistManager.isAuthorized() || !ModConfig.getInstance().blazeSlayerBoxEnabled) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null) return;

        float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        renderSingleBox(mc.level, activeBoss, pt);
        renderSingleBox(mc.level, activeQuazii, pt);
        renderSingleBox(mc.level, activeTyphoeus, pt);
    }

    private static void renderSingleBox(ClientLevel level, TrackedMob tm, float partialTick) {
        if (tm == null || tm.mob == null || tm.mob.isRemoved() || !tm.mob.isAlive() || tm.mob.isInvisible()) {
            return;
        }

        // Rebind immediately on the render frame if the timer stand was just recreated
        ArmorStand timer = tm.timerStand;
        if (timer == null || timer.isRemoved() || !timer.hasCustomName()) {
            timer = findImmediateTimerStand(level, tm);
            tm.timerStand = timer;
        }

        // Live per-frame attunement lookup for zero-delay color switching
        Attunement att = null;
        if (timer != null && !timer.isRemoved() && timer.hasCustomName()) {
            att = parseAttunementFromComponent(timer.getCustomName());
        }
        if (att == null && tm.nameStand != null && !tm.nameStand.isRemoved() && tm.nameStand.hasCustomName()) {
            att = parseAttunementFromComponent(tm.nameStand.getCustomName());
        }

        // Hide box completely when IMMUNE or attunement cannot be determined
        if (att == null || att == Attunement.IMMUNE) {
            return;
        }

        Vec3 interp = tm.mob.getPosition(partialTick);
        AABB rawBb = tm.mob.getBoundingBox();
        double dx = interp.x - tm.mob.getX();
        double dy = interp.y - tm.mob.getY();
        double dz = interp.z - tm.mob.getZ();
        AABB box = rawBb.move(dx, dy, dz).inflate(0.06);

        // Depth-tested outline + translucent fill (no setAlwaysOnTop)
        Gizmos.cuboid(box, GizmoStyle.strokeAndFill(att.strokeArgb, BOX_LINE_WIDTH, att.fillArgb));
    }

    private void renderHud(GuiGraphicsExtractor graphics) {
        Minecraft mc = Minecraft.getInstance();
        ModConfig cfg = ModConfig.getInstance();
        if (!WhitelistManager.isAuthorized() || !cfg.blazeSlayerHudEnabled) return;
        if (mc == null || mc.player == null || mc.level == null || mc.options.hideGui || mc.screen != null) return;

        renderHudAt(graphics, mc, cfg.blazeSlayerHudX, cfg.blazeSlayerHudY, cfg.blazeSlayerHudScale, false);
    }

    private HudLines resolveHudLines(boolean previewMode) {
        Component line1 = null;
        Component line2 = null;

        TrackedMob boss = activeBoss;
        if (boss != null) {
            if (isLiveNamedStand(boss.timerStand)) {
                line1 = boss.timerStand.getCustomName();
            }
            if (isLiveNamedStand(boss.nameStand)) {
                line2 = boss.nameStand.getCustomName();
            }
        }

        // During split phase when boss stands are gone, fall back to the active demon
        if (line1 == null && line2 == null) {
            TrackedMob chosen = pickActiveDemonForHud(activeQuazii, activeTyphoeus);
            if (chosen != null) {
                if (isLiveNamedStand(chosen.timerStand)) {
                    line1 = chosen.timerStand.getCustomName();
                }
                if (isLiveNamedStand(chosen.nameStand)) {
                    line2 = chosen.nameStand.getCustomName();
                }
            }
        }

        if (line1 == null && line2 == null) {
            if (previewMode) {
                return new HudLines(PREVIEW_LINE_1, PREVIEW_LINE_2);
            }
            return null;
        }
        return new HudLines(line1, line2);
    }

    private static TrackedMob pickActiveDemonForHud(TrackedMob quazii, TrackedMob typhoeus) {
        boolean qLive = quazii != null && quazii.mob != null && !quazii.mob.isRemoved()
                && (isLiveNamedStand(quazii.timerStand) || isLiveNamedStand(quazii.nameStand));
        boolean tLive = typhoeus != null && typhoeus.mob != null && !typhoeus.mob.isRemoved()
                && (isLiveNamedStand(typhoeus.timerStand) || isLiveNamedStand(typhoeus.nameStand));
        if (qLive && !tLive) return quazii;
        if (tLive && !qLive) return typhoeus;
        if (!qLive && !tLive) return null;

        Attunement qAtt = isLiveNamedStand(quazii.timerStand)
                ? parseAttunementFromComponent(quazii.timerStand.getCustomName()) : null;
        Attunement tAtt = isLiveNamedStand(typhoeus.timerStand)
                ? parseAttunementFromComponent(typhoeus.timerStand.getCustomName()) : null;
        if (qAtt != null && qAtt != Attunement.IMMUNE && (tAtt == null || tAtt == Attunement.IMMUNE)) {
            return quazii;
        }
        if (tAtt != null && tAtt != Attunement.IMMUNE && (qAtt == null || qAtt == Attunement.IMMUNE)) {
            return typhoeus;
        }
        return typhoeus;
    }

    private static boolean isLiveNamedStand(ArmorStand stand) {
        return stand != null && !stand.isRemoved() && stand.hasCustomName() && stand.getCustomName() != null;
    }

    public int[] getHudBounds(Minecraft mc, float scale, boolean previewMode) {
        HudLines lines = resolveHudLines(previewMode);
        if (lines == null || mc == null || mc.font == null) {
            return new int[]{Math.round(120 * scale), Math.round(20 * scale)};
        }
        int w1 = lines.line1() != null ? mc.font.width(lines.line1()) : 0;
        int w2 = lines.line2() != null ? mc.font.width(lines.line2()) : 0;
        int baseW = Math.max(80, Math.max(w1, w2));
        return new int[]{Math.round(baseW * scale), Math.round(20 * scale)};
    }

    public void renderHudAt(GuiGraphicsExtractor graphics, Minecraft mc, int x, int y, float scale, boolean previewMode) {
        HudLines lines = resolveHudLines(previewMode);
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

        graphics.pose().popMatrix();
    }

    private static Attunement parseAttunementFromComponent(Component comp) {
        if (comp == null) return null;
        String clean = stripFormatting(comp.getString());
        return parseAttunement(clean);
    }

    private static Attunement parseAttunement(String clean) {
        if (clean == null || clean.isEmpty()) return null;
        String upper = clean.toUpperCase(Locale.ROOT);
        if (upper.contains("IMMUNE")) return Attunement.IMMUNE;
        if (upper.contains("ASHEN")) return Attunement.ASHEN;
        if (upper.contains("CRYSTAL")) return Attunement.CRYSTAL;
        if (upper.contains("AURIC")) return Attunement.AURIC;
        if (upper.contains("SPIRIT")) return Attunement.SPIRIT;
        return null;
    }

    private static String stripFormatting(String s) {
        if (s == null || s.isEmpty()) return "";
        return FORMATTING_CODE.matcher(s).replaceAll("");
    }
}
