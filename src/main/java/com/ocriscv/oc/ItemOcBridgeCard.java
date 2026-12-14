package com.ocriscv.oc;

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
 * Craftable OpenComputers Tier 2 World Bridge Card ({@code ocriscv:card_oc_bridge}).
 *
 * <p>
 * Installs into any Tier 2/Tier 3 Computer Case or Server Rack {@code Slot.Card} bay to expose
 * component {@code "oc_bridge"} and enable the Linux VirtIO-Console multiport OC World Bridge
 * channel ({@code 0x1000_D000}, PLIC IRQ 14, port {@code "org.ocriscv.bridge"}), allowing
 * unprivileged Linux C/Python/Go programs to invoke OpenComputers components, read/write redstone,
 * send modem packets, and receive real-time OC signals with zero VM stalls.
 *
 * <p>
 * Strictly dedicated-server safe (zero client or LWJGL imports).
 */
public class ItemOcBridgeCard extends Item {

    public static final String REGISTRY_NAME = "card_oc_bridge";
    public static final String TEXTURE_NAME = "ocriscv:" + REGISTRY_NAME;

    public ItemOcBridgeCard() {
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
        tooltip.add(EnumChatFormatting.GRAY + "Slot: " + EnumChatFormatting.YELLOW + "Card (Tier 2)");
        tooltip.add(
            EnumChatFormatting.GRAY + "Component: " + EnumChatFormatting.AQUA + OcBridgeEnvironment.COMPONENT_NAME);
        String desc = StatCollector.translateToLocal("tooltip.ocriscv.card_oc_bridge");
        if (desc != null && !desc.isEmpty() && !"tooltip.ocriscv.card_oc_bridge".equals(desc)) {
            tooltip.add(EnumChatFormatting.GRAY + desc);
        }
    }
}
