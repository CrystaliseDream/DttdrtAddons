package com.dttdrt.addons.render.chroma;

import com.dttdrt.addons.mixin.accessor.RenderTypeAccessor;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Caches {@link RenderType} instances per font atlas texture and display mode for batched world/nametag chroma text.
 */
public final class ChromaRenderTypes {

    public static final String CHROMA_TEXT_LAYER_NAME = "dttdrt_text_chroma";
    private static final Map<CacheKey, RenderType> CACHE = new ConcurrentHashMap<>();

    private record CacheKey(Identifier texture, boolean grayscale, Font.DisplayMode displayMode) {
    }

    private ChromaRenderTypes() {
    }

    public static RenderType getTextChroma(Identifier texture) {
        return getTextChroma(texture, false, Font.DisplayMode.NORMAL);
    }

    public static RenderType getTextChroma(Identifier texture, boolean grayscale) {
        return getTextChroma(texture, grayscale, Font.DisplayMode.NORMAL);
    }

    public static RenderType getTextChroma(Identifier texture, boolean grayscale, Font.DisplayMode displayMode) {
        if (texture == null) {
            return null;
        }
        Font.DisplayMode mode = displayMode != null ? displayMode : Font.DisplayMode.NORMAL;
        return CACHE.computeIfAbsent(new CacheKey(texture, grayscale, mode), key -> {
            RenderSetup.RenderSetupBuilder builder = RenderSetup.builder(
                            ChromaRenderPipelines.getWorldPipeline(key.grayscale(), key.displayMode()))
                    .withTexture("Sampler0", key.texture());
            if (key.displayMode() == Font.DisplayMode.POLYGON_OFFSET) {
                builder.sortOnUpload();
            }
            return RenderTypeAccessor.dttdrt$create(CHROMA_TEXT_LAYER_NAME, builder.createRenderSetup());
        });
    }
}
