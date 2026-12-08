package com.ocriscv.cpu;

import java.util.Arrays;

/**
 * RISC-V Sv39 Memory Management Unit (MMU) with a 256-entry direct-mapped TLB.
 *
 * <p>
 * Supports Bare (mode 0) and Sv39 (mode 8: 4 KiB pages, 2 MiB megapages, 1 GiB gigapages),
 * privilege &amp; permission checks ({@code U}, {@code R}, {@code W}, {@code X}, {@code A}, {@code D}),
 * and {@code mstatus} {@code MPRV}, {@code SUM}, and {@code MXR} semantics.
 */
public final class Mmu {

    public static final int SATP_MODE_BARE = 0;
    public static final int SATP_MODE_SV39 = 8;

    public static final long PTE_V = 1L << 0;
    public static final long PTE_R = 1L << 1;
    public static final long PTE_W = 1L << 2;
    public static final long PTE_X = 1L << 3;
    public static final long PTE_U = 1L << 4;
    public static final long PTE_G = 1L << 5;
    public static final long PTE_A = 1L << 6;
    public static final long PTE_D = 1L << 7;

    private static final long PTE_RESERVED_MASK = 0xFFC0_0000_0000_0000L;
    private static final long PPN_MASK = 0x0FFF_FFFF_FFFFL;

    private static final int TLB_SIZE = 256;
    private static final int TLB_MASK = TLB_SIZE - 1;

    public enum AccessType {
        FETCH,
        LOAD,
        STORE
    }

    private final boolean[] tlbValid = new boolean[TLB_SIZE];
    private final long[] tlbSatp = new long[TLB_SIZE];
    private final long[] tlbVpn = new long[TLB_SIZE];
    private final long[] tlbPpn = new long[TLB_SIZE];
    private final int[] tlbFlags = new int[TLB_SIZE];

    public void flushTlb() {
        Arrays.fill(tlbValid, false);
    }

    /**
     * Translates a virtual address to a physical address according to {@code satp}, {@code mstatus}, and
     * current privilege mode.
     */
    public long translate(long va, AccessType type, int priv, CsrFile csrs, MemoryBus bus) throws TrapException {
        int effPriv = priv;
        long mstatus = csrs.getMstatus();
        if (priv == CsrFile.PRIV_M && type != AccessType.FETCH && (mstatus & CsrFile.MSTATUS_MPRV) != 0L) {
            effPriv = (int) ((mstatus & CsrFile.MSTATUS_MPP_MASK) >>> CsrFile.MSTATUS_MPP_SHIFT);
        }
        if (effPriv == CsrFile.PRIV_M) {
            return va;
        }

        long satp = csrs.getSatp();
        int mode = (int) ((satp >>> 60) & 0xFL);
        if (mode == SATP_MODE_BARE) {
            return va;
        }
        if (mode != SATP_MODE_SV39) {
            throw pageFault(type, va, "Unsupported satp mode " + mode);
        }

        // Canonical Sv39 virtual address: bits [63:39] must equal bit 38.
        if (((va << 25) >> 25) != va) {
            throw pageFault(type, va, "Non-canonical Sv39 address");
        }

        long vpn = va >>> 12;
        int idx = (int) (vpn & TLB_MASK);
        if (tlbValid[idx] && tlbVpn[idx] == vpn && tlbSatp[idx] == satp) {
            if (checkPermissions(tlbFlags[idx], type, effPriv, mstatus)) {
                return (tlbPpn[idx] << 12) | (va & 0xFFFL);
            }
            // Fall through to full page table walk on permission/D-bit mismatch so PTE upgrades in RAM are seen.
        }

        return walkSv39(va, vpn, idx, satp, type, effPriv, mstatus, bus);
    }

    private long walkSv39(long va, long vpn, int tlbIdx, long satp, AccessType type, int effPriv, long mstatus,
        MemoryBus bus) throws TrapException {
        long tableBase = (satp & PPN_MASK) << 12;

        for (int level = 2; level >= 0; level--) {
            long vpnPart = (va >>> (12 + level * 9)) & 0x1FFL;
            long pteAddr = tableBase + (vpnPart << 3);

            long pte;
            try {
                pte = bus.read64(pteAddr);
            } catch (TrapException accessFault) {
                throw accessFaultFor(type, va);
            }

            if ((pte & PTE_RESERVED_MASK) != 0L) {
                throw pageFault(type, va, "Reserved Sv39 PTE bits set");
            }
            if ((pte & PTE_V) == 0L || ((pte & PTE_R) == 0L && (pte & PTE_W) != 0L)) {
                throw pageFault(type, va, "Invalid Sv39 PTE");
            }

            boolean isLeaf = (pte & (PTE_R | PTE_X)) != 0L;
            if (!isLeaf) {
                if (level == 0) {
                    throw pageFault(type, va, "Non-leaf PTE at level 0");
                }
                if ((pte & (PTE_D | PTE_A | PTE_U)) != 0L) {
                    throw pageFault(type, va, "Non-leaf PTE has D/A/U bits set");
                }
                tableBase = ((pte >>> 10) & PPN_MASK) << 12;
                continue;
            }

            // Leaf PTE found at current level.
            long ppn = (pte >>> 10) & PPN_MASK;
            if (level > 0) {
                long superpageAlignMask = (1L << (level * 9)) - 1L;
                if ((ppn & superpageAlignMask) != 0L) {
                    throw pageFault(type, va, "Misaligned Sv39 superpage PTE");
                }
            }

            int flags = (int) (pte & 0xFFL);
            if (!checkPermissions(flags, type, effPriv, mstatus)) {
                throw pageFault(type, va, "Sv39 permission or A/D fault");
            }

            long resolvedPpn;
            if (level == 0) {
                resolvedPpn = ppn;
            } else if (level == 1) {
                resolvedPpn = (ppn & ~0x1FFL) | (vpn & 0x1FFL);
            } else {
                resolvedPpn = (ppn & ~0x3_FFFFL) | (vpn & 0x3_FFFFL);
            }

            tlbValid[tlbIdx] = true;
            tlbSatp[tlbIdx] = satp;
            tlbVpn[tlbIdx] = vpn;
            tlbPpn[tlbIdx] = resolvedPpn;
            tlbFlags[tlbIdx] = flags;

            return (resolvedPpn << 12) | (va & 0xFFFL);
        }

        throw pageFault(type, va, "Sv39 walk exhausted");
    }

    private static boolean checkPermissions(int flags, AccessType type, int effPriv, long mstatus) {
        boolean isUser = (flags & PTE_U) != 0;
        if (effPriv == CsrFile.PRIV_U) {
            if (!isUser) {
                return false;
            }
        } else {
            // Supervisor mode
            if (isUser) {
                if (type == AccessType.FETCH) {
                    return false;
                }
                if ((mstatus & CsrFile.MSTATUS_SUM) == 0L) {
                    return false;
                }
            }
        }

        if ((flags & PTE_A) == 0) {
            return false;
        }

        switch (type) {
            case FETCH:
                return (flags & PTE_X) != 0;
            case LOAD:
                return (flags & PTE_R) != 0 || ((mstatus & CsrFile.MSTATUS_MXR) != 0L && (flags & PTE_X) != 0);
            case STORE:
                return (flags & PTE_W) != 0 && (flags & PTE_D) != 0;
            default:
                return false;
        }
    }

    private static TrapException pageFault(AccessType type, long va, String reason) {
        long cause;
        switch (type) {
            case FETCH:
                cause = TrapException.CAUSE_INSN_PAGE_FAULT;
                break;
            case LOAD:
                cause = TrapException.CAUSE_LOAD_PAGE_FAULT;
                break;
            case STORE:
            default:
                cause = TrapException.CAUSE_STORE_PAGE_FAULT;
                break;
        }
        return new TrapException(cause, va, String.format("%s at va=0x%016x", reason, va));
    }

    private static TrapException accessFaultFor(AccessType type, long va) {
        long cause;
        switch (type) {
            case FETCH:
                cause = TrapException.CAUSE_INSN_ACCESS_FAULT;
                break;
            case LOAD:
                cause = TrapException.CAUSE_LOAD_ACCESS_FAULT;
                break;
            case STORE:
            default:
                cause = TrapException.CAUSE_STORE_ACCESS_FAULT;
                break;
        }
        return new TrapException(cause, va, String.format("Page table access fault at va=0x%016x", va));
    }
}
