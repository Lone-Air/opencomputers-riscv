package com.ocriscv.display.client;

import java.nio.ByteBuffer;

import net.minecraft.client.renderer.texture.TextureUtil;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import com.ocriscv.display.NativeVideoBridge;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4DirectSwapchain;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Client-only dynamic 2D RGBA8 texture backing a {@link ScreenT4Buffer}.
 *
 * <p>
 * Designed for full compatibility with Vanilla OpenGL, LWJGL3ify, Angelica OpenGL, and Angelica
 * Vulkan ({@code SDLGPURenderBackend}):
 * <ul>
 * <li>Allocates a single-level ({@code BASE_LEVEL=0, MAX_LEVEL=0}) {@code GL_RGBA8} texture via
 * {@link TextureUtil#glGenTextures()} and {@code GL_RGBA} / {@code GL_UNSIGNED_BYTE} pixel data
 * mapping directly to {@code VK_FORMAT_R8G8B8A8_UNORM} with zero mipmap completeness issues.</li>
 * <li>Keeps default 4-byte row packing untouched (every RGBA8 pixel is 4 bytes, so every row width
 * {@code tw * 4} is natively 4-byte aligned), hitting Angelica Vulkan's zero-copy upload path.</li>
 * <li>Uploads dirty {@code 32x32} tiles via {@code glTexSubImage2D} using a reusable 4 KiB direct
 * {@link ByteBuffer}, automatically coalescing into a single full-frame {@code glTexSubImage2D}
 * when a frame dirties an entire screen burst or when full-frame upload mode is enabled.</li>
 * </ul>
 */
@SideOnly(Side.CLIENT)
public final class ScreenT4ClientTexture {

    private final int[] fullMetaScratch = new int[3];
    private final int[] bandMetaScratch = new int[5];
    private final ScreenT4DirectSwapchain.ClaimedFrame claimedFrameScratch = new ScreenT4DirectSwapchain.ClaimedFrame();
    private final AngelicaRenderCompat.PixelUnpackGuard unpackGuard = new AngelicaRenderCompat.PixelUnpackGuard();

    private ByteBuffer fullUploadBuf;
    private int glTexId;
    private int texWidth;
    private int texHeight;
    private int lastResGen = -1;
    private int lastDirectResGen = -1;
    private long lastDirectFrameSeq = -1L;
    private ScreenT4DirectSwapchain lastDirectSwapchain;
    private boolean lastSyncedViaDirect;
    private boolean lastSyncedViaH264;
    private boolean smoothFilter;
    private boolean filterDirty = true;
    private boolean forceFullUpload = AngelicaRenderCompat.isFullUploadForcedByProperty();

    public int getGlTexId() {
        return glTexId;
    }

    public int getTexWidth() {
        return texWidth;
    }

    public int getTexHeight() {
        return texHeight;
    }

    public boolean isSmoothFilter() {
        return smoothFilter;
    }

    public boolean isLastSyncedViaH264() {
        return lastSyncedViaH264;
    }

    /**
     * Toggles nearest (crisp) vs linear (smooth) texture filtering. The sampler parameter update is
     * applied safely on the next render sync so input callbacks never mutate GPU state outside a
     * render frame.
     */
    public void setSmoothFilter(boolean smooth) {
        if (this.smoothFilter == smooth) {
            return;
        }
        this.smoothFilter = smooth;
        this.filterDirty = true;
    }

    public boolean isForceFullUpload() {
        return forceFullUpload;
    }

    /**
     * Enables or disables single-call full-frame {@code glTexSubImage2D} fallback uploads instead
     * of per-tile partial uploads.
     */
    public void setForceFullUpload(boolean forceFullUpload) {
        this.forceFullUpload = forceFullUpload;
    }

    private void applyBaseTextureParams() {
        int mode = smoothFilter ? GL11.GL_LINEAR : GL11.GL_NEAREST;
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, mode);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, mode);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        this.filterDirty = false;
    }

    private void applyFilterParamsIfDirty() {
        if (!this.filterDirty) {
            return;
        }
        int mode = smoothFilter ? GL11.GL_LINEAR : GL11.GL_NEAREST;
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, mode);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, mode);
        this.filterDirty = false;
    }

    /**
     * Synchronizes texture allocation and dirty pixels without altering the caller's active texture
     * unit or bound 2D texture. Ideal for running before GUI draw calls so Vulkan does not split
     * a render pass for a mid-pass copy pass.
     */
    public void syncOnly(ScreenT4Buffer buffer) {
        if (buffer == null) {
            return;
        }
        int prevActive = AngelicaRenderCompat.pushDefaultTextureUnit();
        int prevBound = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            syncOnDefaultUnit(buffer);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevBound);
            AngelicaRenderCompat.popDefaultTextureUnit(prevActive);
        }
    }

    /**
     * Ensures the GPU texture matches {@code buffer}'s resolution, uploads any dirty pixels, and
     * leaves this texture bound to {@code GL_TEXTURE_2D} on {@code GL_TEXTURE0}.
     */
    public void syncAndBind(ScreenT4Buffer buffer) {
        if (buffer == null) {
            return;
        }
        AngelicaRenderCompat.pushDefaultTextureUnit();
        syncOnDefaultUnit(buffer);
    }

    /**
     * Claims any ready tear-free frame from a same-JVM singleplayer {@link ScreenT4DirectSwapchain}
     * and uploads the coalesced dirty scanline band {@code [dirtyMinY .. dirtyMaxY]} in ONE single
     * {@code glTexSubImage2D} call (or {@code glTexImage2D} on dimension change) without altering
     * the caller's active texture unit or bound 2D texture.
     *
     * @return {@code true} if the GPU texture now holds a valid direct-swapchain frame
     */
    public boolean syncFromDirectSwapchain(ScreenT4DirectSwapchain swapchain, ScreenT4Buffer screenBuffer) {
        return syncOnlyFromDirectSwapchain(swapchain, screenBuffer);
    }

    /**
     * Pre-draw direct swapchain sync preserving the caller's active texture unit and bound 2D
     * texture (ideal for {@link GuiScreenT4} so Vulkan keeps GUI quads in one contiguous render
     * pass).
     */
    public boolean syncOnlyFromDirectSwapchain(ScreenT4DirectSwapchain swapchain, ScreenT4Buffer screenBuffer) {
        if (swapchain == null || !swapchain.isActive()) {
            return false;
        }
        int prevActive = AngelicaRenderCompat.pushDefaultTextureUnit();
        int prevBound = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            return syncOnDefaultUnitFromDirect(swapchain, screenBuffer);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevBound);
            AngelicaRenderCompat.popDefaultTextureUnit(prevActive);
        }
    }

    /**
     * Direct swapchain sync leaving this texture bound to {@code GL_TEXTURE_2D} on
     * {@code GL_TEXTURE0} (used by {@link TileEntityScreenT4Renderer}).
     */
    public boolean syncAndBindFromDirectSwapchain(ScreenT4DirectSwapchain swapchain, ScreenT4Buffer screenBuffer) {
        if (swapchain == null || !swapchain.isActive()) {
            return false;
        }
        AngelicaRenderCompat.pushDefaultTextureUnit();
        return syncOnDefaultUnitFromDirect(swapchain, screenBuffer);
    }

    private boolean syncOnDefaultUnitFromDirect(ScreenT4DirectSwapchain swapchain, ScreenT4Buffer screenBuffer) {
        boolean sameSwapchain = (this.lastDirectSwapchain == swapchain);
        boolean needFull = (glTexId == 0 || !lastSyncedViaDirect || !sameSwapchain);
        long prevSeq = sameSwapchain ? this.lastDirectFrameSeq : -1L;
        int prevResGen = sameSwapchain ? this.lastDirectResGen : -1;
        if (!swapchain.claimFrame(claimedFrameScratch, prevSeq, prevResGen, needFull)) {
            if (glTexId != 0 && lastSyncedViaDirect && sameSwapchain && swapchain.isActive()) {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexId);
                applyFilterParamsIfDirty();
                return true;
            }
            return false;
        }
        int w = claimedFrameScratch.width;
        int h = claimedFrameScratch.height;
        int resGen = claimedFrameScratch.resGen;
        long frameSeq = claimedFrameScratch.frameSeq;
        int[] srcPixels = claimedFrameScratch.pixels;
        if (srcPixels == null || w <= 0 || h <= 0 || srcPixels.length < w * h) {
            return glTexId != 0 && lastSyncedViaDirect && sameSwapchain && swapchain.isActive();
        }

        if (screenBuffer != null) {
            screenBuffer.ensurePixelDimensions(w, h);
        }

        boolean realloc = (glTexId == 0 || texWidth != w || texHeight != h
            || lastDirectResGen != resGen
            || !lastSyncedViaDirect
            || lastSyncedViaH264
            || !sameSwapchain);
        if (realloc) {
            ByteBuffer fullBuf = ensureFullUploadBuffer(w, h);
            packXrgbBandToRgba(srcPixels, w, 0, h, fullBuf);

            boolean createdNewTex = false;
            int targetTexId = glTexId;
            if (targetTexId == 0) {
                targetTexId = TextureUtil.glGenTextures();
                createdNewTex = true;
            }
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, targetTexId);
            applyBaseTextureParams();
            unpackGuard.begin();
            try {
                GL11.glTexImage2D(
                    GL11.GL_TEXTURE_2D,
                    0,
                    GL11.GL_RGBA8,
                    w,
                    h,
                    0,
                    GL11.GL_RGBA,
                    GL11.GL_UNSIGNED_BYTE,
                    fullBuf);
                glTexId = targetTexId;
                texWidth = w;
                texHeight = h;
                lastDirectResGen = resGen;
                lastDirectFrameSeq = frameSeq;
                lastDirectSwapchain = swapchain;
                lastSyncedViaDirect = true;
                lastSyncedViaH264 = false;
            } catch (RuntimeException e) {
                if (createdNewTex && targetTexId != 0 && AngelicaRenderCompat.isRenderContextCurrent()) {
                    TextureUtil.deleteTexture(targetTexId);
                } else if (!createdNewTex) {
                    dispose();
                }
                throw e;
            } finally {
                unpackGuard.end();
            }
            return true;
        }

        GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexId);
        applyFilterParamsIfDirty();

        int minY = forceFullUpload ? 0 : Math.max(0, Math.min(h - 1, claimedFrameScratch.dirtyMinY));
        int maxY = forceFullUpload ? (h - 1) : Math.max(minY, Math.min(h - 1, claimedFrameScratch.dirtyMaxY));
        int bandH = maxY - minY + 1;
        ByteBuffer bandBuf = ensureFullUploadBuffer(w, h);
        packXrgbBandToRgba(srcPixels, w, minY, bandH, bandBuf);

        unpackGuard.begin();
        try {
            GL11.glTexSubImage2D(
                GL11.GL_TEXTURE_2D,
                0,
                0,
                minY,
                w,
                bandH,
                GL11.GL_RGBA,
                GL11.GL_UNSIGNED_BYTE,
                bandBuf);
            lastDirectResGen = resGen;
            lastDirectFrameSeq = frameSeq;
        } finally {
            unpackGuard.end();
        }
        return true;
    }

    /**
     * Zero-copy direct {@code RGBA8} texture upload for decoded H.264 frames ({@code GL_RGBA8},
     * {@code BASE_LEVEL=0}, {@code MAX_LEVEL=0}, {@code GL_UNPACK_ROW_LENGTH=0},
     * {@link AngelicaRenderCompat.PixelUnpackGuard}) while preserving the caller's active texture
     * unit and bound 2D texture (100% Angelica OpenGL &amp; Vulkan safe).
     */
    public boolean uploadRgbaDirect(ByteBuffer rgbaDirect, int w, int h, int dirtyMinY, int dirtyMaxY) {
        if (rgbaDirect == null || !rgbaDirect.isDirect() || w <= 0 || h <= 0) {
            return false;
        }
        int prevActive = AngelicaRenderCompat.pushDefaultTextureUnit();
        int prevBound = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            return uploadOnDefaultUnitRgbaDirect(rgbaDirect, w, h, dirtyMinY, dirtyMaxY);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevBound);
            AngelicaRenderCompat.popDefaultTextureUnit(prevActive);
        }
    }

    /**
     * Zero-copy direct {@code RGBA8} texture upload leaving this texture bound to
     * {@code GL_TEXTURE_2D} on {@code GL_TEXTURE0} (used by {@link TileEntityScreenT4Renderer}).
     */
    public boolean uploadAndBindRgbaDirect(ByteBuffer rgbaDirect, int w, int h, int dirtyMinY, int dirtyMaxY) {
        if (rgbaDirect == null || !rgbaDirect.isDirect() || w <= 0 || h <= 0) {
            return false;
        }
        AngelicaRenderCompat.pushDefaultTextureUnit();
        return uploadOnDefaultUnitRgbaDirect(rgbaDirect, w, h, dirtyMinY, dirtyMaxY);
    }

    /**
     * Reuses the already-uploaded H.264 direct texture without re-uploading when no new frame has
     * arrived, updating sampler filter parameters if toggled and optionally leaving the texture
     * bound on {@code GL_TEXTURE0}.
     */
    public boolean keepBoundIfH264Synced(boolean leaveBound) {
        if (glTexId == 0 || !lastSyncedViaH264) {
            return false;
        }
        if (leaveBound) {
            AngelicaRenderCompat.pushDefaultTextureUnit();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexId);
            applyFilterParamsIfDirty();
            return true;
        }
        if (this.filterDirty) {
            int prevActive = AngelicaRenderCompat.pushDefaultTextureUnit();
            int prevBound = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            try {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexId);
                applyFilterParamsIfDirty();
            } finally {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevBound);
                AngelicaRenderCompat.popDefaultTextureUnit(prevActive);
            }
        }
        return true;
    }

    private boolean uploadOnDefaultUnitRgbaDirect(ByteBuffer rgbaDirect, int w, int h, int dirtyMinY, int dirtyMaxY) {
        int fullBytes = w * h * 4;
        if (rgbaDirect.capacity() < fullBytes) {
            return false;
        }
        boolean realloc = (glTexId == 0 || texWidth != w || texHeight != h || !lastSyncedViaH264);
        if (realloc) {
            ByteBuffer fullView = rgbaDirect.duplicate();
            fullView.position(0);
            fullView.limit(fullBytes);

            boolean createdNewTex = false;
            int targetTexId = glTexId;
            if (targetTexId == 0) {
                targetTexId = TextureUtil.glGenTextures();
                createdNewTex = true;
            }
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, targetTexId);
            applyBaseTextureParams();
            unpackGuard.begin();
            try {
                GL11.glTexImage2D(
                    GL11.GL_TEXTURE_2D,
                    0,
                    GL11.GL_RGBA8,
                    w,
                    h,
                    0,
                    GL11.GL_RGBA,
                    GL11.GL_UNSIGNED_BYTE,
                    fullView);
                glTexId = targetTexId;
                texWidth = w;
                texHeight = h;
                lastSyncedViaDirect = false;
                lastDirectResGen = -1;
                lastDirectFrameSeq = -1L;
                lastDirectSwapchain = null;
                lastSyncedViaH264 = true;
            } catch (RuntimeException e) {
                if (createdNewTex && targetTexId != 0 && AngelicaRenderCompat.isRenderContextCurrent()) {
                    TextureUtil.deleteTexture(targetTexId);
                } else if (!createdNewTex) {
                    dispose();
                }
                throw e;
            } finally {
                unpackGuard.end();
            }
            return true;
        }

        GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexId);
        applyFilterParamsIfDirty();

        int minY = forceFullUpload ? 0 : Math.max(0, Math.min(h - 1, dirtyMinY));
        int maxY = forceFullUpload ? (h - 1) : Math.max(minY, Math.min(h - 1, dirtyMaxY));
        int bandH = maxY - minY + 1;
        int startByte = minY * w * 4;
        int endByte = (maxY + 1) * w * 4;
        if (endByte > rgbaDirect.capacity()) {
            return false;
        }
        ByteBuffer bandView = rgbaDirect.duplicate();
        bandView.position(startByte);
        bandView.limit(endByte);

        unpackGuard.begin();
        try {
            GL11.glTexSubImage2D(
                GL11.GL_TEXTURE_2D,
                0,
                0,
                minY,
                w,
                bandH,
                GL11.GL_RGBA,
                GL11.GL_UNSIGNED_BYTE,
                bandView);
        } finally {
            unpackGuard.end();
        }
        return true;
    }

    private static void packXrgbBandToRgba(int[] srcXrgb, int width, int startY, int bandH, ByteBuffer dst) {
        NativeVideoBridge.packXrgbToRgbaDirect(srcXrgb, startY * width, width, bandH, width, dst);
    }

    private void syncOnDefaultUnit(ScreenT4Buffer buffer) {
        int w = buffer.getWidth();
        int h = buffer.getHeight();
        int resGen = buffer.getResolutionGeneration();

        boolean exitingDirectOrH264 = this.lastSyncedViaDirect || this.lastSyncedViaH264;
        if (exitingDirectOrH264) {
            this.lastSyncedViaDirect = false;
            this.lastSyncedViaH264 = false;
            this.lastDirectResGen = -1;
            this.lastDirectFrameSeq = -1L;
            this.lastDirectSwapchain = null;
        }

        if (glTexId == 0 || exitingDirectOrH264 || texWidth != w || texHeight != h || lastResGen != resGen) {
            reallocateTexture(buffer, w, h, resGen);
            return;
        }

        GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexId);
        applyFilterParamsIfDirty();

        if (!buffer.hasDirtyTiles()) {
            return;
        }

        if (forceFullUpload) {
            uploadFullSubImage(buffer, w, h);
            return;
        }

        // Single-call dirty-band glTexSubImage2D upload (zero per-frame heap allocs, GL_UNPACK_ROW_LENGTH=0,
        // 4-byte-aligned rows, 1 Vulkan copy pass per frame — 100% Angelica OpenGL & Vulkan safe!).
        ByteBuffer bandBuf = ensureFullUploadBuffer(w, h);
        if (!buffer.copyDirtyBandRgbaAndClearDirty(bandBuf, bandMetaScratch)) {
            int curW = bandMetaScratch[0];
            int curH = bandMetaScratch[1];
            int curGen = bandMetaScratch[2];
            int minY = bandMetaScratch[3];
            if (curGen != lastResGen || curW != texWidth || curH != texHeight) {
                reallocateTexture(buffer, curW, curH, curGen);
            } else if (minY >= 0 && curW > 0 && curH > 0) {
                bandBuf = ensureFullUploadBuffer(curW, curH);
                if (buffer.copyDirtyBandRgbaAndClearDirty(bandBuf, bandMetaScratch)) {
                    uploadBandSubImage(buffer, bandBuf, bandMetaScratch);
                }
            }
            return;
        }

        uploadBandSubImage(buffer, bandBuf, bandMetaScratch);
    }

    private void uploadBandSubImage(ScreenT4Buffer buffer, ByteBuffer bandBuf, int[] meta) {
        int copiedW = meta[0];
        int copiedH = meta[1];
        int copiedGen = meta[2];
        int dirtyMinY = meta[3];
        int dirtyMaxY = meta[4];
        if (copiedGen != lastResGen || copiedW != texWidth || copiedH != texHeight) {
            reallocateTexture(buffer, copiedW, copiedH, copiedGen);
            return;
        }
        if (dirtyMinY < 0 || dirtyMaxY < dirtyMinY || dirtyMaxY >= texHeight) {
            return;
        }
        int dirtyH = dirtyMaxY - dirtyMinY + 1;
        int expectedBytes = copiedW * dirtyH * 4;
        if (bandBuf.remaining() < expectedBytes) {
            return;
        }
        unpackGuard.begin();
        try {
            GL11.glTexSubImage2D(
                GL11.GL_TEXTURE_2D,
                0,
                0,
                dirtyMinY,
                copiedW,
                dirtyH,
                GL11.GL_RGBA,
                GL11.GL_UNSIGNED_BYTE,
                bandBuf);
        } finally {
            unpackGuard.end();
        }
    }

    private ByteBuffer ensureFullUploadBuffer(int w, int h) {
        int required = w * h * 4;
        if (fullUploadBuf == null || fullUploadBuf.capacity() < required) {
            fullUploadBuf = BufferUtils.createByteBuffer(required);
        }
        return fullUploadBuf;
    }

    private void uploadFullSubImage(ScreenT4Buffer buffer, int w, int h) {
        ByteBuffer fullBuf = ensureFullUploadBuffer(w, h);
        if (!buffer.copyFullFrameRgbaAndClearDirty(fullBuf, fullMetaScratch)) {
            // Concurrent resolution increase; reallocate cleanly on current dimensions without dropping dirty bits.
            reallocateTexture(buffer, fullMetaScratch[0], fullMetaScratch[1], fullMetaScratch[2]);
            return;
        }
        int copiedW = fullMetaScratch[0];
        int copiedH = fullMetaScratch[1];
        int copiedGen = fullMetaScratch[2];
        int expectedBytes = w * h * 4;
        if (copiedGen != lastResGen || copiedW != w || copiedH != h || fullBuf.remaining() != expectedBytes) {
            reallocateTexture(buffer, copiedW, copiedH, copiedGen);
            return;
        }

        unpackGuard.begin();
        try {
            GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, fullBuf);
        } finally {
            unpackGuard.end();
        }
    }

    private void reallocateTexture(ScreenT4Buffer buffer, int w, int h, int resGen) {
        int curW = w;
        int curH = h;
        int curGen = resGen;
        ByteBuffer fullBuf = null;
        boolean copied = false;
        for (int attempt = 0; attempt < 3; attempt++) {
            fullBuf = ensureFullUploadBuffer(curW, curH);
            if (buffer.copyFullFrameRgbaAndClearDirty(fullBuf, fullMetaScratch)) {
                curW = fullMetaScratch[0];
                curH = fullMetaScratch[1];
                curGen = fullMetaScratch[2];
                if (curW > 0 && curH > 0 && fullBuf.remaining() == curW * curH * 4) {
                    copied = true;
                    break;
                }
            }
            curW = Math.max(ScreenT4Buffer.MIN_WIDTH, fullMetaScratch[0]);
            curH = Math.max(ScreenT4Buffer.MIN_HEIGHT, fullMetaScratch[1]);
            curGen = fullMetaScratch[2];
        }
        if (!copied || fullBuf == null || fullBuf.remaining() != curW * curH * 4) {
            return;
        }

        boolean createdNewTex = false;
        int targetTexId = glTexId;
        if (targetTexId == 0) {
            targetTexId = TextureUtil.glGenTextures();
            createdNewTex = true;
        }

        GL11.glBindTexture(GL11.GL_TEXTURE_2D, targetTexId);
        // Set BASE_LEVEL=0 and MAX_LEVEL=0 BEFORE glTexImage2D so Vulkan allocates exactly 1 mip
        // level and never reports mipmap incompleteness.
        applyBaseTextureParams();

        unpackGuard.begin();
        try {
            GL11.glTexImage2D(
                GL11.GL_TEXTURE_2D,
                0,
                GL11.GL_RGBA8,
                curW,
                curH,
                0,
                GL11.GL_RGBA,
                GL11.GL_UNSIGNED_BYTE,
                fullBuf);
            glTexId = targetTexId;
            texWidth = curW;
            texHeight = curH;
            lastResGen = curGen;
        } catch (RuntimeException e) {
            if (createdNewTex && targetTexId != 0 && AngelicaRenderCompat.isRenderContextCurrent()) {
                TextureUtil.deleteTexture(targetTexId);
            } else if (!createdNewTex) {
                dispose();
            }
            throw e;
        } finally {
            unpackGuard.end();
        }
    }

    public void bind() {
        if (glTexId != 0) {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexId);
        }
    }

    /**
     * Releases the GPU texture cleanly (must be invoked on the client render thread with an active
     * graphics context).
     */
    public void dispose() {
        int id = glTexId;
        glTexId = 0;
        texWidth = 0;
        texHeight = 0;
        lastResGen = -1;
        lastDirectResGen = -1;
        lastDirectFrameSeq = -1L;
        lastDirectSwapchain = null;
        lastSyncedViaDirect = false;
        lastSyncedViaH264 = false;
        filterDirty = true;
        fullUploadBuf = null;
        if (id != 0 && AngelicaRenderCompat.isRenderContextCurrent()) {
            TextureUtil.deleteTexture(id);
        }
    }
}
