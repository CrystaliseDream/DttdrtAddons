package com.dttdrt.addons.features.toolbox;

import com.dttdrt.addons.audio.OsuSoundEngine;
import com.dttdrt.addons.core.auth.WhitelistManager;
import com.dttdrt.addons.core.config.ModConfig;
import com.dttdrt.addons.core.feature.Feature;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Random;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Plays configurable custom sound banks on Hypixel SkyBlock item deletion (Archfiend Helmet / Dice)
 * and rare drop chat announcements. Supports auto-discovered .ogg and .wav assets split by directory.
 */
public class SifengSoundFeature implements Feature {

    private static final String MOD_ID = "dttdrtaddons";

    private static final String DELETE_ASSET_DIR = "assets/dttdrtaddons/sounds/sifeng/delete";
    private static final String[] DELETE_FALLBACK_SAMPLES = new String[]{
            "/" + DELETE_ASSET_DIR + "/siren1.ogg",
            "/" + DELETE_ASSET_DIR + "/siren2.ogg",
            "/" + DELETE_ASSET_DIR + "/siren3.ogg",
            "/" + DELETE_ASSET_DIR + "/siren4.ogg",
            "/" + DELETE_ASSET_DIR + "/siren5.ogg",
            "/" + DELETE_ASSET_DIR + "/siren6.ogg",
            "/" + DELETE_ASSET_DIR + "/siren7.ogg"
    };

    private static final String RARE_DROP_ASSET_DIR = "assets/dttdrtaddons/sounds/sifeng/rare_drop";
    private static final String[] RARE_DROP_FALLBACK_SAMPLES = new String[]{
            "/" + RARE_DROP_ASSET_DIR + "/iceiceice.ogg",
            "/" + RARE_DROP_ASSET_DIR + "/nailonglaugh.ogg"
    };

    // Optional client-side chat timestamp prefix added by other mods (e.g. "[17:10:13] ")
    private static final Pattern LEADING_TIMESTAMP = Pattern.compile("^\\[\\d{2}:\\d{2}:\\d{2}\\]\\s+");

    // Anchored to start of stripped system message so Party / Guild / player chat copies do not trigger
    private static final Pattern DELETE_PATTERN = Pattern.compile(
            "^WOMP WOMP!\\s+You just DELETED\\s+(?:a|an)\\s+.+!$",
            Pattern.CASE_INSENSITIVE
    );

    // Case-sensitive tier prefix to match Hypixel SkyBlock drop banners cleanly
    private static final Pattern RARE_DROP_PATTERN = Pattern.compile(
            "^(?:RARE|VERY RARE|CRAZY RARE|INSANE)\\s+DROP!\\s+\\S.*$"
    );

    // Anchored JACKPOT double-drop notification (Archfiend Helmet / Dice)
    private static final Pattern JACKPOT_PATTERN = Pattern.compile(
            "^JACKPOT!\\s+You just DOUBLED(?:\\s+.*)?$",
            Pattern.CASE_INSENSITIVE
    );

    private static final SoundBank DELETE_BANK = new SoundBank(DELETE_ASSET_DIR, DELETE_FALLBACK_SAMPLES);
    private static final SoundBank RARE_DROP_BANK = new SoundBank(RARE_DROP_ASSET_DIR, RARE_DROP_FALLBACK_SAMPLES);
    private static final Random RNG = new Random();

    @Override
    public String getId() {
        return "sifeng_sound";
    }

    @Override
    public String getName() {
        return "Sifeng Sound";
    }

    @Override
    public String getCategory() {
        return "Toolbox";
    }

    @Override
    public boolean isEnabled() {
        ModConfig cfg = ModConfig.getInstance();
        return cfg.archfiendLaughEnabled || cfg.sifengRareDropSoundEnabled;
    }

    @Override
    public void setEnabled(boolean enabled) {
        ModConfig cfg = ModConfig.getInstance();
        cfg.archfiendLaughEnabled = enabled;
        cfg.sifengRareDropSoundEnabled = enabled;
        ModConfig.save();
    }

    @Override
    public void init() {
    }

    @Override
    public void clientTick(Minecraft client) {
    }

    public static void onChatMessage(String rawMsg) {
        if (rawMsg == null || rawMsg.isEmpty() || !WhitelistManager.isAuthorized()) return;
        ModConfig cfg = ModConfig.getInstance();
        if (!cfg.archfiendLaughEnabled && !cfg.sifengRareDropSoundEnabled) {
            return;
        }

        String stripped = ChatFormatting.stripFormatting(rawMsg);
        if (stripped == null) return;
        String clean = stripped.replace('\r', ' ').replace('\n', ' ').trim();
        clean = LEADING_TIMESTAMP.matcher(clean).replaceFirst("").trim();
        if (clean.isEmpty()) return;

        if (cfg.archfiendLaughEnabled && DELETE_PATTERN.matcher(clean).matches()) {
            playFromBank(DELETE_BANK, cfg.archfiendLaughVolume);
            return;
        }

        if (cfg.sifengRareDropSoundEnabled
                && (RARE_DROP_PATTERN.matcher(clean).matches() || JACKPOT_PATTERN.matcher(clean).matches())) {
            playFromBank(RARE_DROP_BANK, cfg.archfiendLaughVolume);
        }
    }

    private static void playFromBank(SoundBank bank, int volumePercent) {
        int volPct = Math.max(0, Math.min(500, volumePercent));
        // 50% slider equals 1.0x native file volume; 500% equals 10.0x software PCM boost
        float linearGain = volPct / 50.0f;
        if (linearGain <= 0.005f || OsuSoundEngine.isCustomSamplePlaying()) return;

        String sample = bank.pickNext();
        if (sample != null) {
            OsuSoundEngine.playCustomSample(sample, linearGain);
        }
    }

    private static final class SoundBank {
        private final String assetDir;
        private final String[] fallbackSamples;
        private List<String> samples;
        private int lastPlayedIndex = -1;

        private SoundBank(String assetDir, String[] fallbackSamples) {
            this.assetDir = assetDir;
            this.fallbackSamples = fallbackSamples;
        }

        private synchronized String pickNext() {
            List<String> list = getOrDiscoverSamples();
            int size = list.size();
            if (size == 0) return null;
            if (size == 1) {
                lastPlayedIndex = 0;
                return list.get(0);
            }
            int idx = RNG.nextInt(size);
            if (idx == lastPlayedIndex) {
                idx = (idx + 1 + RNG.nextInt(size - 1)) % size;
            }
            lastPlayedIndex = idx;
            return list.get(idx);
        }

        private List<String> getOrDiscoverSamples() {
            if (samples != null) {
                return samples;
            }
            List<String> discovered = discoverFromModContainer(assetDir);
            if (discovered.isEmpty()) {
                discovered = discoverFromCodeSourceJar(assetDir);
            }
            if (discovered.isEmpty()) {
                discovered = new ArrayList<>(fallbackSamples.length);
                Collections.addAll(discovered, fallbackSamples);
            }
            samples = Collections.unmodifiableList(discovered);
            return samples;
        }

        private static List<String> discoverFromModContainer(String assetDir) {
            List<String> result = new ArrayList<>();
            try {
                Optional<ModContainer> modOpt = FabricLoader.getInstance().getModContainer(MOD_ID);
                if (modOpt.isEmpty()) return result;
                Optional<Path> dirOpt = modOpt.get().findPath(assetDir);
                if (dirOpt.isEmpty()) return result;
                Path dir = dirOpt.get();
                if (!Files.isDirectory(dir)) return result;

                try (Stream<Path> stream = Files.list(dir)) {
                    stream.filter(Files::isRegularFile).forEach(path -> {
                        String fileName = path.getFileName() != null ? path.getFileName().toString() : "";
                        if (isSupportedAudioFile(fileName)) {
                            result.add("/" + assetDir + "/" + fileName);
                        }
                    });
                }
                Collections.sort(result);
            } catch (Throwable ignored) {
                result.clear();
            }
            return result;
        }

        private static List<String> discoverFromCodeSourceJar(String assetDir) {
            List<String> result = new ArrayList<>();
            try {
                CodeSource cs = SifengSoundFeature.class.getProtectionDomain().getCodeSource();
                if (cs == null || cs.getLocation() == null) return result;
                URI uri = cs.getLocation().toURI();
                Path codePath = Path.of(uri);
                if (!Files.isRegularFile(codePath)) return result;

                String prefix = assetDir + "/";
                try (JarFile jar = new JarFile(codePath.toFile())) {
                    Enumeration<JarEntry> entries = jar.entries();
                    while (entries.hasMoreElements()) {
                        JarEntry entry = entries.nextElement();
                        if (entry.isDirectory()) continue;
                        String name = entry.getName();
                        if (!name.startsWith(prefix)) continue;
                        if (name.indexOf('/', prefix.length()) >= 0) continue;
                        if (isSupportedAudioFile(name)) {
                            result.add("/" + name);
                        }
                    }
                }
                Collections.sort(result);
            } catch (Throwable ignored) {
                result.clear();
            }
            return result;
        }

        private static boolean isSupportedAudioFile(String name) {
            if (name == null) return false;
            String lower = name.toLowerCase(Locale.ROOT);
            return lower.endsWith(".ogg") || lower.endsWith(".wav");
        }
    }
}
