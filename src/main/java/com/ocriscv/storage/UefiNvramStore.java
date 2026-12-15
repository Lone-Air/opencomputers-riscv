package com.ocriscv.storage;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.CheckedOutputStream;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import net.minecraft.server.MinecraftServer;
import net.minecraftforge.common.DimensionManager;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.platform.Edk2FirmwareAssets;
import com.ocriscv.platform.PFlashCfi01Device;

/**
 * Atomic, crash-safe per-VM persistent UEFI NVRAM store for EDK II PFlash1
 * ({@code <worldSave>/ocriscv/uefi_vars/<sanitizedMachineAddr>.vars}).
 *
 * <p>
 * Binary format (Version 1, tri-state sparse 4 KiB pages):
 *
 * <pre>
 * [Checked region: bytes 0 .. totalLen - 16]
 *   8B   ASCII magic "OCRVVARS"
 *   4B   int formatVersion (= 1)
 *   4B   int flashSize (33,554,432 = 32 MiB)
 *   4B   int pageSize (4,096 = 4 KiB)
 *   var  DeflaterOutputStream(BEST_SPEED) payload:
 *          byte[(pageCount + 3) / 4] tagTable (2 bits/page: 00 = all 0x00, 01 = all 0xFF, 10 = literal 4 KiB)
 *          literal 4 KiB pages in ascending page index order
 *          int PAYLOAD_END_SENTINEL (0x56415253 "VARS")
 * [Unchecked trailer: last 16 bytes]
 *   8B   long crc32 of checked region
 *   8B   long TRAILER_MAGIC (0x56415253454E4421L "VARSEND!")
 * </pre>
 */
public final class UefiNvramStore {

    public static final byte[] MAGIC = "OCRVVARS".getBytes(StandardCharsets.US_ASCII);
    public static final int FORMAT_VERSION = 1;
    public static final int PAYLOAD_END_SENTINEL = 0x5641_5253; // "VARS"
    public static final long TRAILER_MAGIC = 0x5641_5253_454E_4421L; // "VARSEND!"
    public static final int TRAILER_BYTES = 16;

    /** Reserved inline payload slot ID in {@code VmSnapshotStore} for sparse PFlash1 NVRAM state. */
    public static final int PFLASH1_NVRAM_INLINE_SLOT = 2001;

    public static final int TAG_ALL_ZERO = 0;
    public static final int TAG_ALL_FF = 1;
    public static final int TAG_LITERAL = 2;

    /** UEFI Firmware Volume Header signature {@code "_FVH"} located at offset {@code 0x28}. */
    public static final int FVH_SIGNATURE_OFFSET = 0x28;
    private static final byte[] FVH_SIGNATURE = "_FVH".getBytes(StandardCharsets.US_ASCII);

    private static final int IO_BUFFER_BYTES = 32 * 1024;
    private static final int MAX_ENCODED_BYTES = 64 * 1024 * 1024;

    private static volatile File nvramDirOverride;

    /** Outcome returned by {@link #loadOrInit(File, PFlashCfi01Device)}. */
    public enum LoadResult {
        LOADED_EXISTING,
        INITIALIZED_PRISTINE,
        RECOVERED_FROM_CORRUPT
    }

    private UefiNvramStore() {}

    /** Overrides the UEFI NVRAM directory (intended for unit tests). */
    public static void setNvramDirOverrideForTest(File dir) {
        nvramDirOverride = dir;
    }

    /** Returns the active unit-test UEFI NVRAM directory override, or {@code null}. */
    public static File getNvramDirOverrideForTest() {
        return nvramDirOverride;
    }

    /**
     * Resolves {@code <worldSave>/ocriscv/uefi_vars}, honoring any unit-test override first and
     * falling back safely in headless/non-Forge environments (mirroring {@code VmSnapshotStore}).
     */
    public static File resolveNvramDirectory(List<File> fallbackHostFiles) {
        File override = nvramDirOverride;
        if (override != null) {
            return override;
        }
        try {
            File saveRoot = DimensionManager.getCurrentSaveRootDirectory();
            if (saveRoot != null) {
                return new File(new File(saveRoot, "ocriscv"), "uefi_vars");
            }
        } catch (Throwable ignored) {}
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && server.worldServers != null
                && server.worldServers.length > 0
                && server.worldServers[0] != null
                && server.worldServers[0].getSaveHandler() != null) {
                File worldDir = server.worldServers[0].getSaveHandler()
                    .getWorldDirectory();
                if (worldDir != null) {
                    return new File(new File(worldDir, "ocriscv"), "uefi_vars");
                }
            }
        } catch (Throwable ignored) {}
        if (fallbackHostFiles != null) {
            for (int i = 0; i < fallbackHostFiles.size(); i++) {
                File f = fallbackHostFiles.get(i);
                File cur = (f != null) ? f.getParentFile() : null;
                for (int depth = 0; depth < 6 && cur != null; depth++) {
                    if (("opencomputers".equalsIgnoreCase(cur.getName()) || "ocriscv".equalsIgnoreCase(cur.getName()))
                        && cur.getParentFile() != null) {
                        return new File(new File(cur.getParentFile(), "ocriscv"), "uefi_vars");
                    }
                    cur = cur.getParentFile();
                }
            }
        }
        return null;
    }

    /** Builds a safe basename {@code <sanitizedMachineAddr>.vars} with no path separators. */
    public static String buildNvramFileName(String machineAddress) {
        String base = sanitizeFileToken(machineAddress);
        if (base.isEmpty()) {
            base = "default";
        }
        return base + ".vars";
    }

    /**
     * Resolves {@code fileName} strictly inside {@code dir}, rejecting any path traversal
     * characters, drive prefixes, NUL bytes, non-{@code .vars} extensions, or canonical escapes.
     */
    public static File resolveSafeNvramFile(File dir, String fileName) {
        if (dir == null || fileName == null || fileName.isEmpty()) {
            return null;
        }
        if (fileName.indexOf('/') >= 0 || fileName.indexOf('\\') >= 0
            || fileName.indexOf(':') >= 0
            || fileName.indexOf('\0') >= 0
            || fileName.contains("..")
            || !fileName.endsWith(".vars")
            || fileName.length() <= ".vars".length()) {
            return null;
        }
        File candidate = new File(dir, fileName);
        try {
            String rootCanon = dir.getCanonicalPath();
            String candCanon = candidate.getCanonicalPath();
            String prefix = rootCanon.endsWith(File.separator) ? rootCanon : (rootCanon + File.separator);
            if (!candCanon.startsWith(prefix)) {
                return null;
            }
        } catch (IOException ignored) {
            return null;
        }
        return candidate;
    }

    private static String sanitizeFileToken(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Returns {@code true} if {@code flash} contains the UEFI {@code "_FVH"} signature at offset {@code 0x28}. */
    public static boolean hasValidFvhSignature(PFlashCfi01Device flash) {
        if (flash == null || flash.getSizeBytes() < FVH_SIGNATURE_OFFSET + FVH_SIGNATURE.length) {
            return false;
        }
        for (int i = 0; i < FVH_SIGNATURE.length; i++) {
            if (flash.readRawByte(FVH_SIGNATURE_OFFSET + i) != FVH_SIGNATURE[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasValidFvhSignature(byte[][] pages, byte[] defaultFill, int pageSize) {
        if (pages == null || defaultFill == null || pages.length == 0 || pageSize < FVH_SIGNATURE_OFFSET + 4) {
            return false;
        }
        byte[] page0 = pages[0];
        if (page0 == null) {
            return false;
        }
        for (int i = 0; i < FVH_SIGNATURE.length; i++) {
            if (page0[FVH_SIGNATURE_OFFSET + i] != FVH_SIGNATURE[i]) {
                return false;
            }
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // File Persistence: Load / Quarantine Self-Heal / Atomic Save
    // -------------------------------------------------------------------------

    /**
     * Loads persistent UEFI NVRAM from {@code varsFile} into {@code flash}, or initializes
     * {@code flash} from the bundled pristine {@code RISCV_VIRT_VARS.fd} template if missing.
     *
     * <p>
     * If {@code varsFile} exists but fails header, CRC32, Deflate, or {@code "_FVH"} signature
     * validation, the corrupt file is quarantined to {@code <fileName>.corrupt} with a warning log
     * and {@code flash} is re-seeded cleanly from the pristine template.
     */
    public static LoadResult loadOrInit(File varsFile, PFlashCfi01Device flash) throws IOException {
        if (flash == null) {
            throw new IllegalArgumentException("flash must not be null");
        }
        if (flash.isReadOnly()) {
            throw new IllegalArgumentException("Cannot load mutable NVRAM into read-only PFlash");
        }
        if (varsFile == null || !varsFile.isFile()) {
            Edk2FirmwareAssets.resetToPristineVars(flash);
            return LoadResult.INITIALIZED_PRISTINE;
        }

        try {
            long fileLen = varsFile.length();
            if (fileLen < (long) (MAGIC.length + 12 + TRAILER_BYTES) || fileLen > (long) MAX_ENCODED_BYTES) {
                throw new IOException("Invalid UEFI NVRAM file length: " + fileLen);
            }
            byte[] encoded = readFileFully(varsFile, (int) fileLen);
            decodeSparseBytes(encoded, flash, true);
            return LoadResult.LOADED_EXISTING;
        } catch (IOException e) {
            File quarantine = new File(varsFile.getParentFile(), varsFile.getName() + ".corrupt");
            quarantineCorruptFile(varsFile, quarantine);
            OcRiscVMod.LOG.warn(
                "Corrupt UEFI NVRAM file '{}' ({}); quarantined to '{}' and re-seeded pristine template.",
                varsFile,
                e.getMessage(),
                quarantine);
            Edk2FirmwareAssets.resetToPristineVars(flash);
            return LoadResult.RECOVERED_FROM_CORRUPT;
        }
    }

    private static void quarantineCorruptFile(File corruptFile, File quarantineFile) {
        try {
            try {
                Files.move(
                    corruptFile.toPath(),
                    quarantineFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(corruptFile.toPath(), quarantineFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException moveErr) {
            OcRiscVMod.LOG.warn("Failed to quarantine corrupt UEFI NVRAM '{}': {}", corruptFile, moveErr.getMessage());
        }
    }

    /** Atomic point-in-time snapshot of sparse PFlash1 pages and {@code dirtyGeneration}. */
    private static final class SparseSnapshot {

        final int flashSize;
        final int pageSize;
        final byte[] tagTable;
        final List<byte[]> literalPages;
        final long dirtyGeneration;

        SparseSnapshot(int flashSize, int pageSize, byte[] tagTable, List<byte[]> literalPages, long dirtyGeneration) {
            this.flashSize = flashSize;
            this.pageSize = pageSize;
            this.tagTable = tagTable;
            this.literalPages = literalPages;
            this.dirtyGeneration = dirtyGeneration;
        }
    }

    private static final ExecutorService ASYNC_IO_EXECUTOR = Executors.newSingleThreadExecutor(new ThreadFactory() {

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "OC-RISCV-UefiNvram-IO");
            t.setDaemon(true);
            return t;
        }
    });

    private static final ConcurrentHashMap<String, Future<?>> IN_FLIGHT_SAVES = new ConcurrentHashMap<String, Future<?>>();

    /**
     * Blocks until any in-flight asynchronous save submitted via {@link #saveAsync(File, PFlashCfi01Device)}
     * for {@code varsFile} has completed. Safe to call when no async save is pending.
     */
    public static void awaitAsyncSave(File varsFile) {
        if (varsFile == null) {
            return;
        }
        Future<?> pending = IN_FLIGHT_SAVES.get(varsFile.getAbsolutePath());
        if (pending == null) {
            return;
        }
        try {
            pending.get();
        } catch (InterruptedException e) {
            Thread.currentThread()
                .interrupt();
        } catch (ExecutionException ignored) {
            // Async task already logged any IOException.
        }
    }

    /**
     * Captures a consistent sparse snapshot of {@code flash} under {@code synchronized (flash)} on
     * the caller thread, then offloads Deflate compression, temp-file write, {@code FD.sync()},
     * and atomic rename to the single-threaded async I/O daemon so the Minecraft server main thread
     * never blocks on NVRAM disk I/O during periodic ticks or 45-second autosaves.
     */
    public static void saveAsync(final File varsFile, final PFlashCfi01Device flash) throws IOException {
        if (varsFile == null || flash == null) {
            throw new IllegalArgumentException("varsFile and flash must not be null");
        }
        final File parent = varsFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Failed to create UEFI NVRAM directory: " + parent);
        }
        final SparseSnapshot snapshot = captureSparseSnapshot(flash);
        final String key = varsFile.getAbsolutePath();
        final Future<?>[] holder = new Future<?>[1];
        Future<?> future = ASYNC_IO_EXECUTOR.submit(new Runnable() {

            @Override
            public void run() {
                try {
                    writeEncodedAtomic(varsFile, flash, snapshot);
                } catch (IOException e) {
                    OcRiscVMod.LOG.warn("Async UEFI NVRAM save failed for '{}': {}", varsFile, e.getMessage());
                } finally {
                    Future<?> self = holder[0];
                    if (self != null) {
                        IN_FLIGHT_SAVES.remove(key, self);
                    }
                }
            }
        });
        holder[0] = future;
        IN_FLIGHT_SAVES.put(key, future);
    }

    /**
     * Atomically writes {@code flash} to {@code varsFile} using a unique {@code .tmp} file +
     * {@code FD.sync()} + {@code ATOMIC_MOVE} (falling back to {@code REPLACE_EXISTING}), clearing
     * {@code flash}'s dirty flag ONLY if no mutation occurred since the atomic snapshot capture.
     * Awaits any in-flight async save for the same file before writing.
     */
    public static void saveAtomic(File varsFile, PFlashCfi01Device flash) throws IOException {
        if (varsFile == null || flash == null) {
            throw new IllegalArgumentException("varsFile and flash must not be null");
        }
        awaitAsyncSave(varsFile);
        File parent = varsFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Failed to create UEFI NVRAM directory: " + parent);
        }

        SparseSnapshot snapshot = captureSparseSnapshot(flash);
        writeEncodedAtomic(varsFile, flash, snapshot);
    }

    private static void writeEncodedAtomic(File varsFile, PFlashCfi01Device flash, SparseSnapshot snapshot)
        throws IOException {
        File parent = varsFile.getParentFile();
        byte[] encoded = encodeSparseSnapshot(snapshot);
        File tmpFile = new File(
            parent,
            varsFile.getName() + "." + Thread.currentThread()
                .getId() + "." + System.nanoTime() + ".tmp");
        boolean moved = false;
        try {
            FileOutputStream fos = new FileOutputStream(tmpFile);
            try {
                BufferedOutputStream bos = new BufferedOutputStream(fos, IO_BUFFER_BYTES);
                bos.write(encoded);
                bos.flush();
                fos.getFD()
                    .sync();
            } finally {
                fos.close();
            }

            try {
                Files.move(
                    tmpFile.toPath(),
                    varsFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmpFile.toPath(), varsFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            flash.clearDirtyIfGenerationMatches(snapshot.dirtyGeneration);
        } finally {
            if (!moved && tmpFile.exists()) {
                tmpFile.delete();
            }
        }
    }

    // -------------------------------------------------------------------------
    // In-Memory Tri-State Sparse Codec (also used by VmSnapshotStore slot 2001)
    // -------------------------------------------------------------------------

    /**
     * Atomically classifies all 4 KiB pages, copies all mixed literal pages, and captures
     * {@code dirtyGeneration} inside a single {@code synchronized (flash)} critical section so
     * concurrent guest CFI01 writes/erases can never produce a torn snapshot or lose dirty state.
     */
    private static SparseSnapshot captureSparseSnapshot(PFlashCfi01Device flash) {
        synchronized (flash) {
            int flashSize = flash.getSizeBytes();
            int pageSize = PFlashCfi01Device.PAGE_SIZE;
            int pageCount = flash.getPageCount();
            byte[] tagTable = new byte[(pageCount + 3) / 4];
            List<byte[]> literalPages = new ArrayList<byte[]>();
            long capturedGen = flash.getDirtyGeneration();

            for (int p = 0; p < pageCount; p++) {
                int tag = flash.classifyPageTriState(p);
                tagTable[p >>> 2] |= (byte) ((tag & 0x03) << ((p & 3) * 2));
                if (tag == TAG_LITERAL) {
                    byte[] pageCopy = new byte[pageSize];
                    flash.copyPage(p, pageCopy, 0);
                    literalPages.add(pageCopy);
                }
            }
            return new SparseSnapshot(flashSize, pageSize, tagTable, literalPages, capturedGen);
        }
    }

    /**
     * Encodes the full 32 MiB {@code flash} contents into the v1 tri-state sparse Deflate + CRC32
     * byte format (~300 B fresh, ~3–10 KiB after UEFI BootOrder/Setup writes).
     */
    public static byte[] encodeSparseBytes(PFlashCfi01Device flash) throws IOException {
        if (flash == null) {
            throw new IllegalArgumentException("flash must not be null");
        }
        return encodeSparseSnapshot(captureSparseSnapshot(flash));
    }

    private static byte[] encodeSparseSnapshot(SparseSnapshot snapshot) throws IOException {
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream(4096);
        CRC32 crc32 = new CRC32();
        CheckedOutputStream cos = new CheckedOutputStream(rawOut, crc32);
        DataOutputStream hdrOut = new DataOutputStream(cos);

        hdrOut.write(MAGIC);
        hdrOut.writeInt(FORMAT_VERSION);
        hdrOut.writeInt(snapshot.flashSize);
        hdrOut.writeInt(snapshot.pageSize);
        hdrOut.flush();

        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try {
            DeflaterOutputStream defOut = new DeflaterOutputStream(cos, deflater, 8192);
            DataOutputStream payOut = new DataOutputStream(defOut);
            payOut.write(snapshot.tagTable);

            List<byte[]> literals = snapshot.literalPages;
            for (int i = 0; i < literals.size(); i++) {
                payOut.write(literals.get(i), 0, snapshot.pageSize);
            }
            payOut.writeInt(PAYLOAD_END_SENTINEL);
            payOut.flush();
            defOut.finish();
        } finally {
            deflater.end();
        }

        cos.flush();
        long computedCrc = crc32.getValue();

        DataOutputStream trailerOut = new DataOutputStream(rawOut);
        trailerOut.writeLong(computedCrc);
        trailerOut.writeLong(TRAILER_MAGIC);
        trailerOut.flush();
        return rawOut.toByteArray();
    }

    /**
     * Decodes a v1 tri-state sparse NVRAM byte blob into {@code targetFlash}, verifying header,
     * CRC32, Deflate sentinel, and geometry (does not require {@code "_FVH"} so mid-FTW-reclaim
     * live VM snapshots restore cleanly; use {@link #decodeSparseBytes(byte[], PFlashCfi01Device, boolean)}
     * with {@code requireFvhSignature = true} for cold-boot validation).
     */
    public static void decodeSparseBytes(byte[] encoded, PFlashCfi01Device targetFlash) throws IOException {
        decodeSparseBytes(encoded, targetFlash, false);
    }

    /**
     * Decodes a v1 tri-state sparse NVRAM byte blob into {@code targetFlash}, validating magic,
     * version, flash/page geometry, trailer magic, full CRC32, Deflate payload sentinel, and
     * optionally the UEFI {@code "_FVH"} Firmware Volume signature at offset {@code 0x28}.
     */
    public static void decodeSparseBytes(byte[] encoded, PFlashCfi01Device targetFlash, boolean requireFvhSignature)
        throws IOException {
        if (encoded == null || targetFlash == null) {
            throw new IllegalArgumentException("encoded bytes and targetFlash must not be null");
        }
        if (targetFlash.isReadOnly()) {
            throw new IllegalArgumentException("Cannot decode NVRAM into read-only PFlash");
        }
        int minLen = MAGIC.length + 12 + TRAILER_BYTES;
        if (encoded.length < minLen || encoded.length > MAX_ENCODED_BYTES) {
            throw new IOException("Invalid UEFI NVRAM payload size: " + encoded.length);
        }

        // 1. Validate 16-byte trailer magic and extract expected CRC32
        int checkedLen = encoded.length - TRAILER_BYTES;
        DataInputStream trailerIn = new DataInputStream(
            new ByteArrayInputStream(encoded, checkedLen, TRAILER_BYTES));
        long expectedCrc = trailerIn.readLong();
        long trailerMagic = trailerIn.readLong();
        if (trailerMagic != TRAILER_MAGIC) {
            throw new IOException("Invalid UEFI NVRAM trailer magic");
        }

        // 2. Verify full checked-region CRC32 before decoding Deflate payload
        CRC32 preCrc = new CRC32();
        preCrc.update(encoded, 0, checkedLen);
        if (preCrc.getValue() != expectedCrc) {
            throw new IOException(
                String.format("UEFI NVRAM CRC32 mismatch (expected=0x%08x actual=0x%08x)", expectedCrc, preCrc.getValue()));
        }

        // 3. Parse header & Deflate stream into temporary sparse arrays (atomic: never partially mutates flash)
        CRC32 streamCrc = new CRC32();
        CheckedInputStream cis = new CheckedInputStream(new ByteArrayInputStream(encoded, 0, checkedLen), streamCrc);
        DataInputStream hdrIn = new DataInputStream(cis);

        byte[] magicBuf = new byte[MAGIC.length];
        hdrIn.readFully(magicBuf);
        for (int i = 0; i < MAGIC.length; i++) {
            if (magicBuf[i] != MAGIC[i]) {
                throw new IOException("Invalid UEFI NVRAM header magic");
            }
        }
        int version = hdrIn.readInt();
        if (version != FORMAT_VERSION) {
            throw new IOException("Unsupported UEFI NVRAM format version: " + version);
        }
        int flashSize = hdrIn.readInt();
        int pageSize = hdrIn.readInt();
        if (flashSize != targetFlash.getSizeBytes() || pageSize != PFlashCfi01Device.PAGE_SIZE) {
            throw new IOException(
                "UEFI NVRAM geometry mismatch (file=" + flashSize
                    + "/"
                    + pageSize
                    + ", target="
                    + targetFlash.getSizeBytes()
                    + "/"
                    + PFlashCfi01Device.PAGE_SIZE
                    + ")");
        }

        int pageCount = flashSize >>> PFlashCfi01Device.PAGE_SHIFT;
        byte[][] newPages = new byte[pageCount][];
        byte[] newDefaultFill = new byte[pageCount];

        Inflater inflater = new Inflater();
        try {
            InflaterInputStream infIn = new InflaterInputStream(cis, inflater, 8192);
            DataInputStream payIn = new DataInputStream(new BufferedInputStream(infIn, 8192));

            byte[] tagTable = new byte[(pageCount + 3) / 4];
            payIn.readFully(tagTable);

            for (int p = 0; p < pageCount; p++) {
                int tag = (tagTable[p >>> 2] >>> ((p & 3) * 2)) & 0x03;
                if (tag == TAG_ALL_ZERO) {
                    newDefaultFill[p] = (byte) 0x00;
                } else if (tag == TAG_ALL_FF) {
                    newDefaultFill[p] = (byte) 0xFF;
                } else if (tag == TAG_LITERAL) {
                    byte[] page = new byte[pageSize];
                    payIn.readFully(page);
                    newPages[p] = page;
                    newDefaultFill[p] = (byte) 0xFF;
                } else {
                    throw new IOException("Invalid tri-state page tag " + tag + " at page " + p);
                }
            }

            int sentinel = payIn.readInt();
            if (sentinel != PAYLOAD_END_SENTINEL) {
                throw new IOException(String.format("Invalid UEFI NVRAM payload sentinel: 0x%08x", sentinel));
            }
            if (payIn.read() != -1) {
                throw new IOException("Unexpected trailing bytes inside UEFI NVRAM Deflate stream");
            }
        } finally {
            inflater.end();
        }

        // Drain any remaining compressed footer bytes through CheckedInputStream for consistency.
        byte[] drain = new byte[256];
        while (cis.read(drain) >= 0) {
            // drain
        }
        if (streamCrc.getValue() != expectedCrc) {
            throw new IOException("UEFI NVRAM stream CRC32 verification failed");
        }

        if (requireFvhSignature && !hasValidFvhSignature(newPages, newDefaultFill, pageSize)) {
            throw new IOException("Missing UEFI Firmware Volume signature '_FVH' at offset 0x28");
        }

        targetFlash.loadSparsePages(newPages, newDefaultFill, true);
    }

    private static byte[] readFileFully(File file, int expectedLen) throws IOException {
        byte[] data = new byte[expectedLen];
        InputStream in = new FileInputStream(file);
        try {
            int off = 0;
            while (off < expectedLen) {
                int n = in.read(data, off, expectedLen - off);
                if (n < 0) {
                    throw new EOFException("Unexpected EOF reading " + file);
                }
                off += n;
            }
            if (in.read() != -1) {
                throw new IOException("File grew during read: " + file);
            }
            return data;
        } finally {
            in.close();
        }
    }
}
