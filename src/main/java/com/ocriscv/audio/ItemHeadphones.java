package com.ocriscv.audio;

import java.util.List;
import java.util.UUID;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IIcon;
import net.minecraft.util.StatCollector;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import com.ocriscv.optical.OcRiscVCreativeTab;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import li.cil.oc.api.component.RackMountable;
import li.cil.oc.api.internal.Rack;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.EnvironmentHost;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.SidedEnvironment;

/**
 * Private wireless stereo Headphones ({@code ocriscv:headphones}, {@code hasMic = false}) and
 * Boom-Mic Headset ({@code ocriscv:headset}, {@code hasMic = true}).
 *
 * <p>
 * Interaction &amp; privacy rules:
 * <ul>
 * <li><b>Pairing:</b> Sneak + Right-Click on a Computer Case, Server Rack, Speaker, Microphone, or
 * any OC block on the host's network -&gt; resolves the Sound Card's {@code boundNodeUuid} +
 * coordinates/label into ItemStack NBT.</li>
 * <li><b>Power Toggle:</b> Right-Click in air -&gt; toggles {@code powerOn} ({@code ON}/{@code OFF}).
 * Turning OFF immediately clears {@code micOn}.</li>
 * <li><b>Boom-Mic Toggle (Headset ONLY):</b> Sneak + Right-Click in air (or client keybind via
 * {@link PacketAudioClientState}) -&gt; toggles {@code micOn} ({@code ON}/{@code OFF}, strictly
 * defaults {@code OFF}). Plain Headphones ({@code hasMic == false}) NEVER permit {@code micOn}.</li>
 * <li><b>Strict Hand-Active Gate:</b> Private audio playback and boom-mic capture are permitted
 * ONLY while the player's currently held active item ({@code player.getHeldItem()}) is a paired
 * instance with {@code powerOn == true}.</li>
 * </ul>
 */
public class ItemHeadphones extends Item {

    public static final String REGISTRY_NAME_HEADPHONES = "headphones";
    public static final String REGISTRY_NAME_HEADSET = "headset";

    public static final String NBT_BOUND_UUID = "boundNodeUuid";
    public static final String NBT_BOUND_DIM = "boundDim";
    public static final String NBT_BOUND_X = "boundX";
    public static final String NBT_BOUND_Y = "boundY";
    public static final String NBT_BOUND_Z = "boundZ";
    public static final String NBT_BOUND_LABEL = "boundLabel";
    public static final String NBT_POWER_ON = "powerOn";
    public static final String NBT_MIC_ON = "micOn";

    private final boolean hasMic;

    @SideOnly(Side.CLIENT)
    private IIcon iconOff;

    @SideOnly(Side.CLIENT)
    private IIcon iconOn;

    public ItemHeadphones(boolean hasMic) {
        this.hasMic = hasMic;
        String regName = hasMic ? REGISTRY_NAME_HEADSET : REGISTRY_NAME_HEADPHONES;
        setMaxStackSize(1);
        setMaxDamage(0);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setUnlocalizedName("ocriscv." + regName);
        setTextureName("ocriscv:" + regName);
    }

    public boolean hasMic() {
        return hasMic;
    }

    // -------------------------------------------------------------------------
    // Authoritative Static State & Privacy Gate Helpers
    // -------------------------------------------------------------------------

    public static boolean isAnyHeadphones(ItemStack stack) {
        return stack != null && stack.getItem() instanceof ItemHeadphones;
    }

    public static boolean hasBoomMic(ItemStack stack) {
        return stack != null && stack.getItem() instanceof ItemHeadphones && ((ItemHeadphones) stack.getItem()).hasMic;
    }

    public static UUID getBoundNodeUuid(ItemStack stack) {
        if (!isAnyHeadphones(stack) || !stack.hasTagCompound()) {
            return null;
        }
        String raw = stack.getTagCompound()
            .getString(NBT_BOUND_UUID);
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    public static boolean isPaired(ItemStack stack) {
        return getBoundNodeUuid(stack) != null;
    }

    public static int getBoundDim(ItemStack stack) {
        return (isAnyHeadphones(stack) && stack.hasTagCompound()) ? stack.getTagCompound()
            .getInteger(NBT_BOUND_DIM) : 0;
    }

    public static int getBoundX(ItemStack stack) {
        return (isAnyHeadphones(stack) && stack.hasTagCompound()) ? stack.getTagCompound()
            .getInteger(NBT_BOUND_X) : 0;
    }

    public static int getBoundY(ItemStack stack) {
        return (isAnyHeadphones(stack) && stack.hasTagCompound()) ? stack.getTagCompound()
            .getInteger(NBT_BOUND_Y) : 0;
    }

    public static int getBoundZ(ItemStack stack) {
        return (isAnyHeadphones(stack) && stack.hasTagCompound()) ? stack.getTagCompound()
            .getInteger(NBT_BOUND_Z) : 0;
    }

    public static String getBoundLabel(ItemStack stack) {
        if (!isAnyHeadphones(stack) || !stack.hasTagCompound()) {
            return "";
        }
        return stack.getTagCompound()
            .getString(NBT_BOUND_LABEL);
    }

    public static boolean isPowerOn(ItemStack stack) {
        if (!isAnyHeadphones(stack) || !stack.hasTagCompound()) {
            return false;
        }
        return stack.getTagCompound()
            .getBoolean(NBT_POWER_ON);
    }

    public static void setPowerOn(ItemStack stack, boolean on) {
        if (!isAnyHeadphones(stack)) {
            return;
        }
        NBTTagCompound tag = getOrCreateTag(stack);
        tag.setBoolean(NBT_POWER_ON, on);
        if (!on || !hasBoomMic(stack)) {
            tag.setBoolean(NBT_MIC_ON, false);
        }
    }

    /**
     * Returns {@code true} ONLY for a {@code hasMic == true} Headset whose {@code powerOn} AND
     * {@code micOn} are both enabled (and strictly {@code false} for Plain Headphones).
     */
    public static boolean isMicOn(ItemStack stack) {
        if (!hasBoomMic(stack) || !stack.hasTagCompound()) {
            return false;
        }
        NBTTagCompound tag = stack.getTagCompound();
        return tag.getBoolean(NBT_POWER_ON) && tag.getBoolean(NBT_MIC_ON);
    }

    /**
     * Authoritatively sets {@code micOn} on a Headset ItemStack. Strictly rejects Plain Headphones
     * ({@code hasMic == false}), forcing {@code micOn = false} and returning {@code false}.
     */
    public static boolean setMicOn(ItemStack stack, boolean on) {
        if (!isAnyHeadphones(stack)) {
            return false;
        }
        NBTTagCompound tag = getOrCreateTag(stack);
        if (!hasBoomMic(stack)) {
            tag.setBoolean(NBT_MIC_ON, false);
            return false;
        }
        if (on && !tag.getBoolean(NBT_POWER_ON)) {
            tag.setBoolean(NBT_MIC_ON, false);
            return false;
        }
        tag.setBoolean(NBT_MIC_ON, on);
        return true;
    }

    /**
     * Strict privacy gate: returns {@code true} iff {@code heldStack} is paired AND powered ON.
     */
    public static boolean isActivePlaybackEligible(ItemStack heldStack) {
        return isAnyHeadphones(heldStack) && isPaired(heldStack) && isPowerOn(heldStack);
    }

    /**
     * Strict boom-mic consent gate: returns {@code true} iff {@code heldStack} is a Headset
     * ({@code hasMic == true}), paired, powered ON, AND manually toggled {@code micOn == true}.
     */
    public static boolean isActiveMicCaptureEligible(ItemStack heldStack) {
        return hasBoomMic(heldStack) && isPaired(heldStack) && isPowerOn(heldStack) && isMicOn(heldStack);
    }

    public static void bindToHost(ItemStack stack, UUID audioNodeUuid, int dim, int x, int y, int z, String label) {
        if (!isAnyHeadphones(stack) || audioNodeUuid == null) {
            return;
        }
        NBTTagCompound tag = getOrCreateTag(stack);
        tag.setString(NBT_BOUND_UUID, audioNodeUuid.toString());
        tag.setInteger(NBT_BOUND_DIM, dim);
        tag.setInteger(NBT_BOUND_X, x);
        tag.setInteger(NBT_BOUND_Y, y);
        tag.setInteger(NBT_BOUND_Z, z);
        tag.setString(NBT_BOUND_LABEL, (label != null) ? label : "");
        if (!hasBoomMic(stack)) {
            tag.setBoolean(NBT_MIC_ON, false);
        }
    }

    private static NBTTagCompound getOrCreateTag(ItemStack stack) {
        if (!stack.hasTagCompound()) {
            stack.setTagCompound(new NBTTagCompound());
        }
        return stack.getTagCompound();
    }

    // -------------------------------------------------------------------------
    // Pairing (Sneak + Right-Click Block) & Toggles (Right-Click / Sneak+RC Air)
    // -------------------------------------------------------------------------

    @Override
    public boolean onItemUseFirst(ItemStack stack, EntityPlayer player, World world, int x, int y, int z, int side,
        float hitX, float hitY, float hitZ) {
        if (player == null || world == null || !player.isSneaking()) {
            return false;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (!isPairableOcTarget(te)) {
            return false;
        }
        if (world.isRemote) {
            return true;
        }
        SoundCardEnvironment soundCard = findSoundCardForTileEntity(te);
        if (soundCard == null) {
            player.addChatMessage(new ChatComponentTranslation("chat.ocriscv.audio.no_sound_card"));
            return true;
        }
        UUID nodeUuid = soundCard.getAudioNodeUuid();
        int hostX = x;
        int hostY = y;
        int hostZ = z;
        int hostDim = (world.provider != null) ? world.provider.dimensionId : 0;
        EnvironmentHost envHost = soundCard.getHost();
        if (envHost != null) {
            hostX = (int) Math.floor(envHost.xPosition());
            hostY = (int) Math.floor(envHost.yPosition());
            hostZ = (int) Math.floor(envHost.zPosition());
            if (envHost.world() != null && envHost.world().provider != null) {
                hostDim = envHost.world().provider.dimensionId;
            }
        }
        String label = "(" + hostX + ", " + hostY + ", " + hostZ + ")";
        bindToHost(stack, nodeUuid, hostDim, hostX, hostY, hostZ, label);
        player.addChatMessage(new ChatComponentTranslation("chat.ocriscv.audio.paired", label));
        return true;
    }

    @Override
    public ItemStack onItemRightClick(ItemStack stack, World world, EntityPlayer player) {
        if (world == null || player == null) {
            return stack;
        }
        if (world.isRemote) {
            return stack;
        }
        if (player.isSneaking()) {
            // Sneak + Right-Click in air: toggle boom mic (Headset ONLY)
            if (!hasMic) {
                setMicOn(stack, false);
                player.addChatMessage(new ChatComponentTranslation("chat.ocriscv.audio.no_mic"));
                return stack;
            }
            if (!isPowerOn(stack)) {
                player.addChatMessage(new ChatComponentTranslation("chat.ocriscv.audio.power_required"));
                return stack;
            }
            boolean nextMic = !isMicOn(stack);
            setMicOn(stack, nextMic);
            player.addChatMessage(
                new ChatComponentTranslation(nextMic ? "chat.ocriscv.audio.mic_on" : "chat.ocriscv.audio.mic_off"));
            return stack;
        }

        // Right-Click in air: toggle power ON/OFF
        boolean nextPower = !isPowerOn(stack);
        setPowerOn(stack, nextPower);
        player.addChatMessage(
            new ChatComponentTranslation(nextPower ? "chat.ocriscv.audio.power_on" : "chat.ocriscv.audio.power_off"));
        return stack;
    }

    private static boolean isPairableOcTarget(TileEntity te) {
        return te instanceof Environment || te instanceof SidedEnvironment || te instanceof MachineHost
            || te instanceof Rack;
    }

    /**
     * Resolves a {@link SoundCardEnvironment} ({@code "riscv_audio"}) reachable from a clicked
     * Computer Case, Server Rack, Speaker, Microphone, or connected OC network block.
     */
    public static SoundCardEnvironment findSoundCardForTileEntity(TileEntity te) {
        if (te == null) {
            return null;
        }
        // 1. Direct MachineHost (Computer Case)
        if (te instanceof MachineHost) {
            Machine m = ((MachineHost) te).machine();
            SoundCardEnvironment found = findSoundCardInNodeNetwork(m != null ? m.node() : null);
            if (found != null) {
                return found;
            }
        }
        // 2. Server Rack: check each mounted server's machine network
        if (te instanceof Rack) {
            Rack rack = (Rack) te;
            int count = rack.getSizeInventory();
            for (int slot = 0; slot < count; slot++) {
                RackMountable mountable = rack.getMountable(slot);
                if (mountable instanceof MachineHost) {
                    Machine m = ((MachineHost) mountable).machine();
                    SoundCardEnvironment found = findSoundCardInNodeNetwork(m != null ? m.node() : null);
                    if (found != null) {
                        return found;
                    }
                }
                if (mountable instanceof Environment) {
                    SoundCardEnvironment found = findSoundCardInNodeNetwork(((Environment) mountable).node());
                    if (found != null) {
                        return found;
                    }
                }
            }
        }
        // 3. Direct Environment (Speaker, Microphone, Cable, Adapter, etc.)
        if (te instanceof Environment) {
            SoundCardEnvironment found = findSoundCardInNodeNetwork(((Environment) te).node());
            if (found != null) {
                return found;
            }
        }
        // 4. SidedEnvironment (try all 6 faces)
        if (te instanceof SidedEnvironment) {
            SidedEnvironment sided = (SidedEnvironment) te;
            for (int i = 0; i < ForgeDirection.VALID_DIRECTIONS.length; i++) {
                SoundCardEnvironment found = findSoundCardInNodeNetwork(
                    sided.sidedNode(ForgeDirection.VALID_DIRECTIONS[i]));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    public static SoundCardEnvironment findSoundCardInNodeNetwork(Node node) {
        if (node == null) {
            return null;
        }
        if (node.host() instanceof SoundCardEnvironment) {
            return (SoundCardEnvironment) node.host();
        }
        if (node.network() == null) {
            return null;
        }
        for (Node peer : node.network().nodes()) {
            if (peer != null && peer.host() instanceof SoundCardEnvironment) {
                return (SoundCardEnvironment) peer.host();
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Client Icon, Glint & Tooltip
    // -------------------------------------------------------------------------

    @Override
    @SideOnly(Side.CLIENT)
    public void registerIcons(net.minecraft.client.renderer.texture.IIconRegister reg) {
        String base = hasMic ? REGISTRY_NAME_HEADSET : REGISTRY_NAME_HEADPHONES;
        iconOff = reg.registerIcon("ocriscv:" + base);
        iconOn = reg.registerIcon("ocriscv:" + base + "_on");
        itemIcon = iconOff;
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIconIndex(ItemStack stack) {
        return isPowerOn(stack) ? iconOn : iconOff;
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIcon(ItemStack stack, int pass) {
        return getIconIndex(stack);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public boolean hasEffect(ItemStack stack, int pass) {
        return isPowerOn(stack);
    }

    @Override
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
        boolean power = isPowerOn(stack);
        String powerStr = power ? (EnumChatFormatting.GREEN + StatCollector.translateToLocal("tooltip.ocriscv.audio.on"))
            : (EnumChatFormatting.RED + StatCollector.translateToLocal("tooltip.ocriscv.audio.off"));
        tooltip.add(
            EnumChatFormatting.GRAY + StatCollector.translateToLocal("tooltip.ocriscv.audio.power") + ": " + powerStr);

        if (hasMic) {
            boolean mic = isMicOn(stack);
            String micStr = mic
                ? (EnumChatFormatting.RED + StatCollector.translateToLocal("tooltip.ocriscv.audio.mic_live"))
                : (EnumChatFormatting.DARK_GRAY + StatCollector.translateToLocal("tooltip.ocriscv.audio.off"));
            tooltip.add(
                EnumChatFormatting.GRAY + StatCollector.translateToLocal("tooltip.ocriscv.audio.mic") + ": " + micStr);
        } else {
            tooltip.add(
                EnumChatFormatting.DARK_GRAY + StatCollector.translateToLocal("tooltip.ocriscv.audio.playback_only"));
        }

        if (isPaired(stack)) {
            String label = getBoundLabel(stack);
            tooltip.add(
                EnumChatFormatting.AQUA + StatCollector.translateToLocalFormatted("tooltip.ocriscv.audio.paired_to",
                    label.isEmpty() ? getBoundNodeUuid(stack).toString().substring(0, 8) : label));
        } else {
            tooltip.add(EnumChatFormatting.YELLOW + StatCollector.translateToLocal("tooltip.ocriscv.audio.unpaired"));
        }

        String hintKey = hasMic ? "tooltip.ocriscv.headset.hint" : "tooltip.ocriscv.headphones.hint";
        if (StatCollector.canTranslate(hintKey)) {
            tooltip.add(EnumChatFormatting.GRAY + StatCollector.translateToLocal(hintKey));
        }
    }
}
