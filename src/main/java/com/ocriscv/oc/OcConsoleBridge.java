package com.ocriscv.oc;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.platform.Uart16550Device;

import li.cil.oc.api.machine.LimitReachedException;
import li.cil.oc.api.machine.Machine;

/**
 * Self-contained VT100/ANSI terminal emulator bridging a Linux {@code ttyS0} UART stream
 * ({@link Uart16550Device}) to an OpenComputers GPU, Screen, and Keyboard.
 *
 * <p>
 * Output bytes are parsed directly into an internal character/color grid during {@code runThreaded}
 * with zero OpenComputers calls. Dirty rows and full-screen scroll deltas are snapshotted under a
 * short in-memory lock and flushed on the Minecraft server thread (via Forge
 * {@code ServerTickEvent}, or synchronously on shutdown) using {@code gpu.copy()} scroll fast-paths
 * and contiguous same-color {@code gpu.set()} runs.
 */
public final class OcConsoleBridge {

    public static final int DEFAULT_WIDTH = 80;
    public static final int DEFAULT_HEIGHT = 25;
    public static final int MAX_WIDTH = 320;
    public static final int MAX_HEIGHT = 120;

    public static final int DEFAULT_FG = 0xFFFFFF;
    public static final int DEFAULT_BG = 0x000000;

    /** Standard 16-color ANSI palette (0..7 normal, 8..15 bright). */
    private static final int[] ANSI_PALETTE = new int[] {
        // Normal 30..37 / 40..47
        0x000000, // 0: Black
        0xCC0000, // 1: Red
        0x00CC00, // 2: Green
        0xCCCC00, // 3: Yellow
        0x3465A4, // 4: Blue
        0xCC00CC, // 5: Magenta
        0x00CCCC, // 6: Cyan
        0xCCCCCC, // 7: White
        // Bright 90..97 / 100..107
        0x555555, // 8: Bright Black (Gray)
        0xFF5555, // 9: Bright Red
        0x55FF55, // 10: Bright Green
        0xFFFF55, // 11: Bright Yellow
        0x5555FF, // 12: Bright Blue
        0xFF55FF, // 13: Bright Magenta
        0x55FFFF, // 14: Bright Cyan
        0xFFFFFF // 15: Bright White
    };

    private static final int MAX_CSI_PARAMS = 16;

    private static final byte[] SEQ_UP = new byte[] { 0x1B, '[', 'A' };
    private static final byte[] SEQ_DOWN = new byte[] { 0x1B, '[', 'B' };
    private static final byte[] SEQ_RIGHT = new byte[] { 0x1B, '[', 'C' };
    private static final byte[] SEQ_LEFT = new byte[] { 0x1B, '[', 'D' };
    private static final byte[] SEQ_HOME = new byte[] { 0x1B, '[', 'H' };
    private static final byte[] SEQ_END = new byte[] { 0x1B, '[', 'F' };
    private static final byte[] SEQ_DELETE = new byte[] { 0x1B, '[', '3', '~' };
    private static final byte[] SEQ_INSERT = new byte[] { 0x1B, '[', '2', '~' };
    private static final byte[] SEQ_PGUP = new byte[] { 0x1B, '[', '5', '~' };
    private static final byte[] SEQ_PGDN = new byte[] { 0x1B, '[', '6', '~' };

    private enum ParserState {
        NORMAL,
        ESC,
        CSI,
        OSC,
        OSC_ESC,
        CHARSET
    }

    /** Short-lived in-memory lock guarding terminal grid, cursor, parser, and dirty tracking. */
    private final Object gridLock = new Object();
    /** Server-thread flush lock (strictly acquired BEFORE {@link #gridLock} to prevent deadlock). */
    private final Object flushLock = new Object();

    private int width;
    private int height;
    private char[][] cells;
    private int[][] fgColors;
    private int[][] bgColors;
    private boolean[] dirtyRows;
    private int pendingFullScrollUp;
    private long gridGeneration;

    // Reusable server-thread snapshot buffers (owned exclusively under flushLock).
    private int snapWidth;
    private int snapHeight;
    private char[][] snapCells;
    private int[][] snapFgColors;
    private int[][] snapBgColors;
    private boolean[] snapDirtyRows;
    private final StringBuilder snapRunBuf = new StringBuilder(DEFAULT_WIDTH);

    private int cursorX;
    private int cursorY;
    private boolean pendingWrap;

    private int savedCursorX;
    private int savedCursorY;
    private boolean savedPendingWrap;
    private int savedFg = DEFAULT_FG;
    private int savedBg = DEFAULT_BG;
    private int savedFgPaletteIdx = -1;
    private boolean savedBold;
    private boolean savedReverse;

    private int scrollTop;
    private int scrollBottom;

    private int currentFg = DEFAULT_FG;
    private int currentBg = DEFAULT_BG;
    private int currentFgPaletteIdx = -1;
    private boolean bold;
    private boolean reverse;
    private boolean cursorVisible = true;
    private boolean renderCursor = true;
    private boolean bellPending;

    // Escape sequence parser state (transient across ticks/saves).
    private ParserState parserState = ParserState.NORMAL;
    private final int[] csiParams = new int[MAX_CSI_PARAMS];
    private int csiParamCount;
    private int csiCurrentParam;
    private boolean csiHasCurrentParam;
    private char csiPrefix;

    // Optional UART RX sink for VT100/ANSI terminal query replies (ESC[6n, ESC[18t, ESC[5n, ESC[c).
    private Uart16550Device replyUart;
    private Uart16550Device activeReplyUart;

    // Incremental UTF-8 decoder state.
    private int utf8CodePoint;
    private int utf8Remaining;

    // GPU binding & flush state (guarded by flushLock; gpuBound/boundScreenAddr volatile for lock-free reads).
    private volatile boolean gpuBound;
    private String boundGpuAddr;
    private volatile String boundScreenAddr;
    private int lastGpuFg = -1;
    private int lastGpuBg = -1;
    private int prevRenderedCursorX = -1;
    private int prevRenderedCursorY = -1;
    private boolean prevRenderedCursorVisible;
    private volatile long lastFlushWorldTime = Long.MIN_VALUE;

    public OcConsoleBridge() {
        this(DEFAULT_WIDTH, DEFAULT_HEIGHT);
    }

    public OcConsoleBridge(int width, int height) {
        int clampedW = clamp(width, 1, MAX_WIDTH);
        int clampedH = clamp(height, 1, MAX_HEIGHT);
        synchronized (gridLock) {
            allocateGridLocked(clampedW, clampedH);
            resetLocked();
        }
    }

    private void allocateGridLocked(int w, int h) {
        this.width = w;
        this.height = h;
        this.cells = new char[h][w];
        this.fgColors = new int[h][w];
        this.bgColors = new int[h][w];
        this.dirtyRows = new boolean[h];
        this.pendingFullScrollUp = 0;
        this.scrollTop = 0;
        this.scrollBottom = h - 1;
        this.gridGeneration++;
    }

    /**
     * Resets the terminal screen, attributes, cursor, scroll region, and parser state.
     */
    public void reset() {
        synchronized (gridLock) {
            resetLocked();
        }
    }

    private void resetLocked() {
        this.cursorX = 0;
        this.cursorY = 0;
        this.pendingWrap = false;
        this.savedCursorX = 0;
        this.savedCursorY = 0;
        this.savedPendingWrap = false;
        this.savedFg = DEFAULT_FG;
        this.savedBg = DEFAULT_BG;
        this.savedFgPaletteIdx = -1;
        this.savedBold = false;
        this.savedReverse = false;
        this.scrollTop = 0;
        this.scrollBottom = height - 1;
        this.currentFg = DEFAULT_FG;
        this.currentBg = DEFAULT_BG;
        this.currentFgPaletteIdx = -1;
        this.bold = false;
        this.reverse = false;
        this.cursorVisible = true;
        this.bellPending = false;
        this.pendingFullScrollUp = 0;
        this.gridGeneration++;
        resetParserState();
        for (int y = 0; y < height; y++) {
            clearRow(y, DEFAULT_FG, DEFAULT_BG);
        }
        this.prevRenderedCursorX = -1;
        this.prevRenderedCursorY = -1;
        this.prevRenderedCursorVisible = false;
    }

    private void resetParserState() {
        this.parserState = ParserState.NORMAL;
        this.csiParamCount = 0;
        this.csiCurrentParam = 0;
        this.csiHasCurrentParam = false;
        this.csiPrefix = 0;
        this.utf8CodePoint = 0;
        this.utf8Remaining = 0;
    }

    /**
     * Resizes the terminal grid while preserving existing visible content from the top-left corner.
     */
    public void resize(int newWidth, int newHeight) {
        synchronized (gridLock) {
            int clampedW = clamp(newWidth, 1, MAX_WIDTH);
            int clampedH = clamp(newHeight, 1, MAX_HEIGHT);
            if (clampedW == this.width && clampedH == this.height) {
                return;
            }
            char[][] oldCells = this.cells;
            int[][] oldFg = this.fgColors;
            int[][] oldBg = this.bgColors;
            int oldW = this.width;
            int oldH = this.height;

            allocateGridLocked(clampedW, clampedH);
            int copyW = Math.min(oldW, clampedW);
            int copyH = Math.min(oldH, clampedH);
            for (int y = 0; y < clampedH; y++) {
                Arrays.fill(cells[y], ' ');
                Arrays.fill(fgColors[y], DEFAULT_FG);
                Arrays.fill(bgColors[y], DEFAULT_BG);
                if (y < copyH) {
                    System.arraycopy(oldCells[y], 0, cells[y], 0, copyW);
                    System.arraycopy(oldFg[y], 0, fgColors[y], 0, copyW);
                    System.arraycopy(oldBg[y], 0, bgColors[y], 0, copyW);
                }
                dirtyRows[y] = true;
            }
            this.cursorX = clamp(this.cursorX, 0, clampedW - 1);
            this.cursorY = clamp(this.cursorY, 0, clampedH - 1);
            this.savedCursorX = clamp(this.savedCursorX, 0, clampedW - 1);
            this.savedCursorY = clamp(this.savedCursorY, 0, clampedH - 1);
            this.pendingWrap = false;
            this.prevRenderedCursorX = -1;
            this.prevRenderedCursorY = -1;
            this.prevRenderedCursorVisible = false;
        }
    }

    public int getWidth() {
        synchronized (gridLock) {
            return width;
        }
    }

    public int getHeight() {
        synchronized (gridLock) {
            return height;
        }
    }

    public int getCursorX() {
        synchronized (gridLock) {
            return cursorX;
        }
    }

    public int getCursorY() {
        synchronized (gridLock) {
            return cursorY;
        }
    }

    public boolean isCursorVisible() {
        synchronized (gridLock) {
            return cursorVisible;
        }
    }

    public void setRenderCursor(boolean renderCursor) {
        synchronized (gridLock) {
            if (this.renderCursor != renderCursor) {
                this.renderCursor = renderCursor;
                markCursorRowsDirtyLocked();
            }
        }
    }

    public boolean isBellPending() {
        synchronized (gridLock) {
            return bellPending;
        }
    }

    public boolean consumeBell() {
        synchronized (gridLock) {
            boolean was = bellPending;
            bellPending = false;
            return was;
        }
    }

    public char getChar(int x, int y) {
        synchronized (gridLock) {
            return cells[y][x];
        }
    }

    public int getFgColor(int x, int y) {
        synchronized (gridLock) {
            return fgColors[y][x];
        }
    }

    public int getBgColor(int x, int y) {
        synchronized (gridLock) {
            return bgColors[y][x];
        }
    }

    public String getRowText(int y) {
        synchronized (gridLock) {
            return new String(cells[y]);
        }
    }

    public String getScreenText() {
        synchronized (gridLock) {
            StringBuilder sb = new StringBuilder(height * (width + 1));
            for (int y = 0; y < height; y++) {
                if (y > 0) {
                    sb.append('\n');
                }
                sb.append(cells[y]);
            }
            return sb.toString();
        }
    }

    public boolean isRowDirty(int y) {
        synchronized (gridLock) {
            return y >= 0 && y < height && (dirtyRows[y] || pendingFullScrollUp > 0);
        }
    }

    public boolean hasDirtyRows() {
        synchronized (gridLock) {
            return hasDirtyRowsLocked();
        }
    }

    private boolean hasDirtyRowsLocked() {
        if (pendingFullScrollUp > 0) {
            return true;
        }
        for (int y = 0; y < height; y++) {
            if (dirtyRows[y]) {
                return true;
            }
        }
        return false;
    }

    public void markAllDirty() {
        synchronized (gridLock) {
            markAllDirtyLocked();
        }
    }

    private void markAllDirtyLocked() {
        pendingFullScrollUp = 0;
        Arrays.fill(dirtyRows, true);
    }

    public boolean isGpuBound() {
        return gpuBound;
    }

    public String getBoundScreenAddress() {
        return boundScreenAddr;
    }

    /**
     * Attaches a {@link Uart16550Device} RX sink so standard VT100/ANSI terminal queries
     * ({@code ESC[6n}, {@code ESC[18t}, {@code ESC[5n}, {@code ESC[c}) feed replies directly into
     * guest UART RX.
     */
    public void setReplyUart(Uart16550Device uart) {
        synchronized (gridLock) {
            this.replyUart = uart;
        }
    }

    public Uart16550Device getReplyUart() {
        synchronized (gridLock) {
            return replyUart;
        }
    }

    public void invalidateGpuBinding() {
        synchronized (flushLock) {
            this.gpuBound = false;
            this.lastGpuFg = -1;
            this.lastGpuBg = -1;
            synchronized (gridLock) {
                this.prevRenderedCursorX = -1;
                this.prevRenderedCursorY = -1;
                this.prevRenderedCursorVisible = false;
                markAllDirtyLocked();
            }
        }
    }

    /**
     * Returns whether the bridge has pending visual updates and has not yet flushed on {@code worldTime}.
     */
    public boolean shouldFlush(long worldTime) {
        if (worldTime == lastFlushWorldTime && gpuBound) {
            return false;
        }
        if (!gpuBound) {
            return true;
        }
        synchronized (gridLock) {
            return hasDirtyRowsLocked() || hasCursorRenderChangedLocked();
        }
    }

    private boolean hasCursorRenderChangedLocked() {
        if (!renderCursor) {
            return prevRenderedCursorVisible;
        }
        return prevRenderedCursorVisible != cursorVisible
            || (cursorVisible && (prevRenderedCursorX != cursorX || prevRenderedCursorY != cursorY));
    }

    private void markCursorRowsDirtyLocked() {
        if (prevRenderedCursorY >= 0 && prevRenderedCursorY < height) {
            dirtyRows[prevRenderedCursorY] = true;
        }
        if (cursorY >= 0 && cursorY < height) {
            dirtyRows[cursorY] = true;
        }
    }

    /**
     * Convenience wrapper feeding a UTF-8 string into the terminal parser.
     */
    public void feedOutput(String text) {
        feedOutput(text, null);
    }

    public void feedOutput(String text, Uart16550Device replySink) {
        if (text == null || text.isEmpty()) {
            return;
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        feedOutput(bytes, 0, bytes.length, replySink);
    }

    /**
     * Parses raw UART output bytes into the internal framebuffer and marks dirty rows.
     * Safe and fast to call inside {@code runThreaded()} with zero OpenComputers invocations.
     */
    public void feedOutput(byte[] bytes) {
        feedOutput(bytes, null);
    }

    public void feedOutput(byte[] bytes, Uart16550Device replySink) {
        if (bytes == null || bytes.length == 0) {
            return;
        }
        feedOutput(bytes, 0, bytes.length, replySink);
    }

    public void feedOutput(byte[] bytes, int offset, int length) {
        feedOutput(bytes, offset, length, null);
    }

    public void feedOutput(byte[] bytes, int offset, int length, Uart16550Device replySink) {
        if (bytes == null || length <= 0) {
            return;
        }
        synchronized (gridLock) {
            Uart16550Device prevSink = this.activeReplyUart;
            this.activeReplyUart = (replySink != null) ? replySink : this.replyUart;
            try {
                int end = Math.min(bytes.length, offset + length);
                for (int i = Math.max(0, offset); i < end; i++) {
                    processByte(bytes[i] & 0xFF);
                }
            } finally {
                this.activeReplyUart = prevSink;
            }
        }
    }

    private void emitTerminalReply(String reply) {
        Uart16550Device sink = (activeReplyUart != null) ? activeReplyUart : replyUart;
        if (sink != null && reply != null && !reply.isEmpty()) {
            sink.pushRxBytes(reply.getBytes(StandardCharsets.US_ASCII));
        }
    }

    private void processByte(int b) {
        if (parserState == ParserState.NORMAL) {
            if (utf8Remaining > 0) {
                if ((b & 0xC0) == 0x80) {
                    utf8CodePoint = (utf8CodePoint << 6) | (b & 0x3F);
                    utf8Remaining--;
                    if (utf8Remaining == 0) {
                        putCodePoint(utf8CodePoint);
                    }
                    return;
                }
                // Invalid continuation byte: emit replacement char and process current byte normally.
                utf8Remaining = 0;
                putChar('\uFFFD');
            }

            if (b < 0x80) {
                processAsciiNormal(b);
            } else if ((b & 0xE0) == 0xC0) {
                utf8CodePoint = b & 0x1F;
                utf8Remaining = 1;
            } else if ((b & 0xF0) == 0xE0) {
                utf8CodePoint = b & 0x0F;
                utf8Remaining = 2;
            } else if ((b & 0xF8) == 0xF0) {
                utf8CodePoint = b & 0x07;
                utf8Remaining = 3;
            } else {
                putChar('\uFFFD');
            }
            return;
        }

        switch (parserState) {
            case ESC:
                processEscByte(b);
                break;
            case CSI:
                processCsiByte(b);
                break;
            case OSC:
                processOscByte(b);
                break;
            case OSC_ESC:
                if (b == '\\') {
                    parserState = ParserState.NORMAL;
                } else {
                    parserState = ParserState.OSC;
                }
                break;
            case CHARSET:
                // Consume the single charset designator byte (e.g. 'B', '0') and return to normal.
                parserState = ParserState.NORMAL;
                break;
            default:
                parserState = ParserState.NORMAL;
                break;
        }
    }

    private void processAsciiNormal(int b) {
        switch (b) {
            case 0x00:
                // NUL: ignore
                break;
            case 0x07: // BEL
                bellPending = true;
                break;
            case 0x08: // BS
                pendingWrap = false;
                if (cursorX > 0) {
                    cursorX--;
                }
                break;
            case 0x09: // HT (8-column tab stops)
                pendingWrap = false;
                cursorX = Math.min(width - 1, ((cursorX / 8) + 1) * 8);
                break;
            case 0x0A: // LF
            case 0x0B: // VT
            case 0x0C: // FF
                lineFeed();
                break;
            case 0x0D: // CR
                pendingWrap = false;
                cursorX = 0;
                break;
            case 0x1B: // ESC
                parserState = ParserState.ESC;
                break;
            case 0x7F: // DEL: ignore
                break;
            default:
                if (b >= 0x20) {
                    putChar((char) b);
                }
                break;
        }
    }

    private void processEscByte(int b) {
        switch (b) {
            case '[':
                parserState = ParserState.CSI;
                csiParamCount = 0;
                csiCurrentParam = 0;
                csiHasCurrentParam = false;
                csiPrefix = 0;
                break;
            case ']':
                parserState = ParserState.OSC;
                break;
            case '(':
            case ')':
            case '*':
            case '+':
                parserState = ParserState.CHARSET;
                break;
            case '7': // DECSC: save cursor & attributes
                saveCursor();
                parserState = ParserState.NORMAL;
                break;
            case '8': // DECRC: restore cursor & attributes
                restoreCursor();
                parserState = ParserState.NORMAL;
                break;
            case 'D': // IND: index (line feed)
                lineFeed();
                parserState = ParserState.NORMAL;
                break;
            case 'E': // NEL: next line (CR + LF)
                pendingWrap = false;
                cursorX = 0;
                lineFeed();
                parserState = ParserState.NORMAL;
                break;
            case 'M': // RI: reverse index
                reverseIndex();
                parserState = ParserState.NORMAL;
                break;
            case 'c': // RIS: full terminal reset
                resetLocked();
                break;
            default:
                parserState = ParserState.NORMAL;
                break;
        }
    }

    private void processOscByte(int b) {
        if (b == 0x07) {
            parserState = ParserState.NORMAL;
        } else if (b == 0x1B) {
            parserState = ParserState.OSC_ESC;
        }
    }

    private void processCsiByte(int b) {
        // C0 controls inside CSI still execute immediately per VT100.
        if (b < 0x20) {
            if (b == 0x1B) {
                parserState = ParserState.ESC;
            } else if (b == 0x18 || b == 0x1A) {
                parserState = ParserState.NORMAL;
            } else {
                processAsciiNormal(b);
            }
            return;
        }

        if (b >= '0' && b <= '9') {
            csiHasCurrentParam = true;
            if (csiCurrentParam < 10000) {
                csiCurrentParam = csiCurrentParam * 10 + (b - '0');
            }
            return;
        }

        if (b == ';') {
            pushCsiParam();
            return;
        }

        if (b >= 0x3C && b <= 0x3F) {
            // Private/secondary parameter prefix bytes ('<', '=', '>', '?').
            if (csiParamCount == 0 && !csiHasCurrentParam && csiPrefix == 0) {
                csiPrefix = (char) b;
            }
            return;
        }

        if (b >= 0x20 && b <= 0x2F) {
            // Intermediate bytes: ignore safely while staying in CSI.
            return;
        }

        if (b >= 0x40 && b <= 0x7E) {
            if (csiHasCurrentParam || csiParamCount > 0) {
                pushCsiParam();
            }
            executeCsi((char) b);
            parserState = ParserState.NORMAL;
            return;
        }

        parserState = ParserState.NORMAL;
    }

    private void pushCsiParam() {
        if (csiParamCount < MAX_CSI_PARAMS) {
            csiParams[csiParamCount++] = csiHasCurrentParam ? csiCurrentParam : 0;
        }
        csiCurrentParam = 0;
        csiHasCurrentParam = false;
    }

    private int csiParam(int index, int defaultVal) {
        if (index >= csiParamCount) {
            return defaultVal;
        }
        int v = csiParams[index];
        return v == 0 ? defaultVal : v;
    }

    private int csiParamRaw(int index, int defaultVal) {
        if (index >= csiParamCount) {
            return defaultVal;
        }
        return csiParams[index];
    }

    private void executeCsi(char finalChar) {
        if (csiPrefix == '?') {
            executePrivateCsi(finalChar);
            return;
        }
        if (csiPrefix == '>') {
            executeSecondaryCsi(finalChar);
            return;
        }
        if (csiPrefix != 0) {
            return;
        }

        switch (finalChar) {
            case 'A': { // CUU: cursor up
                int n = csiParam(0, 1);
                pendingWrap = false;
                int minRow = (cursorY >= scrollTop && cursorY <= scrollBottom) ? scrollTop : 0;
                cursorY = Math.max(minRow, cursorY - n);
                break;
            }
            case 'B': { // CUD: cursor down
                int n = csiParam(0, 1);
                pendingWrap = false;
                int maxRow = (cursorY >= scrollTop && cursorY <= scrollBottom) ? scrollBottom : height - 1;
                cursorY = Math.min(maxRow, cursorY + n);
                break;
            }
            case 'C': { // CUF: cursor forward (right)
                int n = csiParam(0, 1);
                pendingWrap = false;
                cursorX = Math.min(width - 1, cursorX + n);
                break;
            }
            case 'D': { // CUB: cursor back (left)
                int n = csiParam(0, 1);
                pendingWrap = false;
                cursorX = Math.max(0, cursorX - n);
                break;
            }
            case 'E': { // CNL: cursor next line
                int n = csiParam(0, 1);
                pendingWrap = false;
                cursorX = 0;
                cursorY = Math.min(height - 1, cursorY + n);
                break;
            }
            case 'F': { // CPL: cursor previous line
                int n = csiParam(0, 1);
                pendingWrap = false;
                cursorX = 0;
                cursorY = Math.max(0, cursorY - n);
                break;
            }
            case 'G': // CHA: cursor horizontal absolute
            case '`': {
                int col = csiParam(0, 1) - 1;
                pendingWrap = false;
                cursorX = clamp(col, 0, width - 1);
                break;
            }
            case 'd': { // VPA: vertical position absolute
                int row = csiParam(0, 1) - 1;
                pendingWrap = false;
                cursorY = clamp(row, 0, height - 1);
                break;
            }
            case 'H': // CUP: cursor position
            case 'f': { // HVP: horizontal and vertical position
                int row = csiParam(0, 1) - 1;
                int col = csiParam(1, 1) - 1;
                pendingWrap = false;
                cursorY = clamp(row, 0, height - 1);
                cursorX = clamp(col, 0, width - 1);
                break;
            }
            case 'J': { // ED: erase display
                eraseDisplay(csiParamRaw(0, 0));
                break;
            }
            case 'K': { // EL: erase in line
                eraseLine(csiParamRaw(0, 0));
                break;
            }
            case 'L': { // IL: insert lines
                if (cursorY >= scrollTop && cursorY <= scrollBottom) {
                    scrollDown(cursorY, scrollBottom, csiParam(0, 1));
                }
                break;
            }
            case 'M': { // DL: delete lines
                if (cursorY >= scrollTop && cursorY <= scrollBottom) {
                    scrollUp(cursorY, scrollBottom, csiParam(0, 1));
                }
                break;
            }
            case 'P': { // DCH: delete characters
                deleteChars(csiParam(0, 1));
                break;
            }
            case '@': { // ICH: insert blank characters
                insertChars(csiParam(0, 1));
                break;
            }
            case 'X': { // ECH: erase characters
                eraseChars(csiParam(0, 1));
                break;
            }
            case 'S': { // SU: scroll up
                scrollUp(scrollTop, scrollBottom, csiParam(0, 1));
                break;
            }
            case 'T': { // SD: scroll down
                scrollDown(scrollTop, scrollBottom, csiParam(0, 1));
                break;
            }
            case 'm': { // SGR: select graphic rendition
                applySgr();
                break;
            }
            case 's': { // SCP: save cursor position
                saveCursor();
                break;
            }
            case 'u': { // RCP: restore cursor position
                restoreCursor();
                break;
            }
            case 'n': { // DSR: Device Status Report
                int mode = csiParamRaw(0, 0);
                if (mode == 6) {
                    // CPR: Cursor Position Report (1-based row;col)
                    emitTerminalReply("\033[" + (cursorY + 1) + ";" + (cursorX + 1) + "R");
                } else if (mode == 5) {
                    // Device Status OK
                    emitTerminalReply("\033[0n");
                }
                break;
            }
            case 't': { // XTWINOPS: window manipulation / size query
                int op = csiParamRaw(0, 0);
                if (op == 14) {
                    // Report text area size in pixels (standard 8x16 character cell): ESC[4;<heightPx>;<widthPx>t
                    emitTerminalReply("\033[4;" + (height * 16) + ";" + (width * 8) + "t");
                } else if (op == 18) {
                    // Report text area size in characters: ESC[8;<rows>;<cols>t
                    emitTerminalReply("\033[8;" + height + ";" + width + "t");
                } else if (op == 19) {
                    // Report screen size in characters: ESC[9;<rows>;<cols>t
                    emitTerminalReply("\033[9;" + height + ";" + width + "t");
                }
                break;
            }
            case 'c': { // DA1: Primary Device Attributes (VT100 with AVO)
                if (csiParamRaw(0, 0) == 0) {
                    emitTerminalReply("\033[?1;2c");
                }
                break;
            }
            case 'r': { // DECSTBM: set top and bottom scroll margins
                int top = csiParam(0, 1) - 1;
                int bottom = csiParam(1, height) - 1;
                top = clamp(top, 0, height - 1);
                bottom = clamp(bottom, 0, height - 1);
                if (top < bottom) {
                    scrollTop = top;
                    scrollBottom = bottom;
                } else {
                    scrollTop = 0;
                    scrollBottom = height - 1;
                }
                cursorX = 0;
                cursorY = 0;
                pendingWrap = false;
                break;
            }
            default:
                break;
        }
    }

    private void executePrivateCsi(char finalChar) {
        if (finalChar == 'n') {
            int mode = csiParamRaw(0, 0);
            if (mode == 6) {
                // DECXCPR: Extended Cursor Position Report (1-based row;col)
                emitTerminalReply("\033[?" + (cursorY + 1) + ";" + (cursorX + 1) + "R");
            } else if (mode == 5) {
                emitTerminalReply("\033[?0n");
            }
            return;
        }
        if (finalChar != 'h' && finalChar != 'l') {
            return;
        }
        boolean enable = (finalChar == 'h');
        for (int i = 0; i < csiParamCount; i++) {
            int mode = csiParams[i];
            if (mode == 25) {
                if (cursorVisible != enable) {
                    cursorVisible = enable;
                    markCursorRowsDirtyLocked();
                }
            }
        }
    }

    private void executeSecondaryCsi(char finalChar) {
        if (finalChar == 'c' && csiParamRaw(0, 0) == 0) {
            // DA2: Secondary Device Attributes (VT100/xterm-compatible terminal)
            emitTerminalReply("\033[>0;10;1c");
        }
    }

    private void applySgr() {
        if (csiParamCount == 0) {
            resetAttributes();
            return;
        }
        for (int i = 0; i < csiParamCount; i++) {
            int p = csiParams[i];
            if (p == 0) {
                resetAttributes();
            } else if (p == 1) {
                bold = true;
                if (currentFgPaletteIdx >= 0 && currentFgPaletteIdx < 8) {
                    currentFg = ANSI_PALETTE[currentFgPaletteIdx + 8];
                }
            } else if (p == 2 || p == 22) {
                bold = false;
                if (currentFgPaletteIdx >= 0 && currentFgPaletteIdx < 8) {
                    currentFg = ANSI_PALETTE[currentFgPaletteIdx];
                }
            } else if (p == 7) {
                reverse = true;
            } else if (p == 27) {
                reverse = false;
            } else if (p >= 30 && p <= 37) {
                int idx = p - 30;
                currentFgPaletteIdx = idx;
                currentFg = ANSI_PALETTE[bold ? idx + 8 : idx];
            } else if (p == 38) {
                i = parseExtendedColor(i, true);
            } else if (p == 39) {
                currentFgPaletteIdx = -1;
                currentFg = DEFAULT_FG;
            } else if (p >= 40 && p <= 47) {
                currentBg = ANSI_PALETTE[p - 40];
            } else if (p == 48) {
                i = parseExtendedColor(i, false);
            } else if (p == 49) {
                currentBg = DEFAULT_BG;
            } else if (p >= 90 && p <= 97) {
                int idx = (p - 90) + 8;
                currentFgPaletteIdx = idx;
                currentFg = ANSI_PALETTE[idx];
            } else if (p >= 100 && p <= 107) {
                currentBg = ANSI_PALETTE[(p - 100) + 8];
            }
        }
    }

    private int parseExtendedColor(int index, boolean foreground) {
        if (index + 1 >= csiParamCount) {
            return index;
        }
        int mode = csiParams[index + 1];
        if (mode == 5 && index + 2 < csiParamCount) {
            int rgb = ansi256ToRgb(csiParams[index + 2]);
            if (foreground) {
                currentFgPaletteIdx = -1;
                currentFg = rgb;
            } else {
                currentBg = rgb;
            }
            return index + 2;
        }
        if (mode == 2 && index + 4 < csiParamCount) {
            int r = clamp(csiParams[index + 2], 0, 255);
            int g = clamp(csiParams[index + 3], 0, 255);
            int b = clamp(csiParams[index + 4], 0, 255);
            int rgb = (r << 16) | (g << 8) | b;
            if (foreground) {
                currentFgPaletteIdx = -1;
                currentFg = rgb;
            } else {
                currentBg = rgb;
            }
            return index + 4;
        }
        return index;
    }

    private static int ansi256ToRgb(int n) {
        int idx = clamp(n, 0, 255);
        if (idx < 16) {
            return ANSI_PALETTE[idx];
        }
        if (idx < 232) {
            int c = idx - 16;
            int r = (c / 36) % 6;
            int g = (c / 6) % 6;
            int b = c % 6;
            int rv = (r == 0) ? 0 : 55 + r * 40;
            int gv = (g == 0) ? 0 : 55 + g * 40;
            int bv = (b == 0) ? 0 : 55 + b * 40;
            return (rv << 16) | (gv << 8) | bv;
        }
        int gray = 8 + (idx - 232) * 10;
        return (gray << 16) | (gray << 8) | gray;
    }

    private void resetAttributes() {
        currentFg = DEFAULT_FG;
        currentBg = DEFAULT_BG;
        currentFgPaletteIdx = -1;
        bold = false;
        reverse = false;
    }

    private int effectiveFg() {
        return reverse ? currentBg : currentFg;
    }

    private int effectiveBg() {
        return reverse ? currentFg : currentBg;
    }

    private void saveCursor() {
        savedCursorX = cursorX;
        savedCursorY = cursorY;
        savedPendingWrap = pendingWrap;
        savedFg = currentFg;
        savedBg = currentBg;
        savedFgPaletteIdx = currentFgPaletteIdx;
        savedBold = bold;
        savedReverse = reverse;
    }

    private void restoreCursor() {
        cursorX = clamp(savedCursorX, 0, width - 1);
        cursorY = clamp(savedCursorY, 0, height - 1);
        pendingWrap = savedPendingWrap;
        currentFg = savedFg;
        currentBg = savedBg;
        currentFgPaletteIdx = savedFgPaletteIdx;
        bold = savedBold;
        reverse = savedReverse;
    }

    private void putCodePoint(int cp) {
        if (cp < 0x20 || cp == 0x7F) {
            return;
        }
        if (cp <= 0xFFFF) {
            putChar((char) cp);
        } else {
            putChar('?');
        }
    }

    private void putChar(char ch) {
        if (pendingWrap) {
            pendingWrap = false;
            cursorX = 0;
            lineFeed();
        }
        int fg = effectiveFg();
        int bg = effectiveBg();
        if (cells[cursorY][cursorX] != ch || fgColors[cursorY][cursorX] != fg || bgColors[cursorY][cursorX] != bg) {
            cells[cursorY][cursorX] = ch;
            fgColors[cursorY][cursorX] = fg;
            bgColors[cursorY][cursorX] = bg;
            dirtyRows[cursorY] = true;
        }
        if (cursorX >= width - 1) {
            pendingWrap = true;
        } else {
            cursorX++;
        }
    }

    private void lineFeed() {
        pendingWrap = false;
        if (cursorY == scrollBottom) {
            scrollUp(scrollTop, scrollBottom, 1);
        } else if (cursorY < height - 1) {
            cursorY++;
        }
    }

    private void reverseIndex() {
        pendingWrap = false;
        if (cursorY == scrollTop) {
            scrollDown(scrollTop, scrollBottom, 1);
        } else if (cursorY > 0) {
            cursorY--;
        }
    }

    private void scrollUp(int top, int bottom, int lines) {
        if (top < 0 || bottom >= height || top > bottom || lines <= 0) {
            return;
        }
        int regionHeight = bottom - top + 1;
        int shift = Math.min(lines, regionHeight);
        int fg = effectiveFg();
        int bg = effectiveBg();

        if (top == 0 && bottom == height - 1) {
            for (int step = 0; step < shift; step++) {
                char[] recycledCells = cells[0];
                int[] recycledFg = fgColors[0];
                int[] recycledBg = bgColors[0];
                for (int y = 0; y < bottom; y++) {
                    cells[y] = cells[y + 1];
                    fgColors[y] = fgColors[y + 1];
                    bgColors[y] = bgColors[y + 1];
                    dirtyRows[y] = dirtyRows[y + 1];
                }
                cells[bottom] = recycledCells;
                fgColors[bottom] = recycledFg;
                bgColors[bottom] = recycledBg;
                Arrays.fill(recycledCells, ' ');
                Arrays.fill(recycledFg, fg);
                Arrays.fill(recycledBg, bg);
                dirtyRows[bottom] = true;
            }
            if (pendingFullScrollUp + shift < height) {
                pendingFullScrollUp += shift;
            } else {
                pendingFullScrollUp = 0;
                Arrays.fill(dirtyRows, true);
            }
            return;
        }

        // Partial scroll region: cancel pending full-screen copy fast-path to keep GPU state exact.
        if (pendingFullScrollUp > 0) {
            pendingFullScrollUp = 0;
            Arrays.fill(dirtyRows, true);
        }
        for (int step = 0; step < shift; step++) {
            char[] recycledCells = cells[top];
            int[] recycledFg = fgColors[top];
            int[] recycledBg = bgColors[top];
            for (int y = top; y < bottom; y++) {
                cells[y] = cells[y + 1];
                fgColors[y] = fgColors[y + 1];
                bgColors[y] = bgColors[y + 1];
            }
            cells[bottom] = recycledCells;
            fgColors[bottom] = recycledFg;
            bgColors[bottom] = recycledBg;
            Arrays.fill(recycledCells, ' ');
            Arrays.fill(recycledFg, fg);
            Arrays.fill(recycledBg, bg);
        }
        for (int y = top; y <= bottom; y++) {
            dirtyRows[y] = true;
        }
    }

    private void scrollDown(int top, int bottom, int lines) {
        if (top < 0 || bottom >= height || top > bottom || lines <= 0) {
            return;
        }
        if (pendingFullScrollUp > 0) {
            pendingFullScrollUp = 0;
            Arrays.fill(dirtyRows, true);
        }
        int regionHeight = bottom - top + 1;
        int shift = Math.min(lines, regionHeight);
        int fg = effectiveFg();
        int bg = effectiveBg();

        for (int step = 0; step < shift; step++) {
            char[] recycledCells = cells[bottom];
            int[] recycledFg = fgColors[bottom];
            int[] recycledBg = bgColors[bottom];
            for (int y = bottom; y > top; y--) {
                cells[y] = cells[y - 1];
                fgColors[y] = fgColors[y - 1];
                bgColors[y] = bgColors[y - 1];
            }
            cells[top] = recycledCells;
            fgColors[top] = recycledFg;
            bgColors[top] = recycledBg;
            Arrays.fill(recycledCells, ' ');
            Arrays.fill(recycledFg, fg);
            Arrays.fill(recycledBg, bg);
        }
        for (int y = top; y <= bottom; y++) {
            dirtyRows[y] = true;
        }
    }

    private void eraseDisplay(int mode) {
        int fg = effectiveFg();
        int bg = effectiveBg();
        if (mode == 0) {
            clearRowRange(cursorY, cursorX, width, fg, bg);
            for (int y = cursorY + 1; y < height; y++) {
                clearRow(y, fg, bg);
            }
        } else if (mode == 1) {
            for (int y = 0; y < cursorY; y++) {
                clearRow(y, fg, bg);
            }
            clearRowRange(cursorY, 0, Math.min(width, cursorX + 1), fg, bg);
        } else if (mode == 2 || mode == 3) {
            pendingFullScrollUp = 0;
            for (int y = 0; y < height; y++) {
                clearRow(y, fg, bg);
            }
        }
    }

    private void eraseLine(int mode) {
        int fg = effectiveFg();
        int bg = effectiveBg();
        if (mode == 0) {
            clearRowRange(cursorY, cursorX, width, fg, bg);
        } else if (mode == 1) {
            clearRowRange(cursorY, 0, Math.min(width, cursorX + 1), fg, bg);
        } else if (mode == 2) {
            clearRow(cursorY, fg, bg);
        }
    }

    private void deleteChars(int count) {
        pendingWrap = false;
        int n = Math.min(count, width - cursorX);
        if (n <= 0) {
            return;
        }
        int remain = width - cursorX - n;
        if (remain > 0) {
            System.arraycopy(cells[cursorY], cursorX + n, cells[cursorY], cursorX, remain);
            System.arraycopy(fgColors[cursorY], cursorX + n, fgColors[cursorY], cursorX, remain);
            System.arraycopy(bgColors[cursorY], cursorX + n, bgColors[cursorY], cursorX, remain);
        }
        clearRowRange(cursorY, width - n, width, effectiveFg(), effectiveBg());
        dirtyRows[cursorY] = true;
    }

    private void insertChars(int count) {
        pendingWrap = false;
        int n = Math.min(count, width - cursorX);
        if (n <= 0) {
            return;
        }
        int remain = width - cursorX - n;
        if (remain > 0) {
            System.arraycopy(cells[cursorY], cursorX, cells[cursorY], cursorX + n, remain);
            System.arraycopy(fgColors[cursorY], cursorX, fgColors[cursorY], cursorX + n, remain);
            System.arraycopy(bgColors[cursorY], cursorX, bgColors[cursorY], cursorX + n, remain);
        }
        clearRowRange(cursorY, cursorX, cursorX + n, effectiveFg(), effectiveBg());
        dirtyRows[cursorY] = true;
    }

    private void eraseChars(int count) {
        pendingWrap = false;
        int end = Math.min(width, cursorX + count);
        clearRowRange(cursorY, cursorX, end, effectiveFg(), effectiveBg());
    }

    private void clearRow(int y, int fg, int bg) {
        Arrays.fill(cells[y], ' ');
        Arrays.fill(fgColors[y], fg);
        Arrays.fill(bgColors[y], bg);
        dirtyRows[y] = true;
    }

    private void clearRowRange(int y, int startX, int endX, int fg, int bg) {
        int s = clamp(startX, 0, width);
        int e = clamp(endX, s, width);
        if (s >= e) {
            return;
        }
        Arrays.fill(cells[y], s, e, ' ');
        Arrays.fill(fgColors[y], s, e, fg);
        Arrays.fill(bgColors[y], s, e, bg);
        dirtyRows[y] = true;
    }

    private void ensureSnapshotCapacity(int w, int h) {
        if (snapWidth == w && snapHeight == h && snapCells != null) {
            return;
        }
        snapWidth = w;
        snapHeight = h;
        snapCells = new char[h][w];
        snapFgColors = new int[h][w];
        snapBgColors = new int[h][w];
        snapDirtyRows = new boolean[h];
    }

    /**
     * Flushes dirty terminal rows to the OpenComputers GPU using a thread-safe dirty-row snapshot
     * and {@code gpu.copy()} scroll fast-path.
     *
     * <p>
     * Safe to invoke from the Minecraft server thread (via Forge {@code ServerTickEvent} or
     * {@code runSynchronized()}) concurrently with the RISC-V CPU worker thread calling
     * {@link #feedOutput}. Binds the GPU to {@code screenAddr} and queries its resolution once
     * (relying on {@code screen_resized} signals thereafter instead of polling
     * {@code getResolution}/{@code getViewport} on every flush).
     */
    public void flushToGpu(Machine machine, String gpuAddr, String screenAddr) {
        if (machine == null || gpuAddr == null || gpuAddr.isEmpty()) {
            return;
        }

        synchronized (flushLock) {
            boolean needsBind = !gpuBound || !gpuAddr.equals(boundGpuAddr)
                || (boundScreenAddr == null && screenAddr != null && !screenAddr.isEmpty());
            if (needsBind) {
                if (!bindAndQueryResolutionLocked(machine, gpuAddr, screenAddr)) {
                    return;
                }
            }

            final int w;
            final int h;
            final long snapGen;
            final int snapScroll;
            final boolean useCopyScroll;
            final int curX;
            final int curY;
            final boolean drawCur;

            synchronized (gridLock) {
                w = this.width;
                h = this.height;
                snapGen = this.gridGeneration;

                int pendingScroll = this.pendingFullScrollUp;
                if (pendingScroll > 0 && pendingScroll < h) {
                    if (prevRenderedCursorVisible) {
                        int shiftedOldY = prevRenderedCursorY - pendingScroll;
                        if (shiftedOldY >= 0 && shiftedOldY < h) {
                            dirtyRows[shiftedOldY] = true;
                        }
                    }
                    if (renderCursor && cursorVisible && cursorY >= 0 && cursorY < h) {
                        dirtyRows[cursorY] = true;
                    }
                } else if (hasCursorRenderChangedLocked()) {
                    markCursorRowsDirtyLocked();
                }

                int dirtyCount = 0;
                for (int y = 0; y < h; y++) {
                    if (dirtyRows[y]) {
                        dirtyCount++;
                    }
                }

                if (pendingScroll == 0 && dirtyCount == 0) {
                    lastFlushWorldTime = machine.worldTime();
                    return;
                }

                useCopyScroll = (pendingScroll > 0 && pendingScroll < h && dirtyCount < h);
                if (!useCopyScroll && pendingScroll > 0) {
                    // Full screen already dirty or scroll >= height: repaint all rows without gpu.copy().
                    Arrays.fill(dirtyRows, true);
                    dirtyCount = h;
                    snapScroll = 0;
                } else {
                    snapScroll = pendingScroll;
                }
                this.pendingFullScrollUp = 0;

                ensureSnapshotCapacity(w, h);
                for (int y = 0; y < h; y++) {
                    if (dirtyRows[y]) {
                        System.arraycopy(cells[y], 0, snapCells[y], 0, w);
                        System.arraycopy(fgColors[y], 0, snapFgColors[y], 0, w);
                        System.arraycopy(bgColors[y], 0, snapBgColors[y], 0, w);
                        snapDirtyRows[y] = true;
                        dirtyRows[y] = false;
                    } else {
                        snapDirtyRows[y] = false;
                    }
                }
                curX = this.cursorX;
                curY = this.cursorY;
                drawCur = this.renderCursor && this.cursorVisible;
            }

            boolean copyPerformed = false;
            int nextRowToFlush = 0;
            try {
                if (useCopyScroll) {
                    Object[] copyRes = machine.invoke(
                        gpuAddr,
                        "copy",
                        new Object[] { Integer.valueOf(1), Integer.valueOf(snapScroll + 1), Integer.valueOf(w),
                            Integer.valueOf(h - snapScroll), Integer.valueOf(0), Integer.valueOf(-snapScroll) });
                    boolean copyOk = copyRes != null && copyRes.length >= 1 && Boolean.TRUE.equals(copyRes[0]);
                    if (copyOk) {
                        copyPerformed = true;
                    } else {
                        // Fallback when a GPU or mock does not confirm copy(): repaint all rows cleanly.
                        synchronized (gridLock) {
                            if (this.gridGeneration == snapGen && this.width == w && this.height == h) {
                                for (int y = 0; y < h; y++) {
                                    if (!snapDirtyRows[y]) {
                                        System.arraycopy(cells[y], 0, snapCells[y], 0, w);
                                        System.arraycopy(fgColors[y], 0, snapFgColors[y], 0, w);
                                        System.arraycopy(bgColors[y], 0, snapBgColors[y], 0, w);
                                        snapDirtyRows[y] = true;
                                        dirtyRows[y] = false;
                                    }
                                }
                            }
                        }
                    }
                }

                for (int y = 0; y < h; y++) {
                    nextRowToFlush = y;
                    if (!snapDirtyRows[y]) {
                        continue;
                    }
                    flushSnapshotRow(
                        machine,
                        gpuAddr,
                        y,
                        w,
                        snapCells[y],
                        snapFgColors[y],
                        snapBgColors[y],
                        drawCur,
                        curX,
                        curY,
                        snapRunBuf);
                    snapDirtyRows[y] = false;
                }

                synchronized (gridLock) {
                    if (this.gridGeneration == snapGen) {
                        prevRenderedCursorX = curX;
                        prevRenderedCursorY = curY;
                        prevRenderedCursorVisible = drawCur;
                    }
                }
                lastFlushWorldTime = machine.worldTime();
            } catch (LimitReachedException ignored) {
                // Restore unflushed dirty rows / scroll state so the next server tick completes repainting.
                synchronized (gridLock) {
                    if (this.gridGeneration == snapGen && this.width == w && this.height == h) {
                        if (this.pendingFullScrollUp > 0) {
                            markAllDirtyLocked();
                        } else if (useCopyScroll && !copyPerformed) {
                            this.pendingFullScrollUp = snapScroll;
                            for (int r = 0; r < h; r++) {
                                if (snapDirtyRows[r]) {
                                    dirtyRows[r] = true;
                                }
                            }
                        } else {
                            for (int r = nextRowToFlush; r < h; r++) {
                                if (snapDirtyRows[r]) {
                                    dirtyRows[r] = true;
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // GPU or screen may have been disconnected; re-bind and repaint on next flush.
                gpuBound = false;
                lastGpuFg = -1;
                lastGpuBg = -1;
                synchronized (gridLock) {
                    prevRenderedCursorX = -1;
                    prevRenderedCursorY = -1;
                    prevRenderedCursorVisible = false;
                    markAllDirtyLocked();
                }
            }
        }
    }

    /**
     * Binds the GPU (if not already bound to an active screen) and synchronizes this console's
     * dimensions from the live OC GPU/Screen resolution. Safe to invoke on the server thread
     * before booting UEFI/Linux so firmware and kernel output match the real OC screen immediately.
     */
    public boolean syncResolutionFromGpu(Machine machine, String gpuAddr, String screenAddr) {
        if (machine == null || gpuAddr == null || gpuAddr.isEmpty()) {
            return false;
        }
        synchronized (flushLock) {
            return bindAndQueryResolutionLocked(machine, gpuAddr, screenAddr);
        }
    }

    /**
     * Applies a live OpenComputers {@code screen_resized(screenAddress, newWidth, newHeight)}
     * signal, resizing the internal terminal buffer and marking all rows dirty for repaint.
     *
     * @return {@code true} if the signal applied to the active screen and dimensions are valid
     */
    public boolean handleScreenResized(String screenAddr, int newWidth, int newHeight) {
        if (newWidth <= 0 || newHeight <= 0) {
            return false;
        }
        String bound = this.boundScreenAddr;
        if (bound != null && !bound.isEmpty()
            && screenAddr != null
            && !screenAddr.isEmpty()
            && !bound.equals(screenAddr)) {
            return false;
        }
        resize(newWidth, newHeight);
        return true;
    }

    private boolean bindAndQueryResolutionLocked(Machine machine, String gpuAddr, String screenAddr) {
        try {
            // Ensure active buffer is the screen (index 0) rather than an off-screen VRAM buffer.
            try {
                machine.invoke(gpuAddr, "setActiveBuffer", new Object[] { Integer.valueOf(0) });
            } catch (Exception ignored) {}

            // Prefer the GPU's already-active bound screen when present so custom resolutions
            // or multi-screen setups are respected; otherwise bind the discovered screen.
            String activeScreen = null;
            try {
                Object[] screenRes = machine.invoke(gpuAddr, "getScreen", new Object[0]);
                if (screenRes != null && screenRes.length >= 1 && screenRes[0] instanceof String) {
                    String s = (String) screenRes[0];
                    if (!s.isEmpty()) {
                        activeScreen = s;
                    }
                }
            } catch (Exception ignored) {}

            String targetScreen = activeScreen;
            boolean resized = false;
            if (targetScreen != null) {
                resized = queryLiveGpuDimensions(machine, gpuAddr);
            }

            if (!resized && screenAddr != null && !screenAddr.isEmpty()) {
                machine.invoke(gpuAddr, "bind", new Object[] { screenAddr });
                targetScreen = screenAddr;
                resized = queryLiveGpuDimensions(machine, gpuAddr);
            }

            if (!resized) {
                resized = queryLiveGpuDimensions(machine, gpuAddr);
            }

            if (!resized) {
                gpuBound = false;
                return false;
            }

            gpuBound = true;
            boundGpuAddr = gpuAddr;
            boundScreenAddr = targetScreen;
            lastGpuFg = -1;
            lastGpuBg = -1;
            markAllDirty();
            return true;
        } catch (Exception ignored) {
            gpuBound = false;
            return false;
        }
    }

    private boolean queryLiveGpuDimensions(Machine machine, String gpuAddr) {
        int[] res = queryGpuDimensions(machine, gpuAddr, "getResolution");
        if (res == null) {
            res = queryGpuDimensions(machine, gpuAddr, "maxResolution");
        }
        int[] viewport = queryGpuDimensions(machine, gpuAddr, "getViewport");
        int effectiveW;
        int effectiveH;
        if (res != null && viewport != null) {
            effectiveW = Math.min(res[0], viewport[0]);
            effectiveH = Math.min(res[1], viewport[1]);
        } else if (res != null) {
            effectiveW = res[0];
            effectiveH = res[1];
        } else if (viewport != null) {
            effectiveW = viewport[0];
            effectiveH = viewport[1];
        } else {
            return false;
        }
        if (effectiveW <= 0 || effectiveH <= 0) {
            return false;
        }
        resize(effectiveW, effectiveH);
        return true;
    }

    private static int[] queryGpuDimensions(Machine machine, String gpuAddr, String method) {
        try {
            Object[] res = machine.invoke(gpuAddr, method, new Object[0]);
            if (res != null && res.length >= 2 && res[0] instanceof Number && res[1] instanceof Number) {
                int gpuW = ((Number) res[0]).intValue();
                int gpuH = ((Number) res[1]).intValue();
                if (gpuW > 0 && gpuH > 0) {
                    return new int[] { gpuW, gpuH };
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void flushSnapshotRow(Machine machine, String gpuAddr, int y, int rowWidth, char[] rowChars, int[] rowFg,
        int[] rowBg, boolean drawCursor, int curX, int curY, StringBuilder runBuf) throws Exception {
        boolean drawCursorHere = drawCursor && y == curY && curX >= 0 && curX < rowWidth;

        int x = 0;
        while (x < rowWidth) {
            int runFg = cellRenderFg(rowFg[x], rowBg[x], drawCursorHere && x == curX);
            int runBg = cellRenderBg(rowFg[x], rowBg[x], drawCursorHere && x == curX);
            int runStart = x;
            runBuf.setLength(0);

            while (x < rowWidth) {
                boolean isCur = drawCursorHere && x == curX;
                int cFg = cellRenderFg(rowFg[x], rowBg[x], isCur);
                int cBg = cellRenderBg(rowFg[x], rowBg[x], isCur);
                if (cFg != runFg || cBg != runBg) {
                    break;
                }
                char ch = rowChars[x];
                runBuf.append(ch == '\0' ? ' ' : ch);
                x++;
            }

            if (runFg != lastGpuFg) {
                machine.invoke(gpuAddr, "setForeground", new Object[] { Integer.valueOf(runFg) });
                lastGpuFg = runFg;
            }
            if (runBg != lastGpuBg) {
                machine.invoke(gpuAddr, "setBackground", new Object[] { Integer.valueOf(runBg) });
                lastGpuBg = runBg;
            }
            machine.invoke(
                gpuAddr,
                "set",
                new Object[] { Integer.valueOf(runStart + 1), Integer.valueOf(y + 1), runBuf.toString() });
        }
    }

    private static int cellRenderFg(int fg, int bg, boolean isCursor) {
        if (!isCursor) {
            return fg;
        }
        return (fg == bg) ? DEFAULT_BG : bg;
    }

    private static int cellRenderBg(int fg, int bg, boolean isCursor) {
        if (!isCursor) {
            return bg;
        }
        return (fg == bg) ? DEFAULT_FG : fg;
    }

    /**
     * Translates an OpenComputers {@code key_down} event into Linux terminal UART RX bytes.
     */
    public void feedKeyDown(Uart16550Device uart, int charCode, int keyCode) {
        if (uart == null) {
            return;
        }

        // Standard control keys (by charCode or LWJGL keyCode).
        if (charCode == 13 || keyCode == 28 || keyCode == 156) {
            uart.pushRxByte('\r');
            return;
        }
        if (charCode == 8 || keyCode == 14) {
            uart.pushRxByte(0x7F);
            return;
        }
        if (charCode == 9 || keyCode == 15) {
            uart.pushRxByte('\t');
            return;
        }
        if (charCode == 27 || keyCode == 1) {
            uart.pushRxByte(0x1B);
            return;
        }

        // Navigation and editing keys (LWJGL scan codes).
        switch (keyCode) {
            case 200: // Up
                uart.pushRxBytes(SEQ_UP);
                return;
            case 208: // Down
                uart.pushRxBytes(SEQ_DOWN);
                return;
            case 205: // Right
                uart.pushRxBytes(SEQ_RIGHT);
                return;
            case 203: // Left
                uart.pushRxBytes(SEQ_LEFT);
                return;
            case 199: // Home
                uart.pushRxBytes(SEQ_HOME);
                return;
            case 207: // End
                uart.pushRxBytes(SEQ_END);
                return;
            case 211: // Delete
                uart.pushRxBytes(SEQ_DELETE);
                return;
            case 210: // Insert
                uart.pushRxBytes(SEQ_INSERT);
                return;
            case 201: // Page Up
                uart.pushRxBytes(SEQ_PGUP);
                return;
            case 209: // Page Down
                uart.pushRxBytes(SEQ_PGDN);
                return;
            default:
                break;
        }

        // Ctrl+A..Z (1..26), Ctrl+[\]^_ (28..31), and printable ASCII (32..126).
        if ((charCode >= 1 && charCode <= 31) || (charCode >= 32 && charCode <= 126)) {
            uart.pushRxByte(charCode);
        } else if (charCode >= 128 && charCode <= 0xFFFF) {
            byte[] utf8 = String.valueOf((char) charCode)
                .getBytes(StandardCharsets.UTF_8);
            uart.pushRxBytes(utf8);
        }
    }

    /**
     * Feeds pasted clipboard text into the Linux UART RX buffer as UTF-8 bytes.
     */
    public void feedClipboard(Uart16550Device uart, String text) {
        if (uart == null || text == null || text.isEmpty()) {
            return;
        }
        uart.pushRxBytes(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Saves terminal framebuffer, cursor, color attributes, and GPU binding addresses to NBT.
     */
    public void save(NBTTagCompound nbt) {
        synchronized (flushLock) {
            if (boundGpuAddr != null) {
                nbt.setString("boundGpuAddr", boundGpuAddr);
            }
            if (boundScreenAddr != null) {
                nbt.setString("boundScreenAddr", boundScreenAddr);
            }
            synchronized (gridLock) {
                nbt.setInteger("width", width);
                nbt.setInteger("height", height);
                nbt.setInteger("cursorX", cursorX);
                nbt.setInteger("cursorY", cursorY);
                nbt.setBoolean("pendingWrap", pendingWrap);
                nbt.setInteger("savedCursorX", savedCursorX);
                nbt.setInteger("savedCursorY", savedCursorY);
                nbt.setBoolean("savedPendingWrap", savedPendingWrap);
                nbt.setInteger("savedFg", savedFg);
                nbt.setInteger("savedBg", savedBg);
                nbt.setInteger("savedFgIdx", savedFgPaletteIdx);
                nbt.setBoolean("savedBold", savedBold);
                nbt.setBoolean("savedReverse", savedReverse);
                nbt.setInteger("scrollTop", scrollTop);
                nbt.setInteger("scrollBottom", scrollBottom);
                nbt.setInteger("currentFg", currentFg);
                nbt.setInteger("currentBg", currentBg);
                nbt.setInteger("currentFgIdx", currentFgPaletteIdx);
                nbt.setBoolean("bold", bold);
                nbt.setBoolean("reverse", reverse);
                nbt.setBoolean("cursorVisible", cursorVisible);
                nbt.setBoolean("bellPending", bellPending);

                int total = width * height;
                StringBuilder flatChars = new StringBuilder(total);
                int[] flatFg = new int[total];
                int[] flatBg = new int[total];
                int idx = 0;
                for (int y = 0; y < height; y++) {
                    flatChars.append(cells[y], 0, width);
                    System.arraycopy(fgColors[y], 0, flatFg, idx, width);
                    System.arraycopy(bgColors[y], 0, flatBg, idx, width);
                    idx += width;
                }
                nbt.setByteArray(
                    "cellsUtf8",
                    flatChars.toString()
                        .getBytes(StandardCharsets.UTF_8));
                nbt.setIntArray("fgColors", flatFg);
                nbt.setIntArray("bgColors", flatBg);
            }
        }
    }

    /**
     * Restores terminal state from NBT and marks all rows dirty so the GPU repaints on next tick.
     */
    public void load(NBTTagCompound nbt) {
        if (nbt == null || !nbt.hasKey("width") || !nbt.hasKey("height")) {
            return;
        }
        synchronized (flushLock) {
            boundGpuAddr = nbt.hasKey("boundGpuAddr") ? nbt.getString("boundGpuAddr") : null;
            boundScreenAddr = nbt.hasKey("boundScreenAddr") ? nbt.getString("boundScreenAddr") : null;
            // Force GPU re-bind and full repaint after world reload.
            gpuBound = false;
            lastGpuFg = -1;
            lastGpuBg = -1;
            lastFlushWorldTime = Long.MIN_VALUE;

            synchronized (gridLock) {
                int savedW = clamp(nbt.getInteger("width"), 1, MAX_WIDTH);
                int savedH = clamp(nbt.getInteger("height"), 1, MAX_HEIGHT);
                allocateGridLocked(savedW, savedH);
                resetLocked();

                cursorX = clamp(nbt.getInteger("cursorX"), 0, width - 1);
                cursorY = clamp(nbt.getInteger("cursorY"), 0, height - 1);
                pendingWrap = nbt.getBoolean("pendingWrap");
                savedCursorX = clamp(nbt.getInteger("savedCursorX"), 0, width - 1);
                savedCursorY = clamp(nbt.getInteger("savedCursorY"), 0, height - 1);
                savedPendingWrap = nbt.getBoolean("savedPendingWrap");
                savedFg = nbt.hasKey("savedFg") ? nbt.getInteger("savedFg") : DEFAULT_FG;
                savedBg = nbt.hasKey("savedBg") ? nbt.getInteger("savedBg") : DEFAULT_BG;
                savedFgPaletteIdx = nbt.hasKey("savedFgIdx") ? nbt.getInteger("savedFgIdx") : -1;
                savedBold = nbt.getBoolean("savedBold");
                savedReverse = nbt.getBoolean("savedReverse");

                int sTop = clamp(nbt.getInteger("scrollTop"), 0, height - 1);
                int sBot = nbt.hasKey("scrollBottom") ? clamp(nbt.getInteger("scrollBottom"), 0, height - 1)
                    : height - 1;
                if (sTop < sBot) {
                    scrollTop = sTop;
                    scrollBottom = sBot;
                } else {
                    scrollTop = 0;
                    scrollBottom = height - 1;
                }

                currentFg = nbt.hasKey("currentFg") ? nbt.getInteger("currentFg") : DEFAULT_FG;
                currentBg = nbt.hasKey("currentBg") ? nbt.getInteger("currentBg") : DEFAULT_BG;
                currentFgPaletteIdx = nbt.hasKey("currentFgIdx") ? nbt.getInteger("currentFgIdx") : -1;
                bold = nbt.getBoolean("bold");
                reverse = nbt.getBoolean("reverse");
                cursorVisible = !nbt.hasKey("cursorVisible") || nbt.getBoolean("cursorVisible");
                bellPending = nbt.getBoolean("bellPending");

                prevRenderedCursorX = -1;
                prevRenderedCursorY = -1;
                prevRenderedCursorVisible = false;

                int total = width * height;
                if (nbt.hasKey("cellsUtf8")) {
                    String decoded = new String(nbt.getByteArray("cellsUtf8"), StandardCharsets.UTF_8);
                    int len = Math.min(decoded.length(), total);
                    for (int i = 0; i < len; i++) {
                        cells[i / width][i % width] = decoded.charAt(i);
                    }
                }
                if (nbt.hasKey("fgColors")) {
                    int[] flatFg = nbt.getIntArray("fgColors");
                    int len = Math.min(flatFg.length, total);
                    for (int i = 0; i < len; i++) {
                        fgColors[i / width][i % width] = flatFg[i];
                    }
                }
                if (nbt.hasKey("bgColors")) {
                    int[] flatBg = nbt.getIntArray("bgColors");
                    int len = Math.min(flatBg.length, total);
                    for (int i = 0; i < len; i++) {
                        bgColors[i / width][i % width] = flatBg[i];
                    }
                }
                markAllDirtyLocked();
            }
        }
    }

    private static int clamp(int value, int min, int max) {
        if (value < min) {
            return min;
        }
        if (value > max) {
            return max;
        }
        return value;
    }
}
