package com.ocriscv.platform;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;

import com.ocriscv.optical.DiscMediaType;

/**
 * Thread-safe optical media {@link VirtioBlockDevice.BlockBackend} supporting MMC-3/5 SCSI burning,
 * erasing, finalization, Mode Page {@code 0x05} Write Parameters, lazy host {@code .iso} creation,
 * atomic OC power gating, active burning LED signaling, and deferred server-thread NBT commits.
 *
 * <p>
 * Worker threads running {@link VirtioScsiDevice} perform disk I/O, power-ledger debits, and commit
 * queueing strictly inside this class and never touch {@code TileEntityOpticalBurner},
 * {@code ItemStack} NBT, OpenComputers network buffers, or {@code World} state.
 */
public final class OpticalScsiMediaBackend implements VirtioBlockDevice.BlockBackend {

    public static final int SECTOR_SIZE = VirtioScsiDevice.SECTOR_SIZE_OPTICAL;
    public static final int MODE_PAGE_05_LEN = 52;
    public static final double COST_PER_SECTOR_WRITE = 0.02D;
    public static final double COST_BLANK_OR_FORMAT = 100.0D;
    public static final long SCSI_BURN_IDLE_TIMEOUT_NANOS = 1_500_000_000L;

    private static final long ISO9660_PVD_OFFSET = 16L * 2048L;
    private static final int ISO9660_PVD_VOL_ID_OFF = 40;
    private static final int ISO9660_PVD_VOL_ID_LEN = 32;

    /** Outcome of atomic OC power &amp; GUI-busy gating before a SCSI write/blank/format operation. */
    public enum PowerCheckResult {
        OK,
        NO_POWER,
        GUI_BUSY
    }

    /** Immutable server-thread NBT/archive commit produced by SCSI sync/close/blank/format. */
    public static final class PendingOpticalCommit {

        public final String discUuid;
        public final boolean erased;
        public final long writtenBytes;
        public final boolean finalized;
        public final String extractedLabel;

        public PendingOpticalCommit(String discUuid, boolean erased, long writtenBytes, boolean finalized,
            String extractedLabel) {
            this.discUuid = discUuid;
            this.erased = erased;
            this.writtenBytes = Math.max(0L, writtenBytes);
            this.finalized = finalized;
            this.extractedLabel = extractedLabel;
        }
    }

    private final DiscMediaType mediaType;
    private final String discUuid;
    private final boolean burnerCapable;
    private final long capacityBytes;
    private final File burnedIsoFile;

    private File readOnlyIsoFile;
    private boolean serverIsoBacked;
    private long writtenBytes;
    private boolean blank;
    private boolean finalized;
    private boolean sessionOpen;
    private boolean cueSheetActive;
    private boolean formatted;
    private long nextWritableLba;
    private long reservedBlocks;
    private final byte[] writeParamsPage = createDefaultWriteParametersPage();
    private boolean testWrite;
    private boolean dirtySinceLastParamChange;

    private RandomAccessFile raf;
    private boolean rafWritable;
    private boolean closed;

    // Power ledger & GUI-busy mirror (updated by server thread, debited atomically by VM worker thread).
    private final Object powerLock = new Object();
    private boolean powerGatingEnabled;
    private double cachedEnergyAvailable;
    private double pendingEnergyDrain;
    private volatile boolean guiBurnBusy;

    // Active SCSI burning LED indicator (updated by worker, read by server thread).
    private volatile boolean scsiBurnActive;
    private volatile long lastScsiActivityNanos;

    // Deferred NBT / remount commits drained strictly on the server thread.
    private final Object commitLock = new Object();
    private final Deque<PendingOpticalCommit> pendingCommits = new ArrayDeque<PendingOpticalCommit>();
    private volatile Runnable onServerSyncNeeded;

    private OpticalScsiMediaBackend(DiscMediaType mediaType, String discUuid, boolean burnerCapable, long capacityBytes,
        File readOnlyIsoFile, File burnedIsoFile, boolean serverIsoBacked, long writtenBytes, boolean blank,
        boolean finalized, boolean powerGatingEnabled, double initialEnergy, boolean initialGuiBusy) {
        this.mediaType = mediaType != null ? mediaType : DiscMediaType.CDROM;
        this.discUuid = discUuid;
        this.burnerCapable = burnerCapable;
        this.capacityBytes = Math.max(0L, capacityBytes);
        this.readOnlyIsoFile = readOnlyIsoFile;
        this.burnedIsoFile = burnedIsoFile;
        this.serverIsoBacked = serverIsoBacked;
        this.writtenBytes = blank ? 0L : Math.max(0L, writtenBytes);
        this.blank = blank || this.writtenBytes == 0L;
        this.finalized = finalized || this.mediaType.isAlwaysReadOnly();
        this.sessionOpen = false;
        this.cueSheetActive = false;
        this.formatted = false;
        this.nextWritableLba = this.blank ? 0L : ((this.writtenBytes + (SECTOR_SIZE - 1L)) / (long) SECTOR_SIZE);
        this.reservedBlocks = 0L;
        this.powerGatingEnabled = powerGatingEnabled;
        this.cachedEnergyAvailable = Math.max(0.0D, initialEnergy);
        this.pendingEnergyDrain = 0.0D;
        this.guiBurnBusy = initialGuiBusy;
    }

    /** Creates a strictly read-only optical media backend for {@code TileEntityOpticalDrive}. */
    public static OpticalScsiMediaBackend forReadOnlyDrive(DiscMediaType mediaType, String discUuid, File isoFile,
        long capacityBytes, boolean finalized) {
        DiscMediaType safeType = mediaType != null ? mediaType : DiscMediaType.CDROM;
        long fileLen = (isoFile != null && isoFile.isFile()) ? isoFile.length() : 0L;
        long cap = Math.max(capacityBytes, Math.max(fileLen, safeType.getDefaultCapacity()));
        return new OpticalScsiMediaBackend(
            safeType,
            discUuid,
            false,
            cap,
            isoFile,
            null,
            true,
            fileLen,
            fileLen == 0L,
            finalized || safeType.isAlwaysReadOnly(),
            false,
            0.0D,
            false);
    }

    /**
     * Creates an optical media backend attached to {@code TileEntityOpticalBurner}, supporting blank
     * discs (0 disk bytes until first real write), previously burned world-persisted ISOs, server ISOs,
     * and read-only ROM / finalized discs.
     *
     * <p>
     * {@code burnedIsoFile} is treated as existing written data <em>only</em> when {@code hasBurnedIso}
     * is {@code true} so stale/abandoned or Windows-handle-locked erased files can never resurrect as
     * non-blank media.
     */
    public static OpticalScsiMediaBackend forBurnerDisc(DiscMediaType mediaType, String discUuid, long capacityBytes,
        File serverIsoFile, File burnedIsoFile, boolean hasBurnedIso, boolean initialFinalized,
        boolean powerGatingEnabled, double initialEnergy, boolean initialGuiBusy) {
        DiscMediaType safeType = mediaType != null ? mediaType : DiscMediaType.CDR;
        long cap = capacityBytes > 0L ? capacityBytes : safeType.getDefaultCapacity();

        if (serverIsoFile != null && serverIsoFile.isFile()) {
            long len = serverIsoFile.length();
            return new OpticalScsiMediaBackend(
                safeType,
                discUuid,
                true,
                Math.max(cap, len),
                serverIsoFile,
                burnedIsoFile,
                true,
                len,
                len == 0L,
                initialFinalized || safeType.isAlwaysReadOnly(),
                powerGatingEnabled,
                initialEnergy,
                initialGuiBusy);
        }

        if (hasBurnedIso && burnedIsoFile != null && burnedIsoFile.isFile() && burnedIsoFile.length() > 0L) {
            long len = burnedIsoFile.length();
            return new OpticalScsiMediaBackend(
                safeType,
                discUuid,
                true,
                Math.max(cap, len),
                null,
                burnedIsoFile,
                false,
                len,
                false,
                initialFinalized || safeType.isAlwaysReadOnly(),
                powerGatingEnabled,
                initialEnergy,
                initialGuiBusy);
        }

        return new OpticalScsiMediaBackend(
            safeType,
            discUuid,
            true,
            cap,
            null,
            burnedIsoFile,
            false,
            0L,
            true,
            initialFinalized || safeType.isAlwaysReadOnly(),
            powerGatingEnabled,
            initialEnergy,
            initialGuiBusy);
    }

    public static byte[] createDefaultWriteParametersPage() {
        byte[] p = new byte[MODE_PAGE_05_LEN];
        p[0] = 0x05; // Page code 0x05 (Write Parameters), PS=0
        p[1] = 0x32; // Page length = 50 (total 52 bytes)
        p[2] = 0x01; // Write Type = 1 (TAO), Test Write = 0
        p[3] = 0x04; // Track Mode = 4 (Data track, uninterrupted)
        p[4] = 0x08; // Data Block Type = 8 (Mode 1, 2048B ISO 9660)
        p[8] = 0x00; // Session Format = CD-DA / CD-ROM
        p[10] = 0x00;
        p[11] = 0x00;
        p[12] = 0x00;
        p[13] = 16; // Packet size = 16 sectors
        p[14] = 0x00;
        p[15] = (byte) 150; // Audio pause length = 150 blocks
        return p;
    }

    public static byte[] createChangeableWriteParametersPage() {
        byte[] p = new byte[MODE_PAGE_05_LEN];
        p[0] = 0x05;
        p[1] = 0x32;
        p[2] = 0x7F; // BUFE, LS_V, Test Write, Write Type
        p[3] = (byte) 0xFF; // Multi-session, FP, Copy, Track Mode
        p[4] = 0x0F; // Data Block Type
        p[5] = (byte) 0xFF; // Link Size
        p[7] = 0x3F; // Host Application Code
        p[8] = (byte) 0xFF; // Session Format
        p[10] = (byte) 0xFF;
        p[11] = (byte) 0xFF;
        p[12] = (byte) 0xFF;
        p[13] = (byte) 0xFF;
        p[14] = (byte) 0xFF;
        p[15] = (byte) 0xFF;
        return p;
    }

    public void setOnServerSyncNeeded(Runnable callback) {
        this.onServerSyncNeeded = callback;
    }

    private void notifyServerSyncNeeded() {
        Runnable cb = this.onServerSyncNeeded;
        if (cb != null) {
            cb.run();
        }
    }

    // -------------------------------------------------------------------------
    // Media State & MMC-3/5 Metadata Accessors
    // -------------------------------------------------------------------------

    public DiscMediaType getMediaType() {
        return mediaType;
    }

    public String getDiscUuid() {
        return discUuid;
    }

    public boolean isBurnerCapable() {
        return burnerCapable;
    }

    public long getCapacityBytes() {
        return capacityBytes;
    }

    public long getCapacityBlocks() {
        return capacityBytes / (long) SECTOR_SIZE;
    }

    public synchronized long getWrittenBytes() {
        return blank ? 0L : writtenBytes;
    }

    public synchronized long getWrittenBlocks() {
        if (blank || writtenBytes <= 0L) {
            return 0L;
        }
        return (writtenBytes + (long) (SECTOR_SIZE - 1)) / (long) SECTOR_SIZE;
    }

    public synchronized boolean isBlank() {
        return blank;
    }

    public synchronized boolean isFinalized() {
        return finalized;
    }

    public synchronized boolean isSessionOpen() {
        return sessionOpen;
    }

    public synchronized boolean isCueSheetActive() {
        return cueSheetActive;
    }

    public synchronized void setCueSheetActive(boolean active) {
        this.cueSheetActive = active;
    }

    public synchronized boolean isFormatted() {
        return formatted;
    }

    public synchronized void setFormatted(boolean formatted) {
        this.formatted = formatted;
    }

    public synchronized boolean isDaoWriteMode() {
        return (writeParamsPage[2] & 0x0F) == 2;
    }

    public boolean isErasable() {
        return burnerCapable && mediaType.isErasable() && !mediaType.isAlwaysReadOnly();
    }

    public synchronized boolean isServerIsoBacked() {
        return serverIsoBacked;
    }

    public synchronized long getNextWritableLba() {
        return nextWritableLba;
    }

    public synchronized long getReservedBlocks() {
        return reservedBlocks;
    }

    public synchronized void setReservedBlocks(long blocks) {
        this.reservedBlocks = Math.max(0L, blocks);
    }

    public synchronized boolean isTestWrite() {
        return testWrite;
    }

    public synchronized byte[] getWriteParametersPageCopy() {
        return Arrays.copyOf(writeParamsPage, writeParamsPage.length);
    }

    public synchronized void setWriteParametersPage(byte[] page) {
        if (page == null || page.length < 3) {
            return;
        }
        int copyLen = Math.min(page.length, MODE_PAGE_05_LEN);
        System.arraycopy(page, 0, writeParamsPage, 0, copyLen);
        writeParamsPage[0] = 0x05;
        writeParamsPage[1] = 0x32;
        this.testWrite = (writeParamsPage[2] & 0x10) != 0;
    }

    public synchronized File getActiveBackingFile() {
        return serverIsoBacked ? readOnlyIsoFile : burnedIsoFile;
    }

    public File getBurnedIsoFile() {
        return burnedIsoFile;
    }

    /** Returns the MMC-3/5 profile code for this media type (using BD-ROM/BD-R/BD-RE for 8.5 GB EVD). */
    public int getMmcProfileCode(boolean forBurnerTarget) {
        if (!forBurnerTarget) {
            switch (mediaType) {
                case DVDROM:
                case DVDR:
                case DVDRW:
                    return 0x0010; // DVD-ROM
                case EVDROM:
                case EVDR:
                case EVDRW:
                    return 0x0040; // BD-ROM
                default:
                    return 0x0008; // CD-ROM
            }
        }
        switch (mediaType) {
            case CDR:
                return 0x0009;
            case CDRW:
                return 0x000A;
            case DVDROM:
                return 0x0010;
            case DVDR:
                return 0x0011;
            case DVDRW:
                return 0x0014;
            case EVDROM:
                return 0x0040;
            case EVDR:
                return 0x0041;
            case EVDRW:
                return 0x0043;
            default:
                return 0x0008;
        }
    }

    // -------------------------------------------------------------------------
    // Thread-Safe Power Ledger, GUI Busy Flag, LED & Commit Queue
    // -------------------------------------------------------------------------

    public boolean isGuiBurnBusy() {
        return guiBurnBusy;
    }

    public void setPowerGatingEnabled(boolean enabled) {
        synchronized (powerLock) {
            this.powerGatingEnabled = enabled;
        }
    }

    public boolean isPowerGatingEnabled() {
        synchronized (powerLock) {
            return powerGatingEnabled;
        }
    }

    /**
     * Checks GUI-busy and cached OC energy availability without debiting energy.
     * Used by preparation commands (such as {@code SEND CUE SHEET}) that require a ready, powered burner.
     */
    public PowerCheckResult checkPowerAndBusyState() {
        if (guiBurnBusy) {
            return PowerCheckResult.GUI_BUSY;
        }
        synchronized (powerLock) {
            if (!powerGatingEnabled) {
                return PowerCheckResult.OK;
            }
            double remaining = cachedEnergyAvailable - pendingEnergyDrain;
            if (remaining <= 1e-9D) {
                return PowerCheckResult.NO_POWER;
            }
        }
        return PowerCheckResult.OK;
    }

    /**
     * Atomically verifies GUI-busy &amp; cached OC energy and debits {@code cost} from the worker-side
     * ledger. Called strictly on the VM worker thread; drained on the server thread.
     */
    public PowerCheckResult tryDebitPower(double cost) {
        if (guiBurnBusy) {
            return PowerCheckResult.GUI_BUSY;
        }
        if (cost <= 0.0D) {
            return PowerCheckResult.OK;
        }
        synchronized (powerLock) {
            if (!powerGatingEnabled) {
                return PowerCheckResult.OK;
            }
            double remaining = cachedEnergyAvailable - pendingEnergyDrain;
            if (remaining + 1e-9D < cost) {
                return PowerCheckResult.NO_POWER;
            }
            pendingEnergyDrain += cost;
        }
        notifyServerSyncNeeded();
        return PowerCheckResult.OK;
    }

    /**
     * Atomically claims accumulated OC energy debits for server-thread draining and deducts them from
     * {@link #cachedEnergyAvailable} so concurrent worker debits cannot observe an upward rebound before
     * {@link #updateHostPowerAndBusyState(double, boolean)} refreshes the host balance.
     */
    public double claimPendingEnergyDrain() {
        synchronized (powerLock) {
            double drain = pendingEnergyDrain;
            pendingEnergyDrain = 0.0D;
            if (drain > 0.0D) {
                cachedEnergyAvailable = Math.max(0.0D, cachedEnergyAvailable - drain);
            }
            return drain;
        }
    }

    /** Refreshes volatile server-thread energy &amp; GUI-burn state into this backend. */
    public void updateHostPowerAndBusyState(double availableEnergy, boolean isGuiBurningNow) {
        synchronized (powerLock) {
            this.cachedEnergyAvailable = Math.max(0.0D, availableEnergy);
            this.guiBurnBusy = isGuiBurningNow;
        }
    }

    public double getRemainingCachedEnergy() {
        synchronized (powerLock) {
            return Math.max(0.0D, cachedEnergyAvailable - pendingEnergyDrain);
        }
    }

    public void markScsiBurnActivity() {
        this.lastScsiActivityNanos = System.nanoTime();
        boolean prev = this.scsiBurnActive;
        this.scsiBurnActive = true;
        if (!prev) {
            notifyServerSyncNeeded();
        }
    }

    public void clearScsiBurnActivity() {
        boolean prev = this.scsiBurnActive;
        this.scsiBurnActive = false;
        if (prev) {
            notifyServerSyncNeeded();
        }
    }

    /** Returns {@code true} while SCSI burning is active and has not timed out due to guest abort. */
    public boolean isScsiBurnActiveNow() {
        if (!scsiBurnActive) {
            return false;
        }
        long elapsed = System.nanoTime() - lastScsiActivityNanos;
        if (elapsed >= SCSI_BURN_IDLE_TIMEOUT_NANOS) {
            scsiBurnActive = false;
            return false;
        }
        return true;
    }

    public boolean hasPendingServerWork() {
        if (scsiBurnActive) {
            return true;
        }
        synchronized (powerLock) {
            if (pendingEnergyDrain > 0.0D) {
                return true;
            }
        }
        synchronized (commitLock) {
            return !pendingCommits.isEmpty();
        }
    }

    public List<PendingOpticalCommit> drainPendingCommits() {
        synchronized (commitLock) {
            if (pendingCommits.isEmpty()) {
                return Collections.emptyList();
            }
            List<PendingOpticalCommit> out = new ArrayList<PendingOpticalCommit>(pendingCommits.size());
            while (!pendingCommits.isEmpty()) {
                out.add(pendingCommits.pollFirst());
            }
            return out;
        }
    }

    private void enqueueCommit(PendingOpticalCommit commit) {
        synchronized (commitLock) {
            pendingCommits.addLast(commit);
        }
        notifyServerSyncNeeded();
    }

    // -------------------------------------------------------------------------
    // VirtioBlockDevice.BlockBackend I/O & Optical MMC Operations
    // -------------------------------------------------------------------------

    @Override
    public synchronized long getSizeBytes() {
        return blank ? 0L : writtenBytes;
    }

    @Override
    public synchronized boolean isReadOnly() {
        if (!burnerCapable) {
            return true;
        }
        return mediaType.isAlwaysReadOnly() || finalized;
    }

    @Override
    public synchronized void read(long offset, byte[] dst, int dstOff, int len) throws IOException {
        if (closed) {
            throw new IOException("Optical media backend is closed");
        }
        if (len <= 0) {
            return;
        }
        if (blank || offset < 0L || offset >= writtenBytes) {
            throw new IOException("Attempted read from blank/unwritten optical area at offset " + offset);
        }
        ensureReadHandleOpen();
        long avail = Math.min((long) len, writtenBytes - offset);
        int toRead = (int) Math.max(0L, avail);
        int totalRead = 0;
        raf.seek(offset);
        while (totalRead < toRead) {
            int n = raf.read(dst, dstOff + totalRead, toRead - totalRead);
            if (n < 0) {
                break;
            }
            totalRead += n;
        }
        if (totalRead < len) {
            Arrays.fill(dst, dstOff + totalRead, dstOff + len, (byte) 0);
        }
    }

    @Override
    public synchronized void write(long offset, byte[] src, int srcOff, int len) throws IOException {
        if (closed) {
            throw new IOException("Optical media backend is closed");
        }
        if (isReadOnly()) {
            throw new IOException("Optical media is read-only");
        }
        if (len <= 0) {
            return;
        }
        if (offset < 0L || offset > capacityBytes || (long) len > capacityBytes - offset) {
            throw new IOException("Optical write out of disc capacity bounds");
        }
        if (serverIsoBacked) {
            if (mediaType == DiscMediaType.EVDRW && isErasable() && offset == 0L) {
                // BD-RE random overwrite cleanly detaches from read-only server ISO onto burned_isos/<uuid>.iso
                closeHandleQuietly();
                if (burnedIsoFile != null && burnedIsoFile.isFile()) {
                    burnedIsoFile.delete();
                }
                serverIsoBacked = false;
                readOnlyIsoFile = null;
                writtenBytes = 0L;
                blank = true;
                formatted = true;
                cueSheetActive = false;
                nextWritableLba = 0L;
                reservedBlocks = 0L;
            } else {
                throw new IOException("Server ISO media must be blanked before overwriting");
            }
        }
        if (burnedIsoFile == null) {
            throw new IOException("No world-persisted burned ISO path available");
        }
        ensureWriteHandleOpen();
        raf.seek(offset);
        raf.write(src, srcOff, len);

        long endPos = offset + (long) len;
        if (endPos > writtenBytes) {
            writtenBytes = endPos;
        }
        long endLba = (endPos + (long) (SECTOR_SIZE - 1)) / (long) SECTOR_SIZE;
        if (endLba > nextWritableLba) {
            nextWritableLba = endLba;
        }
        blank = false;
        sessionOpen = true;
        dirtySinceLastParamChange = true;
    }

    @Override
    public synchronized void flush() throws IOException {
        if (raf != null && rafWritable) {
            raf.getFD()
                .sync();
        }
    }

    /**
     * Flushes written ISO bytes, optionally closes the track/session and finalizes {@code -R} discs,
     * extracts any ISO 9660 PVD Volume ID, and queues a deferred server-thread NBT commit.
     *
     * @return {@code true} if media capacity/state changed and {@code PARAM_CHANGE} should be emitted
     */
    public synchronized boolean commitSyncOrClose(boolean closeSession, boolean finalizeRecordable) throws IOException {
        if (closed) {
            return false;
        }
        if (closeSession) {
            clearScsiBurnActivity();
            cueSheetActive = false;
        }
        if (testWrite || blank || serverIsoBacked) {
            if (closeSession) {
                sessionOpen = false;
                reservedBlocks = 0L;
            }
            return false;
        }
        if (raf != null && rafWritable) {
            raf.getFD()
                .sync();
        }
        if (closeSession) {
            sessionOpen = false;
            reservedBlocks = 0L;
            if (finalizeRecordable && mediaType.isFinalizable()) {
                finalized = true;
                closeHandleQuietly();
            }
        }
        String label = extractIso9660VolumeLabelLocked();
        enqueueCommit(new PendingOpticalCommit(discUuid, false, writtenBytes, finalized, label));
        boolean shouldNotifyCapacity = dirtySinceLastParamChange || closeSession;
        dirtySinceLastParamChange = false;
        return shouldNotifyCapacity;
    }

    /**
     * Erases an inserted {@code -RW} disc, deleting/truncating its world-persisted {@code .iso} file,
     * resetting optical media state to blank, clearing any active SAO cue sheet, and queuing a deferred
     * server-thread NBT commit. Preserves {@code formatted} state on BD-RE ({@code EVD-RW}).
     */
    public synchronized void blankMedia() throws IOException {
        if (closed) {
            throw new IOException("Optical media backend is closed");
        }
        if (!isErasable()) {
            throw new IOException("Optical media is not erasable");
        }
        eraseMediaLocked(false);
    }

    /**
     * Formats and erases an inserted {@code -RW} disc (required for MMC-5 BD-RE / {@code EVD-RW}),
     * deleting/truncating its world-persisted {@code .iso} file, marking the disc formatted,
     * clearing any active SAO cue sheet, and queuing a deferred server-thread NBT commit.
     */
    public synchronized void formatMedia() throws IOException {
        if (closed) {
            throw new IOException("Optical media backend is closed");
        }
        if (!isErasable()) {
            throw new IOException("Optical media is not formattable");
        }
        if (guiBurnBusy) {
            throw new IOException("Optical burner is busy with a GUI burn");
        }
        eraseMediaLocked(true);
    }

    private void eraseMediaLocked(boolean markFormatted) throws IOException {
        closeHandleQuietly();
        if (burnedIsoFile != null && burnedIsoFile.isFile()) {
            if (!burnedIsoFile.delete()) {
                // Fallback if host OS transiently prevents unlink: truncate to 0 bytes.
                RandomAccessFile trunc = new RandomAccessFile(burnedIsoFile, "rw");
                try {
                    trunc.setLength(0L);
                    trunc.getFD()
                        .sync();
                } finally {
                    trunc.close();
                }
            }
        }
        serverIsoBacked = false;
        readOnlyIsoFile = null;
        writtenBytes = 0L;
        blank = true;
        finalized = false;
        sessionOpen = false;
        cueSheetActive = false;
        if (markFormatted) {
            formatted = true;
        } else if (mediaType != DiscMediaType.EVDRW) {
            formatted = false;
        }
        nextWritableLba = 0L;
        reservedBlocks = 0L;
        dirtySinceLastParamChange = false;
        clearScsiBurnActivity();
        enqueueCommit(new PendingOpticalCommit(discUuid, true, 0L, false, null));
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        clearScsiBurnActivity();
        if (raf != null) {
            try {
                if (rafWritable) {
                    raf.getFD()
                        .sync();
                }
            } finally {
                try {
                    raf.close();
                } finally {
                    raf = null;
                    rafWritable = false;
                }
            }
        }
    }

    private void ensureReadHandleOpen() throws IOException {
        if (raf != null) {
            return;
        }
        File file = serverIsoBacked ? readOnlyIsoFile : burnedIsoFile;
        if (file == null || !file.isFile()) {
            throw new IOException("Optical backing ISO file missing");
        }
        raf = new RandomAccessFile(file, "r");
        rafWritable = false;
    }

    private void ensureWriteHandleOpen() throws IOException {
        if (raf != null && rafWritable) {
            return;
        }
        closeHandleQuietly();
        File parent = burnedIsoFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Failed to create burned_isos directory: " + parent);
        }
        raf = new RandomAccessFile(burnedIsoFile, "rw");
        if (blank && raf.length() > 0L) {
            raf.setLength(0L);
        }
        rafWritable = true;
    }

    private void closeHandleQuietly() {
        if (raf != null) {
            try {
                raf.close();
            } catch (IOException ignored) {}
            raf = null;
            rafWritable = false;
        }
    }

    private String extractIso9660VolumeLabelLocked() {
        if (blank || writtenBytes < ISO9660_PVD_OFFSET + ISO9660_PVD_VOL_ID_OFF + ISO9660_PVD_VOL_ID_LEN) {
            return null;
        }
        byte[] hdr = new byte[ISO9660_PVD_VOL_ID_OFF + ISO9660_PVD_VOL_ID_LEN];
        try {
            ensureReadHandleOpen();
            raf.seek(ISO9660_PVD_OFFSET);
            raf.readFully(hdr);
        } catch (IOException ignored) {
            return null;
        }
        if (hdr[0] != 0x01 || hdr[1] != 'C'
            || hdr[2] != 'D'
            || hdr[3] != '0'
            || hdr[4] != '0'
            || hdr[5] != '1') {
            return null;
        }
        String raw = new String(hdr, ISO9660_PVD_VOL_ID_OFF, ISO9660_PVD_VOL_ID_LEN, StandardCharsets.US_ASCII);
        StringBuilder cleaned = new StringBuilder(32);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c < 0x7F) {
                cleaned.append(c);
            }
        }
        String trimmed = cleaned.toString()
            .trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
