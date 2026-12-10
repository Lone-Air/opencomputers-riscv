package com.ocriscv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;

import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.WorldEvent;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.ocriscv.display.BlockScreenT4;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.oc.RiscVAnalyzerHandler;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.optical.BlockOpticalBurner;
import com.ocriscv.optical.BlockOpticalDrive;
import com.ocriscv.optical.ItemOpticalDisc;
import com.ocriscv.optical.OcRiscVCreativeTab;
import com.ocriscv.optical.ServerIsoRegistry;
import com.ocriscv.optical.TileEntityOpticalBurner;
import com.ocriscv.optical.TileEntityOpticalDrive;
import com.ocriscv.optical.gui.OcRiscVGuiHandler;
import com.ocriscv.optical.net.OcRiscVNetwork;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.storage.DriverLargeHdd;
import com.ocriscv.storage.DriverLargeMemory;
import com.ocriscv.storage.HddTier;
import com.ocriscv.storage.ItemLargeHdd;
import com.ocriscv.storage.ItemLargeMemory;
import com.ocriscv.storage.RamTier;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.SidedProxy;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppedEvent;
import cpw.mods.fml.common.event.FMLServerStoppingEvent;
import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.common.registry.GameRegistry;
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
    public static final String RISCOS_FLOPPY_NAME = "RiscOS (RISC-V)";

    public static BlockOpticalDrive blockOpticalDrive;
    public static BlockOpticalBurner blockOpticalBurner;
    public static BlockScreenT4 blockScreenT4;
    public static ItemOpticalDisc itemOpticalDisc;
    public static ItemLargeHdd itemLargeHdd;
    public static ItemLargeMemory itemLargeMemory;

    private static volatile boolean serverStopping;

    /**
     * Returns {@code true} while the Minecraft server is shutting down (between
     * {@link FMLServerStoppingEvent} and {@link FMLServerStoppedEvent}, or inside the dedicated
     * server JVM shutdown hook), signaling {@link RiscVArchitecture#save} to write full atomic
     * external {@code .ocsnap} VM snapshots instead of routine zero-lag autosave markers.
     */
    public static boolean isServerStopping() {
        if (serverStopping) {
            return true;
        }
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && (!server.isServerRunning() || server.isServerStopped())) {
                return true;
            }
        } catch (Throwable ignored) {}
        String threadName = Thread.currentThread()
            .getName();
        return threadName != null && threadName.contains("Server Shutdown");
    }

    /** Overrides the server-stopping flag for standalone unit tests. */
    public static void setServerStoppingForTest(boolean stopping) {
        serverStopping = stopping;
    }

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        OcRiscVConfig.synchronizeConfiguration(event.getSuggestedConfigurationFile());
        ServerIsoRegistry.init(event.getModConfigurationDirectory());

        blockOpticalDrive = new BlockOpticalDrive();
        GameRegistry.registerBlock(blockOpticalDrive, "optical_drive");
        GameRegistry.registerTileEntity(TileEntityOpticalDrive.class, MODID + ":optical_drive");

        blockOpticalBurner = new BlockOpticalBurner();
        GameRegistry.registerBlock(blockOpticalBurner, "optical_burner");
        GameRegistry.registerTileEntity(TileEntityOpticalBurner.class, MODID + ":optical_burner");

        blockScreenT4 = new BlockScreenT4();
        GameRegistry.registerBlock(blockScreenT4, "screen_t4");
        GameRegistry.registerTileEntity(TileEntityScreenT4.class, MODID + ":screen_t4");

        OcRiscVNetwork.init();

        itemOpticalDisc = new ItemOpticalDisc();
        GameRegistry.registerItem(itemOpticalDisc, "optical_disc");
        OcRiscVCreativeTab.INSTANCE.setIconItem(itemOpticalDisc);

        itemLargeHdd = new ItemLargeHdd();
        GameRegistry.registerItem(itemLargeHdd, "large_hdd");

        itemLargeMemory = new ItemLargeMemory();
        GameRegistry.registerItem(itemLargeMemory, "large_memory");
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        // Per OpenComputers API contract, architectures, drivers, and loot items must be registered in init.
        Machine.add(RiscVArchitecture.class);
        LOG.info("Registered OpenComputers architecture: {}", RiscVArchitecture.ARCHITECTURE_NAME);

        Driver.add(new DriverLargeHdd(itemLargeHdd));
        Driver.add(new DriverLargeMemory(itemLargeMemory));
        LOG.info("Registered OpenComputers Large HDD and Large Memory drivers");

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
        registerRiscOsFloppy();
        registerOpticalAndStorageRecipes();
    }

    @Mod.EventHandler
    public void onServerStarting(FMLServerStartingEvent event) {
        serverStopping = false;
        RiscVArchitecture.endAutosaveCooperativeYield();
    }

    @Mod.EventHandler
    public void onServerStopping(FMLServerStoppingEvent event) {
        serverStopping = true;
        RiscVArchitecture.beginAutosaveCooperativeYield(10_000_000_000L);
        SparseDiskBlockBackend.flushAllCoalescedSyncs();
    }

    @Mod.EventHandler
    public void onServerStopped(FMLServerStoppedEvent event) {
        serverStopping = false;
        RiscVArchitecture.endAutosaveCooperativeYield();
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
                if (tick > 0 && (tick % MC_AUTOSAVE_INTERVAL_TICKS) == 0) {
                    RiscVArchitecture.beginAutosaveCooperativeYield(AUTOSAVE_YIELD_MAX_NANOS);
                }
                return;
            }
            if (event.phase == TickEvent.Phase.END) {
                if (tick > 0 && (tick % MC_AUTOSAVE_INTERVAL_TICKS) == (MC_AUTOSAVE_INTERVAL_TICKS - 1)) {
                    // Tick 899 END -> yield during the ~50ms window before tick 900 saveAllWorlds().
                    RiscVArchitecture.beginAutosaveCooperativeYield(AUTOSAVE_YIELD_MAX_NANOS);
                } else if (RiscVArchitecture.isAutosaveYieldActive()) {
                    // Tick 900 END (autosave finished) or any normal tick -> resume immediately.
                    RiscVArchitecture.endAutosaveCooperativeYield();
                }
                RiscVArchitecture.flushAllPendingConsolesOnServerThread();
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

        // Blank Optical Discs (CD: 700 MB, DVD: 4.7 GB, EVD: 8.5 GB)
        ItemStack cdrom = ItemOpticalDisc.createDisc(itemOpticalDisc, ItemOpticalDisc.META_CDROM);
        ItemStack cdr = ItemOpticalDisc.createDisc(itemOpticalDisc, ItemOpticalDisc.META_CDR);
        ItemStack cdrw = ItemOpticalDisc.createDisc(itemOpticalDisc, ItemOpticalDisc.META_CDRW);
        ItemStack dvdrom = ItemOpticalDisc.createDisc(itemOpticalDisc, ItemOpticalDisc.META_DVDROM);
        ItemStack dvdr = ItemOpticalDisc.createDisc(itemOpticalDisc, ItemOpticalDisc.META_DVDR);
        ItemStack dvdrw = ItemOpticalDisc.createDisc(itemOpticalDisc, ItemOpticalDisc.META_DVDRW);
        ItemStack evdrom = ItemOpticalDisc.createDisc(itemOpticalDisc, ItemOpticalDisc.META_EVDROM);
        ItemStack evdr = ItemOpticalDisc.createDisc(itemOpticalDisc, ItemOpticalDisc.META_EVDR);
        ItemStack evdrw = ItemOpticalDisc.createDisc(itemOpticalDisc, ItemOpticalDisc.META_EVDRW);

        GameRegistry.addShapedRecipe(
            cdrom.copy(),
            " G ",
            "GIG",
            " G ",
            'G',
            Blocks.glass_pane,
            'I',
            net.minecraft.init.Items.iron_ingot);

        GameRegistry.addShapedRecipe(
            cdr.copy(),
            " G ",
            "GUG",
            " R ",
            'G',
            Blocks.glass_pane,
            'U',
            net.minecraft.init.Items.gold_ingot,
            'R',
            net.minecraft.init.Items.redstone);

        GameRegistry.addShapedRecipe(
            cdrw.copy(),
            " G ",
            "GDG",
            " R ",
            'G',
            Blocks.glass_pane,
            'D',
            net.minecraft.init.Items.diamond,
            'R',
            net.minecraft.init.Items.redstone);

        ItemStack lapis = new ItemStack(net.minecraft.init.Items.dye, 1, 4);
        GameRegistry.addShapedRecipe(dvdrom.copy(), " L ", "LCL", " L ", 'L', lapis, 'C', cdrom.copy());

        GameRegistry.addShapedRecipe(
            dvdr.copy(),
            " L ",
            "GCG",
            " R ",
            'L',
            lapis,
            'G',
            net.minecraft.init.Items.gold_ingot,
            'C',
            cdr.copy(),
            'R',
            net.minecraft.init.Items.redstone);

        GameRegistry.addShapedRecipe(
            dvdrw.copy(),
            " L ",
            "DCD",
            " R ",
            'L',
            lapis,
            'D',
            net.minecraft.init.Items.diamond,
            'C',
            cdrw.copy(),
            'R',
            net.minecraft.init.Items.redstone);

        GameRegistry.addShapedRecipe(
            evdrom.copy(),
            " B ",
            "RDR",
            " B ",
            'B',
            net.minecraft.init.Items.blaze_powder,
            'R',
            Blocks.redstone_block,
            'D',
            dvdrom.copy());

        GameRegistry.addShapedRecipe(
            evdr.copy(),
            " B ",
            "EDE",
            " R ",
            'B',
            net.minecraft.init.Items.blaze_powder,
            'E',
            net.minecraft.init.Items.emerald,
            'D',
            dvdr.copy(),
            'R',
            Blocks.redstone_block);

        GameRegistry.addShapedRecipe(
            evdrw.copy(),
            " E ",
            "BDB",
            " R ",
            'E',
            net.minecraft.init.Items.emerald,
            'B',
            net.minecraft.init.Items.blaze_powder,
            'D',
            dvdrw.copy(),
            'R',
            Blocks.redstone_block);

        // Bootable RISC-V Linux Live CDs (blank CD-ROM + dye)
        GameRegistry.addShapelessRecipe(
            ItemOpticalDisc.createDisc(itemOpticalDisc, ItemOpticalDisc.META_ALPINE),
            cdrom.copy(),
            new ItemStack(net.minecraft.init.Items.dye, 1, 6)); // Cyan dye
        GameRegistry.addShapelessRecipe(
            ItemOpticalDisc.createDisc(itemOpticalDisc, ItemOpticalDisc.META_TINYCORE),
            cdrom.copy(),
            new ItemStack(net.minecraft.init.Items.dye, 1, 2)); // Cactus green dye
        GameRegistry.addShapelessRecipe(
            ItemOpticalDisc.createDisc(itemOpticalDisc, ItemOpticalDisc.META_DEBIAN),
            cdrom.copy(),
            new ItemStack(net.minecraft.init.Items.dye, 1, 1)); // Rose red dye

        // Progressive High-Capacity Hard Disk Drives (128 MB .. 4 GB)
        ItemStack hdd128 = ItemLargeHdd.createStack(itemLargeHdd, HddTier.MB_128);
        ItemStack hdd256 = ItemLargeHdd.createStack(itemLargeHdd, HddTier.MB_256);
        ItemStack hdd512 = ItemLargeHdd.createStack(itemLargeHdd, HddTier.MB_512);
        ItemStack hdd1g = ItemLargeHdd.createStack(itemLargeHdd, HddTier.GB_1);
        ItemStack hdd4g = ItemLargeHdd.createStack(itemLargeHdd, HddTier.GB_4);

        Object baseHdd = ocOrFallback("hdd1", Blocks.iron_block);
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
