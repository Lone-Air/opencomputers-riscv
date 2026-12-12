package com.ocriscv.storage.disk;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import com.ocriscv.platform.SparseDiskBlockBackend;

/**
 * Pure-Java reader for VMware VMDK ({@code .vmdk}) virtual hard disk images supporting:
 * <ul>
 * <li>{@code "KDMV"} sparse extents ({@code monolithicSparse} and {@code streamOptimized}, reading
 * the footer at {@code fileLen - 1024} when {@code gdOffset == -1}, handling zlib-compressed grains
 * via {@code Inflater(false)}, and skipping GT entries {@code 0}/{@code 1} in O(1))</li>
 * <li>Safe single-extent {@code monolithicFlat} ASCII descriptors with strict same-directory
 * canonical containment and zero traversal/symlink escape</li>
 * </ul>
 * Strictly rejects any {@code parentFileNameHint} or non-{@code ffffffff} {@code parentCID}.
 */
public final class VmdkDiskImageReader implements VirtualDiskImageReader {

    private static final int SPARSE_MAGIC = 0x564D444B; // "KDMV" LE
    private static final int SECTOR_SIZE = 512;
    private static final int MAX_DESCRIPTOR_BYTES = 64 * 1024;
    private static final long MAX_GRAIN_SECTORS = 32768L; // 16 MiB
    private static final int EXPECTED_GTES_PER_GT = 512;
    private static final int FLAG_COMPRESSED = 0x10000;

    private static final Pattern EXTENT_PATTERN = Pattern
        .compile("^\\s*(RW|RDONLY|NOACCESS)\\s+(\\d+)\\s+(\\S+)\\s+\"([^\"]+)\"(?:\\s+(\\d+))?\\s*$");

    private final RandomAccessFile raf;
    private final long fileLen;
    private final boolean flatMode;
    private final long virtualSizeBytes;
    private final long grainSectors;
    private final long gdOffsetSectors;
    private final int numGtesPerGt;
    private final boolean compressedGrains;

    private VmdkDiskImageReader(RandomAccessFile raf, long fileLen, boolean flatMode, long virtualSizeBytes,
        long grainSectors, long gdOffsetSectors, int numGtesPerGt, boolean compressedGrains) {
        this.raf = raf;
        this.fileLen = fileLen;
        this.flatMode = flatMode;
        this.virtualSizeBytes = virtualSizeBytes;
        this.grainSectors = grainSectors;
        this.gdOffsetSectors = gdOffsetSectors;
        this.numGtesPerGt = numGtesPerGt;
        this.compressedGrains = compressedGrains;
    }

    public static boolean hasSparseMagic(byte[] prefix, int len) {
        return len >= 4 && VirtualDiskIO.readS32LE(prefix, 0) == SPARSE_MAGIC;
    }

    public static boolean looksLikeTextDescriptor(byte[] prefix, int len, long fileLen) {
        if (fileLen <= 0L || fileLen > MAX_DESCRIPTOR_BYTES || len < 16) {
            return false;
        }
        String text = new String(prefix, 0, Math.min(len, 128), StandardCharsets.US_ASCII);
        return text.contains("# Disk DescriptorFile") || text.contains("createType=");
    }

    public static DiskImageProbeResult probe(File file) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            long fileLen = raf.length();
            if (fileLen >= 4) {
                byte[] magic = new byte[4];
                VirtualDiskIO.readFullyAt(raf, fileLen, 0L, magic, 0, 4);
                if (hasSparseMagic(magic, 4)) {
                    ParsedSparse sp = parseSparseHeader(raf, fileLen);
                    return DiskImageProbeResult.ok(DiskImageFormat.VMDK, sp.virtualSizeBytes, true);
                }
            }
            ParsedFlat flat = parseFlatDescriptor(file, raf, fileLen);
            return DiskImageProbeResult.okFlatVmdk(flat.virtualSizeBytes, flat.extentName);
        } catch (IOException e) {
            return DiskImageProbeResult.invalid(DiskImageFormat.VMDK, e.getMessage());
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    public static VmdkDiskImageReader open(File file) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        boolean keepRaf = false;
        try {
            long fileLen = raf.length();
            if (fileLen >= 4) {
                byte[] magic = new byte[4];
                VirtualDiskIO.readFullyAt(raf, fileLen, 0L, magic, 0, 4);
                if (hasSparseMagic(magic, 4)) {
                    ParsedSparse sp = parseSparseHeader(raf, fileLen);
                    keepRaf = true;
                    return new VmdkDiskImageReader(
                        raf,
                        fileLen,
                        false,
                        sp.virtualSizeBytes,
                        sp.grainSectors,
                        sp.gdOffsetSectors,
                        sp.numGtesPerGt,
                        sp.compressedGrains);
                }
            }
            ParsedFlat flat = parseFlatDescriptor(file, raf, fileLen);
            RandomAccessFile extentRaf = new RandomAccessFile(flat.extentFile, "r");
            try {
                long extentLen = extentRaf.length();
                if (extentLen < flat.virtualSizeBytes) {
                    throw new IOException(
                        "VMDK flat extent truncated: expected " + flat.virtualSizeBytes + " got " + extentLen);
                }
                return new VmdkDiskImageReader(extentRaf, extentLen, true, flat.virtualSizeBytes, 0L, 0L, 0, false);
            } catch (IOException e) {
                try {
                    extentRaf.close();
                } catch (IOException ignored) {}
                throw e;
            }
        } finally {
            if (!keepRaf) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private static final class ParsedSparse {

        final long virtualSizeBytes;
        final long grainSectors;
        final long gdOffsetSectors;
        final int numGtesPerGt;
        final boolean compressedGrains;

        ParsedSparse(long virtualSizeBytes, long grainSectors, long gdOffsetSectors, int numGtesPerGt,
            boolean compressedGrains) {
            this.virtualSizeBytes = virtualSizeBytes;
            this.grainSectors = grainSectors;
            this.gdOffsetSectors = gdOffsetSectors;
            this.numGtesPerGt = numGtesPerGt;
            this.compressedGrains = compressedGrains;
        }
    }

    private static ParsedSparse parseSparseHeader(RandomAccessFile raf, long fileLen) throws IOException {
        if (fileLen < SECTOR_SIZE) {
            throw new IOException("Truncated VMDK sparse header");
        }
        byte[] hdr = new byte[SECTOR_SIZE];
        VirtualDiskIO.readFullyAt(raf, fileLen, 0L, hdr, 0, SECTOR_SIZE);
        if (VirtualDiskIO.readS32LE(hdr, 0) != SPARSE_MAGIC) {
            throw new IOException("Invalid VMDK KDMV magic");
        }
        long gdOffset = VirtualDiskIO.readS64LE(hdr, 56);
        // streamOptimized images written sequentially leave gdOffset == -1 in header and store the
        // finalized SparseExtentHeader footer 1024 bytes before EOF (right before the 512-byte EOS marker).
        if (gdOffset == -1L) {
            if (fileLen < 1024L) {
                throw new IOException("Truncated VMDK streamOptimized footer");
            }
            byte[] footer = new byte[SECTOR_SIZE];
            VirtualDiskIO.readFullyAt(raf, fileLen, fileLen - 1024L, footer, 0, SECTOR_SIZE);
            if (VirtualDiskIO.readS32LE(footer, 0) != SPARSE_MAGIC) {
                throw new IOException("Invalid VMDK streamOptimized footer magic");
            }
            hdr = footer;
            gdOffset = VirtualDiskIO.readS64LE(hdr, 56);
        }

        int version = VirtualDiskIO.readS32LE(hdr, 4);
        if (version < 1 || version > 3) {
            throw new IOException("Unsupported VMDK sparse version: " + version);
        }
        int flags = VirtualDiskIO.readS32LE(hdr, 8);
        long capacitySectors = VirtualDiskIO.readS64LE(hdr, 12);
        if (capacitySectors <= 0L || capacitySectors > VirtualDiskIO.MAX_VIRTUAL_SIZE_BYTES / SECTOR_SIZE) {
            throw new IOException("VMDK capacity out of supported range: " + capacitySectors + " sectors");
        }
        long virtualSize = capacitySectors * (long) SECTOR_SIZE;
        VirtualDiskIO.validateVirtualSize(virtualSize, "VMDK");

        long grainSize = VirtualDiskIO.readS64LE(hdr, 20);
        if (grainSize < 1L || grainSize > MAX_GRAIN_SECTORS || !VirtualDiskIO.isPowerOfTwo(grainSize)) {
            throw new IOException("Invalid VMDK grainSize (sectors): " + grainSize);
        }
        long descOffset = VirtualDiskIO.readS64LE(hdr, 28);
        long descSize = VirtualDiskIO.readS64LE(hdr, 36);
        int numGtesPerGt = VirtualDiskIO.readS32LE(hdr, 44);
        if (numGtesPerGt != EXPECTED_GTES_PER_GT) {
            throw new IOException("Unsupported VMDK numGTEsPerGT (expected 512): " + numGtesPerGt);
        }
        int compressAlg = VirtualDiskIO.readU16LE(hdr, 77);
        boolean compressed = (flags & FLAG_COMPRESSED) != 0;
        if (compressed && compressAlg != 1) {
            throw new IOException("Unsupported VMDK compression algorithm: " + compressAlg);
        }
        if (!compressed && compressAlg != 0 && compressAlg != 1) {
            throw new IOException("Unsupported VMDK compression algorithm: " + compressAlg);
        }

        // Validate embedded descriptor (reject parentFileNameHint / differencing disks)
        if (descSize > 0L) {
            if (descSize * (long) SECTOR_SIZE > MAX_DESCRIPTOR_BYTES) {
                throw new IOException("VMDK embedded descriptor exceeds 64 KiB limit");
            }
            if (descOffset <= 0L || descOffset * (long) SECTOR_SIZE > fileLen - descSize * (long) SECTOR_SIZE) {
                throw new IOException("VMDK embedded descriptor out of bounds");
            }
            byte[] descBytes = new byte[(int) (descSize * (long) SECTOR_SIZE)];
            VirtualDiskIO.readFullyAt(raf, fileLen, descOffset * (long) SECTOR_SIZE, descBytes, 0, descBytes.length);
            validateEmbeddedDescriptor(descBytes);
        }

        long numGrains = (capacitySectors + grainSize - 1L) / grainSize;
        long numGdes = (numGrains + (long) numGtesPerGt - 1L) / (long) numGtesPerGt;
        if (gdOffset <= 0L || numGdes <= 0L || numGdes > 4_194_304L) {
            throw new IOException("Invalid VMDK grain directory offset/size");
        }
        long gdByteOffset = gdOffset * (long) SECTOR_SIZE;
        if (gdByteOffset > fileLen - numGdes * 4L) {
            throw new IOException("VMDK grain directory out of file bounds");
        }
        return new ParsedSparse(virtualSize, grainSize, gdOffset, numGtesPerGt, compressed);
    }

    private static void validateEmbeddedDescriptor(byte[] descBytes) throws IOException {
        BufferedReader reader = new BufferedReader(
            new InputStreamReader(new ByteArrayInputStream(descBytes), StandardCharsets.US_ASCII));
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = stripNulls(line).trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (lower.startsWith("parentfilenamehint")) {
                throw new IOException("VMDK images with parentFileNameHint are rejected for security");
            }
            if (lower.startsWith("parentcid")) {
                int eq = trimmed.indexOf('=');
                if (eq >= 0) {
                    String val = unquote(trimmed.substring(eq + 1).trim());
                    if (!"ffffffff".equalsIgnoreCase(val)) {
                        throw new IOException("VMDK differencing image (parentCID=" + val + ") rejected");
                    }
                }
            }
        }
    }

    private static final class ParsedFlat {

        final long virtualSizeBytes;
        final String extentName;
        final File extentFile;

        ParsedFlat(long virtualSizeBytes, String extentName, File extentFile) {
            this.virtualSizeBytes = virtualSizeBytes;
            this.extentName = extentName;
            this.extentFile = extentFile;
        }
    }

    private static ParsedFlat parseFlatDescriptor(File vmdkFile, RandomAccessFile raf, long fileLen)
        throws IOException {
        if (fileLen <= 0L || fileLen > MAX_DESCRIPTOR_BYTES) {
            throw new IOException("Invalid VMDK descriptor size: " + fileLen);
        }
        byte[] raw = new byte[(int) fileLen];
        VirtualDiskIO.readFullyAt(raf, fileLen, 0L, raw, 0, raw.length);

        String createType = null;
        String extentName = null;
        long extentSectors = -1L;
        int extentCount = 0;

        BufferedReader reader = new BufferedReader(
            new InputStreamReader(new ByteArrayInputStream(raw), StandardCharsets.US_ASCII));
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = stripNulls(line).trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (lower.startsWith("parentfilenamehint")) {
                throw new IOException("VMDK descriptor with parentFileNameHint rejected for security");
            }
            if (lower.startsWith("parentcid")) {
                int eq = trimmed.indexOf('=');
                if (eq >= 0) {
                    String val = unquote(trimmed.substring(eq + 1).trim());
                    if (!"ffffffff".equalsIgnoreCase(val)) {
                        throw new IOException("VMDK differencing descriptor (parentCID=" + val + ") rejected");
                    }
                }
                continue;
            }
            if (lower.startsWith("createtype")) {
                int eq = trimmed.indexOf('=');
                if (eq >= 0) {
                    createType = unquote(trimmed.substring(eq + 1).trim());
                }
                continue;
            }
            Matcher m = EXTENT_PATTERN.matcher(trimmed);
            if (m.matches()) {
                extentCount++;
                if (extentCount > 1) {
                    throw new IOException("Multi-extent VMDK descriptors are not supported");
                }
                String access = m.group(1);
                String sectorsStr = m.group(2);
                String type = m.group(3);
                String fname = m.group(4);
                String offStr = m.group(5);
                if (!"RW".equals(access) || !"FLAT".equals(type)) {
                    throw new IOException("Only single RW FLAT VMDK extents are supported");
                }
                if (offStr != null && !"0".equals(offStr)) {
                    throw new IOException("Non-zero VMDK flat extent offset is not supported: " + offStr);
                }
                try {
                    extentSectors = Long.parseLong(sectorsStr);
                } catch (NumberFormatException e) {
                    throw new IOException("Invalid VMDK extent sector count: " + sectorsStr);
                }
                extentName = fname;
            }
        }

        if (!"monolithicFlat".equals(createType)) {
            throw new IOException("Unsupported VMDK descriptor createType: " + createType);
        }
        if (extentCount != 1 || extentName == null || extentSectors <= 0L) {
            throw new IOException("VMDK monolithicFlat descriptor missing valid RW FLAT extent");
        }
        if (extentName.isEmpty() || extentName.startsWith(".")
            || extentName.indexOf('/') >= 0
            || extentName.indexOf('\\') >= 0
            || extentName.indexOf('\0') >= 0
            || extentName.contains("..")) {
            throw new IOException("VMDK flat extent path traversal rejected: " + extentName);
        }
        if (extentSectors > VirtualDiskIO.MAX_VIRTUAL_SIZE_BYTES / SECTOR_SIZE) {
            throw new IOException("VMDK flat extent exceeds 256 GiB limit");
        }
        long virtualSize = extentSectors * (long) SECTOR_SIZE;
        VirtualDiskIO.validateVirtualSize(virtualSize, "VMDK");

        File parentDir = vmdkFile.getParentFile();
        if (parentDir == null) {
            throw new IOException("Cannot resolve parent directory for VMDK descriptor");
        }
        File extentFile = new File(parentDir, extentName);
        if (Files.isSymbolicLink(extentFile.toPath())) {
            throw new IOException("VMDK flat extent symlink rejected for security: " + extentName);
        }
        if (!extentFile.isFile()) {
            throw new IOException("VMDK flat extent file missing: " + extentName);
        }
        String canonicalDir = parentDir.getCanonicalPath();
        String canonicalExtent = extentFile.getCanonicalPath();
        String expectedPrefix = canonicalDir.endsWith(File.separator) ? canonicalDir : canonicalDir + File.separator;
        if (!canonicalExtent.startsWith(expectedPrefix)
            || !extentFile.getCanonicalFile()
                .getParentFile()
                .getCanonicalPath()
                .equals(canonicalDir)) {
            throw new IOException("VMDK flat extent escapes descriptor directory: " + extentName);
        }
        if (extentFile.length() < virtualSize) {
            throw new IOException("VMDK flat extent file is smaller than declared capacity");
        }
        return new ParsedFlat(virtualSize, extentName, extentFile);
    }

    private static String stripNulls(String s) {
        int nul = s.indexOf('\0');
        return nul >= 0 ? s.substring(0, nul) : s;
    }

    private static String unquote(String s) {
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private void decompressGrain(long grainFileOff, int grainBytes, byte[] outBuf) throws IOException {
        byte[] marker = new byte[12];
        VirtualDiskIO.readFullyAt(raf, fileLen, grainFileOff, marker, 0, 12);
        long compSizeLong = VirtualDiskIO.readU32LE(marker, 8);
        if (compSizeLong <= 0L || compSizeLong > (long) grainBytes + 65536L) {
            throw new IOException("Invalid VMDK compressed grain size: " + compSizeLong);
        }
        byte[] compressed = new byte[(int) compSizeLong];
        VirtualDiskIO.readFullyAt(raf, fileLen, grainFileOff + 12L, compressed, 0, compressed.length);

        Inflater inflater = new Inflater(false); // Standard zlib stream (RFC 1950)
        try {
            inflater.setInput(compressed, 0, compressed.length);
            int totalOut = 0;
            while (totalOut < grainBytes && !inflater.finished()) {
                int produced = inflater.inflate(outBuf, totalOut, grainBytes - totalOut);
                if (produced > 0) {
                    totalOut += produced;
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break;
                }
            }
            if (!inflater.finished() && totalOut < grainBytes) {
                throw new IOException("Truncated VMDK zlib-compressed grain at offset " + grainFileOff);
            }
            // Reject zip-bomb overflow if compressed stream attempts to produce more than grainBytes
            if (!inflater.finished()) {
                byte[] extra = new byte[1];
                int overflow = inflater.inflate(extra, 0, 1);
                if (overflow > 0) {
                    throw new IOException("VMDK compressed grain decompressed beyond grain size (" + grainBytes + ")");
                }
            }
            if (totalOut < grainBytes) {
                for (int i = totalOut; i < grainBytes; i++) {
                    outBuf[i] = 0;
                }
            }
        } catch (DataFormatException e) {
            throw new IOException("Corrupt VMDK zlib-compressed grain at offset " + grainFileOff, e);
        } finally {
            inflater.end();
        }
    }

    @Override
    public DiskImageFormat getFormat() {
        return DiskImageFormat.VMDK;
    }

    @Override
    public long getVirtualSizeBytes() {
        return virtualSizeBytes;
    }

    @Override
    public boolean isExactSize() {
        return true;
    }

    @Override
    public void convertToSparseBackend(SparseDiskBlockBackend dst, long maxTargetBytes, ProgressCallback cb,
        AtomicBoolean cancelFlag, BooleanSupplier pauseCheck) throws IOException {
        VirtualDiskIO.validateTargetCapacity(virtualSizeBytes, maxTargetBytes, dst);
        byte[] scratch = new byte[VirtualDiskIO.CHUNK_SIZE];
        if (flatMode) {
            long written = VirtualDiskIO.streamContiguousRegion(
                raf,
                fileLen,
                0L,
                0L,
                virtualSizeBytes,
                virtualSizeBytes,
                0L,
                scratch,
                dst,
                cb,
                cancelFlag,
                pauseCheck);
            if (cb != null) {
                cb.onProgress(virtualSizeBytes, virtualSizeBytes, written);
            }
            return;
        }

        int grainBytes = (int) (grainSectors * (long) SECTOR_SIZE);
        long capacitySectors = virtualSizeBytes / (long) SECTOR_SIZE;
        long numGrains = (capacitySectors + grainSectors - 1L) / grainSectors;
        int numGdes = (int) ((numGrains + (long) numGtesPerGt - 1L) / (long) numGtesPerGt);

        byte[] gdBuf = new byte[numGdes * 4];
        VirtualDiskIO.readFullyAt(raf, fileLen, gdOffsetSectors * (long) SECTOR_SIZE, gdBuf, 0, gdBuf.length);

        byte[] gtBuf = new byte[numGtesPerGt * 4];
        byte[] inflateBuf = compressedGrains ? new byte[grainBytes] : null;
        long writtenBytes = 0L;
        long gtSpanBytes = (long) numGtesPerGt * (long) grainBytes;

        for (int gdeIdx = 0; gdeIdx < numGdes; gdeIdx++) {
            VirtualDiskIO.checkCancelAndPause(cancelFlag, pauseCheck);
            long gtStartVirt = (long) gdeIdx * gtSpanBytes;
            if (gtStartVirt >= virtualSizeBytes) {
                break;
            }
            long gtSector = VirtualDiskIO.readU32LE(gdBuf, gdeIdx * 4);
            if (gtSector == 0L) {
                long processed = Math.min(virtualSizeBytes, gtStartVirt + gtSpanBytes);
                if (cb != null) {
                    cb.onProgress(processed, virtualSizeBytes, writtenBytes);
                }
                continue;
            }
            VirtualDiskIO.readFullyAt(raf, fileLen, gtSector * (long) SECTOR_SIZE, gtBuf, 0, gtBuf.length);

            for (int gteIdx = 0; gteIdx < numGtesPerGt; gteIdx++) {
                VirtualDiskIO.checkCancelAndPause(cancelFlag, pauseCheck);
                long grainVirt = gtStartVirt + (long) gteIdx * (long) grainBytes;
                if (grainVirt >= virtualSizeBytes) {
                    break;
                }
                long validLen = Math.min((long) grainBytes, virtualSizeBytes - grainVirt);
                long grainSector = VirtualDiskIO.readU32LE(gtBuf, gteIdx * 4);
                if (grainSector == 0L || grainSector == 1L) {
                    // 0 = unallocated, 1 = zero grain -> O(1) sparse skip
                    if (cb != null) {
                        cb.onProgress(grainVirt + validLen, virtualSizeBytes, writtenBytes);
                    }
                    continue;
                }
                long grainFileOff = grainSector * (long) SECTOR_SIZE;
                if (compressedGrains) {
                    decompressGrain(grainFileOff, grainBytes, inflateBuf);
                    writtenBytes += VirtualDiskIO
                        .writeChunkedNonZero(dst, grainVirt, inflateBuf, 0, (int) validLen);
                    if (cb != null) {
                        cb.onProgress(grainVirt + validLen, virtualSizeBytes, writtenBytes);
                    }
                } else {
                    if (grainFileOff > fileLen - (long) grainBytes) {
                        throw new IOException("VMDK grain out of file bounds at sector " + grainSector);
                    }
                    writtenBytes += VirtualDiskIO.streamContiguousRegion(
                        raf,
                        fileLen,
                        grainFileOff,
                        grainVirt,
                        validLen,
                        virtualSizeBytes,
                        writtenBytes,
                        scratch,
                        dst,
                        cb,
                        cancelFlag,
                        pauseCheck);
                }
            }
        }
        if (cb != null) {
            cb.onProgress(virtualSizeBytes, virtualSizeBytes, writtenBytes);
        }
    }

    @Override
    public void close() throws IOException {
        raf.close();
    }
}
