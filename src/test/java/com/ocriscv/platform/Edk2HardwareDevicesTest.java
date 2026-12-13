package com.ocriscv.platform;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.cpu.TrapException;
import com.ocriscv.oc.OcConsoleBridge;
import com.ocriscv.storage.UefiNvramStore;

/**
 * Comprehensive verification suite for Phase 1 TianoCore EDK II UEFI firmware assets,
 * CFI01 PFlash0/PFlash1, sparse persistent NVRAM store, QEMU fw_cfg MMIO/DMA, Goldfish RTC,
 * EDK II DTB generation, SBI v2.0 + bus DBCN, VirtIO-SCSI/GPU hardening, and OcConsoleBridge
 * 3-digit zero-padded VT100+ CSI sequences.
 */
public class Edk2HardwareDevicesTest {

    private static final long RAM_BASE = RamMemory.RAM_BASE;

    // -------------------------------------------------------------------------
    // 1. Edk2FirmwareAssets SHA-256 Bit-Exact Reconstruction & Caching
    // -------------------------------------------------------------------------

    @Test
    public void testEdk2FirmwareAssetsBitExactSha256AndSingletonCaching() throws Exception {
        assertTrue("Bundled EDK II firmware resources must be on classpath", Edk2FirmwareAssets.isAvailable());

        // Verify bundled LICENSE.txt exists and contains BSD-2-Clause-Patent text
        InputStream licStream = Edk2FirmwareAssets.class.getResourceAsStream(Edk2FirmwareAssets.LICENSE_RESOURCE_PATH);
        assertNotNull("LICENSE.txt resource must be bundled", licStream);
        byte[] licBytes = readAllBytes(licStream);
        String licText = new String(licBytes, StandardCharsets.UTF_8);
        assertTrue(licText.contains("BSD-2-Clause-Patent"));

        // Verify singleton shared PFlash0 image
        PFlashCfi01Device.SharedReadOnlyImage code1 = Edk2FirmwareAssets.getCodeImage();
        PFlashCfi01Device.SharedReadOnlyImage code2 = Edk2FirmwareAssets.getCodeImage();
        assertSame("CODE image must be lazily cached as ONE shared immutable singleton", code1, code2);
        assertEquals(Edk2FirmwareAssets.FLASH_SIZE_BYTES, code1.getSizeBytes());
        assertTrue(
            "CODE image should use sparse pages (~389 pages), got " + code1.getAllocatedPageCount(),
            code1.getAllocatedPageCount() > 300 && code1.getAllocatedPageCount() < 500);

        PFlashCfi01Device pflash0 = Edk2FirmwareAssets.createCodeFlashDevice();
        assertTrue(pflash0.isReadOnly());
        assertEquals(PFlashCfi01Device.PFLASH0_BASE_ADDR, pflash0.getBaseAddress());
        assertEquals(Edk2FirmwareAssets.FLASH_SIZE_BYTES, pflash0.getSizeBytes());
        assertEquals(code1.getCrc32(), pflash0.computeCrc32());
        assertEquals(code1.getCrc32(), Edk2FirmwareAssets.getCodeFirmwareCrc32());
        // Entry instruction at 0x0: jal x0, 0x3b8 (0x3b80006f)
        assertEquals(0x3B80_006F, pflash0.read32(0L));

        // Verify bit-for-bit SHA-256 of full reconstructed 32 MiB RISCV_VIRT_CODE.fd
        String codeSha256 = computeFlashSha256(pflash0);
        assertEquals(Edk2FirmwareAssets.EXPECTED_CODE_SHA256, codeSha256);

        File hostCode = new File("/usr/share/edk2/riscv64/RISCV_VIRT_CODE.fd");
        if (hostCode.isFile()) {
            assertEquals(
                "Reconstructed CODE image must match host /usr/share/edk2/riscv64/RISCV_VIRT_CODE.fd bit-for-bit",
                computeFileSha256(hostCode),
                codeSha256);
        }

        // Verify pristine PFlash1 NVRAM template
        PFlashCfi01Device pflash1 = Edk2FirmwareAssets.createPristineVarsFlashDevice();
        assertFalse(pflash1.isReadOnly());
        assertEquals(PFlashCfi01Device.PFLASH1_BASE_ADDR, pflash1.getBaseAddress());
        assertEquals(2, pflash1.getAllocatedPageCount()); // Only page 0 (0x0) and page 64 (0x40000)!
        assertTrue(UefiNvramStore.hasValidFvhSignature(pflash1));

        String varsSha256 = computeFlashSha256(pflash1);
        assertEquals(Edk2FirmwareAssets.EXPECTED_VARS_SHA256, varsSha256);

        File hostVars = new File("/usr/share/edk2/riscv64/RISCV_VIRT_VARS.fd");
        if (hostVars.isFile()) {
            assertEquals(
                "Reconstructed VARS image must match host /usr/share/edk2/riscv64/RISCV_VIRT_VARS.fd bit-for-bit",
                computeFileSha256(hostVars),
                varsSha256);
        }
    }

    // -------------------------------------------------------------------------
    // 2. PFlashCfi01Device Full Intel/QEMU CFI01 Commands, Protection, Mirror & NBT
    // -------------------------------------------------------------------------

    @Test
    public void testPFlashCfi01CommandsReadOnlyProtectionMirrorAndNbt() throws Exception {
        PFlashCfi01Device flash = new PFlashCfi01Device(
            PFlashCfi01Device.PFLASH1_BASE_ADDR,
            PFlashCfi01Device.DEFAULT_SIZE,
            false,
            (byte) 0xFF);

        final List<String> events = new ArrayList<String>();
        flash.setMirrorListener(new PFlashCfi01Device.PFlashMirrorListener() {

            @Override
            public void onArrayModeChanged(boolean arrayMode) {
                events.add("mode:" + arrayMode);
            }

            @Override
            public void onBytesModified(int offset, byte[] data) {
                events.add("mod:" + offset + ":" + data.length);
            }

            @Override
            public void onRangeFilled(int offset, int len, byte fillByte) {
                events.add("fill:" + offset + ":" + len + ":" + (fillByte & 0xFF));
            }
        });

        assertTrue(flash.isArrayMode());
        assertEquals(-1, flash.read32(0L));

        // 0x90 Read ID / Lock Status (32-bit interleaved) across multiple 256 KiB sectors
        flash.write32(0L, 0x0090_0090);
        assertFalse(flash.isArrayMode());
        assertEquals(0x0089_0089, flash.read32(0x00L));
        assertEquals(0x0018_0018, flash.read32(0x04L));
        assertEquals(0x0000_0000, flash.read32(0x08L));
        assertEquals(0x0089_0089, flash.read32(0x40000L));
        assertEquals(0x0000_0000, flash.read32(0x40008L)); // Sector 1 unlocked
        assertEquals(0x89, flash.read8(0x00L));
        assertEquals(0x0018, flash.read16(0x04L));

        // 0x98 CFI Query (single-byte encoding) -> "Q", "R", "Y" at +0x40/+0x44/+0x48 interleaved
        flash.write8(0L, 0x98);
        assertEquals(0x0051_0051, flash.read32(0x40L)); // 'Q'
        assertEquals(0x0052_0052, flash.read32(0x44L)); // 'R'
        assertEquals(0x0059_0059, flash.read32(0x48L)); // 'Y'
        assertEquals(0x51, flash.read8(0x40L));
        assertEquals(0x0019_0019, flash.read32(0x27L * 4L)); // Device size 25 = 32 MiB
        assertEquals(0x0007_0007, flash.read32(0x2AL * 4L)); // Max buffer write = 2^7 = 128 B
        assertEquals(0x007F_007F, flash.read32(0x2DL * 4L)); // 128 - 1 = 127 erase blocks
        assertEquals(0x0000_0000, flash.read32(0x2EL * 4L));
        assertEquals(0x0000_0000, flash.read32(0x2FL * 4L)); // 256 KiB / 256 = 0x0400
        assertEquals(0x0004_0004, flash.read32(0x30L * 4L));

        // 0xFF Read Array restores array mode
        flash.write32(0L, 0x00FF_00FF);
        assertTrue(flash.isArrayMode());
        assertTrue(events.contains("mode:false"));
        assertTrue(events.contains("mode:true"));

        // 0x60 + 0xD0 Block Lock/Unlock confirm
        flash.write32(0x40000L, 0x0060_0060);
        flash.write32(0x40000L, 0x00D0_00D0);
        flash.write32(0x40000L, 0x0070_0070);
        assertEquals(0x0080_0080, flash.read32(0x40000L));
        flash.write32(0x40000L, 0x0050_0050); // Clear Status -> Read Array
        assertTrue(flash.isArrayMode());

        // 0x40 / 0x10 Single Word Program + NOR flash bitwise-AND semantics (0xFF -> 0x3F -> 0x3D -> 0x3C)
        flash.write32(0x100L, 0x0040_0040);
        flash.write32(0x100L, 0xAA55_FF3F);
        assertEquals(0x0080_0080, flash.read32(0x100L)); // Status ready immediately after program
        flash.write32(0x100L, 0x00FF_00FF);
        assertEquals(0xAA55_FF3F, flash.read32(0x100L));
        assertTrue(flash.isDirty());
        assertTrue(flash.getLastDirtyNanos() > 0L);

        // Programming 0xFFFF_FF3D bitwise-ANDs with 0xAA55_FF3F -> 0xAA55_FF3D (cannot flip 0->1!)
        flash.write8(0x100L, 0x10); // Alternate word program opcode
        flash.write32(0x100L, 0xFFFF_FF3D);
        flash.write8(0x100L, 0xFF);
        assertEquals(0xAA55_FF3D, flash.read32(0x100L));

        // Unaligned 16/32/64-bit array reads
        assertEquals(0xFF3D, flash.read16(0x100L));
        assertEquals(0x55FF, flash.read16(0x101L));
        assertEquals(0xFFAA_55FF, flash.read32(0x101L));
        assertEquals(0xFFFF_FFFF_AA55_FF3DL, flash.read64(0x100L));

        // 0xE8 Buffered Write (full 32 words = 128 bytes) with VirtNorFlashDxe-style status poll after 0xE8
        events.clear();
        long bufBase = 0x2000L;
        flash.write32(bufBase, 0x00E8_00E8);
        assertEquals(0x0080_0080, flash.read32(bufBase)); // VirtNorFlashDxe polls status before sending count!
        flash.write32(bufBase, 0x001F_001F); // Interleaved (32 - 1) = 31 words
        for (int i = 0; i < 32; i++) {
            flash.write32(bufBase + (long) i * 4L, 0x1234_0000 | i);
        }
        flash.write32(bufBase, 0x00D0_00D0); // Confirm commit
        assertEquals(0x0080_0080, flash.read32(bufBase));
        flash.write32(bufBase, 0x00FF_00FF);
        for (int i = 0; i < 32; i++) {
            assertEquals(0x1234_0000 | i, flash.read32(bufBase + (long) i * 4L));
        }
        assertTrue("Contiguous 128B buffer commit should coalesce listener callback", events.contains("mod:8192:128"));

        // 0x20 + 0xD0 256 KiB Block Erase clears sector 0 back to 0xFF and frees sparse pages
        events.clear();
        flash.write32(0x1234L, 0x0020_0020);
        flash.write32(0x1234L, 0x00D0_00D0);
        assertEquals(0x0080_0080, flash.read32(0L));
        flash.write32(0L, 0x00FF_00FF);
        assertEquals(-1, flash.read32(0x100L));
        assertEquals(-1, flash.read32(bufBase));
        assertEquals(0, flash.getAllocatedPageCount());
        assertTrue(events.contains("fill:0:262144:255"));

        // Export non-default 64 KiB pages helper
        flash.write32(0x40000L, 0x0040_0040);
        flash.write32(0x40000L, 0xCAFE_BABE);
        flash.write32(0x40000L, 0x00FF_00FF);
        final AtomicInteger exportedChunks = new AtomicInteger();
        int count = flash.exportNonDefault64kPages((byte) 0xFF, new PFlashCfi01Device.Page64kConsumer() {

            @Override
            public void accept(int offset, byte[] pageData64k) {
                assertEquals(0x40000, offset);
                assertEquals(65536, pageData64k.length);
                assertEquals((byte) 0xBE, pageData64k[0]);
                assertEquals((byte) 0xBA, pageData64k[1]);
                assertEquals((byte) 0xFE, pageData64k[2]);
                assertEquals((byte) 0xCA, pageData64k[3]);
                exportedChunks.incrementAndGet();
            }
        });
        assertEquals(1, count);
        assertEquals(1, exportedChunks.get());

        // Mid-0xE8 buffered write NBT save & restore -> complete commit after restore!
        long midOff = 0x80000L;
        flash.write32(midOff, 0x00E8_00E8);
        flash.write32(midOff, 0x0001_0001); // 2 words
        flash.write32(midOff, 0x1122_3344); // Word 0 staged, word 1 pending
        NBTTagCompound savedCfi = flash.saveState();

        PFlashCfi01Device restored = new PFlashCfi01Device(
            PFlashCfi01Device.PFLASH1_BASE_ADDR,
            PFlashCfi01Device.DEFAULT_SIZE,
            false,
            (byte) 0xFF);
        restored.loadState(savedCfi);
        assertFalse(restored.isArrayMode());
        restored.write32(midOff + 4L, 0x5566_7788); // Word 1
        restored.write32(midOff, 0x00D0_00D0); // Confirm!
        restored.write32(midOff, 0x00FF_00FF);
        assertEquals(0x1122_3344, restored.read32(midOff));
        assertEquals(0x5566_7788, restored.read32(midOff + 4L));

        // Read-only PFlash0 protection: refuses all mutations and sets 0x00100010 error bit
        PFlashCfi01Device pflash0 = Edk2FirmwareAssets.createCodeFlashDevice();
        int origWord0 = pflash0.read32(0L);
        long origCrc = pflash0.computeCrc32();

        pflash0.write32(0L, 0x0040_0040);
        pflash0.write32(0L, 0x0000_0000);
        pflash0.write32(0L, 0x0070_0070);
        int srProg = pflash0.read32(0L);
        assertEquals(0x0080_0080, srProg & 0x0080_0080);
        assertEquals(0x0010_0010, srProg & 0x0010_0010);
        pflash0.write32(0L, 0x0050_0050);
        pflash0.write32(0L, 0x0070_0070);
        assertEquals(0x0080_0080, pflash0.read32(0L));

        pflash0.write32(0L, 0x0020_0020);
        pflash0.write32(0L, 0x00D0_00D0);
        assertEquals(0x0010_0010, pflash0.read32(0L) & 0x0010_0010);

        pflash0.write32(0L, 0x00E8_00E8);
        pflash0.write32(0L, 0x0000_0000); // 1 word
        pflash0.write32(0L, 0x0000_0000);
        pflash0.write32(0L, 0x00D0_00D0);
        assertEquals(0x0010_0010, pflash0.read32(0L) & 0x0010_0010);

        pflash0.write32(0L, 0x00FF_00FF);
        assertEquals(origWord0, pflash0.read32(0L));
        assertEquals(origCrc, pflash0.computeCrc32());
        assertFalse(pflash0.isDirty());
    }

    // -------------------------------------------------------------------------
    // 3. UefiNvramStore Tri-State Sparse Round-Trip, Atomic Save & Self-Healing
    // -------------------------------------------------------------------------

    @Test
    public void testUefiNvramStoreSparseRoundTripQuarantineAndSecurity() throws Exception {
        File tmpDir = Files.createTempDirectory("ocriscv-uefi-nvram-test")
            .toFile();
        try {
            UefiNvramStore.setNvramDirOverrideForTest(tmpDir);
            assertEquals(tmpDir, UefiNvramStore.resolveNvramDirectory(Collections.<File>emptyList()));

            // Strict path traversal rejection
            assertNull(UefiNvramStore.resolveSafeNvramFile(tmpDir, "../escape.vars"));
            assertNull(UefiNvramStore.resolveSafeNvramFile(tmpDir, "sub/file.vars"));
            assertNull(UefiNvramStore.resolveSafeNvramFile(tmpDir, "sub\\file.vars"));
            assertNull(UefiNvramStore.resolveSafeNvramFile(tmpDir, "badext.bin"));
            assertNull(UefiNvramStore.resolveSafeNvramFile(tmpDir, ".vars"));
            assertNull(UefiNvramStore.resolveSafeNvramFile(tmpDir, "C:evil.vars"));

            String fileName = UefiNvramStore.buildNvramFileName("vm-01:aa/bb_cc");
            assertEquals("vm-01aabb_cc.vars", fileName);
            File varsFile = UefiNvramStore.resolveSafeNvramFile(tmpDir, fileName);
            assertNotNull(varsFile);

            // Fresh init from missing file -> pristine template
            PFlashCfi01Device flash = Edk2FirmwareAssets.createPristineVarsFlashDevice();
            long pristineCrc = flash.computeCrc32();
            assertEquals(UefiNvramStore.LoadResult.INITIALIZED_PRISTINE, UefiNvramStore.loadOrInit(varsFile, flash));
            assertEquals(pristineCrc, flash.computeCrc32());

            // Fresh pristine sparse file should be tiny (< 1 KiB, ~300 B!)
            UefiNvramStore.saveAtomic(varsFile, flash);
            assertTrue(varsFile.isFile());
            assertFalse(new File(tmpDir, fileName + ".tmp").exists());
            assertTrue(
                "Fresh tri-state sparse NVRAM should be < 1 KiB, got " + varsFile.length(),
                varsFile.length() < 1024L);

            // Simulate EDK II variable writes via CFI01 in sector 0 (offset 0x1000) and sector 2 (0x80000)
            flash.write32(0x1000L, 0x0040_0040);
            flash.write32(0x1000L, 0x424F_4F54); // "TOOB"
            flash.write32(0x1000L, 0x00FF_00FF);
            flash.write32(0x80000L, 0x0040_0040);
            flash.write32(0x80000L, 0x1234_5678);
            flash.write32(0x80000L, 0x00FF_00FF);
            assertTrue(flash.isDirty());
            long modifiedCrc = flash.computeCrc32();

            UefiNvramStore.saveAtomic(varsFile, flash);
            assertFalse("saveAtomic must clear dirty flag", flash.isDirty());
            assertTrue("Modified sparse NVRAM should stay compact (< 8 KiB)", varsFile.length() < 8192L);

            // Reload into a fresh blank flash -> bit-for-bit identical
            PFlashCfi01Device reloaded = new PFlashCfi01Device(
                PFlashCfi01Device.PFLASH1_BASE_ADDR,
                PFlashCfi01Device.DEFAULT_SIZE,
                false,
                (byte) 0x00);
            assertEquals(UefiNvramStore.LoadResult.LOADED_EXISTING, UefiNvramStore.loadOrInit(varsFile, reloaded));
            assertEquals(modifiedCrc, reloaded.computeCrc32());
            assertEquals(0x424F_4F54, reloaded.read32(0x1000L));
            assertEquals(0x1234_5678, reloaded.read32(0x80000L));

            // Inline byte-array round-trip (used by VmSnapshotStore PFLASH1_NVRAM_INLINE_SLOT = 2001)
            byte[] inlineBytes = UefiNvramStore.encodeSparseBytes(reloaded);
            PFlashCfi01Device inlineRestored = new PFlashCfi01Device(
                PFlashCfi01Device.PFLASH1_BASE_ADDR,
                PFlashCfi01Device.DEFAULT_SIZE,
                false,
                (byte) 0x00);
            UefiNvramStore.decodeSparseBytes(inlineBytes, inlineRestored);
            assertEquals(modifiedCrc, inlineRestored.computeCrc32());

            // Corruption case 1: flipped bit breaks CRC32 -> quarantined to .vars.corrupt & re-seeded pristine!
            byte[] corrupted = Files.readAllBytes(varsFile.toPath());
            corrupted[corrupted.length / 2] ^= 0x55;
            writeBytesToFile(varsFile, corrupted);
            File quarantineFile = new File(tmpDir, fileName + ".corrupt");
            assertFalse(quarantineFile.exists());

            assertEquals(
                UefiNvramStore.LoadResult.RECOVERED_FROM_CORRUPT,
                UefiNvramStore.loadOrInit(varsFile, reloaded));
            assertTrue("Corrupt file must be quarantined to .vars.corrupt", quarantineFile.isFile());
            assertEquals("Recovered flash must match pristine template bit-for-bit", pristineCrc, reloaded.computeCrc32());

            // Corruption case 2: valid CRC32 but missing "_FVH" at offset 0x28 -> quarantined & re-seeded pristine!
            reloaded.write32(0L, 0x0020_0020);
            reloaded.write32(0L, 0x00D0_00D0); // Erase sector 0 -> wipes "_FVH" at 0x28!
            reloaded.write32(0L, 0x00FF_00FF);
            assertFalse(UefiNvramStore.hasValidFvhSignature(reloaded));
            UefiNvramStore.saveAtomic(varsFile, reloaded);

            assertEquals(
                UefiNvramStore.LoadResult.RECOVERED_FROM_CORRUPT,
                UefiNvramStore.loadOrInit(varsFile, reloaded));
            assertTrue(UefiNvramStore.hasValidFvhSignature(reloaded));
            assertEquals(pristineCrc, reloaded.computeCrc32());
        } finally {
            UefiNvramStore.setNvramDirOverrideForTest(null);
            deleteTree(tmpDir);
        }
    }

    // -------------------------------------------------------------------------
    // 4. QemuFwCfgMmioDevice MMIO + DMA + Error Handling + NBT
    // -------------------------------------------------------------------------

    @Test
    public void testQemuFwCfgMmioDmaEntriesAndNbt() throws Exception {
        RamMemory ram = new RamMemory(64 * 1024);
        QemuFwCfgMmioDevice fwCfg = new QemuFwCfgMmioDevice(ram, 2500, false);

        // Verify DMA signature read at +0x10 ("QEMU CFG" big-endian)
        assertEquals(QemuFwCfgMmioDevice.FW_CFG_DMA_SIGNATURE, Long.reverseBytes(fwCfg.read64(0x10L)));

        // Legacy MMIO selector write (big-endian 16-bit on LE bus) + data reads
        fwCfg.write16(QemuFwCfgMmioDevice.REG_SELECTOR, be16ToLe(QemuFwCfgMmioDevice.FW_CFG_SIGNATURE));
        int sig = fwCfg.read32(QemuFwCfgMmioDevice.REG_DATA);
        byte[] sigBytes = new byte[] { (byte) sig, (byte) (sig >>> 8), (byte) (sig >>> 16), (byte) (sig >>> 24) };
        assertEquals("QEMU", new String(sigBytes, StandardCharsets.US_ASCII));

        fwCfg.write16(QemuFwCfgMmioDevice.REG_SELECTOR, be16ToLe(QemuFwCfgMmioDevice.FW_CFG_ID));
        assertEquals(0x03, fwCfg.read32(QemuFwCfgMmioDevice.REG_DATA));

        fwCfg.write16(QemuFwCfgMmioDevice.REG_SELECTOR, be16ToLe(QemuFwCfgMmioDevice.FW_CFG_NB_CPUS));
        assertEquals(1, fwCfg.read16(QemuFwCfgMmioDevice.REG_DATA));

        // DMA read of FW_CFG_FILE_DIR -> verify etc/boot-menu-wait present and NO bootorder!
        long descAddr = RAM_BASE + 0x1000L;
        long dirBufAddr = RAM_BASE + 0x2000L;
        int dirCtrl = (QemuFwCfgMmioDevice.FW_CFG_FILE_DIR << 16) | QemuFwCfgMmioDevice.DMA_CONTROL_SELECT
            | QemuFwCfgMmioDevice.DMA_CONTROL_READ;
        writeDmaDesc(ram, descAddr, dirCtrl, 4 + 64, dirBufAddr);
        fwCfg.write64(QemuFwCfgMmioDevice.REG_DMA_ADDR, Long.reverseBytes(descAddr));
        assertEquals(0, readRamBe32(ram, descAddr)); // Control cleared to 0 on completion

        byte[] dir = ram.readBytes(dirBufAddr, 4 + 64);
        int fileCount = readBe32(dir, 0);
        assertEquals(1, fileCount);
        int bootWaitSize = readBe32(dir, 4);
        int bootWaitSel = ((dir[8] & 0xFF) << 8) | (dir[9] & 0xFF);
        String fileName = readNullTerminatedAscii(dir, 12, 56);
        assertEquals("etc/boot-menu-wait", fileName);
        assertEquals(2, bootWaitSize);

        // DMA split 32-bit hi/lo write to read etc/boot-menu-wait payload (2-byte LE ms = 2500)
        long waitBufAddr = RAM_BASE + 0x3000L;
        int waitCtrl = (bootWaitSel << 16) | QemuFwCfgMmioDevice.DMA_CONTROL_SELECT
            | QemuFwCfgMmioDevice.DMA_CONTROL_READ;
        writeDmaDesc(ram, descAddr, waitCtrl, 2, waitBufAddr);
        fwCfg.write32(QemuFwCfgMmioDevice.REG_DMA_ADDR_HI, Integer.reverseBytes((int) (descAddr >>> 32)));
        fwCfg.write32(QemuFwCfgMmioDevice.REG_DMA_ADDR_LO, Integer.reverseBytes((int) descAddr));
        assertEquals(0, readRamBe32(ram, descAddr));
        assertEquals(2500, ram.read16(waitBufAddr) & 0xFFFF);

        // DMA CONTROL_SKIP + CONTROL_READ ("QEMU" skipping 2 bytes -> "MU")
        long skipBufAddr = RAM_BASE + 0x3100L;
        writeDmaDesc(
            ram,
            descAddr,
            (QemuFwCfgMmioDevice.FW_CFG_SIGNATURE << 16) | QemuFwCfgMmioDevice.DMA_CONTROL_SELECT
                | QemuFwCfgMmioDevice.DMA_CONTROL_SKIP,
            2,
            0L);
        fwCfg.write64(QemuFwCfgMmioDevice.REG_DMA_ADDR, Long.reverseBytes(descAddr));
        assertEquals(0, readRamBe32(ram, descAddr));

        writeDmaDesc(ram, descAddr, QemuFwCfgMmioDevice.DMA_CONTROL_READ, 2, skipBufAddr);
        fwCfg.write64(QemuFwCfgMmioDevice.REG_DMA_ADDR, Long.reverseBytes(descAddr));
        assertEquals(0, readRamBe32(ram, descAddr));
        assertEquals("MU", new String(ram.readBytes(skipBufAddr, 2), StandardCharsets.US_ASCII));

        // DMA CONTROL_WRITE safely ignored
        writeDmaDesc(ram, descAddr, QemuFwCfgMmioDevice.DMA_CONTROL_WRITE, 4, skipBufAddr);
        fwCfg.write64(QemuFwCfgMmioDevice.REG_DMA_ADDR, Long.reverseBytes(descAddr));
        assertEquals(0, readRamBe32(ram, descAddr));

        // Out-of-bounds DMA read sets CONTROL_ERROR (0x01)
        writeDmaDesc(ram, descAddr, QemuFwCfgMmioDevice.DMA_CONTROL_READ, 64, RAM_BASE + 0x10_0000L);
        fwCfg.write64(QemuFwCfgMmioDevice.REG_DMA_ADDR, Long.reverseBytes(descAddr));
        assertEquals(QemuFwCfgMmioDevice.DMA_CONTROL_ERROR, readRamBe32(ram, descAddr));

        // NBT save/restore round-trip
        fwCfg.write16(QemuFwCfgMmioDevice.REG_SELECTOR, be16ToLe(QemuFwCfgMmioDevice.FW_CFG_SIGNATURE));
        assertEquals('Q', fwCfg.read8(QemuFwCfgMmioDevice.REG_DATA));
        NBTTagCompound tag = fwCfg.saveState();

        QemuFwCfgMmioDevice restored = new QemuFwCfgMmioDevice(ram);
        restored.loadState(tag);
        assertEquals(2500, restored.getBootMenuWaitMs());
        assertEquals('E', restored.read8(QemuFwCfgMmioDevice.REG_DATA));
        assertEquals('M', restored.read8(QemuFwCfgMmioDevice.REG_DATA));
        assertEquals('U', restored.read8(QemuFwCfgMmioDevice.REG_DATA));
    }

    // -------------------------------------------------------------------------
    // 5. GoldfishRtcDevice Time Latch, Alarm IRQ & NBT
    // -------------------------------------------------------------------------

    @Test
    public void testGoldfishRtcTimeLatchAlarmIrqAndNbt() {
        PlicDevice plic = new PlicDevice();
        final AtomicLong fakeNow = new AtomicLong(0x0000_0005_FFFF_FF00L);
        GoldfishRtcDevice rtc = new GoldfishRtcDevice(plic, new GoldfishRtcDevice.NanoClock() {

            @Override
            public long currentEpochNanos() {
                return fakeNow.get();
            }
        });

        // Read TIME_LOW -> latches TIME_HIGH = 5; advance clock across 32-bit boundary before TIME_HIGH read!
        int lo = rtc.read32(GoldfishRtcDevice.REG_TIME_LOW);
        fakeNow.set(0x0000_0006_0000_0042L);
        int hi = rtc.read32(GoldfishRtcDevice.REG_TIME_HIGH);
        assertEquals(0xFFFF_FF00, lo);
        assertEquals(5, hi);

        // Next TIME_LOW read latches new high = 6
        assertEquals(0x0000_0042, rtc.read32(GoldfishRtcDevice.REG_TIME_LOW));
        assertEquals(6, rtc.read32(GoldfishRtcDevice.REG_TIME_HIGH));

        // Arm alarm at 0x0000_0006_0000_1000 with IRQ enabled -> not fired yet
        rtc.write32(GoldfishRtcDevice.REG_IRQ_ENABLED, 1);
        rtc.write32(GoldfishRtcDevice.REG_ALARM_HIGH, 6);
        rtc.write32(GoldfishRtcDevice.REG_ALARM_LOW, 0x0000_1000);
        assertEquals(1, rtc.read32(GoldfishRtcDevice.REG_ALARM_STATUS));
        assertFalse(plic.isIrqPending(GoldfishRtcDevice.IRQ_NUM));

        // Advance past alarm -> tick fires PLIC IRQ 19 & clears ALARM_STATUS
        fakeNow.set(0x0000_0006_0000_1000L);
        rtc.tick();
        assertEquals(0, rtc.read32(GoldfishRtcDevice.REG_ALARM_STATUS));
        assertTrue(plic.isIrqPending(GoldfishRtcDevice.IRQ_NUM));

        // CLEAR_INTERRUPT lowers PLIC IRQ 19
        rtc.write32(GoldfishRtcDevice.REG_CLEAR_INTERRUPT, 1);
        assertFalse(plic.isIrqPending(GoldfishRtcDevice.IRQ_NUM));

        // CLEAR_ALARM disarms an active alarm before firing
        rtc.write32(GoldfishRtcDevice.REG_ALARM_HIGH, 7);
        rtc.write32(GoldfishRtcDevice.REG_ALARM_LOW, 0);
        assertEquals(1, rtc.read32(GoldfishRtcDevice.REG_ALARM_STATUS));
        rtc.write32(GoldfishRtcDevice.REG_CLEAR_ALARM, 1);
        assertEquals(0, rtc.read32(GoldfishRtcDevice.REG_ALARM_STATUS));

        // Offset adjustment via TIME_LOW/TIME_HIGH writes + NBT save/restore
        rtc.write32(GoldfishRtcDevice.REG_TIME_HIGH, 0x10);
        rtc.write32(GoldfishRtcDevice.REG_TIME_LOW, 0x2000);
        assertEquals(0x0000_0010_0000_2000L, rtc.getCurrentTimeNanos());
        NBTTagCompound tag = rtc.saveState();

        PlicDevice plic2 = new PlicDevice();
        GoldfishRtcDevice restored = new GoldfishRtcDevice(plic2, new GoldfishRtcDevice.NanoClock() {

            @Override
            public long currentEpochNanos() {
                return fakeNow.get();
            }
        });
        restored.loadState(tag);
        assertEquals(0x0000_0010_0000_2000L, restored.getCurrentTimeNanos());
        assertEquals(1, restored.read32(GoldfishRtcDevice.REG_IRQ_ENABLED));
    }

    // -------------------------------------------------------------------------
    // 6. EDK II DTB, SBI v2.0 + Bus DBCN, VirtIO-SCSI, VirtIO-GPU & OcConsoleBridge
    // -------------------------------------------------------------------------

    @Test
    public void testDeviceTreeBuilderEdk2ModeBinaryFdt() {
        DeviceTreeBuilder.Config cfg = new DeviceTreeBuilder.Config(RAM_BASE, 128L * 1024L * 1024L)
            .setEdk2Mode(true)
            .setBootargs("stale-bootargs-must-be-omitted")
            .setInitrd(0x8400_0000L, 0x8440_0000L)
            .setVirtioBlkCount(1)
            .setVirtioNetEnabled(true)
            .setVirtioConsoleEnabled(true)
            .setFramebuffer(0x5000_0000L, 800, 600)
            .setVirtioInputEnabled(true)
            .setVirtioGpuEnabled(true)
            .setGfxAccelEnabled(true)
            .setOcBridgeEnabled(true)
            .setVirtioScsiEnabled(true);

        byte[] dtb = DeviceTreeBuilder.build(cfg);
        assertEquals(DeviceTreeBuilder.FDT_MAGIC, readBe32(dtb, 0));
        assertEquals(DeviceTreeBuilder.FDT_VERSION, readBe32(dtb, 20));

        Map<String, Map<String, byte[]>> tree = parseFdt(dtb);

        // /chosen: omits stale bootargs & initrd, keeps stdout-path, rng-seed, framebuffer
        Map<String, byte[]> chosen = tree.get("/chosen");
        assertNotNull(chosen);
        assertNull("EDK II DTB must omit stale /chosen/bootargs", chosen.get("bootargs"));
        assertNull("EDK II DTB must omit linux,initrd-start", chosen.get("linux,initrd-start"));
        assertNull("EDK II DTB must omit linux,initrd-end", chosen.get("linux,initrd-end"));
        assertEquals("/soc/serial@10000000", propStr(chosen.get("stdout-path")));
        assertEquals(DeviceTreeBuilder.RNG_SEED_BYTES, chosen.get("rng-seed").length);
        assertNotNull(tree.get("/chosen/framebuffer@50000000"));

        // /flash@20000000 dual PFlash0 + PFlash1
        Map<String, byte[]> flash = tree.get("/flash@20000000");
        assertNotNull(flash);
        assertEquals("cfi-flash", propStr(flash.get("compatible")));
        assertEquals(4, readBe32(flash.get("bank-width"), 0));
        byte[] flashReg = flash.get("reg");
        assertEquals(32, flashReg.length);
        assertEquals(0x2000_0000L, readBe64(flashReg, 0));
        assertEquals(0x0200_0000L, readBe64(flashReg, 8));
        assertEquals(0x2200_0000L, readBe64(flashReg, 16));
        assertEquals(0x0200_0000L, readBe64(flashReg, 24));

        // /fw-cfg@10100000
        Map<String, byte[]> fwCfg = tree.get("/fw-cfg@10100000");
        assertNotNull(fwCfg);
        assertEquals("qemu,fw-cfg-mmio", propStr(fwCfg.get("compatible")));
        assertEquals(0x1010_0000L, readBe64(fwCfg.get("reg"), 0));
        assertEquals(0x18L, readBe64(fwCfg.get("reg"), 8));
        assertNotNull(fwCfg.get("dma-coherent"));

        // /soc/rtc@101000
        Map<String, byte[]> rtc = tree.get("/soc/rtc@101000");
        assertNotNull(rtc);
        assertEquals("google,goldfish-rtc", propStr(rtc.get("compatible")));
        assertEquals(0x0010_1000L, readBe64(rtc.get("reg"), 0));
        assertEquals(0x1000L, readBe64(rtc.get("reg"), 8));
        assertEquals(2, readBe32(rtc.get("interrupt-parent"), 0));
        assertEquals(19, readBe32(rtc.get("interrupts"), 0));

        // /cpus/cpu@0 accurate ISA (rv64imafdcv_zicsr_zifencei_zba_zbb_zbs, no sstc/zicbom) + sv39
        Map<String, byte[]> cpu0 = tree.get("/cpus/cpu@0");
        String isa = propStr(cpu0.get("riscv,isa"));
        assertEquals("rv64imafdcv_zicsr_zifencei_zba_zbb_zbs", isa);
        assertFalse(isa.contains("sstc"));
        assertFalse(isa.contains("zicbom"));
        assertEquals("riscv,sv39", propStr(cpu0.get("mmu-type")));

        // Existing OC/T4/Linux nodes remain intact
        assertNotNull(tree.get("/soc/gfx_accel@1000e000"));
        assertNotNull(tree.get("/soc/virtio_mmio@10001000"));
        assertNotNull(tree.get("/soc/virtio_mmio@1000c000"));
        assertNotNull(tree.get("/soc/virtio_mmio@10010000"));
        assertNotNull(tree.get("/soc/virtio_mmio@10011000"));
    }

    @Test
    public void testSbiV20AndDbcnReadFromPFlash() throws Exception {
        RamMemory ram = new RamMemory(64 * 1024);
        PhysicalBus bus = new PhysicalBus(ram);
        PFlashCfi01Device pflash = new PFlashCfi01Device(
            PFlashCfi01Device.PFLASH0_BASE_ADDR,
            PFlashCfi01Device.SECTOR_SIZE,
            false,
            (byte) 0xFF);
        // Program "EDK2!" into PFlash0 at offset 0x20
        pflash.write32(0x20L, 0x0040_0040);
        pflash.write32(0x20L, ('E') | ('D' << 8) | ('K' << 16) | ('2' << 24));
        pflash.write32(0x24L, 0x0040_0040);
        pflash.write8(0x24L, '!');
        pflash.write32(0L, 0x00FF_00FF);
        bus.registerDevice(pflash);

        ClintDevice clint = new ClintDevice();
        Uart16550Device uart = new Uart16550Device();
        bus.registerDevice(uart);
        SbiHandler sbi = new SbiHandler(clint, uart);
        RiscVCpu cpu = new RiscVCpu(bus);
        cpu.reset(RAM_BASE);

        // Spec version must be SBI v2.0 (0x0200_0000)
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_BASE);
        cpu.setReg(RiscVCpu.REG_A6, 0L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_SUCCESS, cpu.getReg(RiscVCpu.REG_A0));
        assertEquals(0x0200_0000L, cpu.getReg(RiscVCpu.REG_A1));

        // DBCN write reading string directly from PFlash via cpu.getBus()
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_DBCN);
        cpu.setReg(RiscVCpu.REG_A6, 0L);
        cpu.setReg(RiscVCpu.REG_A0, 5L);
        cpu.setReg(RiscVCpu.REG_A1, PFlashCfi01Device.PFLASH0_BASE_ADDR + 0x20L);
        cpu.setReg(RiscVCpu.REG_A2, 0L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_SUCCESS, cpu.getReg(RiscVCpu.REG_A0));
        assertEquals(5L, cpu.getReg(RiscVCpu.REG_A1));
        assertEquals("EDK2!", uart.drainTxString());

        // DBCN write from side-effecting MMIO (UART) or unmapped address must fail cleanly
        cpu.setReg(RiscVCpu.REG_A7, SbiHandler.EID_DBCN);
        cpu.setReg(RiscVCpu.REG_A6, 0L);
        cpu.setReg(RiscVCpu.REG_A0, 4L);
        cpu.setReg(RiscVCpu.REG_A1, Uart16550Device.BASE_ADDR);
        cpu.setReg(RiscVCpu.REG_A2, 0L);
        sbi.handle(cpu);
        assertEquals(SbiHandler.SBI_ERR_INVALID_ADDRESS, cpu.getReg(RiscVCpu.REG_A0));
    }

    @Test
    public void testVirtioScsiRequestSenseNonZeroLunsAndSubwordConfigWrites() throws Exception {
        RamMemory ram = new RamMemory(256 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioScsiDevice scsi = new VirtioScsiDevice(ram, plic);

        // Verify write8 and write16 config updates at sense_size (+20) and cdb_size (+24)
        scsi.write16(VirtioScsiDevice.REG_CONFIG_BASE + 20L, 64);
        assertEquals(64, scsi.read32(VirtioScsiDevice.REG_CONFIG_BASE + 20L));
        // Byte-wise write of 256 (0x0100) into sense_size
        scsi.write8(VirtioScsiDevice.REG_CONFIG_BASE + 20L, 0x00);
        scsi.write8(VirtioScsiDevice.REG_CONFIG_BASE + 21L, 0x01);
        assertEquals(256, scsi.read32(VirtioScsiDevice.REG_CONFIG_BASE + 20L));
        // Reset back to default 96 via write16
        scsi.write16(VirtioScsiDevice.REG_CONFIG_BASE + 20L, VirtioScsiDevice.DEFAULT_SENSE_SIZE);
        assertEquals(VirtioScsiDevice.DEFAULT_SENSE_SIZE, scsi.read32(VirtioScsiDevice.REG_CONFIG_BASE + 20L));

        scsi.write8(VirtioScsiDevice.REG_CONFIG_BASE + 24L, 24);
        assertEquals(24, scsi.read32(VirtioScsiDevice.REG_CONFIG_BASE + 24L));
        scsi.write16(VirtioScsiDevice.REG_CONFIG_BASE + 24L, VirtioScsiDevice.DEFAULT_CDB_SIZE);
        assertEquals(VirtioScsiDevice.DEFAULT_CDB_SIZE, scsi.read32(VirtioScsiDevice.REG_CONFIG_BASE + 24L));

        // Attach a target on slot 0 (empty optical drive -> TUR latches NOT_READY/MEDIUM_NOT_PRESENT)
        scsi.attachTarget(0, VirtioScsiDevice.TargetKind.OPTICAL, null, "EDK2 CD-ROM", "TestDrive", false);

        // Configure queue 2 (requestq)
        long descAddr = RAM_BASE + 0x1000L;
        long availAddr = RAM_BASE + 0x2000L;
        long usedAddr = RAM_BASE + 0x3000L;
        scsi.write32(VirtioScsiDevice.REG_STATUS, 0x0B);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_SEL, VirtioScsiDevice.QUEUE_REQUEST);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_NUM, 16);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_DESC_LOW, (int) descAddr);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_DESC_HIGH, (int) (descAddr >>> 32));
        scsi.write32(VirtioScsiDevice.REG_QUEUE_DRIVER_LOW, (int) availAddr);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_DRIVER_HIGH, (int) (availAddr >>> 32));
        scsi.write32(VirtioScsiDevice.REG_QUEUE_DEVICE_LOW, (int) usedAddr);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_DEVICE_HIGH, (int) (usedAddr >>> 32));
        scsi.write32(VirtioScsiDevice.REG_QUEUE_READY, 1);
        scsi.write32(VirtioScsiDevice.REG_STATUS, 0x0F);

        int[] availIdx = new int[] { 0 };

        // Unsupported opcode on LUN 0 latches ILLEGAL_REQUEST / INVALID_COMMAND_OPCODE (0x05/0x20/0x00)
        byte[] badResp = execScsiCmd(
            ram,
            scsi,
            descAddr,
            availAddr,
            availIdx,
            0,
            0,
            new byte[] { (byte) 0xFE, 0, 0, 0, 0, 0 },
            0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_CHECK_CONDITION, badResp[10] & 0xFF);

        // REQUEST_SENSE (0x03) returns 18-byte fixed sense 0x05/0x20/0x00 AND clears latched sense
        byte[] rs1 = execScsiCmd(
            ram,
            scsi,
            descAddr,
            availAddr,
            availIdx,
            0,
            0,
            new byte[] { 0x03, 0, 0, 0, 18, 0 },
            18);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, rs1[10] & 0xFF);
        int dataInOff = 12 + VirtioScsiDevice.DEFAULT_SENSE_SIZE;
        assertEquals(0x70, rs1[dataInOff] & 0xFF);
        assertEquals(0x05, rs1[dataInOff + 2] & 0x0F);
        assertEquals(0x20, rs1[dataInOff + 12] & 0xFF);

        // Subsequent REQUEST_SENSE reflects cleared latched sense (no longer 0x05/0x20)
        byte[] rs2 = execScsiCmd(
            ram,
            scsi,
            descAddr,
            availAddr,
            availIdx,
            0,
            0,
            new byte[] { 0x03, 0, 0, 0, 18, 0 },
            18);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, rs2[10] & 0xFF);
        assertEquals(0x70, rs2[dataInOff] & 0xFF);
        assertEquals(0x02, rs2[dataInOff + 2] & 0x0F); // Empty optical tray -> NOT_READY
        assertEquals(0x3A, rs2[dataInOff + 12] & 0xFF);

        // LUNs 1..7: INQUIRY returns PQ=0x7F; TEST_UNIT_READY returns CHECK_CONDITION 0x05/0x25/0x00;
        // REQUEST_SENSE returns 18-byte fixed sense 0x05/0x25/0x00
        for (int lun = 1; lun <= 7; lun++) {
            byte[] inq = execScsiCmd(
                ram,
                scsi,
                descAddr,
                availAddr,
                availIdx,
                0,
                lun,
                new byte[] { 0x12, 0, 0, 0, 36, 0 },
                36);
            assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, inq[10] & 0xFF);
            assertEquals(0x7F, inq[dataInOff] & 0xFF);

            byte[] tur = execScsiCmd(
                ram,
                scsi,
                descAddr,
                availAddr,
                availIdx,
                0,
                lun,
                new byte[] { 0x00, 0, 0, 0, 0, 0 },
                0);
            assertEquals(VirtioScsiDevice.SCSI_STATUS_CHECK_CONDITION, tur[10] & 0xFF);
            assertEquals(0x05, tur[12 + 2] & 0x0F);
            assertEquals(0x25, tur[12 + 12] & 0xFF);
            assertEquals(0x00, tur[12 + 13] & 0xFF);

            byte[] lunRs = execScsiCmd(
                ram,
                scsi,
                descAddr,
                availAddr,
                availIdx,
                0,
                lun,
                new byte[] { 0x03, 0, 0, 0, 18, 0 },
                18);
            assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, lunRs[10] & 0xFF);
            assertEquals(0x70, lunRs[dataInOff] & 0xFF);
            assertEquals(0x05, lunRs[dataInOff + 2] & 0x0F);
            assertEquals(0x25, lunRs[dataInOff + 12] & 0xFF);
        }
    }

    @Test
    public void testVirtioGpuResetClearsScanoutHasVisiblePixels() throws Exception {
        RamMemory ram = new RamMemory(256 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioGpuDevice gpu = new VirtioGpuDevice(ram, plic, 64, 64);

        long descAddr = RAM_BASE + 0x1000L;
        long availAddr = RAM_BASE + 0x2000L;
        long usedAddr = RAM_BASE + 0x3000L;
        long reqAddr = RAM_BASE + 0x4000L;
        long respAddr = RAM_BASE + 0x5000L;
        long fbAddr = RAM_BASE + 0x10000L;

        int[] avail = new int[] { 0 };
        setupGpuQueue(gpu, descAddr, availAddr, usedAddr);

        // Create 16x16 resource, attach non-zero pixels, transfer, set scanout, flush -> visible = true
        byte[] create = new byte[40];
        putLe32(create, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_CREATE_2D);
        putLe32(create, 24, 1);
        putLe32(create, 28, VirtioGpuDevice.VIRTIO_GPU_FORMAT_B8G8R8X8_UNORM);
        putLe32(create, 32, 16);
        putLe32(create, 36, 16);
        submitGpuCmd(ram, gpu, descAddr, availAddr, avail, reqAddr, create, respAddr, 24);

        ram.write32(fbAddr, 0x00FF_AA33); // Non-zero pixel
        byte[] attach = new byte[48];
        putLe32(attach, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_ATTACH_BACKING);
        putLe32(attach, 24, 1);
        putLe32(attach, 28, 1);
        putLe64(attach, 32, fbAddr);
        putLe32(attach, 40, 16 * 16 * 4);
        submitGpuCmd(ram, gpu, descAddr, availAddr, avail, reqAddr, attach, respAddr, 24);

        byte[] xfer = new byte[56];
        putLe32(xfer, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_TRANSFER_TO_HOST_2D);
        putLe32(xfer, 32, 16);
        putLe32(xfer, 36, 16);
        putLe32(xfer, 48, 1);
        submitGpuCmd(ram, gpu, descAddr, availAddr, avail, reqAddr, xfer, respAddr, 24);

        byte[] scan = new byte[48];
        putLe32(scan, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_SET_SCANOUT);
        putLe32(scan, 32, 16);
        putLe32(scan, 36, 16);
        putLe32(scan, 44, 1);
        submitGpuCmd(ram, gpu, descAddr, availAddr, avail, reqAddr, scan, respAddr, 24);

        byte[] flush = new byte[48];
        putLe32(flush, 0, VirtioGpuDevice.VIRTIO_GPU_CMD_RESOURCE_FLUSH);
        putLe32(flush, 32, 16);
        putLe32(flush, 36, 16);
        putLe32(flush, 40, 1);
        submitGpuCmd(ram, gpu, descAddr, availAddr, avail, reqAddr, flush, respAddr, 24);

        assertTrue(gpu.hasActiveScanout());
        assertTrue(gpu.hasVisibleScanoutContent());

        // Simulate EDK II ExitBootServices (VirtioGpuDxe writes REG_STATUS = 0)
        gpu.write32(VirtioGpuDevice.REG_STATUS, 0);
        assertFalse(gpu.hasActiveScanout());
        assertFalse(gpu.hasVisibleScanoutContent());

        // Re-initialize and attach an ALL-BLACK (0x00000000) resource: if scanoutHasVisiblePixels
        // had leaked across resetDeviceState(), hasVisibleScanoutContent() would falsely return true!
        avail[0] = 0;
        ram.write16(availAddr + 2L, 0);
        ram.write16(usedAddr + 2L, 0);
        ram.write32(fbAddr, 0x0000_0000);
        setupGpuQueue(gpu, descAddr, availAddr, usedAddr);
        submitGpuCmd(ram, gpu, descAddr, availAddr, avail, reqAddr, create, respAddr, 24);
        submitGpuCmd(ram, gpu, descAddr, availAddr, avail, reqAddr, attach, respAddr, 24);
        submitGpuCmd(ram, gpu, descAddr, availAddr, avail, reqAddr, xfer, respAddr, 24);
        submitGpuCmd(ram, gpu, descAddr, availAddr, avail, reqAddr, scan, respAddr, 24);
        submitGpuCmd(ram, gpu, descAddr, availAddr, avail, reqAddr, flush, respAddr, 24);
        assertTrue(gpu.hasActiveScanout());
        assertFalse(
            "resetDeviceState() must clear scanoutHasVisiblePixels so a new blank scanout is not marked visible",
            gpu.hasVisibleScanoutContent());
    }

    @Test
    public void testOcConsoleBridgeEdk2ZeroPaddedThreeDigitCsi() {
        OcConsoleBridge bridge = new OcConsoleBridge(80, 25);

        // EDK II TerminalDxe / UiApp zero-padded 3-digit CUP, CUF, CUB, and mode reset ESC[=3h
        bridge.feedOutput("\033[=3h\033[001;001HSTART");
        assertEquals(0, bridge.getCursorY());
        assertEquals(5, bridge.getCursorX());
        assertTrue(
            bridge.getRowText(0)
                .startsWith("START"));

        // \x1b[001C moves right by 1 -> col 6; \x1b[002D moves left by 2 -> col 4
        bridge.feedOutput("\033[001C");
        assertEquals(6, bridge.getCursorX());
        bridge.feedOutput("\033[002D");
        assertEquals(4, bridge.getCursorX());

        // 3-digit coordinates inside screen
        bridge.feedOutput("\033[012;034HUEFI");
        assertEquals(11, bridge.getCursorY());
        assertEquals(37, bridge.getCursorX());
        assertEquals(
            "UEFI",
            bridge.getRowText(11)
                .substring(33, 37));

        // 3-digit out-of-range coordinates (wide EDK II ConOut mode >80 cols) clamp safely
        bridge.feedOutput("\033[099;150H");
        assertEquals(24, bridge.getCursorY());
        assertEquals(79, bridge.getCursorX());

        // Zero parameters \x1b[000;000H default to (1,1) -> (0,0)
        bridge.feedOutput("\033[000;000H");
        assertEquals(0, bridge.getCursorY());
        assertEquals(0, bridge.getCursorX());

        // Malformed private marker after digits is ignored cleanly without moving cursor or printing garbage
        bridge.feedOutput("\033[010?020H");
        assertEquals(0, bridge.getCursorY());
        assertEquals(0, bridge.getCursorX());

        // DEL (0x7F) embedded in CSI is ignored per VT500
        bridge.feedOutput("\033[00\u007f5;00\u007f7H");
        assertEquals(4, bridge.getCursorY());
        assertEquals(6, bridge.getCursorX());
    }

    @Test
    public void testUefiNvramDirtyGenerationPostCaptureAndConcurrentSaveAtomic() throws Exception {
        File tmpDir = Files.createTempDirectory("ocriscv-uefi-nvram-race")
            .toFile();
        try {
            File varsFile = new File(tmpDir, "race_vm.vars");
            PFlashCfi01Device flash = Edk2FirmwareAssets.createPristineVarsFlashDevice();
            long gen0 = flash.getDirtyGeneration();

            // 1. Every mutation increments dirtyGeneration monotonically.
            flash.write32(0x1000L, 0x0040_0040);
            flash.write32(0x1000L, 0x1122_3344);
            flash.write32(0x1000L, 0x00FF_00FF);
            long gen1 = flash.getDirtyGeneration();
            assertTrue("Word program must advance dirtyGeneration", gen1 > gen0);
            assertTrue(flash.isDirty());

            // Buffered write (0xE8)
            flash.write32(0x2000L, 0x00E8_00E8);
            flash.write32(0x2000L, 0x0000_0000); // 1 word
            flash.write32(0x2000L, 0x5566_7788);
            flash.write32(0x2000L, 0x00D0_00D0);
            flash.write32(0x2000L, 0x00FF_00FF);
            long gen2 = flash.getDirtyGeneration();
            assertTrue("Buffered write must advance dirtyGeneration", gen2 > gen1);

            // Sector erase (0x20 + 0xD0) on sector 2 (leave sector 0 "_FVH" intact)
            flash.write32(0x80000L, 0x0020_0020);
            flash.write32(0x80000L, 0x00D0_00D0);
            flash.write32(0x80000L, 0x00FF_00FF);
            long gen3 = flash.getDirtyGeneration();
            assertTrue("Sector erase must advance dirtyGeneration", gen3 > gen2);

            // 2. Post-capture mutation MUST NOT lose isDirty() when clearing with stale capturedGen!
            long capturedGen = flash.getDirtyGeneration();
            flash.write32(0x80004L, 0x0040_0040);
            flash.write32(0x80004L, 0xCAFE_BABE);
            flash.write32(0x80004L, 0x00FF_00FF);
            long afterMutationGen = flash.getDirtyGeneration();
            assertTrue("Post-capture mutation must advance dirtyGeneration", afterMutationGen > capturedGen);
            assertFalse(
                "Stale generation must NOT clear dirty flag after post-capture mutation",
                flash.clearDirtyIfGenerationMatches(capturedGen));
            assertTrue("Flash MUST remain dirty after stale clearDirtyIfGenerationMatches", flash.isDirty());

            assertTrue(
                "Matching generation must clear dirty flag",
                flash.clearDirtyIfGenerationMatches(afterMutationGen));
            assertFalse("Flash dirty flag must be cleared on exact generation match", flash.isDirty());

            // markDirty() also advances dirtyGeneration
            flash.markDirty();
            assertTrue(flash.getDirtyGeneration() > afterMutationGen);
            assertTrue(flash.isDirty());
            UefiNvramStore.saveAtomic(varsFile, flash);
            assertFalse(flash.isDirty());

            // 3. Concurrent writer (CFI01 erases + writes) vs saver (UefiNvramStore.saveAtomic):
            //    Must never produce a torn/corrupt .vars file and must never lose final dirty state.
            final AtomicBoolean stopWriter = new AtomicBoolean(false);
            final AtomicReference<Throwable> writerErr = new AtomicReference<Throwable>();
            final CountDownLatch writerStarted = new CountDownLatch(1);
            Thread writer = new Thread(new Runnable() {

                @Override
                public void run() {
                    writerStarted.countDown();
                    try {
                        for (int iter = 0; iter < 64 && !stopWriter.get(); iter++) {
                            // Erase sector 2 (offset 0x80000, leaving sector 0 "_FVH" valid) then program pattern
                            flash.write32(0x80000L, 0x0020_0020);
                            flash.write32(0x80000L, 0x00D0_00D0);
                            flash.write32(0x80000L, 0x00FF_00FF);
                            int marker = 0xAA00_0000 | iter;
                            for (int w = 0; w < 16; w++) {
                                long off = 0x80000L + (long) w * 4L;
                                flash.write32(off, 0x0040_0040);
                                flash.write32(off, marker ^ (w << 16));
                            }
                            flash.write32(0x80000L, 0x00FF_00FF);
                            if ((iter & 3) == 0) {
                                Thread.yield();
                            }
                        }
                    } catch (Throwable t) {
                        writerErr.set(t);
                    }
                }
            }, "pflash-concurrent-writer");
            writer.start();
            assertTrue(writerStarted.await(2L, TimeUnit.SECONDS));

            int saves = 0;
            PFlashCfi01Device verifier = Edk2FirmwareAssets.createPristineVarsFlashDevice();
            while (writer.isAlive() || saves < 8) {
                UefiNvramStore.saveAtomic(varsFile, flash);
                saves++;
                // Every persisted .vars file must decode cleanly without CRC/Deflate corruption!
                assertEquals(
                    UefiNvramStore.LoadResult.LOADED_EXISTING,
                    UefiNvramStore.loadOrInit(varsFile, verifier));
                if (!writer.isAlive() && saves >= 8) {
                    break;
                }
            }
            writer.join(5000L);
            assertFalse("Writer thread must finish cleanly", writer.isAlive());
            assertNull("Writer thread must not throw", writerErr.get());

            // Final dirty-gated flush MUST make disk match flash bit-for-bit (proving no lost dirty flag!)
            if (flash.isDirty()) {
                UefiNvramStore.saveAtomic(varsFile, flash);
            }
            assertFalse(flash.isDirty());
            assertEquals(
                UefiNvramStore.LoadResult.LOADED_EXISTING,
                UefiNvramStore.loadOrInit(varsFile, verifier));
            assertEquals(
                "Final persisted .vars must match live PFlash1 bit-for-bit after concurrent writes",
                flash.computeCrc32(),
                verifier.computeCrc32());

            // 4. Direct concurrent saveAtomic() callers must NOT collide on .tmp filenames.
            final CountDownLatch bothReady = new CountDownLatch(2);
            final CountDownLatch go = new CountDownLatch(1);
            final AtomicReference<Throwable> saverErr = new AtomicReference<Throwable>();
            Runnable concurrentSaver = new Runnable() {

                @Override
                public void run() {
                    bothReady.countDown();
                    try {
                        assertTrue(go.await(2L, TimeUnit.SECONDS));
                        for (int i = 0; i < 10; i++) {
                            UefiNvramStore.saveAtomic(varsFile, flash);
                        }
                    } catch (Throwable t) {
                        saverErr.compareAndSet(null, t);
                    }
                }
            };
            Thread s1 = new Thread(concurrentSaver, "nvram-saver-1");
            Thread s2 = new Thread(concurrentSaver, "nvram-saver-2");
            s1.start();
            s2.start();
            assertTrue(bothReady.await(2L, TimeUnit.SECONDS));
            go.countDown();
            s1.join(5000L);
            s2.join(5000L);
            assertNull("Concurrent saveAtomic callers must not collide on .tmp files", saverErr.get());

            // Verify zero leftover .tmp files in directory!
            String[] remaining = tmpDir.list();
            assertNotNull(remaining);
            for (int i = 0; i < remaining.length; i++) {
                assertFalse("Leftover temp file found: " + remaining[i], remaining[i].endsWith(".tmp"));
            }
        } finally {
            deleteTree(tmpDir);
        }
    }

    @Test
    public void testOcConsoleBridgeVirtualResizePersistenceAndBackwardCompat() {
        OcConsoleBridge src = new OcConsoleBridge(80, 25);
        assertFalse(src.isAllowGuestWindowResize());
        assertFalse(src.isGuestWindowResized());
        assertEquals(80, src.getPhysicalWidth());
        assertEquals(25, src.getPhysicalHeight());

        // When allowGuestWindowResize is false, XTWINOPS 8 MUST be ignored.
        src.feedOutput("\033[8;056;240t");
        assertEquals(80, src.getWidth());
        assertEquals(25, src.getHeight());
        assertFalse(src.isGuestWindowResized());

        // Enable EDK II pre-OS guest resize -> XTWINOPS 8 resizes virtual canvas while keeping physical 80x25.
        src.setAllowGuestWindowResize(true);
        src.feedOutput("\033[8;056;240tEDK2-TUI-OK");
        assertTrue(src.isGuestWindowResized());
        assertEquals(240, src.getWidth());
        assertEquals(56, src.getHeight());
        assertEquals(80, src.getPhysicalWidth());
        assertEquals(25, src.getPhysicalHeight());

        NBTTagCompound tag = new NBTTagCompound();
        src.save(tag);
        assertEquals(80, tag.getInteger("physicalWidth"));
        assertEquals(25, tag.getInteger("physicalHeight"));
        assertTrue(tag.getBoolean("guestWindowResized"));

        // Restore into a fresh bridge and enable pre-OS guest resize BEFORE live physical screen sync.
        OcConsoleBridge restored = new OcConsoleBridge(80, 25);
        restored.load(tag);
        restored.setAllowGuestWindowResize(true);
        assertTrue(restored.isGuestWindowResized());
        assertEquals(240, restored.getWidth());
        assertEquals(56, restored.getHeight());
        assertEquals(80, restored.getPhysicalWidth());
        assertEquals(25, restored.getPhysicalHeight());

        // Live physical screen sync updates physicalWidth/Height WITHOUT shrinking virtual 240x56 canvas!
        restored.resize(120, 40);
        assertEquals(240, restored.getWidth());
        assertEquals(56, restored.getHeight());
        assertEquals(120, restored.getPhysicalWidth());
        assertEquals(40, restored.getPhysicalHeight());
        assertTrue(restored.getScreenText().contains("EDK2-TUI-OK"));

        // Hand-off to OS restores physical 120x40 dimensions and disables guest resize.
        restored.restorePhysicalSize();
        assertFalse(restored.isGuestWindowResized());
        assertFalse(restored.isAllowGuestWindowResize());
        assertEquals(120, restored.getWidth());
        assertEquals(40, restored.getHeight());

        // Backward compatibility: legacy NBT without physicalWidth/physicalHeight/guestWindowResized loads cleanly.
        tag.removeTag("physicalWidth");
        tag.removeTag("physicalHeight");
        tag.removeTag("guestWindowResized");
        OcConsoleBridge legacy = new OcConsoleBridge(80, 25);
        legacy.load(tag);
        assertFalse(legacy.isGuestWindowResized());
        assertEquals(240, legacy.getWidth());
        assertEquals(56, legacy.getHeight());
        assertEquals(240, legacy.getPhysicalWidth());
        assertEquals(56, legacy.getPhysicalHeight());
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static byte[] readAllBytes(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        } finally {
            in.close();
        }
    }

    private static String computeFlashSha256(PFlashCfi01Device flash) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] pageBuf = new byte[PFlashCfi01Device.PAGE_SIZE];
        int pages = flash.getPageCount();
        for (int p = 0; p < pages; p++) {
            flash.copyPage(p, pageBuf, 0);
            md.update(pageBuf, 0, pageBuf.length);
        }
        return toHex(md.digest());
    }

    private static String computeFileSha256(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        InputStream in = new FileInputStream(file);
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) {
                md.update(buf, 0, n);
            }
        } finally {
            in.close();
        }
        return toHex(md.digest());
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (int i = 0; i < bytes.length; i++) {
            sb.append(String.format("%02x", bytes[i] & 0xFF));
        }
        return sb.toString();
    }

    private static void writeBytesToFile(File f, byte[] data) throws IOException {
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(data);
        } finally {
            fos.close();
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (int i = 0; i < children.length; i++) {
                deleteTree(children[i]);
            }
        }
        f.delete();
    }

    private static int be16ToLe(int selector) {
        return ((selector & 0xFF) << 8) | ((selector >>> 8) & 0xFF);
    }

    private static void writeDmaDesc(RamMemory ram, long descAddr, int control, int length, long address)
        throws TrapException {
        byte[] desc = new byte[16];
        putBe32(desc, 0, control);
        putBe32(desc, 4, length);
        putBe64(desc, 8, address);
        ram.writeBytes(descAddr, desc, 0, 16);
    }

    private static int readRamBe32(RamMemory ram, long addr) throws TrapException {
        byte[] b = ram.readBytes(addr, 4);
        return readBe32(b, 0);
    }

    private static void putBe32(byte[] dst, int off, int v) {
        dst[off] = (byte) (v >>> 24);
        dst[off + 1] = (byte) (v >>> 16);
        dst[off + 2] = (byte) (v >>> 8);
        dst[off + 3] = (byte) v;
    }

    private static void putBe64(byte[] dst, int off, long v) {
        putBe32(dst, off, (int) (v >>> 32));
        putBe32(dst, off + 4, (int) v);
    }

    private static void putLe32(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putLe64(byte[] dst, int off, long v) {
        putLe32(dst, off, (int) v);
        putLe32(dst, off + 4, (int) (v >>> 32));
    }

    private static int readBe32(byte[] src, int off) {
        return ((src[off] & 0xFF) << 24) | ((src[off + 1] & 0xFF) << 16)
            | ((src[off + 2] & 0xFF) << 8)
            | (src[off + 3] & 0xFF);
    }

    private static long readBe64(byte[] src, int off) {
        long hi = readBe32(src, off) & 0xFFFF_FFFFL;
        long lo = readBe32(src, off + 4) & 0xFFFF_FFFFL;
        return (hi << 32) | lo;
    }

    private static String readNullTerminatedAscii(byte[] src, int off, int maxLen) {
        int end = off;
        int limit = Math.min(src.length, off + maxLen);
        while (end < limit && src[end] != 0) {
            end++;
        }
        return new String(src, off, end - off, StandardCharsets.US_ASCII);
    }

    private static String propStr(byte[] raw) {
        assertNotNull(raw);
        int len = raw.length;
        while (len > 0 && raw[len - 1] == 0) {
            len--;
        }
        return new String(raw, 0, len, StandardCharsets.UTF_8);
    }

    private static Map<String, Map<String, byte[]>> parseFdt(byte[] dtb) {
        int offStruct = readBe32(dtb, 8);
        int offStrings = readBe32(dtb, 12);
        int sizeStrings = readBe32(dtb, 32);
        int sizeStruct = readBe32(dtb, 36);

        Map<String, Map<String, byte[]>> nodes = new LinkedHashMap<String, Map<String, byte[]>>();
        List<String> stack = new ArrayList<String>();
        int pos = offStruct;
        int end = offStruct + sizeStruct;
        while (pos < end) {
            int token = readBe32(dtb, pos);
            pos += 4;
            if (token == DeviceTreeBuilder.FDT_BEGIN_NODE) {
                int nameStart = pos;
                while (dtb[pos] != 0) {
                    pos++;
                }
                String name = new String(dtb, nameStart, pos - nameStart, StandardCharsets.UTF_8);
                pos = (pos + 4) & ~3;
                String fullPath;
                if (stack.isEmpty()) {
                    fullPath = "/";
                } else {
                    String parent = stack.get(stack.size() - 1);
                    fullPath = "/".equals(parent) ? ("/" + name) : (parent + "/" + name);
                }
                stack.add(fullPath);
                nodes.put(fullPath, new LinkedHashMap<String, byte[]>());
            } else if (token == DeviceTreeBuilder.FDT_END_NODE) {
                stack.remove(stack.size() - 1);
            } else if (token == DeviceTreeBuilder.FDT_PROP) {
                int len = readBe32(dtb, pos);
                int nameOff = readBe32(dtb, pos + 4);
                pos += 8;
                byte[] val = Arrays.copyOfRange(dtb, pos, pos + len);
                pos = (pos + len + 3) & ~3;
                String propName = readNullTerminatedAscii(dtb, offStrings + nameOff, sizeStrings - nameOff);
                nodes.get(stack.get(stack.size() - 1))
                    .put(propName, val);
            } else if (token == DeviceTreeBuilder.FDT_END) {
                break;
            }
        }
        return nodes;
    }

    private static byte[] execScsiCmd(RamMemory ram, VirtioScsiDevice scsi, long descAddr, long availAddr,
        int[] availIdx, int target, int lun, byte[] cdb, int dataInLen) throws TrapException {
        long reqAddr = RAM_BASE + 0x8000L;
        long respAddr = RAM_BASE + 0x9000L;
        int reqLen = 19 + VirtioScsiDevice.DEFAULT_CDB_SIZE;
        int respLen = 12 + VirtioScsiDevice.DEFAULT_SENSE_SIZE + dataInLen;

        byte[] req = new byte[reqLen];
        req[0] = 1;
        req[1] = (byte) target;
        req[2] = (byte) (((lun >>> 8) & 0x3F) | 0x40); // EDK II VirtioScsiDxe flat-space LUN encoding!
        req[3] = (byte) (lun & 0xFF);
        System.arraycopy(cdb, 0, req, 19, Math.min(cdb.length, VirtioScsiDevice.DEFAULT_CDB_SIZE));
        ram.writeBytes(reqAddr, req, 0, reqLen);
        ram.writeBytes(respAddr, new byte[respLen], 0, respLen);

        // Desc 0: req (read), Desc 1: resp + dataIn (write)
        writeVirtDesc(ram, descAddr, 0, reqAddr, reqLen, VirtioScsiDevice.VRING_DESC_F_NEXT, 1);
        writeVirtDesc(ram, descAddr, 1, respAddr, respLen, VirtioScsiDevice.VRING_DESC_F_WRITE, 0);

        int slot = availIdx[0] % 16;
        ram.write16(availAddr + 4L + (long) slot * 2L, 0);
        availIdx[0] = (availIdx[0] + 1) & 0xFFFF;
        ram.write16(availAddr + 2L, availIdx[0]);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_NOTIFY, VirtioScsiDevice.QUEUE_REQUEST);
        return ram.readBytes(respAddr, respLen);
    }

    private static void setupGpuQueue(VirtioGpuDevice gpu, long descAddr, long availAddr, long usedAddr) {
        gpu.write32(VirtioGpuDevice.REG_STATUS, 0x0B);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_SEL, VirtioGpuDevice.QUEUE_CONTROL);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_NUM, 16);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_LOW, (int) descAddr);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DESC_HIGH, (int) (descAddr >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_LOW, (int) availAddr);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DRIVER_HIGH, (int) (availAddr >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_LOW, (int) usedAddr);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_DEVICE_HIGH, (int) (usedAddr >>> 32));
        gpu.write32(VirtioGpuDevice.REG_QUEUE_READY, 1);
        gpu.write32(VirtioGpuDevice.REG_STATUS, 0x0F);
    }

    private static byte[] submitGpuCmd(RamMemory ram, VirtioGpuDevice gpu, long descAddr, long availAddr,
        int[] availIdx, long reqAddr, byte[] req, long respAddr, int respLen) throws TrapException {
        ram.writeBytes(reqAddr, req, 0, req.length);
        ram.writeBytes(respAddr, new byte[respLen], 0, respLen);
        writeVirtDesc(ram, descAddr, 0, reqAddr, req.length, VirtioGpuDevice.VRING_DESC_F_NEXT, 1);
        writeVirtDesc(ram, descAddr, 1, respAddr, respLen, VirtioGpuDevice.VRING_DESC_F_WRITE, 0);
        int slot = availIdx[0] % 16;
        ram.write16(availAddr + 4L + (long) slot * 2L, 0);
        availIdx[0] = (availIdx[0] + 1) & 0xFFFF;
        ram.write16(availAddr + 2L, availIdx[0]);
        gpu.write32(VirtioGpuDevice.REG_QUEUE_NOTIFY, VirtioGpuDevice.QUEUE_CONTROL);
        return ram.readBytes(respAddr, respLen);
    }

    private static void writeVirtDesc(RamMemory ram, long descTable, int idx, long addr, int len, int flags, int next)
        throws TrapException {
        long p = descTable + (long) idx * 16L;
        ram.write64(p, addr);
        ram.write32(p + 8L, len);
        ram.write16(p + 12L, flags);
        ram.write16(p + 14L, next);
    }
}
