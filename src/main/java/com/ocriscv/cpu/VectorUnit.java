package com.ocriscv.cpu;

import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;

/**
 * RISC-V Vector Extension 1.0 ({@code V}, {@code VLEN = 128}, {@code ELEN = 64}, {@code VLENB = 16})
 * execution unit supporting configuration ({@code vsetvli}/{@code vsetivli}/{@code vsetvl}),
 * unit-stride, fault-only-first, strided, indexed, mask, and whole-register vector loads/stores,
 * integer/mask/permutation/reduction arithmetic, and exact {@code mstatus.VS} + {@code vstart}
 * trap/restart semantics.
 */
public final class VectorUnit {

    public static final int VLEN = 128;
    public static final int VLENB = VLEN / 8; // 16 bytes per vector register
    public static final int ELEN = 64;
    public static final int VREG_COUNT = 32;
    public static final int LONGS_PER_VREG = VLENB / 8; // 2 little-endian longs per register
    public static final int VREG_LONGS = VREG_COUNT * LONGS_PER_VREG; // 64 longs total (512 bytes)

    private final long[] vregs = new long[VREG_LONGS];

    public void reset() {
        Arrays.fill(vregs, 0L);
    }

    public long getRawLong(int index) {
        return vregs[index & (VREG_LONGS - 1)];
    }

    public void setRawLong(int index, long value) {
        vregs[index & (VREG_LONGS - 1)] = value;
    }

    public void save(NBTTagCompound nbt) {
        for (int i = 0; i < VREG_LONGS; i++) {
            if (vregs[i] != 0L) {
                nbt.setLong("v" + i, vregs[i]);
            }
        }
    }

    public void load(NBTTagCompound nbt) {
        Arrays.fill(vregs, 0L);
        for (int i = 0; i < VREG_LONGS; i++) {
            String key = "v" + i;
            if (nbt.hasKey(key)) {
                vregs[i] = nbt.getLong(key);
            }
        }
    }

    private int readByte(int baseReg, int byteOffset) {
        int reg = baseReg + (byteOffset >>> 4);
        int off = byteOffset & 15;
        long w = vregs[(reg << 1) + (off >>> 3)];
        return (int) ((w >>> ((off & 7) << 3)) & 0xFFL);
    }

    private void writeByte(int baseReg, int byteOffset, int val) {
        int reg = baseReg + (byteOffset >>> 4);
        int off = byteOffset & 15;
        int idx = (reg << 1) + (off >>> 3);
        int shift = (off & 7) << 3;
        vregs[idx] = (vregs[idx] & ~(0xFFL << shift)) | ((val & 0xFFL) << shift);
    }

    private long getElemUnsigned(int baseReg, int elemIdx, int sewBytes) {
        int byteOff = elemIdx * sewBytes;
        int reg = baseReg + (byteOff >>> 4);
        int off = byteOff & 15;
        long w = vregs[(reg << 1) + (off >>> 3)];
        int shift = (off & 7) << 3;
        switch (sewBytes) {
            case 1:
                return (w >>> shift) & 0xFFL;
            case 2:
                return (w >>> shift) & 0xFFFFL;
            case 4:
                return (w >>> shift) & 0xFFFF_FFFFL;
            default:
                return w;
        }
    }

    private long getElemSigned(int baseReg, int elemIdx, int sewBytes) {
        long u = getElemUnsigned(baseReg, elemIdx, sewBytes);
        switch (sewBytes) {
            case 1:
                return (long) (byte) u;
            case 2:
                return (long) (short) u;
            case 4:
                return (long) (int) u;
            default:
                return u;
        }
    }

    private void setElem(int baseReg, int elemIdx, int sewBytes, long val) {
        int byteOff = elemIdx * sewBytes;
        int reg = baseReg + (byteOff >>> 4);
        int off = byteOff & 15;
        int idx = (reg << 1) + (off >>> 3);
        int shift = (off & 7) << 3;
        switch (sewBytes) {
            case 1:
                vregs[idx] = (vregs[idx] & ~(0xFFL << shift)) | ((val & 0xFFL) << shift);
                break;
            case 2:
                vregs[idx] = (vregs[idx] & ~(0xFFFFL << shift)) | ((val & 0xFFFFL) << shift);
                break;
            case 4:
                vregs[idx] = (vregs[idx] & ~(0xFFFF_FFFFL << shift)) | ((val & 0xFFFF_FFFFL) << shift);
                break;
            default:
                vregs[idx] = val;
                break;
        }
    }

    private static void setBufElem(long[] buf, int elemIdx, int sewBytes, long val) {
        int byteOff = elemIdx * sewBytes;
        int idx = byteOff >>> 3;
        int shift = (byteOff & 7) << 3;
        switch (sewBytes) {
            case 1:
                buf[idx] = (buf[idx] & ~(0xFFL << shift)) | ((val & 0xFFL) << shift);
                break;
            case 2:
                buf[idx] = (buf[idx] & ~(0xFFFFL << shift)) | ((val & 0xFFFFL) << shift);
                break;
            case 4:
                buf[idx] = (buf[idx] & ~(0xFFFF_FFFFL << shift)) | ((val & 0xFFFF_FFFFL) << shift);
                break;
            default:
                buf[idx] = val;
                break;
        }
    }

    private boolean getMaskBit(int maskReg, int elemIdx) {
        long w = vregs[(maskReg << 1) + (elemIdx >>> 6)];
        return ((w >>> (elemIdx & 63)) & 1L) != 0L;
    }

    private static void setMaskBit(long[] maskBuf, int elemIdx, boolean bit) {
        int wi = elemIdx >>> 6;
        long m = 1L << (elemIdx & 63);
        if (bit) {
            maskBuf[wi] |= m;
        } else {
            maskBuf[wi] &= ~m;
        }
    }

    private static long signExtend(long val, int sewBytes) {
        switch (sewBytes) {
            case 1:
                return (long) (byte) val;
            case 2:
                return (long) (short) val;
            case 4:
                return (long) (int) val;
            default:
                return val;
        }
    }

    private static long maskToSew(long val, int sewBytes) {
        switch (sewBytes) {
            case 1:
                return val & 0xFFL;
            case 2:
                return val & 0xFFFFL;
            case 4:
                return val & 0xFFFF_FFFFL;
            default:
                return val;
        }
    }

    private static boolean decodeVtype(long vtype, int[] outParams) {
        if ((vtype & ~0xFFL) != 0L) {
            return false;
        }
        int vlmul = (int) (vtype & 0x7L);
        int vsew = (int) ((vtype >>> 3) & 0x7L);
        if (vlmul == 4 || vsew > 3) {
            return false;
        }
        int lmulSigned = ((vlmul & 4) != 0) ? (vlmul - 8) : vlmul; // -3..+3
        if (lmulSigned < vsew - 3) {
            return false;
        }
        int vlmax = 1 << (4 + lmulSigned - vsew);
        int nreg = (lmulSigned > 0) ? (1 << lmulSigned) : 1;
        outParams[0] = vsew; // 0..3 -> sewBytes = 1<<vsew
        outParams[1] = lmulSigned; // -3..+3
        outParams[2] = vlmax; // 2..128
        outParams[3] = nreg; // 1, 2, 4, 8
        return true;
    }

    private static int widthToEewShift(int width) {
        switch (width) {
            case 0:
                return 0; // EEW = 8
            case 5:
                return 1; // EEW = 16
            case 6:
                return 2; // EEW = 32
            case 7:
                return 3; // EEW = 64
            default:
                return -1;
        }
    }

    private static boolean isAlignedGroup(int reg, int nreg) {
        return (reg & (nreg - 1)) == 0 && (reg + nreg) <= VREG_COUNT;
    }

    private static boolean rangesOverlap(int aStart, int aLen, int bStart, int bLen) {
        return aStart < (bStart + bLen) && bStart < (aStart + aLen);
    }

    private static TrapException illegal(int insn, long pc) {
        return new TrapException(
            TrapException.CAUSE_ILLEGAL_INSN,
            insn & 0xFFFF_FFFFL,
            String.format("Illegal vector instruction 0x%08x at pc=0x%016x", insn, pc));
    }

    private void requireVectorEnabled(CsrFile csrs, int insn, long pc) throws TrapException {
        if (!csrs.isVectorEnabled()) {
            throw illegal(insn, pc);
        }
    }

    // =========================================================================
    // Vector Load (opcode 0x07, width in {0, 5, 6, 7}) & Store (opcode 0x27)
    // =========================================================================

    public void executeVectorLoad(int insn, RiscVCpu cpu, CsrFile csrs, long pc) throws TrapException {
        requireVectorEnabled(csrs, insn, pc);
        int width = (insn >>> 12) & 0x7;
        int eewShift = widthToEewShift(width);
        int mew = (insn >>> 28) & 0x1;
        if (eewShift < 0 || mew != 0) {
            throw illegal(insn, pc);
        }
        int vd = (insn >>> 7) & 0x1F;
        int rs1 = (insn >>> 15) & 0x1F;
        int rs2 = (insn >>> 20) & 0x1F;
        boolean vm = ((insn >>> 25) & 0x1) != 0;
        int mop = (insn >>> 26) & 0x3;
        int nf = (insn >>> 29) & 0x7;
        int eewBytes = 1 << eewShift;
        long baseAddr = cpu.getReg(rs1);

        // Whole-register load (vl1r/vl2r/vl4r/vl8r): mop==0, lumop==0x08, vm==1 (ignores vill/vl!)
        if (mop == 0 && rs2 == 0x08) {
            int nreg = nf + 1;
            if (!vm || (nreg != 1 && nreg != 2 && nreg != 4 && nreg != 8) || !isAlignedGroup(vd, nreg)) {
                throw illegal(insn, pc);
            }
            int totalElems = (nreg * VLENB) / eewBytes;
            int vstart = (int) csrs.getVstart();
            for (int i = vstart; i < totalElems; i++) {
                long addr = baseAddr + (long) i * (long) eewBytes;
                long val;
                try {
                    val = readMemElem(cpu, addr, eewBytes);
                } catch (TrapException trap) {
                    csrs.setVstartRaw(i);
                    if (i > vstart) {
                        csrs.markVectorDirty();
                    }
                    throw trap;
                }
                setElem(vd, i, eewBytes, val);
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // All remaining vector loads require valid vtype (vill == 0).
        int[] vp = new int[4];
        if (!decodeVtype(csrs.getVtype(), vp)) {
            throw illegal(insn, pc);
        }
        int sewShift = vp[0];
        int lmulSigned = vp[1];
        int vlmax = vp[2];
        int sewBytes = 1 << sewShift;
        long rawVl = csrs.getVl();
        int vl = (rawVl < 0L || rawVl > (long) vlmax) ? vlmax : (int) rawVl;
        int vstart = (int) csrs.getVstart();

        // Mask load (vlm.v): mop==0, lumop==0x0B, vm==1, nf==0, width==0
        if (mop == 0 && rs2 == 0x0B) {
            if (!vm || nf != 0 || width != 0) {
                throw illegal(insn, pc);
            }
            int evl = (vl + 7) >>> 3;
            for (int i = vstart; i < evl; i++) {
                int b;
                try {
                    b = cpu.memRead8(baseAddr + (long) i) & 0xFF;
                } catch (TrapException trap) {
                    csrs.setVstartRaw(i);
                    if (i > vstart) {
                        csrs.markVectorDirty();
                    }
                    throw trap;
                }
                writeByte(vd, i, b);
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        if (mop == 0 || mop == 2) {
            boolean isFf = false;
            if (mop == 0) {
                if (rs2 == 0x10) {
                    isFf = true;
                } else if (rs2 != 0x00) {
                    throw illegal(insn, pc);
                }
            }
            int emulShift = lmulSigned + eewShift - sewShift;
            if (emulShift < -3 || emulShift > 3) {
                throw illegal(insn, pc);
            }
            int nregField = (emulShift > 0) ? (1 << emulShift) : 1;
            int nfields = nf + 1;
            if (nfields * nregField > 8 || !isAlignedGroup(vd, nregField) || (vd + nfields * nregField) > VREG_COUNT) {
                throw illegal(insn, pc);
            }
            if (!vm && vd == 0) {
                throw illegal(insn, pc);
            }
            long stride = (mop == 2) ? cpu.getReg(rs2) : ((long) nfields * (long) eewBytes);
            for (int i = vstart; i < vl; i++) {
                if (!vm && !getMaskBit(0, i)) {
                    continue;
                }
                long elemBase = baseAddr + (long) i * stride;
                for (int f = 0; f < nfields; f++) {
                    long val;
                    try {
                        val = readMemElem(cpu, elemBase + (long) f * (long) eewBytes, eewBytes);
                    } catch (TrapException trap) {
                        if (isFf && i > 0) {
                            csrs.setVl(i);
                            csrs.setVstartRaw(0L);
                            csrs.markVectorDirty();
                            return;
                        }
                        csrs.setVstartRaw(i);
                        if (i > vstart) {
                            csrs.markVectorDirty();
                        }
                        throw trap;
                    }
                    setElem(vd + f * nregField, i, eewBytes, val);
                }
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // Indexed loads (mop == 1 unordered, mop == 3 ordered): index EEW = eewBytes, data EEW = sewBytes
        int idxEmulShift = lmulSigned + eewShift - sewShift;
        if (idxEmulShift < -3 || idxEmulShift > 3) {
            throw illegal(insn, pc);
        }
        int dataNreg = vp[3];
        int idxNreg = (idxEmulShift > 0) ? (1 << idxEmulShift) : 1;
        int nfields = nf + 1;
        if (nfields * dataNreg > 8 || !isAlignedGroup(vd, dataNreg) || (vd + nfields * dataNreg) > VREG_COUNT
            || !isAlignedGroup(rs2, idxNreg)) {
            throw illegal(insn, pc);
        }
        if (!vm && vd == 0) {
            throw illegal(insn, pc);
        }
        // Snapshot indices first so overlapping vd/vs2 never corrupts remaining index reads.
        long[] indices = new long[vl];
        for (int i = vstart; i < vl; i++) {
            indices[i] = getElemUnsigned(rs2, i, eewBytes);
        }
        for (int i = vstart; i < vl; i++) {
            if (!vm && !getMaskBit(0, i)) {
                continue;
            }
            long elemBase = baseAddr + indices[i];
            for (int f = 0; f < nfields; f++) {
                long val;
                try {
                    val = readMemElem(cpu, elemBase + (long) f * (long) sewBytes, sewBytes);
                } catch (TrapException trap) {
                    csrs.setVstartRaw(i);
                    if (i > vstart) {
                        csrs.markVectorDirty();
                    }
                    throw trap;
                }
                setElem(vd + f * dataNreg, i, sewBytes, val);
            }
        }
        csrs.setVstartRaw(0L);
        csrs.markVectorDirty();
    }

    public void executeVectorStore(int insn, RiscVCpu cpu, CsrFile csrs, long pc) throws TrapException {
        requireVectorEnabled(csrs, insn, pc);
        int width = (insn >>> 12) & 0x7;
        int eewShift = widthToEewShift(width);
        int mew = (insn >>> 28) & 0x1;
        if (eewShift < 0 || mew != 0) {
            throw illegal(insn, pc);
        }
        int vs3 = (insn >>> 7) & 0x1F;
        int rs1 = (insn >>> 15) & 0x1F;
        int rs2 = (insn >>> 20) & 0x1F;
        boolean vm = ((insn >>> 25) & 0x1) != 0;
        int mop = (insn >>> 26) & 0x3;
        int nf = (insn >>> 29) & 0x7;
        int eewBytes = 1 << eewShift;
        long baseAddr = cpu.getReg(rs1);

        // Whole-register store (vs1r/vs2r/vs4r/vs8r): mop==0, sumop==0x08, vm==1, width==0 (ignores vill/vl!)
        if (mop == 0 && rs2 == 0x08) {
            int nreg = nf + 1;
            if (!vm || width != 0 || (nreg != 1 && nreg != 2 && nreg != 4 && nreg != 8)
                || !isAlignedGroup(vs3, nreg)) {
                throw illegal(insn, pc);
            }
            int totalBytes = nreg * VLENB;
            int vstart = (int) csrs.getVstart();
            for (int i = vstart; i < totalBytes; i++) {
                try {
                    cpu.memWrite8(baseAddr + (long) i, readByte(vs3, i));
                } catch (TrapException trap) {
                    csrs.setVstartRaw(i);
                    throw trap;
                }
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        int[] vp = new int[4];
        if (!decodeVtype(csrs.getVtype(), vp)) {
            throw illegal(insn, pc);
        }
        int sewShift = vp[0];
        int lmulSigned = vp[1];
        int vlmax = vp[2];
        int sewBytes = 1 << sewShift;
        long rawVl = csrs.getVl();
        int vl = (rawVl < 0L || rawVl > (long) vlmax) ? vlmax : (int) rawVl;
        int vstart = (int) csrs.getVstart();

        // Mask store (vsm.v): mop==0, sumop==0x0B, vm==1, nf==0, width==0
        if (mop == 0 && rs2 == 0x0B) {
            if (!vm || nf != 0 || width != 0) {
                throw illegal(insn, pc);
            }
            int evl = (vl + 7) >>> 3;
            for (int i = vstart; i < evl; i++) {
                try {
                    cpu.memWrite8(baseAddr + (long) i, readByte(vs3, i));
                } catch (TrapException trap) {
                    csrs.setVstartRaw(i);
                    throw trap;
                }
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        if (mop == 0 || mop == 2) {
            if (mop == 0 && rs2 != 0x00) {
                throw illegal(insn, pc);
            }
            int emulShift = lmulSigned + eewShift - sewShift;
            if (emulShift < -3 || emulShift > 3) {
                throw illegal(insn, pc);
            }
            int nregField = (emulShift > 0) ? (1 << emulShift) : 1;
            int nfields = nf + 1;
            if (nfields * nregField > 8 || !isAlignedGroup(vs3, nregField)
                || (vs3 + nfields * nregField) > VREG_COUNT) {
                throw illegal(insn, pc);
            }
            long stride = (mop == 2) ? cpu.getReg(rs2) : ((long) nfields * (long) eewBytes);
            for (int i = vstart; i < vl; i++) {
                if (!vm && !getMaskBit(0, i)) {
                    continue;
                }
                long elemBase = baseAddr + (long) i * stride;
                for (int f = 0; f < nfields; f++) {
                    long val = getElemUnsigned(vs3 + f * nregField, i, eewBytes);
                    try {
                        writeMemElem(cpu, elemBase + (long) f * (long) eewBytes, eewBytes, val);
                    } catch (TrapException trap) {
                        csrs.setVstartRaw(i);
                        throw trap;
                    }
                }
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // Indexed stores (mop == 1 unordered, mop == 3 ordered)
        int idxEmulShift = lmulSigned + eewShift - sewShift;
        if (idxEmulShift < -3 || idxEmulShift > 3) {
            throw illegal(insn, pc);
        }
        int dataNreg = vp[3];
        int idxNreg = (idxEmulShift > 0) ? (1 << idxEmulShift) : 1;
        int nfields = nf + 1;
        if (nfields * dataNreg > 8 || !isAlignedGroup(vs3, dataNreg) || (vs3 + nfields * dataNreg) > VREG_COUNT
            || !isAlignedGroup(rs2, idxNreg)) {
            throw illegal(insn, pc);
        }
        for (int i = vstart; i < vl; i++) {
            if (!vm && !getMaskBit(0, i)) {
                continue;
            }
            long elemBase = baseAddr + getElemUnsigned(rs2, i, eewBytes);
            for (int f = 0; f < nfields; f++) {
                long val = getElemUnsigned(vs3 + f * dataNreg, i, sewBytes);
                try {
                    writeMemElem(cpu, elemBase + (long) f * (long) sewBytes, sewBytes, val);
                } catch (TrapException trap) {
                    csrs.setVstartRaw(i);
                    throw trap;
                }
            }
        }
        csrs.setVstartRaw(0L);
        csrs.markVectorDirty();
    }

    private static long readMemElem(RiscVCpu cpu, long addr, int bytes) throws TrapException {
        switch (bytes) {
            case 1:
                return cpu.memRead8(addr) & 0xFFL;
            case 2:
                return cpu.memRead16(addr) & 0xFFFFL;
            case 4:
                return cpu.memRead32(addr) & 0xFFFF_FFFFL;
            default:
                return cpu.memRead64(addr);
        }
    }

    private static void writeMemElem(RiscVCpu cpu, long addr, int bytes, long val) throws TrapException {
        switch (bytes) {
            case 1:
                cpu.memWrite8(addr, (int) val);
                break;
            case 2:
                cpu.memWrite16(addr, (int) val);
                break;
            case 4:
                cpu.memWrite32(addr, (int) val);
                break;
            default:
                cpu.memWrite64(addr, val);
                break;
        }
    }

    // =========================================================================
    // OP-V (opcode 0x57)
    // =========================================================================

    public void executeOpV(int insn, RiscVCpu cpu, CsrFile csrs, long pc) throws TrapException {
        requireVectorEnabled(csrs, insn, pc);
        int f3 = (insn >>> 12) & 0x7;
        if (f3 == 7) {
            executeVsetvl(insn, cpu, csrs, pc);
            return;
        }

        int vd = (insn >>> 7) & 0x1F;
        int rs1 = (insn >>> 15) & 0x1F;
        int vs2 = (insn >>> 20) & 0x1F;
        boolean vm = ((insn >>> 25) & 0x1) != 0;
        int f6 = (insn >>> 26) & 0x3F;

        // Whole-register vector move (vmv1r/2r/4r/8r.v): f3 == 3, f6 == 0x27, vm == 1 (ignores vill/vl!)
        if (f3 == 3 && f6 == 0x27 && vm) {
            int nreg = rs1 + 1;
            if ((nreg != 1 && nreg != 2 && nreg != 4 && nreg != 8) || !isAlignedGroup(vd, nreg)
                || !isAlignedGroup(vs2, nreg)) {
                throw illegal(insn, pc);
            }
            if (vd != vs2) {
                for (int r = 0; r < nreg; r++) {
                    vregs[((vd + r) << 1)] = vregs[((vs2 + r) << 1)];
                    vregs[((vd + r) << 1) + 1] = vregs[((vs2 + r) << 1) + 1];
                }
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        int[] vp = new int[4];
        if (!decodeVtype(csrs.getVtype(), vp)) {
            throw illegal(insn, pc);
        }
        int sewShift = vp[0];
        int lmulSigned = vp[1];
        int vlmax = vp[2];
        int nreg = vp[3];
        int sewBytes = 1 << sewShift;
        int sewBits = sewBytes << 3;
        long rawVl = csrs.getVl();
        int vl = (rawVl < 0L || rawVl > (long) vlmax) ? vlmax : (int) rawVl;
        int vstart = (int) csrs.getVstart();

        switch (f3) {
            case 0: // OPIVV
            case 3: // OPIVI
            case 4: // OPIVX
                executeOpI(insn, f3, f6, vm, vd, rs1, vs2, sewShift, sewBytes, sewBits, lmulSigned, vlmax, nreg, vl,
                    vstart, cpu, csrs, pc);
                break;
            case 1: // OPFVV
            case 5: // OPFVF
                executeOpF(insn, f3 == 5, f6, vm, vd, rs1, vs2, sewShift, sewBytes, lmulSigned, nreg, vl, vstart, cpu,
                    csrs, pc);
                break;
            case 2: // OPMVV
                executeOpMvv(insn, f6, vm, vd, rs1, vs2, sewShift, sewBytes, sewBits, lmulSigned, nreg, vl, vstart,
                    cpu, csrs, pc);
                break;
            case 6: // OPMVX
                executeOpMvx(insn, f6, vm, vd, rs1, vs2, sewShift, sewBytes, sewBits, lmulSigned, nreg, vl, vstart,
                    cpu, csrs, pc);
                break;
            default:
                throw illegal(insn, pc);
        }
    }

    private void executeVsetvl(int insn, RiscVCpu cpu, CsrFile csrs, long pc) throws TrapException {
        int rd = (insn >>> 7) & 0x1F;
        int rs1 = (insn >>> 15) & 0x1F;
        int rs2 = (insn >>> 20) & 0x1F;
        boolean isImmAvl = false;
        long newVtype;
        if ((insn & 0x8000_0000) == 0) {
            // vsetvli rd, rs1, vtypei (11-bit zimm)
            newVtype = (insn >>> 20) & 0x7FFL;
        } else if ((insn & 0xC000_0000) == 0xC000_0000) {
            // vsetivli rd, uimm, vtypei (10-bit zimm)
            isImmAvl = true;
            newVtype = (insn >>> 20) & 0x3FFL;
        } else if ((insn >>> 25) == 0x40) {
            // vsetvl rd, rs1, rs2
            newVtype = cpu.getReg(rs2);
        } else {
            throw illegal(insn, pc);
        }

        int[] newParams = new int[4];
        if (!decodeVtype(newVtype, newParams)) {
            csrs.setVtype(CsrFile.VTYPE_VILL);
            csrs.setVl(0L);
            csrs.setVstartRaw(0L);
            cpu.setReg(rd, 0L);
            csrs.markVectorDirty();
            return;
        }
        long vlmax = newParams[2];
        long newVl;
        if (isImmAvl) {
            long avl = rs1 & 0x1FL;
            newVl = Math.min(avl, vlmax);
        } else if (rs1 != 0) {
            long avl = cpu.getReg(rs1);
            newVl = (Long.compareUnsigned(avl, vlmax) <= 0) ? avl : vlmax;
        } else if (rd != 0) {
            newVl = vlmax;
        } else {
            // rs1 == 0 && rd == 0: preserve existing vl iff old vtype was valid with identical VLMAX
            int[] oldParams = new int[4];
            if (!decodeVtype(csrs.getVtype(), oldParams) || oldParams[2] != vlmax) {
                csrs.setVtype(CsrFile.VTYPE_VILL);
                csrs.setVl(0L);
                csrs.setVstartRaw(0L);
                csrs.markVectorDirty();
                return;
            }
            long rawVl = csrs.getVl();
            newVl = (rawVl < 0L || rawVl > vlmax) ? vlmax : rawVl;
        }
        csrs.setVtype(newVtype & 0xFFL);
        csrs.setVl(newVl);
        csrs.setVstartRaw(0L);
        cpu.setReg(rd, newVl);
        csrs.markVectorDirty();
    }

    private void executeOpI(int insn, int f3, int f6, boolean vm, int vd, int rs1, int vs2, int sewShift, int sewBytes,
        int sewBits, int lmulSigned, int vlmax, int nreg, int vl, int vstart, RiscVCpu cpu, CsrFile csrs, long pc)
        throws TrapException {
        boolean isVv = (f3 == 0);
        boolean isVi = (f3 == 3);
        boolean isVx = (f3 == 4);
        long simm5 = (long) ((rs1 << 27) >> 27);
        long uimm5 = rs1 & 0x1FL;
        long scalar = isVx ? cpu.getReg(rs1) : simm5;
        long shiftScalar = isVx ? cpu.getReg(rs1) : uimm5;

        // Widening integer reductions (OPIVV only): vwredsumu.vs (0x30), vwredsum.vs (0x31)
        if (isVv && (f6 == 0x30 || f6 == 0x31)) {
            if (sewShift > 2 || vstart != 0 || !isAlignedGroup(vs2, nreg)) {
                throw illegal(insn, pc);
            }
            if (vl > 0) {
                int wideBytes = sewBytes << 1;
                long acc = getElemUnsigned(rs1, 0, wideBytes);
                for (int i = 0; i < vl; i++) {
                    if (!vm && !getMaskBit(0, i)) {
                        continue;
                    }
                    long elem = (f6 == 0x30) ? getElemUnsigned(vs2, i, sewBytes) : getElemSigned(vs2, i, sewBytes);
                    acc = maskToSew(acc + elem, wideBytes);
                }
                setElem(vd, 0, wideBytes, acc);
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // Narrowing shifts & fixed-point clip: vnsrl (0x2C), vnsra (0x2D), vnclipu (0x2E), vnclip (0x2F)
        if (f6 == 0x2C || f6 == 0x2D || f6 == 0x2E || f6 == 0x2F) {
            int wideShift = sewShift + 1;
            int wideLmul = lmulSigned + 1;
            if (wideShift > 3 || wideLmul > 3) {
                throw illegal(insn, pc);
            }
            int wideNreg = (wideLmul > 0) ? (1 << wideLmul) : 1;
            int wideBytes = 1 << wideShift;
            int wideMask = (wideBytes << 3) - 1;
            if (!isAlignedGroup(vd, nreg) || !isAlignedGroup(vs2, wideNreg) || (isVv && !isAlignedGroup(rs1, nreg))
                || (!vm && vd == 0)) {
                throw illegal(insn, pc);
            }
            int vxrm = csrs.getVxrm();
            long maxU = (1L << sewBits) - 1L;
            long minS = -(1L << (sewBits - 1));
            long maxS = (1L << (sewBits - 1)) - 1L;
            boolean sat = false;
            long[] out = copyVregGroup(vd, nreg);
            for (int i = vstart; i < vl; i++) {
                if (!vm && !getMaskBit(0, i)) {
                    continue;
                }
                int sh = (int) ((isVv ? getElemUnsigned(rs1, i, sewBytes) : shiftScalar) & wideMask);
                long res;
                if (f6 == 0x2C) {
                    res = getElemUnsigned(vs2, i, wideBytes) >>> sh;
                } else if (f6 == 0x2D) {
                    res = getElemSigned(vs2, i, wideBytes) >> sh;
                } else if (f6 == 0x2E) { // vnclipu
                    long aU = getElemUnsigned(vs2, i, wideBytes);
                    long v = (sh == 0) ? aU : ((aU >>> sh) + vxrmRoundU64(aU, sh, vxrm));
                    if (Long.compareUnsigned(v, maxU) > 0) {
                        res = maxU;
                        sat = true;
                    } else {
                        res = v;
                    }
                } else { // 0x2F: vnclip
                    long aS = getElemSigned(vs2, i, wideBytes);
                    long v = (sh == 0) ? aS : ((aS >> sh) + vxrmRoundU64(aS, sh, vxrm));
                    if (v > maxS) {
                        res = maxS;
                        sat = true;
                    } else if (v < minS) {
                        res = minS;
                        sat = true;
                    } else {
                        res = v;
                    }
                }
                setBufElem(out, i, sewBytes, res);
            }
            commitVregGroup(vd, nreg, out);
            if (sat) {
                csrs.setVxsat(1);
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // Mask-producing integer comparisons (0x18..0x1F) and carry-out (0x11 vmadc, 0x13 vmsbc)
        if ((f6 >= 0x18 && f6 <= 0x1F) || f6 == 0x11 || f6 == 0x13) {
            if ((f6 == 0x1A || f6 == 0x1B || f6 == 0x13) && isVi) {
                throw illegal(insn, pc);
            }
            if ((f6 == 0x1E || f6 == 0x1F) && isVv) {
                throw illegal(insn, pc);
            }
            if (!isAlignedGroup(vs2, nreg) || (isVv && !isAlignedGroup(rs1, nreg))) {
                throw illegal(insn, pc);
            }
            long[] dstMask = new long[] { vregs[vd << 1], vregs[(vd << 1) + 1] };
            for (int i = vstart; i < vl; i++) {
                if (f6 != 0x11 && f6 != 0x13 && !vm && !getMaskBit(0, i)) {
                    continue;
                }
                long aU = getElemUnsigned(vs2, i, sewBytes);
                long aS = signExtend(aU, sewBytes);
                long bRaw = isVv ? getElemUnsigned(rs1, i, sewBytes) : scalar;
                long bU = maskToSew(bRaw, sewBytes);
                long bS = signExtend(bU, sewBytes);
                boolean bit;
                switch (f6) {
                    case 0x11: { // vmadc
                        long carry = vm ? 0L : (getMaskBit(0, i) ? 1L : 0L);
                        bit = computeAddCarry(aU, bU, carry, sewBytes);
                        break;
                    }
                    case 0x13: { // vmsbc
                        long borrow = vm ? 0L : (getMaskBit(0, i) ? 1L : 0L);
                        bit = computeSubBorrow(aU, bU, borrow);
                        break;
                    }
                    case 0x18:
                        bit = (aU == bU);
                        break;
                    case 0x19:
                        bit = (aU != bU);
                        break;
                    case 0x1A:
                        bit = Long.compareUnsigned(aU, bU) < 0;
                        break;
                    case 0x1B:
                        bit = aS < bS;
                        break;
                    case 0x1C:
                        bit = Long.compareUnsigned(aU, bU) <= 0;
                        break;
                    case 0x1D:
                        bit = aS <= bS;
                        break;
                    case 0x1E:
                        bit = Long.compareUnsigned(aU, bU) > 0;
                        break;
                    case 0x1F:
                        bit = aS > bS;
                        break;
                    default:
                        throw illegal(insn, pc);
                }
                setMaskBit(dstMask, i, bit);
            }
            vregs[vd << 1] = dstMask[0];
            vregs[(vd << 1) + 1] = dstMask[1];
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // Standard alignment checks for data-vector ops
        if (!isAlignedGroup(vd, nreg) || (!vm && vd == 0)) {
            throw illegal(insn, pc);
        }

        // vmv.v.{v,x,i} (f6 == 0x17, vm == 1, vs2 == 0) & vmerge.{vvm,vxm,vim} (f6 == 0x17, vm == 0)
        if (f6 == 0x17) {
            if (vm) {
                if (vs2 != 0 || (isVv && !isAlignedGroup(rs1, nreg))) {
                    throw illegal(insn, pc);
                }
                long[] out = copyVregGroup(vd, nreg);
                for (int i = vstart; i < vl; i++) {
                    long val = isVv ? getElemUnsigned(rs1, i, sewBytes) : scalar;
                    setBufElem(out, i, sewBytes, val);
                }
                commitVregGroup(vd, nreg, out);
                csrs.setVstartRaw(0L);
                csrs.markVectorDirty();
                return;
            }
            if (!isAlignedGroup(vs2, nreg) || (isVv && !isAlignedGroup(rs1, nreg))) {
                throw illegal(insn, pc);
            }
            long[] out = copyVregGroup(vd, nreg);
            for (int i = vstart; i < vl; i++) {
                boolean takeOp1 = getMaskBit(0, i);
                long val = takeOp1 ? (isVv ? getElemUnsigned(rs1, i, sewBytes) : scalar)
                    : getElemUnsigned(vs2, i, sewBytes);
                setBufElem(out, i, sewBytes, val);
            }
            commitVregGroup(vd, nreg, out);
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // vadc (0x10) / vsbc (0x12) — requires vm == 0
        if (f6 == 0x10 || f6 == 0x12) {
            if (vm || (f6 == 0x12 && isVi) || !isAlignedGroup(vs2, nreg) || (isVv && !isAlignedGroup(rs1, nreg))) {
                throw illegal(insn, pc);
            }
            long[] out = copyVregGroup(vd, nreg);
            for (int i = vstart; i < vl; i++) {
                long a = getElemUnsigned(vs2, i, sewBytes);
                long b = isVv ? getElemUnsigned(rs1, i, sewBytes) : scalar;
                long c = getMaskBit(0, i) ? 1L : 0L;
                long res = (f6 == 0x10) ? (a + b + c) : (a - b - c);
                setBufElem(out, i, sewBytes, res);
            }
            commitVregGroup(vd, nreg, out);
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // vrgather (0x0C), vrgatherei16 (0x0E vv), vslideup (0x0E vx/vi), vslidedown (0x0F vx/vi)
        if (f6 == 0x0C || f6 == 0x0E || f6 == 0x0F) {
            if (!isAlignedGroup(vs2, nreg)) {
                throw illegal(insn, pc);
            }
            if (f6 == 0x0C) {
                if (isVv && !isAlignedGroup(rs1, nreg)) {
                    throw illegal(insn, pc);
                }
                long[] out = copyVregGroup(vd, nreg);
                for (int i = vstart; i < vl; i++) {
                    if (!vm && !getMaskBit(0, i)) {
                        continue;
                    }
                    long idx = isVv ? getElemUnsigned(rs1, i, sewBytes) : shiftScalar;
                    long val = (Long.compareUnsigned(idx, vlmax) < 0) ? getElemUnsigned(vs2, (int) idx, sewBytes) : 0L;
                    setBufElem(out, i, sewBytes, val);
                }
                commitVregGroup(vd, nreg, out);
            } else if (f6 == 0x0E && isVv) { // vrgatherei16.vv
                int idxEmul = lmulSigned + 1 - sewShift;
                if (idxEmul < -3 || idxEmul > 3) {
                    throw illegal(insn, pc);
                }
                int idxNreg = (idxEmul > 0) ? (1 << idxEmul) : 1;
                if (!isAlignedGroup(rs1, idxNreg)) {
                    throw illegal(insn, pc);
                }
                long[] out = copyVregGroup(vd, nreg);
                for (int i = vstart; i < vl; i++) {
                    if (!vm && !getMaskBit(0, i)) {
                        continue;
                    }
                    long idx = getElemUnsigned(rs1, i, 2);
                    long val = (Long.compareUnsigned(idx, vlmax) < 0) ? getElemUnsigned(vs2, (int) idx, sewBytes) : 0L;
                    setBufElem(out, i, sewBytes, val);
                }
                commitVregGroup(vd, nreg, out);
            } else if (f6 == 0x0E) { // vslideup.{vx,vi}
                long off = shiftScalar;
                long[] out = copyVregGroup(vd, nreg);
                int start = (Long.compareUnsigned(off, vstart) > 0)
                    ? (Long.compareUnsigned(off, vl) < 0 ? (int) off : vl)
                    : vstart;
                for (int i = start; i < vl; i++) {
                    if (!vm && !getMaskBit(0, i)) {
                        continue;
                    }
                    setBufElem(out, i, sewBytes, getElemUnsigned(vs2, i - (int) off, sewBytes));
                }
                commitVregGroup(vd, nreg, out);
            } else { // vslidedown.{vx,vi}
                if (isVv) {
                    throw illegal(insn, pc);
                }
                long off = shiftScalar;
                long[] out = copyVregGroup(vd, nreg);
                for (int i = vstart; i < vl; i++) {
                    if (!vm && !getMaskBit(0, i)) {
                        continue;
                    }
                    long srcIdx = (long) i + off;
                    long val = (Long.compareUnsigned(srcIdx, vlmax) < 0 && Long.compareUnsigned(srcIdx, i) >= 0)
                        ? getElemUnsigned(vs2, (int) srcIdx, sewBytes)
                        : 0L;
                    setBufElem(out, i, sewBytes, val);
                }
                commitVregGroup(vd, nreg, out);
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // Elementwise integer ALU & fixed-point ops
        if (!isAlignedGroup(vs2, nreg) || (isVv && !isAlignedGroup(rs1, nreg))) {
            throw illegal(insn, pc);
        }
        if ((f6 == 0x02 || f6 == 0x04 || f6 == 0x05 || f6 == 0x06 || f6 == 0x07 || f6 == 0x22 || f6 == 0x23
            || f6 == 0x27) && isVi) {
            throw illegal(insn, pc);
        }
        if (f6 == 0x03 && isVv) {
            throw illegal(insn, pc);
        }
        if (f6 != 0x00 && f6 != 0x02 && f6 != 0x03 && f6 != 0x04 && f6 != 0x05 && f6 != 0x06 && f6 != 0x07
            && f6 != 0x09 && f6 != 0x0A && f6 != 0x0B && f6 != 0x20 && f6 != 0x21 && f6 != 0x22 && f6 != 0x23
            && f6 != 0x25 && f6 != 0x27 && f6 != 0x28 && f6 != 0x29 && f6 != 0x2A && f6 != 0x2B) {
            throw illegal(insn, pc);
        }

        long[] out = copyVregGroup(vd, nreg);
        int shiftMask = sewBits - 1;
        int vxrm = csrs.getVxrm();
        long maxU = (sewBits == 64) ? -1L : ((1L << sewBits) - 1L);
        long minS = (sewBits == 64) ? Long.MIN_VALUE : -(1L << (sewBits - 1));
        long maxS = (sewBits == 64) ? Long.MAX_VALUE : ((1L << (sewBits - 1)) - 1L);
        boolean sat = false;
        for (int i = vstart; i < vl; i++) {
            if (!vm && !getMaskBit(0, i)) {
                continue;
            }
            long aU = getElemUnsigned(vs2, i, sewBytes);
            long aS = signExtend(aU, sewBytes);
            long bRaw = isVv ? getElemUnsigned(rs1, i, sewBytes) : scalar;
            long bU = maskToSew(bRaw, sewBytes);
            long bS = signExtend(bU, sewBytes);
            long res;
            switch (f6) {
                case 0x00:
                    res = aU + bU;
                    break; // vadd
                case 0x02:
                    res = aU - bU;
                    break; // vsub
                case 0x03:
                    res = bU - aU;
                    break; // vrsub
                case 0x04:
                    res = (Long.compareUnsigned(aU, bU) < 0) ? aU : bU;
                    break; // vminu
                case 0x05:
                    res = (aS < bS) ? aS : bS;
                    break; // vmin
                case 0x06:
                    res = (Long.compareUnsigned(aU, bU) > 0) ? aU : bU;
                    break; // vmaxu
                case 0x07:
                    res = (aS > bS) ? aS : bS;
                    break; // vmax
                case 0x09:
                    res = aU & bU;
                    break; // vand
                case 0x0A:
                    res = aU | bU;
                    break; // vor
                case 0x0B:
                    res = aU ^ bU;
                    break; // vxor
                case 0x20: // vsaddu
                    if (Long.compareUnsigned(aU, maxU - bU) > 0) {
                        res = maxU;
                        sat = true;
                    } else {
                        res = aU + bU;
                    }
                    break;
                case 0x21: // vsadd
                    if (sewBits < 64) {
                        long sum = aS + bS;
                        if (sum > maxS) {
                            res = maxS;
                            sat = true;
                        } else if (sum < minS) {
                            res = minS;
                            sat = true;
                        } else {
                            res = sum;
                        }
                    } else {
                        long sum = aS + bS;
                        if (((aS ^ sum) & (bS ^ sum)) < 0L) {
                            res = (aS < 0L) ? Long.MIN_VALUE : Long.MAX_VALUE;
                            sat = true;
                        } else {
                            res = sum;
                        }
                    }
                    break;
                case 0x22: // vssubu
                    if (Long.compareUnsigned(aU, bU) < 0) {
                        res = 0L;
                        sat = true;
                    } else {
                        res = aU - bU;
                    }
                    break;
                case 0x23: // vssub
                    if (sewBits < 64) {
                        long diff = aS - bS;
                        if (diff > maxS) {
                            res = maxS;
                            sat = true;
                        } else if (diff < minS) {
                            res = minS;
                            sat = true;
                        } else {
                            res = diff;
                        }
                    } else {
                        long diff = aS - bS;
                        if (((aS ^ bS) & (aS ^ diff)) < 0L) {
                            res = (aS < 0L) ? Long.MIN_VALUE : Long.MAX_VALUE;
                            sat = true;
                        } else {
                            res = diff;
                        }
                    }
                    break;
                case 0x25: {
                    int sh = (int) ((isVv ? getElemUnsigned(rs1, i, sewBytes) : shiftScalar) & shiftMask);
                    res = aU << sh;
                    break; // vsll
                }
                case 0x27: { // vsmul
                    if (aS == minS && bS == minS) {
                        res = maxS;
                        sat = true;
                    } else if (sewBits < 64) {
                        long p = aS * bS;
                        int d = sewBits - 1;
                        res = (p >> d) + vxrmRoundU64(p, d, vxrm);
                    } else {
                        long pLo = aS * bS;
                        long pHi = RiscVCpu.mulHighSigned(aS, bS);
                        long q = (pHi << 1) | (pLo >>> 63);
                        long vd1 = (pLo >>> 62) & 1L;
                        long vd0 = (pLo >>> 63) & 1L;
                        boolean sticky = (pLo & ((1L << 62) - 1L)) != 0L;
                        res = q + vxrmRoundBits(vd0, vd1, sticky, vxrm);
                    }
                    break;
                }
                case 0x28: {
                    int sh = (int) ((isVv ? getElemUnsigned(rs1, i, sewBytes) : shiftScalar) & shiftMask);
                    res = aU >>> sh;
                    break; // vsrl
                }
                case 0x29: {
                    int sh = (int) ((isVv ? getElemUnsigned(rs1, i, sewBytes) : shiftScalar) & shiftMask);
                    res = aS >> sh;
                    break; // vsra
                }
                case 0x2A: { // vssrl
                    int sh = (int) ((isVv ? getElemUnsigned(rs1, i, sewBytes) : shiftScalar) & shiftMask);
                    res = (sh == 0) ? aU : ((aU >>> sh) + vxrmRoundU64(aU, sh, vxrm));
                    break;
                }
                case 0x2B: { // vssra
                    int sh = (int) ((isVv ? getElemUnsigned(rs1, i, sewBytes) : shiftScalar) & shiftMask);
                    res = (sh == 0) ? aS : ((aS >> sh) + vxrmRoundU64(aS, sh, vxrm));
                    break;
                }
                default:
                    throw illegal(insn, pc);
            }
            setBufElem(out, i, sewBytes, res);
        }
        commitVregGroup(vd, nreg, out);
        if (sat) {
            csrs.setVxsat(1);
        }
        csrs.setVstartRaw(0L);
        csrs.markVectorDirty();
    }

    private void executeOpMvv(int insn, int f6, boolean vm, int vd, int vs1, int vs2, int sewShift, int sewBytes,
        int sewBits, int lmulSigned, int nreg, int vl, int vstart, RiscVCpu cpu, CsrFile csrs, long pc)
        throws TrapException {
        // Mask-register logical instructions (0x18..0x1F, vm == 1)
        if (f6 >= 0x18 && f6 <= 0x1F) {
            if (!vm) {
                throw illegal(insn, pc);
            }
            long[] dstMask = new long[] { vregs[vd << 1], vregs[(vd << 1) + 1] };
            for (int i = vstart; i < vl; i++) {
                boolean a = getMaskBit(vs2, i);
                boolean b = getMaskBit(vs1, i);
                boolean r;
                switch (f6) {
                    case 0x18:
                        r = a && !b;
                        break; // vmandn.mm
                    case 0x19:
                        r = a && b;
                        break; // vmand.mm
                    case 0x1A:
                        r = a || b;
                        break; // vmor.mm
                    case 0x1B:
                        r = a ^ b;
                        break; // vmxor.mm
                    case 0x1C:
                        r = a || !b;
                        break; // vmorn.mm
                    case 0x1D:
                        r = !(a && b);
                        break; // vmnand.mm
                    case 0x1E:
                        r = !(a || b);
                        break; // vmnor.mm
                    default:
                        r = !(a ^ b);
                        break; // vmxnor.mm
                }
                setMaskBit(dstMask, i, r);
            }
            vregs[vd << 1] = dstMask[0];
            vregs[(vd << 1) + 1] = dstMask[1];
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // VWXUNARY0 (f6 == 0x10): vmv.x.s, vcpop.m, vfirst.m
        if (f6 == 0x10) {
            if (vs1 == 0x00) { // vmv.x.s rd, vs2
                if (!vm) {
                    throw illegal(insn, pc);
                }
                cpu.setReg(vd, getElemSigned(vs2, 0, sewBytes));
                csrs.setVstartRaw(0L);
                csrs.markVectorDirty();
                return;
            }
            if (vs1 == 0x10) { // vcpop.m rd, vs2[, v0.t]
                if (vstart != 0) {
                    throw illegal(insn, pc);
                }
                long cnt = 0L;
                for (int i = 0; i < vl; i++) {
                    if ((vm || getMaskBit(0, i)) && getMaskBit(vs2, i)) {
                        cnt++;
                    }
                }
                cpu.setReg(vd, cnt);
                csrs.setVstartRaw(0L);
                csrs.markVectorDirty();
                return;
            }
            if (vs1 == 0x11) { // vfirst.m rd, vs2[, v0.t]
                if (vstart != 0) {
                    throw illegal(insn, pc);
                }
                long first = -1L;
                for (int i = 0; i < vl; i++) {
                    if ((vm || getMaskBit(0, i)) && getMaskBit(vs2, i)) {
                        first = i;
                        break;
                    }
                }
                cpu.setReg(vd, first);
                csrs.setVstartRaw(0L);
                csrs.markVectorDirty();
                return;
            }
            throw illegal(insn, pc);
        }

        // VMUNARY0 (f6 == 0x14): vmsbf.m (1), vmsof.m (2), vmsif.m (3), viota.m (0x10), vid.v (0x11)
        if (f6 == 0x14) {
            if (vs1 == 0x01 || vs1 == 0x02 || vs1 == 0x03) {
                if (vstart != 0 || vd == vs2 || (!vm && vd == 0)) {
                    throw illegal(insn, pc);
                }
                long[] dstMask = new long[] { vregs[vd << 1], vregs[(vd << 1) + 1] };
                boolean seen = false;
                for (int i = 0; i < vl; i++) {
                    if (!vm && !getMaskBit(0, i)) {
                        continue;
                    }
                    boolean srcBit = getMaskBit(vs2, i);
                    boolean outBit;
                    if (!seen) {
                        if (srcBit) {
                            seen = true;
                            outBit = (vs1 == 0x02 || vs1 == 0x03); // vmsof / vmsif
                        } else {
                            outBit = (vs1 == 0x01 || vs1 == 0x03); // vmsbf / vmsif
                        }
                    } else {
                        outBit = false;
                    }
                    setMaskBit(dstMask, i, outBit);
                }
                vregs[vd << 1] = dstMask[0];
                vregs[(vd << 1) + 1] = dstMask[1];
                csrs.setVstartRaw(0L);
                csrs.markVectorDirty();
                return;
            }
            if (vs1 == 0x10) { // viota.m
                if (vstart != 0 || !isAlignedGroup(vd, nreg) || (!vm && vd == 0)
                    || rangesOverlap(vd, nreg, vs2, 1)) {
                    throw illegal(insn, pc);
                }
                long[] out = copyVregGroup(vd, nreg);
                long acc = 0L;
                for (int i = 0; i < vl; i++) {
                    if (!vm && !getMaskBit(0, i)) {
                        continue;
                    }
                    setBufElem(out, i, sewBytes, acc);
                    if (getMaskBit(vs2, i)) {
                        acc++;
                    }
                }
                commitVregGroup(vd, nreg, out);
                csrs.setVstartRaw(0L);
                csrs.markVectorDirty();
                return;
            }
            if (vs1 == 0x11) { // vid.v
                if (vs2 != 0 || !isAlignedGroup(vd, nreg) || (!vm && vd == 0)) {
                    throw illegal(insn, pc);
                }
                long[] out = copyVregGroup(vd, nreg);
                for (int i = vstart; i < vl; i++) {
                    if (!vm && !getMaskBit(0, i)) {
                        continue;
                    }
                    setBufElem(out, i, sewBytes, i);
                }
                commitVregGroup(vd, nreg, out);
                csrs.setVstartRaw(0L);
                csrs.markVectorDirty();
                return;
            }
            throw illegal(insn, pc);
        }

        // VXUNARY0 (f6 == 0x12): vzext/vsext .vf2/.vf4/.vf8
        if (f6 == 0x12) {
            int shiftDelta;
            boolean isSigned;
            switch (vs1) {
                case 0x02:
                    shiftDelta = 3;
                    isSigned = false;
                    break; // vzext.vf8
                case 0x03:
                    shiftDelta = 3;
                    isSigned = true;
                    break; // vsext.vf8
                case 0x04:
                    shiftDelta = 2;
                    isSigned = false;
                    break; // vzext.vf4
                case 0x05:
                    shiftDelta = 2;
                    isSigned = true;
                    break; // vsext.vf4
                case 0x06:
                    shiftDelta = 1;
                    isSigned = false;
                    break; // vzext.vf2
                case 0x07:
                    shiftDelta = 1;
                    isSigned = true;
                    break; // vsext.vf2
                default:
                    throw illegal(insn, pc);
            }
            int srcSewShift = sewShift - shiftDelta;
            int srcLmul = lmulSigned - shiftDelta;
            if (srcSewShift < 0 || srcLmul < -3) {
                throw illegal(insn, pc);
            }
            int srcBytes = 1 << srcSewShift;
            int srcNreg = (srcLmul > 0) ? (1 << srcLmul) : 1;
            if (!isAlignedGroup(vd, nreg) || !isAlignedGroup(vs2, srcNreg) || (!vm && vd == 0)) {
                throw illegal(insn, pc);
            }
            long[] out = copyVregGroup(vd, nreg);
            for (int i = vstart; i < vl; i++) {
                if (!vm && !getMaskBit(0, i)) {
                    continue;
                }
                long v = isSigned ? getElemSigned(vs2, i, srcBytes) : getElemUnsigned(vs2, i, srcBytes);
                setBufElem(out, i, sewBytes, v);
            }
            commitVregGroup(vd, nreg, out);
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // vcompress.vm (f6 == 0x17, vm == 1)
        if (f6 == 0x17) {
            if (!vm || vstart != 0 || !isAlignedGroup(vd, nreg) || !isAlignedGroup(vs2, nreg)) {
                throw illegal(insn, pc);
            }
            long[] out = copyVregGroup(vd, nreg);
            int dstIdx = 0;
            for (int i = 0; i < vl; i++) {
                if (getMaskBit(vs1, i)) {
                    setBufElem(out, dstIdx++, sewBytes, getElemUnsigned(vs2, i, sewBytes));
                }
            }
            commitVregGroup(vd, nreg, out);
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // Single-width integer reductions (f6 == 0x00..0x07)
        if (f6 <= 0x07) {
            if (vstart != 0 || !isAlignedGroup(vs2, nreg)) {
                throw illegal(insn, pc);
            }
            if (vl > 0) {
                long acc = getElemUnsigned(vs1, 0, sewBytes);
                for (int i = 0; i < vl; i++) {
                    if (!vm && !getMaskBit(0, i)) {
                        continue;
                    }
                    long elem = getElemUnsigned(vs2, i, sewBytes);
                    switch (f6) {
                        case 0x00:
                            acc = maskToSew(acc + elem, sewBytes);
                            break; // vredsum
                        case 0x01:
                            acc &= elem;
                            break; // vredand
                        case 0x02:
                            acc |= elem;
                            break; // vredor
                        case 0x03:
                            acc ^= elem;
                            break; // vredxor
                        case 0x04:
                            if (Long.compareUnsigned(elem, acc) < 0) acc = elem;
                            break; // vredminu
                        case 0x05:
                            if (signExtend(elem, sewBytes) < signExtend(acc, sewBytes)) acc = elem;
                            break; // vredmin
                        case 0x06:
                            if (Long.compareUnsigned(elem, acc) > 0) acc = elem;
                            break; // vredmaxu
                        case 0x07:
                            if (signExtend(elem, sewBytes) > signExtend(acc, sewBytes)) acc = elem;
                            break; // vredmax
                        default:
                            throw illegal(insn, pc);
                    }
                }
                setElem(vd, 0, sewBytes, acc);
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // Averaging add/sub (0x08..0x0B): vaaddu, vaadd, vasubu, vasub
        if (f6 >= 0x08 && f6 <= 0x0B) {
            executeAvg(insn, false, f6, vm, vd, vs1, vs2, sewBytes, nreg, vl, vstart, cpu, csrs, pc);
            return;
        }

        // Integer mul / div / rem / macc (0x20..0x2F)
        if (f6 >= 0x20 && f6 <= 0x2F) {
            executeMulDivMacc(insn, false, f6, vm, vd, vs1, vs2, sewBytes, sewBits, nreg, vl, vstart, cpu, csrs, pc);
            return;
        }

        // Widening add/sub/mul/macc (0x30..0x3F)
        if (f6 >= 0x30 && f6 <= 0x3F) {
            executeWidening(insn, false, f6, vm, vd, vs1, vs2, sewShift, sewBytes, lmulSigned, nreg, vl, vstart, cpu,
                csrs, pc);
            return;
        }

        throw illegal(insn, pc);
    }

    private void executeOpMvx(int insn, int f6, boolean vm, int vd, int rs1, int vs2, int sewShift, int sewBytes,
        int sewBits, int lmulSigned, int nreg, int vl, int vstart, RiscVCpu cpu, CsrFile csrs, long pc)
        throws TrapException {
        // Averaging add/sub (0x08..0x0B): vaaddu.vx, vaadd.vx, vasubu.vx, vasub.vx
        if (f6 >= 0x08 && f6 <= 0x0B) {
            executeAvg(insn, true, f6, vm, vd, rs1, vs2, sewBytes, nreg, vl, vstart, cpu, csrs, pc);
            return;
        }

        // vmv.s.x vd, rs1 (f6 == 0x10, vm == 1, vs2 == 0)
        if (f6 == 0x10) {
            if (!vm || vs2 != 0) {
                throw illegal(insn, pc);
            }
            if (vl > 0 && vstart == 0) {
                setElem(vd, 0, sewBytes, cpu.getReg(rs1));
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // vslide1up.vx (0x0E) / vslide1down.vx (0x0F)
        if (f6 == 0x0E || f6 == 0x0F) {
            if (!isAlignedGroup(vd, nreg) || !isAlignedGroup(vs2, nreg) || (!vm && vd == 0)) {
                throw illegal(insn, pc);
            }
            long xVal = cpu.getReg(rs1);
            long[] out = copyVregGroup(vd, nreg);
            for (int i = vstart; i < vl; i++) {
                if (!vm && !getMaskBit(0, i)) {
                    continue;
                }
                long v;
                if (f6 == 0x0E) {
                    v = (i == 0) ? xVal : getElemUnsigned(vs2, i - 1, sewBytes);
                } else {
                    v = (i == vl - 1) ? xVal : getElemUnsigned(vs2, i + 1, sewBytes);
                }
                setBufElem(out, i, sewBytes, v);
            }
            commitVregGroup(vd, nreg, out);
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        if (f6 >= 0x20 && f6 <= 0x2F) {
            executeMulDivMacc(insn, true, f6, vm, vd, rs1, vs2, sewBytes, sewBits, nreg, vl, vstart, cpu, csrs, pc);
            return;
        }

        if (f6 >= 0x30 && f6 <= 0x3F) {
            executeWidening(insn, true, f6, vm, vd, rs1, vs2, sewShift, sewBytes, lmulSigned, nreg, vl, vstart, cpu,
                csrs, pc);
            return;
        }

        throw illegal(insn, pc);
    }

    private void executeMulDivMacc(int insn, boolean isVx, int f6, boolean vm, int vd, int rs1, int vs2, int sewBytes,
        int sewBits, int nreg, int vl, int vstart, RiscVCpu cpu, CsrFile csrs, long pc) throws TrapException {
        if (!isAlignedGroup(vd, nreg) || !isAlignedGroup(vs2, nreg) || (!isVx && !isAlignedGroup(rs1, nreg))
            || (!vm && vd == 0)) {
            throw illegal(insn, pc);
        }
        if (f6 != 0x20 && f6 != 0x21 && f6 != 0x22 && f6 != 0x23 && f6 != 0x24 && f6 != 0x25 && f6 != 0x26
            && f6 != 0x27 && f6 != 0x29 && f6 != 0x2B && f6 != 0x2D && f6 != 0x2F) {
            throw illegal(insn, pc);
        }
        long xVal = isVx ? cpu.getReg(rs1) : 0L;
        long minSigned = Long.MIN_VALUE >>> (64 - sewBits);
        long[] out = copyVregGroup(vd, nreg);
        for (int i = vstart; i < vl; i++) {
            if (!vm && !getMaskBit(0, i)) {
                continue;
            }
            long vs2U = getElemUnsigned(vs2, i, sewBytes);
            long vs2S = signExtend(vs2U, sewBytes);
            long op1U = maskToSew(isVx ? xVal : getElemUnsigned(rs1, i, sewBytes), sewBytes);
            long op1S = signExtend(op1U, sewBytes);
            long vdU = getElemUnsigned(vd, i, sewBytes);
            long res;
            switch (f6) {
                case 0x20: // vdivu
                    res = (op1U == 0L) ? -1L : Long.divideUnsigned(vs2U, op1U);
                    break;
                case 0x21: // vdiv
                    if (op1S == 0L) {
                        res = -1L;
                    } else if (vs2U == minSigned && op1S == -1L) {
                        res = minSigned;
                    } else {
                        res = vs2S / op1S;
                    }
                    break;
                case 0x22: // vremu
                    res = (op1U == 0L) ? vs2U : Long.remainderUnsigned(vs2U, op1U);
                    break;
                case 0x23: // vrem
                    if (op1S == 0L) {
                        res = vs2S;
                    } else if (vs2U == minSigned && op1S == -1L) {
                        res = 0L;
                    } else {
                        res = vs2S % op1S;
                    }
                    break;
                case 0x24: // vmulhu
                    res = (sewBytes == 8) ? RiscVCpu.mulHighUnsigned(vs2U, op1U) : ((vs2U * op1U) >>> sewBits);
                    break;
                case 0x25: // vmul
                    res = vs2U * op1U;
                    break;
                case 0x26: // vmulhsu (vs2 signed * op1 unsigned)
                    res = (sewBytes == 8) ? RiscVCpu.mulHighSignedUnsigned(vs2S, op1U) : ((vs2S * op1U) >>> sewBits);
                    break;
                case 0x27: // vmulh
                    res = (sewBytes == 8) ? RiscVCpu.mulHighSigned(vs2S, op1S) : ((vs2S * op1S) >>> sewBits);
                    break;
                case 0x29: // vmadd: +(op1 * vd) + vs2
                    res = (op1U * vdU) + vs2U;
                    break;
                case 0x2B: // vnmsub: -(op1 * vd) + vs2
                    res = vs2U - (op1U * vdU);
                    break;
                case 0x2D: // vmacc: +(op1 * vs2) + vd
                    res = (op1U * vs2U) + vdU;
                    break;
                case 0x2F: // vnmsac: -(op1 * vs2) + vd
                    res = vdU - (op1U * vs2U);
                    break;
                default:
                    throw illegal(insn, pc);
            }
            setBufElem(out, i, sewBytes, res);
        }
        commitVregGroup(vd, nreg, out);
        csrs.setVstartRaw(0L);
        csrs.markVectorDirty();
    }

    private void executeWidening(int insn, boolean isVx, int f6, boolean vm, int vd, int rs1, int vs2, int sewShift,
        int sewBytes, int lmulSigned, int nreg, int vl, int vstart, RiscVCpu cpu, CsrFile csrs, long pc)
        throws TrapException {
        int wideShift = sewShift + 1;
        int wideLmul = lmulSigned + 1;
        if (wideShift > 3 || wideLmul > 3) {
            throw illegal(insn, pc);
        }
        int wideBytes = 1 << wideShift;
        int wideNreg = (wideLmul > 0) ? (1 << wideLmul) : 1;
        boolean vs2IsWide = (f6 >= 0x34 && f6 <= 0x37);
        int vs2Nreg = vs2IsWide ? wideNreg : nreg;
        if (!isAlignedGroup(vd, wideNreg) || !isAlignedGroup(vs2, vs2Nreg) || (!isVx && !isAlignedGroup(rs1, nreg))
            || (!vm && vd == 0)) {
            throw illegal(insn, pc);
        }
        if (f6 == 0x3E && !isVx) {
            throw illegal(insn, pc); // vwmaccus only .vx
        }
        if (f6 == 0x39) {
            throw illegal(insn, pc);
        }
        long xVal = isVx ? cpu.getReg(rs1) : 0L;
        long[] out = copyVregGroup(vd, wideNreg);
        for (int i = vstart; i < vl; i++) {
            if (!vm && !getMaskBit(0, i)) {
                continue;
            }
            long vs2U = getElemUnsigned(vs2, i, vs2IsWide ? wideBytes : sewBytes);
            long vs2S = signExtend(vs2U, vs2IsWide ? wideBytes : sewBytes);
            long op1U = maskToSew(isVx ? xVal : getElemUnsigned(rs1, i, sewBytes), sewBytes);
            long op1S = signExtend(op1U, sewBytes);
            long vdU = getElemUnsigned(vd, i, wideBytes);
            long res;
            switch (f6) {
                case 0x30:
                case 0x34:
                    res = vs2U + op1U;
                    break; // vwaddu
                case 0x31:
                case 0x35:
                    res = vs2S + op1S;
                    break; // vwadd
                case 0x32:
                case 0x36:
                    res = vs2U - op1U;
                    break; // vwsubu
                case 0x33:
                case 0x37:
                    res = vs2S - op1S;
                    break; // vwsub
                case 0x38:
                    res = vs2U * op1U;
                    break; // vwmulu
                case 0x3A:
                    res = vs2S * op1U;
                    break; // vwmulsu (vs2 signed * op1 unsigned)
                case 0x3B:
                    res = vs2S * op1S;
                    break; // vwmul
                case 0x3C:
                    res = vdU + (op1U * vs2U);
                    break; // vwmaccu
                case 0x3D:
                    res = vdU + (op1S * vs2S);
                    break; // vwmacc
                case 0x3E:
                    res = vdU + (op1U * vs2S);
                    break; // vwmaccus (rs1 unsigned * vs2 signed)
                case 0x3F:
                    res = vdU + (op1S * vs2U);
                    break; // vwmaccsu (op1 signed * vs2 unsigned)
                default:
                    throw illegal(insn, pc);
            }
            setBufElem(out, i, wideBytes, res);
        }
        commitVregGroup(vd, wideNreg, out);
        csrs.setVstartRaw(0L);
        csrs.markVectorDirty();
    }

    private long[] copyVregGroup(int baseReg, int nreg) {
        long[] buf = new long[nreg << 1];
        System.arraycopy(vregs, baseReg << 1, buf, 0, nreg << 1);
        return buf;
    }

    private void commitVregGroup(int baseReg, int nreg, long[] buf) {
        System.arraycopy(buf, 0, vregs, baseReg << 1, nreg << 1);
    }

    private static boolean computeAddCarry(long aU, long bU, long carry, int sewBytes) {
        if (sewBytes < 8) {
            return ((aU + bU + carry) >>> (sewBytes << 3)) != 0L;
        }
        long sum1 = aU + bU;
        boolean c1 = Long.compareUnsigned(sum1, aU) < 0;
        long sum2 = sum1 + carry;
        boolean c2 = Long.compareUnsigned(sum2, sum1) < 0;
        return c1 || c2;
    }

    private static boolean computeSubBorrow(long aU, long bU, long borrow) {
        boolean b1 = Long.compareUnsigned(aU, bU) < 0;
        long diff = aU - bU;
        boolean b2 = Long.compareUnsigned(diff, borrow) < 0;
        return b1 || b2;
    }

    // =========================================================================
    // RVV 1.0 Fixed-Point & Floating-Point Vector Execution (OPFVV / OPFVF)
    // =========================================================================

    private static long vxrmRoundBits(long vd0, long vd1, boolean sticky, int vxrm) {
        switch (vxrm) {
            case 0: // rnu
                return vd1;
            case 1: // rne
                return vd1 & ((sticky || vd0 != 0L) ? 1L : 0L);
            case 2: // rdn
                return 0L;
            default: // rod
                return (vd0 == 0L && (vd1 != 0L || sticky)) ? 1L : 0L;
        }
    }

    private static long vxrmRoundU64(long v, int d, int vxrm) {
        if (d == 0) {
            return 0L;
        }
        long vd1 = (v >>> (d - 1)) & 1L;
        long vd0 = (d < 64) ? ((v >>> d) & 1L) : 0L;
        boolean sticky = (d >= 2) && ((v & ((1L << (d - 1)) - 1L)) != 0L);
        return vxrmRoundBits(vd0, vd1, sticky, vxrm);
    }

    private void executeAvg(int insn, boolean isVx, int f6, boolean vm, int vd, int rs1, int vs2, int sewBytes,
        int nreg, int vl, int vstart, RiscVCpu cpu, CsrFile csrs, long pc) throws TrapException {
        if (!isAlignedGroup(vd, nreg) || !isAlignedGroup(vs2, nreg) || (!isVx && !isAlignedGroup(rs1, nreg))
            || (!vm && vd == 0)) {
            throw illegal(insn, pc);
        }
        int vxrm = csrs.getVxrm();
        long xVal = isVx ? cpu.getReg(rs1) : 0L;
        long[] out = copyVregGroup(vd, nreg);
        for (int i = vstart; i < vl; i++) {
            if (!vm && !getMaskBit(0, i)) {
                continue;
            }
            long aU = getElemUnsigned(vs2, i, sewBytes);
            long aS = signExtend(aU, sewBytes);
            long bU = maskToSew(isVx ? xVal : getElemUnsigned(rs1, i, sewBytes), sewBytes);
            long bS = signExtend(bU, sewBytes);
            long res;
            switch (f6) {
                case 0x08: { // vaaddu
                    long sum = aU + bU;
                    long carry = (sewBytes == 8 && Long.compareUnsigned(sum, aU) < 0) ? 1L : 0L;
                    long sh = (carry << 63) | (sum >>> 1);
                    res = sh + vxrmRoundBits(sh & 1L, sum & 1L, false, vxrm);
                    break;
                }
                case 0x09: { // vaadd
                    if (sewBytes < 8) {
                        long sum = aS + bS;
                        long sh = sum >> 1;
                        res = sh + vxrmRoundBits(sh & 1L, sum & 1L, false, vxrm);
                    } else {
                        long sh = (aS & bS) + ((aS ^ bS) >> 1);
                        long v0 = (aS ^ bS) & 1L;
                        res = sh + vxrmRoundBits(sh & 1L, v0, false, vxrm);
                    }
                    break;
                }
                case 0x0A: { // vasubu
                    if (sewBytes < 8) {
                        long d = aU - bU;
                        long sh = d >> 1;
                        res = sh + vxrmRoundBits(sh & 1L, d & 1L, false, vxrm);
                    } else {
                        long diff = aU - bU;
                        long borrow = (Long.compareUnsigned(aU, bU) < 0) ? 1L : 0L;
                        long sh = (borrow << 63) | (diff >>> 1);
                        res = sh + vxrmRoundBits(sh & 1L, diff & 1L, false, vxrm);
                    }
                    break;
                }
                default: { // 0x0B: vasub
                    if (sewBytes < 8) {
                        long d = aS - bS;
                        long sh = d >> 1;
                        res = sh + vxrmRoundBits(sh & 1L, d & 1L, false, vxrm);
                    } else {
                        long diff = aS - bS;
                        long sign64 = (aS < bS) ? 1L : 0L;
                        long sh = (sign64 << 63) | (diff >>> 1);
                        res = sh + vxrmRoundBits(sh & 1L, diff & 1L, false, vxrm);
                    }
                    break;
                }
            }
            setBufElem(out, i, sewBytes, res);
        }
        commitVregGroup(vd, nreg, out);
        csrs.setVstartRaw(0L);
        csrs.markVectorDirty();
    }

    private static final int[] VFRSQRT7_TABLE = {
        52, 51, 50, 48, 47, 46, 44, 43, 42, 41, 40, 39, 38, 36, 35, 34,
        33, 32, 31, 30, 30, 29, 28, 27, 26, 25, 24, 23, 23, 22, 21, 20,
        19, 19, 18, 17, 16, 16, 15, 14, 14, 13, 12, 12, 11, 10, 10, 9,
        9, 8, 7, 7, 6, 6, 5, 4, 4, 3, 3, 2, 2, 1, 1, 0,
        127, 125, 123, 121, 119, 118, 116, 114, 113, 111, 109, 108, 106, 105, 103, 102,
        100, 99, 97, 96, 95, 93, 92, 91, 90, 88, 87, 86, 85, 84, 83, 82,
        80, 79, 78, 77, 76, 75, 74, 73, 72, 71, 70, 70, 69, 68, 67, 66,
        65, 64, 63, 63, 62, 61, 60, 59, 59, 58, 57, 56, 56, 55, 54, 53
    };

    private static final int[] VFREC7_TABLE = {
        127, 125, 123, 121, 119, 117, 116, 114, 112, 110, 109, 107, 105, 104, 102, 100,
        99, 97, 96, 94, 93, 91, 90, 88, 87, 85, 84, 83, 81, 80, 79, 77,
        76, 75, 74, 72, 71, 70, 69, 68, 66, 65, 64, 63, 62, 61, 60, 59,
        58, 57, 56, 55, 54, 53, 52, 51, 50, 49, 48, 47, 46, 45, 44, 43,
        42, 41, 40, 40, 39, 38, 37, 36, 35, 35, 34, 33, 32, 31, 31, 30,
        29, 28, 28, 27, 26, 25, 25, 24, 23, 23, 22, 21, 21, 20, 19, 19,
        18, 17, 17, 16, 15, 15, 14, 14, 13, 12, 12, 11, 11, 10, 9, 9,
        8, 8, 7, 7, 6, 5, 5, 4, 4, 3, 3, 2, 2, 1, 1, 0
    };

    private static int rsqrt7F32(int bits, CsrFile csrs) {
        int sign = bits >>> 31;
        int expRaw = (bits >>> 23) & 0xFF;
        int frac = bits & 0x7F_FFFF;
        if (expRaw == 0xFF) {
            if (frac != 0) {
                if (FpUnit.isSignalingNanF(bits)) {
                    csrs.accrueFflags(FpUnit.FLAG_NV);
                }
                return FpUnit.CANONICAL_NAN_F;
            }
            if (sign != 0) {
                csrs.accrueFflags(FpUnit.FLAG_NV);
                return FpUnit.CANONICAL_NAN_F;
            }
            return 0;
        }
        if (expRaw == 0 && frac == 0) {
            csrs.accrueFflags(FpUnit.FLAG_DZ);
            return (sign << 31) | 0x7F80_0000;
        }
        if (sign != 0) {
            csrs.accrueFflags(FpUnit.FLAG_NV);
            return FpUnit.CANONICAL_NAN_F;
        }
        int exp = expRaw;
        int sig = frac;
        if (expRaw == 0) {
            exp = 1;
            while ((sig & 0x0080_0000) == 0) {
                sig <<= 1;
                exp--;
            }
            sig &= 0x7F_FFFF;
        }
        int idx = ((exp & 1) << 6) | (sig >>> 17);
        int outExp = (3 * 127 - 1 - exp) >> 1;
        int outSig = VFRSQRT7_TABLE[idx] << 16;
        return (outExp << 23) | outSig;
    }

    private static long rsqrt7F64(long bits, CsrFile csrs) {
        long sign = bits >>> 63;
        int expRaw = (int) ((bits >>> 52) & 0x7FFL);
        long frac = bits & 0x000F_FFFF_FFFF_FFFFL;
        if (expRaw == 0x7FF) {
            if (frac != 0L) {
                if (FpUnit.isSignalingNanD(bits)) {
                    csrs.accrueFflags(FpUnit.FLAG_NV);
                }
                return FpUnit.CANONICAL_NAN_D;
            }
            if (sign != 0L) {
                csrs.accrueFflags(FpUnit.FLAG_NV);
                return FpUnit.CANONICAL_NAN_D;
            }
            return 0L;
        }
        if (expRaw == 0 && frac == 0L) {
            csrs.accrueFflags(FpUnit.FLAG_DZ);
            return (sign << 63) | 0x7FF0_0000_0000_0000L;
        }
        if (sign != 0L) {
            csrs.accrueFflags(FpUnit.FLAG_NV);
            return FpUnit.CANONICAL_NAN_D;
        }
        int exp = expRaw;
        long sig = frac;
        if (expRaw == 0) {
            exp = 1;
            while ((sig & 0x0010_0000_0000_0000L) == 0L) {
                sig <<= 1;
                exp--;
            }
            sig &= 0x000F_FFFF_FFFF_FFFFL;
        }
        int idx = ((exp & 1) << 6) | (int) (sig >>> 46);
        long outExp = (3 * 1023 - 1 - exp) >> 1;
        long outSig = ((long) VFRSQRT7_TABLE[idx]) << 45;
        return (outExp << 52) | outSig;
    }

    private static int rec7F32(int bits, int rm, CsrFile csrs) {
        int sign = bits >>> 31;
        int expRaw = (bits >>> 23) & 0xFF;
        int frac = bits & 0x7F_FFFF;
        if (expRaw == 0xFF) {
            if (frac != 0) {
                if (FpUnit.isSignalingNanF(bits)) {
                    csrs.accrueFflags(FpUnit.FLAG_NV);
                }
                return FpUnit.CANONICAL_NAN_F;
            }
            return sign << 31;
        }
        if (expRaw == 0 && frac == 0) {
            csrs.accrueFflags(FpUnit.FLAG_DZ);
            return (sign << 31) | 0x7F80_0000;
        }
        int exp = expRaw;
        int sig = frac;
        if (expRaw == 0) {
            exp = 1;
            while ((sig & 0x0080_0000) == 0) {
                sig <<= 1;
                exp--;
            }
            sig &= 0x7F_FFFF;
        }
        int outExp = 2 * 127 - 1 - exp;
        if (outExp >= 255) {
            csrs.accrueFflags(FpUnit.FLAG_OF | FpUnit.FLAG_NX);
            boolean clampMax = (rm == 1) || (rm == 2 && sign == 0) || (rm == 3 && sign != 0);
            return (sign << 31) | (clampMax ? 0x7F7F_FFFF : 0x7F80_0000);
        }
        int t = VFREC7_TABLE[sig >>> 16];
        if (outExp <= 0) {
            int shiftSub = (outExp == 0) ? 15 : 14;
            return (sign << 31) | ((0x80 | t) << shiftSub);
        }
        return (sign << 31) | (outExp << 23) | (t << 16);
    }

    private static long rec7F64(long bits, int rm, CsrFile csrs) {
        long sign = bits >>> 63;
        int expRaw = (int) ((bits >>> 52) & 0x7FFL);
        long frac = bits & 0x000F_FFFF_FFFF_FFFFL;
        if (expRaw == 0x7FF) {
            if (frac != 0L) {
                if (FpUnit.isSignalingNanD(bits)) {
                    csrs.accrueFflags(FpUnit.FLAG_NV);
                }
                return FpUnit.CANONICAL_NAN_D;
            }
            return sign << 63;
        }
        if (expRaw == 0 && frac == 0L) {
            csrs.accrueFflags(FpUnit.FLAG_DZ);
            return (sign << 63) | 0x7FF0_0000_0000_0000L;
        }
        int exp = expRaw;
        long sig = frac;
        if (expRaw == 0) {
            exp = 1;
            while ((sig & 0x0010_0000_0000_0000L) == 0L) {
                sig <<= 1;
                exp--;
            }
            sig &= 0x000F_FFFF_FFFF_FFFFL;
        }
        int outExp = 2 * 1023 - 1 - exp;
        if (outExp >= 2047) {
            csrs.accrueFflags(FpUnit.FLAG_OF | FpUnit.FLAG_NX);
            boolean clampMax = (rm == 1) || (rm == 2 && sign == 0L) || (rm == 3 && sign != 0L);
            return (sign << 63) | (clampMax ? 0x7FEF_FFFF_FFFF_FFFFL : 0x7FF0_0000_0000_0000L);
        }
        long t = VFREC7_TABLE[(int) (sig >>> 45)];
        if (outExp <= 0) {
            int shiftSub = (outExp == 0) ? 44 : 43;
            return (sign << 63) | ((0x80L | t) << shiftSub);
        }
        return (sign << 63) | (((long) outExp) << 52) | (t << 45);
    }

    private static int cvtRodF64ToF32(long bits, CsrFile csrs) {
        int sign = (int) (bits >>> 63);
        int expD = (int) ((bits >>> 52) & 0x7FFL);
        long fracD = bits & 0x000F_FFFF_FFFF_FFFFL;
        if (expD == 0x7FF) {
            if (fracD != 0L) {
                if (FpUnit.isSignalingNanD(bits)) {
                    csrs.accrueFflags(FpUnit.FLAG_NV);
                }
                return FpUnit.CANONICAL_NAN_F;
            }
            return (sign << 31) | 0x7F80_0000;
        }
        if (expD == 0 && fracD == 0L) {
            return sign << 31;
        }
        if (expD == 0) {
            csrs.accrueFflags(FpUnit.FLAG_UF | FpUnit.FLAG_NX);
            return (sign << 31) | 1;
        }
        int e = expD - 1023;
        if (e >= 128) {
            csrs.accrueFflags(FpUnit.FLAG_OF | FpUnit.FLAG_NX);
            return (sign << 31) | 0x7F7F_FFFF;
        }
        if (e >= -126) {
            int outExp = e + 127;
            int top23 = (int) (fracD >>> 29);
            if ((fracD & 0x1FFF_FFFFL) != 0L) {
                csrs.accrueFflags(FpUnit.FLAG_NX);
                top23 |= 1;
            }
            return (sign << 31) | (outExp << 23) | top23;
        }
        if (e >= -149) {
            int shift = (-126 - e) + 29;
            long sig53 = 0x0010_0000_0000_0000L | fracD;
            int sub = (int) (sig53 >>> shift);
            if ((sig53 & ((1L << shift) - 1L)) != 0L) {
                csrs.accrueFflags(FpUnit.FLAG_UF | FpUnit.FLAG_NX);
                sub |= 1;
            }
            return (sign << 31) | sub;
        }
        csrs.accrueFflags(FpUnit.FLAG_UF | FpUnit.FLAG_NX);
        return (sign << 31) | 1;
    }

    private static long cvtFpToInt(double v, int dstBytes, boolean isSigned, int rm, CsrFile csrs) {
        if (dstBytes == 2) {
            if (isSigned) {
                if (Double.isNaN(v)) {
                    csrs.accrueFflags(FpUnit.FLAG_NV);
                    return 0x7FFFL;
                }
                double r = FpUnit.roundToIntegral(v, rm);
                if (r >= 32768.0) {
                    csrs.accrueFflags(FpUnit.FLAG_NV);
                    return 0x7FFFL;
                }
                if (r < -32768.0) {
                    csrs.accrueFflags(FpUnit.FLAG_NV);
                    return 0x8000L;
                }
                if (r != v) {
                    csrs.accrueFflags(FpUnit.FLAG_NX);
                }
                return ((short) r) & 0xFFFFL;
            }
            if (Double.isNaN(v)) {
                csrs.accrueFflags(FpUnit.FLAG_NV);
                return 0xFFFFL;
            }
            double r = FpUnit.roundToIntegral(v, rm);
            if (r >= 65536.0) {
                csrs.accrueFflags(FpUnit.FLAG_NV);
                return 0xFFFFL;
            }
            if (r < 0.0) {
                csrs.accrueFflags(FpUnit.FLAG_NV);
                return 0L;
            }
            if (r != v) {
                csrs.accrueFflags(FpUnit.FLAG_NX);
            }
            return ((int) r) & 0xFFFFL;
        }
        if (dstBytes == 4) {
            if (isSigned) {
                if (Double.isNaN(v)) {
                    csrs.accrueFflags(FpUnit.FLAG_NV);
                    return Integer.MAX_VALUE & 0xFFFF_FFFFL;
                }
                double r = FpUnit.roundToIntegral(v, rm);
                if (r >= 2147483648.0) {
                    csrs.accrueFflags(FpUnit.FLAG_NV);
                    return Integer.MAX_VALUE & 0xFFFF_FFFFL;
                }
                if (r < -2147483648.0) {
                    csrs.accrueFflags(FpUnit.FLAG_NV);
                    return Integer.MIN_VALUE & 0xFFFF_FFFFL;
                }
                if (r != v) {
                    csrs.accrueFflags(FpUnit.FLAG_NX);
                }
                return ((int) r) & 0xFFFF_FFFFL;
            }
            if (Double.isNaN(v)) {
                csrs.accrueFflags(FpUnit.FLAG_NV);
                return 0xFFFF_FFFFL;
            }
            double r = FpUnit.roundToIntegral(v, rm);
            if (r >= 4294967296.0) {
                csrs.accrueFflags(FpUnit.FLAG_NV);
                return 0xFFFF_FFFFL;
            }
            if (r < 0.0) {
                csrs.accrueFflags(FpUnit.FLAG_NV);
                return 0L;
            }
            if (r != v) {
                csrs.accrueFflags(FpUnit.FLAG_NX);
            }
            return ((long) r) & 0xFFFF_FFFFL;
        }
        if (isSigned) {
            if (Double.isNaN(v)) {
                csrs.accrueFflags(FpUnit.FLAG_NV);
                return Long.MAX_VALUE;
            }
            double r = FpUnit.roundToIntegral(v, rm);
            if (r >= 9223372036854775808.0) {
                csrs.accrueFflags(FpUnit.FLAG_NV);
                return Long.MAX_VALUE;
            }
            if (r < -9223372036854775808.0) {
                csrs.accrueFflags(FpUnit.FLAG_NV);
                return Long.MIN_VALUE;
            }
            if (r != v) {
                csrs.accrueFflags(FpUnit.FLAG_NX);
            }
            return (long) r;
        }
        if (Double.isNaN(v)) {
            csrs.accrueFflags(FpUnit.FLAG_NV);
            return -1L;
        }
        double r = FpUnit.roundToIntegral(v, rm);
        if (r >= 18446744073709551616.0) {
            csrs.accrueFflags(FpUnit.FLAG_NV);
            return -1L;
        }
        if (r < 0.0) {
            csrs.accrueFflags(FpUnit.FLAG_NV);
            return 0L;
        }
        if (r != v) {
            csrs.accrueFflags(FpUnit.FLAG_NX);
        }
        if (r >= 9223372036854775808.0) {
            return ((long) (r - 9223372036854775808.0)) | Long.MIN_VALUE;
        }
        return (long) r;
    }

    private void executeOpF(int insn, boolean isVf, int f6, boolean vm, int vd, int rs1, int vs2, int sewShift,
        int sewBytes, int lmulSigned, int nreg, int vl, int vstart, RiscVCpu cpu, CsrFile csrs, long pc)
        throws TrapException {
        if (!csrs.isFpEnabled()) {
            throw illegal(insn, pc);
        }
        FpUnit fpu = cpu.getFpUnit();
        int frm = csrs.getFrm();

        // 1. vfmv.f.s (OPFVV f6=0x10) & vfmv.s.f (OPFVF f6=0x10)
        if (f6 == 0x10) {
            if (sewShift != 2 && sewShift != 3) {
                throw illegal(insn, pc);
            }
            if (!isVf) {
                if (!vm || rs1 != 0) {
                    throw illegal(insn, pc);
                }
                if (sewShift == 2) {
                    fpu.setRawReg(vd, FpUnit.boxFloatBits((int) getElemUnsigned(vs2, 0, 4)));
                } else {
                    fpu.setRawReg(vd, getElemUnsigned(vs2, 0, 8));
                }
                csrs.setVstartRaw(0L);
                csrs.markFpDirty();
                csrs.markVectorDirty();
                return;
            }
            if (!vm || vs2 != 0) {
                throw illegal(insn, pc);
            }
            if (vl > 0 && vstart == 0) {
                long val = (sewShift == 2) ? (FpUnit.unboxFloatBits(fpu.getRawReg(rs1)) & 0xFFFF_FFFFL)
                    : fpu.getRawReg(rs1);
                setElem(vd, 0, sewBytes, val);
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // 2. FP Reductions (OPFVV only): vfred{u,o}sum, vfred{min,max}, vfwred{u,o}sum
        if (!isVf && (f6 == 0x01 || f6 == 0x03 || f6 == 0x05 || f6 == 0x07 || f6 == 0x31 || f6 == 0x33)) {
            boolean isWide = (f6 == 0x31 || f6 == 0x33);
            boolean usesFrm = (f6 == 0x01 || f6 == 0x03 || isWide);
            if (usesFrm && frm > 4) {
                throw illegal(insn, pc);
            }
            if (isWide ? (sewShift != 2) : (sewShift != 2 && sewShift != 3)) {
                throw illegal(insn, pc);
            }
            if (vstart != 0 || !isAlignedGroup(vs2, nreg)) {
                throw illegal(insn, pc);
            }
            if (vl > 0) {
                int dstBytes = isWide ? 8 : sewBytes;
                long acc = getElemUnsigned(rs1, 0, dstBytes);
                for (int i = 0; i < vl; i++) {
                    if (!vm && !getMaskBit(0, i)) {
                        continue;
                    }
                    if (isWide) {
                        int eBits = (int) getElemUnsigned(vs2, i, 4);
                        if (FpUnit.isSignalingNanF(eBits)) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        }
                        long eDBits = FpUnit.canonicalDoubleBits((double) Float.intBitsToFloat(eBits));
                        double aD = Double.longBitsToDouble(acc);
                        double eD = Double.longBitsToDouble(eDBits);
                        FpUnit.checkAddSubFlagsD(acc, eDBits, aD, eD, false, csrs);
                        acc = FpUnit.canonicalDoubleBits(FpUnit.addDouble(aD, eD, frm));
                    } else if (sewShift == 2) {
                        int aBits = (int) acc;
                        int bBits = (int) getElemUnsigned(vs2, i, 4);
                        if (f6 == 0x05 || f6 == 0x07) {
                            acc = FpUnit.minMaxF(aBits, bBits, f6 == 0x07, csrs) & 0xFFFF_FFFFL;
                        } else {
                            float aF = Float.intBitsToFloat(aBits);
                            float bF = Float.intBitsToFloat(bBits);
                            FpUnit.checkAddSubFlagsF(aBits, bBits, aF, bF, false, csrs);
                            acc = FpUnit.canonicalFloatBits(FpUnit.addFloat(aF, bF, frm)) & 0xFFFF_FFFFL;
                        }
                    } else {
                        long bBits = getElemUnsigned(vs2, i, 8);
                        if (f6 == 0x05 || f6 == 0x07) {
                            acc = FpUnit.minMaxD(acc, bBits, f6 == 0x07, csrs);
                        } else {
                            double aD = Double.longBitsToDouble(acc);
                            double bD = Double.longBitsToDouble(bBits);
                            FpUnit.checkAddSubFlagsD(acc, bBits, aD, bD, false, csrs);
                            acc = FpUnit.canonicalDoubleBits(FpUnit.addDouble(aD, bD, frm));
                        }
                    }
                }
                setElem(vd, 0, dstBytes, acc);
            }
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // 3. VFUNARY0 (OPFVV f6=0x12)
        if (!isVf && f6 == 0x12) {
            if (rs1 <= 7) {
                if (rs1 == 4 || rs1 == 5 || (sewShift != 2 && sewShift != 3)) {
                    throw illegal(insn, pc);
                }
                boolean isRtz = (rs1 == 6 || rs1 == 7);
                if (!isRtz && frm > 4) {
                    throw illegal(insn, pc);
                }
                if (!isAlignedGroup(vd, nreg) || !isAlignedGroup(vs2, nreg) || (!vm && vd == 0)) {
                    throw illegal(insn, pc);
                }
                int rm = isRtz ? 1 : frm;
                long[] out = copyVregGroup(vd, nreg);
                for (int i = vstart; i < vl; i++) {
                    if (!vm && !getMaskBit(0, i)) {
                        continue;
                    }
                    long res;
                    if (rs1 == 0 || rs1 == 1 || rs1 == 6 || rs1 == 7) {
                        boolean isSigned = (rs1 == 1 || rs1 == 7);
                        double v = (sewShift == 2) ? (double) Float.intBitsToFloat((int) getElemUnsigned(vs2, i, 4))
                            : Double.longBitsToDouble(getElemUnsigned(vs2, i, 8));
                        res = cvtFpToInt(v, sewBytes, isSigned, rm, csrs);
                    } else if (rs1 == 2) {
                        long u = getElemUnsigned(vs2, i, sewBytes);
                        res = (sewShift == 2) ? (FpUnit.canonicalFloatBits((float) (u & 0xFFFF_FFFFL)) & 0xFFFF_FFFFL)
                            : FpUnit.canonicalDoubleBits(FpUnit.unsignedLongToDouble(u));
                    } else {
                        long s = getElemSigned(vs2, i, sewBytes);
                        res = (sewShift == 2) ? (FpUnit.canonicalFloatBits((float) ((int) s)) & 0xFFFF_FFFFL)
                            : FpUnit.canonicalDoubleBits((double) s);
                    }
                    setBufElem(out, i, sewBytes, res);
                }
                commitVregGroup(vd, nreg, out);
                csrs.setVstartRaw(0L);
                csrs.markVectorDirty();
                return;
            }
            if (rs1 <= 15) {
                if (rs1 == 13) {
                    throw illegal(insn, pc);
                }
                boolean intToFp = (rs1 == 10 || rs1 == 11);
                if (intToFp ? (sewShift != 1 && sewShift != 2) : (sewShift != 2)) {
                    throw illegal(insn, pc);
                }
                int wideLmul = lmulSigned + 1;
                if (wideLmul > 3) {
                    throw illegal(insn, pc);
                }
                int wideNreg = (wideLmul > 0) ? (1 << wideLmul) : 1;
                int wideBytes = sewBytes << 1;
                boolean usesFrm = (rs1 == 8 || rs1 == 9);
                if (usesFrm && frm > 4) {
                    throw illegal(insn, pc);
                }
                if (!isAlignedGroup(vd, wideNreg) || !isAlignedGroup(vs2, nreg) || (!vm && vd == 0)) {
                    throw illegal(insn, pc);
                }
                int rm = (rs1 == 14 || rs1 == 15) ? 1 : frm;
                long[] out = copyVregGroup(vd, wideNreg);
                for (int i = vstart; i < vl; i++) {
                    if (!vm && !getMaskBit(0, i)) {
                        continue;
                    }
                    long res;
                    if (rs1 == 8 || rs1 == 9 || rs1 == 14 || rs1 == 15) {
                        boolean isSigned = (rs1 == 9 || rs1 == 15);
                        double v = (double) Float.intBitsToFloat((int) getElemUnsigned(vs2, i, 4));
                        res = cvtFpToInt(v, 8, isSigned, rm, csrs);
                    } else if (rs1 == 10) {
                        long u = getElemUnsigned(vs2, i, sewBytes);
                        res = (sewShift == 1) ? (FpUnit.canonicalFloatBits((float) u) & 0xFFFF_FFFFL)
                            : FpUnit.canonicalDoubleBits((double) u);
                    } else if (rs1 == 11) {
                        long s = getElemSigned(vs2, i, sewBytes);
                        res = (sewShift == 1) ? (FpUnit.canonicalFloatBits((float) s) & 0xFFFF_FFFFL)
                            : FpUnit.canonicalDoubleBits((double) s);
                    } else {
                        int aBits = (int) getElemUnsigned(vs2, i, 4);
                        if (FpUnit.isSignalingNanF(aBits)) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        }
                        res = FpUnit.canonicalDoubleBits((double) Float.intBitsToFloat(aBits));
                    }
                    setBufElem(out, i, wideBytes, res);
                }
                commitVregGroup(vd, wideNreg, out);
                csrs.setVstartRaw(0L);
                csrs.markVectorDirty();
                return;
            }
            if (rs1 <= 23) {
                boolean fpToInt = (rs1 == 16 || rs1 == 17 || rs1 == 22 || rs1 == 23);
                if (fpToInt ? (sewShift != 1 && sewShift != 2) : (sewShift != 2)) {
                    throw illegal(insn, pc);
                }
                int wideLmul = lmulSigned + 1;
                if (wideLmul > 3) {
                    throw illegal(insn, pc);
                }
                int wideNreg = (wideLmul > 0) ? (1 << wideLmul) : 1;
                boolean usesFrm = (rs1 == 16 || rs1 == 17 || rs1 == 18 || rs1 == 19 || rs1 == 20);
                if (usesFrm && frm > 4) {
                    throw illegal(insn, pc);
                }
                if (!isAlignedGroup(vd, nreg) || !isAlignedGroup(vs2, wideNreg) || (!vm && vd == 0)) {
                    throw illegal(insn, pc);
                }
                int rm = (rs1 == 22 || rs1 == 23) ? 1 : frm;
                long[] out = copyVregGroup(vd, nreg);
                for (int i = vstart; i < vl; i++) {
                    if (!vm && !getMaskBit(0, i)) {
                        continue;
                    }
                    long res;
                    if (fpToInt) {
                        boolean isSigned = (rs1 == 17 || rs1 == 23);
                        double v = (sewShift == 1) ? (double) Float.intBitsToFloat((int) getElemUnsigned(vs2, i, 4))
                            : Double.longBitsToDouble(getElemUnsigned(vs2, i, 8));
                        res = cvtFpToInt(v, sewBytes, isSigned, rm, csrs);
                    } else if (rs1 == 18) {
                        res = FpUnit.canonicalFloatBits(FpUnit.unsignedLongToFloat(getElemUnsigned(vs2, i, 8)))
                            & 0xFFFF_FFFFL;
                    } else if (rs1 == 19) {
                        res = FpUnit.canonicalFloatBits((float) getElemSigned(vs2, i, 8)) & 0xFFFF_FFFFL;
                    } else if (rs1 == 20) {
                        long aBits = getElemUnsigned(vs2, i, 8);
                        if (FpUnit.isSignalingNanD(aBits)) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        }
                        res = FpUnit.canonicalFloatBits((float) Double.longBitsToDouble(aBits)) & 0xFFFF_FFFFL;
                    } else {
                        res = cvtRodF64ToF32(getElemUnsigned(vs2, i, 8), csrs) & 0xFFFF_FFFFL;
                    }
                    setBufElem(out, i, sewBytes, res);
                }
                commitVregGroup(vd, nreg, out);
                csrs.setVstartRaw(0L);
                csrs.markVectorDirty();
                return;
            }
            throw illegal(insn, pc);
        }

        // 4. VFUNARY1 (OPFVV f6=0x13): vfsqrt.v (0), vfrsqrt7.v (4), vfrec7.v (5), vfclass.v (16)
        if (!isVf && f6 == 0x13) {
            if (rs1 != 0 && rs1 != 4 && rs1 != 5 && rs1 != 16) {
                throw illegal(insn, pc);
            }
            if (sewShift != 2 && sewShift != 3) {
                throw illegal(insn, pc);
            }
            if ((rs1 == 0 || rs1 == 5) && frm > 4) {
                throw illegal(insn, pc);
            }
            if (!isAlignedGroup(vd, nreg) || !isAlignedGroup(vs2, nreg) || (!vm && vd == 0)) {
                throw illegal(insn, pc);
            }
            long[] out = copyVregGroup(vd, nreg);
            for (int i = vstart; i < vl; i++) {
                if (!vm && !getMaskBit(0, i)) {
                    continue;
                }
                long res;
                if (sewShift == 2) {
                    int aBits = (int) getElemUnsigned(vs2, i, 4);
                    if (rs1 == 0) {
                        float a = Float.intBitsToFloat(aBits);
                        if (FpUnit.isSignalingNanF(aBits) || a < 0.0f) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        }
                        float r = (aBits == FpUnit.SIGN_MASK_F) ? -0.0f : (float) Math.sqrt(a);
                        res = FpUnit.canonicalFloatBits(r) & 0xFFFF_FFFFL;
                    } else if (rs1 == 4) {
                        res = rsqrt7F32(aBits, csrs) & 0xFFFF_FFFFL;
                    } else if (rs1 == 5) {
                        res = rec7F32(aBits, frm, csrs) & 0xFFFF_FFFFL;
                    } else {
                        res = FpUnit.classifyFloat(aBits);
                    }
                } else {
                    long aBits = getElemUnsigned(vs2, i, 8);
                    if (rs1 == 0) {
                        double a = Double.longBitsToDouble(aBits);
                        if (FpUnit.isSignalingNanD(aBits) || a < 0.0) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        }
                        double r = (aBits == FpUnit.SIGN_MASK_D) ? -0.0 : Math.sqrt(a);
                        res = FpUnit.canonicalDoubleBits(r);
                    } else if (rs1 == 4) {
                        res = rsqrt7F64(aBits, csrs);
                    } else if (rs1 == 5) {
                        res = rec7F64(aBits, frm, csrs);
                    } else {
                        res = FpUnit.classifyDouble(aBits);
                    }
                }
                setBufElem(out, i, sewBytes, res);
            }
            commitVregGroup(vd, nreg, out);
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // 5. FP Comparisons
        if (f6 == 0x18 || f6 == 0x19 || f6 == 0x1B || f6 == 0x1C || f6 == 0x1D || f6 == 0x1F) {
            if ((f6 == 0x1D || f6 == 0x1F) && !isVf) {
                throw illegal(insn, pc);
            }
            if (sewShift != 2 && sewShift != 3) {
                throw illegal(insn, pc);
            }
            if (!isAlignedGroup(vs2, nreg) || (!isVf && !isAlignedGroup(rs1, nreg))) {
                throw illegal(insn, pc);
            }
            long fScalar = isVf
                ? ((sewShift == 2) ? (FpUnit.unboxFloatBits(fpu.getRawReg(rs1)) & 0xFFFF_FFFFL) : fpu.getRawReg(rs1))
                : 0L;
            long[] dstMask = new long[] { vregs[vd << 1], vregs[(vd << 1) + 1] };
            for (int i = vstart; i < vl; i++) {
                if (!vm && !getMaskBit(0, i)) {
                    continue;
                }
                boolean bit;
                if (sewShift == 2) {
                    int aBits = (int) getElemUnsigned(vs2, i, 4);
                    int bBits = isVf ? (int) fScalar : (int) getElemUnsigned(rs1, i, 4);
                    float a = Float.intBitsToFloat(aBits);
                    float b = Float.intBitsToFloat(bBits);
                    boolean aNan = Float.isNaN(a);
                    boolean bNan = Float.isNaN(b);
                    if (f6 == 0x18 || f6 == 0x1C) {
                        if (FpUnit.isSignalingNanF(aBits) || FpUnit.isSignalingNanF(bBits)) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        }
                        bit = (f6 == 0x18) ? (!aNan && !bNan && a == b) : (aNan || bNan || a != b);
                    } else if (aNan || bNan) {
                        csrs.accrueFflags(FpUnit.FLAG_NV);
                        bit = false;
                    } else if (f6 == 0x19) {
                        bit = (a <= b);
                    } else if (f6 == 0x1B) {
                        bit = (a < b);
                    } else if (f6 == 0x1D) {
                        bit = (a > b);
                    } else {
                        bit = (a >= b);
                    }
                } else {
                    long aBits = getElemUnsigned(vs2, i, 8);
                    long bBits = isVf ? fScalar : getElemUnsigned(rs1, i, 8);
                    double a = Double.longBitsToDouble(aBits);
                    double b = Double.longBitsToDouble(bBits);
                    boolean aNan = Double.isNaN(a);
                    boolean bNan = Double.isNaN(b);
                    if (f6 == 0x18 || f6 == 0x1C) {
                        if (FpUnit.isSignalingNanD(aBits) || FpUnit.isSignalingNanD(bBits)) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        }
                        bit = (f6 == 0x18) ? (!aNan && !bNan && a == b) : (aNan || bNan || a != b);
                    } else if (aNan || bNan) {
                        csrs.accrueFflags(FpUnit.FLAG_NV);
                        bit = false;
                    } else if (f6 == 0x19) {
                        bit = (a <= b);
                    } else if (f6 == 0x1B) {
                        bit = (a < b);
                    } else if (f6 == 0x1D) {
                        bit = (a > b);
                    } else {
                        bit = (a >= b);
                    }
                }
                setMaskBit(dstMask, i, bit);
            }
            vregs[vd << 1] = dstMask[0];
            vregs[(vd << 1) + 1] = dstMask[1];
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // 6. vfmerge.vfm (vm=0) & vfmv.v.f (vm=1, vs2=0)
        if (isVf && f6 == 0x17) {
            if (sewShift != 2 && sewShift != 3) {
                throw illegal(insn, pc);
            }
            if (!isAlignedGroup(vd, nreg) || (!vm && vd == 0)) {
                throw illegal(insn, pc);
            }
            long fScalar = (sewShift == 2) ? (FpUnit.unboxFloatBits(fpu.getRawReg(rs1)) & 0xFFFF_FFFFL)
                : fpu.getRawReg(rs1);
            long[] out;
            if (vm) {
                if (vs2 != 0) {
                    throw illegal(insn, pc);
                }
                out = copyVregGroup(vd, nreg);
                for (int i = vstart; i < vl; i++) {
                    setBufElem(out, i, sewBytes, fScalar);
                }
            } else {
                if (!isAlignedGroup(vs2, nreg)) {
                    throw illegal(insn, pc);
                }
                out = copyVregGroup(vd, nreg);
                for (int i = vstart; i < vl; i++) {
                    long val = getMaskBit(0, i) ? fScalar : getElemUnsigned(vs2, i, sewBytes);
                    setBufElem(out, i, sewBytes, val);
                }
            }
            commitVregGroup(vd, nreg, out);
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // 7. vfslide1up.vf (0x0E) & vfslide1down.vf (0x0F)
        if (isVf && (f6 == 0x0E || f6 == 0x0F)) {
            if (sewShift != 2 && sewShift != 3) {
                throw illegal(insn, pc);
            }
            if (!isAlignedGroup(vd, nreg) || !isAlignedGroup(vs2, nreg) || (!vm && vd == 0)) {
                throw illegal(insn, pc);
            }
            long fScalar = (sewShift == 2) ? (FpUnit.unboxFloatBits(fpu.getRawReg(rs1)) & 0xFFFF_FFFFL)
                : fpu.getRawReg(rs1);
            long[] out = copyVregGroup(vd, nreg);
            for (int i = vstart; i < vl; i++) {
                if (!vm && !getMaskBit(0, i)) {
                    continue;
                }
                long val = (f6 == 0x0E) ? ((i == 0) ? fScalar : getElemUnsigned(vs2, i - 1, sewBytes))
                    : ((i == vl - 1) ? fScalar : getElemUnsigned(vs2, i + 1, sewBytes));
                setBufElem(out, i, sewBytes, val);
            }
            commitVregGroup(vd, nreg, out);
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // 8. Widening FP Arithmetic & FMA
        if (f6 == 0x30 || f6 == 0x32 || f6 == 0x34 || f6 == 0x36 || f6 == 0x38 || (f6 >= 0x3C && f6 <= 0x3F)) {
            if (sewShift != 2 || frm > 4) {
                throw illegal(insn, pc);
            }
            int wideLmul = lmulSigned + 1;
            if (wideLmul > 3) {
                throw illegal(insn, pc);
            }
            int wideNreg = (wideLmul > 0) ? (1 << wideLmul) : 1;
            boolean vs2Wide = (f6 == 0x34 || f6 == 0x36);
            int vs2Nreg = vs2Wide ? wideNreg : nreg;
            if (!isAlignedGroup(vd, wideNreg) || !isAlignedGroup(vs2, vs2Nreg) || (!isVf && !isAlignedGroup(rs1, nreg))
                || (!vm && vd == 0)) {
                throw illegal(insn, pc);
            }
            int fScalarBits = isVf ? FpUnit.unboxFloatBits(fpu.getRawReg(rs1)) : 0;
            long[] out = copyVregGroup(vd, wideNreg);
            for (int i = vstart; i < vl; i++) {
                if (!vm && !getMaskBit(0, i)) {
                    continue;
                }
                int op1F32 = isVf ? fScalarBits : (int) getElemUnsigned(rs1, i, 4);
                if (FpUnit.isSignalingNanF(op1F32)) {
                    csrs.accrueFflags(FpUnit.FLAG_NV);
                }
                long op1DBits = FpUnit.canonicalDoubleBits((double) Float.intBitsToFloat(op1F32));

                long vs2DBits;
                if (vs2Wide) {
                    vs2DBits = getElemUnsigned(vs2, i, 8);
                } else {
                    int vs2F32 = (int) getElemUnsigned(vs2, i, 4);
                    if (FpUnit.isSignalingNanF(vs2F32)) {
                        csrs.accrueFflags(FpUnit.FLAG_NV);
                    }
                    vs2DBits = FpUnit.canonicalDoubleBits((double) Float.intBitsToFloat(vs2F32));
                }
                double vs2D = Double.longBitsToDouble(vs2DBits);
                double op1D = Double.longBitsToDouble(op1DBits);
                long res;
                if (f6 == 0x30 || f6 == 0x34) {
                    FpUnit.checkAddSubFlagsD(vs2DBits, op1DBits, vs2D, op1D, false, csrs);
                    res = FpUnit.canonicalDoubleBits(FpUnit.addDouble(vs2D, op1D, frm));
                } else if (f6 == 0x32 || f6 == 0x36) {
                    FpUnit.checkAddSubFlagsD(vs2DBits, op1DBits, vs2D, op1D, true, csrs);
                    res = FpUnit
                        .canonicalDoubleBits(FpUnit.addDouble(vs2D, Double.longBitsToDouble(op1DBits ^ FpUnit.SIGN_MASK_D), frm));
                } else if (f6 == 0x38) {
                    if ((Double.isInfinite(vs2D) && op1D == 0.0) || (vs2D == 0.0 && Double.isInfinite(op1D))) {
                        csrs.accrueFflags(FpUnit.FLAG_NV);
                    }
                    res = FpUnit.canonicalDoubleBits(vs2D * op1D);
                } else {
                    long vdDBits = getElemUnsigned(vd, i, 8);
                    if (FpUnit.isSignalingNanD(vdDBits)) {
                        csrs.accrueFflags(FpUnit.FLAG_NV);
                    }
                    boolean negProd = (f6 & 1) != 0;
                    boolean negAdd = (((f6 >>> 1) & 1) ^ (f6 & 1)) != 0;
                    double aF = Double.longBitsToDouble(negProd ? (op1DBits ^ FpUnit.SIGN_MASK_D) : op1DBits);
                    double cF = Double.longBitsToDouble(negAdd ? (vdDBits ^ FpUnit.SIGN_MASK_D) : vdDBits);
                    res = FpUnit.canonicalDoubleBits(FpUnit.fmaDouble(aF, vs2D, cF, frm, csrs));
                }
                setBufElem(out, i, 8, res);
            }
            commitVregGroup(vd, wideNreg, out);
            csrs.setVstartRaw(0L);
            csrs.markVectorDirty();
            return;
        }

        // 9. Single-width FP ALU, Min/Max, Sgnj, Div, Mul, FMA
        if (sewShift != 2 && sewShift != 3) {
            throw illegal(insn, pc);
        }
        if ((f6 == 0x21 || f6 == 0x27) && !isVf) {
            throw illegal(insn, pc);
        }
        boolean validF6 = (f6 == 0x00 || f6 == 0x02 || f6 == 0x04 || f6 == 0x06 || f6 == 0x08 || f6 == 0x09
            || f6 == 0x0A || f6 == 0x20 || f6 == 0x21 || f6 == 0x24 || f6 == 0x27 || (f6 >= 0x28 && f6 <= 0x2F));
        if (!validF6) {
            throw illegal(insn, pc);
        }
        boolean usesFrm = (f6 == 0x00 || f6 == 0x02 || f6 == 0x20 || f6 == 0x21 || f6 == 0x24 || f6 == 0x27
            || (f6 >= 0x28 && f6 <= 0x2F));
        if (usesFrm && frm > 4) {
            throw illegal(insn, pc);
        }
        if (!isAlignedGroup(vd, nreg) || !isAlignedGroup(vs2, nreg) || (!isVf && !isAlignedGroup(rs1, nreg))
            || (!vm && vd == 0)) {
            throw illegal(insn, pc);
        }
        long fScalar = isVf
            ? ((sewShift == 2) ? (FpUnit.unboxFloatBits(fpu.getRawReg(rs1)) & 0xFFFF_FFFFL) : fpu.getRawReg(rs1))
            : 0L;
        long[] out = copyVregGroup(vd, nreg);
        for (int i = vstart; i < vl; i++) {
            if (!vm && !getMaskBit(0, i)) {
                continue;
            }
            long res;
            if (sewShift == 2) {
                int vs2B = (int) getElemUnsigned(vs2, i, 4);
                int op1B = isVf ? (int) fScalar : (int) getElemUnsigned(rs1, i, 4);
                float vs2F = Float.intBitsToFloat(vs2B);
                float op1F = Float.intBitsToFloat(op1B);
                switch (f6) {
                    case 0x00:
                        FpUnit.checkAddSubFlagsF(vs2B, op1B, vs2F, op1F, false, csrs);
                        res = FpUnit.canonicalFloatBits(FpUnit.addFloat(vs2F, op1F, frm)) & 0xFFFF_FFFFL;
                        break;
                    case 0x02:
                        FpUnit.checkAddSubFlagsF(vs2B, op1B, vs2F, op1F, true, csrs);
                        res = FpUnit
                            .canonicalFloatBits(FpUnit.addFloat(vs2F, Float.intBitsToFloat(op1B ^ FpUnit.SIGN_MASK_F), frm))
                            & 0xFFFF_FFFFL;
                        break;
                    case 0x27:
                        FpUnit.checkAddSubFlagsF(op1B, vs2B, op1F, vs2F, true, csrs);
                        res = FpUnit
                            .canonicalFloatBits(FpUnit.addFloat(op1F, Float.intBitsToFloat(vs2B ^ FpUnit.SIGN_MASK_F), frm))
                            & 0xFFFF_FFFFL;
                        break;
                    case 0x04:
                        res = FpUnit.minMaxF(vs2B, op1B, false, csrs) & 0xFFFF_FFFFL;
                        break;
                    case 0x06:
                        res = FpUnit.minMaxF(vs2B, op1B, true, csrs) & 0xFFFF_FFFFL;
                        break;
                    case 0x08:
                        res = ((vs2B & ~FpUnit.SIGN_MASK_F) | (op1B & FpUnit.SIGN_MASK_F)) & 0xFFFF_FFFFL;
                        break;
                    case 0x09:
                        res = ((vs2B & ~FpUnit.SIGN_MASK_F) | ((~op1B) & FpUnit.SIGN_MASK_F)) & 0xFFFF_FFFFL;
                        break;
                    case 0x0A:
                        res = (vs2B ^ (op1B & FpUnit.SIGN_MASK_F)) & 0xFFFF_FFFFL;
                        break;
                    case 0x24:
                        if (FpUnit.isSignalingNanF(vs2B) || FpUnit.isSignalingNanF(op1B)
                            || (Float.isInfinite(vs2F) && op1F == 0.0f)
                            || (vs2F == 0.0f && Float.isInfinite(op1F))) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        }
                        res = FpUnit.canonicalFloatBits(vs2F * op1F) & 0xFFFF_FFFFL;
                        break;
                    case 0x20:
                        if (FpUnit.isSignalingNanF(vs2B) || FpUnit.isSignalingNanF(op1B)
                            || (vs2F == 0.0f && op1F == 0.0f)
                            || (Float.isInfinite(vs2F) && Float.isInfinite(op1F))) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        } else if (op1F == 0.0f && !Float.isNaN(vs2F) && !Float.isInfinite(vs2F)) {
                            csrs.accrueFflags(FpUnit.FLAG_DZ);
                        }
                        res = FpUnit.canonicalFloatBits(vs2F / op1F) & 0xFFFF_FFFFL;
                        break;
                    case 0x21:
                        if (FpUnit.isSignalingNanF(op1B) || FpUnit.isSignalingNanF(vs2B)
                            || (op1F == 0.0f && vs2F == 0.0f)
                            || (Float.isInfinite(op1F) && Float.isInfinite(vs2F))) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        } else if (vs2F == 0.0f && !Float.isNaN(op1F) && !Float.isInfinite(op1F)) {
                            csrs.accrueFflags(FpUnit.FLAG_DZ);
                        }
                        res = FpUnit.canonicalFloatBits(op1F / vs2F) & 0xFFFF_FFFFL;
                        break;
                    default: {
                        int vdB = (int) getElemUnsigned(vd, i, 4);
                        boolean isMacc = (f6 & 4) != 0;
                        int m1B = op1B;
                        int m2B = isMacc ? vs2B : vdB;
                        int addB = isMacc ? vdB : vs2B;
                        if (FpUnit.isSignalingNanF(m1B) || FpUnit.isSignalingNanF(m2B)
                            || FpUnit.isSignalingNanF(addB)) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        }
                        boolean negProd = (f6 & 1) != 0;
                        boolean negAdd = (((f6 >>> 1) & 1) ^ (f6 & 1)) != 0;
                        float aF = Float.intBitsToFloat(negProd ? (m1B ^ FpUnit.SIGN_MASK_F) : m1B);
                        float bF = Float.intBitsToFloat(m2B);
                        float cF = Float.intBitsToFloat(negAdd ? (addB ^ FpUnit.SIGN_MASK_F) : addB);
                        res = FpUnit.canonicalFloatBits(FpUnit.fmaFloat(aF, bF, cF, frm, csrs)) & 0xFFFF_FFFFL;
                        break;
                    }
                }
            } else {
                long vs2B = getElemUnsigned(vs2, i, 8);
                long op1B = isVf ? fScalar : getElemUnsigned(rs1, i, 8);
                double vs2D = Double.longBitsToDouble(vs2B);
                double op1D = Double.longBitsToDouble(op1B);
                switch (f6) {
                    case 0x00:
                        FpUnit.checkAddSubFlagsD(vs2B, op1B, vs2D, op1D, false, csrs);
                        res = FpUnit.canonicalDoubleBits(FpUnit.addDouble(vs2D, op1D, frm));
                        break;
                    case 0x02:
                        FpUnit.checkAddSubFlagsD(vs2B, op1B, vs2D, op1D, true, csrs);
                        res = FpUnit
                            .canonicalDoubleBits(FpUnit.addDouble(vs2D, Double.longBitsToDouble(op1B ^ FpUnit.SIGN_MASK_D), frm));
                        break;
                    case 0x27:
                        FpUnit.checkAddSubFlagsD(op1B, vs2B, op1D, vs2D, true, csrs);
                        res = FpUnit
                            .canonicalDoubleBits(FpUnit.addDouble(op1D, Double.longBitsToDouble(vs2B ^ FpUnit.SIGN_MASK_D), frm));
                        break;
                    case 0x04:
                        res = FpUnit.minMaxD(vs2B, op1B, false, csrs);
                        break;
                    case 0x06:
                        res = FpUnit.minMaxD(vs2B, op1B, true, csrs);
                        break;
                    case 0x08:
                        res = (vs2B & ~FpUnit.SIGN_MASK_D) | (op1B & FpUnit.SIGN_MASK_D);
                        break;
                    case 0x09:
                        res = (vs2B & ~FpUnit.SIGN_MASK_D) | ((~op1B) & FpUnit.SIGN_MASK_D);
                        break;
                    case 0x0A:
                        res = vs2B ^ (op1B & FpUnit.SIGN_MASK_D);
                        break;
                    case 0x24:
                        if (FpUnit.isSignalingNanD(vs2B) || FpUnit.isSignalingNanD(op1B)
                            || (Double.isInfinite(vs2D) && op1D == 0.0)
                            || (vs2D == 0.0 && Double.isInfinite(op1D))) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        }
                        res = FpUnit.canonicalDoubleBits(vs2D * op1D);
                        break;
                    case 0x20:
                        if (FpUnit.isSignalingNanD(vs2B) || FpUnit.isSignalingNanD(op1B)
                            || (vs2D == 0.0 && op1D == 0.0)
                            || (Double.isInfinite(vs2D) && Double.isInfinite(op1D))) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        } else if (op1D == 0.0 && !Double.isNaN(vs2D) && !Double.isInfinite(vs2D)) {
                            csrs.accrueFflags(FpUnit.FLAG_DZ);
                        }
                        res = FpUnit.canonicalDoubleBits(vs2D / op1D);
                        break;
                    case 0x21:
                        if (FpUnit.isSignalingNanD(op1B) || FpUnit.isSignalingNanD(vs2B)
                            || (op1D == 0.0 && vs2D == 0.0)
                            || (Double.isInfinite(op1D) && Double.isInfinite(vs2D))) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        } else if (vs2D == 0.0 && !Double.isNaN(op1D) && !Double.isInfinite(op1D)) {
                            csrs.accrueFflags(FpUnit.FLAG_DZ);
                        }
                        res = FpUnit.canonicalDoubleBits(op1D / vs2D);
                        break;
                    default: {
                        long vdB = getElemUnsigned(vd, i, 8);
                        boolean isMacc = (f6 & 4) != 0;
                        long m1B = op1B;
                        long m2B = isMacc ? vs2B : vdB;
                        long addB = isMacc ? vdB : vs2B;
                        if (FpUnit.isSignalingNanD(m1B) || FpUnit.isSignalingNanD(m2B)
                            || FpUnit.isSignalingNanD(addB)) {
                            csrs.accrueFflags(FpUnit.FLAG_NV);
                        }
                        boolean negProd = (f6 & 1) != 0;
                        boolean negAdd = (((f6 >>> 1) & 1) ^ (f6 & 1)) != 0;
                        double aD = Double.longBitsToDouble(negProd ? (m1B ^ FpUnit.SIGN_MASK_D) : m1B);
                        double bD = Double.longBitsToDouble(m2B);
                        double cD = Double.longBitsToDouble(negAdd ? (addB ^ FpUnit.SIGN_MASK_D) : addB);
                        res = FpUnit.canonicalDoubleBits(FpUnit.fmaDouble(aD, bD, cD, frm, csrs));
                        break;
                    }
                }
            }
            setBufElem(out, i, sewBytes, res);
        }
        commitVregGroup(vd, nreg, out);
        csrs.setVstartRaw(0L);
        csrs.markVectorDirty();
    }
}
