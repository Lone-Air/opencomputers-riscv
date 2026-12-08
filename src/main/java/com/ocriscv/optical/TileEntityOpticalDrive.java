package com.ocriscv.optical;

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
 * Exposes the OpenComputers {@code optical_drive} component for media inspection, burning, erasing,
 * finalizing, and ejecting, and dynamically mounts the inserted disc's {@link li.cil.oc.api.fs.FileSystem}
 * as a network-visible {@code filesystem} component so RISC-V BIOS and OS kernels can boot and read
 * directly from optical discs.
 */
public class TileEntityOpticalDrive extends TileEntity implements Environment, ISidedInventory {

    private static final int[] ACCESSIBLE_SLOTS = new int[] { 0 };
    private static final String NBT_DISC = "disc";
    private static final String NBT_NODE = "oc:node";
    private static final String NBT_DISC_NODE = "oc:discNode";
    private static final String NBT_LOADED = "loaded";

    private final Component driveNode;
    private boolean addedToNetwork;
    private ItemStack discStack;
    private boolean clientLoaded;
    private ManagedEnvironment discEnv;
    private OpticalDiscArchive discArchive;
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

    /**
     * Removes and returns the inserted disc, flushing any buffered archive changes and unmounting
     * its OpenComputers filesystem component.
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

        li.cil.oc.api.fs.FileSystem fs;
        if (discArchive != null) {
            fs = discArchive;
        } else {
            fs = ItemOpticalDisc.createFileSystem(mountedStack, onDirty);
            if (fs instanceof OpticalDiscArchive) {
                discArchive = (OpticalDiscArchive) fs;
            } else {
                discArchive = null;
            }
        }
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
                if (ItemOpticalDisc.isReadOnly(mountedStack)) {
                    throw new IllegalArgumentException("label is read only");
                }
                ItemOpticalDisc.setLabel(mountedStack, value);
                markDirty();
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
            if (discArchive != null) {
                discArchive.close();
                discArchive = null;
            }
            return;
        }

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
        if (discArchive != null) {
            discArchive.flushToStack();
            discArchive.close();
            discArchive = null;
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
        if (discArchive != null) {
            discArchive.flushToStack();
        }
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
    // OpenComputers component callbacks
    // -------------------------------------------------------------------------

    @Callback(direct = true, doc = "function():boolean -- Returns whether the optical drive is empty.")
    public Object[] isEmpty(Context context, Arguments args) {
        return new Object[] { discStack == null };
    }

    @Callback(
        direct = true,
        doc = "function():string -- Returns the media type ('cdrom', 'cdr', 'cdrw') of the inserted disc, or nil if empty.")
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
        direct = false,
        doc = "function(label:string):string -- Sets the label of a writable optical disc and returns the new label.")
    public Object[] setLabel(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { null, "no disc inserted" };
        }
        if (ItemOpticalDisc.isReadOnly(discStack)) {
            return new Object[] { null, "disc is read-only" };
        }
        String label = args.checkString(0);
        ItemOpticalDisc.setLabel(discStack, label);
        markDirty();
        return new Object[] { ItemOpticalDisc.getLabel(discStack) };
    }

    @Callback(direct = true, doc = "function():boolean -- Returns whether the inserted disc is read-only.")
    public Object[] isReadOnly(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { true };
        }
        return new Object[] { ItemOpticalDisc.isReadOnly(discStack) };
    }

    @Callback(direct = true, doc = "function():boolean -- Returns whether the inserted disc has been finalized.")
    public Object[] isFinalized(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { false };
        }
        return new Object[] { ItemOpticalDisc.isFinalized(discStack) };
    }

    @Callback(direct = true, doc = "function():number -- Returns the total capacity of the inserted disc in bytes.")
    public Object[] getCapacity(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { 0L };
        }
        if (discArchive != null) {
            return new Object[] { discArchive.spaceTotal() };
        }
        return new Object[] { ItemOpticalDisc.getCapacity(discStack) };
    }

    @Callback(direct = true, doc = "function():number -- Returns the used space on the inserted disc in bytes.")
    public Object[] getUsed(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { 0L };
        }
        if (discArchive != null) {
            return new Object[] { discArchive.spaceUsed() };
        }
        return new Object[] { ItemOpticalDisc.getUsedBytes(discStack) };
    }

    @Callback(
        direct = true,
        doc = "function():string -- Returns the component address of the mounted disc filesystem, or nil if none.")
    public Object[] getFilesystemAddress(Context context, Arguments args) {
        if (discEnv != null && discEnv.node() != null) {
            return new Object[] { discEnv.node()
                .address() };
        }
        return new Object[] { null };
    }

    private OpticalDiscArchive getOrOpenArchive() {
        if (discArchive != null) {
            return discArchive;
        }
        if (discStack == null || discEnv != null) {
            return null;
        }
        discArchive = ItemOpticalDisc.openArchive(discStack, new Runnable() {

            @Override
            public void run() {
                markDirty();
            }
        });
        return discArchive;
    }

    @Callback(
        direct = false,
        doc = "function(path:string, data:string):boolean[, string] -- Burns a file onto a writable CD-R or CD-RW disc.")
    public Object[] burnFile(Context context, Arguments args) {
        String path = args.checkString(0);
        byte[] data = args.checkByteArray(1);
        if (discStack == null) {
            return new Object[] { false, "no disc inserted" };
        }
        if (ItemOpticalDisc.isReadOnly(discStack)) {
            return new Object[] { false, "disc is read-only" };
        }
        OpticalDiscArchive archive = getOrOpenArchive();
        if (archive == null) {
            return new Object[] { false, "disc does not support burning" };
        }
        if (!archive.burnFile(path, data)) {
            return new Object[] { false, "burn failed (invalid path, read-only, or insufficient space)" };
        }
        markDirty();
        return new Object[] { true };
    }

    @Callback(direct = false, doc = "function():boolean[, string] -- Erases all files on an inserted CD-RW disc.")
    public Object[] erase(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { false, "no disc inserted" };
        }
        DiscMediaType type = ItemOpticalDisc.getMediaType(discStack);
        if (type == null || !type.isErasable()) {
            return new Object[] { false, "disc is not erasable (CD-RW required)" };
        }
        OpticalDiscArchive archive = getOrOpenArchive();
        if (archive == null) {
            return new Object[] { false, "disc archive unavailable" };
        }
        if (!archive.erase()) {
            return new Object[] { false, "erase failed" };
        }
        markDirty();
        return new Object[] { true };
    }

    @Callback(
        direct = false,
        doc = "function():boolean[, string] -- Finalizes a CD-R disc, locking it permanently read-only.")
    public Object[] finalizeDisc(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { false, "no disc inserted" };
        }
        DiscMediaType type = ItemOpticalDisc.getMediaType(discStack);
        if (type == null || !type.isFinalizable()) {
            return new Object[] { false, "disc is not finalizable (CD-R required)" };
        }
        if (ItemOpticalDisc.isFinalized(discStack)) {
            return new Object[] { false, "disc is already finalized" };
        }
        OpticalDiscArchive archive = getOrOpenArchive();
        if (archive == null) {
            return new Object[] { false, "disc archive unavailable" };
        }
        if (!archive.finalizeDisc()) {
            return new Object[] { false, "finalize failed" };
        }
        markDirty();
        return new Object[] { true };
    }

    @Callback(
        direct = false,
        doc = "function():boolean -- Ejects the inserted disc into the world in front of the drive.")
    public Object[] eject(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { false };
        }
        ItemStack ejected = removeDisc();
        if (ejected != null) {
            spawnDiscInFront(ejected);
            if (worldObj != null) {
                worldObj.playSoundEffect(xCoord + 0.5D, yCoord + 0.5D, zCoord + 0.5D, "random.click", 0.6F, 0.85F);
            }
            return new Object[] { true };
        }
        return new Object[] { false };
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
