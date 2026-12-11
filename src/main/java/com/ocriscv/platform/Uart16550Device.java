package com.ocriscv.platform;

import java.nio.charset.StandardCharsets;

import net.minecraft.nbt.NBTTagCompound;

/**
 * NS16550A-compatible UART MMIO device matching QEMU {@code virt} ({@code 0x10000000}, IRQ 10).
 *
 * <p>
 * Provides thread-safe RX/TX ring buffers for bridging between guest Linux {@code ttyS0} / SBI
 * console calls and the host OpenComputers terminal.
 */
public final class Uart16550Device implements MmioDevice {

    public static final long BASE_ADDR = 0x1000_0000L;
    public static final long SIZE = 0x1000L;
    public static final int IRQ_NUM = 10;

    public static final int RX_BUFFER_SIZE = 16384;
    public static final int TX_BUFFER_SIZE = 131072;
    /** TX ring high-water mark triggering an immediate host drain before ring saturation. */
    public static final int TX_HIGH_WATER_MARK = 12288;

    public static final int REG_RBR_THR_DLL = 0;
    public static final int REG_IER_DLM = 1;
    public static final int REG_IIR_FCR = 2;
    public static final int REG_LCR = 3;
    public static final int REG_MCR = 4;
    public static final int REG_LSR = 5;
    public static final int REG_MSR = 6;
    public static final int REG_SCR = 7;

    public static final int IER_RX_AVAILABLE = 0x01;
    public static final int IER_THR_EMPTY = 0x02;

    public static final int IIR_NO_INT = 0x01;
    public static final int IIR_THRE = 0x02;
    public static final int IIR_RDA = 0x04;
    public static final int IIR_FIFO_ENABLED = 0xC0;

    public static final int LCR_DLAB = 0x80;
    public static final int MCR_LOOP = 0x10;

    public static final int LSR_DR = 0x01;
    public static final int LSR_THRE = 0x20;
    public static final int LSR_TEMT = 0x40;

    private static final String NBT_IER = "uartIer";
    private static final String NBT_LCR = "uartLcr";
    private static final String NBT_MCR = "uartMcr";
    private static final String NBT_SCR = "uartScr";
    private static final String NBT_DLL = "uartDll";
    private static final String NBT_DLM = "uartDlm";
    private static final String NBT_FIFO = "uartFifo";
    private static final String NBT_TX_IRQ = "uartTxIrq";
    private static final String NBT_RX_DATA = "uartRxData";
    private static final String NBT_TX_DATA = "uartTxData";

    private final PlicDevice plic;

    private final byte[] rxBuf = new byte[RX_BUFFER_SIZE];
    private int rxHead;
    private int rxTail;
    private int rxCount;

    private final byte[] txBuf = new byte[TX_BUFFER_SIZE];
    private int txHead;
    private int txTail;
    private int txCount;

    private int ier;
    private int lcr = 0x03;
    private int mcr;
    private int scr;
    private int dll = 1;
    private int dlm;
    private boolean fifoEnabled;
    private boolean txIrqPending;
    private int txEscState; // 0=normal, 1=ESC, 2=CSI, 3=OSC, 4=OSC_ESC, 5=DCS, 6=DCS_ESC
    private boolean txOscHasQuery;
    private volatile Runnable txQueryListener;

    public Uart16550Device() {
        this(null);
    }

    public Uart16550Device(PlicDevice plic) {
        this.plic = plic;
    }

    /**
     * Registers an optional callback invoked immediately after a terminal query terminator
     * ({@code ESC[...n/t/c/q/p}, {@code ESC]...?\007}, {@code ESC]...?\x1b\\}, or
     * {@code ESC P...\x1b\\}) is written to UART TX so host-side VT100/xterm replies
     * (e.g. {@code tmux} DA1/DA2/XTVERSION/XTWINOPS/OSC 10/11 or BusyBox {@code resize}
     * {@code ESC[6n}) enter RX immediately without waiting for the end of an execution chunk.
     */
    public void setTxQueryListener(Runnable listener) {
        this.txQueryListener = listener;
    }

    public synchronized boolean isRxIrqEnabled() {
        return (ier & IER_RX_AVAILABLE) != 0;
    }

    @Override
    public long getBaseAddress() {
        return BASE_ADDR;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    private void updateIrq() {
        if (plic == null) {
            return;
        }
        boolean rxPending = (ier & IER_RX_AVAILABLE) != 0 && rxCount > 0;
        boolean txPending = (ier & IER_THR_EMPTY) != 0 && txIrqPending;
        plic.setIrqLevel(IRQ_NUM, rxPending || txPending);
    }

    public synchronized boolean isIrqAsserted() {
        boolean rxPending = (ier & IER_RX_AVAILABLE) != 0 && rxCount > 0;
        boolean txPending = (ier & IER_THR_EMPTY) != 0 && txIrqPending;
        return rxPending || txPending;
    }

    private void enqueueRxLocked(int b) {
        if (rxCount >= RX_BUFFER_SIZE) {
            return;
        }
        rxBuf[rxTail] = (byte) b;
        rxTail = (rxTail + 1) % RX_BUFFER_SIZE;
        rxCount++;
    }

    private int dequeueRxLocked() {
        if (rxCount == 0) {
            return -1;
        }
        int b = rxBuf[rxHead] & 0xFF;
        rxHead = (rxHead + 1) % RX_BUFFER_SIZE;
        rxCount--;
        return b;
    }

    private boolean enqueueTxLocked(int b) {
        if (txCount >= TX_BUFFER_SIZE) {
            txHead = (txHead + 1) % TX_BUFFER_SIZE;
            txCount--;
        }
        txBuf[txTail] = (byte) b;
        txTail = (txTail + 1) % TX_BUFFER_SIZE;
        txCount++;
        boolean query = trackTxQueryByteLocked(b);
        return query || txCount == TX_HIGH_WATER_MARK || txCount >= TX_BUFFER_SIZE - 1024;
    }

    private boolean trackTxQueryByteLocked(int b) {
        switch (txEscState) {
            case 0: // NORMAL
                if (b == 0x1B) {
                    txEscState = 1;
                }
                return false;
            case 1: // ESC
                if (b == '[') {
                    txEscState = 2;
                } else if (b == ']') {
                    txEscState = 3;
                    txOscHasQuery = false;
                } else if (b == 'P') {
                    txEscState = 5;
                } else if (b == 0x1B) {
                    txEscState = 1;
                } else {
                    txEscState = 0;
                }
                return false;
            case 2: // CSI
                if (b == 0x1B) {
                    txEscState = 1;
                    return false;
                }
                if (b >= 0x40 && b <= 0x7E) {
                    txEscState = 0;
                    return b == 'n' || b == 't' || b == 'c' || b == 'q' || b == 'p';
                }
                if (b < 0x20 || b > 0x3F) {
                    txEscState = 0;
                }
                return false;
            case 3: // OSC
                if (b == 0x07) {
                    txEscState = 0;
                    boolean trigger = txOscHasQuery;
                    txOscHasQuery = false;
                    return trigger;
                }
                if (b == 0x1B) {
                    txEscState = 4;
                    return false;
                }
                if (b == '?') {
                    txOscHasQuery = true;
                }
                return false;
            case 4: // OSC_ESC
                if (b == '\\') {
                    txEscState = 0;
                    boolean trigger = txOscHasQuery;
                    txOscHasQuery = false;
                    return trigger;
                }
                if (b == 0x1B) {
                    return false;
                }
                txEscState = 3;
                if (b == '?') {
                    txOscHasQuery = true;
                }
                return false;
            case 5: // DCS
                if (b == 0x1B) {
                    txEscState = 6;
                } else if (b == 0x18 || b == 0x1A) {
                    txEscState = 0;
                }
                return false;
            case 6: // DCS_ESC
                if (b == '\\') {
                    txEscState = 0;
                    return true;
                }
                if (b != 0x1B) {
                    txEscState = 5;
                }
                return false;
            default:
                txEscState = 0;
                txOscHasQuery = false;
                return false;
        }
    }

    private void notifyTxQueryIfTriggered(boolean triggered) {
        if (triggered) {
            Runnable listener = this.txQueryListener;
            if (listener != null) {
                listener.run();
            }
        }
    }

    public synchronized void pushRxByte(int b) {
        enqueueRxLocked(b);
        updateIrq();
    }

    public synchronized void pushRxBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return;
        }
        for (int i = 0; i < bytes.length; i++) {
            enqueueRxLocked(bytes[i] & 0xFF);
        }
        updateIrq();
    }

    public synchronized boolean hasTxData() {
        return txCount > 0;
    }

    public synchronized int getTxCount() {
        return txCount;
    }

    public synchronized int getRxCount() {
        return rxCount;
    }

    public synchronized int getAvailableRxSpace() {
        return RX_BUFFER_SIZE - rxCount;
    }

    /**
     * Atomically enqueues a framed RX sequence ({@code prefix + payload + suffix}) such as
     * bracketed paste ({@code ESC[200~ ... ESC[201~}), reserving space for {@code prefix} and
     * {@code suffix} first and truncating {@code payload} on a valid UTF-8 boundary if needed so
     * {@code suffix} is NEVER dropped.
     *
     * @return {@code true} if the framed sequence was enqueued; {@code false} if even
     *         {@code prefix + suffix} could not fit in the remaining RX capacity
     */
    public synchronized boolean pushFramedRxBytes(byte[] prefix, byte[] payload, byte[] suffix) {
        int preLen = (prefix != null) ? prefix.length : 0;
        int sufLen = (suffix != null) ? suffix.length : 0;
        int avail = RX_BUFFER_SIZE - rxCount;
        if (avail < preLen + sufLen) {
            return false;
        }
        int payLen = 0;
        if (payload != null && payload.length > 0) {
            int maxPay = Math.min(payload.length, avail - preLen - sufLen);
            payLen = truncateUtf8Boundary(payload, maxPay);
        }
        for (int i = 0; i < preLen; i++) {
            enqueueRxLocked(prefix[i] & 0xFF);
        }
        for (int i = 0; i < payLen; i++) {
            enqueueRxLocked(payload[i] & 0xFF);
        }
        for (int i = 0; i < sufLen; i++) {
            enqueueRxLocked(suffix[i] & 0xFF);
        }
        updateIrq();
        return true;
    }

    /**
     * Returns the largest byte count {@code <= maxLen} in valid UTF-8 array {@code utf8} that does
     * not split a multi-byte UTF-8 sequence.
     */
    public static int truncateUtf8Boundary(byte[] utf8, int maxLen) {
        if (utf8 == null || maxLen <= 0) {
            return 0;
        }
        if (maxLen >= utf8.length) {
            return utf8.length;
        }
        int end = maxLen;
        while (end > 0 && (utf8[end] & 0xC0) == 0x80) {
            end--;
        }
        return end;
    }

    public synchronized byte[] drainTxBytes() {
        if (txCount == 0) {
            return new byte[0];
        }
        byte[] out = new byte[txCount];
        for (int i = 0; i < out.length; i++) {
            out[i] = txBuf[txHead];
            txHead = (txHead + 1) % TX_BUFFER_SIZE;
        }
        txCount = 0;
        return out;
    }

    public synchronized String drainTxString() {
        byte[] bytes = drainTxBytes();
        if (bytes.length == 0) {
            return "";
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * Direct TX output hook for Host SBI console calls.
     */
    public void writeTxByte(int b) {
        boolean queryTriggered;
        synchronized (this) {
            queryTriggered = enqueueTxLocked(b & 0xFF);
        }
        notifyTxQueryIfTriggered(queryTriggered);
    }

    /**
     * Direct RX input hook for Host SBI console getchar calls. Returns {@code 0..255} or {@code -1}.
     */
    public synchronized int pollRxByte() {
        int val = dequeueRxLocked();
        updateIrq();
        return val;
    }

    @Override
    public synchronized int read8(long offset) {
        if (offset < 0L || offset > 7L) {
            return 0;
        }
        int reg = (int) offset;
        boolean dlab = (lcr & LCR_DLAB) != 0;
        switch (reg) {
            case REG_RBR_THR_DLL:
                if (dlab) {
                    return dll & 0xFF;
                }
                int b = dequeueRxLocked();
                updateIrq();
                return b < 0 ? 0 : b;
            case REG_IER_DLM:
                return dlab ? (dlm & 0xFF) : (ier & 0x0F);
            case REG_IIR_FCR:
                int fifoBits = fifoEnabled ? IIR_FIFO_ENABLED : 0;
                if ((ier & IER_RX_AVAILABLE) != 0 && rxCount > 0) {
                    return fifoBits | IIR_RDA;
                }
                if ((ier & IER_THR_EMPTY) != 0 && txIrqPending) {
                    txIrqPending = false;
                    updateIrq();
                    return fifoBits | IIR_THRE;
                }
                return fifoBits | IIR_NO_INT;
            case REG_LCR:
                return lcr & 0xFF;
            case REG_MCR:
                return mcr & 0xFF;
            case REG_LSR:
                return (rxCount > 0 ? LSR_DR : 0) | LSR_THRE | LSR_TEMT;
            case REG_MSR:
                if ((mcr & MCR_LOOP) != 0) {
                    int msr = 0;
                    if ((mcr & 0x02) != 0) msr |= 0x10; // RTS -> CTS
                    if ((mcr & 0x01) != 0) msr |= 0x20; // DTR -> DSR
                    if ((mcr & 0x04) != 0) msr |= 0x40; // OUT1 -> RI
                    if ((mcr & 0x08) != 0) msr |= 0x80; // OUT2 -> DCD
                    return msr;
                }
                return 0xB0; // DCD | DSR | CTS
            case REG_SCR:
                return scr & 0xFF;
            default:
                return 0;
        }
    }

    @Override
    public synchronized int read16(long offset) {
        return read8(offset) & 0xFF;
    }

    @Override
    public synchronized int read32(long offset) {
        return read8(offset) & 0xFF;
    }

    @Override
    public synchronized long read64(long offset) {
        return read8(offset) & 0xFFL;
    }

    @Override
    public void write8(long offset, int value) {
        boolean queryTriggered = false;
        synchronized (this) {
            if (offset < 0L || offset > 7L) {
                return;
            }
            int v = value & 0xFF;
            int reg = (int) offset;
            boolean dlab = (lcr & LCR_DLAB) != 0;
            switch (reg) {
                case REG_RBR_THR_DLL:
                    if (dlab) {
                        dll = v;
                    } else {
                        txIrqPending = false;
                        if ((mcr & MCR_LOOP) != 0) {
                            enqueueRxLocked(v);
                        } else {
                            queryTriggered = enqueueTxLocked(v);
                        }
                        // Virtual transmitter finishes immediately, so THR returns to empty.
                        if ((ier & IER_THR_EMPTY) != 0) {
                            txIrqPending = true;
                        }
                        updateIrq();
                    }
                    break;
                case REG_IER_DLM:
                    if (dlab) {
                        dlm = v;
                    } else {
                        int oldIer = ier;
                        ier = v & 0x0F;
                        if ((ier & IER_THR_EMPTY) != 0) {
                            if ((oldIer & IER_THR_EMPTY) == 0) {
                                txIrqPending = true;
                            }
                        } else {
                            txIrqPending = false;
                        }
                        updateIrq();
                    }
                    break;
                case REG_IIR_FCR:
                    fifoEnabled = (v & 0x01) != 0;
                    if ((v & 0x02) != 0) {
                        rxHead = 0;
                        rxTail = 0;
                        rxCount = 0;
                    }
                    updateIrq();
                    break;
                case REG_LCR:
                    lcr = v;
                    break;
                case REG_MCR:
                    mcr = v & 0x1F;
                    break;
                case REG_SCR:
                    scr = v;
                    break;
                default:
                    break;
            }
        }
        notifyTxQueryIfTriggered(queryTriggered);
    }

    @Override
    public void write16(long offset, int value) {
        write8(offset, value & 0xFF);
    }

    @Override
    public void write32(long offset, int value) {
        write8(offset, value & 0xFF);
    }

    @Override
    public void write64(long offset, long value) {
        write8(offset, (int) (value & 0xFFL));
    }

    @Override
    public synchronized void reset() {
        rxHead = 0;
        rxTail = 0;
        rxCount = 0;
        txHead = 0;
        txTail = 0;
        txCount = 0;
        ier = 0;
        lcr = 0x03;
        mcr = 0;
        scr = 0;
        dll = 1;
        dlm = 0;
        fifoEnabled = false;
        txIrqPending = false;
        txEscState = 0;
        txOscHasQuery = false;
        updateIrq();
    }

    private byte[] copyRingLocked(byte[] ring, int head, int count) {
        byte[] out = new byte[count];
        for (int i = 0; i < count; i++) {
            out[i] = ring[(head + i) % ring.length];
        }
        return out;
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        nbt.setInteger(NBT_IER, ier);
        nbt.setInteger(NBT_LCR, lcr);
        nbt.setInteger(NBT_MCR, mcr);
        nbt.setInteger(NBT_SCR, scr);
        nbt.setInteger(NBT_DLL, dll);
        nbt.setInteger(NBT_DLM, dlm);
        nbt.setBoolean(NBT_FIFO, fifoEnabled);
        nbt.setBoolean(NBT_TX_IRQ, txIrqPending);
        nbt.setByteArray(NBT_RX_DATA, copyRingLocked(rxBuf, rxHead, rxCount));
        nbt.setByteArray(NBT_TX_DATA, copyRingLocked(txBuf, txHead, txCount));
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        reset();
        ier = nbt.getInteger(NBT_IER) & 0x0F;
        lcr = nbt.hasKey(NBT_LCR) ? (nbt.getInteger(NBT_LCR) & 0xFF) : 0x03;
        mcr = nbt.getInteger(NBT_MCR) & 0x1F;
        scr = nbt.getInteger(NBT_SCR) & 0xFF;
        dll = nbt.hasKey(NBT_DLL) ? (nbt.getInteger(NBT_DLL) & 0xFF) : 1;
        dlm = nbt.getInteger(NBT_DLM) & 0xFF;
        fifoEnabled = nbt.getBoolean(NBT_FIFO);
        txIrqPending = nbt.getBoolean(NBT_TX_IRQ);
        byte[] savedRx = nbt.getByteArray(NBT_RX_DATA);
        if (savedRx != null) {
            for (int i = 0; i < savedRx.length; i++) {
                enqueueRxLocked(savedRx[i] & 0xFF);
            }
        }
        byte[] savedTx = nbt.getByteArray(NBT_TX_DATA);
        if (savedTx != null) {
            for (int i = 0; i < savedTx.length; i++) {
                enqueueTxLocked(savedTx[i] & 0xFF);
            }
        }
        updateIrq();
    }
}
