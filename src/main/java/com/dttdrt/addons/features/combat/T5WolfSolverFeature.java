package com.dttdrt.addons.features.combat;

import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ModConfig;
import com.dttdrt.addons.core.feature.Feature;
import com.dttdrt.addons.features.custom.CustomNameFeature;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure client-side Tier 5 Wolf Slayer (Packmaster Soul) solver.
 * Highlights the possessed Alpha Chief Wolf with entity outline glowing and a crosshair tracer
 * strictly during the Possess phase. Reads client entity state only; sends zero packets.
 */
public class T5WolfSolverFeature implements Feature {

    private static final float TRACER_WIDTH = 2.5f;
    private static final double SCAN_RADIUS = 36.0;
    private static final double SCAN_RADIUS_SQ = SCAN_RADIUS * SCAN_RADIUS;
    private static final double CHIEF_BOSS_RADIUS_SQ = 28.0 * 28.0;
    private static final long PASSENGER_CACHE_TTL_MS = 2500L;
    private static final long BOSS_MEMORY_TTL_MS = 30_000L;

    private enum ChiefType {
        EXPLOSIVE,
        WARRIOR,
        RANGER,
        HOWLING
    }

    private record TagEntry(Entity entity, String rawText, String lowerText, ChiefType chiefType) {
    }

    private record PassengerCacheEntry(int[] passengerIds, long timestampMs) {
    }

    private record SolveResult(int targetEntityId, ChiefType chiefType) {
        static final SolveResult NONE = new SolveResult(-1, null);
    }

    private static final class ChiefMotionState {
        Vec3 prevPos;
        double lastHorizDelta;
        double horizSpeedEma;
        int ticksAlive;
        boolean jumpAwayFlag;
    }

    private static volatile int highlightedEntityId = -1;
    private static volatile boolean solverActiveFlag = false;

    private static final Map<Integer, PassengerCacheEntry> PASSENGER_CACHE = new HashMap<>();
    private static final Map<Integer, Long> OTHER_BOSS_ENTITY_IDS = new HashMap<>();

    private static ClientLevel lastLevel = null;
    private static int trackedBossEntityId = -1;
    private static boolean trackedBossConfirmedMine = false;
    private static Vec3 lastKnownBossPos = null;
    private static long lastBossSeenMs = 0L;
    private static long possessHintUntilMs = 0L;
    private static long vulnerableHintUntilMs = 0L;

    private static final Map<Integer, ChiefMotionState> CHIEF_MOTION = new HashMap<>();
    private static int fallbackLockedChiefId = -1;
    private static ChiefType fallbackLockedChiefType = null;

    @Override
    public String getId() {
        return "t5_wolf_solver";
    }

    @Override
    public String getName() {
        return "T5 Wolf Solver";
    }

    @Override
    public String getCategory() {
        return "Combat";
    }

    @Override
    public boolean isEnabled() {
        return ModConfig.getInstance().t5WolfSolverEnabled;
    }

    @Override
    public void setEnabled(boolean enabled) {
        ModConfig.getInstance().t5WolfSolverEnabled = enabled;
        ModConfig.save();
        if (!enabled) {
            highlightedEntityId = -1;
            solverActiveFlag = false;
        }
    }

    @Override
    public void init() {
        LevelRenderEvents.BEFORE_GIZMOS.register(context -> renderCrosshairTracer());
    }

    public static boolean shouldHighlightEntity(Entity entity) {
        if (!solverActiveFlag || highlightedEntityId == -1 || entity == null) {
            return false;
        }
        if (!ModConfig.getInstance().t5WolfShowHighlight) {
            return false;
        }
        return entity.getId() == highlightedEntityId && entity.isAlive() && !entity.isRemoved();
    }

    public static int getHighlightRgb(Entity entity) {
        if (!shouldHighlightEntity(entity)) {
            return -1;
        }
        return ModConfig.getInstance().t5WolfHighlightColor & 0x00FFFFFF;
    }

    public static void onSetPassengersPacket(ClientboundSetPassengersPacket packet) {
        if (packet == null || !WhitelistManager.isAuthorized()) {
            return;
        }
        if (!ModConfig.getInstance().t5WolfSolverEnabled) {
            return;
        }

        int vehicleId = packet.getVehicle();
        int[] passengerIds = packet.getPassengers();
        long now = System.currentTimeMillis();

        if (passengerIds == null || passengerIds.length == 0) {
            PASSENGER_CACHE.remove(vehicleId);
        } else {
            PASSENGER_CACHE.put(vehicleId, new PassengerCacheEntry(passengerIds.clone(), now));
        }
    }

    public static void onChatMessage(String rawMsg, boolean overlay) {
        if (rawMsg == null || !WhitelistManager.isAuthorized() || !ModConfig.getInstance().t5WolfSolverEnabled) {
            return;
        }
        String stripped = ChatFormatting.stripFormatting(rawMsg);
        if (stripped == null) {
            return;
        }
        String lower = stripped.trim().toLowerCase(Locale.ROOT);
        if (lower.isEmpty() || !containsSlayerKeyword(lower)) {
            return;
        }

        long now = System.currentTimeMillis();
        if (lower.contains("possess spirit")) {
            possessHintUntilMs = now + 25_000L;
            vulnerableHintUntilMs = 0L;
        } else if (lower.contains("vulnerable")) {
            vulnerableHintUntilMs = now + 4_000L;
            possessHintUntilMs = 0L;
            clearFallbackLock();
        } else if (lower.contains("slayer quest complete")
                || lower.contains("boss slain")
                || lower.contains("slayer quest failed")) {
            possessHintUntilMs = 0L;
            vulnerableHintUntilMs = 0L;
            clearFallbackLock();
            trackedBossEntityId = -1;
            trackedBossConfirmedMine = false;
            lastKnownBossPos = null;
            lastBossSeenMs = 0L;
        }
    }

    private static boolean containsSlayerKeyword(String lower) {
        return lower.contains("packmaster")
                || lower.contains("possess")
                || lower.contains("vulnerable")
                || lower.contains("slayer quest");
    }

    @Override
    public void clientTick(Minecraft mc) {
        if (mc == null || mc.level == null || mc.player == null) {
            resetAllState();
            lastLevel = null;
            return;
        }

        if (mc.level != lastLevel) {
            resetAllState();
            lastLevel = mc.level;
        }

        if (!WhitelistManager.isAuthorized()) {
            highlightedEntityId = -1;
            solverActiveFlag = false;
            return;
        }

        ModConfig cfg = ModConfig.getInstance();
        solverActiveFlag = cfg.t5WolfSolverEnabled;
        if (!solverActiveFlag) {
            highlightedEntityId = -1;
            return;
        }

        long now = System.currentTimeMillis();
        prunePassengerCache(now);
        pruneOtherBossIds(now);

        Vec3 playerPos = new Vec3(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        List<Wolf> wolves = new ArrayList<>();
        Map<Integer, Wolf> wolfById = new HashMap<>();
        List<TagEntry> bossTags = new ArrayList<>();
        List<TagEntry> chiefTags = new ArrayList<>();
        List<TagEntry> ownerTags = new ArrayList<>();
        List<TagEntry> vulnerableTags = new ArrayList<>();

        for (Entity entity : mc.level.entitiesForRendering()) {
            if (entity == null || entity == mc.player || entity.isRemoved()) {
                continue;
            }
            if (entity.distanceToSqr(playerPos) > SCAN_RADIUS_SQ) {
                continue;
            }

            if (entity instanceof Wolf wolf) {
                if (wolf.isAlive() && wolf.getHealth() > 0.0f) {
                    wolves.add(wolf);
                    wolfById.put(wolf.getId(), wolf);
                }
                continue;
            }

            if (entity instanceof ArmorStand || entity instanceof Display.TextDisplay) {
                String rawText = extractDisplayText(entity);
                if (rawText == null || rawText.isEmpty()) {
                    continue;
                }
                String lowerText = rawText.toLowerCase(Locale.ROOT);
                ChiefType ct = classifyChiefTag(lowerText);
                TagEntry tag = new TagEntry(entity, rawText, lowerText, ct);

                if (lowerText.contains("packmaster soul")) {
                    bossTags.add(tag);
                }
                if (ct != null) {
                    chiefTags.add(tag);
                }
                if (isOwnerTagText(lowerText)) {
                    ownerTags.add(tag);
                }
                if (lowerText.contains("possess spirit")) {
                    possessHintUntilMs = now + 25_000L;
                    vulnerableHintUntilMs = 0L;
                }
                if (lowerText.contains("vulnerable")) {
                    vulnerableHintUntilMs = now + 4_000L;
                    vulnerableTags.add(tag);
                }
            }
        }

        // Map Chief tags to Chief Wolves first so we never confuse a Chief Wolf for a Boss Wolf
        Set<Integer> allChiefWolfIds = new HashSet<>();
        for (TagEntry tag : chiefTags) {
            Wolf cw = resolveWolfForTag(tag.entity, wolves, null, true);
            if (cw != null) {
                allChiefWolfIds.add(cw.getId());
            }
        }

        Set<Integer> allBossWolfIds = new HashSet<>();
        for (TagEntry bossTag : bossTags) {
            Wolf bw = resolveWolfForTag(bossTag.entity, wolves, allChiefWolfIds, false);
            if (bw != null) {
                allBossWolfIds.add(bw.getId());
            }
        }

        // 1. Parse Spawned by: / 's slayer boss tags to separate own boss vs other players' bosses
        Set<String> candidateNames = buildCandidatePlayerNames(mc);
        Wolf ownBossWolf = null;
        List<TagEntry> ownOwnerTags = new ArrayList<>();
        List<Vec3> otherOwnerTagPositions = new ArrayList<>();

        for (TagEntry ownerTag : ownerTags) {
            String ownerName = extractOwnerName(ownerTag.lowerText);
            if (ownerName == null || ownerName.isEmpty()) {
                continue;
            }
            Wolf resolvedBoss = resolveWolfForOwnerTag(ownerTag, bossTags, wolves, allChiefWolfIds);
            if (isMyOwnerName(ownerName, candidateNames)) {
                ownOwnerTags.add(ownerTag);
                if (resolvedBoss != null) {
                    ownBossWolf = resolvedBoss;
                    OTHER_BOSS_ENTITY_IDS.remove(resolvedBoss.getId());
                }
            } else {
                otherOwnerTagPositions.add(new Vec3(ownerTag.entity.getX(), ownerTag.entity.getY(), ownerTag.entity.getZ()));
                if (resolvedBoss != null) {
                    OTHER_BOSS_ENTITY_IDS.put(resolvedBoss.getId(), now);
                    if (trackedBossEntityId == resolvedBoss.getId()) {
                        trackedBossEntityId = -1;
                        trackedBossConfirmedMine = false;
                        lastKnownBossPos = null;
                        lastBossSeenMs = 0L;
                    }
                }
            }
        }

        // 2. Select target boss according to Normal vs Force Nearest mode
        boolean forceNearest = cfg.t5WolfForceNearestBoss;
        OwnerBossSelection bossSelection = selectTargetBoss(
                mc, forceNearest, ownBossWolf, ownOwnerTags, otherOwnerTagPositions,
                bossTags, wolves, wolfById, allChiefWolfIds, now);
        Wolf trackedBoss = bossSelection.bossWolf;

        if (trackedBoss != null) {
            trackedBossEntityId = trackedBoss.getId();
            trackedBossConfirmedMine = bossSelection.confirmedMine;
            lastKnownBossPos = new Vec3(trackedBoss.getX(), trackedBoss.getY(), trackedBoss.getZ());
            lastBossSeenMs = now;
        } else if (bossSelection.bossTagPos != null) {
            trackedBossConfirmedMine = bossSelection.confirmedMine;
            lastKnownBossPos = bossSelection.bossTagPos;
            lastBossSeenMs = now;
        } else if (lastBossSeenMs > 0L && now - lastBossSeenMs > BOSS_MEMORY_TTL_MS) {
            trackedBossEntityId = -1;
            trackedBossConfirmedMine = false;
            lastKnownBossPos = null;
            lastBossSeenMs = 0L;
        }

        // 3. Collect candidate Chiefs around anchor
        Map<Integer, ChiefType> chiefTypeByWolfId = new LinkedHashMap<>();
        List<Wolf> candidateChiefs = collectCandidateChiefs(
                wolves, chiefTags, trackedBoss, chiefTypeByWolfId, playerPos, forceNearest, now);

        updateChiefMotion(candidateChiefs, playerPos);

        // 4. Solve ONLY during Possess phase
        SolveResult result = SolveResult.NONE;
        if (!candidateChiefs.isEmpty()) {
            boolean bossClearlyVulnerable = isBossClearlyVulnerable(trackedBoss, candidateChiefs, wolfById, vulnerableTags, now);
            if (!bossClearlyVulnerable) {
                if (forceNearest) {
                    result = solveForceNearest(
                            playerPos, candidateChiefs, chiefTypeByWolfId, bossTags, allBossWolfIds, wolves, wolfById, now);
                } else {
                    result = solveNormalOwned(
                            playerPos, trackedBoss, candidateChiefs, chiefTypeByWolfId,
                            bossTags, ownOwnerTags, otherOwnerTagPositions, wolves, wolfById, now);
                }
            } else {
                clearFallbackLock();
            }
        } else {
            clearFallbackLock();
        }

        // Safety invariant: NEVER highlight any Packmaster Soul boss entity itself
        if (result.targetEntityId != -1
                && (result.targetEntityId == trackedBossEntityId || allBossWolfIds.contains(result.targetEntityId))) {
            result = SolveResult.NONE;
        }

        highlightedEntityId = result.targetEntityId;
    }

    private record OwnerBossSelection(Wolf bossWolf, Vec3 bossTagPos, boolean confirmedMine) {
    }

    private static OwnerBossSelection selectTargetBoss(
            Minecraft mc,
            boolean forceNearest,
            Wolf ownBossWolf,
            List<TagEntry> ownOwnerTags,
            List<Vec3> otherOwnerTagPositions,
            List<TagEntry> bossTags,
            List<Wolf> wolves,
            Map<Integer, Wolf> wolfById,
            Set<Integer> chiefWolfIds,
            long now) {

        if (forceNearest) {
            Wolf nearestWolf = null;
            Vec3 nearestTagPos = null;
            double bestDistSq = Double.MAX_VALUE;
            for (TagEntry bossTag : bossTags) {
                double dSq = bossTag.entity.distanceToSqr(mc.player);
                if (dSq < bestDistSq) {
                    bestDistSq = dSq;
                    nearestWolf = resolveWolfForTag(bossTag.entity, wolves, chiefWolfIds, false);
                    nearestTagPos = new Vec3(bossTag.entity.getX(), bossTag.entity.getY(), bossTag.entity.getZ());
                }
            }
            if (nearestWolf != null || nearestTagPos != null) {
                return new OwnerBossSelection(nearestWolf, nearestTagPos, false);
            }
            if (trackedBossEntityId != -1) {
                Wolf existing = wolfById.get(trackedBossEntityId);
                if (existing != null) {
                    return new OwnerBossSelection(existing, null, false);
                }
            }
            return new OwnerBossSelection(null, null, false);
        }

        // Normal Mode:
        // 1. Confirmed owner match this tick
        if (ownBossWolf != null) {
            return new OwnerBossSelection(ownBossWolf,
                    new Vec3(ownBossWolf.getX(), ownBossWolf.getY(), ownBossWolf.getZ()), true);
        }
        if (!ownOwnerTags.isEmpty()) {
            TagEntry ownTag = ownOwnerTags.get(0);
            Wolf trackedExisting = (trackedBossEntityId != -1 && !OTHER_BOSS_ENTITY_IDS.containsKey(trackedBossEntityId))
                    ? wolfById.get(trackedBossEntityId) : null;
            return new OwnerBossSelection(trackedExisting,
                    new Vec3(ownTag.entity.getX(), ownTag.entity.getY(), ownTag.entity.getZ()), true);
        }

        // 2. Keep previously tracked non-excluded boss alive
        if (trackedBossEntityId != -1 && !OTHER_BOSS_ENTITY_IDS.containsKey(trackedBossEntityId)) {
            Wolf existing = wolfById.get(trackedBossEntityId);
            if (existing != null) {
                return new OwnerBossSelection(existing,
                        new Vec3(existing.getX(), existing.getY(), existing.getZ()), trackedBossConfirmedMine);
            }
            if (now - lastBossSeenMs <= BOSS_MEMORY_TTL_MS && lastKnownBossPos != null) {
                return new OwnerBossSelection(null, lastKnownBossPos, trackedBossConfirmedMine);
            }
        }

        // 3. Fallback: pick nearest Packmaster Soul that does NOT belong to another player
        TagEntry bestUnclaimedTag = null;
        Wolf bestUnclaimedWolf = null;
        double bestDistSq = Double.MAX_VALUE;
        for (TagEntry bossTag : bossTags) {
            if (isNearAnyPos(bossTag.entity, otherOwnerTagPositions, 4.0)) {
                continue;
            }
            Wolf bw = resolveWolfForTag(bossTag.entity, wolves, chiefWolfIds, false);
            if (bw != null && OTHER_BOSS_ENTITY_IDS.containsKey(bw.getId())) {
                continue;
            }
            double dSq = bossTag.entity.distanceToSqr(mc.player);
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                bestUnclaimedTag = bossTag;
                bestUnclaimedWolf = bw;
            }
        }

        if (bestUnclaimedTag != null) {
            return new OwnerBossSelection(
                    bestUnclaimedWolf,
                    new Vec3(bestUnclaimedTag.entity.getX(), bestUnclaimedTag.entity.getY(), bestUnclaimedTag.entity.getZ()),
                    false
            );
        }

        return new OwnerBossSelection(null, null, false);
    }

    private static List<Wolf> collectCandidateChiefs(
            List<Wolf> wolves,
            List<TagEntry> chiefTags,
            Wolf trackedBoss,
            Map<Integer, ChiefType> chiefTypeByWolfId,
            Vec3 playerPos,
            boolean forceNearest,
            long now) {

        Vec3 anchor = (!forceNearest && lastKnownBossPos != null && now - lastBossSeenMs <= BOSS_MEMORY_TTL_MS)
                ? lastKnownBossPos
                : playerPos;

        List<Wolf> result = new ArrayList<>();
        Set<Integer> addedIds = new HashSet<>();

        for (TagEntry tag : chiefTags) {
            Wolf chief = resolveWolfForTag(tag.entity, wolves, null, true);
            if (chief == null) {
                continue;
            }
            if (trackedBoss != null && chief.getId() == trackedBoss.getId()) {
                continue;
            }
            if (!forceNearest && chief.distanceToSqr(anchor) > CHIEF_BOSS_RADIUS_SQ) {
                continue;
            }
            chiefTypeByWolfId.putIfAbsent(chief.getId(), tag.chiefType);
            if (addedIds.add(chief.getId())) {
                result.add(chief);
            }
        }
        return result;
    }

    private static boolean isBossClearlyVulnerable(
            Wolf trackedBoss,
            List<Wolf> candidateChiefs,
            Map<Integer, Wolf> wolfById,
            List<TagEntry> vulnerableTags,
            long now) {

        if (trackedBoss == null || !trackedBoss.isAlive() || trackedBoss.isInvisible() || trackedBoss.getVehicle() != null) {
            return false;
        }
        for (Wolf chief : candidateChiefs) {
            if (findMountedWolfOnChief(chief, wolfById, now) != null) {
                return false;
            }
        }
        if (!vulnerableTags.isEmpty()) {
            for (TagEntry vt : vulnerableTags) {
                if (vt.entity.distanceToSqr(trackedBoss) <= 16.0) {
                    return true;
                }
            }
        }
        return now < vulnerableHintUntilMs && now >= possessHintUntilMs;
    }

    private static SolveResult solveNormalOwned(
            Vec3 playerPos,
            Wolf trackedBoss,
            List<Wolf> candidateChiefs,
            Map<Integer, ChiefType> chiefTypeByWolfId,
            List<TagEntry> bossTags,
            List<TagEntry> ownOwnerTags,
            List<Vec3> otherOwnerTagPositions,
            List<Wolf> allWolves,
            Map<Integer, Wolf> wolfById,
            long now) {

        boolean hasOtherBosses = !OTHER_BOSS_ENTITY_IDS.isEmpty() || !otherOwnerTagPositions.isEmpty();
        if (trackedBossEntityId == -1 && hasOtherBosses && ownOwnerTags.isEmpty()) {
            // Only other players' bosses exist nearby
            return SolveResult.NONE;
        }

        Set<Integer> chiefIdSet = new HashSet<>();
        for (Wolf c : candidateChiefs) {
            chiefIdSet.add(c.getId());
        }

        // Tier 1A: Reverse check via tracked boss entity's vehicle / root vehicle
        if (trackedBoss != null && trackedBoss.isAlive() && !OTHER_BOSS_ENTITY_IDS.containsKey(trackedBoss.getId())) {
            Entity directVehicle = trackedBoss.getVehicle();
            if (directVehicle instanceof Wolf vw && vw.getId() != trackedBoss.getId() && chiefIdSet.contains(vw.getId())) {
                clearFallbackLock();
                return new SolveResult(vw.getId(), chiefTypeByWolfId.get(vw.getId()));
            }
            Entity rootVehicle = trackedBoss.getRootVehicle();
            if (rootVehicle instanceof Wolf rw && rw.getId() != trackedBoss.getId() && chiefIdSet.contains(rw.getId())) {
                clearFallbackLock();
                return new SolveResult(rw.getId(), chiefTypeByWolfId.get(rw.getId()));
            }
        }

        // Tier 1B + 1C: Forward passenger scan (indirect passengers + packet cache), strictly blocking other players' bosses
        Wolf bestChief = null;
        int bestPriority = -1;
        double bestDistSq = Double.MAX_VALUE;

        for (Wolf chief : candidateChiefs) {
            Wolf mounted = findMountedWolfOnChief(chief, wolfById, now);
            if (mounted == null) {
                continue;
            }
            if (OTHER_BOSS_ENTITY_IDS.containsKey(mounted.getId())) {
                continue;
            }
            if (trackedBossConfirmedMine && trackedBossEntityId != -1 && mounted.getId() != trackedBossEntityId) {
                continue;
            }
            int priority = (trackedBossEntityId != -1 && mounted.getId() == trackedBossEntityId)
                    ? 4
                    : (mounted.isInvisible() ? 3 : 1);
            double dSq = chief.distanceToSqr(playerPos);
            if (priority > bestPriority || (priority == bestPriority && dSq < bestDistSq)) {
                bestPriority = priority;
                bestDistSq = dSq;
                bestChief = chief;
            }
        }
        if (bestChief != null) {
            clearFallbackLock();
            return new SolveResult(bestChief.getId(), chiefTypeByWolfId.get(bestChief.getId()));
        }

        // Tier 1D: Own (or non-excluded) boss nametag riding/sitting over a Chief when boss is hidden
        boolean bossHiddenOrMounted = trackedBoss == null || trackedBoss.isInvisible() || trackedBoss.getVehicle() != null;
        if (bossHiddenOrMounted && !bossTags.isEmpty()) {
            List<TagEntry> allowedBossTags = new ArrayList<>();
            for (TagEntry bt : bossTags) {
                if (isNearAnyPos(bt.entity, otherOwnerTagPositions, 4.0)) {
                    continue;
                }
                if (!ownOwnerTags.isEmpty()) {
                    boolean nearOwn = false;
                    for (TagEntry ot : ownOwnerTags) {
                        double dx = bt.entity.getX() - ot.entity.getX();
                        double dz = bt.entity.getZ() - ot.entity.getZ();
                        if (dx * dx + dz * dz <= 4.0) {
                            nearOwn = true;
                            break;
                        }
                    }
                    if (!nearOwn) {
                        continue;
                    }
                }
                allowedBossTags.add(bt);
            }

            for (TagEntry bt : allowedBossTags) {
                Entity root = bt.entity.getRootVehicle();
                if (root instanceof Wolf rw && chiefIdSet.contains(rw.getId())) {
                    Wolf mounted = findMountedWolfOnChief(rw, wolfById, now);
                    if (mounted == null || !OTHER_BOSS_ENTITY_IDS.containsKey(mounted.getId())) {
                        clearFallbackLock();
                        return new SolveResult(rw.getId(), chiefTypeByWolfId.get(rw.getId()));
                    }
                }
            }

            for (TagEntry bt : allowedBossTags) {
                Wolf best = null;
                double bDistSq = Double.MAX_VALUE;
                double secondDistSq = Double.MAX_VALUE;
                for (Wolf chief : candidateChiefs) {
                    Wolf mounted = findMountedWolfOnChief(chief, wolfById, now);
                    if (mounted != null && OTHER_BOSS_ENTITY_IDS.containsKey(mounted.getId())) {
                        continue;
                    }
                    double dx = chief.getX() - bt.entity.getX();
                    double dz = chief.getZ() - bt.entity.getZ();
                    double horizSq = dx * dx + dz * dz;
                    double dy = bt.entity.getY() - chief.getY();
                    if (horizSq <= 0.64 && dy >= 0.05 && dy <= 3.5) {
                        if (horizSq < bDistSq) {
                            secondDistSq = bDistSq;
                            bDistSq = horizSq;
                            best = chief;
                        } else if (horizSq < secondDistSq) {
                            secondDistSq = horizSq;
                        }
                    }
                }
                if (best != null && (secondDistSq == Double.MAX_VALUE || secondDistSq - bDistSq >= 0.16)) {
                    clearFallbackLock();
                    return new SolveResult(best.getId(), chiefTypeByWolfId.get(best.getId()));
                }
            }
        }

        // Tier 2: Co-located invisible Wolf (strictly matching trackedBoss when confirmed, never matching otherBossIds)
        for (Wolf wolf : allWolves) {
            if (chiefIdSet.contains(wolf.getId()) || OTHER_BOSS_ENTITY_IDS.containsKey(wolf.getId())) {
                continue;
            }
            if (trackedBossConfirmedMine && trackedBossEntityId != -1 && wolf.getId() != trackedBossEntityId) {
                continue;
            }
            if (!wolf.isInvisible() && wolf.getId() != trackedBossEntityId) {
                continue;
            }
            Wolf matched = findUniqueChiefUnderPoint(wolf.getX(), wolf.getY(), wolf.getZ(), candidateChiefs, 0.49, 1.8);
            if (matched != null) {
                clearFallbackLock();
                return new SolveResult(matched.getId(), chiefTypeByWolfId.get(matched.getId()));
            }
        }

        // Tier 3: Behavioral fallback ONLY when no other players' bosses are active nearby
        if (!hasOtherBosses && (trackedBoss == null || trackedBoss.isInvisible())) {
            if (fallbackLockedChiefId != -1 && chiefIdSet.contains(fallbackLockedChiefId)) {
                return new SolveResult(fallbackLockedChiefId, fallbackLockedChiefType);
            }
            SolveResult behavioral = detectByBehavior(candidateChiefs, chiefTypeByWolfId);
            if (behavioral.targetEntityId != -1) {
                fallbackLockedChiefId = behavioral.targetEntityId;
                fallbackLockedChiefType = behavioral.chiefType;
                return behavioral;
            }
        }

        return SolveResult.NONE;
    }

    private static SolveResult solveForceNearest(
            Vec3 playerPos,
            List<Wolf> candidateChiefs,
            Map<Integer, ChiefType> chiefTypeByWolfId,
            List<TagEntry> bossTags,
            Set<Integer> allBossWolfIds,
            List<Wolf> allWolves,
            Map<Integer, Wolf> wolfById,
            long now) {

        Set<Integer> chiefIdSet = new HashSet<>();
        for (Wolf c : candidateChiefs) {
            chiefIdSet.add(c.getId());
        }

        // Collect all Chiefs currently ridden by any non-chief Wolf (via direct/indirect passengers, boss vehicle, or packet cache)
        Set<Integer> possessedChiefIds = new HashSet<>();
        for (Wolf chief : candidateChiefs) {
            if (findMountedWolfOnChief(chief, wolfById, now) != null) {
                possessedChiefIds.add(chief.getId());
            }
        }
        for (Wolf wolf : allWolves) {
            if (chiefIdSet.contains(wolf.getId())) {
                continue;
            }
            Entity v = wolf.getVehicle();
            if (v instanceof Wolf vw && chiefIdSet.contains(vw.getId())) {
                possessedChiefIds.add(vw.getId());
            }
            Entity rv = wolf.getRootVehicle();
            if (rv instanceof Wolf rw && chiefIdSet.contains(rw.getId())) {
                possessedChiefIds.add(rw.getId());
            }
        }

        if (!possessedChiefIds.isEmpty()) {
            Wolf nearest = null;
            double bestDistSq = Double.MAX_VALUE;
            for (Wolf chief : candidateChiefs) {
                if (!possessedChiefIds.contains(chief.getId())) {
                    continue;
                }
                double dSq = chief.distanceToSqr(playerPos);
                if (dSq < bestDistSq) {
                    bestDistSq = dSq;
                    nearest = chief;
                }
            }
            if (nearest != null) {
                clearFallbackLock();
                return new SolveResult(nearest.getId(), chiefTypeByWolfId.get(nearest.getId()));
            }
        }

        // Tier 1D: Nearest Chief with a Packmaster Soul tag over it while boss wolf is hidden
        Wolf nearestTagChief = null;
        double bestTagChiefDistSq = Double.MAX_VALUE;
        for (TagEntry bt : bossTags) {
            Entity root = bt.entity.getRootVehicle();
            Wolf candidate = (root instanceof Wolf rw && chiefIdSet.contains(rw.getId()))
                    ? rw
                    : findUniqueChiefUnderPoint(bt.entity.getX(), bt.entity.getY() - 2.0, bt.entity.getZ(), candidateChiefs, 0.64, 2.2);
            if (candidate != null) {
                double dSq = candidate.distanceToSqr(playerPos);
                if (dSq < bestTagChiefDistSq) {
                    bestTagChiefDistSq = dSq;
                    nearestTagChief = candidate;
                }
            }
        }
        if (nearestTagChief != null) {
            clearFallbackLock();
            return new SolveResult(nearestTagChief.getId(), chiefTypeByWolfId.get(nearestTagChief.getId()));
        }

        // Tier 2: Nearest Chief co-located with an invisible Wolf
        Wolf nearestInvChief = null;
        double bestInvDistSq = Double.MAX_VALUE;
        for (Wolf wolf : allWolves) {
            if (chiefIdSet.contains(wolf.getId()) || (!wolf.isInvisible() && !allBossWolfIds.contains(wolf.getId()))) {
                continue;
            }
            Wolf matched = findUniqueChiefUnderPoint(wolf.getX(), wolf.getY(), wolf.getZ(), candidateChiefs, 0.49, 1.8);
            if (matched != null) {
                double dSq = matched.distanceToSqr(playerPos);
                if (dSq < bestInvDistSq) {
                    bestInvDistSq = dSq;
                    nearestInvChief = matched;
                }
            }
        }
        if (nearestInvChief != null) {
            clearFallbackLock();
            return new SolveResult(nearestInvChief.getId(), chiefTypeByWolfId.get(nearestInvChief.getId()));
        }

        // Tier 3: Behavioral fallback on Chiefs near player
        if (fallbackLockedChiefId != -1 && chiefIdSet.contains(fallbackLockedChiefId)) {
            return new SolveResult(fallbackLockedChiefId, fallbackLockedChiefType);
        }
        SolveResult behavioral = detectByBehavior(candidateChiefs, chiefTypeByWolfId);
        if (behavioral.targetEntityId != -1) {
            fallbackLockedChiefId = behavioral.targetEntityId;
            fallbackLockedChiefType = behavioral.chiefType;
            return behavioral;
        }
        return SolveResult.NONE;
    }

    private static Wolf findUniqueChiefUnderPoint(
            double px,
            double py,
            double pz,
            List<Wolf> candidateChiefs,
            double maxHorizSq,
            double maxVertDist) {

        Wolf matched = null;
        double bestDistSq = Double.MAX_VALUE;
        double secondDistSq = Double.MAX_VALUE;
        for (Wolf chief : candidateChiefs) {
            double dx = chief.getX() - px;
            double dz = chief.getZ() - pz;
            double dy = chief.getY() - py;
            double horizSq = dx * dx + dz * dz;
            if (horizSq <= maxHorizSq && Math.abs(dy) <= maxVertDist) {
                if (horizSq < bestDistSq) {
                    secondDistSq = bestDistSq;
                    bestDistSq = horizSq;
                    matched = chief;
                } else if (horizSq < secondDistSq) {
                    secondDistSq = horizSq;
                }
            }
        }
        if (matched != null && (secondDistSq == Double.MAX_VALUE || secondDistSq - bestDistSq >= 0.25)) {
            return matched;
        }
        return null;
    }

    private static Wolf findMountedWolfOnChief(Wolf chief, Map<Integer, Wolf> wolfById, long now) {
        Wolf best = null;
        int bestScore = -1;
        for (Entity passenger : chief.getIndirectPassengers()) {
            if (passenger instanceof Wolf pw && pw.getId() != chief.getId()) {
                int score = (pw.getId() == trackedBossEntityId) ? 3 : (pw.isInvisible() ? 2 : 1);
                if (score > bestScore) {
                    bestScore = score;
                    best = pw;
                }
            }
        }
        if (best != null) {
            return best;
        }
        return findPacketCachedWolfOnChief(chief, wolfById, now);
    }

    private static Wolf findPacketCachedWolfOnChief(Wolf chief, Map<Integer, Wolf> wolfById, long now) {
        PassengerCacheEntry entry = PASSENGER_CACHE.get(chief.getId());
        if (entry == null || now - entry.timestampMs > PASSENGER_CACHE_TTL_MS || entry.passengerIds == null) {
            return null;
        }
        for (int pid : entry.passengerIds) {
            if (pid == chief.getId()) {
                continue;
            }
            Wolf pw = wolfById.get(pid);
            if (pw != null) {
                return pw;
            }
        }
        return null;
    }

    private static SolveResult detectByBehavior(List<Wolf> chiefs, Map<Integer, ChiefType> chiefTypeByWolfId) {
        if (chiefs.size() < 2) {
            return SolveResult.NONE;
        }

        int calmCount = 0;
        Wolf teleportCandidate = null;
        for (Wolf chief : chiefs) {
            ChiefMotionState st = CHIEF_MOTION.get(chief.getId());
            if (st == null || st.ticksAlive < 8) {
                continue;
            }
            if (st.lastHorizDelta > 2.6 && chiefTypeByWolfId.get(chief.getId()) == ChiefType.EXPLOSIVE) {
                teleportCandidate = chief;
            } else if (st.lastHorizDelta < 1.2) {
                calmCount++;
            }
        }
        if (teleportCandidate != null && calmCount >= Math.max(1, chiefs.size() - 2)) {
            return new SolveResult(teleportCandidate.getId(), ChiefType.EXPLOSIVE);
        }

        for (Wolf chief : chiefs) {
            ChiefType type = chiefTypeByWolfId.get(chief.getId());
            ChiefMotionState st = CHIEF_MOTION.get(chief.getId());
            if (st == null || st.ticksAlive < 12) {
                continue;
            }
            if (type == ChiefType.WARRIOR) {
                List<Double> otherSpeeds = new ArrayList<>();
                for (Wolf other : chiefs) {
                    if (other.getId() == chief.getId()) continue;
                    ChiefMotionState ost = CHIEF_MOTION.get(other.getId());
                    if (ost != null && ost.ticksAlive >= 10) {
                        otherSpeeds.add(ost.horizSpeedEma);
                    }
                }
                if (!otherSpeeds.isEmpty()) {
                    Collections.sort(otherSpeeds);
                    double median = otherSpeeds.get(otherSpeeds.size() / 2);
                    if (st.horizSpeedEma > 0.22 && st.horizSpeedEma > Math.max(0.18, median) * 1.40) {
                        return new SolveResult(chief.getId(), ChiefType.WARRIOR);
                    }
                }
            } else if (type == ChiefType.RANGER && st.jumpAwayFlag) {
                return new SolveResult(chief.getId(), ChiefType.RANGER);
            }
        }

        return SolveResult.NONE;
    }

    private static void updateChiefMotion(List<Wolf> chiefs, Vec3 playerPos) {
        Set<Integer> aliveIds = new HashSet<>();
        for (Wolf chief : chiefs) {
            int id = chief.getId();
            aliveIds.add(id);
            Vec3 cur = new Vec3(chief.getX(), chief.getY(), chief.getZ());
            ChiefMotionState st = CHIEF_MOTION.computeIfAbsent(id, k -> new ChiefMotionState());
            if (st.prevPos != null) {
                double dx = cur.x - st.prevPos.x;
                double dz = cur.z - st.prevPos.z;
                double dy = cur.y - st.prevPos.y;
                double horiz = Math.sqrt(dx * dx + dz * dz);
                st.lastHorizDelta = horiz;
                st.horizSpeedEma = st.ticksAlive == 0 ? horiz : (st.horizSpeedEma * 0.7 + horiz * 0.3);

                double prevDistPlayerSq = st.prevPos.distanceToSqr(playerPos);
                double curDistPlayerSq = cur.distanceToSqr(playerPos);
                st.jumpAwayFlag = dy > 0.30 && curDistPlayerSq > prevDistPlayerSq + 0.15;
            }
            st.prevPos = cur;
            st.ticksAlive++;
        }

        Iterator<Map.Entry<Integer, ChiefMotionState>> it = CHIEF_MOTION.entrySet().iterator();
        while (it.hasNext()) {
            if (!aliveIds.contains(it.next().getKey())) {
                it.remove();
            }
        }
    }

    private static void renderCrosshairTracer() {
        if (!solverActiveFlag || highlightedEntityId == -1) {
            return;
        }
        ModConfig cfg = ModConfig.getInstance();
        if (!cfg.t5WolfShowTracer) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null || mc.options.hideGui) {
            return;
        }
        Entity target = mc.level.getEntity(highlightedEntityId);
        if (target == null || !target.isAlive() || target.isRemoved()) {
            return;
        }

        float partialTick = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        Vec3 targetCenter = target.getPosition(partialTick).add(0.0, target.getBbHeight() * 0.5, 0.0);

        Camera camera = mc.gameRenderer.getMainCamera();
        Vec3 camPos = camera.position();
        Vector3fc fwd = camera.forwardVector();
        Vec3 start = new Vec3(
                camPos.x + fwd.x() * 0.5,
                camPos.y + fwd.y() * 0.5,
                camPos.z + fwd.z() * 0.5
        );
        int tracerArgb = cfg.t5WolfTracerColor | 0xFF000000;
        Gizmos.line(start, targetCenter, tracerArgb, TRACER_WIDTH).setAlwaysOnTop();
    }

    private static Wolf resolveWolfForOwnerTag(
            TagEntry ownerTag,
            List<TagEntry> bossTags,
            List<Wolf> wolves,
            Set<Integer> excludeWolfIds) {

        Entity root = ownerTag.entity.getRootVehicle();
        if (root instanceof Wolf rw && rw.isAlive() && (excludeWolfIds == null || !excludeWolfIds.contains(rw.getId()))) {
            return rw;
        }

        TagEntry closestBossTag = null;
        double bestBossTagSq = Double.MAX_VALUE;
        for (TagEntry bt : bossTags) {
            double dx = bt.entity.getX() - ownerTag.entity.getX();
            double dz = bt.entity.getZ() - ownerTag.entity.getZ();
            double horizSq = dx * dx + dz * dz;
            double dy = ownerTag.entity.getY() - bt.entity.getY();
            if (horizSq <= 4.0 && dy >= -0.5 && dy <= 4.5 && horizSq < bestBossTagSq) {
                bestBossTagSq = horizSq;
                closestBossTag = bt;
            }
        }
        if (closestBossTag != null) {
            Wolf bw = resolveWolfForTag(closestBossTag.entity, wolves, excludeWolfIds, false);
            if (bw != null) {
                return bw;
            }
        }

        Wolf best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (Wolf wolf : wolves) {
            if (excludeWolfIds != null && excludeWolfIds.contains(wolf.getId())) {
                continue;
            }
            double dx = wolf.getX() - ownerTag.entity.getX();
            double dz = wolf.getZ() - ownerTag.entity.getZ();
            double horizSq = dx * dx + dz * dz;
            double dy = ownerTag.entity.getY() - wolf.getY();
            if (horizSq <= 2.25 && dy >= -0.8 && dy <= 5.5) {
                double distSq = horizSq + dy * dy;
                if (distSq < bestDistSq) {
                    bestDistSq = distSq;
                    best = wolf;
                }
            }
        }
        return best;
    }

    private static Wolf resolveWolfForTag(
            Entity tagEntity,
            List<Wolf> wolves,
            Set<Integer> excludeWolfIds,
            boolean preferVisible) {

        if (tagEntity == null) {
            return null;
        }
        Entity vehicle = tagEntity.getVehicle();
        if (vehicle instanceof Wolf vw && vw.isAlive() && (excludeWolfIds == null || !excludeWolfIds.contains(vw.getId()))) {
            if (!preferVisible || !vw.isInvisible()) {
                return vw;
            }
        }
        Entity root = tagEntity.getRootVehicle();
        if (root instanceof Wolf rw && rw.isAlive() && (excludeWolfIds == null || !excludeWolfIds.contains(rw.getId()))) {
            if (!preferVisible || !rw.isInvisible()) {
                return rw;
            }
        }

        Wolf best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (Wolf wolf : wolves) {
            if (excludeWolfIds != null && excludeWolfIds.contains(wolf.getId())) {
                continue;
            }
            if (preferVisible && wolf.isInvisible()) {
                continue;
            }
            double dx = wolf.getX() - tagEntity.getX();
            double dz = wolf.getZ() - tagEntity.getZ();
            double horizSq = dx * dx + dz * dz;
            double dy = tagEntity.getY() - wolf.getY();
            if (horizSq <= 2.25 && dy >= -0.8 && dy <= 3.8) {
                double distSq = horizSq + dy * dy;
                if (distSq < bestDistSq) {
                    bestDistSq = distSq;
                    best = wolf;
                }
            }
        }
        if (best != null || !preferVisible) {
            return best;
        }

        return resolveWolfForTag(tagEntity, wolves, excludeWolfIds, false);
    }

    private static ChiefType classifyChiefTag(String lower) {
        if (lower.contains("explosive wolf")) return ChiefType.EXPLOSIVE;
        if (lower.contains("warrior wolf")) return ChiefType.WARRIOR;
        if (lower.contains("ranger wolf")) return ChiefType.RANGER;
        if (lower.contains("howling wolf")) return ChiefType.HOWLING;
        return null;
    }

    private static boolean isOwnerTagText(String lower) {
        return lower.contains("spawned by:") || lower.contains("'s slayer boss");
    }

    private static String extractOwnerName(String lower) {
        int spawnedIdx = lower.indexOf("spawned by:");
        if (spawnedIdx >= 0) {
            String after = lower.substring(spawnedIdx + "spawned by:".length()).trim();
            if (after.isEmpty()) {
                return null;
            }
            // Strip any trailing punctuation if present
            while (!after.isEmpty() && !Character.isLetterOrDigit(after.charAt(after.length() - 1))
                    && after.charAt(after.length() - 1) != '_') {
                after = after.substring(0, after.length() - 1).trim();
            }
            return after.isEmpty() ? null : after;
        }
        int slayerIdx = lower.indexOf("'s slayer boss");
        if (slayerIdx > 0) {
            String before = lower.substring(0, slayerIdx).trim();
            return before.isEmpty() ? null : before;
        }
        return null;
    }

    private static String extractDisplayText(Entity entity) {
        if (entity instanceof Display.TextDisplay td && td.textRenderState() != null) {
            String text = ChatFormatting.stripFormatting(td.textRenderState().text().getString());
            if (text != null && !text.isBlank()) {
                return text.trim();
            }
        }
        if (entity.getCustomName() != null) {
            String custom = ChatFormatting.stripFormatting(entity.getCustomName().getString());
            if (custom != null && !custom.isBlank()) {
                return custom.trim();
            }
        }
        String display = ChatFormatting.stripFormatting(entity.getDisplayName().getString());
        if (display != null && !display.isBlank()) {
            return display.trim();
        }
        return null;
    }

    private static Set<String> buildCandidatePlayerNames(Minecraft mc) {
        Set<String> names = new HashSet<>();
        if (mc.getUser() != null && mc.getUser().getName() != null && !mc.getUser().getName().isBlank()) {
            names.add(mc.getUser().getName().trim().toLowerCase(Locale.ROOT));
        }
        if (mc.player != null) {
            String rawName = ChatFormatting.stripFormatting(mc.player.getName().getString());
            if (rawName != null && !rawName.isBlank()) {
                names.add(rawName.trim().toLowerCase(Locale.ROOT));
            }
            String disp = ChatFormatting.stripFormatting(mc.player.getDisplayName().getString());
            if (disp != null && !disp.isBlank()) {
                String trimmed = disp.trim().toLowerCase(Locale.ROOT);
                names.add(trimmed);
                String[] tokens = trimmed.split("\\s+");
                for (String token : tokens) {
                    if (token.length() >= 3 && !token.startsWith("[") && !token.endsWith("]")) {
                        names.add(token);
                    }
                }
            }
        }
        if (CustomNameFeature.isEnabledStatic()) {
            String custom = ModConfig.getInstance().customNameText;
            if (custom != null && !custom.isBlank()) {
                names.add(custom.trim().toLowerCase(Locale.ROOT));
            }
        }
        return names;
    }

    private static boolean isMyOwnerName(String ownerName, Set<String> candidateNames) {
        if (ownerName == null || ownerName.isEmpty()) {
            return false;
        }
        for (String name : candidateNames) {
            if (name.isEmpty()) {
                continue;
            }
            if (ownerName.equals(name) || ownerName.endsWith(" " + name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNearAnyPos(Entity entity, List<Vec3> positions, double maxHorizSq) {
        if (entity == null || positions == null || positions.isEmpty()) {
            return false;
        }
        for (Vec3 p : positions) {
            double dx = entity.getX() - p.x;
            double dz = entity.getZ() - p.z;
            if (dx * dx + dz * dz <= maxHorizSq) {
                return true;
            }
        }
        return false;
    }

    private static void prunePassengerCache(long now) {
        Iterator<Map.Entry<Integer, PassengerCacheEntry>> it = PASSENGER_CACHE.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().timestampMs > PASSENGER_CACHE_TTL_MS) {
                it.remove();
            }
        }
    }

    private static void pruneOtherBossIds(long now) {
        Iterator<Map.Entry<Integer, Long>> it = OTHER_BOSS_ENTITY_IDS.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue() > BOSS_MEMORY_TTL_MS) {
                it.remove();
            }
        }
    }

    private static void clearFallbackLock() {
        fallbackLockedChiefId = -1;
        fallbackLockedChiefType = null;
    }

    private static void resetAllState() {
        highlightedEntityId = -1;
        solverActiveFlag = false;
        trackedBossEntityId = -1;
        trackedBossConfirmedMine = false;
        lastKnownBossPos = null;
        lastBossSeenMs = 0L;
        possessHintUntilMs = 0L;
        vulnerableHintUntilMs = 0L;
        PASSENGER_CACHE.clear();
        OTHER_BOSS_ENTITY_IDS.clear();
        CHIEF_MOTION.clear();
        clearFallbackLock();
    }
}
