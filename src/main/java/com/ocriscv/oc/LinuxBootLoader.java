package com.ocriscv.oc;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.ElfLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.cpu.TrapException;
import com.ocriscv.platform.DeviceTreeBuilder;

/**
 * Loads a RISC-V 64-bit Linux kernel ({@code Image}, {@code Image.gz}, {@code vmlinuz-*} including
 * gzipped {@code Image} and EFI zboot {@code "zimg"} containers, {@code vmlinux} ELF64, or
 * {@code vmlinux.gz}), optional initrd/initramfs, and generated Flattened Device Tree
 * ({@code .dtb}) into guest RAM and configures {@link RiscVCpu} for Supervisor-mode boot
 * with Host SBI v1.0 enabled.
 */
public final class LinuxBootLoader {

    /** Default RISC-V Linux Image load offset from RAM base (2 MiB, matching OpenSBI / QEMU virt). */
    public static final long DEFAULT_TEXT_OFFSET = 0x0020_0000L;

    /** Page alignment for initrd and FDT placement (4 KiB). */
    public static final long PAGE_SIZE = 4096L;

    /** Default kernel command line when booting from a virtio-blk root filesystem. */
    public static final String DEFAULT_BOOTARGS_DISK = "console=ttyS0 earlycon=sbi root=/dev/vda rw";

    /** Default kernel command line when booting with an initrd/initramfs and no explicit bootargs. */
    public static final String DEFAULT_BOOTARGS_INITRD = "console=ttyS0 earlycon=sbi rdinit=/init";

    private static final int IMAGE_HEADER_MIN_SIZE = 64;
    private static final int IMAGE_TEXT_OFFSET_POS = 0x08;
    private static final int IMAGE_SIZE_POS = 0x10;
    private static final int IMAGE_MAGIC_POS = 0x30;
    private static final int IMAGE_MAGIC2_POS = 0x38;

    private static final int EFI_ZBOOT_HEADER_MIN_SIZE = 0x38;
    private static final int EFI_ZBOOT_PAYLOAD_OFFSET_POS = 0x08;
    private static final int EFI_ZBOOT_PAYLOAD_SIZE_POS = 0x0C;
    private static final int EFI_ZBOOT_COMP_TYPE_POS = 0x18;
    private static final int EFI_ZBOOT_COMP_TYPE_MAX_LEN = 32;

    private static final int PT_LOAD = 1;

    private static final int CSR_SATP = 0x180;
    private static final int CSR_MEDELEG = 0x302;
    private static final int CSR_MIDELEG = 0x303;
    private static final int CSR_MCOUNTEREN = 0x306;

    /**
     * Standard OpenSBI S-mode exception delegation mask:
     * misaligned/access faults, illegal insn, breakpoint, U-mode ecall, and Sv39 page faults.
     * Leaves S-mode ECALL (bit 9) and M-mode ECALL (bit 11) undelegated for Host SBI.
     */
    private static final long SMODE_MEDELEG = 0xB1FFL;

    /** Standard S-mode interrupt delegation mask: SSIP (1) | STIP (5) | SEIP (9). */
    private static final long SMODE_MIDELEG = (1L << 1) | (1L << 5) | (1L << 9);

    /** Enable S-mode read access to cycle (0), time (1), and instret (2) counters. */
    private static final long SMODE_MCOUNTEREN = 0x7L;

    private LinuxBootLoader() {}

    /**
     * Configuration bundle for booting a Linux kernel on {@link RiscVCpu}.
     */
    public static final class BootConfig {

        public final byte[] kernelImage;
        public final byte[] initrdImage;
        public final String bootargs;
        public final int virtioBlkCount;
        public final boolean virtioNetEnabled;

        public BootConfig(byte[] kernelImage) {
            this(kernelImage, null, null, 0, false);
        }

        public BootConfig(byte[] kernelImage, byte[] initrdImage, String bootargs, int virtioBlkCount) {
            this(kernelImage, initrdImage, bootargs, virtioBlkCount, false);
        }

        public BootConfig(byte[] kernelImage, byte[] initrdImage, String bootargs, int virtioBlkCount,
            boolean virtioNetEnabled) {
            this.kernelImage = kernelImage;
            this.initrdImage = initrdImage;
            this.bootargs = bootargs;
            this.virtioBlkCount = virtioBlkCount;
            this.virtioNetEnabled = virtioNetEnabled;
        }

        public byte[] getKernelImage() {
            return kernelImage;
        }

        public byte[] getInitrdImage() {
            return initrdImage;
        }

        public String getBootargs() {
            return bootargs;
        }

        public int getVirtioBlkCount() {
            return virtioBlkCount;
        }

        public boolean isVirtioNetEnabled() {
            return virtioNetEnabled;
        }
    }

    /**
     * Result metadata returned after loading a Linux kernel, optional initrd, and FDT into RAM.
     */
    public static final class BootResult {

        public final long entryPc;
        public final long dtbAddr;
        public final long initrdStart;
        public final long initrdEnd;
        public final boolean supervisorMode;

        public BootResult(long entryPc, long dtbAddr, long initrdStart, long initrdEnd, boolean supervisorMode) {
            this.entryPc = entryPc;
            this.dtbAddr = dtbAddr;
            this.initrdStart = initrdStart;
            this.initrdEnd = initrdEnd;
            this.supervisorMode = supervisorMode;
        }

        public long getEntryPc() {
            return entryPc;
        }

        public long getDtbAddr() {
            return dtbAddr;
        }

        public long getInitrdStart() {
            return initrdStart;
        }

        public long getInitrdEnd() {
            return initrdEnd;
        }

        public boolean isSupervisorMode() {
            return supervisorMode;
        }
    }

    /**
     * Detects a standard RISC-V Linux {@code Image} boot header:
     * {@code "RISCV\0\0\0"} at offset {@code 0x30} or {@code "RSC\x05"} at offset {@code 0x38}.
     */
    public static boolean isLinuxImage(byte[] data) {
        if (data == null || data.length < IMAGE_HEADER_MIN_SIZE) {
            return false;
        }
        boolean magic1 = data[IMAGE_MAGIC_POS] == 0x52 && data[IMAGE_MAGIC_POS + 1] == 0x49
            && data[IMAGE_MAGIC_POS + 2] == 0x53
            && data[IMAGE_MAGIC_POS + 3] == 0x43
            && data[IMAGE_MAGIC_POS + 4] == 0x56
            && data[IMAGE_MAGIC_POS + 5] == 0x00
            && data[IMAGE_MAGIC_POS + 6] == 0x00
            && data[IMAGE_MAGIC_POS + 7] == 0x00;
        if (magic1) {
            return true;
        }
        return data[IMAGE_MAGIC2_POS] == 0x52 && data[IMAGE_MAGIC2_POS + 1] == 0x53
            && data[IMAGE_MAGIC2_POS + 2] == 0x43
            && data[IMAGE_MAGIC2_POS + 3] == 0x05;
    }

    /**
     * Detects the 2-byte gzip header magic ({@code 0x1F 0x8B}).
     */
    public static boolean isGzipped(byte[] data) {
        return data != null && data.length >= 2 && (data[0] & 0xFF) == 0x1F && (data[1] & 0xFF) == 0x8B;
    }

    /**
     * Detects a Linux {@code CONFIG_EFI_ZBOOT} container: PE/COFF {@code "MZ"} at offset {@code 0x00}
     * and {@code "zimg"} magic at offset {@code 0x04}.
     */
    public static boolean isEfiZboot(byte[] data) {
        return data != null && data.length >= EFI_ZBOOT_HEADER_MIN_SIZE
            && data[0] == 'M'
            && data[1] == 'Z'
            && data[4] == 'z'
            && data[5] == 'i'
            && data[6] == 'm'
            && data[7] == 'g';
    }

    /**
     * Quick magic check for any supported Linux kernel container or image format (RISC-V {@code Image},
     * ELF64 {@code vmlinux}, gzipped {@code Image.gz}/{@code vmlinuz-*}, or EFI zboot {@code "zimg"}).
     */
    public static boolean isRecognizedKernelImage(byte[] data) {
        return isLinuxImage(data) || ElfLoader.isElf(data) || isEfiZboot(data) || isGzipped(data);
    }

    /**
     * Extracts (and decompresses if gzipped) the inner RISC-V kernel payload from a Linux
     * {@code CONFIG_EFI_ZBOOT} ({@code "zimg"}) container.
     *
     * @throws IllegalArgumentException if the zboot header is malformed, compression is unsupported,
     *                                  or the extracted payload exceeds {@code maxOutBytes}.
     */
    public static byte[] unwrapEfiZboot(byte[] data, int maxOutBytes) {
        if (!isEfiZboot(data)) {
            return data;
        }
        long payloadOffset = readU32(data, EFI_ZBOOT_PAYLOAD_OFFSET_POS) & 0xFFFF_FFFFL;
        long payloadSize = readU32(data, EFI_ZBOOT_PAYLOAD_SIZE_POS) & 0xFFFF_FFFFL;
        if (payloadOffset < EFI_ZBOOT_HEADER_MIN_SIZE || payloadSize <= 0L
            || payloadOffset + payloadSize > (long) data.length) {
            throw new IllegalArgumentException(
                String.format(
                    "Invalid EFI zboot payload range (offset=0x%x, size=%d, fileLen=%d)",
                    payloadOffset,
                    payloadSize,
                    data.length));
        }

        int compLen = 0;
        int maxComp = Math.min(EFI_ZBOOT_COMP_TYPE_MAX_LEN, data.length - EFI_ZBOOT_COMP_TYPE_POS);
        while (compLen < maxComp && data[EFI_ZBOOT_COMP_TYPE_POS + compLen] != 0) {
            compLen++;
        }
        String compType = new String(data, EFI_ZBOOT_COMP_TYPE_POS, compLen, StandardCharsets.US_ASCII).trim()
            .toLowerCase(Locale.ROOT);

        byte[] payload = Arrays.copyOfRange(data, (int) payloadOffset, (int) (payloadOffset + payloadSize));
        if ("gzip".equals(compType) || isGzipped(payload)) {
            return maybeGunzip(payload, maxOutBytes);
        }
        if (compType.isEmpty() || "none".equals(compType) || isLinuxImage(payload) || ElfLoader.isElf(payload)) {
            if (maxOutBytes > 0 && payload.length > maxOutBytes) {
                throw new IllegalArgumentException(
                    "EFI zboot kernel payload exceeds maximum allowed size of " + maxOutBytes + " bytes");
            }
            return payload;
        }
        throw new IllegalArgumentException(
            "Unsupported EFI zboot compression '" + compType + "' (supported: gzip, uncompressed)");
    }

    /**
     * Transparently unwraps a gzipped kernel ({@code Image.gz}, {@code vmlinuz-lts}, {@code vmlinux.gz})
     * and/or a Linux EFI zboot ({@code "zimg"}) container, enforcing {@code maxOutBytes}.
     */
    public static byte[] unwrapKernelImage(byte[] data, int maxOutBytes) {
        if (data == null) {
            return null;
        }
        byte[] current = data;
        if (isGzipped(current)) {
            current = maybeGunzip(current, maxOutBytes);
        }
        if (isEfiZboot(current)) {
            current = unwrapEfiZboot(current, maxOutBytes);
        }
        return current;
    }

    /**
     * Transparently decompresses a gzipped image ({@code Image.gz} / {@code vmlinux.gz}) with a
     * strict maximum output byte cap, or returns {@code data} unchanged if not gzipped.
     *
     * @throws IllegalArgumentException if decompression fails or exceeds {@code maxOutBytes}.
     */
    public static byte[] maybeGunzip(byte[] data, int maxOutBytes) {
        if (data == null) {
            return null;
        }
        if (!isGzipped(data)) {
            return data;
        }
        if (maxOutBytes <= 0) {
            throw new IllegalArgumentException("maxOutBytes must be positive: " + maxOutBytes);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxOutBytes, Math.max(4096, data.length * 2)));
        byte[] buf = new byte[8192];
        int total = 0;
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(data))) {
            int n;
            while ((n = gzip.read(buf)) >= 0) {
                if (n == 0) {
                    continue;
                }
                if (total > maxOutBytes - n) {
                    throw new IllegalArgumentException(
                        "Decompressed Linux image exceeds maximum allowed size of " + maxOutBytes + " bytes");
                }
                out.write(buf, 0, n);
                total += n;
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to decompress gzipped Linux image: " + e.getMessage(), e);
        }
        return out.toByteArray();
    }

    /**
     * Resolves the effective kernel command line from {@link BootConfig}.
     */
    public static String resolveBootargs(BootConfig cfg) {
        if (cfg != null && cfg.bootargs != null) {
            String trimmed = cfg.bootargs.trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }
        boolean hasInitrd = cfg != null && cfg.initrdImage != null && cfg.initrdImage.length > 0;
        return hasInitrd ? DEFAULT_BOOTARGS_INITRD : DEFAULT_BOOTARGS_DISK;
    }

    /**
     * Loads a Linux kernel, optional initrd, and generated FDT into {@code cpu}'s RAM, and resets
     * the CPU into Supervisor mode with Host SBI enabled and {@code a0 = 0}, {@code a1 = dtbAddr}.
     *
     * @throws IllegalArgumentException if the kernel format is unsupported or RAM is insufficient.
     */
    public static BootResult loadLinux(BootConfig cfg, RiscVCpu cpu) {
        if (cfg == null) {
            throw new IllegalArgumentException("BootConfig must not be null");
        }
        if (cpu == null) {
            throw new IllegalArgumentException("RiscVCpu must not be null");
        }
        if (cfg.kernelImage == null || cfg.kernelImage.length == 0) {
            throw new IllegalArgumentException("Linux kernel image is empty");
        }

        RamMemory ram = cpu.getRam();
        if (ram == null || ram.getSizeBytes() <= 0L) {
            throw new IllegalArgumentException("Guest RAM is not initialized");
        }
        long ramBase = ram.getBaseAddress();
        long ramSize = ram.getSizeBytes();
        long ramEnd = ramBase + ramSize;

        int maxKernelUnwrapBytes = (int) Math.min(ramSize, (long) Integer.MAX_VALUE);
        byte[] kernel = unwrapKernelImage(cfg.kernelImage, maxKernelUnwrapBytes);
        if (kernel == null || kernel.length == 0) {
            throw new IllegalArgumentException("Decompressed Linux kernel image is empty");
        }

        ram.clear();

        final long entryPc;
        final long kernelEnd;

        if (ElfLoader.isElf(kernel)) {
            ElfLayout elfLayout = inspectElf64Layout(kernel, ramBase, ramEnd);
            long rawEntry = ElfLoader.load(kernel, ram);
            entryPc = resolveElfEntryPc(rawEntry, elfLayout, ramBase, ramEnd);
            kernelEnd = elfLayout.highestEnd;
        } else if (isLinuxImage(kernel)) {
            long textOffset = readU64(kernel, IMAGE_TEXT_OFFSET_POS);
            if (textOffset == 0L) {
                textOffset = DEFAULT_TEXT_OFFSET;
            }
            if (textOffset < 0L || textOffset >= ramSize) {
                throw new IllegalArgumentException(
                    String.format("Linux Image text_offset 0x%x does not fit in RAM (%d bytes)", textOffset, ramSize));
            }
            long imageSize = readU64(kernel, IMAGE_SIZE_POS);
            long footprint = (imageSize > (long) kernel.length) ? imageSize : (long) kernel.length;
            long loadAddr = ramBase + textOffset;
            if (footprint < 0L || footprint > ramEnd - loadAddr) {
                throw new IllegalArgumentException(
                    String.format(
                        "Linux Image (offset=0x%x, size=%d bytes) exceeds available RAM (%d bytes)",
                        textOffset,
                        footprint,
                        ramSize));
            }
            try {
                ram.writeBytes(loadAddr, kernel);
            } catch (TrapException e) {
                throw new IllegalArgumentException("Failed to write Linux Image into RAM: " + e.getMessage(), e);
            }
            entryPc = loadAddr;
            kernelEnd = loadAddr + footprint;
        } else {
            throw new IllegalArgumentException(
                "Unsupported Linux kernel format: expected RISC-V Image, EFI zboot (zimg), gzipped Image, or ELF64 executable");
        }

        // Place FDT near the top of RAM (4 KiB aligned) and optional initrd right below FDT (4 KiB aligned).
        String bootargs = resolveBootargs(cfg);
        int blkCount = Math.max(0, cfg.virtioBlkCount);
        boolean hasInitrd = cfg.initrdImage != null && cfg.initrdImage.length > 0;

        byte[] probeDtb = DeviceTreeBuilder.build(
            ramBase,
            ramSize,
            hasInitrd ? ramBase : 0L,
            hasInitrd ? ramBase + 1L : 0L,
            bootargs,
            blkCount,
            cfg.virtioNetEnabled);
        long dtbReserve = alignUp(probeDtb.length, PAGE_SIZE);
        long dtbAddr = alignDown(ramEnd - dtbReserve, PAGE_SIZE);

        long initrdStart = 0L;
        long initrdEnd = 0L;
        if (hasInitrd) {
            long initrdLen = cfg.initrdImage.length;
            if (initrdLen > dtbAddr - ramBase) {
                throw new IllegalArgumentException(
                    String.format(
                        "Insufficient RAM (%d bytes) for kernel, initrd (%d bytes), and FDT (%d bytes)",
                        ramSize,
                        initrdLen,
                        probeDtb.length));
            }
            initrdStart = alignDown(dtbAddr - initrdLen, PAGE_SIZE);
            initrdEnd = initrdStart + initrdLen;
            if (initrdStart < kernelEnd) {
                throw new IllegalArgumentException(
                    String.format(
                        "Insufficient RAM (%d bytes): initrd at 0x%016x overlaps kernel ending at 0x%016x",
                        ramSize,
                        initrdStart,
                        kernelEnd));
            }
        } else if (dtbAddr < kernelEnd) {
            throw new IllegalArgumentException(
                String.format(
                    "Insufficient RAM (%d bytes): FDT at 0x%016x overlaps kernel ending at 0x%016x",
                    ramSize,
                    dtbAddr,
                    kernelEnd));
        }

        byte[] dtb = DeviceTreeBuilder
            .build(ramBase, ramSize, initrdStart, initrdEnd, bootargs, blkCount, cfg.virtioNetEnabled);
        if ((long) dtb.length > ramEnd - dtbAddr) {
            throw new IllegalArgumentException(
                String.format("Generated FDT (%d bytes) exceeds reserved top-of-RAM space", dtb.length));
        }

        try {
            if (hasInitrd) {
                ram.writeBytes(initrdStart, cfg.initrdImage);
            }
            ram.writeBytes(dtbAddr, dtb);
        } catch (TrapException e) {
            throw new IllegalArgumentException("Failed to write initrd/FDT into RAM: " + e.getMessage(), e);
        }

        // Configure CPU state for RISC-V Supervisor-mode boot with Host SBI.
        cpu.reset(entryPc);
        CsrFile csrs = cpu.getCsrs();
        csrs.setMisa(CsrFile.MISA_RV64GCV);
        configureSupervisorBootCsrs(csrs);
        cpu.setPrivilege(RiscVCpu.PRIV_S);
        cpu.setHostSbiEnabled(true);
        cpu.setReg(RiscVCpu.REG_A0, 0L); // hartid 0
        cpu.setReg(RiscVCpu.REG_A1, dtbAddr);
        cpu.flushTlb();

        return new BootResult(entryPc, dtbAddr, initrdStart, initrdEnd, true);
    }

    private static void configureSupervisorBootCsrs(CsrFile csrs) {
        try {
            csrs.write(CSR_SATP, 0L, 0L);
            csrs.write(CSR_MEDELEG, SMODE_MEDELEG, 0L);
            csrs.write(CSR_MIDELEG, SMODE_MIDELEG, 0L);
            csrs.write(CSR_MCOUNTEREN, SMODE_MCOUNTEREN, 0L);
        } catch (TrapException ignored) {
            // M-mode setup writes never trap on a full RV64GC CsrFile.
        }
    }

    private static final class ElfLayout {

        long highestEnd;
        long translatedEntry;
        boolean hasTranslatedEntry;
    }

    private static ElfLayout inspectElf64Layout(byte[] elf, long ramBase, long ramEnd) {
        ElfLayout layout = new ElfLayout();
        layout.highestEnd = ramBase;

        long eEntry = readU64(elf, 24);
        long ePhoff = readU64(elf, 32);
        int ePhentsize = readU16(elf, 54);
        int ePhnum = readU16(elf, 56);
        if (ePhnum <= 0 || ePhentsize < 56) {
            return layout;
        }

        for (int i = 0; i < ePhnum; i++) {
            long phPosLong = ePhoff + (long) i * ePhentsize;
            if (phPosLong < 0L || phPosLong + 56L > elf.length) {
                break;
            }
            int ph = (int) phPosLong;
            if (readU32(elf, ph) != PT_LOAD) {
                continue;
            }
            long pVaddr = readU64(elf, ph + 16);
            long pPaddr = readU64(elf, ph + 24);
            long pMemsz = readU64(elf, ph + 40);
            long targetAddr = (pPaddr != 0L) ? pPaddr : pVaddr;
            long segEnd = targetAddr + pMemsz;
            if (segEnd > layout.highestEnd && segEnd <= ramEnd) {
                layout.highestEnd = segEnd;
            }
            if (!layout.hasTranslatedEntry && pPaddr != 0L && pMemsz > 0L) {
                long offsetFromVaddr = eEntry - pVaddr;
                if (Long.compareUnsigned(offsetFromVaddr, pMemsz) < 0) {
                    long candidate = pPaddr + offsetFromVaddr;
                    if (candidate >= ramBase && candidate < ramEnd) {
                        layout.translatedEntry = candidate;
                        layout.hasTranslatedEntry = true;
                    }
                }
            }
        }
        return layout;
    }

    private static long resolveElfEntryPc(long rawEntry, ElfLayout layout, long ramBase, long ramEnd) {
        if (rawEntry >= ramBase && rawEntry < ramEnd) {
            return rawEntry;
        }
        if (layout.hasTranslatedEntry) {
            return layout.translatedEntry;
        }
        // Fallback: mask high kernel virtual address into physical RAM space if in range.
        long masked = ramBase + (rawEntry & 0x3FFF_FFFFL);
        if (masked >= ramBase && masked < ramEnd) {
            return masked;
        }
        return rawEntry;
    }

    private static long alignUp(long value, long align) {
        return (value + align - 1L) & ~(align - 1L);
    }

    private static long alignDown(long value, long align) {
        return value & ~(align - 1L);
    }

    private static int readU16(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8);
    }

    private static int readU32(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8)
            | ((buf[off + 2] & 0xFF) << 16)
            | ((buf[off + 3] & 0xFF) << 24);
    }

    private static long readU64(byte[] buf, int off) {
        return (buf[off] & 0xFFL) | ((buf[off + 1] & 0xFFL) << 8)
            | ((buf[off + 2] & 0xFFL) << 16)
            | ((buf[off + 3] & 0xFFL) << 24)
            | ((buf[off + 4] & 0xFFL) << 32)
            | ((buf[off + 5] & 0xFFL) << 40)
            | ((buf[off + 6] & 0xFFL) << 48)
            | ((buf[off + 7] & 0xFFL) << 56);
    }
}
