#!/usr/bin/env python3
"""
Minimal deterministic static linker for freestanding RV64IMAC ELF64 object files (.o).
Supports linking one or more clang/gcc `-mcmodel=medany -mno-relax` object files into
a raw flat binary (--bin) and/or an ELF64 executable (--elf) at a chosen base address.
"""

import argparse
import struct
import sys

SHF_ALLOC = 0x2
SHT_SYMTAB = 2
SHT_RELA = 4
SHT_NOBITS = 8

R_RISCV_NONE = 0
R_RISCV_32 = 1
R_RISCV_64 = 2
R_RISCV_BRANCH = 16
R_RISCV_JAL = 17
R_RISCV_CALL = 18
R_RISCV_CALL_PLT = 19
R_RISCV_PCREL_HI20 = 23
R_RISCV_PCREL_LO12_I = 24
R_RISCV_PCREL_LO12_S = 25
R_RISCV_HI20 = 26
R_RISCV_LO12_I = 27
R_RISCV_LO12_S = 28
R_RISCV_ADD8 = 33
R_RISCV_ADD16 = 34
R_RISCV_ADD32 = 35
R_RISCV_ADD64 = 36
R_RISCV_SUB8 = 37
R_RISCV_SUB16 = 38
R_RISCV_SUB32 = 39
R_RISCV_SUB64 = 40
R_RISCV_ALIGN = 43
R_RISCV_RVC_BRANCH = 44
R_RISCV_RVC_JUMP = 45
R_RISCV_RELAX = 51
R_RISCV_SUB6 = 52
R_RISCV_SET6 = 53
R_RISCV_SET8 = 54
R_RISCV_SET16 = 55
R_RISCV_SET32 = 56
R_RISCV_32_PCREL = 57


def align_up(v, align):
    if align <= 1:
        return v
    return (v + align - 1) & ~(align - 1)


def read_cstr(blob, off):
    end = blob.find(b"\x00", off)
    if end < 0:
        end = len(blob)
    return blob[off:end].decode("utf-8", errors="replace")


class ObjFile:
    def __init__(self, path):
        self.path = path
        with open(path, "rb") as f:
            self.data = f.read()

        if self.data[:4] != b"\x7fELF" or self.data[4] != 2 or self.data[5] != 1:
            raise ValueError(f"{path}: expected ELF64 little-endian object")
        e_machine = struct.unpack_from("<H", self.data, 18)[0]
        if e_machine != 243:
            raise ValueError(f"{path}: expected EM_RISCV (243), got {e_machine}")

        e_shoff = struct.unpack_from("<Q", self.data, 40)[0]
        e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", self.data, 58)

        raw_shdrs = []
        for i in range(e_shnum):
            off = e_shoff + i * e_shentsize
            fields = struct.unpack_from("<IIQQQQIIQQ", self.data, off)
            raw_shdrs.append(fields)

        shstr_off = raw_shdrs[e_shstrndx][4]
        shstr_size = raw_shdrs[e_shstrndx][5]
        shstr = self.data[shstr_off : shstr_off + shstr_size]

        self.sections = []
        for idx, fields in enumerate(raw_shdrs):
            sh_name, sh_type, sh_flags, sh_addr, sh_offset, sh_size, sh_link, sh_info, sh_addralign, sh_entsize = fields
            name = read_cstr(shstr, sh_name)
            content = b"" if sh_type == SHT_NOBITS else self.data[sh_offset : sh_offset + sh_size]
            self.sections.append(
                {
                    "idx": idx,
                    "name": name,
                    "type": sh_type,
                    "flags": sh_flags,
                    "size": sh_size,
                    "link": sh_link,
                    "info": sh_info,
                    "align": max(1, sh_addralign),
                    "entsize": sh_entsize,
                    "content": bytearray(content),
                    "vaddr": 0,
                }
            )

        self.symbols = []
        for sec in self.sections:
            if sec["type"] == SHT_SYMTAB:
                strtab = self.sections[sec["link"]]["content"]
                count = sec["size"] // 24
                for i in range(count):
                    st_name, st_info, st_other, st_shndx, st_value, st_size = struct.unpack_from(
                        "<IBBHQQ", sec["content"], i * 24
                    )
                    self.symbols.append(
                        {
                            "name": read_cstr(strtab, st_name),
                            "bind": st_info >> 4,
                            "type": st_info & 0xF,
                            "shndx": st_shndx,
                            "value": st_value,
                            "size": st_size,
                        }
                    )
                break

        self.relas = []
        for sec in self.sections:
            if sec["type"] == SHT_RELA:
                target_sec_idx = sec["info"]
                count = sec["size"] // 24
                for i in range(count):
                    r_offset, r_info, r_addend = struct.unpack_from("<QQq", sec["content"], i * 24)
                    self.relas.append(
                        {
                            "target_sec": target_sec_idx,
                            "offset": r_offset,
                            "sym": r_info >> 32,
                            "type": r_info & 0xFFFFFFFF,
                            "addend": r_addend,
                        }
                    )


def section_order_key(sec_name):
    if sec_name == ".text.start":
        return (0, sec_name)
    if sec_name.startswith(".text"):
        return (1, sec_name)
    if sec_name.startswith(".rodata"):
        return (2, sec_name)
    if sec_name.startswith(".data") or sec_name.startswith(".sdata"):
        return (3, sec_name)
    if sec_name.startswith(".bss") or sec_name.startswith(".sbss"):
        return (4, sec_name)
    return (5, sec_name)


def patch_u_type(buf, off, hi20):
    insn = struct.unpack_from("<I", buf, off)[0]
    insn = (insn & 0xFFF) | (hi20 & 0xFFFFF000)
    struct.pack_into("<I", buf, off, insn)


def patch_i_type(buf, off, lo12):
    insn = struct.unpack_from("<I", buf, off)[0]
    insn = (insn & 0x000FFFFF) | ((lo12 & 0xFFF) << 20)
    struct.pack_into("<I", buf, off, insn)


def patch_s_type(buf, off, lo12):
    insn = struct.unpack_from("<I", buf, off)[0]
    imm11_5 = (lo12 >> 5) & 0x7F
    imm4_0 = lo12 & 0x1F
    insn = (insn & 0x01FFF07F) | (imm11_5 << 25) | (imm4_0 << 7)
    struct.pack_into("<I", buf, off, insn)


def patch_b_type(buf, off, delta):
    if delta < -4096 or delta > 4094 or (delta & 1):
        raise ValueError(f"R_RISCV_BRANCH out of range: {delta}")
    insn = struct.unpack_from("<I", buf, off)[0]
    b12 = (delta >> 12) & 1
    b10_5 = (delta >> 5) & 0x3F
    b4_1 = (delta >> 1) & 0xF
    b11 = (delta >> 11) & 1
    insn = (insn & 0x01FFF07F) | (b12 << 31) | (b10_5 << 25) | (b4_1 << 8) | (b11 << 7)
    struct.pack_into("<I", buf, off, insn)


def patch_j_type(buf, off, delta):
    if delta < -(1 << 20) or delta > (1 << 20) - 2 or (delta & 1):
        raise ValueError(f"R_RISCV_JAL out of range: {delta}")
    insn = struct.unpack_from("<I", buf, off)[0]
    b20 = (delta >> 20) & 1
    b10_1 = (delta >> 1) & 0x3FF
    b11 = (delta >> 11) & 1
    b19_12 = (delta >> 12) & 0xFF
    insn = (insn & 0xFFF) | (b20 << 31) | (b10_1 << 21) | (b11 << 20) | (b19_12 << 12)
    struct.pack_into("<I", buf, off, insn)


def patch_rvc_branch(buf, off, delta):
    if delta < -256 or delta > 254 or (delta & 1):
        raise ValueError(f"R_RISCV_RVC_BRANCH out of range: {delta}")
    insn = struct.unpack_from("<H", buf, off)[0]
    b8 = (delta >> 8) & 1
    b4_3 = (delta >> 3) & 3
    b7_6 = (delta >> 6) & 3
    b2_1 = (delta >> 1) & 3
    b5 = (delta >> 5) & 1
    insn = (insn & 0xE383) | (b8 << 12) | (b4_3 << 10) | (b7_6 << 5) | (b2_1 << 3) | (b5 << 2)
    struct.pack_into("<H", buf, off, insn)


def patch_rvc_jump(buf, off, delta):
    if delta < -2048 or delta > 2046 or (delta & 1):
        raise ValueError(f"R_RISCV_RVC_JUMP out of range: {delta}")
    insn = struct.unpack_from("<H", buf, off)[0]
    b11 = (delta >> 11) & 1
    b4 = (delta >> 4) & 1
    b9_8 = (delta >> 8) & 3
    b10 = (delta >> 10) & 1
    b6 = (delta >> 6) & 1
    b7 = (delta >> 7) & 1
    b3_1 = (delta >> 1) & 7
    b5 = (delta >> 5) & 1
    imm = (b11 << 12) | (b4 << 11) | (b9_8 << 9) | (b10 << 8) | (b6 << 7) | (b7 << 6) | (b3_1 << 3) | (b5 << 2)
    insn = (insn & 0xE003) | imm
    struct.pack_into("<H", buf, off, insn)


def build_elf64(base_addr, entry_addr, file_image, mem_size):
    ehdr_size = 64
    phdr_size = 56
    data_off = align_up(ehdr_size + phdr_size, 16)
    e_ident = b"\x7fELF" + bytes([2, 1, 1, 0]) + bytes(8)
    ehdr = e_ident + struct.pack(
        "<HHIQQQIHHHHHH",
        2,  # ET_EXEC
        243,  # EM_RISCV
        1,  # EV_CURRENT
        entry_addr,
        ehdr_size,  # e_phoff
        0,  # e_shoff
        1,  # EF_RISCV_RVC
        ehdr_size,
        phdr_size,
        1,  # e_phnum
        0,
        0,
        0,
    )
    phdr = struct.pack(
        "<IIQQQQQQ",
        1,  # PT_LOAD
        7,  # PF_R | PF_W | PF_X
        data_off,
        base_addr,
        base_addr,
        len(file_image),
        mem_size,
        16,
    )
    pad = bytes(data_off - len(ehdr) - len(phdr))
    return ehdr + phdr + pad + file_image


def link(obj_paths, base_addr, entry_name, out_bin, out_elf):
    objs = [ObjFile(p) for p in obj_paths]

    alloc_sections = []
    for oi, obj in enumerate(objs):
        for sec in obj.sections:
            if (sec["flags"] & SHF_ALLOC) and sec["size"] > 0:
                alloc_sections.append((oi, sec))

    alloc_sections.sort(key=lambda item: (section_order_key(item[1]["name"]), item[0], item[1]["idx"]))

    # Split progbits (file-backed) and nobits (.bss) so file_image stays compact
    prog_secs = [it for it in alloc_sections if it[1]["type"] != SHT_NOBITS]
    bss_secs = [it for it in alloc_sections if it[1]["type"] == SHT_NOBITS]

    cursor = base_addr
    for _, sec in prog_secs:
        cursor = align_up(cursor, sec["align"])
        sec["vaddr"] = cursor
        cursor += sec["size"]
    file_end = cursor

    for _, sec in bss_secs:
        cursor = align_up(cursor, sec["align"])
        sec["vaddr"] = cursor
        cursor += sec["size"]
    mem_end = cursor

    # Global symbol table
    global_syms = {}
    for obj in objs:
        for sym in obj.symbols:
            if sym["bind"] in (1, 2) and sym["shndx"] != 0 and sym["shndx"] < len(obj.sections):
                addr = obj.sections[sym["shndx"]]["vaddr"] + sym["value"]
                global_syms[sym["name"]] = addr

    if entry_name not in global_syms:
        raise ValueError(f"Entry symbol '{entry_name}' not found")
    entry_addr = global_syms[entry_name]

    def resolve_sym(obj, sym_idx):
        sym = obj.symbols[sym_idx]
        if sym["shndx"] == 0:
            if sym["name"] in global_syms:
                return global_syms[sym["name"]]
            raise ValueError(f"Undefined symbol '{sym['name']}' in {obj.path}")
        if sym["shndx"] == 0xFFF1:  # SHN_ABS
            return sym["value"]
        return obj.sections[sym["shndx"]]["vaddr"] + sym["value"]

    # Assemble flat file image
    image = bytearray(file_end - base_addr)
    for _, sec in prog_secs:
        rel = sec["vaddr"] - base_addr
        image[rel : rel + sec["size"]] = sec["content"]

    # Pass 1: PCREL_HI20
    pcrel_hi_map = {}
    for obj in objs:
        for r in obj.relas:
            tsec = obj.sections[r["target_sec"]]
            if not (tsec["flags"] & SHF_ALLOC) or tsec["type"] == SHT_NOBITS:
                continue
            if r["type"] == R_RISCV_PCREL_HI20:
                p = tsec["vaddr"] + r["offset"]
                s = resolve_sym(obj, r["sym"])
                delta = (s + r["addend"]) - p
                hi = (delta + 0x800) & ~0xFFF
                patch_u_type(image, p - base_addr, hi)
                pcrel_hi_map[p] = delta

    # Pass 2: all other relocations
    for obj in objs:
        for r in obj.relas:
            tsec = obj.sections[r["target_sec"]]
            if not (tsec["flags"] & SHF_ALLOC) or tsec["type"] == SHT_NOBITS:
                continue
            rt = r["type"]
            if rt in (R_RISCV_NONE, R_RISCV_RELAX, R_RISCV_ALIGN, R_RISCV_PCREL_HI20):
                continue
            p = tsec["vaddr"] + r["offset"]
            off = p - base_addr
            s = resolve_sym(obj, r["sym"])
            a = r["addend"]

            if rt in (R_RISCV_CALL, R_RISCV_CALL_PLT):
                delta = (s + a) - p
                hi = (delta + 0x800) & ~0xFFF
                lo = delta - hi
                patch_u_type(image, off, hi)
                patch_i_type(image, off + 4, lo)
            elif rt == R_RISCV_PCREL_LO12_I:
                delta = pcrel_hi_map[s]
                hi = (delta + 0x800) & ~0xFFF
                lo = delta - hi
                patch_i_type(image, off, lo)
            elif rt == R_RISCV_PCREL_LO12_S:
                delta = pcrel_hi_map[s]
                hi = (delta + 0x800) & ~0xFFF
                lo = delta - hi
                patch_s_type(image, off, lo)
            elif rt == R_RISCV_HI20:
                val = s + a
                hi = (val + 0x800) & ~0xFFF
                patch_u_type(image, off, hi)
            elif rt == R_RISCV_LO12_I:
                val = s + a
                hi = (val + 0x800) & ~0xFFF
                patch_i_type(image, off, val - hi)
            elif rt == R_RISCV_LO12_S:
                val = s + a
                hi = (val + 0x800) & ~0xFFF
                patch_s_type(image, off, val - hi)
            elif rt == R_RISCV_BRANCH:
                patch_b_type(image, off, (s + a) - p)
            elif rt == R_RISCV_JAL:
                patch_j_type(image, off, (s + a) - p)
            elif rt == R_RISCV_RVC_BRANCH:
                patch_rvc_branch(image, off, (s + a) - p)
            elif rt == R_RISCV_RVC_JUMP:
                patch_rvc_jump(image, off, (s + a) - p)
            elif rt == R_RISCV_32:
                struct.pack_into("<I", image, off, (s + a) & 0xFFFFFFFF)
            elif rt == R_RISCV_64:
                struct.pack_into("<Q", image, off, (s + a) & 0xFFFFFFFFFFFFFFFF)
            elif rt == R_RISCV_32_PCREL:
                struct.pack_into("<I", image, off, ((s + a) - p) & 0xFFFFFFFF)
            elif rt == R_RISCV_ADD8:
                image[off] = (image[off] + s + a) & 0xFF
            elif rt == R_RISCV_SUB8:
                image[off] = (image[off] - s - a) & 0xFF
            elif rt == R_RISCV_ADD16:
                v = struct.unpack_from("<H", image, off)[0]
                struct.pack_into("<H", image, off, (v + s + a) & 0xFFFF)
            elif rt == R_RISCV_SUB16:
                v = struct.unpack_from("<H", image, off)[0]
                struct.pack_into("<H", image, off, (v - s - a) & 0xFFFF)
            elif rt == R_RISCV_ADD32:
                v = struct.unpack_from("<I", image, off)[0]
                struct.pack_into("<I", image, off, (v + s + a) & 0xFFFFFFFF)
            elif rt == R_RISCV_SUB32:
                v = struct.unpack_from("<I", image, off)[0]
                struct.pack_into("<I", image, off, (v - s - a) & 0xFFFFFFFF)
            elif rt == R_RISCV_ADD64:
                v = struct.unpack_from("<Q", image, off)[0]
                struct.pack_into("<Q", image, off, (v + s + a) & 0xFFFFFFFFFFFFFFFF)
            elif rt == R_RISCV_SUB64:
                v = struct.unpack_from("<Q", image, off)[0]
                struct.pack_into("<Q", image, off, (v - s - a) & 0xFFFFFFFFFFFFFFFF)
            elif rt == R_RISCV_SET6:
                image[off] = (image[off] & 0xC0) | ((s + a) & 0x3F)
            elif rt == R_RISCV_SUB6:
                image[off] = (image[off] & 0xC0) | (((image[off] & 0x3F) - s - a) & 0x3F)
            elif rt == R_RISCV_SET8:
                image[off] = (s + a) & 0xFF
            elif rt == R_RISCV_SET16:
                struct.pack_into("<H", image, off, (s + a) & 0xFFFF)
            elif rt == R_RISCV_SET32:
                struct.pack_into("<I", image, off, (s + a) & 0xFFFFFFFF)
            else:
                raise ValueError(f"Unsupported RISC-V relocation type {rt} at 0x{p:x}")

    if out_bin:
        # For raw binaries, include zero-initialized BSS so static arrays are zeroed even without ELF loader.
        full_bin = bytes(image) + bytes(mem_end - file_end)
        with open(out_bin, "wb") as f:
            f.write(full_bin)
        print(f"Wrote raw binary {out_bin}: {len(full_bin)} bytes (code+data={len(image)}, bss={mem_end - file_end}, entry=0x{entry_addr:x})")

    if out_elf:
        elf_bytes = build_elf64(base_addr, entry_addr, bytes(image), mem_end - base_addr)
        with open(out_elf, "wb") as f:
            f.write(elf_bytes)
        print(f"Wrote ELF64 {out_elf}: {len(elf_bytes)} bytes (entry=0x{entry_addr:x})")


def main():
    ap = argparse.ArgumentParser(description="Static linker for freestanding RV64IMAC objects")
    ap.add_argument("objects", nargs="+")
    ap.add_argument("--base", default="0x80000000")
    ap.add_argument("--entry", default="_start")
    ap.add_argument("--bin", default=None)
    ap.add_argument("--elf", default=None)
    args = ap.parse_args()
    link(args.objects, int(args.base, 0), args.entry, args.bin, args.elf)


if __name__ == "__main__":
    main()
