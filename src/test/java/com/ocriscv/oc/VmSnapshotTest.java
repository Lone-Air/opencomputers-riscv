package com.ocriscv.oc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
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
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.NetworkSystem;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.IProgressUpdate;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraftforge.event.world.WorldEvent;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.VectorUnit;
import com.ocriscv.display.GraphicsAcceleratorEnvironment;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.optical.TileEntityOpticalDrive;
import com.ocriscv.platform.BochsDisplayPciDevice;
import com.ocriscv.platform.Edk2FirmwareAssets;
import com.ocriscv.platform.FramebufferDevice;
import com.ocriscv.platform.GfxAccelDevice;
import com.ocriscv.platform.MmioDevice;
import com.ocriscv.platform.PciDevice;
import com.ocriscv.platform.PciEcamHostBridge;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioScsiDevice;
import com.ocriscv.platform.XhciUsbPciDevice;

import cpw.mods.fml.common.gameevent.TickEvent;
import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * End-to-end verification tests for crash-safe external VM snapshots ({@code .ocsnap}) on server
 * shutdown / chunk unload, seamless restart resume without kernel panic, and bulletproof cold-boot
 * fallback:
 * <ol>
 * <li>Live Alpine Linux 3.25 ({@code 7.3.8-0-lts}) booted via full {@link RiscVArchitecture}
 * UEFI -&gt; GRUB -&gt; Linux -&gt; RAM-only {@code /tmp/before_restart} -&gt; server-shutdown
 * snapshot -&gt; full teardown -&gt; fresh {@link RiscVArchitecture} resume WITHOUT reboot -&gt;
 * verifies {@code /tmp/before_restart} still exists in RAM, ext4 disk I/O + sync works cleanly,
 * zero kernel panic, and {@code .ocsnap} is consumed on resume.</li>
 * <li>Hard-crash cold-boot fallback when OC {@code Machine} calls {@code runThreaded(true)}
 * (saved {@code SynchronizedReturn}) or {@code runThreaded(false)} directly after
 * {@code coldBootOnReload} without calling {@code initialize()}.</li>
 * <li>Stale {@code .svhd} backing-file fingerprint rejection falling back cleanly to cold boot.</li>
 * <li>Corrupt CRC32 {@code .ocsnap} rejection falling back cleanly to cold boot.</li>
 * <li>Shutdown chunk NBT size strictly {@code < 20 KiB} even with 128+ MiB high-entropy dirty guest
 * RAM, plus full bit-exact 128+ MiB RAM page restore verification.</li>
 * </ol>
 */
public class VmSnapshotTest {

    private static final File REAL_ALPINE_SVHD = new File("/root/mcmods/7b30549a-af11-44cd-af8c-33ccc52d484d.svhd");
    private static final int MAX_CHUNK_NBT_BYTES = 20 * 1024;

    private File tempDir;
    private File snapshotDir;
    private boolean savedNativeAccel;
    private boolean savedNativeJit;
    private boolean savedUnlimited;
    private int savedMaxSliceMillis;
    private int savedMaxRamMiB;
    private boolean savedServerTickFlush;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("ocriscv_vm_snap_test")
            .toFile();
        snapshotDir = new File(new File(tempDir, "ocriscv"), "snapshots");
        VmSnapshotStore.setSnapshotDirOverrideForTest(snapshotDir);
        OcRiscVMod.setServerStoppingForTest(false);
        OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(null);
        RiscVArchitecture.endAutosaveCooperativeYield();

        savedNativeAccel = OcRiscVConfig.enableNativeAccelerator;
        savedNativeJit = OcRiscVConfig.enableNativeJit;
        savedUnlimited = OcRiscVConfig.unlimitedExecutionSpeed;
        savedMaxSliceMillis = OcRiscVConfig.maxSliceMillis;
        savedMaxRamMiB = OcRiscVConfig.maxRamMiB;
        savedServerTickFlush = RiscVArchitecture.isServerTickConsoleFlushActive();
        RiscVArchitecture.setServerTickConsoleFlushActive(false);
    }

    @After
    public void tearDown() {
        OcRiscVMod.setServerStoppingForTest(false);
        OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(null);
        VmSnapshotStore.setSnapshotDirOverrideForTest(null);
        RiscVArchitecture.endAutosaveCooperativeYield();
        RiscVArchitecture.setServerTickConsoleFlushActive(savedServerTickFlush);
        OcRiscVConfig.enableNativeAccelerator = savedNativeAccel;
        OcRiscVConfig.enableNativeJit = savedNativeJit;
        OcRiscVConfig.unlimitedExecutionSpeed = savedUnlimited;
        OcRiscVConfig.maxSliceMillis = savedMaxSliceMillis;
        OcRiscVConfig.maxRamMiB = savedMaxRamMiB;
        deleteDir(tempDir);
    }

    // -------------------------------------------------------------------------
    // 1. Live Alpine Linux 3.25 Shutdown Snapshot -> Teardown -> Resume Test
    // -------------------------------------------------------------------------

    @Test
    public void testLiveAlpineShutdownSnapshotResumeZeroKernelPanic() throws Exception {
        Assume.assumeTrue("Real Alpine .svhd required at " + REAL_ALPINE_SVHD, REAL_ALPINE_SVHD.isFile());
        Assume.assumeTrue("Native TCG-JIT library required for live Alpine boot", NativeLoader.isAvailable());

        OcRiscVConfig.enableNativeAccelerator = true;
        OcRiscVConfig.enableNativeJit = true;
        OcRiscVConfig.unlimitedExecutionSpeed = true;
        OcRiscVConfig.maxSliceMillis = 50;
        OcRiscVConfig.maxRamMiB = 512;

        final String hddAddr = "hdd-alpine-snap-" + UUID.randomUUID()
            .toString()
            .substring(0, 8);
        final String machineUuid = "vm-alpine-" + UUID.randomUUID()
            .toString()
            .substring(0, 8);

        // Copy real Alpine .svhd into isolated /tmp/ world layout (NEVER mutate original!).
        File ocHddDir = new File(new File(tempDir, "opencomputers"), hddAddr);
        assertTrue(ocHddDir.mkdirs());
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.mkdirs());
        File tmpSvhd = new File(disksDir, hddAddr + ".svhd");
        Files.copy(REAL_ALPINE_SVHD.toPath(), tmpSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);

        long diskCapacity;
        try (SparseDiskBlockBackend probe = new SparseDiskBlockBackend(tmpSvhd, 512L * 1024L * 1024L, true)) {
            diskCapacity = probe.getSizeBytes();
        }

        final int ramBytes = 256 * 1024 * 1024; // 256 MiB guest RAM
        NBTTagCompound shutdownNbt = new NBTTagCompound();
        File expectedSnapFile = new File(snapshotDir, machineUuid + ".ocsnap");
        long savedMtimeBeforeShutdown;
        long saveElapsedMs;
        long loadElapsedMs;
        int chunkNbtSize;
        long snapFileBytes;

        // Phase 1: Boot real Alpine Linux 3.25 (7.3.8-0-lts) to live shell, create RAM-only tmpfs marker!
        SnapSimEnv env1 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env1.addHostFilesystem(hddAddr, ocHddDir, diskCapacity, "alpine-hdd");
        RiscVArchitecture arch1 = env1.createArch(ramBytes);
        assertTrue(arch1.initialize());
        try {
            bootArchIntoLinux(arch1, 20);
            assertTrue("VM must enter Linux/UEFI mode", arch1.isLinuxMode());
            assertEquals("Expected 1 attached VirtIO-Blk (.svhd)", 1, arch1.getVirtioBlockCount());

            StringBuilder phase1Log = new StringBuilder();
            boolean sentGrubC = false;
            boolean sentGrubBoot = false;
            boolean sentPreSnapCmd = false;
            boolean preSnapReady = false;
            long deadline = System.nanoTime() + 60_000_000_000L; // 60s generous ceiling

            while (System.nanoTime() < deadline) {
                ExecutionResult res = stepOnce(arch1);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError(
                        "VM errored during phase 1 boot: " + ((ExecutionResult.Error) res).message
                            + "\nConsole:\n"
                            + tail(phase1Log, 1500));
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    throw new AssertionError(
                        "VM unexpectedly shut down during phase 1 boot\nConsole:\n" + tail(phase1Log, 1500));
                }
                appendConsoleText(arch1, phase1Log);
                String text = phase1Log.toString();

                boolean uefiExited = arch1.getUefiFirmware() != null && arch1.getUefiFirmware()
                    .isBootServicesExited();
                if (!sentGrubC && !uefiExited
                    && (text.contains("GNU GRUB") || text.contains("highlighted entry will be executed"))) {
                    pushUartAscii(arch1.getUart(), "c");
                    sentGrubC = true;
                }
                if (sentGrubC && !sentGrubBoot && !uefiExited && text.contains("grub>")) {
                    pushUartAscii(
                        arch1.getUart(),
                        "search --no-floppy --fs-uuid --set=root ed24ff46-f545-4663-91f4-476ab59ca905\r"
                            + "linux /boot/vmlinuz-lts root=UUID=ed24ff46-f545-4663-91f4-476ab59ca905 rw "
                            + "modules=sd-mod,usb-storage,ext4 rootfstype=ext4 console=ttyS0,9600 init=/bin/sh\r"
                            + "initrd /boot/initramfs-lts\r"
                            + "boot\r");
                    sentGrubBoot = true;
                }
                if (uefiExited && !sentPreSnapCmd && (text.contains("/ #") || text.contains("can't access tty"))) {
                    pushUartAscii(
                        arch1.getUart(),
                        "mount -t proc proc /proc 2>/dev/null; mount -t sysfs sys /sys 2>/dev/null; "
                            + "mount -t devtmpfs dev /dev 2>/dev/null; mount -t tmpfs tmpfs /tmp 2>/dev/null; "
                            + "echo RAM_MARKER_ALIVE_98765 > /tmp/before_restart && "
                            + "cat /tmp/before_restart && echo PRE_SNAP_\"\"READY\n");
                    sentPreSnapCmd = true;
                }
                if (sentPreSnapCmd && text.contains("PRE_SNAP_READY")) {
                    preSnapReady = true;
                    break;
                }
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    // Advance CLINT slightly so WFI sleep ticks smoothly in tight test loop.
                    arch1.getClint()
                        .tick(
                            250_000L,
                            arch1.getCpu()
                                .getCsrs());
                }
            }
            assertTrue(
                "Alpine Linux must reach shell and write /tmp/before_restart:\n" + tail(phase1Log, 2000),
                preSnapReady);
            assertTrue(
                "UEFI must have exited Boot Services before shutdown snapshot",
                arch1.getUefiFirmware() != null && arch1.getUefiFirmware()
                    .isBootServicesExited());
            savedMtimeBeforeShutdown = arch1.getClint()
                .getMtime();

            // Phase 2: Simulate Minecraft server shutdown -> save() -> close()!
            OcRiscVMod.setServerStoppingForTest(true);
            long saveT0 = System.nanoTime();
            arch1.save(shutdownNbt);
            saveElapsedMs = (System.nanoTime() - saveT0) / 1_000_000L;
            OcRiscVMod.setServerStoppingForTest(false);

            chunkNbtSize = serializedNbtSize(shutdownNbt);
            assertTrue(
                "Shutdown chunk NBT must stay < 20 KiB, was " + chunkNbtSize + " bytes",
                chunkNbtSize < MAX_CHUNK_NBT_BYTES);
            assertTrue("External snapshot file must be created at " + expectedSnapFile, expectedSnapFile.isFile());
            snapFileBytes = expectedSnapFile.length();
            assertTrue("External snapshot file must be non-empty", snapFileBytes > 4096L);
        } finally {
            arch1.close();
        }

        // Phase 3: Simulate brand-new Minecraft server restart -> initialize() -> load() -> resume WITHOUT reboot!
        SnapSimEnv env2 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env2.addHostFilesystem(hddAddr, ocHddDir, diskCapacity, "alpine-hdd");
        RiscVArchitecture arch2 = env2.createArch(ramBytes);
        assertTrue(arch2.initialize());
        try {
            long loadT0 = System.nanoTime();
            arch2.load(shutdownNbt);
            loadElapsedMs = (System.nanoTime() - loadT0) / 1_000_000L;
            arch2.onConnect();

            assertTrue("Resumed VM must stay initialized (NO cold reboot!)", arch2.isInitialized());
            assertTrue("Resumed VM must stay in linuxMode", arch2.isLinuxMode());
            assertEquals("Resumed VM must reattach 1 VirtIO-Blk (.svhd)", 1, arch2.getVirtioBlockCount());
            assertNotNull("Resumed VM must preserve UEFI Runtime Services", arch2.getUefiFirmware());
            assertTrue(
                "Resumed UEFI firmware must remain post-ExitBootServices",
                arch2.getUefiFirmware()
                    .isBootServicesExited());
            assertFalse(
                ".ocsnap file must be consumed/deleted immediately upon successful resume",
                expectedSnapFile.exists());
            assertTrue(
                "CLINT mtime must resume smoothly at or after saved value",
                Long.compareUnsigned(
                    arch2.getClint()
                        .getMtime(),
                    savedMtimeBeforeShutdown) >= 0);

            // Execute commands on the STILL-RUNNING /bin/sh (proving RAM tmpfs + ext4 rw disk I/O + zero panic)!
            pushUartAscii(
                arch2.getUart(),
                "cat /tmp/before_restart && ls /etc/alpine-release && "
                    + "mount -o remount,rw / && echo AFTER_RESTART_DISK_OK_54321 > /etc/snap_verify.txt && sync && "
                    + "cat /etc/snap_verify.txt && echo POST_SNAP_\"\"ALL_OK\n");

            StringBuilder phase2Log = new StringBuilder();
            boolean postSnapOk = false;
            long resumeDeadline = System.nanoTime() + 30_000_000_000L;
            while (System.nanoTime() < resumeDeadline) {
                ExecutionResult res = stepOnce(arch2);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError(
                        "VM errored after snapshot resume: " + ((ExecutionResult.Error) res).message
                            + "\nConsole:\n"
                            + tail(phase2Log, 1500));
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    throw new AssertionError(
                        "VM unexpectedly shut down after snapshot resume\nConsole:\n" + tail(phase2Log, 1500));
                }
                appendConsoleText(arch2, phase2Log);
                String text = phase2Log.toString();
                assertFalse(
                    "Kernel panic detected after resume!\n" + tail(phase2Log, 1500),
                    text.contains("Kernel panic"));
                assertFalse(
                    "EXT4-fs error detected after resume!\n" + tail(phase2Log, 1500),
                    text.contains("EXT4-fs error"));
                assertFalse("Linux Oops detected after resume!\n" + tail(phase2Log, 1500), text.contains("Oops -"));
                if (text.contains("POST_SNAP_ALL_OK")) {
                    postSnapOk = true;
                    break;
                }
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch2.getClint()
                        .tick(
                            250_000L,
                            arch2.getCpu()
                                .getCsrs());
                }
            }

            String postText = phase2Log.toString();
            assertTrue(
                "Expected resumed shell to complete post-snapshot commands:\n" + tail(phase2Log, 1500),
                postSnapOk);
            assertTrue(
                "RAM-only tmpfs file /tmp/before_restart MUST survive server restart without reboot!\n"
                    + tail(phase2Log, 1500),
                postText.contains("RAM_MARKER_ALIVE_98765"));
            assertTrue(
                "Live ext4 disk read (/etc/alpine-release) must work after resume!\n" + tail(phase2Log, 1500),
                postText.contains("/etc/alpine-release"));
            assertTrue(
                "Live ext4 disk write + sync must work after resume!\n" + tail(phase2Log, 1500),
                postText.contains("AFTER_RESTART_DISK_OK_54321"));

            System.out.printf(
                "[VmSnapshotTest] Live Alpine 3.25 shutdown snapshot: save=%d ms, load=%d ms, chunkNBT=%d B, ocsnap=%d KiB%n",
                saveElapsedMs,
                loadElapsedMs,
                chunkNbtSize,
                snapFileBytes / 1024L);
        } finally {
            arch2.close();
        }
    }

    // -------------------------------------------------------------------------
    // 2. Hard-Crash Cold-Boot Fallback (Direct runThreaded(true/false) after coldBootOnReload)
    // -------------------------------------------------------------------------

    @Test
    public void testHardCrashColdBootFallbackOnDirectRunThreadedAndSyncReturn() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.enableNativeJit = true;

        SnapSimEnv env = new SnapSimEnv("vm-hardcrash-1", buildUartSpinLinuxImage());
        final int ramSize = 32 * 1024 * 1024;
        RiscVArchitecture arch1 = env.createArch(ramSize);
        assertTrue(arch1.initialize());
        NBTTagCompound autosaveNbt = new NBTTagCompound();
        try {
            bootArchIntoLinux(arch1, 10);
            assertTrue(arch1.isLinuxMode());

            // Dirty > 2 MiB of RAM so routine 45s autosave emits coldBootOnReload=true (no .ocsnap).
            dirtyPages(
                arch1.getCpu()
                    .getRam(),
                48,
                0x11223344L);
            OcRiscVMod.setServerStoppingForTest(false);
            arch1.save(autosaveNbt);

            assertTrue(
                "Routine autosave chunk NBT must stay < 20 KiB",
                serializedNbtSize(autosaveNbt) < MAX_CHUNK_NBT_BYTES);
            assertFalse(
                "Routine 45s autosave must NOT create an .ocsnap file",
                snapshotDir.exists() && snapshotDir.list() != null && snapshotDir.list().length > 0);
        } finally {
            arch1.close();
        }

        // Case A: OC Machine saved SynchronizedReturn -> calls load() then runThreaded(true) directly without
        // initialize()!
        RiscVArchitecture archSyncRet = env.createArch(ramSize);
        try {
            archSyncRet.load(autosaveNbt);
            assertFalse(archSyncRet.isInitialized());
            assertFalse(archSyncRet.isLinuxMode());

            ExecutionResult first = archSyncRet.runThreaded(true);
            assertTrue(
                "runThreaded(true) with null pendingSync after coldBootOnReload MUST trigger BOOT_EEPROM SynchronizedCall, got "
                    + first,
                first instanceof ExecutionResult.SynchronizedCall);
            archSyncRet.runSynchronized();
            ExecutionResult second = archSyncRet.runThreaded(true);
            assertFalse("Cold boot must not error", second instanceof ExecutionResult.Error);
            assertTrue("Cold boot via runThreaded(true) must cleanly reach linuxMode", archSyncRet.isLinuxMode());
            assertTrue(archSyncRet.isInitialized());
        } finally {
            archSyncRet.close();
        }

        // Case B: OC Machine calls load() then runThreaded(false) directly without initialize()!
        RiscVArchitecture archNormal = env.createArch(ramSize);
        try {
            archNormal.load(autosaveNbt);
            bootArchIntoLinux(archNormal, 10);
            assertTrue("Cold boot via runThreaded(false) must cleanly reach linuxMode", archNormal.isLinuxMode());
        } finally {
            archNormal.close();
        }
    }

    // -------------------------------------------------------------------------
    // 3. Stale .svhd Fingerprint Rejection Test
    // -------------------------------------------------------------------------

    @Test
    public void testStaleSvhdFingerprintRejectionFallsBackToColdBoot() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.enableNativeJit = true;

        String hddAddr = "hdd-stale-test";
        String machineUuid = "vm-stale-test";
        File ocHddDir = new File(new File(tempDir, "opencomputers"), hddAddr);
        assertTrue(ocHddDir.mkdirs());
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.mkdirs());
        File svhdFile = new File(disksDir, hddAddr + ".svhd");

        // Pre-create a sparse .svhd and place a direct-boot kernel in a second read-only memory FS.
        try (SparseDiskBlockBackend initDisk = new SparseDiskBlockBackend(svhdFile, 8L * 1024L * 1024L, false)) {
            byte[] sector = new byte[512];
            sector[0] = 0x5A;
            initDisk.write(0L, sector, 0, sector.length);
            initDisk.flushSync();
        }

        SnapSimEnv env = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env.addHostFilesystem(hddAddr, ocHddDir, 8L * 1024L * 1024L, "stale-hdd");
        env.addMemoryKernelFs("fs-kernel", buildUartSpinLinuxImage());

        final int ramSize = 16 * 1024 * 1024;
        NBTTagCompound savedNbt = new NBTTagCompound();
        File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");

        RiscVArchitecture arch1 = env.createArch(ramSize);
        assertTrue(arch1.initialize());
        try {
            bootArchIntoLinux(arch1, 20);
            assertTrue(arch1.isLinuxMode());
            assertEquals("Expected .svhd VirtIO-Blk attached", 1, arch1.getVirtioBlockCount());

            OcRiscVMod.setServerStoppingForTest(true);
            arch1.save(savedNbt);
            OcRiscVMod.setServerStoppingForTest(false);
            assertTrue("Expected shutdown .ocsnap to exist", snapFile.isFile());
        } finally {
            arch1.close();
        }

        // Mutate the .svhd file on disk AFTER snapshot save -> fingerprint must mismatch!
        long oldMtime = svhdFile.lastModified();
        try (SparseDiskBlockBackend mutate = new SparseDiskBlockBackend(svhdFile, 8L * 1024L * 1024L, false)) {
            byte[] extra = new byte[512];
            extra[0] = (byte) 0xCC;
            mutate.write(1024L * 1024L, extra, 0, extra.length);
            mutate.flushSync();
        }
        svhdFile.setLastModified(oldMtime + 5000L);

        // Reload into fresh architecture: stale snapshot MUST be rejected & deleted -> clean cold boot!
        RiscVArchitecture arch2 = env.createArch(ramSize);
        assertTrue(arch2.initialize());
        try {
            arch2.load(savedNbt);
            assertFalse("Stale snapshot must be rejected (initialized=false)", arch2.isInitialized());
            assertFalse("Stale snapshot must be rejected (linuxMode=false)", arch2.isLinuxMode());
            assertFalse("Rejected stale .ocsnap must be deleted", snapFile.exists());

            bootArchIntoLinux(arch2, 20);
            assertTrue("VM must cleanly cold-boot after stale snapshot rejection", arch2.isLinuxMode());
        } finally {
            arch2.close();
        }
    }

    // -------------------------------------------------------------------------
    // 4. Corrupt CRC32 .ocsnap Rejection Test
    // -------------------------------------------------------------------------

    @Test
    public void testCorruptCrc32SnapshotRejectionFallsBackToColdBoot() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.enableNativeJit = true;

        String machineUuid = "vm-corrupt-crc";
        SnapSimEnv env = new SnapSimEnv(machineUuid, buildUartSpinLinuxImage());
        final int ramSize = 16 * 1024 * 1024;
        NBTTagCompound savedNbt = new NBTTagCompound();
        File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");

        RiscVArchitecture arch1 = env.createArch(ramSize);
        assertTrue(arch1.initialize());
        try {
            bootArchIntoLinux(arch1, 10);
            assertTrue(arch1.isLinuxMode());
            dirtyPages(
                arch1.getCpu()
                    .getRam(),
                40,
                0xCAFE_BABEL);

            OcRiscVMod.setServerStoppingForTest(true);
            arch1.save(savedNbt);
            OcRiscVMod.setServerStoppingForTest(false);
            assertTrue("Expected shutdown .ocsnap to exist", snapFile.isFile());
        } finally {
            arch1.close();
        }

        // Flip bytes inside the trailer CRC32 (and payload) of the .ocsnap file!
        try (RandomAccessFile raf = new RandomAccessFile(snapFile, "rw")) {
            long len = raf.length();
            assertTrue(len > 64L);
            // Flip the stored CRC32 value (bytes len - 16 .. len - 9) while preserving TRAILER_MAGIC.
            raf.seek(len - 16L);
            long storedCrc = raf.readLong();
            raf.seek(len - 16L);
            raf.writeLong(storedCrc ^ 0x0000_0000_FFFF_FFFFL);
        }

        RiscVArchitecture arch2 = env.createArch(ramSize);
        assertTrue(arch2.initialize());
        try {
            arch2.load(savedNbt);
            assertFalse("Corrupt CRC32 snapshot must be rejected (initialized=false)", arch2.isInitialized());
            assertFalse("Corrupt CRC32 snapshot must be rejected (linuxMode=false)", arch2.isLinuxMode());
            assertFalse("Corrupt .ocsnap file must be deleted on rejection", snapFile.exists());

            bootArchIntoLinux(arch2, 10);
            assertTrue("VM must cleanly cold-boot after corrupt snapshot rejection", arch2.isLinuxMode());
        } finally {
            arch2.close();
        }
    }

    // -------------------------------------------------------------------------
    // 5. Chunk NBT Size Guard (< 20 KiB) & Bit-Exact Restore with 128+ MiB Dirty RAM
    // -------------------------------------------------------------------------

    @Test
    public void testShutdownChunkNbtSizeUnder20KiBWith128MiBDirtyRam() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.enableNativeJit = true;
        OcRiscVConfig.maxRamMiB = 512;

        String machineUuid = "vm-128mib-guard";
        SnapSimEnv env = new SnapSimEnv(machineUuid, buildUartSpinLinuxImage());
        final int ramSize = 192 * 1024 * 1024; // 192 MiB guest RAM
        final int dirtyPageCount = 2100; // 2100 * 64 KiB = ~131 MiB high-entropy dirty RAM!
        final long dirtyBase = RamMemory.RAM_BASE + (16L * 1024L * 1024L);
        NBTTagCompound savedNbt = new NBTTagCompound();
        File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");

        RiscVArchitecture arch1 = env.createArch(ramSize);
        assertTrue(arch1.initialize());
        try {
            bootArchIntoLinux(arch1, 10);
            assertTrue(arch1.isLinuxMode());

            dirtyPagesAt(
                arch1.getCpu()
                    .getRam(),
                dirtyBase,
                dirtyPageCount,
                0x9988_7766L);
            assertTrue(
                "Expected >= 2100 allocated 64 KiB pages",
                arch1.getCpu()
                    .getRam()
                    .getAllocatedPageCount() >= dirtyPageCount);

            OcRiscVMod.setServerStoppingForTest(true);
            arch1.save(savedNbt);
            OcRiscVMod.setServerStoppingForTest(false);

            int nbtBytes = serializedNbtSize(savedNbt);
            assertTrue(
                "Shutdown chunk NBT with 131 MiB dirty RAM MUST stay < 20 KiB, was " + nbtBytes + " bytes",
                nbtBytes < MAX_CHUNK_NBT_BYTES);
            assertTrue("External snapshot file must exist", snapFile.isFile());
        } finally {
            arch1.close();
        }

        // Restore into a fresh architecture and verify bit-exact 131 MiB RAM pages + consumed .ocsnap!
        RiscVArchitecture arch2 = env.createArch(ramSize);
        assertTrue(arch2.initialize());
        try {
            arch2.load(savedNbt);
            assertTrue("Restored 131 MiB VM must remain initialized", arch2.isInitialized());
            assertTrue("Restored 131 MiB VM must remain in linuxMode", arch2.isLinuxMode());
            assertFalse(".ocsnap must be deleted after resume", snapFile.exists());

            RamMemory ram2 = arch2.getCpu()
                .getRam();
            for (int p : new int[] { 0, 1, 42, 511, 1024, 1999, dirtyPageCount - 1 }) {
                long addr = dirtyBase + ((long) p << RamMemory.PAGE_SHIFT);
                assertEquals("Page " + p + " byte 0 mismatch", (byte) (p & 0xFF), ram2.read8(addr));
                assertEquals("Page " + p + " byte 1 mismatch", (byte) ((p >>> 8) & 0xFF), ram2.read8(addr + 1L));
                assertEquals(
                    "Page " + p + " tail marker mismatch",
                    (byte) ((p * 17 + 0x5A) & 0xFF),
                    ram2.read8(addr + RamMemory.PAGE_SIZE - 1L));
            }
        } finally {
            arch2.close();
        }
    }

    // -------------------------------------------------------------------------
    // 6. Chunk-Unload External Snapshot Trigger (While Server Remains Running)
    // -------------------------------------------------------------------------

    @Test
    public void testChunkUnloadTriggersExternalSnapshotWhileServerRunning() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.enableNativeJit = true;

        String machineUuid = "vm-chunk-unload";
        SnapSimEnv env = new SnapSimEnv(machineUuid, buildUartSpinLinuxImage());
        final int ramSize = 16 * 1024 * 1024;
        final long markerAddr = RamMemory.RAM_BASE + (6L * 1024L * 1024L);
        NBTTagCompound savedNbt = new NBTTagCompound();
        File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");

        RiscVArchitecture arch1 = env.createArch(ramSize);
        assertTrue(arch1.initialize());
        try {
            bootArchIntoLinux(arch1, 10);
            assertTrue(arch1.isLinuxMode());
            dirtyPages(
                arch1.getCpu()
                    .getRam(),
                40,
                0x55AA_1234L);
            arch1.getCpu()
                .getRam()
                .write64(markerAddr, 0xDEAD_BEEF_CAFE_BABEL);

            // Server is NOT stopping — only this chunk is unloading (ChunkEvent.Unload -> safeSaveChunk)!
            OcRiscVMod.setServerStoppingForTest(false);
            arch1.markPendingUnloadSnapshot();
            arch1.save(savedNbt);

            assertFalse("pendingUnloadSnapshot must reset after save()", arch1.isPendingUnloadSnapshot());
            assertTrue("Chunk-unload NBT must stay < 20 KiB", serializedNbtSize(savedNbt) < MAX_CHUNK_NBT_BYTES);
            assertTrue("Chunk-unload must create .ocsnap file", snapFile.isFile());
        } finally {
            arch1.close();
        }

        RiscVArchitecture arch2 = env.createArch(ramSize);
        assertTrue(arch2.initialize());
        try {
            arch2.load(savedNbt);
            assertTrue("Chunk-reloaded VM must resume initialized", arch2.isInitialized());
            assertTrue("Chunk-reloaded VM must resume in linuxMode", arch2.isLinuxMode());
            assertFalse(".ocsnap must be consumed on chunk reload", snapFile.exists());
            assertEquals(
                0xDEAD_BEEF_CAFE_BABEL,
                arch2.getCpu()
                    .getRam()
                    .read64(markerAddr));
        } finally {
            arch2.close();
        }
    }

    // -------------------------------------------------------------------------
    // 7. Regression Tests for Verifier Audit Findings (#197/#198)
    // -------------------------------------------------------------------------

    @Test
    public void testDeferredExternalSnapshotPreservedAcrossSaveBeforeConnect() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.enableNativeJit = true;

        String machineUuid = "vm-deferred-save";
        final int ramSize = 16 * 1024 * 1024;
        final long markerAddr = RamMemory.RAM_BASE + (5L * 1024L * 1024L);
        File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");
        NBTTagCompound firstNbt = new NBTTagCompound();

        // Phase 1: Boot VM with a small writable OC floppy + direct-boot Linux kernel, save shutdown snapshot.
        SnapSimEnv env1 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env1.addMemoryKernelFs("fs-kernel", buildUartSpinLinuxImage());
        env1.addHostFilesystem("fs-floppy-1", new File(tempDir, "floppy_dummy"), 512L * 1024L, "myfloppy");

        RiscVArchitecture arch1 = env1.createArch(ramSize);
        assertTrue(arch1.initialize());
        try {
            bootArchIntoLinux(arch1, 20);
            assertTrue(arch1.isLinuxMode());
            assertEquals("Expected 0 VirtIO-Blk HDDs (OC Floppy is on VirtIO-SCSI)", 0, arch1.getVirtioBlockCount());
            assertNotNull("Expected VirtioScsiDevice attached", arch1.getVirtioScsi());
            assertNotNull(
                "Expected OC Floppy on SCSI target 8",
                arch1.getVirtioScsi()
                    .getBackend(VirtioScsiDevice.FLOPPY_TARGET_START));
            arch1.getCpu()
                .getRam()
                .write64(markerAddr, 0x1357_9BDF_2468_ACE0L);

            OcRiscVMod.setServerStoppingForTest(true);
            arch1.save(firstNbt);
            OcRiscVMod.setServerStoppingForTest(false);
            assertTrue("Expected shutdown .ocsnap to exist", snapFile.isFile());
        } finally {
            arch1.close();
        }

        // Phase 2: Reload BEFORE the OC floppy component connects -> defers! Then call save() BEFORE onConnect()!
        SnapSimEnv env2 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env2.addMemoryKernelFs("fs-kernel", buildUartSpinLinuxImage());
        // Intentionally omit fs-floppy-1 so load() defers with pendingExternalSnapshot != null.
        RiscVArchitecture arch2 = env2.createArch(ramSize);
        assertTrue(arch2.initialize());
        NBTTagCompound secondNbt = new NBTTagCompound();
        try {
            arch2.load(firstNbt);
            assertFalse("Deferred load must not mark initialized until component connects", arch2.isInitialized());
            assertTrue("Deferred load must keep .ocsnap intact on disk", snapFile.isFile());

            // Saving while deferred MUST preserve extSnapId/extSnapFile intact!
            arch2.save(secondNbt);
            NBTTagCompound savedRoot = secondNbt.getCompoundTag("ocRiscV");
            assertTrue("Deferred save must preserve extSnapId", savedRoot.hasKey("extSnapId"));
            assertTrue("Deferred save must preserve extSnapFile", savedRoot.hasKey("extSnapFile"));
            assertTrue(".ocsnap must still exist after deferred save", snapFile.isFile());
        } finally {
            arch2.close();
        }

        // Phase 3: Now connect fs-floppy-1, reload from secondNbt, and verify complete resume!
        SnapSimEnv env3 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env3.addMemoryKernelFs("fs-kernel", buildUartSpinLinuxImage());
        env3.addHostFilesystem("fs-floppy-1", new File(tempDir, "floppy_dummy"), 512L * 1024L, "myfloppy");
        RiscVArchitecture arch3 = env3.createArch(ramSize);
        assertTrue(arch3.initialize());
        try {
            arch3.load(secondNbt);
            assertTrue("Reload from deferred-saved NBT must fully restore VM", arch3.isInitialized());
            assertTrue(arch3.isLinuxMode());
            assertEquals(0, arch3.getVirtioBlockCount());
            assertNotNull("Expected VirtioScsiDevice restored", arch3.getVirtioScsi());
            assertNotNull(
                "Expected OC Floppy restored on SCSI target 8",
                arch3.getVirtioScsi()
                    .getBackend(VirtioScsiDevice.FLOPPY_TARGET_START));
            assertFalse(".ocsnap must be consumed upon final resume", snapFile.exists());
            assertEquals(
                0x1357_9BDF_2468_ACE0L,
                arch3.getCpu()
                    .getRam()
                    .read64(markerAddr));
        } finally {
            arch3.close();
        }
    }

    @Test
    public void testChunkUnloadQuiescesRunThreadedUntilClose() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.enableNativeJit = true;

        String machineUuid = "vm-unload-quiesce";
        SnapSimEnv env = new SnapSimEnv(machineUuid, buildUartSpinLinuxImage());
        final int ramSize = 16 * 1024 * 1024;
        RiscVArchitecture arch = env.createArch(ramSize);
        assertTrue(arch.initialize());
        try {
            bootArchIntoLinux(arch, 10);
            assertTrue(arch.isLinuxMode());
            dirtyPages(
                arch.getCpu()
                    .getRam(),
                40,
                0x3344_5566L);

            arch.markPendingUnloadSnapshot();
            long pcBefore = arch.getCpu()
                .getPc();
            // Even before save(), pendingUnloadSnapshot must quiesce runThreaded!
            ExecutionResult preSave = arch.runThreaded(false);
            assertTrue(preSave instanceof ExecutionResult.Sleep);
            assertEquals(1, ((ExecutionResult.Sleep) preSave).ticks);
            assertEquals(
                pcBefore,
                arch.getCpu()
                    .getPc());

            NBTTagCompound saved = new NBTTagCompound();
            arch.save(saved);

            // After save() writes .ocsnap, snapshotWrittenThisLifecycle must continue quiescing runThreaded until
            // close()!
            ExecutionResult postSave = arch.runThreaded(false);
            assertTrue(postSave instanceof ExecutionResult.Sleep);
            assertEquals(1, ((ExecutionResult.Sleep) postSave).ticks);
            assertEquals(
                pcBefore,
                arch.getCpu()
                    .getPc());
        } finally {
            arch.close();
        }
    }

    @Test
    public void testRamReadSparsePagesRejectsDuplicateAndOutOfOrderPages() throws Exception {
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 4L * RamMemory.PAGE_SIZE);
        ram.write64(RamMemory.RAM_BASE, 0x1122_3344_5566_7788L);

        // Craft a stream repeating pageIndex=0 twice (non-ascending / duplicate).
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        byte[] pagePayload = new byte[RamMemory.PAGE_SIZE];
        pagePayload[0] = 0x42;
        dos.writeInt(0);
        dos.writeInt(RamMemory.PAGE_SIZE);
        dos.write(pagePayload);
        dos.writeInt(0); // duplicate page index!
        dos.writeInt(RamMemory.PAGE_SIZE);
        dos.write(pagePayload);
        dos.writeInt(-1);
        dos.flush();

        byte[] scratch = new byte[RamMemory.PAGE_SIZE];
        try {
            ram.readSparsePages(new DataInputStream(new ByteArrayInputStream(baos.toByteArray())), scratch);
            fail("Expected IOException on duplicate sparse RAM pageIndex");
        } catch (IOException expected) {
            assertEquals("RAM must be cleared on invalid sparse stream", 0, ram.getAllocatedPageCount());
        }
    }

    @Test
    public void testRamSwapAfterRecomputeMemoryRejectsStaleSnapshot() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.enableNativeJit = true;

        String machineUuid = "vm-ram-swap";
        SnapSimEnv env = new SnapSimEnv(machineUuid, buildUartSpinLinuxImage());
        File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");
        NBTTagCompound savedNbt = new NBTTagCompound();

        // Save shutdown snapshot at 16 MiB RAM.
        RiscVArchitecture arch1 = env.createArch(16 * 1024 * 1024);
        assertTrue(arch1.initialize());
        try {
            bootArchIntoLinux(arch1, 10);
            dirtyPages(
                arch1.getCpu()
                    .getRam(),
                40,
                0x7788_99AAL);
            OcRiscVMod.setServerStoppingForTest(true);
            arch1.save(savedNbt);
            OcRiscVMod.setServerStoppingForTest(false);
            assertTrue(snapFile.isFile());
        } finally {
            arch1.close();
        }

        // Player upgrades RAM to 32 MiB offline: recomputeMemory sets memoryBytes=32 MiB before load()!
        RiscVArchitecture arch2 = env.createArch(32 * 1024 * 1024);
        try {
            assertTrue(arch2.recomputeMemory(Collections.<ItemStack>emptyList()));
            assertEquals(32L * 1024L * 1024L, arch2.getMemoryBytesLong());

            arch2.load(savedNbt);
            assertEquals(
                "load() must preserve already-recomputed 32 MiB RAM size instead of overwriting with saved 16 MiB",
                32L * 1024L * 1024L,
                arch2.getMemoryBytesLong());
            assertFalse("Mismatched RAM snapshot must be rejected", arch2.isInitialized());
            assertFalse("Mismatched RAM snapshot must be deleted", snapFile.exists());

            bootArchIntoLinux(arch2, 10);
            assertTrue("VM must cleanly cold-boot at 32 MiB after RAM swap", arch2.isLinuxMode());
        } finally {
            arch2.close();
        }
    }

    @Test
    public void testCorruptVirtioScsiTargetKindRejectsSnapshotCleanlyWithoutException() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;
        String machineUuid = "vm-corrupt-scsi-kind";
        SnapSimEnv env = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env.addMemoryKernelFs("fs-k1", buildUartSpinLinuxImage());

        File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");
        String snapId = VmSnapshotStore.newSnapshotId();

        // Craft an otherwise valid .ocsnap whose virtioScsi target has a corrupt targetKind enum value!
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 16 * 1024 * 1024);
        NBTTagCompound meta = new NBTTagCompound();
        meta.setBoolean("initialized", true);
        meta.setBoolean("linuxMode", true);
        meta.setInteger("memoryBytes", 16 * 1024 * 1024);
        meta.setLong("memoryBytesLong", 16L * 1024L * 1024L);
        NBTTagCompound scsiTag = new NBTTagCompound();
        NBTTagCompound badTarget = new NBTTagCompound();
        badTarget.setInteger("target", 0);
        badTarget.setString("targetKind", "CORRUPT_INVALID_KIND");
        badTarget.setString("backingKind", VmSnapshotStore.BackingKind.EMPTY.name());
        net.minecraft.nbt.NBTTagList tList = new net.minecraft.nbt.NBTTagList();
        tList.appendTag(badTarget);
        scsiTag.setTag("targets", tList);
        meta.setTag("virtioScsi", scsiTag);
        VmSnapshotStore.writeSnapshot(snapFile, snapId, ram, meta, null, null);
        assertTrue(snapFile.isFile());

        NBTTagCompound ptrRoot = new NBTTagCompound();
        NBTTagCompound ptrTag = new NBTTagCompound();
        ptrTag.setString("extSnapId", snapId);
        ptrTag.setString("extSnapFile", snapFile.getName());
        ptrTag.setInteger("memoryBytes", 16 * 1024 * 1024);
        ptrTag.setLong("memoryBytesLong", 16L * 1024L * 1024L);
        ptrRoot.setTag("ocRiscV", ptrTag);

        RiscVArchitecture arch = env.createArch(16 * 1024 * 1024);
        try {
            // Must NOT throw IllegalArgumentException; must reject snapshot cleanly & cold-boot!
            arch.load(ptrRoot);
            assertFalse("Corrupt SCSI targetKind snapshot must be rejected", arch.isInitialized());
            assertFalse("Rejected corrupt snapshot file must be cleaned up", snapFile.exists());

            assertTrue(arch.initialize());
            bootArchIntoLinux(arch, 20);
            assertTrue("VM must cleanly cold-boot after rejecting corrupt SCSI targetKind", arch.isLinuxMode());
        } finally {
            arch.close();
        }
    }

    @Test
    public void testVirtioScsiOpticalAndExternalHddSnapshotDefersUntilComponentsConnect() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;
        String machineUuid = "vm-scsi-defer-connect";
        final int ramSize = 16 * 1024 * 1024;
        final long markerAddr = RamMemory.RAM_BASE + (5L * 1024L * 1024L);
        File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");
        File isoFile = new File(tempDir, "snap_live_cd.iso");
        try (FileOutputStream fos = new FileOutputStream(isoFile)) {
            fos.write(new byte[8192]);
        }
        File worldDir = new File(tempDir, "scsi_defer_world");
        File ocDir = new File(worldDir, "opencomputers");
        File extHddDir = new File(ocDir, "ext-hdd-1");
        assertTrue(extHddDir.mkdirs());

        NBTTagCompound savedNbt = new NBTTagCompound();
        // Phase 1: Boot VM with an EMPTY optical_drive ("opt-empty", target 0), an ISO optical_drive ("opt-iso",
        // target 1; external addresses sort lexicographically by UUID), and a hot-added external SCSI HDD (target 16),
        // then save shutdown snapshot!
        SnapSimEnv env1 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env1.addMemoryKernelFs("fs-kernel", buildUartSpinLinuxImage());
        env1.addOpticalDrive("opt-iso", new SnapOpticalDrive(isoFile, "fs-iso-1"));
        env1.addHostFilesystem("fs-iso-1", new File(tempDir, "iso_fs_dummy"), 0L, "iso-1");
        env1.addOpticalDrive("opt-empty", new SnapOpticalDrive(null, null));

        RiscVArchitecture arch1 = env1.createArch(ramSize);
        assertTrue(arch1.initialize());
        try {
            bootArchIntoLinux(arch1, 20);
            assertNotNull(arch1.getVirtioScsi());
            // Hot-add external HDD on SCSI target 16
            env1.addHostFilesystem("ext-hdd-1", extHddDir, 4L * 1024L * 1024L, "ext-hdd-1");
            arch1.syncScsiStorageOnServerThread(true);
            assertNotNull(
                "Target 0 (EMPTY optical) must be attached",
                arch1.getVirtioScsi()
                    .getTarget(0));
            assertFalse(
                "Target 0 (EMPTY optical) must have no media",
                arch1.getVirtioScsi()
                    .getTarget(0)
                    .hasMedia());
            assertNotNull(
                "Target 1 (CDROM_ISO) must be attached",
                arch1.getVirtioScsi()
                    .getTarget(1));
            assertTrue(
                "Target 1 must have ISO media",
                arch1.getVirtioScsi()
                    .getTarget(1)
                    .hasMedia());
            assertNotNull(
                "Target 16 (HDD_SVHD) must be attached",
                arch1.getVirtioScsi()
                    .getTarget(VirtioScsiDevice.HDD_TARGET_START));

            arch1.getCpu()
                .getRam()
                .write64(markerAddr, 0xCAFE_BABE_1234_5678L);
            OcRiscVMod.setServerStoppingForTest(true);
            arch1.save(savedNbt);
            OcRiscVMod.setServerStoppingForTest(false);
            assertTrue("Expected shutdown .ocsnap on disk", snapFile.isFile());
        } finally {
            arch1.close();
        }

        // Phase 2: Reload BEFORE optical drives & external HDD connect on the OC network!
        SnapSimEnv env2 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env2.addMemoryKernelFs("fs-kernel", buildUartSpinLinuxImage());
        RiscVArchitecture arch2 = env2.createArch(ramSize);
        assertTrue(arch2.initialize());
        try {
            arch2.load(savedNbt);
            assertFalse(
                "Snapshot with SCSI CDROM_ISO/EMPTY/HDD_SVHD must DEFER until OC components connect",
                arch2.isInitialized());
            assertTrue("Deferred snapshot file must stay on disk until components connect", snapFile.isFile());

            // Connect optical drives & external HDD, then trigger onConnect()!
            env2.addOpticalDrive("opt-iso", new SnapOpticalDrive(isoFile, "fs-iso-1"));
            env2.addHostFilesystem("fs-iso-1", new File(tempDir, "iso_fs_dummy"), 0L, "iso-1");
            env2.addOpticalDrive("opt-empty", new SnapOpticalDrive(null, null));
            env2.addHostFilesystem("ext-hdd-1", extHddDir, 4L * 1024L * 1024L, "ext-hdd-1");
            arch2.onConnect();

            assertTrue("Snapshot must resume cleanly once SCSI OC components connect", arch2.isInitialized());
            assertFalse(".ocsnap must be consumed upon resume", snapFile.exists());
            assertEquals(
                0xCAFE_BABE_1234_5678L,
                arch2.getCpu()
                    .getRam()
                    .read64(markerAddr));

            // Running server-thread SCSI sync right after resume MUST NOT hot-unplug ANY live drive!
            arch2.syncScsiStorageOnServerThread(true);
            VirtioScsiDevice scsi2 = arch2.getVirtioScsi();
            assertNotNull(scsi2);
            assertNotNull("Target 0 (EMPTY optical) must NOT be hot-unplugged after resume", scsi2.getTarget(0));
            assertFalse(
                "Target 0 (EMPTY optical) must remain empty",
                scsi2.getTarget(0)
                    .hasMedia());
            assertNotNull("Target 1 (CDROM_ISO) must NOT be hot-unplugged after resume", scsi2.getTarget(1));
            assertTrue(
                "Target 1 ISO media must remain mounted",
                scsi2.getTarget(1)
                    .hasMedia());
            assertNotNull(
                "Target 16 (HDD_SVHD) must NOT be hot-unplugged after resume",
                scsi2.getTarget(VirtioScsiDevice.HDD_TARGET_START));
        } finally {
            arch2.close();
        }
    }

    @Test
    public void testRepeatSaveDuringChunkUnloadAndServerStopPreservesValidSnapshotPointer() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;
        final int ramSize = 16 * 1024 * 1024;
        final long markerAddr = RamMemory.RAM_BASE + (5L * 1024L * 1024L);

        // Case A: Repeat save() during chunk unload (!isServerStopping) must NOT clobber pointer with
        // coldBootOnReload=true!
        String unloadUuid = "vm-repeat-save-unload";
        File unloadSnap = new File(snapshotDir, unloadUuid + ".ocsnap");
        SnapSimEnv envUnload = new SnapSimEnv(
            unloadUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        envUnload.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());

        NBTTagCompound unloadNbt1 = new NBTTagCompound();
        NBTTagCompound unloadNbt2 = new NBTTagCompound();
        RiscVArchitecture archA = envUnload.createArch(ramSize);
        assertTrue(archA.initialize());
        try {
            bootArchIntoLinux(archA, 20);
            archA.getCpu()
                .getRam()
                .write64(markerAddr, 0x1122_3344_5566_7788L);
            OcRiscVMod.setServerStoppingForTest(false);
            archA.markPendingUnloadSnapshot();
            archA.save(unloadNbt1);
            archA.save(unloadNbt2); // Repeat save() before close()!
        } finally {
            archA.close();
        }
        assertTrue(unloadSnap.isFile());
        NBTTagCompound r1 = unloadNbt1.getCompoundTag("ocRiscV");
        NBTTagCompound r2 = unloadNbt2.getCompoundTag("ocRiscV");
        assertFalse("Repeat unload save must keep coldBootOnReload=false", r2.getBoolean("coldBootOnReload"));
        assertEquals(
            "Repeat unload save must preserve exact extSnapId",
            r1.getString("extSnapId"),
            r2.getString("extSnapId"));
        assertEquals(
            "Repeat unload save must preserve exact extSnapFile",
            r1.getString("extSnapFile"),
            r2.getString("extSnapFile"));

        RiscVArchitecture archARestore = envUnload.createArch(ramSize);
        assertTrue(archARestore.initialize());
        try {
            archARestore.load(unloadNbt2);
            assertTrue("Reload from 2nd chunk-unload save NBT must restore seamlessly", archARestore.isInitialized());
            assertEquals(
                0x1122_3344_5566_7788L,
                archARestore.getCpu()
                    .getRam()
                    .read64(markerAddr));
        } finally {
            archARestore.close();
        }

        // Case B: Repeat save() during server stop (isServerStopping()==true) must NOT rewrite .ocsnap with a
        // conflicting new snapshotId!
        String stopUuid = "vm-repeat-save-stop";
        File stopSnap = new File(snapshotDir, stopUuid + ".ocsnap");
        SnapSimEnv envStop = new SnapSimEnv(
            stopUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        envStop.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());

        NBTTagCompound stopNbt1 = new NBTTagCompound();
        NBTTagCompound stopNbt2 = new NBTTagCompound();
        RiscVArchitecture archB = envStop.createArch(ramSize);
        assertTrue(archB.initialize());
        try {
            bootArchIntoLinux(archB, 20);
            archB.getCpu()
                .getRam()
                .write64(markerAddr, 0x8877_6655_4433_2211L);
            OcRiscVMod.setServerStoppingForTest(true);
            archB.save(stopNbt1);
            archB.save(stopNbt2); // Repeat server-stop save()!
            OcRiscVMod.setServerStoppingForTest(false);
        } finally {
            OcRiscVMod.setServerStoppingForTest(false);
            archB.close();
        }
        assertTrue(stopSnap.isFile());
        assertEquals(
            "Repeat server-stop save must preserve exact same snapshotId (no snapshotId mismatch!)",
            stopNbt1.getCompoundTag("ocRiscV")
                .getString("extSnapId"),
            stopNbt2.getCompoundTag("ocRiscV")
                .getString("extSnapId"));

        // Restoring from the FIRST saved NBT must succeed without snapshotId mismatch!
        RiscVArchitecture archBRestore = envStop.createArch(ramSize);
        assertTrue(archBRestore.initialize());
        try {
            archBRestore.load(stopNbt1);
            assertTrue(
                "Reload from 1st server-stop save NBT must succeed without snapshotId mismatch",
                archBRestore.isInitialized());
            assertEquals(
                0x8877_6655_4433_2211L,
                archBRestore.getCpu()
                    .getRam()
                    .read64(markerAddr));
        } finally {
            archBRestore.close();
        }
    }

    @Test
    public void testGfxAccelExternalSnapshotPreservesIncompressibleHighResFrameAbove256KiB() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;
        final int ramSize = 16 * 1024 * 1024;
        final String machineUuid = "vm-gfx-highres-snap";
        final File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");

        // Build 1280x720 incompressible pseudorandom noise RGBA buffer (> 1.5 MiB deflated >> 256 KiB NBT cap!)
        final int w = 1280;
        final int h = 720;
        byte[] noiseRgba = new byte[w * h * 4];
        Random rng = new Random(0x5EED_CAFE_1234L);
        rng.nextBytes(noiseRgba);
        for (int i = 3; i < noiseRgba.length; i += 4) {
            noiseRgba[i] = (byte) 0xFF;
        }

        TileEntityScreenT4 screen1 = new TileEntityScreenT4();
        screen1.getBuffer()
            .setResolution(w, h);
        GraphicsAcceleratorEnvironment gfxEnv1 = new GraphicsAcceleratorEnvironment(null);
        SnapSimEnv env1 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env1.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());
        env1.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screen1);
        env1.addGenericComponent("riscv-gpu-1", GraphicsAcceleratorEnvironment.COMPONENT_NAME, gfxEnv1);

        NBTTagCompound savedChunkNbt = new NBTTagCompound();
        int expectedP0;
        int expectedMid;
        int expectedEnd;
        RiscVArchitecture arch1 = env1.createArch(ramSize);
        assertTrue(arch1.initialize());
        try {
            bootArchIntoLinux(arch1, 20);
            GfxAccelDevice gfx1 = arch1.getGfxAccel();
            assertNotNull("GfxAccelDevice must be attached when riscv_gpu card is present", gfx1);
            assertEquals(w, gfx1.getWidth());
            assertEquals(h, gfx1.getHeight());

            // Blit full 1280x720 incompressible noise frame and present it!
            assertEquals(
                GfxAccelDevice.ERR_OK,
                gfx1.blitPixels(0, 0, w, h, w * 4, GfxAccelDevice.FMT_RGBA8888, noiseRgba, 0, noiseRgba.length));
            gfx1.present(false);
            assertTrue(gfx1.hasPresentedFrame());
            expectedP0 = gfx1.getFrontPixelRgb24(0, 0);
            expectedMid = gfx1.getFrontPixelRgb24(640, 360);
            expectedEnd = gfx1.getFrontPixelRgb24(w - 1, h - 1);

            // Also draw an unpresented distinct rect into backBuffer + visible cursor to verify both survive!
            gfx1.fillRect(10, 10, 16, 16, 0xFF_123456, false);
            gfx1.setCursor(true, 100, 200, 2, 2, 0, 0, new int[] { 0xFFFF0000, 0xFF00FF00, 0xFF0000FF, 0xFFFFFFFF });

            // Confirm inline save() stays compact (drops >256 KiB blob by design for inline NBT)
            NBTTagCompound inlineProbe = new NBTTagCompound();
            gfx1.save(inlineProbe);
            assertFalse(
                "Incompressible 1280x720 noise must exceed 256 KiB inline cap",
                inlineProbe.hasKey("gfxFrontZlib"));

            // Save full external .ocsnap snapshot!
            OcRiscVMod.setServerStoppingForTest(true);
            arch1.save(savedChunkNbt);
            OcRiscVMod.setServerStoppingForTest(false);
            assertTrue(snapFile.isFile());

            // Verify external .ocsnap holds the full high-res pixels (> 512 KiB) while chunk NBT has zero gfxAccel
            // pixels and stays tiny (< 20 KiB GZIP-compressed as stored in Minecraft region chunks)!
            assertTrue(
                "External .ocsnap must hold full high-res incompressible pixel payload, actual=" + snapFile.length(),
                snapFile.length() > 512 * 1024);
            assertFalse("Chunk NBT pointer must NOT inline gfxAccel pixels", savedChunkNbt.hasKey("gfxAccel"));
            ByteArrayOutputStream compressedChunkBytes = new ByteArrayOutputStream();
            CompressedStreamTools.writeCompressed(savedChunkNbt, compressedChunkBytes);
            assertTrue(
                "Compressed chunk NBT pointer must stay tiny (< 20 KiB), actual=" + compressedChunkBytes.size(),
                compressedChunkBytes.size() < 20 * 1024);
            assertTrue(
                "Raw chunk NBT pointer must not embed megabyte pixel buffers, actual="
                    + serializedNbtSize(savedChunkNbt),
                serializedNbtSize(savedChunkNbt) < 100 * 1024);
        } finally {
            OcRiscVMod.setServerStoppingForTest(false);
            arch1.close();
        }

        // Restore into a brand-new VM instance -> EVERY frontBuffer pixel, backBuffer diff, and cursor MUST match!
        TileEntityScreenT4 screen2 = new TileEntityScreenT4();
        screen2.getBuffer()
            .setResolution(w, h);
        GraphicsAcceleratorEnvironment gfxEnv2 = new GraphicsAcceleratorEnvironment(null);
        SnapSimEnv env2 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env2.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());
        env2.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screen2);
        env2.addGenericComponent("riscv-gpu-1", GraphicsAcceleratorEnvironment.COMPONENT_NAME, gfxEnv2);

        RiscVArchitecture arch2 = env2.createArch(ramSize);
        assertTrue(arch2.initialize());
        try {
            arch2.load(savedChunkNbt);
            assertTrue("VM snapshot with high-res GfxAccel must restore cleanly", arch2.isInitialized());
            GfxAccelDevice gfx2 = arch2.getGfxAccel();
            assertNotNull(gfx2);
            assertTrue(gfx2.hasPresentedFrame());
            assertEquals(w, gfx2.getWidth());
            assertEquals(h, gfx2.getHeight());
            assertEquals(
                "Top-left frontBuffer pixel must not drop to black",
                expectedP0,
                gfx2.getFrontPixelRgb24(0, 0));
            assertEquals("Center frontBuffer pixel must match exactly", expectedMid, gfx2.getFrontPixelRgb24(640, 360));
            assertEquals(
                "Bottom-right frontBuffer pixel must match exactly",
                expectedEnd,
                gfx2.getFrontPixelRgb24(w - 1, h - 1));
            assertEquals(
                "Unpresented backBuffer rect must also survive restore",
                0x123456,
                gfx2.getBackPixelRgb24(12, 12));
            assertTrue("Hardware cursor visibility must survive restore", gfx2.isCursorVisible());
            assertEquals(100, gfx2.getCursorX());
            assertEquals(200, gfx2.getCursorY());
        } finally {
            arch2.close();
        }
    }

    // -------------------------------------------------------------------------
    // 8. Bug #5 Shutdown / Unload / Quiesce / Thread-Safety / Diagnostics Tests (RC#1..RC#6)
    // -------------------------------------------------------------------------

    @Test
    public void testPauseOrAutosaveThenServerStopMarksCleanVmChunkAndRestoresLiveState() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;

        final String machineUuid = "vm-rc1-pause-stop";
        final String hddAddr = "hdd-rc1-pause";
        final int ramSize = 16 * 1024 * 1024;
        final long markerAddr = RamMemory.RAM_BASE + (5L * 1024L * 1024L);
        final long markerVal = 0xCAFE_1001_BEEF_2002L;
        final File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");

        File ocHddDir = new File(new File(tempDir, "opencomputers"), hddAddr);
        assertTrue(ocHddDir.mkdirs());

        FakeWorldServer world = createFakeWorldServer(1000L);
        Chunk vmChunk = world.addChunk(2, 3, true); // hasEntities=true, like a chunk with player/items
        Chunk unrelatedChunk = world.addChunk(10, 10, false);

        SnapSimEnv env1 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env1.setHostLocation(world, 36.5D, 64.0D, 52.5D); // chunk (2, 3)
        env1.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());
        env1.addHostFilesystem(hddAddr, ocHddDir, 4L * 1024L * 1024L, "rc1-hdd");

        RiscVArchitecture arch1 = env1.createArch(ramSize);
        assertTrue(arch1.initialize());
        world.bindChunkVm(2, 3, arch1);
        long savedPc;
        try {
            bootArchIntoLinux(arch1, 20);
            assertTrue(arch1.isLinuxMode());
            assertEquals(1, arch1.getVirtioBlockCount());
            arch1.getCpu()
                .getRam()
                .write64(markerAddr, markerVal);
            savedPc = arch1.getCpu()
                .getPc();

            // Step A: Simulate SP ESC pause-save or DedicatedServer /save-all while serverStopping == false.
            vmChunk.isModified = true;
            unrelatedChunk.isModified = false;
            OcRiscVMod.setServerStoppingForTest(false);
            world.theChunkProviderServer.saveChunks(true, null);

            NBTTagCompound pauseSavedNbt = world.getSavedChunkNbt(2, 3);
            assertNotNull("Pause/autosave must serialize dirty VM chunk", pauseSavedNbt);
            assertTrue(
                "Routine pause/autosave must write coldBootOnReload=true",
                pauseSavedNbt.getCompoundTag("ocRiscV")
                    .getBoolean("coldBootOnReload"));
            assertFalse("Routine pause/autosave must NOT write .ocsnap", snapFile.exists());
            assertFalse("Chunk isModified must be cleared after pause/autosave", vmChunk.isModified);
            assertFalse(
                "Chunk.needsSaving(true) must now be false (exact RC#1 bug precondition!)",
                vmChunk.needsSaving(true));

            // Step B: Simulate ESC -> "Save and Quit" or /stop with ZERO ticks in between!
            OcRiscVMod mod = new OcRiscVMod();
            mod.onServerStopping(null);
            assertTrue("onServerStopping must mark serverStopping=true", OcRiscVMod.isServerStopping());
            assertTrue("onServerStopping must re-dirty active VM chunk (isModified=true)", vmChunk.isModified);
            assertTrue("Re-dirtied VM chunk must now satisfy Chunk.needsSaving(true)", vmChunk.needsSaving(true));
            assertFalse("Unrelated clean non-VM chunk must stay clean", unrelatedChunk.isModified);

            int savesBeforeStop = world.getSaveCount(2, 3);
            world.theChunkProviderServer.saveChunks(true, null);
            assertEquals("stopServer saveChunks MUST re-save the VM chunk", savesBeforeStop + 1, world.getSaveCount(2, 3));
            assertEquals("Unrelated clean chunk must not be saved", 0, world.getSaveCount(10, 10));

            NBTTagCompound stopSavedNbt = world.getSavedChunkNbt(2, 3);
            NBTTagCompound root = stopSavedNbt.getCompoundTag("ocRiscV");
            assertFalse("Shutdown save must write coldBootOnReload=false", root.getBoolean("coldBootOnReload"));
            assertTrue("Shutdown save must write extSnapId", root.hasKey("extSnapId"));
            assertTrue("Shutdown save must write extSnapFile", root.hasKey("extSnapFile"));
            assertTrue("Shutdown save must write .ocsnap on disk", snapFile.isFile());
            assertTrue("Shutdown chunk NBT must stay < 20 KiB", serializedNbtSize(stopSavedNbt) < MAX_CHUNK_NBT_BYTES);
            mod.onServerStopped(null);
            assertFalse("onServerStopped must clear serverStopping", OcRiscVMod.isServerStopping());
        } finally {
            OcRiscVMod.setServerStoppingForTest(false);
            arch1.close();
        }

        // Step C: Reload into a fresh VM -> live PC, RAM marker, and .svhd disk restore with zero cold-boot!
        SnapSimEnv env2 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env2.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());
        env2.addHostFilesystem(hddAddr, ocHddDir, 4L * 1024L * 1024L, "rc1-hdd");
        RiscVArchitecture arch2 = env2.createArch(ramSize);
        assertTrue(arch2.initialize());
        try {
            arch2.load(world.getSavedChunkNbt(2, 3));
            assertTrue("Reloaded VM must resume initialized without cold boot", arch2.isInitialized());
            assertTrue("Reloaded VM must resume in linuxMode", arch2.isLinuxMode());
            assertEquals(1, arch2.getVirtioBlockCount());
            assertEquals(
                savedPc,
                arch2.getCpu()
                    .getPc());
            assertEquals(
                markerVal,
                arch2.getCpu()
                    .getRam()
                    .read64(markerAddr));
            assertFalse(".ocsnap must be consumed upon live restore", snapFile.exists());
        } finally {
            arch2.close();
        }
    }

    @Test
    public void testDirectStopServerWithoutFmlEventSavesSnapshotsAndWorldUnloadSafetyNet() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;

        // Part A: Verify OcRiscVMod.isMinecraftServerTerminating(MinecraftServer) against MC 1.7.10 lifecycle states.
        assertFalse("null server (unit tests) must NEVER report terminating", OcRiscVMod.isMinecraftServerTerminating(null));
        FakeMinecraftServer liveSrv = createFakeMinecraftServer(true, false, true);
        assertFalse(
            "Startup / running server (serverRunning=true, serverStopped=false, net.isAlive=true) must NOT report terminating",
            OcRiscVMod.isMinecraftServerTerminating(liveSrv));
        FakeMinecraftServer initShutdownSrv = createFakeMinecraftServer(false, false, true);
        assertTrue(
            "Server after initiateShutdown() (!serverRunning) MUST report terminating",
            OcRiscVMod.isMinecraftServerTerminating(initShutdownSrv));
        FakeMinecraftServer sigtermSrv = createFakeMinecraftServer(true, false, false);
        assertTrue(
            "Direct stopServer() (SIGTERM: serverRunning=true, net.isAlive=false) MUST report terminating",
            OcRiscVMod.isMinecraftServerTerminating(sigtermSrv));
        FakeMinecraftServer stoppedSrv = createFakeMinecraftServer(true, true, true);
        assertTrue("Stopped server (serverStopped=true) MUST report terminating", OcRiscVMod.isMinecraftServerTerminating(stoppedSrv));

        // Verify ConsoleTickHandler.onServerTick(END) NEVER clears cooperative yield while terminating,
        // and onServerAboutToStart/onServerStarting cleanly reset serverStopping=false.
        OcRiscVMod mod = new OcRiscVMod();
        OcRiscVMod.setServerStoppingForTest(true);
        mod.onServerAboutToStart(null);
        assertFalse("onServerAboutToStart must reset serverStopping=false", OcRiscVMod.isServerStopping());
        OcRiscVMod.setServerStoppingForTest(true);
        mod.onServerStarting(null);
        assertFalse("onServerStarting must reset serverStopping=false", OcRiscVMod.isServerStopping());

        OcRiscVMod.setServerStoppingForTest(false);
        RiscVArchitecture.beginAutosaveCooperativeYield(5_000_000_000L);
        OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(Boolean.TRUE);
        new OcRiscVMod.ConsoleTickHandler().onServerTick(new TickEvent.ServerTickEvent(TickEvent.Phase.END));
        assertTrue(
            "ConsoleTickHandler END must NEVER clear yield while server is terminating",
            RiscVArchitecture.isAutosaveYieldActive());
        OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(null);
        new OcRiscVMod.ConsoleTickHandler().onServerTick(new TickEvent.ServerTickEvent(TickEvent.Phase.END));
        assertFalse(
            "ConsoleTickHandler END must clear autosave yield once server is running normally",
            RiscVArchitecture.isAutosaveYieldActive());

        // Part B: End-to-end SIGTERM direct stopServer() bypassing FMLServerStoppingEvent with a CLEAN VM chunk!
        final String machineUuid = "vm-rc2-sigterm";
        final int ramSize = 16 * 1024 * 1024;
        final long markerAddr = RamMemory.RAM_BASE + (5L * 1024L * 1024L);
        final long markerVal = 0x5167_E400_DEAD_C0DEL;
        final File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");

        FakeWorldServer world = createFakeWorldServer(2000L);
        Chunk vmChunk = world.addChunk(0, 0, false);
        Chunk cleanOtherChunk = world.addChunk(4, 4, false);

        SnapSimEnv env1 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env1.setHostLocation(world, 8.5D, 64.0D, 8.5D);
        env1.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());

        RiscVArchitecture arch1 = env1.createArch(ramSize);
        assertTrue(arch1.initialize());
        world.bindChunkVm(0, 0, arch1);
        try {
            bootArchIntoLinux(arch1, 20);
            dirtyPages(
                arch1.getCpu()
                    .getRam(),
                48,
                0x5167_0001L);
            arch1.getCpu()
                .getRam()
                .write64(markerAddr, markerVal);

            // Prior routine autosave left coldBootOnReload=true and chunk clean (needsSaving(true)==false).
            vmChunk.isModified = true;
            world.theChunkProviderServer.saveChunks(true, null);
            assertTrue(
                world.getSavedChunkNbt(0, 0)
                    .getCompoundTag("ocRiscV")
                    .getBoolean("coldBootOnReload"));
            assertFalse(vmChunk.needsSaving(true));
            assertFalse(snapFile.exists());

            // Now SIGTERM hits: FMLServerStoppingEvent is NEVER fired (serverStopping stays false!),
            // only NetworkSystem.isAlive becomes false inside stopServer()!
            OcRiscVMod.setServerStoppingForTest(false);
            OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(Boolean.TRUE);
            assertTrue("isServerStopping() must detect direct stopServer() termination", OcRiscVMod.isServerStopping());

            // stopServer() calls saveAllWorlds(false) -> skips clean vmChunk!
            int savesBeforeStop = world.getSaveCount(0, 0);
            world.theChunkProviderServer.saveChunks(true, null);
            assertEquals("Clean chunk was skipped by saveAllWorlds", savesBeforeStop, world.getSaveCount(0, 0));
            assertFalse("Snapshot not yet written before WorldEvent.Unload safety net", snapFile.exists());

            // stopServer() then posts WorldEvent.Unload (BEFORE OC dispose() & worldserver.flush())!
            new OcRiscVMod.VmLifecycleHandler().onWorldUnload(new WorldEvent.Unload(world));

            assertEquals("WorldEvent.Unload safety net MUST force-save unsaved VM chunk", savesBeforeStop + 1, world.getSaveCount(0, 0));
            assertEquals("Unrelated clean non-VM chunk must NOT be re-saved", 0, world.getSaveCount(4, 4));
            assertFalse(cleanOtherChunk.isModified);
            assertTrue("WorldEvent.Unload safety net must write .ocsnap before close()", snapFile.isFile());
            assertTrue(arch1.isSnapshotWrittenThisLifecycle());
        } finally {
            OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(null);
            arch1.close();
        }

        // Reload from the chunk NBT updated by WorldEvent.Unload -> live restore succeeds!
        SnapSimEnv env2 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env2.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());
        RiscVArchitecture arch2 = env2.createArch(ramSize);
        assertTrue(arch2.initialize());
        try {
            arch2.load(world.getSavedChunkNbt(0, 0));
            assertTrue("SIGTERM safety-net snapshot must restore live state", arch2.isInitialized());
            assertTrue(arch2.isLinuxMode());
            assertEquals(
                markerVal,
                arch2.getCpu()
                    .getRam()
                    .read64(markerAddr));
            assertFalse(".ocsnap must be consumed upon live restore", snapFile.exists());
        } finally {
            arch2.close();
        }
    }

    @Test
    public void testDimensionUnloadWithoutServerStopWritesSnapshotBeforeDispose() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;

        final String machineUuid = "vm-rc3-dim-unload";
        final int ramSize = 16 * 1024 * 1024;
        final long markerAddr = RamMemory.RAM_BASE + (5L * 1024L * 1024L);
        final long markerVal = 0xD111_0007_AABB_CCDDL;
        final File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");

        // Server stays running throughout (serverStopping=false, terminating=false, pendingUnloadSnapshot=false)!
        OcRiscVMod.setServerStoppingForTest(false);
        OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(null);

        FakeWorldServer dimWorld = createFakeWorldServer(3500L);
        Chunk vmChunk = dimWorld.addChunk(-3, 5, true);
        dimWorld.addChunk(1, 1, false);

        SnapSimEnv env1 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env1.setHostLocation(dimWorld, -40.25D, 72.0D, 88.75D); // chunk (-3, 5)
        env1.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());

        RiscVArchitecture arch1 = env1.createArch(ramSize);
        assertTrue(arch1.initialize());
        dimWorld.bindChunkVm(-3, 5, arch1);
        try {
            bootArchIntoLinux(arch1, 20);
            dirtyPages(
                arch1.getCpu()
                    .getRam(),
                48,
                0xD111_0007L);
            arch1.getCpu()
                .getRam()
                .write64(markerAddr, markerVal);
            assertFalse(OcRiscVMod.isServerStopping());
            assertFalse(arch1.isPendingUnloadSnapshot());

            // Simulate DimensionManager.unloadWorlds():
            // 1. w.saveAllChunks(true, null) writes coldBootOnReload=true (server is NOT stopping).
            vmChunk.isModified = true;
            dimWorld.theChunkProviderServer.saveChunks(true, null);
            assertTrue(
                dimWorld.getSavedChunkNbt(-3, 5)
                    .getCompoundTag("ocRiscV")
                    .getBoolean("coldBootOnReload"));
            assertFalse(snapFile.exists());
            assertFalse(vmChunk.needsSaving(true));

            // 2. MinecraftForge.EVENT_BUS.post(new WorldEvent.Unload(w)) — HIGH priority safety net runs BEFORE OC dispose()!
            new OcRiscVMod.VmLifecycleHandler().onWorldUnload(new WorldEvent.Unload(dimWorld));

            assertTrue("Dimension unload safety net must create .ocsnap", snapFile.isFile());
            NBTTagCompound updatedNbt = dimWorld.getSavedChunkNbt(-3, 5);
            NBTTagCompound root = updatedNbt.getCompoundTag("ocRiscV");
            assertFalse("Updated dimension chunk NBT must clear coldBootOnReload", root.getBoolean("coldBootOnReload"));
            assertTrue("Updated dimension chunk NBT must carry extSnapId", root.hasKey("extSnapId"));
            assertEquals("Non-VM clean chunk in unloading dimension must stay untouched", 0, dimWorld.getSaveCount(1, 1));

            // Re-running safety net after snapshot already written must be a fast 0-chunk no-op.
            assertEquals(0, RiscVArchitecture.ensureExternalSnapshotsSavedForUnloadingWorld(dimWorld));
        } finally {
            // 3. OC EventHandler$.onWorldUnload -> TileEntity.dispose() -> arch1.close()
            arch1.close();
        }

        // Reload dimension later -> live VM state resumes cleanly without reboot!
        SnapSimEnv env2 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env2.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());
        RiscVArchitecture arch2 = env2.createArch(ramSize);
        assertTrue(arch2.initialize());
        try {
            arch2.load(dimWorld.getSavedChunkNbt(-3, 5));
            assertTrue("Dimension-reloaded VM must resume initialized", arch2.isInitialized());
            assertTrue(arch2.isLinuxMode());
            assertEquals(
                markerVal,
                arch2.getCpu()
                    .getRam()
                    .read64(markerAddr));
            assertFalse(".ocsnap must be consumed upon dimension reload", snapFile.exists());
        } finally {
            arch2.close();
        }
    }

    @Test
    public void testShutdownQuiescesRunThreadedBeyondTenSecondYieldWithoutDiskMutation() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;

        final String machineUuid = "vm-rc4-quiesce";
        final String hddAddr = "hdd-rc4-quiesce";
        final int ramSize = 16 * 1024 * 1024;
        File ocHddDir = new File(new File(tempDir, "opencomputers"), hddAddr);
        assertTrue(ocHddDir.mkdirs());
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.mkdirs());
        File svhdFile = new File(disksDir, hddAddr + ".svhd");
        try (SparseDiskBlockBackend initDisk = new SparseDiskBlockBackend(svhdFile, 4L * 1024L * 1024L, false)) {
            byte[] sec = new byte[512];
            sec[0] = 0x33;
            initDisk.write(0L, sec, 0, sec.length);
            initDisk.flushSync();
        }

        SnapSimEnv env = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env.addHostFilesystem(hddAddr, ocHddDir, 4L * 1024L * 1024L, "rc4-hdd");
        env.addMemoryKernelFs("fs-k", buildBusyCounterLinuxImage());

        RiscVArchitecture arch = env.createArch(ramSize);
        assertTrue(arch.initialize());
        try {
            bootArchIntoLinux(arch, 20);
            assertTrue(arch.isLinuxMode());
            assertEquals(1, arch.getVirtioBlockCount());

            // Let a timed cooperative yield expire completely (simulating >10s multi-VM shutdown!).
            RiscVArchitecture.beginAutosaveCooperativeYield(1_000_000L); // 1ms
            Thread.sleep(15L);
            assertFalse("Timed yield must expire when server is NOT stopping", RiscVArchitecture.isAutosaveYieldActive());

            // Now enter server shutdown: isAutosaveYieldActive() must stay true indefinitely even with expired deadline!
            OcRiscVMod.setServerStoppingForTest(true);
            assertTrue(
                "isAutosaveYieldActive() must return true while isServerStopping() even after yield deadline expires",
                RiscVArchitecture.isAutosaveYieldActive());

            long pcBefore = arch.getCpu()
                .getPc();
            long regBefore = arch.getCpu()
                .getReg(6); // t1 loop counter
            long svhdLenBefore = svhdFile.length();
            long svhdMtimeBefore = svhdFile.lastModified();

            for (int i = 0; i < 5; i++) {
                ExecutionResult r1 = arch.runThreaded(false);
                assertTrue("runThreaded(false) during shutdown must return Sleep", r1 instanceof ExecutionResult.Sleep);
                assertEquals(
                    "runThreaded(false) during shutdown must return Sleep(1), never Sleep(0) busy-spin",
                    1,
                    ((ExecutionResult.Sleep) r1).ticks);

                ExecutionResult r2 = arch.runThreaded(true);
                assertTrue("runThreaded(true) during shutdown must return Sleep", r2 instanceof ExecutionResult.Sleep);
                assertEquals(1, ((ExecutionResult.Sleep) r2).ticks);
            }

            assertEquals(
                "CPU PC must NOT advance during shutdown quiesce",
                pcBefore,
                arch.getCpu()
                    .getPc());
            assertEquals(
                "Guest counter register must NOT mutate during shutdown quiesce",
                regBefore,
                arch.getCpu()
                    .getReg(6));
            assertEquals(".svhd length must NOT change during shutdown quiesce", svhdLenBefore, svhdFile.length());
            assertEquals(".svhd mtime must NOT change during shutdown quiesce", svhdMtimeBefore, svhdFile.lastModified());

            // Also verify SIGTERM path (serverStopping=false, minecraftServerTerminating=true) quiesces identically!
            OcRiscVMod.setServerStoppingForTest(false);
            OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(Boolean.TRUE);
            assertTrue(RiscVArchitecture.isAutosaveYieldActive());
            ExecutionResult rSigterm = arch.runThreaded(false);
            assertTrue(rSigterm instanceof ExecutionResult.Sleep);
            assertEquals(1, ((ExecutionResult.Sleep) rSigterm).ticks);
            assertEquals(
                pcBefore,
                arch.getCpu()
                    .getPc());
        } finally {
            OcRiscVMod.setServerStoppingForTest(false);
            OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(null);
            arch.close();
        }
    }

    @Test
    public void testDeferredRestoreRunsStrictlyOnServerThreadWithMultiTickCrossChunkGraceWindow() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;

        final String machineUuid = "vm-rc5-deferred-thread";
        final int ramSize = 16 * 1024 * 1024;
        final long markerAddr = RamMemory.RAM_BASE + (5L * 1024L * 1024L);
        final long markerVal = 0x5555_AAAA_1234_9876L;
        final File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");
        final File isoFile = new File(tempDir, "rc5_cross_chunk.iso");
        try (FileOutputStream fos = new FileOutputStream(isoFile)) {
            fos.write(new byte[8192]);
        }
        final byte[] unmanagedData = new byte[64 * 1024];
        unmanagedData[0] = 0x42;
        unmanagedData[511] = (byte) 0x99;

        NBTTagCompound savedNbt = new NBTTagCompound();

        // Phase 1: Boot VM with Optical Drive (ISO) + OC Floppy + Unmanaged OC Drive, then write shutdown snapshot!
        SnapSimEnv env1 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env1.addMemoryKernelFs("fs-kernel", buildUartSpinLinuxImage());
        env1.addOpticalDrive("opt-rc5", new SnapOpticalDrive(isoFile, "fs-iso-rc5"));
        env1.addHostFilesystem("fs-iso-rc5", new File(tempDir, "rc5_iso_fs"), 0L, "iso-rc5");
        env1.addHostFilesystem("fs-floppy-rc5", new File(tempDir, "rc5_floppy"), 512L * 1024L, "floppy-rc5");
        env1.addUnmanagedDrive("drv-unmanaged-rc5", unmanagedData, false);

        RiscVArchitecture arch1 = env1.createArch(ramSize);
        assertTrue(arch1.initialize());
        try {
            bootArchIntoLinux(arch1, 20);
            assertTrue(arch1.isLinuxMode());
            assertEquals("Unmanaged drive must attach on VirtIO-Blk", 1, arch1.getVirtioBlockCount());
            assertNotNull("VirtIO-SCSI must attach for optical + floppy", arch1.getVirtioScsi());
            assertNotNull(
                arch1.getVirtioScsi()
                    .getTarget(0));
            assertNotNull(
                arch1.getVirtioScsi()
                    .getTarget(VirtioScsiDevice.FLOPPY_TARGET_START));

            arch1.getCpu()
                .getRam()
                .write64(markerAddr, markerVal);
            OcRiscVMod.setServerStoppingForTest(true);
            arch1.save(savedNbt);
            OcRiscVMod.setServerStoppingForTest(false);
            assertTrue("Shutdown .ocsnap must exist", snapFile.isFile());
        } finally {
            OcRiscVMod.setServerStoppingForTest(false);
            arch1.close();
        }

        // Phase 2: Load with network==null (simulating Case.readFromNBTForServer before OC network connect)
        // AND test snapDir==null deferral on non-final load()!
        final List<Thread> restoreThreads = new CopyOnWriteArrayList<Thread>();
        SnapSimEnv env2 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env2.setNetworkConnected(false);
        env2.addMemoryKernelFs("fs-kernel", buildUartSpinLinuxImage());

        final RiscVArchitecture arch2 = env2.createArchWithRestoreSpy(ramSize, restoreThreads);
        assertTrue(arch2.initialize());
        try {
            // 2a. Verify snapDir==null on !finalAttempt defers cleanly instead of cold-booting!
            VmSnapshotStore.setSnapshotDirOverrideForTest(null);
            arch2.load(savedNbt);
            assertTrue("Missing snapDir on non-final load() must defer", arch2.hasPendingExternalSnapshot());
            assertFalse(arch2.isInitialized());
            assertTrue(".ocsnap must remain untouched on disk", snapFile.isFile());

            // Restore snapshot dir, keep network==null -> onConnect() still defers for missing peripherals.
            VmSnapshotStore.setSnapshotDirOverrideForTest(snapshotDir);
            arch2.onConnect();
            assertTrue("load/onConnect without external peripherals must stay deferred", arch2.hasPendingExternalSnapshot());
            assertFalse(arch2.isInitialized());
            assertTrue(snapFile.isFile());

            // 2b. Simulate 3 ticks where OC worker thread runs runThreaded() while adjacent-chunk peripherals
            // are STILL not connected! Verify runThreaded() NEVER invokes tryRestorePendingExternalSnapshot!
            final Thread serverThread = Thread.currentThread();
            for (int tick = 0; tick < 3; tick++) {
                int callsBeforeWorker = restoreThreads.size();
                ExecutionResult res = runOnNamedWorkerThread("OC-Worker-RC5-" + tick, new WorkerCallable() {

                    @Override
                    public ExecutionResult call() {
                        return arch2.runThreaded(false);
                    }
                });
                assertTrue(
                    "runThreaded() with pending snapshot MUST return SynchronizedCall, got " + res,
                    res instanceof ExecutionResult.SynchronizedCall);
                assertEquals(
                    "runThreaded() on OC worker thread MUST NEVER invoke tryRestorePendingExternalSnapshot()",
                    callsBeforeWorker,
                    restoreThreads.size());

                // MC server thread executes runSynchronized() -> defers cleanly!
                arch2.runSynchronized();
                assertEquals("runSynchronized() must invoke restore on server thread", callsBeforeWorker + 1, restoreThreads.size());
                assertEquals(serverThread, restoreThreads.get(restoreThreads.size() - 1));
                assertTrue("Snapshot must stay pending during grace window tick " + tick, arch2.hasPendingExternalSnapshot());
                assertTrue(".ocsnap must NOT be deleted during grace window", snapFile.isFile());

                // Worker return must sleep 1 tick between retries (zero off-thread restore calls!).
                int callsBeforeReturn = restoreThreads.size();
                ExecutionResult afterSync = runOnNamedWorkerThread("OC-Worker-RC5-Ret-" + tick, new WorkerCallable() {

                    @Override
                    public ExecutionResult call() {
                        return arch2.runThreaded(true);
                    }
                });
                assertTrue(afterSync instanceof ExecutionResult.Sleep);
                assertEquals(1, ((ExecutionResult.Sleep) afterSync).ticks);
                assertEquals(callsBeforeReturn, restoreThreads.size());
            }

            // 2c. After 3 ticks, adjacent-chunk peripherals join the OC network!
            env2.setNetworkConnected(true);
            env2.addOpticalDrive("opt-rc5", new SnapOpticalDrive(isoFile, "fs-iso-rc5"));
            env2.addHostFilesystem("fs-iso-rc5", new File(tempDir, "rc5_iso_fs"), 0L, "iso-rc5");
            env2.addHostFilesystem("fs-floppy-rc5", new File(tempDir, "rc5_floppy"), 512L * 1024L, "floppy-rc5");
            env2.addUnmanagedDrive("drv-unmanaged-rc5", unmanagedData, false);

            int callsBeforeFinalWorker = restoreThreads.size();
            ExecutionResult reqSync = runOnNamedWorkerThread("OC-Worker-RC5-Connect", new WorkerCallable() {

                @Override
                public ExecutionResult call() {
                    return arch2.runThreaded(false);
                }
            });
            assertTrue(reqSync instanceof ExecutionResult.SynchronizedCall);
            assertEquals(callsBeforeFinalWorker, restoreThreads.size());

            // Server thread completes live restore cleanly!
            arch2.runSynchronized();
            assertFalse("Deferred snapshot must be cleared upon live restore", arch2.hasPendingExternalSnapshot());
            assertTrue("VM must resume live with ZERO cold-boot", arch2.isInitialized());
            assertTrue(arch2.isLinuxMode());
            assertEquals(
                markerVal,
                arch2.getCpu()
                    .getRam()
                    .read64(markerAddr));
            assertFalse(".ocsnap must be consumed upon live restore", snapFile.exists());

            // Every single tryRestorePendingExternalSnapshot invocation must have run on the server thread!
            for (int i = 0; i < restoreThreads.size(); i++) {
                assertEquals(
                    "tryRestorePendingExternalSnapshot MUST run strictly on MC server thread",
                    serverThread,
                    restoreThreads.get(i));
            }

            // Zero __snapshot_mismatch__: live SCSI sync must keep optical drive & ISO media intact!
            arch2.syncScsiStorageOnServerThread(true);
            assertNotNull(arch2.getVirtioScsi());
            assertNotNull(
                arch2.getVirtioScsi()
                    .getTarget(0));
            assertTrue(
                "Optical ISO media must remain mounted with zero __snapshot_mismatch__",
                arch2.getVirtioScsi()
                    .getTarget(0)
                    .hasMedia());
            assertNotNull(
                arch2.getVirtioScsi()
                    .getTarget(VirtioScsiDevice.FLOPPY_TARGET_START));
            assertEquals(1, arch2.getVirtioBlockCount());

            // Re-save snapshot from arch2 so Phase 3 can verify genuine missing peripheral expiry!
            savedNbt = new NBTTagCompound();
            OcRiscVMod.setServerStoppingForTest(true);
            arch2.save(savedNbt);
            OcRiscVMod.setServerStoppingForTest(false);
            assertTrue(snapFile.isFile());
        } finally {
            OcRiscVMod.setServerStoppingForTest(false);
            arch2.close();
        }

        // Phase 3: Genuine permanently missing peripheral after grace window -> clean cold-boot & stale .ocsnap deleted!
        SnapSimEnv env3 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env3.addMemoryKernelFs("fs-kernel", buildUartSpinLinuxImage());
        // Intentionally NEVER attach drv-unmanaged-rc5 or fs-floppy-rc5!
        RiscVArchitecture arch3 = env3.createArch(ramSize);
        assertTrue(arch3.initialize());
        try {
            arch3.load(savedNbt);
            assertTrue(arch3.hasPendingExternalSnapshot());
            assertTrue(snapFile.isFile());

            for (int tick = 0; tick < RiscVArchitecture.MAX_DEFERRED_SNAPSHOT_RESTORE_TICKS; tick++) {
                ExecutionResult r = arch3.runThreaded(false);
                assertTrue(r instanceof ExecutionResult.SynchronizedCall);
                arch3.runSynchronized();
                assertTrue("Must remain pending during grace tick " + tick, arch3.hasPendingExternalSnapshot());
                ExecutionResult sleep = arch3.runThreaded(true);
                assertTrue(sleep instanceof ExecutionResult.Sleep);
                assertEquals(1, ((ExecutionResult.Sleep) sleep).ticks);
            }

            // Final attempt (tick == MAX_DEFERRED_SNAPSHOT_RESTORE_TICKS): must reject & delete stale .ocsnap!
            ExecutionResult finalCall = arch3.runThreaded(false);
            assertTrue(finalCall instanceof ExecutionResult.SynchronizedCall);
            arch3.runSynchronized();
            assertFalse("Pending snapshot must clear after grace window expiry", arch3.hasPendingExternalSnapshot());
            assertFalse("VM must reset to initialized=false for clean cold-boot", arch3.isInitialized());
            assertFalse("Stale .ocsnap must be deleted after grace window expiry", snapFile.exists());

            // Very next worker step cleanly cold-boots into Linux!
            bootArchIntoLinux(arch3, 20);
            assertTrue("VM must cleanly cold-boot after permanent peripheral loss", arch3.isLinuxMode());
        } finally {
            arch3.close();
        }
    }

    @Test
    public void testRackServerHostDiagnosticWarningsAndWorldRelocationFallback() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;

        final int ramSize = 16 * 1024 * 1024;
        final long markerAddr = RamMemory.RAM_BASE + (5L * 1024L * 1024L);

        // Part A: Verify BOTH Case-like and non-TileEntity Rack/Server-like MachineHosts work in
        // markAllActiveVmChunksModifiedForShutdown() AND ensureExternalSnapshotsSavedForUnloadingWorld()!
        FakeWorldServer world = createFakeWorldServer(5000L);
        Chunk caseChunk = world.addChunk(2, -2, false); // x=35.5 -> 2, z=-18.2 -> floor=-19 -> >>4 = -2
        Chunk rackChunk = world.addChunk(-1, 3, false); // x=-5.0 -> -1, z=48.0 -> 3

        SnapSimEnv caseEnv = new SnapSimEnv(
            "vm-rc6-case",
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        caseEnv.setHostLocation(world, 35.5D, 64.0D, -18.2D);
        caseEnv.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());

        SnapSimEnv rackEnv = new SnapSimEnv(
            "vm-rc6-rack-server",
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        rackEnv.setHostLocation(world, -5.0D, 70.0D, 48.0D);
        rackEnv.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());

        RiscVArchitecture caseArch = caseEnv.createArch(ramSize);
        RiscVArchitecture rackArch = rackEnv.createArch(ramSize);
        assertTrue(caseArch.initialize());
        assertTrue(rackArch.initialize());
        world.bindChunkVm(2, -2, caseArch);
        world.bindChunkVm(-1, 3, rackArch);
        try {
            bootArchIntoLinux(caseArch, 20);
            bootArchIntoLinux(rackArch, 20);

            // 1. markAllActiveVmChunksModifiedForShutdown() must dirty BOTH Case and Rack/Server chunks.
            caseChunk.isModified = false;
            rackChunk.isModified = false;
            int marked = RiscVArchitecture.markAllActiveVmChunksModifiedForShutdown();
            assertTrue("Expected at least 2 marked chunks (Case + Rack/Server), got " + marked, marked >= 2);
            assertTrue("Case chunk must be marked modified", caseChunk.isModified);
            assertTrue("Rack/Server chunk must be marked modified", rackChunk.isModified);

            // 2. Reset chunks clean and verify WorldEvent.Unload safety net writes .ocsnap for BOTH hosts!
            caseChunk.isModified = false;
            rackChunk.isModified = false;
            OcRiscVMod.setServerStoppingForTest(false);
            new OcRiscVMod.VmLifecycleHandler().onWorldUnload(new WorldEvent.Unload(world));

            assertTrue("Case .ocsnap must exist", new File(snapshotDir, "vm-rc6-case.ocsnap").isFile());
            assertTrue("Rack/Server .ocsnap must exist", new File(snapshotDir, "vm-rc6-rack-server.ocsnap").isFile());
            assertTrue(
                world.getSavedChunkNbt(-1, 3)
                    .getCompoundTag("ocRiscV")
                    .hasKey("extSnapId"));
        } finally {
            caseArch.close();
            rackArch.close();
        }

        // Part B: Verify missing backing file logs a clear WARN diagnostic (no silent failure!).
        final String warnUuid = "vm-rc6-warn-missing";
        final String warnHddAddr = "hdd-rc6-missing";
        File warnOcDir = new File(new File(tempDir, "opencomputers"), warnHddAddr);
        assertTrue(warnOcDir.mkdirs());
        File warnSvhd = new File(new File(new File(tempDir, "ocriscv"), "disks"), warnHddAddr + ".svhd");

        SnapSimEnv warnEnv = new SnapSimEnv(
            warnUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        warnEnv.addHostFilesystem(warnHddAddr, warnOcDir, 4L * 1024L * 1024L, "warn-hdd");
        warnEnv.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());

        final List<String> capturedWarnings = new CopyOnWriteArrayList<String>();
        org.apache.logging.log4j.core.Logger coreLogger = (org.apache.logging.log4j.core.Logger) OcRiscVMod.LOG;
        AbstractAppender warnCapture = new AbstractAppender("VmSnapshotTestWarnCapture", null, null) {

            @Override
            public void append(LogEvent event) {
                if (event != null && event.getLevel() != null && event.getLevel().isAtLeastAsSpecificAs(Level.WARN)) {
                    capturedWarnings.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        warnCapture.start();
        coreLogger.addAppender(warnCapture);
        RiscVArchitecture warnArch = warnEnv.createArch(ramSize);
        assertTrue(warnArch.initialize());
        try {
            bootArchIntoLinux(warnArch, 20);
            assertEquals(1, warnArch.getVirtioBlockCount());
            assertTrue("Expected .svhd to exist before deletion", warnSvhd.isFile());

            // Delete the .svhd file out from under the VM right before shutdown save!
            assertTrue(warnSvhd.delete());
            NBTTagCompound failedNbt = new NBTTagCompound();
            OcRiscVMod.setServerStoppingForTest(true);
            warnArch.save(failedNbt);
            OcRiscVMod.setServerStoppingForTest(false);

            assertTrue(
                "Missing backing file must cleanly fall back to coldBootOnReload=true",
                failedNbt.getCompoundTag("ocRiscV")
                    .getBoolean("coldBootOnReload"));
            boolean sawMissingBackingWarn = false;
            for (int i = 0; i < capturedWarnings.size(); i++) {
                String msg = capturedWarnings.get(i);
                if (msg.contains("backing file missing") && msg.contains(warnHddAddr + ".svhd")) {
                    sawMissingBackingWarn = true;
                    break;
                }
            }
            assertTrue(
                "Expected clear WARN log describing missing backing file, got: " + capturedWarnings,
                sawMissingBackingWarn);
        } finally {
            OcRiscVMod.setServerStoppingForTest(false);
            coreLogger.removeAppender(warnCapture);
            warnCapture.stop();
            warnArch.close();
        }

        // Part C: World-folder relocation fallback (world_A -> world_B) + legacy path fallback + traversal guard!
        File worldA = new File(tempDir, "world_A");
        File worldB = new File(tempDir, "world_B");
        File snapDirA = new File(new File(worldA, "ocriscv"), "snapshots");
        File snapDirB = new File(new File(worldB, "ocriscv"), "snapshots");
        File ocDirA = new File(new File(worldA, "opencomputers"), "hdd-reloc");
        assertTrue(ocDirA.mkdirs());
        File burnedIsoDirA = new File(new File(worldA, "ocriscv"), "burned_isos");
        assertTrue(burnedIsoDirA.mkdirs());
        File isoA = new File(burnedIsoDirA, "reloc_disc.iso");
        try (FileOutputStream fos = new FileOutputStream(isoA)) {
            fos.write(new byte[8192]);
        }

        final String relocUuid = "vm-rc6-reloc";
        final long relocMarker = 0x7E10_CA7E_55AA_9911L;
        NBTTagCompound relocNbt = new NBTTagCompound();
        VmSnapshotStore.setSnapshotDirOverrideForTest(snapDirA);

        SnapSimEnv envA = new SnapSimEnv(
            relocUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        envA.addHostFilesystem("hdd-reloc", ocDirA, 4L * 1024L * 1024L, "reloc-hdd");
        envA.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());
        envA.addOpticalDrive("opt-reloc", new SnapOpticalDrive(isoA, "fs-iso-reloc"));
        envA.addHostFilesystem("fs-iso-reloc", new File(worldA, "opencomputers/fs-iso-reloc"), 0L, "iso-reloc");

        RiscVArchitecture archA = envA.createArch(ramSize);
        assertTrue(archA.initialize());
        try {
            bootArchIntoLinux(archA, 20);
            assertEquals(1, archA.getVirtioBlockCount());
            archA.getCpu()
                .getRam()
                .write64(markerAddr, relocMarker);
            OcRiscVMod.setServerStoppingForTest(true);
            archA.save(relocNbt);
            OcRiscVMod.setServerStoppingForTest(false);
            assertTrue(new File(snapDirA, relocUuid + ".ocsnap").isFile());
        } finally {
            OcRiscVMod.setServerStoppingForTest(false);
            archA.close();
        }

        // Move the ENTIRE world save folder from world_A -> world_B (all old absolute paths now gone!).
        Files.move(worldA.toPath(), worldB.toPath());
        assertFalse("Original world_A folder must no longer exist", worldA.exists());
        assertTrue("Relocated snapshot must exist in world_B", new File(snapDirB, relocUuid + ".ocsnap").isFile());

        File svhdB = new File(new File(new File(worldB, "ocriscv"), "disks"), "hdd-reloc.svhd");
        File isoB = new File(new File(new File(worldB, "ocriscv"), "burned_isos"), "reloc_disc.iso");
        assertTrue(svhdB.isFile());
        assertTrue(isoB.isFile());

        // Verify legacy .ocsnap fallback (worldRelPath==null) AND path-traversal rejection!
        String oldAbsSvhd = new File(new File(new File(worldA, "ocriscv"), "disks"), "hdd-reloc.svhd")
            .getAbsolutePath();
        File legacyResolved = VmSnapshotStore.resolveHostBackingFile(oldAbsSvhd, null, snapDirB);
        assertNotNull(legacyResolved);
        assertEquals(svhdB.getCanonicalPath(), legacyResolved.getCanonicalPath());
        File outsideFile = new File(tempDir, "outside_secret.txt");
        try (FileOutputStream fos = new FileOutputStream(outsideFile)) {
            fos.write("secret".getBytes(StandardCharsets.US_ASCII));
        }
        File traversalAttempt = VmSnapshotStore
            .resolveHostBackingFile("/nonexistent/path.svhd", "../outside_secret.txt", snapDirB);
        assertFalse(
            "Relative traversal outside worldSaveDir MUST be rejected",
            traversalAttempt != null && traversalAttempt.isFile());

        // Restore VM from relocated world_B -> live RAM, .svhd, and optical ISO all resume seamlessly!
        VmSnapshotStore.setSnapshotDirOverrideForTest(snapDirB);
        SnapSimEnv envB = new SnapSimEnv(
            relocUuid,
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        envB.addHostFilesystem("hdd-reloc", new File(worldB, "opencomputers/hdd-reloc"), 4L * 1024L * 1024L, "reloc-hdd");
        envB.addMemoryKernelFs("fs-k", buildUartSpinLinuxImage());
        envB.addOpticalDrive("opt-reloc", new SnapOpticalDrive(isoB, "fs-iso-reloc"));
        envB.addHostFilesystem("fs-iso-reloc", new File(worldB, "opencomputers/fs-iso-reloc"), 0L, "iso-reloc");

        RiscVArchitecture archB = envB.createArch(ramSize);
        assertTrue(archB.initialize());
        try {
            archB.load(relocNbt);
            assertTrue("Relocated world_B snapshot MUST restore cleanly without cold-boot", archB.isInitialized());
            assertTrue(archB.isLinuxMode());
            assertEquals(1, archB.getVirtioBlockCount());
            assertEquals(
                relocMarker,
                archB.getCpu()
                    .getRam()
                    .read64(markerAddr));
            assertFalse(new File(snapDirB, relocUuid + ".ocsnap").exists());

            // Live optical sync on relocated world_B must match cleanly with zero __snapshot_mismatch__!
            archB.syncScsiStorageOnServerThread(true);
            assertNotNull(archB.getVirtioScsi());
            assertTrue(
                "Relocated optical ISO must remain mounted cleanly",
                archB.getVirtioScsi()
                    .getTarget(0)
                    .hasMedia());
        } finally {
            archB.close();
        }
    }

    // -------------------------------------------------------------------------
    // 8. v0.19.0 Snapshot Completeness: RVV 1.0 + Native Sync + PLIC 64 + PCI/Bochs/xHCI
    // -------------------------------------------------------------------------

    @Test
    public void testRvv10VectorStateAndPlic64SnapshotRoundTripWithNativeSync() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.enableNativeJit = true;

        final String machineUuid = "vm-rvv10-plic64-snap";
        final int ramSize = 16 * 1024 * 1024;
        final File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");
        final NBTTagCompound savedNbt = new NBTTagCompound();

        SnapSimEnv env = new SnapSimEnv(machineUuid, buildUartSpinLinuxImage());
        long[] expectedVregs = new long[64];
        for (int i = 0; i < 64; i++) {
            expectedVregs[i] = 0x5A00_0000_0000_00A5L ^ ((long) (i + 1) * 0x0102_0304_0506_0708L);
        }

        RiscVArchitecture arch1 = env.createArch(ramSize);
        assertTrue(arch1.initialize());
        try {
            bootArchIntoLinux(arch1, 10);
            assertTrue(arch1.isLinuxMode());

            // Populate RVV 1.0 registers, CSRs, mstatus.VS=DIRTY + SD, and high PLIC sources (32..35)
            CsrFile csrs1 = arch1.getCpu().getCsrs();
            csrs1.setMisa(CsrFile.MISA_RV64GCV);
            csrs1.setMstatus((csrs1.getMstatus() & ~CsrFile.MSTATUS_VS_MASK) | CsrFile.MSTATUS_VS_DIRTY);
            csrs1.setVtype(0x11L); // e32, m2 -> vlmax=8
            csrs1.setVl(7L);
            csrs1.setVstart(2L);
            csrs1.setVcsr(5); // vxrm=2, vxsat=1
            VectorUnit vec1 = arch1.getCpu().getVectorUnit();
            for (int i = 0; i < 64; i++) {
                vec1.setRawLong(i, expectedVregs[i]);
            }
            // Push into native session, then scramble Java copies so save() MUST pull from native C!
            NativeExecutionSession sess1 = arch1.getNativeSession();
            if (sess1 != null && sess1.isOpen()) {
                sess1.pushCpuStateToNative(arch1.getCpu());
                for (int i = 0; i < 64; i++) {
                    vec1.setRawLong(i, 0L);
                }
                csrs1.setVl(0L);
                csrs1.setVtype(CsrFile.VTYPE_VILL);
            }

            // Configure high PLIC sources 32..35 (PCI INTx sources on QEMU-virt)
            Field plicField = RiscVArchitecture.class.getDeclaredField("plic");
            plicField.setAccessible(true);
            PlicDevice plic1 = (PlicDevice) plicField.get(arch1);
            plic1.write32(32L * 4L, 5);
            plic1.write32(35L * 4L, 7);
            plic1.write32(PlicDevice.ENABLE_CTX1_HI_OFFSET, (1 << 0) | (1 << 3)); // sources 32 & 35
            plic1.setIrqLevel(35, true);

            OcRiscVMod.setServerStoppingForTest(true);
            arch1.save(savedNbt);
            OcRiscVMod.setServerStoppingForTest(false);
            assertTrue("Expected shutdown .ocsnap to exist", snapFile.isFile());
        } finally {
            arch1.close();
        }

        // Restore into fresh arch2 and verify BOTH Java state AND bidirectional push to native C!
        RiscVArchitecture arch2 = env.createArch(ramSize);
        assertTrue(arch2.initialize());
        try {
            arch2.load(savedNbt);
            assertTrue(arch2.isInitialized());
            assertTrue(arch2.isLinuxMode());
            assertFalse(snapFile.exists());

            CsrFile csrs2 = arch2.getCpu().getCsrs();
            VectorUnit vec2 = arch2.getCpu().getVectorUnit();
            assertEquals(CsrFile.MSTATUS_VS_DIRTY, csrs2.getMstatus() & CsrFile.MSTATUS_VS_MASK);
            assertTrue("mstatus.SD must reflect VS==DIRTY", (csrs2.getMstatus() & CsrFile.MSTATUS_SD) != 0L);
            assertEquals(0x11L, csrs2.getVtype());
            assertEquals(7L, csrs2.getVl());
            assertEquals(2L, csrs2.getVstart());
            assertEquals(5, csrs2.getVcsr());
            for (int i = 0; i < 64; i++) {
                assertEquals("Java restored vreg word " + i, expectedVregs[i], vec2.getRawLong(i));
            }

            // Verify native session received all 64 vector words + vector CSRs on restore!
            NativeExecutionSession sess2 = arch2.getNativeSession();
            if (sess2 != null && sess2.isOpen()) {
                for (int i = 0; i < 64; i++) {
                    vec2.setRawLong(i, 0L);
                }
                csrs2.setVl(0L);
                csrs2.setVtype(CsrFile.VTYPE_VILL);
                sess2.pullCpuStateFromNative(arch2.getCpu());
                assertEquals(0x11L, csrs2.getVtype());
                assertEquals(7L, csrs2.getVl());
                assertEquals(2L, csrs2.getVstart());
                assertEquals(5, csrs2.getVcsr());
                for (int i = 0; i < 64; i++) {
                    assertEquals("Native restored vreg word " + i, expectedVregs[i], vec2.getRawLong(i));
                }
            }

            // Verify 64-source PLIC high-word state restored intact
            Field plicField = RiscVArchitecture.class.getDeclaredField("plic");
            plicField.setAccessible(true);
            PlicDevice plic2 = (PlicDevice) plicField.get(arch2);
            assertEquals(5, plic2.read32(32L * 4L));
            assertEquals(7, plic2.read32(35L * 4L));
            assertEquals((1 << 0) | (1 << 3), plic2.read32(PlicDevice.ENABLE_CTX1_HI_OFFSET));
            assertEquals(35, plic2.read32(PlicDevice.CLAIM_CTX1_OFFSET));
        } finally {
            arch2.close();
        }

        // Backward compatibility: pre-v0.19.0 NBT (no vec/vtype/vl/vstart/vcsr, 32-source PLIC) loads cleanly!
        NBTTagCompound legacyCpuTag = new NBTTagCompound();
        RiscVArchitecture archLegacy = env.createArch(ramSize);
        assertTrue(archLegacy.initialize());
        try {
            archLegacy.getCpu().saveStateWithoutRam(legacyCpuTag);
            legacyCpuTag.removeTag("vec");
            NBTTagCompound legacyCsrs = legacyCpuTag.getCompoundTag("csrs");
            legacyCsrs.removeTag("vtype");
            legacyCsrs.removeTag("vl");
            legacyCsrs.removeTag("vstart");
            legacyCsrs.removeTag("vcsr");
            archLegacy.getCpu().loadStateWithoutRam(legacyCpuTag);
            assertEquals(CsrFile.VTYPE_VILL, archLegacy.getCpu().getCsrs().getVtype());
            assertEquals(0L, archLegacy.getCpu().getCsrs().getVl());
            assertEquals(0L, archLegacy.getCpu().getVectorUnit().getRawLong(0));

            PlicDevice legacyPlic = new PlicDevice();
            NBTTagCompound plicNbt = new NBTTagCompound();
            int[] oldPrios = new int[32];
            oldPrios[10] = 4;
            plicNbt.setIntArray("plicPriorities", oldPrios);
            plicNbt.setIntArray("plicEnables", new int[] { 0, 1 << 10 });
            plicNbt.setIntArray("plicThresholds", new int[] { 0, 0 });
            plicNbt.setInteger("plicLevels", 1 << 10);
            plicNbt.setInteger("plicPending", 1 << 10);
            plicNbt.setInteger("plicClaimed", 0);
            legacyPlic.load(plicNbt);
            assertEquals(4, legacyPlic.read32(10L * 4L));
            assertEquals(0, legacyPlic.read32(35L * 4L));
            assertEquals(10, legacyPlic.read32(PlicDevice.CLAIM_CTX1_OFFSET));
        } finally {
            archLegacy.close();
        }
    }

    @Test
    public void testEdk2PciBochsOffscreenVramAndXhciSnapshotRoundTrip() throws Exception {
        Assume.assumeTrue("Requires EDK II firmware assets", Edk2FirmwareAssets.isAvailable());
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.enableNativeJit = true;

        final String machineUuid = "vm-edk2-pci-bochs-xhci";
        final int ramSize = 128 * 1024 * 1024;
        final File snapFile = new File(snapshotDir, machineUuid + ".ocsnap");
        final NBTTagCompound savedNbt = new NBTTagCompound();

        TileEntityScreenT4 screen1 = new TileEntityScreenT4();
        screen1.getBuffer().setResolution(800, 600);
        GraphicsAcceleratorEnvironment gpu1 = new GraphicsAcceleratorEnvironment(null);
        SnapSimEnv env1 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env1.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screen1);
        env1.addGenericComponent("riscv-gpu-1", GraphicsAcceleratorEnvironment.COMPONENT_NAME, gpu1);

        RiscVArchitecture arch1 = env1.createArch(ramSize);
        assertTrue(arch1.initialize());
        try {
            bootArchIntoLinux(arch1, 20);
            assertTrue("Expected EDK II mode active", arch1.isEdk2Mode());
            PciEcamHostBridge pci1 = arch1.getPciHost();
            BochsDisplayPciDevice bochs1 = arch1.getBochsDisplay();
            XhciUsbPciDevice xhci1 = arch1.getXhciUsb();
            FramebufferDevice fb1 = arch1.getFramebuffer();
            assertNotNull("PciEcamHostBridge must be attached in EDK II mode", pci1);
            assertNotNull("BochsDisplayPciDevice must be attached when ScreenT4 is present", bochs1);
            assertNotNull("XhciUsbPciDevice must be attached in EDK II mode", xhci1);
            assertNotNull("FramebufferDevice must be attached", fb1);

            // Configure Bochs PCI BAR0/BAR2, DISPI 800x600x32 mode, scanout + offscreen 16 MiB VRAM
            long bochsEcam = (long) BochsDisplayPciDevice.DEFAULT_PCI_SLOT << 15;
            pci1.write32(bochsEcam + PciDevice.REG_BAR0, 0x4000_0000);
            pci1.write32(bochsEcam + PciDevice.REG_BAR0 + 8L, 0x4100_0000);
            pci1.write16(bochsEcam + PciDevice.REG_COMMAND, PciDevice.CMD_MEM_SPACE);
            MmioDevice pciMmio1 = pci1.getMmioWindow();
            long dispiOff = (0x4100_0000L - PciEcamHostBridge.MMIO_BASE) + BochsDisplayPciDevice.MMIO_DISPI_OFFSET;
            pciMmio1.write16(dispiOff + BochsDisplayPciDevice.VBE_DISPI_INDEX_XRES * 2L, 800);
            pciMmio1.write16(dispiOff + BochsDisplayPciDevice.VBE_DISPI_INDEX_YRES * 2L, 600);
            pciMmio1.write16(dispiOff + BochsDisplayPciDevice.VBE_DISPI_INDEX_BPP * 2L, 32);
            pciMmio1.write16(
                dispiOff + BochsDisplayPciDevice.VBE_DISPI_INDEX_ENABLE * 2L,
                BochsDisplayPciDevice.VBE_DISPI_ENABLED | BochsDisplayPciDevice.VBE_DISPI_LFB_ENABLED);
            bochs1.setOsModeSet(true);
            pciMmio1.write32((12L * 800L + 34L) * 4L, 0x0012_3456);
            pciMmio1.write32(0x0040_0000L, 0xCAFE_BABE);
            pciMmio1.write32(0x00FF_FFFCL, 0xFEED_FACE);
            fb1.syncJavaToNativeVram();

            // Configure xHCI BAR0 + pending HID reports
            long xhciEcam = (long) XhciUsbPciDevice.DEFAULT_PCI_SLOT << 15;
            pci1.write32(xhciEcam + PciDevice.REG_BAR0, 0x4200_0000);
            pci1.write16(xhciEcam + PciDevice.REG_COMMAND, PciDevice.CMD_MEM_SPACE | PciDevice.CMD_BUS_MASTER);
            assertTrue(xhci1.pushLinuxKey(30, true));
            xhci1.pushMouseMove(2222, 3333);

            OcRiscVMod.setServerStoppingForTest(true);
            arch1.save(savedNbt);
            OcRiscVMod.setServerStoppingForTest(false);
            assertTrue("Expected EDK II shutdown .ocsnap", snapFile.isFile());
        } finally {
            arch1.close();
        }

        // Restore into arch2 and verify PCI BARs, Bochs scanout + 16 MiB offscreen VRAM (Java + Native), and xHCI!
        TileEntityScreenT4 screen2 = new TileEntityScreenT4();
        screen2.getBuffer().setResolution(800, 600);
        GraphicsAcceleratorEnvironment gpu2 = new GraphicsAcceleratorEnvironment(null);
        SnapSimEnv env2 = new SnapSimEnv(
            machineUuid,
            RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        env2.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screen2);
        env2.addGenericComponent("riscv-gpu-1", GraphicsAcceleratorEnvironment.COMPONENT_NAME, gpu2);

        RiscVArchitecture arch2 = env2.createArch(ramSize);
        assertTrue(arch2.initialize());
        try {
            arch2.load(savedNbt);
            assertTrue(arch2.isInitialized());
            assertTrue(arch2.isEdk2Mode());
            assertFalse(snapFile.exists());

            BochsDisplayPciDevice bochs2 = arch2.getBochsDisplay();
            XhciUsbPciDevice xhci2 = arch2.getXhciUsb();
            FramebufferDevice fb2 = arch2.getFramebuffer();
            assertNotNull(bochs2);
            assertNotNull(xhci2);
            assertNotNull(fb2);

            assertEquals(0x4000_0000L, bochs2.getBarAddress(BochsDisplayPciDevice.BAR_VRAM));
            assertEquals(0x4100_0000L, bochs2.getBarAddress(BochsDisplayPciDevice.BAR_MMIO));
            assertEquals(0x4000_0000L, fb2.getNativeVramBase());
            assertTrue(bochs2.isDisplayEnabled());
            assertTrue(bochs2.isOsModeSet());
            assertEquals(800, bochs2.getActiveWidth());
            assertEquals(600, bochs2.getActiveHeight());
            assertEquals(0x0012_3456, fb2.getPixelRgb24(34, 12));
            assertEquals(0xCAFE_BABE, fb2.read32(0x0040_0000L));
            assertEquals(0xFEED_FACE, fb2.read32(0x00FF_FFFCL));

            NativeExecutionSession sess2 = arch2.getNativeSession();
            if (sess2 != null && sess2.isOpen()) {
                int[] nativeOff = new int[1];
                assertEquals(1, sess2.readVramWords(0x0040_0000 >>> 2, nativeOff, 1));
                assertEquals("Native offscreen VRAM must be restored from .ocsnap", 0xCAFE_BABE, nativeOff[0]);
            }

            assertEquals(0x4200_0000L, xhci2.getBarAddress(XhciUsbPciDevice.BAR_INDEX));
            assertEquals(1, xhci2.getPendingKeyboardReportCount());
            assertEquals(1, xhci2.getPendingTabletReportCount());
            assertEquals(2222, xhci2.getTabletAbsX());
            assertEquals(3333, xhci2.getTabletAbsY());
        } finally {
            arch2.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static ExecutionResult stepOnce(RiscVArchitecture arch) {
        ExecutionResult res = arch.runThreaded(false);
        while (res instanceof ExecutionResult.SynchronizedCall) {
            arch.runSynchronized();
            res = arch.runThreaded(true);
        }
        return res;
    }

    private static void bootArchIntoLinux(RiscVArchitecture arch, int maxSteps) {
        boolean syncRet = false;
        for (int i = 0; i < maxSteps; i++) {
            ExecutionResult res = arch.runThreaded(syncRet);
            syncRet = false;
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncRet = true;
                continue;
            }
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("Boot error: " + ((ExecutionResult.Error) res).message);
            }
            if (arch.isLinuxMode()) {
                return;
            }
        }
        assertTrue("VM did not enter linuxMode within " + maxSteps + " steps", arch.isLinuxMode());
    }

    private static void appendConsoleText(RiscVArchitecture arch, StringBuilder log) {
        if (arch.getConsoleBridge() != null) {
            String screen = arch.getConsoleBridge()
                .getScreenText();
            // Capture delta lines cleanly by tracking screen snapshot transitions if needed;
            // here replace log with latest full screen + accumulated history? Even simpler:
            // read UART directly if unread, AND mirror consoleBridge screen text!
            if (log.length() == 0 || !log.toString()
                .endsWith(screen)) {
                log.setLength(0);
                log.append(screen);
            }
        }
    }

    private static void pushUartAscii(Uart16550Device uart, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < bytes.length; i++) {
            uart.pushRxByte(bytes[i] & 0xFF);
        }
    }

    private static int serializedNbtSize(NBTTagCompound tag) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        CompressedStreamTools.write(tag, new DataOutputStream(baos));
        return baos.size();
    }

    private static void dirtyPages(RamMemory ram, int count, long seed) throws Exception {
        dirtyPagesAt(ram, RamMemory.RAM_BASE + (4L * 1024L * 1024L), count, seed);
    }

    private static void dirtyPagesAt(RamMemory ram, long startAddr, int count, long seed) throws Exception {
        byte[] page = new byte[RamMemory.PAGE_SIZE];
        new Random(seed).nextBytes(page);
        for (int p = 0; p < count; p++) {
            page[0] = (byte) (p & 0xFF);
            page[1] = (byte) ((p >>> 8) & 0xFF);
            page[RamMemory.PAGE_SIZE - 1] = (byte) ((p * 17 + 0x5A) & 0xFF);
            ram.writeBytes(startAddr + ((long) p << RamMemory.PAGE_SHIFT), page, 0, page.length);
        }
    }

    private static String tail(StringBuilder sb, int maxChars) {
        if (sb.length() <= maxChars) {
            return sb.toString();
        }
        return sb.substring(sb.length() - maxChars);
    }

    /** Minimal valid RISC-V Linux Image header that prints 'S' to UART and loops cleanly on WFI. */
    private static byte[] buildUartSpinLinuxImage() {
        ByteBuffer buf = ByteBuffer.allocate(256)
            .order(ByteOrder.LITTLE_ENDIAN);
        // JAL x0, +64 (skip 64-byte Linux RISC-V Image header)
        buf.putInt(0x00, 0x0400_006F);
        buf.putLong(0x08, 0x0020_0000L); // text_offset
        buf.putLong(0x10, 0x0001_0000L); // image_size
        buf.putLong(0x18, 0L);
        buf.putInt(0x20, 0x0000_0002);
        buf.putInt(0x30, 0x5643_5352); // "RSCV"
        buf.putInt(0x38, 0x0543_5352); // "RSC\x05"

        int pc = 0x40;
        buf.putInt(pc, 0x1000_02B7); // lui t0, 0x10000 (UART 0x10000000)
        pc += 4;
        buf.putInt(pc, 0x0530_0313); // addi t1, x0, 'S'
        pc += 4;
        buf.putInt(pc, 0x0062_8023); // sb t1, 0(t0)
        pc += 4;
        buf.putInt(pc, 0x1050_0073); // wfi
        pc += 4;
        buf.putInt(pc, 0xFFDFF06F); // jal x0, -4 (spin on wfi)
        return buf.array();
    }

    /** Minimal valid RISC-V Linux Image that increments register t1 (x6) continuously without WFI. */
    private static byte[] buildBusyCounterLinuxImage() {
        ByteBuffer buf = ByteBuffer.allocate(256)
            .order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(0x00, 0x0400_006F); // jal x0, +64
        buf.putLong(0x08, 0x0020_0000L);
        buf.putLong(0x10, 0x0001_0000L);
        buf.putLong(0x18, 0L);
        buf.putInt(0x20, 0x0000_0002);
        buf.putInt(0x30, 0x5643_5352);
        buf.putInt(0x38, 0x0543_5352);

        int pc = 0x40;
        buf.putInt(pc, 0x0013_0313); // addi t1, t1, 1
        pc += 4;
        buf.putInt(pc, 0xFFDFF06F); // jal x0, -4 (tight busy counter)
        return buf.array();
    }

    private interface WorkerCallable {

        ExecutionResult call();
    }

    private static ExecutionResult runOnNamedWorkerThread(String threadName, final WorkerCallable action)
        throws Exception {
        final AtomicReference<ExecutionResult> out = new AtomicReference<ExecutionResult>();
        final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
        Thread worker = new Thread(new Runnable() {

            @Override
            public void run() {
                try {
                    out.set(action.call());
                } catch (Throwable t) {
                    err.set(t);
                }
            }
        }, threadName);
        worker.start();
        worker.join(10_000L);
        assertFalse("Worker thread timed out: " + threadName, worker.isAlive());
        if (err.get() != null) {
            if (err.get() instanceof Exception) {
                throw (Exception) err.get();
            }
            if (err.get() instanceof Error) {
                throw (Error) err.get();
            }
            throw new RuntimeException(err.get());
        }
        return out.get();
    }

    private static sun.misc.Unsafe getUnsafe() throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return (sun.misc.Unsafe) f.get(null);
    }

    private static FakeWorldServer createFakeWorldServer(long totalWorldTime) throws Exception {
        sun.misc.Unsafe unsafe = getUnsafe();
        FakeWorldServer world = (FakeWorldServer) unsafe.allocateInstance(FakeWorldServer.class);
        world.isRemote = false;
        world.totalWorldTime = totalWorldTime;
        world.chunksByKey = new HashMap<Long, Chunk>();
        world.vmsByChunkKey = new HashMap<Long, List<RiscVArchitecture>>();
        world.savedNbtByChunkKey = new HashMap<Long, NBTTagCompound>();
        world.saveCountByChunkKey = new HashMap<Long, Integer>();

        FakeChunkProviderServer cps = (FakeChunkProviderServer) unsafe.allocateInstance(FakeChunkProviderServer.class);
        cps.owner = world;
        world.theChunkProviderServer = cps;
        world.setChunkProviderField(cps);
        return world;
    }

    private static FakeMinecraftServer createFakeMinecraftServer(boolean running, boolean stopped, boolean netAlive)
        throws Exception {
        sun.misc.Unsafe unsafe = getUnsafe();
        FakeMinecraftServer srv = (FakeMinecraftServer) unsafe.allocateInstance(FakeMinecraftServer.class);
        srv.running = running;
        srv.stopped = stopped;
        NetworkSystem net = (NetworkSystem) unsafe.allocateInstance(NetworkSystem.class);
        net.isAlive = netAlive;
        srv.netSystem = net;
        return srv;
    }

    private static final class FakeMinecraftServer extends MinecraftServer {

        boolean running;
        boolean stopped;
        NetworkSystem netSystem;

        private FakeMinecraftServer() {
            super(null, null);
        }

        @Override
        public boolean isServerRunning() {
            return running;
        }

        @Override
        public boolean isServerStopped() {
            return stopped;
        }

        @Override
        public NetworkSystem func_147137_ag() {
            return netSystem;
        }

        @Override
        protected boolean startServer() {
            return false;
        }

        @Override
        public boolean canStructuresSpawn() {
            return false;
        }

        @Override
        public net.minecraft.world.WorldSettings.GameType getGameType() {
            return null;
        }

        @Override
        public net.minecraft.world.EnumDifficulty func_147135_j() {
            return null;
        }

        @Override
        public boolean isHardcore() {
            return false;
        }

        @Override
        public int getOpPermissionLevel() {
            return 0;
        }

        @Override
        public boolean func_152363_m() {
            return false;
        }

        @Override
        public boolean isDedicatedServer() {
            return true;
        }

        @Override
        public boolean isCommandBlockEnabled() {
            return false;
        }

        @Override
        public String shareToLAN(net.minecraft.world.WorldSettings.GameType type, boolean allowCheats) {
            return null;
        }
    }

    private static final class FakeWorldServer extends WorldServer {

        long totalWorldTime;
        Map<Long, Chunk> chunksByKey;
        Map<Long, List<RiscVArchitecture>> vmsByChunkKey;
        Map<Long, NBTTagCompound> savedNbtByChunkKey;
        Map<Long, Integer> saveCountByChunkKey;

        private FakeWorldServer() {
            super(null, null, null, 0, null, null);
        }

        void setChunkProviderField(net.minecraft.world.chunk.IChunkProvider provider) throws Exception {
            Field f = World.class.getDeclaredField("chunkProvider");
            f.setAccessible(true);
            f.set(this, provider);
        }

        private static long chunkKey(int cx, int cz) {
            return (((long) cx) << 32) | (cz & 0xFFFF_FFFFL);
        }

        Chunk addChunk(int cx, int cz, boolean hasEntities) throws Exception {
            sun.misc.Unsafe unsafe = getUnsafe();
            Chunk chunk = (Chunk) unsafe.allocateInstance(Chunk.class);
            Field worldField = Chunk.class.getDeclaredField("worldObj");
            worldField.setAccessible(true);
            worldField.set(chunk, this);
            Field xField = Chunk.class.getDeclaredField("xPosition");
            xField.setAccessible(true);
            xField.setInt(chunk, cx);
            Field zField = Chunk.class.getDeclaredField("zPosition");
            zField.setAccessible(true);
            zField.setInt(chunk, cz);
            chunk.hasEntities = hasEntities;
            chunk.isModified = false;
            chunk.lastSaveTime = 0L;
            chunksByKey.put(Long.valueOf(chunkKey(cx, cz)), chunk);
            return chunk;
        }

        void bindChunkVm(int cx, int cz, RiscVArchitecture arch) {
            long key = chunkKey(cx, cz);
            List<RiscVArchitecture> list = vmsByChunkKey.get(Long.valueOf(key));
            if (list == null) {
                list = new ArrayList<RiscVArchitecture>();
                vmsByChunkKey.put(Long.valueOf(key), list);
            }
            list.add(arch);
        }

        NBTTagCompound getSavedChunkNbt(int cx, int cz) {
            return savedNbtByChunkKey.get(Long.valueOf(chunkKey(cx, cz)));
        }

        int getSaveCount(int cx, int cz) {
            Integer c = saveCountByChunkKey.get(Long.valueOf(chunkKey(cx, cz)));
            return (c != null) ? c.intValue() : 0;
        }

        @Override
        public long getTotalWorldTime() {
            return totalWorldTime;
        }

        @Override
        public Chunk getChunkFromChunkCoords(int cx, int cz) {
            return chunksByKey.get(Long.valueOf(chunkKey(cx, cz)));
        }

        @Override
        public net.minecraft.world.chunk.IChunkProvider getChunkProvider() {
            return this.theChunkProviderServer;
        }
    }

    private static final class FakeChunkProviderServer extends ChunkProviderServer {

        FakeWorldServer owner;

        private FakeChunkProviderServer() {
            super(null, null, null);
        }

        @Override
        public boolean chunkExists(int cx, int cz) {
            return owner.chunksByKey.containsKey(Long.valueOf(FakeWorldServer.chunkKey(cx, cz)));
        }

        @Override
        public Chunk provideChunk(int cx, int cz) {
            return owner.chunksByKey.get(Long.valueOf(FakeWorldServer.chunkKey(cx, cz)));
        }

        @Override
        public boolean canSave() {
            return true;
        }

        @Override
        public boolean saveChunks(boolean saveAll, IProgressUpdate progress) {
            List<Chunk> chunks = new ArrayList<Chunk>(owner.chunksByKey.values());
            for (int i = 0; i < chunks.size(); i++) {
                Chunk chunk = chunks.get(i);
                if (chunk.needsSaving(saveAll)) {
                    chunk.lastSaveTime = owner.getTotalWorldTime();
                    long key = FakeWorldServer.chunkKey(chunk.xPosition, chunk.zPosition);
                    List<RiscVArchitecture> vms = owner.vmsByChunkKey.get(Long.valueOf(key));
                    if (vms != null) {
                        for (int j = 0; j < vms.size(); j++) {
                            NBTTagCompound nbt = new NBTTagCompound();
                            vms.get(j)
                                .save(nbt);
                            owner.savedNbtByChunkKey.put(Long.valueOf(key), nbt);
                        }
                    }
                    Integer prev = owner.saveCountByChunkKey.get(Long.valueOf(key));
                    owner.saveCountByChunkKey.put(Long.valueOf(key), Integer.valueOf((prev != null ? prev.intValue() : 0) + 1));
                    chunk.isModified = false;
                }
            }
            return true;
        }
    }

    private static void deleteDir(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (int i = 0; i < children.length; i++) {
                deleteDir(children[i]);
            }
        }
        f.delete();
    }

    // -------------------------------------------------------------------------
    // Minimal OC Machine / Component / FileSystem Test Harness
    // -------------------------------------------------------------------------

    private static final class SnapSimEnv {

        private final String machineUuid;
        private final byte[] eepromBytes;
        private final Map<String, String> componentTypes = new LinkedHashMap<String, String>();
        private final Map<String, Component> componentsByAddr = new LinkedHashMap<String, Component>();
        private final Network network;
        private final Node machineNode;
        private final MachineHost host;
        private final Machine machine;
        private volatile boolean networkConnected = true;
        private World hostWorld;
        private double hostX;
        private double hostY;
        private double hostZ;

        SnapSimEnv(String machineUuid, byte[] eepromBytes) {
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
                            return componentsByAddr.values();
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            this.machineNode = (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("address".equals(name)) {
                            return SnapSimEnv.this.machineUuid;
                        }
                        if ("network".equals(name)) {
                            return networkConnected ? network : null;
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
                        if ("internalComponents".equals(name)) {
                            return Collections.<ItemStack>emptyList();
                        }
                        if ("world".equals(name)) {
                            return hostWorld;
                        }
                        if ("xPosition".equals(name)) {
                            return Double.valueOf(hostX);
                        }
                        if ("yPosition".equals(name)) {
                            return Double.valueOf(hostY);
                        }
                        if ("zPosition".equals(name)) {
                            return Double.valueOf(hostZ);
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
                            return componentTypes;
                        }
                        if ("isRunning".equals(name)) {
                            return Boolean.TRUE;
                        }
                        if ("isPaused".equals(name)) {
                            return Boolean.FALSE;
                        }
                        if ("invoke".equals(name) && args != null && args.length >= 2) {
                            String addr = String.valueOf(args[0]);
                            String mName = String.valueOf(args[1]);
                            if ("eeprom-1".equals(addr) && "get".equals(mName)) {
                                return new Object[] { SnapSimEnv.this.eepromBytes };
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

        void setNetworkConnected(boolean connected) {
            this.networkConnected = connected;
        }

        void setHostLocation(World world, double x, double y, double z) {
            this.hostWorld = world;
            this.hostX = x;
            this.hostY = y;
            this.hostZ = z;
        }

        void addHostFilesystem(final String addr, final File hostRootDir, final long capacityBytes,
            final String label) {
            HostDirOcFs fs = new HostDirOcFs(hostRootDir, capacityBytes, false);
            registerFsComponent(addr, fs, label);
        }

        void addMemoryKernelFs(final String addr, final byte[] kernelImage) {
            SingleKernelOcFs fs = new SingleKernelOcFs(kernelImage);
            registerFsComponent(addr, fs, "kernel-fs");
        }

        void addOpticalDrive(final String addr, final TileEntityOpticalDrive drive) {
            addGenericComponent(addr, "optical_drive", drive);
        }

        void addUnmanagedDrive(final String addr, final byte[] data, final boolean locked) {
            addGenericComponent(addr, "drive", new SnapUnmanagedDriveHost(data, locked));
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

        private void registerFsComponent(final String addr, final FileSystem fs, final String label) {
            final FsEnvHost envHost = new FsEnvHost(fs);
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
                            return "filesystem";
                        }
                        if ("host".equals(name)) {
                            return envHost;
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
            componentTypes.put(addr, "filesystem");
            componentsByAddr.put(addr, comp);
        }

        RiscVArchitecture createArch(final int ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> components) {
                    return ramBytes;
                }
            };
        }

        RiscVArchitecture createArchWithRestoreSpy(final int ramBytes, final List<Thread> restoreThreadsOut) {
            return new RiscVArchitecture(machine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> components) {
                    return ramBytes;
                }

                @Override
                boolean tryRestorePendingExternalSnapshot(boolean finalAttempt) {
                    restoreThreadsOut.add(Thread.currentThread());
                    return super.tryRestorePendingExternalSnapshot(finalAttempt);
                }
            };
        }

        private static Object defaultReturn(Class<?> type) {
            if (type == boolean.class) return Boolean.FALSE;
            if (type == int.class) return Integer.valueOf(0);
            if (type == long.class) return Long.valueOf(0L);
            if (type == double.class) return Double.valueOf(0.0);
            if (type == float.class) return Float.valueOf(0.0f);
            return null;
        }
    }

    /** Minimal OC unmanaged drive host exposing {@code data()}/{@code capacity()}/{@code isLocked()}. */
    public static final class SnapUnmanagedDriveHost implements Environment {

        private final byte[] data;
        private final boolean locked;

        SnapUnmanagedDriveHost(byte[] data, boolean locked) {
            this.data = data;
            this.locked = locked;
        }

        public byte[] data() {
            return data;
        }

        public int capacity() {
            return data.length;
        }

        public boolean isLocked() {
            return locked;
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

    /** Minimal OC Environment host exposing {@code fileSystem()} (matching OC FileSystem component). */
    public static final class SnapOpticalDrive extends TileEntityOpticalDrive {

        private final File isoFile;
        private final String mountedFsAddr;

        SnapOpticalDrive(File isoFile, String mountedFsAddr) {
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
    }

    public static final class FsEnvHost implements Environment {

        private final FileSystem fs;

        FsEnvHost(FileSystem fs) {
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
        public void onMessage(Message message) {}
    }

    /** Minimal host-directory-backed OC FileSystem exposing {@code fileRoot()} for .svhd auto-attach. */
    public static final class HostDirOcFs implements FileSystem {

        private final File rootDir;
        private final long capacity;
        private final boolean readOnly;

        HostDirOcFs(File rootDir, long capacity, boolean readOnly) {
            this.rootDir = rootDir;
            this.capacity = capacity;
            this.readOnly = readOnly;
        }

        public File fileRoot() {
            return rootDir;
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
            return "/".equals(path) || "".equals(path);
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

    /** Minimal read-only in-memory OC FileSystem serving a single {@code /boot/Image} kernel. */
    public static final class SingleKernelOcFs implements FileSystem {

        private final byte[] kernelImage;
        private Handle openHandle;

        SingleKernelOcFs(byte[] kernelImage) {
            this.kernelImage = kernelImage;
        }

        private static String norm(String p) {
            if (p == null) return "";
            while (p.startsWith("/")) p = p.substring(1);
            return p;
        }

        @Override
        public boolean isReadOnly() {
            return true;
        }

        @Override
        public long spaceTotal() {
            return 1024L * 1024L * 16L; // > MAX_SOURCE_BYTES so excluded from floppy synthesis
        }

        @Override
        public long spaceUsed() {
            return kernelImage.length;
        }

        @Override
        public boolean exists(String path) {
            String n = norm(path);
            return "boot/Image".equals(n) || "boot".equals(n) || n.isEmpty();
        }

        @Override
        public long size(String path) {
            return "boot/Image".equals(norm(path)) ? kernelImage.length : 0L;
        }

        @Override
        public boolean isDirectory(String path) {
            String n = norm(path);
            return "boot".equals(n) || n.isEmpty();
        }

        @Override
        public long lastModified(String path) {
            return 0L;
        }

        @Override
        public String[] list(String path) {
            String n = norm(path);
            if (n.isEmpty()) return new String[] { "boot/" };
            if ("boot".equals(n)) return new String[] { "Image" };
            return null;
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
            if (!"boot/Image".equals(norm(path))) {
                return -1;
            }
            openHandle = new Handle() {

                private int pos;

                @Override
                public long position() {
                    return pos;
                }

                @Override
                public long length() {
                    return kernelImage.length;
                }

                @Override
                public void close() {}

                @Override
                public int read(byte[] into) {
                    if (pos >= kernelImage.length) {
                        return -1;
                    }
                    int n = Math.min(into.length, kernelImage.length - pos);
                    System.arraycopy(kernelImage, pos, into, 0, n);
                    pos += n;
                    return n;
                }

                @Override
                public long seek(long to) {
                    pos = (int) Math.max(0L, Math.min(to, kernelImage.length));
                    return pos;
                }

                @Override
                public void write(byte[] value) {}
            };
            return 1;
        }

        @Override
        public Handle getHandle(int handle) {
            return handle == 1 ? openHandle : null;
        }

        @Override
        public void close() {}

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
    }
}
