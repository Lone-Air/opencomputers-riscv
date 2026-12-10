package com.ocriscv.cpu;

import java.nio.charset.StandardCharsets;

/**
 * Loads either a 64-bit little-endian RISC-V ELF executable or a flat raw binary into guest RAM.
 */
public final class ElfLoader {

    private static final int ELF_CLASS_64 = 2;
    private static final int ELF_DATA_LSB = 1;
    private static final int EM_RISCV = 243;
    private static final int PT_LOAD = 1;

    private ElfLoader() {}

    /**
     * Checks whether the image begins with the 4-byte ELF magic header.
     */
    public static boolean isElf(byte[] image) {
        return image != null && image.length >= 64
            && image[0] == 0x7F
            && image[1] == 'E'
            && image[2] == 'L'
            && image[3] == 'F';
    }

    /**
     * Heuristically detects plain-text Lua or shell scripts accidentally installed in a RISC-V EEPROM
     * (for example OpenComputers' default Lua BIOS starting with {@code "local init"}).
     */
    public static boolean looksLikePlainTextScript(byte[] image) {
        if (image == null || image.length < 4 || isElf(image)) {
            return false;
        }
        String head = new String(image, 0, Math.min(image.length, 16), StandardCharsets.ISO_8859_1);
        if (head.startsWith("local ") || head.startsWith("--")
            || head.startsWith("function ")
            || head.startsWith("return ")
            || head.startsWith("#!")) {
            return true;
        }
        if (image.length >= 16) {
            int checkLen = Math.min(image.length, 64);
            boolean allText = true;
            for (int i = 0; i < checkLen; i++) {
                int b = image[i] & 0xFF;
                if (!(b == '\n' || b == '\r' || b == '\t' || (b >= 0x20 && b <= 0x7E))) {
                    allText = false;
                    break;
                }
            }
            if (allText) {
                return true;
            }
        }
        return false;
    }

    /**
     * Loads a boot image (ELF64 RISC-V or raw flat binary) into RAM and returns the entry PC.
     *
     * @throws IllegalArgumentException if the image is malformed or does not fit in RAM.
     */
    public static long load(byte[] image, RamMemory ram) {
        if (image == null || image.length == 0) {
            throw new IllegalArgumentException("Boot image is empty");
        }
        if (isElf(image)) {
            return loadElf64(image, ram);
        }
        if (looksLikePlainTextScript(image)) {
            throw new IllegalArgumentException(
                "EEPROM contains Lua/text script, not a RISC-V binary/ELF. "
                    + "Use 'EEPROM (RISC-V BIOS)' or flash a compiled RV64IMAC image.");
        }
        return loadRaw(image, ram);
    }

    private static long loadRaw(byte[] image, RamMemory ram) {
        if ((long) image.length > ram.getSizeBytes()) {
            throw new IllegalArgumentException(
                "Boot image (" + image.length + " bytes) exceeds available RAM (" + ram.getSizeBytes() + " bytes)");
        }
        try {
            ram.writeBytes(ram.getBaseAddress(), image);
        } catch (TrapException e) {
            throw new IllegalArgumentException("Failed to load raw image into RAM: " + e.getMessage(), e);
        }
        return ram.getBaseAddress();
    }

    private static long loadElf64(byte[] elf, RamMemory ram) {
        int eiClass = elf[4] & 0xFF;
        int eiData = elf[5] & 0xFF;
        if (eiClass != ELF_CLASS_64) {
            throw new IllegalArgumentException("Unsupported ELF class (expected ELF64): " + eiClass);
        }
        if (eiData != ELF_DATA_LSB) {
            throw new IllegalArgumentException("Unsupported ELF endianness (expected little-endian): " + eiData);
        }

        int eMachine = readU16(elf, 18);
        if (eMachine != EM_RISCV) {
            throw new IllegalArgumentException("Unsupported ELF machine (expected RISC-V 243): " + eMachine);
        }

        long eEntry = readU64(elf, 24);
        long ePhoff = readU64(elf, 32);
        int ePhentsize = readU16(elf, 54);
        int ePhnum = readU16(elf, 56);

        if (ePhnum == 0 || ePhentsize < 56) {
            throw new IllegalArgumentException("ELF64 has no valid program headers");
        }

        boolean loadedAny = false;
        for (int i = 0; i < ePhnum; i++) {
            long phPosLong = ePhoff + (long) i * ePhentsize;
            if (phPosLong < 0 || phPosLong + 56 > elf.length) {
                throw new IllegalArgumentException("ELF64 program header out of bounds");
            }
            int ph = (int) phPosLong;
            int pType = readU32(elf, ph);
            if (pType != PT_LOAD) {
                continue;
            }
            long pOffset = readU64(elf, ph + 8);
            long pVaddr = readU64(elf, ph + 16);
            long pPaddr = readU64(elf, ph + 24);
            long pFilesz = readU64(elf, ph + 32);
            long pMemsz = readU64(elf, ph + 40);

            if (pMemsz < pFilesz || pFilesz < 0 || pOffset < 0 || pOffset + pFilesz > elf.length) {
                throw new IllegalArgumentException("ELF64 PT_LOAD segment out of file bounds");
            }
            if (pMemsz > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("ELF64 segment exceeds addressable RAM");
            }

            long targetAddr = (pPaddr != 0) ? pPaddr : pVaddr;
            try {
                if (pFilesz > 0) {
                    ram.writeBytes(targetAddr, elf, (int) pOffset, (int) pFilesz);
                }
                if (pMemsz > pFilesz) {
                    ram.zeroBytes(targetAddr + pFilesz, (int) (pMemsz - pFilesz));
                }
            } catch (TrapException e) {
                throw new IllegalArgumentException(
                    String.format(
                        "ELF64 segment at 0x%016x (size %d) does not fit in RAM (base 0x%016x, size %d)",
                        targetAddr,
                        pMemsz,
                        ram.getBaseAddress(),
                        ram.getSizeBytes()),
                    e);
            }
            loadedAny = true;
        }

        if (!loadedAny) {
            throw new IllegalArgumentException("ELF64 contains no PT_LOAD segments");
        }
        return eEntry;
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
