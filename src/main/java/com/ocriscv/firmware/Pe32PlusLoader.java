package com.ocriscv.firmware;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * PE32+ ({@code IMAGE_FILE_MACHINE_RISCV64 = 0x5064}) UEFI image loader with base relocation
 * ({@code .reloc}) support for loading unmodified RISC-V 64-bit UEFI applications such as GRUB2
 * ({@code EFI/BOOT/bootriscv64.efi}), systemd-boot, and Linux PE32+ EFI stub kernels.
 */
public final class Pe32PlusLoader {

    public static final int IMAGE_FILE_MACHINE_RISCV64 = 0x5064;
    public static final int PE32_PLUS_MAGIC = 0x020B;
    public static final int SUBSYSTEM_EFI_APPLICATION = 10;
    public static final int SUBSYSTEM_EFI_BOOT_SERVICE_DRIVER = 11;
    public static final int SUBSYSTEM_EFI_RUNTIME_DRIVER = 12;

    private static final int DATA_DIR_BASERELOC = 5;

    private static final int IMAGE_REL_BASED_ABSOLUTE = 0;
    private static final int IMAGE_REL_BASED_HIGHLOW = 3;
    private static final int IMAGE_REL_BASED_RISCV_HIGH20 = 5;
    private static final int IMAGE_REL_BASED_RISCV_LOW12I = 7;
    private static final int IMAGE_REL_BASED_RISCV_LOW12S = 8;
    private static final int IMAGE_REL_BASED_DIR64 = 10;

    private Pe32PlusLoader() {}

    public static final class SectionInfo {

        public final int virtualSize;
        public final int virtualAddress;
        public final int sizeOfRawData;
        public final int pointerToRawData;

        public SectionInfo(int virtualSize, int virtualAddress, int sizeOfRawData, int pointerToRawData) {
            this.virtualSize = virtualSize;
            this.virtualAddress = virtualAddress;
            this.sizeOfRawData = sizeOfRawData;
            this.pointerToRawData = pointerToRawData;
        }
    }

    public static final class PeHeaderInfo {

        public final long imageBase;
        public final int entryRva;
        public final int sizeOfImage;
        public final int sizeOfHeaders;
        public final int sectionAlignment;
        public final int subsystem;
        public final int relocRva;
        public final int relocSize;
        public final List<SectionInfo> sections;

        public PeHeaderInfo(long imageBase, int entryRva, int sizeOfImage, int sizeOfHeaders, int sectionAlignment,
            int subsystem, int relocRva, int relocSize, List<SectionInfo> sections) {
            this.imageBase = imageBase;
            this.entryRva = entryRva;
            this.sizeOfImage = sizeOfImage;
            this.sizeOfHeaders = sizeOfHeaders;
            this.sectionAlignment = sectionAlignment;
            this.subsystem = subsystem;
            this.relocRva = relocRva;
            this.relocSize = relocSize;
            this.sections = Collections.unmodifiableList(sections);
        }
    }

    public static final class LoadedPe {

        public final long loadAddress;
        public final long imageSize;
        public final long entryPc;
        public final int subsystem;

        public LoadedPe(long loadAddress, long imageSize, long entryPc, int subsystem) {
            this.loadAddress = loadAddress;
            this.imageSize = imageSize;
            this.entryPc = entryPc;
            this.subsystem = subsystem;
        }
    }

    /**
     * Quick check for a PE32+ RISC-V 64-bit executable header.
     */
    public static boolean isRiscV64Pe(byte[] data) {
        if (data == null || data.length < 0x80) {
            return false;
        }
        if (data[0] != 'M' || data[1] != 'Z') {
            return false;
        }
        int peOff = readU32LE(data, 0x3C);
        if (peOff < 0 || peOff + 24 + 112 > data.length) {
            return false;
        }
        if (data[peOff] != 'P' || data[peOff + 1] != 'E' || data[peOff + 2] != 0 || data[peOff + 3] != 0) {
            return false;
        }
        int machine = readU16LE(data, peOff + 4);
        int magic = readU16LE(data, peOff + 24);
        return machine == IMAGE_FILE_MACHINE_RISCV64 && magic == PE32_PLUS_MAGIC;
    }

    /**
     * Parses and validates a RISC-V 64-bit PE32+ image header and section table.
     */
    public static PeHeaderInfo inspect(byte[] data) {
        if (data == null || data.length < 0x80) {
            throw new IllegalArgumentException("PE32+ image is too small");
        }
        if (data[0] != 'M' || data[1] != 'Z') {
            throw new IllegalArgumentException("Missing DOS MZ signature");
        }
        int peOff = readU32LE(data, 0x3C);
        if (peOff < 0 || peOff + 24 > data.length) {
            throw new IllegalArgumentException("Invalid PE header offset: " + peOff);
        }
        if (data[peOff] != 'P' || data[peOff + 1] != 'E' || data[peOff + 2] != 0 || data[peOff + 3] != 0) {
            throw new IllegalArgumentException("Missing PE00 signature");
        }

        int machine = readU16LE(data, peOff + 4);
        if (machine != IMAGE_FILE_MACHINE_RISCV64) {
            throw new IllegalArgumentException(
                String.format("Unsupported PE machine 0x%04x (expected RISCV64 0x5064)", machine));
        }
        int numSections = readU16LE(data, peOff + 6);
        int optHeaderSize = readU16LE(data, peOff + 20);
        int optOff = peOff + 24;
        if (optHeaderSize < 112 || optOff + optHeaderSize > data.length) {
            throw new IllegalArgumentException("Truncated PE32+ optional header");
        }
        int magic = readU16LE(data, optOff);
        if (magic != PE32_PLUS_MAGIC) {
            throw new IllegalArgumentException(String.format("Not a PE32+ image (magic=0x%04x)", magic));
        }

        int entryRva = readU32LE(data, optOff + 16);
        long imageBase = readU64LE(data, optOff + 24);
        int sectionAlignment = readU32LE(data, optOff + 32);
        int sizeOfImage = readU32LE(data, optOff + 56);
        int sizeOfHeaders = readU32LE(data, optOff + 60);
        int subsystem = readU16LE(data, optOff + 68);
        int numRvaAndSizes = readU32LE(data, optOff + 108);

        if (sizeOfImage <= 0 || sizeOfHeaders < 0 || sizeOfHeaders > sizeOfImage) {
            throw new IllegalArgumentException(
                "Invalid PE32+ image sizes: sizeOfImage=" + sizeOfImage + " sizeOfHeaders=" + sizeOfHeaders);
        }
        if (entryRva < 0 || entryRva >= sizeOfImage) {
            throw new IllegalArgumentException("Invalid PE32+ entryRva: 0x" + Integer.toHexString(entryRva));
        }

        int relocRva = 0;
        int relocSize = 0;
        int dataDirOff = optOff + 112;
        if (numRvaAndSizes > DATA_DIR_BASERELOC
            && dataDirOff + (DATA_DIR_BASERELOC + 1) * 8 <= optOff + optHeaderSize) {
            relocRva = readU32LE(data, dataDirOff + DATA_DIR_BASERELOC * 8);
            relocSize = readU32LE(data, dataDirOff + DATA_DIR_BASERELOC * 8 + 4);
        }

        int secTableOff = optOff + optHeaderSize;
        if (secTableOff + numSections * 40 > data.length) {
            throw new IllegalArgumentException("Truncated PE32+ section table");
        }
        List<SectionInfo> sections = new ArrayList<SectionInfo>(numSections);
        for (int i = 0; i < numSections; i++) {
            int s = secTableOff + i * 40;
            int vSize = readU32LE(data, s + 8);
            int vAddr = readU32LE(data, s + 12);
            int rawSize = readU32LE(data, s + 16);
            int rawPtr = readU32LE(data, s + 20);
            sections.add(new SectionInfo(vSize, vAddr, rawSize, rawPtr));
        }

        return new PeHeaderInfo(
            imageBase,
            entryRva,
            sizeOfImage,
            sizeOfHeaders,
            sectionAlignment,
            subsystem,
            relocRva,
            relocSize,
            sections);
    }

    /**
     * Loads a PE32+ RISC-V 64-bit image into {@code ram} at {@code loadAddr} and applies base relocations.
     */
    public static LoadedPe load(byte[] peBytes, RamMemory ram, long loadAddr) throws TrapException {
        PeHeaderInfo info = inspect(peBytes);
        long ramBase = ram.getBaseAddress();
        long ramEnd = ramBase + (long) ram.getSize();
        if (loadAddr < ramBase || loadAddr + (long) info.sizeOfImage > ramEnd) {
            throw new IllegalArgumentException(
                String.format(
                    "PE32+ image (size=0x%x) does not fit at 0x%x (RAM 0x%x..0x%x)",
                    info.sizeOfImage,
                    loadAddr,
                    ramBase,
                    ramEnd));
        }

        // Zero entire image span (ensures .bss and padding are zeroed).
        ram.zeroBytes(loadAddr, info.sizeOfImage);

        // Copy headers.
        int hdrCopy = Math.min(info.sizeOfHeaders, peBytes.length);
        if (hdrCopy > 0) {
            ram.writeBytes(loadAddr, peBytes, 0, hdrCopy);
        }

        // Copy each section.
        for (int i = 0; i < info.sections.size(); i++) {
            SectionInfo sec = info.sections.get(i);
            if (sec.sizeOfRawData <= 0 || sec.pointerToRawData < 0) {
                continue;
            }
            if (sec.virtualAddress < 0 || sec.virtualAddress >= info.sizeOfImage) {
                throw new IllegalArgumentException(
                    "PE32+ section virtualAddress out of bounds: 0x" + Integer.toHexString(sec.virtualAddress));
            }
            int maxDest = info.sizeOfImage - sec.virtualAddress;
            int maxSrc = peBytes.length - sec.pointerToRawData;
            int copyLen = Math.min(sec.sizeOfRawData, Math.min(maxDest, maxSrc));
            if (copyLen > 0) {
                ram.writeBytes(loadAddr + (long) sec.virtualAddress, peBytes, sec.pointerToRawData, copyLen);
            }
        }

        // Apply base relocations if relocated away from preferred ImageBase.
        long delta = loadAddr - info.imageBase;
        if (delta != 0L && info.relocRva > 0 && info.relocSize >= 8) {
            applyRelocations(ram, loadAddr, info.sizeOfImage, info.relocRva, info.relocSize, delta);
        }

        return new LoadedPe(loadAddr, info.sizeOfImage, loadAddr + (long) info.entryRva, info.subsystem);
    }

    private static void applyRelocations(RamMemory ram, long loadAddr, int sizeOfImage, int relocRva, int relocSize,
        long delta) throws TrapException {
        if ((long) relocRva + (long) relocSize > (long) sizeOfImage) {
            throw new IllegalArgumentException("PE32+ relocation directory exceeds image bounds");
        }
        long pos = loadAddr + (long) relocRva;
        long end = pos + (long) relocSize;

        while (pos + 8L <= end) {
            long pageRva = ram.read32(pos) & 0xFFFF_FFFFL;
            int blockSize = ram.read32(pos + 4L);
            if (blockSize < 8 || pos + (long) blockSize > end) {
                break;
            }
            int entryCount = (blockSize - 8) / 2;
            for (int i = 0; i < entryCount; i++) {
                int entry = ram.read16(pos + 8L + (long) i * 2L) & 0xFFFF;
                int type = (entry >>> 12) & 0xF;
                int offset = entry & 0xFFF;
                if (type == IMAGE_REL_BASED_ABSOLUTE) {
                    continue;
                }
                long rva = pageRva + offset;
                if (rva < 0L || rva + 4L > (long) sizeOfImage) {
                    throw new IllegalArgumentException(
                        "PE32+ relocation target out of bounds: rva=0x" + Long.toHexString(rva));
                }
                long target = loadAddr + rva;
                if (type == IMAGE_REL_BASED_DIR64) {
                    if (rva + 8L > (long) sizeOfImage) {
                        throw new IllegalArgumentException("PE32+ DIR64 relocation out of bounds");
                    }
                    long cur = ram.read64(target);
                    ram.write64(target, cur + delta);
                } else if (type == IMAGE_REL_BASED_HIGHLOW) {
                    int cur = ram.read32(target);
                    ram.write32(target, cur + (int) delta);
                } else if (type == IMAGE_REL_BASED_RISCV_HIGH20) {
                    int insn = ram.read32(target);
                    int hi20 = insn & 0xFFFF_F000;
                    int newHi20 = (hi20 + (int) ((delta + 0x800L) & ~0xFFFL)) & 0xFFFF_F000;
                    ram.write32(target, (insn & 0xFFF) | newHi20);
                } else if (type == IMAGE_REL_BASED_RISCV_LOW12I) {
                    int insn = ram.read32(target);
                    int imm = insn >> 20;
                    int newImm = (imm + (int) delta) & 0xFFF;
                    ram.write32(target, (insn & 0x000F_FFFF) | (newImm << 20));
                } else if (type == IMAGE_REL_BASED_RISCV_LOW12S) {
                    int insn = ram.read32(target);
                    int imm = ((insn >>> 25) << 5) | ((insn >>> 7) & 0x1F);
                    if ((imm & 0x800) != 0) {
                        imm |= ~0xFFF;
                    }
                    int newImm = (imm + (int) delta) & 0xFFF;
                    int rebuilt = (insn & 0x01FF_F07F) | ((newImm & 0x1F) << 7) | (((newImm >>> 5) & 0x7F) << 25);
                    ram.write32(target, rebuilt);
                }
            }
            pos += blockSize;
        }
    }

    private static int readU16LE(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8);
    }

    private static int readU32LE(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8)
            | ((buf[off + 2] & 0xFF) << 16)
            | ((buf[off + 3] & 0xFF) << 24);
    }

    private static long readU64LE(byte[] buf, int off) {
        long lo = readU32LE(buf, off) & 0xFFFF_FFFFL;
        long hi = readU32LE(buf, off + 4) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }
}
