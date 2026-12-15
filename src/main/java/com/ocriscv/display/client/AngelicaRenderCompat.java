package com.ocriscv.display.client;

import java.lang.reflect.Method;

import net.minecraft.client.renderer.OpenGlHelper;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Client-side rendering compatibility helper for Vanilla OpenGL, LWJGL3ify, Angelica OpenGL,
 * Angelica Vulkan ({@code SDLGPURenderBackend}), and Iris/Sodium/Celeritas shader pipelines.
 *
 * <p>
 * Avoids deprecated OpenGL 1.1 attribute stacks and immediate-mode drawing by explicitly saving
 * and restoring tracked GL states through standard {@link GL11} and {@link OpenGlHelper} calls
 * that Angelica's GLSM ASM transformer intercepts and translates cleanly to Vulkan.
 */
@SideOnly(Side.CLIENT)
public final class AngelicaRenderCompat {

    /** Packed Minecraft 1.7.10 full-bright lightmap value ({@code sky=240, block=240}). */
    public static final int FULL_BRIGHT_PACKED = 0x00F000F0;

    /** Full-bright lightmap texture coordinate for {@link OpenGlHelper#setLightmapTextureCoords}. */
    public static final float FULL_BRIGHT_COORD = 240.0F;

    private static final String ANGELICA_GLSM_CLASS = "com.gtnewhorizons.angelica.glsm.GLStateManager";
    private static final boolean FORCE_FULL_UPLOAD_PROP = Boolean.getBoolean("ocriscv.screenT4.fullUpload");

    private static final boolean ANGELICA_PRESENT;
    private static final Method GLSM_IS_CURRENT;
    private static final Method GLSM_GET_BACKEND_NAME;

    static {
        boolean present = false;
        Method isCurrent = null;
        Method getBackendName = null;
        try {
            Class<?> glsm = Class.forName(ANGELICA_GLSM_CLASS);
            present = true;
            try {
                isCurrent = glsm.getMethod("isCurrent");
            } catch (Throwable ignored) {
                isCurrent = null;
            }
            try {
                getBackendName = glsm.getMethod("getRenderBackendName");
            } catch (Throwable ignored) {
                getBackendName = null;
            }
        } catch (Throwable ignored) {
            present = false;
        }
        ANGELICA_PRESENT = present;
        GLSM_IS_CURRENT = isCurrent;
        GLSM_GET_BACKEND_NAME = getBackendName;
    }

    private AngelicaRenderCompat() {}

    /**
     * Returns {@code true} if Angelica's {@code GLStateManager} is loaded in this client.
     */
    public static boolean isAngelicaPresent() {
        return ANGELICA_PRESENT;
    }

    /**
     * Returns the active render backend name reported by Angelica (for example {@code "SDLGPU"} or
     * {@code "LWJGL3"}), or {@code "Vanilla OpenGL"} when Angelica is absent.
     */
    public static String getRenderBackendName() {
        if (GLSM_GET_BACKEND_NAME != null) {
            try {
                Object name = GLSM_GET_BACKEND_NAME.invoke(null);
                if (name instanceof String && !((String) name).isEmpty()) {
                    return (String) name;
                }
            } catch (Throwable ignored) {
                // Fall through to default label.
            }
        }
        return ANGELICA_PRESENT ? "Angelica" : "Vanilla OpenGL";
    }

    /**
     * Returns {@code true} when Angelica reports an SDLGPU / Vulkan render backend.
     */
    public static boolean isVulkanBackend() {
        String name = getRenderBackendName();
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase();
        return lower.indexOf("vulkan") >= 0 || lower.indexOf("sdlgpu") >= 0;
    }

    /**
     * Returns {@code true} if the current thread holds an active OpenGL or Vulkan render context.
     * Falls back to {@code true} when Angelica is not present.
     */
    public static boolean isRenderContextCurrent() {
        if (GLSM_IS_CURRENT != null) {
            try {
                Object res = GLSM_IS_CURRENT.invoke(null);
                if (res instanceof Boolean) {
                    return ((Boolean) res).booleanValue();
                }
            } catch (Throwable ignored) {
                return true;
            }
        }
        return true;
    }

    /**
     * Returns {@code true} if full-frame texture upload mode was explicitly requested via
     * {@code -Docriscv.screenT4.fullUpload=true}.
     */
    public static boolean isFullUploadForcedByProperty() {
        return FORCE_FULL_UPLOAD_PROP;
    }

    /**
     * Enables or disables a single GL capability cleanly without touching the attribute stack.
     */
    public static void setEnabled(int cap, boolean enabled) {
        if (enabled) {
            GL11.glEnable(cap);
        } else {
            GL11.glDisable(cap);
        }
    }

    /**
     * Switches the active texture unit to {@link OpenGlHelper#defaultTexUnit} ({@code GL_TEXTURE0})
     * if needed and returns the previously active texture unit constant.
     */
    public static int pushDefaultTextureUnit() {
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        if (prevActive != OpenGlHelper.defaultTexUnit) {
            OpenGlHelper.setActiveTexture(OpenGlHelper.defaultTexUnit);
        }
        return prevActive;
    }

    /**
     * Restores the active texture unit previously returned by {@link #pushDefaultTextureUnit()}.
     */
    public static void popDefaultTextureUnit(int prevActive) {
        if (prevActive >= OpenGlHelper.defaultTexUnit && prevActive != OpenGlHelper.defaultTexUnit) {
            OpenGlHelper.setActiveTexture(prevActive);
        }
    }

    /**
     * Reusable explicit GL state snapshot for world TESR and 2D GUI rendering.
     *
     * <p>
     * Every query uses GLSM shadow-cached state under Angelica (zero GPU pipeline stall) and
     * restores every modified toggle, lightmap coordinate, color modulation, and texture binding
     * deterministically in {@link #restore()}.
     */
    @SideOnly(Side.CLIENT)
    public static final class SavedRenderState {

        private static final int VANILLA_PUSH_ATTRIB_MASK = GL11.GL_ENABLE_BIT | GL11.GL_TEXTURE_BIT
            | GL11.GL_CURRENT_BIT
            | GL11.GL_LIGHTING_BIT
            | GL11.GL_COLOR_BUFFER_BIT
            | GL11.GL_DEPTH_BUFFER_BIT;

        private boolean usedVanillaPushAttrib;
        private int prevActiveTexture = OpenGlHelper.defaultTexUnit;
        private int prevTextureBinding2D;
        private boolean wasLighting;
        private boolean wasTexture2D;
        private boolean wasBlend;
        private boolean wasCullFace;
        private boolean wasAlphaTest;
        private boolean wasDepthTest;
        private float prevBrightnessX;
        private float prevBrightnessY;
        private boolean savedLightmap;

        /**
         * Captures current tracked GL state and switches to texture unit 0.
         *
         * @param includeLightmap {@code true} when the caller will modify lightmap texture coords
         */
        public void capture(boolean includeLightmap) {
            this.savedLightmap = includeLightmap;
            if (includeLightmap) {
                this.prevBrightnessX = OpenGlHelper.lastBrightnessX;
                this.prevBrightnessY = OpenGlHelper.lastBrightnessY;
            }
            if (!ANGELICA_PRESENT) {
                // Vanilla OpenGL: avoid 8x synchronous glGetInteger/glIsEnabled pipeline stalls per frame.
                this.usedVanillaPushAttrib = true;
                GL11.glPushAttrib(VANILLA_PUSH_ATTRIB_MASK);
                OpenGlHelper.setActiveTexture(OpenGlHelper.defaultTexUnit);
                return;
            }
            this.usedVanillaPushAttrib = false;
            this.prevActiveTexture = pushDefaultTextureUnit();
            this.prevTextureBinding2D = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            this.wasLighting = GL11.glIsEnabled(GL11.GL_LIGHTING);
            this.wasTexture2D = GL11.glIsEnabled(GL11.GL_TEXTURE_2D);
            this.wasBlend = GL11.glIsEnabled(GL11.GL_BLEND);
            this.wasCullFace = GL11.glIsEnabled(GL11.GL_CULL_FACE);
            this.wasAlphaTest = GL11.glIsEnabled(GL11.GL_ALPHA_TEST);
            this.wasDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        }

        /**
         * Restores all captured GL state cleanly. Safe to call in a {@code finally} block.
         */
        public void restore() {
            if (this.savedLightmap) {
                OpenGlHelper
                    .setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, this.prevBrightnessX, this.prevBrightnessY);
            }
            if (this.usedVanillaPushAttrib) {
                this.usedVanillaPushAttrib = false;
                GL11.glPopAttrib();
                return;
            }
            OpenGlHelper.setActiveTexture(OpenGlHelper.defaultTexUnit);
            setEnabled(GL11.GL_LIGHTING, this.wasLighting);
            setEnabled(GL11.GL_TEXTURE_2D, this.wasTexture2D);
            setEnabled(GL11.GL_BLEND, this.wasBlend);
            setEnabled(GL11.GL_CULL_FACE, this.wasCullFace);
            setEnabled(GL11.GL_ALPHA_TEST, this.wasAlphaTest);
            setEnabled(GL11.GL_DEPTH_TEST, this.wasDepthTest);
            GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, this.prevTextureBinding2D);
            popDefaultTextureUnit(this.prevActiveTexture);
        }
    }

    /**
     * Guards tightly-packed 4-byte-per-pixel RGBA8 texture uploads against leaked unpack stride or
     * skip offsets without mutating default unpack alignment (preserving Angelica Vulkan's
     * zero-copy upload fast path).
     */
    @SideOnly(Side.CLIENT)
    public static final class PixelUnpackGuard {

        private boolean usedVanillaClientAttrib;
        private int prevRowLength;
        private int prevSkipPixels;
        private int prevSkipRows;

        /**
         * Ensures unpack row length and skip offsets are zero. When they are already zero (the
         * standard case), zero {@code glPixelStorei} calls are emitted under Angelica GLSM; on
         * Vanilla OpenGL, uses client-side {@code glPushClientAttrib} to avoid synchronous
         * {@code glGetInteger} stalls.
         */
        public void begin() {
            if (!ANGELICA_PRESENT) {
                this.usedVanillaClientAttrib = true;
                GL11.glPushClientAttrib(GL11.GL_CLIENT_PIXEL_STORE_BIT);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
                return;
            }
            this.usedVanillaClientAttrib = false;
            this.prevRowLength = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
            this.prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
            this.prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
            if (this.prevRowLength != 0) {
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
            }
            if (this.prevSkipPixels != 0) {
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
            }
            if (this.prevSkipRows != 0) {
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
            }
        }

        /**
         * Restores any unpack row/skip parameters that were non-zero prior to {@link #begin()}.
         */
        public void end() {
            if (this.usedVanillaClientAttrib) {
                this.usedVanillaClientAttrib = false;
                GL11.glPopClientAttrib();
                return;
            }
            if (this.prevRowLength != 0) {
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, this.prevRowLength);
                this.prevRowLength = 0;
            }
            if (this.prevSkipPixels != 0) {
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, this.prevSkipPixels);
                this.prevSkipPixels = 0;
            }
            if (this.prevSkipRows != 0) {
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, this.prevSkipRows);
                this.prevSkipRows = 0;
            }
        }
    }
}
