package com.ocriscv.optical;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;

import net.minecraft.init.Bootstrap;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ObjectIntIdentityMap;
import net.minecraft.util.RegistryNamespaced;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ocriscv.CommonProxy;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.optical.OpticalDiscMakerRecipes.Format;
import com.ocriscv.optical.OpticalDiscMakerRecipes.IngredientKind;
import com.ocriscv.optical.OpticalDiscMakerRecipes.IngredientRequirement;
import com.ocriscv.optical.OpticalDiscMakerRecipes.Mode;
import com.ocriscv.optical.OpticalDiscMakerRecipes.RecipeSpec;
import com.ocriscv.optical.gui.ContainerOpticalDiscMaker;
import com.ocriscv.optical.gui.OcRiscVGuiHandler;
import com.ocriscv.optical.net.OcRiscVNetwork;
import com.ocriscv.optical.net.PacketDiscMakerAction;
import com.ocriscv.optical.net.PacketDiscMakerSync;

import cpw.mods.fml.common.registry.GameRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.machine.Architecture;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.network.ComponentConnector;

/**
 * Comprehensive unit and integration tests for Stage 4 of v0.13.0: Powered Optical Disc Maker
 * ({@code ocriscv:disc_maker}), all 9 disc fabrication recipes, strict ROM-only ISO / Live CD
 * stamping, blank {@code -R}/{@code -RW} enforcement, atomic material safety on pause/cancel,
 * {@link TileEntityOpticalDrive} ISO 9660 mounting &amp; bootability, {@link TileEntityOpticalBurner}
 * ROM rejection, {@code ISidedInventory} rules, NBT mid-job persistence, packets, and OC callbacks.
 */
public class OpticalDiscMakerTest {

    private static final int SECTOR_SIZE = 2048;

    private static ItemOpticalDisc discItem;
    private File tempConfigDir;

    @BeforeClass
    public static void setUpClass() {
        try {
            Bootstrap.func_151354_b();
        } catch (Throwable ignored) {
            // Fall back to test overrides below if Bootstrap cannot run.
        }
        try {
            GameRegistry.registerTileEntity(TileEntityOpticalDiscMaker.class, "ocriscv:disc_maker");
        } catch (IllegalArgumentException ignored) {
            // Already registered in this JVM.
        }
        discItem = new ItemOpticalDisc();
        int nextTestId = 5000;
        if (Item.getIdFromItem(discItem) < 0) {
            registerTestItemId(discItem, nextTestId++);
        }
        // Ensure every IngredientKind resolves cleanly and has a valid Item registry ID for ItemStack NBT tests.
        for (IngredientKind kind : IngredientKind.values()) {
            Item resolved = kind.resolveItem();
            if (resolved == null) {
                resolved = new Item();
                int meta = kind.getRequiredMeta() >= 0 ? kind.getRequiredMeta() : 0;
                OpticalDiscMakerRecipes.setTestItemOverride(kind, new ItemStack(resolved, 1, meta));
            }
            if (Item.getIdFromItem(resolved) < 0) {
                registerTestItemId(resolved, nextTestId++);
            }
        }
    }

    private static void registerTestItemId(Item item, int id) {
        try {
            Field mapField = RegistryNamespaced.class.getDeclaredField("underlyingIntegerMap");
            mapField.setAccessible(true);
            ObjectIntIdentityMap idMap = (ObjectIntIdentityMap) mapField.get(Item.itemRegistry);
            if (idMap != null) {
                idMap.func_148746_a(item, id);
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to register standalone test item ID", e);
        }
    }

    @AfterClass
    public static void tearDownClass() {
        OpticalDiscMakerRecipes.clearTestItemOverrides();
    }

    @After
    public void tearDown() {
        if (this.tempConfigDir != null) {
            deleteDir(this.tempConfigDir);
            this.tempConfigDir = null;
        }
    }

    // -------------------------------------------------------------------------
    // 1. All 9 Recipes, Capacities & Format Selection
    // -------------------------------------------------------------------------

    @Test
    public void testAllNineRecipesEnergiesTicksAndSmallestFittingFormat() throws Exception {
        this.tempConfigDir = Files.createTempDirectory("ocriscv_maker_9recipes")
            .toFile();
        ServerIsoRegistry.init(this.tempConfigDir);
        File isoDir = ServerIsoRegistry.getIsoDirectory();
        File smallIso = new File(isoDir, "small.iso");
        writeSyntheticIso(smallIso, "hello-rom".getBytes(StandardCharsets.UTF_8));

        // Verify exact capacities & findSmallestFittingFormat boundaries
        long cdCap = 700L * 1024L * 1024L;
        long dvdCap = 4700L * 1000L * 1000L;
        long evdCap = 8500L * 1000L * 1000L;
        assertEquals(cdCap, Format.CD.getCapacityBytes());
        assertEquals(dvdCap, Format.DVD.getCapacityBytes());
        assertEquals(evdCap, Format.EVD.getCapacityBytes());
        assertNull(OpticalDiscMakerRecipes.findSmallestFittingFormat(-1L));
        assertEquals(Format.CD, OpticalDiscMakerRecipes.findSmallestFittingFormat(0L));
        assertEquals(Format.CD, OpticalDiscMakerRecipes.findSmallestFittingFormat(cdCap));
        assertEquals(Format.DVD, OpticalDiscMakerRecipes.findSmallestFittingFormat(cdCap + 1L));
        assertEquals(Format.DVD, OpticalDiscMakerRecipes.findSmallestFittingFormat(dvdCap));
        assertEquals(Format.EVD, OpticalDiscMakerRecipes.findSmallestFittingFormat(dvdCap + 1L));
        assertEquals(Format.EVD, OpticalDiscMakerRecipes.findSmallestFittingFormat(evdCap));
        assertNull(OpticalDiscMakerRecipes.findSmallestFittingFormat(evdCap + 1L));

        // Expected table from #226 / #233
        assertRecipeSpec(
            Format.CD,
            Mode.ROM,
            IngredientKind.GLASS_PANE,
            4,
            IngredientKind.IRON_INGOT,
            1,
            null,
            0,
            400.0D,
            20,
            ItemOpticalDisc.META_CDROM);
        assertRecipeSpec(
            Format.CD,
            Mode.R,
            IngredientKind.GLASS_PANE,
            3,
            IngredientKind.GOLD_INGOT,
            1,
            IngredientKind.REDSTONE,
            1,
            600.0D,
            30,
            ItemOpticalDisc.META_CDR);
        assertRecipeSpec(
            Format.CD,
            Mode.RW,
            IngredientKind.GLASS_PANE,
            3,
            IngredientKind.DIAMOND,
            1,
            IngredientKind.REDSTONE,
            1,
            800.0D,
            40,
            ItemOpticalDisc.META_CDRW);

        assertRecipeSpec(
            Format.DVD,
            Mode.ROM,
            IngredientKind.GLASS_PANE,
            4,
            IngredientKind.IRON_INGOT,
            2,
            IngredientKind.LAPIS,
            4,
            1000.0D,
            40,
            ItemOpticalDisc.META_DVDROM);
        assertRecipeSpec(
            Format.DVD,
            Mode.R,
            IngredientKind.GLASS_PANE,
            4,
            IngredientKind.GOLD_INGOT,
            2,
            IngredientKind.LAPIS,
            4,
            1250.0D,
            50,
            ItemOpticalDisc.META_DVDR);
        assertRecipeSpec(
            Format.DVD,
            Mode.RW,
            IngredientKind.GLASS_PANE,
            4,
            IngredientKind.DIAMOND,
            2,
            IngredientKind.LAPIS,
            4,
            1500.0D,
            60,
            ItemOpticalDisc.META_DVDRW);

        assertRecipeSpec(
            Format.EVD,
            Mode.ROM,
            IngredientKind.GLASS_PANE,
            6,
            IngredientKind.IRON_INGOT,
            2,
            IngredientKind.BLAZE_POWDER,
            2,
            1800.0D,
            60,
            ItemOpticalDisc.META_EVDROM);
        assertRecipeSpec(
            Format.EVD,
            Mode.R,
            IngredientKind.GLASS_PANE,
            6,
            IngredientKind.GOLD_INGOT,
            2,
            IngredientKind.EMERALD,
            2,
            2400.0D,
            80,
            ItemOpticalDisc.META_EVDR);
        assertRecipeSpec(
            Format.EVD,
            Mode.RW,
            IngredientKind.GLASS_PANE,
            6,
            IngredientKind.DIAMOND,
            2,
            IngredientKind.EMERALD,
            2,
            3000.0D,
            100,
            ItemOpticalDisc.META_EVDRW);

        // Execute every single one of the 9 recipes end-to-end and verify exact energy drain,
        // exact atomic material consumption, and output metadata.
        for (Format fmt : Format.values()) {
            for (Mode mode : Mode.values()) {
                RecipeSpec spec = OpticalDiscMakerRecipes.getRecipe(fmt, mode);
                TileEntityOpticalDiscMaker maker = createMaker();
                double[] energy = new double[] { TileEntityOpticalDiscMaker.ENERGY_CAPACITY };
                injectMakerConnector(maker, energy);

                // Stock exact + 1 extra in each needed slot to verify exact consumption counts
                stockInputs(maker, spec, 1);

                String imageArg = (mode == Mode.ROM) ? "small.iso" : "";
                String err = maker.startFabricationInternal(fmt, mode, imageArg);
                assertNull("Expected start success for " + fmt + "/" + mode + ", got: " + err, err);
                assertTrue(maker.isBusy());
                assertTrue(maker.isActivelyPressing());
                assertEquals(7, maker.getComparatorOutput());

                // Inputs must NOT have been consumed yet while running
                assertEquals(spec.slot0.count + 1, maker.getStackInSlot(0).stackSize);
                assertEquals(spec.slot1.count + 1, maker.getStackInSlot(1).stackSize);
                if (spec.slot2 != null) {
                    assertEquals(spec.slot2.count + 1, maker.getStackInSlot(2).stackSize);
                }

                for (int t = 0; t < spec.ticks; t++) {
                    maker.tickFabricationStep();
                }

                assertFalse(maker.isBusy());
                assertEquals(15, maker.getComparatorOutput());
                assertEquals(
                    "Exact total OC energy must be drained for " + fmt + "/" + mode,
                    TileEntityOpticalDiscMaker.ENERGY_CAPACITY - spec.totalEnergy,
                    energy[0],
                    0.01D);

                // Exactly 1 extra item must remain in each consumed input slot
                assertEquals(1, maker.getStackInSlot(0).stackSize);
                assertEquals(1, maker.getStackInSlot(1).stackSize);
                if (spec.slot2 != null) {
                    assertEquals(1, maker.getStackInSlot(2).stackSize);
                }

                ItemStack out = maker.getStackInSlot(TileEntityOpticalDiscMaker.SLOT_OUTPUT);
                assertNotNull("Expected output disc for " + fmt + "/" + mode, out);
                assertEquals(spec.getOutputMeta(), out.getItemDamage());
                if (mode == Mode.ROM) {
                    assertEquals("small.iso", ItemOpticalDisc.getIsoName(out));
                    assertEquals("small", ItemOpticalDisc.getLabel(out));
                    assertTrue(ItemOpticalDisc.isReadOnly(out));
                    assertFalse(ItemOpticalDisc.isFinalized(out));
                } else {
                    assertNull(ItemOpticalDisc.getIsoName(out));
                    assertEquals(0L, ItemOpticalDisc.getUsedBytes(out));
                    assertFalse(ItemOpticalDisc.isReadOnly(out));
                    assertFalse(ItemOpticalDisc.isFinalized(out));
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. Server .iso ROM Stamping -> Drive Mount/Boot + Burner Strict Rejection
    // -------------------------------------------------------------------------

    @Test
    public void testServerIsoRomStampingDriveBootMountAndBurnerRejection() throws Exception {
        this.tempConfigDir = Files.createTempDirectory("ocriscv_maker_rom_e2e")
            .toFile();
        ServerIsoRegistry.init(this.tempConfigDir);
        File isoDir = ServerIsoRegistry.getIsoDirectory();

        byte[] payload = "Bootable RISC-V ROM payload v0.13.0!\n".getBytes(StandardCharsets.UTF_8);
        File isoFile = new File(isoDir, "alpine-riscv64-v013.iso");
        writeSyntheticIso(isoFile, payload);

        TileEntityOpticalDiscMaker maker = createMaker();
        double[] makerEnergy = new double[] { TileEntityOpticalDiscMaker.ENERGY_CAPACITY };
        injectMakerConnector(maker, makerEnergy);

        RecipeSpec dvdRomSpec = OpticalDiscMakerRecipes.getRecipe(Format.DVD, Mode.ROM);
        stockInputs(maker, dvdRomSpec, 0);

        Object[] res = maker.makeDisc(null, mockArgs("dvd", "rom", "alpine-riscv64-v013.iso"));
        assertEquals(Boolean.TRUE, res[0]);
        for (int t = 0; t < dvdRomSpec.ticks; t++) {
            maker.tickFabricationStep();
        }

        ItemStack stampedRom = maker.getStackInSlot(TileEntityOpticalDiscMaker.SLOT_OUTPUT);
        assertNotNull(stampedRom);
        assertEquals(ItemOpticalDisc.META_DVDROM, stampedRom.getItemDamage());
        assertEquals(DiscMediaType.DVDROM, ItemOpticalDisc.getMediaType(stampedRom));
        assertTrue(ItemOpticalDisc.isReadOnly(stampedRom));
        assertFalse(ItemOpticalDisc.isFinalized(stampedRom));
        assertEquals("alpine-riscv64-v013.iso", ItemOpticalDisc.getIsoName(stampedRom));
        assertEquals("alpine-riscv64-v013", ItemOpticalDisc.getLabel(stampedRom));
        assertEquals(isoFile.length(), ItemOpticalDisc.getUsedBytes(stampedRom));
        assertEquals(Format.DVD.getCapacityBytes(), ItemOpticalDisc.getCapacity(stampedRom));

        // Verify Iso9660FileSystem mounts directly in O(1) RAM and reads the stamped ROM payload
        FileSystem fs = ItemOpticalDisc.createFileSystem(stampedRom, null);
        assertNotNull("Expected Iso9660FileSystem for stamped DVD-ROM", fs);
        assertTrue("Expected Iso9660FileSystem instance", fs instanceof Iso9660FileSystem);
        try {
            assertTrue(fs.isReadOnly());
            assertTrue(fs.exists("/README.TXT"));
            int fd = fs.open("/README.TXT", li.cil.oc.api.fs.Mode.Read);
            Handle h = fs.getHandle(fd);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[64];
            int n;
            while ((n = h.read(buf)) > 0) {
                baos.write(buf, 0, n);
            }
            h.close();
            assertArrayEquals(payload, baos.toByteArray());
        } finally {
            fs.close();
        }

        // Insert into TileEntityOpticalDrive: must expose getInsertedIsoFile() for UEFI/Linux boot
        TileEntityOpticalDrive drive = new TileEntityOpticalDrive();
        drive.setInventorySlotContents(0, stampedRom);
        File bootIso = drive.getInsertedIsoFile();
        assertNotNull("Stamped ROM must expose bootable ISO file in OpticalDrive", bootIso);
        assertEquals(isoFile.getCanonicalPath(), bootIso.getCanonicalPath());
        assertEquals("dvdrom", drive.getMediaType(null, mockArgs())[0]);
        assertEquals("alpine-riscv64-v013.iso", drive.getIsoName(null, mockArgs())[0]);
        assertEquals(Boolean.TRUE, drive.isReadOnly(null, mockArgs())[0]);

        // Insert into TileEntityOpticalBurner: MUST strictly reject burn, erase, finalize, and label!
        TileEntityOpticalBurner burner = new TileEntityOpticalBurner();
        double[] burnerEnergy = new double[] { TileEntityOpticalBurner.ENERGY_CAPACITY };
        injectBurnerConnector(burner, burnerEnergy);
        burner.setInventorySlotContents(0, stampedRom);

        Context riscvCtx = mockMachineContext(new RiscVArchitecture(null));
        Object[] burnIsoRes = burner.burnServerIso(null, mockArgs("alpine-riscv64-v013.iso"));
        assertEquals(Boolean.FALSE, burnIsoRes[0]);
        assertTrue(
            String.valueOf(burnIsoRes[1])
                .toLowerCase(Locale.ROOT)
                .contains("read-only"));

        Object[] burnFileRes = burner
            .burnFile(riscvCtx, mockArgs("/hack.txt", "nope".getBytes(StandardCharsets.UTF_8)));
        assertEquals(Boolean.FALSE, burnFileRes[0]);

        Object[] eraseRes = burner.erase(riscvCtx, mockArgs());
        assertEquals(Boolean.FALSE, eraseRes[0]);

        Object[] finRes = burner.finalizeDisc(riscvCtx, mockArgs());
        assertEquals(Boolean.FALSE, finRes[0]);

        Object[] labelRes = burner.setLabel(riscvCtx, mockArgs("Modified"));
        assertEquals(Boolean.FALSE, labelRes[0]);

        // Burner energy must be completely untouched by rejected ROM attempts
        assertEquals(TileEntityOpticalBurner.ENERGY_CAPACITY, burnerEnergy[0], 0.001D);
    }

    // -------------------------------------------------------------------------
    // 3. Built-in Live CD ROM Fabrication (Alpine / TinyCore / Debian)
    // -------------------------------------------------------------------------

    @Test
    public void testBuiltinLiveCdRomFabricationAndCdFormatLock() {
        String[][] cases = new String[][] {
            { OpticalDiscMakerRecipes.BUILTIN_ALPINE_ID, ItemOpticalDisc.DISTRO_ALPINE,
                String.valueOf(ItemOpticalDisc.META_ALPINE) },
            { OpticalDiscMakerRecipes.BUILTIN_TINYCORE_ID, ItemOpticalDisc.DISTRO_TINYCORE,
                String.valueOf(ItemOpticalDisc.META_TINYCORE) },
            { OpticalDiscMakerRecipes.BUILTIN_DEBIAN_ID, ItemOpticalDisc.DISTRO_DEBIAN,
                String.valueOf(ItemOpticalDisc.META_DEBIAN) } };

        RecipeSpec cdRomSpec = OpticalDiscMakerRecipes.getRecipe(Format.CD, Mode.ROM);
        for (String[] tc : cases) {
            String builtinId = tc[0];
            String expectedDistro = tc[1];
            int expectedMeta = Integer.parseInt(tc[2]);

            TileEntityOpticalDiscMaker maker = createMaker();
            double[] energy = new double[] { TileEntityOpticalDiscMaker.ENERGY_CAPACITY };
            injectMakerConnector(maker, energy);
            stockInputs(maker, cdRomSpec, 0);

            // Even if caller passes DVD/EVD format with a built-in Live CD, server locks format to CD
            String err = maker.startFabricationInternal(Format.DVD, Mode.ROM, builtinId);
            assertNull("Expected built-in preset fabrication to succeed for " + builtinId + ": " + err, err);
            assertEquals(Format.CD, maker.getSelectedFormat());
            for (int t = 0; t < cdRomSpec.ticks; t++) {
                maker.tickFabricationStep();
            }

            ItemStack out = maker.getStackInSlot(TileEntityOpticalDiscMaker.SLOT_OUTPUT);
            assertNotNull(out);
            assertEquals(expectedMeta, out.getItemDamage());
            assertEquals(expectedDistro, ItemOpticalDisc.getDistroId(out));
            assertTrue(ItemOpticalDisc.isReadOnly(out));
            assertNull(ItemOpticalDisc.getIsoName(out));
        }
    }

    // -------------------------------------------------------------------------
    // 4. Strict ROM-Only Enforcement, Blank -R/-RW Enforcement & Security
    // -------------------------------------------------------------------------

    @Test
    public void testStrictRomOnlyAndBlankWritableEnforcementAndOversizedRejection() throws Exception {
        this.tempConfigDir = Files.createTempDirectory("ocriscv_maker_strict")
            .toFile();
        ServerIsoRegistry.init(this.tempConfigDir);
        File isoDir = ServerIsoRegistry.getIsoDirectory();

        File smallIso = new File(isoDir, "tiny.iso");
        writeSyntheticIso(smallIso, "tiny".getBytes(StandardCharsets.UTF_8));

        File overCdIso = new File(isoDir, "over-cd.iso");
        setSparseLength(overCdIso, Format.CD.getCapacityBytes() + 4096L);

        File overDvdIso = new File(isoDir, "over-dvd.iso");
        setSparseLength(overDvdIso, Format.DVD.getCapacityBytes() + 4096L);

        File overEvdIso = new File(isoDir, "over-evd.iso");
        setSparseLength(overEvdIso, Format.EVD.getCapacityBytes() + 4096L);

        // Secret file outside iso dir for path traversal tests
        File outsideIso = new File(this.tempConfigDir, "secret.iso");
        Files.write(outsideIso.toPath(), new byte[128]);

        TileEntityOpticalDiscMaker maker = createMaker();
        double[] energy = new double[] { TileEntityOpticalDiscMaker.ENERGY_CAPACITY };
        injectMakerConnector(maker, energy);

        // ROM mode rejections: empty imageId, missing file, path traversal, hidden, non-.iso
        stockInputs(maker, OpticalDiscMakerRecipes.getRecipe(Format.CD, Mode.ROM), 0);
        assertNotNull(maker.startFabricationInternal(Format.CD, Mode.ROM, ""));
        assertNotNull(maker.startFabricationInternal(Format.CD, Mode.ROM, null));
        assertNotNull(maker.startFabricationInternal(Format.CD, Mode.ROM, "missing.iso"));
        assertNotNull(maker.startFabricationInternal(Format.CD, Mode.ROM, "../secret.iso"));
        assertNotNull(maker.startFabricationInternal(Format.CD, Mode.ROM, "../../secret.iso"));
        assertNotNull(maker.startFabricationInternal(Format.CD, Mode.ROM, "sub/tiny.iso"));
        assertNotNull(maker.startFabricationInternal(Format.CD, Mode.ROM, ".hidden.iso"));
        assertNotNull(maker.startFabricationInternal(Format.CD, Mode.ROM, "README.txt"));

        // Oversized ISO checks across CD (> 700 MiB), DVD (> 4.7 GB), and EVD (> 8.5 GB)
        String cdOverErr = maker.startFabricationInternal(Format.CD, Mode.ROM, "over-cd.iso");
        assertNotNull(cdOverErr);
        assertTrue(
            cdOverErr.toLowerCase(Locale.ROOT)
                .contains("too large"));

        stockInputs(maker, OpticalDiscMakerRecipes.getRecipe(Format.DVD, Mode.ROM), 0);
        String dvdOverErr = maker.startFabricationInternal(Format.DVD, Mode.ROM, "over-dvd.iso");
        assertNotNull(dvdOverErr);
        assertTrue(
            dvdOverErr.toLowerCase(Locale.ROOT)
                .contains("too large"));

        // over-cd.iso MUST succeed on DVD-ROM
        assertNull(maker.startFabricationInternal(Format.DVD, Mode.ROM, "over-cd.iso"));
        maker.cancelFromGui();

        stockInputs(maker, OpticalDiscMakerRecipes.getRecipe(Format.EVD, Mode.ROM), 0);
        String evdOverErr = maker.startFabricationInternal(Format.EVD, Mode.ROM, "over-evd.iso");
        assertNotNull(evdOverErr);
        assertTrue(
            evdOverErr.toLowerCase(Locale.ROOT)
                .contains("too large"));

        // over-dvd.iso MUST succeed on EVD-ROM
        assertNull(maker.startFabricationInternal(Format.EVD, Mode.ROM, "over-dvd.iso"));
        maker.cancelFromGui();

        // Strict -R / -RW blank enforcement: even when passing a valid ISO or built-in preset,
        // server MUST ignore imageId and output strictly blank writable discs!
        for (Mode writableMode : new Mode[] { Mode.R, Mode.RW }) {
            maker.setInventorySlotContents(TileEntityOpticalDiscMaker.SLOT_OUTPUT, null);
            RecipeSpec spec = OpticalDiscMakerRecipes.getRecipe(Format.CD, writableMode);
            stockInputs(maker, spec, 0);
            Object[] makeRes = maker.makeDisc(null, mockArgs("cd", writableMode.getKey(), "tiny.iso"));
            assertEquals(Boolean.TRUE, makeRes[0]);
            for (int t = 0; t < spec.ticks; t++) {
                maker.tickFabricationStep();
            }
            ItemStack blank = maker.getStackInSlot(TileEntityOpticalDiscMaker.SLOT_OUTPUT);
            assertNotNull(blank);
            assertEquals(spec.getOutputMeta(), blank.getItemDamage());
            assertNull("Writable mode must NEVER stamp ISO", ItemOpticalDisc.getIsoName(blank));
            assertNull("Writable mode must NEVER produce Live CD", ItemOpticalDisc.getDistroId(blank));
            assertEquals(0L, ItemOpticalDisc.getUsedBytes(blank));
            assertFalse(ItemOpticalDisc.isReadOnly(blank));
        }
    }

    // -------------------------------------------------------------------------
    // 5. Power Gating, Low-Power Pause/Resume & Atomic Material Safety
    // -------------------------------------------------------------------------

    @Test
    public void testPowerGatingPauseResumeCancelAndInputRemovalSafety() {
        TileEntityOpticalDiscMaker maker = createMaker();
        double[] energy = new double[] { 0.0D };
        injectMakerConnector(maker, energy);

        RecipeSpec spec = OpticalDiscMakerRecipes.getRecipe(Format.CD, Mode.R);
        stockInputs(maker, spec, 0);

        // Unpowered start must fail cleanly without losing materials
        String err = maker.startFabricationInternal(Format.CD, Mode.R, "");
        assertNotNull(err);
        assertTrue(
            err.toLowerCase(Locale.ROOT)
                .contains("insufficient"));
        assertFalse(maker.isBusy());
        assertEquals(spec.slot0.count, maker.getStackInSlot(0).stackSize);

        // Give enough power to start and run 10 ticks (200 OC), then run out of power -> PAUSE!
        energy[0] = 200.0D;
        assertNull(maker.startFabricationInternal(Format.CD, Mode.R, ""));
        for (int t = 0; t < 10; t++) {
            maker.tickFabricationStep();
        }
        assertEquals(0.0D, energy[0], 0.001D);
        assertEquals(10, maker.getJobProgressTicks());
        assertFalse(maker.isPausedForPower());

        // Next tick with 0 power -> pauses without losing progress or materials!
        maker.tickFabricationStep();
        assertTrue(maker.isBusy());
        assertTrue(maker.isPausedForPower());
        assertFalse(maker.isActivelyPressing());
        assertEquals(TileEntityOpticalDiscMaker.STATE_PAUSED_POWER, maker.getMachineState());
        assertEquals(10, maker.getJobProgressTicks());
        assertEquals(spec.slot0.count, maker.getStackInSlot(0).stackSize);
        assertEquals(spec.slot1.count, maker.getStackInSlot(1).stackSize);
        assertEquals(spec.slot2.count, maker.getStackInSlot(2).stackSize);
        assertTrue(
            maker.getLastStatus()
                .toLowerCase(Locale.ROOT)
                .contains("waiting for oc power"));

        // Restore power -> seamlessly resumes from tick 10 and finishes remaining 20 ticks!
        energy[0] = 500.0D;
        for (int t = 0; t < spec.ticks - 10; t++) {
            maker.tickFabricationStep();
        }
        assertFalse(maker.isBusy());
        assertFalse(maker.isPausedForPower());
        assertEquals(100.0D, energy[0], 0.01D); // 20 * 20 = 400 drained from 500
        assertNotNull(maker.getStackInSlot(TileEntityOpticalDiscMaker.SLOT_OUTPUT));
        assertNull(maker.getStackInSlot(0));
        assertNull(maker.getStackInSlot(1));
        assertNull(maker.getStackInSlot(2));

        // Test mid-job Cancel preserves 100% of materials
        maker.setInventorySlotContents(TileEntityOpticalDiscMaker.SLOT_OUTPUT, null);
        stockInputs(maker, spec, 0);
        energy[0] = 1000.0D;
        assertNull(maker.startFabricationInternal(Format.CD, Mode.R, ""));
        for (int t = 0; t < 5; t++) {
            maker.tickFabricationStep();
        }
        Object[] cancelRes = maker.cancel(null, mockArgs());
        assertEquals(Boolean.TRUE, cancelRes[0]);
        assertFalse(maker.isBusy());
        assertEquals(spec.slot0.count, maker.getStackInSlot(0).stackSize);
        assertEquals(spec.slot1.count, maker.getStackInSlot(1).stackSize);
        assertEquals(spec.slot2.count, maker.getStackInSlot(2).stackSize);

        // Test removing an input mid-job safely aborts without consuming other slots
        assertNull(maker.startFabricationInternal(Format.CD, Mode.R, ""));
        maker.tickFabricationStep();
        maker.setInventorySlotContents(1, null); // remove Gold Ingot mid-job
        maker.tickFabricationStep();
        assertFalse(maker.isBusy());
        assertEquals(spec.slot0.count, maker.getStackInSlot(0).stackSize);
        assertEquals(spec.slot2.count, maker.getStackInSlot(2).stackSize);
        assertNull(maker.getStackInSlot(TileEntityOpticalDiscMaker.SLOT_OUTPUT));
    }

    // -------------------------------------------------------------------------
    // 6. ISidedInventory Slot Isolation & Non-Overlapping Filtering
    // -------------------------------------------------------------------------

    @Test
    public void testISidedInventorySlotFilteringAndExtractOnlyOutput() {
        TileEntityOpticalDiscMaker maker = createMaker();

        ItemStack glass = IngredientKind.GLASS_PANE.createDisplayStack(4);
        ItemStack iron = IngredientKind.IRON_INGOT.createDisplayStack(1);
        ItemStack gold = IngredientKind.GOLD_INGOT.createDisplayStack(1);
        ItemStack diamond = IngredientKind.DIAMOND.createDisplayStack(1);
        ItemStack redstone = IngredientKind.REDSTONE.createDisplayStack(1);
        ItemStack lapis = IngredientKind.LAPIS.createDisplayStack(4);
        ItemStack blaze = IngredientKind.BLAZE_POWDER.createDisplayStack(2);
        ItemStack emerald = IngredientKind.EMERALD.createDisplayStack(2);
        ItemStack disc = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDROM);

        // Every material maps to strictly ONE input slot (0, 1, or 2)
        assertEquals(0, OpticalDiscMakerRecipes.getPreferredInputSlot(glass));
        assertEquals(1, OpticalDiscMakerRecipes.getPreferredInputSlot(iron));
        assertEquals(1, OpticalDiscMakerRecipes.getPreferredInputSlot(gold));
        assertEquals(1, OpticalDiscMakerRecipes.getPreferredInputSlot(diamond));
        assertEquals(2, OpticalDiscMakerRecipes.getPreferredInputSlot(redstone));
        assertEquals(2, OpticalDiscMakerRecipes.getPreferredInputSlot(lapis));
        assertEquals(2, OpticalDiscMakerRecipes.getPreferredInputSlot(blaze));
        assertEquals(2, OpticalDiscMakerRecipes.getPreferredInputSlot(emerald));
        assertEquals(-1, OpticalDiscMakerRecipes.getPreferredInputSlot(disc));

        // Slot 0 accepts only Glass Pane
        assertTrue(maker.canInsertItem(0, glass, 0));
        assertFalse(maker.canInsertItem(0, iron, 0));
        assertFalse(maker.canInsertItem(0, redstone, 0));
        assertFalse(maker.canExtractItem(0, glass, 0));

        // Slot 1 accepts Iron / Gold / Diamond only
        assertTrue(maker.canInsertItem(1, iron, 1));
        assertTrue(maker.canInsertItem(1, gold, 1));
        assertTrue(maker.canInsertItem(1, diamond, 1));
        assertFalse(maker.canInsertItem(1, glass, 1));
        assertFalse(maker.canInsertItem(1, lapis, 1));
        assertFalse(maker.canExtractItem(1, iron, 1));

        // Slot 2 accepts Redstone / Lapis / Blaze Powder / Emerald only
        assertTrue(maker.canInsertItem(2, redstone, 2));
        assertTrue(maker.canInsertItem(2, lapis, 2));
        assertTrue(maker.canInsertItem(2, blaze, 2));
        assertTrue(maker.canInsertItem(2, emerald, 2));
        assertFalse(maker.canInsertItem(2, glass, 2));
        assertFalse(maker.canInsertItem(2, diamond, 2));
        assertFalse(maker.canExtractItem(2, lapis, 2));

        // Slot 3 is strictly extract-only
        assertFalse(maker.isItemValidForSlot(3, disc));
        assertFalse(maker.canInsertItem(3, disc, 0));
        assertFalse(maker.canExtractItem(3, disc, 0)); // empty
        maker.setInventorySlotContents(3, disc);
        assertTrue(maker.canExtractItem(3, disc, 0)); // ready to extract
    }

    // -------------------------------------------------------------------------
    // 7. NBT Persistence Mid-Job, OC Callbacks & Packet Round-Trips
    // -------------------------------------------------------------------------

    @Test
    @SuppressWarnings("unchecked")
    public void testNbtSaveLoadMidJobOcCallbacksAndPacketSerialization() throws Exception {
        this.tempConfigDir = Files.createTempDirectory("ocriscv_maker_nbt")
            .toFile();
        ServerIsoRegistry.init(this.tempConfigDir);
        File isoDir = ServerIsoRegistry.getIsoDirectory();
        File isoFile = new File(isoDir, "resume-test.iso");
        writeSyntheticIso(isoFile, "resume-ok".getBytes(StandardCharsets.UTF_8));

        TileEntityOpticalDiscMaker maker = createMaker();
        double[] energy = new double[] { 6000.0D };
        injectMakerConnector(maker, energy);

        // Verify listImages exposes all 3 built-ins + server ISO
        Map<String, Long> images = (Map<String, Long>) maker.listImages(null, mockArgs())[0];
        assertTrue(images.containsKey(OpticalDiscMakerRecipes.BUILTIN_ALPINE_ID));
        assertTrue(images.containsKey(OpticalDiscMakerRecipes.BUILTIN_TINYCORE_ID));
        assertTrue(images.containsKey(OpticalDiscMakerRecipes.BUILTIN_DEBIAN_ID));
        assertEquals(Long.valueOf(isoFile.length()), images.get("resume-test.iso"));

        // Start CD-ROM job, run 8 of 20 ticks, then save NBT mid-job
        RecipeSpec spec = OpticalDiscMakerRecipes.getRecipe(Format.CD, Mode.ROM);
        stockInputs(maker, spec, 0);
        assertEquals(Boolean.TRUE, maker.makeDisc(null, mockArgs("cd", "rom", "resume-test.iso"))[0]);
        for (int t = 0; t < 8; t++) {
            maker.tickFabricationStep();
        }
        assertEquals(Boolean.TRUE, maker.isBusy(null, mockArgs())[0]);
        Object[] progBefore = maker.getProgress(null, mockArgs());
        assertEquals(Integer.valueOf(40), progBefore[0]); // 8/20 = 40%
        assertEquals(Integer.valueOf(8), progBefore[1]);
        assertEquals(Integer.valueOf(20), progBefore[2]);
        assertEquals(Boolean.FALSE, progBefore[3]);

        NBTTagCompound saved = new NBTTagCompound();
        maker.writeToNBT(saved);

        // Reload into a brand-new TileEntityOpticalDiscMaker
        TileEntityOpticalDiscMaker reloaded = createMaker();
        double[] reloadedEnergy = new double[] { 6000.0D };
        injectMakerConnector(reloaded, reloadedEnergy);
        reloaded.readFromNBT(saved);

        assertTrue(reloaded.isBusy());
        assertEquals(8, reloaded.getJobProgressTicks());
        assertEquals(20, reloaded.getJobTotalTicks());
        assertEquals(Format.CD, reloaded.getSelectedFormat());
        assertEquals(Mode.ROM, reloaded.getSelectedMode());
        assertEquals("resume-test.iso", reloaded.getSelectedImageId());
        assertNotNull("Slot 0 must survive NBT reload", reloaded.getStackInSlot(0));
        assertEquals(spec.slot0.count, reloaded.getStackInSlot(0).stackSize);
        assertNotNull("Slot 1 must survive NBT reload", reloaded.getStackInSlot(1));
        assertEquals(spec.slot1.count, reloaded.getStackInSlot(1).stackSize);

        // Finish remaining 12 ticks on the reloaded TileEntity
        for (int t = 0; t < 12; t++) {
            reloaded.tickFabricationStep();
        }
        assertFalse(reloaded.isBusy());
        ItemStack out = reloaded.getStackInSlot(TileEntityOpticalDiscMaker.SLOT_OUTPUT);
        assertNotNull(out);
        assertEquals(ItemOpticalDisc.META_CDROM, out.getItemDamage());
        assertEquals("resume-test.iso", ItemOpticalDisc.getIsoName(out));
        assertTrue(ItemOpticalDisc.isReadOnly(out));
        assertEquals(6000.0D - (12 * spec.energyPerTick), reloadedEnergy[0], 0.01D);

        // Save & reload completed state (with stamped ROM disc sitting in Slot 3)
        NBTTagCompound completedNbt = new NBTTagCompound();
        reloaded.writeToNBT(completedNbt);
        TileEntityOpticalDiscMaker afterOutputSave = createMaker();
        afterOutputSave.readFromNBT(completedNbt);
        assertFalse(afterOutputSave.isBusy());
        assertEquals(15, afterOutputSave.getComparatorOutput());
        ItemStack reloadedOut = afterOutputSave.getStackInSlot(TileEntityOpticalDiscMaker.SLOT_OUTPUT);
        assertNotNull("Completed ROM disc in Slot 3 must survive NBT reload", reloadedOut);
        assertEquals(ItemOpticalDisc.META_CDROM, reloadedOut.getItemDamage());
        assertEquals("resume-test.iso", ItemOpticalDisc.getIsoName(reloadedOut));
        assertEquals("resume-test", ItemOpticalDisc.getLabel(reloadedOut));
        assertEquals(isoFile.length(), ItemOpticalDisc.getUsedBytes(reloadedOut));
        assertTrue(ItemOpticalDisc.isReadOnly(reloadedOut));

        // Verify PacketDiscMakerAction & PacketDiscMakerSync ByteBuf round-trip
        PacketDiscMakerAction actTx = new PacketDiscMakerAction(
            PacketDiscMakerAction.ACTION_START,
            10,
            64,
            -20,
            Format.EVD.getId(),
            Mode.ROM.getId(),
            "resume-test.iso");
        ByteBuf buf1 = Unpooled.buffer();
        actTx.toBytes(buf1);
        PacketDiscMakerAction actRx = new PacketDiscMakerAction();
        actRx.fromBytes(buf1);
        assertEquals(PacketDiscMakerAction.ACTION_START, actRx.getAction());
        assertEquals(10, actRx.getX());
        assertEquals(64, actRx.getY());
        assertEquals(-20, actRx.getZ());
        assertEquals(Format.EVD.getId(), actRx.getFormatId());
        assertEquals(Mode.ROM.getId(), actRx.getModeId());
        assertEquals("resume-test.iso", actRx.getImageId());

        PacketDiscMakerSync syncTx = new PacketDiscMakerSync(
            10,
            64,
            -20,
            Format.DVD.getId(),
            Mode.ROM.getId(),
            "resume-test.iso",
            "Ready",
            Collections.singletonList(new PacketDiscMakerSync.IsoInfo("resume-test.iso", isoFile.length())));
        ByteBuf buf2 = Unpooled.buffer();
        syncTx.toBytes(buf2);
        PacketDiscMakerSync syncRx = new PacketDiscMakerSync();
        syncRx.fromBytes(buf2);
        assertEquals(10, syncRx.getX());
        assertEquals(64, syncRx.getY());
        assertEquals(-20, syncRx.getZ());
        assertEquals(Format.DVD.getId(), syncRx.getFormatId());
        assertEquals(Mode.ROM.getId(), syncRx.getModeId());
        assertEquals("resume-test.iso", syncRx.getSelectedImageId());
        assertEquals("Ready", syncRx.getStatus());
        assertEquals(
            1,
            syncRx.getIsos()
                .size());
        assertEquals(
            "resume-test.iso",
            syncRx.getIsos()
                .get(0).name);
        assertEquals(
            isoFile.length(),
            syncRx.getIsos()
                .get(0).sizeBytes);
    }

    // -------------------------------------------------------------------------
    // 8. Dedicated-Server Bytecode Safety Audit
    // -------------------------------------------------------------------------

    @Test
    public void testDedicatedServerSafetyZeroClientRefsInCommonClasses() throws Exception {
        Class<?>[] commonServerClasses = new Class<?>[] { OpticalDiscMakerRecipes.class,
            OpticalDiscMakerRecipes.Format.class, OpticalDiscMakerRecipes.Mode.class,
            OpticalDiscMakerRecipes.IngredientKind.class, OpticalDiscMakerRecipes.IngredientRequirement.class,
            OpticalDiscMakerRecipes.RecipeSpec.class, OpticalDiscMakerRecipes.BuiltinPreset.class,
            ItemBlockDiscMaker.class, TileEntityOpticalDiscMaker.class, ContainerOpticalDiscMaker.class,
            PacketDiscMakerAction.class, PacketDiscMakerAction.Handler.class, PacketDiscMakerSync.class,
            PacketDiscMakerSync.Handler.class, PacketDiscMakerSync.IsoInfo.class, OcRiscVGuiHandler.class,
            OcRiscVNetwork.class, CommonProxy.class, OcRiscVMod.class };

        for (Class<?> cls : commonServerClasses) {
            String resourcePath = "/" + cls.getName()
                .replace('.', '/') + ".class";
            InputStream in = cls.getResourceAsStream(resourcePath);
            assertNotNull("Expected bytecode resource for " + cls.getName(), in);
            byte[] bytes;
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    baos.write(buf, 0, n);
                }
                bytes = baos.toByteArray();
            } finally {
                in.close();
            }
            String ascii = new String(bytes, StandardCharsets.ISO_8859_1);
            assertFalse(
                cls.getName() + " must not reference net/minecraft/client/",
                ascii.contains("net/minecraft/client/"));
            assertFalse(cls.getName() + " must not reference org/lwjgl/", ascii.contains("org/lwjgl/"));
            assertFalse(
                cls.getName() + " must not reference GuiOpticalDiscMaker",
                ascii.contains("GuiOpticalDiscMaker"));
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static TileEntityOpticalDiscMaker createMaker() {
        TileEntityOpticalDiscMaker maker = new TileEntityOpticalDiscMaker();
        maker.setDiscItemForTest(discItem);
        return maker;
    }

    private static void stockInputs(TileEntityOpticalDiscMaker maker, RecipeSpec spec, int extra) {
        maker.setInventorySlotContents(0, null);
        maker.setInventorySlotContents(1, null);
        maker.setInventorySlotContents(2, null);
        for (int i = 0; i < 3; i++) {
            IngredientRequirement req = spec.getRequirement(i);
            if (req != null) {
                maker.setInventorySlotContents(i, req.kind.createDisplayStack(req.count + extra));
            }
        }
    }

    private static void assertRecipeSpec(Format fmt, Mode mode, IngredientKind k0, int c0, IngredientKind k1, int c1,
        IngredientKind k2, int c2, double totalEnergy, int ticks, int outputMeta) {
        RecipeSpec spec = OpticalDiscMakerRecipes.getRecipe(fmt, mode);
        assertNotNull(spec);
        assertEquals(k0, spec.slot0.kind);
        assertEquals(c0, spec.slot0.count);
        assertEquals(k1, spec.slot1.kind);
        assertEquals(c1, spec.slot1.count);
        if (k2 == null) {
            assertNull(spec.slot2);
        } else {
            assertNotNull(spec.slot2);
            assertEquals(k2, spec.slot2.kind);
            assertEquals(c2, spec.slot2.count);
        }
        assertEquals(totalEnergy, spec.totalEnergy, 0.001D);
        assertEquals(ticks, spec.ticks);
        assertEquals(totalEnergy / ticks, spec.energyPerTick, 0.0001D);
        assertEquals(outputMeta, spec.getOutputMeta());
    }

    private static void injectMakerConnector(TileEntityOpticalDiscMaker maker, final double[] energy) {
        maker.setConnectorForTest(createMockConnector(energy, TileEntityOpticalDiscMaker.ENERGY_CAPACITY));
    }

    private static void injectBurnerConnector(TileEntityOpticalBurner burner, final double[] energy) throws Exception {
        Field f = TileEntityOpticalBurner.class.getDeclaredField("burnerNode");
        f.setAccessible(true);
        f.set(burner, createMockConnector(energy, TileEntityOpticalBurner.ENERGY_CAPACITY));
    }

    private static ComponentConnector createMockConnector(final double[] energy, final double capacity) {
        return (ComponentConnector) Proxy.newProxyInstance(
            ComponentConnector.class.getClassLoader(),
            new Class<?>[] { ComponentConnector.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("localBuffer".equals(name) || "globalBuffer".equals(name)) {
                        return Double.valueOf(energy[0]);
                    }
                    if ("localBufferSize".equals(name) || "globalBufferSize".equals(name)) {
                        return Double.valueOf(capacity);
                    }
                    if ("tryChangeBuffer".equals(name) && args != null && args.length == 1) {
                        double delta = ((Number) args[0]).doubleValue();
                        if (energy[0] + delta < 0.0D) {
                            return Boolean.FALSE;
                        }
                        energy[0] = Math.min(capacity, energy[0] + delta);
                        return Boolean.TRUE;
                    }
                    if ("changeBuffer".equals(name) && args != null && args.length == 1) {
                        double delta = ((Number) args[0]).doubleValue();
                        double next = Math.max(0.0D, Math.min(capacity, energy[0] + delta));
                        double unapplied = (energy[0] + delta) - next;
                        energy[0] = next;
                        return Double.valueOf(unapplied);
                    }
                    if ("network".equals(name)) {
                        return null;
                    }
                    return null;
                }
            });
    }

    private static Machine mockMachineContext(final Architecture arch) {
        return (Machine) Proxy.newProxyInstance(
            Machine.class.getClassLoader(),
            new Class<?>[] { Machine.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("architecture".equals(method.getName())) {
                        return arch;
                    }
                    return null;
                }
            });
    }

    private static Arguments mockArgs(final Object... values) {
        return (Arguments) Proxy.newProxyInstance(
            Arguments.class.getClassLoader(),
            new Class<?>[] { Arguments.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("count".equals(name)) {
                        return Integer.valueOf(values.length);
                    }
                    if ("checkString".equals(name)) {
                        int idx = ((Integer) args[0]).intValue();
                        return String.valueOf(values[idx]);
                    }
                    if ("optString".equals(name)) {
                        int idx = ((Integer) args[0]).intValue();
                        String def = (String) args[1];
                        if (idx >= 0 && idx < values.length && values[idx] != null) {
                            return String.valueOf(values[idx]);
                        }
                        return def;
                    }
                    if ("checkByteArray".equals(name)) {
                        int idx = ((Integer) args[0]).intValue();
                        Object v = values[idx];
                        if (v instanceof byte[]) {
                            return v;
                        }
                        return String.valueOf(v)
                            .getBytes(StandardCharsets.UTF_8);
                    }
                    if ("checkAny".equals(name)) {
                        int idx = ((Integer) args[0]).intValue();
                        return values[idx];
                    }
                    return null;
                }
            });
    }

    private static void setSparseLength(File file, long len) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "rw");
        try {
            raf.setLength(len);
        } finally {
            raf.close();
        }
    }

    private static void writeSyntheticIso(File file, byte[] readmeBytes) throws IOException {
        int rootSector = 18;
        int fileSector = 19;
        int fileSectors = Math.max(1, (readmeBytes.length + SECTOR_SIZE - 1) / SECTOR_SIZE);
        int totalSectors = fileSector + fileSectors;

        byte[] image = new byte[totalSectors * SECTOR_SIZE];
        byte[] rootRec = buildDirRecord(rootSector, SECTOR_SIZE, true, new byte[] { 0x00 });
        int pvd = 16 * SECTOR_SIZE;
        image[pvd] = 1;
        System.arraycopy("CD001".getBytes(StandardCharsets.ISO_8859_1), 0, image, pvd + 1, 5);
        image[pvd + 6] = 1;
        writeU32Both(image, pvd + 80, totalSectors);
        writeU16Both(image, pvd + 128, SECTOR_SIZE);
        System.arraycopy(rootRec, 0, image, pvd + 156, rootRec.length);

        int term = 17 * SECTOR_SIZE;
        image[term] = (byte) 0xFF;
        System.arraycopy("CD001".getBytes(StandardCharsets.ISO_8859_1), 0, image, term + 1, 5);
        image[term + 6] = 1;

        int pos = rootSector * SECTOR_SIZE;
        byte[] dot = buildDirRecord(rootSector, SECTOR_SIZE, true, new byte[] { 0x00 });
        System.arraycopy(dot, 0, image, pos, dot.length);
        pos += dot.length;
        byte[] dotdot = buildDirRecord(rootSector, SECTOR_SIZE, true, new byte[] { 0x01 });
        System.arraycopy(dotdot, 0, image, pos, dotdot.length);
        pos += dotdot.length;
        byte[] fileRec = buildDirRecord(
            fileSector,
            readmeBytes.length,
            false,
            "README.TXT;1".getBytes(StandardCharsets.ISO_8859_1));
        System.arraycopy(fileRec, 0, image, pos, fileRec.length);

        System.arraycopy(readmeBytes, 0, image, fileSector * SECTOR_SIZE, readmeBytes.length);
        FileOutputStream fos = new FileOutputStream(file);
        try {
            fos.write(image);
        } finally {
            fos.close();
        }
    }

    private static byte[] buildDirRecord(int lba, int dataLength, boolean isDir, byte[] nameBytes) {
        int pad = (nameBytes.length & 1) == 0 ? 1 : 0;
        int len = 33 + nameBytes.length + pad;
        if ((len & 1) != 0) {
            len++;
        }
        byte[] rec = new byte[len];
        rec[0] = (byte) len;
        writeU32Both(rec, 2, lba);
        writeU32Both(rec, 10, dataLength);
        rec[25] = (byte) (isDir ? 0x02 : 0x00);
        writeU16Both(rec, 28, 1);
        rec[32] = (byte) nameBytes.length;
        System.arraycopy(nameBytes, 0, rec, 33, nameBytes.length);
        return rec;
    }

    private static void writeU16Both(byte[] buf, int off, int value) {
        buf[off] = (byte) (value & 0xFF);
        buf[off + 1] = (byte) ((value >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((value >>> 8) & 0xFF);
        buf[off + 3] = (byte) (value & 0xFF);
    }

    private static void writeU32Both(byte[] buf, int off, int value) {
        buf[off] = (byte) (value & 0xFF);
        buf[off + 1] = (byte) ((value >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((value >>> 16) & 0xFF);
        buf[off + 3] = (byte) ((value >>> 24) & 0xFF);
        buf[off + 4] = (byte) ((value >>> 24) & 0xFF);
        buf[off + 5] = (byte) ((value >>> 16) & 0xFF);
        buf[off + 6] = (byte) ((value >>> 8) & 0xFF);
        buf[off + 7] = (byte) (value & 0xFF);
    }

    private static void deleteDir(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteDir(child);
                }
            }
        }
        file.delete();
    }
}
