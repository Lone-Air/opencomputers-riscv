package com.ocriscv.platform;

import java.time.Instant;

import net.minecraft.nbt.NBTTagCompound;

/**
 * Android / QEMU {@code virt} Goldfish Real-Time Clock ({@code google,goldfish-rtc}) MMIO device
 * at {@code 0x0010_1000} (4 KiB), wired to PLIC IRQ {@code 19}.
 *
 * <p>
 * Register map (32-bit little-endian):
 * <ul>
 * <li>{@code +0x00} {@code TIME_LOW} — reading latches upper 32 bits into {@code TIME_HIGH} and
 * returns lower 32 bits of current epoch nanoseconds; writing updates the low 32 bits via
 * {@code timeOffsetNanos}.</li>
 * <li>{@code +0x04} {@code TIME_HIGH} — reading returns the latched upper 32 bits; writing updates
 * the upper 32 bits via {@code timeOffsetNanos}.</li>
 * <li>{@code +0x08} {@code ALARM_LOW} — low 32 bits of alarm timestamp; writing arms the alarm.</li>
 * <li>{@code +0x0C} {@code ALARM_HIGH} — high 32 bits of alarm timestamp.</li>
 * <li>{@code +0x10} {@code IRQ_ENABLED} — bit 0 enables PLIC IRQ assertion when alarm fires.</li>
 * <li>{@code +0x14} {@code CLEAR_ALARM} — disarms any active alarm.</li>
 * <li>{@code +0x18} {@code ALARM_STATUS} — bit 0 indicates whether an alarm is currently armed.</li>
 * <li>{@code +0x1C} {@code CLEAR_INTERRUPT} — clears latched alarm interrupt pending state.</li>
 * </ul>
 */
public final class GoldfishRtcDevice implements MmioDevice {

    public static final long BASE_ADDR = 0x0010_1000L;
    public static final long SIZE = 0x1000L;
    public static final int IRQ_NUM = 19;

    public static final long REG_TIME_LOW = 0x00L;
    public static final long REG_TIME_HIGH = 0x04L;
    public static final long REG_ALARM_LOW = 0x08L;
    public static final long REG_ALARM_HIGH = 0x0CL;
    public static final long REG_IRQ_ENABLED = 0x10L;
    public static final long REG_CLEAR_ALARM = 0x14L;
    public static final long REG_ALARM_STATUS = 0x18L;
    public static final long REG_CLEAR_INTERRUPT = 0x1CL;

    private static final String NBT_TIME_OFFSET = "rtcTimeOffsetNanos";
    private static final String NBT_LATCHED_HIGH = "rtcLatchedTimeHigh";
    private static final String NBT_ALARM_NEXT = "rtcAlarmNextNanos";
    private static final String NBT_ALARM_RUNNING = "rtcAlarmRunning";
    private static final String NBT_IRQ_ENABLED = "rtcIrqEnabled";
    private static final String NBT_IRQ_PENDING = "rtcIrqPending";

    /** Wall-clock nanosecond source (injectable for deterministic unit testing). */
    public interface NanoClock {

        long currentEpochNanos();
    }

    private static final NanoClock SYSTEM_CLOCK = new NanoClock() {

        @Override
        public long currentEpochNanos() {
            Instant now = Instant.now();
            return now.getEpochSecond() * 1_000_000_000L + (long) now.getNano();
        }
    };

    private final PlicDevice plic;
    private volatile NanoClock clock;

    private long timeOffsetNanos;
    private int latchedTimeHigh;
    private long alarmNextNanos;
    private boolean alarmRunning;
    private boolean irqEnabled;
    private boolean irqPending;

    public GoldfishRtcDevice() {
        this(null, SYSTEM_CLOCK);
    }

    public GoldfishRtcDevice(PlicDevice plic) {
        this(plic, SYSTEM_CLOCK);
    }

    public GoldfishRtcDevice(PlicDevice plic, NanoClock clock) {
        this.plic = plic;
        this.clock = clock != null ? clock : SYSTEM_CLOCK;
    }

    public void setClockForTest(NanoClock clock) {
        this.clock = clock != null ? clock : SYSTEM_CLOCK;
    }

    @Override
    public long getBaseAddress() {
        return BASE_ADDR;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    public synchronized long getCurrentTimeNanos() {
        return clock.currentEpochNanos() + timeOffsetNanos;
    }

    public synchronized long getTimeOffsetNanos() {
        return timeOffsetNanos;
    }

    public synchronized boolean isAlarmRunning() {
        return alarmRunning;
    }

    public synchronized boolean isIrqEnabled() {
        return irqEnabled;
    }

    public synchronized boolean isIrqPending() {
        return irqPending;
    }

    /** Polls the wall clock and raises PLIC IRQ {@value #IRQ_NUM} if an armed alarm has expired. */
    public synchronized void tick() {
        if (alarmRunning && getCurrentTimeNanos() >= alarmNextNanos) {
            alarmRunning = false;
            irqPending = true;
            updateIrqLocked();
        }
    }

    private void updateIrqLocked() {
        if (plic != null) {
            plic.setIrqLevel(IRQ_NUM, irqEnabled && irqPending);
        }
    }

    // -------------------------------------------------------------------------
    // MmioDevice Reads & Writes
    // -------------------------------------------------------------------------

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
        tick();
        if (offset == REG_TIME_LOW) {
            long now = getCurrentTimeNanos();
            latchedTimeHigh = (int) (now >>> 32);
            return (int) now;
        }
        if (offset == REG_TIME_HIGH) {
            return latchedTimeHigh;
        }
        if (offset == REG_ALARM_LOW) {
            return (int) alarmNextNanos;
        }
        if (offset == REG_ALARM_HIGH) {
            return (int) (alarmNextNanos >>> 32);
        }
        if (offset == REG_IRQ_ENABLED) {
            return irqEnabled ? 1 : 0;
        }
        if (offset == REG_ALARM_STATUS) {
            return alarmRunning ? 1 : 0;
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
        int merged = (peekRegWordLocked(aligned) & mask) | ((value & 0xFF) << shift);
        write32(aligned, merged);
    }

    @Override
    public synchronized void write16(long offset, int value) {
        long aligned = offset & ~3L;
        int shift = (int) ((offset & 2L) * 8L);
        int mask = ~(0xFFFF << shift);
        int merged = (peekRegWordLocked(aligned) & mask) | ((value & 0xFFFF) << shift);
        write32(aligned, merged);
    }

    private int peekRegWordLocked(long alignedOffset) {
        if (alignedOffset == REG_TIME_LOW) {
            return (int) getCurrentTimeNanos();
        }
        if (alignedOffset == REG_TIME_HIGH) {
            return (int) (getCurrentTimeNanos() >>> 32);
        }
        if (alignedOffset == REG_ALARM_LOW) {
            return (int) alarmNextNanos;
        }
        if (alignedOffset == REG_ALARM_HIGH) {
            return (int) (alarmNextNanos >>> 32);
        }
        if (alignedOffset == REG_IRQ_ENABLED) {
            return irqEnabled ? 1 : 0;
        }
        return 0;
    }

    @Override
    public synchronized void write32(long offset, int value) {
        if (offset == REG_TIME_LOW) {
            long base = clock.currentEpochNanos();
            long cur = base + timeOffsetNanos;
            long updated = (cur & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            timeOffsetNanos = updated - base;
            tick();
            return;
        }
        if (offset == REG_TIME_HIGH) {
            long base = clock.currentEpochNanos();
            long cur = base + timeOffsetNanos;
            long updated = (cur & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            timeOffsetNanos = updated - base;
            tick();
            return;
        }
        if (offset == REG_ALARM_LOW) {
            alarmNextNanos = (alarmNextNanos & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            alarmRunning = true;
            tick();
            return;
        }
        if (offset == REG_ALARM_HIGH) {
            alarmNextNanos = (alarmNextNanos & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            return;
        }
        if (offset == REG_IRQ_ENABLED) {
            irqEnabled = (value & 1) != 0;
            tick();
            updateIrqLocked();
            return;
        }
        if (offset == REG_CLEAR_ALARM) {
            alarmRunning = false;
            return;
        }
        if (offset == REG_CLEAR_INTERRUPT) {
            irqPending = false;
            updateIrqLocked();
        }
    }

    @Override
    public synchronized void write64(long offset, long value) {
        if (offset == REG_ALARM_LOW) {
            // Write high first, then low so alarm arms once with the complete 64-bit timestamp.
            write32(REG_ALARM_HIGH, (int) (value >>> 32));
            write32(REG_ALARM_LOW, (int) value);
            return;
        }
        write32(offset, (int) value);
        write32(offset + 4L, (int) (value >>> 32));
    }

    // -------------------------------------------------------------------------
    // Reset & NBT Persistence
    // -------------------------------------------------------------------------

    @Override
    public synchronized void reset() {
        timeOffsetNanos = 0L;
        latchedTimeHigh = 0;
        alarmNextNanos = 0L;
        alarmRunning = false;
        irqEnabled = false;
        irqPending = false;
        updateIrqLocked();
    }

    /** Convenience helper returning a fresh NBT compound populated with RTC state. */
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
        nbt.setLong(NBT_TIME_OFFSET, timeOffsetNanos);
        nbt.setInteger(NBT_LATCHED_HIGH, latchedTimeHigh);
        nbt.setLong(NBT_ALARM_NEXT, alarmNextNanos);
        nbt.setBoolean(NBT_ALARM_RUNNING, alarmRunning);
        nbt.setBoolean(NBT_IRQ_ENABLED, irqEnabled);
        nbt.setBoolean(NBT_IRQ_PENDING, irqPending);
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        timeOffsetNanos = nbt.getLong(NBT_TIME_OFFSET);
        latchedTimeHigh = nbt.getInteger(NBT_LATCHED_HIGH);
        alarmNextNanos = nbt.getLong(NBT_ALARM_NEXT);
        alarmRunning = nbt.getBoolean(NBT_ALARM_RUNNING);
        irqEnabled = nbt.getBoolean(NBT_IRQ_ENABLED);
        irqPending = nbt.getBoolean(NBT_IRQ_PENDING);
        updateIrqLocked();
    }
}
