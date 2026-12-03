package com.dttdrt.addons.render.chroma;

import com.dttdrt.addons.mixin.accessor.RenderPipelinesAccessor;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.CompareOp;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.gui.Font;
import net.minecraft.resources.Identifier;

import java.util.Optional;

/**
 * Registers the custom textured chroma {@link RenderPipeline} variants for Minecraft 26.1.2.
 */
public final class ChromaRenderPipelines {

    public static final String CHROMA_UNIFORM_NAME = "DttdrtChromaUniforms";
    private static final DepthStencilState POLYGON_OFFSET_DEPTH =
            new DepthStencilState(CompareOp.LESS_THAN_OR_EQUAL, true, -1.0f, -10.0f);

    private static RenderPipeline chromaTextPipeline;
    private static RenderPipeline chromaTextGrayscalePipeline;
    private static RenderPipeline chromaWorldTextPipeline;
    private static RenderPipeline chromaWorldTextGrayscalePipeline;
    private static RenderPipeline chromaWorldTextPolygonOffsetPipeline;
    private static RenderPipeline chromaWorldTextGrayscalePolygonOffsetPipeline;

    private ChromaRenderPipelines() {
    }

    public static void registerAll() {
        getChromaText();
        getChromaTextGrayscale();
        getChromaWorldText();
        getChromaWorldTextGrayscale();
        getChromaWorldTextPolygonOffset();
        getChromaWorldTextGrayscalePolygonOffset();
    }

    private static RenderPipeline buildChromaPipeline(String path, boolean grayscale, Optional<DepthStencilState> depthStencilState) {
        RenderPipeline.Builder builder = RenderPipeline.builder(RenderPipelinesAccessor.dttdrt$getMatricesProjectionSnippet())
                .withLocation(Identifier.fromNamespaceAndPath("dttdrtaddons", path))
                .withVertexFormat(DefaultVertexFormat.POSITION_TEX_COLOR, VertexFormat.Mode.QUADS)
                .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                .withDepthStencilState(depthStencilState)
                .withVertexShader(Identifier.fromNamespaceAndPath("dttdrtaddons", "textured_chroma"))
                .withFragmentShader(Identifier.fromNamespaceAndPath("dttdrtaddons", "textured_chroma"))
                .withSampler("Sampler0")
                .withUniform(CHROMA_UNIFORM_NAME, UniformType.UNIFORM_BUFFER);
        if (grayscale) {
            builder.withShaderDefine("IS_GRAYSCALE");
        }
        return RenderPipelinesAccessor.dttdrt$register(builder.build());
    }

    public static RenderPipeline getChromaText() {
        if (chromaTextPipeline == null) {
            chromaTextPipeline = buildChromaPipeline("chroma_text", false, Optional.empty());
        }
        return chromaTextPipeline;
    }

    public static RenderPipeline getChromaTextGrayscale() {
        if (chromaTextGrayscalePipeline == null) {
            chromaTextGrayscalePipeline = buildChromaPipeline("chroma_text_grayscale", true, Optional.empty());
        }
        return chromaTextGrayscalePipeline;
    }

    public static RenderPipeline getChromaWorldText() {
        if (chromaWorldTextPipeline == null) {
            chromaWorldTextPipeline = buildChromaPipeline("chroma_world_text", false, Optional.of(DepthStencilState.DEFAULT));
        }
        return chromaWorldTextPipeline;
    }

    public static RenderPipeline getChromaWorldTextGrayscale() {
        if (chromaWorldTextGrayscalePipeline == null) {
            chromaWorldTextGrayscalePipeline = buildChromaPipeline("chroma_world_text_grayscale", true, Optional.of(DepthStencilState.DEFAULT));
        }
        return chromaWorldTextGrayscalePipeline;
    }

    public static RenderPipeline getChromaWorldTextPolygonOffset() {
        if (chromaWorldTextPolygonOffsetPipeline == null) {
            chromaWorldTextPolygonOffsetPipeline = buildChromaPipeline("chroma_world_text_polygon_offset", false, Optional.of(POLYGON_OFFSET_DEPTH));
        }
        return chromaWorldTextPolygonOffsetPipeline;
    }

    public static RenderPipeline getChromaWorldTextGrayscalePolygonOffset() {
        if (chromaWorldTextGrayscalePolygonOffsetPipeline == null) {
            chromaWorldTextGrayscalePolygonOffsetPipeline = buildChromaPipeline("chroma_world_text_grayscale_polygon_offset", true, Optional.of(POLYGON_OFFSET_DEPTH));
        }
        return chromaWorldTextGrayscalePolygonOffsetPipeline;
    }

    public static RenderPipeline getWorldPipeline(boolean grayscale, Font.DisplayMode displayMode) {
        if (displayMode == Font.DisplayMode.SEE_THROUGH) {
            return grayscale ? getChromaTextGrayscale() : getChromaText();
        }
        if (displayMode == Font.DisplayMode.POLYGON_OFFSET) {
            return grayscale ? getChromaWorldTextGrayscalePolygonOffset() : getChromaWorldTextPolygonOffset();
        }
        return grayscale ? getChromaWorldTextGrayscale() : getChromaWorldText();
    }

    public static boolean isChromaPipeline(RenderPipeline pipeline) {
        return pipeline != null && (pipeline == chromaTextPipeline
                || pipeline == chromaTextGrayscalePipeline
                || pipeline == chromaWorldTextPipeline
                || pipeline == chromaWorldTextGrayscalePipeline
                || pipeline == chromaWorldTextPolygonOffsetPipeline
                || pipeline == chromaWorldTextGrayscalePolygonOffsetPipeline);
    }

    public static boolean isPipelineAvailable(RenderPipeline pipeline) {
        return pipeline != null;
    }

    public static boolean isWorldPipelineAvailable(boolean grayscale, Font.DisplayMode displayMode) {
        return isPipelineAvailable(getWorldPipeline(grayscale, displayMode));
    }
}
