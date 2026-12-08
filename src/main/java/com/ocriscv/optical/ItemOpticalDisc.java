package com.ocriscv.optical;

import java.util.List;
import java.util.Locale;

import net.minecraft.client.renderer.texture.IIconRegister;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IIcon;
import net.minecraft.util.StatCollector;

import com.ocriscv.OcRiscVMod;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import li.cil.oc.api.fs.FileSystem;

/**
 * Optical disc item supporting blank/user media (CD-ROM, CD-R, CD-RW) and pre-built bootable RISC-V Linux Live CDs
 * (Alpine-RV, TinyCore-RV, Debian-RV).
 */
public class ItemOpticalDisc extends Item {

    public static final int META_CDROM = 0;
    public static final int META_CDR = 1;
    public static final int META_CDRW = 2;
    public static final int META_ALPINE = 3;
    public static final int META_TINYCORE = 4;
    public static final int META_DEBIAN = 5;

    public static final String DISTRO_ALPINE = "alpine_rv";
    public static final String DISTRO_TINYCORE = "tinycore_rv";
    public static final String DISTRO_DEBIAN = "debian_rv";

    public static final String TAG_LABEL = "ocDiscLabel";
    public static final String TAG_FINALIZED = "ocDiscFinalized";
    public static final String TAG_ARCHIVE = "ocDiscArchive";
    public static final String TAG_USED = "ocDiscUsed";
    public static final String TAG_CAPACITY = "ocDiscCapacity";

    private static final int MAX_LABEL_LENGTH = 32;

    private static final String[] SUBTYPE_KEYS = new String[] { "cdrom", "cdr", "cdrw", DISTRO_ALPINE, DISTRO_TINYCORE,
        DISTRO_DEBIAN };

    private static final String[] ICON_NAMES = new String[] { "ocriscv:disc_cdrom", "ocriscv:disc_cdr",
        "ocriscv:disc_cdrw", "ocriscv:disc_alpine", "ocriscv:disc_tinycore", "ocriscv:disc_debian" };

    private static final String[] DEFAULT_LABELS = new String[] { "CD-ROM", "CD-R", "CD-RW", "Alpine-RV 3.20",
        "TinyCore-RV 15", "Debian-RV 12" };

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
        String label = getLabel(stack);
        boolean readOnly = isReadOnly(stack);
        boolean finalized = isFinalized(stack);

        tooltip.add(EnumChatFormatting.GRAY + "Media: " + EnumChatFormatting.WHITE + formatMediaName(mediaType));

        if (label != null && !label.isEmpty()) {
            tooltip.add(EnumChatFormatting.GRAY + "Label: " + EnumChatFormatting.AQUA + label);
        }

        if (distroId != null) {
            tooltip.add(EnumChatFormatting.GOLD + "Read-Only" + EnumChatFormatting.GRAY + " (Live CD)");
            tooltip.add(EnumChatFormatting.GREEN + getDistroDescription(distroId));
        } else {
            String stateText;
            if (finalized) {
                stateText = EnumChatFormatting.GOLD + "Finalized (Read-Only)";
            } else if (readOnly) {
                stateText = EnumChatFormatting.GOLD + "Read-Only";
            } else if (mediaType.isErasable()) {
                stateText = EnumChatFormatting.GREEN + "Writable (Rewritable)";
            } else {
                stateText = EnumChatFormatting.GREEN + "Writable (Recordable)";
            }
            tooltip.add(EnumChatFormatting.GRAY + "State: " + stateText);

            int used = getUsedBytes(stack);
            int cap = getCapacity(stack);
            double usedKib = used / 1024.0;
            double capKib = cap / 1024.0;
            String usage = String.format(Locale.ROOT, "%.1f / %.0f KiB", usedKib, capKib);
            tooltip.add(EnumChatFormatting.GRAY + "Usage: " + EnumChatFormatting.WHITE + usage);
        }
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
        return type.isAlwaysReadOnly() || isFinalized(stack);
    }

    public static int getCapacity(ItemStack stack) {
        if (!isDisc(stack)) {
            return 0;
        }
        if (stack.hasTagCompound() && stack.getTagCompound()
            .hasKey(TAG_CAPACITY)) {
            int custom = stack.getTagCompound()
                .getInteger(TAG_CAPACITY);
            if (custom >= 0) {
                return custom;
            }
        }
        return getMediaType(stack).getDefaultCapacity();
    }

    public static int getUsedBytes(ItemStack stack) {
        if (!isDisc(stack) || !stack.hasTagCompound()) {
            return 0;
        }
        return Math.max(
            0,
            stack.getTagCompound()
                .getInteger(TAG_USED));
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
        return new OpticalDiscArchive(stack, onDirty);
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

    private static int clampMeta(int meta) {
        if (meta < 0 || meta >= SUBTYPE_KEYS.length) {
            return META_CDROM;
        }
        return meta;
    }

    private static String formatMediaName(DiscMediaType type) {
        switch (type) {
            case CDR:
                return "CD-R";
            case CDRW:
                return "CD-RW";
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
