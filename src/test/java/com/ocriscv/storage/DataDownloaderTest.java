package com.ocriscv.storage;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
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
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import net.minecraft.init.Bootstrap;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ObjectIntIdentityMap;
import net.minecraft.util.RegistryNamespaced;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.optical.gui.OcRiscVGuiHandler;
import com.ocriscv.optical.net.OcRiscVNetwork;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.storage.disk.DiskImageFormat;
import com.ocriscv.storage.disk.DiskImageProbeResult;
import com.ocriscv.storage.disk.VirtualDiskImageFactory;
import com.ocriscv.storage.disk.VirtualDiskImageReader;
import com.ocriscv.storage.net.PacketDataDownloaderAction;
import com.ocriscv.storage.net.PacketDataDownloaderSync;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.registry.GameRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.network.ComponentConnector;

/**
 * Comprehensive verification suite for Phase 2/3 of v0.17.0:
 * <ul>
 * <li>Real {@code /usr/sbin/qemu-img} byte-for-byte / SHA-256 parity across ALL 8 virtual disk
 * formats (13 variants including QCOW2 zlib-compressed, VHD Fixed &amp; Dynamic, VHDX, VMDK
 * monolithicSparse / streamOptimized / monolithicFlat, VDI Dynamic &amp; Fixed, RAW, GZIP, and
 * native SVHD)</li>
 * <li>Security rejections (backing/parent files, incompatible QCOW2 v3 flags, VHD/VHDX/VDI
 * differencing, VHDX dirty log, VMDK traversal/parentFileNameHint/symlink, Registry symlink escape,
 * GZIP zip-bomb, HDD capacity overflow)</li>
 * <li>{@link TileEntityDataDownloader} async streaming, OC power pause/resume, cancel &amp;
 * block-break rollback preserving pre-existing {@code .svhd}, slot/hopper lock while busy,
 * {@link ItemLargeHdd} NBT commit, OC callbacks, and wire packet round-trip / anti-DoS bounds</li>
 * </ul>
 */
public class DataDownloaderTest {

    private static final String QEMU_IMG = findQemuImg();
    private static final int TEST_DISK_SIZE = 16 * 1024 * 1024; // 16 MiB virtual test disk

    private static String findQemuImg() {
        String[] candidates = new String[] { "/usr/bin/qemu-img", "/usr/sbin/qemu-img", "/usr/local/bin/qemu-img" };
        for (String path : candidates) {
            File f = new File(path);
            if (f.isFile() && f.canExecute()) {
                return path;
            }
        }
        String envPath = System.getenv("PATH");
        if (envPath != null) {
            for (String dir : envPath.split(File.pathSeparator)) {
                if (dir == null || dir.isEmpty()) {
                    continue;
                }
                File f = new File(dir, "qemu-img");
                if (f.isFile() && f.canExecute()) {
                    return f.getAbsolutePath();
                }
            }
        }
        return "/usr/bin/qemu-img";
    }

    private static ItemLargeHdd hddItem;
    private File tempRoot;
    private File disksConfigDir;
    private File worldSaveDir;

    @BeforeClass
    public static void setUpClass() {
        try {
            Bootstrap.func_151354_b();
        } catch (Throwable ignored) {}
        try {
            GameRegistry.registerTileEntity(TileEntityDataDownloader.class, "ocriscv:data_downloader");
        } catch (IllegalArgumentException ignored) {}
        hddItem = new ItemLargeHdd();
        if (Item.getIdFromItem(hddItem) < 0) {
            registerTestItemId(hddItem, 5120);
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

    @Before
    public void setUp() throws Exception {
        tempRoot = Files.createTempDirectory("ocriscv_downloader_test_")
            .toFile();
        disksConfigDir = new File(tempRoot, "config_disks");
        worldSaveDir = new File(tempRoot, "world_save");
        disksConfigDir.mkdirs();
        worldSaveDir.mkdirs();
        ServerDiskRegistry.setDirectoryOverrideForTest(disksConfigDir);
        TileEntityDataDownloader.setWorldSaveDirOverrideForTest(worldSaveDir);
    }

    @After
    public void tearDown() {
        TileEntityDataDownloader.shutdownAllDownloads();
        ServerDiskRegistry.setDirectoryOverrideForTest(null);
        TileEntityDataDownloader.setWorldSaveDirOverrideForTest(null);
        deleteRecursive(tempRoot);
    }

    // -------------------------------------------------------------------------
    // 1. Real /usr/sbin/qemu-img Parity Across All 8 Formats (13 Variants!)
    // -------------------------------------------------------------------------

    @Test
    public void testRealQemuImgParityAcrossAllEightFormats() throws Exception {
        File qemuImg = new File(QEMU_IMG);
        assertTrue("Expected real qemu-img at " + QEMU_IMG, qemuImg.isFile() && qemuImg.canExecute());

        File workDir = new File(tempRoot, "qemu_parity");
        workDir.mkdirs();

        // Build rich multi-region 16 MiB raw image:
        // - Region 0 (0 .. 128 KiB): MBR/GPT-like header + structured data
        // - Region 1 (128 KiB .. 4 MiB): SPARSE HOLE (zeros)
        // - Region 2 (4 MiB .. 4 MiB + 192 KiB): highly compressible repeating pattern
        // - Region 3 (4 MiB + 192 KiB .. 10 MiB): SPARSE HOLE (zeros)
        // - Region 4 (10 MiB .. 10 MiB + 256 KiB): deterministic pseudo-random high-entropy data
        // - Region 5 (10 MiB + 256 KiB .. 16 MiB - 64 KiB): SPARSE HOLE (zeros)
        // - Region 6 (16 MiB - 64 KiB .. 16 MiB): Backup GPT-like tail signature
        File rawFile = new File(workDir, "golden.raw");
        byte[] goldenSha256 = createRichTestDisk(rawFile, TEST_DISK_SIZE);
        byte[] goldenFull = readAllBytes(rawFile);

        // Generate all format variants via real qemu-img + gzip + native SparseDiskBlockBackend
        File gzFile = new File(workDir, "golden.img.gz");
        gzipCompress(rawFile, gzFile);

        File qcow2Std = new File(workDir, "golden_std.qcow2");
        runQemuImg("convert", "-f", "raw", "-O", "qcow2", rawFile.getAbsolutePath(), qcow2Std.getAbsolutePath());

        File qcow2Comp = new File(workDir, "golden_comp.qcow2");
        runQemuImg("convert", "-f", "raw", "-O", "qcow2", "-c", rawFile.getAbsolutePath(), qcow2Comp.getAbsolutePath());

        File vhdDyn = new File(workDir, "golden_dyn.vhd");
        runQemuImg(
            "convert",
            "-f",
            "raw",
            "-O",
            "vpc",
            "-o",
            "subformat=dynamic,force_size",
            rawFile.getAbsolutePath(),
            vhdDyn.getAbsolutePath());

        File vhdFix = new File(workDir, "golden_fix.vhd");
        runQemuImg(
            "convert",
            "-f",
            "raw",
            "-O",
            "vpc",
            "-o",
            "subformat=fixed,force_size",
            rawFile.getAbsolutePath(),
            vhdFix.getAbsolutePath());

        File vhdxFile = new File(workDir, "golden.vhdx");
        runQemuImg("convert", "-f", "raw", "-O", "vhdx", rawFile.getAbsolutePath(), vhdxFile.getAbsolutePath());

        File vmdkSparse = new File(workDir, "golden_sparse.vmdk");
        runQemuImg(
            "convert",
            "-f",
            "raw",
            "-O",
            "vmdk",
            "-o",
            "subformat=monolithicSparse",
            rawFile.getAbsolutePath(),
            vmdkSparse.getAbsolutePath());

        File vmdkStream = new File(workDir, "golden_stream.vmdk");
        runQemuImg(
            "convert",
            "-f",
            "raw",
            "-O",
            "vmdk",
            "-o",
            "subformat=streamOptimized",
            rawFile.getAbsolutePath(),
            vmdkStream.getAbsolutePath());

        File vmdkFlat = new File(workDir, "golden_flat.vmdk");
        runQemuImg(
            "convert",
            "-f",
            "raw",
            "-O",
            "vmdk",
            "-o",
            "subformat=monolithicFlat",
            rawFile.getAbsolutePath(),
            vmdkFlat.getAbsolutePath());

        File vdiDyn = new File(workDir, "golden_dyn.vdi");
        runQemuImg("convert", "-f", "raw", "-O", "vdi", rawFile.getAbsolutePath(), vdiDyn.getAbsolutePath());

        File vdiFix = new File(workDir, "golden_fix.vdi");
        runQemuImg(
            "convert",
            "-f",
            "raw",
            "-O",
            "vdi",
            "-o",
            "static=on",
            rawFile.getAbsolutePath(),
            vdiFix.getAbsolutePath());

        File svhdSrc = new File(workDir, "golden.svhd");
        SparseDiskBlockBackend srcSvhd = new SparseDiskBlockBackend(svhdSrc, TEST_DISK_SIZE, false, 16);
        try {
            for (int off = 0; off < TEST_DISK_SIZE; off += 65536) {
                srcSvhd.write(off, goldenFull, off, 65536);
            }
        } finally {
            srcSvhd.close();
        }

        // Also create a streamOptimized VMDK variant with header gdOffset = -1 and valid Footer at EOF-1024
        File vmdkStreamFooter = new File(workDir, "golden_stream_footer.vmdk");
        buildStreamOptimizedFooterVariant(vmdkStream, vmdkStreamFooter);

        Object[][] cases = new Object[][] { { rawFile, DiskImageFormat.RAW, Boolean.TRUE },
            { gzFile, DiskImageFormat.GZIP, Boolean.FALSE }, { qcow2Std, DiskImageFormat.QCOW2, Boolean.TRUE },
            { qcow2Comp, DiskImageFormat.QCOW2, Boolean.TRUE }, { vhdDyn, DiskImageFormat.VHD, Boolean.TRUE },
            { vhdFix, DiskImageFormat.VHD, Boolean.TRUE }, { vhdxFile, DiskImageFormat.VHDX, Boolean.TRUE },
            { vmdkSparse, DiskImageFormat.VMDK, Boolean.TRUE }, { vmdkStream, DiskImageFormat.VMDK, Boolean.TRUE },
            { vmdkStreamFooter, DiskImageFormat.VMDK, Boolean.TRUE }, { vmdkFlat, DiskImageFormat.VMDK, Boolean.TRUE },
            { vdiDyn, DiskImageFormat.VDI, Boolean.TRUE }, { vdiFix, DiskImageFormat.VDI, Boolean.TRUE },
            { svhdSrc, DiskImageFormat.SVHD, Boolean.TRUE } };

        long targetHddCap = HddTier.MB_128.getCapacityBytes();
        for (int i = 0; i < cases.length; i++) {
            File img = (File) cases[i][0];
            DiskImageFormat expectedFmt = (DiskImageFormat) cases[i][1];
            boolean expectedExact = ((Boolean) cases[i][2]).booleanValue();

            DiskImageProbeResult probe = VirtualDiskImageFactory.probe(img);
            assertTrue("Probe failed for " + img.getName() + ": " + probe.errorReason, probe.valid);
            assertEquals("Format mismatch for " + img.getName(), expectedFmt, probe.format);
            assertEquals("exactSize mismatch for " + img.getName(), expectedExact, probe.exactSize);
            if (expectedExact) {
                assertEquals("Virtual size mismatch for " + img.getName(), TEST_DISK_SIZE, probe.virtualSizeBytes);
            }

            File outSvhd = new File(workDir, "out_" + i + "_" + img.getName() + ".svhd");
            SparseDiskBlockBackend dst = new SparseDiskBlockBackend(outSvhd, targetHddCap, false, 16);
            VirtualDiskImageReader reader = VirtualDiskImageFactory.open(img);
            try {
                reader.convertToSparseBackend(dst, targetHddCap, null, new AtomicBoolean(false), null);
            } finally {
                reader.close();
                dst.close();
            }

            // Verify resulting .svhd stayed genuinely sparse (far smaller than 16 MiB & 128 MiB)!
            long hostBytes = outSvhd.length();
            assertTrue(
                "Output SVHD for " + img.getName() + " should remain sparse (< 2 MiB), got " + hostBytes,
                hostBytes < 2L * 1024L * 1024L);

            // Verify 100% SHA-256 + byte-for-byte parity across entire 16 MiB disk AND zero tail to 128 MiB!
            SparseDiskBlockBackend verify = new SparseDiskBlockBackend(outSvhd, targetHddCap, true, 16);
            try {
                assertEquals(targetHddCap, verify.getSizeBytes());
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[65536];
                for (int off = 0; off < TEST_DISK_SIZE; off += 65536) {
                    verify.read(off, buf, 0, 65536);
                    md.update(buf, 0, 65536);
                    for (int k = 0; k < 65536; k++) {
                        if (buf[k] != goldenFull[off + k]) {
                            fail(
                                "Byte mismatch for " + img.getName()
                                    + " at offset "
                                    + (off + k)
                                    + ": expected="
                                    + (goldenFull[off + k] & 0xFF)
                                    + " got="
                                    + (buf[k] & 0xFF));
                        }
                    }
                }
                assertArrayEquals("SHA-256 mismatch for " + img.getName(), goldenSha256, md.digest());

                // Trailing HDD space beyond image size must read as all zeros
                byte[] tail = new byte[65536];
                verify.read(TEST_DISK_SIZE, tail, 0, tail.length);
                for (int k = 0; k < tail.length; k++) {
                    assertEquals("Expected zero tail for " + img.getName(), 0, tail[k]);
                }
                verify.read(targetHddCap - 65536L, tail, 0, tail.length);
                for (int k = 0; k < tail.length; k++) {
                    assertEquals("Expected zero end-of-HDD tail for " + img.getName(), 0, tail[k]);
                }
            } finally {
                verify.close();
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. Security & Malformed Image Rejection Tests
    // -------------------------------------------------------------------------

    @Test
    public void testSecurityRejectionsAllFormatsAndRegistry() throws Exception {
        File secDir = new File(tempRoot, "security");
        secDir.mkdirs();

        // (a) QCOW2 with backing file must be rejected
        File baseRaw = new File(secDir, "base.raw");
        createRichTestDisk(baseRaw, 1024 * 1024);
        File qcow2Backing = new File(secDir, "overlay.qcow2");
        runQemuImg(
            "create",
            "-f",
            "qcow2",
            "-b",
            baseRaw.getAbsolutePath(),
            "-F",
            "raw",
            qcow2Backing.getAbsolutePath());
        assertProbeRejected(qcow2Backing, DiskImageFormat.QCOW2, "backing");

        // (b) QCOW2 v3 incompatible flags: corrupt (bit 1), external_data_file (bit 2), zstd (bit 3), extended_l2 (bit 4)
        File validQcow2 = new File(secDir, "valid.qcow2");
        runQemuImg("convert", "-f", "raw", "-O", "qcow2", baseRaw.getAbsolutePath(), validQcow2.getAbsolutePath());
        for (int bit : new int[] { 1, 2, 3, 4 }) {
            File bad = new File(secDir, "incompat_bit" + bit + ".qcow2");
            byte[] bytes = readAllBytes(validQcow2);
            long incompat = 1L << bit;
            for (int k = 0; k < 8; k++) {
                bytes[72 + k] = (byte) (incompat >>> (56 - k * 8));
            }
            writeAllBytes(bad, bytes);
            assertProbeRejected(bad, DiskImageFormat.QCOW2, "");
        }

        // (c) VHD Differencing (diskType = 4) rejected
        File validVhd = new File(secDir, "valid.vhd");
        runQemuImg(
            "convert",
            "-f",
            "raw",
            "-O",
            "vpc",
            "-o",
            "subformat=dynamic,force_size",
            baseRaw.getAbsolutePath(),
            validVhd.getAbsolutePath());
        File diffVhd = new File(secDir, "diff.vhd");
        byte[] vhdBytes = readAllBytes(validVhd);
        int ftrOff = vhdBytes.length - 512;
        vhdBytes[ftrOff + 60] = 0;
        vhdBytes[ftrOff + 61] = 0;
        vhdBytes[ftrOff + 62] = 0;
        vhdBytes[ftrOff + 63] = 4; // Differencing
        recomputeVhdChecksum(vhdBytes, ftrOff, 512, 64);
        writeAllBytes(diffVhd, vhdBytes);
        assertProbeRejected(diffVhd, DiskImageFormat.VHD, "differencing");

        // (d) VHDX dirty log (LogGuid != 0) & HasParent=1 rejected
        File validVhdx = new File(secDir, "valid.vhdx");
        runQemuImg("convert", "-f", "raw", "-O", "vhdx", baseRaw.getAbsolutePath(), validVhdx.getAbsolutePath());
        File dirtyVhdx = new File(secDir, "dirty.vhdx");
        byte[] vhdxBytes = readAllBytes(validVhdx);
        vhdxBytes[0x10000 + 48] = 0x42; // Non-zero LogGuid in Header 1
        vhdxBytes[0x20000 + 48] = 0x42; // Non-zero LogGuid in Header 2
        patchVhdxHeaderCrc(vhdxBytes, 0x10000);
        patchVhdxHeaderCrc(vhdxBytes, 0x20000);
        writeAllBytes(dirtyVhdx, vhdxBytes);
        assertProbeRejected(dirtyVhdx, DiskImageFormat.VHDX, "log");

        // (e) VDI Differencing (imageType = 4) and Undo (imageType = 3) rejected
        File validVdi = new File(secDir, "valid.vdi");
        runQemuImg("convert", "-f", "raw", "-O", "vdi", baseRaw.getAbsolutePath(), validVdi.getAbsolutePath());
        for (int badType : new int[] { 3, 4 }) {
            File badVdi = new File(secDir, "bad_" + badType + ".vdi");
            byte[] vdiBytes = readAllBytes(validVdi);
            vdiBytes[0x4C] = (byte) badType;
            writeAllBytes(badVdi, vdiBytes);
            assertProbeRejected(badVdi, DiskImageFormat.VDI, "rejected");
        }

        // (f) VMDK monolithicFlat with ../ traversal and parentFileNameHint rejected
        File traversalVmdk = new File(secDir, "traversal.vmdk");
        writeAllBytes(
            traversalVmdk,
            ("# Disk DescriptorFile\nversion=1\nparentCID=ffffffff\ncreateType=\"monolithicFlat\"\n"
                + "RW 2048 FLAT \"../outside.raw\" 0\n").getBytes(StandardCharsets.US_ASCII));
        assertProbeRejected(traversalVmdk, DiskImageFormat.VMDK, "traversal");

        File parentHintVmdk = new File(secDir, "parent.vmdk");
        writeAllBytes(
            parentHintVmdk,
            ("# Disk DescriptorFile\nversion=1\nparentCID=12345678\nparentFileNameHint=\"base.vmdk\"\n"
                + "createType=\"monolithicFlat\"\nRW 2048 FLAT \"base.raw\" 0\n").getBytes(StandardCharsets.US_ASCII));
        assertProbeRejected(parentHintVmdk, DiskImageFormat.VMDK, "parent");

        // (g) GZIP zip-bomb: highly compressible 4 MiB stream rejected when maxTargetBytes = 1 MiB
        File bombGz = new File(secDir, "bomb.img.gz");
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        GZIPOutputStream gzos = new GZIPOutputStream(baos);
        byte[] zeros = new byte[65536];
        for (int i = 0; i < 64; i++) { // 4 MiB of zeros compresses to ~4 KiB!
            gzos.write(zeros);
        }
        gzos.close();
        writeAllBytes(bombGz, baos.toByteArray());
        File bombOut = new File(secDir, "bomb_out.svhd");
        SparseDiskBlockBackend smallDst = new SparseDiskBlockBackend(bombOut, 1024L * 1024L, false, 8);
        VirtualDiskImageReader bombReader = VirtualDiskImageFactory.open(bombGz);
        try {
            bombReader.convertToSparseBackend(smallDst, 1024L * 1024L, null, new AtomicBoolean(false), null);
            fail("Expected GZIP zip-bomb exceeding maxTargetBytes to throw IOException");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("exceeds"));
        } finally {
            bombReader.close();
            smallDst.close();
        }

        // (h) ServerDiskRegistry symlink escape rejection & monolithicFlat sibling -flat.vmdk hiding
        File outsideSecret = new File(tempRoot, "secret_outside.raw");
        writeAllBytes(outsideSecret, new byte[4096]);
        File symlinkInDisks = new File(disksConfigDir, "escape.raw");
        Files.createSymbolicLink(symlinkInDisks.toPath(), outsideSecret.toPath());
        assertNull("Registry must reject symlinks", ServerDiskRegistry.resolveImage("escape.raw"));
        assertNull("Registry must reject .. traversal", ServerDiskRegistry.resolveImage("../secret_outside.raw"));

        File flatVmdkInReg = new File(disksConfigDir, "pair.vmdk");
        runQemuImg(
            "convert",
            "-f",
            "raw",
            "-O",
            "vmdk",
            "-o",
            "subformat=monolithicFlat",
            baseRaw.getAbsolutePath(),
            flatVmdkInReg.getAbsolutePath());
        assertTrue(new File(disksConfigDir, "pair-flat.vmdk").isFile());

        List<ServerDiskRegistry.DiskImageEntry> listed = ServerDiskRegistry.listImages();
        boolean sawDescriptor = false;
        boolean sawFlatExtent = false;
        boolean sawSymlink = false;
        for (ServerDiskRegistry.DiskImageEntry e : listed) {
            if ("pair.vmdk".equals(e.name)) {
                sawDescriptor = true;
                assertEquals(DiskImageFormat.VMDK, e.format);
                assertTrue(e.valid);
            }
            if ("pair-flat.vmdk".equals(e.name)) {
                sawFlatExtent = true;
            }
            if ("escape.raw".equals(e.name)) {
                sawSymlink = true;
            }
        }
        assertTrue("Expected monolithicFlat descriptor pair.vmdk to be listed", sawDescriptor);
        assertFalse("Expected sibling pair-flat.vmdk extent to be hidden", sawFlatExtent);
        assertFalse("Expected symlink escape.raw to be hidden", sawSymlink);
    }

    // -------------------------------------------------------------------------
    // 3. TileEntityDataDownloader Async, Power Pause/Resume, Rollback & Locking
    // -------------------------------------------------------------------------

    @Test
    public void testDownloaderAsyncLifecyclePowerPauseResumeAndNbtCommit() throws Exception {
        // Put a real 2 MiB qcow2 image in ServerDiskRegistry
        File srcRaw = new File(tempRoot, "alpine_src.raw");
        byte[] expectedSha = createRichTestDisk(srcRaw, 2 * 1024 * 1024);
        File qcow2InLib = new File(disksConfigDir, "alpine-riscv-2026-test-image.qcow2");
        runQemuImg("convert", "-f", "raw", "-O", "qcow2", "-c", srcRaw.getAbsolutePath(), qcow2InLib.getAbsolutePath());

        // Also test image > HDD capacity rejection (256 MiB virtual qcow2 vs 128 MiB HDD)
        File hugeQcow2 = new File(disksConfigDir, "huge_256m.qcow2");
        runQemuImg("create", "-f", "qcow2", hugeQcow2.getAbsolutePath(), "256M");

        TileEntityDataDownloader te = new TileEntityDataDownloader();
        MockEnergy energy = new MockEnergy(8000.0D, 8000.0D);
        te.setConnectorForTest(energy.createProxy());

        ItemStack hdd128 = ItemLargeHdd.createStack(hddItem, HddTier.MB_128);
        te.setInventorySlotContents(TileEntityDataDownloader.SLOT_HDD, hdd128);
        assertTrue(te.isLoaded());

        // Reject oversized 256 MiB image on 128 MiB HDD
        String tooBigErr = te.startDownload("huge_256m.qcow2");
        assertNotNull("Expected 256 MiB image to be rejected on 128 MiB HDD", tooBigErr);
        assertTrue(tooBigErr.contains("exceeds"));

        // Start with exactly START_COST (200 OC) -> forces immediate power pause on first tick!
        energy.stored = TileEntityDataDownloader.START_COST;
        String startErr = te.startDownload(qcow2InLib.getName());
        assertNull("Expected valid download to start cleanly, got: " + startErr, startErr);
        assertTrue(te.isBusy());

        // Verify strict slot & hopper lock while busy!
        assertFalse(te.canExtractItem(0, hdd128, 0));
        assertFalse(te.canInsertItem(0, ItemLargeHdd.createStack(hddItem, HddTier.MB_256), 0));
        assertFalse(te.isItemValidForSlot(0, hdd128));
        assertNull("decrStackSize must return null while busy", te.decrStackSize(0, 1));
        assertNotNull("HDD must remain in slot while busy", te.getStackInSlot(0));

        // First server tick with 0 remaining energy: if worker hasn't finished yet, TE pauses for power!
        te.updateEntity();
        if (te.isBusy()) {
            assertTrue("Expected TE to enter power-paused state at 0 OC energy", te.isPausedForPower());
            assertEquals(TileEntityDataDownloader.STATE_PAUSED_POWER, te.getMachineState());
            // Recharge energy and tick until completion
            energy.stored = 8000.0D;
        }

        // Tick server thread until worker completes and commits atomically
        long deadline = System.currentTimeMillis() + 10_000L;
        while (te.isBusy() && System.currentTimeMillis() < deadline) {
            energy.stored = 8000.0D;
            te.updateEntity();
            Thread.sleep(10L);
        }
        assertFalse("Download should have completed and committed", te.isBusy());
        assertTrue("Expected Flashed status, got: " + te.getLastStatus(), te.getLastStatus().startsWith("Flashed:"));

        // Verify slot unlocked now
        assertTrue(te.canExtractItem(0, hdd128, 0));

        // Verify HDD NBT metadata commit (node.address, oc:fs.label <= 16, ocriscv:image)
        ItemStack flashedHdd = te.getStackInSlot(0);
        String uuid = DriverLargeHdd.getAddress(flashedHdd);
        assertTrue("Expected valid UUID committed on HDD", DriverLargeHdd.isValidUuid(uuid));
        String label = DriverLargeHdd.getLabel(flashedHdd);
        assertNotNull(label);
        assertTrue("Label must be <= 16 chars, got: " + label, label.length() <= DriverLargeHdd.MAX_LABEL_LENGTH);
        assertEquals("alpine-riscv-202", label);
        assertEquals(qcow2InLib.getName(), DriverLargeHdd.getImageName(flashedHdd));

        // Verify committed .svhd file exists at <worldSave>/ocriscv/disks/<uuid>.svhd and matches SHA-256!
        File committedSvhd = new File(new File(new File(worldSaveDir, "ocriscv"), "disks"), uuid + ".svhd");
        assertTrue("Expected committed .svhd file at " + committedSvhd, committedSvhd.isFile());
        SparseDiskBlockBackend check = new SparseDiskBlockBackend(committedSvhd, HddTier.MB_128.getCapacityBytes(), true);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            for (int off = 0; off < 2 * 1024 * 1024; off += 65536) {
                check.read(off, buf, 0, 65536);
                md.update(buf, 0, 65536);
            }
            assertArrayEquals("Committed .svhd must match source qcow2 SHA-256", expectedSha, md.digest());
        } finally {
            check.close();
        }
    }

    @Test
    public void testCancelAndBlockBreakRollbackPreservesExistingSvhd() throws Exception {
        // Prepare a pre-existing HDD with a known UUID and pre-existing .svhd with sentinel payload
        ItemStack hdd = ItemLargeHdd.createStack(hddItem, HddTier.MB_128);
        String existingUuid = UUID.randomUUID()
            .toString();
        DriverLargeHdd.getOrCreateDataTag(hdd);
        net.minecraft.nbt.NBTTagCompound nodeTag = new net.minecraft.nbt.NBTTagCompound();
        nodeTag.setString(DriverLargeHdd.ADDRESS_TAG, existingUuid);
        DriverLargeHdd.getOrCreateDataTag(hdd)
            .setTag(DriverLargeHdd.NODE_TAG, nodeTag);
        DriverLargeHdd.setLabel(hdd, "precious_os");
        DriverLargeHdd.setImageName(hdd, "original.raw");

        File disksDir = new File(new File(worldSaveDir, "ocriscv"), "disks");
        disksDir.mkdirs();
        File existingSvhd = new File(disksDir, existingUuid + ".svhd");
        byte[] sentinel = "PRECIOUS-EXISTING-OS-DATA-DO-NOT-CORRUPT!".getBytes(StandardCharsets.US_ASCII);
        SparseDiskBlockBackend initBackend = new SparseDiskBlockBackend(
            existingSvhd,
            HddTier.MB_128.getCapacityBytes(),
            false);
        try {
            initBackend.write(0L, sentinel, 0, sentinel.length);
        } finally {
            initBackend.close();
        }
        byte[] originalSvhdBytes = readAllBytes(existingSvhd);

        // Create a 16 MiB raw image to overwrite with, then pause + abort mid-download!
        File overwriteImg = new File(disksConfigDir, "overwrite_16m.raw");
        createRichTestDisk(overwriteImg, 16 * 1024 * 1024);

        TileEntityDataDownloader te = new TileEntityDataDownloader();
        MockEnergy energy = new MockEnergy(TileEntityDataDownloader.START_COST, 8000.0D);
        te.setConnectorForTest(energy.createProxy());
        te.setInventorySlotContents(0, hdd);

        assertNull(te.startDownload(overwriteImg.getName()));
        // Immediately trigger block-break / unload abort!
        te.abortActiveDownloadForBreakOrUnload();
        assertFalse(te.isBusy());

        // Verify zero lingering .tmp files
        File[] files = disksDir.listFiles();
        assertNotNull(files);
        for (File f : files) {
            assertFalse("Stale .tmp file leaked after abort: " + f.getName(), f.getName().endsWith(".tmp"));
        }

        // Verify pre-existing .svhd is 100% byte-for-byte untouched and HDD NBT unchanged!
        assertArrayEquals("Pre-existing .svhd must remain 100% intact after abort", originalSvhdBytes, readAllBytes(existingSvhd));
        assertEquals("precious_os", DriverLargeHdd.getLabel(hdd));
        assertEquals("original.raw", DriverLargeHdd.getImageName(hdd));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testOcComponentCallbacksAndPacketsAndCoordinatedIds() throws Exception {
        // Verify coordinated IDs & Config version!
        assertEquals(4, OcRiscVGuiHandler.GUI_DATA_DOWNLOADER);
        assertEquals(11, OcRiscVNetwork.PACKET_ID_DATA_DOWNLOADER_ACTION);
        assertEquals(12, OcRiscVNetwork.PACKET_ID_DATA_DOWNLOADER_SYNC);
        assertEquals(6, OcRiscVConfig.CURRENT_CONFIG_VERSION);

        // Test OC component callbacks
        File smallRaw = new File(disksConfigDir, "cb_test.raw");
        createRichTestDisk(smallRaw, 128 * 1024);

        TileEntityDataDownloader te = new TileEntityDataDownloader();
        MockEnergy energy = new MockEnergy(8000.0D, 8000.0D);
        te.setConnectorForTest(energy.createProxy());
        te.setInventorySlotContents(0, ItemLargeHdd.createStack(hddItem, HddTier.MB_128));

        Object[] listed = te.listImages(null, null);
        assertEquals(1, listed.length);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) listed[0];
        assertEquals(1, rows.size());
        assertEquals("cb_test.raw", rows.get(0).get("name"));
        assertEquals("RAW", rows.get(0).get("format"));

        Object[] statusRes = te.getStatus(null, null);
        Map<String, Object> statusMap = (Map<String, Object>) statusRes[0];
        assertEquals(Boolean.FALSE, statusMap.get("busy"));
        assertEquals(Boolean.TRUE, statusMap.get("hasHdd"));

        Object[] cancelIdle = te.cancel(null, null);
        assertEquals(Boolean.FALSE, cancelIdle[0]);

        Object[] startRes = te.startDownload(null, mockStringArg("cb_test.raw"));
        assertEquals(Boolean.TRUE, startRes[0]);
        long deadline = System.currentTimeMillis() + 5000L;
        while (te.isBusy() && System.currentTimeMillis() < deadline) {
            te.updateEntity();
            Thread.sleep(10L);
        }
        assertFalse(te.isBusy());
        assertEquals("cb_test.raw", DriverLargeHdd.getImageName(te.getStackInSlot(0)));

        // Test PacketDataDownloaderAction wire round-trip & anti-DoS clamping
        StringBuilder hugeStr = new StringBuilder();
        for (int i = 0; i < 600; i++) {
            hugeStr.append('A');
        }
        PacketDataDownloaderAction actOut = new PacketDataDownloaderAction(
            PacketDataDownloaderAction.ACTION_START,
            10,
            64,
            -20,
            hugeStr.toString());
        ByteBuf buf = Unpooled.buffer();
        actOut.toBytes(buf);
        PacketDataDownloaderAction actIn = new PacketDataDownloaderAction();
        actIn.fromBytes(buf);
        assertEquals(PacketDataDownloaderAction.ACTION_START, actIn.getAction());
        assertEquals(10, actIn.getX());
        assertEquals(64, actIn.getY());
        assertEquals(-20, actIn.getZ());
        assertEquals(PacketDataDownloaderAction.MAX_IMAGE_NAME_LEN, actIn.getImageName().length());
        buf.release();

        // Test PacketDataDownloaderSync wire round-trip & oversized entry count anti-DoS protection
        List<PacketDataDownloaderSync.DiskImageInfo> infos = new ArrayList<PacketDataDownloaderSync.DiskImageInfo>();
        infos.add(new PacketDataDownloaderSync.DiskImageInfo("linux.qcow2", "QCOW2", 512L * 1024 * 1024, 12_345_678L, true, true, ""));
        infos.add(new PacketDataDownloaderSync.DiskImageInfo("bad.vhd", "VHD", 0L, 512L, false, false, "Checksum error"));
        PacketDataDownloaderSync syncOut = new PacketDataDownloaderSync(1, 2, 3, "linux.qcow2", "Downloading", infos);
        ByteBuf sbuf = Unpooled.buffer();
        syncOut.toBytes(sbuf);
        PacketDataDownloaderSync syncIn = new PacketDataDownloaderSync();
        syncIn.fromBytes(sbuf);
        assertEquals(1, syncIn.getX());
        assertEquals(2, syncIn.getY());
        assertEquals(3, syncIn.getZ());
        assertEquals("linux.qcow2", syncIn.getActiveImage());
        assertEquals("Downloading", syncIn.getStatus());
        assertEquals(2, syncIn.getImages().size());
        assertEquals("QCOW2", syncIn.getImages().get(0).formatBadge);
        assertTrue(syncIn.getImages().get(0).valid);
        assertFalse(syncIn.getImages().get(1).valid);
        assertEquals("Checksum error", syncIn.getImages().get(1).errorReason);
        sbuf.release();

        // Malicious sync packet claiming 999,999 entries must not OOM or throw
        ByteBuf evil = Unpooled.buffer();
        evil.writeInt(0);
        evil.writeInt(0);
        evil.writeInt(0);
        ByteBufUtils.writeUTF8String(evil, "");
        ByteBufUtils.writeUTF8String(evil, "evil");
        evil.writeInt(999_999);
        PacketDataDownloaderSync evilIn = new PacketDataDownloaderSync();
        evilIn.fromBytes(evil);
        assertEquals(0, evilIn.getImages().size());
        evil.release();
    }

    @Test
    public void testVdiUuidLinkageRejectionAndOrphanedTempFileCleanup() throws Exception {
        File secDir = new File(tempRoot, "vdi_linkage");
        secDir.mkdirs();

        // Build a valid standalone VDI via real qemu-img
        File baseRaw = new File(secDir, "base.raw");
        createRichTestDisk(baseRaw, 1024 * 1024);
        File validVdi = new File(secDir, "valid.vdi");
        runQemuImg("convert", "-f", "raw", "-O", "vdi", baseRaw.getAbsolutePath(), validVdi.getAbsolutePath());
        assertTrue("Standalone VDI must probe valid", VirtualDiskImageFactory.probe(validVdi).valid);

        // Patch non-zero uuidLinkage at offset 0x1A8 (keeping 0x1B8 all-zero) -> MUST be rejected!
        File badLinkageVdi = new File(secDir, "bad_linkage_0x1a8.vdi");
        byte[] linkageBytes = readAllBytes(validVdi);
        linkageBytes[0x1A8] = 0x5A;
        writeAllBytes(badLinkageVdi, linkageBytes);
        assertProbeRejected(badLinkageVdi, DiskImageFormat.VDI, "uuid");

        // Patch non-zero uuidParentModify at offset 0x1B8 (keeping 0x1A8 all-zero) -> MUST be rejected!
        File badParentModVdi = new File(secDir, "bad_parent_mod_0x1b8.vdi");
        byte[] parentModBytes = readAllBytes(validVdi);
        parentModBytes[0x1B8] = 0x3C;
        writeAllBytes(badParentModVdi, parentModBytes);
        assertProbeRejected(badParentModVdi, DiskImageFormat.VDI, "uuid");

        // Orphaned *.svhd.downloading.*.tmp sweep on server startup:
        // removes orphaned downloading temp files without touching live .svhd or unrelated files!
        File disksDir = new File(new File(worldSaveDir, "ocriscv"), "disks");
        disksDir.mkdirs();
        String uuid1 = UUID.randomUUID()
            .toString();
        String uuid2 = UUID.randomUUID()
            .toString();
        File liveSvhd = new File(disksDir, uuid1 + ".svhd");
        byte[] liveData = "LIVE-SVHD-DO-NOT-DELETE".getBytes(StandardCharsets.US_ASCII);
        writeAllBytes(liveSvhd, liveData);
        File unrelatedTmp = new File(disksDir, "unrelated.tmp");
        writeAllBytes(unrelatedTmp, new byte[] { 1, 2, 3 });
        File orphan1 = new File(disksDir, uuid1 + ".svhd.downloading.1.tmp");
        File orphan2 = new File(disksDir, uuid2 + ".svhd.downloading.42.tmp");
        writeAllBytes(orphan1, new byte[] { 9, 8, 7 });
        writeAllBytes(orphan2, new byte[] { 6, 5, 4 });

        int removed = TileEntityDataDownloader.cleanupOrphanedTempFiles();
        assertEquals("Expected exactly 2 orphaned downloading temp files removed", 2, removed);
        assertFalse("Orphan 1 must be deleted", orphan1.exists());
        assertFalse("Orphan 2 must be deleted", orphan2.exists());
        assertTrue("Live .svhd must remain untouched", liveSvhd.isFile());
        assertArrayEquals("Live .svhd contents must remain untouched", liveData, readAllBytes(liveSvhd));
        assertTrue("Unrelated .tmp file must remain untouched", unrelatedTmp.isFile());

        // Second sweep is a clean no-op
        assertEquals(0, TileEntityDataDownloader.cleanupOrphanedTempFiles());
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static void assertProbeRejected(File file, DiskImageFormat expectedFormat, String reasonSubstr) {
        DiskImageProbeResult res = VirtualDiskImageFactory.probe(file);
        assertFalse("Expected probe to reject " + file.getName(), res.valid);
        assertEquals("Expected format " + expectedFormat + " for " + file.getName(), expectedFormat, res.format);
        if (reasonSubstr != null && !reasonSubstr.isEmpty()) {
            assertTrue(
                "Expected error reason containing '" + reasonSubstr + "', got: " + res.errorReason,
                res.errorReason.toLowerCase().contains(reasonSubstr.toLowerCase()));
        }
        try {
            VirtualDiskImageReader r = VirtualDiskImageFactory.open(file);
            r.close();
            fail("Expected open() to throw IOException for " + file.getName());
        } catch (IOException expected) {
            // Expected
        }
    }

    private static byte[] createRichTestDisk(File file, int sizeBytes) throws Exception {
        byte[] data = new byte[sizeBytes];
        // Region 0: MBR/GPT-like header at 0
        byte[] hdr = "OCRISCV-TEST-DISK-HEADER-MBR-GPT-PARITY".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(hdr, 0, data, 0, hdr.length);
        data[510] = 0x55;
        data[511] = (byte) 0xAA;
        for (int i = 512; i < Math.min(sizeBytes, 128 * 1024); i++) {
            data[i] = (byte) ((i * 131 + 17) & 0xFF);
        }
        // Region 2: Repeating pattern at 4 MiB (if disk >= 5 MiB)
        if (sizeBytes >= 5 * 1024 * 1024) {
            for (int i = 0; i < 192 * 1024; i++) {
                data[4 * 1024 * 1024 + i] = (byte) ((i / 64) ^ (i & 0x1F));
            }
        }
        // Region 4: Deterministic random high-entropy block at 10 MiB (if disk >= 11 MiB)
        if (sizeBytes >= 11 * 1024 * 1024) {
            Random rng = new Random(0xC0FFEE1234567890L);
            byte[] rand = new byte[256 * 1024];
            rng.nextBytes(rand);
            System.arraycopy(rand, 0, data, 10 * 1024 * 1024, rand.length);
        }
        // Region 6: Backup GPT-like tail in final 64 KiB
        if (sizeBytes >= 128 * 1024) {
            byte[] tail = "EFI PART-BACKUP-GPT-FOOTER-PARITY-CHECK".getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(tail, 0, data, sizeBytes - 512, tail.length);
            data[sizeBytes - 1] = 0x7E;
        }
        writeAllBytes(file, data);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return md.digest(data);
    }

    private static void buildStreamOptimizedFooterVariant(File srcStreamVmdk, File dstFooterVmdk) throws IOException {
        byte[] src = readAllBytes(srcStreamVmdk);
        // Copy header into a 512-byte footer at EOF-1024 + 512-byte EOS marker at EOF-512,
        // and set header gdOffset (offset 56..63) to -1 so reader exercises the footer path!
        byte[] footer = Arrays.copyOfRange(src, 0, 512);
        byte[] out = new byte[src.length + 1024];
        System.arraycopy(src, 0, out, 0, src.length);
        for (int i = 56; i < 64; i++) {
            out[i] = (byte) 0xFF; // gdOffset = -1
        }
        System.arraycopy(footer, 0, out, src.length, 512);
        // Final 512 bytes = EOS marker (all zeros)
        writeAllBytes(dstFooterVmdk, out);
    }

    private static void recomputeVhdChecksum(byte[] buf, int off, int len, int csumRelOff) {
        int sum = 0;
        for (int i = 0; i < len; i++) {
            if (i >= csumRelOff && i < csumRelOff + 4) {
                continue;
            }
            sum += (buf[off + i] & 0xFF);
        }
        int csum = ~sum;
        buf[off + csumRelOff] = (byte) (csum >>> 24);
        buf[off + csumRelOff + 1] = (byte) (csum >>> 16);
        buf[off + csumRelOff + 2] = (byte) (csum >>> 8);
        buf[off + csumRelOff + 3] = (byte) csum;
    }

    private static void patchVhdxHeaderCrc(byte[] buf, int hdrOff) {
        // CRC32C Castagnoli over 4096 bytes with bytes 4..7 zeroed
        int crc = 0xFFFFFFFF;
        for (int i = 0; i < 4096; i++) {
            int b = (i >= 4 && i < 8) ? 0 : (buf[hdrOff + i] & 0xFF);
            crc ^= b;
            for (int bit = 0; bit < 8; bit++) {
                if ((crc & 1) != 0) {
                    crc = (crc >>> 1) ^ 0x82F63B78;
                } else {
                    crc >>>= 1;
                }
            }
        }
        int res = ~crc;
        buf[hdrOff + 4] = (byte) (res & 0xFF);
        buf[hdrOff + 5] = (byte) ((res >>> 8) & 0xFF);
        buf[hdrOff + 6] = (byte) ((res >>> 16) & 0xFF);
        buf[hdrOff + 7] = (byte) ((res >>> 24) & 0xFF);
    }

    private static void gzipCompress(File src, File dst) throws IOException {
        FileInputStream in = new FileInputStream(src);
        GZIPOutputStream out = new GZIPOutputStream(new FileOutputStream(dst));
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    out.write(buf, 0, n);
                }
            }
        } finally {
            in.close();
            out.close();
        }
    }

    private static void runQemuImg(String... args) throws Exception {
        List<String> cmd = new ArrayList<String>(args.length + 1);
        cmd.add(QEMU_IMG);
        for (String a : args) {
            cmd.add(a);
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        InputStream in = p.getInputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
        }
        int rc = p.waitFor();
        if (rc != 0) {
            fail("qemu-img failed (rc=" + rc + "): " + new String(out.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    private static byte[] readAllBytes(File file) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        try {
            byte[] data = new byte[(int) raf.length()];
            raf.readFully(data);
            return data;
        } finally {
            raf.close();
        }
    }

    private static void writeAllBytes(File file, byte[] data) throws IOException {
        FileOutputStream fos = new FileOutputStream(file);
        try {
            fos.write(data);
        } finally {
            fos.close();
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null) {
            return;
        }
        Path path = f.toPath();
        if (Files.isSymbolicLink(path)) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
                f.delete();
            }
            return;
        }
        if (!f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            f.delete();
        }
    }

    private static Arguments mockStringArg(final String value) {
        return (Arguments) Proxy.newProxyInstance(
            Arguments.class.getClassLoader(),
            new Class<?>[] { Arguments.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("checkString".equals(method.getName())) {
                        return value;
                    }
                    if ("count".equals(method.getName())) {
                        return Integer.valueOf(1);
                    }
                    return null;
                }
            });
    }

    private static final class MockEnergy {

        volatile double stored;
        final double capacity;
        final AtomicInteger removeCalls = new AtomicInteger();

        MockEnergy(double stored, double capacity) {
            this.stored = stored;
            this.capacity = capacity;
        }

        ComponentConnector createProxy() {
            return (ComponentConnector) Proxy.newProxyInstance(
                ComponentConnector.class.getClassLoader(),
                new Class<?>[] { ComponentConnector.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("localBuffer".equals(name) || "globalBuffer".equals(name)) {
                            return Double.valueOf(stored);
                        }
                        if ("localBufferSize".equals(name) || "globalBufferSize".equals(name)) {
                            return Double.valueOf(capacity);
                        }
                        if ("tryChangeBuffer".equals(name)) {
                            double delta = ((Double) args[0]).doubleValue();
                            if (delta < 0.0D) {
                                if (stored + delta < 0.0D) {
                                    return Boolean.FALSE;
                                }
                                stored += delta;
                                return Boolean.TRUE;
                            }
                            stored = Math.min(capacity, stored + delta);
                            return Boolean.TRUE;
                        }
                        if ("changeBuffer".equals(name)) {
                            double delta = ((Double) args[0]).doubleValue();
                            stored = Math.max(0.0D, Math.min(capacity, stored + delta));
                            return Double.valueOf(0.0D);
                        }
                        if ("remove".equals(name)) {
                            removeCalls.incrementAndGet();
                            return null;
                        }
                        if ("network".equals(name)) {
                            return null;
                        }
                        if ("save".equals(name) || "load".equals(name)) {
                            return null;
                        }
                        Class<?> ret = method.getReturnType();
                        if (ret == boolean.class) {
                            return Boolean.FALSE;
                        }
                        if (ret == int.class) {
                            return Integer.valueOf(0);
                        }
                        if (ret == double.class) {
                            return Double.valueOf(0.0D);
                        }
                        return null;
                    }
                });
        }
    }
}
