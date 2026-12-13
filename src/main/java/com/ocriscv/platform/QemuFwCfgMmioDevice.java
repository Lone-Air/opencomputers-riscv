package com.ocriscv.platform;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * QEMU-{@code virt}-compatible {@code qemu,fw-cfg-mmio} firmware configuration device
 * ({@code 0x1010_0000}, size {@code 0x18}).
 *
 * <p>
 * Register map (QEMU big-endian MMIO convention on little-endian RISC-V bus):
 * <ul>
 * <li>{@code +0x00} (8B): Data register — returns sequential item bytes in native stream order
 * (matching QEMU's {@code DEVICE_BIG_ENDIAN} data-register bus swap on LE CPUs) and advances the
 * item byte cursor.</li>
 * <li>{@code +0x08} (2B): Selector register — big-endian 16-bit write selecting a firmware entry
 * and resetting the byte cursor to 0.</li>
 * <li>{@code +0x10} (8B): DMA address register — reads return the 8-byte {@code "QEMU CFG"} DMA
 * signature; big-endian 64-bit write (or split 32-bit hi@+0x10 then lo@+0x14 writes) executes a
 * big-endian {@code FWCfgDmaAccess} descriptor in guest {@link RamMemory}.</li>
 * </ul>
 *
 * <p>
 * Intentionally omits any hardcoded {@code bootorder} file so TianoCore EDK II's
 * {@code QemuBootOrderLib} preserves persistent UEFI NVRAM {@code BootOrder} across reboots.
 */
public final class QemuFwCfgMmioDevice implements MmioDevice {

    public static final long BASE_ADDR = 0x1010_0000L;
    public static final long SIZE = 0x18L;

    public static final long REG_DATA = 0x00L;
    public static final long REG_SELECTOR = 0x08L;
    public static final long REG_DMA_ADDR = 0x10L;
    public static final long REG_DMA_ADDR_HI = 0x10L;
    public static final long REG_DMA_ADDR_LO = 0x14L;

    // Standard fw_cfg selector IDs
    public static final int FW_CFG_SIGNATURE = 0x0000;
    public static final int FW_CFG_ID = 0x0001;
    public static final int FW_CFG_NOGRAPHIC = 0x0004;
    public static final int FW_CFG_NB_CPUS = 0x0005;
    public static final int FW_CFG_MAX_CPUS = 0x000F;
    public static final int FW_CFG_FILE_DIR = 0x0019;
    public static final int FW_CFG_FILE_FIRST = 0x0020;

    // Feature flags for FW_CFG_ID
    public static final int FW_CFG_VERSION = 0x01;
    public static final int FW_CFG_VERSION_DMA = 0x02;

    // DMA descriptor control flags (FWCfgDmaAccess.control, big-endian in guest RAM)
    public static final int DMA_CONTROL_ERROR = 0x01;
    public static final int DMA_CONTROL_READ = 0x02;
    public static final int DMA_CONTROL_SKIP = 0x04;
    public static final int DMA_CONTROL_SELECT = 0x08;
    public static final int DMA_CONTROL_WRITE = 0x10;

    /** Standard QEMU DMA signature returned when reading {@code +0x10..+0x17} ({@code "QEMU CFG"}). */
    public static final long FW_CFG_DMA_SIGNATURE = 0x5145_4D55_2043_4647L;
    private static final byte[] DMA_SIGNATURE_BYTES = "QEMU CFG".getBytes(StandardCharsets.US_ASCII);

    public static final String FILE_BOOT_MENU_WAIT = "etc/boot-menu-wait";
    public static final int DEFAULT_BOOT_MENU_WAIT_MS = 3000;

    private static final int FILE_ENTRY_BYTES = 64;
    private static final int FILE_NAME_MAX_BYTES = 56;
    private static final int DMA_CHUNK_BYTES = 4096;
    private static final byte[] EMPTY_BYTES = new byte[0];

    private static final String NBT_SELECTOR = "fwCfgSelector";
    private static final String NBT_DATA_OFFSET = "fwCfgDataOffset";
    private static final String NBT_DMA_ADDR_HI = "fwCfgDmaAddrHi";
    private static final String NBT_BOOT_MENU_WAIT_MS = "fwCfgBootMenuWaitMs";
    private static final String NBT_NOGRAPHIC = "fwCfgNographic";
    private static final String NBT_NUM_HARTS = "fwCfgNumHarts";

    private final RamMemory ram;
    private final Map<Integer, byte[]> entries = new HashMap<Integer, byte[]>();
    private final TreeMap<String, byte[]> files = new TreeMap<String, byte[]>();

    private int bootMenuWaitMs;
    private boolean nographic;
    private int numHarts = 1;

    private int selector;
    private long dataOffset;
    private long dmaAddrHigh;
    private int pendingSelectorHiByte = -1;

    public QemuFwCfgMmioDevice(RamMemory ram) {
        this(ram, DEFAULT_BOOT_MENU_WAIT_MS, false);
    }

    public QemuFwCfgMmioDevice(RamMemory ram, int bootMenuWaitMs, boolean nographic) {
        this.ram = ram;
        this.bootMenuWaitMs = clampBootMenuWaitMs(bootMenuWaitMs);
        this.nographic = nographic;
        rebuildStandardEntriesLocked();
    }

    private static int clampBootMenuWaitMs(int waitMs) {
        if (waitMs < 0) {
            return 0;
        }
        return Math.min(waitMs, 65535);
    }

    private void rebuildStandardEntriesLocked() {
        entries.clear();
        entries.put(Integer.valueOf(FW_CFG_SIGNATURE), "QEMU".getBytes(StandardCharsets.US_ASCII));
        entries.put(Integer.valueOf(FW_CFG_ID), encodeLe32(FW_CFG_VERSION | FW_CFG_VERSION_DMA));
        entries.put(Integer.valueOf(FW_CFG_NOGRAPHIC), encodeLe16(nographic ? 1 : 0));
        entries.put(Integer.valueOf(FW_CFG_NB_CPUS), encodeLe16(numHarts));
        entries.put(Integer.valueOf(FW_CFG_MAX_CPUS), encodeLe16(numHarts));

        // Update etc/boot-menu-wait file payload (2-byte LE ms) without adding bootorder.
        files.put(FILE_BOOT_MENU_WAIT, encodeLe16(bootMenuWaitMs));
        rebuildFileDirectoryLocked();
    }

    private void rebuildFileDirectoryLocked() {
        // Remove previous dynamic file selector mappings (>= FW_CFG_FILE_FIRST)
        int maxFileSel = FW_CFG_FILE_FIRST + files.size() + 16;
        for (int s = FW_CFG_FILE_FIRST; s < maxFileSel; s++) {
            entries.remove(Integer.valueOf(s));
        }

        int count = files.size();
        byte[] dir = new byte[4 + count * FILE_ENTRY_BYTES];
        putBe32(dir, 0, count);

        int idx = 0;
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            String name = e.getKey();
            byte[] payload = e.getValue() != null ? e.getValue() : EMPTY_BYTES;
            int fileSelector = FW_CFG_FILE_FIRST + idx;
            entries.put(Integer.valueOf(fileSelector), payload);

            int base = 4 + idx * FILE_ENTRY_BYTES;
            putBe32(dir, base, payload.length);
            putBe16(dir, base + 4, fileSelector);
            putBe16(dir, base + 6, 0); // reserved
            byte[] nameBytes = name.getBytes(StandardCharsets.US_ASCII);
            int copyLen = Math.min(nameBytes.length, FILE_NAME_MAX_BYTES - 1);
            System.arraycopy(nameBytes, 0, dir, base + 8, copyLen);
            // Trailing byte(s) are already 0x00 (NUL-terminated).
            idx++;
        }
        entries.put(Integer.valueOf(FW_CFG_FILE_DIR), dir);
    }

    /** Updates {@code etc/boot-menu-wait} timeout in milliseconds (clamped to {@code 0..65535}). */
    public synchronized void setBootMenuWaitMs(int waitMs) {
        this.bootMenuWaitMs = clampBootMenuWaitMs(waitMs);
        files.put(FILE_BOOT_MENU_WAIT, encodeLe16(this.bootMenuWaitMs));
        rebuildFileDirectoryLocked();
    }

    public synchronized int getBootMenuWaitMs() {
        return bootMenuWaitMs;
    }

    /** Updates {@code FW_CFG_NOGRAPHIC} ({@code 0} = graphics active, {@code 1} = serial only). */
    public synchronized void setNographic(boolean nographic) {
        this.nographic = nographic;
        entries.put(Integer.valueOf(FW_CFG_NOGRAPHIC), encodeLe16(nographic ? 1 : 0));
    }

    public synchronized boolean isNographic() {
        return nographic;
    }

    /** Updates {@code FW_CFG_NB_CPUS} and {@code FW_CFG_MAX_CPUS} (clamped to {@code 1..8}). */
    public synchronized void setNumHarts(int numHarts) {
        int clamped = Math.max(1, Math.min(8, numHarts));
        this.numHarts = clamped;
        entries.put(Integer.valueOf(FW_CFG_NB_CPUS), encodeLe16(clamped));
        entries.put(Integer.valueOf(FW_CFG_MAX_CPUS), encodeLe16(clamped));
    }

    public synchronized int getNumHarts() {
        return numHarts;
    }

    /** Adds or replaces a named {@code fw_cfg} file entry visible via {@code FW_CFG_FILE_DIR}. */
    public synchronized void putFile(String name, byte[] data) {
        if (name == null || name.isEmpty() || name.length() >= FILE_NAME_MAX_BYTES) {
            throw new IllegalArgumentException("Invalid fw_cfg filename: " + name);
        }
        files.put(name, data != null ? Arrays.copyOf(data, data.length) : EMPTY_BYTES);
        rebuildFileDirectoryLocked();
    }

    /** Removes a named {@code fw_cfg} file entry. */
    public synchronized void removeFile(String name) {
        if (name != null && files.remove(name) != null) {
            rebuildFileDirectoryLocked();
        }
    }

    public synchronized int getCurrentSelector() {
        return selector;
    }

    public synchronized long getCurrentDataOffset() {
        return dataOffset;
    }

    @Override
    public long getBaseAddress() {
        return BASE_ADDR;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    private void selectEntryLocked(int rawSelector) {
        // Mask out architectural/write flag bits if present when indexing standard table (keep low 15 bits).
        this.selector = rawSelector & 0xFFFF;
        this.dataOffset = 0L;
        this.pendingSelectorHiByte = -1;
    }

    private byte[] getSelectedEntryBytesLocked() {
        byte[] data = entries.get(Integer.valueOf(selector & 0x3FFF));
        return data != null ? data : EMPTY_BYTES;
    }

    private int readNextDataByteLocked() {
        byte[] data = getSelectedEntryBytesLocked();
        int b = 0;
        if (dataOffset >= 0L && dataOffset < (long) data.length) {
            b = data[(int) dataOffset] & 0xFF;
        }
        if (dataOffset < Long.MAX_VALUE) {
            dataOffset++;
        }
        return b;
    }

    // -------------------------------------------------------------------------
    // MmioDevice Reads
    // -------------------------------------------------------------------------

    @Override
    public synchronized int read8(long offset) {
        if (offset >= REG_DATA && offset < REG_SELECTOR) {
            return readNextDataByteLocked();
        }
        if (offset >= REG_DMA_ADDR && offset < SIZE) {
            return DMA_SIGNATURE_BYTES[(int) (offset - REG_DMA_ADDR)] & 0xFF;
        }
        return 0;
    }

    @Override
    public synchronized int read16(long offset) {
        if (offset >= REG_DATA && offset + 2L <= REG_SELECTOR) {
            int b0 = readNextDataByteLocked();
            int b1 = readNextDataByteLocked();
            return b0 | (b1 << 8);
        }
        if (offset >= REG_DMA_ADDR && offset + 2L <= SIZE) {
            int i = (int) (offset - REG_DMA_ADDR);
            return (DMA_SIGNATURE_BYTES[i] & 0xFF) | ((DMA_SIGNATURE_BYTES[i + 1] & 0xFF) << 8);
        }
        return 0;
    }

    @Override
    public synchronized int read32(long offset) {
        if (offset >= REG_DATA && offset + 4L <= REG_SELECTOR) {
            int b0 = readNextDataByteLocked();
            int b1 = readNextDataByteLocked();
            int b2 = readNextDataByteLocked();
            int b3 = readNextDataByteLocked();
            return b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
        }
        if (offset >= REG_DMA_ADDR && offset + 4L <= SIZE) {
            int i = (int) (offset - REG_DMA_ADDR);
            return (DMA_SIGNATURE_BYTES[i] & 0xFF) | ((DMA_SIGNATURE_BYTES[i + 1] & 0xFF) << 8)
                | ((DMA_SIGNATURE_BYTES[i + 2] & 0xFF) << 16)
                | ((DMA_SIGNATURE_BYTES[i + 3] & 0xFF) << 24);
        }
        return 0;
    }

    @Override
    public synchronized long read64(long offset) {
        if (offset == REG_DATA) {
            long lo = read32(REG_DATA) & 0xFFFF_FFFFL;
            long hi = read32(REG_DATA) & 0xFFFF_FFFFL;
            return lo | (hi << 32);
        }
        if (offset == REG_DMA_ADDR) {
            long lo = read32(REG_DMA_ADDR_HI) & 0xFFFF_FFFFL;
            long hi = read32(REG_DMA_ADDR_LO) & 0xFFFF_FFFFL;
            return lo | (hi << 32);
        }
        return 0L;
    }

    // -------------------------------------------------------------------------
    // MmioDevice Writes (Selector + DMA Trigger)
    // -------------------------------------------------------------------------

    @Override
    public synchronized void write8(long offset, int value) {
        if (offset == REG_SELECTOR) {
            pendingSelectorHiByte = value & 0xFF;
        } else if (offset == REG_SELECTOR + 1L) {
            int hi = pendingSelectorHiByte >= 0 ? pendingSelectorHiByte : 0;
            selectEntryLocked((hi << 8) | (value & 0xFF));
        }
        // Data register writes are ignored on modern QEMU fw_cfg.
    }

    @Override
    public synchronized void write16(long offset, int value) {
        if (offset == REG_SELECTOR) {
            // Big-endian 16-bit write on LE bus: byte at +0x08 is low 8 bits of value (MSB of selector).
            int sel = ((value & 0xFF) << 8) | ((value >>> 8) & 0xFF);
            selectEntryLocked(sel);
        }
    }

    @Override
    public synchronized void write32(long offset, int value) {
        if (offset == REG_SELECTOR) {
            int sel = ((value & 0xFF) << 8) | ((value >>> 8) & 0xFF);
            selectEntryLocked(sel);
        } else if (offset == REG_DMA_ADDR_HI) {
            dmaAddrHigh = Integer.reverseBytes(value) & 0xFFFF_FFFFL;
        } else if (offset == REG_DMA_ADDR_LO) {
            long dmaAddrLow = Integer.reverseBytes(value) & 0xFFFF_FFFFL;
            long descAddr = (dmaAddrHigh << 32) | dmaAddrLow;
            dmaAddrHigh = 0L;
            executeDmaLocked(descAddr);
        }
    }

    @Override
    public synchronized void write64(long offset, long value) {
        if (offset == REG_DMA_ADDR) {
            dmaAddrHigh = 0L;
            long descAddr = Long.reverseBytes(value);
            executeDmaLocked(descAddr);
        }
    }

    // -------------------------------------------------------------------------
    // QEMU fw_cfg DMA Engine
    // -------------------------------------------------------------------------

    private boolean isRamRangeValid(long addr, long length) {
        if (ram == null || length < 0L) {
            return false;
        }
        long rel = addr - ram.getBaseAddress();
        if (rel < 0L || length > ram.getSizeBytes() || rel > ram.getSizeBytes() - length) {
            return false;
        }
        return true;
    }

    private void writeDmaControlStatus(long descAddr, int statusFlags) {
        byte[] buf = new byte[4];
        putBe32(buf, 0, statusFlags);
        try {
            ram.writeBytes(descAddr, buf, 0, 4);
        } catch (TrapException ignored) {
            // Descriptor address already validated; ignore cleanly on unexpected fault.
        }
    }

    private void executeDmaLocked(long descAddr) {
        if (!isRamRangeValid(descAddr, 16L)) {
            return;
        }
        byte[] desc = new byte[16];
        try {
            ram.readBytes(descAddr, desc, 0, 16);
        } catch (TrapException e) {
            return;
        }

        int control = readBe32(desc, 0);
        long length = readBe32(desc, 4) & 0xFFFF_FFFFL;
        long bufAddr = readBe64(desc, 8);

        if ((control & DMA_CONTROL_SELECT) != 0) {
            selectEntryLocked((control >>> 16) & 0xFFFF);
        }

        int op = control & 0xFFFF;
        if (length > 0L) {
            if ((op & DMA_CONTROL_WRITE) != 0) {
                // CONTROL_WRITE is safely ignored (no host entry mutation), still validating guest buffer bounds.
                if (!isRamRangeValid(bufAddr, length)) {
                    writeDmaControlStatus(descAddr, DMA_CONTROL_ERROR);
                    return;
                }
                advanceDataOffsetLocked(length);
            } else if ((op & DMA_CONTROL_READ) != 0) {
                if (!isRamRangeValid(bufAddr, length)) {
                    writeDmaControlStatus(descAddr, DMA_CONTROL_ERROR);
                    return;
                }
                byte[] src = getSelectedEntryBytesLocked();
                byte[] chunk = new byte[(int) Math.min(length, (long) DMA_CHUNK_BYTES)];
                long copied = 0L;
                try {
                    while (copied < length) {
                        int step = (int) Math.min((long) chunk.length, length - copied);
                        for (int i = 0; i < step; i++) {
                            if (dataOffset >= 0L && dataOffset < (long) src.length) {
                                chunk[i] = src[(int) dataOffset];
                            } else {
                                chunk[i] = 0;
                            }
                            if (dataOffset < Long.MAX_VALUE) {
                                dataOffset++;
                            }
                        }
                        ram.writeBytes(bufAddr + copied, chunk, 0, step);
                        copied += step;
                    }
                } catch (TrapException e) {
                    writeDmaControlStatus(descAddr, DMA_CONTROL_ERROR);
                    return;
                }
            } else if ((op & DMA_CONTROL_SKIP) != 0) {
                advanceDataOffsetLocked(length);
            }
        }

        writeDmaControlStatus(descAddr, 0);
    }

    private void advanceDataOffsetLocked(long delta) {
        if (delta <= 0L) {
            return;
        }
        if (Long.MAX_VALUE - dataOffset < delta) {
            dataOffset = Long.MAX_VALUE;
        } else {
            dataOffset += delta;
        }
    }

    // -------------------------------------------------------------------------
    // Reset & NBT Persistence
    // -------------------------------------------------------------------------

    @Override
    public synchronized void reset() {
        selector = 0;
        dataOffset = 0L;
        dmaAddrHigh = 0L;
        pendingSelectorHiByte = -1;
    }

    /** Convenience helper returning a fresh NBT compound populated with device state. */
    public NBTTagCompound saveState() {
        NBTTagCompound tag = new NBTTagCompound();
        save(tag);
        return tag;
    }

    /** Convenience alias for {@link #load(NBTTagCompound)}. */
    public void loadState(NBTTagCompound nbt) {
        if (nbt != null) {
            load(nbt);
        }
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        nbt.setInteger(NBT_SELECTOR, selector);
        nbt.setLong(NBT_DATA_OFFSET, dataOffset);
        nbt.setLong(NBT_DMA_ADDR_HI, dmaAddrHigh);
        nbt.setInteger(NBT_BOOT_MENU_WAIT_MS, bootMenuWaitMs);
        nbt.setBoolean(NBT_NOGRAPHIC, nographic);
        nbt.setInteger(NBT_NUM_HARTS, numHarts);
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        selector = nbt.getInteger(NBT_SELECTOR) & 0xFFFF;
        dataOffset = Math.max(0L, nbt.getLong(NBT_DATA_OFFSET));
        dmaAddrHigh = nbt.getLong(NBT_DMA_ADDR_HI) & 0xFFFF_FFFFL;
        pendingSelectorHiByte = -1;
        if (nbt.hasKey(NBT_BOOT_MENU_WAIT_MS)) {
            bootMenuWaitMs = clampBootMenuWaitMs(nbt.getInteger(NBT_BOOT_MENU_WAIT_MS));
        }
        if (nbt.hasKey(NBT_NOGRAPHIC)) {
            nographic = nbt.getBoolean(NBT_NOGRAPHIC);
        }
        if (nbt.hasKey(NBT_NUM_HARTS)) {
            numHarts = Math.max(1, Math.min(8, nbt.getInteger(NBT_NUM_HARTS)));
        }
        rebuildStandardEntriesLocked();
    }

    // -------------------------------------------------------------------------
    // Endian Helpers
    // -------------------------------------------------------------------------

    private static byte[] encodeLe16(int v) {
        return new byte[] { (byte) (v & 0xFF), (byte) ((v >>> 8) & 0xFF) };
    }

    private static byte[] encodeLe32(int v) {
        return new byte[] { (byte) (v & 0xFF), (byte) ((v >>> 8) & 0xFF), (byte) ((v >>> 16) & 0xFF),
            (byte) ((v >>> 24) & 0xFF) };
    }

    private static void putBe16(byte[] dst, int off, int v) {
        dst[off] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 1] = (byte) (v & 0xFF);
    }

    private static void putBe32(byte[] dst, int off, int v) {
        dst[off] = (byte) ((v >>> 24) & 0xFF);
        dst[off + 1] = (byte) ((v >>> 16) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 3] = (byte) (v & 0xFF);
    }

    private static int readBe32(byte[] src, int off) {
        return ((src[off] & 0xFF) << 24) | ((src[off + 1] & 0xFF) << 16)
            | ((src[off + 2] & 0xFF) << 8)
            | (src[off + 3] & 0xFF);
    }

    private static long readBe64(byte[] src, int off) {
        long hi = readBe32(src, off) & 0xFFFF_FFFFL;
        long lo = readBe32(src, off + 4) & 0xFFFF_FFFFL;
        return (hi << 32) | lo;
    }
}
