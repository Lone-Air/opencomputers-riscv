package com.ocriscv.optical;

/**
 * Physical optical disc media types supported by the OpenComputers RISC-V optical drive.
 */
public enum DiscMediaType {

    CDROM("cdrom", true, false, false, 0),
    CDR("cdr", false, false, true, 512 * 1024),
    CDRW("cdrw", false, true, false, 512 * 1024);

    private final String id;
    private final boolean alwaysReadOnly;
    private final boolean erasable;
    private final boolean finalizable;
    private final int defaultCapacity;

    DiscMediaType(String id, boolean alwaysReadOnly, boolean erasable, boolean finalizable, int defaultCapacity) {
        this.id = id;
        this.alwaysReadOnly = alwaysReadOnly;
        this.erasable = erasable;
        this.finalizable = finalizable;
        this.defaultCapacity = defaultCapacity;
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

    public int getDefaultCapacity() {
        return this.defaultCapacity;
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
