package com.ocriscv.display.client;

import java.nio.ByteBuffer;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import com.ocriscv.display.ScreenT4Buffer;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Client-only OpenGL dynamic 2D texture backing a {@link ScreenT4Buffer}.
 *
 * <p>
 * Allocates the full texture once on creation or resolution change ({@code glTexImage2D}), and on
 * subsequent frames uploads ONLY dirty {@code 32x32} tiles via {@code glTexSubImage2D} using a
 * single reusable 4 KiB direct {@link ByteBuffer} (zero per-frame heap allocation).
 */
@SideOnly(Side.CLIENT)
public final class ScreenT4ClientTexture {

    private static final int MAX_TILE_UPLOADS_PER_FRAME = 128;

    private final ByteBuffer tileUploadBuf = BufferUtils
        .createByteBuffer(ScreenT4Buffer.TILE_SIZE * ScreenT4Buffer.TILE_SIZE * 4);

    private int glTexId;
    private int texWidth;
    private int texHeight;
    private int lastResGen = -1;
    private boolean smoothFilter;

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

    public void setSmoothFilter(boolean smooth) {
        if (this.smoothFilter == smooth) {
            return;
        }
        this.smoothFilter = smooth;
        if (glTexId != 0) {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexId);
            applyFilterParams();
        }
    }

    private void applyFilterParams() {
        int mode = smoothFilter ? GL11.GL_LINEAR : GL11.GL_NEAREST;
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, mode);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, mode);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
    }

    /**
     * Ensures the OpenGL texture matches {@code buffer}'s resolution, uploads any dirty
     * {@code 32x32} tiles, and leaves the texture bound to {@code GL_TEXTURE_2D}.
     */
    public void syncAndBind(ScreenT4Buffer buffer) {
        if (buffer == null) {
            return;
        }
        int w = buffer.getWidth();
        int h = buffer.getHeight();
        int resGen = buffer.getResolutionGeneration();

        if (glTexId == 0 || texWidth != w || texHeight != h || lastResGen != resGen) {
            reallocateTexture(buffer, w, h, resGen);
            return;
        }

        GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexId);
        if (!buffer.hasDirtyTiles()) {
            return;
        }

        int[] dirty = buffer.drainDirtyTileIndices(MAX_TILE_UPLOADS_PER_FRAME);
        if (dirty.length == 0) {
            return;
        }

        int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
        try {
            for (int i = 0; i < dirty.length; i++) {
                int[] rect = buffer.copyTileRgba(dirty[i], tileUploadBuf);
                if (rect == null) {
                    continue;
                }
                GL11.glTexSubImage2D(
                    GL11.GL_TEXTURE_2D,
                    0,
                    rect[0],
                    rect[1],
                    rect[2],
                    rect[3],
                    GL11.GL_RGBA,
                    GL11.GL_UNSIGNED_BYTE,
                    tileUploadBuf);
            }
        } finally {
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
        }
    }

    private void reallocateTexture(ScreenT4Buffer buffer, int w, int h, int resGen) {
        if (glTexId == 0) {
            glTexId = GL11.glGenTextures();
        }
        texWidth = w;
        texHeight = h;
        lastResGen = resGen;

        ByteBuffer fullBuf = BufferUtils.createByteBuffer(w * h * 4);
        buffer.copyFullFrameRgba(fullBuf);
        // Drain all dirty tiles since the full texture is freshly uploaded.
        buffer.drainDirtyTileIndices(buffer.getTotalTiles());

        GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexId);
        applyFilterParams();
        int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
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
        } finally {
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
        }
    }

    public void bind() {
        if (glTexId != 0) {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTexId);
        }
    }

    /**
     * Releases the OpenGL texture ID cleanly (must be invoked on the client render thread).
     */
    public void dispose() {
        if (glTexId != 0) {
            GL11.glDeleteTextures(glTexId);
            glTexId = 0;
        }
        texWidth = 0;
        texHeight = 0;
        lastResGen = -1;
    }
}
