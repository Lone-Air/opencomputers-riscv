package com.ocriscv.terminal;

import java.util.List;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.StatCollector;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.optical.OcRiscVCreativeTab;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * OpenComputers Rack-mountable Smart Terminal Server item ({@code ocriscv:smart_terminal_server}).
 *
 * <p>
 * Mount inside an OpenComputers Server Rack ({@code Slot.RackMountable}) and wire its bus to a
 * RISC-V Server blade to expose both a virtual Tier 4 TrueColor Screen ({@code "screen_t4"}) and a
 * virtual Keyboard ({@code "keyboard"}). Right-click the mounted slot with an
 * {@link ItemSmartTerminal} to pair up to {@link SmartTerminalServer#MAX_BOUND_KEYS} handheld
 * terminals. Strictly dedicated-server safe.
 */
public class ItemSmartTerminalServer extends Item {

    public static final String REGISTRY_NAME = "smart_terminal_server";

    public ItemSmartTerminalServer() {
        setMaxStackSize(1);
        setMaxDamage(0);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setUnlocalizedName("ocriscv." + REGISTRY_NAME);
        setTextureName("ocriscv:" + REGISTRY_NAME);
    }

    @Override
    @SideOnly(Side.CLIENT)
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
        tooltip.add(
            EnumChatFormatting.GRAY + StatCollector.translateToLocal("tooltip.ocriscv.smart_terminal_server"));
        tooltip.add(
            EnumChatFormatting.AQUA + StatCollector.translateToLocalFormatted(
                "tooltip.ocriscv.smart_terminal.range",
                Integer.valueOf(OcRiscVConfig.getSmartTerminalRangeClamped())));
        String hintKey = "tooltip.ocriscv.smart_terminal_server.hint";
        if (StatCollector.canTranslate(hintKey)) {
            tooltip.add(EnumChatFormatting.DARK_GRAY + StatCollector.translateToLocal(hintKey));
        }
    }
}
