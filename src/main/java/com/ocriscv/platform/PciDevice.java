package com.ocriscv.platform;

import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;

/**
 * Conventional PCI type-0 function (4 KiB PCIe extended config space) attached to a
 * {@link PciEcamHostBridge}.
 *
 * <p>
 * Config space is modelled QEMU-style with a backing byte image plus a per-byte write mask, so
 * the standard BAR sizing protocol (write {@code 0xFFFF_FFFF}, read back the size mask) and BAR
 * relocation fall out naturally. Only 32-bit non-prefetchable memory BARs are supported (all
 * that the emulated devices need). Subclasses implement BAR MMIO via {@link #readBar} /
 * {@link #writeBar} and raise INTx via {@link #setIntxAsserted}.
 */
public abstract class PciDevice {

    public static final int CONFIG_SPACE_SIZE = 4096;
    public static final int NUM_BARS = 6;

    public static final int REG_VENDOR_ID = 0x00;
    public static final int REG_DEVICE_ID = 0x02;
    public static final int REG_COMMAND = 0x04;
    public static final int REG_STATUS = 0x06;
    public static final int REG_REVISION = 0x08;
    public static final int REG_PROG_IF = 0x09;
    public static final int REG_SUBCLASS = 0x0A;
    public static final int REG_CLASS = 0x0B;
    public static final int REG_CACHE_LINE_SIZE = 0x0C;
    public static final int REG_LATENCY_TIMER = 0x0D;
    public static final int REG_HEADER_TYPE = 0x0E;
    public static final int REG_BAR0 = 0x10;
    public static final int REG_SUBSYSTEM_VENDOR_ID = 0x2C;
    public static final int REG_SUBSYSTEM_ID = 0x2E;
    public static final int REG_CAPABILITIES_PTR = 0x34;
    public static final int REG_INTERRUPT_LINE = 0x3C;
    public static final int REG_INTERRUPT_PIN = 0x3D;

    public static final int CMD_IO_SPACE = 1 << 0;
    public static final int CMD_MEM_SPACE = 1 << 1;
    public static final int CMD_BUS_MASTER = 1 << 2;
    public static final int CMD_PARITY_ERROR_RESPONSE = 1 << 6;
    public static final int CMD_SERR_ENABLE = 1 << 8;
    public static final int CMD_INTX_DISABLE = 1 << 10;
    /** Writable Command register bits. */
    public static final int CMD_WRITABLE_MASK = CMD_IO_SPACE | CMD_MEM_SPACE
        | CMD_BUS_MASTER
        | CMD_PARITY_ERROR_RESPONSE
        | CMD_SERR_ENABLE
        | CMD_INTX_DISABLE;

    public static final int STATUS_INTERRUPT = 1 << 3;
    public static final int STATUS_CAP_LIST = 1 << 4;

    /** Unassigned BAR / window address marker. */
    public static final long BAR_UNASSIGNED = -1L;

    private static final String NBT_CONFIG = "pciConfig";
    private static final String NBT_INTX = "pciIntx";

    private final byte[] config = new byte[CONFIG_SPACE_SIZE];
    private final byte[] wmask = new byte[CONFIG_SPACE_SIZE];
    private final byte[] resetImage = new byte[CONFIG_SPACE_SIZE];
    private final int[] barSizes = new int[NUM_BARS];
    private final boolean[] barIsIo = new boolean[NUM_BARS];

    private PciEcamHostBridge host;
    private int slot = -1;
    private boolean intxAsserted;
    private boolean frozen;

    protected PciDevice(int vendorId, int deviceId, int revision, int classCode, int subsystemVendorId,
        int subsystemId, int interruptPin) {
        putLe16(config, REG_VENDOR_ID, vendorId);
        putLe16(config, REG_DEVICE_ID, deviceId);
        config[REG_REVISION] = (byte) revision;
        config[REG_PROG_IF] = (byte) classCode;
        config[REG_SUBCLASS] = (byte) (classCode >>> 8);
        config[REG_CLASS] = (byte) (classCode >>> 16);
        config[REG_HEADER_TYPE] = 0x00;
        putLe16(config, REG_SUBSYSTEM_VENDOR_ID, subsystemVendorId);
        putLe16(config, REG_SUBSYSTEM_ID, subsystemId);
        config[REG_INTERRUPT_PIN] = (byte) interruptPin;
        putLe16(wmask, REG_COMMAND, CMD_WRITABLE_MASK);
        wmask[REG_CACHE_LINE_SIZE] = (byte) 0xFF;
        wmask[REG_LATENCY_TIMER] = (byte) 0xFF;
        wmask[REG_INTERRUPT_LINE] = (byte) 0xFF;
    }

    /**
     * Declares BAR {@code index} as a 32-bit non-prefetchable memory BAR of {@code size} bytes
     * (power of two, at least 16). Must be called from the subclass constructor.
     */
    protected final void defineMemoryBar32(int index, int size) {
        checkNotFrozen();
        if (index < 0 || index >= NUM_BARS) {
            throw new IllegalArgumentException("BAR index out of range: " + index);
        }
        if (size < 16 || Integer.bitCount(size) != 1) {
            throw new IllegalArgumentException("BAR size must be a power of two >= 16: " + size);
        }
        barSizes[index] = size;
        barIsIo[index] = false;
        int off = REG_BAR0 + index * 4;
        putLe32(wmask, off, ~(size - 1) & ~0xF);
        putLe32(config, off, 0);
    }

    /**
     * Declares BAR {@code bar} as a 32-bit PCI I/O space BAR of {@code size} bytes (power of two,
     * {@code 4..65536}). Sets bit 0 ({@code I/O Space Indicator}) read-only in the BAR register;
     * accesses are decoded through {@link PciEcamHostBridge.IoWindow} when {@link #CMD_IO_SPACE}
     * is set in PCI Command. Must be called from the subclass constructor.
     */
    protected final void registerIoBar(int bar, int size) {
        checkNotFrozen();
        if (bar < 0 || bar >= NUM_BARS) {
            throw new IllegalArgumentException("BAR index out of range: " + bar);
        }
        if (size < 4 || size > 65536 || Integer.bitCount(size) != 1) {
            throw new IllegalArgumentException("I/O BAR size must be a power of two in 4..65536: " + size);
        }
        barSizes[bar] = size;
        barIsIo[bar] = true;
        int off = REG_BAR0 + bar * 4;
        putLe32(wmask, off, ~(size - 1) & ~0x3);
        putLe32(config, off, 0x1);
    }

    /** Writes a read-only byte into the config space template (constructor-time only). */
    protected final void setConfigByte(int offset, int value) {
        checkNotFrozen();
        config[offset] = (byte) value;
    }

    protected final void setConfigWord(int offset, int value) {
        checkNotFrozen();
        putLe16(config, offset, value);
    }

    protected final void setConfigDword(int offset, int value) {
        checkNotFrozen();
        putLe32(config, offset, value);
    }

    /** Sets the capabilities pointer and the Status {@code CAP_LIST} bit. */
    protected final void setCapabilitiesPointer(int offset) {
        checkNotFrozen();
        config[REG_CAPABILITIES_PTR] = (byte) offset;
        putLe16(config, REG_STATUS, getLe16(config, REG_STATUS) | STATUS_CAP_LIST);
    }

    /** Snapshots the constructed config space as the power-on/reset image. */
    protected final void freezeResetImage() {
        System.arraycopy(config, 0, resetImage, 0, CONFIG_SPACE_SIZE);
        frozen = true;
    }

    private void checkNotFrozen() {
        if (frozen) {
            throw new IllegalStateException("PCI config template already frozen");
        }
    }

    final void attach(PciEcamHostBridge bridge, int slotNumber) {
        if (!frozen) {
            freezeResetImage();
        }
        this.host = bridge;
        this.slot = slotNumber;
    }

    final void detach() {
        this.host = null;
        this.slot = -1;
    }

    public final PciEcamHostBridge getHost() {
        return host;
    }

    public final int getSlot() {
        return slot;
    }

    public final int getVendorId() {
        return getLe16(config, REG_VENDOR_ID);
    }

    public final int getDeviceId() {
        return getLe16(config, REG_DEVICE_ID);
    }

    public final synchronized int getCommand() {
        return getLe16(config, REG_COMMAND);
    }

    public final int getInterruptPin() {
        return config[REG_INTERRUPT_PIN] & 0xFF;
    }

    public final synchronized int getInterruptLine() {
        return config[REG_INTERRUPT_LINE] & 0xFF;
    }

    public final int getBarSize(int index) {
        return (index >= 0 && index < NUM_BARS) ? barSizes[index] : 0;
    }

    public final boolean isIoBar(int index) {
        return index >= 0 && index < NUM_BARS && barIsIo[index];
    }

    /** Returns the currently programmed BAR base address (may be 0 or the sizing mask). */
    public final synchronized long getBarAddress(int index) {
        if (index < 0 || index >= NUM_BARS || barSizes[index] == 0) {
            return BAR_UNASSIGNED;
        }
        if (barIsIo[index]) {
            return getLe32(config, REG_BAR0 + index * 4) & 0xFFFF_FFFCL;
        }
        return getLe32(config, REG_BAR0 + index * 4) & 0xFFFF_FFF0L;
    }

    public final synchronized boolean isMemoryDecodeEnabled() {
        return (getLe16(config, REG_COMMAND) & CMD_MEM_SPACE) != 0;
    }

    public final synchronized boolean isIoDecodeEnabled() {
        return (getLe16(config, REG_COMMAND) & CMD_IO_SPACE) != 0;
    }

    public final synchronized boolean isIntxAsserted() {
        return intxAsserted;
    }

    /** Effective INTx output after Command {@code INTX_DISABLE} masking. */
    public final synchronized boolean isIntxOutputActive() {
        return intxAsserted && (getLe16(config, REG_COMMAND) & CMD_INTX_DISABLE) == 0;
    }

    /**
     * Sets this function's raw INTx assertion state (level) and re-evaluates the shared PLIC
     * line through the host bridge.
     */
    protected final void setIntxAsserted(boolean asserted) {
        PciEcamHostBridge h;
        synchronized (this) {
            intxAsserted = asserted;
            h = host;
        }
        if (h != null) {
            h.updateIntx();
        }
    }

    // -------------------------------------------------------------------------
    // Config space access
    // -------------------------------------------------------------------------

    /** Reads {@code width} (1/2/4/8) little-endian bytes of config space at {@code offset}. */
    public final synchronized long readConfig(int offset, int width) {
        long v = 0L;
        for (int i = 0; i < width; i++) {
            int off = offset + i;
            int b = (off >= 0 && off < CONFIG_SPACE_SIZE) ? readConfigByte(off) : 0xFF;
            v |= (long) (b & 0xFF) << (i * 8);
        }
        return v;
    }

    private int readConfigByte(int off) {
        int b = config[off] & 0xFF;
        if (off == REG_STATUS && intxAsserted) {
            b |= STATUS_INTERRUPT;
        }
        return b;
    }

    /** Writes {@code width} (1/2/4/8) little-endian bytes of config space at {@code offset}. */
    public final void writeConfig(int offset, int width, long value) {
        boolean intxChanged;
        PciEcamHostBridge h;
        synchronized (this) {
            int oldCommand = getLe16(config, REG_COMMAND);
            for (int i = 0; i < width; i++) {
                int off = offset + i;
                if (off < 0 || off >= CONFIG_SPACE_SIZE) {
                    continue;
                }
                int m = wmask[off] & 0xFF;
                if (m == 0) {
                    continue;
                }
                int nv = (int) (value >>> (i * 8)) & 0xFF;
                config[off] = (byte) (((config[off] & 0xFF) & ~m) | (nv & m));
            }
            int newCommand = getLe16(config, REG_COMMAND);
            intxChanged = ((oldCommand ^ newCommand) & CMD_INTX_DISABLE) != 0;
            h = host;
            onConfigWrite(offset, width);
        }
        if (intxChanged && h != null) {
            h.updateIntx();
        }
    }

    /** Hook invoked (under the device lock) after a config space write. */
    protected void onConfigWrite(int offset, int width) {}

    // -------------------------------------------------------------------------
    // BAR MMIO
    // -------------------------------------------------------------------------

    /**
     * Returns the Memory BAR index decoding absolute bus address {@code addr} for an access of
     * {@code width} bytes, or {@code -1}.
     */
    final synchronized int findDecodingBar(long addr, int width) {
        if ((getLe16(config, REG_COMMAND) & CMD_MEM_SPACE) == 0) {
            return -1;
        }
        for (int i = 0; i < NUM_BARS; i++) {
            int size = barSizes[i];
            if (size == 0 || barIsIo[i]) {
                continue;
            }
            long base = getLe32(config, REG_BAR0 + i * 4) & 0xFFFF_FFF0L;
            if (base == 0L) {
                continue;
            }
            long off = addr - base;
            if (off >= 0L && off + width <= size) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Returns the I/O BAR index decoding I/O port {@code port} ({@code 0x0000..0xFFFF}) for an
     * access of {@code width} bytes when {@link #CMD_IO_SPACE} is enabled, or {@code -1}.
     */
    final synchronized int findDecodingIoBar(long port, int width) {
        if ((getLe16(config, REG_COMMAND) & CMD_IO_SPACE) == 0) {
            return -1;
        }
        for (int i = 0; i < NUM_BARS; i++) {
            int size = barSizes[i];
            if (size == 0 || !barIsIo[i]) {
                continue;
            }
            long base = getLe32(config, REG_BAR0 + i * 4) & 0xFFFF_FFFCL;
            if (base == 0L) {
                continue;
            }
            long off = port - base;
            if (off >= 0L && off + width <= size) {
                return i;
            }
        }
        return -1;
    }

    /** Reads {@code width} (1/2/4/8) bytes at {@code offset} within BAR {@code bar}. */
    protected abstract long readBar(int bar, long offset, int width);

    /** Writes {@code width} (1/2/4/8) bytes at {@code offset} within BAR {@code bar}. */
    protected abstract void writeBar(int bar, long offset, int width, long value);

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    /** Restores the power-on config space image (BARs unassigned, decode disabled). */
    public void reset() {
        PciEcamHostBridge h;
        synchronized (this) {
            if (frozen) {
                System.arraycopy(resetImage, 0, config, 0, CONFIG_SPACE_SIZE);
            } else {
                putLe16(config, REG_COMMAND, 0);
                Arrays.fill(config, REG_BAR0, REG_BAR0 + NUM_BARS * 4, (byte) 0);
                for (int i = 0; i < NUM_BARS; i++) {
                    if (barIsIo[i]) {
                        putLe32(config, REG_BAR0 + i * 4, 0x1);
                    }
                }
                config[REG_INTERRUPT_LINE] = 0;
            }
            h = host;
        }
        if (h != null) {
            h.updateIntx();
        }
    }

    /**
     * Saves this function's full snapshot state. The default saves only PCI config
     * ({@link #savePciConfig}); subclasses with device state extend it.
     */
    public void save(NBTTagCompound nbt) {
        savePciConfig(nbt);
    }

    public void load(NBTTagCompound nbt) {
        loadPciConfig(nbt);
    }

    /** Saves writable PCI config state (Command, BARs, Interrupt Line, ...). */
    public final synchronized void savePciConfig(NBTTagCompound nbt) {
        byte[] writable = new byte[0x40];
        for (int i = 0; i < writable.length; i++) {
            writable[i] = (byte) (config[i] & wmask[i]);
        }
        nbt.setByteArray(NBT_CONFIG, writable);
        nbt.setBoolean(NBT_INTX, intxAsserted);
    }

    public final void loadPciConfig(NBTTagCompound nbt) {
        PciEcamHostBridge h;
        synchronized (this) {
            byte[] saved = nbt.hasKey(NBT_CONFIG) ? nbt.getByteArray(NBT_CONFIG) : null;
            if (saved != null) {
                for (int i = 0; i < Math.min(saved.length, CONFIG_SPACE_SIZE); i++) {
                    int m = wmask[i] & 0xFF;
                    config[i] = (byte) (((config[i] & 0xFF) & ~m) | (saved[i] & m));
                }
            }
            intxAsserted = nbt.getBoolean(NBT_INTX);
            h = host;
        }
        if (h != null) {
            h.updateIntx();
        }
    }

    // -------------------------------------------------------------------------
    // Little-endian helpers
    // -------------------------------------------------------------------------

    static int getLe16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    static int getLe32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    static void putLe16(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
    }

    static void putLe32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }

    /** All-ones value for an access of {@code width} bytes. */
    public static long allOnes(int width) {
        return width >= 8 ? -1L : (1L << (width * 8)) - 1L;
    }
}
