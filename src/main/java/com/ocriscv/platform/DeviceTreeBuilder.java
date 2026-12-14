package com.ocriscv.platform;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure-Java binary Flattened Device Tree ({@code .dtb}, FDT v17, big-endian) builder
 * emitting a QEMU-{@code virt}-compatible RISC-V 64-bit Linux device tree.
 */
public final class DeviceTreeBuilder {

    public static final int FDT_MAGIC = 0xD00D_FEED;
    public static final int FDT_VERSION = 17;
    public static final int FDT_LAST_COMP_VERSION = 16;

    public static final int FDT_BEGIN_NODE = 0x0000_0001;
    public static final int FDT_END_NODE = 0x0000_0002;
    public static final int FDT_PROP = 0x0000_0003;
    public static final int FDT_NOP = 0x0000_0004;
    public static final int FDT_END = 0x0000_0009;

    public static final int HEADER_SIZE = 40;
    public static final int MEM_RSVMAP_SIZE = 16;
    /** Number of cryptographically random bytes emitted in {@code /chosen/rng-seed} (512 bits). */
    public static final int RNG_SEED_BYTES = 64;

    private static final SecureRandom RNG = new SecureRandom();
    private static final ThreadLocal<Boolean> THREAD_DEFAULT_VIRTIO_NET = new ThreadLocal<Boolean>();
    private static final ThreadLocal<Boolean> THREAD_DEFAULT_VIRTIO_CONSOLE = new ThreadLocal<Boolean>();
    private static final ThreadLocal<Boolean> THREAD_DEFAULT_GFX_ACCEL = new ThreadLocal<Boolean>();
    private static final ThreadLocal<Boolean> THREAD_DEFAULT_OC_BRIDGE = new ThreadLocal<Boolean>();
    private static final ThreadLocal<Boolean> THREAD_DEFAULT_VIRTIO_SCSI = new ThreadLocal<Boolean>();
    private static final ThreadLocal<Boolean> THREAD_DEFAULT_VIRTIO_SOUND = new ThreadLocal<Boolean>();
    private static final ThreadLocal<Boolean> THREAD_DEFAULT_ISA_SB16 = new ThreadLocal<Boolean>();
    private static final ThreadLocal<DisplayConfig> THREAD_DEFAULT_DISPLAY = new ThreadLocal<DisplayConfig>();
    private static final ThreadLocal<Integer> THREAD_DEFAULT_NUM_HARTS = new ThreadLocal<Integer>();

    /**
     * Thread-scoped optional display / input configuration for legacy {@link #build} overloads.
     */
    public static final class DisplayConfig {

        public final long framebufferBase;
        public final int framebufferWidth;
        public final int framebufferHeight;
        public final boolean virtioInputEnabled;
        public final boolean virtioGpuEnabled;

        public DisplayConfig(long framebufferBase, int framebufferWidth, int framebufferHeight,
            boolean virtioInputEnabled) {
            this(framebufferBase, framebufferWidth, framebufferHeight, virtioInputEnabled, false);
        }

        public DisplayConfig(long framebufferBase, int framebufferWidth, int framebufferHeight,
            boolean virtioInputEnabled, boolean virtioGpuEnabled) {
            this.framebufferBase = framebufferBase;
            this.framebufferWidth = framebufferWidth;
            this.framebufferHeight = framebufferHeight;
            this.virtioInputEnabled = virtioInputEnabled;
            this.virtioGpuEnabled = virtioGpuEnabled;
        }
    }

    /**
     * Structured machine configuration for {@link #build(Config)}, supporting both legacy
     * direct-boot / built-in UEFI and genuine TianoCore EDK II UEFI ({@code edk2Mode = true}).
     */
    public static final class Config {

        public long ramBase = 0x8000_0000L;
        public long ramSize;
        public long initrdStart;
        public long initrdEnd;
        public String bootargs;
        public int virtioBlkCount;
        public boolean virtioNetEnabled;
        public boolean virtioConsoleEnabled;
        public long framebufferBase;
        public int framebufferWidth;
        public int framebufferHeight;
        public boolean virtioInputEnabled;
        public boolean virtioGpuEnabled;
        public boolean gfxAccelEnabled;
        public boolean ocBridgeEnabled;
        public boolean virtioScsiEnabled;
        public boolean virtioSoundEnabled;
        public boolean isaSb16Enabled;
        /**
         * When {@code true}, emits TianoCore EDK II platform nodes ({@code /flash@20000000},
         * {@code /fw-cfg@10100000}, {@code /soc/rtc@101000}), accurate
         * {@code riscv,isa = "rv64imafdcv_zicsr_zifencei_zba_zbb_zbs"}, and omits stale direct-boot
         * {@code /chosen/bootargs} and {@code linux,initrd-*}.
         */
        public boolean edk2Mode;
        public boolean pflashEnabled;
        public boolean fwCfgEnabled;
        public boolean goldfishRtcEnabled;
        /**
         * When {@code true}, emits the QEMU-{@code virt} generic PCIe host bridge
         * {@code /soc/pci@30000000} ({@code pci-host-ecam-generic}, ECAM {@code 0x3000_0000},
         * 32-bit MMIO window {@code 0x4000_0000}, I/O window {@code 0x0300_0000}, INTx on PLIC
         * IRQs {@code 32..35}) backed by {@link PciEcamHostBridge}.
         */
        public boolean pciEcamEnabled;
        /** Number of symmetric RV64GCV harts ({@code 1..8}) advertised in {@code /cpus}, CLINT, and PLIC. */
        public int numHarts = 1;

        public Config(long ramBase, long ramSize) {
            this.ramBase = ramBase;
            this.ramSize = ramSize;
        }

        public Config setInitrd(long start, long end) {
            this.initrdStart = start;
            this.initrdEnd = end;
            return this;
        }

        public Config setBootargs(String bootargs) {
            this.bootargs = bootargs;
            return this;
        }

        public Config setVirtioBlkCount(int count) {
            this.virtioBlkCount = count;
            return this;
        }

        public Config setVirtioNetEnabled(boolean enabled) {
            this.virtioNetEnabled = enabled;
            return this;
        }

        public Config setVirtioConsoleEnabled(boolean enabled) {
            this.virtioConsoleEnabled = enabled;
            return this;
        }

        public Config setFramebuffer(long base, int width, int height) {
            this.framebufferBase = base;
            this.framebufferWidth = width;
            this.framebufferHeight = height;
            return this;
        }

        public Config setVirtioInputEnabled(boolean enabled) {
            this.virtioInputEnabled = enabled;
            return this;
        }

        public Config setVirtioGpuEnabled(boolean enabled) {
            this.virtioGpuEnabled = enabled;
            return this;
        }

        public Config setGfxAccelEnabled(boolean enabled) {
            this.gfxAccelEnabled = enabled;
            return this;
        }

        public Config setOcBridgeEnabled(boolean enabled) {
            this.ocBridgeEnabled = enabled;
            return this;
        }

        public Config setVirtioScsiEnabled(boolean enabled) {
            this.virtioScsiEnabled = enabled;
            return this;
        }

        public Config setVirtioSoundEnabled(boolean enabled) {
            this.virtioSoundEnabled = enabled;
            return this;
        }

        public Config setIsaSb16Enabled(boolean enabled) {
            this.isaSb16Enabled = enabled;
            return this;
        }

        public Config setEdk2Mode(boolean enabled) {
            this.edk2Mode = enabled;
            return this;
        }

        public Config setPflashEnabled(boolean enabled) {
            this.pflashEnabled = enabled;
            return this;
        }

        public Config setFwCfgEnabled(boolean enabled) {
            this.fwCfgEnabled = enabled;
            return this;
        }

        public Config setGoldfishRtcEnabled(boolean enabled) {
            this.goldfishRtcEnabled = enabled;
            return this;
        }

        public Config setPciEcamEnabled(boolean enabled) {
            this.pciEcamEnabled = enabled;
            return this;
        }

        public Config setNumHarts(int numHarts) {
            this.numHarts = Math.max(1, Math.min(8, numHarts));
            return this;
        }
    }

    public static final String ISA_LEGACY = "rv64imafdcv_zicsr_zifencei_zba_zbb_zbs";
    public static final String ISA_EDK2 = "rv64imafdcv_zicsr_zifencei_zba_zbb_zbs";

    private static final int PHANDLE_CPU_INTC = 1;
    private static final int PHANDLE_PLIC = 2;
    private static final int PHANDLE_SYSCON = 3;
    private static final int PHANDLE_CPU_INTC_SECONDARY_BASE = 10;
    private static final int PHANDLE_CPU_NODE_BASE = 20;

    private static int cpuIntcPhandle(int hart) {
        return hart == 0 ? PHANDLE_CPU_INTC : (PHANDLE_CPU_INTC_SECONDARY_BASE + hart);
    }

    private static int cpuNodePhandle(int hart) {
        return PHANDLE_CPU_NODE_BASE + hart;
    }

    private static final int UART_CLOCK_HZ = 3_686_400;

    private DeviceTreeBuilder() {}

    /**
     * Builds a complete FDT v17 binary {@code .dtb} blob for a QEMU-{@code virt}-compatible
     * single-hart RV64GC Linux machine without a VirtIO-Net device.
     */
    public static byte[] build(long ramBase, long ramSize, long initrdStart, long initrdEnd, String bootargs,
        int virtioBlkCount) {
        return build(ramBase, ramSize, initrdStart, initrdEnd, bootargs, virtioBlkCount, false);
    }

    /**
     * Enables or disables automatic {@link VirtioConsoleDevice} DTB emission on the calling thread
     * for legacy {@link #build} overloads that do not accept {@code virtioConsoleEnabled}
     * explicitly. Always reset in a {@code finally} block.
     */
    public static void setThreadDefaultVirtioConsole(boolean enabled) {
        if (enabled) {
            THREAD_DEFAULT_VIRTIO_CONSOLE.set(Boolean.TRUE);
        } else {
            THREAD_DEFAULT_VIRTIO_CONSOLE.remove();
        }
    }

    /**
     * Enables or disables automatic {@link GfxAccelDevice} ({@code 0x1000_E000}, IRQ 15) and
     * {@link VirtioGfxChannelDevice} ({@code 0x1000_F000}, IRQ 16) DTB emission on the calling
     * thread for legacy {@link #build} overloads. Always reset in a {@code finally} block.
     */
    public static void setThreadDefaultGfxAccel(boolean enabled) {
        if (enabled) {
            THREAD_DEFAULT_GFX_ACCEL.set(Boolean.TRUE);
        } else {
            THREAD_DEFAULT_GFX_ACCEL.remove();
        }
    }

    public static boolean isThreadDefaultGfxAccel() {
        return Boolean.TRUE.equals(THREAD_DEFAULT_GFX_ACCEL.get());
    }

    /**
     * Enables or disables automatic {@link VirtioOcBridgeDevice} ({@code 0x1000_D000}, IRQ 14) DTB
     * emission on the calling thread for legacy {@link #build} overloads. Always reset in a
     * {@code finally} block.
     */
    public static void setThreadDefaultOcBridge(boolean enabled) {
        if (enabled) {
            THREAD_DEFAULT_OC_BRIDGE.set(Boolean.TRUE);
        } else {
            THREAD_DEFAULT_OC_BRIDGE.remove();
        }
    }

    public static boolean isThreadDefaultOcBridge() {
        return Boolean.TRUE.equals(THREAD_DEFAULT_OC_BRIDGE.get());
    }

    /**
     * Enables or disables automatic {@link VirtioNetDevice} ({@code 0x1000_9000}, IRQ 9) DTB
     * emission on the calling thread for legacy {@link #build} overloads (used by built-in UEFI
     * hot-plug boots so the FDT advertises VirtIO-Net even when booted without an Internet Card
     * without changing the UEFI POST banner). Always reset in a {@code finally} block.
     */
    public static void setThreadDefaultVirtioNet(boolean enabled) {
        if (enabled) {
            THREAD_DEFAULT_VIRTIO_NET.set(Boolean.TRUE);
        } else {
            THREAD_DEFAULT_VIRTIO_NET.remove();
        }
    }

    public static boolean isThreadDefaultVirtioNet() {
        return Boolean.TRUE.equals(THREAD_DEFAULT_VIRTIO_NET.get());
    }

    /**
     * Enables or disables automatic {@link VirtioScsiDevice} ({@code 0x1001_0000}, IRQ 17) DTB
     * emission on the calling thread for legacy {@link #build} overloads. Always reset in a
     * {@code finally} block.
     */
    public static void setThreadDefaultVirtioScsi(boolean enabled) {
        if (enabled) {
            THREAD_DEFAULT_VIRTIO_SCSI.set(Boolean.TRUE);
        } else {
            THREAD_DEFAULT_VIRTIO_SCSI.remove();
        }
    }

    public static boolean isThreadDefaultVirtioScsi() {
        return Boolean.TRUE.equals(THREAD_DEFAULT_VIRTIO_SCSI.get());
    }

    /**
     * Enables or disables automatic {@link VirtioSoundDevice} ({@code 0x1001_2000}, IRQ 20) DTB
     * emission on the calling thread for non-PCI legacy {@link #build} overloads. Always reset in
     * a {@code finally} block.
     */
    public static void setThreadDefaultVirtioSound(boolean enabled) {
        if (enabled) {
            THREAD_DEFAULT_VIRTIO_SOUND.set(Boolean.TRUE);
        } else {
            THREAD_DEFAULT_VIRTIO_SOUND.remove();
        }
    }

    public static boolean isThreadDefaultVirtioSound() {
        return Boolean.TRUE.equals(THREAD_DEFAULT_VIRTIO_SOUND.get());
    }

    /**
     * Enables or disables automatic {@link IsaSb16AudioDevice} ({@code 0x1001_3000}, IRQ 21) DTB
     * emission on the calling thread for legacy {@link #build} overloads. Always reset in a
     * {@code finally} block.
     */
    public static void setThreadDefaultIsaSb16(boolean enabled) {
        if (enabled) {
            THREAD_DEFAULT_ISA_SB16.set(Boolean.TRUE);
        } else {
            THREAD_DEFAULT_ISA_SB16.remove();
        }
    }

    public static boolean isThreadDefaultIsaSb16() {
        return Boolean.TRUE.equals(THREAD_DEFAULT_ISA_SB16.get());
    }

    /**
     * Enables or disables automatic {@code simple-framebuffer} + {@link VirtioInputDevice} DTB
     * emission on the calling thread for legacy {@link #build} overloads. Always clear in a
     * {@code finally} block.
     */
    public static void setThreadDefaultDisplay(long fbBase, int fbWidth, int fbHeight, boolean virtioInputEnabled) {
        setThreadDefaultDisplay(fbBase, fbWidth, fbHeight, virtioInputEnabled, false);
    }

    public static void setThreadDefaultDisplay(long fbBase, int fbWidth, int fbHeight, boolean virtioInputEnabled,
        boolean virtioGpuEnabled) {
        if ((fbWidth > 0 && fbHeight > 0) || virtioInputEnabled || virtioGpuEnabled) {
            THREAD_DEFAULT_DISPLAY
                .set(new DisplayConfig(fbBase, fbWidth, fbHeight, virtioInputEnabled, virtioGpuEnabled));
        } else {
            THREAD_DEFAULT_DISPLAY.remove();
        }
    }

    public static void clearThreadDefaultDisplay() {
        THREAD_DEFAULT_DISPLAY.remove();
    }

    public static void setThreadDefaultNumHarts(int numHarts) {
        if (numHarts > 1) {
            THREAD_DEFAULT_NUM_HARTS.set(Integer.valueOf(Math.min(8, numHarts)));
        } else {
            THREAD_DEFAULT_NUM_HARTS.remove();
        }
    }

    public static int getThreadDefaultNumHarts() {
        Integer v = THREAD_DEFAULT_NUM_HARTS.get();
        return v != null ? Math.max(1, Math.min(8, v.intValue())) : 1;
    }

    /**
     * Builds a complete FDT v17 binary {@code .dtb} blob for a QEMU-{@code virt}-compatible
     * single-hart RV64GC Linux machine, optionally advertising {@link VirtioNetDevice}
     * at {@code 0x10009000} (PLIC IRQ 9) when {@code virtioNetEnabled} is {@code true}.
     */
    public static byte[] build(long ramBase, long ramSize, long initrdStart, long initrdEnd, String bootargs,
        int virtioBlkCount, boolean virtioNetEnabled) {
        boolean vconEnabled = Boolean.TRUE.equals(THREAD_DEFAULT_VIRTIO_CONSOLE.get());
        return build(ramBase, ramSize, initrdStart, initrdEnd, bootargs, virtioBlkCount, virtioNetEnabled, vconEnabled);
    }

    /**
     * Builds a complete FDT v17 binary {@code .dtb} blob for a QEMU-{@code virt}-compatible
     * single-hart RV64GC Linux machine with explicit {@link VirtioNetDevice} and
     * {@link VirtioConsoleDevice} node gating.
     */
    public static byte[] build(long ramBase, long ramSize, long initrdStart, long initrdEnd, String bootargs,
        int virtioBlkCount, boolean virtioNetEnabled, boolean virtioConsoleEnabled) {
        DisplayConfig disp = THREAD_DEFAULT_DISPLAY.get();
        if (disp != null) {
            return build(
                ramBase,
                ramSize,
                initrdStart,
                initrdEnd,
                bootargs,
                virtioBlkCount,
                virtioNetEnabled,
                virtioConsoleEnabled,
                disp.framebufferBase,
                disp.framebufferWidth,
                disp.framebufferHeight,
                disp.virtioInputEnabled,
                disp.virtioGpuEnabled);
        }
        return build(
            ramBase,
            ramSize,
            initrdStart,
            initrdEnd,
            bootargs,
            virtioBlkCount,
            virtioNetEnabled,
            virtioConsoleEnabled,
            0L,
            0,
            0,
            false,
            false);
    }

    /**
     * Builds a complete FDT v17 binary {@code .dtb} blob for a QEMU-{@code virt}-compatible
     * single-hart RV64GC Linux machine with optional {@code simple-framebuffer} (for Linux
     * {@code simpledrm} / {@code /dev/fb0}) and {@link VirtioInputDevice} (PLIC IRQ 11).
     */
    public static byte[] build(long ramBase, long ramSize, long initrdStart, long initrdEnd, String bootargs,
        int virtioBlkCount, boolean virtioNetEnabled, boolean virtioConsoleEnabled, long framebufferBase,
        int framebufferWidth, int framebufferHeight, boolean virtioInputEnabled) {
        return build(
            ramBase,
            ramSize,
            initrdStart,
            initrdEnd,
            bootargs,
            virtioBlkCount,
            virtioNetEnabled,
            virtioConsoleEnabled,
            framebufferBase,
            framebufferWidth,
            framebufferHeight,
            virtioInputEnabled,
            false);
    }

    /**
     * Builds a complete FDT v17 binary {@code .dtb} blob for a QEMU-{@code virt}-compatible
     * single-hart RV64GC Linux machine with optional {@code simple-framebuffer},
     * {@link VirtioInputDevice} (PLIC IRQ 11), and {@link VirtioGpuDevice} (PLIC IRQ 13).
     */
    public static byte[] build(long ramBase, long ramSize, long initrdStart, long initrdEnd, String bootargs,
        int virtioBlkCount, boolean virtioNetEnabled, boolean virtioConsoleEnabled, long framebufferBase,
        int framebufferWidth, int framebufferHeight, boolean virtioInputEnabled, boolean virtioGpuEnabled) {
        return build(
            ramBase,
            ramSize,
            initrdStart,
            initrdEnd,
            bootargs,
            virtioBlkCount,
            virtioNetEnabled,
            virtioConsoleEnabled,
            framebufferBase,
            framebufferWidth,
            framebufferHeight,
            virtioInputEnabled,
            virtioGpuEnabled,
            isThreadDefaultGfxAccel());
    }

    /**
     * Builds a complete FDT v17 binary {@code .dtb} blob for a QEMU-{@code virt}-compatible
     * single-hart RV64GC Linux machine with optional {@code simple-framebuffer},
     * {@link VirtioInputDevice} (PLIC IRQ 11), {@link VirtioGpuDevice} (PLIC IRQ 13), and Tier 3
     * Graphics Accelerator ({@link GfxAccelDevice} at {@code 0x1000_E000} IRQ 15 +
     * {@link VirtioGfxChannelDevice} at {@code 0x1000_F000} IRQ 16).
     */
    public static byte[] build(long ramBase, long ramSize, long initrdStart, long initrdEnd, String bootargs,
        int virtioBlkCount, boolean virtioNetEnabled, boolean virtioConsoleEnabled, long framebufferBase,
        int framebufferWidth, int framebufferHeight, boolean virtioInputEnabled, boolean virtioGpuEnabled,
        boolean gfxAccelEnabled) {
        return build(
            ramBase,
            ramSize,
            initrdStart,
            initrdEnd,
            bootargs,
            virtioBlkCount,
            virtioNetEnabled,
            virtioConsoleEnabled,
            framebufferBase,
            framebufferWidth,
            framebufferHeight,
            virtioInputEnabled,
            virtioGpuEnabled,
            gfxAccelEnabled,
            isThreadDefaultOcBridge());
    }

    /**
     * Builds a complete FDT v17 binary {@code .dtb} blob for a QEMU-{@code virt}-compatible
     * single-hart RV64GC Linux machine with optional {@code simple-framebuffer},
     * {@link VirtioInputDevice} (PLIC IRQ 11), {@link VirtioGpuDevice} (PLIC IRQ 13), Tier 2 OC
     * World Bridge ({@link VirtioOcBridgeDevice} at {@code 0x1000_D000} IRQ 14), and Tier 3
     * Graphics Accelerator ({@link GfxAccelDevice} at {@code 0x1000_E000} IRQ 15 +
     * {@link VirtioGfxChannelDevice} at {@code 0x1000_F000} IRQ 16).
     */
    public static byte[] build(long ramBase, long ramSize, long initrdStart, long initrdEnd, String bootargs,
        int virtioBlkCount, boolean virtioNetEnabled, boolean virtioConsoleEnabled, long framebufferBase,
        int framebufferWidth, int framebufferHeight, boolean virtioInputEnabled, boolean virtioGpuEnabled,
        boolean gfxAccelEnabled, boolean ocBridgeEnabled) {
        return build(
            ramBase,
            ramSize,
            initrdStart,
            initrdEnd,
            bootargs,
            virtioBlkCount,
            virtioNetEnabled,
            virtioConsoleEnabled,
            framebufferBase,
            framebufferWidth,
            framebufferHeight,
            virtioInputEnabled,
            virtioGpuEnabled,
            gfxAccelEnabled,
            ocBridgeEnabled,
            isThreadDefaultVirtioScsi());
    }

    /**
     * Builds a complete FDT v17 binary {@code .dtb} blob for a QEMU-{@code virt}-compatible
     * single-hart RV64GC Linux machine with optional {@code simple-framebuffer},
     * {@link VirtioInputDevice} (PLIC IRQ 11), {@link VirtioGpuDevice} (PLIC IRQ 13), Tier 2 OC
     * World Bridge ({@link VirtioOcBridgeDevice} at {@code 0x1000_D000} IRQ 14), Tier 3 Graphics
     * Accelerator ({@link GfxAccelDevice} at {@code 0x1000_E000} IRQ 15 +
     * {@link VirtioGfxChannelDevice} at {@code 0x1000_F000} IRQ 16), and {@link VirtioScsiDevice}
     * ({@code 0x1001_0000}, IRQ 17).
     */
    public static byte[] build(long ramBase, long ramSize, long initrdStart, long initrdEnd, String bootargs,
        int virtioBlkCount, boolean virtioNetEnabled, boolean virtioConsoleEnabled, long framebufferBase,
        int framebufferWidth, int framebufferHeight, boolean virtioInputEnabled, boolean virtioGpuEnabled,
        boolean gfxAccelEnabled, boolean ocBridgeEnabled, boolean virtioScsiEnabled) {
        Config config = new Config(ramBase, ramSize);
        config.initrdStart = initrdStart;
        config.initrdEnd = initrdEnd;
        config.bootargs = bootargs;
        config.virtioBlkCount = virtioBlkCount;
        config.virtioNetEnabled = virtioNetEnabled || isThreadDefaultVirtioNet();
        config.virtioConsoleEnabled = virtioConsoleEnabled;
        config.framebufferBase = framebufferBase;
        config.framebufferWidth = framebufferWidth;
        config.framebufferHeight = framebufferHeight;
        config.virtioInputEnabled = virtioInputEnabled;
        config.virtioGpuEnabled = virtioGpuEnabled;
        config.gfxAccelEnabled = gfxAccelEnabled;
        config.ocBridgeEnabled = ocBridgeEnabled;
        config.virtioScsiEnabled = virtioScsiEnabled;
        config.virtioSoundEnabled = isThreadDefaultVirtioSound();
        config.isaSb16Enabled = isThreadDefaultIsaSb16();
        config.numHarts = getThreadDefaultNumHarts();
        return build(config);
    }

    /**
     * Builds a complete FDT v17 binary {@code .dtb} blob from a structured {@link Config},
     * supporting both legacy direct-boot / built-in UEFI and genuine TianoCore EDK II UEFI mode.
     */
    public static byte[] build(Config config) {
        if (config == null) {
            throw new IllegalArgumentException("config must not be null");
        }
        if (config.ramSize < 0L) {
            throw new IllegalArgumentException("ramSize must be non-negative: " + config.ramSize);
        }
        if (config.virtioBlkCount < 0) {
            throw new IllegalArgumentException("virtioBlkCount must be non-negative: " + config.virtioBlkCount);
        }

        final long ramBase = config.ramBase;
        final long ramSize = config.ramSize;
        final long initrdStart = config.initrdStart;
        final long initrdEnd = config.initrdEnd;
        final String bootargs = config.bootargs;
        final int virtioBlkCount = config.virtioBlkCount;
        final boolean virtioNetEnabled = config.virtioNetEnabled;
        final boolean virtioConsoleEnabled = config.virtioConsoleEnabled;
        final long framebufferBase = config.framebufferBase;
        final int framebufferWidth = config.framebufferWidth;
        final int framebufferHeight = config.framebufferHeight;
        final boolean virtioInputEnabled = config.virtioInputEnabled;
        final boolean virtioGpuEnabled = config.virtioGpuEnabled;
        final boolean gfxAccelEnabled = config.gfxAccelEnabled;
        final boolean ocBridgeEnabled = config.ocBridgeEnabled;
        final boolean virtioScsiEnabled = config.virtioScsiEnabled;
        final boolean edk2Mode = config.edk2Mode;
        final boolean emitPflash = edk2Mode || config.pflashEnabled;
        final boolean emitFwCfg = edk2Mode || config.fwCfgEnabled;
        final boolean emitGoldfishRtc = edk2Mode || config.goldfishRtcEnabled;
        final int numHarts = Math.max(1, Math.min(8, config.numHarts));

        FdtWriter w = new FdtWriter();

        // Root node "/"
        w.beginNode("");
        w.propU32("#address-cells", 2);
        w.propU32("#size-cells", 2);
        w.propString("compatible", "riscv-virtio");
        w.propString("model", "riscv-virtio,ocriscv");

        // /chosen
        boolean hasFramebuffer = (framebufferBase != 0L && framebufferWidth > 0 && framebufferHeight > 0);
        w.beginNode("chosen");
        if (hasFramebuffer) {
            w.propU32("#address-cells", 2);
            w.propU32("#size-cells", 2);
            w.propEmpty("ranges");
        }
        if (!edk2Mode && bootargs != null && !bootargs.isEmpty()) {
            w.propString("bootargs", bootargs);
        }
        w.propString("stdout-path", "/soc/serial@" + Long.toHexString(Uart16550Device.BASE_ADDR));
        if (!edk2Mode && initrdEnd > initrdStart) {
            w.propU64("linux,initrd-start", initrdStart);
            w.propU64("linux,initrd-end", initrdEnd);
        }
        byte[] rngSeed = new byte[RNG_SEED_BYTES];
        RNG.nextBytes(rngSeed);
        w.propBytes("rng-seed", rngSeed);
        if (hasFramebuffer) {
            int stride = framebufferWidth * FramebufferDevice.BYTES_PER_PIXEL;
            long fbBytes = (long) stride * (long) framebufferHeight;
            long regSize = (fbBytes + 4095L) & ~4095L;
            w.beginNode("framebuffer@" + Long.toHexString(framebufferBase));
            w.propString("compatible", "simple-framebuffer");
            w.propU64Array("reg", framebufferBase, regSize);
            w.propU32("width", framebufferWidth);
            w.propU32("height", framebufferHeight);
            w.propU32("stride", stride);
            w.propString("format", FramebufferDevice.FORMAT_NAME);
            w.propString("status", "okay");
            w.endNode();
        }
        w.endNode();

        // /memory@80000000
        w.beginNode("memory@" + Long.toHexString(ramBase));
        w.propString("device_type", "memory");
        w.propU64Array("reg", ramBase, ramSize);
        w.endNode();

        // /flash@20000000 (QEMU virt dual-region CFI01 PFlash0 code + PFlash1 vars)
        if (emitPflash) {
            w.beginNode("flash@" + Long.toHexString(PFlashCfi01Device.PFLASH0_BASE_ADDR));
            w.propString("compatible", "cfi-flash");
            w.propU64Array(
                "reg",
                PFlashCfi01Device.PFLASH0_BASE_ADDR,
                PFlashCfi01Device.DEFAULT_SIZE,
                PFlashCfi01Device.PFLASH1_BASE_ADDR,
                PFlashCfi01Device.DEFAULT_SIZE);
            w.propU32("bank-width", PFlashCfi01Device.BANK_WIDTH);
            w.endNode();
        }

        // /fw-cfg@10100000 (QEMU fw_cfg MMIO + DMA)
        if (emitFwCfg) {
            w.beginNode("fw-cfg@" + Long.toHexString(QemuFwCfgMmioDevice.BASE_ADDR));
            w.propString("compatible", "qemu,fw-cfg-mmio");
            w.propU64Array("reg", QemuFwCfgMmioDevice.BASE_ADDR, QemuFwCfgMmioDevice.SIZE);
            w.propEmpty("dma-coherent");
            w.endNode();
        }

        // /cpus
        w.beginNode("cpus");
        w.propU32("#address-cells", 1);
        w.propU32("#size-cells", 0);
        w.propU32("timebase-frequency", (int) ClintDevice.TIMEBASE_HZ);

        for (int h = 0; h < numHarts; h++) {
            w.beginNode("cpu@" + h);
            if (numHarts > 1) {
                w.propU32("phandle", cpuNodePhandle(h));
            }
            w.propString("device_type", "cpu");
            w.propU32("reg", h);
            w.propString("status", "okay");
            w.propString("compatible", "riscv");
            w.propString("riscv,isa", edk2Mode ? ISA_EDK2 : ISA_LEGACY);
            w.propString("mmu-type", "riscv,sv39");

            w.beginNode("interrupt-controller");
            w.propU32("#interrupt-cells", 1);
            w.propEmpty("interrupt-controller");
            w.propString("compatible", "riscv,cpu-intc");
            w.propU32("phandle", cpuIntcPhandle(h));
            w.endNode(); // interrupt-controller

            w.endNode(); // cpu@h
        }

        if (numHarts > 1) {
            w.beginNode("cpu-map");
            w.beginNode("cluster0");
            for (int h = 0; h < numHarts; h++) {
                w.beginNode("core" + h);
                w.propU32("cpu", cpuNodePhandle(h));
                w.endNode();
            }
            w.endNode(); // cluster0
            w.endNode(); // cpu-map
        }
        w.endNode(); // cpus

        // /soc
        w.beginNode("soc");
        w.propU32("#address-cells", 2);
        w.propU32("#size-cells", 2);
        w.propString("compatible", "simple-bus");
        w.propEmpty("ranges");

        // /soc/clint@2000000
        int[] clintIrqs = new int[numHarts * 4];
        for (int h = 0; h < numHarts; h++) {
            int intc = cpuIntcPhandle(h);
            clintIrqs[h * 4] = intc;
            clintIrqs[h * 4 + 1] = 3;
            clintIrqs[h * 4 + 2] = intc;
            clintIrqs[h * 4 + 3] = 7;
        }
        w.beginNode("clint@" + Long.toHexString(ClintDevice.BASE_ADDR));
        w.propStringList("compatible", "sifive,clint0", "riscv,clint0");
        w.propU64Array("reg", ClintDevice.BASE_ADDR, ClintDevice.SIZE);
        w.propU32Array("interrupts-extended", clintIrqs);
        w.endNode();

        // /soc/plic@c000000
        int[] plicIrqs = new int[numHarts * 4];
        for (int h = 0; h < numHarts; h++) {
            int intc = cpuIntcPhandle(h);
            plicIrqs[h * 4] = intc;
            plicIrqs[h * 4 + 1] = 11;
            plicIrqs[h * 4 + 2] = intc;
            plicIrqs[h * 4 + 3] = 9;
        }
        w.beginNode("plic@" + Long.toHexString(PlicDevice.BASE_ADDR));
        w.propStringList("compatible", "sifive,plic-1.0.0", "riscv,plic0");
        w.propU64Array("reg", PlicDevice.BASE_ADDR, PlicDevice.SIZE);
        w.propU32("#address-cells", 0);
        w.propU32("#interrupt-cells", 1);
        w.propEmpty("interrupt-controller");
        w.propU32Array("interrupts-extended", plicIrqs);
        w.propU32("riscv,ndev", PlicDevice.NUM_SOURCES - 1);
        w.propU32("phandle", PHANDLE_PLIC);
        w.endNode();

        // /soc/serial@10000000
        w.beginNode("serial@" + Long.toHexString(Uart16550Device.BASE_ADDR));
        w.propString("compatible", "ns16550a");
        w.propU64Array("reg", Uart16550Device.BASE_ADDR, Uart16550Device.SIZE);
        w.propU32("clock-frequency", UART_CLOCK_HZ);
        w.propU32("reg-shift", 0);
        w.propU32("reg-io-width", 1);
        w.propU32("interrupt-parent", PHANDLE_PLIC);
        w.propU32("interrupts", Uart16550Device.IRQ_NUM);
        w.endNode();

        // /soc/test@100000 (SiFive Test/Syscon)
        w.beginNode("test@" + Long.toHexString(SysconDevice.BASE_ADDR));
        w.propStringList("compatible", "sifive,test1", "sifive,test0", "syscon");
        w.propU64Array("reg", SysconDevice.BASE_ADDR, SysconDevice.SIZE);
        w.propU32("phandle", PHANDLE_SYSCON);
        w.endNode();

        // /soc/rtc@101000 (Goldfish RTC, PLIC IRQ 19)
        if (emitGoldfishRtc) {
            w.beginNode("rtc@" + Long.toHexString(GoldfishRtcDevice.BASE_ADDR));
            w.propString("compatible", "google,goldfish-rtc");
            w.propU64Array("reg", GoldfishRtcDevice.BASE_ADDR, GoldfishRtcDevice.SIZE);
            w.propU32("interrupt-parent", PHANDLE_PLIC);
            w.propU32("interrupts", GoldfishRtcDevice.IRQ_NUM);
            w.endNode();
        }

        // /soc/virtio_mmio@10001000 ...
        for (int i = 0; i < virtioBlkCount; i++) {
            long base = VirtioBlockDevice.BASE_ADDR + (long) i * VirtioBlockDevice.STRIDE;
            int irq = VirtioBlockDevice.BASE_IRQ + i;
            w.beginNode("virtio_mmio@" + Long.toHexString(base));
            w.propString("compatible", "virtio,mmio");
            w.propU64Array("reg", base, VirtioBlockDevice.SIZE);
            w.propU32("interrupt-parent", PHANDLE_PLIC);
            w.propU32("interrupts", irq);
            w.endNode();
        }

        // /soc/virtio_mmio@10009000 (VirtIO-Net, PLIC IRQ 9 — only when OC Internet Card enabled)
        if (virtioNetEnabled) {
            w.beginNode("virtio_mmio@" + Long.toHexString(VirtioNetDevice.BASE_ADDR));
            w.propString("compatible", "virtio,mmio");
            w.propU64Array("reg", VirtioNetDevice.BASE_ADDR, VirtioNetDevice.SIZE);
            w.propU32("interrupt-parent", PHANDLE_PLIC);
            w.propU32("interrupts", VirtioNetDevice.IRQ_NUM);
            w.endNode();
        }

        // /soc/virtio_mmio@1000a000 (VirtIO-Input keyboard, PLIC IRQ 11 — when T4 Screen attached)
        if (virtioInputEnabled) {
            w.beginNode("virtio_mmio@" + Long.toHexString(VirtioInputDevice.KEYBOARD_BASE_ADDR));
            w.propString("compatible", "virtio,mmio");
            w.propU64Array("reg", VirtioInputDevice.KEYBOARD_BASE_ADDR, VirtioInputDevice.SIZE);
            w.propU32("interrupt-parent", PHANDLE_PLIC);
            w.propU32("interrupts", VirtioInputDevice.KEYBOARD_IRQ_NUM);
            w.endNode();
        }

        // /soc/virtio_mmio@1000b000 (VirtIO-Console /dev/hvc0 with VIRTIO_CONSOLE_F_SIZE, PLIC IRQ 12)
        if (virtioConsoleEnabled) {
            w.beginNode("virtio_mmio@" + Long.toHexString(VirtioConsoleDevice.BASE_ADDR));
            w.propString("compatible", "virtio,mmio");
            w.propU64Array("reg", VirtioConsoleDevice.BASE_ADDR, VirtioConsoleDevice.SIZE);
            w.propU32("interrupt-parent", PHANDLE_PLIC);
            w.propU32("interrupts", VirtioConsoleDevice.IRQ_NUM);
            w.endNode();
        }

        // /soc/virtio_mmio@1000c000 (VirtIO-GPU 2D display with live hot-resize, PLIC IRQ 13)
        if (virtioGpuEnabled) {
            w.beginNode("virtio_mmio@" + Long.toHexString(VirtioGpuDevice.BASE_ADDR));
            w.propString("compatible", "virtio,mmio");
            w.propU64Array("reg", VirtioGpuDevice.BASE_ADDR, VirtioGpuDevice.SIZE);
            w.propU32("interrupt-parent", PHANDLE_PLIC);
            w.propU32("interrupts", VirtioGpuDevice.IRQ_NUM);
            w.endNode();
        }

        // /soc/virtio_mmio@1000d000 (VirtIO-Console multiport "org.ocriscv.bridge", PLIC IRQ 14 — oc_bridge card)
        if (ocBridgeEnabled) {
            w.beginNode("virtio_mmio@" + Long.toHexString(VirtioOcBridgeDevice.BASE_ADDR));
            w.propString("compatible", "virtio,mmio");
            w.propU64Array("reg", VirtioOcBridgeDevice.BASE_ADDR, VirtioOcBridgeDevice.SIZE);
            w.propU32("interrupt-parent", PHANDLE_PLIC);
            w.propU32("interrupts", VirtioOcBridgeDevice.IRQ_NUM);
            w.endNode();
        }

        // /soc/gfx_accel@1000e000 + /soc/virtio_mmio@1000f000 (Tier 3 Graphics Accelerator Card, IRQs 15 & 16)
        if (gfxAccelEnabled) {
            w.beginNode("gfx_accel@" + Long.toHexString(GfxAccelDevice.BASE_ADDR));
            w.propString("compatible", "ocriscv,gfx-accel");
            w.propU64Array("reg", GfxAccelDevice.BASE_ADDR, GfxAccelDevice.SIZE);
            w.propU32("interrupt-parent", PHANDLE_PLIC);
            w.propU32("interrupts", GfxAccelDevice.IRQ_NUM);
            w.endNode();

            w.beginNode("virtio_mmio@" + Long.toHexString(VirtioGfxChannelDevice.BASE_ADDR));
            w.propString("compatible", "virtio,mmio");
            w.propU64Array("reg", VirtioGfxChannelDevice.BASE_ADDR, VirtioGfxChannelDevice.SIZE);
            w.propU32("interrupt-parent", PHANDLE_PLIC);
            w.propU32("interrupts", VirtioGfxChannelDevice.IRQ_NUM);
            w.endNode();
        }

        // /soc/virtio_mmio@10010000 (VirtIO-SCSI host adapter: /dev/srX optical, removable floppies, hotplug HDDs, IRQ
        // 17)
        if (virtioScsiEnabled) {
            w.beginNode("virtio_mmio@" + Long.toHexString(VirtioScsiDevice.BASE_ADDR));
            w.propString("compatible", "virtio,mmio");
            w.propU64Array("reg", VirtioScsiDevice.BASE_ADDR, VirtioScsiDevice.SIZE);
            w.propU32("interrupt-parent", PHANDLE_PLIC);
            w.propU32("interrupts", VirtioScsiDevice.IRQ_NUM);
            w.endNode();
        }

        // /soc/virtio_mmio@10011000 (VirtIO-Input tablet/mouse pointer, PLIC IRQ 18 — when T4 Screen attached)
        if (virtioInputEnabled) {
            w.beginNode("virtio_mmio@" + Long.toHexString(VirtioInputDevice.POINTER_BASE_ADDR));
            w.propString("compatible", "virtio,mmio");
            w.propU64Array("reg", VirtioInputDevice.POINTER_BASE_ADDR, VirtioInputDevice.SIZE);
            w.propU32("interrupt-parent", PHANDLE_PLIC);
            w.propU32("interrupts", VirtioInputDevice.POINTER_IRQ_NUM);
            w.endNode();
        }

        // /soc/virtio_mmio@10012000 (VirtIO-Sound full-duplex audio, PLIC IRQ 20 — exclusivity controlled by caller)
        if (config.virtioSoundEnabled) {
            w.beginNode("virtio_mmio@" + Long.toHexString(VirtioSoundDevice.BASE_ADDR));
            w.propString("compatible", "virtio,mmio");
            w.propU64Array("reg", VirtioSoundDevice.BASE_ADDR, VirtioSoundDevice.SIZE);
            w.propU32("interrupt-parent", PHANDLE_PLIC);
            w.propU32("interrupts", VirtioSoundDevice.IRQ_NUM);
            w.endNode();
        }

        // /soc/sb16@10013000 (Legacy ISA Sound Blaster 16 DSP 4.05 MMIO + PLIC IRQ 21)
        if (config.isaSb16Enabled) {
            w.beginNode("sb16@" + Long.toHexString(IsaSb16AudioDevice.BASE_ADDR));
            w.propStringList("compatible", "ocriscv,sb16", "creative,sb16");
            w.propU64Array("reg", IsaSb16AudioDevice.BASE_ADDR, IsaSb16AudioDevice.SIZE);
            w.propU32("interrupt-parent", PHANDLE_PLIC);
            w.propU32("interrupts", IsaSb16AudioDevice.IRQ_NUM);
            w.endNode();
        }

        // /soc/pci@30000000 (QEMU virt generic PCIe host bridge, ECAM + INTx on PLIC IRQs 32..35)
        if (config.pciEcamEnabled) {
            emitPciEcamNode(w);
        }

        w.endNode(); // soc

        // /poweroff
        w.beginNode("poweroff");
        w.propString("compatible", "syscon-poweroff");
        w.propU32("regmap", PHANDLE_SYSCON);
        w.propU32("offset", 0);
        w.propU32("value", SysconDevice.FINISHER_PASS);
        w.endNode();

        // /reboot
        w.beginNode("reboot");
        w.propString("compatible", "syscon-reboot");
        w.propU32("regmap", PHANDLE_SYSCON);
        w.propU32("offset", 0);
        w.propU32("value", SysconDevice.FINISHER_RESET);
        w.endNode();

        w.endNode(); // root

        return w.finish();
    }

    /** PCI {@code phys.hi} address-space codes for {@code ranges} (IEEE 1275 PCI binding). */
    private static final int PCI_SPACE_IO = 0x0100_0000;
    private static final int PCI_SPACE_MEM32 = 0x0200_0000;

    private static void emitPciEcamNode(FdtWriter w) {
        w.beginNode("pci@" + Long.toHexString(PciEcamHostBridge.ECAM_BASE));
        w.propU32Array("interrupt-map-mask", 0x1800, 0, 0, 7);
        int[] map = new int[4 * 4 * 6];
        int idx = 0;
        for (int slot = 0; slot < 4; slot++) {
            for (int pin = 1; pin <= 4; pin++) {
                map[idx++] = slot << 11;
                map[idx++] = 0;
                map[idx++] = 0;
                map[idx++] = pin;
                map[idx++] = PHANDLE_PLIC;
                map[idx++] = PciEcamHostBridge.intxIrqFor(slot, pin);
            }
        }
        w.propU32Array("interrupt-map", map);
        w.propU32Array(
            "ranges",
            PCI_SPACE_IO,
            0,
            0,
            (int) (PciEcamHostBridge.PIO_BASE >>> 32),
            (int) PciEcamHostBridge.PIO_BASE,
            (int) (PciEcamHostBridge.PIO_SIZE >>> 32),
            (int) PciEcamHostBridge.PIO_SIZE,
            PCI_SPACE_MEM32,
            (int) (PciEcamHostBridge.MMIO_BASE >>> 32),
            (int) PciEcamHostBridge.MMIO_BASE,
            (int) (PciEcamHostBridge.MMIO_BASE >>> 32),
            (int) PciEcamHostBridge.MMIO_BASE,
            (int) (PciEcamHostBridge.MMIO_SIZE >>> 32),
            (int) PciEcamHostBridge.MMIO_SIZE);
        w.propU64Array("reg", PciEcamHostBridge.ECAM_BASE, PciEcamHostBridge.ECAM_SIZE);
        w.propEmpty("dma-coherent");
        w.propU32Array("bus-range", 0, PciEcamHostBridge.BUS_COUNT - 1);
        w.propU32("linux,pci-domain", 0);
        w.propString("device_type", "pci");
        w.propString("compatible", "pci-host-ecam-generic");
        w.propString("status", "okay");
        w.propU32("#size-cells", 2);
        w.propU32("#interrupt-cells", 1);
        w.propU32("#address-cells", 3);
        w.endNode();
    }

    private static final class FdtWriter {

        private final ByteArrayOutputStream struct = new ByteArrayOutputStream(2048);
        private final ByteArrayOutputStream strings = new ByteArrayOutputStream(512);
        private final Map<String, Integer> stringOffsets = new LinkedHashMap<String, Integer>();

        void beginNode(String name) {
            writeBe32(struct, FDT_BEGIN_NODE);
            byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
            struct.write(nameBytes, 0, nameBytes.length);
            struct.write(0);
            padTo4(struct);
        }

        void endNode() {
            writeBe32(struct, FDT_END_NODE);
        }

        void propEmpty(String name) {
            propBytes(name, new byte[0]);
        }

        void propU32(String name, int value) {
            byte[] data = new byte[4];
            putBe32(data, 0, value);
            propBytes(name, data);
        }

        void propU32Array(String name, int... values) {
            byte[] data = new byte[values.length * 4];
            for (int i = 0; i < values.length; i++) {
                putBe32(data, i * 4, values[i]);
            }
            propBytes(name, data);
        }

        void propU64(String name, long value) {
            byte[] data = new byte[8];
            putBe64(data, 0, value);
            propBytes(name, data);
        }

        void propU64Array(String name, long... values) {
            byte[] data = new byte[values.length * 8];
            for (int i = 0; i < values.length; i++) {
                putBe64(data, i * 8, values[i]);
            }
            propBytes(name, data);
        }

        void propString(String name, String value) {
            byte[] raw = value.getBytes(StandardCharsets.UTF_8);
            byte[] nulTerminated = new byte[raw.length + 1];
            System.arraycopy(raw, 0, nulTerminated, 0, raw.length);
            propBytes(name, nulTerminated);
        }

        void propStringList(String name, String... values) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            for (int i = 0; i < values.length; i++) {
                byte[] raw = values[i].getBytes(StandardCharsets.UTF_8);
                baos.write(raw, 0, raw.length);
                baos.write(0);
            }
            propBytes(name, baos.toByteArray());
        }

        void propBytes(String name, byte[] data) {
            int nameOff = internString(name);
            writeBe32(struct, FDT_PROP);
            writeBe32(struct, data.length);
            writeBe32(struct, nameOff);
            if (data.length > 0) {
                struct.write(data, 0, data.length);
                padTo4(struct);
            }
        }

        private int internString(String name) {
            Integer existing = stringOffsets.get(name);
            if (existing != null) {
                return existing.intValue();
            }
            int offset = strings.size();
            byte[] raw = name.getBytes(StandardCharsets.UTF_8);
            strings.write(raw, 0, raw.length);
            strings.write(0);
            stringOffsets.put(name, Integer.valueOf(offset));
            return offset;
        }

        byte[] finish() {
            writeBe32(struct, FDT_END);

            byte[] structBytes = struct.toByteArray();
            byte[] stringsBytes = strings.toByteArray();

            int offMemRsvmap = HEADER_SIZE;
            int offDtStruct = offMemRsvmap + MEM_RSVMAP_SIZE;
            int offDtStrings = offDtStruct + structBytes.length;
            int rawTotal = offDtStrings + stringsBytes.length;
            int totalSize = (rawTotal + 7) & ~7;

            byte[] out = new byte[totalSize];
            putBe32(out, 0, FDT_MAGIC);
            putBe32(out, 4, totalSize);
            putBe32(out, 8, offDtStruct);
            putBe32(out, 12, offDtStrings);
            putBe32(out, 16, offMemRsvmap);
            putBe32(out, 20, FDT_VERSION);
            putBe32(out, 24, FDT_LAST_COMP_VERSION);
            putBe32(out, 28, 0); // boot_cpuid_phys
            putBe32(out, 32, stringsBytes.length);
            putBe32(out, 36, structBytes.length);

            // Memory reservation terminating entry (16 zero bytes) is already zeroed.
            System.arraycopy(structBytes, 0, out, offDtStruct, structBytes.length);
            System.arraycopy(stringsBytes, 0, out, offDtStrings, stringsBytes.length);
            return out;
        }

        private static void padTo4(ByteArrayOutputStream out) {
            while ((out.size() & 3) != 0) {
                out.write(0);
            }
        }

        private static void writeBe32(ByteArrayOutputStream out, int v) {
            out.write((v >>> 24) & 0xFF);
            out.write((v >>> 16) & 0xFF);
            out.write((v >>> 8) & 0xFF);
            out.write(v & 0xFF);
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
    }
}
