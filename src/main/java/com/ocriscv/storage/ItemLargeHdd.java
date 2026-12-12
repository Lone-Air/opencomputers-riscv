package com.ocriscv.storage;

import java.util.List;
import java.util.Locale;

import net.minecraft.client.renderer.texture.IIconRegister;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IIcon;

import com.ocriscv.optical.OcRiscVCreativeTab;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Multi-tier high-capacity OpenComputers hard disk drive item (128 MB, 256 MB, 512 MB, 1 GB, 4 GB,
 * 8 GB, 16 GB, 32 GB, and 64 GB).
 *
 * <p>
 * Plugs into standard OpenComputers {@code Slot.HDD} bays in Computer Cases, Servers, Robots, Tablets, and RAIDs.
 */
public class ItemLargeHdd extends Item {

    @SideOnly(Side.CLIENT)
    private IIcon[] icons;

    public ItemLargeHdd() {
        setHasSubtypes(true);
        setMaxDamage(0);
        setMaxStackSize(1);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setUnlocalizedName("ocriscv.hdd");
    }

    @Override
    public String getUnlocalizedName(ItemStack stack) {
        HddTier tier = getTier(stack);
        return "item.ocriscv.hdd." + tier.getId();
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerIcons(IIconRegister register) {
        HddTier[] tiers = HddTier.values();
        this.icons = new IIcon[tiers.length];
        for (HddTier tier : tiers) {
            this.icons[tier.getMeta()] = register.registerIcon(tier.getTextureName());
        }
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIconFromDamage(int meta) {
        if (this.icons == null || this.icons.length == 0) {
            return null;
        }
        return this.icons[HddTier.fromMeta(meta)
            .getMeta()];
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void getSubItems(Item item, CreativeTabs tab, List<ItemStack> list) {
        for (HddTier tier : HddTier.values()) {
            list.add(new ItemStack(item, 1, tier.getMeta()));
        }
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void addInformation(ItemStack stack, EntityPlayer player, List<String> tooltip, boolean advanced) {
        HddTier tier = getTier(stack);

        String label = DriverLargeHdd.getLabel(stack);
        if (label != null && !label.isEmpty()) {
            tooltip.add(EnumChatFormatting.YELLOW + "Label: " + EnumChatFormatting.WHITE + label);
        }

        String imageName = DriverLargeHdd.getImageName(stack);
        if (imageName != null && !imageName.isEmpty()) {
            tooltip.add(EnumChatFormatting.AQUA + "Image: " + EnumChatFormatting.WHITE + imageName);
        }

        tooltip.add(EnumChatFormatting.GRAY + "Capacity: " + EnumChatFormatting.WHITE + tier.getDisplayCapacity());
        tooltip.add(
            EnumChatFormatting.GRAY + "Slot: " + EnumChatFormatting.AQUA + "HDD (Tier " + tier.getDisplayTier() + ")");

        long usedBytes = DriverLargeHdd.getUsedBytes(stack);
        if (usedBytes >= 0L) {
            tooltip.add(
                EnumChatFormatting.GRAY + "Used: "
                    + EnumChatFormatting.WHITE
                    + formatByteSize(usedBytes)
                    + EnumChatFormatting.GRAY
                    + " / "
                    + tier.getDisplayCapacity());
        }

        String address = DriverLargeHdd.getAddress(stack);
        if (address != null && !address.isEmpty()) {
            String shown = advanced || address.length() <= 8 ? address : address.substring(0, 8);
            tooltip.add(EnumChatFormatting.DARK_GRAY + "Address: " + shown);
        }
    }

    public static ItemStack createStack(ItemLargeHdd item, HddTier tier) {
        HddTier resolved = tier != null ? tier : HddTier.MB_128;
        return new ItemStack(item, 1, resolved.getMeta());
    }

    public static HddTier getTier(ItemStack stack) {
        if (stack == null) {
            return HddTier.MB_128;
        }
        return HddTier.fromMeta(stack.getItemDamage());
    }

    public static String formatByteSize(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kib = bytes / 1024.0;
        if (kib < 1024.0) {
            return String.format(Locale.ROOT, "%.1f KB", kib);
        }
        double mib = kib / 1024.0;
        if (mib < 1024.0) {
            return String.format(Locale.ROOT, "%.1f MB", mib);
        }
        double gib = mib / 1024.0;
        return String.format(Locale.ROOT, "%.2f GB", gib);
    }
}
