package com.ocriscv.optical;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Manages the server-side {@code config/ocriscv/isos/} directory where administrators can place {@code .iso} disc
 * images to burn onto CD, DVD, and EVD media in the Optical Disc Burner.
 */
public final class ServerIsoRegistry {

    private static final String ISO_SUBPATH = "ocriscv" + File.separator + "isos";
    private static final String README_FILENAME = "README.txt";

    private static volatile File isoDirectory;

    private ServerIsoRegistry() {}

    /**
     * Metadata entry describing an available server-side {@code .iso} image.
     */
    public static final class IsoEntry implements Comparable<IsoEntry> {

        public final String name;
        public final long sizeBytes;

        public IsoEntry(String name, long sizeBytes) {
            this.name = name;
            this.sizeBytes = sizeBytes;
        }

        @Override
        public int compareTo(IsoEntry other) {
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
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof IsoEntry)) {
                return false;
            }
            IsoEntry other = (IsoEntry) obj;
            return this.sizeBytes == other.sizeBytes && this.name.equals(other.name);
        }

        @Override
        public int hashCode() {
            int result = this.name.hashCode();
            result = 31 * result + (int) (this.sizeBytes ^ (this.sizeBytes >>> 32));
            return result;
        }

        @Override
        public String toString() {
            return "IsoEntry{name='" + this.name + "', sizeBytes=" + this.sizeBytes + "}";
        }
    }

    /**
     * Initializes the server ISO directory under {@code <modConfigDir>/ocriscv/isos}, creating the directory and a
     * helpful {@code README.txt} if they do not exist.
     */
    public static void init(File modConfigDir) {
        File base = modConfigDir != null ? modConfigDir : new File("config");
        File dir = new File(base, ISO_SUBPATH);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        isoDirectory = dir;
        writeReadmeIfMissing(dir);
    }

    /**
     * Returns the configured server ISO directory, or {@code null} if {@link #init(File)} has not been called.
     */
    public static File getIsoDirectory() {
        return isoDirectory;
    }

    /**
     * Lists all valid {@code .iso} files in the server ISO directory, sorted by filename. Subdirectories and hidden
     * files are ignored.
     */
    public static List<IsoEntry> listIsos() {
        File dir = isoDirectory;
        if (dir == null || !dir.isDirectory()) {
            return Collections.emptyList();
        }
        File[] children = dir.listFiles();
        if (children == null || children.length == 0) {
            return Collections.emptyList();
        }
        List<IsoEntry> entries = new ArrayList<IsoEntry>();
        for (File child : children) {
            if (child == null || !child.isFile() || child.isHidden()) {
                continue;
            }
            String name = child.getName();
            if (!isSafeIsoFilename(name)) {
                continue;
            }
            entries.add(new IsoEntry(name, Math.max(0L, child.length())));
        }
        Collections.sort(entries);
        return entries;
    }

    /**
     * Resolves a server ISO filename safely inside {@link #getIsoDirectory()}, strictly rejecting path traversal,
     * separators, hidden files, non-{@code .iso} files, and non-existent or non-regular files.
     */
    public static File resolveIso(String filename) {
        File dir = isoDirectory;
        if (dir == null || !dir.isDirectory()) {
            return null;
        }
        if (!isSafeIsoFilename(filename)) {
            return null;
        }
        File candidate = new File(dir, filename);
        if (!candidate.exists() || !candidate.isFile()) {
            return null;
        }
        try {
            String canonicalDir = dir.getCanonicalPath();
            String canonicalCandidate = candidate.getCanonicalPath();
            String expectedPrefix = canonicalDir.endsWith(File.separator) ? canonicalDir
                : canonicalDir + File.separator;
            if (!canonicalCandidate.startsWith(expectedPrefix)) {
                return null;
            }
        } catch (IOException e) {
            return null;
        }
        return candidate;
    }

    private static boolean isSafeIsoFilename(String filename) {
        if (filename == null || filename.isEmpty()) {
            return false;
        }
        if (filename.startsWith(".")) {
            return false;
        }
        if (filename.indexOf('/') >= 0 || filename.indexOf('\\') >= 0 || filename.indexOf('\0') >= 0) {
            return false;
        }
        if (filename.contains("..")) {
            return false;
        }
        return filename.toLowerCase(Locale.ROOT)
            .endsWith(".iso");
    }

    private static void writeReadmeIfMissing(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File readme = new File(dir, README_FILENAME);
        if (readme.exists()) {
            return;
        }
        String text = "OpenComputers RISC-V Optical Disc ISO Library\n"
            + "=============================================\n\n"
            + "Drop .iso disc images into this folder so players can:\n"
            + "  1. Stamp them directly onto permanently read-only ROM discs\n"
            + "     (CD-ROM / DVD-ROM / EVD-ROM) using the powered Optical Disc Maker\n"
            + "     (ocriscv:disc_maker), which also fabricates blank -R/-RW media\n"
            + "     and built-in RISC-V Linux Live CDs.\n"
            + "  2. Burn them onto existing writable -R / -RW discs using the powered\n"
            + "     Optical Disc Burner (ocriscv:optical_burner).\n\n"
            + "Supported disc capacities:\n"
            + "  - CD-ROM / CD-R / CD-RW     : 700 MB\n"
            + "  - DVD-ROM / DVD-R / DVD-RW  : 4.7 GB\n"
            + "  - EVD-ROM / EVD-R / EVD-RW  : 8.5 GB\n\n"
            + "Supported image formats:\n"
            + "  - Standard ISO 9660 (including Joliet and Rock Ridge long filenames)\n"
            + "  - Raw flat RV64 kernel/binary images saved with a .iso extension\n"
            + "    (automatically exposed as /boot/kernel.bin and /image.iso)\n\n"
            + "Notes:\n"
            + "  - Only top-level .iso files in this directory are listed.\n"
            + "  - Subdirectories and hidden files are ignored.\n"
            + "  - Images are streamed directly from disk on demand with O(1) RAM.\n";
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
