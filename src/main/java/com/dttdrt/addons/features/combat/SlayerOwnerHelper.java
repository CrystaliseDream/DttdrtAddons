package com.dttdrt.addons.features.combat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ArmorStand;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared Slayer boss ownership helper immune to client-side custom name / cosmetic mods
 * (SBO, NoammAddons, DttdrtAddons CustomNameFeature) because it reads raw entity memory text
 * and compares strictly against mc.getUser().getName(), GameProfile.name(), and captured
 * Hypixel /nick chat messages.
 */
public final class SlayerOwnerHelper {

    public static final double FORCE_NEAREST_RADIUS = 20.0;
    public static final double FORCE_NEAREST_RADIUS_SQ = FORCE_NEAREST_RADIUS * FORCE_NEAREST_RADIUS;

    private static final Pattern FORMATTING_CODE = Pattern.compile("\u00A7[0-9a-fk-orA-FK-OR]");
    private static final Pattern POSSESSIVE_OWNER = Pattern.compile("(?i)([A-Za-z0-9_]{1,16})'s?\\s+slayer\\s+boss");
    private static final Pattern SPAWNED_BY_OWNER = Pattern.compile("(?i)spawned\\s+by:\\s*(.+)");
    private static final Pattern USERNAME_TOKEN = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final Pattern NICK_SET_CHAT = Pattern.compile("(?i)you\\s+are\\s+now\\s+nicked\\s+as\\s+([A-Za-z0-9_]{1,16})!?");
    private static final Pattern NICK_RESET_CHAT = Pattern.compile("(?i)your\\s+nick\\s+has\\s+been\\s+reset!?");
    private static final Pattern MAX_HP_SLASH_PATTERN = Pattern.compile("/\\s*([0-9]+(?:\\.[0-9]+)?)\\s*([kKmMbB]?)\\s*\u2764");

    private static volatile String activeServerNick = null;

    public enum OwnerMatch {
        OWN,
        OTHER,
        NONE
    }

    private record PairCandidate(int mobIdx, int standIdx, double score) {}

    private SlayerOwnerHelper() {
    }

    public static void onChatMessage(String rawMsg) {
        if (rawMsg == null || rawMsg.isEmpty()) {
            return;
        }
        String clean = stripFormatting(rawMsg).trim();
        if (clean.isEmpty()) {
            return;
        }
        if (NICK_RESET_CHAT.matcher(clean).find()) {
            activeServerNick = null;
            return;
        }
        Matcher m = NICK_SET_CHAT.matcher(clean);
        if (m.find()) {
            activeServerNick = m.group(1).toLowerCase(Locale.ROOT);
        }
    }

    public static void onServerLogin() {
        activeServerNick = null;
    }

    public static String stripFormatting(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return FORMATTING_CODE.matcher(s).replaceAll("");
    }

    public static Set<String> getSelfNames(Minecraft mc) {
        Set<String> names = new HashSet<>();
        if (mc != null && mc.getUser() != null) {
            addIfValidUsername(names, mc.getUser().getName());
        }
        if (mc != null && mc.player != null && mc.player.getGameProfile() != null) {
            addIfValidUsername(names, mc.player.getGameProfile().name());
        }
        addIfValidUsername(names, activeServerNick);
        return names;
    }

    private static void addIfValidUsername(Set<String> out, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String lower = stripFormatting(raw).trim().toLowerCase(Locale.ROOT);
        if (!lower.isEmpty() && USERNAME_TOKEN.matcher(lower).matches()) {
            out.add(lower);
        }
    }

    public static boolean isOwnerStandText(String clean) {
        if (clean == null || clean.isEmpty()) {
            return false;
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        if (lower.contains("spawned by:")) {
            return true;
        }
        return POSSESSIVE_OWNER.matcher(clean).find();
    }

    public static String extractOwnerName(String clean) {
        if (clean == null || clean.isEmpty()) {
            return null;
        }
        Matcher possessive = POSSESSIVE_OWNER.matcher(clean);
        if (possessive.find()) {
            return possessive.group(1).toLowerCase(Locale.ROOT);
        }
        Matcher spawned = SPAWNED_BY_OWNER.matcher(clean);
        if (spawned.find()) {
            String after = spawned.group(1);
            Matcher token = USERNAME_TOKEN.matcher(after);
            String last = null;
            while (token.find()) {
                last = token.group();
            }
            return last != null ? last.toLowerCase(Locale.ROOT) : null;
        }
        return null;
    }

    public static OwnerMatch classifyOwnerStand(String clean, Set<String> selfNames) {
        String owner = extractOwnerName(clean);
        if (owner == null) {
            return OwnerMatch.NONE;
        }
        return (selfNames != null && selfNames.contains(owner)) ? OwnerMatch.OWN : OwnerMatch.OTHER;
    }

    public static String getEntityTypePath(Entity entity) {
        if (entity == null) {
            return "";
        }
        Identifier key = EntityType.getKey(entity.getType());
        return key != null ? key.getPath() : "";
    }

    /**
     * Resolves the direct nametag ArmorStand spawned right after the mob in Hypixel's
     * entity ID order (mobId + 1..4), skipping stacked LivingEntity parts (e.g., T5 spider).
     */
    public static ArmorStand resolveDirectNameStand(ClientLevel level, Entity mob) {
        if (level == null || mob == null || mob.isRemoved()) {
            return null;
        }
        int baseId = mob.getId();
        for (int offset = 1; offset <= 4; offset++) {
            Entity next = level.getEntity(baseId + offset);
            if (next == null) {
                break;
            }
            if (next instanceof ArmorStand stand) {
                if (stand.isRemoved() || !stand.hasCustomName() || stand.getCustomName() == null) {
                    continue;
                }
                String clean = stripFormatting(stand.getCustomName().getString()).trim();
                if (clean.isEmpty() || isOwnerStandText(clean)) {
                    continue;
                }
                double horiz = Math.hypot(stand.getX() - mob.getX(), stand.getZ() - mob.getZ());
                double dy = Math.abs(stand.getY() - mob.getY());
                if (horiz <= 2.5 && dy <= 5.5) {
                    return stand;
                }
                return null;
            }
            if (next instanceof LivingEntity) {
                continue;
            }
            break;
        }
        return null;
    }

    /**
     * Finds a linked ArmorStand directly following an anchor entity (typically nameStand.id + 1..3)
     * whose stripped custom name satisfies the given matcher.
     */
    public static ArmorStand findLinkedStandByIdOffset(ClientLevel level, Entity anchor,
                                                       int maxOffset, Predicate<String> matcher) {
        if (level == null || anchor == null || anchor.isRemoved() || matcher == null) {
            return null;
        }
        int baseId = anchor.getId();
        for (int offset = 1; offset <= maxOffset; offset++) {
            Entity next = level.getEntity(baseId + offset);
            if (!(next instanceof ArmorStand stand)) {
                continue;
            }
            if (stand.isRemoved() || !stand.hasCustomName() || stand.getCustomName() == null) {
                continue;
            }
            double horiz = Math.hypot(stand.getX() - anchor.getX(), stand.getZ() - anchor.getZ());
            double dy = Math.abs(stand.getY() - anchor.getY());
            if (horiz > 2.5 || dy > 4.0) {
                continue;
            }
            String clean = stripFormatting(stand.getCustomName().getString()).trim();
            if (!clean.isEmpty() && matcher.test(clean)) {
                return stand;
            }
        }
        return null;
    }

    public static double parseMaxHealthFromName(String clean) {
        if (clean == null || clean.isEmpty()) {
            return -1.0;
        }
        Matcher m = MAX_HP_SLASH_PATTERN.matcher(clean);
        if (!m.find()) {
            return -1.0;
        }
        double val;
        try {
            val = Double.parseDouble(m.group(1));
        } catch (NumberFormatException ignored) {
            return -1.0;
        }
        String suffix = m.group(2);
        if (suffix != null && !suffix.isEmpty()) {
            char c = Character.toLowerCase(suffix.charAt(0));
            if (c == 'k') val *= 1_000.0;
            else if (c == 'm') val *= 1_000_000.0;
            else if (c == 'b') val *= 1_000_000_000.0;
        }
        return val > 0.0 ? val : -1.0;
    }

    /**
     * Checks whether a mob's max health attribute is compatible with the "/max❤" suffix
     * parsed from a nametag ArmorStand. Returns true when either value is unavailable/small
     * (e.g., hits-shield nametags or vanilla-clamped health).
     */
    public static boolean isHealthCompatible(Entity mob, String standCleanText) {
        if (!(mob instanceof LivingEntity living)) {
            return true;
        }
        double mobMaxHp = living.getMaxHealth();
        double standMaxHp = parseMaxHealthFromName(standCleanText);
        if (mobMaxHp <= 1024.0 || standMaxHp <= 1024.0) {
            return true;
        }
        double ratio = Math.max(mobMaxHp, standMaxHp) / Math.min(mobMaxHp, standMaxHp);
        return ratio <= 1.35;
    }

    /**
     * Spatial fallback matcher for name stands that rejects health-incompatible pairs
     * and strongly prefers exact max-health matches.
     */
    public static int[] matchNameStandsToMobs(List<? extends Entity> mobs, List<ArmorStand> stands,
                                              double maxHoriz, double minDy, double maxDy) {
        int[] result = new int[mobs.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = -1;
        }
        if (mobs.isEmpty() || stands.isEmpty()) {
            return result;
        }

        List<String> standTexts = new ArrayList<>(stands.size());
        double[] standMaxHps = new double[stands.size()];
        for (int si = 0; si < stands.size(); si++) {
            ArmorStand st = stands.get(si);
            String clean = (st != null && st.getCustomName() != null)
                    ? stripFormatting(st.getCustomName().getString()).trim() : "";
            standTexts.add(clean);
            standMaxHps[si] = parseMaxHealthFromName(clean);
        }

        List<PairCandidate> pairs = new ArrayList<>();
        for (int mi = 0; mi < mobs.size(); mi++) {
            Entity mob = mobs.get(mi);
            double mobMaxHp = (mob instanceof LivingEntity living) ? living.getMaxHealth() : -1.0;
            double mx = mob.getX();
            double my = mob.getY();
            double mz = mob.getZ();
            int mid = mob.getId();
            for (int si = 0; si < stands.size(); si++) {
                ArmorStand st = stands.get(si);
                if (st == null) continue;
                if (!isHealthCompatible(mob, standTexts.get(si))) continue;

                double dx = st.getX() - mx;
                double dz = st.getZ() - mz;
                double horiz = Math.hypot(dx, dz);
                if (horiz > maxHoriz) continue;
                double dy = st.getY() - my;
                if (dy < minDy || dy > maxDy) continue;

                int idDiff = st.getId() - mid;
                double idPenalty = (idDiff >= 1 && idDiff <= 10)
                        ? (idDiff * 0.25)
                        : (25.0 + Math.min(50.0, Math.abs(idDiff) * 0.1));
                double hpBonus = 0.0;
                double standMaxHp = standMaxHps[si];
                if (mobMaxHp > 1024.0 && standMaxHp > 1024.0) {
                    double ratio = Math.max(mobMaxHp, standMaxHp) / Math.min(mobMaxHp, standMaxHp);
                    if (ratio <= 1.15) {
                        hpBonus = -15.0;
                    }
                }
                double score = horiz * 10.0 + Math.abs(dy - 2.0) * 1.5 + idPenalty + hpBonus;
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

    public static int[] matchStandsToMobs(List<? extends Entity> mobs, List<ArmorStand> stands,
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
                ArmorStand st = stands.get(si);
                double dx = st.getX() - mx;
                double dz = st.getZ() - mz;
                double horiz = Math.hypot(dx, dz);
                if (horiz > maxHoriz) continue;
                double dy = st.getY() - my;
                if (dy < minDy || dy > maxDy) continue;

                int idDiff = st.getId() - mid;
                double idPenalty = (idDiff >= 1 && idDiff <= 10)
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
}
