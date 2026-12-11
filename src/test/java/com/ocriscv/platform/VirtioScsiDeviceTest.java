package com.ocriscv.platform;

import static org.junit.Assert.assertArrayEquals;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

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
import com.ocriscv.cpu.TrapException;
import com.ocriscv.firmware.UefiFirmware;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.oc.VmSnapshotStore;
import com.ocriscv.optical.TileEntityOpticalBurner;
import com.ocriscv.optical.TileEntityOpticalDrive;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Thorough unit, integration, and live Alpine 3.25 ({@code 7.3.8-0-lts}) tests for
 * {@link VirtioScsiDevice} ({@code 0x1001_0000}, PLIC IRQ {@code 17}):
 * <ul>
 * <li>VirtIO-MMIO v2 registers, config space, features, {@code controlq} TMF, and {@code eventq}.</li>
 * <li>Full SPC/MMC/SBC CDB set, 64-bit bounds/overflow protection, write-protect &amp; invalid CDB sense.</li>
 * <li>Optical drive insert/swap/eject ({@code /dev/srX}), removable OC floppy hot-swap &amp; flush
 * ({@code /dev/sdX}), and dynamic external HDD hot-add/hot-remove ({@code TRANSPORT_RESET}).</li>
 * <li>UEFI El Torito boot from SCSI CD-ROM, DTB node emission, and snapshot backward compatibility.</li>
 * <li>Live Alpine 3.25 {@code .svhd} kernel verification with {@code jitFallbackSteps == 0}.</li>
 * </ul>
 */
public class VirtioScsiDeviceTest {

    private static final File REAL_ALPINE_SVHD = new File("/root/mcmods/7b30549a-af11-44cd-af8c-33ccc52d484d.svhd");

    private static final long RAM_BASE = RamMemory.RAM_BASE;
    private static final int Q_SIZE = 16;

    // Guest RAM layout for unit-test virtqueues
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
    private static final long EVENT_BUF_BASE = RAM_BASE + 0x0025_0000L;
    private static final long CTRL_REQ_BUF = RAM_BASE + 0x0026_0000L;
    private static final long CTRL_RESP_BUF = RAM_BASE + 0x0027_0000L;

    private File tempDir;

    @Before
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("ocriscv_vscsi_test")
            .toFile();
    }

    @After
    public void tearDown() {
        deleteRecursive(tempDir);
    }

    // -------------------------------------------------------------------------
    // 1. MMIO v2 Registers, Config Space, Features & controlq TMF
    // -------------------------------------------------------------------------

    @Test
    public void testMmioRegistersConfigSpaceAndControlQueueTmf() throws Exception {
        RamMemory ram = new RamMemory(RAM_BASE, 4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioScsiDevice scsi = new VirtioScsiDevice(ram, plic);

        assertEquals(0x1001_0000L, scsi.getBaseAddress());
        assertEquals(0x1000L, scsi.getSize());
        assertEquals(17, scsi.getIrqNumber());

        assertEquals(VirtioScsiDevice.MAGIC_VALUE, scsi.read32(VirtioScsiDevice.REG_MAGIC_VALUE));
        assertEquals(VirtioScsiDevice.VERSION_MODERN, scsi.read32(VirtioScsiDevice.REG_VERSION));
        assertEquals(VirtioScsiDevice.DEVICE_ID_SCSI, scsi.read32(VirtioScsiDevice.REG_DEVICE_ID));
        assertEquals(VirtioScsiDevice.VENDOR_ID_QEMU, scsi.read32(VirtioScsiDevice.REG_VENDOR_ID));

        // Feature bits: VIRTIO_F_VERSION_1 | VIRTIO_SCSI_F_HOTPLUG | VIRTIO_SCSI_F_CHANGE
        scsi.write32(VirtioScsiDevice.REG_DEVICE_FEATURES_SEL, 0);
        int featLo = scsi.read32(VirtioScsiDevice.REG_DEVICE_FEATURES);
        assertEquals((int) (VirtioScsiDevice.VIRTIO_SCSI_F_HOTPLUG | VirtioScsiDevice.VIRTIO_SCSI_F_CHANGE), featLo);
        scsi.write32(VirtioScsiDevice.REG_DEVICE_FEATURES_SEL, 1);
        int featHi = scsi.read32(VirtioScsiDevice.REG_DEVICE_FEATURES);
        assertEquals(1, featHi); // bit 32 = VIRTIO_F_VERSION_1

        // Config space (0x100..0x123)
        assertEquals(1, scsi.read32(VirtioScsiDevice.REG_CONFIG_BASE + 0L)); // num_queues
        assertEquals(126, scsi.read32(VirtioScsiDevice.REG_CONFIG_BASE + 4L)); // seg_max
        assertEquals(256, scsi.read32(VirtioScsiDevice.REG_CONFIG_BASE + 8L)); // max_sectors
        assertEquals(64, scsi.read32(VirtioScsiDevice.REG_CONFIG_BASE + 12L)); // cmd_per_lun
        assertEquals(16, scsi.read32(VirtioScsiDevice.REG_CONFIG_BASE + 16L)); // event_info_size
        assertEquals(96, scsi.read32(VirtioScsiDevice.REG_CONFIG_BASE + 20L)); // sense_size
        assertEquals(32, scsi.read32(VirtioScsiDevice.REG_CONFIG_BASE + 24L)); // cdb_size
        assertEquals(0, scsi.read16(VirtioScsiDevice.REG_CONFIG_BASE + 28L)); // max_channel
        assertEquals(23, scsi.read16(VirtioScsiDevice.REG_CONFIG_BASE + 30L)); // max_target
        assertEquals(0, scsi.read32(VirtioScsiDevice.REG_CONFIG_BASE + 32L)); // max_lun

        // Queue selection bounds
        scsi.write32(VirtioScsiDevice.REG_QUEUE_SEL, 0);
        assertEquals(VirtioScsiDevice.QUEUE_NUM_MAX, scsi.read32(VirtioScsiDevice.REG_QUEUE_NUM_MAX));
        scsi.write32(VirtioScsiDevice.REG_QUEUE_SEL, 2);
        assertEquals(VirtioScsiDevice.QUEUE_NUM_MAX, scsi.read32(VirtioScsiDevice.REG_QUEUE_NUM_MAX));
        scsi.write32(VirtioScsiDevice.REG_QUEUE_SEL, 3);
        assertEquals(0, scsi.read32(VirtioScsiDevice.REG_QUEUE_NUM_MAX));

        initAllQueues(ram, scsi);
        scsi.attachTarget(0, VirtioScsiDevice.TargetKind.OPTICAL, null, null, null, false);

        // controlq TMF: ABORT_TASK, I_T_NEXUS_RESET, LOGICAL_UNIT_RESET -> FUNCTION_COMPLETE (0)
        assertEquals(
            VirtioScsiDevice.VIRTIO_SCSI_S_FUNCTION_COMPLETE,
            sendTmf(ram, scsi, VirtioScsiDevice.VIRTIO_SCSI_T_TMF_ABORT_TASK, 0, 0));
        assertEquals(
            VirtioScsiDevice.VIRTIO_SCSI_S_FUNCTION_COMPLETE,
            sendTmf(ram, scsi, VirtioScsiDevice.VIRTIO_SCSI_T_TMF_I_T_NEXUS_RESET, 0, 0));
        assertEquals(
            VirtioScsiDevice.VIRTIO_SCSI_S_FUNCTION_COMPLETE,
            sendTmf(ram, scsi, VirtioScsiDevice.VIRTIO_SCSI_T_TMF_LOGICAL_UNIT_RESET, 0, 0));
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_S_FUNCTION_REJECTED, sendTmf(ram, scsi, 99, 0, 0));
    }

    // -------------------------------------------------------------------------
    // 2. Optical Drive SPC/MMC CDB Suite + Live Insert / Swap / Eject
    // -------------------------------------------------------------------------

    @Test
    public void testOpticalDriveAllCdbCommandsAndLiveMediaSwapAndGuestEject() throws Exception {
        RamMemory ram = new RamMemory(RAM_BASE, 4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioScsiDevice scsi = new VirtioScsiDevice(ram, plic);
        initAllQueues(ram, scsi);

        // Pre-post 8 eventq buffers
        int eventAvail = postEventBuffers(ram, scsi, 8);
        assertEquals(8, eventAvail);

        // Register empty optical drive at target 0
        scsi.attachTarget(0, VirtioScsiDevice.TargetKind.OPTICAL, null, "Optical CD-ROM  ", null, false);

        // Unattached target 1 -> VIRTIO_SCSI_S_BAD_TARGET
        ScsiReply badTgt = execScsi(ram, scsi, 1, 0, new byte[] { 0x12, 0, 0, 0, 36, 0 }, null, 36);
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_S_BAD_TARGET, badTgt.virtioResponse);

        // INQUIRY standard on empty optical drive -> TYPE_ROM (0x05), RMB=1 (0x80)
        ScsiReply inq = execScsi(ram, scsi, 0, 0, new byte[] { 0x12, 0, 0, 0, 36, 0 }, null, 36);
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_S_OK, inq.virtioResponse);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, inq.scsiStatus);
        assertEquals(0x05, inq.dataIn[0] & 0x1F);
        assertEquals(0x80, inq.dataIn[1] & 0x80);
        assertTrue(new String(inq.dataIn, 8, 8, StandardCharsets.US_ASCII).startsWith("OCRISCV"));

        // INQUIRY EVPD 0x00, 0x80, 0x83
        ScsiReply vpd0 = execScsi(ram, scsi, 0, 0, new byte[] { 0x12, 0x01, 0x00, 0, 16, 0 }, null, 16);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, vpd0.scsiStatus);
        assertEquals(3, vpd0.dataIn[3] & 0xFF);
        ScsiReply vpd80 = execScsi(ram, scsi, 0, 0, new byte[] { 0x12, 0x01, (byte) 0x80, 0, 64, 0 }, null, 64);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, vpd80.scsiStatus);
        assertTrue(new String(vpd80.dataIn, 4, vpd80.dataIn[3] & 0xFF, StandardCharsets.US_ASCII).contains("T00"));
        ScsiReply vpd83 = execScsi(ram, scsi, 0, 0, new byte[] { 0x12, 0x01, (byte) 0x83, 0, 64, 0 }, null, 64);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, vpd83.scsiStatus);
        assertEquals(0x83, vpd83.dataIn[1] & 0xFF);

        // REPORT_LUNS -> 1 LUN (LUN 0)
        ScsiReply luns = execScsi(
            ram,
            scsi,
            0,
            0,
            new byte[] { (byte) 0xA0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 0, 0 },
            null,
            16);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, luns.scsiStatus);
        assertEquals(8, readU32BE(luns.dataIn, 0));

        // Empty tray: TEST_UNIT_READY -> NOT_READY / MEDIUM_NOT_PRESENT (0x02/0x3A/0x00)
        ScsiReply turEmpty = execScsi(ram, scsi, 0, 0, new byte[] { 0x00, 0, 0, 0, 0, 0 }, null, 0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_CHECK_CONDITION, turEmpty.scsiStatus);
        assertSense(turEmpty, 0x02, 0x3A, 0x00);

        // REQUEST_SENSE returns recorded sense
        ScsiReply rs = execScsi(ram, scsi, 0, 0, new byte[] { 0x03, 0, 0, 0, 18, 0 }, null, 18);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, rs.scsiStatus);
        assertEquals(0x02, rs.dataIn[2] & 0x0F);
        assertEquals(0x3A, rs.dataIn[12] & 0xFF);

        // GET_EVENT_STATUS_NOTIFICATION (empty) -> MediaPresent = 0
        ScsiReply gesnEmpty = execScsi(ram, scsi, 0, 0, new byte[] { 0x4A, 0x01, 0, 0, 0x10, 0, 0, 0, 8, 0 }, null, 8);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, gesnEmpty.scsiStatus);
        assertEquals(0x04, gesnEmpty.dataIn[2] & 0x0F);
        assertEquals(0x00, gesnEmpty.dataIn[5] & 0x02); // Media absent

        // MECHANISM_STATUS & GET_CONFIGURATION (empty -> profile 0x0000)
        ScsiReply mech = execScsi(
            ram,
            scsi,
            0,
            0,
            new byte[] { (byte) 0xBD, 0, 0, 0, 0, 0, 0, 0, 0, 8, 0, 0 },
            null,
            8);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, mech.scsiStatus);
        ScsiReply gcfgEmpty = execScsi(ram, scsi, 0, 0, new byte[] { 0x46, 0, 0, 0, 0, 0, 0, 0, 64, 0 }, null, 64);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, gcfgEmpty.scsiStatus);
        assertEquals(0x0000, readU16BE(gcfgEmpty.dataIn, 6));

        // Empty -> empty replaceMedia(0, null, null) MUST be a complete no-op (no UNIT_ATTENTION, no eventq events).
        int emptyEventsBefore = ram.read16(Q1_USED + 2L) & 0xFFFF;
        assertNull(scsi.replaceMedia(0, null, null));
        assertEquals(0, readUsedEvents(ram, emptyEventsBefore).size());
        assertEquals(
            0,
            scsi.getTarget(0)
                .getUnitAttentionAsc());
        assertEquals(
            VirtioScsiDevice.GESN_MEDIA_NO_CHANGE,
            scsi.getTarget(0)
                .getGesnMediaEvent());

        // Insert ISO disc (8 optical sectors = 16 KiB) WITHOUT AN_SUBSCRIBE -> emits ONLY PARAM_CHANGE(0x2A, 0x09)!
        byte[] iso1 = new byte[8 * 2048];
        byte[] sig1 = "OPTICAL_DISC_ONE_OK".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(sig1, 0, iso1, 2 * 2048, sig1.length);
        int usedEventsBefore = ram.read16(Q1_USED + 2L) & 0xFFFF;
        scsi.replaceMedia(0, new VirtioBlockDevice.MemoryBlockBackend(iso1, true), "disc1.iso");

        List<int[]> evs = readUsedEvents(ram, usedEventsBefore);
        assertEquals(
            "Unsubscribed optical insert must emit only PARAM_CHANGE (no unsubscribed ASYNC_NOTIFY)",
            1,
            evs.size());
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_T_PARAM_CHANGE, evs.get(0)[0]);
        assertEquals(0, evs.get(0)[1]);
        assertEquals(VirtioScsiDevice.ASC_PARAMETERS_CHANGED, evs.get(0)[3] & 0xFF);
        assertEquals(VirtioScsiDevice.ASCQ_CAPACITY_DATA_CHANGED, (evs.get(0)[3] >>> 8) & 0xFF);

        // Subscribe to ASYNC_MEDIA_CHANGE via controlq VIRTIO_SCSI_T_AN_SUBSCRIBE -> subsequent swap emits BOTH!
        int[] anSubResp = sendAnControl(
            ram,
            scsi,
            VirtioScsiDevice.VIRTIO_SCSI_T_AN_SUBSCRIBE,
            0,
            0,
            VirtioScsiDevice.VIRTIO_SCSI_EVT_ASYNC_MEDIA_CHANGE);
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_S_OK, anSubResp[1]);
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_EVT_ASYNC_MEDIA_CHANGE, anSubResp[0]);
        int subEventsBefore = ram.read16(Q1_USED + 2L) & 0xFFFF;
        scsi.replaceMedia(0, new VirtioBlockDevice.MemoryBlockBackend(iso1, true), "disc1-sub.iso");
        List<int[]> subEvs = readUsedEvents(ram, subEventsBefore);
        assertEquals("Subscribed optical media change must emit ASYNC_NOTIFY + PARAM_CHANGE", 2, subEvs.size());
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_T_ASYNC_NOTIFY, subEvs.get(0)[0]);
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_EVT_ASYNC_MEDIA_CHANGE, subEvs.get(0)[3]);
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_T_PARAM_CHANGE, subEvs.get(1)[0]);
        assertEquals(VirtioScsiDevice.ASC_PARAMETERS_CHANGED, subEvs.get(1)[3] & 0xFF);
        assertEquals(VirtioScsiDevice.ASCQ_CAPACITY_DATA_CHANGED, (subEvs.get(1)[3] >>> 8) & 0xFF);
        // Unsubscribe so subsequent test checks stay on default unsubscribed path.
        int[] anUnsubResp = sendAnControl(ram, scsi, VirtioScsiDevice.VIRTIO_SCSI_T_AN_SUBSCRIBE, 0, 0, 0);
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_S_OK, anUnsubResp[1]);
        assertEquals(0, anUnsubResp[0]);

        // GET_EVENT_STATUS_NOTIFICATION reports CHANGED (4) + MediaPresent (0x02), then clears to 0
        ScsiReply gesnIns = execScsi(ram, scsi, 0, 0, new byte[] { 0x4A, 0x01, 0, 0, 0x10, 0, 0, 0, 8, 0 }, null, 8);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, gesnIns.scsiStatus);
        assertEquals(VirtioScsiDevice.GESN_MEDIA_CHANGED, gesnIns.dataIn[4] & 0x0F);
        assertEquals(0x02, gesnIns.dataIn[5] & 0x02);
        ScsiReply gesnSteady = execScsi(ram, scsi, 0, 0, new byte[] { 0x4A, 0x01, 0, 0, 0x10, 0, 0, 0, 8, 0 }, null, 8);
        assertEquals(VirtioScsiDevice.GESN_MEDIA_NO_CHANGE, gesnSteady.dataIn[4] & 0x0F);
        assertEquals(0x02, gesnSteady.dataIn[5] & 0x02);

        // First TEST_UNIT_READY delivers latched UNIT_ATTENTION / MEDIUM_MAY_HAVE_CHANGED (0x06/0x28/0x00)
        ScsiReply turUa = execScsi(ram, scsi, 0, 0, new byte[] { 0x00, 0, 0, 0, 0, 0 }, null, 0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_CHECK_CONDITION, turUa.scsiStatus);
        assertSense(turUa, 0x06, 0x28, 0x00);

        // Next TEST_UNIT_READY succeeds
        ScsiReply turOk = execScsi(ram, scsi, 0, 0, new byte[] { 0x00, 0, 0, 0, 0, 0 }, null, 0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, turOk.scsiStatus);

        // READ_CAPACITY_10 -> lastLba = 7, blockSize = 2048
        ScsiReply cap = execScsi(ram, scsi, 0, 0, new byte[] { 0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, null, 8);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, cap.scsiStatus);
        assertEquals(7, readU32BE(cap.dataIn, 0));
        assertEquals(2048, readU32BE(cap.dataIn, 4));

        // READ_10 & READ_12 sector 2
        ScsiReply r10 = execScsi(ram, scsi, 0, 0, new byte[] { 0x28, 0, 0, 0, 0, 2, 0, 0, 1, 0 }, null, 2048);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, r10.scsiStatus);
        assertArrayEquals(sig1, Arrays.copyOf(r10.dataIn, sig1.length));

        ScsiReply r12 = execScsi(
            ram,
            scsi,
            0,
            0,
            new byte[] { (byte) 0xA8, 0, 0, 0, 0, 2, 0, 0, 0, 1, 0, 0 },
            null,
            2048);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, r12.scsiStatus);
        assertArrayEquals(sig1, Arrays.copyOf(r12.dataIn, sig1.length));

        // READ_TOC formats 0 (LBA & MSF), 1 (Multi-session), 2 (Raw TOC)
        ScsiReply toc0 = execScsi(ram, scsi, 0, 0, new byte[] { 0x43, 0x00, 0x00, 0, 0, 0, 0, 0, 20, 0 }, null, 20);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, toc0.scsiStatus);
        assertEquals(1, toc0.dataIn[2] & 0xFF); // first track
        assertEquals(8, readU32BE(toc0.dataIn, 16)); // lead-out LBA = 8

        ScsiReply toc0Msf = execScsi(ram, scsi, 0, 0, new byte[] { 0x43, 0x02, 0x00, 0, 0, 0, 0, 0, 20, 0 }, null, 20);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, toc0Msf.scsiStatus);
        assertEquals(2, toc0Msf.dataIn[10] & 0xFF); // Track 1 MSF = 00:02:00

        ScsiReply toc1 = execScsi(ram, scsi, 0, 0, new byte[] { 0x43, 0x00, 0x01, 0, 0, 0, 0, 0, 12, 0 }, null, 12);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, toc1.scsiStatus);
        assertEquals(1, toc1.dataIn[2] & 0xFF);

        ScsiReply toc2 = execScsi(ram, scsi, 0, 0, new byte[] { 0x43, 0x00, 0x02, 0, 0, 0, 0, 0, 48, 0 }, null, 48);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, toc2.scsiStatus);
        assertEquals(0xA0, toc2.dataIn[7] & 0xFF);

        // GET_CONFIGURATION -> CD-ROM profile (0x0008)
        ScsiReply gcfg = execScsi(ram, scsi, 0, 0, new byte[] { 0x46, 0, 0, 0, 0, 0, 0, 0, 96, 0 }, null, 96);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, gcfg.scsiStatus);
        assertEquals(0x0008, readU16BE(gcfg.dataIn, 6));

        // MODE_SENSE_6 & MODE_SENSE_10 (page 0x2A CD capabilities + WP=0x80)
        ScsiReply ms6 = execScsi(ram, scsi, 0, 0, new byte[] { 0x1A, 0x08, 0x2A, 0, 64, 0 }, null, 64);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, ms6.scsiStatus);
        assertEquals(0x80, ms6.dataIn[2] & 0x80); // WP bit set
        assertEquals(0x2A, ms6.dataIn[4] & 0x3F);

        ScsiReply ms10 = execScsi(ram, scsi, 0, 0, new byte[] { 0x5A, 0x08, 0x2A, 0, 0, 0, 0, 0, 64, 0 }, null, 64);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, ms10.scsiStatus);
        assertEquals(0x80, ms10.dataIn[3] & 0x80);
        assertEquals(0x2A, ms10.dataIn[8] & 0x3F);

        // PREVENT_ALLOW_MEDIUM_REMOVAL
        ScsiReply pamr = execScsi(ram, scsi, 0, 0, new byte[] { 0x1E, 0, 0, 0, 0x01, 0 }, null, 0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, pamr.scsiStatus);
        assertTrue(
            scsi.getTarget(0)
                .isPreventRemoval());

        // Write to read-only optical disc -> DATA_PROTECT / WRITE_PROTECTED (0x07/0x27/0x00)
        ScsiReply wOpt = execScsi(ram, scsi, 0, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 1, 0 }, new byte[2048], 0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_CHECK_CONDITION, wOpt.scsiStatus);
        assertSense(wOpt, 0x07, 0x27, 0x00);

        // Guest eject: START_STOP_UNIT (0x1B) with LoEj=1, Start=0 -> triggers callback & queue!
        final List<Integer> ejectedTargets = new ArrayList<Integer>();
        scsi.setGuestEjectListener(new VirtioScsiDevice.GuestEjectListener() {

            @Override
            public void onGuestEjectRequested(int target) {
                ejectedTargets.add(Integer.valueOf(target));
            }
        });
        ScsiReply ssu = execScsi(ram, scsi, 0, 0, new byte[] { 0x1B, 0, 0, 0, 0x02, 0 }, null, 0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, ssu.scsiStatus);
        assertEquals(Collections.singletonList(Integer.valueOf(0)), ejectedTargets);
        assertEquals(Collections.singletonList(Integer.valueOf(0)), scsi.drainPendingGuestEjects());
    }

    // -------------------------------------------------------------------------
    // 3. Floppy SBC CDB Suite, SYNCHRONIZE_CACHE Flush & Live Hot-Swap
    // -------------------------------------------------------------------------

    @Test
    public void testFloppyReadWriteSyncCacheAndLiveHotSwap() throws Exception {
        RamMemory ram = new RamMemory(RAM_BASE, 4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioScsiDevice scsi = new VirtioScsiDevice(ram, plic);
        initAllQueues(ram, scsi);
        postEventBuffers(ram, scsi, 8);

        // Attach writable OC Floppy #1 on target 8
        SimpleMemOcFs fs1 = new SimpleMemOcFs(512L * 1024L, false);
        fs1.putFile("alpha.txt", "FLOPPY_ONE_DATA".getBytes(StandardCharsets.UTF_8));
        OcFloppyBlockBackend fl1 = new OcFloppyBlockBackend(fs1, "FLOPPY1", false);
        scsi.attachTarget(8, VirtioScsiDevice.TargetKind.FLOPPY, fl1, "OC Floppy Drive ", "FLOPPY1", false);

        // INQUIRY -> TYPE_DISK (0x00), RMB=1 (0x80)
        ScsiReply inq = execScsi(ram, scsi, 8, 0, new byte[] { 0x12, 0, 0, 0, 36, 0 }, null, 36);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, inq.scsiStatus);
        assertEquals(0x00, inq.dataIn[0] & 0x1F);
        assertEquals(0x80, inq.dataIn[1] & 0x80);

        // READ_CAPACITY_10 & READ_CAPACITY_16
        long expectedSectors1 = fl1.getSizeBytes() / 512L;
        ScsiReply cap10 = execScsi(ram, scsi, 8, 0, new byte[] { 0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, null, 8);
        assertEquals(expectedSectors1 - 1L, readU32BE(cap10.dataIn, 0) & 0xFFFF_FFFFL);
        assertEquals(512, readU32BE(cap10.dataIn, 4));

        ScsiReply cap16 = execScsi(
            ram,
            scsi,
            8,
            0,
            new byte[] { (byte) 0x9E, 0x10, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 32, 0, 0 },
            null,
            32);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, cap16.scsiStatus);
        assertEquals(expectedSectors1 - 1L, readU64BE(cap16.dataIn, 0));
        assertEquals(512, readU32BE(cap16.dataIn, 8));

        // READ_10 & WRITE_10 + READ_16 & WRITE_16 on last scratch sector + SYNCHRONIZE_CACHE_10
        int lastLba = (int) (expectedSectors1 - 1L);
        byte[] pattern10 = new byte[512];
        Arrays.fill(pattern10, (byte) 0x5A);
        ScsiReply w10 = execScsi(
            ram,
            scsi,
            8,
            0,
            new byte[] { 0x2A, 0, (byte) (lastLba >>> 24), (byte) (lastLba >>> 16), (byte) (lastLba >>> 8),
                (byte) lastLba, 0, 0, 1, 0 },
            pattern10,
            0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, w10.scsiStatus);
        assertTrue("Floppy backend must be marked dirty after WRITE_10", fl1.isDirty());

        ScsiReply r16 = execScsi(
            ram,
            scsi,
            8,
            0,
            new byte[] { (byte) 0x88, 0, 0, 0, 0, 0, (byte) (lastLba >>> 24), (byte) (lastLba >>> 16),
                (byte) (lastLba >>> 8), (byte) lastLba, 0, 0, 0, 1, 0, 0 },
            null,
            512);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, r16.scsiStatus);
        assertArrayEquals(pattern10, r16.dataIn);

        // WRITE_16
        byte[] pattern16 = new byte[512];
        Arrays.fill(pattern16, (byte) 0xA5);
        ScsiReply w16 = execScsi(
            ram,
            scsi,
            8,
            0,
            new byte[] { (byte) 0x8A, 0, 0, 0, 0, 0, (byte) (lastLba >>> 24), (byte) (lastLba >>> 16),
                (byte) (lastLba >>> 8), (byte) lastLba, 0, 0, 0, 1, 0, 0 },
            pattern16,
            0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, w16.scsiStatus);

        // SYNCHRONIZE_CACHE_10 flushes dirty OcFloppyBlockBackend cleanly
        ScsiReply syncCmd = execScsi(ram, scsi, 8, 0, new byte[] { 0x35, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, null, 0);
        assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, syncCmd.scsiStatus);
        assertFalse("SYNCHRONIZE_CACHE_10 must clear dirty flag after flush", fl1.isDirty());

        // Live swap to RO Floppy #2 -> latches UNIT_ATTENTION + PARAM_CHANGE (ASC=0x2A, ASCQ=0x09)
        SimpleMemOcFs fs2 = new SimpleMemOcFs(512L * 1024L, true);
        fs2.putFile("beta.txt", "FLOPPY_TWO_RO".getBytes(StandardCharsets.UTF_8));
        OcFloppyBlockBackend fl2 = new OcFloppyBlockBackend(fs2, "FLOPPY2", true);
        int evBefore = ram.read16(Q1_USED + 2L) & 0xFFFF;
        VirtioBlockDevice.BlockBackend old = scsi.replaceMedia(8, fl2, "FLOPPY2");
        assertEquals(fl1, old);
        old.close();

        List<int[]> evs = readUsedEvents(ram, evBefore);
        assertEquals(1, evs.size());
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_T_PARAM_CHANGE, evs.get(0)[0]);
        assertEquals(8, evs.get(0)[1]);
        assertEquals(0x2A, evs.get(0)[3] & 0xFF);
        assertEquals(0x09, (evs.get(0)[3] >>> 8) & 0xFF);

        // UNIT_ATTENTION delivered, then RO floppy rejects WRITE_10 with WRITE_PROTECTED
        ScsiReply ua = execScsi(ram, scsi, 8, 0, new byte[] { 0x00, 0, 0, 0, 0, 0 }, null, 0);
        assertSense(ua, 0x06, 0x28, 0x00);

        ScsiReply ms6 = execScsi(ram, scsi, 8, 0, new byte[] { 0x1A, 0x08, 0x3F, 0, 64, 0 }, null, 64);
        assertEquals(0x80, ms6.dataIn[2] & 0x80); // WP=1 for RO floppy

        ScsiReply wp = execScsi(ram, scsi, 8, 0, new byte[] { 0x2A, 0, 0, 0, 0, 0, 0, 0, 1, 0 }, new byte[512], 0);
        assertSense(wp, 0x07, 0x27, 0x00);
        fl2.close();
    }

    // -------------------------------------------------------------------------
    // 4. Bounds Safety, 64-Bit Overflow Protection & Invalid CDB Handling
    // -------------------------------------------------------------------------

    @Test
    public void testBoundsValidation64BitOverflowAndUnsupportedCdbs() throws Exception {
        RamMemory ram = new RamMemory(RAM_BASE, 4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioScsiDevice scsi = new VirtioScsiDevice(ram, plic);
        initAllQueues(ram, scsi);

        // 16-sector disk on target 16
        scsi.attachTarget(
            16,
            VirtioScsiDevice.TargetKind.HDD,
            new VirtioBlockDevice.MemoryBlockBackend(16 * 512, false),
            null,
            "hdd16",
            false);

        // Out-of-range LBA in READ_10 (LBA = 16)
        ScsiReply oob1 = execScsi(ram, scsi, 16, 0, new byte[] { 0x28, 0, 0, 0, 0, 16, 0, 0, 1, 0 }, null, 512);
        assertSense(oob1, 0x05, 0x21, 0x00);

        // Unsigned 32-bit LBA = 0xFFFFFFFF + blocks = 2 (would wrap signed int32 to +1!)
        ScsiReply wrap32 = execScsi(
            ram,
            scsi,
            16,
            0,
            new byte[] { 0x28, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0, 0, 2, 0 },
            null,
            1024);
        assertSense(wrap32, 0x05, 0x21, 0x00);

        // 64-bit READ_16 LBA = 0x7FFF_FFFF_FFFF_FFFF (Long.MAX_VALUE) + blocks = 4 -> no long overflow!
        ScsiReply wrap64 = execScsi(
            ram,
            scsi,
            16,
            0,
            new byte[] { (byte) 0x88, 0, 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
                (byte) 0xFF, (byte) 0xFF, 0, 0, 0, 4, 0, 0 },
            null,
            2048);
        assertSense(wrap64, 0x05, 0x21, 0x00);

        // 64-bit READ_16 negative/high-bit LBA = 0xFFFF_FFFF_FFFF_FFFE -> LBA_OUT_OF_RANGE
        ScsiReply neg64 = execScsi(
            ram,
            scsi,
            16,
            0,
            new byte[] { (byte) 0x88, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
                (byte) 0xFF, (byte) 0xFE, 0, 0, 0, 1, 0, 0 },
            null,
            512);
        assertSense(neg64, 0x05, 0x21, 0x00);

        // Buffer smaller than transfer length -> VIRTIO_SCSI_S_OVERRUN
        ScsiReply overrun = execScsi(ram, scsi, 16, 0, new byte[] { 0x28, 0, 0, 0, 0, 0, 0, 0, 4, 0 }, null, 512);
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_S_OVERRUN, overrun.virtioResponse);

        // Unsupported CDB opcode -> ILLEGAL_REQUEST / INVALID_COMMAND_OPERATION_CODE (0x05/0x20/0x00)
        ScsiReply badOp = execScsi(ram, scsi, 16, 0, new byte[] { (byte) 0xFE, 0, 0, 0, 0, 0 }, null, 0);
        assertSense(badOp, 0x05, 0x20, 0x00);

        // Unsupported LUN 1 -> ILLEGAL_REQUEST / LOGICAL_UNIT_NOT_SUPPORTED (0x05/0x25/0x00)
        ScsiReply badLun = execScsi(ram, scsi, 16, 1, new byte[] { 0x00, 0, 0, 0, 0, 0 }, null, 0);
        assertSense(badLun, 0x05, 0x25, 0x00);
    }

    // -------------------------------------------------------------------------
    // 5. Dynamic HDD Hot-Add / Hot-Remove, DTB, UEFI El Torito & Snapshot Compat
    // -------------------------------------------------------------------------

    @Test
    public void testDynamicHddHotplugEventsDtbAndSnapshotRoundTrip() throws Exception {
        RamMemory ram = new RamMemory(RAM_BASE, 4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioScsiDevice scsi = new VirtioScsiDevice(ram, plic);
        initAllQueues(ram, scsi);
        postEventBuffers(ram, scsi, 8);

        // Hot-add HDD on target 16 -> emits TRANSPORT_RESET (RESCAN=1)
        int evBefore = ram.read16(Q1_USED + 2L) & 0xFFFF;
        scsi.attachTarget(
            16,
            VirtioScsiDevice.TargetKind.HDD,
            new VirtioBlockDevice.MemoryBlockBackend(64 * 512, false),
            null,
            "hot-hdd",
            true);
        List<int[]> addEvs = readUsedEvents(ram, evBefore);
        assertEquals(1, addEvs.size());
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_T_TRANSPORT_RESET, addEvs.get(0)[0]);
        assertEquals(16, addEvs.get(0)[1]);
        assertEquals(0, addEvs.get(0)[2]);
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_EVT_RESET_RESCAN, addEvs.get(0)[3]);

        // Hot-remove HDD on target 16 -> emits TRANSPORT_RESET (REMOVED=2)
        evBefore = ram.read16(Q1_USED + 2L) & 0xFFFF;
        assertNotNull(scsi.detachTarget(16, true));
        List<int[]> remEvs = readUsedEvents(ram, evBefore);
        assertEquals(1, remEvs.size());
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_T_TRANSPORT_RESET, remEvs.get(0)[0]);
        assertEquals(16, remEvs.get(0)[1]);
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_EVT_RESET_REMOVED, remEvs.get(0)[3]);

        // DTB advertisement
        byte[] dtbWithScsi = DeviceTreeBuilder.build(
            RAM_BASE,
            64L * 1024L * 1024L,
            0L,
            0L,
            null,
            1,
            false,
            true,
            0L,
            0,
            0,
            false,
            false,
            false,
            false,
            true);
        String dtbText = new String(dtbWithScsi, StandardCharsets.ISO_8859_1);
        assertTrue("Expected virtio_mmio@10010000 in DTB", dtbText.contains("virtio_mmio@10010000"));
        assertTrue("Expected virtio_mmio@10001000 in DTB", dtbText.contains("virtio_mmio@10001000"));

        byte[] dtbNoScsi = DeviceTreeBuilder.build(RAM_BASE, 64L * 1024L * 1024L, 0L, 0L, null, 1, false);
        assertFalse(new String(dtbNoScsi, StandardCharsets.ISO_8859_1).contains("virtio_mmio@10010000"));

        // Save/Load NBT round-trip on VirtioScsiDevice
        NBTTagCompound saved = new NBTTagCompound();
        scsi.save(saved);
        VirtioScsiDevice restored = new VirtioScsiDevice(ram, plic);
        restored.load(saved);
        assertTrue(restored.isDriverReady());

        // VmSnapshotStore v0.13 compatibility: metadata without "virtioScsi" loads cleanly
        File snapFile = new File(tempDir, "compat_v013.ocsnap");
        NBTTagCompound v013Meta = new NBTTagCompound();
        v013Meta.setBoolean("initialized", true);
        v013Meta.setBoolean("linuxMode", true);
        String snapId = VmSnapshotStore.newSnapshotId();
        VmSnapshotStore.writeSnapshot(snapFile, snapId, ram, v013Meta, null, null);
        VmSnapshotStore.RestoreResult r = VmSnapshotStore.readSnapshot(
            snapFile,
            snapId,
            ram.getSizeBytes(),
            ram.getBaseAddress(),
            new VmSnapshotStore.RestoreCallbacks() {

                @Override
                public VmSnapshotStore.PrepareStatus prepareFromMetadata(NBTTagCompound metadata,
                    List<VmSnapshotStore.BlockSlotMeta> slots, StringBuilder rejectReasonOut) {
                    assertFalse("v0.13 snapshot must not contain virtioScsi", metadata.hasKey("virtioScsi"));
                    return VmSnapshotStore.PrepareStatus.PROCEED;
                }

                @Override
                public RamMemory getTargetRam() {
                    return ram;
                }

                @Override
                public FramebufferDevice getOrCreateFramebuffer() {
                    return null;
                }

                @Override
                public void attachInlineBlockImage(int slotIndex, byte[] imageBytes) {}
            });
        assertEquals(VmSnapshotStore.RestoreStatus.RESTORED, r.status);
    }

    @Test
    public void testRiscVArchitectureLiveDiskDriveHotSwapAndDynamicExternalHdd() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            File worldSave = new File(tempDir, "world");
            File ocDir = new File(worldSave, "opencomputers");
            File bootHddDir = new File(ocDir, "hdd-boot-0001");
            File extHddDir = new File(ocDir, "hdd-ext-0002");
            assertTrue(bootHddDir.mkdirs());
            assertTrue(extHddDir.mkdirs());

            LiveScsiArchEnv env = new LiveScsiArchEnv();
            env.addHostFs("fs-kernel", buildUartSpinKernelFs(), 256L * 1024L, true, "kboot");
            env.addHostBackedHdd("hdd-boot-0001", bootHddDir, 4L * 1024L * 1024L, "boot-hdd");
            env.addDiskDrive("dd-0");

            RiscVArchitecture arch = env.createArch(16 * 1024 * 1024);
            assertTrue(arch.initialize());
            try {
                // Boot into Linux mode
                ExecutionResult lastRes = null;
                for (int i = 0; i < 30 && !arch.isLinuxMode(); i++) {
                    lastRes = arch.runThreaded(false);
                    while (lastRes instanceof ExecutionResult.SynchronizedCall) {
                        arch.runSynchronized();
                        lastRes = arch.runThreaded(true);
                    }
                    if (lastRes instanceof ExecutionResult.Error) {
                        break;
                    }
                }
                assertTrue(
                    "Expected Linux mode active, lastRes="
                        + (lastRes instanceof ExecutionResult.Error ? ((ExecutionResult.Error) lastRes).message
                            : String.valueOf(lastRes)),
                    arch.isLinuxMode());
                assertEquals("Boot HDD must be on VirtIO-Blk slot 0 (/dev/vda)", 1, arch.getVirtioBlockCount());
                VirtioScsiDevice scsi = arch.getVirtioScsi();
                assertNotNull("Expected VirtioScsiDevice attached", scsi);
                VirtioScsiDevice.TargetState ddTarget = scsi.getTarget(VirtioScsiDevice.FLOPPY_TARGET_START);
                assertNotNull("Empty OC disk_drive must still register SCSI target 8", ddTarget);
                assertFalse("Empty disk_drive target must initially have no media", ddTarget.hasMedia());

                // 1. Live insert writable OC floppy #1 into disk_drive dd-0
                SimpleMemOcFs flop1 = new SimpleMemOcFs(512L * 1024L, false);
                flop1.putFile("a.txt", "DISK1".getBytes(StandardCharsets.UTF_8));
                env.insertIntoDiskDrive("dd-0", "fs-flop-1", flop1, "FLOP1");
                arch.syncScsiStorageOnServerThread(true);

                assertTrue("SCSI target 8 must now have floppy media", ddTarget.hasMedia());
                assertTrue(ddTarget.getBackend() instanceof OcFloppyBlockBackend);
                assertEquals(VirtioScsiDevice.ASC_MEDIUM_MAY_HAVE_CHANGED, ddTarget.getUnitAttentionAsc());

                // 2. Live swap to floppy #2 in disk_drive dd-0
                SimpleMemOcFs flop2 = new SimpleMemOcFs(512L * 1024L, false);
                flop2.putFile("b.txt", "DISK2".getBytes(StandardCharsets.UTF_8));
                env.ejectDiskDrive("dd-0");
                env.insertIntoDiskDrive("dd-0", "fs-flop-2", flop2, "FLOP2");
                arch.syncScsiStorageOnServerThread(true);
                assertTrue("SCSI target 8 must have swapped floppy #2", ddTarget.hasMedia());
                assertEquals("FLOP2", ddTarget.getLabel());

                // 3. Guest eject via START_STOP_UNIT -> drains safely on server thread & calls disk_drive.eject()
                assertEquals(0, env.diskDriveEjectCount);
                // Queue eject through VirtioScsiDevice
                initAllQueues(
                    arch.getCpu()
                        .getRam(),
                    scsi);
                ScsiReply ej = execScsi(
                    arch.getCpu()
                        .getRam(),
                    scsi,
                    VirtioScsiDevice.FLOPPY_TARGET_START,
                    0,
                    new byte[] { 0x1B, 0, 0, 0, 0x02, 0 },
                    null,
                    0);
                // First command after swap returns UNIT_ATTENTION, retry START_STOP_UNIT
                if (ej.scsiStatus == VirtioScsiDevice.SCSI_STATUS_CHECK_CONDITION) {
                    ej = execScsi(
                        arch.getCpu()
                            .getRam(),
                        scsi,
                        VirtioScsiDevice.FLOPPY_TARGET_START,
                        0,
                        new byte[] { 0x1B, 0, 0, 0, 0x02, 0 },
                        null,
                        0);
                }
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, ej.scsiStatus);
                arch.syncScsiStorageOnServerThread(true);
                assertEquals(
                    "Guest START_STOP_UNIT must invoke disk_drive.eject() on server thread",
                    1,
                    env.diskDriveEjectCount);
                assertFalse("SCSI target 8 must be empty after guest eject", ddTarget.hasMedia());

                // 4. Live dynamic hot-add external HDD -> attaches to SCSI target 16 without shifting /dev/vda!
                env.addHostBackedHdd("hdd-ext-0002", extHddDir, 4L * 1024L * 1024L, "ext-hdd");
                env.pushSignal("component_added", "hdd-ext-0002", "filesystem");
                arch.syncScsiStorageOnServerThread(true);
                assertEquals("Boot VirtIO-Blk count must remain unchanged at 1", 1, arch.getVirtioBlockCount());
                VirtioScsiDevice.TargetState extTarget = scsi.getTarget(VirtioScsiDevice.HDD_TARGET_START);
                assertNotNull("Hot-added external HDD must attach on SCSI target 16", extTarget);
                assertEquals(VirtioScsiDevice.TargetKind.HDD, extTarget.kind);
                assertTrue(extTarget.getBackend() instanceof SparseDiskBlockBackend);

                // 5. Live dynamic hot-remove external HDD -> detaches target 16!
                env.removeComponent("hdd-ext-0002", "filesystem");
                arch.syncScsiStorageOnServerThread(true);
                assertNull(
                    "Hot-removed external HDD must detach from SCSI target 16",
                    scsi.getTarget(VirtioScsiDevice.HDD_TARGET_START));
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testStandaloneFloppyEjectNoLeakNoDoubleAttachAndScsiOnlyAutosaveGuard() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            File floppyDir = new File(tempDir, "floppy-with-diskimg");
            assertTrue(floppyDir.mkdirs());
            File hotFloppyDir = new File(tempDir, "hot-floppy-with-diskimg");
            assertTrue(hotFloppyDir.mkdirs());
            Files.write(new File(hotFloppyDir, "disk.img").toPath(), new byte[1024]);

            // SCSI-only VM: NO boot VirtIO-Blk HDDs (only read-only kernel FS + standalone host-backed writable floppy)
            LiveScsiArchEnv env = new LiveScsiArchEnv();
            env.addHostFs("fs-kernel", buildUartSpinKernelFs(), 256L * 1024L, true, "kboot");
            env.addHostBackedHdd("fs-standalone-flop", floppyDir, 512L * 1024L, "CASEFLOP");

            RiscVArchitecture arch = env.createArch(16 * 1024 * 1024);
            assertTrue(arch.initialize());
            try {
                for (int i = 0; i < 30 && !arch.isLinuxMode(); i++) {
                    ExecutionResult res = arch.runThreaded(false);
                    while (res instanceof ExecutionResult.SynchronizedCall) {
                        arch.runSynchronized();
                        res = arch.runThreaded(true);
                    }
                }
                assertTrue(arch.isLinuxMode());
                assertEquals("SCSI-only VM must have 0 VirtIO-Blk disks", 0, arch.getVirtioBlockCount());
                VirtioScsiDevice scsi = arch.getVirtioScsi();
                assertNotNull(scsi);

                // Find the standalone writable floppy target on 8..15
                int flopTarget = -1;
                for (int t = VirtioScsiDevice.FLOPPY_TARGET_START; t <= VirtioScsiDevice.FLOPPY_TARGET_END; t++) {
                    VirtioScsiDevice.TargetState ts = scsi.getTarget(t);
                    if (ts != null && "CASEFLOP".equals(ts.getLabel())) {
                        flopTarget = t;
                        break;
                    }
                }
                assertTrue("Expected standalone writable floppy on SCSI 8..15", flopTarget >= 8);

                // Regression #3a: hot-inserted writable floppy containing /disk.img (>= 512 B) attaches ONLY as a
                // floppy on 8..15 and must NEVER be double-attached as an HDD on targets 16..23!
                Files.write(new File(floppyDir, "disk.img").toPath(), new byte[1024]);
                env.addHostBackedHdd("fs-hot-flop", hotFloppyDir, 512L * 1024L, "HOTFLOP");
                env.pushSignal("component_added", "fs-hot-flop", "filesystem");
                arch.syncScsiStorageOnServerThread(true);
                for (int t = VirtioScsiDevice.HDD_TARGET_START; t <= VirtioScsiDevice.HDD_TARGET_END; t++) {
                    assertNull("Mounted floppy must never double-attach on HDD target " + t, scsi.getTarget(t));
                }

                // Regression #3b: steady-state 5-tick sync must perform ZERO getLabel() calls!
                int labelsBefore = env.getLabelInvokeCount;
                arch.syncScsiStorageOnServerThread(true);
                arch.syncScsiStorageOnServerThread(true);
                assertEquals(
                    "Steady-state SCSI sync must not churn getLabel() on already-mounted filesystems",
                    labelsBefore,
                    env.getLabelInvokeCount);

                // Regression #1: Guest START_STOP_UNIT eject on non-ejectable standalone floppy flushes & keeps target
                // intact (ZERO leaked empty slots, ZERO duplicate targets!)
                VirtioBlockDevice.BlockBackend flopBackend = scsi.getBackend(flopTarget);
                assertTrue(flopBackend instanceof OcFloppyBlockBackend);
                initAllQueues(
                    arch.getCpu()
                        .getRam(),
                    scsi);
                // Dirty the floppy via WRITE_10 on its last sector
                long lastSector = (flopBackend.getSizeBytes() / 512L) - 1L;
                byte[] scratch = new byte[512];
                Arrays.fill(scratch, (byte) 0x3C);
                ScsiReply wr = execScsi(
                    arch.getCpu()
                        .getRam(),
                    scsi,
                    flopTarget,
                    0,
                    new byte[] { 0x2A, 0, (byte) (lastSector >>> 24), (byte) (lastSector >>> 16),
                        (byte) (lastSector >>> 8), (byte) lastSector, 0, 0, 1, 0 },
                    scratch,
                    0);
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, wr.scsiStatus);
                assertTrue(((OcFloppyBlockBackend) flopBackend).isDirty());

                int targetsBefore = 0;
                for (int t = VirtioScsiDevice.FLOPPY_TARGET_START; t <= VirtioScsiDevice.FLOPPY_TARGET_END; t++) {
                    if (scsi.getTarget(t) != null) targetsBefore++;
                }
                ScsiReply ssu = execScsi(
                    arch.getCpu()
                        .getRam(),
                    scsi,
                    flopTarget,
                    0,
                    new byte[] { 0x1B, 0, 0, 0, 0x02, 0 },
                    null,
                    0);
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, ssu.scsiStatus);
                arch.syncScsiStorageOnServerThread(true);
                arch.syncScsiStorageOnServerThread(true);

                assertFalse(
                    "Guest eject on standalone floppy must flush dirty writes",
                    ((OcFloppyBlockBackend) flopBackend).isDirty());
                assertTrue(
                    "Standalone floppy must stay bound on original target " + flopTarget,
                    scsi.getTarget(flopTarget) != null && scsi.getTarget(flopTarget)
                        .hasMedia());
                int targetsAfter = 0;
                for (int t = VirtioScsiDevice.FLOPPY_TARGET_START; t <= VirtioScsiDevice.FLOPPY_TARGET_END; t++) {
                    if (scsi.getTarget(t) != null) targetsAfter++;
                }
                assertEquals(
                    "Standalone floppy eject must NOT leak targets or duplicate devices",
                    targetsBefore,
                    targetsAfter);

                // Regression #2: Routine autosave on SCSI-only small-RAM Linux VM MUST set coldBootOnReload=true
                // (never write broken inline NBT omitting virtioScsi!)
                NBTTagCompound autosaveNbt = new NBTTagCompound();
                arch.save(autosaveNbt);
                NBTTagCompound root = autosaveNbt.getCompoundTag("ocRiscV");
                assertTrue(
                    "SCSI-only Linux autosave must set coldBootOnReload instead of writing partial inline NBT",
                    root.getBoolean("coldBootOnReload"));
                assertFalse(root.getBoolean("linuxMode"));
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    // -------------------------------------------------------------------------
    // 6. Guarded Live Alpine 3.25 (.svhd) End-to-End Verification:
    // /dev/sr0 ISO mount + /dev/sda VFAT floppy mount & live hot-swap
    // + /dev/sdb live HDD hot-add + 100.0000% TCG JIT (0 fallback steps)!
    // -------------------------------------------------------------------------

    @Test
    public void testGuardedLiveAlpineLinuxScsiCdromFloppyHotSwapAndDynamicHdd() throws Exception {
        Assume.assumeTrue("Real Alpine .svhd image not present", REAL_ALPINE_SVHD.isFile());
        Assume.assumeTrue("Native RV64GC accelerator not available", NativeLoader.isAvailable());

        File tmpSvhd = Files.createTempFile("ocriscv_scsi_live_", ".svhd")
            .toFile();
        File tmpIso = Files.createTempFile("ocriscv_scsi_test_", ".iso")
            .toFile();
        File tmpIso2 = Files.createTempFile("ocriscv_scsi_test2_", ".iso")
            .toFile();
        SparseDiskBlockBackend hddBackend = null;
        VirtioBlockDevice.FileBlockBackend isoBackend = null;
        VirtioBlockDevice.FileBlockBackend isoBackend2 = null;
        OcFloppyBlockBackend floppy1 = null;
        OcFloppyBlockBackend floppy2 = null;
        NativeExecutionSession nativeSession = null;

        try {
            // NEVER mutate original .svhd! Always work on a /tmp copy and delete in finally.
            Files.copy(REAL_ALPINE_SVHD.toPath(), tmpSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
            hddBackend = new SparseDiskBlockBackend(tmpSvhd, 4L * 1024L * 1024L * 1024L, false);

            // Build two valid minimal ISO 9660 images to verify /dev/sr0 mount & live optical disc swap!
            byte[] isoBytes = buildMinimalIso9660("OC_SCSI_CD", "HELLO.TXT", "SCSI_CDROM_ISO_OK_77\n");
            try (FileOutputStream fos = new FileOutputStream(tmpIso)) {
                fos.write(isoBytes);
            }
            isoBackend = new VirtioBlockDevice.FileBlockBackend(tmpIso, true);

            byte[] isoBytes2 = buildMinimalIso9660("OC_SCSI_CD2", "DISC2.TXT", "SCSI_CDROM_ISO2_SWAPPED_OK\n");
            try (FileOutputStream fos = new FileOutputStream(tmpIso2)) {
                fos.write(isoBytes2);
            }
            isoBackend2 = new VirtioBlockDevice.FileBlockBackend(tmpIso2, true);

            // Build two distinct OC floppies for live hot-swap on SCSI target 8 (/dev/sda)
            SimpleMemOcFs ocFs1 = new SimpleMemOcFs(512L * 1024L, false);
            ocFs1.putFile("floppy1.txt", "FLOPPY_ONE_VFAT_OK\n".getBytes(StandardCharsets.UTF_8));
            floppy1 = new OcFloppyBlockBackend(ocFs1, "FLOPPY1", false);

            SimpleMemOcFs ocFs2 = new SimpleMemOcFs(512L * 1024L, false);
            ocFs2.putFile("floppy2.txt", "FLOPPY_TWO_SWAPPED_OK\n".getBytes(StandardCharsets.UTF_8));
            floppy2 = new OcFloppyBlockBackend(ocFs2, "FLOPPY2", false);

            // Dynamic hot-add HDD image (2 MiB with recognizable sector-0 signature)
            byte[] hotHddBytes = new byte[2 * 1024 * 1024];
            byte[] hotSig = "HOTPLUG_HDD_TARGET16_OK\n".getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(hotSig, 0, hotHddBytes, 0, hotSig.length);
            VirtioBlockDevice.MemoryBlockBackend hotHddBackend = new VirtioBlockDevice.MemoryBlockBackend(
                hotHddBytes,
                false);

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

            vscsi.attachTarget(
                0,
                VirtioScsiDevice.TargetKind.OPTICAL,
                isoBackend,
                "Optical CD-ROM  ",
                "test.iso",
                false);
            vscsi.attachTarget(8, VirtioScsiDevice.TargetKind.FLOPPY, floppy1, "OC Floppy Drive ", "FLOPPY1", false);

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
                UefiFirmware.DriveDescriptor.scsi(0, isoBackend, true, false, "test.iso"),
                new UefiFirmware.DriveDescriptor(0, hddBackend, false, false, "Alpine-HDD"),
                UefiFirmware.DriveDescriptor.scsi(8, floppy1, false, true, "FLOPPY1"));
            UefiFirmware.BootCandidate candidate = UefiFirmware.findBootableEfi(drives);
            assertNotNull("Expected UEFI BOOTRISCV64.EFI on Alpine .svhd HDD", candidate);
            assertFalse("UEFI must skip non-bootable ISO and boot Alpine HDD", candidate.drive.scsi);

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
            boolean sentPhase1 = false;
            boolean swappedFloppy = false;
            boolean sentPhase2 = false;
            boolean hotAddedHdd = false;
            boolean sentPhase3 = false;
            boolean hotRemovedHdd = false;
            boolean sentPhase4 = false;
            boolean allDone = false;

            while (System.nanoTime() < deadline) {
                NativeExecutionSession.SliceResult sr = nativeSession
                    .runBatch(cpu, bus, clint, plic, syscon, 5_000_000, 16L);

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

                // Phase 1: Mount /dev/sr0 (ISO 9660) + /dev/sda (VFAT floppy #1) + write & sync
                if (fw.isBootServicesExited() && !sentPhase1
                    && (serialLog.indexOf("/ #") >= 0 || serialLog.indexOf("can't access tty") >= 0)) {
                    pushString(
                        uart,
                        "mount -t proc proc /proc 2>/dev/null; mount -t sysfs sys /sys 2>/dev/null; "
                            + "mount -t devtmpfs dev /dev 2>/dev/null; mount -t tmpfs tmpfs /tmp 2>/dev/null; "
                            + "modprobe virtio_scsi; modprobe sr_mod; modprobe isofs; modprobe vfat; "
                            + "modprobe nls_cp437; modprobe nls_utf8; "
                            + "i=0; while [ ! -b /dev/sr0 ] && [ $i -lt 20 ]; do sleep 0.1; i=$((i+1)); done; "
                            + "mkdir -p /tmp/cd /tmp/fp && "
                            + "mount -t iso9660 -o ro /dev/sr0 /tmp/cd && cat /tmp/cd/hello.txt && umount /tmp/cd && "
                            + "mount -t vfat /dev/sda /tmp/fp && cat /tmp/fp/floppy1.txt && "
                            + "echo SYNC_BACK_OK > /tmp/fp/written.txt && sync && umount /tmp/fp && "
                            + "echo PHASE1_\"\"COMPLETE\n");
                    sentPhase1 = true;
                }

                // Phase 2: Live hot-swap BOTH optical disc on target 0 AND OC floppy on target 8 (NO REBOOT!)
                if (sentPhase1 && !swappedFloppy && serialLog.indexOf("PHASE1_COMPLETE") >= 0) {
                    VirtioBlockDevice.BlockBackend prevCd = vscsi.replaceMedia(0, isoBackend2, "test2.iso");
                    if (prevCd != null) {
                        prevCd.close();
                    }
                    isoBackend = null;
                    VirtioBlockDevice.BlockBackend prev = vscsi.replaceMedia(8, floppy2, "FLOPPY2");
                    if (prev != null) {
                        prev.close();
                    }
                    floppy1 = null;
                    plic.updateCsrs(cpu.getCsrs());
                    swappedFloppy = true;
                }
                if (swappedFloppy && !sentPhase2) {
                    pushString(
                        uart,
                        "sleep 0.2; mount -t iso9660 -o ro /dev/sr0 /tmp/cd && cat /tmp/cd/disc2.txt && umount /tmp/cd && "
                            + "mount -t vfat /dev/sda /tmp/fp && cat /tmp/fp/floppy2.txt && "
                            + "umount /tmp/fp && echo PHASE2_\"\"COMPLETE\n");
                    sentPhase2 = true;
                }

                // Phase 3: Dynamic hot-add external HDD on target 16 (NO REBOOT!) -> /dev/sdb appears live!
                if (sentPhase2 && !hotAddedHdd && serialLog.indexOf("PHASE2_COMPLETE") >= 0) {
                    vscsi.attachTarget(16, VirtioScsiDevice.TargetKind.HDD, hotHddBackend, null, "hot-hdd", true);
                    plic.updateCsrs(cpu.getCsrs());
                    hotAddedHdd = true;
                }
                if (hotAddedHdd && !sentPhase3) {
                    pushString(
                        uart,
                        "i=0; while [ ! -b /dev/sdb ] && [ $i -lt 30 ]; do sleep 0.1; i=$((i+1)); done; "
                            + "ls -l /dev/sr0 /dev/sda /dev/sdb && head -c 24 /dev/sdb && echo && echo PHASE3_\"\"COMPLETE\n");
                    sentPhase3 = true;
                }

                // Phase 4: Dynamic hot-remove external HDD on target 16 -> /dev/sdb disappears live!
                if (sentPhase3 && !hotRemovedHdd && serialLog.indexOf("PHASE3_COMPLETE") >= 0) {
                    vscsi.detachTarget(16, true);
                    plic.updateCsrs(cpu.getCsrs());
                    hotRemovedHdd = true;
                }
                if (hotRemovedHdd && !sentPhase4) {
                    pushString(
                        uart,
                        "i=0; while [ -b /dev/sdb ] && [ $i -lt 30 ]; do sleep 0.1; i=$((i+1)); done; "
                            + "test ! -b /dev/sdb && echo SDB_REMOVED_\"\"OK && echo ALL_SCSI_\"\"VERIFIED\n");
                    sentPhase4 = true;
                }

                if (sentPhase4 && serialLog.indexOf("ALL_SCSI_VERIFIED") >= 0) {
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
                        "Unhandled CPU trap during live Alpine VirtIO-SCSI test: " + cpu.getLastUnhandledTrap()
                            + "\nSerial tail:\n"
                            + tail(serialLog, 2000));
                } else if (sr.exitCode == NativeCpuBridge.EXIT_WFI) {
                    clint.tick(500_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                }
            }

            String log = serialLog.toString();
            assertTrue("Expected live Alpine VirtIO-SCSI test to complete:\n" + tail(serialLog, 2500), allDone);
            assertTrue(
                "Expected /dev/sr0 ISO 9660 file read:\n" + tail(serialLog, 2500),
                log.contains("SCSI_CDROM_ISO_OK_77"));
            assertTrue(
                "Expected /dev/sda VFAT floppy #1 read:\n" + tail(serialLog, 2500),
                log.contains("FLOPPY_ONE_VFAT_OK"));
            assertTrue(
                "Expected guest write synced back to OC Floppy #1 before hot-swap!",
                ocFs1.exists("written.txt"));
            assertEquals("SYNC_BACK_OK", new String(ocFs1.getFileBytes("written.txt"), StandardCharsets.UTF_8).trim());
            assertTrue(
                "Expected live hot-swapped /dev/sr0 ISO #2 read:\n" + tail(serialLog, 2500),
                log.contains("SCSI_CDROM_ISO2_SWAPPED_OK"));
            assertTrue(
                "Expected live hot-swapped /dev/sda VFAT floppy #2 read:\n" + tail(serialLog, 2500),
                log.contains("FLOPPY_TWO_SWAPPED_OK"));
            assertTrue(
                "Expected dynamic hot-added /dev/sdb HDD read:\n" + tail(serialLog, 2500),
                log.contains("HOTPLUG_HDD_TARGET16_OK"));
            assertTrue(
                "Expected dynamic hot-removed /dev/sdb to disappear live:\n" + tail(serialLog, 2500),
                log.contains("SDB_REMOVED_OK"));
            assertEquals(
                "Expected 100.0000% TCG JIT execution with zero fallback steps!",
                0L,
                nativeSession.getJitFallbackSteps());
            assertTrue("Expected significant JIT steps executed", nativeSession.getJitExecSteps() > 1_000_000L);
        } finally {
            if (floppy1 != null) {
                try {
                    floppy1.close();
                } catch (IOException ignored) {}
            }
            if (floppy2 != null) {
                try {
                    floppy2.close();
                } catch (IOException ignored) {}
            }
            if (isoBackend != null) {
                try {
                    isoBackend.close();
                } catch (IOException ignored) {}
            }
            if (isoBackend2 != null) {
                try {
                    isoBackend2.close();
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
            tmpIso.delete();
            tmpIso2.delete();
        }
    }

    // -------------------------------------------------------------------------
    // 8. Regression Tests for v0.14.2 Bugs #10, #31, #32, #34
    // -------------------------------------------------------------------------

    @Test
    public void testBuiltInLiveCdInOpticalDriveExcludedFromFloppyTargetsAtBootAndRuntime() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            LiveScsiArchEnv env = new LiveScsiArchEnv();
            env.addHostFs("fs-kernel", buildUartSpinKernelFs(), 64L * 1024L, true, "kernel");

            // Optical drive 0 starts with a built-in Live CD (RO, capacity <= 0, no ISO file!).
            SimpleMemOcFs liveCdFsBoot = new SimpleMemOcFs(0L, true);
            liveCdFsBoot.putFile("alpine-live.txt", "BUILT_IN_LIVE_CD".getBytes(StandardCharsets.UTF_8));
            StubOpticalDrive opt0 = new StubOpticalDrive(null, "fs-live-cd-boot");
            env.addOpticalDrive("opt-0", opt0);
            env.addHostFs("fs-live-cd-boot", liveCdFsBoot, 0L, true, "Alpine-RV");

            // Optical drive 1 starts empty; a built-in Live CD will be hot-inserted at runtime.
            StubOpticalDrive opt1 = new StubOpticalDrive(null, null);
            env.addOpticalDrive("opt-1", opt1);

            RiscVArchitecture arch = env.createArch(16L * 1024L * 1024L);
            assertTrue(arch.initialize());
            try {
                bootArchIntoLinux(arch, 25);
                VirtioScsiDevice scsi = arch.getVirtioScsi();
                assertNotNull(scsi);
                // Targets 0 & 1 are the two optical drives (empty SCSI media because built-in Live CDs have no ISO).
                assertNotNull(scsi.getTarget(0));
                assertNotNull(scsi.getTarget(1));
                // Targets 8..15 may only contain the standalone fs-kernel floppy ("kernel"), NEVER the built-in Live
                // CD!
                for (int t = VirtioScsiDevice.FLOPPY_TARGET_START; t <= VirtioScsiDevice.FLOPPY_TARGET_END; t++) {
                    VirtioScsiDevice.TargetState ts = scsi.getTarget(t);
                    if (ts != null) {
                        assertEquals(
                            "Only standalone fs-kernel should appear on floppy targets, not built-in Live CD",
                            "kernel",
                            ts.getLabel());
                    }
                }
                assertNull("Target 9 must remain empty (built-in Live CD excluded)", scsi.getTarget(9));

                // Runtime hot-insert of a built-in Live CD into opt-1 -> MUST still NOT appear as a floppy!
                SimpleMemOcFs liveCdFsRuntime = new SimpleMemOcFs(0L, true);
                liveCdFsRuntime.putFile("debian-live.txt", "RUNTIME_LIVE_CD".getBytes(StandardCharsets.UTF_8));
                opt1.mountedFsAddr = "fs-live-cd-runtime";
                env.addHostFs("fs-live-cd-runtime", liveCdFsRuntime, 0L, true, "Debian-RV");
                arch.syncScsiStorageOnServerThread(true);

                for (int t = VirtioScsiDevice.FLOPPY_TARGET_START; t <= VirtioScsiDevice.FLOPPY_TARGET_END; t++) {
                    VirtioScsiDevice.TargetState ts = scsi.getTarget(t);
                    if (ts != null) {
                        assertEquals(
                            "Runtime-inserted built-in Live CD must NEVER appear as fake floppy on target " + t,
                            "kernel",
                            ts.getLabel());
                    }
                }
                assertNull("Target 9 must remain empty after runtime built-in Live CD insert", scsi.getTarget(9));
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testHotSwapToIneligibleOrUnreadableMediaEjectsStaleMediaWithoutRetryChurn() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        File iso1 = new File(tempDir, "valid_disc1.iso");
        File unreadableIso = new File(tempDir, "unreadable_disc2.iso");
        try (FileOutputStream fos = new FileOutputStream(iso1)) {
            fos.write(new byte[4096]);
        }
        try (FileOutputStream fos = new FileOutputStream(unreadableIso)) {
            fos.write(new byte[4096]);
        }
        try {
            LiveScsiArchEnv env = new LiveScsiArchEnv();
            env.addHostFs("fs-kernel", buildUartSpinKernelFs(), 64L * 1024L, true, "kernel");

            // Optical drive starts with valid ISO #1
            StubOpticalDrive opt0 = new StubOpticalDrive(iso1, "fs-iso-1");
            env.addOpticalDrive("opt-0", opt0);

            // Disk drive starts with valid floppy #1
            env.addDiskDrive("dd-0");
            SimpleMemOcFs flop1 = new SimpleMemOcFs(512L * 1024L, false);
            flop1.putFile("old.txt", "STALE_FLOPPY".getBytes(StandardCharsets.UTF_8));
            env.insertIntoDiskDrive("dd-0", "fs-flop-1", flop1, "FLOP1");

            RiscVArchitecture arch = env.createArch(16L * 1024L * 1024L);
            assertTrue(arch.initialize());
            try {
                bootArchIntoLinux(arch, 25);
                VirtioScsiDevice scsi = arch.getVirtioScsi();
                assertNotNull(scsi);
                assertTrue(
                    "Expected initial ISO mounted on target 0",
                    scsi.getTarget(0)
                        .hasMedia());
                assertTrue(
                    "Expected initial floppy mounted on target 8",
                    scsi.getTarget(VirtioScsiDevice.FLOPPY_TARGET_START)
                        .hasMedia());

                // 1. Direct swap of disk_drive media from valid floppy -> ineligible 4 MiB writable HDD FS
                // within a single poll interval MUST eject stale floppy #1 and NOT retry every tick!
                SimpleMemOcFs ineligibleLargeFs = new SimpleMemOcFs(4L * 1024L * 1024L, false);
                env.components.remove("fs-flop-1");
                env.hosts.remove("fs-flop-1");
                env.insertIntoDiskDrive("dd-0", "fs-ineligible-hdd", ineligibleLargeFs, "BIG_HDD");
                arch.syncScsiStorageOnServerThread(true);
                assertFalse(
                    "Swapping disk_drive to ineligible FS must eject stale floppy media",
                    scsi.getTarget(VirtioScsiDevice.FLOPPY_TARGET_START)
                        .hasMedia());

                int labelsBefore = env.getLabelInvokeCount;
                for (int i = 0; i < 5; i++) {
                    arch.syncScsiStorageOnServerThread(true);
                }
                assertEquals(
                    "Failed/ineligible disk_drive media must not re-probe getLabel every poll",
                    labelsBefore,
                    env.getLabelInvokeCount);

                // 2. Direct swap of optical_drive from valid ISO #1 -> unreadable/broken File
                // (use a File subclass that reports isFile()==true & length()==4096 but fails RandomAccessFile open!)
                File failingIso = new File(tempDir, "nonexistent_dir/broken.iso") {

                    private static final long serialVersionUID = 1L;

                    @Override
                    public boolean isFile() {
                        return true;
                    }

                    @Override
                    public long length() {
                        return 4096L;
                    }

                    @Override
                    public long lastModified() {
                        return 123456L;
                    }
                };
                opt0.isoFile = failingIso;
                opt0.mountedFsAddr = "fs-iso-broken";
                arch.syncScsiStorageOnServerThread(true);
                assertFalse(
                    "Swapping optical_drive to unreadable ISO must eject stale ISO #1",
                    scsi.getTarget(0)
                        .hasMedia());
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testGuestStartStopUnitEjectRejectedWhileOpticalBurnerIsBurning() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        File iso1 = new File(tempDir, "burner_disc.iso");
        try (FileOutputStream fos = new FileOutputStream(iso1)) {
            fos.write(new byte[8192]);
        }
        try {
            LiveScsiArchEnv env = new LiveScsiArchEnv();
            env.addHostFs("fs-kernel", buildUartSpinKernelFs(), 64L * 1024L, true, "kernel");

            StubOpticalBurner burner = new StubOpticalBurner(iso1, "fs-burner-iso", false);
            env.addOpticalBurner("burner-0", burner);

            RiscVArchitecture arch = env.createArch(16L * 1024L * 1024L);
            assertTrue(arch.initialize());
            try {
                bootArchIntoLinux(arch, 25);
                VirtioScsiDevice scsi = arch.getVirtioScsi();
                assertNotNull(scsi);
                assertTrue(
                    "Expected ISO mounted on burner target 0",
                    scsi.getTarget(0)
                        .hasMedia());

                // Begin burn! Now guest sends START_STOP_UNIT (LoEj=1, Start=0).
                burner.burning = true;
                initAllQueues(
                    arch.getCpu()
                        .getRam(),
                    scsi);
                ScsiReply ej = execScsi(
                    arch.getCpu()
                        .getRam(),
                    scsi,
                    0,
                    0,
                    new byte[] { 0x1B, 0, 0, 0, 0x02, 0 },
                    null,
                    0);
                if (ej.scsiStatus == VirtioScsiDevice.SCSI_STATUS_CHECK_CONDITION) {
                    ej = execScsi(
                        arch.getCpu()
                            .getRam(),
                        scsi,
                        0,
                        0,
                        new byte[] { 0x1B, 0, 0, 0, 0x02, 0 },
                        null,
                        0);
                }
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, ej.scsiStatus);

                // Drain eject while burning: MUST keep burner ejectCount == 0 and keep target 0 bound cleanly!
                // Note: resolveOpticalHostIsoFile() returns null during burn, so verify specifically that
                // guest eject path did NOT invoke ejectFromGui()!
                arch.syncScsiStorageOnServerThread(true);
                assertEquals(
                    "Guest START_STOP_UNIT must NOT call burner.ejectFromGui() while burning",
                    0,
                    burner.ejectGuiCount);

                // Stop burn and verify normal guest eject works cleanly!
                burner.burning = false;
                arch.syncScsiStorageOnServerThread(true);
                assertTrue(
                    "ISO should re-mount once burn finishes",
                    scsi.getTarget(0)
                        .hasMedia());
                ScsiReply ej2 = execScsi(
                    arch.getCpu()
                        .getRam(),
                    scsi,
                    0,
                    0,
                    new byte[] { 0x1B, 0, 0, 0, 0x02, 0 },
                    null,
                    0);
                if (ej2.scsiStatus == VirtioScsiDevice.SCSI_STATUS_CHECK_CONDITION) {
                    ej2 = execScsi(
                        arch.getCpu()
                            .getRam(),
                        scsi,
                        0,
                        0,
                        new byte[] { 0x1B, 0, 0, 0, 0x02, 0 },
                        null,
                        0);
                }
                assertEquals(VirtioScsiDevice.SCSI_STATUS_GOOD, ej2.scsiStatus);
                arch.syncScsiStorageOnServerThread(true);
                assertEquals("Guest eject after burn ends must invoke ejectFromGui()", 1, burner.ejectGuiCount);
                assertFalse(
                    "Target 0 must be empty after normal guest eject",
                    scsi.getTarget(0)
                        .hasMedia());
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    @Test
    public void testHotplugHddDoesNotCreateSvhdWhenScsiHddTargetsAreFull() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        File worldDir = new File(tempDir, "full_hdd_world");
        File ocDir = new File(worldDir, "opencomputers");
        assertTrue(ocDir.mkdirs());
        try {
            LiveScsiArchEnv env = new LiveScsiArchEnv();
            env.addHostFs("fs-kernel", buildUartSpinKernelFs(), 64L * 1024L, true, "kernel");

            RiscVArchitecture arch = env.createArch(16L * 1024L * 1024L);
            assertTrue(arch.initialize());
            try {
                bootArchIntoLinux(arch, 25);
                VirtioScsiDevice scsi = arch.getVirtioScsi();
                assertNotNull(scsi);

                // Hot-add 8 external HDDs to completely fill SCSI targets 16..23.
                for (int i = 0; i < 8; i++) {
                    String addr = "ext-hdd-" + i;
                    File dir = new File(ocDir, addr);
                    assertTrue(dir.mkdirs());
                    env.addHostBackedHdd(addr, dir, 4L * 1024L * 1024L, "ext-" + i);
                }
                arch.syncScsiStorageOnServerThread(true);
                assertEquals(
                    "All 8 SCSI HDD targets 16..23 must now be occupied",
                    -1,
                    scsi.findFreeTarget(VirtioScsiDevice.HDD_TARGET_START, VirtioScsiDevice.HDD_TARGET_END));

                // Now add a 9th external HDD whose .svhd does NOT exist yet.
                String extraAddr = "ext-hdd-overflow-9";
                File extraOcDir = new File(ocDir, extraAddr);
                assertTrue(extraOcDir.mkdirs());
                File extraSvhd = new File(new File(new File(worldDir, "ocriscv"), "disks"), extraAddr + ".svhd");
                assertFalse("9th HDD .svhd must not exist before sync", extraSvhd.exists());

                env.addHostBackedHdd(extraAddr, extraOcDir, 4L * 1024L * 1024L, "ext-overflow");
                for (int i = 0; i < 10; i++) {
                    arch.syncScsiStorageOnServerThread(true);
                }
                assertFalse(
                    "syncHotplugHddTargetsOnServerThread must NOT create/open/fsync .svhd when targets 16..23 are full!",
                    extraSvhd.exists());
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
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

    // -------------------------------------------------------------------------
    // VirtQueue Test Harness Helpers
    // -------------------------------------------------------------------------

    private static final class ScsiReply {

        final int virtioResponse;
        final int scsiStatus;
        final int senseLen;
        final int resid;
        final byte[] sense;
        final byte[] dataIn;

        ScsiReply(int virtioResponse, int scsiStatus, int senseLen, int resid, byte[] sense, byte[] dataIn) {
            this.virtioResponse = virtioResponse;
            this.scsiStatus = scsiStatus;
            this.senseLen = senseLen;
            this.resid = resid;
            this.sense = sense;
            this.dataIn = dataIn;
        }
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
        scsi.write32(VirtioScsiDevice.REG_STATUS, 0x0B); // ACK | DRIVER | FEATURES_OK
        setupQueue(scsi, 0, Q0_DESC, Q0_AVAIL, Q0_USED);
        setupQueue(scsi, 1, Q1_DESC, Q1_AVAIL, Q1_USED);
        setupQueue(scsi, 2, Q2_DESC, Q2_AVAIL, Q2_USED);
        scsi.write32(VirtioScsiDevice.REG_STATUS, 0x0F); // + DRIVER_OK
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

    private static int postEventBuffers(RamMemory ram, VirtioScsiDevice scsi, int count) throws TrapException {
        int availIdx = ram.read16(Q1_AVAIL + 2L) & 0xFFFF;
        for (int i = 0; i < count; i++) {
            int idx = (availIdx + i) % Q_SIZE;
            long bufAddr = EVENT_BUF_BASE + (long) idx * 32L;
            writeDesc(ram, Q1_DESC, idx, bufAddr, 16, VirtioScsiDevice.VRING_DESC_F_WRITE, 0);
            ram.write16(Q1_AVAIL + 4L + (long) ((availIdx + i) % Q_SIZE) * 2L, idx);
        }
        int newAvail = (availIdx + count) & 0xFFFF;
        ram.write16(Q1_AVAIL + 2L, newAvail);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_NOTIFY, VirtioScsiDevice.QUEUE_EVENT);
        return newAvail;
    }

    private static List<int[]> readUsedEvents(RamMemory ram, int startUsedIdx) throws TrapException {
        int curUsed = ram.read16(Q1_USED + 2L) & 0xFFFF;
        List<int[]> events = new ArrayList<int[]>();
        for (int u = startUsedIdx; u != curUsed; u = (u + 1) & 0xFFFF) {
            long elemAddr = Q1_USED + 4L + (long) (u % Q_SIZE) * 8L;
            int headIdx = ram.read32(elemAddr);
            long bufAddr = EVENT_BUF_BASE + (long) headIdx * 32L;
            byte[] raw = ram.readBytes(bufAddr, 16);
            int ev = readU32LE(raw, 0);
            int target = raw[5] & 0xFF;
            int lun = ((raw[6] & 0x3F) << 8) | (raw[7] & 0xFF);
            int reason = readU32LE(raw, 12);
            events.add(new int[] { ev, target, lun, reason });
        }
        return events;
    }

    private static int[] sendAnControl(RamMemory ram, VirtioScsiDevice scsi, int ctrlType, int target, int lun,
        int eventRequested) throws TrapException {
        byte[] req = new byte[16];
        putU32LE(req, 0, ctrlType);
        req[4] = 1;
        req[5] = (byte) target;
        req[6] = (byte) ((lun >>> 8) & 0x3F);
        req[7] = (byte) (lun & 0xFF);
        putU32LE(req, 12, eventRequested);
        ram.writeBytes(CTRL_REQ_BUF, req, 0, req.length);
        ram.writeBytes(CTRL_RESP_BUF, new byte[5], 0, 5);
        int availIdx = ram.read16(Q0_AVAIL + 2L) & 0xFFFF;
        writeDesc(ram, Q0_DESC, 0, CTRL_REQ_BUF, 16, VirtioScsiDevice.VRING_DESC_F_NEXT, 1);
        writeDesc(ram, Q0_DESC, 1, CTRL_RESP_BUF, 5, VirtioScsiDevice.VRING_DESC_F_WRITE, 0);
        ram.write16(Q0_AVAIL + 4L + (long) (availIdx % Q_SIZE) * 2L, 0);
        ram.write16(Q0_AVAIL + 2L, (availIdx + 1) & 0xFFFF);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_NOTIFY, VirtioScsiDevice.QUEUE_CONTROL);
        byte[] resp = ram.readBytes(CTRL_RESP_BUF, 5);
        return new int[] { readU32LE(resp, 0), resp[4] & 0xFF };
    }

    private static int sendTmf(RamMemory ram, VirtioScsiDevice scsi, int subtype, int target, int lun)
        throws TrapException {
        byte[] req = new byte[24];
        putU32LE(req, 0, VirtioScsiDevice.VIRTIO_SCSI_T_TMF);
        putU32LE(req, 4, subtype);
        req[8] = 1;
        req[9] = (byte) target;
        req[10] = (byte) ((lun >>> 8) & 0x3F);
        req[11] = (byte) (lun & 0xFF);
        ram.writeBytes(CTRL_REQ_BUF, req);
        ram.write8(CTRL_RESP_BUF, 0xFF);

        writeDesc(ram, Q0_DESC, 0, CTRL_REQ_BUF, 24, VirtioScsiDevice.VRING_DESC_F_NEXT, 1);
        writeDesc(ram, Q0_DESC, 1, CTRL_RESP_BUF, 1, VirtioScsiDevice.VRING_DESC_F_WRITE, 0);

        int availIdx = ram.read16(Q0_AVAIL + 2L) & 0xFFFF;
        ram.write16(Q0_AVAIL + 4L + (long) (availIdx % Q_SIZE) * 2L, 0);
        ram.write16(Q0_AVAIL + 2L, (availIdx + 1) & 0xFFFF);
        scsi.write32(VirtioScsiDevice.REG_QUEUE_NOTIFY, VirtioScsiDevice.QUEUE_CONTROL);
        return ram.read8(CTRL_RESP_BUF) & 0xFF;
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

        // Desc 0: reqHdr (readable)
        writeDesc(ram, Q2_DESC, dIdx, REQ_BUF, reqHdr.length, VirtioScsiDevice.VRING_DESC_F_NEXT, dIdx + 1);
        dIdx++;
        if (hasDataOut) {
            writeDesc(ram, Q2_DESC, dIdx, DATA_OUT_BUF, dataOut.length, VirtioScsiDevice.VRING_DESC_F_NEXT, dIdx + 1);
            dIdx++;
        }
        // Resp header (writable)
        writeDesc(
            ram,
            Q2_DESC,
            dIdx,
            RESP_BUF,
            108,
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
        int resid = readU32LE(respRaw, 4);
        int scsiStatus = respRaw[10] & 0xFF;
        int virtioResp = respRaw[11] & 0xFF;
        byte[] sense = Arrays.copyOfRange(respRaw, 12, 12 + 96);
        byte[] dataIn = hasDataIn ? ram.readBytes(DATA_IN_BUF, dataInLen) : new byte[0];
        return new ScsiReply(virtioResp, scsiStatus, senseLen, resid, sense, dataIn);
    }

    private static void writeDesc(RamMemory ram, long descTable, int idx, long addr, int len, int flags, int next)
        throws TrapException {
        long p = descTable + (long) idx * 16L;
        ram.write64(p, addr);
        ram.write32(p + 8L, len);
        ram.write16(p + 12L, flags);
        ram.write16(p + 14L, next);
    }

    /** Builds a minimal valid ISO 9660 filesystem image (Primary Volume Descriptor + root dir + 1 file). */
    private static byte[] buildMinimalIso9660(String volumeId, String fileName, String fileContent) {
        final int sec = 2048;
        final int totalSectors = 24;
        final int rootDirLba = 18;
        final int fileLba = 19;
        byte[] img = new byte[totalSectors * sec];
        byte[] fileBytes = fileContent.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(fileBytes, 0, img, fileLba * sec, fileBytes.length);

        // Build root directory sector (LBA 18): ".", "..", and "<fileName>;1"
        ByteArrayOutputStream dir = new ByteArrayOutputStream();
        writeIsoDirRecord(dir, new byte[] { 0x00 }, rootDirLba, sec, true);
        writeIsoDirRecord(dir, new byte[] { 0x01 }, rootDirLba, sec, true);
        byte[] fnameId = (fileName + ";1").getBytes(StandardCharsets.US_ASCII);
        writeIsoDirRecord(dir, fnameId, fileLba, fileBytes.length, false);
        byte[] dirBytes = dir.toByteArray();
        System.arraycopy(dirBytes, 0, img, rootDirLba * sec, dirBytes.length);

        // Primary Volume Descriptor (LBA 16)
        int pvd = 16 * sec;
        img[pvd] = 0x01; // Type = Primary
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, img, pvd + 1, 5);
        img[pvd + 6] = 0x01; // Version
        writeIsoAscii(img, pvd + 8, "OCRISCV", 32);
        writeIsoAscii(img, pvd + 40, volumeId, 32);
        putBoth32(img, pvd + 80, totalSectors);
        putBoth16(img, pvd + 120, 1); // Volume set size
        putBoth16(img, pvd + 124, 1); // Volume sequence number
        putBoth16(img, pvd + 128, sec); // Logical block size = 2048
        // Root directory record at offset 156 (34 bytes)
        ByteArrayOutputStream rootRec = new ByteArrayOutputStream();
        writeIsoDirRecord(rootRec, new byte[] { 0x00 }, rootDirLba, sec, true);
        byte[] rr = rootRec.toByteArray();
        System.arraycopy(rr, 0, img, pvd + 156, rr.length);

        // Volume Descriptor Set Terminator (LBA 17)
        int term = 17 * sec;
        img[term] = (byte) 0xFF;
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, img, term + 1, 5);
        img[term + 6] = 0x01;
        return img;
    }

    private static void writeIsoDirRecord(ByteArrayOutputStream out, byte[] fileId, int lba, int dataLen,
        boolean isDir) {
        int pad = ((fileId.length & 1) == 0) ? 1 : 0;
        int len = 33 + fileId.length + pad;
        byte[] rec = new byte[len];
        rec[0] = (byte) len;
        putBoth32(rec, 2, lba);
        putBoth32(rec, 10, dataLen);
        rec[18] = 126; // year since 1900 (2026)
        rec[19] = 1;
        rec[20] = 1;
        rec[25] = (byte) (isDir ? 0x02 : 0x00);
        putBoth16(rec, 28, 1); // Volume sequence number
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

    private static void pushString(Uart16550Device uart, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i < bytes.length; i++) {
            uart.pushRxByte(bytes[i] & 0xFF);
        }
    }

    private static String tail(StringBuilder sb, int maxChars) {
        int len = sb.length();
        return len <= maxChars ? sb.toString() : sb.substring(len - maxChars);
    }

    private static int readU16BE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int readU32BE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static long readU64BE(byte[] b, int off) {
        long hi = readU32BE(b, off) & 0xFFFF_FFFFL;
        long lo = readU32BE(b, off + 4) & 0xFFFF_FFFFL;
        return (hi << 32) | lo;
    }

    private static int readU32LE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static void putU32LE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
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

    /** Minimal in-memory OC {@link FileSystem} for testing {@link OcFloppyBlockBackend} sync & hot-swap. */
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

        byte[] getFileBytes(String relPath) {
            return files.get(norm(relPath));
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
            if (readOnly) {
                return false;
            }
            return files.remove(norm(path)) != null;
        }

        @Override
        public boolean rename(String from, String to) {
            if (readOnly) {
                return false;
            }
            byte[] b = files.remove(norm(from));
            if (b == null) {
                return false;
            }
            files.put(norm(to), b);
            return true;
        }

        @Override
        public boolean setLastModified(String path, long time) {
            return true;
        }

        @Override
        public int open(String path, Mode mode) throws FileNotFoundException {
            final String key = norm(path);
            int id = nextHandle++;
            if (mode == Mode.Read) {
                byte[] data = files.get(key);
                if (data == null) {
                    throw new FileNotFoundException("Not found: " + key);
                }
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
                        throw new IOException("Read-only handle");
                    }
                });
                return id;
            }
            if (readOnly) {
                throw new FileNotFoundException("Read-only FS");
            }
            final ByteArrayOutputStream baos = new ByteArrayOutputStream();
            handles.put(Integer.valueOf(id), new Handle() {

                @Override
                public long position() {
                    return baos.size();
                }

                @Override
                public long length() {
                    return baos.size();
                }

                @Override
                public void close() {
                    files.put(key, baos.toByteArray());
                }

                @Override
                public int read(byte[] dst) {
                    return -1;
                }

                @Override
                public long seek(long to) {
                    return to;
                }

                @Override
                public void write(byte[] value) {
                    baos.write(value, 0, value.length);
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

    /** Minimal RV64 Linux kernel image header (RISCV magic) with infinite WFI loop for live hotplug arch tests. */
    private static SimpleMemOcFs buildUartSpinKernelFs() {
        byte[] img = new byte[128];
        // Instruction 0: j +0x40 (skip 64-byte RISC-V Linux header -> offset 0x40)
        putU32LE(img, 0, 0x0400_006F);
        // Header magic "RISCV\0\0\0" at offset 0x30 and "RSC\x05" at offset 0x38
        byte[] magic1 = "RISCV\0\0\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic1, 0, img, 0x30, 8);
        img[0x38] = 'R';
        img[0x39] = 'S';
        img[0x3A] = 'C';
        img[0x3B] = 0x05;
        // image_size at offset 0x10 (u64 LE)
        putU32LE(img, 0x10, 4096);
        // At 0x40: wfi; j -4 (spin safely)
        putU32LE(img, 0x40, 0x1050_0073);
        putU32LE(img, 0x44, 0xFFDFF06F);
        SimpleMemOcFs fs = new SimpleMemOcFs(64L * 1024L, true);
        fs.putFile("boot/Image", img);
        return fs;
    }

    /** Mock host-backed OC HDD exposing {@code fileRoot()} for {@code SparseDiskBlockBackend} auto-provisioning. */
    public static final class HostBackedMockFs implements FileSystem {

        private final File hostRoot;
        private final long capacity;

        HostBackedMockFs(File hostRoot, long capacity) {
            this.hostRoot = hostRoot;
            this.capacity = capacity;
        }

        public File fileRoot() {
            return hostRoot;
        }

        @Override
        public boolean isReadOnly() {
            return false;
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
            return "".equals(path) || "/".equals(path);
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
        public boolean makeDirectory(String path) {
            return false;
        }

        @Override
        public boolean delete(String path) {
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
        public int open(String path, Mode mode) throws FileNotFoundException {
            throw new FileNotFoundException(path);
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

    /** Lightweight mock OC environment supporting live disk_drive media swap & dynamic HDD hotplug. */
    private static final class LiveScsiArchEnv {

        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Map<String, Object> hosts = new LinkedHashMap<String, Object>();
        final Map<String, String> labels = new LinkedHashMap<String, String>();
        final Map<String, String> diskDriveMedia = new LinkedHashMap<String, String>();
        final Queue<Signal> signals = new ArrayDeque<Signal>();
        int diskDriveEjectCount;
        int getLabelInvokeCount;

        LiveScsiArchEnv() {
            components.put("eeprom-0", "eeprom");
        }

        private static Environment wrapFsEnv(final FileSystem fs) {
            return new FsEnv(fs);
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

        private static final Environment EMPTY_ENV = new Environment() {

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
        };

        void addHostFs(String addr, FileSystem fs, long unusedCap, boolean unusedRo, String label) {
            components.put(addr, "filesystem");
            hosts.put(addr, wrapFsEnv(fs));
            labels.put(addr, label);
        }

        void addHostBackedHdd(String addr, File hostDir, long capBytes, String label) {
            components.put(addr, "filesystem");
            hosts.put(addr, wrapFsEnv(new HostBackedMockFs(hostDir, capBytes)));
            labels.put(addr, label);
        }

        void addDiskDrive(String driveAddr) {
            components.put(driveAddr, "disk_drive");
            hosts.put(driveAddr, EMPTY_ENV);
            diskDriveMedia.put(driveAddr, null);
        }

        void addOpticalDrive(String driveAddr, TileEntityOpticalDrive drive) {
            components.put(driveAddr, "optical_drive");
            hosts.put(driveAddr, drive);
        }

        void addOpticalBurner(String driveAddr, TileEntityOpticalBurner burner) {
            components.put(driveAddr, "optical_burner");
            hosts.put(driveAddr, burner);
        }

        void insertIntoDiskDrive(String driveAddr, String fsAddr, FileSystem fs, String label) {
            components.put(fsAddr, "filesystem");
            hosts.put(fsAddr, wrapFsEnv(fs));
            labels.put(fsAddr, label);
            diskDriveMedia.put(driveAddr, fsAddr);
            pushSignal("component_added", fsAddr, "filesystem");
        }

        void ejectDiskDrive(String driveAddr) {
            String prevFs = diskDriveMedia.put(driveAddr, null);
            if (prevFs != null) {
                components.remove(prevFs);
                hosts.remove(prevFs);
                labels.remove(prevFs);
                pushSignal("component_removed", prevFs, "filesystem");
            }
        }

        void removeComponent(String addr, String type) {
            components.remove(addr);
            hosts.remove(addr);
            labels.remove(addr);
            pushSignal("component_removed", addr, type);
        }

        void pushSignal(final String name, final Object... args) {
            signals.add(new Signal() {

                @Override
                public String name() {
                    return name;
                }

                @Override
                public Object[] args() {
                    return args;
                }
            });
        }

        RiscVArchitecture createArch(final long ramBytes) {
            final Node machineNode = makeNode("machine-live-scsi", null);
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
                            return null;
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
                            return makeNodeWithNet("machine-live-scsi", network);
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
                                getLabelInvokeCount++;
                                return new Object[] { labels.get(addr) };
                            }
                            if ("media".equals(call) && diskDriveMedia.containsKey(addr)) {
                                String cur = diskDriveMedia.get(addr);
                                return cur != null ? new Object[] { cur } : new Object[] { null, "drive is empty" };
                            }
                            if ("eject".equals(call) && diskDriveMedia.containsKey(addr)) {
                                diskDriveEjectCount++;
                                ejectDiskDrive(addr);
                                return new Object[] { Boolean.TRUE };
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

        private static Node makeNode(final String addr, final Environment host) {
            return (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("address".equals(method.getName())) {
                            return addr;
                        }
                        if ("host".equals(method.getName())) {
                            return host;
                        }
                        return defaultVal(method.getReturnType());
                    }
                });
        }

        private static Node makeNodeWithNet(final String addr, final Network net) {
            return (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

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
    }

    private static final class StubOpticalDrive extends TileEntityOpticalDrive {

        File isoFile;
        String mountedFsAddr;

        StubOpticalDrive(File isoFile, String mountedFsAddr) {
            this.isoFile = isoFile;
            this.mountedFsAddr = mountedFsAddr;
        }

        @Override
        public File getInsertedIsoFile() {
            return isoFile;
        }

        @Override
        public Object[] getFilesystemAddress(Context context, Arguments args) {
            return new Object[] { mountedFsAddr };
        }

        @Override
        public Object[] eject(Context context, Arguments args) {
            isoFile = null;
            mountedFsAddr = null;
            return new Object[] { Boolean.TRUE };
        }
    }

    private static final class StubOpticalBurner extends TileEntityOpticalBurner {

        File isoFile;
        String mountedFsAddr;
        boolean burning;
        int ejectGuiCount;

        StubOpticalBurner(File isoFile, String mountedFsAddr, boolean burning) {
            this.isoFile = isoFile;
            this.mountedFsAddr = mountedFsAddr;
            this.burning = burning;
        }

        @Override
        public File getInsertedIsoFile() {
            return isoFile;
        }

        @Override
        public boolean isBurning() {
            return burning;
        }

        @Override
        public Object[] getFilesystemAddress(Context context, Arguments args) {
            return new Object[] { mountedFsAddr };
        }

        @Override
        public String ejectFromGui() {
            ejectGuiCount++;
            isoFile = null;
            mountedFsAddr = null;
            return null;
        }
    }

    /**
     * Regression for v0.14.2 #3: server-thread SCSI media/target changes must enqueue events
     * without touching guest RAM when deferred ({@code flushEventNow == false} or native mode in
     * {@link RiscVArchitecture}), and deliver them strictly when the OC worker thread invokes
     * {@link VirtioScsiDevice#pollEvents()}.
     */
    @Test
    public void testDeferredServerThreadScsiEventsDoNotTouchGuestRamUntilWorkerPoll() throws Exception {
        // 1. Unit-level check on VirtioScsiDevice deferred overloads
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioScsiDevice scsi = new VirtioScsiDevice(ram, plic);
        initAllQueues(ram, scsi);
        postEventBuffers(ram, scsi, 2);
        scsi.write32(VirtioScsiDevice.REG_INTERRUPT_ACK, scsi.read32(VirtioScsiDevice.REG_INTERRUPT_STATUS));
        assertEquals(0, ram.read16(Q1_USED + 2L) & 0xFFFF);

        byte[] discData = new byte[8192];
        scsi.attachTarget(
            0,
            VirtioScsiDevice.TargetKind.OPTICAL,
            new VirtioBlockDevice.MemoryBlockBackend(discData, true),
            "ROM",
            "DISC1",
            true,
            false);
        assertEquals(
            "Deferred attachTarget must enqueue event without touching guest RAM",
            1,
            scsi.getPendingEventCount());
        assertEquals(
            "Guest eventq usedIdx must remain 0 before worker pollEvents()",
            0,
            ram.read16(Q1_USED + 2L) & 0xFFFF);
        assertEquals(
            "Deferred attachTarget must not assert IRQ before worker pollEvents()",
            0,
            scsi.getInterruptStatus());

        scsi.pollEvents();
        assertEquals("Worker pollEvents() must drain pending event queue", 0, scsi.getPendingEventCount());
        assertEquals(
            "Worker pollEvents() must deliver event into guest RAM used ring",
            1,
            ram.read16(Q1_USED + 2L) & 0xFFFF);
        List<int[]> delivered = readUsedEvents(ram, 0);
        assertEquals(1, delivered.size());
        assertEquals(VirtioScsiDevice.VIRTIO_SCSI_T_TRANSPORT_RESET, delivered.get(0)[0]);
        assertTrue("Worker pollEvents() must assert PLIC IRQ 17", plic.isIrqPending(VirtioScsiDevice.IRQ_NUM));

        // 2. End-to-end native-mode RiscVArchitecture deferral check
        if (NativeLoader.isAvailable()) {
            boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
            OcRiscVConfig.enableNativeAccelerator = true;
            try {
                LiveScsiArchEnv env = new LiveScsiArchEnv();
                env.addHostFs("fs-kernel", buildUartSpinKernelFs(), 64L * 1024L, true, "kernel");
                env.addDiskDrive("dd-0");
                RiscVArchitecture arch = env.createArch(16L * 1024L * 1024L);
                assertTrue(arch.initialize());
                try {
                    bootArchIntoLinux(arch, 25);
                    assertTrue(arch.isLinuxMode());
                    assertNotNull("Expected native session active", arch.getNativeSession());
                    VirtioScsiDevice liveScsi = arch.getVirtioScsi();
                    RamMemory liveRam = arch.getCpu()
                        .getRam();
                    initAllQueues(liveRam, liveScsi);
                    postEventBuffers(liveRam, liveScsi, 2);
                    liveScsi.write32(
                        VirtioScsiDevice.REG_INTERRUPT_ACK,
                        liveScsi.read32(VirtioScsiDevice.REG_INTERRUPT_STATUS));
                    int usedBefore = liveRam.read16(Q1_USED + 2L) & 0xFFFF;

                    SimpleMemOcFs flop = new SimpleMemOcFs(512L * 1024L, false);
                    flop.putFile("hello.txt", "hi".getBytes(StandardCharsets.UTF_8));
                    env.insertIntoDiskDrive("dd-0", "fs-flop-deferred", flop, "DEFERRED");
                    arch.syncScsiStorageOnServerThread(true);

                    assertTrue(
                        "Native-mode server-thread SCSI sync must set pendingVirtioInputFlush",
                        arch.isPendingVirtioInputFlush());
                    assertEquals(
                        "Native-mode server-thread SCSI sync must NOT write guest RAM eventq",
                        usedBefore,
                        liveRam.read16(Q1_USED + 2L) & 0xFFFF);
                    assertTrue(
                        "Pending SCSI event must remain queued for OC worker thread",
                        liveScsi.getPendingEventCount() > 0);

                    liveScsi.pollEvents();
                    assertEquals(0, liveScsi.getPendingEventCount());
                    assertEquals(
                        "Worker pollEvents() must deliver deferred SCSI event to guest RAM",
                        usedBefore + 1,
                        liveRam.read16(Q1_USED + 2L) & 0xFFFF);
                } finally {
                    arch.close();
                }
            } finally {
                OcRiscVConfig.enableNativeAccelerator = prevNative;
            }
        }
    }

    /**
     * Regression for v0.14.2 verifier-15 P1: in Pure Java mode ({@code enableNativeAccelerator=false}),
     * {@link RiscVArchitecture#syncScsiStorageOnServerThread(boolean)} must defer guest-RAM
     * {@code eventq} DMA via {@code pendingVirtioInputFlush} whenever {@code javaSliceExecLock} is
     * held by an active worker slice, and flush synchronously when the lock is free.
     */
    @Test
    public void testJavaModeServerThreadScsiSyncDefersWhenJavaSliceLockHeldAndFlushesWhenFree() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            LiveScsiArchEnv env = new LiveScsiArchEnv();
            env.addHostFs("fs-kernel", buildUartSpinKernelFs(), 64L * 1024L, true, "kernel");
            env.addDiskDrive("dd-0");
            RiscVArchitecture arch = env.createArch(16L * 1024L * 1024L);
            assertTrue(arch.initialize());
            try {
                bootArchIntoLinux(arch, 25);
                assertTrue(arch.isLinuxMode());
                assertNull("Expected pure Java execution mode", arch.getNativeSession());
                VirtioScsiDevice liveScsi = arch.getVirtioScsi();
                RamMemory liveRam = arch.getCpu()
                    .getRam();
                initAllQueues(liveRam, liveScsi);
                postEventBuffers(liveRam, liveScsi, 4);
                liveScsi.write32(
                    VirtioScsiDevice.REG_INTERRUPT_ACK,
                    liveScsi.read32(VirtioScsiDevice.REG_INTERRUPT_STATUS));

                Field lockField = RiscVArchitecture.class.getDeclaredField("javaSliceExecLock");
                lockField.setAccessible(true);
                final ReentrantLock sliceLock = (ReentrantLock) lockField.get(arch);
                Method pollMethod = RiscVArchitecture.class.getDeclaredMethod("pollVirtioNet");
                pollMethod.setAccessible(true);

                // Part A: Hold javaSliceExecLock on a simulated Java worker thread -> MUST defer!
                int usedBefore = liveRam.read16(Q1_USED + 2L) & 0xFFFF;
                SimpleMemOcFs flop = new SimpleMemOcFs(512L * 1024L, false);
                flop.putFile("hello.txt", "hi".getBytes(StandardCharsets.UTF_8));
                env.insertIntoDiskDrive("dd-0", "fs-flop-jdef", flop, "JDEF");

                final CountDownLatch locked = new CountDownLatch(1);
                final CountDownLatch release = new CountDownLatch(1);
                Thread fakeWorker = new Thread(new Runnable() {

                    @Override
                    public void run() {
                        sliceLock.lock();
                        try {
                            locked.countDown();
                            release.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread()
                                .interrupt();
                        } finally {
                            sliceLock.unlock();
                        }
                    }
                }, "fake-java-worker-scsi");
                fakeWorker.start();
                assertTrue("Simulated Java worker must acquire javaSliceExecLock", locked.await(3L, TimeUnit.SECONDS));
                try {
                    arch.syncScsiStorageOnServerThread(true);
                    assertTrue(
                        "Java-mode server-thread SCSI sync MUST set pendingVirtioInputFlush while slice lock held",
                        arch.isPendingVirtioInputFlush());
                    assertEquals(
                        "Java-mode server-thread SCSI sync MUST NOT write guest RAM eventq while slice lock held",
                        usedBefore,
                        liveRam.read16(Q1_USED + 2L) & 0xFFFF);
                    assertTrue(
                        "Deferred SCSI event must remain queued for worker pollVirtioNet()",
                        liveScsi.getPendingEventCount() > 0);
                } finally {
                    release.countDown();
                    fakeWorker.join(3000L);
                }

                // Worker pollVirtioNet() delivers the deferred SCSI event cleanly
                pollMethod.invoke(arch);
                assertFalse("pollVirtioNet() must clear pendingVirtioInputFlush", arch.isPendingVirtioInputFlush());
                assertEquals(0, liveScsi.getPendingEventCount());
                int usedAfterDeferred = liveRam.read16(Q1_USED + 2L) & 0xFFFF;
                assertEquals(
                    "Worker pollVirtioNet() must deliver deferred SCSI event to guest RAM",
                    usedBefore + 1,
                    usedAfterDeferred);

                // Part B: With javaSliceExecLock FREE -> flushes synchronously!
                env.ejectDiskDrive("dd-0");
                arch.syncScsiStorageOnServerThread(true);
                assertFalse(
                    "Free javaSliceExecLock must flush SCSI event synchronously without deferring",
                    arch.isPendingVirtioInputFlush());
                assertEquals(0, liveScsi.getPendingEventCount());
                assertTrue(
                    "Free javaSliceExecLock must advance guest RAM eventq immediately",
                    (liveRam.read16(Q1_USED + 2L) & 0xFFFF) > usedAfterDeferred);
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }
}
