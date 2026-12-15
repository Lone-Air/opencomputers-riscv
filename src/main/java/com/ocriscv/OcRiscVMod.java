package com.ocriscv;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;

import net.minecraft.item.ItemStack;
import net.minecraft.network.NetworkSystem;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.RegionFileCache;
import net.minecraft.world.storage.ISaveFormat;
import net.minecraft.world.storage.SaveFormatOld;
import net.minecraft.world.storage.ThreadedFileIOBase;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.WorldEvent;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.ocriscv.audio.AudioLocalBridge;
import com.ocriscv.audio.AudioServerManager;
import com.ocriscv.audio.BlockMicrophone;
import com.ocriscv.audio.BlockSpeaker;
import com.ocriscv.audio.DriverSoundCard;
import com.ocriscv.audio.ItemHeadphones;
import com.ocriscv.audio.ItemPortableSpeaker;
import com.ocriscv.audio.ItemSoundCard;
import com.ocriscv.audio.TileEntityMicrophone;
import com.ocriscv.audio.TileEntitySpeaker;
import com.ocriscv.display.BlockScreenT4;
import com.ocriscv.display.DriverGraphicsAccelerator;
import com.ocriscv.display.ItemGraphicsAccelerator;
import com.ocriscv.display.ScreenT4LocalBridge;
import com.ocriscv.display.ScreenT4Packets;
import com.ocriscv.display.ScreenT4StreamExecutor;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.net.BlockNetworkConduit;
import com.ocriscv.net.ItemNetworkCable;
import com.ocriscv.net.ItemNetworkJack;
import com.ocriscv.net.ItemWireCutter;
import com.ocriscv.net.TileEntityNetworkConduit;
import com.ocriscv.oc.DriverOcBridgeCard;
import com.ocriscv.oc.ItemOcBridgeCard;
import com.ocriscv.oc.RiscVAnalyzerHandler;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.optical.BlockOpticalBurner;
import com.ocriscv.optical.BlockOpticalDiscMaker;
import com.ocriscv.optical.BlockOpticalDrive;
import com.ocriscv.optical.ItemBlockDiscMaker;
import com.ocriscv.optical.ItemOpticalDisc;
import com.ocriscv.optical.OcRiscVCreativeTab;
import com.ocriscv.optical.ServerIsoRegistry;
import com.ocriscv.optical.TileEntityOpticalBurner;
import com.ocriscv.optical.TileEntityOpticalDiscMaker;
import com.ocriscv.optical.TileEntityOpticalDrive;
import com.ocriscv.optical.gui.OcRiscVGuiHandler;
import com.ocriscv.optical.net.OcRiscVNetwork;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.recipe.OcRiscVRecipeRegistry;
import com.ocriscv.storage.AnvilRegionCompactor;
import com.ocriscv.storage.BlockDataDownloader;
import com.ocriscv.storage.BlockDataEraser;
import com.ocriscv.storage.DriverLargeHdd;
import com.ocriscv.storage.DriverLargeMemory;
import com.ocriscv.storage.ItemBlockDataDownloader;
import com.ocriscv.storage.ItemLargeHdd;
import com.ocriscv.storage.ItemLargeMemory;
import com.ocriscv.storage.PacketDataEraserAction;
import com.ocriscv.storage.PacketDataEraserState;
import com.ocriscv.storage.ServerDiskRegistry;
import com.ocriscv.storage.TileEntityDataDownloader;
import com.ocriscv.storage.TileEntityDataEraser;
import com.ocriscv.terminal.DriverSmartTerminalServer;
import com.ocriscv.terminal.ItemSmartTerminal;
import com.ocriscv.terminal.ItemSmartTerminalServer;
import com.ocriscv.terminal.SmartTerminalManager;
import com.ocriscv.terminal.SmartTerminalPackets;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.SidedProxy;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLInterModComms;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerAboutToStartEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppedEvent;
import cpw.mods.fml.common.event.FMLServerStoppingEvent;
import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.common.registry.GameRegistry;
import cpw.mods.fml.relauncher.Side;
import li.cil.oc.api.Driver;
import li.cil.oc.api.FileSystem;
import li.cil.oc.api.Items;
import li.cil.oc.api.Machine;

/**
 * OpenComputers (GTNH 1.7.10) addon providing a 64-bit RISC-V (RV64IMAC + Zicsr) CPU architecture,
 * a built-in RISC-V BIOS bootloader EEPROM, RiscOS bootable floppy disk, an Optical Disc Drive with
 * CD-ROM/CD-R/CD-RW burning &amp; bootable RISC-V Linux Live CDs, and high-capacity OC HDD &amp; Memory
 * modules.
 */
@Mod(
    modid = OcRiscVMod.MODID,
    version = Tags.VERSION,
    name = "OpenComputers RISC-V",
    acceptedMinecraftVersions = "[1.7.10]",
    dependencies = "required-after:OpenComputers")
public class OcRiscVMod {

    public static final String MODID = "ocriscv";
    public static final String MODNAME = "OpenComputers RISC-V";
    public static final Logger LOG = LogManager.getLogger(MODID);

    @Mod.Instance(OcRiscVMod.MODID)
    public static OcRiscVMod instance;

    @SidedProxy(clientSide = "com.ocriscv.ClientProxy", serverSide = "com.ocriscv.CommonProxy")
    public static CommonProxy proxy;

    public static final String BIOS_RESOURCE_PATH = "/assets/" + MODID + "/roms/riscv_bios.bin";
    public static final String BIOS_EEPROM_NAME = "EEPROM (RISC-V BIOS)";
    public static final String LINUX_BOOT_EEPROM_NAME = "EEPROM (RISC-V Linux)";
    public static final String EDK2_UEFI_EEPROM_NAME = "EEPROM (EDK II UEFI)";
    public static final String RISCOS_FLOPPY_NAME = "RiscOS (RISC-V)";
    public static final String LIBOC_SDK_FLOPPY_NAME = "OC-RISC-V C SDK (liboc)";

    public static BlockOpticalDrive blockOpticalDrive;
    public static BlockOpticalBurner blockOpticalBurner;
    public static BlockOpticalDiscMaker blockOpticalDiscMaker;
    public static BlockDataDownloader blockDataDownloader;
    public static BlockDataEraser blockDataEraser;
    public static BlockScreenT4 blockScreenT4;
    public static BlockNetworkConduit blockNetworkConduit;
    public static BlockSpeaker blockSpeaker;
    public static BlockMicrophone blockMicrophone;
    public static ItemOpticalDisc itemOpticalDisc;
    public static ItemLargeHdd itemLargeHdd;
    public static ItemLargeMemory itemLargeMemory;
    public static ItemGraphicsAccelerator itemGraphicsAccelerator;
    public static ItemOcBridgeCard itemOcBridgeCard;
    public static ItemNetworkCable itemNetworkCable;
    public static ItemNetworkJack itemNetworkJack;
    public static ItemWireCutter itemWireCutter;
    public static ItemSoundCard itemSoundCard;
    public static ItemHeadphones itemHeadphones;
    public static ItemHeadphones itemHeadset;
    public static ItemPortableSpeaker itemPortableSpeaker;
    public static ItemSmartTerminal itemSmartTerminal;
    public static ItemSmartTerminalServer itemSmartTerminalServer;

    private static boolean dataEraserPacketsRegistered;

    private static volatile boolean serverStopping;
    private static volatile Boolean minecraftServerTerminatingOverrideForTest;
    private static volatile File activeWorldSaveDir;
    private static volatile boolean serverReachedStarting;

    /**
     * Returns {@code true} while the Minecraft server is shutting down (between
     * {@link FMLServerStoppingEvent} and {@link FMLServerStoppedEvent}, when the live
     * {@link MinecraftServer} is terminating via direct {@code stopServer()}/{@code SIGTERM}/
     * {@code SIGINT}/crash-finally, or inside the dedicated server JVM shutdown hook), signaling
     * {@link RiscVArchitecture#save} to write full atomic external {@code .ocsnap} VM snapshots
     * instead of routine zero-lag autosave markers.
     */
    public static boolean isServerStopping() {
        if (serverStopping || isMinecraftServerTerminating()) {
            return true;
        }
        String threadName = Thread.currentThread()
            .getName();
        return threadName != null && threadName.contains("Server Shutdown");
    }

    /**
     * Inspects the live {@link MinecraftServer} instance (when present) to detect termination even
     * when {@link FMLServerStoppingEvent} is bypassed (e.g. JVM {@code SIGTERM}/{@code SIGINT}/
     * {@code Ctrl+C} shutdown hook invoking {@link MinecraftServer#stopServer()} directly).
     * Never returns {@code true} during server startup, initial chunk loading, normal runtime, or
     * standalone unit tests where {@link MinecraftServer#getServer()} is {@code null}.
     */
    public static boolean isMinecraftServerTerminating() {
        Boolean override = minecraftServerTerminatingOverrideForTest;
        if (override != null) {
            return override.booleanValue();
        }
        try {
            return isMinecraftServerTerminating(MinecraftServer.getServer());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Evaluates termination state for an explicit {@link MinecraftServer} instance: returns
     * {@code true} when {@code srv != null} and {@link MinecraftServer#isServerStopped()},
     * {@code !srv.isServerRunning()}, or {@link NetworkSystem#isAlive} has been cleared by
     * {@link NetworkSystem#terminateEndpoints()} at the beginning of
     * {@link MinecraftServer#stopServer()}.
     */
    public static boolean isMinecraftServerTerminating(MinecraftServer srv) {
        if (srv == null) {
            return false;
        }
        try {
            if (srv.isServerStopped() || !srv.isServerRunning()) {
                return true;
            }
            NetworkSystem net = srv.func_147137_ag();
            return net != null && !net.isAlive;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Overrides the server-stopping flag for standalone unit tests. */
    public static void setServerStoppingForTest(boolean stopping) {
        serverStopping = stopping;
    }

    /**
     * Overrides {@link #isMinecraftServerTerminating()} for standalone unit tests ({@code null}
     * restores live {@link MinecraftServer#getServer()} inspection).
     */
    public static void setMinecraftServerTerminatingOverrideForTest(Boolean terminating) {
        minecraftServerTerminatingOverrideForTest = terminating;
    }

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        OcRiscVConfig.synchronizeConfiguration(event.getSuggestedConfigurationFile());
        ServerIsoRegistry.init(event.getModConfigurationDirectory());
        ServerDiskRegistry.init(event.getModConfigurationDirectory());
        OcRiscVRecipeRegistry.init(event.getModConfigurationDirectory());

        blockOpticalDrive = new BlockOpticalDrive();
        GameRegistry.registerBlock(blockOpticalDrive, "optical_drive");
        GameRegistry.registerTileEntity(TileEntityOpticalDrive.class, MODID + ":optical_drive");

        blockOpticalBurner = new BlockOpticalBurner();
        GameRegistry.registerBlock(blockOpticalBurner, "optical_burner");
        GameRegistry.registerTileEntity(TileEntityOpticalBurner.class, MODID + ":optical_burner");

        blockOpticalDiscMaker = new BlockOpticalDiscMaker();
        GameRegistry.registerBlock(blockOpticalDiscMaker, ItemBlockDiscMaker.class, "disc_maker");
        GameRegistry.registerTileEntity(TileEntityOpticalDiscMaker.class, MODID + ":disc_maker");

        blockDataDownloader = new BlockDataDownloader();
        GameRegistry.registerBlock(blockDataDownloader, ItemBlockDataDownloader.class, "data_downloader");
        GameRegistry.registerTileEntity(TileEntityDataDownloader.class, MODID + ":data_downloader");

        blockDataEraser = new BlockDataEraser();
        GameRegistry.registerBlock(blockDataEraser, BlockDataEraser.ItemBlockDataEraser.class, "data_eraser");
        GameRegistry.registerTileEntity(TileEntityDataEraser.class, MODID + ":data_eraser");

        blockScreenT4 = new BlockScreenT4();
        GameRegistry.registerBlock(blockScreenT4, "screen_t4");
        GameRegistry.registerTileEntity(TileEntityScreenT4.class, MODID + ":screen_t4");

        blockNetworkConduit = new BlockNetworkConduit();
        GameRegistry.registerBlock(blockNetworkConduit, BlockNetworkConduit.REGISTRY_NAME);
        GameRegistry.registerTileEntity(TileEntityNetworkConduit.class, MODID + ":" + BlockNetworkConduit.REGISTRY_NAME);

        blockSpeaker = new BlockSpeaker();
        GameRegistry.registerBlock(blockSpeaker, BlockSpeaker.ItemBlockSpeaker.class, BlockSpeaker.REGISTRY_NAME);
        GameRegistry.registerTileEntity(TileEntitySpeaker.class, MODID + ":" + BlockSpeaker.REGISTRY_NAME);

        blockMicrophone = new BlockMicrophone();
        GameRegistry
            .registerBlock(blockMicrophone, BlockMicrophone.ItemBlockMicrophone.class, BlockMicrophone.REGISTRY_NAME);
        GameRegistry.registerTileEntity(TileEntityMicrophone.class, MODID + ":" + BlockMicrophone.REGISTRY_NAME);

        OcRiscVNetwork.init();
        if (!dataEraserPacketsRegistered) {
            dataEraserPacketsRegistered = true;
            OcRiscVNetwork.INSTANCE.registerMessage(
                PacketDataEraserAction.Handler.class,
                PacketDataEraserAction.class,
                PacketDataEraserAction.PACKET_ID,
                Side.SERVER);
            OcRiscVNetwork.INSTANCE.registerMessage(
                PacketDataEraserState.Handler.class,
                PacketDataEraserState.class,
                PacketDataEraserState.PACKET_ID,
                Side.CLIENT);
        }

        itemOpticalDisc = new ItemOpticalDisc();
        GameRegistry.registerItem(itemOpticalDisc, "optical_disc");
        OcRiscVCreativeTab.INSTANCE.setIconItem(itemOpticalDisc);

        itemLargeHdd = new ItemLargeHdd();
        GameRegistry.registerItem(itemLargeHdd, "large_hdd");

        itemLargeMemory = new ItemLargeMemory();
        GameRegistry.registerItem(itemLargeMemory, "large_memory");

        itemGraphicsAccelerator = new ItemGraphicsAccelerator();
        GameRegistry.registerItem(itemGraphicsAccelerator, ItemGraphicsAccelerator.REGISTRY_NAME);

        itemOcBridgeCard = new ItemOcBridgeCard();
        GameRegistry.registerItem(itemOcBridgeCard, ItemOcBridgeCard.REGISTRY_NAME);

        itemNetworkCable = new ItemNetworkCable();
        GameRegistry.registerItem(itemNetworkCable, ItemNetworkCable.REGISTRY_NAME);

        itemNetworkJack = new ItemNetworkJack();
        GameRegistry.registerItem(itemNetworkJack, ItemNetworkJack.REGISTRY_NAME);

        itemWireCutter = new ItemWireCutter();
        GameRegistry.registerItem(itemWireCutter, ItemWireCutter.REGISTRY_NAME);

        itemSoundCard = new ItemSoundCard();
        GameRegistry.registerItem(itemSoundCard, ItemSoundCard.REGISTRY_NAME);

        itemHeadphones = new ItemHeadphones(false);
        GameRegistry.registerItem(itemHeadphones, ItemHeadphones.REGISTRY_NAME_HEADPHONES);

        itemHeadset = new ItemHeadphones(true);
        GameRegistry.registerItem(itemHeadset, ItemHeadphones.REGISTRY_NAME_HEADSET);

        itemPortableSpeaker = new ItemPortableSpeaker();
        GameRegistry.registerItem(itemPortableSpeaker, ItemPortableSpeaker.REGISTRY_NAME);

        itemSmartTerminal = new ItemSmartTerminal();
        GameRegistry.registerItem(itemSmartTerminal, ItemSmartTerminal.REGISTRY_NAME);

        itemSmartTerminalServer = new ItemSmartTerminalServer();
        GameRegistry.registerItem(itemSmartTerminalServer, ItemSmartTerminalServer.REGISTRY_NAME);
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        // Per OpenComputers API contract, architectures, drivers, and loot items must be registered in init.
        Machine.add(RiscVArchitecture.class);
        LOG.info("Registered OpenComputers architecture: {}", RiscVArchitecture.ARCHITECTURE_NAME);

        Driver.add(new DriverLargeHdd(itemLargeHdd));
        Driver.add(new DriverLargeMemory(itemLargeMemory));
        Driver.add(new DriverGraphicsAccelerator(itemGraphicsAccelerator));
        Driver.add(new DriverOcBridgeCard(itemOcBridgeCard));
        Driver.add(new DriverSoundCard(itemSoundCard));
        Driver.add(new DriverSmartTerminalServer(itemSmartTerminalServer));
        LOG.info(
            "Registered OpenComputers Large HDD, Large Memory, Graphics Accelerator, OC Bridge, Sound Card, and Smart Terminal Server drivers");

        MinecraftForge.EVENT_BUS.register(new RiscVAnalyzerHandler());
        LOG.info("Registered OpenComputers Analyzer RISC-V diagnostics handler");

        MinecraftForge.EVENT_BUS.register(new VmLifecycleHandler());
        LOG.info("Registered RISC-V VM chunk/world unload snapshot lifecycle handler");

        FMLCommonHandler.instance()
            .bus()
            .register(new ConsoleTickHandler());
        RiscVArchitecture.setServerTickConsoleFlushActive(true);
        LOG.info("Registered decoupled ServerTickEvent OC GPU console flusher");

        NetworkRegistry.INSTANCE.registerGuiHandler(this, new OcRiscVGuiHandler());
        if (proxy != null) {
            proxy.registerRenderers();
        }

        registerBuiltInBios();
        registerLinuxBootEeprom();
        registerEdk2UefiEeprom();
        registerRiscOsFloppy();
        registerLibocSdkFloppy();
        OcRiscVRecipeRegistry.registerAllRecipes();
        sendNeiUnofficialImc();
    }

    /**
     * Registers GTNH NotEnoughItems Unofficial handler metadata and catalyst info via FML IMC so
     * the Optical Disc Maker tab displays its icon, dimensions, and catalyst button automatically
     * when NEI is present (silently ignored when NEI is absent or on dedicated servers).
     */
    private static void sendNeiUnofficialImc() {
        final String handlerFqcn = "com.ocriscv.optical.client.nei.OpticalDiscMakerNeiHandler";
        final String discMakerItemId = MODID + ":disc_maker";

        net.minecraft.nbt.NBTTagCompound handlerInfo = new net.minecraft.nbt.NBTTagCompound();
        handlerInfo.setString("handler", handlerFqcn);
        handlerInfo.setString("modName", MODNAME);
        handlerInfo.setString("modId", MODID);
        handlerInfo.setBoolean("modRequired", true);
        handlerInfo.setString("itemName", discMakerItemId);
        handlerInfo.setInteger("handlerHeight", 65);
        handlerInfo.setInteger("handlerWidth", 166);
        handlerInfo.setInteger("maxRecipesPerPage", 2);
        FMLInterModComms.sendMessage("NotEnoughItems", "registerHandlerInfo", handlerInfo);

        net.minecraft.nbt.NBTTagCompound catalystInfo = new net.minecraft.nbt.NBTTagCompound();
        catalystInfo.setString("handlerID", handlerFqcn);
        catalystInfo.setString("itemName", discMakerItemId);
        catalystInfo.setInteger("priority", 0);
        FMLInterModComms.sendMessage("NotEnoughItems", "registerCatalystInfo", catalystInfo);
    }

    @Mod.EventHandler
    public void onServerAboutToStart(FMLServerAboutToStartEvent event) {
        serverStopping = false;
        serverReachedStarting = false;
        activeWorldSaveDir = null;
        ScreenT4LocalBridge.clearAll();
        AudioLocalBridge.clearAll();
        AudioServerManager.clearAll();
        SmartTerminalManager.clearAll();
        TileEntityNetworkConduit.clearPendingInits();
        RiscVArchitecture.clearPendingDetachEndpoints();
        RiscVArchitecture.endAutosaveCooperativeYield();
        if (event != null) {
            File worldDir = resolveWorldDirectoryReadOnly(event.getServer());
            drainAnvilIoAndCompactWorldRegions(worldDir, "server startup");
        }
    }

    @Mod.EventHandler
    public void onServerStarting(FMLServerStartingEvent event) {
        serverStopping = false;
        if (event != null) {
            activeWorldSaveDir = resolveLoadedWorldDirectory(event.getServer());
        }
        serverReachedStarting = true;
        RiscVArchitecture.endAutosaveCooperativeYield();
        TileEntityDataDownloader.cleanupOrphanedTempFiles();
    }

    @Mod.EventHandler
    public void onServerStopping(FMLServerStoppingEvent event) {
        serverStopping = true;
        TileEntityDataDownloader.shutdownAllDownloads();
        RiscVArchitecture.markAllActiveVmChunksModifiedForShutdown();
        RiscVArchitecture.beginAutosaveCooperativeYield(10_000_000_000L);
        RiscVArchitecture.flushAllUefiNvramOnServerThread(true);
        SparseDiskBlockBackend.flushAllCoalescedSyncs();
    }

    @Mod.EventHandler
    public void onServerStopped(FMLServerStoppedEvent event) {
        serverStopping = false;
        File stoppedWorldDir = activeWorldSaveDir;
        boolean reachedStarting = serverReachedStarting;
        activeWorldSaveDir = null;
        serverReachedStarting = false;
        TileEntityDataDownloader.shutdownAllDownloads();
        ScreenT4LocalBridge.clearAll();
        ScreenT4Packets.clearServerTasks();
        ScreenT4StreamExecutor.shutdown();
        AudioLocalBridge.clearAll();
        AudioServerManager.clearAll();
        SmartTerminalManager.clearAll();
        TileEntityNetworkConduit.clearPendingInits();
        RiscVArchitecture.clearPendingDetachEndpoints();
        RiscVArchitecture.endAutosaveCooperativeYield();
        RiscVArchitecture.flushAllUefiNvramOnServerThread(true);
        SparseDiskBlockBackend.flushAllCoalescedSyncs();
        if (reachedStarting && stoppedWorldDir != null) {
            drainAnvilIoAndCompactWorldRegions(stoppedWorldDir, "server shutdown");
        }
    }

    private static File resolveWorldDirectoryReadOnly(MinecraftServer server) {
        if (server == null) {
            return null;
        }
        try {
            ISaveFormat fmt = server.getActiveAnvilConverter();
            String folderName = server.getFolderName();
            if (fmt instanceof SaveFormatOld && folderName != null && !folderName.isEmpty()) {
                File savesDir = ((SaveFormatOld) fmt).savesDirectory;
                if (savesDir != null) {
                    return new File(savesDir, folderName);
                }
            }
        } catch (Throwable t) {
            LOG.warn("Unable to resolve world save directory prior to startup compaction", t);
        }
        return null;
    }

    private static File resolveLoadedWorldDirectory(MinecraftServer server) {
        if (server == null || server.worldServers == null || server.worldServers.length == 0) {
            return null;
        }
        try {
            WorldServer overworld = server.worldServers[0];
            if (overworld != null && overworld.getSaveHandler() != null) {
                return overworld.getSaveHandler()
                    .getWorldDirectory();
            }
        } catch (Throwable t) {
            LOG.warn("Unable to resolve active world save directory during server starting", t);
        }
        return null;
    }

    private static void drainAnvilIoAndCompactWorldRegions(File worldDir, String phase) {
        if (!OcRiscVConfig.enableAutoRegionCompaction || worldDir == null) {
            return;
        }
        try {
            if (!worldDir.isDirectory() || !new File(worldDir, "level.dat").isFile()) {
                return;
            }
            try {
                ThreadedFileIOBase.threadedIOInstance.waitForFinish();
            } catch (InterruptedException ie) {
                Thread.currentThread()
                    .interrupt();
                LOG.warn("Interrupted while draining ThreadedFileIOBase before {} region compaction; skipping", phase);
                return;
            }
            RegionFileCache.clearRegionFileReferences();
            AnvilRegionCompactor.compactWorldRegions(worldDir);
        } catch (Throwable t) {
            LOG.warn("Automatic Anvil region compaction failed during {} (non-fatal)", phase, t);
        }
    }

    /**
     * Forge world/chunk unload lifecycle handler ensuring RISC-V VMs whose chunks unload save a
     * full external {@code .ocsnap} snapshot right before Minecraft writes chunk NBT, and flushing
     * virtual disk backends synchronously before OpenComputers disposes machines on world unload.
     */
    public static final class VmLifecycleHandler {

        @SubscribeEvent(priority = EventPriority.HIGH)
        public void onChunkUnload(ChunkEvent.Unload event) {
            if (event == null || event.world == null || event.world.isRemote) {
                return;
            }
            Chunk chunk = event.getChunk();
            if (chunk == null) {
                return;
            }
            RiscVArchitecture.markPendingUnloadSnapshotsForChunk(event.world, chunk.xPosition, chunk.zPosition);
        }

        @SubscribeEvent(priority = EventPriority.HIGH)
        public void onWorldUnload(WorldEvent.Unload event) {
            if (event == null || event.world == null || event.world.isRemote) {
                return;
            }
            RiscVArchitecture.ensureExternalSnapshotsSavedForUnloadingWorld(event.world);
            RiscVArchitecture.flushActiveArchitecturesForWorld(event.world);
            SparseDiskBlockBackend.flushAllCoalescedSyncs();
        }
    }

    /**
     * Lightweight FML server-tick handler flushing dirty RISC-V Linux/UEFI console snapshots to
     * OpenComputers GPUs on the server thread (up to 20 FPS) without ever pausing CPU worker slices,
     * and signaling running VMs to cooperatively release {@code synchronized(machine)} right before
     * Minecraft's 900-tick periodic world autosave.
     */
    public static final class ConsoleTickHandler {

        private static final int MC_AUTOSAVE_INTERVAL_TICKS = 900;
        private static final long AUTOSAVE_YIELD_MAX_NANOS = 500_000_000L;

        /**
         * High-priority tick pre-check running before {@code World.updateEntities()} (START) and
         * before OpenComputers's {@code NORMAL}-priority {@code EventHandler.onServerTick(Phase.END)}
         * so decoupled vCPU harts receive a non-blocking stop hint and refresh cached pause state
         * BEFORE {@code Machine.close()} executes under {@code synchronized(machine) -> synchronized(state)}.
         */
        @SubscribeEvent(priority = EventPriority.HIGH)
        public void onServerTickHighPriority(TickEvent.ServerTickEvent event) {
            if (event == null) {
                return;
            }
            RiscVArchitecture.preTickActiveArchitecturesOnServerThread();
        }

        @SubscribeEvent
        public void onServerTick(TickEvent.ServerTickEvent event) {
            if (event == null) {
                return;
            }
            int tick = currentServerTickCounter();
            if (event.phase == TickEvent.Phase.START) {
                if (!isServerStopping() && tick > 0 && (tick % MC_AUTOSAVE_INTERVAL_TICKS) == 0) {
                    RiscVArchitecture.beginAutosaveCooperativeYield(AUTOSAVE_YIELD_MAX_NANOS);
                }
                // Drain Netty-marshalled T4 screen & Smart Terminal packets strictly on the
                // Minecraft server tick thread before display sync and World.updateEntities().
                ScreenT4Packets.drainServerTasks();
                SmartTerminalPackets.drainServerTasks();
                // Sync T4 framebuffer/GPU/2D-accel displays BEFORE World.updateEntities() runs
                // TileEntityScreenT4.updateEntity(), eliminating 50 ms (1-tick) frame lag!
                RiscVArchitecture.syncAllT4DisplaysOnServerThread();
                return;
            }
            if (event.phase == TickEvent.Phase.END) {
                if (!isServerStopping()) {
                    if (tick > 0 && (tick % MC_AUTOSAVE_INTERVAL_TICKS) == (MC_AUTOSAVE_INTERVAL_TICKS - 1)) {
                        // Tick 899 END -> yield during the ~50ms window before tick 900 saveAllWorlds().
                        RiscVArchitecture.beginAutosaveCooperativeYield(AUTOSAVE_YIELD_MAX_NANOS);
                    } else if (RiscVArchitecture.isAutosaveYieldActive()) {
                        // Tick 900 END (autosave finished) or any normal tick -> resume immediately.
                        RiscVArchitecture.endAutosaveCooperativeYield();
                    }
                }
                RiscVArchitecture.flushAllPendingConsolesOnServerThread();
                RiscVArchitecture.drainAllOcBridgesOnServerThread();
                RiscVArchitecture.drainAllVmNetEndpointsOnServerThread();
                AudioServerManager.tickServer();
                SmartTerminalManager.tickServer();
                TileEntityNetworkConduit.drainPendingInits();
                RiscVArchitecture.syncAllScsiStorageOnServerThread();
                RiscVArchitecture.flushAllUefiNvramOnServerThread(false);
            }
        }

        private static int currentServerTickCounter() {
            try {
                MinecraftServer server = MinecraftServer.getServer();
                return (server != null) ? server.getTickCounter() : -1;
            } catch (Throwable ignored) {
                return -1;
            }
        }
    }

    private void registerBuiltInBios() {
        byte[] biosCode = readResourceBytes(BIOS_RESOURCE_PATH);
        if (biosCode == null || biosCode.length == 0) {
            LOG.error("Failed to load built-in RISC-V BIOS from {}", BIOS_RESOURCE_PATH);
            return;
        }
        ItemStack biosEeprom = Items.registerEEPROM(BIOS_EEPROM_NAME, biosCode, null, false);
        LOG.info("Registered OpenComputers EEPROM '{}' ({} bytes)", BIOS_EEPROM_NAME, biosCode.length);
        OcRiscVRecipeRegistry.registerSpecialStack(OcRiscVRecipeRegistry.SPECIAL_EEPROM_BIOS, biosEeprom);
    }

    private void registerLinuxBootEeprom() {
        byte[] magic = "OCLINUX1".getBytes(StandardCharsets.US_ASCII);
        ItemStack linuxEeprom = Items.registerEEPROM(LINUX_BOOT_EEPROM_NAME, magic, null, false);
        LOG.info("Registered OpenComputers EEPROM '{}' ({} bytes)", LINUX_BOOT_EEPROM_NAME, magic.length);
        OcRiscVRecipeRegistry.registerSpecialStack(OcRiscVRecipeRegistry.SPECIAL_EEPROM_LINUX, linuxEeprom);
    }

    private void registerEdk2UefiEeprom() {
        byte[] magic = RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII);
        ItemStack edk2Eeprom = Items.registerEEPROM(EDK2_UEFI_EEPROM_NAME, magic, null, false);
        LOG.info("Registered OpenComputers EEPROM '{}' ({} bytes)", EDK2_UEFI_EEPROM_NAME, magic.length);
        OcRiscVRecipeRegistry.registerSpecialStack(OcRiscVRecipeRegistry.SPECIAL_EEPROM_EDK2, edk2Eeprom);
    }

    private void registerRiscOsFloppy() {
        ItemStack floppy = Items.registerFloppy(RISCOS_FLOPPY_NAME, 6, new Callable<li.cil.oc.api.fs.FileSystem>() {

            @Override
            public li.cil.oc.api.fs.FileSystem call() {
                return FileSystem.fromClass(OcRiscVMod.class, MODID, "loot/riscos");
            }
        }, true);
        LOG.info("Registered OpenComputers loot floppy '{}'", RISCOS_FLOPPY_NAME);
        OcRiscVRecipeRegistry.registerSpecialStack(OcRiscVRecipeRegistry.SPECIAL_FLOPPY_RISCOS, floppy);
    }

    private void registerLibocSdkFloppy() {
        ItemStack floppy = Items.registerFloppy(LIBOC_SDK_FLOPPY_NAME, 12, new Callable<li.cil.oc.api.fs.FileSystem>() {

            @Override
            public li.cil.oc.api.fs.FileSystem call() {
                return FileSystem.fromClass(OcRiscVMod.class, MODID, "loot/liboc_sdk");
            }
        }, true);
        LOG.info("Registered OpenComputers loot floppy '{}'", LIBOC_SDK_FLOPPY_NAME);
        OcRiscVRecipeRegistry.registerSpecialStack(OcRiscVRecipeRegistry.SPECIAL_FLOPPY_LIBOC_SDK, floppy);
    }

    public static byte[] readResourceBytes(String path) {
        InputStream in = OcRiscVMod.class.getResourceAsStream(path);
        if (in == null) {
            return null;
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    out.write(buf, 0, n);
                }
            }
            return out.toByteArray();
        } catch (IOException e) {
            LOG.error("I/O error reading resource {}", path, e);
            return null;
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {}
        }
    }
}
