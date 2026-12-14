package com.ocriscv.platform;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.nbt.NBTTagCompound;

/**
 * QEMU-{@code virt}-compatible generic PCIe host bridge ({@code pci-host-ecam-generic}).
 *
 * <ul>
 * <li>ECAM config space at {@code 0x3000_0000} (256 MiB, buses {@code 0..255}); only bus 0
 * function 0 slots are populated. Absent functions read all ones and ignore writes.</li>
 * <li>32-bit non-prefetchable memory window at {@code 0x4000_0000} (256 MiB) decoding the
 * memory BARs of attached functions ({@link #getMmioWindow()}).</li>
 * <li>64 KiB I/O port window at {@code 0x0300_0000} ({@link #getIoWindow()}), reads all ones
 * (no emulated function uses I/O BARs).</li>
 * <li>Device {@code 00:00.0}: Red Hat QEMU PCIe host bridge ({@code 1b36:0008}).</li>
 * <li>INTx: slot {@code d} pin {@code p} swizzles to PLIC IRQ {@code 32 + ((d + p - 1) & 3)}
 * exactly like QEMU {@code virt}; each PLIC line is the logical OR of all functions sharing it.</li>
 * </ul>
 */
public final class PciEcamHostBridge implements MmioDevice {

    public static final long ECAM_BASE = 0x3000_0000L;
    public static final long ECAM_SIZE = 0x1000_0000L;
    public static final long MMIO_BASE = 0x4000_0000L;
    public static final long MMIO_SIZE = 0x1000_0000L;
    public static final long PIO_BASE = 0x0300_0000L;
    public static final long PIO_SIZE = 0x0001_0000L;
    public static final int BUS_COUNT = 256;
    public static final int MAX_SLOTS = 32;
    /** First PLIC source used for PCI INTA..INTD (QEMU {@code virt} {@code VIRT_PCIE_IRQ}). */
    public static final int INTX_IRQ_BASE = 32;
    public static final int INTX_LINES = 4;

    public static final int HOST_BRIDGE_VENDOR_ID = 0x1B36;
    public static final int HOST_BRIDGE_DEVICE_ID = 0x0008;
    public static final int HOST_BRIDGE_CLASS = 0x06_00_00;

    private static final String NBT_SLOT_PREFIX = "pciSlot";

    /**
     * Fixed legacy I/O port range handler (e.g., ISA Sound Blaster 16 at {@code 0x220..0x22F})
     * attached to the 64 KiB PCI I/O port window ({@code 0x0300_0000..0x0300_FFFF}).
     */
    public interface LegacyIoDevice {

        int getIoBasePort();

        int getIoSize();

        long readIoPort(int offset, int width);

        void writeIoPort(int offset, int width, long value);
    }

    /** PCIe host bridge function {@code 00:00.0}. */
    public static final class HostBridgeFunction extends PciDevice {

        HostBridgeFunction() {
            super(HOST_BRIDGE_VENDOR_ID, HOST_BRIDGE_DEVICE_ID, 0x00, HOST_BRIDGE_CLASS, 0x1AF4, 0x1100, 0);
            freezeResetImage();
        }

        @Override
        protected long readBar(int bar, long offset, int width) {
            return allOnes(width);
        }

        @Override
        protected void writeBar(int bar, long offset, int width, long value) {}
    }

    private final PlicDevice plic;
    private final PciDevice[] slots = new PciDevice[MAX_SLOTS];
    private final List<LegacyIoDevice> legacyIoDevices = new ArrayList<LegacyIoDevice>();
    private final MmioWindow mmioWindow = new MmioWindow();
    private final IoWindow ioWindow = new IoWindow();
    private long undecodedMmioAccesses;
    private volatile long ecamAccesses;

    public PciEcamHostBridge(PlicDevice plic) {
        this.plic = plic;
        attachDevice(0, new HostBridgeFunction());
    }

    @Override
    public long getBaseAddress() {
        return ECAM_BASE;
    }

    @Override
    public long getSize() {
        return ECAM_SIZE;
    }

    public MmioDevice getMmioWindow() {
        return mmioWindow;
    }

    public IoWindow getIoWindow() {
        return ioWindow;
    }

    /** Attaches a fixed legacy ISA I/O port device into the 64 KiB I/O window. */
    public synchronized void attachLegacyIoDevice(LegacyIoDevice dev) {
        if (dev == null) {
            throw new IllegalArgumentException("dev must not be null");
        }
        if (!legacyIoDevices.contains(dev)) {
            legacyIoDevices.add(dev);
        }
    }

    /** Detaches a previously attached fixed legacy ISA I/O port device. */
    public synchronized void detachLegacyIoDevice(LegacyIoDevice dev) {
        if (dev != null) {
            legacyIoDevices.remove(dev);
        }
    }

    /** Detaches all fixed legacy ISA I/O port devices. */
    public synchronized void clearLegacyIoDevices() {
        legacyIoDevices.clear();
    }

    /** Count of accesses to the memory window that no enabled BAR decoded (diagnostics). */
    public synchronized long getUndecodedMmioAccesses() {
        return undecodedMmioAccesses;
    }

    /** Count of ECAM config space accesses (diagnostics). */
    public long getEcamAccesses() {
        return ecamAccesses;
    }

    /** Attaches {@code dev} as function 0 of bus-0 slot {@code slot} ({@code 1..31}; 0 = host bridge). */
    public synchronized void attachDevice(int slot, PciDevice dev) {
        if (slot < 0 || slot >= MAX_SLOTS) {
            throw new IllegalArgumentException("PCI slot out of range: " + slot);
        }
        if (dev == null) {
            throw new IllegalArgumentException("dev must not be null");
        }
        if (slots[slot] != null) {
            throw new IllegalStateException("PCI slot " + slot + " already occupied");
        }
        if (dev.getHost() != null) {
            throw new IllegalStateException("PCI device already attached to a host bridge");
        }
        slots[slot] = dev;
        dev.attach(this, slot);
        updateIntx();
    }

    public synchronized PciDevice getDevice(int slot) {
        return (slot >= 0 && slot < MAX_SLOTS) ? slots[slot] : null;
    }

    /** Detaches a single non-host-bridge PCI slot and updates INTx lines. */
    public synchronized PciDevice detachDevice(int slot) {
        if (slot <= 0 || slot >= MAX_SLOTS) {
            return null;
        }
        PciDevice prev = slots[slot];
        if (prev != null) {
            prev.detach();
            slots[slot] = null;
            updateIntx();
        }
        return prev;
    }

    /** Detaches every device (except the host bridge) and deasserts all INTx lines. */
    public synchronized void detachAll() {
        for (int i = 1; i < MAX_SLOTS; i++) {
            if (slots[i] != null) {
                slots[i].detach();
                slots[i] = null;
            }
        }
        legacyIoDevices.clear();
        updateIntx();
    }

    /** QEMU {@code virt} INTx swizzle: PLIC source for slot {@code slot} pin {@code pin} (1 = INTA). */
    public static int intxIrqFor(int slot, int pin) {
        return INTX_IRQ_BASE + ((slot + pin - 1) & (INTX_LINES - 1));
    }

    /** Re-evaluates all four shared PLIC INTx lines as the OR of every attached function. */
    public void updateIntx() {
        boolean[] levels = new boolean[INTX_LINES];
        synchronized (this) {
            for (int s = 0; s < MAX_SLOTS; s++) {
                PciDevice dev = slots[s];
                if (dev == null) {
                    continue;
                }
                int pin = dev.getInterruptPin();
                if (pin < 1 || pin > 4) {
                    continue;
                }
                if (dev.isIntxOutputActive()) {
                    levels[intxIrqFor(s, pin) - INTX_IRQ_BASE] = true;
                }
            }
        }
        if (plic != null) {
            for (int i = 0; i < INTX_LINES; i++) {
                plic.setIrqLevel(INTX_IRQ_BASE + i, levels[i]);
            }
        }
    }

    /** Returns whether shared PLIC INTx line {@code irq} ({@code 32..35}) is currently driven high. */
    public synchronized boolean isIntxLineHigh(int irq) {
        for (int s = 0; s < MAX_SLOTS; s++) {
            PciDevice dev = slots[s];
            if (dev == null) {
                continue;
            }
            int pin = dev.getInterruptPin();
            if (pin >= 1 && pin <= 4 && intxIrqFor(s, pin) == irq && dev.isIntxOutputActive()) {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // ECAM config space
    // -------------------------------------------------------------------------

    private synchronized PciDevice lookupEcam(long offset) {
        int bus = (int) (offset >>> 20) & 0xFF;
        int dev = (int) (offset >>> 15) & 0x1F;
        int fn = (int) (offset >>> 12) & 0x7;
        if (bus != 0 || fn != 0) {
            return null;
        }
        return slots[dev];
    }

    private long ecamRead(long offset, int width) {
        ecamAccesses++;
        PciDevice dev = lookupEcam(offset);
        if (dev == null) {
            return allOnes(width);
        }
        int reg = (int) (offset & 0xFFFL);
        if (reg + width > PciDevice.CONFIG_SPACE_SIZE) {
            return allOnes(width);
        }
        return dev.readConfig(reg, width);
    }

    private void ecamWrite(long offset, int width, long value) {
        ecamAccesses++;
        PciDevice dev = lookupEcam(offset);
        if (dev == null) {
            return;
        }
        int reg = (int) (offset & 0xFFFL);
        if (reg + width > PciDevice.CONFIG_SPACE_SIZE) {
            return;
        }
        dev.writeConfig(reg, width, value);
    }

    private static long allOnes(int width) {
        return PciDevice.allOnes(width);
    }

    @Override
    public int read8(long offset) {
        return (int) ecamRead(offset, 1);
    }

    @Override
    public int read16(long offset) {
        return (int) ecamRead(offset, 2);
    }

    @Override
    public int read32(long offset) {
        return (int) ecamRead(offset, 4);
    }

    @Override
    public long read64(long offset) {
        return ecamRead(offset, 8);
    }

    @Override
    public void write8(long offset, int value) {
        ecamWrite(offset, 1, value & 0xFFL);
    }

    @Override
    public void write16(long offset, int value) {
        ecamWrite(offset, 2, value & 0xFFFFL);
    }

    @Override
    public void write32(long offset, int value) {
        ecamWrite(offset, 4, value & 0xFFFF_FFFFL);
    }

    @Override
    public void write64(long offset, long value) {
        ecamWrite(offset, 8, value);
    }

    // -------------------------------------------------------------------------
    // Memory window BAR decode
    // -------------------------------------------------------------------------

    private long mmioRead(long busAddr, int width) {
        PciDevice dev = null;
        int bar = -1;
        synchronized (this) {
            for (int s = 0; s < MAX_SLOTS && bar < 0; s++) {
                PciDevice d = slots[s];
                if (d != null) {
                    bar = d.findDecodingBar(busAddr, width);
                    if (bar >= 0) {
                        dev = d;
                    }
                }
            }
            if (dev == null) {
                undecodedMmioAccesses++;
                return allOnes(width);
            }
        }
        long base = dev.getBarAddress(bar);
        long off = busAddr - base;
        if (base == PciDevice.BAR_UNASSIGNED || off < 0L || off + width > dev.getBarSize(bar)) {
            return allOnes(width);
        }
        return dev.readBar(bar, off, width) & allOnes(width);
    }

    private void mmioWrite(long busAddr, int width, long value) {
        PciDevice dev = null;
        int bar = -1;
        synchronized (this) {
            for (int s = 0; s < MAX_SLOTS && bar < 0; s++) {
                PciDevice d = slots[s];
                if (d != null) {
                    bar = d.findDecodingBar(busAddr, width);
                    if (bar >= 0) {
                        dev = d;
                    }
                }
            }
            if (dev == null) {
                undecodedMmioAccesses++;
                return;
            }
        }
        long base = dev.getBarAddress(bar);
        long off = busAddr - base;
        if (base == PciDevice.BAR_UNASSIGNED || off < 0L || off + width > dev.getBarSize(bar)) {
            return;
        }
        dev.writeBar(bar, off, width, value & allOnes(width));
    }

    /** {@link MmioDevice} view of the 32-bit memory window ({@code 0x4000_0000..0x4FFF_FFFF}). */
    public final class MmioWindow implements MmioDevice {

        @Override
        public long getBaseAddress() {
            return MMIO_BASE;
        }

        @Override
        public long getSize() {
            return MMIO_SIZE;
        }

        @Override
        public int read8(long offset) {
            return (int) mmioRead(MMIO_BASE + offset, 1);
        }

        @Override
        public int read16(long offset) {
            return (int) mmioRead(MMIO_BASE + offset, 2);
        }

        @Override
        public int read32(long offset) {
            return (int) mmioRead(MMIO_BASE + offset, 4);
        }

        @Override
        public long read64(long offset) {
            return mmioRead(MMIO_BASE + offset, 8);
        }

        @Override
        public void write8(long offset, int value) {
            mmioWrite(MMIO_BASE + offset, 1, value);
        }

        @Override
        public void write16(long offset, int value) {
            mmioWrite(MMIO_BASE + offset, 2, value);
        }

        @Override
        public void write32(long offset, int value) {
            mmioWrite(MMIO_BASE + offset, 4, value);
        }

        @Override
        public void write64(long offset, long value) {
            mmioWrite(MMIO_BASE + offset, 8, value);
        }

        @Override
        public void reset() {}

        @Override
        public void save(NBTTagCompound nbt) {}

        @Override
        public void load(NBTTagCompound nbt) {}
    }

    // -------------------------------------------------------------------------
    // I/O port window BAR + legacy ISA decode
    // -------------------------------------------------------------------------

    private long ioRead(long port, int width) {
        PciDevice pciDev = null;
        int bar = -1;
        LegacyIoDevice legacyDev = null;
        int legacyOff = -1;
        synchronized (this) {
            for (int s = 0; s < MAX_SLOTS && bar < 0; s++) {
                PciDevice d = slots[s];
                if (d != null) {
                    bar = d.findDecodingIoBar(port, width);
                    if (bar >= 0) {
                        pciDev = d;
                    }
                }
            }
            if (pciDev == null) {
                for (int i = 0; i < legacyIoDevices.size(); i++) {
                    LegacyIoDevice ld = legacyIoDevices.get(i);
                    long base = ld.getIoBasePort() & 0xFFFFL;
                    long off = port - base;
                    if (off >= 0L && off + width <= ld.getIoSize()) {
                        legacyDev = ld;
                        legacyOff = (int) off;
                        break;
                    }
                }
            }
        }
        if (pciDev != null) {
            long base = pciDev.getBarAddress(bar);
            long off = port - base;
            if (base == PciDevice.BAR_UNASSIGNED || off < 0L || off + width > pciDev.getBarSize(bar)) {
                return allOnes(width);
            }
            return pciDev.readBar(bar, off, width) & allOnes(width);
        }
        if (legacyDev != null) {
            return legacyDev.readIoPort(legacyOff, width) & allOnes(width);
        }
        return allOnes(width);
    }

    private void ioWrite(long port, int width, long value) {
        PciDevice pciDev = null;
        int bar = -1;
        LegacyIoDevice legacyDev = null;
        int legacyOff = -1;
        synchronized (this) {
            for (int s = 0; s < MAX_SLOTS && bar < 0; s++) {
                PciDevice d = slots[s];
                if (d != null) {
                    bar = d.findDecodingIoBar(port, width);
                    if (bar >= 0) {
                        pciDev = d;
                    }
                }
            }
            if (pciDev == null) {
                for (int i = 0; i < legacyIoDevices.size(); i++) {
                    LegacyIoDevice ld = legacyIoDevices.get(i);
                    long base = ld.getIoBasePort() & 0xFFFFL;
                    long off = port - base;
                    if (off >= 0L && off + width <= ld.getIoSize()) {
                        legacyDev = ld;
                        legacyOff = (int) off;
                        break;
                    }
                }
            }
        }
        if (pciDev != null) {
            long base = pciDev.getBarAddress(bar);
            long off = port - base;
            if (base == PciDevice.BAR_UNASSIGNED || off < 0L || off + width > pciDev.getBarSize(bar)) {
                return;
            }
            pciDev.writeBar(bar, off, width, value & allOnes(width));
            return;
        }
        if (legacyDev != null) {
            legacyDev.writeIoPort(legacyOff, width, value & allOnes(width));
        }
    }

    /**
     * {@link MmioDevice} view of the 64 KiB PCI I/O port window ({@code 0x0300_0000..0x0300_FFFF}),
     * decoding attached PCI device I/O BARs (when {@link PciDevice#CMD_IO_SPACE} is enabled) and
     * fixed legacy ISA I/O port handlers, with master-abort all-ones semantics for undecoded ports.
     */
    public final class IoWindow implements MmioDevice {

        public void attachLegacyIoDevice(LegacyIoDevice dev) {
            PciEcamHostBridge.this.attachLegacyIoDevice(dev);
        }

        public void detachLegacyIoDevice(LegacyIoDevice dev) {
            PciEcamHostBridge.this.detachLegacyIoDevice(dev);
        }

        public void clearLegacyIoDevices() {
            PciEcamHostBridge.this.clearLegacyIoDevices();
        }

        @Override
        public long getBaseAddress() {
            return PIO_BASE;
        }

        @Override
        public long getSize() {
            return PIO_SIZE;
        }

        @Override
        public int read8(long offset) {
            return (int) ioRead(offset, 1);
        }

        @Override
        public int read16(long offset) {
            return (int) ioRead(offset, 2);
        }

        @Override
        public int read32(long offset) {
            return (int) ioRead(offset, 4);
        }

        @Override
        public long read64(long offset) {
            return ioRead(offset, 8);
        }

        @Override
        public void write8(long offset, int value) {
            ioWrite(offset, 1, value);
        }

        @Override
        public void write16(long offset, int value) {
            ioWrite(offset, 2, value);
        }

        @Override
        public void write32(long offset, int value) {
            ioWrite(offset, 4, value);
        }

        @Override
        public void write64(long offset, long value) {
            ioWrite(offset, 8, value);
        }

        @Override
        public void reset() {}

        @Override
        public void save(NBTTagCompound nbt) {}

        @Override
        public void load(NBTTagCompound nbt) {}
    }

    // -------------------------------------------------------------------------
    // Lifecycle & snapshots
    // -------------------------------------------------------------------------

    @Override
    public void reset() {
        PciDevice[] copy;
        synchronized (this) {
            copy = slots.clone();
        }
        for (int i = 0; i < copy.length; i++) {
            if (copy[i] != null) {
                copy[i].reset();
            }
        }
        updateIntx();
    }

    /**
     * Saves the PCI config state (Command, BARs, Interrupt Line) of every populated slot. Device
     * internal state (e.g. VirtIO queues) is owned and snapshotted separately by its creator.
     */
    @Override
    public void save(NBTTagCompound nbt) {
        PciDevice[] copy;
        synchronized (this) {
            copy = slots.clone();
        }
        for (int i = 0; i < copy.length; i++) {
            if (copy[i] != null) {
                NBTTagCompound t = new NBTTagCompound();
                copy[i].savePciConfig(t);
                nbt.setTag(NBT_SLOT_PREFIX + i, t);
            }
        }
    }

    /** Restores the PCI config state of populated slots (devices must already be attached). */
    @Override
    public void load(NBTTagCompound nbt) {
        PciDevice[] copy;
        synchronized (this) {
            copy = slots.clone();
        }
        for (int i = 0; i < copy.length; i++) {
            if (copy[i] != null && nbt.hasKey(NBT_SLOT_PREFIX + i)) {
                copy[i].loadPciConfig(nbt.getCompoundTag(NBT_SLOT_PREFIX + i));
            }
        }
        updateIntx();
    }
}
