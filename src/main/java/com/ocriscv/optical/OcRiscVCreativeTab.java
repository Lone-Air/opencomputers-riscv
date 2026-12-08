package com.ocriscv.optical;

import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.init.Items;
import net.minecraft.item.Item;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Creative mode tab for OpenComputers RISC-V optical drives and optical discs.
 */
public class OcRiscVCreativeTab extends CreativeTabs {

    public static final OcRiscVCreativeTab INSTANCE = new OcRiscVCreativeTab();

    private Item iconItem;

    private OcRiscVCreativeTab() {
        super("ocriscv");
    }

    public void setIconItem(Item item) {
        this.iconItem = item;
    }

    @Override
    @SideOnly(Side.CLIENT)
    public Item getTabIconItem() {
        return this.iconItem != null ? this.iconItem : Items.record_13;
    }
}
