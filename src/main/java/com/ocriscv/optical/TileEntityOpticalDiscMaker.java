package com.ocriscv.optical;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.ISidedInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.network.play.server.S35PacketUpdateTileEntity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.optical.OpticalDiscMakerRecipes.BuiltinPreset;
import com.ocriscv.optical.OpticalDiscMakerRecipes.Format;
import com.ocriscv.optical.OpticalDiscMakerRecipes.IngredientRequirement;
import com.ocriscv.optical.OpticalDiscMakerRecipes.Mode;
import com.ocriscv.optical.OpticalDiscMakerRecipes.RecipeSpec;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import li.cil.oc.api.Network;
import li.cil.oc.api.detail.Builder;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.network.ComponentConnector;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.Visibility;

/**
 * TileEntity for {@link BlockOpticalDiscMaker}.
 *
 * <p>
 * Connects to the OpenComputers network as the {@code "disc_maker"} component with a
 * {@value #ENERGY_CAPACITY} OC energy buffer. Implements an atomic consume-on-completion fabrication
 * pipeline with low-power pause/resume (preserving both progress and materials), strict ROM-only
 * ISO/Live-CD stamping vs. blank {@code -R}/{@code -RW} fabrication, and 4-slot
 * {@link ISidedInventory} automation (Slots {@code 0..2} type-filtered inputs; Slot {@code 3}
 * extract-only output).
 */
public class TileEntityOpticalDiscMaker extends TileEntity implements Environment, ISidedInventory {

    public static final String COMPONENT_NAME = "disc_maker";
    public static final double ENERGY_CAPACITY = 6000.0D;
    public static final double MIN_START_POWER_CAP = 200.0D;

    public static final int SLOT_SUBSTRATE = 0;
    public static final int SLOT_LAYER = 1;
    public static final int SLOT_COATING = 2;
    public static final int SLOT_OUTPUT = 3;
    public static final int INVENTORY_SIZE = 4;

    public static final int STATE_IDLE = 0;
    public static final int STATE_PRESSING = 1;
    public static final int STATE_PAUSED_POWER = 2;

    private static final int[] ACCESSIBLE_SLOTS = new int[] { SLOT_SUBSTRATE, SLOT_LAYER, SLOT_COATING, SLOT_OUTPUT };

    private static final String NBT_ITEMS = "items";
    private static final String NBT_SLOT = "slot";
    private static final String NBT_NODE = "oc:node";
    private static final String NBT_SEL_FORMAT = "selFormat";
    private static final String NBT_SEL_MODE = "selMode";
    private static final String NBT_SEL_IMAGE = "selImage";
    private static final String NBT_JOB_ACTIVE = "jobActive";
    private static final String NBT_JOB_PAUSED = "jobPaused";
    private static final String NBT_JOB_FORMAT = "jobFormat";
    private static final String NBT_JOB_MODE = "jobMode";
    private static final String NBT_JOB_IMAGE = "jobImage";
    private static final String NBT_JOB_ISO_SIZE = "jobIsoSize";
    private static final String NBT_JOB_PROGRESS = "jobProgress";
    private static final String NBT_JOB_TOTAL = "jobTotal";
    private static final String NBT_JOB_ENERGY_TICK = "jobEnergyTick";
    private static final String NBT_STATUS = "status";
    private static final String NBT_ACTIVE = "active";
    private static final String NBT_PAUSED = "paused";

    private ComponentConnector makerNode;
    private boolean addedToNetwork;
    private final ItemStack[] inventory = new ItemStack[INVENTORY_SIZE];

    // User-selected fabrication settings (persisted & synced to GUI).
    private Format selectedFormat = Format.CD;
    private Mode selectedMode = Mode.ROM;
    private String selectedImageId = OpticalDiscMakerRecipes.BUILTIN_ALPINE_ID;

    // Active fabrication job state (atomic consume-on-completion).
    private boolean jobActive;
    private boolean pausedForPower;
    private Format jobFormat = Format.CD;
    private Mode jobMode = Mode.ROM;
    private String jobImageId = "";
    private long jobIsoSize;
    private int jobProgressTicks;
    private int jobTotalTicks;
    private double jobEnergyPerTick;
    private String lastStatus = "Ready";

    // Client-side synchronized state (description packet + container progress bars + sync packet).
    private int clientEnergyScaled;
    private int clientProgressPercent;
    private int clientState = STATE_IDLE;
    private int clientFormatId = Format.CD.getId();
    private int clientModeId = Mode.ROM.getId();
    private String clientImageId = OpticalDiscMakerRecipes.BUILTIN_ALPINE_ID;
    private String clientStatus = "Ready";

    // Package-private test hook for headless JUnit tests.
    private ItemOpticalDisc discItemOverride;

    public TileEntityOpticalDiscMaker() {
        Builder.NodeBuilder builder = Network.newNode(this, Visibility.Network);
        if (builder != null) {
            makerNode = builder.withComponent(COMPONENT_NAME)
                .withConnector(ENERGY_CAPACITY)
                .create();
        } else {
            makerNode = null;
        }
    }

    /** Package-private test hook injecting an {@link ItemOpticalDisc} instance for headless JUnit tests. */
    void setDiscItemForTest(ItemOpticalDisc item) {
        this.discItemOverride = item;
    }

    /** Package-private test hook injecting a mock OC {@link ComponentConnector} for headless JUnit tests. */
    void setConnectorForTest(ComponentConnector connector) {
        this.makerNode = connector;
    }

    @Override
    public boolean shouldRefresh(Block oldBlock, Block newBlock, int oldMeta, int newMeta, World world, int x, int y,
        int z) {
        return oldBlock != newBlock;
    }

    // -------------------------------------------------------------------------
    // State accessors & client sync setters
    // -------------------------------------------------------------------------

    public boolean isBusy() {
        if (worldObj != null && worldObj.isRemote) {
            return clientState != STATE_IDLE;
        }
        return jobActive;
    }

    public boolean isPausedForPower() {
        if (worldObj != null && worldObj.isRemote) {
            return clientState == STATE_PAUSED_POWER;
        }
        return jobActive && pausedForPower;
    }

    public boolean isActivelyPressing() {
        if (worldObj != null && worldObj.isRemote) {
            return clientState == STATE_PRESSING;
        }
        return jobActive && !pausedForPower;
    }

    public int getMachineState() {
        if (worldObj != null && worldObj.isRemote) {
            return clientState;
        }
        if (!jobActive) {
            return STATE_IDLE;
        }
        return pausedForPower ? STATE_PAUSED_POWER : STATE_PRESSING;
    }

    public int getComparatorOutput() {
        if (inventory[SLOT_OUTPUT] != null) {
            return 15;
        }
        if (jobActive) {
            return 7;
        }
        return 0;
    }

    public Format getSelectedFormat() {
        if (worldObj != null && worldObj.isRemote) {
            return Format.fromId(clientFormatId);
        }
        return jobActive && jobFormat != null ? jobFormat : selectedFormat;
    }

    public Mode getSelectedMode() {
        if (worldObj != null && worldObj.isRemote) {
            return Mode.fromId(clientModeId);
        }
        return jobActive && jobMode != null ? jobMode : selectedMode;
    }

    public String getSelectedImageId() {
        if (worldObj != null && worldObj.isRemote) {
            return clientImageId != null ? clientImageId : "";
        }
        if (jobActive) {
            return jobImageId != null ? jobImageId : "";
        }
        return selectedImageId != null ? selectedImageId : "";
    }

    public double getEnergyStored() {
        if (worldObj != null && worldObj.isRemote) {
            return clientEnergyScaled;
        }
        if (makerNode == null) {
            return 0.0D;
        }
        double avail = makerNode.network() != null ? makerNode.globalBuffer() : makerNode.localBuffer();
        if (avail < 0.0D) {
            avail = 0.0D;
        }
        return Math.min(ENERGY_CAPACITY, avail);
    }

    public double getEnergyCapacity() {
        if (makerNode != null) {
            return makerNode.localBufferSize();
        }
        return ENERGY_CAPACITY;
    }

    public int getProgressPercent() {
        if (worldObj != null && worldObj.isRemote) {
            return clientProgressPercent;
        }
        if (!jobActive || jobTotalTicks <= 0) {
            return 0;
        }
        int pct = (jobProgressTicks * 100) / jobTotalTicks;
        if (pct < 0) {
            return 0;
        }
        if (pct > 100) {
            return 100;
        }
        return pct;
    }

    public int getJobProgressTicks() {
        return jobProgressTicks;
    }

    public int getJobTotalTicks() {
        return jobTotalTicks;
    }

    public String getLastStatus() {
        if (worldObj != null && worldObj.isRemote) {
            return clientStatus != null ? clientStatus : "Ready";
        }
        return lastStatus != null ? lastStatus : "Ready";
    }

    public void setClientEnergyScaled(int energy) {
        this.clientEnergyScaled = Math.max(0, Math.min((int) ENERGY_CAPACITY, energy));
    }

    public void setClientProgressPercent(int progress) {
        this.clientProgressPercent = Math.max(0, Math.min(100, progress));
    }

    public void setClientState(int state) {
        int clamped = (state == STATE_PRESSING || state == STATE_PAUSED_POWER) ? state : STATE_IDLE;
        if (this.clientState != clamped) {
            this.clientState = clamped;
            if (worldObj != null) {
                worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
            }
        }
    }

    public void setClientFormatId(int formatId) {
        this.clientFormatId = Format.fromId(formatId)
            .getId();
    }

    public void setClientModeId(int modeId) {
        this.clientModeId = Mode.fromId(modeId)
            .getId();
    }

    public void setClientImageId(String imageId) {
        this.clientImageId = imageId != null ? imageId : "";
    }

    public void setClientStatus(String status) {
        this.clientStatus = status != null && !status.isEmpty() ? status : "Ready";
    }

    // -------------------------------------------------------------------------
    // Configuration & Powered Fabrication Controls
    // -------------------------------------------------------------------------

    /**
     * Updates the selected format, mode, and ROM image ID from the GUI when idle.
     */
    public String setConfigFromGui(int formatId, int modeId, String imageId) {
        if (jobActive) {
            return lastStatus;
        }
        Format fmt = Format.fromId(formatId);
        Mode mode = Mode.fromId(modeId);
        String trimmedImage = imageId != null ? imageId.trim() : "";

        if (mode == Mode.ROM && OpticalDiscMakerRecipes.isBuiltinImage(trimmedImage)) {
            fmt = Format.CD;
        }

        this.selectedFormat = fmt;
        this.selectedMode = mode;
        this.selectedImageId = trimmedImage;
        if (!"Ready".equals(this.lastStatus)) {
            this.lastStatus = "Ready";
        }
        markDirty();
        syncBlockUpdate();
        return this.lastStatus;
    }

    /**
     * Initiates fabrication from the GUI, applying the supplied format/mode/imageId cleanly.
     *
     * @return human-readable status message
     */
    public String startFabricationFromGui(int formatId, int modeId, String imageId) {
        Format fmt = Format.fromId(formatId);
        Mode mode = Mode.fromId(modeId);
        String err = startFabricationInternal(fmt, mode, imageId);
        if (err != null) {
            lastStatus = err;
            syncBlockUpdate();
        }
        return lastStatus;
    }

    /**
     * Initiates fabrication programmatically (e.g., from OC callbacks or tests).
     *
     * @return {@code null} on success, or a human-readable error message on rejection
     */
    public String startFabricationInternal(Format format, Mode mode, String imageId) {
        if (jobActive) {
            return "Disc maker is busy";
        }
        if (inventory[SLOT_OUTPUT] != null) {
            return "Output slot is full";
        }
        if (format == null || mode == null) {
            return "Invalid format or mode";
        }

        Format effectiveFormat = format;
        String resolvedImageId = "";
        long resolvedIsoSize = 0L;

        if (mode == Mode.ROM) {
            String trimmed = imageId != null ? imageId.trim() : "";
            if (trimmed.isEmpty()) {
                return "ROM requires a Live CD or server .iso";
            }
            BuiltinPreset preset = OpticalDiscMakerRecipes.findBuiltinPreset(trimmed);
            if (preset != null) {
                // Built-in Live CD presets are always CD-ROMs.
                effectiveFormat = Format.CD;
                resolvedImageId = preset.id;
                resolvedIsoSize = 0L;
            } else {
                File isoFile = ServerIsoRegistry.resolveIso(trimmed);
                if (isoFile == null || !isoFile.isFile()) {
                    return "ISO not found or invalid: " + trimmed;
                }
                long isoSize = isoFile.length();
                if (isoSize > effectiveFormat.getCapacityBytes()) {
                    return "ISO too large (" + ItemOpticalDisc.formatBytes(isoSize)
                        + " > "
                        + effectiveFormat.getDisplayCapacity()
                        + ")";
                }
                resolvedImageId = isoFile.getName();
                resolvedIsoSize = isoSize;
            }
        } else {
            // Strict server enforcement: -R and -RW modes ALWAYS manufacture blank writable discs,
            // ignoring any supplied imageId.
            resolvedImageId = "";
            resolvedIsoSize = 0L;
        }

        RecipeSpec recipe = OpticalDiscMakerRecipes.getRecipe(effectiveFormat, mode);
        if (recipe == null) {
            return "Unsupported disc recipe";
        }

        if (!OpticalDiscMakerRecipes.hasRequiredInputs(inventory, recipe)) {
            return "Missing: " + OpticalDiscMakerRecipes.describeMissingInputs(inventory, recipe);
        }

        double minStartPower = Math.min(MIN_START_POWER_CAP, recipe.totalEnergy);
        if (!hasPower(minStartPower)) {
            return "Insufficient OC power";
        }

        // Persist user's validated configuration.
        this.selectedFormat = effectiveFormat;
        this.selectedMode = mode;
        if (mode == Mode.ROM) {
            this.selectedImageId = resolvedImageId;
        }

        // Commit job without consuming inputs yet (atomic consume-on-completion).
        this.jobActive = true;
        this.pausedForPower = false;
        this.jobFormat = effectiveFormat;
        this.jobMode = mode;
        this.jobImageId = resolvedImageId;
        this.jobIsoSize = resolvedIsoSize;
        this.jobProgressTicks = 0;
        this.jobTotalTicks = recipe.ticks;
        this.jobEnergyPerTick = recipe.energyPerTick;
        this.lastStatus = buildWorkingStatus(effectiveFormat, mode, resolvedImageId);

        if (worldObj != null && !worldObj.isRemote) {
            worldObj.playSoundEffect(xCoord + 0.5D, yCoord + 0.5D, zCoord + 0.5D, "random.click", 0.5F, 1.35F);
        }
        markDirty();
        syncBlockUpdate();
        notifyComparator();
        return null;
    }

    /**
     * Cancels an active (or power-paused) fabrication job cleanly without losing any input materials.
     */
    public String cancelFromGui() {
        if (!jobActive) {
            return lastStatus;
        }
        cancelJob("Cancelled");
        return lastStatus;
    }

    /**
     * Advances an active fabrication job by one server tick. Package-private for deterministic JUnit
     * stepping without a full Minecraft {@link World}.
     */
    void tickFabricationStep() {
        if (!jobActive) {
            return;
        }
        RecipeSpec recipe = OpticalDiscMakerRecipes.getRecipe(jobFormat, jobMode);
        if (recipe == null || jobTotalTicks <= 0) {
            cancelJob("Invalid recipe");
            return;
        }
        if (inventory[SLOT_OUTPUT] != null) {
            cancelJob("Output slot obstructed");
            return;
        }
        if (!OpticalDiscMakerRecipes.hasRequiredInputs(inventory, recipe)) {
            cancelJob("Materials removed");
            return;
        }

        double tickCost = jobEnergyPerTick > 0.0D ? jobEnergyPerTick : recipe.energyPerTick;
        if (!consumePower(tickCost)) {
            if (!pausedForPower) {
                pausedForPower = true;
                lastStatus = "Waiting for OC power...";
                markDirty();
                syncBlockUpdate();
            }
            return;
        }

        if (pausedForPower) {
            pausedForPower = false;
            lastStatus = buildWorkingStatus(jobFormat, jobMode, jobImageId);
            syncBlockUpdate();
        }

        jobProgressTicks++;
        if (jobProgressTicks >= jobTotalTicks) {
            completeFabrication(recipe);
        } else {
            markDirty();
        }
    }

    private void completeFabrication(RecipeSpec recipe) {
        if (inventory[SLOT_OUTPUT] != null) {
            cancelJob("Output slot obstructed");
            return;
        }
        if (!OpticalDiscMakerRecipes.hasRequiredInputs(inventory, recipe)) {
            cancelJob("Materials removed");
            return;
        }
        ItemOpticalDisc discItem = resolveDiscItem();
        if (discItem == null) {
            cancelJob("Optical disc item unavailable");
            return;
        }

        ItemStack output;
        if (jobMode == Mode.ROM) {
            BuiltinPreset preset = OpticalDiscMakerRecipes.findBuiltinPreset(jobImageId);
            if (preset != null) {
                output = ItemOpticalDisc.createDisc(discItem, preset.discMeta);
            } else {
                File isoFile = ServerIsoRegistry.resolveIso(jobImageId);
                if (isoFile == null || !isoFile.isFile()) {
                    cancelJob("ISO missing on completion");
                    return;
                }
                long actualSize = isoFile.length();
                if (actualSize > jobFormat.getCapacityBytes()) {
                    cancelJob("ISO exceeds disc capacity");
                    return;
                }
                long stampedSize = actualSize > 0L ? actualSize : jobIsoSize;
                output = ItemOpticalDisc.createDisc(discItem, jobFormat.getOutputMeta(Mode.ROM));
                ItemOpticalDisc.setIsoName(output, isoFile.getName(), stampedSize);
                ItemOpticalDisc.setLabel(output, OpticalDiscMakerRecipes.stripIsoExt(isoFile.getName()));
            }
        } else {
            // Strictly blank writable -R / -RW disc.
            output = ItemOpticalDisc.createDisc(discItem, jobFormat.getOutputMeta(jobMode));
        }

        // Atomically consume input materials only after output validation succeeds.
        for (int i = 0; i < 3; i++) {
            IngredientRequirement req = recipe.getRequirement(i);
            if (req != null && inventory[i] != null) {
                inventory[i].stackSize -= req.count;
                if (inventory[i].stackSize <= 0) {
                    inventory[i] = null;
                }
            }
        }

        inventory[SLOT_OUTPUT] = output;
        clearJobState();
        lastStatus = "Complete: " + ItemOpticalDisc.getLabel(output);

        if (worldObj != null && !worldObj.isRemote) {
            worldObj.playSoundEffect(xCoord + 0.5D, yCoord + 0.5D, zCoord + 0.5D, "random.orb", 0.5F, 1.3F);
        }
        markDirty();
        syncBlockUpdate();
        notifyComparator();
    }

    private void cancelJob(String reason) {
        clearJobState();
        lastStatus = reason != null && !reason.isEmpty() ? reason : "Cancelled";
        markDirty();
        syncBlockUpdate();
        notifyComparator();
    }

    private void clearJobState() {
        jobActive = false;
        pausedForPower = false;
        jobProgressTicks = 0;
        jobTotalTicks = 0;
        jobIsoSize = 0L;
        jobEnergyPerTick = 0.0D;
    }

    private ItemOpticalDisc resolveDiscItem() {
        if (discItemOverride != null) {
            return discItemOverride;
        }
        return OcRiscVMod.itemOpticalDisc;
    }

    private static String buildWorkingStatus(Format format, Mode mode, String imageId) {
        if (mode == Mode.ROM) {
            BuiltinPreset preset = OpticalDiscMakerRecipes.findBuiltinPreset(imageId);
            if (preset != null) {
                return "Pressing " + preset.displayName + "...";
            }
            return "Pressing " + format.getDisplayName() + "-ROM (" + imageId + ")...";
        }
        return "Making blank " + format.getDisplayName() + mode.getDisplayName() + "...";
    }

    private boolean hasPower(double amount) {
        if (makerNode == null) {
            return false;
        }
        double avail = makerNode.network() != null ? makerNode.globalBuffer() : makerNode.localBuffer();
        return avail >= amount;
    }

    private boolean consumePower(double amount) {
        if (makerNode == null) {
            return false;
        }
        if (amount <= 0.0D) {
            return true;
        }
        return makerNode.tryChangeBuffer(-amount);
    }

    private void syncBlockUpdate() {
        if (worldObj != null && !worldObj.isRemote) {
            worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
        }
    }

    private void notifyComparator() {
        if (worldObj != null && !worldObj.isRemote) {
            Block block = getBlockType();
            if (block != null) {
                worldObj.func_147453_f(xCoord, yCoord, zCoord, block);
            }
        }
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
        if (jobActive) {
            tickFabricationStep();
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
        if (makerNode != null) {
            makerNode.remove();
        }
        addedToNetwork = false;
    }

    @Override
    public Node node() {
        return makerNode;
    }

    @Override
    public void onConnect(Node node) {
        // No child component nodes to mount.
    }

    @Override
    public void onDisconnect(Node node) {
        // No child component nodes to unmount.
    }

    @Override
    public void onMessage(Message message) {
        // No custom messages handled.
    }

    // -------------------------------------------------------------------------
    // NBT & client synchronization
    // -------------------------------------------------------------------------

    @Override
    public void readFromNBT(NBTTagCompound nbt) {
        super.readFromNBT(nbt);
        for (int i = 0; i < INVENTORY_SIZE; i++) {
            inventory[i] = null;
        }
        if (nbt.hasKey(NBT_ITEMS, 9)) {
            NBTTagList list = nbt.getTagList(NBT_ITEMS, 10);
            for (int i = 0; i < list.tagCount(); i++) {
                NBTTagCompound itemTag = list.getCompoundTagAt(i);
                int slot = itemTag.getByte(NBT_SLOT) & 0xFF;
                if (slot >= 0 && slot < INVENTORY_SIZE) {
                    inventory[slot] = ItemStack.loadItemStackFromNBT(itemTag);
                }
            }
        }

        if (makerNode != null && makerNode.host() == this && nbt.hasKey(NBT_NODE, 10)) {
            makerNode.load(nbt.getCompoundTag(NBT_NODE));
        }

        selectedFormat = Format.fromId(nbt.getInteger(NBT_SEL_FORMAT));
        selectedMode = Mode.fromId(nbt.getInteger(NBT_SEL_MODE));
        selectedImageId = nbt.hasKey(NBT_SEL_IMAGE) ? nbt.getString(NBT_SEL_IMAGE)
            : OpticalDiscMakerRecipes.BUILTIN_ALPINE_ID;

        jobActive = nbt.getBoolean(NBT_JOB_ACTIVE);
        pausedForPower = nbt.getBoolean(NBT_JOB_PAUSED);
        jobFormat = Format.fromId(nbt.getInteger(NBT_JOB_FORMAT));
        jobMode = Mode.fromId(nbt.getInteger(NBT_JOB_MODE));
        jobImageId = nbt.hasKey(NBT_JOB_IMAGE) ? nbt.getString(NBT_JOB_IMAGE) : "";
        jobIsoSize = Math.max(0L, nbt.getLong(NBT_JOB_ISO_SIZE));
        jobProgressTicks = Math.max(0, nbt.getInteger(NBT_JOB_PROGRESS));
        jobTotalTicks = Math.max(0, nbt.getInteger(NBT_JOB_TOTAL));
        jobEnergyPerTick = Math.max(0.0D, nbt.getDouble(NBT_JOB_ENERGY_TICK));
        if (jobActive && jobTotalTicks <= 0) {
            RecipeSpec fallback = OpticalDiscMakerRecipes.getRecipe(jobFormat, jobMode);
            if (fallback != null) {
                jobTotalTicks = fallback.ticks;
                jobEnergyPerTick = fallback.energyPerTick;
            } else {
                clearJobState();
            }
        }

        lastStatus = nbt.hasKey(NBT_STATUS) ? nbt.getString(NBT_STATUS) : "Ready";
        clientState = getMachineState();
        clientProgressPercent = getProgressPercent();
        clientFormatId = getSelectedFormat().getId();
        clientModeId = getSelectedMode().getId();
        clientImageId = getSelectedImageId();
        clientStatus = lastStatus;
    }

    @Override
    public void writeToNBT(NBTTagCompound nbt) {
        super.writeToNBT(nbt);
        NBTTagList list = new NBTTagList();
        for (int i = 0; i < INVENTORY_SIZE; i++) {
            if (inventory[i] != null) {
                NBTTagCompound itemTag = new NBTTagCompound();
                itemTag.setByte(NBT_SLOT, (byte) i);
                inventory[i].writeToNBT(itemTag);
                list.appendTag(itemTag);
            }
        }
        nbt.setTag(NBT_ITEMS, list);

        if (makerNode != null && makerNode.host() == this) {
            NBTTagCompound nodeTag = new NBTTagCompound();
            makerNode.save(nodeTag);
            nbt.setTag(NBT_NODE, nodeTag);
        }

        nbt.setInteger(NBT_SEL_FORMAT, selectedFormat.getId());
        nbt.setInteger(NBT_SEL_MODE, selectedMode.getId());
        nbt.setString(NBT_SEL_IMAGE, selectedImageId != null ? selectedImageId : "");

        nbt.setBoolean(NBT_JOB_ACTIVE, jobActive);
        if (jobActive) {
            nbt.setBoolean(NBT_JOB_PAUSED, pausedForPower);
            nbt.setInteger(NBT_JOB_FORMAT, jobFormat != null ? jobFormat.getId() : Format.CD.getId());
            nbt.setInteger(NBT_JOB_MODE, jobMode != null ? jobMode.getId() : Mode.ROM.getId());
            nbt.setString(NBT_JOB_IMAGE, jobImageId != null ? jobImageId : "");
            nbt.setLong(NBT_JOB_ISO_SIZE, jobIsoSize);
            nbt.setInteger(NBT_JOB_PROGRESS, jobProgressTicks);
            nbt.setInteger(NBT_JOB_TOTAL, jobTotalTicks);
            nbt.setDouble(NBT_JOB_ENERGY_TICK, jobEnergyPerTick);
        }
        if (lastStatus != null) {
            nbt.setString(NBT_STATUS, lastStatus);
        }
    }

    @Override
    public Packet getDescriptionPacket() {
        NBTTagCompound tag = new NBTTagCompound();
        tag.setBoolean(NBT_ACTIVE, jobActive && !pausedForPower);
        tag.setBoolean(NBT_PAUSED, jobActive && pausedForPower);
        tag.setString(NBT_STATUS, lastStatus != null ? lastStatus : "Ready");
        tag.setInteger(NBT_SEL_FORMAT, getSelectedFormat().getId());
        tag.setInteger(NBT_SEL_MODE, getSelectedMode().getId());
        tag.setString(NBT_SEL_IMAGE, getSelectedImageId());
        return new S35PacketUpdateTileEntity(xCoord, yCoord, zCoord, 1, tag);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void onDataPacket(NetworkManager net, S35PacketUpdateTileEntity pkt) {
        NBTTagCompound tag = pkt.func_148857_g();
        boolean active = tag.getBoolean(NBT_ACTIVE);
        boolean paused = tag.getBoolean(NBT_PAUSED);
        int newState = active ? STATE_PRESSING : (paused ? STATE_PAUSED_POWER : STATE_IDLE);
        boolean visualChanged = (clientState != newState);
        clientState = newState;
        clientStatus = tag.hasKey(NBT_STATUS) ? tag.getString(NBT_STATUS) : "Ready";
        if (tag.hasKey(NBT_SEL_FORMAT)) {
            clientFormatId = Format.fromId(tag.getInteger(NBT_SEL_FORMAT))
                .getId();
        }
        if (tag.hasKey(NBT_SEL_MODE)) {
            clientModeId = Mode.fromId(tag.getInteger(NBT_SEL_MODE))
                .getId();
        }
        if (tag.hasKey(NBT_SEL_IMAGE)) {
            clientImageId = tag.getString(NBT_SEL_IMAGE);
        }
        if (visualChanged && worldObj != null) {
            worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
        }
    }

    // -------------------------------------------------------------------------
    // OpenComputers component callbacks ("disc_maker")
    // -------------------------------------------------------------------------

    @Callback(
        direct = true,
        doc = "function():boolean -- Returns whether a disc fabrication job is currently active (including paused).")
    public Object[] isBusy(Context context, Arguments args) {
        return new Object[] { Boolean.valueOf(jobActive) };
    }

    @Callback(
        direct = true,
        doc = "function():number, number, number, boolean -- Returns progress percent (0..100), elapsed ticks, total ticks, and whether paused on power.")
    public Object[] getProgress(Context context, Arguments args) {
        return new Object[] { Integer.valueOf(getProgressPercent()), Integer.valueOf(jobProgressTicks),
            Integer.valueOf(jobTotalTicks), Boolean.valueOf(jobActive && pausedForPower) };
    }

    @Callback(
        direct = true,
        doc = "function():number, number, number -- Returns localBuffer, localBufferSize, and globalBuffer OC energy.")
    public Object[] getEnergy(Context context, Arguments args) {
        if (makerNode == null) {
            return new Object[] { Double.valueOf(0.0D), Double.valueOf(0.0D), Double.valueOf(0.0D) };
        }
        return new Object[] { Double.valueOf(makerNode.localBuffer()), Double.valueOf(makerNode.localBufferSize()),
            Double.valueOf(makerNode.globalBuffer()) };
    }

    @Callback(direct = true, doc = "function():string -- Returns the current human-readable machine status.")
    public Object[] getStatus(Context context, Arguments args) {
        return new Object[] { getLastStatus() };
    }

    @Callback(
        direct = true,
        doc = "function():table -- Returns a map of available ROM image IDs (builtin:* Live CDs and server .iso filenames) to size in bytes (0 for built-ins).")
    public Object[] listImages(Context context, Arguments args) {
        List<BuiltinPreset> builtins = OpticalDiscMakerRecipes.getBuiltinPresets();
        List<ServerIsoRegistry.IsoEntry> isos = ServerIsoRegistry.listIsos();
        Map<String, Long> result = new LinkedHashMap<String, Long>(builtins.size() + isos.size());
        for (BuiltinPreset preset : builtins) {
            result.put(preset.id, Long.valueOf(0L));
        }
        for (ServerIsoRegistry.IsoEntry entry : isos) {
            result.put(entry.name, Long.valueOf(entry.sizeBytes));
        }
        return new Object[] { result };
    }

    @Callback(
        direct = false,
        doc = "function(format:string, mode:string[, imageId:string]):boolean, string -- Starts powered fabrication of a ROM ('rom' with builtin:* or server .iso) or blank writable disc ('r'/'rw').")
    public Object[] makeDisc(Context context, Arguments args) {
        String fmtStr = args.checkString(0);
        String modeStr = args.checkString(1);
        String imageId = args.count() >= 3 ? args.optString(2, "") : "";

        Format fmt = Format.fromName(fmtStr);
        if (fmt == null) {
            return new Object[] { Boolean.FALSE, "invalid format (expected 'cd', 'dvd', or 'evd')" };
        }
        Mode mode = Mode.fromName(modeStr);
        if (mode == null) {
            return new Object[] { Boolean.FALSE, "invalid mode (expected 'rom', 'r', or 'rw')" };
        }

        String err = startFabricationInternal(fmt, mode, imageId);
        if (err != null) {
            lastStatus = err;
            syncBlockUpdate();
            return new Object[] { Boolean.FALSE, err };
        }
        return new Object[] { Boolean.TRUE, lastStatus };
    }

    @Callback(
        direct = false,
        doc = "function():boolean, string -- Cancels an active fabrication job without consuming input materials.")
    public Object[] cancel(Context context, Arguments args) {
        if (!jobActive) {
            return new Object[] { Boolean.FALSE, "disc maker is idle" };
        }
        cancelJob("Cancelled");
        return new Object[] { Boolean.TRUE, lastStatus };
    }

    // -------------------------------------------------------------------------
    // ISidedInventory / IInventory
    // -------------------------------------------------------------------------

    @Override
    public int getSizeInventory() {
        return INVENTORY_SIZE;
    }

    @Override
    public ItemStack getStackInSlot(int slot) {
        if (slot < 0 || slot >= INVENTORY_SIZE) {
            return null;
        }
        return inventory[slot];
    }

    @Override
    public ItemStack decrStackSize(int slot, int count) {
        if (slot < 0 || slot >= INVENTORY_SIZE || inventory[slot] == null || count <= 0) {
            return null;
        }
        ItemStack result;
        if (inventory[slot].stackSize <= count) {
            result = inventory[slot];
            inventory[slot] = null;
        } else {
            result = inventory[slot].splitStack(count);
            if (inventory[slot].stackSize <= 0) {
                inventory[slot] = null;
            }
        }
        markDirty();
        if (slot == SLOT_OUTPUT) {
            notifyComparator();
        }
        return result;
    }

    @Override
    public ItemStack getStackInSlotOnClosing(int slot) {
        if (slot < 0 || slot >= INVENTORY_SIZE || inventory[slot] == null) {
            return null;
        }
        ItemStack stack = inventory[slot];
        inventory[slot] = null;
        return stack;
    }

    @Override
    public void setInventorySlotContents(int slot, ItemStack stack) {
        if (slot < 0 || slot >= INVENTORY_SIZE) {
            return;
        }
        inventory[slot] = stack;
        if (stack != null && stack.stackSize > getInventoryStackLimit()) {
            stack.stackSize = getInventoryStackLimit();
        }
        markDirty();
        if (slot == SLOT_OUTPUT) {
            notifyComparator();
        }
    }

    @Override
    public String getInventoryName() {
        return "container.ocriscv.disc_maker";
    }

    @Override
    public boolean hasCustomInventoryName() {
        return false;
    }

    @Override
    public int getInventoryStackLimit() {
        return 64;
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
        if (slot == SLOT_OUTPUT) {
            return false;
        }
        return OpticalDiscMakerRecipes.isItemValidForInputSlot(slot, stack);
    }

    @Override
    public int[] getAccessibleSlotsFromSide(int side) {
        return ACCESSIBLE_SLOTS;
    }

    @Override
    public boolean canInsertItem(int slot, ItemStack stack, int side) {
        return slot >= SLOT_SUBSTRATE && slot <= SLOT_COATING && isItemValidForSlot(slot, stack);
    }

    @Override
    public boolean canExtractItem(int slot, ItemStack stack, int side) {
        return slot == SLOT_OUTPUT && inventory[SLOT_OUTPUT] != null;
    }
}
