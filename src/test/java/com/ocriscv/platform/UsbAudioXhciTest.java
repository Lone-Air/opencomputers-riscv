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
import com.ocriscv.audio.AudioHostChannel;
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

        // FU2 Speaker Mute + L/R Volume & FU5 Mic Mute + Gain
        byte[] minVol = dev.handleControlRequest(0xA1, UsbAudioDevice.UAC_GET_MIN, 0x0201, 0x0200, 2, null);
        assertEquals(UsbAudioDevice.SPK_VOL_MIN, (short) ((minVol[0] & 0xFF) | ((minVol[1] & 0xFF) << 8)));
        // Set Left speaker to -6 dB (~0.5 gain) and Mute = 1 -> verify playback PCM is muted!
        short minus6Db = (short) (-6 * 256);
        assertNotNull(dev.handleControlRequest(0x21, UsbAudioDevice.UAC_SET_CUR, 0x0201, 0x0200, 2,
            new byte[] { (byte) (minus6Db & 0xFF), (byte) ((minus6Db >>> 8) & 0xFF) }));
        assertEquals(minus6Db, dev.getSpeakerVolLeft());
        assertNotNull(dev.handleControlRequest(0x21, UsbAudioDevice.UAC_SET_CUR, 0x0100, 0x0200, 1, new byte[] { 1 }));
        assertTrue(dev.isSpeakerMuted());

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
    // 3. LIVE ALPINE LINUX 3.25 PROOF (/tmp/ copy deleted in finally!)
    //    - Boot EDK II PCIe with Sound Card installed -> Linux snd-usb-audio
    //      detects UAC 1.0 Full-Duplex device cleanly (/proc/asound/cards + stream0),
    //      0 errors, jitFallbackSteps == 0!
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
            assertTrue(arch.initialize());
            bootIntoEdk2(arch);

            assertNotNull("USB Audio must attach on Port 3 when Sound Card is installed", arch.getUsbAudioDevice());
            assertNull("VirtIO-Sound must NOT duplicate in PCIe mode", arch.getVirtioSoundDevice());

            final StringBuilder serial = new StringBuilder();
            arch.setUartTxObserverForTest(new RiscVArchitecture.UartTxObserver() {

                @Override
                public void onUartTx(byte[] bytes) {
                    synchronized (serial) {
                        serial.append(new String(bytes, StandardCharsets.ISO_8859_1));
                    }
                }
            });

            boolean loggedIn = bootAlpineToRootShell(arch, serial, 90_000L);
            assertTrue("Alpine 3.25 must reach root shell:\n" + tailSync(serial, 2500), loggedIn);

            // Probe USB audio device & load snd-usb-audio kernel driver!
            String probeOut = runAlpineCmd(
                arch,
                serial,
                "mount -t proc proc /proc 2>/dev/null; mount -t sysfs sysfs /sys 2>/dev/null; "
                    + "modprobe snd-usb-audio 2>&1; sleep 0.5; "
                    + "echo USB_PIDS=$(cat /sys/bus/usb/devices/*/idProduct 2>/dev/null | tr '\\n' ' '); "
                    + "echo ---CARDS---; cat /proc/asound/cards 2>&1; "
                    + "echo ---STREAM0---; cat /proc/asound/card0/stream0 2>&1; "
                    + "echo ---DMESG---; dmesg | grep -iE 'usb|audio|snd|xhci' | tail -n 25",
                "ALPINE_AUDIO_DONE",
                35_000L);

            assertTrue("Linux must enumerate USB Audio PID 0003:\n" + probeOut, probeOut.contains("0003"));
            assertTrue("snd-usb-audio must register ALSA card in /proc/asound/cards:\n" + probeOut,
                probeOut.contains("OC-RISCV USB Audio") || probeOut.contains("USB-Audio"));
            assertTrue("ALSA stream0 must advertise Playback:\n" + probeOut, probeOut.contains("Playback:"));
            assertTrue("ALSA stream0 must advertise Capture:\n" + probeOut, probeOut.contains("Capture:"));
            assertTrue("ALSA stream0 must advertise S16_LE:\n" + probeOut, probeOut.contains("S16_LE"));
            assertTrue("ALSA stream0 must advertise 48000 Hz:\n" + probeOut, probeOut.contains("48000"));
            assertTrue("ALSA stream0 must advertise 44100 Hz:\n" + probeOut, probeOut.contains("44100"));
            assertTrue("UsbAudioDevice must be configured by Linux", arch.getUsbAudioDevice().isConfigured());
            long audioCtrl = arch.getUsbAudioDevice().getControlTransfers();
            long audioClassCtrl = arch.getUsbAudioDevice().getClassControlTransfers();
            assertTrue("snd-usb-audio must issue UAC class control transfers (FU2/FU5), got " + audioClassCtrl,
                audioClassCtrl > 0L);

            // Live hot-unplug Sound Card -> verify Port 3 detaches cleanly & Linux removes ALSA card!
            env.removeComponent("sound-card-1");
            env.pushSignal("component_removed", "sound-card-1", SoundCardEnvironment.COMPONENT_NAME);
            stepOnce(arch);
            arch.syncHotplugPeripheralsOnServerThread();
            assertNull("Port 3 UsbAudioDevice must detach on Sound Card removal", arch.getUsbAudioDevice());

            String unplugOut = runAlpineCmd(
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

            String replugOut = runAlpineCmd(
                arch,
                serial,
                "sleep 0.8; echo AFTER_REPLUG=$(cat /proc/asound/cards 2>&1)",
                "REPLUG_DONE",
                20_000L);
            assertTrue("ALSA card must cleanly reappear after Sound Card hot-reinsert:\n" + replugOut,
                replugOut.contains("OC-RISCV USB Audio") || replugOut.contains("USB-Audio"));

            NativeExecutionSession ns = arch.getNativeSession();
            assertNotNull(ns);
            assertEquals("TCG-JIT fallback steps MUST be 0 during live Alpine USB Audio proof!", 0L,
                ns.getJitFallbackSteps());
            System.out.printf(
                Locale.ROOT,
                "[LiveAlpineUsbAudio] PASS! snd-usb-audio full-duplex Playback+Capture (48k/44.1k S16_LE) + hot-unplug + hot-replug | audioCtrl=%d classCtrl=%d | jitSteps=%d | fb=0%n",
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
    //    - Boot LiberNT with Sound Card installed -> usbxhci.sys + usbccgp.sys
    //      + usbaudio.sys enumerates Port 3 UAC 1.0 cleanly, 0 BSOD, 0 crashes,
    //      jitFallbackSteps == 0!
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
            assertTrue(arch.initialize());
            bootIntoEdk2(arch);

            XhciUsbPciDevice xhci = arch.getXhciUsb();
            PciEcamHostBridge pci = arch.getPciHost();
            UsbAudioDevice usbAudio = arch.getUsbAudioDevice();
            assertNotNull(xhci);
            assertNotNull(pci);
            assertNotNull("Sound Card must attach Port 3 UsbAudioDevice for LiberNT", usbAudio);

            long t0 = System.nanoTime();
            long bootDeadline = t0 + 240_000_000_000L;
            int enterKicks = 0;
            boolean audioEnumerated = false;
            OcRiscVConfig.maxSliceMillis = 20;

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
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch.getClint()
                        .tick(arch.isEdk2OsEntered() ? 50_000L : 250_000L, arch.getCpu().getCsrs());
                }
                if (arch.isEdk2OsEntered() && xhci.isControllerRunning() && xhci.isKeyboardReady()
                    && xhci.isTabletReady() && usbAudio.isConfigured() && usbAudio.getControlTransfers() >= 4L) {
                    audioEnumerated = true;
                    break;
                }
            }
            long enumMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(
                "LiberNT usbxhci.sys + usbccgp.sys + usbaudio.sys MUST enumerate Port 3 UAC 1.0 audio (osEntered="
                    + arch.isEdk2OsEntered()
                    + " run=" + xhci.isControllerRunning()
                    + " kbd=" + xhci.isKeyboardReady()
                    + " tab=" + xhci.isTabletReady()
                    + " audioCfg=" + usbAudio.isConfigured()
                    + " audioCtrl=" + usbAudio.getControlTransfers() + ")",
                audioEnumerated);

            // Step until LiberNT reaches OS display mode + PnP settles (or usbaudio.sys sends UAC
            // class requests), proving 0 BSOD / 0 crashes across usbxhci.sys + usbccgp.sys + usbaudio.sys!
            BochsDisplayPciDevice bochs = arch.getBochsDisplay();
            long maxPostEnd = System.nanoTime() + 45_000_000_000L;
            long postModeDeadline = 0L;
            long postClassDeadline = 0L;
            while (System.nanoTime() < maxPostEnd) {
                ExecutionResult res = stepOnce(arch);
                assertFalse("LiberNT crashed after USB Audio enumeration: " + res,
                    res instanceof ExecutionResult.Error);
                assertFalse("LiberNT BSOD/rebooted after USB Audio enumeration",
                    res instanceof ExecutionResult.Shutdown);
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch.getClint()
                        .tick(50_000L, arch.getCpu().getCsrs());
                }
                long now = System.nanoTime();
                if (postModeDeadline == 0L && bochs != null && bochs.isOsModeSet()) {
                    postModeDeadline = now + 10_000_000_000L;
                }
                if (postClassDeadline == 0L && usbAudio.getClassControlTransfers() > 0L) {
                    postClassDeadline = now + 3_000_000_000L;
                }
                if (postClassDeadline != 0L && now >= postClassDeadline) {
                    break;
                }
                if (postModeDeadline != 0L && now >= postModeDeadline) {
                    break;
                }
            }

            NativeExecutionSession ns = arch.getNativeSession();
            assertNotNull(ns);
            assertTrue(
                "LiberNT usbaudio.sys MUST load and issue UAC 1.0 class-specific control transfers (got "
                    + usbAudio.getClassControlTransfers() + ")",
                usbAudio.getClassControlTransfers() >= 6L);
            assertEquals("TCG-JIT fallback steps MUST be 0 during live LiberNT USB Audio proof!", 0L,
                ns.getJitFallbackSteps());
            assertEquals("Zero undecoded PCI MMIO accesses expected", 0L, pci.getUndecodedMmioAccesses());
            System.out.printf(
                Locale.ROOT,
                "[LiveLiberNtUsbAudio] PASS! usbxhci+usbccgp+usbaudio Port 3 UAC 1.0 enumerated in %dms | audioCtrlXfers=%d classCtrlXfers=%d stalls=%d | xhciCmds=%d | jitSteps=%d | fb=0%n",
                enumMs,
                usbAudio.getControlTransfers(),
                usbAudio.getClassControlTransfers(),
                usbAudio.getStalledControlTransfers(),
                xhci.getCommandsProcessed(),
                ns.getJitExecSteps());
        } finally {
            if (arch != null) {
                arch.close();
            }
            deleteIfExists(bootSvhd);
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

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

    private static String shortUuid() {
        return UUID.randomUUID()
            .toString()
            .substring(0, 8);
    }

    private static void bootIntoEdk2(RiscVArchitecture arch) {
        for (int i = 0; i < 16 && !arch.isEdk2Mode(); i++) {
            ExecutionResult res = stepOnce(arch);
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("Boot into EDK II failed: " + ((ExecutionResult.Error) res).message);
            }
        }
        assertTrue("Expected VM to enter EDK II mode", arch.isEdk2Mode());
    }

    private static ExecutionResult stepOnce(RiscVArchitecture arch) {
        ExecutionResult res = arch.runThreaded(false);
        int guard = 0;
        while (res instanceof ExecutionResult.SynchronizedCall && guard++ < 8) {
            arch.runSynchronized();
            res = arch.runThreaded(true);
        }
        return res;
    }

    private static void pushUartBytes(Uart16550Device uart, byte[] data) {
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

    private static String tailSync(StringBuilder sb, int maxChars) {
        synchronized (sb) {
            return (sb.length() <= maxChars) ? sb.toString() : sb.substring(sb.length() - maxChars);
        }
    }

    private static void deleteIfExists(File f) {
        if (f != null && f.exists()) {
            f.delete();
        }
    }

    private static void deleteRecursive(File f) {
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
    private static final class SimVmEnv {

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
                            return new LinkedHashMap<String, String>(componentTypes);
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
            componentTypes.put(addr, typeName);
            componentsByAddr.put(addr, comp);
        }

        void removeComponent(String addr) {
            componentTypes.remove(addr);
            componentsByAddr.remove(addr);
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
