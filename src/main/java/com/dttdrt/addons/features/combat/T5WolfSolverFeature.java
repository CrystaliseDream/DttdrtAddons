package com.dttdrt.addons.features.combat;

import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ModConfig;
import com.dttdrt.addons.core.feature.Feature;
import com.dttdrt.addons.features.custom.CustomNameFeature;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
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
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure client-side Tier 5 Wolf Slayer (Packmaster Soul) solver.
 * Highlights the possessed Alpha Chief Wolf with entity outline glowing + crosshair tracer
 * and optionally hides fake wolves + their nametags strictly during the Possess phase.
 * Reads client entity state only; sends zero packets.
 */
public class T5WolfSolverFeature implements Feature {

    private static final float TRACER_WIDTH = 2.5f;
    private static final double SCAN_RADIUS = 36.0;
    private static final double SCAN_RADIUS_SQ = SCAN_RADIUS * SCAN_RADIUS;
    private static final double PACK_RANGE_SQ = 24.0 * 24.0;
    private static final int MAX_CHIEF_ID_GAP = 18;
    private static final int MAX_PAIRED_CHIEF_ID_GAP = 22;
    private static final int REGULAR_PACK_MAX_FIRST_GAP = 12;
    private static final long PASSENGER_CACHE_TTL_MS = 2500L;
    private static final long BOSS_MEMORY_TTL_MS = 30_000L;
    private static final int FINISHED_WRONG_TTL_TICKS = 60;

    private static final Pattern SPAWN_CHAT_PATTERN = Pattern.compile(
            "slayer boss!\\s*the\\s+(?:\\u2620\\s*)?packmaster\\s+soul\\s+spawned!",
            Pattern.CASE_INSENSITIVE
    );

    private enum ChiefType {
        WARRIOR,
        RANGER,
        HOWLING,
        EXPLOSIVE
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

    private static final class OpeningFlightTracker {
        boolean armed;
        Vec3 prevSoulPos;
        int pendingTargetId = -1;
        int consecutiveTicks = 0;
        int uncertainGraceTicks = 0;
        int lockedTargetId = -1;
        int concealTick = -1;

        void reset() {
            armed = false;
            prevSoulPos = null;
            pendingTargetId = -1;
            consecutiveTicks = 0;
            uncertainGraceTicks = 0;
            lockedTargetId = -1;
            concealTick = -1;
        }

        void onBossConcealed(int tick) {
            if (armed && lockedTargetId != -1) {
                concealTick = tick;
            }
        }

        int getActiveDiveTarget(Set<Integer> packIds) {
            if (armed && lockedTargetId != -1 && packIds.contains(lockedTargetId)) {
                return lockedTargetId;
            }
            return -1;
        }

        void observe(Wolf boss, List<Wolf> packChiefs) {
            if (boss == null || !boss.isAlive()) {
                return;
            }
            Vec3 soulPos = boss.trackingPosition();
            double highestChiefY = Double.NEGATIVE_INFINITY;
            for (Wolf c : packChiefs) {
                if (c.getY() > highestChiefY) {
                    highestChiefY = c.getY();
                }
            }
            if (!boss.isInvisible() && highestChiefY != Double.NEGATIVE_INFINITY && soulPos.y - highestChiefY >= 1.25) {
                armed = true;
            }
            if (armed && prevSoulPos != null && !boss.isInvisible()) {
                Vec3 motion = soulPos.subtract(prevSoulPos);
                if (motion.y <= -0.025) {
                    int predictedId = predictDestination(soulPos, motion, packChiefs);
                    if (predictedId != -1) {
                        uncertainGraceTicks = 0;
                        if (predictedId == pendingTargetId) {
                            consecutiveTicks++;
                            if (consecutiveTicks >= 2) {
                                lockedTargetId = predictedId;
                            }
                        } else {
                            pendingTargetId = predictedId;
                            consecutiveTicks = 1;
                        }
                    } else if (uncertainGraceTicks < 3) {
                        uncertainGraceTicks++;
                    } else {
                        pendingTargetId = -1;
                        consecutiveTicks = 0;
                    }
                }
            }
            prevSoulPos = soulPos;
        }

        int handOffTarget(int nowTick, Vec3 soulPos, Map<Integer, Wolf> wolfById, Set<Integer> packIds) {
            if (!armed || lockedTargetId == -1 || concealTick < 0 || nowTick - concealTick > 10) {
                return -1;
            }
            if (!packIds.contains(lockedTargetId)) {
                return -1;
            }
            Wolf target = wolfById.get(lockedTargetId);
            if (target == null || !target.isAlive() || target.isInvisible()) {
                return -1;
            }
            if (nearHost(soulPos, target, 1.0, 0.65)) {
                return lockedTargetId;
            }
            return -1;
        }

        private static int predictDestination(Vec3 soulPos, Vec3 motion, List<Wolf> chiefs) {
            if (chiefs.isEmpty()) {
                return -1;
            }
            double horizSpeed = Math.hypot(motion.x, motion.z);
            int bestId = -1;
            double bestScore = Double.MAX_VALUE;
            double secondScore = Double.MAX_VALUE;

            if (horizSpeed <= -motion.y * 0.35) {
                // Steep descent ray
                for (Wolf chief : chiefs) {
                    double dy = chief.getY() - soulPos.y;
                    if (dy > 0.0 || dy < -5.0) {
                        continue;
                    }
                    double t = dy / motion.y;
                    double px = soulPos.x + motion.x * t;
                    double pz = soulPos.z + motion.z * t;
                    double dx = chief.getX() - px;
                    double dz = chief.getZ() - pz;
                    double errSq = dx * dx + dz * dz;
                    if (errSq <= 0.4225) {
                        if (errSq < bestScore) {
                            secondScore = bestScore;
                            bestScore = errSq;
                            bestId = chief.getId();
                        } else if (errSq < secondScore) {
                            secondScore = errSq;
                        }
                    }
                }
            } else if (horizSpeed >= 0.1) {
                // Slanted flight forward projection
                double dirX = motion.x / horizSpeed;
                double dirZ = motion.z / horizSpeed;
                for (Wolf chief : chiefs) {
                    double relX = chief.getX() - soulPos.x;
                    double relZ = chief.getZ() - soulPos.z;
                    double ahead = relX * dirX + relZ * dirZ;
                    if (ahead < 0.0 || ahead > 16.0) {
                        continue;
                    }
                    double perp = Math.abs(relX * dirZ - relZ * dirX);
                    if (perp > 0.65) {
                        continue;
                    }
                    double t = ahead / horizSpeed;
                    double predY = soulPos.y + motion.y * t;
                    double heightErr = Math.abs(chief.getY() - predY);
                    if (heightErr > 0.65) {
                        continue;
                    }
                    double score = perp * perp + heightErr * heightErr;
                    if (score < bestScore) {
                        secondScore = bestScore;
                        bestScore = score;
                        bestId = chief.getId();
                    } else if (score < secondScore) {
                        secondScore = score;
                    }
                }
            }

            if (bestId != -1 && (secondScore == Double.MAX_VALUE || secondScore - bestScore >= 0.08)) {
                return bestId;
            }
            return -1;
        }
    }

    private static final class RoundTracker {
        int lockedTargetId = -1;
        int driftTicks = 0;
        int pendingContactId = -1;
        int pendingStreak = 0;

        void reset() {
            lockedTargetId = -1;
            driftTicks = 0;
            pendingContactId = -1;
            pendingStreak = 0;
        }

        int observe(Wolf boss, Vec3 soulPos, List<Wolf> packChiefs, Map<Integer, Wolf> wolfById, Set<Integer> packIds, int flightLockedTargetId) {
            if (boss != null) {
                Entity directMount = boss.getVehicle();
                if (directMount instanceof Wolf vw && packIds.contains(vw.getId())) {
                    lockedTargetId = vw.getId();
                    driftTicks = 0;
                    return lockedTargetId;
                }
                Entity rootMount = boss.getRootVehicle();
                if (rootMount instanceof Wolf rw && packIds.contains(rw.getId())) {
                    lockedTargetId = rw.getId();
                    driftTicks = 0;
                    return lockedTargetId;
                }
            }
            if (lockedTargetId != -1 && packIds.contains(lockedTargetId)) {
                Wolf currentHost = wolfById.get(lockedTargetId);
                if (currentHost != null && currentHost.isAlive() && !currentHost.isInvisible()) {
                    if (nearHost(soulPos, currentHost, 1.25, 0.65)) {
                        driftTicks = 0;
                        return lockedTargetId;
                    }
                    int otherContact = findContactChief(soulPos, packChiefs, 0.55);
                    if ((otherContact == -1 || otherContact == lockedTargetId)
                            && nearHost(soulPos, currentHost, 2.0, 1.0)
                            && driftTicks < 2) {
                        driftTicks++;
                        return lockedTargetId;
                    }
                }
                lockedTargetId = -1;
                driftTicks = 0;
            }

            int contactId = findContactChief(soulPos, packChiefs, 0.55);
            if (contactId != -1) {
                if (flightLockedTargetId != -1 && contactId == flightLockedTargetId) {
                    lockedTargetId = contactId;
                    driftTicks = 0;
                    pendingContactId = contactId;
                    pendingStreak = 2;
                    return lockedTargetId;
                }
                if (contactId == pendingContactId) {
                    pendingStreak++;
                    if (pendingStreak >= 2) {
                        lockedTargetId = contactId;
                        driftTicks = 0;
                        return lockedTargetId;
                    }
                } else {
                    pendingContactId = contactId;
                    pendingStreak = 1;
                }
            } else {
                pendingContactId = -1;
                pendingStreak = 0;
            }
            return -1;
        }

        private static int findContactChief(Vec3 soulPos, List<Wolf> chiefs, double maxHoriz) {
            double maxHorizSq = maxHoriz * maxHoriz;
            int bestId = -1;
            double bestHorizSq = Double.MAX_VALUE;
            double secondHorizSq = Double.MAX_VALUE;
            for (Wolf chief : chiefs) {
                if (!chief.isAlive() || chief.isInvisible()) {
                    continue;
                }
                if (Math.abs(chief.getY() - soulPos.y) > 0.65) {
                    continue;
                }
                double dx = chief.getX() - soulPos.x;
                double dz = chief.getZ() - soulPos.z;
                double horizSq = dx * dx + dz * dz;
                if (horizSq <= maxHorizSq) {
                    if (horizSq < bestHorizSq) {
                        secondHorizSq = bestHorizSq;
                        bestHorizSq = horizSq;
                        bestId = chief.getId();
                    } else if (horizSq < secondHorizSq) {
                        secondHorizSq = horizSq;
                    }
                }
            }
            if (bestId != -1 && (secondHorizSq == Double.MAX_VALUE || secondHorizSq - bestHorizSq >= 0.5)) {
                return bestId;
            }
            return -1;
        }
    }

    private static final IntOpenHashSet EMPTY_INT_SET = new IntOpenHashSet(0);

    private static volatile int highlightedEntityId = -1;
    private static volatile int activeTrueFormEntityId = -1;
    private static volatile boolean solverActiveFlag = false;
    private static volatile boolean highlightActiveFlag = false;
    private static volatile boolean hideActiveFlag = false;
    private static volatile boolean hasNearbyWolves = false;
    private static volatile IntOpenHashSet hiddenEntityIds = EMPTY_INT_SET;

    private static final Map<Integer, PassengerCacheEntry> PASSENGER_CACHE = new HashMap<>();
    private static final Map<Integer, Long> OTHER_BOSS_ENTITY_IDS = new HashMap<>();

    private static ClientLevel lastLevel = null;
    private static int trackedBossEntityId = -1;
    private static boolean trackedBossConfirmedMine = false;
    private static Vec3 lastKnownBossPos = null;
    private static long lastBossSeenMs = 0L;
    private static long possessHintUntilMs = 0L;
    private static long vulnerableHintUntilMs = 0L;

    // Chat spawn / cocoon tracking
    private static final Set<Integer> LAST_OBSERVED_BOSS_IDS = new HashSet<>();
    private static final Set<Integer> PREEXISTING_BOSS_IDS = new HashSet<>();
    private static int spawnWindowOpensTick = -1;
    private static int spawnWindowExpiresTick = -1;
    private static Vec3 spawnOriginPos = null;
    private static int cocoonedBossId = -1;
    private static boolean cocoonCompletionPending = false;
    private static int recentEndedBossId = -1;
    private static int recentEndedAtTick = -1;

    // Paired pack & finished cleanup hiding
    private static final Set<Integer> ACTIVE_PACK_CHIEF_IDS = new HashSet<>();
    private static final Set<Integer> KNOWN_PACK_CHIEF_IDS = new HashSet<>();
    private static final Map<Integer, Integer> LAST_TAG_TO_WOLF = new HashMap<>();
    private static final Map<Integer, Integer> NAMEPLATE_TO_WOLF_ID = new HashMap<>();
    private static final Set<Integer> FINISHED_WRONG_IDS = new HashSet<>();
    private static int finishedUntilTick = -1;
    private static int concealedWithoutTargetTicks = 0;

    private static final OpeningFlightTracker OPENING_FLIGHT = new OpeningFlightTracker();
    private static final RoundTracker ROUND_TRACKER = new RoundTracker();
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
        onConfigChanged();
    }

    public static void onConfigChanged() {
        ModConfig cfg = ModConfig.getInstance();
        if (cfg == null || !cfg.t5WolfSolverEnabled || !WhitelistManager.isAuthorized()) {
            resetAllState();
            return;
        }
        solverActiveFlag = true;
        refreshFastRenderFlags(cfg);
    }

    private static void refreshFastRenderFlags(ModConfig cfg) {
        boolean enabled = solverActiveFlag && cfg != null && cfg.t5WolfSolverEnabled;
        highlightActiveFlag = enabled && cfg.t5WolfShowHighlight && highlightedEntityId != -1;
        hideActiveFlag = enabled && cfg.t5WolfHideFakeWolves && !hiddenEntityIds.isEmpty();
    }

    @Override
    public void init() {
        LevelRenderEvents.BEFORE_GIZMOS.register(context -> renderCrosshairTracer());
    }

    public static boolean shouldHighlightEntity(Entity entity) {
        if (!highlightActiveFlag || entity == null || entity.getId() != highlightedEntityId) {
            return false;
        }
        return entity.isAlive() && !entity.isRemoved();
    }

    public static int getHighlightRgb(Entity entity) {
        if (!shouldHighlightEntity(entity)) {
            return -1;
        }
        return ModConfig.getInstance().t5WolfHighlightColor & 0x00FFFFFF;
    }

    public static boolean shouldHideEntity(Entity entity) {
        if (!hideActiveFlag || entity == null) {
            return false;
        }
        int id = entity.getId();
        if ((highlightedEntityId != -1 && id == highlightedEntityId)
                || (activeTrueFormEntityId != -1 && id == activeTrueFormEntityId)) {
            return false;
        }
        IntOpenHashSet hidden = hiddenEntityIds;
        if (hidden.isEmpty()) {
            return false;
        }
        if (hidden.contains(id)) {
            return true;
        }
        if (!entity.isPassenger()) {
            return false;
        }
        Entity vehicle = entity.getVehicle();
        if (vehicle != null && hidden.contains(vehicle.getId())) {
            return true;
        }
        Entity root = entity.getRootVehicle();
        return root != null && hidden.contains(root.getId());
    }

    public static void onSetPassengersPacket(ClientboundSetPassengersPacket packet) {
        if (packet == null || !WhitelistManager.isAuthorized()) {
            return;
        }
        ModConfig cfg = ModConfig.getInstance();
        if (!cfg.t5WolfSolverEnabled) {
            return;
        }
        if (!hasNearbyWolves && trackedBossEntityId == -1 && ACTIVE_PACK_CHIEF_IDS.isEmpty()) {
            return;
        }

        int vehicleId = packet.getVehicle();
        int[] passengerIds = packet.getPassengers();
        long now = System.currentTimeMillis();

        if (passengerIds == null || passengerIds.length == 0) {
            PASSENGER_CACHE.remove(vehicleId);
            return;
        }
        PASSENGER_CACHE.put(vehicleId, new PassengerCacheEntry(passengerIds.clone(), now));

        if (!ACTIVE_PACK_CHIEF_IDS.contains(vehicleId)) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null) {
            return;
        }
        boolean forceNearest = ModConfig.getInstance().t5WolfForceNearestBoss;
        for (int pid : passengerIds) {
            if (pid == vehicleId) {
                continue;
            }
            boolean match;
            if (forceNearest) {
                match = (trackedBossEntityId != -1 && pid == trackedBossEntityId)
                        || (mc.level.getEntity(pid) instanceof Wolf && !ACTIVE_PACK_CHIEF_IDS.contains(pid));
            } else {
                match = (trackedBossEntityId != -1 && pid == trackedBossEntityId)
                        || (!trackedBossConfirmedMine && !OTHER_BOSS_ENTITY_IDS.containsKey(pid)
                        && mc.level.getEntity(pid) instanceof Wolf && !ACTIVE_PACK_CHIEF_IDS.contains(pid));
            }
            if (match) {
                clearFallbackLock();
                ROUND_TRACKER.reset();
                OPENING_FLIGHT.reset();
                highlightedEntityId = vehicleId;
                activeTrueFormEntityId = vehicleId;
                applyImmediateHiddenSnapshot(vehicleId, mc.player.tickCount, cfg);
                return;
            }
        }
    }

    public static void onEntityDataUpdated(int entityId) {
        int bossId = trackedBossEntityId;
        int hlId = highlightedEntityId;
        if ((bossId == -1 && hlId == -1) || (entityId != bossId && entityId != hlId)) {
            return;
        }
        if (!WhitelistManager.isAuthorized()) {
            return;
        }
        ModConfig cfg = ModConfig.getInstance();
        if (!cfg.t5WolfSolverEnabled) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null) {
            return;
        }
        Entity entity = mc.level.getEntity(entityId);
        int tick = mc.player.tickCount;

        if (bossId != -1 && entityId == bossId && entity instanceof Wolf boss) {
            if (boss.isInvisible()) {
                Entity v = boss.getVehicle();
                Entity rv = boss.getRootVehicle();
                int mountedId = (v instanceof Wolf vw && ACTIVE_PACK_CHIEF_IDS.contains(vw.getId()))
                        ? vw.getId()
                        : ((rv instanceof Wolf rw && ACTIVE_PACK_CHIEF_IDS.contains(rw.getId())) ? rw.getId() : -1);
                if (mountedId != -1) {
                    clearFallbackLock();
                    ROUND_TRACKER.reset();
                    OPENING_FLIGHT.reset();
                    highlightedEntityId = mountedId;
                    activeTrueFormEntityId = mountedId;
                    applyImmediateHiddenSnapshot(mountedId, tick, cfg);
                    return;
                }
                OPENING_FLIGHT.onBossConcealed(tick);
                int diveTarget = OPENING_FLIGHT.getActiveDiveTarget(ACTIVE_PACK_CHIEF_IDS);
                if (diveTarget != -1) {
                    clearFallbackLock();
                    highlightedEntityId = diveTarget;
                    activeTrueFormEntityId = diveTarget;
                    applyImmediateHiddenSnapshot(diveTarget, tick, cfg);
                }
            } else {
                ROUND_TRACKER.reset();
                OPENING_FLIGHT.reset();
                clearFallbackLock();
                activeTrueFormEntityId = boss.getId();
                highlightedEntityId = cfg.t5WolfForceNearestBoss ? boss.getId() : -1;
                applyImmediateHiddenSnapshot(boss.getId(), tick, cfg);
            }
            return;
        }

        if (hlId != -1 && entityId == hlId) {
            if (entity == null || !entity.isAlive() || entity.isInvisible() || entity.isRemoved()) {
                highlightedEntityId = -1;
                ROUND_TRACKER.reset();
                refreshFastRenderFlags(cfg);
            }
        }
    }

    private static void applyImmediateHiddenSnapshot(int trueFormId, int tick, ModConfig cfg) {
        if (trueFormId == -1) {
            refreshFastRenderFlags(cfg);
            return;
        }
        boolean forceNearest = cfg.t5WolfForceNearestBoss;
        IntOpenHashSet nextHidden = new IntOpenHashSet();
        if (tick <= finishedUntilTick && !FINISHED_WRONG_IDS.isEmpty()) {
            nextHidden.addAll(FINISHED_WRONG_IDS);
        }
        if (forceNearest) {
            for (Integer cid : KNOWN_PACK_CHIEF_IDS) {
                if (cid != trueFormId) {
                    nextHidden.add(cid.intValue());
                }
            }
            for (Integer cid : ACTIVE_PACK_CHIEF_IDS) {
                if (cid != trueFormId) {
                    nextHidden.add(cid.intValue());
                }
            }
            if (trackedBossEntityId != -1 && trackedBossEntityId != trueFormId) {
                nextHidden.add(trackedBossEntityId);
            }
            for (Map.Entry<Integer, Integer> e : NAMEPLATE_TO_WOLF_ID.entrySet()) {
                int wolfId = e.getValue();
                if (wolfId != trueFormId && nextHidden.contains(wolfId)) {
                    nextHidden.add(e.getKey().intValue());
                }
            }
        } else {
            for (Integer cid : ACTIVE_PACK_CHIEF_IDS) {
                if (cid != trueFormId) {
                    nextHidden.add(cid.intValue());
                }
            }
            for (Map.Entry<Integer, Integer> e : LAST_TAG_TO_WOLF.entrySet()) {
                int wolfId = e.getValue();
                if (wolfId != trueFormId && nextHidden.contains(wolfId)) {
                    nextHidden.add(e.getKey().intValue());
                }
            }
        }
        nextHidden.remove(trueFormId);
        hiddenEntityIds = nextHidden.isEmpty() ? EMPTY_INT_SET : nextHidden;
        refreshFastRenderFlags(cfg);
    }

    public static void onChatMessage(String rawMsg, boolean overlay) {
        if (rawMsg == null || rawMsg.isEmpty() || !WhitelistManager.isAuthorized()) {
            return;
        }
        ModConfig cfg = ModConfig.getInstance();
        if (!cfg.t5WolfSolverEnabled || !mightBeRelevantChat(rawMsg, overlay)) {
            return;
        }
        String stripped = ChatFormatting.stripFormatting(rawMsg);
        if (stripped == null) {
            return;
        }
        String trimmed = stripped.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) {
            return;
        }

        if (!overlay) {
            Minecraft mc = Minecraft.getInstance();
            int nowTick = (mc != null && mc.player != null) ? mc.player.tickCount : 0;
            Vec3 playerPos = (mc != null && mc.player != null)
                    ? new Vec3(mc.player.getX(), mc.player.getY(), mc.player.getZ())
                    : null;

            if (SPAWN_CHAT_PATTERN.matcher(lower).find()) {
                PREEXISTING_BOSS_IDS.clear();
                PREEXISTING_BOSS_IDS.addAll(LAST_OBSERVED_BOSS_IDS);
                clearActiveFightState();
                FINISHED_WRONG_IDS.clear();
                finishedUntilTick = -1;
                hiddenEntityIds = EMPTY_INT_SET;
                refreshFastRenderFlags(cfg);
                cocoonCompletionPending = false;
                cocoonedBossId = -1;
                spawnWindowOpensTick = nowTick;
                spawnWindowExpiresTick = nowTick + 160;
                spawnOriginPos = playerPos;
                return;
            }

            if (lower.contains("you cocooned your slayer boss")) {
                int targetId = trackedBossEntityId != -1
                        ? trackedBossEntityId
                        : ((recentEndedBossId != -1 && nowTick - recentEndedAtTick <= 40) ? recentEndedBossId : -1);
                clearActiveFightState();
                FINISHED_WRONG_IDS.clear();
                finishedUntilTick = -1;
                hiddenEntityIds = EMPTY_INT_SET;
                refreshFastRenderFlags(cfg);
                cocoonedBossId = targetId;
                cocoonCompletionPending = targetId != -1;
                spawnWindowOpensTick = nowTick + 100;
                spawnWindowExpiresTick = nowTick + 260;
                spawnOriginPos = playerPos;
                return;
            }

            if (lower.contains("slayer quest complete")) {
                if (cocoonCompletionPending) {
                    cocoonCompletionPending = false;
                } else {
                    retireFight(nowTick);
                }
                return;
            }

            if (lower.contains("slayer quest failed") || lower.contains("slayer quest cancelled")) {
                cocoonCompletionPending = false;
                cocoonedBossId = -1;
                spawnWindowOpensTick = -1;
                spawnWindowExpiresTick = -1;
                retireFight(nowTick);
                return;
            }
        }

        if (!containsSlayerKeyword(lower)) {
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
            ROUND_TRACKER.reset();
        }
    }

    private static boolean mightBeRelevantChat(String rawMsg, boolean overlay) {
        if (overlay) {
            return containsIgnoreCase(rawMsg, "possess")
                    || containsIgnoreCase(rawMsg, "vulnerable")
                    || containsIgnoreCase(rawMsg, "packmaster");
        }
        return containsIgnoreCase(rawMsg, "packmaster")
                || containsIgnoreCase(rawMsg, "slayer")
                || containsIgnoreCase(rawMsg, "cocoon")
                || containsIgnoreCase(rawMsg, "possess")
                || containsIgnoreCase(rawMsg, "vulnerable");
    }

    private static boolean containsIgnoreCase(String haystack, String needleLower) {
        int needleLen = needleLower.length();
        int maxStart = haystack.length() - needleLen;
        for (int i = 0; i <= maxStart; i++) {
            boolean ok = true;
            for (int j = 0; j < needleLen; j++) {
                char c = haystack.charAt(i + j);
                if (c >= 'A' && c <= 'Z') {
                    c = (char) (c + 32);
                }
                if (c != needleLower.charAt(j)) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return true;
            }
        }
        return false;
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
            activeTrueFormEntityId = -1;
            hiddenEntityIds = EMPTY_INT_SET;
            solverActiveFlag = false;
            highlightActiveFlag = false;
            hideActiveFlag = false;
            hasNearbyWolves = false;
            return;
        }

        ModConfig cfg = ModConfig.getInstance();
        solverActiveFlag = cfg.t5WolfSolverEnabled;
        if (!solverActiveFlag) {
            highlightedEntityId = -1;
            activeTrueFormEntityId = -1;
            hiddenEntityIds = EMPTY_INT_SET;
            highlightActiveFlag = false;
            hideActiveFlag = false;
            hasNearbyWolves = false;
            return;
        }

        long now = System.currentTimeMillis();
        int nowTick = mc.player.tickCount;
        if (!PASSENGER_CACHE.isEmpty()) {
            prunePassengerCache(now);
        }
        if (!OTHER_BOSS_ENTITY_IDS.isEmpty()) {
            pruneOtherBossIds(now);
        }
        if (finishedUntilTick >= 0 && nowTick > finishedUntilTick) {
            FINISHED_WRONG_IDS.clear();
            finishedUntilTick = -1;
        }
        if (spawnWindowExpiresTick >= 0 && nowTick > spawnWindowExpiresTick) {
            spawnWindowOpensTick = -1;
            spawnWindowExpiresTick = -1;
            PREEXISTING_BOSS_IDS.clear();
            cocoonCompletionPending = false;
        }

        double px = mc.player.getX();
        double py = mc.player.getY();
        double pz = mc.player.getZ();

        // Pass 1: fast Wolf scan; skips all ArmorStand / TextDisplay text work when no wolves are nearby
        List<Wolf> wolves = new ArrayList<>(8);
        Map<Integer, Wolf> wolfById = new HashMap<>(16);
        for (Entity entity : mc.level.entitiesForRendering()) {
            if (!(entity instanceof Wolf wolf) || entity.isRemoved()) {
                continue;
            }
            double dx = entity.getX() - px;
            double dy = entity.getY() - py;
            double dz = entity.getZ() - pz;
            if (dx * dx + dy * dy + dz * dz > SCAN_RADIUS_SQ) {
                continue;
            }
            if (wolf.isAlive() && wolf.getHealth() > 0.0f) {
                wolves.add(wolf);
                wolfById.put(wolf.getId(), wolf);
            }
        }
        hasNearbyWolves = !wolves.isEmpty();

        if (wolves.isEmpty() && trackedBossEntityId == -1 && highlightedEntityId == -1
                && activeTrueFormEntityId == -1 && FINISHED_WRONG_IDS.isEmpty()) {
            if (!LAST_OBSERVED_BOSS_IDS.isEmpty()) {
                LAST_OBSERVED_BOSS_IDS.clear();
            }
            if (!LAST_TAG_TO_WOLF.isEmpty()) {
                LAST_TAG_TO_WOLF.clear();
            }
            if (!ACTIVE_PACK_CHIEF_IDS.isEmpty()) {
                ACTIVE_PACK_CHIEF_IDS.clear();
            }
            if (!hiddenEntityIds.isEmpty()) {
                hiddenEntityIds = EMPTY_INT_SET;
            }
            refreshFastRenderFlags(cfg);
            return;
        }

        Vec3 playerPos = new Vec3(px, py, pz);
        List<TagEntry> bossTags = new ArrayList<>();
        List<TagEntry> chiefTags = new ArrayList<>();
        List<TagEntry> ownerTags = new ArrayList<>();
        List<TagEntry> vulnerableTags = new ArrayList<>();
        List<TagEntry> allTags = new ArrayList<>();

        // Pass 2: only scan nametag / hologram entities when wolves or an active fight exist
        for (Entity entity : mc.level.entitiesForRendering()) {
            if (!(entity instanceof ArmorStand || entity instanceof Display.TextDisplay) || entity.isRemoved()) {
                continue;
            }
            double dx = entity.getX() - px;
            double dy = entity.getY() - py;
            double dz = entity.getZ() - pz;
            if (dx * dx + dy * dy + dz * dz > SCAN_RADIUS_SQ) {
                continue;
            }
            String rawText = extractDisplayText(entity);
            if (rawText == null || rawText.isEmpty()) {
                continue;
            }
            String lowerText = rawText.toLowerCase(Locale.ROOT);
            ChiefType ct = classifyChiefTag(lowerText);
            TagEntry tag = new TagEntry(entity, rawText, lowerText, ct);
            allTags.add(tag);

            if (isBossTagText(lowerText)) {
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

        // Map Chief tags to Chief Wolves first so we never confuse a Chief Wolf for a Boss Wolf
        Set<Integer> allChiefWolfIds = new HashSet<>();
        Map<Integer, ChiefType> allChiefTypesById = new HashMap<>();
        List<Wolf> allChiefWolves = new ArrayList<>();
        for (TagEntry tag : chiefTags) {
            Wolf cw = resolveWolfForTag(tag.entity, wolves, null, true);
            if (cw != null) {
                allChiefTypesById.putIfAbsent(cw.getId(), tag.chiefType);
                if (allChiefWolfIds.add(cw.getId())) {
                    allChiefWolves.add(cw);
                }
            }
        }

        Set<Integer> allBossWolfIds = new HashSet<>();
        for (TagEntry bossTag : bossTags) {
            Wolf bw = resolveWolfForTag(bossTag.entity, wolves, allChiefWolfIds, false);
            if (bw != null) {
                allBossWolfIds.add(bw.getId());
            }
        }
        LAST_OBSERVED_BOSS_IDS.clear();
        LAST_OBSERVED_BOSS_IDS.addAll(allBossWolfIds);

        // Map non-boss/non-owner nametags to wolves for clean nameplate hiding, and maintain persistent NAMEPLATE_TO_WOLF_ID
        Iterator<Map.Entry<Integer, Integer>> npIt = NAMEPLATE_TO_WOLF_ID.entrySet().iterator();
        while (npIt.hasNext()) {
            Map.Entry<Integer, Integer> e = npIt.next();
            if (mc.level.getEntity(e.getKey()) == null || mc.level.getEntity(e.getValue()) == null) {
                npIt.remove();
            }
        }
        Map<Integer, Integer> tagToWolfThisTick = new HashMap<>();
        for (TagEntry tag : allTags) {
            if (isBossTagText(tag.lowerText) || isOwnerTagText(tag.lowerText)) {
                Wolf bw = isOwnerTagText(tag.lowerText)
                        ? resolveWolfForOwnerTag(tag, bossTags, wolves, allChiefWolfIds)
                        : resolveWolfForTag(tag.entity, wolves, allChiefWolfIds, false);
                if (bw != null) {
                    NAMEPLATE_TO_WOLF_ID.put(tag.entity.getId(), bw.getId());
                }
                continue;
            }
            Wolf ownerWolf = resolveWolfForNameplate(tag.entity, wolves);
            if (ownerWolf != null) {
                tagToWolfThisTick.put(tag.entity.getId(), ownerWolf.getId());
                NAMEPLATE_TO_WOLF_ID.put(tag.entity.getId(), ownerWolf.getId());
            }
        }
        LAST_TAG_TO_WOLF.clear();
        LAST_TAG_TO_WOLF.putAll(tagToWolfThisTick);

        // 1. Parse Spawned by: / 's slayer boss tags to separate own boss vs other players' bosses
        Set<String> candidateNames = ownerTags.isEmpty() ? Collections.emptySet() : buildCandidatePlayerNames(mc);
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
                if (resolvedBoss != null && resolvedBoss.getId() != cocoonedBossId) {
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
                mc, nowTick, forceNearest, ownBossWolf, ownOwnerTags, otherOwnerTagPositions,
                bossTags, wolves, wolfById, allChiefWolfIds, now);
        Wolf trackedBoss = bossSelection.bossWolf;

        if (trackedBoss != null) {
            if (trackedBossEntityId != -1 && trackedBoss.getId() != trackedBossEntityId) {
                KNOWN_PACK_CHIEF_IDS.clear();
                concealedWithoutTargetTicks = 0;
            }
            trackedBossEntityId = trackedBoss.getId();
            trackedBossConfirmedMine = bossSelection.confirmedMine;
            lastKnownBossPos = new Vec3(trackedBoss.getX(), trackedBoss.getY(), trackedBoss.getZ());
            lastBossSeenMs = now;
            if (spawnWindowExpiresTick >= 0) {
                spawnWindowOpensTick = -1;
                spawnWindowExpiresTick = -1;
                PREEXISTING_BOSS_IDS.clear();
            }
        } else if (bossSelection.bossTagPos != null) {
            trackedBossConfirmedMine = bossSelection.confirmedMine;
            lastKnownBossPos = bossSelection.bossTagPos;
            lastBossSeenMs = now;
        } else if (lastBossSeenMs > 0L && now - lastBossSeenMs > BOSS_MEMORY_TTL_MS) {
            if (trackedBossEntityId != -1) {
                recentEndedBossId = trackedBossEntityId;
                recentEndedAtTick = nowTick;
            }
            trackedBossEntityId = -1;
            trackedBossConfirmedMine = false;
            lastKnownBossPos = null;
            lastBossSeenMs = 0L;
        }

        // 3. Pair the 4-Chief Pack via entity ID window (with spatial fallback)
        int nextObservedBossId = Integer.MAX_VALUE;
        if (trackedBossEntityId != -1) {
            for (Integer bid : allBossWolfIds) {
                if (bid > trackedBossEntityId && bid < nextObservedBossId) {
                    nextObservedBossId = bid;
                }
            }
        }

        Map<Integer, ChiefType> chiefTypeByWolfId = new LinkedHashMap<>();
        List<Wolf> candidateChiefs = pairActivePack(
                allChiefWolves, allChiefTypesById, chiefTags, wolves, trackedBoss,
                nextObservedBossId, chiefTypeByWolfId, playerPos, forceNearest, now);

        ACTIVE_PACK_CHIEF_IDS.clear();
        for (Wolf c : candidateChiefs) {
            ACTIVE_PACK_CHIEF_IDS.add(c.getId());
            KNOWN_PACK_CHIEF_IDS.add(c.getId());
        }
        Set<Integer> packIdSet = new HashSet<>(ACTIVE_PACK_CHIEF_IDS);

        updateChiefMotion(candidateChiefs, playerPos);

        // Update OpeningFlight trajectory tracker while boss is alive
        if (trackedBoss != null && trackedBoss.isAlive()) {
            OPENING_FLIGHT.observe(trackedBoss, candidateChiefs);
        }

        // 4. Solve (Force Nearest follows ws-solver trueForm across all phases; Normal solves strictly in Possess phase)
        SolveResult result = SolveResult.NONE;
        if (forceNearest) {
            result = solveForceNearest(
                    nowTick, playerPos, trackedBoss, candidateChiefs, packIdSet,
                    chiefTypeByWolfId, bossTags, allBossWolfIds, wolves, wolfById, now);
        } else if (!candidateChiefs.isEmpty()) {
            boolean bossClearlyVulnerable = isBossClearlyVulnerable(trackedBoss, candidateChiefs, wolfById, vulnerableTags, now);
            if (!bossClearlyVulnerable) {
                result = solveNormalOwned(
                        nowTick, playerPos, trackedBoss, candidateChiefs, packIdSet, chiefTypeByWolfId,
                        bossTags, ownOwnerTags, otherOwnerTagPositions, wolves, wolfById, now);
            } else {
                clearFallbackLock();
                ROUND_TRACKER.reset();
            }
        } else {
            clearFallbackLock();
            ROUND_TRACKER.reset();
        }

        // Safety invariant in Normal Mode: NEVER highlight any Packmaster Soul boss entity itself
        if (!forceNearest && result.targetEntityId != -1
                && (result.targetEntityId == trackedBossEntityId || allBossWolfIds.contains(result.targetEntityId))) {
            result = SolveResult.NONE;
        }

        highlightedEntityId = result.targetEntityId;

        // 5. Compute hidden fake wolves + their nametags across all 3 phases
        updateHiddenEntities(nowTick, result.targetEntityId, trackedBoss, allChiefWolves, allChiefTypesById, tagToWolfThisTick, forceNearest);
        refreshFastRenderFlags(cfg);
    }

    private static void updateHiddenEntities(
            int nowTick,
            int targetId,
            Wolf trackedBoss,
            List<Wolf> allChiefWolves,
            Map<Integer, ChiefType> allChiefTypesById,
            Map<Integer, Integer> tagToWolf,
            boolean forceNearest) {

        int trueFormId;
        if (targetId != -1) {
            trueFormId = targetId;
        } else if (trackedBoss != null && trackedBoss.isAlive()
                && !trackedBoss.isInvisible() && trackedBoss.getVehicle() == null) {
            trueFormId = trackedBoss.getId();
        } else {
            trueFormId = -1;
        }
        activeTrueFormEntityId = trueFormId;

        IntOpenHashSet toHide = new IntOpenHashSet();
        if (nowTick <= finishedUntilTick && !FINISHED_WRONG_IDS.isEmpty()) {
            toHide.addAll(FINISHED_WRONG_IDS);
        }

        if (forceNearest) {
            if (trueFormId == -1 && trackedBoss != null && trackedBoss.isInvisible()) {
                concealedWithoutTargetTicks++;
            } else {
                concealedWithoutTargetTicks = 0;
            }

            if (targetId != -1 && targetId != trackedBossEntityId && !KNOWN_PACK_CHIEF_IDS.contains(targetId)) {
                KNOWN_PACK_CHIEF_IDS.addAll(selectPackAroundTarget(targetId, allChiefWolves, allChiefTypesById));
            }

            boolean hidePack = trueFormId != -1
                    || (trackedBoss != null && trackedBoss.isInvisible() && concealedWithoutTargetTicks <= 25);
            if (hidePack) {
                for (Integer cid : KNOWN_PACK_CHIEF_IDS) {
                    if (cid != trueFormId) {
                        toHide.add(cid.intValue());
                    }
                }
                for (Integer cid : ACTIVE_PACK_CHIEF_IDS) {
                    if (cid != trueFormId) {
                        toHide.add(cid.intValue());
                    }
                }
                if (trackedBossEntityId != -1 && trackedBossEntityId != trueFormId) {
                    toHide.add(trackedBossEntityId);
                }
                for (Map.Entry<Integer, Integer> e : NAMEPLATE_TO_WOLF_ID.entrySet()) {
                    int wolfId = e.getValue();
                    if (wolfId != trueFormId && toHide.contains(wolfId)) {
                        toHide.add(e.getKey().intValue());
                    }
                }
                if (trueFormId != -1) {
                    toHide.remove(trueFormId);
                }
            }
            hiddenEntityIds = toHide.isEmpty() ? EMPTY_INT_SET : toHide;
            return;
        }

        concealedWithoutTargetTicks = 0;
        if (trueFormId != -1) {
            for (Integer cid : ACTIVE_PACK_CHIEF_IDS) {
                if (cid != trueFormId) {
                    toHide.add(cid.intValue());
                }
            }
            for (Map.Entry<Integer, Integer> e : tagToWolf.entrySet()) {
                int wolfId = e.getValue();
                if (wolfId != trueFormId && toHide.contains(wolfId)) {
                    toHide.add(e.getKey().intValue());
                }
            }
            toHide.remove(trueFormId);
        }

        hiddenEntityIds = toHide.isEmpty() ? EMPTY_INT_SET : toHide;
    }

    private static Set<Integer> selectPackAroundTarget(
            int targetId,
            List<Wolf> allChiefWolves,
            Map<Integer, ChiefType> allChiefTypesById) {

        Wolf targetWolf = null;
        for (Wolf w : allChiefWolves) {
            if (w.getId() == targetId) {
                targetWolf = w;
                break;
            }
        }
        if (targetWolf == null) {
            return Collections.emptySet();
        }
        Set<Integer> result = new HashSet<>();
        EnumMap<ChiefType, Wolf> byRole = new EnumMap<>(ChiefType.class);
        List<Wolf> sorted = new ArrayList<>(allChiefWolves);
        final Wolf anchorWolf = targetWolf;
        sorted.sort(Comparator.comparingDouble(w -> w.distanceToSqr(anchorWolf)));
        for (Wolf w : sorted) {
            if (Math.abs(w.getId() - targetId) <= 14 || w.distanceToSqr(anchorWolf) <= PACK_RANGE_SQ) {
                ChiefType ct = allChiefTypesById.get(w.getId());
                if (ct != null && !byRole.containsKey(ct)) {
                    byRole.put(ct, w);
                    result.add(w.getId());
                    if (byRole.size() == 4) {
                        break;
                    }
                }
            }
        }
        return result;
    }

    private record OwnerBossSelection(Wolf bossWolf, Vec3 bossTagPos, boolean confirmedMine) {
    }

    private static OwnerBossSelection selectTargetBoss(
            Minecraft mc,
            int nowTick,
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
            if (nearestTagPos != null && nearestWolf == null) {
                if (trackedBossEntityId != -1) {
                    Wolf existing = wolfById.get(trackedBossEntityId);
                    if (existing != null && !chiefWolfIds.contains(existing.getId())
                            && existing.distanceToSqr(nearestTagPos) <= 28.0 * 28.0) {
                        nearestWolf = existing;
                    }
                }
                if (nearestWolf == null) {
                    double bestInvSq = 16.0;
                    for (Wolf w : wolves) {
                        if (chiefWolfIds.contains(w.getId()) || !w.isInvisible()) {
                            continue;
                        }
                        double dSq = w.distanceToSqr(nearestTagPos);
                        if (dSq < bestInvSq) {
                            bestInvSq = dSq;
                            nearestWolf = w;
                        }
                    }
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
            if (trackedExisting == null) {
                double bestInvSq = 16.0;
                for (Wolf w : wolves) {
                    if (chiefWolfIds.contains(w.getId()) || !w.isInvisible() || OTHER_BOSS_ENTITY_IDS.containsKey(w.getId())) {
                        continue;
                    }
                    double dSq = w.distanceToSqr(ownTag.entity);
                    if (dSq < bestInvSq) {
                        bestInvSq = dSq;
                        trackedExisting = w;
                    }
                }
            }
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

        // 3. Fresh spawn window match (even if client nick prevented Spawned-by text match)
        if (spawnWindowOpensTick >= 0 && nowTick >= spawnWindowOpensTick && nowTick <= spawnWindowExpiresTick) {
            Wolf freshBest = null;
            Vec3 freshTagPos = null;
            double bestFreshScore = Double.MAX_VALUE;
            for (TagEntry bossTag : bossTags) {
                if (isNearAnyPos(bossTag.entity, otherOwnerTagPositions, 4.0)) {
                    continue;
                }
                Wolf bw = resolveWolfForTag(bossTag.entity, wolves, chiefWolfIds, false);
                if (bw == null || bw.getId() == cocoonedBossId
                        || PREEXISTING_BOSS_IDS.contains(bw.getId())
                        || OTHER_BOSS_ENTITY_IDS.containsKey(bw.getId())) {
                    continue;
                }
                double maxOriginSq = (cocoonedBossId != -1 ? 8.0 * 8.0 : 14.0 * 14.0);
                double originDistSq = spawnOriginPos != null ? bw.distanceToSqr(spawnOriginPos) : bw.distanceToSqr(mc.player);
                if (originDistSq <= maxOriginSq || bw.distanceToSqr(mc.player) <= 16.0 * 16.0) {
                    if (originDistSq < bestFreshScore) {
                        bestFreshScore = originDistSq;
                        freshBest = bw;
                        freshTagPos = new Vec3(bossTag.entity.getX(), bossTag.entity.getY(), bossTag.entity.getZ());
                    }
                }
            }
            if (freshBest != null) {
                return new OwnerBossSelection(freshBest, freshTagPos, false);
            }
        }

        // 4. Fallback: pick nearest Packmaster Soul that does NOT belong to another player
        TagEntry bestUnclaimedTag = null;
        Wolf bestUnclaimedWolf = null;
        double bestDistSq = Double.MAX_VALUE;
        for (TagEntry bossTag : bossTags) {
            if (isNearAnyPos(bossTag.entity, otherOwnerTagPositions, 4.0)) {
                continue;
            }
            Wolf bw = resolveWolfForTag(bossTag.entity, wolves, chiefWolfIds, false);
            if (bw != null && (OTHER_BOSS_ENTITY_IDS.containsKey(bw.getId()) || bw.getId() == cocoonedBossId)) {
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

    private static List<Wolf> pairActivePack(
            List<Wolf> allChiefWolves,
            Map<Integer, ChiefType> allChiefTypesById,
            List<TagEntry> chiefTags,
            List<Wolf> wolves,
            Wolf trackedBoss,
            int nextObservedBossId,
            Map<Integer, ChiefType> chiefTypeByWolfId,
            Vec3 playerPos,
            boolean forceNearest,
            long now) {

        Vec3 anchor = (lastKnownBossPos != null && now - lastBossSeenMs <= BOSS_MEMORY_TTL_MS)
                ? lastKnownBossPos
                : playerPos;

        if (trackedBossEntityId != -1) {
            int maxIdGap = trackedBossConfirmedMine ? MAX_PAIRED_CHIEF_ID_GAP : MAX_CHIEF_ID_GAP;
            int maxIdExclusive = Math.min(trackedBossEntityId + maxIdGap + 1, nextObservedBossId);
            List<Wolf> windowCandidates = new ArrayList<>();
            for (Wolf cw : allChiefWolves) {
                int id = cw.getId();
                if (id <= trackedBossEntityId || id >= maxIdExclusive) {
                    continue;
                }
                if (cw.distanceToSqr(anchor) > PACK_RANGE_SQ) {
                    continue;
                }
                windowCandidates.add(cw);
            }
            windowCandidates.sort(Comparator.comparingInt(Entity::getId));

            if (windowCandidates.size() >= 2) {
                List<Wolf> paired = extractBestPackFromWindow(windowCandidates, allChiefTypesById, trackedBossEntityId);
                if (paired.size() >= 2) {
                    for (Wolf c : paired) {
                        ChiefType ct = allChiefTypesById.get(c.getId());
                        if (ct != null) {
                            chiefTypeByWolfId.put(c.getId(), ct);
                        }
                    }
                    return paired;
                }
            }
        }

        // Spatial fallback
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
            if (chief.distanceToSqr(anchor) > PACK_RANGE_SQ) {
                continue;
            }
            chiefTypeByWolfId.putIfAbsent(chief.getId(), tag.chiefType);
            if (addedIds.add(chief.getId())) {
                result.add(chief);
            }
        }
        if (result.isEmpty() && forceNearest) {
            for (TagEntry tag : chiefTags) {
                Wolf chief = resolveWolfForTag(tag.entity, wolves, null, true);
                if (chief == null || (trackedBoss != null && chief.getId() == trackedBoss.getId())) {
                    continue;
                }
                chiefTypeByWolfId.putIfAbsent(chief.getId(), tag.chiefType);
                if (addedIds.add(chief.getId())) {
                    result.add(chief);
                }
            }
        }
        return result;
    }

    private static List<Wolf> extractBestPackFromWindow(
            List<Wolf> windowCandidates,
            Map<Integer, ChiefType> allChiefTypesById,
            int bossId) {

        if (windowCandidates.size() <= 4 && windowCandidates.get(0).getId() - bossId <= REGULAR_PACK_MAX_FIRST_GAP) {
            EnumMap<ChiefType, Wolf> byRole = new EnumMap<>(ChiefType.class);
            for (Wolf w : windowCandidates) {
                ChiefType ct = allChiefTypesById.get(w.getId());
                if (ct != null && !byRole.containsKey(ct)) {
                    byRole.put(ct, w);
                }
            }
            if (byRole.size() == windowCandidates.size()) {
                return new ArrayList<>(byRole.values());
            }
        }

        // Contiguous pack pattern: firstId + role.ordinal() * 2 (or tightest 4 distinct roles)
        Map<Integer, Wolf> byId = new HashMap<>();
        for (Wolf w : windowCandidates) {
            byId.put(w.getId(), w);
        }
        for (Wolf base : windowCandidates) {
            ChiefType baseType = allChiefTypesById.get(base.getId());
            if (baseType != ChiefType.WARRIOR) {
                continue;
            }
            int baseId = base.getId();
            List<Wolf> exactStride = new ArrayList<>(4);
            boolean allMatched = true;
            for (ChiefType role : ChiefType.values()) {
                Wolf candidate = byId.get(baseId + role.ordinal() * 2);
                if (candidate == null || allChiefTypesById.get(candidate.getId()) != role) {
                    allMatched = false;
                    break;
                }
                exactStride.add(candidate);
            }
            if (allMatched) {
                return exactStride;
            }
        }

        EnumMap<ChiefType, Wolf> firstRoles = new EnumMap<>(ChiefType.class);
        for (Wolf w : windowCandidates) {
            ChiefType ct = allChiefTypesById.get(w.getId());
            if (ct != null && !firstRoles.containsKey(ct)) {
                firstRoles.put(ct, w);
                if (firstRoles.size() == 4) {
                    break;
                }
            }
        }
        return new ArrayList<>(firstRoles.values());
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
            int nowTick,
            Vec3 playerPos,
            Wolf trackedBoss,
            List<Wolf> candidateChiefs,
            Set<Integer> chiefIdSet,
            Map<Integer, ChiefType> chiefTypeByWolfId,
            List<TagEntry> bossTags,
            List<TagEntry> ownOwnerTags,
            List<Vec3> otherOwnerTagPositions,
            List<Wolf> allWolves,
            Map<Integer, Wolf> wolfById,
            long now) {

        boolean hasOtherBosses = !OTHER_BOSS_ENTITY_IDS.isEmpty() || !otherOwnerTagPositions.isEmpty();
        if (trackedBossEntityId == -1 && hasOtherBosses && ownOwnerTags.isEmpty()) {
            return SolveResult.NONE;
        }

        // Tier 1A: Reverse check via tracked boss entity's vehicle / root vehicle
        if (trackedBoss != null && trackedBoss.isAlive() && !OTHER_BOSS_ENTITY_IDS.containsKey(trackedBoss.getId())) {
            Entity directVehicle = trackedBoss.getVehicle();
            if (directVehicle instanceof Wolf vw && vw.getId() != trackedBoss.getId() && chiefIdSet.contains(vw.getId())) {
                clearFallbackLock();
                ROUND_TRACKER.reset();
                return new SolveResult(vw.getId(), chiefTypeByWolfId.get(vw.getId()));
            }
            Entity rootVehicle = trackedBoss.getRootVehicle();
            if (rootVehicle instanceof Wolf rw && rw.getId() != trackedBoss.getId() && chiefIdSet.contains(rw.getId())) {
                clearFallbackLock();
                ROUND_TRACKER.reset();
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
            ROUND_TRACKER.reset();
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
                        ROUND_TRACKER.reset();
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
                    ROUND_TRACKER.reset();
                    return new SolveResult(best.getId(), chiefTypeByWolfId.get(best.getId()));
                }
            }
        }

        // Tier 2: Co-located invisible Wolf overlap (strictly matching trackedBoss when confirmed)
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
                ROUND_TRACKER.reset();
                return new SolveResult(matched.getId(), chiefTypeByWolfId.get(matched.getId()));
            }
        }

        // Backup Tier 3A & 3B (ws-solver style): OpeningFlight handoff & Round contact/host-drift tracking
        if (trackedBoss != null && trackedBoss.isInvisible() && !OTHER_BOSS_ENTITY_IDS.containsKey(trackedBoss.getId())) {
            Vec3 soulPos = trackedBoss.trackingPosition();
            int flightTarget = OPENING_FLIGHT.handOffTarget(nowTick, soulPos, wolfById, chiefIdSet);
            int roundTarget = ROUND_TRACKER.observe(trackedBoss, soulPos, candidateChiefs, wolfById, chiefIdSet, OPENING_FLIGHT.lockedTargetId);
            if (roundTarget != -1) {
                OPENING_FLIGHT.reset();
                clearFallbackLock();
                return new SolveResult(roundTarget, chiefTypeByWolfId.get(roundTarget));
            }
            if (flightTarget != -1) {
                clearFallbackLock();
                return new SolveResult(flightTarget, chiefTypeByWolfId.get(flightTarget));
            }
        } else {
            ROUND_TRACKER.reset();
        }

        // Backup Tier 4: Behavioral fallback ONLY when no other players' bosses are active nearby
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
            int nowTick,
            Vec3 playerPos,
            Wolf trackedBoss,
            List<Wolf> candidateChiefs,
            Set<Integer> chiefIdSet,
            Map<Integer, ChiefType> chiefTypeByWolfId,
            List<TagEntry> bossTags,
            Set<Integer> allBossWolfIds,
            List<Wolf> allWolves,
            Map<Integer, Wolf> wolfById,
            long now) {

        // Primary Tier 1A/1B/1C: Nearest Chief ridden by any non-chief Wolf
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

        // Case A: Boss is visible and no Chief is mounted yet -> follow ws-solver trueForm (dive target if diving, else Boss itself)
        if (possessedChiefIds.isEmpty() && trackedBoss != null && trackedBoss.isAlive()
                && !trackedBoss.isInvisible() && trackedBoss.getVehicle() == null) {
            ROUND_TRACKER.reset();
            int diveTarget = OPENING_FLIGHT.getActiveDiveTarget(chiefIdSet);
            if (diveTarget != -1) {
                clearFallbackLock();
                return new SolveResult(diveTarget, chiefTypeByWolfId.get(diveTarget));
            }
            clearFallbackLock();
            return new SolveResult(trackedBoss.getId(), null);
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
                ROUND_TRACKER.reset();
                return new SolveResult(nearest.getId(), chiefTypeByWolfId.get(nearest.getId()));
            }
        }

        // Case B: ws-solver RoundTracker + OpeningFlight handoff (fast dive/contact tracking on invisible boss)
        if (trackedBoss != null && trackedBoss.isInvisible()) {
            Vec3 soulPos = trackedBoss.trackingPosition();
            int flightTarget = OPENING_FLIGHT.handOffTarget(nowTick, soulPos, wolfById, chiefIdSet);
            int roundTarget = ROUND_TRACKER.observe(trackedBoss, soulPos, candidateChiefs, wolfById, chiefIdSet, OPENING_FLIGHT.lockedTargetId);
            if (roundTarget != -1) {
                OPENING_FLIGHT.reset();
                clearFallbackLock();
                return new SolveResult(roundTarget, chiefTypeByWolfId.get(roundTarget));
            }
            if (flightTarget != -1) {
                clearFallbackLock();
                return new SolveResult(flightTarget, chiefTypeByWolfId.get(flightTarget));
            }
        } else {
            ROUND_TRACKER.reset();
        }

        // Primary Tier 1D: Nearest Chief with Packmaster Soul tag over it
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
            ROUND_TRACKER.reset();
            return new SolveResult(nearestTagChief.getId(), chiefTypeByWolfId.get(nearestTagChief.getId()));
        }

        // Primary Tier 2: Nearest Chief co-located with an invisible Wolf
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
            ROUND_TRACKER.reset();
            return new SolveResult(nearestInvChief.getId(), chiefTypeByWolfId.get(nearestInvChief.getId()));
        }

        // Backup Tier 4: Behavioral fallback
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

    private static boolean nearHost(Vec3 soulPos, Wolf host, double maxHoriz, double maxVert) {
        if (soulPos == null || host == null || !host.isAlive() || host.isInvisible()) {
            return false;
        }
        if (Math.abs(host.getY() - soulPos.y) > maxVert) {
            return false;
        }
        double dx = host.getX() - soulPos.x;
        double dz = host.getZ() - soulPos.z;
        return dx * dx + dz * dz <= maxHoriz * maxHoriz;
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

    private static Wolf resolveWolfForNameplate(Entity tagEntity, List<Wolf> wolves) {
        if (tagEntity == null) {
            return null;
        }
        Entity vehicle = tagEntity.getVehicle();
        if (vehicle instanceof Wolf vw && vw.isAlive()) {
            return vw;
        }
        Entity root = tagEntity.getRootVehicle();
        if (root instanceof Wolf rw && rw.isAlive()) {
            return rw;
        }

        Wolf best = null;
        double bestScore = Double.MAX_VALUE;
        double secondScore = Double.MAX_VALUE;
        for (Wolf wolf : wolves) {
            double dx = wolf.getX() - tagEntity.getX();
            double dz = wolf.getZ() - tagEntity.getZ();
            double horizSq = dx * dx + dz * dz;
            double dy = tagEntity.getY() - wolf.getY();
            if (horizSq <= 0.64 && dy >= -0.35 && dy <= 3.2) {
                if (tagEntity.getId() == wolf.getId() + 1) {
                    return wolf;
                }
                double score = horizSq + Math.abs(dy - wolf.getBbHeight()) * 0.03;
                if (score < bestScore) {
                    secondScore = bestScore;
                    bestScore = score;
                    best = wolf;
                } else if (score < secondScore) {
                    secondScore = score;
                }
            }
        }
        if (best != null && (secondScore == Double.MAX_VALUE || secondScore - bestScore >= 0.05)) {
            return best;
        }
        return null;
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
                if (tagEntity.getId() == wolf.getId() + 1) {
                    return wolf;
                }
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

    private static boolean isBossTagText(String lower) {
        return lower.contains("packmaster soul") || lower.contains("sven packmaster v");
    }

    private static ChiefType classifyChiefTag(String lower) {
        if (lower.contains("pup")) {
            return null;
        }
        if (lower.contains("warrior wolf") || (lower.contains("chief") && lower.contains("warrior"))) {
            return ChiefType.WARRIOR;
        }
        if (lower.contains("ranger wolf") || (lower.contains("chief") && lower.contains("ranger"))) {
            return ChiefType.RANGER;
        }
        if (lower.contains("howling wolf") || (lower.contains("chief") && lower.contains("howling"))) {
            return ChiefType.HOWLING;
        }
        if (lower.contains("explosive wolf") || (lower.contains("chief") && lower.contains("explosive"))) {
            return ChiefType.EXPLOSIVE;
        }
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

    private static void retireFight(int nowTick) {
        if (trackedBossEntityId != -1) {
            recentEndedBossId = trackedBossEntityId;
            recentEndedAtTick = nowTick;
        }
        boolean forceNearest = ModConfig.getInstance().t5WolfForceNearestBoss;
        if (forceNearest) {
            Set<Integer> wrongs = new HashSet<>(KNOWN_PACK_CHIEF_IDS);
            wrongs.addAll(ACTIVE_PACK_CHIEF_IDS);
            if (trackedBossEntityId != -1) {
                wrongs.add(trackedBossEntityId);
            }
            if (!wrongs.isEmpty()) {
                FINISHED_WRONG_IDS.clear();
                FINISHED_WRONG_IDS.addAll(wrongs);
                for (Map.Entry<Integer, Integer> e : NAMEPLATE_TO_WOLF_ID.entrySet()) {
                    if (wrongs.contains(e.getValue())) {
                        FINISHED_WRONG_IDS.add(e.getKey());
                    }
                }
                finishedUntilTick = nowTick + FINISHED_WRONG_TTL_TICKS;
                hiddenEntityIds = new IntOpenHashSet(FINISHED_WRONG_IDS);
            }
        } else if (!ACTIVE_PACK_CHIEF_IDS.isEmpty()) {
            FINISHED_WRONG_IDS.clear();
            FINISHED_WRONG_IDS.addAll(ACTIVE_PACK_CHIEF_IDS);
            for (Map.Entry<Integer, Integer> e : LAST_TAG_TO_WOLF.entrySet()) {
                if (ACTIVE_PACK_CHIEF_IDS.contains(e.getValue())) {
                    FINISHED_WRONG_IDS.add(e.getKey());
                }
            }
            finishedUntilTick = nowTick + FINISHED_WRONG_TTL_TICKS;
            hiddenEntityIds = new IntOpenHashSet(FINISHED_WRONG_IDS);
        }
        clearActiveFightState();
        refreshFastRenderFlags(ModConfig.getInstance());
    }

    private static void clearActiveFightState() {
        highlightedEntityId = -1;
        activeTrueFormEntityId = -1;
        trackedBossEntityId = -1;
        trackedBossConfirmedMine = false;
        lastKnownBossPos = null;
        lastBossSeenMs = 0L;
        possessHintUntilMs = 0L;
        vulnerableHintUntilMs = 0L;
        concealedWithoutTargetTicks = 0;
        ACTIVE_PACK_CHIEF_IDS.clear();
        KNOWN_PACK_CHIEF_IDS.clear();
        OPENING_FLIGHT.reset();
        ROUND_TRACKER.reset();
        CHIEF_MOTION.clear();
        clearFallbackLock();
    }

    private static void clearFallbackLock() {
        fallbackLockedChiefId = -1;
        fallbackLockedChiefType = null;
    }

    private static void resetAllState() {
        clearActiveFightState();
        solverActiveFlag = false;
        highlightActiveFlag = false;
        hideActiveFlag = false;
        hasNearbyWolves = false;
        hiddenEntityIds = EMPTY_INT_SET;
        PASSENGER_CACHE.clear();
        OTHER_BOSS_ENTITY_IDS.clear();
        LAST_OBSERVED_BOSS_IDS.clear();
        PREEXISTING_BOSS_IDS.clear();
        LAST_TAG_TO_WOLF.clear();
        NAMEPLATE_TO_WOLF_ID.clear();
        FINISHED_WRONG_IDS.clear();
        finishedUntilTick = -1;
        spawnWindowOpensTick = -1;
        spawnWindowExpiresTick = -1;
        spawnOriginPos = null;
        cocoonedBossId = -1;
        cocoonCompletionPending = false;
        recentEndedBossId = -1;
        recentEndedAtTick = -1;
    }
}
