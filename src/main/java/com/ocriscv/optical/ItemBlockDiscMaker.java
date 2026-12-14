package com.ocriscv.optical;

import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.StatCollector;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Custom {@link ItemBlock} for {@link BlockOpticalDiscMaker} displaying localized usage tooltips
 * in player inventories and NEI. Strictly dedicated-server safe (zero client/LWJGL imports).
 */
public class ItemBlockDiscMaker extends ItemBlock {

    public ItemBlockDiscMaker(Block block) {
        super(block);
    }

    @Override
    @SideOnly(Side.CLIENT)
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
        String descKey = "tooltip.ocriscv.disc_maker";
        if (StatCollector.canTranslate(descKey)) {
            tooltip.add(EnumChatFormatting.GRAY + StatCollector.translateToLocal(descKey));
        } else {
            tooltip.add(
                EnumChatFormatting.GRAY + "Powered optical disc press: stamps server ISOs / Live CDs onto ROM discs"
                    + " or fabricates blank -R/-RW media.");
        }
        String hintKey = "tooltip.ocriscv.disc_maker.hint";
        if (StatCollector.canTranslate(hintKey)) {
            tooltip.add(EnumChatFormatting.DARK_AQUA + StatCollector.translateToLocal(hintKey));
        }
    }
}
