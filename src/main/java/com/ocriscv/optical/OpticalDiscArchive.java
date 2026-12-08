package com.ocriscv.optical;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;

/**
 * Portable zlib-compressed NBT-backed {@link FileSystem} stored directly inside an optical disc {@link ItemStack}'s
 * NBT compound ({@value ItemOpticalDisc#TAG_ARCHIVE}).
 *
 * <p>
 * Because all burned files and directories live inside the item stack's NBT, moving a burned CD-R or CD-RW between
 * optical drives, chests, players, or worlds automatically migrates its complete filesystem contents.
 */
public class OpticalDiscArchive implements FileSystem {

    private static final int ARCHIVE_MAGIC = 0x4F434441; // "OCDA"
    private static final short ARCHIVE_VERSION = 1;
    private static final int MAX_ENTRIES = 65536;
    private static final int MAX_FILE_BYTES = 16 * 1024 * 1024;

    private final ItemStack stack;
    private final Runnable onDirty;
    private final DiscMediaType mediaType;
    private final long capacity;

    private final Map<String, Long> directories = new TreeMap<String, Long>();
    private final Map<String, FileEntry> files = new TreeMap<String, FileEntry>();
    private final Map<Integer, Handle> handles = new HashMap<Integer, Handle>();

    private long rootLastModified;
    private long usedBytes;
    private int nextHandleId = 1;

    public OpticalDiscArchive(ItemStack stack, Runnable onDirty) {
        this.stack = stack;
        this.onDirty = onDirty;
        this.mediaType = ItemOpticalDisc.getMediaType(stack);
        this.capacity = ItemOpticalDisc.getCapacity(stack);
        this.rootLastModified = System.currentTimeMillis();
        loadFromStack();
    }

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
        return this.directories.containsKey(norm);
    }

    @Override
    public synchronized long size(String path) {
        String norm = normalizePath(path);
        if (norm == null || norm.isEmpty()) {
            return 0L;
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

    @Override
    public synchronized boolean setLastModified(String path, long time) {
        if (isReadOnly() || time < 0L) {
            return false;
        }
        String norm = normalizePath(path);
        if (norm == null) {
            return false;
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
        // The disc ItemStack NBT is the canonical portable backing store; only fall back to component NBT
        // if the archive is empty and the supplied compound carries an archive payload.
        if (!this.files.isEmpty() || !this.directories.isEmpty() || nbt == null) {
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

    /**
     * Burns a file at {@code path}, automatically creating any missing parent directories, enforcing read-only state
     * and media capacity, and flushing the compressed archive to the disc {@link ItemStack} NBT.
     */
    public synchronized boolean burnFile(String path, byte[] data) {
        if (isReadOnly()) {
            return false;
        }
        String norm = normalizePath(path);
        if (norm == null || norm.isEmpty()) {
            return false;
        }
        if (this.directories.containsKey(norm)) {
            return false;
        }

        byte[] payload = data != null ? Arrays.copyOf(data, data.length) : new byte[0];
        FileEntry existing = this.files.get(norm);
        long oldLength = existing != null ? existing.data.length : 0L;
        long projectedUsed = this.usedBytes - oldLength + payload.length;
        if (projectedUsed > this.capacity) {
            return false;
        }

        // Verify no ancestor component is an existing file before creating missing parent directories.
        String[] parts = norm.split("/");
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

        this.files.put(norm, new FileEntry(payload, now));
        this.usedBytes = projectedUsed;
        touchDirectory(parentPath(norm), now);
        flushToStack();
        return true;
    }

    /**
     * Wipes all files and directories on an erasable disc ({@link DiscMediaType#CDRW}), closing all open handles and
     * persisting the cleared archive to the disc {@link ItemStack} NBT.
     */
    public synchronized boolean erase() {
        if (this.mediaType == null || !this.mediaType.isErasable() || isReadOnly()) {
            return false;
        }
        List<Handle> openHandles = new ArrayList<Handle>(this.handles.values());
        this.handles.clear();
        for (Handle handle : openHandles) {
            if (handle instanceof WriteHandle) {
                ((WriteHandle) handle).discardAndClose();
            } else {
                handle.close();
            }
        }
        this.files.clear();
        this.directories.clear();
        this.usedBytes = 0L;
        this.rootLastModified = System.currentTimeMillis();
        flushToStack();
        return true;
    }

    /**
     * Finalizes a writable {@link DiscMediaType#CDR} disc so it becomes permanently read-only.
     */
    public synchronized boolean finalizeDisc() {
        if (this.mediaType == null || !this.mediaType.isFinalizable() || ItemOpticalDisc.isFinalized(this.stack)) {
            return false;
        }
        close();
        ItemOpticalDisc.setFinalized(this.stack, true);
        flushToStack();
        return true;
    }

    /**
     * Serializes and zlib-compresses the in-memory filesystem into the disc {@link ItemStack}'s NBT
     * ({@value ItemOpticalDisc#TAG_ARCHIVE}), updates {@value ItemOpticalDisc#TAG_USED} for fast tooltip rendering, and
     * notifies {@code onDirty}.
     */
    public synchronized void flushToStack() {
        if (this.stack == null) {
            return;
        }
        byte[] compressed = encodeToBytes();
        NBTTagCompound tag = ItemOpticalDisc.getOrCreateTag(this.stack);
        tag.setByteArray(ItemOpticalDisc.TAG_ARCHIVE, compressed);
        tag.setInteger(ItemOpticalDisc.TAG_USED, (int) Math.min(Integer.MAX_VALUE, this.usedBytes));
        if (this.onDirty != null) {
            this.onDirty.run();
        }
    }

    private void loadFromStack() {
        if (this.stack == null || !this.stack.hasTagCompound()) {
            return;
        }
        NBTTagCompound tag = this.stack.getTagCompound();
        if (tag.hasKey(ItemOpticalDisc.TAG_ARCHIVE)) {
            loadFromBytes(tag.getByteArray(ItemOpticalDisc.TAG_ARCHIVE));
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
        return norm.isEmpty() || this.directories.containsKey(norm) || this.files.containsKey(norm);
    }

    private boolean isDirectoryInternal(String norm) {
        return norm.isEmpty() || this.directories.containsKey(norm);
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
                if (projectedUsed > OpticalDiscArchive.this.capacity) {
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
}
