package com.ocriscv.optical;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.Map;

import net.minecraft.item.ItemStack;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ocriscv.oc.RiscVArchitecture;

import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;
import li.cil.oc.api.machine.Architecture;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.network.ComponentConnector;

/**
 * Unit tests verifying read-only {@link TileEntityOpticalDrive} enforcement and powered / RISC-V-gated
 * {@link TileEntityOpticalBurner} behavior.
 */
public class OpticalBurnerTest {

    private static ItemOpticalDisc discItem;
    private File tempConfigDir;

    @BeforeClass
    public static void setUpClass() {
        discItem = new ItemOpticalDisc();
    }

    @After
    public void tearDown() {
        if (this.tempConfigDir != null) {
            deleteDir(this.tempConfigDir);
            this.tempConfigDir = null;
        }
    }

    @Test
    public void testOpticalDriveIsStrictlyReadOnly() {
        TileEntityOpticalDrive drive = new TileEntityOpticalDrive();
        ItemStack cdrw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
        drive.setInventorySlotContents(0, cdrw);

        Arguments empty = mockArgs();
        assertEquals(Boolean.FALSE, drive.isEmpty(null, empty)[0]);
        assertEquals("cdrw", drive.getMediaType(null, empty)[0]);
        assertEquals(Boolean.TRUE, drive.isReadOnly(null, empty)[0]);
        assertEquals(Long.valueOf(700L * 1024L * 1024L), drive.getCapacity(null, empty)[0]);
        assertNull(drive.getIsoName(null, empty)[0]);

        Object[] burnRes = drive.burnFile(null, mockArgs("/hello.txt", "data".getBytes(StandardCharsets.UTF_8)));
        assertEquals(Boolean.FALSE, burnRes[0]);
        assertTrue(
            String.valueOf(burnRes[1])
                .contains("read-only"));

        Object[] eraseRes = drive.erase(null, empty);
        assertEquals(Boolean.FALSE, eraseRes[0]);
        assertTrue(
            String.valueOf(eraseRes[1])
                .contains("read-only"));

        Object[] finRes = drive.finalizeDisc(null, empty);
        assertEquals(Boolean.FALSE, finRes[0]);
        assertTrue(
            String.valueOf(finRes[1])
                .contains("read-only"));

        Object[] labelRes = drive.setLabel(null, mockArgs("Renamed"));
        assertEquals(Boolean.FALSE, labelRes[0]);
        assertTrue(
            String.valueOf(labelRes[1])
                .contains("read-only"));

        // Verify getIsoName reflects ISO burned on the inserted disc.
        ItemStack isoDisc = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_DVDR);
        ItemOpticalDisc.setIsoName(isoDisc, "alpine-riscv64.iso", 123456L);
        drive.setInventorySlotContents(0, isoDisc);
        assertEquals("alpine-riscv64.iso", drive.getIsoName(null, empty)[0]);
        assertEquals(Long.valueOf(4700L * 1000L * 1000L), drive.getCapacity(null, empty)[0]);
        assertEquals(Long.valueOf(123456L), drive.getUsed(null, empty)[0]);
    }

    @Test
    public void testBurnerRejectsCustomBurningFromNonRiscVArchitecture() throws Exception {
        TileEntityOpticalBurner burner = new TileEntityOpticalBurner();
        double[] energy = new double[] { 4000.0D };
        injectConnector(burner, energy);

        ItemStack cdrw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
        burner.setInventorySlotContents(0, cdrw);

        Context luaContext = mockMachineContext(mockLuaArchitecture());

        Object[] r1 = burner.burnFile(luaContext, mockArgs("/a.txt", "hello".getBytes(StandardCharsets.UTF_8)));
        assertEquals(Boolean.FALSE, r1[0]);
        assertTrue(
            String.valueOf(r1[1])
                .contains("requires a RISC-V"));

        Object[] r2 = burner.appendFile(luaContext, mockArgs("/a.txt", "more".getBytes(StandardCharsets.UTF_8)));
        assertEquals(Boolean.FALSE, r2[0]);
        assertTrue(
            String.valueOf(r2[1])
                .contains("requires a RISC-V"));

        Object[] r3 = burner.deleteFile(luaContext, mockArgs("/a.txt"));
        assertEquals(Boolean.FALSE, r3[0]);
        assertTrue(
            String.valueOf(r3[1])
                .contains("requires a RISC-V"));

        Object[] r4 = burner.mkdir(luaContext, mockArgs("/dir"));
        assertEquals(Boolean.FALSE, r4[0]);
        assertTrue(
            String.valueOf(r4[1])
                .contains("requires a RISC-V"));

        Object[] r5 = burner.setLabel(luaContext, mockArgs("LuaLabel"));
        assertEquals(Boolean.FALSE, r5[0]);
        assertTrue(
            String.valueOf(r5[1])
                .contains("requires a RISC-V"));

        Object[] r6 = burner.erase(luaContext, mockArgs());
        assertEquals(Boolean.FALSE, r6[0]);
        assertTrue(
            String.valueOf(r6[1])
                .contains("requires a RISC-V"));

        Object[] r7 = burner.finalizeDisc(luaContext, mockArgs());
        assertEquals(Boolean.FALSE, r7[0]);
        assertTrue(
            String.valueOf(r7[1])
                .contains("requires a RISC-V"));

        // Energy must remain untouched when rejected.
        assertEquals(4000.0D, energy[0], 0.001D);
    }

    @Test
    public void testBurnerPowerGatingAndRiscVCustomBurningLifecycle() throws Exception {
        TileEntityOpticalBurner burner = new TileEntityOpticalBurner();
        double[] energy = new double[] { 0.0D };
        injectConnector(burner, energy);

        ItemStack cdrw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
        burner.setInventorySlotContents(0, cdrw);

        Context riscvContext = mockMachineContext(new RiscVArchitecture(null));

        // Unpowered custom burn must fail.
        Object[] unpowered = burner
            .burnFile(riscvContext, mockArgs("/hello.txt", "hi".getBytes(StandardCharsets.UTF_8)));
        assertEquals(Boolean.FALSE, unpowered[0]);
        assertTrue(
            String.valueOf(unpowered[1])
                .toLowerCase(Locale.ROOT)
                .contains("insufficient power"));

        // Supply OC power and burn/append/mkdir/label/delete/erase with RISC-V context.
        energy[0] = 4000.0D;
        assertEquals(
            Boolean.TRUE,
            burner.burnFile(riscvContext, mockArgs("/hello.txt", "hello".getBytes(StandardCharsets.UTF_8)))[0]);
        assertEquals(
            Boolean.TRUE,
            burner.appendFile(riscvContext, mockArgs("/hello.txt", " world".getBytes(StandardCharsets.UTF_8)))[0]);
        assertEquals(Boolean.TRUE, burner.mkdir(riscvContext, mockArgs("/docs"))[0]);
        Object[] lblRes = burner.setLabel(riscvContext, mockArgs("RV-Data"));
        assertEquals(Boolean.TRUE, lblRes[0]);
        assertEquals("RV-Data", lblRes[1]);
        assertTrue("Expected energy consumption after burns", energy[0] < 4000.0D);

        ItemStack storedDisc = burner.getStackInSlot(0);
        assertNotNull(storedDisc);
        assertEquals("RV-Data", ItemOpticalDisc.getLabel(storedDisc));
        OpticalDiscArchive verify = ItemOpticalDisc.openArchive(storedDisc, null);
        assertNotNull(verify);
        assertTrue(verify.exists("/hello.txt"));
        assertTrue(verify.isDirectory("/docs"));
        int fd = verify.open("/hello.txt", Mode.Read);
        Handle h = verify.getHandle(fd);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[64];
        int n;
        while ((n = h.read(buf)) > 0) {
            baos.write(buf, 0, n);
        }
        h.close();
        verify.close();
        assertEquals("hello world", new String(baos.toByteArray(), StandardCharsets.UTF_8));

        assertEquals(Boolean.TRUE, burner.deleteFile(riscvContext, mockArgs("/hello.txt"))[0]);
        assertEquals(Boolean.TRUE, burner.erase(riscvContext, mockArgs())[0]);
        assertEquals(Long.valueOf(0L), burner.getUsed(riscvContext, mockArgs())[0]);

        // Test finalizing a write-once DVD-R disc.
        ItemStack dvdr = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_DVDR);
        burner.setInventorySlotContents(0, dvdr);
        assertEquals(Boolean.TRUE, burner.finalizeDisc(riscvContext, mockArgs())[0]);
        assertEquals(Boolean.TRUE, burner.isFinalized(riscvContext, mockArgs())[0]);
        assertEquals(Boolean.TRUE, burner.isReadOnly(riscvContext, mockArgs())[0]);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testPoweredServerIsoBurningCapacityCheckAndPowerLoss() throws Exception {
        this.tempConfigDir = Files.createTempDirectory("ocriscv_burner_iso_test")
            .toFile();
        ServerIsoRegistry.init(this.tempConfigDir);
        File isoDir = ServerIsoRegistry.getIsoDirectory();
        assertNotNull(isoDir);

        File smallIso = new File(isoDir, "alpine-mini.iso");
        Files.write(smallIso.toPath(), new byte[4096]);

        File hugeIso = new File(isoDir, "huge-dvd.iso");
        RandomAccessFile raf = new RandomAccessFile(hugeIso, "rw");
        try {
            // 800 MB > 700 MB CD-R, < 4.7 GB DVD-R
            raf.setLength(800L * 1024L * 1024L);
        } finally {
            raf.close();
        }

        TileEntityOpticalBurner burner = new TileEntityOpticalBurner();
        double[] energy = new double[] { 0.0D };
        injectConnector(burner, energy);

        // Verify listServerIsos returns both files.
        Map<String, Long> listed = (Map<String, Long>) burner.listServerIsos(null, mockArgs())[0];
        assertEquals(Long.valueOf(4096L), listed.get("alpine-mini.iso"));
        assertEquals(Long.valueOf(800L * 1024L * 1024L), listed.get("huge-dvd.iso"));

        // Insert CD-R (700 MB): unpowered fails with insufficient power, oversized fails with capacity error.
        ItemStack cdr = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDR);
        burner.setInventorySlotContents(0, cdr);

        Object[] noPowerRes = burner.burnServerIso(null, mockArgs("alpine-mini.iso"));
        assertEquals(Boolean.FALSE, noPowerRes[0]);
        assertTrue(
            String.valueOf(noPowerRes[1])
                .toLowerCase(Locale.ROOT)
                .contains("insufficient power"));

        energy[0] = 4000.0D;
        Object[] tooBigRes = burner.burnServerIso(null, mockArgs("huge-dvd.iso"));
        assertEquals(Boolean.FALSE, tooBigRes[0]);
        assertTrue(
            String.valueOf(tooBigRes[1])
                .toLowerCase(Locale.ROOT)
                .contains("too large"));

        // Test power loss mid-burn on CD-R with small ISO.
        Object[] startSmall = burner.burnServerIso(null, mockArgs("alpine-mini.iso"));
        assertEquals(Boolean.TRUE, startSmall[0]);
        assertTrue(burner.isBurning());
        burner.tickBurnStep();
        assertTrue(burner.getBurnProgressPercent() > 0);
        energy[0] = 0.0D;
        burner.tickBurnStep();
        assertFalse("Burn must cancel when power is lost", burner.isBurning());
        assertTrue(
            burner.getLastStatus()
                .toLowerCase(Locale.ROOT)
                .contains("power lost"));

        // Insert DVD-R (4.7 GB) and complete full 40-tick powered ISO burn of 800 MB ISO.
        ItemStack dvdr = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_DVDR);
        burner.setInventorySlotContents(0, dvdr);
        energy[0] = 4000.0D;

        Object[] startHuge = burner.burnServerIso(null, mockArgs("huge-dvd.iso"));
        assertEquals(Boolean.TRUE, startHuge[0]);
        assertTrue(burner.isBurning());
        for (int i = 0; i < TileEntityOpticalBurner.ISO_BURN_TOTAL_TICKS; i++) {
            burner.tickBurnStep();
        }
        assertFalse(burner.isBurning());
        assertEquals(3000.0D, energy[0], 0.01D); // 40 ticks * 25.0 OC energy = 1000.0 drained
        assertEquals("huge-dvd.iso", burner.getIsoName(null, mockArgs())[0]);
        assertEquals("huge-dvd", burner.getLabel(null, mockArgs())[0]);
        assertEquals(Boolean.TRUE, burner.isFinalized(null, mockArgs())[0]);
    }

    private static void injectConnector(TileEntityOpticalBurner burner, final double[] energy) throws Exception {
        ComponentConnector connector = (ComponentConnector) Proxy.newProxyInstance(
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
                        return Double.valueOf(TileEntityOpticalBurner.ENERGY_CAPACITY);
                    }
                    if ("tryChangeBuffer".equals(name) && args != null && args.length == 1) {
                        double delta = ((Number) args[0]).doubleValue();
                        if (energy[0] + delta < 0.0D) {
                            return Boolean.FALSE;
                        }
                        energy[0] = Math.min(TileEntityOpticalBurner.ENERGY_CAPACITY, energy[0] + delta);
                        return Boolean.TRUE;
                    }
                    if ("changeBuffer".equals(name) && args != null && args.length == 1) {
                        double delta = ((Number) args[0]).doubleValue();
                        double next = Math
                            .max(0.0D, Math.min(TileEntityOpticalBurner.ENERGY_CAPACITY, energy[0] + delta));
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
        Field f = TileEntityOpticalBurner.class.getDeclaredField("burnerNode");
        f.setAccessible(true);
        f.set(burner, connector);
    }

    private static Architecture mockLuaArchitecture() {
        return (Architecture) Proxy.newProxyInstance(
            Architecture.class.getClassLoader(),
            new Class<?>[] { Architecture.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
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
