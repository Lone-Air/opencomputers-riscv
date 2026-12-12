package com.ocriscv.optical;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraftforge.common.DimensionManager;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;

/**
 * Optical disc {@link FileSystem} supporting realistic 64-bit capacities (700 MB CD, 4.7 GB DVD, 8.5 GB EVD).
 *
 * <p>
 * When a world save directory is available (via {@link DimensionManager#getCurrentSaveRootDirectory()} or
 * {@link #setStorageRootOverride(File)}), each disc is assigned a persistent UUID ({@value ItemOpticalDisc#TAG_UUID})
 * and stores its burned files directly under {@code <saveRoot>/ocriscv_discs/<uuid>/} so large images never bloat
 * {@link ItemStack} NBT. When no save directory is available (such as standalone unit tests without a storage override
 * or legacy discs), it falls back transparently to zlib-compressed NBT ({@value ItemOpticalDisc#TAG_ARCHIVE}), capped
 * at 512 KiB.
 */
public class OpticalDiscArchive implements FileSystem {

    private static final int ARCHIVE_MAGIC = 0x4F434441; // "OCDA"
    private static final short ARCHIVE_VERSION = 1;
    private static final int MAX_ENTRIES = 65536;
    private static final int MAX_FILE_BYTES = 16 * 1024 * 1024;
    private static final long MAX_NBT_FALLBACK_BYTES = 512L * 1024L;
    private static final String DISCS_DIR_NAME = "ocriscv_discs";

    private static volatile File storageRootOverride;

    private final ItemStack stack;
    private final Runnable onDirty;
    private final DiscMediaType mediaType;
    private final long capacity;
    private final File diskRoot;

    // In-memory store used only when diskRoot == null (NBT fallback mode).
    private final Map<String, Long> directories = new TreeMap<String, Long>();
    private final Map<String, FileEntry> files = new TreeMap<String, FileEntry>();
    private final Map<Integer, Handle> handles = new HashMap<Integer, Handle>();

    private long rootLastModified;
    private long usedBytes;
    private int nextHandleId = 1;

    public static void setStorageRootOverride(File dir) {
        storageRootOverride = dir;
    }

    public static File getStorageRootOverride() {
        return storageRootOverride;
    }

    public OpticalDiscArchive(ItemStack stack, Runnable onDirty) {
        this.stack = stack;
        this.onDirty = onDirty;
        this.mediaType = ItemOpticalDisc.getMediaType(stack);
        this.capacity = ItemOpticalDisc.getCapacity(stack);
        this.rootLastModified = System.currentTimeMillis();

        File saveRoot = resolveSaveRoot();
        if (saveRoot != null && stack != null) {
            String uuid = ItemOpticalDisc.getOrCreateUuid(stack);
            if (uuid != null) {
                this.diskRoot = new File(new File(saveRoot, DISCS_DIR_NAME), uuid);
            } else {
                this.diskRoot = null;
            }
        } else {
            this.diskRoot = null;
        }

        if (this.diskRoot != null) {
            initDiskBackend();
        } else {
            loadFromStack();
        }
    }

    private static File resolveSaveRoot() {
        File override = storageRootOverride;
        if (override != null) {
            return override;
        }
        try {
            return DimensionManager.getCurrentSaveRootDirectory();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void initDiskBackend() {
        // Migrate any legacy NBT archive bytes into the disk directory if the directory does not yet exist.
        if (!this.diskRoot.exists() && this.stack != null
            && this.stack.hasTagCompound()
            && this.stack.getTagCompound()
                .hasKey(ItemOpticalDisc.TAG_ARCHIVE)) {
            loadFromBytes(
                this.stack.getTagCompound()
                    .getByteArray(ItemOpticalDisc.TAG_ARCHIVE));
            if (!this.directories.isEmpty() || !this.files.isEmpty()) {
                this.diskRoot.mkdirs();
                for (Map.Entry<String, Long> dir : this.directories.entrySet()) {
                    File d = resolveDiskFile(dir.getKey());
                    if (d != null) {
                        d.mkdirs();
                        d.setLastModified(
                            dir.getValue()
                                .longValue());
                    }
                }
                for (Map.Entry<String, FileEntry> entry : this.files.entrySet()) {
                    File f = resolveDiskFile(entry.getKey());
                    if (f != null) {
                        File parent = f.getParentFile();
                        if (parent != null) {
                            parent.mkdirs();
                        }
                        if (writeBytesToFile(f, entry.getValue().data, false)) {
                            f.setLastModified(entry.getValue().lastModified);
                        }
                    }
                }
                this.directories.clear();
                this.files.clear();
                this.stack.getTagCompound()
                    .removeTag(ItemOpticalDisc.TAG_ARCHIVE);
            }
        }

        if (this.diskRoot.isDirectory()) {
            this.usedBytes = computeDirectoryUsedBytes(this.diskRoot);
            this.rootLastModified = this.diskRoot.lastModified();
        } else if (ItemOpticalDisc.getIsoName(this.stack) != null || ItemOpticalDisc.hasBurnedIso(this.stack)) {
            this.usedBytes = ItemOpticalDisc.getUsedBytes(this.stack);
        } else {
            this.usedBytes = 0L;
        }
    }

    private long effectiveWriteLimit() {
        if (this.diskRoot != null) {
            return this.capacity;
        }
        return Math.min(this.capacity, MAX_NBT_FALLBACK_BYTES);
    }

    // -------------------------------------------------------------------------
    // li.cil.oc.api.fs.FileSystem
    // -------------------------------------------------------------------------

    @Override
    public synchronized boolean isReadOnly() {
        return ItemOpticalDisc.isReadOnly(this.stack);
    }

    @Override
    public synchronized long spaceTotal() {
        return this.capacity;
    }

    @Override
    public synchronized long spaceUsed() {
        return this.usedBytes;
    }

    @Override
    public synchronized boolean exists(String path) {
        String norm = normalizePath(path);
        if (norm == null) {
            return false;
        }
        if (norm.isEmpty()) {
            return true;
        }
        if (this.diskRoot != null) {
            File target = resolveDiskFile(norm);
            return target != null && target.exists();
        }
        return this.directories.containsKey(norm) || this.files.containsKey(norm);
    }

    @Override
    public synchronized boolean isDirectory(String path) {
        String norm = normalizePath(path);
        if (norm == null) {
            return false;
        }
        if (norm.isEmpty()) {
            return true;
        }
        if (this.diskRoot != null) {
            File target = resolveDiskFile(norm);
            return target != null && target.isDirectory();
        }
        return this.directories.containsKey(norm);
    }

    @Override
    public synchronized long size(String path) {
        String norm = normalizePath(path);
        if (norm == null || norm.isEmpty()) {
            return 0L;
        }
        if (this.diskRoot != null) {
            File target = resolveDiskFile(norm);
            return target != null && target.isFile() ? target.length() : 0L;
        }
        FileEntry entry = this.files.get(norm);
        return entry != null ? entry.data.length : 0L;
    }

    @Override
    public synchronized long lastModified(String path) {
        String norm = normalizePath(path);
        if (norm == null) {
            return 0L;
        }
        if (this.diskRoot != null) {
            if (norm.isEmpty()) {
                return this.diskRoot.isDirectory() ? this.diskRoot.lastModified() : this.rootLastModified;
            }
            File target = resolveDiskFile(norm);
            return target != null && target.exists() ? target.lastModified() : 0L;
        }
        if (norm.isEmpty()) {
            return this.rootLastModified;
        }
        Long dirTime = this.directories.get(norm);
        if (dirTime != null) {
            return dirTime.longValue();
        }
        FileEntry entry = this.files.get(norm);
        if (entry != null) {
            return entry.lastModified;
        }
        return 0L;
    }

    @Override
    public synchronized String[] list(String path) {
        String norm = normalizePath(path);
        if (norm == null || !isDirectoryInternal(norm)) {
            return null;
        }

        if (this.diskRoot != null) {
            File dir = norm.isEmpty() ? this.diskRoot : resolveDiskFile(norm);
            if (dir == null || !dir.isDirectory()) {
                return new String[0];
            }
            File[] children = dir.listFiles();
            if (children == null || children.length == 0) {
                return new String[0];
            }
            List<String> entries = new ArrayList<String>(children.length);
            for (File child : children) {
                entries.add(child.isDirectory() ? child.getName() + "/" : child.getName());
            }
            Collections.sort(entries);
            return entries.toArray(new String[entries.size()]);
        }

        String prefix = norm.isEmpty() ? "" : norm + "/";
        List<String> entries = new ArrayList<String>();

        for (String dir : this.directories.keySet()) {
            String child = directChildName(dir, prefix);
            if (child != null) {
                entries.add(child + "/");
            }
        }
        for (String file : this.files.keySet()) {
            String child = directChildName(file, prefix);
            if (child != null) {
                entries.add(child);
            }
        }

        Collections.sort(entries);
        return entries.toArray(new String[entries.size()]);
    }

    @Override
    public synchronized boolean makeDirectory(String path) {
        if (isReadOnly()) {
            return false;
        }
        String norm = normalizePath(path);
        if (norm == null || norm.isEmpty()) {
            return false;
        }
        if (this.diskRoot != null) {
            File target = resolveDiskFile(norm);
            if (target == null || target.exists()) {
                return false;
            }
            String parentNorm = parentPath(norm);
            if (!isDirectoryInternal(parentNorm)) {
                return false;
            }
            if (parentNorm.isEmpty() && !this.diskRoot.exists() && !this.diskRoot.mkdirs()) {
                return false;
            }
            if (!target.mkdir()) {
                return false;
            }
            flushToStack();
            return true;
        }

        if (this.directories.containsKey(norm) || this.files.containsKey(norm)) {
            return false;
        }
        String parent = parentPath(norm);
        if (!isDirectoryInternal(parent)) {
            return false;
        }
        long now = System.currentTimeMillis();
        this.directories.put(norm, Long.valueOf(now));
        touchDirectory(parent, now);
        flushToStack();
        return true;
    }

    @Override
    public synchronized boolean delete(String path) {
        if (isReadOnly()) {
            return false;
        }
        String norm = normalizePath(path);
        if (norm == null || norm.isEmpty()) {
            return false;
        }

        if (this.diskRoot != null) {
            File target = resolveDiskFile(norm);
            if (target == null || !target.exists()) {
                return false;
            }
            if (target.isDirectory()) {
                File[] children = target.listFiles();
                if (children != null && children.length > 0) {
                    return false;
                }
                if (!target.delete()) {
                    return false;
                }
                flushToStack();
                return true;
            }
            long removedLen = target.length();
            if (!target.delete()) {
                return false;
            }
            this.usedBytes = Math.max(0L, this.usedBytes - removedLen);
            flushToStack();
            return true;
        }

        FileEntry removedFile = this.files.remove(norm);
        if (removedFile != null) {
            this.usedBytes = Math.max(0L, this.usedBytes - removedFile.data.length);
            touchDirectory(parentPath(norm), System.currentTimeMillis());
            flushToStack();
            return true;
        }

        if (this.directories.containsKey(norm)) {
            String prefix = norm + "/";
            for (String dir : this.directories.keySet()) {
                if (dir.startsWith(prefix)) {
                    return false;
                }
            }
            for (String file : this.files.keySet()) {
                if (file.startsWith(prefix)) {
                    return false;
                }
            }
            this.directories.remove(norm);
            touchDirectory(parentPath(norm), System.currentTimeMillis());
            flushToStack();
            return true;
        }

        return false;
    }

    @Override
    public synchronized boolean rename(String from, String to) throws FileNotFoundException {
        if (isReadOnly()) {
            return false;
        }
        String normFrom = normalizePath(from);
        String normTo = normalizePath(to);
        if (normFrom == null || normFrom.isEmpty() || !existsInternal(normFrom)) {
            throw new FileNotFoundException(from != null ? from : "");
        }
        if (normTo == null || normTo.isEmpty()) {
            return false;
        }
        if (normFrom.equals(normTo)) {
            return true;
        }
        String targetParent = parentPath(normTo);
        if (!isDirectoryInternal(targetParent)) {
            return false;
        }

        if (this.diskRoot != null) {
            File src = resolveDiskFile(normFrom);
            File dst = resolveDiskFile(normTo);
            if (src == null || dst == null || !src.exists()) {
                throw new FileNotFoundException(from != null ? from : "");
            }
            if (src.isDirectory()) {
                boolean sameEntry = dst.exists() && isSameDiskFile(src, dst);
                if (sameEntry) {
                    if (!renameTwoStepSameEntry(src, dst, true)) {
                        return false;
                    }
                    flushToStack();
                    return true;
                }
                if (dst.exists() || normTo.startsWith(normFrom + "/")) {
                    return false;
                }
                if (!src.renameTo(dst)) {
                    return false;
                }
                flushToStack();
                return true;
            }
            if (dst.isDirectory()) {
                return false;
            }
            boolean sameEntry = dst.exists() && isSameDiskFile(src, dst);
            if (sameEntry) {
                // Case-only rename on case-insensitive host filesystems (NTFS/APFS): never delete dst
                // (which IS src!); perform a safe two-step temp rename without mutating usedBytes.
                if (!renameTwoStepSameEntry(src, dst, false)) {
                    return false;
                }
                flushToStack();
                return true;
            }
            long overwrittenLen = 0L;
            if (dst.isFile()) {
                overwrittenLen = dst.length();
                try {
                    Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    return false;
                }
            } else if (!src.renameTo(dst)) {
                return false;
            }
            this.usedBytes = Math.max(0L, this.usedBytes - overwrittenLen);
            flushToStack();
            return true;
        }

        long now = System.currentTimeMillis();
        if (this.files.containsKey(normFrom)) {
            if (this.directories.containsKey(normTo)) {
                return false;
            }
            FileEntry overwritten = this.files.remove(normTo);
            if (overwritten != null) {
                this.usedBytes = Math.max(0L, this.usedBytes - overwritten.data.length);
            }
            FileEntry moved = this.files.remove(normFrom);
            this.files.put(normTo, moved);
            touchDirectory(parentPath(normFrom), now);
            touchDirectory(targetParent, now);
            flushToStack();
            return true;
        }

        if (this.directories.containsKey(normFrom)) {
            String fromPrefix = normFrom + "/";
            if (existsInternal(normTo) || normTo.startsWith(fromPrefix)) {
                return false;
            }
            String toPrefix = normTo + "/";

            Map<String, Long> movedDirs = new TreeMap<String, Long>();
            List<String> dirsToRemove = new ArrayList<String>();
            for (Map.Entry<String, Long> entry : this.directories.entrySet()) {
                String key = entry.getKey();
                if (key.equals(normFrom)) {
                    dirsToRemove.add(key);
                    movedDirs.put(normTo, entry.getValue());
                } else if (key.startsWith(fromPrefix)) {
                    dirsToRemove.add(key);
                    movedDirs.put(toPrefix + key.substring(fromPrefix.length()), entry.getValue());
                }
            }
            for (String key : dirsToRemove) {
                this.directories.remove(key);
            }
            this.directories.putAll(movedDirs);

            Map<String, FileEntry> movedFiles = new TreeMap<String, FileEntry>();
            List<String> filesToRemove = new ArrayList<String>();
            for (Map.Entry<String, FileEntry> entry : this.files.entrySet()) {
                String key = entry.getKey();
                if (key.startsWith(fromPrefix)) {
                    filesToRemove.add(key);
                    movedFiles.put(toPrefix + key.substring(fromPrefix.length()), entry.getValue());
                }
            }
            for (String key : filesToRemove) {
                this.files.remove(key);
            }
            this.files.putAll(movedFiles);

            touchDirectory(parentPath(normFrom), now);
            touchDirectory(targetParent, now);
            flushToStack();
            return true;
        }

        return false;
    }

    private static boolean isSameDiskFile(File a, File b) {
        if (a == null || b == null) {
            return false;
        }
        try {
            return Files.isSameFile(a.toPath(), b.toPath());
        } catch (IOException e) {
            return false;
        }
    }

    static boolean renameTwoStepSameEntry(File src, File dst, boolean isDirectory) {
        File parent = src.getParentFile();
        if (parent == null) {
            return false;
        }
        File tmp = null;
        for (int attempt = 0; attempt < 8; attempt++) {
            File candidate = new File(parent, ".ocrename-" + UUID.randomUUID());
            if (!candidate.exists()) {
                tmp = candidate;
                break;
            }
        }
        if (tmp == null || !src.renameTo(tmp)) {
            return false;
        }
        boolean moved;
        if (isDirectory) {
            moved = tmp.renameTo(dst);
        } else {
            try {
                Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
                moved = true;
            } catch (IOException e) {
                moved = tmp.renameTo(dst);
            }
        }
        if (!moved) {
            tmp.renameTo(src);
            return false;
        }
        return true;
    }

    @Override
    public synchronized boolean setLastModified(String path, long time) {
        if (isReadOnly() || time < 0L) {
            return false;
        }
        String norm = normalizePath(path);
        if (norm == null) {
            return false;
        }
        if (this.diskRoot != null) {
            if (norm.isEmpty()) {
                this.rootLastModified = time;
                if (this.diskRoot.isDirectory()) {
                    this.diskRoot.setLastModified(time);
                }
                flushToStack();
                return true;
            }
            File target = resolveDiskFile(norm);
            if (target == null || !target.exists()) {
                return false;
            }
            boolean ok = target.setLastModified(time);
            if (ok) {
                flushToStack();
            }
            return ok;
        }

        if (norm.isEmpty()) {
            this.rootLastModified = time;
            flushToStack();
            return true;
        }
        if (this.directories.containsKey(norm)) {
            this.directories.put(norm, Long.valueOf(time));
            flushToStack();
            return true;
        }
        FileEntry entry = this.files.get(norm);
        if (entry != null) {
            entry.lastModified = time;
            flushToStack();
            return true;
        }
        return false;
    }

    @Override
    public synchronized int open(String path, Mode mode) throws FileNotFoundException {
        String norm = normalizePath(path);
        if (norm == null || norm.isEmpty() || mode == null) {
            throw new FileNotFoundException(path != null ? path : "");
        }

        if (this.diskRoot != null) {
            return openDisk(path, norm, mode);
        }

        if (mode == Mode.Read) {
            FileEntry entry = this.files.get(norm);
            if (entry == null) {
                throw new FileNotFoundException(path);
            }
            int id = allocateHandleId();
            this.handles.put(Integer.valueOf(id), new ReadHandle(id, Arrays.copyOf(entry.data, entry.data.length)));
            return id;
        }

        if (isReadOnly()) {
            throw new FileNotFoundException("read-only filesystem");
        }
        if (this.directories.containsKey(norm)) {
            throw new FileNotFoundException("is a directory: " + path);
        }
        String parent = parentPath(norm);
        if (!isDirectoryInternal(parent)) {
            throw new FileNotFoundException("parent directory does not exist: " + path);
        }

        long now = System.currentTimeMillis();
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        boolean modifiedOnOpen = false;
        FileEntry existing = this.files.get(norm);

        if (mode == Mode.Write) {
            if (existing != null) {
                this.usedBytes = Math.max(0L, this.usedBytes - existing.data.length);
            }
            this.files.put(norm, new FileEntry(new byte[0], now));
            touchDirectory(parent, now);
            modifiedOnOpen = true;
        } else if (mode == Mode.Append) {
            if (existing != null) {
                buffer.write(existing.data, 0, existing.data.length);
            } else {
                this.files.put(norm, new FileEntry(new byte[0], now));
                touchDirectory(parent, now);
                modifiedOnOpen = true;
            }
        } else {
            throw new FileNotFoundException("unsupported mode");
        }

        int id = allocateHandleId();
        this.handles.put(Integer.valueOf(id), new WriteHandle(id, norm, buffer, modifiedOnOpen));
        return id;
    }

    private int openDisk(String rawPath, String norm, Mode mode) throws FileNotFoundException {
        File target = resolveDiskFile(norm);
        if (target == null) {
            throw new FileNotFoundException(rawPath != null ? rawPath : "");
        }

        if (mode == Mode.Read) {
            if (!target.isFile()) {
                throw new FileNotFoundException(rawPath);
            }
            try {
                RandomAccessFile raf = new RandomAccessFile(target, "r");
                int id = allocateHandleId();
                this.handles.put(Integer.valueOf(id), new DiskReadHandle(id, raf));
                return id;
            } catch (IOException e) {
                throw new FileNotFoundException(rawPath);
            }
        }

        if (isReadOnly()) {
            throw new FileNotFoundException("read-only filesystem");
        }
        if (target.isDirectory()) {
            throw new FileNotFoundException("is a directory: " + rawPath);
        }
        String parentNorm = parentPath(norm);
        if (!isDirectoryInternal(parentNorm)) {
            throw new FileNotFoundException("parent directory does not exist: " + rawPath);
        }
        if (parentNorm.isEmpty() && !this.diskRoot.exists() && !this.diskRoot.mkdirs()) {
            throw new FileNotFoundException("failed to create disc storage root");
        }

        try {
            boolean existed = target.isFile();
            long oldLen = existed ? target.length() : 0L;
            RandomAccessFile raf = new RandomAccessFile(target, "rw");
            boolean modifiedOnOpen = false;
            if (mode == Mode.Write) {
                raf.setLength(0L);
                raf.seek(0L);
                this.usedBytes = Math.max(0L, this.usedBytes - oldLen);
                modifiedOnOpen = true;
            } else if (mode == Mode.Append) {
                raf.seek(raf.length());
                if (!existed) {
                    modifiedOnOpen = true;
                }
            } else {
                raf.close();
                throw new FileNotFoundException("unsupported mode");
            }
            int id = allocateHandleId();
            this.handles.put(Integer.valueOf(id), new DiskWriteHandle(id, raf, modifiedOnOpen));
            return id;
        } catch (FileNotFoundException e) {
            throw e;
        } catch (IOException e) {
            throw new FileNotFoundException(rawPath);
        }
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
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        if (this.diskRoot != null || !this.files.isEmpty() || !this.directories.isEmpty() || nbt == null) {
            return;
        }
        if (nbt.hasKey(ItemOpticalDisc.TAG_ARCHIVE)) {
            loadFromBytes(nbt.getByteArray(ItemOpticalDisc.TAG_ARCHIVE));
        }
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        flushToStack();
    }

    // -------------------------------------------------------------------------
    // Burner operations
    // -------------------------------------------------------------------------

    /**
     * Burns a file at {@code path}, automatically creating any missing parent directories, enforcing read-only state
     * and media capacity, and updating disc metadata.
     */
    public synchronized boolean burnFile(String path, byte[] data) {
        if (isReadOnly()) {
            return false;
        }
        String norm = normalizePath(path);
        if (norm == null || norm.isEmpty()) {
            return false;
        }

        byte[] payload = data != null ? data : new byte[0];

        if (this.diskRoot != null) {
            File target = resolveDiskFile(norm);
            if (target == null || target.isDirectory()) {
                return false;
            }
            if (!checkDiskAncestorsNotFiles(norm)) {
                return false;
            }
            long oldLength = target.isFile() ? target.length() : 0L;
            long projectedUsed = this.usedBytes - oldLength + payload.length;
            if (projectedUsed > effectiveWriteLimit()) {
                return false;
            }
            File parent = target.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return false;
            }
            if (!writeBytesToFile(target, payload, false)) {
                return false;
            }
            this.usedBytes = projectedUsed;
            flushToStack();
            return true;
        }

        if (this.directories.containsKey(norm)) {
            return false;
        }

        byte[] copy = Arrays.copyOf(payload, payload.length);
        FileEntry existing = this.files.get(norm);
        long oldLength = existing != null ? existing.data.length : 0L;
        long projectedUsed = this.usedBytes - oldLength + copy.length;
        if (projectedUsed > effectiveWriteLimit()) {
            return false;
        }

        if (!ensureMemoryAncestors(norm)) {
            return false;
        }

        long now = System.currentTimeMillis();
        this.files.put(norm, new FileEntry(copy, now));
        this.usedBytes = projectedUsed;
        touchDirectory(parentPath(norm), now);
        flushToStack();
        return true;
    }

    /**
     * Appends a chunk of bytes to {@code path} (creating the file and any missing parent directories if needed) for
     * large multi-chunk burns from a RISC-V system.
     */
    public synchronized boolean appendFile(String path, byte[] data) {
        if (isReadOnly()) {
            return false;
        }
        String norm = normalizePath(path);
        if (norm == null || norm.isEmpty()) {
            return false;
        }

        byte[] chunk = data != null ? data : new byte[0];

        if (this.diskRoot != null) {
            File target = resolveDiskFile(norm);
            if (target == null || target.isDirectory()) {
                return false;
            }
            if (!checkDiskAncestorsNotFiles(norm)) {
                return false;
            }
            long projectedUsed = this.usedBytes + chunk.length;
            if (projectedUsed > effectiveWriteLimit()) {
                return false;
            }
            File parent = target.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return false;
            }
            if (!writeBytesToFile(target, chunk, true)) {
                return false;
            }
            this.usedBytes = projectedUsed;
            flushToStack();
            return true;
        }

        if (this.directories.containsKey(norm)) {
            return false;
        }

        long projectedUsed = this.usedBytes + chunk.length;
        if (projectedUsed > effectiveWriteLimit()) {
            return false;
        }
        if (!ensureMemoryAncestors(norm)) {
            return false;
        }

        long now = System.currentTimeMillis();
        FileEntry existing = this.files.get(norm);
        byte[] merged;
        if (existing != null) {
            merged = new byte[existing.data.length + chunk.length];
            System.arraycopy(existing.data, 0, merged, 0, existing.data.length);
            System.arraycopy(chunk, 0, merged, existing.data.length, chunk.length);
        } else {
            merged = Arrays.copyOf(chunk, chunk.length);
        }
        this.files.put(norm, new FileEntry(merged, now));
        this.usedBytes = projectedUsed;
        touchDirectory(parentPath(norm), now);
        flushToStack();
        return true;
    }

    /**
     * Deletes a file or empty directory at {@code path}.
     */
    public synchronized boolean deleteFile(String path) {
        return delete(path);
    }

    /**
     * Creates a directory at {@code path}, automatically creating any missing parent directories.
     */
    public synchronized boolean makeDir(String path) {
        if (isReadOnly()) {
            return false;
        }
        String norm = normalizePath(path);
        if (norm == null || norm.isEmpty()) {
            return false;
        }

        if (this.diskRoot != null) {
            File target = resolveDiskFile(norm);
            if (target == null || target.exists()) {
                return false;
            }
            if (!checkDiskAncestorsNotFiles(norm)) {
                return false;
            }
            if (!target.mkdirs()) {
                return false;
            }
            flushToStack();
            return true;
        }

        if (this.directories.containsKey(norm) || this.files.containsKey(norm)) {
            return false;
        }
        if (!ensureMemoryAncestors(norm)) {
            return false;
        }
        long now = System.currentTimeMillis();
        this.directories.put(norm, Long.valueOf(now));
        touchDirectory(parentPath(norm), now);
        flushToStack();
        return true;
    }

    /**
     * Wipes all files, directories, and any burned ISO reference on an erasable disc ({@link DiscMediaType#CDRW},
     * {@link DiscMediaType#DVDRW}, or {@link DiscMediaType#EVDRW}), closing all open handles and resetting usage to 0.
     */
    public synchronized boolean erase() {
        if (this.mediaType == null || !this.mediaType.isErasable()
            || ItemOpticalDisc.getDistroId(this.stack) != null
            || ItemOpticalDisc.isFinalized(this.stack)) {
            return false;
        }

        List<Handle> openHandles = new ArrayList<Handle>(this.handles.values());
        this.handles.clear();
        for (Handle handle : openHandles) {
            if (handle instanceof WriteHandle) {
                ((WriteHandle) handle).discardAndClose();
            } else if (handle instanceof DiskWriteHandle) {
                ((DiskWriteHandle) handle).discardAndClose();
            } else {
                handle.close();
            }
        }

        if (this.diskRoot != null && this.diskRoot.exists()) {
            deleteRecursively(this.diskRoot);
        }
        this.files.clear();
        this.directories.clear();

        if (this.stack != null) {
            ItemOpticalDisc.clearIsoName(this.stack);
            if (this.stack.hasTagCompound()) {
                this.stack.getTagCompound()
                    .removeTag(ItemOpticalDisc.TAG_ARCHIVE);
            }
        }

        this.usedBytes = 0L;
        this.rootLastModified = System.currentTimeMillis();
        flushToStack();
        return true;
    }

    /**
     * Finalizes a writable recordable disc ({@link DiscMediaType#CDR}, {@link DiscMediaType#DVDR},
     * {@link DiscMediaType#EVDR}) so it becomes permanently read-only.
     */
    public synchronized boolean finalizeDisc() {
        if (this.mediaType == null || !this.mediaType.isFinalizable()
            || ItemOpticalDisc.isFinalized(this.stack)
            || ItemOpticalDisc.getDistroId(this.stack) != null) {
            return false;
        }
        close();
        ItemOpticalDisc.setFinalized(this.stack, true);
        flushToStack();
        return true;
    }

    /**
     * Persists disc metadata ({@value ItemOpticalDisc#TAG_USED}, plus {@value ItemOpticalDisc#TAG_ARCHIVE} in NBT
     * fallback mode) to the {@link ItemStack} NBT and invokes {@code onDirty}.
     */
    public synchronized void flushToStack() {
        if (this.stack == null) {
            return;
        }
        NBTTagCompound tag = ItemOpticalDisc.getOrCreateTag(this.stack);
        if (this.diskRoot != null) {
            ItemOpticalDisc.getOrCreateUuid(this.stack);
            if (tag.hasKey(ItemOpticalDisc.TAG_ARCHIVE)) {
                tag.removeTag(ItemOpticalDisc.TAG_ARCHIVE);
            }
        } else {
            byte[] compressed = encodeToBytes();
            if (compressed.length <= MAX_NBT_FALLBACK_BYTES) {
                tag.setByteArray(ItemOpticalDisc.TAG_ARCHIVE, compressed);
            }
        }
        ItemOpticalDisc.setUsedBytes(this.stack, this.usedBytes);
        if (this.onDirty != null) {
            this.onDirty.run();
        }
    }

    // -------------------------------------------------------------------------
    // Disk & NBT internal helpers
    // -------------------------------------------------------------------------

    private File resolveDiskFile(String normPath) {
        if (this.diskRoot == null || normPath == null) {
            return null;
        }
        if (normPath.isEmpty()) {
            return this.diskRoot;
        }
        File candidate = new File(this.diskRoot, normPath.replace('/', File.separatorChar));
        try {
            String rootCanon = this.diskRoot.getCanonicalPath();
            String candCanon = candidate.getCanonicalPath();
            String prefix = rootCanon.endsWith(File.separator) ? rootCanon : rootCanon + File.separator;
            if (!candCanon.equals(rootCanon) && !candCanon.startsWith(prefix)) {
                return null;
            }
        } catch (IOException ignored) {
            return null;
        }
        return candidate;
    }

    private boolean checkDiskAncestorsNotFiles(String normPath) {
        String[] parts = normPath.split("/");
        StringBuilder ancestor = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (i > 0) {
                ancestor.append('/');
            }
            ancestor.append(parts[i]);
            File f = resolveDiskFile(ancestor.toString());
            if (f == null || (f.exists() && !f.isDirectory())) {
                return false;
            }
        }
        return true;
    }

    private boolean ensureMemoryAncestors(String normPath) {
        String[] parts = normPath.split("/");
        StringBuilder ancestor = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (i > 0) {
                ancestor.append('/');
            }
            ancestor.append(parts[i]);
            if (this.files.containsKey(ancestor.toString())) {
                return false;
            }
        }
        long now = System.currentTimeMillis();
        ancestor.setLength(0);
        for (int i = 0; i < parts.length - 1; i++) {
            if (i > 0) {
                ancestor.append('/');
            }
            ancestor.append(parts[i]);
            String dirPath = ancestor.toString();
            if (!this.directories.containsKey(dirPath)) {
                this.directories.put(dirPath, Long.valueOf(now));
            }
        }
        return true;
    }

    private static boolean writeBytesToFile(File file, byte[] data, boolean append) {
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(file, append);
            if (data != null && data.length > 0) {
                fos.write(data);
            }
            fos.flush();
            return true;
        } catch (IOException ignored) {
            return false;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private static long computeDirectoryUsedBytes(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return 0L;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return 0L;
        }
        long total = 0L;
        for (File child : children) {
            if (child.isDirectory()) {
                total += computeDirectoryUsedBytes(child);
            } else if (child.isFile()) {
                total += child.length();
            }
        }
        return total;
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        file.delete();
    }

    private void loadFromStack() {
        if (this.stack == null || !this.stack.hasTagCompound()) {
            return;
        }
        NBTTagCompound tag = this.stack.getTagCompound();
        if (tag.hasKey(ItemOpticalDisc.TAG_ARCHIVE)) {
            loadFromBytes(tag.getByteArray(ItemOpticalDisc.TAG_ARCHIVE));
        } else if (ItemOpticalDisc.getIsoName(this.stack) != null || ItemOpticalDisc.hasBurnedIso(this.stack)) {
            this.usedBytes = ItemOpticalDisc.getUsedBytes(this.stack);
        }
    }

    private byte[] encodeToBytes() {
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        try {
            DeflaterOutputStream zos = new DeflaterOutputStream(rawOut, deflater);
            DataOutputStream dos = new DataOutputStream(zos);
            dos.writeInt(ARCHIVE_MAGIC);
            dos.writeShort(ARCHIVE_VERSION);
            dos.writeInt(this.directories.size());
            for (Map.Entry<String, Long> entry : this.directories.entrySet()) {
                dos.writeUTF(entry.getKey());
                dos.writeLong(
                    entry.getValue()
                        .longValue());
            }
            dos.writeInt(this.files.size());
            for (Map.Entry<String, FileEntry> entry : this.files.entrySet()) {
                dos.writeUTF(entry.getKey());
                FileEntry file = entry.getValue();
                dos.writeLong(file.lastModified);
                dos.writeInt(file.data.length);
                dos.write(file.data);
            }
            dos.flush();
            zos.finish();
            dos.close();
        } catch (IOException ignored) {
            return new byte[0];
        } finally {
            deflater.end();
        }
        return rawOut.toByteArray();
    }

    private void loadFromBytes(byte[] compressed) {
        this.directories.clear();
        this.files.clear();
        this.usedBytes = 0L;

        if (compressed == null || compressed.length == 0) {
            return;
        }

        Inflater inflater = new Inflater();
        try {
            InflaterInputStream zis = new InflaterInputStream(new ByteArrayInputStream(compressed), inflater);
            DataInputStream dis = new DataInputStream(zis);

            int magic = dis.readInt();
            short version = dis.readShort();
            if (magic != ARCHIVE_MAGIC || version != ARCHIVE_VERSION) {
                return;
            }

            int dirCount = dis.readInt();
            if (dirCount < 0 || dirCount > MAX_ENTRIES) {
                return;
            }
            for (int i = 0; i < dirCount; i++) {
                String path = normalizePath(dis.readUTF());
                long mtime = dis.readLong();
                if (path != null && !path.isEmpty()) {
                    this.directories.put(path, Long.valueOf(mtime));
                }
            }

            int fileCount = dis.readInt();
            if (fileCount < 0 || fileCount > MAX_ENTRIES) {
                this.directories.clear();
                return;
            }
            long totalUsed = 0L;
            for (int i = 0; i < fileCount; i++) {
                String path = normalizePath(dis.readUTF());
                long mtime = dis.readLong();
                int length = dis.readInt();
                if (length < 0 || length > MAX_FILE_BYTES) {
                    this.directories.clear();
                    this.files.clear();
                    this.usedBytes = 0L;
                    return;
                }
                byte[] data = new byte[length];
                dis.readFully(data);
                if (path != null && !path.isEmpty()) {
                    ensureParentsExist(path, mtime);
                    this.files.put(path, new FileEntry(data, mtime));
                    totalUsed += length;
                }
            }
            this.usedBytes = totalUsed;
        } catch (IOException ignored) {
            this.directories.clear();
            this.files.clear();
            this.usedBytes = 0L;
        } finally {
            inflater.end();
        }
    }

    private void ensureParentsExist(String path, long mtime) {
        String parent = parentPath(path);
        while (!parent.isEmpty()) {
            if (!this.directories.containsKey(parent)) {
                this.directories.put(parent, Long.valueOf(mtime));
            }
            parent = parentPath(parent);
        }
    }

    private boolean existsInternal(String norm) {
        if (norm.isEmpty()) {
            return true;
        }
        if (this.diskRoot != null) {
            File f = resolveDiskFile(norm);
            return f != null && f.exists();
        }
        return this.directories.containsKey(norm) || this.files.containsKey(norm);
    }

    private boolean isDirectoryInternal(String norm) {
        if (norm.isEmpty()) {
            return true;
        }
        if (this.diskRoot != null) {
            File f = resolveDiskFile(norm);
            return f != null && f.isDirectory();
        }
        return this.directories.containsKey(norm);
    }

    private void touchDirectory(String normDir, long now) {
        if (normDir.isEmpty()) {
            this.rootLastModified = now;
        } else if (this.directories.containsKey(normDir)) {
            this.directories.put(normDir, Long.valueOf(now));
        }
    }

    private int allocateHandleId() {
        int id = this.nextHandleId++;
        if (this.nextHandleId <= 0) {
            this.nextHandleId = 1;
        }
        return id;
    }

    private static String directChildName(String fullPath, String prefix) {
        if (!fullPath.startsWith(prefix)) {
            return null;
        }
        String rest = fullPath.substring(prefix.length());
        if (rest.isEmpty() || rest.indexOf('/') >= 0) {
            return null;
        }
        return rest;
    }

    private static String parentPath(String normPath) {
        int idx = normPath.lastIndexOf('/');
        return idx < 0 ? "" : normPath.substring(0, idx);
    }

    private static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.indexOf('\0') >= 0) {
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
        if (segments.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segments.size(); i++) {
            if (i > 0) {
                sb.append('/');
            }
            sb.append(segments.get(i));
        }
        return sb.toString();
    }

    // -------------------------------------------------------------------------
    // Handles (in-memory NBT fallback + disk-backed streaming)
    // -------------------------------------------------------------------------

    private static final class FileEntry {

        final byte[] data;
        long lastModified;

        FileEntry(byte[] data, long lastModified) {
            this.data = data;
            this.lastModified = lastModified;
        }
    }

    private final class ReadHandle implements Handle {

        private final int id;
        private final byte[] data;
        private int position;
        private boolean closed;

        ReadHandle(int id, byte[] data) {
            this.id = id;
            this.data = data;
        }

        @Override
        public long position() {
            synchronized (OpticalDiscArchive.this) {
                return this.position;
            }
        }

        @Override
        public long length() {
            synchronized (OpticalDiscArchive.this) {
                return this.data.length;
            }
        }

        @Override
        public void close() {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    return;
                }
                this.closed = true;
                OpticalDiscArchive.this.handles.remove(Integer.valueOf(this.id));
            }
        }

        @Override
        public int read(byte[] into) throws IOException {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    throw new IOException("handle is closed");
                }
                if (into == null || into.length == 0) {
                    return 0;
                }
                if (this.position >= this.data.length) {
                    return -1;
                }
                int count = Math.min(into.length, this.data.length - this.position);
                System.arraycopy(this.data, this.position, into, 0, count);
                this.position += count;
                return count;
            }
        }

        @Override
        public long seek(long to) throws IOException {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    throw new IOException("handle is closed");
                }
                if (to < 0L) {
                    throw new IOException("invalid seek offset");
                }
                this.position = (int) Math.min(to, this.data.length);
                return this.position;
            }
        }

        @Override
        public void write(byte[] value) throws IOException {
            throw new IOException("bad file descriptor");
        }
    }

    private final class WriteHandle implements Handle {

        private final int id;
        private final String path;
        private final ByteArrayOutputStream buffer;
        private boolean dirty;
        private boolean closed;

        WriteHandle(int id, String path, ByteArrayOutputStream buffer, boolean dirty) {
            this.id = id;
            this.path = path;
            this.buffer = buffer;
            this.dirty = dirty;
        }

        @Override
        public long position() {
            synchronized (OpticalDiscArchive.this) {
                return this.buffer.size();
            }
        }

        @Override
        public long length() {
            synchronized (OpticalDiscArchive.this) {
                return this.buffer.size();
            }
        }

        @Override
        public void close() {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    return;
                }
                this.closed = true;
                OpticalDiscArchive.this.handles.remove(Integer.valueOf(this.id));
                if (this.dirty) {
                    this.dirty = false;
                    flushToStack();
                }
            }
        }

        void discardAndClose() {
            synchronized (OpticalDiscArchive.this) {
                this.dirty = false;
                this.closed = true;
                OpticalDiscArchive.this.handles.remove(Integer.valueOf(this.id));
            }
        }

        @Override
        public int read(byte[] into) throws IOException {
            throw new IOException("bad file descriptor");
        }

        @Override
        public long seek(long to) throws IOException {
            throw new IOException("bad file descriptor");
        }

        @Override
        public void write(byte[] value) throws IOException {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    throw new IOException("handle is closed");
                }
                if (isReadOnly()) {
                    throw new IOException("read-only filesystem");
                }
                if (value == null || value.length == 0) {
                    return;
                }
                FileEntry existing = OpticalDiscArchive.this.files.get(this.path);
                long currentLen = existing != null ? existing.data.length : 0L;
                long newLen = (long) this.buffer.size() + value.length;
                long projectedUsed = OpticalDiscArchive.this.usedBytes - currentLen + newLen;
                if (projectedUsed > effectiveWriteLimit()) {
                    throw new IOException("not enough space");
                }
                this.buffer.write(value);
                byte[] updated = this.buffer.toByteArray();
                OpticalDiscArchive.this.files.put(this.path, new FileEntry(updated, System.currentTimeMillis()));
                OpticalDiscArchive.this.usedBytes = projectedUsed;
                this.dirty = true;
            }
        }
    }

    private final class DiskReadHandle implements Handle {

        private final int id;
        private final RandomAccessFile raf;
        private boolean closed;

        DiskReadHandle(int id, RandomAccessFile raf) {
            this.id = id;
            this.raf = raf;
        }

        @Override
        public long position() {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    return 0L;
                }
                try {
                    return this.raf.getFilePointer();
                } catch (IOException ignored) {
                    return 0L;
                }
            }
        }

        @Override
        public long length() {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    return 0L;
                }
                try {
                    return this.raf.length();
                } catch (IOException ignored) {
                    return 0L;
                }
            }
        }

        @Override
        public void close() {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    return;
                }
                this.closed = true;
                OpticalDiscArchive.this.handles.remove(Integer.valueOf(this.id));
                try {
                    this.raf.close();
                } catch (IOException ignored) {}
            }
        }

        @Override
        public int read(byte[] into) throws IOException {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    throw new IOException("handle is closed");
                }
                if (into == null || into.length == 0) {
                    return 0;
                }
                return this.raf.read(into);
            }
        }

        @Override
        public long seek(long to) throws IOException {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    throw new IOException("handle is closed");
                }
                if (to < 0L) {
                    throw new IOException("invalid seek offset");
                }
                long clamped = Math.min(to, this.raf.length());
                this.raf.seek(clamped);
                return clamped;
            }
        }

        @Override
        public void write(byte[] value) throws IOException {
            throw new IOException("bad file descriptor");
        }
    }

    private final class DiskWriteHandle implements Handle {

        private final int id;
        private final RandomAccessFile raf;
        private boolean dirty;
        private boolean closed;

        DiskWriteHandle(int id, RandomAccessFile raf, boolean dirty) {
            this.id = id;
            this.raf = raf;
            this.dirty = dirty;
        }

        @Override
        public long position() {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    return 0L;
                }
                try {
                    return this.raf.getFilePointer();
                } catch (IOException ignored) {
                    return 0L;
                }
            }
        }

        @Override
        public long length() {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    return 0L;
                }
                try {
                    return this.raf.length();
                } catch (IOException ignored) {
                    return 0L;
                }
            }
        }

        @Override
        public void close() {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    return;
                }
                this.closed = true;
                OpticalDiscArchive.this.handles.remove(Integer.valueOf(this.id));
                try {
                    this.raf.close();
                } catch (IOException ignored) {}
                if (this.dirty) {
                    this.dirty = false;
                    flushToStack();
                }
            }
        }

        void discardAndClose() {
            synchronized (OpticalDiscArchive.this) {
                this.dirty = false;
                this.closed = true;
                OpticalDiscArchive.this.handles.remove(Integer.valueOf(this.id));
                try {
                    this.raf.close();
                } catch (IOException ignored) {}
            }
        }

        @Override
        public int read(byte[] into) throws IOException {
            throw new IOException("bad file descriptor");
        }

        @Override
        public long seek(long to) throws IOException {
            throw new IOException("bad file descriptor");
        }

        @Override
        public void write(byte[] value) throws IOException {
            synchronized (OpticalDiscArchive.this) {
                if (this.closed) {
                    throw new IOException("handle is closed");
                }
                if (isReadOnly()) {
                    throw new IOException("read-only filesystem");
                }
                if (value == null || value.length == 0) {
                    return;
                }
                long projectedUsed = OpticalDiscArchive.this.usedBytes + value.length;
                if (projectedUsed > effectiveWriteLimit()) {
                    throw new IOException("not enough space");
                }
                this.raf.write(value);
                OpticalDiscArchive.this.usedBytes = projectedUsed;
                this.dirty = true;
            }
        }
    }
}
