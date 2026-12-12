package com.ocriscv.storage.disk;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Locale;

/**
 * Factory detecting, probing (fast header-only), and opening all 8 supported virtual hard disk
 * image formats ({@code .svhd}, {@code .raw}/{@code .img}, {@code .img.gz}/{@code .raw.gz},
 * {@code .qcow2}, {@code .vhd}, {@code .vhdx}, {@code .vmdk}, {@code .vdi}).
 */
public final class VirtualDiskImageFactory {

    private static final int PREFIX_PROBE_BYTES = 128;

    private VirtualDiskImageFactory() {}

    /**
     * Performs a fast, header-only probe of {@code file} without decompressing or reading disk data.
     */
    public static DiskImageProbeResult probe(File file) {
        if (file == null || !file.exists() || !file.isFile()) {
            return DiskImageProbeResult.invalid(DiskImageFormat.UNKNOWN, "File does not exist");
        }
        long fileLen = file.length();
        if (fileLen <= 0L) {
            return DiskImageProbeResult.invalid(detectByExtension(file.getName()), "Empty file");
        }

        DiskImageFormat detected = detectFormat(file, fileLen);
        switch (detected) {
            case SVHD:
                return SvhdDiskImageReader.probe(file);
            case QCOW2:
                return Qcow2DiskImageReader.probe(file);
            case VHDX:
                return VhdxDiskImageReader.probe(file);
            case VMDK:
                return VmdkDiskImageReader.probe(file);
            case VDI:
                return VdiDiskImageReader.probe(file);
            case VHD:
                return VhdDiskImageReader.probe(file);
            case GZIP:
                return GzipDiskImageReader.probe(file);
            case RAW:
                return RawDiskImageReader.probe(file);
            default:
                return DiskImageProbeResult.invalid(DiskImageFormat.UNKNOWN, "Unsupported disk image format");
        }
    }

    /**
     * Opens a streaming {@link VirtualDiskImageReader} for {@code file}, validating format headers
     * and security invariants (no backing/parent files, no traversal, valid geometry).
     */
    public static VirtualDiskImageReader open(File file) throws IOException {
        if (file == null || !file.exists() || !file.isFile()) {
            throw new IOException("Disk image file does not exist: " + file);
        }
        long fileLen = file.length();
        if (fileLen <= 0L) {
            throw new IOException("Disk image file is empty: " + file.getName());
        }
        DiskImageFormat detected = detectFormat(file, fileLen);
        switch (detected) {
            case SVHD:
                return SvhdDiskImageReader.open(file);
            case QCOW2:
                return Qcow2DiskImageReader.open(file);
            case VHDX:
                return VhdxDiskImageReader.open(file);
            case VMDK:
                return VmdkDiskImageReader.open(file);
            case VDI:
                return VdiDiskImageReader.open(file);
            case VHD:
                return VhdDiskImageReader.open(file);
            case GZIP:
                return GzipDiskImageReader.open(file);
            case RAW:
                return RawDiskImageReader.open(file);
            default:
                throw new IOException("Unsupported virtual disk image format: " + file.getName());
        }
    }

    /** Returns {@code true} if {@code filename} has an extension recognized as a virtual disk image. */
    public static boolean hasSupportedExtension(String filename) {
        return detectByExtension(filename) != DiskImageFormat.UNKNOWN;
    }

    private static DiskImageFormat detectFormat(File file, long fileLen) {
        DiskImageFormat extHint = detectByExtension(file.getName());
        byte[] prefix = new byte[(int) Math.min((long) PREFIX_PROBE_BYTES, fileLen)];
        boolean hasVhdFooter = false;
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            if (prefix.length > 0) {
                raf.seek(0L);
                raf.readFully(prefix);
            }
            if (fileLen >= 512L) {
                hasVhdFooter = VhdDiskImageReader.hasFooterCookie(raf, fileLen);
            }
        } catch (IOException e) {
            return extHint;
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }

        // Magic-first detection for container formats
        if (SvhdDiskImageReader.hasMagic(prefix, prefix.length)) {
            return DiskImageFormat.SVHD;
        }
        if (Qcow2DiskImageReader.hasMagic(prefix, prefix.length)) {
            return DiskImageFormat.QCOW2;
        }
        if (VhdxDiskImageReader.hasMagic(prefix, prefix.length)) {
            return DiskImageFormat.VHDX;
        }
        if (VmdkDiskImageReader.hasSparseMagic(prefix, prefix.length)) {
            return DiskImageFormat.VMDK;
        }
        if (VdiDiskImageReader.hasMagic(prefix, prefix.length)) {
            return DiskImageFormat.VDI;
        }
        if (hasVhdFooter) {
            return DiskImageFormat.VHD;
        }
        if (GzipDiskImageReader.hasMagic(prefix, prefix.length)) {
            return DiskImageFormat.GZIP;
        }
        if (VmdkDiskImageReader.looksLikeTextDescriptor(prefix, prefix.length, fileLen)) {
            return DiskImageFormat.VMDK;
        }
        // If filename explicitly claims a container format (e.g. corrupt .qcow2/.vhd/.vhdx/.vmdk/.vdi/.svhd/.gz),
        // route to that format's validator instead of misclassifying as RAW.
        return extHint;
    }

    private static DiskImageFormat detectByExtension(String filename) {
        if (filename == null || filename.isEmpty()) {
            return DiskImageFormat.UNKNOWN;
        }
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".img.gz") || lower.endsWith(".raw.gz")) {
            return DiskImageFormat.GZIP;
        }
        if (lower.endsWith(".svhd")) {
            return DiskImageFormat.SVHD;
        }
        if (lower.endsWith(".qcow2") || lower.endsWith(".qcow")) {
            return DiskImageFormat.QCOW2;
        }
        if (lower.endsWith(".vhdx")) {
            return DiskImageFormat.VHDX;
        }
        if (lower.endsWith(".vhd")) {
            return DiskImageFormat.VHD;
        }
        if (lower.endsWith(".vmdk")) {
            return DiskImageFormat.VMDK;
        }
        if (lower.endsWith(".vdi")) {
            return DiskImageFormat.VDI;
        }
        if (lower.endsWith(".raw") || lower.endsWith(".img")) {
            return DiskImageFormat.RAW;
        }
        return DiskImageFormat.UNKNOWN;
    }
}
