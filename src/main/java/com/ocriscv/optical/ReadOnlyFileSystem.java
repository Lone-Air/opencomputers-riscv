package com.ocriscv.optical;

import java.io.FileNotFoundException;
import java.io.IOException;

import net.minecraft.nbt.NBTTagCompound;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;

/**
 * Strictly read-only decorator around any OpenComputers {@link FileSystem}.
 *
 * <p>
 * Used by {@code TileEntityOpticalDrive} and the mounted filesystem view of {@code TileEntityOpticalBurner} so
 * computers can read and boot discs freely while all mutations must go through powered, architecture-gated burner
 * callbacks.
 */
public class ReadOnlyFileSystem implements FileSystem {

    private final FileSystem delegate;

    public ReadOnlyFileSystem(FileSystem delegate) {
        if (delegate == null) {
            throw new IllegalArgumentException("delegate must not be null");
        }
        this.delegate = delegate;
    }

    public FileSystem getDelegate() {
        return this.delegate;
    }

    @Override
    public boolean isReadOnly() {
        return true;
    }

    @Override
    public long spaceTotal() {
        return this.delegate.spaceTotal();
    }

    @Override
    public long spaceUsed() {
        return this.delegate.spaceUsed();
    }

    @Override
    public boolean exists(String path) {
        return this.delegate.exists(path);
    }

    @Override
    public long size(String path) {
        return this.delegate.size(path);
    }

    @Override
    public boolean isDirectory(String path) {
        return this.delegate.isDirectory(path);
    }

    @Override
    public long lastModified(String path) {
        return this.delegate.lastModified(path);
    }

    @Override
    public String[] list(String path) {
        return this.delegate.list(path);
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
    public int open(String path, Mode mode) throws FileNotFoundException {
        if (mode != Mode.Read) {
            throw new FileNotFoundException("read-only filesystem");
        }
        return this.delegate.open(path, Mode.Read);
    }

    @Override
    public Handle getHandle(int id) {
        Handle inner = this.delegate.getHandle(id);
        return inner != null ? new ReadOnlyHandle(inner) : null;
    }

    @Override
    public void close() {
        this.delegate.close();
    }

    @Override
    public void load(NBTTagCompound nbt) {
        this.delegate.load(nbt);
    }

    @Override
    public void save(NBTTagCompound nbt) {
        this.delegate.save(nbt);
    }

    private static final class ReadOnlyHandle implements Handle {

        private final Handle delegate;

        ReadOnlyHandle(Handle delegate) {
            this.delegate = delegate;
        }

        @Override
        public long position() {
            return this.delegate.position();
        }

        @Override
        public long length() {
            return this.delegate.length();
        }

        @Override
        public void close() {
            this.delegate.close();
        }

        @Override
        public int read(byte[] into) throws IOException {
            return this.delegate.read(into);
        }

        @Override
        public long seek(long to) throws IOException {
            return this.delegate.seek(to);
        }

        @Override
        public void write(byte[] value) throws IOException {
            throw new IOException("read-only filesystem");
        }
    }
}
