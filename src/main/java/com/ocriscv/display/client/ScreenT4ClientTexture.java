package com.ocriscv.display.client;

import java.nio.ByteBuffer;
import java.util.List;

import net.minecraft.client.renderer.texture.TextureUtil;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import com.ocriscv.display.ScreenT4Buffer;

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

    private final ByteBuffer tileUploadBuf = BufferUtils
        .createByteBuffer(ScreenT4Buffer.TILE_SIZE * ScreenT4Buffer.TILE_SIZE * 4);
    private final int[] tileRectScratch = new int[4];
    private final int[] fullMetaScratch = new int[3];
    private final AngelicaRenderCompat.PixelUnpackGuard unpackGuard = new AngelicaRenderCompat.PixelUnpackGuard();

    private ByteBuffer fullUploadBuf;
    private int glTexId;
    private int texWidth;
    private int texHeight;
    private int lastResGen = -1;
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

    private void syncOnDefaultUnit(ScreenT4Buffer buffer) {
        int w = buffer.getWidth();
        int h = buffer.getHeight();
        int resGen = buffer.getResolutionGeneration();

        if (glTexId == 0 || texWidth != w || texHeight != h || lastResGen != resGen) {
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

        int totalTiles = buffer.getTotalTiles();
        int[] dirty = buffer.drainDirtyTileIndices(totalTiles);
        if (dirty.length == 0) {
            return;
        }

        List<int[]> rects = ScreenT4Buffer.coalesceDirtyTiles(dirty, buffer.getTilesX(), buffer.getTilesY(), w, h);
        if (rects.isEmpty()) {
            return;
        }

        // Single full-frame coalesced upload when dirty area exceeds 65%
        if (rects.size() == 1) {
            int[] only = rects.get(0);
            if (only[0] == 0 && only[1] == 0 && only[2] == w && only[3] == h) {
                uploadFullSubImage(buffer, w, h);
                return;
            }
        }

        unpackGuard.begin();
        try {
            if (dirty.length <= 8) {
                // Fast individual tile path (zero heap allocation, <= 4 KiB per tile)
                for (int i = 0; i < dirty.length; i++) {
                    if (buffer.getResolutionGeneration() != lastResGen) {
                        break;
                    }
                    if (!buffer.copyTileRgba(dirty[i], tileUploadBuf, tileRectScratch)) {
                        continue;
                    }
                    int rx = tileRectScratch[0];
                    int ry = tileRectScratch[1];
                    int rw = tileRectScratch[2];
                    int rh = tileRectScratch[3];
                    if (rx < 0 || ry < 0 || rw <= 0 || rh <= 0 || rx + rw > texWidth || ry + rh > texHeight) {
                        continue;
                    }
                    if (tileUploadBuf.remaining() < rw * rh * 4) {
                        continue;
                    }
                    GL11.glTexSubImage2D(
                        GL11.GL_TEXTURE_2D,
                        0,
                        rx,
                        ry,
                        rw,
                        rh,
                        GL11.GL_RGBA,
                        GL11.GL_UNSIGNED_BYTE,
                        tileUploadBuf);
                }
            } else {
                // Coalesced horizontal-strip / dirty-bbox uploads (<= 8 GL copy commands, zero-copy Vulkan safe!)
                for (int i = 0; i < rects.size(); i++) {
                    if (buffer.getResolutionGeneration() != lastResGen) {
                        break;
                    }
                    int[] rect = rects.get(i);
                    int rx = rect[0];
                    int ry = rect[1];
                    int rw = rect[2];
                    int rh = rect[3];
                    if (rx < 0 || ry < 0 || rw <= 0 || rh <= 0 || rx + rw > texWidth || ry + rh > texHeight) {
                        continue;
                    }
                    int neededBytes = rw * rh * 4;
                    ByteBuffer uploadBuf = (neededBytes <= tileUploadBuf.capacity()) ? tileUploadBuf
                        : ensureFullUploadBuffer(rw, rh);
                    if (!buffer.copyRectRgba(rx, ry, rw, rh, uploadBuf)) {
                        continue;
                    }
                    if (uploadBuf.remaining() < neededBytes) {
                        continue;
                    }
                    GL11.glTexSubImage2D(
                        GL11.GL_TEXTURE_2D,
                        0,
                        rx,
                        ry,
                        rw,
                        rh,
                        GL11.GL_RGBA,
                        GL11.GL_UNSIGNED_BYTE,
                        uploadBuf);
                }
            }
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
        filterDirty = true;
        fullUploadBuf = null;
        if (id != 0 && AngelicaRenderCompat.isRenderContextCurrent()) {
            TextureUtil.deleteTexture(id);
        }
    }
}
