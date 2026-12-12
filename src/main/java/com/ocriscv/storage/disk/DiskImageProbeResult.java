package com.ocriscv.storage.disk;

/**
 * Result of a fast, header-only probe of a virtual hard disk image file.
 */
public final class DiskImageProbeResult {

    public final DiskImageFormat format;
    public final long virtualSizeBytes;
    public final boolean exactSize;
    public final boolean valid;
    public final String errorReason;
    /** Optional sibling extent filename referenced by a {@code monolithicFlat} VMDK descriptor. */
    public final String referencedExtentName;

    public DiskImageProbeResult(DiskImageFormat format, long virtualSizeBytes, boolean exactSize, boolean valid,
        String errorReason) {
        this(format, virtualSizeBytes, exactSize, valid, errorReason, null);
    }

    public DiskImageProbeResult(DiskImageFormat format, long virtualSizeBytes, boolean exactSize, boolean valid,
        String errorReason, String referencedExtentName) {
        this.format = format != null ? format : DiskImageFormat.UNKNOWN;
        this.virtualSizeBytes = Math.max(0L, virtualSizeBytes);
        this.exactSize = exactSize;
        this.valid = valid;
        this.errorReason = errorReason != null ? errorReason : "";
        this.referencedExtentName = referencedExtentName;
    }

    public static DiskImageProbeResult ok(DiskImageFormat format, long virtualSizeBytes, boolean exactSize) {
        return new DiskImageProbeResult(format, virtualSizeBytes, exactSize, true, "", null);
    }

    public static DiskImageProbeResult okFlatVmdk(long virtualSizeBytes, String extentName) {
        return new DiskImageProbeResult(DiskImageFormat.VMDK, virtualSizeBytes, true, true, "", extentName);
    }

    public static DiskImageProbeResult invalid(DiskImageFormat format, String errorReason) {
        return new DiskImageProbeResult(
            format,
            0L,
            false,
            false,
            errorReason != null && !errorReason.isEmpty() ? errorReason : "Invalid disk image",
            null);
    }

    @Override
    public String toString() {
        return "DiskImageProbeResult{format=" + format
            + ", virtualSizeBytes="
            + virtualSizeBytes
            + ", exactSize="
            + exactSize
            + ", valid="
            + valid
            + ", errorReason='"
            + errorReason
            + "'}";
    }
}
