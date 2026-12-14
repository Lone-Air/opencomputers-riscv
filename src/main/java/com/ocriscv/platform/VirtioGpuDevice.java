package com.ocriscv.platform;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;

import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;
import com.ocriscv.display.ScreenT4Buffer;

/**
 * Modern VirtIO-MMIO v2 2D GPU Device ({@code virtio-gpu}, {@code device_id = 16}) compatible with
 * Linux {@code virtio-gpu.ko} DRM/KMS/fbdev drivers.
 *
 * <p>
 * Mapped at {@code 0x1000C000} (size {@code 0x1000}) with dedicated PLIC IRQ {@code 13}
 * (zero overlap with VirtIO-Blk slots {@code 0..7} IRQs {@code 1..8}, VirtIO-Net IRQ {@code 9},
 * UART16550 IRQ {@code 10}, VirtIO-Input IRQ {@code 11}, and VirtIO-Console IRQ {@code 12}).
 *
 * <p>
 * Supports the complete VirtIO-GPU 2D command pipeline ({@code GET_DISPLAY_INFO},
 * {@code RESOURCE_CREATE_2D}, {@code RESOURCE_UNREF}, {@code SET_SCANOUT},
 * {@code RESOURCE_ATTACH_BACKING}, {@code RESOURCE_DETACH_BACKING}, {@code TRANSFER_TO_HOST_2D},
 * {@code RESOURCE_FLUSH}, plus {@code cursorq} stub) and live runtime hot-resize via
 * {@link #setDisplaySize(int, int)} ({@code VIRTIO_GPU_EVENT_DISPLAY} + {@code ConfigGeneration}
 * increment + PLIC IRQ 13).
 */
public final class VirtioGpuDevice implements MmioDevice {

    public static final long BASE_ADDR = 0x1000_C000L;
    public static final long MMIO_BASE = BASE_ADDR;
    public static final long SIZE = 0x1000L;
    public static final int IRQ_NUM = 13;
    public static final int PLIC_IRQ = IRQ_NUM;

    public static final int MAGIC_VALUE = 0x7472_6976; // "virt"
    public static final int VERSION_MODERN = 2;
    public static final int DEVICE_ID_GPU = 16;
    public static final int DEVICE_ID = DEVICE_ID_GPU;
    public static final int VENDOR_ID_QEMU = 0x554D_4551; // "QEMU"

    public static final int QUEUE_CONTROL = 0;
    public static final int QUEUE_CURSOR = 1;
    public static final int NUM_QUEUES = 2;
    public static final int QUEUE_NUM_MAX = 256;

    // VirtIO-MMIO v2 register offsets
    public static final long REG_MAGIC_VALUE = 0x000L;
    public static final long REG_VERSION = 0x004L;
    public static final long REG_DEVICE_ID = 0x008L;
    public static final long REG_VENDOR_ID = 0x00CL;
    public static final long REG_DEVICE_FEATURES = 0x010L;
    public static final long REG_DEVICE_FEATURES_SEL = 0x014L;
    public static final long REG_DRIVER_FEATURES = 0x020L;
    public static final long REG_DRIVER_FEATURES_SEL = 0x024L;
    public static final long REG_QUEUE_SEL = 0x030L;
    public static final long REG_QUEUE_NUM_MAX = 0x034L;
    public static final long REG_QUEUE_NUM = 0x038L;
    public static final long REG_QUEUE_READY = 0x044L;
    public static final long REG_QUEUE_NOTIFY = 0x050L;
    public static final long REG_INTERRUPT_STATUS = 0x060L;
    public static final long REG_INTERRUPT_ACK = 0x064L;
    public static final long REG_STATUS = 0x070L;
    public static final long REG_QUEUE_DESC_LOW = 0x080L;
    public static final long REG_QUEUE_DESC_HIGH = 0x084L;
    public static final long REG_QUEUE_DRIVER_LOW = 0x090L;
    public static final long REG_QUEUE_DRIVER_HIGH = 0x094L;
    public static final long REG_QUEUE_DEVICE_LOW = 0x0A0L;
    public static final long REG_QUEUE_DEVICE_HIGH = 0x0A4L;
    public static final long REG_SHM_SEL = 0x0ACL;
    public static final long REG_SHM_LEN_LOW = 0x0B0L;
    public static final long REG_SHM_LEN_HIGH = 0x0B4L;
    public static final long REG_SHM_BASE_LOW = 0x0B8L;
    public static final long REG_SHM_BASE_HIGH = 0x0BCL;
    public static final long REG_CONFIG_GENERATION = 0x0FCL;
    public static final long REG_CONFIG_BASE = 0x100L;

    public static final long VIRTIO_F_VERSION_1 = 1L << 32;

    // Device status & interrupt status bits
    public static final int VIRTIO_CONFIG_S_DRIVER_OK = 0x04;
    public static final int VIRTIO_MMIO_INT_VRING = 1;
    public static final int VIRTIO_MMIO_INT_CONFIG = 2;

    // Virtqueue descriptor flags
    public static final int VRING_DESC_F_NEXT = 1;
    public static final int VRING_DESC_F_WRITE = 2;

    // VirtIO-GPU config events
    public static final int VIRTIO_GPU_EVENT_DISPLAY = 1 << 0;
    public static final int VIRTIO_GPU_MAX_SCANOUTS = 16;

    // VirtIO-GPU header flags
    public static final int VIRTIO_GPU_FLAG_FENCE = 1 << 0;
    public static final int CTRL_HDR_SIZE = 24;

    // VirtIO-GPU 2D command types
    public static final int VIRTIO_GPU_CMD_GET_DISPLAY_INFO = 0x0100;
    public static final int VIRTIO_GPU_CMD_RESOURCE_CREATE_2D = 0x0101;
    public static final int VIRTIO_GPU_CMD_RESOURCE_UNREF = 0x0102;
    public static final int VIRTIO_GPU_CMD_SET_SCANOUT = 0x0103;
    public static final int VIRTIO_GPU_CMD_RESOURCE_FLUSH = 0x0104;
    public static final int VIRTIO_GPU_CMD_TRANSFER_TO_HOST_2D = 0x0105;
    public static final int VIRTIO_GPU_CMD_RESOURCE_ATTACH_BACKING = 0x0106;
    public static final int VIRTIO_GPU_CMD_RESOURCE_DETACH_BACKING = 0x0107;
    public static final int VIRTIO_GPU_CMD_UPDATE_CURSOR = 0x0300;
    public static final int VIRTIO_GPU_CMD_MOVE_CURSOR = 0x0301;

    // VirtIO-GPU response types
    public static final int VIRTIO_GPU_RESP_OK_NODATA = 0x1100;
    public static final int VIRTIO_GPU_RESP_OK_DISPLAY_INFO = 0x1101;
    public static final int VIRTIO_GPU_RESP_ERR_UNSPEC = 0x1200;
    public static final int VIRTIO_GPU_RESP_ERR_OUT_OF_MEMORY = 0x1201;
    public static final int VIRTIO_GPU_RESP_ERR_INVALID_SCANOUT_ID = 0x1202;
    public static final int VIRTIO_GPU_RESP_ERR_INVALID_RESOURCE_ID = 0x1203;
    public static final int VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER = 0x1205;

    // VirtIO-GPU 2D pixel formats
    public static final int VIRTIO_GPU_FORMAT_B8G8R8A8_UNORM = 1;
    public static final int VIRTIO_GPU_FORMAT_B8G8R8X8_UNORM = 2;
    public static final int VIRTIO_GPU_FORMAT_A8R8G8B8_UNORM = 3;
    public static final int VIRTIO_GPU_FORMAT_X8R8G8B8_UNORM = 4;
    public static final int VIRTIO_GPU_FORMAT_R8G8B8A8_UNORM = 67;
    public static final int VIRTIO_GPU_FORMAT_X8B8G8R8_UNORM = 68;
    public static final int VIRTIO_GPU_FORMAT_A8B8G8R8_UNORM = 121;
    public static final int VIRTIO_GPU_FORMAT_R8G8B8X8_UNORM = 134;

    private static final int MAX_RESOURCES = 256;
    private static final int MAX_RESOURCE_DIM = 4096;
    private static final long MAX_RESOURCE_PIXELS = 4096L * 2160L;
    /** Aggregate host VRAM pixel cap across all live guest 2D resources (32M pixels = 128 MiB). */
    public static final long MAX_TOTAL_RESOURCE_PIXELS = 32L * 1024L * 1024L;
    private static final int MAX_BACKING_ENTRIES = 8192;
    private static final int MAX_NBT_SCANOUT_ZLIB = 256 * 1024;
    public static final int MAX_CURSOR_SIZE = 64;
    private static final int TILE_SIZE = ScreenT4Buffer.TILE_SIZE;

    private static final String NBT_STATUS = "vgpuStatus";
    private static final String NBT_DEV_FEAT_SEL = "vgpuDevFeatSel";
    private static final String NBT_DRV_FEAT = "vgpuDrvFeat";
    private static final String NBT_DRV_FEAT_SEL = "vgpuDrvFeatSel";
    private static final String NBT_QUEUE_SEL = "vgpuQueueSel";
    private static final String NBT_IRQ_STATUS = "vgpuIrqStatus";
    private static final String NBT_CFG_GEN = "vgpuCfgGen";
    private static final String NBT_EVENTS_READ = "vgpuEventsRead";
    private static final String NBT_DISP_W = "vgpuDispW";
    private static final String NBT_DISP_H = "vgpuDispH";
    private static final String NBT_SCANOUT_RES = "vgpuScanoutRes";
    private static final String NBT_SCANOUT_X = "vgpuScanoutX";
    private static final String NBT_SCANOUT_Y = "vgpuScanoutY";
    private static final String NBT_SCANOUT_W = "vgpuScanoutW";
    private static final String NBT_SCANOUT_H = "vgpuScanoutH";
    private static final String NBT_RESOURCES = "vgpuResources";
    private static final String NBT_SCANOUT_ZLIB = "vgpuScanoutZlib";
    private static final String NBT_CUR_VIS = "vgpuCurVis";
    private static final String NBT_CUR_RES = "vgpuCurRes";
    private static final String NBT_CUR_X = "vgpuCurX";
    private static final String NBT_CUR_Y = "vgpuCurY";
    private static final String NBT_CUR_HOT_X = "vgpuCurHotX";
    private static final String NBT_CUR_HOT_Y = "vgpuCurHotY";

    /**
     * Optional callback invoked immediately when a complete, tear-free frame is committed into the
     * presented front buffer (e.g., on {@code RESOURCE_FLUSH}, double-buffered {@code SET_SCANOUT},
     * or hardware cursor update), allowing same-JVM singleplayer displays to update directly from
     * the VM thread without waiting for 20 TPS server ticks.
     */
    public interface PresentListener {

        void onFramePresented(int[] xrgbPixels, int width, int height, int dirtyMinY, int dirtyMaxY);
    }

    private static final class Descriptor {

        final long addr;
        final int len;
        final int flags;

        Descriptor(long addr, int len, int flags) {
            this.addr = addr;
            this.len = len;
            this.flags = flags;
        }
    }

    private static final class VirtQueue {

        int num;
        boolean ready;
        long descAddr;
        long availAddr;
        long usedAddr;
        int lastAvailIdx;
        int lastUsedIdx;

        void reset() {
            num = 0;
            ready = false;
            descAddr = 0L;
            availAddr = 0L;
            usedAddr = 0L;
            lastAvailIdx = 0;
            lastUsedIdx = 0;
        }

        void save(NBTTagCompound nbt, int index) {
            String p = "vgpuQ" + index + "_";
            nbt.setInteger(p + "num", num);
            nbt.setBoolean(p + "ready", ready);
            nbt.setLong(p + "desc", descAddr);
            nbt.setLong(p + "avail", availAddr);
            nbt.setLong(p + "used", usedAddr);
            nbt.setInteger(p + "lastAvail", lastAvailIdx);
            nbt.setInteger(p + "lastUsed", lastUsedIdx);
        }

        void load(NBTTagCompound nbt, int index) {
            String p = "vgpuQ" + index + "_";
            num = nbt.getInteger(p + "num") & 0xFFFF;
            ready = nbt.getBoolean(p + "ready");
            descAddr = nbt.getLong(p + "desc");
            availAddr = nbt.getLong(p + "avail");
            usedAddr = nbt.getLong(p + "used");
            lastAvailIdx = nbt.getInteger(p + "lastAvail") & 0xFFFF;
            lastUsedIdx = nbt.getInteger(p + "lastUsed") & 0xFFFF;
        }
    }

    private static final class MemEntry {

        final long addr;
        final int length;

        MemEntry(long addr, int length) {
            this.addr = addr;
            this.length = length;
        }
    }

    private static final class Resource2D {

        final int id;
        final int format;
        final int width;
        final int height;
        final int[] pixels; // canonical 0xAARRGGBB (0xFF alpha for XRGB/BGRX/RGBX/XBGR)
        boolean hasTransferred;
        List<MemEntry> backing;
        long[] backingAddrs;
        int[] backingLens;
        long[] backingCumOffsets;
        boolean backingUniform4K;
        long backingTotalBytes;

        Resource2D(int id, int format, int width, int height) {
            this.id = id;
            this.format = format;
            this.width = width;
            this.height = height;
            this.pixels = new int[width * height];
        }

        void setBacking(List<MemEntry> entries) {
            this.backing = entries;
            if (entries == null || entries.isEmpty()) {
                this.backingAddrs = null;
                this.backingLens = null;
                this.backingCumOffsets = null;
                this.backingUniform4K = false;
                this.backingTotalBytes = 0L;
                return;
            }
            int n = entries.size();
            long[] addrs = new long[n];
            int[] lens = new int[n];
            long[] cum = new long[n + 1];
            boolean uniform4k = true;
            long total = 0L;
            for (int i = 0; i < n; i++) {
                MemEntry e = entries.get(i);
                addrs[i] = e.addr;
                lens[i] = e.length;
                cum[i] = total;
                if (e.length != 4096) {
                    uniform4k = false;
                }
                total += (long) e.length;
            }
            cum[n] = total;
            this.backingAddrs = addrs;
            this.backingLens = lens;
            this.backingCumOffsets = cum;
            this.backingUniform4K = uniform4k;
            this.backingTotalBytes = total;
        }
    }

    private final RamMemory ram;
    private final PlicDevice plic;
    private final VirtQueue[] queues = new VirtQueue[NUM_QUEUES];
    private final Map<Integer, Resource2D> resources = new LinkedHashMap<Integer, Resource2D>();
    private long totalAllocatedPixels;

    private int displayWidth;
    private int displayHeight;
    private int eventsRead;
    private int configGeneration;

    private int scanoutResourceId;
    private int scanoutX;
    private int scanoutY;
    private int scanoutW;
    private int scanoutH;

    private boolean hasDirtyRegion;
    private boolean fullDirty;
    private boolean scanoutHasVisiblePixels;
    private int dirtyTilesX;
    private int dirtyTilesY;
    private int dirtyTotalTiles;
    private long[] dirtyTiles = new long[1];

    // Dedicated tear-free presented front-buffer (strictly separate from Resource2D.pixels[])
    private int[] presentedPixels;
    private int[] presentedOutputScratch;
    private int presentedW;
    private int presentedH;
    private boolean presentedValid;
    private volatile PresentListener presentListener;

    // Hardware cursor plane state (QUEUE_CURSOR: up to 64x64 ARGB8888)
    private boolean cursorVisible;
    private int cursorResourceId;
    private int cursorX;
    private int cursorY;
    private int cursorHotX;
    private int cursorHotY;
    private int cursorW;
    private int cursorH;
    private int[] cursorPixels;

    // Reusable host scratch buffers (zero per-row/per-tile allocation)
    private byte[] rowScratch = new byte[0];

    private int status;
    private int deviceFeaturesSel;
    private long driverFeatures;
    private int driverFeaturesSel;
    private int queueSel;
    private int interruptStatus;

    private int totalDisplayInfoQueries;
    private int totalFlushes;

    public VirtioGpuDevice(RamMemory ram, PlicDevice plic, int initialWidth, int initialHeight) {
        if (ram == null) {
            throw new IllegalArgumentException("ram must not be null");
        }
        this.ram = ram;
        this.plic = plic;
        this.displayWidth = clampDim(initialWidth, ScreenT4Buffer.MIN_WIDTH, ScreenT4Buffer.MAX_WIDTH);
        this.displayHeight = clampDim(initialHeight, ScreenT4Buffer.MIN_HEIGHT, ScreenT4Buffer.MAX_HEIGHT);
        for (int i = 0; i < NUM_QUEUES; i++) {
            this.queues[i] = new VirtQueue();
        }
    }

    private static int clampDim(int val, int min, int max) {
        if (val < min) {
            return min;
        }
        if (val > max) {
            return max;
        }
        return val;
    }

    @Override
    public long getBaseAddress() {
        return BASE_ADDR;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    public int getIrqNumber() {
        return IRQ_NUM;
    }

    public synchronized int getDisplayWidth() {
        return displayWidth;
    }

    public synchronized int getDisplayHeight() {
        return displayHeight;
    }

    public synchronized int getConfigGeneration() {
        return configGeneration;
    }

    public synchronized int getEventsRead() {
        return eventsRead;
    }

    public synchronized int getInterruptStatus() {
        return interruptStatus;
    }

    public synchronized boolean isDriverReady() {
        return (status & VIRTIO_CONFIG_S_DRIVER_OK) != 0 && queues[QUEUE_CONTROL].ready
            && queues[QUEUE_CONTROL].num > 0;
    }

    public synchronized boolean hasActiveScanout() {
        return scanoutResourceId != 0 && scanoutW > 0
            && scanoutH > 0
            && resources.containsKey(Integer.valueOf(scanoutResourceId));
    }

    /**
     * Returns {@code true} once the active scanout has had at least one non-zero pixel transferred
     * and flushed to it. Prevents an idle secondary {@code /dev/fb1} {@code virtio-gpu} probe
     * (all-black initial buffer) from blanking out an active {@code simpledrm} {@code /dev/fb0}
     * console until a compositor, DRM app, or {@code fbcon} actually draws onto {@code virtio-gpu}.
     */
    public synchronized boolean hasVisibleScanoutContent() {
        return hasActiveScanout() && scanoutHasVisiblePixels;
    }

    public synchronized int getScanoutWidth() {
        return hasActiveScanout() ? scanoutW : 0;
    }

    public synchronized int getScanoutHeight() {
        return hasActiveScanout() ? scanoutH : 0;
    }

    public synchronized int getTotalDisplayInfoQueries() {
        return totalDisplayInfoQueries;
    }

    public synchronized int getTotalFlushes() {
        return totalFlushes;
    }

    public synchronized boolean hasDirtyTiles() {
        return hasDirtyRegion || fullDirty;
    }

    public synchronized int getDirtyTileCount() {
        if (fullDirty) {
            return dirtyTotalTiles;
        }
        if (!hasDirtyRegion || dirtyTiles == null) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < dirtyTiles.length; i++) {
            count += Long.bitCount(dirtyTiles[i]);
        }
        return count;
    }

    public synchronized boolean isCursorVisible() {
        return cursorVisible;
    }

    public synchronized int getCursorX() {
        return cursorX;
    }

    public synchronized int getCursorY() {
        return cursorY;
    }

    public synchronized int getCursorHotX() {
        return cursorHotX;
    }

    public synchronized int getCursorHotY() {
        return cursorHotY;
    }

    public synchronized int getCursorResourceId() {
        return cursorResourceId;
    }

    public void setPresentListener(PresentListener listener) {
        this.presentListener = listener;
    }

    /**
     * Immediately publishes the current tear-free presented front buffer (with cursor overlay if
     * visible) to the registered {@link PresentListener}, if any.
     */
    public synchronized void publishCurrentFrameToListener() {
        if (presentedValid && presentedPixels != null && presentedW > 0 && presentedH > 0) {
            notifyPresentListenerLocked(0, presentedH - 1);
        }
    }

    public synchronized void markAllDirty() {
        if (hasActiveScanout()) {
            fullDirty = true;
            hasDirtyRegion = true;
        }
    }

    private void configureDirtyBitsetLocked(int w, int h) {
        if (w <= 0 || h <= 0) {
            this.dirtyTilesX = 0;
            this.dirtyTilesY = 0;
            this.dirtyTotalTiles = 0;
            this.dirtyTiles = new long[1];
            return;
        }
        int tx = (w + TILE_SIZE - 1) / TILE_SIZE;
        int ty = (h + TILE_SIZE - 1) / TILE_SIZE;
        int total = tx * ty;
        int words = Math.max(1, (total + 63) >>> 6);
        this.dirtyTilesX = tx;
        this.dirtyTilesY = ty;
        this.dirtyTotalTiles = total;
        if (this.dirtyTiles == null || this.dirtyTiles.length < words) {
            this.dirtyTiles = new long[words];
        } else {
            Arrays.fill(this.dirtyTiles, 0L);
        }
    }

    private void markScanoutRectDirtyLocked(int x0, int y0, int x1, int y1) {
        if (scanoutW <= 0 || scanoutH <= 0 || dirtyTilesX <= 0 || dirtyTilesY <= 0) {
            return;
        }
        int cx0 = Math.max(0, x0);
        int cy0 = Math.max(0, y0);
        int cx1 = Math.min(scanoutW, x1);
        int cy1 = Math.min(scanoutH, y1);
        if (cx0 >= cx1 || cy0 >= cy1) {
            return;
        }
        int tx0 = cx0 >>> 5;
        int tx1 = (cx1 - 1) >>> 5;
        int ty0 = cy0 >>> 5;
        int ty1 = (cy1 - 1) >>> 5;
        for (int ty = ty0; ty <= ty1; ty++) {
            int rowBase = ty * dirtyTilesX;
            for (int tx = tx0; tx <= tx1; tx++) {
                int tileIdx = rowBase + tx;
                int wordIdx = tileIdx >>> 6;
                if (wordIdx >= 0 && wordIdx < dirtyTiles.length) {
                    dirtyTiles[wordIdx] |= (1L << (tileIdx & 63));
                }
            }
        }
        hasDirtyRegion = true;
    }

    /**
     * Updates the advertised display head resolution and triggers a live hotplug resize event
     * ({@link #VIRTIO_GPU_EVENT_DISPLAY} + {@code ConfigGeneration} increment + PLIC IRQ 13) so
     * Linux {@code virtio-gpu.ko} re-queries {@code GET_DISPLAY_INFO} and resizes DRM/KMS/fbcon
     * without rebooting.
     */
    public synchronized void setDisplaySize(int newWidth, int newHeight) {
        int w = clampDim(newWidth, ScreenT4Buffer.MIN_WIDTH, ScreenT4Buffer.MAX_WIDTH);
        int h = clampDim(newHeight, ScreenT4Buffer.MIN_HEIGHT, ScreenT4Buffer.MAX_HEIGHT);
        if (w == this.displayWidth && h == this.displayHeight) {
            return;
        }
        this.displayWidth = w;
        this.displayHeight = h;
        this.eventsRead |= VIRTIO_GPU_EVENT_DISPLAY;
        this.configGeneration++;
        if ((this.status & VIRTIO_CONFIG_S_DRIVER_OK) != 0) {
            this.interruptStatus |= VIRTIO_MMIO_INT_CONFIG;
            updateIrq();
        }
    }

    /**
     * Reads a single pixel as 24-bit RGB ({@code 0x00RRGGBB}) from the active presented scanout for
     * tests (falling back to the active scanout resource if not yet presented).
     */
    public synchronized int getScanoutPixelRgb24(int x, int y) {
        if (presentedValid && presentedPixels != null && x >= 0 && y >= 0 && x < presentedW && y < presentedH) {
            return presentedPixels[y * presentedW + x] & 0x00FF_FFFF;
        }
        Resource2D res = resources.get(Integer.valueOf(scanoutResourceId));
        if (res == null || x < 0 || y < 0 || x >= scanoutW || y >= scanoutH) {
            return 0;
        }
        int rx = scanoutX + x;
        int ry = scanoutY + y;
        if (rx < 0 || ry < 0 || rx >= res.width || ry >= res.height) {
            return 0;
        }
        return res.pixels[ry * res.width + rx] & 0x00FF_FFFF;
    }

    private void snapshotFullScanoutToPresentedLocked(Resource2D res) {
        if (res == null || scanoutW <= 0 || scanoutH <= 0) {
            return;
        }
        int needed = scanoutW * scanoutH;
        if (presentedPixels == null || presentedPixels.length != needed) {
            presentedPixels = new int[needed];
        }
        for (int r = 0; r < scanoutH; r++) {
            int srcOff = (scanoutY + r) * res.width + scanoutX;
            int dstOff = r * scanoutW;
            for (int c = 0; c < scanoutW; c++) {
                presentedPixels[dstOff + c] = 0xFF00_0000 | (res.pixels[srcOff + c] & 0x00FF_FFFF);
            }
        }
        presentedW = scanoutW;
        presentedH = scanoutH;
        presentedValid = true;
    }

    private void copyScanoutSubrectToPresentedLocked(Resource2D res, int ix0, int iy0, int ix1, int iy1) {
        int rw = ix1 - ix0;
        for (int row = iy0; row < iy1; row++) {
            int srcOff = (scanoutY + row) * res.width + (scanoutX + ix0);
            int dstOff = row * presentedW + ix0;
            for (int c = 0; c < rw; c++) {
                presentedPixels[dstOff + c] = 0xFF00_0000 | (res.pixels[srcOff + c] & 0x00FF_FFFF);
            }
        }
    }

    private int[] preparePresentedOutputLocked() {
        boolean curVis = this.cursorVisible && this.cursorPixels != null && this.cursorW > 0 && this.cursorH > 0;
        if (!curVis) {
            return presentedPixels;
        }
        int len = presentedW * presentedH;
        if (presentedOutputScratch == null || presentedOutputScratch.length != len) {
            presentedOutputScratch = new int[len];
        }
        System.arraycopy(presentedPixels, 0, presentedOutputScratch, 0, len);
        compositeCursorOntoBuffer(presentedOutputScratch, presentedW, presentedH, 0, 0);
        return presentedOutputScratch;
    }

    private void notifyPresentListenerLocked(int dirtyMinY, int dirtyMaxY) {
        PresentListener listener = this.presentListener;
        if (listener == null || !presentedValid || presentedPixels == null || presentedW <= 0 || presentedH <= 0) {
            return;
        }
        int minY = Math.max(0, Math.min(presentedH - 1, dirtyMinY));
        int maxY = Math.max(minY, Math.min(presentedH - 1, dirtyMaxY));
        int[] out = preparePresentedOutputLocked();
        listener.onFramePresented(out, presentedW, presentedH, minY, maxY);
    }

    /**
     * Copies flushed scanout updates EXCLUSIVELY from the atomic presented front buffer into
     * {@code target} under ONE single {@link ScreenT4Buffer} lock acquisition without ever mutating
     * {@code target}'s resolution (scales/letterboxes cleanly if scanout dimensions temporarily
     * differ from {@code target}). Returns the number of tiles copied.
     */
    public synchronized int syncDirtyTo(ScreenT4Buffer target, boolean forceFull) {
        if (target == null) {
            return 0;
        }
        if (!presentedValid || presentedPixels == null || presentedW <= 0 || presentedH <= 0) {
            return 0;
        }
        boolean doFull = forceFull || fullDirty;
        if (!doFull && !hasDirtyRegion) {
            return 0;
        }

        int[] src = preparePresentedOutputLocked();
        int dstW = target.getWidth();
        int dstH = target.getHeight();
        boolean exactMatch = (presentedW == dstW && presentedH == dstH);

        if (!exactMatch) {
            hasDirtyRegion = false;
            fullDirty = false;
            Arrays.fill(dirtyTiles, 0L);
            target.blitScaledXrgb32(src, presentedW, presentedH, 0, 0, presentedW, presentedH);
            return target.getTotalTiles();
        }

        int copied = target
            .commitTilesFromXrgb32Bits(src, presentedW, presentedH, dirtyTiles, dirtyTilesX, dirtyTilesY, doFull);
        Arrays.fill(dirtyTiles, 0L);
        hasDirtyRegion = false;
        fullDirty = false;
        return copied;
    }

    /**
     * Non-destructive multi-target fan-out variant of {@link #syncDirtyTo(ScreenT4Buffer, boolean)}.
     * Prepares the composited scanout pixels once, commits dirty tiles (or full catch-up for targets
     * with {@code forceFullPerTarget[i] == true}) into every non-null target, and clears producer
     * dirty bits once at the end.
     */
    public synchronized int syncDirtyTo(ScreenT4Buffer[] targets, boolean[] forceFullPerTarget) {
        if (targets == null || targets.length == 0) {
            return 0;
        }
        if (!presentedValid || presentedPixels == null || presentedW <= 0 || presentedH <= 0) {
            return 0;
        }
        boolean producerDirty = fullDirty || hasDirtyRegion;
        boolean anyForceFull = false;
        if (forceFullPerTarget != null) {
            int limit = Math.min(targets.length, forceFullPerTarget.length);
            for (int i = 0; i < limit; i++) {
                if (targets[i] != null && forceFullPerTarget[i]) {
                    anyForceFull = true;
                    break;
                }
            }
        }
        if (!producerDirty && !anyForceFull) {
            return 0;
        }

        int[] src = preparePresentedOutputLocked();
        int maxCopied = 0;
        boolean syncedAny = false;
        for (int i = 0; i < targets.length; i++) {
            ScreenT4Buffer target = targets[i];
            if (target == null) {
                continue;
            }
            boolean targetForce = (forceFullPerTarget != null && i < forceFullPerTarget.length)
                && forceFullPerTarget[i];
            boolean doFull = targetForce || fullDirty;
            if (!doFull && !producerDirty) {
                continue;
            }
            syncedAny = true;
            int copied;
            int dstW = target.getWidth();
            int dstH = target.getHeight();
            if (presentedW != dstW || presentedH != dstH) {
                target.blitScaledXrgb32(src, presentedW, presentedH, 0, 0, presentedW, presentedH);
                copied = target.getTotalTiles();
            } else {
                copied = target
                    .commitTilesFromXrgb32Bits(src, presentedW, presentedH, dirtyTiles, dirtyTilesX, dirtyTilesY,
                        doFull);
            }
            if (copied > maxCopied) {
                maxCopied = copied;
            }
        }
        if (syncedAny && producerDirty) {
            Arrays.fill(dirtyTiles, 0L);
            hasDirtyRegion = false;
            fullDirty = false;
        }
        return maxCopied;
    }

    private void compositeCursorOntoBuffer(int[] dst, int dstW, int dstH, int originX, int originY) {
        int[] cur = this.cursorPixels;
        if (cur == null || cursorW <= 0 || cursorH <= 0) {
            return;
        }
        int x0 = Math.max(originX, cursorX);
        int y0 = Math.max(originY, cursorY);
        int x1 = Math.min(originX + dstW, cursorX + cursorW);
        int y1 = Math.min(originY + dstH, cursorY + cursorH);
        if (x0 >= x1 || y0 >= y1) {
            return;
        }
        for (int sy = y0; sy < y1; sy++) {
            int cy = sy - cursorY;
            int dy = sy - originY;
            int cRow = cy * cursorW;
            int dRow = dy * dstW;
            for (int sx = x0; sx < x1; sx++) {
                int argb = cur[cRow + (sx - cursorX)];
                int a = (argb >>> 24) & 0xFF;
                if (a == 0) {
                    continue;
                }
                int dIdx = dRow + (sx - originX);
                if (a == 255) {
                    dst[dIdx] = 0xFF00_0000 | (argb & 0x00FF_FFFF);
                } else {
                    int bg = dst[dIdx];
                    int invA = 255 - a;
                    int r = (((argb >>> 16) & 0xFF) * a + ((bg >>> 16) & 0xFF) * invA + 127) / 255;
                    int g = (((argb >>> 8) & 0xFF) * a + ((bg >>> 8) & 0xFF) * invA + 127) / 255;
                    int b = ((argb & 0xFF) * a + (bg & 0xFF) * invA + 127) / 255;
                    dst[dIdx] = 0xFF00_0000 | (r << 16) | (g << 8) | b;
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // VirtIO-MMIO v2 register interface
    // -------------------------------------------------------------------------

    private long getDeviceFeatures() {
        return VIRTIO_F_VERSION_1;
    }

    private void updateIrq() {
        if (plic != null) {
            plic.setIrqLevel(IRQ_NUM, interruptStatus != 0);
        }
    }

    private VirtQueue selectedQueue() {
        if (queueSel >= 0 && queueSel < NUM_QUEUES) {
            return queues[queueSel];
        }
        return null;
    }

    private int readConfigWord(int wordIdx) {
        if (wordIdx == 0) {
            return eventsRead;
        }
        if (wordIdx == 1) {
            return 0; // events_clear is write-only
        }
        if (wordIdx == 2) {
            return 1; // num_scanouts = 1
        }
        if (wordIdx == 3) {
            return 0; // num_capsets = 0 (2D only)
        }
        return 0;
    }

    private int readConfigByte(int cfgOff) {
        if (cfgOff < 0 || cfgOff >= 16) {
            return 0;
        }
        int word = readConfigWord(cfgOff >>> 2);
        int shift = (cfgOff & 3) * 8;
        return (word >>> shift) & 0xFF;
    }

    @Override
    public synchronized int read8(long offset) {
        if (offset >= REG_CONFIG_BASE) {
            return readConfigByte((int) (offset - REG_CONFIG_BASE));
        }
        int word = read32(offset & ~3L);
        int shift = (int) ((offset & 3L) * 8L);
        return (word >>> shift) & 0xFF;
    }

    @Override
    public synchronized int read16(long offset) {
        if (offset >= REG_CONFIG_BASE) {
            int base = (int) (offset - REG_CONFIG_BASE);
            return readConfigByte(base) | (readConfigByte(base + 1) << 8);
        }
        int word = read32(offset & ~3L);
        int shift = (int) ((offset & 2L) * 8L);
        return (word >>> shift) & 0xFFFF;
    }

    @Override
    public synchronized int read32(long offset) {
        if (offset >= REG_CONFIG_BASE) {
            int base = (int) (offset - REG_CONFIG_BASE);
            return readConfigByte(base) | (readConfigByte(base + 1) << 8)
                | (readConfigByte(base + 2) << 16)
                | (readConfigByte(base + 3) << 24);
        }
        if (offset == REG_MAGIC_VALUE) {
            return MAGIC_VALUE;
        }
        if (offset == REG_VERSION) {
            return VERSION_MODERN;
        }
        if (offset == REG_DEVICE_ID) {
            return DEVICE_ID_GPU;
        }
        if (offset == REG_VENDOR_ID) {
            return VENDOR_ID_QEMU;
        }
        if (offset == REG_DEVICE_FEATURES) {
            long feats = getDeviceFeatures();
            if (deviceFeaturesSel == 0) {
                return (int) feats;
            }
            if (deviceFeaturesSel == 1) {
                return (int) (feats >>> 32);
            }
            return 0;
        }
        if (offset == REG_QUEUE_NUM_MAX) {
            return selectedQueue() != null ? QUEUE_NUM_MAX : 0;
        }
        if (offset == REG_QUEUE_READY) {
            VirtQueue q = selectedQueue();
            return (q != null && q.ready) ? 1 : 0;
        }
        if (offset == REG_INTERRUPT_STATUS) {
            return interruptStatus;
        }
        if (offset == REG_STATUS) {
            return status;
        }
        if (offset == REG_QUEUE_DESC_LOW) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) q.descAddr : 0;
        }
        if (offset == REG_QUEUE_DESC_HIGH) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) (q.descAddr >>> 32) : 0;
        }
        if (offset == REG_QUEUE_DRIVER_LOW) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) q.availAddr : 0;
        }
        if (offset == REG_QUEUE_DRIVER_HIGH) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) (q.availAddr >>> 32) : 0;
        }
        if (offset == REG_QUEUE_DEVICE_LOW) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) q.usedAddr : 0;
        }
        if (offset == REG_QUEUE_DEVICE_HIGH) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) (q.usedAddr >>> 32) : 0;
        }
        if (offset == REG_SHM_LEN_LOW || offset == REG_SHM_LEN_HIGH) {
            // VirtIO-MMIO v2 spec 4.2.2: return ~0ULL when no SHM region exists for SHMSel.
            return -1;
        }
        if (offset == REG_CONFIG_GENERATION) {
            return configGeneration;
        }
        return 0;
    }

    @Override
    public synchronized long read64(long offset) {
        long lo = read32(offset) & 0xFFFF_FFFFL;
        long hi = read32(offset + 4L) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    @Override
    public synchronized void write8(long offset, int value) {
        if (offset >= REG_CONFIG_BASE + 4L && offset < REG_CONFIG_BASE + 8L) {
            int shift = (int) ((offset - (REG_CONFIG_BASE + 4L)) * 8L);
            eventsRead &= ~((value & 0xFF) << shift);
            return;
        }
        if (offset < REG_CONFIG_BASE) {
            write32(offset & ~3L, value & 0xFF);
        }
    }

    @Override
    public synchronized void write16(long offset, int value) {
        if (offset >= REG_CONFIG_BASE + 4L && offset < REG_CONFIG_BASE + 8L) {
            int shift = (int) ((offset - (REG_CONFIG_BASE + 4L)) * 8L);
            eventsRead &= ~((value & 0xFFFF) << shift);
            return;
        }
        if (offset < REG_CONFIG_BASE) {
            write32(offset & ~3L, value & 0xFFFF);
        }
    }

    @Override
    public synchronized void write32(long offset, int value) {
        if (offset == REG_CONFIG_BASE + 4L) {
            // events_clear: clear matching event bits
            eventsRead &= ~value;
            return;
        }
        if (offset == REG_DEVICE_FEATURES_SEL) {
            deviceFeaturesSel = value;
            return;
        }
        if (offset == REG_DRIVER_FEATURES_SEL) {
            driverFeaturesSel = value;
            return;
        }
        if (offset == REG_DRIVER_FEATURES) {
            if (driverFeaturesSel == 0) {
                driverFeatures = (driverFeatures & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            } else if (driverFeaturesSel == 1) {
                driverFeatures = (driverFeatures & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            }
            return;
        }
        if (offset == REG_QUEUE_SEL) {
            queueSel = value;
            return;
        }
        if (offset == REG_QUEUE_NUM) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.num = Math.max(0, Math.min(value, QUEUE_NUM_MAX));
            }
            return;
        }
        if (offset == REG_QUEUE_READY) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.ready = (value != 0);
                if (q.ready) {
                    if (q.num <= 0) {
                        // QEMU initializes virtqueue num = QUEUE_NUM_MAX on reset; EDK II
                        // VirtioGpuDxe uses GetQueueNumMax() without writing REG_QUEUE_NUM.
                        q.num = QUEUE_NUM_MAX;
                    }
                } else {
                    q.lastAvailIdx = 0;
                    q.lastUsedIdx = 0;
                }
            }
            return;
        }
        if (offset == REG_QUEUE_NOTIFY) {
            int qIdx = value;
            if (qIdx == QUEUE_CONTROL) {
                processControlQueue();
            } else if (qIdx == QUEUE_CURSOR) {
                processCursorQueue();
            }
            return;
        }
        if (offset == REG_INTERRUPT_ACK) {
            interruptStatus &= ~value;
            updateIrq();
            return;
        }
        if (offset == REG_STATUS) {
            if (value == 0) {
                resetDeviceState(false);
            } else {
                status = value;
            }
            return;
        }
        if (offset == REG_QUEUE_DESC_LOW) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.descAddr = (q.descAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            }
            return;
        }
        if (offset == REG_QUEUE_DESC_HIGH) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.descAddr = (q.descAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            }
            return;
        }
        if (offset == REG_QUEUE_DRIVER_LOW) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.availAddr = (q.availAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            }
            return;
        }
        if (offset == REG_QUEUE_DRIVER_HIGH) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.availAddr = (q.availAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            }
            return;
        }
        if (offset == REG_QUEUE_DEVICE_LOW) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.usedAddr = (q.usedAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            }
            return;
        }
        if (offset == REG_QUEUE_DEVICE_HIGH) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.usedAddr = (q.usedAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            }
        }
    }

    @Override
    public synchronized void write64(long offset, long value) {
        write32(offset, (int) value);
        write32(offset + 4L, (int) (value >>> 32));
    }

    // -------------------------------------------------------------------------
    // VirtQueue processing (controlq + cursorq)
    // -------------------------------------------------------------------------

    private void processControlQueue() {
        VirtQueue q = queues[QUEUE_CONTROL];
        if (!q.ready || q.num <= 0) {
            return;
        }
        boolean completedAny = false;
        try {
            int availIdx = ram.read16(q.availAddr + 2L) & 0xFFFF;
            while (q.lastAvailIdx != availIdx) {
                int ringSlot = q.lastAvailIdx % q.num;
                int headDesc = ram.read16(q.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                q.lastAvailIdx = (q.lastAvailIdx + 1) & 0xFFFF;

                int bytesWritten = handleControlChain(q, headDesc);
                pushUsed(q, headDesc, bytesWritten);
                completedAny = true;
            }
        } catch (TrapException ignored) {
            // Malformed guest ring pointers: ignore cleanly without crashing host.
        }
        if (completedAny) {
            interruptStatus |= VIRTIO_MMIO_INT_VRING;
            updateIrq();
        }
    }

    private void processCursorQueue() {
        VirtQueue q = queues[QUEUE_CURSOR];
        if (!q.ready || q.num <= 0) {
            return;
        }
        boolean completedAny = false;
        try {
            int availIdx = ram.read16(q.availAddr + 2L) & 0xFFFF;
            while (q.lastAvailIdx != availIdx) {
                int ringSlot = q.lastAvailIdx % q.num;
                int headDesc = ram.read16(q.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                q.lastAvailIdx = (q.lastAvailIdx + 1) & 0xFFFF;

                List<Descriptor> chain = readChain(q, headDesc);
                byte[] req = readReadableBytes(chain);
                byte[] resp = handleCursorCommand(req);
                int written = writeWritableBytes(chain, resp);
                pushUsed(q, headDesc, written);
                completedAny = true;
            }
        } catch (TrapException ignored) {
            // Ignore malformed cursorq pointers.
        }
        if (completedAny) {
            interruptStatus |= VIRTIO_MMIO_INT_VRING;
            updateIrq();
        }
    }

    private List<Descriptor> readChain(VirtQueue q, int headDesc) throws TrapException {
        List<Descriptor> out = new ArrayList<Descriptor>(4);
        int idx = headDesc;
        for (int hops = 0; hops < q.num; hops++) {
            if (idx < 0 || idx >= q.num) {
                break;
            }
            long d = q.descAddr + (long) idx * 16L;
            long addr = ram.read64(d);
            int len = ram.read32(d + 8L);
            int flags = ram.read16(d + 12L) & 0xFFFF;
            int next = ram.read16(d + 14L) & 0xFFFF;
            out.add(new Descriptor(addr, len, flags));
            if ((flags & VRING_DESC_F_NEXT) == 0) {
                break;
            }
            idx = next;
        }
        return out;
    }

    private byte[] readReadableBytes(List<Descriptor> chain) throws TrapException {
        long totalLong = 0L;
        for (int i = 0; i < chain.size(); i++) {
            Descriptor d = chain.get(i);
            if ((d.flags & VRING_DESC_F_WRITE) == 0 && d.len > 0) {
                totalLong += (long) d.len;
                if (totalLong > 1024L * 1024L) {
                    return new byte[0];
                }
            }
        }
        int total = (int) totalLong;
        if (total <= 0) {
            return new byte[0];
        }
        byte[] buf = new byte[total];
        int pos = 0;
        for (int i = 0; i < chain.size(); i++) {
            Descriptor d = chain.get(i);
            if ((d.flags & VRING_DESC_F_WRITE) == 0 && d.len > 0) {
                byte[] chunk = ram.readBytes(d.addr, d.len);
                System.arraycopy(chunk, 0, buf, pos, chunk.length);
                pos += chunk.length;
            }
        }
        return buf;
    }

    private int writeWritableBytes(List<Descriptor> chain, byte[] resp) throws TrapException {
        if (resp == null || resp.length == 0) {
            return 0;
        }
        int pos = 0;
        for (int i = 0; i < chain.size() && pos < resp.length; i++) {
            Descriptor d = chain.get(i);
            if ((d.flags & VRING_DESC_F_WRITE) != 0 && d.len > 0) {
                int n = Math.min(d.len, resp.length - pos);
                ram.writeBytes(d.addr, resp, pos, n);
                pos += n;
            }
        }
        return pos;
    }

    private void pushUsed(VirtQueue q, int headDesc, int len) throws TrapException {
        int usedSlot = q.lastUsedIdx % q.num;
        long elemAddr = q.usedAddr + 4L + (long) usedSlot * 8L;
        ram.write32(elemAddr, headDesc);
        ram.write32(elemAddr + 4L, len);
        q.lastUsedIdx = (q.lastUsedIdx + 1) & 0xFFFF;
        ram.write16(q.usedAddr + 2L, q.lastUsedIdx);
    }

    // -------------------------------------------------------------------------
    // VirtIO-GPU 2D command dispatcher
    // -------------------------------------------------------------------------

    private int handleControlChain(VirtQueue q, int headDesc) throws TrapException {
        List<Descriptor> chain = readChain(q, headDesc);
        byte[] req = readReadableBytes(chain);
        byte[] resp = dispatchControlCommand(req);
        return writeWritableBytes(chain, resp);
    }

    private byte[] dispatchControlCommand(byte[] req) {
        if (req.length < CTRL_HDR_SIZE) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        int cmdType = getLe32(req, 0);
        switch (cmdType) {
            case VIRTIO_GPU_CMD_GET_DISPLAY_INFO:
                return cmdGetDisplayInfo(req);
            case VIRTIO_GPU_CMD_RESOURCE_CREATE_2D:
                return cmdResourceCreate2D(req);
            case VIRTIO_GPU_CMD_RESOURCE_UNREF:
                return cmdResourceUnref(req);
            case VIRTIO_GPU_CMD_SET_SCANOUT:
                return cmdSetScanout(req);
            case VIRTIO_GPU_CMD_RESOURCE_FLUSH:
                return cmdResourceFlush(req);
            case VIRTIO_GPU_CMD_TRANSFER_TO_HOST_2D:
                return cmdTransferToHost2D(req);
            case VIRTIO_GPU_CMD_RESOURCE_ATTACH_BACKING:
                return cmdAttachBacking(req);
            case VIRTIO_GPU_CMD_RESOURCE_DETACH_BACKING:
                return cmdDetachBacking(req);
            case VIRTIO_GPU_CMD_UPDATE_CURSOR:
            case VIRTIO_GPU_CMD_MOVE_CURSOR:
                return handleCursorCommand(req);
            default:
                return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_UNSPEC, req, CTRL_HDR_SIZE);
        }
    }

    private byte[] cmdGetDisplayInfo(byte[] req) {
        totalDisplayInfoQueries++;
        // Header (24B) + 16 * struct virtio_gpu_display_one (24B each) = 408B
        byte[] resp = buildHeaderResponse(
            VIRTIO_GPU_RESP_OK_DISPLAY_INFO,
            req,
            CTRL_HDR_SIZE + VIRTIO_GPU_MAX_SCANOUTS * 24);
        // pmodes[0]: rect {0, 0, displayWidth, displayHeight}, enabled=1, flags=0
        int off = CTRL_HDR_SIZE;
        putLe32(resp, off + 0, 0); // x
        putLe32(resp, off + 4, 0); // y
        putLe32(resp, off + 8, displayWidth);
        putLe32(resp, off + 12, displayHeight);
        putLe32(resp, off + 16, 1); // enabled
        putLe32(resp, off + 20, 0); // flags
        return resp;
    }

    private byte[] cmdResourceCreate2D(byte[] req) {
        if (req.length < 40) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        int resId = getLe32(req, 24);
        int format = getLe32(req, 28);
        int w = getLe32(req, 32);
        int h = getLe32(req, 36);
        if (resId == 0 || resources.containsKey(Integer.valueOf(resId))) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_RESOURCE_ID, req, CTRL_HDR_SIZE);
        }
        long resPixels = (long) w * (long) h;
        if (w <= 0 || h <= 0 || w > MAX_RESOURCE_DIM || h > MAX_RESOURCE_DIM || resPixels > MAX_RESOURCE_PIXELS) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        if (resources.size() >= MAX_RESOURCES || totalAllocatedPixels + resPixels > MAX_TOTAL_RESOURCE_PIXELS) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_OUT_OF_MEMORY, req, CTRL_HDR_SIZE);
        }
        resources.put(Integer.valueOf(resId), new Resource2D(resId, format, w, h));
        totalAllocatedPixels += resPixels;
        return buildHeaderResponse(VIRTIO_GPU_RESP_OK_NODATA, req, CTRL_HDR_SIZE);
    }

    private byte[] cmdResourceUnref(byte[] req) {
        if (req.length < 32) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        int resId = getLe32(req, 24);
        Resource2D removed = resources.remove(Integer.valueOf(resId));
        if (removed == null) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_RESOURCE_ID, req, CTRL_HDR_SIZE);
        }
        totalAllocatedPixels = Math.max(0L, totalAllocatedPixels - (long) removed.width * (long) removed.height);
        if (scanoutResourceId == resId) {
            scanoutResourceId = 0;
            scanoutW = 0;
            scanoutH = 0;
            scanoutHasVisiblePixels = false;
            presentedValid = false;
            presentedW = 0;
            presentedH = 0;
            hasDirtyRegion = false;
            fullDirty = false;
            configureDirtyBitsetLocked(0, 0);
        }
        if (cursorResourceId == resId) {
            boolean hadCursor = (cursorVisible && cursorW > 0 && cursorH > 0);
            int oldMinY = cursorY;
            int oldMaxY = cursorY + cursorH - 1;
            if (hadCursor) {
                markScanoutRectDirtyLocked(cursorX, cursorY, cursorX + cursorW, cursorY + cursorH);
            }
            cursorVisible = false;
            cursorResourceId = 0;
            cursorW = 0;
            cursorH = 0;
            cursorPixels = null;
            if (hadCursor && presentedValid && scanoutHasVisiblePixels) {
                notifyPresentListenerLocked(oldMinY, oldMaxY);
            }
        }
        return buildHeaderResponse(VIRTIO_GPU_RESP_OK_NODATA, req, CTRL_HDR_SIZE);
    }

    private byte[] cmdSetScanout(byte[] req) {
        if (req.length < 48) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        int rx = getLe32(req, 24);
        int ry = getLe32(req, 28);
        int rw = getLe32(req, 32);
        int rh = getLe32(req, 36);
        int scanoutId = getLe32(req, 40);
        int resId = getLe32(req, 44);
        if (scanoutId != 0) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_SCANOUT_ID, req, CTRL_HDR_SIZE);
        }
        if (resId == 0) {
            scanoutResourceId = 0;
            scanoutX = 0;
            scanoutY = 0;
            scanoutW = 0;
            scanoutH = 0;
            scanoutHasVisiblePixels = false;
            presentedValid = false;
            presentedW = 0;
            presentedH = 0;
            hasDirtyRegion = false;
            fullDirty = false;
            configureDirtyBitsetLocked(0, 0);
            return buildHeaderResponse(VIRTIO_GPU_RESP_OK_NODATA, req, CTRL_HDR_SIZE);
        }
        Resource2D res = resources.get(Integer.valueOf(resId));
        if (res == null) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_RESOURCE_ID, req, CTRL_HDR_SIZE);
        }
        if (rx < 0 || ry < 0
            || rw <= 0
            || rh <= 0
            || (long) rx + (long) rw > (long) res.width
            || (long) ry + (long) rh > (long) res.height) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        scanoutResourceId = resId;
        scanoutX = rx;
        scanoutY = ry;
        scanoutW = rw;
        scanoutH = rh;
        configureDirtyBitsetLocked(rw, rh);
        boolean hasVisible = scanoutContainsNonZeroPixel(res, rx, ry, rw, rh);
        scanoutHasVisiblePixels = hasVisible;
        if (res.hasTransferred || hasVisible) {
            // Double-buffered page-flip or pre-transferred scanout: atomically snapshot into presented front buffer.
            snapshotFullScanoutToPresentedLocked(res);
            fullDirty = true;
            hasDirtyRegion = true;
            notifyPresentListenerLocked(0, presentedH - 1);
        } else {
            // Resource has never been transferred yet: do not flash blank into presentedPixels; wait for RESOURCE_FLUSH.
            fullDirty = false;
            hasDirtyRegion = false;
            if (presentedW != rw || presentedH != rh) {
                presentedValid = false;
            }
        }
        return buildHeaderResponse(VIRTIO_GPU_RESP_OK_NODATA, req, CTRL_HDR_SIZE);
    }

    private static boolean scanoutContainsNonZeroPixel(Resource2D res, int sx, int sy, int sw, int sh) {
        for (int row = 0; row < sh; row++) {
            int base = (sy + row) * res.width + sx;
            for (int col = 0; col < sw; col++) {
                if ((res.pixels[base + col] & 0x00FF_FFFF) != 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private byte[] cmdAttachBacking(byte[] req) {
        if (req.length < 32) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        int resId = getLe32(req, 24);
        int nrEntries = getLe32(req, 28);
        Resource2D res = resources.get(Integer.valueOf(resId));
        if (res == null) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_RESOURCE_ID, req, CTRL_HDR_SIZE);
        }
        if (nrEntries < 0 || nrEntries > MAX_BACKING_ENTRIES || (long) req.length < 32L + (long) nrEntries * 16L) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        List<MemEntry> entries = new ArrayList<MemEntry>(nrEntries);
        int off = 32;
        for (int i = 0; i < nrEntries; i++) {
            long addr = getLe64(req, off);
            int len = getLe32(req, off + 8);
            if (len > 0) {
                entries.add(new MemEntry(addr, len));
            }
            off += 16;
        }
        res.setBacking(entries);
        return buildHeaderResponse(VIRTIO_GPU_RESP_OK_NODATA, req, CTRL_HDR_SIZE);
    }

    private byte[] cmdDetachBacking(byte[] req) {
        if (req.length < 32) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        int resId = getLe32(req, 24);
        Resource2D res = resources.get(Integer.valueOf(resId));
        if (res == null) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_RESOURCE_ID, req, CTRL_HDR_SIZE);
        }
        res.setBacking(null);
        return buildHeaderResponse(VIRTIO_GPU_RESP_OK_NODATA, req, CTRL_HDR_SIZE);
    }

    private byte[] handleCursorCommand(byte[] req) {
        if (req == null || req.length < 56) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        int cmdType = getLe32(req, 0);
        int scanoutId = getLe32(req, 24);
        int cx = getLe32(req, 28);
        int cy = getLe32(req, 32);
        int resId = getLe32(req, 40);
        int hotX = getLe32(req, 44);
        int hotY = getLe32(req, 48);

        if (scanoutId != 0) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_OK_NODATA, req, CTRL_HDR_SIZE);
        }

        int dirtyMinY = Integer.MAX_VALUE;
        int dirtyMaxY = -1;
        if (cursorVisible && cursorW > 0 && cursorH > 0) {
            markScanoutRectDirtyLocked(cursorX, cursorY, cursorX + cursorW, cursorY + cursorH);
            dirtyMinY = Math.min(dirtyMinY, cursorY);
            dirtyMaxY = Math.max(dirtyMaxY, cursorY + cursorH - 1);
        }

        if (cmdType == VIRTIO_GPU_CMD_UPDATE_CURSOR) {
            cursorX = cx;
            cursorY = cy;
            cursorHotX = hotX;
            cursorHotY = hotY;
            cursorResourceId = resId;
            if (resId == 0) {
                cursorVisible = false;
                cursorW = 0;
                cursorH = 0;
                cursorPixels = null;
            } else {
                Resource2D cres = resources.get(Integer.valueOf(resId));
                if (cres == null) {
                    cursorVisible = false;
                    cursorW = 0;
                    cursorH = 0;
                    cursorPixels = null;
                } else {
                    snapshotCursorFromResourceLocked(cres);
                    cursorVisible = true;
                }
            }
        } else if (cmdType == VIRTIO_GPU_CMD_MOVE_CURSOR) {
            cursorX = cx;
            cursorY = cy;
        }

        if (cursorVisible && cursorW > 0 && cursorH > 0) {
            markScanoutRectDirtyLocked(cursorX, cursorY, cursorX + cursorW, cursorY + cursorH);
            dirtyMinY = Math.min(dirtyMinY, cursorY);
            dirtyMaxY = Math.max(dirtyMaxY, cursorY + cursorH - 1);
        }
        if (dirtyMinY <= dirtyMaxY && presentedValid && scanoutHasVisiblePixels) {
            notifyPresentListenerLocked(dirtyMinY, dirtyMaxY);
        }
        return buildHeaderResponse(VIRTIO_GPU_RESP_OK_NODATA, req, CTRL_HDR_SIZE);
    }

    private void snapshotCursorFromResourceLocked(Resource2D cres) {
        int cw = Math.min(MAX_CURSOR_SIZE, cres.width);
        int ch = Math.min(MAX_CURSOR_SIZE, cres.height);
        if (cursorPixels == null || cursorPixels.length != cw * ch) {
            cursorPixels = new int[cw * ch];
        }
        for (int r = 0; r < ch; r++) {
            System.arraycopy(cres.pixels, r * cres.width, cursorPixels, r * cw, cw);
        }
        cursorW = cw;
        cursorH = ch;
    }

    private byte[] cmdTransferToHost2D(byte[] req) {
        if (req.length < 56) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        int rx = getLe32(req, 24);
        int ry = getLe32(req, 28);
        int rw = getLe32(req, 32);
        int rh = getLe32(req, 36);
        long srcOffset = getLe64(req, 40);
        int resId = getLe32(req, 48);
        Resource2D res = resources.get(Integer.valueOf(resId));
        if (res == null) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_RESOURCE_ID, req, CTRL_HDR_SIZE);
        }
        if (res.backing == null || res.backing.isEmpty()) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        if (rx < 0 || ry < 0
            || rw <= 0
            || rh <= 0
            || (long) rx + (long) rw > (long) res.width
            || (long) ry + (long) rh > (long) res.height
            || srcOffset < 0L) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        transferRectFromBacking(res, rx, ry, rw, rh, srcOffset);
        res.hasTransferred = true;
        if (cursorVisible && resId == cursorResourceId) {
            snapshotCursorFromResourceLocked(res);
            markScanoutRectDirtyLocked(cursorX, cursorY, cursorX + cursorW, cursorY + cursorH);
            if (presentedValid && scanoutHasVisiblePixels) {
                notifyPresentListenerLocked(cursorY, cursorY + cursorH - 1);
            }
        }
        return buildHeaderResponse(VIRTIO_GPU_RESP_OK_NODATA, req, CTRL_HDR_SIZE);
    }

    private void transferRectFromBacking(Resource2D res, int rx, int ry, int rw, int rh, long srcOffset) {
        long strideBytes = (long) res.width * 4L;
        long[] addrs = res.backingAddrs;
        int[] lens = res.backingLens;
        if (addrs != null && lens != null && addrs.length > 0 && strideBytes <= (long) Integer.MAX_VALUE
            && NativeExecutionSession.readScatterGatherRect(
                ram,
                addrs,
                lens,
                addrs.length,
                srcOffset,
                (int) strideBytes,
                rw,
                rh,
                res.format,
                res.pixels,
                ry * res.width + rx,
                res.width)) {
            return;
        }
        int rowBytesLen = rw * 4;
        if (rowScratch.length < rowBytesLen) {
            rowScratch = new byte[rowBytesLen];
        }
        byte[] rowBuf = rowScratch;
        for (int row = 0; row < rh; row++) {
            long backingOff = srcOffset + (long) row * strideBytes;
            if (!readFromScatterGather(res, backingOff, rowBuf, rowBytesLen)) {
                continue;
            }
            int dstBase = (ry + row) * res.width + rx;
            decodeRowPixels(rowBuf, res.pixels, dstBase, rw, res.format);
        }
    }

    private boolean readFromScatterGather(Resource2D res, long byteOffset, byte[] dst, int len) {
        long[] addrs = res.backingAddrs;
        int[] lens = res.backingLens;
        long[] cum = res.backingCumOffsets;
        if (addrs == null || addrs.length == 0 || byteOffset < 0L || byteOffset >= res.backingTotalBytes) {
            return false;
        }
        int count = addrs.length;
        int idx;
        long entryStart;
        if (res.backingUniform4K) {
            // O(1) direct page lookup for standard 4 KiB scatter-gather lists (Linux virtio-gpu default)
            idx = (int) (byteOffset >>> 12);
            if (idx < 0 || idx >= count) {
                return false;
            }
            entryStart = ((long) idx) << 12;
        } else {
            // O(log N) binary search on precomputed cumulative offsets
            int lo = 0;
            int hi = count - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                if (cum[mid + 1] <= byteOffset) {
                    lo = mid + 1;
                } else if (cum[mid] > byteOffset) {
                    hi = mid - 1;
                } else {
                    lo = mid;
                    break;
                }
            }
            idx = lo;
            if (idx < 0 || idx >= count) {
                return false;
            }
            entryStart = cum[idx];
        }

        int dstPos = 0;
        while (dstPos < len && idx < count) {
            long localOff = (byteOffset + (long) dstPos) - entryStart;
            int eLen = lens[idx];
            int avail = (int) Math.min((long) (len - dstPos), (long) eLen - localOff);
            if (avail > 0) {
                try {
                    ram.readBytes(addrs[idx] + localOff, dst, dstPos, avail);
                } catch (TrapException ex) {
                    return false;
                }
                dstPos += avail;
            }
            entryStart += (long) eLen;
            idx++;
        }
        if (dstPos > 0 && dstPos < len) {
            Arrays.fill(dst, dstPos, len, (byte) 0);
        }
        return dstPos > 0;
    }

    private static void decodeRowPixels(byte[] srcBytes, int[] dstPixels, int dstBase, int pixelCount, int format) {
        boolean isRgba = (format == VIRTIO_GPU_FORMAT_R8G8B8A8_UNORM || format == VIRTIO_GPU_FORMAT_R8G8B8X8_UNORM);
        boolean isArgb = (format == VIRTIO_GPU_FORMAT_A8R8G8B8_UNORM || format == VIRTIO_GPU_FORMAT_X8R8G8B8_UNORM);
        boolean isAbgr = (format == VIRTIO_GPU_FORMAT_A8B8G8R8_UNORM || format == VIRTIO_GPU_FORMAT_X8B8G8R8_UNORM);
        boolean hasAlpha = (format == VIRTIO_GPU_FORMAT_B8G8R8A8_UNORM || format == VIRTIO_GPU_FORMAT_A8R8G8B8_UNORM
            || format == VIRTIO_GPU_FORMAT_R8G8B8A8_UNORM
            || format == VIRTIO_GPU_FORMAT_A8B8G8R8_UNORM);
        for (int i = 0; i < pixelCount; i++) {
            int o = i * 4;
            int b0 = srcBytes[o] & 0xFF;
            int b1 = srcBytes[o + 1] & 0xFF;
            int b2 = srcBytes[o + 2] & 0xFF;
            int b3 = srcBytes[o + 3] & 0xFF;
            int argb;
            if (isRgba) {
                // [R, G, B, A/X]
                int a = hasAlpha ? b3 : 0xFF;
                argb = (a << 24) | (b0 << 16) | (b1 << 8) | b2;
            } else if (isArgb) {
                // [A/X, R, G, B]
                int a = hasAlpha ? b0 : 0xFF;
                argb = (a << 24) | (b1 << 16) | (b2 << 8) | b3;
            } else if (isAbgr) {
                // [A/X, B, G, R]
                int a = hasAlpha ? b0 : 0xFF;
                argb = (a << 24) | (b3 << 16) | (b2 << 8) | b1;
            } else {
                // Default BGRA/BGRX (formats 1 & 2, standard Linux virtio-gpu XRGB8888 little-endian): [B, G, R, A/X]
                int a = hasAlpha ? b3 : 0xFF;
                argb = (a << 24) | (b2 << 16) | (b1 << 8) | b0;
            }
            dstPixels[dstBase + i] = argb;
        }
    }

    private byte[] cmdResourceFlush(byte[] req) {
        if (req.length < 48) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        int rx = getLe32(req, 24);
        int ry = getLe32(req, 28);
        int rw = getLe32(req, 32);
        int rh = getLe32(req, 36);
        int resId = getLe32(req, 40);
        Resource2D res = resources.get(Integer.valueOf(resId));
        if (res == null) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_RESOURCE_ID, req, CTRL_HDR_SIZE);
        }
        if (rx < 0 || ry < 0
            || rw < 0
            || rh < 0
            || (long) rx + (long) rw > (long) res.width
            || (long) ry + (long) rh > (long) res.height) {
            return buildHeaderResponse(VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER, req, CTRL_HDR_SIZE);
        }
        totalFlushes++;
        if (resId == scanoutResourceId && rw > 0 && rh > 0) {
            long sx0 = scanoutX;
            long sy0 = scanoutY;
            long sx1 = sx0 + (long) scanoutW;
            long sy1 = sy0 + (long) scanoutH;
            long rx0 = rx;
            long ry0 = ry;
            long rx1 = rx0 + (long) rw;
            long ry1 = ry0 + (long) rh;
            int ix0 = (int) (Math.max(sx0, rx0) - sx0);
            int iy0 = (int) (Math.max(sy0, ry0) - sy0);
            int ix1 = (int) (Math.min(sx1, rx1) - sx0);
            int iy1 = (int) (Math.min(sy1, ry1) - sy0);
            if (ix0 < ix1 && iy0 < iy1) {
                int notifyMinY;
                int notifyMaxY;
                if (!presentedValid || presentedPixels == null || presentedW != scanoutW || presentedH != scanoutH) {
                    snapshotFullScanoutToPresentedLocked(res);
                    fullDirty = true;
                    hasDirtyRegion = true;
                    notifyMinY = 0;
                    notifyMaxY = presentedH - 1;
                } else {
                    copyScanoutSubrectToPresentedLocked(res, ix0, iy0, ix1, iy1);
                    markScanoutRectDirtyLocked(ix0, iy0, ix1, iy1);
                    notifyMinY = iy0;
                    notifyMaxY = iy1 - 1;
                }
                if (!scanoutHasVisiblePixels
                    && scanoutContainsNonZeroPixel(res, scanoutX + ix0, scanoutY + iy0, ix1 - ix0, iy1 - iy0)) {
                    scanoutHasVisiblePixels = true;
                }
                if (scanoutHasVisiblePixels) {
                    notifyPresentListenerLocked(notifyMinY, notifyMaxY);
                }
            }
        }
        return buildHeaderResponse(VIRTIO_GPU_RESP_OK_NODATA, req, CTRL_HDR_SIZE);
    }

    private static byte[] buildHeaderResponse(int respType, byte[] req, int totalBytes) {
        byte[] resp = new byte[totalBytes];
        putLe32(resp, 0, respType);
        if (req != null && req.length >= CTRL_HDR_SIZE) {
            int reqFlags = getLe32(req, 4);
            if ((reqFlags & VIRTIO_GPU_FLAG_FENCE) != 0) {
                putLe32(resp, 4, VIRTIO_GPU_FLAG_FENCE);
                putLe64(resp, 8, getLe64(req, 8)); // fence_id
            }
            putLe32(resp, 16, getLe32(req, 16)); // ctx_id
            resp[20] = req[20]; // ring_idx
        }
        return resp;
    }

    // -------------------------------------------------------------------------
    // Reset & NBT persistence (optional tag for 100% backward-compat snapshots)
    // -------------------------------------------------------------------------

    @Override
    public synchronized void reset() {
        resetDeviceState(true);
    }

    private void resetDeviceState(boolean clearMetrics) {
        status = 0;
        deviceFeaturesSel = 0;
        driverFeatures = 0L;
        driverFeaturesSel = 0;
        queueSel = 0;
        interruptStatus = 0;
        eventsRead = 0;
        scanoutResourceId = 0;
        scanoutX = 0;
        scanoutY = 0;
        scanoutW = 0;
        scanoutH = 0;
        scanoutHasVisiblePixels = false;
        hasDirtyRegion = false;
        fullDirty = false;
        presentedPixels = null;
        presentedOutputScratch = null;
        presentedW = 0;
        presentedH = 0;
        presentedValid = false;
        configureDirtyBitsetLocked(0, 0);
        cursorVisible = false;
        cursorResourceId = 0;
        cursorX = 0;
        cursorY = 0;
        cursorHotX = 0;
        cursorHotY = 0;
        cursorW = 0;
        cursorH = 0;
        cursorPixels = null;
        resources.clear();
        totalAllocatedPixels = 0L;
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].reset();
        }
        if (clearMetrics) {
            totalDisplayInfoQueries = 0;
            totalFlushes = 0;
        }
        updateIrq();
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        nbt.setInteger(NBT_STATUS, status);
        nbt.setInteger(NBT_DEV_FEAT_SEL, deviceFeaturesSel);
        nbt.setLong(NBT_DRV_FEAT, driverFeatures);
        nbt.setInteger(NBT_DRV_FEAT_SEL, driverFeaturesSel);
        nbt.setInteger(NBT_QUEUE_SEL, queueSel);
        nbt.setInteger(NBT_IRQ_STATUS, interruptStatus);
        nbt.setInteger(NBT_CFG_GEN, configGeneration);
        nbt.setInteger(NBT_EVENTS_READ, eventsRead);
        nbt.setInteger(NBT_DISP_W, displayWidth);
        nbt.setInteger(NBT_DISP_H, displayHeight);
        nbt.setInteger(NBT_SCANOUT_RES, scanoutResourceId);
        nbt.setInteger(NBT_SCANOUT_X, scanoutX);
        nbt.setInteger(NBT_SCANOUT_Y, scanoutY);
        nbt.setInteger(NBT_SCANOUT_W, scanoutW);
        nbt.setInteger(NBT_SCANOUT_H, scanoutH);
        nbt.setBoolean(NBT_CUR_VIS, cursorVisible);
        nbt.setInteger(NBT_CUR_RES, cursorResourceId);
        nbt.setInteger(NBT_CUR_X, cursorX);
        nbt.setInteger(NBT_CUR_Y, cursorY);
        nbt.setInteger(NBT_CUR_HOT_X, cursorHotX);
        nbt.setInteger(NBT_CUR_HOT_Y, cursorHotY);
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].save(nbt, i);
        }

        NBTTagList resList = new NBTTagList();
        for (Resource2D res : resources.values()) {
            NBTTagCompound rt = new NBTTagCompound();
            rt.setInteger("id", res.id);
            rt.setInteger("fmt", res.format);
            rt.setInteger("w", res.width);
            rt.setInteger("h", res.height);
            if (res.backing != null && !res.backing.isEmpty()) {
                int n = res.backing.size();
                byte[] packed = new byte[n * 12];
                for (int i = 0; i < n; i++) {
                    MemEntry e = res.backing.get(i);
                    putLe64(packed, i * 12, e.addr);
                    putLe32(packed, i * 12 + 8, e.length);
                }
                rt.setByteArray("backing", packed);
            }
            resList.appendTag(rt);
        }
        nbt.setTag(NBT_RESOURCES, resList);

        Resource2D active = resources.get(Integer.valueOf(scanoutResourceId));
        if (active != null) {
            int[] toSave = (presentedValid && presentedPixels != null
                && presentedW == active.width
                && presentedH == active.height) ? presentedPixels : active.pixels;
            byte[] compressed = compressRgb24(toSave);
            if (compressed != null && compressed.length <= MAX_NBT_SCANOUT_ZLIB) {
                nbt.setByteArray(NBT_SCANOUT_ZLIB, compressed);
            }
        }
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        resetDeviceState(false);
        status = nbt.getInteger(NBT_STATUS);
        deviceFeaturesSel = nbt.getInteger(NBT_DEV_FEAT_SEL);
        driverFeatures = nbt.getLong(NBT_DRV_FEAT);
        driverFeaturesSel = nbt.getInteger(NBT_DRV_FEAT_SEL);
        queueSel = nbt.getInteger(NBT_QUEUE_SEL);
        interruptStatus = nbt.getInteger(NBT_IRQ_STATUS);
        configGeneration = nbt.getInteger(NBT_CFG_GEN);
        eventsRead = nbt.getInteger(NBT_EVENTS_READ);
        if (nbt.hasKey(NBT_DISP_W)) {
            displayWidth = clampDim(nbt.getInteger(NBT_DISP_W), ScreenT4Buffer.MIN_WIDTH, ScreenT4Buffer.MAX_WIDTH);
        }
        if (nbt.hasKey(NBT_DISP_H)) {
            displayHeight = clampDim(nbt.getInteger(NBT_DISP_H), ScreenT4Buffer.MIN_HEIGHT, ScreenT4Buffer.MAX_HEIGHT);
        }
        scanoutResourceId = nbt.getInteger(NBT_SCANOUT_RES);
        scanoutX = nbt.getInteger(NBT_SCANOUT_X);
        scanoutY = nbt.getInteger(NBT_SCANOUT_Y);
        scanoutW = nbt.getInteger(NBT_SCANOUT_W);
        scanoutH = nbt.getInteger(NBT_SCANOUT_H);
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].load(nbt, i);
            if (queues[i].ready && queues[i].num <= 0) {
                queues[i].num = QUEUE_NUM_MAX;
            }
        }

        if (nbt.hasKey(NBT_RESOURCES)) {
            NBTTagList resList = nbt.getTagList(NBT_RESOURCES, 10);
            for (int i = 0; i < resList.tagCount() && resources.size() < MAX_RESOURCES; i++) {
                NBTTagCompound rt = resList.getCompoundTagAt(i);
                int id = rt.getInteger("id");
                int fmt = rt.getInteger("fmt");
                int w = rt.getInteger("w");
                int h = rt.getInteger("h");
                long resPixels = (long) w * (long) h;
                if (id == 0 || w <= 0
                    || h <= 0
                    || w > MAX_RESOURCE_DIM
                    || h > MAX_RESOURCE_DIM
                    || resPixels > MAX_RESOURCE_PIXELS
                    || totalAllocatedPixels + resPixels > MAX_TOTAL_RESOURCE_PIXELS) {
                    continue;
                }
                Resource2D res = new Resource2D(id, fmt, w, h);
                if (rt.hasKey("backing")) {
                    byte[] packed = rt.getByteArray("backing");
                    int count = packed.length / 12;
                    List<MemEntry> entries = new ArrayList<MemEntry>(count);
                    for (int j = 0; j < count; j++) {
                        long addr = getLe64(packed, j * 12);
                        int len = getLe32(packed, j * 12 + 8);
                        if (len > 0) {
                            entries.add(new MemEntry(addr, len));
                        }
                    }
                    res.setBacking(entries);
                    // Rehydrate from restored guest RAM backing so scanout displays immediately.
                    transferRectFromBacking(res, 0, 0, res.width, res.height, 0L);
                    res.hasTransferred = true;
                }
                resources.put(Integer.valueOf(id), res);
                totalAllocatedPixels += resPixels;
            }
        }

        Resource2D active = resources.get(Integer.valueOf(scanoutResourceId));
        if (active != null && nbt.hasKey(NBT_SCANOUT_ZLIB)) {
            decompressRgb24(nbt.getByteArray(NBT_SCANOUT_ZLIB), active.pixels);
            active.hasTransferred = true;
        }
        if (active == null || scanoutX < 0
            || scanoutY < 0
            || scanoutW <= 0
            || scanoutH <= 0
            || (long) scanoutX + (long) scanoutW > (long) active.width
            || (long) scanoutY + (long) scanoutH > (long) active.height) {
            scanoutResourceId = 0;
            scanoutX = 0;
            scanoutY = 0;
            scanoutW = 0;
            scanoutH = 0;
            scanoutHasVisiblePixels = false;
            presentedValid = false;
            presentedW = 0;
            presentedH = 0;
            configureDirtyBitsetLocked(0, 0);
        } else {
            configureDirtyBitsetLocked(scanoutW, scanoutH);
            snapshotFullScanoutToPresentedLocked(active);
            scanoutHasVisiblePixels = scanoutContainsNonZeroPixel(active, scanoutX, scanoutY, scanoutW, scanoutH);
            fullDirty = true;
            hasDirtyRegion = true;
        }
        if (nbt.hasKey(NBT_CUR_RES)) {
            cursorResourceId = nbt.getInteger(NBT_CUR_RES);
            cursorX = nbt.getInteger(NBT_CUR_X);
            cursorY = nbt.getInteger(NBT_CUR_Y);
            cursorHotX = nbt.getInteger(NBT_CUR_HOT_X);
            cursorHotY = nbt.getInteger(NBT_CUR_HOT_Y);
            boolean wantVis = nbt.getBoolean(NBT_CUR_VIS);
            Resource2D cres = (cursorResourceId != 0) ? resources.get(Integer.valueOf(cursorResourceId)) : null;
            if (wantVis && cres != null) {
                snapshotCursorFromResourceLocked(cres);
                cursorVisible = true;
            } else {
                cursorVisible = false;
                cursorW = 0;
                cursorH = 0;
                cursorPixels = null;
            }
        }
        updateIrq();
    }

    // -------------------------------------------------------------------------
    // Little-endian & compression helpers
    // -------------------------------------------------------------------------

    private static int getLe32(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8)
            | ((buf[off + 2] & 0xFF) << 16)
            | ((buf[off + 3] & 0xFF) << 24);
    }

    private static long getLe64(byte[] buf, int off) {
        long lo = getLe32(buf, off) & 0xFFFF_FFFFL;
        long hi = getLe32(buf, off + 4) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    private static void putLe32(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((val >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((val >>> 24) & 0xFF);
    }

    private static void putLe64(byte[] dst, int off, long val) {
        putLe32(dst, off, (int) val);
        putLe32(dst, off + 4, (int) (val >>> 32));
    }

    private static byte[] compressRgb24(int[] src) {
        byte[] raw = new byte[src.length * 3];
        for (int i = 0; i < src.length; i++) {
            int p = src[i];
            int base = i * 3;
            raw[base] = (byte) ((p >>> 16) & 0xFF);
            raw[base + 1] = (byte) ((p >>> 8) & 0xFF);
            raw[base + 2] = (byte) (p & 0xFF);
        }
        Deflater def = new Deflater(Deflater.BEST_SPEED);
        try {
            def.setInput(raw);
            def.finish();
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(raw.length, 16384));
            byte[] buf = new byte[4096];
            while (!def.finished()) {
                int n = def.deflate(buf);
                if (n <= 0) {
                    break;
                }
                baos.write(buf, 0, n);
                if (baos.size() > MAX_NBT_SCANOUT_ZLIB) {
                    return null;
                }
            }
            return baos.toByteArray();
        } finally {
            def.end();
        }
    }

    private static boolean decompressRgb24(byte[] compressed, int[] dst) {
        if (compressed == null || compressed.length == 0) {
            return false;
        }
        int expectedLen = dst.length * 3;
        byte[] raw = new byte[expectedLen];
        Inflater inf = new Inflater();
        try {
            inf.setInput(compressed);
            int total = 0;
            while (!inf.finished() && total < expectedLen) {
                int n = inf.inflate(raw, total, expectedLen - total);
                if (n <= 0) {
                    break;
                }
                total += n;
            }
            if (total != expectedLen) {
                return false;
            }
            for (int i = 0; i < dst.length; i++) {
                int base = i * 3;
                int r = raw[base] & 0xFF;
                int g = raw[base + 1] & 0xFF;
                int b = raw[base + 2] & 0xFF;
                dst[i] = (r << 16) | (g << 8) | b;
            }
            return true;
        } catch (DataFormatException e) {
            return false;
        } finally {
            inf.end();
        }
    }
}
