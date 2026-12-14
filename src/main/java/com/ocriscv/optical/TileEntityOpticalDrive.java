package com.ocriscv.optical;

import java.io.File;

import net.minecraft.block.Block;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.ISidedInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.network.play.server.S35PacketUpdateTileEntity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import li.cil.oc.api.FileSystem;
import li.cil.oc.api.Network;
import li.cil.oc.api.detail.Builder;
import li.cil.oc.api.fs.Label;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.ManagedEnvironment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.Visibility;

/**
 * TileEntity for {@link BlockOpticalDrive}.
 *
 * <p>
 * Strictly read-only optical disc reader: exposes the OpenComputers {@code optical_drive} component for media
 * inspection and ejection, and dynamically mounts the inserted disc via
 * {@link ItemOpticalDisc#createReadOnlyFileSystem(ItemStack, Runnable)} as a read-only network-visible
 * {@code filesystem} component so RISC-V BIOS and OS kernels can boot and read from optical discs. Burning, erasing,
 * finalizing, and relabeling require an {@link BlockOpticalBurner}.
 */
public class TileEntityOpticalDrive extends TileEntity implements Environment, ISidedInventory {

    private static final int[] ACCESSIBLE_SLOTS = new int[] { 0 };
    private static final String NBT_DISC = "disc";
    private static final String NBT_NODE = "oc:node";
    private static final String NBT_DISC_NODE = "oc:discNode";
    private static final String NBT_LOADED = "loaded";
    private static final String READ_ONLY_ERROR = "optical drive is read-only; use an Optical Burner";

    private final Component driveNode;
    private boolean addedToNetwork;
    private ItemStack discStack;
    private boolean clientLoaded;
    private long externalChangeGen;
    private li.cil.oc.api.fs.FileSystem discFs;
    private ManagedEnvironment discEnv;
    private NBTTagCompound pendingDiscNodeNbt;

    public TileEntityOpticalDrive() {
        Builder.NodeBuilder builder = Network.newNode(this, Visibility.Network);
        if (builder != null) {
            driveNode = builder.withComponent("optical_drive")
                .create();
        } else {
            driveNode = null;
        }
    }

    @Override
    public boolean shouldRefresh(Block oldBlock, Block newBlock, int oldMeta, int newMeta, World world, int x, int y,
        int z) {
        return oldBlock != newBlock;
    }

    public boolean isLoaded() {
        if (worldObj != null && worldObj.isRemote) {
            return clientLoaded;
        }
        return discStack != null;
    }

    public long getExternalChangeGen() {
        return externalChangeGen;
    }

    /**
     * Returns the resolved server or Linux-burned {@code .iso} {@link File} for the currently inserted disc,
     * or {@code null} if empty or not backed by an ISO image.
     */
    public File getInsertedIsoFile() {
        if (discStack == null) {
            return null;
        }
        return ItemOpticalDisc.resolveIsoFile(discStack);
    }

    /**
     * Removes and returns the inserted disc, unmounting its OpenComputers filesystem component.
     */
    public ItemStack removeDisc() {
        if (discStack == null) {
            return null;
        }
        unmountDisc();
        ItemStack removed = discStack;
        discStack = null;
        clientLoaded = false;
        pendingDiscNodeNbt = null;
        externalChangeGen++;
        onDiscStateChanged();
        return removed;
    }

    /**
     * Spawns an ejected disc entity in front of the drive's facing direction.
     */
    public void spawnDiscInFront(ItemStack stack) {
        if (stack == null || worldObj == null || worldObj.isRemote) {
            return;
        }
        int facing = worldObj.getBlockMetadata(xCoord, yCoord, zCoord) & BlockOpticalDrive.FACING_MASK;
        int dx = 0;
        int dz = 0;
        if (facing == 2) {
            dz = -1;
        } else if (facing == 3) {
            dz = 1;
        } else if (facing == 4) {
            dx = -1;
        } else if (facing == 5) {
            dx = 1;
        } else {
            dz = 1;
        }
        double spawnX = xCoord + 0.5D + dx * 0.65D;
        double spawnY = yCoord + 0.35D;
        double spawnZ = zCoord + 0.5D + dz * 0.65D;
        EntityItem entity = new EntityItem(worldObj, spawnX, spawnY, spawnZ, stack);
        entity.motionX = dx * 0.12D;
        entity.motionY = 0.1D;
        entity.motionZ = dz * 0.12D;
        entity.delayBeforeCanPickup = 10;
        worldObj.spawnEntityInWorld(entity);
    }

    // -------------------------------------------------------------------------
    // TileEntity & OpenComputers network lifecycle
    // -------------------------------------------------------------------------

    @Override
    public void updateEntity() {
        if (worldObj == null || worldObj.isRemote) {
            return;
        }
        if (!addedToNetwork) {
            addedToNetwork = true;
            Network.joinOrCreateNetwork(this);
        }
        if (discStack != null && discEnv == null && driveNode != null && driveNode.network() != null) {
            mountDisc();
        }
        if (discEnv != null && discEnv.canUpdate()) {
            discEnv.update();
        }
    }

    @Override
    public void onChunkUnload() {
        super.onChunkUnload();
        teardownNetwork();
    }

    @Override
    public void invalidate() {
        super.invalidate();
        teardownNetwork();
    }

    private void teardownNetwork() {
        unmountDisc();
        if (driveNode != null) {
            driveNode.remove();
        }
        addedToNetwork = false;
    }

    @Override
    public Node node() {
        return driveNode;
    }

    @Override
    public void onConnect(Node node) {
        if (node == driveNode && worldObj != null && !worldObj.isRemote && discStack != null && discEnv == null) {
            mountDisc();
        }
    }

    @Override
    public void onDisconnect(Node node) {
        if (node == driveNode) {
            unmountDisc();
        }
    }

    @Override
    public void onMessage(Message message) {
        // No custom messages handled.
    }

    private void mountDisc() {
        if (worldObj == null || worldObj.isRemote) {
            return;
        }
        if (discStack == null || !ItemOpticalDisc.isDisc(discStack)) {
            return;
        }
        if (driveNode == null || driveNode.network() == null) {
            return;
        }
        if (discEnv != null) {
            return;
        }

        final ItemStack mountedStack = discStack;
        Runnable onDirty = new Runnable() {

            @Override
            public void run() {
                markDirty();
            }
        };

        li.cil.oc.api.fs.FileSystem fs = ItemOpticalDisc.createReadOnlyFileSystem(mountedStack, onDirty);
        if (fs == null) {
            return;
        }

        Label discLabel = new Label() {

            @Override
            public String getLabel() {
                return ItemOpticalDisc.getLabel(mountedStack);
            }

            @Override
            public void setLabel(String value) {
                throw new IllegalArgumentException(READ_ONLY_ERROR);
            }

            @Override
            public void load(NBTTagCompound nbt) {
                // Label is persisted on the disc ItemStack NBT.
            }

            @Override
            public void save(NBTTagCompound nbt) {
                // Label is persisted on the disc ItemStack NBT.
            }
        };

        discEnv = FileSystem.asManagedEnvironment(fs, discLabel, null, null, 2);
        if (discEnv == null) {
            fs.close();
            return;
        }
        discFs = fs;

        Node envNode = discEnv.node();
        if (envNode != null) {
            if (pendingDiscNodeNbt != null) {
                envNode.load(pendingDiscNodeNbt);
                pendingDiscNodeNbt = null;
            }
            if (envNode instanceof Component) {
                ((Component) envNode).setVisibility(Visibility.Network);
            }
            driveNode.connect(envNode);
        }
    }

    private void unmountDisc() {
        if (discFs != null) {
            discFs.close();
            discFs = null;
        }
        if (discEnv != null) {
            Node envNode = discEnv.node();
            if (envNode != null) {
                if (driveNode != null && driveNode.network() != null && envNode.network() != null) {
                    driveNode.disconnect(envNode);
                }
                envNode.remove();
            }
            discEnv = null;
        }
    }

    private void onDiscStateChanged() {
        if (worldObj == null || worldObj.isRemote) {
            return;
        }
        int meta = worldObj.getBlockMetadata(xCoord, yCoord, zCoord);
        int newMeta = discStack != null ? (meta | BlockOpticalDrive.LOADED_BIT)
            : (meta & BlockOpticalDrive.FACING_MASK);
        if (newMeta != meta) {
            worldObj.setBlockMetadataWithNotify(xCoord, yCoord, zCoord, newMeta, 3);
        }
        markDirty();
        worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
        Block block = getBlockType();
        if (block != null) {
            worldObj.func_147453_f(xCoord, yCoord, zCoord, block);
        }
    }

    // -------------------------------------------------------------------------
    // NBT & client synchronization
    // -------------------------------------------------------------------------

    @Override
    public void readFromNBT(NBTTagCompound nbt) {
        super.readFromNBT(nbt);
        if (nbt.hasKey(NBT_DISC, 10)) {
            discStack = ItemStack.loadItemStackFromNBT(nbt.getCompoundTag(NBT_DISC));
        } else {
            discStack = null;
        }
        clientLoaded = discStack != null;
        if (driveNode != null && driveNode.host() == this && nbt.hasKey(NBT_NODE, 10)) {
            driveNode.load(nbt.getCompoundTag(NBT_NODE));
        }
        if (nbt.hasKey(NBT_DISC_NODE, 10)) {
            pendingDiscNodeNbt = (NBTTagCompound) nbt.getCompoundTag(NBT_DISC_NODE)
                .copy();
        } else {
            pendingDiscNodeNbt = null;
        }
    }

    @Override
    public void writeToNBT(NBTTagCompound nbt) {
        super.writeToNBT(nbt);
        if (discStack != null) {
            NBTTagCompound discTag = new NBTTagCompound();
            discStack.writeToNBT(discTag);
            nbt.setTag(NBT_DISC, discTag);
        }
        if (driveNode != null && driveNode.host() == this) {
            NBTTagCompound nodeTag = new NBTTagCompound();
            driveNode.save(nodeTag);
            nbt.setTag(NBT_NODE, nodeTag);
        }
        if (discEnv != null && discEnv.node() != null) {
            NBTTagCompound discNodeTag = new NBTTagCompound();
            discEnv.node()
                .save(discNodeTag);
            nbt.setTag(NBT_DISC_NODE, discNodeTag);
        } else if (pendingDiscNodeNbt != null) {
            nbt.setTag(NBT_DISC_NODE, pendingDiscNodeNbt.copy());
        }
    }

    @Override
    public Packet getDescriptionPacket() {
        NBTTagCompound tag = new NBTTagCompound();
        tag.setBoolean(NBT_LOADED, discStack != null);
        return new S35PacketUpdateTileEntity(xCoord, yCoord, zCoord, 1, tag);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void onDataPacket(NetworkManager net, S35PacketUpdateTileEntity pkt) {
        NBTTagCompound tag = pkt.func_148857_g();
        boolean newLoaded = tag.getBoolean(NBT_LOADED);
        if (clientLoaded != newLoaded) {
            clientLoaded = newLoaded;
            if (worldObj != null) {
                worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
            }
        }
    }

    // -------------------------------------------------------------------------
    // OpenComputers component callbacks (strictly read-only drive)
    // -------------------------------------------------------------------------

    @Callback(direct = true, doc = "function():boolean -- Returns whether the optical drive is empty.")
    public Object[] isEmpty(Context context, Arguments args) {
        return new Object[] { Boolean.valueOf(discStack == null) };
    }

    @Callback(
        direct = true,
        doc = "function():string -- Returns the media type (e.g. 'cdrom', 'cdr', 'dvdrw', 'evdr') of the inserted disc, or nil if empty.")
    public Object[] getMediaType(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { null };
        }
        DiscMediaType type = ItemOpticalDisc.getMediaType(discStack);
        return new Object[] { type != null ? type.getId() : null };
    }

    @Callback(direct = true, doc = "function():string -- Returns the label of the inserted disc, or nil if empty.")
    public Object[] getLabel(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { null };
        }
        return new Object[] { ItemOpticalDisc.getLabel(discStack) };
    }

    @Callback(
        direct = true,
        doc = "function():string -- Returns the burned server ISO filename on the inserted disc, or nil if none.")
    public Object[] getIsoName(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { null };
        }
        String isoName = ItemOpticalDisc.getIsoName(discStack);
        return new Object[] { (isoName != null && !isoName.isEmpty()) ? isoName : null };
    }

    @Callback(
        direct = true,
        doc = "function():boolean -- Always returns true; the Optical Drive is strictly read-only.")
    public Object[] isReadOnly(Context context, Arguments args) {
        return new Object[] { Boolean.TRUE };
    }

    @Callback(direct = true, doc = "function():boolean -- Returns whether the inserted disc has been finalized.")
    public Object[] isFinalized(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { Boolean.FALSE };
        }
        return new Object[] { Boolean.valueOf(ItemOpticalDisc.isFinalized(discStack)) };
    }

    @Callback(direct = true, doc = "function():number -- Returns the total capacity of the inserted disc in bytes.")
    public Object[] getCapacity(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { Long.valueOf(0L) };
        }
        return new Object[] { Long.valueOf(ItemOpticalDisc.getCapacity(discStack)) };
    }

    @Callback(direct = true, doc = "function():number -- Returns the used space on the inserted disc in bytes.")
    public Object[] getUsed(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { Long.valueOf(0L) };
        }
        return new Object[] { Long.valueOf(ItemOpticalDisc.getUsedBytes(discStack)) };
    }

    @Callback(
        direct = true,
        doc = "function():string -- Returns the component address of the mounted read-only disc filesystem, or nil if none.")
    public Object[] getFilesystemAddress(Context context, Arguments args) {
        if (discEnv != null && discEnv.node() != null) {
            return new Object[] { discEnv.node()
                .address() };
        }
        return new Object[] { null };
    }

    @Callback(
        direct = false,
        doc = "function(label:string):boolean, string -- Unsupported on read-only Optical Drive; use an Optical Burner.")
    public Object[] setLabel(Context context, Arguments args) {
        return new Object[] { Boolean.FALSE, READ_ONLY_ERROR };
    }

    @Callback(
        direct = false,
        doc = "function(path:string, data:string):boolean, string -- Unsupported on read-only Optical Drive; use an Optical Burner.")
    public Object[] burnFile(Context context, Arguments args) {
        return new Object[] { Boolean.FALSE, READ_ONLY_ERROR };
    }

    @Callback(
        direct = false,
        doc = "function():boolean, string -- Unsupported on read-only Optical Drive; use an Optical Burner.")
    public Object[] erase(Context context, Arguments args) {
        return new Object[] { Boolean.FALSE, READ_ONLY_ERROR };
    }

    @Callback(
        direct = false,
        doc = "function():boolean, string -- Unsupported on read-only Optical Drive; use an Optical Burner.")
    public Object[] finalizeDisc(Context context, Arguments args) {
        return new Object[] { Boolean.FALSE, READ_ONLY_ERROR };
    }

    @Callback(
        direct = false,
        doc = "function():boolean -- Ejects the inserted disc into the world in front of the drive.")
    public Object[] eject(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { Boolean.FALSE };
        }
        ItemStack ejected = removeDisc();
        if (ejected != null) {
            spawnDiscInFront(ejected);
            if (worldObj != null) {
                worldObj.playSoundEffect(xCoord + 0.5D, yCoord + 0.5D, zCoord + 0.5D, "random.click", 0.6F, 0.85F);
            }
            return new Object[] { Boolean.TRUE };
        }
        return new Object[] { Boolean.FALSE };
    }

    // -------------------------------------------------------------------------
    // ISidedInventory / IInventory
    // -------------------------------------------------------------------------

    @Override
    public int getSizeInventory() {
        return 1;
    }

    @Override
    public ItemStack getStackInSlot(int slot) {
        return slot == 0 ? discStack : null;
    }

    @Override
    public ItemStack decrStackSize(int slot, int count) {
        if (slot != 0 || discStack == null || count <= 0) {
            return null;
        }
        return removeDisc();
    }

    @Override
    public ItemStack getStackInSlotOnClosing(int slot) {
        if (slot != 0) {
            return null;
        }
        return removeDisc();
    }

    @Override
    public void setInventorySlotContents(int slot, ItemStack stack) {
        if (slot != 0) {
            return;
        }
        if (stack != null && !ItemOpticalDisc.isDisc(stack)) {
            return;
        }
        unmountDisc();
        pendingDiscNodeNbt = null;
        if (stack != null) {
            discStack = stack.copy();
            discStack.stackSize = 1;
        } else {
            discStack = null;
        }
        clientLoaded = discStack != null;
        externalChangeGen++;
        if (worldObj != null && !worldObj.isRemote
            && discStack != null
            && driveNode != null
            && driveNode.network() != null) {
            mountDisc();
        }
        onDiscStateChanged();
    }

    @Override
    public String getInventoryName() {
        return "container.ocriscv.optical_drive";
    }

    @Override
    public boolean hasCustomInventoryName() {
        return false;
    }

    @Override
    public int getInventoryStackLimit() {
        return 1;
    }

    @Override
    public boolean isUseableByPlayer(EntityPlayer player) {
        if (worldObj == null || worldObj.getTileEntity(xCoord, yCoord, zCoord) != this) {
            return false;
        }
        return player.getDistanceSq(xCoord + 0.5D, yCoord + 0.5D, zCoord + 0.5D) <= 64.0D;
    }

    @Override
    public void openInventory() {
        // No GUI container.
    }

    @Override
    public void closeInventory() {
        // No GUI container.
    }

    @Override
    public boolean isItemValidForSlot(int slot, ItemStack stack) {
        return slot == 0 && stack != null && ItemOpticalDisc.isDisc(stack);
    }

    @Override
    public int[] getAccessibleSlotsFromSide(int side) {
        return ACCESSIBLE_SLOTS;
    }

    @Override
    public boolean canInsertItem(int slot, ItemStack stack, int side) {
        return slot == 0 && discStack == null && stack != null && ItemOpticalDisc.isDisc(stack);
    }

    @Override
    public boolean canExtractItem(int slot, ItemStack stack, int side) {
        return slot == 0 && discStack != null;
    }
}
