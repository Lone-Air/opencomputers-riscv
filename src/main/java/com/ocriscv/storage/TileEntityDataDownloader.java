package com.ocriscv.storage;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.ISidedInventory;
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
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.storage.disk.DiskImageProbeResult;
import com.ocriscv.storage.disk.GptImageRepair;
import com.ocriscv.storage.disk.VirtualDiskImageFactory;
import com.ocriscv.storage.disk.VirtualDiskImageReader;
import com.ocriscv.storage.net.PacketDataDownloaderSync;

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
 * TileEntity for {@link BlockDataDownloader} ({@code ocriscv:data_downloader}).
 *
 * <p>
 * Connects to the OpenComputers network as the {@code "data_downloader"} component with an
 * {@value #ENERGY_CAPACITY} OC energy buffer. Accepts strictly {@link ItemLargeHdd} drives
 * ({@code 128 MB .. 64 GB}) in slot {@code 0} or targets any network-connected OpenComputers RAID
 * (up to {@code 192 GB}), locks slot/hopper insertion &amp; extraction while active, streams any of
 * the 8 supported virtual disk formats off-thread into a temporary sparse
 * {@code .svhd.downloading.<jobId>.tmp} file, gates execution on OC power ({@value #START_COST} OC
 * start, {@value #TICK_ENERGY_COST} OC/tick with automatic pause/resume), and commits atomically on
 * the Minecraft server thread onto {@code <worldSave>/ocriscv/disks/<uuid>.svhd}.
 */
public class TileEntityDataDownloader extends TileEntity implements Environment, ISidedInventory {

    public static final String COMPONENT_NAME = "data_downloader";
    public static final double ENERGY_CAPACITY = 8000.0D;
    public static final double START_COST = 200.0D;
    public static final double TICK_ENERGY_COST = 20.0D;

    public static final int SLOT_HDD = 0;
    public static final int INVENTORY_SIZE = 1;
    private static final int[] ACCESSIBLE_SLOTS = new int[] { SLOT_HDD };

    public static final int STATE_IDLE = 0;
    public static final int STATE_DOWNLOADING = 1;
    public static final int STATE_PAUSED_POWER = 2;

    /** Target ID denoting the local HDD inserted in slot {@code 0}. */
    public static final String TARGET_LOCAL_HDD = "";

    private static final int WORKER_THREADS = 2;
    private static final int SVHD_STREAM_CACHE_CHUNKS = 16;
    private static final long ABORT_WAIT_MS = 2000L;

    private static final String NBT_HDD = "hdd";
    private static final String NBT_NODE = "oc:node";
    private static final String NBT_SELECTED_IMAGE = "selectedImage";
    private static final String NBT_STATUS = "status";
    private static final String NBT_LOADED = "loaded";
    private static final String NBT_STATE = "state";
    private static final String NBT_ACTIVE_IMAGE = "activeImage";
    private static final String NBT_ACTIVE_TARGET = "activeTarget";

    private static final AtomicLong NEXT_JOB_ID = new AtomicLong(1L);
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger(1);
    private static final Object POOL_LOCK = new Object();
    private static final Object TARGET_RESERVATION_LOCK = new Object();
    private static volatile ExecutorService downloadExecutor;
    private static final Set<TileEntityDataDownloader> ACTIVE_DOWNLOADERS = Collections
        .newSetFromMap(new ConcurrentHashMap<TileEntityDataDownloader, Boolean>());

    private static volatile File worldSaveDirOverrideForTest;

    private ComponentConnector downloaderNode;
    private boolean addedToNetwork;
    private ItemStack hddStack;
    private String selectedImageName = "";
    private String lastStatus = "Ready";

    private volatile DownloadJob activeJob;

    // Client-side synchronized state (description packet + container bars + sync packet).
    private boolean clientLoaded;
    private int clientState = STATE_IDLE;
    private int clientEnergyScaled;
    private int clientProgressPercent;
    private int clientSpeedKibPerSec;
    private String clientActiveImage = "";
    private String clientActiveTargetId = "";
    private String clientStatus = "Ready";

    private static final class DownloadJob {

        final long jobId;
        final String imageName;
        final File sourceFile;
        final boolean raidTarget;
        final String targetId;
        final String targetUuid;
        final long targetCapacityBytes;
        final File targetSvhdFile;
        final File tempSvhdFile;
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        final AtomicBoolean workerStarted = new AtomicBoolean(false);

        volatile boolean powerPaused;
        volatile long processedVirtualBytes;
        volatile long totalVirtualBytes;
        volatile long writtenNonZeroBytes;
        volatile long speedBytesPerSec;
        volatile boolean workerFinished;
        volatile boolean workerSucceeded;
        volatile String workerError;
        volatile Future<?> future;

        // Rolling speed window tracked on worker thread
        long lastSpeedSampleNs;
        long lastSpeedSampleBytes;

        DownloadJob(long jobId, String imageName, File sourceFile, boolean raidTarget, String targetId,
            String targetUuid, long targetCapacityBytes, File targetSvhdFile, File tempSvhdFile,
            long initialTotalVirtualBytes) {
            this.jobId = jobId;
            this.imageName = imageName;
            this.sourceFile = sourceFile;
            this.raidTarget = raidTarget;
            this.targetId = targetId != null ? targetId : TARGET_LOCAL_HDD;
            this.targetUuid = targetUuid;
            this.targetCapacityBytes = targetCapacityBytes;
            this.targetSvhdFile = targetSvhdFile;
            this.tempSvhdFile = tempSvhdFile;
            this.totalVirtualBytes = Math.max(0L, initialTotalVirtualBytes);
            this.lastSpeedSampleNs = System.nanoTime();
        }

        int computeProgressPercent() {
            if (workerSucceeded) {
                return 100;
            }
            long total = totalVirtualBytes;
            long done = processedVirtualBytes;
            if (total <= 0L) {
                return done > 0L ? 1 : 0;
            }
            long pct = (done * 100L) / total;
            if (pct < 0L) {
                return 0;
            }
            if (pct > 99L && !workerFinished) {
                return 99;
            }
            return (int) Math.min(100L, pct);
        }
    }

    public TileEntityDataDownloader() {
        Builder.NodeBuilder builder = Network.newNode(this, Visibility.Network);
        if (builder != null) {
            downloaderNode = builder.withComponent(COMPONENT_NAME)
                .withConnector(ENERGY_CAPACITY)
                .create();
        } else {
            downloaderNode = null;
        }
    }

    /** Overrides the world save directory for headless JUnit tests ({@code null} clears override). */
    public static void setWorldSaveDirOverrideForTest(File worldSaveDir) {
        worldSaveDirOverrideForTest = worldSaveDir;
    }

    /** Injects a mock OC {@link ComponentConnector} for headless JUnit tests. */
    void setConnectorForTest(ComponentConnector connector) {
        this.downloaderNode = connector;
    }

    /**
     * Sweeps any orphaned {@code *.svhd.downloading.*.tmp} files left behind in
     * {@code <worldSave>/ocriscv/disks/} by a previous hard crash without touching live
     * {@code .svhd} images or currently active downloads. Invoked on server startup.
     *
     * @return number of orphaned temporary files removed.
     */
    public static int cleanupOrphanedTempFiles() {
        File disksDir = resolveWorldDisksDir(null);
        if (disksDir == null || !disksDir.isDirectory()) {
            return 0;
        }
        File[] files = disksDir.listFiles();
        if (files == null || files.length == 0) {
            return 0;
        }
        Set<String> activeTempNames = null;
        if (!ACTIVE_DOWNLOADERS.isEmpty()) {
            activeTempNames = new HashSet<String>();
            for (TileEntityDataDownloader downloader : ACTIVE_DOWNLOADERS) {
                DownloadJob job = downloader.activeJob;
                if (job != null && job.tempSvhdFile != null) {
                    activeTempNames.add(job.tempSvhdFile.getName());
                }
            }
        }
        int removed = 0;
        for (int i = 0; i < files.length; i++) {
            File f = files[i];
            if (f == null || !f.isFile() || Files.isSymbolicLink(f.toPath())) {
                continue;
            }
            String name = f.getName();
            int markerIdx = name.indexOf(".svhd.downloading.");
            if (markerIdx <= 0 || !name.endsWith(".tmp")) {
                continue;
            }
            if (activeTempNames != null && activeTempNames.contains(name)) {
                continue;
            }
            if (f.delete()) {
                removed++;
            }
        }
        if (removed > 0) {
            OcRiscVMod.LOG.info(
                "Cleaned up {} orphaned Data Downloader temp file(s) in {}",
                Integer.valueOf(removed),
                disksDir.getAbsolutePath());
        }
        return removed;
    }

    /**
     * Cancels all active off-thread downloads, cleans up all temporary {@code .tmp} files, and
     * shuts down the bounded daemon pool. Invoked on {@code FMLServerStoppingEvent} and
     * {@code FMLServerStoppedEvent}.
     */
    public static void shutdownAllDownloads() {
        List<TileEntityDataDownloader> snapshot = new ArrayList<TileEntityDataDownloader>(ACTIVE_DOWNLOADERS);
        for (int i = 0; i < snapshot.size(); i++) {
            snapshot.get(i)
                .abortActiveDownloadForBreakOrUnload();
        }
        ACTIVE_DOWNLOADERS.clear();
        ExecutorService toStop;
        synchronized (POOL_LOCK) {
            toStop = downloadExecutor;
            downloadExecutor = null;
        }
        if (toStop != null) {
            toStop.shutdownNow();
            try {
                toStop.awaitTermination(2L, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread()
                    .interrupt();
            }
        }
    }

    private static ExecutorService getOrCreateExecutor() {
        ExecutorService exec = downloadExecutor;
        if (exec != null && !exec.isShutdown()) {
            return exec;
        }
        synchronized (POOL_LOCK) {
            exec = downloadExecutor;
            if (exec == null || exec.isShutdown()) {
                exec = Executors.newFixedThreadPool(WORKER_THREADS, new ThreadFactory() {

                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "ocriscv-disk-downloader-" + THREAD_COUNTER.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                });
                downloadExecutor = exec;
            }
            return exec;
        }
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

    public boolean isBusy() {
        if (worldObj != null && worldObj.isRemote) {
            return clientState != STATE_IDLE;
        }
        return activeJob != null;
    }

    public boolean isPausedForPower() {
        if (worldObj != null && worldObj.isRemote) {
            return clientState == STATE_PAUSED_POWER;
        }
        DownloadJob job = activeJob;
        return job != null && job.powerPaused;
    }

    public boolean isActivelyDownloading() {
        if (worldObj != null && worldObj.isRemote) {
            return clientState == STATE_DOWNLOADING;
        }
        DownloadJob job = activeJob;
        return job != null && !job.powerPaused;
    }

    public int getMachineState() {
        if (worldObj != null && worldObj.isRemote) {
            return clientState;
        }
        DownloadJob job = activeJob;
        if (job == null) {
            return STATE_IDLE;
        }
        return job.powerPaused ? STATE_PAUSED_POWER : STATE_DOWNLOADING;
    }

    public int getComparatorOutput() {
        if (activeJob != null) {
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
        if (downloaderNode == null) {
            return 0.0D;
        }
        double avail = downloaderNode.network() != null ? downloaderNode.globalBuffer() : downloaderNode.localBuffer();
        if (avail < 0.0D) {
            avail = 0.0D;
        }
        return Math.min(ENERGY_CAPACITY, avail);
    }

    public double getEnergyCapacity() {
        if (downloaderNode != null) {
            return downloaderNode.localBufferSize();
        }
        return ENERGY_CAPACITY;
    }

    public int getProgressPercent() {
        if (worldObj != null && worldObj.isRemote) {
            return clientProgressPercent;
        }
        DownloadJob job = activeJob;
        return job != null ? job.computeProgressPercent() : 0;
    }

    /** Returns current download speed in KiB/s (clamped to signed 16-bit for Container progress bar). */
    public int getSpeedKibPerSec() {
        if (worldObj != null && worldObj.isRemote) {
            return clientSpeedKibPerSec;
        }
        DownloadJob job = activeJob;
        if (job == null || job.powerPaused) {
            return 0;
        }
        long kib = job.speedBytesPerSec / 1024L;
        if (kib < 0L) {
            return 0;
        }
        return (int) Math.min(32767L, kib);
    }

    public long getSpeedBytesPerSec() {
        if (worldObj != null && worldObj.isRemote) {
            return (long) clientSpeedKibPerSec * 1024L;
        }
        DownloadJob job = activeJob;
        if (job == null || job.powerPaused) {
            return 0L;
        }
        return Math.max(0L, job.speedBytesPerSec);
    }

    /**
     * Returns {@code true} if any active {@link TileEntityDataDownloader} is currently streaming a
     * virtual disk image targeting {@code targetUuid}. Used by
     * {@link com.ocriscv.oc.RiscVArchitecture} to avoid hot-attaching a RAID or HDD mid-download.
     */
    public static boolean isTargetUuidDownloading(String targetUuid) {
        if (targetUuid == null || targetUuid.isEmpty() || ACTIVE_DOWNLOADERS.isEmpty()) {
            return false;
        }
        for (TileEntityDataDownloader downloader : ACTIVE_DOWNLOADERS) {
            DownloadJob job = downloader.activeJob;
            if (job != null && targetUuid.equals(job.targetUuid)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAnotherDownloaderTargeting(TileEntityDataDownloader self, String targetUuid) {
        if (targetUuid == null || targetUuid.isEmpty()) {
            return false;
        }
        for (TileEntityDataDownloader downloader : ACTIVE_DOWNLOADERS) {
            if (downloader == self) {
                continue;
            }
            DownloadJob job = downloader.activeJob;
            if (job != null && targetUuid.equals(job.targetUuid)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Enumerates all OpenComputers RAID blocks currently connected to this Data Downloader's OC
     * network (including incomplete {@code < 3/3} RAIDs).
     */
    public List<OcRaidHelper.RaidDescriptor> discoverConnectedRaids() {
        return OcRaidHelper.enumerateConnectedRaids(downloaderNode);
    }

    /**
     * Builds side-safe wire descriptors for all connected OpenComputers RAID blocks, including live
     * VM-in-use detection.
     */
    public List<PacketDataDownloaderSync.RaidTargetInfo> buildRaidTargetInfoList() {
        List<OcRaidHelper.RaidDescriptor> raids = discoverConnectedRaids();
        if (raids.isEmpty()) {
            return Collections.emptyList();
        }
        File disksDir = resolveWorldDisksDir();
        int limit = Math.min(raids.size(), PacketDataDownloaderSync.MAX_RAIDS);
        List<PacketDataDownloaderSync.RaidTargetInfo> out = new ArrayList<PacketDataDownloaderSync.RaidTargetInfo>(
            limit);
        for (int i = 0; i < limit; i++) {
            OcRaidHelper.RaidDescriptor desc = raids.get(i);
            boolean inUse = false;
            if (desc.ready && !desc.raidFsUuid.isEmpty()) {
                File svhdFile = disksDir != null ? new File(disksDir, desc.raidFsUuid + ".svhd") : null;
                inUse = RiscVArchitecture.isDiskInUseByRunningVm(desc.raidFsUuid, svhdFile);
            }
            out.add(
                new PacketDataDownloaderSync.RaidTargetInfo(
                    desc.raidFsUuid,
                    desc.label,
                    desc.totalCapacityBytes,
                    desc.filledSlots,
                    desc.ready,
                    inUse,
                    desc.x,
                    desc.y,
                    desc.z));
        }
        return out;
    }

    public String getActiveImageName() {
        if (worldObj != null && worldObj.isRemote) {
            return clientActiveImage != null ? clientActiveImage : "";
        }
        DownloadJob job = activeJob;
        return job != null ? job.imageName : "";
    }

    public String getActiveTargetId() {
        if (worldObj != null && worldObj.isRemote) {
            return clientActiveTargetId != null ? clientActiveTargetId : TARGET_LOCAL_HDD;
        }
        DownloadJob job = activeJob;
        return job != null ? job.targetId : TARGET_LOCAL_HDD;
    }

    public String getSelectedImageName() {
        return selectedImageName != null ? selectedImageName : "";
    }

    public String getLastStatus() {
        if (worldObj != null && worldObj.isRemote) {
            return clientStatus != null ? clientStatus : "Ready";
        }
        return lastStatus != null ? lastStatus : "Ready";
    }

    public long getInsertedHddCapacityBytes() {
        if (hddStack == null || !isLargeHdd(hddStack)) {
            return 0L;
        }
        return ItemLargeHdd.getTier(hddStack)
            .getCapacityBytes();
    }

    public String getInsertedHddLabel() {
        if (hddStack == null || !isLargeHdd(hddStack)) {
            return "";
        }
        String label = DriverLargeHdd.getLabel(hddStack);
        return label != null ? label : "";
    }

    public String getInsertedHddImageName() {
        if (hddStack == null || !isLargeHdd(hddStack)) {
            return "";
        }
        String img = DriverLargeHdd.getImageName(hddStack);
        return img != null ? img : "";
    }

    public void setClientEnergyScaled(int value) {
        this.clientEnergyScaled = Math.max(0, value);
    }

    public void setClientProgressPercent(int value) {
        this.clientProgressPercent = Math.max(0, Math.min(100, value));
    }

    public void setClientState(int value) {
        this.clientState = value;
    }

    public void setClientSpeedKibPerSec(int value) {
        this.clientSpeedKibPerSec = Math.max(0, value);
    }

    public void setClientStatus(String status) {
        this.clientStatus = status != null ? status : "Ready";
    }

    public void setClientActiveImage(String image) {
        this.clientActiveImage = image != null ? image : "";
    }

    public void setClientActiveTargetId(String targetId) {
        this.clientActiveTargetId = targetId != null ? targetId : TARGET_LOCAL_HDD;
    }

    // -------------------------------------------------------------------------
    // Core Download Lifecycle (GUI + OC Component API)
    // -------------------------------------------------------------------------

    /**
     * Starts an asynchronous download of {@code imageName} from {@link ServerDiskRegistry} onto the
     * currently inserted {@link ItemLargeHdd} (slot {@code 0}).
     *
     * @return {@code null} on success, or an error reason string on rejection
     */
    public String startDownload(String imageName) {
        return startDownload(imageName, TARGET_LOCAL_HDD);
    }

    /**
     * Starts an asynchronous download of {@code imageName} from {@link ServerDiskRegistry} onto
     * either the local {@link ItemLargeHdd} in slot {@code 0} ({@code targetId == "" / null / "local"})
     * or a network-connected OpenComputers RAID identified by its {@code raidFsUuid}.
     *
     * @return {@code null} on success, or an error reason string on rejection
     */
    public String startDownload(String imageName, String targetId) {
        if (activeJob != null) {
            return "Download already in progress";
        }
        String normalizedTarget = normalizeTargetId(targetId);
        boolean isRaidTarget = !normalizedTarget.isEmpty();

        long capacityBytes;
        String targetUuid;
        String targetDisplay;
        if (!isRaidTarget) {
            if (hddStack == null || !isLargeHdd(hddStack)) {
                return "Insert an OC Large HDD (128 MB - 64 GB) or select a connected OC RAID";
            }
            HddTier tier = ItemLargeHdd.getTier(hddStack);
            capacityBytes = tier.getCapacityBytes();
            targetDisplay = tier.getDisplayCapacity();
            // Preserve existing HDD UUID if present, otherwise allocate a fresh UUID (committed on success only)
            String existingAddr = DriverLargeHdd.getAddress(hddStack);
            targetUuid = DriverLargeHdd.isValidUuid(existingAddr) ? existingAddr
                : UUID.randomUUID()
                    .toString();
        } else {
            OcRaidHelper.RaidDescriptor matchedRaid = null;
            List<OcRaidHelper.RaidDescriptor> raids = discoverConnectedRaids();
            for (int i = 0; i < raids.size(); i++) {
                OcRaidHelper.RaidDescriptor desc = raids.get(i);
                if (normalizedTarget.equals(desc.raidFsUuid)) {
                    matchedRaid = desc;
                    break;
                }
            }
            if (matchedRaid == null) {
                return "Connected OC RAID not found: " + normalizedTarget;
            }
            if (!matchedRaid.ready) {
                return "OC RAID is incomplete (" + matchedRaid.filledSlots + "/3 HDDs)";
            }
            if (matchedRaid.totalCapacityBytes <= 0L
                || matchedRaid.totalCapacityBytes > SparseDiskBlockBackend.MAX_CAPACITY_BYTES) {
                return "OC RAID capacity out of supported range: "
                    + ItemLargeHdd.formatByteSize(matchedRaid.totalCapacityBytes);
            }
            capacityBytes = matchedRaid.totalCapacityBytes;
            targetUuid = matchedRaid.raidFsUuid;
            targetDisplay = ItemLargeHdd.formatByteSize(capacityBytes) + " RAID";
        }

        if (imageName == null || imageName.trim()
            .isEmpty()) {
            return "No disk image selected";
        }
        String cleanName = imageName.trim();
        File sourceFile = ServerDiskRegistry.resolveImage(cleanName);
        if (sourceFile == null) {
            return "Disk image not found or rejected: " + cleanName;
        }
        DiskImageProbeResult probe = VirtualDiskImageFactory.probe(sourceFile);
        if (!probe.valid) {
            return "Invalid disk image: " + probe.errorReason;
        }
        if (probe.exactSize && probe.virtualSizeBytes > capacityBytes) {
            return "Image (" + ItemLargeHdd.formatByteSize(probe.virtualSizeBytes)
                + ") exceeds "
                + (isRaidTarget ? "RAID" : "HDD")
                + " capacity ("
                + targetDisplay
                + ")";
        }
        if (!hasPower(START_COST)) {
            return "Insufficient OC power (need " + Math.round(START_COST) + " OC)";
        }

        File disksDir = resolveWorldDisksDir();
        if (disksDir == null) {
            return "Unable to resolve world save disks directory";
        }
        if (!disksDir.exists() && !disksDir.mkdirs() && !disksDir.isDirectory()) {
            return "Failed to create world disks directory";
        }

        File targetSvhd = new File(disksDir, targetUuid + ".svhd");
        if (RiscVArchitecture.isDiskInUseByRunningVm(targetUuid, targetSvhd)) {
            return "Target disk is currently mounted by a running RISC-V VM";
        }

        final DownloadJob job;
        synchronized (TARGET_RESERVATION_LOCK) {
            if (activeJob != null) {
                return "Download already in progress";
            }
            if (isAnotherDownloaderTargeting(this, targetUuid)) {
                return "Target disk is already being downloaded by another Data Downloader";
            }
            if (!consumePower(START_COST)) {
                return "Insufficient OC power (need " + Math.round(START_COST) + " OC)";
            }

            long jobId = NEXT_JOB_ID.getAndIncrement();
            File tempSvhd = new File(disksDir, targetUuid + ".svhd.downloading." + jobId + ".tmp");
            job = new DownloadJob(
                jobId,
                cleanName,
                sourceFile,
                isRaidTarget,
                isRaidTarget ? targetUuid : TARGET_LOCAL_HDD,
                targetUuid,
                capacityBytes,
                targetSvhd,
                tempSvhd,
                probe.virtualSizeBytes);

            this.selectedImageName = cleanName;
            this.activeJob = job;
            this.lastStatus = (isRaidTarget ? "Downloading to RAID: " : "Downloading: ") + cleanName;
            ACTIVE_DOWNLOADERS.add(this);
        }

        markDirty();
        syncBlockUpdate();
        notifyComparator();

        try {
            job.future = getOrCreateExecutor().submit(new Runnable() {

                @Override
                public void run() {
                    runDownloadWorker(job);
                }
            });
        } catch (RuntimeException e) {
            this.activeJob = null;
            ACTIVE_DOWNLOADERS.remove(this);
            deleteQuietly(job.tempSvhdFile);
            this.lastStatus = "Error: worker pool unavailable";
            markDirty();
            syncBlockUpdate();
            return this.lastStatus;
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

    public String startDownloadFromGui(String imageName) {
        return startDownloadFromGui(imageName, TARGET_LOCAL_HDD);
    }

    public String startDownloadFromGui(String imageName, String targetId) {
        String err = startDownload(imageName, targetId);
        if (err != null) {
            this.lastStatus = err;
            syncBlockUpdate();
            return err;
        }
        return this.lastStatus;
    }

    /**
     * Cancels an active download cooperatively. Temporary files are removed and any pre-existing
     * {@code .svhd} file on disk remains untouched.
     *
     * @return human-readable status message
     */
    public String cancelDownload() {
        DownloadJob job = activeJob;
        if (job == null) {
            return "No active download";
        }
        job.cancelFlag.set(true);
        job.powerPaused = false;
        Future<?> fut = job.future;
        if (fut != null) {
            fut.cancel(true);
        }
        this.lastStatus = "Cancelling download...";
        syncBlockUpdate();
        return this.lastStatus;
    }

    /**
     * Synchronous abort used when the block is broken, its chunk unloads, the TileEntity is
     * invalidated, or the server stops. Guarantees the worker releases file handles and any
     * {@code .tmp} file is removed without touching any pre-existing {@code .svhd}.
     */
    public void abortActiveDownloadForBreakOrUnload() {
        DownloadJob job = activeJob;
        if (job == null) {
            return;
        }
        activeJob = null;
        ACTIVE_DOWNLOADERS.remove(this);
        job.cancelFlag.set(true);
        job.powerPaused = false;
        Future<?> fut = job.future;
        if (fut != null) {
            fut.cancel(true);
        }
        if (fut != null && fut.isDone() && job.workerStarted.compareAndSet(false, true)) {
            job.workerFinished = true;
        }
        long deadline = System.currentTimeMillis() + ABORT_WAIT_MS;
        while (!job.workerFinished && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread()
                    .interrupt();
                break;
            }
        }
        deleteQuietly(job.tempSvhdFile);
        this.lastStatus = "Download cancelled";
    }

    private static void runDownloadWorker(final DownloadJob job) {
        if (!job.workerStarted.compareAndSet(false, true)) {
            return;
        }
        VirtualDiskImageReader reader = null;
        SparseDiskBlockBackend dst = null;
        try {
            reader = VirtualDiskImageFactory.open(job.sourceFile);
            if (reader.isExactSize()) {
                long vs = reader.getVirtualSizeBytes();
                job.totalVirtualBytes = vs;
                if (vs > job.targetCapacityBytes) {
                    throw new IOException("Image virtual size exceeds HDD capacity");
                }
            }
            File parent = job.tempSvhdFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            if (job.tempSvhdFile.exists()) {
                job.tempSvhdFile.delete();
            }
            dst = new SparseDiskBlockBackend(job.tempSvhdFile, job.targetCapacityBytes, false, SVHD_STREAM_CACHE_CHUNKS);

            VirtualDiskImageReader.ProgressCallback cb = new VirtualDiskImageReader.ProgressCallback() {

                @Override
                public void onProgress(long processedVirtualBytes, long totalVirtualBytes, long writtenNonZeroBytes) {
                    job.processedVirtualBytes = processedVirtualBytes;
                    if (totalVirtualBytes > 0L) {
                        job.totalVirtualBytes = totalVirtualBytes;
                    }
                    job.writtenNonZeroBytes = writtenNonZeroBytes;
                    long now = System.nanoTime();
                    long dt = now - job.lastSpeedSampleNs;
                    if (dt >= 250_000_000L) {
                        long deltaBytes = processedVirtualBytes - job.lastSpeedSampleBytes;
                        if (deltaBytes < 0L) {
                            deltaBytes = 0L;
                        }
                        job.speedBytesPerSec = (deltaBytes * 1_000_000_000L) / dt;
                        job.lastSpeedSampleNs = now;
                        job.lastSpeedSampleBytes = processedVirtualBytes;
                    }
                }
            };

            BooleanSupplier pauseCheck = new BooleanSupplier() {

                @Override
                public boolean getAsBoolean() {
                    return job.powerPaused;
                }
            };

            reader.convertToSparseBackend(dst, job.targetCapacityBytes, cb, job.cancelFlag, pauseCheck);
            if (!job.cancelFlag.get() && dst.getSizeBytes() >= GptImageRepair.MIN_GPT_BYTES && !dst.isReadOnly()) {
                long sourceVirtualSizeBytes = reader.isExactSize() ? reader.getVirtualSizeBytes()
                    : (job.processedVirtualBytes > 0L ? job.processedVirtualBytes : job.totalVirtualBytes);
                GptImageRepair.RepairResult repair = GptImageRepair.repairAfterDownload(dst, sourceVirtualSizeBytes);
                if (repair.repaired) {
                    OcRiscVMod.LOG.info(
                        "Data Downloader GPT repair on {} ({}): {}",
                        job.imageName,
                        job.targetUuid,
                        repair.summary);
                }
            }
            // Flush & FD.sync() before signalling completion to server thread
            dst.close();
            dst = null;
            if (!job.cancelFlag.get()) {
                job.workerSucceeded = true;
            }
        } catch (VirtualDiskImageReader.DownloadCancelledException e) {
            job.cancelFlag.set(true);
        } catch (Throwable t) {
            if (!job.cancelFlag.get()) {
                String msg = t.getMessage();
                job.workerError = (msg != null && !msg.isEmpty()) ? msg
                    : t.getClass()
                        .getSimpleName();
            }
        } finally {
            if (dst != null) {
                try {
                    dst.close();
                } catch (IOException ignored) {}
            }
            if (reader != null) {
                try {
                    reader.close();
                } catch (IOException ignored) {}
            }
            if (!job.workerSucceeded || job.cancelFlag.get()) {
                deleteQuietly(job.tempSvhdFile);
            }
            job.workerFinished = true;
        }
    }

    private void tickActiveDownload() {
        DownloadJob job = activeJob;
        if (job == null) {
            return;
        }
        // If cancelled before the executor worker ever started, claim workerStarted atomically so
        // the job finishes immediately instead of waiting forever for a cancelled FutureTask.
        if (!job.workerFinished && job.cancelFlag.get() && job.future != null && job.future.isDone()) {
            if (job.workerStarted.compareAndSet(false, true)) {
                job.workerFinished = true;
            }
        }
        if (job.workerFinished) {
            if (job.workerSucceeded && !job.cancelFlag.get()) {
                if (job.raidTarget || (hddStack != null && isLargeHdd(hddStack))) {
                    // Keep activeJob / ACTIVE_DOWNLOADERS holding the UUID reservation through moveAtomically().
                    commitCompletedJob(job);
                } else {
                    activeJob = null;
                    ACTIVE_DOWNLOADERS.remove(this);
                    deleteQuietly(job.tempSvhdFile);
                    lastStatus = "Error: HDD removed before commit";
                    markDirty();
                    syncBlockUpdate();
                    notifyComparator();
                }
            } else {
                activeJob = null;
                ACTIVE_DOWNLOADERS.remove(this);
                deleteQuietly(job.tempSvhdFile);
                if (job.workerError != null && !job.workerError.isEmpty()) {
                    lastStatus = "Error: " + job.workerError;
                } else if (job.cancelFlag.get()) {
                    lastStatus = "Download cancelled";
                } else {
                    lastStatus = "Error: Download failed";
                }
                markDirty();
                syncBlockUpdate();
                notifyComparator();
            }
            return;
        }

        // Live RAID validity guard: abort immediately if the RAID disconnects, is broken, or loses an HDD.
        if (job.raidTarget && !job.cancelFlag.get() && !OcRaidHelper.isRaidStillValid(downloaderNode, job.targetUuid)) {
            job.workerError = "OC RAID disconnected or drive removed";
            job.cancelFlag.set(true);
            job.powerPaused = false;
            Future<?> fut = job.future;
            if (fut != null) {
                fut.cancel(true);
            }
            lastStatus = "Error: OC RAID disconnected or drive removed";
            markDirty();
            syncBlockUpdate();
            notifyComparator();
            return;
        }

        // OC power gating while worker is running
        if (!job.powerPaused) {
            if (!consumePower(TICK_ENERGY_COST)) {
                job.powerPaused = true;
                job.speedBytesPerSec = 0L;
                lastStatus = "Paused (low OC power)";
                syncBlockUpdate();
            }
        } else {
            if (hasPower(TICK_ENERGY_COST) && consumePower(TICK_ENERGY_COST)) {
                job.powerPaused = false;
                job.lastSpeedSampleNs = System.nanoTime();
                job.lastSpeedSampleBytes = job.processedVirtualBytes;
                lastStatus = (job.raidTarget ? "Downloading to RAID: " : "Downloading: ") + job.imageName;
                syncBlockUpdate();
            }
        }
    }

    private void commitCompletedJob(DownloadJob job) {
        try {
            // Re-verify active VM and live RAID state right before atomic file move (zero race window)
            if (RiscVArchitecture.isDiskInUseByRunningVm(job.targetUuid, job.targetSvhdFile)) {
                deleteQuietly(job.tempSvhdFile);
                lastStatus = "Error: Target disk is mounted by a running RISC-V VM";
                return;
            }

            OcRaidHelper.RaidDescriptor liveRaid = null;
            if (job.raidTarget) {
                liveRaid = OcRaidHelper.findConnectedRaidByUuid(downloaderNode, job.targetUuid);
                if (liveRaid == null) {
                    deleteQuietly(job.tempSvhdFile);
                    lastStatus = "Error: OC RAID disconnected or drive removed";
                    return;
                }
            } else if (hddStack == null || !isLargeHdd(hddStack)) {
                deleteQuietly(job.tempSvhdFile);
                lastStatus = "Error: HDD removed before commit";
                return;
            }

            try {
                moveAtomically(job.tempSvhdFile, job.targetSvhdFile);
                String label = deriveLabelFromFilename(job.imageName);
                if (job.raidTarget) {
                    OcRaidHelper.setRaidLabel(liveRaid.raidHost, label);
                    lastStatus = "Flashed RAID: " + job.imageName;
                } else {
                    // Commit persistent UUID, truncated filesystem label (<= 16 chars), and image name onto HDD NBT
                    NBTTagCompound data = DriverLargeHdd.getOrCreateDataTag(hddStack);
                    NBTTagCompound nodeTag = data.hasKey(DriverLargeHdd.NODE_TAG)
                        ? data.getCompoundTag(DriverLargeHdd.NODE_TAG)
                        : new NBTTagCompound();
                    nodeTag.setString(DriverLargeHdd.ADDRESS_TAG, job.targetUuid);
                    data.setTag(DriverLargeHdd.NODE_TAG, nodeTag);

                    DriverLargeHdd.setLabel(hddStack, label);
                    DriverLargeHdd.setImageName(hddStack, job.imageName);
                    lastStatus = "Flashed: " + job.imageName;
                }
                if (worldObj != null && !worldObj.isRemote) {
                    worldObj.playSoundEffect(xCoord + 0.5D, yCoord + 0.5D, zCoord + 0.5D, "random.orb", 0.6F, 1.2F);
                }
            } catch (IOException e) {
                deleteQuietly(job.tempSvhdFile);
                lastStatus = "Commit failed: " + e.getMessage();
                OcRiscVMod.LOG.warn("Failed to atomically commit downloaded SVHD image {}", job.imageName, e);
            }
        } finally {
            activeJob = null;
            ACTIVE_DOWNLOADERS.remove(this);
            markDirty();
            syncBlockUpdate();
            notifyComparator();
        }
    }

    private static void moveAtomically(File src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            file.delete();
        }
    }

    public static String deriveLabelFromFilename(String filename) {
        if (filename == null || filename.isEmpty()) {
            return "disk";
        }
        String base = filename;
        String lower = base.toLowerCase(Locale.ROOT);
        String[] exts = new String[] { ".img.gz", ".raw.gz", ".svhd", ".qcow2", ".qcow", ".vhdx", ".vhd", ".vmdk",
            ".vdi", ".raw", ".img" };
        for (int i = 0; i < exts.length; i++) {
            if (lower.endsWith(exts[i]) && base.length() > exts[i].length()) {
                base = base.substring(0, base.length() - exts[i].length());
                break;
            }
        }
        if (base.length() > DriverLargeHdd.MAX_LABEL_LENGTH) {
            base = base.substring(0, DriverLargeHdd.MAX_LABEL_LENGTH);
        }
        return base.isEmpty() ? "disk" : base;
    }

    private File resolveWorldDisksDir() {
        return resolveWorldDisksDir(worldObj);
    }

    private static File resolveWorldDisksDir(World world) {
        File override = worldSaveDirOverrideForTest;
        if (override != null) {
            return new File(new File(override, "ocriscv"), "disks");
        }
        try {
            File saveRoot = DimensionManager.getCurrentSaveRootDirectory();
            if (saveRoot != null) {
                return new File(new File(saveRoot, "ocriscv"), "disks");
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
                    return new File(new File(worldDir, "ocriscv"), "disks");
                }
            }
        } catch (Throwable ignored) {}
        if (world != null && world.getSaveHandler() != null) {
            File worldDir = world.getSaveHandler()
                .getWorldDirectory();
            if (worldDir != null) {
                return new File(new File(worldDir, "ocriscv"), "disks");
            }
        }
        return null;
    }

    private boolean hasPower(double amount) {
        if (downloaderNode == null) {
            return false;
        }
        double avail = downloaderNode.network() != null ? downloaderNode.globalBuffer() : downloaderNode.localBuffer();
        return avail >= amount;
    }

    private boolean consumePower(double amount) {
        if (downloaderNode == null) {
            return false;
        }
        if (amount <= 0.0D) {
            return true;
        }
        return downloaderNode.tryChangeBuffer(-amount);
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

    public static boolean isLargeHdd(ItemStack stack) {
        return stack != null && stack.getItem() instanceof ItemLargeHdd;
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
        if (activeJob != null) {
            tickActiveDownload();
        }
    }

    @Override
    public void onChunkUnload() {
        super.onChunkUnload();
        abortActiveDownloadForBreakOrUnload();
        teardownNetwork();
    }

    @Override
    public void invalidate() {
        super.invalidate();
        abortActiveDownloadForBreakOrUnload();
        teardownNetwork();
    }

    private void teardownNetwork() {
        if (downloaderNode != null) {
            downloaderNode.remove();
        }
        addedToNetwork = false;
    }

    @Override
    public Node node() {
        return downloaderNode;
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
    // OpenComputers Component Callbacks ("data_downloader")
    // -------------------------------------------------------------------------

    @Callback(doc = "function():table -- Lists available server virtual hard disk images.")
    public Object[] listImages(Context context, Arguments args) {
        List<ServerDiskRegistry.DiskImageEntry> entries = ServerDiskRegistry.listImages();
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            ServerDiskRegistry.DiskImageEntry e = entries.get(i);
            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("name", e.name);
            row.put("format", e.format.getBadge());
            row.put("virtualSize", Long.valueOf(e.virtualSizeBytes));
            row.put("fileSize", Long.valueOf(e.fileSizeBytes));
            row.put("exactSize", Boolean.valueOf(e.exactSize));
            row.put("valid", Boolean.valueOf(e.valid));
            if (!e.valid && !e.errorReason.isEmpty()) {
                row.put("error", e.errorReason);
            }
            result.add(row);
        }
        return new Object[] { result };
    }

    @Callback(
        doc = "function():table -- Lists available download targets (local HDD slot and connected OpenComputers RAIDs).")
    public Object[] listTargets(Context context, Arguments args) {
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        File disksDir = resolveWorldDisksDir();

        // Target 0: Local HDD slot
        Map<String, Object> local = new LinkedHashMap<String, Object>();
        boolean hasLocal = hddStack != null && isLargeHdd(hddStack);
        String localAddr = hasLocal ? DriverLargeHdd.getAddress(hddStack) : null;
        boolean localInUse = false;
        if (hasLocal && DriverLargeHdd.isValidUuid(localAddr)) {
            File localFile = disksDir != null ? new File(disksDir, localAddr + ".svhd") : null;
            localInUse = RiscVArchitecture.isDiskInUseByRunningVm(localAddr, localFile);
        }
        local.put("id", TARGET_LOCAL_HDD);
        local.put("type", "local_hdd");
        local.put("present", Boolean.valueOf(hasLocal));
        local.put("ready", Boolean.valueOf(hasLocal && !localInUse));
        local.put("capacity", Long.valueOf(getInsertedHddCapacityBytes()));
        local.put("label", getInsertedHddLabel());
        local.put("image", getInsertedHddImageName());
        local.put("inUseByVm", Boolean.valueOf(localInUse));
        result.add(local);

        // Connected OC RAIDs
        List<OcRaidHelper.RaidDescriptor> raids = discoverConnectedRaids();
        for (int i = 0; i < raids.size(); i++) {
            OcRaidHelper.RaidDescriptor desc = raids.get(i);
            boolean inUse = false;
            if (desc.ready && !desc.raidFsUuid.isEmpty()) {
                File svhd = disksDir != null ? new File(disksDir, desc.raidFsUuid + ".svhd") : null;
                inUse = RiscVArchitecture.isDiskInUseByRunningVm(desc.raidFsUuid, svhd);
            }
            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("id", desc.raidFsUuid);
            row.put("type", "raid");
            row.put("present", Boolean.TRUE);
            row.put("ready", Boolean.valueOf(desc.ready && !inUse));
            row.put("raidReady", Boolean.valueOf(desc.ready));
            row.put("filledSlots", Integer.valueOf(desc.filledSlots));
            row.put("capacity", Long.valueOf(desc.totalCapacityBytes));
            row.put("label", desc.label);
            row.put("x", Integer.valueOf(desc.x));
            row.put("y", Integer.valueOf(desc.y));
            row.put("z", Integer.valueOf(desc.z));
            row.put("inUseByVm", Boolean.valueOf(inUse));
            result.add(row);
        }
        return new Object[] { result };
    }

    @Callback(
        doc = "function():table -- Returns current downloader status, target info, HDD info, progress, speed, and energy.")
    public Object[] getStatus(Context context, Arguments args) {
        Map<String, Object> info = new LinkedHashMap<String, Object>();
        DownloadJob job = activeJob;
        info.put("busy", Boolean.valueOf(job != null));
        info.put("paused", Boolean.valueOf(job != null && job.powerPaused));
        info.put("state", Integer.valueOf(getMachineState()));
        info.put("status", getLastStatus());
        info.put("image", job != null ? job.imageName : "");
        info.put("targetId", job != null ? job.targetId : TARGET_LOCAL_HDD);
        info.put("targetType", job == null ? "none" : (job.raidTarget ? "raid" : "local_hdd"));
        info.put("progress", Integer.valueOf(getProgressPercent()));
        info.put("processedBytes", Long.valueOf(job != null ? job.processedVirtualBytes : 0L));
        info.put("totalBytes", Long.valueOf(job != null ? job.totalVirtualBytes : 0L));
        info.put("writtenBytes", Long.valueOf(job != null ? job.writtenNonZeroBytes : 0L));
        info.put("speedBytesPerSec", Long.valueOf(getSpeedBytesPerSec()));
        info.put("energy", Double.valueOf(getEnergyStored()));
        info.put("maxEnergy", Double.valueOf(getEnergyCapacity()));
        info.put("hasHdd", Boolean.valueOf(hddStack != null));
        info.put("hddCapacity", Long.valueOf(getInsertedHddCapacityBytes()));
        info.put("hddLabel", getInsertedHddLabel());
        info.put("hddImage", getInsertedHddImageName());
        info.put("raidCount", Integer.valueOf(discoverConnectedRaids().size()));
        return new Object[] { info };
    }

    @Callback(
        doc = "function(name:string[, targetId:string]):boolean, string -- Starts downloading a server disk image onto the local HDD or a connected OC RAID.")
    public Object[] startDownload(Context context, Arguments args) {
        String name = args != null ? args.checkString(0) : null;
        String target = TARGET_LOCAL_HDD;
        if (args != null && args.count() >= 2 && args.checkAny(1) != null) {
            target = args.optString(1, TARGET_LOCAL_HDD);
        }
        String err = startDownload(name, target);
        if (err != null) {
            return new Object[] { Boolean.FALSE, err };
        }
        return new Object[] { Boolean.TRUE, getLastStatus() };
    }

    @Callback(doc = "function():boolean, string -- Cancels an active download.")
    public Object[] cancel(Context context, Arguments args) {
        if (activeJob == null) {
            return new Object[] { Boolean.FALSE, "No active download" };
        }
        String msg = cancelDownload();
        return new Object[] { Boolean.TRUE, msg };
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
        if (nbt.hasKey(NBT_SELECTED_IMAGE)) {
            selectedImageName = nbt.getString(NBT_SELECTED_IMAGE);
        }
        if (nbt.hasKey(NBT_STATUS)) {
            lastStatus = nbt.getString(NBT_STATUS);
        }
        if (downloaderNode != null && nbt.hasKey(NBT_NODE, 10)) {
            downloaderNode.load(nbt.getCompoundTag(NBT_NODE));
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
        if (selectedImageName != null && !selectedImageName.isEmpty()) {
            nbt.setString(NBT_SELECTED_IMAGE, selectedImageName);
        }
        if (lastStatus != null && !lastStatus.isEmpty()) {
            nbt.setString(NBT_STATUS, lastStatus);
        }
        if (downloaderNode != null) {
            NBTTagCompound nodeTag = new NBTTagCompound();
            downloaderNode.save(nodeTag);
            nbt.setTag(NBT_NODE, nodeTag);
        }
    }

    @Override
    public Packet getDescriptionPacket() {
        NBTTagCompound tag = new NBTTagCompound();
        tag.setBoolean(NBT_LOADED, hddStack != null);
        tag.setInteger(NBT_STATE, getMachineState());
        tag.setString(NBT_ACTIVE_IMAGE, getActiveImageName());
        tag.setString(NBT_ACTIVE_TARGET, getActiveTargetId());
        tag.setString(NBT_STATUS, getLastStatus());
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
        clientState = tag.getInteger(NBT_STATE);
        clientActiveImage = tag.getString(NBT_ACTIVE_IMAGE);
        clientActiveTargetId = tag.getString(NBT_ACTIVE_TARGET);
        clientStatus = tag.getString(NBT_STATUS);
        if (worldObj != null) {
            worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
        }
    }

    // -------------------------------------------------------------------------
    // ISidedInventory (strictly locked while busy!)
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
        if (slot != SLOT_HDD || hddStack == null || count <= 0 || isBusy()) {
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
        if (isBusy()) {
            return;
        }
        if (stack != null && !isLargeHdd(stack)) {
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
        return "container.ocriscv.data_downloader";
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
        return slot == SLOT_HDD && !isBusy() && isLargeHdd(stack);
    }

    @Override
    public int[] getAccessibleSlotsFromSide(int side) {
        return ACCESSIBLE_SLOTS;
    }

    @Override
    public boolean canInsertItem(int slot, ItemStack stack, int side) {
        return slot == SLOT_HDD && !isBusy() && hddStack == null && isLargeHdd(stack);
    }

    @Override
    public boolean canExtractItem(int slot, ItemStack stack, int side) {
        return slot == SLOT_HDD && !isBusy() && hddStack != null;
    }
}
