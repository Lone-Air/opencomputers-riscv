package com.ocriscv.optical;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import net.minecraft.client.renderer.texture.IIconRegister;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IIcon;
import net.minecraft.util.StatCollector;
import net.minecraftforge.common.DimensionManager;

import com.ocriscv.OcRiscVMod;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import li.cil.oc.api.fs.FileSystem;

/**
 * Optical disc item supporting blank/user CD (700 MB), DVD (4.7 GB), and EVD (8.5 GB) media in ROM, Recordable (-R),
 * and Rewritable (-RW) variants, as well as pre-built bootable RISC-V Linux Live CDs (Alpine-RV, TinyCore-RV,
 * Debian-RV).
 */
public class ItemOpticalDisc extends Item {

    public static final int META_CDROM = 0;
    public static final int META_CDR = 1;
    public static final int META_CDRW = 2;
    public static final int META_ALPINE = 3;
    public static final int META_TINYCORE = 4;
    public static final int META_DEBIAN = 5;
    public static final int META_DVDROM = 6;
    public static final int META_DVDR = 7;
    public static final int META_DVDRW = 8;
    public static final int META_EVDROM = 9;
    public static final int META_EVDR = 10;
    public static final int META_EVDRW = 11;

    public static final String DISTRO_ALPINE = "alpine_rv";
    public static final String DISTRO_TINYCORE = "tinycore_rv";
    public static final String DISTRO_DEBIAN = "debian_rv";

    public static final String TAG_LABEL = "ocDiscLabel";
    public static final String TAG_FINALIZED = "ocDiscFinalized";
    public static final String TAG_ARCHIVE = "ocDiscArchive";
    public static final String TAG_USED = "ocDiscUsed";
    public static final String TAG_CAPACITY = "ocDiscCapacity";
    public static final String TAG_ISO = "ocDiscIso";
    public static final String TAG_BURNED_ISO = "ocDiscBurnedIso";
    public static final String TAG_UUID = "ocDiscUuid";

    private static final int MAX_LABEL_LENGTH = 32;
    private static final String BURNED_ISO_PARENT_DIR = "ocriscv";
    private static final String BURNED_ISO_DIR_NAME = "burned_isos";
    private static final long ISO9660_PVD_OFFSET = 16L * 2048L;
    private static final int ISO9660_PVD_VOL_ID_OFF = 40;
    private static final int ISO9660_PVD_VOL_ID_LEN = 32;

    private static volatile File storageRootOverride;

    private static final String[] SUBTYPE_KEYS = new String[] { "cdrom", "cdr", "cdrw", DISTRO_ALPINE, DISTRO_TINYCORE,
        DISTRO_DEBIAN, "dvdrom", "dvdr", "dvdrw", "evdrom", "evdr", "evdrw" };

    private static final String[] ICON_NAMES = new String[] { "ocriscv:disc_cdrom", "ocriscv:disc_cdr",
        "ocriscv:disc_cdrw", "ocriscv:disc_alpine", "ocriscv:disc_tinycore", "ocriscv:disc_debian",
        "ocriscv:disc_dvdrom", "ocriscv:disc_dvdr", "ocriscv:disc_dvdrw", "ocriscv:disc_evdrom", "ocriscv:disc_evdr",
        "ocriscv:disc_evdrw" };

    private static final String[] DEFAULT_LABELS = new String[] { "CD-ROM", "CD-R", "CD-RW", "Alpine-RV 3.20",
        "TinyCore-RV 15", "Debian-RV 12", "DVD-ROM", "DVD-R", "DVD-RW", "EVD-ROM", "EVD-R", "EVD-RW" };

    @SideOnly(Side.CLIENT)
    private IIcon[] icons;

    public ItemOpticalDisc() {
        setHasSubtypes(true);
        setMaxStackSize(1);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setUnlocalizedName("ocriscv.disc");
    }

    @Override
    public String getUnlocalizedName(ItemStack stack) {
        int meta = clampMeta(stack != null ? stack.getItemDamage() : META_CDROM);
        return "item.ocriscv.disc." + SUBTYPE_KEYS[meta];
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void getSubItems(Item item, CreativeTabs tab, List<ItemStack> list) {
        for (int meta = 0; meta < SUBTYPE_KEYS.length; meta++) {
            list.add(createDisc(this, meta));
        }
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerIcons(IIconRegister register) {
        this.icons = new IIcon[ICON_NAMES.length];
        for (int i = 0; i < ICON_NAMES.length; i++) {
            this.icons[i] = register.registerIcon(ICON_NAMES[i]);
        }
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIconFromDamage(int meta) {
        if (this.icons == null || this.icons.length == 0) {
            return null;
        }
        return this.icons[clampMeta(meta)];
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void addInformation(ItemStack stack, EntityPlayer player, List<String> tooltip, boolean advanced) {
        if (!isDisc(stack)) {
            return;
        }

        DiscMediaType mediaType = getMediaType(stack);
        String distroId = getDistroId(stack);
        String isoName = getIsoName(stack);
        String label = getLabel(stack);
        boolean readOnly = isReadOnly(stack);
        boolean finalized = isFinalized(stack);

        tooltip.add(
            EnumChatFormatting.GRAY + "Media: "
                + EnumChatFormatting.WHITE
                + formatMediaName(mediaType)
                + EnumChatFormatting.DARK_GRAY
                + " ("
                + mediaType.getDisplayCapacity()
                + ")");

        if (label != null && !label.isEmpty()) {
            tooltip.add(EnumChatFormatting.GRAY + "Label: " + EnumChatFormatting.AQUA + label);
        }

        if (distroId != null) {
            tooltip.add(EnumChatFormatting.GOLD + "Read-Only" + EnumChatFormatting.GRAY + " (Live CD)");
            tooltip.add(EnumChatFormatting.GREEN + getDistroDescription(distroId));
        } else {
            boolean burnedIso = hasBurnedIso(stack);
            if (isoName != null) {
                tooltip.add(EnumChatFormatting.GRAY + "ISO: " + EnumChatFormatting.YELLOW + isoName);
            } else if (burnedIso) {
                String burnedTagKey = "tooltip.ocriscv.disc.burned_iso_badge";
                String burnedBadge = StatCollector.canTranslate(burnedTagKey)
                    ? StatCollector.translateToLocal(burnedTagKey)
                    : "Linux SCSI Burned ISO";
                tooltip.add(EnumChatFormatting.GRAY + "Image: " + EnumChatFormatting.YELLOW + burnedBadge);
            }

            String stateText;
            if (finalized) {
                if (burnedIso) {
                    String finKey = "tooltip.ocriscv.disc.burned_iso_final";
                    String finLabel = StatCollector.canTranslate(finKey) ? StatCollector.translateToLocal(finKey)
                        : "Finalized Burned ISO (Read-Only)";
                    stateText = EnumChatFormatting.GOLD + finLabel;
                } else {
                    stateText = EnumChatFormatting.GOLD + "Finalized (Read-Only)";
                }
            } else if (isoName != null) {
                if (mediaType.isAlwaysReadOnly()) {
                    String stampedKey = "tooltip.ocriscv.disc.stamped_rom";
                    String stampedLabel = StatCollector.canTranslate(stampedKey)
                        ? StatCollector.translateToLocal(stampedKey)
                        : "Stamped ROM (Read-Only ISO)";
                    stateText = EnumChatFormatting.GOLD + stampedLabel;
                } else {
                    stateText = mediaType.isErasable() ? EnumChatFormatting.GOLD + "ISO Image (Erasable RW)"
                        : EnumChatFormatting.GOLD + "Read-Only (ISO)";
                }
            } else if (burnedIso) {
                if (mediaType.isErasable()) {
                    String rwKey = "tooltip.ocriscv.disc.burned_iso_rw";
                    String rwLabel = StatCollector.canTranslate(rwKey) ? StatCollector.translateToLocal(rwKey)
                        : "Burned ISO (Erasable RW)";
                    stateText = EnumChatFormatting.GOLD + rwLabel;
                } else {
                    String roKey = "tooltip.ocriscv.disc.burned_iso_ro";
                    String roLabel = StatCollector.canTranslate(roKey) ? StatCollector.translateToLocal(roKey)
                        : "Burned ISO (Read-Only)";
                    stateText = EnumChatFormatting.GOLD + roLabel;
                }
            } else if (readOnly) {
                stateText = EnumChatFormatting.GOLD + "Read-Only";
            } else if (mediaType.isErasable()) {
                stateText = EnumChatFormatting.GREEN + "Writable (Rewritable)";
            } else {
                stateText = EnumChatFormatting.GREEN + "Writable (Recordable)";
            }
            tooltip.add(EnumChatFormatting.GRAY + "State: " + stateText);

            long used = getUsedBytes(stack);
            long cap = getCapacity(stack);
            String capStr = cap == mediaType.getDefaultCapacity() ? mediaType.getDisplayCapacity() : formatBytes(cap);
            tooltip.add(
                EnumChatFormatting.GRAY + "Usage: " + EnumChatFormatting.WHITE + formatBytes(used) + " / " + capStr);
        }

        String makerKey = "tooltip.ocriscv.disc.made_in_maker";
        String makerHint = StatCollector.canTranslate(makerKey) ? StatCollector.translateToLocal(makerKey)
            : "Manufactured in: Optical Disc Maker (OC Power)";
        tooltip.add(EnumChatFormatting.DARK_GRAY + makerHint);
    }

    public static boolean isDisc(ItemStack stack) {
        return stack != null && stack.getItem() instanceof ItemOpticalDisc;
    }

    public static DiscMediaType getMediaType(ItemStack stack) {
        if (!isDisc(stack)) {
            return DiscMediaType.CDROM;
        }
        switch (stack.getItemDamage()) {
            case META_CDR:
                return DiscMediaType.CDR;
            case META_CDRW:
                return DiscMediaType.CDRW;
            case META_DVDROM:
                return DiscMediaType.DVDROM;
            case META_DVDR:
                return DiscMediaType.DVDR;
            case META_DVDRW:
                return DiscMediaType.DVDRW;
            case META_EVDROM:
                return DiscMediaType.EVDROM;
            case META_EVDR:
                return DiscMediaType.EVDR;
            case META_EVDRW:
                return DiscMediaType.EVDRW;
            default:
                return DiscMediaType.CDROM;
        }
    }

    public static String getDistroId(ItemStack stack) {
        if (!isDisc(stack)) {
            return null;
        }
        switch (stack.getItemDamage()) {
            case META_ALPINE:
                return DISTRO_ALPINE;
            case META_TINYCORE:
                return DISTRO_TINYCORE;
            case META_DEBIAN:
                return DISTRO_DEBIAN;
            default:
                return null;
        }
    }

    public static String getIsoName(ItemStack stack) {
        if (!isDisc(stack) || !stack.hasTagCompound()) {
            return null;
        }
        NBTTagCompound tag = stack.getTagCompound();
        if (!tag.hasKey(TAG_ISO)) {
            return null;
        }
        String iso = tag.getString(TAG_ISO);
        return iso != null && !iso.isEmpty() ? iso : null;
    }

    public static void setIsoName(ItemStack stack, String isoName, long isoSizeBytes) {
        if (!isDisc(stack)) {
            return;
        }
        if (isoName == null || isoName.trim()
            .isEmpty()) {
            clearIsoName(stack);
            return;
        }
        NBTTagCompound tag = getOrCreateTag(stack);
        tag.setString(TAG_ISO, isoName.trim());
        tag.setLong(TAG_USED, Math.max(0L, isoSizeBytes));
        DiscMediaType mediaType = getMediaType(stack);
        if (mediaType != null && mediaType.isFinalizable()) {
            tag.setBoolean(TAG_FINALIZED, true);
        }
    }

    public static void clearIsoName(ItemStack stack) {
        if (!isDisc(stack) || !stack.hasTagCompound()) {
            return;
        }
        stack.getTagCompound()
            .removeTag(TAG_ISO);
    }

    /** Overrides the world save root directory for world-persisted burned ISO storage (unit tests). */
    public static void setStorageRootOverrideForTest(File dir) {
        storageRootOverride = dir;
    }

    /** Returns the active unit-test burned ISO storage root override, or {@code null}. */
    public static File getStorageRootOverrideForTest() {
        return storageRootOverride;
    }

    public static boolean hasBurnedIso(ItemStack stack) {
        if (!isDisc(stack) || !stack.hasTagCompound()) {
            return false;
        }
        return stack.getTagCompound()
            .getBoolean(TAG_BURNED_ISO);
    }

    public static void setBurnedIso(ItemStack stack, boolean burnedIso) {
        if (!isDisc(stack)) {
            return;
        }
        if (!burnedIso) {
            clearBurnedIso(stack);
            return;
        }
        getOrCreateUuid(stack);
        getOrCreateTag(stack).setBoolean(TAG_BURNED_ISO, true);
    }

    public static void clearBurnedIso(ItemStack stack) {
        if (!isDisc(stack) || !stack.hasTagCompound()) {
            return;
        }
        stack.getTagCompound()
            .removeTag(TAG_BURNED_ISO);
    }

    /**
     * Resolves {@code <worldSave>/ocriscv/burned_isos} without creating any directories on disk.
     */
    public static File resolveBurnedIsoDirectory() {
        File saveRoot = resolveBurnedIsoSaveRoot();
        if (saveRoot == null) {
            return null;
        }
        return new File(new File(saveRoot, BURNED_ISO_PARENT_DIR), BURNED_ISO_DIR_NAME);
    }

    /**
     * Resolves {@code <worldSave>/ocriscv/burned_isos/<uuid>.iso} with strict UUID validation and
     * without touching disk (lazy creation occurs only on first actual SCSI write).
     */
    public static File getBurnedIsoFileForUuid(String uuid) {
        if (!isValidUuid(uuid)) {
            return null;
        }
        File dir = resolveBurnedIsoDirectory();
        if (dir == null) {
            return null;
        }
        return new File(dir, uuid + ".iso");
    }

    /**
     * Resolves the backing {@code burned_isos/<uuid>.iso} path for a disc {@link ItemStack} without
     * creating the file on disk. When {@code allocateUuid} is {@code true}, ensures {@link #TAG_UUID}
     * is assigned on the stack first.
     */
    public static File getBurnedIsoFileForStack(ItemStack stack, boolean allocateUuid) {
        if (!isDisc(stack)) {
            return null;
        }
        String uuid = allocateUuid ? getOrCreateUuid(stack) : getUuid(stack);
        return getBurnedIsoFileForUuid(uuid);
    }

    /** Deletes {@code burned_isos/<uuid>.iso} for {@code stack} if present on disk. */
    public static boolean deleteBurnedIsoFile(ItemStack stack) {
        if (!isDisc(stack)) {
            return false;
        }
        return deleteBurnedIsoFileByUuid(getUuid(stack));
    }

    /** Deletes {@code burned_isos/<uuid>.iso} for a validated UUID if present on disk. */
    public static boolean deleteBurnedIsoFileByUuid(String uuid) {
        File file = getBurnedIsoFileForUuid(uuid);
        if (file == null || !file.isFile()) {
            return false;
        }
        return file.delete();
    }

    /**
     * Unified ISO file resolver checking {@link #TAG_ISO} ({@link ServerIsoRegistry}) first and
     * {@link #TAG_BURNED_ISO} ({@code <worldSave>/ocriscv/burned_isos/<uuid>.iso}) second.
     *
     * <p>
     * Returns an existing readable host {@code .iso} file, or {@code null} if blank / unavailable.
     */
    public static File resolveIsoFile(ItemStack stack) {
        if (!isDisc(stack)) {
            return null;
        }
        String isoName = getIsoName(stack);
        if (isoName != null && !isoName.isEmpty()) {
            File serverIso = ServerIsoRegistry.resolveIso(isoName);
            return (serverIso != null && serverIso.isFile()) ? serverIso : null;
        }
        if (hasBurnedIso(stack)) {
            File burnedIso = getBurnedIsoFileForUuid(getUuid(stack));
            return (burnedIso != null && burnedIso.isFile()) ? burnedIso : null;
        }
        return null;
    }

    /**
     * Extracts the ISO 9660 Primary Volume Descriptor Volume Identifier (sector 16, offset
     * {@code 32768 + 40}, 32 bytes trimmed ASCII) when a valid {@code CD001} PVD is present.
     */
    public static String extractIso9660VolumeLabel(File isoFile) {
        if (isoFile == null || !isoFile.isFile()) {
            return null;
        }
        long len = isoFile.length();
        if (len < ISO9660_PVD_OFFSET + ISO9660_PVD_VOL_ID_OFF + ISO9660_PVD_VOL_ID_LEN) {
            return null;
        }
        byte[] header = new byte[ISO9660_PVD_VOL_ID_OFF + ISO9660_PVD_VOL_ID_LEN];
        try {
            RandomAccessFile raf = new RandomAccessFile(isoFile, "r");
            try {
                raf.seek(ISO9660_PVD_OFFSET);
                raf.readFully(header);
            } finally {
                raf.close();
            }
        } catch (IOException ignored) {
            return null;
        }
        if (header[0] != 0x01 || header[1] != 'C'
            || header[2] != 'D'
            || header[3] != '0'
            || header[4] != '0'
            || header[5] != '1') {
            return null;
        }
        String raw = new String(header, ISO9660_PVD_VOL_ID_OFF, ISO9660_PVD_VOL_ID_LEN, StandardCharsets.US_ASCII);
        StringBuilder cleaned = new StringBuilder(MAX_LABEL_LENGTH);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c < 0x7F) {
                cleaned.append(c);
            }
        }
        String trimmed = cleaned.toString()
            .trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_LABEL_LENGTH) {
            trimmed = trimmed.substring(0, MAX_LABEL_LENGTH);
        }
        return trimmed;
    }

    private static File resolveBurnedIsoSaveRoot() {
        File override = storageRootOverride;
        if (override != null) {
            return override;
        }
        try {
            File saveRoot = DimensionManager.getCurrentSaveRootDirectory();
            if (saveRoot != null) {
                return saveRoot;
            }
        } catch (Throwable ignored) {}
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && server.worldServers != null
                && server.worldServers.length > 0
                && server.worldServers[0] != null
                && server.worldServers[0].getSaveHandler() != null) {
                return server.worldServers[0].getSaveHandler()
                    .getWorldDirectory();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static String getUuid(ItemStack stack) {
        if (!isDisc(stack) || !stack.hasTagCompound()) {
            return null;
        }
        NBTTagCompound tag = stack.getTagCompound();
        if (!tag.hasKey(TAG_UUID)) {
            return null;
        }
        String uuid = tag.getString(TAG_UUID);
        return isValidUuid(uuid) ? uuid : null;
    }

    public static String getOrCreateUuid(ItemStack stack) {
        if (!isDisc(stack)) {
            return null;
        }
        String existing = getUuid(stack);
        if (existing != null) {
            return existing;
        }
        String created = UUID.randomUUID()
            .toString();
        getOrCreateTag(stack).setString(TAG_UUID, created);
        return created;
    }

    public static String getLabel(ItemStack stack) {
        if (!isDisc(stack)) {
            return "";
        }
        if (stack.hasTagCompound() && stack.getTagCompound()
            .hasKey(TAG_LABEL)) {
            return stack.getTagCompound()
                .getString(TAG_LABEL);
        }
        return DEFAULT_LABELS[clampMeta(stack.getItemDamage())];
    }

    public static void setLabel(ItemStack stack, String label) {
        if (!isDisc(stack)) {
            return;
        }
        NBTTagCompound tag = getOrCreateTag(stack);
        if (label == null) {
            tag.removeTag(TAG_LABEL);
            return;
        }
        String sanitized = label.trim();
        if (sanitized.length() > MAX_LABEL_LENGTH) {
            sanitized = sanitized.substring(0, MAX_LABEL_LENGTH);
        }
        tag.setString(TAG_LABEL, sanitized);
    }

    public static boolean isFinalized(ItemStack stack) {
        if (!isDisc(stack) || !stack.hasTagCompound()) {
            return false;
        }
        return stack.getTagCompound()
            .getBoolean(TAG_FINALIZED);
    }

    public static void setFinalized(ItemStack stack, boolean finalized) {
        if (!isDisc(stack)) {
            return;
        }
        getOrCreateTag(stack).setBoolean(TAG_FINALIZED, finalized);
    }

    public static boolean isReadOnly(ItemStack stack) {
        if (!isDisc(stack)) {
            return true;
        }
        DiscMediaType type = getMediaType(stack);
        return type.isAlwaysReadOnly() || getDistroId(stack) != null
            || getIsoName(stack) != null
            || hasBurnedIso(stack)
            || isFinalized(stack);
    }

    public static long getCapacity(ItemStack stack) {
        if (!isDisc(stack)) {
            return 0L;
        }
        if (stack.hasTagCompound() && stack.getTagCompound()
            .hasKey(TAG_CAPACITY)) {
            long custom = stack.getTagCompound()
                .getLong(TAG_CAPACITY);
            if (custom >= 0L) {
                return custom;
            }
        }
        return getMediaType(stack).getDefaultCapacity();
    }

    public static long getUsedBytes(ItemStack stack) {
        if (!isDisc(stack) || !stack.hasTagCompound()) {
            return 0L;
        }
        return Math.max(
            0L,
            stack.getTagCompound()
                .getLong(TAG_USED));
    }

    public static void setUsedBytes(ItemStack stack, long usedBytes) {
        if (!isDisc(stack)) {
            return;
        }
        getOrCreateTag(stack).setLong(TAG_USED, Math.max(0L, usedBytes));
    }

    public static String formatBytes(long bytes) {
        if (bytes <= 0L) {
            return "0 B";
        }
        if (bytes < 1024L) {
            return bytes + " B";
        }
        if (bytes < 1024L * 1024L) {
            if (bytes % 1024L == 0L) {
                return (bytes / 1024L) + " KiB";
            }
            return String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0);
        }
        if (bytes < 1000L * 1000L * 1000L) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        return String.format(Locale.ROOT, "%.2f GB", bytes / 1000000000.0);
    }

    public static ItemStack createDisc(ItemOpticalDisc item, int meta) {
        int safeMeta = clampMeta(meta);
        ItemStack stack = new ItemStack(item, 1, safeMeta);
        setLabel(stack, DEFAULT_LABELS[safeMeta]);
        return stack;
    }

    public static FileSystem createFileSystem(ItemStack stack, Runnable onDirty) {
        if (!isDisc(stack)) {
            return null;
        }
        String distroId = getDistroId(stack);
        if (distroId != null) {
            return li.cil.oc.api.FileSystem.fromClass(OcRiscVMod.class, OcRiscVMod.MODID, "discs/" + distroId);
        }
        String isoName = getIsoName(stack);
        if (isoName != null) {
            File isoFile = ServerIsoRegistry.resolveIso(isoName);
            if (isoFile != null && isoFile.isFile()) {
                return new Iso9660FileSystem(isoFile);
            }
            return null;
        }
        if (hasBurnedIso(stack)) {
            File burnedIso = resolveIsoFile(stack);
            if (burnedIso != null && burnedIso.isFile()) {
                return new Iso9660FileSystem(burnedIso);
            }
            return null;
        }
        return new OpticalDiscArchive(stack, onDirty);
    }

    public static FileSystem createReadOnlyFileSystem(ItemStack stack, Runnable onDirty) {
        FileSystem fs = createFileSystem(stack, onDirty);
        if (fs == null) {
            return null;
        }
        if (fs instanceof ReadOnlyFileSystem) {
            return fs;
        }
        return new ReadOnlyFileSystem(fs);
    }

    public static OpticalDiscArchive openArchive(ItemStack stack, Runnable onDirty) {
        if (!isDisc(stack) || getDistroId(stack) != null) {
            return null;
        }
        return new OpticalDiscArchive(stack, onDirty);
    }

    static NBTTagCompound getOrCreateTag(ItemStack stack) {
        NBTTagCompound tag = stack.getTagCompound();
        if (tag == null) {
            tag = new NBTTagCompound();
            stack.setTagCompound(tag);
        }
        return tag;
    }

    private static boolean isValidUuid(String candidate) {
        if (candidate == null || candidate.length() != 36) {
            return false;
        }
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (i == 8 || i == 13 || i == 18 || i == 23) {
                if (c != '-') {
                    return false;
                }
            } else if (!hex) {
                return false;
            }
        }
        try {
            UUID.fromString(candidate);
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static int clampMeta(int meta) {
        if (meta < 0 || meta >= SUBTYPE_KEYS.length) {
            return META_CDROM;
        }
        return meta;
    }

    private static String formatMediaName(DiscMediaType type) {
        if (type == null) {
            return "CD-ROM";
        }
        switch (type) {
            case CDR:
                return "CD-R";
            case CDRW:
                return "CD-RW";
            case DVDROM:
                return "DVD-ROM";
            case DVDR:
                return "DVD-R";
            case DVDRW:
                return "DVD-RW";
            case EVDROM:
                return "EVD-ROM";
            case EVDR:
                return "EVD-R";
            case EVDRW:
                return "EVD-RW";
            default:
                return "CD-ROM";
        }
    }

    private static String getDistroDescription(String distroId) {
        String key = "tooltip.ocriscv.disc." + distroId;
        if (StatCollector.canTranslate(key)) {
            return StatCollector.translateToLocal(key);
        }
        if (DISTRO_ALPINE.equals(distroId)) {
            return "Bootable Alpine-RV 3.20 RISC-V Live CD";
        }
        if (DISTRO_TINYCORE.equals(distroId)) {
            return "Bootable TinyCore-RV 15 Rescue Live CD";
        }
        if (DISTRO_DEBIAN.equals(distroId)) {
            return "Bootable Debian-RV 12 Minimal Live CD";
        }
        return "Bootable RISC-V Live CD";
    }
}
