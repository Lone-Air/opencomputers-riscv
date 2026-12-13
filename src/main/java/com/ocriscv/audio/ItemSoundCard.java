package com.ocriscv.audio;

import java.util.List;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.StatCollector;

import com.ocriscv.optical.OcRiscVCreativeTab;

/**
 * Craftable OpenComputers Tier 2 Sound Card ({@code ocriscv:card_sound}).
 *
 * <p>
 * Installs into any Tier 2/Tier 3 Computer Case or Server Rack {@code Slot.Card} bay to expose
 * component {@code "riscv_audio"} and enable full-duplex virtual audio hardware (UAC 1.0 USB Audio
 * on xHCI Port 3 in PCIe mode, or VirtIO-Sound MMIO in non-PCI direct-boot Linux mode).
 *
 * <p>
 * Strictly dedicated-server safe (zero client, LWJGL, or {@code javax.sound} imports).
 */
public class ItemSoundCard extends Item {

    public static final String REGISTRY_NAME = "card_sound";
    public static final String TEXTURE_NAME = "ocriscv:" + REGISTRY_NAME;

    public ItemSoundCard() {
        setMaxStackSize(1);
        setMaxDamage(0);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setUnlocalizedName("ocriscv." + REGISTRY_NAME);
        setTextureName(TEXTURE_NAME);
    }

    @Override
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
        tooltip.add(EnumChatFormatting.GRAY + "Slot: " + EnumChatFormatting.YELLOW + "Card (Tier 2)");
        tooltip.add(
            EnumChatFormatting.GRAY + "Component: " + EnumChatFormatting.AQUA + SoundCardEnvironment.COMPONENT_NAME);
        String desc = StatCollector.translateToLocal("tooltip.ocriscv.card_sound");
        if (desc != null && !desc.isEmpty() && !"tooltip.ocriscv.card_sound".equals(desc)) {
            tooltip.add(EnumChatFormatting.GRAY + desc);
        }
    }
}
