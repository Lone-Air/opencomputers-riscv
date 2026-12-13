package com.ocriscv.display;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.NativeLoader;

/**
 * Pure-common (dedicated-server-safe, zero client/LWJGL imports) JNI bridge to the bundled C11
 * ITU-T H.264 Constrained Baseline Annex-B codec and SSE2 XRGB-to-RGBA8 pixel packer in
 * {@code libocriscv_native.so} / {@code ocriscv_native.dll}.
 *
 * <p>
 * Falls back gracefully to pure Java when the native library is unavailable, disabled, or lacks
 * video symbols (never throwing {@link UnsatisfiedLinkError} to callers).
 */
public final class NativeVideoBridge {

    public static final int MIN_WIDTH = 16;
    public static final int MIN_HEIGHT = 16;
    public static final int MAX_WIDTH = 3840;
    public static final int MAX_HEIGHT = 2160;
    public static final int DEFAULT_QP = 26;

    public static final int ERR_INVALID_ARG = -1;
    public static final int ERR_NOMEM = -2;
    public static final int ERR_BUF_SMALL = -3;
    public static final int ERR_BITSTREAM = -4;
    public static final int ERR_UNSUPPORTED = -5;

    private static volatile boolean probeAttempted;
    private static volatile boolean h264Available;

    private static final ThreadLocal<int[]> FALLBACK_ROW_SCRATCH = new ThreadLocal<int[]>() {

        @Override
        protected int[] initialValue() {
            return new int[ScreenT4Buffer.MAX_WIDTH];
        }
    };

    private static final ThreadLocal<byte[]> ENCODE_OUT_SCRATCH = new ThreadLocal<byte[]>() {

        @Override
        protected byte[] initialValue() {
            return new byte[512 * 1024];
        }
    };

    private NativeVideoBridge() {}

    /**
     * Returns {@code true} if the native C11 H.264 codec and SSE2 pixel packer are loaded and
     * operational. Safe on all platforms and architectures.
     */
    public static boolean isH264Available() {
        if (!OcRiscVConfig.enableNativeAccelerator) {
            return false;
        }
        if (!probeAttempted) {
            synchronized (NativeVideoBridge.class) {
                if (!probeAttempted) {
                    boolean ok = false;
                    try {
                        if (NativeLoader.isAvailable()) {
                            ok = nativeIsH264Supported();
                        }
                    } catch (Throwable t) {
                        ok = false;
                        OcRiscVMod.LOG
                            .debug("Native H.264 video bridge unavailable; falling back cleanly: {}", t.toString());
                    } finally {
                        h264Available = ok;
                        probeAttempted = true;
                    }
                }
            }
        }
        return h264Available;
    }

    /**
     * Packs an {@code x8r8g8b8} ({@code 0xFFRRGGBB}) rectangular region into tightly-packed
     * {@code RGBA8} bytes inside {@code dstRgbaDirect} using native SSE2 when available (with a
     * fast pure-Java {@link IntBuffer} fallback otherwise).
     *
     * <p>
     * On return, {@code dstRgbaDirect.position()} is {@code 0} and {@code dstRgbaDirect.limit()} is
     * {@code width * height * 4}.
     */
    public static void packXrgbToRgbaDirect(int[] srcXrgb, int srcOffset, int width, int height, int srcStride,
        ByteBuffer dstRgbaDirect) {
        if (srcXrgb == null || dstRgbaDirect == null || width <= 0 || height <= 0 || srcOffset < 0
            || srcStride < width) {
            return;
        }
        long neededPixels = (long) srcOffset + (long) (height - 1) * (long) srcStride + (long) width;
        long totalBytesLong = (long) width * (long) height * 4L;
        if (neededPixels > (long) srcXrgb.length || totalBytesLong <= 0L
            || totalBytesLong > (long) dstRgbaDirect.capacity()) {
            return;
        }
        int totalBytes = (int) totalBytesLong;
        if (dstRgbaDirect.isDirect() && dstRgbaDirect.order() == ByteOrder.LITTLE_ENDIAN && isH264Available()) {
            try {
                if (nativePackXrgbToRgbaDirect(srcXrgb, srcOffset, width, height, srcStride, dstRgbaDirect)) {
                    dstRgbaDirect.position(0);
                    dstRgbaDirect.limit(totalBytes);
                    return;
                }
            } catch (Throwable ignored) {
                // Fall through to pure-Java packer cleanly.
            }
        }
        packXrgbToRgbaDirectJava(srcXrgb, srcOffset, width, height, srcStride, dstRgbaDirect);
    }

    /**
     * Convenience overload packing an entire tightly-strided {@code width x height} frame.
     */
    public static void packXrgbToRgbaDirect(int[] srcXrgb, int width, int height, ByteBuffer dstRgbaDirect) {
        packXrgbToRgbaDirect(srcXrgb, 0, width, height, width, dstRgbaDirect);
    }

    static void packXrgbToRgbaDirectJava(int[] srcXrgb, int srcOffset, int width, int height, int srcStride,
        ByteBuffer dstRgba) {
        int totalPixels = width * height;
        dstRgba.clear();
        IntBuffer ib = dstRgba.asIntBuffer();
        int[] scratch = FALLBACK_ROW_SCRATCH.get();
        if (scratch.length < width) {
            scratch = new int[width];
            FALLBACK_ROW_SCRATCH.set(scratch);
        }
        if (dstRgba.order() == ByteOrder.LITTLE_ENDIAN) {
            for (int r = 0; r < height; r++) {
                int rowBase = srcOffset + r * srcStride;
                for (int c = 0; c < width; c++) {
                    int p = srcXrgb[rowBase + c];
                    scratch[c] = 0xFF00_0000 | ((p & 0xFF) << 16) | (p & 0x0000_FF00) | ((p >>> 16) & 0xFF);
                }
                ib.put(scratch, 0, width);
            }
        } else {
            for (int r = 0; r < height; r++) {
                int rowBase = srcOffset + r * srcStride;
                for (int c = 0; c < width; c++) {
                    int p = srcXrgb[rowBase + c];
                    scratch[c] = ((p & 0x00FF_FFFF) << 8) | 0xFF;
                }
                ib.put(scratch, 0, width);
            }
        }
        dstRgba.position(0);
        dstRgba.limit(totalPixels * 4);
    }

    /**
     * Creates a native H.264 Constrained Baseline Annex-B encoder handle for {@code width x height}
     * at default quantization parameter {@code qp}, or returns {@code 0L} if unavailable.
     */
    public static long createH264Encoder(int width, int height, int qp) {
        if (!isH264Available() || width < MIN_WIDTH || width > MAX_WIDTH || height < MIN_HEIGHT
            || height > MAX_HEIGHT) {
            return 0L;
        }
        try {
            return nativeCreateH264Encoder(width, height, qp);
        } catch (Throwable t) {
            return 0L;
        }
    }

    /**
     * Encodes one {@code 0xFFRRGGBB} frame into {@code outAnnexB}, returning the byte length
     * ({@code > 0}) on success or a negative {@code ERR_*} code on failure.
     */
    public static int encodeH264Frame(long handle, int[] xrgbPixels, int width, int height, boolean forceIdr, int qp,
        byte[] outAnnexB) {
        if (handle == 0L || xrgbPixels == null || outAnnexB == null || outAnnexB.length == 0 || !isH264Available()) {
            return ERR_INVALID_ARG;
        }
        try {
            return nativeEncodeH264Frame(handle, xrgbPixels, width, height, forceIdr, qp, outAnnexB);
        } catch (Throwable t) {
            return ERR_UNSUPPORTED;
        }
    }

    /**
     * Convenience wrapper encoding one {@code 0xFFRRGGBB} frame and returning an exact-length
     * Annex-B byte array (or {@code null} on error). Automatically grows the thread-local output
     * buffer if an IDR frame exceeds the initial scratch size.
     */
    public static byte[] encodeH264Frame(long handle, int[] xrgbPixels, int width, int height, boolean forceIdr,
        int qp) {
        if (handle == 0L || xrgbPixels == null || !isH264Available()) {
            return null;
        }
        byte[] scratch = ENCODE_OUT_SCRATCH.get();
        int minNeeded = Math.max(256 * 1024, width * height + 65536);
        if (scratch.length < minNeeded) {
            scratch = new byte[minNeeded];
            ENCODE_OUT_SCRATCH.set(scratch);
        }
        int len = encodeH264Frame(handle, xrgbPixels, width, height, forceIdr, qp, scratch);
        if (len == ERR_BUF_SMALL) {
            int grownCap = Math.min(12 * 1024 * 1024, Math.max(scratch.length * 2, width * height * 2 + 65536));
            scratch = new byte[grownCap];
            ENCODE_OUT_SCRATCH.set(scratch);
            len = encodeH264Frame(handle, xrgbPixels, width, height, forceIdr, qp, scratch);
        }
        if (len <= 0 || len > scratch.length) {
            return null;
        }
        return Arrays.copyOf(scratch, len);
    }

    /**
     * Destroys a native H.264 encoder handle (safe no-op if {@code handle == 0L}).
     */
    public static void destroyH264Encoder(long handle) {
        if (handle == 0L || !isH264Available()) {
            return;
        }
        try {
            nativeDestroyH264Encoder(handle);
        } catch (Throwable ignored) {}
    }

    /**
     * Creates a native H.264 Constrained Baseline Annex-B decoder handle, or returns {@code 0L} if
     * unavailable.
     */
    public static long createH264Decoder() {
        if (!isH264Available()) {
            return 0L;
        }
        try {
            return nativeCreateH264Decoder();
        } catch (Throwable t) {
            return 0L;
        }
    }

    /**
     * Decodes an Annex-B H.264 payload directly into a direct RGBA8 {@link ByteBuffer} using SSE2
     * YUV420p-to-RGBA8 conversion (zero intermediate heap copy).
     *
     * @param outDims2 optional {@code int[2]} receiving {@code [width, height]} when return == 1
     * @return {@code 1} if a frame was decoded, {@code 0} if only parameter sets were parsed, or
     *         {@code < 0} on error.
     */
    public static int decodeH264ToRgbaDirect(long handle, byte[] annexB, int offset, int length,
        ByteBuffer dstRgbaDirect, int[] outDims2) {
        if (handle == 0L || annexB == null || dstRgbaDirect == null || !dstRgbaDirect.isDirect() || offset < 0
            || length <= 0
            || (long) offset + (long) length > (long) annexB.length
            || !isH264Available()) {
            return ERR_INVALID_ARG;
        }
        int[] dims = (outDims2 != null && outDims2.length >= 2) ? outDims2 : new int[2];
        try {
            int rc = nativeDecodeH264ToRgbaDirect(handle, annexB, offset, length, dstRgbaDirect, dims);
            if (rc == 1 && dims[0] > 0 && dims[1] > 0) {
                int totalBytes = dims[0] * dims[1] * 4;
                if (totalBytes <= dstRgbaDirect.capacity()) {
                    dstRgbaDirect.position(0);
                    dstRgbaDirect.limit(totalBytes);
                }
            }
            return rc;
        } catch (Throwable t) {
            return ERR_UNSUPPORTED;
        }
    }

    /**
     * Decodes an Annex-B H.264 payload into an {@code 0xFFRRGGBB} pixel array (used by headless
     * tests and software fallback paths).
     */
    public static int decodeH264ToXrgb(long handle, byte[] annexB, int offset, int length, int[] dstXrgb,
        int[] outDims2) {
        if (handle == 0L || annexB == null || dstXrgb == null || offset < 0 || length <= 0
            || (long) offset + (long) length > (long) annexB.length
            || !isH264Available()) {
            return ERR_INVALID_ARG;
        }
        try {
            return nativeDecodeH264ToXrgb(handle, annexB, offset, length, dstXrgb, outDims2);
        } catch (Throwable t) {
            return ERR_UNSUPPORTED;
        }
    }

    /**
     * Destroys a native H.264 decoder handle (safe no-op if {@code handle == 0L}).
     */
    public static void destroyH264Decoder(long handle) {
        if (handle == 0L || !isH264Available()) {
            return;
        }
        try {
            nativeDestroyH264Decoder(handle);
        } catch (Throwable ignored) {}
    }

    private static native boolean nativeIsH264Supported();

    private static native boolean nativePackXrgbToRgbaDirect(int[] srcXrgb, int srcOffset, int width, int height,
        int srcStride, ByteBuffer dstRgbaDirect);

    private static native long nativeCreateH264Encoder(int width, int height, int qp);

    private static native void nativeDestroyH264Encoder(long handle);

    private static native int nativeEncodeH264Frame(long handle, int[] xrgbPixels, int width, int height,
        boolean forceIdr, int qp, byte[] outAnnexB);

    private static native long nativeCreateH264Decoder();

    private static native void nativeDestroyH264Decoder(long handle);

    private static native int nativeDecodeH264ToRgbaDirect(long handle, byte[] annexB, int offset, int length,
        ByteBuffer dstRgbaDirect, int[] outDims2);

    private static native int nativeDecodeH264ToXrgb(long handle, byte[] annexB, int offset, int length, int[] dstXrgb,
        int[] outDims2);
}
