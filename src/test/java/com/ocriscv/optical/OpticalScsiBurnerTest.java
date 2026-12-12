package com.ocriscv.optical;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.NativeCpuBridge;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.cpu.TrapException;
import com.ocriscv.firmware.UefiFirmware;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.oc.VmSnapshotStore;
import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.DeviceTreeBuilder;
import com.ocriscv.platform.OcFloppyBlockBackend;
import com.ocriscv.platform.OpticalScsiMediaBackend;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SbiHandler;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.SysconDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioBlockDevice;
import com.ocriscv.platform.VirtioOcBridgeDevice;
import com.ocriscv.platform.VirtioScsiDevice;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;
import li.cil.oc.api.machine.Architecture;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.ComponentConnector;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Comprehensive unit, cross-drive portability, UEFI El Torito, snapshot compatibility,
 * OC World Bridge {@code BridgeContext}, and live Alpine 3.25 ({@code 7.3.8-0-lts}) tests
 * for the v0.15.0 Real Linux SCSI MMC-3/5 Optical Disc Burner ({@code /dev/srX}).
 */
public class OpticalScsiBurnerTest {

    private static final File REAL_ALPINE_SVHD = new File("/root/mcmods/7b30549a-af11-44cd-af8c-33ccc52d484d.svhd");

    private static final long RAM_BASE = RamMemory.RAM_BASE;
    private static final int Q_SIZE = 16;

    private static final long Q0_DESC = RAM_BASE + 0x0010_0000L;
    private static final long Q0_AVAIL = RAM_BASE + 0x0010_1000L;
    private static final long Q0_USED = RAM_BASE + 0x0010_2000L;
    private static final long Q1_DESC = RAM_BASE + 0x0011_0000L;
    private static final long Q1_AVAIL = RAM_BASE + 0x0011_1000L;
    private static final long Q1_USED = RAM_BASE + 0x0011_2000L;
    private static final long Q2_DESC = RAM_BASE + 0x0012_0000L;
    private static final long Q2_AVAIL = RAM_BASE + 0x0012_1000L;
    private static final long Q2_USED = RAM_BASE + 0x0012_2000L;

    private static final long REQ_BUF = RAM_BASE + 0x0020_0000L;
    private static final long DATA_OUT_BUF = RAM_BASE + 0x0021_0000L;
    private static final long RESP_BUF = RAM_BASE + 0x0022_0000L;
    private static final long DATA_IN_BUF = RAM_BASE + 0x0023_0000L;
    private static final long EVENT_BUF_BASE = RAM_BASE + 0x0026_0000L;

    private static ItemOpticalDisc discItem;
    private File tempDir;

    @BeforeClass
    public static void setUpClass() {
        discItem = new ItemOpticalDisc();
    }

    @Before
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("ocriscv_optical_burner_scsi_test")
            .toFile();
        ItemOpticalDisc.setStorageRootOverrideForTest(tempDir);
        OpticalDiscArchive.setStorageRootOverride(tempDir);
        VmSnapshotStore.setSnapshotDirOverrideForTest(new File(new File(tempDir, "ocriscv"), "snapshots"));
        OcRiscVMod.setServerStoppingForTest(false);
    }

    @After
    public void tearDown() {
        OcRiscVMod.setServerStoppingForTest(false);
        VmSnapshotStore.setSnapshotDirOverrideForTest(null);
        ItemOpticalDisc.setStorageRootOverrideForTest(null);
        OpticalDiscArchive.setStorageRootOverride(null);
        deleteRecursive(tempDir);
    }

    // -------------------------------------------------------------------------
    // 1. All 9 DiscMediaTypes, Profiles, INQUIRY, Mode Page 0x2A & 0x05 Gating
    // -------------------------------------------------------------------------

    @Test
    public void testAllNineDiscMediaTypesProfilesCapabilitiesAndModePages() throws Exception {
        RamMemory ram = new RamMemory(RAM_BASE, 4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioScsiDevice scsi = new VirtioScsiDevice(ram, plic);
        initAllQueues(ram, scsi);

        // Attach empty Optical Burner on target 0, empty Read-Only Drive on target 1.
        scsi.attachTarget(0, VirtioScsiDevice.TargetKind.OPTICAL, null, "Optical Burner  ", null, false, true, true);
        scsi.attachTarget(1, VirtioScsiDevice.TargetKind.OPTICAL, null, "Optical CD-ROM  ", null, false, true, false);

        // INQUIRY Vendor "OCRISCV ", Product, Rev "0.15"
        ScsiReply inqBurner = execScsi(ram, scsi, 0, 0, new byte[] { 0x12, 0, 0, 0, 36, 0 }, null, 36);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, inqBurner.scsiStatus);
        assertEquals("OCRISCV ", new String(inqBurner.dataIn, 8, 8, StandardCharsets.US_ASCII));
        assertEquals("Optical Burner  ", new String(inqBurner.dataIn, 16, 16, StandardCharsets.US_ASCII));
        assertEquals("0.15", new String(inqBurner.dataIn, 32, 4, StandardCharsets.US_ASCII));

        ScsiReply inqDrive = execScsi(ram, scsi, 1, 0, new byte[] { 0x12, 0, 0, 0, 36, 0 }, null, 36);
        assertEquals("Optical CD-ROM  ", new String(inqDrive.dataIn, 16, 16, StandardCharsets.US_ASCII));
        assertEquals("0.15", new String(inqDrive.dataIn, 32, 4, StandardCharsets.US_ASCII));

        // MODE_SENSE_10 Page 0x2A: burner advertises byte2=0x3F, byte3=0x17, write speed 0x1B90, WP=0x00 when empty;
        // read-only drive advertises byte3=0x00 and WP=0x80!
        ScsiReply ms10Burner = execScsi(ram, scsi, 0, 0, new byte[] { 0x5A, 0x08, 0x2A, 0, 0, 0, 0, 0, 64, 0 }, null, 64);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, ms10Burner.scsiStatus);
        assertEquals(0x00, ms10Burner.dataIn[3] & 0x80); // WP=0
        assertEquals(0x2A, ms10Burner.dataIn[8] & 0x3F);
        assertEquals(0x3F, ms10Burner.dataIn[10] & 0xFF);
        assertEquals(0x17, ms10Burner.dataIn[11] & 0xFF);
        assertEquals(0x1B90, readU16BE(ms10Burner.dataIn, 8 + 18));
        assertEquals(0x1B90, readU16BE(ms10Burner.dataIn, 8 + 20));

        ScsiReply ms10Drive = execScsi(ram, scsi, 1, 0, new byte[] { 0x5A, 0x08, 0x2A, 0, 0, 0, 0, 0, 64, 0 }, null, 64);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, ms10Drive.scsiStatus);
        assertEquals(0x80, ms10Drive.dataIn[3] & 0x80); // WP=1
        assertEquals(0x00, ms10Drive.dataIn[11] & 0xFF); // Zero write bits on read-only drive!

        // Mode Page 0x05 readable (PC=0/1/2) & writable via MODE_SELECT_6/10 on burner, rejected on read-only drive!
        for (int pc = 0; pc <= 2; pc++) {
            byte pageByte = (byte) ((pc << 6) | 0x05);
            ScsiReply mp05 = execScsi(ram, scsi, 0, 0, new byte[] { 0x5A, 0x08, pageByte, 0, 0, 0, 0, 0, 64, 0 }, null,
                64);
            assertEquals("Page 0x05 PC=" + pc + " must succeed on burner", VirtioScsiDevice.SCSI_STATUS_GOOD,
                mp05.scsiStatus);
            assertEquals(0x05, mp05.dataIn[8] & 0x3F);
            assertEquals(50, mp05.dataIn[9] & 0xFF);
            if (pc == 1) {
                assertEquals(0x7F, mp05.dataIn[10] & 0xFF);
            }
        }
        ScsiReply mp05Drive = execScsi(ram, scsi, 1, 0, new byte[] { 0x5A, 0x08, 0x05, 0, 0, 0, 0, 0, 64, 0 }, null, 64);
        assertSense(mp05Drive, 0x05, 0x24, 0x00);

        // MODE_SELECT_6 (0x15) updates Write Type to SAO (2) + Test Write (0x10) on burner
        byte[] msel6Payload = new byte[4 + 52];
        byte[] mp = OpticalScsiMediaBackend.createDefaultWriteParametersPage();
        mp[2] = 0x12; // Test Write | SAO
        System.arraycopy(mp, 0, msel6Payload, 4, 52);
        ScsiReply msel6 = execScsi(ram, scsi, 0, 0, new byte[] { 0x15, 0x10, 0, 0, (byte) msel6Payload.length, 0 },
            msel6Payload, 0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, msel6.scsiStatus);
        ScsiReply mpReadBack = execScsi(ram, scsi, 0, 0, new byte[] { 0x1A, 0x08, 0x05, 0, 64, 0 }, null, 64);
        assertEquals(0x12, mpReadBack.dataIn[6] & 0xFF);

        // Read-only drive rejects MODE_SELECT_6 Page 0x05
        ScsiReply mselDrive = execScsi(ram, scsi, 1, 0, new byte[] { 0x15, 0x10, 0, 0, (byte) msel6Payload.length, 0 },
            msel6Payload, 0);
        assertSense(mselDrive, 0x05, 0x26, 0x00);

        // Test all 9 DiscMediaTypes on GET_CONFIGURATION (0x46) & WP bit
        File dummyRomIso = new File(tempDir, "dummy_rom.iso");
        Files.write(dummyRomIso.toPath(), buildMinimalIso9660("ROM_TEST", "A.TXT", "OK\n"));

        DiscMediaType[] types = DiscMediaType.values();
        int[] expectedBurnerProfiles = new int[] { 0x0008, 0x0009, 0x000A, 0x0010, 0x0011, 0x0014, 0x0040, 0x0041,
            0x0043 };
        int[] expectedDriveProfiles = new int[] { 0x0008, 0x0008, 0x0008, 0x0010, 0x0010, 0x0010, 0x0040, 0x0040,
            0x0040 };

        for (int i = 0; i < types.length; i++) {
            DiscMediaType mt = types[i];
            OpticalScsiMediaBackend burnerBackend = OpticalScsiMediaBackend.forBurnerDisc(
                mt,
                "11111111-2222-3333-4444-55555555550" + i,
                mt.getDefaultCapacity(),
                mt.isAlwaysReadOnly() ? dummyRomIso : null,
                new File(tempDir, "unused_" + mt.getId() + ".iso"),
                false,
                false,
                true,
                4000.0D,
                false);
            scsi.replaceMedia(0, burnerBackend, mt.getId());
            clearUnitAttention(ram, scsi, 0);

            ScsiReply gcfg = execScsi(ram, scsi, 0, 0, new byte[] { 0x46, 0, 0, 0, 0, 0, 0, 0x02, 0x00, 0 }, null, 512);
            assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, gcfg.scsiStatus);
            assertEquals("Expected exact burner profile for " + mt, expectedBurnerProfiles[i],
                readU16BE(gcfg.dataIn, 6));

            // Check WP bit: ROM -> 0x80, writable -R/-RW -> 0x00
            ScsiReply ms6 = execScsi(ram, scsi, 0, 0, new byte[] { 0x1A, 0x08, 0x00, 0, 16, 0 }, null, 16);
            assertEquals(mt.isAlwaysReadOnly() ? 0x80 : 0x00, ms6.dataIn[2] & 0x80);

            // Check read-only drive maps same media to ROM profile + WP=0x80
            OpticalScsiMediaBackend roBackend = OpticalScsiMediaBackend
                .forReadOnlyDrive(mt, "22222222-2222-3333-4444-55555555550" + i, dummyRomIso, mt.getDefaultCapacity(),
                    true);
            scsi.replaceMedia(1, roBackend, mt.getId());
            clearUnitAttention(ram, scsi, 1);

            ScsiReply gcfgDrive = execScsi(ram, scsi, 1, 0, new byte[] { 0x46, 0, 0, 0, 0, 0, 0, 0x01, 0x00, 0 }, null,
                256);
            assertEquals(expectedDriveProfiles[i], readU16BE(gcfgDrive.dataIn, 6));
            burnerBackend.close();
            roBackend.close();
        }
    }

    // -------------------------------------------------------------------------
    // 2. Full MMC-3/5 CDBs, Blank Read Behavior, Lazy File Creation & Test Write
    // -------------------------------------------------------------------------

    @Test
    public void testAllMmc35CdbsBlankReadBehaviorLazyCreationAndTestWrite() throws Exception {
        RamMemory ram = new RamMemory(RAM_BASE, 4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioScsiDevice scsi = new VirtioScsiDevice(ram, plic);
        initAllQueues(ram, scsi);

        ItemStack cdrStack = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDR);
        String uuid = ItemOpticalDisc.getOrCreateUuid(cdrStack);
        File burnedFile = ItemOpticalDisc.getBurnedIsoFileForUuid(uuid);
        assertNotNull(burnedFile);
        assertFalse("Blank disc must consume 0 disk bytes before first write", burnedFile.exists());

        OpticalScsiMediaBackend opt = OpticalScsiMediaBackend.forBurnerDisc(
            DiscMediaType.CDR,
            uuid,
            DiscMediaType.CDR.getDefaultCapacity(),
            null,
            burnedFile,
            false,
            false,
            true,
            4000.0D,
            false);
        scsi.attachTarget(0, VirtioScsiDevice.TargetKind.OPTICAL, opt, "Optical Burner  ", "CD-R", false, true, true);

        // Blank disc: TEST_UNIT_READY = GOOD, GESN MediaPresent = 1
        ScsiReply tur = execScsi(ram, scsi, 0, 0, new byte[] { 0x00, 0, 0, 0, 0, 0 }, null, 0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, tur.scsiStatus);
        ScsiReply gesn = execScsi(ram, scsi, 0, 0, new byte[] { 0x4A, 0x01, 0, 0, 0x10, 0, 0, 0, 8, 0 }, null, 8);
        assertEquals(0x02, gesn.dataIn[5] & 0x02);

        // Blank disc: READ_TOC & READ_CAPACITY_10 -> 0x05/0x24/0x00; READ_10 on unwritten LBA -> 0x08/0x00/0x00
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x43, 0, 0, 0, 0, 0, 0, 0, 20, 0 }, null, 20), 0x05, 0x24,
            0x00);
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, null, 8), 0x05, 0x24,
            0x00);
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x28, 0, 0, 0, 0, 0, 0, 0, 1, 0 }, null, 2048), 0x08, 0x00,
            0x00);
        assertSense(
            execScsi(ram, scsi, 0, 0, new byte[] { 0x28, 0, 0x7F, (byte) 0xFF, 0, 0, 0, 0, 1, 0 }, null, 2048),
            0x05,
            0x21,
            0x00);

        // READ_DISC_INFORMATION (0x51): Empty disc (0x00), URU=1 (0x20), ATIP MSF populated for CD-R
        ScsiReply rdi = execScsi(ram, scsi, 0, 0, new byte[] { 0x51, 0, 0, 0, 0, 0, 0, 0, 34, 0 }, null, 34);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, rdi.scsiStatus);
        assertEquals(0x00, rdi.dataIn[2] & 0x1F); // Erasable=0, Empty session, Empty disc
        assertEquals(0x20, rdi.dataIn[7] & 0x20); // URU=1
        assertEquals(97, rdi.dataIn[17] & 0xFF); // CD-R ATIP lead-in minutes
        assertTrue((rdi.dataIn[21] & 0xFF) >= 70); // ~79 min lead-out for 700 MB CD-R

        // READ_TRACK_INFORMATION (0x52): Track 1 & invisible track 0xFF & Session 1 & LBA 0
        for (byte[] cdb : new byte[][] { new byte[] { 0x52, 0x01, 0, 0, 0, 1, 0, 0, 36, 0 },
            new byte[] { 0x52, 0x01, 0, 0, 0, (byte) 0xFF, 0, 0, 36, 0 },
            new byte[] { 0x52, 0x02, 0, 0, 0, 1, 0, 0, 36, 0 },
            new byte[] { 0x52, 0x00, 0, 0, 0, 0, 0, 0, 36, 0 } }) {
            ScsiReply rti = execScsi(ram, scsi, 0, 0, cdb, null, 36);
            assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, rti.scsiStatus);
            assertEquals(0x40, rti.dataIn[6] & 0x40); // Blank=1
            assertEquals(0x01, rti.dataIn[7] & 0x03); // NWA_V=1, LRA_V=0
            assertEquals(0, readU32BE(rti.dataIn, 12)); // NWA=0
            assertEquals(opt.getCapacityBlocks(), readU32BE(rti.dataIn, 16) & 0xFFFF_FFFFL);
        }

        // READ_FORMAT_CAPACITIES (0x23), RESERVE_TRACK (0x53), SEND_OPC_INFORMATION (0x54),
        // READ_BUFFER_CAPACITY (0x5C), GET_PERFORMANCE (0xAC), SET_CD_SPEED (0xBB), SET_STREAMING (0xB6),
        // READ_DISC_STRUCTURE (0xAD)
        ScsiReply rfc = execScsi(ram, scsi, 0, 0, new byte[] { 0x23, 0, 0, 0, 0, 0, 0, 0, 32, 0 }, null, 32);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, rfc.scsiStatus);
        assertEquals(0x01, rfc.dataIn[8] & 0x03); // Unformatted blank disc

        ScsiReply rsv = execScsi(ram, scsi, 0, 0, new byte[] { 0x53, 0, 0, 0, 0, 0, 0, 0, 64, 0 }, null, 0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, rsv.scsiStatus);
        ScsiReply rtiRsv = execScsi(ram, scsi, 0, 0, new byte[] { 0x52, 0x01, 0, 0, 0, 1, 0, 0, 36, 0 }, null, 36);
        assertEquals(0x80, rtiRsv.dataIn[6] & 0x80); // RT=1
        assertEquals(64, readU32BE(rtiRsv.dataIn, 24)); // Track size = 64

        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x54, 0x01, 0, 0, 0, 0, 0, 0, 0, 0 }, null, 0).scsiStatus);

        ScsiReply rbc = execScsi(ram, scsi, 0, 0, new byte[] { 0x5C, 0x00, 0, 0, 0, 0, 0, 0, 12, 0 }, null, 12);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, rbc.scsiStatus);
        assertEquals(2 * 1024 * 1024, readU32BE(rbc.dataIn, 4));
        ScsiReply rbcBlk = execScsi(ram, scsi, 0, 0, new byte[] { 0x5C, 0x01, 0, 0, 0, 0, 0, 0, 12, 0 }, null, 12);
        assertEquals(1024, readU32BE(rbcBlk.dataIn, 4));

        ScsiReply gp0 = execScsi(ram, scsi, 0, 0, new byte[] { (byte) 0xAC, 0x04, 0, 0, 0, 0, 0, 0, 0, 1, 0x00, 0 },
            null, 24);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, gp0.scsiStatus);
        assertEquals(7056, readU32BE(gp0.dataIn, 12));

        ScsiReply gp3 = execScsi(ram, scsi, 0, 0, new byte[] { (byte) 0xAC, 0x00, 0, 0, 0, 0, 0, 0, 0, 1, 0x03, 0 },
            null, 24);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, gp3.scsiStatus);
        assertEquals(7056, readU32BE(gp3.dataIn, 20)); // Write speed

        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { (byte) 0xBB, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, null, 0).scsiStatus);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { (byte) 0xB6, 0, 0, 0, 0, 0, 0, 0, 0, 0, 28, 0 }, new byte[28],
                0).scsiStatus);

        ScsiReply rds = execScsi(ram, scsi, 0, 0, new byte[] { (byte) 0xAD, 0, 0, 0, 0, 0, 0, 0x00, 0, 32, 0, 0 }, null,
            32);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, rds.scsiStatus);
        assertEquals(2050, readU16BE(rds.dataIn, 0));

        // Test Write mode: WRITE_10 + WRITE_12 return GOOD without creating host file or mutating blank state!
        byte[] ms10TestWrite = new byte[8 + 52];
        byte[] twPage = OpticalScsiMediaBackend.createDefaultWriteParametersPage();
        twPage[2] = 0x11; // Test Write | TAO
        System.arraycopy(twPage, 0, ms10TestWrite, 8, 52);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x55, 0x10, 0, 0, 0, 0, 0, 0, (byte) ms10TestWrite.length, 0 },
                ms10TestWrite, 0).scsiStatus);
        assertTrue(opt.isTestWrite());

        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 2, 0 }, new byte[4096], 0).scsiStatus);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { (byte) 0xAA, 0, 0, 0, 0, 2, 0, 0, 0, 2, 0, 0 }, new byte[4096],
                0).scsiStatus);
        assertTrue("Test Write must keep disc blank", opt.isBlank());
        assertEquals("Test Write must record 0 bytes", 0L, opt.getWrittenBytes());
        assertFalse("Test Write must NOT create host .iso file!", burnedFile.exists());

        // 64-bit bounds check on WRITE_10 & WRITE_12 (unsigned LBA 0xFFFFFFFF -> LBA_OUT_OF_RANGE)
        assertSense(execScsi(ram, scsi, 0, 0,
            new byte[] { 0x2A, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0, 0, 1, 0 }, new byte[2048], 0),
            0x05, 0x21, 0x00);
        opt.close();
    }

    // -------------------------------------------------------------------------
    // 3. OC Power Gating, GUI Busy Lock, LED, -R Finalization & -RW Erase
    // -------------------------------------------------------------------------

    @Test
    public void testPowerGatingGuiBusyLedFinalizationAndRwErase() throws Exception {
        RamMemory ram = new RamMemory(RAM_BASE, 4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioScsiDevice scsi = new VirtioScsiDevice(ram, plic);
        initAllQueues(ram, scsi);
        postEventBuffers(ram, scsi, 8);

        // Part A: CD-R power gating, GUI busy lock, burning via WRITE_10 + WRITE_12, and finalization
        ItemStack cdr = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDR);
        String cdrUuid = ItemOpticalDisc.getOrCreateUuid(cdr);
        File cdrFile = ItemOpticalDisc.getBurnedIsoFileForUuid(cdrUuid);

        OpticalScsiMediaBackend cdrOpt = OpticalScsiMediaBackend.forBurnerDisc(
            DiscMediaType.CDR,
            cdrUuid,
            DiscMediaType.CDR.getDefaultCapacity(),
            null,
            cdrFile,
            false,
            false,
            true,
            0.0D,
            false);
        scsi.attachTarget(0, VirtioScsiDevice.TargetKind.OPTICAL, cdrOpt, "Optical Burner  ", "CD-R", false, true,
            true);

        // Unpowered WRITE_10 -> NOT_READY 0x02/0x04/0x00
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 1, 0 }, new byte[2048], 0), 0x02,
            0x04, 0x00);
        assertFalse(cdrFile.exists());

        // GUI burn busy -> NOT_READY / OPERATION_IN_PROGRESS 0x02/0x04/0x07
        cdrOpt.updateHostPowerAndBusyState(4000.0D, true);
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x00, 0, 0, 0, 0, 0 }, null, 0), 0x02, 0x04, 0x07);
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 1, 0 }, new byte[2048], 0), 0x02,
            0x04, 0x07);

        // Supply power & clear GUI busy -> burn a real 24-sector ISO 9660 image!
        cdrOpt.updateHostPowerAndBusyState(4000.0D, false);
        byte[] iso = buildMinimalIso9660("MY_CDR_VOL", "NOTE.TXT", "BURNED_ON_CDR_OK\n");
        assertEquals(24 * 2048, iso.length);

        // First 16 sectors via WRITE_10, remaining 8 sectors via WRITE_12
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 16, 0 }, Arrays.copyOfRange(iso, 0, 32768),
                0).scsiStatus);
        assertTrue("Active SCSI write must illuminate burner LED flag", cdrOpt.isScsiBurnActiveNow());
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { (byte) 0xAA, 0, 0, 0, 0, 16, 0, 0, 0, 8, 0, 0 },
                Arrays.copyOfRange(iso, 32768, 49152), 0).scsiStatus);

        assertEquals(24 * OpticalScsiMediaBackend.COST_PER_SECTOR_WRITE, cdrOpt.claimPendingEnergyDrain(), 0.0001D);
        assertTrue(cdrFile.isFile());
        assertEquals(49152L, cdrFile.length());

        // CLOSE_TRACK_SESSION (0x01 then 0x02) finalizes CD-R, clears active LED, emits PARAM_CHANGE (0x2A/0x09)!
        int evBefore = ram.read16(Q1_USED + 2L) & 0xFFFF;
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x5B, 0, 0x01, 0, 0, 1, 0, 0, 0, 0 }, null, 0).scsiStatus);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x5B, 0, 0x02, 0, 0, 1, 0, 0, 0, 0 }, null, 0).scsiStatus);
        assertFalse("CLOSE_TRACK_SESSION must clear active SCSI burn LED", cdrOpt.isScsiBurnActiveNow());
        assertTrue("CD-R must be finalized after session close", cdrOpt.isFinalized());
        assertTrue(cdrOpt.isReadOnly());

        List<int[]> closeEvs = readUsedEvents(ram, evBefore);
        assertFalse("Expected PARAM_CHANGE event after close", closeEvs.isEmpty());
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_T_PARAM_CHANGE, closeEvs.get(0)[0]);
        assertEquals(0x2A, closeEvs.get(0)[3] & 0xFF);
        assertEquals(0x09, (closeEvs.get(0)[3] >>> 8) & 0xFF);

        List<OpticalScsiMediaBackend.PendingOpticalCommit> commits = cdrOpt.drainPendingCommits();
        assertFalse(commits.isEmpty());
        OpticalScsiMediaBackend.PendingOpticalCommit lastCommit = commits.get(commits.size() - 1);
        assertFalse(lastCommit.erased);
        assertTrue(lastCommit.finalized);
        assertEquals(49152L, lastCommit.writtenBytes);
        assertEquals("MY_CDR_VOL", lastCommit.extractedLabel);

        // Finalized CD-R rejects WRITE_10, BLANK, and FORMAT_UNIT with DATA_PROTECT / WRITE_PROTECTED (0x07/0x27/0x00)
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 24, 0, 0, 1, 0 }, new byte[2048], 0), 0x07,
            0x27, 0x00);
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { (byte) 0xA1, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, null, 0),
            0x07, 0x27, 0x00);
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x04, 0x00, 0, 0, 0, 0 }, null, 0), 0x07, 0x27, 0x00);

        // READ_CAPACITY_10 & READ_10 read back exact burned sectors!
        ScsiReply cap = execScsi(ram, scsi, 0, 0, new byte[] { 0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, null, 8);
        assertEquals(23, readU32BE(cap.dataIn, 0));
        assertEquals(2048, readU32BE(cap.dataIn, 4));
        ScsiReply r19 = execScsi(ram, scsi, 0, 0, new byte[] { 0x28, 0, 0, 0, 0, 19, 0, 0, 1, 0 }, null, 2048);
        assertTrue(new String(r19.dataIn, 0, 32, StandardCharsets.US_ASCII).startsWith("BURNED_ON_CDR_OK"));
        cdrOpt.close();

        // Part B: CD-RW / EVD-RW BLANK (0xA1) & FORMAT_UNIT (0x04) power gating & host file cleanup
        ItemStack evdrw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_EVDRW);
        String rwUuid = ItemOpticalDisc.getOrCreateUuid(evdrw);
        File rwFile = ItemOpticalDisc.getBurnedIsoFileForUuid(rwUuid);
        OpticalScsiMediaBackend rwOpt = OpticalScsiMediaBackend.forBurnerDisc(
            DiscMediaType.EVDRW,
            rwUuid,
            DiscMediaType.EVDRW.getDefaultCapacity(),
            null,
            rwFile,
            false,
            false,
            true,
            50.0D,
            false);
        scsi.replaceMedia(0, rwOpt, "EVD-RW");
        clearUnitAttention(ram, scsi, 0);

        // Burn 24 sectors (costs 0.48 OC -> succeeds with 50 OC available)
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 24, 0 }, iso, 0).scsiStatus);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x5B, 0, 0x02, 0, 0, 1, 0, 0, 0, 0 }, null, 0).scsiStatus);
        assertFalse("EVD-RW must NOT become finalized read-only on close", rwOpt.isFinalized());
        assertTrue(rwFile.isFile());

        // BLANK requires 100.0 OC -> fails with 50.0 OC (NOT_READY 0x02/0x04/0x00)
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { (byte) 0xA1, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, null, 0),
            0x02, 0x04, 0x00);

        // Supply 500 OC -> BLANK succeeds, drains 100 OC, deletes .iso file, resets blank!
        rwOpt.claimPendingEnergyDrain();
        rwOpt.updateHostPowerAndBusyState(500.0D, false);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { (byte) 0xA1, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, null, 0).scsiStatus);
        assertEquals(100.0D, rwOpt.claimPendingEnergyDrain(), 0.0001D);
        assertTrue(rwOpt.isBlank());
        assertFalse("BLANK must delete burned_isos/<uuid>.iso", rwFile.exists());

        // Re-burn & erase via FORMAT_UNIT (0x04)
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 24, 0 }, iso, 0).scsiStatus);
        assertTrue(rwFile.isFile());
        byte[] fmtList = new byte[] { 0, 0x02, 0, 8, 0, 0, 0, 0, 0, 0, 0x08, 0 };
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x04, 0x11, 0, 0, 0, 0 }, fmtList, 0).scsiStatus);
        assertTrue(rwOpt.isBlank());
        assertFalse("FORMAT_UNIT must delete burned_isos/<uuid>.iso", rwFile.exists());
        rwOpt.close();
    }

    // -------------------------------------------------------------------------
    // 4. Cross-Drive Portability (Burner -> Drive -> Iso9660FS + UEFI El Torito)
    //    & Non-Spurious Server Sync
    // -------------------------------------------------------------------------

    @Test
    public void testCrossDrivePortabilityIso9660UefiBootAndNonSpuriousSync() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            TileEntityOpticalBurner burner = new TileEntityOpticalBurner();
            double[] energy = new double[] { 4000.0D };
            injectConnector(burner, energy);

            ItemStack dvdrw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_DVDRW);
            burner.setInventorySlotContents(0, dvdrw);

            LiveArchEnv env = new LiveArchEnv();
            env.addHostFs("fs-kernel", buildUartSpinKernelFs(), "kernel");
            env.addOpticalBurner("burner-0", burner);

            RiscVArchitecture arch = env.createArch(16L * 1024L * 1024L);
            assertTrue(arch.initialize());
            try {
                bootArchIntoLinux(arch, 25);
                VirtioScsiDevice scsi = arch.getVirtioScsi();
                assertNotNull(scsi);
                VirtioScsiDevice.TargetState ts = scsi.getTarget(0);
                assertNotNull("Burner must register SCSI target 0", ts);
                assertTrue("Target 0 must have opticalBurner=true", ts.isOpticalBurner());
                assertTrue("Blank DVD-RW in Optical Burner must be exposed as live media (NOT empty tray!)",
                    ts.hasMedia());
                assertTrue(ts.getBackend() instanceof OpticalScsiMediaBackend);
                OpticalScsiMediaBackend opt = ts.getOpticalBackend();
                assertTrue(opt.isBlank());
                assertFalse("Blank disc must not exist on disk before first write",
                    opt.getBurnedIsoFile()
                        .exists());

                // Build a real bootable El Torito ISO 9660 + FAT12 ESP image containing /EFI/BOOT/BOOTRISCV64.EFI!
                byte[] bootableIso = buildMinimalBootableElToritoIso("OC_UEFI_BURN", "HELLO.TXT", "PORTABLE_ISO_OK\n");

                RamMemory ram = arch.getCpu()
                    .getRam();
                initAllQueues(ram, scsi);
                postEventBuffers(ram, scsi, 8);

                // Write ISO via WRITE_10, sync mid-burn on server thread -> MUST NOT fire spurious UNIT_ATTENTION!
                int totalSectors = bootableIso.length / 2048;
                int halfSectors = totalSectors / 2;
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
                    execScsi(ram, scsi, 0, 0,
                        new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, (byte) (halfSectors >>> 8), (byte) halfSectors, 0 },
                        Arrays.copyOfRange(bootableIso, 0, halfSectors * 2048), 0).scsiStatus);

                // Server tick mid-burn: burner LED lights up, tray extraction locked, NO spurious MEDIUM_MAY_HAVE_CHANGED!
                arch.syncScsiStorageOnServerThread(true);
                assertTrue("Burner LED/burning state must be active mid-burn", burner.isBurning());
                assertFalse("Hopper extraction must be locked mid-burn", burner.canExtractItem(0, dvdrw, 0));
                assertEquals("Mid-burn sync must NEVER inject spurious UNIT_ATTENTION", 0, ts.getUnitAttentionAsc());

                // Finish writing remaining sectors + CLOSE_TRACK_SESSION (0x02)
                int remSectors = totalSectors - halfSectors;
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
                    execScsi(ram, scsi, 0, 0,
                        new byte[] { 0x2A, 0, 0, 0, (byte) (halfSectors >>> 8), (byte) halfSectors, 0,
                            (byte) (remSectors >>> 8), (byte) remSectors, 0 },
                        Arrays.copyOfRange(bootableIso, halfSectors * 2048, bootableIso.length), 0).scsiStatus);
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
                    execScsi(ram, scsi, 0, 0, new byte[] { 0x5B, 0, 0x02, 0, 0, 1, 0, 0, 0, 0 }, null, 0).scsiStatus);

                // Server tick applies deferred PendingOpticalCommit without spurious replaceMedia!
                arch.syncScsiStorageOnServerThread(true);
                assertFalse("Burner LED must turn off after session close", burner.isBurning());
                assertTrue("OC power must have been drained on server thread", energy[0] < 4000.0D);
                assertEquals("Post-commit sync must NEVER inject spurious UNIT_ATTENTION", 0, ts.getUnitAttentionAsc());

                ItemStack burnedDisc = burner.getStackInSlot(0);
                assertNotNull(burnedDisc);
                assertTrue("TAG_BURNED_ISO must be set on disc NBT", ItemOpticalDisc.hasBurnedIso(burnedDisc));
                assertTrue("isReadOnly must protect burned ISO from OC archive mutation",
                    ItemOpticalDisc.isReadOnly(burnedDisc));
                assertEquals(bootableIso.length, ItemOpticalDisc.getUsedBytes(burnedDisc));
                assertEquals("Auto-extracted ISO 9660 PVD Volume ID must become disc label", "OC_UEFI_BURN",
                    ItemOpticalDisc.getLabel(burnedDisc));

                // Cross-drive portability: extract disc from OpticalBurner and insert into read-only OpticalDrive!
                ItemStack movedDisc = burner.removeDisc();
                assertNotNull(movedDisc);

                TileEntityOpticalDrive roDrive = new TileEntityOpticalDrive();
                roDrive.setInventorySlotContents(0, movedDisc);

                File resolvedInDrive = roDrive.getInsertedIsoFile();
                assertNotNull("TileEntityOpticalDrive must resolve burned_isos/<uuid>.iso", resolvedInDrive);
                assertTrue(resolvedInDrive.isFile());
                assertEquals(bootableIso.length, resolvedInDrive.length());

                // 1) OC Lua/BIOS Iso9660FileSystem mounts the burned ISO transparently!
                FileSystem ocFs = ItemOpticalDisc.createFileSystem(movedDisc, null);
                assertNotNull(ocFs);
                assertTrue("createFileSystem must return Iso9660FileSystem for burned ISO",
                    ocFs instanceof Iso9660FileSystem);
                assertTrue(ocFs.exists("/hello.txt"));
                int fd = ocFs.open("/hello.txt", Mode.Read);
                Handle h = ocFs.getHandle(fd);
                byte[] buf = new byte[64];
                int n = h.read(buf);
                h.close();
                ocFs.close();
                assertEquals("PORTABLE_ISO_OK", new String(buf, 0, n, StandardCharsets.US_ASCII).trim());

                // 2) UefiFirmware El Torito scanner boots /EFI/BOOT/BOOTRISCV64.EFI from the burned disc in OpticalDrive!
                OpticalScsiMediaBackend driveBackend = OpticalScsiMediaBackend.forReadOnlyDrive(
                    ItemOpticalDisc.getMediaType(movedDisc),
                    ItemOpticalDisc.getUuid(movedDisc),
                    resolvedInDrive,
                    ItemOpticalDisc.getCapacity(movedDisc),
                    true);
                try {
                    UefiFirmware.BootCandidate cand = UefiFirmware.findBootableEfi(
                        Collections.singletonList(
                            UefiFirmware.DriveDescriptor.scsi(0, driveBackend, true, false, "OC_UEFI_BURN")));
                    assertNotNull("UefiFirmware must discover El Torito UEFI ESP on Linux-burned disc!", cand);
                    assertEquals(UefiFirmware.DEFAULT_BOOT_EFI_PATH, cand.efiPath);
                    assertTrue(cand.efiImageBytes.length >= 200);
                } finally {
                    driveBackend.close();
                }

                // 3) Re-insert into burner and verify GUI/OC eraseInternal deletes burned_isos/<uuid>.iso & clears NBT!
                burner.setInventorySlotContents(0, movedDisc);
                assertEquals("eraseInternal must succeed on RW burned ISO", Boolean.TRUE,
                    burner.erase(mockMachineContext(new RiscVArchitecture(null)), mockArgs())[0]);
                assertFalse("eraseInternal must clear TAG_BURNED_ISO",
                    ItemOpticalDisc.hasBurnedIso(burner.getStackInSlot(0)));
                assertFalse("eraseInternal must delete burned_isos/<uuid>.iso", resolvedInDrive.exists());
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    // -------------------------------------------------------------------------
    // 5. Snapshot v0.15 Fields & v0.14 Backward Compatibility
    // -------------------------------------------------------------------------

    @Test
    public void testSnapshotOpticalBurnerMetadataAndV014Compat() throws Exception {
        // v0.15 ScsiTargetMeta round-trip
        VmSnapshotStore.ScsiTargetMeta meta = new VmSnapshotStore.ScsiTargetMeta(
            0,
            VirtioScsiDevice.TargetKind.OPTICAL.name(),
            VmSnapshotStore.BackingKind.OPTICAL_BURNER,
            "burner-addr-1",
            "fs-addr-1",
            "/tmp/burned.iso",
            "MY_DISC",
            "Optical Burner  ",
            DiscMediaType.DVDRW.getDefaultCapacity(),
            false);
        meta.opticalBurner = true;
        meta.discMediaType = DiscMediaType.DVDRW.name();
        meta.discUuid = "12345678-1234-1234-1234-123456789abc";
        meta.writtenBytes = 49152L;
        meta.finalized = false;

        NBTTagCompound tag = meta.toNbt(new NBTTagCompound());
        VmSnapshotStore.ScsiTargetMeta loaded = VmSnapshotStore.ScsiTargetMeta.fromNbt(tag);
        assertEquals(VmSnapshotStore.BackingKind.OPTICAL_BURNER, loaded.backingKind);
        assertTrue(loaded.opticalBurner);
        assertEquals("DVDRW", loaded.discMediaType);
        assertEquals("12345678-1234-1234-1234-123456789abc", loaded.discUuid);
        assertEquals(49152L, loaded.writtenBytes);
        assertFalse(loaded.finalized);

        // v0.14 legacy ScsiTargetMeta (strictly lacks all 5 new v0.15 keys) loads cleanly with defaults!
        NBTTagCompound legacy = new NBTTagCompound();
        legacy.setInteger("target", 0);
        legacy.setString("targetKind", "OPTICAL");
        legacy.setString("backingKind", "CDROM_ISO");
        legacy.setString("hostPath", "/tmp/old.iso");
        legacy.setString("productId", "Optical CD-ROM  ");
        legacy.setLong("capacityBytes", 65536L);
        legacy.setBoolean("readOnly", true);

        VmSnapshotStore.ScsiTargetMeta legacyLoaded = VmSnapshotStore.ScsiTargetMeta.fromNbt(legacy);
        assertEquals(VmSnapshotStore.BackingKind.CDROM_ISO, legacyLoaded.backingKind);
        assertFalse(legacyLoaded.opticalBurner);
        assertNull(legacyLoaded.discMediaType);
        assertNull(legacyLoaded.discUuid);
        assertEquals(0L, legacyLoaded.writtenBytes);
        assertFalse(legacyLoaded.finalized);
    }

    // -------------------------------------------------------------------------
    // 6. OC World Bridge BridgeContext isRiscVCaller Fix
    // -------------------------------------------------------------------------

    @Test
    public void testOcWorldBridgeContextIsRiscVCallerFix() throws Exception {
        TileEntityOpticalBurner burner = new TileEntityOpticalBurner();
        double[] energy = new double[] { 4000.0D };
        injectConnector(burner, energy);

        ItemStack cdrw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
        burner.setInventorySlotContents(0, cdrw);

        // 1) Actual VirtioOcBridgeDevice.BridgeContext wrapping a RISC-V Machine -> ALLOWED!
        Machine riscvMachine = mockMachineContext(new RiscVArchitecture(null));
        Machine luaMachine = mockMachineContext(mockLuaArchitecture());

        Class<?> bridgeCtxCls = Class.forName("com.ocriscv.platform.VirtioOcBridgeDevice$BridgeContext");
        Constructor<?> ctor = bridgeCtxCls.getDeclaredConstructor(Machine.class, boolean.class);
        ctor.setAccessible(true);

        Context riscvBridgeCtx = (Context) ctor.newInstance(riscvMachine, Boolean.FALSE);
        Context luaBridgeCtx = (Context) ctor.newInstance(luaMachine, Boolean.FALSE);

        assertEquals(riscvMachine, VirtioOcBridgeDevice.unwrapMachine(riscvBridgeCtx));
        assertTrue(TileEntityOpticalBurner.isRiscVCaller(riscvBridgeCtx));
        assertFalse(TileEntityOpticalBurner.isRiscVCaller(luaBridgeCtx));

        assertEquals(Boolean.TRUE,
            burner.burnFile(riscvBridgeCtx, mockArgs("/bridge.txt", "BRIDGE_OK".getBytes(StandardCharsets.UTF_8)))[0]);
        assertEquals(Boolean.TRUE, burner.setLabel(riscvBridgeCtx, mockArgs("BRIDGE_LBL"))[0]);
        assertEquals(Boolean.TRUE, burner.erase(riscvBridgeCtx, mockArgs())[0]);

        Object[] luaReject = burner
            .burnFile(luaBridgeCtx, mockArgs("/no.txt", "NO".getBytes(StandardCharsets.UTF_8)));
        assertEquals(Boolean.FALSE, luaReject[0]);
        assertTrue(String.valueOf(luaReject[1])
            .contains("requires a RISC-V"));

        // 2) Generic Context wrapper whose node().host() is a RISC-V Machine -> also ALLOWED!
        Context nodeHostCtx = mockContextWithNodeHost(riscvMachine);
        assertTrue(TileEntityOpticalBurner.isRiscVCaller(nodeHostCtx));
        assertEquals(Boolean.TRUE,
            burner.setLabel(nodeHostCtx, mockArgs("NODE_HOST_OK"))[0]);
    }

    // -------------------------------------------------------------------------
    // 6b. Audit Regression Tests (Fixes #1..#5 from verifier-16)
    // -------------------------------------------------------------------------

    @Test
    public void testRegression1DiscSwapUuidGuardProtectsFreshBlankRomAndLiveCd() throws Exception {
        TileEntityOpticalBurner burner = new TileEntityOpticalBurner();
        double[] energy = new double[] { 4000.0D };
        injectConnector(burner, energy);

        String commitUuid = "11111111-2222-3333-4444-555555555555";
        OpticalScsiMediaBackend.PendingOpticalCommit finalizeCommit = new OpticalScsiMediaBackend.PendingOpticalCommit(
            commitUuid,
            false,
            49152L,
            true,
            "STALE_VOL");

        // 1) Freshly crafted blank CD-R (getUuid == null) MUST reject commit with non-null UUID!
        ItemStack freshCdr = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDR);
        assertNull("Fresh disc starts with null UUID", ItemOpticalDisc.getUuid(freshCdr));
        burner.setInventorySlotContents(0, freshCdr);
        assertFalse("Commit for U1 must NEVER apply to fresh disc with null UUID",
            burner.applyScsiCommitOnServerThread(finalizeCommit));
        assertFalse(ItemOpticalDisc.hasBurnedIso(freshCdr));
        assertFalse(ItemOpticalDisc.isFinalized(freshCdr));
        assertEquals(0L, ItemOpticalDisc.getUsedBytes(freshCdr));

        // 2) Fresh server-ISO disc (getUuid == null, TAG_ISO set) MUST reject commit & preserve TAG_ISO!
        ItemStack serverIsoDisc = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
        ItemOpticalDisc.setIsoName(serverIsoDisc, "alpine.iso", 65536L);
        burner.setInventorySlotContents(0, serverIsoDisc);
        assertFalse(burner.applyScsiCommitOnServerThread(finalizeCommit));
        assertEquals("alpine.iso", ItemOpticalDisc.getIsoName(serverIsoDisc));
        assertFalse(ItemOpticalDisc.hasBurnedIso(serverIsoDisc));

        // 3) ROM disc and Live CD MUST reject commits even if UUID matches!
        ItemStack romDisc = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDROM);
        String romUuid = ItemOpticalDisc.getOrCreateUuid(romDisc);
        burner.setInventorySlotContents(0, romDisc);
        assertFalse(burner.applyScsiCommitOnServerThread(
            new OpticalScsiMediaBackend.PendingOpticalCommit(romUuid, false, 4096L, true, "BAD")));
        assertFalse(ItemOpticalDisc.hasBurnedIso(romDisc));

        ItemStack liveCd = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_ALPINE);
        String liveUuid = ItemOpticalDisc.getOrCreateUuid(liveCd);
        burner.setInventorySlotContents(0, liveCd);
        assertFalse(burner.applyScsiCommitOnServerThread(
            new OpticalScsiMediaBackend.PendingOpticalCommit(liveUuid, false, 4096L, false, "BAD")));
        assertFalse(ItemOpticalDisc.hasBurnedIso(liveCd));

        // 4) Non-erasable CD-R MUST reject erased=true commit even with matching UUID!
        ItemStack cdrMatching = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDR);
        String cdrUuid = ItemOpticalDisc.getOrCreateUuid(cdrMatching);
        ItemOpticalDisc.setBurnedIso(cdrMatching, true);
        burner.setInventorySlotContents(0, cdrMatching);
        assertFalse(burner.applyScsiCommitOnServerThread(
            new OpticalScsiMediaBackend.PendingOpticalCommit(cdrUuid, true, 0L, false, null)));
        assertTrue(ItemOpticalDisc.hasBurnedIso(cdrMatching));

        // 5) Commit with null discUuid MUST reject disc that has non-null UUID!
        assertFalse(burner.applyScsiCommitOnServerThread(
            new OpticalScsiMediaBackend.PendingOpticalCommit(null, false, 4096L, true, "BAD")));

        // 6) End-to-end RiscVArchitecture swap: burn + queue commit on U1, then swap to fresh blank disc (uuid=null)
        //    BEFORE syncScsiStorageOnServerThread -> fresh blank disc stays clean & triggers UNIT_ATTENTION!
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            ItemStack discA = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDR);
            burner.setInventorySlotContents(0, discA);
            LiveArchEnv env = new LiveArchEnv();
            env.addHostFs("fs-kernel", buildUartSpinKernelFs(), "kernel");
            env.addOpticalBurner("burner-0", burner);
            RiscVArchitecture arch = env.createArch(16L * 1024L * 1024L);
            assertTrue(arch.initialize());
            try {
                bootArchIntoLinux(arch, 25);
                VirtioScsiDevice scsi = arch.getVirtioScsi();
                RamMemory ram = arch.getCpu()
                    .getRam();
                initAllQueues(ram, scsi);
                byte[] iso = buildMinimalIso9660("DISCA_VOL", "A.TXT", "DISC_A\n");
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
                    execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 24, 0 }, iso, 0).scsiStatus);
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
                    execScsi(ram, scsi, 0, 0, new byte[] { 0x5B, 0, 0x02, 0, 0, 1, 0, 0, 0, 0 }, null, 0).scsiStatus);

                // Player swaps out Disc A for a brand-new blank CD-R (uuid == null) before server tick drains commits!
                ItemStack freshDiscB = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDR);
                assertNull(ItemOpticalDisc.getUuid(freshDiscB));
                burner.setInventorySlotContents(0, freshDiscB);

                arch.syncScsiStorageOnServerThread(true);
                assertFalse("Fresh swapped disc B must NOT inherit TAG_BURNED_ISO",
                    ItemOpticalDisc.hasBurnedIso(freshDiscB));
                assertFalse("Fresh swapped disc B must NOT be finalized/bricked",
                    ItemOpticalDisc.isFinalized(freshDiscB));
                assertEquals(0L, ItemOpticalDisc.getUsedBytes(freshDiscB));
                assertFalse("scsiBurnActive must be cleared on swap", burner.isBurning());
                assertEquals("Swap must trigger UNIT_ATTENTION MEDIUM_MAY_HAVE_CHANGED", 0x28,
                    scsi.getTarget(0)
                        .getUnitAttentionAsc());
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testRegression2ScsiBurnActiveLeaseDisconnectAndEmptyTrayRelease() throws Exception {
        TileEntityOpticalBurner burner = new TileEntityOpticalBurner();
        double[] energy = new double[] { 4000.0D };
        injectConnector(burner, energy);

        // 1) Lease refresh + auto-expiry after SCSI_BURN_LEASE_TICKS (40 ticks)
        burner.setScsiBurnActive(true);
        assertTrue(burner.isBurning());
        assertEquals("Burning (SCSI)...", burner.getLastStatus());

        for (int i = 0; i < 20; i++) {
            burner.tickScsiBurnLease();
        }
        assertTrue("Still active at tick 20", burner.isBurning());

        // Calling setScsiBurnActive(true) again while already true MUST refresh the 40-tick lease!
        burner.setScsiBurnActive(true);
        for (int i = 0; i < TileEntityOpticalBurner.SCSI_BURN_LEASE_TICKS - 1; i++) {
            burner.tickScsiBurnLease();
        }
        assertTrue("Refreshed lease must stay active through tick 39", burner.isBurning());

        burner.tickScsiBurnLease();
        assertFalse("Watchdog lease must auto-clear scsiBurnActive at tick 40", burner.isBurning());
        assertEquals("Ready", burner.getLastStatus());

        // 2) onDisconnect(burnerNode) and invalidate() (teardownNetwork) immediately clear lock!
        burner.setScsiBurnActive(true);
        assertTrue(burner.isBurning());
        burner.onDisconnect(burner.node());
        assertFalse("onDisconnect(burnerNode) must immediately release scsiBurnActive", burner.isBurning());
        assertEquals("Ready", burner.getLastStatus());

        burner.setScsiBurnActive(true);
        assertTrue(burner.isBurning());
        burner.invalidate();
        assertFalse("invalidate()/teardownNetwork() must immediately release scsiBurnActive", burner.isBurning());
        assertEquals("Ready", burner.getLastStatus());

        // 3) Emptying tray mid-burn MUST NOT re-arm scsiBurnActive or lock empty burner!
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            TileEntityOpticalBurner liveBurner = new TileEntityOpticalBurner();
            injectConnector(liveBurner, new double[] { 4000.0D });
            ItemStack cdrw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
            liveBurner.setInventorySlotContents(0, cdrw);

            LiveArchEnv env = new LiveArchEnv();
            env.addHostFs("fs-kernel", buildUartSpinKernelFs(), "kernel");
            env.addOpticalBurner("burner-0", liveBurner);
            RiscVArchitecture arch = env.createArch(16L * 1024L * 1024L);
            assertTrue(arch.initialize());
            try {
                bootArchIntoLinux(arch, 25);
                VirtioScsiDevice scsi = arch.getVirtioScsi();
                RamMemory ram = arch.getCpu()
                    .getRam();
                initAllQueues(ram, scsi);

                // Start writing so opt.isScsiBurnActiveNow() == true
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
                    execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 1, 0 }, new byte[2048],
                        0).scsiStatus);
                arch.syncScsiStorageOnServerThread(true);
                assertTrue(liveBurner.isBurning());

                // Empty tray while opt.isScsiBurnActiveNow() is STILL true!
                liveBurner.setInventorySlotContents(0, null);
                arch.syncScsiStorageOnServerThread(true);
                assertFalse("Empty tray must clear scsiBurnActive and never re-arm it!", liveBurner.isBurning());
                assertFalse("SCSI target must reflect ejected empty tray", scsi.getTarget(0)
                    .hasMedia());
                assertTrue("Empty burner must allow inserting a new disc again",
                    liveBurner.isItemValidForSlot(0, ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDR)));
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testRegression3StaleAndWindowsLockedIsoCannotResurrectBlankDisc() throws Exception {
        // Part A: Direct backend check — stale file on disk with hasBurnedIso=false MUST appear blank & truncate on write!
        ItemStack cdrw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
        String uuid = ItemOpticalDisc.getOrCreateUuid(cdrw);
        File staleFile = ItemOpticalDisc.getBurnedIsoFileForUuid(uuid);
        staleFile.getParentFile()
            .mkdirs();
        byte[] staleBytes = new byte[4096];
        Arrays.fill(staleBytes, (byte) 0x5A);
        Files.write(staleFile.toPath(), staleBytes);
        assertEquals(4096L, staleFile.length());

        OpticalScsiMediaBackend opt = OpticalScsiMediaBackend.forBurnerDisc(
            DiscMediaType.CDRW,
            uuid,
            DiscMediaType.CDRW.getDefaultCapacity(),
            null,
            staleFile,
            false, // hasBurnedIso == false (blank disc NBT!)
            false,
            true,
            4000.0D,
            false);
        try {
            assertTrue("Stale uncommitted .iso MUST NOT resurrect a blank disc!", opt.isBlank());
            assertEquals(0L, opt.getWrittenBytes());

            // Writing 1 sector (2048B) MUST truncate stale 4096B file to 0 first so final size is 2048B!
            byte[] oneSector = new byte[2048];
            Arrays.fill(oneSector, (byte) 0x33);
            opt.write(0L, oneSector, 0, oneSector.length);
            opt.flush();
            assertEquals("ensureWriteHandleOpen() must truncate stale trailing bytes", 2048L, staleFile.length());
        } finally {
            opt.close();
        }

        // Part B: Simulated Windows open-handle erase in RiscVArchitecture:
        // Burn disc, commit, then simulate NBT erase + externalChangeGen bump while .iso remains on disk
        // until prev backend handle is closed -> syncOpticalTargetsOnServerThread must replace with blank backend
        // AND delete the stale .iso file after closing prev!
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            TileEntityOpticalBurner burner = new TileEntityOpticalBurner();
            injectConnector(burner, new double[] { 4000.0D });
            ItemStack rwDisc = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
            burner.setInventorySlotContents(0, rwDisc);

            LiveArchEnv env = new LiveArchEnv();
            env.addHostFs("fs-kernel", buildUartSpinKernelFs(), "kernel");
            env.addOpticalBurner("burner-0", burner);
            RiscVArchitecture arch = env.createArch(16L * 1024L * 1024L);
            assertTrue(arch.initialize());
            try {
                bootArchIntoLinux(arch, 25);
                VirtioScsiDevice scsi = arch.getVirtioScsi();
                RamMemory ram = arch.getCpu()
                    .getRam();
                initAllQueues(ram, scsi);

                byte[] iso = buildMinimalIso9660("WIN_ERASE", "W.TXT", "OLD_DATA\n");
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
                    execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 24, 0 }, iso, 0).scsiStatus);
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
                    execScsi(ram, scsi, 0, 0, new byte[] { 0x5B, 0, 0x02, 0, 0, 1, 0, 0, 0, 0 }, null, 0).scsiStatus);
                arch.syncScsiStorageOnServerThread(true);

                ItemStack liveRw = burner.getStackInSlot(0);
                File burnedFile = ItemOpticalDisc.getBurnedIsoFileForStack(liveRw, false);
                assertNotNull(burnedFile);
                assertTrue(burnedFile.isFile());
                assertTrue(ItemOpticalDisc.hasBurnedIso(liveRw));

                // Simulate Windows eraseInternal(): NBT cleared & externalChangeGen bumped, but File.delete() failed!
                ItemOpticalDisc.clearBurnedIso(liveRw);
                ItemOpticalDisc.setUsedBytes(liveRw, 0L);
                Field genField = TileEntityOpticalBurner.class.getDeclaredField("externalChangeGen");
                genField.setAccessible(true);
                genField.setLong(burner, genField.getLong(burner) + 1L);
                assertTrue("File still present before sync closes old handle", burnedFile.isFile());

                arch.syncScsiStorageOnServerThread(true);
                OpticalScsiMediaBackend newOpt = scsi.getTarget(0)
                    .getOpticalBackend();
                assertNotNull(newOpt);
                assertTrue("Replaced backend must be blank (no resurrection!)", newOpt.isBlank());
                assertEquals(0L, newOpt.getWrittenBytes());
                assertFalse("Stale .iso must be deleted after closing previous handle", burnedFile.exists());
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testRegression4SnapshotRestoreDetectsOfflineSwapEjectAndInsert() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            TileEntityOpticalBurner burner = new TileEntityOpticalBurner();
            injectConnector(burner, new double[] { 4000.0D });

            ItemStack discA = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_DVDRW);
            String uuidA = ItemOpticalDisc.getOrCreateUuid(discA);
            burner.setInventorySlotContents(0, discA);

            LiveArchEnv env1 = new LiveArchEnv();
            env1.addHostFs("fs-kernel", buildUartSpinKernelFs(), "kernel");
            env1.addOpticalBurner("burner-0", burner);

            NBTTagCompound savedNbt = new NBTTagCompound();
            File snapDir = new File(new File(tempDir, "ocriscv"), "snapshots");
            File snapFile = null;
            byte[] snapCopy = null;
            ItemStack burnedDiscACopy = null;

            RiscVArchitecture arch1 = env1.createArch(16L * 1024L * 1024L);
            assertTrue(arch1.initialize());
            try {
                bootArchIntoLinux(arch1, 25);
                VirtioScsiDevice scsi = arch1.getVirtioScsi();
                RamMemory ram = arch1.getCpu()
                    .getRam();
                initAllQueues(ram, scsi);

                // Burn ISO onto Disc A and commit before snapshot!
                byte[] isoA = buildMinimalIso9660("SNAP_DISCA", "A.TXT", "DISC_A_SNAP\n");
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
                    execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 24, 0 }, isoA, 0).scsiStatus);
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
                    execScsi(ram, scsi, 0, 0, new byte[] { 0x5B, 0, 0x02, 0, 0, 1, 0, 0, 0, 0 }, null, 0).scsiStatus);
                arch1.syncScsiStorageOnServerThread(true);
                burnedDiscACopy = burner.getStackInSlot(0)
                    .copy();
                assertTrue(ItemOpticalDisc.hasBurnedIso(burnedDiscACopy));

                // Save shutdown snapshot!
                OcRiscVMod.setServerStoppingForTest(true);
                arch1.save(savedNbt);
                OcRiscVMod.setServerStoppingForTest(false);

                File[] snaps = snapDir.listFiles();
                assertNotNull(snaps);
                assertEquals(1, snaps.length);
                snapFile = snaps[0];
                snapCopy = Files.readAllBytes(snapFile.toPath());
            } finally {
                arch1.close();
            }

            // Scenario A: Offline swap (Disc A -> blank Disc B)!
            ItemStack discB = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
            String uuidB = ItemOpticalDisc.getOrCreateUuid(discB);
            burner.setInventorySlotContents(0, discB);

            LiveArchEnv envSwap = new LiveArchEnv();
            envSwap.addHostFs("fs-kernel", buildUartSpinKernelFs(), "kernel");
            envSwap.addOpticalBurner("burner-0", burner);
            RiscVArchitecture archSwap = envSwap.createArch(16L * 1024L * 1024L);
            assertTrue(archSwap.initialize());
            try {
                archSwap.load((NBTTagCompound) savedNbt.copy());
                archSwap.onConnect();
                assertTrue("Snapshot restore must succeed", archSwap.isLinuxMode());

                // Unforced tick MUST immediately detect offline swap (scsiStorageSyncDirty=true)!
                archSwap.syncScsiStorageOnServerThread(false);
                VirtioScsiDevice.TargetState ts = archSwap.getVirtioScsi()
                    .getTarget(0);
                assertTrue(ts.hasMedia());
                assertEquals("Offline swap must replace SCSI target with Disc B!", uuidB, ts.getOpticalBackend()
                    .getDiscUuid());
                assertTrue(ts.getOpticalBackend()
                    .isBlank());
                assertEquals("Offline swap must inject UNIT_ATTENTION MEDIUM_MAY_HAVE_CHANGED", 0x28,
                    ts.getUnitAttentionAsc());
            } finally {
                archSwap.close();
            }

            // Scenario B: Offline eject (Disc A removed -> empty tray)!
            Files.write(snapFile.toPath(), snapCopy);
            burner.setInventorySlotContents(0, null);

            LiveArchEnv envEject = new LiveArchEnv();
            envEject.addHostFs("fs-kernel", buildUartSpinKernelFs(), "kernel");
            envEject.addOpticalBurner("burner-0", burner);
            RiscVArchitecture archEject = envEject.createArch(16L * 1024L * 1024L);
            assertTrue(archEject.initialize());
            try {
                archEject.load((NBTTagCompound) savedNbt.copy());
                archEject.onConnect();
                assertTrue(archEject.isLinuxMode());

                archEject.syncScsiStorageOnServerThread(false);
                VirtioScsiDevice.TargetState ts = archEject.getVirtioScsi()
                    .getTarget(0);
                assertFalse("Offline eject must leave SCSI target empty!", ts.hasMedia());
                assertEquals(0x28, ts.getUnitAttentionAsc());
            } finally {
                archEject.close();
            }

            // Scenario C: Unchanged Disc A still in burner -> NO spurious replaceMedia or UNIT_ATTENTION!
            Files.write(snapFile.toPath(), snapCopy);
            burner.setInventorySlotContents(0, burnedDiscACopy);

            LiveArchEnv envSame = new LiveArchEnv();
            envSame.addHostFs("fs-kernel", buildUartSpinKernelFs(), "kernel");
            envSame.addOpticalBurner("burner-0", burner);
            RiscVArchitecture archSame = envSame.createArch(16L * 1024L * 1024L);
            assertTrue(archSame.initialize());
            try {
                archSame.load((NBTTagCompound) savedNbt.copy());
                archSame.onConnect();
                assertTrue(archSame.isLinuxMode());

                archSame.syncScsiStorageOnServerThread(true);
                VirtioScsiDevice.TargetState ts = archSame.getVirtioScsi()
                    .getTarget(0);
                assertTrue(ts.hasMedia());
                assertEquals(uuidA, ts.getOpticalBackend()
                    .getDiscUuid());
                assertFalse(ts.getOpticalBackend()
                    .isBlank());
                assertEquals("Unchanged disc across snapshot restore must NOT inject spurious UNIT_ATTENTION", 0,
                    ts.getUnitAttentionAsc());
            } finally {
                archSame.close();
            }

            // Scenario D: Empty burner at snapshot -> offline disc insert -> immediately mounts new disc + UA!
            TileEntityOpticalBurner emptyBurner = new TileEntityOpticalBurner();
            injectConnector(emptyBurner, new double[] { 4000.0D });
            LiveArchEnv envEmpty1 = new LiveArchEnv();
            envEmpty1.addHostFs("fs-kernel", buildUartSpinKernelFs(), "kernel");
            envEmpty1.addOpticalBurner("burner-empty", emptyBurner);
            NBTTagCompound emptySnapNbt = new NBTTagCompound();
            RiscVArchitecture archEmpty1 = envEmpty1.createArch(16L * 1024L * 1024L);
            assertTrue(archEmpty1.initialize());
            try {
                bootArchIntoLinux(archEmpty1, 25);
                assertFalse(archEmpty1.getVirtioScsi()
                    .getTarget(0)
                    .hasMedia());
                OcRiscVMod.setServerStoppingForTest(true);
                archEmpty1.save(emptySnapNbt);
                OcRiscVMod.setServerStoppingForTest(false);
            } finally {
                archEmpty1.close();
            }

            ItemStack insertedOffline = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_EVDRW);
            String insertedUuid = ItemOpticalDisc.getOrCreateUuid(insertedOffline);
            emptyBurner.setInventorySlotContents(0, insertedOffline);

            LiveArchEnv envEmpty2 = new LiveArchEnv();
            envEmpty2.addHostFs("fs-kernel", buildUartSpinKernelFs(), "kernel");
            envEmpty2.addOpticalBurner("burner-empty", emptyBurner);
            RiscVArchitecture archEmpty2 = envEmpty2.createArch(16L * 1024L * 1024L);
            assertTrue(archEmpty2.initialize());
            try {
                archEmpty2.load(emptySnapNbt);
                archEmpty2.onConnect();
                assertTrue(archEmpty2.isLinuxMode());

                archEmpty2.syncScsiStorageOnServerThread(false);
                VirtioScsiDevice.TargetState ts = archEmpty2.getVirtioScsi()
                    .getTarget(0);
                assertTrue("Offline insert into empty burner must mount new disc!", ts.hasMedia());
                assertEquals(insertedUuid, ts.getOpticalBackend()
                    .getDiscUuid());
                assertEquals(0x28, ts.getUnitAttentionAsc());
            } finally {
                archEmpty2.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testRegression5PowerLedgerAtomicDeductionPreventsToctouDoubleSpend() throws Exception {
        OpticalScsiMediaBackend opt = OpticalScsiMediaBackend.forBurnerDisc(
            DiscMediaType.CDRW,
            "99999999-8888-7777-6666-555555555555",
            DiscMediaType.CDRW.getDefaultCapacity(),
            null,
            new File(tempDir, "power_toctou.iso"),
            false,
            false,
            true,
            100.0D,
            false);
        try {
            // Worker debits full 100.0 OC (e.g. BLANK)
            assertEquals(OpticalScsiMediaBackend.PowerCheckResult.OK, opt.tryDebitPower(100.0D));
            assertEquals(0.0D, opt.getRemainingCachedEnergy(), 1e-9D);

            // Server claims drain BEFORE calling updateHostPowerAndBusyState(...) (the TOCTOU window!)
            assertEquals(100.0D, opt.claimPendingEnergyDrain(), 1e-9D);

            // Remaining cached energy MUST stay 0.0D (NOT rebound to 100.0D!), blocking double-spend!
            assertEquals(0.0D, opt.getRemainingCachedEnergy(), 1e-9D);
            assertEquals(OpticalScsiMediaBackend.PowerCheckResult.NO_POWER, opt.tryDebitPower(100.0D));
            assertEquals(OpticalScsiMediaBackend.PowerCheckResult.NO_POWER,
                opt.tryDebitPower(OpticalScsiMediaBackend.COST_PER_SECTOR_WRITE));
        } finally {
            opt.close();
        }
    }

    // -------------------------------------------------------------------------
    // 7. Live Alpine 3.25 (7.3.8-0-lts) .svhd End-to-End Optical Burner Test
    //    (Zero fallback steps: jitFallbackSteps == 0!)
    // -------------------------------------------------------------------------

    @Test
    public void testLiveAlpine738OpticalBurnerWriteMountAndBlankZeroFallback() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library not available", NativeLoader.isAvailable());
        Assume.assumeTrue("Real Alpine .svhd image not present", REAL_ALPINE_SVHD.isFile());

        File tmpSvhd = File.createTempFile("ocriscv_alpine_burner_", ".svhd");
        File roIsoFile = File.createTempFile("ocriscv_alpine_ro_", ".iso");

        SparseDiskBlockBackend hddBackend = null;
        OpticalScsiMediaBackend burnerBackend = null;
        OpticalScsiMediaBackend roDriveBackend = null;
        OcFloppyBlockBackend helperFloppy = null;
        NativeExecutionSession nativeSession = null;

        try {
            // NEVER mutate original .svhd! Always copy to /tmp and delete in finally.
            Files.copy(REAL_ALPINE_SVHD.toPath(), tmpSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
            hddBackend = new SparseDiskBlockBackend(tmpSvhd, 4L * 1024L * 1024L * 1024L, false);

            // Real TileEntityOpticalBurner with blank CD-RW + 4000 OC energy!
            TileEntityOpticalBurner burnerTe = new TileEntityOpticalBurner();
            double[] burnerEnergy = new double[] { 4000.0D };
            injectConnector(burnerTe, burnerEnergy);
            ItemStack cdrwStack = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
            String cdrwUuid = ItemOpticalDisc.getOrCreateUuid(cdrwStack);
            burnerTe.setInventorySlotContents(0, cdrwStack);
            File burnedIsoPath = ItemOpticalDisc.getBurnedIsoFileForUuid(cdrwUuid);
            assertNotNull(burnedIsoPath);
            assertFalse("Blank CD-RW must not exist on disk before Linux writes", burnedIsoPath.exists());

            burnerBackend = OpticalScsiMediaBackend.forBurnerDisc(
                DiscMediaType.CDRW,
                cdrwUuid,
                DiscMediaType.CDRW.getDefaultCapacity(),
                null,
                burnedIsoPath,
                false,
                false,
                true,
                burnerEnergy[0],
                false);

            // Second read-only Optical Drive (target 1 -> /dev/sr1) with read-only CD-ROM ISO!
            byte[] roIsoBytes = buildMinimalIso9660("RO_DRIVE_CD", "RO.TXT", "READONLY_DRIVE_OK\n");
            try (FileOutputStream fos = new FileOutputStream(roIsoFile)) {
                fos.write(roIsoBytes);
            }
            roDriveBackend = OpticalScsiMediaBackend.forReadOnlyDrive(
                DiscMediaType.CDROM,
                "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
                roIsoFile,
                DiscMediaType.CDROM.getDefaultCapacity(),
                true);

            // Helper VFAT floppy (target 8 -> /dev/sda) carrying the 24-sector burn.iso + tiny static RV64 SG_IO helpers!
            byte[] burnIsoBytes = buildMinimalIso9660("ALPINE_BURN", "BURNED.TXT", "REAL_LINUX_SG_IO_BURN_OK_2026\n");
            SimpleMemOcFs floppyFs = new SimpleMemOcFs(512L * 1024L, true);
            floppyFs.putFile("burn.iso", burnIsoBytes);
            floppyFs.putFile("sgburn", buildRv64SgBurnElf(burnIsoBytes.length));
            floppyFs.putFile("sgblank", buildRv64SgBlankElf());
            helperFloppy = new OcFloppyBlockBackend(floppyFs, "BURNHELP", true);

            long ramBytes = 256L * 1024L * 1024L;
            RamMemory ram = new RamMemory(RamMemory.RAM_BASE, ramBytes);
            nativeSession = new NativeExecutionSession(ram.getBaseAddress(), ram.getSizeBytes());
            nativeSession.setJitEnabled(true);
            ram.attachNativeHandle(nativeSession.getHandle());

            PhysicalBus bus = new PhysicalBus(ram);
            SysconDevice syscon = new SysconDevice();
            ClintDevice clint = new ClintDevice();
            PlicDevice plic = new PlicDevice();
            Uart16550Device uart = new Uart16550Device(plic);
            VirtioBlockDevice vblk0 = new VirtioBlockDevice(0, ram, plic, hddBackend);
            VirtioScsiDevice vscsi = new VirtioScsiDevice(ram, plic);

            vscsi.attachTarget(0, VirtioScsiDevice.TargetKind.OPTICAL, burnerBackend, "Optical Burner  ", "CD-RW",
                false, true, true);
            vscsi.attachTarget(1, VirtioScsiDevice.TargetKind.OPTICAL, roDriveBackend, "Optical CD-ROM  ", "ro.iso",
                false, true, false);
            vscsi.attachTarget(8, VirtioScsiDevice.TargetKind.FLOPPY, helperFloppy, "OC Floppy Drive ", "BURNHELP",
                false, true, false);

            bus.registerDevice(syscon);
            bus.registerDevice(clint);
            bus.registerDevice(plic);
            bus.registerDevice(uart);
            bus.registerDevice(vblk0);
            bus.registerDevice(vscsi);

            RiscVCpu cpu = new RiscVCpu(bus);
            clint.attachCsrs(cpu.getCsrs());
            SbiHandler sbi = new SbiHandler(clint, uart);

            List<UefiFirmware.DriveDescriptor> drives = Arrays.asList(
                new UefiFirmware.DriveDescriptor(0, hddBackend, false, false, "Alpine-HDD"),
                UefiFirmware.DriveDescriptor.scsi(1, roDriveBackend, true, false, "ro.iso"));
            UefiFirmware.BootCandidate candidate = UefiFirmware.findBootableEfi(drives);
            assertNotNull("Expected UEFI BOOTRISCV64.EFI on Alpine .svhd HDD", candidate);

            UefiFirmware fw;
            DeviceTreeBuilder.setThreadDefaultVirtioScsi(true);
            try {
                fw = UefiFirmware.boot(candidate, drives, cpu, clint, uart, ramBytes);
            } finally {
                DeviceTreeBuilder.setThreadDefaultVirtioScsi(false);
            }
            nativeSession.pushCpuStateToNative(cpu);

            StringBuilder serialLog = new StringBuilder();
            long deadline = System.nanoTime() + 90_000_000_000L;
            boolean sentGrubConsole = false;
            boolean sentGrubBoot = false;
            boolean sentBurnPhase = false;
            boolean verifiedBurnHostState = false;
            boolean sentBlankPhase = false;
            boolean allDone = false;

            while (System.nanoTime() < deadline) {
                NativeExecutionSession.SliceResult sr = nativeSession
                    .runBatch(cpu, bus, clint, plic, syscon, 5_000_000, 16L);

                // Drain burner ledger & deferred commits just like server tick!
                double drain = burnerBackend.claimPendingEnergyDrain();
                if (drain > 0.0D) {
                    burnerTe.consumePowerForScsi(drain);
                    burnerBackend.updateHostPowerAndBusyState(burnerTe.getAvailableEnergyForScsi(), false);
                }
                List<OpticalScsiMediaBackend.PendingOpticalCommit> commits = burnerBackend.drainPendingCommits();
                for (int c = 0; c < commits.size(); c++) {
                    burnerTe.applyScsiCommitOnServerThread(commits.get(c));
                }

                byte[] tx = uart.drainTxBytes();
                if (tx.length > 0) {
                    serialLog.append(new String(tx, StandardCharsets.ISO_8859_1));
                }

                if (!sentGrubConsole && !fw.isBootServicesExited() && serialLog.indexOf("GNU GRUB") >= 0) {
                    uart.pushRxByte('c');
                    sentGrubConsole = true;
                }
                if (sentGrubConsole && !sentGrubBoot && !fw.isBootServicesExited() && serialLog.indexOf("grub>") >= 0) {
                    pushString(
                        uart,
                        "search --no-floppy --fs-uuid --set=root ed24ff46-f545-4663-91f4-476ab59ca905\r"
                            + "linux /boot/vmlinuz-lts root=UUID=ed24ff46-f545-4663-91f4-476ab59ca905 rw "
                            + "modules=sd-mod,usb-storage,ext4,virtio_scsi,sr_mod rootfstype=ext4 console=ttyS0,9600 init=/bin/sh\r"
                            + "initrd /boot/initramfs-lts\r"
                            + "boot\r");
                    sentGrubBoot = true;
                }

                // Phase 1: Check sr0/ro == 0, sr1/ro == 1, /proc/sys/dev/cdrom/info, burn burn.iso via SG_IO, mount & cat!
                if (fw.isBootServicesExited() && !sentBurnPhase
                    && (serialLog.indexOf("/ #") >= 0 || serialLog.indexOf("can't access tty") >= 0)) {
                    pushString(
                        uart,
                        "mount -t proc proc /proc 2>/dev/null; mount -t sysfs sys /sys 2>/dev/null; "
                            + "mount -t devtmpfs dev /dev 2>/dev/null; mount -t tmpfs tmpfs /tmp 2>/dev/null; "
                            + "modprobe virtio_scsi; modprobe sr_mod; modprobe isofs; modprobe vfat; "
                            + "modprobe nls_cp437; modprobe nls_utf8; "
                            + "i=0; while [ ! -b /dev/sr1 ] && [ $i -lt 30 ]; do sleep 0.1; i=$((i+1)); done; "
                            + "echo SR0_RO=$(cat /sys/block/sr0/ro); "
                            + "echo SR1_RO=$(cat /sys/block/sr1/ro); "
                            + "cat /proc/sys/dev/cdrom/info; "
                            + "mkdir -p /tmp/fp /tmp/cd && mount -t vfat -o ro /dev/sda /tmp/fp && "
                            + "cp /tmp/fp/sgburn /tmp/sgburn && cp /tmp/fp/sgblank /tmp/sgblank && "
                            + "chmod +x /tmp/sgburn /tmp/sgblank && "
                            + "/tmp/sgburn && sleep 0.2 && "
                            + "mount -t iso9660 -o ro /dev/sr0 /tmp/cd && cat /tmp/cd/burned.txt && "
                            + "umount /tmp/cd && echo BURN_MOUNT_\"\"DONE\n");
                    sentBurnPhase = true;
                }

                // Host-side assertion after burn + mount, then Phase 2: BLANK CD-RW via SG_IO!
                if (sentBurnPhase && !verifiedBurnHostState && serialLog.indexOf("BURN_MOUNT_DONE") >= 0) {
                    assertTrue("Burned ISO must exist on host disk after Linux SG_IO burn", burnedIsoPath.isFile());
                    assertEquals(burnIsoBytes.length, burnedIsoPath.length());
                    ItemStack curDisc = burnerTe.getStackInSlot(0);
                    assertTrue("Host disc NBT must have TAG_BURNED_ISO=true", ItemOpticalDisc.hasBurnedIso(curDisc));
                    assertEquals("Host disc NBT label must auto-extract PVD Volume ID", "ALPINE_BURN",
                        ItemOpticalDisc.getLabel(curDisc));
                    assertTrue("Burner OC energy must have decreased", burnerEnergy[0] < 4000.0D);
                    verifiedBurnHostState = true;
                }

                if (verifiedBurnHostState && !sentBlankPhase) {
                    pushString(uart, "/tmp/sgblank && echo BLANK_\"\"DONE\n");
                    sentBlankPhase = true;
                }

                if (sentBlankPhase && serialLog.indexOf("BLANK_DONE") >= 0) {
                    // Drain final blank commit on host!
                    double lastDrain = burnerBackend.claimPendingEnergyDrain();
                    if (lastDrain > 0.0D) {
                        burnerTe.consumePowerForScsi(lastDrain);
                    }
                    List<OpticalScsiMediaBackend.PendingOpticalCommit> finalCommits = burnerBackend
                        .drainPendingCommits();
                    for (int c = 0; c < finalCommits.size(); c++) {
                        burnerTe.applyScsiCommitOnServerThread(finalCommits.get(c));
                    }
                    allDone = true;
                    break;
                }

                if (sr.exitCode == NativeCpuBridge.EXIT_BUDGET) {
                    clint.tick(5_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else if (sr.exitCode == NativeCpuBridge.EXIT_SBI_ECALL || sr.exitCode == NativeCpuBridge.EXIT_ECALL) {
                    if (fw.isStubPc(cpu.getPc())) {
                        UefiFirmware.Action act = fw.handleEcall(cpu);
                        if (act == UefiFirmware.Action.YIELD_WFI) {
                            clint.tick(500_000L, cpu.getCsrs());
                            plic.updateCsrs(cpu.getCsrs());
                        }
                        nativeSession.pushCpuStateToNative(cpu);
                    } else {
                        sbi.handle(cpu);
                        nativeSession.pushCpuRegsToNative(cpu);
                    }
                } else if (sr.exitCode == NativeCpuBridge.EXIT_UNHANDLED_TRAP) {
                    throw new AssertionError(
                        "Unhandled CPU trap during live Alpine optical burner test: " + cpu.getLastUnhandledTrap()
                            + "\nSerial tail:\n"
                            + tail(serialLog, 2500));
                } else if (sr.exitCode == NativeCpuBridge.EXIT_WFI) {
                    clint.tick(500_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                }
            }

            String log = serialLog.toString();
            assertTrue("Expected live Alpine optical burner test to complete:\n" + tail(serialLog, 2500), allDone);
            assertTrue("Burner /sys/block/sr0/ro must be 0:\n" + tail(serialLog, 2500), log.contains("SR0_RO=0"));
            assertTrue("Read-only drive /sys/block/sr1/ro must be 1:\n" + tail(serialLog, 2500),
                log.contains("SR1_RO=1"));
            assertTrue("Expected /proc/sys/dev/cdrom/info CD-R write bit = 1 for sr0, 0 for sr1:\n" + tail(serialLog, 2500),
                verifyCdromInfoWriteBits(log));
            assertTrue("Expected Linux SG_IO burn success marker:\n" + tail(serialLog, 2500),
                log.contains("SGBURN_OK"));
            assertTrue("Expected mounted burned ISO 9660 file contents:\n" + tail(serialLog, 2500),
                log.contains("REAL_LINUX_SG_IO_BURN_OK_2026"));
            assertTrue("Expected Linux SG_IO BLANK success marker:\n" + tail(serialLog, 2500),
                log.contains("SGBLANK_OK"));

            // Verify host NBT & .iso cleanup after Linux BLANK!
            ItemStack erasedDisc = burnerTe.getStackInSlot(0);
            assertFalse("Host TAG_BURNED_ISO must be cleared after Linux BLANK",
                ItemOpticalDisc.hasBurnedIso(erasedDisc));
            assertEquals("Host usedBytes must be 0 after Linux BLANK", 0L, ItemOpticalDisc.getUsedBytes(erasedDisc));
            assertFalse("Host burned_isos/<uuid>.iso must be deleted after Linux BLANK", burnedIsoPath.exists());
            assertTrue("BLANK must have drained >= 100 OC energy", burnerEnergy[0] <= 3900.0D);

            // Confirm 100% TCG-JIT execution with ZERO fallback steps!
            assertEquals("Expected jitFallbackSteps == 0!", 0L, nativeSession.getJitFallbackSteps());
            assertTrue("Expected significant JIT steps executed", nativeSession.getJitExecSteps() > 1_000_000L);
        } finally {
            if (burnerBackend != null) {
                try {
                    burnerBackend.close();
                } catch (IOException ignored) {}
            }
            if (roDriveBackend != null) {
                try {
                    roDriveBackend.close();
                } catch (IOException ignored) {}
            }
            if (helperFloppy != null) {
                try {
                    helperFloppy.close();
                } catch (IOException ignored) {}
            }
            if (hddBackend != null) {
                try {
                    hddBackend.close();
                } catch (IOException ignored) {}
            }
            if (nativeSession != null) {
                nativeSession.close();
            }
            tmpSvhd.delete();
            roIsoFile.delete();
        }
    }

    // -------------------------------------------------------------------------
    // 8. xorriso 1.5.8 / libburn MMC-3/5 Compatibility, Burner-First Target 0,
    //    Read-Only Blank Disc Visibility & Finalized -RW WP/Format Tests
    // -------------------------------------------------------------------------

    @Test
    public void testXorrisoMmc35SendCueSheetSaoPregapAutoCloseAtipModePage01AndBdreFormat() throws Exception {
        RamMemory ram = new RamMemory(RAM_BASE, 4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioScsiDevice scsi = new VirtioScsiDevice(ram, plic);
        initAllQueues(ram, scsi);
        postEventBuffers(ram, scsi, 16);

        // Attach burner on target 0 and read-only drive on target 1
        scsi.attachTarget(0, VirtioScsiDevice.TargetKind.OPTICAL, null, "Optical Burner  ", null, false, true, true);
        scsi.attachTarget(1, VirtioScsiDevice.TargetKind.OPTICAL, null, "Optical CD-ROM  ", null, false, true, false);

        // 1. Mode Page 0x01 (Read/Write Error Recovery) readable via MODE_SENSE_6/10 & accepted by MODE_SELECT_10
        for (int pc = 0; pc <= 2; pc++) {
            byte pByte = (byte) ((pc << 6) | 0x01);
            ScsiReply ms10p1 = execScsi(ram, scsi, 0, 0, new byte[] { 0x5A, 0x08, pByte, 0, 0, 0, 0, 0, 24, 0 }, null,
                24);
            assertEquals("Mode Page 0x01 PC=" + pc + " must succeed", VirtioScsiDevice.SCSI_STATUS_GOOD,
                ms10p1.scsiStatus);
            assertEquals(0x01, ms10p1.dataIn[8] & 0x3F);
            assertEquals(10, ms10p1.dataIn[9] & 0xFF);
        }
        byte[] mselP1 = new byte[8 + 12];
        mselP1[8] = 0x01;
        mselP1[9] = 10;
        mselP1[11] = 5;
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x55, 0x10, 0, 0, 0, 0, 0, 0, (byte) mselP1.length, 0 }, mselP1,
                0).scsiStatus);

        // 2. SEND_CUE_SHEET (0x5D) gating: empty burner -> 02/3A/00; read-only drive -> 07/27/00
        byte[] cue32 = new byte[32];
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x5D, 0, 0, 0, 0, 0, 0, 0, 32, 0 }, cue32, 0), 0x02, 0x3A,
            0x00);
        assertSense(execScsi(ram, scsi, 1, 0, new byte[] { 0x5D, 0, 0, 0, 0, 0, 0, 0, 32, 0 }, cue32, 0), 0x07, 0x27,
            0x00);

        // Insert blank CD-R: test unpowered, GUI-busy, invalid cueLen, ATIP Format 0x04, SAO negative pregap & auto-close
        ItemStack cdr = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDR);
        String cdrUuid = ItemOpticalDisc.getOrCreateUuid(cdr);
        File cdrFile = ItemOpticalDisc.getBurnedIsoFileForUuid(cdrUuid);
        OpticalScsiMediaBackend cdrOpt = OpticalScsiMediaBackend.forBurnerDisc(
            DiscMediaType.CDR,
            cdrUuid,
            DiscMediaType.CDR.getDefaultCapacity(),
            null,
            cdrFile,
            false,
            false,
            true,
            0.0D,
            false);
        scsi.replaceMedia(0, cdrOpt, "CD-R");
        clearUnitAttention(ram, scsi, 0);

        // Unpowered SEND_CUE_SHEET -> 02/04/00; GUI-busy -> 02/04/07
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x5D, 0, 0, 0, 0, 0, 0, 0, 32, 0 }, cue32, 0), 0x02, 0x04,
            0x00);
        cdrOpt.updateHostPowerAndBusyState(4000.0D, true);
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x5D, 0, 0, 0, 0, 0, 0, 0, 32, 0 }, cue32, 0), 0x02, 0x04,
            0x07);
        cdrOpt.updateHostPowerAndBusyState(4000.0D, false);

        // Invalid cueLen (0, 7, 4104, > dataOutLen) -> 05/24/00
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x5D, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, cue32, 0), 0x05, 0x24,
            0x00);
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x5D, 0, 0, 0, 0, 0, 0, 0, 7, 0 }, cue32, 0), 0x05, 0x24,
            0x00);
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x5D, 0, 0, 0, 0, 0, 0, 0x10, 0x08, 0 }, cue32, 0), 0x05,
            0x24, 0x00);
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x5D, 0, 0, 0, 0, 0, 0, 0, 64, 0 }, cue32, 0), 0x05, 0x24,
            0x00);

        // READ_TOC Format 0x04 (ATIP) succeeds on BLANK CD-R before blank rejection!
        ScsiReply atipCdr = execScsi(ram, scsi, 0, 0, new byte[] { 0x43, 0x02, 0x04, 0, 0, 0, 0, 0, 28, 0 }, null, 28);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, atipCdr.scsiStatus);
        assertEquals(26, readU16BE(atipCdr.dataIn, 0));
        assertEquals(0x00, atipCdr.dataIn[6] & 0x40); // CD-R is NOT erasable
        assertEquals(97, atipCdr.dataIn[8] & 0xFF);
        assertEquals(26, atipCdr.dataIn[9] & 0xFF);
        assertTrue((atipCdr.dataIn[12] & 0xFF) >= 70);

        // Without active cue sheet, LBA -150 (0xFFFFFF6A) MUST still be rejected as LBA_OUT_OF_RANGE!
        assertSense(execScsi(ram, scsi, 0, 0,
            new byte[] { 0x2A, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x6A, 0, 0, 16, 0 }, new byte[16 * 2048], 0),
            0x05, 0x21, 0x00);

        // Valid SEND_CUE_SHEET activates SAO cue sheet
        ScsiReply cueOk = execScsi(ram, scsi, 0, 0, new byte[] { 0x5D, 0, 0, 0, 0, 0, 0, 0, 32, 0 }, cue32, 0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, cueOk.scsiStatus);
        assertEquals(0, ram.read32(RESP_BUF + 4L)); // resid == 0
        assertTrue(cdrOpt.isCueSheetActive());

        // Write 150-sector SAO pregap (-150..-1) + 24-sector ISO (0..23) in 16-sector chunks (10th write straddles 0!)
        byte[] iso24 = buildMinimalIso9660("SAO_CDR_VOL", "SAO.TXT", "SAO_PREGAP_STRADDLE_OK\n");
        assertEquals(24 * 2048, iso24.length);
        int curSignedLba = -150;
        for (int i = 0; i < 9; i++) {
            byte[] pregapChunk = new byte[16 * 2048];
            Arrays.fill(pregapChunk, (byte) 0xEE);
            byte[] w10 = new byte[] { 0x2A, 0, (byte) (curSignedLba >>> 24), (byte) (curSignedLba >>> 16),
                (byte) (curSignedLba >>> 8), (byte) curSignedLba, 0, 0, 16, 0 };
            ScsiReply wr = execScsi(ram, scsi, 0, 0, w10, pregapChunk, 0);
            assertEquals("Pregap write #" + i + " at LBA " + curSignedLba, VirtioScsiDevice.SCSI_STATUS_GOOD,
                wr.scsiStatus);
            curSignedLba += 16;
        }
        assertEquals(-6, curSignedLba);
        assertFalse("Pure pregap writes must NOT create burned.iso!", cdrFile.exists());
        assertEquals(0L, cdrOpt.getWrittenBytes());

        // 10th write: LBA -6..+9 (6 pregap sectors discarded + first 10 ISO sectors written at LBA 0..9!)
        byte[] straddleBuf = new byte[16 * 2048];
        Arrays.fill(straddleBuf, 0, 6 * 2048, (byte) 0xDD);
        System.arraycopy(iso24, 0, straddleBuf, 6 * 2048, 10 * 2048);
        byte[] wStraddle = new byte[] { 0x2A, 0, (byte) (curSignedLba >>> 24), (byte) (curSignedLba >>> 16),
            (byte) (curSignedLba >>> 8), (byte) curSignedLba, 0, 0, 16, 0 };
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, execScsi(ram, scsi, 0, 0, wStraddle, straddleBuf, 0).scsiStatus);
        assertEquals(10 * 2048L, cdrOpt.getWrittenBytes());

        // Remaining 14 ISO sectors at LBA 10..23 via WRITE_12
        byte[] wRest = new byte[] { (byte) 0xAA, 0, 0, 0, 0, 10, 0, 0, 0, 14, 0, 0 };
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, wRest, Arrays.copyOfRange(iso24, 10 * 2048, 24 * 2048), 0).scsiStatus);

        // SYNCHRONIZE_CACHE_10 (0x35) auto-closes SAO session & finalizes CD-R without CLOSE_TRACK_SESSION!
        int evBeforeSaoSync = ram.read16(Q1_USED + 2L) & 0xFFFF;
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x35, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, null, 0).scsiStatus);
        assertFalse("SYNCHRONIZE_CACHE auto-close must clear cueSheetActive", cdrOpt.isCueSheetActive());
        assertFalse("SYNCHRONIZE_CACHE auto-close must close session", cdrOpt.isSessionOpen());
        assertTrue("SAO auto-close must finalize CD-R", cdrOpt.isFinalized());
        assertFalse("Expected PARAM_CHANGE event from SAO auto-close", readUsedEvents(ram, evBeforeSaoSync).isEmpty());
        assertTrue(Arrays.equals(iso24, Files.readAllBytes(cdrFile.toPath())));

        // Finalized CD-R rejects SEND_CUE_SHEET with WRITE_PROTECTED (07/27/00)
        assertSense(execScsi(ram, scsi, 0, 0, new byte[] { 0x5D, 0, 0, 0, 0, 0, 0, 0, 32, 0 }, cue32, 0), 0x07, 0x27,
            0x00);
        cdrOpt.close();

        // 3. DVD-R DAO auto-close on SYNCHRONIZE_CACHE_16 (writeType=2 + RESERVE_TRACK) & DVD-RW GET_CONFIGURATION
        ItemStack dvdr = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_DVDR);
        String dvdrUuid = ItemOpticalDisc.getOrCreateUuid(dvdr);
        File dvdrFile = ItemOpticalDisc.getBurnedIsoFileForUuid(dvdrUuid);
        OpticalScsiMediaBackend dvdrOpt = OpticalScsiMediaBackend.forBurnerDisc(
            DiscMediaType.DVDR,
            dvdrUuid,
            DiscMediaType.DVDR.getDefaultCapacity(),
            null,
            dvdrFile,
            false,
            false,
            true,
            4000.0D,
            false);
        scsi.replaceMedia(0, dvdrOpt, "DVD-R");
        clearUnitAttention(ram, scsi, 0);

        byte[] daoMsel = new byte[8 + 52];
        byte[] daoPage = OpticalScsiMediaBackend.createDefaultWriteParametersPage();
        daoPage[2] = 0x02; // Write Type = 2 (DAO)
        System.arraycopy(daoPage, 0, daoMsel, 8, 52);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x55, 0x10, 0, 0, 0, 0, 0, 0, (byte) daoMsel.length, 0 }, daoMsel,
                0).scsiStatus);
        assertTrue(dvdrOpt.isDaoWriteMode());
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x53, 0, 0, 0, 0, 0, 0, 0, 24, 0 }, null, 0).scsiStatus);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 24, 0 }, iso24, 0).scsiStatus);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { (byte) 0x91, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, null,
                0).scsiStatus);
        assertFalse(dvdrOpt.isSessionOpen());
        assertTrue("DVD-R DAO SYNCHRONIZE_CACHE_16 must finalize DVD-R", dvdrOpt.isFinalized());
        dvdrOpt.close();

        // 4. CD-RW: ATIP erasable bit, closed disc NWA_V=0, serverIsoBacked CD MSF, finalized -RW WP=0 & FORMAT_UNIT
        File srvCdIso = new File(tempDir, "srv_cdrw.iso");
        Files.write(srvCdIso.toPath(), iso24);
        OpticalScsiMediaBackend cdrwSrvOpt = OpticalScsiMediaBackend.forBurnerDisc(
            DiscMediaType.CDRW,
            "33333333-4444-5555-6666-777777777777",
            DiscMediaType.CDRW.getDefaultCapacity(),
            srvCdIso,
            new File(tempDir, "cdrw_srv_burned.iso"),
            false,
            true, // finalized=true on CD-RW (e.g. via OC Lua)
            true,
            4000.0D,
            false);
        scsi.replaceMedia(0, cdrwSrvOpt, "CD-RW");
        clearUnitAttention(ram, scsi, 0);

        // ATIP Format 0x04 on CD-RW sets bit 6 (0x40) erasable
        ScsiReply atipCdrw = execScsi(ram, scsi, 0, 0, new byte[] { 0x43, 0x02, 0x04, 0, 0, 0, 0, 0, 28, 0 }, null, 28);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, atipCdrw.scsiStatus);
        assertEquals(0x40, atipCdrw.dataIn[6] & 0x40);

        // READ_DISC_INFORMATION on serverIsoBacked CD-RW still populates CD Lead-In/Lead-Out MSF (not 0xFF)
        ScsiReply rdiSrv = execScsi(ram, scsi, 0, 0, new byte[] { 0x51, 0, 0, 0, 0, 0, 0, 0, 34, 0 }, null, 34);
        assertEquals(97, rdiSrv.dataIn[17] & 0xFF);
        assertTrue((rdiSrv.dataIn[21] & 0xFF) >= 70);

        // Finalized CD-RW in Optical Burner MUST report Mode Sense 6/10 header WP=0x00 (so Linux sr_mod keeps ro=0!)
        ScsiReply ms6FinRw = execScsi(ram, scsi, 0, 0, new byte[] { 0x1A, 0x08, 0x00, 0, 16, 0 }, null, 16);
        assertEquals(0x00, ms6FinRw.dataIn[2] & 0x80);
        ScsiReply ms10FinRw = execScsi(ram, scsi, 0, 0, new byte[] { 0x5A, 0x08, 0x2A, 0, 0, 0, 0, 0, 64, 0 }, null, 64);
        assertEquals(0x00, ms10FinRw.dataIn[3] & 0x80);

        // FORMAT_UNIT succeeds even on finalized -RW!
        byte[] fmtList = new byte[] { 0, 0x02, 0, 8, 0, 0, 0, 0, 0, 0, 0x08, 0 };
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x04, 0x11, 0, 0, 0, 0 }, fmtList, 0).scsiStatus);
        assertTrue(cdrwSrvOpt.isBlank());
        assertFalse(cdrwSrvOpt.isFinalized());
        assertTrue(cdrwSrvOpt.isFormatted());

        // Burn & close CD-RW -> closed CD-RW MUST report READ_TRACK_INFORMATION NWA_V=0!
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 24, 0 }, iso24, 0).scsiStatus);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x5B, 0, 0x02, 0, 0, 1, 0, 0, 0, 0 }, null, 0).scsiStatus);
        ScsiReply rtiClosedRw = execScsi(ram, scsi, 0, 0, new byte[] { 0x52, 0x01, 0, 0, 0, 1, 0, 0, 36, 0 }, null, 36);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, rtiClosedRw.scsiStatus);
        assertEquals("Closed CD-RW must NOT advertise NWA_V=1", 0x00, rtiClosedRw.dataIn[7] & 0x01);
        cdrwSrvOpt.close();

        // 5. DVD-RW (0x0014) GET_CONFIGURATION Feature 0x0026 (Restricted Overwrite) Current=0
        OpticalScsiMediaBackend dvdrwOpt = OpticalScsiMediaBackend.forBurnerDisc(
            DiscMediaType.DVDRW,
            "44444444-5555-6666-7777-888888888888",
            DiscMediaType.DVDRW.getDefaultCapacity(),
            null,
            new File(tempDir, "dvdrw_cfg.iso"),
            false,
            false,
            true,
            4000.0D,
            false);
        scsi.replaceMedia(0, dvdrwOpt, "DVD-RW");
        clearUnitAttention(ram, scsi, 0);
        ScsiReply gcfg26 = execScsi(ram, scsi, 0, 0, new byte[] { 0x46, 0x02, 0x00, 0x26, 0, 0, 0, 0, 16, 0 }, null,
            16);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, gcfg26.scsiStatus);
        assertEquals(0x0026, readU16BE(gcfg26.dataIn, 8));
        assertEquals("Feature 0x0026 must NOT be Current on DVD-RW Sequential 0x0014", 0x00, gcfg26.dataIn[10] & 0x01);
        dvdrwOpt.close();

        // 6. BD-RE (EVD-RW, Profile 0x0043): GET_CONFIGURATION 0x0021 Current=0, FORMAT_UNIT -> formatted 0x02,
        //    READ_DISC_INFORMATION BG format complete (0x03), curBlocks == capBlocks even after write!
        File bdreFile = new File(tempDir, "bdre_fmt.iso");
        OpticalScsiMediaBackend bdreOpt = OpticalScsiMediaBackend.forBurnerDisc(
            DiscMediaType.EVDRW,
            "55555555-6666-7777-8888-999999999999",
            DiscMediaType.EVDRW.getDefaultCapacity(),
            null,
            bdreFile,
            false,
            false,
            true,
            4000.0D,
            false);
        scsi.replaceMedia(0, bdreOpt, "EVD-RW");
        clearUnitAttention(ram, scsi, 0);

        ScsiReply gcfg21 = execScsi(ram, scsi, 0, 0, new byte[] { 0x46, 0x02, 0x00, 0x21, 0, 0, 0, 0, 24, 0 }, null,
            24);
        assertEquals(0x0021, readU16BE(gcfg21.dataIn, 8));
        assertEquals("Feature 0x0021 must NOT be Current on BD-RE 0x0043", 0x00, gcfg21.dataIn[10] & 0x01);

        ScsiReply rfcBefore = execScsi(ram, scsi, 0, 0, new byte[] { 0x23, 0, 0, 0, 0, 0, 0, 0, 32, 0 }, null, 32);
        assertEquals(0x01, rfcBefore.dataIn[8] & 0x03); // Unformatted initially

        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x04, 0x11, 0, 0, 0, 0 }, fmtList, 0).scsiStatus);
        assertTrue(bdreOpt.isFormatted());
        assertTrue(bdreOpt.isBlank());

        ScsiReply rfcAfterFmt = execScsi(ram, scsi, 0, 0, new byte[] { 0x23, 0, 0, 0, 0, 0, 0, 0, 32, 0 }, null, 32);
        assertEquals(0x02, rfcAfterFmt.dataIn[8] & 0x03); // Formatted!
        assertEquals(bdreOpt.getCapacityBlocks(), readU32BE(rfcAfterFmt.dataIn, 4) & 0xFFFF_FFFFL);

        ScsiReply rdiAfterFmt = execScsi(ram, scsi, 0, 0, new byte[] { 0x51, 0, 0, 0, 0, 0, 0, 0, 34, 0 }, null, 34);
        assertEquals("BD-RE BG format status bits must be 0x03 after FORMAT_UNIT", 0x03, rdiAfterFmt.dataIn[7] & 0x03);

        // Write 24 sectors to BD-RE: curBlocks MUST remain full capBlocks (not 24) and NWA_V=1
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 24, 0 }, iso24, 0).scsiStatus);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD,
            execScsi(ram, scsi, 0, 0, new byte[] { 0x5B, 0, 0x02, 0, 0, 1, 0, 0, 0, 0 }, null, 0).scsiStatus);
        ScsiReply rfcAfterWrite = execScsi(ram, scsi, 0, 0, new byte[] { 0x23, 0, 0, 0, 0, 0, 0, 0, 32, 0 }, null, 32);
        assertEquals(0x02, rfcAfterWrite.dataIn[8] & 0x03);
        assertEquals(bdreOpt.getCapacityBlocks(), readU32BE(rfcAfterWrite.dataIn, 4) & 0xFFFF_FFFFL);
        ScsiReply rtiBdre = execScsi(ram, scsi, 0, 0, new byte[] { 0x52, 0x01, 0, 0, 0, 1, 0, 0, 36, 0 }, null, 36);
        assertEquals(0x01, rtiBdre.dataIn[7] & 0x01); // BD-RE remains random-writable
        bdreOpt.close();
    }

    @Test
    public void testOpticalBurnerEnumeratedBeforeOpticalDriveAndReadOnlyBlankDiscVisibility() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            // Register optical_drive FIRST in the OC component map, optical_burner SECOND!
            TileEntityOpticalDrive roDrive = new TileEntityOpticalDrive();
            ItemStack blankCdrwInDrive = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
            roDrive.setInventorySlotContents(0, blankCdrwInDrive);

            TileEntityOpticalBurner burner = new TileEntityOpticalBurner();
            injectConnector(burner, new double[] { 4000.0D });
            ItemStack blankCdrInBurner = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDR);
            burner.setInventorySlotContents(0, blankCdrInBurner);

            LiveArchEnv env = new LiveArchEnv();
            env.addHostFs("fs-kernel", buildUartSpinKernelFs(), "kernel");
            env.addOpticalDrive("drive-first-in-map", roDrive);
            env.addOpticalBurner("burner-second-in-map", burner);

            RiscVArchitecture arch = env.createArch(16L * 1024L * 1024L);
            assertTrue(arch.initialize());
            try {
                bootArchIntoLinux(arch, 25);
                VirtioScsiDevice scsi = arch.getVirtioScsi();
                assertNotNull(scsi);

                // Target 0 (/dev/sr0) MUST be the Optical Disc Burner!
                VirtioScsiDevice.TargetState t0 = scsi.getTarget(0);
                assertNotNull(t0);
                assertTrue("Optical Burner MUST get SCSI Target 0 (/dev/sr0) ahead of Optical Drive!",
                    t0.isOpticalBurner());
                assertTrue(t0.hasMedia());
                assertFalse(t0.isReadOnlyEffective());

                // Target 1 (/dev/sr1) MUST be the read-only Optical Drive with the blank disc exposed as read-only!
                VirtioScsiDevice.TargetState t1 = scsi.getTarget(1);
                assertNotNull(t1);
                assertFalse("Optical Drive MUST follow on SCSI Target 1 (/dev/sr1)", t1.isOpticalBurner());
                assertTrue("Blank optical disc in TileEntityOpticalDrive must be visible as media (not empty tray)",
                    t1.hasMedia());
                assertTrue(t1.isBlankOpticalMedia());
                assertTrue("TileEntityOpticalDrive MUST remain 100% read-only", t1.isReadOnlyEffective());

                RamMemory ram = arch.getCpu()
                    .getRam();
                initAllQueues(ram, scsi);
                // Verify read-only Optical Drive with blank disc reports WP=0x80 and rejects WRITE/BLANK/FORMAT/CUE!
                ScsiReply ms6Drive = execScsi(ram, scsi, 1, 0, new byte[] { 0x1A, 0x08, 0x00, 0, 16, 0 }, null, 16);
                assertEquals(0x80, ms6Drive.dataIn[2] & 0x80);
                assertSense(execScsi(ram, scsi, 1, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 1, 0 }, new byte[2048], 0),
                    0x07, 0x27, 0x00);
                assertSense(
                    execScsi(ram, scsi, 1, 0, new byte[] { (byte) 0xA1, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, null, 0),
                    0x07, 0x27, 0x00);
                assertSense(execScsi(ram, scsi, 1, 0, new byte[] { 0x5D, 0, 0, 0, 0, 0, 0, 0, 32, 0 }, new byte[32], 0),
                    0x07, 0x27, 0x00);

                // Verify VM snapshot save + restore succeeds cleanly with a blank disc in TileEntityOpticalDrive!
                NBTTagCompound snapNbt = new NBTTagCompound();
                OcRiscVMod.setServerStoppingForTest(true);
                arch.save(snapNbt);
                OcRiscVMod.setServerStoppingForTest(false);

                RiscVArchitecture arch2 = env.createArch(16L * 1024L * 1024L);
                assertTrue(arch2.initialize());
                try {
                    arch2.load(snapNbt);
                    arch2.onConnect();
                    assertTrue("Snapshot restore with blank disc in read-only Optical Drive must succeed",
                        arch2.isLinuxMode());
                    VirtioScsiDevice.TargetState rt1 = arch2.getVirtioScsi()
                        .getTarget(1);
                    assertNotNull(rt1);
                    assertTrue(rt1.hasMedia());
                    assertTrue(rt1.isBlankOpticalMedia());
                    assertTrue(rt1.isReadOnlyEffective());
                } finally {
                    arch2.close();
                }
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testLiveAlpine738EmptyBurnerHotInsertFinalizedRwAndDualDriveZeroFallback() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library not available", NativeLoader.isAvailable());
        Assume.assumeTrue("Real Alpine .svhd image not present", REAL_ALPINE_SVHD.isFile());

        File tmpSvhd = File.createTempFile("ocriscv_alpine_hotrw_", ".svhd");
        File roIsoFile = File.createTempFile("ocriscv_alpine_dual_ro_", ".iso");
        File finRwIsoFile = File.createTempFile("ocriscv_alpine_fin_rw_", ".iso");

        SparseDiskBlockBackend hddBackend = null;
        OpticalScsiMediaBackend hotBlankBackend = null;
        OpticalScsiMediaBackend finRwBackend = null;
        OpticalScsiMediaBackend roDriveBackend = null;
        OcFloppyBlockBackend helperFloppy = null;
        NativeExecutionSession nativeSession = null;

        try {
            Files.copy(REAL_ALPINE_SVHD.toPath(), tmpSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
            hddBackend = new SparseDiskBlockBackend(tmpSvhd, 4L * 1024L * 1024L * 1024L, false);

            // Target 0: EMPTY Optical Burner at boot -> will hot-insert a blank CD-RW after sr_mod probes!
            ItemStack hotCdrw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
            String hotUuid = ItemOpticalDisc.getOrCreateUuid(hotCdrw);
            File hotBurnedPath = ItemOpticalDisc.getBurnedIsoFileForUuid(hotUuid);
            hotBlankBackend = OpticalScsiMediaBackend.forBurnerDisc(
                DiscMediaType.CDRW,
                hotUuid,
                DiscMediaType.CDRW.getDefaultCapacity(),
                null,
                hotBurnedPath,
                false,
                false,
                true,
                4000.0D,
                false);

            // Target 1: Optical Burner starting with a FINALIZED, WRITTEN CD-RW at boot!
            byte[] oldFinIso = buildMinimalIso9660("OLD_FIN_RW", "OLD.TXT", "OLD_FINALIZED_CONTENT\n");
            Files.write(finRwIsoFile.toPath(), oldFinIso);
            ItemStack finCdrw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_CDRW);
            String finUuid = ItemOpticalDisc.getOrCreateUuid(finCdrw);
            File finBurnedPath = ItemOpticalDisc.getBurnedIsoFileForUuid(finUuid);
            finBurnedPath.getParentFile()
                .mkdirs();
            Files.copy(finRwIsoFile.toPath(), finBurnedPath.toPath(), StandardCopyOption.REPLACE_EXISTING);
            finRwBackend = OpticalScsiMediaBackend.forBurnerDisc(
                DiscMediaType.CDRW,
                finUuid,
                DiscMediaType.CDRW.getDefaultCapacity(),
                null,
                finBurnedPath,
                true,
                true, // finalized == true at boot!
                true,
                4000.0D,
                false);

            // Target 2: Read-only Optical Drive with CD-ROM ISO!
            byte[] roIsoBytes = buildMinimalIso9660("RO_DUAL_CD", "RO.TXT", "RO_DUAL_OK\n");
            Files.write(roIsoFile.toPath(), roIsoBytes);
            roDriveBackend = OpticalScsiMediaBackend.forReadOnlyDrive(
                DiscMediaType.CDROM,
                "bbbbbbbb-cccc-dddd-eeee-ffffffffffff",
                roIsoFile,
                DiscMediaType.CDROM.getDefaultCapacity(),
                true);

            // Helper VFAT floppy carrying burn.iso, py_burn.py, and static SG_IO helpers for both sr0 & sr1!
            byte[] burnIsoBytes = buildMinimalIso9660("HOT_BURN_OK", "BURNED.TXT", "HOT_INSERT_AND_FIN_RW_OK\n");
            SimpleMemOcFs floppyFs = new SimpleMemOcFs(512L * 1024L, true);
            floppyFs.putFile("burn.iso", burnIsoBytes);
            floppyFs.putFile("sgburn0", buildRv64SgBurnElf(burnIsoBytes.length, "/dev/sr0"));
            floppyFs.putFile("sgburn1", buildRv64SgBurnElf(burnIsoBytes.length, "/dev/sr1"));
            floppyFs.putFile("sgblank1", buildRv64SgBlankElf("/dev/sr1"));
            byte[] pyBurnBytes = Files.readAllBytes(new File("sdk/liboc/python/py_burn.py").toPath());
            floppyFs.putFile("py_burn.py", pyBurnBytes);
            helperFloppy = new OcFloppyBlockBackend(floppyFs, "HOTHELP", true);

            long ramBytes = 256L * 1024L * 1024L;
            RamMemory ram = new RamMemory(RamMemory.RAM_BASE, ramBytes);
            nativeSession = new NativeExecutionSession(ram.getBaseAddress(), ram.getSizeBytes());
            nativeSession.setJitEnabled(true);
            ram.attachNativeHandle(nativeSession.getHandle());

            PhysicalBus bus = new PhysicalBus(ram);
            SysconDevice syscon = new SysconDevice();
            ClintDevice clint = new ClintDevice();
            PlicDevice plic = new PlicDevice();
            Uart16550Device uart = new Uart16550Device(plic);
            VirtioBlockDevice vblk0 = new VirtioBlockDevice(0, ram, plic, hddBackend);
            VirtioScsiDevice vscsi = new VirtioScsiDevice(ram, plic);

            // Target 0: EMPTY burner at boot! Target 1: Finalized written CD-RW burner! Target 2: RO Optical Drive!
            vscsi.attachTarget(0, VirtioScsiDevice.TargetKind.OPTICAL, null, "Optical Burner  ", null, false, true,
                true);
            vscsi.attachTarget(1, VirtioScsiDevice.TargetKind.OPTICAL, finRwBackend, "Optical Burner  ", "CD-RW", false,
                true, true);
            vscsi.attachTarget(2, VirtioScsiDevice.TargetKind.OPTICAL, roDriveBackend, "Optical CD-ROM  ", "ro.iso",
                false, true, false);
            vscsi.attachTarget(8, VirtioScsiDevice.TargetKind.FLOPPY, helperFloppy, "OC Floppy Drive ", "HOTHELP",
                false, true, false);

            bus.registerDevice(syscon);
            bus.registerDevice(clint);
            bus.registerDevice(plic);
            bus.registerDevice(uart);
            bus.registerDevice(vblk0);
            bus.registerDevice(vscsi);

            RiscVCpu cpu = new RiscVCpu(bus);
            clint.attachCsrs(cpu.getCsrs());
            SbiHandler sbi = new SbiHandler(clint, uart);

            List<UefiFirmware.DriveDescriptor> drives = Arrays.asList(
                new UefiFirmware.DriveDescriptor(0, hddBackend, false, false, "Alpine-HDD"),
                UefiFirmware.DriveDescriptor.scsi(2, roDriveBackend, true, false, "ro.iso"));
            UefiFirmware.BootCandidate candidate = UefiFirmware.findBootableEfi(drives);
            assertNotNull(candidate);

            UefiFirmware fw;
            DeviceTreeBuilder.setThreadDefaultVirtioScsi(true);
            try {
                fw = UefiFirmware.boot(candidate, drives, cpu, clint, uart, ramBytes);
            } finally {
                DeviceTreeBuilder.setThreadDefaultVirtioScsi(false);
            }
            nativeSession.pushCpuStateToNative(cpu);

            StringBuilder serialLog = new StringBuilder();
            long deadline = System.nanoTime() + 90_000_000_000L;
            boolean sentGrubConsole = false;
            boolean sentGrubBoot = false;
            boolean sentProbePhase = false;
            boolean hotInserted = false;
            boolean sentPostInsertPhase = false;
            boolean allDone = false;

            while (System.nanoTime() < deadline) {
                NativeExecutionSession.SliceResult sr = nativeSession
                    .runBatch(cpu, bus, clint, plic, syscon, 5_000_000, 16L);
                vscsi.pollEvents();

                byte[] tx = uart.drainTxBytes();
                if (tx.length > 0) {
                    serialLog.append(new String(tx, StandardCharsets.ISO_8859_1));
                }

                if (!sentGrubConsole && !fw.isBootServicesExited() && serialLog.indexOf("GNU GRUB") >= 0) {
                    uart.pushRxByte('c');
                    sentGrubConsole = true;
                }
                if (sentGrubConsole && !sentGrubBoot && !fw.isBootServicesExited() && serialLog.indexOf("grub>") >= 0) {
                    pushString(
                        uart,
                        "search --no-floppy --fs-uuid --set=root ed24ff46-f545-4663-91f4-476ab59ca905\r"
                            + "linux /boot/vmlinuz-lts root=UUID=ed24ff46-f545-4663-91f4-476ab59ca905 rw "
                            + "modules=sd-mod,usb-storage,ext4,virtio_scsi,sr_mod rootfstype=ext4 console=ttyS0,9600 init=/bin/sh\r"
                            + "initrd /boot/initramfs-lts\r"
                            + "boot\r");
                    sentGrubBoot = true;
                }

                if (fw.isBootServicesExited() && !sentProbePhase
                    && (serialLog.indexOf("/ #") >= 0 || serialLog.indexOf("can't access tty") >= 0)) {
                    pushString(
                        uart,
                        "mount -t proc proc /proc 2>/dev/null; mount -t sysfs sys /sys 2>/dev/null; "
                            + "mount -t devtmpfs dev /dev 2>/dev/null; mount -t tmpfs tmpfs /tmp 2>/dev/null; "
                            + "modprobe virtio_scsi; modprobe sr_mod; modprobe isofs; modprobe vfat; "
                            + "modprobe nls_cp437; modprobe nls_utf8; "
                            + "i=0; while [ ! -b /dev/sr2 ] && [ $i -lt 30 ]; do sleep 0.1; i=$((i+1)); done; "
                            + "echo BOOT_SR0_RO=$(cat /sys/block/sr0/ro); "
                            + "echo BOOT_SR1_RO=$(cat /sys/block/sr1/ro); "
                            + "echo BOOT_SR2_RO=$(cat /sys/block/sr2/ro); "
                            + "mkdir -p /tmp/fp /tmp/cd0 /tmp/cd1 && mount -t vfat -o ro /dev/sda /tmp/fp && "
                            + "cp /tmp/fp/sgburn0 /tmp/sgburn0 && cp /tmp/fp/sgburn1 /tmp/sgburn1 && "
                            + "cp /tmp/fp/sgblank1 /tmp/sgblank1 && cp /tmp/fp/py_burn.py /tmp/py_burn.py && "
                            + "chmod +x /tmp/sgburn0 /tmp/sgburn1 /tmp/sgblank1 /tmp/py_burn.py && "
                            + "echo READY_FOR_HOT_\"\"INSERT\n");
                    sentProbePhase = true;
                }

                if (sentProbePhase && !hotInserted && serialLog.indexOf("READY_FOR_HOT_INSERT") >= 0) {
                    // Hot-insert blank CD-RW into Target 0 (empty at boot!)
                    vscsi.replaceMedia(0, hotBlankBackend, "CD-RW", false);
                    hotInserted = true;
                }

                if (hotInserted && !sentPostInsertPhase) {
                    // Test BOTH:
                    // (A) sr0 (empty at boot -> hot-inserted blank CD-RW): verify ro==0, burn, mount!
                    // (B) sr1 (finalized/written CD-RW at boot): verify ro==0, blank + burn, mount!
                    pushString(
                        uart,
                        "sleep 0.2; echo HOT_SR0_RO=$(cat /sys/block/sr0/ro); "
                            + "if command -v python3 >/dev/null 2>&1; then "
                            + "echo HAS_PYTHON3=1; "
                            + "python3 /tmp/py_burn.py list && "
                            + "python3 /tmp/py_burn.py burn /dev/sr0 /tmp/fp/burn.iso && "
                            + "echo PYBURN_SR0_\"\"OK && "
                            + "python3 /tmp/py_burn.py blank /dev/sr1 && "
                            + "python3 /tmp/py_burn.py burn /tmp/fp/burn.iso /dev/sr1 && "
                            + "echo PYBURN_SR1_\"\"OK; "
                            + "else echo HAS_PYTHON3=0; /tmp/sgburn0 && echo PYBURN_SR0_\"\"OK && "
                            + "/tmp/sgblank1 && /tmp/sgburn1 && echo PYBURN_SR1_\"\"OK; fi && "
                            + "sleep 0.2 && mount -t iso9660 -o ro /dev/sr0 /tmp/cd0 && "
                            + "echo SR0_CAT=$(cat /tmp/cd0/burned.txt) && umount /tmp/cd0 && "
                            + "mount -t iso9660 -o ro /dev/sr1 /tmp/cd1 && "
                            + "echo SR1_CAT=$(cat /tmp/cd1/burned.txt) && umount /tmp/cd1 && "
                            + "echo HOTRW_ALL_\"\"DONE\n");
                    sentPostInsertPhase = true;
                }

                if (sentPostInsertPhase && serialLog.indexOf("HOTRW_ALL_DONE") >= 0) {
                    allDone = true;
                    break;
                }

                if (sr.exitCode == NativeCpuBridge.EXIT_BUDGET) {
                    clint.tick(5_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else if (sr.exitCode == NativeCpuBridge.EXIT_SBI_ECALL || sr.exitCode == NativeCpuBridge.EXIT_ECALL) {
                    if (fw.isStubPc(cpu.getPc())) {
                        UefiFirmware.Action act = fw.handleEcall(cpu);
                        if (act == UefiFirmware.Action.YIELD_WFI) {
                            clint.tick(500_000L, cpu.getCsrs());
                            plic.updateCsrs(cpu.getCsrs());
                        }
                        nativeSession.pushCpuStateToNative(cpu);
                    } else {
                        sbi.handle(cpu);
                        nativeSession.pushCpuRegsToNative(cpu);
                    }
                } else if (sr.exitCode == NativeCpuBridge.EXIT_UNHANDLED_TRAP) {
                    throw new AssertionError("Unhandled CPU trap:\n" + tail(serialLog, 2500));
                } else if (sr.exitCode == NativeCpuBridge.EXIT_WFI) {
                    clint.tick(500_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                }
            }

            String log = serialLog.toString();
            assertTrue("Expected live Alpine empty-burner/finalized-RW test to complete:\n" + tail(serialLog, 2500),
                allDone);
            assertTrue("Empty burner at boot MUST have /sys/block/sr0/ro == 0:\n" + tail(serialLog, 2500),
                log.contains("BOOT_SR0_RO=0"));
            assertTrue("Finalized CD-RW burner at boot MUST have /sys/block/sr1/ro == 0:\n" + tail(serialLog, 2500),
                log.contains("BOOT_SR1_RO=0"));
            assertTrue("Read-only Optical Drive MUST have /sys/block/sr2/ro == 1:\n" + tail(serialLog, 2500),
                log.contains("BOOT_SR2_RO=1"));
            assertTrue("Hot-inserted CD-RW on /dev/sr0 MUST keep ro == 0:\n" + tail(serialLog, 2500),
                log.contains("HOT_SR0_RO=0"));
            assertTrue("Burn on hot-inserted /dev/sr0 must succeed:\n" + tail(serialLog, 2500),
                log.contains("PYBURN_SR0_OK"));
            assertTrue("Blank+burn on finalized /dev/sr1 must succeed:\n" + tail(serialLog, 2500),
                log.contains("PYBURN_SR1_OK"));
            assertTrue("Mounted burned ISO on sr0 must match:\n" + tail(serialLog, 2500),
                log.contains("SR0_CAT=HOT_INSERT_AND_FIN_RW_OK"));
            assertTrue("Mounted re-burned ISO on sr1 must match:\n" + tail(serialLog, 2500),
                log.contains("SR1_CAT=HOT_INSERT_AND_FIN_RW_OK"));
            assertTrue("Burned ISO file must exist on host for hot-inserted sr0", hotBurnedPath.isFile());
            assertEquals(burnIsoBytes.length, hotBurnedPath.length());
            assertTrue("Re-burned ISO file must exist on host for finalized sr1", finBurnedPath.isFile());
            assertEquals(burnIsoBytes.length, finBurnedPath.length());
            assertEquals("Expected jitFallbackSteps == 0!", 0L, nativeSession.getJitFallbackSteps());
        } finally {
            if (hotBlankBackend != null) {
                try {
                    hotBlankBackend.close();
                } catch (IOException ignored) {}
            }
            if (finRwBackend != null) {
                try {
                    finRwBackend.close();
                } catch (IOException ignored) {}
            }
            if (roDriveBackend != null) {
                try {
                    roDriveBackend.close();
                } catch (IOException ignored) {}
            }
            if (helperFloppy != null) {
                try {
                    helperFloppy.close();
                } catch (IOException ignored) {}
            }
            if (hddBackend != null) {
                try {
                    hddBackend.close();
                } catch (IOException ignored) {}
            }
            if (nativeSession != null) {
                nativeSession.close();
            }
            tmpSvhd.delete();
            roIsoFile.delete();
            finRwIsoFile.delete();
        }
    }

    // -------------------------------------------------------------------------
    // Minimal Static RV64I Linux ELF64 SG_IO Helpers (zero libc dependencies!)
    // -------------------------------------------------------------------------

    /**
     * Emits a self-contained static RV64I Linux ELF64 executable that reads {@code /tmp/fp/burn.iso},
     * opens {@code /dev/sr0} with {@code O_RDWR | O_NONBLOCK}, runs {@code TEST_UNIT_READY},
     * {@code MODE_SELECT_10 (Page 0x05)}, {@code WRITE_10}, {@code SYNCHRONIZE_CACHE_10}, and
     * {@code CLOSE_TRACK_SESSION (0x01, 0x02)} via real Linux {@code SG_IO} ioctl, and prints
     * {@code SGBURN_OK\n}.
     */
    private static byte[] buildRv64SgBurnElf(int isoLen) {
        return buildRv64SgBurnElf(isoLen, "/dev/sr0");
    }

    private static byte[] buildRv64SgBurnElf(int isoLen, String devPath) {
        final long BASE = 0x0001_0000L;
        final int CODE_OFF = 0x100;
        final int DATA_OFF = 0x800;
        final long SG_HDR = BASE + 0x1000L;
        final long SENSE_BUF = BASE + 0x1100L;
        final long ISO_BUF = BASE + 0x2000L;

        // Data block layout at BASE + DATA_OFF (0x10800):
        // +0x00: "/tmp/fp/burn.iso\0"
        // +0x20: devPath (e.g. "/dev/sr0\0")
        // +0x30: "SGBURN_OK\n"
        // +0x40: CDB TUR (6B)
        // +0x50: CDB MODE_SELECT_10 (10B, paramLen=60)
        // +0x60: Mode Select 10 param list (60B: 8B hdr + 52B Page 0x05)
        // +0xB0: CDB WRITE_10 (10B, lba=0, blocks=isoLen/2048)
        // +0xC0: CDB SYNCHRONIZE_CACHE_10 (10B)
        // +0xD0: CDB CLOSE_TRACK (10B, func=1)
        // +0xE0: CDB CLOSE_SESSION (10B, func=2)
        byte[] data = new byte[0x100];
        putZStr(data, 0x00, "/tmp/fp/burn.iso");
        putZStr(data, 0x20, devPath);
        byte[] okMsg = "SGBURN_OK\n".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(okMsg, 0, data, 0x30, okMsg.length);
        // CDB TUR
        data[0x40] = 0x00;
        // CDB MODE_SELECT_10 (paramLen = 60)
        data[0x50] = 0x55;
        data[0x51] = 0x10;
        data[0x58] = 60;
        // Mode Select param list: 8B zeros + 52B Page 0x05
        byte[] mp05 = OpticalScsiMediaBackend.createDefaultWriteParametersPage();
        System.arraycopy(mp05, 0, data, 0x60 + 8, 52);
        // CDB WRITE_10
        int sectors = isoLen / 2048;
        data[0xB0] = 0x2A;
        data[0xB7] = (byte) ((sectors >>> 8) & 0xFF);
        data[0xB8] = (byte) (sectors & 0xFF);
        // CDB SYNC CACHE
        data[0xC0] = 0x35;
        // CDB CLOSE TRACK (func=1)
        data[0xD0] = 0x5B;
        data[0xD2] = 0x01;
        data[0xD5] = 0x01;
        // CDB CLOSE SESSION (func=2)
        data[0xE0] = 0x5B;
        data[0xE2] = 0x02;
        data[0xE5] = 0x01;

        Rv64Asm a = new Rv64Asm(BASE + CODE_OFF);
        // s1 = isoFd, s2 = srFd, s3 = DATA_BASE
        a.li(19, BASE + DATA_OFF); // s3 = data base

        // 1. openat(-100, "/tmp/fp/burn.iso", O_RDONLY=0, 0)
        a.li(10, -100);
        a.addi(11, 19, 0x00);
        a.li(12, 0);
        a.li(13, 0);
        a.li(17, 56);
        a.ecall();
        a.bltz(10, "fail1");
        a.mv(9, 10); // s1 = isoFd

        // Read isoLen bytes into ISO_BUF (loop until remaining == 0)
        a.li(20, ISO_BUF); // s4 = curPtr
        a.li(21, isoLen); // s5 = remaining
        a.label("read_loop");
        a.beqz(21, "read_done");
        a.mv(10, 9);
        a.mv(11, 20);
        a.mv(12, 21);
        a.li(17, 63); // SYS_read
        a.ecall();
        a.blez(10, "fail2");
        a.add(20, 20, 10);
        a.sub(21, 21, 10);
        a.j("read_loop");
        a.label("read_done");
        a.mv(10, 9);
        a.li(17, 57); // SYS_close
        a.ecall();

        // 2. openat(-100, "/dev/sr0", O_RDWR|O_NONBLOCK=0x802, 0)
        a.li(10, -100);
        a.addi(11, 19, 0x20);
        a.li(12, 0x802);
        a.li(13, 0);
        a.li(17, 56);
        a.ecall();
        a.bltz(10, "fail3");
        a.mv(18, 10); // s2 = srFd

        // 3. TEST_UNIT_READY (ignore first UA -> call twice!)
        emitSgIoCall(a, 18, SG_HDR, SENSE_BUF, -1, BASE + DATA_OFF + 0x40, 6, 0L, 0, "fail4", true);
        emitSgIoCall(a, 18, SG_HDR, SENSE_BUF, -1, BASE + DATA_OFF + 0x40, 6, 0L, 0, "fail4", false);
        // 4. MODE_SELECT_10 (Page 0x05)
        emitSgIoCall(a, 18, SG_HDR, SENSE_BUF, -2, BASE + DATA_OFF + 0x50, 10, BASE + DATA_OFF + 0x60, 60, "fail5",
            false);
        // 5. WRITE_10 (all sectors)
        emitSgIoCall(a, 18, SG_HDR, SENSE_BUF, -2, BASE + DATA_OFF + 0xB0, 10, ISO_BUF, isoLen, "fail6", false);
        // 6. SYNCHRONIZE_CACHE_10
        emitSgIoCall(a, 18, SG_HDR, SENSE_BUF, -1, BASE + DATA_OFF + 0xC0, 10, 0L, 0, "fail7", false);
        // 7. CLOSE_TRACK (0x01) + CLOSE_SESSION (0x02)
        emitSgIoCall(a, 18, SG_HDR, SENSE_BUF, -1, BASE + DATA_OFF + 0xD0, 10, 0L, 0, "fail8", false);
        emitSgIoCall(a, 18, SG_HDR, SENSE_BUF, -1, BASE + DATA_OFF + 0xE0, 10, 0L, 0, "fail9", false);

        // close(srFd), write(1, "SGBURN_OK\n", 10), exit(0)
        a.mv(10, 18);
        a.li(17, 57);
        a.ecall();
        a.li(10, 1);
        a.addi(11, 19, 0x30);
        a.li(12, okMsg.length);
        a.li(17, 64);
        a.ecall();
        a.li(10, 0);
        a.li(17, 93);
        a.ecall();

        for (int code = 1; code <= 9; code++) {
            a.label("fail" + code);
            a.li(10, code);
            a.li(17, 93);
            a.ecall();
        }
        return wrapMinimalRv64Elf64(BASE, CODE_OFF, a.finish(), DATA_OFF, data, 0x20000L);
    }

    /**
     * Emits a self-contained static RV64I Linux ELF64 executable that opens {@code /dev/sr0} with
     * {@code O_RDWR | O_NONBLOCK}, sends {@code BLANK (0xA1)} via Linux {@code SG_IO} ioctl, and
     * prints {@code SGBLANK_OK\n}.
     */
    private static byte[] buildRv64SgBlankElf() {
        return buildRv64SgBlankElf("/dev/sr0");
    }

    private static byte[] buildRv64SgBlankElf(String devPath) {
        final long BASE = 0x0001_0000L;
        final int CODE_OFF = 0x100;
        final int DATA_OFF = 0x800;
        final long SG_HDR = BASE + 0x1000L;
        final long SENSE_BUF = BASE + 0x1100L;

        byte[] data = new byte[0x80];
        putZStr(data, 0x00, devPath);
        byte[] okMsg = "SGBLANK_OK\n".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(okMsg, 0, data, 0x20, okMsg.length);
        // CDB TUR (6B) at +0x40
        data[0x40] = 0x00;
        // CDB BLANK (12B) at +0x50
        data[0x50] = (byte) 0xA1;
        data[0x51] = 0x01; // Blank minimal

        Rv64Asm a = new Rv64Asm(BASE + CODE_OFF);
        a.li(19, BASE + DATA_OFF);
        a.li(10, -100);
        a.addi(11, 19, 0x00);
        a.li(12, 0x802);
        a.li(13, 0);
        a.li(17, 56);
        a.ecall();
        a.bltz(10, "fail1");
        a.mv(18, 10);

        emitSgIoCall(a, 18, SG_HDR, SENSE_BUF, -1, BASE + DATA_OFF + 0x40, 6, 0L, 0, "fail2", true);
        emitSgIoCall(a, 18, SG_HDR, SENSE_BUF, -1, BASE + DATA_OFF + 0x50, 12, 0L, 0, "fail3", false);

        a.mv(10, 18);
        a.li(17, 57);
        a.ecall();
        a.li(10, 1);
        a.addi(11, 19, 0x20);
        a.li(12, okMsg.length);
        a.li(17, 64);
        a.ecall();
        a.li(10, 0);
        a.li(17, 93);
        a.ecall();

        for (int code = 1; code <= 3; code++) {
            a.label("fail" + code);
            a.li(10, code);
            a.li(17, 93);
            a.ecall();
        }
        return wrapMinimalRv64Elf64(BASE, CODE_OFF, a.finish(), DATA_OFF, data, 0x4000L);
    }

    private static void emitSgIoCall(Rv64Asm a, int fdReg, long hdrAddr, long senseAddr, int direction, long cdbAddr,
        int cdbLen, long dxferAddr, int dxferLen, String failLabel, boolean ignoreStatus) {
        // t0 (x5) = hdrAddr, t1 (x6) = scratch
        a.li(5, hdrAddr);
        // Zero 88 bytes (11 * 8)
        for (int off = 0; off < 88; off += 8) {
            a.sd(0, 5, off);
        }
        a.li(6, 'S');
        a.sw(6, 5, 0);
        a.li(6, direction);
        a.sw(6, 5, 4);
        a.li(6, cdbLen);
        a.sb(6, 5, 8);
        a.li(6, 32);
        a.sb(6, 5, 9);
        a.li(6, dxferLen);
        a.sw(6, 5, 12);
        a.li(6, dxferAddr);
        a.sd(6, 5, 16);
        a.li(6, cdbAddr);
        a.sd(6, 5, 24);
        a.li(6, senseAddr);
        a.sd(6, 5, 32);
        a.li(6, 30000);
        a.sw(6, 5, 40);

        a.mv(10, fdReg);
        a.li(11, 0x2285); // SG_IO
        a.mv(12, 5);
        a.li(17, 29); // SYS_ioctl
        a.ecall();
        a.bltz(10, failLabel);
        if (!ignoreStatus) {
            a.lbu(6, 5, 64); // sg_io_hdr.status
            a.bnez(6, failLabel);
        }
    }

    private static byte[] wrapMinimalRv64Elf64(long baseAddr, int codeOff, byte[] code, int dataOff, byte[] data,
        long memSize) {
        int fileSize = dataOff + data.length;
        byte[] elf = new byte[fileSize];
        // ELF64 Header (64 bytes)
        elf[0] = 0x7F;
        elf[1] = 'E';
        elf[2] = 'L';
        elf[3] = 'F';
        elf[4] = 2; // ELFCLASS64
        elf[5] = 1; // ELFDATA2LSB
        elf[6] = 1; // EV_CURRENT
        putU16LE(elf, 16, 2); // ET_EXEC
        putU16LE(elf, 18, 0xF3); // EM_RISCV
        putU32LE(elf, 20, 1); // EV_CURRENT
        putU64LE(elf, 24, baseAddr + codeOff); // e_entry
        putU64LE(elf, 32, 64L); // e_phoff
        putU32LE(elf, 48, 0); // e_flags
        putU16LE(elf, 52, 64); // e_ehsize
        putU16LE(elf, 54, 56); // e_phentsize
        putU16LE(elf, 56, 1); // e_phnum

        // Program Header 0 (PT_LOAD, PF_R|PF_W|PF_X)
        int ph = 64;
        putU32LE(elf, ph, 1); // PT_LOAD
        putU32LE(elf, ph + 4, 7); // PF_R | PF_W | PF_X
        putU64LE(elf, ph + 8, 0L); // p_offset
        putU64LE(elf, ph + 16, baseAddr); // p_vaddr
        putU64LE(elf, ph + 24, baseAddr); // p_paddr
        putU64LE(elf, ph + 32, fileSize); // p_filesz
        putU64LE(elf, ph + 40, memSize); // p_memsz
        putU64LE(elf, ph + 48, 0x1000L); // p_align

        System.arraycopy(code, 0, elf, codeOff, code.length);
        System.arraycopy(data, 0, elf, dataOff, data.length);
        return elf;
    }

    /** Minimal RV64I assembler for self-contained static Linux SG_IO test helpers. */
    private static final class Rv64Asm {

        private final List<Integer> insns = new ArrayList<Integer>();
        private final Map<String, Integer> labels = new LinkedHashMap<String, Integer>();
        private final List<int[]> fixups = new ArrayList<int[]>(); // [idx, type(0=J,1=BEQ,2=BNE,3=BLT,4=BGE), reg]
        private final List<String> fixupTargets = new ArrayList<String>();

        Rv64Asm(long unusedBase) {}

        void label(String name) {
            labels.put(name, Integer.valueOf(insns.size()));
        }

        private void emit(int word) {
            insns.add(Integer.valueOf(word));
        }

        void addi(int rd, int rs1, int imm) {
            emit(((imm & 0xFFF) << 20) | (rs1 << 15) | (0 << 12) | (rd << 7) | 0x13);
        }

        void lui(int rd, int imm20) {
            emit((imm20 << 12) | (rd << 7) | 0x37);
        }

        void add(int rd, int rs1, int rs2) {
            emit((0 << 25) | (rs2 << 20) | (rs1 << 15) | (0 << 12) | (rd << 7) | 0x33);
        }

        void sub(int rd, int rs1, int rs2) {
            emit((0x20 << 25) | (rs2 << 20) | (rs1 << 15) | (0 << 12) | (rd << 7) | 0x33);
        }

        void mv(int rd, int rs1) {
            addi(rd, rs1, 0);
        }

        void li(int rd, long val) {
            if (val >= -2048L && val <= 2047L) {
                addi(rd, 0, (int) val);
                return;
            }
            int lo = (int) (val & 0xFFF);
            if ((lo & 0x800) != 0) {
                lo -= 0x1000;
            }
            int hi = (int) ((val - lo) >>> 12);
            lui(rd, hi);
            if (lo != 0) {
                addi(rd, rd, lo);
            }
        }

        void sb(int rs2, int rs1, int imm) {
            emitStore(0, rs2, rs1, imm);
        }

        void sw(int rs2, int rs1, int imm) {
            emitStore(2, rs2, rs1, imm);
        }

        void sd(int rs2, int rs1, int imm) {
            emitStore(3, rs2, rs1, imm);
        }

        private void emitStore(int funct3, int rs2, int rs1, int imm) {
            int hi = (imm >> 5) & 0x7F;
            int lo = imm & 0x1F;
            emit((hi << 25) | (rs2 << 20) | (rs1 << 15) | (funct3 << 12) | (lo << 7) | 0x23);
        }

        void lbu(int rd, int rs1, int imm) {
            emit(((imm & 0xFFF) << 20) | (rs1 << 15) | (4 << 12) | (rd << 7) | 0x03);
        }

        void ecall() {
            emit(0x0000_0073);
        }

        void j(String target) {
            fixups.add(new int[] { insns.size(), 0, 0 });
            fixupTargets.add(target);
            emit(0);
        }

        void beqz(int rs1, String target) {
            fixups.add(new int[] { insns.size(), 1, rs1 });
            fixupTargets.add(target);
            emit(0);
        }

        void bnez(int rs1, String target) {
            fixups.add(new int[] { insns.size(), 2, rs1 });
            fixupTargets.add(target);
            emit(0);
        }

        void bltz(int rs1, String target) {
            fixups.add(new int[] { insns.size(), 3, rs1 });
            fixupTargets.add(target);
            emit(0);
        }

        void blez(int rs1, String target) {
            // bge x0, rs1, target
            fixups.add(new int[] { insns.size(), 4, rs1 });
            fixupTargets.add(target);
            emit(0);
        }

        byte[] finish() {
            for (int i = 0; i < fixups.size(); i++) {
                int[] fx = fixups.get(i);
                int idx = fx[0];
                int type = fx[1];
                int reg = fx[2];
                Integer tgtIdx = labels.get(fixupTargets.get(i));
                if (tgtIdx == null) {
                    throw new IllegalStateException("Missing label: " + fixupTargets.get(i));
                }
                int off = (tgtIdx.intValue() - idx) * 4;
                int word;
                if (type == 0) {
                    int b20 = (off >>> 20) & 1;
                    int b10_1 = (off >>> 1) & 0x3FF;
                    int b11 = (off >>> 11) & 1;
                    int b19_12 = (off >>> 12) & 0xFF;
                    word = (b20 << 31) | (b10_1 << 21) | (b11 << 20) | (b19_12 << 12) | 0x6F;
                } else {
                    int rs1 = (type == 4) ? 0 : reg;
                    int rs2 = (type == 4) ? reg : 0;
                    int funct3 = (type == 1) ? 0 : (type == 2 ? 1 : (type == 3 ? 4 : 5));
                    int b12 = (off >>> 12) & 1;
                    int b10_5 = (off >>> 5) & 0x3F;
                    int b4_1 = (off >>> 1) & 0xF;
                    int b11 = (off >>> 11) & 1;
                    word = (b12 << 31) | (b10_5 << 25) | (rs2 << 20) | (rs1 << 15) | (funct3 << 12) | (b4_1 << 8)
                        | (b11 << 7) | 0x63;
                }
                insns.set(idx, Integer.valueOf(word));
            }
            byte[] out = new byte[insns.size() * 4];
            for (int i = 0; i < insns.size(); i++) {
                putU32LE(out, i * 4, insns.get(i)
                    .intValue());
            }
            return out;
        }
    }

    // -------------------------------------------------------------------------
    // ISO 9660 & Bootable El Torito + FAT12 ESP Image Builders
    // -------------------------------------------------------------------------

    private static byte[] buildMinimalIso9660(String volumeId, String fileName, String fileContent) {
        final int sec = 2048;
        final int totalSectors = 24;
        final int rootDirLba = 18;
        final int fileLba = 19;
        byte[] img = new byte[totalSectors * sec];
        byte[] fileBytes = fileContent.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(fileBytes, 0, img, fileLba * sec, fileBytes.length);

        ByteArrayOutputStream dir = new ByteArrayOutputStream();
        writeIsoDirRecord(dir, new byte[] { 0x00 }, rootDirLba, sec, true);
        writeIsoDirRecord(dir, new byte[] { 0x01 }, rootDirLba, sec, true);
        writeIsoDirRecord(dir, (fileName + ";1").getBytes(StandardCharsets.US_ASCII), fileLba, fileBytes.length, false);
        byte[] dirBytes = dir.toByteArray();
        System.arraycopy(dirBytes, 0, img, rootDirLba * sec, dirBytes.length);

        int pvd = 16 * sec;
        img[pvd] = 0x01;
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, img, pvd + 1, 5);
        img[pvd + 6] = 0x01;
        writeIsoAscii(img, pvd + 8, "OCRISCV", 32);
        writeIsoAscii(img, pvd + 40, volumeId, 32);
        putBoth32(img, pvd + 80, totalSectors);
        putBoth16(img, pvd + 120, 1);
        putBoth16(img, pvd + 124, 1);
        putBoth16(img, pvd + 128, sec);
        ByteArrayOutputStream rootRec = new ByteArrayOutputStream();
        writeIsoDirRecord(rootRec, new byte[] { 0x00 }, rootDirLba, sec, true);
        byte[] rr = rootRec.toByteArray();
        System.arraycopy(rr, 0, img, pvd + 156, rr.length);

        int term = 17 * sec;
        img[term] = (byte) 0xFF;
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, img, term + 1, 5);
        img[term + 6] = 0x01;
        return img;
    }

    /** Builds a valid ISO 9660 + El Torito UEFI (Platform 0xEF) bootable ISO with FAT12 ESP & BOOTRISCV64.EFI. */
    private static byte[] buildMinimalBootableElToritoIso(String volumeId, String fileName, String fileContent) {
        final int sec = 2048;
        final int bootCatLba = 20;
        final int espLba = 21;
        final int espSectors512 = 16; // 8 KiB FAT12 ESP = 4 optical sectors (LBAs 21..24)
        final int movedRootLba = 25;
        final int movedFileLba = 26;
        final int biggerTotal = 27;
        byte[] img = new byte[biggerTotal * sec];
        byte[] elSpec = "EL TORITO SPECIFICATION".getBytes(StandardCharsets.US_ASCII);
        byte[] fileBytes = fileContent.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(fileBytes, 0, img, movedFileLba * sec, fileBytes.length);

        ByteArrayOutputStream dir = new ByteArrayOutputStream();
        writeIsoDirRecord(dir, new byte[] { 0x00 }, movedRootLba, sec, true);
        writeIsoDirRecord(dir, new byte[] { 0x01 }, movedRootLba, sec, true);
        writeIsoDirRecord(dir, (fileName + ";1").getBytes(StandardCharsets.US_ASCII), movedFileLba, fileBytes.length,
            false);
        byte[] dirBytes = dir.toByteArray();
        System.arraycopy(dirBytes, 0, img, movedRootLba * sec, dirBytes.length);

        // LBA 16: PVD
        int pvd = 16 * sec;
        img[pvd] = 0x01;
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, img, pvd + 1, 5);
        img[pvd + 6] = 0x01;
        writeIsoAscii(img, pvd + 8, "OCRISCV", 32);
        writeIsoAscii(img, pvd + 40, volumeId, 32);
        putBoth32(img, pvd + 80, biggerTotal);
        putBoth16(img, pvd + 120, 1);
        putBoth16(img, pvd + 124, 1);
        putBoth16(img, pvd + 128, sec);
        ByteArrayOutputStream rootRec = new ByteArrayOutputStream();
        writeIsoDirRecord(rootRec, new byte[] { 0x00 }, movedRootLba, sec, true);
        byte[] rr = rootRec.toByteArray();
        System.arraycopy(rr, 0, img, pvd + 156, rr.length);

        // LBA 17: El Torito Boot Record
        int br = 17 * sec;
        img[br] = 0x00;
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, img, br + 1, 5);
        img[br + 6] = 0x01;
        System.arraycopy(elSpec, 0, img, br + 7, elSpec.length);
        putU32LE(img, br + 0x47, bootCatLba);

        // LBA 18: Volume Descriptor Terminator
        int term = 18 * sec;
        img[term] = (byte) 0xFF;
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, img, term + 1, 5);
        img[term + 6] = 0x01;

        // LBA 20: El Torito Boot Catalog (Validation Entry + UEFI Platform 0xEF Initial Entry)
        int cat = bootCatLba * sec;
        img[cat] = 0x01; // Header ID
        img[cat + 1] = (byte) 0xEF; // Platform ID = UEFI
        img[cat + 30] = 0x55;
        img[cat + 31] = (byte) 0xAA;
        int sum16 = 0;
        for (int i = 0; i < 32; i += 2) {
            if (i != 28) {
                sum16 = (sum16 + ((img[cat + i] & 0xFF) | ((img[cat + i + 1] & 0xFF) << 8))) & 0xFFFF;
            }
        }
        putU16LE(img, cat + 28, (-sum16) & 0xFFFF);

        // Initial/Default Entry at offset 32
        img[cat + 32] = (byte) 0x88; // Bootable
        img[cat + 33] = 0x00; // No emulation
        putU16LE(img, cat + 38, espSectors512); // Sector count (in 512B virtual sectors)
        putU32LE(img, cat + 40, espLba); // Load RBA (2048B LBA)

        // LBA 21: Minimal FAT12 ESP containing /EFI/BOOT/BOOTRISCV64.EFI (with valid PE32+ MZ header)
        byte[] esp = buildMinimalFat12EspWithDummyEfi(espSectors512);
        System.arraycopy(esp, 0, img, espLba * sec, esp.length);
        return img;
    }

    private static byte[] buildMinimalFat12EspWithDummyEfi(int totalSectors512) {
        byte[] esp = new byte[totalSectors512 * 512];
        // Boot sector (sector 0): 512B/sec, 1 sec/cluster, 1 reserved, 1 FAT (1 sec), 16 root entries (1 sec)
        esp[0] = (byte) 0xEB;
        esp[1] = 0x3C;
        esp[2] = (byte) 0x90;
        System.arraycopy("OCRISCV ".getBytes(StandardCharsets.US_ASCII), 0, esp, 3, 8);
        putU16LE(esp, 11, 512); // bytes/sector
        esp[13] = 1; // sectors/cluster
        putU16LE(esp, 14, 1); // reserved sectors
        esp[16] = 1; // num FATs
        putU16LE(esp, 17, 16); // root entries (16 * 32 = 512B = 1 sector)
        putU16LE(esp, 19, totalSectors512);
        esp[21] = (byte) 0xF8;
        putU16LE(esp, 22, 1); // sectors per FAT
        System.arraycopy("FAT12   ".getBytes(StandardCharsets.US_ASCII), 0, esp, 54, 8);
        esp[510] = 0x55;
        esp[511] = (byte) 0xAA;

        // FAT at sector 1 (offset 512): clusters 2 (EFI dir), 3 (BOOT dir), 4 (BOOTRISCV64.EFI) = EOF (0xFFF)
        int fat = 512;
        esp[fat] = (byte) 0xF8;
        esp[fat + 1] = (byte) 0xFF;
        esp[fat + 2] = (byte) 0xFF;
        // Cluster 2 = 0xFFF, Cluster 3 = 0xFFF -> bytes 3..5 = FF FF FF
        esp[fat + 3] = (byte) 0xFF;
        esp[fat + 4] = (byte) 0xFF;
        esp[fat + 5] = (byte) 0xFF;
        // Cluster 4 = 0xFFF -> bytes 6..7 = FF 0F
        esp[fat + 6] = (byte) 0xFF;
        esp[fat + 7] = 0x0F;

        // Root dir at sector 2 (offset 1024): entry "EFI        " -> cluster 2
        writeFatDirEntry(esp, 2 * 512, "EFI        ", 0x10, 2, 0);
        // Cluster 2 (sector 3, offset 1536): entry "BOOT       " -> cluster 3
        writeFatDirEntry(esp, 3 * 512, "BOOT       ", 0x10, 3, 0);
        // Cluster 3 (sector 4, offset 2048): LFN + 8.3 "BOOTRI~1EFI" for "BOOTRISCV64.EFI" -> cluster 4 (256B)
        byte[] dummyEfi = new byte[256];
        dummyEfi[0] = 'M';
        dummyEfi[1] = 'Z';
        putU32LE(dummyEfi, 0x3C, 0x40);
        dummyEfi[0x40] = 'P';
        dummyEfi[0x41] = 'E';
        putU16LE(dummyEfi, 0x44, 0x5064); // IMAGE_FILE_MACHINE_RISCV64
        putU16LE(dummyEfi, 0x40 + 24, 0x020B); // PE32_PLUS_MAGIC
        writeFatLfnPair(esp, 4 * 512, "BOOTRISCV64.EFI", "BOOTRI~1EFI", 0x20, 4, dummyEfi.length);
        // Cluster 4 (sector 5, offset 2560): dummy EFI payload
        System.arraycopy(dummyEfi, 0, esp, 5 * 512, dummyEfi.length);
        return esp;
    }

    private static void writeFatDirEntry(byte[] img, int off, String name11, int attr, int cluster, int size) {
        System.arraycopy(name11.getBytes(StandardCharsets.US_ASCII), 0, img, off, 11);
        img[off + 11] = (byte) attr;
        putU16LE(img, off + 26, cluster);
        putU32LE(img, off + 28, size);
    }

    private static void writeFatLfnPair(byte[] img, int off, String longName, String short11, int attr, int cluster,
        int size) {
        int csum = 0;
        byte[] s = short11.getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < 11; i++) {
            csum = (((csum & 1) << 7) + (csum >>> 1) + (s[i] & 0xFF)) & 0xFF;
        }
        // Two LFN entries (seq 0x42 for chars 13..15, seq 0x01 for chars 0..12)
        writeLfnEntry(img, off, 0x42, longName, 13, csum);
        writeLfnEntry(img, off + 32, 0x01, longName, 0, csum);
        writeFatDirEntry(img, off + 64, short11, attr, cluster, size);
    }

    private static void writeLfnEntry(byte[] img, int off, int seq, String name, int startChar, int csum) {
        img[off] = (byte) seq;
        img[off + 11] = 0x0F;
        img[off + 13] = (byte) csum;
        int[] slots = new int[] { 1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30 };
        for (int i = 0; i < slots.length; i++) {
            int idx = startChar + i;
            int ch;
            if (idx < name.length()) {
                ch = name.charAt(idx);
            } else if (idx == name.length()) {
                ch = 0x0000;
            } else {
                ch = 0xFFFF;
            }
            putU16LE(img, off + slots[i], ch);
        }
    }

    private static void writeIsoDirRecord(ByteArrayOutputStream out, byte[] fileId, int lba, int dataLen,
        boolean isDir) {
        int pad = ((fileId.length & 1) == 0) ? 1 : 0;
        int len = 33 + fileId.length + pad;
        byte[] rec = new byte[len];
        rec[0] = (byte) len;
        putBoth32(rec, 2, lba);
        putBoth32(rec, 10, dataLen);
        rec[18] = 126;
        rec[19] = 1;
        rec[20] = 1;
        rec[25] = (byte) (isDir ? 0x02 : 0x00);
        putBoth16(rec, 28, 1);
        rec[32] = (byte) fileId.length;
        System.arraycopy(fileId, 0, rec, 33, fileId.length);
        out.write(rec, 0, rec.length);
    }

    private static void writeIsoAscii(byte[] dst, int off, String text, int width) {
        Arrays.fill(dst, off, off + width, (byte) ' ');
        byte[] b = text.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, dst, off, Math.min(b.length, width));
    }

    private static void putBoth16(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 3] = (byte) (v & 0xFF);
    }

    private static void putBoth32(byte[] dst, int off, int v) {
        putU32LE(dst, off, v);
        dst[off + 4] = (byte) (v >>> 24);
        dst[off + 5] = (byte) (v >>> 16);
        dst[off + 6] = (byte) (v >>> 8);
        dst[off + 7] = (byte) v;
    }

    // -------------------------------------------------------------------------
    // VirtQueue & Mock Harness Helpers
    // -------------------------------------------------------------------------

    private static final class ScsiReply {

        final int virtioResponse;
        final int scsiStatus;
        final int senseLen;
        final byte[] sense;
        final byte[] dataIn;

        ScsiReply(int virtioResponse, int scsiStatus, int senseLen, byte[] sense, byte[] dataIn) {
            this.virtioResponse = virtioResponse;
            this.scsiStatus = scsiStatus;
            this.senseLen = senseLen;
            this.sense = sense;
            this.dataIn = dataIn;
        }
    }

    private static void clearUnitAttention(RamMemory ram, VirtioScsiDevice scsi, int target) throws TrapException {
        execScsi(ram, scsi, target, 0, new byte[] { 0x00, 0, 0, 0, 0, 0 }, null, 0);
    }

    private static void assertSense(ScsiReply reply, int expectedSk, int expectedAsc, int expectedAscq) {
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_S_OK, reply.virtioResponse);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_CHECK_CONDITION, reply.scsiStatus);
        assertTrue("Expected sense_len >= 18, got " + reply.senseLen, reply.senseLen >= 18);
        assertEquals(0x70, reply.sense[0] & 0xFF);
        assertEquals(expectedSk, reply.sense[2] & 0x0F);
        assertEquals(expectedAsc, reply.sense[12] & 0xFF);
        assertEquals(expectedAscq, reply.sense[13] & 0xFF);
    }

    private static void initAllQueues(RamMemory ram, VirtioScsiDevice scsi) {
        scsi.write32(VirtioScsiDevice.REG_STATUS, 0x0B);
        setupQueue(scsi, 0, Q0_DESC, Q0_AVAIL, Q0_USED);
        setupQueue(scsi, 1, Q1_DESC, Q1_AVAIL, Q1_USED);
        setupQueue(scsi, 2, Q2_DESC, Q2_AVAIL, Q2_USED);
        scsi.write32(VirtioScsiDevice.REG_STATUS, 0x0F);
    }

    private static void setupQueue(VirtioScsiDevice scsi, int qIdx, long desc, long avail, long used) {
        scsi.write32(VirtioScsiDevice.REG_QUEUE_SEL, qIdx);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_NUM, Q_SIZE);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_DESC_LOW, (int) desc);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_DESC_HIGH, (int) (desc >>> 32));
        scsi.write32(VirtioScsiDevice.REG_QUEUE_DRIVER_LOW, (int) avail);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_DRIVER_HIGH, (int) (avail >>> 32));
        scsi.write32(VirtioScsiDevice.REG_QUEUE_DEVICE_LOW, (int) used);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_DEVICE_HIGH, (int) (used >>> 32));
        scsi.write32(VirtioScsiDevice.REG_QUEUE_READY, 1);
    }

    private static void postEventBuffers(RamMemory ram, VirtioScsiDevice scsi, int count) throws TrapException {
        int availIdx = ram.read16(Q1_AVAIL + 2L) & 0xFFFF;
        for (int i = 0; i < count; i++) {
            int idx = (availIdx + i) % Q_SIZE;
            long bufAddr = EVENT_BUF_BASE + (long) idx * 32L;
            writeDesc(ram, Q1_DESC, idx, bufAddr, 16, VirtioScsiDevice.VRING_DESC_F_WRITE, 0);
            ram.write16(Q1_AVAIL + 4L + (long) ((availIdx + i) % Q_SIZE) * 2L, idx);
        }
        ram.write16(Q1_AVAIL + 2L, (availIdx + count) & 0xFFFF);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_NOTIFY, VirtioScsiDevice.QUEUE_EVENT);
    }

    private static List<int[]> readUsedEvents(RamMemory ram, int startUsedIdx) throws TrapException {
        int curUsed = ram.read16(Q1_USED + 2L) & 0xFFFF;
        List<int[]> events = new ArrayList<int[]>();
        for (int u = startUsedIdx; u != curUsed; u = (u + 1) & 0xFFFF) {
            long elemAddr = Q1_USED + 4L + (long) (u % Q_SIZE) * 8L;
            int headIdx = ram.read32(elemAddr);
            long bufAddr = EVENT_BUF_BASE + (long) headIdx * 32L;
            byte[] raw = ram.readBytes(bufAddr, 16);
            events.add(new int[] { readU32LE(raw, 0), raw[5] & 0xFF, ((raw[6] & 0x3F) << 8) | (raw[7] & 0xFF),
                readU32LE(raw, 12) });
        }
        return events;
    }

    private static ScsiReply execScsi(RamMemory ram, VirtioScsiDevice scsi, int target, int lun, byte[] cdb,
        byte[] dataOut, int dataInLen) throws TrapException {
        byte[] reqHdr = new byte[19 + 32];
        reqHdr[0] = 1;
        reqHdr[1] = (byte) target;
        reqHdr[2] = (byte) (((lun >>> 8) & 0x3F) | 0x40);
        reqHdr[3] = (byte) (lun & 0xFF);
        System.arraycopy(cdb, 0, reqHdr, 19, Math.min(cdb.length, 32));
        ram.writeBytes(REQ_BUF, reqHdr);
        ram.zeroBytes(RESP_BUF, 108);
        if (dataInLen > 0) {
            ram.zeroBytes(DATA_IN_BUF, dataInLen);
        }

        int dIdx = 0;
        boolean hasDataOut = (dataOut != null && dataOut.length > 0);
        boolean hasDataIn = (dataInLen > 0);
        if (hasDataOut) {
            ram.writeBytes(DATA_OUT_BUF, dataOut);
        }

        writeDesc(ram, Q2_DESC, dIdx, REQ_BUF, reqHdr.length, VirtioScsiDevice.VRING_DESC_F_NEXT, dIdx + 1);
        dIdx++;
        if (hasDataOut) {
            writeDesc(ram, Q2_DESC, dIdx, DATA_OUT_BUF, dataOut.length, VirtioScsiDevice.VRING_DESC_F_NEXT, dIdx + 1);
            dIdx++;
        }
        writeDesc(ram, Q2_DESC, dIdx, RESP_BUF, 108,
            VirtioScsiDevice.VRING_DESC_F_WRITE | (hasDataIn ? VirtioScsiDevice.VRING_DESC_F_NEXT : 0),
            hasDataIn ? (dIdx + 1) : 0);
        dIdx++;
        if (hasDataIn) {
            writeDesc(ram, Q2_DESC, dIdx, DATA_IN_BUF, dataInLen, VirtioScsiDevice.VRING_DESC_F_WRITE, 0);
        }

        int availIdx = ram.read16(Q2_AVAIL + 2L) & 0xFFFF;
        ram.write16(Q2_AVAIL + 4L + (long) (availIdx % Q_SIZE) * 2L, 0);
        ram.write16(Q2_AVAIL + 2L, (availIdx + 1) & 0xFFFF);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_NOTIFY, VirtioScsiDevice.QUEUE_REQUEST);

        byte[] respRaw = ram.readBytes(RESP_BUF, 108);
        int senseLen = readU32LE(respRaw, 0);
        int scsiStatus = respRaw[10] & 0xFF;
        int virtioResp = respRaw[11] & 0xFF;
        byte[] sense = Arrays.copyOfRange(respRaw, 12, 12 + 96);
        byte[] dataIn = hasDataIn ? ram.readBytes(DATA_IN_BUF, dataInLen) : new byte[0];
        return new ScsiReply(virtioResp, scsiStatus, senseLen, sense, dataIn);
    }

    private static void writeDesc(RamMemory ram, long descTable, int idx, long addr, int len, int flags, int next)
        throws TrapException {
        long p = descTable + (long) idx * 16L;
        ram.write64(p, addr);
        ram.write32(p + 8L, len);
        ram.write16(p + 12L, flags);
        ram.write16(p + 14L, next);
    }

    private static void bootArchIntoLinux(RiscVArchitecture arch, int maxSteps) {
        boolean syncRet = false;
        for (int i = 0; i < maxSteps && !arch.isLinuxMode(); i++) {
            ExecutionResult res = arch.runThreaded(syncRet);
            syncRet = false;
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncRet = true;
            }
        }
        assertTrue("VM must enter linuxMode", arch.isLinuxMode());
    }

    private static SimpleMemOcFs buildUartSpinKernelFs() {
        byte[] img = new byte[128];
        putU32LE(img, 0, 0x0400_006F);
        byte[] magic1 = "RISCV\0\0\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic1, 0, img, 0x30, 8);
        img[0x38] = 'R';
        img[0x39] = 'S';
        img[0x3A] = 'C';
        img[0x3B] = 0x05;
        putU32LE(img, 0x10, 4096);
        putU32LE(img, 0x40, 0x1050_0073);
        putU32LE(img, 0x44, 0xFFDFF06F);
        SimpleMemOcFs fs = new SimpleMemOcFs(64L * 1024L, true);
        fs.putFile("boot/Image", img);
        return fs;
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
                    String name = method.getName();
                    if ("architecture".equals(name)) {
                        return arch;
                    }
                    if ("equals".equals(name)) {
                        return Boolean.valueOf(proxy == (args != null && args.length > 0 ? args[0] : null));
                    }
                    if ("hashCode".equals(name)) {
                        return Integer.valueOf(System.identityHashCode(proxy));
                    }
                    if ("toString".equals(name)) {
                        return "MockMachine(" + arch + ")";
                    }
                    return defaultVal(method.getReturnType());
                }
            });
    }

    private static Context mockContextWithNodeHost(final Environment host) {
        final Node node = (Node) Proxy.newProxyInstance(
            Node.class.getClassLoader(),
            new Class<?>[] { Node.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("host".equals(method.getName())) {
                        return host;
                    }
                    return null;
                }
            });
        return (Context) Proxy.newProxyInstance(
            Context.class.getClassLoader(),
            new Class<?>[] { Context.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("node".equals(method.getName())) {
                        return node;
                    }
                    return defaultVal(method.getReturnType());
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
                        return String.valueOf(values[((Integer) args[0]).intValue()]);
                    }
                    if ("checkByteArray".equals(name)) {
                        Object v = values[((Integer) args[0]).intValue()];
                        return (v instanceof byte[]) ? v : String.valueOf(v)
                            .getBytes(StandardCharsets.UTF_8);
                    }
                    return null;
                }
            });
    }

    private static void pushString(Uart16550Device uart, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i < bytes.length; i++) {
            uart.pushRxByte(bytes[i] & 0xFF);
        }
    }

    private static boolean verifyCdromInfoWriteBits(String log) {
        String[] lines = log.split("\\r?\\n");
        int sr0Col = -1;
        int sr1Col = -1;
        boolean sawCdr = false;
        boolean sawCdrw = false;
        boolean sawDvdr = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.startsWith("drive name:")) {
                String[] vals = line.substring("drive name:".length())
                    .trim()
                    .split("\\s+");
                for (int c = 0; c < vals.length; c++) {
                    if ("sr0".equals(vals[c])) {
                        sr0Col = c;
                    } else if ("sr1".equals(vals[c])) {
                        sr1Col = c;
                    }
                }
            } else if (sr0Col >= 0 && sr1Col >= 0) {
                if (line.startsWith("Can write CD-R:")) {
                    String[] vals = line.substring("Can write CD-R:".length())
                        .trim()
                        .split("\\s+");
                    sawCdr = vals.length > Math.max(sr0Col, sr1Col) && "1".equals(vals[sr0Col])
                        && "0".equals(vals[sr1Col]);
                } else if (line.startsWith("Can write CD-RW:")) {
                    String[] vals = line.substring("Can write CD-RW:".length())
                        .trim()
                        .split("\\s+");
                    sawCdrw = vals.length > Math.max(sr0Col, sr1Col) && "1".equals(vals[sr0Col])
                        && "0".equals(vals[sr1Col]);
                } else if (line.startsWith("Can write DVD-R:")) {
                    String[] vals = line.substring("Can write DVD-R:".length())
                        .trim()
                        .split("\\s+");
                    sawDvdr = vals.length > Math.max(sr0Col, sr1Col) && "1".equals(vals[sr0Col])
                        && "0".equals(vals[sr1Col]);
                }
            }
        }
        return sawCdr && sawCdrw && sawDvdr;
    }

    private static String tail(StringBuilder sb, int maxChars) {
        return sb.length() <= maxChars ? sb.toString() : sb.substring(sb.length() - maxChars);
    }

    private static void putZStr(byte[] dst, int off, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, dst, off, b.length);
        dst[off + b.length] = 0;
    }

    private static int readU16BE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int readU32BE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static int readU32LE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static void putU16LE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putU32LE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putU64LE(byte[] b, int off, long v) {
        putU32LE(b, off, (int) v);
        putU32LE(b, off + 4, (int) (v >>> 32));
    }

    private static Object defaultVal(Class<?> ret) {
        if (ret == boolean.class) {
            return Boolean.FALSE;
        }
        if (ret == int.class) {
            return Integer.valueOf(0);
        }
        if (ret == long.class) {
            return Long.valueOf(0L);
        }
        if (ret == double.class) {
            return Double.valueOf(0.0D);
        }
        return null;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursive(c);
            }
        }
        f.delete();
    }

    private static final class SimpleMemOcFs implements FileSystem {

        private final long totalBytes;
        private final boolean readOnly;
        private final Map<String, byte[]> files = new LinkedHashMap<String, byte[]>();
        private final Map<Integer, Handle> handles = new LinkedHashMap<Integer, Handle>();
        private int nextHandle = 1;

        SimpleMemOcFs(long totalBytes, boolean readOnly) {
            this.totalBytes = totalBytes;
            this.readOnly = readOnly;
        }

        void putFile(String relPath, byte[] data) {
            files.put(norm(relPath), Arrays.copyOf(data, data.length));
        }

        private static String norm(String p) {
            if (p == null) {
                return "";
            }
            String s = p.trim();
            while (s.startsWith("/")) {
                s = s.substring(1);
            }
            while (s.endsWith("/")) {
                s = s.substring(0, s.length() - 1);
            }
            return s;
        }

        @Override
        public boolean isReadOnly() {
            return readOnly;
        }

        @Override
        public long spaceTotal() {
            return totalBytes;
        }

        @Override
        public long spaceUsed() {
            long sum = 0L;
            for (byte[] v : files.values()) {
                sum += v.length;
            }
            return sum;
        }

        @Override
        public boolean exists(String path) {
            String n = norm(path);
            return n.isEmpty() || files.containsKey(n);
        }

        @Override
        public long size(String path) {
            byte[] b = files.get(norm(path));
            return b != null ? b.length : 0L;
        }

        @Override
        public boolean isDirectory(String path) {
            return norm(path).isEmpty();
        }

        @Override
        public long lastModified(String path) {
            return 1700000000000L;
        }

        @Override
        public String[] list(String path) {
            if (!norm(path).isEmpty()) {
                return null;
            }
            return files.keySet()
                .toArray(new String[0]);
        }

        @Override
        public boolean makeDirectory(String path) {
            return !readOnly;
        }

        @Override
        public boolean delete(String path) {
            return !readOnly && files.remove(norm(path)) != null;
        }

        @Override
        public boolean rename(String from, String to) {
            return false;
        }

        @Override
        public boolean setLastModified(String path, long time) {
            return true;
        }

        @Override
        public int open(String path, Mode mode) throws FileNotFoundException {
            String key = norm(path);
            byte[] data = files.get(key);
            if (mode != Mode.Read || data == null) {
                throw new FileNotFoundException(key);
            }
            int id = nextHandle++;
            final ByteArrayInputStream bais = new ByteArrayInputStream(data);
            handles.put(Integer.valueOf(id), new Handle() {

                @Override
                public long position() {
                    return 0L;
                }

                @Override
                public long length() {
                    return data.length;
                }

                @Override
                public void close() {}

                @Override
                public int read(byte[] dst) {
                    return bais.read(dst, 0, dst.length);
                }

                @Override
                public long seek(long to) {
                    return to;
                }

                @Override
                public void write(byte[] value) throws IOException {
                    throw new IOException("Read-only");
                }
            });
            return id;
        }

        @Override
        public Handle getHandle(int handle) {
            return handles.get(Integer.valueOf(handle));
        }

        @Override
        public void close() {}

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
    }

    private static final class LiveArchEnv {

        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Map<String, Object> hosts = new LinkedHashMap<String, Object>();
        final Map<String, String> labels = new LinkedHashMap<String, String>();
        final Queue<Signal> signals = new ArrayDeque<Signal>();

        LiveArchEnv() {
            components.put("eeprom-0", "eeprom");
        }

        public static final class FsEnv implements Environment {

            private final FileSystem fs;

            FsEnv(FileSystem fs) {
                this.fs = fs;
            }

            public FileSystem fileSystem() {
                return fs;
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
            public void onMessage(li.cil.oc.api.network.Message message) {}
        }

        void addHostFs(String addr, FileSystem fs, String label) {
            components.put(addr, "filesystem");
            hosts.put(addr, new FsEnv(fs));
            labels.put(addr, label);
        }

        void addOpticalBurner(String addr, TileEntityOpticalBurner burner) {
            components.put(addr, "optical_burner");
            hosts.put(addr, burner);
        }

        void addOpticalDrive(String addr, TileEntityOpticalDrive drive) {
            components.put(addr, "optical_drive");
            hosts.put(addr, drive);
        }

        RiscVArchitecture createArch(final long ramBytes) {
            final Network network = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("node".equals(method.getName()) && args != null && args.length == 1) {
                            String addr = String.valueOf(args[0]);
                            String type = components.get(addr);
                            if (type != null) {
                                return makeComponent(addr, type, hosts.get(addr));
                            }
                        }
                        return defaultVal(method.getReturnType());
                    }
                });
            final MachineHost mhost = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("internalComponents".equals(method.getName())) {
                            return Collections.<ItemStack>emptyList();
                        }
                        return defaultVal(method.getReturnType());
                    }
                });
            final Machine machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String m = method.getName();
                        if ("host".equals(m)) {
                            return mhost;
                        }
                        if ("node".equals(m)) {
                            return makeNodeWithNet("machine-burner-test", network);
                        }
                        if ("components".equals(m)) {
                            return components;
                        }
                        if ("popSignal".equals(m)) {
                            return signals.poll();
                        }
                        if ("invoke".equals(m) && args != null && args.length == 3 && args[0] instanceof String) {
                            String addr = (String) args[0];
                            String call = (String) args[1];
                            if ("eeprom-0".equals(addr) && "get".equals(call)) {
                                return new Object[] {
                                    RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII) };
                            }
                            if ("eeprom-0".equals(addr) && "getData".equals(call)) {
                                return new Object[] { new byte[0] };
                            }
                            if ("getLabel".equals(call)) {
                                return new Object[] { labels.get(addr) };
                            }
                            return new Object[0];
                        }
                        if ("isRunning".equals(m)) {
                            return Boolean.TRUE;
                        }
                        return defaultVal(method.getReturnType());
                    }
                });
            return new RiscVArchitecture(machine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> components) {
                    return ramBytes;
                }
            };
        }

        private static Node makeNodeWithNet(final String addr, final Network net) {
            return (Node) Proxy.newProxyInstance(
                Node.class.getClassLoader(),
                new Class<?>[] { Node.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("address".equals(method.getName())) {
                            return addr;
                        }
                        if ("network".equals(method.getName())) {
                            return net;
                        }
                        return defaultVal(method.getReturnType());
                    }
                });
        }

        private static Component makeComponent(final String addr, final String type, final Object hostObj) {
            return (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String m = method.getName();
                        if ("address".equals(m)) {
                            return addr;
                        }
                        if ("name".equals(m)) {
                            return type;
                        }
                        if ("host".equals(m)) {
                            return hostObj;
                        }
                        if ("canBeSeenFrom".equals(m)) {
                            return Boolean.TRUE;
                        }
                        return defaultVal(method.getReturnType());
                    }
                });
        }
    }
}
