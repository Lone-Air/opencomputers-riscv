package com.ocriscv.audio;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IIcon;
import net.minecraft.util.StatCollector;
import net.minecraft.world.World;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.optical.OcRiscVCreativeTab;

import baubles.api.BaubleType;
import baubles.api.IBauble;
import cpw.mods.fml.common.Optional;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import li.cil.oc.api.network.EnvironmentHost;

/**
 * Hands-free wireless Portable Speaker ({@code ocriscv:portable_speaker}) that plays audio from a
 * paired RISC-V Sound Card continuously while powered ON anywhere in the carrier's main inventory
 * (slots {@code 0..35}) or Baubles / Baubles-Expanded belt/universal slot — without needing to be
 * held in hand.
 *
 * <p>
 * Broadcasts to both the carrier (jitter-free local playback) and nearby players within
 * {@link #PORTABLE_SPEAKER_HEAR_RANGE} ({@code 16.0} blocks) as a smooth 3D mobile speaker centered
 * on the carrier, while enforcing the configured wireless host range
 * ({@link OcRiscVConfig#getAudioHeadphoneRangeClamped()}, default {@code 64} blocks) and
 * Anti-Double-Echo suppression for listeners wearing/holding Headphones for the same host.
 *
 * <p>
 * Strictly dedicated-server safe (zero {@code org.lwjgl}, {@code javax.sound}, or client leaks
 * outside {@code @SideOnly(Side.CLIENT)}).
 */
@Optional.Interface(iface = "baubles.api.IBauble", modid = "Baubles", striprefs = true)
public class ItemPortableSpeaker extends Item implements IBauble {

    public static final String REGISTRY_NAME = "portable_speaker";
    public static final float PORTABLE_SPEAKER_HEAR_RANGE = 16.0f;
    public static final int MAIN_INVENTORY_SLOTS = 36;

    public static final String NBT_BOUND_UUID = ItemHeadphones.NBT_BOUND_UUID;
    public static final String NBT_BOUND_DIM = ItemHeadphones.NBT_BOUND_DIM;
    public static final String NBT_BOUND_X = ItemHeadphones.NBT_BOUND_X;
    public static final String NBT_BOUND_Y = ItemHeadphones.NBT_BOUND_Y;
    public static final String NBT_BOUND_Z = ItemHeadphones.NBT_BOUND_Z;
    public static final String NBT_BOUND_LABEL = ItemHeadphones.NBT_BOUND_LABEL;
    public static final String NBT_POWER_ON = ItemHeadphones.NBT_POWER_ON;

    @SideOnly(Side.CLIENT)
    private IIcon iconOff;

    @SideOnly(Side.CLIENT)
    private IIcon iconOn;

    public ItemPortableSpeaker() {
        setMaxStackSize(1);
        setMaxDamage(0);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setUnlocalizedName("ocriscv." + REGISTRY_NAME);
        setTextureName("ocriscv:" + REGISTRY_NAME);
    }

    // -------------------------------------------------------------------------
    // Optional Baubles / GTNH Baubles-Expanded Integration
    // -------------------------------------------------------------------------

    @Override
    @Optional.Method(modid = "Baubles")
    public BaubleType getBaubleType(ItemStack itemstack) {
        return BaubleType.BELT;
    }

    @Override
    @Optional.Method(modid = "Baubles")
    public void onWornTick(ItemStack itemstack, EntityLivingBase player) {}

    @Override
    @Optional.Method(modid = "Baubles")
    public void onEquipped(ItemStack itemstack, EntityLivingBase player) {}

    @Override
    @Optional.Method(modid = "Baubles")
    public void onUnequipped(ItemStack itemstack, EntityLivingBase player) {}

    @Override
    @Optional.Method(modid = "Baubles")
    public boolean canEquip(ItemStack itemstack, EntityLivingBase player) {
        return true;
    }

    @Override
    @Optional.Method(modid = "Baubles")
    public boolean canUnequip(ItemStack itemstack, EntityLivingBase player) {
        return true;
    }

    // -------------------------------------------------------------------------
    // Authoritative Static State & No-Hold Inventory Resolution Helpers
    // -------------------------------------------------------------------------

    public static boolean isPortableSpeaker(ItemStack stack) {
        return stack != null && stack.getItem() instanceof ItemPortableSpeaker;
    }

    public static UUID getBoundNodeUuid(ItemStack stack) {
        if (!isPortableSpeaker(stack) || !stack.hasTagCompound()) {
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
        return (isPortableSpeaker(stack) && stack.hasTagCompound()) ? stack.getTagCompound()
            .getInteger(NBT_BOUND_DIM) : 0;
    }

    public static int getBoundX(ItemStack stack) {
        return (isPortableSpeaker(stack) && stack.hasTagCompound()) ? stack.getTagCompound()
            .getInteger(NBT_BOUND_X) : 0;
    }

    public static int getBoundY(ItemStack stack) {
        return (isPortableSpeaker(stack) && stack.hasTagCompound()) ? stack.getTagCompound()
            .getInteger(NBT_BOUND_Y) : 0;
    }

    public static int getBoundZ(ItemStack stack) {
        return (isPortableSpeaker(stack) && stack.hasTagCompound()) ? stack.getTagCompound()
            .getInteger(NBT_BOUND_Z) : 0;
    }

    public static String getBoundLabel(ItemStack stack) {
        if (!isPortableSpeaker(stack) || !stack.hasTagCompound()) {
            return "";
        }
        return stack.getTagCompound()
            .getString(NBT_BOUND_LABEL);
    }

    public static boolean isPowerOn(ItemStack stack) {
        if (!isPortableSpeaker(stack) || !stack.hasTagCompound()) {
            return false;
        }
        return stack.getTagCompound()
            .getBoolean(NBT_POWER_ON);
    }

    public static void setPowerOn(ItemStack stack, boolean on) {
        if (!isPortableSpeaker(stack)) {
            return;
        }
        NBTTagCompound tag = getOrCreateTag(stack);
        tag.setBoolean(NBT_POWER_ON, on);
    }

    /**
     * Returns {@code true} iff {@code stack} is a paired, powered-ON Portable Speaker.
     */
    public static boolean isActivePlaybackEligible(ItemStack stack) {
        return isPortableSpeaker(stack) && isPaired(stack) && isPowerOn(stack);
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
        if (!isPortableSpeaker(stack) || audioNodeUuid == null) {
            return;
        }
        NBTTagCompound tag = getOrCreateTag(stack);
        tag.setString(NBT_BOUND_UUID, audioNodeUuid.toString());
        tag.setInteger(NBT_BOUND_DIM, dim);
        tag.setInteger(NBT_BOUND_X, x);
        tag.setInteger(NBT_BOUND_Y, y);
        tag.setInteger(NBT_BOUND_Z, z);
        tag.setString(NBT_BOUND_LABEL, (label != null) ? label : "");
    }

    /**
     * Scans the player's entire main inventory (slots {@code 0..35}) and Baubles / Baubles-Expanded
     * inventory slots and returns all paired, powered-ON Portable Speakers deduplicated per
     * {@code boundNodeUuid} (no need to hold the item in hand!).
     */
    public static List<ItemStack> findActivePortableSpeakers(EntityPlayer player) {
        if (player == null) {
            return Collections.emptyList();
        }
        List<ItemStack> active = null;
        Set<UUID> seenHosts = null;

        if (player.inventory != null && player.inventory.mainInventory != null) {
            ItemStack[] mainInv = player.inventory.mainInventory;
            int limit = Math.min(MAIN_INVENTORY_SLOTS, mainInv.length);
            for (int i = 0; i < limit; i++) {
                ItemStack stack = mainInv[i];
                if (!isActivePlaybackEligible(stack)) {
                    continue;
                }
                UUID hostId = getBoundNodeUuid(stack);
                if (hostId == null) {
                    continue;
                }
                if (seenHosts == null) {
                    seenHosts = new HashSet<UUID>(4);
                    active = new ArrayList<ItemStack>(2);
                }
                if (seenHosts.add(hostId)) {
                    active.add(stack);
                }
            }
        }

        IInventory baubles = BaublesCompat.getBaublesInventory(player);
        if (baubles != null) {
            int size = baubles.getSizeInventory();
            for (int i = 0; i < size; i++) {
                ItemStack stack = baubles.getStackInSlot(i);
                if (!isActivePlaybackEligible(stack)) {
                    continue;
                }
                UUID hostId = getBoundNodeUuid(stack);
                if (hostId == null) {
                    continue;
                }
                if (seenHosts == null) {
                    seenHosts = new HashSet<UUID>(4);
                    active = new ArrayList<ItemStack>(2);
                }
                if (seenHosts.add(hostId)) {
                    active.add(stack);
                }
            }
        }

        return (active != null) ? active : Collections.<ItemStack>emptyList();
    }

    /**
     * Local fast-path helper checking whether {@code player} currently carries an active, in-range
     * Portable Speaker paired to {@code hostUuid}.
     */
    public static boolean hasActivePortableSpeakerForHostInRange(EntityPlayer player, UUID hostUuid, double maxRange) {
        if (player == null || hostUuid == null) {
            return false;
        }
        List<ItemStack> active = findActivePortableSpeakers(player);
        for (int i = 0; i < active.size(); i++) {
            ItemStack stack = active.get(i);
            if (hostUuid.equals(getBoundNodeUuid(stack)) && isWithinWirelessRange(
                stack,
                player.dimension,
                player.posX,
                player.posY,
                player.posZ,
                maxRange)) {
                return true;
            }
        }
        return false;
    }

    private static NBTTagCompound getOrCreateTag(ItemStack stack) {
        if (!stack.hasTagCompound()) {
            stack.setTagCompound(new NBTTagCompound());
        }
        return stack.getTagCompound();
    }

    // -------------------------------------------------------------------------
    // Pairing (Sneak + Right-Click Block) & Power Toggle (Right-Click Air)
    // -------------------------------------------------------------------------

    @Override
    public boolean doesSneakBypassUse(World world, int x, int y, int z, EntityPlayer player) {
        return false;
    }

    @Override
    public boolean onItemUseFirst(ItemStack stack, EntityPlayer player, World world, int x, int y, int z, int side,
        float hitX, float hitY, float hitZ) {
        if (player == null || world == null || !player.isSneaking()) {
            return false;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (!ItemHeadphones.isPairableOcTarget(te)) {
            return false;
        }
        // CRITICAL (Forge 1.7.10): MUST return false on client (world.isRemote == true) so Forge
        // sends C08PacketPlayerBlockPlacement to the server!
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
        if (!ItemHeadphones.isPairableOcTarget(te)) {
            return false;
        }
        if (world.isRemote) {
            // Suppress air right-click power toggle on client after placement packet is dispatched.
            return true;
        }
        return pairWithTargetOnServer(stack, player, world, x, y, z, te);
    }

    private static boolean pairWithTargetOnServer(ItemStack stack, EntityPlayer player, World world, int x, int y,
        int z, TileEntity te) {
        SoundCardEnvironment soundCard = ItemHeadphones.findSoundCardForTileEntity(te);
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
        boolean nextPower = !isPowerOn(stack);
        setPowerOn(stack, nextPower);
        if (player.inventoryContainer != null) {
            player.inventoryContainer.detectAndSendChanges();
        }
        player.addChatMessage(
            new ChatComponentTranslation(
                nextPower ? "chat.ocriscv.portable_speaker.power_on" : "chat.ocriscv.portable_speaker.power_off"));
        return stack;
    }

    // -------------------------------------------------------------------------
    // Client Icon, Glint & Tooltip
    // -------------------------------------------------------------------------

    @Override
    @SideOnly(Side.CLIENT)
    public void registerIcons(net.minecraft.client.renderer.texture.IIconRegister reg) {
        iconOff = reg.registerIcon("ocriscv:" + REGISTRY_NAME);
        iconOn = reg.registerIcon("ocriscv:" + REGISTRY_NAME + "_on");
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
    @SideOnly(Side.CLIENT)
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
        boolean power = isPowerOn(stack);
        String powerStr = power ? (EnumChatFormatting.GREEN + StatCollector.translateToLocal("tooltip.ocriscv.audio.on"))
            : (EnumChatFormatting.RED + StatCollector.translateToLocal("tooltip.ocriscv.audio.off"));
        tooltip.add(
            EnumChatFormatting.GRAY + StatCollector.translateToLocal("tooltip.ocriscv.audio.power") + ": " + powerStr);

        if (isPaired(stack)) {
            String label = getBoundLabel(stack);
            tooltip.add(
                EnumChatFormatting.AQUA + StatCollector.translateToLocalFormatted(
                    "tooltip.ocriscv.audio.paired_to",
                    label.isEmpty() ? getBoundNodeUuid(stack).toString()
                        .substring(0, 8) : label));
        } else {
            tooltip.add(EnumChatFormatting.YELLOW + StatCollector.translateToLocal("tooltip.ocriscv.audio.unpaired"));
        }

        int maxRange = OcRiscVConfig.getAudioHeadphoneRangeClamped();
        tooltip.add(
            EnumChatFormatting.GRAY + StatCollector.translateToLocalFormatted(
                "tooltip.ocriscv.audio.range",
                Integer.valueOf(maxRange)));

        tooltip.add(
            EnumChatFormatting.GRAY + StatCollector.translateToLocalFormatted(
                "tooltip.ocriscv.portable_speaker.audible_range",
                Integer.valueOf((int) PORTABLE_SPEAKER_HEAR_RANGE)));

        String hintKey = "tooltip.ocriscv.portable_speaker.hint";
        if (StatCollector.canTranslate(hintKey)) {
            tooltip.add(EnumChatFormatting.GRAY + StatCollector.translateToLocal(hintKey));
        }
    }
}
