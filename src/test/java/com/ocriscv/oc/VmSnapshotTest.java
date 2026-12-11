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
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.display.GraphicsAcceleratorEnvironment;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.optical.TileEntityOpticalDrive;
import com.ocriscv.platform.GfxAccelDevice;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioScsiDevice;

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
        // Phase 1: Boot VM with an ISO optical_drive (target 0), an EMPTY optical_drive (target 1),
        // and a hot-added external SCSI HDD (target 16), then save shutdown snapshot!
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
                "Target 0 (CDROM_ISO) must be attached",
                arch1.getVirtioScsi()
                    .getTarget(0));
            assertTrue(
                "Target 0 must have ISO media",
                arch1.getVirtioScsi()
                    .getTarget(0)
                    .hasMedia());
            assertNotNull(
                "Target 1 (EMPTY optical) must be attached",
                arch1.getVirtioScsi()
                    .getTarget(1));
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
            assertNotNull("Target 0 (CDROM_ISO) must NOT be hot-unplugged after resume", scsi2.getTarget(0));
            assertTrue(
                "Target 0 ISO media must remain mounted",
                scsi2.getTarget(0)
                    .hasMedia());
            assertNotNull("Target 1 (EMPTY optical) must NOT be hot-unplugged after resume", scsi2.getTarget(1));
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
                            return Collections.<ItemStack>emptyList();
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

        private static Object defaultReturn(Class<?> type) {
            if (type == boolean.class) return Boolean.FALSE;
            if (type == int.class) return Integer.valueOf(0);
            if (type == long.class) return Long.valueOf(0L);
            if (type == double.class) return Double.valueOf(0.0);
            if (type == float.class) return Float.valueOf(0.0f);
            return null;
        }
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
