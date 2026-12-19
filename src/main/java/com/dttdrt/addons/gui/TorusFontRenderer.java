package com.dttdrt.addons.gui;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.font.FontRenderContext;
import java.awt.font.GlyphVector;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * osu! Torus BMFont + Java2D CJK glyph atlas renderer using 2x anti-aliased glyph caching
 * and exact 1x physical-pixel-aligned hardware FilterMode.LINEAR supersampling.
 */
public class TorusFontRenderer {

    public enum Weight {
        REGULAR,
        SEMIBOLD,
        BOLD,
        ALTERNATE_REGULAR
    }

    private static final String TORUS_RES_PREFIX = "/assets/dttdrtaddons/fonts/torus/";
    private static final int ATLAS_SIZE = 2048;
    private static final int MAX_ATLAS_PAGES = 4;
    private static final int GLYPH_PAD = 2;
    private static final float REF_EM_UNITS = 100.0f;
    private static final float TORUS_VISUAL_SCALE = 1.08f;

    private record BmGlyph(int x, int y, int w, int h, int xoff, int yoff, int xadv) {}

    private static final class MasterFont {
        final int fontSize;
        final int base;
        final float capHeightUnits;
        final int sheetW;
        final int sheetH;
        final byte[] alpha;
        final Map<Integer, BmGlyph> glyphs;
        final Map<Long, Short> kerning;

        MasterFont(int fontSize, int base, float capHeightUnits, int sheetW, int sheetH,
                   byte[] alpha, Map<Integer, BmGlyph> glyphs, Map<Long, Short> kerning) {
            this.fontSize = fontSize;
            this.base = base;
            this.capHeightUnits = capHeightUnits;
            this.sheetW = sheetW;
            this.sheetH = sheetH;
            this.alpha = alpha;
            this.glyphs = glyphs;
            this.kerning = kerning;
        }

        int getKerning(int firstCp, int secondCp) {
            if (firstCp < 0 || kerning.isEmpty()) return 0;
            Short amt = kerning.get((((long) firstCp) << 32) | (secondCp & 0xFFFFFFFFL));
            return amt != null ? amt : 0;
        }
    }

    private static final class AtlasPage {
        final NativeImage image;
        final DynamicTexture texture;
        final TextureSetup setup;
        int cursorX = 2;
        int cursorY = 2;
        int rowHeight = 0;
        boolean dirty = false;

        AtlasPage(int pageIndex, GpuSampler linearSampler) {
            this.image = new NativeImage(NativeImage.Format.RGBA, ATLAS_SIZE, ATLAS_SIZE, true);
            fillTransparentWhite(this.image);
            Identifier id = Identifier.fromNamespaceAndPath("dttdrtaddons",
                    pageIndex == 0 ? "osu_font_atlas_hd" : "osu_font_atlas_hd_" + pageIndex);
            this.texture = new DynamicTexture(() -> "dttdrt_osu_font_atlas_" + pageIndex, this.image) {
                {
                    this.sampler = linearSampler;
                }
            };
            Minecraft.getInstance().getTextureManager().register(id, this.texture);
            this.setup = TextureSetup.singleTexture(this.texture.getTextureView(), this.texture.getSampler());
        }

        void flush() {
            if (dirty) {
                try {
                    texture.upload();
                } catch (Throwable ignored) {}
                dirty = false;
            }
        }
    }

    private record GlyphEntry(
            TextureSetup pageSetup,
            float u0, float v0, float u1, float v1,
            float offX, float offY,
            float bmpW, float bmpH,
            float adv100
    ) {}

    private static final GlyphEntry EMPTY_SPACE = new GlyphEntry(null, 0, 0, 0, 0, 0, 0, 0, 0, 0);

    private static boolean initialized = false;
    private static GpuSampler sharedLinearSampler;
    private static final List<AtlasPage> ATLAS_PAGES = new ArrayList<>(4);

    // Keyed by (weight.ordinal() << 44) | ((long) bakeEmPx << 32) | (codepoint & 0xFFFFFFFFL)
    private static final Map<Long, GlyphEntry> GLYPH_CACHE = new HashMap<>(1024);
    private static final Map<Long, Float> CJK_ADVANCE_100_CACHE = new HashMap<>(512);
    private static final Map<Long, Font> DERIVED_FALLBACK_FONTS = new HashMap<>(64);

    private record MeasureKey(int weightOrd, int sizeTenths, String text) {}
    private record TrimKey(int weightOrd, int maxWidthTenths, int sizeTenths, String text) {}
    private static final Map<MeasureKey, Float> MEASURE_CACHE = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<MeasureKey, Float> eldest) {
            return size() > 1024;
        }
    };
    private static final Map<TrimKey, String> TRIM_CACHE = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<TrimKey, String> eldest) {
            return size() > 1024;
        }
    };

    private static final MasterFont[] MASTER_FONTS = new MasterFont[Weight.values().length];
    private static final Font[] FALLBACK_LATIN_100 = new Font[Weight.values().length];
    private static final Font[] CJK_REF_100 = new Font[Weight.values().length];
    private static final float[] MASTER_CAP_HEIGHTS = new float[Weight.values().length];

    private static Graphics2D scratchG2d;
    private static FontRenderContext sharedFrc;

    private static synchronized void ensureInitialized() {
        if (initialized) return;
        initialized = true;
        try {
            Set<String> available = new HashSet<>();
            try {
                for (String name : GraphicsEnvironment.getLocalGraphicsEnvironment()
                        .getAvailableFontFamilyNames(Locale.ROOT)) {
                    available.add(name);
                }
            } catch (Throwable ignored) {}

            String regFamily = pickFirst(available, "Segoe UI", "Inter", "PingFang SC", "Microsoft YaHei UI", Font.SANS_SERIF);
            String semiFamily = pickFirst(available, "Segoe UI Semibold", "Inter SemiBold", "Microsoft YaHei UI", regFamily);
            String altFamily = pickFirst(available, "Segoe UI Light", "Segoe UI", regFamily);
            String cjkFamily = pickFirst(available, "Microsoft YaHei UI", "Microsoft YaHei", "PingFang SC", "Noto Sans CJK SC", Font.SANS_SERIF);

            BufferedImage dummy = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
            scratchG2d = dummy.createGraphics();
            applyAaHints(scratchG2d);
            sharedFrc = scratchG2d.getFontRenderContext();

            for (Weight w : Weight.values()) {
                int wi = w.ordinal();
                MASTER_FONTS[wi] = loadMasterFont(w);

                Font latin = switch (w) {
                    case SEMIBOLD -> semiFamily.equals(regFamily)
                            ? new Font(regFamily, Font.BOLD, 100).deriveFont(REF_EM_UNITS)
                            : new Font(semiFamily, Font.PLAIN, 100).deriveFont(REF_EM_UNITS);
                    case BOLD -> new Font(regFamily, Font.BOLD, 100).deriveFont(REF_EM_UNITS);
                    case ALTERNATE_REGULAR -> new Font(altFamily, Font.PLAIN, 100).deriveFont(REF_EM_UNITS);
                    default -> new Font(regFamily, Font.PLAIN, 100).deriveFont(REF_EM_UNITS);
                };
                Font cjk = new Font(cjkFamily, (w == Weight.BOLD || w == Weight.SEMIBOLD) ? Font.BOLD : Font.PLAIN, 100)
                        .deriveFont(REF_EM_UNITS);

                FALLBACK_LATIN_100[wi] = latin;
                CJK_REF_100[wi] = cjk;

                if (MASTER_FONTS[wi] != null) {
                    MASTER_CAP_HEIGHTS[wi] = MASTER_FONTS[wi].capHeightUnits;
                } else {
                    Rectangle2D hb = latin.createGlyphVector(sharedFrc, "H").getVisualBounds();
                    MASTER_CAP_HEIGHTS[wi] = hb.getHeight() > 1.0 ? (float) hb.getHeight() : 68.0f;
                }
            }

            sharedLinearSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            ATLAS_PAGES.add(new AtlasPage(0, sharedLinearSampler));

            // Pre-warm common ASCII at 1080p 2x cache sizes (14px -> 30px, 16px -> 34px)
            for (int cp = 32; cp <= 126; cp++) {
                getOrBakeGlyph(Weight.REGULAR, 30, cp);
                getOrBakeGlyph(Weight.REGULAR, 34, cp);
                getOrBakeGlyph(Weight.SEMIBOLD, 30, cp);
                getOrBakeGlyph(Weight.SEMIBOLD, 34, cp);
            }
            flushDirtyAtlases();
        } catch (Throwable ignored) {}
    }

    private static String resourceBaseForWeight(Weight w) {
        return switch (w) {
            case SEMIBOLD -> "Torus-SemiBold";
            case BOLD -> "Torus-Bold";
            case ALTERNATE_REGULAR -> "Torus-Alternate-Regular";
            default -> "Torus-Regular";
        };
    }

    private static MasterFont loadMasterFont(Weight w) {
        String baseName = resourceBaseForWeight(w);
        try (InputStream binIn = TorusFontRenderer.class.getResourceAsStream(TORUS_RES_PREFIX + baseName + ".bin");
             InputStream pngIn = TorusFontRenderer.class.getResourceAsStream(TORUS_RES_PREFIX + baseName + "_0.png")) {
            if (binIn == null || pngIn == null) {
                return null;
            }
            byte[] binBytes = binIn.readAllBytes();
            byte[] pngBytes = pngIn.readAllBytes();
            BufferedImage sheet = ImageIO.read(new ByteArrayInputStream(pngBytes));
            if (sheet == null || binBytes.length < 4) {
                return null;
            }
            if (binBytes[0] != 'B' || binBytes[1] != 'M' || binBytes[2] != 'F' || binBytes[3] != 3) {
                return null;
            }

            int sw = sheet.getWidth();
            int sh = sheet.getHeight();
            int[] argb = sheet.getRGB(0, 0, sw, sh, null, 0, sw);
            byte[] alpha = new byte[argb.length];
            for (int i = 0; i < argb.length; i++) {
                alpha[i] = (byte) ((argb[i] >>> 24) & 0xFF);
            }

            ByteBuffer buf = ByteBuffer.wrap(binBytes).order(ByteOrder.LITTLE_ENDIAN);
            int fontSize = 100;
            int base = 84;
            Map<Integer, BmGlyph> glyphs = new HashMap<>(512);
            Map<Long, Short> kerning = new HashMap<>(4096);

            int pos = 4;
            while (pos + 5 <= binBytes.length) {
                int blockType = buf.get(pos) & 0xFF;
                int blockSize = buf.getInt(pos + 1);
                int payload = pos + 5;
                if (blockSize < 0 || payload + blockSize > binBytes.length) {
                    break;
                }
                if (blockType == 1 && blockSize >= 2) {
                    fontSize = Math.abs(buf.getShort(payload));
                    if (fontSize <= 0) fontSize = 100;
                } else if (blockType == 2 && blockSize >= 4) {
                    base = Short.toUnsignedInt(buf.getShort(payload + 2));
                } else if (blockType == 4) {
                    int count = blockSize / 20;
                    for (int i = 0; i < count; i++) {
                        int off = payload + i * 20;
                        int id = buf.getInt(off);
                        int gx = Short.toUnsignedInt(buf.getShort(off + 4));
                        int gy = Short.toUnsignedInt(buf.getShort(off + 6));
                        int gw = Short.toUnsignedInt(buf.getShort(off + 8));
                        int gh = Short.toUnsignedInt(buf.getShort(off + 10));
                        int xoff = buf.getShort(off + 12);
                        int yoff = buf.getShort(off + 14);
                        int xadv = buf.getShort(off + 16);
                        glyphs.put(id, new BmGlyph(gx, gy, gw, gh, xoff, yoff, xadv));
                    }
                } else if (blockType == 5) {
                    int count = blockSize / 10;
                    for (int i = 0; i < count; i++) {
                        int off = payload + i * 10;
                        int first = buf.getInt(off);
                        int second = buf.getInt(off + 4);
                        short amt = buf.getShort(off + 8);
                        kerning.put((((long) first) << 32) | (second & 0xFFFFFFFFL), amt);
                    }
                }
                pos = payload + blockSize;
            }

            BmGlyph hGlyph = glyphs.get((int) 'H');
            float capHeight = (hGlyph != null && hGlyph.h > 0) ? (float) (base - hGlyph.yoff) : 56.0f;
            return new MasterFont(fontSize, base, capHeight, sw, sh, alpha, glyphs, kerning);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void fillTransparentWhite(NativeImage img) {
        for (int y = 0; y < ATLAS_SIZE; y++) {
            for (int x = 0; x < ATLAS_SIZE; x++) {
                img.setPixel(x, y, 0x00FFFFFF);
            }
        }
    }

    private static String pickFirst(Set<String> available, String... candidates) {
        for (String c : candidates) {
            if (available.contains(c)) return c;
        }
        return Font.SANS_SERIF;
    }

    private static void applyAaHints(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
    }

    private static Font selectFallbackFont100(int weightOrd, int codepoint) {
        Font latin = FALLBACK_LATIN_100[weightOrd];
        if (MASTER_FONTS[weightOrd] == null && latin != null && latin.canDisplay(codepoint)) {
            return latin;
        }
        Font cjk = CJK_REF_100[weightOrd];
        if (cjk != null && cjk.canDisplay(codepoint)) {
            return cjk;
        }
        return latin != null ? latin : cjk;
    }

    private static Font getDerivedFallbackFont(int weightOrd, int codepoint, float bakeEmPx) {
        Font base100 = selectFallbackFont100(weightOrd, codepoint);
        if (base100 == null) return null;
        int isCjkFlag = (base100 == CJK_REF_100[weightOrd]) ? 1 : 0;
        long fKey = ((long) weightOrd << 40) | ((long) isCjkFlag << 32) | (Math.round(bakeEmPx) & 0xFFFFFFFFL);
        return DERIVED_FALLBACK_FONTS.computeIfAbsent(fKey, k -> base100.deriveFont(bakeEmPx));
    }

    private static float getAdvance100(int weightOrd, int codepoint) {
        MasterFont master = MASTER_FONTS[weightOrd];
        if (master != null) {
            BmGlyph bg = master.glyphs.get(codepoint);
            if (bg != null) {
                return bg.xadv;
            }
        }
        long advKey = ((long) weightOrd << 32) | (codepoint & 0xFFFFFFFFL);
        Float cached = CJK_ADVANCE_100_CACHE.get(advKey);
        if (cached != null) return cached;

        Font font = selectFallbackFont100(weightOrd, codepoint);
        float adv = 0.0f;
        if (font != null && scratchG2d != null && sharedFrc != null) {
            String ch = new String(Character.toChars(codepoint));
            adv = (float) font.getStringBounds(ch, sharedFrc).getWidth();
            if (adv <= 0.0f) {
                FontMetrics fm = scratchG2d.getFontMetrics(font);
                adv = Math.max(0.0f, fm.charWidth(codepoint));
            }
        }
        if (CJK_ADVANCE_100_CACHE.size() < 4096) {
            CJK_ADVANCE_100_CACHE.put(advKey, adv);
        }
        return adv;
    }

    private static int getKerning100(int weightOrd, int prevCp, int cp) {
        MasterFont master = MASTER_FONTS[weightOrd];
        return master != null ? master.getKerning(prevCp, cp) : 0;
    }

    private static long cacheKey(int weightOrd, int bakeEmPx, int codepoint) {
        return ((long) weightOrd << 44) | ((long) bakeEmPx << 32) | (codepoint & 0xFFFFFFFFL);
    }

    private static AtlasPage allocateAtlasSpace(int cellW, int cellH) {
        if (ATLAS_PAGES.isEmpty() && sharedLinearSampler != null) {
            ATLAS_PAGES.add(new AtlasPage(0, sharedLinearSampler));
        }
        for (AtlasPage page : ATLAS_PAGES) {
            if (page.cursorX + cellW + 2 > ATLAS_SIZE) {
                page.cursorX = 2;
                page.cursorY += page.rowHeight + 2;
                page.rowHeight = 0;
            }
            if (page.cursorY + cellH + 2 <= ATLAS_SIZE) {
                return page;
            }
        }
        if (ATLAS_PAGES.size() < MAX_ATLAS_PAGES && sharedLinearSampler != null) {
            AtlasPage next = new AtlasPage(ATLAS_PAGES.size(), sharedLinearSampler);
            ATLAS_PAGES.add(next);
            return next;
        }
        return null;
    }

    private static synchronized GlyphEntry getOrBakeGlyph(Weight weight, int bakeEmPx, int codepoint) {
        int wi = weight.ordinal();
        long key = cacheKey(wi, bakeEmPx, codepoint);
        GlyphEntry cached = GLYPH_CACHE.get(key);
        if (cached != null) return cached;

        float adv100 = getAdvance100(wi, codepoint);
        if (Character.isWhitespace(codepoint) && codepoint != '\t') {
            GlyphEntry space = new GlyphEntry(null, 0, 0, 0, 0, 0, 0, 0, 0, adv100);
            GLYPH_CACHE.put(key, space);
            return space;
        }

        MasterFont master = MASTER_FONTS[wi];
        BmGlyph bg = master != null ? master.glyphs.get(codepoint) : null;
        if (master != null && bg != null) {
            return bakeFromMasterSheet(key, wi, master, bg, bakeEmPx, adv100);
        }
        return bakeFromJava2d(key, wi, codepoint, bakeEmPx, adv100);
    }

    private static GlyphEntry bakeFromMasterSheet(long cacheKey, int weightOrd, MasterFont master,
                                                  BmGlyph bg, int bakeEmPx, float adv100) {
        if (bg.w <= 0 || bg.h <= 0) {
            GlyphEntry blank = new GlyphEntry(null, 0, 0, 0, 0, 0, 0, 0, 0, adv100);
            GLYPH_CACHE.put(cacheKey, blank);
            return blank;
        }

        float s = bakeEmPx / (float) master.fontSize;
        float relX0 = bg.xoff * s;
        float relY0 = (bg.yoff - master.base) * s;
        float relX1 = (bg.xoff + bg.w) * s;
        float relY1 = (bg.yoff - master.base + bg.h) * s;

        int gxMin = (int) Math.floor(relX0) - 1;
        int gyMin = (int) Math.floor(relY0) - 1;
        int drawW = Math.max(2, (int) Math.ceil(relX1) + 1 - gxMin);
        int drawH = Math.max(2, (int) Math.ceil(relY1) + 1 - gyMin);
        if ((drawW & 1) != 0) drawW++;
        if ((drawH & 1) != 0) drawH++;

        int cellW = drawW + GLYPH_PAD * 2;
        int cellH = drawH + GLYPH_PAD * 2;
        AtlasPage page = allocateAtlasSpace(cellW, cellH);
        if (page == null) {
            return new GlyphEntry(null, 0, 0, 0, 0, 0, 0, 0, 0, adv100);
        }

        int dstX = page.cursorX + GLYPH_PAD;
        int dstY = page.cursorY + GLYPH_PAD;

        int srcXMin = bg.x;
        int srcYMin = bg.y;
        int srcXMax = Math.min(master.sheetW, bg.x + bg.w);
        int srcYMax = Math.min(master.sheetH, bg.y + bg.h);

        for (int py = 0; py < drawH; py++) {
            float sy0 = bg.y + ((gyMin + py) / s - (bg.yoff - master.base));
            float sy1 = bg.y + ((gyMin + py + 1.0f) / s - (bg.yoff - master.base));
            for (int px = 0; px < drawW; px++) {
                float sx0 = bg.x + ((gxMin + px) / s - bg.xoff);
                float sx1 = bg.x + ((gxMin + px + 1.0f) / s - bg.xoff);

                int a;
                if (s <= 1.0f) {
                    a = sampleBoxArea(master, srcXMin, srcYMin, srcXMax, srcYMax, sx0, sy0, sx1, sy1);
                } else {
                    a = sampleBilinear(master, srcXMin, srcYMin, srcXMax, srcYMax,
                            (sx0 + sx1) * 0.5f, (sy0 + sy1) * 0.5f);
                }
                page.image.setPixel(dstX + px, dstY + py, (a << 24) | 0x00FFFFFF);
            }
        }

        float inv = 1.0f / ATLAS_SIZE;
        GlyphEntry entry = new GlyphEntry(
                page.setup,
                dstX * inv, dstY * inv,
                (dstX + drawW) * inv, (dstY + drawH) * inv,
                (float) gxMin, (float) gyMin,
                (float) drawW, (float) drawH,
                adv100
        );

        page.cursorX += cellW + 2;
        page.rowHeight = Math.max(page.rowHeight, cellH);
        page.dirty = true;
        GLYPH_CACHE.put(cacheKey, entry);
        return entry;
    }

    private static int sampleBoxArea(MasterFont master, int bx0, int by0, int bx1, int by1,
                                     float sx0, float sy0, float sx1, float sy1) {
        float totalArea = (sx1 - sx0) * (sy1 - sy0);
        if (totalArea <= 0.0f) return 0;

        float cx0 = Math.max(bx0, sx0);
        float cy0 = Math.max(by0, sy0);
        float cx1 = Math.min(bx1, sx1);
        float cy1 = Math.min(by1, sy1);
        if (cx1 <= cx0 || cy1 <= cy0) return 0;

        int ix0 = (int) Math.floor(cx0);
        int iy0 = (int) Math.floor(cy0);
        int ix1 = Math.min(bx1 - 1, (int) Math.floor(cx1 - 1e-5f));
        int iy1 = Math.min(by1 - 1, (int) Math.floor(cy1 - 1e-5f));

        float sum = 0.0f;
        for (int iy = iy0; iy <= iy1; iy++) {
            float oy = Math.min(cy1, iy + 1.0f) - Math.max(cy0, (float) iy);
            if (oy <= 0.0f) continue;
            int row = iy * master.sheetW;
            for (int ix = ix0; ix <= ix1; ix++) {
                float ox = Math.min(cx1, ix + 1.0f) - Math.max(cx0, (float) ix);
                if (ox <= 0.0f) continue;
                int a = master.alpha[row + ix] & 0xFF;
                sum += a * ox * oy;
            }
        }
        int out = Math.round(sum / totalArea);
        return Math.max(0, Math.min(255, out));
    }

    private static int sampleBilinear(MasterFont master, int bx0, int by0, int bx1, int by1,
                                      float sx, float sy) {
        float fx = sx - 0.5f;
        float fy = sy - 0.5f;
        int x0 = (int) Math.floor(fx);
        int y0 = (int) Math.floor(fy);
        float tx = fx - x0;
        float ty = fy - y0;

        float a00 = readClampedGlyphAlpha(master, bx0, by0, bx1, by1, x0, y0);
        float a10 = readClampedGlyphAlpha(master, bx0, by0, bx1, by1, x0 + 1, y0);
        float a01 = readClampedGlyphAlpha(master, bx0, by0, bx1, by1, x0, y0 + 1);
        float a11 = readClampedGlyphAlpha(master, bx0, by0, bx1, by1, x0 + 1, y0 + 1);

        float top = a00 + (a10 - a00) * tx;
        float bot = a01 + (a11 - a01) * tx;
        int out = Math.round(top + (bot - top) * ty);
        return Math.max(0, Math.min(255, out));
    }

    private static float readClampedGlyphAlpha(MasterFont master, int bx0, int by0, int bx1, int by1, int x, int y) {
        if (x < bx0 || x >= bx1 || y < by0 || y >= by1) {
            return 0.0f;
        }
        return master.alpha[y * master.sheetW + x] & 0xFF;
    }

    private static GlyphEntry bakeFromJava2d(long cacheKey, int weightOrd, int codepoint,
                                             int bakeEmPx, float adv100) {
        Font font = getDerivedFallbackFont(weightOrd, codepoint, (float) bakeEmPx);
        if (font == null || sharedFrc == null) {
            return EMPTY_SPACE;
        }

        String ch = new String(Character.toChars(codepoint));
        GlyphVector gv = font.createGlyphVector(sharedFrc, ch);
        Rectangle2D vb = gv.getVisualBounds();
        if (vb.getWidth() <= 0.01 || vb.getHeight() <= 0.01) {
            GlyphEntry blank = new GlyphEntry(null, 0, 0, 0, 0, 0, 0, 0, 0, adv100);
            GLYPH_CACHE.put(cacheKey, blank);
            return blank;
        }

        int gxMin = (int) Math.floor(vb.getX()) - 1;
        int gyMin = (int) Math.floor(vb.getY()) - 1;
        int drawW = Math.max(2, (int) Math.ceil(vb.getX() + vb.getWidth()) + 1 - gxMin);
        int drawH = Math.max(2, (int) Math.ceil(vb.getY() + vb.getHeight()) + 1 - gyMin);
        if ((drawW & 1) != 0) drawW++;
        if ((drawH & 1) != 0) drawH++;

        int cellW = drawW + GLYPH_PAD * 2;
        int cellH = drawH + GLYPH_PAD * 2;
        AtlasPage page = allocateAtlasSpace(cellW, cellH);
        if (page == null) {
            return new GlyphEntry(null, 0, 0, 0, 0, 0, 0, 0, 0, adv100);
        }

        BufferedImage img = new BufferedImage(drawW, drawH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = img.createGraphics();
        applyAaHints(g2);
        g2.setFont(font);
        g2.setColor(Color.WHITE);
        g2.drawString(ch, -gxMin, -gyMin);
        g2.dispose();

        int dstX = page.cursorX + GLYPH_PAD;
        int dstY = page.cursorY + GLYPH_PAD;
        int[] pixels = img.getRGB(0, 0, drawW, drawH, null, 0, drawW);
        for (int py = 0; py < drawH; py++) {
            int row = py * drawW;
            for (int px = 0; px < drawW; px++) {
                int a = (pixels[row + px] >>> 24) & 0xFF;
                page.image.setPixel(dstX + px, dstY + py, (a << 24) | 0x00FFFFFF);
            }
        }

        float inv = 1.0f / ATLAS_SIZE;
        GlyphEntry entry = new GlyphEntry(
                page.setup,
                dstX * inv, dstY * inv,
                (dstX + drawW) * inv, (dstY + drawH) * inv,
                (float) gxMin, (float) gyMin,
                (float) drawW, (float) drawH,
                adv100
        );

        page.cursorX += cellW + 2;
        page.rowHeight = Math.max(page.rowHeight, cellH);
        page.dirty = true;
        GLYPH_CACHE.put(cacheKey, entry);
        return entry;
    }

    private static synchronized void flushDirtyAtlases() {
        for (AtlasPage page : ATLAS_PAGES) {
            page.flush();
        }
    }

    private static float getLogicalUnitScale(float sizePx) {
        return (sizePx * TORUS_VISUAL_SCALE) / REF_EM_UNITS;
    }

    public static float measureWidth(Weight weight, String text, float sizePx) {
        if (text == null || text.isEmpty()) return 0f;
        ensureInitialized();
        Weight w = weight != null ? weight : Weight.REGULAR;
        int wi = w.ordinal();
        int sizeTenths = Math.round(sizePx * 10.0f);
        if (text.length() <= 96) {
            MeasureKey mk = new MeasureKey(wi, sizeTenths, text);
            Float cached = MEASURE_CACHE.get(mk);
            if (cached != null) return cached;
        }

        float totalUnits = 0f;
        int prevCp = -1;
        int len = text.length();
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            totalUnits += getKerning100(wi, prevCp, cp);
            totalUnits += getAdvance100(wi, cp);
            prevCp = cp;
        }
        float result = totalUnits * getLogicalUnitScale(sizePx);
        if (text.length() <= 96) {
            MEASURE_CACHE.put(new MeasureKey(wi, sizeTenths, text), result);
        }
        return result;
    }

    public static void drawString(GuiGraphicsExtractor graphics, Weight weight, String text,
                                  float x, float y, float sizePx, int argb) {
        if (text == null || text.isEmpty() || ((argb >>> 24) & 0xFF) == 0) return;
        ensureInitialized();
        Weight w = weight != null ? weight : Weight.REGULAR;
        int wi = w.ordinal();

        Minecraft mc = Minecraft.getInstance();
        float guiScale = (mc != null && mc.getWindow() != null)
                ? (float) Math.max(1.0, mc.getWindow().getGuiScale())
                : 1.0f;

        float m00 = graphics.pose().m00();
        float m01 = graphics.pose().m01();
        float m10 = graphics.pose().m10();
        float m11 = graphics.pose().m11();
        float m20 = graphics.pose().m20();
        float m21 = graphics.pose().m21();

        float poseScaleX = Math.abs(m00) > 1e-4f ? Math.abs(m00) : (float) Math.hypot(m00, m01);
        float poseScaleY = Math.abs(m11) > 1e-4f ? Math.abs(m11) : (float) Math.hypot(m10, m11);
        if (poseScaleX < 1e-4f) poseScaleX = 1.0f;
        if (poseScaleY < 1e-4f) poseScaleY = 1.0f;

        float sx = m00 * guiScale;
        float sy = m11 * guiScale;
        float tx = m20 * guiScale;
        float ty = m21 * guiScale;
        boolean canSnapPhys = sx > 0.05f && sy > 0.05f
                && Math.abs(m01) < 1e-4f && Math.abs(m10) < 1e-4f;

        float physPerLogicalY = Math.max(0.25f, poseScaleY * guiScale);
        int targetPhysEm = Math.max(8, Math.min(120, Math.round(sizePx * TORUS_VISUAL_SCALE * physPerLogicalY)));
        int bakeEmPx = targetPhysEm * 2;

        float unitScale = getLogicalUnitScale(sizePx);
        float capLogical = MASTER_CAP_HEIGHTS[wi] * unitScale;
        float baselineY = y + (sizePx + capLogical) * 0.5f;
        float texToLogicalFallback = (sizePx * TORUS_VISUAL_SCALE) / bakeEmPx;

        boolean scoped = !ATLAS_PAGES.isEmpty() && GuiBatchHelper.isScopeActive();
        TextureSetup activeSetup = !ATLAS_PAGES.isEmpty() ? ATLAS_PAGES.get(0).setup : null;
        GuiBatchHelper.QuadCollector qc = scoped
                ? GuiBatchHelper.getFontCollector(graphics, activeSetup)
                : GuiBatchHelper.getScratchCollector();

        float penX = x;
        int prevCp = -1;
        int len = text.length();
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            penX += getKerning100(wi, prevCp, cp) * unitScale;

            GlyphEntry g = getOrBakeGlyph(w, bakeEmPx, cp);
            if (g.bmpW > 0 && g.bmpH > 0 && g.pageSetup != null) {
                if (!g.pageSetup.equals(activeSetup)) {
                    if (scoped) {
                        activeSetup = g.pageSetup;
                        qc = GuiBatchHelper.getFontCollector(graphics, activeSetup);
                    } else {
                        if (qc.size() > 0 && activeSetup != null) {
                            flushDirtyAtlases();
                            GuiBatchHelper.submitBatch(graphics, RenderPipelines.GUI_TEXTURED, activeSetup, qc);
                            qc.reset();
                        }
                        activeSetup = g.pageSetup;
                    }
                }

                float gx0, gy0, gx1, gy1;
                if (canSnapPhys) {
                    float physRatioXY = sx / sy;
                    float physX0 = Math.round((penX * sx + tx) + g.offX * 0.5f * physRatioXY);
                    float physY0 = Math.round((baselineY * sy + ty) + g.offY * 0.5f);
                    float physW = (g.bmpW * 0.5f) * physRatioXY;
                    float physH = g.bmpH * 0.5f;
                    gx0 = (physX0 - tx) / sx;
                    gy0 = (physY0 - ty) / sy;
                    gx1 = (physX0 + physW - tx) / sx;
                    gy1 = (physY0 + physH - ty) / sy;
                } else {
                    gx0 = penX + g.offX * texToLogicalFallback;
                    gy0 = baselineY + g.offY * texToLogicalFallback;
                    gx1 = gx0 + g.bmpW * texToLogicalFallback;
                    gy1 = gy0 + g.bmpH * texToLogicalFallback;
                }
                qc.addRect(gx0, gy0, gx1, gy1, g.u0, g.v0, g.u1, g.v1, argb);
            }

            penX += g.adv100 * unitScale;
            prevCp = cp;
        }

        flushDirtyAtlases();
        if (scoped) return;

        if (qc.size() > 0 && activeSetup != null) {
            if (GuiBatchHelper.submitBatch(graphics, RenderPipelines.GUI_TEXTURED, activeSetup, qc)) {
                return;
            }
        }

        if (ATLAS_PAGES.isEmpty() && mc != null && mc.font != null) {
            float fallbackScale = sizePx / 10.0f;
            graphics.pose().pushMatrix();
            graphics.pose().translate(x, y + sizePx * 0.12f);
            graphics.pose().scale(fallbackScale, fallbackScale);
            graphics.text(mc.font, text, 0, 0, argb, false);
            graphics.pose().popMatrix();
        }
    }

    public static void drawCenteredString(GuiGraphicsExtractor graphics, Weight weight, String text,
                                          float centerX, float y, float sizePx, int argb) {
        float w = measureWidth(weight, text, sizePx);
        drawString(graphics, weight, text, centerX - w * 0.5f, y, sizePx, argb);
    }

    public static float fitFontSize(Weight weight, String text, float maxWidth, float boxHeight,
                                      float preferredSize, float minSize, float maxSize) {
        float lo = Math.max(6.0f, minSize);
        float hi = Math.max(lo, maxSize);
        float target = preferredSize;
        if (boxHeight > 0.0f) {
            float heightTarget = Math.max(lo, Math.min(hi, boxHeight * 0.44f));
            target = Math.max(target, heightTarget);
        }
        target = Math.max(lo, Math.min(hi, target));

        if (text == null || text.isEmpty() || maxWidth <= 0.0f) {
            return target;
        }
        float measured = measureWidth(weight, text, target);
        if (measured > maxWidth) {
            target = Math.max(lo, target * (maxWidth / measured) * 0.98f);
            float recheck = measureWidth(weight, text, target);
            if (recheck > maxWidth && target > lo) {
                target = Math.max(lo, target * (maxWidth / recheck) * 0.98f);
            }
        }
        return target;
    }

    public static void drawFittedString(GuiGraphicsExtractor graphics, Weight weight, String text,
                                        float x, float boxY, float maxWidth, float boxHeight,
                                        float preferredSize, float minSize, float maxSize, int argb) {
        if (text == null || text.isEmpty()) return;
        float fitted = fitFontSize(weight, text, maxWidth, boxHeight, preferredSize, minSize, maxSize);
        String finalText = (maxWidth > 0.0f && measureWidth(weight, text, fitted) > maxWidth)
                ? trimToWidth(weight, text, maxWidth, fitted)
                : text;
        float drawY = boxHeight > 0.0f ? (boxY + (boxHeight - fitted) * 0.5f) : boxY;
        drawString(graphics, weight, finalText, x, drawY, fitted, argb);
    }

    public static void drawFittedCenteredString(GuiGraphicsExtractor graphics, Weight weight, String text,
                                                float centerX, float boxY, float maxWidth, float boxHeight,
                                                float preferredSize, float minSize, float maxSize, int argb) {
        if (text == null || text.isEmpty()) return;
        float fitted = fitFontSize(weight, text, maxWidth, boxHeight, preferredSize, minSize, maxSize);
        String finalText = (maxWidth > 0.0f && measureWidth(weight, text, fitted) > maxWidth)
                ? trimToWidth(weight, text, maxWidth, fitted)
                : text;
        float drawY = boxHeight > 0.0f ? (boxY + (boxHeight - fitted) * 0.5f) : boxY;
        drawCenteredString(graphics, weight, finalText, centerX, drawY, fitted, argb);
    }

    public static String trimToWidth(Weight weight, String text, float maxWidth, float sizePx) {
        if (text == null || text.isEmpty()) return text;
        ensureInitialized();
        Weight w = weight != null ? weight : Weight.REGULAR;
        int wi = w.ordinal();
        int wTenths = Math.round(maxWidth * 10.0f);
        int sTenths = Math.round(sizePx * 10.0f);
        TrimKey tk = new TrimKey(wi, wTenths, sTenths, text);
        String cached = TRIM_CACHE.get(tk);
        if (cached != null) return cached;

        String result;
        if (measureWidth(w, text, sizePx) <= maxWidth) {
            result = text;
        } else {
            float ellW = measureWidth(w, "...", sizePx);
            if (ellW >= maxWidth) {
                result = "";
            } else {
                StringBuilder sb = new StringBuilder();
                float acc = 0f;
                float unitScale = getLogicalUnitScale(sizePx);
                int prevCp = -1;
                int len = text.length();
                for (int i = 0; i < len; ) {
                    int cp = text.codePointAt(i);
                    int charCount = Character.charCount(cp);
                    float step = (getKerning100(wi, prevCp, cp) + getAdvance100(wi, cp)) * unitScale;
                    if (acc + step + ellW > maxWidth) {
                        sb.append("...");
                        break;
                    }
                    sb.appendCodePoint(cp);
                    acc += step;
                    prevCp = cp;
                    i += charCount;
                }
                result = sb.toString();
            }
        }
        TRIM_CACHE.put(tk, result);
        return result;
    }

    public static boolean isCjkCodePoint(int cp) {
        if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
            return true;
        }
        Character.UnicodeBlock block = Character.UnicodeBlock.of(cp);
        return block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION
                || block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
                || block == Character.UnicodeBlock.CJK_COMPATIBILITY_FORMS;
    }

    public static boolean containsCjk(String text) {
        if (text == null || text.isEmpty()) return false;
        int len = text.length();
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            if (isCjkCodePoint(cp)) return true;
            i += Character.charCount(cp);
        }
        return false;
    }

    public static float measureMixedWidth(Minecraft mc, String text, float cjkSizePx) {
        if (text == null || text.isEmpty() || mc == null || mc.font == null) return 0.0f;
        if (!containsCjk(text)) {
            return mc.font.width(text);
        }
        float total = 0.0f;
        int len = text.length();
        int segStart = 0;
        boolean segCjk = isCjkCodePoint(text.codePointAt(0));
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            boolean cjk = isCjkCodePoint(cp);
            if (cjk != segCjk) {
                String seg = text.substring(segStart, i);
                total += segCjk ? measureWidth(Weight.REGULAR, seg, cjkSizePx) : mc.font.width(seg);
                segStart = i;
                segCjk = cjk;
            }
            i += Character.charCount(cp);
        }
        if (segStart < len) {
            String seg = text.substring(segStart);
            total += segCjk ? measureWidth(Weight.REGULAR, seg, cjkSizePx) : mc.font.width(seg);
        }
        return total;
    }

    /**
     * Draws text using Minecraft's native font for non-CJK segments and TorusFontRenderer's
     * supersampled linear-filtered glyph atlas for CJK segments so scaled HUD text stays crisp.
     */
    public static void drawMixedText(GuiGraphicsExtractor graphics, Minecraft mc, String text,
                                     int x, int y, int argb, float cjkSizePx, float cjkYOffset) {
        if (graphics == null || mc == null || mc.font == null || text == null || text.isEmpty()) return;
        if (((argb >>> 24) & 0xFF) == 0) return;
        if (!containsCjk(text)) {
            graphics.text(mc.font, text, x, y, argb);
            return;
        }
        int shadowArgb = (argb & 0xFF000000) | ((argb & 0xFCFCFC) >> 2);
        float curX = (float) x;
        int len = text.length();
        int segStart = 0;
        boolean segCjk = isCjkCodePoint(text.codePointAt(0));
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            boolean cjk = isCjkCodePoint(cp);
            if (cjk != segCjk) {
                String seg = text.substring(segStart, i);
                if (segCjk) {
                    drawString(graphics, Weight.REGULAR, seg, curX + 0.75f, y + cjkYOffset + 0.75f, cjkSizePx, shadowArgb);
                    drawString(graphics, Weight.REGULAR, seg, curX, y + cjkYOffset, cjkSizePx, argb);
                    curX += measureWidth(Weight.REGULAR, seg, cjkSizePx);
                } else {
                    graphics.text(mc.font, seg, Math.round(curX), y, argb);
                    curX += mc.font.width(seg);
                }
                segStart = i;
                segCjk = cjk;
            }
            i += Character.charCount(cp);
        }
        if (segStart < len) {
            String seg = text.substring(segStart);
            if (segCjk) {
                drawString(graphics, Weight.REGULAR, seg, curX + 0.75f, y + cjkYOffset + 0.75f, cjkSizePx, shadowArgb);
                drawString(graphics, Weight.REGULAR, seg, curX, y + cjkYOffset, cjkSizePx, argb);
            } else {
                graphics.text(mc.font, seg, Math.round(curX), y, argb);
            }
        }
    }
}
