package com.ocriscv.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.entity.Entity;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.chunk.IChunkProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.firmware.ElToritoGptScanner;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.oc.VmSnapshotStore;
import com.ocriscv.platform.UsbAudioDevice;
import com.ocriscv.platform.VirtioSoundDevice;
import com.ocriscv.storage.UefiNvramStore;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.EnvironmentHost;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Verifies server-thread Sound Card boot-scan capture (presence, {@link SoundCardEnvironment},
 * UUID, dimension ID, and host coordinates) across EDK II, Built-in UEFI, Direct Linux, and
 * Path-A fallback boots, plus all {@link RiscVArchitecture#syncHotplugPeripheralsOnServerThread()}
 * transitions.
 */
public class AudioBootScanAndHotplugTest {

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
    public void testEdk2BootScanCapturesSoundCardAndHostLocationOnServerThread() throws Exception {
        UUID cardUuid = UUID.fromString("11111111-2222-3333-4444-555555555555");
        String cardAddr = cardUuid.toString();

        StrictBootEnv env = new StrictBootEnv(
            UUID.randomUUID()
                .toString(),
            RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
            0,
            1.0D,
            2.0D,
            3.0D);
        SoundCardEnvironment card = createSoundCard(cardUuid, env.createTrackedHost(7, 123.5D, 65.0D, -456.5D));
        env.addSoundCard(cardAddr, card);

        RiscVArchitecture arch = env.createArch(64L * 1024L * 1024L);
        try {
            assertTrue(arch.initialize());
            bootWithPostScanMutation(arch, env, new Runnable() {

                @Override
                public void run() {
                    // Remove the Sound Card AFTER server-thread performLinuxBootScan() completes
                    // and BEFORE worker-thread finishLinuxBootScan() runs!
                    env.removeComponent(cardAddr);
                }
            });

            assertTrue("Expected EDK II mode", arch.isEdk2Mode());
            assertNotNull("UsbAudioDevice must attach using server-thread scanned Sound Card", arch.getUsbAudioDevice());
            assertNull("VirtioSoundDevice must not duplicate in EDK II mode", arch.getVirtioSoundDevice());
            assertEquals(
                "Sound Card lookup must NEVER touch OC network on worker thread",
                0,
                env.offThreadSoundNodeLookups.get());
            assertEquals(
                "Sound Card host coords/world must NEVER be queried on worker thread",
                0,
                env.offThreadHostGeoLookups.get());
            assertTrue("Sound Card lookup must occur on server thread", env.serverThreadSoundNodeLookups.get() > 0);
            assertTrue("Sound Card host coords must be captured on server thread", env.serverThreadHostGeoLookups.get() > 0);

            assertSame(arch.getAudioHostChannel(), card.getBoundChannel());
            assertSame(arch.getUsbAudioDevice(), card.getBoundUsbAudio());
            assertNull(card.getBoundVirtioSound());

            AudioServerManager.RegisteredAudioHost host = AudioServerManager.getHost(cardUuid);
            assertNotNull("AudioServerManager must register scanned Sound Card host", host);
            assertSame(arch.getAudioHostChannel(), host.channel);
            assertSame(card, host.soundCard);
            assertEquals(7, host.dimId);
            assertEquals(123.5D, host.hostX, 1e-9D);
            assertEquals(65.0D, host.hostY, 1e-9D);
            assertEquals(-456.5D, host.hostZ, 1e-9D);

            // Next server tick reconciles the removal cleanly!
            env.onServerThread.set(true);
            try {
                arch.syncHotplugPeripheralsOnServerThread();
            } finally {
                env.onServerThread.set(false);
            }
            assertNull("Removed Sound Card must detach on next server-thread sync", arch.getUsbAudioDevice());
            assertNull("Removed Sound Card must unregister from AudioServerManager", AudioServerManager.getHost(cardUuid));
            assertNull("Removed Sound Card environment must unbind", card.getBoundChannel());
        } finally {
            arch.close();
        }
    }

    @Test
    public void testEdk2BootScanAbsentThenInsertedBeforeFinishHotAttachesOnServerSync() throws Exception {
        final UUID cardUuid = UUID.fromString("15151515-2626-3737-4848-595959595959");
        final String cardAddr = cardUuid.toString();

        final StrictBootEnv env = new StrictBootEnv(
            UUID.randomUUID()
                .toString(),
            RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
            0,
            1.0D,
            2.0D,
            3.0D);
        final SoundCardEnvironment lateCard = createSoundCard(
            cardUuid,
            env.createTrackedHost(11, -12.5D, 75.0D, 84.5D));

        RiscVArchitecture arch = env.createArch(64L * 1024L * 1024L);
        try {
            assertTrue(arch.initialize());
            bootWithPostScanMutation(arch, env, new Runnable() {

                @Override
                public void run() {
                    // Insert Sound Card AFTER performLinuxBootScan() (absent) and BEFORE finishLinuxBootScan()!
                    env.addSoundCard(cardAddr, lateCard);
                }
            });

            assertTrue(arch.isEdk2Mode());
            assertNull(
                "finishLinuxBootScan() must honor server-thread scanned soundCardPresent=false",
                arch.getUsbAudioDevice());
            assertEquals(0, env.offThreadSoundNodeLookups.get());
            assertEquals(0, env.offThreadHostGeoLookups.get());
            assertNull(AudioServerManager.getHost(cardUuid));

            // Next MC server tick reconciles the late-inserted Sound Card via live USB Port 3 hot-plug!
            runServerSync(arch, env);
            assertNotNull(arch.getUsbAudioDevice());
            assertSame(arch.getAudioHostChannel(), lateCard.getBoundChannel());
            AudioServerManager.RegisteredAudioHost host = AudioServerManager.getHost(cardUuid);
            assertNotNull(host);
            assertSame(lateCard, host.soundCard);
            assertEquals(11, host.dimId);
            assertEquals(-12.5D, host.hostX, 1e-9D);
            assertEquals(75.0D, host.hostY, 1e-9D);
            assertEquals(84.5D, host.hostZ, 1e-9D);
        } finally {
            arch.close();
        }
    }

    @Test
    public void testBuiltInUefiBootScanCapturesSoundCardAndHostLocationOnServerThread() throws Exception {
        UUID cardUuid = UUID.fromString("22222222-3333-4444-5555-666666666666");
        String cardAddr = cardUuid.toString();

        StrictBootEnv env = new StrictBootEnv(
            UUID.randomUUID()
                .toString(),
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
            0,
            0.0D,
            0.0D,
            0.0D);
        byte[] efiPe = buildMinimalUefiWfiPe();
        byte[] fat12Esp = buildMinimalFat12Esp("BOOTRISCV64.EFI", efiPe);
        env.addUnmanagedDrive("uefi-drive-1", buildGptDiskWithEsp(fat12Esp));
        SoundCardEnvironment card = createSoundCard(cardUuid, env.createTrackedHost(-1, -42.5D, 80.0D, 99.5D));
        env.addSoundCard(cardAddr, card);

        RiscVArchitecture arch = env.createArch(32L * 1024L * 1024L);
        try {
            assertTrue(arch.initialize());
            bootWithPostScanMutation(arch, env, new Runnable() {

                @Override
                public void run() {
                    env.removeComponent(cardAddr);
                }
            });

            assertTrue("Expected Built-in UEFI linuxMode", arch.isLinuxMode());
            assertFalse("Expected Built-in UEFI (not EDK II)", arch.isEdk2Mode());
            assertNotNull("Expected Built-in UEFI firmware active (activateUefiBoot)", arch.getUefiFirmware());
            assertNotNull("VirtioSoundDevice must attach using server-thread scanned Sound Card",
                arch.getVirtioSoundDevice());
            assertNull("UsbAudioDevice must not attach in Built-in UEFI mode", arch.getUsbAudioDevice());
            assertEquals(0, env.offThreadSoundNodeLookups.get());
            assertEquals(0, env.offThreadHostGeoLookups.get());

            assertSame(arch.getAudioHostChannel(), card.getBoundChannel());
            assertSame(arch.getVirtioSoundDevice(), card.getBoundVirtioSound());
            assertNull(card.getBoundUsbAudio());

            AudioServerManager.RegisteredAudioHost host = AudioServerManager.getHost(cardUuid);
            assertNotNull(host);
            assertSame(arch.getAudioHostChannel(), host.channel);
            assertSame(card, host.soundCard);
            assertEquals(-1, host.dimId);
            assertEquals(-42.5D, host.hostX, 1e-9D);
            assertEquals(80.0D, host.hostY, 1e-9D);
            assertEquals(99.5D, host.hostZ, 1e-9D);
        } finally {
            arch.close();
        }
    }

    @Test
    public void testDirectLinuxBootScanAndPathAFallbackCaptureSoundCard() throws Exception {
        // 1. Direct Linux via performLinuxBootScan() -> finishLinuxBootScan() -> activateLinuxBoot()
        UUID scanCardUuid = UUID.fromString("33333333-4444-5555-6666-777777777777");
        String scanCardAddr = scanCardUuid.toString();

        StrictBootEnv scanEnv = new StrictBootEnv(
            UUID.randomUUID()
                .toString(),
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
            0,
            0.0D,
            0.0D,
            0.0D);
        scanEnv.addFilesystem("fs-kernel-1", new SingleFileKernelFs(buildMinimalLinuxImage()), "boot-kernel");
        SoundCardEnvironment scanCard = createSoundCard(
            scanCardUuid,
            scanEnv.createTrackedHost(42, 200.25D, 71.5D, -88.75D));
        scanEnv.addSoundCard(scanCardAddr, scanCard);

        RiscVArchitecture scanArch = scanEnv.createArch(32L * 1024L * 1024L);
        try {
            assertTrue(scanArch.initialize());
            bootWithPostScanMutation(scanArch, scanEnv, new Runnable() {

                @Override
                public void run() {
                    scanEnv.removeComponent(scanCardAddr);
                }
            });

            assertTrue(scanArch.isLinuxMode());
            assertNotNull(scanArch.getVirtioSoundDevice());
            assertNull(scanArch.getUsbAudioDevice());
            assertEquals(0, scanEnv.offThreadSoundNodeLookups.get());
            assertEquals(0, scanEnv.offThreadHostGeoLookups.get());

            AudioServerManager.RegisteredAudioHost host = AudioServerManager.getHost(scanCardUuid);
            assertNotNull(host);
            assertSame(scanCard, host.soundCard);
            assertEquals(42, host.dimId);
            assertEquals(200.25D, host.hostX, 1e-9D);
            assertEquals(71.5D, host.hostY, 1e-9D);
            assertEquals(-88.75D, host.hostZ, 1e-9D);
        } finally {
            scanArch.close();
        }

        // 2. Path-A direct kernel stored inside EEPROM (outside performLinuxBootScan -> live fallback)
        UUID fallbackUuid = UUID.fromString("44444444-5555-6666-7777-888888888888");
        StrictBootEnv fallbackEnv = new StrictBootEnv(
            UUID.randomUUID()
                .toString(),
            buildMinimalLinuxImage(),
            0,
            0.0D,
            0.0D,
            0.0D);
        SoundCardEnvironment fallbackCard = createSoundCard(
            fallbackUuid,
            fallbackEnv.createTrackedHost(3, 9.5D, 64.0D, 18.5D));
        fallbackEnv.addSoundCard(fallbackUuid.toString(), fallbackCard);

        RiscVArchitecture fallbackArch = fallbackEnv.createArch(32L * 1024L * 1024L);
        try {
            assertTrue(fallbackArch.initialize());
            bootNormally(fallbackArch, fallbackEnv);

            assertTrue(fallbackArch.isLinuxMode());
            assertNotNull("Fallback Path-A Linux boot must attach VirtioSoundDevice",
                fallbackArch.getVirtioSoundDevice());
            assertSame(fallbackArch.getAudioHostChannel(), fallbackCard.getBoundChannel());
            AudioServerManager.RegisteredAudioHost host = AudioServerManager.getHost(fallbackUuid);
            assertNotNull(host);
            assertSame(fallbackCard, host.soundCard);
            assertEquals(3, host.dimId);
            assertEquals(9.5D, host.hostX, 1e-9D);
            assertEquals(64.0D, host.hostY, 1e-9D);
            assertEquals(18.5D, host.hostZ, 1e-9D);
        } finally {
            fallbackArch.close();
        }
    }

    @Test
    public void testEdk2SyncHotplugAllTransitions() throws Exception {
        StrictBootEnv env = new StrictBootEnv(
            UUID.randomUUID()
                .toString(),
            RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
            0,
            1.0D,
            64.0D,
            1.0D);
        RiscVArchitecture arch = env.createArch(64L * 1024L * 1024L);
        try {
            assertTrue(arch.initialize());
            bootNormally(arch, env);

            assertTrue(arch.isEdk2Mode());
            assertNull(arch.getUsbAudioDevice());
            assertNull(arch.getAudioHostChannel());
            assertEquals(0, AudioServerManager.getRegisteredHostCount());

            // 1. Hot-insert Card A
            UUID uuidA = UUID.fromString("aaaaaaaa-1111-2222-3333-444444444444");
            SoundCardEnvironment cardA = createSoundCard(uuidA, env.createTrackedHost(0, 10.5D, 64.0D, 20.5D));
            env.addSoundCard(uuidA.toString(), cardA);
            runServerSync(arch, env);

            UsbAudioDevice usb1 = arch.getUsbAudioDevice();
            AudioHostChannel ch1 = arch.getAudioHostChannel();
            assertNotNull(usb1);
            assertNotNull(ch1);
            assertTrue(arch.isPendingVirtioInputFlush());
            assertSame(ch1, cardA.getBoundChannel());
            assertSame(usb1, cardA.getBoundUsbAudio());
            AudioServerManager.RegisteredAudioHost hostA = AudioServerManager.getHost(uuidA);
            assertNotNull(hostA);
            assertSame(cardA, hostA.soundCard);
            assertEquals(0, hostA.dimId);
            assertEquals(10.5D, hostA.hostX, 1e-9D);
            assertEquals(64.0D, hostA.hostY, 1e-9D);
            assertEquals(20.5D, hostA.hostZ, 1e-9D);

            // 2. Single-tick hot-swap Card A -> Card B (different UUID & coordinates)
            UUID uuidB = UUID.fromString("bbbbbbbb-1111-2222-3333-444444444444");
            SoundCardEnvironment cardB = createSoundCard(uuidB, env.createTrackedHost(1, 30.5D, 70.0D, 40.5D));
            env.removeComponent(uuidA.toString());
            env.addSoundCard(uuidB.toString(), cardB);
            runServerSync(arch, env);

            assertSame("Single-tick swap keeps active USB Audio device", usb1, arch.getUsbAudioDevice());
            assertSame("Single-tick swap keeps active AudioHostChannel", ch1, arch.getAudioHostChannel());
            assertNull("Previous Sound Card A must be unbound", cardA.getBoundChannel());
            assertNull("Previous UUID A must be unregistered", AudioServerManager.getHost(uuidA));
            assertSame(ch1, cardB.getBoundChannel());
            assertSame(usb1, cardB.getBoundUsbAudio());
            AudioServerManager.RegisteredAudioHost hostB = AudioServerManager.getHost(uuidB);
            assertNotNull(hostB);
            assertSame(cardB, hostB.soundCard);
            assertEquals(1, hostB.dimId);
            assertEquals(30.5D, hostB.hostX, 1e-9D);
            assertEquals(70.0D, hostB.hostY, 1e-9D);
            assertEquals(40.5D, hostB.hostZ, 1e-9D);

            // 3. Single-tick hot-swap Card B -> Card B2 (SAME UUID, new environment instance)
            SoundCardEnvironment cardB2 = createSoundCard(uuidB, env.createTrackedHost(5, 31.5D, 71.0D, 41.5D));
            env.addSoundCard(uuidB.toString(), cardB2);
            runServerSync(arch, env);

            assertNull("Old same-UUID instance must be unbound", cardB.getBoundChannel());
            assertSame(ch1, cardB2.getBoundChannel());
            AudioServerManager.RegisteredAudioHost hostB2 = AudioServerManager.getHost(uuidB);
            assertNotNull(hostB2);
            assertSame("Same-UUID re-registration must update RegisteredAudioHost.soundCard", cardB2, hostB2.soundCard);
            assertEquals(5, hostB2.dimId);
            assertEquals(31.5D, hostB2.hostX, 1e-9D);
            assertEquals(71.0D, hostB2.hostY, 1e-9D);
            assertEquals(41.5D, hostB2.hostZ, 1e-9D);

            // 4. Hot-remove Card B2
            env.removeComponent(uuidB.toString());
            runServerSync(arch, env);

            assertNull(arch.getUsbAudioDevice());
            assertNull(arch.getAudioHostChannel());
            assertTrue(ch1.isClosed());
            assertNull(cardB2.getBoundChannel());
            assertNull(AudioServerManager.getHost(uuidB));

            // 5. Hot-reinsert Card C
            UUID uuidC = UUID.fromString("cccccccc-1111-2222-3333-444444444444");
            SoundCardEnvironment cardC = createSoundCard(uuidC, env.createTrackedHost(-1, -5.5D, 32.0D, 12.5D));
            env.addSoundCard(uuidC.toString(), cardC);
            runServerSync(arch, env);

            assertNotNull(arch.getUsbAudioDevice());
            assertNotNull(arch.getAudioHostChannel());
            assertFalse(arch.getAudioHostChannel()
                .isClosed());
            assertSame(arch.getAudioHostChannel(), cardC.getBoundChannel());
            AudioServerManager.RegisteredAudioHost hostC = AudioServerManager.getHost(uuidC);
            assertNotNull(hostC);
            assertSame(cardC, hostC.soundCard);
            assertEquals(-1, hostC.dimId);
            assertEquals(-5.5D, hostC.hostX, 1e-9D);
            assertEquals(32.0D, hostC.hostY, 1e-9D);
            assertEquals(12.5D, hostC.hostZ, 1e-9D);

            // 6. External AudioServerManager host loss while peripheralSyncDirty == false re-registers automatically
            AudioServerManager.unregisterHost(uuidC);
            assertNull(AudioServerManager.getHost(uuidC));
            runServerSync(arch, env);
            AudioServerManager.RegisteredAudioHost hostCRecovered = AudioServerManager.getHost(uuidC);
            assertNotNull("Server sync must re-register host if AudioServerManager lost it", hostCRecovered);
            assertSame(cardC, hostCRecovered.soundCard);
            assertSame(arch.getAudioHostChannel(), hostCRecovered.channel);
        } finally {
            arch.close();
        }
    }

    @Test
    public void testBuiltInUefiSyncHotplugRemoveReinsertAndSwapTransitions() throws Exception {
        UUID machineUuid = UUID.fromString("99999999-8888-7777-6666-555555555555");
        StrictBootEnv env = new StrictBootEnv(
            machineUuid.toString(),
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
            9,
            50.5D,
            88.0D,
            -70.5D);
        env.addUnmanagedDrive(
            "uefi-drive-2",
            buildGptDiskWithEsp(buildMinimalFat12Esp("BOOTRISCV64.EFI", buildMinimalUefiWfiPe())));

        UUID uuidA = UUID.fromString("12121212-3434-5656-7878-909090909090");
        SoundCardEnvironment cardA = createSoundCard(uuidA, env.createTrackedHost(2, 5.5D, 60.0D, -15.5D));
        env.addSoundCard(uuidA.toString(), cardA);

        RiscVArchitecture arch = env.createArch(32L * 1024L * 1024L);
        try {
            assertTrue(arch.initialize());
            bootNormally(arch, env);

            VirtioSoundDevice vsnd = arch.getVirtioSoundDevice();
            AudioHostChannel ch = arch.getAudioHostChannel();
            assertNotNull("Expected Built-in UEFI firmware active", arch.getUefiFirmware());
            assertNotNull(vsnd);
            assertNotNull(ch);
            assertNull(arch.getUsbAudioDevice());
            assertSame(vsnd, cardA.getBoundVirtioSound());
            AudioServerManager.RegisteredAudioHost hostA = AudioServerManager.getHost(uuidA);
            assertNotNull(hostA);
            assertEquals(2, hostA.dimId);

            // 1. Hot-remove Card A: MMIO device + channel stay alive for guest safety, host unregisters & card unbinds
            env.removeComponent(uuidA.toString());
            runServerSync(arch, env);

            assertSame(vsnd, arch.getVirtioSoundDevice());
            assertSame(ch, arch.getAudioHostChannel());
            assertFalse(ch.isClosed());
            assertNull(cardA.getBoundChannel());
            assertNull(cardA.getBoundVirtioSound());
            assertNull(AudioServerManager.getHost(uuidA));

            // Subsequent empty tick is a clean no-op
            runServerSync(arch, env);
            assertEquals(0, AudioServerManager.getRegisteredHostCount());

            // 2. Re-insert Card B
            UUID uuidB = UUID.fromString("23232323-4545-6767-8989-010101010101");
            SoundCardEnvironment cardB = createSoundCard(uuidB, env.createTrackedHost(3, 15.5D, 61.0D, -25.5D));
            env.addSoundCard(uuidB.toString(), cardB);
            runServerSync(arch, env);

            assertSame(ch, cardB.getBoundChannel());
            assertSame(vsnd, cardB.getBoundVirtioSound());
            AudioServerManager.RegisteredAudioHost hostB = AudioServerManager.getHost(uuidB);
            assertNotNull(hostB);
            assertSame(cardB, hostB.soundCard);
            assertEquals(3, hostB.dimId);
            assertEquals(15.5D, hostB.hostX, 1e-9D);
            assertEquals(61.0D, hostB.hostY, 1e-9D);
            assertEquals(-25.5D, hostB.hostZ, 1e-9D);

            // 3. Single-tick swap Card B -> Card C (different UUID)
            UUID uuidC = UUID.fromString("34343434-5656-7878-9090-121212121212");
            SoundCardEnvironment cardC = createSoundCard(uuidC, env.createTrackedHost(4, 25.5D, 62.0D, -35.5D));
            env.removeComponent(uuidB.toString());
            env.addSoundCard(uuidC.toString(), cardC);
            runServerSync(arch, env);

            assertNull(cardB.getBoundChannel());
            assertNull(AudioServerManager.getHost(uuidB));
            assertSame(ch, cardC.getBoundChannel());
            assertSame(vsnd, cardC.getBoundVirtioSound());
            AudioServerManager.RegisteredAudioHost hostC = AudioServerManager.getHost(uuidC);
            assertNotNull(hostC);
            assertSame(cardC, hostC.soundCard);
            assertEquals(4, hostC.dimId);

            // 4. Single-tick swap Card C -> Card C2 (SAME UUID, new instance)
            SoundCardEnvironment cardC2 = createSoundCard(uuidC, env.createTrackedHost(6, 26.5D, 63.0D, -36.5D));
            env.addSoundCard(uuidC.toString(), cardC2);
            runServerSync(arch, env);

            assertNull(cardC.getBoundChannel());
            assertSame(ch, cardC2.getBoundChannel());
            AudioServerManager.RegisteredAudioHost hostC2 = AudioServerManager.getHost(uuidC);
            assertNotNull(hostC2);
            assertSame(cardC2, hostC2.soundCard);
            assertEquals(6, hostC2.dimId);

            // 5. Remove Card C2, then re-insert non-SoundCardEnvironment mock component (null env fallback)
            env.removeComponent(uuidC.toString());
            runServerSync(arch, env);
            assertNull(AudioServerManager.getHost(uuidC));

            env.addGenericComponent("mock-audio-card", SoundCardEnvironment.COMPONENT_NAME, new DummyEnvironment());
            runServerSync(arch, env);

            AudioServerManager.RegisteredAudioHost fallbackHost = AudioServerManager.getHost(machineUuid);
            assertNotNull("Re-inserting audio component with null env must re-register fallback host", fallbackHost);
            assertSame(ch, fallbackHost.channel);
            assertNull(fallbackHost.soundCard);
            assertEquals(9, fallbackHost.dimId);
            assertEquals(50.5D, fallbackHost.hostX, 1e-9D);
            assertEquals(88.0D, fallbackHost.hostY, 1e-9D);
            assertEquals(-70.5D, fallbackHost.hostZ, 1e-9D);

            // 6. Remove fallback mock component -> unregisters cleanly
            env.removeComponent("mock-audio-card");
            runServerSync(arch, env);
            assertNull(AudioServerManager.getHost(machineUuid));
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static void runServerSync(RiscVArchitecture arch, StrictBootEnv env) {
        env.onServerThread.set(true);
        try {
            arch.syncHotplugPeripheralsOnServerThread();
        } finally {
            env.onServerThread.set(false);
        }
    }

    private static void bootNormally(RiscVArchitecture arch, StrictBootEnv env) {
        bootWithPostScanMutation(arch, env, null);
    }

    private static void bootWithPostScanMutation(RiscVArchitecture arch, StrictBootEnv env,
        Runnable afterBootScanServerHook) {
        boolean syncReturn = false;
        int syncCalls = 0;
        for (int i = 0; i < 16 && !arch.isLinuxMode(); i++) {
            env.onServerThread.set(false);
            ExecutionResult res = arch.runThreaded(syncReturn);
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("Boot failed: " + ((ExecutionResult.Error) res).message);
            }
            if (res instanceof ExecutionResult.SynchronizedCall) {
                syncCalls++;
                env.onServerThread.set(true);
                try {
                    arch.runSynchronized();
                } finally {
                    env.onServerThread.set(false);
                }
                // Sync call #1 is BOOT_EEPROM; sync call #2 is LINUX_BOOT_SCAN.
                if (syncCalls == 2 && afterBootScanServerHook != null) {
                    afterBootScanServerHook.run();
                }
                syncReturn = true;
            } else {
                syncReturn = false;
            }
        }
        assertTrue("VM failed to enter linuxMode", arch.isLinuxMode());
    }

    private static SoundCardEnvironment createSoundCard(final UUID uuid, EnvironmentHost host) throws Exception {
        SoundCardEnvironment env = new SoundCardEnvironment(host);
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
        Field nodeField = findField(env.getClass(), "_node");
        if (nodeField == null) {
            nodeField = findField(env.getClass(), "node");
        }
        assertNotNull("Could not locate ManagedEnvironment node field", nodeField);
        nodeField.setAccessible(true);
        nodeField.set(env, mockNode);
        assertEquals(uuid, env.getAudioNodeUuid());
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

    @SuppressWarnings("unchecked")
    private static World createHeadlessWorldWithDimId(int dimId) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        DummyServerWorld world = (DummyServerWorld) unsafeClass.getMethod("allocateInstance", Class.class)
            .invoke(unsafe, DummyServerWorld.class);

        WorldProvider provider = new WorldProvider() {

            @Override
            public String getDimensionName() {
                return "AudioTestDim";
            }
        };
        provider.dimensionId = dimId;

        Field providerField = World.class.getField("provider");
        Method offsetMethod = unsafeClass.getMethod("objectFieldOffset", Field.class);
        Method putObjectMethod = unsafeClass.getMethod("putObject", Object.class, long.class, Object.class);
        long offset = ((Long) offsetMethod.invoke(unsafe, providerField)).longValue();
        putObjectMethod.invoke(unsafe, world, Long.valueOf(offset), provider);
        assertEquals(dimId, world.provider.dimensionId);
        return world;
    }

    private static final class DummyServerWorld extends World {

        private DummyServerWorld() {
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

    private static final class StrictBootEnv {

        final AtomicBoolean onServerThread = new AtomicBoolean(false);
        final AtomicInteger serverThreadSoundNodeLookups = new AtomicInteger(0);
        final AtomicInteger offThreadSoundNodeLookups = new AtomicInteger(0);
        final AtomicInteger serverThreadHostGeoLookups = new AtomicInteger(0);
        final AtomicInteger offThreadHostGeoLookups = new AtomicInteger(0);

        final Map<String, String> componentTypes = new LinkedHashMap<String, String>();
        final Map<String, Component> componentsByAddr = new LinkedHashMap<String, Component>();
        final String machineAddr;
        final byte[] eepromBytes;
        final Network network;
        final Node selfNode;
        final MachineHost machineHost;
        final Machine machine;

        StrictBootEnv(final String machineAddr, final byte[] eepromBytes, final int machineDimId, final double mx,
            final double my, final double mz) throws Exception {
            this.machineAddr = machineAddr;
            this.eepromBytes = eepromBytes;
            final World machineWorld = createHeadlessWorldWithDimId(machineDimId);

            this.network = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("node".equals(name) && args != null && args.length == 1) {
                            String addr = String.valueOf(args[0]);
                            Component comp = componentsByAddr.get(addr);
                            if (comp != null && SoundCardEnvironment.COMPONENT_NAME.equals(comp.name())) {
                                if (onServerThread.get()) {
                                    serverThreadSoundNodeLookups.incrementAndGet();
                                } else {
                                    offThreadSoundNodeLookups.incrementAndGet();
                                }
                            }
                            return comp;
                        }
                        if ("nodes".equals(name)) {
                            return componentsByAddr.values();
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            this.selfNode = (Node) Proxy.newProxyInstance(
                Node.class.getClassLoader(),
                new Class<?>[] { Node.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("address".equals(name)) {
                            return machineAddr;
                        }
                        if ("network".equals(name)) {
                            return network;
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            this.machineHost = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("world".equals(name)) {
                            return machineWorld;
                        }
                        if ("xPosition".equals(name)) {
                            return Double.valueOf(mx);
                        }
                        if ("yPosition".equals(name)) {
                            return Double.valueOf(my);
                        }
                        if ("zPosition".equals(name)) {
                            return Double.valueOf(mz);
                        }
                        if ("internalComponents".equals(name)) {
                            return Collections.<ItemStack>emptyList();
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            addGenericComponent("eeprom-1", "eeprom", new DummyEnvironment());

            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("node".equals(name)) {
                            return selfNode;
                        }
                        if ("host".equals(name)) {
                            return machineHost;
                        }
                        if ("components".equals(name)) {
                            return new LinkedHashMap<String, String>(componentTypes);
                        }
                        if ("invoke".equals(name) && args != null && args.length >= 2) {
                            String addr = String.valueOf(args[0]);
                            String mName = String.valueOf(args[1]);
                            if ("eeprom-1".equals(addr)) {
                                if ("get".equals(mName)) {
                                    return new Object[] { eepromBytes };
                                }
                                if ("getData".equals(mName)) {
                                    return new Object[] { new byte[0] };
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

        EnvironmentHost createTrackedHost(int dimId, final double hx, final double hy, final double hz)
            throws Exception {
            final World world = createHeadlessWorldWithDimId(dimId);
            return (EnvironmentHost) Proxy.newProxyInstance(
                EnvironmentHost.class.getClassLoader(),
                new Class<?>[] { EnvironmentHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("world".equals(name) || "xPosition".equals(name)
                            || "yPosition".equals(name)
                            || "zPosition".equals(name)) {
                            if (onServerThread.get()) {
                                serverThreadHostGeoLookups.incrementAndGet();
                            } else {
                                offThreadHostGeoLookups.incrementAndGet();
                            }
                        }
                        if ("world".equals(name)) {
                            return world;
                        }
                        if ("xPosition".equals(name)) {
                            return Double.valueOf(hx);
                        }
                        if ("yPosition".equals(name)) {
                            return Double.valueOf(hy);
                        }
                        if ("zPosition".equals(name)) {
                            return Double.valueOf(hz);
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
        }

        void addSoundCard(String addr, SoundCardEnvironment card) {
            addGenericComponent(addr, SoundCardEnvironment.COMPONENT_NAME, card);
        }

        void addFilesystem(String addr, FileSystem fs, String label) {
            addGenericComponent(addr, "filesystem", new FsHostWrapper(fs, label));
        }

        void addUnmanagedDrive(String addr, byte[] rawBytes) {
            addGenericComponent(addr, "drive", new InMemoryUnmanagedDriveHost(rawBytes));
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

    public static final class InMemoryUnmanagedDriveHost implements Environment {

        private final byte[] data;

        InMemoryUnmanagedDriveHost(byte[] data) {
            this.data = data.clone();
        }

        public byte[] data() {
            return data;
        }

        public int capacity() {
            return data.length;
        }

        public boolean isLocked() {
            return false;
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

    private static final class SingleFileKernelFs implements FileSystem {

        private final byte[] kernelBytes;
        private int pos;

        SingleFileKernelFs(byte[] kernelBytes) {
            this.kernelBytes = kernelBytes.clone();
        }

        @Override
        public boolean isReadOnly() {
            return true;
        }

        @Override
        public long spaceTotal() {
            return kernelBytes.length;
        }

        @Override
        public long spaceUsed() {
            return kernelBytes.length;
        }

        @Override
        public boolean exists(String path) {
            return "/boot/Image".equals(path) || "boot/Image".equals(path) || "/boot".equals(path) || "boot".equals(path);
        }

        @Override
        public long size(String path) {
            return ("/boot/Image".equals(path) || "boot/Image".equals(path)) ? kernelBytes.length : 0L;
        }

        @Override
        public boolean isDirectory(String path) {
            return "/".equals(path) || "".equals(path) || "/boot".equals(path) || "boot".equals(path);
        }

        @Override
        public long lastModified(String path) {
            return 1L;
        }

        @Override
        public String[] list(String path) {
            if ("/".equals(path) || "".equals(path)) {
                return new String[] { "boot" };
            }
            if ("/boot".equals(path) || "boot".equals(path)) {
                return new String[] { "Image" };
            }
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
            if ("/boot/Image".equals(path) || "boot/Image".equals(path)) {
                pos = 0;
                return 1;
            }
            return -1;
        }

        @Override
        public Handle getHandle(int handle) {
            if (handle != 1) {
                return null;
            }
            return new Handle() {

                @Override
                public long position() {
                    return pos;
                }

                @Override
                public long length() {
                    return kernelBytes.length;
                }

                @Override
                public void close() {}

                @Override
                public int read(byte[] into) {
                    if (pos >= kernelBytes.length) {
                        return -1;
                    }
                    int n = Math.min(into.length, kernelBytes.length - pos);
                    System.arraycopy(kernelBytes, pos, into, 0, n);
                    pos += n;
                    return n;
                }

                @Override
                public long seek(long to) {
                    pos = (int) Math.max(0L, Math.min(kernelBytes.length, to));
                    return pos;
                }

                @Override
                public void write(byte[] value) {}
            };
        }

        @Override
        public void close() {}

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
    }

    /** Minimal valid 64-byte RISC-V Linux Image header + WFI spin loop. */
    private static byte[] buildMinimalLinuxImage() {
        byte[] img = new byte[128];
        ByteBuffer bb = ByteBuffer.wrap(img)
            .order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0x00, 0x0400_006F); // j +0x40
        bb.putLong(0x08, 0x0020_0000L);
        bb.putLong(0x10, 0x1000L);
        img[0x30] = 'R';
        img[0x31] = 'I';
        img[0x32] = 'S';
        img[0x33] = 'C';
        img[0x34] = 'V';
        img[0x38] = 'R';
        img[0x39] = 'S';
        img[0x3A] = 'C';
        img[0x3B] = 0x05;
        bb.putInt(0x40, 0x1050_0073); // wfi
        bb.putInt(0x44, 0xFFDF_F06F); // j -4
        return img;
    }

    /** Minimal valid RISC-V64 PE32+ EFI application (wfi; j -4) for fast Built-in UEFI boot tests. */
    private static byte[] buildMinimalUefiWfiPe() {
        byte[] text = new byte[16];
        ByteBuffer bb = ByteBuffer.wrap(text)
            .order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, 0x1050_0073); // wfi
        bb.putInt(4, 0xFFDF_F06F); // j -4

        byte[] pe = new byte[0x600];
        pe[0] = 'M';
        pe[1] = 'Z';
        putU32LE(pe, 0x3C, 0x80);
        int peOff = 0x80;
        writeAscii(pe, peOff, "PE\0\0");
        putU16LE(pe, peOff + 4, 0x5064); // IMAGE_FILE_MACHINE_RISCV64
        putU16LE(pe, peOff + 6, 1); // 1 section (.text)
        putU16LE(pe, peOff + 20, 240);
        putU16LE(pe, peOff + 22, 0x0022);
        int opt = peOff + 24;
        putU16LE(pe, opt, 0x020B); // PE32+
        putU32LE(pe, opt + 16, 0x1000); // EntryPoint RVA
        putU64LE(pe, opt + 24, 0x0010_0000L);
        putU32LE(pe, opt + 32, 0x1000);
        putU32LE(pe, opt + 36, 0x200);
        putU32LE(pe, opt + 56, 0x2000);
        putU32LE(pe, opt + 60, 0x400);
        putU16LE(pe, opt + 68, 10); // EFI_APPLICATION
        putU32LE(pe, opt + 108, 16);
        int sec = opt + 240;
        writeAscii(pe, sec, ".text");
        putU32LE(pe, sec + 8, text.length);
        putU32LE(pe, sec + 12, 0x1000);
        putU32LE(pe, sec + 16, 0x200);
        putU32LE(pe, sec + 20, 0x400);
        putU32LE(pe, sec + 36, 0x6000_0020);
        System.arraycopy(text, 0, pe, 0x400, text.length);
        return pe;
    }

    /** Minimal FAT12 EFI System Partition containing {@code /EFI/BOOT/<efiFileName>}. */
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
        int sfnOff = writeLfnEntries(img, bootDirOff, efiFileName);
        writeShortDirEntry(img, sfnOff, "BOOTRI~1EFI", 0x20, 4, efiData.length);
        System.arraycopy(efiData, 0, img, dataOff + 2 * bps, efiData.length);
        return img;
    }

    /** Wraps a FAT12 ESP image in a minimal in-memory GPT disk (Protective MBR + GPT + ESP). */
    private static byte[] buildGptDiskWithEsp(byte[] fat12Esp) {
        int sector = 512;
        int espStartLba = 34;
        int espSectors = fat12Esp.length / sector;
        int totalSectors = espStartLba + espSectors + 4;
        byte[] disk = new byte[totalSectors * sector];

        // Protective MBR at LBA 0
        disk[446 + 4] = (byte) 0xEE;
        putU32LE(disk, 446 + 8, 1);
        putU32LE(disk, 446 + 12, totalSectors - 1);
        disk[510] = 0x55;
        disk[511] = (byte) 0xAA;

        // Primary GPT Header at LBA 1
        int hdr = sector;
        writeAscii(disk, hdr, "EFI PART");
        putU32LE(disk, hdr + 8, 0x0001_0000);
        putU32LE(disk, hdr + 12, 92);
        putU64LE(disk, hdr + 24, 1L);
        putU64LE(disk, hdr + 32, totalSectors - 1L);
        putU64LE(disk, hdr + 40, 34L);
        putU64LE(disk, hdr + 48, totalSectors - 2L);
        putU64LE(disk, hdr + 72, 2L);
        putU32LE(disk, hdr + 80, 4);
        putU32LE(disk, hdr + 84, 128);

        // GPT Partition Entry 0 at LBA 2 -> EFI System Partition
        int pe = 2 * sector;
        System.arraycopy(ElToritoGptScanner.GPT_ESP_TYPE_GUID, 0, disk, pe, 16);
        disk[pe + 16] = 0x55;
        putU64LE(disk, pe + 32, espStartLba);
        putU64LE(disk, pe + 40, espStartLba + espSectors - 1L);

        System.arraycopy(fat12Esp, 0, disk, espStartLba * sector, fat12Esp.length);
        return disk;
    }

    private static void setFat12(byte[] img, int fatOff, int cluster, int val) {
        int off = fatOff + (cluster * 3) / 2;
        if ((cluster & 1) == 0) {
            img[off] = (byte) (val & 0xFF);
            img[off + 1] = (byte) ((img[off + 1] & 0xF0) | ((val >>> 8) & 0x0F));
        } else {
            img[off] = (byte) ((img[off] & 0x0F) | ((val & 0x0F) << 4));
            img[off + 1] = (byte) ((val >>> 4) & 0xFF);
        }
    }

    private static void writeShortDirEntry(byte[] img, int off, String name11, int attr, int cluster, int size) {
        writeAscii(img, off, name11);
        img[off + 11] = (byte) attr;
        putU16LE(img, off + 26, cluster);
        putU32LE(img, off + 28, size);
    }

    private static int writeLfnEntries(byte[] img, int off, String longName) {
        String sfn = "BOOTRI~1EFI";
        int sum = 0;
        for (int i = 0; i < 11; i++) {
            sum = (((sum & 1) << 7) + (sum >>> 1) + (sfn.charAt(i) & 0xFF)) & 0xFF;
        }
        int entries = (longName.length() + 12) / 13;
        for (int seq = entries; seq >= 1; seq--) {
            int ord = seq | (seq == entries ? 0x40 : 0);
            img[off] = (byte) ord;
            img[off + 11] = 0x0F;
            img[off + 13] = (byte) sum;
            int base = (seq - 1) * 13;
            int[] charOffsets = new int[] { 1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30 };
            for (int k = 0; k < 13; k++) {
                int idx = base + k;
                int ch;
                if (idx < longName.length()) {
                    ch = longName.charAt(idx);
                } else if (idx == longName.length()) {
                    ch = 0x0000;
                } else {
                    ch = 0xFFFF;
                }
                putU16LE(img, off + charOffsets[k], ch);
            }
            off += 32;
        }
        return off;
    }

    private static void writeAscii(byte[] dst, int off, String s) {
        for (int i = 0; i < s.length(); i++) {
            dst[off + i] = (byte) s.charAt(i);
        }
    }

    private static void putU16LE(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
    }

    private static void putU32LE(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((val >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((val >>> 24) & 0xFF);
    }

    private static void putU64LE(byte[] dst, int off, long val) {
        for (int i = 0; i < 8; i++) {
            dst[off + i] = (byte) ((val >>> (i * 8)) & 0xFFL);
        }
    }
}
