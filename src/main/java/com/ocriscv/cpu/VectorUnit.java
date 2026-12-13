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
                        if (isFf && i > vstart) {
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

        // Narrowing shifts: vnsrl (0x2C), vnsra (0x2D)
        if (f6 == 0x2C || f6 == 0x2D) {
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
            long[] out = copyVregGroup(vd, nreg);
            for (int i = vstart; i < vl; i++) {
                if (!vm && !getMaskBit(0, i)) {
                    continue;
                }
                int sh = (int) ((isVv ? getElemUnsigned(rs1, i, sewBytes) : shiftScalar) & wideMask);
                long res = (f6 == 0x2C) ? (getElemUnsigned(vs2, i, wideBytes) >>> sh)
                    : (getElemSigned(vs2, i, wideBytes) >> sh);
                setBufElem(out, i, sewBytes, res);
            }
            commitVregGroup(vd, nreg, out);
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

        // Elementwise integer ALU ops
        if (!isAlignedGroup(vs2, nreg) || (isVv && !isAlignedGroup(rs1, nreg))) {
            throw illegal(insn, pc);
        }
        if ((f6 == 0x02 || f6 == 0x04 || f6 == 0x05 || f6 == 0x06 || f6 == 0x07) && isVi) {
            throw illegal(insn, pc);
        }
        if (f6 == 0x03 && isVv) {
            throw illegal(insn, pc);
        }
        if (f6 != 0x00 && f6 != 0x02 && f6 != 0x03 && f6 != 0x04 && f6 != 0x05 && f6 != 0x06 && f6 != 0x07
            && f6 != 0x09 && f6 != 0x0A && f6 != 0x0B && f6 != 0x25 && f6 != 0x28 && f6 != 0x29) {
            throw illegal(insn, pc);
        }

        long[] out = copyVregGroup(vd, nreg);
        int shiftMask = sewBits - 1;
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
                case 0x25: {
                    int sh = (int) ((isVv ? getElemUnsigned(rs1, i, sewBytes) : shiftScalar) & shiftMask);
                    res = aU << sh;
                    break; // vsll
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
                default:
                    throw illegal(insn, pc);
            }
            setBufElem(out, i, sewBytes, res);
        }
        commitVregGroup(vd, nreg, out);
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
}
