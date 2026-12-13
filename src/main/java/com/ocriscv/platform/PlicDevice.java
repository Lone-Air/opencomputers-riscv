package com.ocriscv.platform;

import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.cpu.CsrFile;

/**
 * SiFive Platform-Level Interrupt Controller (PLIC) compatible with QEMU {@code virt} (hart 0).
 *
 * <p>
 * Supports 63 external IRQ sources ({@code 1..63}, source 0 reserved; covers the PCIe INTx
 * lines {@code 32..35} of QEMU {@code virt}) and 2 contexts (context 0 = M-mode {@code MEIP},
 * context 1 = S-mode {@code SEIP}). Pending/enable registers span two 32-bit words per context.
 */
public final class PlicDevice implements MmioDevice {

    public static final long BASE_ADDR = 0x0C00_0000L;
    public static final long SIZE = 0x0400_0000L;

    public static final int NUM_SOURCES = 64;
    public static final int NUM_CONTEXTS = 2;
    public static final int CONTEXT_M = 0;
    public static final int CONTEXT_S = 1;

    public static final long PRIORITY_BASE = 0x0000_0000L;
    public static final long PENDING_OFFSET = 0x0000_1000L;
    public static final long PENDING_HI_OFFSET = 0x0000_1004L;
    public static final long ENABLE_CTX0_OFFSET = 0x0000_2000L;
    public static final long ENABLE_CTX0_HI_OFFSET = 0x0000_2004L;
    public static final long ENABLE_CTX1_OFFSET = 0x0000_2080L;
    public static final long ENABLE_CTX1_HI_OFFSET = 0x0000_2084L;
    public static final long THRESHOLD_CTX0_OFFSET = 0x0020_0000L;
    public static final long CLAIM_CTX0_OFFSET = 0x0020_0004L;
    public static final long THRESHOLD_CTX1_OFFSET = 0x0020_1000L;
    public static final long CLAIM_CTX1_OFFSET = 0x0020_1004L;

    private static final String NBT_PRIORITIES = "plicPriorities";
    private static final String NBT_ENABLES = "plicEnables";
    private static final String NBT_THRESHOLDS = "plicThresholds";
    private static final String NBT_LEVELS = "plicLevels";
    private static final String NBT_PENDING = "plicPending";
    private static final String NBT_CLAIMED = "plicClaimed";
    private static final String NBT_ENABLES_HI = "plicEnablesHi";
    private static final String NBT_LEVELS_HI = "plicLevelsHi";
    private static final String NBT_PENDING_HI = "plicPendingHi";
    private static final String NBT_CLAIMED_HI = "plicClaimedHi";

    private final int[] priorities = new int[NUM_SOURCES];
    private final long[] enables = new long[NUM_CONTEXTS];
    private final int[] thresholds = new int[NUM_CONTEXTS];

    private long irqLevels;
    private long irqPending;
    private long irqClaimed;

    private CsrFile attachedCsrs;

    @Override
    public long getBaseAddress() {
        return BASE_ADDR;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    public void attachCsrs(CsrFile csrs) {
        this.attachedCsrs = csrs;
        if (csrs != null) {
            updateCsrs(csrs);
        }
    }

    /**
     * Updates the level-triggered input state for IRQ source {@code irq} ({@code 1..63}).
     */
    public synchronized void setIrqLevel(int irq, boolean high) {
        if (irq < 1 || irq >= NUM_SOURCES) {
            return;
        }
        long bit = 1L << irq;
        if (high) {
            irqLevels |= bit;
            if ((irqClaimed & bit) == 0) {
                irqPending |= bit;
            }
        } else {
            irqLevels &= ~bit;
            irqPending &= ~bit;
        }
        if (attachedCsrs != null) {
            updateCsrs(attachedCsrs);
        }
    }

    public synchronized boolean isIrqPending(int irq) {
        if (irq < 1 || irq >= NUM_SOURCES) {
            return false;
        }
        return (irqPending & (1L << irq)) != 0L;
    }

    public synchronized boolean hasPendingForContext(int ctx) {
        return findHighestPending(ctx) != 0;
    }

    private int findHighestPending(int ctx) {
        if (ctx < 0 || ctx >= NUM_CONTEXTS) {
            return 0;
        }
        long eligible = irqPending & enables[ctx] & ~1L;
        if (eligible == 0L) {
            return 0;
        }
        int bestIrq = 0;
        int bestPrio = thresholds[ctx];
        for (int irq = 1; irq < NUM_SOURCES; irq++) {
            if ((eligible & (1L << irq)) == 0L) {
                continue;
            }
            int prio = priorities[irq];
            if (prio != 0 && Integer.compareUnsigned(prio, bestPrio) > 0) {
                bestPrio = prio;
                bestIrq = irq;
            }
        }
        return bestIrq;
    }

    private int claim(int ctx) {
        int irq = findHighestPending(ctx);
        if (irq != 0) {
            long bit = 1L << irq;
            irqPending &= ~bit;
            irqClaimed |= bit;
            if (attachedCsrs != null) {
                updateCsrs(attachedCsrs);
            }
        }
        return irq;
    }

    private void complete(int irq) {
        if (irq < 1 || irq >= NUM_SOURCES) {
            return;
        }
        long bit = 1L << irq;
        irqClaimed &= ~bit;
        if ((irqLevels & bit) != 0L) {
            irqPending |= bit;
        }
        if (attachedCsrs != null) {
            updateCsrs(attachedCsrs);
        }
    }

    /**
     * Synchronizes {@code MIP_MEIP} (context 0) and {@code MIP_SEIP} (context 1) into {@code csrs}.
     */
    public synchronized void updateCsrs(CsrFile csrs) {
        if (csrs == null) {
            return;
        }
        attachedCsrs = csrs;
        if (findHighestPending(CONTEXT_M) != 0) {
            csrs.setMipBits(CsrFile.MIP_MEIP);
        } else {
            csrs.clearMipBits(CsrFile.MIP_MEIP);
        }
        if (findHighestPending(CONTEXT_S) != 0) {
            csrs.setMipBits(CsrFile.MIP_SEIP);
        } else {
            csrs.clearMipBits(CsrFile.MIP_SEIP);
        }
    }

    @Override
    public synchronized int read8(long offset) {
        int word = read32(offset & ~3L);
        int shift = (int) ((offset & 3L) * 8L);
        return (word >>> shift) & 0xFF;
    }

    @Override
    public synchronized int read16(long offset) {
        int word = read32(offset & ~3L);
        int shift = (int) ((offset & 2L) * 8L);
        return (word >>> shift) & 0xFFFF;
    }

    @Override
    public synchronized int read32(long offset) {
        if (offset >= PRIORITY_BASE && offset < PRIORITY_BASE + (long) NUM_SOURCES * 4L && (offset & 3L) == 0L) {
            int irq = (int) (offset >>> 2);
            return irq == 0 ? 0 : priorities[irq];
        }
        if (offset == PENDING_OFFSET) {
            return (int) (irqPending & ~1L);
        }
        if (offset == PENDING_HI_OFFSET) {
            return (int) (irqPending >>> 32);
        }
        if (offset == ENABLE_CTX0_OFFSET) {
            return (int) (enables[CONTEXT_M] & ~1L);
        }
        if (offset == ENABLE_CTX0_HI_OFFSET) {
            return (int) (enables[CONTEXT_M] >>> 32);
        }
        if (offset == ENABLE_CTX1_OFFSET) {
            return (int) (enables[CONTEXT_S] & ~1L);
        }
        if (offset == ENABLE_CTX1_HI_OFFSET) {
            return (int) (enables[CONTEXT_S] >>> 32);
        }
        if (offset == THRESHOLD_CTX0_OFFSET) {
            return thresholds[CONTEXT_M];
        }
        if (offset == CLAIM_CTX0_OFFSET) {
            return claim(CONTEXT_M);
        }
        if (offset == THRESHOLD_CTX1_OFFSET) {
            return thresholds[CONTEXT_S];
        }
        if (offset == CLAIM_CTX1_OFFSET) {
            return claim(CONTEXT_S);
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
        long aligned = offset & ~3L;
        int shift = (int) ((offset & 3L) * 8L);
        int mask = ~(0xFF << shift);
        int merged = (read32(aligned) & mask) | ((value & 0xFF) << shift);
        write32(aligned, merged);
    }

    @Override
    public synchronized void write16(long offset, int value) {
        long aligned = offset & ~3L;
        int shift = (int) ((offset & 2L) * 8L);
        int mask = ~(0xFFFF << shift);
        int merged = (read32(aligned) & mask) | ((value & 0xFFFF) << shift);
        write32(aligned, merged);
    }

    @Override
    public synchronized void write32(long offset, int value) {
        if (offset >= PRIORITY_BASE && offset < PRIORITY_BASE + (long) NUM_SOURCES * 4L && (offset & 3L) == 0L) {
            int irq = (int) (offset >>> 2);
            if (irq > 0) {
                priorities[irq] = value;
                if (attachedCsrs != null) {
                    updateCsrs(attachedCsrs);
                }
            }
            return;
        }
        if (offset == ENABLE_CTX0_OFFSET || offset == ENABLE_CTX0_HI_OFFSET || offset == ENABLE_CTX1_OFFSET
            || offset == ENABLE_CTX1_HI_OFFSET) {
            int ctx = (offset == ENABLE_CTX0_OFFSET || offset == ENABLE_CTX0_HI_OFFSET) ? CONTEXT_M : CONTEXT_S;
            boolean hi = (offset == ENABLE_CTX0_HI_OFFSET || offset == ENABLE_CTX1_HI_OFFSET);
            long word = value & 0xFFFF_FFFFL;
            if (hi) {
                enables[ctx] = (enables[ctx] & 0x0000_0000_FFFF_FFFFL) | (word << 32);
            } else {
                enables[ctx] = (enables[ctx] & 0xFFFF_FFFF_0000_0000L) | (word & ~1L);
            }
            if (attachedCsrs != null) {
                updateCsrs(attachedCsrs);
            }
            return;
        }
        if (offset == THRESHOLD_CTX0_OFFSET) {
            thresholds[CONTEXT_M] = value;
            if (attachedCsrs != null) {
                updateCsrs(attachedCsrs);
            }
            return;
        }
        if (offset == CLAIM_CTX0_OFFSET) {
            complete(value);
            return;
        }
        if (offset == THRESHOLD_CTX1_OFFSET) {
            thresholds[CONTEXT_S] = value;
            if (attachedCsrs != null) {
                updateCsrs(attachedCsrs);
            }
            return;
        }
        if (offset == CLAIM_CTX1_OFFSET) {
            complete(value);
        }
    }

    @Override
    public synchronized void write64(long offset, long value) {
        write32(offset, (int) value);
        write32(offset + 4L, (int) (value >>> 32));
    }

    @Override
    public synchronized void reset() {
        Arrays.fill(priorities, 0);
        Arrays.fill(enables, 0L);
        Arrays.fill(thresholds, 0);
        irqLevels = 0L;
        irqPending = 0L;
        irqClaimed = 0L;
        if (attachedCsrs != null) {
            attachedCsrs.clearMipBits(CsrFile.MIP_MEIP | CsrFile.MIP_SEIP);
        }
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        nbt.setIntArray(NBT_PRIORITIES, Arrays.copyOf(priorities, priorities.length));
        int[] enLo = new int[NUM_CONTEXTS];
        int[] enHi = new int[NUM_CONTEXTS];
        for (int i = 0; i < NUM_CONTEXTS; i++) {
            enLo[i] = (int) enables[i];
            enHi[i] = (int) (enables[i] >>> 32);
        }
        // Low words keep the pre-0.19 (31-source) NBT layout so older builds can still read the snapshot.
        nbt.setIntArray(NBT_ENABLES, enLo);
        nbt.setIntArray(NBT_ENABLES_HI, enHi);
        nbt.setIntArray(NBT_THRESHOLDS, Arrays.copyOf(thresholds, thresholds.length));
        nbt.setInteger(NBT_LEVELS, (int) irqLevels);
        nbt.setInteger(NBT_PENDING, (int) irqPending);
        nbt.setInteger(NBT_CLAIMED, (int) irqClaimed);
        nbt.setInteger(NBT_LEVELS_HI, (int) (irqLevels >>> 32));
        nbt.setInteger(NBT_PENDING_HI, (int) (irqPending >>> 32));
        nbt.setInteger(NBT_CLAIMED_HI, (int) (irqClaimed >>> 32));
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        Arrays.fill(priorities, 0);
        int[] savedPrios = nbt.getIntArray(NBT_PRIORITIES);
        if (savedPrios != null) {
            System.arraycopy(savedPrios, 0, priorities, 0, Math.min(savedPrios.length, priorities.length));
            priorities[0] = 0;
        }
        Arrays.fill(enables, 0L);
        int[] savedEnables = nbt.getIntArray(NBT_ENABLES);
        int[] savedEnablesHi = nbt.getIntArray(NBT_ENABLES_HI);
        if (savedEnables != null) {
            for (int i = 0; i < Math.min(savedEnables.length, enables.length); i++) {
                enables[i] = savedEnables[i] & 0xFFFF_FFFFL & ~1L;
            }
        }
        if (savedEnablesHi != null) {
            for (int i = 0; i < Math.min(savedEnablesHi.length, enables.length); i++) {
                enables[i] |= (savedEnablesHi[i] & 0xFFFF_FFFFL) << 32;
            }
        }
        Arrays.fill(thresholds, 0);
        int[] savedThresholds = nbt.getIntArray(NBT_THRESHOLDS);
        if (savedThresholds != null) {
            System.arraycopy(savedThresholds, 0, thresholds, 0, Math.min(savedThresholds.length, thresholds.length));
        }
        irqLevels = combineWords(nbt.getInteger(NBT_LEVELS), nbt.getInteger(NBT_LEVELS_HI));
        irqPending = combineWords(nbt.getInteger(NBT_PENDING), nbt.getInteger(NBT_PENDING_HI));
        irqClaimed = combineWords(nbt.getInteger(NBT_CLAIMED), nbt.getInteger(NBT_CLAIMED_HI));
        if (attachedCsrs != null) {
            updateCsrs(attachedCsrs);
        }
    }

    private static long combineWords(int lo, int hi) {
        return ((lo & 0xFFFF_FFFFL) | ((hi & 0xFFFF_FFFFL) << 32)) & ~1L;
    }
}
