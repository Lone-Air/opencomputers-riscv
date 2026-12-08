package com.ocriscv.storage;

/**
 * Capacity tiers for high-capacity OpenComputers memory sticks (16 MB through 512 MB).
 *
 * <p>
 * OpenComputers memory drivers report capacity in KiB via
 * {@code li.cil.oc.api.driver.item.Memory#amount(net.minecraft.item.ItemStack)}
 * (where {@code amount * 1024} equals bytes), and use 0-based tier indices
 * ({@code 0} = Tier 1, {@code 1} = Tier 2, {@code 2} = Tier 3).
 */
public enum RamTier {

    MB_16(0, "16m", "16 MB", 16 * 1024, 0),
    MB_32(1, "32m", "32 MB", 32 * 1024, 0),
    MB_64(2, "64m", "64 MB", 64 * 1024, 1),
    MB_128(3, "128m", "128 MB", 128 * 1024, 1),
    MB_256(4, "256m", "256 MB", 256 * 1024, 2),
    MB_512(5, "512m", "512 MB", 512 * 1024, 2);

    private static final RamTier[] BY_META = values();

    private final int meta;
    private final String id;
    private final String displaySize;
    private final int kib;
    private final int ocTier;

    RamTier(int meta, String id, String displaySize, int kib, int ocTier) {
        this.meta = meta;
        this.id = id;
        this.displaySize = displaySize;
        this.kib = kib;
        this.ocTier = ocTier;
    }

    public int getMeta() {
        return this.meta;
    }

    public String getId() {
        return this.id;
    }

    public String getDisplaySize() {
        return this.displaySize;
    }

    public int getKiB() {
        return this.kib;
    }

    public int getBytes() {
        return this.kib * 1024;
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

    public String getTextureName() {
        return "ocriscv:ram_" + this.id;
    }

    public static RamTier fromMeta(int meta) {
        if (meta >= 0 && meta < BY_META.length) {
            return BY_META[meta];
        }
        return MB_16;
    }
}
