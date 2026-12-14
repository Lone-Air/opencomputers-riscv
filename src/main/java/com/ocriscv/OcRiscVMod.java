package com.ocriscv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;

import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.network.NetworkSystem;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.chunk.Chunk;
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
import com.ocriscv.storage.BlockDataDownloader;
import com.ocriscv.storage.BlockDataEraser;
import com.ocriscv.storage.DriverLargeHdd;
import com.ocriscv.storage.DriverLargeMemory;
import com.ocriscv.storage.HddTier;
import com.ocriscv.storage.ItemBlockDataDownloader;
import com.ocriscv.storage.ItemLargeHdd;
import com.ocriscv.storage.ItemLargeMemory;
import com.ocriscv.storage.PacketDataEraserAction;
import com.ocriscv.storage.PacketDataEraserState;
import com.ocriscv.storage.RamTier;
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
import li.cil.oc.api.detail.ItemInfo;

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
    public static ItemSmartTerminal itemSmartTerminal;
    public static ItemSmartTerminalServer itemSmartTerminalServer;

    private static boolean dataEraserPacketsRegistered;

    private static volatile boolean serverStopping;
    private static volatile Boolean minecraftServerTerminatingOverrideForTest;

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
        registerOpticalAndStorageRecipes();
    }

    @Mod.EventHandler
    public void onServerAboutToStart(FMLServerAboutToStartEvent event) {
        serverStopping = false;
        ScreenT4LocalBridge.clearAll();
        AudioLocalBridge.clearAll();
        AudioServerManager.clearAll();
        SmartTerminalManager.clearAll();
        TileEntityNetworkConduit.clearPendingInits();
        RiscVArchitecture.clearPendingDetachEndpoints();
        RiscVArchitecture.endAutosaveCooperativeYield();
    }

    @Mod.EventHandler
    public void onServerStarting(FMLServerStartingEvent event) {
        serverStopping = false;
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

        ItemInfo baseEeprom = Items.get("eeprom");
        if (biosEeprom != null && baseEeprom != null) {
            ItemStack emptyEeprom = baseEeprom.createItemStack(1);
            if (emptyEeprom != null) {
                GameRegistry.addShapelessRecipe(biosEeprom.copy(), emptyEeprom, new ItemStack(Blocks.redstone_torch));
            }
        }
    }

    private void registerLinuxBootEeprom() {
        byte[] magic = "OCLINUX1".getBytes(StandardCharsets.US_ASCII);
        ItemStack linuxEeprom = Items.registerEEPROM(LINUX_BOOT_EEPROM_NAME, magic, null, false);
        LOG.info("Registered OpenComputers EEPROM '{}' ({} bytes)", LINUX_BOOT_EEPROM_NAME, magic.length);

        ItemInfo baseEeprom = Items.get("eeprom");
        if (linuxEeprom != null && baseEeprom != null) {
            ItemStack emptyEeprom = baseEeprom.createItemStack(1);
            if (emptyEeprom != null) {
                GameRegistry.addShapelessRecipe(
                    linuxEeprom.copy(),
                    emptyEeprom,
                    new ItemStack(net.minecraft.init.Items.compass));
            }
        }
    }

    private void registerEdk2UefiEeprom() {
        byte[] magic = RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII);
        ItemStack edk2Eeprom = Items.registerEEPROM(EDK2_UEFI_EEPROM_NAME, magic, null, false);
        LOG.info("Registered OpenComputers EEPROM '{}' ({} bytes)", EDK2_UEFI_EEPROM_NAME, magic.length);

        ItemInfo baseEeprom = Items.get("eeprom");
        if (edk2Eeprom != null && baseEeprom != null) {
            ItemStack anyEeprom = baseEeprom.createItemStack(1);
            if (anyEeprom != null) {
                // Shapeless recipe matches ANY OC EEPROM (blank, Lua BIOS, RISC-V BIOS, or RISC-V Linux)
                // because Minecraft ShapelessRecipes matches Item + metadata damage while ignoring NBT.
                GameRegistry.addShapelessRecipe(
                    edk2Eeprom.copy(),
                    anyEeprom,
                    new ItemStack(net.minecraft.init.Items.repeater));
            }
        }
    }

    private void registerRiscOsFloppy() {
        ItemStack floppy = Items.registerFloppy(RISCOS_FLOPPY_NAME, 6, new Callable<li.cil.oc.api.fs.FileSystem>() {

            @Override
            public li.cil.oc.api.fs.FileSystem call() {
                return FileSystem.fromClass(OcRiscVMod.class, MODID, "loot/riscos");
            }
        }, true);
        LOG.info("Registered OpenComputers loot floppy '{}'", RISCOS_FLOPPY_NAME);

        ItemInfo baseFloppy = Items.get("floppy");
        if (floppy != null && baseFloppy != null) {
            ItemStack emptyFloppy = baseFloppy.createItemStack(1);
            if (emptyFloppy != null) {
                GameRegistry.addShapelessRecipe(floppy.copy(), emptyFloppy, new ItemStack(Blocks.redstone_torch));
            }
        }
    }

    private void registerLibocSdkFloppy() {
        ItemStack floppy = Items.registerFloppy(LIBOC_SDK_FLOPPY_NAME, 12, new Callable<li.cil.oc.api.fs.FileSystem>() {

            @Override
            public li.cil.oc.api.fs.FileSystem call() {
                return FileSystem.fromClass(OcRiscVMod.class, MODID, "loot/liboc_sdk");
            }
        }, true);
        LOG.info("Registered OpenComputers loot floppy '{}'", LIBOC_SDK_FLOPPY_NAME);

        ItemInfo baseFloppy = Items.get("floppy");
        if (floppy != null && baseFloppy != null) {
            ItemStack emptyFloppy = baseFloppy.createItemStack(1);
            if (emptyFloppy != null) {
                GameRegistry
                    .addShapelessRecipe(floppy.copy(), emptyFloppy, new ItemStack(net.minecraft.init.Items.book));
            }
        }
    }

    private void registerOpticalAndStorageRecipes() {
        Object chip1 = ocOrFallback("chip1", net.minecraft.init.Items.redstone);
        Object chip2 = ocOrFallback("chip2", net.minecraft.init.Items.gold_ingot);
        Object chip3 = ocOrFallback("chip3", net.minecraft.init.Items.diamond);
        Object transistor = ocOrFallback("transistor", Blocks.glass_pane);

        // Optical Disc Drive (read-only)
        GameRegistry.addShapedRecipe(
            new ItemStack(blockOpticalDrive),
            "III",
            "GTG",
            "ICI",
            'I',
            net.minecraft.init.Items.iron_ingot,
            'G',
            Blocks.glass_pane,
            'T',
            transistor,
            'C',
            chip1);

        // Tier 4 TrueColor Pixel Screen
        Object screen3 = ocOrFallback("screen3", Blocks.glass_pane);
        Object gpu3 = ocOrFallback("graphicsCard3", net.minecraft.init.Items.diamond);
        GameRegistry.addShapedRecipe(
            new ItemStack(blockScreenT4),
            "GCG",
            "DSD",
            "GKG",
            'G',
            net.minecraft.init.Items.gold_ingot,
            'C',
            chip3,
            'D',
            gpu3,
            'S',
            screen3,
            'K',
            Blocks.glass_pane);

        // Tier 3 RISC-V Graphics Accelerator Card (Turbo T4 + 2D Hardware Accelerator + VirtIO-Gfx)
        GameRegistry.addShapedRecipe(
            new ItemStack(itemGraphicsAccelerator),
            "GDG",
            "RCR",
            "GMG",
            'G',
            net.minecraft.init.Items.gold_ingot,
            'D',
            net.minecraft.init.Items.diamond,
            'R',
            net.minecraft.init.Items.redstone,
            'C',
            chip3,
            'M',
            gpu3);

        // Tier 2 OC World Bridge Card (Linux org.ocriscv.bridge RPC + OC components & live signals)
        Object redstoneCard1 = ocOrFallback("redstoneCard1", Blocks.redstone_block);
        GameRegistry.addShapedRecipe(
            new ItemStack(itemOcBridgeCard),
            "GEG",
            "ICI",
            "GRG",
            'G',
            net.minecraft.init.Items.gold_ingot,
            'E',
            net.minecraft.init.Items.ender_pearl,
            'I',
            net.minecraft.init.Items.iron_ingot,
            'C',
            chip2,
            'R',
            redstoneCard1);

        // Optical Disc Burner (powered laser burner)
        Object capacitor = ocOrFallback("capacitor", Blocks.redstone_block);
        GameRegistry.addShapedRecipe(
            new ItemStack(blockOpticalBurner),
            "GCG",
            "RDR",
            "IPI",
            'G',
            net.minecraft.init.Items.gold_ingot,
            'C',
            chip2,
            'R',
            net.minecraft.init.Items.redstone,
            'D',
            new ItemStack(blockOpticalDrive),
            'I',
            net.minecraft.init.Items.iron_ingot,
            'P',
            capacitor);

        // Optical Disc Maker (powered optical press & ROM ISO stamper; replaces all 12 crafting-table disc recipes)
        GameRegistry.addShapedRecipe(
            new ItemStack(blockOpticalDiscMaker),
            "IPI",
            "GCG",
            "IKI",
            'I',
            net.minecraft.init.Items.iron_ingot,
            'P',
            Blocks.piston,
            'G',
            Blocks.glass_pane,
            'C',
            chip1,
            'K',
            capacitor);

        // Data Downloader (powered multi-format virtual hard disk flasher)
        Object baseHdd = ocOrFallback("hdd1", Blocks.iron_block);
        GameRegistry.addShapedRecipe(
            new ItemStack(blockDataDownloader),
            "ICI",
            "HPH",
            "IKI",
            'I',
            net.minecraft.init.Items.iron_ingot,
            'C',
            chip2,
            'H',
            Blocks.hopper,
            'P',
            baseHdd,
            'K',
            capacitor);

        // Hard Drive Data Eraser (powered magnetic degausser & world-save disk/RAID eraser)
        GameRegistry.addShapedRecipe(
            new ItemStack(blockDataEraser),
            "IRI",
            "BCB",
            "IKI",
            'I',
            net.minecraft.init.Items.iron_ingot,
            'R',
            Blocks.redstone_block,
            'B',
            Blocks.iron_bars,
            'C',
            chip1,
            'K',
            capacitor);

        // Progressive High-Capacity Hard Disk Drives (128 MB .. 64 GB)
        ItemStack hdd128 = ItemLargeHdd.createStack(itemLargeHdd, HddTier.MB_128);
        ItemStack hdd256 = ItemLargeHdd.createStack(itemLargeHdd, HddTier.MB_256);
        ItemStack hdd512 = ItemLargeHdd.createStack(itemLargeHdd, HddTier.MB_512);
        ItemStack hdd1g = ItemLargeHdd.createStack(itemLargeHdd, HddTier.GB_1);
        ItemStack hdd4g = ItemLargeHdd.createStack(itemLargeHdd, HddTier.GB_4);
        ItemStack hdd8g = ItemLargeHdd.createStack(itemLargeHdd, HddTier.GB_8);
        ItemStack hdd16g = ItemLargeHdd.createStack(itemLargeHdd, HddTier.GB_16);
        ItemStack hdd32g = ItemLargeHdd.createStack(itemLargeHdd, HddTier.GB_32);
        ItemStack hdd64g = ItemLargeHdd.createStack(itemLargeHdd, HddTier.GB_64);

        GameRegistry.addShapedRecipe(
            hdd128.copy(),
            "IRI",
            "IHI",
            "ICI",
            'I',
            net.minecraft.init.Items.iron_ingot,
            'R',
            net.minecraft.init.Items.redstone,
            'H',
            baseHdd,
            'C',
            chip1);

        GameRegistry.addShapedRecipe(
            hdd256.copy(),
            "GCG",
            "H H",
            "GRG",
            'G',
            net.minecraft.init.Items.gold_ingot,
            'C',
            chip2,
            'H',
            hdd128.copy(),
            'R',
            net.minecraft.init.Items.redstone);

        GameRegistry.addShapedRecipe(
            hdd512.copy(),
            "DCD",
            "H H",
            "DRD",
            'D',
            net.minecraft.init.Items.diamond,
            'C',
            chip2,
            'H',
            hdd256.copy(),
            'R',
            net.minecraft.init.Items.redstone);

        GameRegistry.addShapedRecipe(
            hdd1g.copy(),
            "DCD",
            "H H",
            "DED",
            'D',
            net.minecraft.init.Items.diamond,
            'C',
            chip3,
            'H',
            hdd512.copy(),
            'E',
            net.minecraft.init.Items.emerald);

        GameRegistry.addShapedRecipe(
            hdd4g.copy(),
            "EHE",
            "HCH",
            "EHE",
            'E',
            net.minecraft.init.Items.emerald,
            'H',
            hdd1g.copy(),
            'C',
            chip3);

        GameRegistry.addShapedRecipe(
            hdd8g.copy(),
            "DCD",
            "H H",
            "DBD",
            'D',
            net.minecraft.init.Items.diamond,
            'C',
            chip3,
            'H',
            hdd4g.copy(),
            'B',
            Blocks.emerald_block);

        GameRegistry.addShapedRecipe(
            hdd16g.copy(),
            "ECE",
            "H H",
            "EBE",
            'E',
            net.minecraft.init.Items.emerald,
            'C',
            chip3,
            'H',
            hdd8g.copy(),
            'B',
            Blocks.diamond_block);

        GameRegistry.addShapedRecipe(
            hdd32g.copy(),
            "BCB",
            "H H",
            "BEB",
            'B',
            Blocks.diamond_block,
            'C',
            chip3,
            'H',
            hdd16g.copy(),
            'E',
            Blocks.emerald_block);

        GameRegistry.addShapedRecipe(
            hdd64g.copy(),
            "ECE",
            "HNH",
            "ECE",
            'E',
            Blocks.emerald_block,
            'C',
            chip3,
            'H',
            hdd32g.copy(),
            'N',
            net.minecraft.init.Items.nether_star);

        // Progressive High-Capacity Memory Sticks (16 MB .. 512 MB)
        ItemStack ram16 = ItemLargeMemory.createStack(itemLargeMemory, RamTier.MB_16);
        ItemStack ram32 = ItemLargeMemory.createStack(itemLargeMemory, RamTier.MB_32);
        ItemStack ram64 = ItemLargeMemory.createStack(itemLargeMemory, RamTier.MB_64);
        ItemStack ram128 = ItemLargeMemory.createStack(itemLargeMemory, RamTier.MB_128);
        ItemStack ram256 = ItemLargeMemory.createStack(itemLargeMemory, RamTier.MB_256);
        ItemStack ram512 = ItemLargeMemory.createStack(itemLargeMemory, RamTier.MB_512);

        Object baseRam = ocOrFallback("ram1", net.minecraft.init.Items.iron_ingot);
        GameRegistry.addShapedRecipe(
            ram16.copy(),
            "GCG",
            "RMR",
            "III",
            'G',
            net.minecraft.init.Items.gold_ingot,
            'C',
            chip1,
            'R',
            net.minecraft.init.Items.redstone,
            'M',
            baseRam,
            'I',
            net.minecraft.init.Items.iron_ingot);

        GameRegistry.addShapedRecipe(
            ram32.copy(),
            "GCG",
            "M M",
            "GRG",
            'G',
            net.minecraft.init.Items.gold_ingot,
            'C',
            chip1,
            'M',
            ram16.copy(),
            'R',
            net.minecraft.init.Items.redstone);

        GameRegistry.addShapedRecipe(
            ram64.copy(),
            "GCG",
            "M M",
            "DRD",
            'G',
            net.minecraft.init.Items.gold_ingot,
            'C',
            chip2,
            'M',
            ram32.copy(),
            'D',
            net.minecraft.init.Items.diamond,
            'R',
            net.minecraft.init.Items.redstone);

        GameRegistry.addShapedRecipe(
            ram128.copy(),
            "DCD",
            "M M",
            "DRD",
            'D',
            net.minecraft.init.Items.diamond,
            'C',
            chip2,
            'M',
            ram64.copy(),
            'R',
            net.minecraft.init.Items.redstone);

        GameRegistry.addShapedRecipe(
            ram256.copy(),
            "DCD",
            "M M",
            "DED",
            'D',
            net.minecraft.init.Items.diamond,
            'C',
            chip3,
            'M',
            ram128.copy(),
            'E',
            net.minecraft.init.Items.emerald);

        GameRegistry.addShapedRecipe(
            ram512.copy(),
            "ECE",
            "M M",
            "EDE",
            'E',
            net.minecraft.init.Items.emerald,
            'C',
            chip3,
            'M',
            ram256.copy(),
            'D',
            net.minecraft.init.Items.diamond);

        // Multi-Lane Patch Cable (ocriscv:network_cable x 8) & Component-Isolating Network Jack (ocriscv:network_jack x 4)
        Object ocCable = ocOrFallback("cable", Blocks.iron_bars);
        Object jackChip = ocOrFallback("transistor", chip1);
        GameRegistry.addShapedRecipe(
            new ItemStack(itemNetworkCable, 8),
            "ICI",
            "GRG",
            "ICI",
            'I',
            net.minecraft.init.Items.iron_ingot,
            'C',
            ocCable,
            'G',
            net.minecraft.init.Items.gold_nugget,
            'R',
            net.minecraft.init.Items.redstone);

        GameRegistry.addShapedRecipe(
            new ItemStack(itemNetworkJack, 4),
            "IGI",
            "CTC",
            "III",
            'I',
            net.minecraft.init.Items.iron_ingot,
            'G',
            net.minecraft.init.Items.gold_ingot,
            'C',
            ocCable,
            'T',
            jackChip);

        // Precision Wire Cutter (ocriscv:wire_cutter)
        GameRegistry.addShapedRecipe(
            new ItemStack(itemWireCutter),
            " I ",
            "ISI",
            " R ",
            'I',
            net.minecraft.init.Items.iron_ingot,
            'S',
            net.minecraft.init.Items.shears,
            'R',
            net.minecraft.init.Items.redstone);

        // Full-Duplex Virtual Audio Subsystem: Sound Card (T2), Speaker, Microphone, Headphones, Headset
        GameRegistry.addShapedRecipe(
            new ItemStack(itemSoundCard),
            "GNG",
            "ICI",
            "GRG",
            'G',
            net.minecraft.init.Items.gold_ingot,
            'N',
            Blocks.noteblock,
            'I',
            net.minecraft.init.Items.iron_ingot,
            'C',
            chip2,
            'R',
            net.minecraft.init.Items.redstone);

        GameRegistry.addShapedRecipe(
            new ItemStack(blockSpeaker),
            "III",
            "BNB",
            "ICI",
            'I',
            net.minecraft.init.Items.iron_ingot,
            'B',
            Blocks.iron_bars,
            'N',
            Blocks.noteblock,
            'C',
            chip1);

        GameRegistry.addShapedRecipe(
            new ItemStack(blockMicrophone),
            "IBI",
            "IRI",
            "ICI",
            'I',
            net.minecraft.init.Items.iron_ingot,
            'B',
            Blocks.iron_bars,
            'R',
            net.minecraft.init.Items.redstone,
            'C',
            chip1);

        GameRegistry.addShapedRecipe(
            new ItemStack(itemHeadphones),
            "III",
            "W W",
            "C C",
            'I',
            net.minecraft.init.Items.iron_ingot,
            'W',
            Blocks.wool,
            'C',
            chip1);

        GameRegistry.addShapedRecipe(
            new ItemStack(itemHeadset),
            "III",
            "W W",
            "CMC",
            'I',
            net.minecraft.init.Items.iron_ingot,
            'W',
            Blocks.wool,
            'C',
            chip1,
            'M',
            blockMicrophone);

        GameRegistry.addShapelessRecipe(
            new ItemStack(itemHeadset),
            new ItemStack(itemHeadphones),
            new ItemStack(blockMicrophone));

        // Handheld Wireless Smart Terminal & Rack-Mountable Smart Terminal Server
        Object wlanCard = ocOrFallback("wlanCard2", ocOrFallback("wlanCard1", net.minecraft.init.Items.ender_pearl));
        Object ocKeyboard = ocOrFallback("keyboard", Blocks.stone_button);
        GameRegistry.addShapedRecipe(
            new ItemStack(itemSmartTerminalServer),
            "IWI",
            "CSC",
            "IKI",
            'I',
            net.minecraft.init.Items.iron_ingot,
            'W',
            wlanCard,
            'C',
            chip3,
            'S',
            new ItemStack(blockScreenT4),
            'K',
            ocKeyboard);

        GameRegistry.addShapedRecipe(
            new ItemStack(itemSmartTerminal),
            "GWG",
            "CSC",
            "PKP",
            'G',
            net.minecraft.init.Items.gold_ingot,
            'W',
            wlanCard,
            'C',
            chip2,
            'S',
            new ItemStack(blockScreenT4),
            'P',
            Blocks.glass_pane,
            'K',
            ocKeyboard);
    }

    private static Object ocOrFallback(String ocItemName, Object fallback) {
        ItemInfo info = Items.get(ocItemName);
        if (info != null) {
            ItemStack stack = info.createItemStack(1);
            if (stack != null) {
                return stack;
            }
        }
        return fallback;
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
