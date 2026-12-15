package com.ocriscv.storage;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.IInventory;
import net.minecraft.inventory.ISidedInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.network.play.server.S35PacketUpdateTileEntity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.DimensionManager;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.oc.RiscVArchitecture;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import li.cil.oc.api.Items;
import li.cil.oc.api.Network;
import li.cil.oc.api.detail.Builder;
import li.cil.oc.api.detail.ItemInfo;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.network.ComponentConnector;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.Visibility;

/**
 * TileEntity for {@link BlockDataEraser} ({@code ocriscv:data_eraser}).
 *
 * <p>
 * Connects to the OpenComputers network as the {@code "data_eraser"} component with an
 * {@value #ENERGY_CAPACITY} OC energy buffer. Accepts both vanilla OpenComputers
 * {@code HardDiskDrive} (T1/T2/T3) and {@link ItemLargeHdd} (128 MB .. 64 GB) drives in slot
 * {@code 0}, and discovers all network-connected OpenComputers RAIDs via {@link OcRaidHelper}.
 *
 * <p>
 * Enforces strict safety guards before deleting a single byte:
 * <ol>
 * <li>Strict UUID regex ({@code ^[0-9a-fA-F][0-9a-fA-F-]{0,63}$}) + canonical path containment
 * inside {@code <worldSave>/opencomputers} and {@code <worldSave>/ocriscv/disks} (no symlink
 * traversal).</li>
 * <li>Active RISC-V VM mount guard ({@link RiscVArchitecture#isDiskInUseByRunningVm}) covering both
 * target UUID, canonical {@code .svhd} path, and RAID member HDD UUIDs, plus active
 * {@link TileEntityDataDownloader} reservation guard.</li>
 * <li>OC energy gate ({@value #ERASE_ENERGY_COST} OC per erasure via
 * {@link ComponentConnector#tryChangeBuffer}).</li>
 * </ol>
 *
 * <p>
 * Strictly dedicated-server safe: zero {@code net.minecraft.client.*} or {@code org.lwjgl.*}
 * references.
 */
public class TileEntityDataEraser extends TileEntity implements Environment, ISidedInventory {

    public static final String COMPONENT_NAME = "data_eraser";
    public static final double ENERGY_CAPACITY = 2000.0D;
    public static final double ERASE_ENERGY_COST = 100.0D;
    public static final int ACTIVE_FLASH_TICKS = 30;

    public static final int SLOT_HDD = 0;
    public static final int INVENTORY_SIZE = 1;
    private static final int[] ACCESSIBLE_SLOTS = new int[] { SLOT_HDD };

    /** Target ID denoting the local HDD inserted in slot {@code 0}. */
    public static final String TARGET_LOCAL_HDD = "";

    public static final String DEFAULT_RAID_LABEL = "raid";

    public static final String STATUS_KEY_READY = "gui.ocriscv.data_eraser.status.ready";
    public static final String STATUS_KEY_REFRESHED = "gui.ocriscv.data_eraser.status.refreshed";
    public static final String STATUS_KEY_NO_HDD = "gui.ocriscv.data_eraser.status.no_hdd";
    public static final String STATUS_KEY_RAID_NOT_FOUND = "gui.ocriscv.data_eraser.status.raid_not_found";
    public static final String STATUS_KEY_RAID_INCOMPLETE = "gui.ocriscv.data_eraser.status.raid_incomplete";
    public static final String STATUS_KEY_INVALID_UUID = "gui.ocriscv.data_eraser.status.invalid_uuid";
    public static final String STATUS_KEY_VM_IN_USE = "gui.ocriscv.data_eraser.status.vm_in_use";
    public static final String STATUS_KEY_DOWNLOAD_IN_USE = "gui.ocriscv.data_eraser.status.download_in_use";
    public static final String STATUS_KEY_NO_POWER = "gui.ocriscv.data_eraser.status.no_power";
    public static final String STATUS_KEY_NO_WORLD_DIR = "gui.ocriscv.data_eraser.status.no_world_dir";
    public static final String STATUS_KEY_UNCONFIRMED = "gui.ocriscv.data_eraser.status.unconfirmed";
    public static final String STATUS_KEY_ERASED_HDD = "gui.ocriscv.data_eraser.status.erased_hdd";
    public static final String STATUS_KEY_ERASED_RAID = "gui.ocriscv.data_eraser.status.erased_raid";
    public static final String STATUS_KEY_DELETE_PARTIAL = "gui.ocriscv.data_eraser.status.delete_partial";

    private static final String NBT_HDD = "hdd";
    private static final String NBT_NODE = "oc:node";
    private static final String NBT_STATUS_KEY = "statusKey";
    private static final String NBT_STATUS_ARG = "statusArg";
    private static final String NBT_STATUS_TEXT = "statusText";
    private static final String NBT_LOADED = "loaded";
    private static final String NBT_ACTIVE = "active";

    private static final String OC_DELEGATOR_CLASS_NAME = "li.cil.oc.common.item.Delegator";
    private static final String OC_HDD_CLASS_NAME = "li.cil.oc.common.item.HardDiskDrive";
    private static final Class<?> OC_DELEGATOR_CLASS = findOptionalClass(OC_DELEGATOR_CLASS_NAME);
    private static final Class<?> OC_HDD_CLASS = findOptionalClass(OC_HDD_CLASS_NAME);

    /** Strict safe UUID regex allowing only hex digits and hyphens (never dots, slashes, or escapes). */
    private static final Pattern SAFE_UUID_PATTERN = Pattern.compile("^[0-9a-fA-F][0-9a-fA-F-]{0,63}$");

    private static volatile File worldSaveDirOverrideForTest;
    private static volatile Class<?> additionalHddItemClassForTest;

    private ComponentConnector eraserNode;
    private boolean addedToNetwork;
    private ItemStack hddStack;
    private int activeFlashTicks;

    private String lastStatusKey = STATUS_KEY_READY;
    private String lastStatusArg = "";
    private String lastStatus = "Ready";

    // Client-side synchronized state (description packet + Container progress bars + S2C state packet)
    private boolean clientLoaded;
    private boolean clientActive;
    private int clientEnergyScaled;
    private String clientStatusKey = STATUS_KEY_READY;
    private String clientStatusArg = "";
    private String clientStatus = "Ready";

    /** Immutable result of a single erase attempt. */
    public static final class EraseResult {

        public final boolean success;
        public final String statusKey;
        public final String statusArg;
        public final String message;
        public final long freedBytes;
        public final int deletedFiles;

        public EraseResult(boolean success, String statusKey, String statusArg, String message, long freedBytes,
            int deletedFiles) {
            this.success = success;
            this.statusKey = statusKey != null ? statusKey : STATUS_KEY_READY;
            this.statusArg = statusArg != null ? statusArg : "";
            this.message = message != null ? message : "";
            this.freedBytes = Math.max(0L, freedBytes);
            this.deletedFiles = Math.max(0, deletedFiles);
        }
    }

    /** Immutable result of deleting world-save files for one UUID. */
    public static final class DeletionResult {

        public final boolean allDeleted;
        public final int deletedFiles;
        public final long freedBytes;
        public final String errorReason;

        public DeletionResult(boolean allDeleted, int deletedFiles, long freedBytes, String errorReason) {
            this.allDeleted = allDeleted;
            this.deletedFiles = Math.max(0, deletedFiles);
            this.freedBytes = Math.max(0L, freedBytes);
            this.errorReason = errorReason != null ? errorReason : "";
        }
    }

    public TileEntityDataEraser() {
        Builder.NodeBuilder builder = Network.newNode(this, Visibility.Network);
        if (builder != null) {
            eraserNode = builder.withComponent(COMPONENT_NAME)
                .withConnector(ENERGY_CAPACITY)
                .create();
        } else {
            eraserNode = null;
        }
    }

    /** Overrides the world save directory for headless JUnit tests ({@code null} clears override). */
    public static void setWorldSaveDirOverrideForTest(File worldSaveDir) {
        worldSaveDirOverrideForTest = worldSaveDir;
    }

    /** Package-private test hook allowing unit tests to exercise vanilla OC HDD test doubles. */
    static void setAdditionalHddItemClassForTest(Class<?> cls) {
        additionalHddItemClassForTest = cls;
    }

    /** Injects a mock OC {@link ComponentConnector} for headless JUnit tests. */
    void setConnectorForTest(ComponentConnector connector) {
        this.eraserNode = connector;
    }

    @Override
    public boolean shouldRefresh(Block oldBlock, Block newBlock, int oldMeta, int newMeta, World world, int x, int y,
        int z) {
        return oldBlock != newBlock;
    }

    // -------------------------------------------------------------------------
    // State accessors & client sync setters
    // -------------------------------------------------------------------------

    public boolean isLoaded() {
        if (worldObj != null && worldObj.isRemote) {
            return clientLoaded || hddStack != null;
        }
        return hddStack != null;
    }

    public boolean isActivelyErasing() {
        if (worldObj != null && worldObj.isRemote) {
            return clientActive;
        }
        return activeFlashTicks > 0;
    }

    public int getComparatorOutput() {
        if (activeFlashTicks > 0) {
            return 15;
        }
        if (hddStack != null) {
            return 7;
        }
        return 0;
    }

    public double getEnergyStored() {
        if (worldObj != null && worldObj.isRemote) {
            return clientEnergyScaled;
        }
        if (eraserNode == null) {
            return 0.0D;
        }
        double avail = eraserNode.network() != null ? eraserNode.globalBuffer() : eraserNode.localBuffer();
        if (avail < 0.0D) {
            avail = 0.0D;
        }
        return Math.min(ENERGY_CAPACITY, avail);
    }

    public double getEnergyCapacity() {
        if (eraserNode != null) {
            return eraserNode.localBufferSize();
        }
        return ENERGY_CAPACITY;
    }

    public String getLastStatusKey() {
        if (worldObj != null && worldObj.isRemote) {
            return clientStatusKey != null ? clientStatusKey : STATUS_KEY_READY;
        }
        return lastStatusKey != null ? lastStatusKey : STATUS_KEY_READY;
    }

    public String getLastStatusArg() {
        if (worldObj != null && worldObj.isRemote) {
            return clientStatusArg != null ? clientStatusArg : "";
        }
        return lastStatusArg != null ? lastStatusArg : "";
    }

    public String getLastStatus() {
        if (worldObj != null && worldObj.isRemote) {
            return clientStatus != null ? clientStatus : "Ready";
        }
        return lastStatus != null ? lastStatus : "Ready";
    }

    public void setClientEnergyScaled(int value) {
        this.clientEnergyScaled = Math.max(0, value);
    }

    public void setClientActive(boolean active) {
        this.clientActive = active;
    }

    public void setClientStatus(String statusKey, String statusArg, String statusFallback) {
        this.clientStatusKey = (statusKey != null && !statusKey.isEmpty()) ? statusKey : STATUS_KEY_READY;
        this.clientStatusArg = statusArg != null ? statusArg : "";
        this.clientStatus = (statusFallback != null && !statusFallback.isEmpty()) ? statusFallback : "Ready";
    }

    // -------------------------------------------------------------------------
    // Target Discovery & Wire Snapshot Construction
    // -------------------------------------------------------------------------

    /** Enumerates all OpenComputers RAID blocks currently connected to this block's OC network. */
    public List<OcRaidHelper.RaidDescriptor> discoverConnectedRaids() {
        return OcRaidHelper.enumerateConnectedRaids(eraserNode);
    }

    /**
     * Builds the ordered list of side-safe target descriptors synced to {@code GuiDataEraser}:
     * index {@code 0} is always the local HDD slot ({@link #TARGET_LOCAL_HDD}), followed by each
     * connected OpenComputers RAID block on the network.
     */
    public List<PacketDataEraserState.TargetInfo> buildTargetInfoList() {
        File worldSaveDir = resolveWorldSaveDir(worldObj);
        File disksDir = worldSaveDir != null ? new File(new File(worldSaveDir, "ocriscv"), "disks") : null;

        List<OcRaidHelper.RaidDescriptor> raids = discoverConnectedRaids();
        int maxRaids = Math.min(raids.size(), PacketDataEraserState.MAX_TARGETS - 1);
        List<PacketDataEraserState.TargetInfo> out = new ArrayList<PacketDataEraserState.TargetInfo>(1 + maxRaids);

        // Target 0: Inserted HDD in Slot 0
        out.add(buildLocalHddTargetInfo(worldSaveDir, disksDir));

        // Targets 1..N: Connected OC RAIDs
        for (int i = 0; i < maxRaids; i++) {
            OcRaidHelper.RaidDescriptor desc = raids.get(i);
            boolean uuidSafe = isSafeUuid(desc.raidFsUuid);
            boolean inUse = false;
            long usageBytes = 0L;
            if (desc.ready && uuidSafe) {
                inUse = isRaidInUseByRunningVm(desc, disksDir) || isRaidDownloading(desc);
                usageBytes = worldSaveDir != null ? computeWorldSaveUsageBytes(worldSaveDir, desc.raidFsUuid) : 0L;
            }
            String capText = ItemLargeHdd.formatByteSize(desc.totalCapacityBytes);
            String displayName = "RAID #" + (i + 1);
            String tierInfo = desc.filledSlots + "/3 HDDs / " + capText;
            out.add(
                new PacketDataEraserState.TargetInfo(
                    true,
                    desc.raidFsUuid,
                    displayName,
                    desc.label,
                    tierInfo,
                    desc.raidFsUuid,
                    desc.totalCapacityBytes,
                    usageBytes,
                    desc.filledSlots,
                    true,
                    desc.ready && uuidSafe,
                    inUse,
                    desc.x,
                    desc.y,
                    desc.z));
        }
        return out;
    }

    private PacketDataEraserState.TargetInfo buildLocalHddTargetInfo(File worldSaveDir, File disksDir) {
        if (hddStack == null || !isSupportedHdd(hddStack)) {
            return new PacketDataEraserState.TargetInfo(
                false,
                TARGET_LOCAL_HDD,
                "",
                "",
                "",
                "",
                0L,
                0L,
                0,
                false,
                false,
                false,
                0,
                0,
                0);
        }
        String displayName = describeHddDisplayName(hddStack);
        String tierInfo = describeHddTierInfo(hddStack);
        long capacityBytes = computeHddCapacityBytes(hddStack);
        String label = readHddLabel(hddStack);
        String rawUuid = readHddAddress(hddStack);
        String safeUuid = isSafeUuid(rawUuid) ? rawUuid : "";
        boolean hasInvalidUuid = rawUuid != null && !rawUuid.isEmpty() && !isSafeUuid(rawUuid);

        boolean inUse = false;
        long usageBytes = 0L;
        if (!safeUuid.isEmpty()) {
            inUse = isUuidInUseByRunningVm(safeUuid, disksDir)
                || TileEntityDataDownloader.isTargetUuidDownloading(safeUuid);
            usageBytes = worldSaveDir != null ? computeWorldSaveUsageBytes(worldSaveDir, safeUuid) : 0L;
        }
        return new PacketDataEraserState.TargetInfo(
            false,
            TARGET_LOCAL_HDD,
            displayName,
            label != null ? label : "",
            tierInfo,
            rawUuid != null ? rawUuid : "",
            capacityBytes,
            usageBytes,
            1,
            true,
            !hasInvalidUuid,
            inUse,
            0,
            0,
            0);
    }

    // -------------------------------------------------------------------------
    // Core Erasure Execution (GUI + OC Component API)
    // -------------------------------------------------------------------------

    /**
     * Erases either the local HDD in slot {@code 0} ({@code targetId == "" / null / "local"}) or
     * a network-connected OpenComputers RAID identified by {@code targetId}, deleting all
     * world-save data under {@code <worldSave>/opencomputers/} and
     * {@code <worldSave>/ocriscv/disks/} and resetting disk/RAID state cleanly.
     */
    public EraseResult eraseTarget(String targetId) {
        String normalized = normalizeTargetId(targetId);
        if (normalized.isEmpty()) {
            return eraseInsertedHdd();
        }
        return eraseConnectedRaid(normalized);
    }

    /**
     * GUI entry point requiring explicit client two-step confirmation flag {@code confirmed == true}.
     */
    public EraseResult eraseTargetFromGui(String targetId, boolean confirmed) {
        if (!confirmed) {
            return failAndRecord(STATUS_KEY_UNCONFIRMED, "", "Erase cancelled: confirmation required");
        }
        return eraseTarget(targetId);
    }

    /** Records a harmless refresh status update for GUI sync. */
    public void recordRefreshedStatus() {
        setStatus(STATUS_KEY_REFRESHED, "", "Refreshed target & disk usage");
    }

    private EraseResult eraseInsertedHdd() {
        if (hddStack == null || !isSupportedHdd(hddStack)) {
            return failAndRecord(
                STATUS_KEY_NO_HDD,
                "",
                "Insert an OpenComputers HDD (vanilla T1-T3 or Large HDD) or select a connected RAID");
        }

        String rawUuid = readHddAddress(hddStack);
        boolean hasUuid = rawUuid != null && !rawUuid.isEmpty();
        if (hasUuid && !isSafeUuid(rawUuid)) {
            return failAndRecord(STATUS_KEY_INVALID_UUID, "", "Invalid disk UUID (rejected for safety)");
        }

        File worldSaveDir = resolveWorldSaveDir(worldObj);
        if (hasUuid && worldSaveDir == null) {
            return failAndRecord(STATUS_KEY_NO_WORLD_DIR, "", "Unable to resolve world save directory");
        }
        File disksDir = worldSaveDir != null ? new File(new File(worldSaveDir, "ocriscv"), "disks") : null;

        if (hasUuid) {
            if (isUuidInUseByRunningVm(rawUuid, disksDir)) {
                return failAndRecord(
                    STATUS_KEY_VM_IN_USE,
                    "",
                    "Cannot erase: disk/RAID is in use by a running VM");
            }
            if (TileEntityDataDownloader.isTargetUuidDownloading(rawUuid)) {
                return failAndRecord(
                    STATUS_KEY_DOWNLOAD_IN_USE,
                    "",
                    "Cannot erase: disk/RAID is currently being written by a Data Downloader");
            }
        }

        if (!hasPower(ERASE_ENERGY_COST) || !consumePower(ERASE_ENERGY_COST)) {
            return failAndRecord(
                STATUS_KEY_NO_POWER,
                String.valueOf(Math.round(ERASE_ENERGY_COST)),
                "Insufficient OC power (need " + Math.round(ERASE_ENERGY_COST) + " OC)");
        }

        DeletionResult delRes = new DeletionResult(true, 0, 0L, "");
        if (hasUuid) {
            delRes = deleteWorldSaveDataForUuid(worldSaveDir, rawUuid);
            if (!delRes.allDeleted) {
                return failAndRecord(
                    STATUS_KEY_DELETE_PARTIAL,
                    delRes.errorReason,
                    "Failed to delete all world-save files: " + delRes.errorReason);
            }
        }

        resetHddStackNbt(hddStack, hasUuid ? rawUuid : null);
        triggerEraseVisualAndSound();

        String freedStr = ItemLargeHdd.formatByteSize(delRes.freedBytes);
        String msg = "Erased HDD cleanly (freed " + freedStr + ")";
        setStatus(STATUS_KEY_ERASED_HDD, freedStr, msg);
        markDirty();
        syncBlockUpdate();
        notifyComparator();
        return new EraseResult(true, STATUS_KEY_ERASED_HDD, freedStr, msg, delRes.freedBytes, delRes.deletedFiles);
    }

    private EraseResult eraseConnectedRaid(String raidUuid) {
        if (!isSafeUuid(raidUuid)) {
            return failAndRecord(STATUS_KEY_INVALID_UUID, "", "Invalid RAID UUID (rejected for safety)");
        }

        OcRaidHelper.RaidDescriptor matchedRaid = null;
        List<OcRaidHelper.RaidDescriptor> raids = discoverConnectedRaids();
        for (int i = 0; i < raids.size(); i++) {
            OcRaidHelper.RaidDescriptor desc = raids.get(i);
            if (raidUuid.equals(desc.raidFsUuid)) {
                matchedRaid = desc;
                break;
            }
        }
        if (matchedRaid == null) {
            return failAndRecord(STATUS_KEY_RAID_NOT_FOUND, "", "Connected OC RAID not found");
        }
        if (!matchedRaid.ready) {
            String slotsArg = matchedRaid.filledSlots + "/3";
            return failAndRecord(
                STATUS_KEY_RAID_INCOMPLETE,
                slotsArg,
                "OC RAID is incomplete (" + slotsArg + " HDDs)");
        }

        File worldSaveDir = resolveWorldSaveDir(worldObj);
        if (worldSaveDir == null) {
            return failAndRecord(STATUS_KEY_NO_WORLD_DIR, "", "Unable to resolve world save directory");
        }
        File disksDir = new File(new File(worldSaveDir, "ocriscv"), "disks");

        if (isRaidInUseByRunningVm(matchedRaid, disksDir)) {
            return failAndRecord(STATUS_KEY_VM_IN_USE, "", "Cannot erase: disk/RAID is in use by a running VM");
        }
        if (isRaidDownloading(matchedRaid)) {
            return failAndRecord(
                STATUS_KEY_DOWNLOAD_IN_USE,
                "",
                "Cannot erase: disk/RAID is currently being written by a Data Downloader");
        }

        if (!hasPower(ERASE_ENERGY_COST) || !consumePower(ERASE_ENERGY_COST)) {
            return failAndRecord(
                STATUS_KEY_NO_POWER,
                String.valueOf(Math.round(ERASE_ENERGY_COST)),
                "Insufficient OC power (need " + Math.round(ERASE_ENERGY_COST) + " OC)");
        }

        long usageBefore = computeWorldSaveUsageBytes(worldSaveDir, matchedRaid.raidFsUuid);

        // 1. Clear and flush the live OpenComputers RAID FileSystem / BufferedFileSystem first so
        // cached in-memory entries vanish immediately for Lua OC and never write back on world save.
        clearLiveRaidFileSystem(matchedRaid.raidHost);

        // 2. Permanently delete all world-save files under <world>/opencomputers/<raidUuid>* and
        // <world>/ocriscv/disks/<raidUuid>.svhd* (plus legacy .img / .vhd).
        DeletionResult delRes = deleteWorldSaveDataForUuid(worldSaveDir, matchedRaid.raidFsUuid);
        if (!delRes.allDeleted) {
            return failAndRecord(
                STATUS_KEY_DELETE_PARTIAL,
                delRes.errorReason,
                "Failed to delete all RAID world-save files: " + delRes.errorReason);
        }

        // Recreate empty <world>/opencomputers/<raidUuid>/ directory when the live OC Raid still
        // holds an active filesystem, so FileInputStreamFileSystem.list("/") returns new String[0]
        // instead of throwing FileNotFoundException on Raid.onItemRemoved() while keeping
        // worldSaveUsageBytes == 0.
        if (extractRaidOcFileSystem(matchedRaid.raidHost) != null) {
            File ocFsDir = new File(new File(worldSaveDir, "opencomputers"), matchedRaid.raidFsUuid);
            if (!ocFsDir.exists()) {
                ocFsDir.mkdirs();
            }
        }

        // 3. Reset RAID label to factory default and sync TileEntity state.
        OcRaidHelper.setRaidLabel(matchedRaid.raidHost, DEFAULT_RAID_LABEL);
        triggerEraseVisualAndSound();

        long usageAfter = computeWorldSaveUsageBytes(worldSaveDir, matchedRaid.raidFsUuid);
        long totalFreed = Math.max(delRes.freedBytes, Math.max(0L, usageBefore - usageAfter));
        String freedStr = ItemLargeHdd.formatByteSize(totalFreed);
        String msg = "Erased OC RAID cleanly (freed " + freedStr + ")";
        setStatus(STATUS_KEY_ERASED_RAID, freedStr, msg);
        markDirty();
        syncBlockUpdate();
        notifyComparator();
        return new EraseResult(true, STATUS_KEY_ERASED_RAID, freedStr, msg, totalFreed, delRes.deletedFiles);
    }

    private EraseResult failAndRecord(String statusKey, String statusArg, String message) {
        setStatus(statusKey, statusArg, message);
        syncBlockUpdate();
        return new EraseResult(false, statusKey, statusArg, message, 0L, 0);
    }

    private void setStatus(String statusKey, String statusArg, String message) {
        this.lastStatusKey = (statusKey != null && !statusKey.isEmpty()) ? statusKey : STATUS_KEY_READY;
        this.lastStatusArg = statusArg != null ? statusArg : "";
        this.lastStatus = (message != null && !message.isEmpty()) ? message : "Ready";
    }

    private void triggerEraseVisualAndSound() {
        this.activeFlashTicks = ACTIVE_FLASH_TICKS;
        if (worldObj != null && !worldObj.isRemote) {
            worldObj.playSoundEffect(xCoord + 0.5D, yCoord + 0.5D, zCoord + 0.5D, "random.fizz", 0.55F, 0.85F);
        }
    }

    // -------------------------------------------------------------------------
    // Security Validation, World-Save Usage & Deletion Helpers
    // -------------------------------------------------------------------------

    /**
     * Validates that {@code candidate} matches the strict safe UUID regex
     * ({@code ^[0-9a-fA-F][0-9a-fA-F-]{0,63}$}), rejecting path traversal, dots, slashes, and
     * whitespace.
     */
    public static boolean isSafeUuid(String candidate) {
        return candidate != null && SAFE_UUID_PATTERN.matcher(candidate)
            .matches();
    }

    /**
     * Verifies via canonical path comparison that {@code target} resolves strictly inside
     * {@code baseDir} (never equal to {@code baseDir} and never escaping via {@code ..} or
     * symlinks).
     */
    public static boolean isStrictlyInsideDirectory(File baseDir, File target) {
        if (baseDir == null || target == null) {
            return false;
        }
        try {
            File canonicalBase = baseDir.getCanonicalFile();
            File canonicalTarget = target.getCanonicalFile();
            if (canonicalTarget.equals(canonicalBase)) {
                return false;
            }
            Path basePath = canonicalBase.toPath();
            Path targetPath = canonicalTarget.toPath();
            return targetPath.startsWith(basePath);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Computes exact total bytes currently persisted inside {@code worldSaveDir} for {@code uuid}
     * across {@code opencomputers/<uuid>/}, {@code opencomputers/<uuid>.bin}, and
     * {@code ocriscv/disks/<uuid>.svhd*} (plus {@code .img} / {@code .vhd}).
     */
    public static long computeWorldSaveUsageBytes(File worldSaveDir, String uuid) {
        if (worldSaveDir == null || !isSafeUuid(uuid)) {
            return 0L;
        }
        long total = 0L;

        File ocDir = new File(worldSaveDir, "opencomputers");
        if (ocDir.isDirectory()) {
            File ocEntry = new File(ocDir, uuid);
            if (ocEntry.exists() && !Files.isSymbolicLink(ocEntry.toPath())
                && isStrictlyInsideDirectory(ocDir, ocEntry)) {
                if (ocEntry.isDirectory()) {
                    total += computeDirectorySizeSecurely(ocDir, ocEntry, 0);
                } else if (ocEntry.isFile()) {
                    total += Math.max(0L, ocEntry.length());
                }
            }
            File ocUnmanaged = new File(ocDir, uuid + ".bin");
            if (ocUnmanaged.isFile() && !Files.isSymbolicLink(ocUnmanaged.toPath())
                && isStrictlyInsideDirectory(ocDir, ocUnmanaged)) {
                total += Math.max(0L, ocUnmanaged.length());
            }
        }

        File disksDir = new File(new File(worldSaveDir, "ocriscv"), "disks");
        if (disksDir.isDirectory()) {
            File[] files = disksDir.listFiles();
            if (files != null) {
                for (int i = 0; i < files.length; i++) {
                    File f = files[i];
                    if (f == null || !f.isFile() || Files.isSymbolicLink(f.toPath())) {
                        continue;
                    }
                    if (!matchesDiskArtifactFilename(f.getName(), uuid)) {
                        continue;
                    }
                    if (isStrictlyInsideDirectory(disksDir, f)) {
                        total += Math.max(0L, f.length());
                    }
                }
            }
        }
        return total;
    }

    /**
     * Permanently deletes all world-save data belonging to {@code uuid} inside {@code worldSaveDir}:
     * <ul>
     * <li>{@code <world>/opencomputers/<uuid>/} (recursive) and {@code <world>/opencomputers/<uuid>.bin}</li>
     * <li>{@code <world>/ocriscv/disks/<uuid>.svhd}, {@code .svhd.tmp}, {@code .svhd.bak},
     * {@code .svhd.*}, {@code .img}, and {@code .vhd}</li>
     * </ul>
     *
     * <p>
     * Refuses to delete anything if {@code uuid} fails {@link #isSafeUuid(String)} or if any
     * resolved canonical path escapes its expected parent directory.
     */
    public static DeletionResult deleteWorldSaveDataForUuid(File worldSaveDir, String uuid) {
        if (worldSaveDir == null) {
            return new DeletionResult(false, 0, 0L, "World save directory unavailable");
        }
        if (!isSafeUuid(uuid)) {
            return new DeletionResult(false, 0, 0L, "Unsafe UUID rejected");
        }

        boolean allOk = true;
        int deletedFiles = 0;
        long freedBytes = 0L;
        String firstErr = "";

        // 1. Delete <world>/opencomputers/<uuid>/ (or file) and <uuid>.bin
        File ocDir = new File(worldSaveDir, "opencomputers");
        if (ocDir.isDirectory()) {
            File ocEntry = new File(ocDir, uuid);
            if (ocEntry.exists() || Files.isSymbolicLink(ocEntry.toPath())) {
                if (Files.isSymbolicLink(ocEntry.toPath())) {
                    allOk = false;
                    firstErr = "Refused symlink inside opencomputers";
                } else if (!isStrictlyInsideDirectory(ocDir, ocEntry)) {
                    allOk = false;
                    firstErr = "Path traversal rejected in opencomputers";
                } else if (ocEntry.isDirectory()) {
                    long[] counters = new long[2]; // [0]=files, [1]=bytes
                    if (!deleteDirectorySecurely(ocDir, ocEntry, counters, 0)) {
                        allOk = false;
                        firstErr = "Unable to delete opencomputers/" + uuid;
                    }
                    deletedFiles += (int) counters[0];
                    freedBytes += counters[1];
                } else {
                    long len = Math.max(0L, ocEntry.length());
                    if (ocEntry.delete()) {
                        deletedFiles++;
                        freedBytes += len;
                    } else {
                        allOk = false;
                        firstErr = "Unable to delete " + ocEntry.getName();
                    }
                }
            }

            File ocUnmanaged = new File(ocDir, uuid + ".bin");
            if (ocUnmanaged.exists() || Files.isSymbolicLink(ocUnmanaged.toPath())) {
                if (Files.isSymbolicLink(ocUnmanaged.toPath()) || !isStrictlyInsideDirectory(ocDir, ocUnmanaged)) {
                    allOk = false;
                    if (firstErr.isEmpty()) {
                        firstErr = "Unsafe unmanaged drive path rejected";
                    }
                } else if (ocUnmanaged.isFile()) {
                    long len = Math.max(0L, ocUnmanaged.length());
                    if (ocUnmanaged.delete()) {
                        deletedFiles++;
                        freedBytes += len;
                    } else {
                        allOk = false;
                        if (firstErr.isEmpty()) {
                            firstErr = "Unable to delete " + ocUnmanaged.getName();
                        }
                    }
                }
            }
        }

        // 2. Delete <world>/ocriscv/disks/<uuid>.svhd* / .img / .vhd
        File disksDir = new File(new File(worldSaveDir, "ocriscv"), "disks");
        if (disksDir.isDirectory()) {
            File[] files = disksDir.listFiles();
            if (files != null) {
                for (int i = 0; i < files.length; i++) {
                    File f = files[i];
                    if (f == null || !matchesDiskArtifactFilename(f.getName(), uuid)) {
                        continue;
                    }
                    if (Files.isSymbolicLink(f.toPath()) || !isStrictlyInsideDirectory(disksDir, f)) {
                        allOk = false;
                        if (firstErr.isEmpty()) {
                            firstErr = "Unsafe disk file path rejected: " + f.getName();
                        }
                        continue;
                    }
                    if (f.isFile()) {
                        long len = Math.max(0L, f.length());
                        if (f.delete()) {
                            deletedFiles++;
                            freedBytes += len;
                        } else {
                            allOk = false;
                            if (firstErr.isEmpty()) {
                                firstErr = "Unable to delete " + f.getName();
                            }
                        }
                    }
                }
            }
        }

        return new DeletionResult(allOk, deletedFiles, freedBytes, firstErr);
    }

    static boolean matchesDiskArtifactFilename(String fileName, String uuid) {
        if (fileName == null || uuid == null || uuid.isEmpty()) {
            return false;
        }
        if (fileName.equals(uuid + ".svhd") || fileName.equals(uuid + ".svhd.tmp")
            || fileName.equals(uuid + ".svhd.bak")
            || fileName.equals(uuid + ".img")
            || fileName.equals(uuid + ".vhd")) {
            return true;
        }
        return fileName.startsWith(uuid + ".svhd.");
    }

    private static long computeDirectorySizeSecurely(File baseDir, File dir, int depth) {
        if (depth > 64 || dir == null || !dir.isDirectory() || Files.isSymbolicLink(dir.toPath())
            || !isStrictlyInsideDirectory(baseDir, dir)) {
            return 0L;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return 0L;
        }
        long total = 0L;
        for (int i = 0; i < children.length; i++) {
            File child = children[i];
            if (child == null || Files.isSymbolicLink(child.toPath()) || !isStrictlyInsideDirectory(baseDir, child)) {
                continue;
            }
            if (child.isDirectory()) {
                total += computeDirectorySizeSecurely(baseDir, child, depth + 1);
            } else if (child.isFile()) {
                total += Math.max(0L, child.length());
            }
        }
        return total;
    }

    private static boolean deleteDirectorySecurely(File baseDir, File dir, long[] counters, int depth) {
        if (depth > 64 || dir == null || !isStrictlyInsideDirectory(baseDir, dir)) {
            return false;
        }
        if (Files.isSymbolicLink(dir.toPath())) {
            try {
                Files.deleteIfExists(dir.toPath());
                counters[0]++;
                return true;
            } catch (IOException e) {
                return false;
            }
        }
        boolean ok = true;
        File[] children = dir.listFiles();
        if (children != null) {
            for (int i = 0; i < children.length; i++) {
                File child = children[i];
                if (child == null) {
                    continue;
                }
                if (Files.isSymbolicLink(child.toPath())) {
                    // Never follow symlinks inside OC save directories; remove link itself only if parent is safe.
                    try {
                        Files.deleteIfExists(child.toPath());
                        counters[0]++;
                    } catch (IOException e) {
                        ok = false;
                    }
                    continue;
                }
                if (!isStrictlyInsideDirectory(baseDir, child)) {
                    ok = false;
                    continue;
                }
                if (child.isDirectory()) {
                    if (!deleteDirectorySecurely(baseDir, child, counters, depth + 1)) {
                        ok = false;
                    }
                } else {
                    long len = Math.max(0L, child.length());
                    if (child.delete()) {
                        counters[0]++;
                        counters[1] += len;
                    } else {
                        ok = false;
                    }
                }
            }
        }
        if (!dir.delete()) {
            ok = false;
        }
        return ok;
    }

    // -------------------------------------------------------------------------
    // Post-Erase Clean Reset (HDD NBT & Live OC RAID FileSystem)
    // -------------------------------------------------------------------------

    /**
     * Resets an erased HDD {@link ItemStack}'s NBT cleanly: clears {@code oc:fs.label},
     * {@code ocriscv:image}, and {@code oc:data.fs} (cached used capacity/handles) while
     * preserving a clean {@code oc:data.node.address} UUID when valid.
     */
    public static void resetHddStackNbt(ItemStack stack, String preservedUuid) {
        if (stack == null || !stack.hasTagCompound()) {
            return;
        }
        NBTTagCompound root = stack.getTagCompound();
        if (root.hasKey(DriverLargeHdd.LABEL_TAG)) {
            root.removeTag(DriverLargeHdd.LABEL_TAG);
        }
        if (root.hasKey(DriverLargeHdd.OC_DATA_TAG, 10)) {
            NBTTagCompound data = root.getCompoundTag(DriverLargeHdd.OC_DATA_TAG);
            if (data.hasKey(DriverLargeHdd.LABEL_TAG)) {
                data.removeTag(DriverLargeHdd.LABEL_TAG);
            }
            if (data.hasKey(DriverLargeHdd.IMAGE_TAG)) {
                data.removeTag(DriverLargeHdd.IMAGE_TAG);
            }
            if (data.hasKey(DriverLargeHdd.FS_TAG)) {
                data.removeTag(DriverLargeHdd.FS_TAG);
            }
            if (preservedUuid != null && isSafeUuid(preservedUuid)) {
                NBTTagCompound cleanNode = new NBTTagCompound();
                cleanNode.setString(DriverLargeHdd.ADDRESS_TAG, preservedUuid);
                data.setTag(DriverLargeHdd.NODE_TAG, cleanNode);
            } else if (data.hasKey(DriverLargeHdd.NODE_TAG)) {
                data.removeTag(DriverLargeHdd.NODE_TAG);
            }
        }
    }

    /**
     * Closes open file handles, recursively clears all files and directories from a connected
     * OpenComputers RAID's live {@link li.cil.oc.api.fs.FileSystem}, and flushes any buffered
     * deletions ({@code Buffered.saveFiles()}) so Lua OC immediately observes an empty RAID with
     * {@code spaceUsed() == 0} and zero files get re-written on subsequent world saves.
     */
    static void clearLiveRaidFileSystem(Object raidHost) {
        if (raidHost == null) {
            return;
        }
        li.cil.oc.api.fs.FileSystem ocFs = extractRaidOcFileSystem(raidHost);
        if (ocFs == null) {
            return;
        }
        synchronized (ocFs) {
            try {
                ocFs.close();
            } catch (Throwable ignored) {}

            // Wait briefly for any in-flight OC Buffered async save before clearing & flushing
            awaitPendingBufferedSave(ocFs);

            try {
                if (!ocFs.isReadOnly()) {
                    clearOcFileSystemRoot(ocFs);
                    String[] remaining = ocFs.list("");
                    if (remaining == null || remaining.length == 0) {
                        resetCapacityUsedIfEmpty(ocFs);
                    }
                }
            } catch (Throwable t) {
                OcRiscVMod.LOG.warn("Error clearing live OC RAID filesystem entries", t);
            }

            // Flush BufferedFileSystem deletions so OC drops fileRoot() and clears pending state
            try {
                Method saveFiles = ocFs.getClass()
                    .getMethod("saveFiles");
                saveFiles.invoke(ocFs);
            } catch (NoSuchMethodException ignored) {
                // Non-buffered FileSystem implementation (e.g. direct/in-memory test stub)
            } catch (Throwable t) {
                OcRiscVMod.LOG.warn("Error flushing live OC RAID BufferedFileSystem", t);
            }
        }
    }

    private static void resetCapacityUsedIfEmpty(Object ocFs) {
        try {
            Method setUsed = ocFs.getClass()
                .getMethod("li$cil$oc$server$fs$Capacity$$used_$eq", long.class);
            setUsed.invoke(ocFs, Long.valueOf(0L));
        } catch (Throwable ignored) {
            // Non-Capacity FileSystem implementation; no-op.
        }
    }

    private static void awaitPendingBufferedSave(Object ocFs) {
        try {
            Object savingOpt = invokeNoArg(ocFs, "li$cil$oc$server$fs$Buffered$$saving");
            Object savingObj = OcRaidHelper.unwrapScalaOption(savingOpt);
            if (savingObj instanceof Future<?>) {
                ((Future<?>) savingObj).get(2L, TimeUnit.SECONDS);
            }
        } catch (Throwable ignored) {}
    }

    private static void clearOcFileSystemRoot(li.cil.oc.api.fs.FileSystem fs) {
        String[] rootEntries = fs.list("");
        String base = "";
        if (rootEntries == null) {
            rootEntries = fs.list("/");
            base = "/";
        }
        if (rootEntries == null || rootEntries.length == 0) {
            return;
        }
        clearOcFileSystemEntries(fs, base, rootEntries, 0);
    }

    private static void clearOcFileSystemEntries(li.cil.oc.api.fs.FileSystem fs, String dirPath, String[] entries,
        int depth) {
        if (entries == null || depth > 64) {
            return;
        }
        String prefix;
        if (dirPath == null || dirPath.isEmpty() || "/".equals(dirPath)) {
            prefix = "";
        } else {
            prefix = dirPath.endsWith("/") ? dirPath : (dirPath + "/");
        }
        for (int i = 0; i < entries.length; i++) {
            String raw = entries[i];
            if (raw == null || raw.isEmpty()) {
                continue;
            }
            boolean trailingSlash = raw.endsWith("/");
            String cleanName = trailingSlash ? raw.substring(0, raw.length() - 1) : raw;
            if (cleanName.isEmpty() || ".".equals(cleanName) || "..".equals(cleanName)) {
                continue;
            }
            String childPath = prefix.isEmpty() ? cleanName : (prefix + cleanName);
            if (trailingSlash || fs.isDirectory(childPath)) {
                String[] subEntries = fs.list(childPath);
                if (subEntries != null && subEntries.length > 0) {
                    clearOcFileSystemEntries(fs, childPath, subEntries, depth + 1);
                }
            }
            fs.delete(childPath);
        }
    }

    private static li.cil.oc.api.fs.FileSystem extractRaidOcFileSystem(Object raidHost) {
        Object fsComp = OcRaidHelper.unwrapScalaOption(invokeNoArg(raidHost, "filesystem"));
        if (fsComp instanceof li.cil.oc.api.fs.FileSystem) {
            return (li.cil.oc.api.fs.FileSystem) fsComp;
        }
        if (fsComp != null) {
            Object fsObj = invokeNoArg(fsComp, "fileSystem");
            if (fsObj instanceof li.cil.oc.api.fs.FileSystem) {
                return (li.cil.oc.api.fs.FileSystem) fsObj;
            }
        }
        Object direct = invokeNoArg(raidHost, "fileSystem");
        if (direct instanceof li.cil.oc.api.fs.FileSystem) {
            return (li.cil.oc.api.fs.FileSystem) direct;
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Running VM & Downloader Concurrency Guards
    // -------------------------------------------------------------------------

    private static boolean isUuidInUseByRunningVm(String uuid, File disksDir) {
        if (!isSafeUuid(uuid)) {
            return false;
        }
        File svhd = disksDir != null ? new File(disksDir, uuid + ".svhd") : null;
        return RiscVArchitecture.isDiskInUseByRunningVm(uuid, svhd);
    }

    private static boolean isRaidInUseByRunningVm(OcRaidHelper.RaidDescriptor desc, File disksDir) {
        if (desc == null) {
            return false;
        }
        if (isUuidInUseByRunningVm(desc.raidFsUuid, disksDir)) {
            return true;
        }
        ItemStack[] members = readRaidMemberStacks(desc.raidHost);
        for (int i = 0; i < members.length; i++) {
            String memberUuid = readHddAddress(members[i]);
            if (isSafeUuid(memberUuid) && isUuidInUseByRunningVm(memberUuid, disksDir)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRaidDownloading(OcRaidHelper.RaidDescriptor desc) {
        if (desc == null) {
            return false;
        }
        if (TileEntityDataDownloader.isTargetUuidDownloading(desc.raidFsUuid)) {
            return true;
        }
        ItemStack[] members = readRaidMemberStacks(desc.raidHost);
        for (int i = 0; i < members.length; i++) {
            String memberUuid = readHddAddress(members[i]);
            if (isSafeUuid(memberUuid) && TileEntityDataDownloader.isTargetUuidDownloading(memberUuid)) {
                return true;
            }
        }
        return false;
    }

    private static ItemStack[] readRaidMemberStacks(Object raidHost) {
        if (raidHost == null) {
            return new ItemStack[0];
        }
        if (raidHost instanceof OcRaidHelper.RaidHostAdapter) {
            OcRaidHelper.RaidHostAdapter adapter = (OcRaidHelper.RaidHostAdapter) raidHost;
            int n = Math.max(0, Math.min(16, adapter.getRaidSlotCount()));
            ItemStack[] stacks = new ItemStack[n];
            for (int i = 0; i < n; i++) {
                stacks[i] = adapter.getRaidStackInSlot(i);
            }
            return stacks;
        }
        if (raidHost instanceof IInventory) {
            IInventory inv = (IInventory) raidHost;
            int n = Math.max(0, Math.min(16, inv.getSizeInventory()));
            ItemStack[] stacks = new ItemStack[n];
            for (int i = 0; i < n; i++) {
                stacks[i] = inv.getStackInSlot(i);
            }
            return stacks;
        }
        Object rawItems = invokeNoArg(raidHost, "items");
        if (rawItems instanceof Object[]) {
            Object[] arr = (Object[]) rawItems;
            int n = Math.min(16, arr.length);
            ItemStack[] stacks = new ItemStack[n];
            for (int i = 0; i < n; i++) {
                Object unwrapped = OcRaidHelper.unwrapScalaOption(arr[i]);
                stacks[i] = unwrapped instanceof ItemStack ? (ItemStack) unwrapped : null;
            }
            return stacks;
        }
        return new ItemStack[0];
    }

    // -------------------------------------------------------------------------
    // HDD Inspection (Both ItemLargeHdd and Vanilla OC HardDiskDrive T1/T2/T3)
    // -------------------------------------------------------------------------

    /**
     * Returns {@code true} if {@code stack} is an accepted hard disk drive: either an
     * {@link ItemLargeHdd} (128 MB .. 64 GB) or a vanilla OpenComputers {@code HardDiskDrive}
     * (T1/T2/T3). Rejects floppies, optical discs, RAM, and arbitrary items.
     */
    public static boolean isSupportedHdd(ItemStack stack) {
        if (stack == null || stack.getItem() == null) {
            return false;
        }
        if (stack.getItem() instanceof ItemLargeHdd) {
            return true;
        }
        return isVanillaOcHardDiskDrive(stack);
    }

    public static boolean isVanillaOcHardDiskDrive(ItemStack stack) {
        if (stack == null || stack.getItem() == null) {
            return false;
        }
        Item item = stack.getItem();
        Class<?> testOverride = additionalHddItemClassForTest;
        if (testOverride != null && testOverride.isInstance(item)) {
            return true;
        }
        if (isOcDelegator(item)) {
            Object sub = OcRaidHelper.unwrapScalaOption(invokeSingleArg(item, "subItem", ItemStack.class, stack));
            if (sub != null && isOcHardDiskDriveSubItem(sub)) {
                return true;
            }
        }
        try {
            ItemInfo info = Items.get(stack);
            if (info != null) {
                if (info.equals(Items.get("hdd1")) || info.equals(Items.get("hdd2"))
                    || info.equals(Items.get("hdd3"))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static long computeHddCapacityBytes(ItemStack stack) {
        if (stack == null || stack.getItem() == null) {
            return 0L;
        }
        long cap = OcRaidHelper.computeHddStackCapacityBytes(stack);
        if (cap > 0L) {
            return cap;
        }
        try {
            ItemInfo info = Items.get(stack);
            if (info != null) {
                if (info.equals(Items.get("hdd1"))) {
                    return 1024L * 1024L;
                }
                if (info.equals(Items.get("hdd2"))) {
                    return 2L * 1024L * 1024L;
                }
                if (info.equals(Items.get("hdd3"))) {
                    return 4L * 1024L * 1024L;
                }
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    public static int resolveHddDisplayTier(ItemStack stack) {
        if (stack == null || stack.getItem() == null) {
            return 0;
        }
        Item item = stack.getItem();
        if (item instanceof ItemLargeHdd) {
            return ItemLargeHdd.getTier(stack)
                .getDisplayTier();
        }
        if (isOcDelegator(item)) {
            Object sub = OcRaidHelper.unwrapScalaOption(invokeSingleArg(item, "subItem", ItemStack.class, stack));
            if (sub != null && isOcHardDiskDriveSubItem(sub)) {
                Object rawTier = invokeNoArg(sub, "tier");
                if (rawTier instanceof Number) {
                    return ((Number) rawTier).intValue() + 1;
                }
            }
        }
        Object directTier = invokeNoArg(item, "tier");
        if (directTier instanceof Number) {
            return ((Number) directTier).intValue() + 1;
        }
        try {
            ItemInfo info = Items.get(stack);
            if (info != null) {
                if (info.equals(Items.get("hdd1"))) {
                    return 1;
                }
                if (info.equals(Items.get("hdd2"))) {
                    return 2;
                }
                if (info.equals(Items.get("hdd3"))) {
                    return 3;
                }
            }
        } catch (Throwable ignored) {}
        return 1;
    }

    public static String describeHddDisplayName(ItemStack stack) {
        if (stack == null || stack.getItem() == null) {
            return "";
        }
        if (stack.getItem() instanceof ItemLargeHdd) {
            HddTier tier = ItemLargeHdd.getTier(stack);
            return "Large HDD (" + tier.getDisplayCapacity() + ")";
        }
        int displayTier = resolveHddDisplayTier(stack);
        long cap = computeHddCapacityBytes(stack);
        if (cap > 0L) {
            return "OC HDD T" + displayTier + " (" + ItemLargeHdd.formatByteSize(cap) + ")";
        }
        return "OC HDD (Tier " + displayTier + ")";
    }

    public static String describeHddTierInfo(ItemStack stack) {
        if (stack == null || stack.getItem() == null) {
            return "";
        }
        if (stack.getItem() instanceof ItemLargeHdd) {
            HddTier tier = ItemLargeHdd.getTier(stack);
            return "Tier " + tier.getDisplayTier() + " / " + tier.getDisplayCapacity();
        }
        int displayTier = resolveHddDisplayTier(stack);
        long cap = computeHddCapacityBytes(stack);
        return "Tier " + displayTier + " / " + (cap > 0L ? ItemLargeHdd.formatByteSize(cap) : "?");
    }

    /** Reads {@code oc:data.node.address} without mutating the stack. */
    public static String readHddAddress(ItemStack stack) {
        return DriverLargeHdd.getAddress(stack);
    }

    /** Reads {@code oc:data.oc:fs.label} (falling back to root {@code oc:fs.label}) without mutating the stack. */
    public static String readHddLabel(ItemStack stack) {
        String label = DriverLargeHdd.getLabel(stack);
        if (label != null && !label.isEmpty()) {
            return label;
        }
        if (stack != null && stack.hasTagCompound()) {
            NBTTagCompound root = stack.getTagCompound();
            if (root.hasKey(DriverLargeHdd.LABEL_TAG)) {
                String rootLabel = root.getString(DriverLargeHdd.LABEL_TAG);
                if (rootLabel != null && !rootLabel.isEmpty()) {
                    return rootLabel;
                }
            }
        }
        return null;
    }

    public static File resolveWorldSaveDir(World world) {
        File override = worldSaveDirOverrideForTest;
        if (override != null) {
            return override;
        }
        try {
            File saveRoot = DimensionManager.getCurrentSaveRootDirectory();
            if (saveRoot != null) {
                return saveRoot;
            }
        } catch (Throwable ignored) {}
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && server.worldServers != null
                && server.worldServers.length > 0
                && server.worldServers[0] != null
                && server.worldServers[0].getSaveHandler() != null) {
                File worldDir = server.worldServers[0].getSaveHandler()
                    .getWorldDirectory();
                if (worldDir != null) {
                    return worldDir;
                }
            }
        } catch (Throwable ignored) {}
        if (world != null && world.getSaveHandler() != null) {
            File worldDir = world.getSaveHandler()
                .getWorldDirectory();
            if (worldDir != null) {
                return worldDir;
            }
        }
        return null;
    }

    private static String normalizeTargetId(String targetId) {
        if (targetId == null) {
            return TARGET_LOCAL_HDD;
        }
        String trimmed = targetId.trim();
        if (trimmed.isEmpty() || "local".equalsIgnoreCase(trimmed) || "hdd".equalsIgnoreCase(trimmed)) {
            return TARGET_LOCAL_HDD;
        }
        return trimmed;
    }

    private boolean hasPower(double amount) {
        if (eraserNode == null) {
            return false;
        }
        double avail = eraserNode.network() != null ? eraserNode.globalBuffer() : eraserNode.localBuffer();
        return avail >= amount;
    }

    private boolean consumePower(double amount) {
        if (eraserNode == null) {
            return false;
        }
        if (amount <= 0.0D) {
            return true;
        }
        return eraserNode.tryChangeBuffer(-amount);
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
        if (worldObj != null && worldObj.isRemote) {
            return;
        }
        if (!addedToNetwork && worldObj != null) {
            addedToNetwork = true;
            Network.joinOrCreateNetwork(this);
        }
        if (activeFlashTicks > 0) {
            activeFlashTicks--;
            if (activeFlashTicks == 0) {
                syncBlockUpdate();
                notifyComparator();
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
        if (eraserNode != null) {
            eraserNode.remove();
        }
        addedToNetwork = false;
    }

    @Override
    public Node node() {
        return eraserNode;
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
    // OpenComputers Component Callbacks ("data_eraser")
    // -------------------------------------------------------------------------

    @Callback(
        doc = "function():table -- Lists erasable targets (local HDD slot and connected OpenComputers RAIDs) with world-save disk usage.")
    public Object[] listTargets(Context context, Arguments args) {
        List<PacketDataEraserState.TargetInfo> infos = buildTargetInfoList();
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>(infos.size());
        for (int i = 0; i < infos.size(); i++) {
            PacketDataEraserState.TargetInfo t = infos.get(i);
            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("id", t.targetId);
            row.put("type", t.isRaid ? "raid" : "local_hdd");
            row.put("name", t.displayName);
            row.put("label", t.label);
            row.put("tier", t.tierInfo);
            row.put("uuid", t.uuid);
            row.put("capacity", Long.valueOf(t.capacityBytes));
            row.put("worldSaveBytes", Long.valueOf(t.worldSaveBytes));
            row.put("present", Boolean.valueOf(t.present));
            row.put("ready", Boolean.valueOf(t.ready && !t.inUseByVm));
            row.put("inUseByVm", Boolean.valueOf(t.inUseByVm));
            if (t.isRaid) {
                row.put("filledSlots", Integer.valueOf(t.filledSlots));
                row.put("x", Integer.valueOf(t.rx));
                row.put("y", Integer.valueOf(t.ry));
                row.put("z", Integer.valueOf(t.rz));
            }
            result.add(row);
        }
        return new Object[] { result };
    }

    @Callback(doc = "function():table -- Returns current data eraser status, energy, and connected RAID count.")
    public Object[] getStatus(Context context, Arguments args) {
        Map<String, Object> info = new LinkedHashMap<String, Object>();
        info.put("active", Boolean.valueOf(isActivelyErasing()));
        info.put("status", getLastStatus());
        info.put("energy", Double.valueOf(getEnergyStored()));
        info.put("maxEnergy", Double.valueOf(getEnergyCapacity()));
        info.put("eraseCost", Double.valueOf(ERASE_ENERGY_COST));
        info.put("hasHdd", Boolean.valueOf(hddStack != null));
        info.put("raidCount", Integer.valueOf(discoverConnectedRaids().size()));
        return new Object[] { info };
    }

    @Callback(
        doc = "function([targetId:string]):boolean, string, number -- Permanently erases the inserted HDD or specified connected OC RAID and removes its world-save data.")
    public Object[] erase(Context context, Arguments args) {
        String target = TARGET_LOCAL_HDD;
        if (args != null && args.count() >= 1 && args.checkAny(0) != null) {
            target = args.optString(0, TARGET_LOCAL_HDD);
        }
        EraseResult res = eraseTarget(target);
        return new Object[] { Boolean.valueOf(res.success), res.message, Long.valueOf(res.freedBytes) };
    }

    // -------------------------------------------------------------------------
    // NBT & client synchronization
    // -------------------------------------------------------------------------

    @Override
    public void readFromNBT(NBTTagCompound nbt) {
        super.readFromNBT(nbt);
        if (nbt.hasKey(NBT_HDD, 10)) {
            hddStack = ItemStack.loadItemStackFromNBT(nbt.getCompoundTag(NBT_HDD));
        } else {
            hddStack = null;
        }
        if (nbt.hasKey(NBT_STATUS_KEY)) {
            lastStatusKey = nbt.getString(NBT_STATUS_KEY);
        }
        if (nbt.hasKey(NBT_STATUS_ARG)) {
            lastStatusArg = nbt.getString(NBT_STATUS_ARG);
        }
        if (nbt.hasKey(NBT_STATUS_TEXT)) {
            lastStatus = nbt.getString(NBT_STATUS_TEXT);
        }
        if (eraserNode != null && nbt.hasKey(NBT_NODE, 10)) {
            eraserNode.load(nbt.getCompoundTag(NBT_NODE));
        }
    }

    @Override
    public void writeToNBT(NBTTagCompound nbt) {
        super.writeToNBT(nbt);
        if (hddStack != null) {
            NBTTagCompound hddTag = new NBTTagCompound();
            hddStack.writeToNBT(hddTag);
            nbt.setTag(NBT_HDD, hddTag);
        }
        if (lastStatusKey != null && !lastStatusKey.isEmpty()) {
            nbt.setString(NBT_STATUS_KEY, lastStatusKey);
        }
        if (lastStatusArg != null && !lastStatusArg.isEmpty()) {
            nbt.setString(NBT_STATUS_ARG, lastStatusArg);
        }
        if (lastStatus != null && !lastStatus.isEmpty()) {
            nbt.setString(NBT_STATUS_TEXT, lastStatus);
        }
        if (eraserNode != null) {
            NBTTagCompound nodeTag = new NBTTagCompound();
            eraserNode.save(nodeTag);
            nbt.setTag(NBT_NODE, nodeTag);
        }
    }

    @Override
    public Packet getDescriptionPacket() {
        NBTTagCompound tag = new NBTTagCompound();
        tag.setBoolean(NBT_LOADED, hddStack != null);
        tag.setBoolean(NBT_ACTIVE, activeFlashTicks > 0);
        tag.setString(NBT_STATUS_KEY, getLastStatusKey());
        tag.setString(NBT_STATUS_ARG, getLastStatusArg());
        tag.setString(NBT_STATUS_TEXT, getLastStatus());
        return new S35PacketUpdateTileEntity(xCoord, yCoord, zCoord, 0, tag);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void onDataPacket(NetworkManager net, S35PacketUpdateTileEntity pkt) {
        NBTTagCompound tag = pkt.func_148857_g();
        if (tag == null) {
            return;
        }
        clientLoaded = tag.getBoolean(NBT_LOADED);
        clientActive = tag.getBoolean(NBT_ACTIVE);
        clientStatusKey = tag.getString(NBT_STATUS_KEY);
        clientStatusArg = tag.getString(NBT_STATUS_ARG);
        clientStatus = tag.getString(NBT_STATUS_TEXT);
        if (worldObj != null) {
            worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
        }
    }

    // -------------------------------------------------------------------------
    // ISidedInventory (accepts BOTH vanilla OC HardDiskDrive and ItemLargeHdd)
    // -------------------------------------------------------------------------

    @Override
    public int getSizeInventory() {
        return INVENTORY_SIZE;
    }

    @Override
    public ItemStack getStackInSlot(int slot) {
        return slot == SLOT_HDD ? hddStack : null;
    }

    @Override
    public ItemStack decrStackSize(int slot, int count) {
        if (slot != SLOT_HDD || hddStack == null || count <= 0) {
            return null;
        }
        ItemStack out;
        if (hddStack.stackSize <= count) {
            out = hddStack;
            hddStack = null;
        } else {
            out = hddStack.splitStack(count);
            if (hddStack.stackSize <= 0) {
                hddStack = null;
            }
        }
        markDirty();
        syncBlockUpdate();
        notifyComparator();
        return out;
    }

    @Override
    public ItemStack getStackInSlotOnClosing(int slot) {
        if (slot != SLOT_HDD || hddStack == null) {
            return null;
        }
        ItemStack out = hddStack;
        hddStack = null;
        return out;
    }

    @Override
    public void setInventorySlotContents(int slot, ItemStack stack) {
        if (slot != SLOT_HDD) {
            return;
        }
        if (stack != null && !isSupportedHdd(stack)) {
            return;
        }
        hddStack = stack;
        if (hddStack != null && hddStack.stackSize > getInventoryStackLimit()) {
            hddStack.stackSize = getInventoryStackLimit();
        }
        markDirty();
        syncBlockUpdate();
        notifyComparator();
    }

    @Override
    public String getInventoryName() {
        return "container.ocriscv.data_eraser";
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
        if (player == null) {
            return false;
        }
        if (worldObj != null && worldObj.getTileEntity(xCoord, yCoord, zCoord) != this) {
            return false;
        }
        return player.getDistanceSq(xCoord + 0.5D, yCoord + 0.5D, zCoord + 0.5D) <= 64.0D;
    }

    @Override
    public void openInventory() {}

    @Override
    public void closeInventory() {}

    @Override
    public boolean isItemValidForSlot(int slot, ItemStack stack) {
        return slot == SLOT_HDD && isSupportedHdd(stack);
    }

    @Override
    public int[] getAccessibleSlotsFromSide(int side) {
        return ACCESSIBLE_SLOTS;
    }

    @Override
    public boolean canInsertItem(int slot, ItemStack stack, int side) {
        return slot == SLOT_HDD && hddStack == null && isSupportedHdd(stack);
    }

    @Override
    public boolean canExtractItem(int slot, ItemStack stack, int side) {
        return slot == SLOT_HDD && hddStack != null;
    }

    // -------------------------------------------------------------------------
    // Reflection utilities (zero hard Scala / OC-internal compile dependencies)
    // -------------------------------------------------------------------------

    private static boolean isOcDelegator(Item item) {
        if (OC_DELEGATOR_CLASS != null && OC_DELEGATOR_CLASS.isInstance(item)) {
            return true;
        }
        return OC_DELEGATOR_CLASS_NAME.equals(
            item.getClass()
                .getName());
    }

    private static boolean isOcHardDiskDriveSubItem(Object sub) {
        if (OC_HDD_CLASS != null && OC_HDD_CLASS.isInstance(sub)) {
            return true;
        }
        return OC_HDD_CLASS_NAME.equals(
            sub.getClass()
                .getName());
    }

    private static Object invokeNoArg(Object target, String methodName) {
        if (target == null) {
            return null;
        }
        try {
            Method m = target.getClass()
                .getMethod(methodName);
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object invokeSingleArg(Object target, String methodName, Class<?> paramType, Object arg) {
        if (target == null) {
            return null;
        }
        try {
            Method m = target.getClass()
                .getMethod(methodName, paramType);
            return m.invoke(target, arg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Class<?> findOptionalClass(String name) {
        try {
            return Class.forName(name, false, TileEntityDataEraser.class.getClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }
}
