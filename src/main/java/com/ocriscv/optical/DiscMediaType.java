package com.ocriscv.optical;

/**
 * Physical optical disc media types supported by the OpenComputers RISC-V optical drive and burner.
 */
public enum DiscMediaType {

    CDROM("cdrom", true, false, false, 700L * 1024L * 1024L, "700 MB"),
    CDR("cdr", false, false, true, 700L * 1024L * 1024L, "700 MB"),
    CDRW("cdrw", false, true, false, 700L * 1024L * 1024L, "700 MB"),
    DVDROM("dvdrom", true, false, false, 4700L * 1000L * 1000L, "4.7 GB"),
    DVDR("dvdr", false, false, true, 4700L * 1000L * 1000L, "4.7 GB"),
    DVDRW("dvdrw", false, true, false, 4700L * 1000L * 1000L, "4.7 GB"),
    EVDROM("evdrom", true, false, false, 8500L * 1000L * 1000L, "8.5 GB"),
    EVDR("evdr", false, false, true, 8500L * 1000L * 1000L, "8.5 GB"),
    EVDRW("evdrw", false, true, false, 8500L * 1000L * 1000L, "8.5 GB");

    private final String id;
    private final boolean alwaysReadOnly;
    private final boolean erasable;
    private final boolean finalizable;
    private final long defaultCapacity;
    private final String displayCapacity;

    DiscMediaType(String id, boolean alwaysReadOnly, boolean erasable, boolean finalizable, long defaultCapacity,
        String displayCapacity) {
        this.id = id;
        this.alwaysReadOnly = alwaysReadOnly;
        this.erasable = erasable;
        this.finalizable = finalizable;
        this.defaultCapacity = defaultCapacity;
        this.displayCapacity = displayCapacity;
    }

    public String getId() {
        return this.id;
    }

    public boolean isAlwaysReadOnly() {
        return this.alwaysReadOnly;
    }

    public boolean isErasable() {
        return this.erasable;
    }

    public boolean isFinalizable() {
        return this.finalizable;
    }

    public long getDefaultCapacity() {
        return this.defaultCapacity;
    }

    public String getDisplayCapacity() {
        return this.displayCapacity;
    }

    public static DiscMediaType fromId(String id) {
        if (id == null) {
            return null;
        }
        for (DiscMediaType type : values()) {
            if (type.id.equalsIgnoreCase(id)) {
                return type;
            }
        }
        return null;
    }
}
