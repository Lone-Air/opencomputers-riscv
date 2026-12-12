package com.ocriscv.storage;

/**
 * Capacity tiers for high-capacity OpenComputers hard disk drives ({@code 128 MB .. 64 GB}).
 *
 * <p>
 * All byte capacities use 64-bit {@code long} arithmetic so capacities such as 4 GiB..64 GiB
 * ({@code 4294967296L .. 68719476736L}) never overflow 32-bit signed integers. OpenComputers tier
 * indices match {@code li.cil.oc.common.Tier}: {@code 0} = Tier 1, {@code 1} = Tier 2, {@code 2} = Tier 3.
 */
public enum HddTier {

    MB_128(0, "128m", "128 MB", 128L << 20, 0, 3),
    MB_256(1, "256m", "256 MB", 256L << 20, 1, 4),
    MB_512(2, "512m", "512 MB", 512L << 20, 1, 5),
    GB_1(3, "1g", "1 GB", 1L << 30, 2, 6),
    GB_4(4, "4g", "4 GB", 4L << 30, 2, 8),
    GB_8(5, "8g", "8 GB", 8L << 30, 2, 8),
    GB_16(6, "16g", "16 GB", 16L << 30, 2, 9),
    GB_32(7, "32g", "32 GB", 32L << 30, 2, 10),
    GB_64(8, "64g", "64 GB", 64L << 30, 2, 12);

    private static final HddTier[] BY_META = values();

    private final int meta;
    private final String id;
    private final String displayCapacity;
    private final long capacityBytes;
    private final int ocTier;
    private final int speed;

    HddTier(int meta, String id, String displayCapacity, long capacityBytes, int ocTier, int speed) {
        this.meta = meta;
        this.id = id;
        this.displayCapacity = displayCapacity;
        this.capacityBytes = capacityBytes;
        this.ocTier = ocTier;
        this.speed = speed;
    }

    public int getMeta() {
        return this.meta;
    }

    public String getId() {
        return this.id;
    }

    public String getDisplayCapacity() {
        return this.displayCapacity;
    }

    public long getCapacityBytes() {
        return this.capacityBytes;
    }

    /**
     * Zero-based OpenComputers tier index ({@code 0} = Tier 1, {@code 1} = Tier 2, {@code 2} = Tier 3).
     */
    public int getOcTier() {
        return this.ocTier;
    }

    /**
     * Human-readable 1-based OpenComputers tier number ({@code 1}, {@code 2}, or {@code 3}).
     */
    public int getDisplayTier() {
        return this.ocTier + 1;
    }

    public int getSpeed() {
        return this.speed;
    }

    public String getTextureName() {
        return "ocriscv:hdd_" + this.id;
    }

    public static HddTier fromMeta(int meta) {
        if (meta >= 0 && meta < BY_META.length) {
            return BY_META[meta];
        }
        return MB_128;
    }

    public static HddTier fromId(String id) {
        if (id != null) {
            for (HddTier tier : BY_META) {
                if (tier.id.equalsIgnoreCase(id)) {
                    return tier;
                }
            }
        }
        return MB_128;
    }
}
