package com.ocriscv.terminal;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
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
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.optical.OcRiscVCreativeTab;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import li.cil.oc.api.internal.Rack;
import li.cil.oc.api.network.Node;

/**
 * Handheld Wireless Tier 4 TrueColor Smart Terminal ({@code ocriscv:smart_terminal}).
 *
 * <p>
 * Supports two seamless binding paths:
 * <ol>
 * <li><b>OpenComputers Server Rack ({@link SmartTerminalServer}):</b> Right-Click (or
 * Shift+Right-Click) a mounted Smart Terminal Server in a Rack -&gt;
 * {@link SmartTerminalServer#onActivate} binds this terminal with a FIFO-tracked key.</li>
 * <li><b>Direct Physical {@link TileEntityScreenT4}:</b> Shift+Right-Click any block of a Tier 4
 * TrueColor Screen -&gt; binds directly to that screen's master origin block.</li>
 * </ol>
 * Right-Click in air while paired and within wireless range to open a live full-color T4 terminal
 * GUI ({@code GuiSmartTerminal}) with H.264/Stream V3 streaming, singleplayer zero-copy swapchain,
 * keyboard, mouse, clipboard paste, and VM input capture.
 *
 * <p>
 * Strictly dedicated-server safe (client icons isolated behind {@code @SideOnly(Side.CLIENT)}).
 */
public class ItemSmartTerminal extends Item {

    public static final String REGISTRY_NAME = "smart_terminal";

    public static final byte BIND_MODE_NONE = 0;
    public static final byte BIND_MODE_RACK_SERVER = 1;
    public static final byte BIND_MODE_PHYSICAL_T4 = 2;

    public static final String NBT_BIND_MODE = "stBindMode";
    public static final String NBT_SERVER_UUID = "stServerUuid";
    public static final String NBT_BINDING_KEY = "stBindingKey";
    public static final String NBT_BOUND_DIM = "stBoundDim";
    public static final String NBT_BOUND_X = "stBoundX";
    public static final String NBT_BOUND_Y = "stBoundY";
    public static final String NBT_BOUND_Z = "stBoundZ";
    public static final String NBT_BOUND_LABEL = "stBoundLabel";

    @SideOnly(Side.CLIENT)
    private IIcon iconOff;

    @SideOnly(Side.CLIENT)
    private IIcon iconOn;

    public ItemSmartTerminal() {
        setMaxStackSize(1);
        setMaxDamage(0);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setUnlocalizedName("ocriscv." + REGISTRY_NAME);
        setTextureName("ocriscv:smart_terminal_off");
    }

    // -------------------------------------------------------------------------
    // Authoritative Static NBT Accessors
    // -------------------------------------------------------------------------

    public static boolean isSmartTerminal(ItemStack stack) {
        return stack != null && stack.getItem() instanceof ItemSmartTerminal;
    }

    public static byte getBindMode(ItemStack stack) {
        if (!isSmartTerminal(stack) || !stack.hasTagCompound()) {
            return BIND_MODE_NONE;
        }
        return stack.getTagCompound()
            .getByte(NBT_BIND_MODE);
    }

    public static UUID getTargetUuid(ItemStack stack) {
        if (!isSmartTerminal(stack) || !stack.hasTagCompound()) {
            return null;
        }
        String raw = stack.getTagCompound()
            .getString(NBT_SERVER_UUID);
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    public static String getBindingKey(ItemStack stack) {
        if (!isSmartTerminal(stack) || !stack.hasTagCompound()) {
            return "";
        }
        String key = stack.getTagCompound()
            .getString(NBT_BINDING_KEY);
        return (key != null) ? key : "";
    }

    public static int getBoundDim(ItemStack stack) {
        return (isSmartTerminal(stack) && stack.hasTagCompound()) ? stack.getTagCompound()
            .getInteger(NBT_BOUND_DIM) : 0;
    }

    public static int getBoundX(ItemStack stack) {
        return (isSmartTerminal(stack) && stack.hasTagCompound()) ? stack.getTagCompound()
            .getInteger(NBT_BOUND_X) : 0;
    }

    public static int getBoundY(ItemStack stack) {
        return (isSmartTerminal(stack) && stack.hasTagCompound()) ? stack.getTagCompound()
            .getInteger(NBT_BOUND_Y) : 0;
    }

    public static int getBoundZ(ItemStack stack) {
        return (isSmartTerminal(stack) && stack.hasTagCompound()) ? stack.getTagCompound()
            .getInteger(NBT_BOUND_Z) : 0;
    }

    public static String getBoundLabel(ItemStack stack) {
        if (!isSmartTerminal(stack) || !stack.hasTagCompound()) {
            return "";
        }
        String lbl = stack.getTagCompound()
            .getString(NBT_BOUND_LABEL);
        return (lbl != null) ? lbl : "";
    }

    public static boolean isPaired(ItemStack stack) {
        byte mode = getBindMode(stack);
        if (mode == BIND_MODE_RACK_SERVER) {
            return getTargetUuid(stack) != null && !getBindingKey(stack).isEmpty();
        }
        if (mode == BIND_MODE_PHYSICAL_T4) {
            return getTargetUuid(stack) != null;
        }
        return false;
    }

    public static void bindToRackServer(ItemStack stack, UUID serverUuid, String bindingKey, int dim, int x, int y,
        int z, String label) {
        if (!isSmartTerminal(stack) || serverUuid == null || bindingKey == null || bindingKey.isEmpty()) {
            return;
        }
        NBTTagCompound tag = getOrCreateTag(stack);
        tag.setByte(NBT_BIND_MODE, BIND_MODE_RACK_SERVER);
        tag.setString(NBT_SERVER_UUID, serverUuid.toString());
        tag.setString(NBT_BINDING_KEY, bindingKey);
        tag.setInteger(NBT_BOUND_DIM, dim);
        tag.setInteger(NBT_BOUND_X, x);
        tag.setInteger(NBT_BOUND_Y, y);
        tag.setInteger(NBT_BOUND_Z, z);
        tag.setString(NBT_BOUND_LABEL, (label != null) ? label : "");
    }

    public static void bindToPhysicalScreenT4(ItemStack stack, UUID screenUuid, int dim, int x, int y, int z,
        String label) {
        if (!isSmartTerminal(stack) || screenUuid == null) {
            return;
        }
        NBTTagCompound tag = getOrCreateTag(stack);
        tag.setByte(NBT_BIND_MODE, BIND_MODE_PHYSICAL_T4);
        tag.setString(NBT_SERVER_UUID, screenUuid.toString());
        tag.removeTag(NBT_BINDING_KEY);
        tag.setInteger(NBT_BOUND_DIM, dim);
        tag.setInteger(NBT_BOUND_X, x);
        tag.setInteger(NBT_BOUND_Y, y);
        tag.setInteger(NBT_BOUND_Z, z);
        tag.setString(NBT_BOUND_LABEL, (label != null) ? label : "");
    }

    public static UUID computePhysicalScreenUuid(TileEntityScreenT4 origin, int dim) {
        if (origin != null) {
            Node n = origin.node();
            if (n != null && n.address() != null && !n.address()
                .isEmpty()) {
                try {
                    return UUID.fromString(n.address());
                } catch (IllegalArgumentException ignored) {
                    return UUID.nameUUIDFromBytes(("t4node:" + n.address()).getBytes(StandardCharsets.UTF_8));
                }
            }
            return UUID.nameUUIDFromBytes(
                ("t4:" + dim + ":" + origin.xCoord + ":" + origin.yCoord + ":" + origin.zCoord)
                    .getBytes(StandardCharsets.UTF_8));
        }
        return UUID.randomUUID();
    }

    private static NBTTagCompound getOrCreateTag(ItemStack stack) {
        if (!stack.hasTagCompound()) {
            stack.setTagCompound(new NBTTagCompound());
        }
        return stack.getTagCompound();
    }

    // -------------------------------------------------------------------------
    // Interactions: Rack Server Pairing, Direct T4 Pairing & Air Open
    // -------------------------------------------------------------------------

    @Override
    public boolean doesSneakBypassUse(World world, int x, int y, int z, EntityPlayer player) {
        // Allow both normal Right-Click and Shift+Right-Click on OC Server Racks to dispatch cleanly
        // into Rack.onBlockActivated -> SmartTerminalServer.onActivate, while Shift+Right-Click on
        // BlockScreenT4 bypasses BlockScreenT4.onBlockActivated so onItemUseFirst binds directly.
        if (world != null && world.blockExists(x, y, z)) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof Rack) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean onItemUseFirst(ItemStack stack, EntityPlayer player, World world, int x, int y, int z, int side,
        float hitX, float hitY, float hitZ) {
        if (player == null || world == null) {
            return false;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        // Never intercept clicks on OpenComputers Server Racks so Rack.onBlockActivated dispatches
        // straight to SmartTerminalServer.onActivate(...) on both client and server!
        if (te instanceof Rack) {
            return false;
        }
        if (!player.isSneaking() || !(te instanceof TileEntityScreenT4)) {
            return false;
        }
        // CRITICAL (Forge 1.7.10 PlayerControllerMP): onItemUseFirst MUST return false on the
        // client (world.isRemote == true), otherwise Forge cancels C08PacketPlayerBlockPlacement
        // and Shift+Right-Click NEVER reaches the server!
        if (world.isRemote) {
            return false;
        }
        return bindToPhysicalScreenOnServer(stack, player, world, (TileEntityScreenT4) te);
    }

    @Override
    public boolean onItemUse(ItemStack stack, EntityPlayer player, World world, int x, int y, int z, int side,
        float hitX, float hitY, float hitZ) {
        if (player == null || world == null || !player.isSneaking()) {
            return false;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (!(te instanceof TileEntityScreenT4)) {
            return false;
        }
        if (world.isRemote) {
            // Packet already reached server because onItemUseFirst returned false; return true so
            // hand swings cleanly and client does NOT also trigger air onItemRightClick.
            return true;
        }
        return bindToPhysicalScreenOnServer(stack, player, world, (TileEntityScreenT4) te);
    }

    private static boolean bindToPhysicalScreenOnServer(ItemStack stack, EntityPlayer player, World world,
        TileEntityScreenT4 clickedScreen) {
        TileEntityScreenT4 origin = clickedScreen.getOrigin();
        if (origin == null || origin.isUnloadedOrInvalid()) {
            return false;
        }
        int dim = (world.provider != null) ? world.provider.dimensionId : 0;
        UUID screenUuid = computePhysicalScreenUuid(origin, dim);
        String label = "T4 (" + origin.xCoord + ", " + origin.yCoord + ", " + origin.zCoord + ")";
        bindToPhysicalScreenT4(stack, screenUuid, dim, origin.xCoord, origin.yCoord, origin.zCoord, label);
        if (player.inventory != null) {
            player.inventory.markDirty();
        }
        if (player.inventoryContainer != null) {
            player.inventoryContainer.detectAndSendChanges();
        }
        world.playSoundAtEntity(player, "random.orb", 0.5F, 1.35F);
        try {
            player.addChatMessage(new ChatComponentTranslation("chat.ocriscv.smart_terminal.paired", label));
        } catch (Throwable ignored) {
            // Headless unit-test fake player safety.
        }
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
        if (player instanceof EntityPlayerMP) {
            SmartTerminalManager.tryOpenSession((EntityPlayerMP) player, stack);
        }
        return stack;
    }

    // -------------------------------------------------------------------------
    // Client Icons & Tooltips
    // -------------------------------------------------------------------------

    @Override
    @SideOnly(Side.CLIENT)
    public void registerIcons(net.minecraft.client.renderer.texture.IIconRegister reg) {
        iconOff = reg.registerIcon("ocriscv:smart_terminal_off");
        iconOn = reg.registerIcon("ocriscv:smart_terminal_on");
        itemIcon = iconOff;
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIconIndex(ItemStack stack) {
        return isPaired(stack) ? iconOn : iconOff;
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIcon(ItemStack stack, int pass) {
        return getIconIndex(stack);
    }

    @Override
    @SideOnly(Side.CLIENT)
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
        if (isPaired(stack)) {
            byte mode = getBindMode(stack);
            String label = getBoundLabel(stack);
            if (label.isEmpty()) {
                label = "(" + getBoundX(stack) + ", " + getBoundY(stack) + ", " + getBoundZ(stack) + ")";
            }
            String modeKey = (mode == BIND_MODE_RACK_SERVER) ? "tooltip.ocriscv.smart_terminal.mode_rack"
                : "tooltip.ocriscv.smart_terminal.mode_screen";
            tooltip.add(
                EnumChatFormatting.GREEN + StatCollector.translateToLocalFormatted(
                    "tooltip.ocriscv.smart_terminal.paired_to",
                    StatCollector.translateToLocal(modeKey),
                    label));
        } else {
            tooltip.add(
                EnumChatFormatting.YELLOW + StatCollector.translateToLocal("tooltip.ocriscv.smart_terminal.unpaired"));
        }

        tooltip.add(
            EnumChatFormatting.AQUA + StatCollector.translateToLocalFormatted(
                "tooltip.ocriscv.smart_terminal.range",
                Integer.valueOf(OcRiscVConfig.getSmartTerminalRangeClamped())));

        String hintKey = "tooltip.ocriscv.smart_terminal.hint";
        if (StatCollector.canTranslate(hintKey)) {
            tooltip.add(EnumChatFormatting.GRAY + StatCollector.translateToLocal(hintKey));
        }
    }
}
