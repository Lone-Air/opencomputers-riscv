package com.ocriscv.display;

import java.util.List;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.StatCollector;

import com.ocriscv.optical.OcRiscVCreativeTab;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Craftable OpenComputers Tier 3 Graphics Accelerator Card ({@code ocriscv:card_gfx_accel}).
 *
 * <p>
 * Installs into any Tier 3 Computer Case or Server Rack {@code Slot.Card} bay to expose component
 * {@code "riscv_gpu"}, unlock Turbo T4 screen streaming (up to 12 packets/tick &amp; adaptive
 * fast-motion encoding), and enable hardware 2D acceleration ({@code 0x1000_E000}, PLIC IRQ 15)
 * plus the unprivileged Linux VirtIO-Gfx channel ({@code 0x1000_F000}, PLIC IRQ 16,
 * {@code "org.ocriscv.gfx"}).
 *
 * <p>
 * Strictly dedicated-server safe (zero client or LWJGL imports).
 */
public class ItemGraphicsAccelerator extends Item {

    public static final String REGISTRY_NAME = "card_gfx_accel";
    public static final String TEXTURE_NAME = "ocriscv:" + REGISTRY_NAME;

    public ItemGraphicsAccelerator() {
        setMaxStackSize(1);
        setMaxDamage(0);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setUnlocalizedName("ocriscv." + REGISTRY_NAME);
        setTextureName(TEXTURE_NAME);
    }

    @Override
    @SideOnly(Side.CLIENT)
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
        tooltip.add(EnumChatFormatting.GRAY + "Slot: " + EnumChatFormatting.GOLD + "Card (Tier 3)");
        tooltip.add(
            EnumChatFormatting.GRAY + "Component: "
                + EnumChatFormatting.AQUA
                + GraphicsAcceleratorEnvironment.COMPONENT_NAME);
        String desc = StatCollector.translateToLocal("tooltip.ocriscv.card_gfx_accel");
        if (desc != null && !desc.isEmpty() && !"tooltip.ocriscv.card_gfx_accel".equals(desc)) {
            tooltip.add(EnumChatFormatting.GRAY + desc);
        }
    }
}
