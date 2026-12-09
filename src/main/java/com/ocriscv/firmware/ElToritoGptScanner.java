package com.ocriscv.firmware;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import com.ocriscv.platform.VirtioBlockDevice;

/**
 * Pure-Java virtual firmware media scanner that discovers bootable partitions and EFI System Partitions
 * (ESP) directly from raw {@link VirtioBlockDevice.BlockBackend} sectors:
 * <ul>
 * <li>ISO 9660 El Torito Boot Record (Sector 17 -&gt; Boot Catalog -&gt; Platform ID {@code 0xEF} UEFI ESP)</li>
 * <li>GUID Partition Table (GPT, {@code "EFI PART"} at LBA 1, ESP GUID
 * {@code C12A7328-F81F-11D2-BA4B-00A0C93EC93B})</li>
 * <li>Legacy MBR partition table (type {@code 0xEF} ESP)</li>
 * </ul>
 */
public final class ElToritoGptScanner {

    public static final int SECTOR_512 = 512;
    public static final int SECTOR_2048 = 2048;

    /** EFI System Partition GUID in little-endian mixed-endian binary form: C12A7328-F81F-11D2-BA4B-00A0C93EC93B. */
    public static final byte[] GPT_ESP_TYPE_GUID = new byte[] { 0x28, 0x73, 0x2A, (byte) 0xC1, 0x1F, (byte) 0xF8,
        (byte) 0xD2, 0x11, (byte) 0xBA, 0x4B, 0x00, (byte) 0xA0, (byte) 0xC9, 0x3E, (byte) 0xC9, 0x3B };

    private static final int EL_TORITO_PLATFORM_EFI = 0xEF;
    private static final int MBR_TYPE_GPT_PROTECTIVE = 0xEE;
    private static final int MBR_TYPE_EFI_SYSTEM = 0xEF;
    private static final int MAX_GPT_ENTRIES = 256;

    private ElToritoGptScanner() {}

    public enum PartitionScheme {
        EL_TORITO,
        GPT,
        MBR
    }

    /**
     * Metadata for a discovered partition or El Torito boot image slice on a block device.
     */
    public static final class PartitionInfo {

        public final int partitionNumber;
        public final PartitionScheme scheme;
        public final long startLba;
        public final long lbaCount;
        public final int lbaBlockSize;
        public final long byteOffset;
        public final long byteLength;
        public final boolean esp;
        public final byte[] uniqueGuid;
        public final int mbrSignature;

        public PartitionInfo(int partitionNumber, PartitionScheme scheme, long startLba, long lbaCount,
            int lbaBlockSize, long byteOffset, long byteLength, boolean esp, byte[] uniqueGuid, int mbrSignature) {
            this.partitionNumber = partitionNumber;
            this.scheme = scheme;
            this.startLba = startLba;
            this.lbaCount = lbaCount;
            this.lbaBlockSize = lbaBlockSize;
            this.byteOffset = byteOffset;
            this.byteLength = byteLength;
            this.esp = esp;
            this.uniqueGuid = (uniqueGuid != null) ? Arrays.copyOf(uniqueGuid, uniqueGuid.length) : null;
            this.mbrSignature = mbrSignature;
        }
    }

    /**
     * Result of scanning a raw block device for ISO 9660 El Torito, GPT, and MBR partition metadata.
     */
    public static final class ScanResult {

        public final boolean hasIso9660;
        public final boolean hasGpt;
        public final boolean hasMbr;
        public final List<PartitionInfo> partitions;
        public final PartitionInfo elToritoEsp;
        public final PartitionInfo preferredEsp;

        public ScanResult(boolean hasIso9660, boolean hasGpt, boolean hasMbr, List<PartitionInfo> partitions,
            PartitionInfo elToritoEsp, PartitionInfo preferredEsp) {
            this.hasIso9660 = hasIso9660;
            this.hasGpt = hasGpt;
            this.hasMbr = hasMbr;
            this.partitions = Collections.unmodifiableList(new ArrayList<PartitionInfo>(partitions));
            this.elToritoEsp = elToritoEsp;
            this.preferredEsp = preferredEsp;
        }
    }

    /**
     * Read-only sub-slice view over a parent {@link VirtioBlockDevice.BlockBackend} without duplicating
     * file descriptors. {@link #close()} is intentionally a no-op because the parent backend owns the handle.
     */
    public static final class SliceBlockBackend implements VirtioBlockDevice.BlockBackend {

        private final VirtioBlockDevice.BlockBackend parent;
        private final long baseOffset;
        private final long sliceLength;
        private final boolean readOnly;

        public SliceBlockBackend(VirtioBlockDevice.BlockBackend parent, long baseOffset, long sliceLength,
            boolean readOnly) {
            if (parent == null) {
                throw new IllegalArgumentException("parent backend must not be null");
            }
            long parentSize = parent.getSizeBytes();
            if (baseOffset < 0L || sliceLength < 0L
                || baseOffset > parentSize
                || sliceLength > parentSize - baseOffset) {
                throw new IllegalArgumentException(
                    "Invalid slice [" + baseOffset + ", +" + sliceLength + ") for size " + parentSize);
            }
            this.parent = parent;
            this.baseOffset = baseOffset;
            this.sliceLength = sliceLength;
            this.readOnly = readOnly || parent.isReadOnly();
        }

        @Override
        public long getSizeBytes() {
            return sliceLength;
        }

        @Override
        public boolean isReadOnly() {
            return readOnly;
        }

        @Override
        public void read(long offset, byte[] dst, int dstOff, int len) throws IOException {
            if (offset < 0L || len < 0 || offset > sliceLength || (long) len > sliceLength - offset) {
                throw new IOException("Slice read out of range: offset=" + offset + " len=" + len);
            }
            parent.read(baseOffset + offset, dst, dstOff, len);
        }

        @Override
        public void write(long offset, byte[] src, int srcOff, int len) throws IOException {
            if (readOnly) {
                throw new IOException("Slice backend is read-only");
            }
            if (offset < 0L || len < 0 || offset > sliceLength || (long) len > sliceLength - offset) {
                throw new IOException("Slice write out of range: offset=" + offset + " len=" + len);
            }
            parent.write(baseOffset + offset, src, srcOff, len);
        }

        @Override
        public void flush() throws IOException {
            if (!readOnly) {
                parent.flush();
            }
        }

        @Override
        public void close() {
            // Owned by parent BlockBackend.
        }
    }

    /**
     * Scans a {@link VirtioBlockDevice.BlockBackend} for El Torito, GPT, and MBR partitions.
     */
    public static ScanResult scan(VirtioBlockDevice.BlockBackend backend) throws IOException {
        if (backend == null || backend.getSizeBytes() < SECTOR_512) {
            return new ScanResult(false, false, false, Collections.<PartitionInfo>emptyList(), null, null);
        }

        long totalBytes = backend.getSizeBytes();
        List<PartitionInfo> partitions = new ArrayList<PartitionInfo>();
        boolean hasIso9660 = false;
        boolean hasGpt = false;
        boolean hasMbr = false;
        PartitionInfo elToritoEsp = null;
        PartitionInfo gptEsp = null;
        PartitionInfo mbrEsp = null;

        // 1. Check GPT at LBA 1 (512B).
        if (totalBytes >= 2L * SECTOR_512) {
            byte[] gptHdr = new byte[SECTOR_512];
            backend.read(SECTOR_512, gptHdr, 0, SECTOR_512);
            if (matchesAscii(gptHdr, 0, "EFI PART")) {
                hasGpt = true;
                long partEntryLba = readU64LE(gptHdr, 72);
                int numEntries = (int) Math.min(readU32LE(gptHdr, 80), MAX_GPT_ENTRIES);
                int entrySize = (int) readU32LE(gptHdr, 84);
                if (entrySize >= 128 && entrySize <= 1024
                    && numEntries > 0
                    && partEntryLba > 0L
                    && partEntryLba <= totalBytes / SECTOR_512) {
                    long tableOffset = partEntryLba * SECTOR_512;
                    long tableBytes = (long) numEntries * entrySize;
                    if (tableOffset >= 0L && tableOffset <= totalBytes && tableBytes <= totalBytes - tableOffset) {
                        byte[] table = new byte[(int) tableBytes];
                        backend.read(tableOffset, table, 0, table.length);
                        for (int i = 0; i < numEntries; i++) {
                            int off = i * entrySize;
                            if (isAllZero(table, off, 16)) {
                                continue;
                            }
                            long firstLba = readU64LE(table, off + 32);
                            long lastLba = readU64LE(table, off + 40);
                            if (firstLba < 0L || lastLba < firstLba || lastLba >= totalBytes / SECTOR_512) {
                                continue;
                            }
                            long lbaCount = lastLba - firstLba + 1L;
                            long byteOff = firstLba * SECTOR_512;
                            long byteLen = lbaCount * SECTOR_512;
                            if (byteOff < 0L || byteLen <= 0L || byteLen > totalBytes - byteOff) {
                                continue;
                            }
                            boolean isEsp = matchesBytes(table, off, GPT_ESP_TYPE_GUID);
                            byte[] uniqueGuid = Arrays.copyOfRange(table, off + 16, off + 32);
                            PartitionInfo info = new PartitionInfo(
                                i + 1,
                                PartitionScheme.GPT,
                                firstLba,
                                lbaCount,
                                SECTOR_512,
                                byteOff,
                                byteLen,
                                isEsp,
                                uniqueGuid,
                                0);
                            partitions.add(info);
                            if (isEsp && gptEsp == null) {
                                gptEsp = info;
                            }
                        }
                    }
                }
            }
        }

        // 2. Check legacy MBR at LBA 0 (if no GPT).
        if (!hasGpt && totalBytes >= SECTOR_512) {
            byte[] mbr = new byte[SECTOR_512];
            backend.read(0L, mbr, 0, SECTOR_512);
            if ((mbr[510] & 0xFF) == 0x55 && (mbr[511] & 0xFF) == 0xAA) {
                int diskSig = (int) readU32LE(mbr, 440);
                for (int p = 0; p < 4; p++) {
                    int off = 446 + p * 16;
                    int type = mbr[off + 4] & 0xFF;
                    long firstLba = readU32LE(mbr, off + 8);
                    long count = readU32LE(mbr, off + 12);
                    if (type == 0 || type == MBR_TYPE_GPT_PROTECTIVE || count == 0L) {
                        continue;
                    }
                    long byteOff = firstLba * SECTOR_512;
                    long byteLen = count * SECTOR_512;
                    if (byteOff < 0L || byteLen <= 0L || byteOff > totalBytes || byteLen > totalBytes - byteOff) {
                        continue;
                    }
                    hasMbr = true;
                    boolean isEsp = (type == MBR_TYPE_EFI_SYSTEM);
                    PartitionInfo info = new PartitionInfo(
                        p + 1,
                        PartitionScheme.MBR,
                        firstLba,
                        count,
                        SECTOR_512,
                        byteOff,
                        byteLen,
                        isEsp,
                        null,
                        diskSig);
                    partitions.add(info);
                    if (isEsp && mbrEsp == null) {
                        mbrEsp = info;
                    }
                }
            }
        }

        // 3. Check ISO 9660 PVD (Sector 16) + El Torito Boot Record (Sectors 17..31).
        if (totalBytes >= 18L * SECTOR_2048) {
            byte[] sec = new byte[SECTOR_2048];
            backend.read(16L * SECTOR_2048, sec, 0, SECTOR_2048);
            if (matchesAscii(sec, 1, "CD001")) {
                hasIso9660 = true;
                long catalogLba = -1L;
                for (int s = 17; s < 32 && (long) (s + 1) * SECTOR_2048 <= totalBytes; s++) {
                    backend.read((long) s * SECTOR_2048, sec, 0, SECTOR_2048);
                    if (!matchesAscii(sec, 1, "CD001")) {
                        break;
                    }
                    int vdType = sec[0] & 0xFF;
                    if (vdType == 0xFF) {
                        break;
                    }
                    if (vdType == 0x00 && matchesAscii(sec, 7, "EL TORITO SPECIFICATION")) {
                        catalogLba = readU32LE(sec, 71);
                        break;
                    }
                }
                if (catalogLba > 0L && (catalogLba + 1L) * SECTOR_2048 <= totalBytes) {
                    elToritoEsp = parseElToritoCatalog(backend, catalogLba, totalBytes, gptEsp);
                    if (elToritoEsp != null) {
                        // Avoid duplicating if GPT already points to the exact same byte range, but still expose
                        // elToritoEsp separately for CD-ROM UEFI device path matching.
                        boolean dupRange = false;
                        for (int i = 0; i < partitions.size(); i++) {
                            PartitionInfo p = partitions.get(i);
                            if (p.byteOffset == elToritoEsp.byteOffset && p.byteLength == elToritoEsp.byteLength) {
                                dupRange = true;
                                break;
                            }
                        }
                        if (!dupRange) {
                            partitions.add(elToritoEsp);
                        }
                    }
                }
            }
        }

        PartitionInfo preferredEsp = (elToritoEsp != null) ? elToritoEsp : (gptEsp != null ? gptEsp : mbrEsp);
        return new ScanResult(hasIso9660, hasGpt, hasMbr, partitions, elToritoEsp, preferredEsp);
    }

    private static PartitionInfo parseElToritoCatalog(VirtioBlockDevice.BlockBackend backend, long catalogLba,
        long totalBytes, PartitionInfo gptEspFallback) throws IOException {
        byte[] cat = new byte[SECTOR_2048];
        backend.read(catalogLba * SECTOR_2048, cat, 0, SECTOR_2048);

        // Validation entry at offset 0: hdrId == 0x01, key bytes 0x55 0xAA.
        if ((cat[0] & 0xFF) != 0x01 || (cat[30] & 0xFF) != 0x55 || (cat[31] & 0xFF) != 0xAA) {
            return null;
        }
        int currentPlatform = cat[1] & 0xFF;
        int bootEntryIdx = 0;

        for (int off = 32; off + 32 <= SECTOR_2048; off += 32) {
            int tag = cat[off] & 0xFF;
            if (tag == 0x00 && isAllZero(cat, off, 32)) {
                break;
            }
            if (tag == 0x90 || tag == 0x91) {
                // Section Header Entry
                currentPlatform = cat[off + 1] & 0xFF;
                continue;
            }
            if (tag == 0x88) {
                bootEntryIdx++;
                int secCount512 = readU16LE(cat, off + 6);
                long loadRba2048 = readU32LE(cat, off + 8);
                if (currentPlatform == EL_TORITO_PLATFORM_EFI && loadRba2048 > 0L) {
                    long byteOff = loadRba2048 * SECTOR_2048;
                    if (byteOff >= totalBytes) {
                        continue;
                    }
                    long byteLen = (long) secCount512 * SECTOR_512;
                    // Some ISOs specify 0 or 1 in secCount512 for large EFI images; probe FAT BPB or GPT ESP size.
                    if (byteLen <= SECTOR_512) {
                        long probed = probeFatSizeBytes(backend, byteOff, totalBytes);
                        if (probed > 0L) {
                            byteLen = probed;
                        } else if (gptEspFallback != null && gptEspFallback.byteOffset == byteOff) {
                            byteLen = gptEspFallback.byteLength;
                        } else {
                            byteLen = Math.min(totalBytes - byteOff, 64L * 1024L * 1024L);
                        }
                    }
                    if (byteOff + byteLen > totalBytes) {
                        byteLen = totalBytes - byteOff;
                    }
                    long lbaCount2048 = (byteLen + SECTOR_2048 - 1L) / SECTOR_2048;
                    return new PartitionInfo(
                        bootEntryIdx,
                        PartitionScheme.EL_TORITO,
                        loadRba2048,
                        lbaCount2048,
                        SECTOR_2048,
                        byteOff,
                        byteLen,
                        true,
                        null,
                        0);
                }
            }
        }
        return null;
    }

    private static long probeFatSizeBytes(VirtioBlockDevice.BlockBackend backend, long offset, long totalBytes) {
        if (offset < 0L || offset + SECTOR_512 > totalBytes) {
            return -1L;
        }
        try {
            byte[] bpb = new byte[SECTOR_512];
            backend.read(offset, bpb, 0, SECTOR_512);
            int bps = readU16LE(bpb, 11);
            int spc = bpb[13] & 0xFF;
            if (bps < 512 || bps > 4096 || (bps & (bps - 1)) != 0 || spc == 0) {
                return -1L;
            }
            long tot16 = readU16LE(bpb, 19);
            long tot32 = readU32LE(bpb, 32);
            long totalSectors = (tot16 != 0L) ? tot16 : tot32;
            if (totalSectors <= 0L) {
                return -1L;
            }
            long bytes = totalSectors * bps;
            return (offset + bytes <= totalBytes) ? bytes : -1L;
        } catch (IOException ignored) {
            return -1L;
        }
    }

    private static boolean matchesAscii(byte[] buf, int off, String text) {
        byte[] want = text.getBytes(StandardCharsets.US_ASCII);
        if (off < 0 || off + want.length > buf.length) {
            return false;
        }
        for (int i = 0; i < want.length; i++) {
            if (buf[off + i] != want[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesBytes(byte[] buf, int off, byte[] want) {
        if (off < 0 || off + want.length > buf.length) {
            return false;
        }
        for (int i = 0; i < want.length; i++) {
            if (buf[off + i] != want[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAllZero(byte[] buf, int off, int len) {
        for (int i = 0; i < len; i++) {
            if (buf[off + i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static int readU16LE(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8);
    }

    private static long readU32LE(byte[] buf, int off) {
        return (buf[off] & 0xFFL) | ((buf[off + 1] & 0xFFL) << 8)
            | ((buf[off + 2] & 0xFFL) << 16)
            | ((buf[off + 3] & 0xFFL) << 24);
    }

    private static long readU64LE(byte[] buf, int off) {
        long lo = readU32LE(buf, off);
        long hi = readU32LE(buf, off + 4);
        return lo | (hi << 32);
    }
}
