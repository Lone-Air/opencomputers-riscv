package com.ocriscv.platform;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.audio.AudioDirectRingBuffer;
import com.ocriscv.audio.AudioHostChannel;
import com.ocriscv.audio.AudioLocalBridge;
import com.ocriscv.audio.AudioServerManager;
import com.ocriscv.audio.SoundCardEnvironment;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.oc.VmSnapshotStore;
import com.ocriscv.storage.UefiNvramStore;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Comprehensive verification suite for {@link UsbAudioDevice} (UAC 1.0 Full-Duplex) +
 * {@link XhciUsbPciDevice} Port 3 Isochronous engine, Sound Card gating &amp; live hot-plug,
 * snapshot persistence, AND live Alpine Linux 3.25 + live LiberNT guest OS proofs!
 */
public class UsbAudioXhciTest {

    private static final File REAL_ALPINE_SVHD = new File("/root/mcmods/7b30549a-af11-44cd-af8c-33ccc52d484d.svhd");
    private static final File REAL_LIBERNT_SVHD = new File("/root/mcmods/LiberNT.svhd");

    private static final long RAM_BASE = 0x8000_0000L;
    private static final long ECAM = PciEcamHostBridge.ECAM_BASE;
    private static final int SLOT = XhciUsbPciDevice.DEFAULT_PCI_SLOT;
    private static final long BAR0 = 0x4200_0000L;

    private static final long DCBAA = RAM_BASE + 0x1000L;
    private static final long CMD_RING = RAM_BASE + 0x2000L;
    private static final long ERST = RAM_BASE + 0x3000L;
    private static final long EVT_RING = RAM_BASE + 0x4000L;
    private static final long INPUT_CTX = RAM_BASE + 0x5000L;
    private static final long OUT_CTX_S1 = RAM_BASE + 0x6000L;
    private static final long EP0_RING = RAM_BASE + 0x8000L;
    private static final long EP2_OUT_RING = RAM_BASE + 0x9000L;
    private static final long EP3_IN_RING = RAM_BASE + 0xA000L;
    private static final long DATA_BUF = RAM_BASE + 0xC000L;
    private static final long DATA_BUF2 = RAM_BASE + 0xD000L;
    private static final int EVT_RING_SIZE = 32;

    private File tempDir;
    private boolean savedAccel;
    private boolean savedJit;
    private boolean savedUnlimited;
    private int savedMaxSlice;
    private int savedMaxRamMiB;
    private boolean savedServerTickFlush;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("ocriscv_usbaudio_test")
            .toFile();
        VmSnapshotStore.setSnapshotDirOverrideForTest(new File(new File(tempDir, "ocriscv"), "snapshots"));
        UefiNvramStore.setNvramDirOverrideForTest(new File(new File(tempDir, "ocriscv"), "uefi_vars"));
        OcRiscVMod.setServerStoppingForTest(false);
        OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(null);

        savedAccel = OcRiscVConfig.enableNativeAccelerator;
        savedJit = OcRiscVConfig.enableNativeJit;
        savedUnlimited = OcRiscVConfig.unlimitedExecutionSpeed;
        savedMaxSlice = OcRiscVConfig.maxSliceMillis;
        savedMaxRamMiB = OcRiscVConfig.maxRamMiB;
        savedServerTickFlush = RiscVArchitecture.isServerTickConsoleFlushActive();

        RiscVArchitecture.setServerTickConsoleFlushActive(false);
        OcRiscVConfig.enableNativeAccelerator = true;
        OcRiscVConfig.enableNativeJit = true;
        OcRiscVConfig.unlimitedExecutionSpeed = true;
        OcRiscVConfig.maxSliceMillis = 50;
        OcRiscVConfig.maxRamMiB = 512;
    }

    @After
    public void tearDown() {
        AudioServerManager.clearAll();
        AudioLocalBridge.clearAll();
        OcRiscVConfig.enableNativeAccelerator = savedAccel;
        OcRiscVConfig.enableNativeJit = savedJit;
        OcRiscVConfig.unlimitedExecutionSpeed = savedUnlimited;
        OcRiscVConfig.maxSliceMillis = savedMaxSlice;
        OcRiscVConfig.maxRamMiB = savedMaxRamMiB;
        RiscVArchitecture.setServerTickConsoleFlushActive(savedServerTickFlush);
        VmSnapshotStore.setSnapshotDirOverrideForTest(null);
        UefiNvramStore.setNvramDirOverrideForTest(null);
        deleteRecursive(tempDir);
    }

    // -------------------------------------------------------------------------
    // 1. UAC 1.0 Descriptor Topology (IAD + AC + AS Playback & Capture Alt 0/1/2)
    // -------------------------------------------------------------------------

    @Test
    public void testUac1DescriptorTopologyFeatureUnitsAndSampleRates() {
        AudioHostChannel ch = new AudioHostChannel();
        UsbAudioDevice dev = new UsbAudioDevice(ch);

        // Device Descriptor: VID=0x0627, PID=0x0003, bcdUSB=0x0200, 0xEF/0x02/0x01 IAD Composite, MPS0=64
        byte[] dd = dev.handleControlRequest(0x80, 0x06, 0x0100, 0, 18, null);
        assertNotNull(dd);
        assertEquals(18, dd.length);
        assertEquals(0x00, dd[2] & 0xFF);
        assertEquals(0x02, dd[3] & 0xFF);
        assertEquals(0xEF, dd[4] & 0xFF);
        assertEquals(0x02, dd[5] & 0xFF);
        assertEquals(0x01, dd[6] & 0xFF);
        assertEquals(64, dd[7] & 0xFF);
        assertEquals(0x0627, (dd[8] & 0xFF) | ((dd[9] & 0xFF) << 8));
        assertEquals(0x0003, (dd[10] & 0xFF) | ((dd[11] & 0xFF) << 8));

        // Configuration Descriptor: walk every descriptor to verify exact structural integrity!
        byte[] cfg = dev.handleControlRequest(0x80, 0x06, 0x0200, 0, 512, null);
        assertNotNull(cfg);
        int wTotalLen = (cfg[2] & 0xFF) | ((cfg[3] & 0xFF) << 8);
        assertEquals("wTotalLength must match exact byte length", cfg.length, wTotalLen);
        assertEquals("bNumInterfaces must be 3 (AC + AS Out + AS In)", 3, cfg[4] & 0xFF);

        boolean foundIad = false;
        boolean foundAcHeader = false;
        boolean foundSpeakerOt = false;
        boolean foundMicIt = false;
        boolean foundEp2Out196 = false;
        boolean foundEp3In100 = false;
        boolean foundEp3In196 = false;

        int pos = 0;
        while (pos < cfg.length) {
            int len = cfg[pos] & 0xFF;
            assertTrue("Descriptor length must be >= 2 at offset " + pos, len >= 2 && pos + len <= cfg.length);
            int type = cfg[pos + 1] & 0xFF;
            if (type == 0x0B) { // IAD
                assertEquals(8, len);
                assertEquals(0, cfg[pos + 2] & 0xFF); // bFirstInterface
                assertEquals(3, cfg[pos + 3] & 0xFF); // bInterfaceCount
                assertEquals(0x01, cfg[pos + 4] & 0xFF); // Audio
                assertEquals(0x00, cfg[pos + 5] & 0xFF);
                assertEquals(0x00, cfg[pos + 6] & 0xFF);
                foundIad = true;
            } else if (type == 0x24) {
                int sub = cfg[pos + 2] & 0xFF;
                if (sub == 0x01 && len == 10) { // AC Header
                    assertEquals(0x0100, (cfg[pos + 3] & 0xFF) | ((cfg[pos + 4] & 0xFF) << 8));
                    assertEquals(2, cfg[pos + 7] & 0xFF);
                    assertEquals(1, cfg[pos + 8] & 0xFF);
                    assertEquals(2, cfg[pos + 9] & 0xFF);
                    foundAcHeader = true;
                } else if (sub == 0x03 && len == 9 && (cfg[pos + 3] & 0xFF) == UsbAudioDevice.ID_OT_SPEAKER) {
                    assertEquals(0x0301, (cfg[pos + 4] & 0xFF) | ((cfg[pos + 5] & 0xFF) << 8));
                    foundSpeakerOt = true;
                } else if (sub == 0x02 && len == 12 && (cfg[pos + 3] & 0xFF) == UsbAudioDevice.ID_IT_MIC) {
                    assertEquals(0x0201, (cfg[pos + 4] & 0xFF) | ((cfg[pos + 5] & 0xFF) << 8));
                    foundMicIt = true;
                }
            } else if (type == 0x05) { // Endpoint
                assertEquals("UAC 1.0 AS endpoint descriptor must be 9 bytes", 9, len);
                int ep = cfg[pos + 2] & 0xFF;
                int attr = cfg[pos + 3] & 0xFF;
                int mps = (cfg[pos + 4] & 0xFF) | ((cfg[pos + 5] & 0xFF) << 8);
                int interval = cfg[pos + 6] & 0xFF;
                assertEquals("Isochronous Synchronous 0x0D", 0x0D, attr);
                assertEquals("bInterval = 1 ms", 1, interval);
                if (ep == 0x02 && mps == 196) {
                    foundEp2Out196 = true;
                }
                if (ep == 0x83 && mps == 100) {
                    foundEp3In100 = true;
                }
                if (ep == 0x83 && mps == 196) {
                    foundEp3In196 = true;
                }
            }
            pos += len;
        }
        assertEquals(cfg.length, pos);
        assertTrue(foundIad);
        assertTrue(foundAcHeader);
        assertTrue(foundSpeakerOt);
        assertTrue(foundMicIt);
        assertTrue(foundEp2Out196);
        assertTrue(foundEp3In100);
        assertTrue(foundEp3In196);

        // SET_CONFIGURATION(1) & SET_INTERFACE(1, Alt 1) & SET_INTERFACE(2, Alt 1 / Alt 2)
        assertNotNull(dev.handleControlRequest(0x00, 0x09, 1, 0, 0, null));
        assertFalse(ch.isPlaybackActive());
        assertFalse(ch.isCaptureActive());
        assertNotNull(dev.handleControlRequest(0x01, 0x0B, 1, 1, 0, null)); // IF 1 Alt 1
        assertTrue(ch.isPlaybackActive());
        assertNotNull(dev.handleControlRequest(0x01, 0x0B, 1, 2, 0, null)); // IF 2 Alt 1 (mono)
        assertTrue(ch.isCaptureActive());
        assertEquals(1, dev.handleControlRequest(0x81, 0x0A, 0, 2, 1, null)[0] & 0xFF);
        assertNotNull(dev.handleControlRequest(0x01, 0x0B, 2, 2, 0, null)); // IF 2 Alt 2 (stereo)
        assertEquals(2, dev.getCaptureAlt());

        // FU2 Speaker Mute + L/R Volume & FU5 Mic Mute + L/R Volume + UAC_SET_RES (0 stalls!)
        byte[] minVol = dev.handleControlRequest(0xA1, UsbAudioDevice.UAC_GET_MIN, 0x0201, 0x0200, 2, null);
        assertEquals(UsbAudioDevice.SPK_VOL_MIN, (short) ((minVol[0] & 0xFF) | ((minVol[1] & 0xFF) << 8)));
        // Set Left speaker to -6 dB (~0.5 gain) and Mute = 1 -> verify playback PCM is muted!
        short minus6Db = (short) (-6 * 256);
        assertNotNull(dev.handleControlRequest(0x21, UsbAudioDevice.UAC_SET_CUR, 0x0201, 0x0200, 2,
            new byte[] { (byte) (minus6Db & 0xFF), (byte) ((minus6Db >>> 8) & 0xFF) }));
        assertEquals(minus6Db, dev.getSpeakerVolLeft());
        assertNotNull(dev.handleControlRequest(0x21, UsbAudioDevice.UAC_SET_CUR, 0x0100, 0x0200, 1, new byte[] { 1 }));
        assertTrue(dev.isSpeakerMuted());

        // UAC_SET_RES on FU2 (Speaker) & FU5 (Mic) must ACK cleanly with 0 class stalls!
        assertNotNull("FU2 UAC_SET_RES must ACK cleanly",
            dev.handleControlRequest(0x21, UsbAudioDevice.UAC_SET_RES, 0x0201, 0x0200, 2, new byte[] { 0, 1 }));
        assertNotNull("FU5 UAC_SET_RES must ACK cleanly",
            dev.handleControlRequest(0x21, UsbAudioDevice.UAC_SET_RES, 0x0201, 0x0500, 2, new byte[] { 0, 1 }));
        // FU5 per-channel L/R volume (cn=1, cn=2) + master mute (cn=0)
        short plus6Db = (short) (6 * 256);
        assertNotNull(dev.handleControlRequest(0x21, UsbAudioDevice.UAC_SET_CUR, 0x0201, 0x0500, 2,
            new byte[] { (byte) (plus6Db & 0xFF), (byte) ((plus6Db >>> 8) & 0xFF) }));
        assertNotNull(dev.handleControlRequest(0x21, UsbAudioDevice.UAC_SET_CUR, 0x0202, 0x0500, 2,
            new byte[] { (byte) (minus6Db & 0xFF), (byte) ((minus6Db >>> 8) & 0xFF) }));
        assertEquals(plus6Db, dev.getMicVolLeft());
        assertEquals(minus6Db, dev.getMicVolRight());
        assertEquals(0, dev.getMicVol());
        assertNotNull(dev.handleControlRequest(0x21, UsbAudioDevice.UAC_SET_CUR, 0x0100, 0x0500, 1, new byte[] { 1 }));
        assertTrue(dev.isMicMuted());
        assertEquals("Zero UAC class control stalls expected on valid FU2/FU5 requests",
            0L, dev.getClassStalledControlTransfers());

        // SAMPLING_FREQ_CONTROL on EP2 OUT & EP3 IN (44100 Hz)
        assertNotNull(dev.handleControlRequest(0x22, UsbAudioDevice.UAC_SET_CUR, 0x0100, 0x02, 3,
            new byte[] { 0x44, (byte) 0xAC, 0x00 }));
        assertEquals(44100, dev.getPlaybackSampleRate());
        byte[] rateRead = dev.handleControlRequest(0xA2, UsbAudioDevice.UAC_GET_CUR, 0x0100, 0x02, 3, null);
        assertEquals(44100, (rateRead[0] & 0xFF) | ((rateRead[1] & 0xFF) << 8) | ((rateRead[2] & 0xFF) << 16));

        assertNotNull(dev.handleControlRequest(0x22, UsbAudioDevice.UAC_SET_CUR, 0x0100, 0x83, 3,
            new byte[] { 0x44, (byte) 0xAC, 0x00 }));
        assertEquals(44100, dev.getCaptureSampleRate());
        // Verify 44.1 kHz Bresenham framing produces exact 441 frames over 10 ms (1764 bytes stereo)
        int totalCapBytes = 0;
        for (int ms = 0; ms < 10; ms++) {
            byte[] pkt = dev.handleIsochIn(UsbAudioDevice.EP_CAPTURE_IN_DCI, 196);
            assertTrue("Each 44.1k stereo 1ms packet must be 176 or 180 B, got " + pkt.length,
                pkt.length == 176 || pkt.length == 180);
            totalCapBytes += pkt.length;
        }
        assertEquals("10 ms @ 44.1 kHz stereo must total exact 441 frames = 1764 bytes", 1764, totalCapBytes);

        ch.close();
    }

    // -------------------------------------------------------------------------
    // 2. xHCI Port 3 Hot-Plug, TRB_ISOCH Pacing, STOP_ENDPOINT, SET_TR_DEQUEUE, Snapshot
    // -------------------------------------------------------------------------

    @Test
    public void testXhciIsochPlaybackCapturePacingStopDequeueHotplugAndSnapshot() throws Exception {
        RamMemory ram = new RamMemory(256 * 1024);
        PlicDevice plic = new PlicDevice();
        PhysicalBus bus = new PhysicalBus(ram);
        PciEcamHostBridge bridge = new PciEcamHostBridge(plic);
        XhciUsbPciDevice xhci = new XhciUsbPciDevice(ram);
        bridge.attachDevice(SLOT, xhci);
        bus.registerDevice(bridge);
        bus.registerDevice(bridge.getMmioWindow());

        final long[] fakeNow = new long[] { 100_000_000L };
        xhci.setNanoClockForTest(new XhciUsbPciDevice.NanoClock() {

            @Override
            public long nanoTime() {
                return fakeNow[0];
            }
        });

        // Map BAR0 & start controller
        bus.write32(ECAM + ((long) SLOT << 15) + PciDevice.REG_BAR0, (int) BAR0);
        bus.write16(ECAM + ((long) SLOT << 15) + PciDevice.REG_COMMAND,
            PciDevice.CMD_MEM_SPACE | PciDevice.CMD_BUS_MASTER);
        bus.write32(BAR0 + XhciUsbPciDevice.OP_USBCMD, XhciUsbPciDevice.USBCMD_HCRST);
        bus.write32(BAR0 + XhciUsbPciDevice.OP_CONFIG, XhciUsbPciDevice.MAX_SLOTS);
        bus.write64(BAR0 + XhciUsbPciDevice.OP_DCBAAP_LO, DCBAA);
        ram.write64(DCBAA + 8L, OUT_CTX_S1);
        bus.write64(BAR0 + XhciUsbPciDevice.OP_CRCR_LO, CMD_RING | XhciUsbPciDevice.CRCR_RCS);
        ram.write64(ERST, EVT_RING);
        ram.write32(ERST + 8L, EVT_RING_SIZE);
        bus.write32(BAR0 + XhciUsbPciDevice.RT_IR0_ERSTSZ, 1);
        bus.write64(BAR0 + XhciUsbPciDevice.RT_IR0_ERDP_LO, EVT_RING);
        bus.write64(BAR0 + XhciUsbPciDevice.RT_IR0_ERSTBA_LO, ERST);
        bus.write32(BAR0 + XhciUsbPciDevice.RT_IR0_IMAN, XhciUsbPciDevice.IMAN_IE | XhciUsbPciDevice.IMAN_IP);
        bus.write32(BAR0 + XhciUsbPciDevice.OP_USBCMD, XhciUsbPciDevice.USBCMD_RS | XhciUsbPciDevice.USBCMD_INTE);

        // Sound Card absent -> Port 3 MUST be disconnected (PORTSC_CCS == 0)
        long p3Reg = BAR0 + XhciUsbPciDevice.OP_PORTS_BASE + 2L * XhciUsbPciDevice.PORT_REG_STRIDE;
        assertEquals("Port 3 must be empty when Sound Card is absent", 0,
            bus.read32(p3Reg) & XhciUsbPciDevice.PORTSC_CCS);

        // Drain initial Port 1 & 2 PSC events
        EventCursor evCur = new EventCursor(ram, bus);
        evCur.drainAll();

        // Hot-attach Sound Card -> UsbAudioDevice on Port 3 -> PORTSC_CCS | CSC + EVT_PORT_STATUS_CHANGE!
        AudioHostChannel ch = new AudioHostChannel();
        UsbAudioDevice usbAudio = new UsbAudioDevice(ch);
        assertTrue(xhci.attachAudioDevice(usbAudio, false));
        assertTrue(xhci.poll());
        int p3Val = bus.read32(p3Reg);
        assertTrue((p3Val & XhciUsbPciDevice.PORTSC_CCS) != 0);
        assertTrue((p3Val & XhciUsbPciDevice.PORTSC_CSC) != 0);
        assertEquals(XhciUsbPciDevice.SPEED_FULL, (p3Val >>> XhciUsbPciDevice.PORTSC_SPEED_SHIFT) & 0xF);
        long[] pscEv = evCur.pop();
        assertNotNull(pscEv);
        assertEquals(XhciUsbPciDevice.EVT_PORT_STATUS_CHANGE, ((int) pscEv[2] >>> 10) & 0x3F);
        assertEquals(XhciUsbPciDevice.PORT_AUDIO, (int) ((pscEv[0] >>> 24) & 0xFF));
        evCur.ack();

        // Reset Port 3, Enable Slot 1, Address Device, Configure EP2 OUT (DCI 4) & EP3 IN (DCI 7)
        bus.write32(p3Reg, XhciUsbPciDevice.PORTSC_CSC);
        bus.write32(p3Reg, XhciUsbPciDevice.PORTSC_PR);
        bus.write32(p3Reg, XhciUsbPciDevice.PORTSC_PRC);
        evCur.drainAll();

        int cmdIdx = 0;
        writeTrb(ram, CMD_RING, cmdIdx++, 0L, 0, (XhciUsbPciDevice.CMD_ENABLE_SLOT << 10) | 1);
        bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE, 0);
        long[] ev = evCur.pop();
        int slotId = ((int) ev[2] >>> 24) & 0xFF;
        assertEquals(1, slotId);
        evCur.ack();

        // Address Device (Port 3)
        zeroMem(ram, INPUT_CTX, 0x200);
        ram.write32(INPUT_CTX + 4L, (1 << 0) | (1 << 1));
        ram.write32(INPUT_CTX + 0x20L, (1 << 27) | (XhciUsbPciDevice.SPEED_FULL << 20));
        ram.write32(INPUT_CTX + 0x24L, XhciUsbPciDevice.PORT_AUDIO << 16);
        ram.write32(INPUT_CTX + 0x44L, (64 << 16) | (XhciUsbPciDevice.EP_TYPE_CONTROL << 3) | (3 << 1));
        ram.write64(INPUT_CTX + 0x48L, EP0_RING | 1L);
        writeTrb(ram, CMD_RING, cmdIdx++, INPUT_CTX, 0,
            (slotId << 24) | (XhciUsbPciDevice.CMD_ADDRESS_DEVICE << 10) | 1);
        bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE, 0);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) evCur.pop()[1] >>> 24) & 0xFF);
        evCur.ack();

        // Configure Endpoint: DCI 4 (Isoch OUT, MPS=196) + DCI 7 (Isoch IN, MPS=196)
        zeroMem(ram, INPUT_CTX, 0x200);
        ram.write32(INPUT_CTX + 4L, (1 << 0) | (1 << UsbAudioDevice.EP_PLAYBACK_OUT_DCI)
            | (1 << UsbAudioDevice.EP_CAPTURE_IN_DCI));
        ram.write32(INPUT_CTX + 0x20L, (7 << 27) | (XhciUsbPciDevice.SPEED_FULL << 20));
        ram.write32(INPUT_CTX + 0x24L, XhciUsbPciDevice.PORT_AUDIO << 16);
        long ep4Ctx = INPUT_CTX + 0x20L + (long) UsbAudioDevice.EP_PLAYBACK_OUT_DCI * 0x20L;
        ram.write32(ep4Ctx + 4L, (196 << 16) | (XhciUsbPciDevice.EP_TYPE_ISOCH_OUT << 3));
        ram.write64(ep4Ctx + 8L, EP2_OUT_RING | 1L);
        long ep7Ctx = INPUT_CTX + 0x20L + (long) UsbAudioDevice.EP_CAPTURE_IN_DCI * 0x20L;
        ram.write32(ep7Ctx + 4L, (196 << 16) | (XhciUsbPciDevice.EP_TYPE_ISOCH_IN << 3));
        ram.write64(ep7Ctx + 8L, EP3_IN_RING | 1L);
        writeTrb(ram, CMD_RING, cmdIdx++, INPUT_CTX, 0,
            (slotId << 24) | (XhciUsbPciDevice.CMD_CONFIGURE_ENDPOINT << 10) | 1);
        bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE, 0);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) evCur.pop()[1] >>> 24) & 0xFF);
        evCur.ack();

        // Activate UAC 1.0 streams via EP0 SET_CONFIGURATION(1), SET_INTERFACE(1,1), SET_INTERFACE(2,2)
        int ep0Idx = 0;
        ep0Idx = sendControlNoData(ram, bus, slotId, EP0_RING, ep0Idx, 0x00, 0x09, 1, 0, evCur);
        ep0Idx = sendControlNoData(ram, bus, slotId, EP0_RING, ep0Idx, 0x01, 0x0B, 1, 1, evCur);
        ep0Idx = sendControlNoData(ram, bus, slotId, EP0_RING, ep0Idx, 0x01, 0x0B, 2, 2, evCur);
        assertTrue(xhci.isAudioReady());
        assertTrue(ch.isPlaybackActive());
        assertTrue(ch.isCaptureActive());

        // Queue 4 chained Isoch OUT TDs (each 192 B = 48 stereo frames split across 96+96 B Isoch+Normal + EventData)
        byte[] pcm1ms = new byte[192];
        for (int i = 0; i < 48; i++) {
            short l = (short) (3000 + i * 10);
            short r = (short) (-3000 - i * 10);
            pcm1ms[i * 4] = (byte) (l & 0xFF);
            pcm1ms[i * 4 + 1] = (byte) ((l >>> 8) & 0xFF);
            pcm1ms[i * 4 + 2] = (byte) (r & 0xFF);
            pcm1ms[i * 4 + 3] = (byte) ((r >>> 8) & 0xFF);
        }
        ram.writeBytes(DATA_BUF, pcm1ms, 0, 96);
        ram.writeBytes(DATA_BUF + 96L, pcm1ms, 96, 96);

        int outIdx = 0;
        for (int td = 0; td < 4; td++) {
            // TRB_ISOCH (SIA=1, CHAIN=1, 96 B) -> TRB_NORMAL (CHAIN=1, 96 B) -> TRB_EVENT_DATA (IOC=1)
            writeTrb(ram, EP2_OUT_RING, outIdx++, DATA_BUF, 96,
                XhciUsbPciDevice.TRB_ISOCH_SIA | (XhciUsbPciDevice.TRB_ISOCH << 10) | XhciUsbPciDevice.TRB_CHAIN | 1);
            writeTrb(ram, EP2_OUT_RING, outIdx++, DATA_BUF + 96L, 96,
                (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_CHAIN | 1);
            writeTrb(ram, EP2_OUT_RING, outIdx++, 0xCAFE_0000L + td, 0,
                (XhciUsbPciDevice.TRB_EVENT_DATA << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        }

        // Ring doorbell -> real-time pacing processes EXACTLY 1 ms immediately, leaving 3 TDs parked!
        bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE + (long) slotId * 4L, UsbAudioDevice.EP_PLAYBACK_OUT_DCI);
        assertEquals("1 ms real-time pacing must process exactly 1 TD on initial doorbell", 1L,
            xhci.getIsochOutCompleted());
        long[] edEv = evCur.pop();
        assertNotNull(edEv);
        assertEquals(0xCAFE_0000L, edEv[0]);
        assertEquals(192, (int) (edEv[1] & 0x00FF_FFFFL));
        assertTrue((edEv[2] & XhciUsbPciDevice.TRB_ED) != 0);
        evCur.ack();

        // Advance clock by 3 ms -> poll completes remaining 3 TDs cleanly!
        fakeNow[0] += 3L * XhciUsbPciDevice.ISOCH_FRAME_NANOS;
        assertTrue(xhci.poll());
        assertEquals(4L, xhci.getIsochOutCompleted());
        assertEquals(4 * 48, ch.availablePlaybackFrames());
        evCur.drainAll();

        // Isoch IN Capture (EP3 IN, DCI 7): push known stereo PCM into AudioHostChannel -> submit 196 B Isoch IN TRB
        // Verify guest receives exact 192 B + COMP_SHORT_PACKET (residual = 4)!
        short[] capSrc = new short[48 * 2];
        for (int i = 0; i < 48; i++) {
            capSrc[i * 2] = (short) (7000 + i);
            capSrc[i * 2 + 1] = (short) (-7000 - i);
        }
        assertEquals(48, ch.pushCaptureFrames(capSrc, 0, 48, 2));

        int inIdx = 0;
        writeTrb(ram, EP3_IN_RING, inIdx++, DATA_BUF2, 196,
            XhciUsbPciDevice.TRB_ISOCH_SIA | (XhciUsbPciDevice.TRB_ISOCH << 10) | XhciUsbPciDevice.TRB_IOC
                | XhciUsbPciDevice.TRB_ISP | 1);
        // Also queue a second parked TD so we can test STOP_ENDPOINT -> COMP_STOPPED + SET_TR_DEQUEUE!
        writeTrb(ram, EP3_IN_RING, inIdx++, DATA_BUF2 + 256L, 196,
            XhciUsbPciDevice.TRB_ISOCH_SIA | (XhciUsbPciDevice.TRB_ISOCH << 10) | XhciUsbPciDevice.TRB_IOC
                | XhciUsbPciDevice.TRB_ISP | 1);

        bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE + (long) slotId * 4L, UsbAudioDevice.EP_CAPTURE_IN_DCI);
        assertEquals(1L, xhci.getIsochInCompleted());
        long[] inEv = evCur.pop();
        assertNotNull(inEv);
        assertEquals("192 B into 196 B buffer must emit COMP_SHORT_PACKET", XhciUsbPciDevice.COMP_SHORT_PACKET,
            ((int) inEv[1] >>> 24) & 0xFF);
        assertEquals("Residual must be 196 - 192 = 4", 4, (int) (inEv[1] & 0x00FF_FFFFL));
        assertEquals(7000, (short) ram.read16(DATA_BUF2));
        assertEquals(-7000, (short) ram.read16(DATA_BUF2 + 2L));
        evCur.ack();

        // STOP_ENDPOINT on EP3 IN while 2nd TD is parked -> emits COMP_STOPPED followed by CMD_STOP_ENDPOINT SUCCESS!
        writeTrb(ram, CMD_RING, cmdIdx++, 0L, 0,
            (slotId << 24) | (UsbAudioDevice.EP_CAPTURE_IN_DCI << 16) | (XhciUsbPciDevice.CMD_STOP_ENDPOINT << 10) | 1);
        bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE, 0);
        long[] stopTrbEv = evCur.pop();
        long[] stopCmdEv = evCur.pop();
        assertNotNull(stopTrbEv);
        assertNotNull(stopCmdEv);
        assertEquals(XhciUsbPciDevice.EVT_TRANSFER, ((int) stopTrbEv[2] >>> 10) & 0x3F);
        assertEquals(XhciUsbPciDevice.COMP_STOPPED, ((int) stopTrbEv[1] >>> 24) & 0xFF);
        assertEquals(XhciUsbPciDevice.EVT_COMMAND_COMPLETION, ((int) stopCmdEv[2] >>> 10) & 0x3F);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) stopCmdEv[1] >>> 24) & 0xFF);
        evCur.ack();

        // SET_TR_DEQUEUE skips parked TD cleanly
        long newDeq = EP3_IN_RING + (long) inIdx * 16L;
        writeTrb(ram, CMD_RING, cmdIdx++, newDeq | 1L, 0,
            (slotId << 24) | (UsbAudioDevice.EP_CAPTURE_IN_DCI << 16) | (XhciUsbPciDevice.CMD_SET_TR_DEQUEUE << 10)
                | 1);
        bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE, 0);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) evCur.pop()[1] >>> 24) & 0xFF);
        evCur.ack();

        // Snapshot save/load roundtrip preserves UsbAudioDevice state!
        NBTTagCompound snap = new NBTTagCompound();
        xhci.saveState(snap);
        assertTrue("Snapshot must contain xhciAudio tag", snap.hasKey("xhciAudio"));

        AudioHostChannel ch2 = new AudioHostChannel();
        UsbAudioDevice usbAudio2 = new UsbAudioDevice(ch2);
        XhciUsbPciDevice restored = new XhciUsbPciDevice(ram);
        restored.attachAudioDevice(usbAudio2, false);
        restored.loadState(snap);
        assertTrue(usbAudio2.isConfigured());
        assertEquals(1, usbAudio2.getPlaybackAlt());
        assertEquals(2, usbAudio2.getCaptureAlt());
        assertTrue(ch2.isPlaybackActive());
        assertTrue(ch2.isCaptureActive());

        // Hot-detach Sound Card -> Port 3 CCS clears + EVT_PORT_STATUS_CHANGE emitted
        assertNotNull(xhci.detachAudioDevice(false));
        assertTrue(xhci.poll());
        assertEquals(0, bus.read32(p3Reg) & XhciUsbPciDevice.PORTSC_CCS);
        assertTrue((bus.read32(p3Reg) & XhciUsbPciDevice.PORTSC_CSC) != 0);
        long[] detEv = evCur.pop();
        assertNotNull(detEv);
        assertEquals(XhciUsbPciDevice.EVT_PORT_STATUS_CHANGE, ((int) detEv[2] >>> 10) & 0x3F);
        assertEquals(XhciUsbPciDevice.PORT_AUDIO, (int) ((detEv[0] >>> 24) & 0xFF));

        ch2.close();
        ch.close();
    }

    // -------------------------------------------------------------------------
    // 3. LIVE ALPINE LINUX 3.25 EDK II PROOF (/tmp/ copy deleted in finally!)
    //    - Cold boot EDK II PCIe with Sound Card installed -> OpenRC hwdrivers
    //      auto-loads snd-usb-audio WITHOUT manual modprobe, exposes 6 ALSA mixer
    //      controls with 0 FU2/FU5 SET_RES stalls, plays real 440 Hz stereo PCM
    //      into UsbAudioDevice -> AudioHostChannel (maxAmp > 10000), passes live
    //      hot-unplug + hot-replug, jitFallbackSteps == 0!
    // -------------------------------------------------------------------------

    @Test
    public void testLiveAlpine325UsbAudioDetectionAndHotplug() throws Exception {
        Assume.assumeTrue("Real Alpine .svhd required at " + REAL_ALPINE_SVHD, REAL_ALPINE_SVHD.isFile());
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        String rootAddr = "hdd-alpine-audio-" + shortUuid();
        File ocDir = new File(tempDir, "opencomputers");
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.mkdirs());
        File rootOcDir = new File(ocDir, rootAddr);
        assertTrue(rootOcDir.mkdirs());
        File rootSvhd = new File(disksDir, rootAddr + ".svhd");

        RiscVArchitecture arch = null;
        try {
            // Copy Alpine .svhd into /tmp/ (deleted in finally; NEVER touch original!).
            Files.copy(REAL_ALPINE_SVHD.toPath(), rootSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
            long rootCapacity;
            try (SparseDiskBlockBackend probe = new SparseDiskBlockBackend(rootSvhd, 512L * 1024L * 1024L, true)) {
                rootCapacity = probe.getSizeBytes();
            }

            SoundCardEnvironment soundCard = new SoundCardEnvironment(null);
            SimVmEnv env = new SimVmEnv("vm-alpine-audio-" + shortUuid(), edk2Magic());
            env.addHostFilesystem(rootAddr, rootOcDir, rootCapacity, "alpine-root");
            env.addGenericComponent("sound-card-1", SoundCardEnvironment.COMPONENT_NAME, soundCard);

            arch = env.createArch(256L * 1024L * 1024L);
            arch.setDecoupledCpuModeForTest(Boolean.TRUE);
            assertTrue(arch.initialize());
            bootIntoEdk2(arch);

            assertNotNull("USB Audio must attach on Port 3 when Sound Card is installed", arch.getUsbAudioDevice());
            assertNull("VirtIO-Sound must NOT duplicate in PCIe mode", arch.getVirtioSoundDevice());

            RiscVArchitecture.AudioDiagnostics audioDiag = arch.getAudioDiagnostics();
            assertNotNull("Analyzer AudioDiagnostics must be present with Sound Card", audioDiag);
            assertEquals("UAC 1.0 (USB Port 3)", audioDiag.getBackend());
            assertTrue(audioDiag.isReady());

            final StringBuilder serial = new StringBuilder();
            arch.setUartTxObserverForTest(new RiscVArchitecture.UartTxObserver() {

                @Override
                public void onUartTx(byte[] bytes) {
                    synchronized (serial) {
                        serial.append(new String(bytes, StandardCharsets.ISO_8859_1));
                    }
                }
            });

            boolean loggedIn = VirtioSoundDeviceTest.bootAlpineOpenRcAndLoginRoot(arch, serial, 90_000L);
            assertTrue("Alpine 3.25 EDK II must reach root shell:\n" + tailSync(serial, 2500), loggedIn);

            // Run real OpenRC sysinit (mdev + hwdrivers modalias auto-load, ZERO manual modprobe!)
            String probeOut = VirtioSoundDeviceTest.runAlpineDecoupledCmd(
                arch,
                serial,
                "mount -t proc proc /proc 2>/dev/null; mount -t sysfs sysfs /sys 2>/dev/null; "
                    + "mount -t devtmpfs devtmpfs /dev 2>/dev/null; mount -t tmpfs tmpfs /run 2>/dev/null; "
                    + "/sbin/openrc sysinit 2>&1; sleep 0.6; "
                    + "echo USB_PIDS=$(cat /sys/bus/usb/devices/*/idProduct 2>/dev/null | tr '\\n' ' '); "
                    + "echo ---CARDS---; cat /proc/asound/cards 2>&1; "
                    + "echo ---STREAM0---; cat /proc/asound/card0/stream0 2>&1; "
                    + "echo ---DMESG---; dmesg | grep -iE 'usb|audio|snd|xhci' | tail -n 25",
                "ALPINE_AUDIO_DONE",
                35_000L);

            assertTrue("Linux must enumerate USB Audio PID 0003:\n" + probeOut, probeOut.contains("0003"));
            assertTrue("OpenRC hwdrivers must auto-load snd-usb-audio WITHOUT manual modprobe:\n" + probeOut,
                probeOut.contains("OC-RISCV USB Audio") || probeOut.contains("USB-Audio"));
            assertTrue("ALSA stream0 must advertise Playback:\n" + probeOut, probeOut.contains("Playback:"));
            assertTrue("ALSA stream0 must advertise Capture:\n" + probeOut, probeOut.contains("Capture:"));
            assertTrue("ALSA stream0 must advertise S16_LE:\n" + probeOut, probeOut.contains("S16_LE"));
            assertTrue("ALSA stream0 must advertise 48000 Hz:\n" + probeOut, probeOut.contains("48000"));
            assertTrue("ALSA stream0 must advertise 44100 Hz:\n" + probeOut, probeOut.contains("44100"));
            assertTrue("UsbAudioDevice must be configured by Linux", arch.getUsbAudioDevice().isConfigured());
            long audioCtrl = arch.getUsbAudioDevice().getControlTransfers();
            long audioClassCtrl = arch.getUsbAudioDevice().getClassControlTransfers();
            long audioClassStalls = arch.getUsbAudioDevice().getClassStalledControlTransfers();
            assertTrue("snd-usb-audio must issue UAC class control transfers (FU2/FU5), got " + audioClassCtrl,
                audioClassCtrl > 0L);
            assertEquals("snd-usb-audio probe MUST have 0 FU2/FU5 UAC class stalls (SET_RES accepted!)",
                0L, audioClassStalls);

            // Upload RV64 ALSA probe -> verify 6 mixer controls + real 440 Hz stereo PCM playback!
            VirtioSoundDeviceTest.uploadAlsaProbeBinary(arch, serial);
            AudioHostChannel ch = arch.getAudioHostChannel();
            assertNotNull(ch);
            UUID tapId = UUID.randomUUID();
            ch.attachLocalDownlink(tapId);
            AudioDirectRingBuffer tapRing = AudioLocalBridge.getDownlink(tapId);
            assertNotNull(tapRing);

            final int[] playStats = new int[2]; // [frames, maxAmp]
            String playOut = VirtioSoundDeviceTest.runAlpineDecoupledCmdWithTap(
                arch, serial, "/tmp/a", "USB_PLAY_DONE", 25_000L, tapRing, playStats);
            assertTrue("snd-usb-audio must expose 6 ALSA mixer controls (CTL_COUNT=6):\n" + playOut,
                playOut.contains("CTL_COUNT=6"));
            assertTrue("ALSA USB Audio playback must succeed (PLAY_OK=5):\n" + playOut,
                playOut.contains("PLAY_OK=5"));
            long isochPkts = arch.getUsbAudioDevice().getPlaybackPackets();
            assertTrue("UsbAudioDevice must receive Isoch OUT packets (>= 200), got " + isochPkts, isochPkts >= 200L);
            assertTrue("AudioHostChannel must receive real 440 Hz stereo PCM (maxAmp > 10000), got maxAmp="
                + playStats[1] + " frames=" + playStats[0],
                playStats[1] > 10000 && playStats[0] >= 8000);

            // Live hot-unplug Sound Card -> verify Port 3 detaches cleanly & Linux removes ALSA card!
            env.removeComponent("sound-card-1");
            env.pushSignal("component_removed", "sound-card-1", SoundCardEnvironment.COMPONENT_NAME);
            stepOnce(arch);
            arch.syncHotplugPeripheralsOnServerThread();
            assertNull("Port 3 UsbAudioDevice must detach on Sound Card removal", arch.getUsbAudioDevice());

            String unplugOut = VirtioSoundDeviceTest.runAlpineDecoupledCmd(
                arch,
                serial,
                "sleep 0.5; echo AFTER_UNPLUG=$(cat /proc/asound/cards 2>&1)",
                "UNPLUG_DONE",
                20_000L);
            assertTrue("ALSA card must cleanly disappear after Sound Card hot-unplug:\n" + unplugOut,
                unplugOut.contains("no soundcards"));

            // Live hot-reinsert Sound Card -> verify Port 3 reattaches & Linux re-registers ALSA card!
            env.addGenericComponent("sound-card-1", SoundCardEnvironment.COMPONENT_NAME, soundCard);
            env.pushSignal("component_added", "sound-card-1", SoundCardEnvironment.COMPONENT_NAME);
            stepOnce(arch);
            arch.syncHotplugPeripheralsOnServerThread();
            assertNotNull("Port 3 UsbAudioDevice must reattach on Sound Card hot-reinsert", arch.getUsbAudioDevice());

            String replugOut = VirtioSoundDeviceTest.runAlpineDecoupledCmd(
                arch,
                serial,
                "sleep 0.8; echo AFTER_REPLUG=$(cat /proc/asound/cards 2>&1)",
                "REPLUG_DONE",
                20_000L);
            assertTrue("ALSA card must cleanly reappear after Sound Card hot-reinsert:\n" + replugOut,
                replugOut.contains("OC-RISCV USB Audio") || replugOut.contains("USB-Audio"));
            assertEquals("Replugged UsbAudioDevice must also have 0 UAC class stalls",
                0L, arch.getUsbAudioDevice().getClassStalledControlTransfers());

            NativeExecutionSession ns = arch.getNativeSession();
            assertNotNull(ns);
            assertEquals("TCG-JIT fallback steps MUST be 0 during live Alpine USB Audio proof!", 0L,
                ns.getJitFallbackSteps());
            System.out.printf(
                Locale.ROOT,
                "[LiveAlpineUsbAudio] PASS! EDK II auto-loaded snd-usb-audio (6 ALSA controls, 0 class stalls) + 440Hz playback (maxAmp=%d, %d frames, %d isoch pkts) + hot-unplug + hot-replug | audioCtrl=%d classCtrl=%d | jitSteps=%d | fb=0%n",
                playStats[1],
                playStats[0],
                isochPkts,
                audioCtrl,
                audioClassCtrl,
                ns.getJitExecSteps());
        } finally {
            if (arch != null) {
                arch.close();
            }
            deleteIfExists(rootSvhd);
        }
    }

    // -------------------------------------------------------------------------
    // 4. LIVE LIBERNT PROOF (/tmp/ copy deleted in finally!)
    //    - Boot LiberNT with Sound Card + FAT16 USB drive containing TEST440.WAV
    //    - Verify usbxhci.sys + usbccgp.sys + usbaudio.sys enumerate with 0 UAC stalls
    //    - Play real WAV via mplay32 -> verify real non-zero PCM streams into
    //      UsbAudioDevice -> AudioHostChannel -> AudioLocalBridge (maxAmp > 10000)
    //    - Verify playback transitions cleanly back to isPlaybackDtxIdle() == true
    //      (Bug #L1 fixed!) after WAV playback stops, jitFallbackSteps == 0!
    // -------------------------------------------------------------------------

    @Test
    public void testLiveLiberNtUsbAudioEnumeration() throws Exception {
        Assume.assumeTrue("Real LiberNT .svhd required at " + REAL_LIBERNT_SVHD, REAL_LIBERNT_SVHD.isFile());
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        String bootAddr = "hdd-libernt-audio-" + shortUuid();
        File ocDir = new File(tempDir, "opencomputers");
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.mkdirs());
        File bootOcDir = new File(ocDir, bootAddr);
        assertTrue(bootOcDir.mkdirs());
        File bootSvhd = new File(disksDir, bootAddr + ".svhd");

        // Build a read-only FAT16 USB drive in /tmp/ containing a 0.6s 440Hz stereo S16_LE WAV (amp 20000)
        byte[] wavBytes = buildTestWav440Hz(48000, 2, 28800, 20000);
        OcFloppyBlockBackend wavFloppy = new OcFloppyBlockBackend(
            new SingleFileReadOnlyOcFs("TEST440.WAV", wavBytes),
            "WAVDISK",
            true);

        RiscVArchitecture arch = null;
        try {
            // Copy LiberNT .svhd into /tmp/ (deleted in finally; NEVER touch original!).
            Files.copy(REAL_LIBERNT_SVHD.toPath(), bootSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
            long bootCapacity;
            try (SparseDiskBlockBackend probe = new SparseDiskBlockBackend(bootSvhd, 512L * 1024L * 1024L, true)) {
                bootCapacity = probe.getSizeBytes();
            }

            TileEntityScreenT4 screenT4 = new TileEntityScreenT4();
            screenT4.getBuffer()
                .setDisplayMode(ScreenT4Buffer.MODE_AUTO);
            screenT4.getBuffer()
                .setResolution(1024, 768);
            SoundCardEnvironment soundCard = new SoundCardEnvironment(null);

            SimVmEnv env = new SimVmEnv("vm-libernt-audio-" + shortUuid(), edk2Magic());
            env.addHostFilesystem(bootAddr, bootOcDir, bootCapacity, "libernt");
            env.addGenericComponent("gpu-1", "gpu", new DummyEnvironment());
            env.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4);
            env.addGenericComponent("sound-card-1", SoundCardEnvironment.COMPONENT_NAME, soundCard);

            arch = env.createArch(512L * 1024L * 1024L);
            arch.setDecoupledCpuModeForTest(Boolean.TRUE);
            assertTrue(arch.initialize());
            bootIntoEdk2(arch);

            XhciUsbPciDevice xhci = arch.getXhciUsb();
            PciEcamHostBridge pci = arch.getPciHost();
            UsbAudioDevice usbAudio = arch.getUsbAudioDevice();
            AudioHostChannel ch = arch.getAudioHostChannel();
            assertNotNull(xhci);
            assertNotNull(pci);
            assertNotNull("Sound Card must attach Port 3 UsbAudioDevice for LiberNT", usbAudio);
            assertNotNull(ch);

            // Attach FAT16 WAV USB drive on xHCI Port 4 so LiberNT assigns it a drive letter cleanly
            UsbMassStorageDevice wavUsb = new UsbMassStorageDevice(
                VirtioScsiDevice.TargetKind.FLOPPY,
                wavFloppy,
                "WAVDISK",
                "WAVDISK",
                "0004");
            assertTrue(xhci.attachPortDevice(XhciUsbPciDevice.STORAGE_PORT_START, wavUsb, false));

            // Tap AudioLocalBridge to verify real non-zero PCM flows end-to-end into singleplayer bridge!
            UUID tapId = UUID.randomUUID();
            ch.attachLocalDownlink(tapId);
            AudioDirectRingBuffer tapRing = AudioLocalBridge.getDownlink(tapId);
            assertNotNull(tapRing);

            final StringBuilder serial = new StringBuilder();
            arch.setUartTxObserverForTest(new RiscVArchitecture.UartTxObserver() {

                @Override
                public void onUartTx(byte[] bytes) {
                    synchronized (serial) {
                        serial.append(new String(bytes, StandardCharsets.ISO_8859_1));
                    }
                }
            });

            long t0 = System.nanoTime();
            long bootDeadline = t0 + 180_000_000_000L;
            long lastLog = t0;
            long modeSetNanos = 0L;
            int enterKicks = 0;
            boolean desktopReady = false;
            BochsDisplayPciDevice bochs = arch.getBochsDisplay();

            while (System.nanoTime() < bootDeadline) {
                ExecutionResult res = stepOnce(arch);
                assertFalse("LiberNT errored during boot with USB Audio: " + res, res instanceof ExecutionResult.Error);
                assertFalse("LiberNT shut down/BSOD rebooted during boot with USB Audio",
                    res instanceof ExecutionResult.Shutdown);
                if (arch.isEdk2PreOsActive() && enterKicks < 3) {
                    String screen = arch.getConsoleBridge()
                        .getScreenText();
                    if (screen.contains("Press any key") || screen.contains("Windows Boot Manager")
                        || screen.contains("Choose an operating system")) {
                        pushUartBytes(arch.getUart(), "\r".getBytes(StandardCharsets.US_ASCII));
                        enterKicks++;
                    }
                }
                long now = System.nanoTime();
                boolean hwReady = arch.isEdk2OsEntered() && xhci.isControllerRunning() && xhci.isKeyboardReady()
                    && xhci.isTabletReady() && usbAudio.isConfigured() && usbAudio.getClassControlTransfers() >= 6L
                    && wavUsb.getCompletedCommands() >= 2L;
                if (hwReady && modeSetNanos == 0L) {
                    modeSetNanos = now;
                    System.out.printf(
                        Locale.ROOT,
                        "[LiveLiberNtUsbAudio] HW+USB Audio ready in %dms: %dx%d classCtrl=%d classStalls=%d wavCmds=%d%n",
                        (now - t0) / 1_000_000L,
                        bochs != null ? bochs.getActiveWidth() : 0,
                        bochs != null ? bochs.getActiveHeight() : 0,
                        usbAudio.getClassControlTransfers(),
                        usbAudio.getClassStalledControlTransfers(),
                        wavUsb.getCompletedCommands());
                }
                if (hwReady) {
                    arch.syncT4DisplayOnServerThread();
                    int nonBlack = countNonBlackPixels(screenT4.getBuffer());
                    boolean oobeReady = tailSync(serial, 65536).contains("Storage expansion offered")
                        && nonBlack > 120_000;
                    boolean fallbackReady = nonBlack > 120_000 && (now - modeSetNanos) >= 90_000_000_000L;
                    if (oobeReady || fallbackReady) {
                        System.out.printf(
                            Locale.ROOT,
                            "[LiveLiberNtUsbAudio] Desktop ready in %dms: nonBlack=%d oobe=%s kbdRep=%d wavCmds=%d%n",
                            (now - t0) / 1_000_000L,
                            nonBlack,
                            oobeReady,
                            xhci.getKeyboardCompletedReports(),
                            wavUsb.getCompletedCommands());
                        desktopReady = true;
                        break;
                    }
                }
                if (now - lastLog >= 10_000_000_000L) {
                    lastLog = now;
                    arch.syncT4DisplayOnServerThread();
                    System.out.printf(
                        Locale.ROOT,
                        "[LiveLiberNtUsbAudio] +%ds os=%s run=%s kbd=%s tab=%s cfg=%s cls=%d nonBlack=%d wav=%d%n",
                        (now - t0) / 1_000_000_000L,
                        arch.isEdk2OsEntered(),
                        xhci.isControllerRunning(),
                        xhci.isKeyboardReady(),
                        xhci.isTabletReady(),
                        usbAudio.isConfigured(),
                        usbAudio.getClassControlTransfers(),
                        countNonBlackPixels(screenT4.getBuffer()),
                        wavUsb.getCompletedCommands());
                }
                Thread.sleep(15L);
            }
            long enumMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(
                "LiberNT usbxhci.sys + usbccgp.sys + usbaudio.sys + desktop MUST be ready (osEntered="
                    + arch.isEdk2OsEntered()
                    + " run=" + xhci.isControllerRunning()
                    + " kbd=" + xhci.isKeyboardReady()
                    + " tab=" + xhci.isTabletReady()
                    + " audioCfg=" + usbAudio.isConfigured()
                    + " classCtrl=" + usbAudio.getClassControlTransfers()
                    + " osMode=" + (bochs != null && bochs.isOsModeSet())
                    + " wavCmds=" + wavUsb.getCompletedCommands() + ")\nSerial tail:\n" + tailSync(serial, 1500),
                desktopReady);

            assertEquals("LiberNT usbaudio.sys MUST have 0 UAC class control stalls",
                0L, usbAudio.getClassStalledControlTransfers());

            // Wait 6 s so Explorer + LiberNT Setup finish settling, then open Run dialog via Win+R,
            // wait 5 s for Run to render, and click directly inside its unobstructed Open: box (150, 625).
            sleepAndDrainLiberNt(arch, ch, tapRing, null, 6_000L);
            sendWinR(arch, xhci);
            sleepAndDrainLiberNt(arch, ch, tapRing, null, 5_000L);
            xhci.pushMouseMovePixel(150, 625, 1024, 768);
            sleepAndDrainLiberNt(arch, ch, tapRing, null, 150L);
            xhci.pushMouseButton(0, true);
            sleepAndDrainLiberNt(arch, ch, tapRing, null, 120L);
            xhci.pushMouseButton(0, false);
            sleepAndDrainLiberNt(arch, ch, tapRing, null, 500L);

            // Type command to find TEST440.WAV on D..H and open it in LiberNT mplay32 (without /play
            // flags, since ReactOS mplay32 treats its entire command line as the media file path).
            typeAsciiSlow(arch, xhci,
                "cmd /c for %d in (D E F G H) do if exist %d:\\TEST440.WAV mplay32 %d:\\TEST440.WAV");
            sleepAndDrainLiberNt(arch, ch, tapRing, null, 200L);
            xhci.pushHidKey(0x28, true); // Enter
            sleepAndDrainLiberNt(arch, ch, tapRing, null, 80L);
            xhci.pushHidKey(0x28, false);
            System.out.printf(
                Locale.ROOT,
                "[LiveLiberNtUsbAudio] Sent Win+R mplay32 command (kbdRep=%d wavCmds=%d)%n",
                xhci.getKeyboardCompletedReports(),
                wavUsb.getCompletedCommands());

            // Wait for mplay32 to load TEST440.WAV, then trigger Play (Ctrl+P with retry, fallback Alt+P+Enter)
            int[] wavStats = new int[2]; // [frames, maxAmp]
            long playStartNanos = System.nanoTime();
            long playDeadline = playStartNanos + 30_000_000_000L;
            int kickStage = 0;
            boolean sawAudio = false;
            long lastPktCount = 0L;
            long lastPktChangeNanos = 0L;

            while (System.nanoTime() < playDeadline) {
                ExecutionResult res = stepOnce(arch);
                assertFalse("LiberNT crashed during WAV playback: " + res, res instanceof ExecutionResult.Error);
                assertFalse("LiberNT BSOD/rebooted during WAV playback", res instanceof ExecutionResult.Shutdown);
                drainHostAndTap(ch, tapRing, wavStats);

                long pkts = usbAudio.getPlaybackPackets();
                long now = System.nanoTime();
                if (pkts != lastPktCount) {
                    lastPktCount = pkts;
                    lastPktChangeNanos = now;
                }
                if (!sawAudio && pkts >= 100L && wavStats[1] > 10000) {
                    sawAudio = true;
                }
                if (!sawAudio && pkts == 0L) {
                    long elapsedMs = (now - playStartNanos) / 1_000_000L;
                    if (kickStage == 0 && elapsedMs >= 4_000L) {
                        kickStage = 1;
                        // Ctrl+P starts playback in ReactOS/LiberNT mplay32
                        xhci.pushHidKey(0xE0, true);
                        sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 80L);
                        xhci.pushHidKey(0x13, true);
                        sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 80L);
                        xhci.pushHidKey(0x13, false);
                        sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 60L);
                        xhci.pushHidKey(0xE0, false);
                    } else if (kickStage == 1 && elapsedMs >= 9_000L) {
                        kickStage = 2;
                        // Retry Ctrl+P once mplay32 finishes opening TEST440.WAV on slower hosts
                        xhci.pushHidKey(0xE0, true);
                        sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 80L);
                        xhci.pushHidKey(0x13, true);
                        sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 80L);
                        xhci.pushHidKey(0x13, false);
                        sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 60L);
                        xhci.pushHidKey(0xE0, false);
                    } else if (kickStage == 2 && elapsedMs >= 14_000L) {
                        kickStage = 3;
                        // Fallback: Alt+P -> Enter (Play menu -> Play)
                        xhci.pushHidKey(0xE2, true);
                        sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 80L);
                        xhci.pushHidKey(0x13, true);
                        sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 80L);
                        xhci.pushHidKey(0x13, false);
                        sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 60L);
                        xhci.pushHidKey(0xE2, false);
                        sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 400L);
                        xhci.pushHidKey(0x28, true);
                        sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 80L);
                        xhci.pushHidKey(0x28, false);
                    } else if (kickStage == 3 && elapsedMs >= 18_000L) {
                        kickStage = 4;
                        // Fallback 2: click Play toolbar button directly
                        xhci.pushMouseMovePixel(172, 255, 1024, 768);
                        sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 150L);
                        xhci.pushMouseButton(0, true);
                        sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 120L);
                        xhci.pushMouseButton(0, false);
                    }
                }
                // Once WAV finished streaming and stayed quiet for >= 600 ms, check DTX idle transition!
                if (sawAudio && lastPktChangeNanos != 0L && (now - lastPktChangeNanos) >= 600_000_000L
                    && ch.availablePlaybackFrames() == 0) {
                    break;
                }
                Thread.sleep(10L);
            }

            assertTrue(
                "LiberNT mplay32 MUST stream real non-zero TEST440.WAV PCM into UsbAudioDevice -> AudioHostChannel -> AudioLocalBridge (pkts="
                    + usbAudio.getPlaybackPackets() + " frames=" + wavStats[0] + " maxAmp=" + wavStats[1]
                    + " pbAlt=" + usbAudio.getPlaybackAlt() + " kbdRep=" + xhci.getKeyboardCompletedReports()
                    + " wavCmds=" + wavUsb.getCompletedCommands() + ")\nSerial tail:\n" + tailSync(serial, 2500),
                sawAudio);

            // Drain any remaining frames and wait up to 500 ms so wall-clock idle timeout (250 ms) triggers cleanly!
            sleepAndDrainLiberNt(arch, ch, tapRing, wavStats, 500L);
            assertTrue(
                "After LiberNT WAV playback stops (even without SET_INTERFACE(1,0)), AudioHostChannel MUST return to isPlaybackDtxIdle()==true (Bug #L1 fix!)",
                ch.isPlaybackDtxIdle());
            assertEquals("Idle playback RMS must clear to 0 after LiberNT WAV finishes",
                0.0f, ch.getLastPlaybackRms(), 1e-6f);

            NativeExecutionSession ns = arch.getNativeSession();
            assertNotNull(ns);
            assertEquals("TCG-JIT fallback steps MUST be 0 during live LiberNT WAV playback proof!", 0L,
                ns.getJitFallbackSteps());
            assertEquals("Zero undecoded PCI MMIO accesses expected", 0L, pci.getUndecodedMmioAccesses());
            System.out.printf(
                Locale.ROOT,
                "[LiveLiberNtUsbAudio] PASS! usbxhci+usbccgp+usbaudio enum in %dms (0 class stalls) + mplay32 TEST440.WAV (pkts=%d, frames=%d, maxAmp=%d, dtxIdleAfter=true) | audioCtrlXfers=%d classCtrlXfers=%d | jitSteps=%d | fb=0%n",
                enumMs,
                usbAudio.getPlaybackPackets(),
                wavStats[0],
                wavStats[1],
                usbAudio.getControlTransfers(),
                usbAudio.getClassControlTransfers(),
                ns.getJitExecSteps());
        } finally {
            if (arch != null) {
                arch.close();
            }
            wavFloppy.close();
            deleteIfExists(bootSvhd);
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static byte[] buildTestWav440Hz(int sampleRate, int channels, int frameCount, int amplitude) {
        int dataBytes = frameCount * channels * 2;
        byte[] wav = new byte[44 + dataBytes];
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, wav, 0, 4);
        putLe32(wav, 4, 36 + dataBytes);
        System.arraycopy("WAVE".getBytes(StandardCharsets.US_ASCII), 0, wav, 8, 4);
        System.arraycopy("fmt ".getBytes(StandardCharsets.US_ASCII), 0, wav, 12, 4);
        putLe32(wav, 16, 16); // PCM fmt chunk size
        putLe16(wav, 20, 1); // PCM format
        putLe16(wav, 22, channels);
        putLe32(wav, 24, sampleRate);
        putLe32(wav, 28, sampleRate * channels * 2); // byteRate
        putLe16(wav, 32, channels * 2); // blockAlign
        putLe16(wav, 34, 16); // bitsPerSample
        System.arraycopy("data".getBytes(StandardCharsets.US_ASCII), 0, wav, 36, 4);
        putLe32(wav, 40, dataBytes);
        int off = 44;
        for (int f = 0; f < frameCount; f++) {
            short s = (short) Math.round(amplitude * Math.sin(2.0 * Math.PI * 440.0 * (f / (double) sampleRate)));
            for (int c = 0; c < channels; c++) {
                wav[off++] = (byte) (s & 0xFF);
                wav[off++] = (byte) ((s >>> 8) & 0xFF);
            }
        }
        return wav;
    }

    private static void putLe16(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putLe32(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static int countNonBlackPixels(ScreenT4Buffer buf) {
        int count = 0;
        int w = buf.getWidth();
        int h = buf.getHeight();
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                if ((buf.getPixel(x, y) & 0x00FF_FFFF) != 0) {
                    count++;
                }
            }
        }
        return count;
    }

    private static void drainHostAndTap(AudioHostChannel ch, AudioDirectRingBuffer tapRing, int[] wavStats) {
        short[] hostDiscard = new short[2048 * 2];
        while (ch.availablePlaybackFrames() > 0) {
            int got = ch.readPlaybackFrames(hostDiscard, 0, Math.min(2048, ch.availablePlaybackFrames()));
            if (got <= 0) {
                break;
            }
        }
        if (tapRing != null) {
            if (wavStats != null) {
                VirtioSoundDeviceTest.drainTapStats(tapRing, hostDiscard, wavStats);
            } else {
                tapRing.clear();
            }
        }
    }

    private static void sleepAndDrainLiberNt(RiscVArchitecture arch, AudioHostChannel ch,
        AudioDirectRingBuffer tapRing, int[] wavStats, long durationMs) throws InterruptedException {
        long end = System.nanoTime() + durationMs * 1_000_000L;
        while (System.nanoTime() < end) {
            ExecutionResult res = stepOnce(arch);
            assertFalse("LiberNT errored: " + res, res instanceof ExecutionResult.Error);
            assertFalse("LiberNT shut down unexpectedly", res instanceof ExecutionResult.Shutdown);
            drainHostAndTap(ch, tapRing, wavStats);
            Thread.sleep(10L);
        }
    }

    private static void sendWinR(RiscVArchitecture arch, XhciUsbPciDevice xhci) throws InterruptedException {
        xhci.pushHidKey(0xE3, true); // Left Win
        stepOnce(arch);
        Thread.sleep(60L);
        xhci.pushHidKey(0x15, true); // 'r'
        stepOnce(arch);
        Thread.sleep(60L);
        xhci.pushHidKey(0x15, false);
        stepOnce(arch);
        Thread.sleep(60L);
        xhci.pushHidKey(0xE3, false);
        stepOnce(arch);
    }

    private static void typeAsciiSlow(RiscVArchitecture arch, XhciUsbPciDevice xhci, String text)
        throws InterruptedException {
        for (int i = 0; i < text.length(); i++) {
            xhci.pushAsciiChar(text.charAt(i));
            stepOnce(arch);
            Thread.sleep(25L);
        }
    }

    private static final class SingleFileReadOnlyOcFs implements FileSystem {

        private final String fileName;
        private final byte[] fileBytes;
        private Handle activeHandle;

        SingleFileReadOnlyOcFs(String fileName, byte[] fileBytes) {
            this.fileName = fileName;
            this.fileBytes = fileBytes;
        }

        private boolean matches(String path) {
            if (path == null) {
                return false;
            }
            String p = path.startsWith("/") ? path.substring(1) : path;
            return fileName.equalsIgnoreCase(p);
        }

        @Override
        public boolean isReadOnly() {
            return true;
        }

        @Override
        public long spaceTotal() {
            return 512L * 1024L;
        }

        @Override
        public long spaceUsed() {
            return fileBytes.length;
        }

        @Override
        public boolean exists(String path) {
            return path != null && ("/".equals(path) || "".equals(path) || matches(path));
        }

        @Override
        public long size(String path) {
            return matches(path) ? fileBytes.length : 0L;
        }

        @Override
        public boolean isDirectory(String path) {
            return path == null || "".equals(path) || "/".equals(path);
        }

        @Override
        public long lastModified(String path) {
            return 0L;
        }

        @Override
        public String[] list(String path) {
            return isDirectory(path) ? new String[] { fileName } : new String[0];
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
            if (mode != Mode.Read || !matches(path)) {
                return -1;
            }
            activeHandle = new Handle() {

                private int pos;

                @Override
                public long position() {
                    return pos;
                }

                @Override
                public long length() {
                    return fileBytes.length;
                }

                @Override
                public void close() {
                    activeHandle = null;
                }

                @Override
                public int read(byte[] into) {
                    if (pos >= fileBytes.length) {
                        return -1;
                    }
                    int n = Math.min(into.length, fileBytes.length - pos);
                    System.arraycopy(fileBytes, pos, into, 0, n);
                    pos += n;
                    return n;
                }

                @Override
                public long seek(long to) {
                    pos = (int) Math.max(0L, Math.min((long) fileBytes.length, to));
                    return pos;
                }

                @Override
                public void write(byte[] value) {}
            };
            return 1;
        }

        @Override
        public Handle getHandle(int handle) {
            return (handle == 1) ? activeHandle : null;
        }

        @Override
        public void close() {}

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
    }

    private static final class EventCursor {

        final RamMemory ram;
        final PhysicalBus bus;
        int idx;
        boolean cycle = true;

        EventCursor(RamMemory ram, PhysicalBus bus) {
            this.ram = ram;
            this.bus = bus;
        }

        long[] pop() throws Exception {
            long addr = EVT_RING + (long) idx * 16L;
            int ctrl = ram.read32(addr + 12L);
            if (((ctrl & 1) != 0) != cycle) {
                return null;
            }
            long param = ram.read64(addr);
            int status = ram.read32(addr + 8L);
            idx++;
            if (idx >= EVT_RING_SIZE) {
                idx = 0;
                cycle = !cycle;
            }
            return new long[] { param, status & 0xFFFF_FFFFL, ctrl & 0xFFFF_FFFFL };
        }

        void ack() throws Exception {
            bus.write32(BAR0 + XhciUsbPciDevice.OP_USBSTS, XhciUsbPciDevice.USBSTS_EINT);
            bus.write32(BAR0 + XhciUsbPciDevice.RT_IR0_IMAN, XhciUsbPciDevice.IMAN_IE | XhciUsbPciDevice.IMAN_IP);
            long erdp = EVT_RING + (long) idx * 16L;
            bus.write64(BAR0 + XhciUsbPciDevice.RT_IR0_ERDP_LO, erdp | XhciUsbPciDevice.ERDP_EHB);
        }

        void drainAll() throws Exception {
            while (pop() != null) {}
            ack();
        }
    }

    private static int sendControlNoData(RamMemory ram, PhysicalBus bus, int slotId, long ep0Ring, int idx,
        int bmReqType, int bReq, int wValue, int wIndex, EventCursor evCur) throws Exception {
        long setup = (bmReqType & 0xFFL) | ((bReq & 0xFFL) << 8)
            | ((wValue & 0xFFFFL) << 16)
            | ((wIndex & 0xFFFFL) << 32);
        writeTrb(ram, ep0Ring, idx++, setup, 8, (XhciUsbPciDevice.TRB_SETUP << 10) | XhciUsbPciDevice.TRB_IDT | 1);
        writeTrb(ram, ep0Ring, idx++, 0L, 0,
            (1 << 16) | (XhciUsbPciDevice.TRB_STATUS << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE + (long) slotId * 4L, 1);
        long[] ev = evCur.pop();
        assertNotNull("Control transfer must complete", ev);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) ev[1] >>> 24) & 0xFF);
        evCur.ack();
        return idx;
    }

    private static void writeTrb(RamMemory ram, long ring, int idx, long param, int status, int ctrl) throws Exception {
        long addr = ring + (long) idx * 16L;
        ram.write64(addr, param);
        ram.write32(addr + 8L, status);
        ram.write32(addr + 12L, ctrl);
    }

    private static void zeroMem(RamMemory ram, long addr, int len) throws Exception {
        for (int i = 0; i < len; i += 4) {
            ram.write32(addr + i, 0);
        }
    }

    private static byte[] edk2Magic() {
        return RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII);
    }

    static String shortUuid() {
        return UUID.randomUUID()
            .toString()
            .substring(0, 8);
    }

    static void bootIntoEdk2(RiscVArchitecture arch) {
        for (int i = 0; i < 16 && !arch.isEdk2Mode(); i++) {
            ExecutionResult res = stepOnce(arch);
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("Boot into EDK II failed: " + ((ExecutionResult.Error) res).message);
            }
        }
        assertTrue("Expected VM to enter EDK II mode", arch.isEdk2Mode());
    }

    static ExecutionResult stepOnce(RiscVArchitecture arch) {
        ExecutionResult res = arch.runThreaded(false);
        int guard = 0;
        while (res instanceof ExecutionResult.SynchronizedCall && guard++ < 8) {
            arch.runSynchronized();
            res = arch.runThreaded(true);
        }
        return res;
    }

    static void pushUartBytes(Uart16550Device uart, byte[] data) {
        for (int i = 0; i < data.length; i++) {
            uart.pushRxByte(data[i] & 0xFF);
        }
    }

    private static boolean bootAlpineToRootShell(RiscVArchitecture arch, StringBuilder serial, long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        boolean sentGrubConsole = false;
        boolean sentGrubBoot = false;
        OcRiscVConfig.maxSliceMillis = 10;
        try {
            while (System.nanoTime() < deadline) {
                if (arch.isEdk2OsEntered()) {
                    OcRiscVConfig.maxSliceMillis = 50;
                }
                ExecutionResult res = stepOnce(arch);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError("Alpine boot error: " + ((ExecutionResult.Error) res).message);
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    throw new AssertionError("Alpine unexpectedly shut down");
                }
                String text;
                synchronized (serial) {
                    text = serial.toString();
                }
                String screen = arch.getConsoleBridge()
                    .getScreenText();
                if (!sentGrubConsole && arch.isEdk2PreOsActive()
                    && (text.contains("GNU GRUB") || screen.contains("GNU GRUB"))) {
                    pushUartBytes(arch.getUart(), "c".getBytes(StandardCharsets.US_ASCII));
                    sentGrubConsole = true;
                }
                if (sentGrubConsole && !sentGrubBoot && arch.isEdk2PreOsActive()
                    && (text.contains("grub>") || screen.contains("grub>"))) {
                    String bootCmd = "search --no-floppy --fs-uuid --set=root ed24ff46-f545-4663-91f4-476ab59ca905\r"
                        + "linux /boot/vmlinuz-lts root=UUID=ed24ff46-f545-4663-91f4-476ab59ca905 rw "
                        + "modules=sd-mod,ext4,virtio_scsi,virtio_net rootfstype=ext4 console=ttyS0,9600 init=/bin/sh\r"
                        + "initrd /boot/initramfs-lts\r"
                        + "boot\r";
                    pushUartBytes(arch.getUart(), bootCmd.getBytes(StandardCharsets.US_ASCII));
                    sentGrubBoot = true;
                }
                if (arch.isEdk2OsEntered() && (text.contains("/ #") || text.contains("can't access tty"))) {
                    return true;
                }
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch.getClint()
                        .tick(250_000L, arch.getCpu().getCsrs());
                }
            }
            return false;
        } finally {
            OcRiscVConfig.maxSliceMillis = 50;
        }
    }

    private static String runAlpineCmd(RiscVArchitecture arch, StringBuilder serial, String cmd, String sentinel,
        long timeoutMs) {
        int startIdx;
        synchronized (serial) {
            startIdx = serial.length();
        }
        String splitSentinel = sentinel.substring(0, sentinel.length() - 2) + "\"\""
            + sentinel.substring(sentinel.length() - 2);
        String full = cmd + "; echo " + splitSentinel + "\n";
        pushUartBytes(arch.getUart(), full.getBytes(StandardCharsets.US_ASCII));
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            ExecutionResult res = stepOnce(arch);
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("Alpine command errored: " + ((ExecutionResult.Error) res).message);
            }
            String chunk;
            synchronized (serial) {
                chunk = serial.substring(startIdx);
            }
            if (chunk.contains(sentinel)) {
                return chunk;
            }
            if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                arch.getClint()
                    .tick(250_000L, arch.getCpu().getCsrs());
            }
        }
        synchronized (serial) {
            return serial.substring(startIdx);
        }
    }

    static String tailSync(StringBuilder sb, int maxChars) {
        synchronized (sb) {
            return (sb.length() <= maxChars) ? sb.toString() : sb.substring(sb.length() - maxChars);
        }
    }

    static void deleteIfExists(File f) {
        if (f != null && f.exists()) {
            f.delete();
        }
    }

    static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (int i = 0; i < children.length; i++) {
                    deleteRecursive(children[i]);
                }
            }
        }
        f.delete();
    }

    // Minimal OC Machine/Network simulation harness for live guest OS proofs
    static final class SimVmEnv {

        private final String machineUuid;
        private final byte[] eepromBytes;
        private byte[] eepromData = new byte[0];
        private final Map<String, String> componentTypes = new LinkedHashMap<String, String>();
        private final Map<String, Component> componentsByAddr = new LinkedHashMap<String, Component>();
        private final Queue<Signal> signalQueue = new ArrayDeque<Signal>();
        private final Network network;
        private final Node machineNode;
        private final MachineHost host;
        private final Machine machine;

        SimVmEnv(String machineUuid, byte[] eepromBytes) {
            this.machineUuid = machineUuid;
            this.eepromBytes = eepromBytes;
            this.componentTypes.put("eeprom-1", "eeprom");

            this.network = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("node".equals(name) && args != null && args.length == 1) {
                            return componentsByAddr.get(String.valueOf(args[0]));
                        }
                        if ("nodes".equals(name)) {
                            return new ArrayList<Component>(componentsByAddr.values());
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            this.machineNode = (Node) Proxy.newProxyInstance(
                Node.class.getClassLoader(),
                new Class<?>[] { Node.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("address".equals(method.getName())) {
                            return SimVmEnv.this.machineUuid;
                        }
                        if ("network".equals(method.getName())) {
                            return network;
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            this.host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("internalComponents".equals(method.getName())) {
                            return Collections.emptyList();
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("host".equals(name)) {
                            return host;
                        }
                        if ("node".equals(name)) {
                            return machineNode;
                        }
                        if ("components".equals(name)) {
                            synchronized (componentTypes) {
                                return new LinkedHashMap<String, String>(componentTypes);
                            }
                        }
                        if ("isRunning".equals(name)) {
                            return Boolean.TRUE;
                        }
                        if ("isPaused".equals(name)) {
                            return Boolean.FALSE;
                        }
                        if ("popSignal".equals(name)) {
                            synchronized (signalQueue) {
                                return signalQueue.poll();
                            }
                        }
                        if ("invoke".equals(name) && args != null && args.length >= 2) {
                            String addr = String.valueOf(args[0]);
                            String mName = String.valueOf(args[1]);
                            if ("eeprom-1".equals(addr)) {
                                if ("get".equals(mName)) {
                                    return new Object[] { SimVmEnv.this.eepromBytes };
                                }
                                if ("getData".equals(mName)) {
                                    return new Object[] { SimVmEnv.this.eepromData };
                                }
                                if ("setData".equals(mName) && args.length >= 3 && args[2] instanceof Object[]) {
                                    Object[] callArgs = (Object[]) args[2];
                                    SimVmEnv.this.eepromData = (callArgs.length > 0 && callArgs[0] instanceof byte[])
                                        ? (byte[]) callArgs[0]
                                        : new byte[0];
                                    return new Object[0];
                                }
                            }
                            if ("getLabel".equals(mName)) {
                                return new Object[] { addr };
                            }
                            return new Object[0];
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
        }

        void pushSignal(final String sigName, final Object... sigArgs) {
            Signal sig = (Signal) Proxy.newProxyInstance(
                Signal.class.getClassLoader(),
                new Class<?>[] { Signal.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("name".equals(method.getName())) {
                            return sigName;
                        }
                        if ("args".equals(method.getName())) {
                            return sigArgs;
                        }
                        return null;
                    }
                });
            synchronized (signalQueue) {
                signalQueue.add(sig);
            }
        }

        void addHostFilesystem(String addr, File hostRootDir, long capacityBytes, String label) {
            addGenericComponent(addr, "filesystem", new FsHostWrapper(new HostDirOcFs(hostRootDir, capacityBytes),
                label));
        }

        void addGenericComponent(final String addr, final String typeName, final Object hostObj) {
            Component comp = (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("address".equals(name)) {
                            return addr;
                        }
                        if ("name".equals(name)) {
                            return typeName;
                        }
                        if ("host".equals(name)) {
                            return hostObj;
                        }
                        if ("canBeSeenFrom".equals(name)) {
                            return Boolean.TRUE;
                        }
                        if ("network".equals(name)) {
                            return network;
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
            synchronized (componentTypes) {
                componentTypes.put(addr, typeName);
                componentsByAddr.put(addr, comp);
            }
        }

        void removeComponent(String addr) {
            synchronized (componentTypes) {
                componentTypes.remove(addr);
                componentsByAddr.remove(addr);
            }
        }

        RiscVArchitecture createArch(final long ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> components) {
                    return ramBytes;
                }
            };
        }

        private static Object defaultReturn(Class<?> type) {
            if (type == boolean.class) {
                return Boolean.FALSE;
            }
            if (type == int.class) {
                return Integer.valueOf(0);
            }
            if (type == long.class) {
                return Long.valueOf(0L);
            }
            if (type == double.class) {
                return Double.valueOf(0.0D);
            }
            if (type == float.class) {
                return Float.valueOf(0.0F);
            }
            return null;
        }
    }

    public static final class DummyEnvironment implements Environment {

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

    public static final class FsHostWrapper implements Environment {

        private final FileSystem fs;
        private final String label;

        FsHostWrapper(FileSystem fs, String label) {
            this.fs = fs;
            this.label = label;
        }

        public FileSystem fileSystem() {
            return fs;
        }

        public String getLabel() {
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

    public static final class HostDirOcFs implements FileSystem {

        private final File rootDir;
        private final long capacity;

        HostDirOcFs(File rootDir, long capacity) {
            this.rootDir = rootDir;
            this.capacity = capacity;
        }

        public File fileRoot() {
            return rootDir;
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
            return new File(rootDir, path).exists();
        }

        @Override
        public long size(String path) {
            File f = new File(rootDir, path);
            return f.isFile() ? f.length() : 0L;
        }

        @Override
        public boolean isDirectory(String path) {
            return new File(rootDir, path).isDirectory();
        }

        @Override
        public long lastModified(String path) {
            return new File(rootDir, path).lastModified();
        }

        @Override
        public String[] list(String path) {
            String[] names = new File(rootDir, path).list();
            return names != null ? names : new String[0];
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
}
