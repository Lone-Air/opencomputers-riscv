package com.ocriscv.storage;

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
 * Custom {@link ItemBlock} for {@link BlockDataDownloader} displaying localized usage tooltips
 * in player inventories and NEI. Strictly dedicated-server safe (zero client/LWJGL imports).
 */
public class ItemBlockDataDownloader extends ItemBlock {

    public ItemBlockDataDownloader(Block block) {
        super(block);
    }

    @Override
    @SideOnly(Side.CLIENT)
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
        String descKey = "tooltip.ocriscv.data_downloader";
        if (StatCollector.canTranslate(descKey)) {
            tooltip.add(EnumChatFormatting.GRAY + StatCollector.translateToLocal(descKey));
        } else {
            tooltip.add(
                EnumChatFormatting.GRAY
                    + "Powered virtual hard disk flasher: imports server disk images (SVHD, RAW, GZ,"
                    + " QCOW2, VHD, VHDX, VMDK, VDI) onto OC Large HDDs.");
        }
        String hintKey = "tooltip.ocriscv.data_downloader.hint";
        if (StatCollector.canTranslate(hintKey)) {
            tooltip.add(EnumChatFormatting.DARK_AQUA + StatCollector.translateToLocal(hintKey));
        }
    }
}
