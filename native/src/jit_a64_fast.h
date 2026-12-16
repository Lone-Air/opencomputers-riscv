/* JALR lookup mirrors the dispatcher. The target's prologue enforces
 * budget and polls interrupts even on a hit. */
static void indirect(a64_t *b) {
    _Static_assert(RV_JIT_L1_MASK == 0x7fff, "A64 L1 index");
    ld(b, 2, CPU_OFF(jit_l1_tag));
    ld(b, 4, CPU_OFF(jit_l1_cache));
    rrr(b, 0xca400000 | (1 << 10), 5, 2, 1);
    rrr(b, 0xca400000 | (15 << 10), 5, 5, 1);
    rrr(b, 0xca400000 | (29 << 10), 5, 5, 1);
    rr(b, 0x92403800, 5, 5);
    rrr(b, 0x8b001400, 4, 4, 5);
    memop(b, true, 3, 4, 0, 3);
    cmp(b, 3, 1);
    uint32_t pc = label(b, NE);
    memop(b, true, 3, 4, 16, 3);
    cmp(b, 3, 2);
    uint32_t tag = label(b, NE);
    memop(b, true, 3, 4, 24, 2);
    imm(b, 5, b->flags);
    cmp(b, 3, 5);
    uint32_t flags = label(b, NE);
    memop(b, true, 3, 4, 8, 3);
    word(b, 0xd61f0060); /* br x3 */
    bind(b, pc);
    bind(b, tag);
    bind(b, flags);
    leave(b);
}

/* Permissions and read-only CSR encodings were checked by pass 1. */
static bool csr_fast(a64_t *b, const jit_insn_t *in) {
    if (in->ikind != IKIND_INLINE || !in->f3) return false;
    unsigned csr = in->insn >> 20, op = in->f3 & 3, off;
    bool write = op == 1 || in->rs1;
    switch (csr) {
    case RV_CSR_MHARTID:
        memop(b, true, 0, CTX, CPU_OFF(hart_id), 2);
        write_gpr(b, in->rd, 0);
        return true;
    case RV_CSR_SSTATUS: case RV_CSR_MSTATUS: case RV_CSR_SATP:
        if (write) return false;
        ld(b, 0, csr == RV_CSR_SATP ? CPU_OFF(satp) : CPU_OFF(mstatus));
        if (csr == RV_CSR_SSTATUS) {
            imm(b, 1, RV_SSTATUS_READ_MASK);
            rrr(b, 0x8a000000, 0, 0, 1);
        }
        write_gpr(b, in->rd, 0);
        return true;
    case RV_CSR_SSCRATCH: off = CPU_OFF(sscratch); break;
    case RV_CSR_MSCRATCH: off = CPU_OFF(mscratch); break;
    case RV_CSR_SEPC: off = CPU_OFF(sepc); break;
    case RV_CSR_STVAL: off = CPU_OFF(stval); break;
    case RV_CSR_STVEC: off = CPU_OFF(stvec); break;
    case RV_CSR_SCAUSE: off = CPU_OFF(scause); break;
    default: return false;
    }
    ld(b, 0, off);
    if (write) {
        if (in->f3 & 4) imm(b, 1, in->rs1);
        else mov(b, 1, read_gpr(b, in->rs1, 1));
        if (op != 1) rrr(b, op == 2 ? 0xaa000000 : 0x8a200000, 1, 0, 1);
        if (csr == RV_CSR_SEPC) rr(b, 0x927ff800, 1, 1);
        if (csr == RV_CSR_STVEC) rr(b, 0x927ef800, 1, 1);
        st(b, 1, off);
    }
    write_gpr(b, in->rd, 0);
    return true;
}

/* Use host F/D instructions on the common path. Non-finite results,
 * invalid NaN boxes and cancellation with directed rounding go through
 * the shared FP helper for canonical NaNs, signed zero and NV/DZ. */
static void fp_op(a64_t *b, const jit_insn_t *in) {
    bool fused = in->opcode != 0x53;
    unsigned kind = in->f7 & ~1u;
    bool dbl = (in->f7 & 1) != 0;
    uint32_t type = dbl ? 0x400000 : 0;
    uint32_t cold[5], n = 0, done = 0;
    if (fused || kind == 0x2c || (kind <= 12 && !(kind & 3))) {
        unsigned inputs[] = {in->rs1, in->rs2, in->rs3};
        unsigned num = fused ? 3 : kind == 0x2c ? 1 : 2;
        for (unsigned j = 0; j < num; j++) {
            ld(b, j, rv_freg_off(inputs[j]));
            if (!dbl) {
                rr(b, 0xd360fc00, 4, j);
                rr(b, 0x31000400, ZR, 4);
                cold[n++] = label(b, NE);
            }
            rr(b, dbl ? 0x9e670000 : 0x1e270000, j, j);
        }
        if (fused) {
            if (in->opcode & 8) rr(b, type | 0x1e214000, 0, 0);
            if (in->opcode & 4) rr(b, type | 0x1e214000, 2, 2);
            word(b, type | 0x1f010803);
        } else if (kind == 0x2c) word(b, type | 0x1e21c003);
        else {
            static const uint32_t ops[] = {0x1e212803,0x1e213803,0x1e210803,0x1e211803};
            word(b, type | ops[kind >> 2]);
        }
        rr(b, dbl ? 0x9e660000 : 0x1e260000, 3, 3);
        rr(b, dbl ? 0xd374f800 : 0xd3577800, 4, 3);
        rr(b, 0xf1000000 | ((dbl ? 2047 : 255) << 10), ZR, 4);
        cold[n++] = label(b, EQ);
        if (fused || jit_eff_rm(in->f3, b->flags) == 2) {
            cmp(b, 4, ZR);
            cold[n++] = label(b, EQ);
        }
        if (!dbl) rr(b, 0xb2607c00, 3, 3);
        st(b, 3, rv_freg_off(in->rd));
        fp_dirty(b);
        done = label(b, 14);
    }
    for (unsigned j = 0; j < n; ++j) bind(b, cold[j]);
    sync_gprs(b);
    mov(b, 0, CTX);
    imm(b, 1, in->insn);
    call(b, (uintptr_t)rv64_jit_helper_fp_mid);
    if (b->slot[in->rd]) ld(b, b->slot[in->rd], rv_reg_off(in->rd));
    if (done) bind(b, done);
}
