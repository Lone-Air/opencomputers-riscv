package com.ocriscv.oc;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.gen.ChunkProviderServer;

import com.ocriscv.CommonProxy;
import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.audio.AudioHardwareMode;
import com.ocriscv.audio.AudioHostChannel;
import com.ocriscv.audio.AudioServerManager;
import com.ocriscv.audio.SoundCardEnvironment;
import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.ElfLoader;
import com.ocriscv.cpu.NativeCpuBridge;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.cpu.TrapException;
import com.ocriscv.display.GraphicsAcceleratorEnvironment;
import com.ocriscv.display.IScreenT4Host;
import com.ocriscv.display.PacketScreenT4Clipboard;
import com.ocriscv.display.PacketScreenT4Input;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4DirectSwapchain;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.firmware.UefiFirmware;
import com.ocriscv.net.NetPacketUtil;
import com.ocriscv.net.OcInternetAccessPolicy;
import com.ocriscv.net.OcModemBridge;
import com.ocriscv.net.OcVmNetEndpoint;
import com.ocriscv.net.UserModeNetStack;
import com.ocriscv.optical.DiscMediaType;
import com.ocriscv.optical.Iso9660FileSystem;
import com.ocriscv.optical.ItemOpticalDisc;
import com.ocriscv.optical.ReadOnlyFileSystem;
import com.ocriscv.optical.ServerIsoRegistry;
import com.ocriscv.optical.TileEntityOpticalBurner;
import com.ocriscv.optical.TileEntityOpticalDrive;
import com.ocriscv.platform.BochsDisplayPciDevice;
import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.DeviceTreeBuilder;
import com.ocriscv.platform.Edk2FirmwareAssets;
import com.ocriscv.platform.FramebufferDevice;
import com.ocriscv.platform.GfxAccelDevice;
import com.ocriscv.platform.GoldfishRtcDevice;
import com.ocriscv.platform.IsaSb16AudioDevice;
import com.ocriscv.platform.OcFloppyBlockBackend;
import com.ocriscv.platform.OpticalScsiMediaBackend;
import com.ocriscv.platform.PFlashCfi01Device;
import com.ocriscv.platform.PciAc97AudioDevice;
import com.ocriscv.platform.PciEcamHostBridge;
import com.ocriscv.platform.PciHdaAudioDevice;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.QemuFwCfgMmioDevice;
import com.ocriscv.platform.SbiHandler;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.SysconDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.UsbAudioDevice;
import com.ocriscv.platform.UsbMassStorageDevice;
import com.ocriscv.platform.VirtioBlockDevice;
import com.ocriscv.platform.VirtioPciBlockDevice;
import com.ocriscv.platform.VirtioConsoleDevice;
import com.ocriscv.platform.VirtioGfxChannelDevice;
import com.ocriscv.platform.VirtioGpuDevice;
import com.ocriscv.platform.VirtioInputDevice;
import com.ocriscv.platform.VirtioSoundDevice;
import com.ocriscv.platform.VirtioNetDevice;
import com.ocriscv.platform.VirtioOcBridgeDevice;
import com.ocriscv.platform.VirtioScsiDevice;
import com.ocriscv.platform.XhciUsbPciDevice;
import com.ocriscv.storage.DriverLargeHdd;
import com.ocriscv.storage.OcRaidHelper;
import com.ocriscv.storage.TileEntityDataDownloader;
import com.ocriscv.storage.UefiNvramStore;
import com.ocriscv.storage.disk.GptImageRepair;
import com.ocriscv.terminal.SmartTerminalServer;

import li.cil.oc.api.Driver;
import li.cil.oc.api.component.RackMountable;
import li.cil.oc.api.driver.Item;
import li.cil.oc.api.driver.item.Memory;
import li.cil.oc.api.driver.item.Processor;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;
import li.cil.oc.api.machine.Architecture;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.LimitReachedException;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.machine.Value;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Connector;
import li.cil.oc.api.network.ManagedEnvironment;
import li.cil.oc.api.network.Node;
import li.cil.oc.common.inventory.ComponentInventory;
import scala.Option;

/**
 * OpenComputers {@link Architecture} implementation running a pure-Java 64-bit RISC-V (RV64GC) CPU
 * supporting both the M-mode OpenComputers ECALL syscall ABI and full Supervisor-mode RISC-V Linux
 * (Sv39 MMU, RV64F/D, Host SBI v1.0, QEMU-{@code virt} MMIO devices, and VT100/ANSI GPU console).
 */
@Architecture.Name(RiscVArchitecture.ARCHITECTURE_NAME)
public class RiscVArchitecture implements Architecture, OcValueCodec.ValueHandleRegistry {

    public static final String ARCHITECTURE_NAME = "RISC-V (RV64GC)";
    public static final String LINUX_BOOT_MAGIC_STRING = "OCLINUX1";
    public static final String EDK2_BOOT_MAGIC_STRING = "OCEDK2V1";
    public static final long MIN_EDK2_RAM_BYTES = 64L * 1024L * 1024L;
    private static final long EDK2_DTB_TOP_OFFSET = 0x20_0000L;
    private static final long NVRAM_COALESCE_NANOS = 500_000_000L;

    private static final byte[] LINUX_BOOT_MAGIC = LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII);
    private static final byte[] EDK2_BOOT_MAGIC = EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII);
    private static final String NBT_ROOT = "ocRiscV";
    private static final int MAX_STRING_ARG_LEN = 64 * 1024;
    private static final int MAX_INVOKE_ARGS_LEN = 256 * 1024;
    private static final int MAX_CMDLINE_LEN = 4096;
    private static final int MAX_BOOT_CONFIG_LEN = 64 * 1024;
    private static final int MAX_MEMORY_ROOTFS_BYTES = 32 * 1024 * 1024;
    private static final int OC_READ_CHUNK_BYTES = 64 * 1024;
    /** Maximum auto-attached VirtIO-Blk slots (IRQs 1..8, avoiding PLIC collision with UART IRQ 10). */
    private static final int MAX_VIRTIO_BLK_DEVICES = VirtioBlockDevice.MAX_SLOTS;
    /**
     * Minimum capacity for auto-provisioning a sparse VirtIO-Blk HDD on a writable host-backed OC
     * {@code filesystem} (1 MiB includes vanilla OC T1/T2/T3 HDDs and Large HDDs while excluding 512 KiB floppies).
     */
    static final long MIN_AUTO_HDD_BYTES = 1024L * 1024L;

    /** Snappy inner execution chunk sizes for cooperative wall-clock yielding and 10 MHz CLINT sync. */
    private static final int NATIVE_CHUNK_INSNS = 262_144;
    private static final int NATIVE_JIT_CHUNK_INSNS = 524_288;
    private static final int JAVA_CHUNK_INSNS = 16_384;

    /**
     * Maximum allocated guest RAM bytes (non-null 64 KiB pages) serialized inline into chunk NBT.
     * Small M-mode BIOS/RiscOS programs and tiny RAM-only kernels serialize losslessly in &lt; 5 ms;
     * large Linux OS VMs (32 MiB - 1 GiB+) persist their data on {@code .svhd} virtual disks instead
     * of dumping 100+ MiB into chunk NBT on every 45-second Minecraft autosave.
     */
    public static final int MAX_INLINE_NBT_RAM_BYTES = 2 * 1024 * 1024;

    /**
     * Safety cap on legacy compressed Linux RAM blobs when loading old worlds created before v0.9.1:
     * blobs larger than this came from real Linux VMs whose VirtIO block devices were not persisted
     * anyway, so skipping inflation eliminates 10+ second chunk-load freezes and triggers a clean boot.
     */
    public static final int MAX_LEGACY_LINUX_NBT_COMPRESSED_BYTES = 4 * 1024 * 1024;

    private static final String NBT_COLD_BOOT_ON_RELOAD = "coldBootOnReload";
    private static final String NBT_EXT_SNAPSHOT_ID = "extSnapId";
    private static final String NBT_EXT_SNAPSHOT_FILE = "extSnapFile";

    private static final String[] LINUX_BOOT_CONFIG_PATHS = new String[] { "/boot/grub/grub.cfg", "/grub/grub.cfg",
        "/boot/extlinux.conf", "/boot/extlinux/extlinux.conf", "/extlinux.conf", "/boot/syslinux/syslinux.cfg",
        "/isolinux/isolinux.cfg" };

    private static final String[] LINUX_KERNEL_PATHS = new String[] { "/boot/Image", "/boot/Image.gz", "/Image",
        "/Image.gz", "/boot/vmlinux", "/boot/vmlinux.gz", "/boot/vmlinuz", "/boot/vmlinuz-lts", "/boot/vmlinuz-virt",
        "/boot/vmlinuz-edge", "/casper/vmlinuz", "/live/vmlinuz", "/images/pxeboot/vmlinuz" };

    private static final String[] LINUX_INITRD_PATHS = new String[] { "/boot/initramfs.cpio.gz", "/boot/initramfs-lts",
        "/boot/initramfs-virt", "/boot/initramfs-edge", "/boot/initrd.img", "/boot/initrd", "/boot/initrd.gz",
        "/initrd.img", "/initramfs.cpio.gz", "/initramfs.cpio", "/casper/initrd", "/live/initrd.img" };

    private static final String[] LINUX_SCAN_DIRS = new String[] { "/boot", "/", "/casper", "/live" };

    private static final String[] LINUX_ROOTFS_PATHS = new String[] { "/virtio-disk.img", "/disk.img",
        "/boot/rootfs.ext2", "/boot/rootfs.img", "/rootfs.img" };

    static final String ALPINE_DEFAULT_BOOTARGS = "console=ttyS0 console=hvc0 earlycon=sbi modules=loop,squashfs,sd-mod,usb-storage,virtio_mmio,virtio_blk,virtio_scsi,sr_mod,virtio_net,virtio_console,virtio_input,virtio_gpu,isofs";

    /** Execution engine mode currently driving a RISC-V machine instance. */
    public enum ExecutionMode {

        JAVA_INTERPRETER("chat.ocriscv.analyzer.mode.java"),
        C_INTERPRETER("chat.ocriscv.analyzer.mode.c"),
        TCG_JIT("chat.ocriscv.analyzer.mode.tcg");

        private final String langKey;

        ExecutionMode(String langKey) {
            this.langKey = langKey;
        }

        public String getLangKey() {
            return langKey;
        }
    }

    /** Thread-safe snapshot of a running RISC-V machine's execution mode and live runtime telemetry. */
    public static final class ExecutionDiagnostics {

        private final ExecutionMode mode;
        private final String fallbackReason;
        private final boolean linuxMode;
        private final boolean uefiActive;
        private final boolean edk2Mode;
        private final double recentMips;
        private final double dutyCyclePercent;
        private final long totalSteps;
        private final long jitExecSteps;
        private final long jitFallbackSteps;
        private final long jitVmExitSteps;
        private final int jitTbCount;
        private final long jitFlushCount;

        public ExecutionDiagnostics(ExecutionMode mode, String fallbackReason, boolean linuxMode, boolean uefiActive,
            double recentMips, long totalSteps, long jitExecSteps, long jitFallbackSteps, int jitTbCount,
            long jitFlushCount) {
            this(
                mode,
                fallbackReason,
                linuxMode,
                uefiActive,
                false,
                recentMips,
                0.0,
                totalSteps,
                jitExecSteps,
                jitFallbackSteps,
                0L,
                jitTbCount,
                jitFlushCount);
        }

        public ExecutionDiagnostics(ExecutionMode mode, String fallbackReason, boolean linuxMode, boolean uefiActive,
            double recentMips, double dutyCyclePercent, long totalSteps, long jitExecSteps, long jitFallbackSteps,
            int jitTbCount, long jitFlushCount) {
            this(
                mode,
                fallbackReason,
                linuxMode,
                uefiActive,
                false,
                recentMips,
                dutyCyclePercent,
                totalSteps,
                jitExecSteps,
                jitFallbackSteps,
                0L,
                jitTbCount,
                jitFlushCount);
        }

        public ExecutionDiagnostics(ExecutionMode mode, String fallbackReason, boolean linuxMode, boolean uefiActive,
            double recentMips, double dutyCyclePercent, long totalSteps, long jitExecSteps, long jitFallbackSteps,
            long jitVmExitSteps, int jitTbCount, long jitFlushCount) {
            this(
                mode,
                fallbackReason,
                linuxMode,
                uefiActive,
                false,
                recentMips,
                dutyCyclePercent,
                totalSteps,
                jitExecSteps,
                jitFallbackSteps,
                jitVmExitSteps,
                jitTbCount,
                jitFlushCount);
        }

        public ExecutionDiagnostics(ExecutionMode mode, String fallbackReason, boolean linuxMode, boolean uefiActive,
            boolean edk2Mode, double recentMips, double dutyCyclePercent, long totalSteps, long jitExecSteps,
            long jitFallbackSteps, long jitVmExitSteps, int jitTbCount, long jitFlushCount) {
            this.mode = mode;
            this.fallbackReason = fallbackReason;
            this.linuxMode = linuxMode;
            this.uefiActive = uefiActive;
            this.edk2Mode = edk2Mode;
            this.recentMips = recentMips;
            this.dutyCyclePercent = dutyCyclePercent;
            this.totalSteps = totalSteps;
            this.jitExecSteps = jitExecSteps;
            this.jitFallbackSteps = jitFallbackSteps;
            this.jitVmExitSteps = jitVmExitSteps;
            this.jitTbCount = jitTbCount;
            this.jitFlushCount = jitFlushCount;
        }

        public ExecutionMode getMode() {
            return mode;
        }

        /** Non-null explanation whenever {@link #getMode()} is not {@link ExecutionMode#TCG_JIT}. */
        public String getFallbackReason() {
            return fallbackReason;
        }

        public boolean isLinuxMode() {
            return linuxMode;
        }

        public boolean isUefiActive() {
            return uefiActive;
        }

        public boolean isEdk2Mode() {
            return edk2Mode;
        }

        public double getRecentMips() {
            return recentMips;
        }

        public double getDutyCyclePercent() {
            return dutyCyclePercent;
        }

        public double getEffectiveWallMips() {
            return recentMips * (Math.max(0.0, Math.min(100.0, dutyCyclePercent)) / 100.0);
        }

        public long getTotalSteps() {
            return totalSteps;
        }

        public long getJitExecSteps() {
            return jitExecSteps;
        }

        public long getJitFallbackSteps() {
            return jitFallbackSteps;
        }

        public long getJitVmExitSteps() {
            return jitVmExitSteps;
        }

        public int getJitTbCount() {
            return jitTbCount;
        }

        public long getJitFlushCount() {
            return jitFlushCount;
        }

        public double getJitRatioPercent() {
            long denom = jitExecSteps + jitFallbackSteps;
            if (denom <= 0L) {
                return (mode == ExecutionMode.TCG_JIT) ? 100.0 : 0.0;
            }
            return (jitExecSteps * 100.0) / (double) denom;
        }
    }

    /** Thread-safe snapshot of a running RISC-V VM's virtual network identity and link status. */
    public static final class NetworkDiagnostics {

        private final String mac;
        private final String lanIp;
        private final String ocNetUuid;
        private final boolean linkUp;
        private final boolean lanActive;
        private final boolean externalActive;

        public NetworkDiagnostics(String mac, String lanIp, String ocNetUuid, boolean linkUp, boolean lanActive,
            boolean externalActive) {
            this.mac = mac;
            this.lanIp = lanIp;
            this.ocNetUuid = ocNetUuid;
            this.linkUp = linkUp;
            this.lanActive = lanActive;
            this.externalActive = externalActive;
        }

        public String getMac() {
            return mac;
        }

        public String getLanIp() {
            return lanIp;
        }

        public String getOcNetUuid() {
            return ocNetUuid;
        }

        public boolean isLinkUp() {
            return linkUp;
        }

        public boolean isLanActive() {
            return lanActive;
        }

        public boolean isExternalActive() {
            return externalActive;
        }
    }

    /** Thread-safe snapshot of a running RISC-V VM's virtual Sound Card backend and routing telemetry. */
    public static final class AudioDiagnostics {

        private final String backend;
        private final boolean ready;
        private final boolean playbackActive;
        private final boolean captureActive;
        private final int speakerCount;
        private final int microphoneCount;
        private final int headphoneCount;

        public AudioDiagnostics(String backend, boolean ready, boolean playbackActive, boolean captureActive,
            int speakerCount, int microphoneCount, int headphoneCount) {
            this.backend = backend;
            this.ready = ready;
            this.playbackActive = playbackActive;
            this.captureActive = captureActive;
            this.speakerCount = speakerCount;
            this.microphoneCount = microphoneCount;
            this.headphoneCount = headphoneCount;
        }

        public String getBackend() {
            return backend;
        }

        public boolean isReady() {
            return ready;
        }

        public boolean isPlaybackActive() {
            return playbackActive;
        }

        public boolean isCaptureActive() {
            return captureActive;
        }

        public int getSpeakerCount() {
            return speakerCount;
        }

        public int getMicrophoneCount() {
            return microphoneCount;
        }

        public int getHeadphoneCount() {
            return headphoneCount;
        }
    }

    /** Weak identity key so {@link Machine} lookup never invokes proxy {@code hashCode()}/{@code equals()}. */
    private static final class MachineIdentityKey extends WeakReference<Machine> {

        private final int identityHash;

        MachineIdentityKey(Machine machine, ReferenceQueue<Machine> queue) {
            super(machine, queue);
            this.identityHash = System.identityHashCode(machine);
        }

        MachineIdentityKey(Machine machine) {
            super(machine);
            this.identityHash = System.identityHashCode(machine);
        }

        @Override
        public int hashCode() {
            return identityHash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof MachineIdentityKey)) {
                return false;
            }
            Machine m1 = this.get();
            Machine m2 = ((MachineIdentityKey) obj).get();
            return m1 != null && m1 == m2;
        }
    }

    private static final ReferenceQueue<Machine> ACTIVE_ARCH_QUEUE = new ReferenceQueue<Machine>();
    private static final Map<MachineIdentityKey, RiscVArchitecture> ACTIVE_ARCHITECTURES = new HashMap<MachineIdentityKey, RiscVArchitecture>();
    private static final ConcurrentLinkedQueue<OcVmNetEndpoint> PENDING_DETACH_ENDPOINTS = new ConcurrentLinkedQueue<OcVmNetEndpoint>();
    private static final int TELEMETRY_WINDOW = 8;
    private static final int DUTY_WINDOW = 16;
    /** Minimum instructions in a slice to qualify as an active busy slice for active MIPS reporting. */
    static final long ACTIVE_SLICE_MIN_STEPS = 100_000L;
    /**
     * Bounded server-thread grace window (40 ticks = 2.0 s) to wait for cross-chunk OC peripherals
     * (optical drives, floppies, unmanaged drives) to finish connecting before falling back to cold boot.
     */
    static final int MAX_DEFERRED_SNAPSHOT_RESTORE_TICKS = 40;
    private static final ThreadLocal<Boolean> IN_WORLD_UNLOAD_SNAPSHOT_SAVE = new ThreadLocal<Boolean>();
    private static volatile boolean serverTickConsoleFlushActive;
    /** Monotonic {@link System#nanoTime()} deadline until which all VMs cooperatively yield for world autosave. */
    private static volatile long autosaveYieldUntilNanos;

    public static void setServerTickConsoleFlushActive(boolean active) {
        serverTickConsoleFlushActive = active;
    }

    public static boolean isServerTickConsoleFlushActive() {
        return serverTickConsoleFlushActive;
    }

    /**
     * Signals all running RISC-V machines to cooperatively exit their current execution slice at
     * the next chunk/MMIO boundary and release {@code synchronized(machine)} ahead of a Minecraft
     * world autosave or server stop. Auto-expires after {@code durationNanos} as a safety failsafe.
     */
    public static void beginAutosaveCooperativeYield(long durationNanos) {
        long clamped = Math.max(1_000_000L, Math.min(durationNanos, 10_000_000_000L));
        long target = System.nanoTime() + clamped;
        if (target == 0L) {
            target = 1L;
        }
        autosaveYieldUntilNanos = target;
    }

    /** Clears any active cooperative autosave yield signal so VMs immediately resume full speed. */
    public static void endAutosaveCooperativeYield() {
        autosaveYieldUntilNanos = 0L;
    }

    /** Returns whether a cooperative autosave yield window is currently active. */
    public static boolean isAutosaveYieldActive() {
        if (OcRiscVMod.isServerStopping()) {
            return true;
        }
        long until = autosaveYieldUntilNanos;
        if (until == 0L) {
            return false;
        }
        if (System.nanoTime() - until >= 0L) {
            autosaveYieldUntilNanos = 0L;
            return false;
        }
        return true;
    }

    private static final ThreadLocal<RiscVArchitecture> CURRENT_HART_ARCH = new ThreadLocal<RiscVArchitecture>();

    /**
     * Returns {@code true} when the calling thread is executing inside any decoupled
     * {@code oc-riscv-hart-*} background vCPU daemon loop.
     */
    public static boolean isCurrentThreadHartDaemon() {
        return CURRENT_HART_ARCH.get() != null;
    }

    private boolean isOnOwnHartDaemonThread() {
        return CURRENT_HART_ARCH.get() == this;
    }

    /**
     * High-priority server-tick pre-check invoked before {@code World.updateEntities()} (START)
     * and before OpenComputers's {@code EventHandler.onServerTick(Phase.END)} (END). Refreshes
     * lock-free cached {@code isRunning()}/{@code isPaused()} flags on non-hart threads and
     * immediately asserts a non-blocking stop hint for any VM whose OpenComputers {@link Machine}
     * has entered {@code Stopping}/{@code Stopped} so background harts exit BEFORE
     * {@code Machine.close()} executes under {@code synchronized(machine) -> synchronized(state)}.
     */
    public static void preTickActiveArchitecturesOnServerThread() {
        List<RiscVArchitecture> snapshot;
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            if (ACTIVE_ARCHITECTURES.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<RiscVArchitecture>(ACTIVE_ARCHITECTURES.values());
        }
        for (int i = 0; i < snapshot.size(); i++) {
            RiscVArchitecture arch = snapshot.get(i);
            if (arch == null) {
                continue;
            }
            Machine m = arch.machine;
            if (m == null) {
                continue;
            }
            try {
                boolean explicitlyStopped = isMachineExplicitlyStopped(m);
                boolean paused = safeMachineIsPaused(m);
                arch.setCachedMachineState(!explicitlyStopped, paused);
                if (explicitlyStopped) {
                    arch.signalStopNonBlocking();
                }
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Synchronizes dirty Tier 4 TrueColor screen displays (2D Graphics Accelerator, VirtIO-GPU,
     * native VRAM framebuffer, or TrueColor text) for all active RISC-V machines on
     * {@code ServerTickEvent (Phase.START)}, right before {@code World.updateEntities()} ticks
     * {@link TileEntityScreenT4#updateEntity()} — eliminating 50 ms (1-tick) frame lag while
     * keeping classic OpenComputers GPU flushes safely on {@code Phase.END}.
     */
    public static void syncAllT4DisplaysOnServerThread() {
        List<RiscVArchitecture> snapshot;
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            if (ACTIVE_ARCHITECTURES.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<RiscVArchitecture>(ACTIVE_ARCHITECTURES.values());
        }
        for (int i = 0; i < snapshot.size(); i++) {
            RiscVArchitecture arch = snapshot.get(i);
            if (arch == null || !arch.linuxMode) {
                continue;
            }
            Machine m = arch.machine;
            if (m == null) {
                continue;
            }
            try {
                if (!safeMachineIsRunning(m) || safeMachineIsPaused(m)) {
                    continue;
                }
                arch.syncT4DisplayOnServerThread();
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Flushes dirty console snapshots for all active running RISC-V machines on the Minecraft
     * server thread. Invoked once per server tick (up to 20 FPS) from FML
     * {@code TickEvent.ServerTickEvent (Phase.END)}.
     */
    public static void flushAllPendingConsolesOnServerThread() {
        List<RiscVArchitecture> snapshot;
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            if (ACTIVE_ARCHITECTURES.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<RiscVArchitecture>(ACTIVE_ARCHITECTURES.values());
        }
        for (int i = 0; i < snapshot.size(); i++) {
            RiscVArchitecture arch = snapshot.get(i);
            if (arch == null || !arch.linuxMode) {
                continue;
            }
            Machine m = arch.machine;
            if (m == null) {
                continue;
            }
            try {
                if (!safeMachineIsRunning(m) || safeMachineIsPaused(m)) {
                    continue;
                }
                arch.flushPendingConsoleOnServerThread();
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Drains queued server-thread OC World Bridge RPC calls (indirect component/value invokes,
     * {@code LimitReachedException} retries, beep/power) and expired {@code SIGNAL_PULL} waits
     * across all active running Linux RISC-V machines on {@code ServerTickEvent.Phase.END}.
     */
    public static void drainAllOcBridgesOnServerThread() {
        List<RiscVArchitecture> snapshot;
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            if (ACTIVE_ARCHITECTURES.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<RiscVArchitecture>(ACTIVE_ARCHITECTURES.values());
        }
        for (int i = 0; i < snapshot.size(); i++) {
            RiscVArchitecture arch = snapshot.get(i);
            if (arch == null || !arch.linuxMode || arch.virtioOcBridge == null) {
                continue;
            }
            Machine m = arch.machine;
            if (m == null) {
                continue;
            }
            try {
                if (!safeMachineIsRunning(m) || safeMachineIsPaused(m)) {
                    continue;
                }
                arch.drainOcBridgeOnServerThread();
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Detaches any muted {@link OcVmNetEndpoint} instances whose owning VM closed or rebooted on an
     * OpenComputers worker thread, strictly on the Minecraft Server Thread.
     */
    public static void clearPendingDetachEndpoints() {
        OcVmNetEndpoint ep;
        while ((ep = PENDING_DETACH_ENDPOINTS.poll()) != null) {
            try {
                ep.detach(false);
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Drains queued outbound in-game virtual LAN and OC modem packets across all active running
     * Linux RISC-V machines strictly on the Minecraft Server Thread ({@code ServerTickEvent.Phase.END}).
     */
    public static void drainAllVmNetEndpointsOnServerThread() {
        clearPendingDetachEndpoints();
        List<RiscVArchitecture> snapshot;
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            if (ACTIVE_ARCHITECTURES.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<RiscVArchitecture>(ACTIVE_ARCHITECTURES.values());
        }
        for (int i = 0; i < snapshot.size(); i++) {
            RiscVArchitecture arch = snapshot.get(i);
            if (arch == null || !arch.linuxMode || arch.virtioNet == null) {
                continue;
            }
            Machine m = arch.machine;
            if (m == null) {
                continue;
            }
            try {
                if (!safeMachineIsRunning(m) || safeMachineIsPaused(m)) {
                    continue;
                }
                arch.drainVmNetEndpointOnServerThread();
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Synchronizes live optical drive/burner media, OC floppy drives, guest {@code eject} requests,
     * and dynamic external HDD hot-add/hot-remove across all active running Linux RISC-V machines
     * on {@code ServerTickEvent.Phase.END}.
     */
    public static void syncAllScsiStorageOnServerThread() {
        List<RiscVArchitecture> snapshot;
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            if (ACTIVE_ARCHITECTURES.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<RiscVArchitecture>(ACTIVE_ARCHITECTURES.values());
        }
        for (int i = 0; i < snapshot.size(); i++) {
            RiscVArchitecture arch = snapshot.get(i);
            if (arch == null || !arch.linuxMode) {
                continue;
            }
            Machine m = arch.machine;
            if (m == null) {
                continue;
            }
            try {
                if (!safeMachineIsRunning(m) || safeMachineIsPaused(m)) {
                    continue;
                }
                arch.syncScsiStorageOnServerThread(false);
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Checks whether any active RISC-V VM currently has the virtual disk identified by
     * {@code diskUuid} or {@code svhdFile} open or bound across its boot VirtIO-Blk drives or
     * VirtIO-SCSI targets ({@code 0..23}). Used by {@link TileEntityDataDownloader} before starting
     * and before committing a download to prevent overwriting an actively mounted disk.
     */
    public static boolean isDiskInUseByRunningVm(String diskUuid, File svhdFile) {
        String normUuid = (diskUuid != null && !diskUuid.trim()
            .isEmpty()) ? diskUuid.trim() : null;
        String normPath = svhdFile != null ? canonicalOrAbsPath(svhdFile) : null;
        if (normUuid == null && normPath == null) {
            return false;
        }
        List<RiscVArchitecture> snapshot;
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            if (ACTIVE_ARCHITECTURES.isEmpty()) {
                return false;
            }
            snapshot = new ArrayList<RiscVArchitecture>(ACTIVE_ARCHITECTURES.values());
        }
        for (int i = 0; i < snapshot.size(); i++) {
            RiscVArchitecture arch = snapshot.get(i);
            if (arch == null) {
                continue;
            }
            if (arch.isDiskInUseInternal(normUuid, normPath)) {
                return true;
            }
        }
        return false;
    }

    private boolean isDiskInUseInternal(String normUuid, String normPath) {
        synchronized (diskAttachmentLock) {
            if (normUuid != null && bootVirtioBlkComponentAddrs.contains(normUuid)) {
                return true;
            }
            if (normPath != null && bootVirtioBlkHostPaths.contains(normPath)) {
                return true;
            }
            if (normPath != null) {
                for (int i = 0; i < virtioBlocks.size(); i++) {
                    VirtioBlockDevice dev = virtioBlocks.get(i);
                    if (dev != null && backendMatchesHostPath(dev.getBackend(), normPath)) {
                        return true;
                    }
                }
            }
            VirtioScsiDevice scsi = this.virtioScsi;
            if (scsi != null && normPath != null) {
                for (int t = 0; t < VirtioScsiDevice.MAX_TARGETS; t++) {
                    if (backendMatchesHostPath(scsi.getBackend(t), normPath)) {
                        return true;
                    }
                }
            }
            for (int t = 0; t < scsiTargetBindings.length; t++) {
                ScsiTargetBinding b = scsiTargetBindings[t];
                if (b == null) {
                    continue;
                }
                if (normUuid != null && normUuid.equals(b.fsComponentAddr)) {
                    return true;
                }
                if (normPath != null && normPath.equals(b.hostPath)) {
                    return true;
                }
            }
            return false;
        }
    }

    private static boolean backendMatchesHostPath(VirtioBlockDevice.BlockBackend backend, String normPath) {
        if (backend == null || normPath == null) {
            return false;
        }
        if (backend instanceof SparseDiskBlockBackend) {
            File f = ((SparseDiskBlockBackend) backend).getFile();
            return f != null && normPath.equals(canonicalOrAbsPath(f));
        }
        if (backend instanceof VirtioBlockDevice.FileBlockBackend) {
            File f = ((VirtioBlockDevice.FileBlockBackend) backend).getFile();
            return f != null && normPath.equals(canonicalOrAbsPath(f));
        }
        return false;
    }

    private static void expungeStaleArchitecturesLocked() {
        Reference<? extends Machine> ref;
        while ((ref = ACTIVE_ARCH_QUEUE.poll()) != null) {
            ACTIVE_ARCHITECTURES.remove(ref);
        }
    }

    private static void registerActiveArchitecture(Machine machine, RiscVArchitecture arch) {
        if (machine == null || arch == null) {
            return;
        }
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            ACTIVE_ARCHITECTURES.put(new MachineIdentityKey(machine, ACTIVE_ARCH_QUEUE), arch);
        }
    }

    private static void unregisterActiveArchitecture(Machine machine, RiscVArchitecture arch) {
        if (machine == null) {
            return;
        }
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            MachineIdentityKey key = new MachineIdentityKey(machine);
            if (ACTIVE_ARCHITECTURES.get(key) == arch) {
                ACTIVE_ARCHITECTURES.remove(key);
            }
        }
    }

    /**
     * Marks all active RISC-V architectures located inside the unloading chunk so their imminent
     * {@link #save(NBTTagCompound)} call writes a full atomic external {@code .ocsnap} VM snapshot.
     */
    public static void markPendingUnloadSnapshotsForChunk(World world, int chunkX, int chunkZ) {
        if (world == null) {
            return;
        }
        List<RiscVArchitecture> snapshot;
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            if (ACTIVE_ARCHITECTURES.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<RiscVArchitecture>(ACTIVE_ARCHITECTURES.values());
        }
        for (int i = 0; i < snapshot.size(); i++) {
            RiscVArchitecture arch = snapshot.get(i);
            if (arch == null || arch.machine == null) {
                continue;
            }
            try {
                MachineHost host = arch.machine.host();
                if (host != null && host.world() == world) {
                    int hostChunkX = MathHelper.floor_double(host.xPosition()) >> 4;
                    int hostChunkZ = MathHelper.floor_double(host.zPosition()) >> 4;
                    if (hostChunkX == chunkX && hostChunkZ == chunkZ) {
                        arch.markPendingUnloadSnapshot();
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Marks every loaded chunk containing an active RISC-V VM (covering both {@code Case} and
     * {@code Rack}/{@code Server} hosts via {@link MachineHost}) as modified on server shutdown,
     * guaranteeing {@link Chunk#needsSaving(boolean)} returns {@code true} during
     * {@code MinecraftServer.stopServer()} -&gt; {@code saveAllWorlds(false)} even after an
     * immediately preceding Singleplayer ESC pause-save, {@code /save-all}, or 900-tick autosave.
     */
    public static int markAllActiveVmChunksModifiedForShutdown() {
        List<RiscVArchitecture> snapshot;
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            if (ACTIVE_ARCHITECTURES.isEmpty()) {
                return 0;
            }
            snapshot = new ArrayList<RiscVArchitecture>(ACTIVE_ARCHITECTURES.values());
        }
        int marked = 0;
        for (int i = 0; i < snapshot.size(); i++) {
            RiscVArchitecture arch = snapshot.get(i);
            if (arch == null || arch.machine == null || arch.cpu == null) {
                continue;
            }
            try {
                MachineHost host = arch.machine.host();
                if (host == null) {
                    continue;
                }
                World world = host.world();
                if (world == null || world.isRemote) {
                    continue;
                }
                if (markHostChunkModified(world, host)) {
                    marked++;
                }
            } catch (Throwable ignored) {}
        }
        if (marked > 0) {
            OcRiscVMod.LOG.debug("Marked {} active RISC-V VM chunk(s) modified for shutdown save.", marked);
        }
        return marked;
    }

    /**
     * {@link net.minecraftforge.event.world.WorldEvent.Unload} safety net (invoked at
     * {@code EventPriority.HIGH}, before OpenComputers disposes TileEntities and before Minecraft
     * calls {@code WorldServer.flush()}). Finds snapshot-eligible active RISC-V VMs in {@code world}
     * that have not yet written an external {@code .ocsnap} during this lifecycle (covering both
     * {@code SIGTERM}/direct-{@code stopServer()} clean chunks and {@code DimensionManager.unloadWorlds()}
     * non-overworld dimension unloads), marks ONLY those VM chunks modified, and invokes a targeted
     * {@code saveChunks(true, null)} so Minecraft's immediate {@code flush()} persists them to disk.
     */
    public static int ensureExternalSnapshotsSavedForUnloadingWorld(World world) {
        if (world == null || world.isRemote) {
            return 0;
        }
        if (Boolean.TRUE.equals(IN_WORLD_UNLOAD_SNAPSHOT_SAVE.get())) {
            return 0;
        }
        List<RiscVArchitecture> snapshot;
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            if (ACTIVE_ARCHITECTURES.isEmpty()) {
                return 0;
            }
            snapshot = new ArrayList<RiscVArchitecture>(ACTIVE_ARCHITECTURES.values());
        }
        List<RiscVArchitecture> unsavedEligible = new ArrayList<RiscVArchitecture>();
        int dirtyChunks = 0;
        for (int i = 0; i < snapshot.size(); i++) {
            RiscVArchitecture arch = snapshot.get(i);
            if (arch == null || arch.machine == null || !arch.isEligibleForExternalSnapshotSave()) {
                continue;
            }
            try {
                MachineHost host = arch.machine.host();
                if (host != null && host.world() == world) {
                    arch.markPendingUnloadSnapshot();
                    unsavedEligible.add(arch);
                    if (markHostChunkModified(world, host)) {
                        dirtyChunks++;
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (unsavedEligible.isEmpty() || dirtyChunks == 0) {
            return 0;
        }
        IN_WORLD_UNLOAD_SNAPSHOT_SAVE.set(Boolean.TRUE);
        try {
            IChunkProvider provider = resolveChunkProvider(world);
            if (world instanceof WorldServer) {
                ChunkProviderServer cps = ((WorldServer) world).theChunkProviderServer;
                if (cps != null) {
                    cps.saveChunks(true, null);
                } else if (provider != null) {
                    provider.saveChunks(true, null);
                }
            } else if (provider != null && provider.canSave()) {
                provider.saveChunks(true, null);
            }
            OcRiscVMod.LOG.info(
                "Saved {} previously unsaved RISC-V VM chunk(s) ({} VM(s)) during WorldEvent.Unload safety net.",
                dirtyChunks,
                unsavedEligible.size());
        } catch (Throwable t) {
            OcRiscVMod.LOG.warn(
                "Failed to save unsaved RISC-V VM chunks during WorldEvent.Unload safety net: {}",
                t.getMessage());
        } finally {
            IN_WORLD_UNLOAD_SNAPSHOT_SAVE.remove();
        }
        return dirtyChunks;
    }

    private static IChunkProvider resolveChunkProvider(World world) {
        if (world instanceof WorldServer) {
            ChunkProviderServer cps = ((WorldServer) world).theChunkProviderServer;
            if (cps != null) {
                return cps;
            }
        }
        return world.getChunkProvider();
    }

    private static boolean markHostChunkModified(World world, MachineHost host) {
        int chunkX = MathHelper.floor_double(host.xPosition()) >> 4;
        int chunkZ = MathHelper.floor_double(host.zPosition()) >> 4;
        IChunkProvider provider = resolveChunkProvider(world);
        if (provider == null || !provider.chunkExists(chunkX, chunkZ)) {
            return false;
        }
        Chunk chunk = (world.getChunkProvider() != null) ? world.getChunkFromChunkCoords(chunkX, chunkZ)
            : provider.provideChunk(chunkX, chunkZ);
        if (chunk == null) {
            return false;
        }
        chunk.setChunkModified();
        return true;
    }

    /**
     * Synchronously flushes all attached VirtIO block backends for active RISC-V architectures in
     * an unloading world before OpenComputers disposes their TileEntities.
     */
    public static void flushActiveArchitecturesForWorld(World world) {
        if (world == null) {
            return;
        }
        List<RiscVArchitecture> snapshot;
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            if (ACTIVE_ARCHITECTURES.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<RiscVArchitecture>(ACTIVE_ARCHITECTURES.values());
        }
        for (int i = 0; i < snapshot.size(); i++) {
            RiscVArchitecture arch = snapshot.get(i);
            if (arch == null || arch.machine == null) {
                continue;
            }
            try {
                MachineHost host = arch.machine.host();
                if (host != null && host.world() == world) {
                    arch.flushVirtioBlocks(true);
                    arch.flushUefiNvram(true);
                }
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Flushes dirty EDK II UEFI NVRAM ({@code PFlash1} -&gt; {@code <worldSave>/ocriscv/uefi_vars/*.vars})
     * across all active RISC-V machines. When {@code forceSync} is {@code false}, coalesces writes
     * for {@value #NVRAM_COALESCE_NANOS} ns (~500 ms) after the most recent CFI write/erase; when
     * {@code true}, persists all dirty NVRAM synchronously immediately.
     */
    public static void flushAllUefiNvramOnServerThread(boolean forceSync) {
        List<RiscVArchitecture> snapshot;
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            if (ACTIVE_ARCHITECTURES.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<RiscVArchitecture>(ACTIVE_ARCHITECTURES.values());
        }
        for (int i = 0; i < snapshot.size(); i++) {
            RiscVArchitecture arch = snapshot.get(i);
            if (arch == null || !arch.edk2Mode) {
                continue;
            }
            try {
                arch.flushUefiNvram(forceSync);
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Looks up the live {@link RiscVArchitecture} currently associated with an OpenComputers
     * {@link Machine}, or {@code null} if none is active.
     */
    public static RiscVArchitecture getActiveArchitecture(Machine machine) {
        if (machine == null) {
            return null;
        }
        synchronized (ACTIVE_ARCHITECTURES) {
            expungeStaleArchitecturesLocked();
            return ACTIVE_ARCHITECTURES.get(new MachineIdentityKey(machine));
        }
    }

    private final Machine machine;

    private static final AtomicInteger NEXT_VM_INSTANCE_ID = new AtomicInteger(1);
    private static final long WFI_MAX_PARK_NANOS = 2_000_000L;
    private static final long HART_JOIN_SOFT_TIMEOUT_MILLIS = 200L;
    private static final long HART_JOIN_HARD_TIMEOUT_MILLIS = 1000L;
    private static final long HART_PAUSE_TIMEOUT_MILLIS = 1000L;
    private static final long DECOUPLED_HART0_CHUNK_DEADLINE_NANOS = 16_000_000L;
    private static final long DECOUPLED_HART0_AUDIO_CHUNK_DEADLINE_NANOS = 3_000_000L;
    private static final long DECOUPLED_SECONDARY_CHUNK_DEADLINE_NANOS = 20_000_000L;

    private final int vmInstanceId = NEXT_VM_INSTANCE_ID.getAndIncrement();
    private volatile int numHarts = 1;
    private volatile RiscVCpu[] harts = new RiscVCpu[1];
    private final int[] hartStates = new int[NativeCpuBridge.MAX_HARTS];
    private final Thread[] hartThreads = new Thread[NativeCpuBridge.MAX_HARTS];
    private final AtomicIntegerArray hartAtSafepoint = new AtomicIntegerArray(NativeCpuBridge.MAX_HARTS);
    private final Object hartLifecycleLock = new Object();
    private final Object safepointMonitor = new Object();
    private volatile AtomicBoolean activeHartStopToken = new AtomicBoolean(false);
    private volatile boolean stopAllHartsRequested;
    private volatile boolean pauseAllHartsRequested;
    private volatile boolean cachedMachinePaused;
    private volatile boolean cachedMachineRunning = true;
    private int pauseNestingDepth;
    private Thread pauseOwnerThread;
    private boolean backgroundShutdownInProgress;
    private volatile ExecutionResult pendingBackgroundResult;
    private volatile Boolean decoupledCpuModeOverride;
    private volatile int smpHartsOverride;

    private RiscVCpu cpu;
    private volatile NativeExecutionSession nativeSession;
    private PhysicalBus physicalBus;
    private SysconDevice syscon;
    private ClintDevice clint;
    private PlicDevice plic;
    private Uart16550Device uart;
    private VirtioConsoleDevice virtioConsole;
    private volatile boolean virtioConsoleLastTx;
    private SbiHandler sbiHandler;
    private volatile UefiFirmware uefiFirmware;
    private PFlashCfi01Device pflash0;
    private PFlashCfi01Device pflash1;
    private QemuFwCfgMmioDevice fwCfg;
    private GoldfishRtcDevice goldfishRtc;
    /**
     * Generic PCIe host bridge (EDK II mode only): HDDs attach as VirtIO-PCI modern block devices
     * ({@code 00:01.0}, {@code 00:02.0}, ...) instead of VirtIO-MMIO. {@code null} otherwise.
     */
    private volatile PciEcamHostBridge pciHost;
    private volatile BochsDisplayPciDevice bochsDisplay;
    private volatile XhciUsbPciDevice xhciUsb;
    private volatile File edk2NvramFile;
    private volatile String edk2NvramFileName;
    private final Object edk2NvramIoLock = new Object();
    private volatile OcConsoleBridge consoleBridge;
    /** Dedicated lightweight leaf lock guarding cross-thread inspection & mutation of attached block/SCSI disks. */
    private final Object diskAttachmentLock = new Object();
    private final List<VirtioBlockDevice> virtioBlocks = new ArrayList<VirtioBlockDevice>();
    private final List<VmSnapshotStore.BlockSlotMeta> virtioBlockMetas = new ArrayList<VmSnapshotStore.BlockSlotMeta>();
    private volatile VirtioScsiDevice virtioScsi;
    private final ScsiTargetBinding[] scsiTargetBindings = new ScsiTargetBinding[VirtioScsiDevice.MAX_TARGETS];
    private final Set<String> bootVirtioBlkComponentAddrs = new HashSet<String>();
    private final Set<String> bootVirtioBlkHostPaths = new HashSet<String>();
    private final int[] scsiTargetToUsbPort = new int[VirtioScsiDevice.MAX_TARGETS];
    private final UsbMassStorageDevice[] usbPortStorageDevices = new UsbMassStorageDevice[XhciUsbPciDevice.MAX_PORTS + 1];
    private volatile boolean lastUsbMirrorEligible;
    private final Map<String, Long> storageWarnThrottleMs = new HashMap<String, Long>();
    private static final long STORAGE_WARN_THROTTLE_INTERVAL_MS = 30_000L;
    private static final long FAILED_FS_RETRY_COOLDOWN_MS = 5_000L;
    private volatile boolean scsiStorageSyncDirty;
    private int scsiPollTickCounter;
    private int scsiFloppyFlushTickCounter;
    private VirtioNetDevice virtioNet;
    private volatile OcInternetAccessPolicy activeNetPolicy;
    private volatile OcVmNetEndpoint vmNetEndpoint;
    private NBTTagCompound pendingVmNetEndpointState;
    private volatile boolean netPolicySyncDirty;
    private boolean netPolicySyncedOnce;
    private boolean lastInternetCardPresent;
    private boolean lastLanAllowed;
    private volatile boolean peripheralSyncDirty;
    private volatile boolean screenT4TopologyDirty;
    private NBTTagCompound pendingVirtioNetState;
    private FramebufferDevice framebuffer;
    private VirtioInputDevice virtioInput;
    private VirtioInputDevice virtioInputPointer;
    private volatile boolean pendingVirtioInputFlush;
    private static final int MAX_PENDING_CONSOLE_PASTE_BYTES = 128 * 1024;
    private static final int CONSOLE_PASTE_LOW_WATER_BYTES = 1024;
    private static final int CONSOLE_PASTE_MAX_BURST_BYTES = 2048;
    private static final long CONSOLE_BRACKETED_PASTE_TIMEOUT_NANOS = 2_000_000_000L;
    private static final int MAX_PENDING_PIXEL_PASTE_CHARS = 16384;
    private static final int PIXEL_PASTE_DRAIN_CHARS_PER_STEP = 16;
    private static final int PIXEL_PASTE_EVENT_LOW_WATER = 128;
    /** Dedicated leaf lock guarding paced Tier 4 screen console/pixel clipboard paste queues. */
    private final Object pasteQueueLock = new Object();
    private final Object pasteDrainLock = new Object();
    private byte[] pendingConsolePasteBuf;
    private int pendingConsolePasteHead;
    private int pendingConsolePasteCount;
    private boolean consoleBracketedPasteOpen;
    private long consoleBracketedPasteLastChunkNanos;
    private char[] pendingPixelPasteBuf;
    private int pendingPixelPasteHead;
    private int pendingPixelPasteCount;
    private boolean pixelPasteNeedReleaseModifiers;
    /** Guards Java-mode guest RAM execution vs off-thread VirtIO input/console virtqueue flushes. */
    private final ReentrantLock javaSliceExecLock = new ReentrantLock();
    private volatile Thread activeWorkerThread;
    private VirtioGpuDevice virtioGpu;
    private GfxAccelDevice gfxAccel;
    private VirtioGfxChannelDevice virtioGfxChannel;
    private volatile GraphicsAcceleratorEnvironment attachedGfxAccelEnv;
    private VirtioOcBridgeDevice virtioOcBridge;
    private volatile OcBridgeEnvironment attachedOcBridgeEnv;
    private volatile AudioHostChannel audioHostChannel;
    private volatile UsbAudioDevice usbAudioDevice;
    private volatile VirtioSoundDevice virtioSoundDevice;
    private volatile PciAc97AudioDevice pciAc97AudioDevice;
    private volatile PciHdaAudioDevice pciHdaAudioDevice;
    private volatile IsaSb16AudioDevice isaSb16AudioDevice;
    private volatile AudioHardwareMode activeAudioHardwareMode = AudioHardwareMode.AUTO;
    private volatile SoundCardEnvironment attachedSoundCardEnv;
    private volatile UUID registeredAudioHostUuid;
    /** Maximum hart-0 WFI park duration (~1 ms) while virtual audio playback or capture is active. */
    private static final long AUDIO_ACTIVE_WFI_CAP_NANOS = 1_000_000L;
    private static final int DIRECT_BACKEND_NONE = 0;
    private static final int DIRECT_BACKEND_GFX_ACCEL = 1;
    private static final int DIRECT_BACKEND_VIRTIO_GPU = 2;
    private static final int DIRECT_BACKEND_FRAMEBUFFER = 3;
    private static final int DIRECT_BACKEND_TEXT = 4;
    private static final long FB_DIRECT_PUBLISH_MIN_INTERVAL_NANOS = 16_000_000L;
    private static final long TEXT_DIRECT_PUBLISH_MIN_INTERVAL_NANOS = 16_000_000L;
    private static final ScreenT4DirectSwapchain[] EMPTY_DIRECT_SWAPCHAINS = new ScreenT4DirectSwapchain[0];

    private final ScreenT4InputListener screenT4InputListener = new ScreenT4InputListener();
    private volatile IScreenT4Host attachedScreenT4;
    private volatile List<IScreenT4Host> mirroredScreenT4Hosts = Collections.emptyList();
    private volatile List<IScreenT4Host> activeScreenT4Hosts = Collections.emptyList();
    private volatile ScreenT4DirectSwapchain[] activeDirectSwapchains = EMPTY_DIRECT_SWAPCHAINS;
    private volatile int activeDirectBackend;
    private volatile long lastFbDirectPublishNanos;
    private volatile long lastTextDirectPublishNanos;
    private volatile boolean lastT4HadRemoteViewers;
    private final IdentityHashMap<IScreenT4Host, Boolean> lastT4RemoteViewersByHost = new IdentityHashMap<IScreenT4Host, Boolean>();
    private final Set<IScreenT4Host> pendingFullCatchupT4Hosts = Collections
        .newSetFromMap(new IdentityHashMap<IScreenT4Host, Boolean>());
    private volatile boolean cachedHasClassicDisplay;
    private volatile boolean screenT4WasPixelMode;
    private volatile boolean screenT4WasVirtioGpu;
    private volatile boolean screenT4WasGfxAccel;
    private volatile int lastScreenT4ResGen = -1;
    private volatile boolean pendingScreenT4Bind;
    private volatile boolean pendingConsoleResolutionSync;
    private volatile String boundClassicScreenForKeyboards;
    private volatile Set<String> boundScreenKeyboards = Collections.emptySet();
    private volatile boolean boundScreenKeyboardsKnown;
    private volatile boolean boundScreenKeyboardsDirty = true;
    private volatile long lastKeyboardRefreshWorldTime = Long.MIN_VALUE;
    private int lastClassicMouseCol = 1;
    private int lastClassicMouseRow = 1;
    private volatile boolean pendingUnloadSnapshot;
    private volatile boolean snapshotWrittenThisLifecycle;
    private volatile NBTTagCompound lastWrittenSnapshotPointer;
    private PendingExternalSnapshot pendingExternalSnapshot;

    private long memoryBytes;
    private long installedMemoryBytes;
    private volatile long pendingMemoryBytes = -1L;
    private boolean initialized;
    private volatile boolean linuxMode;
    private volatile boolean edk2Mode;
    private volatile boolean edk2OsEntered;
    private volatile boolean edk2PreOsGpuScanoutSeen;
    private volatile boolean edk2ExitBootServicesObserved;

    private final Object telemetryLock = new Object();
    private volatile ExecutionMode activeExecutionMode = ExecutionMode.JAVA_INTERPRETER;
    private volatile String activeFallbackReason = "native session not initialized";
    private final long[] activeSliceSteps = new long[TELEMETRY_WINDOW];
    private final long[] activeSliceNanos = new long[TELEMETRY_WINDOW];
    private int activeSliceIndex;
    private int activeSliceCount;
    private final long[] recentSliceSteps = new long[TELEMETRY_WINDOW];
    private final long[] recentSliceNanos = new long[TELEMETRY_WINDOW];
    private int recentSliceIndex;
    private int recentSliceCount;
    private final long[] dutySliceStarts = new long[DUTY_WINDOW];
    private final long[] dutySliceEnds = new long[DUTY_WINDOW];
    private final long[] dutySliceActiveNanos = new long[DUTY_WINDOW];
    private int dutySliceIndex;
    private int dutySliceCount;
    private long totalStepsExecuted;
    private long cachedJitExecSteps;
    private long cachedJitFallbackSteps;
    private long cachedJitVmExitSteps;
    private int cachedJitTbCount;
    private long cachedJitFlushCount;

    private PendingSync pendingSync;

    private boolean waitingForSignal;
    private long waitDeadlineWorldTime;
    private long waitOutPtr;
    private long waitOutCap;
    private Signal bufferedSignal;

    private byte[] pendingOverflowResult;

    private final Map<Integer, Value> valueHandles = new HashMap<Integer, Value>();
    private int nextValueHandleId = 1;

    public RiscVArchitecture(Machine machine) {
        this.machine = machine;
        registerActiveArchitecture(machine, this);
    }

    @Override
    public boolean isInitialized() {
        return initialized;
    }

    @Override
    public boolean recomputeMemory(Iterable<ItemStack> components) {
        this.installedMemoryBytes = -1L;
        int computed = computeMemoryBytes(components);
        long maxRam = OcRiscVConfig.getMaxRamBytes();
        long clamped;
        if (this.installedMemoryBytes < 0L) {
            this.installedMemoryBytes = Math.max(0L, (long) computed);
            clamped = Math.max(0L, Math.min((long) computed, maxRam));
        } else {
            clamped = Math.max(0L, Math.min(this.installedMemoryBytes, maxRam));
        }
        clamped = Math.min(clamped, RamMemory.MAX_RAM_BYTES);
        if (this.initialized || this.linuxMode) {
            // Never call RamMemory.resize() while vCPU harts or native RAM are active (would race
            // native ram_resize_m() / free() against running harts, and guest DTB memory is fixed
            // at boot). Record pending RAM size for the next reboot.
            if (clamped != this.memoryBytes) {
                long prevPending = this.pendingMemoryBytes;
                this.pendingMemoryBytes = clamped;
                if (prevPending != clamped) {
                    OcRiscVMod.LOG.info(
                        "Physical RAM changed while RISC-V VM is running (active: {} MiB, pending: {} MiB); change will take effect on next reboot.",
                        this.memoryBytes / (1024L * 1024L),
                        clamped / (1024L * 1024L));
                }
            } else {
                this.pendingMemoryBytes = -1L;
            }
            return clamped >= (long) OcRiscVConfig.minRamBytes;
        }
        this.memoryBytes = clamped;
        this.pendingMemoryBytes = -1L;
        if (cpu != null && clamped > 0L) {
            cpu.getRam()
                .resize(clamped);
        }
        return clamped >= (long) OcRiscVConfig.minRamBytes;
    }

    /**
     * Returns the pending physical RAM size (in bytes) recorded after a hot-swap while running,
     * or {@code -1L} if no reboot-deferred RAM change is pending.
     */
    public long getPendingMemoryBytes() {
        return pendingMemoryBytes;
    }

    /**
     * Computes raw unclamped installed RAM in bytes from the machine's inventory components.
     * Protected so unit tests can simulate arbitrarily large installed RAM sticks independently of
     * {@link OcRiscVConfig#maxRamMiB}.
     */
    protected long computeInstalledMemoryBytes(Iterable<ItemStack> components) {
        if (components == null) {
            return 0L;
        }
        double total = 0.0;
        for (ItemStack stack : components) {
            if (stack != null) {
                Item driver = Driver.driverFor(stack);
                if (driver instanceof Memory) {
                    total += ((Memory) driver).amount(stack) * 1024.0;
                }
            }
        }
        if (total <= 0.0) {
            return 0L;
        }
        return (long) Math.min(total, (double) Long.MAX_VALUE);
    }

    /**
     * Computes active guest RAM in bytes from the machine's inventory components, clamped to
     * {@link OcRiscVConfig#getMaxRamBytes()} and signed 32-bit {@code int} for legacy subclasses.
     * Protected so unit tests can override memory calculation without initializing Forge item drivers.
     */
    protected int computeMemoryBytes(Iterable<ItemStack> components) {
        long raw = computeInstalledMemoryBytes(components);
        this.installedMemoryBytes = raw;
        if (raw <= 0L) {
            return 0;
        }
        long clamped = Math.min(raw, OcRiscVConfig.getMaxRamBytes());
        if (clamped > (long) Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) clamped;
    }

    /**
     * Returns active guest RAM clamped to signed 32-bit {@code int} for legacy callers.
     * Prefer {@link #getMemoryBytesLong()} for configurations &gt;= 2 GiB.
     */
    public int getMemoryBytes() {
        return (int) Math.min(memoryBytes, (long) Integer.MAX_VALUE);
    }

    /** Returns full 64-bit active guest RAM in bytes. */
    public long getMemoryBytesLong() {
        return memoryBytes;
    }

    public long getInstalledMemoryBytes() {
        return installedMemoryBytes;
    }

    public boolean isLinuxMode() {
        return linuxMode;
    }

    public boolean isEdk2Mode() {
        return edk2Mode;
    }

    public boolean isEdk2OsEntered() {
        return edk2OsEntered;
    }

    /**
     * Returns {@code true} while genuine TianoCore EDK II UEFI is executing pre-OS firmware /
     * bootloader code in low-half VA ({@code (pc & (1L << 63)) == 0L}) prior to the guest OS
     * kernel jumping into high-half VA ({@code 0xFFFF_FF...}).
     *
     * <p>
     * Unlike {@code satp == 0}, this remains accurate throughout DXE, BDS, Setup TUI, and GRUB2
     * after {@code CpuDxeRiscV64} enables identity-mapped Sv39 paging, and stays permanently
     * {@code false} once Linux enters high-half VA (even when Linux later runs U-mode user processes
     * in low VA).
     */
    public boolean isEdk2PreOsActive() {
        if (!this.edk2Mode || this.edk2OsEntered) {
            return false;
        }
        RiscVCpu c = this.cpu;
        return c != null && (c.getPc() & (1L << 63)) == 0L;
    }

    public boolean isUefiActive() {
        if (this.edk2Mode) {
            return isEdk2PreOsActive();
        }
        return uefiFirmware != null && !uefiFirmware.isBootServicesExited();
    }

    public UefiFirmware getUefiFirmware() {
        return uefiFirmware;
    }

    public PFlashCfi01Device getPFlash0() {
        return pflash0;
    }

    public PFlashCfi01Device getPFlash1() {
        return pflash1;
    }

    public QemuFwCfgMmioDevice getFwCfg() {
        return fwCfg;
    }

    public GoldfishRtcDevice getGoldfishRtc() {
        return goldfishRtc;
    }

    public File getEdk2NvramFile() {
        return edk2NvramFile;
    }

    public RiscVCpu getCpu() {
        return cpu;
    }

    public int getNumHarts() {
        return numHarts;
    }

    public RiscVCpu getHartCpu(int hartId) {
        RiscVCpu[] arr = this.harts;
        if (arr == null || hartId < 0 || hartId >= arr.length) {
            return null;
        }
        return arr[hartId];
    }

    public int getHartState(int hartId) {
        if (hartId < 0 || hartId >= this.numHarts) {
            return NativeCpuBridge.HART_STATE_STOPPED;
        }
        synchronized (hartLifecycleLock) {
            return hartStates[hartId];
        }
    }

    public void setSmpHartsForTest(int hartsOverride) {
        this.smpHartsOverride = (hartsOverride <= 0) ? 0 : clampInt(hartsOverride, 1, NativeCpuBridge.MAX_HARTS);
    }

    public void setDecoupledCpuModeForTest(Boolean enabled) {
        this.decoupledCpuModeOverride = enabled;
    }

    public interface UartTxObserver {

        void onUartTx(byte[] bytes);
    }

    private volatile UartTxObserver uartTxObserver;

    public void setUartTxObserverForTest(UartTxObserver observer) {
        this.uartTxObserver = observer;
    }

    public boolean isDecoupledCpuModeActive() {
        return shouldUseDecoupledVcpuThreads();
    }

    private boolean shouldUseDecoupledVcpuThreads() {
        if (!this.linuxMode || this.nativeSession == null || !this.nativeSession.isOpen()) {
            return false;
        }
        Boolean override = this.decoupledCpuModeOverride;
        if (override != null) {
            return override.booleanValue();
        }
        if (!OcRiscVConfig.enableDecoupledVcpuThread) {
            return false;
        }
        return !(machine != null && Proxy.isProxyClass(machine.getClass()));
    }

    /**
     * Pulls all harts' live native CPU/Vector/CSR states into their Java {@link RiscVCpu} mirrors
     * cleanly under a brief cooperative safepoint pause.
     */
    public void syncAllHartsFromNativeForInspection() {
        pauseAllHarts();
        try {
            pullAllHartsFromNativeIfActive();
        } finally {
            resumeAllHarts();
        }
    }

    public OcConsoleBridge getConsoleBridge() {
        return consoleBridge;
    }

    public Uart16550Device getUart() {
        return uart;
    }

    public VirtioConsoleDevice getVirtioConsole() {
        return virtioConsole;
    }

    public ClintDevice getClint() {
        return clint;
    }

    public NativeExecutionSession getNativeSession() {
        return nativeSession;
    }

    public int getVirtioBlockCount() {
        synchronized (diskAttachmentLock) {
            return virtioBlocks.size();
        }
    }

    public List<VirtioBlockDevice> getVirtioBlocks() {
        synchronized (diskAttachmentLock) {
            return Collections.unmodifiableList(new ArrayList<VirtioBlockDevice>(virtioBlocks));
        }
    }

    public VirtioBlockDevice getVirtioBlock(int index) {
        synchronized (diskAttachmentLock) {
            if (index < 0 || index >= virtioBlocks.size()) {
                return null;
            }
            return virtioBlocks.get(index);
        }
    }

    public VirtioScsiDevice getVirtioScsi() {
        return virtioScsi;
    }

    public boolean isVirtioScsiAttached() {
        return virtioScsi != null;
    }

    public VirtioNetDevice getVirtioNet() {
        return virtioNet;
    }

    public OcVmNetEndpoint getVmNetEndpoint() {
        return vmNetEndpoint;
    }

    public boolean isVirtioNetAttached() {
        return virtioNet != null && virtioNet.isLinkUp();
    }

    /**
     * Returns live virtual network telemetry (MAC, LAN IP, OC Net UUID, Link status) for Analyzer
     * display, or {@code null} when this VM has no attached VirtIO-Net controller (e.g. M-mode BIOS).
     */
    public NetworkDiagnostics getNetworkDiagnostics() {
        VirtioNetDevice net = this.virtioNet;
        if (net == null) {
            return null;
        }
        String macStr = OcModemBridge.formatMac(net.getMacAddress());
        String ipStr = NetPacketUtil.ipv4IntToString(UserModeNetStack.GUEST_IP);
        boolean extActive = false;
        VirtioNetDevice.NetBackend b = net.getBackend();
        if (b instanceof UserModeNetStack) {
            UserModeNetStack stack = (UserModeNetStack) b;
            ipStr = NetPacketUtil.ipv4IntToString(stack.getLeasedGuestIp());
            extActive = stack.isExternalAccessActive();
        }
        OcVmNetEndpoint ep = this.vmNetEndpoint;
        String ocUuid = (ep != null) ? ep.getLocalAddress() : null;
        boolean lanActive = (ep != null && ep.isActive());
        return new NetworkDiagnostics(macStr, ipStr, ocUuid, net.isLinkUp(), lanActive, extActive);
    }

    /**
     * Returns live Sound Card telemetry (backend, playback/capture activity, and connected
     * Speaker/Microphone/Headphone counts) for Analyzer display, or {@code null} when no Sound Card
     * is installed or attached to this VM.
     */
    public AudioDiagnostics getAudioDiagnostics() {
        UsbAudioDevice usb = this.usbAudioDevice;
        VirtioSoundDevice vsnd = this.virtioSoundDevice;
        PciAc97AudioDevice ac97 = this.pciAc97AudioDevice;
        PciHdaAudioDevice hda = this.pciHdaAudioDevice;
        IsaSb16AudioDevice sb16 = this.isaSb16AudioDevice;
        AudioHostChannel ch = this.audioHostChannel;
        SoundCardEnvironment env = this.attachedSoundCardEnv;
        if (env == null && hasSoundCardComponent()) {
            env = findSoundCardEnvironment();
        }
        if (usb == null && vsnd == null && ac97 == null && hda == null && sb16 == null && env == null) {
            return null;
        }
        AudioHardwareMode configuredMode = (env != null) ? env.getHardwareMode() : this.activeAudioHardwareMode;
        if (configuredMode == null) {
            configuredMode = AudioHardwareMode.AUTO;
        }
        String backend;
        boolean ready;
        if (usb != null) {
            backend = "UAC 1.0 (USB Port 3)";
            ready = true;
        } else if (ac97 != null) {
            backend = "PCI Intel AC'97 (Slot 11)";
            ready = true;
        } else if (hda != null) {
            backend = "PCI Intel HDA (Slot 11)";
            ready = true;
        } else if (sb16 != null) {
            backend = (this.pciHost != null) ? "ISA SB16 (0x220 / MMIO)" : "ISA SB16 (MMIO IRQ 21)";
            ready = true;
        } else if (vsnd != null) {
            if (configuredMode == AudioHardwareMode.PCI_AC97 || configuredMode == AudioHardwareMode.PCI_HDA) {
                backend = "VirtIO-Sound (MMIO; " + configuredMode.getShortLabel() + " requires EDK II)";
            } else {
                backend = "VirtIO-Sound (MMIO)";
            }
            ready = true;
        } else {
            if (configuredMode == AudioHardwareMode.AUTO || configuredMode == AudioHardwareMode.VIRTIO_SND) {
                backend = "Reboot required for VirtIO-Sound";
            } else {
                backend = "Reboot required for " + configuredMode.getShortLabel();
            }
            ready = false;
        }
        boolean pb = ch != null && !ch.isClosed()
            && !ch.isPlaybackDtxIdle()
            && (ch.isPlaybackActive() || ch.availablePlaybackFrames() > 0);
        boolean cap = ch != null && !ch.isClosed() && ch.isCaptureActive();
        int spkCount = (env != null) ? env.findReachableSpeakers().size() : 0;
        int micCount = (env != null) ? env.findReachableMicrophones().size() : 0;
        int hpCount = (env != null) ? AudioServerManager.getPairedHeadphoneCount(env.getAudioNodeUuid()) : 0;
        return new AudioDiagnostics(backend, ready, pb, cap, spkCount, micCount, hpCount);
    }

    public FramebufferDevice getFramebuffer() {
        return framebuffer;
    }

    public VirtioInputDevice getVirtioInput() {
        return virtioInput;
    }

    public VirtioInputDevice getVirtioInputPointer() {
        return virtioInputPointer;
    }

    public boolean isPendingVirtioInputFlush() {
        return pendingVirtioInputFlush;
    }

    public int getPendingConsolePasteBytes() {
        synchronized (pasteQueueLock) {
            return pendingConsolePasteCount;
        }
    }

    public int getPendingPixelPasteChars() {
        synchronized (pasteQueueLock) {
            return pendingPixelPasteCount;
        }
    }

    public boolean isConsoleBracketedPasteOpen() {
        synchronized (pasteQueueLock) {
            return consoleBracketedPasteOpen;
        }
    }

    public VirtioGpuDevice getVirtioGpu() {
        return virtioGpu;
    }

    public GfxAccelDevice getGfxAccel() {
        return hasGraphicsAccelerator() ? gfxAccel : null;
    }

    public VirtioGfxChannelDevice getVirtioGfxChannel() {
        return (hasGraphicsAccelerator() && virtioGfxChannel != null && virtioGfxChannel.isPortAvailable())
            ? virtioGfxChannel
            : null;
    }

    /** Returns the underlying bus-registered {@link GfxAccelDevice} regardless of card presence. */
    public GfxAccelDevice getRegisteredGfxAccel() {
        return gfxAccel;
    }

    /** Returns the underlying bus-registered {@link VirtioGfxChannelDevice} regardless of card presence. */
    public VirtioGfxChannelDevice getRegisteredVirtioGfxChannel() {
        return virtioGfxChannel;
    }

    public boolean hasGraphicsAccelerator() {
        return gfxAccel != null && gfxAccel.isHardwareEnabled();
    }

    public VirtioOcBridgeDevice getVirtioOcBridge() {
        return hasOcBridge() ? virtioOcBridge : null;
    }

    /** Returns the underlying bus-registered {@link VirtioOcBridgeDevice} regardless of card presence. */
    public VirtioOcBridgeDevice getRegisteredVirtioOcBridge() {
        return virtioOcBridge;
    }

    public boolean hasOcBridge() {
        return virtioOcBridge != null && virtioOcBridge.isPortAvailable();
    }

    public AudioHostChannel getAudioHostChannel() {
        return audioHostChannel;
    }

    public UsbAudioDevice getUsbAudioDevice() {
        return usbAudioDevice;
    }

    public VirtioSoundDevice getVirtioSoundDevice() {
        return virtioSoundDevice;
    }

    public PciAc97AudioDevice getPciAc97AudioDevice() {
        return pciAc97AudioDevice;
    }

    public PciHdaAudioDevice getPciHdaAudioDevice() {
        return pciHdaAudioDevice;
    }

    public IsaSb16AudioDevice getIsaSb16AudioDevice() {
        return isaSb16AudioDevice;
    }

    public AudioHardwareMode getActiveAudioHardwareMode() {
        return activeAudioHardwareMode;
    }

    public boolean hasSoundCardAudio() {
        return audioHostChannel != null && (usbAudioDevice != null || virtioSoundDevice != null
            || pciAc97AudioDevice != null
            || pciHdaAudioDevice != null
            || isaSb16AudioDevice != null);
    }

    public TileEntityScreenT4 getAttachedScreenT4() {
        IScreenT4Host cur = attachedScreenT4;
        if (cur == null) {
            return null;
        }
        IScreenT4Host resolved = cur.resolveHost();
        return (resolved instanceof TileEntityScreenT4) ? (TileEntityScreenT4) resolved : null;
    }

    public IScreenT4Host getAttachedScreenT4Host() {
        IScreenT4Host cur = attachedScreenT4;
        return (cur != null) ? cur.resolveHost() : null;
    }

    public List<IScreenT4Host> getMirroredScreenT4Hosts() {
        return mirroredScreenT4Hosts;
    }

    public List<IScreenT4Host> getActiveScreenT4Hosts() {
        return activeScreenT4Hosts;
    }

    protected OcInternetAccessPolicy createInternetAccessPolicy() {
        return new OcInternetAccessPolicy(machine);
    }

    public boolean isNativeAccelerated() {
        return nativeSession != null && nativeSession.isOpen();
    }

    public boolean isNativeJitActive() {
        return nativeSession != null && nativeSession.isOpen() && nativeSession.isJitActive();
    }

    public ExecutionMode getExecutionMode() {
        return activeExecutionMode;
    }

    /**
     * Returns a thread-safe snapshot of this machine's active execution engine, fallback reason (if any),
     * guest state, rolling MIPS, and TCG-JIT vs C-interpreter fallback counters.
     */
    public ExecutionDiagnostics getExecutionDiagnostics() {
        return getExecutionDiagnosticsAt(System.nanoTime());
    }

    ExecutionDiagnostics getExecutionDiagnosticsAt(long nowNanos) {
        NativeExecutionSession session = this.nativeSession;
        synchronized (telemetryLock) {
            if (session != null && session.isOpen()) {
                refreshNativeTelemetryLocked(session);
            }
            long sumSteps = 0L;
            long sumNanos = 0L;
            if (activeSliceCount > 0) {
                for (int i = 0; i < activeSliceCount; i++) {
                    sumSteps += activeSliceSteps[i];
                    sumNanos += activeSliceNanos[i];
                }
            } else {
                for (int i = 0; i < recentSliceCount; i++) {
                    sumSteps += recentSliceSteps[i];
                    sumNanos += recentSliceNanos[i];
                }
            }
            double recentMips = (sumSteps > 0L && sumNanos > 0L) ? ((double) sumSteps * 1000.0) / (double) sumNanos
                : 0.0;

            double dutyPct = 0.0;
            if (dutySliceCount > 0) {
                int oldestPos = (dutySliceCount < DUTY_WINDOW) ? 0 : dutySliceIndex;
                int newestPos = (dutySliceIndex + DUTY_WINDOW - 1) % DUTY_WINDOW;
                long oldestStart = dutySliceStarts[oldestPos];
                long newestEnd = dutySliceEnds[newestPos];
                long sumActive = 0L;
                for (int i = 0; i < dutySliceCount; i++) {
                    sumActive += dutySliceActiveNanos[i];
                }
                long wallEnd = (nowNanos > newestEnd) ? nowNanos : newestEnd;
                long wallSpan = wallEnd - oldestStart;
                if (wallSpan < sumActive) {
                    wallSpan = sumActive;
                }
                if (wallSpan > 0L && sumActive > 0L) {
                    dutyPct = Math.max(0.0, Math.min(100.0, ((double) sumActive * 100.0) / (double) wallSpan));
                }
            }

            return new ExecutionDiagnostics(
                activeExecutionMode,
                activeFallbackReason,
                linuxMode,
                isUefiActive(),
                edk2Mode,
                recentMips,
                dutyPct,
                totalStepsExecuted,
                cachedJitExecSteps,
                cachedJitFallbackSteps,
                cachedJitVmExitSteps,
                cachedJitTbCount,
                cachedJitFlushCount);
        }
    }

    private void resetTelemetry() {
        synchronized (telemetryLock) {
            for (int i = 0; i < TELEMETRY_WINDOW; i++) {
                activeSliceSteps[i] = 0L;
                activeSliceNanos[i] = 0L;
                recentSliceSteps[i] = 0L;
                recentSliceNanos[i] = 0L;
            }
            activeSliceIndex = 0;
            activeSliceCount = 0;
            recentSliceIndex = 0;
            recentSliceCount = 0;
            for (int i = 0; i < DUTY_WINDOW; i++) {
                dutySliceStarts[i] = 0L;
                dutySliceEnds[i] = 0L;
                dutySliceActiveNanos[i] = 0L;
            }
            dutySliceIndex = 0;
            dutySliceCount = 0;
            totalStepsExecuted = 0L;
            cachedJitExecSteps = 0L;
            cachedJitFallbackSteps = 0L;
            cachedJitVmExitSteps = 0L;
            cachedJitTbCount = 0;
            cachedJitFlushCount = 0L;
        }
    }

    private void updateExecutionModeState(ExecutionMode mode, String fallbackReason) {
        synchronized (telemetryLock) {
            this.activeExecutionMode = mode;
            this.activeFallbackReason = fallbackReason;
        }
    }

    private void refreshNativeTelemetryLocked(NativeExecutionSession session) {
        if (session == null || !session.isOpen()) {
            return;
        }
        boolean jitActive = session.isJitActive();
        cachedJitExecSteps = session.getJitExecSteps();
        cachedJitFallbackSteps = session.getJitFallbackSteps();
        cachedJitVmExitSteps = session.getJitVmExitSteps();
        cachedJitTbCount = session.getJitCompiledBlocks();
        cachedJitFlushCount = session.getJitFlushCount();
        if (jitActive) {
            activeExecutionMode = ExecutionMode.TCG_JIT;
            activeFallbackReason = null;
        } else {
            activeExecutionMode = ExecutionMode.C_INTERPRETER;
            activeFallbackReason = OcRiscVConfig.enableNativeJit ? "JIT mmap/init unavailable"
                : "config enableNativeJit=false";
        }
    }

    void recordSliceTelemetry(long stepsInSlice, long sliceStartNanos, long sliceEndNanos, long diskSyncNanos) {
        long elapsedNanos = Math.max(0L, sliceEndNanos - sliceStartNanos);
        long pureCpuNanos = Math.max(1L, elapsedNanos - Math.max(0L, diskSyncNanos));
        NativeExecutionSession session = this.nativeSession;
        synchronized (telemetryLock) {
            if (stepsInSlice > 0L) {
                totalStepsExecuted += stepsInSlice;
                if (elapsedNanos > 0L) {
                    recentSliceSteps[recentSliceIndex] = stepsInSlice;
                    recentSliceNanos[recentSliceIndex] = pureCpuNanos;
                    recentSliceIndex = (recentSliceIndex + 1) % TELEMETRY_WINDOW;
                    if (recentSliceCount < TELEMETRY_WINDOW) {
                        recentSliceCount++;
                    }
                    // Only busy slices (>= 100k steps) feed the active MIPS window so tiny idle
                    // WFI timer wakeups never drag reported JIT speed down to ~20 MIPS.
                    if (stepsInSlice >= ACTIVE_SLICE_MIN_STEPS) {
                        activeSliceSteps[activeSliceIndex] = stepsInSlice;
                        activeSliceNanos[activeSliceIndex] = pureCpuNanos;
                        activeSliceIndex = (activeSliceIndex + 1) % TELEMETRY_WINDOW;
                        if (activeSliceCount < TELEMETRY_WINDOW) {
                            activeSliceCount++;
                        }
                    }
                    dutySliceStarts[dutySliceIndex] = sliceStartNanos;
                    dutySliceEnds[dutySliceIndex] = sliceEndNanos;
                    dutySliceActiveNanos[dutySliceIndex] = elapsedNanos;
                    dutySliceIndex = (dutySliceIndex + 1) % DUTY_WINDOW;
                    if (dutySliceCount < DUTY_WINDOW) {
                        dutySliceCount++;
                    }
                }
            }
            if (session != null && session.isOpen()) {
                refreshNativeTelemetryLocked(session);
            }
        }
    }

    void recordSecondaryHartSteps(long stepsInSlice) {
        if (stepsInSlice <= 0L) {
            return;
        }
        synchronized (telemetryLock) {
            totalStepsExecuted += stepsInSlice;
        }
    }

    private void closeNativeSession() {
        if (framebuffer != null) {
            framebuffer.detachNativeSession();
        }
        if (cpu != null && cpu.getRam() != null) {
            cpu.getRam()
                .detachNativeHandle();
        }
        NativeExecutionSession session = this.nativeSession;
        if (session != null) {
            session.close();
            this.nativeSession = null;
        }
        this.pendingVirtioInputFlush = false;
    }

    private void syncCpuToNativeIfActive() {
        syncAllHartsToNativeIfActive();
    }

    private void syncAllHartsToNativeIfActive() {
        NativeExecutionSession session = this.nativeSession;
        RiscVCpu[] arr = this.harts;
        if (session == null || !session.isOpen() || arr == null) {
            return;
        }
        int count = Math.min(this.numHarts, arr.length);
        for (int h = 0; h < count; h++) {
            RiscVCpu hCpu = arr[h];
            if (hCpu != null) {
                session.pushHartStateToNative(h, hCpu);
                session.setHartState(h, hartStates[h]);
            }
        }
        if (clint != null) {
            session.syncMachineClintAnchor(clint.getMtime(), true);
        }
    }

    private void pullCpuFromNativeIfActive() {
        pullAllHartsFromNativeIfActive();
    }

    private void pullAllHartsFromNativeIfActive() {
        NativeExecutionSession session = this.nativeSession;
        RiscVCpu[] arr = this.harts;
        if (session == null || !session.isOpen() || arr == null) {
            return;
        }
        int count = Math.min(this.numHarts, arr.length);
        for (int h = 0; h < count; h++) {
            RiscVCpu hCpu = arr[h];
            if (hCpu != null) {
                session.pullHartStateFromNative(h, hCpu);
            }
        }
        if (clint != null) {
            long live = session.getMachineLiveMtime();
            if (live >= 0L) {
                clint.syncMtimeFloor(live);
            }
        }
    }

    private int detectCpuTier() {
        if (machine == null || machine.host() == null) {
            return 3;
        }
        int bestTier = -1;
        try {
            Iterable<ItemStack> components = machine.host()
                .internalComponents();
            if (components != null) {
                for (ItemStack stack : components) {
                    if (stack == null) {
                        continue;
                    }
                    Item driver = Driver.driverFor(stack);
                    if (driver instanceof Processor) {
                        int tier = driver.tier(stack) + 1;
                        if (tier > bestTier) {
                            bestTier = tier;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return (bestTier > 0) ? bestTier : 3;
    }

    private int resolveRequestedHarts(int explicitOverride) {
        if (!OcRiscVConfig.enableNativeAccelerator || !NativeLoader.isAvailable()) {
            return 1;
        }
        if (explicitOverride > 0) {
            return clampInt(explicitOverride, 1, NativeCpuBridge.MAX_HARTS);
        }
        int testOverride = this.smpHartsOverride;
        if (testOverride > 0) {
            return clampInt(testOverride, 1, NativeCpuBridge.MAX_HARTS);
        }
        if (machine != null && Proxy.isProxyClass(machine.getClass()) && OcRiscVConfig.smpHarts == 0) {
            return 1;
        }
        return OcRiscVConfig.resolveSmpHarts(detectCpuTier());
    }

    private void resetSecondaryHartsStopped() {
        RiscVCpu[] arr = this.harts;
        int count = (arr != null) ? Math.min(this.numHarts, arr.length) : 0;
        synchronized (hartLifecycleLock) {
            hartStates[0] = NativeCpuBridge.HART_STATE_STARTED;
            for (int h = 1; h < NativeCpuBridge.MAX_HARTS; h++) {
                hartStates[h] = NativeCpuBridge.HART_STATE_STOPPED;
            }
        }
        for (int h = 1; h < count; h++) {
            RiscVCpu hCpu = arr[h];
            if (hCpu != null) {
                hCpu.reset(RamMemory.RAM_BASE);
                hCpu.getCsrs()
                    .setHartId(h);
                if (clint != null) {
                    clint.attachHartCsrs(h, hCpu.getCsrs());
                }
                if (plic != null) {
                    plic.updateHartCsrs(h, hCpu.getCsrs());
                }
            }
        }
    }

    void unparkHart(int hartId) {
        if (hartId < 0 || hartId >= hartThreads.length) {
            return;
        }
        Thread t = hartThreads[hartId];
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    /**
     * Updates the lock-free cached {@link Machine#isPaused()} state read by decoupled background
     * hart threads (never call from a hart thread).
     */
    public void setCachedMachinePaused(boolean paused) {
        this.cachedMachinePaused = paused;
        VirtioOcBridgeDevice bridge = this.virtioOcBridge;
        if (bridge != null) {
            bridge.setCachedMachineState(this.cachedMachineRunning, paused);
        }
    }

    /** Returns the lock-free cached {@link Machine#isPaused()} flag. */
    public boolean isCachedMachinePaused() {
        return this.cachedMachinePaused;
    }

    /**
     * Updates both lock-free cached {@link Machine#isRunning()} and {@link Machine#isPaused()}
     * states on non-hart threads, propagating to {@link VirtioOcBridgeDevice} when attached.
     */
    public void setCachedMachineState(boolean running, boolean paused) {
        this.cachedMachineRunning = running;
        this.cachedMachinePaused = paused;
        VirtioOcBridgeDevice bridge = this.virtioOcBridge;
        if (bridge != null) {
            bridge.setCachedMachineState(running, paused);
        }
    }

    /**
     * Non-blocking early stop hint signaling all decoupled hart daemon threads to exit immediately
     * without joining or waiting. Safe to call from high-priority server ticks as soon as
     * OpenComputers marks the {@link Machine} {@code Stopping}/{@code Stopped}.
     */
    public void signalStopNonBlocking() {
        AtomicBoolean token = this.activeHartStopToken;
        if (token != null) {
            token.set(true);
        }
        this.stopAllHartsRequested = true;
        NativeExecutionSession session = this.nativeSession;
        int count = Math.min(this.numHarts, this.hartThreads.length);
        if (session != null && session.isOpen()) {
            for (int h = 0; h < count; h++) {
                session.setHartAsyncFlags(h, NativeCpuBridge.EXIT_FLAG_STOP);
            }
        }
        for (int h = 0; h < this.hartThreads.length; h++) {
            Thread t = this.hartThreads[h];
            if (t != null) {
                LockSupport.unpark(t);
            }
        }
        synchronized (safepointMonitor) {
            pauseAllHartsRequested = false;
            safepointMonitor.notifyAll();
        }
    }

    /**
     * Cooperatively pauses all active background vCPU hart daemon threads at a clean safepoint
     * (reentrant). Used by snapshot save, teardown, and diagnostics inspection.
     */
    public void pauseAllHarts() {
        Thread[] snapshot;
        boolean needWait;
        Thread self = Thread.currentThread();
        synchronized (hartLifecycleLock) {
            pauseNestingDepth++;
            boolean firstPause = (pauseNestingDepth == 1);
            if (firstPause) {
                pauseOwnerThread = self;
                synchronized (safepointMonitor) {
                    pauseAllHartsRequested = true;
                }
            }
            needWait = firstPause || (self != pauseOwnerThread);
            snapshot = new Thread[numHarts];
            NativeExecutionSession session = this.nativeSession;
            for (int h = 0; h < numHarts; h++) {
                snapshot[h] = hartThreads[h];
                if (firstPause) {
                    if (session != null && session.isOpen()) {
                        session.setHartAsyncFlags(h, NativeCpuBridge.EXIT_FLAG_PAUSE);
                    }
                    if (snapshot[h] != null) {
                        LockSupport.unpark(snapshot[h]);
                    }
                }
            }
        }
        if (!needWait) {
            return;
        }
        long deadlineNanos = System.nanoTime() + (HART_PAUSE_TIMEOUT_MILLIS * 1_000_000L);
        synchronized (safepointMonitor) {
            while (System.nanoTime() < deadlineNanos) {
                boolean allPaused = true;
                for (int h = 0; h < snapshot.length; h++) {
                    Thread t = snapshot[h];
                    if (t != null && t != self && t.isAlive() && hartAtSafepoint.get(h) == 0) {
                        allPaused = false;
                        LockSupport.unpark(t);
                    }
                }
                if (allPaused) {
                    break;
                }
                try {
                    safepointMonitor.wait(2L);
                } catch (InterruptedException e) {
                    Thread.currentThread()
                        .interrupt();
                    break;
                }
            }
        }
    }

    /** Resumes background vCPU hart daemon threads paused by {@link #pauseAllHarts()}. */
    public void resumeAllHarts() {
        synchronized (hartLifecycleLock) {
            if (pauseNestingDepth <= 0) {
                return;
            }
            pauseNestingDepth--;
            if (pauseNestingDepth > 0) {
                return;
            }
            pauseOwnerThread = null;
            NativeExecutionSession session = this.nativeSession;
            synchronized (safepointMonitor) {
                pauseAllHartsRequested = false;
                for (int h = 0; h < numHarts; h++) {
                    if (session != null && session.isOpen()) {
                        session.clearHartAsyncFlags(h, NativeCpuBridge.EXIT_FLAG_PAUSE);
                    }
                    Thread t = hartThreads[h];
                    if (t != null) {
                        LockSupport.unpark(t);
                    }
                }
                safepointMonitor.notifyAll();
            }
        }
    }

    private static boolean waitForHartsToExit(Thread[] toJoin, Thread self, long deadlineNanos) {
        if (toJoin == null) {
            return true;
        }
        for (int h = 0; h < toJoin.length; h++) {
            Thread t = toJoin[h];
            if (t == null || t == self || !t.isAlive()) {
                continue;
            }
            long remNanos = deadlineNanos - System.nanoTime();
            if (remNanos <= 0L) {
                break;
            }
            long remMs = remNanos / 1_000_000L;
            int remSubNs = (int) (remNanos % 1_000_000L);
            try {
                t.join(remMs, remSubNs);
            } catch (InterruptedException e) {
                Thread.currentThread()
                    .interrupt();
                break;
            }
        }
        for (int h = 0; h < toJoin.length; h++) {
            Thread t = toJoin[h];
            if (t != null && t != self && t.isAlive()) {
                return false;
            }
        }
        return true;
    }

    private static String formatThreadStackTrace(Thread t) {
        if (t == null) {
            return "<null>";
        }
        StackTraceElement[] st = t.getStackTrace();
        StringBuilder sb = new StringBuilder(256);
        sb.append(t.getName())
            .append(" [state=")
            .append(t.getState())
            .append(']');
        int limit = Math.min(st.length, 16);
        for (int i = 0; i < limit; i++) {
            sb.append("\n    at ")
                .append(st[i]);
        }
        if (st.length > limit) {
            sb.append("\n    ... ")
                .append(st.length - limit)
                .append(" more");
        }
        return sb.toString();
    }

    private void stopAndJoinAllHartThreads() {
        Thread[] toJoin;
        synchronized (hartLifecycleLock) {
            AtomicBoolean token = this.activeHartStopToken;
            if (token != null) {
                token.set(true);
            }
            stopAllHartsRequested = true;
            synchronized (safepointMonitor) {
                pauseAllHartsRequested = false;
                safepointMonitor.notifyAll();
            }
            toJoin = new Thread[hartThreads.length];
            NativeExecutionSession session = this.nativeSession;
            for (int h = 0; h < hartThreads.length; h++) {
                toJoin[h] = hartThreads[h];
                if (session != null && session.isOpen() && h < numHarts) {
                    session.setHartAsyncFlags(h, NativeCpuBridge.EXIT_FLAG_STOP);
                }
                if (toJoin[h] != null) {
                    LockSupport.unpark(toJoin[h]);
                }
            }
        }
        Thread self = Thread.currentThread();
        long startNanos = System.nanoTime();
        long softDeadlineNanos = startNanos + (HART_JOIN_SOFT_TIMEOUT_MILLIS * 1_000_000L);
        long hardDeadlineNanos = startNanos + (HART_JOIN_HARD_TIMEOUT_MILLIS * 1_000_000L);
        boolean allExited = waitForHartsToExit(toJoin, self, softDeadlineNanos);
        if (!allExited) {
            NativeExecutionSession session = this.nativeSession;
            for (int h = 0; h < toJoin.length; h++) {
                Thread t = toJoin[h];
                if (t != null && t != self && t.isAlive()) {
                    if (session != null && session.isOpen() && h < numHarts) {
                        session.setHartAsyncFlags(h, NativeCpuBridge.EXIT_FLAG_STOP);
                    }
                    OcRiscVMod.LOG.warn(
                        "RISC-V VM {} hart {} did not exit within {} ms; interrupting & re-unparking:\n{}",
                        Integer.valueOf(vmInstanceId),
                        Integer.valueOf(h),
                        Long.valueOf(HART_JOIN_SOFT_TIMEOUT_MILLIS),
                        formatThreadStackTrace(t));
                    LockSupport.unpark(t);
                    t.interrupt();
                }
            }
            allExited = waitForHartsToExit(toJoin, self, hardDeadlineNanos);
        }
        synchronized (hartLifecycleLock) {
            boolean anyStillAlive = false;
            for (int h = 0; h < hartThreads.length; h++) {
                Thread t = toJoin[h];
                if (hartThreads[h] == t && (t == null || !t.isAlive())) {
                    hartThreads[h] = null;
                    hartAtSafepoint.set(h, 0);
                } else if (t != null && t != self && t.isAlive()) {
                    anyStillAlive = true;
                    OcRiscVMod.LOG.error(
                        "RISC-V VM {} hart {} still alive after {} ms hard stop deadline; keeping STOP flags asserted:\n{}",
                        Integer.valueOf(vmInstanceId),
                        Integer.valueOf(h),
                        Long.valueOf(HART_JOIN_HARD_TIMEOUT_MILLIS),
                        formatThreadStackTrace(t));
                }
            }
            // NEVER clear stopAllHartsRequested / activeHartStopToken / EXIT_FLAG_STOP here while
            // stopping (and especially never while any old hart thread is still alive). Stop flags
            // are only reset when starting a fresh run after confirming zero live old harts.
            if (!anyStillAlive) {
                synchronized (safepointMonitor) {
                    pauseAllHartsRequested = false;
                }
                pauseNestingDepth = 0;
                pauseOwnerThread = null;
                backgroundShutdownInProgress = false;
                pendingBackgroundResult = null;
            }
        }
    }

    private boolean resetHartStopStateIfNoLiveHartsLocked() {
        for (int h = 0; h < hartThreads.length; h++) {
            Thread t = hartThreads[h];
            if (t != null) {
                if (t.isAlive()) {
                    return false;
                }
                hartThreads[h] = null;
                hartAtSafepoint.set(h, 0);
            }
        }
        this.activeHartStopToken = new AtomicBoolean(false);
        this.stopAllHartsRequested = false;
        NativeExecutionSession session = this.nativeSession;
        if (session != null && session.isOpen()) {
            for (int h = 0; h < numHarts; h++) {
                session.clearHartAsyncFlags(h, NativeCpuBridge.EXIT_FLAG_STOP | NativeCpuBridge.EXIT_FLAG_PAUSE);
            }
        }
        synchronized (safepointMonitor) {
            pauseAllHartsRequested = false;
        }
        pauseNestingDepth = 0;
        pauseOwnerThread = null;
        backgroundShutdownInProgress = false;
        pendingBackgroundResult = null;
        return true;
    }

    private void ensureHartThreadStartedLocked(final int hartId) {
        final AtomicBoolean stopToken = this.activeHartStopToken;
        if (hartId < 0 || hartId >= numHarts || stopAllHartsRequested || stopToken == null || stopToken.get()) {
            return;
        }
        Thread existing = hartThreads[hartId];
        if (existing != null && existing.isAlive()) {
            return;
        }
        hartAtSafepoint.set(hartId, 0);
        Thread worker = new Thread(new Runnable() {

            @Override
            public void run() {
                runHartDaemonLoop(hartId, stopToken);
            }
        }, "oc-riscv-hart-" + vmInstanceId + "-" + hartId);
        worker.setDaemon(true);
        hartThreads[hartId] = worker;
        worker.start();
    }

    private void ensureActiveHartThreadsStarted() {
        synchronized (hartLifecycleLock) {
            AtomicBoolean token = this.activeHartStopToken;
            if (stopAllHartsRequested || token == null || token.get()) {
                if (!resetHartStopStateIfNoLiveHartsLocked()) {
                    return;
                }
            }
            ensureHartThreadStartedLocked(0);
            for (int h = 1; h < numHarts; h++) {
                if (hartStates[h] == NativeCpuBridge.HART_STATE_STARTED) {
                    ensureHartThreadStartedLocked(h);
                }
            }
        }
    }

    private void ensureSecondaryStartedHartThreads() {
        if (numHarts <= 1) {
            return;
        }
        synchronized (hartLifecycleLock) {
            AtomicBoolean token = this.activeHartStopToken;
            if (stopAllHartsRequested || token == null || token.get()) {
                return;
            }
            for (int h = 1; h < numHarts; h++) {
                if (hartStates[h] == NativeCpuBridge.HART_STATE_STARTED) {
                    ensureHartThreadStartedLocked(h);
                }
            }
        }
    }

    private void checkHartSafepoint(int hartId, AtomicBoolean stopToken) {
        if (!pauseAllHartsRequested || stopAllHartsRequested || (stopToken != null && stopToken.get())) {
            return;
        }
        parkHartSafely(hartId, 0L, stopToken);
    }

    private void parkHartSafely(int hartId, long parkNanos, AtomicBoolean stopToken) {
        synchronized (safepointMonitor) {
            hartAtSafepoint.set(hartId, 1);
            if (pauseAllHartsRequested) {
                safepointMonitor.notifyAll();
            }
        }
        try {
            boolean stopped = stopAllHartsRequested || (stopToken != null && stopToken.get());
            if (parkNanos > 0L && !stopped && !pauseAllHartsRequested) {
                LockSupport.parkNanos(parkNanos);
            }
            while (pauseAllHartsRequested && !stopAllHartsRequested && (stopToken == null || !stopToken.get())) {
                NativeExecutionSession s = this.nativeSession;
                if (s != null && s.isOpen()) {
                    s.pollHartAsyncSelf(hartId);
                }
                LockSupport.parkNanos(1_000_000L);
            }
        } finally {
            synchronized (safepointMonitor) {
                while (pauseAllHartsRequested && !stopAllHartsRequested && (stopToken == null || !stopToken.get())) {
                    safepointMonitor.notifyAll();
                    try {
                        safepointMonitor.wait(1L);
                    } catch (InterruptedException e) {
                        Thread.currentThread()
                            .interrupt();
                        break;
                    }
                    NativeExecutionSession s = this.nativeSession;
                    if (s != null && s.isOpen()) {
                        s.pollHartAsyncSelf(hartId);
                    }
                }
                hartAtSafepoint.set(hartId, 0);
            }
        }
    }

    private final class ArchitectureSmpHost implements SbiHandler.SmpHost {

        @Override
        public int getNumHarts() {
            return numHarts;
        }

        @Override
        public long hartStart(int callingHart, long targetHartId, long startAddr, long opaque) {
            int count = numHarts;
            if (targetHartId < 0L || targetHartId >= count) {
                return SbiHandler.SBI_ERR_INVALID_PARAM;
            }
            int hid = (int) targetHartId;
            RiscVCpu[] arr = harts;
            if (arr == null || hid >= arr.length || arr[hid] == null || arr[0] == null) {
                return SbiHandler.SBI_ERR_FAILED;
            }
            RamMemory ram = arr[0].getRam();
            boolean validAddr = (ram != null
                && Long.compareUnsigned(startAddr - ram.getBaseAddress(), ram.getSizeBytes()) < 0)
                || (pflash0 != null
                    && Long.compareUnsigned(startAddr - pflash0.getBaseAddress(), pflash0.getSize()) < 0);
            if (startAddr == 0L || !validAddr) {
                return SbiHandler.SBI_ERR_INVALID_ADDRESS;
            }
            NativeExecutionSession session = nativeSession;
            if (session == null || !session.isOpen()) {
                return SbiHandler.SBI_ERR_NOT_SUPPORTED;
            }
            synchronized (hartLifecycleLock) {
                if (hartStates[hid] == NativeCpuBridge.HART_STATE_STARTED) {
                    return SbiHandler.SBI_ERR_ALREADY_AVAILABLE;
                }
                if (hartStates[hid] != NativeCpuBridge.HART_STATE_STOPPED) {
                    return SbiHandler.SBI_ERR_ALREADY_AVAILABLE;
                }
                RiscVCpu target = arr[hid];
                CsrFile bspCsrs = arr[0].getCsrs();
                target.reset(startAddr);
                target.setPrivilege(RiscVCpu.PRIV_S);
                target.setHostSbiEnabled(true);
                target.setReg(RiscVCpu.REG_A0, (long) hid);
                target.setReg(RiscVCpu.REG_A1, opaque);
                CsrFile tCsrs = target.getCsrs();
                tCsrs.setHartId(hid);
                tCsrs.setMisa(bspCsrs.getMisa());
                tCsrs.setSatp(0L);
                tCsrs.setMstatus(0x8000_000A_0000_6000L);
                tCsrs.setMie(0L);
                tCsrs.setMip(0L);
                long sc = bspCsrs.getScounteren();
                long mc = bspCsrs.getMcounteren();
                long ed = bspCsrs.getMedeleg();
                long id = bspCsrs.getMideleg();
                tCsrs.setScounteren(sc != 0L ? sc : 0x2L);
                tCsrs.setMcounteren(mc != 0L ? mc : 0x7L);
                tCsrs.setMedeleg(ed != 0L ? ed : 0xB1FFL);
                tCsrs.setMideleg(id != 0L ? id : (CsrFile.MIP_SSIP | CsrFile.MIP_STIP | CsrFile.MIP_SEIP));
                if (clint != null) {
                    clint.attachHartCsrs(hid, tCsrs);
                }
                if (plic != null) {
                    plic.updateHartCsrs(hid, tCsrs);
                }
                session.clearHartAsyncFlags(
                    hid,
                    NativeCpuBridge.EXIT_FLAG_IRQ | NativeCpuBridge.EXIT_FLAG_SMC
                        | NativeCpuBridge.EXIT_FLAG_RFENCE
                        | NativeCpuBridge.EXIT_FLAG_VRAM_FLUSH);
                session.pushHartStateToNative(hid, target);
                hartStates[hid] = NativeCpuBridge.HART_STATE_STARTED;
                session.setHartState(hid, NativeCpuBridge.HART_STATE_STARTED);
                ensureHartThreadStartedLocked(hid);
                unparkHart(hid);
            }
            return SbiHandler.SBI_SUCCESS;
        }

        @Override
        public long hartStop(int callingHart) {
            if (callingHart < 0 || callingHart >= numHarts) {
                return SbiHandler.SBI_ERR_INVALID_PARAM;
            }
            synchronized (hartLifecycleLock) {
                hartStates[callingHart] = NativeCpuBridge.HART_STATE_STOPPED;
                NativeExecutionSession session = nativeSession;
                if (session != null && session.isOpen()) {
                    session.setHartState(callingHart, NativeCpuBridge.HART_STATE_STOPPED);
                }
            }
            return SbiHandler.SBI_SUCCESS;
        }

        @Override
        public long hartGetStatus(long targetHartId) {
            if (targetHartId < 0L || targetHartId >= numHarts) {
                return SbiHandler.SBI_ERR_INVALID_PARAM;
            }
            int st;
            synchronized (hartLifecycleLock) {
                st = hartStates[(int) targetHartId];
            }
            switch (st) {
                case NativeCpuBridge.HART_STATE_STARTED:
                    return SbiHandler.HSM_STATE_STARTED;
                case NativeCpuBridge.HART_STATE_START_PENDING:
                    return SbiHandler.HSM_STATE_START_PENDING;
                case NativeCpuBridge.HART_STATE_SUSPENDED:
                    return SbiHandler.HSM_STATE_SUSPENDED;
                case NativeCpuBridge.HART_STATE_STOPPED:
                default:
                    return SbiHandler.HSM_STATE_STOPPED;
            }
        }

        @Override
        public long hartSuspend(int callingHart, int suspendType, long resumeAddr, long opaque) {
            if (callingHart < 0 || callingHart >= numHarts) {
                return SbiHandler.SBI_ERR_INVALID_PARAM;
            }
            if ((suspendType & 0x8000_0000) != 0) {
                // Non-retentive power-down suspend not supported on QEMU virt platform.
                return SbiHandler.SBI_ERR_NOT_SUPPORTED;
            }
            if (suspendType != 0) {
                return SbiHandler.SBI_ERR_INVALID_PARAM;
            }
            NativeExecutionSession session = nativeSession;
            if (session != null && session.isOpen()) {
                synchronized (hartLifecycleLock) {
                    if (hartStates[callingHart] == NativeCpuBridge.HART_STATE_STARTED) {
                        hartStates[callingHart] = NativeCpuBridge.HART_STATE_SUSPENDED;
                        session.setHartState(callingHart, NativeCpuBridge.HART_STATE_SUSPENDED);
                    }
                }
                try {
                    AtomicBoolean stopToken = activeHartStopToken;
                    session.pollHartAsyncSelf(callingHart);
                    ClintDevice clintSusp = clint;
                    if (clintSusp != null) {
                        clintSusp.refreshHartIrqs(callingHart);
                    }
                    if (!session.hasHartPendingWakeupIrq(callingHart) && !stopAllHartsRequested
                        && (stopToken == null || !stopToken.get())) {
                        long parkNanos = (clintSusp != null) ? clintSusp.nextDeadlineNanos(callingHart, WFI_MAX_PARK_NANOS)
                            : WFI_MAX_PARK_NANOS;
                        parkNanos = capWfiParkNanosForAudio(callingHart, parkNanos);
                        if (parkNanos > 0L) {
                            parkHartSafely(callingHart, parkNanos, stopToken);
                        }
                        if (!stopAllHartsRequested && (stopToken == null || !stopToken.get()) && session.isOpen()) {
                            session.pollHartAsyncSelf(callingHart);
                            ClintDevice clintWake = clint;
                            if (clintWake != null) {
                                clintWake.refreshHartIrqs(callingHart);
                            }
                        }
                    }
                } finally {
                    synchronized (hartLifecycleLock) {
                        if (hartStates[callingHart] == NativeCpuBridge.HART_STATE_SUSPENDED) {
                            hartStates[callingHart] = NativeCpuBridge.HART_STATE_STARTED;
                            if (session.isOpen()) {
                                session.setHartState(callingHart, NativeCpuBridge.HART_STATE_STARTED);
                            }
                        }
                    }
                }
            }
            return SbiHandler.SBI_SUCCESS;
        }

        @Override
        public long sendIpi(int callingHart, long hartMask, long hartMaskBase) {
            int count = numHarts;
            RiscVCpu[] arr = harts;
            ClintDevice c = clint;
            if (c == null || arr == null) {
                return SbiHandler.SBI_ERR_FAILED;
            }
            if (hartMaskBase != -1L && (hartMaskBase < 0L || (hartMask != 0L && hartMaskBase >= count))) {
                return SbiHandler.SBI_ERR_INVALID_PARAM;
            }
            for (int h = 0; h < count; h++) {
                boolean selected = (hartMaskBase == -1L)
                    || (h >= hartMaskBase && (h - hartMaskBase) < 64L && ((hartMask >>> (int) (h - hartMaskBase)) & 1L) != 0L);
                if (selected && h < arr.length && arr[h] != null) {
                    c.setSbiIpi(h, true, arr[h].getCsrs());
                }
            }
            return SbiHandler.SBI_SUCCESS;
        }

        @Override
        public long remoteFenceI(int callingHart, long hartMask, long hartMaskBase) {
            return performRemoteFence(callingHart, hartMask, hartMaskBase, NativeCpuBridge.RFENCE_FENCE_I, 0L, 0L);
        }

        @Override
        public long remoteSfenceVma(int callingHart, long hartMask, long hartMaskBase, long startAddr, long size) {
            boolean full = (size == 0L || size == -1L || Long.compareUnsigned(size, 64L * 4096L) > 0);
            int rfMask = full ? NativeCpuBridge.RFENCE_SFENCE_VMA_ALL : NativeCpuBridge.RFENCE_SFENCE_VMA_VA;
            return performRemoteFence(callingHart, hartMask, hartMaskBase, rfMask, startAddr, size);
        }

        private long performRemoteFence(int callingHart, long hartMask, long hartMaskBase, int rfMask, long startAddr,
            long size) {
            int count = numHarts;
            NativeExecutionSession session = nativeSession;
            if (session == null || !session.isOpen()) {
                return SbiHandler.SBI_SUCCESS;
            }
            if (hartMaskBase != -1L && (hartMaskBase < 0L || (hartMask != 0L && hartMaskBase >= count))) {
                return SbiHandler.SBI_ERR_INVALID_PARAM;
            }
            long[] expectedSeq = new long[count];
            boolean anyRemote = false;
            for (int h = 0; h < count; h++) {
                boolean selected = (hartMaskBase == -1L)
                    || (h >= hartMaskBase && (h - hartMaskBase) < 64L && ((hartMask >>> (int) (h - hartMaskBase)) & 1L) != 0L);
                if (!selected) {
                    continue;
                }
                if (h == callingHart) {
                    session.enqueueHartRfence(h, rfMask, startAddr, size);
                    session.pollHartAsyncSelf(h);
                } else {
                    int st;
                    synchronized (hartLifecycleLock) {
                        st = hartStates[h];
                    }
                    if (st == NativeCpuBridge.HART_STATE_STOPPED) {
                        continue;
                    }
                    expectedSeq[h] = session.enqueueHartRfence(h, rfMask, startAddr, size);
                    unparkHart(h);
                    anyRemote = true;
                }
            }
            if (!anyRemote) {
                return SbiHandler.SBI_SUCCESS;
            }
            // Cooperative deadlock-free wait: continuously service our own inbound RFENCEs/SMCs
            // while waiting for target harts to acknowledge, and honor pauseAllHartsRequested
            // safepoints cleanly so pauseAllHarts() can never spin-wait on an RFENCE!
            AtomicBoolean stopToken = activeHartStopToken;
            int spins = 0;
            while (!stopAllHartsRequested && (stopToken == null || !stopToken.get()) && session.isOpen()) {
                session.pollHartAsyncSelf(callingHart);
                boolean allAcked = true;
                for (int h = 0; h < count; h++) {
                    long seq = expectedSeq[h];
                    if (seq <= 0L) {
                        continue;
                    }
                    if (session.getHartRfenceAckSeq(h) >= seq) {
                        expectedSeq[h] = 0L;
                        continue;
                    }
                    int st;
                    synchronized (hartLifecycleLock) {
                        st = hartStates[h];
                    }
                    if (st == NativeCpuBridge.HART_STATE_STOPPED) {
                        expectedSeq[h] = 0L;
                        continue;
                    }
                    unparkHart(h);
                    allAcked = false;
                }
                if (allAcked) {
                    break;
                }
                if (pauseAllHartsRequested && !stopAllHartsRequested && (stopToken == null || !stopToken.get())) {
                    checkHartSafepoint(callingHart, stopToken);
                    spins = 0;
                    continue;
                }
                spins++;
                if (spins < 64) {
                    // Tight low-latency spin (~1-2 us) before yielding to OS scheduler.
                } else if (spins < 256) {
                    Thread.yield();
                } else {
                    LockSupport.parkNanos(25_000L);
                }
            }
            return SbiHandler.SBI_SUCCESS;
        }
    }

    /** Marks this VM so its imminent {@link #save(NBTTagCompound)} writes a full external {@code .ocsnap}. */
    public void markPendingUnloadSnapshot() {
        this.pendingUnloadSnapshot = true;
    }

    public boolean isPendingUnloadSnapshot() {
        return pendingUnloadSnapshot;
    }

    boolean isSnapshotWrittenThisLifecycle() {
        return snapshotWrittenThisLifecycle;
    }

    boolean hasPendingExternalSnapshot() {
        return pendingExternalSnapshot != null;
    }

    boolean isEligibleForExternalSnapshotSave() {
        RiscVCpu localCpu = this.cpu;
        if (localCpu == null || !this.initialized
            || this.snapshotWrittenThisLifecycle
            || this.pendingExternalSnapshot != null) {
            return false;
        }
        UefiFirmware uefi = this.uefiFirmware;
        if (uefi != null && !uefi.isBootServicesExited()) {
            return false;
        }
        if (this.linuxMode || this.edk2Mode) {
            return true;
        }
        long allocatedRamBytes = (long) localCpu.getRam()
            .getAllocatedPageCount() * (long) RamMemory.PAGE_SIZE;
        return allocatedRamBytes > (long) MAX_INLINE_NBT_RAM_BYTES;
    }

    private boolean isQuiescingForShutdownOrUnload() {
        return this.snapshotWrittenThisLifecycle || this.pendingUnloadSnapshot || OcRiscVMod.isServerStopping();
    }

    private void initPlatform(RamMemory ram) {
        initPlatform(ram, 0);
    }

    private void initPlatform(RamMemory ram, int explicitHartCount) {
        stopAndJoinAllHartThreads();
        detachScreenT4Display(true);
        detachEdk2Devices(false);
        closeNativeSession();
        detachOcBridge();
        detachAudioDevices(false);
        closeVirtioBlocks();
        resetTelemetry();
        this.pendingVirtioInputFlush = false;
        int resolvedHarts = resolveRequestedHarts(explicitHartCount);
        if (!OcRiscVConfig.enableNativeAccelerator) {
            resolvedHarts = 1;
            updateExecutionModeState(ExecutionMode.JAVA_INTERPRETER, "config enableNativeAccelerator=false");
        } else if (!NativeLoader.isAvailable()) {
            resolvedHarts = 1;
            String loaderErr = NativeLoader.getLastError();
            updateExecutionModeState(
                ExecutionMode.JAVA_INTERPRETER,
                "NativeLoader error: " + (loaderErr != null ? loaderErr : "unavailable"));
        } else {
            NativeExecutionSession session = null;
            try {
                session = new NativeExecutionSession(ram.getBaseAddress(), ram.getSizeBytes(), resolvedHarts);
                session.setJitEnabled(OcRiscVConfig.enableNativeJit);
                this.nativeSession = session;
                ram.attachNativeSession(session);
                synchronized (telemetryLock) {
                    refreshNativeTelemetryLocked(session);
                }
            } catch (Throwable t) {
                resolvedHarts = 1;
                this.nativeSession = null;
                ram.detachNativeHandle();
                if (session != null) {
                    session.close();
                }
                OcRiscVMod.LOG
                    .warn("Failed to initialize native RV64GC session; falling back to pure Java: {}", t.toString());
                updateExecutionModeState(ExecutionMode.JAVA_INTERPRETER, "native session init failed: " + t.toString());
            }
        }
        this.numHarts = resolvedHarts;
        this.physicalBus = new PhysicalBus(ram);
        this.syscon = new SysconDevice();
        this.clint = new ClintDevice(resolvedHarts);
        this.plic = new PlicDevice(resolvedHarts);
        this.uart = new Uart16550Device(plic);
        this.virtioConsole = new VirtioConsoleDevice(ram, plic);
        this.virtioConsoleLastTx = false;
        this.sbiHandler = new SbiHandler(clint, uart);
        this.sbiHandler.setSmpHost(new ArchitectureSmpHost());
        this.uefiFirmware = null;
        this.consoleBridge = new OcConsoleBridge();
        this.virtioConsole.setSize(consoleBridge.getWidth(), consoleBridge.getHeight());
        wireConsoleAndUart();
        registerCoreDevices();

        RiscVCpu[] hartArr = new RiscVCpu[resolvedHarts];
        synchronized (hartLifecycleLock) {
            for (int h = 0; h < NativeCpuBridge.MAX_HARTS; h++) {
                hartStates[h] = (h == 0) ? NativeCpuBridge.HART_STATE_STARTED : NativeCpuBridge.HART_STATE_STOPPED;
            }
        }
        for (int h = 0; h < resolvedHarts; h++) {
            hartArr[h] = new RiscVCpu(physicalBus);
            hartArr[h].getCsrs()
                .setHartId(h);
            this.clint.attachHartCsrs(h, hartArr[h].getCsrs());
        }
        this.harts = hartArr;
        this.cpu = hartArr[0];

        this.clint.setLiveClockProvider(new ClintDevice.LiveClockProvider() {

            @Override
            public long getLiveMtime() {
                NativeExecutionSession s = nativeSession;
                return (s != null && s.isOpen()) ? s.getMachineLiveMtime() : -1L;
            }
        });
        this.clint.setHartWakeListener(new ClintDevice.HartWakeListener() {

            @Override
            public void onHartIrq(int hartId, long setMipBits, long clearMipBits) {
                NativeExecutionSession s = nativeSession;
                if (s != null && s.isOpen()) {
                    if (setMipBits != 0L || clearMipBits != 0L) {
                        s.updateHartMipBits(hartId, setMipBits, clearMipBits);
                    }
                    if (setMipBits != 0L) {
                        s.setHartAsyncFlags(hartId, NativeCpuBridge.EXIT_FLAG_IRQ);
                        unparkHart(hartId);
                    }
                } else if (setMipBits != 0L) {
                    unparkHart(hartId);
                }
            }
        });
        this.plic.setHartWakeListener(new PlicDevice.HartWakeListener() {

            @Override
            public void onHartIrq(int hartId, long setMipBits, long clearMipBits) {
                NativeExecutionSession s = nativeSession;
                if (s != null && s.isOpen()) {
                    if (setMipBits != 0L || clearMipBits != 0L) {
                        s.updateHartMipBits(hartId, setMipBits, clearMipBits);
                    }
                    if (setMipBits != 0L) {
                        s.setHartAsyncFlags(hartId, NativeCpuBridge.EXIT_FLAG_IRQ);
                        unparkHart(hartId);
                    }
                } else if (setMipBits != 0L) {
                    unparkHart(hartId);
                }
            }
        });

        this.linuxMode = false;
        syncAllHartsToNativeIfActive();
    }

    private void wireConsoleAndUart() {
        if (consoleBridge != null && uart != null) {
            consoleBridge.setReplyUart(uart);
            uart.setTxQueryListener(new Runnable() {

                @Override
                public void run() {
                    drainUartToConsole();
                }
            });
        }
        if (consoleBridge != null && virtioConsole != null) {
            final VirtioConsoleDevice hvc = virtioConsole;
            final OcConsoleBridge bridge = consoleBridge;
            final OcConsoleBridge.ReplySink hvcSink = new OcConsoleBridge.ReplySink() {

                @Override
                public void pushRxBytes(byte[] replyBytes) {
                    hvc.pushRxBytes(replyBytes);
                }
            };
            hvc.setTxListener(new VirtioConsoleDevice.TxListener() {

                @Override
                public void onGuestTxBytes(byte[] bytes, int offset, int length) {
                    virtioConsoleLastTx = true;
                    bridge.feedOutput(bytes, offset, length, hvcSink);
                    if (hvc.getInterruptStatus() != 0) {
                        flushConsoleIrq();
                    }
                    if (bridge.consumeBell()) {
                        try {
                            machine.beep((short) 880, (short) 80);
                        } catch (Throwable ignored) {}
                    }
                }
            });
        }
    }

    private void registerCoreDevices() {
        if (physicalBus == null) {
            return;
        }
        physicalBus.clearDevices();
        PciEcamHostBridge oldPci = this.pciHost;
        this.pciHost = null;
        this.bochsDisplay = null;
        this.xhciUsb = null;
        if (oldPci != null) {
            oldPci.detachAll();
            for (int i = 0; i < virtioBlocks.size(); i++) {
                VirtioBlockDevice core = virtioBlocks.get(i);
                if (core != null) {
                    core.setInterruptSink(null);
                }
            }
        }
        physicalBus.registerDevice(syscon);
        physicalBus.registerDevice(clint);
        physicalBus.registerDevice(plic);
        physicalBus.registerDevice(uart);
        if (virtioConsole != null) {
            physicalBus.registerDevice(virtioConsole);
        }
    }

    private void closeVirtioNet() {
        closeVirtioNet(false);
    }

    private void closeVirtioNet(boolean onServerThread) {
        OcVmNetEndpoint ep = this.vmNetEndpoint;
        if (ep != null) {
            this.vmNetEndpoint = null;
            if (onServerThread) {
                ep.detach(false);
            } else {
                ep.muteImmediate(false);
                PENDING_DETACH_ENDPOINTS.offer(ep);
            }
        }
        if (virtioNet != null) {
            virtioNet.close();
            virtioNet = null;
        }
        activeNetPolicy = null;
        netPolicySyncDirty = false;
        netPolicySyncedOnce = false;
        lastInternetCardPresent = false;
        lastLanAllowed = false;
        pendingVirtioNetState = null;
        pendingVmNetEndpointState = null;
    }

    private String resolveVmIdentitySeed() {
        if (machine == null || machine.node() == null) {
            return null;
        }
        String addr = machine.node()
            .address();
        return (addr != null && !addr.isEmpty()) ? addr : null;
    }

    private UserModeNetStack createAndWireNetStack(OcInternetAccessPolicy effectivePolicy, boolean allowServerAttach) {
        String seed = resolveVmIdentitySeed();
        byte[] vmMac = (seed != null) ? UserModeNetStack.deriveVmMac(seed) : VirtioNetDevice.DEFAULT_MAC;
        int leasedIp = (seed != null) ? UserModeNetStack.deriveVmLanIp(seed) : UserModeNetStack.GUEST_IP;
        int subnetMask = (seed != null) ? UserModeNetStack.LAN_SUBNET_MASK : UserModeNetStack.SUBNET_MASK;
        final UserModeNetStack netStack = new UserModeNetStack(effectivePolicy, vmMac, leasedIp, subnetMask, null, null);
        Runnable wakeVcpu = new Runnable() {

            @Override
            public void run() {
                RiscVArchitecture.this.pendingVirtioInputFlush = true;
                unparkHart(0);
            }
        };
        OcVmNetEndpoint ep = new OcVmNetEndpoint(new OcVmNetEndpoint.EthRxSink() {

            @Override
            public void onLanEthFrameReceived(byte[] rawEthFrame) {
                netStack.enqueueLanRxFrame(rawEthFrame);
            }
        }, wakeVcpu);
        if (pendingVmNetEndpointState != null) {
            ep.load(pendingVmNetEndpointState);
            pendingVmNetEndpointState = null;
        }
        netStack.attachVirtualLan(ep, wakeVcpu);
        this.vmNetEndpoint = ep;
        boolean wantLan = OcInternetAccessPolicy.hasInternetCard(machine) && OcRiscVConfig.enableInGameVirtualLan;
        if (allowServerAttach) {
            if (wantLan) {
                ep.attachToMachine(machine);
            }
            this.lastLanAllowed = wantLan;
        } else {
            this.netPolicySyncDirty = true;
        }
        return netStack;
    }

    private void tryRestorePendingVirtioNet(boolean allowComponentProbe) {
        NBTTagCompound saved = pendingVirtioNetState;
        if (cpu == null || physicalBus == null || plic == null) {
            return;
        }
        if (saved != null) {
            if (virtioNet == null) {
                OcInternetAccessPolicy netPolicy = createInternetAccessPolicy();
                if (allowComponentProbe) {
                    netPolicy.probeInternetComponent();
                }
                boolean cardPresent = OcInternetAccessPolicy.hasInternetCard(machine);
                boolean externalAllowed = netPolicy.isNetworkingEnabled();
                boolean lanAllowed = cardPresent && OcRiscVConfig.enableInGameVirtualLan;
                boolean effectiveLinkUp = externalAllowed || lanAllowed;
                UserModeNetStack netStack = createAndWireNetStack(netPolicy, allowComponentProbe);
                netStack.setExternalAccessActive(externalAllowed);
                this.activeNetPolicy = netPolicy;
                this.virtioNet = new VirtioNetDevice(cpu.getRam(), plic, netStack, netStack.getGuestMac());
                physicalBus.registerDevice(this.virtioNet);
                this.virtioNet.load(saved);
                netStack.setGuestMac(this.virtioNet.getMacAddress());
                this.virtioNet.initLinkUp(effectiveLinkUp);
            } else {
                this.virtioNet.load(saved);
                VirtioNetDevice.NetBackend b = this.virtioNet.getBackend();
                if (b instanceof UserModeNetStack) {
                    ((UserModeNetStack) b).setGuestMac(this.virtioNet.getMacAddress());
                }
            }
            pendingVirtioNetState = null;
            this.netPolicySyncDirty = true;
            this.netPolicySyncedOnce = false;
            plic.updateCsrs(cpu.getCsrs());
            return;
        }
        if (allowComponentProbe && virtioNet != null && machine != null && !linuxMode) {
            OcInternetAccessPolicy policy = this.activeNetPolicy;
            if (policy == null) {
                VirtioNetDevice.NetBackend b = virtioNet.getBackend();
                if (b instanceof UserModeNetStack
                    && ((UserModeNetStack) b).getPolicy() instanceof OcInternetAccessPolicy) {
                    policy = (OcInternetAccessPolicy) ((UserModeNetStack) b).getPolicy();
                    this.activeNetPolicy = policy;
                }
            }
            boolean cardPresent = OcInternetAccessPolicy.hasInternetCard(machine);
            boolean externalAllowed = false;
            if (policy != null) {
                policy.probeInternetComponent();
                externalAllowed = policy.isNetworkingEnabled();
            }
            boolean lanAllowed = cardPresent && OcRiscVConfig.enableInGameVirtualLan;
            OcVmNetEndpoint ep = this.vmNetEndpoint;
            if (ep != null) {
                if (lanAllowed) {
                    ep.attachToMachine(machine);
                } else if (ep.isActive()) {
                    ep.detach(true);
                }
            }
            boolean effectiveLinkUp = externalAllowed || lanAllowed;
            if (effectiveLinkUp != virtioNet.isLinkUp()) {
                if (!effectiveLinkUp) {
                    virtioNet.setExternalAccessEnabled(false, false);
                } else if (externalAllowed) {
                    virtioNet.setExternalAccessEnabled(true, false);
                } else {
                    virtioNet.setLinkUp(true);
                    VirtioNetDevice.NetBackend b = virtioNet.getBackend();
                    if (b instanceof UserModeNetStack) {
                        ((UserModeNetStack) b).setExternalAccessActive(false);
                    }
                }
                flushVirtioNetAndIrq(virtioNet);
            }
        }
    }

    void pollVirtioNet() {
        this.pendingVirtioInputFlush = false;
        drainPendingConsolePaste(false, false, System.nanoTime());
        drainPendingPixelPaste(false, false);
        pollDetachedVirtioBlocks();
        if (virtioNet != null) {
            virtioNet.poll();
        }
        if (virtioConsole != null) {
            virtioConsole.poll();
        }
        if (virtioInput != null) {
            virtioInput.poll();
        }
        if (virtioInputPointer != null) {
            virtioInputPointer.poll();
        }
        XhciUsbPciDevice xhci = this.xhciUsb;
        if (xhci != null) {
            xhci.poll();
        }
        if (virtioScsi != null) {
            virtioScsi.pollEvents();
        }
        if (virtioOcBridge != null) {
            virtioOcBridge.poll();
        }
        if (virtioGfxChannel != null) {
            virtioGfxChannel.poll();
        }
        VirtioSoundDevice vsnd = this.virtioSoundDevice;
        if (vsnd != null) {
            vsnd.poll();
        }
        PciAc97AudioDevice ac97 = this.pciAc97AudioDevice;
        if (ac97 != null) {
            ac97.poll();
        }
        PciHdaAudioDevice hda = this.pciHdaAudioDevice;
        if (hda != null) {
            hda.poll();
        }
        IsaSb16AudioDevice sb16 = this.isaSb16AudioDevice;
        if (sb16 != null) {
            sb16.poll();
        }
        if (goldfishRtc != null) {
            goldfishRtc.tick();
        }
    }

    private boolean isAudioStreamingActively() {
        AudioHostChannel audio = this.audioHostChannel;
        if (audio != null && !audio.isClosed()) {
            if ((audio.isPlaybackActive() && !audio.isPlaybackDtxIdle())
                || audio.availablePlaybackFrames() > 0
                || audio.isCaptureActive()) {
                return true;
            }
        }
        XhciUsbPciDevice xhci = this.xhciUsb;
        if (xhci != null && xhci.hasPendingIsochTransfers()) {
            return true;
        }
        VirtioSoundDevice vsnd = this.virtioSoundDevice;
        if (vsnd != null && vsnd.hasPendingTransfers()) {
            return true;
        }
        PciAc97AudioDevice ac97 = this.pciAc97AudioDevice;
        if (ac97 != null && ac97.hasActiveStreams()) {
            return true;
        }
        PciHdaAudioDevice hda = this.pciHdaAudioDevice;
        if (hda != null && hda.hasActiveStreams()) {
            return true;
        }
        IsaSb16AudioDevice sb16 = this.isaSb16AudioDevice;
        return sb16 != null && sb16.hasActiveStreams();
    }

    private long capWfiParkNanosForAudio(int hartId, long parkNanos) {
        if (hartId == 0 && parkNanos > AUDIO_ACTIVE_WFI_CAP_NANOS && isAudioStreamingActively()) {
            return AUDIO_ACTIVE_WFI_CAP_NANOS;
        }
        return parkNanos;
    }

    /**
     * Returns {@code true} iff at least one OpenComputers GPU ({@code "gpu"} covering dGPU
     * T1/T2/T3/Creative and APU/iGPU) or Tier 3 Graphics Accelerator Card ({@code "riscv_gpu"})
     * is connected to this machine. Required to drive a Tier 4 TrueColor Screen.
     */
    public boolean hasAnyGpuForT4() {
        return findFirstComponentOfType("gpu") != null
            || findFirstComponentOfType(GraphicsAcceleratorEnvironment.COMPONENT_NAME) != null;
    }

    /**
     * Returns {@code true} iff an OpenComputers {@code "keyboard"} component is reachable on this
     * machine's network (e.g., physical OC Keyboard or virtual keyboard provided by a
     * {@code SmartTerminalServer}) OR the currently attached Tier 4 display host reports
     * {@link IScreenT4Host#hasKeyboard()}.
     */
    public boolean hasKeyboardComponent() {
        if (findFirstComponentOfType("keyboard") != null) {
            return true;
        }
        IScreenT4Host host = resolveAttachedScreenT4();
        if (host != null && host.hasKeyboard()) {
            return true;
        }
        List<IScreenT4Host> mirrors = this.mirroredScreenT4Hosts;
        for (int i = 0; i < mirrors.size(); i++) {
            IScreenT4Host mirror = mirrors.get(i);
            if (mirror != null && !mirror.isHostInvalidOrUnloaded() && mirror.hasKeyboard()) {
                return true;
            }
        }
        return false;
    }

    private boolean hasT4DisplayDevices() {
        return this.framebuffer != null || this.virtioInput != null
            || this.virtioInputPointer != null
            || this.virtioGpu != null
            || (this.gfxAccel != null && this.gfxAccel.isHardwareEnabled());
    }

    private static boolean isPhysicalScreenT4(IScreenT4Host host) {
        return host instanceof TileEntityScreenT4;
    }

    private boolean isOwnedByOtherVm(IScreenT4Host host) {
        if (host == null) {
            return false;
        }
        TileEntityScreenT4.InputListener existing = host.getInputListener();
        return existing != null && existing != this.screenT4InputListener;
    }

    private static boolean containsHostByIdentity(List<IScreenT4Host> list, IScreenT4Host target) {
        if (list == null || target == null) {
            return false;
        }
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == target) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameHostListByIdentity(List<IScreenT4Host> a, List<IScreenT4Host> b) {
        int sizeA = (a != null) ? a.size() : 0;
        int sizeB = (b != null) ? b.size() : 0;
        if (sizeA != sizeB) {
            return false;
        }
        for (int i = 0; i < sizeA; i++) {
            if (a.get(i) != b.get(i)) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsSwapchainByIdentity(ScreenT4DirectSwapchain[] arr, ScreenT4DirectSwapchain target) {
        if (arr == null || target == null) {
            return false;
        }
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == target) {
                return true;
            }
        }
        return false;
    }

    private static List<IScreenT4Host> buildActiveScreenT4HostsList(IScreenT4Host primary,
        List<IScreenT4Host> mirrors) {
        if (primary == null) {
            return Collections.emptyList();
        }
        if (mirrors == null || mirrors.isEmpty()) {
            return Collections.singletonList(primary);
        }
        List<IScreenT4Host> combined = new ArrayList<IScreenT4Host>(1 + mirrors.size());
        combined.add(primary);
        for (int i = 0; i < mirrors.size(); i++) {
            IScreenT4Host m = mirrors.get(i);
            if (m != null && m != primary && !containsHostByIdentity(combined, m)) {
                combined.add(m);
            }
        }
        return Collections.unmodifiableList(combined);
    }

    /**
     * Discovers all live {@code "screen_t4"} hosts reachable by this machine sorted with physical
     * {@link TileEntityScreenT4} blocks strictly ahead of {@link SmartTerminalServer}s (and each
     * group sorted deterministically by OpenComputers component address).
     */
    private List<IScreenT4Host> findAllRawScreenT4Hosts() {
        List<String> addrs = findComponentsOfType(TileEntityScreenT4.COMPONENT_NAME);
        if (addrs.isEmpty()) {
            return Collections.emptyList();
        }
        List<IScreenT4Host> physical = null;
        List<IScreenT4Host> other = null;
        List<IScreenT4Host> terminalServers = null;
        for (int i = 0; i < addrs.size(); i++) {
            Component comp = findVisibleComponent(addrs.get(i));
            if (comp != null && comp.host() instanceof IScreenT4Host) {
                IScreenT4Host host = ((IScreenT4Host) comp.host()).resolveHost();
                if (host == null || host.isHostInvalidOrUnloaded()) {
                    continue;
                }
                if (containsHostByIdentity(physical, host) || containsHostByIdentity(other, host)
                    || containsHostByIdentity(terminalServers, host)) {
                    continue;
                }
                if (isPhysicalScreenT4(host)) {
                    if (physical == null) {
                        physical = new ArrayList<IScreenT4Host>(2);
                    }
                    physical.add(host);
                } else if (host instanceof SmartTerminalServer) {
                    if (terminalServers == null) {
                        terminalServers = new ArrayList<IScreenT4Host>(2);
                    }
                    terminalServers.add(host);
                } else {
                    if (other == null) {
                        other = new ArrayList<IScreenT4Host>(1);
                    }
                    other.add(host);
                }
            }
        }
        int total = (physical != null ? physical.size() : 0) + (other != null ? other.size() : 0)
            + (terminalServers != null ? terminalServers.size() : 0);
        if (total == 0) {
            return Collections.emptyList();
        }
        List<IScreenT4Host> result = new ArrayList<IScreenT4Host>(total);
        if (physical != null) {
            result.addAll(physical);
        }
        if (other != null) {
            result.addAll(other);
        }
        if (terminalServers != null) {
            result.addAll(terminalServers);
        }
        return result;
    }

    private IScreenT4Host findRawScreenT4() {
        List<IScreenT4Host> all = findAllRawScreenT4Hosts();
        for (int i = 0; i < all.size(); i++) {
            IScreenT4Host candidate = all.get(i);
            if (!isOwnedByOtherVm(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private List<IScreenT4Host> findEligibleMirroredScreenT4Hosts(IScreenT4Host primary) {
        if (primary == null) {
            return Collections.emptyList();
        }
        List<IScreenT4Host> all = findAllRawScreenT4Hosts();
        if (all.size() <= 1) {
            return Collections.emptyList();
        }
        List<IScreenT4Host> mirrors = null;
        for (int i = 0; i < all.size(); i++) {
            IScreenT4Host candidate = all.get(i);
            if (candidate != primary && candidate instanceof SmartTerminalServer && !isOwnedByOtherVm(candidate)) {
                if (mirrors == null) {
                    mirrors = new ArrayList<IScreenT4Host>(2);
                }
                mirrors.add(candidate);
            }
        }
        return (mirrors == null || mirrors.isEmpty()) ? Collections.<IScreenT4Host>emptyList()
            : Collections.unmodifiableList(mirrors);
    }

    private IScreenT4Host findAttachedScreenT4() {
        if (!hasAnyGpuForT4()) {
            return null;
        }
        return findRawScreenT4();
    }

    private void detachSingleScreenT4Host(IScreenT4Host host, boolean clearBuffer) {
        if (host == null) {
            return;
        }
        IScreenT4Host orig = host.isHostInvalidOrUnloaded() ? host : host.resolveHost();
        if (orig == null) {
            orig = host;
        }
        TileEntityScreenT4.InputListener existing = orig.getInputListener();
        if (existing != null && existing != this.screenT4InputListener) {
            // Owned by a different VM — never deactivate or clear another machine's display.
            return;
        }
        orig.deactivateDirectSwapchain();
        if (existing == this.screenT4InputListener) {
            orig.setInputListener(null);
        }
        orig.setTurboStreamingEnabled(false);
        if (clearBuffer) {
            orig.getBuffer()
                .clear(0x000000);
        }
        if (host != orig && host.isHostInvalidOrUnloaded()) {
            TileEntityScreenT4.InputListener rawListener = host.getInputListener();
            if (rawListener == this.screenT4InputListener) {
                host.setInputListener(null);
            }
            host.setTurboStreamingEnabled(false);
        }
    }

    private void alignMirrorBufferToPrimary(IScreenT4Host primary, IScreenT4Host mirror) {
        if (primary == null || mirror == null || primary == mirror) {
            return;
        }
        ScreenT4Buffer primBuf = primary.getBuffer();
        ScreenT4Buffer mirBuf = mirror.getBuffer();
        if (primBuf == null || mirBuf == null) {
            return;
        }
        int primW = primBuf.getWidth();
        int primH = primBuf.getHeight();
        int primMode = primBuf.getDisplayMode();
        if (mirBuf.getWidth() != primW || mirBuf.getHeight() != primH) {
            mirBuf.setResolution(primW, primH);
            this.pendingFullCatchupT4Hosts.add(mirror);
        }
        if (mirBuf.getDisplayMode() != primMode) {
            mirBuf.setDisplayMode(primMode);
        }
    }

    private void deactivateActiveDirectSwapchain() {
        this.activeDirectBackend = DIRECT_BACKEND_NONE;
        ScreenT4DirectSwapchain[] prev = this.activeDirectSwapchains;
        this.activeDirectSwapchains = EMPTY_DIRECT_SWAPCHAINS;
        for (int i = 0; i < prev.length; i++) {
            if (prev[i] != null) {
                prev[i].deactivate();
            }
        }
    }

    /**
     * Updates {@link #activeDirectSwapchains} across primary and all active mirrored hosts without
     * deactivating surviving swapchains. Returns {@code true} if any active swapchain needs an
     * immediate initial frame publish (newly attached, not yet active, or backend switched).
     */
    private boolean refreshDirectSwapchainBindings(List<IScreenT4Host> hosts, int backend) {
        if (hosts == null || hosts.isEmpty() || backend == DIRECT_BACKEND_NONE) {
            deactivateActiveDirectSwapchain();
            return false;
        }
        int hostCount = hosts.size();
        List<ScreenT4DirectSwapchain> nextList = null;
        for (int i = 0; i < hostCount; i++) {
            IScreenT4Host h = hosts.get(i);
            if (h == null || h.isHostInvalidOrUnloaded()) {
                continue;
            }
            ScreenT4DirectSwapchain sc = h.getDirectSwapchain();
            if (sc != null) {
                if (nextList == null) {
                    nextList = new ArrayList<ScreenT4DirectSwapchain>(hostCount);
                }
                boolean dup = false;
                for (int j = 0; j < nextList.size(); j++) {
                    if (nextList.get(j) == sc) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    nextList.add(sc);
                }
            }
        }
        if (nextList == null || nextList.isEmpty()) {
            deactivateActiveDirectSwapchain();
            return false;
        }
        ScreenT4DirectSwapchain[] prev = this.activeDirectSwapchains;
        int prevBackend = this.activeDirectBackend;

        boolean exactSame = (prev.length == nextList.size());
        if (exactSame) {
            for (int i = 0; i < prev.length; i++) {
                if (prev[i] != nextList.get(i)) {
                    exactSame = false;
                    break;
                }
            }
        }
        if (exactSame) {
            if (prevBackend != backend) {
                // Keep all direct swapchains active across seamless pixel <-> text transitions!
                this.activeDirectBackend = backend;
                return true;
            }
            for (int i = 0; i < prev.length; i++) {
                if (!prev[i].isActive()) {
                    return true;
                }
            }
            return false;
        }

        ScreenT4DirectSwapchain[] nextArr = nextList.toArray(new ScreenT4DirectSwapchain[nextList.size()]);
        boolean anyNeedsInit = (prevBackend != backend);
        for (int i = 0; i < nextArr.length; i++) {
            ScreenT4DirectSwapchain sc = nextArr[i];
            if (!containsSwapchainByIdentity(prev, sc)) {
                sc.deactivate();
                anyNeedsInit = true;
            } else if (!sc.isActive()) {
                anyNeedsInit = true;
            }
        }
        this.activeDirectSwapchains = nextArr;
        this.activeDirectBackend = backend;
        for (int i = 0; i < prev.length; i++) {
            ScreenT4DirectSwapchain old = prev[i];
            if (old != null && !containsSwapchainByIdentity(nextArr, old)) {
                old.deactivate();
            }
        }
        return anyNeedsInit;
    }

    private void publishToActiveDirectSwapchains(int expectedBackend, int[] xrgbPixels, int width, int height,
        int dirtyMinY, int dirtyMaxY) {
        if (this.activeDirectBackend != expectedBackend) {
            return;
        }
        ScreenT4DirectSwapchain[] chains = this.activeDirectSwapchains;
        for (int i = 0; i < chains.length; i++) {
            ScreenT4DirectSwapchain sc = chains[i];
            if (sc != null) {
                sc.publishFrame(xrgbPixels, width, height, dirtyMinY, dirtyMaxY);
            }
        }
    }

    private void wireDirectPresentListeners() {
        VirtioGpuDevice gpu = this.virtioGpu;
        if (gpu != null) {
            gpu.setPresentListener(new VirtioGpuDevice.PresentListener() {

                @Override
                public void onFramePresented(int[] xrgbPixels, int width, int height, int dirtyMinY, int dirtyMaxY) {
                    publishToActiveDirectSwapchains(
                        DIRECT_BACKEND_VIRTIO_GPU,
                        xrgbPixels,
                        width,
                        height,
                        dirtyMinY,
                        dirtyMaxY);
                }
            });
        }
        GfxAccelDevice gfx = this.gfxAccel;
        if (gfx != null) {
            gfx.setPresentListener(new GfxAccelDevice.PresentListener() {

                @Override
                public void onFramePresented(int[] xrgbPixels, int width, int height, int dirtyMinY, int dirtyMaxY) {
                    publishToActiveDirectSwapchains(
                        DIRECT_BACKEND_GFX_ACCEL,
                        xrgbPixels,
                        width,
                        height,
                        dirtyMinY,
                        dirtyMaxY);
                }
            });
        }
        FramebufferDevice fb = this.framebuffer;
        if (fb != null) {
            fb.setPresentListener(new FramebufferDevice.PresentListener() {

                @Override
                public void onFramePresented(int[] xrgbPixels, int width, int height, int dirtyMinY, int dirtyMaxY) {
                    publishToActiveDirectSwapchains(
                        DIRECT_BACKEND_FRAMEBUFFER,
                        xrgbPixels,
                        width,
                        height,
                        dirtyMinY,
                        dirtyMaxY);
                }
            });
        }
    }

    private void suspendScreenT4OutputForMissingGpu() {
        clearPendingPasteQueues(false);
        deactivateActiveDirectSwapchain();
        IScreenT4Host prev = this.attachedScreenT4;
        List<IScreenT4Host> prevMirrors = this.mirroredScreenT4Hosts;
        this.attachedScreenT4 = null;
        this.mirroredScreenT4Hosts = Collections.emptyList();
        this.activeScreenT4Hosts = Collections.emptyList();
        this.lastT4RemoteViewersByHost.clear();
        this.pendingFullCatchupT4Hosts.clear();
        if (prev != null || !prevMirrors.isEmpty()) {
            detachSingleScreenT4Host(prev, true);
            for (int i = 0; i < prevMirrors.size(); i++) {
                detachSingleScreenT4Host(prevMirrors.get(i), true);
            }
        } else if (hasT4DisplayDevices()) {
            // Snapshot restored onto a case with no GPU: blank any unowned attached T4 screens.
            List<IScreenT4Host> rawHosts = findAllRawScreenT4Hosts();
            for (int i = 0; i < rawHosts.size(); i++) {
                IScreenT4Host raw = rawHosts.get(i);
                if (raw != null && raw.getInputListener() == null) {
                    raw.setTurboStreamingEnabled(false);
                    raw.getBuffer()
                        .clear(0x000000);
                }
            }
        }
        this.screenT4WasPixelMode = false;
        this.screenT4WasVirtioGpu = false;
        this.screenT4WasGfxAccel = false;
        this.lastScreenT4ResGen = -1;
        this.pendingScreenT4Bind = hasT4DisplayDevices() || this.linuxMode;
        releaseHeldInputs();
    }

    /**
     * Dynamically resolves the live host of {@link #attachedScreenT4}, transparently re-binding
     * listeners when multiblock origin shifts or when a host unloads while another survives.
     */
    private IScreenT4Host resolveAttachedScreenT4() {
        if (!hasAnyGpuForT4()) {
            return null;
        }
        IScreenT4Host cur = this.attachedScreenT4;
        if (cur == null) {
            return null;
        }
        if (cur.isHostInvalidOrUnloaded()) {
            IScreenT4Host rebound = findAttachedScreenT4();
            if (rebound != null) {
                bindScreenT4Listener(rebound);
                return rebound;
            }
            this.attachedScreenT4 = null;
            this.mirroredScreenT4Hosts = Collections.emptyList();
            this.activeScreenT4Hosts = Collections.emptyList();
            this.pendingScreenT4Bind = true;
            return null;
        }
        IScreenT4Host orig = cur.resolveHost();
        if (orig != cur && orig != null && !orig.isHostInvalidOrUnloaded()) {
            bindScreenT4Listener(orig);
            return orig;
        }
        return orig;
    }

    private void detachGraphicsAccelerator() {
        GraphicsAcceleratorEnvironment prevEnv = this.attachedGfxAccelEnv;
        this.attachedGfxAccelEnv = null;
        if (prevEnv != null) {
            prevEnv.unbindRuntimeDevices();
        }
        this.gfxAccel = null;
        this.virtioGfxChannel = null;
        this.screenT4WasGfxAccel = false;
    }

    private VirtioOcBridgeDevice.BridgeHost createOcBridgeHost() {
        return new VirtioOcBridgeDevice.BridgeHost() {

            @Override
            public Machine getMachine() {
                return machine;
            }

            @Override
            public Component findVisibleComponent(String address) {
                return RiscVArchitecture.this.findVisibleComponent(address);
            }

            @Override
            public long getTotalMemoryBytes() {
                RiscVCpu c = cpu;
                return (c != null && c.getRam() != null) ? c.getRam()
                    .getSizeBytes() : memoryBytes;
            }

            @Override
            public long getFreeMemoryBytes() {
                RiscVCpu c = cpu;
                if (c == null || c.getRam() == null) {
                    return 0L;
                }
                long total = c.getRam()
                    .getSizeBytes();
                long used = (long) c.getRam()
                    .getAllocatedPageCount() * (long) RamMemory.PAGE_SIZE;
                return Math.max(0L, total - used);
            }

            @Override
            public void requestPower(boolean reboot) {
                SysconDevice sc = syscon;
                if (sc != null) {
                    sc.write32(0L, reboot ? SysconDevice.FINISHER_RESET : SysconDevice.FINISHER_PASS);
                } else if (!reboot && machine != null) {
                    machine.stop();
                }
            }
        };
    }

    private void detachOcBridge() {
        OcBridgeEnvironment prevEnv = this.attachedOcBridgeEnv;
        this.attachedOcBridgeEnv = null;
        if (prevEnv != null) {
            prevEnv.unbindRuntimeDevice();
        }
        VirtioOcBridgeDevice prevBridge = this.virtioOcBridge;
        this.virtioOcBridge = null;
        if (prevBridge != null) {
            prevBridge.closeBridge();
        }
    }

    private boolean hasOcBridgeComponent() {
        return !findComponentsOfType(OcBridgeEnvironment.COMPONENT_NAME).isEmpty();
    }

    private OcBridgeEnvironment findOcBridgeEnvironment() {
        List<String> addrs = findComponentsOfType(OcBridgeEnvironment.COMPONENT_NAME);
        for (int i = 0; i < addrs.size(); i++) {
            Component comp = findVisibleComponent(addrs.get(i));
            if (comp != null && comp.host() instanceof OcBridgeEnvironment) {
                return (OcBridgeEnvironment) comp.host();
            }
        }
        return null;
    }

    private void attachOcBridgeIfPresent() {
        detachOcBridge();
        if (cpu == null || physicalBus == null || plic == null) {
            return;
        }
        boolean hasCard = hasOcBridgeComponent();
        VirtioOcBridgeDevice bridge = new VirtioOcBridgeDevice(cpu.getRam(), plic, createOcBridgeHost());
        bridge.setInitialPortAvailable(hasCard);
        this.virtioOcBridge = bridge;
        physicalBus.registerDevice(bridge);

        if (hasCard) {
            OcBridgeEnvironment env = findOcBridgeEnvironment();
            this.attachedOcBridgeEnv = env;
            if (env != null) {
                env.bindRuntimeDevice(bridge);
            }
        }
    }

    private boolean hasSoundCardComponent() {
        return !findComponentsOfType(SoundCardEnvironment.COMPONENT_NAME).isEmpty();
    }

    private SoundCardEnvironment findSoundCardEnvironment() {
        List<String> addrs = findComponentsOfType(SoundCardEnvironment.COMPONENT_NAME);
        for (int i = 0; i < addrs.size(); i++) {
            Component comp = findVisibleComponent(addrs.get(i));
            if (comp != null && comp.host() instanceof SoundCardEnvironment) {
                return (SoundCardEnvironment) comp.host();
            }
        }
        return null;
    }

    private UUID resolveAudioHostUuid(SoundCardEnvironment env) {
        if (env != null) {
            return env.getAudioNodeUuid();
        }
        String addr = resolveMachineAddress();
        if (addr != null && !addr.isEmpty()) {
            try {
                return UUID.fromString(addr);
            } catch (IllegalArgumentException ignored) {
                return UUID.nameUUIDFromBytes(("ocriscv:audio:" + addr).getBytes(StandardCharsets.UTF_8));
            }
        }
        return UUID.randomUUID();
    }

    private AudioHostLocation captureAudioHostLocation(SoundCardEnvironment env) {
        UUID uuid = resolveAudioHostUuid(env);
        int dimId = 0;
        double hx = 0.0D;
        double hy = 0.0D;
        double hz = 0.0D;
        if (env != null && env.getHost() != null) {
            hx = env.getHost()
                .xPosition();
            hy = env.getHost()
                .yPosition();
            hz = env.getHost()
                .zPosition();
            World w = env.getHost()
                .world();
            if (w != null && w.provider != null) {
                dimId = w.provider.dimensionId;
            }
        } else if (machine != null && machine.host() != null) {
            hx = machine.host()
                .xPosition();
            hy = machine.host()
                .yPosition();
            hz = machine.host()
                .zPosition();
            World w = machine.host()
                .world();
            if (w != null && w.provider != null) {
                dimId = w.provider.dimensionId;
            }
        }
        return new AudioHostLocation(uuid, dimId, hx, hy, hz);
    }

    private void registerAudioHostWithServerManager(AudioHostChannel ch, SoundCardEnvironment env) {
        registerAudioHostWithServerManager(ch, env, null);
    }

    private void registerAudioHostWithServerManager(AudioHostChannel ch, SoundCardEnvironment env,
        AudioHostLocation scannedLocation) {
        if (ch == null) {
            return;
        }
        AudioHostLocation loc = (scannedLocation != null) ? scannedLocation : captureAudioHostLocation(env);
        UUID uuid = (loc.hostUuid != null) ? loc.hostUuid : resolveAudioHostUuid(env);
        UUID prevUuid = this.registeredAudioHostUuid;
        if (prevUuid != null && !prevUuid.equals(uuid)) {
            AudioServerManager.unregisterHost(prevUuid);
        }
        this.registeredAudioHostUuid = uuid;
        AudioServerManager.registerHost(uuid, ch, env, loc.dimId, loc.hostX, loc.hostY, loc.hostZ);
    }

    private void detachAudioDevices(boolean emitUsbEventNow) {
        UUID prevUuid = this.registeredAudioHostUuid;
        this.registeredAudioHostUuid = null;
        if (prevUuid != null) {
            AudioServerManager.unregisterHost(prevUuid);
        }
        SoundCardEnvironment prevEnv = this.attachedSoundCardEnv;
        this.attachedSoundCardEnv = null;
        if (prevEnv != null) {
            prevEnv.unbindRuntimeDevices();
        }
        XhciUsbPciDevice xhci = this.xhciUsb;
        UsbAudioDevice prevUsb = this.usbAudioDevice;
        this.usbAudioDevice = null;
        if (xhci != null && prevUsb != null) {
            xhci.detachAudioDevice(emitUsbEventNow);
        }
        VirtioSoundDevice prevVsnd = this.virtioSoundDevice;
        this.virtioSoundDevice = null;
        if (prevVsnd != null) {
            if (physicalBus != null) {
                physicalBus.unregisterDevice(prevVsnd);
            }
            prevVsnd.close();
        }
        PciEcamHostBridge bridge = this.pciHost;
        PciAc97AudioDevice prevAc97 = this.pciAc97AudioDevice;
        this.pciAc97AudioDevice = null;
        if (prevAc97 != null) {
            if (bridge != null && bridge.getDevice(PciAc97AudioDevice.DEFAULT_PCI_SLOT) == prevAc97) {
                bridge.detachDevice(PciAc97AudioDevice.DEFAULT_PCI_SLOT);
            }
            prevAc97.close();
        }
        PciHdaAudioDevice prevHda = this.pciHdaAudioDevice;
        this.pciHdaAudioDevice = null;
        if (prevHda != null) {
            if (bridge != null && bridge.getDevice(PciHdaAudioDevice.DEFAULT_PCI_SLOT) == prevHda) {
                bridge.detachDevice(PciHdaAudioDevice.DEFAULT_PCI_SLOT);
            }
            prevHda.close();
        }
        IsaSb16AudioDevice prevSb16 = this.isaSb16AudioDevice;
        this.isaSb16AudioDevice = null;
        if (prevSb16 != null) {
            if (bridge != null) {
                bridge.getIoWindow()
                    .detachLegacyIoDevice(prevSb16);
            }
            if (physicalBus != null) {
                physicalBus.unregisterDevice(prevSb16);
            }
            prevSb16.close();
        }
        AudioHostChannel prevCh = this.audioHostChannel;
        this.audioHostChannel = null;
        if (prevCh != null) {
            prevCh.close();
        }
    }

    private void attachAudioIfPresent(boolean emitUsbEventNow) {
        boolean hasCard = hasSoundCardComponent();
        SoundCardEnvironment env = hasCard ? findSoundCardEnvironment() : null;
        attachAudioIfPresent(emitUsbEventNow, hasCard, env);
    }

    private void attachAudioIfPresent(boolean emitUsbEventNow, boolean scannedHasSoundCard,
        SoundCardEnvironment scannedSoundCardEnv) {
        attachAudioIfPresent(emitUsbEventNow, scannedHasSoundCard, scannedSoundCardEnv, null);
    }

    private void attachAudioIfPresent(boolean emitUsbEventNow, boolean scannedHasSoundCard,
        SoundCardEnvironment scannedSoundCardEnv, AudioHostLocation scannedAudioHostLocation) {
        detachAudioDevices(false);
        if (cpu == null || physicalBus == null || plic == null) {
            return;
        }
        if (!scannedHasSoundCard) {
            this.activeAudioHardwareMode = AudioHardwareMode.AUTO;
            return;
        }
        AudioHostChannel ch = new AudioHostChannel();
        this.audioHostChannel = ch;
        this.attachedSoundCardEnv = scannedSoundCardEnv;

        AudioHardwareMode requestedMode = (scannedSoundCardEnv != null) ? scannedSoundCardEnv.getHardwareMode()
            : AudioHardwareMode.AUTO;
        if (requestedMode == null) {
            requestedMode = AudioHardwareMode.AUTO;
        }
        this.activeAudioHardwareMode = requestedMode;

        XhciUsbPciDevice xhci = this.xhciUsb;
        PciEcamHostBridge bridge = this.pciHost;
        switch (requestedMode) {
            case USB_UAC1:
                if (bridge != null && xhci != null) {
                    UsbAudioDevice usb = new UsbAudioDevice(ch);
                    this.usbAudioDevice = usb;
                    xhci.attachAudioDevice(usb, emitUsbEventNow);
                } else {
                    VirtioSoundDevice vsnd = new VirtioSoundDevice(cpu.getRam(), plic, ch);
                    this.virtioSoundDevice = vsnd;
                    physicalBus.registerDevice(vsnd);
                }
                break;
            case VIRTIO_SND: {
                VirtioSoundDevice vsnd = new VirtioSoundDevice(cpu.getRam(), plic, ch);
                this.virtioSoundDevice = vsnd;
                physicalBus.registerDevice(vsnd);
                break;
            }
            case PCI_AC97:
                if (bridge != null) {
                    PciAc97AudioDevice ac97 = new PciAc97AudioDevice(cpu.getRam(), ch);
                    bridge.attachDevice(PciAc97AudioDevice.DEFAULT_PCI_SLOT, ac97);
                    this.pciAc97AudioDevice = ac97;
                } else {
                    VirtioSoundDevice vsnd = new VirtioSoundDevice(cpu.getRam(), plic, ch);
                    this.virtioSoundDevice = vsnd;
                    physicalBus.registerDevice(vsnd);
                }
                break;
            case PCI_HDA:
                if (bridge != null) {
                    PciHdaAudioDevice hda = new PciHdaAudioDevice(cpu.getRam(), ch);
                    bridge.attachDevice(PciHdaAudioDevice.DEFAULT_PCI_SLOT, hda);
                    this.pciHdaAudioDevice = hda;
                } else {
                    VirtioSoundDevice vsnd = new VirtioSoundDevice(cpu.getRam(), plic, ch);
                    this.virtioSoundDevice = vsnd;
                    physicalBus.registerDevice(vsnd);
                }
                break;
            case ISA_SB16: {
                IsaSb16AudioDevice sb16 = new IsaSb16AudioDevice(cpu.getRam(), plic, ch);
                this.isaSb16AudioDevice = sb16;
                physicalBus.registerDevice(sb16);
                if (bridge != null) {
                    bridge.getIoWindow()
                        .attachLegacyIoDevice(sb16);
                }
                break;
            }
            case AUTO:
            default:
                if (bridge != null && xhci != null) {
                    // EDK II / PCIe mode default: UAC 1.0 USB Audio on xHCI Port 3 (ZERO VirtIO-Sound duplicate!)
                    UsbAudioDevice usb = new UsbAudioDevice(ch);
                    this.usbAudioDevice = usb;
                    xhci.attachAudioDevice(usb, emitUsbEventNow);
                } else {
                    // Non-PCI direct-boot / built-in UEFI Linux mode default: VirtIO-Sound MMIO
                    VirtioSoundDevice vsnd = new VirtioSoundDevice(cpu.getRam(), plic, ch);
                    this.virtioSoundDevice = vsnd;
                    physicalBus.registerDevice(vsnd);
                }
                break;
        }
        if (scannedSoundCardEnv != null) {
            scannedSoundCardEnv.bindRuntimeDevices(
                ch,
                this.usbAudioDevice,
                this.virtioSoundDevice,
                this.pciAc97AudioDevice,
                this.pciHdaAudioDevice,
                this.isaSb16AudioDevice);
        }
        registerAudioHostWithServerManager(ch, scannedSoundCardEnv, scannedAudioHostLocation);
    }

    /**
     * Drains queued server-thread OC World Bridge RPC calls for this VM on the Minecraft server
     * thread, asserting PLIC IRQ 14 and syncing CSRs if any replies or signal timeouts were emitted.
     */
    public int drainOcBridgeOnServerThread() {
        VirtioOcBridgeDevice bridge = this.virtioOcBridge;
        if (bridge == null || !bridge.isPortAvailable()) {
            return 0;
        }
        if (this.attachedOcBridgeEnv == null) {
            OcBridgeEnvironment env = findOcBridgeEnvironment();
            if (env != null) {
                this.attachedOcBridgeEnv = env;
                env.bindRuntimeDevice(bridge);
            }
        }
        // Always run OC callbacks with flushRxNow=false so we never hold javaSliceExecLock
        // across slow OC component calls, then flush guest-RAM RX virtqueue DMA safely.
        int emitted = bridge.drainServerThreadCalls(
            VirtioOcBridgeDevice.DEFAULT_MAX_CALLS_PER_TICK,
            VirtioOcBridgeDevice.DEFAULT_MAX_NANOS_PER_TICK,
            false);
        if (emitted > 0) {
            flushOcBridgeRxAndIrq(bridge);
        }
        return emitted;
    }

    private void flushOcBridgeRxAndIrq(VirtioOcBridgeDevice bridge) {
        if (bridge == null) {
            return;
        }
        if (isNativeRamActive()) {
            // Defer guest-RAM RX virtqueue DMA and PLIC CSR sync to the OC Worker Thread so
            // the server thread never races NativeCpuBridge.runSlice() or destroy()!
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        if (Thread.currentThread() == this.activeWorkerThread) {
            bridge.poll();
            flushConsoleIrq();
            return;
        }
        if (!javaSliceExecLock.tryLock()) {
            // Java-mode worker slice is actively executing cpu.step(); defer guest-RAM RX
            // virtqueue writes to pollVirtioNet() on the OC worker thread so RamMemory is never raced!
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        try {
            if (isNativeRamActive()) {
                this.pendingVirtioInputFlush = true;
                unparkHart(0);
                return;
            }
            bridge.poll();
            flushConsoleIrq();
        } finally {
            javaSliceExecLock.unlock();
        }
    }

    private void flushGfxChannelRxAndIrq(VirtioGfxChannelDevice channel) {
        if (channel == null) {
            return;
        }
        if (isNativeRamActive()) {
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        if (Thread.currentThread() == this.activeWorkerThread) {
            channel.poll();
            flushConsoleIrq();
            return;
        }
        if (!javaSliceExecLock.tryLock()) {
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        try {
            if (isNativeRamActive()) {
                this.pendingVirtioInputFlush = true;
                unparkHart(0);
                return;
            }
            channel.poll();
            flushConsoleIrq();
        } finally {
            javaSliceExecLock.unlock();
        }
    }

    private void flushVirtioNetAndIrq(VirtioNetDevice net) {
        if (net == null) {
            return;
        }
        if (isNativeRamActive()) {
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        if (Thread.currentThread() == this.activeWorkerThread) {
            net.poll();
            flushConsoleIrq();
            return;
        }
        if (!javaSliceExecLock.tryLock()) {
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        try {
            if (isNativeRamActive()) {
                this.pendingVirtioInputFlush = true;
                unparkHart(0);
                return;
            }
            net.poll();
            flushConsoleIrq();
        } finally {
            javaSliceExecLock.unlock();
        }
    }

    private boolean hasGraphicsAcceleratorComponent() {
        return !findComponentsOfType(GraphicsAcceleratorEnvironment.COMPONENT_NAME).isEmpty();
    }

    private GraphicsAcceleratorEnvironment findGraphicsAcceleratorEnvironment() {
        List<String> addrs = findComponentsOfType(GraphicsAcceleratorEnvironment.COMPONENT_NAME);
        for (int i = 0; i < addrs.size(); i++) {
            Component comp = findVisibleComponent(addrs.get(i));
            if (comp != null && comp.host() instanceof GraphicsAcceleratorEnvironment) {
                return (GraphicsAcceleratorEnvironment) comp.host();
            }
        }
        return null;
    }

    private void attachGraphicsAcceleratorIfPresent(IScreenT4Host screenT4) {
        detachGraphicsAccelerator();
        IScreenT4Host orig = (screenT4 != null && !screenT4.isHostInvalidOrUnloaded()) ? screenT4.resolveHost() : null;
        if (cpu == null || physicalBus == null || plic == null) {
            if (orig != null) {
                orig.setTurboStreamingEnabled(false);
            }
            return;
        }
        boolean hasCard = hasGraphicsAcceleratorComponent();
        int initW;
        int initH;
        if (hasCard) {
            initW = (orig != null) ? orig.getBuffer()
                .getWidth() : ((framebuffer != null) ? framebuffer.getWidth() : ScreenT4Buffer.DEFAULT_WIDTH);
            initH = (orig != null) ? orig.getBuffer()
                .getHeight() : ((framebuffer != null) ? framebuffer.getHeight() : ScreenT4Buffer.DEFAULT_HEIGHT);
        } else {
            initW = ScreenT4Buffer.MIN_WIDTH;
            initH = ScreenT4Buffer.MIN_HEIGHT;
        }
        GfxAccelDevice accel = new GfxAccelDevice(cpu.getRam(), plic, initW, initH);
        accel.setHardwareEnabled(hasCard);
        VirtioGfxChannelDevice channel = new VirtioGfxChannelDevice(cpu.getRam(), plic, accel);
        channel.setInitialPortAvailable(hasCard);
        this.gfxAccel = accel;
        this.virtioGfxChannel = channel;
        this.screenT4WasGfxAccel = false;
        wireDirectPresentListeners();
        physicalBus.registerDevice(accel);
        physicalBus.registerDevice(channel);

        if (hasCard) {
            GraphicsAcceleratorEnvironment env = findGraphicsAcceleratorEnvironment();
            this.attachedGfxAccelEnv = env;
            List<IScreenT4Host> mirrors = this.mirroredScreenT4Hosts;
            if (env != null) {
                env.bindRuntimeDevices(accel, channel, orig, mirrors);
            } else {
                accel.setTurboMode(true);
                if (orig != null) {
                    orig.setTurboStreamingEnabled(true);
                }
                for (int i = 0; i < mirrors.size(); i++) {
                    IScreenT4Host m = mirrors.get(i);
                    if (m != null && !m.isHostInvalidOrUnloaded()) {
                        m.setTurboStreamingEnabled(true);
                    }
                }
            }
        } else {
            if (orig != null) {
                orig.setTurboStreamingEnabled(false);
            }
            List<IScreenT4Host> mirrors = this.mirroredScreenT4Hosts;
            for (int i = 0; i < mirrors.size(); i++) {
                IScreenT4Host m = mirrors.get(i);
                if (m != null && !m.isHostInvalidOrUnloaded()) {
                    m.setTurboStreamingEnabled(false);
                }
            }
        }
    }

    private void detachScreenT4Display(boolean clearBuffer) {
        clearPendingPasteQueues(false);
        deactivateActiveDirectSwapchain();
        IScreenT4Host prev = this.attachedScreenT4;
        List<IScreenT4Host> prevMirrors = this.mirroredScreenT4Hosts;
        this.attachedScreenT4 = null;
        this.mirroredScreenT4Hosts = Collections.emptyList();
        this.activeScreenT4Hosts = Collections.emptyList();
        this.lastT4RemoteViewersByHost.clear();
        this.pendingFullCatchupT4Hosts.clear();
        if (prev != null) {
            detachSingleScreenT4Host(prev, clearBuffer);
        }
        for (int i = 0; i < prevMirrors.size(); i++) {
            detachSingleScreenT4Host(prevMirrors.get(i), clearBuffer);
        }
        releaseHeldInputs();
        if (this.framebuffer != null) {
            this.framebuffer.detachNativeSession();
            this.framebuffer = null;
        }
        this.virtioInput = null;
        this.virtioInputPointer = null;
        this.virtioGpu = null;
        this.bochsDisplay = null;
        detachGraphicsAccelerator();
        this.screenT4WasPixelMode = false;
        this.screenT4WasVirtioGpu = false;
        this.screenT4WasGfxAccel = false;
        this.lastScreenT4ResGen = -1;
        this.pendingScreenT4Bind = false;
    }

    private void attachScreenT4Display(IScreenT4Host screen) {
        detachScreenT4Display(screen == null);
        if (screen == null || !hasAnyGpuForT4() || cpu == null || physicalBus == null || plic == null) {
            return;
        }
        IScreenT4Host orig = screen.resolveHost();
        ScreenT4Buffer buf = orig.getBuffer();
        FramebufferDevice fb = new FramebufferDevice(buf.getWidth(), buf.getHeight());
        if (this.nativeSession != null && this.nativeSession.isOpen()) {
            fb.attachNativeSession(this.nativeSession);
        }
        VirtioInputDevice vinpKbd = new VirtioInputDevice(cpu.getRam(), plic, VirtioInputDevice.DeviceRole.KEYBOARD);
        VirtioInputDevice vinpPtr = new VirtioInputDevice(
            cpu.getRam(),
            plic,
            VirtioInputDevice.DeviceRole.POINTER_TABLET);
        VirtioGpuDevice vgpu = new VirtioGpuDevice(cpu.getRam(), plic, buf.getWidth(), buf.getHeight());
        this.framebuffer = fb;
        this.virtioInput = vinpKbd;
        this.virtioInputPointer = vinpPtr;
        this.virtioGpu = vgpu;
        this.screenT4WasPixelMode = false;
        this.screenT4WasVirtioGpu = false;
        this.screenT4WasGfxAccel = false;
        this.lastScreenT4ResGen = -1;

        physicalBus.registerDevice(fb);
        physicalBus.registerDevice(vinpKbd);
        physicalBus.registerDevice(vinpPtr);
        physicalBus.registerDevice(vgpu);
        wireDirectPresentListeners();
        bindScreenT4Listener(orig);
    }

    private boolean isScreenT4VirtioKeyboardInputActive() {
        VirtioInputDevice dev = this.virtioInput;
        return this.screenT4WasPixelMode && !isUefiActive() && dev != null && dev.isDriverReady();
    }

    private boolean isScreenT4XhciKeyboardInputActive() {
        XhciUsbPciDevice xhci = this.xhciUsb;
        return this.screenT4WasPixelMode && !isUefiActive()
            && !isScreenT4VirtioKeyboardInputActive()
            && xhci != null
            && xhci.isKeyboardReady();
    }

    private boolean isScreenT4PixelKeyboardInputActive() {
        return isScreenT4VirtioKeyboardInputActive() || isScreenT4XhciKeyboardInputActive();
    }

    private boolean isScreenT4VirtioPointerInputActive() {
        VirtioInputDevice ptr = this.virtioInputPointer;
        if (ptr != null) {
            return this.screenT4WasPixelMode && !isUefiActive() && ptr.isDriverReady();
        }
        // Backward-compatible fallback for legacy v0.13 snapshots without split virtioInputPointer.
        VirtioInputDevice kbd = this.virtioInput;
        return this.screenT4WasPixelMode && !isUefiActive() && kbd != null && kbd.isDriverReady();
    }

    private boolean isScreenT4XhciPointerInputActive() {
        XhciUsbPciDevice xhci = this.xhciUsb;
        return this.screenT4WasPixelMode && !isUefiActive()
            && !isScreenT4VirtioPointerInputActive()
            && xhci != null
            && xhci.isTabletReady();
    }

    private boolean isScreenT4PixelPointerInputActive() {
        return isScreenT4VirtioPointerInputActive() || isScreenT4XhciPointerInputActive();
    }

    private VirtioInputDevice activePixelPointerDevice() {
        return (this.virtioInputPointer != null) ? this.virtioInputPointer : this.virtioInput;
    }

    private boolean isNativeRamActive() {
        RiscVCpu c = this.cpu;
        return this.nativeSession != null || (c != null && c.getRam() != null
            && c.getRam()
                .isNativeBacked());
    }

    private void flushVirtioInputAndIrq(VirtioInputDevice dev) {
        if (dev == null) {
            return;
        }
        if (isNativeRamActive()) {
            // Defer native RAM virtqueue writes to the vCPU hart 0 thread (pollVirtioNet / runSlice)
            // so the Netty/server thread never races NativeCpuBridge.runSlice() or destroy()!
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        if (Thread.currentThread() == this.activeWorkerThread) {
            dev.flushPendingEvents();
            flushConsoleIrq();
            return;
        }
        if (!javaSliceExecLock.tryLock()) {
            // Java-mode worker slice is actively executing cpu.step(); defer guest-RAM virtqueue
            // writes to pollVirtioNet() on the OC worker thread so RamMemory is never raced!
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        try {
            dev.flushPendingEvents();
            flushConsoleIrq();
        } finally {
            javaSliceExecLock.unlock();
        }
    }

    private void flushXhciInputAndIrq(XhciUsbPciDevice xhci) {
        if (xhci == null) {
            return;
        }
        if (isNativeRamActive()) {
            // Defer native RAM xHCI TRB/Event Ring DMA to the vCPU hart 0 thread (pollVirtioNet / runSlice)
            // so the Netty/server thread never races NativeCpuBridge.runSlice() or destroy().
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        if (Thread.currentThread() == this.activeWorkerThread) {
            xhci.poll();
            flushConsoleIrq();
            return;
        }
        if (!javaSliceExecLock.tryLock()) {
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        try {
            if (isNativeRamActive()) {
                this.pendingVirtioInputFlush = true;
                unparkHart(0);
                return;
            }
            xhci.poll();
            flushConsoleIrq();
        } finally {
            javaSliceExecLock.unlock();
        }
    }

    private void releaseHeldInputs() {
        VirtioInputDevice kbd = this.virtioInput;
        if (kbd != null) {
            int released = kbd.releaseAllPressedKeys() + kbd.releaseAllPressedButtons();
            if (released > 0) {
                flushVirtioInputAndIrq(kbd);
            }
        }
        VirtioInputDevice ptr = this.virtioInputPointer;
        if (ptr != null && ptr != kbd) {
            int released = ptr.releaseAllPressedButtons() + ptr.releaseAllPressedKeys();
            if (released > 0) {
                flushVirtioInputAndIrq(ptr);
            }
        }
        XhciUsbPciDevice xhci = this.xhciUsb;
        if (xhci != null) {
            int released = xhci.releaseAllPressedKeys() + xhci.releaseAllMouseButtons();
            if (released > 0) {
                flushXhciInputAndIrq(xhci);
            }
        }
    }

    private void clearPendingPixelPaste() {
        synchronized (pasteQueueLock) {
            pendingPixelPasteHead = 0;
            pendingPixelPasteCount = 0;
            pixelPasteNeedReleaseModifiers = false;
        }
    }

    private void clearPendingPasteQueues(boolean releaseArrays) {
        synchronized (pasteQueueLock) {
            pendingConsolePasteHead = 0;
            pendingConsolePasteCount = 0;
            consoleBracketedPasteOpen = false;
            consoleBracketedPasteLastChunkNanos = 0L;
            pendingPixelPasteHead = 0;
            pendingPixelPasteCount = 0;
            pixelPasteNeedReleaseModifiers = false;
            if (releaseArrays) {
                pendingConsolePasteBuf = null;
                pendingPixelPasteBuf = null;
            }
        }
    }

    private void enqueueConsolePasteBytesLocked(byte[] src, int off, int len) {
        if (src == null || len <= 0) {
            return;
        }
        if (pendingConsolePasteBuf == null) {
            pendingConsolePasteBuf = new byte[MAX_PENDING_CONSOLE_PASTE_BYTES];
            pendingConsolePasteHead = 0;
            pendingConsolePasteCount = 0;
        }
        int avail = MAX_PENDING_CONSOLE_PASTE_BYTES - pendingConsolePasteCount;
        int copyLen = Math.min(len, avail);
        if (copyLen <= 0) {
            return;
        }
        int tail = (pendingConsolePasteHead + pendingConsolePasteCount) % MAX_PENDING_CONSOLE_PASTE_BYTES;
        int first = Math.min(copyLen, MAX_PENDING_CONSOLE_PASTE_BYTES - tail);
        System.arraycopy(src, off, pendingConsolePasteBuf, tail, first);
        int rem = copyLen - first;
        if (rem > 0) {
            System.arraycopy(src, off + first, pendingConsolePasteBuf, 0, rem);
        }
        pendingConsolePasteCount += copyLen;
    }

    private void closeConsoleBracketedPasteIfOpenLocked() {
        if (!consoleBracketedPasteOpen) {
            return;
        }
        enqueueConsolePasteBytesLocked(OcConsoleBridge.SEQ_PASTE_END, 0, OcConsoleBridge.SEQ_PASTE_END.length);
        consoleBracketedPasteOpen = false;
        consoleBracketedPasteLastChunkNanos = 0L;
    }

    private void enqueueConsolePaste(String text, boolean start, boolean end, long nowNanos) {
        String sanitized = OcConsoleBridge.sanitizeClipboardForTerminal(text);
        byte[] payload = sanitized.isEmpty() ? new byte[0] : sanitized.getBytes(StandardCharsets.UTF_8);
        OcConsoleBridge bridge = this.consoleBridge;
        boolean wantBracketed = (bridge != null && bridge.isBracketedPaste());
        synchronized (pasteQueueLock) {
            if (start) {
                closeConsoleBracketedPasteIfOpenLocked();
                if (end && payload.length == 0) {
                    return;
                }
                if (wantBracketed) {
                    int minNeeded = OcConsoleBridge.SEQ_PASTE_START.length + OcConsoleBridge.SEQ_PASTE_END.length;
                    if (MAX_PENDING_CONSOLE_PASTE_BYTES - pendingConsolePasteCount < minNeeded) {
                        return;
                    }
                    enqueueConsolePasteBytesLocked(
                        OcConsoleBridge.SEQ_PASTE_START,
                        0,
                        OcConsoleBridge.SEQ_PASTE_START.length);
                    consoleBracketedPasteOpen = true;
                    consoleBracketedPasteLastChunkNanos = nowNanos;
                }
            }
            int reserve = consoleBracketedPasteOpen ? OcConsoleBridge.SEQ_PASTE_END.length : 0;
            int avail = MAX_PENDING_CONSOLE_PASTE_BYTES - pendingConsolePasteCount - reserve;
            if (avail > 0 && payload.length > 0) {
                int take = (payload.length <= avail) ? payload.length
                    : Uart16550Device.truncateUtf8Boundary(payload, avail);
                if (take > 0) {
                    enqueueConsolePasteBytesLocked(payload, 0, take);
                }
            }
            if (consoleBracketedPasteOpen) {
                consoleBracketedPasteLastChunkNanos = nowNanos;
                if (end) {
                    closeConsoleBracketedPasteIfOpenLocked();
                }
            }
        }
    }

    private void closeDanglingConsoleBracketedPaste(boolean deferNativeRam) {
        boolean closed;
        synchronized (pasteQueueLock) {
            closed = consoleBracketedPasteOpen;
            if (closed) {
                closeConsoleBracketedPasteIfOpenLocked();
            }
        }
        if (closed) {
            drainPendingConsolePaste(deferNativeRam, true, System.nanoTime());
        }
    }

    void drainPendingConsolePaste(boolean deferNativeRam, boolean markPendingFlush, long nowNanos) {
        synchronized (pasteDrainLock) {
            synchronized (pasteQueueLock) {
                if (consoleBracketedPasteOpen
                    && (nowNanos - consoleBracketedPasteLastChunkNanos) >= CONSOLE_BRACKETED_PASTE_TIMEOUT_NANOS) {
                    closeConsoleBracketedPasteIfOpenLocked();
                }
                if (pendingConsolePasteCount <= 0) {
                    return;
                }
            }

            VirtioConsoleDevice hvc = this.virtioConsole;
            Uart16550Device u = this.uart;
            boolean routeToHvc = !isEdk2PreOsActive() && hvc != null
                && hvc.isDriverReady()
                && hvc.hasTxActivity()
                && (virtioConsoleLastTx || u == null || !u.isRxIrqEnabled());
            int rxCapacity;
            int avail;
            if (routeToHvc) {
                rxCapacity = VirtioConsoleDevice.RX_BUFFER_SIZE;
                avail = hvc.getAvailableRxSpace();
            } else if (u != null) {
                rxCapacity = Uart16550Device.RX_BUFFER_SIZE;
                avail = u.getAvailableRxSpace();
            } else {
                return;
            }
            int buffered = rxCapacity - avail;
            if (buffered >= CONSOLE_PASTE_LOW_WATER_BYTES || avail <= 0) {
                return;
            }
            int maxTake = Math.min(CONSOLE_PASTE_MAX_BURST_BYTES, avail);
            byte[] chunk;
            synchronized (pasteQueueLock) {
                if (pendingConsolePasteCount <= 0 || pendingConsolePasteBuf == null) {
                    return;
                }
                int take = Math.min(maxTake, pendingConsolePasteCount);
                // Keep UTF-8 multi-byte code points whole across paced burst boundaries.
                if (take < pendingConsolePasteCount && take > 1) {
                    int nextByte = pendingConsolePasteBuf[(pendingConsolePasteHead + take)
                        % MAX_PENDING_CONSOLE_PASTE_BYTES] & 0xFF;
                    if ((nextByte & 0xC0) == 0x80) {
                        int adjusted = take - 1;
                        while (adjusted > 0
                            && (pendingConsolePasteBuf[(pendingConsolePasteHead + adjusted)
                                % MAX_PENDING_CONSOLE_PASTE_BYTES] & 0xC0) == 0x80) {
                            adjusted--;
                        }
                        if (adjusted > 0) {
                            take = adjusted;
                        }
                    }
                }
                chunk = new byte[take];
                int first = Math.min(take, MAX_PENDING_CONSOLE_PASTE_BYTES - pendingConsolePasteHead);
                System.arraycopy(pendingConsolePasteBuf, pendingConsolePasteHead, chunk, 0, first);
                int rem = take - first;
                if (rem > 0) {
                    System.arraycopy(pendingConsolePasteBuf, 0, chunk, first, rem);
                }
                pendingConsolePasteHead = (pendingConsolePasteHead + take) % MAX_PENDING_CONSOLE_PASTE_BYTES;
                pendingConsolePasteCount -= take;
            }

            if (routeToHvc) {
                if (deferNativeRam || !markPendingFlush) {
                    // When called from pollVirtioNet() (markPendingFlush == false), virtioConsole.poll()
                    // runs immediately afterward on the VM thread without re-arming pendingVirtioInputFlush.
                    hvc.enqueueRxBytes(chunk);
                    if (markPendingFlush) {
                        this.pendingVirtioInputFlush = true;
                    }
                } else if (Thread.currentThread() == this.activeWorkerThread) {
                    hvc.pushRxBytes(chunk);
                    flushConsoleIrq();
                } else if (javaSliceExecLock.tryLock()) {
                    try {
                        hvc.pushRxBytes(chunk);
                        flushConsoleIrq();
                    } finally {
                        javaSliceExecLock.unlock();
                    }
                } else {
                    hvc.enqueueRxBytes(chunk);
                    this.pendingVirtioInputFlush = true;
                }
            } else {
                u.pushRxBytes(chunk);
                if (markPendingFlush) {
                    flushConsoleIrq();
                    if (deferNativeRam) {
                        this.pendingVirtioInputFlush = true;
                    }
                }
            }
        }
    }

    private void enqueuePixelPaste(String normalizedLf, boolean start) {
        synchronized (pasteQueueLock) {
            if (start) {
                pixelPasteNeedReleaseModifiers = true;
            }
            if (normalizedLf == null || normalizedLf.isEmpty()) {
                return;
            }
            if (pendingPixelPasteBuf == null) {
                pendingPixelPasteBuf = new char[MAX_PENDING_PIXEL_PASTE_CHARS];
                pendingPixelPasteHead = 0;
                pendingPixelPasteCount = 0;
            }
            int avail = MAX_PENDING_PIXEL_PASTE_CHARS - pendingPixelPasteCount;
            int take = Math.min(normalizedLf.length(), avail);
            if (take <= 0) {
                return;
            }
            int tail = (pendingPixelPasteHead + pendingPixelPasteCount) % MAX_PENDING_PIXEL_PASTE_CHARS;
            for (int i = 0; i < take; i++) {
                pendingPixelPasteBuf[tail] = normalizedLf.charAt(i);
                tail++;
                if (tail == MAX_PENDING_PIXEL_PASTE_CHARS) {
                    tail = 0;
                }
            }
            pendingPixelPasteCount += take;
        }
    }

    void drainPendingPixelPaste(boolean deferNativeRam, boolean markPendingFlush) {
        synchronized (pasteDrainLock) {
            boolean useVirtio = isScreenT4VirtioKeyboardInputActive();
            boolean useXhci = !useVirtio && isScreenT4XhciKeyboardInputActive();
            VirtioInputDevice dev = useVirtio ? this.virtioInput : null;
            XhciUsbPciDevice xhci = useXhci ? this.xhciUsb : null;
            if (dev == null && xhci == null) {
                return;
            }
            boolean releaseMods;
            boolean hasChars;
            synchronized (pasteQueueLock) {
                releaseMods = this.pixelPasteNeedReleaseModifiers;
                hasChars = this.pendingPixelPasteCount > 0;
                if (!releaseMods && !hasChars) {
                    return;
                }
                if (releaseMods) {
                    this.pixelPasteNeedReleaseModifiers = false;
                }
            }

            boolean pushedAny = false;
            if (releaseMods) {
                if (dev != null && dev.releaseAllPressedKeys() > 0) {
                    pushedAny = true;
                }
                if (xhci != null && xhci.releaseAllPressedKeys() > 0) {
                    pushedAny = true;
                }
            }

            int synthesized = 0;
            int scanned = 0;
            while (synthesized < PIXEL_PASTE_DRAIN_CHARS_PER_STEP && scanned < 256
                && ((dev != null && isScreenT4VirtioKeyboardInputActive()
                    && dev.getPendingEventCount() < PIXEL_PASTE_EVENT_LOW_WATER)
                    || (xhci != null && isScreenT4XhciKeyboardInputActive()
                        && xhci.getPendingKeyboardReportCount() < 32))) {
                char ch;
                synchronized (pasteQueueLock) {
                    if (pendingPixelPasteCount <= 0 || pendingPixelPasteBuf == null) {
                        break;
                    }
                    ch = pendingPixelPasteBuf[pendingPixelPasteHead];
                }
                scanned++;
                boolean ok = (dev != null) ? dev.pushAsciiChar(ch) : xhci.pushAsciiChar(ch);
                if (ok) {
                    synchronized (pasteQueueLock) {
                        if (pendingPixelPasteCount > 0 && pendingPixelPasteBuf != null) {
                            pendingPixelPasteHead++;
                            if (pendingPixelPasteHead == MAX_PENDING_PIXEL_PASTE_CHARS) {
                                pendingPixelPasteHead = 0;
                            }
                            pendingPixelPasteCount--;
                        }
                    }
                    synthesized++;
                    pushedAny = true;
                } else if (VirtioInputDevice.asciiToLinuxKeyCode(ch) == 0) {
                    // Unmappable non-ASCII character: discard so it never stalls the queue.
                    synchronized (pasteQueueLock) {
                        if (pendingPixelPasteCount > 0 && pendingPixelPasteBuf != null) {
                            pendingPixelPasteHead++;
                            if (pendingPixelPasteHead == MAX_PENDING_PIXEL_PASTE_CHARS) {
                                pendingPixelPasteHead = 0;
                            }
                            pendingPixelPasteCount--;
                        }
                    }
                } else {
                    // Device event queue temporarily full: keep char at head for the next drain.
                    break;
                }
            }

            if (pushedAny && markPendingFlush) {
                if (deferNativeRam) {
                    this.pendingVirtioInputFlush = true;
                } else if (dev != null) {
                    flushVirtioInputAndIrq(dev);
                } else if (xhci != null) {
                    flushXhciInputAndIrq(xhci);
                }
            }
        }
    }

    private int[] mapPixelPointerCoords(int px, int py, int screenWidth, int screenHeight) {
        int srcW = screenWidth;
        int srcH = screenHeight;
        if (this.screenT4WasGfxAccel) {
            GfxAccelDevice gfx = this.gfxAccel;
            if (gfx != null) {
                srcW = gfx.getWidth();
                srcH = gfx.getHeight();
            }
        } else if (this.screenT4WasVirtioGpu) {
            VirtioGpuDevice gpu = this.virtioGpu;
            if (gpu != null && gpu.hasActiveScanout()) {
                srcW = gpu.getScanoutWidth();
                srcH = gpu.getScanoutHeight();
            }
        } else {
            FramebufferDevice fb = this.framebuffer;
            if (fb != null) {
                srcW = fb.getWidth();
                srcH = fb.getHeight();
            }
        }
        return ScreenT4Buffer.mapPointerThroughLetterbox(px, py, screenWidth, screenHeight, srcW, srcH);
    }

    private void pushPixelPointerMove(VirtioInputDevice dev, int px, int py, int screenWidth, int screenHeight) {
        if (dev == null) {
            return;
        }
        int[] mapped = mapPixelPointerCoords(px, py, screenWidth, screenHeight);
        dev.pushMouseMovePixel(mapped[0], mapped[1], mapped[2], mapped[3]);
    }

    private void pushXhciPointerMove(XhciUsbPciDevice xhci, int px, int py, int screenWidth, int screenHeight) {
        if (xhci == null) {
            return;
        }
        int[] mapped = mapPixelPointerCoords(px, py, screenWidth, screenHeight);
        xhci.pushMouseMovePixel(mapped[0], mapped[1], mapped[2], mapped[3]);
    }

    private void flushConsoleIrq() {
        PlicDevice p = this.plic;
        RiscVCpu c = this.cpu;
        if (p != null && c != null) {
            p.updateCsrs(c.getCsrs());
        }
        unparkHart(0);
    }

    private OcConsoleBridge.ReplySink getActiveConsoleSink() {
        return getActiveConsoleSink(false);
    }

    private OcConsoleBridge.ReplySink getActiveConsoleSink(final boolean deferNativeRam) {
        final VirtioConsoleDevice hvc = this.virtioConsole;
        final Uart16550Device u = this.uart;
        boolean routeToHvc = !isEdk2PreOsActive() && hvc != null
            && hvc.isDriverReady()
            && hvc.hasTxActivity()
            && (virtioConsoleLastTx || u == null || !u.isRxIrqEnabled());
        if (routeToHvc) {
            return new OcConsoleBridge.BoundedReplySink() {

                @Override
                public void pushRxBytes(byte[] bytes) {
                    if (deferNativeRam || isNativeRamActive()) {
                        hvc.enqueueRxBytes(bytes);
                        pendingVirtioInputFlush = true;
                        return;
                    }
                    if (Thread.currentThread() == activeWorkerThread) {
                        hvc.pushRxBytes(bytes);
                        return;
                    }
                    if (!javaSliceExecLock.tryLock()) {
                        hvc.enqueueRxBytes(bytes);
                        pendingVirtioInputFlush = true;
                        return;
                    }
                    try {
                        hvc.pushRxBytes(bytes);
                    } finally {
                        javaSliceExecLock.unlock();
                    }
                }

                @Override
                public int getAvailableRxBytes() {
                    return hvc.getAvailableRxSpace();
                }

                @Override
                public boolean pushFramedRxBytes(byte[] prefix, byte[] payload, byte[] suffix) {
                    if (deferNativeRam || isNativeRamActive()) {
                        boolean ok = hvc.pushFramedRxBytes(prefix, payload, suffix, false);
                        if (ok) {
                            pendingVirtioInputFlush = true;
                        }
                        return ok;
                    }
                    if (Thread.currentThread() == activeWorkerThread) {
                        return hvc.pushFramedRxBytes(prefix, payload, suffix, true);
                    }
                    if (!javaSliceExecLock.tryLock()) {
                        boolean ok = hvc.pushFramedRxBytes(prefix, payload, suffix, false);
                        if (ok) {
                            pendingVirtioInputFlush = true;
                        }
                        return ok;
                    }
                    try {
                        return hvc.pushFramedRxBytes(prefix, payload, suffix, true);
                    } finally {
                        javaSliceExecLock.unlock();
                    }
                }
            };
        }
        if (u != null) {
            return new OcConsoleBridge.BoundedReplySink() {

                @Override
                public void pushRxBytes(byte[] bytes) {
                    u.pushRxBytes(bytes);
                }

                @Override
                public int getAvailableRxBytes() {
                    return u.getAvailableRxSpace();
                }

                @Override
                public boolean pushFramedRxBytes(byte[] prefix, byte[] payload, byte[] suffix) {
                    return u.pushFramedRxBytes(prefix, payload, suffix);
                }
            };
        }
        return null;
    }

    private static int clampInt(int value, int min, int max) {
        if (value < min) {
            return min;
        }
        if (value > max) {
            return max;
        }
        return value;
    }

    private void bindScreenT4Listener(IScreenT4Host screen) {
        IScreenT4Host orig = (screen != null && !screen.isHostInvalidOrUnloaded()) ? screen.resolveHost() : null;
        IScreenT4Host prev = this.attachedScreenT4;
        List<IScreenT4Host> prevMirrors = this.mirroredScreenT4Hosts;
        List<IScreenT4Host> nextMirrors = (orig != null) ? findEligibleMirroredScreenT4Hosts(orig)
            : Collections.<IScreenT4Host>emptyList();
        List<IScreenT4Host> nextAll = buildActiveScreenT4HostsList(orig, nextMirrors);

        if (prev != null) {
            IScreenT4Host prevOrig = prev.isHostInvalidOrUnloaded() ? prev : prev.resolveHost();
            if (prevOrig != null && !containsHostByIdentity(nextAll, prevOrig)) {
                detachSingleScreenT4Host(prev, false);
                this.lastT4RemoteViewersByHost.remove(prevOrig);
                this.pendingFullCatchupT4Hosts.remove(prevOrig);
            }
        }
        for (int i = 0; i < prevMirrors.size(); i++) {
            IScreenT4Host pm = prevMirrors.get(i);
            if (pm == null) {
                continue;
            }
            IScreenT4Host pmOrig = pm.isHostInvalidOrUnloaded() ? pm : pm.resolveHost();
            if (pmOrig != null && !containsHostByIdentity(nextAll, pmOrig)) {
                detachSingleScreenT4Host(pm, false);
                this.lastT4RemoteViewersByHost.remove(pmOrig);
                this.pendingFullCatchupT4Hosts.remove(pmOrig);
            }
        }

        this.attachedScreenT4 = orig;
        this.mirroredScreenT4Hosts = nextMirrors;
        this.activeScreenT4Hosts = nextAll;
        this.pendingScreenT4Bind = (orig == null);
        if (orig == null) {
            deactivateActiveDirectSwapchain();
            return;
        }
        for (int i = 0; i < nextAll.size(); i++) {
            IScreenT4Host h = nextAll.get(i);
            if (i > 0) {
                alignMirrorBufferToPrimary(orig, h);
            }
            h.setInputListener(this.screenT4InputListener);
            h.setClientDisplayState(true, this.screenT4WasPixelMode);
            this.pendingFullCatchupT4Hosts.add(h);
        }
        if (this.gfxAccel != null) {
            GraphicsAcceleratorEnvironment gfxEnv = this.attachedGfxAccelEnv;
            if (gfxEnv != null) {
                gfxEnv.bindRuntimeDevices(this.gfxAccel, this.virtioGfxChannel, orig, nextMirrors);
            } else if (hasGraphicsAcceleratorComponent()) {
                boolean wantTurbo = this.gfxAccel.isTurboMode();
                for (int i = 0; i < nextAll.size(); i++) {
                    nextAll.get(i)
                        .setTurboStreamingEnabled(wantTurbo);
                }
            }
        }
    }

    private final class ScreenT4InputListener implements TileEntityScreenT4.GuiLifecycleInputListener,
        TileEntityScreenT4.InputReleaseListener, TileEntityScreenT4.ClipboardInputListener {

        @Override
        public void onGuiClosed(UUID playerId) {
            releaseHeldInputs();
            closeDanglingConsoleBracketedPaste(isNativeRamActive());
        }

        @Override
        public void onReleaseAllInputs(UUID playerId) {
            releaseHeldInputs();
        }

        @Override
        public void onClipboard(String text, String playerName, boolean start, boolean end) {
            if (text == null || text.isEmpty()) {
                return;
            }
            String normalizedLf = PacketScreenT4Clipboard.normalizeLf(text);
            // Tee full lossless UTF-8 clipboard signal into OC World Bridge (strictly isolated
            // to this VM — zero broadcast on shared OC cables!).
            VirtioOcBridgeDevice ocBridge = virtioOcBridge;
            if (ocBridge != null && !normalizedLf.isEmpty()) {
                IScreenT4Host t4 = attachedScreenT4;
                IScreenT4Host origT4 = (t4 != null) ? t4.resolveHost() : null;
                String screenAddr = (origT4 != null && origT4.node() != null && origT4.node().address() != null)
                    ? origT4.node().address()
                    : "";
                ocBridge.offerOcSignal(
                    "clipboard",
                    new Object[] { screenAddr, normalizedLf, (playerName != null) ? playerName : "" },
                    false);
                pendingVirtioInputFlush = true;
            }

            boolean deferNative = isNativeRamActive();
            Thread hart0 = hartThreads[0];
            boolean decoupledRunning = (hart0 != null && hart0.isAlive());
            if (isScreenT4PixelKeyboardInputActive()) {
                // Pixel mode: route EXCLUSIVELY to paced VirtIO Keyboard synthesis, never ttyS0/hvc0!
                enqueuePixelPaste(normalizedLf, start);
                if (decoupledRunning) {
                    pendingVirtioInputFlush = true;
                } else {
                    drainPendingPixelPaste(deferNative, true);
                }
                unparkHart(0);
                return;
            }
            // Text mode (or UEFI / pre-driver): route EXCLUSIVELY to backpressure-paced console paste!
            long nowNanos = System.nanoTime();
            enqueueConsolePaste(text, start, end, nowNanos);
            if (decoupledRunning) {
                pendingVirtioInputFlush = true;
            } else {
                drainPendingConsolePaste(deferNative, true, nowNanos);
            }
            unparkHart(0);
        }

        @Override
        public void onKeyEvent(int lwjglKeyCode, int linuxKeyCode, char typedChar, boolean pressed, int modifiers) {
            if (isScreenT4VirtioKeyboardInputActive()) {
                // Pixel mode with VirtIO-Input (e.g. Linux): route EXCLUSIVELY to VirtIO Keyboard (IRQ 11),
                // never xHCI and never ttyS0/hvc0 (zero double-input!).
                VirtioInputDevice dev = virtioInput;
                if (dev != null && linuxKeyCode > 0) {
                    dev.pushKey(linuxKeyCode, pressed);
                    flushVirtioInputAndIrq(dev);
                }
                return;
            }
            if (isScreenT4XhciKeyboardInputActive()) {
                // Pixel mode with USB xHCI HID Keyboard (e.g. LiberNT/Windows): route EXCLUSIVELY to xHCI!
                XhciUsbPciDevice xhci = xhciUsb;
                int effLinuxKey = (linuxKeyCode > 0) ? linuxKeyCode : VirtioInputDevice.lwjglToLinuxKey(lwjglKeyCode);
                if (xhci != null && effLinuxKey > 0) {
                    xhci.pushLinuxKey(effLinuxKey, pressed);
                    flushXhciInputAndIrq(xhci);
                }
                return;
            }
            // Release any lingering key still held in VirtIO or xHCI Keyboard if a mode switch happened
            // between key-down and key-up so guest input drivers never get stuck autorepeating.
            if (!pressed) {
                VirtioInputDevice dev = virtioInput;
                if (dev != null && linuxKeyCode > 0 && dev.isKeyPressed(linuxKeyCode)) {
                    dev.pushKey(linuxKeyCode, false);
                    flushVirtioInputAndIrq(dev);
                }
                XhciUsbPciDevice xhci = xhciUsb;
                int effLinuxKey = (linuxKeyCode > 0) ? linuxKeyCode : VirtioInputDevice.lwjglToLinuxKey(lwjglKeyCode);
                if (xhci != null && effLinuxKey > 0 && xhci.isLinuxKeyPressed(effLinuxKey)) {
                    xhci.pushLinuxKey(effLinuxKey, false);
                    flushXhciInputAndIrq(xhci);
                }
                return;
            }
            // Text mode (or UEFI / pre-driver): route EXCLUSIVELY to OcConsoleBridge (ttyS0/hvc0), never
            // VirtIO-Input or xHCI!
            forwardScreenT4KeyToConsole(lwjglKeyCode, typedChar, modifiers);
            flushConsoleIrq();
            if (isNativeRamActive()) {
                pendingVirtioInputFlush = true;
                unparkHart(0);
            }
        }

        @Override
        public void onMouseMove(int px, int py, int screenWidth, int screenHeight, int heldButton, int keyMods) {
            if (isScreenT4VirtioPointerInputActive()) {
                VirtioInputDevice dev = activePixelPointerDevice();
                if (dev != null) {
                    pushPixelPointerMove(dev, px, py, screenWidth, screenHeight);
                    flushVirtioInputAndIrq(dev);
                }
                return;
            }
            if (isScreenT4XhciPointerInputActive()) {
                XhciUsbPciDevice xhci = xhciUsb;
                if (xhci != null) {
                    pushXhciPointerMove(xhci, px, py, screenWidth, screenHeight);
                    flushXhciInputAndIrq(xhci);
                }
                return;
            }
            OcConsoleBridge bridge = consoleBridge;
            OcConsoleBridge.ReplySink sink = getActiveConsoleSink(isNativeRamActive());
            if (bridge != null && sink != null) {
                int col = clampInt((px / 8) + 1, 1, bridge.getWidth());
                int row = clampInt((py / 16) + 1, 1, bridge.getHeight());
                boolean emitted = (heldButton >= 0 && heldButton <= 2)
                    ? bridge.feedMouseDrag(sink, col, row, heldButton, keyMods)
                    : bridge.feedMouseMove(sink, col, row, keyMods);
                if (emitted) {
                    flushConsoleIrq();
                    if (isNativeRamActive()) {
                        pendingVirtioInputFlush = true;
                    }
                }
            }
        }

        @Override
        public void onMouseButton(int button, boolean pressed, int px, int py, int screenWidth, int screenHeight,
            int keyMods) {
            if (isScreenT4VirtioPointerInputActive()) {
                VirtioInputDevice dev = activePixelPointerDevice();
                if (dev != null) {
                    pushPixelPointerMove(dev, px, py, screenWidth, screenHeight);
                    dev.pushMouseButton(button, pressed);
                    flushVirtioInputAndIrq(dev);
                }
                return;
            }
            if (isScreenT4XhciPointerInputActive()) {
                XhciUsbPciDevice xhci = xhciUsb;
                if (xhci != null) {
                    pushXhciPointerMove(xhci, px, py, screenWidth, screenHeight);
                    xhci.pushMouseButton(button, pressed);
                    flushXhciInputAndIrq(xhci);
                }
                return;
            }
            OcConsoleBridge bridge = consoleBridge;
            OcConsoleBridge.ReplySink sink = getActiveConsoleSink(isNativeRamActive());
            if (bridge != null && sink != null && button >= 0 && button <= 2) {
                int col = clampInt((px / 8) + 1, 1, bridge.getWidth());
                int row = clampInt((py / 16) + 1, 1, bridge.getHeight());
                boolean emitted = pressed ? bridge.feedMousePress(sink, col, row, button, keyMods)
                    : bridge.feedMouseRelease(sink, col, row, button, keyMods);
                if (emitted) {
                    flushConsoleIrq();
                    if (isNativeRamActive()) {
                        pendingVirtioInputFlush = true;
                    }
                }
            }
        }

        @Override
        public void onMouseScroll(int delta, int px, int py, int screenWidth, int screenHeight, int keyMods) {
            if (isScreenT4VirtioPointerInputActive()) {
                VirtioInputDevice dev = activePixelPointerDevice();
                if (dev != null) {
                    pushPixelPointerMove(dev, px, py, screenWidth, screenHeight);
                    dev.pushMouseWheel(delta);
                    flushVirtioInputAndIrq(dev);
                }
                return;
            }
            if (isScreenT4XhciPointerInputActive()) {
                XhciUsbPciDevice xhci = xhciUsb;
                if (xhci != null) {
                    pushXhciPointerMove(xhci, px, py, screenWidth, screenHeight);
                    xhci.pushMouseWheel(delta);
                    flushXhciInputAndIrq(xhci);
                }
                return;
            }
            OcConsoleBridge bridge = consoleBridge;
            OcConsoleBridge.ReplySink sink = getActiveConsoleSink(isNativeRamActive());
            if (bridge != null && sink != null) {
                int col = clampInt((px / 8) + 1, 1, bridge.getWidth());
                int row = clampInt((py / 16) + 1, 1, bridge.getHeight());
                if (bridge.feedMouseWheel(sink, col, row, delta, keyMods)) {
                    flushConsoleIrq();
                    if (isNativeRamActive()) {
                        pendingVirtioInputFlush = true;
                    }
                }
            }
        }
    }

    /**
     * Reconciles the VM's primary {@link #attachedScreenT4} and {@link #mirroredScreenT4Hosts} on
     * the Minecraft server thread using physical-first sticky primary selection:
     * <ul>
     * <li>If any physical {@link TileEntityScreenT4} is connected, keeps the currently attached
     * physical primary if still valid &amp; connected, else promotes the first physical T4 screen.
     * A physical screen is never evicted or blanked by a {@link SmartTerminalServer} or by a
     * lower-UUID physical T4 screen.</li>
     * <li>If no physical T4 screen is connected, keeps the current {@link SmartTerminalServer}
     * primary if still connected, else attaches the first available {@link SmartTerminalServer}.</li>
     * <li>Mirrors output, input, display state, and Turbo mode onto all other live
     * {@link SmartTerminalServer}s on the network that are not owned by another VM.</li>
     * <li>Surviving hosts (e.g., primary {@code SmartTerminalServer} demoted to mirror when a
     * physical T4 hot-plugs, or mirror promoted to primary when physical T4 unplugs) transition
     * seamlessly without blanking; only removed hosts are detached and cleared.</li>
     * </ul>
     *
     * @return {@code true} if the primary or mirror roster changed
     */
    private boolean reconcileScreenT4HostsOnServerThread() {
        IScreenT4Host prevPrimaryRaw = this.attachedScreenT4;
        IScreenT4Host prevPrimary = (prevPrimaryRaw != null)
            ? (prevPrimaryRaw.isHostInvalidOrUnloaded() ? prevPrimaryRaw : prevPrimaryRaw.resolveHost())
            : null;
        List<IScreenT4Host> prevMirrors = this.mirroredScreenT4Hosts;
        List<IScreenT4Host> prevAll = new ArrayList<IScreenT4Host>(1 + prevMirrors.size());
        if (prevPrimary != null) {
            prevAll.add(prevPrimary);
        }
        for (int i = 0; i < prevMirrors.size(); i++) {
            IScreenT4Host m = prevMirrors.get(i);
            if (m != null) {
                IScreenT4Host mOrig = m.isHostInvalidOrUnloaded() ? m : m.resolveHost();
                if (mOrig != null && !containsHostByIdentity(prevAll, mOrig)) {
                    prevAll.add(mOrig);
                }
            }
        }

        List<IScreenT4Host> liveAll = findAllRawScreenT4Hosts();
        List<IScreenT4Host> liveEligible = new ArrayList<IScreenT4Host>(liveAll.size());
        IScreenT4Host firstPhysical = null;
        for (int i = 0; i < liveAll.size(); i++) {
            IScreenT4Host h = liveAll.get(i);
            if (h != null && !h.isHostInvalidOrUnloaded() && !isOwnedByOtherVm(h)) {
                liveEligible.add(h);
                if (firstPhysical == null && isPhysicalScreenT4(h)) {
                    firstPhysical = h;
                }
            }
        }

        boolean prevPrimaryConnected = (prevPrimary != null && !prevPrimary.isHostInvalidOrUnloaded()
            && containsHostByIdentity(liveEligible, prevPrimary));
        IScreenT4Host desiredPrimary;
        if (firstPhysical != null) {
            desiredPrimary = (prevPrimaryConnected && isPhysicalScreenT4(prevPrimary)) ? prevPrimary : firstPhysical;
        } else if (prevPrimaryConnected) {
            desiredPrimary = prevPrimary;
        } else if (!liveEligible.isEmpty()) {
            desiredPrimary = liveEligible.get(0);
        } else {
            desiredPrimary = null;
        }

        List<IScreenT4Host> desiredMirrors;
        if (desiredPrimary == null) {
            desiredMirrors = Collections.emptyList();
        } else {
            List<IScreenT4Host> mirrors = null;
            for (int i = 0; i < liveEligible.size(); i++) {
                IScreenT4Host h = liveEligible.get(i);
                if (h != desiredPrimary && h instanceof SmartTerminalServer) {
                    if (mirrors == null) {
                        mirrors = new ArrayList<IScreenT4Host>(2);
                    }
                    mirrors.add(h);
                }
            }
            desiredMirrors = (mirrors == null || mirrors.isEmpty()) ? Collections.<IScreenT4Host>emptyList()
                : Collections.unmodifiableList(mirrors);
        }

        List<IScreenT4Host> nextAll = buildActiveScreenT4HostsList(desiredPrimary, desiredMirrors);

        // Cleanly detach and clear ONLY hosts that left this VM's active set.
        for (int i = 0; i < prevAll.size(); i++) {
            IScreenT4Host removed = prevAll.get(i);
            if (!containsHostByIdentity(nextAll, removed)) {
                detachSingleScreenT4Host(removed, true);
                this.lastT4RemoteViewersByHost.remove(removed);
                this.pendingFullCatchupT4Hosts.remove(removed);
            }
        }

        if (desiredPrimary == null) {
            boolean hadAny = (prevPrimaryRaw != null || !prevMirrors.isEmpty());
            if (hadAny) {
                clearPendingPasteQueues(false);
                deactivateActiveDirectSwapchain();
                this.attachedScreenT4 = null;
                this.mirroredScreenT4Hosts = Collections.emptyList();
                this.activeScreenT4Hosts = Collections.emptyList();
                this.lastT4RemoteViewersByHost.clear();
                this.pendingFullCatchupT4Hosts.clear();
                this.screenT4WasPixelMode = false;
                this.screenT4WasVirtioGpu = false;
                this.screenT4WasGfxAccel = false;
                this.lastScreenT4ResGen = -1;
                this.pendingScreenT4Bind = true;
                releaseHeldInputs();
                return true;
            }
            this.pendingScreenT4Bind = hasT4DisplayDevices();
            return false;
        }

        boolean primaryChanged = (desiredPrimary != prevPrimary) || (desiredPrimary != prevPrimaryRaw);
        boolean mirrorsChanged = !sameHostListByIdentity(prevMirrors, desiredMirrors);

        this.attachedScreenT4 = desiredPrimary;
        this.mirroredScreenT4Hosts = desiredMirrors;
        this.activeScreenT4Hosts = nextAll;
        this.pendingScreenT4Bind = false;

        for (int i = 0; i < nextAll.size(); i++) {
            IScreenT4Host h = nextAll.get(i);
            boolean isNewHost = !containsHostByIdentity(prevAll, h);
            if (i > 0) {
                alignMirrorBufferToPrimary(desiredPrimary, h);
            }
            if (h.getInputListener() != this.screenT4InputListener) {
                h.setInputListener(this.screenT4InputListener);
            }
            if (isNewHost) {
                h.setClientDisplayState(true, this.screenT4WasPixelMode);
                this.pendingFullCatchupT4Hosts.add(h);
            }
        }

        if (desiredPrimary != prevPrimary) {
            this.lastScreenT4ResGen = -1;
        }
        return primaryChanged || mirrorsChanged;
    }

    private void bindScreenT4IfPresent() {
        if (!hasAnyGpuForT4()) {
            suspendScreenT4OutputForMissingGpu();
            return;
        }
        if (!hasT4DisplayDevices() && !this.pendingScreenT4Bind && this.attachedScreenT4 == null) {
            return;
        }
        reconcileScreenT4HostsOnServerThread();
        IScreenT4Host primary = this.attachedScreenT4;
        if (primary == null) {
            return;
        }
        List<IScreenT4Host> allHosts = this.activeScreenT4Hosts;
        if (this.gfxAccel != null) {
            GraphicsAcceleratorEnvironment env = this.attachedGfxAccelEnv;
            if (env == null) {
                env = findGraphicsAcceleratorEnvironment();
                this.attachedGfxAccelEnv = env;
            }
            if (env != null && hasGraphicsAcceleratorComponent()) {
                env.bindRuntimeDevices(this.gfxAccel, this.virtioGfxChannel, primary, this.mirroredScreenT4Hosts);
            } else {
                boolean wantTurbo = hasGraphicsAcceleratorComponent() && this.gfxAccel.isTurboMode();
                for (int i = 0; i < allHosts.size(); i++) {
                    allHosts.get(i)
                        .setTurboStreamingEnabled(wantTurbo);
                }
            }
        }
    }

    private void forwardScreenT4KeyToConsole(int lwjglKeyCode, char typedChar, int modifiers) {
        boolean appCursorKeys = (consoleBridge != null && consoleBridge.isApplicationCursorKeys());
        OcConsoleBridge.ReplySink sink = getActiveConsoleSink(isNativeRamActive());
        if (sink == null) {
            return;
        }
        byte[] seq = encodeKeyForConsole(lwjglKeyCode, typedChar, modifiers, appCursorKeys);
        if (seq != null && seq.length > 0) {
            sink.pushRxBytes(seq);
        }
    }

    static byte[] encodeKeyForConsole(int lwjglKey, char typedChar, int modifiers, boolean appCursorKeys) {
        return TileEntityScreenT4.encodeConsoleKeyBytes(lwjglKey, typedChar, modifiers, appCursorKeys);
    }

    private void flushVirtioBlocks(boolean forceSync) {
        for (int i = 0; i < virtioBlocks.size(); i++) {
            VirtioBlockDevice dev = virtioBlocks.get(i);
            if (dev != null && dev.getBackend() != null) {
                flushBackend(dev.getBackend(), forceSync);
            }
        }
        VirtioScsiDevice scsi = this.virtioScsi;
        if (scsi != null) {
            for (int t = 0; t < VirtioScsiDevice.MAX_TARGETS; t++) {
                VirtioBlockDevice.BlockBackend backend = scsi.getBackend(t);
                if (backend != null) {
                    flushBackend(backend, forceSync);
                }
            }
        }
    }

    private File resolveOrEnsureEdk2NvramFile() {
        File existing = this.edk2NvramFile;
        if (existing != null) {
            return existing;
        }
        File dir = UefiNvramStore.resolveNvramDirectory(collectAttachedHostFiles());
        if (dir == null) {
            return null;
        }
        String name = this.edk2NvramFileName;
        if (name == null || name.isEmpty()) {
            name = UefiNvramStore.buildNvramFileName(resolveMachineAddress());
        }
        File resolved = UefiNvramStore.resolveSafeNvramFile(dir, name);
        if (resolved == null) {
            name = UefiNvramStore.buildNvramFileName(resolveMachineAddress());
            resolved = UefiNvramStore.resolveSafeNvramFile(dir, name);
        }
        if (resolved != null) {
            this.edk2NvramFileName = name;
            this.edk2NvramFile = resolved;
        }
        return resolved;
    }

    /**
     * Persists dirty EDK II {@code PFlash1} NVRAM state atomically to
     * {@code <worldSave>/ocriscv/uefi_vars/<sanitizedMachineAddr>.vars}.
     *
     * <p>
     * Dirty-gated: returns {@code false} immediately when {@code PFlash1} has no unwritten
     * CFI01 writes/erases. When {@code forceSync} is {@code false}, coalesces writes for ~500 ms
     * after the last CFI mutation to avoid per-write fsync churn during Setup/BDS bursts.
     */
    public boolean flushUefiNvram(boolean forceSync) {
        PFlashCfi01Device nv = this.pflash1;
        if (!this.edk2Mode || nv == null || !nv.isDirty()) {
            return false;
        }
        if (!forceSync) {
            long elapsed = System.nanoTime() - nv.getLastDirtyNanos();
            if (elapsed < NVRAM_COALESCE_NANOS) {
                return false;
            }
        }
        File target = resolveOrEnsureEdk2NvramFile();
        if (target == null) {
            return false;
        }
        synchronized (edk2NvramIoLock) {
            if (!nv.isDirty()) {
                return false;
            }
            try {
                if (forceSync) {
                    UefiNvramStore.saveAtomic(target, nv);
                } else {
                    UefiNvramStore.saveAsync(target, nv);
                }
                return true;
            } catch (IOException e) {
                OcRiscVMod.LOG.warn(
                    "Failed to persist UEFI NVRAM '{}' for machine {}: {}",
                    target,
                    resolveMachineAddress(),
                    e.getMessage());
                return false;
            }
        }
    }

    private void detachEdk2Devices(boolean flushNvram) {
        if (flushNvram) {
            flushUefiNvram(true);
        }
        NativeExecutionSession session = this.nativeSession;
        if (session != null && session.isOpen()) {
            session.detachPFlash(0);
            session.detachPFlash(1);
        }
        this.pflash0 = null;
        this.pflash1 = null;
        this.fwCfg = null;
        this.goldfishRtc = null;
        this.edk2NvramFile = null;
        this.edk2NvramFileName = null;
        this.edk2Mode = false;
        this.edk2OsEntered = false;
        this.edk2PreOsGpuScanoutSeen = false;
        this.edk2ExitBootServicesObserved = false;
        OcConsoleBridge bridge = this.consoleBridge;
        if (bridge != null) {
            bridge.setAllowGuestWindowResize(false);
        }
    }

    /**
     * Detects the one-way low-VA -&gt; high-VA ({@code 0xFFFF_FF...}) OS kernel takeover transition
     * under EDK II UEFI, latching {@link #edk2OsEntered} and clearing any stale firmware
     * {@code VirtioGpuDxe} scanout before Linux probes {@code virtio-gpu.ko}.
     */
    private void updateEdk2OsTransition() {
        if (!this.edk2Mode || this.edk2OsEntered) {
            return;
        }
        RiscVCpu c = this.cpu;
        if (c != null && (c.getPc() & (1L << 63)) != 0L) {
            this.edk2OsEntered = true;
            VirtioGpuDevice gpu = this.virtioGpu;
            BochsDisplayPciDevice bochs = this.bochsDisplay;
            FramebufferDevice fb = this.framebuffer;
            boolean hadVisibleGop = (gpu != null && gpu.hasVisibleScanoutContent())
                || (bochs != null && bochs.isDisplayEnabled()
                    && (this.edk2ExitBootServicesObserved || (fb != null && fb.hasPixelWrites())));
            if (!this.edk2ExitBootServicesObserved) {
                this.edk2ExitBootServicesObserved = true;
                if (fb != null) {
                    fb.clearPixelWritesFlag();
                }
            }
            OcConsoleBridge bridge = this.consoleBridge;
            if (bridge != null) {
                bridge.restorePhysicalSize();
                if (hadVisibleGop) {
                    bridge.reset();
                }
                this.pendingConsoleResolutionSync = true;
            }
            if (gpu != null && gpu.hasActiveScanout()) {
                gpu.reset();
            }
        }
    }

    private static void flushBackend(VirtioBlockDevice.BlockBackend backend, boolean forceSync) {
        if (backend == null || backend.isReadOnly()) {
            return;
        }
        try {
            if (backend instanceof SparseDiskBlockBackend) {
                if (forceSync) {
                    ((SparseDiskBlockBackend) backend).flushSync();
                } else {
                    ((SparseDiskBlockBackend) backend).flushAsync();
                }
            } else if (backend instanceof OcFloppyBlockBackend) {
                if (((OcFloppyBlockBackend) backend).isDirty()) {
                    backend.flush();
                }
            } else if (forceSync) {
                backend.flush();
            }
        } catch (IOException ignored) {}
    }

    private void closeVirtioScsi() {
        closeVirtioScsi(true);
    }

    private void closeVirtioScsi(boolean syncDiskClose) {
        XhciUsbPciDevice xhci = this.xhciUsb;
        synchronized (diskAttachmentLock) {
            if (xhci != null) {
                xhci.detachAllStorageDevices(false);
            }
            Arrays.fill(scsiTargetToUsbPort, 0);
            Arrays.fill(usbPortStorageDevices, null);
        }
        lastUsbMirrorEligible = false;
        VirtioScsiDevice scsi = this.virtioScsi;
        if (scsi != null) {
            clearOpticalBurnerActiveFlagsOnClose(scsi);
            List<VirtioBlockDevice.BlockBackend> detached = scsi.detachAllBackends();
            for (int i = 0; i < detached.size(); i++) {
                VirtioBlockDevice.BlockBackend b = detached.get(i);
                closeBackendQuietly(b, syncDiskClose);
            }
        }
        synchronized (diskAttachmentLock) {
            this.virtioScsi = null;
            Arrays.fill(scsiTargetBindings, null);
        }
        scsiStorageSyncDirty = false;
        scsiPollTickCounter = 0;
        scsiFloppyFlushTickCounter = 0;
    }

    private void finalizeOpticalBurnerDisconnect(ScsiTargetBinding b, VirtioBlockDevice.BlockBackend rawBackend) {
        if (b == null || !b.isOpticalBurner) {
            return;
        }
        TileEntityOpticalBurner burner = null;
        try {
            if (b.driveComponentAddr != null) {
                Component comp = findVisibleComponent(b.driveComponentAddr);
                if (comp != null && comp.host() instanceof TileEntityOpticalBurner) {
                    burner = (TileEntityOpticalBurner) comp.host();
                }
            }
            if (burner == null && b.opticalBurnerRef != null) {
                burner = b.opticalBurnerRef.get();
            }
            if (burner != null) {
                OpticalScsiMediaBackend opt = (rawBackend instanceof OpticalScsiMediaBackend)
                    ? (OpticalScsiMediaBackend) rawBackend
                    : null;
                burner.finishScsiDisconnect(opt);
            }
        } catch (Throwable ignored) {}
    }

    private void clearOpticalBurnerActiveFlagsOnClose(VirtioScsiDevice scsi) {
        for (int t = VirtioScsiDevice.OPTICAL_TARGET_START; t <= VirtioScsiDevice.OPTICAL_TARGET_END; t++) {
            ScsiTargetBinding b = scsiTargetBindings[t];
            if (b == null || !b.isOpticalBurner) {
                continue;
            }
            finalizeOpticalBurnerDisconnect(b, scsi.getBackend(t));
        }
    }

    private void closeVirtioBlocks() {
        closeVirtioBlocks(false, true);
    }

    private void closeVirtioBlocks(boolean onServerThread) {
        closeVirtioBlocks(onServerThread, true);
    }

    private void closeVirtioBlocks(boolean onServerThread, boolean syncDiskClose) {
        closeVirtioNet(onServerThread);
        closeVirtioScsi(syncDiskClose);
        List<VirtioBlockDevice> toClose;
        synchronized (diskAttachmentLock) {
            toClose = new ArrayList<VirtioBlockDevice>(virtioBlocks);
        }
        for (int i = 0; i < toClose.size(); i++) {
            VirtioBlockDevice dev = toClose.get(i);
            if (dev != null && dev.getBackend() != null) {
                closeBackendQuietly(dev.getBackend(), syncDiskClose);
            }
        }
        synchronized (diskAttachmentLock) {
            virtioBlocks.clear();
            virtioBlockMetas.clear();
            bootVirtioBlkComponentAddrs.clear();
            bootVirtioBlkHostPaths.clear();
        }
        if (physicalBus != null && syscon != null) {
            registerCoreDevices();
        }
    }

    @Override
    public boolean initialize() {
        if (machine == null || machine.host() == null) {
            return false;
        }
        if (!recomputeMemory(
            machine.host()
                .internalComponents())) {
            return false;
        }

        disposeAllValues();
        initPlatform(new RamMemory(RamMemory.RAM_BASE, memoryBytes));
        synchronized (hartLifecycleLock) {
            resetHartStopStateIfNoLiveHartsLocked();
        }
        setCachedMachineState(true, false);
        registerActiveArchitecture(this.machine, this);
        this.initialized = false;
        this.pendingSync = null;
        this.waitingForSignal = false;
        this.bufferedSignal = null;
        this.pendingOverflowResult = null;
        this.pendingExternalSnapshot = null;
        this.pendingUnloadSnapshot = false;
        this.snapshotWrittenThisLifecycle = false;
        this.lastWrittenSnapshotPointer = null;
        return true;
    }

    @Override
    public void close() {
        stopAndJoinAllHartThreads();
        setCachedMachineState(false, false);
        clearPendingPasteQueues(true);
        unregisterActiveArchitecture(this.machine, this);
        boolean syncDiskClose = OcRiscVMod.isServerStopping() || this.pendingUnloadSnapshot
            || this.snapshotWrittenThisLifecycle;
        // On server shutdown / world unload / snapshot save, perform synchronous disk fsync;
        // on user power-button stop, write dirty .svhd chunks to OS page cache and hand off
        // blocking FD.sync() + raf.close() to the background disk flusher daemon (with reopen coordination).
        if (syncDiskClose) {
            flushVirtioBlocks(true);
        }
        flushUefiNvram(true);
        detachScreenT4Display(
            !(pendingUnloadSnapshot || snapshotWrittenThisLifecycle || OcRiscVMod.isServerStopping()));
        detachEdk2Devices(false);
        closeNativeSession();
        detachOcBridge();
        detachAudioDevices(false);
        closeVirtioBlocks(true, syncDiskClose);
        disposeAllValues();
        resetTelemetry();
        updateExecutionModeState(ExecutionMode.JAVA_INTERPRETER, "machine closed");
        this.cpu = null;
        this.harts = new RiscVCpu[1];
        this.numHarts = 1;
        this.physicalBus = null;
        this.syscon = null;
        this.clint = null;
        this.plic = null;
        this.uart = null;
        this.virtioConsole = null;
        this.virtioConsoleLastTx = false;
        this.sbiHandler = null;
        this.uefiFirmware = null;
        this.consoleBridge = null;
        this.linuxMode = false;
        this.initialized = false;
        this.pendingMemoryBytes = -1L;
        this.netPolicySyncDirty = false;
        this.netPolicySyncedOnce = false;
        this.lastInternetCardPresent = false;
        this.peripheralSyncDirty = false;
        this.screenT4TopologyDirty = false;
        this.storageWarnThrottleMs.clear();
        this.pendingSync = null;
        this.waitingForSignal = false;
        this.bufferedSignal = null;
        this.pendingOverflowResult = null;
        this.pendingExternalSnapshot = null;
        this.pendingUnloadSnapshot = false;
        this.snapshotWrittenThisLifecycle = false;
        this.lastWrittenSnapshotPointer = null;
    }

    @Override
    public void onConnect() {
        // Complete any deferred external snapshot restore once OC network components connect.
        if (pendingExternalSnapshot != null) {
            tryRestorePendingExternalSnapshot(false);
        }
        // Bind Tier 4 TrueColor Screen listener if restored from snapshot before network connect,
        // or blank & detach if no GPU ("gpu" / "riscv_gpu") is installed.
        if (!hasAnyGpuForT4()) {
            suspendScreenT4OutputForMissingGpu();
        } else if (pendingScreenT4Bind || (attachedScreenT4 == null && hasT4DisplayDevices())) {
            bindScreenT4IfPresent();
        }
        // Sync live GPU/T4 resolution and bound screen keyboards after world/snapshot reload.
        if (pendingConsoleResolutionSync) {
            syncLiveConsoleResolutionOnServerThread(resolveAttachedScreenT4());
        }
        this.boundScreenKeyboardsDirty = true;
        // Restore VirtIO-Net if load() ran before OpenComputers connected network components.
        tryRestorePendingVirtioNet(true);
        if (this.linuxMode) {
            this.netPolicySyncDirty = true;
            this.peripheralSyncDirty = true;
            syncNetPolicyOnServerThread();
            syncHotplugPeripheralsOnServerThread();
        }
        if (this.virtioOcBridge != null && this.virtioOcBridge.isPortAvailable() && this.attachedOcBridgeEnv == null) {
            OcBridgeEnvironment env = findOcBridgeEnvironment();
            if (env != null) {
                this.attachedOcBridgeEnv = env;
                env.bindRuntimeDevice(this.virtioOcBridge);
            }
        }
    }

    @Override
    public void onSignal() {
        // OpenComputers wakes a sleeping machine automatically when a signal is queued;
        // also immediately unpark decoupled vCPU hart 0 for sub-millisecond input latency.
        unparkHart(0);
    }

    @Override
    public void runSynchronized() {
        if (pendingSync == null) {
            return;
        }
        try {
            switch (pendingSync.kind) {
                case BOOT_EEPROM:
                    pendingSync.result = machine.invoke(pendingSync.address, "get", new Object[0]);
                    break;
                case LINUX_BOOT_SCAN:
                    pendingSync.linuxScan = performLinuxBootScan(
                        pendingSync.address,
                        pendingSync.cmdlineOverride,
                        pendingSync.forceEdk2);
                    break;
                case RESTORE_SNAPSHOT:
                    tryRestorePendingExternalSnapshot(pendingSync.finalRestoreAttempt);
                    if (pendingExternalSnapshot != null) {
                        if (pendingSync.finalRestoreAttempt) {
                            resetToColdBootState(pendingExternalSnapshot.consoleFallbackTag);
                        } else {
                            pendingExternalSnapshot.deferredRetryAttempts++;
                            pendingExternalSnapshot.sleepBeforeNextRetry = true;
                        }
                    }
                    break;
                case FLUSH_CONSOLE:
                    if (consoleBridge != null) {
                        consoleBridge.flushToGpu(machine, pendingSync.address, pendingSync.screenAddress);
                        if (uefiFirmware != null && !uefiFirmware.isBootServicesExited()) {
                            uefiFirmware.setConsoleSize(consoleBridge.getWidth(), consoleBridge.getHeight());
                        }
                        if (virtioConsole != null) {
                            virtioConsole.setSize(consoleBridge.getWidth(), consoleBridge.getHeight());
                            if (virtioConsole.getInterruptStatus() != 0) {
                                flushConsoleIrq();
                            }
                        }
                    }
                    break;
                case COMPONENT_INVOKE:
                    pendingSync.result = machine.invoke(pendingSync.address, pendingSync.method, pendingSync.args);
                    break;
                case VALUE_INVOKE:
                    pendingSync.result = machine.invoke(pendingSync.value, pendingSync.method, pendingSync.args);
                    break;
                case PUSH_SIGNAL:
                    pendingSync.result = new Object[] {
                        Boolean.valueOf(machine.signal(pendingSync.address, pendingSync.args)) };
                    break;
                case VALUE_DISPOSE:
                    if (pendingSync.value != null) {
                        pendingSync.value.dispose(machine);
                    }
                    break;
                default:
                    pendingSync.error = new IllegalStateException("Unknown sync call kind");
                    break;
            }
        } catch (Throwable t) {
            pendingSync.error = t;
            if (pendingSync.kind == PendingSync.Kind.RESTORE_SNAPSHOT && pendingExternalSnapshot != null) {
                if (pendingSync.finalRestoreAttempt) {
                    resetToColdBootState(pendingExternalSnapshot.consoleFallbackTag);
                } else {
                    pendingExternalSnapshot.deferredRetryAttempts++;
                    pendingExternalSnapshot.sleepBeforeNextRetry = true;
                }
            }
        }
    }

    @Override
    public ExecutionResult runThreaded(boolean isSynchronizedReturn) {
        // Once an unload/shutdown external snapshot is pending/written or server shutdown is underway,
        // quiesce guest execution until close() so worker threads never busy-spin, contend on
        // synchronized(machine), or mutate .svhd fingerprints during shutdown/unload.
        if (isQuiescingForShutdownOrUnload()) {
            return new ExecutionResult.Sleep(1);
        }

        // 0. If load() ran without initialize() (e.g., coldBootOnReload direct runThreaded), initialize cleanly.
        if (cpu == null) {
            if (!initialize()) {
                return new ExecutionResult.Error("RISC-V CPU not initialized");
            }
        }

        // 1. Handle return from a synchronized server-thread call.
        boolean completedSyncCall = false;
        if (isSynchronizedReturn) {
            PendingSync completed = this.pendingSync;
            this.pendingSync = null;
            if (completed != null) {
                completedSyncCall = true;
                if (completed.kind == PendingSync.Kind.RESTORE_SNAPSHOT) {
                    // Snapshot either restored (initialized=true) or cleanly fell back (initialized=false).
                } else if (completed.kind == PendingSync.Kind.BOOT_EEPROM) {
                    ExecutionResult bootRes = finishBootFromEeprom(completed);
                    if (bootRes != null) {
                        return bootRes;
                    }
                } else if (completed.kind == PendingSync.Kind.LINUX_BOOT_SCAN) {
                    ExecutionResult bootRes = finishLinuxBootScan(completed);
                    if (bootRes != null) {
                        return bootRes;
                    }
                } else if (completed.kind == PendingSync.Kind.FLUSH_CONSOLE) {
                    if (completed.shutdownAfterFlush) {
                        return new ExecutionResult.Shutdown(completed.rebootAfterFlush);
                    }
                    if (completed.sleepAfterFlush) {
                        return new ExecutionResult.Sleep(1);
                    }
                } else if (completed.kind == PendingSync.Kind.PUSH_SIGNAL) {
                    boolean queued = (completed.error == null && completed.result != null
                        && completed.result.length > 0
                        && Boolean.TRUE.equals(completed.result[0]));
                    cpu.setReg(RiscVCpu.REG_A0, queued ? SyscallNumbers.ERR_OK : SyscallNumbers.ERR_QUEUE_FULL);
                    cpu.advancePcAfterEcall();
                    NativeExecutionSession s = this.nativeSession;
                    if (s != null && s.isOpen()) {
                        s.pushHartCpuRegsToNative(0, cpu);
                    }
                } else if (completed.kind == PendingSync.Kind.VALUE_DISPOSE) {
                    cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_OK);
                    cpu.advancePcAfterEcall();
                    NativeExecutionSession s = this.nativeSession;
                    if (s != null && s.isOpen()) {
                        s.pushHartCpuRegsToNative(0, cpu);
                    }
                } else {
                    finishInvokeResult(completed.result, completed.error, completed.outPtr, completed.outCap);
                    cpu.advancePcAfterEcall();
                    NativeExecutionSession s = this.nativeSession;
                    if (s != null && s.isOpen()) {
                        s.pushHartCpuRegsToNative(0, cpu);
                    }
                }
            }
        }

        // 1b. Finalize any deferred external snapshot STRICTLY on the MC server thread via
        // SynchronizedCall! NEVER invoke tryRestorePendingExternalSnapshot() directly on the OC
        // worker thread because restoring TileEntities, optical drives, T4 screens, VirtIO-Net,
        // and OC Bridge mutates Minecraft/OpenComputers server-thread state.
        PendingExternalSnapshot pendingSnap = this.pendingExternalSnapshot;
        if (pendingSnap != null) {
            if (pendingSnap.sleepBeforeNextRetry) {
                pendingSnap.sleepBeforeNextRetry = false;
                return new ExecutionResult.Sleep(1);
            }
            boolean finalAttempt = pendingSnap.deferredRetryAttempts >= MAX_DEFERRED_SNAPSHOT_RESTORE_TICKS;
            this.pendingSync = PendingSync.restoreSnapshot(finalAttempt);
            return new ExecutionResult.SynchronizedCall();
        }

        // 2. Bulletproof cold-boot guard: ALWAYS run full EEPROM/Linux boot whenever !initialized
        // (even if OC saved state SynchronizedReturn and called runThreaded(true) with pendingSync==null!).
        if (!initialized) {
            String eepromAddr = findFirstComponentOfType("eeprom");
            if (eepromAddr == null) {
                return new ExecutionResult.Error("no bootable EEPROM found");
            }
            this.pendingSync = PendingSync.bootEeprom(eepromAddr);
            return new ExecutionResult.SynchronizedCall();
        }

        if (!completedSyncCall && !linuxMode && waitingForSignal) {
            // 3. Resume a blocking SYS_PULL_SIGNAL syscall (M-mode OC ABI).
            ExecutionResult sleepAgain = resumePullSignalWait();
            if (sleepAgain != null) {
                return sleepAgain;
            }
        }

        if (linuxMode) {
            if (shouldUseDecoupledVcpuThreads()) {
                return coordinateDecoupledLinuxHarts();
            }
            return runLinuxSlice();
        }

        cpu.getCsrs()
            .setTimeValue((long) (machine.upTime() * 1000.0));

        if (nativeSession != null && nativeSession.isOpen()) {
            return runNativeMModeSlice();
        }

        // 4. Execute a slice of M-mode RV64GC instructions (preserving full RV64IMAC compatibility).
        if (isAutosaveYieldActive()) {
            return new ExecutionResult.Sleep(0);
        }
        boolean unlimited = OcRiscVConfig.unlimitedExecutionSpeed;
        long remaining = unlimited ? Long.MAX_VALUE : Math.max(1000L, (long) OcRiscVConfig.instructionsPerTickSlice);
        long sliceStartNanos = System.nanoTime();
        long syncNanosStart = SparseDiskBlockBackend.getThreadDiskSyncNanos();
        long sliceLimitNanos = maxSliceNanos();
        boolean wasRunningAtEntry = safeMachineIsRunning(machine);
        long sliceSteps = 0L;

        try {
            while (remaining > 0L) {
                int chunkLimit = (int) Math.min(remaining, JAVA_CHUNK_INSNS);
                for (int i = 0; i < chunkLimit; i++) {
                    RiscVCpu.StepOutcome outcome = cpu.step();
                    sliceSteps++;
                    switch (outcome) {
                        case CONTINUE:
                            break;
                        case WFI:
                            return new ExecutionResult.Sleep(1);
                        case UNHANDLED_TRAP: {
                            return unhandledTrapError();
                        }
                        case SBI_ECALL: {
                            SbiHandler.Action sbiAction = sbiHandler.handle(cpu);
                            if (sbiAction == SbiHandler.Action.SHUTDOWN) {
                                return new ExecutionResult.Shutdown(false);
                            }
                            if (sbiAction == SbiHandler.Action.REBOOT) {
                                return new ExecutionResult.Shutdown(true);
                            }
                            break;
                        }
                        case ECALL: {
                            ExecutionResult yieldResult = handleEcall();
                            if (yieldResult != null) {
                                return yieldResult;
                            }
                            if (linuxMode) {
                                return runLinuxSlice();
                            }
                            break;
                        }
                        default:
                            return new ExecutionResult.Error("Unexpected CPU step outcome");
                    }
                }
                if (!unlimited) {
                    remaining -= chunkLimit;
                }
                if (shouldYieldSliceEarly(wasRunningAtEntry)
                    || System.nanoTime() - sliceStartNanos >= sliceLimitNanos) {
                    break;
                }
            }
        } finally {
            if (nativeSession != null && nativeSession.isOpen() && cpu != null) {
                nativeSession.pullHartStateFromNative(0, cpu);
                updateEdk2OsTransition();
            }
            recordSliceTelemetry(
                sliceSteps,
                sliceStartNanos,
                System.nanoTime(),
                SparseDiskBlockBackend.getThreadDiskSyncNanos() - syncNanosStart);
        }

        // Yield back to OpenComputers scheduler cleanly for the next tick.
        return new ExecutionResult.Sleep(0);
    }

    private static boolean isMachineExplicitlyStopped(Machine m) {
        if (m == null) {
            return false;
        }
        try {
            return !m.isRunning();
        } catch (NullPointerException ignored) {
            // Minimal headless mock Proxy without isRunning() handler throws NPE on null unbox.
            return false;
        }
    }

    private static boolean safeMachineIsRunning(Machine m) {
        if (m == null) {
            return false;
        }
        try {
            return m.isRunning();
        } catch (NullPointerException ignored) {
            return false;
        }
    }

    private static boolean safeMachineIsPaused(Machine m) {
        if (m == null) {
            return false;
        }
        try {
            return m.isPaused();
        } catch (NullPointerException ignored) {
            return false;
        }
    }

    private boolean shouldYieldSliceEarly(boolean wasRunningAtEntry) {
        if (this.pendingUnloadSnapshot || this.snapshotWrittenThisLifecycle || isAutosaveYieldActive()) {
            return true;
        }
        if (machine == null) {
            return true;
        }
        if (safeMachineIsPaused(machine)) {
            return true;
        }
        return wasRunningAtEntry && !safeMachineIsRunning(machine);
    }

    private static long maxSliceNanos() {
        int ms = OcRiscVConfig.maxSliceMillis;
        if (ms < OcRiscVConfig.MIN_SLICE_MILLIS) {
            ms = OcRiscVConfig.MIN_SLICE_MILLIS;
        } else if (ms > OcRiscVConfig.MAX_SLICE_MILLIS) {
            ms = OcRiscVConfig.MAX_SLICE_MILLIS;
        }
        return (long) ms * 1_000_000L;
    }

    private boolean hasPendingWakeupIrq() {
        return hasPendingWakeupIrq(0);
    }

    private boolean hasPendingWakeupIrq(int hartId) {
        NativeExecutionSession session = this.nativeSession;
        if (session != null && session.isOpen()) {
            return session.hasHartPendingWakeupIrq(hartId);
        }
        RiscVCpu c = getHartCpu(hartId);
        if (c == null) {
            return false;
        }
        return (c.getCsrs()
            .getMip()
            & c.getCsrs()
                .getMie())
            != 0L;
    }

    private ExecutionResult runNativeMModeSlice() {
        if (isAutosaveYieldActive() || isMachineExplicitlyStopped(machine)) {
            return new ExecutionResult.Sleep(0);
        }
        if (stopAllHartsRequested || (activeHartStopToken != null && activeHartStopToken.get())) {
            synchronized (hartLifecycleLock) {
                resetHartStopStateIfNoLiveHartsLocked();
            }
        }
        boolean unlimited = OcRiscVConfig.unlimitedExecutionSpeed;
        long remaining = unlimited ? Long.MAX_VALUE : Math.max(1000L, (long) OcRiscVConfig.instructionsPerTickSlice);
        long sliceStartNanos = System.nanoTime();
        long syncNanosStart = SparseDiskBlockBackend.getThreadDiskSyncNanos();
        long sliceLimitNanos = maxSliceNanos();
        long sliceDeadlineNanos = sliceStartNanos + sliceLimitNanos;
        final boolean wasRunningAtEntry = safeMachineIsRunning(machine);
        NativeExecutionSession.YieldCheck yieldCheck = new NativeExecutionSession.YieldCheck() {

            @Override
            public boolean shouldYield() {
                return shouldYieldSliceEarly(wasRunningAtEntry);
            }
        };
        long sliceSteps = 0L;
        nativeSession.pushCpuRegsToNative(cpu);

        int maxChunk = nativeSession.isJitActive() ? NATIVE_JIT_CHUNK_INSNS : NATIVE_CHUNK_INSNS;
        try {
            while (remaining > 0L) {
                int chunkLimit = (int) Math.min(remaining, maxChunk);
                NativeExecutionSession.SliceResult res = nativeSession
                    .runBatch(cpu, physicalBus, null, null, null, chunkLimit, 0L, sliceDeadlineNanos, yieldCheck);
                sliceSteps += res.stepsExecuted;
                if (!unlimited) {
                    remaining -= res.stepsExecuted;
                }

                switch (res.exitCode) {
                    case NativeCpuBridge.EXIT_BUDGET:
                        if (shouldYieldSliceEarly(wasRunningAtEntry)
                            || System.nanoTime() - sliceStartNanos >= sliceLimitNanos) {
                            return new ExecutionResult.Sleep(0);
                        }
                        break;
                    case NativeCpuBridge.EXIT_WFI:
                        return new ExecutionResult.Sleep(1);
                    case NativeCpuBridge.EXIT_UNHANDLED_TRAP:
                        return unhandledTrapError();
                    case NativeCpuBridge.EXIT_SBI_ECALL: {
                        SbiHandler.Action sbiAction = sbiHandler.handle(cpu, nativeSession);
                        sliceSteps++;
                        if (sbiAction == SbiHandler.Action.SHUTDOWN) {
                            return new ExecutionResult.Shutdown(false);
                        }
                        if (sbiAction == SbiHandler.Action.REBOOT) {
                            return new ExecutionResult.Shutdown(true);
                        }
                        nativeSession.pushCpuRegsToNative(cpu);
                        if (!unlimited) {
                            remaining--;
                        }
                        if (shouldYieldSliceEarly(wasRunningAtEntry)
                            || System.nanoTime() - sliceStartNanos >= sliceLimitNanos) {
                            return new ExecutionResult.Sleep(0);
                        }
                        break;
                    }
                    case NativeCpuBridge.EXIT_ECALL: {
                        ExecutionResult yieldResult = handleEcall();
                        sliceSteps++;
                        if (yieldResult != null) {
                            return yieldResult;
                        }
                        if (linuxMode) {
                            return runLinuxSlice();
                        }
                        nativeSession.pushCpuRegsToNative(cpu);
                        if (!unlimited) {
                            remaining--;
                        }
                        if (shouldYieldSliceEarly(wasRunningAtEntry)
                            || System.nanoTime() - sliceStartNanos >= sliceLimitNanos) {
                            return new ExecutionResult.Sleep(0);
                        }
                        break;
                    }
                    default:
                        return new ExecutionResult.Error("Unexpected native CPU exit code: " + res.exitCode);
                }
            }
        } finally {
            if (nativeSession != null && nativeSession.isOpen() && cpu != null) {
                nativeSession.pullHartStateFromNative(0, cpu);
                updateEdk2OsTransition();
            }
            recordSliceTelemetry(
                sliceSteps,
                sliceStartNanos,
                System.nanoTime(),
                SparseDiskBlockBackend.getThreadDiskSyncNanos() - syncNanosStart);
        }

        return new ExecutionResult.Sleep(isQuiescingForShutdownOrUnload() ? 1 : 0);
    }

    private ExecutionResult runLinuxSlice() {
        if (pendingVirtioNetState != null && virtioNet == null) {
            tryRestorePendingVirtioNet(false);
        }
        if (syscon != null) {
            int earlySyscon = syscon.getRequestedAction();
            if (earlySyscon != SysconDevice.ACTION_NONE) {
                syscon.clearRequestedAction();
                return finishLinuxShutdown(earlySyscon == SysconDevice.ACTION_REBOOT);
            }
        }
        if (isAutosaveYieldActive() || isMachineExplicitlyStopped(machine)) {
            return new ExecutionResult.Sleep(0);
        }
        if (stopAllHartsRequested || (activeHartStopToken != null && activeHartStopToken.get())) {
            synchronized (hartLifecycleLock) {
                resetHartStopStateIfNoLiveHartsLocked();
            }
        }
        if (nativeSession != null && nativeSession.isOpen()) {
            return runNativeLinuxSlice();
        }
        long sliceStartNanos = System.nanoTime();
        long syncNanosStart = SparseDiskBlockBackend.getThreadDiskSyncNanos();
        long sliceLimitNanos = maxSliceNanos();
        boolean wasRunningAtEntry = safeMachineIsRunning(machine);
        long sliceSteps = 0L;
        javaSliceExecLock.lock();
        activeWorkerThread = Thread.currentThread();
        try {
            clint.advanceFromWallClock(sliceStartNanos, 0L, cpu.getCsrs());
            drainLinuxSignals();
            pollVirtioNet();
            plic.updateCsrs(cpu.getCsrs());

            boolean unlimited = OcRiscVConfig.unlimitedExecutionSpeed;
            long remaining = unlimited ? Long.MAX_VALUE
                : Math.max(10_000L, (long) OcRiscVConfig.linuxInstructionsPerTickSlice);

            sliceLoop: while (remaining > 0L) {
                int chunkLimit = (int) Math.min(remaining, JAVA_CHUNK_INSNS);
                int chunkSteps = 0;

                for (int i = 0; i < chunkLimit; i++) {
                    if (pendingVirtioInputFlush && (i & 255) == 0) {
                        pollVirtioNet();
                        plic.updateCsrs(cpu.getCsrs());
                    }
                    RiscVCpu.StepOutcome outcome = cpu.step();
                    chunkSteps++;
                    sliceSteps++;

                    int sysconAction = syscon.getRequestedAction();
                    if (sysconAction != SysconDevice.ACTION_NONE) {
                        syscon.clearRequestedAction();
                        boolean reboot = (sysconAction == SysconDevice.ACTION_REBOOT);
                        return finishLinuxShutdown(reboot);
                    }

                    switch (outcome) {
                        case CONTINUE:
                            break;
                        case SBI_ECALL: {
                            if (uefiFirmware != null && uefiFirmware.isStubPc(cpu.getPc())) {
                                UefiFirmware.Action uefiAct = invokeUefiHandleEcall(uefiFirmware, cpu);
                                if (uefiAct == UefiFirmware.Action.SHUTDOWN
                                    || uefiAct == UefiFirmware.Action.IMAGE_EXITED) {
                                    return finishLinuxShutdown(false);
                                }
                                if (uefiAct == UefiFirmware.Action.REBOOT) {
                                    return finishLinuxShutdown(true);
                                }
                                if (uefiAct == UefiFirmware.Action.YIELD_WFI) {
                                    clint.advanceFromWallClock(System.nanoTime(), 1L, cpu.getCsrs());
                                    drainLinuxSignals();
                                    drainUartToConsole();
                                    pollVirtioNet();
                                    plic.updateCsrs(cpu.getCsrs());
                                    ExecutionResult flushRes = finishLinuxSlice(true);
                                    if (flushRes != null) {
                                        return flushRes;
                                    }
                                    return new ExecutionResult.Sleep(1);
                                }
                                break;
                            }
                            SbiHandler.Action sbiAction = sbiHandler.handle(cpu);
                            if (sbiAction == SbiHandler.Action.SHUTDOWN) {
                                return finishLinuxShutdown(false);
                            }
                            if (sbiAction == SbiHandler.Action.REBOOT) {
                                return finishLinuxShutdown(true);
                            }
                            break;
                        }
                        case ECALL: {
                            ExecutionResult yieldResult = handleEcall();
                            if (yieldResult != null) {
                                return yieldResult;
                            }
                            break;
                        }
                        case WFI: {
                            long nowNanos = System.nanoTime();
                            clint.advanceFromWallClock(nowNanos, 1L, cpu.getCsrs());
                            drainLinuxSignals();
                            drainUartToConsole();
                            pollVirtioNet();
                            plic.updateCsrs(cpu.getCsrs());
                            if (hasPendingWakeupIrq()) {
                                if (shouldYieldSliceEarly(wasRunningAtEntry)
                                    || nowNanos - sliceStartNanos >= sliceLimitNanos) {
                                    break sliceLoop;
                                }
                                break;
                            }
                            ExecutionResult flushRes = finishLinuxSlice(true);
                            if (flushRes != null) {
                                return flushRes;
                            }
                            return new ExecutionResult.Sleep(isAudioStreamingActively() ? 0 : 1);
                        }
                        case UNHANDLED_TRAP: {
                            drainUartToConsole();
                            return unhandledTrapError();
                        }
                        default:
                            return new ExecutionResult.Error("Unexpected CPU step outcome");
                    }
                }

                if (!unlimited) {
                    remaining -= chunkSteps;
                }
                updateEdk2OsTransition();
                long nowNanos = System.nanoTime();
                clint.advanceFromWallClock(nowNanos, chunkSteps > 0 ? 1L : 0L, cpu.getCsrs());
                drainLinuxSignals();
                drainUartToConsole();
                pollVirtioNet();
                plic.updateCsrs(cpu.getCsrs());

                if (shouldYieldSliceEarly(wasRunningAtEntry) || nowNanos - sliceStartNanos >= sliceLimitNanos) {
                    break;
                }
            }
        } finally {
            activeWorkerThread = null;
            javaSliceExecLock.unlock();
            recordSliceTelemetry(
                sliceSteps,
                sliceStartNanos,
                System.nanoTime(),
                SparseDiskBlockBackend.getThreadDiskSyncNanos() - syncNanosStart);
        }

        ExecutionResult flushRes = finishLinuxSlice(false);
        if (flushRes != null) {
            return flushRes;
        }
        return new ExecutionResult.Sleep(isQuiescingForShutdownOrUnload() ? 1 : 0);
    }

    private ExecutionResult coordinateDecoupledLinuxHarts() {
        Machine m = this.machine;
        if (m != null) {
            boolean explicitlyStopped = isMachineExplicitlyStopped(m);
            boolean paused = safeMachineIsPaused(m);
            setCachedMachineState(!explicitlyStopped, paused);
            if (explicitlyStopped) {
                signalStopNonBlocking();
                return new ExecutionResult.Sleep(1);
            }
        }
        if (pendingVirtioNetState != null && virtioNet == null) {
            tryRestorePendingVirtioNet(false);
        }
        ExecutionResult bg = this.pendingBackgroundResult;
        if (bg != null) {
            this.pendingBackgroundResult = null;
            stopAndJoinAllHartThreads();
            return bg;
        }
        if (syscon != null) {
            int earlySyscon = syscon.getRequestedAction();
            if (earlySyscon != SysconDevice.ACTION_NONE) {
                syscon.clearRequestedAction();
                stopAndJoinAllHartThreads();
                return finishLinuxShutdown(earlySyscon == SysconDevice.ACTION_REBOOT);
            }
        }
        if (!serverTickConsoleFlushActive) {
            flushPendingConsoleOnServerThread();
        }
        ensureActiveHartThreadsStarted();
        return new ExecutionResult.Sleep(1);
    }

    private void runHartDaemonLoop(final int hartId, final AtomicBoolean stopToken) {
        final NativeExecutionSession.YieldCheck yieldCheck = new NativeExecutionSession.YieldCheck() {

            @Override
            public boolean shouldYield() {
                if (stopToken.get() || stopAllHartsRequested || pauseAllHartsRequested
                    || isQuiescingForShutdownOrUnload()) {
                    return true;
                }
                if (hartId == 0 && pendingVirtioInputFlush) {
                    return true;
                }
                SysconDevice sc = syscon;
                return sc != null && sc.getRequestedAction() != SysconDevice.ACTION_NONE;
            }
        };

        CURRENT_HART_ARCH.set(this);
        try {
            while (!stopToken.get() && !stopAllHartsRequested) {
                checkHartSafepoint(hartId, stopToken);
                if (stopToken.get() || stopAllHartsRequested) {
                    break;
                }
                NativeExecutionSession session = this.nativeSession;
                RiscVCpu hartCpu = getHartCpu(hartId);
                PhysicalBus busLocal = this.physicalBus;
                if (!this.linuxMode || session == null || !session.isOpen() || hartCpu == null || busLocal == null) {
                    break;
                }
                int st;
                synchronized (hartLifecycleLock) {
                    st = hartStates[hartId];
                }
                // Re-check stop flags IMMEDIATELY after releasing hartLifecycleLock (prevents RC1 race).
                if (stopToken.get() || stopAllHartsRequested || !session.isOpen()) {
                    break;
                }
                if (st != NativeCpuBridge.HART_STATE_STARTED) {
                    parkHartSafely(hartId, 5_000_000L, stopToken);
                    continue;
                }
                // Strictly lock-free pause check (ZERO synchronized(machine) / synchronized(machine.state) on hart threads).
                // Note: Decoupled harts never hold synchronized(machine) and 45s autosaves never pause harts,
                // so do NOT stall decoupled harts on isAutosaveYieldActive() (prevents 50-500 ms guest ALSA XRUNs!).
                if (isQuiescingForShutdownOrUnload()
                    || this.pendingBackgroundResult != null
                    || this.cachedMachinePaused
                    || CommonProxy.isSingleplayerGamePausedSafe()) {
                    session.pollHartAsyncSelf(hartId);
                    parkHartSafely(hartId, 2_000_000L, stopToken);
                    continue;
                }

                if (hartId == 0) {
                    if (pendingVirtioNetState != null && virtioNet == null) {
                        tryRestorePendingVirtioNet(false);
                    }
                    SysconDevice sc = this.syscon;
                    if (sc != null) {
                        int act = sc.getRequestedAction();
                        if (act != SysconDevice.ACTION_NONE) {
                            sc.clearRequestedAction();
                            ExecutionResult shutRes = finishLinuxShutdown(act == SysconDevice.ACTION_REBOOT);
                            if (shutRes != null) {
                                this.pendingBackgroundResult = shutRes;
                            }
                            continue;
                        }
                    }
                    long nowStart = System.nanoTime();
                    ClintDevice clintPre = this.clint;
                    if (clintPre != null) {
                        clintPre.reconcileWallClock(nowStart, 0L, 0L, hartCpu.getCsrs());
                    }
                    drainLinuxSignals();
                    pollVirtioNet();
                    drainUartToConsole();
                    publishDirectDisplayIfDue(nowStart);
                } else {
                    session.pollHartAsyncSelf(hartId);
                }

                if (stopToken.get() || stopAllHartsRequested || !session.isOpen()) {
                    break;
                }
                busLocal = this.physicalBus;
                ClintDevice clintLocal = this.clint;
                PlicDevice plicLocal = this.plic;
                SysconDevice sysconLocal = this.syscon;
                if (busLocal == null) {
                    break;
                }

                long sliceStartNanos = System.nanoTime();
                long syncNanosStart = SparseDiskBlockBackend.getThreadDiskSyncNanos();
                long chunkBudgetNanos;
                if (hartId == 0) {
                    chunkBudgetNanos = isAudioStreamingActively()
                        ? DECOUPLED_HART0_AUDIO_CHUNK_DEADLINE_NANOS
                        : DECOUPLED_HART0_CHUNK_DEADLINE_NANOS;
                } else {
                    chunkBudgetNanos = DECOUPLED_SECONDARY_CHUNK_DEADLINE_NANOS;
                }
                long chunkDeadline = sliceStartNanos + chunkBudgetNanos;
                int maxChunk = session.isJitActive() ? NATIVE_JIT_CHUNK_INSNS : NATIVE_CHUNK_INSNS;
                if (!OcRiscVConfig.unlimitedExecutionSpeed) {
                    long cfgLimit = Math.max(10_000L, (long) OcRiscVConfig.linuxInstructionsPerTickSlice);
                    maxChunk = (int) Math.min((long) maxChunk, cfgLimit);
                }

                NativeExecutionSession.SliceResult res;
                try {
                    res = session.runHartBatch(
                        hartId,
                        hartCpu,
                        busLocal,
                        clintLocal,
                        plicLocal,
                        sysconLocal,
                        maxChunk,
                        NativeCpuBridge.CLINT_TICKS_WALLCLOCK,
                        chunkDeadline,
                        yieldCheck,
                        false);
                } catch (IllegalStateException closed) {
                    break;
                }

                // Exit immediately on stop BEFORE any post-slice telemetry/IO/signal/SBI/ECALL/WFI work (RC4).
                if (stopToken.get() || stopAllHartsRequested || !session.isOpen()) {
                    break;
                }

                long afterNanos = System.nanoTime();
                if (hartId == 0) {
                    if (res.stepsExecuted >= ACTIVE_SLICE_MIN_STEPS || res.exitCode == NativeCpuBridge.EXIT_BUDGET) {
                        recordSliceTelemetry(
                            res.stepsExecuted,
                            sliceStartNanos,
                            afterNanos,
                            SparseDiskBlockBackend.getThreadDiskSyncNanos() - syncNanosStart);
                    } else if (res.stepsExecuted > 0) {
                        recordSecondaryHartSteps(res.stepsExecuted);
                    }
                } else if (res.stepsExecuted > 0) {
                    recordSecondaryHartSteps(res.stepsExecuted);
                }

                SysconDevice scAfter = this.syscon;
                if (scAfter != null) {
                    int act = scAfter.getRequestedAction();
                    if (act != SysconDevice.ACTION_NONE) {
                        scAfter.clearRequestedAction();
                        ExecutionResult shutRes = finishLinuxShutdown(act == SysconDevice.ACTION_REBOOT);
                        if (shutRes != null) {
                            this.pendingBackgroundResult = shutRes;
                        }
                        continue;
                    }
                }

                switch (res.exitCode) {
                    case NativeCpuBridge.EXIT_BUDGET: {
                        if (hartId == 0) {
                            drainUartToConsole();
                            publishDirectDisplayIfDue(afterNanos);
                        }
                        break;
                    }
                    case NativeCpuBridge.EXIT_SBI_ECALL: {
                        if (hartId == 0) {
                            updateEdk2OsTransition();
                        }
                        UefiFirmware fw = this.uefiFirmware;
                        if (hartId == 0 && fw != null && fw.isStubPc(hartCpu.getPc())) {
                            boolean wasEbs = fw.isBootServicesExited();
                            UefiFirmware.Action uefiAct = invokeUefiHandleEcall(fw, hartCpu);
                            if (uefiAct == UefiFirmware.Action.SHUTDOWN
                                || uefiAct == UefiFirmware.Action.IMAGE_EXITED) {
                                ExecutionResult shutRes = finishLinuxShutdown(false);
                                if (shutRes != null) {
                                    this.pendingBackgroundResult = shutRes;
                                }
                                break;
                            }
                            if (uefiAct == UefiFirmware.Action.REBOOT) {
                                ExecutionResult shutRes = finishLinuxShutdown(true);
                                if (shutRes != null) {
                                    this.pendingBackgroundResult = shutRes;
                                }
                                break;
                            }
                            if (uefiAct == UefiFirmware.Action.YIELD_WFI) {
                                drainUartToConsole();
                                pollVirtioNet();
                                publishDirectDisplayIfDue(System.nanoTime());
                                if (session.isOpen()) {
                                    session.pushHartCpuRegsToNative(0, hartCpu);
                                }
                                ClintDevice clintUefi = this.clint;
                                long parkNs = (clintUefi != null) ? clintUefi.nextDeadlineNanos(0, WFI_MAX_PARK_NANOS)
                                    : WFI_MAX_PARK_NANOS;
                                if (parkNs > 0L && !stopToken.get() && !stopAllHartsRequested) {
                                    parkHartSafely(0, parkNs, stopToken);
                                }
                                break;
                            }
                            if (session.isOpen()) {
                                if (!wasEbs && fw.isBootServicesExited()) {
                                    session.pushHartStateToNative(0, hartCpu);
                                } else {
                                    session.pushHartCpuRegsToNative(0, hartCpu);
                                }
                            }
                            break;
                        }
                        SbiHandler sbi = this.sbiHandler;
                        if (sbi == null) {
                            break;
                        }
                        SbiHandler.Action sbiAction = sbi.handle(hartId, hartCpu, session);
                        if (stopToken.get() || stopAllHartsRequested || !session.isOpen()) {
                            break;
                        }
                        if (sbiAction == SbiHandler.Action.SHUTDOWN) {
                            ExecutionResult shutRes = finishLinuxShutdown(false);
                            if (shutRes != null) {
                                this.pendingBackgroundResult = shutRes;
                            }
                            break;
                        }
                        if (sbiAction == SbiHandler.Action.REBOOT) {
                            ExecutionResult shutRes = finishLinuxShutdown(true);
                            if (shutRes != null) {
                                this.pendingBackgroundResult = shutRes;
                            }
                            break;
                        }
                        if (sbiAction == SbiHandler.Action.HART_STOP) {
                            break;
                        }
                        if (session.isOpen()) {
                            session.pushHartCpuRegsToNative(hartId, hartCpu);
                        }
                        if (hartId == 0) {
                            drainUartToConsole();
                            publishDirectDisplayIfDue(System.nanoTime());
                        }
                        break;
                    }
                    case NativeCpuBridge.EXIT_ECALL: {
                        if (hartId == 0) {
                            ExecutionResult yieldResult = handleEcall();
                            if (yieldResult != null) {
                                this.pendingBackgroundResult = yieldResult;
                                break;
                            }
                            if (session.isOpen()) {
                                session.pushHartCpuRegsToNative(0, hartCpu);
                            }
                        }
                        break;
                    }
                    case NativeCpuBridge.EXIT_WFI: {
                        if (hartId == 0) {
                            drainLinuxSignals();
                            drainUartToConsole();
                            pollVirtioNet();
                            publishDirectDisplayIfDue(System.nanoTime());
                        }
                        if (stopToken.get() || stopAllHartsRequested || !session.isOpen()) {
                            break;
                        }
                        session.pollHartAsyncSelf(hartId);
                        ClintDevice clintWfi = this.clint;
                        if (clintWfi != null) {
                            clintWfi.refreshHartIrqs(hartId);
                        }
                        if (!session.hasHartPendingWakeupIrq(hartId) && !stopToken.get()
                            && !stopAllHartsRequested
                            && !pauseAllHartsRequested
                            && !(hartId == 0 && pendingVirtioInputFlush)) {
                            long parkNanos = (clintWfi != null) ? clintWfi.nextDeadlineNanos(hartId, WFI_MAX_PARK_NANOS)
                                : WFI_MAX_PARK_NANOS;
                            parkNanos = capWfiParkNanosForAudio(hartId, parkNanos);
                            if (parkNanos > 0L) {
                                parkHartSafely(hartId, parkNanos, stopToken);
                                if (stopToken.get() || stopAllHartsRequested || !session.isOpen()) {
                                    break;
                                }
                                session.pollHartAsyncSelf(hartId);
                                ClintDevice clintWake = this.clint;
                                if (clintWake != null) {
                                    clintWake.refreshHartIrqs(hartId);
                                }
                            }
                        }
                        break;
                    }
                    case NativeCpuBridge.EXIT_UNHANDLED_TRAP: {
                        if (hartId == 0) {
                            drainUartToConsole();
                        }
                        this.pendingBackgroundResult = unhandledTrapError(hartId);
                        break;
                    }
                    default:
                        this.pendingBackgroundResult = new ExecutionResult.Error(
                            "Unexpected native CPU exit code on hart " + hartId + ": " + res.exitCode);
                        break;
                }
            }
        } catch (IllegalStateException closed) {
            if (!stopToken.get() && !stopAllHartsRequested) {
                throw closed;
            }
        } finally {
            CURRENT_HART_ARCH.remove();
        }
    }

    private void publishDirectDisplayIfDue(long nowNanos) {
        ScreenT4DirectSwapchain[] chains = this.activeDirectSwapchains;
        if (chains.length == 0) {
            return;
        }
        int backend = this.activeDirectBackend;
        if (backend == DIRECT_BACKEND_FRAMEBUFFER) {
            FramebufferDevice fb = this.framebuffer;
            if (fb != null && (nowNanos - this.lastFbDirectPublishNanos) >= FB_DIRECT_PUBLISH_MIN_INTERVAL_NANOS) {
                if (fb.publishToPresentListenerIfDirty(false)) {
                    this.lastFbDirectPublishNanos = nowNanos;
                }
            }
        } else if (backend == DIRECT_BACKEND_TEXT) {
            OcConsoleBridge bridge = this.consoleBridge;
            List<IScreenT4Host> hosts = this.activeScreenT4Hosts;
            if (bridge != null && !hosts.isEmpty()
                && bridge.hasDirtyRows()
                && (nowNanos - this.lastTextDirectPublishNanos) >= TEXT_DIRECT_PUBLISH_MIN_INTERVAL_NANOS) {
                if (bridge.flushToScreenT4Hosts(hosts, false, null, !this.cachedHasClassicDisplay)) {
                    this.lastTextDirectPublishNanos = nowNanos;
                }
            }
        }
    }

    private void flushT4BufferBeforeSnapshot() {
        List<IScreenT4Host> hosts = this.activeScreenT4Hosts;
        if (hosts.isEmpty()) {
            IScreenT4Host screenT4 = this.attachedScreenT4;
            if (screenT4 == null || screenT4.isHostInvalidOrUnloaded()) {
                return;
            }
            hosts = Collections.singletonList(screenT4);
        }
        int count = hosts.size();
        ScreenT4Buffer[] targets = new ScreenT4Buffer[count];
        boolean[] forceAll = new boolean[count];
        int valid = 0;
        for (int i = 0; i < count; i++) {
            IScreenT4Host h = hosts.get(i);
            if (h != null && !h.isHostInvalidOrUnloaded()) {
                IScreenT4Host orig = h.resolveHost();
                if (orig != null && !orig.isHostInvalidOrUnloaded()) {
                    ScreenT4Buffer b = orig.getBuffer();
                    if (b != null) {
                        targets[valid] = b;
                        forceAll[valid] = true;
                        valid++;
                    }
                }
            }
        }
        if (valid == 0) {
            return;
        }
        if (valid < count) {
            targets = Arrays.copyOf(targets, valid);
            forceAll = Arrays.copyOf(forceAll, valid);
        }
        if (this.screenT4WasGfxAccel && this.gfxAccel != null) {
            this.gfxAccel.syncDirtyTo(targets, forceAll);
        } else if (this.screenT4WasVirtioGpu && this.virtioGpu != null) {
            this.virtioGpu.syncDirtyTo(targets, forceAll);
        } else if (this.screenT4WasPixelMode && this.framebuffer != null) {
            this.framebuffer.syncDirtyTilesTo(targets, forceAll);
        } else if (this.consoleBridge != null) {
            this.consoleBridge.flushToScreenT4Hosts(hosts, true, null, false);
        }
    }

    private ExecutionResult runNativeLinuxSlice() {
        if (isAutosaveYieldActive()) {
            return new ExecutionResult.Sleep(0);
        }
        ensureSecondaryStartedHartThreads();
        long sliceStartNanos = System.nanoTime();
        long syncNanosStart = SparseDiskBlockBackend.getThreadDiskSyncNanos();
        long sliceLimitNanos = maxSliceNanos();
        long sliceDeadlineNanos = sliceStartNanos + sliceLimitNanos;
        final boolean wasRunningAtEntry = safeMachineIsRunning(machine);
        NativeExecutionSession.YieldCheck yieldCheck = new NativeExecutionSession.YieldCheck() {

            @Override
            public boolean shouldYield() {
                return shouldYieldSliceEarly(wasRunningAtEntry) || pendingVirtioInputFlush;
            }
        };
        clint.advanceFromWallClock(sliceStartNanos, 0L, cpu.getCsrs());
        drainLinuxSignals();
        pollVirtioNet();
        {
            long plicPending = plic.getPendingMipBitsForHart(0);
            long plicClear = (CsrFile.MIP_MEIP | CsrFile.MIP_SEIP) & ~plicPending;
            nativeSession.updateHartMipBits(0, plicPending, plicClear);
        }
        nativeSession.pollHartAsyncSelf(0);

        boolean unlimited = OcRiscVConfig.unlimitedExecutionSpeed;
        long remaining = unlimited ? Long.MAX_VALUE
            : Math.max(10_000L, (long) OcRiscVConfig.linuxInstructionsPerTickSlice);
        long sliceSteps = 0L;

        int maxChunk = nativeSession.isJitActive() ? NATIVE_JIT_CHUNK_INSNS : NATIVE_CHUNK_INSNS;
        try {
            sliceLoop: while (remaining > 0L) {
                int chunkLimit = (int) Math.min(remaining, maxChunk);
                long mtimeBefore = clint.getMtime();
                NativeExecutionSession.SliceResult res = nativeSession.runHartBatch(
                    0,
                    cpu,
                    physicalBus,
                    clint,
                    plic,
                    syscon,
                    chunkLimit,
                    NativeCpuBridge.CLINT_TICKS_WALLCLOCK,
                    sliceDeadlineNanos,
                    yieldCheck,
                    false);
                sliceSteps += res.stepsExecuted;
                if (!unlimited) {
                    remaining -= res.stepsExecuted;
                }

                int sysconAction = syscon.getRequestedAction();
                if (sysconAction != SysconDevice.ACTION_NONE) {
                    syscon.clearRequestedAction();
                    boolean reboot = (sysconAction == SysconDevice.ACTION_REBOOT);
                    return finishLinuxShutdown(reboot);
                }

                updateEdk2OsTransition();
                long nowNanos = System.nanoTime();
                long nativeTicks = Math.max(0L, clint.getMtime() - mtimeBefore);
                clint.reconcileWallClock(nowNanos, nativeTicks, res.stepsExecuted > 0 ? 1L : 0L, cpu.getCsrs());
                drainLinuxSignals();
                drainUartToConsole();
                pollVirtioNet();
                {
                    long plicPending = plic.getPendingMipBitsForHart(0);
                    long plicClear = (CsrFile.MIP_MEIP | CsrFile.MIP_SEIP) & ~plicPending;
                    nativeSession.updateHartMipBits(0, plicPending, plicClear);
                }
                nativeSession.pollHartAsyncSelf(0);

                switch (res.exitCode) {
                    case NativeCpuBridge.EXIT_BUDGET:
                        if (shouldYieldSliceEarly(wasRunningAtEntry) || nowNanos - sliceStartNanos >= sliceLimitNanos) {
                            break sliceLoop;
                        }
                        break;
                    case NativeCpuBridge.EXIT_SBI_ECALL: {
                        sliceSteps++;
                        updateEdk2OsTransition();
                        if (uefiFirmware != null && uefiFirmware.isStubPc(cpu.getPc())) {
                            boolean wasEbs = uefiFirmware.isBootServicesExited();
                            UefiFirmware.Action uefiAct = invokeUefiHandleEcall(uefiFirmware, cpu);
                            if (uefiAct == UefiFirmware.Action.SHUTDOWN
                                || uefiAct == UefiFirmware.Action.IMAGE_EXITED) {
                                return finishLinuxShutdown(false);
                            }
                            if (uefiAct == UefiFirmware.Action.REBOOT) {
                                return finishLinuxShutdown(true);
                            }
                            if (uefiAct == UefiFirmware.Action.YIELD_WFI) {
                                drainUartToConsole();
                                pollVirtioNet();
                                plic.updateCsrs(cpu.getCsrs());
                                ExecutionResult flushRes = finishLinuxSlice(true);
                                if (flushRes != null) {
                                    return flushRes;
                                }
                                return new ExecutionResult.Sleep(1);
                            }
                            if (!wasEbs && uefiFirmware.isBootServicesExited()) {
                                nativeSession.pushCpuStateToNative(cpu);
                            } else {
                                nativeSession.pushCpuRegsToNative(cpu);
                            }
                            if (!unlimited) {
                                remaining--;
                            }
                            if (shouldYieldSliceEarly(wasRunningAtEntry)
                                || System.nanoTime() - sliceStartNanos >= sliceLimitNanos) {
                                break sliceLoop;
                            }
                            break;
                        }
                        SbiHandler.Action sbiAction = sbiHandler.handle(0, cpu, nativeSession);
                        if (sbiAction == SbiHandler.Action.SHUTDOWN) {
                            return finishLinuxShutdown(false);
                        }
                        if (sbiAction == SbiHandler.Action.REBOOT) {
                            return finishLinuxShutdown(true);
                        }
                        nativeSession.pushCpuRegsToNative(cpu);
                        if (!unlimited) {
                            remaining--;
                        }
                        if (shouldYieldSliceEarly(wasRunningAtEntry)
                            || System.nanoTime() - sliceStartNanos >= sliceLimitNanos) {
                            break sliceLoop;
                        }
                        break;
                    }
                    case NativeCpuBridge.EXIT_ECALL: {
                        sliceSteps++;
                        ExecutionResult yieldResult = handleEcall();
                        if (yieldResult != null) {
                            return yieldResult;
                        }
                        nativeSession.pushCpuRegsToNative(cpu);
                        if (!unlimited) {
                            remaining--;
                        }
                        if (shouldYieldSliceEarly(wasRunningAtEntry)
                            || System.nanoTime() - sliceStartNanos >= sliceLimitNanos) {
                            break sliceLoop;
                        }
                        break;
                    }
                    case NativeCpuBridge.EXIT_WFI: {
                        boolean audioActive = isAudioStreamingActively();
                        if (pendingVirtioInputFlush || audioActive) {
                            pollVirtioNet();
                            long plicPending = plic.getPendingMipBitsForHart(0);
                            long plicClear = (CsrFile.MIP_MEIP | CsrFile.MIP_SEIP) & ~plicPending;
                            nativeSession.updateHartMipBits(0, plicPending, plicClear);
                        }
                        nativeSession.pollHartAsyncSelf(0);
                        if (hasPendingWakeupIrq(0)) {
                            if (shouldYieldSliceEarly(wasRunningAtEntry)
                                || nowNanos - sliceStartNanos >= sliceLimitNanos) {
                                break sliceLoop;
                            }
                            break;
                        }
                        ExecutionResult flushRes = finishLinuxSlice(true);
                        if (flushRes != null) {
                            return flushRes;
                        }
                        return new ExecutionResult.Sleep(audioActive ? 0 : 1);
                    }
                    case NativeCpuBridge.EXIT_UNHANDLED_TRAP: {
                        drainUartToConsole();
                        return unhandledTrapError(0);
                    }
                    default:
                        return new ExecutionResult.Error("Unexpected native CPU exit code: " + res.exitCode);
                }
            }
        } finally {
            if (nativeSession != null && nativeSession.isOpen() && cpu != null) {
                nativeSession.pullHartStateFromNative(0, cpu);
                updateEdk2OsTransition();
            }
            recordSliceTelemetry(
                sliceSteps,
                sliceStartNanos,
                System.nanoTime(),
                SparseDiskBlockBackend.getThreadDiskSyncNanos() - syncNanosStart);
        }

        ExecutionResult flushRes = finishLinuxSlice(false);
        if (flushRes != null) {
            return flushRes;
        }
        return new ExecutionResult.Sleep(isQuiescingForShutdownOrUnload() ? 1 : 0);
    }

    private UefiFirmware.Action invokeUefiHandleEcall(UefiFirmware fw, RiscVCpu targetCpu) {
        boolean needNetDefault = (this.virtioNet != null && !fw.isBootServicesExited());
        if (needNetDefault) {
            DeviceTreeBuilder.setThreadDefaultVirtioNet(true);
        }
        try {
            return fw.handleEcall(targetCpu);
        } finally {
            if (needNetDefault) {
                DeviceTreeBuilder.setThreadDefaultVirtioNet(false);
            }
        }
    }

    /**
     * Synchronizes dirty Tier 4 TrueColor screen pixels/text on {@code ServerTickEvent.Phase.START}
     * (right before {@link TileEntityScreenT4#updateEntity()} packs and broadcasts tiles),
     * eliminating 50 ms pipeline lag.
     */
    public boolean syncT4DisplayOnServerThread() {
        Machine m = this.machine;
        OcConsoleBridge bridge = this.consoleBridge;
        if (m == null || bridge == null || !this.linuxMode) {
            return false;
        }
        if (safeMachineIsPaused(m)) {
            return false;
        }
        String gpuAddr = findFirstComponentOfType("gpu");
        String screenAddr = (gpuAddr != null) ? findPreferredClassicScreenAddress() : null;
        boolean hasClassicDisplay = (gpuAddr != null && screenAddr != null);
        return syncT4DisplayInternal(bridge, hasClassicDisplay);
    }

    private boolean syncT4DisplayInternal(OcConsoleBridge bridge, boolean hasClassicDisplay) {
        boolean flushedAny = false;
        this.cachedHasClassicDisplay = hasClassicDisplay;
        boolean topologyDirty = this.screenT4TopologyDirty;
        if (topologyDirty) {
            this.screenT4TopologyDirty = false;
        }
        if (!hasAnyGpuForT4()) {
            suspendScreenT4OutputForMissingGpu();
            return false;
        }
        boolean hostsChanged = reconcileScreenT4HostsOnServerThread();
        IScreenT4Host screenT4 = this.attachedScreenT4;
        if (this.pendingConsoleResolutionSync) {
            syncLiveConsoleResolutionOnServerThread(screenT4);
            hasClassicDisplay = this.cachedHasClassicDisplay;
        }
        if (screenT4 != null) {
            List<IScreenT4Host> allHosts = this.activeScreenT4Hosts;
            if (allHosts.isEmpty()) {
                allHosts = Collections.singletonList(screenT4);
            }
            ScreenT4Buffer t4Buf = screenT4.getBuffer();
            for (int i = 1; i < allHosts.size(); i++) {
                alignMirrorBufferToPrimary(screenT4, allHosts.get(i));
            }
            FramebufferDevice fb = this.framebuffer;
            VirtioGpuDevice gpu = this.virtioGpu;
            GfxAccelDevice gfx = hasGraphicsAccelerator() ? this.gfxAccel : null;

            // Keep Turbo T4 streaming flag live-synced with installed riscv_gpu card across primary
            // and all mirrored SmartTerminalServer hosts for ALL pixel backends.
            if (hasGraphicsAcceleratorComponent()) {
                GraphicsAcceleratorEnvironment env = this.attachedGfxAccelEnv;
                if (env == null) {
                    env = findGraphicsAcceleratorEnvironment();
                    if (env != null) {
                        this.attachedGfxAccelEnv = env;
                        if (gfx != null) {
                            env.bindRuntimeDevices(gfx, this.virtioGfxChannel, screenT4, this.mirroredScreenT4Hosts);
                        }
                    }
                } else if (hostsChanged) {
                    env.updateBoundScreenT4Hosts(screenT4, this.mirroredScreenT4Hosts);
                }
                boolean wantTurbo = (env != null) ? env.isTurboMode() : (gfx == null || gfx.isTurboMode());
                for (int i = 0; i < allHosts.size(); i++) {
                    IScreenT4Host h = allHosts.get(i);
                    if (h.isTurboStreamingEnabled() != wantTurbo) {
                        h.setTurboStreamingEnabled(wantTurbo);
                    }
                }
            } else {
                for (int i = 0; i < allHosts.size(); i++) {
                    IScreenT4Host h = allHosts.get(i);
                    if (h.isTurboStreamingEnabled()) {
                        h.setTurboStreamingEnabled(false);
                    }
                }
            }

            // Detect live T4 screen resolution changes (multiblock expand/shrink, GUI Res button, OC setResolution,
            // or snapshot/world reload). Compare physical dimensions and gate textDimMismatch on
            // !isGuestWindowResized() so EDK II XTWINOPS 8 virtual buffers (e.g. 240x56) never cause
            // 20 Hz full-frame repaints on a static screen.
            int resGen = t4Buf.getResolutionGeneration();
            int t4Cols = t4Buf.getTextColumns();
            int t4Rows = t4Buf.getTextRows();
            boolean physDimMismatch = !hasClassicDisplay
                && (bridge.getPhysicalWidth() != t4Cols || bridge.getPhysicalHeight() != t4Rows);
            boolean textDimMismatch = !hasClassicDisplay && !bridge.isGuestWindowResized()
                && (bridge.getWidth() != t4Cols || bridge.getHeight() != t4Rows);
            boolean resChanged = (resGen != this.lastScreenT4ResGen) || physDimMismatch || textDimMismatch;
            if (resChanged) {
                this.lastScreenT4ResGen = resGen;
                if (!hasClassicDisplay) {
                    bridge.resize(t4Buf.getTextColumns(), t4Buf.getTextRows());
                    UefiFirmware fw = this.uefiFirmware;
                    if (fw != null && !fw.isBootServicesExited()) {
                        fw.setConsoleSize(bridge.getWidth(), bridge.getHeight());
                    }
                    VirtioConsoleDevice hvc = this.virtioConsole;
                    if (hvc != null) {
                        hvc.setSize(bridge.getWidth(), bridge.getHeight());
                    }
                }
                if (gpu != null) {
                    gpu.setDisplaySize(t4Buf.getWidth(), t4Buf.getHeight());
                }
                if (this.bochsDisplay != null) {
                    this.bochsDisplay.setPreferredResolution(t4Buf.getWidth(), t4Buf.getHeight());
                }
                if (gfx != null) {
                    gfx.resize(t4Buf.getWidth(), t4Buf.getHeight());
                }
                if (plic != null && cpu != null) {
                    plic.updateCsrs(cpu.getCsrs());
                }
            }

            updateEdk2OsTransition();
            if (this.edk2Mode && !this.edk2ExitBootServicesObserved) {
                if (gpu != null && gpu.hasActiveScanout()) {
                    this.edk2PreOsGpuScanoutSeen = true;
                } else if (this.edk2PreOsGpuScanoutSeen) {
                    this.edk2ExitBootServicesObserved = true;
                    if (fb != null) {
                        fb.clearPixelWritesFlag();
                    }
                }
            }
            int mode = t4Buf.getDisplayMode();
            boolean uefiActive = isUefiActive();
            boolean gfxActive = (gfx != null && gfx.hasPresentedFrame());
            boolean fbHasWrites = (fb != null && fb.hasPixelWrites());
            boolean uefiGopActive = uefiActive && !this.edk2ExitBootServicesObserved && fbHasWrites;
            BochsDisplayPciDevice bochs = this.bochsDisplay;
            boolean bochsActiveAuto = (bochs != null && bochs.isDisplayEnabled()
                && (bochs.isOsModeSet()
                    || ((this.edk2ExitBootServicesObserved || this.edk2OsEntered) && fbHasWrites)));
            boolean gpuActiveAuto = (gpu != null && gpu.hasActiveScanout() && gpu.hasVisibleScanoutContent());
            boolean gpuActivePixel = (gpu != null && gpu.hasActiveScanout()
                && (gpu.hasVisibleScanoutContent() || (!fbHasWrites && !gfxActive)));
            // In MODE_AUTO, display UEFI GOP graphical bootloaders (such as GRUB gfxterm) while
            // UEFI boot services are active, then snap immediately back to OcConsoleBridge on
            // ExitBootServices() so Linux simpledrm/fbcon text writes never hijack terminal mouse;
            // once an OS is running, switch to pixel mode automatically ONLY when a real graphical
            // driver (oc_gfx, virtio-gpu, or PCI bochs-display such as LiberNT qemuvga.sys) is
            // presenting!
            // In MODE_PIXEL, keep ConOut visible during UEFI when GOP/gfx/gpu have not written any
            // pixels yet so console-only GRUB configs are not blanked by an untouched black buffer.
            boolean usePixels;
            if (mode == ScreenT4Buffer.MODE_PIXEL) {
                usePixels = !(uefiActive && !fbHasWrites && !gfxActive && !gpuActivePixel);
            } else if (mode == ScreenT4Buffer.MODE_AUTO) {
                usePixels = gfxActive || gpuActiveAuto || uefiGopActive || bochsActiveAuto;
            } else {
                usePixels = false;
            }
            boolean gpuActive = (mode == ScreenT4Buffer.MODE_PIXEL) ? gpuActivePixel : gpuActiveAuto;

            int hostCount = allHosts.size();
            boolean[] hostHasRemote = new boolean[hostCount];
            boolean[] hostRemoteJoined = new boolean[hostCount];
            boolean[] hostNeedsCatchup = new boolean[hostCount];
            boolean anyRemoteViewer = false;
            for (int i = 0; i < hostCount; i++) {
                IScreenT4Host h = allHosts.get(i);
                boolean hr = h.hasRemoteNetworkViewers();
                Boolean prevHr = this.lastT4RemoteViewersByHost.put(h, Boolean.valueOf(hr));
                hostHasRemote[i] = hr;
                hostRemoteJoined[i] = hr && !Boolean.TRUE.equals(prevHr);
                hostNeedsCatchup[i] = this.pendingFullCatchupT4Hosts.remove(h);
                if (hr) {
                    anyRemoteViewer = true;
                }
            }
            this.lastT4HadRemoteViewers = anyRemoteViewer;

            if (usePixels && gfxActive) {
                boolean switched = !this.screenT4WasPixelMode || !this.screenT4WasGfxAccel || resChanged;
                this.screenT4WasPixelMode = true;
                this.screenT4WasVirtioGpu = false;
                this.screenT4WasGfxAccel = true;
                boolean directNeedsInit = refreshDirectSwapchainBindings(allHosts, DIRECT_BACKEND_GFX_ACCEL);
                if (switched || directNeedsInit) {
                    gfx.publishCurrentFrameToListener();
                }
                boolean producerDirty = gfx.hasFrontDirtyTiles();
                ScreenT4Buffer[] bufTargets = new ScreenT4Buffer[hostCount];
                boolean[] forcePerTarget = new boolean[hostCount];
                boolean anyBufTarget = false;
                boolean anyNeedSync = false;
                for (int i = 0; i < hostCount; i++) {
                    IScreenT4Host h = allHosts.get(i);
                    if (hostHasRemote[i] || !h.isDirectSwapchainActive()) {
                        bufTargets[i] = h.getBuffer();
                        boolean force = switched || hostRemoteJoined[i] || hostNeedsCatchup[i];
                        forcePerTarget[i] = force;
                        anyBufTarget = true;
                        if (force || producerDirty) {
                            anyNeedSync = true;
                        }
                    }
                }
                if (anyBufTarget && anyNeedSync) {
                    if (gfx.syncDirtyTo(bufTargets, forcePerTarget) > 0) {
                        flushedAny = true;
                    }
                }
            } else if (usePixels && gpuActive) {
                boolean switched = !this.screenT4WasPixelMode || !this.screenT4WasVirtioGpu || resChanged;
                this.screenT4WasPixelMode = true;
                this.screenT4WasVirtioGpu = true;
                this.screenT4WasGfxAccel = false;
                boolean directNeedsInit = refreshDirectSwapchainBindings(allHosts, DIRECT_BACKEND_VIRTIO_GPU);
                if (switched || directNeedsInit) {
                    gpu.publishCurrentFrameToListener();
                }
                boolean producerDirty = gpu.hasDirtyTiles();
                ScreenT4Buffer[] bufTargets = new ScreenT4Buffer[hostCount];
                boolean[] forcePerTarget = new boolean[hostCount];
                boolean anyBufTarget = false;
                boolean anyNeedSync = false;
                for (int i = 0; i < hostCount; i++) {
                    IScreenT4Host h = allHosts.get(i);
                    if (hostHasRemote[i] || !h.isDirectSwapchainActive()) {
                        bufTargets[i] = h.getBuffer();
                        boolean force = switched || hostRemoteJoined[i] || hostNeedsCatchup[i];
                        forcePerTarget[i] = force;
                        anyBufTarget = true;
                        if (force || producerDirty) {
                            anyNeedSync = true;
                        }
                    }
                }
                if (anyBufTarget && anyNeedSync) {
                    if (gpu.syncDirtyTo(bufTargets, forcePerTarget) > 0) {
                        flushedAny = true;
                    }
                }
            } else if (usePixels && fb != null) {
                boolean switched = !this.screenT4WasPixelMode || this.screenT4WasVirtioGpu
                    || this.screenT4WasGfxAccel
                    || resChanged;
                this.screenT4WasPixelMode = true;
                this.screenT4WasVirtioGpu = false;
                this.screenT4WasGfxAccel = false;
                boolean directNeedsInit = refreshDirectSwapchainBindings(allHosts, DIRECT_BACKEND_FRAMEBUFFER);
                if (switched || directNeedsInit) {
                    if (fb.publishToPresentListenerIfDirty(true)) {
                        this.lastFbDirectPublishNanos = System.nanoTime();
                        flushedAny = true;
                    }
                }
                ScreenT4Buffer[] bufTargets = new ScreenT4Buffer[hostCount];
                boolean[] forcePerTarget = new boolean[hostCount];
                boolean anyBufTarget = false;
                boolean anyForceBuf = false;
                for (int i = 0; i < hostCount; i++) {
                    IScreenT4Host h = allHosts.get(i);
                    if (hostHasRemote[i] || !h.isDirectSwapchainActive()) {
                        bufTargets[i] = h.getBuffer();
                        boolean force = switched || hostRemoteJoined[i] || hostNeedsCatchup[i];
                        forcePerTarget[i] = force;
                        anyBufTarget = true;
                        if (force) {
                            anyForceBuf = true;
                        }
                    }
                }
                if (!anyBufTarget) {
                    if (fb.publishToPresentListenerIfDirty(false)) {
                        this.lastFbDirectPublishNanos = System.nanoTime();
                        flushedAny = true;
                    }
                } else if (anyForceBuf || fb.hasDirtyTiles()) {
                    if (fb.syncDirtyTilesTo(bufTargets, forcePerTarget) > 0) {
                        flushedAny = true;
                    }
                }
            } else {
                boolean leavingPixelMode = this.screenT4WasPixelMode;
                boolean switchedBack = leavingPixelMode || resChanged;
                this.screenT4WasPixelMode = false;
                this.screenT4WasVirtioGpu = false;
                this.screenT4WasGfxAccel = false;
                // Keep direct swapchains active in Text Mode so singleplayer Alpine/UEFI TTY
                // publishes straight into ScreenT4DirectSwapchain at 60-144 FPS (zero Stream V3 loopback!).
                boolean directNeedsInit = refreshDirectSwapchainBindings(allHosts, DIRECT_BACKEND_TEXT);
                if (leavingPixelMode) {
                    clearPendingPixelPaste();
                    releaseHeldInputs();
                }
                boolean[] forcePerHost = new boolean[hostCount];
                for (int i = 0; i < hostCount; i++) {
                    IScreenT4Host h = allHosts.get(i);
                    boolean hostDirectInactive = (h.getDirectSwapchain() != null && !h.isDirectSwapchainActive());
                    forcePerHost[i] = switchedBack || hostRemoteJoined[i] || hostNeedsCatchup[i]
                        || (directNeedsInit && hostDirectInactive);
                }
                if (bridge.flushToScreenT4Hosts(allHosts, false, forcePerHost, !hasClassicDisplay)) {
                    this.lastTextDirectPublishNanos = System.nanoTime();
                    flushedAny = true;
                }
            }
            for (int i = 0; i < allHosts.size(); i++) {
                allHosts.get(i)
                    .setClientDisplayState(true, this.screenT4WasPixelMode);
            }
        }
        return flushedAny;
    }

    /**
     * Flushes any dirty terminal console rows to the attached OpenComputers GPU on the server
     * thread. Invoked once per tick from Forge {@code ServerTickEvent (Phase.END)} in live
     * Minecraft, and directly callable in standalone unit tests.
     *
     * @return {@code true} if a GPU flush was executed
     */
    public boolean flushPendingConsoleOnServerThread() {
        Machine m = this.machine;
        OcConsoleBridge bridge = this.consoleBridge;
        if (m == null || bridge == null || !this.linuxMode) {
            return false;
        }
        if (safeMachineIsPaused(m)) {
            return false;
        }
        String gpuAddr = findFirstComponentOfType("gpu");
        String screenAddr = (gpuAddr != null) ? findPreferredClassicScreenAddress() : null;
        boolean hasClassicDisplay = (gpuAddr != null && screenAddr != null);
        this.cachedHasClassicDisplay = hasClassicDisplay;
        // When ServerTickEvent Phase.START already ran syncAllT4DisplaysOnServerThread(), skip the
        // redundant second T4 sync on Phase.END. Standalone unit tests (serverTickConsoleFlushActive=false)
        // continue syncing here directly.
        boolean flushedAny = serverTickConsoleFlushActive ? false : syncT4DisplayInternal(bridge, hasClassicDisplay);
        IScreenT4Host screenT4 = resolveAttachedScreenT4();

        // 2. Clear stale classic GPU/Screen binding when GPU or classic screen is hot-removed.
        if (gpuAddr == null || (screenAddr == null && bridge.getBoundScreenAddress() != null)) {
            bridge.unbindDisplay();
            this.boundScreenKeyboardsDirty = true;
        }
        // Flush classic OpenComputers GPU/Screen if present (skip unbound GPU when only T4 Screen is attached).
        if ((hasClassicDisplay || (gpuAddr != null && screenT4 == null)) && bridge.shouldFlush(m.worldTime())) {
            bridge.flushToGpu(m, gpuAddr, screenAddr);
            UefiFirmware fw = this.uefiFirmware;
            if (fw != null && !fw.isBootServicesExited()) {
                fw.setConsoleSize(bridge.getWidth(), bridge.getHeight());
            }
            VirtioConsoleDevice hvc = this.virtioConsole;
            if (hvc != null) {
                hvc.setSize(bridge.getWidth(), bridge.getHeight());
                if (hvc.getInterruptStatus() != 0) {
                    flushConsoleIrq();
                }
            }
            flushedAny = true;
        }
        String activeBoundScreen = bridge.getBoundScreenAddress();
        if (activeBoundScreen != null && !activeBoundScreen.isEmpty()) {
            if (this.boundScreenKeyboardsDirty || !activeBoundScreen.equals(this.boundClassicScreenForKeyboards)) {
                refreshBoundScreenKeyboards(activeBoundScreen);
            }
        } else if (this.boundClassicScreenForKeyboards != null) {
            refreshBoundScreenKeyboards(null);
        }
        VirtioConsoleDevice hvc = this.virtioConsole;
        if (hvc != null && (hvc.getCols() != bridge.getWidth() || hvc.getRows() != bridge.getHeight())) {
            hvc.setSize(bridge.getWidth(), bridge.getHeight());
            flushConsoleIrq();
        }
        return flushedAny;
    }

    private ExecutionResult finishLinuxShutdown(boolean reboot) {
        Thread self = Thread.currentThread();
        boolean calledFromHartThread = false;
        Thread[] peerHartsToJoin = null;
        synchronized (hartLifecycleLock) {
            for (int h = 0; h < hartThreads.length; h++) {
                if (hartThreads[h] == self) {
                    calledFromHartThread = true;
                    break;
                }
            }
            if (calledFromHartThread) {
                if (backgroundShutdownInProgress) {
                    return null;
                }
                backgroundShutdownInProgress = true;
                AtomicBoolean token = this.activeHartStopToken;
                if (token != null) {
                    token.set(true);
                }
                stopAllHartsRequested = true;
                synchronized (safepointMonitor) {
                    pauseAllHartsRequested = false;
                    safepointMonitor.notifyAll();
                }
                peerHartsToJoin = new Thread[hartThreads.length];
                NativeExecutionSession session = this.nativeSession;
                for (int h = 0; h < hartThreads.length; h++) {
                    Thread t = hartThreads[h];
                    peerHartsToJoin[h] = t;
                    if (t != self) {
                        if (session != null && session.isOpen() && h < numHarts) {
                            session.setHartAsyncFlags(h, NativeCpuBridge.EXIT_FLAG_STOP);
                        }
                        if (t != null) {
                            LockSupport.unpark(t);
                        }
                    }
                }
            }
        }
        if (!calledFromHartThread) {
            stopAndJoinAllHartThreads();
        } else if (peerHartsToJoin != null) {
            long softDeadlineNanos = System.nanoTime() + (HART_JOIN_SOFT_TIMEOUT_MILLIS * 1_000_000L);
            long hardDeadlineNanos = System.nanoTime() + (HART_JOIN_HARD_TIMEOUT_MILLIS * 1_000_000L);
            if (!waitForHartsToExit(peerHartsToJoin, self, softDeadlineNanos)) {
                for (int h = 0; h < peerHartsToJoin.length; h++) {
                    Thread t = peerHartsToJoin[h];
                    if (t != null && t != self && t.isAlive()) {
                        LockSupport.unpark(t);
                        t.interrupt();
                    }
                }
                waitForHartsToExit(peerHartsToJoin, self, hardDeadlineNanos);
            }
        }
        clearPendingPasteQueues(false);
        deactivateActiveDirectSwapchain();
        List<IScreenT4Host> prevHosts = this.activeScreenT4Hosts;
        for (int i = 0; i < prevHosts.size(); i++) {
            IScreenT4Host h = prevHosts.get(i);
            if (h != null && !h.isHostInvalidOrUnloaded()) {
                h.deactivateDirectSwapchain();
            }
        }
        IScreenT4Host prevT4 = this.attachedScreenT4;
        if (prevT4 != null && !prevT4.isHostInvalidOrUnloaded()) {
            prevT4.deactivateDirectSwapchain();
        }
        flushVirtioBlocks(true);
        flushUefiNvram(true);
        drainUartToConsole();
        OcConsoleBridge bridge = this.consoleBridge;
        if (bridge != null && bridge.hasDirtyRows()) {
            String gpuAddr = findFirstComponentOfType("gpu");
            if (gpuAddr != null) {
                String screenAddr = findPreferredClassicScreenAddress();
                this.pendingSync = PendingSync.flushConsoleForShutdown(gpuAddr, screenAddr, reboot);
                return new ExecutionResult.SynchronizedCall();
            }
        }
        return new ExecutionResult.Shutdown(reboot);
    }

    private ExecutionResult finishLinuxSlice(boolean isWfiSleep) {
        drainUartToConsole();
        publishDirectDisplayIfDue(System.nanoTime());
        // GPU console flushes are decoupled to Forge ServerTickEvent (Phase.END), eliminating all
        // SynchronizedCall stalls and the 100ms EXIT_WFI + dirty-console double-tick bug.
        // In standalone unit tests without ServerTickEvent, flush dirty console rows directly on
        // idle WFI ticks (still zero SynchronizedCall) so tests checking GPU output at WFI work.
        if (!serverTickConsoleFlushActive && isWfiSleep) {
            flushPendingConsoleOnServerThread();
        }
        return null;
    }

    private void drainUartToConsole() {
        if (uart == null || consoleBridge == null) {
            return;
        }
        if (uart.hasTxData()) {
            byte[] tx = uart.drainTxBytes();
            if (tx.length > 0) {
                UartTxObserver obs = this.uartTxObserver;
                if (obs != null) {
                    obs.onUartTx(tx);
                }
                if (uart.isRxIrqEnabled()) {
                    virtioConsoleLastTx = false;
                }
                int rxBefore = uart.getRxCount();
                consoleBridge.feedOutput(tx, uart);
                if (uart.getRxCount() > rxBefore && plic != null && cpu != null) {
                    plic.updateCsrs(cpu.getCsrs());
                    unparkHart(0);
                }
            }
        }
        if (consoleBridge.consumeBell()) {
            try {
                machine.beep((short) 880, (short) 80);
            } catch (Throwable ignored) {}
        }
    }

    private Context createNoOpQueryContext() {
        final Node machineNode = (machine != null) ? machine.node() : null;
        return new Context() {

            @Override
            public Node node() {
                return machineNode;
            }

            @Override
            public boolean canInteract(String player) {
                return true;
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public boolean isPaused() {
                return false;
            }

            @Override
            public boolean start() {
                return false;
            }

            @Override
            public boolean pause(double seconds) {
                return false;
            }

            @Override
            public boolean stop() {
                return false;
            }

            @Override
            public void consumeCallBudget(double callCost) {}

            @Override
            public boolean signal(String name, Object... args) {
                return false;
            }
        };
    }

    private void refreshBoundScreenKeyboards(String screenAddr) {
        if (screenAddr == null || screenAddr.isEmpty()) {
            this.boundClassicScreenForKeyboards = null;
            this.boundScreenKeyboards = Collections.emptySet();
            this.boundScreenKeyboardsKnown = false;
            this.boundScreenKeyboardsDirty = false;
            return;
        }
        long nowWorldTime = (machine != null) ? machine.worldTime() : 0L;
        Object[] res = null;
        // Prefer invoking directly on the live OC Component with a no-op Context to avoid
        // OC TextBuffer.getKeyboards()'s 0.25s context.pause() stall on the running VM.
        Component comp = findVisibleComponent(screenAddr);
        if (comp != null) {
            try {
                res = comp.invoke("getKeyboards", createNoOpQueryContext());
            } catch (Throwable ignored) {}
        }
        if (res == null || res.length == 0 || res[0] == null) {
            try {
                res = machine.invoke(screenAddr, "getKeyboards", new Object[0]);
            } catch (Throwable ignored) {}
        }
        this.boundClassicScreenForKeyboards = screenAddr;
        this.lastKeyboardRefreshWorldTime = nowWorldTime;
        this.boundScreenKeyboardsDirty = false;
        if (res != null && res.length >= 1 && res[0] != null) {
            Object raw = res[0];
            Set<String> parsed = new HashSet<String>();
            boolean recognizedType = false;
            if (raw instanceof Object[]) {
                recognizedType = true;
                Object[] arr = (Object[]) raw;
                for (int i = 0; i < arr.length; i++) {
                    if (arr[i] != null) {
                        String addr = String.valueOf(arr[i]);
                        if (!addr.isEmpty()) {
                            parsed.add(addr);
                        }
                    }
                }
            } else if (raw instanceof Collection<?>) {
                recognizedType = true;
                for (Object item : (Collection<?>) raw) {
                    if (item != null) {
                        String addr = String.valueOf(item);
                        if (!addr.isEmpty()) {
                            parsed.add(addr);
                        }
                    }
                }
            } else if (raw instanceof Map<?, ?>) {
                recognizedType = true;
                for (Object val : ((Map<?, ?>) raw).values()) {
                    if (val != null) {
                        String addr = String.valueOf(val);
                        if (!addr.isEmpty()) {
                            parsed.add(addr);
                        }
                    }
                }
            }
            if (recognizedType) {
                this.boundScreenKeyboards = Collections.unmodifiableSet(parsed);
                this.boundScreenKeyboardsKnown = true;
                return;
            }
        }
        this.boundScreenKeyboards = Collections.emptySet();
        this.boundScreenKeyboardsKnown = false;
    }

    private boolean isScreenT4Address(String sourceAddr) {
        if (sourceAddr == null || sourceAddr.isEmpty()) {
            return false;
        }
        List<IScreenT4Host> hosts = this.activeScreenT4Hosts;
        for (int i = 0; i < hosts.size(); i++) {
            IScreenT4Host t4 = hosts.get(i);
            if (t4 == null) {
                continue;
            }
            Node n = t4.node();
            if (n != null && sourceAddr.equals(n.address())) {
                return true;
            }
            IScreenT4Host orig = t4.resolveHost();
            if (orig != null && orig != t4) {
                Node origNode = orig.node();
                if (origNode != null && sourceAddr.equals(origNode.address())) {
                    return true;
                }
            }
        }
        IScreenT4Host primary = this.attachedScreenT4;
        if (primary != null) {
            Node n = primary.node();
            if (n != null && sourceAddr.equals(n.address())) {
                return true;
            }
            IScreenT4Host orig = primary.resolveHost();
            if (orig != null && orig != primary) {
                Node origNode = orig.node();
                if (origNode != null && sourceAddr.equals(origNode.address())) {
                    return true;
                }
            }
        }
        Map<String, String> components = (machine != null) ? machine.components() : null;
        if (components != null) {
            synchronized (components) {
                if (TileEntityScreenT4.COMPONENT_NAME.equals(components.get(sourceAddr))) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isAllowedClassicKeyboardSignal(String sourceAddr, String boundScreen) {
        if (isScreenT4Address(sourceAddr)) {
            return false;
        }
        if (boundScreen != null && !boundScreen.isEmpty()) {
            boolean onHartThread = isOnOwnHartDaemonThread();
            if (this.boundScreenKeyboardsDirty || !boundScreen.equals(this.boundClassicScreenForKeyboards)) {
                if (onHartThread) {
                    // Never invoke screen.getKeyboards() / machine.invoke() from a hart thread (RC2);
                    // mark dirty for server-thread refresh on the next tick.
                    this.boundScreenKeyboardsDirty = true;
                } else {
                    refreshBoundScreenKeyboards(boundScreen);
                }
            }
            if (this.boundScreenKeyboardsKnown) {
                if (sourceAddr != null && this.boundScreenKeyboards.contains(sourceAddr)) {
                    return true;
                }
                if (onHartThread) {
                    this.boundScreenKeyboardsDirty = true;
                    return false;
                }
                // Refresh once if an unrecognized keyboard fires (e.g. player just placed a keyboard on the screen).
                long nowWorldTime = (machine != null) ? machine.worldTime() : 0L;
                if (nowWorldTime != this.lastKeyboardRefreshWorldTime) {
                    refreshBoundScreenKeyboards(boundScreen);
                    if (sourceAddr != null && this.boundScreenKeyboards.contains(sourceAddr)) {
                        return true;
                    }
                }
                return false;
            }
            // Safe fallback when mock/headless test machine does not implement screen.getKeyboards().
            return true;
        }
        // No classic OC screen is bound: if a T4 screen is attached, T4 input arrives exclusively via InputListener
        // (block unrelated OC cable keyboards). Allow fallback only for headless VMs with no attached display.
        return this.attachedScreenT4 == null;
    }

    private static int parseClassicMouseCoord(Object arg, int maxDim, int fallback) {
        if (arg instanceof Integer || arg instanceof Long || arg instanceof Short || arg instanceof Byte) {
            int v = ((Number) arg).intValue();
            if (v <= 0) {
                return fallback;
            }
            return clampInt(v, 1, Math.max(1, maxDim));
        }
        if (arg instanceof Double || arg instanceof Float) {
            double d = ((Number) arg).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || d < 0.0D) {
                return fallback;
            }
            int v = (int) Math.floor(d) + 1;
            return clampInt(v, 1, Math.max(1, maxDim));
        }
        return fallback;
    }

    private void syncLiveConsoleResolutionOnServerThread(IScreenT4Host probedScreenT4) {
        OcConsoleBridge bridge = this.consoleBridge;
        if (bridge == null || machine == null) {
            return;
        }
        IScreenT4Host activeT4 = hasAnyGpuForT4() ? probedScreenT4 : null;
        String gpuAddr = findFirstComponentOfType("gpu");
        String screenAddr = (gpuAddr != null) ? findPreferredClassicScreenAddress() : null;
        this.cachedHasClassicDisplay = (gpuAddr != null && screenAddr != null);
        boolean syncedFromClassicGpu = false;
        if (gpuAddr != null && screenAddr != null) {
            syncedFromClassicGpu = bridge.syncResolutionFromGpu(machine, gpuAddr, screenAddr);
        } else if (gpuAddr != null && activeT4 == null) {
            syncedFromClassicGpu = bridge.syncResolutionFromGpu(machine, gpuAddr, null);
        }
        if (!syncedFromClassicGpu && activeT4 != null) {
            ScreenT4Buffer t4Buf = activeT4.resolveHost()
                .getBuffer();
            bridge.resize(t4Buf.getTextColumns(), t4Buf.getTextRows());
        }
        String boundScreen = bridge.getBoundScreenAddress();
        if (boundScreen != null && !boundScreen.isEmpty()) {
            refreshBoundScreenKeyboards(boundScreen);
        } else {
            refreshBoundScreenKeyboards(null);
        }
        UefiFirmware fw = this.uefiFirmware;
        if (fw != null && !fw.isBootServicesExited()) {
            fw.setConsoleSize(bridge.getWidth(), bridge.getHeight());
        }
        VirtioConsoleDevice hvc = this.virtioConsole;
        if (hvc != null) {
            hvc.setSize(bridge.getWidth(), bridge.getHeight());
            if (hvc.getInterruptStatus() != 0) {
                flushConsoleIrq();
            }
        }
        if (syncedFromClassicGpu || activeT4 != null || gpuAddr == null) {
            this.pendingConsoleResolutionSync = false;
        }
    }

    private void drainLinuxSignals() {
        VirtioOcBridgeDevice ocBridge = this.virtioOcBridge;
        VirtioScsiDevice scsi = this.virtioScsi;
        VirtioNetDevice net = this.virtioNet;
        OcConsoleBridge.ReplySink activeSink = (uart != null && consoleBridge != null) ? getActiveConsoleSink() : null;
        if (activeSink == null && ocBridge == null && scsi == null && net == null) {
            return;
        }
        boolean pushedAny = false;
        Signal sig;
        while ((sig = machine.popSignal()) != null) {
            String name = sig.name();
            Object[] args = sig.args();
            // Tee a copy of EVERY popped OC signal into VirtioOcBridgeDevice BEFORE console input
            // filtering — strictly preserving Stage 1 multi-TTY input isolation!
            if (ocBridge != null && ocBridge.isPortAvailable() && name != null) {
                if (ocBridge.offerOcSignal(name, args)) {
                    pushedAny = true;
                }
            }
            if (("component_added".equals(name) || "component_removed".equals(name)) && args != null
                && args.length >= 2) {
                String compType = args[1] != null ? String.valueOf(args[1]) : null;
                boolean isRemoved = "component_removed".equals(name);
                if ("keyboard".equals(compType) || "screen".equals(compType) || "gpu".equals(compType)) {
                    this.boundScreenKeyboardsDirty = true;
                }
                if ("screen".equals(compType)) {
                    if (!isRemoved) {
                        this.pendingConsoleResolutionSync = true;
                    }
                } else if ("gpu".equals(compType) || GraphicsAcceleratorEnvironment.COMPONENT_NAME.equals(compType)) {
                    // Never mutate TileEntityScreenT4 on the vCPU worker thread; defer to server-thread T4 sync.
                    this.screenT4TopologyDirty = true;
                    if (!isRemoved) {
                        this.pendingScreenT4Bind = true;
                        this.pendingConsoleResolutionSync = true;
                    }
                    if (GraphicsAcceleratorEnvironment.COMPONENT_NAME.equals(compType)) {
                        this.peripheralSyncDirty = true;
                    }
                } else if (TileEntityScreenT4.COMPONENT_NAME.equals(compType)) {
                    // Never mutate TileEntityScreenT4 on the vCPU worker thread; defer full detach/rebind to server
                    // thread.
                    this.screenT4TopologyDirty = true;
                    this.pendingScreenT4Bind = true;
                    if (!isRemoved) {
                        this.pendingConsoleResolutionSync = true;
                    }
                } else if (OcBridgeEnvironment.COMPONENT_NAME.equals(compType)) {
                    this.peripheralSyncDirty = true;
                } else if (SoundCardEnvironment.COMPONENT_NAME.equals(compType)) {
                    this.peripheralSyncDirty = true;
                } else if ("filesystem".equals(compType) || "drive".equals(compType)
                    || "disk_drive".equals(compType)
                    || "optical_drive".equals(compType)
                    || "optical_burner".equals(compType)) {
                        this.scsiStorageSyncDirty = true;
                    } else if (OcInternetAccessPolicy.COMPONENT_TYPE_INTERNET.equals(compType)) {
                        // Never probe OC component callbacks on the vCPU worker thread; defer to server thread.
                        this.netPolicySyncDirty = true;
                    }
            }
            if (activeSink == null) {
                continue;
            }
            if ("component_added".equals(name) || "component_removed".equals(name)) {
                // Already handled above.
            } else if ("key_down".equals(name) && args != null && args.length >= 3) {
                String sourceAddr = args[0] != null ? String.valueOf(args[0]) : null;
                String boundScreen = consoleBridge.getBoundScreenAddress();
                if (isAllowedClassicKeyboardSignal(sourceAddr, boundScreen)) {
                    int charCode = toIntArg(args[1]);
                    int keyCode = toIntArg(args[2]);
                    if (isScreenT4XhciKeyboardInputActive()) {
                        XhciUsbPciDevice xhci = this.xhciUsb;
                        if (xhci != null && xhci.pushLwjglKey(keyCode, true)) {
                            xhci.poll();
                            pushedAny = true;
                        }
                    } else {
                        consoleBridge.feedKeyDown(activeSink, charCode, keyCode);
                        pushedAny = true;
                    }
                }
            } else if ("key_up".equals(name) && args != null && args.length >= 3) {
                String sourceAddr = args[0] != null ? String.valueOf(args[0]) : null;
                String boundScreen = consoleBridge.getBoundScreenAddress();
                if (isAllowedClassicKeyboardSignal(sourceAddr, boundScreen)) {
                    int keyCode = toIntArg(args[2]);
                    XhciUsbPciDevice xhci = this.xhciUsb;
                    int effLinuxKey = VirtioInputDevice.lwjglToLinuxKey(keyCode);
                    if (xhci != null && (isScreenT4XhciKeyboardInputActive()
                        || (effLinuxKey > 0 && xhci.isLinuxKeyPressed(effLinuxKey)))) {
                        if (xhci.pushLwjglKey(keyCode, false)) {
                            xhci.poll();
                            pushedAny = true;
                        }
                    }
                }
            } else if ("clipboard".equals(name) && args != null && args.length >= 2 && args[1] != null) {
                String sourceAddr = args[0] != null ? String.valueOf(args[0]) : null;
                String boundScreen = consoleBridge.getBoundScreenAddress();
                if (isAllowedClassicKeyboardSignal(sourceAddr, boundScreen)) {
                    consoleBridge.feedClipboard(activeSink, String.valueOf(args[1]));
                    pushedAny = true;
                }
            } else if (("touch".equals(name) || "drag".equals(name) || "drop".equals(name) || "scroll".equals(name))
                && args != null
                && args.length >= 4) {
                    String sourceAddr = args[0] != null ? String.valueOf(args[0]) : null;
                    String boundScreen = consoleBridge.getBoundScreenAddress();
                    if (boundScreen != null && !boundScreen.isEmpty() && boundScreen.equals(sourceAddr)) {
                        int col = parseClassicMouseCoord(args[1], consoleBridge.getWidth(), lastClassicMouseCol);
                        int row = parseClassicMouseCoord(args[2], consoleBridge.getHeight(), lastClassicMouseRow);
                        lastClassicMouseCol = col;
                        lastClassicMouseRow = row;
                        int btnOrDir = toIntArg(args[3]);
                        boolean emitted;
                        if ("touch".equals(name)) {
                            emitted = consoleBridge.feedMousePress(activeSink, col, row, btnOrDir, 0);
                        } else if ("drag".equals(name)) {
                            emitted = consoleBridge.feedMouseDrag(activeSink, col, row, btnOrDir, 0);
                        } else if ("drop".equals(name)) {
                            emitted = consoleBridge.feedMouseRelease(activeSink, col, row, btnOrDir, 0);
                        } else {
                            emitted = consoleBridge.feedMouseWheel(activeSink, col, row, btnOrDir, 0);
                        }
                        if (emitted) {
                            pushedAny = true;
                        }
                    }
                } else if ("screen_resized".equals(name) && args != null && args.length >= 3) {
                    String resizedScreen = args[0] != null ? String.valueOf(args[0]) : null;
                    int newW = toIntArg(args[1]);
                    int newH = toIntArg(args[2]);
                    String boundScreen = consoleBridge.getBoundScreenAddress();
                    boolean allowResize = !isScreenT4Address(resizedScreen) && (this.attachedScreenT4 == null
                        || (boundScreen != null && !boundScreen.isEmpty() && boundScreen.equals(resizedScreen)));
                    if (allowResize && consoleBridge.handleScreenResized(resizedScreen, newW, newH)) {
                        if (uefiFirmware != null && !uefiFirmware.isBootServicesExited()) {
                            uefiFirmware.setConsoleSize(consoleBridge.getWidth(), consoleBridge.getHeight());
                        }
                        if (virtioConsole != null) {
                            virtioConsole.setSize(consoleBridge.getWidth(), consoleBridge.getHeight());
                            pushedAny = true;
                        }
                    }
                }
        }
        if (ocBridge != null && ocBridge.pollExpiredSignalWaits()) {
            pushedAny = true;
        }
        if (pushedAny && plic != null && cpu != null) {
            plic.updateCsrs(cpu.getCsrs());
            unparkHart(0);
        }
    }

    private static int toIntArg(Object arg) {
        if (arg instanceof Number) {
            return ((Number) arg).intValue();
        }
        if (arg instanceof Character) {
            return ((Character) arg).charValue();
        }
        return 0;
    }

    private ExecutionResult unhandledTrapError() {
        return unhandledTrapError(0);
    }

    private ExecutionResult unhandledTrapError(int hartId) {
        RiscVCpu c = getHartCpu(hartId);
        if (c == null) {
            c = this.cpu;
        }
        TrapException trap = (c != null) ? c.getLastUnhandledTrap() : null;
        String detail = (trap != null) ? String.format(
            "RISC-V trap on hart %d (%s) at pc=0x%016x tval=0x%016x",
            hartId,
            TrapException.causeName(trap.getCauseCode()),
            c.getPc(),
            trap.getTval()) : ("RISC-V unhandled trap on hart " + hartId);
        return new ExecutionResult.Error(detail);
    }

    private static Object resolveClassicScreenHost(Object env) {
        if (env == null) {
            return null;
        }
        if (env instanceof TileEntity || env instanceof RackMountable) {
            return env;
        }
        try {
            Method hostMethod = env.getClass()
                .getMethod("host");
            if (hostMethod.getParameterTypes().length == 0) {
                return hostMethod.invoke(env);
            }
        } catch (Throwable ignored) {
            // Not a TextBuffer wrapper exposing host().
        }
        return env;
    }

    private boolean isPhysicalClassicScreen(String screenAddr) {
        if (screenAddr == null || screenAddr.isEmpty()) {
            return false;
        }
        Component comp = findVisibleComponent(screenAddr);
        if (comp == null) {
            return false;
        }
        Object host = resolveClassicScreenHost(comp.host());
        return (host instanceof TileEntity) && !(host instanceof RackMountable);
    }

    private boolean isTerminalServerClassicScreen(String screenAddr) {
        if (screenAddr == null || screenAddr.isEmpty()) {
            return false;
        }
        Component comp = findVisibleComponent(screenAddr);
        if (comp == null) {
            return false;
        }
        Object host = resolveClassicScreenHost(comp.host());
        return host instanceof RackMountable;
    }

    /**
     * Selects the preferred classic OpenComputers {@code "screen"} component address with strict
     * physical-first preference so a Rack-mounted vanilla OC {@code TerminalServer} can never
     * hijack a physical OC Tier 1–3 {@link TileEntity} screen:
     * <ol>
     * <li>Already-bound physical {@code TileEntity} screen if still connected (sticky).</li>
     * <li>First physical {@code TileEntity} screen (sorted deterministically by address).</li>
     * <li>Already-bound or first non-{@code TerminalServer} screen (e.g. headless test mocks).</li>
     * <li>Fallback to already-bound or first {@code TerminalServer} when no physical screen exists.</li>
     * </ol>
     */
    private String findPreferredClassicScreenAddress() {
        List<String> screenAddrs = findComponentsOfType("screen");
        if (screenAddrs.isEmpty()) {
            return null;
        }
        OcConsoleBridge bridge = this.consoleBridge;
        String currentBound = (bridge != null) ? bridge.getBoundScreenAddress() : null;
        boolean boundPresent = (currentBound != null && !currentBound.isEmpty() && screenAddrs.contains(currentBound));

        if (boundPresent && isPhysicalClassicScreen(currentBound)) {
            return currentBound;
        }
        for (int i = 0; i < screenAddrs.size(); i++) {
            String addr = screenAddrs.get(i);
            if (isPhysicalClassicScreen(addr)) {
                return addr;
            }
        }
        if (boundPresent && !isTerminalServerClassicScreen(currentBound)) {
            return currentBound;
        }
        for (int i = 0; i < screenAddrs.size(); i++) {
            String addr = screenAddrs.get(i);
            if (!isTerminalServerClassicScreen(addr)) {
                return addr;
            }
        }
        return boundPresent ? currentBound : screenAddrs.get(0);
    }

    private String findFirstComponentOfType(String wantedType) {
        Map<String, String> components = machine.components();
        if (components == null) {
            return null;
        }
        synchronized (components) {
            for (Map.Entry<String, String> entry : components.entrySet()) {
                if (wantedType.equals(entry.getValue())) {
                    return entry.getKey();
                }
            }
        }
        return null;
    }

    private List<String> findComponentsOfType(String wantedType) {
        List<String> result = new ArrayList<String>();
        Map<String, String> components = machine.components();
        if (components == null) {
            return result;
        }
        synchronized (components) {
            for (Map.Entry<String, String> entry : components.entrySet()) {
                if (wantedType.equals(entry.getValue())) {
                    String key = entry.getKey();
                    if (key != null) {
                        result.add(key);
                    }
                }
            }
        }
        Collections.sort(result);
        return result;
    }

    /**
     * Builds a deterministic physical bay index map ({@code componentAddress -> slotOrder}) on the
     * Minecraft server thread. Prefers live {@link ComponentInventory#components()} slot order so
     * newly-inserted vanilla OpenComputers {@code HardDiskDrive}s (whose NBT {@code oc:data.node.address}
     * is not persisted until {@code saveComponents()}) are ordered identically to their physical bays,
     * falling back to {@link MachineHost#componentSlot(String)} and {@link MachineHost#internalComponents()}.
     */
    private Map<String, Integer> buildInternalBayOrderOnServerThread() {
        return buildInternalBayOrder(this.machine);
    }

    static Map<String, Integer> buildInternalBayOrder(Machine machine) {
        Map<String, Integer> bayOrder = new HashMap<String, Integer>();
        if (machine == null || machine.host() == null) {
            return bayOrder;
        }
        MachineHost host = machine.host();
        if (host instanceof ComponentInventory) {
            ComponentInventory compInv = (ComponentInventory) host;
            Option<ManagedEnvironment>[] liveComps = compInv.components();
            if (liveComps != null) {
                for (int slot = 0; slot < liveComps.length; slot++) {
                    String addr = null;
                    Option<ManagedEnvironment> opt = liveComps[slot];
                    if (opt != null && opt.isDefined()) {
                        ManagedEnvironment env = opt.get();
                        if (env != null && env.node() != null) {
                            addr = env.node()
                                .address();
                        }
                    }
                    if (addr == null || addr.isEmpty()) {
                        ItemStack stack = compInv.getStackInSlot(slot);
                        if (stack != null) {
                            addr = extractComponentAddressFromStack(stack);
                        }
                    }
                    if (addr != null && !addr.isEmpty() && !bayOrder.containsKey(addr)) {
                        bayOrder.put(addr, Integer.valueOf(slot));
                    }
                }
                return bayOrder;
            }
        }
        Iterable<ItemStack> internal = host.internalComponents();
        if (internal == null) {
            return bayOrder;
        }
        int idx = 0;
        for (ItemStack stack : internal) {
            if (stack != null) {
                String addr = extractComponentAddressFromStack(stack);
                if (addr != null && !addr.isEmpty() && !bayOrder.containsKey(addr)) {
                    bayOrder.put(addr, Integer.valueOf(idx));
                }
            }
            idx++;
        }
        return bayOrder;
    }

    static String extractComponentAddressFromStack(ItemStack stack) {
        String addr = DriverLargeHdd.getAddress(stack);
        if (addr != null && !addr.isEmpty()) {
            return addr;
        }
        if (stack == null || !stack.hasTagCompound()) {
            return null;
        }
        NBTTagCompound root = stack.getTagCompound();
        if (root == null || !root.hasKey(DriverLargeHdd.OC_DATA_TAG)) {
            return null;
        }
        NBTTagCompound data = root.getCompoundTag(DriverLargeHdd.OC_DATA_TAG);
        if (data != null && data.hasKey("oc:node")) {
            NBTTagCompound ocNode = data.getCompoundTag("oc:node");
            if (ocNode != null && ocNode.hasKey(DriverLargeHdd.ADDRESS_TAG)) {
                String alt = ocNode.getString(DriverLargeHdd.ADDRESS_TAG);
                if (alt != null && !alt.isEmpty()) {
                    return alt;
                }
            }
        }
        return null;
    }

    static List<String> orderAddressesByInternalBayThenUuid(List<String> addresses,
        final Map<String, Integer> internalBayOrder, String tmpAddr) {
        List<String> ordered = new ArrayList<String>(addresses.size());
        boolean hasTmp = false;
        for (int i = 0; i < addresses.size(); i++) {
            String addr = addresses.get(i);
            if (addr == null) {
                continue;
            }
            if (tmpAddr != null && tmpAddr.equals(addr)) {
                hasTmp = true;
            } else {
                ordered.add(addr);
            }
        }
        Collections.sort(ordered, new Comparator<String>() {

            @Override
            public int compare(String a, String b) {
                Integer bayA = (internalBayOrder != null) ? internalBayOrder.get(a) : null;
                Integer bayB = (internalBayOrder != null) ? internalBayOrder.get(b) : null;
                if (bayA != null && bayB != null) {
                    int cmp = Integer.compare(bayA.intValue(), bayB.intValue());
                    return cmp != 0 ? cmp : a.compareTo(b);
                }
                if (bayA != null) {
                    return -1;
                }
                if (bayB != null) {
                    return 1;
                }
                return a.compareTo(b);
            }
        });
        if (hasTmp) {
            ordered.add(tmpAddr);
        }
        return ordered;
    }

    private static void autoHealGptOnOpen(SparseDiskBlockBackend backend, File svhdFile, String fsAddr) {
        if (backend == null || backend.isReadOnly()) {
            return;
        }
        try {
            GptImageRepair.RepairResult result = GptImageRepair.autoHealIfSafeOnOpen(backend);
            if (result.repaired) {
                OcRiscVMod.LOG.info(
                    "Auto-healed GPT on sparse HDD {} ({}): {}",
                    svhdFile != null ? svhdFile.getName() : "<unknown>",
                    fsAddr != null ? fsAddr : "<unknown>",
                    result.summary);
            }
        } catch (IOException e) {
            OcRiscVMod.LOG.warn(
                "Skipped GPT auto-heal on sparse HDD {} ({}): {}",
                svhdFile != null ? svhdFile.getName() : "<unknown>",
                fsAddr != null ? fsAddr : "<unknown>",
                e.getMessage());
        }
    }

    private static boolean startsWithLinuxBootMagic(byte[] image) {
        if (image == null || image.length < LINUX_BOOT_MAGIC.length) {
            return false;
        }
        for (int i = 0; i < LINUX_BOOT_MAGIC.length; i++) {
            if (image[i] != LINUX_BOOT_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean startsWithEdk2BootMagic(byte[] image) {
        if (image == null || image.length < EDK2_BOOT_MAGIC.length) {
            return false;
        }
        for (int i = 0; i < EDK2_BOOT_MAGIC.length; i++) {
            if (image[i] != EDK2_BOOT_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    static boolean isResetNvramDirective(String eepromDataText) {
        return eepromDataText != null && "reset-nvram".equalsIgnoreCase(eepromDataText.trim());
    }

    private ExecutionResult finishBootFromEeprom(PendingSync completed) {
        if (completed.error != null) {
            return new ExecutionResult.Error("failed to read EEPROM: " + errorMessage(completed.error));
        }
        if (completed.result == null || completed.result.length == 0 || completed.result[0] == null) {
            return new ExecutionResult.Error("EEPROM is empty");
        }

        byte[] image = toBytes(completed.result[0]);
        if (image == null) {
            return new ExecutionResult.Error(
                "unsupported EEPROM data type: " + completed.result[0].getClass()
                    .getSimpleName());
        }
        if (image.length == 0) {
            return new ExecutionResult.Error("EEPROM is empty");
        }

        // Path B0: EEPROM (EDK II UEFI) magic "OCEDK2V1" -> genuine TianoCore EDK II UEFI firmware.
        if (startsWithEdk2BootMagic(image)) {
            long ramBytes = (cpu != null && cpu.getRam() != null) ? cpu.getRam()
                .getSizeBytes() : this.memoryBytes;
            if (ramBytes < MIN_EDK2_RAM_BYTES) {
                long installedMiB = ramBytes / (1024L * 1024L);
                return new ExecutionResult.Error(
                    "EDK II UEFI requires at least 64 MiB RAM (installed: " + installedMiB
                        + " MiB). Install a 64 MB+ Memory module.");
            }
            if (!Edk2FirmwareAssets.isAvailable()) {
                return new ExecutionResult.Error("TianoCore EDK II firmware ROM assets are missing");
            }
            this.pendingSync = PendingSync.edk2BootScan(completed.address);
            return new ExecutionResult.SynchronizedCall();
        }

        // Path B: EEPROM (RISC-V Linux Boot) magic "OCLINUX1" -> scan attached disks/optical drives on server thread.
        if (startsWithLinuxBootMagic(image)) {
            String extraCmdline = null;
            if (image.length > LINUX_BOOT_MAGIC.length) {
                String tail = new String(
                    image,
                    LINUX_BOOT_MAGIC.length,
                    image.length - LINUX_BOOT_MAGIC.length,
                    StandardCharsets.UTF_8).trim();
                if (!tail.isEmpty()) {
                    extraCmdline = tail;
                }
            }
            this.pendingSync = PendingSync.linuxBootScan(completed.address, extraCmdline);
            return new ExecutionResult.SynchronizedCall();
        }

        // Path A: Direct RISC-V Linux Image / Image.gz / EFI zboot stored directly in EEPROM.
        boolean recognizedLinux = false;
        try {
            boolean wrapped = LinuxBootLoader.isGzipped(image) || LinuxBootLoader.isEfiZboot(image);
            byte[] maybeUnzipped = wrapped ? LinuxBootLoader.unwrapKernelImage(
                image,
                (int) Math.min(
                    cpu.getRam()
                        .getSizeBytes(),
                    (long) Integer.MAX_VALUE))
                : image;
            if (LinuxBootLoader.isLinuxImage(maybeUnzipped)) {
                recognizedLinux = true;
                OcInternetAccessPolicy netPolicy = createInternetAccessPolicy();
                OcInternetAccessPolicy activeNetPolicy = netPolicy.isNetworkingEnabled() ? netPolicy : null;
                activateLinuxBoot(
                    new LinuxBootLoader.BootConfig(maybeUnzipped, null, null, 0, activeNetPolicy != null),
                    Collections.<VirtioBlockDevice.BlockBackend>emptyList(),
                    Collections.<VmSnapshotStore.BlockSlotMeta>emptyList(),
                    Collections.<InitialScsiTarget>emptyList(),
                    activeNetPolicy,
                    hasAnyGpuForT4() ? findAttachedScreenT4() : null);
                return null;
            }
        } catch (IllegalArgumentException e) {
            if (recognizedLinux || LinuxBootLoader.isGzipped(image) || LinuxBootLoader.isEfiZboot(image)) {
                return new ExecutionResult.Error("Linux boot image error: " + e.getMessage());
            }
        }

        // Standard M-mode BIOS / ELF64 / Raw binary boot path (100% backward-compatible).
        try {
            detachEdk2Devices(false);
            closeVirtioBlocks();
            this.linuxMode = false;
            cpu.getRam()
                .clear();
            long entryPc = ElfLoader.load(image, cpu.getRam());
            cpu.reset(entryPc);
            cpu.setReg(
                RiscVCpu.REG_SP,
                RamMemory.RAM_BASE + cpu.getRam()
                    .getSizeBytes());
            cpu.setReg(RiscVCpu.REG_A0, RamMemory.RAM_BASE);
            cpu.setReg(
                RiscVCpu.REG_A1,
                cpu.getRam()
                    .getSizeBytes());
            cpu.setReg(RiscVCpu.REG_A2, SyscallNumbers.ABI_VERSION);
            syncCpuToNativeIfActive();
            this.initialized = true;
            return null;
        } catch (IllegalArgumentException e) {
            return new ExecutionResult.Error("boot image error: " + e.getMessage());
        }
    }

    private LinuxScanResult performLinuxBootScan(String eepromAddr, String eepromCmdline, boolean forceEdk2) {
        // Probe attached Tier 4 TrueColor Screen ("screen_t4") on the synchronized server thread
        // (strictly gated on an OC "gpu" or "riscv_gpu" being connected to this machine).
        IScreenT4Host probedScreenT4 = hasAnyGpuForT4() ? findAttachedScreenT4() : null;

        // Synchronize live OC GPU/Screen (or T4 Screen 8x16 text grid) resolution before UEFI/Linux boots
        // so UEFI ConOut QueryMode and the initial console grid match the real display immediately.
        syncLiveConsoleResolutionOnServerThread(probedScreenT4);

        // Probe OpenComputers Internet Card on the synchronized server thread; networking is ONLY enabled
        // when an OC "internet" component is installed AND permitted by OC internet settings.
        OcInternetAccessPolicy probedNetPolicy = createInternetAccessPolicy();
        probedNetPolicy.probeInternetComponent();
        OcInternetAccessPolicy activeNetPolicy = probedNetPolicy.isNetworkingEnabled() ? probedNetPolicy : null;

        // Probe attached Sound Card ("riscv_audio") + host UUID/dimension/coordinates strictly on the
        // synchronized server thread so finishLinuxBootScan() on the OC worker thread never touches
        // machine.components(), OC network nodes, or Minecraft World/TileEntity state off-thread.
        boolean probedSoundCardPresent = hasSoundCardComponent();
        SoundCardEnvironment probedSoundCardEnv = probedSoundCardPresent ? findSoundCardEnvironment() : null;
        AudioHostLocation probedAudioHostLocation = probedSoundCardPresent
            ? captureAudioHostLocation(probedSoundCardEnv)
            : null;

        Map<String, Integer> internalBayOrder = buildInternalBayOrderOnServerThread();
        List<String> allFs = findComponentsOfType("filesystem");
        String tmpAddr = machine.tmpAddress();
        List<String> orderedFsAddrs = orderAddressesByInternalBayThenUuid(allFs, internalBayOrder, tmpAddr);

        List<OpticalDriveSpec> opticalDrives = collectOpticalDrivesOnServerThread();
        List<File> opticalIsoFiles = new ArrayList<File>();
        Set<String> seenOpticalPaths = new HashSet<String>();
        for (int i = 0; i < opticalDrives.size(); i++) {
            File iso = opticalDrives.get(i).isoFile;
            if (iso != null && iso.isFile() && iso.length() >= VirtioBlockDevice.SECTOR_SIZE) {
                if (seenOpticalPaths.add(canonicalOrAbsPath(iso))) {
                    opticalIsoFiles.add(iso);
                }
            }
        }
        List<DiskDriveSpec> diskDrives = collectDiskDrivesOnServerThread();
        List<BootFsView> fsViews = new ArrayList<BootFsView>(orderedFsAddrs.size() + opticalIsoFiles.size());
        boolean hasNonDirectFs = false;
        for (int i = 0; i < orderedFsAddrs.size(); i++) {
            String fsAddr = orderedFsAddrs.get(i);
            li.cil.oc.api.fs.FileSystem directFs = tryGetDirectFileSystem(fsAddr);
            if (directFs == null) {
                hasNonDirectFs = true;
            }
            fsViews.add(createBootFsViewOnServerThread(fsAddr, directFs, tryGetComponentLabel(fsAddr)));
        }

        List<UnmanagedDriveSpec> unmanagedDrives = collectUnmanagedDrivesOnServerThread(internalBayOrder);
        String eepromDataCmdline = readEepromDataCmdlineOnServerThread(eepromAddr);
        boolean resetEdk2Nvram = false;
        if (isResetNvramDirective(eepromDataCmdline)) {
            boolean edk2Eligible = forceEdk2 || (OcRiscVConfig.isEdk2DefaultUefiEngine() && cpu != null
                && cpu.getRam() != null
                && cpu.getRam()
                    .getSizeBytes() >= MIN_EDK2_RAM_BYTES);
            if (edk2Eligible) {
                resetEdk2Nvram = true;
                clearEepromDataOnServerThread(eepromAddr);
                eepromDataCmdline = null;
            }
        }

        DeferredBootScanPlan plan = new DeferredBootScanPlan(
            opticalDrives,
            opticalIsoFiles,
            diskDrives,
            fsViews,
            tmpAddr,
            unmanagedDrives,
            eepromCmdline,
            eepromDataCmdline,
            activeNetPolicy,
            probedScreenT4,
            probedSoundCardPresent,
            probedSoundCardEnv,
            probedAudioHostLocation,
            forceEdk2,
            resetEdk2Nvram);
        if (!hasNonDirectFs) {
            // Defer all host disk I/O (.svhd L1/L2 open, ISO/GPT/FAT32 UEFI scan, and direct-boot
            // kernel/initramfs reads) off the Minecraft main server thread onto the OC worker thread.
            return LinuxScanResult.deferred(plan);
        }
        return executeLinuxBootScan(plan);
    }

    private List<UnmanagedDriveSpec> collectUnmanagedDrivesOnServerThread(Map<String, Integer> internalBayOrder) {
        List<UnmanagedDriveSpec> result = new ArrayList<UnmanagedDriveSpec>();
        List<String> driveAddrs = orderAddressesByInternalBayThenUuid(
            findComponentsOfType("drive"),
            internalBayOrder,
            null);
        Set<String> seenDrives = new HashSet<String>();
        for (int i = 0; i < driveAddrs.size() && result.size() < MAX_VIRTIO_BLK_DEVICES; i++) {
            String driveAddr = driveAddrs.get(i);
            if (driveAddr == null || !seenDrives.add(driveAddr)) {
                continue;
            }
            Component comp = findVisibleComponent(driveAddr);
            if (comp == null || comp.host() == null) {
                continue;
            }
            VirtioBlockDevice.BlockBackend backend = tryCreateUnmanagedDriveBackend(comp.host());
            if (backend != null) {
                String label = formatHddDriveLabel(driveAddr, tryGetComponentLabel(driveAddr), "OC-Drive");
                result.add(new UnmanagedDriveSpec(backend, label, driveAddr));
            }
        }
        return result;
    }

    private String readEepromDataCmdlineOnServerThread(String eepromAddr) {
        if (eepromAddr == null) {
            return null;
        }
        try {
            Object[] dataRes = machine.invoke(eepromAddr, "getData", new Object[0]);
            if (dataRes != null && dataRes.length > 0 && dataRes[0] != null) {
                byte[] dataBytes = toBytes(dataRes[0]);
                if (dataBytes != null && dataBytes.length > 0) {
                    String text = new String(dataBytes, StandardCharsets.UTF_8).trim();
                    if (!text.isEmpty()) {
                        return text;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void clearEepromDataOnServerThread(String eepromAddr) {
        if (eepromAddr == null || machine == null) {
            return;
        }
        try {
            machine.invoke(eepromAddr, "setData", new Object[] { new byte[0] });
        } catch (Throwable ignored) {}
    }

    private LinuxScanResult executeLinuxBootScan(DeferredBootScanPlan plan) {
        List<File> opticalIsoFiles = plan.opticalIsoFiles;
        List<BootFsView> fsViews = new ArrayList<BootFsView>(plan.fsViews);
        String tmpAddr = plan.tmpAddr;
        String eepromCmdline = plan.eepromCmdline;
        String eepromDataCmdline = plan.eepromDataCmdline;
        OcInternetAccessPolicy activeNetPolicy = plan.activeNetPolicy;

        List<Iso9660FileSystem> tempIsoFsList = new ArrayList<Iso9660FileSystem>();
        List<UefiFirmware.DriveDescriptor> vmDrives = new ArrayList<UefiFirmware.DriveDescriptor>();
        List<VirtioBlockDevice.BlockBackend> openedBackends = new ArrayList<VirtioBlockDevice.BlockBackend>();
        List<VmSnapshotStore.BlockSlotMeta> openedMetas = new ArrayList<VmSnapshotStore.BlockSlotMeta>();
        List<InitialScsiTarget> openedScsiTargets = new ArrayList<InitialScsiTarget>();
        boolean ownershipTransferred = false;

        try {
            // Build Unified Virtual Storage Bus:
            // - Boot HDDs (managed .svhd / raw .img / unmanaged OC "drive") -> VirtIO-Blk (/dev/vdX)
            // - Optical Drives/Burners (even when empty!) -> VirtIO-SCSI targets 0..7 (/dev/srX)
            // - Removable OC Floppy Drives & standalone floppies -> VirtIO-SCSI targets 8..15 (/dev/sdX)
            enumerateVmBlockDrives(
                plan.opticalDrives,
                plan.diskDrives,
                fsViews,
                tmpAddr,
                plan.unmanagedDrives,
                vmDrives,
                openedBackends,
                openedMetas,
                openedScsiTargets);

            // Genuine TianoCore EDK II UEFI Boot Path (EEPROM "OCEDK2V1" supports 0-disk boot into Setup/BDS!).
            if (plan.forceEdk2) {
                ownershipTransferred = true;
                return LinuxScanResult.edk2(
                    openedBackends,
                    openedMetas,
                    openedScsiTargets,
                    activeNetPolicy,
                    plan.screenT4,
                    plan.soundCardPresent,
                    plan.soundCardEnv,
                    plan.audioHostLocation,
                    plan.resetEdk2Nvram);
            }

            // Primary Real-VM Boot Path: scan raw block & SCSI optical sectors for El Torito / GPT / MBR ->
            // FAT ESP -> /EFI/BOOT/BOOTRISCV64.EFI and boot natively through RISC-V64 UEFI Boot Services!
            if (cpu.getRam()
                .getSizeBytes() >= UefiFirmware.MIN_UEFI_RAM_BYTES) {
                UefiFirmware.BootCandidate uefiCandidate = UefiFirmware.findBootableEfi(vmDrives);
                if (uefiCandidate != null) {
                    // Opt-in config upgrade: defaultUefiEngine == "edk2" upgrades "OCLINUX1" to genuine
                    // TianoCore EDK II when RAM >= 64 MiB and UEFI boot media is present.
                    if (OcRiscVConfig.isEdk2DefaultUefiEngine() && cpu.getRam()
                        .getSizeBytes() >= MIN_EDK2_RAM_BYTES
                        && Edk2FirmwareAssets.isAvailable()) {
                        ownershipTransferred = true;
                        return LinuxScanResult.edk2(
                            openedBackends,
                            openedMetas,
                            openedScsiTargets,
                            activeNetPolicy,
                            plan.screenT4,
                            plan.soundCardPresent,
                            plan.soundCardEnv,
                            plan.audioHostLocation,
                            plan.resetEdk2Nvram);
                    }
                    ownershipTransferred = true;
                    return LinuxScanResult.uefi(
                        uefiCandidate,
                        vmDrives,
                        openedBackends,
                        openedMetas,
                        openedScsiTargets,
                        activeNetPolicy,
                        plan.screenT4,
                        plan.soundCardPresent,
                        plan.soundCardEnv,
                        plan.audioHostLocation);
                }
            }

            // Fallback Direct-Boot Path (non-UEFI discs, legacy /boot/Image, Buildroot, or mock OC filesystems):
            // Also expose inserted optical ISO files directly in case their filesystem node is not yet connected.
            for (int i = 0; i < opticalIsoFiles.size(); i++) {
                Iso9660FileSystem isoFs = new Iso9660FileSystem(opticalIsoFiles.get(i));
                tempIsoFsList.add(isoFs);
                fsViews.add(new BootFsView(null, isoFs, null));
            }

            int ramLimit = (int) Math.min(
                (long) Integer.MAX_VALUE,
                Math.max(
                    1024L * 1024L,
                    cpu.getRam()
                        .getSizeBytes()));
            byte[] kernelBytes = null;
            String kernelPath = null;
            BootFsView bootFs = null;
            BootConfigEntry bootCfg = null;
            String oversizedKernelHint = null;

            for (int i = 0; i < fsViews.size() && kernelBytes == null; i++) {
                BootFsView view = fsViews.get(i);

                // 1. Try bootloader configs (grub.cfg / extlinux.conf / syslinux.cfg) first for exact paths & cmdline.
                BootConfigEntry parsedCfg = findBootloaderConfig(view);
                if (parsedCfg != null && parsedCfg.kernelPath != null) {
                    FileReadOutcome outcome = readBootFile(view, parsedCfg.kernelPath, ramLimit);
                    if (outcome.data != null && outcome.data.length > 0) {
                        kernelBytes = outcome.data;
                        kernelPath = parsedCfg.kernelPath;
                        bootFs = view;
                        bootCfg = parsedCfg;
                        break;
                    } else if (outcome.tooLarge && oversizedKernelHint == null) {
                        oversizedKernelHint = formatOversizedKernelHint(
                            parsedCfg.kernelPath,
                            outcome.fileSize,
                            ramLimit);
                    }
                }

                // 2. Try well-known static kernel paths.
                for (int k = 0; k < LINUX_KERNEL_PATHS.length && kernelBytes == null; k++) {
                    FileReadOutcome outcome = readBootFile(view, LINUX_KERNEL_PATHS[k], ramLimit);
                    if (outcome.data != null && outcome.data.length > 0) {
                        kernelBytes = outcome.data;
                        kernelPath = LINUX_KERNEL_PATHS[k];
                        bootFs = view;
                        bootCfg = parsedCfg;
                        break;
                    } else if (outcome.tooLarge && oversizedKernelHint == null) {
                        oversizedKernelHint = formatOversizedKernelHint(
                            LINUX_KERNEL_PATHS[k],
                            outcome.fileSize,
                            ramLimit);
                    }
                }

                // 3. Dynamically scan /boot, /, /casper, /live for versioned/flavored kernels (e.g. vmlinuz-lts,
                // vmlinuz-6.12.0-riscv64, Image-*).
                for (int d = 0; d < LINUX_SCAN_DIRS.length && kernelBytes == null; d++) {
                    String dir = LINUX_SCAN_DIRS[d];
                    String[] entries = view.list(dir);
                    if (entries == null || entries.length == 0) {
                        continue;
                    }
                    List<String> candidates = findKernelCandidates(dir, entries);
                    for (int c = 0; c < candidates.size(); c++) {
                        String candidatePath = candidates.get(c);
                        FileReadOutcome outcome = readBootFile(view, candidatePath, ramLimit);
                        if (outcome.data != null && outcome.data.length > 0
                            && LinuxBootLoader.isRecognizedKernelImage(outcome.data)) {
                            kernelBytes = outcome.data;
                            kernelPath = candidatePath;
                            bootFs = view;
                            bootCfg = parsedCfg;
                            break;
                        } else if (outcome.tooLarge && oversizedKernelHint == null) {
                            oversizedKernelHint = formatOversizedKernelHint(candidatePath, outcome.fileSize, ramLimit);
                        }
                    }
                }
            }

            if (kernelBytes == null) {
                if (oversizedKernelHint != null) {
                    throw new IllegalStateException(oversizedKernelHint);
                }
                throw new IllegalStateException(
                    "no Linux kernel found (UEFI /EFI/BOOT/BOOTRISCV64.EFI, /boot/vmlinuz*, /boot/Image*, or /boot/vmlinux*)");
            }

            // Order filesystems with bootFs first for initrd, cmdline, and rootfs lookup.
            List<BootFsView> searchFs = new ArrayList<BootFsView>(fsViews.size());
            if (bootFs != null) {
                searchFs.add(bootFs);
            }
            for (int i = 0; i < fsViews.size(); i++) {
                BootFsView view = fsViews.get(i);
                if (view != bootFs) {
                    searchFs.add(view);
                }
            }

            // Initrd lookup: bootloader config -> kernel-flavor-matched -> static paths -> dynamic scan.
            byte[] initrdBytes = null;
            if (bootFs != null && bootCfg != null && bootCfg.initrdPath != null) {
                FileReadOutcome outcome = readBootFile(bootFs, bootCfg.initrdPath, ramLimit);
                if (outcome.data != null && outcome.data.length > 0) {
                    initrdBytes = outcome.data;
                }
            }

            String kernelSuffix = extractKernelSuffix(kernelPath);
            if (initrdBytes == null && bootFs != null && !kernelSuffix.isEmpty()) {
                String kernelDir = parentDirOf(kernelPath);
                String[] flavorCandidates = new String[] { joinPath(kernelDir, "initramfs" + kernelSuffix),
                    joinPath(kernelDir, "initramfs" + kernelSuffix + ".img"),
                    joinPath(kernelDir, "initrd.img" + kernelSuffix), joinPath(kernelDir, "initrd" + kernelSuffix) };
                for (int f = 0; f < flavorCandidates.length; f++) {
                    FileReadOutcome outcome = readBootFile(bootFs, flavorCandidates[f], ramLimit);
                    if (outcome.data != null && outcome.data.length > 0) {
                        initrdBytes = outcome.data;
                        break;
                    }
                }
            }

            initrdSearch: for (int i = 0; i < searchFs.size() && initrdBytes == null; i++) {
                BootFsView view = searchFs.get(i);
                for (int k = 0; k < LINUX_INITRD_PATHS.length; k++) {
                    FileReadOutcome outcome = readBootFile(view, LINUX_INITRD_PATHS[k], ramLimit);
                    if (outcome.data != null && outcome.data.length > 0) {
                        initrdBytes = outcome.data;
                        break initrdSearch;
                    }
                }
                for (int d = 0; d < LINUX_SCAN_DIRS.length; d++) {
                    String dir = LINUX_SCAN_DIRS[d];
                    String[] entries = view.list(dir);
                    if (entries == null || entries.length == 0) {
                        continue;
                    }
                    List<String> candidates = findInitrdCandidates(dir, entries, kernelSuffix);
                    for (int c = 0; c < candidates.size(); c++) {
                        FileReadOutcome outcome = readBootFile(view, candidates.get(c), ramLimit);
                        if (outcome.data != null && outcome.data.length > 0) {
                            initrdBytes = outcome.data;
                            break initrdSearch;
                        }
                    }
                }
            }

            // Resolve kernel cmdline: /boot/cmdline.txt -> EEPROM tail/data -> grub/extlinux config -> Alpine auto.
            String cmdline = null;
            for (int i = 0; i < searchFs.size(); i++) {
                FileReadOutcome cmdOutcome = readBootFile(searchFs.get(i), "/boot/cmdline.txt", MAX_CMDLINE_LEN);
                if (cmdOutcome.data != null && cmdOutcome.data.length > 0) {
                    String text = new String(cmdOutcome.data, StandardCharsets.UTF_8).trim();
                    if (!text.isEmpty()) {
                        cmdline = text;
                        break;
                    }
                }
            }
            if (cmdline == null && eepromCmdline != null && !eepromCmdline.isEmpty()) {
                cmdline = eepromCmdline;
            }
            if (cmdline == null && eepromDataCmdline != null && !eepromDataCmdline.isEmpty()) {
                cmdline = eepromDataCmdline;
            }
            boolean hasVirtioStorage = !openedBackends.isEmpty() || !openedScsiTargets.isEmpty();
            if (cmdline == null && bootCfg != null && bootCfg.cmdline != null && !bootCfg.cmdline.isEmpty()) {
                cmdline = adaptBootloaderCmdline(bootCfg.cmdline, hasVirtioStorage);
            }
            if (cmdline == null && bootFs != null && hasVirtioStorage && bootFs.exists("/.alpine-release")) {
                cmdline = ALPINE_DEFAULT_BOOTARGS;
            }

            ownershipTransferred = true;
            return LinuxScanResult.direct(
                kernelBytes,
                initrdBytes,
                cmdline,
                openedBackends,
                openedMetas,
                openedScsiTargets,
                activeNetPolicy,
                plan.screenT4,
                plan.soundCardPresent,
                plan.soundCardEnv,
                plan.audioHostLocation);
        } finally {
            if (!ownershipTransferred) {
                closeBackendsQuietly(openedBackends);
                closeInitialScsiTargetsQuietly(openedScsiTargets);
            }
            for (int i = 0; i < tempIsoFsList.size(); i++) {
                try {
                    tempIsoFsList.get(i)
                        .close();
                } catch (Throwable ignored) {}
            }
        }
    }

    private void enumerateVmBlockDrives(List<OpticalDriveSpec> opticalDrives, List<DiskDriveSpec> diskDrives,
        List<BootFsView> fsViews, String tmpAddr, List<UnmanagedDriveSpec> unmanagedDrives,
        List<UefiFirmware.DriveDescriptor> outDrives, List<VirtioBlockDevice.BlockBackend> outBackends,
        List<VmSnapshotStore.BlockSlotMeta> outMetas, List<InitialScsiTarget> outScsiTargets) {
        Set<String> seenFiles = new HashSet<String>();
        Set<String> claimedOpticalFsAddrs = new HashSet<String>();
        Set<String> seenStandaloneIsoPaths = new HashSet<String>();

        // 1. Optical Drives & Optical Disc Burners -> VirtIO-SCSI targets 0..7 (/dev/sr0..sr7).
        // Always registered for every attached optical_drive / optical_burner even when empty,
        // and non-empty optical ISOs are placed FIRST in UEFI drive enumeration for El Torito boot!
        int nextOpticalTarget = VirtioScsiDevice.OPTICAL_TARGET_START;
        if (opticalDrives != null) {
            for (int i = 0; i < opticalDrives.size(); i++) {
                OpticalDriveSpec spec = opticalDrives.get(i);
                if (spec.mountedFsAddr != null && !spec.mountedFsAddr.isEmpty()) {
                    claimedOpticalFsAddrs.add(spec.mountedFsAddr);
                }
            }
            for (int i = 0; i < opticalDrives.size() && nextOpticalTarget <= VirtioScsiDevice.OPTICAL_TARGET_END; i++) {
                OpticalDriveSpec spec = opticalDrives.get(i);
                int target = nextOpticalTarget++;
                String prodId = spec.isBurner ? "Optical Burner  " : "Optical CD-ROM  ";
                VirtioBlockDevice.BlockBackend backend = null;
                String isoPathKey = null;
                long isoLen = 0L;
                long isoMtime = 0L;
                String mediaLabel = null;
                VmSnapshotStore.BackingKind backingKind = VmSnapshotStore.BackingKind.EMPTY;
                boolean readOnly = !spec.isBurner;
                if (spec.hasDisc) {
                    try {
                        backend = createOpticalBackendFromSpec(spec);
                        if (backend != null) {
                            File backingFile = (backend instanceof OpticalScsiMediaBackend)
                                ? ((OpticalScsiMediaBackend) backend).getActiveBackingFile()
                                : spec.isoFile;
                            if (backingFile != null) {
                                isoPathKey = canonicalOrAbsPath(backingFile);
                                if (backingFile.isFile()) {
                                    isoLen = backingFile.length();
                                    isoMtime = backingFile.lastModified();
                                    seenStandaloneIsoPaths.add(isoPathKey);
                                }
                            }
                            mediaLabel = (spec.discLabel != null && !spec.discLabel.isEmpty()) ? spec.discLabel
                                : (spec.isoFile != null ? spec.isoFile.getName() : null);
                            backingKind = (spec.isBurner && backend instanceof OpticalScsiMediaBackend)
                                ? VmSnapshotStore.BackingKind.OPTICAL_BURNER
                                : VmSnapshotStore.BackingKind.CDROM_ISO;
                            readOnly = backend.isReadOnly();
                        }
                    } catch (IOException ignored) {
                        backend = null;
                    }
                }
                InitialScsiTarget initTarget = new InitialScsiTarget(
                    target,
                    VirtioScsiDevice.TargetKind.OPTICAL,
                    backend,
                    spec.driveAddr,
                    spec.isBurner,
                    spec.mountedFsAddr,
                    isoPathKey,
                    isoLen,
                    isoMtime,
                    mediaLabel,
                    prodId,
                    backingKind,
                    readOnly);
                initTarget.opticalMediaIdentity = spec.mediaIdentity;
                outScsiTargets.add(initTarget);
                if (backend != null && backend.getSizeBytes() >= VirtioBlockDevice.SECTOR_SIZE) {
                    outDrives.add(UefiFirmware.DriveDescriptor.scsi(target, backend, true, false, mediaLabel));
                }
            }
        }

        // 2. Standalone mounted Iso9660FileSystem components (not already owned by an optical drive/burner).
        for (int i = 0; i < fsViews.size() && nextOpticalTarget <= VirtioScsiDevice.OPTICAL_TARGET_END; i++) {
            BootFsView view = fsViews.get(i);
            if (view.fsAddr != null && claimedOpticalFsAddrs.contains(view.fsAddr)) {
                continue;
            }
            File isoFile = unwrapIsoFile(view.directFs);
            if (isoFile != null && isoFile.isFile() && isoFile.length() >= VirtioBlockDevice.SECTOR_SIZE) {
                String key = canonicalOrAbsPath(isoFile);
                if (seenStandaloneIsoPaths.add(key)) {
                    try {
                        VirtioBlockDevice.BlockBackend backend = new VirtioBlockDevice.FileBlockBackend(isoFile, true);
                        int target = nextOpticalTarget++;
                        outScsiTargets.add(
                            new InitialScsiTarget(
                                target,
                                VirtioScsiDevice.TargetKind.OPTICAL,
                                backend,
                                null,
                                false,
                                view.fsAddr,
                                key,
                                isoFile.length(),
                                isoFile.lastModified(),
                                isoFile.getName(),
                                "Optical CD-ROM  ",
                                VmSnapshotStore.BackingKind.CDROM_ISO,
                                true));
                        outDrives
                            .add(UefiFirmware.DriveDescriptor.scsi(target, backend, true, false, isoFile.getName()));
                    } catch (IOException ignored) {}
                }
            }
        }

        // 3. Boot HDDs -> VirtIO-Blk slots 0..7 (/dev/vdX), preserving existing /dev/vda names!
        // (a) Explicit legacy raw disk images (virtio-disk.img, disk.img, rootfs.img), then
        // (b) Auto-provisioned crash-safe sparse virtual HDDs (.svhd) for ALL writable host-backed OC HDDs >= 1 MiB
        // (both vanilla OC T1/T2/T3 HDDs and ItemLargeHdd 128 MB..4 GB), excluding tmpfs, read-only media, & floppies.
        Set<Integer> attachedFsIndices = new HashSet<Integer>();
        for (int i = 0; i < fsViews.size() && outBackends.size() < MAX_VIRTIO_BLK_DEVICES; i++) {
            BootFsView view = fsViews.get(i);
            if (view.fsAddr != null && TileEntityDataDownloader.isTargetUuidDownloading(view.fsAddr)) {
                continue;
            }
            if (unwrapIsoFile(view.directFs) != null) {
                continue;
            }
            boolean isTmpFs = (tmpAddr != null && tmpAddr.equals(view.fsAddr)) || isVolatileMemoryFs(view.directFs);
            boolean readOnlyFs = safeIsReadOnly(view.directFs);
            File hostDir = tryGetHostDirectory(view.directFs, false);
            boolean attachedFromFs = false;

            if (hostDir != null && hostDir.isDirectory()) {
                for (int r = 0; r < LINUX_ROOTFS_PATHS.length && outBackends.size() < MAX_VIRTIO_BLK_DEVICES; r++) {
                    String rel = LINUX_ROOTFS_PATHS[r].startsWith("/") ? LINUX_ROOTFS_PATHS[r].substring(1)
                        : LINUX_ROOTFS_PATHS[r];
                    File imgFile = new File(hostDir, rel);
                    if (imgFile.isFile() && imgFile.length() >= VirtioBlockDevice.SECTOR_SIZE) {
                        String key = canonicalOrAbsPath(imgFile);
                        if (seenFiles.add(key)) {
                            try {
                                VirtioBlockDevice.BlockBackend backend = new VirtioBlockDevice.FileBlockBackend(
                                    imgFile,
                                    readOnlyFs);
                                int slot = outBackends.size();
                                outBackends.add(backend);
                                outMetas.add(
                                    new VmSnapshotStore.BlockSlotMeta(
                                        slot,
                                        VmSnapshotStore.BackingKind.HDD_RAW,
                                        key,
                                        view.fsAddr,
                                        imgFile.getName(),
                                        backend.getSizeBytes(),
                                        readOnlyFs));
                                outDrives
                                    .add(new UefiFirmware.DriveDescriptor(slot, backend, false, imgFile.getName()));
                                attachedFromFs = true;
                                attachedFsIndices.add(Integer.valueOf(i));
                                break;
                            } catch (IOException ignored) {}
                        }
                    }
                }
            }
            if (!attachedFromFs && !isTmpFs) {
                for (int r = 0; r < LINUX_ROOTFS_PATHS.length && outBackends.size() < MAX_VIRTIO_BLK_DEVICES; r++) {
                    FileReadOutcome outcome = readBootFile(view, LINUX_ROOTFS_PATHS[r], MAX_MEMORY_ROOTFS_BYTES);
                    if (outcome.data != null && outcome.data.length >= VirtioBlockDevice.SECTOR_SIZE) {
                        VirtioBlockDevice.BlockBackend backend = new VirtioBlockDevice.MemoryBlockBackend(
                            outcome.data,
                            readOnlyFs);
                        int slot = outBackends.size();
                        outBackends.add(backend);
                        VmSnapshotStore.BlockSlotMeta memMeta = new VmSnapshotStore.BlockSlotMeta(
                            slot,
                            VmSnapshotStore.BackingKind.MEMORY_IMG,
                            null,
                            view.fsAddr,
                            LINUX_ROOTFS_PATHS[r],
                            backend.getSizeBytes(),
                            readOnlyFs);
                        memMeta.hasInlineImage = true;
                        outMetas.add(memMeta);
                        outDrives.add(new UefiFirmware.DriveDescriptor(slot, backend, false, LINUX_ROOTFS_PATHS[r]));
                        attachedFromFs = true;
                        attachedFsIndices.add(Integer.valueOf(i));
                        break;
                    }
                }
            }

            if (!attachedFromFs && !isTmpFs && view.directFs != null && hostDir != null) {
                long capacity = view.effectiveCapacityBytes;
                if (capacity >= MIN_AUTO_HDD_BYTES && capacity <= SparseDiskBlockBackend.MAX_CAPACITY_BYTES) {
                    long sectorAlignedBytes = (capacity / VirtioBlockDevice.SECTOR_SIZE)
                        * VirtioBlockDevice.SECTOR_SIZE;
                    File svhdFile = resolveSparseHddFile(hostDir, view.fsAddr);
                    boolean canOpenSparse = svhdFile != null && sectorAlignedBytes >= VirtioBlockDevice.SECTOR_SIZE
                        && (!readOnlyFs || (svhdFile.isFile() && svhdFile.length() > 0L));
                    if (canOpenSparse) {
                        String key = canonicalOrAbsPath(svhdFile);
                        if (seenFiles.add(key)) {
                            try {
                                SparseDiskBlockBackend sparseBackend = new SparseDiskBlockBackend(
                                    svhdFile,
                                    sectorAlignedBytes,
                                    readOnlyFs);
                                if (!readOnlyFs) {
                                    autoHealGptOnOpen(sparseBackend, svhdFile, view.fsAddr);
                                }
                                VirtioBlockDevice.BlockBackend backend = sparseBackend;
                                int slot = outBackends.size();
                                String defaultPrefix = view.isRaid ? "OC-RAID" : "OC-HDD";
                                String label = formatHddDriveLabel(view.fsAddr, view.label, defaultPrefix);
                                outBackends.add(backend);
                                outMetas.add(
                                    new VmSnapshotStore.BlockSlotMeta(
                                        slot,
                                        VmSnapshotStore.BackingKind.HDD_SVHD,
                                        key,
                                        view.fsAddr,
                                        label,
                                        backend.getSizeBytes(),
                                        readOnlyFs));
                                outDrives.add(new UefiFirmware.DriveDescriptor(slot, backend, false, label));
                                attachedFsIndices.add(Integer.valueOf(i));
                            } catch (IOException e) {
                                OcRiscVMod.LOG.warn(
                                    "Failed to attach sparse virtual HDD {} for filesystem {}: {}",
                                    svhdFile,
                                    view.fsAddr,
                                    e.getMessage());
                            }
                        }
                    }
                }
            }
        }

        // 4. Unmanaged OpenComputers raw block drives ("drive" components, e.g. wrenched HDDs) -> VirtIO-Blk.
        if (unmanagedDrives != null) {
            for (int i = 0; i < unmanagedDrives.size() && outBackends.size() < MAX_VIRTIO_BLK_DEVICES; i++) {
                UnmanagedDriveSpec spec = unmanagedDrives.get(i);
                int slot = outBackends.size();
                outBackends.add(spec.backend);
                String savePathKey = null;
                if (spec.backend instanceof UnmanagedOcDriveBackend) {
                    File sp = ((UnmanagedOcDriveBackend) spec.backend).getSavePath();
                    if (sp != null) {
                        savePathKey = canonicalOrAbsPath(sp);
                    }
                }
                outMetas.add(
                    new VmSnapshotStore.BlockSlotMeta(
                        slot,
                        VmSnapshotStore.BackingKind.UNMANAGED_DRIVE,
                        savePathKey,
                        spec.componentAddr,
                        spec.label,
                        spec.backend.getSizeBytes(),
                        spec.backend.isReadOnly()));
                outDrives.add(new UefiFirmware.DriveDescriptor(slot, spec.backend, false, spec.label));
            }
        }

        // 5. OpenComputers Floppy Disk Drives ("disk_drive", even when empty!) & standalone floppy
        // filesystems -> VirtIO-SCSI targets 8..15 (removable TYPE_DISK, 512B sectors, /dev/sdX).
        // Marked floppy=true in UEFI DriveDescriptor so floppies NEVER hijack UEFI boot.
        Map<String, Integer> fsIndexByAddr = new HashMap<String, Integer>();
        for (int i = 0; i < fsViews.size(); i++) {
            String addr = fsViews.get(i).fsAddr;
            if (addr != null && !addr.isEmpty()) {
                fsIndexByAddr.put(addr, Integer.valueOf(i));
            }
        }
        int nextFloppyTarget = VirtioScsiDevice.FLOPPY_TARGET_START;
        Set<String> seenFloppies = new HashSet<String>();

        if (diskDrives != null) {
            for (int i = 0; i < diskDrives.size() && nextFloppyTarget <= VirtioScsiDevice.FLOPPY_TARGET_END; i++) {
                DiskDriveSpec dd = diskDrives.get(i);
                int target = nextFloppyTarget++;
                OcFloppyBlockBackend backend = null;
                String attachedFsAddr = null;
                String volLabel = null;
                boolean ro = false;
                if (dd.mediaFsAddr != null && !dd.mediaFsAddr.isEmpty()
                    && !claimedOpticalFsAddrs.contains(dd.mediaFsAddr)) {
                    Integer idx = fsIndexByAddr.get(dd.mediaFsAddr);
                    if (idx != null && !attachedFsIndices.contains(idx)) {
                        BootFsView view = fsViews.get(idx.intValue());
                        if (isEligibleOcFloppy(view, tmpAddr)) {
                            boolean readOnlyFs = safeIsReadOnly(view.directFs);
                            String vLabel = (view.label != null && !view.label.trim()
                                .isEmpty()) ? view.label : "OC FLOPPY";
                            try {
                                backend = new OcFloppyBlockBackend(view.directFs, vLabel, readOnlyFs);
                                attachedFsAddr = view.fsAddr;
                                volLabel = vLabel;
                                ro = readOnlyFs;
                                attachedFsIndices.add(idx);
                                seenFloppies.add(view.fsAddr);
                                String uefiLabel = formatHddDriveLabel(view.fsAddr, view.label, "OC-Floppy");
                                outDrives
                                    .add(UefiFirmware.DriveDescriptor.scsi(target, backend, false, true, uefiLabel));
                            } catch (IOException e) {
                                OcRiscVMod.LOG.warn(
                                    "Failed to synthesize virtual FAT16 floppy for disk_drive {} ({}): {}",
                                    dd.driveAddr,
                                    view.fsAddr,
                                    e.getMessage());
                            }
                        }
                    }
                }
                outScsiTargets.add(
                    new InitialScsiTarget(
                        target,
                        VirtioScsiDevice.TargetKind.FLOPPY,
                        backend,
                        dd.driveAddr,
                        false,
                        attachedFsAddr,
                        null,
                        0L,
                        0L,
                        volLabel,
                        "OC Floppy Drive ",
                        backend != null ? VmSnapshotStore.BackingKind.FLOPPY : VmSnapshotStore.BackingKind.EMPTY,
                        ro));
            }
        }

        for (int i = 0; i < fsViews.size() && nextFloppyTarget <= VirtioScsiDevice.FLOPPY_TARGET_END; i++) {
            if (attachedFsIndices.contains(Integer.valueOf(i))) {
                continue;
            }
            BootFsView view = fsViews.get(i);
            if (view.fsAddr != null && claimedOpticalFsAddrs.contains(view.fsAddr)) {
                continue;
            }
            if (!isEligibleOcFloppy(view, tmpAddr)) {
                continue;
            }
            String dedupKey = (view.fsAddr != null && !view.fsAddr.isEmpty()) ? view.fsAddr
                : ("fs@" + System.identityHashCode(view.directFs));
            if (!seenFloppies.add(dedupKey)) {
                continue;
            }
            boolean readOnlyFs = safeIsReadOnly(view.directFs);
            try {
                String label = formatHddDriveLabel(view.fsAddr, view.label, "OC-Floppy");
                String volLabel = (view.label != null && !view.label.trim()
                    .isEmpty()) ? view.label : "OC FLOPPY";
                OcFloppyBlockBackend backend = new OcFloppyBlockBackend(view.directFs, volLabel, readOnlyFs);
                int target = nextFloppyTarget++;
                outScsiTargets.add(
                    new InitialScsiTarget(
                        target,
                        VirtioScsiDevice.TargetKind.FLOPPY,
                        backend,
                        null,
                        false,
                        view.fsAddr,
                        null,
                        0L,
                        0L,
                        volLabel,
                        "OC Floppy Drive ",
                        VmSnapshotStore.BackingKind.FLOPPY,
                        readOnlyFs));
                outDrives.add(UefiFirmware.DriveDescriptor.scsi(target, backend, false, true, label));
            } catch (IOException e) {
                OcRiscVMod.LOG.warn(
                    "Failed to synthesize virtual FAT16 floppy for filesystem {}: {}",
                    view.fsAddr,
                    e.getMessage());
            }
        }
    }

    private static boolean isEligibleOcFloppy(BootFsView view, String tmpAddr) {
        if (view == null || view.directFs == null || view.isRaid || unwrapIsoFile(view.directFs) != null) {
            return false;
        }
        boolean isTmpFs = (tmpAddr != null && tmpAddr.equals(view.fsAddr)) || isVolatileMemoryFs(view.directFs);
        if (isTmpFs) {
            return false;
        }
        boolean readOnlyFs = safeIsReadOnly(view.directFs);
        long capacity = view.effectiveCapacityBytes;
        if (readOnlyFs && capacity >= MIN_AUTO_HDD_BYTES) {
            File hostDir = tryGetHostDirectory(view.directFs, false);
            if (hostDir != null) {
                File svhd = resolveSparseHddFile(hostDir, view.fsAddr);
                if (svhd != null && svhd.isFile() && svhd.length() > 0L) {
                    return false;
                }
                if (hostDir.isDirectory()) {
                    for (int r = 0; r < LINUX_ROOTFS_PATHS.length; r++) {
                        String rel = LINUX_ROOTFS_PATHS[r].startsWith("/") ? LINUX_ROOTFS_PATHS[r].substring(1)
                            : LINUX_ROOTFS_PATHS[r];
                        File img = new File(hostDir, rel);
                        if (img.isFile() && img.length() >= VirtioBlockDevice.SECTOR_SIZE) {
                            return false;
                        }
                    }
                }
            }
        }
        return readOnlyFs ? (capacity <= 0L || capacity <= OcFloppyBlockBackend.MAX_SOURCE_BYTES)
            : (capacity > 0L && capacity < MIN_AUTO_HDD_BYTES);
    }

    private static File unwrapIsoFile(li.cil.oc.api.fs.FileSystem fs) {
        li.cil.oc.api.fs.FileSystem cur = fs;
        for (int depth = 0; depth < 8 && cur != null; depth++) {
            if (cur instanceof Iso9660FileSystem) {
                return ((Iso9660FileSystem) cur).getIsoFile();
            }
            cur = unwrapDelegateFileSystem(cur);
        }
        return null;
    }

    static File tryGetHostDirectory(li.cil.oc.api.fs.FileSystem fs, boolean requireExists) {
        li.cil.oc.api.fs.FileSystem cur = fs;
        for (int depth = 0; depth < 8 && cur != null; depth++) {
            // GTNH OC BufferedFileSystem exposes its host save directory via fileRoot() (while root() is a
            // VirtualDirectory); ReadWriteFileSystem / FileInputStreamFileSystem expose it via root().
            File candidate = invokeFileGetter(cur, "fileRoot");
            if (candidate == null) {
                candidate = invokeFileGetter(cur, "root");
            }
            if (candidate != null) {
                if (!requireExists || candidate.isDirectory()) {
                    return candidate;
                }
                return null;
            }
            cur = unwrapDelegateFileSystem(cur);
        }
        return null;
    }

    private static File invokeFileGetter(Object target, String methodName) {
        try {
            Method m = target.getClass()
                .getMethod(methodName);
            Object res = m.invoke(target);
            if (res instanceof File) {
                return (File) res;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static li.cil.oc.api.fs.FileSystem unwrapDelegateFileSystem(li.cil.oc.api.fs.FileSystem fs) {
        if (fs instanceof ReadOnlyFileSystem) {
            return ((ReadOnlyFileSystem) fs).getDelegate();
        }
        try {
            Method m = fs.getClass()
                .getMethod("fileSystem");
            Object res = m.invoke(fs);
            if (res instanceof li.cil.oc.api.fs.FileSystem && res != fs) {
                return (li.cil.oc.api.fs.FileSystem) res;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    static boolean isVolatileMemoryFs(li.cil.oc.api.fs.FileSystem fs) {
        li.cil.oc.api.fs.FileSystem cur = fs;
        for (int depth = 0; depth < 8 && cur != null; depth++) {
            Class<?> cls = cur.getClass();
            while (cls != null && cls != Object.class) {
                String name = cls.getName();
                if (name.endsWith(".RamFileSystem") || name.endsWith("$RamFileSystem")
                    || name.endsWith(".MemoryFileSystem")
                    || name.endsWith("$MemoryFileSystem")) {
                    return true;
                }
                Class<?>[] ifaces = cls.getInterfaces();
                for (int i = 0; i < ifaces.length; i++) {
                    String iname = ifaces[i].getName();
                    if ("li.cil.oc.server.fs.Volatile".equals(iname)) {
                        return true;
                    }
                }
                cls = cls.getSuperclass();
            }
            cur = unwrapDelegateFileSystem(cur);
        }
        return false;
    }

    private static boolean safeIsReadOnly(li.cil.oc.api.fs.FileSystem fs) {
        if (fs == null) {
            return false;
        }
        try {
            return fs.isReadOnly();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static long safeSpaceTotal(li.cil.oc.api.fs.FileSystem fs) {
        if (fs == null) {
            return -1L;
        }
        try {
            return fs.spaceTotal();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    /**
     * Resolves the persistent {@code .svhd} sparse virtual disk path for a host-backed OC HDD
     * ({@code <worldSave>/ocriscv/disks/<uuid>.svhd}) derived from the parent of OC's
     * {@code opencomputers/<uuid>} save directory so it remains portable across computers without
     * polluting OC's Lua filesystem listing or capacity accounting.
     */
    static File resolveSparseHddFile(File hostSaveDir, String fsAddr) {
        if (hostSaveDir == null) {
            return null;
        }
        String rawId = (fsAddr != null && !fsAddr.trim()
            .isEmpty()) ? fsAddr.trim() : hostSaveDir.getName();
        String safeId = sanitizeDiskIdentifier(rawId);
        if (safeId.isEmpty()) {
            return null;
        }
        File parent = hostSaveDir.getParentFile();
        if (parent == null) {
            return null;
        }
        File baseDir;
        if ("opencomputers".equalsIgnoreCase(parent.getName()) && parent.getParentFile() != null) {
            baseDir = parent.getParentFile();
        } else {
            baseDir = parent;
        }
        return new File(new File(new File(baseDir, "ocriscv"), "disks"), safeId + ".svhd");
    }

    private static String sanitizeDiskIdentifier(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '-' || c == '_') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private String tryGetComponentLabel(String compAddr) {
        Component comp = findVisibleComponent(compAddr);
        if (comp != null && comp.host() != null) {
            try {
                Method m = comp.host()
                    .getClass()
                    .getMethod("label");
                Object lblObj = m.invoke(comp.host());
                if (lblObj instanceof li.cil.oc.api.fs.Label) {
                    String s = ((li.cil.oc.api.fs.Label) lblObj).getLabel();
                    if (s != null && !s.trim()
                        .isEmpty()) {
                        return s.trim();
                    }
                } else if (lblObj instanceof String && !((String) lblObj).trim()
                    .isEmpty()) {
                        return ((String) lblObj).trim();
                    }
            } catch (Throwable ignored) {}
        }
        if (compAddr != null) {
            try {
                Object[] res = machine.invoke(compAddr, "getLabel", new Object[0]);
                if (res != null && res.length > 0 && res[0] instanceof String) {
                    String s = ((String) res[0]).trim();
                    if (!s.isEmpty()) {
                        return s;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static String formatHddDriveLabel(String addr, String ocLabel, String defaultPrefix) {
        String shortId = "";
        if (addr != null && !addr.isEmpty()) {
            shortId = addr.length() > 8 ? addr.substring(0, 8) : addr;
        }
        if (ocLabel != null && !ocLabel.isEmpty()) {
            return shortId.isEmpty() ? ocLabel : (ocLabel + " (" + shortId + ")");
        }
        return shortId.isEmpty() ? defaultPrefix : (defaultPrefix + "-" + shortId);
    }

    private static VirtioBlockDevice.BlockBackend tryCreateUnmanagedDriveBackend(Object driveHost) {
        if (driveHost == null) {
            return null;
        }
        byte[] data = null;
        try {
            Method dataMethod = driveHost.getClass()
                .getMethod("data");
            Object raw = dataMethod.invoke(driveHost);
            if (raw instanceof byte[]) {
                data = (byte[]) raw;
            }
        } catch (Throwable ignored) {}
        if (data == null || data.length < VirtioBlockDevice.SECTOR_SIZE) {
            return null;
        }

        int rawCapacity = data.length;
        try {
            Method capMethod = driveHost.getClass()
                .getMethod("capacity");
            Object rawCap = capMethod.invoke(driveHost);
            if (rawCap instanceof Number) {
                int c = ((Number) rawCap).intValue();
                if (c > 0 && c < rawCapacity) {
                    rawCapacity = c;
                }
            }
        } catch (Throwable ignored) {}

        int usableBytes = (rawCapacity / VirtioBlockDevice.SECTOR_SIZE) * VirtioBlockDevice.SECTOR_SIZE;
        if (usableBytes < VirtioBlockDevice.SECTOR_SIZE) {
            return null;
        }

        boolean readOnly = false;
        try {
            Method lockedMethod = driveHost.getClass()
                .getMethod("isLocked");
            Object rawLocked = lockedMethod.invoke(driveHost);
            if (rawLocked instanceof Boolean) {
                readOnly = ((Boolean) rawLocked).booleanValue();
            }
        } catch (Throwable ignored) {}

        File savePath = null;
        try {
            Method savePathMethod = driveHost.getClass()
                .getMethod("savePath");
            Object rawPath = savePathMethod.invoke(driveHost);
            if (rawPath instanceof File) {
                savePath = (File) rawPath;
            }
        } catch (Throwable ignored) {}

        return new UnmanagedOcDriveBackend(driveHost, data, usableBytes, readOnly, savePath);
    }

    private static String canonicalOrAbsPath(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException ignored) {
            return file.getAbsolutePath();
        }
    }

    private List<OpticalDriveSpec> collectOpticalDrivesOnServerThread() {
        List<OpticalDriveSpec> drives = new ArrayList<OpticalDriveSpec>();
        Set<String> seenAddrs = new HashSet<String>();
        // Enumerate Optical Disc Burners BEFORE read-only Optical Drives so a connected burner
        // always receives SCSI Target 0 (/dev/sr0) while read-only drives follow (/dev/sr1..).
        collectOpticalDrivesForType(drives, seenAddrs, "optical_burner", true);
        collectOpticalDrivesForType(drives, seenAddrs, "optical_drive", false);
        return drives;
    }

    private void collectOpticalDrivesForType(List<OpticalDriveSpec> out, Set<String> seenAddrs, String componentType,
        boolean isBurner) {
        List<String> addrs = findComponentsOfType(componentType);
        for (int i = 0; i < addrs.size() && out.size() < 8; i++) {
            String addr = addrs.get(i);
            if (addr == null || !seenAddrs.add(addr)) {
                continue;
            }
            Component comp = findVisibleComponent(addr);
            if (comp == null || comp.host() == null) {
                continue;
            }
            out.add(buildOpticalDriveSpecOnServerThread(addr, isBurner, comp.host()));
        }
    }

    private OpticalDriveSpec buildOpticalDriveSpecOnServerThread(String addr, boolean isBurner, Object host) {
        String mountedFsAddr = resolveOpticalHostFsAddr(host);
        if (host instanceof TileEntityOpticalDrive) {
            TileEntityOpticalDrive drive = (TileEntityOpticalDrive) host;
            ItemStack disc = drive.getStackInSlot(0);
            File isoFile = drive.getInsertedIsoFile();
            if (disc == null) {
                // Stub/mock TileEntityOpticalDrive fallback (getStackInSlot(0)==null, getInsertedIsoFile() overridden).
                if (isoFile != null && isoFile.isFile() && isoFile.length() >= VirtioBlockDevice.SECTOR_SIZE) {
                    String pathKey = canonicalOrAbsPath(isoFile);
                    String id = "stub:" + pathKey + ":" + isoFile.length() + ":" + isoFile.lastModified();
                    return new OpticalDriveSpec(
                        addr,
                        false,
                        false,
                        true,
                        true,
                        DiscMediaType.CDROM,
                        null,
                        isoFile.length(),
                        false,
                        true,
                        null,
                        isoFile,
                        null,
                        isoFile.getName(),
                        mountedFsAddr,
                        0.0D,
                        id);
                }
                return OpticalDriveSpec.empty(addr, false, false, mountedFsAddr, 0.0D);
            }
            if (!ItemOpticalDisc.isDisc(disc) || ItemOpticalDisc.getDistroId(disc) != null) {
                return OpticalDriveSpec.empty(addr, false, false, mountedFsAddr, 0.0D);
            }
            if (isoFile != null && isoFile.isFile() && isoFile.length() >= VirtioBlockDevice.SECTOR_SIZE) {
                DiscMediaType mt = ItemOpticalDisc.getMediaType(disc);
                String uuid = ItemOpticalDisc.getUuid(disc);
                String srvIso = ItemOpticalDisc.getIsoName(disc);
                boolean burned = ItemOpticalDisc.hasBurnedIso(disc);
                long extGen = drive.getExternalChangeGen();
                String pathKey = canonicalOrAbsPath(isoFile);
                String id = "drive:" + (uuid != null ? uuid : "")
                    + ":"
                    + mt.name()
                    + ":"
                    + (srvIso != null ? srvIso : "")
                    + ":"
                    + burned
                    + ":"
                    + pathKey
                    + ":"
                    + isoFile.length()
                    + ":"
                    + isoFile.lastModified()
                    + ":"
                    + extGen;
                return new OpticalDriveSpec(
                    addr,
                    false,
                    false,
                    true,
                    false,
                    mt,
                    uuid,
                    ItemOpticalDisc.getCapacity(disc),
                    burned,
                    true,
                    srvIso,
                    isoFile,
                    null,
                    ItemOpticalDisc.getLabel(disc),
                    mountedFsAddr,
                    0.0D,
                    id);
            }
            // Blank recordable/rewritable optical disc in a read-only Optical Drive:
            // expose as strictly read-only blank media (so Linux sees a disc rather than empty tray).
            DiscMediaType blankMt = ItemOpticalDisc.getMediaType(disc);
            String blankSrvIso = ItemOpticalDisc.getIsoName(disc);
            boolean blankBurned = ItemOpticalDisc.hasBurnedIso(disc);
            long blankUsed = ItemOpticalDisc.getUsedBytes(disc);
            if (!blankMt.isAlwaysReadOnly() && !blankBurned
                && (blankSrvIso == null || blankSrvIso.isEmpty())
                && blankUsed == 0L) {
                String uuid = ItemOpticalDisc.getUuid(disc);
                long extGen = drive.getExternalChangeGen();
                String id = "drive-blank:" + (uuid != null ? uuid : "") + ":" + blankMt.name() + ":" + extGen;
                return new OpticalDriveSpec(
                    addr,
                    false,
                    false,
                    true,
                    false,
                    blankMt,
                    uuid,
                    ItemOpticalDisc.getCapacity(disc),
                    false,
                    true,
                    null,
                    null,
                    null,
                    ItemOpticalDisc.getLabel(disc),
                    mountedFsAddr,
                    0.0D,
                    id);
            }
            return OpticalDriveSpec.empty(addr, false, false, mountedFsAddr, 0.0D);
        }

        if (host instanceof TileEntityOpticalBurner) {
            TileEntityOpticalBurner burner = (TileEntityOpticalBurner) host;
            boolean guiBusy = burner.isBurning() && !burner.isScsiBurnActive();
            double availEnergy = burner.getAvailableEnergyForScsi();
            long extGen = burner.getExternalChangeGen();
            ItemStack disc = burner.getStackInSlot(0);
            if (disc == null) {
                // Stub/mock TileEntityOpticalBurner fallback (used by existing unit tests).
                File isoFile = guiBusy ? null : burner.getInsertedIsoFile();
                if (isoFile != null && isoFile.isFile() && isoFile.length() >= VirtioBlockDevice.SECTOR_SIZE) {
                    String pathKey = canonicalOrAbsPath(isoFile);
                    String id = "stub:" + pathKey + ":" + isoFile.length() + ":" + isoFile.lastModified();
                    return new OpticalDriveSpec(
                        addr,
                        true,
                        guiBusy,
                        true,
                        true,
                        DiscMediaType.CDROM,
                        null,
                        isoFile.length(),
                        false,
                        true,
                        null,
                        isoFile,
                        null,
                        isoFile.getName(),
                        mountedFsAddr,
                        availEnergy,
                        id);
                }
                return OpticalDriveSpec.empty(addr, true, guiBusy, mountedFsAddr, availEnergy);
            }
            if (!ItemOpticalDisc.isDisc(disc) || ItemOpticalDisc.getDistroId(disc) != null) {
                return OpticalDriveSpec.empty(addr, true, guiBusy, mountedFsAddr, availEnergy);
            }
            DiscMediaType mt = ItemOpticalDisc.getMediaType(disc);
            String srvIso = ItemOpticalDisc.getIsoName(disc);
            boolean burned = ItemOpticalDisc.hasBurnedIso(disc);
            boolean fin = ItemOpticalDisc.isFinalized(disc);
            long used = ItemOpticalDisc.getUsedBytes(disc);
            long cap = ItemOpticalDisc.getCapacity(disc);
            String label = ItemOpticalDisc.getLabel(disc);

            if (mt.isAlwaysReadOnly()) {
                File romIso = ItemOpticalDisc.resolveIsoFile(disc);
                if (romIso != null && romIso.isFile() && romIso.length() >= VirtioBlockDevice.SECTOR_SIZE) {
                    String uuid = ItemOpticalDisc.getUuid(disc);
                    String pathKey = canonicalOrAbsPath(romIso);
                    String id = "burner-rom:" + (uuid != null ? uuid : "")
                        + ":"
                        + mt.name()
                        + ":"
                        + (srvIso != null ? srvIso : "")
                        + ":"
                        + pathKey
                        + ":"
                        + romIso.length()
                        + ":"
                        + romIso.lastModified()
                        + ":"
                        + extGen;
                    return new OpticalDriveSpec(
                        addr,
                        true,
                        guiBusy,
                        true,
                        false,
                        mt,
                        uuid,
                        cap,
                        false,
                        true,
                        srvIso,
                        romIso,
                        null,
                        label,
                        mountedFsAddr,
                        availEnergy,
                        id);
                }
                return OpticalDriveSpec.empty(addr, true, guiBusy, mountedFsAddr, availEnergy);
            }

            // Recordable (-R) / Rewritable (-RW) disc in Optical Burner: ALWAYS expose as live SCSI media
            // (including blank discs!), with lazy burned_isos/<uuid>.iso allocation!
            if (!mt.isErasable() && !burned && (srvIso == null || srvIso.isEmpty()) && used > 0L) {
                // Non-erasable -R already contains OC archive files (not a raw ISO): do not expose as blank ISO.
                return OpticalDriveSpec.empty(addr, true, guiBusy, mountedFsAddr, availEnergy);
            }
            String uuid = ItemOpticalDisc.getOrCreateUuid(disc);
            File burnedTarget = ItemOpticalDisc.getBurnedIsoFileForUuid(uuid);
            File serverIsoFile = (srvIso != null && !srvIso.isEmpty()) ? ServerIsoRegistry.resolveIso(srvIso) : null;
            if (serverIsoFile != null && !serverIsoFile.isFile()) {
                serverIsoFile = null;
            }
            File resolvedIso = (serverIsoFile != null) ? serverIsoFile
                : ((burned && burnedTarget != null && burnedTarget.isFile()) ? burnedTarget : null);

            String id;
            if (serverIsoFile != null) {
                id = "burner-srviso:" + uuid
                    + ":"
                    + mt.name()
                    + ":"
                    + srvIso
                    + ":"
                    + serverIsoFile.length()
                    + ":"
                    + serverIsoFile.lastModified()
                    + ":"
                    + extGen;
            } else {
                id = "burner:" + uuid + ":" + mt.name() + ":" + extGen;
            }
            return new OpticalDriveSpec(
                addr,
                true,
                guiBusy,
                true,
                false,
                mt,
                uuid,
                cap,
                burned,
                fin,
                srvIso,
                resolvedIso,
                burnedTarget,
                label,
                mountedFsAddr,
                availEnergy,
                id);
        }

        return OpticalDriveSpec.empty(addr, isBurner, false, mountedFsAddr, 0.0D);
    }

    private VirtioBlockDevice.BlockBackend createOpticalBackendFromSpec(OpticalDriveSpec spec) throws IOException {
        if (spec == null || !spec.hasDisc) {
            return null;
        }
        if (spec.stubHost) {
            if (spec.isoFile == null || !spec.isoFile.isFile() || spec.isoFile.length() < VirtioBlockDevice.SECTOR_SIZE) {
                return null;
            }
            return new VirtioBlockDevice.FileBlockBackend(spec.isoFile, true);
        }
        if (!spec.isBurner) {
            if (spec.isoFile != null
                && (!spec.isoFile.isFile() || spec.isoFile.length() < VirtioBlockDevice.SECTOR_SIZE)) {
                return null;
            }
            return OpticalScsiMediaBackend
                .forReadOnlyDrive(spec.mediaType, spec.discUuid, spec.isoFile, spec.capacityBytes, true);
        }
        File serverIsoFile = (spec.serverIsoName != null && !spec.serverIsoName.isEmpty()) ? spec.isoFile : null;
        OpticalScsiMediaBackend opt = OpticalScsiMediaBackend.forBurnerDisc(
            spec.mediaType,
            spec.discUuid,
            spec.capacityBytes,
            serverIsoFile,
            spec.burnedIsoTargetFile,
            spec.hasBurnedIso,
            spec.finalized,
            true,
            spec.availableEnergy,
            spec.guiBusy);
        opt.setOnServerSyncNeeded(new Runnable() {

            @Override
            public void run() {
                scsiStorageSyncDirty = true;
            }
        });
        return opt;
    }

    private static String computeBurnerIdentityAfterCommit(TileEntityOpticalBurner burner,
        OpticalScsiMediaBackend opt) {
        if (burner == null || opt == null) {
            return null;
        }
        ItemStack disc = burner.getStackInSlot(0);
        if (disc == null || !ItemOpticalDisc.isDisc(disc)) {
            return null;
        }
        String uuid = ItemOpticalDisc.getUuid(disc);
        DiscMediaType mt = ItemOpticalDisc.getMediaType(disc);
        long extGen = burner.getExternalChangeGen();
        return "burner:" + (uuid != null ? uuid : "") + ":" + mt.name() + ":" + extGen;
    }

    private static String resolveOpticalHostFsAddr(Object host) {
        if (host instanceof TileEntityOpticalDrive) {
            Object[] res = ((TileEntityOpticalDrive) host).getFilesystemAddress(null, null);
            if (res != null && res.length > 0 && res[0] instanceof String) {
                return (String) res[0];
            }
            return null;
        }
        if (host instanceof TileEntityOpticalBurner) {
            try {
                Method m = host.getClass()
                    .getMethod("getFilesystemAddress", Context.class, li.cil.oc.api.machine.Arguments.class);
                Object resObj = m.invoke(host, null, null);
                if (resObj instanceof Object[]) {
                    Object[] res = (Object[]) resObj;
                    if (res.length > 0 && res[0] instanceof String) {
                        return (String) res[0];
                    }
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private List<DiskDriveSpec> collectDiskDrivesOnServerThread() {
        List<DiskDriveSpec> drives = new ArrayList<DiskDriveSpec>();
        List<String> addrs = findComponentsOfType("disk_drive");
        Set<String> seenAddrs = new HashSet<String>();
        for (int i = 0; i < addrs.size() && drives.size() < 8; i++) {
            String addr = addrs.get(i);
            if (addr == null || !seenAddrs.add(addr)) {
                continue;
            }
            String mediaAddr = resolveDiskDriveMediaAddress(addr);
            drives.add(new DiskDriveSpec(addr, mediaAddr));
        }
        return drives;
    }

    private String resolveDiskDriveMediaAddress(String driveAddr) {
        if (driveAddr == null) {
            return null;
        }
        Component comp = findVisibleComponent(driveAddr);
        if (comp != null && comp.host() != null) {
            Object host = comp.host();
            try {
                Method m = host.getClass()
                    .getMethod("filesystemNode");
                Object opt = m.invoke(host);
                if (opt != null) {
                    Method isDefined = opt.getClass()
                        .getMethod("isDefined");
                    if (Boolean.TRUE.equals(isDefined.invoke(opt))) {
                        Method get = opt.getClass()
                            .getMethod("get");
                        Object nodeObj = get.invoke(opt);
                        if (nodeObj instanceof Node) {
                            String fsAddr = ((Node) nodeObj).address();
                            if (fsAddr != null && !fsAddr.isEmpty()) {
                                return fsAddr;
                            }
                        }
                    }
                    return null;
                }
            } catch (Throwable ignored) {}
        }
        // Fallback for mock/custom disk_drive components exposing OC media() callback.
        try {
            Object[] res = machine.invoke(driveAddr, "media", new Object[0]);
            if (res != null && res.length > 0 && res[0] instanceof String) {
                String fsAddr = ((String) res[0]).trim();
                if (!fsAddr.isEmpty()) {
                    return fsAddr;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void tryEjectDiskDriveOnServerThread(String driveAddr) {
        if (driveAddr == null) {
            return;
        }
        try {
            machine.invoke(driveAddr, "eject", new Object[0]);
        } catch (Throwable ignored) {}
    }

    /**
     * Resolves the underlying {@link li.cil.oc.api.fs.FileSystem} for an attached OpenComputers
     * {@code filesystem} component so large Linux kernels and initramfs images (10-30+ MiB) can be
     * read directly in 64 KiB chunks without hitting OpenComputers' 2 KiB {@code maxReadBuffer}
     * cap or draining thousands of OC energy units via {@code hddReadCost} during boot.
     */
    private li.cil.oc.api.fs.FileSystem tryGetDirectFileSystem(String fsAddr) {
        Component comp = findVisibleComponent(fsAddr);
        if (comp == null || comp.host() == null) {
            return null;
        }
        Object host = comp.host();
        if (host instanceof li.cil.oc.api.fs.FileSystem) {
            return (li.cil.oc.api.fs.FileSystem) host;
        }
        try {
            Method m = host.getClass()
                .getMethod("fileSystem");
            Object res = m.invoke(host);
            if (res instanceof li.cil.oc.api.fs.FileSystem) {
                return (li.cil.oc.api.fs.FileSystem) res;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private BootConfigEntry findBootloaderConfig(BootFsView view) {
        for (int i = 0; i < LINUX_BOOT_CONFIG_PATHS.length; i++) {
            String cfgPath = LINUX_BOOT_CONFIG_PATHS[i];
            FileReadOutcome outcome = readBootFile(view, cfgPath, MAX_BOOT_CONFIG_LEN);
            if (outcome.data != null && outcome.data.length > 0) {
                String text = new String(outcome.data, StandardCharsets.UTF_8);
                BootConfigEntry parsed = parseBootloaderConfig(text, cfgPath);
                if (parsed != null && parsed.kernelPath != null) {
                    return parsed;
                }
            }
        }
        return null;
    }

    private FileReadOutcome readBootFile(BootFsView view, String path, int maxBytes) {
        if (view == null || path == null || path.isEmpty()) {
            return FileReadOutcome.MISSING;
        }
        if (view.directFs != null) {
            return readDirectFsFile(view.directFs, path, maxBytes);
        }
        return readOcFile(view.fsAddr, path, maxBytes);
    }

    private static FileReadOutcome readDirectFsFile(li.cil.oc.api.fs.FileSystem fs, String path, int maxBytes) {
        try {
            if (!fs.exists(path) || fs.isDirectory(path)) {
                return FileReadOutcome.MISSING;
            }
            long sz = fs.size(path);
            if (sz > (long) maxBytes) {
                return FileReadOutcome.tooLarge(sz);
            }
            int fd = fs.open(path, Mode.Read);
            Handle handle = fs.getHandle(fd);
            if (handle == null) {
                return FileReadOutcome.MISSING;
            }
            int initialCap = (sz > 0L && sz <= 1024L * 1024L) ? (int) sz : 65536;
            ByteArrayOutputStream out = new ByteArrayOutputStream(initialCap);
            byte[] buf = new byte[OC_READ_CHUNK_BYTES];
            try {
                int n;
                while ((n = handle.read(buf)) > 0) {
                    if (out.size() + n > maxBytes) {
                        return FileReadOutcome.tooLarge(Math.max(sz, (long) out.size() + n));
                    }
                    out.write(buf, 0, n);
                }
            } finally {
                try {
                    handle.close();
                } catch (Throwable ignored) {}
            }
            return FileReadOutcome.ok(out.toByteArray());
        } catch (Throwable ignored) {
            return FileReadOutcome.MISSING;
        }
    }

    private FileReadOutcome readOcFile(String fsAddr, String path, int maxBytes) {
        if (fsAddr == null) {
            return FileReadOutcome.MISSING;
        }
        try {
            Object[] existsRes = machine.invoke(fsAddr, "exists", new Object[] { path });
            if (existsRes == null || existsRes.length == 0 || !Boolean.TRUE.equals(existsRes[0])) {
                return FileReadOutcome.MISSING;
            }
            try {
                Object[] dirRes = machine.invoke(fsAddr, "isDirectory", new Object[] { path });
                if (dirRes != null && dirRes.length > 0 && Boolean.TRUE.equals(dirRes[0])) {
                    return FileReadOutcome.MISSING;
                }
            } catch (Throwable ignored) {}
            long knownSize = -1L;
            try {
                Object[] sizeRes = machine.invoke(fsAddr, "size", new Object[] { path });
                if (sizeRes != null && sizeRes.length > 0 && sizeRes[0] instanceof Number) {
                    knownSize = ((Number) sizeRes[0]).longValue();
                    if (knownSize > (long) maxBytes) {
                        return FileReadOutcome.tooLarge(knownSize);
                    }
                }
            } catch (Throwable ignored) {}
            Object[] openRes = machine.invoke(fsAddr, "open", new Object[] { path, "r" });
            if (openRes == null || openRes.length == 0 || openRes[0] == null) {
                return FileReadOutcome.MISSING;
            }
            Object handle = openRes[0];
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            try {
                while (true) {
                    Object[] readRes = machine
                        .invoke(fsAddr, "read", new Object[] { handle, Integer.valueOf(OC_READ_CHUNK_BYTES) });
                    if (readRes == null || readRes.length == 0 || readRes[0] == null) {
                        break;
                    }
                    byte[] chunk = toBytes(readRes[0]);
                    if (chunk == null || chunk.length == 0) {
                        break;
                    }
                    if (out.size() + chunk.length > maxBytes) {
                        return FileReadOutcome.tooLarge(Math.max(knownSize, (long) out.size() + chunk.length));
                    }
                    out.write(chunk, 0, chunk.length);
                }
            } finally {
                try {
                    machine.invoke(fsAddr, "close", new Object[] { handle });
                } catch (Throwable ignored) {}
            }
            return FileReadOutcome.ok(out.toByteArray());
        } catch (Throwable ignored) {
            return FileReadOutcome.MISSING;
        }
    }

    private String[] listOcDirectory(String fsAddr, String dirPath) {
        if (fsAddr == null) {
            return null;
        }
        try {
            Object[] res = machine.invoke(fsAddr, "list", new Object[] { dirPath });
            if (res == null || res.length == 0 || res[0] == null) {
                return null;
            }
            Object raw = res[0];
            if (raw instanceof String[]) {
                return (String[]) raw;
            }
            if (raw instanceof Object[]) {
                Object[] arr = (Object[]) raw;
                List<String> out = new ArrayList<String>(arr.length);
                for (int i = 0; i < arr.length; i++) {
                    if (arr[i] != null) {
                        out.add(String.valueOf(arr[i]));
                    }
                }
                return out.toArray(new String[out.size()]);
            }
            if (raw instanceof Collection<?>) {
                Collection<?> col = (Collection<?>) raw;
                List<String> out = new ArrayList<String>(col.size());
                for (Object item : col) {
                    if (item != null) {
                        out.add(String.valueOf(item));
                    }
                }
                return out.toArray(new String[out.size()]);
            }
            if (raw instanceof Map<?, ?>) {
                Map<?, ?> map = (Map<?, ?>) raw;
                List<String> out = new ArrayList<String>(map.size());
                for (Object val : map.values()) {
                    if (val != null) {
                        out.add(String.valueOf(val));
                    }
                }
                return out.toArray(new String[out.size()]);
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String formatOversizedKernelHint(String path, long fileSize, int ramLimit) {
        long fileMiB = Math.max(1L, (fileSize + (1024L * 1024L) - 1L) / (1024L * 1024L));
        long ramMiB = Math.max(1L, ramLimit / (1024L * 1024L));
        return String.format(
            Locale.ROOT,
            "Linux kernel %s (%d MiB) exceeds guest RAM (%d MiB); install more RAM",
            path,
            fileMiB,
            ramMiB);
    }

    /**
     * Parses a GRUB ({@code grub.cfg}) or Syslinux/Extlinux ({@code extlinux.conf}, {@code syslinux.cfg})
     * bootloader config file and returns the first kernel, optional initrd, and command-line entry.
     */
    static BootConfigEntry parseBootloaderConfig(String configText, String configPath) {
        if (configText == null || configText.isEmpty()) {
            return null;
        }
        String baseDir = parentDirOf(configPath);
        String kernelPath = null;
        String initrdPath = null;
        String cmdline = null;
        boolean inGrubEntry = false;
        boolean inExtlinuxEntry = false;

        String[] lines = configText.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = stripConfigComment(lines[i]).trim();
            if (line.isEmpty()) {
                continue;
            }
            if (inGrubEntry && line.startsWith("}")) {
                break;
            }
            List<String> tokens = splitShellTokens(line);
            if (tokens.isEmpty()) {
                continue;
            }
            String cmd = tokens.get(0)
                .toLowerCase(Locale.ROOT);

            // GRUB directives: linux / linuxefi / linux16 + initrd / initrdefi / initrd16
            if ("menuentry".equals(cmd)) {
                if (kernelPath != null) {
                    break;
                }
                continue;
            }
            if ("linux".equals(cmd) || "linuxefi".equals(cmd) || "linux16".equals(cmd) || "kernel".equals(cmd)) {
                if (kernelPath != null) {
                    break;
                }
                if (tokens.size() >= 2) {
                    kernelPath = resolveConfigPath(baseDir, tokens.get(1));
                    if (tokens.size() > 2) {
                        cmdline = joinTokens(tokens, 2);
                    }
                    if ("kernel".equals(cmd) || (configPath != null && configPath.toLowerCase(Locale.ROOT)
                        .endsWith(".conf"))) {
                        inExtlinuxEntry = true;
                    } else {
                        inGrubEntry = true;
                    }
                }
                continue;
            }
            if ("initrd".equals(cmd) || "initrdefi".equals(cmd) || "initrd16".equals(cmd)) {
                if (kernelPath != null && tokens.size() >= 2) {
                    // Prefer the last entry if microcode + initramfs are listed on one line.
                    initrdPath = resolveConfigPath(baseDir, tokens.get(tokens.size() - 1));
                }
                continue;
            }
            if ("label".equals(cmd)) {
                if (inExtlinuxEntry && kernelPath != null) {
                    break;
                }
                continue;
            }
            if ("append".equals(cmd) && kernelPath != null && tokens.size() >= 2) {
                List<String> extra = new ArrayList<String>();
                for (int t = 1; t < tokens.size(); t++) {
                    String tok = tokens.get(t);
                    if (tok.toLowerCase(Locale.ROOT)
                        .startsWith("initrd=")) {
                        if (initrdPath == null && tok.length() > 7) {
                            initrdPath = resolveConfigPath(baseDir, tok.substring(7));
                        }
                    } else {
                        extra.add(tok);
                    }
                }
                if (!extra.isEmpty()) {
                    String appendArgs = joinTokens(extra, 0);
                    cmdline = (cmdline == null || cmdline.isEmpty()) ? appendArgs : (cmdline + " " + appendArgs);
                }
            }
        }

        if (kernelPath == null) {
            return null;
        }
        return new BootConfigEntry(kernelPath, initrdPath, cmdline);
    }

    /**
     * Adapts a bootloader-supplied kernel command line (such as Alpine's {@code grub.cfg}) for
     * OpenComputers RISC-V serial console and VirtIO-MMIO ISO/block booting.
     */
    static String adaptBootloaderCmdline(String rawCmdline, boolean hasVirtioBlk) {
        if (rawCmdline == null) {
            return null;
        }
        List<String> tokens = splitShellTokens(rawCmdline);
        if (tokens.isEmpty()) {
            return null;
        }

        boolean hasConsole = false;
        boolean hasEarlycon = false;
        List<String> out = new ArrayList<String>(tokens.size() + 2);

        for (int i = 0; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if ("quiet".equals(tok)) {
                continue;
            }
            if (tok.startsWith("console=")) {
                hasConsole = true;
            } else if ("earlycon".equals(tok) || tok.startsWith("earlycon=")) {
                hasEarlycon = true;
            } else if (hasVirtioBlk && tok.startsWith("modules=")) {
                tok = ensureAlpineVirtioModules(tok);
            }
            out.add(tok);
        }

        List<String> finalTokens = new ArrayList<String>(out.size() + 3);
        if (!hasConsole) {
            finalTokens.add("console=ttyS0");
            finalTokens.add("console=hvc0");
        }
        if (!hasEarlycon) {
            finalTokens.add("earlycon=sbi");
        }
        finalTokens.addAll(out);
        return joinTokens(finalTokens, 0);
    }

    private static String ensureAlpineVirtioModules(String modulesArg) {
        String rawList = modulesArg.substring("modules=".length());
        String[] parts = rawList.split(",");
        Set<String> mods = new LinkedHashSet<String>();
        for (int i = 0; i < parts.length; i++) {
            String m = parts[i].trim();
            if (!m.isEmpty()) {
                mods.add(m);
            }
        }
        mods.add("virtio_mmio");
        mods.add("virtio_blk");
        mods.add("virtio_scsi");
        mods.add("sr_mod");
        mods.add("virtio_console");
        mods.add("isofs");

        StringBuilder sb = new StringBuilder("modules=");
        boolean first = true;
        for (String m : mods) {
            if (!first) {
                sb.append(',');
            }
            sb.append(m);
            first = false;
        }
        return sb.toString();
    }

    /**
     * Filters and ranks Linux kernel filename candidates from a directory listing
     * (supporting Alpine {@code vmlinuz-lts}, Debian/Ubuntu {@code vmlinuz-6.x-riscv64},
     * {@code Image*}, and {@code vmlinux*}).
     */
    static List<String> findKernelCandidates(String dirPath, String[] entries) {
        if (entries == null || entries.length == 0) {
            return Collections.emptyList();
        }
        List<RankedPath> ranked = new ArrayList<RankedPath>();
        for (int i = 0; i < entries.length; i++) {
            String name = entries[i];
            if (name == null || name.isEmpty() || name.endsWith("/")) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (isIgnoredBootArtifact(lower) || lower.endsWith(".iso") || lower.endsWith(".efi")) {
                continue;
            }
            int priority = -1;
            if (lower.equals("vmlinuz") || lower.startsWith("vmlinuz-") || lower.startsWith("vmlinuz.")) {
                priority = 0;
            } else if (lower.equals("image") || lower.startsWith("image-") || lower.startsWith("image.")) {
                priority = 1;
            } else if (lower.equals("vmlinux") || lower.startsWith("vmlinux-") || lower.startsWith("vmlinux.")) {
                priority = 2;
            }
            if (priority >= 0) {
                ranked.add(new RankedPath(priority, joinPath(dirPath, name)));
            }
        }
        Collections.sort(ranked, RankedPath.COMPARATOR);
        List<String> result = new ArrayList<String>(ranked.size());
        for (int i = 0; i < ranked.size(); i++) {
            result.add(ranked.get(i).path);
        }
        return result;
    }

    /**
     * Filters and ranks initramfs/initrd candidates from a directory listing, preferring an image
     * whose flavor suffix matches the selected kernel (e.g. {@code initramfs-lts} for {@code vmlinuz-lts}).
     */
    static List<String> findInitrdCandidates(String dirPath, String[] entries, String kernelSuffix) {
        if (entries == null || entries.length == 0) {
            return Collections.emptyList();
        }
        String lowerSuffix = (kernelSuffix != null) ? kernelSuffix.toLowerCase(Locale.ROOT) : "";
        List<RankedPath> ranked = new ArrayList<RankedPath>();
        for (int i = 0; i < entries.length; i++) {
            String name = entries[i];
            if (name == null || name.isEmpty() || name.endsWith("/")) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (isIgnoredBootArtifact(lower)) {
                continue;
            }
            boolean isInitramfs = lower.startsWith("initramfs");
            boolean isInitrd = lower.startsWith("initrd");
            if (!isInitramfs && !isInitrd) {
                continue;
            }
            int priority;
            if (!lowerSuffix.isEmpty() && lower.contains(lowerSuffix)) {
                priority = 0;
            } else if (isInitramfs) {
                priority = 1;
            } else {
                priority = 2;
            }
            ranked.add(new RankedPath(priority, joinPath(dirPath, name)));
        }
        Collections.sort(ranked, RankedPath.COMPARATOR);
        List<String> result = new ArrayList<String>(ranked.size());
        for (int i = 0; i < ranked.size(); i++) {
            result.add(ranked.get(i).path);
        }
        return result;
    }

    private static boolean isIgnoredBootArtifact(String lowerName) {
        return lowerName.endsWith(".sig") || lowerName.endsWith(".asc")
            || lowerName.endsWith(".sha256")
            || lowerName.endsWith(".sha512")
            || lowerName.endsWith(".md5")
            || lowerName.endsWith(".txt")
            || lowerName.endsWith(".cfg")
            || lowerName.endsWith(".conf")
            || lowerName.endsWith(".dtb")
            || lowerName.endsWith(".dtbo")
            || lowerName.endsWith(".old")
            || lowerName.endsWith(".bak")
            || lowerName.endsWith(".map")
            || lowerName.endsWith(".pub");
    }

    static String extractKernelSuffix(String kernelPath) {
        if (kernelPath == null || kernelPath.isEmpty()) {
            return "";
        }
        int slash = kernelPath.lastIndexOf('/');
        String base = (slash >= 0) ? kernelPath.substring(slash + 1) : kernelPath;
        int dash = base.indexOf('-');
        if (dash >= 0 && dash + 1 < base.length()) {
            return base.substring(dash);
        }
        return "";
    }

    private static String parentDirOf(String path) {
        if (path == null || path.isEmpty()) {
            return "/";
        }
        int slash = path.lastIndexOf('/');
        if (slash <= 0) {
            return "/";
        }
        return path.substring(0, slash);
    }

    private static String joinPath(String dir, String name) {
        if (dir == null || dir.isEmpty() || "/".equals(dir)) {
            return name.startsWith("/") ? name : ("/" + name);
        }
        String cleanDir = dir.endsWith("/") ? dir.substring(0, dir.length() - 1) : dir;
        String cleanName = name.startsWith("/") ? name.substring(1) : name;
        return cleanDir + "/" + cleanName;
    }

    private static String resolveConfigPath(String baseDir, String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return null;
        }
        if (rawPath.startsWith("/")) {
            return rawPath;
        }
        return joinPath(baseDir, rawPath);
    }

    private static String stripConfigComment(String line) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (c == '#' && !inSingle && !inDouble) {
                return line.substring(0, i);
            }
        }
        return line;
    }

    private static List<String> splitShellTokens(String line) {
        List<String> tokens = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (!inSingle && !inDouble && Character.isWhitespace(c)) {
                if (cur.length() > 0) {
                    tokens.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) {
            tokens.add(cur.toString());
        }
        return tokens;
    }

    private static String joinTokens(List<String> tokens, int startIdx) {
        StringBuilder sb = new StringBuilder();
        for (int i = startIdx; i < tokens.size(); i++) {
            if (i > startIdx) {
                sb.append(' ');
            }
            sb.append(tokens.get(i));
        }
        return sb.toString();
    }

    private ExecutionResult finishLinuxBootScan(PendingSync completed) {
        if (completed.error != null) {
            if (completed.linuxScan != null) {
                closeBackendsQuietly(completed.linuxScan.backends);
                closeInitialScsiTargetsQuietly(completed.linuxScan.scsiTargets);
            }
            return new ExecutionResult.Error(errorMessage(completed.error));
        }
        LinuxScanResult scan = completed.linuxScan;
        if (scan != null && scan.deferredPlan != null) {
            try {
                scan = executeLinuxBootScan(scan.deferredPlan);
            } catch (Throwable t) {
                return new ExecutionResult.Error(errorMessage(t));
            }
        }
        if (scan == null) {
            return new ExecutionResult.Error(
                "no Linux kernel found (UEFI /EFI/BOOT/BOOTRISCV64.EFI, /boot/vmlinuz*, /boot/Image*, or /boot/vmlinux*)");
        }
        if (scan.edk2Boot) {
            try {
                activateEdk2Boot(
                    scan.backends,
                    scan.blockMetas,
                    scan.scsiTargets,
                    scan.netPolicy,
                    scan.screenT4,
                    scan.resetEdk2Nvram,
                    scan.soundCardPresent,
                    scan.soundCardEnv,
                    scan.audioHostLocation);
                return null;
            } catch (Throwable t) {
                detachEdk2Devices(false);
                detachScreenT4Display(true);
                detachOcBridge();
                detachAudioDevices(false);
                closeVirtioNet();
                closeBackendsQuietly(scan.backends);
                closeInitialScsiTargetsQuietly(scan.scsiTargets);
                return new ExecutionResult.Error("EDK II UEFI boot error: " + errorMessage(t));
            }
        }
        if (scan.uefiCandidate != null) {
            try {
                activateUefiBoot(
                    scan.uefiCandidate,
                    scan.drives,
                    scan.backends,
                    scan.blockMetas,
                    scan.scsiTargets,
                    scan.netPolicy,
                    scan.screenT4,
                    scan.soundCardPresent,
                    scan.soundCardEnv,
                    scan.audioHostLocation);
                return null;
            } catch (IllegalArgumentException e) {
                detachScreenT4Display(true);
                detachOcBridge();
                detachAudioDevices(false);
                closeVirtioNet();
                closeBackendsQuietly(scan.backends);
                closeInitialScsiTargetsQuietly(scan.scsiTargets);
                return new ExecutionResult.Error("UEFI boot error: " + e.getMessage());
            }
        }
        if (scan.kernelBytes == null || scan.kernelBytes.length == 0) {
            closeBackendsQuietly(scan.backends);
            closeInitialScsiTargetsQuietly(scan.scsiTargets);
            return new ExecutionResult.Error(
                "no Linux kernel found (UEFI /EFI/BOOT/BOOTRISCV64.EFI, /boot/vmlinuz*, /boot/Image*, or /boot/vmlinux*)");
        }
        try {
            LinuxBootLoader.BootConfig cfg = new LinuxBootLoader.BootConfig(
                scan.kernelBytes,
                scan.initrdBytes,
                scan.cmdline,
                scan.backends.size(),
                true);
            activateLinuxBoot(
                cfg,
                scan.backends,
                scan.blockMetas,
                scan.scsiTargets,
                scan.netPolicy,
                scan.screenT4,
                true,
                scan.soundCardPresent,
                scan.soundCardEnv,
                scan.audioHostLocation);
            return null;
        } catch (IllegalArgumentException e) {
            detachScreenT4Display(true);
            detachOcBridge();
            detachAudioDevices(false);
            closeVirtioNet();
            closeBackendsQuietly(scan.backends);
            closeInitialScsiTargetsQuietly(scan.scsiTargets);
            return new ExecutionResult.Error("Linux boot error: " + e.getMessage());
        }
    }

    private void attachVirtioNetIfAllowed(OcInternetAccessPolicy netPolicy) {
        closeVirtioNet();
        if (cpu == null || physicalBus == null || plic == null) {
            return;
        }
        OcInternetAccessPolicy effectivePolicy = (netPolicy != null) ? netPolicy : createInternetAccessPolicy();
        boolean cardPresent = OcInternetAccessPolicy.hasInternetCard(machine);
        boolean externalAllowed = effectivePolicy.isNetworkingEnabled();
        boolean lanAllowed = cardPresent && OcRiscVConfig.enableInGameVirtualLan;
        boolean effectiveLinkUp = externalAllowed || lanAllowed;
        // Defer OC network graph attach strictly to the MC server thread (drainVmNetEndpointOnServerThread).
        UserModeNetStack netStack = createAndWireNetStack(effectivePolicy, false);
        netStack.setExternalAccessActive(externalAllowed);
        VirtioNetDevice net = new VirtioNetDevice(cpu.getRam(), plic, netStack, netStack.getGuestMac());
        net.initLinkUp(effectiveLinkUp);
        this.activeNetPolicy = effectivePolicy;
        this.lastInternetCardPresent = cardPresent;
        this.lastLanAllowed = lanAllowed;
        this.virtioNet = net;
        physicalBus.registerDevice(net);
    }

    private void addBootVirtioBlockDevice(VirtioBlockDevice dev, VmSnapshotStore.BlockSlotMeta meta) {
        synchronized (diskAttachmentLock) {
            virtioBlocks.add(dev);
            virtioBlockMetas.add(meta);
            if (meta != null) {
                if (meta.componentAddr != null && !meta.componentAddr.isEmpty()) {
                    bootVirtioBlkComponentAddrs.add(meta.componentAddr);
                }
                if (meta.hostPath != null && !meta.hostPath.isEmpty()) {
                    bootVirtioBlkHostPaths.add(meta.hostPath);
                }
            }
        }
    }

    /**
     * Creates the generic PCIe host bridge, attaches each {@code cores} entry as a
     * {@link VirtioPciBlockDevice} at bus-0 slot {@code i + 1} and maps ECAM, the 32-bit memory
     * window and the I/O window on the {@link PhysicalBus}.
     */
    private PciEcamHostBridge attachPciHostWithBlocks(List<VirtioBlockDevice> cores) {
        PciEcamHostBridge bridge = new PciEcamHostBridge(plic);
        for (int i = 0; i < cores.size(); i++) {
            bridge.attachDevice(i + 1, new VirtioPciBlockDevice(cores.get(i)));
        }
        this.pciHost = bridge;
        physicalBus.registerDevice(bridge);
        physicalBus.registerDevice(bridge.getMmioWindow());
        physicalBus.registerDevice(bridge.getIoWindow());
        return bridge;
    }

    /** Generic PCIe host bridge in EDK II mode, or {@code null}. */
    public PciEcamHostBridge getPciHost() {
        return pciHost;
    }

    /** QEMU {@code bochs-display} PCI display controller in EDK II mode (when T4 graphics active), or {@code null}. */
    public BochsDisplayPciDevice getBochsDisplay() {
        return bochsDisplay;
    }

    /** QEMU-compatible PCI USB xHCI host controller ({@code 1b36:000d}) in EDK II mode, or {@code null}. */
    public XhciUsbPciDevice getXhciUsb() {
        return xhciUsb;
    }

    private XhciUsbPciDevice attachXhciUsbToPciHost(PciEcamHostBridge bridge) {
        if (bridge == null || cpu == null || cpu.getRam() == null) {
            return null;
        }
        XhciUsbPciDevice xhci = new XhciUsbPciDevice(cpu.getRam());
        bridge.attachDevice(XhciUsbPciDevice.DEFAULT_PCI_SLOT, xhci);
        this.xhciUsb = xhci;
        return xhci;
    }

    private BochsDisplayPciDevice attachBochsDisplayToPciHost(PciEcamHostBridge bridge, FramebufferDevice fb) {
        if (bridge == null || fb == null) {
            return null;
        }
        final BochsDisplayPciDevice bochs = new BochsDisplayPciDevice(fb, fb.getWidth(), fb.getHeight());
        bochs.setModeListener(new BochsDisplayPciDevice.ModeListener() {

            @Override
            public void onModeEnabled(int width, int height, int bpp) {
                RiscVCpu c = cpu;
                if (edk2OsEntered || (c != null && (c.getPc() & (1L << 63)) != 0L)) {
                    bochs.setOsModeSet(true);
                }
            }
        });
        bridge.attachDevice(BochsDisplayPciDevice.DEFAULT_PCI_SLOT, bochs);
        this.bochsDisplay = bochs;
        return bochs;
    }

    private void setScsiTargetBinding(int target, ScsiTargetBinding binding) {
        synchronized (diskAttachmentLock) {
            scsiTargetBindings[target] = binding;
        }
    }

    private boolean isBootVirtioBlkComponentAddr(String addr) {
        if (addr == null) {
            return false;
        }
        synchronized (diskAttachmentLock) {
            return bootVirtioBlkComponentAddrs.contains(addr);
        }
    }

    private Set<String> copyBootVirtioBlkHostPaths() {
        synchronized (diskAttachmentLock) {
            return new HashSet<String>(bootVirtioBlkHostPaths);
        }
    }

    private void attachVirtioScsiController(List<InitialScsiTarget> initialTargets) {
        closeVirtioScsi();
        if (cpu == null || physicalBus == null || plic == null) {
            closeInitialScsiTargetsQuietly(initialTargets);
            return;
        }
        VirtioScsiDevice scsi = new VirtioScsiDevice(cpu.getRam(), plic);
        scsi.setGuestEjectListener(new VirtioScsiDevice.GuestEjectListener() {

            @Override
            public void onGuestEjectRequested(int target) {
                scsiStorageSyncDirty = true;
            }
        });
        if (initialTargets != null) {
            for (int i = 0; i < initialTargets.size(); i++) {
                InitialScsiTarget init = initialTargets.get(i);
                if (init == null || init.target < 0 || init.target >= VirtioScsiDevice.MAX_TARGETS) {
                    continue;
                }
                scsi.attachTarget(
                    init.target,
                    init.kind,
                    init.backend,
                    init.productId,
                    init.label,
                    false,
                    true,
                    init.isOpticalBurner);
                ScsiTargetBinding binding = new ScsiTargetBinding(
                    init.target,
                    init.kind,
                    init.driveComponentAddr,
                    init.isOpticalBurner,
                    init.fsComponentAddr,
                    init.hostPath,
                    init.hostFileLen,
                    init.hostFileMtime,
                    init.label,
                    init.productId,
                    init.backingKind,
                    init.readOnly);
                binding.opticalMediaIdentity = init.opticalMediaIdentity;
                if (init.isOpticalBurner && init.driveComponentAddr != null) {
                    Component bComp = findVisibleComponent(init.driveComponentAddr);
                    if (bComp != null && bComp.host() instanceof TileEntityOpticalBurner) {
                        binding.opticalBurnerRef = new WeakReference<TileEntityOpticalBurner>(
                            (TileEntityOpticalBurner) bComp.host());
                    }
                }
                setScsiTargetBinding(init.target, binding);
            }
        }
        synchronized (diskAttachmentLock) {
            this.virtioScsi = scsi;
        }
        physicalBus.registerDevice(scsi);
    }

    private void activateEdk2Boot(List<VirtioBlockDevice.BlockBackend> newBackends,
        List<VmSnapshotStore.BlockSlotMeta> newMetas, List<InitialScsiTarget> newScsiTargets,
        OcInternetAccessPolicy netPolicy, IScreenT4Host screenT4, boolean resetNvram,
        boolean scannedHasSoundCard, SoundCardEnvironment scannedSoundCardEnv,
        AudioHostLocation scannedAudioHostLocation) throws IOException {
        long ramSize = cpu.getRam()
            .getSizeBytes();
        if (ramSize < MIN_EDK2_RAM_BYTES) {
            long installedMiB = ramSize / (1024L * 1024L);
            throw new IllegalArgumentException(
                "EDK II UEFI requires at least 64 MiB RAM (installed: " + installedMiB
                    + " MiB). Install a 64 MB+ Memory module.");
        }
        stopAndJoinAllHartThreads();
        synchronized (hartLifecycleLock) {
            resetHartStopStateIfNoLiveHartsLocked();
        }
        clearPendingPasteQueues(false);
        detachEdk2Devices(false);
        this.uefiFirmware = null;

        closeVirtioBlocks();
        List<VirtioBlockDevice> pciCores = new ArrayList<VirtioBlockDevice>();
        if (newBackends != null) {
            for (int i = 0; i < newBackends.size(); i++) {
                VirtioBlockDevice dev = new VirtioBlockDevice(i, cpu.getRam(), plic, newBackends.get(i));
                VmSnapshotStore.BlockSlotMeta meta = (newMetas != null && i < newMetas.size()) ? newMetas.get(i)
                    : inferBlockSlotMeta(i, dev);
                addBootVirtioBlockDevice(dev, meta);
                pciCores.add(dev);
            }
        }
        // EDK II mode: expose HDDs exclusively as VirtIO-PCI modern block devices behind the QEMU-virt
        // generic PCIe host bridge (00:01.0, 00:02.0, ...) - never duplicated on VirtIO-MMIO.
        if (OcRiscVConfig.edk2VirtioPciBlock) {
            attachPciHostWithBlocks(pciCores);
            attachXhciUsbToPciHost(this.pciHost);
        } else {
            for (int i = 0; i < pciCores.size(); i++) {
                physicalBus.registerDevice(pciCores.get(i));
            }
        }
        attachVirtioScsiController(newScsiTargets);
        deleteExistingSnapshotForMachine();
        attachVirtioNetIfAllowed(netPolicy);
        IScreenT4Host gatedScreenT4 = hasAnyGpuForT4() ? screenT4 : null;
        attachScreenT4Display(gatedScreenT4);
        attachGraphicsAcceleratorIfPresent(gatedScreenT4);
        attachOcBridgeIfPresent();
        attachAudioIfPresent(false, scannedHasSoundCard, scannedSoundCardEnv, scannedAudioHostLocation);

        syscon.reset();
        clint.reset();
        plic.reset();
        uart.reset();
        consoleBridge.reset();
        consoleBridge.setAllowGuestWindowResize(true);
        if (virtioConsole != null) {
            virtioConsole.reset();
            virtioConsole.setSize(consoleBridge.getWidth(), consoleBridge.getHeight());
        }
        virtioConsoleLastTx = false;
        wireConsoleAndUart();

        IScreenT4Host activeT4 = this.attachedScreenT4;
        int t4Mode = (activeT4 != null) ? activeT4.getBuffer()
            .getDisplayMode() : ScreenT4Buffer.MODE_AUTO;
        boolean exposeVirtioGpu = (this.virtioGpu != null) && (t4Mode != ScreenT4Buffer.MODE_TEXT);
        if (this.pciHost != null && exposeVirtioGpu && this.framebuffer != null) {
            attachBochsDisplayToPciHost(this.pciHost, this.framebuffer);
        }

        // Mount QEMU-virt-compatible TianoCore EDK II hardware devices:
        // PFlash0 (0x2000_0000 RO code), PFlash1 (0x2200_0000 RW persistent NVRAM),
        // QemuFwCfgMmio (0x1010_0000), and Goldfish RTC (0x0010_1000, PLIC IRQ 19).
        PFlashCfi01Device codeFlash = Edk2FirmwareAssets.createCodeFlashDevice();
        PFlashCfi01Device varsFlash = Edk2FirmwareAssets.createPristineVarsFlashDevice();
        File nvramDir = UefiNvramStore.resolveNvramDirectory(collectAttachedHostFiles());
        String nvramName = UefiNvramStore.buildNvramFileName(resolveMachineAddress());
        File nvramFile = UefiNvramStore.resolveSafeNvramFile(nvramDir, nvramName);
        if (resetNvram) {
            Edk2FirmwareAssets.resetToPristineVars(varsFlash);
            if (nvramFile != null) {
                try {
                    UefiNvramStore.saveAtomic(nvramFile, varsFlash);
                } catch (IOException e) {
                    OcRiscVMod.LOG.warn(
                        "Failed persisting reset UEFI NVRAM '{}' for machine {}: {}",
                        nvramFile,
                        resolveMachineAddress(),
                        e.getMessage());
                }
            }
            OcRiscVMod.LOG.info("Reset UEFI NVRAM to pristine template for machine {}.", resolveMachineAddress());
        } else {
            UefiNvramStore.loadOrInit(nvramFile, varsFlash);
        }
        QemuFwCfgMmioDevice cfgDev = new QemuFwCfgMmioDevice(
            cpu.getRam(),
            OcRiscVConfig.getUefiBootTimeoutMillis(),
            !exposeVirtioGpu);
        cfgDev.setNumHarts(this.numHarts);
        GoldfishRtcDevice rtcDev = new GoldfishRtcDevice(plic);

        this.pflash0 = codeFlash;
        this.pflash1 = varsFlash;
        this.fwCfg = cfgDev;
        this.goldfishRtc = rtcDev;
        this.edk2NvramFileName = nvramName;
        this.edk2NvramFile = nvramFile;
        this.edk2Mode = true;
        this.edk2OsEntered = false;
        this.edk2PreOsGpuScanoutSeen = false;
        this.edk2ExitBootServicesObserved = false;

        physicalBus.registerDevice(codeFlash);
        physicalBus.registerDevice(varsFlash);
        physicalBus.registerDevice(cfgDev);
        physicalBus.registerDevice(rtcDev);

        // Build QEMU-virt EDK II DTB placed at RAM_BASE + RAM_SIZE - 0x20_0000
        // (0x83E0_0000 @ 64M, 0x87E0_0000 @ 128M, 0x8FE0_0000 @ 256M).
        long ramBase = cpu.getRam()
            .getBaseAddress();
        long dtbAddr = ramBase + ramSize - EDK2_DTB_TOP_OFFSET;
        DeviceTreeBuilder.Config dtbCfg = new DeviceTreeBuilder.Config(ramBase, ramSize).setEdk2Mode(true)
            .setNumHarts(this.numHarts)
            .setPflashEnabled(true)
            .setFwCfgEnabled(true)
            .setGoldfishRtcEnabled(true)
            .setPciEcamEnabled(this.pciHost != null)
            .setVirtioBlkCount(this.pciHost != null ? 0 : virtioBlocks.size())
            .setVirtioNetEnabled(this.virtioNet != null)
            .setVirtioConsoleEnabled(this.virtioConsole != null)
            .setVirtioInputEnabled(this.virtioInput != null || this.virtioInputPointer != null)
            .setVirtioGpuEnabled(exposeVirtioGpu)
            .setGfxAccelEnabled(this.gfxAccel != null)
            .setOcBridgeEnabled(this.virtioOcBridge != null)
            .setVirtioScsiEnabled(this.virtioScsi != null)
            .setVirtioSoundEnabled(this.virtioSoundDevice != null)
            .setIsaSb16Enabled(this.isaSb16AudioDevice != null);
        if (this.framebuffer != null) {
            dtbCfg.setFramebuffer(
                this.framebuffer.getBaseAddress(),
                this.framebuffer.getWidth(),
                this.framebuffer.getHeight());
        }
        byte[] dtbBytes = DeviceTreeBuilder.build(dtbCfg);
        cpu.getRam()
            .clear();
        try {
            cpu.getRam()
                .writeBytes(dtbAddr, dtbBytes, 0, dtbBytes.length);
        } catch (TrapException e) {
            throw new IOException("Failed writing EDK II DTB at 0x" + Long.toHexString(dtbAddr), e);
        }

        // Exact OpenSBI -> TianoCore EDK II SecCoreNative S-mode entry state at PFlash0 (0x2000_0000).
        cpu.reset(PFlashCfi01Device.PFLASH0_BASE_ADDR);
        cpu.setPrivilege(RiscVCpu.PRIV_S);
        cpu.setHostSbiEnabled(true);
        cpu.setReg(RiscVCpu.REG_A0, 0L);
        cpu.setReg(RiscVCpu.REG_A1, dtbAddr);
        CsrFile csrs = cpu.getCsrs();
        csrs.setMisa(CsrFile.MISA_RV64GCV);
        csrs.setSatp(0L);
        csrs.setMstatus(0x8000_0002_0000_6000L);
        csrs.setMie(0L);
        csrs.setScounteren(0x2L);
        csrs.setMcounteren(0x7L);
        csrs.setMedeleg(0xB1FFL);
        csrs.setMideleg(CsrFile.MIP_SSIP | CsrFile.MIP_STIP | CsrFile.MIP_SEIP);

        if (this.installedMemoryBytes > this.memoryBytes) {
            OcRiscVMod.LOG.warn(
                "Installed RAM ({} MiB) clamped to {} MiB by config/ocriscv.cfg (maxRamMiB).",
                this.installedMemoryBytes / (1024L * 1024L),
                this.memoryBytes / (1024L * 1024L));
        }

        // Attach PFlash0 (slot 0) and PFlash1 (slot 1) to NativeExecutionSession BEFORE starting execution
        // so EDK II runs XIP at full x86_64 TCG-JIT speed (jit_fallback_steps == 0)!
        if (nativeSession != null && nativeSession.isOpen()) {
            nativeSession.attachPFlash(0, codeFlash);
            nativeSession.attachPFlash(1, varsFlash);
        }
        resetSecondaryHartsStopped();
        clint.attachHartCsrs(0, cpu.getCsrs());
        plic.updateHartCsrs(0, cpu.getCsrs());
        syncAllHartsToNativeIfActive();

        this.waitingForSignal = false;
        this.bufferedSignal = null;
        this.pendingOverflowResult = null;
        this.linuxMode = true;
        this.initialized = true;
    }

    private void activateUefiBoot(UefiFirmware.BootCandidate candidate, List<UefiFirmware.DriveDescriptor> drives,
        List<VirtioBlockDevice.BlockBackend> newBackends, List<VmSnapshotStore.BlockSlotMeta> newMetas,
        List<InitialScsiTarget> newScsiTargets, OcInternetAccessPolicy netPolicy, IScreenT4Host screenT4,
        boolean scannedHasSoundCard, SoundCardEnvironment scannedSoundCardEnv,
        AudioHostLocation scannedAudioHostLocation) {
        stopAndJoinAllHartThreads();
        synchronized (hartLifecycleLock) {
            resetHartStopStateIfNoLiveHartsLocked();
        }
        clearPendingPasteQueues(false);
        detachEdk2Devices(false);
        if (newBackends != null) {
            closeVirtioBlocks();
            for (int i = 0; i < newBackends.size(); i++) {
                VirtioBlockDevice dev = new VirtioBlockDevice(i, cpu.getRam(), plic, newBackends.get(i));
                VmSnapshotStore.BlockSlotMeta meta = (newMetas != null && i < newMetas.size()) ? newMetas.get(i)
                    : inferBlockSlotMeta(i, dev);
                addBootVirtioBlockDevice(dev, meta);
                physicalBus.registerDevice(dev);
            }
        }
        attachVirtioScsiController(newScsiTargets);
        deleteExistingSnapshotForMachine();
        attachVirtioNetIfAllowed(netPolicy);
        IScreenT4Host gatedScreenT4 = hasAnyGpuForT4() ? screenT4 : null;
        attachScreenT4Display(gatedScreenT4);
        attachGraphicsAcceleratorIfPresent(gatedScreenT4);
        attachOcBridgeIfPresent();
        attachAudioIfPresent(false, scannedHasSoundCard, scannedSoundCardEnv, scannedAudioHostLocation);
        syscon.reset();
        clint.reset();
        plic.reset();
        uart.reset();
        consoleBridge.reset();
        if (virtioConsole != null) {
            virtioConsole.reset();
            virtioConsole.setSize(consoleBridge.getWidth(), consoleBridge.getHeight());
        }
        virtioConsoleLastTx = false;
        wireConsoleAndUart();

        boolean netBannerEnabled = (this.virtioNet != null && this.virtioNet.isLinkUp());
        byte[] netMac = (this.virtioNet != null) ? this.virtioNet.getMacAddress() : null;
        boolean inputEnabled = (this.virtioInput != null || this.virtioInputPointer != null);
        IScreenT4Host activeT4 = this.attachedScreenT4;
        int t4Mode = (activeT4 != null) ? activeT4.getBuffer()
            .getDisplayMode() : ScreenT4Buffer.MODE_AUTO;
        boolean exposeGop = (this.framebuffer != null) && (t4Mode != ScreenT4Buffer.MODE_TEXT);
        DeviceTreeBuilder.setThreadDefaultNumHarts(this.numHarts);
        DeviceTreeBuilder.setThreadDefaultVirtioNet(this.virtioNet != null);
        DeviceTreeBuilder.setThreadDefaultVirtioConsole(this.virtioConsole != null);
        DeviceTreeBuilder.setThreadDefaultGfxAccel(this.gfxAccel != null);
        DeviceTreeBuilder.setThreadDefaultOcBridge(this.virtioOcBridge != null);
        DeviceTreeBuilder.setThreadDefaultVirtioScsi(this.virtioScsi != null);
        DeviceTreeBuilder.setThreadDefaultVirtioSound(this.virtioSoundDevice != null);
        DeviceTreeBuilder.setThreadDefaultIsaSb16(this.isaSb16AudioDevice != null);
        try {
            this.uefiFirmware = UefiFirmware.boot(
                candidate,
                drives,
                cpu,
                clint,
                uart,
                this.installedMemoryBytes,
                consoleBridge.getWidth(),
                consoleBridge.getHeight(),
                netBannerEnabled,
                netMac,
                this.framebuffer,
                inputEnabled,
                this.virtioGpu != null,
                exposeGop);
        } finally {
            DeviceTreeBuilder.setThreadDefaultIsaSb16(false);
            DeviceTreeBuilder.setThreadDefaultVirtioSound(false);
            DeviceTreeBuilder.setThreadDefaultVirtioScsi(false);
            DeviceTreeBuilder.setThreadDefaultOcBridge(false);
            DeviceTreeBuilder.setThreadDefaultGfxAccel(false);
            DeviceTreeBuilder.setThreadDefaultVirtioConsole(false);
            DeviceTreeBuilder.setThreadDefaultVirtioNet(false);
            DeviceTreeBuilder.setThreadDefaultNumHarts(1);
        }
        if (this.installedMemoryBytes > this.memoryBytes) {
            OcRiscVMod.LOG.warn(
                "Installed RAM ({} MiB) clamped to {} MiB by config/ocriscv.cfg (maxRamMiB).",
                this.installedMemoryBytes / (1024L * 1024L),
                this.memoryBytes / (1024L * 1024L));
        }
        resetSecondaryHartsStopped();
        clint.attachHartCsrs(0, cpu.getCsrs());
        plic.updateHartCsrs(0, cpu.getCsrs());
        syncAllHartsToNativeIfActive();

        this.waitingForSignal = false;
        this.bufferedSignal = null;
        this.pendingOverflowResult = null;
        this.linuxMode = true;
        this.initialized = true;
    }

    private void activateLinuxBoot(LinuxBootLoader.BootConfig cfg, List<VirtioBlockDevice.BlockBackend> newBackends,
        List<VmSnapshotStore.BlockSlotMeta> newMetas, List<InitialScsiTarget> newScsiTargets,
        OcInternetAccessPolicy netPolicy, IScreenT4Host screenT4) {
        activateLinuxBoot(cfg, newBackends, newMetas, newScsiTargets, netPolicy, screenT4, false, false, null, null);
    }

    private void activateLinuxBoot(LinuxBootLoader.BootConfig cfg, List<VirtioBlockDevice.BlockBackend> newBackends,
        List<VmSnapshotStore.BlockSlotMeta> newMetas, List<InitialScsiTarget> newScsiTargets,
        OcInternetAccessPolicy netPolicy, IScreenT4Host screenT4, boolean useScannedAudio,
        boolean scannedHasSoundCard, SoundCardEnvironment scannedSoundCardEnv,
        AudioHostLocation scannedAudioHostLocation) {
        stopAndJoinAllHartThreads();
        synchronized (hartLifecycleLock) {
            resetHartStopStateIfNoLiveHartsLocked();
        }
        clearPendingPasteQueues(false);
        detachEdk2Devices(false);
        this.uefiFirmware = null;
        if (newBackends != null) {
            closeVirtioBlocks();
            for (int i = 0; i < newBackends.size(); i++) {
                VirtioBlockDevice dev = new VirtioBlockDevice(i, cpu.getRam(), plic, newBackends.get(i));
                VmSnapshotStore.BlockSlotMeta meta = (newMetas != null && i < newMetas.size()) ? newMetas.get(i)
                    : inferBlockSlotMeta(i, dev);
                addBootVirtioBlockDevice(dev, meta);
                physicalBus.registerDevice(dev);
            }
        }
        attachVirtioScsiController(newScsiTargets);
        deleteExistingSnapshotForMachine();
        attachVirtioNetIfAllowed(netPolicy);
        IScreenT4Host gatedScreenT4 = hasAnyGpuForT4() ? screenT4 : null;
        attachScreenT4Display(gatedScreenT4);
        attachGraphicsAcceleratorIfPresent(gatedScreenT4);
        attachOcBridgeIfPresent();
        if (useScannedAudio) {
            attachAudioIfPresent(false, scannedHasSoundCard, scannedSoundCardEnv, scannedAudioHostLocation);
        } else {
            attachAudioIfPresent(false);
        }
        syscon.reset();
        clint.reset();
        plic.reset();
        uart.reset();
        consoleBridge.reset();
        if (virtioConsole != null) {
            virtioConsole.reset();
            virtioConsole.setSize(consoleBridge.getWidth(), consoleBridge.getHeight());
        }
        virtioConsoleLastTx = false;
        wireConsoleAndUart();

        DeviceTreeBuilder.setThreadDefaultNumHarts(this.numHarts);
        DeviceTreeBuilder.setThreadDefaultVirtioNet(this.virtioNet != null);
        DeviceTreeBuilder.setThreadDefaultVirtioConsole(this.virtioConsole != null);
        DeviceTreeBuilder.setThreadDefaultGfxAccel(this.gfxAccel != null);
        DeviceTreeBuilder.setThreadDefaultOcBridge(this.virtioOcBridge != null);
        DeviceTreeBuilder.setThreadDefaultVirtioScsi(this.virtioScsi != null);
        DeviceTreeBuilder.setThreadDefaultVirtioSound(this.virtioSoundDevice != null);
        DeviceTreeBuilder.setThreadDefaultIsaSb16(this.isaSb16AudioDevice != null);
        boolean inputEnabled = (this.virtioInput != null || this.virtioInputPointer != null);
        if (this.framebuffer != null || inputEnabled || this.virtioGpu != null) {
            long fbBase = (this.framebuffer != null) ? this.framebuffer.getBaseAddress() : 0L;
            int fbW = (this.framebuffer != null) ? this.framebuffer.getWidth() : 0;
            int fbH = (this.framebuffer != null) ? this.framebuffer.getHeight() : 0;
            DeviceTreeBuilder.setThreadDefaultDisplay(fbBase, fbW, fbH, inputEnabled, this.virtioGpu != null);
        }
        try {
            LinuxBootLoader.loadLinux(cfg, cpu);
        } finally {
            DeviceTreeBuilder.clearThreadDefaultDisplay();
            DeviceTreeBuilder.setThreadDefaultIsaSb16(false);
            DeviceTreeBuilder.setThreadDefaultVirtioSound(false);
            DeviceTreeBuilder.setThreadDefaultVirtioScsi(false);
            DeviceTreeBuilder.setThreadDefaultOcBridge(false);
            DeviceTreeBuilder.setThreadDefaultGfxAccel(false);
            DeviceTreeBuilder.setThreadDefaultVirtioConsole(false);
            DeviceTreeBuilder.setThreadDefaultVirtioNet(false);
            DeviceTreeBuilder.setThreadDefaultNumHarts(1);
        }
        if (this.framebuffer != null) {
            String dispBanner = String.format(
                Locale.ROOT,
                "Display: [T4 Screen] %dx%d 24-bit TrueColor (simplefb / UEFI GOP + VirtIO-Input + VirtIO-GPU)\r\n",
                this.framebuffer.getWidth(),
                this.framebuffer.getHeight());
            byte[] dispBytes = dispBanner.getBytes(StandardCharsets.ISO_8859_1);
            for (int i = 0; i < dispBytes.length; i++) {
                uart.writeTxByte(dispBytes[i] & 0xFF);
            }
        }
        if (this.installedMemoryBytes > this.memoryBytes) {
            String warn = String.format(
                Locale.ROOT,
                "WARNING: Installed RAM (%d MiB) clamped to %d MiB by config/ocriscv.cfg (maxRamMiB)\r\n",
                this.installedMemoryBytes / (1024L * 1024L),
                this.memoryBytes / (1024L * 1024L));
            byte[] warnBytes = warn.getBytes(StandardCharsets.ISO_8859_1);
            for (int i = 0; i < warnBytes.length; i++) {
                uart.writeTxByte(warnBytes[i] & 0xFF);
            }
            OcRiscVMod.LOG.warn(warn.trim());
        }
        resetSecondaryHartsStopped();
        clint.attachHartCsrs(0, cpu.getCsrs());
        plic.updateHartCsrs(0, cpu.getCsrs());
        syncAllHartsToNativeIfActive();

        this.waitingForSignal = false;
        this.bufferedSignal = null;
        this.pendingOverflowResult = null;
        this.linuxMode = true;
        this.initialized = true;
    }

    private boolean hasPendingOpticalBurnerWork(VirtioScsiDevice scsi) {
        for (int t = VirtioScsiDevice.OPTICAL_TARGET_START; t <= VirtioScsiDevice.OPTICAL_TARGET_END; t++) {
            VirtioBlockDevice.BlockBackend raw = scsi.getBackend(t);
            if (raw instanceof OpticalScsiMediaBackend && ((OpticalScsiMediaBackend) raw).hasPendingServerWork()) {
                return true;
            }
        }
        return false;
    }

    private void syncOpticalBurnerBackendsOnServerThread(VirtioScsiDevice scsi) {
        for (int t = VirtioScsiDevice.OPTICAL_TARGET_START; t <= VirtioScsiDevice.OPTICAL_TARGET_END; t++) {
            ScsiTargetBinding b = scsiTargetBindings[t];
            if (b == null || !b.isOpticalBurner || b.driveComponentAddr == null) {
                continue;
            }
            Component comp = findVisibleComponent(b.driveComponentAddr);
            if (comp == null || !(comp.host() instanceof TileEntityOpticalBurner)) {
                continue;
            }
            TileEntityOpticalBurner burner = (TileEntityOpticalBurner) comp.host();
            b.opticalBurnerRef = new WeakReference<TileEntityOpticalBurner>(burner);
            VirtioBlockDevice.BlockBackend raw = scsi.getBackend(t);
            if (!(raw instanceof OpticalScsiMediaBackend)) {
                burner.setScsiBurnActive(false);
                continue;
            }
            OpticalScsiMediaBackend opt = (OpticalScsiMediaBackend) raw;
            double drain = opt.claimPendingEnergyDrain();
            if (drain > 0.0D) {
                burner.consumePowerForScsi(drain);
            }
            boolean guiBusy = burner.isBurning() && !burner.isScsiBurnActive();
            opt.updateHostPowerAndBusyState(burner.getAvailableEnergyForScsi(), guiBusy);

            ItemStack liveDisc = burner.getStackInSlot(0);
            String liveUuid = (liveDisc != null && ItemOpticalDisc.isDisc(liveDisc)) ? ItemOpticalDisc.getUuid(liveDisc)
                : null;
            String optUuid = opt.getDiscUuid();
            boolean discMatches = liveDisc != null && ItemOpticalDisc.isDisc(liveDisc)
                && ItemOpticalDisc.getDistroId(liveDisc) == null
                && !ItemOpticalDisc.getMediaType(liveDisc)
                    .isAlwaysReadOnly()
                && ((optUuid != null && optUuid.equals(liveUuid)) || (optUuid == null && liveUuid == null));
            if (!discMatches) {
                burner.setScsiBurnActive(false);
                // Discard commits belonging to a previously ejected/swapped disc so they cannot apply later.
                opt.drainPendingCommits();
                continue;
            }

            burner.setScsiBurnActive(opt.isScsiBurnActiveNow());

            List<OpticalScsiMediaBackend.PendingOpticalCommit> commits = opt.drainPendingCommits();
            for (int c = 0; c < commits.size(); c++) {
                OpticalScsiMediaBackend.PendingOpticalCommit commit = commits.get(c);
                if (burner.applyScsiCommitOnServerThread(commit)) {
                    b.fsComponentAddr = resolveOpticalHostFsAddr(burner);
                    File activeFile = opt.getActiveBackingFile();
                    b.hostPath = (activeFile != null) ? canonicalOrAbsPath(activeFile) : null;
                    b.hostFileLen = (activeFile != null && activeFile.isFile()) ? activeFile.length() : 0L;
                    b.hostFileMtime = (activeFile != null && activeFile.isFile()) ? activeFile.lastModified() : 0L;
                    b.readOnly = opt.isReadOnly();
                    ItemStack disc = burner.getStackInSlot(0);
                    if (disc != null && ItemOpticalDisc.isDisc(disc)) {
                        b.label = ItemOpticalDisc.getLabel(disc);
                    }
                    b.opticalMediaIdentity = computeBurnerIdentityAfterCommit(burner, opt);
                }
            }
        }
    }

    private void logThrottledStorageWarn(String key, String message, Object... args) {
        long now = System.currentTimeMillis();
        synchronized (storageWarnThrottleMs) {
            Long prev = storageWarnThrottleMs.get(key);
            if (prev != null && now - prev.longValue() < STORAGE_WARN_THROTTLE_INTERVAL_MS) {
                return;
            }
            if (storageWarnThrottleMs.size() >= 128) {
                storageWarnThrottleMs.clear();
            }
            storageWarnThrottleMs.put(key, Long.valueOf(now));
        }
        OcRiscVMod.LOG.warn(message, args);
    }

    /**
     * Reconciles OpenComputers Internet Card ({@code "internet"}) presence &amp; permissions strictly
     * on the Minecraft server thread, updating the exact {@link OcInternetAccessPolicy} held by
     * {@link UserModeNetStack} and notifying {@link VirtioNetDevice} ({@code VIRTIO_NET_S_LINK_UP}
     * + {@code INT_CONFIG} IRQ 9 + socket teardown on remove).
     */
    public void syncNetPolicyOnServerThread() {
        VirtioNetDevice net = this.virtioNet;
        if (!linuxMode || net == null || machine == null) {
            this.netPolicySyncDirty = false;
            return;
        }
        boolean cardPresent = OcInternetAccessPolicy.hasInternetCard(machine);
        boolean wantLan = cardPresent && OcRiscVConfig.enableInGameVirtualLan;
        boolean wasLinkUp = net.isLinkUp();
        if (!this.netPolicySyncDirty && this.netPolicySyncedOnce
            && cardPresent == this.lastInternetCardPresent
            && wantLan == this.lastLanAllowed) {
            return;
        }
        this.netPolicySyncDirty = false;
        this.netPolicySyncedOnce = true;
        this.lastInternetCardPresent = cardPresent;
        this.lastLanAllowed = wantLan;

        OcInternetAccessPolicy policy = this.activeNetPolicy;
        UserModeNetStack stack = null;
        VirtioNetDevice.NetBackend b = net.getBackend();
        if (b instanceof UserModeNetStack) {
            stack = (UserModeNetStack) b;
            if (policy == null && stack.getPolicy() instanceof OcInternetAccessPolicy) {
                policy = (OcInternetAccessPolicy) stack.getPolicy();
                this.activeNetPolicy = policy;
            }
        }
        boolean externalAllowed = false;
        if (policy != null) {
            policy.probeInternetComponent();
            externalAllowed = policy.isNetworkingEnabled();
        }
        OcVmNetEndpoint ep = this.vmNetEndpoint;
        if (ep != null) {
            if (wantLan) {
                ep.attachToMachine(machine);
            } else if (ep.isActive()) {
                ep.detach(true);
            }
        }
        boolean effectiveLinkUp = externalAllowed || wantLan;
        if (effectiveLinkUp != wasLinkUp) {
            // Defer guest-RAM RX ring DMA (e.g. TCP RST frames) safely when native RAM is active.
            if (!effectiveLinkUp) {
                net.setExternalAccessEnabled(false, false);
            } else if (externalAllowed) {
                net.setExternalAccessEnabled(true, false);
            } else {
                net.setLinkUp(true);
                if (stack != null) {
                    stack.setExternalAccessActive(false);
                }
            }
            flushVirtioNetAndIrq(net);
        } else if (stack != null && stack.isExternalAccessActive() != externalAllowed) {
            stack.setExternalAccessActive(externalAllowed);
            if (!externalAllowed) {
                flushVirtioNetAndIrq(net);
            }
        }
    }

    /** Drains queued outbound virtual LAN / OC modem packets strictly on the Minecraft Server Thread. */
    public void drainVmNetEndpointOnServerThread() {
        if (!linuxMode || virtioNet == null || machine == null) {
            return;
        }
        if (this.netPolicySyncDirty) {
            syncNetPolicyOnServerThread();
        }
        OcVmNetEndpoint ep = this.vmNetEndpoint;
        if (ep != null && ep.isActive()) {
            ep.drainTxOnServerThread(OcRiscVConfig.getMaxLanPacketsPerTickClamped());
        }
    }

    /**
     * Reconciles dynamic hot-insert / hot-remove / swap of {@code oc_bridge}
     * ({@link VirtioOcBridgeDevice}), {@code riscv_gpu} ({@link GfxAccelDevice} +
     * {@link VirtioGfxChannelDevice}), and {@code riscv_audio} ({@link UsbAudioDevice} /
     * {@link VirtioSoundDevice} + {@link SoundCardEnvironment}) strictly on the Minecraft server
     * thread.
     */
    public void syncHotplugPeripheralsOnServerThread() {
        if (!linuxMode || machine == null) {
            this.peripheralSyncDirty = false;
            return;
        }
        boolean wantBridge = hasOcBridgeComponent();
        VirtioOcBridgeDevice bridge = this.virtioOcBridge;
        boolean bridgeMismatch = (bridge != null && bridge.isPortAvailable() != wantBridge);

        boolean wantGfx = hasGraphicsAcceleratorComponent();
        GfxAccelDevice gfx = this.gfxAccel;
        VirtioGfxChannelDevice gfxCh = this.virtioGfxChannel;
        boolean gfxMismatch = (gfx != null && gfx.isHardwareEnabled() != wantGfx)
            || (gfxCh != null && gfxCh.isPortAvailable() != wantGfx);

        boolean wantAudio = hasSoundCardComponent();
        XhciUsbPciDevice xhci = this.xhciUsb;
        SoundCardEnvironment currentSoundEnv = wantAudio ? findSoundCardEnvironment() : null;
        boolean hasNonUsbAudio = (this.virtioSoundDevice != null || this.pciAc97AudioDevice != null
            || this.pciHdaAudioDevice != null
            || this.isaSb16AudioDevice != null);
        AudioHardwareMode cardMode = (currentSoundEnv != null && currentSoundEnv.getHardwareMode() != null)
            ? currentSoundEnv.getHardwareMode()
            : AudioHardwareMode.AUTO;
        boolean allowUsbHotplug = !hasNonUsbAudio && xhci != null
            && (this.usbAudioDevice != null || cardMode == AudioHardwareMode.AUTO
                || cardMode == AudioHardwareMode.USB_UAC1);
        boolean usbAudioMismatch = allowUsbHotplug && ((this.usbAudioDevice != null) != wantAudio);
        boolean soundEnvMismatch = hasSoundCardAudio() && (currentSoundEnv != this.attachedSoundCardEnv);
        UUID regAudioUuid = this.registeredAudioHostUuid;
        boolean soundHostNeedsSync = hasSoundCardAudio() && wantAudio
            && (regAudioUuid == null || AudioServerManager.getHost(regAudioUuid) == null
                || (currentSoundEnv != null && !regAudioUuid.equals(currentSoundEnv.getAudioNodeUuid())));
        boolean nonUsbAudioRemoved = (hasNonUsbAudio && !wantAudio
            && (this.attachedSoundCardEnv != null || regAudioUuid != null));

        if (!this.peripheralSyncDirty && !bridgeMismatch && !gfxMismatch && !usbAudioMismatch && !soundEnvMismatch
            && !soundHostNeedsSync && !nonUsbAudioRemoved) {
            return;
        }
        this.peripheralSyncDirty = false;

        if (bridge != null) {
            if (bridge.isPortAvailable() != wantBridge) {
                if (wantBridge) {
                    OcBridgeEnvironment env = findOcBridgeEnvironment();
                    this.attachedOcBridgeEnv = env;
                    if (env != null) {
                        env.bindRuntimeDevice(bridge);
                    }
                    bridge.setPortAvailable(true, false);
                } else {
                    OcBridgeEnvironment prevEnv = this.attachedOcBridgeEnv;
                    this.attachedOcBridgeEnv = null;
                    if (prevEnv != null) {
                        prevEnv.unbindRuntimeDevice();
                    }
                    bridge.setPortAvailable(false, false);
                }
                flushOcBridgeRxAndIrq(bridge);
            } else if (wantBridge && this.attachedOcBridgeEnv == null) {
                OcBridgeEnvironment env = findOcBridgeEnvironment();
                if (env != null) {
                    this.attachedOcBridgeEnv = env;
                    env.bindRuntimeDevice(bridge);
                }
            }
        }

        if (gfx != null && gfxCh != null) {
            if (gfx.isHardwareEnabled() != wantGfx || gfxCh.isPortAvailable() != wantGfx) {
                IScreenT4Host orig = resolveAttachedScreenT4();
                List<IScreenT4Host> mirrors = this.mirroredScreenT4Hosts;
                if (wantGfx) {
                    int w = (orig != null) ? orig.getBuffer()
                        .getWidth() : ((framebuffer != null) ? framebuffer.getWidth() : ScreenT4Buffer.DEFAULT_WIDTH);
                    int h = (orig != null) ? orig.getBuffer()
                        .getHeight()
                        : ((framebuffer != null) ? framebuffer.getHeight() : ScreenT4Buffer.DEFAULT_HEIGHT);
                    gfx.resize(w, h);
                    gfx.setHardwareEnabled(true);
                    gfxCh.setPortAvailable(true, false);
                    GraphicsAcceleratorEnvironment env = findGraphicsAcceleratorEnvironment();
                    this.attachedGfxAccelEnv = env;
                    if (env != null) {
                        env.bindRuntimeDevices(gfx, gfxCh, orig, mirrors);
                    } else {
                        boolean wantTurbo = gfx.isTurboMode();
                        if (orig != null) {
                            orig.setTurboStreamingEnabled(wantTurbo);
                        }
                        for (int i = 0; i < mirrors.size(); i++) {
                            IScreenT4Host m = mirrors.get(i);
                            if (m != null && !m.isHostInvalidOrUnloaded()) {
                                m.setTurboStreamingEnabled(wantTurbo);
                            }
                        }
                    }
                } else {
                    gfxCh.setPortAvailable(false, false);
                    gfx.setHardwareEnabled(false);
                    this.screenT4WasGfxAccel = false;
                    GraphicsAcceleratorEnvironment prevEnv = this.attachedGfxAccelEnv;
                    this.attachedGfxAccelEnv = null;
                    if (prevEnv != null) {
                        prevEnv.unbindRuntimeDevices();
                    }
                    if (orig != null) {
                        orig.setTurboStreamingEnabled(false);
                    }
                    for (int i = 0; i < mirrors.size(); i++) {
                        IScreenT4Host m = mirrors.get(i);
                        if (m != null && !m.isHostInvalidOrUnloaded()) {
                            m.setTurboStreamingEnabled(false);
                        }
                    }
                }
                flushGfxChannelRxAndIrq(gfxCh);
            } else if (wantGfx && this.attachedGfxAccelEnv == null) {
                GraphicsAcceleratorEnvironment env = findGraphicsAcceleratorEnvironment();
                if (env != null) {
                    this.attachedGfxAccelEnv = env;
                    env.bindRuntimeDevices(gfx, gfxCh, resolveAttachedScreenT4(), this.mirroredScreenT4Hosts);
                }
            }
        }

        // Dynamic Sound Card ("riscv_audio") live hot-plug / hot-unplug / swap (strictly MC server thread!)
        if (allowUsbHotplug) {
            if (wantAudio && this.usbAudioDevice == null) {
                AudioHostChannel ch = new AudioHostChannel();
                UsbAudioDevice usb = new UsbAudioDevice(ch);
                this.audioHostChannel = ch;
                this.usbAudioDevice = usb;
                this.activeAudioHardwareMode = cardMode;
                // emitEventNow=false: defer xHCI Event Ring DMA + INTx safely to hart 0 pollVirtioNet()!
                xhci.attachAudioDevice(usb, false);
                this.attachedSoundCardEnv = currentSoundEnv;
                if (currentSoundEnv != null) {
                    currentSoundEnv.bindRuntimeDevices(ch, usb, null);
                }
                registerAudioHostWithServerManager(ch, currentSoundEnv);
                this.pendingVirtioInputFlush = true;
                unparkHart(0);
            } else if (!wantAudio && this.usbAudioDevice != null) {
                detachAudioDevices(false);
                this.pendingVirtioInputFlush = true;
                unparkHart(0);
            } else if (wantAudio && this.usbAudioDevice != null) {
                boolean envChanged = (currentSoundEnv != this.attachedSoundCardEnv);
                boolean hostMissing = (this.registeredAudioHostUuid == null
                    || AudioServerManager.getHost(this.registeredAudioHostUuid) == null);
                boolean uuidChanged = hostMissing || (currentSoundEnv != null
                    && !this.registeredAudioHostUuid.equals(currentSoundEnv.getAudioNodeUuid()));
                if (envChanged || uuidChanged) {
                    SoundCardEnvironment prevEnv = this.attachedSoundCardEnv;
                    if (prevEnv != null && prevEnv != currentSoundEnv) {
                        prevEnv.unbindRuntimeDevices();
                    }
                    this.attachedSoundCardEnv = currentSoundEnv;
                    if (currentSoundEnv != null) {
                        currentSoundEnv.bindRuntimeDevices(this.audioHostChannel, this.usbAudioDevice, null);
                    }
                    registerAudioHostWithServerManager(this.audioHostChannel, currentSoundEnv);
                }
            }
        } else if (hasNonUsbAudio) {
            if (!wantAudio) {
                UUID prevUuid = this.registeredAudioHostUuid;
                this.registeredAudioHostUuid = null;
                if (prevUuid != null) {
                    AudioServerManager.unregisterHost(prevUuid);
                }
                SoundCardEnvironment prevEnv = this.attachedSoundCardEnv;
                this.attachedSoundCardEnv = null;
                if (prevEnv != null) {
                    prevEnv.unbindRuntimeDevices();
                }
            } else {
                boolean envChanged = (currentSoundEnv != this.attachedSoundCardEnv);
                boolean hostMissing = (this.registeredAudioHostUuid == null
                    || AudioServerManager.getHost(this.registeredAudioHostUuid) == null);
                boolean uuidChanged = hostMissing || (currentSoundEnv != null
                    && !this.registeredAudioHostUuid.equals(currentSoundEnv.getAudioNodeUuid()));
                if (envChanged || uuidChanged) {
                    SoundCardEnvironment prevEnv = this.attachedSoundCardEnv;
                    if (prevEnv != null && prevEnv != currentSoundEnv) {
                        prevEnv.unbindRuntimeDevices();
                    }
                    this.attachedSoundCardEnv = currentSoundEnv;
                    if (currentSoundEnv != null) {
                        currentSoundEnv.bindRuntimeDevices(
                            this.audioHostChannel,
                            null,
                            this.virtioSoundDevice,
                            this.pciAc97AudioDevice,
                            this.pciHdaAudioDevice,
                            this.isaSb16AudioDevice);
                    }
                    registerAudioHostWithServerManager(this.audioHostChannel, currentSoundEnv);
                }
            }
        }
    }

    /**
     * Detects hot-removed boot-time VirtIO-Blk HDDs &amp; RAIDs (slots {@code 0..7}) on the server
     * thread: flushes &amp; detaches the {@link VirtioBlockDevice} backend (completing further guest
     * I/O with {@code VIRTIO_BLK_S_IOERR} + capacity 0 + config-change IRQ), closes the host file,
     * immediately releases {@link #isDiskInUseByRunningVm(String, File)}, and clears the slot's
     * component/path binding so re-inserting that HDD/RAID immediately hot-attaches cleanly!
     * Preserves synthetic/in-memory backends whose {@code meta.componentAddr} is {@code null}.
     */
    public boolean syncBootVirtioBlocksOnServerThread() {
        if (!linuxMode || machine == null) {
            return false;
        }
        List<VirtioBlockDevice> devs;
        List<VmSnapshotStore.BlockSlotMeta> metas;
        synchronized (diskAttachmentLock) {
            if (virtioBlocks.isEmpty()) {
                return false;
            }
            devs = new ArrayList<VirtioBlockDevice>(virtioBlocks);
            metas = new ArrayList<VmSnapshotStore.BlockSlotMeta>(virtioBlockMetas);
        }
        boolean changed = false;
        int count = Math.min(devs.size(), metas.size());
        for (int i = 0; i < count; i++) {
            VirtioBlockDevice dev = devs.get(i);
            VmSnapshotStore.BlockSlotMeta meta = metas.get(i);
            if (dev == null || dev.isDetached() || meta == null || meta.componentAddr == null
                || meta.componentAddr.isEmpty()) {
                continue;
            }
            Component comp = findVisibleComponent(meta.componentAddr);
            boolean gone = (comp == null);
            if (!gone) {
                Object raidHost = OcRaidHelper.unwrapRaidFromComponent(comp);
                if (raidHost != null) {
                    OcRaidHelper.RaidDescriptor desc = OcRaidHelper.describeRaid(raidHost);
                    if (desc != null && !desc.ready) {
                        gone = true;
                    }
                }
            }
            if (!gone) {
                continue;
            }
            VirtioBlockDevice.BlockBackend prev = dev.detachBackend(false);
            flushBackend(prev, true);
            closeBackendQuietly(prev);
            synchronized (diskAttachmentLock) {
                bootVirtioBlkComponentAddrs.remove(meta.componentAddr);
                if (meta.hostPath != null && !meta.hostPath.isEmpty()) {
                    bootVirtioBlkHostPaths.remove(meta.hostPath);
                }
                if (i < virtioBlockMetas.size() && virtioBlockMetas.get(i) == meta) {
                    virtioBlockMetas.set(
                        i,
                        new VmSnapshotStore.BlockSlotMeta(
                            meta.slotIndex,
                            VmSnapshotStore.BackingKind.EMPTY,
                            null,
                            null,
                            meta.volumeLabel,
                            0L,
                            meta.readOnly));
                }
            }
            OcRiscVMod.LOG.info(
                "Detached hot-removed boot VirtIO-Blk slot {} (component={}, label={}).",
                Integer.valueOf(i),
                meta.componentAddr,
                meta.volumeLabel);
            changed = true;
        }
        if (changed) {
            flushBootVirtioBlkIrq();
        }
        return changed;
    }

    private void pollDetachedVirtioBlocks() {
        List<VirtioBlockDevice> detachedDevs = null;
        synchronized (diskAttachmentLock) {
            for (int i = 0; i < virtioBlocks.size(); i++) {
                VirtioBlockDevice dev = virtioBlocks.get(i);
                if (dev != null && dev.isDetached()) {
                    if (detachedDevs == null) {
                        detachedDevs = new ArrayList<VirtioBlockDevice>(2);
                    }
                    detachedDevs.add(dev);
                }
            }
        }
        if (detachedDevs != null) {
            for (int i = 0; i < detachedDevs.size(); i++) {
                detachedDevs.get(i)
                    .pollDetachedQueue();
            }
        }
    }

    private void flushBootVirtioBlkIrq() {
        if (isNativeRamActive()) {
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        if (Thread.currentThread() == this.activeWorkerThread) {
            pollDetachedVirtioBlocks();
            flushConsoleIrq();
            return;
        }
        if (!javaSliceExecLock.tryLock()) {
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        try {
            if (isNativeRamActive()) {
                this.pendingVirtioInputFlush = true;
                unparkHart(0);
                return;
            }
            pollDetachedVirtioBlocks();
            flushConsoleIrq();
        } finally {
            javaSliceExecLock.unlock();
        }
    }

    /**
     * Synchronizes any mirrored {@link UsbMassStorageDevice} for SCSI target {@code scsiTarget}
     * BEFORE the caller flushes/closes the old {@link VirtioBlockDevice.BlockBackend}, ensuring
     * the vCPU worker thread's USB Bulk I/O never touches a closed backend.
     */
    private void syncUsbMirrorBeforeBackendClose(int scsiTarget, VirtioBlockDevice.BlockBackend replacementBackend,
        String replacementLabel, boolean detachPort) {
        if (scsiTarget < 0 || scsiTarget >= VirtioScsiDevice.MAX_TARGETS) {
            return;
        }
        XhciUsbPciDevice xhci = this.xhciUsb;
        boolean detachedUsbPort = false;
        synchronized (diskAttachmentLock) {
            int port = scsiTargetToUsbPort[scsiTarget];
            if (port < XhciUsbPciDevice.STORAGE_PORT_START || port > XhciUsbPciDevice.STORAGE_PORT_END) {
                return;
            }
            UsbMassStorageDevice usbDev = usbPortStorageDevices[port];
            if (detachPort) {
                if (usbDev != null) {
                    usbDev.ejectMedia();
                }
                if (xhci != null) {
                    xhci.detachPortDevice(port, false);
                }
                usbPortStorageDevices[port] = null;
                scsiTargetToUsbPort[scsiTarget] = 0;
                detachedUsbPort = true;
            } else if (usbDev != null) {
                if (replacementBackend != null) {
                    usbDev.replaceMedia(replacementBackend, replacementLabel);
                } else {
                    usbDev.ejectMedia();
                }
            }
        }
        if (detachedUsbPort && xhci != null) {
            flushXhciInputAndIrq(xhci);
        }
    }

    /**
     * Zero-duplicate universal USB Mass Storage BOT mirroring for EDK II PCIe guests without
     * {@code virtio_scsi} (e.g. LiberNT {@code usbxhci.sys} + {@code usbstor.sys}): mirrors active
     * hot-plug storage targets onto {@link XhciUsbPciDevice} ports {@code 4..11} ONLY while
     * {@code (virtioScsi == null || !virtioScsi.isDriverReady()) && xhciUsb.isControllerRunning()},
     * and automatically detaches all mirrored USB ports if {@code virtioScsi} becomes ready so
     * Linux never sees duplicate mounts.
     */
    public boolean syncUsbMassStorageMirrorOnServerThread() {
        XhciUsbPciDevice xhci = this.xhciUsb;
        if (!linuxMode || xhci == null) {
            this.lastUsbMirrorEligible = false;
            return false;
        }
        VirtioScsiDevice scsi = this.virtioScsi;
        boolean eligible = (scsi == null || !scsi.isDriverReady()) && xhci.isControllerRunning();
        this.lastUsbMirrorEligible = eligible;
        boolean changed = false;

        synchronized (diskAttachmentLock) {
            if (!eligible) {
                for (int t = 0; t < VirtioScsiDevice.MAX_TARGETS; t++) {
                    int port = scsiTargetToUsbPort[t];
                    if (port >= XhciUsbPciDevice.STORAGE_PORT_START && port <= XhciUsbPciDevice.STORAGE_PORT_END) {
                        xhci.detachPortDevice(port, false);
                        usbPortStorageDevices[port] = null;
                        scsiTargetToUsbPort[t] = 0;
                        changed = true;
                    }
                }
            } else if (scsi != null) {
                // 1. Reconcile already-mirrored targets (detach removed targets; propagate media swaps/ejects).
                for (int t = 0; t < VirtioScsiDevice.MAX_TARGETS; t++) {
                    int port = scsiTargetToUsbPort[t];
                    if (port < XhciUsbPciDevice.STORAGE_PORT_START || port > XhciUsbPciDevice.STORAGE_PORT_END) {
                        continue;
                    }
                    ScsiTargetBinding b = scsiTargetBindings[t];
                    VirtioScsiDevice.TargetState ts = scsi.getTarget(t);
                    UsbMassStorageDevice usbDev = usbPortStorageDevices[port];
                    if (b == null || ts == null || usbDev == null || xhci.getPortDevice(port) != usbDev) {
                        xhci.detachPortDevice(port, false);
                        usbPortStorageDevices[port] = null;
                        scsiTargetToUsbPort[t] = 0;
                        changed = true;
                        continue;
                    }
                    VirtioBlockDevice.BlockBackend liveBackend = ts.getBackend();
                    if (liveBackend != usbDev.getBackend()) {
                        if (liveBackend != null) {
                            usbDev.replaceMedia(liveBackend, ts.getLabel());
                        } else {
                            usbDev.ejectMedia();
                        }
                    }
                }

                // 2. Attach newly hot-added targets (prioritize HDDs 16..23, then Floppies 8..15, then Opticals 0..7).
                int[][] ranges = new int[][] {
                    { VirtioScsiDevice.HDD_TARGET_START, VirtioScsiDevice.HDD_TARGET_END },
                    { VirtioScsiDevice.FLOPPY_TARGET_START, VirtioScsiDevice.FLOPPY_TARGET_END },
                    { VirtioScsiDevice.OPTICAL_TARGET_START, VirtioScsiDevice.OPTICAL_TARGET_END }
                };
                for (int r = 0; r < ranges.length; r++) {
                    for (int t = ranges[r][0]; t <= ranges[r][1]; t++) {
                        if (scsiTargetToUsbPort[t] != 0) {
                            continue;
                        }
                        ScsiTargetBinding b = scsiTargetBindings[t];
                        VirtioScsiDevice.TargetState ts = scsi.getTarget(t);
                        if (b == null || ts == null) {
                            continue;
                        }
                        int freePort = xhci.findFreeStoragePort();
                        if (freePort < 0) {
                            break;
                        }
                        String serialHint = (b.fsComponentAddr != null && !b.fsComponentAddr.isEmpty())
                            ? b.fsComponentAddr
                            : ((b.driveComponentAddr != null && !b.driveComponentAddr.isEmpty())
                                ? b.driveComponentAddr
                                : ("T" + t + "P" + freePort));
                        UsbMassStorageDevice usbDev = new UsbMassStorageDevice(
                            ts.kind,
                            ts.getBackend(),
                            ts.getProductId(),
                            ts.getLabel(),
                            serialHint);
                        if (xhci.attachPortDevice(freePort, usbDev, false)) {
                            scsiTargetToUsbPort[t] = freePort;
                            usbPortStorageDevices[freePort] = usbDev;
                            changed = true;
                        }
                    }
                }
            }
        }

        if (changed) {
            flushXhciInputAndIrq(xhci);
        }
        return changed;
    }

    /**
     * Synchronizes live optical drive/burner media, OC floppy drives, guest {@code eject} requests,
     * boot VirtIO-Blk hot-remove, dynamic external HDD hot-add/hot-remove, Internet Card &amp;
     * peripheral hot-plug, and USB Mass Storage BOT mirroring on the Minecraft server thread.
     */
    public void syncScsiStorageOnServerThread(boolean forceNow) {
        if (!linuxMode || machine == null || cpu == null) {
            return;
        }
        // Always run lightweight O(1) dirty checks for Internet Card & oc_bridge/riscv_gpu hot-plug every tick.
        syncNetPolicyOnServerThread();
        syncHotplugPeripheralsOnServerThread();

        VirtioScsiDevice scsi = this.virtioScsi;
        XhciUsbPciDevice xhci = this.xhciUsb;
        boolean usbEligibilityChanged = (xhci != null)
            && (((scsi == null || !scsi.isDriverReady()) && xhci.isControllerRunning()) != this.lastUsbMirrorEligible);
        boolean dirty = this.scsiStorageSyncDirty || usbEligibilityChanged
            || (scsi != null && (scsi.hasPendingGuestEjects() || hasPendingOpticalBurnerWork(scsi)));
        if (!forceNow && !dirty) {
            if (++scsiPollTickCounter < 5) {
                return;
            }
        }
        this.scsiStorageSyncDirty = false;
        this.scsiPollTickCounter = 0;

        boolean changedAny = false;
        // Always defer eventq guest-RAM DMA during the server-thread world/disk scan so we never
        // hold javaSliceExecLock across filesystem I/O or race RamMemory during a Java worker slice.
        boolean flushEventNow = false;

        // 00. Detect hot-removed boot-time VirtIO-Blk HDDs & RAIDs BEFORE scanning hot-plug HDDs
        // so re-inserted boot disks immediately release their lock & hot-attach cleanly!
        if (syncBootVirtioBlocksOnServerThread()) {
            changedAny = true;
        }

        if (scsi == null) {
            syncUsbMassStorageMirrorOnServerThread();
            return;
        }

        // 0a. Drain optical burner power ledger, LED activity, and deferred NBT/ISO commits on server thread.
        syncOpticalBurnerBackendsOnServerThread(scsi);

        // 0. Periodically flush dirty writable OC floppies (~1s cadence) so guest writes stay durable.
        if (++scsiFloppyFlushTickCounter >= 4) {
            scsiFloppyFlushTickCounter = 0;
            for (int t = VirtioScsiDevice.FLOPPY_TARGET_START; t <= VirtioScsiDevice.FLOPPY_TARGET_END; t++) {
                VirtioBlockDevice.BlockBackend b = scsi.getBackend(t);
                if (b instanceof OcFloppyBlockBackend && ((OcFloppyBlockBackend) b).isDirty()) {
                    try {
                        b.flush();
                    } catch (IOException ignored) {}
                }
            }
        }

        // 1. Drain guest START_STOP_UNIT (LoEj=1, Start=0) eject requests safely on the server thread.
        List<Integer> guestEjects = scsi.drainPendingGuestEjects();
        for (int i = 0; i < guestEjects.size(); i++) {
            int target = guestEjects.get(i)
                .intValue();
            if (target < 0 || target >= VirtioScsiDevice.MAX_TARGETS) {
                continue;
            }
            ScsiTargetBinding binding = scsiTargetBindings[target];
            if (binding == null) {
                continue;
            }
            if (binding.driveComponentAddr == null) {
                // Non-ejectable case-internal / standalone media (no physical optical_drive/burner/disk_drive):
                // flush dirty writes cleanly and keep the target bound so sync does not leak slots or duplicate it.
                flushBackend(scsi.getBackend(target), true);
                continue;
            }
            Component opticalComp = null;
            if (binding.kind == VirtioScsiDevice.TargetKind.OPTICAL) {
                opticalComp = findVisibleComponent(binding.driveComponentAddr);
                if (opticalComp != null && opticalComp.host() instanceof TileEntityOpticalBurner
                    && ((TileEntityOpticalBurner) opticalComp.host()).isBurning()) {
                    // Reject guest eject while an Optical Burner is actively burning to avoid SCSI desync.
                    continue;
                }
            }
            VirtioBlockDevice.BlockBackend prev = scsi.ejectMedia(target, flushEventNow);
            flushBackend(prev, true);
            closeBackendQuietly(prev);
            binding.fsComponentAddr = null;
            binding.hostPath = null;
            binding.hostFileLen = 0L;
            binding.hostFileMtime = 0L;
            binding.failedHostPath = null;
            binding.failedHostFileLen = 0L;
            binding.failedHostFileMtime = 0L;
            binding.failedFsComponentAddr = null;
            binding.opticalMediaIdentity = null;
            binding.failedOpticalMediaIdentity = null;
            binding.label = null;
            binding.backingKind = VmSnapshotStore.BackingKind.EMPTY;
            changedAny = true;

            if (binding.kind == VirtioScsiDevice.TargetKind.OPTICAL) {
                if (opticalComp != null && opticalComp.host() instanceof TileEntityOpticalDrive) {
                    ((TileEntityOpticalDrive) opticalComp.host()).eject(null, null);
                } else if (opticalComp != null && opticalComp.host() instanceof TileEntityOpticalBurner) {
                    ((TileEntityOpticalBurner) opticalComp.host()).ejectFromGui();
                }
            } else if (binding.kind == VirtioScsiDevice.TargetKind.FLOPPY) {
                tryEjectDiskDriveOnServerThread(binding.driveComponentAddr);
            }
        }

        // 2. Sync Optical Drives & Burners (targets 0..7)
        Set<String> claimedOpticalFsAddrs = new HashSet<String>();
        if (syncOpticalTargetsOnServerThread(scsi, claimedOpticalFsAddrs, flushEventNow)) {
            changedAny = true;
        }

        // 3. Sync OC Floppy Disk Drives & standalone floppies (targets 8..15)
        if (syncFloppyTargetsOnServerThread(scsi, claimedOpticalFsAddrs, flushEventNow)) {
            changedAny = true;
        }

        // 4. Sync Dynamic Hot-Add / Hot-Remove External HDDs (targets 16..23)
        if (syncHotplugHddTargetsOnServerThread(scsi, claimedOpticalFsAddrs, flushEventNow)) {
            changedAny = true;
        }

        // 5. Mirror hot-plug storage onto xHCI USB Mass Storage BOT ports (4..11) for LiberNT /
        // non-virtio_scsi PCIe guests (strictly zero-duplicate when virtioScsi.isDriverReady()).
        syncUsbMassStorageMirrorOnServerThread();

        if (changedAny || scsi.getPendingEventCount() > 0) {
            flushScsiEventsAndIrq(scsi);
        }
    }

    private void flushScsiEventsAndIrq(VirtioScsiDevice scsi) {
        if (scsi == null) {
            return;
        }
        if (isNativeRamActive()) {
            // Defer guest-RAM eventq DMA and PLIC CSR sync to the OC Worker Thread and wake hart 0 immediately!
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        if (Thread.currentThread() == this.activeWorkerThread) {
            scsi.pollEvents();
            flushConsoleIrq();
            return;
        }
        if (!javaSliceExecLock.tryLock()) {
            // Java-mode worker slice is actively executing cpu.step(); defer guest-RAM eventq
            // writes to pollVirtioNet() on the OC worker thread so RamMemory is never raced!
            this.pendingVirtioInputFlush = true;
            unparkHart(0);
            return;
        }
        try {
            if (isNativeRamActive()) {
                this.pendingVirtioInputFlush = true;
                unparkHart(0);
                return;
            }
            scsi.pollEvents();
            flushConsoleIrq();
        } finally {
            javaSliceExecLock.unlock();
        }
    }

    private boolean syncOpticalTargetsOnServerThread(VirtioScsiDevice scsi, Set<String> outClaimedOpticalFsAddrs,
        boolean flushEventNow) {
        boolean changed = false;
        List<OpticalDriveSpec> liveOptical = collectOpticalDrivesOnServerThread();
        Map<String, OpticalDriveSpec> liveByDriveAddr = new HashMap<String, OpticalDriveSpec>();
        Set<String> claimedOpticalFsAddrs = (outClaimedOpticalFsAddrs != null) ? outClaimedOpticalFsAddrs
            : new HashSet<String>();
        for (int i = 0; i < liveOptical.size(); i++) {
            OpticalDriveSpec spec = liveOptical.get(i);
            liveByDriveAddr.put(spec.driveAddr, spec);
            if (spec.mountedFsAddr != null && !spec.mountedFsAddr.isEmpty()) {
                claimedOpticalFsAddrs.add(spec.mountedFsAddr);
            }
        }

        Set<String> boundDriveAddrs = new HashSet<String>();
        Set<String> boundStandaloneFsAddrs = new HashSet<String>();
        for (int t = VirtioScsiDevice.OPTICAL_TARGET_START; t <= VirtioScsiDevice.OPTICAL_TARGET_END; t++) {
            ScsiTargetBinding b = scsiTargetBindings[t];
            if (b == null) {
                continue;
            }
            if (b.driveComponentAddr != null) {
                OpticalDriveSpec live = liveByDriveAddr.get(b.driveComponentAddr);
                if (live == null) {
                    syncUsbMirrorBeforeBackendClose(t, null, null, true);
                    VirtioBlockDevice.BlockBackend old = scsi.detachTarget(t, true, flushEventNow);
                    if (b.isOpticalBurner) {
                        finalizeOpticalBurnerDisconnect(b, old);
                    }
                    flushBackend(old, true);
                    closeBackendQuietly(old);
                    setScsiTargetBinding(t, null);
                    changed = true;
                    continue;
                }
                boundDriveAddrs.add(b.driveComponentAddr);
                String newIdentity = live.mediaIdentity;
                if (!equalsNullableStr(newIdentity, b.opticalMediaIdentity)) {
                    if (newIdentity != null && live.hasDisc) {
                        if (equalsNullableStr(newIdentity, b.failedOpticalMediaIdentity)) {
                            b.fsComponentAddr = live.mountedFsAddr;
                        } else {
                            try {
                                VirtioBlockDevice.BlockBackend nb = createOpticalBackendFromSpec(live);
                                if (nb != null) {
                                    String newLabel = (live.discLabel != null && !live.discLabel.isEmpty())
                                        ? live.discLabel
                                        : (live.isoFile != null ? live.isoFile.getName() : null);
                                    syncUsbMirrorBeforeBackendClose(t, nb, newLabel, false);
                                    VirtioBlockDevice.BlockBackend prev = scsi
                                        .replaceMedia(t, nb, newLabel, flushEventNow);
                                    closeBackendQuietly(prev);
                                    if (live.isBurner && !live.hasBurnedIso && live.burnedIsoTargetFile != null
                                        && live.burnedIsoTargetFile.isFile()) {
                                        // Clean up any stale/abandoned or Windows-locked erased .iso after closing prev!
                                        live.burnedIsoTargetFile.delete();
                                    }
                                    File activeFile = (nb instanceof OpticalScsiMediaBackend)
                                        ? ((OpticalScsiMediaBackend) nb).getActiveBackingFile()
                                        : live.isoFile;
                                    b.fsComponentAddr = live.mountedFsAddr;
                                    b.hostPath = (activeFile != null) ? canonicalOrAbsPath(activeFile) : null;
                                    b.hostFileLen = (activeFile != null && activeFile.isFile()) ? activeFile.length()
                                        : 0L;
                                    b.hostFileMtime = (activeFile != null && activeFile.isFile())
                                        ? activeFile.lastModified()
                                        : 0L;
                                    b.opticalMediaIdentity = newIdentity;
                                    b.failedOpticalMediaIdentity = null;
                                    b.failedHostPath = null;
                                    b.failedHostFileLen = 0L;
                                    b.failedHostFileMtime = 0L;
                                    b.label = newLabel;
                                    b.backingKind = (live.isBurner && nb instanceof OpticalScsiMediaBackend)
                                        ? VmSnapshotStore.BackingKind.OPTICAL_BURNER
                                        : VmSnapshotStore.BackingKind.CDROM_ISO;
                                    b.readOnly = nb.isReadOnly();
                                    changed = true;
                                } else {
                                    syncUsbMirrorBeforeBackendClose(t, null, null, false);
                                    VirtioBlockDevice.BlockBackend old = scsi.ejectMedia(t, flushEventNow);
                                    closeBackendQuietly(old);
                                    b.fsComponentAddr = live.mountedFsAddr;
                                    b.hostPath = null;
                                    b.hostFileLen = 0L;
                                    b.hostFileMtime = 0L;
                                    b.opticalMediaIdentity = null;
                                    b.failedOpticalMediaIdentity = newIdentity;
                                    b.label = null;
                                    b.backingKind = VmSnapshotStore.BackingKind.EMPTY;
                                    b.readOnly = !live.isBurner;
                                    if (old != null) {
                                        changed = true;
                                    }
                                }
                            } catch (IOException ignored) {
                                syncUsbMirrorBeforeBackendClose(t, null, null, false);
                                VirtioBlockDevice.BlockBackend old = scsi.ejectMedia(t, flushEventNow);
                                closeBackendQuietly(old);
                                b.fsComponentAddr = live.mountedFsAddr;
                                b.hostPath = null;
                                b.hostFileLen = 0L;
                                b.hostFileMtime = 0L;
                                b.opticalMediaIdentity = null;
                                b.failedOpticalMediaIdentity = newIdentity;
                                b.label = null;
                                b.backingKind = VmSnapshotStore.BackingKind.EMPTY;
                                b.readOnly = !live.isBurner;
                                if (old != null) {
                                    changed = true;
                                }
                            }
                        }
                    } else {
                        syncUsbMirrorBeforeBackendClose(t, null, null, false);
                        VirtioBlockDevice.BlockBackend old = scsi.ejectMedia(t, flushEventNow);
                        closeBackendQuietly(old);
                        b.fsComponentAddr = live.mountedFsAddr;
                        b.hostPath = null;
                        b.hostFileLen = 0L;
                        b.hostFileMtime = 0L;
                        b.opticalMediaIdentity = null;
                        b.failedOpticalMediaIdentity = null;
                        b.failedHostPath = null;
                        b.failedHostFileLen = 0L;
                        b.failedHostFileMtime = 0L;
                        b.label = null;
                        b.backingKind = VmSnapshotStore.BackingKind.EMPTY;
                        b.readOnly = !live.isBurner;
                        if (old != null) {
                            changed = true;
                        }
                    }
                } else {
                    // Always track optical drive's mounted filesystem (including built-in Live CDs without ISO files).
                    b.fsComponentAddr = live.mountedFsAddr;
                }
            } else if (b.fsComponentAddr != null) {
                if (findVisibleComponent(b.fsComponentAddr) == null
                    || claimedOpticalFsAddrs.contains(b.fsComponentAddr)) {
                    syncUsbMirrorBeforeBackendClose(t, null, null, true);
                    closeBackendQuietly(scsi.detachTarget(t, true, flushEventNow));
                    setScsiTargetBinding(t, null);
                    changed = true;
                } else {
                    boundStandaloneFsAddrs.add(b.fsComponentAddr);
                }
            }
        }

        // Attach newly connected optical_drive / optical_burner components.
        for (int i = 0; i < liveOptical.size(); i++) {
            OpticalDriveSpec spec = liveOptical.get(i);
            if (boundDriveAddrs.contains(spec.driveAddr)) {
                continue;
            }
            int freeTarget = scsi
                .findFreeTarget(VirtioScsiDevice.OPTICAL_TARGET_START, VirtioScsiDevice.OPTICAL_TARGET_END);
            if (freeTarget < 0) {
                break;
            }
            VirtioBlockDevice.BlockBackend nb = null;
            String isoPath = null;
            long isoLen = 0L;
            long isoMtime = 0L;
            String failedIdentity = null;
            String label = null;
            VmSnapshotStore.BackingKind bk = VmSnapshotStore.BackingKind.EMPTY;
            boolean readOnly = !spec.isBurner;
            if (spec.hasDisc) {
                try {
                    nb = createOpticalBackendFromSpec(spec);
                    if (nb != null) {
                        File activeFile = (nb instanceof OpticalScsiMediaBackend)
                            ? ((OpticalScsiMediaBackend) nb).getActiveBackingFile()
                            : spec.isoFile;
                        if (activeFile != null) {
                            isoPath = canonicalOrAbsPath(activeFile);
                            if (activeFile.isFile()) {
                                isoLen = activeFile.length();
                                isoMtime = activeFile.lastModified();
                            }
                        }
                        label = (spec.discLabel != null && !spec.discLabel.isEmpty()) ? spec.discLabel
                            : (spec.isoFile != null ? spec.isoFile.getName() : null);
                        bk = (spec.isBurner && nb instanceof OpticalScsiMediaBackend)
                            ? VmSnapshotStore.BackingKind.OPTICAL_BURNER
                            : VmSnapshotStore.BackingKind.CDROM_ISO;
                        readOnly = nb.isReadOnly();
                    }
                } catch (IOException ignored) {
                    nb = null;
                    failedIdentity = spec.mediaIdentity;
                }
            }
            String prodId = spec.isBurner ? "Optical Burner  " : "Optical CD-ROM  ";
            scsi.attachTarget(
                freeTarget,
                VirtioScsiDevice.TargetKind.OPTICAL,
                nb,
                prodId,
                label,
                true,
                flushEventNow,
                spec.isBurner);
            ScsiTargetBinding newBinding = new ScsiTargetBinding(
                freeTarget,
                VirtioScsiDevice.TargetKind.OPTICAL,
                spec.driveAddr,
                spec.isBurner,
                spec.mountedFsAddr,
                isoPath,
                isoLen,
                isoMtime,
                label,
                prodId,
                bk,
                readOnly);
            newBinding.opticalMediaIdentity = (nb != null) ? spec.mediaIdentity : null;
            newBinding.failedOpticalMediaIdentity = failedIdentity;
            if (spec.isBurner && spec.driveAddr != null) {
                Component bComp = findVisibleComponent(spec.driveAddr);
                if (bComp != null && bComp.host() instanceof TileEntityOpticalBurner) {
                    newBinding.opticalBurnerRef = new WeakReference<TileEntityOpticalBurner>(
                        (TileEntityOpticalBurner) bComp.host());
                }
            }
            setScsiTargetBinding(freeTarget, newBinding);
            changed = true;
        }

        // Attach newly connected standalone Iso9660FileSystem components.
        List<String> allFs = findComponentsOfType("filesystem");
        for (int i = 0; i < allFs.size(); i++) {
            String fsAddr = allFs.get(i);
            if (claimedOpticalFsAddrs.contains(fsAddr) || boundStandaloneFsAddrs.contains(fsAddr)) {
                continue;
            }
            li.cil.oc.api.fs.FileSystem directFs = tryGetDirectFileSystem(fsAddr);
            File iso = unwrapIsoFile(directFs);
            if (iso == null || !iso.isFile() || iso.length() < VirtioBlockDevice.SECTOR_SIZE) {
                continue;
            }
            int freeTarget = scsi
                .findFreeTarget(VirtioScsiDevice.OPTICAL_TARGET_START, VirtioScsiDevice.OPTICAL_TARGET_END);
            if (freeTarget < 0) {
                break;
            }
            try {
                VirtioBlockDevice.FileBlockBackend nb = new VirtioBlockDevice.FileBlockBackend(iso, true);
                scsi.attachTarget(
                    freeTarget,
                    VirtioScsiDevice.TargetKind.OPTICAL,
                    nb,
                    "Optical CD-ROM  ",
                    iso.getName(),
                    true,
                    flushEventNow);
                setScsiTargetBinding(
                    freeTarget,
                    new ScsiTargetBinding(
                        freeTarget,
                        VirtioScsiDevice.TargetKind.OPTICAL,
                        null,
                        false,
                        fsAddr,
                        canonicalOrAbsPath(iso),
                        iso.length(),
                        iso.lastModified(),
                        iso.getName(),
                        "Optical CD-ROM  ",
                        VmSnapshotStore.BackingKind.CDROM_ISO,
                        true));
                changed = true;
            } catch (IOException e) {
                logThrottledStorageWarn(
                    "floppy-standalone:" + fsAddr,
                    "Failed to attach standalone OC floppy {}: {}",
                    fsAddr,
                    e.getMessage());
            }
        }
        return changed;
    }

    private boolean syncFloppyTargetsOnServerThread(VirtioScsiDevice scsi, Set<String> claimedOpticalFsAddrs,
        boolean flushEventNow) {
        boolean changed = false;
        String tmpAddr = machine.tmpAddress();
        List<DiskDriveSpec> liveDiskDrives = collectDiskDrivesOnServerThread();
        Map<String, DiskDriveSpec> liveByDriveAddr = new HashMap<String, DiskDriveSpec>();
        Set<String> claimedFloppyFsAddrs = new HashSet<String>();
        for (int i = 0; i < liveDiskDrives.size(); i++) {
            DiskDriveSpec dd = liveDiskDrives.get(i);
            liveByDriveAddr.put(dd.driveAddr, dd);
            if (dd.mediaFsAddr != null && !dd.mediaFsAddr.isEmpty()) {
                claimedFloppyFsAddrs.add(dd.mediaFsAddr);
            }
        }

        Set<String> boundDriveAddrs = new HashSet<String>();
        Set<String> boundStandaloneFsAddrs = new HashSet<String>();
        for (int t = VirtioScsiDevice.FLOPPY_TARGET_START; t <= VirtioScsiDevice.FLOPPY_TARGET_END; t++) {
            ScsiTargetBinding b = scsiTargetBindings[t];
            if (b == null) {
                continue;
            }
            if (b.driveComponentAddr != null) {
                DiskDriveSpec live = liveByDriveAddr.get(b.driveComponentAddr);
                if (live == null) {
                    syncUsbMirrorBeforeBackendClose(t, null, null, true);
                    VirtioBlockDevice.BlockBackend old = scsi.detachTarget(t, true, flushEventNow);
                    flushBackend(old, true);
                    closeBackendQuietly(old);
                    setScsiTargetBinding(t, null);
                    changed = true;
                    continue;
                }
                boundDriveAddrs.add(b.driveComponentAddr);
                String newFsAddr = live.mediaFsAddr;
                if (!equalsNullableStr(newFsAddr, b.fsComponentAddr)) {
                    if (newFsAddr != null && !newFsAddr.isEmpty()) {
                        long nowMs = System.currentTimeMillis();
                        if (b.failedFsComponentAddr != null && (!equalsNullableStr(newFsAddr, b.failedFsComponentAddr)
                            || nowMs >= b.failedFsRetryAfterMs)) {
                            b.failedFsComponentAddr = null;
                            b.failedFsRetryAfterMs = 0L;
                        }
                        if (!equalsNullableStr(newFsAddr, b.failedFsComponentAddr)) {
                            li.cil.oc.api.fs.FileSystem directFs = tryGetDirectFileSystem(newFsAddr);
                            BootFsView view = createBootFsViewOnServerThread(
                                newFsAddr,
                                directFs,
                                tryGetComponentLabel(newFsAddr));
                            boolean mountedNew = false;
                            boolean eligible = directFs != null
                                && (claimedOpticalFsAddrs == null || !claimedOpticalFsAddrs.contains(newFsAddr))
                                && isEligibleOcFloppy(view, tmpAddr);
                            if (eligible) {
                                boolean ro = safeIsReadOnly(directFs);
                                String volLabel = (view.label != null && !view.label.trim()
                                    .isEmpty()) ? view.label : "OC FLOPPY";
                                try {
                                    OcFloppyBlockBackend nb = new OcFloppyBlockBackend(directFs, volLabel, ro);
                                    syncUsbMirrorBeforeBackendClose(t, nb, volLabel, false);
                                    VirtioBlockDevice.BlockBackend old = scsi
                                        .replaceMedia(t, nb, volLabel, flushEventNow);
                                    flushBackend(old, true);
                                    closeBackendQuietly(old);
                                    b.fsComponentAddr = newFsAddr;
                                    b.failedFsComponentAddr = null;
                                    b.failedFsRetryAfterMs = 0L;
                                    b.label = volLabel;
                                    b.backingKind = VmSnapshotStore.BackingKind.FLOPPY;
                                    b.readOnly = ro;
                                    mountedNew = true;
                                    changed = true;
                                } catch (IOException e) {
                                    logThrottledStorageWarn(
                                        "floppy-replace:" + newFsAddr,
                                        "Failed to mount OC floppy {} in disk_drive {}: {}",
                                        newFsAddr,
                                        b.driveComponentAddr,
                                        e.getMessage());
                                }
                            }
                            if (!mountedNew) {
                                // Replacement is ineligible or unreadable: explicitly eject any stale media!
                                syncUsbMirrorBeforeBackendClose(t, null, null, false);
                                VirtioBlockDevice.BlockBackend old = scsi.ejectMedia(t, flushEventNow);
                                flushBackend(old, true);
                                closeBackendQuietly(old);
                                b.fsComponentAddr = null;
                                b.label = null;
                                b.backingKind = VmSnapshotStore.BackingKind.EMPTY;
                                b.readOnly = false;
                                if (directFs != null) {
                                    b.failedFsComponentAddr = newFsAddr;
                                    b.failedFsRetryAfterMs = nowMs + FAILED_FS_RETRY_COOLDOWN_MS;
                                }
                                if (old != null) {
                                    changed = true;
                                }
                            }
                        }
                    } else {
                        syncUsbMirrorBeforeBackendClose(t, null, null, false);
                        VirtioBlockDevice.BlockBackend old = scsi.ejectMedia(t, flushEventNow);
                        flushBackend(old, true);
                        closeBackendQuietly(old);
                        b.fsComponentAddr = null;
                        b.failedFsComponentAddr = null;
                        b.failedFsRetryAfterMs = 0L;
                        b.label = null;
                        b.backingKind = VmSnapshotStore.BackingKind.EMPTY;
                        b.readOnly = false;
                        if (old != null) {
                            changed = true;
                        }
                    }
                }
            } else if (b.fsComponentAddr != null) {
                if (findVisibleComponent(b.fsComponentAddr) == null || claimedFloppyFsAddrs.contains(b.fsComponentAddr)
                    || (claimedOpticalFsAddrs != null && claimedOpticalFsAddrs.contains(b.fsComponentAddr))) {
                    syncUsbMirrorBeforeBackendClose(t, null, null, true);
                    VirtioBlockDevice.BlockBackend old = scsi.detachTarget(t, true, flushEventNow);
                    flushBackend(old, true);
                    closeBackendQuietly(old);
                    setScsiTargetBinding(t, null);
                    changed = true;
                } else {
                    boundStandaloneFsAddrs.add(b.fsComponentAddr);
                }
            }
        }

        // Attach newly connected disk_drive components.
        for (int i = 0; i < liveDiskDrives.size(); i++) {
            DiskDriveSpec dd = liveDiskDrives.get(i);
            if (boundDriveAddrs.contains(dd.driveAddr)) {
                continue;
            }
            int freeTarget = scsi
                .findFreeTarget(VirtioScsiDevice.FLOPPY_TARGET_START, VirtioScsiDevice.FLOPPY_TARGET_END);
            if (freeTarget < 0) {
                break;
            }
            OcFloppyBlockBackend nb = null;
            String attachedFsAddr = null;
            String failedFsAddr = null;
            String volLabel = null;
            boolean ro = false;
            if (dd.mediaFsAddr != null && !dd.mediaFsAddr.isEmpty()) {
                li.cil.oc.api.fs.FileSystem directFs = tryGetDirectFileSystem(dd.mediaFsAddr);
                BootFsView view = createBootFsViewOnServerThread(
                    dd.mediaFsAddr,
                    directFs,
                    tryGetComponentLabel(dd.mediaFsAddr));
                boolean eligible = directFs != null
                    && (claimedOpticalFsAddrs == null || !claimedOpticalFsAddrs.contains(dd.mediaFsAddr))
                    && isEligibleOcFloppy(view, tmpAddr);
                if (eligible) {
                    ro = safeIsReadOnly(directFs);
                    volLabel = (view.label != null && !view.label.trim()
                        .isEmpty()) ? view.label : "OC FLOPPY";
                    try {
                        nb = new OcFloppyBlockBackend(directFs, volLabel, ro);
                        attachedFsAddr = dd.mediaFsAddr;
                    } catch (IOException ignored) {
                        nb = null;
                        failedFsAddr = dd.mediaFsAddr;
                    }
                } else if (directFs != null) {
                    failedFsAddr = dd.mediaFsAddr;
                }
            }
            scsi.attachTarget(
                freeTarget,
                VirtioScsiDevice.TargetKind.FLOPPY,
                nb,
                "OC Floppy Drive ",
                volLabel,
                true,
                flushEventNow);
            ScsiTargetBinding newBinding = new ScsiTargetBinding(
                freeTarget,
                VirtioScsiDevice.TargetKind.FLOPPY,
                dd.driveAddr,
                false,
                attachedFsAddr,
                null,
                0L,
                0L,
                volLabel,
                "OC Floppy Drive ",
                nb != null ? VmSnapshotStore.BackingKind.FLOPPY : VmSnapshotStore.BackingKind.EMPTY,
                ro);
            newBinding.failedFsComponentAddr = failedFsAddr;
            setScsiTargetBinding(freeTarget, newBinding);
            changed = true;
        }

        // Attach newly connected standalone floppy filesystems (not inside a disk_drive, optical/HDD SCSI, tmpfs,
        // or boot VirtIO-Blk HDD).
        Set<String> boundOtherScsiFsAddrs = new HashSet<String>();
        if (claimedOpticalFsAddrs != null) {
            boundOtherScsiFsAddrs.addAll(claimedOpticalFsAddrs);
        }
        for (int t = VirtioScsiDevice.OPTICAL_TARGET_START; t <= VirtioScsiDevice.OPTICAL_TARGET_END; t++) {
            ScsiTargetBinding b = scsiTargetBindings[t];
            if (b != null && b.fsComponentAddr != null) {
                boundOtherScsiFsAddrs.add(b.fsComponentAddr);
            }
        }
        for (int t = VirtioScsiDevice.HDD_TARGET_START; t <= VirtioScsiDevice.HDD_TARGET_END; t++) {
            ScsiTargetBinding b = scsiTargetBindings[t];
            if (b != null && b.fsComponentAddr != null) {
                boundOtherScsiFsAddrs.add(b.fsComponentAddr);
            }
        }
        List<String> allFs = findComponentsOfType("filesystem");
        for (int i = 0; i < allFs.size(); i++) {
            String fsAddr = allFs.get(i);
            if (fsAddr == null || fsAddr.equals(tmpAddr)
                || claimedFloppyFsAddrs.contains(fsAddr)
                || boundStandaloneFsAddrs.contains(fsAddr)
                || isBootVirtioBlkComponentAddr(fsAddr)
                || boundOtherScsiFsAddrs.contains(fsAddr)) {
                continue;
            }
            li.cil.oc.api.fs.FileSystem directFs = tryGetDirectFileSystem(fsAddr);
            BootFsView view = createBootFsViewOnServerThread(fsAddr, directFs, null);
            if (!isEligibleOcFloppy(view, tmpAddr)) {
                continue;
            }
            int freeTarget = scsi
                .findFreeTarget(VirtioScsiDevice.FLOPPY_TARGET_START, VirtioScsiDevice.FLOPPY_TARGET_END);
            if (freeTarget < 0) {
                break;
            }
            boolean ro = safeIsReadOnly(directFs);
            String rawLabel = tryGetComponentLabel(fsAddr);
            String volLabel = (rawLabel != null && !rawLabel.trim()
                .isEmpty()) ? rawLabel : "OC FLOPPY";
            try {
                OcFloppyBlockBackend nb = new OcFloppyBlockBackend(directFs, volLabel, ro);
                scsi.attachTarget(
                    freeTarget,
                    VirtioScsiDevice.TargetKind.FLOPPY,
                    nb,
                    "OC Floppy Drive ",
                    volLabel,
                    true,
                    flushEventNow);
                setScsiTargetBinding(
                    freeTarget,
                    new ScsiTargetBinding(
                        freeTarget,
                        VirtioScsiDevice.TargetKind.FLOPPY,
                        null,
                        false,
                        fsAddr,
                        null,
                        0L,
                        0L,
                        volLabel,
                        "OC Floppy Drive ",
                        VmSnapshotStore.BackingKind.FLOPPY,
                        ro));
                changed = true;
            } catch (IOException e) {
                logThrottledStorageWarn(
                    "floppy-standalone:" + fsAddr,
                    "Failed to attach standalone OC floppy {}: {}",
                    fsAddr,
                    e.getMessage());
            }
        }
        return changed;
    }

    private boolean syncHotplugHddTargetsOnServerThread(VirtioScsiDevice scsi, Set<String> claimedOpticalFsAddrs,
        boolean flushEventNow) {
        boolean changed = false;
        String tmpAddr = machine.tmpAddress();
        Set<String> boundHddAddrs = new HashSet<String>();
        Set<String> boundHddPaths = copyBootVirtioBlkHostPaths();
        if (claimedOpticalFsAddrs != null) {
            boundHddAddrs.addAll(claimedOpticalFsAddrs);
        }

        // Exclude filesystems already bound on optical/floppy SCSI targets (0..15) so mounted floppies
        // are never double-attached as HDDs and incur zero steady-state stat()/getLabel churn.
        for (int t = VirtioScsiDevice.OPTICAL_TARGET_START; t <= VirtioScsiDevice.FLOPPY_TARGET_END; t++) {
            ScsiTargetBinding b = scsiTargetBindings[t];
            if (b != null && b.fsComponentAddr != null) {
                boundHddAddrs.add(b.fsComponentAddr);
            }
        }

        // 1. Detect hot-removed external HDDs on targets 16..23.
        for (int t = VirtioScsiDevice.HDD_TARGET_START; t <= VirtioScsiDevice.HDD_TARGET_END; t++) {
            ScsiTargetBinding b = scsiTargetBindings[t];
            if (b == null) {
                continue;
            }
            Component existingComp = (b.fsComponentAddr != null) ? findVisibleComponent(b.fsComponentAddr) : null;
            boolean gone = (existingComp == null);
            if (!gone) {
                Object existingRaid = OcRaidHelper.unwrapRaidFromComponent(existingComp);
                if (existingRaid != null) {
                    OcRaidHelper.RaidDescriptor desc = OcRaidHelper.describeRaid(existingRaid);
                    if (desc != null && !desc.ready) {
                        gone = true;
                    }
                }
            }
            if (gone) {
                syncUsbMirrorBeforeBackendClose(t, null, null, true);
                VirtioBlockDevice.BlockBackend old = scsi.detachTarget(t, true, flushEventNow);
                flushBackend(old, true);
                closeBackendQuietly(old);
                setScsiTargetBinding(t, null);
                changed = true;
            } else {
                boundHddAddrs.add(b.fsComponentAddr);
                if (b.hostPath != null) {
                    boundHddPaths.add(b.hostPath);
                }
            }
        }

        // Avoid opening/creating/fsyncing any .svhd or raw image when all external HDD SCSI slots (16..23) are full!
        if (scsi.findFreeTarget(VirtioScsiDevice.HDD_TARGET_START, VirtioScsiDevice.HDD_TARGET_END) < 0) {
            return changed;
        }

        // 2. Detect newly hot-added managed OC HDD filesystems (>= 1 MiB or explicit raw .img).
        List<String> allFs = findComponentsOfType("filesystem");
        for (int i = 0; i < allFs.size(); i++) {
            int freeTarget = scsi.findFreeTarget(VirtioScsiDevice.HDD_TARGET_START, VirtioScsiDevice.HDD_TARGET_END);
            if (freeTarget < 0) {
                break;
            }
            String fsAddr = allFs.get(i);
            if (fsAddr == null || fsAddr.equals(tmpAddr)
                || isBootVirtioBlkComponentAddr(fsAddr)
                || boundHddAddrs.contains(fsAddr)
                || TileEntityDataDownloader.isTargetUuidDownloading(fsAddr)) {
                continue;
            }
            li.cil.oc.api.fs.FileSystem directFs = tryGetDirectFileSystem(fsAddr);
            if (directFs == null || unwrapIsoFile(directFs) != null || isVolatileMemoryFs(directFs)) {
                continue;
            }
            Component fsComp = findVisibleComponent(fsAddr);
            Object raidHost = OcRaidHelper.unwrapRaidFromComponent(fsComp);
            boolean isRaid = raidHost != null;
            if (isRaid) {
                OcRaidHelper.RaidDescriptor desc = OcRaidHelper.describeRaid(raidHost);
                if (desc != null && !desc.ready) {
                    continue;
                }
            }
            boolean readOnlyFs = safeIsReadOnly(directFs);
            File hostDir = tryGetHostDirectory(directFs, false);
            if (hostDir == null) {
                continue;
            }

            VirtioBlockDevice.BlockBackend backend = null;
            VmSnapshotStore.BackingKind backingKind = null;
            String hostPathKey = null;
            String label = null;

            if (hostDir.isDirectory()) {
                for (int r = 0; r < LINUX_ROOTFS_PATHS.length; r++) {
                    String rel = LINUX_ROOTFS_PATHS[r].startsWith("/") ? LINUX_ROOTFS_PATHS[r].substring(1)
                        : LINUX_ROOTFS_PATHS[r];
                    File imgFile = new File(hostDir, rel);
                    if (imgFile.isFile() && imgFile.length() >= VirtioBlockDevice.SECTOR_SIZE) {
                        String key = canonicalOrAbsPath(imgFile);
                        if (!boundHddPaths.contains(key)) {
                            try {
                                backend = new VirtioBlockDevice.FileBlockBackend(imgFile, readOnlyFs);
                                backingKind = VmSnapshotStore.BackingKind.HDD_RAW;
                                hostPathKey = key;
                                label = imgFile.getName();
                                break;
                            } catch (IOException e) {
                                logThrottledStorageWarn(
                                    "hdd-raw:" + key,
                                    "Failed to hot-attach raw HDD image {} for filesystem {}: {}",
                                    imgFile,
                                    fsAddr,
                                    e.getMessage());
                            }
                        }
                    }
                }
            }

            if (backend == null) {
                long capacity = OcRaidHelper.resolveEffectiveCapacityBytes(fsComp, safeSpaceTotal(directFs));
                if (capacity >= MIN_AUTO_HDD_BYTES && capacity <= SparseDiskBlockBackend.MAX_CAPACITY_BYTES) {
                    long sectorAlignedBytes = (capacity / VirtioBlockDevice.SECTOR_SIZE)
                        * VirtioBlockDevice.SECTOR_SIZE;
                    File svhdFile = resolveSparseHddFile(hostDir, fsAddr);
                    boolean canOpenSparse = svhdFile != null && sectorAlignedBytes >= VirtioBlockDevice.SECTOR_SIZE
                        && (!readOnlyFs || (svhdFile.isFile() && svhdFile.length() > 0L));
                    if (canOpenSparse) {
                        String key = canonicalOrAbsPath(svhdFile);
                        if (!boundHddPaths.contains(key)) {
                            try {
                                SparseDiskBlockBackend sparseBackend = new SparseDiskBlockBackend(
                                    svhdFile,
                                    sectorAlignedBytes,
                                    readOnlyFs);
                                if (!readOnlyFs) {
                                    autoHealGptOnOpen(sparseBackend, svhdFile, fsAddr);
                                }
                                backend = sparseBackend;
                                backingKind = VmSnapshotStore.BackingKind.HDD_SVHD;
                                hostPathKey = key;
                            } catch (IOException e) {
                                logThrottledStorageWarn(
                                    "hdd-svhd:" + key,
                                    "Failed to hot-attach sparse HDD {} for filesystem {}: {}",
                                    svhdFile,
                                    fsAddr,
                                    e.getMessage());
                            }
                        }
                    }
                }
            }

            if (backend == null) {
                continue;
            }
            if (label == null) {
                label = formatHddDriveLabel(fsAddr, tryGetComponentLabel(fsAddr), isRaid ? "OC-RAID" : "OC-HDD");
            }
            File hf = (hostPathKey != null) ? new File(hostPathKey) : null;
            scsi.attachTarget(
                freeTarget,
                VirtioScsiDevice.TargetKind.HDD,
                backend,
                "OC External HDD ",
                label,
                true,
                flushEventNow);
            setScsiTargetBinding(
                freeTarget,
                new ScsiTargetBinding(
                    freeTarget,
                    VirtioScsiDevice.TargetKind.HDD,
                    null,
                    false,
                    fsAddr,
                    hostPathKey,
                    hf != null && hf.isFile() ? hf.length() : 0L,
                    hf != null && hf.isFile() ? hf.lastModified() : 0L,
                    label,
                    "OC External HDD ",
                    backingKind,
                    backend.isReadOnly()));
            boundHddAddrs.add(fsAddr);
            if (hostPathKey != null) {
                boundHddPaths.add(hostPathKey);
            }
            changed = true;
        }

        // 3. Detect newly hot-added unmanaged OC "drive" components.
        if (scsi.findFreeTarget(VirtioScsiDevice.HDD_TARGET_START, VirtioScsiDevice.HDD_TARGET_END) < 0) {
            return changed;
        }
        List<String> driveAddrs = findComponentsOfType("drive");
        for (int i = 0; i < driveAddrs.size(); i++) {
            int freeTarget = scsi.findFreeTarget(VirtioScsiDevice.HDD_TARGET_START, VirtioScsiDevice.HDD_TARGET_END);
            if (freeTarget < 0) {
                break;
            }
            String driveAddr = driveAddrs.get(i);
            if (driveAddr == null || isBootVirtioBlkComponentAddr(driveAddr)
                || boundHddAddrs.contains(driveAddr)) {
                continue;
            }
            Component comp = findVisibleComponent(driveAddr);
            if (comp == null || comp.host() == null) {
                continue;
            }
            VirtioBlockDevice.BlockBackend backend = tryCreateUnmanagedDriveBackend(comp.host());
            if (backend == null) {
                continue;
            }
            String label = formatHddDriveLabel(driveAddr, tryGetComponentLabel(driveAddr), "OC-Drive");
            String savePathKey = null;
            if (backend instanceof UnmanagedOcDriveBackend) {
                File sp = ((UnmanagedOcDriveBackend) backend).getSavePath();
                if (sp != null) {
                    savePathKey = canonicalOrAbsPath(sp);
                }
            }
            scsi.attachTarget(
                freeTarget,
                VirtioScsiDevice.TargetKind.HDD,
                backend,
                "OC External HDD ",
                label,
                true,
                flushEventNow);
            setScsiTargetBinding(
                freeTarget,
                new ScsiTargetBinding(
                    freeTarget,
                    VirtioScsiDevice.TargetKind.HDD,
                    null,
                    false,
                    driveAddr,
                    savePathKey,
                    0L,
                    0L,
                    label,
                    "OC External HDD ",
                    VmSnapshotStore.BackingKind.UNMANAGED_DRIVE,
                    backend.isReadOnly()));
            boundHddAddrs.add(driveAddr);
            changed = true;
        }

        return changed;
    }

    private static boolean equalsNullableStr(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static void closeBackendQuietly(VirtioBlockDevice.BlockBackend b) {
        closeBackendQuietly(b, true);
    }

    private static void closeBackendQuietly(VirtioBlockDevice.BlockBackend b, boolean syncDiskClose) {
        if (b != null) {
            try {
                if (!syncDiskClose && b instanceof SparseDiskBlockBackend) {
                    ((SparseDiskBlockBackend) b).closeAsync();
                } else {
                    b.close();
                }
            } catch (IOException ignored) {}
        }
    }

    private static void closeInitialScsiTargetsQuietly(List<InitialScsiTarget> targets) {
        if (targets == null) {
            return;
        }
        for (int i = 0; i < targets.size(); i++) {
            InitialScsiTarget t = targets.get(i);
            if (t != null && t.backend != null) {
                closeBackendQuietly(t.backend);
            }
        }
    }

    private static void closeBackendsQuietly(List<VirtioBlockDevice.BlockBackend> backends) {
        if (backends == null) {
            return;
        }
        for (int i = 0; i < backends.size(); i++) {
            VirtioBlockDevice.BlockBackend b = backends.get(i);
            if (b != null) {
                try {
                    b.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private static byte[] toBytes(Object raw) {
        if (raw instanceof byte[]) {
            return (byte[]) raw;
        }
        if (raw instanceof String) {
            return ((String) raw).getBytes(StandardCharsets.ISO_8859_1);
        }
        return null;
    }

    private ExecutionResult handleEcall() {
        long sysno = cpu.getReg(RiscVCpu.REG_A7);
        long a0 = cpu.getReg(RiscVCpu.REG_A0);
        long a1 = cpu.getReg(RiscVCpu.REG_A1);
        long a2 = cpu.getReg(RiscVCpu.REG_A2);
        long a3 = cpu.getReg(RiscVCpu.REG_A3);
        long a4 = cpu.getReg(RiscVCpu.REG_A4);
        long a5 = cpu.getReg(RiscVCpu.REG_A5);

        if (sysno == SyscallNumbers.SYS_SHUTDOWN) {
            cpu.advancePcAfterEcall();
            return new ExecutionResult.Shutdown(a0 != 0L);
        }
        if (sysno == SyscallNumbers.SYS_CRASH) {
            String msg;
            try {
                msg = (a1 > 0L) ? readGuestString(a0, a1) : "crash requested by guest";
            } catch (TrapException e) {
                msg = "crash requested by guest (unreadable message)";
            }
            cpu.advancePcAfterEcall();
            return new ExecutionResult.Error(msg);
        }
        if (sysno == SyscallNumbers.SYS_SLEEP) {
            int ticks = (a0 <= 0L) ? 0 : (int) Math.min(a0, Integer.MAX_VALUE);
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_OK);
            cpu.advancePcAfterEcall();
            return new ExecutionResult.Sleep(ticks);
        }
        if (sysno == SyscallNumbers.SYS_UPTIME) {
            cpu.setReg(RiscVCpu.REG_A0, (long) (machine.upTime() * 1000.0));
            cpu.setReg(RiscVCpu.REG_A1, machine.worldTime());
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_MEMORY_INFO) {
            cpu.setReg(
                RiscVCpu.REG_A0,
                cpu.getRam()
                    .getSizeBytes());
            cpu.setReg(
                RiscVCpu.REG_A1,
                cpu.getRam()
                    .getBaseAddress());
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_ADDRESS) {
            Node node = machine.node();
            String addr = (node != null) ? node.address() : null;
            if (addr == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
            } else {
                writeGuestBytesResult(addr.getBytes(StandardCharsets.UTF_8), a0, a1);
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_TMP_ADDRESS) {
            String tmp = machine.tmpAddress();
            if (tmp == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
            } else {
                writeGuestBytesResult(tmp.getBytes(StandardCharsets.UTF_8), a0, a1);
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_BEEP) {
            short freq = (short) Math.max(20L, Math.min(2000L, a0));
            short dur = (short) Math.max(10L, Math.min(5000L, a1));
            machine.beep(freq, dur);
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_OK);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_BEEP_PATTERN) {
            try {
                String pattern = readGuestString(a0, a1);
                if (pattern.length() > 64) {
                    pattern = pattern.substring(0, 64);
                }
                machine.beep(pattern);
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_OK);
            } catch (TrapException e) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_ENERGY) {
            Node node = machine.node();
            if (node instanceof Connector) {
                Connector conn = (Connector) node;
                cpu.setReg(RiscVCpu.REG_A0, (long) conn.globalBuffer());
                cpu.setReg(RiscVCpu.REG_A1, (long) conn.globalBufferSize());
            } else {
                cpu.setReg(RiscVCpu.REG_A0, 0L);
                cpu.setReg(RiscVCpu.REG_A1, 0L);
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_DEBUG_LOG) {
            try {
                String msg = readGuestString(a0, a1);
                if (OcRiscVConfig.enableDebugLogging) {
                    OcRiscVMod.LOG.info("[RISC-V] {}", msg);
                }
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_OK);
            } catch (TrapException e) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_PULL_SIGNAL) {
            return handlePullSignal(a0, a1, a2);
        }
        if (sysno == SyscallNumbers.SYS_PUSH_SIGNAL) {
            return handlePushSignal(a0, a1, a2, a3);
        }
        if (sysno == SyscallNumbers.SYS_COMPONENT_LIST) {
            handleComponentList(a0, a1, a2, a3, a4);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_COMPONENT_TYPE) {
            handleComponentType(a0, a1, a2, a3);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_COMPONENT_SLOT) {
            handleComponentSlot(a0, a1);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_COMPONENT_METHODS) {
            handleComponentMethods(a0, a1, a2, a3);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_COMPONENT_DOC) {
            handleComponentDoc(a0, a1, a2, a3, a4, a5);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_COMPONENT_INVOKE) {
            return handleComponentInvoke(a0);
        }
        if (sysno == SyscallNumbers.SYS_VALUE_INVOKE) {
            return handleValueInvoke((int) a0, a1, a2, a3);
        }
        if (sysno == SyscallNumbers.SYS_RESULT_READ) {
            if (pendingOverflowResult == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
            } else {
                byte[] buf = pendingOverflowResult;
                long rc = writeGuestBytesResult(buf, a0, a1);
                if (rc >= 0L) {
                    pendingOverflowResult = null;
                    bufferedSignal = null;
                }
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_VALUE_DISPOSE) {
            Value removed = valueHandles.remove((int) a0);
            if (removed == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_HANDLE);
            } else if (isOnOwnHartDaemonThread()) {
                this.pendingSync = PendingSync.valueDispose(removed);
                return new ExecutionResult.SynchronizedCall();
            } else {
                try {
                    removed.dispose(machine);
                } catch (Throwable ignored) {}
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_OK);
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_VALUE_METHODS) {
            handleValueMethods((int) a0, a1, a2);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_BOOT_LINUX) {
            return handleBootLinuxSyscall(a0);
        }

        cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_SYSCALL);
        cpu.advancePcAfterEcall();
        return null;
    }

    /**
     * {@code SYS_BOOT_LINUX(a0 = &oc_linux_boot_req)}.
     *
     * <pre>
     * struct oc_linux_boot_req {
     *     uint64_t kernel_ptr;
     *     uint64_t kernel_len;
     *     uint64_t initrd_ptr;
     *     uint64_t initrd_len;
     *     uint64_t cmdline_ptr;
     *     uint64_t cmdline_len;
     * };
     * </pre>
     */
    private ExecutionResult handleBootLinuxSyscall(long reqPtr) {
        try {
            RamMemory ram = cpu.getRam();
            long kernelPtr = ram.read64(reqPtr);
            long kernelLen = ram.read64(reqPtr + 8L);
            long initrdPtr = ram.read64(reqPtr + 16L);
            long initrdLen = ram.read64(reqPtr + 24L);
            long cmdlinePtr = ram.read64(reqPtr + 32L);
            long cmdlineLen = ram.read64(reqPtr + 40L);

            if (kernelLen <= 0L || kernelLen > ram.getSizeBytes()
                || kernelLen > (long) Integer.MAX_VALUE
                || initrdLen < 0L
                || initrdLen > ram.getSizeBytes()
                || initrdLen > (long) Integer.MAX_VALUE
                || cmdlineLen < 0L
                || cmdlineLen > MAX_CMDLINE_LEN) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
                cpu.advancePcAfterEcall();
                return null;
            }

            byte[] kernelBytes = ram.readBytes(kernelPtr, (int) kernelLen);
            byte[] initrdBytes = (initrdPtr != 0L && initrdLen > 0L) ? ram.readBytes(initrdPtr, (int) initrdLen) : null;
            String cmdline = (cmdlinePtr != 0L && cmdlineLen > 0L) ? readGuestString(cmdlinePtr, cmdlineLen) : null;

            OcInternetAccessPolicy netPolicy = createInternetAccessPolicy();
            OcInternetAccessPolicy activeNetPolicy = netPolicy.isNetworkingEnabled() ? netPolicy : null;
            LinuxBootLoader.BootConfig cfg = new LinuxBootLoader.BootConfig(
                kernelBytes,
                initrdBytes,
                cmdline,
                virtioBlocks.size(),
                activeNetPolicy != null);
            activateLinuxBoot(
                cfg,
                null,
                null,
                Collections.<InitialScsiTarget>emptyList(),
                activeNetPolicy,
                hasAnyGpuForT4() ? findAttachedScreenT4() : null);
            return null;
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
            cpu.advancePcAfterEcall();
            return null;
        } catch (IllegalArgumentException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
            cpu.advancePcAfterEcall();
            return null;
        }
    }

    private ExecutionResult handlePullSignal(long timeoutTicks, long outPtr, long outCap) {
        Signal sig = (bufferedSignal != null) ? bufferedSignal : machine.popSignal();
        if (sig != null) {
            deliverSignal(sig, outPtr, outCap);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (timeoutTicks == 0L) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SIGNAL);
            cpu.advancePcAfterEcall();
            return null;
        }

        waitingForSignal = true;
        waitOutPtr = outPtr;
        waitOutCap = outCap;
        if (timeoutTicks < 0L) {
            waitDeadlineWorldTime = Long.MAX_VALUE;
            return new ExecutionResult.Sleep(Integer.MAX_VALUE);
        }
        waitDeadlineWorldTime = machine.worldTime() + timeoutTicks;
        int sleepTicks = (int) Math.min(timeoutTicks, Integer.MAX_VALUE);
        return new ExecutionResult.Sleep(sleepTicks);
    }

    private ExecutionResult resumePullSignalWait() {
        Signal sig = (bufferedSignal != null) ? bufferedSignal : machine.popSignal();
        if (sig != null) {
            waitingForSignal = false;
            deliverSignal(sig, waitOutPtr, waitOutCap);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (waitDeadlineWorldTime == Long.MAX_VALUE) {
            return new ExecutionResult.Sleep(Integer.MAX_VALUE);
        }
        long remaining = waitDeadlineWorldTime - machine.worldTime();
        if (remaining <= 0L) {
            waitingForSignal = false;
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SIGNAL);
            cpu.advancePcAfterEcall();
            return null;
        }
        return new ExecutionResult.Sleep((int) Math.min(remaining, Integer.MAX_VALUE));
    }

    private void deliverSignal(Signal sig, long outPtr, long outCap) {
        Object[] rawArgs = sig.args();
        int argLen = (rawArgs == null) ? 0 : rawArgs.length;
        Object[] tuple = new Object[1 + argLen];
        tuple[0] = sig.name();
        if (argLen > 0) {
            System.arraycopy(rawArgs, 0, tuple, 1, argLen);
        }
        byte[] encoded = OcValueCodec.encodeTuple(tuple, this);
        long rc = writeGuestBytesResult(encoded, outPtr, outCap);
        if (rc >= 0L) {
            bufferedSignal = null;
        } else if (rc == SyscallNumbers.ERR_BUFFER_TOO_SMALL) {
            bufferedSignal = sig;
        }
    }

    private ExecutionResult handlePushSignal(long namePtr, long nameLen, long argsPtr, long argsLen) {
        try {
            String name = readGuestString(namePtr, nameLen);
            Object[] args;
            if (argsLen > 0L) {
                if (argsLen > MAX_INVOKE_ARGS_LEN) {
                    cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
                    cpu.advancePcAfterEcall();
                    return null;
                }
                byte[] argBytes = cpu.getRam()
                    .readBytes(argsPtr, (int) argsLen);
                args = OcValueCodec.normalizeForOcArguments(OcValueCodec.decodeTuple(argBytes, this));
            } else {
                args = new Object[0];
            }
            if (isOnOwnHartDaemonThread()) {
                // Never call machine.signal() -> synchronized(machine.state) from a hart daemon thread (RC2).
                this.pendingSync = PendingSync.pushSignal(name, args);
                return new ExecutionResult.SynchronizedCall();
            }
            boolean queued = machine.signal(name, args);
            cpu.setReg(RiscVCpu.REG_A0, queued ? SyscallNumbers.ERR_OK : SyscallNumbers.ERR_QUEUE_FULL);
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
        } catch (IllegalArgumentException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
        }
        cpu.advancePcAfterEcall();
        return null;
    }

    private void handleComponentList(long filterPtr, long filterLen, long exactFlag, long outPtr, long outCap) {
        try {
            String filter = (filterLen > 0L) ? readGuestString(filterPtr, filterLen) : null;
            boolean exact = exactFlag != 0L;
            Map<String, String> components = machine.components();
            Map<String, String> filtered = new LinkedHashMap<String, String>();
            if (components != null) {
                synchronized (components) {
                    for (Map.Entry<String, String> entry : components.entrySet()) {
                        String type = entry.getValue();
                        if (filter == null || (exact ? filter.equals(type) : (type != null && type.contains(filter)))) {
                            filtered.put(entry.getKey(), type);
                        }
                    }
                }
            }
            byte[] encoded = OcValueCodec.encodeSingle(filtered, this);
            writeGuestBytesResult(encoded, outPtr, outCap);
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
        }
    }

    private void handleComponentType(long addrPtr, long addrLen, long outPtr, long outCap) {
        try {
            String addr = readGuestString(addrPtr, addrLen);
            Map<String, String> components = machine.components();
            String type = null;
            if (components != null) {
                synchronized (components) {
                    type = components.get(addr);
                }
            }
            if (type == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
                return;
            }
            writeGuestBytesResult(type.getBytes(StandardCharsets.UTF_8), outPtr, outCap);
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
        }
    }

    private void handleComponentSlot(long addrPtr, long addrLen) {
        try {
            String addr = readGuestString(addrPtr, addrLen);
            Map<String, String> components = machine.components();
            boolean exists = false;
            if (components != null) {
                synchronized (components) {
                    exists = components.containsKey(addr);
                }
            }
            if (!exists) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
                return;
            }
            cpu.setReg(
                RiscVCpu.REG_A0,
                (long) machine.host()
                    .componentSlot(addr));
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
        }
    }

    private void handleComponentMethods(long addrPtr, long addrLen, long outPtr, long outCap) {
        try {
            String addr = readGuestString(addrPtr, addrLen);
            Component comp = findVisibleComponent(addr);
            if (comp == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
                return;
            }
            Map<String, Callback> methods = machine.methods(comp.host());
            writeMethodsMap(methods, outPtr, outCap);
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
        }
    }

    private void handleValueMethods(int handleId, long outPtr, long outCap) {
        Value val = valueHandles.get(handleId);
        if (val == null) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_HANDLE);
            return;
        }
        Map<String, Callback> methods = machine.methods(val);
        writeMethodsMap(methods, outPtr, outCap);
    }

    private void writeMethodsMap(Map<String, Callback> methods, long outPtr, long outCap) {
        Map<String, Integer> encodedMap = new LinkedHashMap<String, Integer>();
        if (methods != null) {
            for (Map.Entry<String, Callback> entry : methods.entrySet()) {
                Callback cb = entry.getValue();
                int flags = 0;
                if (cb != null) {
                    if (cb.direct()) flags |= 1;
                    if (cb.getter()) flags |= 2;
                    if (cb.setter()) flags |= 4;
                }
                encodedMap.put(entry.getKey(), Integer.valueOf(flags));
            }
        }
        byte[] encoded = OcValueCodec.encodeSingle(encodedMap, this);
        writeGuestBytesResult(encoded, outPtr, outCap);
    }

    private void handleComponentDoc(long addrPtr, long addrLen, long methodPtr, long methodLen, long outPtr,
        long outCap) {
        try {
            String addr = readGuestString(addrPtr, addrLen);
            String method = readGuestString(methodPtr, methodLen);
            Component comp = findVisibleComponent(addr);
            if (comp == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
                return;
            }
            Map<String, Callback> methods = machine.methods(comp.host());
            Callback cb = (methods != null) ? methods.get(method) : null;
            if (cb == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_METHOD);
                return;
            }
            String doc = (cb.doc() != null) ? cb.doc() : "";
            writeGuestBytesResult(doc.getBytes(StandardCharsets.UTF_8), outPtr, outCap);
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
        }
    }

    /**
     * {@code SYS_COMPONENT_INVOKE(a0 = &oc_invoke_req)}.
     *
     * <pre>
     * struct oc_invoke_req {
     *     uint64_t addr_ptr;
     *     uint64_t addr_len;
     *     uint64_t method_ptr;
     *     uint64_t method_len;
     *     uint64_t args_ptr;
     *     uint64_t args_len;
     *     uint64_t out_ptr;
     *     uint64_t out_cap;
     * };
     * </pre>
     */
    private ExecutionResult handleComponentInvoke(long reqPtr) {
        try {
            RamMemory ram = cpu.getRam();
            long addrPtr = ram.read64(reqPtr);
            long addrLen = ram.read64(reqPtr + 8L);
            long methodPtr = ram.read64(reqPtr + 16L);
            long methodLen = ram.read64(reqPtr + 24L);
            long argsPtr = ram.read64(reqPtr + 32L);
            long argsLen = ram.read64(reqPtr + 40L);
            long outPtr = ram.read64(reqPtr + 48L);
            long outCap = ram.read64(reqPtr + 56L);

            String addr = readGuestString(addrPtr, addrLen);
            String method = readGuestString(methodPtr, methodLen);
            Object[] args = OcValueCodec.normalizeForOcArguments(decodeGuestArgs(argsPtr, argsLen));

            Component comp = findVisibleComponent(addr);
            if (comp == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
                cpu.advancePcAfterEcall();
                return null;
            }
            Map<String, Callback> methods = machine.methods(comp.host());
            Callback cb = (methods != null) ? methods.get(method) : null;
            if (cb == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_METHOD);
                cpu.advancePcAfterEcall();
                return null;
            }

            if (cb.direct() && !isOnOwnHartDaemonThread()) {
                try {
                    Object[] result = machine.invoke(addr, method, args);
                    finishInvokeResult(result, null, outPtr, outCap);
                    cpu.advancePcAfterEcall();
                    return null;
                } catch (LimitReachedException limit) {
                    // Direct call budget exhausted for this tick; fall back to synchronized call.
                } catch (Throwable t) {
                    finishInvokeResult(null, t, outPtr, outCap);
                    cpu.advancePcAfterEcall();
                    return null;
                }
            }

            this.pendingSync = PendingSync.componentInvoke(addr, method, args, outPtr, outCap);
            return new ExecutionResult.SynchronizedCall();
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
            cpu.advancePcAfterEcall();
            return null;
        } catch (IllegalArgumentException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
            cpu.advancePcAfterEcall();
            return null;
        }
    }

    /**
     * {@code SYS_VALUE_INVOKE(a0 = handleId, a1 = methodPtr, a2 = methodLen, a3 = &oc_io_desc)}.
     *
     * <pre>
     * struct oc_io_desc {
     *     uint64_t args_ptr;
     *     uint64_t args_len;
     *     uint64_t out_ptr;
     *     uint64_t out_cap;
     * };
     * </pre>
     */
    private ExecutionResult handleValueInvoke(int handleId, long methodPtr, long methodLen, long ioDescPtr) {
        Value val = valueHandles.get(handleId);
        if (val == null) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_HANDLE);
            cpu.advancePcAfterEcall();
            return null;
        }
        try {
            RamMemory ram = cpu.getRam();
            String method = readGuestString(methodPtr, methodLen);
            long argsPtr = ram.read64(ioDescPtr);
            long argsLen = ram.read64(ioDescPtr + 8L);
            long outPtr = ram.read64(ioDescPtr + 16L);
            long outCap = ram.read64(ioDescPtr + 24L);

            Object[] args = OcValueCodec.normalizeForOcArguments(decodeGuestArgs(argsPtr, argsLen));

            Map<String, Callback> methods = machine.methods(val);
            Callback cb = (methods != null) ? methods.get(method) : null;
            if (cb == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_METHOD);
                cpu.advancePcAfterEcall();
                return null;
            }

            if (cb.direct() && !isOnOwnHartDaemonThread()) {
                try {
                    Object[] result = machine.invoke(val, method, args);
                    finishInvokeResult(result, null, outPtr, outCap);
                    cpu.advancePcAfterEcall();
                    return null;
                } catch (LimitReachedException limit) {
                    // Fall back to synchronized call on server thread.
                } catch (Throwable t) {
                    finishInvokeResult(null, t, outPtr, outCap);
                    cpu.advancePcAfterEcall();
                    return null;
                }
            }

            this.pendingSync = PendingSync.valueInvoke(val, method, args, outPtr, outCap);
            return new ExecutionResult.SynchronizedCall();
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
            cpu.advancePcAfterEcall();
            return null;
        } catch (IllegalArgumentException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
            cpu.advancePcAfterEcall();
            return null;
        }
    }

    private void finishInvokeResult(Object[] result, Throwable error, long outPtr, long outCap) {
        if (error != null) {
            byte[] msgBytes = errorMessage(error).getBytes(StandardCharsets.UTF_8);
            if (outPtr != 0L && outCap > 0L) {
                int copyLen = (int) Math.min(msgBytes.length, outCap);
                try {
                    cpu.getRam()
                        .writeBytes(outPtr, msgBytes, 0, copyLen);
                } catch (TrapException ignored) {}
            }
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_CALL_FAILED);
            cpu.setReg(RiscVCpu.REG_A1, (long) msgBytes.length);
            return;
        }

        byte[] encoded = OcValueCodec.encodeTuple(result, this);
        writeGuestBytesResult(encoded, outPtr, outCap);
    }

    private Object[] decodeGuestArgs(long argsPtr, long argsLen) throws TrapException {
        if (argsLen < 0L || argsLen > MAX_INVOKE_ARGS_LEN) {
            throw new IllegalArgumentException("Invalid args length: " + argsLen);
        }
        if (argsLen == 0L) {
            return new Object[0];
        }
        byte[] raw = cpu.getRam()
            .readBytes(argsPtr, (int) argsLen);
        return OcValueCodec.decodeTuple(raw, this);
    }

    private String readGuestString(long ptr, long len) throws TrapException {
        if (len < 0L || len > MAX_STRING_ARG_LEN) {
            throw new TrapException(TrapException.CAUSE_LOAD_ACCESS_FAULT, ptr, "Invalid guest string length: " + len);
        }
        if (len == 0L) {
            return "";
        }
        byte[] bytes = cpu.getRam()
            .readBytes(ptr, (int) len);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private long writeGuestBytesResult(byte[] payload, long outPtr, long outCap) {
        if (outCap < 0L) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
            return SyscallNumbers.ERR_INVALID_ARG;
        }
        if ((long) payload.length > outCap) {
            pendingOverflowResult = payload;
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_BUFFER_TOO_SMALL);
            cpu.setReg(RiscVCpu.REG_A1, (long) payload.length);
            return SyscallNumbers.ERR_BUFFER_TOO_SMALL;
        }
        try {
            if (payload.length > 0) {
                cpu.getRam()
                    .writeBytes(outPtr, payload);
            }
            cpu.setReg(RiscVCpu.REG_A0, (long) payload.length);
            return (long) payload.length;
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
            return SyscallNumbers.ERR_FAULT;
        }
    }

    private Component findVisibleComponent(String address) {
        Node self = machine.node();
        if (self == null || self.network() == null || address == null) {
            return null;
        }
        Node target = self.network()
            .node(address);
        if (target instanceof Component) {
            Component comp = (Component) target;
            if (comp.canBeSeenFrom(self) || comp == self) {
                return comp;
            }
        }
        return null;
    }

    private static String errorMessage(Throwable t) {
        if (t == null) return "unknown error";
        Throwable cur = t;
        for (int depth = 0; depth < 8; depth++) {
            if (cur instanceof java.lang.reflect.InvocationTargetException) {
                Throwable target = ((java.lang.reflect.InvocationTargetException) cur).getTargetException();
                if (target != null && target != cur) {
                    cur = target;
                    continue;
                }
            }
            break;
        }
        if (cur.getMessage() != null && !cur.getMessage()
            .isEmpty()) {
            return cur.getMessage();
        }
        return cur.getClass()
            .getSimpleName();
    }

    @Override
    public int registerValue(Value value) {
        if (value == null || valueHandles.size() >= OcRiscVConfig.maxValueHandles) {
            return -1;
        }
        int id = nextValueHandleId++;
        valueHandles.put(Integer.valueOf(id), value);
        return id;
    }

    @Override
    public Value resolveValue(int handleId) {
        return valueHandles.get(Integer.valueOf(handleId));
    }

    private void disposeAllValues() {
        for (Value v : valueHandles.values()) {
            try {
                v.dispose(machine);
            } catch (Throwable ignored) {}
        }
        valueHandles.clear();
        nextValueHandleId = 1;
    }

    private boolean shouldWriteExternalSnapshot() {
        return pendingUnloadSnapshot || OcRiscVMod.isServerStopping();
    }

    private List<File> collectAttachedHostFiles() {
        List<File> files = new ArrayList<File>();
        for (int i = 0; i < virtioBlockMetas.size(); i++) {
            VmSnapshotStore.BlockSlotMeta m = virtioBlockMetas.get(i);
            if (m != null && m.hostPath != null && !m.hostPath.isEmpty()) {
                files.add(new File(m.hostPath));
            }
        }
        for (int t = 0; t < VirtioScsiDevice.MAX_TARGETS; t++) {
            ScsiTargetBinding b = scsiTargetBindings[t];
            if (b != null && b.hostPath != null && !b.hostPath.isEmpty()) {
                files.add(new File(b.hostPath));
            }
        }
        return files;
    }

    private String resolveMachineAddress() {
        if (machine == null) {
            return null;
        }
        try {
            Node n = machine.node();
            return (n != null) ? n.address() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void deleteExistingSnapshotForMachine() {
        String addr = resolveMachineAddress();
        if (addr == null || addr.isEmpty()) {
            return;
        }
        File dir = VmSnapshotStore.resolveSnapshotDirectory(collectAttachedHostFiles());
        if (dir == null) {
            return;
        }
        String fileName = VmSnapshotStore.buildSnapshotFileName(addr, addr);
        File f = VmSnapshotStore.resolveSafeSnapshotFile(dir, fileName);
        if (f != null && f.exists()) {
            VmSnapshotStore.deleteQuietly(f);
        }
    }

    private static VmSnapshotStore.BlockSlotMeta inferBlockSlotMeta(int slot, VirtioBlockDevice dev) {
        VirtioBlockDevice.BlockBackend b = (dev != null) ? dev.getBackend() : null;
        if (b instanceof SparseDiskBlockBackend) {
            SparseDiskBlockBackend sb = (SparseDiskBlockBackend) b;
            return new VmSnapshotStore.BlockSlotMeta(
                slot,
                VmSnapshotStore.BackingKind.HDD_SVHD,
                canonicalOrAbsPath(sb.getFile()),
                null,
                sb.getFile()
                    .getName(),
                sb.getSizeBytes(),
                sb.isReadOnly());
        }
        if (b instanceof VirtioBlockDevice.FileBlockBackend) {
            VirtioBlockDevice.FileBlockBackend fb = (VirtioBlockDevice.FileBlockBackend) b;
            VmSnapshotStore.BackingKind k = fb.isReadOnly() ? VmSnapshotStore.BackingKind.CDROM_ISO
                : VmSnapshotStore.BackingKind.HDD_RAW;
            return new VmSnapshotStore.BlockSlotMeta(
                slot,
                k,
                canonicalOrAbsPath(fb.getFile()),
                null,
                fb.getFile()
                    .getName(),
                fb.getSizeBytes(),
                fb.isReadOnly());
        }
        if (b instanceof OcFloppyBlockBackend) {
            OcFloppyBlockBackend fl = (OcFloppyBlockBackend) b;
            VmSnapshotStore.BlockSlotMeta m = new VmSnapshotStore.BlockSlotMeta(
                slot,
                VmSnapshotStore.BackingKind.FLOPPY,
                null,
                null,
                fl.getVolumeLabel(),
                fl.getSizeBytes(),
                fl.isReadOnly());
            m.hasInlineImage = true;
            return m;
        }
        if (b instanceof UnmanagedOcDriveBackend) {
            UnmanagedOcDriveBackend ub = (UnmanagedOcDriveBackend) b;
            File sp = ub.getSavePath();
            return new VmSnapshotStore.BlockSlotMeta(
                slot,
                VmSnapshotStore.BackingKind.UNMANAGED_DRIVE,
                sp != null ? canonicalOrAbsPath(sp) : null,
                null,
                "OC-Drive",
                ub.getSizeBytes(),
                ub.isReadOnly());
        }
        VmSnapshotStore.BlockSlotMeta mem = new VmSnapshotStore.BlockSlotMeta(
            slot,
            VmSnapshotStore.BackingKind.MEMORY_IMG,
            null,
            null,
            "mem-blk-" + slot,
            b != null ? b.getSizeBytes() : 0L,
            b == null || b.isReadOnly());
        mem.hasInlineImage = true;
        return mem;
    }

    private NBTTagCompound tryWriteExternalSnapshot() {
        String machineAddr = resolveMachineAddress();
        File snapDir = VmSnapshotStore.resolveSnapshotDirectory(collectAttachedHostFiles());
        if (snapDir == null) {
            OcRiscVMod.LOG.warn(
                "Cannot write external RISC-V VM snapshot for machine {}: snapshot directory could not be resolved.",
                machineAddr);
            return null;
        }
        File worldSaveDir = VmSnapshotStore.resolveWorldSaveDirectory(snapDir);
        String snapshotId = VmSnapshotStore.newSnapshotId();
        String fileName = VmSnapshotStore.buildSnapshotFileName(machineAddr, snapshotId);
        File targetFile = VmSnapshotStore.resolveSafeSnapshotFile(snapDir, fileName);
        if (targetFile == null) {
            OcRiscVMod.LOG.warn(
                "Cannot write external RISC-V VM snapshot for machine {}: unsafe snapshot filename '{}' in {}.",
                machineAddr,
                fileName,
                snapDir);
            return null;
        }

        NBTTagCompound meta = new NBTTagCompound();
        meta.setBoolean("initialized", initialized);
        meta.setBoolean("linuxMode", linuxMode);
        meta.setLong("installedMemoryBytes", installedMemoryBytes);
        meta.setBoolean("waitingForSignal", waitingForSignal);
        meta.setLong("waitDeadline", waitDeadlineWorldTime);
        meta.setLong("waitOutPtr", waitOutPtr);
        meta.setLong("waitOutCap", waitOutCap);
        meta.setBoolean("virtioConsoleLastTx", virtioConsoleLastTx);
        if (pendingOverflowResult != null) {
            meta.setByteArray("pendingOverflow", pendingOverflowResult);
        }

        NBTTagCompound cpuTag = new NBTTagCompound();
        cpu.saveStateWithoutRam(cpuTag);
        meta.setTag("cpu", cpuTag);
        meta.setInteger(VmSnapshotStore.NBT_SNAPSHOT_FORMAT_VERSION, VmSnapshotStore.SNAPSHOT_META_VERSION_V3);
        meta.setInteger(VmSnapshotStore.NBT_NUM_HARTS, this.numHarts);
        NBTTagList hartsList = new NBTTagList();
        RiscVCpu[] hartArr = this.harts;
        int hartCount = (hartArr != null) ? Math.min(this.numHarts, hartArr.length) : 1;
        for (int h = 0; h < hartCount; h++) {
            RiscVCpu hCpu = (hartArr != null) ? hartArr[h] : this.cpu;
            if (hCpu == null) {
                continue;
            }
            NBTTagCompound hTag = new NBTTagCompound();
            hTag.setInteger(VmSnapshotStore.NBT_HART_ID, h);
            int st;
            synchronized (hartLifecycleLock) {
                st = hartStates[h];
            }
            hTag.setInteger(VmSnapshotStore.NBT_HART_STATE, st);
            NBTTagCompound hCpuTag = new NBTTagCompound();
            hCpu.saveStateWithoutRam(hCpuTag);
            hTag.setTag(VmSnapshotStore.NBT_HART_CPU, hCpuTag);
            hartsList.appendTag(hTag);
        }
        meta.setTag(VmSnapshotStore.NBT_HARTS_LIST, hartsList);

        if (syscon != null) {
            NBTTagCompound sysconTag = new NBTTagCompound();
            syscon.save(sysconTag);
            meta.setTag("syscon", sysconTag);
        }
        if (clint != null) {
            NBTTagCompound clintTag = new NBTTagCompound();
            clint.save(clintTag);
            meta.setTag("clint", clintTag);
        }
        if (plic != null) {
            NBTTagCompound plicTag = new NBTTagCompound();
            plic.save(plicTag);
            meta.setTag("plic", plicTag);
        }
        if (uart != null) {
            NBTTagCompound uartTag = new NBTTagCompound();
            uart.save(uartTag);
            meta.setTag("uart", uartTag);
        }
        if (consoleBridge != null) {
            NBTTagCompound consoleTag = new NBTTagCompound();
            consoleBridge.save(consoleTag);
            meta.setTag("console", consoleTag);
        }
        if (virtioConsole != null) {
            NBTTagCompound vconTag = new NBTTagCompound();
            virtioConsole.save(vconTag);
            meta.setTag("virtioConsole", vconTag);
        }
        if (virtioNet != null) {
            NBTTagCompound netTag = new NBTTagCompound();
            virtioNet.save(netTag);
            meta.setTag("virtioNet", netTag);
        } else if (pendingVirtioNetState != null) {
            meta.setTag("virtioNet", pendingVirtioNetState.copy());
        }
        if (vmNetEndpoint != null) {
            NBTTagCompound epTag = new NBTTagCompound();
            vmNetEndpoint.save(epTag);
            meta.setTag("vmNetEndpoint", epTag);
        } else if (pendingVmNetEndpointState != null) {
            meta.setTag("vmNetEndpoint", pendingVmNetEndpointState.copy());
        }
        if (framebuffer != null) {
            framebuffer.snapshotVramToJava();
            meta.setBoolean("hasFramebuffer", true);
        }
        if (virtioInput != null) {
            meta.setBoolean("hasVirtioInput", true);
            NBTTagCompound vinpTag = new NBTTagCompound();
            virtioInput.save(vinpTag);
            meta.setTag("virtioInput", vinpTag);
        }
        if (virtioInputPointer != null) {
            meta.setBoolean(VmSnapshotStore.NBT_HAS_VIRTIO_INPUT_POINTER, true);
            NBTTagCompound vinpPtrTag = new NBTTagCompound();
            virtioInputPointer.save(vinpPtrTag);
            meta.setTag(VmSnapshotStore.NBT_VIRTIO_INPUT_POINTER, vinpPtrTag);
        }
        if (virtioGpu != null) {
            meta.setBoolean("hasVirtioGpu", true);
            NBTTagCompound vgpuTag = new NBTTagCompound();
            virtioGpu.save(vgpuTag);
            meta.setTag("virtioGpu", vgpuTag);
        }
        if (gfxAccel != null) {
            meta.setBoolean("hasGfxAccel", true);
            NBTTagCompound gfxTag = new NBTTagCompound();
            // Stream full Deflate-compressed frontBuffer/backBuffer in the external .ocsnap
            // payload (via VmSnapshotStore.GFX_ACCEL_INLINE_SLOT) instead of the 256 KiB NBT cap!
            gfxAccel.saveMetadataOnly(gfxTag);
            meta.setTag("gfxAccel", gfxTag);
            if (virtioGfxChannel != null) {
                NBTTagCompound chTag = new NBTTagCompound();
                virtioGfxChannel.save(chTag);
                meta.setTag("virtioGfxChannel", chTag);
            }
        }
        if (virtioOcBridge != null) {
            meta.setBoolean("hasOcBridge", true);
            NBTTagCompound bridgeTag = new NBTTagCompound();
            virtioOcBridge.save(bridgeTag);
            meta.setTag("ocBridge", bridgeTag);
        }
        if (this.activeAudioHardwareMode != null) {
            meta.setString(VmSnapshotStore.NBT_AUDIO_MODE, this.activeAudioHardwareMode.getId());
        }
        VirtioSoundDevice vsndSnap = this.virtioSoundDevice;
        if (vsndSnap != null) {
            meta.setBoolean(VmSnapshotStore.NBT_HAS_VIRTIO_SOUND, true);
            NBTTagCompound vsndTag = new NBTTagCompound();
            vsndSnap.save(vsndTag);
            meta.setTag(VmSnapshotStore.NBT_VIRTIO_SOUND, vsndTag);
        }
        if (this.usbAudioDevice != null) {
            meta.setBoolean(VmSnapshotStore.NBT_HAS_USB_AUDIO, true);
        }
        PciAc97AudioDevice ac97Snap = this.pciAc97AudioDevice;
        if (ac97Snap != null) {
            meta.setBoolean(VmSnapshotStore.NBT_HAS_PCI_AC97, true);
            NBTTagCompound ac97Tag = new NBTTagCompound();
            ac97Snap.saveState(ac97Tag);
            meta.setTag(VmSnapshotStore.NBT_PCI_AC97, ac97Tag);
        }
        PciHdaAudioDevice hdaSnap = this.pciHdaAudioDevice;
        if (hdaSnap != null) {
            meta.setBoolean(VmSnapshotStore.NBT_HAS_PCI_HDA, true);
            NBTTagCompound hdaTag = new NBTTagCompound();
            hdaSnap.saveState(hdaTag);
            meta.setTag(VmSnapshotStore.NBT_PCI_HDA, hdaTag);
        }
        IsaSb16AudioDevice sb16Snap = this.isaSb16AudioDevice;
        if (sb16Snap != null) {
            meta.setBoolean(VmSnapshotStore.NBT_HAS_ISA_SB16, true);
            NBTTagCompound sb16Tag = new NBTTagCompound();
            sb16Snap.save(sb16Tag);
            meta.setTag(VmSnapshotStore.NBT_ISA_SB16, sb16Tag);
        }
        if (uefiFirmware != null && uefiFirmware.isBootServicesExited()) {
            NBTTagCompound uefiTag = new NBTTagCompound();
            uefiFirmware.saveRuntimeState(uefiTag);
            meta.setTag("uefiRuntime", uefiTag);
        }

        // Capture ALL attached VirtIO-Blk slots with exact MMIO state + post-flush backing fingerprints.
        NBTTagList blockList = new NBTTagList();
        List<VmSnapshotStore.InlineBlockPayload> inlineBlocks = new ArrayList<VmSnapshotStore.InlineBlockPayload>();
        if (edk2Mode) {
            meta.setBoolean(VmSnapshotStore.NBT_EDK2_MODE, true);
            meta.setBoolean(VmSnapshotStore.NBT_EDK2_OS_ENTERED, edk2OsEntered);
            meta.setBoolean(VmSnapshotStore.NBT_EDK2_EXIT_BOOT_SERVICES, edk2ExitBootServicesObserved);
            try {
                meta.setLong(VmSnapshotStore.NBT_EDK2_FIRMWARE_CRC32, Edk2FirmwareAssets.getCodeFirmwareCrc32());
            } catch (IOException e) {
                OcRiscVMod.LOG.warn(
                    "Cannot write external EDK II VM snapshot for machine {}: failed reading firmware CRC32 ({}).",
                    machineAddr,
                    e.getMessage());
                return null;
            }
            if (edk2NvramFileName != null && !edk2NvramFileName.isEmpty()) {
                meta.setString(VmSnapshotStore.NBT_EDK2_NVRAM_FILE_NAME, edk2NvramFileName);
            }
            if (pflash0 != null) {
                meta.setTag(VmSnapshotStore.NBT_PFLASH0, pflash0.saveState());
            }
            if (pflash1 != null) {
                meta.setTag(VmSnapshotStore.NBT_PFLASH1, pflash1.saveState());
                try {
                    byte[] nvramSparse = UefiNvramStore.encodeSparseBytes(pflash1);
                    inlineBlocks.add(
                        new VmSnapshotStore.InlineBlockPayload(UefiNvramStore.PFLASH1_NVRAM_INLINE_SLOT, nvramSparse));
                } catch (IOException e) {
                    OcRiscVMod.LOG.warn(
                        "Cannot write external EDK II VM snapshot for machine {}: failed encoding PFlash1 NVRAM ({}).",
                        machineAddr,
                        e.getMessage());
                    return null;
                }
            }
            if (fwCfg != null) {
                meta.setTag(VmSnapshotStore.NBT_FW_CFG, fwCfg.saveState());
            }
            if (goldfishRtc != null) {
                meta.setTag(VmSnapshotStore.NBT_GOLDFISH_RTC, goldfishRtc.saveState());
            }
            PciEcamHostBridge pci = this.pciHost;
            if (pci != null) {
                NBTTagCompound pciTag = new NBTTagCompound();
                pci.save(pciTag);
                meta.setTag(VmSnapshotStore.NBT_PCI_ECAM, pciTag);
            }
            BochsDisplayPciDevice bochs = this.bochsDisplay;
            if (bochs != null) {
                NBTTagCompound bochsTag = new NBTTagCompound();
                bochs.saveState(bochsTag);
                meta.setTag(VmSnapshotStore.NBT_BOCHS_DISPLAY, bochsTag);
                if (framebuffer != null) {
                    try {
                        byte[] offscreenSparse = framebuffer.exportOffscreenVramSparse();
                        if (offscreenSparse != null && offscreenSparse.length > 0) {
                            inlineBlocks.add(
                                new VmSnapshotStore.InlineBlockPayload(
                                    VmSnapshotStore.BOCHS_OFFSCREEN_VRAM_INLINE_SLOT,
                                    offscreenSparse));
                        }
                    } catch (IOException e) {
                        OcRiscVMod.LOG.warn(
                            "Failed encoding Bochs offscreen VRAM for machine {}: {}",
                            machineAddr,
                            e.getMessage());
                    }
                }
            }
            XhciUsbPciDevice xhci = this.xhciUsb;
            if (xhci != null) {
                NBTTagCompound xhciTag = new NBTTagCompound();
                xhci.saveState(xhciTag);
                meta.setTag(VmSnapshotStore.NBT_XHCI_USB, xhciTag);
            }
        }
        for (int i = 0; i < virtioBlocks.size(); i++) {
            VirtioBlockDevice dev = virtioBlocks.get(i);
            if (dev == null) {
                continue;
            }
            VmSnapshotStore.BlockSlotMeta slotMeta = (i < virtioBlockMetas.size() && virtioBlockMetas.get(i) != null)
                ? virtioBlockMetas.get(i)
                : inferBlockSlotMeta(i, dev);
            VirtioBlockDevice.BlockBackend backend = dev.getBackend();

            if (slotMeta.kind == VmSnapshotStore.BackingKind.CDROM_ISO
                || slotMeta.kind == VmSnapshotStore.BackingKind.HDD_SVHD
                || slotMeta.kind == VmSnapshotStore.BackingKind.HDD_RAW) {
                if (slotMeta.hostPath == null || slotMeta.hostPath.isEmpty()) {
                    OcRiscVMod.LOG.warn(
                        "Cannot write external RISC-V VM snapshot for machine {}: VirtIO-Blk slot {} ({}) has no host backing path.",
                        machineAddr,
                        i,
                        slotMeta.kind);
                    return null;
                }
                File f = new File(slotMeta.hostPath);
                if (!f.isFile()) {
                    OcRiscVMod.LOG.warn(
                        "Cannot write external RISC-V VM snapshot for machine {}: VirtIO-Blk slot {} ({}) backing file missing: {}",
                        machineAddr,
                        i,
                        slotMeta.kind,
                        slotMeta.hostPath);
                    return null;
                }
                slotMeta.fileLength = f.length();
                slotMeta.lastModified = f.lastModified();
                slotMeta.worldRelativePath = VmSnapshotStore.toWorldRelativePath(worldSaveDir, f);
                slotMeta.hasInlineImage = false;
            } else if (slotMeta.kind == VmSnapshotStore.BackingKind.UNMANAGED_DRIVE) {
                if (!(backend instanceof UnmanagedOcDriveBackend)) {
                    OcRiscVMod.LOG.warn(
                        "Cannot write external RISC-V VM snapshot for machine {}: VirtIO-Blk slot {} expected UnmanagedOcDriveBackend, got {}.",
                        machineAddr,
                        i,
                        backend != null ? backend.getClass()
                            .getSimpleName() : "null");
                    return null;
                }
                UnmanagedOcDriveBackend ub = (UnmanagedOcDriveBackend) backend;
                slotMeta.dataCrc32 = ub.computeDataCrc32();
                File sp = ub.getSavePath();
                if (sp != null && sp.isFile()) {
                    slotMeta.fileLength = sp.length();
                    slotMeta.lastModified = sp.lastModified();
                    slotMeta.worldRelativePath = VmSnapshotStore.toWorldRelativePath(worldSaveDir, sp);
                }
                slotMeta.hasInlineImage = false;
            } else if (slotMeta.kind == VmSnapshotStore.BackingKind.FLOPPY) {
                if (!(backend instanceof OcFloppyBlockBackend)) {
                    OcRiscVMod.LOG.warn(
                        "Cannot write external RISC-V VM snapshot for machine {}: VirtIO-Blk slot {} expected OcFloppyBlockBackend, got {}.",
                        machineAddr,
                        i,
                        backend != null ? backend.getClass()
                            .getSimpleName() : "null");
                    return null;
                }
                slotMeta.hasInlineImage = true;
                inlineBlocks.add(
                    new VmSnapshotStore.InlineBlockPayload(i, ((OcFloppyBlockBackend) backend).exportImageBytes()));
            } else if (slotMeta.kind == VmSnapshotStore.BackingKind.MEMORY_IMG) {
                if (!(backend instanceof VirtioBlockDevice.MemoryBlockBackend)) {
                    OcRiscVMod.LOG.warn(
                        "Cannot write external RISC-V VM snapshot for machine {}: VirtIO-Blk slot {} expected MemoryBlockBackend, got {}.",
                        machineAddr,
                        i,
                        backend != null ? backend.getClass()
                            .getSimpleName() : "null");
                    return null;
                }
                slotMeta.hasInlineImage = true;
                inlineBlocks.add(
                    new VmSnapshotStore.InlineBlockPayload(
                        i,
                        ((VirtioBlockDevice.MemoryBlockBackend) backend).getData()));
            }

            NBTTagCompound devState = new NBTTagCompound();
            dev.save(devState);
            blockList.appendTag(slotMeta.toNbt(devState));
        }
        meta.setTag("virtioBlocks", blockList);

        // Capture optional VirtIO-SCSI controller state & targets (backward-compatible with v0.13/v0.14 snapshots).
        if (virtioScsi != null) {
            syncOpticalBurnerBackendsOnServerThread(virtioScsi);
            NBTTagCompound scsiTag = new NBTTagCompound();
            NBTTagCompound scsiDevState = new NBTTagCompound();
            virtioScsi.save(scsiDevState);
            scsiTag.setTag("deviceState", scsiDevState);

            NBTTagList scsiTargetList = new NBTTagList();
            for (int t = 0; t < VirtioScsiDevice.MAX_TARGETS; t++) {
                VirtioScsiDevice.TargetState ts = virtioScsi.getTarget(t);
                if (ts == null) {
                    continue;
                }
                ScsiTargetBinding b = scsiTargetBindings[t];
                VirtioBlockDevice.BlockBackend backend = ts.getBackend();
                VmSnapshotStore.BackingKind bk = (b != null && b.backingKind != null) ? b.backingKind
                    : inferScsiBackingKind(backend);
                if (backend == null) {
                    bk = VmSnapshotStore.BackingKind.EMPTY;
                }
                String hostPath = (b != null) ? b.hostPath : null;
                if (hostPath == null && backend instanceof SparseDiskBlockBackend) {
                    hostPath = canonicalOrAbsPath(((SparseDiskBlockBackend) backend).getFile());
                } else if (hostPath == null && backend instanceof VirtioBlockDevice.FileBlockBackend) {
                    hostPath = canonicalOrAbsPath(((VirtioBlockDevice.FileBlockBackend) backend).getFile());
                } else if (hostPath == null && backend instanceof OpticalScsiMediaBackend) {
                    File af = ((OpticalScsiMediaBackend) backend).getActiveBackingFile();
                    hostPath = (af != null) ? canonicalOrAbsPath(af) : null;
                } else if (hostPath == null && backend instanceof UnmanagedOcDriveBackend) {
                    File sp = ((UnmanagedOcDriveBackend) backend).getSavePath();
                    hostPath = (sp != null) ? canonicalOrAbsPath(sp) : null;
                }
                long metaCapBytes;
                if (bk == VmSnapshotStore.BackingKind.OPTICAL_BURNER && backend instanceof OpticalScsiMediaBackend) {
                    metaCapBytes = ((OpticalScsiMediaBackend) backend).getCapacityBytes();
                } else {
                    metaCapBytes = backend != null ? backend.getSizeBytes() : 0L;
                }
                VmSnapshotStore.ScsiTargetMeta tm = new VmSnapshotStore.ScsiTargetMeta(
                    t,
                    ts.kind.name(),
                    bk,
                    b != null ? b.driveComponentAddr : null,
                    b != null ? b.fsComponentAddr : null,
                    hostPath,
                    b != null ? b.label : ts.getLabel(),
                    ts.getProductId(),
                    metaCapBytes,
                    backend != null && backend.isReadOnly());
                tm.opticalBurner = ts.isOpticalBurner();
                if (backend instanceof OpticalScsiMediaBackend) {
                    OpticalScsiMediaBackend opt = (OpticalScsiMediaBackend) backend;
                    tm.discMediaType = opt.getMediaType()
                        .name();
                    tm.discUuid = opt.getDiscUuid();
                    tm.writtenBytes = opt.getWrittenBytes();
                    tm.finalized = opt.isFinalized();
                }

                if (bk == VmSnapshotStore.BackingKind.OPTICAL_BURNER) {
                    if (tm.hostPath != null && !tm.hostPath.isEmpty()) {
                        File f = new File(tm.hostPath);
                        if (f.isFile()) {
                            tm.fileLength = f.length();
                            tm.lastModified = f.lastModified();
                            tm.worldRelativePath = VmSnapshotStore.toWorldRelativePath(worldSaveDir, f);
                        } else {
                            tm.fileLength = 0L;
                            tm.lastModified = 0L;
                        }
                    }
                    tm.hasInlineImage = false;
                } else if (bk == VmSnapshotStore.BackingKind.CDROM_ISO && backend instanceof OpticalScsiMediaBackend
                    && ((OpticalScsiMediaBackend) backend).isBlank()) {
                    // Read-only blank disc in TileEntityOpticalDrive has no backing ISO file on disk.
                    tm.fileLength = 0L;
                    tm.lastModified = 0L;
                    tm.hasInlineImage = false;
                } else if (bk == VmSnapshotStore.BackingKind.CDROM_ISO || bk == VmSnapshotStore.BackingKind.HDD_SVHD
                    || bk == VmSnapshotStore.BackingKind.HDD_RAW) {
                    if (tm.hostPath == null || tm.hostPath.isEmpty()) {
                        OcRiscVMod.LOG.warn(
                            "Cannot write external RISC-V VM snapshot for machine {}: VirtIO-SCSI target {} ({}) has no host backing path.",
                            machineAddr,
                            t,
                            bk);
                        return null;
                    }
                    File f = new File(tm.hostPath);
                    if (!f.isFile()) {
                        OcRiscVMod.LOG.warn(
                            "Cannot write external RISC-V VM snapshot for machine {}: VirtIO-SCSI target {} ({}) backing file missing: {}",
                            machineAddr,
                            t,
                            bk,
                            tm.hostPath);
                        return null;
                    }
                    tm.fileLength = f.length();
                    tm.lastModified = f.lastModified();
                    tm.worldRelativePath = VmSnapshotStore.toWorldRelativePath(worldSaveDir, f);
                    tm.hasInlineImage = false;
                } else if (bk == VmSnapshotStore.BackingKind.UNMANAGED_DRIVE) {
                    if (!(backend instanceof UnmanagedOcDriveBackend)) {
                        OcRiscVMod.LOG.warn(
                            "Cannot write external RISC-V VM snapshot for machine {}: VirtIO-SCSI target {} expected UnmanagedOcDriveBackend, got {}.",
                            machineAddr,
                            t,
                            backend != null ? backend.getClass()
                                .getSimpleName() : "null");
                        return null;
                    }
                    UnmanagedOcDriveBackend ub = (UnmanagedOcDriveBackend) backend;
                    tm.dataCrc32 = ub.computeDataCrc32();
                    File sp = ub.getSavePath();
                    if (sp != null && sp.isFile()) {
                        tm.fileLength = sp.length();
                        tm.lastModified = sp.lastModified();
                        tm.worldRelativePath = VmSnapshotStore.toWorldRelativePath(worldSaveDir, sp);
                    }
                    tm.hasInlineImage = false;
                } else if (bk == VmSnapshotStore.BackingKind.FLOPPY) {
                    if (!(backend instanceof OcFloppyBlockBackend)) {
                        OcRiscVMod.LOG.warn(
                            "Cannot write external RISC-V VM snapshot for machine {}: VirtIO-SCSI target {} expected OcFloppyBlockBackend, got {}.",
                            machineAddr,
                            t,
                            backend != null ? backend.getClass()
                                .getSimpleName() : "null");
                        return null;
                    }
                    tm.hasInlineImage = true;
                    inlineBlocks.add(
                        new VmSnapshotStore.InlineBlockPayload(
                            VmSnapshotStore.SCSI_INLINE_SLOT_BASE + t,
                            ((OcFloppyBlockBackend) backend).exportImageBytes()));
                } else if (bk == VmSnapshotStore.BackingKind.MEMORY_IMG) {
                    if (!(backend instanceof VirtioBlockDevice.MemoryBlockBackend)) {
                        OcRiscVMod.LOG.warn(
                            "Cannot write external RISC-V VM snapshot for machine {}: VirtIO-SCSI target {} expected MemoryBlockBackend, got {}.",
                            machineAddr,
                            t,
                            backend != null ? backend.getClass()
                                .getSimpleName() : "null");
                        return null;
                    }
                    tm.hasInlineImage = true;
                    inlineBlocks.add(
                        new VmSnapshotStore.InlineBlockPayload(
                            VmSnapshotStore.SCSI_INLINE_SLOT_BASE + t,
                            ((VirtioBlockDevice.MemoryBlockBackend) backend).getData()));
                }

                NBTTagCompound senseTag = new NBTTagCompound();
                ts.saveSenseState(senseTag);
                scsiTargetList.appendTag(tm.toNbt(senseTag));
            }
            scsiTag.setTag("targets", scsiTargetList);
            meta.setTag("virtioScsi", scsiTag);
        }

        try {
            VmSnapshotStore.SnapshotWriteResult res = VmSnapshotStore
                .writeSnapshot(targetFile, snapshotId, cpu.getRam(), meta, framebuffer, gfxAccel, inlineBlocks);
            OcRiscVMod.LOG.info(
                "Saved external RISC-V VM snapshot {} ({} RAM pages, {} KiB compressed, {} VirtIO block(s) in {} ms)",
                res.snapshotFile.getName(),
                res.ramPagesWritten,
                Math.max(1L, res.fileBytes / 1024L),
                virtioBlocks.size(),
                res.elapsedMillis);

            NBTTagCompound pointerTag = new NBTTagCompound();
            pointerTag.setInteger("memoryBytes", (int) Math.min(memoryBytes, (long) Integer.MAX_VALUE));
            pointerTag.setLong("memoryBytesLong", memoryBytes);
            pointerTag.setBoolean("initialized", false);
            pointerTag.setBoolean("linuxMode", false);
            pointerTag.setBoolean(NBT_COLD_BOOT_ON_RELOAD, false);
            pointerTag.setString(NBT_EXT_SNAPSHOT_ID, res.snapshotId);
            pointerTag.setString(NBT_EXT_SNAPSHOT_FILE, res.snapshotFile.getName());
            if (shouldPersistConsoleInChunkNbt()) {
                NBTTagCompound consoleTag = new NBTTagCompound();
                consoleBridge.save(consoleTag);
                pointerTag.setTag("console", consoleTag);
            }
            return pointerTag;
        } catch (IOException e) {
            OcRiscVMod.LOG.warn(
                "Failed to write external RISC-V VM snapshot {}; falling back to cold-boot marker: {}",
                targetFile,
                e.getMessage());
            return null;
        }
    }

    private void resetToColdBootState(NBTTagCompound optionalConsoleSource) {
        stopAndJoinAllHartThreads();
        synchronized (hartLifecycleLock) {
            resetHartStopStateIfNoLiveHartsLocked();
        }
        clearPendingPasteQueues(false);
        detachEdk2Devices(false);
        closeVirtioBlocks();
        detachScreenT4Display(true);
        detachOcBridge();
        detachAudioDevices(false);
        this.uefiFirmware = null;
        this.initialized = false;
        this.linuxMode = false;
        this.waitingForSignal = false;
        this.waitDeadlineWorldTime = 0L;
        this.waitOutPtr = 0L;
        this.waitOutCap = 0L;
        this.pendingOverflowResult = null;
        this.pendingSync = null;
        this.bufferedSignal = null;
        this.pendingVirtioNetState = null;
        this.pendingExternalSnapshot = null;
        this.snapshotWrittenThisLifecycle = false;
        this.lastWrittenSnapshotPointer = null;
        if (cpu != null) {
            cpu.getRam()
                .clear();
            cpu.reset(RamMemory.RAM_BASE);
        }
        if (syscon != null) {
            syscon.reset();
        }
        if (clint != null) {
            clint.reset();
        }
        if (plic != null) {
            plic.reset();
        }
        if (uart != null) {
            uart.reset();
        }
        if (consoleBridge != null && optionalConsoleSource != null && optionalConsoleSource.hasKey("console")) {
            consoleBridge.load(optionalConsoleSource.getCompoundTag("console"));
        }
        if (virtioConsole != null) {
            virtioConsole.reset();
            if (consoleBridge != null) {
                virtioConsole.setSize(consoleBridge.getWidth(), consoleBridge.getHeight());
            }
        }
        this.virtioConsoleLastTx = false;
        wireConsoleAndUart();
        registerCoreDevices();
        resetSecondaryHartsStopped();
        if (cpu != null && clint != null) {
            clint.attachHartCsrs(0, cpu.getCsrs());
        }
        if (nativeSession != null && nativeSession.isOpen()) {
            nativeSession.setJitEnabled(OcRiscVConfig.enableNativeJit);
            synchronized (telemetryLock) {
                refreshNativeTelemetryLocked(nativeSession);
            }
        }
        registerActiveArchitecture(this.machine, this);
        syncAllHartsToNativeIfActive();
    }

    boolean tryRestorePendingExternalSnapshot(final boolean finalAttempt) {
        stopAndJoinAllHartThreads();
        synchronized (hartLifecycleLock) {
            resetHartStopStateIfNoLiveHartsLocked();
        }
        final PendingExternalSnapshot pending = this.pendingExternalSnapshot;
        if (pending == null || cpu == null) {
            return false;
        }
        final File snapDir = VmSnapshotStore.resolveSnapshotDirectory(null);
        if (snapDir == null) {
            if (!finalAttempt) {
                OcRiscVMod.LOG.debug(
                    "Deferring external RISC-V VM snapshot {} restore because snapshot directory is not yet available.",
                    pending.fileName);
                return false;
            }
            OcRiscVMod.LOG.warn(
                "External RISC-V VM snapshot directory unavailable on final restore attempt for {}; performing clean cold boot.",
                pending.fileName);
            resetToColdBootState(pending.consoleFallbackTag);
            return false;
        }
        File snapFile = VmSnapshotStore.resolveSafeSnapshotFile(snapDir, pending.fileName);
        if (snapFile == null || !snapFile.isFile()) {
            OcRiscVMod.LOG.info(
                "External RISC-V VM snapshot {} not found (already consumed or unpersisted); performing clean cold boot.",
                pending.fileName);
            resetToColdBootState(pending.consoleFallbackTag);
            return false;
        }

        final List<VirtioBlockDevice.BlockBackend> openedBackends = new ArrayList<VirtioBlockDevice.BlockBackend>();
        final List<VmSnapshotStore.BlockSlotMeta> openedMetas = new ArrayList<VmSnapshotStore.BlockSlotMeta>();
        final List<NBTTagCompound> savedDevStates = new ArrayList<NBTTagCompound>();
        final Map<Integer, li.cil.oc.api.fs.FileSystem> floppyFsBySlot = new HashMap<Integer, li.cil.oc.api.fs.FileSystem>();
        final boolean[] hasVirtioScsiSnapshot = new boolean[1];
        final NBTTagCompound[] savedScsiDevState = new NBTTagCompound[1];
        final List<VmSnapshotStore.ScsiTargetMeta> restoredScsiMetas = new ArrayList<VmSnapshotStore.ScsiTargetMeta>();
        final List<NBTTagCompound> restoredScsiSenseStates = new ArrayList<NBTTagCompound>();
        final VirtioBlockDevice.BlockBackend[] restoredScsiBackends = new VirtioBlockDevice.BlockBackend[VirtioScsiDevice.MAX_TARGETS];
        final String[] restoredScsiResolvedPaths = new String[VirtioScsiDevice.MAX_TARGETS];
        final Map<Integer, li.cil.oc.api.fs.FileSystem> scsiFloppyFsByTarget = new HashMap<Integer, li.cil.oc.api.fs.FileSystem>();
        final FramebufferDevice[] restoredFb = new FramebufferDevice[1];
        final byte[][] restoredGfxPixels = new byte[1][];
        final byte[][] restoredPFlash1Bytes = new byte[1][];
        final byte[][] restoredBochsOffscreenVram = new byte[1][];
        boolean ownershipTransferred = false;

        try {
            VmSnapshotStore.RestoreResult res = VmSnapshotStore.readSnapshot(
                snapFile,
                pending.snapshotId,
                memoryBytes,
                RamMemory.RAM_BASE,
                new VmSnapshotStore.RestoreCallbacks() {

                    @Override
                    public VmSnapshotStore.PrepareStatus prepareFromMetadata(NBTTagCompound metadata,
                        List<VmSnapshotStore.BlockSlotMeta> slots, StringBuilder rejectReasonOut) {
                        if (metadata.getBoolean(VmSnapshotStore.NBT_EDK2_MODE)) {
                            if (!Edk2FirmwareAssets.isAvailable()) {
                                rejectReasonOut.append("EDK II firmware assets unavailable");
                                return VmSnapshotStore.PrepareStatus.REJECT;
                            }
                            if (!metadata.hasKey(VmSnapshotStore.NBT_EDK2_FIRMWARE_CRC32)) {
                                rejectReasonOut.append("missing EDK II firmware CRC32 in snapshot");
                                return VmSnapshotStore.PrepareStatus.REJECT;
                            }
                            try {
                                long savedCrc = metadata.getLong(VmSnapshotStore.NBT_EDK2_FIRMWARE_CRC32);
                                long currentCrc = Edk2FirmwareAssets.getCodeFirmwareCrc32();
                                if (savedCrc != currentCrc) {
                                    rejectReasonOut.append(
                                        String.format(
                                            "EDK II firmware CRC32 mismatch (snapshot=0x%08x current=0x%08x)",
                                            savedCrc,
                                            currentCrc));
                                    return VmSnapshotStore.PrepareStatus.REJECT;
                                }
                            } catch (IOException e) {
                                rejectReasonOut.append("failed validating EDK II firmware CRC32: ")
                                    .append(e.getMessage());
                                return VmSnapshotStore.PrepareStatus.REJECT;
                            }
                        }
                        NBTTagList blockTagList = metadata.hasKey("virtioBlocks")
                            ? metadata.getTagList("virtioBlocks", 10)
                            : null;
                        for (int i = 0; i < slots.size(); i++) {
                            VmSnapshotStore.BlockSlotMeta slot = slots.get(i);
                            if (slot.slotIndex != i || i >= MAX_VIRTIO_BLK_DEVICES) {
                                rejectReasonOut.append("invalid VirtIO block slot index: ")
                                    .append(slot.slotIndex);
                                return VmSnapshotStore.PrepareStatus.REJECT;
                            }
                            NBTTagCompound devTag = (blockTagList != null && i < blockTagList.tagCount())
                                ? blockTagList.getCompoundTagAt(i)
                                    .getCompoundTag("deviceState")
                                : new NBTTagCompound();
                            savedDevStates.add(devTag);
                            openedMetas.add(slot);

                            try {
                                if (slot.kind == VmSnapshotStore.BackingKind.HDD_SVHD
                                    || slot.kind == VmSnapshotStore.BackingKind.CDROM_ISO
                                    || slot.kind == VmSnapshotStore.BackingKind.HDD_RAW) {
                                    if (slot.hostPath == null || slot.hostPath.isEmpty()) {
                                        rejectReasonOut.append("missing hostPath for slot ")
                                            .append(i);
                                        return VmSnapshotStore.PrepareStatus.REJECT;
                                    }
                                    File backingFile = VmSnapshotStore
                                        .resolveHostBackingFile(slot.hostPath, slot.worldRelativePath, snapDir);
                                    if (backingFile == null || !backingFile.isFile()) {
                                        rejectReasonOut.append("backing file missing for slot ")
                                            .append(i)
                                            .append(": ")
                                            .append(slot.hostPath);
                                        return VmSnapshotStore.PrepareStatus.REJECT;
                                    }
                                    String resolvedPath = canonicalOrAbsPath(backingFile);
                                    if (!resolvedPath.equals(slot.hostPath)) {
                                        OcRiscVMod.LOG.info(
                                            "Resolved relocated VirtIO-Blk slot {} backing file {} -> {}",
                                            i,
                                            slot.hostPath,
                                            resolvedPath);
                                        openedMetas.set(openedMetas.size() - 1, slot.withResolvedHostPath(resolvedPath));
                                    }
                                    if (backingFile.length() != slot.fileLength
                                        || backingFile.lastModified() != slot.lastModified) {
                                        rejectReasonOut.append("backing disk modified since snapshot for slot ")
                                            .append(i)
                                            .append(" (len ")
                                            .append(backingFile.length())
                                            .append(" vs ")
                                            .append(slot.fileLength)
                                            .append(", mtime ")
                                            .append(backingFile.lastModified())
                                            .append(" vs ")
                                            .append(slot.lastModified)
                                            .append(")");
                                        return VmSnapshotStore.PrepareStatus.REJECT;
                                    }
                                    VirtioBlockDevice.BlockBackend backend;
                                    if (slot.kind == VmSnapshotStore.BackingKind.HDD_SVHD) {
                                        backend = new SparseDiskBlockBackend(
                                            backingFile,
                                            slot.capacityBytes,
                                            slot.readOnly);
                                    } else if (slot.kind == VmSnapshotStore.BackingKind.CDROM_ISO) {
                                        backend = new VirtioBlockDevice.FileBlockBackend(backingFile, true);
                                    } else {
                                        backend = new VirtioBlockDevice.FileBlockBackend(backingFile, slot.readOnly);
                                    }
                                    if (backend.getSizeBytes() != slot.capacityBytes) {
                                        backend.close();
                                        rejectReasonOut.append("backing capacity mismatch for slot ")
                                            .append(i);
                                        return VmSnapshotStore.PrepareStatus.REJECT;
                                    }
                                    openedBackends.add(backend);
                                } else if (slot.kind == VmSnapshotStore.BackingKind.UNMANAGED_DRIVE) {
                                    Component comp = (slot.componentAddr != null)
                                        ? findVisibleComponent(slot.componentAddr)
                                        : null;
                                    if (comp == null || comp.host() == null) {
                                        if (!finalAttempt) {
                                            return VmSnapshotStore.PrepareStatus.DEFER_FOR_COMPONENTS;
                                        }
                                        rejectReasonOut.append("unmanaged OC drive missing: ")
                                            .append(slot.componentAddr);
                                        return VmSnapshotStore.PrepareStatus.REJECT;
                                    }
                                    VirtioBlockDevice.BlockBackend backend = tryCreateUnmanagedDriveBackend(
                                        comp.host());
                                    if (!(backend instanceof UnmanagedOcDriveBackend)) {
                                        rejectReasonOut.append("failed to reopen unmanaged OC drive: ")
                                            .append(slot.componentAddr);
                                        return VmSnapshotStore.PrepareStatus.REJECT;
                                    }
                                    UnmanagedOcDriveBackend ub = (UnmanagedOcDriveBackend) backend;
                                    if (ub.getSizeBytes() != slot.capacityBytes || ub.isReadOnly() != slot.readOnly
                                        || ub.computeDataCrc32() != slot.dataCrc32) {
                                        rejectReasonOut.append("unmanaged OC drive modified since snapshot: ")
                                            .append(slot.componentAddr);
                                        return VmSnapshotStore.PrepareStatus.REJECT;
                                    }
                                    openedBackends.add(ub);
                                } else if (slot.kind == VmSnapshotStore.BackingKind.FLOPPY) {
                                    li.cil.oc.api.fs.FileSystem ocFs = (slot.componentAddr != null)
                                        ? tryGetDirectFileSystem(slot.componentAddr)
                                        : null;
                                    if (ocFs == null) {
                                        if (!finalAttempt) {
                                            return VmSnapshotStore.PrepareStatus.DEFER_FOR_COMPONENTS;
                                        }
                                        rejectReasonOut.append("OC floppy component missing: ")
                                            .append(slot.componentAddr);
                                        return VmSnapshotStore.PrepareStatus.REJECT;
                                    }
                                    floppyFsBySlot.put(Integer.valueOf(i), ocFs);
                                    openedBackends.add(null);
                                } else if (slot.kind == VmSnapshotStore.BackingKind.MEMORY_IMG
                                    || slot.kind == VmSnapshotStore.BackingKind.EMPTY) {
                                    openedBackends.add(null);
                                } else {
                                    rejectReasonOut.append("unsupported block backing kind: ")
                                        .append(slot.kind);
                                    return VmSnapshotStore.PrepareStatus.REJECT;
                                }
                            } catch (IOException e) {
                                rejectReasonOut.append("error reopening slot ")
                                    .append(i)
                                    .append(": ")
                                    .append(e.getMessage());
                                return VmSnapshotStore.PrepareStatus.REJECT;
                            }
                        }

                        // Optional v0.14+ VirtIO-SCSI snapshot metadata (v0.13 snapshots omit "virtioScsi").
                        if (metadata.hasKey("virtioScsi")) {
                            hasVirtioScsiSnapshot[0] = true;
                            NBTTagCompound scsiTag = metadata.getCompoundTag("virtioScsi");
                            savedScsiDevState[0] = scsiTag.hasKey("deviceState") ? scsiTag.getCompoundTag("deviceState")
                                : new NBTTagCompound();
                            if (scsiTag.hasKey("targets")) {
                                NBTTagList tList = scsiTag.getTagList("targets", 10);
                                for (int i = 0; i < tList.tagCount(); i++) {
                                    NBTTagCompound raw = tList.getCompoundTagAt(i);
                                    VmSnapshotStore.ScsiTargetMeta tm;
                                    try {
                                        tm = VmSnapshotStore.ScsiTargetMeta.fromNbt(raw);
                                    } catch (IOException e) {
                                        rejectReasonOut.append(e.getMessage());
                                        return VmSnapshotStore.PrepareStatus.REJECT;
                                    }
                                    if (tm.target < 0 || tm.target >= VirtioScsiDevice.MAX_TARGETS) {
                                        rejectReasonOut.append("invalid VirtIO-SCSI target index: ")
                                            .append(tm.target);
                                        return VmSnapshotStore.PrepareStatus.REJECT;
                                    }
                                    if (tm.targetKind == null) {
                                        rejectReasonOut.append("missing VirtIO-SCSI targetKind for target ")
                                            .append(tm.target);
                                        return VmSnapshotStore.PrepareStatus.REJECT;
                                    }
                                    try {
                                        VirtioScsiDevice.TargetKind.valueOf(tm.targetKind);
                                    } catch (IllegalArgumentException e) {
                                        rejectReasonOut.append("invalid VirtIO-SCSI targetKind: ")
                                            .append(tm.targetKind);
                                        return VmSnapshotStore.PrepareStatus.REJECT;
                                    }
                                    restoredScsiMetas.add(tm);
                                    restoredScsiSenseStates.add(
                                        raw.hasKey("senseState") ? raw.getCompoundTag("senseState")
                                            : new NBTTagCompound());
                                    if (!finalAttempt) {
                                        if (tm.driveComponentAddr != null && !tm.driveComponentAddr.isEmpty()
                                            && findVisibleComponent(tm.driveComponentAddr) == null) {
                                            return VmSnapshotStore.PrepareStatus.DEFER_FOR_COMPONENTS;
                                        }
                                        if (tm.fsComponentAddr != null && !tm.fsComponentAddr.isEmpty()
                                            && findVisibleComponent(tm.fsComponentAddr) == null) {
                                            return VmSnapshotStore.PrepareStatus.DEFER_FOR_COMPONENTS;
                                        }
                                    }
                                    try {
                                        if (tm.backingKind == VmSnapshotStore.BackingKind.EMPTY) {
                                            restoredScsiBackends[tm.target] = null;
                                        } else if (tm.backingKind == VmSnapshotStore.BackingKind.OPTICAL_BURNER) {
                                            DiscMediaType mt = DiscMediaType.CDR;
                                            if (tm.discMediaType != null) {
                                                try {
                                                    mt = DiscMediaType.valueOf(tm.discMediaType);
                                                } catch (IllegalArgumentException ignored) {}
                                            }
                                            File hostFile = VmSnapshotStore
                                                .resolveHostBackingFile(tm.hostPath, tm.worldRelativePath, snapDir);
                                            if (hostFile != null) {
                                                String resolvedPath = canonicalOrAbsPath(hostFile);
                                                restoredScsiResolvedPaths[tm.target] = resolvedPath;
                                                if (tm.hostPath != null && !resolvedPath.equals(tm.hostPath)) {
                                                    OcRiscVMod.LOG.info(
                                                        "Resolved relocated VirtIO-SCSI target {} optical burner backing {} -> {}",
                                                        tm.target,
                                                        tm.hostPath,
                                                        resolvedPath);
                                                }
                                            }
                                            if (tm.writtenBytes > 0L) {
                                                if (hostFile == null || !hostFile.isFile()) {
                                                    rejectReasonOut.append("optical burner backing missing for target ")
                                                        .append(tm.target);
                                                    return VmSnapshotStore.PrepareStatus.REJECT;
                                                }
                                                if (hostFile.length() != tm.fileLength
                                                    || hostFile.lastModified() != tm.lastModified) {
                                                    rejectReasonOut
                                                        .append("optical burner backing modified since snapshot: ")
                                                        .append(tm.target);
                                                    return VmSnapshotStore.PrepareStatus.REJECT;
                                                }
                                            } else if (hostFile != null && hostFile.isFile() && hostFile.length() > 0L) {
                                                rejectReasonOut
                                                    .append("blank optical burner disc modified since snapshot: ")
                                                    .append(tm.target);
                                                return VmSnapshotStore.PrepareStatus.REJECT;
                                            }
                                            double availEnergy = 0.0D;
                                            boolean guiBusy = false;
                                            Component bComp = (tm.driveComponentAddr != null)
                                                ? findVisibleComponent(tm.driveComponentAddr)
                                                : null;
                                            if (bComp != null && bComp.host() instanceof TileEntityOpticalBurner) {
                                                TileEntityOpticalBurner burner = (TileEntityOpticalBurner) bComp.host();
                                                availEnergy = burner.getAvailableEnergyForScsi();
                                                guiBusy = burner.isBurning() && !burner.isScsiBurnActive();
                                            }
                                            File burnedFile = (tm.discUuid != null && !tm.discUuid.isEmpty())
                                                ? ItemOpticalDisc.getBurnedIsoFileForUuid(tm.discUuid)
                                                : null;
                                            boolean isServerIso = false;
                                            if (hostFile != null) {
                                                if (burnedFile == null) {
                                                    isServerIso = tm.readOnly || mt.isAlwaysReadOnly();
                                                } else if (!canonicalOrAbsPath(hostFile)
                                                    .equals(canonicalOrAbsPath(burnedFile))) {
                                                        isServerIso = true;
                                                    }
                                            }
                                            if (burnedFile == null && !isServerIso) {
                                                burnedFile = hostFile;
                                            }
                                            File serverIsoFile = isServerIso ? hostFile : null;
                                            boolean snapHasBurnedIso = (!isServerIso && tm.writtenBytes > 0L);
                                            OpticalScsiMediaBackend opt = OpticalScsiMediaBackend.forBurnerDisc(
                                                mt,
                                                tm.discUuid,
                                                tm.capacityBytes,
                                                serverIsoFile,
                                                burnedFile,
                                                snapHasBurnedIso,
                                                tm.finalized,
                                                true,
                                                availEnergy,
                                                guiBusy);
                                            opt.setOnServerSyncNeeded(new Runnable() {

                                                @Override
                                                public void run() {
                                                    scsiStorageSyncDirty = true;
                                                }
                                            });
                                            restoredScsiBackends[tm.target] = opt;
                                        } else if (tm.backingKind == VmSnapshotStore.BackingKind.CDROM_ISO
                                            && (tm.hostPath == null || tm.hostPath.isEmpty())
                                            && tm.discMediaType != null
                                            && !tm.discMediaType.isEmpty()
                                            && tm.writtenBytes <= 0L) {
                                                DiscMediaType mt = DiscMediaType.CDROM;
                                                try {
                                                    mt = DiscMediaType.valueOf(tm.discMediaType);
                                                } catch (IllegalArgumentException ignored) {}
                                                restoredScsiBackends[tm.target] = OpticalScsiMediaBackend
                                                    .forReadOnlyDrive(mt, tm.discUuid, null, mt.getDefaultCapacity(),
                                                        true);
                                        } else if (tm.backingKind == VmSnapshotStore.BackingKind.HDD_SVHD
                                            || tm.backingKind == VmSnapshotStore.BackingKind.CDROM_ISO
                                            || tm.backingKind == VmSnapshotStore.BackingKind.HDD_RAW) {
                                                if (tm.hostPath == null || tm.hostPath.isEmpty()) {
                                                    rejectReasonOut.append("missing hostPath for SCSI target ")
                                                        .append(tm.target);
                                                    return VmSnapshotStore.PrepareStatus.REJECT;
                                                }
                                                File backingFile = VmSnapshotStore
                                                    .resolveHostBackingFile(tm.hostPath, tm.worldRelativePath, snapDir);
                                                if (backingFile == null || !backingFile.isFile()) {
                                                    rejectReasonOut.append("backing file missing for SCSI target ")
                                                        .append(tm.target);
                                                    return VmSnapshotStore.PrepareStatus.REJECT;
                                                }
                                                String resolvedPath = canonicalOrAbsPath(backingFile);
                                                restoredScsiResolvedPaths[tm.target] = resolvedPath;
                                                if (!resolvedPath.equals(tm.hostPath)) {
                                                    OcRiscVMod.LOG.info(
                                                        "Resolved relocated VirtIO-SCSI target {} backing file {} -> {}",
                                                        tm.target,
                                                        tm.hostPath,
                                                        resolvedPath);
                                                }
                                                if (backingFile.length() != tm.fileLength
                                                    || backingFile.lastModified() != tm.lastModified) {
                                                    rejectReasonOut.append("SCSI backing modified since snapshot: ")
                                                        .append(tm.target);
                                                    return VmSnapshotStore.PrepareStatus.REJECT;
                                                }
                                                VirtioBlockDevice.BlockBackend backend;
                                                if (tm.backingKind == VmSnapshotStore.BackingKind.HDD_SVHD) {
                                                    backend = new SparseDiskBlockBackend(
                                                        backingFile,
                                                        tm.capacityBytes,
                                                        tm.readOnly);
                                                } else if (tm.backingKind == VmSnapshotStore.BackingKind.CDROM_ISO) {
                                                    if (tm.discMediaType != null) {
                                                        DiscMediaType mt = DiscMediaType.CDROM;
                                                        try {
                                                            mt = DiscMediaType.valueOf(tm.discMediaType);
                                                        } catch (IllegalArgumentException ignored) {}
                                                        backend = OpticalScsiMediaBackend.forReadOnlyDrive(
                                                            mt,
                                                            tm.discUuid,
                                                            backingFile,
                                                            mt.getDefaultCapacity(),
                                                            true);
                                                    } else {
                                                        backend = new VirtioBlockDevice.FileBlockBackend(
                                                            backingFile,
                                                            true);
                                                    }
                                                } else {
                                                    backend = new VirtioBlockDevice.FileBlockBackend(
                                                        backingFile,
                                                        tm.readOnly);
                                                }
                                                if (backend.getSizeBytes() != tm.capacityBytes) {
                                                    backend.close();
                                                    rejectReasonOut.append("SCSI backing capacity mismatch: ")
                                                        .append(tm.target);
                                                    return VmSnapshotStore.PrepareStatus.REJECT;
                                                }
                                                restoredScsiBackends[tm.target] = backend;
                                            } else if (tm.backingKind == VmSnapshotStore.BackingKind.UNMANAGED_DRIVE) {
                                                Component comp = (tm.fsComponentAddr != null)
                                                    ? findVisibleComponent(tm.fsComponentAddr)
                                                    : null;
                                                if (comp == null || comp.host() == null) {
                                                    if (!finalAttempt) {
                                                        return VmSnapshotStore.PrepareStatus.DEFER_FOR_COMPONENTS;
                                                    }
                                                    rejectReasonOut.append("unmanaged SCSI OC drive missing: ")
                                                        .append(tm.fsComponentAddr);
                                                    return VmSnapshotStore.PrepareStatus.REJECT;
                                                }
                                                VirtioBlockDevice.BlockBackend backend = tryCreateUnmanagedDriveBackend(
                                                    comp.host());
                                                if (!(backend instanceof UnmanagedOcDriveBackend)) {
                                                    rejectReasonOut.append("failed to reopen SCSI unmanaged drive: ")
                                                        .append(tm.fsComponentAddr);
                                                    return VmSnapshotStore.PrepareStatus.REJECT;
                                                }
                                                UnmanagedOcDriveBackend ub = (UnmanagedOcDriveBackend) backend;
                                                if (ub.getSizeBytes() != tm.capacityBytes
                                                    || ub.isReadOnly() != tm.readOnly
                                                    || ub.computeDataCrc32() != tm.dataCrc32) {
                                                    rejectReasonOut.append("SCSI unmanaged drive modified: ")
                                                        .append(tm.fsComponentAddr);
                                                    return VmSnapshotStore.PrepareStatus.REJECT;
                                                }
                                                restoredScsiBackends[tm.target] = ub;
                                            } else if (tm.backingKind == VmSnapshotStore.BackingKind.FLOPPY) {
                                                li.cil.oc.api.fs.FileSystem ocFs = (tm.fsComponentAddr != null)
                                                    ? tryGetDirectFileSystem(tm.fsComponentAddr)
                                                    : null;
                                                if (ocFs == null) {
                                                    if (!finalAttempt) {
                                                        return VmSnapshotStore.PrepareStatus.DEFER_FOR_COMPONENTS;
                                                    }
                                                    rejectReasonOut.append("SCSI OC floppy component missing: ")
                                                        .append(tm.fsComponentAddr);
                                                    return VmSnapshotStore.PrepareStatus.REJECT;
                                                }
                                                scsiFloppyFsByTarget.put(Integer.valueOf(tm.target), ocFs);
                                                restoredScsiBackends[tm.target] = null;
                                            } else if (tm.backingKind == VmSnapshotStore.BackingKind.MEMORY_IMG) {
                                                restoredScsiBackends[tm.target] = null;
                                            }
                                    } catch (IOException e) {
                                        rejectReasonOut.append("error reopening SCSI target ")
                                            .append(tm.target)
                                            .append(": ")
                                            .append(e.getMessage());
                                        return VmSnapshotStore.PrepareStatus.REJECT;
                                    }
                                }
                            }
                        }
                        int savedNumHarts = metadata.hasKey(VmSnapshotStore.NBT_NUM_HARTS)
                            ? metadata.getInteger(VmSnapshotStore.NBT_NUM_HARTS)
                            : 1;
                        if (savedNumHarts < 1 || savedNumHarts > NativeCpuBridge.MAX_HARTS) {
                            rejectReasonOut.append("invalid snapshot numHarts: ")
                                .append(savedNumHarts);
                            return VmSnapshotStore.PrepareStatus.REJECT;
                        }
                        if (savedNumHarts != numHarts) {
                            initPlatform(new RamMemory(RamMemory.RAM_BASE, memoryBytes), savedNumHarts);
                            if (numHarts != savedNumHarts) {
                                rejectReasonOut.append("cannot restore ")
                                    .append(savedNumHarts)
                                    .append("-hart snapshot (active harts=")
                                    .append(numHarts)
                                    .append(")");
                                return VmSnapshotStore.PrepareStatus.REJECT;
                            }
                        }
                        return VmSnapshotStore.PrepareStatus.PROCEED;
                    }

                    @Override
                    public RamMemory getTargetRam() {
                        return cpu != null ? cpu.getRam() : null;
                    }

                    @Override
                    public FramebufferDevice getOrCreateFramebuffer() {
                        if (restoredFb[0] == null) {
                            restoredFb[0] = new FramebufferDevice();
                        }
                        return restoredFb[0];
                    }

                    @Override
                    public void attachInlineBlockImage(int slotIndex, byte[] imageBytes) throws IOException {
                        if (slotIndex == VmSnapshotStore.GFX_ACCEL_INLINE_SLOT) {
                            restoredGfxPixels[0] = imageBytes;
                            return;
                        }
                        if (slotIndex == UefiNvramStore.PFLASH1_NVRAM_INLINE_SLOT) {
                            restoredPFlash1Bytes[0] = imageBytes;
                            return;
                        }
                        if (slotIndex == VmSnapshotStore.BOCHS_OFFSCREEN_VRAM_INLINE_SLOT) {
                            restoredBochsOffscreenVram[0] = imageBytes;
                            return;
                        }
                        if (slotIndex >= VmSnapshotStore.SCSI_INLINE_SLOT_BASE) {
                            int target = slotIndex - VmSnapshotStore.SCSI_INLINE_SLOT_BASE;
                            if (target < 0 || target >= VirtioScsiDevice.MAX_TARGETS) {
                                throw new IOException("Inline SCSI target out of range: " + target);
                            }
                            VmSnapshotStore.ScsiTargetMeta matched = null;
                            for (int i = 0; i < restoredScsiMetas.size(); i++) {
                                if (restoredScsiMetas.get(i).target == target) {
                                    matched = restoredScsiMetas.get(i);
                                    break;
                                }
                            }
                            if (matched == null) {
                                throw new IOException("Missing SCSI target metadata for inline image: " + target);
                            }
                            if (matched.backingKind == VmSnapshotStore.BackingKind.FLOPPY) {
                                li.cil.oc.api.fs.FileSystem ocFs = scsiFloppyFsByTarget.get(Integer.valueOf(target));
                                if (ocFs == null) {
                                    throw new IOException("Missing OC floppy filesystem for SCSI target " + target);
                                }
                                restoredScsiBackends[target] = OcFloppyBlockBackend
                                    .fromRestoredImage(ocFs, matched.volumeLabel, matched.readOnly, imageBytes);
                            } else if (matched.backingKind == VmSnapshotStore.BackingKind.MEMORY_IMG) {
                                restoredScsiBackends[target] = new VirtioBlockDevice.MemoryBlockBackend(
                                    imageBytes,
                                    matched.readOnly);
                            } else {
                                throw new IOException("Unexpected inline SCSI image for kind " + matched.backingKind);
                            }
                            return;
                        }
                        if (slotIndex < 0 || slotIndex >= openedMetas.size()) {
                            throw new IOException("Inline block image slot out of range: " + slotIndex);
                        }
                        VmSnapshotStore.BlockSlotMeta slot = openedMetas.get(slotIndex);
                        if (slot.kind == VmSnapshotStore.BackingKind.FLOPPY) {
                            li.cil.oc.api.fs.FileSystem ocFs = floppyFsBySlot.get(Integer.valueOf(slotIndex));
                            if (ocFs == null) {
                                throw new IOException("Missing OC floppy filesystem for slot " + slotIndex);
                            }
                            openedBackends.set(
                                slotIndex,
                                OcFloppyBlockBackend
                                    .fromRestoredImage(ocFs, slot.volumeLabel, slot.readOnly, imageBytes));
                        } else if (slot.kind == VmSnapshotStore.BackingKind.MEMORY_IMG) {
                            openedBackends
                                .set(slotIndex, new VirtioBlockDevice.MemoryBlockBackend(imageBytes, slot.readOnly));
                        } else {
                            throw new IOException("Unexpected inline block image for kind " + slot.kind);
                        }
                    }
                });

            if (res.status == VmSnapshotStore.RestoreStatus.DEFERRED_FOR_COMPONENTS) {
                return false;
            }
            if (res.status != VmSnapshotStore.RestoreStatus.RESTORED || res.metadata == null) {
                OcRiscVMod.LOG.warn(
                    "Rejecting external RISC-V VM snapshot {} ({}); falling back to clean cold boot.",
                    snapFile.getName(),
                    res.rejectReason != null ? res.rejectReason : "unknown error");
                VmSnapshotStore.deleteQuietly(snapFile);
                resetToColdBootState(pending.consoleFallbackTag);
                return false;
            }

            // Ensure every non-empty slot got a concrete backend.
            for (int i = 0; i < openedBackends.size(); i++) {
                VmSnapshotStore.BlockSlotMeta bm = (i < openedMetas.size()) ? openedMetas.get(i) : null;
                if (openedBackends.get(i) == null
                    && (bm == null || bm.kind != VmSnapshotStore.BackingKind.EMPTY)) {
                    OcRiscVMod.LOG.warn(
                        "Rejecting external RISC-V VM snapshot {} (incomplete inline block slot {}); falling back to clean cold boot.",
                        snapFile.getName(),
                        i);
                    VmSnapshotStore.deleteQuietly(snapFile);
                    resetToColdBootState(pending.consoleFallbackTag);
                    return false;
                }
            }
            for (int i = 0; i < restoredScsiMetas.size(); i++) {
                VmSnapshotStore.ScsiTargetMeta tm = restoredScsiMetas.get(i);
                if (tm.backingKind != VmSnapshotStore.BackingKind.EMPTY && restoredScsiBackends[tm.target] == null) {
                    OcRiscVMod.LOG.warn(
                        "Rejecting external RISC-V VM snapshot {} (incomplete inline SCSI target {}); falling back to clean cold boot.",
                        snapFile.getName(),
                        tm.target);
                    VmSnapshotStore.deleteQuietly(snapFile);
                    resetToColdBootState(pending.consoleFallbackTag);
                    return false;
                }
            }

            NBTTagCompound meta = res.metadata;

            if (meta.getBoolean(VmSnapshotStore.NBT_EDK2_MODE) && meta.hasKey(VmSnapshotStore.NBT_PFLASH1)
                && restoredPFlash1Bytes[0] == null) {
                OcRiscVMod.LOG.warn(
                    "Rejecting external EDK II VM snapshot {} (missing inline PFlash1 NVRAM payload); falling back to clean cold boot.",
                    snapFile.getName());
                VmSnapshotStore.deleteQuietly(snapFile);
                resetToColdBootState(pending.consoleFallbackTag);
                return false;
            }

            // Reconstruct EDK II platform devices (PFlash0/PFlash1/FwCfg/GoldfishRtc) before mutating bus state
            // so any I/O or decode failure cleanly rejects the snapshot without partial corruption.
            PFlashCfi01Device restoredPf0 = null;
            PFlashCfi01Device restoredPf1 = null;
            QemuFwCfgMmioDevice restoredFwCfg = null;
            GoldfishRtcDevice restoredRtc = null;
            String restoredNvramName = null;
            File restoredNvramFile = null;
            boolean restoredEdk2Mode = meta.getBoolean(VmSnapshotStore.NBT_EDK2_MODE);
            if (restoredEdk2Mode) {
                try {
                    restoredPf0 = Edk2FirmwareAssets.createCodeFlashDevice();
                    if (meta.hasKey(VmSnapshotStore.NBT_PFLASH0)) {
                        restoredPf0.loadState(meta.getCompoundTag(VmSnapshotStore.NBT_PFLASH0));
                    }
                    restoredPf1 = Edk2FirmwareAssets.createPristineVarsFlashDevice();
                    if (restoredPFlash1Bytes[0] != null) {
                        UefiNvramStore.decodeSparseBytes(restoredPFlash1Bytes[0], restoredPf1, false);
                    }
                    if (meta.hasKey(VmSnapshotStore.NBT_PFLASH1)) {
                        restoredPf1.loadState(meta.getCompoundTag(VmSnapshotStore.NBT_PFLASH1));
                    }
                    restoredFwCfg = new QemuFwCfgMmioDevice(
                        cpu.getRam(),
                        OcRiscVConfig.getUefiBootTimeoutMillis(),
                        !meta.getBoolean("hasVirtioGpu"));
                    if (meta.hasKey(VmSnapshotStore.NBT_FW_CFG)) {
                        restoredFwCfg.loadState(meta.getCompoundTag(VmSnapshotStore.NBT_FW_CFG));
                    }
                    restoredRtc = new GoldfishRtcDevice(plic);
                    if (meta.hasKey(VmSnapshotStore.NBT_GOLDFISH_RTC)) {
                        restoredRtc.loadState(meta.getCompoundTag(VmSnapshotStore.NBT_GOLDFISH_RTC));
                    }
                } catch (IOException e) {
                    OcRiscVMod.LOG.warn(
                        "Rejecting external EDK II VM snapshot {} (failed restoring EDK II devices: {}); falling back to clean cold boot.",
                        snapFile.getName(),
                        e.getMessage());
                    VmSnapshotStore.deleteQuietly(snapFile);
                    resetToColdBootState(pending.consoleFallbackTag);
                    return false;
                }
            }

            // Attach restored devices cleanly onto PhysicalBus.
            detachEdk2Devices(false);
            closeVirtioBlocks();
            detachScreenT4Display(false);
            detachOcBridge();
            detachAudioDevices(false);
            registerCoreDevices();

            boolean restorePci = restoredEdk2Mode && meta.hasKey(VmSnapshotStore.NBT_PCI_ECAM);
            List<VirtioBlockDevice> restoredPciCores = new ArrayList<VirtioBlockDevice>();
            for (int i = 0; i < openedBackends.size(); i++) {
                VirtioBlockDevice dev = new VirtioBlockDevice(i, cpu.getRam(), plic, openedBackends.get(i));
                addBootVirtioBlockDevice(dev, openedMetas.get(i));
                if (restorePci) {
                    restoredPciCores.add(dev);
                } else {
                    dev.load(savedDevStates.get(i));
                    physicalBus.registerDevice(dev);
                }
            }
            this.activeAudioHardwareMode = meta.hasKey(VmSnapshotStore.NBT_AUDIO_MODE)
                ? AudioHardwareMode.fromId(meta.getString(VmSnapshotStore.NBT_AUDIO_MODE))
                : AudioHardwareMode.AUTO;
            if (restorePci) {
                PciEcamHostBridge bridge = attachPciHostWithBlocks(restoredPciCores);
                for (int i = 0; i < restoredPciCores.size(); i++) {
                    restoredPciCores.get(i)
                        .load(savedDevStates.get(i));
                }
                if (meta.hasKey(VmSnapshotStore.NBT_XHCI_USB)) {
                    XhciUsbPciDevice xhci = attachXhciUsbToPciHost(bridge);
                    if (xhci != null) {
                        NBTTagCompound xhciTag = meta.getCompoundTag(VmSnapshotStore.NBT_XHCI_USB);
                        if (meta.getBoolean(VmSnapshotStore.NBT_HAS_USB_AUDIO) || xhciTag.hasKey("xhciAudio")) {
                            AudioHostChannel ch = new AudioHostChannel();
                            UsbAudioDevice usb = new UsbAudioDevice(ch);
                            this.audioHostChannel = ch;
                            this.usbAudioDevice = usb;
                            xhci.attachAudioDevice(usb, false);
                            SoundCardEnvironment env = findSoundCardEnvironment();
                            this.attachedSoundCardEnv = env;
                            if (env != null) {
                                env.bindRuntimeDevices(ch, usb, null);
                            }
                            registerAudioHostWithServerManager(ch, env);
                        }
                        xhci.loadState(xhciTag);
                    }
                }
                if (this.audioHostChannel == null
                    && (meta.getBoolean(VmSnapshotStore.NBT_HAS_PCI_AC97)
                        || meta.hasKey(VmSnapshotStore.NBT_PCI_AC97))) {
                    AudioHostChannel ch = new AudioHostChannel();
                    PciAc97AudioDevice ac97 = new PciAc97AudioDevice(cpu.getRam(), ch);
                    bridge.attachDevice(PciAc97AudioDevice.DEFAULT_PCI_SLOT, ac97);
                    if (meta.hasKey(VmSnapshotStore.NBT_PCI_AC97)) {
                        ac97.loadState(meta.getCompoundTag(VmSnapshotStore.NBT_PCI_AC97));
                    }
                    this.audioHostChannel = ch;
                    this.pciAc97AudioDevice = ac97;
                    SoundCardEnvironment env = findSoundCardEnvironment();
                    this.attachedSoundCardEnv = env;
                    if (env != null) {
                        env.bindRuntimeDevices(ch, null, null, ac97, null, null);
                    }
                    registerAudioHostWithServerManager(ch, env);
                } else if (this.audioHostChannel == null
                    && (meta.getBoolean(VmSnapshotStore.NBT_HAS_PCI_HDA)
                        || meta.hasKey(VmSnapshotStore.NBT_PCI_HDA))) {
                    AudioHostChannel ch = new AudioHostChannel();
                    PciHdaAudioDevice hda = new PciHdaAudioDevice(cpu.getRam(), ch);
                    bridge.attachDevice(PciHdaAudioDevice.DEFAULT_PCI_SLOT, hda);
                    if (meta.hasKey(VmSnapshotStore.NBT_PCI_HDA)) {
                        hda.loadState(meta.getCompoundTag(VmSnapshotStore.NBT_PCI_HDA));
                    }
                    this.audioHostChannel = ch;
                    this.pciHdaAudioDevice = hda;
                    SoundCardEnvironment env = findSoundCardEnvironment();
                    this.attachedSoundCardEnv = env;
                    if (env != null) {
                        env.bindRuntimeDevices(ch, null, null, null, hda, null);
                    }
                    registerAudioHostWithServerManager(ch, env);
                }
                bridge.load(meta.getCompoundTag(VmSnapshotStore.NBT_PCI_ECAM));
            }
            if (hasVirtioScsiSnapshot[0]) {
                VirtioScsiDevice scsi = new VirtioScsiDevice(cpu.getRam(), plic);
                scsi.setGuestEjectListener(new VirtioScsiDevice.GuestEjectListener() {

                    @Override
                    public void onGuestEjectRequested(int target) {
                        scsiStorageSyncDirty = true;
                    }
                });
                for (int i = 0; i < restoredScsiMetas.size(); i++) {
                    VmSnapshotStore.ScsiTargetMeta tm = restoredScsiMetas.get(i);
                    VirtioScsiDevice.TargetKind tk = VirtioScsiDevice.TargetKind.valueOf(tm.targetKind);
                    VirtioBlockDevice.BlockBackend backend = restoredScsiBackends[tm.target];
                    boolean isBurner = tm.opticalBurner
                        || (tm.productId != null && tm.productId.contains("Burner"));
                    scsi.attachTarget(tm.target, tk, backend, tm.productId, tm.volumeLabel, false, true, isBurner);
                    VirtioScsiDevice.TargetState ts = scsi.getTarget(tm.target);
                    if (ts != null && i < restoredScsiSenseStates.size()) {
                        ts.loadSenseState(restoredScsiSenseStates.get(i));
                    }
                    String effectiveHostPath = (restoredScsiResolvedPaths[tm.target] != null)
                        ? restoredScsiResolvedPaths[tm.target]
                        : tm.hostPath;
                    ScsiTargetBinding restoredBinding = new ScsiTargetBinding(
                        tm.target,
                        tk,
                        tm.driveComponentAddr,
                        isBurner,
                        tm.fsComponentAddr,
                        effectiveHostPath,
                        tm.fileLength,
                        tm.lastModified,
                        tm.volumeLabel,
                        tm.productId,
                        tm.backingKind,
                        tm.readOnly);
                    if (tk == VirtioScsiDevice.TargetKind.OPTICAL && tm.driveComponentAddr != null) {
                        Component c = findVisibleComponent(tm.driveComponentAddr);
                        if (c != null && c.host() != null) {
                            if (isBurner && c.host() instanceof TileEntityOpticalBurner) {
                                restoredBinding.opticalBurnerRef = new WeakReference<TileEntityOpticalBurner>(
                                    (TileEntityOpticalBurner) c.host());
                            }
                            OpticalDriveSpec curSpec = buildOpticalDriveSpecOnServerThread(
                                tm.driveComponentAddr,
                                isBurner,
                                c.host());
                            if (doesLiveOpticalSpecMatchRestoredTarget(curSpec, tm, effectiveHostPath, backend)) {
                                restoredBinding.opticalMediaIdentity = curSpec.mediaIdentity;
                            } else {
                                restoredBinding.opticalMediaIdentity = (backend != null) ? "__snapshot_mismatch__"
                                    : null;
                                this.scsiStorageSyncDirty = true;
                            }
                        } else {
                            restoredBinding.opticalMediaIdentity = (backend != null) ? "__snapshot_mismatch__" : null;
                            this.scsiStorageSyncDirty = true;
                        }
                    }
                    setScsiTargetBinding(tm.target, restoredBinding);
                }
                scsi.load(savedScsiDevState[0]);
                synchronized (diskAttachmentLock) {
                    this.virtioScsi = scsi;
                }
                physicalBus.registerDevice(scsi);
            }
            ownershipTransferred = true;

            if (restoredFb[0] != null) {
                this.framebuffer = restoredFb[0];
                if (this.nativeSession != null && this.nativeSession.isOpen()) {
                    this.framebuffer.attachNativeSession(this.nativeSession);
                }
                physicalBus.registerDevice(this.framebuffer);
                if (restorePci && this.pciHost != null && meta.hasKey(VmSnapshotStore.NBT_BOCHS_DISPLAY)) {
                    BochsDisplayPciDevice bochs = attachBochsDisplayToPciHost(this.pciHost, this.framebuffer);
                    this.pciHost.load(meta.getCompoundTag(VmSnapshotStore.NBT_PCI_ECAM));
                    if (bochs != null) {
                        bochs.loadState(meta.getCompoundTag(VmSnapshotStore.NBT_BOCHS_DISPLAY));
                    }
                    if (restoredBochsOffscreenVram[0] != null) {
                        try {
                            this.framebuffer.importOffscreenVramSparse(restoredBochsOffscreenVram[0]);
                        } catch (IOException e) {
                            OcRiscVMod.LOG.warn(
                                "Failed to restore Bochs offscreen VRAM ({}): {}",
                                snapFile.getName(),
                                e.getMessage());
                        }
                    }
                }
            }
            if (meta.getBoolean("hasVirtioInput")) {
                this.virtioInput = new VirtioInputDevice(cpu.getRam(), plic, VirtioInputDevice.DeviceRole.KEYBOARD);
                if (meta.hasKey("virtioInput")) {
                    this.virtioInput.load(meta.getCompoundTag("virtioInput"));
                }
                physicalBus.registerDevice(this.virtioInput);
            }
            if (meta.getBoolean(VmSnapshotStore.NBT_HAS_VIRTIO_INPUT_POINTER)
                || meta.hasKey(VmSnapshotStore.NBT_VIRTIO_INPUT_POINTER)) {
                this.virtioInputPointer = new VirtioInputDevice(
                    cpu.getRam(),
                    plic,
                    VirtioInputDevice.DeviceRole.POINTER_TABLET);
                if (meta.hasKey(VmSnapshotStore.NBT_VIRTIO_INPUT_POINTER)) {
                    this.virtioInputPointer.load(meta.getCompoundTag(VmSnapshotStore.NBT_VIRTIO_INPUT_POINTER));
                }
                physicalBus.registerDevice(this.virtioInputPointer);
            }
            if (meta.getBoolean("hasVirtioGpu")) {
                int initW = (this.framebuffer != null) ? this.framebuffer.getWidth() : ScreenT4Buffer.DEFAULT_WIDTH;
                int initH = (this.framebuffer != null) ? this.framebuffer.getHeight() : ScreenT4Buffer.DEFAULT_HEIGHT;
                this.virtioGpu = new VirtioGpuDevice(cpu.getRam(), plic, initW, initH);
                if (meta.hasKey("virtioGpu")) {
                    this.virtioGpu.load(meta.getCompoundTag("virtioGpu"));
                }
                physicalBus.registerDevice(this.virtioGpu);
            }
            if (meta.getBoolean("hasGfxAccel") || meta.hasKey("gfxAccel")) {
                int initW = (this.framebuffer != null) ? this.framebuffer.getWidth() : ScreenT4Buffer.DEFAULT_WIDTH;
                int initH = (this.framebuffer != null) ? this.framebuffer.getHeight() : ScreenT4Buffer.DEFAULT_HEIGHT;
                this.gfxAccel = new GfxAccelDevice(cpu.getRam(), plic, initW, initH);
                if (meta.hasKey("gfxAccel")) {
                    this.gfxAccel.load(meta.getCompoundTag("gfxAccel"));
                }
                if (restoredGfxPixels[0] != null) {
                    try {
                        this.gfxAccel.importSnapshotPixels(restoredGfxPixels[0]);
                    } catch (IOException e) {
                        OcRiscVMod.LOG.warn(
                            "Failed to restore GfxAccel snapshot pixel buffer ({}): {}",
                            snapFile.getName(),
                            e.getMessage());
                    }
                }
                this.virtioGfxChannel = new VirtioGfxChannelDevice(cpu.getRam(), plic, this.gfxAccel);
                if (meta.hasKey("virtioGfxChannel")) {
                    this.virtioGfxChannel.load(meta.getCompoundTag("virtioGfxChannel"));
                }
                physicalBus.registerDevice(this.gfxAccel);
                physicalBus.registerDevice(this.virtioGfxChannel);
            }
            if (meta.getBoolean("hasOcBridge") || meta.hasKey("ocBridge")) {
                this.virtioOcBridge = new VirtioOcBridgeDevice(cpu.getRam(), plic, createOcBridgeHost());
                if (meta.hasKey("ocBridge")) {
                    this.virtioOcBridge.load(meta.getCompoundTag("ocBridge"));
                }
                physicalBus.registerDevice(this.virtioOcBridge);
                OcBridgeEnvironment env = findOcBridgeEnvironment();
                this.attachedOcBridgeEnv = env;
                if (env != null && this.virtioOcBridge.isPortAvailable()) {
                    env.bindRuntimeDevice(this.virtioOcBridge);
                }
            }
            if (this.audioHostChannel == null
                && (meta.getBoolean(VmSnapshotStore.NBT_HAS_VIRTIO_SOUND)
                    || meta.hasKey(VmSnapshotStore.NBT_VIRTIO_SOUND))) {
                AudioHostChannel ch = new AudioHostChannel();
                VirtioSoundDevice vsnd = new VirtioSoundDevice(cpu.getRam(), plic, ch);
                if (meta.hasKey(VmSnapshotStore.NBT_VIRTIO_SOUND)) {
                    vsnd.load(meta.getCompoundTag(VmSnapshotStore.NBT_VIRTIO_SOUND));
                }
                this.audioHostChannel = ch;
                this.virtioSoundDevice = vsnd;
                physicalBus.registerDevice(vsnd);
                SoundCardEnvironment env = findSoundCardEnvironment();
                this.attachedSoundCardEnv = env;
                if (env != null) {
                    env.bindRuntimeDevices(ch, null, vsnd);
                }
                registerAudioHostWithServerManager(ch, env);
            }
            if (this.audioHostChannel == null
                && (meta.getBoolean(VmSnapshotStore.NBT_HAS_ISA_SB16)
                    || meta.hasKey(VmSnapshotStore.NBT_ISA_SB16))) {
                AudioHostChannel ch = new AudioHostChannel();
                IsaSb16AudioDevice sb16 = new IsaSb16AudioDevice(cpu.getRam(), plic, ch);
                if (meta.hasKey(VmSnapshotStore.NBT_ISA_SB16)) {
                    sb16.load(meta.getCompoundTag(VmSnapshotStore.NBT_ISA_SB16));
                }
                this.audioHostChannel = ch;
                this.isaSb16AudioDevice = sb16;
                physicalBus.registerDevice(sb16);
                if (this.pciHost != null) {
                    this.pciHost.getIoWindow()
                        .attachLegacyIoDevice(sb16);
                }
                SoundCardEnvironment env = findSoundCardEnvironment();
                this.attachedSoundCardEnv = env;
                if (env != null) {
                    env.bindRuntimeDevices(ch, null, null, null, null, sb16);
                }
                registerAudioHostWithServerManager(ch, env);
            }
            this.netPolicySyncDirty = true;
            this.peripheralSyncDirty = true;
            if (hasT4DisplayDevices()) {
                this.screenT4WasPixelMode = false;
                this.screenT4WasVirtioGpu = false;
                this.screenT4WasGfxAccel = false;
                this.pendingScreenT4Bind = true;
                wireDirectPresentListeners();
                bindScreenT4IfPresent();
            }

            // Restore architectural CPU registers, FPRs, CSRs, PC, privilege & reservation (RAM already streamed!).
            if (meta.hasKey(VmSnapshotStore.NBT_HARTS_LIST)) {
                NBTTagList hartsList = meta.getTagList(VmSnapshotStore.NBT_HARTS_LIST, 10);
                RiscVCpu[] hartArr = this.harts;
                synchronized (hartLifecycleLock) {
                    for (int h = 0; h < NativeCpuBridge.MAX_HARTS; h++) {
                        hartStates[h] = (h == 0) ? NativeCpuBridge.HART_STATE_STARTED
                            : NativeCpuBridge.HART_STATE_STOPPED;
                    }
                }
                for (int i = 0; i < hartsList.tagCount(); i++) {
                    NBTTagCompound hTag = hartsList.getCompoundTagAt(i);
                    int hid = hTag.getInteger(VmSnapshotStore.NBT_HART_ID);
                    if (hid < 0 || hartArr == null || hid >= hartArr.length || hartArr[hid] == null) {
                        continue;
                    }
                    if (hTag.hasKey(VmSnapshotStore.NBT_HART_CPU)) {
                        hartArr[hid].loadStateWithoutRam(hTag.getCompoundTag(VmSnapshotStore.NBT_HART_CPU));
                    }
                    hartArr[hid].getCsrs()
                        .setHartId(hid);
                    int st = hTag.hasKey(VmSnapshotStore.NBT_HART_STATE)
                        ? hTag.getInteger(VmSnapshotStore.NBT_HART_STATE)
                        : ((hid == 0) ? NativeCpuBridge.HART_STATE_STARTED : NativeCpuBridge.HART_STATE_STOPPED);
                    synchronized (hartLifecycleLock) {
                        hartStates[hid] = st;
                    }
                }
            } else if (meta.hasKey("cpu")) {
                // v2 single-hart snapshot backward compatibility
                cpu.loadStateWithoutRam(meta.getCompoundTag("cpu"));
                cpu.getCsrs()
                    .setHartId(0);
                resetSecondaryHartsStopped();
            }
            if (syscon != null && meta.hasKey("syscon")) {
                syscon.load(meta.getCompoundTag("syscon"));
            }
            if (uart != null && meta.hasKey("uart")) {
                uart.load(meta.getCompoundTag("uart"));
            }
            boolean restoredEdk2OsEntered = restoredEdk2Mode
                && (meta.getBoolean(VmSnapshotStore.NBT_EDK2_OS_ENTERED) || ((cpu.getPc() & (1L << 63)) != 0L));
            if (consoleBridge != null) {
                if (meta.hasKey("console")) {
                    consoleBridge.load(meta.getCompoundTag("console"));
                }
                consoleBridge.setAllowGuestWindowResize(restoredEdk2Mode && !restoredEdk2OsEntered);
            }
            if (virtioConsole != null) {
                if (meta.hasKey("virtioConsole")) {
                    virtioConsole.load(meta.getCompoundTag("virtioConsole"));
                } else if (consoleBridge != null) {
                    virtioConsole.setSize(consoleBridge.getWidth(), consoleBridge.getHeight());
                }
            }
            this.virtioConsoleLastTx = meta.getBoolean("virtioConsoleLastTx");
            this.lastScreenT4ResGen = -1;
            this.pendingConsoleResolutionSync = true;
            this.boundScreenKeyboardsDirty = true;
            this.lastClassicMouseCol = 1;
            this.lastClassicMouseRow = 1;
            wireConsoleAndUart();
            syncLiveConsoleResolutionOnServerThread(this.attachedScreenT4);

            if (meta.hasKey("vmNetEndpoint")) {
                pendingVmNetEndpointState = (NBTTagCompound) meta.getCompoundTag("vmNetEndpoint")
                    .copy();
            } else {
                pendingVmNetEndpointState = null;
            }
            if (meta.hasKey("virtioNet")) {
                pendingVirtioNetState = (NBTTagCompound) meta.getCompoundTag("virtioNet")
                    .copy();
                tryRestorePendingVirtioNet(true);
            } else {
                pendingVirtioNetState = null;
            }

            // Load PLIC & CLINT last so exact pending/claimed IRQs and rebased 10 MHz mtime sync cleanly to CSRs.
            if (plic != null && meta.hasKey("plic")) {
                plic.load(meta.getCompoundTag("plic"));
                RiscVCpu[] hartArr = this.harts;
                int hartCount = (hartArr != null) ? Math.min(this.numHarts, hartArr.length) : 0;
                for (int h = 0; h < hartCount; h++) {
                    if (hartArr[h] != null) {
                        plic.updateHartCsrs(h, hartArr[h].getCsrs());
                    }
                }
            }
            if (clint != null && meta.hasKey("clint")) {
                clint.load(meta.getCompoundTag("clint"));
                RiscVCpu[] hartArr = this.harts;
                int hartCount = (hartArr != null) ? Math.min(this.numHarts, hartArr.length) : 0;
                for (int h = 0; h < hartCount; h++) {
                    if (hartArr[h] != null) {
                        clint.attachHartCsrs(h, hartArr[h].getCsrs());
                    }
                }
            }

            if (meta.hasKey("installedMemoryBytes")) {
                long savedInstalled = meta.getLong("installedMemoryBytes");
                if (savedInstalled > 0L) {
                    this.installedMemoryBytes = Math.max(this.memoryBytes, savedInstalled);
                }
            }

            if (meta.hasKey("uefiRuntime")) {
                DeviceTreeBuilder.setThreadDefaultNumHarts(this.numHarts);
                DeviceTreeBuilder.setThreadDefaultVirtioNet(this.virtioNet != null || this.pendingVirtioNetState != null);
                DeviceTreeBuilder.setThreadDefaultGfxAccel(this.gfxAccel != null);
                DeviceTreeBuilder.setThreadDefaultOcBridge(this.virtioOcBridge != null);
                DeviceTreeBuilder.setThreadDefaultVirtioScsi(this.virtioScsi != null);
                DeviceTreeBuilder.setThreadDefaultVirtioSound(this.virtioSoundDevice != null);
                DeviceTreeBuilder.setThreadDefaultIsaSb16(this.isaSb16AudioDevice != null);
                try {
                    this.uefiFirmware = UefiFirmware.restoreRuntimeState(
                        meta.getCompoundTag("uefiRuntime"),
                        cpu.getRam(),
                        clint,
                        uart,
                        this.installedMemoryBytes,
                        this.framebuffer,
                        this.virtioNet != null || this.pendingVirtioNetState != null,
                        this.virtioNet != null ? this.virtioNet.getMacAddress() : null,
                        this.virtioInput != null || this.virtioInputPointer != null,
                        this.virtioGpu != null);
                } finally {
                    DeviceTreeBuilder.setThreadDefaultIsaSb16(false);
                    DeviceTreeBuilder.setThreadDefaultVirtioSound(false);
                    DeviceTreeBuilder.setThreadDefaultVirtioScsi(false);
                    DeviceTreeBuilder.setThreadDefaultOcBridge(false);
                    DeviceTreeBuilder.setThreadDefaultGfxAccel(false);
                    DeviceTreeBuilder.setThreadDefaultVirtioNet(false);
                    DeviceTreeBuilder.setThreadDefaultNumHarts(1);
                }
            } else {
                this.uefiFirmware = null;
            }

            this.initialized = meta.getBoolean("initialized");
            this.linuxMode = meta.getBoolean("linuxMode");
            this.waitingForSignal = meta.getBoolean("waitingForSignal");
            this.waitDeadlineWorldTime = meta.getLong("waitDeadline");
            this.waitOutPtr = meta.getLong("waitOutPtr");
            this.waitOutCap = meta.getLong("waitOutCap");
            this.pendingOverflowResult = meta.hasKey("pendingOverflow") ? meta.getByteArray("pendingOverflow") : null;
            this.pendingSync = null;
            this.bufferedSignal = null;
            this.pendingExternalSnapshot = null;
            this.snapshotWrittenThisLifecycle = false;
            this.lastWrittenSnapshotPointer = null;

            if (restoredEdk2Mode) {
                File nvDir = UefiNvramStore.resolveNvramDirectory(collectAttachedHostFiles());
                String savedNvName = meta.hasKey(VmSnapshotStore.NBT_EDK2_NVRAM_FILE_NAME)
                    ? meta.getString(VmSnapshotStore.NBT_EDK2_NVRAM_FILE_NAME)
                    : null;
                if (savedNvName == null || savedNvName.isEmpty()) {
                    savedNvName = UefiNvramStore.buildNvramFileName(resolveMachineAddress());
                }
                File resolvedNv = UefiNvramStore.resolveSafeNvramFile(nvDir, savedNvName);
                if (resolvedNv == null) {
                    savedNvName = UefiNvramStore.buildNvramFileName(resolveMachineAddress());
                    resolvedNv = UefiNvramStore.resolveSafeNvramFile(nvDir, savedNvName);
                }
                restoredNvramName = savedNvName;
                restoredNvramFile = resolvedNv;

                this.pflash0 = restoredPf0;
                this.pflash1 = restoredPf1;
                this.fwCfg = restoredFwCfg;
                this.goldfishRtc = restoredRtc;
                this.edk2NvramFileName = restoredNvramName;
                this.edk2NvramFile = restoredNvramFile;
                this.edk2Mode = true;
                this.edk2OsEntered = restoredEdk2OsEntered;
                this.edk2ExitBootServicesObserved = meta.hasKey(VmSnapshotStore.NBT_EDK2_EXIT_BOOT_SERVICES)
                    ? (meta.getBoolean(VmSnapshotStore.NBT_EDK2_EXIT_BOOT_SERVICES) || restoredEdk2OsEntered)
                    : restoredEdk2OsEntered;
                this.edk2PreOsGpuScanoutSeen = false;

                physicalBus.registerDevice(restoredPf0);
                physicalBus.registerDevice(restoredPf1);
                physicalBus.registerDevice(restoredFwCfg);
                physicalBus.registerDevice(restoredRtc);

                // Attach PFlash0 & PFlash1 to NativeExecutionSession BEFORE syncCpuToNativeIfActive()!
                if (nativeSession != null && nativeSession.isOpen()) {
                    nativeSession.attachPFlash(0, restoredPf0);
                    nativeSession.attachPFlash(1, restoredPf1);
                }
            }

            if (nativeSession != null && nativeSession.isOpen()) {
                nativeSession.setJitEnabled(OcRiscVConfig.enableNativeJit);
                synchronized (telemetryLock) {
                    refreshNativeTelemetryLocked(nativeSession);
                }
            }
            registerActiveArchitecture(this.machine, this);
            syncCpuToNativeIfActive();

            // Immediately consume/delete the .ocsnap file on successful resume so a future hard
            // host crash without clean shutdown can NEVER replay an old snapshot against newer disks!
            VmSnapshotStore.deleteQuietly(snapFile);

            OcRiscVMod.LOG.info(
                "Restored external RISC-V VM snapshot {} ({} RAM pages, {} VirtIO block(s) in {} ms)",
                snapFile.getName(),
                res.ramPagesRestored,
                virtioBlocks.size(),
                res.elapsedMillis);
            return true;
        } finally {
            if (!ownershipTransferred) {
                closeBackendsQuietly(openedBackends);
                for (int t = 0; t < restoredScsiBackends.length; t++) {
                    closeBackendQuietly(restoredScsiBackends[t]);
                }
            }
        }
    }

    private static VmSnapshotStore.BackingKind inferScsiBackingKind(VirtioBlockDevice.BlockBackend b) {
        if (b == null) {
            return VmSnapshotStore.BackingKind.EMPTY;
        }
        if (b instanceof SparseDiskBlockBackend) {
            return VmSnapshotStore.BackingKind.HDD_SVHD;
        }
        if (b instanceof OpticalScsiMediaBackend) {
            return ((OpticalScsiMediaBackend) b).isBurnerCapable() ? VmSnapshotStore.BackingKind.OPTICAL_BURNER
                : VmSnapshotStore.BackingKind.CDROM_ISO;
        }
        if (b instanceof VirtioBlockDevice.FileBlockBackend) {
            return b.isReadOnly() ? VmSnapshotStore.BackingKind.CDROM_ISO : VmSnapshotStore.BackingKind.HDD_RAW;
        }
        if (b instanceof OcFloppyBlockBackend) {
            return VmSnapshotStore.BackingKind.FLOPPY;
        }
        if (b instanceof UnmanagedOcDriveBackend) {
            return VmSnapshotStore.BackingKind.UNMANAGED_DRIVE;
        }
        return VmSnapshotStore.BackingKind.MEMORY_IMG;
    }

    private boolean hasAttachedScsiTargets() {
        if (virtioScsi == null) {
            return false;
        }
        for (int t = 0; t < VirtioScsiDevice.MAX_TARGETS; t++) {
            if (scsiTargetBindings[t] != null || virtioScsi.getTarget(t) != null) {
                return true;
            }
        }
        return false;
    }

    private boolean shouldPersistConsoleInChunkNbt() {
        OcConsoleBridge bridge = this.consoleBridge;
        return bridge != null && !bridge.isGuestWindowResized()
            && (bridge.getWidth() * bridge.getHeight() <= 160 * 50);
    }

    @Override
    public void save(NBTTagCompound nbt) {
        if (cpu == null) {
            return;
        }
        // 0. If a deferred external snapshot is still awaiting OC network component connect, preserve
        // its chunk NBT pointer intact instead of wiping it with an uninitialized marker!
        PendingExternalSnapshot pending = this.pendingExternalSnapshot;
        if (pending != null) {
            NBTTagCompound pointerTag = new NBTTagCompound();
            long memOut = (memoryBytes > 0L) ? memoryBytes : pending.savedMemoryBytes;
            pointerTag.setInteger("memoryBytes", (int) Math.min(memOut, (long) Integer.MAX_VALUE));
            pointerTag.setLong("memoryBytesLong", memOut);
            pointerTag.setBoolean("initialized", false);
            pointerTag.setBoolean("linuxMode", false);
            pointerTag.setBoolean(NBT_COLD_BOOT_ON_RELOAD, false);
            pointerTag.setString(NBT_EXT_SNAPSHOT_ID, pending.snapshotId);
            pointerTag.setString(NBT_EXT_SNAPSHOT_FILE, pending.fileName);
            if (shouldPersistConsoleInChunkNbt()) {
                NBTTagCompound consoleTag = new NBTTagCompound();
                consoleBridge.save(consoleTag);
                pointerTag.setTag("console", consoleTag);
            } else if (pending.consoleFallbackTag != null && pending.consoleFallbackTag.hasKey("console")) {
                pointerTag.setTag(
                    "console",
                    pending.consoleFallbackTag.getCompoundTag("console")
                        .copy());
            }
            nbt.setTag(NBT_ROOT, pointerTag);
            return;
        }
        // 0b. If an atomic external snapshot was already written during this unload/shutdown
        // lifecycle (with runThreaded() quiesced until close()), return a copy of its exact
        // pointer NBT on repeat save() calls rather than clobbering it with coldBootOnReload=true
        // or rewriting the deterministic .ocsnap file with a conflicting snapshotId.
        NBTTagCompound cachedPointer = this.lastWrittenSnapshotPointer;
        if (this.snapshotWrittenThisLifecycle && cachedPointer != null) {
            nbt.setTag(NBT_ROOT, cachedPointer.copy());
            return;
        }
        boolean shutdownOrUnload = shouldWriteExternalSnapshot();
        long allocatedRamBytes = (long) cpu.getRam()
            .getAllocatedPageCount() * (long) RamMemory.PAGE_SIZE;

        // 1. Server shutdown or chunk/world unload of a live Linux or large-RAM VM:
        // flush all virtual disks synchronously and atomically stream full VM state to an external
        // .ocsnap file while keeping Minecraft chunk NBT < 2 KiB!
        boolean hasExternalDevices = !virtioBlocks.isEmpty() || hasAttachedScsiTargets()
            || uefiFirmware != null
            || edk2Mode
            || hasT4DisplayDevices()
            || hasOcBridge()
            || hasSoundCardAudio();
        if (shutdownOrUnload && initialized
            && (linuxMode || edk2Mode || allocatedRamBytes > (long) MAX_INLINE_NBT_RAM_BYTES)
            && (uefiFirmware == null || uefiFirmware.isBootServicesExited())) {
            pauseAllHarts();
            NBTTagCompound extPointer;
            try {
                flushT4BufferBeforeSnapshot();
                pullAllHartsFromNativeIfActive();
                flushVirtioBlocks(true);
                flushUefiNvram(true);
                extPointer = tryWriteExternalSnapshot();
            } finally {
                resumeAllHarts();
            }
            if (extPointer != null) {
                this.pendingUnloadSnapshot = false;
                this.lastWrittenSnapshotPointer = (NBTTagCompound) extPointer.copy();
                this.snapshotWrittenThisLifecycle = true;
                nbt.setTag(NBT_ROOT, extPointer);
                return;
            }
        } else if (shutdownOrUnload) {
            if (initialized && uefiFirmware != null && !uefiFirmware.isBootServicesExited()) {
                OcRiscVMod.LOG.info(
                    "Skipping external RISC-V VM snapshot for machine {} during shutdown/unload: UEFI Boot Services still active (pre-ExitBootServices); VM will cold-boot on reload.",
                    resolveMachineAddress());
            } else if (!initialized) {
                OcRiscVMod.LOG.debug(
                    "Skipping external RISC-V VM snapshot for machine {} during shutdown/unload: VM is not initialized yet.",
                    resolveMachineAddress());
            } else {
                OcRiscVMod.LOG.debug(
                    "Using inline NBT snapshot for small M-mode RISC-V VM {} during shutdown/unload ({} bytes allocated RAM).",
                    resolveMachineAddress(),
                    allocatedRamBytes);
            }
        }

        // 2. Routine 45-second world autosave (zero-lag fast path) or fallback when external
        // snapshot storage is unavailable / VM is pre-ExitBootServices.
        flushVirtioBlocks(shutdownOrUnload);
        flushUefiNvram(shutdownOrUnload);
        this.pendingUnloadSnapshot = false;

        NBTTagCompound tag = new NBTTagCompound();
        tag.setInteger("memoryBytes", (int) Math.min(memoryBytes, (long) Integer.MAX_VALUE));
        tag.setLong("memoryBytesLong", memoryBytes);

        if (allocatedRamBytes > (long) MAX_INLINE_NBT_RAM_BYTES || ((linuxMode || edk2Mode) && hasExternalDevices)) {
            // Large guest RAM or Linux VMs with external VirtIO/UEFI devices must NEVER dump RAM
            // inline into chunk NBT during 45-second autosaves (preventing 3-27s server freezes,
            // 500 MiB+ GC spikes, and broken partial restores without VirtIO disks). Persistent OS
            // state lives on .svhd virtual disks, and clean server shutdowns / chunk unloads write
            // atomic external .ocsnap snapshots above.
            tag.setBoolean("initialized", false);
            tag.setBoolean("linuxMode", false);
            tag.setBoolean(NBT_COLD_BOOT_ON_RELOAD, true);
            if (shouldPersistConsoleInChunkNbt()) {
                NBTTagCompound consoleTag = new NBTTagCompound();
                consoleBridge.save(consoleTag);
                tag.setTag("console", consoleTag);
            }
            nbt.setTag(NBT_ROOT, tag);
            return;
        }

        pauseAllHarts();
        try {
            pullCpuFromNativeIfActive();
            tag.setBoolean("initialized", initialized);
            tag.setBoolean("linuxMode", linuxMode);
            tag.setBoolean("waitingForSignal", waitingForSignal);
            tag.setLong("waitDeadline", waitDeadlineWorldTime);
            tag.setLong("waitOutPtr", waitOutPtr);
            tag.setLong("waitOutCap", waitOutCap);
            if (pendingOverflowResult != null) {
                tag.setByteArray("pendingOverflow", pendingOverflowResult);
            }

            NBTTagCompound cpuTag = new NBTTagCompound();
            cpu.save(cpuTag);
            tag.setTag("cpu", cpuTag);

            if (syscon != null) {
                NBTTagCompound sysconTag = new NBTTagCompound();
                syscon.save(sysconTag);
                tag.setTag("syscon", sysconTag);
            }
            if (clint != null) {
                NBTTagCompound clintTag = new NBTTagCompound();
                clint.save(clintTag);
                tag.setTag("clint", clintTag);
            }
            if (plic != null) {
                NBTTagCompound plicTag = new NBTTagCompound();
                plic.save(plicTag);
                tag.setTag("plic", plicTag);
            }
            if (uart != null) {
                NBTTagCompound uartTag = new NBTTagCompound();
                uart.save(uartTag);
                tag.setTag("uart", uartTag);
            }
            if (consoleBridge != null) {
                NBTTagCompound consoleTag = new NBTTagCompound();
                consoleBridge.save(consoleTag);
                tag.setTag("console", consoleTag);
            }
            if (virtioConsole != null) {
                NBTTagCompound vconTag = new NBTTagCompound();
                virtioConsole.save(vconTag);
                tag.setTag("virtioConsole", vconTag);
            }
            if (virtioScsi != null) {
                NBTTagCompound scsiInlineTag = new NBTTagCompound();
                virtioScsi.save(scsiInlineTag);
                tag.setTag("virtioScsiInline", scsiInlineTag);
            }
            if (virtioNet != null) {
                NBTTagCompound netTag = new NBTTagCompound();
                virtioNet.save(netTag);
                tag.setTag("virtioNet", netTag);
            } else if (pendingVirtioNetState != null) {
                tag.setTag("virtioNet", pendingVirtioNetState.copy());
            }
            if (vmNetEndpoint != null) {
                NBTTagCompound epTag = new NBTTagCompound();
                vmNetEndpoint.save(epTag);
                tag.setTag("vmNetEndpoint", epTag);
            } else if (pendingVmNetEndpointState != null) {
                tag.setTag("vmNetEndpoint", pendingVmNetEndpointState.copy());
            }

            nbt.setTag(NBT_ROOT, tag);
        } finally {
            resumeAllHarts();
        }
    }

    @Override
    public void load(NBTTagCompound nbt) {
        stopAndJoinAllHartThreads();
        synchronized (hartLifecycleLock) {
            resetHartStopStateIfNoLiveHartsLocked();
        }
        setCachedMachineState(true, false);
        clearPendingPasteQueues(false);
        if (!nbt.hasKey(NBT_ROOT)) {
            return;
        }
        this.snapshotWrittenThisLifecycle = false;
        this.lastWrittenSnapshotPointer = null;
        NBTTagCompound tag = nbt.getCompoundTag(NBT_ROOT);
        long savedMem = tag.hasKey("memoryBytesLong") ? tag.getLong("memoryBytesLong")
            : (long) tag.getInteger("memoryBytes");
        if (cpu == null) {
            if (memoryBytes <= 0L && savedMem > 0L) {
                memoryBytes = Math.min(Math.min(savedMem, OcRiscVConfig.getMaxRamBytes()), RamMemory.MAX_RAM_BYTES);
            }
            if (memoryBytes > 0L) {
                initPlatform(new RamMemory(RamMemory.RAM_BASE, memoryBytes));
            }
        }
        if (cpu == null) {
            return;
        }

        // 1. Check for an atomic external shutdown/unload VM snapshot pointer first!
        if (tag.hasKey(NBT_EXT_SNAPSHOT_ID) && tag.hasKey(NBT_EXT_SNAPSHOT_FILE)) {
            String snapId = tag.getString(NBT_EXT_SNAPSHOT_ID);
            String snapFile = tag.getString(NBT_EXT_SNAPSHOT_FILE);
            if (!snapId.isEmpty() && !snapFile.isEmpty()) {
                NBTTagCompound consoleFallback = tag.hasKey("console") ? (NBTTagCompound) tag.copy() : null;
                if (consoleBridge != null && tag.hasKey("console")) {
                    consoleBridge.load(tag.getCompoundTag("console"));
                }
                this.pendingExternalSnapshot = new PendingExternalSnapshot(snapId, snapFile, savedMem, consoleFallback);
                tryRestorePendingExternalSnapshot(false);
                return;
            }
        }

        boolean coldBoot = tag.getBoolean(NBT_COLD_BOOT_ON_RELOAD);
        if (!coldBoot && tag.getBoolean("linuxMode") && tag.hasKey("cpu")) {
            NBTTagCompound cpuTag = tag.getCompoundTag("cpu");
            int legacyRamBytes = 0;
            if (cpuTag.hasKey("ramSparseZlib")) {
                legacyRamBytes = cpuTag.getByteArray("ramSparseZlib").length;
            } else if (cpuTag.hasKey("ramZlib")) {
                legacyRamBytes = cpuTag.getByteArray("ramZlib").length;
            }
            if (legacyRamBytes > MAX_LEGACY_LINUX_NBT_COMPRESSED_BYTES) {
                OcRiscVMod.LOG.info(
                    "Skipping oversized legacy Linux RAM NBT snapshot ({} KiB compressed); performing clean cold boot so VirtIO disks re-attach cleanly without server lag.",
                    legacyRamBytes / 1024);
                coldBoot = true;
            }
        }

        if (coldBoot) {
            resetToColdBootState(tag);
            return;
        }

        detachEdk2Devices(false);
        initialized = tag.getBoolean("initialized");
        linuxMode = tag.getBoolean("linuxMode");
        waitingForSignal = tag.getBoolean("waitingForSignal");
        waitDeadlineWorldTime = tag.getLong("waitDeadline");
        waitOutPtr = tag.getLong("waitOutPtr");
        waitOutCap = tag.getLong("waitOutCap");
        pendingOverflowResult = tag.hasKey("pendingOverflow") ? tag.getByteArray("pendingOverflow") : null;
        pendingSync = null;
        bufferedSignal = null;
        pendingExternalSnapshot = null;

        if (tag.hasKey("cpu")) {
            cpu.load(tag.getCompoundTag("cpu"));
        }
        if (syscon != null && tag.hasKey("syscon")) {
            syscon.load(tag.getCompoundTag("syscon"));
        }
        if (clint != null && tag.hasKey("clint")) {
            clint.load(tag.getCompoundTag("clint"));
            clint.attachCsrs(cpu.getCsrs());
        }
        if (plic != null && tag.hasKey("plic")) {
            plic.load(tag.getCompoundTag("plic"));
            plic.updateCsrs(cpu.getCsrs());
        }
        if (uart != null && tag.hasKey("uart")) {
            uart.load(tag.getCompoundTag("uart"));
        }
        if (consoleBridge != null) {
            if (tag.hasKey("console")) {
                consoleBridge.load(tag.getCompoundTag("console"));
            }
            consoleBridge.setAllowGuestWindowResize(false);
        }
        if (virtioConsole != null) {
            if (tag.hasKey("virtioConsole")) {
                virtioConsole.load(tag.getCompoundTag("virtioConsole"));
            } else if (consoleBridge != null) {
                virtioConsole.setSize(consoleBridge.getWidth(), consoleBridge.getHeight());
            }
        }
        if (tag.hasKey("virtioScsiInline")) {
            closeVirtioScsi();
            VirtioScsiDevice restoredScsi = new VirtioScsiDevice(cpu.getRam(), plic);
            restoredScsi.setGuestEjectListener(new VirtioScsiDevice.GuestEjectListener() {

                @Override
                public void onGuestEjectRequested(int target) {
                    scsiStorageSyncDirty = true;
                }
            });
            restoredScsi.load(tag.getCompoundTag("virtioScsiInline"));
            synchronized (diskAttachmentLock) {
                this.virtioScsi = restoredScsi;
            }
            physicalBus.registerDevice(restoredScsi);
        }
        this.lastScreenT4ResGen = -1;
        this.pendingConsoleResolutionSync = true;
        this.boundScreenKeyboardsDirty = true;
        this.lastClassicMouseCol = 1;
        this.lastClassicMouseRow = 1;
        wireConsoleAndUart();
        syncLiveConsoleResolutionOnServerThread(this.attachedScreenT4);
        if (tag.hasKey("vmNetEndpoint")) {
            pendingVmNetEndpointState = (NBTTagCompound) tag.getCompoundTag("vmNetEndpoint")
                .copy();
        } else {
            pendingVmNetEndpointState = null;
        }
        if (tag.hasKey("virtioNet")) {
            pendingVirtioNetState = (NBTTagCompound) tag.getCompoundTag("virtioNet")
                .copy();
            tryRestorePendingVirtioNet(true);
        } else {
            pendingVirtioNetState = null;
        }
        if (nativeSession != null && nativeSession.isOpen()) {
            nativeSession.setJitEnabled(OcRiscVConfig.enableNativeJit);
            synchronized (telemetryLock) {
                refreshNativeTelemetryLocked(nativeSession);
            }
        }
        registerActiveArchitecture(this.machine, this);
        syncCpuToNativeIfActive();
    }

    private BootFsView createBootFsViewOnServerThread(String fsAddr, li.cil.oc.api.fs.FileSystem directFs,
        String label) {
        Component fsComp = (fsAddr != null && !fsAddr.isEmpty()) ? findVisibleComponent(fsAddr) : null;
        boolean isRaid = OcRaidHelper.unwrapRaidFromComponent(fsComp) != null;
        long effectiveCapacityBytes = OcRaidHelper.resolveEffectiveCapacityBytes(fsComp, safeSpaceTotal(directFs));
        return new BootFsView(fsAddr, directFs, label, effectiveCapacityBytes, isRaid);
    }

    private final class BootFsView {

        final String fsAddr;
        final li.cil.oc.api.fs.FileSystem directFs;
        final String label;
        final long effectiveCapacityBytes;
        final boolean isRaid;

        BootFsView(String fsAddr, li.cil.oc.api.fs.FileSystem directFs, String label) {
            this(fsAddr, directFs, label, safeSpaceTotal(directFs), false);
        }

        BootFsView(String fsAddr, li.cil.oc.api.fs.FileSystem directFs, String label, long effectiveCapacityBytes,
            boolean isRaid) {
            this.fsAddr = fsAddr;
            this.directFs = directFs;
            this.label = label;
            this.effectiveCapacityBytes = effectiveCapacityBytes;
            this.isRaid = isRaid;
        }

        boolean exists(String path) {
            if (directFs != null) {
                try {
                    return directFs.exists(path);
                } catch (Throwable ignored) {
                    return false;
                }
            }
            if (fsAddr == null) {
                return false;
            }
            try {
                Object[] res = machine.invoke(fsAddr, "exists", new Object[] { path });
                return res != null && res.length > 0 && Boolean.TRUE.equals(res[0]);
            } catch (Throwable ignored) {
                return false;
            }
        }

        String[] list(String dirPath) {
            if (directFs != null) {
                try {
                    return directFs.list(dirPath);
                } catch (Throwable ignored) {
                    return null;
                }
            }
            return listOcDirectory(fsAddr, dirPath);
        }
    }

    private static final class FileReadOutcome {

        static final FileReadOutcome MISSING = new FileReadOutcome(null, false, 0L);

        final byte[] data;
        final boolean tooLarge;
        final long fileSize;

        private FileReadOutcome(byte[] data, boolean tooLarge, long fileSize) {
            this.data = data;
            this.tooLarge = tooLarge;
            this.fileSize = fileSize;
        }

        static FileReadOutcome ok(byte[] data) {
            return new FileReadOutcome(data, false, data != null ? data.length : 0L);
        }

        static FileReadOutcome tooLarge(long size) {
            return new FileReadOutcome(null, true, size);
        }
    }

    static final class BootConfigEntry {

        final String kernelPath;
        final String initrdPath;
        final String cmdline;

        BootConfigEntry(String kernelPath, String initrdPath, String cmdline) {
            this.kernelPath = kernelPath;
            this.initrdPath = initrdPath;
            this.cmdline = cmdline;
        }
    }

    private static final class RankedPath {

        static final Comparator<RankedPath> COMPARATOR = new Comparator<RankedPath>() {

            @Override
            public int compare(RankedPath a, RankedPath b) {
                if (a.priority != b.priority) {
                    return a.priority - b.priority;
                }
                return a.path.compareTo(b.path);
            }
        };

        final int priority;
        final String path;

        RankedPath(int priority, String path) {
            this.priority = priority;
            this.path = path;
        }
    }

    private static final class PendingExternalSnapshot {

        final String snapshotId;
        final String fileName;
        final long savedMemoryBytes;
        final NBTTagCompound consoleFallbackTag;
        int deferredRetryAttempts;
        boolean sleepBeforeNextRetry;

        PendingExternalSnapshot(String snapshotId, String fileName, long savedMemoryBytes,
            NBTTagCompound consoleFallbackTag) {
            this.snapshotId = snapshotId;
            this.fileName = fileName;
            this.savedMemoryBytes = savedMemoryBytes;
            this.consoleFallbackTag = consoleFallbackTag;
        }
    }

    private static final class UnmanagedDriveSpec {

        final VirtioBlockDevice.BlockBackend backend;
        final String label;
        final String componentAddr;

        UnmanagedDriveSpec(VirtioBlockDevice.BlockBackend backend, String label, String componentAddr) {
            this.backend = backend;
            this.label = label;
            this.componentAddr = componentAddr;
        }
    }

    private static boolean doesLiveOpticalSpecMatchRestoredTarget(OpticalDriveSpec curSpec,
        VmSnapshotStore.ScsiTargetMeta tm, String resolvedHostPath, VirtioBlockDevice.BlockBackend backend) {
        if (curSpec == null || tm == null) {
            return false;
        }
        String expectedPath = (resolvedHostPath != null && !resolvedHostPath.isEmpty()) ? resolvedHostPath
            : tm.hostPath;
        if (backend == null) {
            return !curSpec.hasDisc;
        }
        if (!curSpec.hasDisc) {
            return false;
        }
        if (tm.discMediaType != null && !tm.discMediaType.isEmpty()) {
            if (curSpec.mediaType == null || !tm.discMediaType.equals(curSpec.mediaType.name())) {
                return false;
            }
        }
        if (tm.discUuid != null && !tm.discUuid.isEmpty()) {
            if (!tm.discUuid.equals(curSpec.discUuid)) {
                return false;
            }
        } else if (curSpec.discUuid != null && !curSpec.discUuid.isEmpty()
            && tm.backingKind != VmSnapshotStore.BackingKind.CDROM_ISO) {
                return false;
            }

        if (tm.backingKind == VmSnapshotStore.BackingKind.OPTICAL_BURNER) {
            if (tm.writtenBytes <= 0L) {
                return !curSpec.hasBurnedIso && (curSpec.serverIsoName == null || curSpec.serverIsoName.isEmpty())
                    && !curSpec.finalized;
            }
            if (curSpec.finalized != tm.finalized) {
                return false;
            }
            if (curSpec.isoFile == null || expectedPath == null || expectedPath.isEmpty()) {
                return false;
            }
            return canonicalOrAbsPath(curSpec.isoFile).equals(canonicalOrAbsPath(new File(expectedPath)));
        }

        if (tm.backingKind == VmSnapshotStore.BackingKind.CDROM_ISO) {
            if (tm.writtenBytes <= 0L && (expectedPath == null || expectedPath.isEmpty())) {
                return curSpec.isoFile == null;
            }
            if (curSpec.isoFile == null || expectedPath == null || expectedPath.isEmpty()) {
                return false;
            }
            return canonicalOrAbsPath(curSpec.isoFile).equals(canonicalOrAbsPath(new File(expectedPath)));
        }
        return false;
    }

    private static final class OpticalDriveSpec {

        final String driveAddr;
        final boolean isBurner;
        final boolean guiBusy;
        final boolean hasDisc;
        final boolean stubHost;
        final DiscMediaType mediaType;
        final String discUuid;
        final long capacityBytes;
        final boolean hasBurnedIso;
        final boolean finalized;
        final String serverIsoName;
        final File isoFile;
        final File burnedIsoTargetFile;
        final String discLabel;
        final String mountedFsAddr;
        final double availableEnergy;
        final String mediaIdentity;

        OpticalDriveSpec(String driveAddr, boolean isBurner, boolean guiBusy, boolean hasDisc, boolean stubHost,
            DiscMediaType mediaType, String discUuid, long capacityBytes, boolean hasBurnedIso, boolean finalized,
            String serverIsoName, File isoFile, File burnedIsoTargetFile, String discLabel, String mountedFsAddr,
            double availableEnergy, String mediaIdentity) {
            this.driveAddr = driveAddr;
            this.isBurner = isBurner;
            this.guiBusy = guiBusy;
            this.hasDisc = hasDisc;
            this.stubHost = stubHost;
            this.mediaType = mediaType;
            this.discUuid = discUuid;
            this.capacityBytes = capacityBytes;
            this.hasBurnedIso = hasBurnedIso;
            this.finalized = finalized;
            this.serverIsoName = serverIsoName;
            this.isoFile = isoFile;
            this.burnedIsoTargetFile = burnedIsoTargetFile;
            this.discLabel = discLabel;
            this.mountedFsAddr = mountedFsAddr;
            this.availableEnergy = availableEnergy;
            this.mediaIdentity = mediaIdentity;
        }

        static OpticalDriveSpec empty(String driveAddr, boolean isBurner, boolean guiBusy, String mountedFsAddr,
            double availableEnergy) {
            return new OpticalDriveSpec(
                driveAddr,
                isBurner,
                guiBusy,
                false,
                false,
                null,
                null,
                0L,
                false,
                false,
                null,
                null,
                null,
                null,
                mountedFsAddr,
                availableEnergy,
                null);
        }
    }

    private static final class DiskDriveSpec {

        final String driveAddr;
        final String mediaFsAddr;

        DiskDriveSpec(String driveAddr, String mediaFsAddr) {
            this.driveAddr = driveAddr;
            this.mediaFsAddr = mediaFsAddr;
        }
    }

    private static final class InitialScsiTarget {

        final int target;
        final VirtioScsiDevice.TargetKind kind;
        final VirtioBlockDevice.BlockBackend backend;
        final String driveComponentAddr;
        final boolean isOpticalBurner;
        final String fsComponentAddr;
        final String hostPath;
        final long hostFileLen;
        final long hostFileMtime;
        final String label;
        final String productId;
        final VmSnapshotStore.BackingKind backingKind;
        final boolean readOnly;
        String opticalMediaIdentity;

        InitialScsiTarget(int target, VirtioScsiDevice.TargetKind kind, VirtioBlockDevice.BlockBackend backend,
            String driveComponentAddr, boolean isOpticalBurner, String fsComponentAddr, String hostPath,
            long hostFileLen, long hostFileMtime, String label, String productId,
            VmSnapshotStore.BackingKind backingKind, boolean readOnly) {
            this.target = target;
            this.kind = kind;
            this.backend = backend;
            this.driveComponentAddr = driveComponentAddr;
            this.isOpticalBurner = isOpticalBurner;
            this.fsComponentAddr = fsComponentAddr;
            this.hostPath = hostPath;
            this.hostFileLen = hostFileLen;
            this.hostFileMtime = hostFileMtime;
            this.label = label;
            this.productId = productId;
            this.backingKind = backingKind;
            this.readOnly = readOnly;
        }
    }

    private static final class ScsiTargetBinding {

        final int target;
        final VirtioScsiDevice.TargetKind kind;
        final String driveComponentAddr;
        final boolean isOpticalBurner;
        volatile String fsComponentAddr;
        volatile String hostPath;
        long hostFileLen;
        long hostFileMtime;
        String opticalMediaIdentity;
        String failedOpticalMediaIdentity;
        String failedHostPath;
        long failedHostFileLen;
        long failedHostFileMtime;
        String failedFsComponentAddr;
        long failedFsRetryAfterMs;
        WeakReference<TileEntityOpticalBurner> opticalBurnerRef;
        String label;
        String productId;
        VmSnapshotStore.BackingKind backingKind;
        boolean readOnly;

        ScsiTargetBinding(int target, VirtioScsiDevice.TargetKind kind, String driveComponentAddr,
            boolean isOpticalBurner, String fsComponentAddr, String hostPath, long hostFileLen, long hostFileMtime,
            String label, String productId, VmSnapshotStore.BackingKind backingKind, boolean readOnly) {
            this.target = target;
            this.kind = kind;
            this.driveComponentAddr = driveComponentAddr;
            this.isOpticalBurner = isOpticalBurner;
            this.fsComponentAddr = fsComponentAddr;
            this.hostPath = hostPath;
            this.hostFileLen = hostFileLen;
            this.hostFileMtime = hostFileMtime;
            this.label = label;
            this.productId = productId;
            this.backingKind = backingKind;
            this.readOnly = readOnly;
        }
    }

    private static final class AudioHostLocation {

        final UUID hostUuid;
        final int dimId;
        final double hostX;
        final double hostY;
        final double hostZ;

        AudioHostLocation(UUID hostUuid, int dimId, double hostX, double hostY, double hostZ) {
            this.hostUuid = hostUuid;
            this.dimId = dimId;
            this.hostX = hostX;
            this.hostY = hostY;
            this.hostZ = hostZ;
        }
    }

    private static final class DeferredBootScanPlan {

        final List<OpticalDriveSpec> opticalDrives;
        final List<File> opticalIsoFiles;
        final List<DiskDriveSpec> diskDrives;
        final List<BootFsView> fsViews;
        final String tmpAddr;
        final List<UnmanagedDriveSpec> unmanagedDrives;
        final String eepromCmdline;
        final String eepromDataCmdline;
        final OcInternetAccessPolicy activeNetPolicy;
        final IScreenT4Host screenT4;
        final boolean soundCardPresent;
        final SoundCardEnvironment soundCardEnv;
        final AudioHostLocation audioHostLocation;
        final boolean forceEdk2;
        final boolean resetEdk2Nvram;

        DeferredBootScanPlan(List<OpticalDriveSpec> opticalDrives, List<File> opticalIsoFiles,
            List<DiskDriveSpec> diskDrives, List<BootFsView> fsViews, String tmpAddr,
            List<UnmanagedDriveSpec> unmanagedDrives, String eepromCmdline, String eepromDataCmdline,
            OcInternetAccessPolicy activeNetPolicy, IScreenT4Host screenT4, boolean soundCardPresent,
            SoundCardEnvironment soundCardEnv, AudioHostLocation audioHostLocation, boolean forceEdk2,
            boolean resetEdk2Nvram) {
            this.opticalDrives = opticalDrives;
            this.opticalIsoFiles = opticalIsoFiles;
            this.diskDrives = diskDrives;
            this.fsViews = fsViews;
            this.tmpAddr = tmpAddr;
            this.unmanagedDrives = unmanagedDrives;
            this.eepromCmdline = eepromCmdline;
            this.eepromDataCmdline = eepromDataCmdline;
            this.activeNetPolicy = activeNetPolicy;
            this.screenT4 = screenT4;
            this.soundCardPresent = soundCardPresent;
            this.soundCardEnv = soundCardEnv;
            this.audioHostLocation = audioHostLocation;
            this.forceEdk2 = forceEdk2;
            this.resetEdk2Nvram = resetEdk2Nvram;
        }
    }

    private static final class LinuxScanResult {

        final DeferredBootScanPlan deferredPlan;
        final UefiFirmware.BootCandidate uefiCandidate;
        final List<UefiFirmware.DriveDescriptor> drives;
        final byte[] kernelBytes;
        final byte[] initrdBytes;
        final String cmdline;
        final List<VirtioBlockDevice.BlockBackend> backends;
        final List<VmSnapshotStore.BlockSlotMeta> blockMetas;
        final List<InitialScsiTarget> scsiTargets;
        final OcInternetAccessPolicy netPolicy;
        final IScreenT4Host screenT4;
        final boolean soundCardPresent;
        final SoundCardEnvironment soundCardEnv;
        final AudioHostLocation audioHostLocation;
        final boolean edk2Boot;
        final boolean resetEdk2Nvram;

        private LinuxScanResult(DeferredBootScanPlan deferredPlan, UefiFirmware.BootCandidate uefiCandidate,
            List<UefiFirmware.DriveDescriptor> drives, byte[] kernelBytes, byte[] initrdBytes, String cmdline,
            List<VirtioBlockDevice.BlockBackend> backends, List<VmSnapshotStore.BlockSlotMeta> blockMetas,
            List<InitialScsiTarget> scsiTargets, OcInternetAccessPolicy netPolicy, IScreenT4Host screenT4,
            boolean soundCardPresent, SoundCardEnvironment soundCardEnv, AudioHostLocation audioHostLocation,
            boolean edk2Boot, boolean resetEdk2Nvram) {
            this.deferredPlan = deferredPlan;
            this.uefiCandidate = uefiCandidate;
            this.drives = drives;
            this.kernelBytes = kernelBytes;
            this.initrdBytes = initrdBytes;
            this.cmdline = cmdline;
            this.backends = backends;
            this.blockMetas = blockMetas;
            this.scsiTargets = scsiTargets != null ? scsiTargets : Collections.<InitialScsiTarget>emptyList();
            this.netPolicy = netPolicy;
            this.screenT4 = screenT4;
            this.soundCardPresent = soundCardPresent;
            this.soundCardEnv = soundCardEnv;
            this.audioHostLocation = audioHostLocation;
            this.edk2Boot = edk2Boot;
            this.resetEdk2Nvram = resetEdk2Nvram;
        }

        static LinuxScanResult deferred(DeferredBootScanPlan plan) {
            return new LinuxScanResult(
                plan,
                null,
                null,
                null,
                null,
                null,
                Collections.<VirtioBlockDevice.BlockBackend>emptyList(),
                Collections.<VmSnapshotStore.BlockSlotMeta>emptyList(),
                Collections.<InitialScsiTarget>emptyList(),
                plan.activeNetPolicy,
                plan.screenT4,
                plan.soundCardPresent,
                plan.soundCardEnv,
                plan.audioHostLocation,
                false,
                false);
        }

        static LinuxScanResult edk2(List<VirtioBlockDevice.BlockBackend> backends,
            List<VmSnapshotStore.BlockSlotMeta> blockMetas, List<InitialScsiTarget> scsiTargets,
            OcInternetAccessPolicy netPolicy, IScreenT4Host screenT4, boolean soundCardPresent,
            SoundCardEnvironment soundCardEnv, AudioHostLocation audioHostLocation, boolean resetEdk2Nvram) {
            return new LinuxScanResult(
                null,
                null,
                null,
                null,
                null,
                null,
                backends,
                blockMetas,
                scsiTargets,
                netPolicy,
                screenT4,
                soundCardPresent,
                soundCardEnv,
                audioHostLocation,
                true,
                resetEdk2Nvram);
        }

        static LinuxScanResult uefi(UefiFirmware.BootCandidate candidate, List<UefiFirmware.DriveDescriptor> drives,
            List<VirtioBlockDevice.BlockBackend> backends, List<VmSnapshotStore.BlockSlotMeta> blockMetas,
            List<InitialScsiTarget> scsiTargets, OcInternetAccessPolicy netPolicy, IScreenT4Host screenT4,
            boolean soundCardPresent, SoundCardEnvironment soundCardEnv, AudioHostLocation audioHostLocation) {
            return new LinuxScanResult(
                null,
                candidate,
                drives,
                null,
                null,
                null,
                backends,
                blockMetas,
                scsiTargets,
                netPolicy,
                screenT4,
                soundCardPresent,
                soundCardEnv,
                audioHostLocation,
                false,
                false);
        }

        static LinuxScanResult direct(byte[] kernelBytes, byte[] initrdBytes, String cmdline,
            List<VirtioBlockDevice.BlockBackend> backends, List<VmSnapshotStore.BlockSlotMeta> blockMetas,
            List<InitialScsiTarget> scsiTargets, OcInternetAccessPolicy netPolicy, IScreenT4Host screenT4,
            boolean soundCardPresent, SoundCardEnvironment soundCardEnv, AudioHostLocation audioHostLocation) {
            return new LinuxScanResult(
                null,
                null,
                null,
                kernelBytes,
                initrdBytes,
                cmdline,
                backends,
                blockMetas,
                scsiTargets,
                netPolicy,
                screenT4,
                soundCardPresent,
                soundCardEnv,
                audioHostLocation,
                false,
                false);
        }
    }

    private static final class PendingSync {

        enum Kind {
            BOOT_EEPROM,
            LINUX_BOOT_SCAN,
            RESTORE_SNAPSHOT,
            FLUSH_CONSOLE,
            COMPONENT_INVOKE,
            VALUE_INVOKE,
            PUSH_SIGNAL,
            VALUE_DISPOSE
        }

        final Kind kind;
        final String address;
        final String screenAddress;
        final String cmdlineOverride;
        final Value value;
        final String method;
        final Object[] args;
        final long outPtr;
        final long outCap;
        final boolean sleepAfterFlush;
        final boolean shutdownAfterFlush;
        final boolean rebootAfterFlush;
        final boolean finalRestoreAttempt;
        final boolean forceEdk2;

        Object[] result;
        LinuxScanResult linuxScan;
        Throwable error;

        private PendingSync(Kind kind, String address, String screenAddress, String cmdlineOverride, Value value,
            String method, Object[] args, long outPtr, long outCap, boolean sleepAfterFlush, boolean shutdownAfterFlush,
            boolean rebootAfterFlush, boolean finalRestoreAttempt, boolean forceEdk2) {
            this.kind = kind;
            this.address = address;
            this.screenAddress = screenAddress;
            this.cmdlineOverride = cmdlineOverride;
            this.value = value;
            this.method = method;
            this.args = args;
            this.outPtr = outPtr;
            this.outCap = outCap;
            this.sleepAfterFlush = sleepAfterFlush;
            this.shutdownAfterFlush = shutdownAfterFlush;
            this.rebootAfterFlush = rebootAfterFlush;
            this.finalRestoreAttempt = finalRestoreAttempt;
            this.forceEdk2 = forceEdk2;
        }

        static PendingSync bootEeprom(String eepromAddr) {
            return new PendingSync(
                Kind.BOOT_EEPROM,
                eepromAddr,
                null,
                null,
                null,
                "get",
                new Object[0],
                0L,
                0L,
                false,
                false,
                false,
                false,
                false);
        }

        static PendingSync linuxBootScan(String eepromAddr, String cmdlineOverride) {
            return new PendingSync(
                Kind.LINUX_BOOT_SCAN,
                eepromAddr,
                null,
                cmdlineOverride,
                null,
                null,
                null,
                0L,
                0L,
                false,
                false,
                false,
                false,
                false);
        }

        static PendingSync edk2BootScan(String eepromAddr) {
            return new PendingSync(
                Kind.LINUX_BOOT_SCAN,
                eepromAddr,
                null,
                null,
                null,
                null,
                null,
                0L,
                0L,
                false,
                false,
                false,
                false,
                true);
        }

        static PendingSync restoreSnapshot(boolean finalAttempt) {
            return new PendingSync(
                Kind.RESTORE_SNAPSHOT,
                null,
                null,
                null,
                null,
                null,
                null,
                0L,
                0L,
                false,
                false,
                false,
                finalAttempt,
                false);
        }

        static PendingSync flushConsole(String gpuAddr, String screenAddr, boolean sleepAfterFlush) {
            return new PendingSync(
                Kind.FLUSH_CONSOLE,
                gpuAddr,
                screenAddr,
                null,
                null,
                null,
                null,
                0L,
                0L,
                sleepAfterFlush,
                false,
                false,
                false,
                false);
        }

        static PendingSync flushConsoleForShutdown(String gpuAddr, String screenAddr, boolean reboot) {
            return new PendingSync(
                Kind.FLUSH_CONSOLE,
                gpuAddr,
                screenAddr,
                null,
                null,
                null,
                null,
                0L,
                0L,
                false,
                true,
                reboot,
                false,
                false);
        }

        static PendingSync componentInvoke(String addr, String method, Object[] args, long outPtr, long outCap) {
            return new PendingSync(
                Kind.COMPONENT_INVOKE,
                addr,
                null,
                null,
                null,
                method,
                args,
                outPtr,
                outCap,
                false,
                false,
                false,
                false,
                false);
        }

        static PendingSync valueInvoke(Value val, String method, Object[] args, long outPtr, long outCap) {
            return new PendingSync(
                Kind.VALUE_INVOKE,
                null,
                null,
                null,
                val,
                method,
                args,
                outPtr,
                outCap,
                false,
                false,
                false,
                false,
                false);
        }

        static PendingSync pushSignal(String signalName, Object[] args) {
            return new PendingSync(
                Kind.PUSH_SIGNAL,
                signalName,
                null,
                null,
                null,
                null,
                args,
                0L,
                0L,
                false,
                false,
                false,
                false,
                false);
        }

        static PendingSync valueDispose(Value val) {
            return new PendingSync(
                Kind.VALUE_DISPOSE,
                null,
                null,
                null,
                val,
                null,
                null,
                0L,
                0L,
                false,
                false,
                false,
                false,
                false);
        }
    }

    /**
     * {@link VirtioBlockDevice.BlockBackend} wrapping an unmanaged OpenComputers {@code "drive"} component
     * ({@code li.cil.oc.server.component.Drive}) directly against its live backing {@code byte[]} buffer,
     * with optional {@code savePath()} durability on {@link #flush()}/{@link #close()}.
     */
    static final class UnmanagedOcDriveBackend implements VirtioBlockDevice.BlockBackend {

        private final Object lockMonitor;
        private final byte[] data;
        private final int sizeBytes;
        private final boolean readOnly;
        private final File savePath;
        private boolean dirty;
        private boolean closed;

        UnmanagedOcDriveBackend(Object lockMonitor, byte[] data, int sizeBytes, boolean readOnly, File savePath) {
            this.lockMonitor = (lockMonitor != null) ? lockMonitor : this;
            this.data = data;
            this.sizeBytes = sizeBytes;
            this.readOnly = readOnly;
            this.savePath = savePath;
        }

        File getSavePath() {
            return savePath;
        }

        long computeDataCrc32() {
            synchronized (lockMonitor) {
                return VmSnapshotStore.computeCrc32(data, sizeBytes);
            }
        }

        @Override
        public long getSizeBytes() {
            return (long) sizeBytes;
        }

        @Override
        public boolean isReadOnly() {
            return readOnly;
        }

        @Override
        public void read(long offset, byte[] dst, int dstOff, int len) throws IOException {
            synchronized (lockMonitor) {
                if (closed) {
                    throw new IOException("Unmanaged drive backend is closed");
                }
                if (dst == null || dstOff < 0 || len < 0 || dstOff > dst.length - len) {
                    throw new IOException("Invalid destination buffer bounds");
                }
                if (offset < 0L || offset > (long) sizeBytes || (long) len > (long) sizeBytes - offset) {
                    throw new IOException(
                        "Block read out of range: offset=" + offset + " len=" + len + " size=" + sizeBytes);
                }
                if (len > 0) {
                    System.arraycopy(data, (int) offset, dst, dstOff, len);
                }
            }
        }

        @Override
        public void write(long offset, byte[] src, int srcOff, int len) throws IOException {
            synchronized (lockMonitor) {
                if (closed) {
                    throw new IOException("Unmanaged drive backend is closed");
                }
                if (readOnly) {
                    throw new IOException("Block backend is read-only");
                }
                if (src == null || srcOff < 0 || len < 0 || srcOff > src.length - len) {
                    throw new IOException("Invalid source buffer bounds");
                }
                if (offset < 0L || offset > (long) sizeBytes || (long) len > (long) sizeBytes - offset) {
                    throw new IOException(
                        "Block write out of range: offset=" + offset + " len=" + len + " size=" + sizeBytes);
                }
                if (len > 0) {
                    System.arraycopy(src, srcOff, data, (int) offset, len);
                    dirty = true;
                }
            }
        }

        @Override
        public void flush() throws IOException {
            synchronized (lockMonitor) {
                if (closed || readOnly || !dirty || savePath == null) {
                    return;
                }
                File parent = savePath.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
                    throw new IOException("Failed to create parent directory for unmanaged drive: " + parent);
                }
                RandomAccessFile raf = new RandomAccessFile(savePath, "rw");
                try {
                    raf.seek(0L);
                    raf.write(data, 0, data.length);
                    if (raf.length() > data.length) {
                        raf.setLength(data.length);
                    }
                    raf.getFD()
                        .sync();
                    dirty = false;
                } finally {
                    raf.close();
                }
            }
        }

        @Override
        public void close() throws IOException {
            synchronized (lockMonitor) {
                if (closed) {
                    return;
                }
                try {
                    flush();
                } catch (IOException ignored) {}
                closed = true;
            }
        }
    }
}
