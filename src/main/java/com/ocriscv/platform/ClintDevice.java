package com.ocriscv.platform;

import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.cpu.CsrFile;

/**
 * SiFive Core Local Interruptor (CLINT) compatible with QEMU {@code virt} for 1..8 symmetric harts.
 *
 * <p>
 * Drives both M-mode timer/software interrupts ({@code mtimecmp[h] -> MTIP}, {@code msip[h] -> MSIP})
 * for firmware/OpenSBI boots and S-mode Host SBI timer/IPI interrupts ({@code stimecmp[h] -> STIP},
 * {@code sbiIpiPending[h] -> SSIP}) for direct Supervisor-mode Linux / EDK II boots.
 */
public final class ClintDevice implements MmioDevice {

    public static final long BASE_ADDR = 0x0200_0000L;
    public static final long SIZE = 0x10000L;
    public static final int MAX_HARTS = 8;
    public static final long TIMEBASE_HZ = 10_000_000L;
    public static final long NANOS_PER_TICK = 1_000_000_000L / TIMEBASE_HZ;
    private static final long MAX_WALL_STEP_NANOS = 1_000_000_000L;
    private static final long MAX_WALL_DEBT_TICKS = 500_000L;

    public static final long MSIP_OFFSET = 0x0000L;
    public static final long MTIMECMP_OFFSET = 0x4000L;
    public static final long MTIME_OFFSET = 0xBFF8L;

    private static final String NBT_MSIP = "clintMsip";
    private static final String NBT_MTIMECMP = "clintMtimecmp";
    private static final String NBT_MTIME = "clintMtime";
    private static final String NBT_STIMECMP = "clintStimecmp";
    private static final String NBT_SBI_TIMER_ARMED = "clintSbiTimerArmed";
    private static final String NBT_SBI_IPI = "clintSbiIpi";
    private static final String NBT_NUM_HARTS = "clintNumHarts";
    private static final String NBT_MSIP_ARR = "clintMsips";
    private static final String NBT_MTIMECMP_PREFIX = "clintMtimecmp_";
    private static final String NBT_STIMECMP_PREFIX = "clintStimecmp_";
    private static final String NBT_SBI_TIMER_ARMED_ARR = "clintSbiTimerArmedArr";
    private static final String NBT_SBI_IPI_ARR = "clintSbiIpiArr";

    /** Optional callback notified whenever a hart's CLINT interrupt lines change. */
    public interface HartWakeListener {

        void onHartIrq(int hartId, long setMipBits, long clearMipBits);
    }

    /** Optional live 10 MHz wall-clock provider backed by the shared native machine anchor. */
    public interface LiveClockProvider {

        long getLiveMtime();
    }

    private final int numHarts;
    private final int[] msip;
    private final long[] mtimecmp;
    private final long[] stimecmp;
    private final boolean[] sbiTimerArmed;
    private final boolean[] sbiIpiPending;
    private final CsrFile[] attachedCsrs;

    private volatile long mtime;
    private long lastWallClockNanos = Long.MIN_VALUE;
    private long wallRemainderNanos;
    private long wallDebtTicks;

    private volatile HartWakeListener wakeListener;
    private volatile LiveClockProvider liveClockProvider;

    public ClintDevice() {
        this(1);
    }

    public ClintDevice(int numHarts) {
        this.numHarts = Math.max(1, Math.min(MAX_HARTS, numHarts));
        this.msip = new int[this.numHarts];
        this.mtimecmp = new long[this.numHarts];
        this.stimecmp = new long[this.numHarts];
        this.sbiTimerArmed = new boolean[this.numHarts];
        this.sbiIpiPending = new boolean[this.numHarts];
        this.attachedCsrs = new CsrFile[this.numHarts];
        Arrays.fill(this.mtimecmp, -1L);
        Arrays.fill(this.stimecmp, -1L);
    }

    public int getNumHarts() {
        return numHarts;
    }

    public void setHartWakeListener(HartWakeListener listener) {
        this.wakeListener = listener;
    }

    public void setLiveClockProvider(LiveClockProvider provider) {
        this.liveClockProvider = provider;
    }

    @Override
    public long getBaseAddress() {
        return BASE_ADDR;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    private boolean isValidHart(int hartId) {
        return hartId >= 0 && hartId < numHarts;
    }

    private long refreshMtimeLocked() {
        LiveClockProvider provider = this.liveClockProvider;
        if (provider != null) {
            long live = provider.getLiveMtime();
            if (live >= 0L && Long.compareUnsigned(live, mtime) > 0) {
                mtime = live;
            }
        }
        return mtime;
    }

    public synchronized void attachCsrs(CsrFile csrs) {
        attachHartCsrs(0, csrs);
    }

    public synchronized void attachHartCsrs(int hartId, CsrFile csrs) {
        if (!isValidHart(hartId)) {
            return;
        }
        attachedCsrs[hartId] = csrs;
        if (csrs != null) {
            syncHartCsrsLocked(hartId, csrs, false);
        }
    }

    public synchronized long getMtime() {
        return refreshMtimeLocked();
    }

    public synchronized long getMtimecmp() {
        return mtimecmp[0];
    }

    public synchronized long getMtimecmp(int hartId) {
        return isValidHart(hartId) ? mtimecmp[hartId] : -1L;
    }

    public synchronized long getStimecmp() {
        return stimecmp[0];
    }

    public synchronized long getStimecmp(int hartId) {
        return isValidHart(hartId) ? stimecmp[hartId] : -1L;
    }

    public synchronized boolean isSbiTimerArmed() {
        return sbiTimerArmed[0];
    }

    public synchronized boolean isSbiTimerArmed(int hartId) {
        return isValidHart(hartId) && sbiTimerArmed[hartId];
    }

    public synchronized int getMsip() {
        return msip[0];
    }

    public synchronized int getMsip(int hartId) {
        return isValidHart(hartId) ? msip[hartId] : 0;
    }

    public synchronized boolean isSbiIpiPending() {
        return sbiIpiPending[0];
    }

    public synchronized boolean isSbiIpiPending(int hartId) {
        return isValidHart(hartId) && sbiIpiPending[hartId];
    }

    /**
     * Monotonically raises {@code mtime} to at least {@code newMtime} without clobbering
     * concurrent CSR state.
     */
    public synchronized void syncMtimeFloor(long newMtime) {
        if (Long.compareUnsigned(newMtime, mtime) > 0) {
            mtime = newMtime;
        }
    }

    /**
     * Computes exact nanoseconds until the next armed timer deadline ({@code mtimecmp} or
     * {@code stimecmp}) for {@code hartId}, returning {@code 0} if an interrupt is already due
     * and clamping to {@code maxNanos} otherwise.
     */
    public synchronized long nextDeadlineNanos(int hartId, long maxNanos) {
        if (maxNanos <= 0L || !isValidHart(hartId)) {
            return 0L;
        }
        if ((msip[hartId] & 1) != 0 || sbiIpiPending[hartId]) {
            return 0L;
        }
        long now = refreshMtimeLocked();
        long minTicks = Long.MAX_VALUE;
        long mcmp = mtimecmp[hartId];
        if (Long.compareUnsigned(now, mcmp) >= 0) {
            return 0L;
        }
        long mDelta = mcmp - now;
        if (mDelta > 0L && mDelta < minTicks) {
            minTicks = mDelta;
        }
        if (sbiTimerArmed[hartId]) {
            long scmp = stimecmp[hartId];
            if (Long.compareUnsigned(now, scmp) >= 0) {
                return 0L;
            }
            long sDelta = scmp - now;
            if (sDelta > 0L && sDelta < minTicks) {
                minTicks = sDelta;
            }
        }
        if (minTicks == Long.MAX_VALUE) {
            return maxNanos;
        }
        long maxTicks = maxNanos / NANOS_PER_TICK;
        if (minTicks >= maxTicks) {
            return maxNanos;
        }
        return minTicks * NANOS_PER_TICK;
    }

    /**
     * Refreshes {@code mtime} from the live clock provider and pushes current CLINT timer/software
     * IRQ bits for {@code hartId} to its CSRs and wake listener.
     */
    public synchronized void refreshHartIrqs(int hartId) {
        if (!isValidHart(hartId)) {
            return;
        }
        refreshMtimeLocked();
        syncHartCsrsLocked(hartId, attachedCsrs[hartId], true);
    }

    /**
     * Advances {@code mtime} by {@code deltaTicks} and synchronizes CSR time and timer/software
     * interrupt pending bits for hart 0 (and all other attached harts).
     */
    public synchronized void tick(long deltaTicks, CsrFile csrs) {
        tickHart(0, deltaTicks, csrs);
    }

    public synchronized void tickHart(int hartId, long deltaTicks, CsrFile csrs) {
        if (deltaTicks > 0L) {
            mtime += deltaTicks;
        }
        if (isValidHart(hartId) && csrs != null) {
            attachedCsrs[hartId] = csrs;
        }
        if (deltaTicks > 0L) {
            for (int h = 0; h < numHarts; h++) {
                CsrFile target = (h == hartId && csrs != null) ? csrs : attachedCsrs[h];
                syncHartCsrsLocked(h, target, false);
            }
        } else if (isValidHart(hartId)) {
            syncHartCsrsLocked(hartId, csrs != null ? csrs : attachedCsrs[hartId], false);
        }
    }

    /**
     * Resets the monotonic wall-clock anchor used by {@link #advanceFromWallClock} and
     * {@link #reconcileWallClock}.
     */
    public synchronized void resetWallClock() {
        resetWallClock(Long.MIN_VALUE);
    }

    public synchronized void resetWallClock(long anchorNanos) {
        this.lastWallClockNanos = anchorNanos;
        this.wallRemainderNanos = 0L;
        this.wallDebtTicks = 0L;
    }

    /**
     * Advances {@code mtime} at 10 MHz from monotonic elapsed wall-clock time, enforcing an optional
     * minimal monotonic floor so rapid deterministic test loops continue progressing.
     */
    public synchronized long advanceFromWallClock(long nowNanos, long minTicks, CsrFile csrs) {
        return reconcileWallClock(nowNanos, 0L, minTicks, csrs);
    }

    /**
     * Reconciles {@code mtime} with monotonic 10 MHz wall-clock time after a chunk that may have
     * already applied {@code alreadyAppliedTicks} instruction-driven ticks. Ensures {@code mtime}
     * never goes backward, stays locked to 10 MHz independent of instruction slice budgets, and
     * advances by at least {@code minTotalTicks} across the chunk.
     */
    public synchronized long reconcileWallClock(long nowNanos, long alreadyAppliedTicks, long minTotalTicks,
        CsrFile csrs) {
        LiveClockProvider lcp = this.liveClockProvider;
        if (lcp != null) {
            long live = lcp.getLiveMtime();
            if (live >= 0L) {
                long prev = this.mtime;
                if (Long.compareUnsigned(live, prev) > 0) {
                    this.mtime = live;
                }
                this.lastWallClockNanos = nowNanos;
                for (int h = 0; h < numHarts; h++) {
                    CsrFile target = (h == 0 && csrs != null) ? csrs : attachedCsrs[h];
                    syncHartCsrsLocked(h, target, false);
                }
                long advanced = this.mtime - prev;
                return advanced > 0L ? advanced : 0L;
            }
        }
        long applied = Math.max(0L, alreadyAppliedTicks);
        long floor = Math.max(0L, minTotalTicks);

        if (lastWallClockNanos == Long.MIN_VALUE) {
            lastWallClockNanos = nowNanos;
            wallRemainderNanos = 0L;
            wallDebtTicks = 0L;
            long extra = Math.max(0L, floor - applied);
            tick(extra, csrs);
            return applied + extra;
        }

        long deltaNanos = nowNanos - lastWallClockNanos;
        lastWallClockNanos = nowNanos;
        if (deltaNanos < 0L) {
            deltaNanos = 0L;
        } else if (deltaNanos > MAX_WALL_STEP_NANOS) {
            deltaNanos = MAX_WALL_STEP_NANOS;
        }

        long totalNanos = wallRemainderNanos + deltaNanos;
        long wallTicks = totalNanos / NANOS_PER_TICK;
        wallRemainderNanos = totalNanos % NANOS_PER_TICK;

        if (wallDebtTicks > 0L) {
            long paid = Math.min(wallDebtTicks, wallTicks);
            wallDebtTicks -= paid;
            wallTicks -= paid;
        }

        long extra = 0L;
        if (wallTicks >= applied) {
            extra = wallTicks - applied;
            if (applied + extra < floor) {
                long boost = floor - (applied + extra);
                extra += boost;
                wallDebtTicks = Math.min(MAX_WALL_DEBT_TICKS, wallDebtTicks + boost);
            }
        } else {
            long overshoot = applied - wallTicks;
            wallDebtTicks = Math.min(MAX_WALL_DEBT_TICKS, wallDebtTicks + overshoot);
            if (applied < floor) {
                long boost = floor - applied;
                extra = boost;
                wallDebtTicks = Math.min(MAX_WALL_DEBT_TICKS, wallDebtTicks + boost);
            }
        }

        tick(extra, csrs);
        return applied + extra;
    }

    /**
     * Programs the Host SBI S-mode timer target ({@code sbi_set_timer}) for hart 0. Clears
     * {@code STIP} immediately unless {@code mtime >= stimecmp} (unsigned).
     */
    public synchronized void setSbiTimer(long stimecmpValue, CsrFile csrs) {
        setSbiTimer(0, stimecmpValue, csrs);
    }

    public synchronized void setSbiTimer(int hartId, long stimecmpValue, CsrFile csrs) {
        if (!isValidHart(hartId)) {
            return;
        }
        long now = refreshMtimeLocked();
        this.stimecmp[hartId] = stimecmpValue;
        this.sbiTimerArmed[hartId] = true;
        if (csrs != null) {
            attachedCsrs[hartId] = csrs;
        }
        CsrFile target = csrs != null ? csrs : attachedCsrs[hartId];
        boolean fired = Long.compareUnsigned(now, stimecmpValue) >= 0;
        if (target != null) {
            if (fired) {
                target.setMipBits(CsrFile.MIP_STIP);
            } else {
                target.clearMipBits(CsrFile.MIP_STIP);
            }
        }
        HartWakeListener listener = this.wakeListener;
        if (listener != null) {
            listener.onHartIrq(hartId, fired ? CsrFile.MIP_STIP : 0L, fired ? 0L : CsrFile.MIP_STIP);
        }
    }

    public synchronized void setMsip(int val, CsrFile csrs) {
        setMsip(0, val, csrs);
    }

    public synchronized void setMsip(int hartId, int val, CsrFile csrs) {
        if (!isValidHart(hartId)) {
            return;
        }
        int masked = val & 1;
        this.msip[hartId] = masked;
        if (csrs != null) {
            attachedCsrs[hartId] = csrs;
        }
        CsrFile target = csrs != null ? csrs : attachedCsrs[hartId];
        if (target != null) {
            if (masked != 0) {
                target.setMipBits(CsrFile.MIP_MSIP);
            } else {
                target.clearMipBits(CsrFile.MIP_MSIP);
            }
        }
        HartWakeListener listener = this.wakeListener;
        if (listener != null) {
            listener.onHartIrq(hartId, masked != 0 ? CsrFile.MIP_MSIP : 0L, masked != 0 ? 0L : CsrFile.MIP_MSIP);
        }
    }

    public synchronized void setSbiIpi(boolean pending, CsrFile csrs) {
        setSbiIpi(0, pending, csrs);
    }

    public synchronized void setSbiIpi(int hartId, boolean pending, CsrFile csrs) {
        if (!isValidHart(hartId)) {
            return;
        }
        this.sbiIpiPending[hartId] = pending;
        if (csrs != null) {
            attachedCsrs[hartId] = csrs;
        }
        CsrFile target = csrs != null ? csrs : attachedCsrs[hartId];
        if (target != null) {
            if (pending) {
                target.setMipBits(CsrFile.MIP_SSIP);
            } else {
                target.clearMipBits(CsrFile.MIP_SSIP);
            }
        }
        HartWakeListener listener = this.wakeListener;
        if (listener != null) {
            listener.onHartIrq(hartId, pending ? CsrFile.MIP_SSIP : 0L, pending ? 0L : CsrFile.MIP_SSIP);
        }
    }

    private void syncHartCsrsLocked(int hartId, CsrFile csrs, boolean notifyWake) {
        long now = mtime;
        long setBits = 0L;
        long clearBits = 0L;
        if ((msip[hartId] & 1) != 0) {
            setBits |= CsrFile.MIP_MSIP;
        } else {
            clearBits |= CsrFile.MIP_MSIP;
        }
        if (Long.compareUnsigned(now, mtimecmp[hartId]) >= 0) {
            setBits |= CsrFile.MIP_MTIP;
        } else {
            clearBits |= CsrFile.MIP_MTIP;
        }
        if (sbiTimerArmed[hartId]) {
            if (Long.compareUnsigned(now, stimecmp[hartId]) >= 0) {
                setBits |= CsrFile.MIP_STIP;
            } else {
                clearBits |= CsrFile.MIP_STIP;
            }
        }
        if (csrs != null) {
            csrs.setTimeValue(now);
            if (setBits != 0L) {
                csrs.setMipBits(setBits);
            }
            if (clearBits != 0L) {
                csrs.clearMipBits(clearBits);
            }
        }
        if (notifyWake) {
            HartWakeListener listener = this.wakeListener;
            if (listener != null) {
                listener.onHartIrq(hartId, setBits, clearBits);
            }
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
        if (offset >= MSIP_OFFSET && offset < MSIP_OFFSET + (long) numHarts * 4L && (offset & 3L) == 0L) {
            int hartId = (int) ((offset - MSIP_OFFSET) >>> 2);
            return msip[hartId] & 1;
        }
        if (offset >= MTIMECMP_OFFSET && offset < MTIMECMP_OFFSET + (long) numHarts * 8L && (offset & 3L) == 0L) {
            long rel = offset - MTIMECMP_OFFSET;
            int hartId = (int) (rel >>> 3);
            boolean hi = (rel & 4L) != 0L;
            return hi ? (int) (mtimecmp[hartId] >>> 32) : (int) mtimecmp[hartId];
        }
        if (offset == MTIME_OFFSET) {
            return (int) refreshMtimeLocked();
        }
        if (offset == MTIME_OFFSET + 4L) {
            return (int) (refreshMtimeLocked() >>> 32);
        }
        return 0;
    }

    @Override
    public synchronized long read64(long offset) {
        if (offset >= MSIP_OFFSET && offset < MSIP_OFFSET + (long) numHarts * 4L && (offset & 3L) == 0L) {
            int hartId = (int) ((offset - MSIP_OFFSET) >>> 2);
            return msip[hartId] & 1L;
        }
        if (offset >= MTIMECMP_OFFSET && offset < MTIMECMP_OFFSET + (long) numHarts * 8L && (offset & 7L) == 0L) {
            int hartId = (int) ((offset - MTIMECMP_OFFSET) >>> 3);
            return mtimecmp[hartId];
        }
        if (offset == MTIME_OFFSET) {
            return refreshMtimeLocked();
        }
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
        if (offset >= MSIP_OFFSET && offset < MSIP_OFFSET + (long) numHarts * 4L && (offset & 3L) == 0L) {
            int hartId = (int) ((offset - MSIP_OFFSET) >>> 2);
            msip[hartId] = value & 1;
            syncHartCsrsLocked(hartId, attachedCsrs[hartId], true);
            return;
        }
        if (offset >= MTIMECMP_OFFSET && offset < MTIMECMP_OFFSET + (long) numHarts * 8L && (offset & 3L) == 0L) {
            long rel = offset - MTIMECMP_OFFSET;
            int hartId = (int) (rel >>> 3);
            if ((rel & 4L) == 0L) {
                mtimecmp[hartId] = (mtimecmp[hartId] & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            } else {
                mtimecmp[hartId] = (mtimecmp[hartId] & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            }
            refreshMtimeLocked();
            syncHartCsrsLocked(hartId, attachedCsrs[hartId], true);
            return;
        }
        if (offset == MTIME_OFFSET) {
            mtime = (mtime & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            resetWallClock();
            for (int h = 0; h < numHarts; h++) {
                syncHartCsrsLocked(h, attachedCsrs[h], true);
            }
        } else if (offset == MTIME_OFFSET + 4L) {
            mtime = (mtime & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            resetWallClock();
            for (int h = 0; h < numHarts; h++) {
                syncHartCsrsLocked(h, attachedCsrs[h], true);
            }
        }
    }

    @Override
    public synchronized void write64(long offset, long value) {
        if (offset >= MSIP_OFFSET && offset < MSIP_OFFSET + (long) numHarts * 4L && (offset & 3L) == 0L) {
            int hartId = (int) ((offset - MSIP_OFFSET) >>> 2);
            msip[hartId] = (int) (value & 1L);
            syncHartCsrsLocked(hartId, attachedCsrs[hartId], true);
            return;
        }
        if (offset >= MTIMECMP_OFFSET && offset < MTIMECMP_OFFSET + (long) numHarts * 8L && (offset & 7L) == 0L) {
            int hartId = (int) ((offset - MTIMECMP_OFFSET) >>> 3);
            mtimecmp[hartId] = value;
            refreshMtimeLocked();
            syncHartCsrsLocked(hartId, attachedCsrs[hartId], true);
            return;
        }
        if (offset == MTIME_OFFSET) {
            mtime = value;
            resetWallClock();
            for (int h = 0; h < numHarts; h++) {
                syncHartCsrsLocked(h, attachedCsrs[h], true);
            }
        }
    }

    @Override
    public synchronized void reset() {
        Arrays.fill(msip, 0);
        Arrays.fill(mtimecmp, -1L);
        mtime = 0L;
        Arrays.fill(stimecmp, -1L);
        Arrays.fill(sbiTimerArmed, false);
        Arrays.fill(sbiIpiPending, false);
        resetWallClock();
        for (int h = 0; h < numHarts; h++) {
            if (attachedCsrs[h] != null) {
                attachedCsrs[h].setTimeValue(0L);
                attachedCsrs[h].clearMipBits(CsrFile.MIP_MSIP | CsrFile.MIP_MTIP | CsrFile.MIP_STIP | CsrFile.MIP_SSIP);
            }
        }
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        refreshMtimeLocked();
        // Legacy hart 0 keys (100% v2 snapshot compatible)
        nbt.setInteger(NBT_MSIP, msip[0]);
        nbt.setLong(NBT_MTIMECMP, mtimecmp[0]);
        nbt.setLong(NBT_MTIME, mtime);
        nbt.setLong(NBT_STIMECMP, stimecmp[0]);
        nbt.setBoolean(NBT_SBI_TIMER_ARMED, sbiTimerArmed[0]);
        nbt.setBoolean(NBT_SBI_IPI, sbiIpiPending[0]);

        if (numHarts > 1) {
            nbt.setInteger(NBT_NUM_HARTS, numHarts);
            nbt.setIntArray(NBT_MSIP_ARR, Arrays.copyOf(msip, numHarts));
            byte[] armedArr = new byte[numHarts];
            byte[] ipiArr = new byte[numHarts];
            for (int h = 0; h < numHarts; h++) {
                nbt.setLong(NBT_MTIMECMP_PREFIX + h, mtimecmp[h]);
                nbt.setLong(NBT_STIMECMP_PREFIX + h, stimecmp[h]);
                armedArr[h] = (byte) (sbiTimerArmed[h] ? 1 : 0);
                ipiArr[h] = (byte) (sbiIpiPending[h] ? 1 : 0);
            }
            nbt.setByteArray(NBT_SBI_TIMER_ARMED_ARR, armedArr);
            nbt.setByteArray(NBT_SBI_IPI_ARR, ipiArr);
        }
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        Arrays.fill(msip, 0);
        Arrays.fill(mtimecmp, -1L);
        Arrays.fill(stimecmp, -1L);
        Arrays.fill(sbiTimerArmed, false);
        Arrays.fill(sbiIpiPending, false);

        mtime = nbt.getLong(NBT_MTIME);
        msip[0] = nbt.getInteger(NBT_MSIP) & 1;
        mtimecmp[0] = nbt.hasKey(NBT_MTIMECMP) ? nbt.getLong(NBT_MTIMECMP) : -1L;
        stimecmp[0] = nbt.hasKey(NBT_STIMECMP) ? nbt.getLong(NBT_STIMECMP) : -1L;
        sbiTimerArmed[0] = nbt.getBoolean(NBT_SBI_TIMER_ARMED);
        sbiIpiPending[0] = nbt.getBoolean(NBT_SBI_IPI);

        if (nbt.hasKey(NBT_NUM_HARTS)) {
            int savedHarts = Math.max(1, Math.min(numHarts, nbt.getInteger(NBT_NUM_HARTS)));
            int[] savedMsip = nbt.getIntArray(NBT_MSIP_ARR);
            byte[] savedArmed = nbt.getByteArray(NBT_SBI_TIMER_ARMED_ARR);
            byte[] savedIpi = nbt.getByteArray(NBT_SBI_IPI_ARR);
            for (int h = 0; h < savedHarts; h++) {
                if (savedMsip != null && h < savedMsip.length) {
                    msip[h] = savedMsip[h] & 1;
                }
                if (nbt.hasKey(NBT_MTIMECMP_PREFIX + h)) {
                    mtimecmp[h] = nbt.getLong(NBT_MTIMECMP_PREFIX + h);
                }
                if (nbt.hasKey(NBT_STIMECMP_PREFIX + h)) {
                    stimecmp[h] = nbt.getLong(NBT_STIMECMP_PREFIX + h);
                }
                if (savedArmed != null && h < savedArmed.length) {
                    sbiTimerArmed[h] = savedArmed[h] != 0;
                }
                if (savedIpi != null && h < savedIpi.length) {
                    sbiIpiPending[h] = savedIpi[h] != 0;
                }
            }
        }

        resetWallClock(System.nanoTime());
        for (int h = 0; h < numHarts; h++) {
            if (attachedCsrs[h] != null) {
                syncHartCsrsLocked(h, attachedCsrs[h], false);
                if (sbiIpiPending[h]) {
                    attachedCsrs[h].setMipBits(CsrFile.MIP_SSIP);
                }
            }
        }
    }
}
