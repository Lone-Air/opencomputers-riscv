package com.ocriscv.display;

/**
 * Pure-Java, dedicated-server-safe triple-buffered atomic swapchain for same-JVM singleplayer
 * Tier 4 TrueColor displays.
 *
 * <p>
 * Eliminates Deflate, 24 KiB chunking, Netty loopback, and 20 TPS tick pacing for the local
 * integrated-server player while guaranteeing 100% tear-free frame delivery and zero missed dirty
 * scanlines even when the producer publishes faster than the client renders:
 * <ul>
 * <li>3 recycled {@link FrameSlot} instances ensure zero per-frame allocations after warm-up.</li>
 * <li>{@code producerSlot} is owned exclusively by the producer while copying pixels outside
 * {@link #mailboxLock}; {@code consumerSlot} is owned exclusively by the Client Render thread
 * while uploading pixels outside {@link #mailboxLock}.</li>
 * <li>{@link #mailboxLock} is held only for ~20 ns pointer swaps and dirty-band union updates,
 * preserving the exact union {@code [pendingDirtyMinY .. pendingDirtyMaxY]} across coalesced
 * frames.</li>
 * </ul>
 */
public final class ScreenT4DirectSwapchain {

    /**
     * Reusable output holder populated by {@link #claimFrame(ClaimedFrame)} on the Client Render
     * thread. The referenced {@link #pixels} array belongs exclusively to the consumer slot until
     * the next {@link #claimFrame} call returns {@code true}.
     */
    public static final class ClaimedFrame {

        public int[] pixels;
        public int width;
        public int height;
        public int resGen;
        public long frameSeq;
        public int dirtyMinY;
        public int dirtyMaxY;
    }

    private static final class FrameSlot {

        int[] pixels;
        int width;
        int height;
        int resGen;
        long frameSeq;
    }

    private final Object producerLock = new Object();
    private final Object mailboxLock = new Object();

    // 3 distinct recycled slots: producerSlot, consumerSlot, and either readySlot or spareSlot.
    private FrameSlot producerSlot = new FrameSlot();
    private FrameSlot consumerSlot = new FrameSlot();
    private FrameSlot spareSlot = new FrameSlot();
    private FrameSlot readySlot;

    private volatile boolean active;
    private int resGen;
    private long frameSeq;
    private int lastPublishedW;
    private int lastPublishedH;
    private int pendingDirtyMinY = Integer.MAX_VALUE;
    private int pendingDirtyMaxY = -1;
    private boolean forceFullOnNextPublish = true;

    /**
     * Publishes a complete, tear-free {@code x8r8g8b8} / {@code 0xFFRRGGBB} frame into the
     * triple-buffered swapchain. Safe to invoke from any producer thread (VM execution thread or
     * server tick thread).
     *
     * @param srcXrgb   source frame pixels ({@code length >= w * h})
     * @param w         frame width
     * @param h         frame height
     * @param dirtyMinY inclusive first modified scanline (or {@code < 0} for full frame)
     * @param dirtyMaxY inclusive last modified scanline (or {@code < dirtyMinY} for full frame)
     */
    public void publishFrame(int[] srcXrgb, int w, int h, int dirtyMinY, int dirtyMaxY) {
        if (srcXrgb == null || !ScreenT4Buffer.isValidResolution(w, h)) {
            return;
        }
        int pixelCount = w * h;
        if (srcXrgb.length < pixelCount) {
            return;
        }
        synchronized (producerLock) {
            FrameSlot dst = this.producerSlot;
            if (dst.pixels == null || dst.pixels.length != pixelCount) {
                dst.pixels = new int[pixelCount];
            }
            System.arraycopy(srcXrgb, 0, dst.pixels, 0, pixelCount);
            dst.width = w;
            dst.height = h;

            synchronized (mailboxLock) {
                boolean resChanged = (this.lastPublishedW != w || this.lastPublishedH != h);
                boolean reactivating = !this.active || this.forceFullOnNextPublish;
                if (resChanged || reactivating) {
                    this.resGen++;
                    this.lastPublishedW = w;
                    this.lastPublishedH = h;
                    this.pendingDirtyMinY = 0;
                    this.pendingDirtyMaxY = h - 1;
                    this.forceFullOnNextPublish = false;
                } else {
                    int clampedMinY;
                    int clampedMaxY;
                    if (dirtyMinY < 0 || dirtyMaxY < dirtyMinY) {
                        clampedMinY = 0;
                        clampedMaxY = h - 1;
                    } else {
                        clampedMinY = Math.max(0, Math.min(h - 1, dirtyMinY));
                        clampedMaxY = Math.max(clampedMinY, Math.min(h - 1, dirtyMaxY));
                    }
                    if (this.pendingDirtyMinY > this.pendingDirtyMaxY) {
                        this.pendingDirtyMinY = clampedMinY;
                        this.pendingDirtyMaxY = clampedMaxY;
                    } else {
                        if (clampedMinY < this.pendingDirtyMinY) {
                            this.pendingDirtyMinY = clampedMinY;
                        }
                        if (clampedMaxY > this.pendingDirtyMaxY) {
                            this.pendingDirtyMaxY = clampedMaxY;
                        }
                    }
                }

                this.active = true;
                dst.resGen = this.resGen;
                dst.frameSeq = ++this.frameSeq;

                if (this.readySlot != null) {
                    // Coalesce: recycle previous unconsumed ready slot straight back to producer.
                    FrameSlot oldReady = this.readySlot;
                    this.readySlot = dst;
                    this.producerSlot = oldReady;
                } else {
                    this.readySlot = dst;
                    this.producerSlot = this.spareSlot;
                    this.spareSlot = null;
                }
            }
        }
    }

    /**
     * Claims the latest published frame on the Client Render thread, returning {@code false} if no
     * new frame is waiting or the swapchain is inactive.
     */
    public boolean claimFrame(ClaimedFrame out) {
        return claimFrame(out, false);
    }

    /**
     * Claims the latest published frame on the Client Render thread. When {@code reacquireIfIdle} is
     * {@code true} and the swapchain is active with no newer frame waiting, returns the consumer's
     * already-owned latest frame with a full dirty band {@code [0 .. height - 1]} (used when a
     * freshly created or reallocated client texture initializes against a static pixel frame).
     */
    public boolean claimFrame(ClaimedFrame out, boolean reacquireIfIdle) {
        if (out == null) {
            return false;
        }
        synchronized (mailboxLock) {
            if (!this.active) {
                return false;
            }
            if (this.readySlot != null) {
                FrameSlot claimed = this.readySlot;
                this.readySlot = null;
                this.spareSlot = this.consumerSlot;
                this.consumerSlot = claimed;

                int dMinY = this.pendingDirtyMinY;
                int dMaxY = this.pendingDirtyMaxY;
                this.pendingDirtyMinY = Integer.MAX_VALUE;
                this.pendingDirtyMaxY = -1;
                if (dMinY < 0 || dMaxY < dMinY || dMaxY >= claimed.height) {
                    dMinY = 0;
                    dMaxY = claimed.height - 1;
                }

                out.pixels = claimed.pixels;
                out.width = claimed.width;
                out.height = claimed.height;
                out.resGen = claimed.resGen;
                out.frameSeq = claimed.frameSeq;
                out.dirtyMinY = dMinY;
                out.dirtyMaxY = dMaxY;
                return true;
            }
            if (reacquireIfIdle && this.consumerSlot.pixels != null
                && this.consumerSlot.width > 0
                && this.consumerSlot.height > 0
                && this.consumerSlot.resGen == this.resGen) {
                out.pixels = this.consumerSlot.pixels;
                out.width = this.consumerSlot.width;
                out.height = this.consumerSlot.height;
                out.resGen = this.consumerSlot.resGen;
                out.frameSeq = this.consumerSlot.frameSeq;
                out.dirtyMinY = 0;
                out.dirtyMaxY = this.consumerSlot.height - 1;
                return true;
            }
            return false;
        }
    }

    /**
     * Deactivates this direct swapchain (invoked when leaving pixel mode, powering off, clearing,
     * unbinding, or tearing down a screen) so the client immediately falls back to
     * {@link ScreenT4Buffer} and never leaves a stale last video frame frozen on screen.
     */
    public void deactivate() {
        synchronized (mailboxLock) {
            this.active = false;
            this.forceFullOnNextPublish = true;
            if (this.readySlot != null) {
                this.spareSlot = this.readySlot;
                this.readySlot = null;
            }
            this.pendingDirtyMinY = Integer.MAX_VALUE;
            this.pendingDirtyMaxY = -1;
        }
    }

    public boolean isActive() {
        return this.active;
    }

    public int getLastPublishedWidth() {
        synchronized (mailboxLock) {
            return this.active ? this.lastPublishedW : 0;
        }
    }

    public int getLastPublishedHeight() {
        synchronized (mailboxLock) {
            return this.active ? this.lastPublishedH : 0;
        }
    }

    public long getPublishedFrameSeq() {
        synchronized (mailboxLock) {
            return this.frameSeq;
        }
    }
}
