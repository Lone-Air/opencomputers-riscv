package com.ocriscv.storage;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.ocriscv.storage.disk.DiskImageFormat;
import com.ocriscv.storage.disk.DiskImageProbeResult;
import com.ocriscv.storage.disk.VirtualDiskImageFactory;

/**
 * Manages the server-side {@code config/ocriscv/disks/} library of virtual hard disk images
 * available to the Data Downloader ({@code ocriscv:data_downloader}).
 *
 * <p>
 * Security &amp; performance guarantees:
 * <ul>
 * <li>Lists only top-level regular non-hidden files with supported disk image extensions.</li>
 * <li>Strictly rejects symlinks, {@code ..}, path separators, NUL bytes, and any path whose
 * canonical location escapes the configured disks directory.</li>
 * <li>Hides sibling {@code -flat.vmdk} extent files referenced by a valid {@code monolithicFlat}
 * {@code .vmdk} descriptor so players only see the mountable descriptor entry.</li>
 * <li>Caches fast header-only probe results keyed by {@code (name, length, lastModified)} for
 * instant GUI refresh without re-parsing headers on every click.</li>
 * </ul>
 */
public final class ServerDiskRegistry {

    private static final String DISKS_SUBPATH = "ocriscv" + File.separator + "disks";
    private static final String README_FILENAME = "README.txt";
    private static final int MAX_CACHE_ENTRIES = 1024;

    private static volatile File disksDirectory;
    private static volatile File testDirectoryOverride;

    private static final Object CACHE_LOCK = new Object();
    private static final Map<String, CachedProbe> PROBE_CACHE = new HashMap<String, CachedProbe>();

    private ServerDiskRegistry() {}

    /**
     * Metadata entry describing a server-side virtual hard disk image.
     */
    public static final class DiskImageEntry implements Comparable<DiskImageEntry> {

        public final String name;
        public final DiskImageFormat format;
        public final long virtualSizeBytes;
        public final long fileSizeBytes;
        public final boolean exactSize;
        public final boolean valid;
        public final String errorReason;

        public DiskImageEntry(String name, DiskImageFormat format, long virtualSizeBytes, long fileSizeBytes,
            boolean exactSize, boolean valid, String errorReason) {
            this.name = name != null ? name : "";
            this.format = format != null ? format : DiskImageFormat.UNKNOWN;
            this.virtualSizeBytes = Math.max(0L, virtualSizeBytes);
            this.fileSizeBytes = Math.max(0L, fileSizeBytes);
            this.exactSize = exactSize;
            this.valid = valid;
            this.errorReason = errorReason != null ? errorReason : "";
        }

        @Override
        public int compareTo(DiskImageEntry other) {
            if (other == null) {
                return 1;
            }
            int cmp = this.name.compareToIgnoreCase(other.name);
            if (cmp != 0) {
                return cmp;
            }
            return this.name.compareTo(other.name);
        }

        @Override
        public String toString() {
            return "DiskImageEntry{name='" + name
                + "', format="
                + format
                + ", virtualSizeBytes="
                + virtualSizeBytes
                + ", fileSizeBytes="
                + fileSizeBytes
                + ", exactSize="
                + exactSize
                + ", valid="
                + valid
                + "}";
        }
    }

    private static final class CachedProbe {

        final long length;
        final long lastModified;
        final DiskImageProbeResult probe;
        final DiskImageEntry entry;

        CachedProbe(long length, long lastModified, DiskImageProbeResult probe, DiskImageEntry entry) {
            this.length = length;
            this.lastModified = lastModified;
            this.probe = probe;
            this.entry = entry;
        }
    }

    /**
     * Initializes the server disks directory under {@code <modConfigDir>/ocriscv/disks}, creating
     * the directory and a helpful {@code README.txt} if they do not exist.
     */
    public static void init(File modConfigDir) {
        File base = modConfigDir != null ? modConfigDir : new File("config");
        File dir = new File(base, DISKS_SUBPATH);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        disksDirectory = dir;
        clearCache();
        writeReadmeIfMissing(dir);
    }

    /** Overrides the disks directory for headless JUnit tests ({@code null} clears override). */
    public static void setDirectoryOverrideForTest(File dir) {
        testDirectoryOverride = dir;
        clearCache();
    }

    /** Clears the header probe cache (e.g. after test directory override changes). */
    public static void clearCache() {
        synchronized (CACHE_LOCK) {
            PROBE_CACHE.clear();
        }
    }

    /** Returns the effective server disks directory, honoring any test override. */
    public static File getDisksDirectory() {
        File override = testDirectoryOverride;
        return override != null ? override : disksDirectory;
    }

    /**
     * Lists all top-level supported disk images in the server disks directory, sorted by filename,
     * hiding sibling {@code -flat.vmdk} extents referenced by valid {@code monolithicFlat}
     * descriptors.
     */
    public static List<DiskImageEntry> listImages() {
        File dir = getDisksDirectory();
        if (dir == null || !dir.isDirectory()) {
            return Collections.emptyList();
        }
        File[] children = dir.listFiles();
        if (children == null || children.length == 0) {
            return Collections.emptyList();
        }

        String canonicalDir;
        try {
            canonicalDir = dir.getCanonicalPath();
        } catch (IOException e) {
            return Collections.emptyList();
        }
        String expectedPrefix = canonicalDir.endsWith(File.separator) ? canonicalDir : canonicalDir + File.separator;

        List<CachedProbe> scanned = new ArrayList<CachedProbe>();
        Set<String> hiddenExtents = new HashSet<String>();
        Set<String> presentNames = new HashSet<String>();

        for (File child : children) {
            if (child == null) {
                continue;
            }
            String name = child.getName();
            if (!isSafeDiskFilename(name) || child.isHidden()) {
                continue;
            }
            if (Files.isSymbolicLink(child.toPath()) || !child.isFile()) {
                continue;
            }
            if (!isContainedInCanonicalDir(child, expectedPrefix, canonicalDir)) {
                continue;
            }
            presentNames.add(dir.getPath() + "|" + name);
            CachedProbe cached = getOrProbe(dir, child, name);
            scanned.add(cached);
            if (cached.probe.valid && cached.probe.referencedExtentName != null
                && !cached.probe.referencedExtentName.isEmpty()) {
                hiddenExtents.add(cached.probe.referencedExtentName.toLowerCase(Locale.ROOT));
            }
        }

        // Prune deleted files from cache so long-running servers never leak memory
        synchronized (CACHE_LOCK) {
            if (PROBE_CACHE.size() > presentNames.size() + 64) {
                PROBE_CACHE.keySet()
                    .retainAll(presentNames);
            }
        }

        List<DiskImageEntry> entries = new ArrayList<DiskImageEntry>(scanned.size());
        for (int i = 0; i < scanned.size(); i++) {
            DiskImageEntry entry = scanned.get(i).entry;
            if (hiddenExtents.contains(entry.name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            entries.add(entry);
        }
        Collections.sort(entries);
        return entries;
    }

    /**
     * Resolves a server disk image filename safely inside {@link #getDisksDirectory()}, strictly
     * rejecting path traversal, separators, hidden files, symlinks, unsupported extensions, and
     * canonical directory escape.
     */
    public static File resolveImage(String filename) {
        File dir = getDisksDirectory();
        if (dir == null || !dir.isDirectory()) {
            return null;
        }
        if (!isSafeDiskFilename(filename)) {
            return null;
        }
        File candidate = new File(dir, filename);
        if (Files.isSymbolicLink(candidate.toPath())) {
            return null;
        }
        if (!candidate.exists() || !candidate.isFile() || candidate.isHidden()) {
            return null;
        }
        try {
            String canonicalDir = dir.getCanonicalPath();
            String expectedPrefix = canonicalDir.endsWith(File.separator) ? canonicalDir
                : canonicalDir + File.separator;
            if (!isContainedInCanonicalDir(candidate, expectedPrefix, canonicalDir)) {
                return null;
            }
        } catch (IOException e) {
            return null;
        }
        return candidate;
    }

    private static CachedProbe getOrProbe(File dir, File child, String name) {
        long length = Math.max(0L, child.length());
        long lastModified = child.lastModified();
        String cacheKey = dir.getPath() + "|" + name;

        synchronized (CACHE_LOCK) {
            CachedProbe existing = PROBE_CACHE.get(cacheKey);
            if (existing != null && existing.length == length && existing.lastModified == lastModified) {
                return existing;
            }
        }

        DiskImageProbeResult probe = VirtualDiskImageFactory.probe(child);
        long effectiveFileSize = length;
        if (probe.valid && probe.referencedExtentName != null && !probe.referencedExtentName.isEmpty()) {
            File ext = new File(dir, probe.referencedExtentName);
            if (ext.isFile() && !Files.isSymbolicLink(ext.toPath())) {
                effectiveFileSize += Math.max(0L, ext.length());
            }
        }
        DiskImageEntry entry = new DiskImageEntry(
            name,
            probe.format,
            probe.virtualSizeBytes,
            effectiveFileSize,
            probe.exactSize,
            probe.valid,
            probe.errorReason);
        CachedProbe fresh = new CachedProbe(length, lastModified, probe, entry);

        synchronized (CACHE_LOCK) {
            if (PROBE_CACHE.size() >= MAX_CACHE_ENTRIES) {
                PROBE_CACHE.clear();
            }
            PROBE_CACHE.put(cacheKey, fresh);
        }
        return fresh;
    }

    private static boolean isContainedInCanonicalDir(File candidate, String expectedPrefix, String canonicalDir) {
        try {
            String canonicalCandidate = candidate.getCanonicalPath();
            if (!canonicalCandidate.startsWith(expectedPrefix)) {
                return false;
            }
            File parent = candidate.getCanonicalFile()
                .getParentFile();
            return parent != null && canonicalDir.equals(parent.getCanonicalPath());
        } catch (IOException e) {
            return false;
        }
    }

    public static boolean isSafeDiskFilename(String filename) {
        if (filename == null || filename.isEmpty()) {
            return false;
        }
        if (filename.startsWith(".") || README_FILENAME.equalsIgnoreCase(filename)) {
            return false;
        }
        if (filename.indexOf('/') >= 0 || filename.indexOf('\\') >= 0 || filename.indexOf('\0') >= 0) {
            return false;
        }
        if (filename.contains("..")) {
            return false;
        }
        return VirtualDiskImageFactory.hasSupportedExtension(filename);
    }

    private static void writeReadmeIfMissing(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File readme = new File(dir, README_FILENAME);
        if (readme.exists()) {
            return;
        }
        String text = "OpenComputers RISC-V Virtual Hard Disk Image Library\n"
            + "====================================================\n\n"
            + "Drop virtual hard disk images into this folder so players can flash them\n"
            + "onto high-capacity OC Hard Disk Drives (128 MB .. 4 GB) using the powered\n"
            + "Data Downloader block (ocriscv:data_downloader).\n\n"
            + "Supported Virtual Hard Disk Formats (8 formats, pure Java, O(1) sparse skip):\n"
            + "  1. .svhd               - Native OC-RISC-V Sparse Virtual Hard Disk (OCSVHD1)\n"
            + "  2. .raw / .img         - Raw flat disk image\n"
            + "  3. .img.gz / .raw.gz   - Gzip-compressed raw disk image (streamed, anti-zip-bomb)\n"
            + "  4. .qcow2              - QEMU QCOW2 v2/v3 (standard, sparse zero, & zlib-compressed)\n"
            + "  5. .vhd                - Microsoft VHD (Fixed & Dynamic)\n"
            + "  6. .vhdx               - Microsoft VHDX (Dynamic/Fixed, CRC32C verified)\n"
            + "  7. .vmdk               - VMware VMDK (monolithicSparse, streamOptimized, monolithicFlat)\n"
            + "  8. .vdi                - VirtualBox VDI v1.1 (Dynamic & Fixed)\n\n"
            + "Usage:\n"
            + "  1. Place a supported disk image into this directory (config/ocriscv/disks/).\n"
            + "  2. Insert an OC Large HDD (128 MB, 256 MB, 512 MB, 1 GB, or 4 GB) into a\n"
            + "     powered Data Downloader block and click Refresh -> select image -> Download.\n"
            + "  3. Insert the flashed HDD into a RISC-V Computer Case / Server to boot directly\n"
            + "     via VirtIO-Blk (/dev/vda) with full sparse host storage efficiency.\n\n"
            + "Security Notes:\n"
            + "  - Only top-level regular non-hidden files are listed; symlinks and subdirectories\n"
            + "    are ignored.\n"
            + "  - Images referencing external backing/parent files (QCOW2 backing_file, VHD/VHDX/VDI\n"
            + "    differencing disks, VMDK parentFileNameHint) are rejected.\n"
            + "  - For monolithicFlat VMDK pairs (foo.vmdk + foo-flat.vmdk), place both files in\n"
            + "    this folder; the sibling -flat.vmdk extent is hidden automatically.\n";
        OutputStreamWriter writer = null;
        try {
            writer = new OutputStreamWriter(new FileOutputStream(readme), StandardCharsets.UTF_8);
            writer.write(text);
        } catch (IOException ignored) {
            // Best-effort helper file.
        } finally {
            if (writer != null) {
                try {
                    writer.close();
                } catch (IOException ignored) {}
            }
        }
    }
}
