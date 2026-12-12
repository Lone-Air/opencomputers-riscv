package com.ocriscv.oc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.cpu.NativeCpuBridge;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.firmware.ElToritoGptScanner;
import com.ocriscv.firmware.UefiConstants;
import com.ocriscv.firmware.UefiFirmware;
import com.ocriscv.optical.Iso9660FileSystem;
import com.ocriscv.optical.ReadOnlyFileSystem;
import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.OcFloppyBlockBackend;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SbiHandler;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.SysconDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioBlockDevice;
import com.ocriscv.platform.VirtioScsiDevice;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Label;
import li.cil.oc.api.fs.Mode;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.ManagedEnvironment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;
import li.cil.oc.common.inventory.ComponentInventory;
import scala.Option;

/**
 * Comprehensive test suite for RISC-V VM Hard Drive (HDD) compatibility:
 * <ul>
 * <li>{@link SparseDiskBlockBackend} 4 GiB GPT-safe sparse storage, persistence, zero-reclamation &amp; bounds</li>
 * <li>{@link VirtioBlockDevice} RW sector I/O, {@code VIRTIO_BLK_T_FLUSH}, {@code VIRTIO_BLK_T_GET_ID}, and RO
 * enforcement</li>
 * <li>{@link RiscVArchitecture} auto-attachment of managed OC HDDs (both {@code BufferedFileSystem.fileRoot()} and
 * {@code ReadWriteFileSystem.root()}), unmanaged OC {@code "drive"} components, and exclusion of {@code tmpfs},
 * read-only discs, and tiny floppies</li>
 * <li>Direct UEFI boot from a GPT + FAT12 ESP sparse HDD without any CD-ROM</li>
 * <li>Guarded live Alpine ISO + 512 MiB Sparse HDD dual-VirtIO-Blk boot verification</li>
 * </ul>
 */
public class HddCompatTest {

    private static final int ISO_SECTOR = 2048;
    private static final int BLK_SECTOR = 512;
    private static final File REAL_ALPINE_ISO = new File(
        "/mnt/d/GT_New_Horizons_2.9.0_Server_Java_17-26/config/ocriscv/isos/alpine-standard-3.25.0-riscv64.iso");

    private File tempDir;

    @Before
    public void setUp() throws IOException {
        this.tempDir = Files.createTempDirectory("ocriscv_hdd_compat_test")
            .toFile();
    }

    @After
    public void tearDown() {
        deleteDir(this.tempDir);
    }

    @Test
    public void testSparseDisk4GiBEndsTinyHostFilePersistenceZeroReclaimAndBounds() throws Exception {
        final long capacity4GiB = 4L * 1024L * 1024L * 1024L;
        File svhdFile = new File(this.tempDir, "disk_4gb.svhd");

        byte[] primaryGptSector = new byte[BLK_SECTOR];
        Arrays.fill(primaryGptSector, (byte) 0x5A);
        writeAscii(primaryGptSector, 0, "MBR_PRIMARY_GPT_SECTOR_0");
        primaryGptSector[510] = 0x55;
        primaryGptSector[511] = (byte) 0xAA;

        byte[] backupGptSector = new byte[BLK_SECTOR];
        Arrays.fill(backupGptSector, (byte) 0xA5);
        writeAscii(backupGptSector, 0, "EFI PART_BACKUP_AT_4G_END");

        // 1. Create fresh 4 GiB sparse disk and verify unallocated reads return zeros with zero allocated chunks.
        SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhdFile, capacity4GiB, false);
        try {
            assertEquals(capacity4GiB, disk.getSizeBytes());
            assertFalse(disk.isReadOnly());
            assertEquals(0L, disk.getAllocatedChunkCount());

            byte[] probe = new byte[BLK_SECTOR];
            Arrays.fill(probe, (byte) 0x77);
            disk.read(0L, probe, 0, BLK_SECTOR);
            assertAllZero(probe);
            disk.read(2L * 1024L * 1024L * 1024L, probe, 0, BLK_SECTOR);
            assertAllZero(probe);
            disk.read(capacity4GiB - BLK_SECTOR, probe, 0, BLK_SECTOR);
            assertAllZero(probe);
            assertEquals(0L, disk.getAllocatedChunkCount());

            // 2. Write MBR/GPT primary at offset 0 AND GPT backup at 4 GiB - 512 B.
            disk.write(0L, primaryGptSector, 0, BLK_SECTOR);
            disk.write(capacity4GiB - BLK_SECTOR, backupGptSector, 0, BLK_SECTOR);
            disk.flush();

            assertEquals(2L, disk.getAllocatedChunkCount());
            long hostBytes = svhdFile.length();
            assertTrue(
                "Expected 4 GiB GPT-written sparse disk host file < 256 KiB, got " + hostBytes + " bytes",
                hostBytes < 256L * 1024L);

            // 3. Writing all zeros to an unallocated region must NOT allocate a chunk or grow the file.
            disk.write(1024L * 1024L * 1024L, new byte[65536], 0, 65536);
            assertEquals(2L, disk.getAllocatedChunkCount());
            assertEquals(hostBytes, svhdFile.length());

            // 4. Verify exact readback across primary, middle, and backup regions.
            byte[] readPrimary = new byte[BLK_SECTOR];
            byte[] readBackup = new byte[BLK_SECTOR];
            disk.read(0L, readPrimary, 0, BLK_SECTOR);
            disk.read(capacity4GiB - BLK_SECTOR, readBackup, 0, BLK_SECTOR);
            assertArrayEquals(primaryGptSector, readPrimary);
            assertArrayEquals(backupGptSector, readBackup);

            // 5. Verify overflow-safe bounds checks.
            assertReadThrows(disk, -1L, 512);
            assertReadThrows(disk, capacity4GiB, 1);
            assertReadThrows(disk, capacity4GiB - 256L, 512);
            assertWriteThrows(disk, -512L, 512);
            assertWriteThrows(disk, capacity4GiB - 100L, 512);
        } finally {
            disk.close();
        }

        // Reading or writing after close must throw IOException.
        assertReadThrows(disk, 0L, 512);
        assertWriteThrows(disk, 0L, 512);

        // 6. Reopen persisted 4 GiB sparse disk and verify exact data persistence & all-zero reclamation.
        SparseDiskBlockBackend reopened = new SparseDiskBlockBackend(svhdFile, capacity4GiB, false);
        try {
            assertEquals(capacity4GiB, reopened.getSizeBytes());
            assertEquals(2L, reopened.getAllocatedChunkCount());

            byte[] readPrimary = new byte[BLK_SECTOR];
            byte[] readBackup = new byte[BLK_SECTOR];
            reopened.read(0L, readPrimary, 0, BLK_SECTOR);
            reopened.read(capacity4GiB - BLK_SECTOR, readBackup, 0, BLK_SECTOR);
            assertArrayEquals(primaryGptSector, readPrimary);
            assertArrayEquals(backupGptSector, readBackup);

            long sizeBeforeZero = svhdFile.length();
            reopened.write(capacity4GiB - BLK_SECTOR, new byte[BLK_SECTOR], 0, BLK_SECTOR);
            reopened.flush();
            assertEquals("All-zero chunk must be reclaimed", 1L, reopened.getAllocatedChunkCount());
            assertTrue(
                "Host file should shrink after tail chunk reclamation (before=" + sizeBeforeZero
                    + ", after="
                    + svhdFile.length()
                    + ")",
                svhdFile.length() < sizeBeforeZero);

            byte[] zeroCheck = new byte[BLK_SECTOR];
            Arrays.fill(zeroCheck, (byte) 0x11);
            reopened.read(capacity4GiB - BLK_SECTOR, zeroCheck, 0, BLK_SECTOR);
            assertAllZero(zeroCheck);
        } finally {
            reopened.close();
        }

        // 7. Read-only reopen rejects writes while allowing reads.
        SparseDiskBlockBackend roDisk = new SparseDiskBlockBackend(svhdFile, capacity4GiB, true);
        try {
            assertTrue(roDisk.isReadOnly());
            byte[] readPrimary = new byte[BLK_SECTOR];
            roDisk.read(0L, readPrimary, 0, BLK_SECTOR);
            assertArrayEquals(primaryGptSector, readPrimary);
            assertWriteThrows(roDisk, 0L, 512);
        } finally {
            roDisk.close();
        }
    }

    @Test
    public void testSparseDiskLruCacheEvictionZeroReclaimAndCoalescedVsStrictDurability() throws Exception {
        final long capacity64MiB = 64L * 1024L * 1024L;
        final int chunkSize = SparseDiskBlockBackend.DEFAULT_CHUNK_SIZE;
        File svhdFile = new File(this.tempDir, "lru_cache_test.svhd");

        // 1. Small LRU cache (4 chunks) to thoroughly test dirty eviction + cache hits + partial zero-reclaim!
        SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhdFile, capacity64MiB, false, 4);
        disk.setFlushModeOverride(OcRiscVConfig.DISK_FLUSH_MODE_STRICT);
        try {
            // Write 8 distinct chunks (forcing 4 dirty/clean LRU evictions) and mutate chunks repeatedly.
            for (int c = 0; c < 8; c++) {
                byte[] sector = new byte[BLK_SECTOR];
                Arrays.fill(sector, (byte) (0x20 + c));
                disk.write((long) c * chunkSize + 1024L, sector, 0, BLK_SECTOR);
            }
            assertEquals(8L, disk.getAllocatedChunkCount());
            assertTrue("Cache must stay bounded at maxCacheChunks=4", disk.getCachedChunkCount() <= 4);

            // Repeated reads & partial writes on hot chunk 7 should hit LRU cache!
            long hitsBefore = disk.getCacheHitCount();
            byte[] checkBuf = new byte[BLK_SECTOR];
            for (int i = 0; i < 10; i++) {
                disk.read(7L * chunkSize + 1024L, checkBuf, 0, BLK_SECTOR);
                assertEquals((byte) (0x20 + 7), checkBuf[0]);
            }
            assertTrue("Expected LRU cache hits on hot chunk reads", disk.getCacheHitCount() >= hitsBefore + 10L);

            // Partial zero-overwrite of chunk 7 (only non-zero range was [1024..1536)) must immediately
            // reclaim chunk 7 using cached non-zero byte counter without corrupting chunk 6!
            disk.write(7L * chunkSize + 1024L, new byte[BLK_SECTOR], 0, BLK_SECTOR);
            assertEquals(
                "Partial zero-overwrite clearing last non-zero bytes must reclaim chunk",
                7L,
                disk.getAllocatedChunkCount());

            // In STRICT mode: dirty flush increments syncCount, subsequent clean flush is O(1) no-op!
            long syncsBefore = disk.getSyncCount();
            assertTrue(disk.isDirty());
            disk.flush();
            assertEquals("STRICT dirty flush must invoke FD.sync() once", syncsBefore + 1L, disk.getSyncCount());
            assertFalse("Backend must be clean after STRICT flush", disk.isDirty());
            disk.flush();
            assertEquals("Clean flush must be an O(1) no-op without FD.sync()", syncsBefore + 1L, disk.getSyncCount());

            // Switch to COALESCED mode: guest flush() writes dirty cached chunks to OS page cache
            // without blocking on immediate synchronous FD.sync(), while flushSync()/close() syncs!
            disk.setFlushModeOverride(OcRiscVConfig.DISK_FLUSH_MODE_COALESCED);
            byte[] coalescedMarker = new byte[BLK_SECTOR];
            Arrays.fill(coalescedMarker, (byte) 0x5E);
            disk.write(2L * chunkSize + 4096L, coalescedMarker, 0, BLK_SECTOR);
            assertTrue(disk.isDirty());
            long syncsBeforeCoalesced = disk.getSyncCount();
            disk.flush(); // Writes dirty chunk to OS page cache + schedules background sync
            // Verify immediate flushSync() guarantees synchronous durability on demand (used by save/shutdown).
            disk.flushSync();
            assertTrue("flushSync() must ensure FD.sync() ran", disk.getSyncCount() >= syncsBeforeCoalesced + 1L);
            assertFalse(disk.isDirty());
        } finally {
            disk.close();
        }
        assertEquals("close() must release LRU cache memory", 0, disk.getCachedChunkCount());

        // 2. Reopen persisted .svhd (proving 100% on-disk binary format compatibility) and verify all chunks!
        SparseDiskBlockBackend reopened = new SparseDiskBlockBackend(svhdFile, capacity64MiB, false);
        try {
            assertEquals(7L, reopened.getAllocatedChunkCount());
            assertFalse("Freshly reopened existing .svhd starts clean", reopened.isDirty());
            // Clean flush right after reopen must be an O(1) no-op.
            reopened.flush();
            assertEquals(0L, reopened.getSyncCount());

            byte[] buf = new byte[BLK_SECTOR];
            for (int c = 0; c < 7; c++) {
                reopened.read((long) c * chunkSize + 1024L, buf, 0, BLK_SECTOR);
                assertEquals("Chunk " + c + " evicted data must match", (byte) (0x20 + c), buf[0]);
            }
            reopened.read(2L * chunkSize + 4096L, buf, 0, BLK_SECTOR);
            assertEquals("Coalesced write flushed on close/flushSync must persist", (byte) 0x5E, buf[0]);
            reopened.read(7L * chunkSize + 1024L, buf, 0, BLK_SECTOR);
            assertAllZero(buf);
        } finally {
            reopened.close();
        }
    }

    @Test
    public void testVirtioBlockDeviceRwFlushAndRoRejectionWithSparseBackend() throws Exception {
        final long capacity512MiB = 512L * 1024L * 1024L;
        final long lastSector = (capacity512MiB / BLK_SECTOR) - 1L;
        File svhdFile = new File(this.tempDir, "virtio_rw_512m.svhd");

        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 256 * 1024);
        PlicDevice plic = new PlicDevice();
        SparseDiskBlockBackend sparse = new SparseDiskBlockBackend(svhdFile, capacity512MiB, false);
        try {
            VirtioBlockDevice vblk = new VirtioBlockDevice(1, ram, plic, sparse);
            assertEquals(VirtioBlockDevice.BASE_ADDR + VirtioBlockDevice.STRIDE, vblk.getBaseAddress());
            assertEquals(VirtioBlockDevice.BASE_IRQ + 1, vblk.getIrqNumber());

            // Check features: FLUSH enabled, RO disabled, VERSION_1 enabled.
            vblk.write32(VirtioBlockDevice.REG_DEVICE_FEATURES_SEL, 0);
            int featsLo = vblk.read32(VirtioBlockDevice.REG_DEVICE_FEATURES);
            assertTrue((featsLo & (int) VirtioBlockDevice.VIRTIO_BLK_F_FLUSH) != 0);
            assertEquals(0, featsLo & (int) VirtioBlockDevice.VIRTIO_BLK_F_RO);
            vblk.write32(VirtioBlockDevice.REG_DEVICE_FEATURES_SEL, 1);
            assertEquals(1, vblk.read32(VirtioBlockDevice.REG_DEVICE_FEATURES));

            // Check 64-bit sector capacity in config space.
            long cfgSectors = vblk.read64(VirtioBlockDevice.REG_CONFIG_BASE);
            assertEquals(capacity512MiB / BLK_SECTOR, cfgSectors);

            long base = ram.getBaseAddress();
            long descAddr = base + 0x1000L;
            long availAddr = base + 0x2000L;
            long usedAddr = base + 0x3000L;
            long hdrAddr = base + 0x4000L;
            long dataOutAddr = base + 0x5000L;
            long dataInAddr = base + 0x6000L;
            long statusAddr = base + 0x7000L;

            setupVirtqueue(vblk, descAddr, availAddr, usedAddr, 16);

            // 1. Write sector 0 and last sector (512 MiB - 512 B) via VIRTIO_BLK_T_OUT.
            byte[] sec0Payload = new byte[BLK_SECTOR];
            writeAscii(sec0Payload, 0, "VIRTIO_SECTOR_ZERO_RW_OK");
            ram.writeBytes(dataOutAddr, sec0Payload);
            int availIdx = 0;
            availIdx = submitVirtioReq(
                ram,
                vblk,
                descAddr,
                availAddr,
                availIdx,
                hdrAddr,
                VirtioBlockDevice.VIRTIO_BLK_T_OUT,
                0L,
                dataOutAddr,
                BLK_SECTOR,
                false,
                statusAddr);
            assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(statusAddr) & 0xFF);
            assertTrue(plic.isIrqPending(vblk.getIrqNumber()));
            vblk.write32(VirtioBlockDevice.REG_INTERRUPT_ACK, 1);
            assertFalse(plic.isIrqPending(vblk.getIrqNumber()));

            byte[] lastSecPayload = new byte[BLK_SECTOR];
            writeAscii(lastSecPayload, 0, "VIRTIO_LAST_SECTOR_512M");
            ram.writeBytes(dataOutAddr, lastSecPayload);
            availIdx = submitVirtioReq(
                ram,
                vblk,
                descAddr,
                availAddr,
                availIdx,
                hdrAddr,
                VirtioBlockDevice.VIRTIO_BLK_T_OUT,
                lastSector,
                dataOutAddr,
                BLK_SECTOR,
                false,
                statusAddr);
            assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(statusAddr) & 0xFF);

            // 2. Submit VIRTIO_BLK_T_FLUSH (2-descriptor chain: header -> status).
            ram.write32(hdrAddr, VirtioBlockDevice.VIRTIO_BLK_T_FLUSH);
            ram.write64(hdrAddr + 8L, 0L);
            ram.write8(statusAddr, 0xFF);
            writeDesc(ram, descAddr, 0, hdrAddr, 16, VirtioBlockDevice.VRING_DESC_F_NEXT, 1);
            writeDesc(ram, descAddr, 1, statusAddr, 1, VirtioBlockDevice.VRING_DESC_F_WRITE, 0);
            ram.write16(availAddr + 4L + (long) (availIdx % 16) * 2L, 0);
            availIdx++;
            ram.write16(availAddr + 2L, availIdx);
            vblk.write32(VirtioBlockDevice.REG_QUEUE_NOTIFY, 0);
            assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(statusAddr) & 0xFF);

            // 3. Read back sector 0 and last sector via VIRTIO_BLK_T_IN.
            availIdx = submitVirtioReq(
                ram,
                vblk,
                descAddr,
                availAddr,
                availIdx,
                hdrAddr,
                VirtioBlockDevice.VIRTIO_BLK_T_IN,
                0L,
                dataInAddr,
                BLK_SECTOR,
                true,
                statusAddr);
            assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(statusAddr) & 0xFF);
            assertArrayEquals(sec0Payload, ram.readBytes(dataInAddr, BLK_SECTOR));

            availIdx = submitVirtioReq(
                ram,
                vblk,
                descAddr,
                availAddr,
                availIdx,
                hdrAddr,
                VirtioBlockDevice.VIRTIO_BLK_T_IN,
                lastSector,
                dataInAddr,
                BLK_SECTOR,
                true,
                statusAddr);
            assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(statusAddr) & 0xFF);
            assertArrayEquals(lastSecPayload, ram.readBytes(dataInAddr, BLK_SECTOR));

            // 4. Verify VIRTIO_BLK_T_GET_ID reports slot-specific device ID.
            submitVirtioReq(
                ram,
                vblk,
                descAddr,
                availAddr,
                availIdx,
                hdrAddr,
                VirtioBlockDevice.VIRTIO_BLK_T_GET_ID,
                0L,
                dataInAddr,
                20,
                true,
                statusAddr);
            assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_OK, ram.read8(statusAddr) & 0xFF);
            String blkId = new String(ram.readBytes(dataInAddr, 20), StandardCharsets.US_ASCII).trim();
            assertTrue("Expected ocriscv-vblk1, got: " + blkId, blkId.startsWith("ocriscv-vblk1"));

            // 5. Verify RO device rejects OUT cleanly.
            VirtioBlockDevice.MemoryBlockBackend roCd = new VirtioBlockDevice.MemoryBlockBackend(4096, true);
            VirtioBlockDevice roDev = new VirtioBlockDevice(0, ram, plic, roCd);
            roDev.write32(VirtioBlockDevice.REG_DEVICE_FEATURES_SEL, 0);
            assertTrue(
                (roDev.read32(VirtioBlockDevice.REG_DEVICE_FEATURES) & (int) VirtioBlockDevice.VIRTIO_BLK_F_RO) != 0);
            long roAvail = base + 0x9000L;
            long roUsed = base + 0xA000L;
            setupVirtqueue(roDev, descAddr, roAvail, roUsed, 16);
            submitVirtioReq(
                ram,
                roDev,
                descAddr,
                roAvail,
                0,
                hdrAddr,
                VirtioBlockDevice.VIRTIO_BLK_T_OUT,
                0L,
                dataOutAddr,
                BLK_SECTOR,
                false,
                statusAddr);
            assertEquals(VirtioBlockDevice.VIRTIO_BLK_S_UNSUPP, ram.read8(statusAddr) & 0xFF);
            assertEquals(0, roCd.getData()[0]);
        } finally {
            sparse.close();
        }
    }

    @Test
    public void testRiscVArchitectureAutoAttachesManagedAndUnmanagedHddsAndExcludesTmpfsAndFloppies() throws Exception {
        // Build a synthetic bootable ISO CD-ROM so UEFI boots and lists all attached block devices in POST.
        byte[] efiApp = buildMinimalUefiPrintAndShutdownPe("MULTI-DRIVE-OK\r\n");
        byte[] fat12Esp = buildMinimalFat12Esp("bootriscv64.efi", efiApp);
        byte[] isoBytes = buildHybridElToritoGptIso(fat12Esp);
        File isoFile = new File(this.tempDir, "boot_cd.iso");
        writeFileBytes(isoFile, isoBytes);

        File worldSave = new File(this.tempDir, "world_save");
        File ocSaveDir = new File(worldSave, "opencomputers");
        assertTrue(ocSaveDir.mkdirs());

        String hddBufferedUuid = "11111111-2222-3333-4444-555555555555";
        String hdd4gUuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
        String floppyUuid = "66666666-7777-8888-9999-000000000000";
        String roDiskUuid = "77777777-8888-9999-aaaa-bbbbbbbbbbbb";
        String tmpfsUuid = "tmpfs000-0000-0000-0000-000000000001";
        String unmanagedRwUuid = "99999999-1111-2222-3333-444444444444";
        String unmanagedRoUuid = "88888888-1111-2222-3333-444444444444";

        // Buffered HDD save dir intentionally does NOT exist on host disk yet (brand new empty OC HDD!).
        File bufferedHddDir = new File(ocSaveDir, hddBufferedUuid);
        assertFalse(bufferedHddDir.exists());

        File hdd4gDir = new File(ocSaveDir, hdd4gUuid);
        assertTrue(hdd4gDir.mkdirs());
        File floppyDir = new File(ocSaveDir, floppyUuid);
        assertTrue(floppyDir.mkdirs());
        File roDiskDir = new File(ocSaveDir, roDiskUuid);
        assertTrue(roDiskDir.mkdirs());
        File unmanagedSaveFile = new File(ocSaveDir, unmanagedRwUuid);

        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        Iso9660FileSystem isoFs = new Iso9660FileSystem(isoFile);
        try {
            MultiDriveSimEnv env = new MultiDriveSimEnv(tmpfsUuid);
            // Slot 0: Optical CD-ROM (RO)
            env.addFilesystem("fs-cdrom", new ReadOnlyFileSystem(isoFs), "boot_cd");
            // Slot 1: Managed Buffered OC HDD (512 MiB, brand new empty dir, fileRoot() method)
            env.addFilesystem(
                hddBufferedUuid,
                new FakeBufferedOcFs(bufferedHddDir, 512L * 1024L * 1024L, false),
                "alpine-hdd");
            // Slot 2: Managed 4 GiB Large HDD (root() method)
            env.addFilesystem(
                hdd4gUuid,
                new FakeReadWriteOcFs(hdd4gDir, 4L * 1024L * 1024L * 1024L, false),
                "linux-4g");
            // Excluded: Volatile tmpfs (512 KiB / even if 4 MiB)
            env.addFilesystem(tmpfsUuid, new FakeRamFileSystem(4L * 1024L * 1024L), "tmpfs");
            // Excluded: Tiny writable floppy (512 KiB < 1 MiB)
            env.addFilesystem(floppyUuid, new FakeBufferedOcFs(floppyDir, 512L * 1024L, false), "floppy512k");
            // Excluded: Read-only 4 MiB ROM/loot disk
            env.addFilesystem(roDiskUuid, new FakeReadWriteOcFs(roDiskDir, 4L * 1024L * 1024L, true), "openos-ro");
            // Slot 3: Unmanaged RW OC "drive" (2 MiB)
            FakeUnmanagedOcDrive rwDrive = new FakeUnmanagedOcDrive(
                2 * 1024 * 1024,
                false,
                "raw-hdd",
                unmanagedSaveFile);
            env.addDrive(unmanagedRwUuid, rwDrive);
            // Slot 4: Unmanaged Locked/RO OC "drive" (1 MiB)
            FakeUnmanagedOcDrive roDrive = new FakeUnmanagedOcDrive(1024 * 1024, true, "locked-drv", null);
            env.addDrive(unmanagedRoUuid, roDrive);

            RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());

            ExecutionResult res = runUntilStop(arch, 60);
            assertTrue("Expected clean UEFI shutdown, got: " + describe(res), res instanceof ExecutionResult.Shutdown);
            assertTrue(arch.isLinuxMode());

            // Unified storage bus:
            // - 4 VirtIO-Blk boot HDDs (/dev/vda..vdd): 512M HDD, 4G HDD, 2M RW drive, 1M RO drive
            // - VirtIO-SCSI target 0 (/dev/sr0): CD-ROM ISO
            // - VirtIO-SCSI targets 8..9 (/dev/sda..sdb): 512K RW floppy & RO loot floppy (tmpfs still excluded!)
            assertEquals(
                "Expected 4 VirtIO-Blk HDD devices (boot HDDs never shifted by CD/floppies)",
                4,
                arch.getVirtioBlockCount());
            assertNotNull("Expected VirtioScsiDevice attached", arch.getVirtioScsi());

            VirtioBlockDevice hdd0 = arch.getVirtioBlock(0);
            VirtioBlockDevice hdd1 = arch.getVirtioBlock(1);
            VirtioBlockDevice hdd2 = arch.getVirtioBlock(2);
            VirtioBlockDevice hdd3 = arch.getVirtioBlock(3);

            VirtioScsiDevice scsi = arch.getVirtioScsi();
            assertEquals("Expected 3 SCSI targets (1 optical + 2 floppies)", 3, scsi.getAttachedTargetCount());
            assertNotNull(scsi.getBackend(VirtioScsiDevice.OPTICAL_TARGET_START));
            assertTrue(
                scsi.getBackend(VirtioScsiDevice.OPTICAL_TARGET_START)
                    .isReadOnly());

            assertTrue(hdd0.getBackend() instanceof SparseDiskBlockBackend);
            assertFalse(
                hdd0.getBackend()
                    .isReadOnly());
            assertEquals(
                512L * 1024L * 1024L,
                hdd0.getBackend()
                    .getSizeBytes());

            assertTrue(hdd1.getBackend() instanceof SparseDiskBlockBackend);
            assertFalse(
                hdd1.getBackend()
                    .isReadOnly());
            assertEquals(
                4L * 1024L * 1024L * 1024L,
                hdd1.getBackend()
                    .getSizeBytes());

            // Deterministic UUID ordering places unmanagedRoUuid ("88888888-...") before unmanagedRwUuid ("99999999-...").
            assertTrue(
                hdd2.getBackend()
                    .isReadOnly());
            assertEquals(
                1024L * 1024L,
                hdd2.getBackend()
                    .getSizeBytes());

            assertFalse(
                hdd3.getBackend()
                    .isReadOnly());
            assertEquals(
                2L * 1024L * 1024L,
                hdd3.getBackend()
                    .getSizeBytes());

            assertTrue(scsi.getBackend(VirtioScsiDevice.FLOPPY_TARGET_START) instanceof OcFloppyBlockBackend);
            assertFalse(
                scsi.getBackend(VirtioScsiDevice.FLOPPY_TARGET_START)
                    .isReadOnly());
            assertTrue(scsi.getBackend(VirtioScsiDevice.FLOPPY_TARGET_START + 1) instanceof OcFloppyBlockBackend);
            assertTrue(
                scsi.getBackend(VirtioScsiDevice.FLOPPY_TARGET_START + 1)
                    .isReadOnly());

            // Verify .svhd files live in <worldSave>/ocriscv/disks/<uuid>.svhd (outside opencomputers/<uuid>!).
            File expectedSvhd1 = new File(new File(new File(worldSave, "ocriscv"), "disks"), hddBufferedUuid + ".svhd");
            File expectedSvhd2 = new File(new File(new File(worldSave, "ocriscv"), "disks"), hdd4gUuid + ".svhd");
            assertTrue("Expected sparse HDD 1 at " + expectedSvhd1, expectedSvhd1.isFile());
            assertTrue("Expected sparse HDD 2 at " + expectedSvhd2, expectedSvhd2.isFile());
            assertFalse("Brand-new OC save dir must not be polluted", bufferedHddDir.exists());
            assertEquals("Existing OC save dir must not be polluted", 0, hdd4gDir.list().length);

            // Verify tmpfs, 512 KiB floppy, and RO disk did NOT provision sparse images.
            File disksDir = new File(new File(worldSave, "ocriscv"), "disks");
            assertFalse(new File(disksDir, tmpfsUuid + ".svhd").exists());
            assertFalse(new File(disksDir, floppyUuid + ".svhd").exists());
            assertFalse(new File(disksDir, roDiskUuid + ".svhd").exists());

            // Verify POST banner lists every attached drive with type, label/UUID, and real size.
            String screen = arch.getConsoleBridge()
                .getScreenText();
            assertTrue("POST missing SCSI0 CD-ROM:\n" + screen, screen.contains("SCSI0: [CD-ROM]"));
            assertTrue("POST missing VirtIO0 512 MiB RW HDD:\n" + screen, screen.contains("VirtIO0: [HDD]"));
            assertTrue("POST missing alpine-hdd (512 MiB, RW):\n" + screen, screen.contains("512 MiB, RW"));
            assertTrue("POST missing linux-4g (4096 MiB, RW):\n" + screen, screen.contains("4096 MiB, RW"));
            assertTrue("POST missing raw-hdd (2 MiB, RW):\n" + screen, screen.contains("2 MiB, RW"));
            assertTrue("POST missing locked-drv (1 MiB, RO):\n" + screen, screen.contains("1 MiB, RO"));
            assertTrue("POST missing EFI app output:\n" + screen, screen.contains("MULTI-DRIVE-OK"));

            // Verify writing through unmanaged drive backend updates Drive.data() and flushes to savePath!
            byte[] marker = "UNMANAGED_DRIVE_PERSIST".getBytes(StandardCharsets.US_ASCII);
            hdd3.getBackend()
                .write(512L, marker, 0, marker.length);
            hdd3.getBackend()
                .flush();
            assertArrayEquals(marker, Arrays.copyOfRange(rwDrive.data(), 512, 512 + marker.length));
            assertTrue("Expected unmanaged drive savePath persisted", unmanagedSaveFile.isFile());
            byte[] savedDiskBytes = Files.readAllBytes(unmanagedSaveFile.toPath());
            assertArrayEquals(marker, Arrays.copyOfRange(savedDiskBytes, 512, 512 + marker.length));

            // Close architecture -> all FDs and backends closed cleanly.
            VirtioBlockDevice.BlockBackend svhdBackendRef = hdd0.getBackend();
            VirtioBlockDevice.BlockBackend driveBackendRef = hdd3.getBackend();
            arch.close();
            assertEquals(0, arch.getVirtioBlockCount());
            assertReadThrows(svhdBackendRef, 0L, 512);
            assertReadThrows(driveBackendRef, 0L, 512);
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
            isoFs.close();
        }
    }

    @Test
    public void testUefiBootsDirectlyFromBootableGptSparseHddWithoutCdrom() throws Exception {
        File worldSave = new File(this.tempDir, "hdd_boot_world");
        File ocSaveDir = new File(worldSave, "opencomputers");
        assertTrue(ocSaveDir.mkdirs());

        String hddUuid = "deadbeef-1234-5678-9abc-def012345678";
        File hddOcDir = new File(ocSaveDir, hddUuid);
        File svhdFile = RiscVArchitecture.resolveSparseHddFile(hddOcDir, hddUuid);
        assertNotNull(svhdFile);

        // Pre-populate a 512 MiB GPT-partitioned SparseDiskBlockBackend with a FAT12 ESP + RV64 PE32+ EFI binary.
        final long diskSize512MiB = 512L * 1024L * 1024L;
        byte[] efiApp = buildMinimalUefiPrintAndShutdownPe("HDD-UEFI-BOOT-OK\r\n");
        byte[] fat12Esp = buildMinimalFat12Esp("bootriscv64.efi", efiApp);
        populateGptBootableSparseDisk(svhdFile, diskSize512MiB, fat12Esp);

        assertTrue(
            "Bootable 512 MiB GPT sparse HDD should remain tiny (< 512 KiB), got " + svhdFile.length(),
            svhdFile.length() < 512L * 1024L);

        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            // Attach ONLY the managed OC HDD (NO CD-ROM at all!) and boot via RiscVArchitecture.
            MultiDriveSimEnv env = new MultiDriveSimEnv(null);
            env.addFilesystem(hddUuid, new FakeBufferedOcFs(hddOcDir, diskSize512MiB, false), "alpine-sys");

            RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());

            ExecutionResult res = runUntilStop(arch, 60);
            assertTrue(
                "Expected clean UEFI shutdown booting from HDD, got: " + describe(res),
                res instanceof ExecutionResult.Shutdown);
            assertFalse(((ExecutionResult.Shutdown) res).reboot);
            assertTrue(arch.isLinuxMode());
            assertEquals(1, arch.getVirtioBlockCount());
            assertNotNull(arch.getUefiFirmware());

            String screen = arch.getConsoleBridge()
                .getScreenText();
            assertTrue("Expected VirtIO0 [HDD] in POST banner:\n" + screen, screen.contains("VirtIO0: [HDD]"));
            assertTrue("Expected alpine-sys (512 MiB, RW) in POST:\n" + screen, screen.contains("512 MiB, RW"));
            assertTrue(
                "Expected UEFI boot from HDD /EFI/BOOT/BOOTRISCV64.EFI:\n" + screen,
                screen.contains("Booting UEFI: alpine-sys"));
            assertTrue(
                "Expected EFI binary output 'HDD-UEFI-BOOT-OK':\n" + screen,
                screen.contains("HDD-UEFI-BOOT-OK"));

            arch.close();
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    /**
     * Guarded live integration test booting real unmodified {@code alpine-standard-3.25.0-riscv64.iso}
     * at {@code VirtIO0} ({@code /dev/vda}, CD-ROM) alongside an attached 512 MiB {@link SparseDiskBlockBackend}
     * HDD at {@code VirtIO1} ({@code /dev/vdb}, RW) under TCG-JIT v2.
     */
    @Test
    public void testLiveAlpineIsoWithAttached512MiBSparseHdd() throws Exception {
        Assume.assumeTrue("Real Alpine ISO not present on host", REAL_ALPINE_ISO.isFile());
        Assume.assumeTrue("Native TCG-JIT v2 not available on host", NativeLoader.isAvailable());

        int ramSize = 256 * 1024 * 1024;
        long hddCapacity = 512L * 1024L * 1024L;
        File hddFile = new File(this.tempDir, "live_alpine_512m.svhd");

        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, ramSize);
        NativeExecutionSession nativeSession = new NativeExecutionSession(ram.getBaseAddress(), ram.getSize());
        VirtioBlockDevice.FileBlockBackend isoBackend = new VirtioBlockDevice.FileBlockBackend(REAL_ALPINE_ISO, true);
        SparseDiskBlockBackend hddBackend = new SparseDiskBlockBackend(hddFile, hddCapacity, false);

        try {
            nativeSession.setJitEnabled(true);
            ram.attachNativeHandle(nativeSession.getHandle());

            PhysicalBus bus = new PhysicalBus(ram);
            SysconDevice syscon = new SysconDevice();
            ClintDevice clint = new ClintDevice();
            PlicDevice plic = new PlicDevice();
            Uart16550Device uart = new Uart16550Device(plic);
            SbiHandler sbi = new SbiHandler(clint, uart);
            VirtioBlockDevice vblk0 = new VirtioBlockDevice(0, ram, plic, isoBackend);
            VirtioBlockDevice vblk1 = new VirtioBlockDevice(1, ram, plic, hddBackend);

            bus.registerDevice(syscon);
            bus.registerDevice(clint);
            bus.registerDevice(plic);
            bus.registerDevice(uart);
            bus.registerDevice(vblk0);
            bus.registerDevice(vblk1);

            RiscVCpu cpu = new RiscVCpu(bus);
            clint.attachCsrs(cpu.getCsrs());

            List<UefiFirmware.DriveDescriptor> drives = Arrays.asList(
                new UefiFirmware.DriveDescriptor(0, isoBackend, true, REAL_ALPINE_ISO.getName()),
                new UefiFirmware.DriveDescriptor(1, hddBackend, false, "OC-HDD-512M"));
            UefiFirmware.BootCandidate cand = UefiFirmware.findBootableEfi(drives);
            assertNotNull("Real Alpine ISO must be detected as UEFI-bootable", cand);
            assertEquals("CD-ROM slot 0 must boot first when present", 0, cand.drive.slotIndex);

            UefiFirmware uefi = UefiFirmware.boot(cand, drives, cpu, clint, uart);
            clint.attachCsrs(cpu.getCsrs());
            plic.updateCsrs(cpu.getCsrs());
            nativeSession.pushCpuStateToNative(cpu);

            StringBuilder consoleOut = new StringBuilder();
            long deadline = System.currentTimeMillis() + 45_000L;
            long postEbsSteps = 0L;
            boolean sawVda = false;
            boolean sawVdb = false;

            while (System.currentTimeMillis() < deadline && postEbsSteps < 4_000_000_000L) {
                if (uart.hasTxData()) {
                    consoleOut.append(new String(uart.drainTxBytes(), StandardCharsets.ISO_8859_1));
                }
                NativeExecutionSession.SliceResult res = nativeSession
                    .runBatch(cpu, bus, clint, plic, syscon, 5_000_000, 16L);
                if (uefi.isBootServicesExited()) {
                    postEbsSteps += res.stepsExecuted;
                    if (!sawVda && vblk0.read32(VirtioBlockDevice.REG_QUEUE_READY) == 1) {
                        sawVda = true;
                    }
                    if (!sawVdb && vblk1.read32(VirtioBlockDevice.REG_QUEUE_READY) == 1) {
                        sawVdb = true;
                    }
                    if (sawVda && sawVdb && postEbsSteps >= 800_000_000L) {
                        // Give Linux a brief window to log the vda/vdb block capacity lines to dmesg.
                        String curDmesg = extractDmesgFromRam(ram, ramSize);
                        if ((curDmesg.contains("vda") || curDmesg.contains("virtio0"))
                            && (curDmesg.contains("vdb") || curDmesg.contains("1048576 512-byte logical blocks"))) {
                            break;
                        }
                    }
                }
                if (res.exitCode == NativeCpuBridge.EXIT_BUDGET) {
                    clint.tick(5_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else if (res.exitCode == NativeCpuBridge.EXIT_SBI_ECALL) {
                    boolean wasEbs = uefi.isBootServicesExited();
                    if (uefi.isStubPc(cpu.getPc())) {
                        UefiFirmware.Action act = uefi.handleEcall(cpu);
                        if (act == UefiFirmware.Action.YIELD_WFI) {
                            clint.tick(500_000L, cpu.getCsrs());
                            plic.updateCsrs(cpu.getCsrs());
                        } else if (act != UefiFirmware.Action.CONTINUE) {
                            break;
                        }
                    } else {
                        SbiHandler.Action act = sbi.handle(cpu);
                        if (act != SbiHandler.Action.CONTINUE) {
                            break;
                        }
                    }
                    if (!wasEbs && uefi.isBootServicesExited()) {
                        nativeSession.pushCpuStateToNative(cpu);
                    } else {
                        nativeSession.pushCpuRegsToNative(cpu);
                    }
                } else if (res.exitCode == NativeCpuBridge.EXIT_WFI) {
                    clint.tick(500_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else {
                    fail(
                        "Unexpected trap during Alpine+HDD live boot: exitCode=" + res.exitCode
                            + " pc=0x"
                            + Long.toHexString(cpu.getPc()));
                }
            }

            if (uart.hasTxData()) {
                consoleOut.append(new String(uart.drainTxBytes(), StandardCharsets.ISO_8859_1));
            }
            String consoleText = consoleOut.toString();
            String dmesg = extractDmesgFromRam(ram, ramSize);

            assertTrue(
                "Expected POST banner listing VirtIO0 CD-ROM:\n" + consoleText,
                consoleText.contains("VirtIO0: [CD-ROM]"));
            assertTrue(
                "Expected POST banner listing VirtIO1 512 MiB RW HDD:\n" + consoleText,
                consoleText.contains("VirtIO1: [HDD]    OC-HDD-512M (512 MiB, RW)"));
            assertTrue("Expected GNU GRUB in console output", consoleText.contains("GNU GRUB"));
            assertTrue("Expected ExitBootServices() to succeed", uefi.isBootServicesExited());
            assertTrue("Expected Linux virtio_blk to initialize VirtIO0 queue (/dev/vda)", sawVda);
            assertTrue("Expected Linux virtio_blk to initialize VirtIO1 queue (/dev/vdb)", sawVdb);
            assertTrue("Expected Linux kernel version in dmesg:\n" + dmesg, dmesg.contains("Linux version "));
            assertTrue("Expected virtio0 CD-ROM [vda] detected in Linux dmesg:\n" + dmesg, dmesg.contains("[vda]"));
            assertTrue(
                "Expected virtio1 512 MiB HDD [vdb] (1048576 512-byte logical blocks) detected in Linux dmesg:\n"
                    + dmesg,
                dmesg.contains("[vdb]") && dmesg.contains("1048576 512-byte logical blocks"));
        } finally {
            ram.detachNativeHandle();
            nativeSession.close();
            isoBackend.close();
            hddBackend.close();
        }
    }

    @Test
    public void testVirtioBlockSegMaxLeavesTwoDescriptorsForHeaderAndStatus() throws Exception {
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 2 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioBlockDevice.MemoryBlockBackend backend = new VirtioBlockDevice.MemoryBlockBackend(64 * 1024, false);
        VirtioBlockDevice vblk = new VirtioBlockDevice(0, ram, plic, backend);

        int segMax = vblk.read32(VirtioBlockDevice.REG_CONFIG_BASE + 12L);
        assertEquals("VirtIO-Blk seg_max must be QUEUE_NUM_MAX - 2 (126) without INDIRECT_DESC", 126, segMax);
        assertTrue(
            "seg_max + 2 (header + status) must not exceed QUEUE_NUM_MAX",
            segMax + 2 <= VirtioBlockDevice.QUEUE_NUM_MAX);
    }

    @Test
    public void testSparseDiskEvictionPreservesDirtyChunkOnWriteBackIoFailure() throws Exception {
        File svhd = new File(this.tempDir, "evict_fail.svhd");
        long capacity = 16L * 1024L * 1024L;
        SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhd, capacity, false, 2);
        try {
            byte[] c0Init = new byte[512];
            byte[] c1Init = new byte[512];
            byte[] c2Init = new byte[512];
            Arrays.fill(c0Init, (byte) 0x11);
            Arrays.fill(c1Init, (byte) 0x22);
            Arrays.fill(c2Init, (byte) 0x33);
            long chunkStride = SparseDiskBlockBackend.DEFAULT_CHUNK_SIZE;
            // Pre-allocate chunks 0, 1, 2 on disk and flush cleanly.
            disk.write(0L, c0Init, 0, 512);
            disk.write(chunkStride, c1Init, 0, 512);
            disk.write(2L * chunkStride, c2Init, 0, 512);
            disk.flush();

            // Dirty chunk 0 (0xAA) and chunk 1 (0xBB) in the 2-entry cache so chunk 0 is eldest dirty.
            byte[] c0Dirty = new byte[512];
            byte[] c1Dirty = new byte[512];
            Arrays.fill(c0Dirty, (byte) 0xAA);
            Arrays.fill(c1Dirty, (byte) 0xBB);
            disk.write(0L, c0Dirty, 0, 512);
            disk.write(chunkStride, c1Dirty, 0, 512);
            assertEquals(2, disk.getCachedChunkCount());

            // Inject a RandomAccessFile wrapper that simulates host ENOSPC on write() only.
            Field rafField = SparseDiskBlockBackend.class.getDeclaredField("raf");
            rafField.setAccessible(true);
            RandomAccessFile origRaf = (RandomAccessFile) rafField.get(disk);
            final boolean[] failWrites = new boolean[] { true };
            RandomAccessFile failingRaf = new RandomAccessFile(svhd, "rw") {

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    if (failWrites[0]) {
                        throw new IOException("Simulated ENOSPC during dirty chunk write-back");
                    }
                    super.write(b, off, len);
                }
            };
            rafField.set(disk, failingRaf);
            origRaf.close();

            // Reading chunk 2 loads it from disk and triggers evictOneIfFullLocked() on dirty chunk 0.
            // writeBackChunkLocked(chunk 0) throws IOException BEFORE removing chunk 0 from chunkCache!
            byte[] readBuf = new byte[512];
            try {
                disk.read(2L * chunkStride, readBuf, 0, 512);
                fail("Expected IOException from simulated ENOSPC during dirty chunk eviction");
            } catch (IOException expected) {
                assertTrue(
                    expected.getMessage()
                        .contains("Simulated ENOSPC"));
            }

            // Chunk 0 MUST still be in chunkCache with its dirty 0xAA data preserved (NOT dropped!).
            assertEquals("Dirty chunk must stay in cache after write-back failure", 2, disk.getCachedChunkCount());
            failWrites[0] = false;
            disk.read(0L, readBuf, 0, 512);
            assertArrayEquals("Dirty chunk 0 data must survive failed eviction write-back!", c0Dirty, readBuf);

            // Subsequent flush persists the recovered dirty data cleanly to disk.
            disk.flush();
        } finally {
            disk.close();
        }

        // Reopen fresh from disk and verify 0xAA was durably written!
        SparseDiskBlockBackend reopened = new SparseDiskBlockBackend(svhd, capacity, true);
        try {
            byte[] verify = new byte[512];
            reopened.read(0L, verify, 0, 512);
            byte[] expected = new byte[512];
            Arrays.fill(expected, (byte) 0xAA);
            assertArrayEquals(expected, verify);
        } finally {
            reopened.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static void populateGptBootableSparseDisk(File svhdFile, long capacityBytes, byte[] fat12Esp)
        throws IOException {
        SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhdFile, capacityBytes, false);
        try {
            long totalSectors = capacityBytes / BLK_SECTOR;
            long espStartLba = 2048L;
            long espSectors = fat12Esp.length / BLK_SECTOR;
            long espEndLba = espStartLba + espSectors - 1L;

            // Protective MBR at LBA 0
            byte[] mbr = new byte[BLK_SECTOR];
            mbr[446 + 4] = (byte) 0xEE;
            putU32LE(mbr, 446 + 8, 1);
            putU32LE(mbr, 446 + 12, (int) Math.min(0xFFFF_FFFFL, totalSectors - 1L));
            mbr[510] = 0x55;
            mbr[511] = (byte) 0xAA;
            disk.write(0L, mbr, 0, BLK_SECTOR);

            // Primary GPT Header at LBA 1
            byte[] gptHdr = new byte[BLK_SECTOR];
            writeAscii(gptHdr, 0, "EFI PART");
            putU32LE(gptHdr, 8, 0x0001_0000);
            putU32LE(gptHdr, 12, 92);
            putU64LE(gptHdr, 24, 1L); // Current LBA
            putU64LE(gptHdr, 32, totalSectors - 1L); // Backup LBA
            putU64LE(gptHdr, 40, 34L); // First usable LBA
            putU64LE(gptHdr, 48, totalSectors - 34L); // Last usable LBA
            putU64LE(gptHdr, 72, 2L); // Partition entry array at LBA 2
            putU32LE(gptHdr, 80, 4); // 4 entries
            putU32LE(gptHdr, 84, 128); // 128 bytes each
            disk.write(BLK_SECTOR, gptHdr, 0, BLK_SECTOR);

            // GPT Partition Entry 0 = EFI System Partition
            byte[] partTable = new byte[BLK_SECTOR];
            System.arraycopy(ElToritoGptScanner.GPT_ESP_TYPE_GUID, 0, partTable, 0, 16);
            partTable[16] = 0x77; // Non-zero unique partition GUID
            putU64LE(partTable, 32, espStartLba);
            putU64LE(partTable, 40, espEndLba);
            disk.write(2L * BLK_SECTOR, partTable, 0, BLK_SECTOR);

            // Write Backup GPT header at the very last sector of the 512 MiB disk
            byte[] backupHdr = gptHdr.clone();
            putU64LE(backupHdr, 24, totalSectors - 1L);
            putU64LE(backupHdr, 32, 1L);
            disk.write((totalSectors - 1L) * BLK_SECTOR, backupHdr, 0, BLK_SECTOR);

            // Write FAT12 ESP image at LBA 2048
            disk.write(espStartLba * BLK_SECTOR, fat12Esp, 0, fat12Esp.length);
            disk.flush();
        } finally {
            disk.close();
        }
    }

    private static void setupVirtqueue(VirtioBlockDevice vblk, long descAddr, long availAddr, long usedAddr, int qNum) {
        vblk.write32(VirtioBlockDevice.REG_STATUS, 0);
        vblk.write32(VirtioBlockDevice.REG_STATUS, 0x0F);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_SEL, 0);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_NUM, qNum);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DESC_LOW, (int) descAddr);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DESC_HIGH, (int) (descAddr >>> 32));
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DRIVER_LOW, (int) availAddr);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DRIVER_HIGH, (int) (availAddr >>> 32));
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DEVICE_LOW, (int) usedAddr);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_DEVICE_HIGH, (int) (usedAddr >>> 32));
        vblk.write32(VirtioBlockDevice.REG_QUEUE_READY, 1);
    }

    private static int submitVirtioReq(RamMemory ram, VirtioBlockDevice vblk, long descAddr, long availAddr,
        int availIdx, long hdrAddr, int reqType, long sector, long dataAddr, int dataLen, boolean deviceWritesData,
        long statusAddr) throws Exception {
        ram.write32(hdrAddr, reqType);
        ram.write32(hdrAddr + 4L, 0);
        ram.write64(hdrAddr + 8L, sector);
        ram.write8(statusAddr, 0xFF);

        writeDesc(ram, descAddr, 0, hdrAddr, 16, VirtioBlockDevice.VRING_DESC_F_NEXT, 1);
        int dataFlags = VirtioBlockDevice.VRING_DESC_F_NEXT
            | (deviceWritesData ? VirtioBlockDevice.VRING_DESC_F_WRITE : 0);
        writeDesc(ram, descAddr, 1, dataAddr, dataLen, dataFlags, 2);
        writeDesc(ram, descAddr, 2, statusAddr, 1, VirtioBlockDevice.VRING_DESC_F_WRITE, 0);

        ram.write16(availAddr + 4L + (long) (availIdx % 16) * 2L, 0);
        int nextAvail = (availIdx + 1) & 0xFFFF;
        ram.write16(availAddr + 2L, nextAvail);
        vblk.write32(VirtioBlockDevice.REG_QUEUE_NOTIFY, 0);
        return nextAvail;
    }

    private static void writeDesc(RamMemory ram, long descTable, int idx, long addr, int len, int flags, int next)
        throws Exception {
        long off = descTable + (long) idx * 16L;
        ram.write64(off, addr);
        ram.write32(off + 8L, len);
        ram.write16(off + 12L, flags);
        ram.write16(off + 14L, next);
    }

    private static void assertAllZero(byte[] buf) {
        for (int i = 0; i < buf.length; i++) {
            assertEquals("Expected zero at index " + i, 0, buf[i]);
        }
    }

    private static void assertReadThrows(VirtioBlockDevice.BlockBackend backend, long offset, int len) {
        try {
            backend.read(offset, new byte[Math.max(1, len)], 0, len);
            fail("Expected IOException on read(offset=" + offset + ", len=" + len + ")");
        } catch (IOException expected) {}
    }

    private static void assertWriteThrows(VirtioBlockDevice.BlockBackend backend, long offset, int len) {
        try {
            backend.write(offset, new byte[Math.max(1, len)], 0, len);
            fail("Expected IOException on write(offset=" + offset + ", len=" + len + ")");
        } catch (IOException expected) {}
    }

    /**
     * Builds a tiny RV64 PE32+ UEFI application that prints {@code message} via {@code ConOut->OutputString}
     * and shuts down cleanly via {@code RuntimeServices->ResetSystem(EfiResetShutdown)}.
     */
    private static byte[] buildMinimalUefiPrintAndShutdownPe(String message) {
        byte[] data = new byte[512];
        writeUtf16(data, 0, message);

        RvAsm asm = new RvAsm();
        // s1 (x9) = SystemTable (a1)
        asm.mv(9, 11);
        // s2 (x18) = ConOut = ST->ConOut (+0x40)
        asm.ld(18, 9, 0x40);
        // s3 (x19) = RuntimeServices = ST->RuntimeServices (+0x58)
        asm.ld(19, 9, 0x58);
        // s4 (x20) = data section base (current pc + 0x1000 - curOff)
        int pcOfAuipc = asm.size();
        asm.auipc(20, 0x1000);
        asm.addi(20, 20, -pcOfAuipc);

        // ConOut->OutputString(ConOut, L"<message>")
        asm.mv(10, 18);
        asm.mv(11, 20);
        asm.ld(5, 18, 0x08);
        asm.jalr(1, 5, 0);

        // RuntimeServices->ResetSystem(EfiResetShutdown, 0, 0, NULL)
        asm.addi(10, 0, UefiConstants.EFI_RESET_SHUTDOWN);
        asm.addi(11, 0, 0);
        asm.addi(12, 0, 0);
        asm.addi(13, 0, 0);
        asm.ld(5, 19, 0x18 + 10 * 8);
        asm.jalr(1, 5, 0);

        return buildSyntheticPe32Plus(0x0010_0000L, asm.toBytes(), data);
    }

    private static byte[] buildSyntheticPe32Plus(long imageBase, byte[] textBytes, byte[] dataBytes) {
        int headersSize = 0x400;
        int textRawOff = 0x400;
        int textRawSize = alignUp(Math.max(textBytes.length, 16), 0x200);
        int textVirtSize = Math.max(textBytes.length, 16);
        int dataRawOff = textRawOff + textRawSize;
        int dataRawSize = alignUp(Math.max(dataBytes.length, 16), 0x200);
        int dataVirtSize = Math.max(dataBytes.length, 16);
        int sizeOfImage = 0x3000;

        byte[] pe = new byte[dataRawOff + dataRawSize];
        pe[0] = 'M';
        pe[1] = 'Z';
        putU32LE(pe, 0x3C, 0x80);

        int peOff = 0x80;
        writeAscii(pe, peOff, "PE\0\0");
        putU16LE(pe, peOff + 4, 0x5064); // IMAGE_FILE_MACHINE_RISCV64
        putU16LE(pe, peOff + 6, 2); // .text, .data
        putU16LE(pe, peOff + 20, 240);
        putU16LE(pe, peOff + 22, 0x0022);

        int opt = peOff + 24;
        putU16LE(pe, opt, 0x020B); // PE32+
        putU32LE(pe, opt + 16, 0x1000); // EntryPoint RVA
        putU64LE(pe, opt + 24, imageBase);
        putU32LE(pe, opt + 32, 0x1000);
        putU32LE(pe, opt + 36, 0x200);
        putU32LE(pe, opt + 56, sizeOfImage);
        putU32LE(pe, opt + 60, headersSize);
        putU16LE(pe, opt + 68, 10); // EFI_APPLICATION
        putU32LE(pe, opt + 108, 16);

        int sec = opt + 240;
        writeAscii(pe, sec, ".text");
        putU32LE(pe, sec + 8, textVirtSize);
        putU32LE(pe, sec + 12, 0x1000);
        putU32LE(pe, sec + 16, textRawSize);
        putU32LE(pe, sec + 20, textRawOff);
        putU32LE(pe, sec + 36, 0x6000_0020);

        sec += 40;
        writeAscii(pe, sec, ".data");
        putU32LE(pe, sec + 8, dataVirtSize);
        putU32LE(pe, sec + 12, 0x2000);
        putU32LE(pe, sec + 16, dataRawSize);
        putU32LE(pe, sec + 20, dataRawOff);
        putU32LE(pe, sec + 36, 0xC000_0040);

        System.arraycopy(textBytes, 0, pe, textRawOff, textBytes.length);
        System.arraycopy(dataBytes, 0, pe, dataRawOff, dataBytes.length);
        return pe;
    }

    private static byte[] buildMinimalFat12Esp(String efiFileName, byte[] efiData) {
        int bps = 512;
        int reserved = 1;
        int numFats = 2;
        int fatSectors = 2;
        int rootEntries = 64;
        int rootSectors = (rootEntries * 32) / bps;
        int dataStartSector = reserved + numFats * fatSectors + rootSectors;
        int fileClusters = Math.max(1, (efiData.length + bps - 1) / bps);
        int totalSectors = Math.max(64, dataStartSector + 4 + fileClusters + 4);
        byte[] img = new byte[totalSectors * bps];

        img[0] = (byte) 0xEB;
        img[1] = 0x3C;
        img[2] = (byte) 0x90;
        writeAscii(img, 3, "OCRISCV ");
        putU16LE(img, 11, bps);
        img[13] = 1;
        putU16LE(img, 14, reserved);
        img[16] = (byte) numFats;
        putU16LE(img, 17, rootEntries);
        putU16LE(img, 19, totalSectors);
        img[21] = (byte) 0xF8;
        putU16LE(img, 22, fatSectors);
        writeAscii(img, 54, "FAT12   ");
        img[510] = 0x55;
        img[511] = (byte) 0xAA;

        int fat0 = reserved * bps;
        setFat12(img, fat0, 0, 0xFF8);
        setFat12(img, fat0, 1, 0xFFF);
        setFat12(img, fat0, 2, 0xFFF);
        setFat12(img, fat0, 3, 0xFFF);
        for (int c = 0; c < fileClusters; c++) {
            int cur = 4 + c;
            int next = (c + 1 < fileClusters) ? (cur + 1) : 0xFFF;
            setFat12(img, fat0, cur, next);
        }
        System.arraycopy(img, fat0, img, fat0 + fatSectors * bps, fatSectors * bps);

        int rootOff = (reserved + numFats * fatSectors) * bps;
        int dataOff = dataStartSector * bps;
        writeShortDirEntry(img, rootOff, "EFI        ", 0x10, 2, 0);
        writeShortDirEntry(img, dataOff, "BOOT       ", 0x10, 3, 0);
        int bootDirOff = dataOff + bps;
        int sfnOff = writeLfnEntries(img, bootDirOff, efiFileName, 0x00);
        writeShortDirEntry(img, sfnOff, "BOOTRI~1EFI", 0x20, 4, efiData.length);
        System.arraycopy(efiData, 0, img, dataOff + 2 * bps, efiData.length);
        return img;
    }

    private static byte[] buildHybridElToritoGptIso(byte[] fat12Esp) {
        int espLba2048 = 24;
        int espSectors2048 = (fat12Esp.length + ISO_SECTOR - 1) / ISO_SECTOR;
        int totalSectors2048 = espLba2048 + espSectors2048 + 4;
        byte[] iso = new byte[totalSectors2048 * ISO_SECTOR];

        iso[446 + 4] = (byte) 0xEE;
        putU32LE(iso, 446 + 8, 1);
        putU32LE(iso, 446 + 12, totalSectors2048 * 4 - 1);
        iso[510] = 0x55;
        iso[511] = (byte) 0xAA;

        int gptOff = 512;
        writeAscii(iso, gptOff, "EFI PART");
        putU64LE(iso, gptOff + 72, 2L);
        putU32LE(iso, gptOff + 80, 4);
        putU32LE(iso, gptOff + 84, 128);

        int peOff = 2 * 512;
        System.arraycopy(ElToritoGptScanner.GPT_ESP_TYPE_GUID, 0, iso, peOff, 16);
        iso[peOff + 16] = 0x42;
        long espFirst512 = (long) espLba2048 * 4L;
        long espLast512 = espFirst512 + (fat12Esp.length / 512L) - 1L;
        putU64LE(iso, peOff + 32, espFirst512);
        putU64LE(iso, peOff + 40, espLast512);

        int pvd = 16 * ISO_SECTOR;
        iso[pvd] = 1;
        writeAscii(iso, pvd + 1, "CD001");
        iso[pvd + 6] = 1;
        putU16LE(iso, pvd + 128, ISO_SECTOR);
        iso[pvd + 156] = 34;
        putU32LE(iso, pvd + 156 + 2, 20);
        putU32LE(iso, pvd + 156 + 10, ISO_SECTOR);
        iso[pvd + 156 + 25] = 0x02;
        iso[pvd + 156 + 32] = 1;

        int brvd = 17 * ISO_SECTOR;
        iso[brvd] = 0;
        writeAscii(iso, brvd + 1, "CD001");
        iso[brvd + 6] = 1;
        writeAscii(iso, brvd + 7, "EL TORITO SPECIFICATION");
        putU32LE(iso, brvd + 71, 21);

        int term = 18 * ISO_SECTOR;
        iso[term] = (byte) 0xFF;
        writeAscii(iso, term + 1, "CD001");
        iso[term + 6] = 1;

        int cat = 21 * ISO_SECTOR;
        iso[cat] = 0x01;
        iso[cat + 1] = (byte) 0xEF;
        iso[cat + 30] = 0x55;
        iso[cat + 31] = (byte) 0xAA;
        iso[cat + 32] = (byte) 0x88;
        putU16LE(iso, cat + 32 + 6, fat12Esp.length / 512);
        putU32LE(iso, cat + 32 + 8, espLba2048);

        System.arraycopy(fat12Esp, 0, iso, espLba2048 * ISO_SECTOR, fat12Esp.length);
        return iso;
    }

    private static void setFat12(byte[] img, int fatOff, int cluster, int value) {
        int o = fatOff + (cluster * 3) / 2;
        if ((cluster & 1) == 0) {
            img[o] = (byte) (value & 0xFF);
            img[o + 1] = (byte) ((img[o + 1] & 0xF0) | ((value >>> 8) & 0x0F));
        } else {
            img[o] = (byte) ((img[o] & 0x0F) | ((value << 4) & 0xF0));
            img[o + 1] = (byte) ((value >>> 4) & 0xFF);
        }
    }

    private static void writeShortDirEntry(byte[] img, int off, String name11, int attr, int cluster, int size) {
        byte[] nb = name11.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(nb, 0, img, off, 11);
        img[off + 11] = (byte) attr;
        putU16LE(img, off + 26, cluster & 0xFFFF);
        putU32LE(img, off + 28, size);
    }

    private static int writeLfnEntries(byte[] img, int off, String name, int checksum) {
        int numSlots = Math.max(1, (name.length() + 12) / 13);
        int curOff = off;
        for (int slot = numSlots; slot >= 1; slot--) {
            int order = (slot == numSlots) ? (0x40 | slot) : slot;
            int start = (slot - 1) * 13;
            String chunk = (start < name.length()) ? name.substring(start, Math.min(name.length(), start + 13)) : "";
            writeLfnEntry(img, curOff, order, chunk, checksum);
            curOff += 32;
        }
        return curOff;
    }

    private static void writeLfnEntry(byte[] img, int off, int order, String name, int checksum) {
        img[off] = (byte) order;
        img[off + 11] = 0x0F;
        img[off + 13] = (byte) checksum;
        int[] charOffs = new int[] { 1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30 };
        for (int i = 0; i < charOffs.length; i++) {
            int val;
            if (i < name.length()) {
                val = name.charAt(i);
            } else if (i == name.length()) {
                val = 0x0000;
            } else {
                val = 0xFFFF;
            }
            putU16LE(img, off + charOffs[i], val);
        }
    }

    private static String extractDmesgFromRam(RamMemory ram, int ramSize) throws Exception {
        byte[] needle = "Booting Linux on hartid 0".getBytes(StandardCharsets.US_ASCII);
        for (int off = 0; off < ramSize; off += 65536) {
            byte[] page = ram.readBytes(RamMemory.RAM_BASE + off, 65536);
            for (int i = 0; i <= page.length - needle.length; i++) {
                boolean match = true;
                for (int j = 0; j < needle.length; j++) {
                    if (page[i + j] != needle[j]) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    int len = Math.min(262144, ramSize - (off + i));
                    byte[] dump = ram.readBytes(RamMemory.RAM_BASE + off + i, len);
                    StringBuilder sb = new StringBuilder();
                    int zeroRun = 0;
                    for (int k = 0; k < dump.length; k++) {
                        int c = dump[k] & 0xFF;
                        if (c == 0) {
                            zeroRun++;
                            if (zeroRun > 128) break;
                            if (zeroRun == 1) sb.append('\n');
                        } else {
                            zeroRun = 0;
                            if (c == '\n' || c == '\r' || (c >= 32 && c < 127)) sb.append((char) c);
                        }
                    }
                    return sb.toString();
                }
            }
        }
        return "";
    }

    private static ExecutionResult runUntilStop(RiscVArchitecture arch, int maxSteps) {
        boolean syncReturn = false;
        for (int i = 0; i < maxSteps; i++) {
            ExecutionResult res = arch.runThreaded(syncReturn);
            syncReturn = false;
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncReturn = true;
            } else if (!(res instanceof ExecutionResult.Sleep)) {
                return res;
            }
        }
        return new ExecutionResult.Error("timed out waiting for UEFI guest stop");
    }

    private static String describe(ExecutionResult res) {
        if (res instanceof ExecutionResult.Error) return "Error(" + ((ExecutionResult.Error) res).message + ")";
        if (res instanceof ExecutionResult.Shutdown)
            return "Shutdown(reboot=" + ((ExecutionResult.Shutdown) res).reboot + ")";
        if (res instanceof ExecutionResult.Sleep) return "Sleep(" + ((ExecutionResult.Sleep) res).ticks + ")";
        return String.valueOf(res);
    }

    private static void writeFileBytes(File file, byte[] bytes) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(bytes);
        }
    }

    private static void writeUtf16(byte[] dst, int off, String s) {
        for (int i = 0; i < s.length(); i++) {
            putU16LE(dst, off + i * 2, s.charAt(i));
        }
        putU16LE(dst, off + s.length() * 2, 0);
    }

    private static void writeAscii(byte[] dst, int off, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, dst, off, b.length);
    }

    private static int alignUp(int v, int a) {
        return (v + a - 1) & ~(a - 1);
    }

    private static void putU16LE(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putU32LE(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putU64LE(byte[] dst, int off, long v) {
        ByteBuffer.wrap(dst, off, 8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(v);
    }

    private static void deleteDir(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File c : kids) deleteDir(c);
            }
        }
        f.delete();
    }

    private static final class RvAsm {

        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        int size() {
            return out.size();
        }

        byte[] toBytes() {
            return out.toByteArray();
        }

        void emit(int insn) {
            out.write(insn & 0xFF);
            out.write((insn >>> 8) & 0xFF);
            out.write((insn >>> 16) & 0xFF);
            out.write((insn >>> 24) & 0xFF);
        }

        void addi(int rd, int rs1, int imm12) {
            emit(((imm12 & 0xFFF) << 20) | (rs1 << 15) | (0 << 12) | (rd << 7) | 0x13);
        }

        void mv(int rd, int rs1) {
            addi(rd, rs1, 0);
        }

        void auipc(int rd, int imm20) {
            emit((imm20 & 0xFFFF_F000) | (rd << 7) | 0x17);
        }

        void ld(int rd, int rs1, int imm12) {
            emit(((imm12 & 0xFFF) << 20) | (rs1 << 15) | (3 << 12) | (rd << 7) | 0x03);
        }

        void jalr(int rd, int rs1, int imm12) {
            emit(((imm12 & 0xFFF) << 20) | (rs1 << 15) | (0 << 12) | (rd << 7) | 0x67);
        }
    }

    // -------------------------------------------------------------------------
    // Simulated GTNH OpenComputers Storage Components
    // -------------------------------------------------------------------------

    private static abstract class BaseStubFs implements FileSystem {

        final long capacity;
        final boolean readOnly;

        BaseStubFs(long capacity, boolean readOnly) {
            this.capacity = capacity;
            this.readOnly = readOnly;
        }

        @Override
        public boolean isReadOnly() {
            return readOnly;
        }

        @Override
        public long spaceTotal() {
            return capacity;
        }

        @Override
        public long spaceUsed() {
            return 0L;
        }

        @Override
        public boolean exists(String path) {
            return false;
        }

        @Override
        public long size(String path) {
            return 0L;
        }

        @Override
        public boolean isDirectory(String path) {
            return false;
        }

        @Override
        public long lastModified(String path) {
            return 0L;
        }

        @Override
        public String[] list(String path) {
            return new String[0];
        }

        @Override
        public boolean delete(String path) {
            return false;
        }

        @Override
        public boolean makeDirectory(String path) {
            return false;
        }

        @Override
        public boolean rename(String from, String to) {
            return false;
        }

        @Override
        public boolean setLastModified(String path, long time) {
            return false;
        }

        @Override
        public int open(String path, Mode mode) {
            return -1;
        }

        @Override
        public Handle getHandle(int handle) {
            return null;
        }

        @Override
        public void close() {}

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
    }

    /** Simulates GTNH OC {@code BufferedFileSystem}: {@code fileRoot()} returns File, {@code root()} is non-File. */
    public static final class FakeBufferedOcFs extends BaseStubFs {

        private final File fileRoot;

        FakeBufferedOcFs(File fileRoot, long capacity, boolean readOnly) {
            super(capacity, readOnly);
            this.fileRoot = fileRoot;
        }

        public File fileRoot() {
            return fileRoot;
        }

        public Object root() {
            return "VirtualDirectoryStub";
        }
    }

    /** Simulates GTNH OC {@code ReadWriteFileSystem}: {@code root()} returns File. */
    public static final class FakeReadWriteOcFs extends BaseStubFs {

        private final File root;

        FakeReadWriteOcFs(File root, long capacity, boolean readOnly) {
            super(capacity, readOnly);
            this.root = root;
        }

        public File root() {
            return root;
        }
    }

    /** Simulates GTNH OC {@code RamFileSystem} (volatile {@code tmpfs}). */
    public static final class FakeRamFileSystem extends BaseStubFs {

        FakeRamFileSystem(long capacity) {
            super(capacity, false);
        }

        public Object root() {
            return "VirtualDirectoryStub";
        }
    }

    private static final class SimpleLabel implements Label {

        private String value;

        SimpleLabel(String value) {
            this.value = value;
        }

        @Override
        public String getLabel() {
            return value;
        }

        @Override
        public void setLabel(String value) {
            this.value = value;
        }

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
    }

    public static final class MockOcFsHost implements Environment {

        private final FileSystem fs;
        private final Label label;

        MockOcFsHost(FileSystem fs, String label) {
            this.fs = fs;
            this.label = (label != null) ? new SimpleLabel(label) : null;
        }

        public FileSystem fileSystem() {
            return fs;
        }

        public Label label() {
            return label;
        }

        @Override
        public Node node() {
            return null;
        }

        @Override
        public void onConnect(Node node) {}

        @Override
        public void onDisconnect(Node node) {}

        @Override
        public void onMessage(Message message) {}
    }

    /** Simulates GTNH OC {@code li.cil.oc.server.component.Drive} (unmanaged raw block drive). */
    public static final class FakeUnmanagedOcDrive implements Environment {

        private final int capacity;
        private final boolean locked;
        private final byte[] data;
        private final Label label;
        private final File savePath;

        FakeUnmanagedOcDrive(int capacity, boolean locked, String label, File savePath) {
            this.capacity = capacity;
            this.locked = locked;
            this.data = new byte[capacity];
            this.label = (label != null) ? new SimpleLabel(label) : null;
            this.savePath = savePath;
        }

        public int capacity() {
            return capacity;
        }

        public boolean isLocked() {
            return locked;
        }

        public byte[] data() {
            return data;
        }

        public Label label() {
            return label;
        }

        public File savePath() {
            return savePath;
        }

        @Override
        public Node node() {
            return null;
        }

        @Override
        public void onConnect(Node node) {}

        @Override
        public void onDisconnect(Node node) {}

        @Override
        public void onMessage(Message message) {}
    }

    private static final class MultiDriveSimEnv {

        final String tmpAddress;
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Map<String, Object> hosts = new LinkedHashMap<String, Object>();

        MultiDriveSimEnv(String tmpAddress) {
            this.tmpAddress = tmpAddress;
            this.components.put("eeprom-1", "eeprom");
        }

        void addFilesystem(String addr, FileSystem fs, String label) {
            this.components.put(addr, "filesystem");
            this.hosts.put(addr, new MockOcFsHost(fs, label));
        }

        void addDrive(String addr, FakeUnmanagedOcDrive driveHost) {
            this.components.put(addr, "drive");
            this.hosts.put(addr, driveHost);
        }

        RiscVArchitecture createArch(final long installedRamBytes) {
            final byte[] eeprom = RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII);
            final Map<String, Component> compProxies = new LinkedHashMap<String, Component>();
            for (final Map.Entry<String, Object> e : hosts.entrySet()) {
                final String addr = e.getKey();
                final Object hostObj = e.getValue();
                final String type = components.get(addr);
                Component comp = (Component) Proxy.newProxyInstance(
                    Component.class.getClassLoader(),
                    new Class<?>[] { Component.class },
                    new InvocationHandler() {

                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String n = method.getName();
                            if ("address".equals(n)) return addr;
                            if ("host".equals(n)) return hostObj;
                            if ("canBeSeenFrom".equals(n)) return Boolean.TRUE;
                            if ("name".equals(n)) return type;
                            return null;
                        }
                    });
                compProxies.put(addr, comp);
            }

            final Network net = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("node".equals(method.getName()) && args != null && args.length == 1) {
                            return compProxies.get(String.valueOf(args[0]));
                        }
                        return null;
                    }
                });
            final Node selfNode = (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("network".equals(method.getName())) return net;
                        if ("address".equals(method.getName())) return "comp-1";
                        return null;
                    }
                });
            final MachineHost host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("internalComponents".equals(method.getName())) return Collections.<ItemStack>emptyList();
                        return null;
                    }
                });
            final Machine machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) return host;
                        if ("node".equals(n)) return selfNode;
                        if ("components".equals(n)) return components;
                        if ("tmpAddress".equals(n)) return tmpAddress;
                        if ("worldTime".equals(n)) return Long.valueOf(100L);
                        if ("upTime".equals(n)) return Double.valueOf(1.0);
                        if ("popSignal".equals(n)) return null;
                        if ("invoke".equals(n) && args != null && args.length == 3) {
                            if ("eeprom-1".equals(args[0]) && "get".equals(args[1])) return new Object[] { eeprom };
                            if ("eeprom-1".equals(args[0]) && "getData".equals(args[1]))
                                return new Object[] { new byte[0] };
                        }
                        return null;
                    }
                });

            return new RiscVArchitecture(machine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> comps) {
                    return installedRamBytes;
                }
            };
        }
    }

    @Test
    public void testDeterministicMultiHddInternalBayAndExternalUuidOrdering() {
        String bay0Uuid = "ffff0000-0000-4000-8000-000000000001";
        String bay1Uuid = "0000aaaa-0000-4000-8000-000000000002";
        String extLowUuid = "00000001-0000-4000-8000-000000000003";
        String extHighUuid = "55555555-0000-4000-8000-000000000004";
        String tmpUuid = "00000000-0000-4000-8000-000000000000";

        Item dummyItem = new Item();
        ItemStack bay0Stack = makeOcHddStack(dummyItem, "node", bay0Uuid);
        ItemStack bay1Stack = makeOcHddStack(dummyItem, "node", bay1Uuid);
        ItemStack altNodeStack = makeOcHddStack(dummyItem, "oc:node", "12345678-0000-4000-8000-000000000005");

        assertEquals(bay0Uuid, RiscVArchitecture.extractComponentAddressFromStack(bay0Stack));
        assertEquals(bay1Uuid, RiscVArchitecture.extractComponentAddressFromStack(bay1Stack));
        assertEquals(
            "12345678-0000-4000-8000-000000000005",
            RiscVArchitecture.extractComponentAddressFromStack(altNodeStack));

        Map<String, Integer> internalBayOrder = new HashMap<String, Integer>();
        internalBayOrder.put(bay0Uuid, Integer.valueOf(0));
        internalBayOrder.put(bay1Uuid, Integer.valueOf(1));

        // Intentionally scramble input order (tmpfs first, external lowest UUID second, Bay 1 before Bay 0).
        List<String> input = Arrays.asList(tmpUuid, extHighUuid, bay1Uuid, extLowUuid, bay0Uuid);
        List<String> ordered = RiscVArchitecture.orderAddressesByInternalBayThenUuid(input, internalBayOrder, tmpUuid);

        assertEquals(
            "Expected Bay 0 -> Bay 1 -> external UUIDs sorted -> tmpfs last",
            Arrays.asList(bay0Uuid, bay1Uuid, extLowUuid, extHighUuid, tmpUuid),
            ordered);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testLiveComponentInventoryBayOrderCapturesNewlyInsertedVanillaHdd() {
        // Newly-inserted vanilla OC HardDiskDrive in slot 5 has NO NBT address yet (only live ManagedEnvironment);
        // ItemLargeHdd in slot 6 has an alphabetically LOWER UUID persisted in NBT.
        // Bay 5 MUST still sort before Bay 6!
        final String vanillaBay5Uuid = "ffff9999-0000-4000-8000-000000000005";
        final String largeBay6Uuid = "00001111-0000-4000-8000-000000000006";
        final String externalUuid = "00000000-0000-4000-8000-000000000001";
        final String tmpUuid = "00000000-0000-4000-8000-000000000000";

        Item dummyItem = new Item();
        final ItemStack[] slots = new ItemStack[8];
        slots[5] = new ItemStack(dummyItem); // vanilla OC HDD: NO NBT address before saveComponents()!
        slots[6] = makeOcHddStack(dummyItem, "node", largeBay6Uuid);

        final ManagedEnvironment vanillaEnv = mockManagedEnv(vanillaBay5Uuid);
        final Option<ManagedEnvironment>[] liveComps = new Option[8];
        for (int i = 0; i < liveComps.length; i++) {
            liveComps[i] = Option.<ManagedEnvironment>empty();
        }
        liveComps[5] = Option.apply(vanillaEnv);
        // Leave liveComps[6] empty to also exercise per-slot ItemStack NBT fallback at the same slot index!

        final Object hostProxy = Proxy.newProxyInstance(
            HddCompatTest.class.getClassLoader(),
            new Class<?>[] { MachineHost.class, ComponentInventory.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("components".equals(name)) {
                        return liveComps;
                    }
                    if ("getStackInSlot".equals(name) && args != null && args.length == 1) {
                        int slot = ((Integer) args[0]).intValue();
                        return (slot >= 0 && slot < slots.length) ? slots[slot] : null;
                    }
                    if ("internalComponents".equals(name)) {
                        return Arrays.asList(slots[5], slots[6]);
                    }
                    if ("componentSlot".equals(name)) {
                        return Integer.valueOf(-1);
                    }
                    return null;
                }
            });

        final Map<String, String> compsMap = new LinkedHashMap<String, String>();
        compsMap.put(externalUuid, "filesystem");
        compsMap.put(largeBay6Uuid, "filesystem");
        compsMap.put(vanillaBay5Uuid, "filesystem");
        compsMap.put(tmpUuid, "filesystem");

        final Machine machine = (Machine) Proxy.newProxyInstance(
            Machine.class.getClassLoader(),
            new Class<?>[] { Machine.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("host".equals(method.getName())) return hostProxy;
                    if ("components".equals(method.getName())) return compsMap;
                    return null;
                }
            });

        Map<String, Integer> bayOrder = RiscVArchitecture.buildInternalBayOrder(machine);
        assertEquals(Integer.valueOf(5), bayOrder.get(vanillaBay5Uuid));
        assertEquals(Integer.valueOf(6), bayOrder.get(largeBay6Uuid));

        List<String> ordered = RiscVArchitecture.orderAddressesByInternalBayThenUuid(
            Arrays.asList(tmpUuid, externalUuid, largeBay6Uuid, vanillaBay5Uuid),
            bayOrder,
            tmpUuid);
        assertEquals(
            "Live ComponentInventory slot 5 (vanilla HDD) must precede slot 6 (LargeHdd) before external & tmpfs",
            Arrays.asList(vanillaBay5Uuid, largeBay6Uuid, externalUuid, tmpUuid),
            ordered);
    }

    private static ManagedEnvironment mockManagedEnv(final String addr) {
        final Node node = (Node) Proxy.newProxyInstance(
            Node.class.getClassLoader(),
            new Class<?>[] { Node.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("address".equals(method.getName())) return addr;
                    return null;
                }
            });
        return (ManagedEnvironment) Proxy.newProxyInstance(
            ManagedEnvironment.class.getClassLoader(),
            new Class<?>[] { ManagedEnvironment.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("node".equals(method.getName())) return node;
                    return null;
                }
            });
    }

    private static ItemStack makeOcHddStack(Item item, String nodeTagName, String uuid) {
        ItemStack stack = new ItemStack(item);
        NBTTagCompound root = new NBTTagCompound();
        NBTTagCompound data = new NBTTagCompound();
        NBTTagCompound node = new NBTTagCompound();
        node.setString("address", uuid);
        data.setTag(nodeTagName, node);
        root.setTag("oc:data", data);
        stack.setTagCompound(root);
        return stack;
    }
}
