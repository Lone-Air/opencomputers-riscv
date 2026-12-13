package com.ocriscv.platform;

import net.minecraft.nbt.NBTTagCompound;

/**
 * QEMU standard VGA / Bochs VBE PCI display controller ({@code PCI\VEN_1234&DEV_1111&CC_0300}).
 *
 * <p>
 * Exposes the standard QEMU two-BAR layout expected by TianoCore EDK II's {@code QemuVideoDxe}
 * (providing a true linear UEFI GOP {@code FrameBufferBase}), Windows/LiberNT's
 * {@code BasicDisplay.sys} (which adopts the UEFI POST framebuffer and borrows
 * {@code BasicRender}'s {@code softgpud3d.dll} for DWM Aero composition), and Linux
 * {@code bochs-drm}/{@code simpledrm}:
 * <ul>
 * <li><b>BAR0</b> (16 MiB linear 32bpp {@code X8R8G8B8} VRAM): backed directly by a shared
 * {@link FramebufferDevice} with zero-VM-exit native VRAM acceleration whenever BAR0 is mapped
 * into the PCIe memory window and Memory Space decode is enabled.</li>
 * <li><b>BAR2</b> (4 KiB MMIO registers):
 * <ul>
 * <li>{@code +0x000..+0x07F}: 128-byte EDID 1.4 block advertising the attached Tier 4 screen's
 * preferred native resolution.</li>
 * <li>{@code +0x400..+0x41F}: VGA attribute controller ({@code +0x400} unblank bit {@code 0x20},
 * {@code +0x41A} input status 1).</li>
 * <li>{@code +0x500..+0x515}: 16-bit Bochs VBE DISPI registers ({@code ID=0xB0C5}, {@code XRES},
 * {@code YRES}, {@code BPP}, {@code ENABLE} including {@code GETCAPS=0x02}, {@code BANK},
 * {@code VIRT_WIDTH}, {@code VIRT_HEIGHT}, {@code X_OFFSET}, {@code Y_OFFSET},
 * {@code VIDEO_MEMORY_64K=256}).</li>
 * <li>{@code +0x600..+0x607}: QEMU extended registers ({@code +0x600} region size {@code 8},
 * {@code +0x604} endianness {@code 0x1E1E1E1E} little-endian).</li>
 * </ul>
 * </li>
 * </ul>
 */
public final class BochsDisplayPciDevice extends PciDevice {

    public static final int VENDOR_ID = 0x1234;
    public static final int DEVICE_ID = 0x1111;
    public static final int REVISION_ID = 0x02;
    /** Display Controller / VGA Compatible Controller ({@code CC_0300}). */
    public static final int CLASS_CODE = 0x03_00_00;
    public static final int SUBSYSTEM_VENDOR_ID = 0x1AF4;
    public static final int SUBSYSTEM_ID = 0x1100;

    /** Default bus-0 PCI slot ({@code 00:09.0}), cleanly above VirtIO-Blk slots {@code 1..8}. */
    public static final int DEFAULT_PCI_SLOT = 9;

    public static final int BAR_VRAM = 0;
    public static final int BAR_MMIO = 2;
    public static final int VRAM_BAR_SIZE = (int) FramebufferDevice.MAX_SIZE; // 16 MiB
    public static final int MMIO_BAR_SIZE = 4096; // 4 KiB

    public static final int EDID_SIZE = 128;
    public static final int MMIO_VGA_OFFSET = 0x400;
    public static final int MMIO_VGA_END = 0x420;
    public static final int MMIO_DISPI_OFFSET = 0x500;
    public static final int MMIO_DISPI_END = 0x520;
    public static final int MMIO_QEXT_OFFSET = 0x600;
    public static final int MMIO_QEXT_SIZE_REG = 0x600;
    public static final int MMIO_QEXT_ENDIAN_REG = 0x604;
    public static final int QEXT_REGION_SIZE = 8;
    public static final int QEXT_ENDIAN_LITTLE = 0x1E1E_1E1E;

    public static final int VBE_DISPI_INDEX_ID = 0;
    public static final int VBE_DISPI_INDEX_XRES = 1;
    public static final int VBE_DISPI_INDEX_YRES = 2;
    public static final int VBE_DISPI_INDEX_BPP = 3;
    public static final int VBE_DISPI_INDEX_ENABLE = 4;
    public static final int VBE_DISPI_INDEX_BANK = 5;
    public static final int VBE_DISPI_INDEX_VIRT_WIDTH = 6;
    public static final int VBE_DISPI_INDEX_VIRT_HEIGHT = 7;
    public static final int VBE_DISPI_INDEX_X_OFFSET = 8;
    public static final int VBE_DISPI_INDEX_Y_OFFSET = 9;
    public static final int VBE_DISPI_INDEX_VIDEO_MEMORY_64K = 10;

    public static final int VBE_DISPI_ID0 = 0xB0C0;
    public static final int VBE_DISPI_ID5 = 0xB0C5;
    public static final int VBE_DISPI_ENABLED = 0x0001;
    public static final int VBE_DISPI_GETCAPS = 0x0002;
    public static final int VBE_DISPI_LFB_ENABLED = 0x0040;
    public static final int VBE_DISPI_NOCLEARMEM = 0x0080;

    private static final int MAX_XRES = FramebufferDevice.MAX_WIDTH;
    private static final int MAX_YRES = FramebufferDevice.MAX_HEIGHT;
    private static final int MAX_BPP = 32;
    private static final int VIDEO_MEMORY_64K = VRAM_BAR_SIZE >>> 16;

    private static final String NBT_ID = "bochsId";
    private static final String NBT_XRES = "bochsXres";
    private static final String NBT_YRES = "bochsYres";
    private static final String NBT_BPP = "bochsBpp";
    private static final String NBT_ENABLE = "bochsEnable";
    private static final String NBT_BANK = "bochsBank";
    private static final String NBT_VIRT_W = "bochsVirtW";
    private static final String NBT_VIRT_H = "bochsVirtH";
    private static final String NBT_X_OFF = "bochsXOff";
    private static final String NBT_Y_OFF = "bochsYOff";
    private static final String NBT_UNBLANKED = "bochsUnblanked";
    private static final String NBT_ENDIAN = "bochsEndian";
    private static final String NBT_PREF_W = "bochsPrefW";
    private static final String NBT_PREF_H = "bochsPrefH";
    private static final String NBT_MODE_SETS = "bochsModeSets";
    private static final String NBT_OS_MODE_SET = "bochsOsModeSet";

    /** Optional notification invoked whenever the guest enables a Bochs VBE DISPI video mode. */
    public interface ModeListener {

        void onModeEnabled(int width, int height, int bpp);
    }

    private final FramebufferDevice framebuffer;
    private final byte[] edid = new byte[EDID_SIZE];
    private volatile ModeListener modeListener;

    private int preferredWidth;
    private int preferredHeight;
    private int vbeId = VBE_DISPI_ID5;
    private int vbeXres;
    private int vbeYres;
    private int vbeBpp = 32;
    private int vbeEnable;
    private int vbeBank;
    private int vbeVirtWidth;
    private int vbeVirtHeight;
    private int vbeXOffset;
    private int vbeYOffset;
    private boolean vgaUnblanked = true;
    private int qextEndian = QEXT_ENDIAN_LITTLE;
    private int modeSetCount;
    private boolean osModeSet;

    public BochsDisplayPciDevice(FramebufferDevice framebuffer) {
        this(
            framebuffer,
            framebuffer != null ? framebuffer.getWidth() : FramebufferDevice.DEFAULT_WIDTH,
            framebuffer != null ? framebuffer.getHeight() : FramebufferDevice.DEFAULT_HEIGHT);
    }

    public BochsDisplayPciDevice(FramebufferDevice framebuffer, int preferredWidth, int preferredHeight) {
        super(VENDOR_ID, DEVICE_ID, REVISION_ID, CLASS_CODE, SUBSYSTEM_VENDOR_ID, SUBSYSTEM_ID, 0);
        if (framebuffer == null) {
            throw new IllegalArgumentException("framebuffer must not be null");
        }
        this.framebuffer = framebuffer;
        this.framebuffer.setApertureBytes(VRAM_BAR_SIZE);
        defineMemoryBar32(BAR_VRAM, VRAM_BAR_SIZE);
        defineMemoryBar32(BAR_MMIO, MMIO_BAR_SIZE);
        freezeResetImage();
        setPreferredResolution(preferredWidth, preferredHeight);
        resetRegistersOnly();
    }

    public FramebufferDevice getFramebuffer() {
        return framebuffer;
    }

    public void setModeListener(ModeListener listener) {
        this.modeListener = listener;
    }

    public synchronized void setOsModeSet(boolean osModeSet) {
        this.osModeSet = osModeSet;
    }

    public synchronized boolean isOsModeSet() {
        return osModeSet;
    }

    public synchronized boolean isDisplayEnabled() {
        return (vbeEnable & VBE_DISPI_ENABLED) != 0 && vbeXres >= FramebufferDevice.MIN_WIDTH
            && vbeYres >= FramebufferDevice.MIN_HEIGHT;
    }

    public synchronized boolean isUnblanked() {
        return vgaUnblanked;
    }

    public synchronized int getActiveWidth() {
        return vbeXres;
    }

    public synchronized int getActiveHeight() {
        return vbeYres;
    }

    public synchronized int getActiveBpp() {
        return vbeBpp;
    }

    public synchronized int getModeSetCount() {
        return modeSetCount;
    }

    /** Updates the preferred resolution advertised in the 128-byte EDID block at {@code BAR2+0x000}. */
    public synchronized void setPreferredResolution(int width, int height) {
        int w = clamp(width, 640, MAX_XRES);
        int h = clamp(height, 480, MAX_YRES);
        if ((long) w * (long) h * 4L > VRAM_BAR_SIZE) {
            w = 1024;
            h = 768;
        }
        this.preferredWidth = w;
        this.preferredHeight = h;
        buildEdid14(this.edid, w, h);
    }

    public synchronized byte[] copyEdid() {
        return edid.clone();
    }

    private void resetRegistersOnly() {
        this.vbeId = VBE_DISPI_ID5;
        this.vbeXres = this.preferredWidth;
        this.vbeYres = this.preferredHeight;
        this.vbeBpp = 32;
        this.vbeEnable = 0;
        this.vbeBank = 0;
        this.vbeVirtWidth = this.preferredWidth;
        this.vbeVirtHeight = this.preferredHeight;
        this.vbeXOffset = 0;
        this.vbeYOffset = 0;
        this.vgaUnblanked = true;
        this.qextEndian = QEXT_ENDIAN_LITTLE;
        this.modeSetCount = 0;
        this.osModeSet = false;
    }

    @Override
    public void reset() {
        super.reset();
        synchronized (this) {
            resetRegistersOnly();
        }
        framebuffer.setNativeVramBase(FramebufferDevice.BASE_ADDR);
    }

    @Override
    protected void onConfigWrite(int offset, int width) {
        syncNativeVramMappingLocked();
    }

    /** Re-synchronizes the native C VRAM fast-path aperture with the current PCI BAR0 assignment. */
    public synchronized void syncNativeVramMapping() {
        syncNativeVramMappingLocked();
    }

    private void syncNativeVramMappingLocked() {
        long bar0 = getBarAddress(BAR_VRAM);
        boolean validBar0 = isMemoryDecodeEnabled() && bar0 >= PciEcamHostBridge.MMIO_BASE
            && (bar0 + VRAM_BAR_SIZE) <= (PciEcamHostBridge.MMIO_BASE + PciEcamHostBridge.MMIO_SIZE);
        // Set BAR0 as primary native VRAM aperture while automatically preserving
        // FramebufferDevice.BASE_ADDR (0x5000_0000) as a simultaneous secondary alias so
        // EDK II GOP, Bochs BAR0, and Linux simpledrm all execute zero-VM-exit in SoftMMU!
        framebuffer.setNativeVramBase(validBar0 ? bar0 : FramebufferDevice.BASE_ADDR);
    }

    // -------------------------------------------------------------------------
    // BAR0 (linear VRAM) & BAR2 (EDID / VGA / VBE DISPI / QEMU ext MMIO)
    // -------------------------------------------------------------------------

    @Override
    protected long readBar(int bar, long offset, int width) {
        if (bar == BAR_VRAM) {
            switch (width) {
                case 1:
                    return framebuffer.read8(offset) & 0xFFL;
                case 2:
                    return framebuffer.read16(offset) & 0xFFFFL;
                case 4:
                    return framebuffer.read32(offset) & 0xFFFF_FFFFL;
                case 8:
                    return framebuffer.read64(offset);
                default:
                    return 0L;
            }
        }
        if (bar == BAR_MMIO) {
            return readMmioBar(offset, width);
        }
        return allOnes(width);
    }

    @Override
    protected void writeBar(int bar, long offset, int width, long value) {
        if (bar == BAR_VRAM) {
            switch (width) {
                case 1:
                    framebuffer.write8(offset, (int) value);
                    break;
                case 2:
                    framebuffer.write16(offset, (int) value);
                    break;
                case 4:
                    framebuffer.write32(offset, (int) value);
                    break;
                case 8:
                    framebuffer.write64(offset, value);
                    break;
                default:
                    break;
            }
            return;
        }
        if (bar == BAR_MMIO) {
            writeMmioBar(offset, width, value);
        }
    }

    private synchronized long readMmioBar(long offset, int width) {
        if (offset < 0L || offset + width > MMIO_BAR_SIZE) {
            return 0L;
        }
        int off = (int) offset;
        // 1. EDID 1.4 block (+0x000..+0x07F)
        if (off < EDID_SIZE) {
            long v = 0L;
            for (int i = 0; i < width; i++) {
                int idx = off + i;
                int b = (idx < EDID_SIZE) ? (edid[idx] & 0xFF) : 0;
                v |= (long) b << (i * 8);
            }
            return v;
        }
        // 2. VGA MMIO (+0x400..+0x41F)
        if (off >= MMIO_VGA_OFFSET && off < MMIO_VGA_END) {
            return 0L;
        }
        // 3. Bochs VBE DISPI 16-bit registers (+0x500..+0x51F)
        if (off >= MMIO_DISPI_OFFSET && off < MMIO_DISPI_END) {
            if (width == 2 && (off & 1) == 0) {
                return readDispiReg((off - MMIO_DISPI_OFFSET) >>> 1) & 0xFFFFL;
            }
            long v = 0L;
            for (int i = 0; i < width; i++) {
                int rel = (off + i) - MMIO_DISPI_OFFSET;
                int regVal = readDispiReg(rel >>> 1);
                int b = (regVal >>> ((rel & 1) * 8)) & 0xFF;
                v |= (long) b << (i * 8);
            }
            return v;
        }
        // 4. QEMU extended registers (+0x600..+0x607)
        if (off >= MMIO_QEXT_OFFSET && off < MMIO_QEXT_OFFSET + QEXT_REGION_SIZE) {
            long v = 0L;
            for (int i = 0; i < width; i++) {
                int p = off + i;
                int regVal = (p < MMIO_QEXT_ENDIAN_REG) ? QEXT_REGION_SIZE : qextEndian;
                int b = (regVal >>> ((p & 3) * 8)) & 0xFF;
                v |= (long) b << (i * 8);
            }
            return v;
        }
        return 0L;
    }

    private void writeMmioBar(long offset, int width, long value) {
        ModeListener listenerToNotify = null;
        int notifyW = 0;
        int notifyH = 0;
        int notifyBpp = 0;
        synchronized (this) {
            if (offset < 0L || offset + width > MMIO_BAR_SIZE) {
                return;
            }
            int off = (int) offset;
            // VGA Attribute Controller (+0x400): PAS bit 5 controls display unblank
            if (off == MMIO_VGA_OFFSET) {
                vgaUnblanked = ((value & 0x20L) != 0L);
            } else if (off >= MMIO_DISPI_OFFSET && off < MMIO_DISPI_END) {
                // Bochs VBE DISPI registers (+0x500..+0x51F)
                int count = Math.max(1, width >>> 1);
                for (int i = 0; i < count; i++) {
                    int rel = (off + i * 2) - MMIO_DISPI_OFFSET;
                    int idx = rel >>> 1;
                    int val16 = (int) ((value >>> (i * 16)) & 0xFFFFL);
                    if (writeDispiRegLocked(idx, val16)) {
                        listenerToNotify = this.modeListener;
                        notifyW = this.vbeXres;
                        notifyH = this.vbeYres;
                        notifyBpp = this.vbeBpp;
                    }
                }
            } else if (off == MMIO_QEXT_ENDIAN_REG && width == 4) {
                // QEMU extended endian register (+0x604)
                qextEndian = (int) value;
            }
        }
        if (listenerToNotify != null) {
            listenerToNotify.onModeEnabled(notifyW, notifyH, notifyBpp);
        }
    }

    private int readDispiReg(int index) {
        boolean getCaps = (vbeEnable & VBE_DISPI_GETCAPS) != 0;
        switch (index) {
            case VBE_DISPI_INDEX_ID:
                return vbeId;
            case VBE_DISPI_INDEX_XRES:
                return getCaps ? MAX_XRES : vbeXres;
            case VBE_DISPI_INDEX_YRES:
                return getCaps ? MAX_YRES : vbeYres;
            case VBE_DISPI_INDEX_BPP:
                return getCaps ? MAX_BPP : vbeBpp;
            case VBE_DISPI_INDEX_ENABLE:
                return vbeEnable;
            case VBE_DISPI_INDEX_BANK:
                return vbeBank;
            case VBE_DISPI_INDEX_VIRT_WIDTH:
                return vbeVirtWidth;
            case VBE_DISPI_INDEX_VIRT_HEIGHT:
                return vbeVirtHeight;
            case VBE_DISPI_INDEX_X_OFFSET:
                return vbeXOffset;
            case VBE_DISPI_INDEX_Y_OFFSET:
                return vbeYOffset;
            case VBE_DISPI_INDEX_VIDEO_MEMORY_64K:
                return VIDEO_MEMORY_64K;
            default:
                return 0;
        }
    }

    /** Returns {@code true} iff a valid display mode was just enabled. */
    private boolean writeDispiRegLocked(int index, int val16) {
        switch (index) {
            case VBE_DISPI_INDEX_ID:
                if (val16 >= VBE_DISPI_ID0 && val16 <= VBE_DISPI_ID5) {
                    vbeId = val16;
                }
                return false;
            case VBE_DISPI_INDEX_XRES:
                if (val16 >= FramebufferDevice.MIN_WIDTH && val16 <= MAX_XRES) {
                    vbeXres = val16;
                }
                return false;
            case VBE_DISPI_INDEX_YRES:
                if (val16 >= FramebufferDevice.MIN_HEIGHT && val16 <= MAX_YRES) {
                    vbeYres = val16;
                }
                return false;
            case VBE_DISPI_INDEX_BPP:
                if (val16 == 8 || val16 == 15 || val16 == 16 || val16 == 24 || val16 == 32) {
                    vbeBpp = val16;
                }
                return false;
            case VBE_DISPI_INDEX_ENABLE: {
                int prev = vbeEnable;
                vbeEnable = val16;
                boolean enabling = (val16 & VBE_DISPI_ENABLED) != 0 && (val16 & VBE_DISPI_GETCAPS) == 0;
                boolean wasCapsProbe = (prev & VBE_DISPI_GETCAPS) != 0 && (prev & VBE_DISPI_ENABLED) != 0;
                if (enabling && !wasCapsProbe) {
                    long bytesNeeded = (long) vbeXres * (long) vbeYres * (long) Math.max(1, vbeBpp / 8);
                    long hostBytesNeeded = (long) vbeXres * (long) vbeYres * (long) FramebufferDevice.BYTES_PER_PIXEL;
                    if (vbeXres >= FramebufferDevice.MIN_WIDTH && vbeXres <= MAX_XRES
                        && vbeYres >= FramebufferDevice.MIN_HEIGHT
                        && vbeYres <= MAX_YRES
                        && bytesNeeded <= VRAM_BAR_SIZE
                        && hostBytesNeeded <= VRAM_BAR_SIZE) {
                        vbeBank = 0;
                        vbeXOffset = 0;
                        vbeYOffset = 0;
                        vbeVirtWidth = vbeXres;
                        vbeVirtHeight = vbeYres;
                        boolean clearMem = (val16 & VBE_DISPI_NOCLEARMEM) == 0;
                        syncNativeVramMappingLocked();
                        framebuffer.configure(vbeXres, vbeYres, clearMem);
                        modeSetCount++;
                        return true;
                    }
                }
                return false;
            }
            case VBE_DISPI_INDEX_BANK:
                vbeBank = clamp(val16, 0, VIDEO_MEMORY_64K - 1);
                return false;
            case VBE_DISPI_INDEX_VIRT_WIDTH: {
                int bppBytes = Math.max(1, vbeBpp / 8);
                int maxVirtW = Math.max(vbeXres, VRAM_BAR_SIZE / (Math.max(1, vbeYres) * bppBytes));
                vbeVirtWidth = clamp(val16, vbeXres, maxVirtW);
                vbeXOffset = clamp(vbeXOffset, 0, Math.max(0, vbeVirtWidth - vbeXres));
                return false;
            }
            case VBE_DISPI_INDEX_VIRT_HEIGHT: {
                int bppBytes = Math.max(1, vbeBpp / 8);
                int maxVirtH = Math.max(vbeYres, VRAM_BAR_SIZE / (Math.max(1, vbeVirtWidth) * bppBytes));
                vbeVirtHeight = clamp(val16, vbeYres, maxVirtH);
                vbeYOffset = clamp(vbeYOffset, 0, Math.max(0, vbeVirtHeight - vbeYres));
                return false;
            }
            case VBE_DISPI_INDEX_X_OFFSET:
                vbeXOffset = clamp(val16, 0, Math.max(0, vbeVirtWidth - vbeXres));
                return false;
            case VBE_DISPI_INDEX_Y_OFFSET:
                vbeYOffset = clamp(val16, 0, Math.max(0, vbeVirtHeight - vbeYres));
                return false;
            default:
                return false;
        }
    }

    // -------------------------------------------------------------------------
    // Snapshot persistence
    // -------------------------------------------------------------------------

    @Override
    public void save(NBTTagCompound nbt) {
        savePciConfig(nbt);
        saveState(nbt);
    }

    @Override
    public void load(NBTTagCompound nbt) {
        loadPciConfig(nbt);
        loadState(nbt);
    }

    public synchronized void saveState(NBTTagCompound nbt) {
        nbt.setInteger(NBT_ID, vbeId);
        nbt.setInteger(NBT_XRES, vbeXres);
        nbt.setInteger(NBT_YRES, vbeYres);
        nbt.setInteger(NBT_BPP, vbeBpp);
        nbt.setInteger(NBT_ENABLE, vbeEnable);
        nbt.setInteger(NBT_BANK, vbeBank);
        nbt.setInteger(NBT_VIRT_W, vbeVirtWidth);
        nbt.setInteger(NBT_VIRT_H, vbeVirtHeight);
        nbt.setInteger(NBT_X_OFF, vbeXOffset);
        nbt.setInteger(NBT_Y_OFF, vbeYOffset);
        nbt.setBoolean(NBT_UNBLANKED, vgaUnblanked);
        nbt.setInteger(NBT_ENDIAN, qextEndian);
        nbt.setInteger(NBT_PREF_W, preferredWidth);
        nbt.setInteger(NBT_PREF_H, preferredHeight);
        nbt.setInteger(NBT_MODE_SETS, modeSetCount);
        nbt.setBoolean(NBT_OS_MODE_SET, osModeSet);
    }

    public synchronized void loadState(NBTTagCompound nbt) {
        int pw = nbt.hasKey(NBT_PREF_W) ? nbt.getInteger(NBT_PREF_W) : framebuffer.getWidth();
        int ph = nbt.hasKey(NBT_PREF_H) ? nbt.getInteger(NBT_PREF_H) : framebuffer.getHeight();
        setPreferredResolution(pw, ph);
        int loadedId = nbt.hasKey(NBT_ID) ? nbt.getInteger(NBT_ID) : VBE_DISPI_ID5;
        vbeId = clamp(loadedId, VBE_DISPI_ID0, VBE_DISPI_ID5);
        int loadedX = nbt.hasKey(NBT_XRES) ? nbt.getInteger(NBT_XRES) : preferredWidth;
        int loadedY = nbt.hasKey(NBT_YRES) ? nbt.getInteger(NBT_YRES) : preferredHeight;
        vbeXres = clamp(loadedX, FramebufferDevice.MIN_WIDTH, MAX_XRES);
        vbeYres = clamp(loadedY, FramebufferDevice.MIN_HEIGHT, MAX_YRES);
        int loadedBpp = nbt.hasKey(NBT_BPP) ? nbt.getInteger(NBT_BPP) : 32;
        vbeBpp = (loadedBpp == 8 || loadedBpp == 15 || loadedBpp == 16 || loadedBpp == 24 || loadedBpp == 32)
            ? loadedBpp
            : 32;
        vbeEnable = nbt.getInteger(NBT_ENABLE) & 0xFFFF;
        vbeBank = clamp(nbt.getInteger(NBT_BANK), 0, VIDEO_MEMORY_64K - 1);
        int bppBytes = Math.max(1, vbeBpp / 8);
        int maxVirtW = Math.max(vbeXres, VRAM_BAR_SIZE / (Math.max(1, vbeYres) * bppBytes));
        int loadedVirtW = nbt.hasKey(NBT_VIRT_W) ? nbt.getInteger(NBT_VIRT_W) : vbeXres;
        vbeVirtWidth = clamp(loadedVirtW, vbeXres, maxVirtW);
        int maxVirtH = Math.max(vbeYres, VRAM_BAR_SIZE / (Math.max(1, vbeVirtWidth) * bppBytes));
        int loadedVirtH = nbt.hasKey(NBT_VIRT_H) ? nbt.getInteger(NBT_VIRT_H) : vbeYres;
        vbeVirtHeight = clamp(loadedVirtH, vbeYres, maxVirtH);
        vbeXOffset = clamp(nbt.getInteger(NBT_X_OFF), 0, Math.max(0, vbeVirtWidth - vbeXres));
        vbeYOffset = clamp(nbt.getInteger(NBT_Y_OFF), 0, Math.max(0, vbeVirtHeight - vbeYres));
        vgaUnblanked = !nbt.hasKey(NBT_UNBLANKED) || nbt.getBoolean(NBT_UNBLANKED);
        qextEndian = nbt.hasKey(NBT_ENDIAN) ? nbt.getInteger(NBT_ENDIAN) : QEXT_ENDIAN_LITTLE;
        modeSetCount = Math.max(0, nbt.getInteger(NBT_MODE_SETS));
        osModeSet = nbt.getBoolean(NBT_OS_MODE_SET);
        syncNativeVramMappingLocked();
    }

    // -------------------------------------------------------------------------
    // Spec-compliant 128-byte EDID 1.4 generator (DTD #1 = preferred native mode)
    // -------------------------------------------------------------------------

    static void buildEdid14(byte[] out, int width, int height) {
        for (int i = 0; i < EDID_SIZE; i++) {
            out[i] = 0;
        }
        // Header (0..7)
        out[0] = 0x00;
        out[1] = (byte) 0xFF;
        out[2] = (byte) 0xFF;
        out[3] = (byte) 0xFF;
        out[4] = (byte) 0xFF;
        out[5] = (byte) 0xFF;
        out[6] = (byte) 0xFF;
        out[7] = 0x00;

        // Manufacturer ID "OCR" (O=15, C=3, R=18 -> 01111 00011 10010 = 0x3C72)
        out[8] = 0x3C;
        out[9] = 0x72;
        // Product code 0x0001, Serial 0x00000001
        out[10] = 0x01;
        out[11] = 0x00;
        out[12] = 0x01;
        out[16] = 1; // Week 1
        out[17] = 34; // Year 2024
        out[18] = 1; // EDID 1.4
        out[19] = 4;

        // Basic display parameters
        out[20] = (byte) 0xA5; // Digital, 8-bit color
        out[21] = 40; // 40 cm horizontal
        out[22] = 30; // 30 cm vertical
        out[23] = 120; // Gamma 2.20
        out[24] = 0x06; // RGB 4:4:4, preferred timing mode in DTD #1

        // Standard sRGB chromaticity (25..34)
        out[25] = (byte) 0xEE;
        out[26] = (byte) 0x91;
        out[27] = (byte) 0xA3;
        out[28] = 0x54;
        out[29] = 0x4C;
        out[30] = (byte) 0x99;
        out[31] = 0x26;
        out[32] = 0x0F;
        out[33] = 0x50;
        out[34] = 0x54;

        // Established timings: 640x480@60, 800x600@60, 1024x768@60
        out[35] = 0x21;
        out[36] = 0x08;
        out[37] = 0x00;
        // Standard timings (unused = 0x01, 0x01)
        for (int i = 38; i < 54; i++) {
            out[i] = 0x01;
        }

        // Detailed Timing Descriptor #1 at offset 0x36 (54..71)
        int hBlank = 160;
        int vBlank = 32;
        int pclk10kHz = Math.max(1, (int) (((long) (width + hBlank) * (long) (height + vBlank) * 60L) / 10_000L));
        out[54] = (byte) (pclk10kHz & 0xFF);
        out[55] = (byte) ((pclk10kHz >>> 8) & 0xFF);
        out[56] = (byte) (width & 0xFF);
        out[57] = (byte) (hBlank & 0xFF);
        out[58] = (byte) (((width >>> 4) & 0xF0) | ((hBlank >>> 8) & 0x0F));
        out[59] = (byte) (height & 0xFF);
        out[60] = (byte) (vBlank & 0xFF);
        out[61] = (byte) (((height >>> 4) & 0xF0) | ((vBlank >>> 8) & 0x0F));
        out[62] = 16; // H sync offset
        out[63] = 32; // H sync pulse width
        out[64] = (3 << 4) | 6; // V sync offset / pulse width
        out[65] = 0x00;
        out[66] = (byte) (400 & 0xFF); // H image size mm
        out[67] = (byte) (300 & 0xFF); // V image size mm
        out[68] = (byte) (((400 >>> 4) & 0xF0) | ((300 >>> 8) & 0x0F));
        out[69] = 0; // H border
        out[70] = 0; // V border
        out[71] = 0x1E; // Non-interlaced, digital separate sync (+H, +V)

        // Descriptor #2 (72..89): Monitor Name "OC-RISCV T4\n"
        out[75] = (byte) 0xFC;
        byte[] name = new byte[] { 'O', 'C', '-', 'R', 'I', 'S', 'C', 'V', ' ', 'T', '4', '\n', ' ' };
        System.arraycopy(name, 0, out, 77, name.length);

        // Descriptors #3 and #4: Dummy descriptors (0x10)
        out[93] = 0x10;
        out[111] = 0x10;

        // Extension flag (126) = 0; Checksum (127)
        out[126] = 0;
        int sum = 0;
        for (int i = 0; i < 127; i++) {
            sum += out[i] & 0xFF;
        }
        out[127] = (byte) ((-sum) & 0xFF);
    }

    private static int clamp(int val, int min, int max) {
        if (val < min) {
            return min;
        }
        if (val > max) {
            return max;
        }
        return val;
    }
}
