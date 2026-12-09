package com.ocriscv.optical;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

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

import com.ocriscv.oc.RiscVArchitecture;

import li.cil.oc.api.FileSystem;
import li.cil.oc.api.Network;
import li.cil.oc.api.detail.Builder;
import li.cil.oc.api.fs.Label;
import li.cil.oc.api.machine.Architecture;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.ComponentConnector;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.ManagedEnvironment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.Visibility;

/**
 * TileEntity for {@link BlockOpticalBurner}.
 *
 * <p>
 * Connects to the OpenComputers network as both a {@code optical_burner} component and a powered energy connector
 * ({@value #ENERGY_CAPACITY} OC energy buffer). Mounts any inserted disc as a read-only {@code filesystem} component
 * while routing all burning, erasing, finalizing, and relabeling through powered operations:
 * <ul>
 * <li>Powered server {@code .iso} burning via GUI or {@code optical_burner.burnServerIso(name)}.</li>
 * <li>Powered custom content burning ({@code burnFile}, {@code appendFile}, {@code deleteFile}, {@code mkdir},
 * {@code setLabel}, {@code erase}, {@code finalizeDisc}) gated strictly to RISC-V CPU systems
 * ({@link RiscVArchitecture}).</li>
 * </ul>
 */
public class TileEntityOpticalBurner extends TileEntity implements Environment, ISidedInventory {

    public static final double ENERGY_CAPACITY = 4000.0D;
    public static final double ISO_BURN_START_COST = 200.0D;
    public static final double ISO_BURN_TICK_COST = 25.0D;
    public static final int ISO_BURN_TOTAL_TICKS = 40;

    private static final double COST_BURN_FILE_BASE = 10.0D;
    private static final double COST_APPEND_FILE_BASE = 5.0D;
    private static final double COST_BYTES_DIVISOR = 4096.0D;
    private static final double COST_DELETE_FILE = 5.0D;
    private static final double COST_MKDIR = 5.0D;
    private static final double COST_SET_LABEL = 5.0D;
    private static final double COST_ERASE = 100.0D;
    private static final double COST_FINALIZE = 50.0D;

    private static final int[] ACCESSIBLE_SLOTS = new int[] { 0 };
    private static final String NBT_DISC = "disc";
    private static final String NBT_NODE = "oc:node";
    private static final String NBT_DISC_NODE = "oc:discNode";
    private static final String NBT_BURN_REMAINING = "burnRemaining";
    private static final String NBT_BURN_TOTAL = "burnTotal";
    private static final String NBT_PENDING_ISO = "pendingIso";
    private static final String NBT_PENDING_ISO_SIZE = "pendingIsoSize";
    private static final String NBT_STATUS = "status";
    private static final String NBT_LOADED = "loaded";
    private static final String NBT_BURNING = "burning";

    private static final String RISCV_ONLY_ERROR = "custom disc burning requires a RISC-V CPU system";
    private static final String BURNER_LABEL_RO_ERROR = "use optical_burner.setLabel to change disc label";

    private final ComponentConnector burnerNode;
    private boolean addedToNetwork;
    private ItemStack discStack;
    private li.cil.oc.api.fs.FileSystem discFs;
    private ManagedEnvironment discEnv;
    private NBTTagCompound pendingDiscNodeNbt;

    private int burnTicksRemaining;
    private int burnTotalTicks;
    private String pendingIsoName;
    private long pendingIsoSize;
    private String lastStatus = "Ready";

    // Client-side synchronized state (description packet + container progress bars).
    private boolean clientLoaded;
    private boolean clientBurning;
    private int clientEnergyScaled;
    private int clientBurnProgress;
    private String clientStatus = "Ready";

    public TileEntityOpticalBurner() {
        Builder.NodeBuilder builder = Network.newNode(this, Visibility.Network);
        if (builder != null) {
            burnerNode = builder.withComponent("optical_burner")
                .withConnector(ENERGY_CAPACITY)
                .create();
        } else {
            burnerNode = null;
        }
    }

    @Override
    public boolean shouldRefresh(Block oldBlock, Block newBlock, int oldMeta, int newMeta, World world, int x, int y,
        int z) {
        return oldBlock != newBlock;
    }

    public boolean isLoaded() {
        if (worldObj != null && worldObj.isRemote) {
            return clientLoaded || discStack != null;
        }
        return discStack != null;
    }

    /**
     * Returns the resolved server {@code .iso} {@link File} for the currently inserted disc, or {@code null}
     * if empty or not backed by a server ISO image.
     */
    public File getInsertedIsoFile() {
        if (discStack == null) {
            return null;
        }
        String isoName = ItemOpticalDisc.getIsoName(discStack);
        if (isoName == null || isoName.isEmpty()) {
            return null;
        }
        File isoFile = ServerIsoRegistry.resolveIso(isoName);
        return (isoFile != null && isoFile.isFile()) ? isoFile : null;
    }

    public boolean isBurning() {
        if (worldObj != null && worldObj.isRemote) {
            return clientBurning;
        }
        return burnTicksRemaining > 0;
    }

    public double getEnergyStored() {
        if (worldObj != null && worldObj.isRemote) {
            return clientEnergyScaled;
        }
        if (burnerNode == null) {
            return 0.0D;
        }
        double avail = burnerNode.network() != null ? burnerNode.globalBuffer() : burnerNode.localBuffer();
        if (avail < 0.0D) {
            avail = 0.0D;
        }
        return Math.min(ENERGY_CAPACITY, avail);
    }

    public double getEnergyCapacity() {
        if (burnerNode != null) {
            return burnerNode.localBufferSize();
        }
        return ENERGY_CAPACITY;
    }

    public int getBurnProgressPercent() {
        if (worldObj != null && worldObj.isRemote) {
            return clientBurnProgress;
        }
        if (burnTicksRemaining <= 0 || burnTotalTicks <= 0) {
            return 0;
        }
        int elapsed = burnTotalTicks - burnTicksRemaining;
        int pct = (elapsed * 100) / burnTotalTicks;
        if (pct < 0) {
            return 0;
        }
        if (pct > 100) {
            return 100;
        }
        return pct;
    }

    public String getLastStatus() {
        if (worldObj != null && worldObj.isRemote) {
            return clientStatus != null ? clientStatus : "Ready";
        }
        return lastStatus != null ? lastStatus : "Ready";
    }

    public String getPendingIsoName() {
        return pendingIsoName;
    }

    public void setClientEnergyScaled(int energy) {
        this.clientEnergyScaled = Math.max(0, Math.min((int) ENERGY_CAPACITY, energy));
    }

    public void setClientBurnProgress(int progress) {
        this.clientBurnProgress = Math.max(0, Math.min(100, progress));
    }

    public void setClientBurning(boolean burning) {
        if (this.clientBurning != burning) {
            this.clientBurning = burning;
            if (worldObj != null) {
                worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
            }
        }
    }

    public void setClientStatus(String status) {
        this.clientStatus = status != null ? status : "Ready";
    }

    /**
     * Removes and returns the inserted disc, cancelling any in-progress burn and unmounting its filesystem.
     */
    public ItemStack removeDisc() {
        if (discStack == null) {
            return null;
        }
        if (burnTicksRemaining > 0) {
            clearBurnState();
            lastStatus = "Burn cancelled";
        }
        unmountDisc(false);
        ItemStack removed = discStack;
        discStack = null;
        clientLoaded = false;
        pendingDiscNodeNbt = null;
        onDiscStateChanged();
        return removed;
    }

    /**
     * Spawns an ejected disc entity in front of the burner's facing direction.
     */
    public void spawnDiscInFront(ItemStack stack) {
        if (stack == null || worldObj == null || worldObj.isRemote) {
            return;
        }
        int facing = worldObj.getBlockMetadata(xCoord, yCoord, zCoord) & BlockOpticalBurner.FACING_MASK;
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
    // Powered GUI & Server ISO operations
    // -------------------------------------------------------------------------

    /**
     * Initiates a powered server ISO burn onto the inserted disc.
     *
     * @return human-readable status message describing the outcome
     */
    public String startServerIsoBurn(String isoName) {
        String err = startServerIsoBurnInternal(isoName);
        if (err != null) {
            lastStatus = err;
            syncBlockUpdate();
            return lastStatus;
        }
        return lastStatus;
    }

    private String startServerIsoBurnInternal(String isoName) {
        if (burnTicksRemaining > 0) {
            return "Burner is busy";
        }
        if (discStack == null) {
            return "No disc inserted";
        }
        if (isoName == null || isoName.trim()
            .isEmpty()) {
            return "No ISO selected";
        }
        DiscMediaType type = ItemOpticalDisc.getMediaType(discStack);
        if (type == null || type.isAlwaysReadOnly() || ItemOpticalDisc.getDistroId(discStack) != null) {
            return "Disc is read-only (ROM)";
        }
        if (ItemOpticalDisc.isFinalized(discStack)) {
            return "Disc is finalized (read-only)";
        }
        if (!type.isErasable()) {
            String existingIso = ItemOpticalDisc.getIsoName(discStack);
            if ((existingIso != null && !existingIso.isEmpty()) || ItemOpticalDisc.getUsedBytes(discStack) > 0L) {
                return "Write-once disc already has data";
            }
        }

        File isoFile = ServerIsoRegistry.resolveIso(isoName.trim());
        if (isoFile == null || !isoFile.isFile()) {
            return "ISO not found: " + isoName;
        }
        long isoSize = isoFile.length();
        long capacity = ItemOpticalDisc.getCapacity(discStack);
        if (isoSize > capacity) {
            return "ISO too large (" + ItemOpticalDisc.formatBytes(isoSize)
                + " > "
                + ItemOpticalDisc.formatBytes(capacity)
                + ")";
        }

        if (!hasPower(ISO_BURN_START_COST)) {
            return "Insufficient power";
        }

        this.pendingIsoName = isoFile.getName();
        this.pendingIsoSize = isoSize;
        this.burnTotalTicks = ISO_BURN_TOTAL_TICKS;
        this.burnTicksRemaining = ISO_BURN_TOTAL_TICKS;
        this.lastStatus = "Burning " + this.pendingIsoName + "...";
        if (worldObj != null && !worldObj.isRemote) {
            worldObj.playSoundEffect(xCoord + 0.5D, yCoord + 0.5D, zCoord + 0.5D, "random.click", 0.5F, 1.4F);
        }
        markDirty();
        syncBlockUpdate();
        return null;
    }

    /**
     * Erases an inserted RW disc from the burner GUI (requires OC power).
     *
     * @return human-readable status message
     */
    public String eraseFromGui() {
        String err = eraseInternal();
        if (err != null) {
            lastStatus = err;
            syncBlockUpdate();
            return lastStatus;
        }
        return lastStatus;
    }

    private String eraseInternal() {
        if (burnTicksRemaining > 0) {
            return "Burner is busy";
        }
        if (discStack == null) {
            return "No disc inserted";
        }
        DiscMediaType type = ItemOpticalDisc.getMediaType(discStack);
        if (type == null || !type.isErasable()) {
            return "Disc is not erasable (RW required)";
        }
        if (!consumePower(COST_ERASE)) {
            return "Insufficient power";
        }

        unmountDisc(true);
        ItemOpticalDisc.clearIsoName(discStack);
        OpticalDiscArchive archive = ItemOpticalDisc.openArchive(discStack, createDirtyCallback());
        if (archive != null) {
            archive.erase();
            archive.flushToStack();
            archive.close();
        }
        mountDisc();

        lastStatus = "Disc erased";
        markDirty();
        syncBlockUpdate();
        return null;
    }

    /**
     * Finalizes an inserted unfinalized -R disc from the burner GUI (requires OC power).
     *
     * @return human-readable status message
     */
    public String finalizeFromGui() {
        String err = finalizeInternal();
        if (err != null) {
            lastStatus = err;
            syncBlockUpdate();
            return lastStatus;
        }
        return lastStatus;
    }

    private String finalizeInternal() {
        if (burnTicksRemaining > 0) {
            return "Burner is busy";
        }
        if (discStack == null) {
            return "No disc inserted";
        }
        DiscMediaType type = ItemOpticalDisc.getMediaType(discStack);
        if (type == null || !type.isFinalizable()) {
            return "Disc is not finalizable (-R required)";
        }
        if (ItemOpticalDisc.isFinalized(discStack)) {
            return "Disc is already finalized";
        }
        if (!consumePower(COST_FINALIZE)) {
            return "Insufficient power";
        }

        unmountDisc(true);
        OpticalDiscArchive archive = ItemOpticalDisc.openArchive(discStack, createDirtyCallback());
        if (archive == null) {
            mountDisc();
            return "Disc archive unavailable";
        }
        boolean ok = archive.finalizeDisc();
        archive.flushToStack();
        archive.close();
        mountDisc();

        if (!ok) {
            return "Finalize failed";
        }
        lastStatus = "Disc finalized";
        markDirty();
        syncBlockUpdate();
        return null;
    }

    /**
     * Ejects the inserted disc from the burner GUI when idle.
     *
     * @return human-readable status message
     */
    public String ejectFromGui() {
        if (burnTicksRemaining > 0) {
            lastStatus = "Cannot eject while burning";
            syncBlockUpdate();
            return lastStatus;
        }
        if (discStack == null) {
            lastStatus = "No disc inserted";
            syncBlockUpdate();
            return lastStatus;
        }
        ItemStack ejected = removeDisc();
        if (ejected != null) {
            spawnDiscInFront(ejected);
            if (worldObj != null && !worldObj.isRemote) {
                worldObj.playSoundEffect(xCoord + 0.5D, yCoord + 0.5D, zCoord + 0.5D, "random.click", 0.6F, 0.85F);
            }
            lastStatus = "Disc ejected";
            syncBlockUpdate();
        }
        return lastStatus;
    }

    private void completeServerIsoBurn() {
        String finishedName = pendingIsoName;
        long recordedSize = pendingIsoSize;
        clearBurnState();

        if (discStack == null || finishedName == null) {
            lastStatus = "Burn aborted";
            markDirty();
            syncBlockUpdate();
            return;
        }
        File isoFile = ServerIsoRegistry.resolveIso(finishedName);
        if (isoFile == null || !isoFile.isFile()) {
            lastStatus = "ISO missing on completion";
            markDirty();
            syncBlockUpdate();
            return;
        }
        long actualSize = isoFile.length();
        long capacity = ItemOpticalDisc.getCapacity(discStack);
        if (actualSize > capacity) {
            lastStatus = "ISO exceeds disc capacity";
            markDirty();
            syncBlockUpdate();
            return;
        }

        unmountDisc(true);
        DiscMediaType type = ItemOpticalDisc.getMediaType(discStack);
        if (type != null && type.isErasable()) {
            ItemOpticalDisc.clearIsoName(discStack);
        }
        OpticalDiscArchive archive = ItemOpticalDisc.openArchive(discStack, createDirtyCallback());
        if (archive != null) {
            if (type != null && type.isErasable()) {
                archive.erase();
            }
            archive.flushToStack();
            archive.close();
        }

        long finalSize = actualSize > 0L ? actualSize : recordedSize;
        ItemOpticalDisc.setIsoName(discStack, finishedName, finalSize);
        ItemOpticalDisc.setLabel(discStack, stripIsoExt(finishedName));
        mountDisc();

        lastStatus = "Burn complete!";
        if (worldObj != null && !worldObj.isRemote) {
            worldObj.playSoundEffect(xCoord + 0.5D, yCoord + 0.5D, zCoord + 0.5D, "random.orb", 0.5F, 1.3F);
        }
        markDirty();
        syncBlockUpdate();
    }

    private void cancelBurn(String reason) {
        clearBurnState();
        lastStatus = reason;
        markDirty();
        syncBlockUpdate();
    }

    private void clearBurnState() {
        burnTicksRemaining = 0;
        burnTotalTicks = 0;
        pendingIsoName = null;
        pendingIsoSize = 0L;
    }

    private static String stripIsoExt(String filename) {
        if (filename == null) {
            return "";
        }
        String label = filename.trim();
        if (label.toLowerCase(Locale.ROOT)
            .endsWith(".iso")) {
            label = label.substring(0, label.length() - 4);
        }
        if (label.length() > 32) {
            label = label.substring(0, 32);
        }
        return label;
    }

    private boolean hasPower(double amount) {
        if (burnerNode == null) {
            return false;
        }
        double avail = burnerNode.network() != null ? burnerNode.globalBuffer() : burnerNode.localBuffer();
        return avail >= amount;
    }

    private boolean consumePower(double amount) {
        if (burnerNode == null) {
            return false;
        }
        if (amount <= 0.0D) {
            return true;
        }
        return burnerNode.tryChangeBuffer(-amount);
    }

    private static boolean isRiscVCaller(Context context) {
        if (context instanceof Machine) {
            Architecture arch = ((Machine) context).architecture();
            return arch instanceof RiscVArchitecture;
        }
        return false;
    }

    private Runnable createDirtyCallback() {
        return new Runnable() {

            @Override
            public void run() {
                markDirty();
            }
        };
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
        if (discStack != null && discEnv == null && burnerNode != null && burnerNode.network() != null) {
            mountDisc();
        }
        if (discEnv != null && discEnv.canUpdate()) {
            discEnv.update();
        }

        if (burnTicksRemaining > 0) {
            tickBurnStep();
        }
    }

    /**
     * Advances an in-progress server ISO burn by one tick, draining OC energy and completing or cancelling as needed.
     */
    void tickBurnStep() {
        if (burnTicksRemaining <= 0) {
            return;
        }
        if (discStack == null) {
            cancelBurn("Disc removed during burn");
        } else if (!consumePower(ISO_BURN_TICK_COST)) {
            cancelBurn("power lost");
        } else {
            burnTicksRemaining--;
            if (burnTicksRemaining <= 0) {
                completeServerIsoBurn();
            } else {
                markDirty();
            }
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
        unmountDisc(false);
        if (burnerNode != null) {
            burnerNode.remove();
        }
        addedToNetwork = false;
    }

    @Override
    public Node node() {
        return burnerNode;
    }

    @Override
    public void onConnect(Node node) {
        if (node == burnerNode && worldObj != null && !worldObj.isRemote && discStack != null && discEnv == null) {
            mountDisc();
        }
    }

    @Override
    public void onDisconnect(Node node) {
        if (node == burnerNode) {
            unmountDisc(false);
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
        if (burnerNode == null || burnerNode.network() == null) {
            return;
        }
        if (discEnv != null) {
            return;
        }

        final ItemStack mountedStack = discStack;
        li.cil.oc.api.fs.FileSystem fs = ItemOpticalDisc.createReadOnlyFileSystem(mountedStack, createDirtyCallback());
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
                throw new IllegalArgumentException(BURNER_LABEL_RO_ERROR);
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
            burnerNode.connect(envNode);
        }
    }

    private void unmountDisc(boolean preserveNodeAddress) {
        if (discFs != null) {
            discFs.close();
            discFs = null;
        }
        if (discEnv != null) {
            Node envNode = discEnv.node();
            if (envNode != null) {
                if (preserveNodeAddress) {
                    NBTTagCompound saved = new NBTTagCompound();
                    envNode.save(saved);
                    pendingDiscNodeNbt = saved;
                }
                if (burnerNode != null && burnerNode.network() != null && envNode.network() != null) {
                    burnerNode.disconnect(envNode);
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
        markDirty();
        syncBlockUpdate();
        Block block = getBlockType();
        if (block != null) {
            worldObj.func_147453_f(xCoord, yCoord, zCoord, block);
        }
    }

    private void syncBlockUpdate() {
        if (worldObj != null && !worldObj.isRemote) {
            worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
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
        if (burnerNode != null && burnerNode.host() == this && nbt.hasKey(NBT_NODE, 10)) {
            burnerNode.load(nbt.getCompoundTag(NBT_NODE));
        }
        if (nbt.hasKey(NBT_DISC_NODE, 10)) {
            pendingDiscNodeNbt = (NBTTagCompound) nbt.getCompoundTag(NBT_DISC_NODE)
                .copy();
        } else {
            pendingDiscNodeNbt = null;
        }
        burnTicksRemaining = nbt.getInteger(NBT_BURN_REMAINING);
        burnTotalTicks = nbt.getInteger(NBT_BURN_TOTAL);
        pendingIsoName = nbt.hasKey(NBT_PENDING_ISO) ? nbt.getString(NBT_PENDING_ISO) : null;
        if (pendingIsoName != null && pendingIsoName.isEmpty()) {
            pendingIsoName = null;
        }
        pendingIsoSize = nbt.getLong(NBT_PENDING_ISO_SIZE);
        if (nbt.hasKey(NBT_STATUS)) {
            lastStatus = nbt.getString(NBT_STATUS);
        } else {
            lastStatus = "Ready";
        }
        clientBurning = burnTicksRemaining > 0;
        clientStatus = lastStatus;
    }

    @Override
    public void writeToNBT(NBTTagCompound nbt) {
        super.writeToNBT(nbt);
        if (discStack != null) {
            NBTTagCompound discTag = new NBTTagCompound();
            discStack.writeToNBT(discTag);
            nbt.setTag(NBT_DISC, discTag);
        }
        if (burnerNode != null && burnerNode.host() == this) {
            NBTTagCompound nodeTag = new NBTTagCompound();
            burnerNode.save(nodeTag);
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
        if (burnTicksRemaining > 0 && pendingIsoName != null) {
            nbt.setInteger(NBT_BURN_REMAINING, burnTicksRemaining);
            nbt.setInteger(NBT_BURN_TOTAL, burnTotalTicks);
            nbt.setString(NBT_PENDING_ISO, pendingIsoName);
            nbt.setLong(NBT_PENDING_ISO_SIZE, pendingIsoSize);
        }
        if (lastStatus != null) {
            nbt.setString(NBT_STATUS, lastStatus);
        }
    }

    @Override
    public Packet getDescriptionPacket() {
        NBTTagCompound tag = new NBTTagCompound();
        tag.setBoolean(NBT_LOADED, discStack != null);
        tag.setBoolean(NBT_BURNING, burnTicksRemaining > 0);
        tag.setString(NBT_STATUS, lastStatus != null ? lastStatus : "Ready");
        return new S35PacketUpdateTileEntity(xCoord, yCoord, zCoord, 1, tag);
    }

    @Override
    public void onDataPacket(NetworkManager net, S35PacketUpdateTileEntity pkt) {
        NBTTagCompound tag = pkt.func_148857_g();
        boolean newLoaded = tag.getBoolean(NBT_LOADED);
        boolean newBurning = tag.getBoolean(NBT_BURNING);
        String newStatus = tag.hasKey(NBT_STATUS) ? tag.getString(NBT_STATUS) : "Ready";
        boolean visualChanged = (clientLoaded != newLoaded) || (clientBurning != newBurning);
        clientLoaded = newLoaded;
        clientBurning = newBurning;
        clientStatus = newStatus;
        if (visualChanged && worldObj != null) {
            worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
        }
    }

    // -------------------------------------------------------------------------
    // OpenComputers component callbacks — inspection & powered ISO burning
    // -------------------------------------------------------------------------

    @Callback(direct = true, doc = "function():boolean -- Returns whether the optical burner is empty.")
    public Object[] isEmpty(Context context, Arguments args) {
        return new Object[] { Boolean.valueOf(discStack == null) };
    }

    @Callback(direct = true, doc = "function():string -- Returns the media type of the inserted disc, or nil if empty.")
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

    @Callback(direct = true, doc = "function():boolean -- Returns whether the inserted disc is read-only.")
    public Object[] isReadOnly(Context context, Arguments args) {
        if (discStack == null) {
            return new Object[] { Boolean.TRUE };
        }
        return new Object[] { Boolean.valueOf(ItemOpticalDisc.isReadOnly(discStack)) };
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
        direct = true,
        doc = "function():number, number, number -- Returns localBuffer, localBufferSize, and globalBuffer OC energy.")
    public Object[] getEnergy(Context context, Arguments args) {
        if (burnerNode == null) {
            return new Object[] { Double.valueOf(0.0D), Double.valueOf(0.0D), Double.valueOf(0.0D) };
        }
        return new Object[] { Double.valueOf(burnerNode.localBuffer()), Double.valueOf(burnerNode.localBufferSize()),
            Double.valueOf(burnerNode.globalBuffer()) };
    }

    @Callback(direct = true, doc = "function():boolean -- Returns whether an ISO burn is currently in progress.")
    public Object[] isBurning(Context context, Arguments args) {
        return new Object[] { Boolean.valueOf(burnTicksRemaining > 0) };
    }

    @Callback(direct = true, doc = "function():number -- Returns current burn progress percentage (0..100).")
    public Object[] getBurnProgress(Context context, Arguments args) {
        return new Object[] { Integer.valueOf(getBurnProgressPercent()) };
    }

    @Callback(
        direct = true,
        doc = "function():table -- Returns a map of available server .iso filenames to their size in bytes.")
    public Object[] listServerIsos(Context context, Arguments args) {
        List<ServerIsoRegistry.IsoEntry> entries = ServerIsoRegistry.listIsos();
        Map<String, Long> result = new LinkedHashMap<String, Long>(entries.size());
        for (ServerIsoRegistry.IsoEntry entry : entries) {
            result.put(entry.name, Long.valueOf(entry.sizeBytes));
        }
        return new Object[] { result };
    }

    @Callback(
        direct = false,
        doc = "function(name:string):boolean, string -- Starts a powered burn of a server-hosted .iso onto the inserted disc.")
    public Object[] burnServerIso(Context context, Arguments args) {
        String name = args.checkString(0);
        String err = startServerIsoBurnInternal(name);
        if (err != null) {
            lastStatus = err;
            syncBlockUpdate();
            return new Object[] { Boolean.FALSE, err };
        }
        return new Object[] { Boolean.TRUE, "burning " + pendingIsoName };
    }

    // -------------------------------------------------------------------------
    // OpenComputers component callbacks — RISC-V CPU-only powered burning
    // -------------------------------------------------------------------------

    private Object[] checkCustomBurnPreconditions(Context context, boolean requireArchiveWritable) {
        if (!isRiscVCaller(context)) {
            return new Object[] { Boolean.FALSE, RISCV_ONLY_ERROR };
        }
        if (burnTicksRemaining > 0) {
            return new Object[] { Boolean.FALSE, "burner is busy" };
        }
        if (discStack == null) {
            return new Object[] { Boolean.FALSE, "no disc inserted" };
        }
        if (requireArchiveWritable) {
            String isoName = ItemOpticalDisc.getIsoName(discStack);
            if (isoName != null && !isoName.isEmpty()) {
                return new Object[] { Boolean.FALSE, "disc contains a burned ISO; erase RW disc first" };
            }
        }
        if (ItemOpticalDisc.isReadOnly(discStack)) {
            return new Object[] { Boolean.FALSE, "disc is read-only" };
        }
        return null;
    }

    @Callback(
        direct = false,
        doc = "function(path:string, data:string):boolean[, string] -- [RISC-V only, powered] Burns a file onto a writable disc.")
    public Object[] burnFile(Context context, Arguments args) {
        String path = args.checkString(0);
        byte[] data = args.checkByteArray(1);
        Object[] pre = checkCustomBurnPreconditions(context, true);
        if (pre != null) {
            return pre;
        }
        double cost = COST_BURN_FILE_BASE + (data.length / COST_BYTES_DIVISOR);
        if (!hasPower(cost)) {
            return new Object[] { Boolean.FALSE, "insufficient power" };
        }

        unmountDisc(true);
        OpticalDiscArchive archive = ItemOpticalDisc.openArchive(discStack, createDirtyCallback());
        if (archive == null) {
            mountDisc();
            return new Object[] { Boolean.FALSE, "disc does not support burning" };
        }
        boolean ok = archive.burnFile(path, data);
        archive.flushToStack();
        archive.close();
        mountDisc();

        if (!ok) {
            return new Object[] { Boolean.FALSE, "burn failed (invalid path, read-only, or insufficient space)" };
        }
        consumePower(cost);
        lastStatus = "Burned " + path;
        markDirty();
        syncBlockUpdate();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = false,
        doc = "function(path:string, data:string):boolean[, string] -- [RISC-V only, powered] Appends data to a file on a writable disc.")
    public Object[] appendFile(Context context, Arguments args) {
        String path = args.checkString(0);
        byte[] data = args.checkByteArray(1);
        Object[] pre = checkCustomBurnPreconditions(context, true);
        if (pre != null) {
            return pre;
        }
        double cost = COST_APPEND_FILE_BASE + (data.length / COST_BYTES_DIVISOR);
        if (!hasPower(cost)) {
            return new Object[] { Boolean.FALSE, "insufficient power" };
        }

        unmountDisc(true);
        OpticalDiscArchive archive = ItemOpticalDisc.openArchive(discStack, createDirtyCallback());
        if (archive == null) {
            mountDisc();
            return new Object[] { Boolean.FALSE, "disc does not support burning" };
        }
        boolean ok = archive.appendFile(path, data);
        archive.flushToStack();
        archive.close();
        mountDisc();

        if (!ok) {
            return new Object[] { Boolean.FALSE, "append failed (invalid path, read-only, or insufficient space)" };
        }
        consumePower(cost);
        lastStatus = "Appended " + path;
        markDirty();
        syncBlockUpdate();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = false,
        doc = "function(path:string):boolean[, string] -- [RISC-V only, powered] Deletes a file or directory from a writable disc.")
    public Object[] deleteFile(Context context, Arguments args) {
        String path = args.checkString(0);
        Object[] pre = checkCustomBurnPreconditions(context, true);
        if (pre != null) {
            return pre;
        }
        if (!hasPower(COST_DELETE_FILE)) {
            return new Object[] { Boolean.FALSE, "insufficient power" };
        }

        unmountDisc(true);
        OpticalDiscArchive archive = ItemOpticalDisc.openArchive(discStack, createDirtyCallback());
        if (archive == null) {
            mountDisc();
            return new Object[] { Boolean.FALSE, "disc does not support burning" };
        }
        boolean ok = archive.deleteFile(path);
        archive.flushToStack();
        archive.close();
        mountDisc();

        if (!ok) {
            return new Object[] { Boolean.FALSE, "delete failed (invalid path or read-only)" };
        }
        consumePower(COST_DELETE_FILE);
        lastStatus = "Deleted " + path;
        markDirty();
        syncBlockUpdate();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = false,
        doc = "function(path:string):boolean[, string] -- [RISC-V only, powered] Creates a directory on a writable disc.")
    public Object[] mkdir(Context context, Arguments args) {
        String path = args.checkString(0);
        Object[] pre = checkCustomBurnPreconditions(context, true);
        if (pre != null) {
            return pre;
        }
        if (!hasPower(COST_MKDIR)) {
            return new Object[] { Boolean.FALSE, "insufficient power" };
        }

        unmountDisc(true);
        OpticalDiscArchive archive = ItemOpticalDisc.openArchive(discStack, createDirtyCallback());
        if (archive == null) {
            mountDisc();
            return new Object[] { Boolean.FALSE, "disc does not support burning" };
        }
        boolean ok = archive.makeDir(path);
        archive.flushToStack();
        archive.close();
        mountDisc();

        if (!ok) {
            return new Object[] { Boolean.FALSE, "mkdir failed (invalid path or read-only)" };
        }
        consumePower(COST_MKDIR);
        lastStatus = "Created dir " + path;
        markDirty();
        syncBlockUpdate();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = false,
        doc = "function(label:string):boolean[, string] -- [RISC-V only, powered] Sets the label of a writable optical disc.")
    public Object[] setLabel(Context context, Arguments args) {
        String label = args.checkString(0);
        Object[] pre = checkCustomBurnPreconditions(context, false);
        if (pre != null) {
            return pre;
        }
        if (!consumePower(COST_SET_LABEL)) {
            return new Object[] { Boolean.FALSE, "insufficient power" };
        }
        ItemOpticalDisc.setLabel(discStack, label);
        lastStatus = "Label updated";
        markDirty();
        syncBlockUpdate();
        return new Object[] { Boolean.TRUE, ItemOpticalDisc.getLabel(discStack) };
    }

    @Callback(
        direct = false,
        doc = "function():boolean[, string] -- [RISC-V only, powered] Erases an inserted RW disc.")
    public Object[] erase(Context context, Arguments args) {
        if (!isRiscVCaller(context)) {
            return new Object[] { Boolean.FALSE, RISCV_ONLY_ERROR };
        }
        String err = eraseInternal();
        if (err != null) {
            return new Object[] { Boolean.FALSE, err.toLowerCase(Locale.ROOT) };
        }
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = false,
        doc = "function():boolean[, string] -- [RISC-V only, powered] Finalizes an inserted -R disc, locking it read-only.")
    public Object[] finalizeDisc(Context context, Arguments args) {
        if (!isRiscVCaller(context)) {
            return new Object[] { Boolean.FALSE, RISCV_ONLY_ERROR };
        }
        String err = finalizeInternal();
        if (err != null) {
            return new Object[] { Boolean.FALSE, err.toLowerCase(Locale.ROOT) };
        }
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = false,
        doc = "function():boolean[, string] -- Ejects the inserted disc into the world in front of the burner.")
    public Object[] eject(Context context, Arguments args) {
        if (burnTicksRemaining > 0) {
            return new Object[] { Boolean.FALSE, "burner is busy" };
        }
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
        if (slot != 0 || discStack == null || count <= 0 || burnTicksRemaining > 0) {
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
        if (burnTicksRemaining > 0) {
            clearBurnState();
            lastStatus = "Burn cancelled";
        }
        unmountDisc(false);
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
            && burnerNode != null
            && burnerNode.network() != null) {
            mountDisc();
        }
        onDiscStateChanged();
    }

    @Override
    public String getInventoryName() {
        return "container.ocriscv.optical_burner";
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
        // No sound/animation hook required.
    }

    @Override
    public void closeInventory() {
        // No sound/animation hook required.
    }

    @Override
    public boolean isItemValidForSlot(int slot, ItemStack stack) {
        return slot == 0 && burnTicksRemaining <= 0 && stack != null && ItemOpticalDisc.isDisc(stack);
    }

    @Override
    public int[] getAccessibleSlotsFromSide(int side) {
        return ACCESSIBLE_SLOTS;
    }

    @Override
    public boolean canInsertItem(int slot, ItemStack stack, int side) {
        return slot == 0 && burnTicksRemaining <= 0
            && discStack == null
            && stack != null
            && ItemOpticalDisc.isDisc(stack);
    }

    @Override
    public boolean canExtractItem(int slot, ItemStack stack, int side) {
        return slot == 0 && burnTicksRemaining <= 0 && discStack != null;
    }
}
