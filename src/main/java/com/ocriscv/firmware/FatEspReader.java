package com.ocriscv.firmware;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.ocriscv.platform.VirtioBlockDevice;

/**
 * Pure-Java read-only FAT12 / FAT16 / FAT32 filesystem reader operating directly over a
 * {@link VirtioBlockDevice.BlockBackend} slice (such as an El Torito or GPT EFI System Partition)
 * with full VFAT Long File Name (LFN) and 8.3 Short File Name (SFN) support.
 */
public final class FatEspReader {

    private static final int ATTR_VOLUME_ID = 0x08;
    private static final int ATTR_DIRECTORY = 0x10;
    private static final int ATTR_LFN = 0x0F;
    private static final int MAX_DIR_BYTES = 4 * 1024 * 1024;

    public enum FatType {
        FAT12,
        FAT16,
        FAT32
    }

    public static final class DirEntry {

        public final String name;
        public final boolean directory;
        public final int startCluster;
        public final long size;

        DirEntry(String name, boolean directory, int startCluster, long size) {
            this.name = name;
            this.directory = directory;
            this.startCluster = startCluster;
            this.size = size;
        }
    }

    private final VirtioBlockDevice.BlockBackend backend;
    private final FatType fatType;
    private final int bytesPerSector;
    private final int sectorsPerCluster;
    private final int clusterSizeBytes;
    private final long fatOffsetBytes;
    private final long fatSizeBytes;
    private final long rootDirOffsetBytes;
    private final int rootDirSizeBytes;
    private final int rootCluster;
    private final long dataOffsetBytes;
    private final int totalClusters;

    private FatEspReader(VirtioBlockDevice.BlockBackend backend, FatType fatType, int bytesPerSector,
        int sectorsPerCluster, long fatOffsetBytes, long fatSizeBytes, long rootDirOffsetBytes, int rootDirSizeBytes,
        int rootCluster, long dataOffsetBytes, int totalClusters) {
        this.backend = backend;
        this.fatType = fatType;
        this.bytesPerSector = bytesPerSector;
        this.sectorsPerCluster = sectorsPerCluster;
        this.clusterSizeBytes = bytesPerSector * sectorsPerCluster;
        this.fatOffsetBytes = fatOffsetBytes;
        this.fatSizeBytes = fatSizeBytes;
        this.rootDirOffsetBytes = rootDirOffsetBytes;
        this.rootDirSizeBytes = rootDirSizeBytes;
        this.rootCluster = rootCluster;
        this.dataOffsetBytes = dataOffsetBytes;
        this.totalClusters = totalClusters;
    }

    /**
     * Parses a FAT12/FAT16/FAT32 Bios Parameter Block from {@code backend} and returns a reader,
     * or {@code null} if {@code backend} does not contain a valid FAT filesystem.
     */
    public static FatEspReader open(VirtioBlockDevice.BlockBackend backend) throws IOException {
        if (backend == null || backend.getSizeBytes() < 512L) {
            return null;
        }
        byte[] bpb = new byte[512];
        backend.read(0L, bpb, 0, 512);

        int bps = readU16LE(bpb, 11);
        int spc = bpb[13] & 0xFF;
        int reservedSectors = readU16LE(bpb, 14);
        int numFats = bpb[16] & 0xFF;
        int rootEntryCount = readU16LE(bpb, 17);
        long tot16 = readU16LE(bpb, 19);
        long spf16 = readU16LE(bpb, 22);
        long tot32 = readU32LE(bpb, 32);
        long spf32 = readU32LE(bpb, 36);
        int rootCluster = (int) (readU32LE(bpb, 44) & 0x0FFF_FFFFL);

        if (bps < 512 || bps > 4096 || (bps & (bps - 1)) != 0) {
            return null;
        }
        if (spc == 0 || spc > 128 || (spc & (spc - 1)) != 0) {
            return null;
        }
        if (reservedSectors == 0 || numFats == 0 || numFats > 4) {
            return null;
        }

        long totalSectors = (tot16 != 0L) ? tot16 : tot32;
        long sectorsPerFat = (spf16 != 0L) ? spf16 : spf32;
        if (totalSectors == 0L || sectorsPerFat == 0L) {
            return null;
        }

        long rootDirSectors = ((long) rootEntryCount * 32L + bps - 1L) / bps;
        long firstDataSector = (long) reservedSectors + (long) numFats * sectorsPerFat + rootDirSectors;
        if (firstDataSector >= totalSectors) {
            return null;
        }

        long dataSectors = totalSectors - firstDataSector;
        long clusterCount = dataSectors / spc;
        if (clusterCount <= 0L || clusterCount > 0x0FFF_FFF0L) {
            return null;
        }

        FatType type;
        if (clusterCount < 4085L) {
            type = FatType.FAT12;
        } else if (clusterCount < 65525L) {
            type = FatType.FAT16;
        } else {
            type = FatType.FAT32;
        }

        if (type == FatType.FAT32 && rootCluster < 2) {
            return null;
        }

        long fatOffset = (long) reservedSectors * bps;
        long fatSize = sectorsPerFat * bps;
        long rootOffset = ((long) reservedSectors + (long) numFats * sectorsPerFat) * bps;
        int rootSize = (int) Math.min(rootDirSectors * bps, MAX_DIR_BYTES);
        long dataOffset = firstDataSector * bps;

        if (fatOffset + fatSize > backend.getSizeBytes() || dataOffset > backend.getSizeBytes()) {
            return null;
        }

        return new FatEspReader(
            backend,
            type,
            bps,
            spc,
            fatOffset,
            fatSize,
            rootOffset,
            rootSize,
            rootCluster,
            dataOffset,
            (int) clusterCount);
    }

    public FatType getFatType() {
        return fatType;
    }

    public boolean exists(String path) throws IOException {
        return resolvePath(path) != null;
    }

    public List<DirEntry> listDirectory(String path) throws IOException {
        List<String> segments = splitPath(path);
        if (segments.isEmpty()) {
            return parseDirectoryEntries(readRootDirectoryBytes(), fatType);
        }
        DirEntry entry = resolvePath(path);
        if (entry == null || !entry.directory) {
            return null;
        }
        return parseDirectoryEntries(readClusterChain(entry.startCluster, MAX_DIR_BYTES), fatType);
    }

    /**
     * Reads a file by path (accepting {@code /} or {@code \}, case-insensitive), returning {@code null}
     * if not found or if the target is a directory.
     */
    public byte[] readFile(String path, int maxBytes) throws IOException {
        DirEntry entry = resolvePath(path);
        if (entry == null || entry.directory) {
            return null;
        }
        if (entry.size > maxBytes) {
            throw new IOException("FAT file " + path + " (" + entry.size + " bytes) exceeds limit " + maxBytes);
        }
        if (entry.size == 0L) {
            return new byte[0];
        }
        return readClusterChain(entry.startCluster, (int) entry.size);
    }

    private DirEntry resolvePath(String path) throws IOException {
        List<String> segments = splitPath(path);
        if (segments.isEmpty()) {
            return new DirEntry("", true, rootCluster, 0L);
        }
        List<DirEntry> current = parseDirectoryEntries(readRootDirectoryBytes(), fatType);
        DirEntry matched = null;
        for (int i = 0; i < segments.size(); i++) {
            String want = segments.get(i);
            matched = null;
            for (int j = 0; j < current.size(); j++) {
                DirEntry e = current.get(j);
                if (e.name.equalsIgnoreCase(want)) {
                    matched = e;
                    break;
                }
            }
            if (matched == null) {
                return null;
            }
            if (i + 1 < segments.size()) {
                if (!matched.directory) {
                    return null;
                }
                current = parseDirectoryEntries(readClusterChain(matched.startCluster, MAX_DIR_BYTES), fatType);
            }
        }
        return matched;
    }

    private byte[] readRootDirectoryBytes() throws IOException {
        if (fatType == FatType.FAT32) {
            return readClusterChain(rootCluster, MAX_DIR_BYTES);
        }
        if (rootDirSizeBytes <= 0 || rootDirOffsetBytes + rootDirSizeBytes > backend.getSizeBytes()) {
            return new byte[0];
        }
        byte[] buf = new byte[rootDirSizeBytes];
        backend.read(rootDirOffsetBytes, buf, 0, rootDirSizeBytes);
        return buf;
    }

    private byte[] readClusterChain(int startCluster, int maxOrExactBytes) throws IOException {
        if (startCluster < 2) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxOrExactBytes, 65536));
        byte[] clusterBuf = new byte[clusterSizeBytes];
        int cluster = startCluster;
        int maxHops = Math.min(totalClusters + 2, 1_048_576);

        for (int hop = 0; hop < maxHops && out.size() < maxOrExactBytes; hop++) {
            if (cluster < 2 || cluster >= totalClusters + 2) {
                break;
            }
            long clusterOff = dataOffsetBytes + (long) (cluster - 2) * clusterSizeBytes;
            if (clusterOff < 0L || clusterOff >= backend.getSizeBytes()) {
                break;
            }
            int avail = (int) Math.min(clusterSizeBytes, backend.getSizeBytes() - clusterOff);
            backend.read(clusterOff, clusterBuf, 0, avail);
            int toCopy = Math.min(avail, maxOrExactBytes - out.size());
            out.write(clusterBuf, 0, toCopy);
            if (out.size() >= maxOrExactBytes) {
                break;
            }
            int next = readFatEntry(cluster);
            if (isEndOfChain(next) || next == cluster) {
                break;
            }
            cluster = next;
        }
        return out.toByteArray();
    }

    private int readFatEntry(int cluster) throws IOException {
        if (fatType == FatType.FAT12) {
            long off = fatOffsetBytes + ((long) cluster * 3L) / 2L;
            if (off + 2L > fatOffsetBytes + fatSizeBytes) {
                return 0xFFF;
            }
            byte[] b = new byte[2];
            backend.read(off, b, 0, 2);
            int val = readU16LE(b, 0);
            return ((cluster & 1) != 0) ? ((val >>> 4) & 0xFFF) : (val & 0xFFF);
        }
        if (fatType == FatType.FAT16) {
            long off = fatOffsetBytes + (long) cluster * 2L;
            if (off + 2L > fatOffsetBytes + fatSizeBytes) {
                return 0xFFFF;
            }
            byte[] b = new byte[2];
            backend.read(off, b, 0, 2);
            return readU16LE(b, 0);
        }
        long off = fatOffsetBytes + (long) cluster * 4L;
        if (off + 4L > fatOffsetBytes + fatSizeBytes) {
            return 0x0FFF_FFFF;
        }
        byte[] b = new byte[4];
        backend.read(off, b, 0, 4);
        return (int) (readU32LE(b, 0) & 0x0FFF_FFFFL);
    }

    private boolean isEndOfChain(int next) {
        if (fatType == FatType.FAT12) {
            return next >= 0xFF8 || next < 2;
        }
        if (fatType == FatType.FAT16) {
            return next >= 0xFFF8 || next < 2;
        }
        return next >= 0x0FFF_FFF8 || next < 2;
    }

    private static List<DirEntry> parseDirectoryEntries(byte[] buf, FatType fatType) {
        List<DirEntry> result = new ArrayList<DirEntry>();
        List<String> lfnParts = new ArrayList<String>();

        for (int off = 0; off + 32 <= buf.length; off += 32) {
            int first = buf[off] & 0xFF;
            if (first == 0x00) {
                break;
            }
            if (first == 0xE5) {
                lfnParts.clear();
                continue;
            }
            int attr = buf[off + 11] & 0xFF;
            if (attr == ATTR_LFN) {
                lfnParts.add(0, decodeLfnPart(buf, off));
                continue;
            }
            if ((attr & ATTR_VOLUME_ID) != 0) {
                lfnParts.clear();
                continue;
            }

            String name;
            if (!lfnParts.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < lfnParts.size(); i++) {
                    sb.append(lfnParts.get(i));
                }
                name = sb.toString();
                lfnParts.clear();
            } else {
                name = decodeShortName(buf, off);
            }

            if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
                continue;
            }

            boolean isDir = (attr & ATTR_DIRECTORY) != 0;
            int clLo = readU16LE(buf, off + 26);
            int clHi = (fatType == FatType.FAT32) ? readU16LE(buf, off + 20) : 0;
            int startCluster = ((clHi << 16) | clLo) & 0x0FFF_FFFF;
            long size = readU32LE(buf, off + 28);
            result.add(new DirEntry(name, isDir, startCluster, size));
        }
        return result;
    }

    private static String decodeLfnPart(byte[] buf, int off) {
        int[] offsets = new int[] { 1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30 };
        StringBuilder sb = new StringBuilder(13);
        for (int i = 0; i < offsets.length; i++) {
            int ch = readU16LE(buf, off + offsets[i]);
            if (ch == 0x0000 || ch == 0xFFFF) {
                break;
            }
            sb.append((char) ch);
        }
        return sb.toString();
    }

    private static String decodeShortName(byte[] buf, int off) {
        String base = new String(buf, off, 8, StandardCharsets.ISO_8859_1).trim();
        String ext = new String(buf, off + 8, 3, StandardCharsets.ISO_8859_1).trim();
        int ntRes = buf[off + 12] & 0xFF;
        if ((ntRes & 0x08) != 0) {
            base = base.toLowerCase(Locale.ROOT);
        }
        if ((ntRes & 0x10) != 0) {
            ext = ext.toLowerCase(Locale.ROOT);
        }
        return ext.isEmpty() ? base : (base + "." + ext);
    }

    private static List<String> splitPath(String raw) {
        List<String> out = new ArrayList<String>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        String norm = raw.replace('\\', '/');
        String[] parts = norm.split("/");
        for (int i = 0; i < parts.length; i++) {
            String s = parts[i].trim();
            if (!s.isEmpty() && !".".equals(s)) {
                out.add(s);
            }
        }
        return out;
    }

    private static int readU16LE(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8);
    }

    private static long readU32LE(byte[] buf, int off) {
        return (buf[off] & 0xFFL) | ((buf[off + 1] & 0xFFL) << 8)
            | ((buf[off + 2] & 0xFFL) << 16)
            | ((buf[off + 3] & 0xFFL) << 24);
    }
}
