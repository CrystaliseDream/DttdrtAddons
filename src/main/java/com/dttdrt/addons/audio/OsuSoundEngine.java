package com.dttdrt.addons.audio;

import com.dttdrt.addons.core.config.ModConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.sounds.JOrbisAudioStream;
import net.minecraft.sounds.SoundSource;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.ALC10;

import javax.sound.sampled.AudioFormat;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Low-latency OpenAL hardware mixer reproducing authentic osu!lazer UI & Keyboard sound effects.
 * - Reads bundled 44.1kHz mono 16-bit PCM WAV resources directly from mod assets.
 * - Reuses Minecraft's active OpenAL context cleanly (auto-rebuilds AL buffers on F3+T or device swap).
 * - Matches osu!lazer's exact hover debounce (45ms), OsuSliderBar pitch curve + min/max low-pitch thump,
 *   random key-press-1..4 / caps feedback, and left stereo panning on settings PopIn / PopOut.
 * - Can be toggled instantly via ModConfig.uiSoundsEnabled (Custom -> Display -> UI Sound Effects).
 */
public final class OsuSoundEngine {

    private static final String ASSET_PREFIX = "/assets/dttdrtaddons/sounds/osu/";
    private static final String[] ALL_SAMPLES = new String[]{
            "settings_pop_in.wav",
            "overlay_pop_out.wav",
            "button_sidebar_hover.wav",
            "button_sidebar_select.wav",
            "button_hover.wav",
            "button_select.wav",
            "default_hover.wav",
            "default_select.wav",
            "check_on.wav",
            "check_off.wav",
            "notch_tick.wav",
            "dropdown_open.wav",
            "dropdown_close.wav",
            "key_press_1.wav",
            "key_press_2.wav",
            "key_press_3.wav",
            "key_press_4.wav",
            "key_caps.wav",
            "key_delete.wav",
            "key_confirm.wav",
            "key_invalid.wav",
            "select_all.wav"
    };

    private record PcmSample(ByteBuffer data, int alFormat, int sampleRate) {}

    private static final Map<String, PcmSample> DECODED_SAMPLES = new HashMap<>();
    private static final Map<String, Integer> AL_BUFFERS = new HashMap<>();
    private static final Map<String, PcmSample> CUSTOM_DECODED_SAMPLES = new HashMap<>();
    private static final Map<String, Integer> CUSTOM_AL_BUFFERS = new HashMap<>();
    private static final Map<String, Integer> CUSTOM_BOOSTED_AL_BUFFERS = new HashMap<>();
    private static final int MAX_BOOSTED_BUFFERS = 32;
    private static final int SOURCE_POOL_SIZE = 16;
    private static int[] sourcePool;
    private static int sourceCursor = 0;
    private static int activeCustomSource = 0;

    private static boolean samplesDecoded = false;
    private static long activeAlcContext = 0L;

    private static final Random RNG = new Random();
    private static long lastHoverMs = 0L;
    private static long lastSliderMs = 0L;
    private static int lastSliderTickBucket = -1;
    private static long lastKeyMs = 0L;

    private OsuSoundEngine() {}

    public static void playPopIn() {
        play("settings_pop_in.wav", 0.62f, 1.0f, -0.22f);
    }

    public static void playPopOut() {
        play("overlay_pop_out.wav", 0.56f, 1.0f, -0.22f);
    }

    public static void playSidebarHover() {
        long now = System.currentTimeMillis();
        if (now - lastHoverMs < 45L) return;
        lastHoverMs = now;
        play("button_sidebar_hover.wav", 0.55f, randomPitch(0.02f), -0.25f);
    }

    public static void playSidebarSelect() {
        play("button_sidebar_select.wav", 0.66f, randomPitch(0.01f), -0.25f);
    }

    public static void playButtonHover() {
        long now = System.currentTimeMillis();
        if (now - lastHoverMs < 45L) return;
        lastHoverMs = now;
        play("button_hover.wav", 0.48f, randomPitch(0.02f), 0.0f);
    }

    public static void playButtonSelect() {
        play("button_select.wav", 0.65f, randomPitch(0.01f), 0.0f);
    }

    public static void playDefaultHover() {
        long now = System.currentTimeMillis();
        if (now - lastHoverMs < 45L) return;
        lastHoverMs = now;
        play("default_hover.wav", 0.44f, randomPitch(0.02f), 0.0f);
    }

    public static void playDefaultSelect() {
        play("default_select.wav", 0.60f, randomPitch(0.01f), 0.0f);
    }

    public static void playToggle(boolean checked) {
        play(checked ? "check_on.wav" : "check_off.wav", 0.68f, randomPitch(0.01f), 0.0f);
    }

    public static void playSliderTick(double normalizedValue) {
        long now = System.currentTimeMillis();
        if (now - lastSliderMs <= 30L) return;
        double clamped = Math.max(0.0, Math.min(1.0, normalizedValue));
        int bucket = (int) Math.round(clamped * 200.0);
        if (bucket == lastSliderTickBucket) return;

        lastSliderMs = now;
        lastSliderTickBucket = bucket;

        // Exact OsuSliderBar.cs frequency formula (pitch climbs 0.99 -> 1.19, drops -0.50 at endpoints)
        float pitch = 0.99f + RNG.nextFloat() * 0.02f + (float) clamped * 0.20f;
        if (clamped <= 0.002 || clamped >= 0.998) {
            pitch -= 0.50f;
        }
        play("notch_tick.wav", 0.55f, Math.max(0.45f, pitch), 0.0f);
    }

    public static void resetSliderTickState() {
        lastSliderTickBucket = -1;
    }

    public static void playDropdownOpen() {
        play("dropdown_open.wav", 0.60f, 1.0f, 0.15f);
    }

    public static void playDropdownClose() {
        play("dropdown_close.wav", 0.56f, 1.0f, 0.15f);
    }

    public static void playKeyAdd(char ch) {
        long now = System.currentTimeMillis();
        if (now - lastKeyMs < 15L) return;
        lastKeyMs = now;
        if (Character.isUpperCase(ch)) {
            play("key_caps.wav", 0.58f, randomPitch(0.02f), 0.0f);
        } else {
            int idx = 1 + RNG.nextInt(4);
            play("key_press_" + idx + ".wav", 0.52f, randomPitch(0.02f), 0.0f);
        }
    }

    public static void playKeyDelete() {
        long now = System.currentTimeMillis();
        if (now - lastKeyMs < 15L) return;
        lastKeyMs = now;
        play("key_delete.wav", 0.56f, randomPitch(0.015f), 0.0f);
    }

    public static void playKeyConfirm() {
        play("key_confirm.wav", 0.62f, 1.0f, 0.0f);
    }

    public static void playKeySelectAll() {
        play("select_all.wav", 0.56f, 1.0f, 0.0f);
    }

    public static void playKeyInvalid() {
        long now = System.currentTimeMillis();
        if (now - lastKeyMs < 35L) return;
        lastKeyMs = now;
        play("key_invalid.wav", 0.55f, 1.0f, 0.0f);
    }

    private static float randomPitch(float variation) {
        return 1.0f - variation + RNG.nextFloat() * (variation * 2.0f);
    }

    private static void play(String sampleName, float baseGain, float pitch, float stereoPan) {
        if (!ModConfig.getInstance().uiSoundsEnabled) return;
        try {
            long ctx = ALC10.alcGetCurrentContext();
            if (ctx == 0L) return;

            ensureDecoded();
            if (ctx != activeAlcContext || sourcePool == null) {
                rebuildOpenAlObjects(ctx);
            }

            Integer bufId = AL_BUFFERS.get(sampleName);
            if (bufId == null || bufId <= 0 || sourcePool == null) return;

            float masterVol = 1.0f;
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                masterVol = Math.max(0.0f, Math.min(1.0f, mc.options.getFinalSoundSourceVolume(SoundSource.MASTER)));
            }
            float gain = baseGain * masterVol;
            if (gain <= 0.005f) return;

            int src = acquireSource();
            if (src <= 0) return;

            AL10.alSourceStop(src);
            AL10.alSourcei(src, AL10.AL_BUFFER, bufId);
            AL10.alSourcef(src, AL10.AL_PITCH, pitch);
            AL10.alSourcef(src, AL10.AL_GAIN, gain);
            AL10.alSource3f(src, AL10.AL_POSITION, stereoPan, 0.0f, -0.5f);
            AL10.alSourcePlay(src);
        } catch (Throwable ignored) {}
    }

    /**
     * Returns true if a custom Sifeng Sound sample is still playing on the active OpenAL context.
     */
    public static synchronized boolean isCustomSamplePlaying() {
        long ctx = ALC10.alcGetCurrentContext();
        if (ctx == 0L || ctx != activeAlcContext || sourcePool == null) {
            return false;
        }
        return isActiveCustomSourcePlaying();
    }

    private static boolean isActiveCustomSourcePlaying() {
        return activeCustomSource > 0
                && AL10.alGetSourcei(activeCustomSource, AL10.AL_SOURCE_STATE) == AL10.AL_PLAYING;
    }

    /**
     * Plays a custom bundled WAV or OGG Vorbis resource independent of the UI sound toggle, supporting linear gain up to 10.0x (500% slider).
     */
    public static synchronized void playCustomSample(String resourcePath, float linearGain) {
        if (resourcePath == null || linearGain <= 0.005f) return;
        try {
            long ctx = ALC10.alcGetCurrentContext();
            if (ctx == 0L) return;

            ensureDecoded();
            if (ctx != activeAlcContext || sourcePool == null) {
                rebuildOpenAlObjects(ctx);
            }
            if (isActiveCustomSourcePlaying()) {
                return;
            }

            Integer baseBufId = ensureCustomBuffer(resourcePath);
            if (baseBufId == null || baseBufId <= 0 || sourcePool == null) return;

            float masterVol = 1.0f;
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                masterVol = Math.max(0.0f, Math.min(1.0f, mc.options.getFinalSoundSourceVolume(SoundSource.MASTER)));
            }
            float effectiveGain = Math.max(0.0f, Math.min(10.0f, linearGain * masterVol));
            if (effectiveGain <= 0.005f) return;

            int playBufId = baseBufId;
            float alGain = effectiveGain;
            if (effectiveGain > 1.0f) {
                int boost = Math.max(2, Math.min(10, (int) Math.ceil(effectiveGain)));
                alGain = Math.max(0.0f, Math.min(1.0f, effectiveGain / boost));
                Integer boostedBuf = ensureBoostedCustomBuffer(resourcePath, boost);
                if (boostedBuf != null && boostedBuf > 0) {
                    playBufId = boostedBuf;
                } else {
                    alGain = 1.0f;
                }
            }

            int src = acquireSource();
            if (src <= 0) return;

            AL10.alSourceStop(src);
            AL10.alSourcei(src, AL10.AL_BUFFER, playBufId);
            AL10.alSourcef(src, AL10.AL_PITCH, 1.0f);
            AL10.alSourcef(src, AL10.AL_GAIN, alGain);
            AL10.alSource3f(src, AL10.AL_POSITION, 0.0f, 0.0f, 0.0f);
            AL10.alSourcePlay(src);
            activeCustomSource = src;
        } catch (Throwable ignored) {}
    }

    private static Integer ensureBoostedCustomBuffer(String resourcePath, int boost) {
        String key = resourcePath + "@" + boost;
        Integer existing = CUSTOM_BOOSTED_AL_BUFFERS.get(key);
        if (existing != null && existing > 0) {
            return existing;
        }
        PcmSample base = CUSTOM_DECODED_SAMPLES.get(resourcePath);
        if (base == null) {
            return null;
        }
        if (CUSTOM_BOOSTED_AL_BUFFERS.size() >= MAX_BOOSTED_BUFFERS) {
            evictUnusedBoostedBuffer();
        }
        ByteBuffer scaled = scalePcmSample(base, boost);
        if (scaled == null || scaled.remaining() <= 0) {
            return null;
        }
        int buf = AL10.alGenBuffers();
        AL10.alBufferData(buf, base.alFormat(), scaled, base.sampleRate());
        CUSTOM_BOOSTED_AL_BUFFERS.put(key, buf);
        return buf;
    }

    private static void evictUnusedBoostedBuffer() {
        String victimKey = null;
        int victimBuf = 0;
        for (Map.Entry<String, Integer> entry : CUSTOM_BOOSTED_AL_BUFFERS.entrySet()) {
            int candidate = entry.getValue() != null ? entry.getValue() : 0;
            if (candidate <= 0) {
                victimKey = entry.getKey();
                break;
            }
            if (!isBufferInUse(candidate)) {
                victimKey = entry.getKey();
                victimBuf = candidate;
                break;
            }
        }
        if (victimKey != null) {
            CUSTOM_BOOSTED_AL_BUFFERS.remove(victimKey);
            if (victimBuf > 0) {
                AL10.alDeleteBuffers(victimBuf);
            }
        }
    }

    private static boolean isBufferInUse(int bufId) {
        if (sourcePool == null) return false;
        for (int src : sourcePool) {
            int state = AL10.alGetSourcei(src, AL10.AL_SOURCE_STATE);
            if (state == AL10.AL_PLAYING || state == AL10.AL_PAUSED) {
                if (AL10.alGetSourcei(src, AL10.AL_BUFFER) == bufId) {
                    return true;
                }
            }
        }
        return false;
    }

    private static ByteBuffer scalePcmSample(PcmSample base, int boost) {
        ByteBuffer src = base.data().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        src.rewind();
        int bytes = src.remaining();
        if (bytes <= 0) return null;
        ByteBuffer out = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int fmt = base.alFormat();
        if (fmt == AL10.AL_FORMAT_MONO8 || fmt == AL10.AL_FORMAT_STEREO8) {
            for (int i = 0; i < bytes; i++) {
                int centered = (src.get() & 0xFF) - 128;
                int scaled = Math.max(-128, Math.min(127, centered * boost));
                out.put((byte) (scaled + 128));
            }
        } else {
            int samples = bytes / 2;
            for (int i = 0; i < samples; i++) {
                int scaled = src.getShort() * boost;
                if (scaled > 32767) {
                    scaled = 32767;
                } else if (scaled < -32768) {
                    scaled = -32768;
                }
                out.putShort((short) scaled);
            }
            if ((bytes & 1) != 0) {
                out.put(src.get());
            }
        }
        out.flip();
        return out;
    }

    private static Integer ensureCustomBuffer(String resourcePath) {
        Integer existing = CUSTOM_AL_BUFFERS.get(resourcePath);
        if (existing != null && existing > 0) {
            return existing;
        }
        PcmSample pcm = CUSTOM_DECODED_SAMPLES.get(resourcePath);
        if (pcm == null) {
            try (InputStream is = OsuSoundEngine.class.getResourceAsStream(resourcePath)) {
                if (is == null) return null;
                byte[] bytes = readAllBytes(is);
                pcm = parseAudio(resourcePath, bytes);
                if (pcm != null) {
                    CUSTOM_DECODED_SAMPLES.put(resourcePath, pcm);
                }
            } catch (Throwable ignored) {
                return null;
            }
        }
        if (pcm == null) return null;
        int buf = AL10.alGenBuffers();
        ByteBuffer dup = pcm.data().duplicate();
        dup.rewind();
        AL10.alBufferData(buf, pcm.alFormat(), dup, pcm.sampleRate());
        CUSTOM_AL_BUFFERS.put(resourcePath, buf);
        return buf;
    }

    private static int acquireSource() {
        for (int s : sourcePool) {
            int state = AL10.alGetSourcei(s, AL10.AL_SOURCE_STATE);
            if (state != AL10.AL_PLAYING && state != AL10.AL_PAUSED) {
                return s;
            }
        }
        for (int i = 0; i < sourcePool.length; i++) {
            int s = sourcePool[sourceCursor];
            sourceCursor = (sourceCursor + 1) % sourcePool.length;
            if (s != activeCustomSource || !isActiveCustomSourcePlaying()) {
                return s;
            }
        }
        int s = sourcePool[sourceCursor];
        sourceCursor = (sourceCursor + 1) % sourcePool.length;
        return s;
    }

    private static synchronized void rebuildOpenAlObjects(long ctx) {
        AL_BUFFERS.clear();
        CUSTOM_AL_BUFFERS.clear();
        CUSTOM_BOOSTED_AL_BUFFERS.clear();
        activeCustomSource = 0;
        sourcePool = new int[SOURCE_POOL_SIZE];
        for (int i = 0; i < SOURCE_POOL_SIZE; i++) {
            int src = AL10.alGenSources();
            AL10.alSourcei(src, AL10.AL_SOURCE_RELATIVE, AL10.AL_TRUE);
            AL10.alSourcef(src, AL10.AL_ROLLOFF_FACTOR, 0.0f);
            AL10.alSourcei(src, AL10.AL_LOOPING, AL10.AL_FALSE);
            sourcePool[i] = src;
        }
        for (Map.Entry<String, PcmSample> e : DECODED_SAMPLES.entrySet()) {
            PcmSample pcm = e.getValue();
            int buf = AL10.alGenBuffers();
            ByteBuffer dup = pcm.data().duplicate();
            dup.rewind();
            AL10.alBufferData(buf, pcm.alFormat(), dup, pcm.sampleRate());
            AL_BUFFERS.put(e.getKey(), buf);
        }
        for (Map.Entry<String, PcmSample> e : CUSTOM_DECODED_SAMPLES.entrySet()) {
            PcmSample pcm = e.getValue();
            int buf = AL10.alGenBuffers();
            ByteBuffer dup = pcm.data().duplicate();
            dup.rewind();
            AL10.alBufferData(buf, pcm.alFormat(), dup, pcm.sampleRate());
            CUSTOM_AL_BUFFERS.put(e.getKey(), buf);
        }
        activeAlcContext = ctx;
    }

    private static synchronized void ensureDecoded() {
        if (samplesDecoded) return;
        samplesDecoded = true;
        for (String name : ALL_SAMPLES) {
            try (InputStream is = OsuSoundEngine.class.getResourceAsStream(ASSET_PREFIX + name)) {
                if (is == null) continue;
                byte[] bytes = readAllBytes(is);
                PcmSample pcm = parseWav(bytes);
                if (pcm != null) {
                    DECODED_SAMPLES.put(name, pcm);
                }
            } catch (Throwable ignored) {}
        }
    }

    private static byte[] readAllBytes(InputStream is) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) != -1) {
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    private static PcmSample parseAudio(String resourcePath, byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        if (isOgg(resourcePath, bytes)) {
            return parseOgg(bytes);
        }
        return parseWav(bytes);
    }

    private static boolean isOgg(String resourcePath, byte[] bytes) {
        if (bytes.length >= 4
                && bytes[0] == 'O' && bytes[1] == 'g' && bytes[2] == 'g' && bytes[3] == 'S') {
            return true;
        }
        return resourcePath != null && resourcePath.toLowerCase(Locale.ROOT).endsWith(".ogg");
    }

    private static PcmSample parseOgg(byte[] oggBytes) {
        try (JOrbisAudioStream stream = new JOrbisAudioStream(new ByteArrayInputStream(oggBytes))) {
            AudioFormat fmt = stream.getFormat();
            if (fmt == null) return null;
            int sampleRate = Math.round(fmt.getSampleRate());
            int channels = fmt.getChannels();
            if (sampleRate <= 0 || (channels != 1 && channels != 2)) {
                return null;
            }
            int alFormat = (channels == 1) ? AL10.AL_FORMAT_MONO16 : AL10.AL_FORMAT_STEREO16;
            ByteBuffer pcm = stream.readAll();
            if (pcm == null || pcm.remaining() <= 0) {
                return null;
            }
            return new PcmSample(pcm, alFormat, sampleRate);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static PcmSample parseWav(byte[] wav) {
        if (wav == null || wav.length < 44) return null;
        if (!"RIFF".equals(new String(wav, 0, 4, StandardCharsets.US_ASCII))
                || !"WAVE".equals(new String(wav, 8, 4, StandardCharsets.US_ASCII))) {
            return null;
        }

        ByteBuffer bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        int channels = 1;
        int sampleRate = 44100;
        int bitsPerSample = 16;
        int dataOffset = -1;
        int dataSize = 0;

        int pos = 12;
        while (pos + 8 <= wav.length) {
            String chunkId = new String(wav, pos, 4, StandardCharsets.US_ASCII);
            int chunkSize = bb.getInt(pos + 4);
            int payloadPos = pos + 8;
            if (chunkSize < 0 || payloadPos + chunkSize > wav.length) break;

            if ("fmt ".equals(chunkId) && chunkSize >= 16) {
                channels = bb.getShort(payloadPos + 2) & 0xFFFF;
                sampleRate = bb.getInt(payloadPos + 4);
                bitsPerSample = bb.getShort(payloadPos + 14) & 0xFFFF;
            } else if ("data".equals(chunkId)) {
                dataOffset = payloadPos;
                dataSize = chunkSize;
                break;
            }
            pos = payloadPos + chunkSize + (chunkSize & 1);
        }

        if (dataOffset < 0 || dataSize <= 0) return null;

        int alFormat;
        if (channels == 1) {
            alFormat = (bitsPerSample == 8) ? AL10.AL_FORMAT_MONO8 : AL10.AL_FORMAT_MONO16;
        } else {
            alFormat = (bitsPerSample == 8) ? AL10.AL_FORMAT_STEREO8 : AL10.AL_FORMAT_STEREO16;
        }

        ByteBuffer direct = ByteBuffer.allocateDirect(dataSize).order(ByteOrder.LITTLE_ENDIAN);
        direct.put(wav, dataOffset, dataSize);
        direct.flip();
        return new PcmSample(direct, alFormat, sampleRate);
    }
}
