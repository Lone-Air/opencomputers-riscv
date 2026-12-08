package com.ocriscv.storage;

import java.util.List;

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
 * Multi-tier high-capacity OpenComputers memory stick item (16 MB, 32 MB, 64 MB, 128 MB, 256 MB, and 512 MB).
 *
 * <p>
 * Plugs into standard OpenComputers {@code Slot.Memory} slots in Computer Cases, Servers, Robots, and Tablets.
 */
public class ItemLargeMemory extends Item {

    @SideOnly(Side.CLIENT)
    private IIcon[] icons;

    public ItemLargeMemory() {
        setHasSubtypes(true);
        setMaxDamage(0);
        setMaxStackSize(1);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setUnlocalizedName("ocriscv.ram");
    }

    @Override
    public String getUnlocalizedName(ItemStack stack) {
        RamTier tier = getTier(stack);
        return "item.ocriscv.ram." + tier.getId();
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerIcons(IIconRegister register) {
        RamTier[] tiers = RamTier.values();
        this.icons = new IIcon[tiers.length];
        for (RamTier tier : tiers) {
            this.icons[tier.getMeta()] = register.registerIcon(tier.getTextureName());
        }
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIconFromDamage(int meta) {
        if (this.icons == null || this.icons.length == 0) {
            return null;
        }
        return this.icons[RamTier.fromMeta(meta)
            .getMeta()];
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void getSubItems(Item item, CreativeTabs tab, List<ItemStack> list) {
        for (RamTier tier : RamTier.values()) {
            list.add(new ItemStack(item, 1, tier.getMeta()));
        }
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void addInformation(ItemStack stack, EntityPlayer player, List<String> tooltip, boolean advanced) {
        RamTier tier = getTier(stack);
        tooltip.add(EnumChatFormatting.GRAY + "Capacity: " + EnumChatFormatting.WHITE + tier.getDisplaySize());
        tooltip.add(
            EnumChatFormatting.GRAY + "Slot: "
                + EnumChatFormatting.AQUA
                + "Memory (Tier "
                + tier.getDisplayTier()
                + ")");
    }

    public static ItemStack createStack(ItemLargeMemory item, RamTier tier) {
        RamTier resolved = tier != null ? tier : RamTier.MB_16;
        return new ItemStack(item, 1, resolved.getMeta());
    }

    public static RamTier getTier(ItemStack stack) {
        if (stack == null) {
            return RamTier.MB_16;
        }
        return RamTier.fromMeta(stack.getItemDamage());
    }
}
