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
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.storage.disk.DiskImageProbeResult;
import com.ocriscv.storage.disk.VirtualDiskImageFactory;
import com.ocriscv.storage.disk.VirtualDiskImageReader;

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
 * ({@code 128 MB .. 4 GB}) in slot {@code 0}, locks slot/hopper insertion &amp; extraction while
 * active, streams any of the 8 supported virtual disk formats off-thread into a temporary sparse
 * {@code .svhd.downloading.<jobId>.tmp} file, gates execution on OC power ({@value #START_COST} OC
 * start, {@value #TICK_ENERGY_COST} OC/tick with automatic pause/resume), and commits atomically on
 * the Minecraft server thread onto {@code <worldSave>/ocriscv/disks/<uuid>.svhd} and the HDD's NBT.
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

    private static final AtomicLong NEXT_JOB_ID = new AtomicLong(1L);
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger(1);
    private static final Object POOL_LOCK = new Object();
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
    private String clientStatus = "Ready";

    private static final class DownloadJob {

        final long jobId;
        final String imageName;
        final File sourceFile;
        final String targetUuid;
        final long targetCapacityBytes;
        final File targetSvhdFile;
        final File tempSvhdFile;
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);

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

        DownloadJob(long jobId, String imageName, File sourceFile, String targetUuid, long targetCapacityBytes,
            File targetSvhdFile, File tempSvhdFile, long initialTotalVirtualBytes) {
            this.jobId = jobId;
            this.imageName = imageName;
            this.sourceFile = sourceFile;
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

    public String getActiveImageName() {
        if (worldObj != null && worldObj.isRemote) {
            return clientActiveImage != null ? clientActiveImage : "";
        }
        DownloadJob job = activeJob;
        return job != null ? job.imageName : "";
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

    // -------------------------------------------------------------------------
    // Core Download Lifecycle (GUI + OC Component API)
    // -------------------------------------------------------------------------

    /**
     * Starts an asynchronous download of {@code imageName} from {@link ServerDiskRegistry} onto the
     * currently inserted {@link ItemLargeHdd}.
     *
     * @return {@code null} on success, or an error reason string on rejection
     */
    public String startDownload(String imageName) {
        if (activeJob != null) {
            return "Download already in progress";
        }
        if (hddStack == null || !isLargeHdd(hddStack)) {
            return "Insert an OC Large HDD (128 MB - 4 GB) first";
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
        HddTier tier = ItemLargeHdd.getTier(hddStack);
        long capacityBytes = tier.getCapacityBytes();
        if (probe.exactSize && probe.virtualSizeBytes > capacityBytes) {
            return "Image (" + ItemLargeHdd.formatByteSize(probe.virtualSizeBytes)
                + ") exceeds HDD capacity ("
                + tier.getDisplayCapacity()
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

        // Preserve existing HDD UUID if present, otherwise allocate a fresh UUID (committed on success only)
        String existingAddr = DriverLargeHdd.getAddress(hddStack);
        String targetUuid = DriverLargeHdd.isValidUuid(existingAddr) ? existingAddr
            : UUID.randomUUID()
                .toString();

        if (!consumePower(START_COST)) {
            return "Insufficient OC power (need " + Math.round(START_COST) + " OC)";
        }

        long jobId = NEXT_JOB_ID.getAndIncrement();
        File targetSvhd = new File(disksDir, targetUuid + ".svhd");
        File tempSvhd = new File(disksDir, targetUuid + ".svhd.downloading." + jobId + ".tmp");

        final DownloadJob job = new DownloadJob(
            jobId,
            cleanName,
            sourceFile,
            targetUuid,
            capacityBytes,
            targetSvhd,
            tempSvhd,
            probe.virtualSizeBytes);

        this.selectedImageName = cleanName;
        this.activeJob = job;
        this.lastStatus = "Downloading: " + cleanName;
        ACTIVE_DOWNLOADERS.add(this);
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
            deleteQuietly(tempSvhd);
            this.lastStatus = "Error: worker pool unavailable";
            markDirty();
            syncBlockUpdate();
            return this.lastStatus;
        }
        return null;
    }

    public String startDownloadFromGui(String imageName) {
        String err = startDownload(imageName);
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
        if (job.workerFinished) {
            activeJob = null;
            ACTIVE_DOWNLOADERS.remove(this);
            if (job.workerSucceeded && !job.cancelFlag.get() && hddStack != null && isLargeHdd(hddStack)) {
                commitCompletedJob(job);
            } else {
                deleteQuietly(job.tempSvhdFile);
                if (job.cancelFlag.get()) {
                    lastStatus = "Download cancelled";
                } else {
                    lastStatus = "Error: " + (job.workerError != null ? job.workerError : "Download failed");
                }
                markDirty();
                syncBlockUpdate();
                notifyComparator();
            }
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
                lastStatus = "Downloading: " + job.imageName;
                syncBlockUpdate();
            }
        }
    }

    private void commitCompletedJob(DownloadJob job) {
        try {
            moveAtomically(job.tempSvhdFile, job.targetSvhdFile);
            // Commit persistent UUID, truncated filesystem label (<= 16 chars), and image name onto HDD NBT
            NBTTagCompound data = DriverLargeHdd.getOrCreateDataTag(hddStack);
            NBTTagCompound nodeTag = data.hasKey(DriverLargeHdd.NODE_TAG)
                ? data.getCompoundTag(DriverLargeHdd.NODE_TAG)
                : new NBTTagCompound();
            nodeTag.setString(DriverLargeHdd.ADDRESS_TAG, job.targetUuid);
            data.setTag(DriverLargeHdd.NODE_TAG, nodeTag);

            String label = deriveLabelFromFilename(job.imageName);
            DriverLargeHdd.setLabel(hddStack, label);
            DriverLargeHdd.setImageName(hddStack, job.imageName);

            lastStatus = "Flashed: " + job.imageName;
            if (worldObj != null && !worldObj.isRemote) {
                worldObj.playSoundEffect(xCoord + 0.5D, yCoord + 0.5D, zCoord + 0.5D, "random.orb", 0.6F, 1.2F);
            }
        } catch (IOException e) {
            deleteQuietly(job.tempSvhdFile);
            lastStatus = "Commit failed: " + e.getMessage();
            OcRiscVMod.LOG.warn("Failed to atomically commit downloaded SVHD image {}", job.imageName, e);
        }
        markDirty();
        syncBlockUpdate();
        notifyComparator();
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

    @Callback(doc = "function():table -- Returns current downloader status, HDD info, progress, speed, and energy.")
    public Object[] getStatus(Context context, Arguments args) {
        Map<String, Object> info = new LinkedHashMap<String, Object>();
        DownloadJob job = activeJob;
        info.put("busy", Boolean.valueOf(job != null));
        info.put("paused", Boolean.valueOf(job != null && job.powerPaused));
        info.put("state", Integer.valueOf(getMachineState()));
        info.put("status", getLastStatus());
        info.put("image", job != null ? job.imageName : "");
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
        return new Object[] { info };
    }

    @Callback(doc = "function(name:string):boolean, string -- Starts downloading a server disk image onto the HDD.")
    public Object[] startDownload(Context context, Arguments args) {
        String name = args != null ? args.checkString(0) : null;
        String err = startDownload(name);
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
        tag.setString(NBT_STATUS, getLastStatus());
        return new S35PacketUpdateTileEntity(xCoord, yCoord, zCoord, 0, tag);
    }

    @Override
    public void onDataPacket(NetworkManager net, S35PacketUpdateTileEntity pkt) {
        NBTTagCompound tag = pkt.func_148857_g();
        if (tag == null) {
            return;
        }
        clientLoaded = tag.getBoolean(NBT_LOADED);
        clientState = tag.getInteger(NBT_STATE);
        clientActiveImage = tag.getString(NBT_ACTIVE_IMAGE);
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
