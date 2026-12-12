package com.ocriscv.storage.disk;

/**
 * Supported virtual hard disk image formats for the OpenComputers RISC-V Data Downloader.
 */
public enum DiskImageFormat {

    SVHD("SVHD", "OC Sparse VHD"),
    RAW("RAW", "Raw Disk Image"),
    GZIP("GZ", "Gzipped Raw Image"),
    QCOW2("QCOW2", "QEMU QCOW2"),
    VHD("VHD", "Microsoft VHD"),
    VHDX("VHDX", "Microsoft VHDX"),
    VMDK("VMDK", "VMware VMDK"),
    VDI("VDI", "VirtualBox VDI"),
    UNKNOWN("???", "Unknown");

    private final String badge;
    private final String displayName;

    DiskImageFormat(String badge, String displayName) {
        this.badge = badge;
        this.displayName = displayName;
    }

    public String getBadge() {
        return badge;
    }

    public String getDisplayName() {
        return displayName;
    }

    public static DiskImageFormat fromBadge(String badge) {
        if (badge != null) {
            for (DiskImageFormat f : values()) {
                if (f.badge.equalsIgnoreCase(badge) || f.name()
                    .equalsIgnoreCase(badge)) {
                    return f;
                }
            }
        }
        return UNKNOWN;
    }
}
