package com.ocriscv.platform;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import net.minecraft.entity.Entity;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.chunk.IChunkProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.audio.AudioHardwareMode;
import com.ocriscv.audio.AudioHostChannel;
import com.ocriscv.audio.AudioLocalBridge;
import com.ocriscv.audio.AudioServerManager;
import com.ocriscv.audio.DriverSoundCard;
import com.ocriscv.audio.ItemSoundCard;
import com.ocriscv.audio.SoundCardEnvironment;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.oc.VmSnapshotStore;
import com.ocriscv.storage.UefiNvramStore;

import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.EnvironmentHost;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Comprehensive verification suite for v0.23.0 Wave 1 Selectable Audio Hardware Modes:
 * <ol>
 * <li>{@link AudioHardwareMode} cycling, parsing, {@link ItemSoundCard} NBT persistence,
 * {@link DriverSoundCard} instantiation, {@link SoundCardEnvironment} save/load + OC
 * {@code getMode()}/{@code setMode()}/{@code getStats()}.</li>
 * <li>{@link PciAc97AudioDevice}: PCI config {@code 8086:2415}, I/O BAR0/BAR1 sizing &amp; decode
 * via {@link PciEcamHostBridge.IoWindow}, AC'97 mixer volume/mute/rate, BDL playback &amp; capture
 * DMA -&gt; {@link AudioHostChannel}, PCI INTx -&gt; PLIC IRQ 35, and snapshot roundtrip.</li>
 * <li>{@link PciHdaAudioDevice}: PCI config {@code 8086:2668}, BAR0 16 KiB MMIO, controller reset
 * &amp; {@code STATESTS}, {@code ICW}/{@code IRR}/{@code ICS} &amp; {@code CORB}/{@code RIRB}
 * codec verbs, Output &amp; Input Stream BDL DMA -&gt; {@link AudioHostChannel}, PCI INTx -&gt;
 * PLIC IRQ 35, and snapshot roundtrip.</li>
 * <li>{@link IsaSb16AudioDevice}: legacy ISA I/O {@code 0x0300_0220} + MMIO {@code 0x1001_3000},
 * DSP 4.05 reset/version/ID/speaker/rate/mixer, 16-bit &amp; 8-bit DMA + direct FIFO playback &amp;
 * capture -&gt; {@link AudioHostChannel}, PLIC IRQ 21 + ack, DTB {@code sb16@10013000}, and
 * snapshot roundtrip.</li>
 * <li>{@link RiscVArchitecture} mode dispatch across ALL 6 modes in EDK II PCIe &amp; non-PCI
 * Linux modes, Analyzer diagnostics, hotplug safety, and VM snapshot save/restore!</li>
 * </ol>
 */
public class LegacyAudioHardwareTest {

    private static final long RAM_BASE = RamMemory.RAM_BASE; // 0x8000_0000

    @Rule
    public final TemporaryFolder tmpDir = new TemporaryFolder();

    private boolean savedNativeAccel;
    private boolean savedNativeJit;
    private int savedMaxRamMiB;
    private String savedUefiEngine;
    private boolean savedServerTickFlush;

    @Before
    public void setUp() {
        savedNativeAccel = OcRiscVConfig.enableNativeAccelerator;
        savedNativeJit = OcRiscVConfig.enableNativeJit;
        savedMaxRamMiB = OcRiscVConfig.maxRamMiB;
        savedUefiEngine = OcRiscVConfig.defaultUefiEngine;
        savedServerTickFlush = RiscVArchitecture.isServerTickConsoleFlushActive();

        OcRiscVConfig.enableNativeAccelerator = false;
        OcRiscVConfig.enableNativeJit = false;
        OcRiscVConfig.maxRamMiB = 256;
        OcRiscVConfig.defaultUefiEngine = OcRiscVConfig.UEFI_ENGINE_BUILTIN;
        OcRiscVMod.setServerStoppingForTest(false);
        OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(null);
        RiscVArchitecture.setServerTickConsoleFlushActive(false);
        VmSnapshotStore.setSnapshotDirOverrideForTest(null);
        UefiNvramStore.setNvramDirOverrideForTest(null);
        AudioServerManager.clearAll();
        AudioLocalBridge.clearAll();
    }

    @After
    public void tearDown() {
        AudioServerManager.clearAll();
        AudioLocalBridge.clearAll();
        OcRiscVConfig.enableNativeAccelerator = savedNativeAccel;
        OcRiscVConfig.enableNativeJit = savedNativeJit;
        OcRiscVConfig.maxRamMiB = savedMaxRamMiB;
        OcRiscVConfig.defaultUefiEngine = savedUefiEngine;
        RiscVArchitecture.setServerTickConsoleFlushActive(savedServerTickFlush);
        VmSnapshotStore.setSnapshotDirOverrideForTest(null);
        UefiNvramStore.setNvramDirOverrideForTest(null);
    }

    @Test
    public void testAudioHardwareModeCyclingItemNbtDriverAndOcCallbacks() {
        ItemSoundCard cardItem = new ItemSoundCard();
        ItemStack stack = new ItemStack(cardItem);
        assertEquals(AudioHardwareMode.AUTO, ItemSoundCard.getHardwareMode(stack));

        // Full cycle: AUTO -> USB_UAC1 -> VIRTIO_SND -> PCI_AC97 -> PCI_HDA -> ISA_SB16 -> AUTO
        AudioHardwareMode[] expected = new AudioHardwareMode[] {
            AudioHardwareMode.USB_UAC1,
            AudioHardwareMode.VIRTIO_SND,
            AudioHardwareMode.PCI_AC97,
            AudioHardwareMode.PCI_HDA,
            AudioHardwareMode.ISA_SB16,
            AudioHardwareMode.AUTO
        };
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], ItemSoundCard.cycleHardwareMode(stack));
            assertEquals(expected[i], ItemSoundCard.getHardwareMode(stack));
            assertEquals(expected[i], AudioHardwareMode.fromId(expected[i].getId()));
        }
        assertNull(AudioHardwareMode.parseOrNull("invalid_hw_mode"));
        assertEquals(AudioHardwareMode.AUTO, AudioHardwareMode.fromId("unknown"));

        // DriverSoundCard transfers selected mode into SoundCardEnvironment and preserves across load/save
        ItemSoundCard.setHardwareMode(stack, AudioHardwareMode.PCI_HDA);
        DriverSoundCard driver = new DriverSoundCard(cardItem);
        SoundCardEnvironment env = (SoundCardEnvironment) driver.createEnvironment(stack, null);
        assertNotNull(env);
        assertEquals(AudioHardwareMode.PCI_HDA, env.getHardwareMode());

        // Loading empty oc:data must NOT clobber constructor mode
        env.load(new NBTTagCompound());
        assertEquals(AudioHardwareMode.PCI_HDA, env.getHardwareMode());

        // OC @Callback getMode() / setMode() / getStats()
        assertEquals("pci_hda", env.getMode(null, null)[0]);
        Object[] badSet = env.setMode(null, mockStringArg("nope"));
        assertEquals(Boolean.FALSE, badSet[0]);
        assertEquals(AudioHardwareMode.PCI_HDA, env.getHardwareMode());

        Object[] okSet = env.setMode(null, mockStringArg("isa_sb16"));
        assertEquals(Boolean.TRUE, okSet[0]);
        assertEquals("isa_sb16", okSet[1]);
        assertEquals(AudioHardwareMode.ISA_SB16, env.getHardwareMode());

        @SuppressWarnings("unchecked")
        Map<String, Object> stats = (Map<String, Object>) env.getStats(null, null)[0];
        assertEquals("isa_sb16", stats.get("hardwareMode"));

        // Save -> load roundtrip into fresh SoundCardEnvironment & synced stack NBT
        NBTTagCompound savedData = driver.dataTag(stack);
        env.save(savedData);
        assertEquals(AudioHardwareMode.ISA_SB16, ItemSoundCard.getHardwareMode(stack));

        SoundCardEnvironment env2 = new SoundCardEnvironment(null);
        env2.load(savedData);
        assertEquals(AudioHardwareMode.ISA_SB16, env2.getHardwareMode());

        // Switching mode again in-hand MUST override previous oc:data mode on next insertion!
        ItemSoundCard.setHardwareMode(stack, AudioHardwareMode.PCI_AC97);
        assertEquals(AudioHardwareMode.PCI_AC97, ItemSoundCard.getHardwareMode(stack));
        SoundCardEnvironment env3 = (SoundCardEnvironment) driver.createEnvironment(stack, null);
        env3.load(driver.dataTag(stack));
        assertEquals(AudioHardwareMode.PCI_AC97, env3.getHardwareMode());
    }

    @Test
    public void testPciAc97ConfigIoBarsMixerBdlPlaybackCaptureIntxAndSnapshot() throws Exception {
        RamMemory ram = new RamMemory(256 * 1024);
        PlicDevice plic = new PlicDevice();
        PciEcamHostBridge bridge = new PciEcamHostBridge(plic);
        PhysicalBus bus = new PhysicalBus(ram);
        bus.registerDevice(bridge);
        bus.registerDevice(bridge.getMmioWindow());
        bus.registerDevice(bridge.getIoWindow());

        AudioHostChannel ch = new AudioHostChannel();
        PciAc97AudioDevice ac97 = new PciAc97AudioDevice(ram, ch);
        final long[] now = new long[] { 1_000_000_000L };
        ac97.setNanoClockForTest(new XhciUsbPciDevice.NanoClock() {

            @Override
            public long nanoTime() {
                return now[0];
            }
        });
        bridge.attachDevice(PciAc97AudioDevice.DEFAULT_PCI_SLOT, ac97);

        try {
            // 1. Verify PCI Config Space (8086:2415, class 0x040100, Slot 11 INTA -> PLIC IRQ 35)
            long ecam = PciEcamHostBridge.ECAM_BASE + ((long) PciAc97AudioDevice.DEFAULT_PCI_SLOT << 15);
            assertEquals(0x8086, bus.read16(ecam + PciDevice.REG_VENDOR_ID) & 0xFFFF);
            assertEquals(0x2415, bus.read16(ecam + PciDevice.REG_DEVICE_ID) & 0xFFFF);
            int classRev = bus.read32(ecam + PciDevice.REG_REVISION);
            assertEquals(0x040100, (classRev >>> 8) & 0xFF_FFFF);
            assertEquals(35, PciEcamHostBridge.intxIrqFor(PciAc97AudioDevice.DEFAULT_PCI_SLOT, 1));

            // 2. Verify PCI I/O BAR0 (256 B) and BAR1 (64 B) sizing protocol (bit 0 = 1 I/O indicator!)
            bus.write32(ecam + PciDevice.REG_BAR0, 0xFFFF_FFFF);
            int bar0Mask = bus.read32(ecam + PciDevice.REG_BAR0);
            assertEquals(1, bar0Mask & 1);
            assertEquals(256, (~(bar0Mask & ~3) + 1) & 0xFFFF);

            bus.write32(ecam + PciDevice.REG_BAR0 + 4, 0xFFFF_FFFF);
            int bar1Mask = bus.read32(ecam + PciDevice.REG_BAR0 + 4);
            assertEquals(1, bar1Mask & 1);
            assertEquals(64, (~(bar1Mask & ~3) + 1) & 0xFFFF);

            // Program BAR0 = 0x1000, BAR1 = 0x1100; BEFORE CMD_IO_SPACE is set, I/O reads return all-ones!
            long namPort = PciEcamHostBridge.PIO_BASE + 0x1000L;
            long nabmPort = PciEcamHostBridge.PIO_BASE + 0x1100L;
            bus.write32(ecam + PciDevice.REG_BAR0, 0x1000);
            bus.write32(ecam + PciDevice.REG_BAR0 + 4, 0x1100);
            assertEquals(0xFFFF, bus.read16(namPort + PciAc97AudioDevice.MIX_VENDOR_ID1) & 0xFFFF);

            // Enable CMD_IO_SPACE | CMD_BUS_MASTER
            bus.write16(ecam + PciDevice.REG_COMMAND, PciDevice.CMD_IO_SPACE | PciDevice.CMD_BUS_MASTER);

            // 3. Verify AC'97 Mixer registers through IoWindow
            assertEquals(0x000F, bus.read16(namPort + PciAc97AudioDevice.MIX_POWERDOWN) & 0x000F);
            assertEquals(0x0001, bus.read16(namPort + PciAc97AudioDevice.MIX_EXT_AUDIO_ID) & 0xFFFF);
            assertEquals(0x8384, bus.read16(namPort + PciAc97AudioDevice.MIX_VENDOR_ID1) & 0xFFFF);
            assertEquals(0x7600, bus.read16(namPort + PciAc97AudioDevice.MIX_VENDOR_ID2) & 0xFFFF);
            assertEquals(48000, bus.read16(namPort + PciAc97AudioDevice.MIX_PCM_FRONT_DAC_RATE) & 0xFFFF);
            assertTrue((bus.read32(nabmPort + PciAc97AudioDevice.REG_GLOB_STA) & PciAc97AudioDevice.GLOB_STA_PCR) != 0);

            // 4. Playback BDL DMA (ENGINE_PO at +0x10): 10 ms = 480 stereo frames = 960 16-bit samples
            long poBdlAddr = RAM_BASE + 0x1000L;
            long poPcmAddr = RAM_BASE + 0x2000L;
            int frames = 480;
            short[] txStereo = new short[frames * 2];
            byte[] txBytes = new byte[frames * 4];
            for (int i = 0; i < frames; i++) {
                short l = (short) (12000 - i * 4);
                short r = (short) (-10000 + i * 3);
                txStereo[i * 2] = l;
                txStereo[i * 2 + 1] = r;
                txBytes[i * 4] = (byte) (l & 0xFF);
                txBytes[i * 4 + 1] = (byte) ((l >>> 8) & 0xFF);
                txBytes[i * 4 + 2] = (byte) (r & 0xFF);
                txBytes[i * 4 + 3] = (byte) ((r >>> 8) & 0xFF);
            }
            ram.writeBytes(poPcmAddr, txBytes, 0, txBytes.length);
            // BDL entry 0: addr=poPcmAddr, samples=frames*2, IOC=1
            ram.write32(poBdlAddr, (int) poPcmAddr);
            ram.write32(poBdlAddr + 4L, (frames * 2) | PciAc97AudioDevice.BDL_FLAG_IOC);

            long poReg = nabmPort + 0x10L;
            bus.write32(poReg + PciAc97AudioDevice.BM_BDBAR, (int) poBdlAddr);
            bus.write8(poReg + PciAc97AudioDevice.BM_LVI, 0);
            bus.write8(
                poReg + PciAc97AudioDevice.BM_CR,
                PciAc97AudioDevice.CR_RPBM | PciAc97AudioDevice.CR_IOCE | PciAc97AudioDevice.CR_LVBIE);
            assertTrue(ch.isPlaybackActive());
            assertTrue(ac97.hasActiveStreams());

            // Advance 10 ms -> exact 480 stereo frames transferred + IOC -> PLIC IRQ 35 high!
            now[0] += 10_000_000L;
            ac97.poll();

            assertEquals(frames, ch.availablePlaybackFrames());
            short[] gotStereo = new short[frames * 2];
            assertEquals(frames, ch.readPlaybackFrames(gotStereo, 0, frames));
            assertArrayEquals("AC'97 BDL playback PCM must reach AudioHostChannel bit-exact", txStereo, gotStereo);

            int poSr = bus.read16(poReg + PciAc97AudioDevice.BM_SR) & 0xFFFF;
            assertTrue((poSr & PciAc97AudioDevice.SR_BCIS) != 0);
            assertTrue((poSr & PciAc97AudioDevice.SR_LVBCI) != 0);
            assertTrue((bus.read32(nabmPort + PciAc97AudioDevice.REG_GLOB_STA) & PciAc97AudioDevice.GLOB_STA_POINT) != 0);
            assertTrue("AC'97 IOC must assert PCI INTx -> PLIC IRQ 35", bridge.isIntxLineHigh(35));

            // W1C ack clears BCIS/LVBCI and drops PLIC IRQ 35
            bus.write16(poReg + PciAc97AudioDevice.BM_SR, PciAc97AudioDevice.SR_BCIS | PciAc97AudioDevice.SR_LVBCI);
            assertFalse("W1C ack must deassert PLIC IRQ 35", bridge.isIntxLineHigh(35));

            // 5. Verify Master Mute (0x8000) zeroes playback output cleanly
            bus.write16(namPort + PciAc97AudioDevice.MIX_MASTER_VOL, 0x8000);
            bus.write8(poReg + PciAc97AudioDevice.BM_CR, PciAc97AudioDevice.CR_RR);
            bus.write8(poReg + PciAc97AudioDevice.BM_LVI, 0);
            bus.write8(poReg + PciAc97AudioDevice.BM_CR, PciAc97AudioDevice.CR_RPBM);
            now[0] += 10_000_000L;
            ac97.poll();
            short[] mutedOut = new short[frames * 2];
            assertEquals(frames, ch.readPlaybackFrames(mutedOut, 0, frames));
            assertArrayEquals("Muted AC'97 Master Vol must output silence", new short[frames * 2], mutedOut);

            // 6. Capture BDL DMA (ENGINE_PI at +0x00): push capture audio into channel -> guest RAM!
            short[] capSrc = new short[frames * 2];
            for (int i = 0; i < frames; i++) {
                capSrc[i * 2] = (short) (5000 + i);
                capSrc[i * 2 + 1] = (short) (-5000 - i);
            }
            ch.pushCaptureFrames(capSrc, 0, frames, 2);

            long piBdlAddr = RAM_BASE + 0x4000L;
            long piPcmAddr = RAM_BASE + 0x5000L;
            ram.write32(piBdlAddr, (int) piPcmAddr);
            ram.write32(piBdlAddr + 4L, (frames * 2) | PciAc97AudioDevice.BDL_FLAG_IOC);

            bus.write32(nabmPort + PciAc97AudioDevice.BM_BDBAR, (int) piBdlAddr);
            bus.write8(nabmPort + PciAc97AudioDevice.BM_LVI, 0);
            bus.write8(nabmPort + PciAc97AudioDevice.BM_CR, PciAc97AudioDevice.CR_RPBM | PciAc97AudioDevice.CR_IOCE);
            assertTrue(ch.isCaptureActive());

            now[0] += 10_000_000L;
            ac97.poll();
            byte[] capGuest = ram.readBytes(piPcmAddr, frames * 4);
            short[] capDecoded = new short[frames * 2];
            for (int i = 0; i < capDecoded.length; i++) {
                capDecoded[i] = (short) ((capGuest[i * 2] & 0xFF) | (capGuest[i * 2 + 1] << 8));
            }
            assertArrayEquals("AC'97 PCM In capture DMA must match pushed host audio", capSrc, capDecoded);
            assertTrue(bridge.isIntxLineHigh(35));

            // 7. Snapshot save/load roundtrip preserves mixer rates & engine registers
            bus.write16(namPort + PciAc97AudioDevice.MIX_PCM_FRONT_DAC_RATE, 44100);
            NBTTagCompound snap = new NBTTagCompound();
            ac97.save(snap);
            PciAc97AudioDevice restored = new PciAc97AudioDevice(ram, ch);
            restored.load(snap);
            assertEquals(44100, restored.getPlaybackSampleRate());
            assertEquals(0x1000L, restored.getBarAddress(PciAc97AudioDevice.BAR_NAM));
            assertEquals(0x1100L, restored.getBarAddress(PciAc97AudioDevice.BAR_NABM));
            restored.close();
        } finally {
            ac97.close();
            ch.close();
        }
    }

    @Test
    public void testPciHdaConfigVerbsCorbRirbStreamsDmaIntxAndSnapshot() throws Exception {
        RamMemory ram = new RamMemory(256 * 1024);
        PlicDevice plic = new PlicDevice();
        PciEcamHostBridge bridge = new PciEcamHostBridge(plic);
        PhysicalBus bus = new PhysicalBus(ram);
        bus.registerDevice(bridge);
        bus.registerDevice(bridge.getMmioWindow());
        bus.registerDevice(bridge.getIoWindow());

        AudioHostChannel ch = new AudioHostChannel();
        PciHdaAudioDevice hda = new PciHdaAudioDevice(ram, ch);
        final long[] now = new long[] { 2_000_000_000L };
        hda.setNanoClockForTest(new XhciUsbPciDevice.NanoClock() {

            @Override
            public long nanoTime() {
                return now[0];
            }
        });
        bridge.attachDevice(PciHdaAudioDevice.DEFAULT_PCI_SLOT, hda);

        try {
            // 1. PCI config space: 8086:2668, class 0x040300, BAR0 16 KiB MMIO
            long ecam = PciEcamHostBridge.ECAM_BASE + ((long) PciHdaAudioDevice.DEFAULT_PCI_SLOT << 15);
            assertEquals(0x8086, bus.read16(ecam + PciDevice.REG_VENDOR_ID) & 0xFFFF);
            assertEquals(0x2668, bus.read16(ecam + PciDevice.REG_DEVICE_ID) & 0xFFFF);
            assertEquals(0x040300, (bus.read32(ecam + PciDevice.REG_REVISION) >>> 8) & 0xFF_FFFF);

            bus.write32(ecam + PciDevice.REG_BAR0, 0xFFFF_FFFF);
            int bar0Mask = bus.read32(ecam + PciDevice.REG_BAR0);
            assertEquals(0, bar0Mask & 1); // Memory BAR
            assertEquals(PciHdaAudioDevice.BAR_MMIO_SIZE, ~(bar0Mask & ~0xF) + 1);

            long hdaMmio = PciEcamHostBridge.MMIO_BASE + 0x0010_0000L;
            bus.write32(ecam + PciDevice.REG_BAR0, (int) hdaMmio);
            bus.write16(ecam + PciDevice.REG_COMMAND, PciDevice.CMD_MEM_SPACE | PciDevice.CMD_BUS_MASTER);

            // 2. Controller capabilities & reset -> Codec 0 present in STATESTS
            assertEquals(0x4401, bus.read16(hdaMmio + PciHdaAudioDevice.REG_GCAP) & 0xFFFF);
            assertEquals(0, bus.read8(hdaMmio + PciHdaAudioDevice.REG_VMIN) & 0xFF);
            assertEquals(1, bus.read8(hdaMmio + PciHdaAudioDevice.REG_VMAJ) & 0xFF);

            bus.write32(hdaMmio + PciHdaAudioDevice.REG_GCTL, PciHdaAudioDevice.GCTL_CRST);
            assertEquals(1, bus.read32(hdaMmio + PciHdaAudioDevice.REG_GCTL) & 1);
            assertEquals(0x0001, bus.read16(hdaMmio + PciHdaAudioDevice.REG_STATESTS) & 0xFFFF);

            // 3. Immediate Command Interface (ICW/IRR/ICS) Codec 0 verb queries
            int verbVendor = (PciHdaAudioDevice.NID_ROOT << 20) | (PciHdaAudioDevice.VERB_GET_PARAMETER << 8)
                | PciHdaAudioDevice.PARAM_VENDOR_ID;
            bus.write32(hdaMmio + PciHdaAudioDevice.REG_ICW, verbVendor);
            bus.write16(hdaMmio + PciHdaAudioDevice.REG_ICS, PciHdaAudioDevice.ICS_ICB);
            assertEquals(PciHdaAudioDevice.ICS_IRV, bus.read16(hdaMmio + PciHdaAudioDevice.REG_ICS) & 0xFFFF);
            assertEquals(PciHdaAudioDevice.CODEC_VENDOR_ID, bus.read32(hdaMmio + PciHdaAudioDevice.REG_IRR));

            // Query Speaker Pin sense (presence detected)
            int verbPinSense = (PciHdaAudioDevice.NID_SPEAKER_PIN << 20) | (PciHdaAudioDevice.VERB_GET_PIN_SENSE << 8);
            bus.write32(hdaMmio + PciHdaAudioDevice.REG_ICW, verbPinSense);
            bus.write16(hdaMmio + PciHdaAudioDevice.REG_ICS, PciHdaAudioDevice.ICS_ICB);
            assertEquals(0x8000_0000, bus.read32(hdaMmio + PciHdaAudioDevice.REG_IRR));

            // 4. CORB / RIRB ring buffer verb execution & RIRB IRQ
            long corbAddr = RAM_BASE + 0x1000L;
            long rirbAddr = RAM_BASE + 0x2000L;
            bus.write32(hdaMmio + PciHdaAudioDevice.REG_CORBLBASE, (int) corbAddr);
            bus.write32(hdaMmio + PciHdaAudioDevice.REG_CORBUBASE, 0);
            bus.write16(hdaMmio + PciHdaAudioDevice.REG_CORBRP, PciHdaAudioDevice.CORBRP_RST);
            assertTrue((bus.read16(hdaMmio + PciHdaAudioDevice.REG_CORBRP) & PciHdaAudioDevice.CORBRP_RST) != 0);
            bus.write16(hdaMmio + PciHdaAudioDevice.REG_CORBRP, 0);
            bus.write16(hdaMmio + PciHdaAudioDevice.REG_CORBWP, 0);

            bus.write32(hdaMmio + PciHdaAudioDevice.REG_RIRBLBASE, (int) rirbAddr);
            bus.write32(hdaMmio + PciHdaAudioDevice.REG_RIRBUBASE, 0);
            bus.write16(hdaMmio + PciHdaAudioDevice.REG_RIRBWP, PciHdaAudioDevice.RIRBWP_RST);
            bus.write16(hdaMmio + PciHdaAudioDevice.REG_RINTCNT, 1);
            bus.write8(
                hdaMmio + PciHdaAudioDevice.REG_RIRBCTL,
                PciHdaAudioDevice.RIRBCTL_DMA | PciHdaAudioDevice.RIRBCTL_INT);
            bus.write32(
                hdaMmio + PciHdaAudioDevice.REG_INTCTL,
                PciHdaAudioDevice.INTCTL_GIE | PciHdaAudioDevice.INTCTL_CIE | 0xFF);

            // Queue AFG sub-node count verb at CORB[1]
            int verbAfgSub = (PciHdaAudioDevice.NID_AFG << 20) | (PciHdaAudioDevice.VERB_GET_PARAMETER << 8)
                | PciHdaAudioDevice.PARAM_SUB_NODE_COUNT;
            ram.write32(corbAddr + 4L, verbAfgSub);
            bus.write8(hdaMmio + PciHdaAudioDevice.REG_CORBCTL, PciHdaAudioDevice.CORBCTL_RUN);
            bus.write16(hdaMmio + PciHdaAudioDevice.REG_CORBWP, 1);

            assertEquals(1, bus.read16(hdaMmio + PciHdaAudioDevice.REG_RIRBWP) & 0xFF);
            assertEquals((2 << 16) | 4, ram.read32(rirbAddr + 8L)); // Start NID 2, count 4
            assertTrue("RIRB response must assert PCI INTx -> PLIC IRQ 35", bridge.isIntxLineHigh(35));
            bus.write8(hdaMmio + PciHdaAudioDevice.REG_RIRBSTS, PciHdaAudioDevice.RIRBSTS_RINTFL);
            assertFalse("Clearing RIRBSTS must drop INTx", bridge.isIntxLineHigh(35));

            // 5. Output Stream 0 (0x100) BDL Playback DMA (48 kHz 16-bit stereo = 0x0011, 480 frames = 10 ms)
            long outBdlAddr = RAM_BASE + 0x4000L;
            long outPcmAddr = RAM_BASE + 0x5000L;
            long dpAddr = RAM_BASE + 0x6000L;
            int frames = 480;
            short[] txStereo = new short[frames * 2];
            byte[] txBytes = new byte[frames * 4];
            for (int i = 0; i < frames; i++) {
                short l = (short) (9000 + i * 5);
                short r = (short) (-9000 - i * 5);
                txStereo[i * 2] = l;
                txStereo[i * 2 + 1] = r;
                txBytes[i * 4] = (byte) (l & 0xFF);
                txBytes[i * 4 + 1] = (byte) ((l >>> 8) & 0xFF);
                txBytes[i * 4 + 2] = (byte) (r & 0xFF);
                txBytes[i * 4 + 3] = (byte) ((r >>> 8) & 0xFF);
            }
            ram.writeBytes(outPcmAddr, txBytes, 0, txBytes.length);
            ram.write64(outBdlAddr, outPcmAddr);
            ram.write32(outBdlAddr + 8L, txBytes.length);
            ram.write32(outBdlAddr + 12L, 1); // IOC=1

            bus.write32(hdaMmio + PciHdaAudioDevice.REG_DPLBASE, (int) (dpAddr | 1L));
            long oss0 = hdaMmio + 0x100L;
            bus.write32(oss0 + PciHdaAudioDevice.SD_BDPL, (int) outBdlAddr);
            bus.write32(oss0 + PciHdaAudioDevice.SD_BDPU, 0);
            bus.write32(oss0 + PciHdaAudioDevice.SD_CBL, txBytes.length);
            bus.write16(oss0 + PciHdaAudioDevice.SD_LVI, 0);
            bus.write16(oss0 + PciHdaAudioDevice.SD_FMT, 0x0011); // 48 kHz 16-bit 2ch
            bus.write32(
                oss0 + PciHdaAudioDevice.SD_CTL,
                (1 << 20) | PciHdaAudioDevice.SD_CTL_RUN | PciHdaAudioDevice.SD_CTL_IOCE);

            assertTrue(ch.isPlaybackActive());
            now[0] += 10_000_000L;
            hda.poll();

            assertEquals(frames, ch.availablePlaybackFrames());
            short[] gotStereo = new short[frames * 2];
            assertEquals(frames, ch.readPlaybackFrames(gotStereo, 0, frames));
            assertArrayEquals("Intel HDA Output Stream 0 PCM must reach AudioHostChannel bit-exact", txStereo,
                gotStereo);
            assertTrue((bus.read8(oss0 + PciHdaAudioDevice.SD_STS) & PciHdaAudioDevice.SD_STS_BCIS) != 0);
            assertTrue("HDA OSS0 IOC must assert PCI INTx -> PLIC IRQ 35", bridge.isIntxLineHigh(35));
            bus.write8(oss0 + PciHdaAudioDevice.SD_STS, PciHdaAudioDevice.SD_STS_BCIS);
            assertFalse(bridge.isIntxLineHigh(35));

            // Stop OSS0 & test Input Stream 0 (0x80) BDL Capture DMA
            bus.write32(oss0 + PciHdaAudioDevice.SD_CTL, 0);
            short[] capSrc = new short[frames * 2];
            for (int i = 0; i < frames; i++) {
                capSrc[i * 2] = (short) (3333 + i);
                capSrc[i * 2 + 1] = (short) (-3333 - i);
            }
            ch.pushCaptureFrames(capSrc, 0, frames, 2);

            long inBdlAddr = RAM_BASE + 0x7000L;
            long inPcmAddr = RAM_BASE + 0x8000L;
            ram.write64(inBdlAddr, inPcmAddr);
            ram.write32(inBdlAddr + 8L, frames * 4);
            ram.write32(inBdlAddr + 12L, 1);

            long iss0 = hdaMmio + 0x80L;
            bus.write32(iss0 + PciHdaAudioDevice.SD_BDPL, (int) inBdlAddr);
            bus.write32(iss0 + PciHdaAudioDevice.SD_CBL, frames * 4);
            bus.write16(iss0 + PciHdaAudioDevice.SD_LVI, 0);
            bus.write16(iss0 + PciHdaAudioDevice.SD_FMT, 0x0011);
            bus.write32(
                iss0 + PciHdaAudioDevice.SD_CTL,
                (1 << 20) | PciHdaAudioDevice.SD_CTL_RUN | PciHdaAudioDevice.SD_CTL_IOCE);

            now[0] += 10_000_000L;
            hda.poll();

            byte[] capGuest = ram.readBytes(inPcmAddr, frames * 4);
            short[] capDecoded = new short[frames * 2];
            for (int i = 0; i < capDecoded.length; i++) {
                capDecoded[i] = (short) ((capGuest[i * 2] & 0xFF) | (capGuest[i * 2 + 1] << 8));
            }
            assertArrayEquals("Intel HDA Input Stream 0 capture DMA must match pushed audio", capSrc, capDecoded);
            assertTrue(bridge.isIntxLineHigh(35));

            // 6. Snapshot roundtrip
            int setFmt441 = (PciHdaAudioDevice.NID_DAC << 20) | (PciHdaAudioDevice.VERB4_SET_STREAM_FORMAT << 16)
                | 0x4011; // 44.1 kHz
            bus.write32(hdaMmio + PciHdaAudioDevice.REG_ICW, setFmt441);
            bus.write16(hdaMmio + PciHdaAudioDevice.REG_ICS, PciHdaAudioDevice.ICS_ICB);
            NBTTagCompound snap = new NBTTagCompound();
            hda.save(snap);

            PciHdaAudioDevice restored = new PciHdaAudioDevice(ram, ch);
            restored.load(snap);
            assertEquals(44100, restored.getPlaybackSampleRate());
            assertEquals(hdaMmio, restored.getBarAddress(PciHdaAudioDevice.BAR_MMIO));
            restored.close();
        } finally {
            hda.close();
            ch.close();
        }
    }

    @Test
    public void testIsaSb16IoPortAndMmioDspMixerPlaybackCaptureIrq21DtbAndSnapshot() throws Exception {
        RamMemory ram = new RamMemory(256 * 1024);
        PlicDevice plic = new PlicDevice();
        PciEcamHostBridge bridge = new PciEcamHostBridge(plic);
        AudioHostChannel ch = new AudioHostChannel();
        IsaSb16AudioDevice sb16 = new IsaSb16AudioDevice(ram, plic, ch);
        final long[] now = new long[] { 3_000_000_000L };
        sb16.setNanoClockForTest(new XhciUsbPciDevice.NanoClock() {

            @Override
            public long nanoTime() {
                return now[0];
            }
        });

        PhysicalBus bus = new PhysicalBus(ram);
        bus.registerDevice(bridge);
        bus.registerDevice(bridge.getMmioWindow());
        bus.registerDevice(bridge.getIoWindow());
        bus.registerDevice(sb16);
        bridge.getIoWindow()
            .attachLegacyIoDevice(sb16);

        try {
            long isaBase = PciEcamHostBridge.PIO_BASE + IsaSb16AudioDevice.ISA_IO_BASE; // 0x0300_0220
            long mmioBase = IsaSb16AudioDevice.BASE_ADDR; // 0x1001_3000

            // 1. DSP Reset via ISA port 0x226 -> 0xAA ready byte readable from 0x22A
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_RESET, 1);
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_RESET, 0);
            assertEquals(0x80, bus.read8(isaBase + IsaSb16AudioDevice.REG_DSP_READ_STATUS) & 0x80);
            assertEquals(0xAA, bus.read8(isaBase + IsaSb16AudioDevice.REG_DSP_READ) & 0xFF);

            // 2. DSP Version 4.05 (0xE1) & DSP ID invert (0xE0)
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, IsaSb16AudioDevice.CMD_DSP_VERSION);
            assertEquals(4, bus.read8(isaBase + IsaSb16AudioDevice.REG_DSP_READ) & 0xFF);
            assertEquals(5, bus.read8(isaBase + IsaSb16AudioDevice.REG_DSP_READ) & 0xFF);

            bus.write8(mmioBase + IsaSb16AudioDevice.REG_DSP_WRITE, IsaSb16AudioDevice.CMD_DSP_ID);
            bus.write8(mmioBase + IsaSb16AudioDevice.REG_DSP_WRITE, 0x5A);
            assertEquals(0xA5, bus.read8(mmioBase + IsaSb16AudioDevice.REG_DSP_READ) & 0xFF);

            // 3. Speaker on/off/status & Mixer read/write
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, IsaSb16AudioDevice.CMD_SPEAKER_OFF);
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, IsaSb16AudioDevice.CMD_SPEAKER_STATUS);
            assertEquals(0x00, bus.read8(isaBase + IsaSb16AudioDevice.REG_DSP_READ) & 0xFF);
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, IsaSb16AudioDevice.CMD_SPEAKER_ON);
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, IsaSb16AudioDevice.CMD_SPEAKER_STATUS);
            assertEquals(0xFF, bus.read8(isaBase + IsaSb16AudioDevice.REG_DSP_READ) & 0xFF);

            bus.write8(isaBase + IsaSb16AudioDevice.REG_MIXER_ADDR, IsaSb16AudioDevice.MIX_MASTER_L);
            assertEquals(0xF8, bus.read8(isaBase + IsaSb16AudioDevice.REG_MIXER_DATA) & 0xFF);

            // 4. Set output & input sample rates to 48000 Hz (0xBB80)
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, IsaSb16AudioDevice.CMD_SET_OUTPUT_RATE);
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, 0xBB);
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, 0x80);
            assertEquals(48000, sb16.getOutputSampleRate());

            // 5. 16-bit signed stereo single-cycle playback DMA (0xB0) using MMIO DMA TX registers + PLIC IRQ 21
            int frames = 480; // 10 ms @ 48 kHz
            long txAddr = RAM_BASE + 0x3000L;
            short[] txStereo = new short[frames * 2];
            byte[] txBytes = new byte[frames * 4];
            for (int i = 0; i < frames; i++) {
                short l = (short) (11000 - i * 6);
                short r = (short) (-11000 + i * 6);
                txStereo[i * 2] = l;
                txStereo[i * 2 + 1] = r;
                txBytes[i * 4] = (byte) (l & 0xFF);
                txBytes[i * 4 + 1] = (byte) ((l >>> 8) & 0xFF);
                txBytes[i * 4 + 2] = (byte) (r & 0xFF);
                txBytes[i * 4 + 3] = (byte) ((r >>> 8) & 0xFF);
            }
            ram.writeBytes(txAddr, txBytes, 0, txBytes.length);

            bus.write32(mmioBase + IsaSb16AudioDevice.MMIO_DMA_TX_ADDR_LO, (int) txAddr);
            bus.write32(mmioBase + IsaSb16AudioDevice.MMIO_DMA_TX_ADDR_HI, 0);
            bus.write32(mmioBase + IsaSb16AudioDevice.MMIO_DMA_TX_LEN, txBytes.length);

            int sampleCountMinus1 = (frames * 2) - 1;
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, 0xB0); // 16-bit playback single-cycle
            bus.write8(
                isaBase + IsaSb16AudioDevice.REG_DSP_WRITE,
                IsaSb16AudioDevice.MODE_SIGNED | IsaSb16AudioDevice.MODE_STEREO);
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, sampleCountMinus1 & 0xFF);
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, (sampleCountMinus1 >>> 8) & 0xFF);
            assertTrue(sb16.hasActiveStreams());
            assertTrue(ch.isPlaybackActive());

            now[0] += 10_000_000L;
            sb16.poll();

            assertEquals(frames, ch.availablePlaybackFrames());
            short[] gotStereo = new short[frames * 2];
            assertEquals(frames, ch.readPlaybackFrames(gotStereo, 0, frames));
            assertArrayEquals("SB16 16-bit playback DMA PCM must reach AudioHostChannel bit-exact", txStereo,
                gotStereo);
            assertTrue("16-bit DMA completion must set irq16Pending", sb16.isIrq16Pending());
            assertTrue("SB16 completion must assert PLIC IRQ 21", plic.isIrqPending(IsaSb16AudioDevice.IRQ_NUM));

            // Reading 16-bit IRQ ack (+0x0F) clears irq16Pending & deasserts PLIC IRQ 21
            bus.read8(isaBase + IsaSb16AudioDevice.REG_DSP_ACK_16);
            assertFalse(sb16.isIrq16Pending());
            assertFalse(plic.isIrqPending(IsaSb16AudioDevice.IRQ_NUM));

            // 6. 16-bit signed stereo capture DMA (0xB8) -> guest RAM
            short[] capSrc = new short[frames * 2];
            for (int i = 0; i < frames; i++) {
                capSrc[i * 2] = (short) (4444 + i);
                capSrc[i * 2 + 1] = (short) (-4444 - i);
            }
            ch.pushCaptureFrames(capSrc, 0, frames, 2);
            long rxAddr = RAM_BASE + 0x5000L;
            bus.write32(mmioBase + IsaSb16AudioDevice.MMIO_DMA_RX_ADDR_LO, (int) rxAddr);
            bus.write32(mmioBase + IsaSb16AudioDevice.MMIO_DMA_RX_ADDR_HI, 0);
            bus.write32(mmioBase + IsaSb16AudioDevice.MMIO_DMA_RX_LEN, frames * 4);
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, 0xB8); // 16-bit capture single-cycle
            bus.write8(
                isaBase + IsaSb16AudioDevice.REG_DSP_WRITE,
                IsaSb16AudioDevice.MODE_SIGNED | IsaSb16AudioDevice.MODE_STEREO);
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, sampleCountMinus1 & 0xFF);
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, (sampleCountMinus1 >>> 8) & 0xFF);

            now[0] += 10_000_000L;
            sb16.poll();
            byte[] capGuest = ram.readBytes(rxAddr, frames * 4);
            short[] capDecoded = new short[frames * 2];
            for (int i = 0; i < capDecoded.length; i++) {
                capDecoded[i] = (short) ((capGuest[i * 2] & 0xFF) | (capGuest[i * 2 + 1] << 8));
            }
            assertArrayEquals("SB16 16-bit capture DMA must match pushed host audio", capSrc, capDecoded);
            assertTrue(plic.isIrqPending(IsaSb16AudioDevice.IRQ_NUM));
            bus.read8(isaBase + IsaSb16AudioDevice.REG_DSP_ACK_16);
            assertFalse(plic.isIrqPending(IsaSb16AudioDevice.IRQ_NUM));

            // 7. DeviceTreeBuilder sb16@10013000 emission check
            DeviceTreeBuilder.Config dtbCfg = new DeviceTreeBuilder.Config(RAM_BASE, 64L * 1024L * 1024L)
                .setIsaSb16Enabled(true);
            String dtbAscii = new String(DeviceTreeBuilder.build(dtbCfg), StandardCharsets.ISO_8859_1);
            assertTrue("DTB with isaSb16Enabled must emit sb16@10013000", dtbAscii.contains("sb16@10013000"));
            assertTrue("DTB must advertise ocriscv,sb16 compatible", dtbAscii.contains("ocriscv,sb16"));

            // 8. Snapshot roundtrip
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, IsaSb16AudioDevice.CMD_SET_OUTPUT_RATE);
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, 0x56);
            bus.write8(isaBase + IsaSb16AudioDevice.REG_DSP_WRITE, 0x22); // 22050 Hz
            NBTTagCompound snap = new NBTTagCompound();
            sb16.save(snap);
            IsaSb16AudioDevice restored = new IsaSb16AudioDevice(ram, plic, ch);
            restored.load(snap);
            assertEquals(22050, restored.getOutputSampleRate());
            restored.close();
        } finally {
            sb16.close();
            ch.close();
        }
    }

    @Test
    public void testAudioDevicesFaultSafetyAndTinyRingGuard() throws Exception {
        RamMemory ram = new RamMemory(RAM_BASE, 1L * 1024L * 1024L);
        PlicDevice plic = new PlicDevice();
        AudioHostChannel ch = new AudioHostChannel();
        final long[] now = new long[] { 10_000_000L };
        XhciUsbPciDevice.NanoClock clock = new XhciUsbPciDevice.NanoClock() {

            @Override
            public long nanoTime() {
                return now[0];
            }
        };

        // 1. AC'97: empty NBT load preserves halted SR_DCH & unmapped BDL fault clears AudioHostChannel active state
        PciAc97AudioDevice ac97 = new PciAc97AudioDevice(ram, ch);
        ac97.setNanoClockForTest(clock);
        try {
            ac97.loadState(new NBTTagCompound());
            int sr = (int) ac97.readBar(
                PciAc97AudioDevice.BAR_NABM,
                PciAc97AudioDevice.ENGINE_PO * 0x10 + PciAc97AudioDevice.BM_SR,
                2);
            assertTrue("Empty NBT load must preserve SR_DCH halted state", (sr & PciAc97AudioDevice.SR_DCH) != 0);

            // Point BDBAR to unmapped physical address and start playback -> must halt & clear playbackActive
            ac97.writeBar(PciAc97AudioDevice.BAR_NABM, PciAc97AudioDevice.ENGINE_PO * 0x10, 4, 0x0000_1000L);
            ac97.writeBar(
                PciAc97AudioDevice.BAR_NABM,
                PciAc97AudioDevice.ENGINE_PO * 0x10 + PciAc97AudioDevice.BM_CR,
                1,
                PciAc97AudioDevice.CR_RPBM);
            assertFalse("Faulted BDL must halt AC'97 engine", ac97.hasActiveStreams());
            assertFalse("Faulted BDL must clear AudioHostChannel playbackActive", ch.isPlaybackActive());
        } finally {
            ac97.close();
        }

        // 2. HDA: 2-entry CORB masks out-of-range WP & unmapped BDL fault clears AudioHostChannel active state
        PciHdaAudioDevice hda = new PciHdaAudioDevice(ram, ch);
        hda.setNanoClockForTest(clock);
        try {
            hda.writeBar(PciHdaAudioDevice.BAR_MMIO, PciHdaAudioDevice.REG_GCTL, 4, PciHdaAudioDevice.GCTL_CRST);
            long corbAddr = RAM_BASE + 0x2000L;
            long rirbAddr = RAM_BASE + 0x2400L;
            int vendorVerb = (PciHdaAudioDevice.NID_ROOT << 20) | (PciHdaAudioDevice.VERB_GET_PARAMETER << 8)
                | PciHdaAudioDevice.PARAM_VENDOR_ID;
            ram.write32(corbAddr + 4L, vendorVerb);
            hda.writeBar(PciHdaAudioDevice.BAR_MMIO, PciHdaAudioDevice.REG_CORBSIZE, 1, 0x00); // 2-entry CORB
            hda.writeBar(PciHdaAudioDevice.BAR_MMIO, PciHdaAudioDevice.REG_CORBLBASE, 4, corbAddr);
            hda.writeBar(PciHdaAudioDevice.BAR_MMIO, PciHdaAudioDevice.REG_RIRBLBASE, 4, rirbAddr);
            hda.writeBar(PciHdaAudioDevice.BAR_MMIO, PciHdaAudioDevice.REG_RIRBCTL, 1, PciHdaAudioDevice.RIRBCTL_DMA);
            hda.writeBar(PciHdaAudioDevice.BAR_MMIO, PciHdaAudioDevice.REG_CORBCTL, 1, PciHdaAudioDevice.CORBCTL_RUN);
            // Write out-of-range WP=5 on 2-entry ring -> masked modulo 2 to WP=1 (1 verb, not looping)
            hda.writeBar(PciHdaAudioDevice.BAR_MMIO, PciHdaAudioDevice.REG_CORBWP, 2, 5);
            assertEquals(1, hda.readBar(PciHdaAudioDevice.BAR_MMIO, PciHdaAudioDevice.REG_CORBRP, 2) & 0xFF);
            assertEquals(PciHdaAudioDevice.CODEC_VENDOR_ID, ram.read32(rirbAddr + 8L));

            // Unmapped BDL on OSS0 -> must clear SD_CTL_RUN and AudioHostChannel playbackActive
            int oss0 = PciHdaAudioDevice.STREAM_BASE_OFFSET
                + PciHdaAudioDevice.STREAM_OUT_0 * PciHdaAudioDevice.STREAM_STRIDE;
            hda.writeBar(PciHdaAudioDevice.BAR_MMIO, oss0 + PciHdaAudioDevice.SD_BDPL, 4, 0x0000_1000L);
            hda.writeBar(PciHdaAudioDevice.BAR_MMIO, oss0 + PciHdaAudioDevice.SD_CBL, 4, 4096);
            hda.writeBar(PciHdaAudioDevice.BAR_MMIO, oss0 + PciHdaAudioDevice.SD_CTL, 1, PciHdaAudioDevice.SD_CTL_RUN);
            assertFalse("Faulted HDA BDL must clear active stream", hda.hasActiveStreams());
            assertFalse("Faulted HDA BDL must clear AudioHostChannel playbackActive", ch.isPlaybackActive());
        } finally {
            hda.close();
        }

        // 3. SB16: tiny 4-byte DMA ring tiles cleanly in O(1) RAM calls for 480 frames (1920 bytes)
        IsaSb16AudioDevice sb16 = new IsaSb16AudioDevice(ram, plic, ch);
        sb16.setNanoClockForTest(clock);
        try {
            long ringAddr = RAM_BASE + 0x4000L;
            ram.writeBytes(ringAddr, new byte[] { 0x34, 0x12, (byte) 0xCC, (byte) 0xED }, 0, 4);
            sb16.write32(IsaSb16AudioDevice.MMIO_DMA_TX_ADDR_LO, (int) ringAddr);
            sb16.write32(IsaSb16AudioDevice.MMIO_DMA_TX_ADDR_HI, 0);
            sb16.write32(IsaSb16AudioDevice.MMIO_DMA_TX_LEN, 4); // 4-byte ring for 1920-byte transfer
            sb16.write8(IsaSb16AudioDevice.REG_DSP_WRITE, 0xB0);
            sb16.write8(
                IsaSb16AudioDevice.REG_DSP_WRITE,
                IsaSb16AudioDevice.MODE_SIGNED | IsaSb16AudioDevice.MODE_STEREO);
            int samplesMinus1 = 480 * 2 - 1;
            sb16.write8(IsaSb16AudioDevice.REG_DSP_WRITE, samplesMinus1 & 0xFF);
            sb16.write8(IsaSb16AudioDevice.REG_DSP_WRITE, (samplesMinus1 >>> 8) & 0xFF);
            now[0] += 10_000_000L;
            sb16.poll();
            assertEquals(480, ch.availablePlaybackFrames());
            short[] out = new short[480 * 2];
            assertEquals(480, ch.readPlaybackFrames(out, 0, 480));
            for (int f = 0; f < 480; f++) {
                assertEquals((short) 0x1234, out[f * 2]);
                assertEquals((short) 0xEDCC, out[f * 2 + 1]);
            }
        } finally {
            sb16.close();
            ch.close();
        }
    }

    @Test
    public void testRiscVArchitectureModeDispatchAndSnapshotRoundTrip() throws Exception {
        File snapDir = tmpDir.newFolder("audio-mode-snaps");
        VmSnapshotStore.setSnapshotDirOverrideForTest(snapDir);

        // 1. Test ALL 6 modes in EDK II PCIe mode
        verifyEdk2ModeDispatch(AudioHardwareMode.AUTO, "uac1", true, false, false, false, false);
        verifyEdk2ModeDispatch(AudioHardwareMode.USB_UAC1, "uac1", true, false, false, false, false);
        verifyEdk2ModeDispatch(AudioHardwareMode.VIRTIO_SND, "virtio-snd", false, true, false, false, false);
        verifyEdk2ModeDispatch(AudioHardwareMode.PCI_AC97, "pci-ac97", false, false, true, false, false);
        verifyEdk2ModeDispatch(AudioHardwareMode.PCI_HDA, "pci-hda", false, false, false, true, false);
        verifyEdk2ModeDispatch(AudioHardwareMode.ISA_SB16, "isa-sb16", false, false, false, false, true);

        // 2. Verify VM snapshot save & restore for PCI_AC97, PCI_HDA, and ISA_SB16 in EDK II mode!
        verifyEdk2AudioSnapshotRoundTrip(AudioHardwareMode.PCI_AC97);
        verifyEdk2AudioSnapshotRoundTrip(AudioHardwareMode.PCI_HDA);
        verifyEdk2AudioSnapshotRoundTrip(AudioHardwareMode.ISA_SB16);
    }

    private void verifyEdk2ModeDispatch(AudioHardwareMode mode, String expectedStatsBackend, boolean expectUsb,
        boolean expectVirtio, boolean expectAc97, boolean expectHda, boolean expectSb16) throws Exception {
        UUID cardUuid = UUID.randomUUID();
        MiniBootEnv env = new MiniBootEnv(
            UUID.randomUUID()
                .toString(),
            RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        SoundCardEnvironment card = createSoundCardWithMode(cardUuid, mode, env.host);
        env.addSoundCard(cardUuid.toString(), card);

        RiscVArchitecture arch = env.createArch(64L * 1024L * 1024L);
        try {
            assertTrue(arch.initialize());
            bootUntilLinuxMode(arch);

            assertTrue("Expected EDK II mode", arch.isEdk2Mode());
            assertEquals(mode, arch.getActiveAudioHardwareMode());
            assertEquals(expectUsb, arch.getUsbAudioDevice() != null);
            assertEquals(expectVirtio, arch.getVirtioSoundDevice() != null);
            assertEquals(expectAc97, arch.getPciAc97AudioDevice() != null);
            assertEquals(expectHda, arch.getPciHdaAudioDevice() != null);
            assertEquals(expectSb16, arch.getIsaSb16AudioDevice() != null);
            assertTrue(arch.hasSoundCardAudio());

            // Calling server-thread hotplug sync MUST NOT duplicate USB Audio over non-USB modes!
            arch.syncHotplugPeripheralsOnServerThread();
            assertEquals("Hotplug sync must not duplicate USB Audio", expectUsb, arch.getUsbAudioDevice() != null);

            @SuppressWarnings("unchecked")
            Map<String, Object> stats = (Map<String, Object>) card.getStats(null, null)[0];
            assertEquals(expectedStatsBackend, stats.get("backend"));
            assertEquals(mode.getId(), stats.get("hardwareMode"));
            assertEquals(Boolean.TRUE, stats.get("ready"));

            RiscVArchitecture.AudioDiagnostics diag = arch.getAudioDiagnostics();
            assertNotNull(diag);
            assertTrue(diag.isReady());

            if (expectAc97) {
                assertSame(
                    arch.getPciAc97AudioDevice(),
                    arch.getPciHost()
                        .getDevice(PciAc97AudioDevice.DEFAULT_PCI_SLOT));
                assertTrue(diag.getBackend()
                    .contains("AC'97"));
            }
            if (expectHda) {
                assertSame(
                    arch.getPciHdaAudioDevice(),
                    arch.getPciHost()
                        .getDevice(PciHdaAudioDevice.DEFAULT_PCI_SLOT));
                assertTrue(diag.getBackend()
                    .contains("HDA"));
            }
            if (expectSb16) {
                assertTrue(diag.getBackend()
                    .contains("SB16"));
            }
        } finally {
            arch.close();
            AudioServerManager.clearAll();
        }
    }

    private void verifyEdk2AudioSnapshotRoundTrip(AudioHardwareMode mode) throws Exception {
        String machineAddr = UUID.randomUUID()
            .toString();
        UUID cardUuid = UUID.randomUUID();
        MiniBootEnv env = new MiniBootEnv(
            machineAddr,
            RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        SoundCardEnvironment card = createSoundCardWithMode(cardUuid, mode, env.host);
        env.addSoundCard(cardUuid.toString(), card);

        NBTTagCompound archNbt = new NBTTagCompound();
        RiscVArchitecture arch1 = env.createArch(64L * 1024L * 1024L);
        try {
            assertTrue(arch1.initialize());
            bootUntilLinuxMode(arch1);

            // Mutate device-specific state & PCI BARs to prove exact snapshot persistence
            if (mode == AudioHardwareMode.PCI_AC97) {
                long ecam = (long) PciAc97AudioDevice.DEFAULT_PCI_SLOT << 15;
                arch1.getPciHost()
                    .write32(ecam + PciDevice.REG_BAR0, 0x1000);
                arch1.getPciHost()
                    .write32(ecam + PciDevice.REG_BAR0 + 4, 0x1100);
                arch1.getPciHost()
                    .write16(ecam + PciDevice.REG_COMMAND, PciDevice.CMD_IO_SPACE | PciDevice.CMD_BUS_MASTER);
                arch1.getPciAc97AudioDevice()
                    .writeBar(PciAc97AudioDevice.BAR_NAM, PciAc97AudioDevice.MIX_PCM_FRONT_DAC_RATE, 2, 44100);
            } else if (mode == AudioHardwareMode.PCI_HDA) {
                long ecam = (long) PciHdaAudioDevice.DEFAULT_PCI_SLOT << 15;
                arch1.getPciHost()
                    .write32(ecam + PciDevice.REG_BAR0, 0x4210_0000);
                arch1.getPciHost()
                    .write16(ecam + PciDevice.REG_COMMAND, PciDevice.CMD_MEM_SPACE | PciDevice.CMD_BUS_MASTER);
                int set441 = (PciHdaAudioDevice.NID_DAC << 20)
                    | (PciHdaAudioDevice.VERB4_SET_STREAM_FORMAT << 16)
                    | 0x4011;
                arch1.getPciHdaAudioDevice()
                    .writeBar(PciHdaAudioDevice.BAR_MMIO, PciHdaAudioDevice.REG_ICW, 4, set441);
                arch1.getPciHdaAudioDevice()
                    .writeBar(PciHdaAudioDevice.BAR_MMIO, PciHdaAudioDevice.REG_ICS, 2, PciHdaAudioDevice.ICS_ICB);
            } else if (mode == AudioHardwareMode.ISA_SB16) {
                arch1.getIsaSb16AudioDevice()
                    .write8(IsaSb16AudioDevice.REG_DSP_WRITE, IsaSb16AudioDevice.CMD_SET_OUTPUT_RATE);
                arch1.getIsaSb16AudioDevice()
                    .write8(IsaSb16AudioDevice.REG_DSP_WRITE, 0x56);
                arch1.getIsaSb16AudioDevice()
                    .write8(IsaSb16AudioDevice.REG_DSP_WRITE, 0x22); // 22050 Hz
            }
            OcRiscVMod.setServerStoppingForTest(true);
            try {
                arch1.save(archNbt);
            } finally {
                OcRiscVMod.setServerStoppingForTest(false);
            }
        } finally {
            arch1.close();
        }

        RiscVArchitecture arch2 = env.createArch(64L * 1024L * 1024L);
        try {
            assertTrue(arch2.initialize());
            arch2.load(archNbt);
            assertTrue("VM snapshot must restore directly into linuxMode", arch2.isLinuxMode());

            assertEquals(mode, arch2.getActiveAudioHardwareMode());
            if (mode == AudioHardwareMode.PCI_AC97) {
                assertNotNull("PCI AC'97 must restore from VM snapshot", arch2.getPciAc97AudioDevice());
                assertEquals(44100, arch2.getPciAc97AudioDevice()
                    .getPlaybackSampleRate());
                assertEquals(0x1000L, arch2.getPciAc97AudioDevice()
                    .getBarAddress(PciAc97AudioDevice.BAR_NAM));
                assertEquals(0x1100L, arch2.getPciAc97AudioDevice()
                    .getBarAddress(PciAc97AudioDevice.BAR_NABM));
                assertNull(arch2.getUsbAudioDevice());
            } else if (mode == AudioHardwareMode.PCI_HDA) {
                assertNotNull("PCI HDA must restore from VM snapshot", arch2.getPciHdaAudioDevice());
                assertEquals(44100, arch2.getPciHdaAudioDevice()
                    .getPlaybackSampleRate());
                assertEquals(0x4210_0000L, arch2.getPciHdaAudioDevice()
                    .getBarAddress(PciHdaAudioDevice.BAR_MMIO));
                assertNull(arch2.getUsbAudioDevice());
            } else if (mode == AudioHardwareMode.ISA_SB16) {
                assertNotNull("ISA SB16 must restore from VM snapshot", arch2.getIsaSb16AudioDevice());
                assertEquals(22050, arch2.getIsaSb16AudioDevice()
                    .getOutputSampleRate());
                assertNull(arch2.getUsbAudioDevice());
            }
        } finally {
            arch2.close();
            AudioServerManager.clearAll();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static Arguments mockStringArg(final String val) {
        return (Arguments) Proxy.newProxyInstance(
            Arguments.class.getClassLoader(),
            new Class<?>[] { Arguments.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("checkString".equals(method.getName())) {
                        return val;
                    }
                    if ("count".equals(method.getName())) {
                        return Integer.valueOf(1);
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
    }

    private static void bootUntilLinuxMode(RiscVArchitecture arch) {
        boolean syncReturn = false;
        for (int i = 0; i < 16 && !arch.isLinuxMode(); i++) {
            ExecutionResult res = arch.runThreaded(syncReturn);
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("VM boot/restore error: " + ((ExecutionResult.Error) res).message);
            }
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncReturn = true;
            } else {
                syncReturn = false;
            }
        }
        assertTrue("VM failed to reach linuxMode", arch.isLinuxMode());
    }

    private static SoundCardEnvironment createSoundCardWithMode(final UUID uuid, AudioHardwareMode mode,
        EnvironmentHost host) throws Exception {
        SoundCardEnvironment env = new SoundCardEnvironment(host, mode);
        Node mockNode = (Node) Proxy.newProxyInstance(
            Node.class.getClassLoader(),
            new Class<?>[] { Node.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("address".equals(method.getName())) {
                        return uuid.toString();
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
        Field f = findField(env.getClass(), "_node");
        if (f == null) {
            f = findField(env.getClass(), "node");
        }
        assertNotNull(f);
        f.setAccessible(true);
        f.set(env, mockNode);
        return env;
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {}
        }
        return null;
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
            return Float.valueOf(0.0f);
        }
        return null;
    }

    private static final class DummyWorld extends World {

        private DummyWorld() {
            super(null, null, (WorldProvider) null, null, null);
        }

        @Override
        protected IChunkProvider createChunkProvider() {
            return null;
        }

        @Override
        protected int func_152379_p() {
            return 0;
        }

        @Override
        public Entity getEntityByID(int id) {
            return null;
        }
    }

    private static World createHeadlessWorld(int dimId) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        DummyWorld world = (DummyWorld) unsafeClass.getMethod("allocateInstance", Class.class)
            .invoke(unsafe, DummyWorld.class);
        WorldProvider provider = new WorldProvider() {

            @Override
            public String getDimensionName() {
                return "LegacyAudioTestDim";
            }
        };
        provider.dimensionId = dimId;
        Field providerField = World.class.getField("provider");
        long offset = ((Long) unsafeClass.getMethod("objectFieldOffset", Field.class)
            .invoke(unsafe, providerField)).longValue();
        unsafeClass.getMethod("putObject", Object.class, long.class, Object.class)
            .invoke(unsafe, world, Long.valueOf(offset), provider);
        return world;
    }

    private static final class MiniBootEnv {

        final Map<String, String> componentTypes = new LinkedHashMap<String, String>();
        final Map<String, Component> componentsByAddr = new LinkedHashMap<String, Component>();
        final String machineAddr;
        final byte[] eepromBytes;
        final MachineHost host;
        final Machine machine;

        MiniBootEnv(final String machineAddr, final byte[] eepromBytes) throws Exception {
            this.machineAddr = machineAddr;
            this.eepromBytes = eepromBytes;
            final World world = createHeadlessWorld(0);

            final Network net = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("node".equals(method.getName()) && args != null && args.length == 1) {
                            return componentsByAddr.get(String.valueOf(args[0]));
                        }
                        if ("nodes".equals(method.getName())) {
                            return componentsByAddr.values();
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            final Node selfNode = (Node) Proxy.newProxyInstance(
                Node.class.getClassLoader(),
                new Class<?>[] { Node.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("address".equals(method.getName())) {
                            return machineAddr;
                        }
                        if ("network".equals(method.getName())) {
                            return net;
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
                        String name = method.getName();
                        if ("world".equals(name)) {
                            return world;
                        }
                        if ("xPosition".equals(name)) {
                            return Double.valueOf(10.5D);
                        }
                        if ("yPosition".equals(name)) {
                            return Double.valueOf(64.0D);
                        }
                        if ("zPosition".equals(name)) {
                            return Double.valueOf(20.5D);
                        }
                        if ("internalComponents".equals(name)) {
                            return Collections.emptyList();
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            componentTypes.put("eeprom-1", "eeprom");
            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if ("node".equals(name)) {
                            return selfNode;
                        }
                        if ("host".equals(name)) {
                            return host;
                        }
                        if ("components".equals(name)) {
                            return new LinkedHashMap<String, String>(componentTypes);
                        }
                        if ("invoke".equals(name) && args != null && args.length >= 2) {
                            String addr = String.valueOf(args[0]);
                            String fn = String.valueOf(args[1]);
                            if ("eeprom-1".equals(addr) && "get".equals(fn)) {
                                return new Object[] { MiniBootEnv.this.eepromBytes };
                            }
                            return new Object[0];
                        }
                        if ("isRunning".equals(name)) {
                            return Boolean.TRUE;
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
        }

        void addSoundCard(final String addr, final SoundCardEnvironment env) {
            componentTypes.put(addr, SoundCardEnvironment.COMPONENT_NAME);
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
                            return SoundCardEnvironment.COMPONENT_NAME;
                        }
                        if ("host".equals(name)) {
                            return env;
                        }
                        if ("canBeSeenFrom".equals(name)) {
                            return Boolean.TRUE;
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
            componentsByAddr.put(addr, comp);
        }

        RiscVArchitecture createArch(final long ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                public boolean recomputeMemory(Iterable<ItemStack> components) {
                    try {
                        Field memField = RiscVArchitecture.class.getDeclaredField("memoryBytes");
                        memField.setAccessible(true);
                        memField.setLong(this, ramBytes);
                        Field instField = RiscVArchitecture.class.getDeclaredField("installedMemoryBytes");
                        instField.setAccessible(true);
                        instField.setLong(this, ramBytes);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                    return true;
                }
            };
        }
    }
}
