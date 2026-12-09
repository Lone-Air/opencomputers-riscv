package com.ocriscv.optical;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeMap;

import net.minecraft.nbt.NBTTagCompound;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;

/**
 * Pure-Java read-only ISO 9660 (ECMA-119) {@link FileSystem} with Joliet (UTF-16BE SVD) and Rock Ridge ({@code NM} /
 * {@code CE}) long-filename support, backed by {@link RandomAccessFile} for O(1) RAM usage even on 4.7 GB DVD and
 * 8.5 GB EVD images.
 *
 * <p>
 * If the backing file is not a valid ISO 9660 image (for example, a raw flat RV64 kernel/ELF dropped as a
 * {@code .iso}), it is gracefully exposed as a read-only filesystem containing {@code /boot/kernel.bin} and
 * {@code /image.iso} backed directly by the raw file.
 */
public class Iso9660FileSystem implements FileSystem {

    private static final int DEFAULT_SECTOR_SIZE = 2048;
    private static final int VOLUME_DESCRIPTOR_START_SECTOR = 16;
    private static final int MAX_VOLUME_DESCRIPTORS = 64;
    private static final int MAX_DIRECTORY_BYTES = 16 * 1024 * 1024;
    private static final int MAX_CE_HOPS = 8;

    private static final byte VD_TYPE_PRIMARY = 1;
    private static final byte VD_TYPE_SUPPLEMENTARY = 2;
    private static final byte VD_TYPE_TERMINATOR = (byte) 0xFF;

    private static final int FLAG_DIRECTORY = 0x02;
    private static final int FLAG_MULTI_EXTENT = 0x80;

    private final File isoFile;
    private final long fileLength;
    private final long fileLastModified;

    private final boolean validIso9660;
    private final boolean useJoliet;
    private final boolean useRockRidge;
    private final int logicalBlockSize;
    private final int suspSkipBytes;
    private final IsoNode rootNode;

    private RandomAccessFile raf;
    private final Map<Integer, Handle> handles = new HashMap<Integer, Handle>();
    private int nextHandleId = 1;

    public Iso9660FileSystem(File isoFile) {
        this.isoFile = isoFile;
        if (isoFile == null || !isoFile.isFile()) {
            this.fileLength = 0L;
            this.fileLastModified = 0L;
            this.validIso9660 = false;
            this.useJoliet = false;
            this.useRockRidge = false;
            this.logicalBlockSize = DEFAULT_SECTOR_SIZE;
            this.suspSkipBytes = 0;
            this.rootNode = IsoNode.createVirtualDirectory("", 0L);
            return;
        }

        this.fileLength = isoFile.length();
        this.fileLastModified = isoFile.lastModified();

        IsoHeader header = probeIsoHeader(isoFile, this.fileLength);
        if (header == null) {
            this.validIso9660 = false;
            this.useJoliet = false;
            this.useRockRidge = false;
            this.logicalBlockSize = DEFAULT_SECTOR_SIZE;
            this.suspSkipBytes = 0;
            this.rootNode = buildRawFallbackTree(this.fileLength, this.fileLastModified);
        } else {
            this.validIso9660 = true;
            this.useJoliet = header.useJoliet;
            this.useRockRidge = header.useRockRidge;
            this.logicalBlockSize = header.logicalBlockSize;
            this.suspSkipBytes = header.suspSkipBytes;
            this.rootNode = IsoNode
                .createIsoDirectory("", header.rootExtentOffset, header.rootExtentLength, header.rootLastModified);
        }
    }

    /**
     * Returns {@code true} if the backing file was parsed as a valid ISO 9660 image, or {@code false} if raw fallback
     * mode is active.
     */
    public boolean isIso9660() {
        return this.validIso9660;
    }

    /**
     * Returns the backing host {@code .iso} file, or {@code null} if unavailable.
     */
    public File getIsoFile() {
        return this.isoFile;
    }

    @Override
    public boolean isReadOnly() {
        return true;
    }

    @Override
    public long spaceTotal() {
        return this.fileLength;
    }

    @Override
    public long spaceUsed() {
        return this.fileLength;
    }

    @Override
    public synchronized boolean exists(String path) {
        return resolveNode(path) != null;
    }

    @Override
    public synchronized boolean isDirectory(String path) {
        IsoNode node = resolveNode(path);
        return node != null && node.directory;
    }

    @Override
    public synchronized long size(String path) {
        IsoNode node = resolveNode(path);
        if (node == null || node.directory) {
            return 0L;
        }
        return node.totalLength;
    }

    @Override
    public synchronized long lastModified(String path) {
        IsoNode node = resolveNode(path);
        return node != null ? node.lastModified : 0L;
    }

    @Override
    public synchronized String[] list(String path) {
        IsoNode node = resolveNode(path);
        if (node == null || !node.directory) {
            return null;
        }
        ensureChildrenLoaded(node);
        List<String> names = new ArrayList<String>(node.children.size());
        for (Map.Entry<String, IsoNode> entry : node.children.entrySet()) {
            IsoNode child = entry.getValue();
            names.add(child.directory ? entry.getKey() + "/" : entry.getKey());
        }
        Collections.sort(names);
        return names.toArray(new String[names.size()]);
    }

    @Override
    public boolean delete(String path) {
        return false;
    }

    @Override
    public boolean makeDirectory(String path) {
        return false;
    }

    @Override
    public boolean rename(String from, String to) throws FileNotFoundException {
        return false;
    }

    @Override
    public boolean setLastModified(String path, long time) {
        return false;
    }

    @Override
    public synchronized int open(String path, Mode mode) throws FileNotFoundException {
        if (mode != Mode.Read) {
            throw new FileNotFoundException("read-only filesystem");
        }
        IsoNode node = resolveNode(path);
        if (node == null || node.directory) {
            throw new FileNotFoundException(path != null ? path : "");
        }
        if (this.isoFile == null || !this.isoFile.isFile()) {
            throw new FileNotFoundException(path != null ? path : "");
        }
        int id = allocateHandleId();
        this.handles.put(Integer.valueOf(id), new IsoReadHandle(id, node));
        return id;
    }

    @Override
    public synchronized Handle getHandle(int id) {
        return this.handles.get(Integer.valueOf(id));
    }

    @Override
    public synchronized void close() {
        List<Handle> openHandles = new ArrayList<Handle>(this.handles.values());
        for (Handle handle : openHandles) {
            handle.close();
        }
        this.handles.clear();
        closeRaf();
    }

    @Override
    public void load(NBTTagCompound nbt) {
        // Read-only image; no persistent component state.
    }

    @Override
    public void save(NBTTagCompound nbt) {
        // Read-only image; no persistent component state.
    }

    // -------------------------------------------------------------------------
    // Tree resolution & lazy ISO 9660 directory parsing
    // -------------------------------------------------------------------------

    private IsoNode resolveNode(String rawPath) {
        List<String> segments = normalizePathSegments(rawPath);
        if (segments == null) {
            return null;
        }
        IsoNode current = this.rootNode;
        for (String segment : segments) {
            if (!current.directory) {
                return null;
            }
            ensureChildrenLoaded(current);
            IsoNode next = current.children.get(segment);
            if (next == null) {
                next = current.lowerChildren.get(segment.toLowerCase(Locale.ROOT));
            }
            if (next == null) {
                return null;
            }
            current = next;
        }
        return current;
    }

    private void ensureChildrenLoaded(IsoNode dir) {
        if (!dir.directory || dir.childrenLoaded) {
            return;
        }
        dir.childrenLoaded = true;
        if (!this.validIso9660 || dir.extents.isEmpty()) {
            return;
        }
        Extent extent = dir.extents.get(0);
        if (extent.length <= 0L || extent.offset < 0L || extent.offset >= this.fileLength) {
            return;
        }
        int readLen = (int) Math.min(Math.min(extent.length, this.fileLength - extent.offset), MAX_DIRECTORY_BYTES);
        if (readLen <= 0) {
            return;
        }

        byte[] buf = new byte[readLen];
        try {
            RandomAccessFile file = getOrOpenRaf();
            if (file == null) {
                return;
            }
            file.seek(extent.offset);
            readFullySafe(file, buf, 0, readLen);
            parseDirectoryBuffer(file, dir, buf, readLen);
        } catch (IOException ignored) {
            // Leave partially parsed or empty directory on I/O failure.
        }
    }

    private void parseDirectoryBuffer(RandomAccessFile file, IsoNode parentDir, byte[] buf, int length) {
        int pos = 0;
        String pendingMultiName = null;
        List<Extent> pendingMultiExtents = null;
        long pendingMultiTotal = 0L;
        long pendingMultiTime = 0L;

        while (pos < length) {
            int recordLen = buf[pos] & 0xFF;
            if (recordLen == 0) {
                // Zero-padding to the next logical block boundary.
                int nextSector = ((pos / this.logicalBlockSize) + 1) * this.logicalBlockSize;
                if (nextSector <= pos) {
                    break;
                }
                pos = nextSector;
                continue;
            }
            if (pos + recordLen > length || recordLen < 34) {
                break;
            }

            int earLen = buf[pos + 1] & 0xFF;
            long extentLba = readU32LE(buf, pos + 2);
            long dataLen = readU32LE(buf, pos + 10);
            long recordTime = parseDirectoryDate(buf, pos + 18, this.fileLastModified);
            int flags = buf[pos + 25] & 0xFF;
            int nameLen = buf[pos + 32] & 0xFF;

            if (33 + nameLen > recordLen) {
                pos += recordLen;
                continue;
            }

            // Skip "." (0x00) and ".." (0x01) directory entries.
            if (nameLen == 1 && (buf[pos + 33] == 0x00 || buf[pos + 33] == 0x01)) {
                pos += recordLen;
                continue;
            }

            boolean isDir = (flags & FLAG_DIRECTORY) != 0;
            boolean isMultiExtent = (flags & FLAG_MULTI_EXTENT) != 0;

            String name = null;
            if (this.useRockRidge) {
                int suStart = pos + 33 + nameLen + ((nameLen & 1) == 0 ? 1 : 0) + this.suspSkipBytes;
                int suEnd = pos + recordLen;
                if (suStart < suEnd) {
                    name = extractRockRidgeName(file, buf, suStart, suEnd, this.logicalBlockSize);
                }
            }
            if (name == null || name.isEmpty()) {
                name = decodeIsoFilename(buf, pos + 33, nameLen, this.useJoliet, isDir);
            }

            long byteOffset = (extentLba + earLen) * (long) this.logicalBlockSize;

            if (name != null && !name.isEmpty() && !".".equals(name) && !"..".equals(name) && name.indexOf('/') < 0) {
                if (isDir) {
                    // Flush any stale multi-extent state.
                    pendingMultiName = null;
                    pendingMultiExtents = null;
                    IsoNode childDir = IsoNode.createIsoDirectory(name, byteOffset, dataLen, recordTime);
                    addChild(parentDir, name, childDir);
                } else if (isMultiExtent) {
                    if (pendingMultiName == null || !pendingMultiName.equals(name)) {
                        pendingMultiName = name;
                        pendingMultiExtents = new ArrayList<Extent>();
                        pendingMultiTotal = 0L;
                        pendingMultiTime = recordTime;
                    }
                    pendingMultiExtents.add(new Extent(byteOffset, dataLen));
                    pendingMultiTotal += dataLen;
                } else {
                    List<Extent> extents;
                    long total;
                    long mtime;
                    if (pendingMultiName != null && pendingMultiName.equals(name) && pendingMultiExtents != null) {
                        extents = pendingMultiExtents;
                        extents.add(new Extent(byteOffset, dataLen));
                        total = pendingMultiTotal + dataLen;
                        mtime = pendingMultiTime;
                        pendingMultiName = null;
                        pendingMultiExtents = null;
                    } else {
                        pendingMultiName = null;
                        pendingMultiExtents = null;
                        extents = Collections.singletonList(new Extent(byteOffset, dataLen));
                        total = dataLen;
                        mtime = recordTime;
                    }
                    IsoNode childFile = IsoNode.createIsoFile(name, extents, total, mtime);
                    addChild(parentDir, name, childFile);
                }
            }

            pos += recordLen;
        }
    }

    private static void addChild(IsoNode parent, String name, IsoNode child) {
        parent.children.put(name, child);
        String lower = name.toLowerCase(Locale.ROOT);
        if (!parent.lowerChildren.containsKey(lower)) {
            parent.lowerChildren.put(lower, child);
        }
    }

    // -------------------------------------------------------------------------
    // Volume Descriptor & SUSP/Rock Ridge probing
    // -------------------------------------------------------------------------

    private static IsoHeader probeIsoHeader(File file, long fileLength) {
        long pvdOffset = (long) VOLUME_DESCRIPTOR_START_SECTOR * DEFAULT_SECTOR_SIZE;
        if (fileLength < pvdOffset + DEFAULT_SECTOR_SIZE) {
            return null;
        }
        RandomAccessFile probe = null;
        try {
            probe = new RandomAccessFile(file, "r");
            byte[] sector = new byte[DEFAULT_SECTOR_SIZE];

            // Verify "CD001" magic at sector 16 (offset 32768 + 1).
            probe.seek(pvdOffset);
            if (readFullySafe(probe, sector, 0, DEFAULT_SECTOR_SIZE) < 7) {
                return null;
            }
            if (!hasIsoMagic(sector)) {
                return null;
            }

            RootDescriptor pvdRoot = null;
            RootDescriptor jolietRoot = null;

            for (int i = 0; i < MAX_VOLUME_DESCRIPTORS; i++) {
                long offset = (long) (VOLUME_DESCRIPTOR_START_SECTOR + i) * DEFAULT_SECTOR_SIZE;
                if (offset + DEFAULT_SECTOR_SIZE > fileLength) {
                    break;
                }
                if (i > 0) {
                    probe.seek(offset);
                    if (readFullySafe(probe, sector, 0, DEFAULT_SECTOR_SIZE) < 190) {
                        break;
                    }
                    if (!hasIsoMagic(sector)) {
                        break;
                    }
                }

                byte type = sector[0];
                if (type == VD_TYPE_TERMINATOR) {
                    break;
                }
                if (type == VD_TYPE_PRIMARY && pvdRoot == null) {
                    pvdRoot = parseRootDescriptor(sector, file.lastModified());
                } else if (type == VD_TYPE_SUPPLEMENTARY && jolietRoot == null && isJolietDescriptor(sector)) {
                    jolietRoot = parseRootDescriptor(sector, file.lastModified());
                }
            }

            if (pvdRoot == null && jolietRoot == null) {
                return null;
            }

            // Prefer Rock Ridge on PVD if present (preserves POSIX filenames), otherwise Joliet SVD, otherwise PVD.
            if (pvdRoot != null) {
                RockRidgeProbe rr = probeRockRidge(probe, pvdRoot, fileLength);
                if (rr.detected) {
                    return new IsoHeader(
                        pvdRoot.logicalBlockSize,
                        pvdRoot.extentOffset,
                        pvdRoot.extentLength,
                        pvdRoot.lastModified,
                        false,
                        true,
                        rr.skipBytes);
                }
            }

            if (jolietRoot != null) {
                return new IsoHeader(
                    jolietRoot.logicalBlockSize,
                    jolietRoot.extentOffset,
                    jolietRoot.extentLength,
                    jolietRoot.lastModified,
                    true,
                    false,
                    0);
            }

            return new IsoHeader(
                pvdRoot.logicalBlockSize,
                pvdRoot.extentOffset,
                pvdRoot.extentLength,
                pvdRoot.lastModified,
                false,
                false,
                0);
        } catch (IOException ignored) {
            return null;
        } finally {
            if (probe != null) {
                try {
                    probe.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private static boolean hasIsoMagic(byte[] sector) {
        return sector.length >= 6 && sector[1] == 'C'
            && sector[2] == 'D'
            && sector[3] == '0'
            && sector[4] == '0'
            && sector[5] == '1';
    }

    private static boolean isJolietDescriptor(byte[] sector) {
        // Joliet UCS-2 escape sequences in bytes 88..119: %/@ (Level 1), %/C (Level 2), %/E (Level 3).
        for (int i = 88; i <= 117; i++) {
            if (sector[i] == 0x25 && sector[i + 1] == 0x2F) {
                byte level = sector[i + 2];
                if (level == 0x40 || level == 0x43 || level == 0x45) {
                    return true;
                }
            }
        }
        return false;
    }

    private static RootDescriptor parseRootDescriptor(byte[] sector, long fallbackTime) {
        int blockSize = readU16LE(sector, 128);
        if (blockSize < 512 || blockSize > 65536 || (blockSize & (blockSize - 1)) != 0) {
            blockSize = DEFAULT_SECTOR_SIZE;
        }
        int rootOffset = 156;
        int rootRecordLen = sector[rootOffset] & 0xFF;
        if (rootRecordLen < 34) {
            return null;
        }
        int earLen = sector[rootOffset + 1] & 0xFF;
        long rootLba = readU32LE(sector, rootOffset + 2);
        long rootLen = readU32LE(sector, rootOffset + 10);
        long rootTime = parseDirectoryDate(sector, rootOffset + 18, fallbackTime);
        long byteOffset = (rootLba + earLen) * (long) blockSize;
        return new RootDescriptor(blockSize, byteOffset, rootLen, rootTime);
    }

    private static RockRidgeProbe probeRockRidge(RandomAccessFile raf, RootDescriptor root, long fileLength) {
        if (root.extentOffset < 0L || root.extentOffset >= fileLength || root.extentLength <= 0L) {
            return new RockRidgeProbe(false, 0);
        }
        int sampleLen = (int) Math.min(Math.min(root.extentLength, fileLength - root.extentOffset), 8192L);
        byte[] buf = new byte[sampleLen];
        try {
            raf.seek(root.extentOffset);
            int read = readFullySafe(raf, buf, 0, sampleLen);
            int pos = 0;
            boolean detected = false;
            int skipBytes = 0;

            while (pos < read) {
                int recordLen = buf[pos] & 0xFF;
                if (recordLen == 0) {
                    int next = ((pos / root.logicalBlockSize) + 1) * root.logicalBlockSize;
                    if (next <= pos) {
                        break;
                    }
                    pos = next;
                    continue;
                }
                if (pos + recordLen > read || recordLen < 34) {
                    break;
                }
                int nameLen = buf[pos + 32] & 0xFF;
                int suStart = pos + 33 + nameLen + ((nameLen & 1) == 0 ? 1 : 0);
                int suEnd = pos + recordLen;

                boolean isDotEntry = nameLen == 1 && buf[pos + 33] == 0x00;
                int cur = isDotEntry ? suStart : suStart + skipBytes;
                while (cur + 4 <= suEnd) {
                    byte s0 = buf[cur];
                    byte s1 = buf[cur + 1];
                    int eLen = buf[cur + 2] & 0xFF;
                    if (eLen < 4 || cur + eLen > suEnd) {
                        break;
                    }
                    if (s0 == 'S' && s1 == 'P'
                        && eLen >= 7
                        && (buf[cur + 4] & 0xFF) == 0xBE
                        && (buf[cur + 5] & 0xFF) == 0xEF) {
                        detected = true;
                        skipBytes = buf[cur + 6] & 0xFF;
                    } else if ((s0 == 'N' && s1 == 'M') || (s0 == 'R' && s1 == 'R') || (s0 == 'P' && s1 == 'X')) {
                        detected = true;
                    } else if (s0 == 'S' && s1 == 'T') {
                        break;
                    }
                    cur += eLen;
                }
                if (detected) {
                    return new RockRidgeProbe(true, skipBytes);
                }
                pos += recordLen;
            }
            return new RockRidgeProbe(false, 0);
        } catch (IOException ignored) {
            return new RockRidgeProbe(false, 0);
        }
    }

    private static String extractRockRidgeName(RandomAccessFile file, byte[] buf, int start, int end, int blockSize) {
        StringBuilder name = new StringBuilder();
        byte[] currentBuf = buf;
        int cur = start;
        int limit = end;
        int hops = 0;

        while (true) {
            long ceLba = -1L;
            long ceOffset = 0L;
            int ceLength = 0;

            while (cur + 4 <= limit) {
                byte s0 = currentBuf[cur];
                byte s1 = currentBuf[cur + 1];
                int eLen = currentBuf[cur + 2] & 0xFF;
                if (eLen < 4 || cur + eLen > limit) {
                    break;
                }
                if (s0 == 'N' && s1 == 'M' && eLen >= 5) {
                    int flags = currentBuf[cur + 4] & 0xFF;
                    if ((flags & 0x06) == 0 && eLen > 5) {
                        name.append(new String(currentBuf, cur + 5, eLen - 5, StandardCharsets.UTF_8));
                    }
                } else if (s0 == 'C' && s1 == 'E' && eLen >= 28) {
                    ceLba = readU32LE(currentBuf, cur + 4);
                    ceOffset = readU32LE(currentBuf, cur + 12);
                    ceLength = (int) Math.min(readU32LE(currentBuf, cur + 20), 65536L);
                } else if (s0 == 'S' && s1 == 'T') {
                    break;
                }
                cur += eLen;
            }

            if (ceLba < 0L || ceLength <= 0 || hops >= MAX_CE_HOPS || file == null) {
                break;
            }
            hops++;
            byte[] nextBuf = new byte[ceLength];
            try {
                file.seek(ceLba * (long) blockSize + ceOffset);
                int read = readFullySafe(file, nextBuf, 0, ceLength);
                if (read < 4) {
                    break;
                }
                currentBuf = nextBuf;
                cur = 0;
                limit = read;
            } catch (IOException ignored) {
                break;
            }
        }

        return name.length() > 0 ? name.toString() : null;
    }

    private static String decodeIsoFilename(byte[] buf, int offset, int length, boolean joliet, boolean isDir) {
        if (length <= 0) {
            return "";
        }
        String raw;
        if (joliet) {
            int evenLen = length & ~1;
            raw = new String(buf, offset, evenLen, StandardCharsets.UTF_16BE);
        } else {
            raw = new String(buf, offset, length, StandardCharsets.ISO_8859_1);
        }
        // Strip ISO 9660 ";1" (or ";version") suffix.
        int semi = raw.lastIndexOf(';');
        if (semi >= 0) {
            raw = raw.substring(0, semi);
        }
        // In standard ISO 9660, files without an extension carry a trailing dot before ";1".
        if (!joliet && !isDir && raw.endsWith(".")) {
            raw = raw.substring(0, raw.length() - 1);
        }
        return raw;
    }

    private static IsoNode buildRawFallbackTree(long fileLength, long lastModified) {
        IsoNode root = IsoNode.createVirtualDirectory("", lastModified);
        IsoNode bootDir = IsoNode.createVirtualDirectory("boot", lastModified);
        List<Extent> fullFileExtent = Collections.singletonList(new Extent(0L, fileLength));
        IsoNode kernelFile = IsoNode.createIsoFile("kernel.bin", fullFileExtent, fileLength, lastModified);
        IsoNode imageFile = IsoNode.createIsoFile("image.iso", fullFileExtent, fileLength, lastModified);

        addChild(bootDir, "kernel.bin", kernelFile);
        addChild(root, "boot", bootDir);
        addChild(root, "image.iso", imageFile);
        return root;
    }

    // -------------------------------------------------------------------------
    // Binary & date helpers
    // -------------------------------------------------------------------------

    private RandomAccessFile getOrOpenRaf() throws IOException {
        if (this.isoFile == null || !this.isoFile.isFile()) {
            return null;
        }
        if (this.raf == null) {
            this.raf = new RandomAccessFile(this.isoFile, "r");
        }
        return this.raf;
    }

    private void closeRaf() {
        if (this.raf != null) {
            try {
                this.raf.close();
            } catch (IOException ignored) {}
            this.raf = null;
        }
    }

    private int allocateHandleId() {
        int id = this.nextHandleId++;
        if (this.nextHandleId <= 0) {
            this.nextHandleId = 1;
        }
        return id;
    }

    private static int readU16LE(byte[] buf, int offset) {
        return (buf[offset] & 0xFF) | ((buf[offset + 1] & 0xFF) << 8);
    }

    private static long readU32LE(byte[] buf, int offset) {
        return (buf[offset] & 0xFFL) | ((buf[offset + 1] & 0xFFL) << 8)
            | ((buf[offset + 2] & 0xFFL) << 16)
            | ((buf[offset + 3] & 0xFFL) << 24);
    }

    private static int readFullySafe(RandomAccessFile raf, byte[] dst, int offset, int length) throws IOException {
        int total = 0;
        while (total < length) {
            int n = raf.read(dst, offset + total, length - total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    private static long parseDirectoryDate(byte[] buf, int offset, long fallback) {
        int year = (buf[offset] & 0xFF) + 1900;
        int month = buf[offset + 1] & 0xFF;
        int day = buf[offset + 2] & 0xFF;
        int hour = buf[offset + 3] & 0xFF;
        int minute = buf[offset + 4] & 0xFF;
        int second = buf[offset + 5] & 0xFF;
        int tzQuarterHours = buf[offset + 6]; // signed

        if (month < 1 || month > 12 || day < 1 || day > 31) {
            return fallback;
        }
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        cal.clear();
        cal.set(year, month - 1, day, hour, minute, second);
        long millis = cal.getTimeInMillis();
        millis -= tzQuarterHours * 15L * 60L * 1000L;
        return millis;
    }

    private static List<String> normalizePathSegments(String rawPath) {
        if (rawPath == null) {
            return null;
        }
        String replaced = rawPath.replace('\\', '/');
        String[] rawSegments = replaced.split("/");
        List<String> segments = new ArrayList<String>(rawSegments.length);
        for (String seg : rawSegments) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                if (segments.isEmpty()) {
                    return null;
                }
                segments.remove(segments.size() - 1);
            } else {
                segments.add(seg);
            }
        }
        return segments;
    }

    // -------------------------------------------------------------------------
    // Internal data structures & streaming ReadHandle
    // -------------------------------------------------------------------------

    private static final class Extent {

        final long offset;
        final long length;

        Extent(long offset, long length) {
            this.offset = offset;
            this.length = length;
        }
    }

    private static final class RootDescriptor {

        final int logicalBlockSize;
        final long extentOffset;
        final long extentLength;
        final long lastModified;

        RootDescriptor(int logicalBlockSize, long extentOffset, long extentLength, long lastModified) {
            this.logicalBlockSize = logicalBlockSize;
            this.extentOffset = extentOffset;
            this.extentLength = extentLength;
            this.lastModified = lastModified;
        }
    }

    private static final class RockRidgeProbe {

        final boolean detected;
        final int skipBytes;

        RockRidgeProbe(boolean detected, int skipBytes) {
            this.detected = detected;
            this.skipBytes = skipBytes;
        }
    }

    private static final class IsoHeader {

        final int logicalBlockSize;
        final long rootExtentOffset;
        final long rootExtentLength;
        final long rootLastModified;
        final boolean useJoliet;
        final boolean useRockRidge;
        final int suspSkipBytes;

        IsoHeader(int logicalBlockSize, long rootExtentOffset, long rootExtentLength, long rootLastModified,
            boolean useJoliet, boolean useRockRidge, int suspSkipBytes) {
            this.logicalBlockSize = logicalBlockSize;
            this.rootExtentOffset = rootExtentOffset;
            this.rootExtentLength = rootExtentLength;
            this.rootLastModified = rootLastModified;
            this.useJoliet = useJoliet;
            this.useRockRidge = useRockRidge;
            this.suspSkipBytes = suspSkipBytes;
        }
    }

    private static final class IsoNode {

        final String name;
        final boolean directory;
        final List<Extent> extents;
        final long totalLength;
        final long lastModified;
        final Map<String, IsoNode> children;
        final Map<String, IsoNode> lowerChildren;
        boolean childrenLoaded;

        private IsoNode(String name, boolean directory, List<Extent> extents, long totalLength, long lastModified,
            boolean childrenLoaded) {
            this.name = name;
            this.directory = directory;
            this.extents = extents;
            this.totalLength = totalLength;
            this.lastModified = lastModified;
            this.childrenLoaded = childrenLoaded;
            if (directory) {
                this.children = new TreeMap<String, IsoNode>();
                this.lowerChildren = new HashMap<String, IsoNode>();
            } else {
                this.children = Collections.emptyMap();
                this.lowerChildren = Collections.emptyMap();
            }
        }

        static IsoNode createIsoDirectory(String name, long extentOffset, long extentLength, long lastModified) {
            return new IsoNode(
                name,
                true,
                Collections.singletonList(new Extent(extentOffset, extentLength)),
                extentLength,
                lastModified,
                false);
        }

        static IsoNode createVirtualDirectory(String name, long lastModified) {
            return new IsoNode(name, true, Collections.<Extent>emptyList(), 0L, lastModified, true);
        }

        static IsoNode createIsoFile(String name, List<Extent> extents, long totalLength, long lastModified) {
            return new IsoNode(name, false, extents, totalLength, lastModified, true);
        }
    }

    private final class IsoReadHandle implements Handle {

        private final int id;
        private final IsoNode node;
        private long position;
        private boolean closed;

        IsoReadHandle(int id, IsoNode node) {
            this.id = id;
            this.node = node;
        }

        @Override
        public long position() {
            synchronized (Iso9660FileSystem.this) {
                return this.position;
            }
        }

        @Override
        public long length() {
            return this.node.totalLength;
        }

        @Override
        public void close() {
            synchronized (Iso9660FileSystem.this) {
                if (this.closed) {
                    return;
                }
                this.closed = true;
                Iso9660FileSystem.this.handles.remove(Integer.valueOf(this.id));
            }
        }

        @Override
        public int read(byte[] into) throws IOException {
            synchronized (Iso9660FileSystem.this) {
                if (this.closed) {
                    throw new IOException("handle is closed");
                }
                if (into == null || into.length == 0) {
                    return 0;
                }
                if (this.position >= this.node.totalLength) {
                    return -1;
                }

                RandomAccessFile file = getOrOpenRaf();
                if (file == null) {
                    throw new IOException("backing ISO file is unavailable");
                }

                int maxToRead = (int) Math.min(into.length, this.node.totalLength - this.position);
                int totalRead = 0;

                while (totalRead < maxToRead) {
                    long logicalPos = this.position;
                    long extentStart = 0L;
                    Extent targetExtent = null;
                    for (Extent ext : this.node.extents) {
                        if (logicalPos < extentStart + ext.length) {
                            targetExtent = ext;
                            break;
                        }
                        extentStart += ext.length;
                    }
                    if (targetExtent == null) {
                        break;
                    }
                    long offsetInExtent = logicalPos - extentStart;
                    long physicalOffset = targetExtent.offset + offsetInExtent;
                    if (physicalOffset < 0L || physicalOffset >= Iso9660FileSystem.this.fileLength) {
                        break;
                    }
                    long availInExtent = targetExtent.length - offsetInExtent;
                    long availInFile = Iso9660FileSystem.this.fileLength - physicalOffset;
                    int chunk = (int) Math.min(Math.min(maxToRead - totalRead, availInExtent), availInFile);
                    if (chunk <= 0) {
                        break;
                    }
                    file.seek(physicalOffset);
                    int n = file.read(into, totalRead, chunk);
                    if (n <= 0) {
                        break;
                    }
                    this.position += n;
                    totalRead += n;
                }

                return totalRead == 0 ? -1 : totalRead;
            }
        }

        @Override
        public long seek(long to) throws IOException {
            synchronized (Iso9660FileSystem.this) {
                if (this.closed) {
                    throw new IOException("handle is closed");
                }
                if (to < 0L) {
                    throw new IOException("invalid seek offset");
                }
                this.position = Math.min(to, this.node.totalLength);
                return this.position;
            }
        }

        @Override
        public void write(byte[] value) throws IOException {
            throw new IOException("bad file descriptor");
        }
    }
}
