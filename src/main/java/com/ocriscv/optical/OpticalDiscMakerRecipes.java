package com.ocriscv.optical;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import net.minecraft.block.Block;
import net.minecraft.init.Blocks;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraftforge.oredict.OreDictionary;

/**
 * Recipe registry, format/mode definitions, built-in Live CD ROM presets, and OreDictionary-safe
 * material matching for the powered Optical Disc Maker ({@code ocriscv:disc_maker}).
 *
 * <p>
 * All 9 disc fabrication recipes ({@code CD/DVD/EVD} x {@code ROM/-R/-RW}) use 3 dedicated,
 * non-overlapping input slots (Slot 0: Substrate, Slot 1: Recording/Reflective Layer, Slot 2:
 * Optical Coating) so Shift-click and hopper/pipe automation route every ingredient deterministically.
 */
public final class OpticalDiscMakerRecipes {

    public static final String BUILTIN_PREFIX = "builtin:";
    public static final String BUILTIN_ALPINE_ID = BUILTIN_PREFIX + ItemOpticalDisc.DISTRO_ALPINE;
    public static final String BUILTIN_TINYCORE_ID = BUILTIN_PREFIX + ItemOpticalDisc.DISTRO_TINYCORE;
    public static final String BUILTIN_DEBIAN_ID = BUILTIN_PREFIX + ItemOpticalDisc.DISTRO_DEBIAN;

    /**
     * Physical optical media formats manufactured by the Optical Disc Maker. Capacities match
     * {@link DiscMediaType} exactly ({@code CD = 700 MiB}, {@code DVD = 4.7 GB}, {@code EVD = 8.5 GB}).
     */
    public enum Format {

        CD(0, "cd", "CD", DiscMediaType.CDROM.getDefaultCapacity(), DiscMediaType.CDROM.getDisplayCapacity(),
            ItemOpticalDisc.META_CDROM, ItemOpticalDisc.META_CDR, ItemOpticalDisc.META_CDRW),
        DVD(1, "dvd", "DVD", DiscMediaType.DVDROM.getDefaultCapacity(), DiscMediaType.DVDROM.getDisplayCapacity(),
            ItemOpticalDisc.META_DVDROM, ItemOpticalDisc.META_DVDR, ItemOpticalDisc.META_DVDRW),
        EVD(2, "evd", "EVD", DiscMediaType.EVDROM.getDefaultCapacity(), DiscMediaType.EVDROM.getDisplayCapacity(),
            ItemOpticalDisc.META_EVDROM, ItemOpticalDisc.META_EVDR, ItemOpticalDisc.META_EVDRW);

        private final int id;
        private final String key;
        private final String displayName;
        private final long capacityBytes;
        private final String displayCapacity;
        private final int metaRom;
        private final int metaR;
        private final int metaRw;

        Format(int id, String key, String displayName, long capacityBytes, String displayCapacity, int metaRom,
            int metaR, int metaRw) {
            this.id = id;
            this.key = key;
            this.displayName = displayName;
            this.capacityBytes = capacityBytes;
            this.displayCapacity = displayCapacity;
            this.metaRom = metaRom;
            this.metaR = metaR;
            this.metaRw = metaRw;
        }

        public int getId() {
            return id;
        }

        public String getKey() {
            return key;
        }

        public String getDisplayName() {
            return displayName;
        }

        public long getCapacityBytes() {
            return capacityBytes;
        }

        public String getDisplayCapacity() {
            return displayCapacity;
        }

        public int getOutputMeta(Mode mode) {
            if (mode == Mode.R) {
                return metaR;
            }
            if (mode == Mode.RW) {
                return metaRw;
            }
            return metaRom;
        }

        public static Format fromId(int id) {
            for (Format f : values()) {
                if (f.id == id) {
                    return f;
                }
            }
            return CD;
        }

        public static Format fromName(String name) {
            if (name == null) {
                return null;
            }
            String trimmed = name.trim()
                .toLowerCase(Locale.ROOT);
            for (Format f : values()) {
                if (f.key.equals(trimmed)) {
                    return f;
                }
            }
            return null;
        }
    }

    /**
     * Fabrication modes supported by the Optical Disc Maker.
     *
     * <ul>
     * <li>{@link #ROM} ({@code 0}): Stamps a selected built-in Live CD or server {@code .iso} directly
     * into a permanently read-only ROM disc.</li>
     * <li>{@link #R} ({@code 1}): Manufactures a strictly blank write-once {@code -R} disc (ignoring
     * any image selection).</li>
     * <li>{@link #RW} ({@code 2}): Manufactures a strictly blank rewritable {@code -RW} disc (ignoring
     * any image selection).</li>
     * </ul>
     */
    public enum Mode {

        ROM(0, "rom", "ROM"),
        R(1, "r", "-R"),
        RW(2, "rw", "-RW");

        private final int id;
        private final String key;
        private final String displayName;

        Mode(int id, String key, String displayName) {
            this.id = id;
            this.key = key;
            this.displayName = displayName;
        }

        public int getId() {
            return id;
        }

        public String getKey() {
            return key;
        }

        public String getDisplayName() {
            return displayName;
        }

        public static Mode fromId(int id) {
            for (Mode m : values()) {
                if (m.id == id) {
                    return m;
                }
            }
            return ROM;
        }

        public static Mode fromName(String name) {
            if (name == null) {
                return null;
            }
            String trimmed = name.trim()
                .toLowerCase(Locale.ROOT);
            if ("rom".equals(trimmed) || "-rom".equals(trimmed)) {
                return ROM;
            }
            if ("r".equals(trimmed) || "-r".equals(trimmed)) {
                return R;
            }
            if ("rw".equals(trimmed) || "-rw".equals(trimmed)) {
                return RW;
            }
            return null;
        }
    }

    /**
     * Descriptor for one of the 3 built-in bootable RISC-V Linux Live CD ROM presets.
     */
    public static final class BuiltinPreset {

        public final String id;
        public final String distroId;
        public final String displayName;
        public final int discMeta;

        BuiltinPreset(String id, String distroId, String displayName, int discMeta) {
            this.id = id;
            this.distroId = distroId;
            this.displayName = displayName;
            this.discMeta = discMeta;
        }
    }

    /**
     * Distinct material types used across the 3 non-overlapping input slots.
     */
    public enum IngredientKind {

        GLASS_PANE(0, "paneGlass", "Glass Pane", -1),
        IRON_INGOT(1, "ingotIron", "Iron Ingot", -1),
        GOLD_INGOT(1, "ingotGold", "Gold Ingot", -1),
        DIAMOND(1, "gemDiamond", "Diamond", -1),
        REDSTONE(2, "dustRedstone", "Redstone", -1),
        LAPIS(2, "gemLapis", "Lapis Lazuli", 4),
        BLAZE_POWDER(2, null, "Blaze Powder", -1),
        EMERALD(2, "gemEmerald", "Emerald", -1);

        private final int slotIndex;
        private final String oreName;
        private final String displayName;
        private final int requiredMeta;

        IngredientKind(int slotIndex, String oreName, String displayName, int requiredMeta) {
            this.slotIndex = slotIndex;
            this.oreName = oreName;
            this.displayName = displayName;
            this.requiredMeta = requiredMeta;
        }

        public int getSlotIndex() {
            return slotIndex;
        }

        public String getOreName() {
            return oreName;
        }

        public String getDisplayName() {
            return displayName;
        }

        public int getRequiredMeta() {
            return requiredMeta;
        }

        /**
         * Resolves the representative vanilla {@link Item} for this ingredient, or a registered unit-test
         * override if running headless without Minecraft bootstrap.
         */
        public Item resolveItem() {
            ItemStack override = TEST_OVERRIDES.get(this);
            if (override != null && override.getItem() != null) {
                return override.getItem();
            }
            try {
                switch (this) {
                    case GLASS_PANE:
                        return blockToItem(Blocks.glass_pane);
                    case IRON_INGOT:
                        return Items.iron_ingot;
                    case GOLD_INGOT:
                        return Items.gold_ingot;
                    case DIAMOND:
                        return Items.diamond;
                    case REDSTONE:
                        return Items.redstone;
                    case LAPIS:
                        return Items.dye;
                    case BLAZE_POWDER:
                        return Items.blaze_powder;
                    case EMERALD:
                        return Items.emerald;
                    default:
                        return null;
                }
            } catch (Throwable ignored) {
                return null;
            }
        }

        /**
         * Creates a display {@link ItemStack} (for GUI ghost previews), or {@code null} if unavailable.
         */
        public ItemStack createDisplayStack(int count) {
            ItemStack override = TEST_OVERRIDES.get(this);
            if (override != null && override.getItem() != null) {
                ItemStack copy = override.copy();
                copy.stackSize = Math.max(1, count);
                return copy;
            }
            Item item = resolveItem();
            if (item == null) {
                return null;
            }
            int meta = requiredMeta >= 0 ? requiredMeta : 0;
            return new ItemStack(item, Math.max(1, count), meta);
        }

        /**
         * Returns {@code true} if {@code stack} satisfies this ingredient via direct vanilla item match
         * or Forge {@link OreDictionary} tag match. Safe to call in headless unit tests.
         */
        public boolean matches(ItemStack stack) {
            if (stack == null || stack.getItem() == null || stack.stackSize <= 0) {
                return false;
            }

            // 1. Standalone test override (when configured).
            ItemStack override = TEST_OVERRIDES.get(this);
            if (override != null && override.getItem() != null) {
                if (stack.getItem() == override.getItem()
                    && (requiredMeta < 0 || stack.getItemDamage() == override.getItemDamage())) {
                    return true;
                }
            }

            // 2. Direct vanilla Item/Block match.
            Item vanilla = resolveVanillaOnly();
            if (vanilla != null && stack.getItem() == vanilla
                && (requiredMeta < 0 || stack.getItemDamage() == requiredMeta)) {
                return true;
            }
            if (this == GLASS_PANE) {
                try {
                    Item stained = blockToItem(Blocks.stained_glass_pane);
                    if (stained != null && stack.getItem() == stained) {
                        return true;
                    }
                } catch (Throwable ignored) {}
            }

            // 3. Forge OreDictionary fallback (guarded for headless tests).
            if (oreName != null) {
                try {
                    if (OreDictionary.doesOreNameExist(oreName)) {
                        int targetId = OreDictionary.getOreID(oreName);
                        int[] stackOreIds = OreDictionary.getOreIDs(stack);
                        if (stackOreIds != null) {
                            for (int i = 0; i < stackOreIds.length; i++) {
                                if (stackOreIds[i] == targetId) {
                                    return true;
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    // OreDictionary unavailable in standalone JUnit tests.
                }
            }

            return false;
        }

        private Item resolveVanillaOnly() {
            try {
                switch (this) {
                    case GLASS_PANE:
                        return blockToItem(Blocks.glass_pane);
                    case IRON_INGOT:
                        return Items.iron_ingot;
                    case GOLD_INGOT:
                        return Items.gold_ingot;
                    case DIAMOND:
                        return Items.diamond;
                    case REDSTONE:
                        return Items.redstone;
                    case LAPIS:
                        return Items.dye;
                    case BLAZE_POWDER:
                        return Items.blaze_powder;
                    case EMERALD:
                        return Items.emerald;
                    default:
                        return null;
                }
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static Item blockToItem(Block block) {
            return block != null ? Item.getItemFromBlock(block) : null;
        }
    }

    /**
     * Required ingredient and stack count for a single input slot.
     */
    public static final class IngredientRequirement {

        public final IngredientKind kind;
        public final int count;

        public IngredientRequirement(IngredientKind kind, int count) {
            this.kind = kind;
            this.count = count;
        }

        public boolean matches(ItemStack stack) {
            return kind.matches(stack);
        }

        public int countAvailable(ItemStack stack) {
            if (stack == null || !kind.matches(stack)) {
                return 0;
            }
            return Math.max(0, stack.stackSize);
        }

        public boolean isSatisfiedBy(ItemStack stack) {
            return countAvailable(stack) >= count;
        }

        public ItemStack createDisplayStack() {
            return kind.createDisplayStack(count);
        }
    }

    /**
     * Full fabrication specification for one {@code (Format, Mode)} pair.
     */
    public static final class RecipeSpec {

        public final Format format;
        public final Mode mode;
        public final IngredientRequirement slot0;
        public final IngredientRequirement slot1;
        public final IngredientRequirement slot2;
        public final double totalEnergy;
        public final int ticks;
        public final double energyPerTick;

        RecipeSpec(Format format, Mode mode, IngredientRequirement slot0, IngredientRequirement slot1,
            IngredientRequirement slot2, double totalEnergy, int ticks) {
            this.format = format;
            this.mode = mode;
            this.slot0 = slot0;
            this.slot1 = slot1;
            this.slot2 = slot2;
            this.totalEnergy = totalEnergy;
            this.ticks = ticks;
            this.energyPerTick = totalEnergy / ticks;
        }

        public IngredientRequirement getRequirement(int slot) {
            if (slot == 0) {
                return slot0;
            }
            if (slot == 1) {
                return slot1;
            }
            if (slot == 2) {
                return slot2;
            }
            return null;
        }

        public int getOutputMeta() {
            return format.getOutputMeta(mode);
        }

        public String getDisplayLabel() {
            return format.getDisplayName() + (mode == Mode.ROM ? "-ROM" : mode.getDisplayName());
        }
    }

    private static final Map<IngredientKind, ItemStack> TEST_OVERRIDES = new EnumMap<IngredientKind, ItemStack>(
        IngredientKind.class);

    private static final List<BuiltinPreset> BUILTIN_PRESETS = Collections.unmodifiableList(
        Arrays.asList(
            new BuiltinPreset(
                BUILTIN_ALPINE_ID,
                ItemOpticalDisc.DISTRO_ALPINE,
                "Alpine-RV 3.20 Live CD",
                ItemOpticalDisc.META_ALPINE),
            new BuiltinPreset(
                BUILTIN_TINYCORE_ID,
                ItemOpticalDisc.DISTRO_TINYCORE,
                "TinyCore-RV 15 Rescue CD",
                ItemOpticalDisc.META_TINYCORE),
            new BuiltinPreset(
                BUILTIN_DEBIAN_ID,
                ItemOpticalDisc.DISTRO_DEBIAN,
                "Debian-RV 12 Minimal Live CD",
                ItemOpticalDisc.META_DEBIAN)));

    private static final RecipeSpec[][] RECIPES = new RecipeSpec[Format.values().length][Mode.values().length];

    static {
        // CD (700 MB)
        register(
            new RecipeSpec(
                Format.CD,
                Mode.ROM,
                req(IngredientKind.GLASS_PANE, 4),
                req(IngredientKind.IRON_INGOT, 1),
                null,
                400.0D,
                20));
        register(
            new RecipeSpec(
                Format.CD,
                Mode.R,
                req(IngredientKind.GLASS_PANE, 3),
                req(IngredientKind.GOLD_INGOT, 1),
                req(IngredientKind.REDSTONE, 1),
                600.0D,
                30));
        register(
            new RecipeSpec(
                Format.CD,
                Mode.RW,
                req(IngredientKind.GLASS_PANE, 3),
                req(IngredientKind.DIAMOND, 1),
                req(IngredientKind.REDSTONE, 1),
                800.0D,
                40));

        // DVD (4.7 GB)
        register(
            new RecipeSpec(
                Format.DVD,
                Mode.ROM,
                req(IngredientKind.GLASS_PANE, 4),
                req(IngredientKind.IRON_INGOT, 2),
                req(IngredientKind.LAPIS, 4),
                1000.0D,
                40));
        register(
            new RecipeSpec(
                Format.DVD,
                Mode.R,
                req(IngredientKind.GLASS_PANE, 4),
                req(IngredientKind.GOLD_INGOT, 2),
                req(IngredientKind.LAPIS, 4),
                1250.0D,
                50));
        register(
            new RecipeSpec(
                Format.DVD,
                Mode.RW,
                req(IngredientKind.GLASS_PANE, 4),
                req(IngredientKind.DIAMOND, 2),
                req(IngredientKind.LAPIS, 4),
                1500.0D,
                60));

        // EVD (8.5 GB)
        register(
            new RecipeSpec(
                Format.EVD,
                Mode.ROM,
                req(IngredientKind.GLASS_PANE, 6),
                req(IngredientKind.IRON_INGOT, 2),
                req(IngredientKind.BLAZE_POWDER, 2),
                1800.0D,
                60));
        register(
            new RecipeSpec(
                Format.EVD,
                Mode.R,
                req(IngredientKind.GLASS_PANE, 6),
                req(IngredientKind.GOLD_INGOT, 2),
                req(IngredientKind.EMERALD, 2),
                2400.0D,
                80));
        register(
            new RecipeSpec(
                Format.EVD,
                Mode.RW,
                req(IngredientKind.GLASS_PANE, 6),
                req(IngredientKind.DIAMOND, 2),
                req(IngredientKind.EMERALD, 2),
                3000.0D,
                100));
    }

    private OpticalDiscMakerRecipes() {}

    private static IngredientRequirement req(IngredientKind kind, int count) {
        return new IngredientRequirement(kind, count);
    }

    private static void register(RecipeSpec spec) {
        RECIPES[spec.format.getId()][spec.mode.getId()] = spec;
    }

    /**
     * Returns the {@link RecipeSpec} for the requested format and mode.
     */
    public static RecipeSpec getRecipe(Format format, Mode mode) {
        if (format == null || mode == null) {
            return null;
        }
        return RECIPES[format.getId()][mode.getId()];
    }

    /**
     * Returns the immutable list of the 3 built-in Live CD ROM presets.
     */
    public static List<BuiltinPreset> getBuiltinPresets() {
        return BUILTIN_PRESETS;
    }

    /**
     * Resolves a built-in Live CD preset by its ID (e.g. {@code "builtin:alpine_rv"}), or returns
     * {@code null} if {@code imageId} is not a built-in preset.
     */
    public static BuiltinPreset findBuiltinPreset(String imageId) {
        if (imageId == null) {
            return null;
        }
        String trimmed = imageId.trim();
        for (int i = 0; i < BUILTIN_PRESETS.size(); i++) {
            BuiltinPreset preset = BUILTIN_PRESETS.get(i);
            if (preset.id.equalsIgnoreCase(trimmed)) {
                return preset;
            }
        }
        return null;
    }

    /**
     * Returns {@code true} if {@code imageId} names one of the 3 built-in Live CD ROM presets.
     */
    public static boolean isBuiltinImage(String imageId) {
        return findBuiltinPreset(imageId) != null;
    }

    /**
     * Returns the smallest optical disc {@link Format} whose capacity can fit {@code sizeBytes}, or
     * {@code null} if {@code sizeBytes < 0} or exceeds EVD capacity ({@code 8.5 GB}).
     */
    public static Format findSmallestFittingFormat(long sizeBytes) {
        if (sizeBytes < 0L) {
            return null;
        }
        if (sizeBytes <= Format.CD.getCapacityBytes()) {
            return Format.CD;
        }
        if (sizeBytes <= Format.DVD.getCapacityBytes()) {
            return Format.DVD;
        }
        if (sizeBytes <= Format.EVD.getCapacityBytes()) {
            return Format.EVD;
        }
        return null;
    }

    /**
     * Returns {@code true} if {@code stack} is a valid material for the given input slot ({@code 0..2}).
     */
    public static boolean isItemValidForInputSlot(int slot, ItemStack stack) {
        if (stack == null || stack.getItem() == null || slot < 0 || slot > 2) {
            return false;
        }
        for (IngredientKind kind : IngredientKind.values()) {
            if (kind.getSlotIndex() == slot && kind.matches(stack)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the unique input slot ({@code 0..2}) that accepts {@code stack}, or {@code -1} if
     * {@code stack} is not a Disc Maker material.
     */
    public static int getPreferredInputSlot(ItemStack stack) {
        if (stack == null || stack.getItem() == null) {
            return -1;
        }
        for (IngredientKind kind : IngredientKind.values()) {
            if (kind.matches(stack)) {
                return kind.getSlotIndex();
            }
        }
        return -1;
    }

    /**
     * Returns {@code true} if the first 3 inventory slots contain all ingredients required by
     * {@code recipe}.
     */
    public static boolean hasRequiredInputs(ItemStack[] slots, RecipeSpec recipe) {
        if (slots == null || slots.length < 3 || recipe == null) {
            return false;
        }
        for (int i = 0; i < 3; i++) {
            IngredientRequirement req = recipe.getRequirement(i);
            if (req != null && !req.isSatisfiedBy(slots[i])) {
                return false;
            }
        }
        return true;
    }

    /**
     * Builds a short human-readable summary of missing ingredients for error status reporting.
     */
    public static String describeMissingInputs(ItemStack[] slots, RecipeSpec recipe) {
        if (recipe == null) {
            return "Invalid recipe";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            IngredientRequirement req = recipe.getRequirement(i);
            if (req == null) {
                continue;
            }
            ItemStack present = (slots != null && i < slots.length) ? slots[i] : null;
            int have = req.countAvailable(present);
            if (have < req.count) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(req.count - have)
                    .append("x ")
                    .append(req.kind.getDisplayName());
            }
        }
        return sb.length() > 0 ? sb.toString() : "materials";
    }

    /**
     * Strips the trailing {@code .iso} extension (case-insensitive) and clamps the label to 32 chars.
     */
    public static String stripIsoExt(String filename) {
        if (filename == null) {
            return "";
        }
        String label = filename.trim();
        if (label.toLowerCase(Locale.ROOT)
            .endsWith(".iso")) {
            label = label.substring(0, label.length() - 4);
        }
        if (label.length() > 32) {
            label = label.substring(0, 32);
        }
        return label;
    }

    /** Package-private test hook for headless JUnit tests without Minecraft Bootstrap. */
    static void setTestItemOverride(IngredientKind kind, ItemStack stack) {
        if (kind == null) {
            return;
        }
        if (stack == null) {
            TEST_OVERRIDES.remove(kind);
        } else {
            TEST_OVERRIDES.put(kind, stack.copy());
        }
    }

    /** Package-private cleanup hook for standalone unit tests. */
    static void clearTestItemOverrides() {
        TEST_OVERRIDES.clear();
    }
}
