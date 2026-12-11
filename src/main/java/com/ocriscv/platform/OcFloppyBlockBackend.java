package com.ocriscv.platform;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

import com.ocriscv.OcRiscVMod;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;

/**
 * Virtual FAT16 + VFAT Long File Name (LFN) {@link VirtioBlockDevice.BlockBackend} bridging any
 * OpenComputers floppy {@link FileSystem} (read-only loot disks such as {@code RiscOS} /
 * {@code OpenOS} and player-writable floppies) into RISC-V Linux as a standard block device
 * ({@code /dev/vdX}) mountable via {@code mount /dev/vdX /mnt} ({@code vfat}).
 *
 * <p>
 * On attach, the OC {@link FileSystem} directory tree is walked safely and synthesized into an
 * in-memory FAT16 superfloppy image with strict cluster counts (&gt;= 4085 and &lt;= 65524) so Linux
 * {@code vfat} always detects FAT16 cleanly. For read-only floppies, {@link #isReadOnly()} returns
 * {@code true} ({@code VIRTIO_BLK_F_RO}). For writable floppies, guest writes mark the image dirty
 * and {@link #flush()} / {@link #close()} validate the FAT16 structures, parse the modified tree
 * (including VFAT LFNs and {@code NTRes} lowercase 8.3 names), and sync added, modified, and
 * deleted files and directories cleanly back to the OC {@link FileSystem}.
 */
public final class OcFloppyBlockBackend implements VirtioBlockDevice.BlockBackend {

    public static final int SECTOR_SIZE = VirtioBlockDevice.SECTOR_SIZE;
    public static final int MAX_DEPTH = 16;
    public static final int MAX_FILES = 1024;
    public static final long MAX_SOURCE_BYTES = 4L * 1024L * 1024L;
    public static final int MAX_IMAGE_BYTES = 16 * 1024 * 1024;

    private static final int RESERVED_SECTORS = 1;
    private static final int NUM_FATS = 2;
    private static final int ROOT_ENTRY_COUNT = 512;
    private static final int ROOT_DIR_SECTORS = (ROOT_ENTRY_COUNT * 32) / SECTOR_SIZE;
    private static final int MIN_FAT16_CLUSTERS = 4085;
    private static final int DEFAULT_MIN_CLUSTERS = 4539;
    private static final int MAX_FAT16_CLUSTERS = 65524;
    private static final int FAT16_EOC = 0xFFFF;
    private static final int MEDIA_BYTE = 0xF8;

    private static final int ATTR_VOLUME_ID = 0x08;
    private static final int ATTR_DIRECTORY = 0x10;
    private static final int ATTR_ARCHIVE = 0x20;
    private static final int ATTR_LFN = 0x0F;

    private static final int[] LFN_CHAR_OFFSETS = new int[] { 1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30 };

    private final FileSystem ocFs;
    private final String volumeLabel;
    private final boolean readOnly;
    private final boolean useLeadingSlash;
    private final byte[] image;

    private final Map<String, byte[]> syncedFiles = new LinkedHashMap<String, byte[]>();
    private final Set<String> syncedDirs = new LinkedHashSet<String>();
    private final Set<String> unprojectedPathsLower = new HashSet<String>();
    private boolean dirty;
    private boolean closed;

    private static final class SourceNode {

        final String name;
        final String relPath;
        final boolean directory;
        final byte[] data;
        final long lastModified;
        final List<SourceNode> children;
        int startCluster;
        boolean allocated;
        boolean projected;
        boolean hasUnwalkedChildren;

        SourceNode(String name, String relPath, boolean directory, byte[] data, long lastModified) {
            this.name = name;
            this.relPath = relPath;
            this.directory = directory;
            this.data = data;
            this.lastModified = lastModified;
            this.children = directory ? new ArrayList<SourceNode>() : Collections.<SourceNode>emptyList();
        }
    }

    private static final class FatGeometry {

        final int sectorsPerCluster;
        final int clusterSizeBytes;
        final int sectorsPerFat;
        final int firstDataSector;
        final int totalSectors;
        final int clusterCount;
        final int fat1Offset;
        final int fat2Offset;
        final int rootDirOffset;
        final int rootDirBytes;
        final int dataOffset;

        FatGeometry(int sectorsPerCluster, int sectorsPerFat, int totalSectors) {
            this.sectorsPerCluster = sectorsPerCluster;
            this.clusterSizeBytes = sectorsPerCluster * SECTOR_SIZE;
            this.sectorsPerFat = sectorsPerFat;
            this.firstDataSector = RESERVED_SECTORS + NUM_FATS * sectorsPerFat + ROOT_DIR_SECTORS;
            this.totalSectors = totalSectors;
            this.clusterCount = (totalSectors - firstDataSector) / sectorsPerCluster;
            this.fat1Offset = RESERVED_SECTORS * SECTOR_SIZE;
            this.fat2Offset = (RESERVED_SECTORS + sectorsPerFat) * SECTOR_SIZE;
            this.rootDirOffset = (RESERVED_SECTORS + NUM_FATS * sectorsPerFat) * SECTOR_SIZE;
            this.rootDirBytes = ROOT_DIR_SECTORS * SECTOR_SIZE;
            this.dataOffset = firstDataSector * SECTOR_SIZE;
        }
    }

    private static final class ParsedTree {

        final Map<String, byte[]> files = new LinkedHashMap<String, byte[]>();
        final Set<String> dirs = new LinkedHashSet<String>();
        int entryCount;
        boolean corrupt;
    }

    private static final class LfnChunk {

        final int order;
        final int checksum;
        final boolean last;
        final String text;

        LfnChunk(int order, int checksum, boolean last, String text) {
            this.order = order;
            this.checksum = checksum;
            this.last = last;
            this.text = text;
        }
    }

    public OcFloppyBlockBackend(FileSystem ocFs, String volumeLabel) throws IOException {
        this(ocFs, volumeLabel, safeIsReadOnly(ocFs));
    }

    public OcFloppyBlockBackend(FileSystem ocFs, String volumeLabel, boolean readOnly) throws IOException {
        if (ocFs == null) {
            throw new IllegalArgumentException("ocFs must not be null");
        }
        this.ocFs = ocFs;
        this.readOnly = readOnly || safeIsReadOnly(ocFs);
        this.volumeLabel = sanitizeVolumeLabel(volumeLabel);
        this.useLeadingSlash = detectLeadingSlashPreference(ocFs);

        SourceNode root = new SourceNode("", "", true, null, 0L);
        WalkBudget budget = new WalkBudget();
        walkOcDirectory(root, "", 0, budget);

        long floppyCap = safeSpaceTotal(ocFs);
        FatGeometry geom = chooseGeometry(floppyCap, budget.totalDataBytes);
        this.image = synthesizeFat16Image(root, geom, this.volumeLabel);
        collectProjectedAndUnprojected(root, true);
    }

    private OcFloppyBlockBackend(FileSystem ocFs, String volumeLabel, boolean readOnly, byte[] exactImage) {
        if (ocFs == null) {
            throw new IllegalArgumentException("ocFs must not be null");
        }
        if (exactImage == null || exactImage.length < SECTOR_SIZE) {
            throw new IllegalArgumentException("exactImage must be at least one sector");
        }
        this.ocFs = ocFs;
        this.readOnly = readOnly || safeIsReadOnly(ocFs);
        this.volumeLabel = sanitizeVolumeLabel(volumeLabel);
        this.useLeadingSlash = detectLeadingSlashPreference(ocFs);
        this.image = exactImage;
        // Re-walk the current OC filesystem baseline and only track entries that are actually projected
        // in the restored FAT16 image so unprojected host entries are never deleted on future flushes.
        SourceNode root = new SourceNode("", "", true, null, 0L);
        WalkBudget budget = new WalkBudget();
        walkOcDirectory(root, "", 0, budget);
        ParsedTree existing = parseModifiedFat16Image(exactImage);
        if (existing != null && !existing.corrupt) {
            reconcileProjectedFromParsed(root, existing);
        } else {
            FatGeometry geom = chooseGeometry(safeSpaceTotal(ocFs), budget.totalDataBytes);
            synthesizeFat16Image(root, geom, this.volumeLabel);
            collectProjectedAndUnprojected(root, true);
        }
    }

    /**
     * Restores an {@link OcFloppyBlockBackend} with an exact saved FAT16 sector image (from a VM
     * snapshot) attached to the live OpenComputers {@link FileSystem}, preserving bit-exact sector
     * layout for a running Linux {@code vfat} page cache while maintaining bidirectional sync.
     */
    public static OcFloppyBlockBackend fromRestoredImage(FileSystem ocFs, String volumeLabel, boolean readOnly,
        byte[] exactImage) {
        return new OcFloppyBlockBackend(ocFs, volumeLabel, readOnly, exactImage);
    }

    /** Returns a snapshot copy of the raw FAT16 floppy sector image. */
    public synchronized byte[] exportImageBytes() {
        return Arrays.copyOf(image, image.length);
    }

    private static final class WalkBudget {

        int totalEntries;
        long totalDataBytes;
    }

    public String getVolumeLabel() {
        return volumeLabel;
    }

    public synchronized boolean isDirty() {
        return dirty;
    }

    @Override
    public long getSizeBytes() {
        return image.length;
    }

    @Override
    public boolean isReadOnly() {
        return readOnly;
    }

    @Override
    public synchronized void read(long offset, byte[] dst, int dstOff, int len) throws IOException {
        if (offset < 0L || len < 0 || offset > (long) image.length || (long) len > (long) image.length - offset) {
            throw new IOException(
                "Floppy block read out of range: offset=" + offset + " len=" + len + " size=" + image.length);
        }
        if (len > 0) {
            System.arraycopy(image, (int) offset, dst, dstOff, len);
        }
    }

    @Override
    public synchronized void write(long offset, byte[] src, int srcOff, int len) throws IOException {
        if (readOnly) {
            throw new IOException("OC floppy block backend is read-only");
        }
        if (offset < 0L || len < 0 || offset > (long) image.length || (long) len > (long) image.length - offset) {
            throw new IOException(
                "Floppy block write out of range: offset=" + offset + " len=" + len + " size=" + image.length);
        }
        if (len > 0) {
            System.arraycopy(src, srcOff, image, (int) offset, len);
            dirty = true;
        }
    }

    @Override
    public synchronized void flush() throws IOException {
        if (readOnly || !dirty || closed) {
            return;
        }
        ParsedTree parsed = parseModifiedFat16Image(image);
        if (parsed == null || parsed.corrupt) {
            OcRiscVMod.LOG.debug(
                "Skipping OC floppy sync for '{}': FAT16 image not in a valid state (e.g. guest mkfs/in-progress write).",
                volumeLabel);
            return;
        }
        syncParsedTreeToOcFs(parsed);
        dirty = false;
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        try {
            flush();
        } finally {
            closed = true;
        }
    }

    // -------------------------------------------------------------------------
    // OC FileSystem Walking
    // -------------------------------------------------------------------------

    private void walkOcDirectory(SourceNode parent, String relDir, int depth, WalkBudget budget) {
        String[] rawChildren = listOcDir(relDir);
        if (rawChildren == null || rawChildren.length == 0) {
            return;
        }

        List<String> names = new ArrayList<String>(rawChildren.length);
        Set<String> seenLower = new HashSet<String>();
        for (int i = 0; i < rawChildren.length; i++) {
            String clean = stripSlashes(rawChildren[i]);
            if (clean.isEmpty() || ".".equals(clean) || "..".equals(clean) || clean.indexOf('/') >= 0) {
                continue;
            }
            // FAT filesystems are case-insensitive; avoid colliding sibling entries.
            if (seenLower.add(clean.toLowerCase(Locale.ROOT))) {
                names.add(clean);
            } else {
                String skippedRel = relDir.isEmpty() ? clean : (relDir + "/" + clean);
                unprojectedPathsLower.add(skippedRel.toLowerCase(Locale.ROOT));
            }
        }
        Collections.sort(names);

        if (depth >= MAX_DEPTH) {
            if (!names.isEmpty()) {
                parent.hasUnwalkedChildren = true;
                for (int i = 0; i < names.size(); i++) {
                    String childRel = relDir.isEmpty() ? names.get(i) : (relDir + "/" + names.get(i));
                    unprojectedPathsLower.add(childRel.toLowerCase(Locale.ROOT));
                }
            }
            return;
        }

        for (int i = 0; i < names.size(); i++) {
            String childName = names.get(i);
            String childRel = relDir.isEmpty() ? childName : (relDir + "/" + childName);
            if (budget.totalEntries >= MAX_FILES) {
                parent.hasUnwalkedChildren = true;
                unprojectedPathsLower.add(childRel.toLowerCase(Locale.ROOT));
                continue;
            }
            boolean isDir = ocIsDirectory(childRel);
            long mtime = ocLastModified(childRel);

            if (isDir) {
                budget.totalEntries++;
                SourceNode dirNode = new SourceNode(childName, childRel, true, null, mtime);
                parent.children.add(dirNode);
                walkOcDirectory(dirNode, childRel, depth + 1, budget);
            } else {
                long remaining = MAX_SOURCE_BYTES - budget.totalDataBytes;
                if (remaining < 0L) {
                    remaining = 0L;
                }
                byte[] fileData = readOcFileWithinLimit(childRel, (int) Math.min(remaining, (long) Integer.MAX_VALUE));
                if (fileData == null) {
                    parent.hasUnwalkedChildren = true;
                    unprojectedPathsLower.add(childRel.toLowerCase(Locale.ROOT));
                    continue;
                }
                budget.totalEntries++;
                budget.totalDataBytes += fileData.length;
                SourceNode fileNode = new SourceNode(childName, childRel, false, fileData, mtime);
                parent.children.add(fileNode);
            }
        }
    }

    private void collectProjectedAndUnprojected(SourceNode dir, boolean parentProjected) {
        for (int i = 0; i < dir.children.size(); i++) {
            SourceNode child = dir.children.get(i);
            boolean isProjected = parentProjected && child.allocated
                && (dir.relPath.isEmpty() ? child.projected : true);
            if (isProjected) {
                if (child.directory) {
                    if (child.hasUnwalkedChildren || hasUnprojectedChild(child)) {
                        unprojectedPathsLower.add(child.relPath.toLowerCase(Locale.ROOT));
                    } else {
                        syncedDirs.add(child.relPath);
                    }
                    collectProjectedAndUnprojected(child, true);
                } else {
                    syncedFiles.put(child.relPath, child.data);
                }
            } else {
                markSubtreeUnprojected(child);
            }
        }
    }

    private static boolean hasUnprojectedChild(SourceNode dir) {
        for (int i = 0; i < dir.children.size(); i++) {
            SourceNode c = dir.children.get(i);
            if (!c.allocated || c.hasUnwalkedChildren) {
                return true;
            }
            if (c.directory && hasUnprojectedChild(c)) {
                return true;
            }
        }
        return false;
    }

    private void markSubtreeUnprojected(SourceNode node) {
        if (!node.relPath.isEmpty()) {
            unprojectedPathsLower.add(node.relPath.toLowerCase(Locale.ROOT));
        }
        for (int i = 0; i < node.children.size(); i++) {
            markSubtreeUnprojected(node.children.get(i));
        }
    }

    private void reconcileProjectedFromParsed(SourceNode dir, ParsedTree parsed) {
        for (int i = 0; i < dir.children.size(); i++) {
            SourceNode child = dir.children.get(i);
            if (child.directory) {
                if (parsed.dirs.contains(child.relPath)) {
                    if (child.hasUnwalkedChildren || hasUnprojectedInParsed(child, parsed)) {
                        unprojectedPathsLower.add(child.relPath.toLowerCase(Locale.ROOT));
                    } else {
                        syncedDirs.add(child.relPath);
                    }
                    reconcileProjectedFromParsed(child, parsed);
                } else {
                    markSubtreeUnprojected(child);
                }
            } else {
                if (parsed.files.containsKey(child.relPath)) {
                    syncedFiles.put(child.relPath, child.data);
                } else {
                    unprojectedPathsLower.add(child.relPath.toLowerCase(Locale.ROOT));
                }
            }
        }
    }

    private static boolean hasUnprojectedInParsed(SourceNode dir, ParsedTree parsed) {
        for (int i = 0; i < dir.children.size(); i++) {
            SourceNode c = dir.children.get(i);
            if (c.directory) {
                if (!parsed.dirs.contains(c.relPath) || c.hasUnwalkedChildren || hasUnprojectedInParsed(c, parsed)) {
                    return true;
                }
            } else if (!parsed.files.containsKey(c.relPath)) {
                return true;
            }
        }
        return false;
    }

    private String formatOcPath(String relPath) {
        if (relPath == null || relPath.isEmpty()) {
            return useLeadingSlash ? "/" : "";
        }
        return useLeadingSlash ? ("/" + relPath) : relPath;
    }

    private String[] listOcDir(String relDir) {
        String primary = formatOcPath(relDir);
        try {
            String[] res = ocFs.list(primary);
            if (res != null) {
                return res;
            }
        } catch (Throwable ignored) {}
        String alt = primary.startsWith("/") ? (relDir.isEmpty() ? "" : relDir) : ("/" + relDir);
        try {
            return ocFs.list(alt);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean ocIsDirectory(String relPath) {
        String p = resolveExistingOcPath(relPath);
        try {
            return ocFs.isDirectory(p);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private long ocLastModified(String relPath) {
        String p = resolveExistingOcPath(relPath);
        try {
            return ocFs.lastModified(p);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private String resolveExistingOcPath(String relPath) {
        String primary = formatOcPath(relPath);
        try {
            if (ocFs.exists(primary)) {
                return primary;
            }
        } catch (Throwable ignored) {}
        String alt = primary.startsWith("/") ? relPath : ("/" + relPath);
        try {
            if (ocFs.exists(alt)) {
                return alt;
            }
        } catch (Throwable ignored) {}
        return primary;
    }

    private byte[] readOcFileWithinLimit(String relPath, int maxBytes) {
        String p = resolveExistingOcPath(relPath);
        int handleId = -1;
        Handle handle = null;
        try {
            handleId = ocFs.open(p, Mode.Read);
            handle = ocFs.getHandle(handleId);
            if (handle == null) {
                return null;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            while (true) {
                int n = handle.read(buf);
                if (n <= 0) {
                    break;
                }
                if (n > maxBytes - total) {
                    // File exceeds remaining projection budget; skip rather than projecting truncated bytes.
                    return null;
                }
                baos.write(buf, 0, n);
                total += n;
            }
            return baos.toByteArray();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (handle != null) {
                try {
                    handle.close();
                } catch (Throwable ignored) {}
            }
        }
    }

    private static boolean detectLeadingSlashPreference(FileSystem fs) {
        try {
            String[] noSlash = fs.list("");
            if (noSlash != null) {
                if (noSlash.length > 0) {
                    String sample = stripSlashes(noSlash[0]);
                    if (!sample.isEmpty() && !fs.exists(sample) && fs.exists("/" + sample)) {
                        return true;
                    }
                }
                return false;
            }
        } catch (Throwable ignored) {}
        try {
            String[] withSlash = fs.list("/");
            if (withSlash != null) {
                if (withSlash.length > 0) {
                    String sample = stripSlashes(withSlash[0]);
                    if (!sample.isEmpty() && !fs.exists(sample) && fs.exists("/" + sample)) {
                        return true;
                    }
                }
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // -------------------------------------------------------------------------
    // FAT16 + VFAT LFN Image Synthesis
    // -------------------------------------------------------------------------

    private static FatGeometry chooseGeometry(long floppySpaceTotal, long contentBytes) {
        long minUsable = 2L * 1024L * 1024L;
        long capBasis = (floppySpaceTotal > 0L) ? Math.min(floppySpaceTotal * 2L, 8L * 1024L * 1024L) : minUsable;
        long contentBasis = contentBytes + 512L * 1024L;
        long desiredDataBytes = Math.max(minUsable, Math.max(capBasis, contentBasis));
        long maxDataBytes = (long) MAX_IMAGE_BYTES - 256L * 1024L;
        if (desiredDataBytes > maxDataBytes) {
            desiredDataBytes = maxDataBytes;
        }

        int spc;
        if (desiredDataBytes <= 4L * 1024L * 1024L) {
            spc = 1;
        } else if (desiredDataBytes <= 8L * 1024L * 1024L) {
            spc = 2;
        } else {
            spc = 4;
        }

        long clusterBytes = (long) spc * SECTOR_SIZE;
        long neededClusters = Math
            .max((long) DEFAULT_MIN_CLUSTERS, (desiredDataBytes + clusterBytes - 1L) / clusterBytes);
        if (neededClusters > MAX_FAT16_CLUSTERS - 16) {
            neededClusters = MAX_FAT16_CLUSTERS - 16;
        }

        int sectorsPerFat = (int) (((neededClusters + 2L) * 2L + SECTOR_SIZE - 1L) / SECTOR_SIZE);
        int firstDataSector = RESERVED_SECTORS + NUM_FATS * sectorsPerFat + ROOT_DIR_SECTORS;
        int totalSectors = (int) (firstDataSector + neededClusters * spc);
        int maxSectors = MAX_IMAGE_BYTES / SECTOR_SIZE;
        if (totalSectors > maxSectors) {
            totalSectors = maxSectors;
        }

        // Recompute sectorsPerFat once to ensure exact FAT table coverage.
        int actualClusters = (totalSectors - firstDataSector) / spc;
        if (actualClusters < MIN_FAT16_CLUSTERS) {
            actualClusters = DEFAULT_MIN_CLUSTERS;
            sectorsPerFat = ((actualClusters + 2) * 2 + SECTOR_SIZE - 1) / SECTOR_SIZE;
            firstDataSector = RESERVED_SECTORS + NUM_FATS * sectorsPerFat + ROOT_DIR_SECTORS;
            totalSectors = firstDataSector + actualClusters * spc;
        }
        return new FatGeometry(spc, sectorsPerFat, totalSectors);
    }

    private static final class ClusterAllocator {

        private final byte[] img;
        private final FatGeometry geom;
        private int nextFreeCluster = 2;

        ClusterAllocator(byte[] img, FatGeometry geom) {
            this.img = img;
            this.geom = geom;
        }

        int allocateChain(int count) {
            if (count <= 0) {
                return 0;
            }
            if (nextFreeCluster + count - 1 >= geom.clusterCount + 2) {
                return 0;
            }
            int first = nextFreeCluster;
            for (int i = 0; i < count; i++) {
                int c = first + i;
                int next = (i + 1 < count) ? (c + 1) : FAT16_EOC;
                putU16LE(img, geom.fat1Offset + c * 2, next);
            }
            nextFreeCluster += count;
            return first;
        }

        void writeChainData(int startCluster, byte[] data) {
            if (startCluster < 2 || data == null || data.length == 0) {
                return;
            }
            int pos = 0;
            int cluster = startCluster;
            while (pos < data.length && cluster >= 2 && cluster < geom.clusterCount + 2) {
                int dstOff = geom.dataOffset + (cluster - 2) * geom.clusterSizeBytes;
                int chunk = Math.min(geom.clusterSizeBytes, data.length - pos);
                System.arraycopy(data, pos, img, dstOff, chunk);
                pos += chunk;
                int next = readU16LE(img, geom.fat1Offset + cluster * 2);
                if (next >= 0xFFF8 || next < 2) {
                    break;
                }
                cluster = next;
            }
        }
    }

    private static byte[] synthesizeFat16Image(SourceNode root, FatGeometry geom, String volumeLabel) {
        byte[] img = new byte[geom.totalSectors * SECTOR_SIZE];

        // 1. Write FAT16 Bios Parameter Block (BPB) in Sector 0.
        img[0] = (byte) 0xEB;
        img[1] = (byte) 0x3C;
        img[2] = (byte) 0x90;
        writeAsciiPadded(img, 3, "OCRISCV ", 8);
        putU16LE(img, 11, SECTOR_SIZE);
        img[13] = (byte) geom.sectorsPerCluster;
        putU16LE(img, 14, RESERVED_SECTORS);
        img[16] = (byte) NUM_FATS;
        putU16LE(img, 17, ROOT_ENTRY_COUNT);
        putU16LE(img, 19, geom.totalSectors <= 65535 ? geom.totalSectors : 0);
        img[21] = (byte) MEDIA_BYTE;
        putU16LE(img, 22, geom.sectorsPerFat);
        putU16LE(img, 24, 32); // Sectors per track
        putU16LE(img, 26, 64); // Number of heads
        putU32LE(img, 28, 0L); // Hidden sectors
        putU32LE(img, 32, geom.totalSectors > 65535 ? geom.totalSectors : 0L);
        img[36] = 0x00; // Drive number
        img[37] = 0x00; // Reserved1
        img[38] = 0x29; // Extended boot signature
        putU32LE(img, 39, 0x4F435256L ^ (long) volumeLabel.hashCode()); // Volume serial
        writeAsciiPadded(img, 43, volumeLabel, 11);
        writeAsciiPadded(img, 54, "FAT16   ", 8);
        img[510] = 0x55;
        img[511] = (byte) 0xAA;

        // 2. Initialize FAT1 reserved entries 0 & 1.
        putU16LE(img, geom.fat1Offset, 0xFF00 | MEDIA_BYTE);
        putU16LE(img, geom.fat1Offset + 2, FAT16_EOC);

        // 3. Allocate clusters and write all directories & files.
        ClusterAllocator alloc = new ClusterAllocator(img, geom);
        layoutChildrenAndSerializeRoot(root, alloc, img, geom, volumeLabel);

        // 4. Mirror FAT1 to FAT2.
        int fatBytes = geom.sectorsPerFat * SECTOR_SIZE;
        System.arraycopy(img, geom.fat1Offset, img, geom.fat2Offset, fatBytes);

        return img;
    }

    private static void layoutChildrenAndSerializeRoot(SourceNode root, ClusterAllocator alloc, byte[] img,
        FatGeometry geom, String volumeLabel) {
        // First lay out every top-level child so all startCluster values are populated.
        for (int i = 0; i < root.children.size(); i++) {
            layoutSubtree(root.children.get(i), 0, alloc, geom);
        }

        // Serialize root directory entries into the fixed root directory region.
        int pos = geom.rootDirOffset;
        int limit = geom.rootDirOffset + geom.rootDirBytes;

        // Volume label entry (attr = 0x08).
        if (!volumeLabel.trim()
            .isEmpty() && pos + 32 <= limit) {
            writeAsciiPadded(img, pos, volumeLabel, 11);
            img[pos + 11] = (byte) ATTR_VOLUME_ID;
            writeDosTimestamp(img, pos, 0L);
            pos += 32;
        }

        Set<String> usedSfns = new HashSet<String>();
        for (int i = 0; i < root.children.size(); i++) {
            SourceNode child = root.children.get(i);
            if (!child.allocated) {
                continue;
            }
            byte[] entryBlock = encodeDirEntry(child, usedSfns);
            if (pos + entryBlock.length > limit) {
                break;
            }
            System.arraycopy(entryBlock, 0, img, pos, entryBlock.length);
            pos += entryBlock.length;
            child.projected = true;
        }
    }

    private static void layoutSubtree(SourceNode node, int parentCluster, ClusterAllocator alloc, FatGeometry geom) {
        if (!node.directory) {
            if (node.data == null || node.data.length == 0) {
                node.startCluster = 0;
                node.allocated = true;
                return;
            }
            int clusters = (node.data.length + geom.clusterSizeBytes - 1) / geom.clusterSizeBytes;
            int first = alloc.allocateChain(clusters);
            if (first >= 2) {
                node.startCluster = first;
                node.allocated = true;
                alloc.writeChainData(first, node.data);
            } else {
                node.allocated = false;
            }
            return;
        }

        // Pre-compute exact directory byte length using real SFN collision simulation so we can
        // allocate its cluster chain first without ever under-allocating when a long sibling's
        // generated 8.3 alias collides with an existing strict 8.3 sibling name.
        Set<String> dryRunSfns = new HashSet<String>();
        int slots = 2; // "." and ".."
        for (int i = 0; i < node.children.size(); i++) {
            SourceNode c = node.children.get(i);
            String cname = capLfnName(c.name);
            boolean strict83 = isStrictUppercase83(cname);
            byte[] sfn11 = generateUniqueSfn(cname, strict83, dryRunSfns);
            boolean emitLfn = !strict83 || !sfnMatchesExactName(sfn11, cname);
            slots += emitLfn ? (((cname.length() + 12) / 13) + 1) : 1;
        }
        int dirBytes = slots * 32;
        int clusters = Math.max(1, (dirBytes + geom.clusterSizeBytes - 1) / geom.clusterSizeBytes);
        int dirCluster = alloc.allocateChain(clusters);
        if (dirCluster < 2) {
            node.allocated = false;
            return;
        }
        node.startCluster = dirCluster;
        node.allocated = true;

        // Recursively lay out children before serializing this directory's entries.
        for (int i = 0; i < node.children.size(); i++) {
            layoutSubtree(node.children.get(i), dirCluster, alloc, geom);
        }

        ByteArrayOutputStream dirBuf = new ByteArrayOutputStream(clusters * geom.clusterSizeBytes);
        byte[] dotEntry = new byte[32];
        writeAsciiPadded(dotEntry, 0, ".", 11);
        dotEntry[11] = (byte) ATTR_DIRECTORY;
        writeDosTimestamp(dotEntry, 0, node.lastModified);
        putU16LE(dotEntry, 26, dirCluster);
        dirBuf.write(dotEntry, 0, 32);

        byte[] dotDotEntry = new byte[32];
        writeAsciiPadded(dotDotEntry, 0, "..", 11);
        dotDotEntry[11] = (byte) ATTR_DIRECTORY;
        writeDosTimestamp(dotDotEntry, 0, node.lastModified);
        putU16LE(dotDotEntry, 26, parentCluster);
        dirBuf.write(dotDotEntry, 0, 32);

        Set<String> usedSfns = new HashSet<String>();
        for (int i = 0; i < node.children.size(); i++) {
            SourceNode child = node.children.get(i);
            if (!child.allocated) {
                continue;
            }
            byte[] encoded = encodeDirEntry(child, usedSfns);
            dirBuf.write(encoded, 0, encoded.length);
            child.projected = true;
        }
        alloc.writeChainData(dirCluster, dirBuf.toByteArray());
    }

    private static byte[] encodeDirEntry(SourceNode node, Set<String> usedSfns) {
        String name = capLfnName(node.name);
        boolean strict83 = isStrictUppercase83(name);
        byte[] sfn11 = generateUniqueSfn(name, strict83, usedSfns);
        boolean emitLfn = !strict83 || !sfnMatchesExactName(sfn11, name);

        int lfnCount = emitLfn ? ((name.length() + 12) / 13) : 0;
        byte[] out = new byte[(lfnCount + 1) * 32];
        int pos = 0;

        if (emitLfn) {
            int checksum = sfnChecksum(sfn11);
            for (int seq = lfnCount; seq >= 1; seq--) {
                int ord = seq | (seq == lfnCount ? 0x40 : 0);
                out[pos] = (byte) ord;
                out[pos + 11] = (byte) ATTR_LFN;
                out[pos + 12] = 0;
                out[pos + 13] = (byte) checksum;
                out[pos + 26] = 0;
                out[pos + 27] = 0;
                int baseIdx = (seq - 1) * 13;
                for (int k = 0; k < 13; k++) {
                    int charIdx = baseIdx + k;
                    int codeUnit;
                    if (charIdx < name.length()) {
                        codeUnit = name.charAt(charIdx);
                    } else if (charIdx == name.length()) {
                        codeUnit = 0x0000;
                    } else {
                        codeUnit = 0xFFFF;
                    }
                    putU16LE(out, pos + LFN_CHAR_OFFSETS[k], codeUnit);
                }
                pos += 32;
            }
        }

        // Standard 32-byte 8.3 SFN entry
        System.arraycopy(sfn11, 0, out, pos, 11);
        out[pos + 11] = (byte) (node.directory ? ATTR_DIRECTORY : ATTR_ARCHIVE);
        out[pos + 12] = 0; // NTRes
        writeDosTimestamp(out, pos, node.lastModified);
        putU16LE(out, pos + 20, 0); // FstClusHI (0 for FAT16)
        putU16LE(out, pos + 26, node.startCluster);
        long size = node.directory ? 0L : (node.data != null ? (long) node.data.length : 0L);
        putU32LE(out, pos + 28, size);
        return out;
    }

    private static String capLfnName(String name) {
        if (name == null) {
            return "FILE";
        }
        if (name.length() > 255) {
            return name.substring(0, 255);
        }
        return name;
    }

    private static boolean isStrictUppercase83(String name) {
        if (name == null || name.isEmpty() || name.startsWith(".") || name.endsWith(".")) {
            return false;
        }
        int dot = name.indexOf('.');
        if (dot >= 0 && name.indexOf('.', dot + 1) >= 0) {
            return false;
        }
        String base = (dot >= 0) ? name.substring(0, dot) : name;
        String ext = (dot >= 0) ? name.substring(dot + 1) : "";
        if (base.isEmpty() || base.length() > 8 || ext.length() > 3) {
            return false;
        }
        for (int i = 0; i < base.length(); i++) {
            if (!isStrictSfnChar(base.charAt(i))) {
                return false;
            }
        }
        for (int i = 0; i < ext.length(); i++) {
            if (!isStrictSfnChar(ext.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isStrictSfnChar(char c) {
        if (c >= 'A' && c <= 'Z') {
            return true;
        }
        if (c >= '0' && c <= '9') {
            return true;
        }
        return c == '!' || c == '#'
            || c == '$'
            || c == '%'
            || c == '&'
            || c == '\''
            || c == '('
            || c == ')'
            || c == '-'
            || c == '@'
            || c == '^'
            || c == '_'
            || c == '`'
            || c == '{'
            || c == '}'
            || c == '~';
    }

    private static byte[] generateUniqueSfn(String name, boolean strict83, Set<String> usedSfns) {
        String trimmed = name;
        while (trimmed.startsWith(".") || trimmed.startsWith(" ")) {
            trimmed = trimmed.substring(1);
        }
        int lastDot = trimmed.lastIndexOf('.');
        String rawBase = (lastDot > 0) ? trimmed.substring(0, lastDot) : trimmed;
        String rawExt = (lastDot > 0) ? trimmed.substring(lastDot + 1) : "";

        StringBuilder baseSb = new StringBuilder();
        boolean lossy = !strict83;
        for (int i = 0; i < rawBase.length(); i++) {
            char c = rawBase.charAt(i);
            if (c == ' ' || c == '.') {
                lossy = true;
                continue;
            }
            char u = (c >= 'a' && c <= 'z') ? (char) (c - 32) : c;
            if (isStrictSfnChar(u)) {
                baseSb.append(u);
            } else {
                baseSb.append('_');
                lossy = true;
            }
        }

        StringBuilder extSb = new StringBuilder();
        for (int i = 0; i < rawExt.length() && extSb.length() < 3; i++) {
            char c = rawExt.charAt(i);
            if (c == ' ' || c == '.') {
                lossy = true;
                continue;
            }
            char u = (c >= 'a' && c <= 'z') ? (char) (c - 32) : c;
            if (isStrictSfnChar(u)) {
                extSb.append(u);
            } else {
                extSb.append('_');
                lossy = true;
            }
        }
        if (rawExt.length() > 3) {
            lossy = true;
        }

        String cleanBase = baseSb.length() > 0 ? baseSb.toString() : "FILE";
        String cleanExt = extSb.toString();

        if (!lossy && cleanBase.length() <= 8) {
            String key = padRight(cleanBase, 8) + padRight(cleanExt, 3);
            if (usedSfns.add(key)) {
                return key.getBytes(StandardCharsets.US_ASCII);
            }
        }

        for (int tailNum = 1; tailNum <= 999999; tailNum++) {
            String tail = "~" + tailNum;
            int prefixLen = Math.max(1, 8 - tail.length());
            String prefix = cleanBase.length() > prefixLen ? cleanBase.substring(0, prefixLen) : cleanBase;
            String candidateBase = prefix + tail;
            if (candidateBase.length() > 8) {
                candidateBase = candidateBase.substring(0, 8);
            }
            String key = padRight(candidateBase, 8) + padRight(cleanExt, 3);
            if (usedSfns.add(key)) {
                return key.getBytes(StandardCharsets.US_ASCII);
            }
        }

        String fallback = padRight("F" + (usedSfns.size() & 0xFFFFF), 8) + "   ";
        usedSfns.add(fallback);
        return fallback.getBytes(StandardCharsets.US_ASCII);
    }

    private static boolean sfnMatchesExactName(byte[] sfn11, String name) {
        String base = new String(sfn11, 0, 8, StandardCharsets.US_ASCII).trim();
        String ext = new String(sfn11, 8, 3, StandardCharsets.US_ASCII).trim();
        String decoded = ext.isEmpty() ? base : (base + "." + ext);
        return decoded.equals(name);
    }

    static int sfnChecksum(byte[] sfn11) {
        int sum = 0;
        for (int i = 0; i < 11; i++) {
            sum = ((((sum & 1) != 0) ? 0x80 : 0) + ((sum >>> 1) & 0x7F) + (sfn11[i] & 0xFF)) & 0xFF;
        }
        return sum;
    }

    private static String padRight(String s, int width) {
        if (s.length() >= width) {
            return s.substring(0, width);
        }
        StringBuilder sb = new StringBuilder(width);
        sb.append(s);
        while (sb.length() < width) {
            sb.append(' ');
        }
        return sb.toString();
    }

    private static void writeAsciiPadded(byte[] dst, int off, String text, int len) {
        for (int i = 0; i < len; i++) {
            char c = (i < text.length()) ? text.charAt(i) : ' ';
            if (c < 0x20 || c > 0x7E) {
                c = '_';
            }
            dst[off + i] = (byte) c;
        }
    }

    private static String sanitizeVolumeLabel(String raw) {
        if (raw == null || raw.trim()
            .isEmpty()) {
            return "OC FLOPPY  ";
        }
        StringBuilder sb = new StringBuilder(11);
        String upper = raw.trim()
            .toUpperCase(Locale.ROOT);
        for (int i = 0; i < upper.length() && sb.length() < 11; i++) {
            char c = upper.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == ' ' || c == '_' || c == '-') {
                sb.append(c);
            }
        }
        if (sb.length() == 0) {
            return "OC FLOPPY  ";
        }
        while (sb.length() < 11) {
            sb.append(' ');
        }
        return sb.toString();
    }

    private static void writeDosTimestamp(byte[] entry, int off, long epochMillis) {
        Calendar cal = new GregorianCalendar(TimeZone.getTimeZone("UTC"));
        if (epochMillis > 315532800000L) { // >= 1980-01-01
            cal.setTimeInMillis(epochMillis);
        } else {
            cal.set(2026, Calendar.JANUARY, 1, 0, 0, 0);
        }
        int year = Math.max(1980, Math.min(2107, cal.get(Calendar.YEAR)));
        int month = cal.get(Calendar.MONTH) + 1;
        int day = cal.get(Calendar.DAY_OF_MONTH);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        int minute = cal.get(Calendar.MINUTE);
        int sec2 = cal.get(Calendar.SECOND) / 2;

        int dosTime = (hour << 11) | (minute << 5) | sec2;
        int dosDate = ((year - 1980) << 9) | (month << 5) | day;
        putU16LE(entry, off + 14, dosTime); // CrtTime
        putU16LE(entry, off + 16, dosDate); // CrtDate
        putU16LE(entry, off + 18, dosDate); // LstAccDate
        putU16LE(entry, off + 22, dosTime); // WrtTime
        putU16LE(entry, off + 24, dosDate); // WrtDate
    }

    // -------------------------------------------------------------------------
    // FAT16 Validation, Parsing & Bidirectional Sync Back to OC FileSystem
    // -------------------------------------------------------------------------

    private static ParsedTree parseModifiedFat16Image(byte[] img) {
        if (img == null || img.length < SECTOR_SIZE) {
            return null;
        }
        if ((img[510] & 0xFF) != 0x55 || (img[511] & 0xFF) != 0xAA) {
            return null;
        }
        int bps = readU16LE(img, 11);
        int spc = img[13] & 0xFF;
        int reserved = readU16LE(img, 14);
        int numFats = img[16] & 0xFF;
        int rootEntries = readU16LE(img, 17);
        int tot16 = readU16LE(img, 19);
        int spf16 = readU16LE(img, 22);
        long tot32 = readU32LE(img, 32);

        if (bps != SECTOR_SIZE || spc == 0 || spc > 128 || (spc & (spc - 1)) != 0) {
            return null;
        }
        if (reserved == 0 || numFats == 0 || numFats > 4 || rootEntries == 0 || spf16 == 0) {
            return null;
        }
        long totalSectors = (tot16 != 0) ? (long) tot16 : tot32;
        if (totalSectors <= 0L || totalSectors * bps > img.length) {
            return null;
        }

        long rootDirSectors = ((long) rootEntries * 32L + bps - 1L) / bps;
        long firstDataSector = (long) reserved + (long) numFats * spf16 + rootDirSectors;
        if (firstDataSector >= totalSectors) {
            return null;
        }
        long clusterCount = (totalSectors - firstDataSector) / spc;
        if (clusterCount < MIN_FAT16_CLUSTERS || clusterCount > MAX_FAT16_CLUSTERS) {
            return null;
        }

        int fatOffset = reserved * bps;
        int fatBytes = spf16 * bps;
        int rootOffset = (reserved + numFats * spf16) * bps;
        int rootBytes = (int) (rootDirSectors * bps);
        int dataOffset = (int) (firstDataSector * bps);
        int clusterSize = spc * bps;

        if (fatOffset + fatBytes > img.length || rootOffset + rootBytes > img.length || dataOffset > img.length) {
            return null;
        }
        // Validate FAT media descriptor entry 0.
        int fat0 = readU16LE(img, fatOffset);
        if ((fat0 & 0xFF) < 0xF0) {
            return null;
        }

        ParsedTree tree = new ParsedTree();
        byte[] rootBuf = new byte[rootBytes];
        System.arraycopy(img, rootOffset, rootBuf, 0, rootBytes);
        parseFat16Directory(
            img,
            fatOffset,
            fatBytes,
            dataOffset,
            clusterSize,
            (int) clusterCount,
            rootBuf,
            "",
            0,
            tree);
        return tree;
    }

    private static void parseFat16Directory(byte[] img, int fatOffset, int fatBytes, int dataOffset, int clusterSize,
        int clusterCount, byte[] dirBytes, String parentRelPath, int depth, ParsedTree tree) {
        if (tree.corrupt) {
            return;
        }
        if (depth > MAX_DEPTH) {
            tree.corrupt = true;
            return;
        }
        List<LfnChunk> lfnChunks = new ArrayList<LfnChunk>();

        for (int off = 0; off + 32 <= dirBytes.length; off += 32) {
            if (tree.corrupt) {
                return;
            }
            int first = dirBytes[off] & 0xFF;
            if (first == 0x00) {
                break;
            }
            if (first == 0xE5) {
                lfnChunks.clear();
                continue;
            }
            int attr = dirBytes[off + 11] & 0xFF;
            if (attr == ATTR_LFN) {
                int type = dirBytes[off + 12] & 0xFF;
                int clusLo = readU16LE(dirBytes, off + 26);
                if (type == 0 && clusLo == 0) {
                    int ord = first & 0x1F;
                    boolean isLast = (first & 0x40) != 0;
                    int cksum = dirBytes[off + 13] & 0xFF;
                    lfnChunks.add(new LfnChunk(ord, cksum, isLast, decodeLfnPart(dirBytes, off)));
                } else {
                    lfnChunks.clear();
                }
                continue;
            }
            if ((attr & ATTR_VOLUME_ID) != 0) {
                lfnChunks.clear();
                continue;
            }

            byte[] sfn11 = new byte[11];
            System.arraycopy(dirBytes, off, sfn11, 0, 11);
            int expectedCksum = sfnChecksum(sfn11);
            String name = assembleValidLfn(lfnChunks, expectedCksum);
            lfnChunks.clear();
            if (name == null) {
                name = decodeShortName(dirBytes, off);
            }
            if (name.isEmpty() || ".".equals(name)
                || "..".equals(name)
                || name.indexOf('/') >= 0
                || name.indexOf('\0') >= 0) {
                continue;
            }

            if (tree.entryCount >= MAX_FILES) {
                // Truncating parse at MAX_FILES would treat unvisited entries as deleted; abort sync cleanly.
                tree.corrupt = true;
                return;
            }

            boolean isDir = (attr & ATTR_DIRECTORY) != 0;
            int startCluster = readU16LE(dirBytes, off + 26);
            long fileSize = readU32LE(dirBytes, off + 28);
            String relPath = parentRelPath.isEmpty() ? name : (parentRelPath + "/" + name);
            tree.entryCount++;

            if (isDir) {
                tree.dirs.add(relPath);
                if (startCluster < 2 || depth >= MAX_DEPTH) {
                    // Unallocated directory cluster or depth truncation would orphan descendants -> abort sync.
                    tree.corrupt = true;
                    return;
                }
                byte[] subDirBytes = readFat16Chain(
                    img,
                    fatOffset,
                    fatBytes,
                    dataOffset,
                    clusterSize,
                    clusterCount,
                    startCluster,
                    (int) MAX_SOURCE_BYTES,
                    tree);
                if (subDirBytes != null && !tree.corrupt) {
                    parseFat16Directory(
                        img,
                        fatOffset,
                        fatBytes,
                        dataOffset,
                        clusterSize,
                        clusterCount,
                        subDirBytes,
                        relPath,
                        depth + 1,
                        tree);
                }
            } else {
                if (fileSize > MAX_SOURCE_BYTES) {
                    tree.corrupt = true;
                    return;
                }
                byte[] fileBytes;
                if (fileSize == 0L) {
                    fileBytes = new byte[0];
                } else {
                    fileBytes = readFat16Chain(
                        img,
                        fatOffset,
                        fatBytes,
                        dataOffset,
                        clusterSize,
                        clusterCount,
                        startCluster,
                        (int) fileSize,
                        tree);
                    if (fileBytes == null || tree.corrupt || fileBytes.length != (int) fileSize) {
                        tree.corrupt = true;
                        return;
                    }
                }
                tree.files.put(relPath, fileBytes);
            }
        }
    }

    private static String assembleValidLfn(List<LfnChunk> chunks, int expectedChecksum) {
        if (chunks.isEmpty()) {
            return null;
        }
        int n = chunks.size();
        // LFN entries appear in descending order: N|0x40, N-1, ..., 1
        if (!chunks.get(0).last || chunks.get(0).order != n) {
            return null;
        }
        StringBuilder sb = new StringBuilder(n * 13);
        for (int i = n - 1; i >= 0; i--) {
            LfnChunk c = chunks.get(i);
            int expectedOrd = n - i;
            if (c.order != expectedOrd || c.checksum != expectedChecksum) {
                return null;
            }
            sb.append(c.text);
        }
        return sb.toString();
    }

    private static String decodeLfnPart(byte[] buf, int off) {
        StringBuilder sb = new StringBuilder(13);
        for (int i = 0; i < LFN_CHAR_OFFSETS.length; i++) {
            int ch = readU16LE(buf, off + LFN_CHAR_OFFSETS[i]);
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

    private static byte[] readFat16Chain(byte[] img, int fatOffset, int fatBytes, int dataOffset, int clusterSize,
        int clusterCount, int startCluster, int maxOrExactBytes, ParsedTree tree) {
        if (startCluster < 2 || startCluster >= clusterCount + 2) {
            tree.corrupt = true;
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxOrExactBytes, 65536));
        Set<Integer> visited = new HashSet<Integer>();
        int cluster = startCluster;

        while (out.size() < maxOrExactBytes) {
            if (cluster < 2 || cluster >= clusterCount + 2) {
                tree.corrupt = true;
                return null;
            }
            if (!visited.add(Integer.valueOf(cluster))) {
                tree.corrupt = true;
                return null;
            }
            int clusterOff = dataOffset + (cluster - 2) * clusterSize;
            if (clusterOff < 0 || clusterOff + clusterSize > img.length) {
                tree.corrupt = true;
                return null;
            }
            int copyLen = Math.min(clusterSize, maxOrExactBytes - out.size());
            out.write(img, clusterOff, copyLen);
            if (out.size() >= maxOrExactBytes) {
                break;
            }
            int fatEntryOff = fatOffset + cluster * 2;
            if (fatEntryOff + 2 > fatOffset + fatBytes) {
                tree.corrupt = true;
                return null;
            }
            int next = readU16LE(img, fatEntryOff);
            if (next >= 0xFFF8) {
                break;
            }
            if (next < 2 || next == 0xFFF7) {
                tree.corrupt = true;
                return null;
            }
            cluster = next;
        }
        return out.toByteArray();
    }

    private void syncParsedTreeToOcFs(ParsedTree parsed) {
        // 1. Delete files removed by guest (or replaced by a directory), never touching unprojected host files.
        List<String> toDeleteFiles = new ArrayList<String>();
        for (String oldFile : syncedFiles.keySet()) {
            if (!parsed.files.containsKey(oldFile)
                && !unprojectedPathsLower.contains(oldFile.toLowerCase(Locale.ROOT))) {
                toDeleteFiles.add(oldFile);
            }
        }
        for (int i = 0; i < toDeleteFiles.size(); i++) {
            String rel = toDeleteFiles.get(i);
            try {
                ocFs.delete(formatOcPath(rel));
            } catch (Throwable ignored) {}
            syncedFiles.remove(rel);
        }

        // 2. Delete directories removed by guest (deepest-first), never touching unprojected host dirs.
        List<String> toDeleteDirs = new ArrayList<String>();
        for (String oldDir : syncedDirs) {
            if (!parsed.dirs.contains(oldDir) && !unprojectedPathsLower.contains(oldDir.toLowerCase(Locale.ROOT))) {
                toDeleteDirs.add(oldDir);
            }
        }
        Collections.sort(toDeleteDirs, new Comparator<String>() {

            @Override
            public int compare(String a, String b) {
                return Integer.compare(pathDepth(b), pathDepth(a));
            }
        });
        for (int i = 0; i < toDeleteDirs.size(); i++) {
            String rel = toDeleteDirs.get(i);
            try {
                ocFs.delete(formatOcPath(rel));
            } catch (Throwable ignored) {}
            syncedDirs.remove(rel);
        }

        // 3. Create newly added directories (shallowest-first).
        List<String> toCreateDirs = new ArrayList<String>();
        for (String newDir : parsed.dirs) {
            if (!syncedDirs.contains(newDir) && !unprojectedPathsLower.contains(newDir.toLowerCase(Locale.ROOT))) {
                toCreateDirs.add(newDir);
            }
        }
        Collections.sort(toCreateDirs, new Comparator<String>() {

            @Override
            public int compare(String a, String b) {
                return Integer.compare(pathDepth(a), pathDepth(b));
            }
        });
        for (int i = 0; i < toCreateDirs.size(); i++) {
            String rel = toCreateDirs.get(i);
            String ocPath = formatOcPath(rel);
            try {
                if (!ocFs.exists(ocPath)) {
                    ocFs.makeDirectory(ocPath);
                }
                if (ocFs.exists(ocPath) && ocFs.isDirectory(ocPath)) {
                    syncedDirs.add(rel);
                }
            } catch (Throwable ignored) {}
        }

        // 4. Write newly added or modified files (respecting OC floppy capacity and unprojected host entries).
        long spaceTotal = safeSpaceTotal(ocFs);
        Map<String, byte[]> updatedFiles = new HashMap<String, byte[]>();
        for (Map.Entry<String, byte[]> entry : parsed.files.entrySet()) {
            String rel = entry.getKey();
            if (unprojectedPathsLower.contains(rel.toLowerCase(Locale.ROOT))) {
                continue;
            }
            byte[] newData = entry.getValue();
            byte[] oldData = syncedFiles.get(rel);
            if (oldData != null && Arrays.equals(oldData, newData)) {
                continue;
            }
            if (spaceTotal > 0L) {
                long used = safeSpaceUsed(ocFs);
                long oldLen = (oldData != null) ? (long) oldData.length : 0L;
                if (used >= 0L && used - oldLen + (long) newData.length > spaceTotal) {
                    OcRiscVMod.LOG.warn(
                        "OC floppy '{}' full; skipping sync of '{}' ({} bytes).",
                        volumeLabel,
                        rel,
                        newData.length);
                    continue;
                }
            }
            ensureParentDirs(rel);
            if (writeOcFile(rel, newData)) {
                updatedFiles.put(rel, newData);
            }
        }
        syncedFiles.putAll(updatedFiles);
    }

    private void ensureParentDirs(String relPath) {
        int slash = relPath.indexOf('/');
        while (slash > 0) {
            String dirRel = relPath.substring(0, slash);
            if (!syncedDirs.contains(dirRel)) {
                String ocPath = formatOcPath(dirRel);
                try {
                    if (!ocFs.exists(ocPath)) {
                        ocFs.makeDirectory(ocPath);
                    }
                    if (ocFs.exists(ocPath) && ocFs.isDirectory(ocPath)
                        && !unprojectedPathsLower.contains(dirRel.toLowerCase(Locale.ROOT))) {
                        syncedDirs.add(dirRel);
                    }
                } catch (Throwable ignored) {}
            }
            slash = relPath.indexOf('/', slash + 1);
        }
    }

    private boolean writeOcFile(String relPath, byte[] data) {
        String ocPath = formatOcPath(relPath);
        Handle handle = null;
        try {
            int id = ocFs.open(ocPath, Mode.Write);
            handle = ocFs.getHandle(id);
            if (handle == null) {
                return false;
            }
            if (data.length > 0) {
                int pos = 0;
                while (pos < data.length) {
                    int chunk = Math.min(4096, data.length - pos);
                    byte[] slice = (pos == 0 && chunk == data.length) ? data
                        : Arrays.copyOfRange(data, pos, pos + chunk);
                    handle.write(slice);
                    pos += chunk;
                }
            }
            return true;
        } catch (FileNotFoundException e) {
            OcRiscVMod.LOG.warn("Failed to open OC floppy file '{}' for write: {}", relPath, e.getMessage());
            return false;
        } catch (IOException e) {
            OcRiscVMod.LOG.warn("Failed to write OC floppy file '{}': {}", relPath, e.getMessage());
            return false;
        } catch (Throwable e) {
            OcRiscVMod.LOG.warn("Unexpected error writing OC floppy file '{}': {}", relPath, e.getMessage());
            return false;
        } finally {
            if (handle != null) {
                try {
                    handle.close();
                } catch (Throwable ignored) {}
            }
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static int pathDepth(String relPath) {
        int d = 0;
        for (int i = 0; i < relPath.length(); i++) {
            if (relPath.charAt(i) == '/') {
                d++;
            }
        }
        return d;
    }

    private static String stripSlashes(String raw) {
        if (raw == null) {
            return "";
        }
        int start = 0;
        int end = raw.length();
        while (start < end && raw.charAt(start) == '/') {
            start++;
        }
        while (end > start && raw.charAt(end - 1) == '/') {
            end--;
        }
        return raw.substring(start, end);
    }

    private static boolean safeIsReadOnly(FileSystem fs) {
        if (fs == null) {
            return true;
        }
        try {
            return fs.isReadOnly();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static long safeSpaceTotal(FileSystem fs) {
        if (fs == null) {
            return -1L;
        }
        try {
            return fs.spaceTotal();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static long safeSpaceUsed(FileSystem fs) {
        if (fs == null) {
            return -1L;
        }
        try {
            return fs.spaceUsed();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static int readU16LE(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8);
    }

    private static long readU32LE(byte[] buf, int off) {
        return (buf[off] & 0xFFL) | ((buf[off + 1] & 0xFFL) << 8)
            | ((buf[off + 2] & 0xFFL) << 16)
            | ((buf[off + 3] & 0xFFL) << 24);
    }

    private static void putU16LE(byte[] buf, int off, int value) {
        buf[off] = (byte) (value & 0xFF);
        buf[off + 1] = (byte) ((value >>> 8) & 0xFF);
    }

    private static void putU32LE(byte[] buf, int off, long value) {
        buf[off] = (byte) (value & 0xFFL);
        buf[off + 1] = (byte) ((value >>> 8) & 0xFFL);
        buf[off + 2] = (byte) ((value >>> 16) & 0xFFL);
        buf[off + 3] = (byte) ((value >>> 24) & 0xFFL);
    }
}
