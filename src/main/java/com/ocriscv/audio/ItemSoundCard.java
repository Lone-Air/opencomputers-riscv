package com.ocriscv.audio;

import java.util.List;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.StatCollector;
import net.minecraft.world.World;

import com.ocriscv.optical.OcRiscVCreativeTab;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Craftable OpenComputers Tier 2 Sound Card ({@code ocriscv:card_sound}).
 *
 * <p>
 * Installs into any Tier 2/Tier 3 Computer Case or Server Rack {@code Slot.Card} bay to expose
 * component {@code "riscv_audio"} and enable full-duplex virtual audio hardware in any selectable
 * {@link AudioHardwareMode} ({@code AUTO}, {@code USB_UAC1}, {@code VIRTIO_SND}, {@code PCI_AC97},
 * {@code PCI_HDA}, or {@code ISA_SB16}).
 *
 * <p>
 * Strictly dedicated-server safe (zero client, LWJGL, or {@code javax.sound} imports).
 */
public class ItemSoundCard extends Item {

    public static final String REGISTRY_NAME = "card_sound";
    public static final String TEXTURE_NAME = "ocriscv:" + REGISTRY_NAME;
    public static final String NBT_AUDIO_MODE = "audioMode";
    private static final String OC_DATA_TAG = "oc:data";

    public ItemSoundCard() {
        setMaxStackSize(1);
        setMaxDamage(0);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setUnlocalizedName("ocriscv." + REGISTRY_NAME);
        setTextureName(TEXTURE_NAME);
    }

    /**
     * Reads the selected {@link AudioHardwareMode} from {@code stack} NBT (defaults to
     * {@link AudioHardwareMode#AUTO}).
     */
    public static AudioHardwareMode getHardwareMode(ItemStack stack) {
        if (stack == null || !stack.hasTagCompound()) {
            return AudioHardwareMode.AUTO;
        }
        NBTTagCompound root = stack.getTagCompound();
        if (root.hasKey(OC_DATA_TAG)) {
            NBTTagCompound data = root.getCompoundTag(OC_DATA_TAG);
            if (data != null && data.hasKey(NBT_AUDIO_MODE)) {
                return AudioHardwareMode.fromId(data.getString(NBT_AUDIO_MODE));
            }
        }
        if (root.hasKey(NBT_AUDIO_MODE)) {
            return AudioHardwareMode.fromId(root.getString(NBT_AUDIO_MODE));
        }
        return AudioHardwareMode.AUTO;
    }

    /**
     * Persists {@code mode} into {@code stack} NBT (syncing {@code oc:data} too if present so
     * re-inserting the card into an OC Case/Rack always honors the newly selected mode).
     */
    public static void setHardwareMode(ItemStack stack, AudioHardwareMode mode) {
        if (stack == null) {
            return;
        }
        AudioHardwareMode effective = (mode != null) ? mode : AudioHardwareMode.AUTO;
        if (!stack.hasTagCompound()) {
            stack.setTagCompound(new NBTTagCompound());
        }
        NBTTagCompound root = stack.getTagCompound();
        root.setString(NBT_AUDIO_MODE, effective.getId());
        if (root.hasKey(OC_DATA_TAG)) {
            NBTTagCompound data = root.getCompoundTag(OC_DATA_TAG);
            if (data != null) {
                data.setString(NBT_AUDIO_MODE, effective.getId());
            }
        }
    }

    /** Cycles the Sound Card's {@link AudioHardwareMode} to the next mode and returns it. */
    public static AudioHardwareMode cycleHardwareMode(ItemStack stack) {
        AudioHardwareMode next = getHardwareMode(stack).next();
        setHardwareMode(stack, next);
        return next;
    }

    @Override
    public ItemStack onItemRightClick(ItemStack stack, World world, EntityPlayer player) {
        if (world == null || player == null || world.isRemote) {
            return stack;
        }
        AudioHardwareMode next = cycleHardwareMode(stack);
        if (player.inventoryContainer != null) {
            player.inventoryContainer.detectAndSendChanges();
        }
        ChatComponentTranslation modeName = new ChatComponentTranslation(next.getDisplayNameKey());
        modeName.getChatStyle()
            .setColor(EnumChatFormatting.AQUA);
        player.addChatMessage(new ChatComponentTranslation("chat.ocriscv.sound_card.mode_set", modeName));
        return stack;
    }

    @Override
    @SideOnly(Side.CLIENT)
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
        tooltip.add(EnumChatFormatting.GRAY + "Slot: " + EnumChatFormatting.YELLOW + "Card (Tier 2)");
        tooltip.add(
            EnumChatFormatting.GRAY + "Component: " + EnumChatFormatting.AQUA + SoundCardEnvironment.COMPONENT_NAME);
        AudioHardwareMode mode = getHardwareMode(stack);
        String modeLabel = StatCollector.canTranslate(mode.getDisplayNameKey())
            ? StatCollector.translateToLocal(mode.getDisplayNameKey())
            : mode.getShortLabel();
        if (StatCollector.canTranslate("tooltip.ocriscv.sound_card.mode")) {
            tooltip.add(
                EnumChatFormatting.GRAY + StatCollector.translateToLocalFormatted(
                    "tooltip.ocriscv.sound_card.mode",
                    EnumChatFormatting.GREEN + modeLabel));
        } else {
            tooltip.add(EnumChatFormatting.GRAY + "Mode: " + EnumChatFormatting.GREEN + modeLabel);
        }
        String desc = StatCollector.translateToLocal("tooltip.ocriscv.card_sound");
        if (desc != null && !desc.isEmpty() && !"tooltip.ocriscv.card_sound".equals(desc)) {
            tooltip.add(EnumChatFormatting.GRAY + desc);
        }
        if (StatCollector.canTranslate("tooltip.ocriscv.sound_card.mode_hint")) {
            tooltip.add(EnumChatFormatting.DARK_AQUA + StatCollector.translateToLocal("tooltip.ocriscv.sound_card.mode_hint"));
        }
    }
}
