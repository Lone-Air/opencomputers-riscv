package com.ocriscv.audio;

import java.lang.reflect.Method;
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

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.net.NetworkConduitGeometry;
import com.ocriscv.net.TileEntityNetworkConduit;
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

    /**
     * Pure wireless distance &amp; dimension check against the paired Sound Card host coordinates
     * stored in ItemStack NBT.
     */
    public static boolean isWithinWirelessRange(ItemStack stack, int playerDim, double px, double py, double pz,
        double maxRange) {
        if (!isPaired(stack) || Double.isNaN(maxRange) || maxRange <= 0.0D) {
            return false;
        }
        if (playerDim != getBoundDim(stack)) {
            return false;
        }
        double dx = px - (getBoundX(stack) + 0.5D);
        double dy = py - (getBoundY(stack) + 0.5D);
        double dz = pz - (getBoundZ(stack) + 0.5D);
        return (dx * dx + dy * dy + dz * dz) <= (maxRange * maxRange);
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
    public boolean doesSneakBypassUse(World world, int x, int y, int z, EntityPlayer player) {
        // Keep Shift+Right-Click from invoking Block.onBlockActivated on OC Case/Rack/Speaker so
        // server-side onItemUseFirst / onItemUse cleanly performs Headphone/Headset pairing!
        return false;
    }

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
        // CRITICAL (Forge 1.7.10 PlayerControllerMP): onItemUseFirst MUST return false on the
        // client (world.isRemote == true), otherwise Forge cancels C08PacketPlayerBlockPlacement
        // and Shift+Right-Click NEVER reaches the server!
        if (world.isRemote) {
            return false;
        }
        return pairWithTargetOnServer(stack, player, world, x, y, z, te);
    }

    @Override
    public boolean onItemUse(ItemStack stack, EntityPlayer player, World world, int x, int y, int z, int side,
        float hitX, float hitY, float hitZ) {
        if (player == null || world == null || !player.isSneaking()) {
            return false;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (!isPairableOcTarget(te)) {
            return false;
        }
        if (world.isRemote) {
            // Packet was already sent to the server after onItemUseFirst returned false; return
            // true here so the client swings cleanly and does NOT also trigger air onItemRightClick!
            return true;
        }
        // Fallback if a custom server wrapper bypassed onItemUseFirst
        return pairWithTargetOnServer(stack, player, world, x, y, z, te);
    }

    private static boolean pairWithTargetOnServer(ItemStack stack, EntityPlayer player, World world, int x, int y,
        int z, TileEntity te) {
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
        if (player.inventoryContainer != null) {
            player.inventoryContainer.detectAndSendChanges();
        }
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

    public static boolean isPairableOcTarget(TileEntity te) {
        return te instanceof Environment || te instanceof SidedEnvironment || te instanceof MachineHost
            || te instanceof Rack
            || te instanceof TileEntitySpeaker
            || te instanceof TileEntityMicrophone
            || te instanceof TileEntityNetworkConduit;
    }

    /**
     * Resolves a {@link SoundCardEnvironment} ({@code "riscv_audio"}) reachable from a clicked
     * Computer Case (running or powered off), Server Rack, Speaker, Microphone, Network Conduit, or
     * connected OC network block.
     */
    public static SoundCardEnvironment findSoundCardForTileEntity(TileEntity te) {
        if (te == null) {
            return null;
        }
        // 1. Direct Speaker / Microphone
        if (te instanceof TileEntitySpeaker) {
            SoundCardEnvironment found = findSoundCardInNodeNetwork(((TileEntitySpeaker) te).node());
            if (found != null) {
                return found;
            }
        }
        if (te instanceof TileEntityMicrophone) {
            SoundCardEnvironment found = findSoundCardInNodeNetwork(((TileEntityMicrophone) te).node());
            if (found != null) {
                return found;
            }
        }
        // 2. Network Conduit: scan all cable channels and jack outer/inner nodes inside this block
        if (te instanceof TileEntityNetworkConduit) {
            TileEntityNetworkConduit conduit = (TileEntityNetworkConduit) te;
            List<TileEntityNetworkConduit.CableChannel> channels = conduit.getChannels();
            if (channels != null) {
                for (int i = 0; i < channels.size(); i++) {
                    TileEntityNetworkConduit.CableChannel ch = channels.get(i);
                    if (ch != null) {
                        SoundCardEnvironment found = findSoundCardInNodeNetwork(ch.getNode());
                        if (found != null) {
                            return found;
                        }
                    }
                }
            }
            for (int p = 0; p < NetworkConduitGeometry.MAX_JACK_PORTS; p++) {
                TileEntityNetworkConduit.JackPort jp = conduit.getJack(p);
                if (jp != null) {
                    SoundCardEnvironment found = findSoundCardInNodeNetwork(jp.getOuterNode());
                    if (found != null) {
                        return found;
                    }
                    found = findSoundCardInNodeNetwork(jp.getInnerNode());
                    if (found != null) {
                        return found;
                    }
                }
            }
        }
        // 3. Direct MachineHost (Computer Case — works even when machine is powered off)
        if (te instanceof MachineHost) {
            Machine m = ((MachineHost) te).machine();
            SoundCardEnvironment found = findSoundCardInNodeNetwork(m != null ? m.node() : null);
            if (found != null) {
                return found;
            }
            found = findSoundCardInComponentInventory(te);
            if (found != null) {
                return found;
            }
        }
        // 4. Server Rack: check each mounted server's machine network & offline component inventory
        if (te instanceof Rack) {
            Rack rack = (Rack) te;
            int count = rack.getSizeInventory();
            for (int slot = 0; slot < count; slot++) {
                RackMountable mountable;
                try {
                    mountable = rack.getMountable(slot);
                } catch (IndexOutOfBoundsException ignored) {
                    break;
                }
                if (mountable == null) {
                    continue;
                }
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
                SoundCardEnvironment found = findSoundCardInComponentInventory(mountable);
                if (found != null) {
                    return found;
                }
            }
        }
        // 5. Direct Environment (Cable, Adapter, Switch, etc.)
        if (te instanceof Environment) {
            SoundCardEnvironment found = findSoundCardInNodeNetwork(((Environment) te).node());
            if (found != null) {
                return found;
            }
        }
        // 6. SidedEnvironment (try all 6 faces)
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
        // 7. Generic offline ComponentInventory fallback
        return findSoundCardInComponentInventory(te);
    }

    /**
     * Reflectively inspects an OC {@code ComponentInventory} (e.g., powered-off Computer Case or
     * Rack Server) via {@code components()} or {@code installedComponents()} so pairing works even
     * when the machine is turned off and its card node is not currently joined to an active machine
     * network.
     */
    private static SoundCardEnvironment findSoundCardInComponentInventory(Object container) {
        if (container == null) {
            return null;
        }
        if (container instanceof SoundCardEnvironment) {
            return (SoundCardEnvironment) container;
        }
        // Check ComponentInventory.components() -> Option<ManagedEnvironment>[] or Object[] / Iterable
        SoundCardEnvironment found = inspectComponentMethod(container, "components");
        if (found != null) {
            return found;
        }
        // Check Case.installedComponents() -> scala.collection.Iterable<ManagedEnvironment> / Iterable
        return inspectComponentMethod(container, "installedComponents");
    }

    private static SoundCardEnvironment inspectComponentMethod(Object container, String methodName) {
        try {
            Method m = container.getClass()
                .getMethod(methodName);
            Object res = m.invoke(container);
            return extractSoundCardFromCollection(res);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static SoundCardEnvironment extractSoundCardFromCollection(Object obj) {
        if (obj == null) {
            return null;
        }
        if (obj instanceof Object[]) {
            Object[] arr = (Object[]) obj;
            for (int i = 0; i < arr.length; i++) {
                SoundCardEnvironment found = unwrapSoundCardCandidate(arr[i]);
                if (found != null) {
                    return found;
                }
            }
            return null;
        }
        if (obj instanceof Iterable<?>) {
            for (Object item : (Iterable<?>) obj) {
                SoundCardEnvironment found = unwrapSoundCardCandidate(item);
                if (found != null) {
                    return found;
                }
            }
            return null;
        }
        // Support Scala Iterable (has iterator() returning object with hasNext() and next())
        try {
            Method iterMethod = obj.getClass()
                .getMethod("iterator");
            Object iter = iterMethod.invoke(obj);
            if (iter != null) {
                Method hasNext = iter.getClass()
                    .getMethod("hasNext");
                Method next = iter.getClass()
                    .getMethod("next");
                int guard = 0;
                while (guard++ < 256 && Boolean.TRUE.equals(hasNext.invoke(iter))) {
                    SoundCardEnvironment found = unwrapSoundCardCandidate(next.invoke(iter));
                    if (found != null) {
                        return found;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static SoundCardEnvironment unwrapSoundCardCandidate(Object candidate) {
        if (candidate == null) {
            return null;
        }
        Object inner = candidate;
        if (!(inner instanceof SoundCardEnvironment) && !(inner instanceof Environment)) {
            // Unwrap scala.Option (isDefined/get) or java.util.Optional (isPresent/get)
            try {
                Class<?> cls = inner.getClass();
                Method check = null;
                try {
                    check = cls.getMethod("isDefined");
                } catch (NoSuchMethodException ignored) {
                    try {
                        check = cls.getMethod("isPresent");
                    } catch (NoSuchMethodException ignored2) {}
                }
                if (check != null) {
                    if (!Boolean.TRUE.equals(check.invoke(inner))) {
                        return null;
                    }
                    Method get = cls.getMethod("get");
                    inner = get.invoke(inner);
                }
            } catch (Throwable ignored) {
                return null;
            }
        }
        if (inner instanceof SoundCardEnvironment) {
            return (SoundCardEnvironment) inner;
        }
        if (inner instanceof Environment) {
            return findSoundCardInNodeNetwork(((Environment) inner).node());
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

        int maxRange = OcRiscVConfig.getAudioHeadphoneRangeClamped();
        tooltip.add(
            EnumChatFormatting.GRAY + StatCollector.translateToLocalFormatted(
                "tooltip.ocriscv.audio.range",
                Integer.valueOf(maxRange)));

        String hintKey = hasMic ? "tooltip.ocriscv.headset.hint" : "tooltip.ocriscv.headphones.hint";
        if (StatCollector.canTranslate(hintKey)) {
            tooltip.add(EnumChatFormatting.GRAY + StatCollector.translateToLocal(hintKey));
        }
    }
}
