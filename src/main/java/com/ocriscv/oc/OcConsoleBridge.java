package com.ocriscv.oc;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.display.IScreenT4Host;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4DirectSwapchain;
import com.ocriscv.display.TileEntityScreenT4;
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

    // XTerm mouse tracking modes (DECSET/DECRST ?9/?1000/?1002/?1003)
    public static final int MOUSE_MODE_NONE = 0;
    public static final int MOUSE_MODE_X10 = 9;
    public static final int MOUSE_MODE_VT200 = 1000;
    public static final int MOUSE_MODE_BUTTON_EVENT = 1002;
    public static final int MOUSE_MODE_ANY_EVENT = 1003;

    // XTerm mouse coordinate encodings (default raw-byte X10/Normal, SGR ?1006, URXVT ?1015)
    public static final int MOUSE_ENCODING_NORMAL = 0;
    public static final int MOUSE_ENCODING_SGR = 1006;
    public static final int MOUSE_ENCODING_URXVT = 1015;

    // Host keyboard modifier bitmask (matches PacketScreenT4Input.MOD_*)
    public static final int MOUSE_MOD_SHIFT = 1 << 0;
    public static final int MOUSE_MOD_CTRL = 1 << 1;
    public static final int MOUSE_MOD_ALT = 1 << 2;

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

    private static final int MAX_CSI_PARAMS = 32;
    private static final int MAX_CSI_SUBPARAMS = 8;
    private static final int MAX_STRING_SEQ_LEN = 256;

    /**
     * Generic RX byte sink for VT100/xterm terminal query replies and keyboard input,
     * supporting both {@link Uart16550Device} ({@code ttyS0}) and
     * {@link com.ocriscv.platform.VirtioConsoleDevice} ({@code hvc0}).
     */
    public interface ReplySink {

        void pushRxBytes(byte[] bytes);
    }

    /**
     * Optional capacity-aware {@link ReplySink} exposing remaining RX capacity and atomic framed
     * paste insertion so bracketed paste end markers ({@code ESC[201~}) are never truncated off.
     */
    public interface BoundedReplySink extends ReplySink {

        int getAvailableRxBytes();

        boolean pushFramedRxBytes(byte[] prefix, byte[] payload, byte[] suffix);
    }

    private static final byte[] SEQ_UP = new byte[] { 0x1B, '[', 'A' };
    private static final byte[] SEQ_DOWN = new byte[] { 0x1B, '[', 'B' };
    private static final byte[] SEQ_RIGHT = new byte[] { 0x1B, '[', 'C' };
    private static final byte[] SEQ_LEFT = new byte[] { 0x1B, '[', 'D' };
    private static final byte[] SEQ_APP_UP = new byte[] { 0x1B, 'O', 'A' };
    private static final byte[] SEQ_APP_DOWN = new byte[] { 0x1B, 'O', 'B' };
    private static final byte[] SEQ_APP_RIGHT = new byte[] { 0x1B, 'O', 'C' };
    private static final byte[] SEQ_APP_LEFT = new byte[] { 0x1B, 'O', 'D' };
    private static final byte[] SEQ_HOME = new byte[] { 0x1B, '[', 'H' };
    private static final byte[] SEQ_END = new byte[] { 0x1B, '[', 'F' };
    private static final byte[] SEQ_APP_HOME = new byte[] { 0x1B, 'O', 'H' };
    private static final byte[] SEQ_APP_END = new byte[] { 0x1B, 'O', 'F' };
    private static final byte[] SEQ_DELETE = new byte[] { 0x1B, '[', '3', '~' };
    private static final byte[] SEQ_INSERT = new byte[] { 0x1B, '[', '2', '~' };
    private static final byte[] SEQ_PGUP = new byte[] { 0x1B, '[', '5', '~' };
    private static final byte[] SEQ_PGDN = new byte[] { 0x1B, '[', '6', '~' };

    /** DEC Special Graphics character set (0x5F..0x7E) for box drawing and ncurses/tmux borders. */
    private static final char[] DEC_SPECIAL_GRAPHICS = new char[] { ' ', // 0x5F '_'
        '\u25C6', // 0x60 '`' diamond
        '\u2592', // 0x61 'a' checkerboard
        '\u2409', // 0x62 'b' HT
        '\u240C', // 0x63 'c' FF
        '\u240D', // 0x64 'd' CR
        '\u240A', // 0x65 'e' LF
        '\u00B0', // 0x66 'f' degree
        '\u00B1', // 0x67 'g' plus/minus
        '\u2424', // 0x68 'h' NL
        '\u240B', // 0x69 'i' VT
        '\u2518', // 0x6A 'j' lower-right corner
        '\u2510', // 0x6B 'k' upper-right corner
        '\u250C', // 0x6C 'l' upper-left corner
        '\u2514', // 0x6D 'm' lower-left corner
        '\u253C', // 0x6E 'n' crossing lines
        '\u23BA', // 0x6F 'o' scan line 1
        '\u23BB', // 0x70 'p' scan line 3
        '\u2500', // 0x71 'q' horizontal line
        '\u23BC', // 0x72 'r' scan line 7
        '\u23BD', // 0x73 's' scan line 9
        '\u251C', // 0x74 't' left tee
        '\u2524', // 0x75 'u' right tee
        '\u2534', // 0x76 'v' bottom tee
        '\u252C', // 0x77 'w' top tee
        '\u2502', // 0x78 'x' vertical line
        '\u2264', // 0x79 'y' less-than-or-equal
        '\u2265', // 0x7A 'z' greater-than-or-equal
        '\u03C0', // 0x7B '{' pi
        '\u2260', // 0x7C '|' not-equal
        '\u00A3', // 0x7D '}' UK pound
        '\u00B7' // 0x7E '~' centered dot
    };

    private enum ParserState {
        NORMAL,
        ESC,
        CSI,
        OSC,
        OSC_ESC,
        DCS,
        DCS_ESC,
        ST_STRING,
        ST_STRING_ESC,
        CHARSET,
        ESC_SKIP_ONE
    }

    /** Short-lived in-memory lock guarding terminal grid, cursor, parser, and dirty tracking. */
    private final Object gridLock = new Object();
    /** Server-thread flush lock (strictly acquired BEFORE {@link #gridLock} to prevent deadlock). */
    private final Object flushLock = new Object();

    private int width;
    private int height;
    private int physicalWidth;
    private int physicalHeight;
    private boolean allowGuestWindowResize;
    private boolean guestWindowResized;
    private char[][] cells;
    private int[][] fgColors;
    private int[][] bgColors;
    private boolean[] dirtyRows;
    private int pendingFullScrollUp;
    private long totalFullScrollUpCount;
    private long scrollEpoch;
    private long gridGeneration;

    // Reusable server-thread snapshot buffers (owned exclusively under flushLock).
    private int snapWidth;
    private int snapHeight;
    private char[][] snapCells;
    private int[][] snapFgColors;
    private int[][] snapBgColors;
    private boolean[] snapDirtyRows;
    private boolean[] snapBaseDirtyRows;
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
    private boolean savedOriginMode;
    private boolean savedAutoWrap = true;
    private boolean savedG0LineDrawing;
    private boolean savedG1LineDrawing;
    private boolean savedShiftOut;

    // Alternate screen buffer state (ESC[?1049h/l, ESC[?1047h/l, ESC[?47h/l).
    private boolean usingAltScreen;
    private char[][] savedMainCells;
    private int[][] savedMainFgColors;
    private int[][] savedMainBgColors;
    private int savedMainWidth;
    private int savedMainHeight;

    private int scrollTop;
    private int scrollBottom;

    private int currentFg = DEFAULT_FG;
    private int currentBg = DEFAULT_BG;
    private int currentFgPaletteIdx = -1;
    private boolean bold;
    private boolean reverse;
    private boolean originMode;
    private boolean autoWrap = true;
    private boolean applicationCursorKeys;
    private boolean bracketedPaste;
    private int mouseTrackingMode;
    private int mouseEncodingMode;
    private boolean g0LineDrawing;
    private boolean g1LineDrawing;
    private boolean shiftOut;
    private char lastPrintedChar;
    private boolean cursorVisible = true;
    private boolean renderCursor = true;
    private boolean bellPending;

    // Escape sequence parser state (transient across ticks/saves).
    private ParserState parserState = ParserState.NORMAL;
    private final int[] csiParams = new int[MAX_CSI_PARAMS];
    private final int[][] csiSubParams = new int[MAX_CSI_PARAMS][MAX_CSI_SUBPARAMS];
    private final int[] csiSubParamCounts = new int[MAX_CSI_PARAMS];
    private int csiParamCount;
    private int csiCurrentParam;
    private boolean csiHasCurrentParam;
    private boolean csiInSubParam;
    private char csiPrefix;
    private char csiIntermediate;
    private boolean csiInvalid;
    private int charsetTarget;
    private final StringBuilder oscBuf = new StringBuilder(64);
    private final StringBuilder dcsBuf = new StringBuilder(64);

    // Optional RX sink for VT100/ANSI terminal query replies (ESC[6n, ESC[18t, ESC[5n, ESC[c, ESC[>q, OSC 10/11).
    private Uart16550Device replyUart;
    private ReplySink activeReplySink;

    // Incremental UTF-8 decoder state.
    private int utf8CodePoint;
    private int utf8Remaining;

    // GPU binding & flush state (guarded by flushLock; gpuBound/boundScreenAddr volatile for lock-free reads).
    private volatile boolean gpuBound;
    private String boundGpuAddr;
    private volatile String boundScreenAddr;
    private int boundGpuWidth;
    private int boundGpuHeight;
    private int lastGpuFg = -1;
    private int lastGpuBg = -1;
    private int prevRenderedCursorX = -1;
    private int prevRenderedCursorY = -1;
    private boolean prevRenderedCursorVisible;
    private volatile long lastFlushWorldTime = Long.MIN_VALUE;

    private static final int MAX_T4_TARGET_STATES = 16;

    /** Per-target Tier 4 TrueColor flush state (guarded exclusively by {@link #flushLock}). */
    private static final class T4TargetState {

        final WeakReference<ScreenT4Buffer> targetRef;
        int lastWidth = -1;
        int lastHeight = -1;
        int lastBufResGen = -1;
        long lastGridGen = -1L;
        long lastScrollEpoch = -1L;
        long lastScrollCount;
        int prevCursorX = -1;
        int prevCursorY = -1;
        boolean prevCursorVisible;

        T4TargetState(ScreenT4Buffer target) {
            this.targetRef = new WeakReference<ScreenT4Buffer>(target);
        }
    }

    // Tier 4 TrueColor Screen flush tracking (guarded by flushLock).
    private final List<T4TargetState> t4TargetStates = new ArrayList<T4TargetState>(4);
    private final ScreenT4Buffer[] t4SingleTargetScratch = new ScreenT4Buffer[1];
    private final ScreenT4DirectSwapchain[] t4SingleDirectScratch = new ScreenT4DirectSwapchain[1];
    private final boolean[] t4SingleForceScratch = new boolean[1];
    private final int[] t4BatchBandScratch = new int[2];

    public OcConsoleBridge() {
        this(DEFAULT_WIDTH, DEFAULT_HEIGHT);
    }

    public OcConsoleBridge(int width, int height) {
        int clampedW = clamp(width, 1, MAX_WIDTH);
        int clampedH = clamp(height, 1, MAX_HEIGHT);
        synchronized (gridLock) {
            this.physicalWidth = clampedW;
            this.physicalHeight = clampedH;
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
        this.scrollEpoch++;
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
        this.usingAltScreen = false;
        this.guestWindowResized = false;
        this.savedMainCells = null;
        this.savedMainFgColors = null;
        this.savedMainBgColors = null;
        this.savedMainWidth = 0;
        this.savedMainHeight = 0;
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
        this.savedOriginMode = false;
        this.savedAutoWrap = true;
        this.savedG0LineDrawing = false;
        this.savedG1LineDrawing = false;
        this.savedShiftOut = false;
        this.scrollTop = 0;
        this.scrollBottom = height - 1;
        this.currentFg = DEFAULT_FG;
        this.currentBg = DEFAULT_BG;
        this.currentFgPaletteIdx = -1;
        this.bold = false;
        this.reverse = false;
        this.originMode = false;
        this.autoWrap = true;
        this.applicationCursorKeys = false;
        this.bracketedPaste = false;
        this.mouseTrackingMode = MOUSE_MODE_NONE;
        this.mouseEncodingMode = MOUSE_ENCODING_NORMAL;
        this.g0LineDrawing = false;
        this.g1LineDrawing = false;
        this.shiftOut = false;
        this.lastPrintedChar = 0;
        this.cursorVisible = true;
        this.bellPending = false;
        this.pendingFullScrollUp = 0;
        this.scrollEpoch++;
        this.gridGeneration++;
        resetParserState();
        for (int y = 0; y < height; y++) {
            clearRow(y, DEFAULT_FG, DEFAULT_BG);
        }
        this.prevRenderedCursorX = -1;
        this.prevRenderedCursorY = -1;
        this.prevRenderedCursorVisible = false;
    }

    private void softResetLocked() {
        this.cursorVisible = true;
        this.originMode = false;
        this.autoWrap = true;
        this.applicationCursorKeys = false;
        this.mouseTrackingMode = MOUSE_MODE_NONE;
        this.mouseEncodingMode = MOUSE_ENCODING_NORMAL;
        this.scrollTop = 0;
        this.scrollBottom = height - 1;
        this.pendingWrap = false;
        this.g0LineDrawing = false;
        this.g1LineDrawing = false;
        this.shiftOut = false;
        resetAttributes();
        this.savedCursorX = 0;
        this.savedCursorY = 0;
        this.savedPendingWrap = false;
        this.savedFg = DEFAULT_FG;
        this.savedBg = DEFAULT_BG;
        this.savedFgPaletteIdx = -1;
        this.savedBold = false;
        this.savedReverse = false;
        this.savedOriginMode = false;
        this.savedAutoWrap = true;
        this.savedG0LineDrawing = false;
        this.savedG1LineDrawing = false;
        this.savedShiftOut = false;
        markCursorRowsDirtyLocked();
    }

    private void resetParserState() {
        this.parserState = ParserState.NORMAL;
        this.csiParamCount = 0;
        this.csiCurrentParam = 0;
        this.csiHasCurrentParam = false;
        this.csiInSubParam = false;
        this.csiPrefix = 0;
        this.csiIntermediate = 0;
        this.charsetTarget = 0;
        this.oscBuf.setLength(0);
        this.dcsBuf.setLength(0);
        this.utf8CodePoint = 0;
        this.utf8Remaining = 0;
    }

    /**
     * Enables or disables guest-initiated {@code XTWINOPS 8} ({@code ESC[8;<rows>;<cols>t})
     * virtual canvas resizing (used during TianoCore EDK II pre-OS so wide {@code UiApp} menus
     * never wrap and scroll off an 80x25 OC screen).
     */
    public void setAllowGuestWindowResize(boolean allow) {
        synchronized (gridLock) {
            this.allowGuestWindowResize = allow;
            if (allow && (this.physicalWidth <= 0 || this.physicalHeight <= 0)) {
                this.physicalWidth = this.width;
                this.physicalHeight = this.height;
            }
            if (!allow) {
                this.guestWindowResized = false;
            }
        }
    }

    /**
     * Restores the console buffer from any guest-initiated {@code XTWINOPS 8} virtual size back to
     * the underlying physical display dimensions (called when EDK II hands off to the OS kernel).
     */
    public void restorePhysicalSize() {
        synchronized (gridLock) {
            this.allowGuestWindowResize = false;
            this.guestWindowResized = false;
            int targetW = (this.physicalWidth > 0) ? this.physicalWidth : DEFAULT_WIDTH;
            int targetH = (this.physicalHeight > 0) ? this.physicalHeight : DEFAULT_HEIGHT;
            resizeLocked(targetW, targetH);
        }
    }

    /**
     * Resizes the terminal grid while preserving existing visible content from the top-left corner.
     */
    public void resize(int newWidth, int newHeight) {
        synchronized (gridLock) {
            int clampedW = clamp(newWidth, 1, MAX_WIDTH);
            int clampedH = clamp(newHeight, 1, MAX_HEIGHT);
            this.physicalWidth = clampedW;
            this.physicalHeight = clampedH;
            if (this.guestWindowResized) {
                return;
            }
            resizeLocked(clampedW, clampedH);
        }
    }

    private void resizeLocked(int newWidth, int newHeight) {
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
        copyGridInto(oldCells, oldFg, oldBg, oldW, oldH, cells, fgColors, bgColors, clampedW, clampedH);
        Arrays.fill(dirtyRows, true);

        if (usingAltScreen && savedMainCells != null) {
            char[][] newMainCells = new char[clampedH][clampedW];
            int[][] newMainFg = new int[clampedH][clampedW];
            int[][] newMainBg = new int[clampedH][clampedW];
            copyGridInto(
                savedMainCells,
                savedMainFgColors,
                savedMainBgColors,
                savedMainWidth,
                savedMainHeight,
                newMainCells,
                newMainFg,
                newMainBg,
                clampedW,
                clampedH);
            savedMainCells = newMainCells;
            savedMainFgColors = newMainFg;
            savedMainBgColors = newMainBg;
            savedMainWidth = clampedW;
            savedMainHeight = clampedH;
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

    private static void copyGridInto(char[][] srcCells, int[][] srcFg, int[][] srcBg, int srcW, int srcH,
        char[][] dstCells, int[][] dstFg, int[][] dstBg, int dstW, int dstH) {
        int copyW = Math.min(srcW, dstW);
        int copyH = Math.min(srcH, dstH);
        for (int y = 0; y < dstH; y++) {
            Arrays.fill(dstCells[y], ' ');
            Arrays.fill(dstFg[y], DEFAULT_FG);
            Arrays.fill(dstBg[y], DEFAULT_BG);
            if (y < copyH) {
                System.arraycopy(srcCells[y], 0, dstCells[y], 0, copyW);
                System.arraycopy(srcFg[y], 0, dstFg[y], 0, copyW);
                System.arraycopy(srcBg[y], 0, dstBg[y], 0, copyW);
            }
        }
    }

    public boolean isUsingAltScreen() {
        synchronized (gridLock) {
            return usingAltScreen;
        }
    }

    public boolean isApplicationCursorKeys() {
        synchronized (gridLock) {
            return applicationCursorKeys;
        }
    }

    public boolean isBracketedPaste() {
        synchronized (gridLock) {
            return bracketedPaste;
        }
    }

    public boolean isOriginMode() {
        synchronized (gridLock) {
            return originMode;
        }
    }

    public boolean isAutoWrap() {
        synchronized (gridLock) {
            return autoWrap;
        }
    }

    public boolean isG0LineDrawing() {
        synchronized (gridLock) {
            return g0LineDrawing;
        }
    }

    public boolean isG1LineDrawing() {
        synchronized (gridLock) {
            return g1LineDrawing;
        }
    }

    public boolean isShiftOut() {
        synchronized (gridLock) {
            return shiftOut;
        }
    }

    public int getMouseTrackingMode() {
        synchronized (gridLock) {
            return mouseTrackingMode;
        }
    }

    public int getMouseEncodingMode() {
        synchronized (gridLock) {
            return mouseEncodingMode;
        }
    }

    public boolean isMouseTrackingEnabled() {
        synchronized (gridLock) {
            return mouseTrackingMode != MOUSE_MODE_NONE;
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

    public int getPhysicalWidth() {
        synchronized (gridLock) {
            return physicalWidth;
        }
    }

    public int getPhysicalHeight() {
        synchronized (gridLock) {
            return physicalHeight;
        }
    }

    public boolean isGuestWindowResized() {
        synchronized (gridLock) {
            return guestWindowResized;
        }
    }

    public boolean isAllowGuestWindowResize() {
        synchronized (gridLock) {
            return allowGuestWindowResize;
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
        scrollEpoch++;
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
        feedOutput(bytes, offset, length, (ReplySink) null);
    }

    public void feedOutput(byte[] bytes, int offset, int length, final Uart16550Device replySink) {
        ReplySink wrapped = (replySink == null) ? null : new ReplySink() {

            @Override
            public void pushRxBytes(byte[] replyBytes) {
                replySink.pushRxBytes(replyBytes);
            }
        };
        feedOutput(bytes, offset, length, wrapped);
    }

    public void feedOutput(byte[] bytes, int offset, int length, ReplySink replySink) {
        if (bytes == null || length <= 0) {
            return;
        }
        synchronized (gridLock) {
            ReplySink prevSink = this.activeReplySink;
            if (replySink != null) {
                this.activeReplySink = replySink;
            } else if (this.activeReplySink == null && this.replyUart != null) {
                final Uart16550Device defaultUart = this.replyUart;
                this.activeReplySink = new ReplySink() {

                    @Override
                    public void pushRxBytes(byte[] replyBytes) {
                        defaultUart.pushRxBytes(replyBytes);
                    }
                };
            }
            try {
                int end = Math.min(bytes.length, offset + length);
                for (int i = Math.max(0, offset); i < end; i++) {
                    processByte(bytes[i] & 0xFF);
                }
            } finally {
                this.activeReplySink = prevSink;
            }
        }
    }

    private void emitTerminalReply(String reply) {
        if (reply == null || reply.isEmpty()) {
            return;
        }
        byte[] ascii = reply.getBytes(StandardCharsets.US_ASCII);
        if (activeReplySink != null) {
            activeReplySink.pushRxBytes(ascii);
        } else if (replyUart != null) {
            replyUart.pushRxBytes(ascii);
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
                    executeOsc();
                    parserState = ParserState.NORMAL;
                } else if (b == 0x1B) {
                    // Stay in OSC_ESC
                } else {
                    parserState = ParserState.OSC;
                }
                break;
            case DCS:
                processDcsByte(b);
                break;
            case DCS_ESC:
                if (b == '\\') {
                    executeDcs();
                    parserState = ParserState.NORMAL;
                } else if (b == 0x1B) {
                    // Stay in DCS_ESC
                } else {
                    parserState = ParserState.DCS;
                }
                break;
            case ST_STRING:
                if (b == 0x1B) {
                    parserState = ParserState.ST_STRING_ESC;
                } else if (b == 0x18 || b == 0x1A) {
                    parserState = ParserState.NORMAL;
                }
                break;
            case ST_STRING_ESC:
                if (b == '\\') {
                    parserState = ParserState.NORMAL;
                } else if (b != 0x1B) {
                    parserState = ParserState.ST_STRING;
                }
                break;
            case CHARSET:
                applyCharsetDesignator(b);
                parserState = ParserState.NORMAL;
                break;
            case ESC_SKIP_ONE:
                parserState = ParserState.NORMAL;
                break;
            default:
                parserState = ParserState.NORMAL;
                break;
        }
    }

    private void applyCharsetDesignator(int b) {
        boolean isDecSpecial = (b == '0');
        if (charsetTarget == 0) {
            g0LineDrawing = isDecSpecial;
        } else if (charsetTarget == 1) {
            g1LineDrawing = isDecSpecial;
        }
    }

    private char mapActiveCharset(int b) {
        boolean useDec = shiftOut ? g1LineDrawing : g0LineDrawing;
        if (useDec && b >= 0x5F && b <= 0x7E) {
            return DEC_SPECIAL_GRAPHICS[b - 0x5F];
        }
        return (char) b;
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
            case 0x0E: // SO: shift out (select G1 character set)
                shiftOut = true;
                break;
            case 0x0F: // SI: shift in (select G0 character set)
                shiftOut = false;
                break;
            case 0x1B: // ESC
                parserState = ParserState.ESC;
                break;
            case 0x7F: // DEL: ignore
                break;
            default:
                if (b >= 0x20) {
                    putChar(mapActiveCharset(b));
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
                csiInSubParam = false;
                csiPrefix = 0;
                csiIntermediate = 0;
                csiInvalid = false;
                break;
            case ']':
                oscBuf.setLength(0);
                parserState = ParserState.OSC;
                break;
            case 'P': // DCS: Device Control String
                dcsBuf.setLength(0);
                parserState = ParserState.DCS;
                break;
            case '_': // APC: Application Program Command
            case '^': // PM: Privacy Message
            case 'X': // SOS: Start of String
                parserState = ParserState.ST_STRING;
                break;
            case '(':
                charsetTarget = 0;
                parserState = ParserState.CHARSET;
                break;
            case ')':
                charsetTarget = 1;
                parserState = ParserState.CHARSET;
                break;
            case '*':
                charsetTarget = 2;
                parserState = ParserState.CHARSET;
                break;
            case '+':
                charsetTarget = 3;
                parserState = ParserState.CHARSET;
                break;
            case '#':
            case ' ':
                parserState = ParserState.ESC_SKIP_ONE;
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
            executeOsc();
            parserState = ParserState.NORMAL;
        } else if (b == 0x1B) {
            parserState = ParserState.OSC_ESC;
        } else if (b == 0x18 || b == 0x1A) {
            oscBuf.setLength(0);
            parserState = ParserState.NORMAL;
        } else if (oscBuf.length() < MAX_STRING_SEQ_LEN) {
            oscBuf.append((char) b);
        }
    }

    private void executeOsc() {
        if (oscBuf.length() == 0) {
            return;
        }
        String payload = oscBuf.toString();
        oscBuf.setLength(0);
        if ("10;?".equals(payload)) {
            emitTerminalReply("\033]10;rgb:ffff/ffff/ffff\033\\");
        } else if ("11;?".equals(payload)) {
            emitTerminalReply("\033]11;rgb:0000/0000/0000\033\\");
        }
    }

    private void processDcsByte(int b) {
        if (b == 0x1B) {
            parserState = ParserState.DCS_ESC;
        } else if (b == 0x18 || b == 0x1A) {
            dcsBuf.setLength(0);
            parserState = ParserState.NORMAL;
        } else if (dcsBuf.length() < MAX_STRING_SEQ_LEN) {
            dcsBuf.append((char) b);
        }
    }

    private void executeDcs() {
        if (dcsBuf.length() == 0) {
            return;
        }
        String payload = dcsBuf.toString();
        dcsBuf.setLength(0);
        // Respond cleanly to XTGETTCAP (ESC P + q <hex> ESC \) so tmux/vim never block waiting on timeout.
        if (payload.startsWith("+q")) {
            emitTerminalReply("\033P0+r\033\\");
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
        // DEL (0x7F) is ignored within CSI sequences per ECMA-48 / VT500.
        if (b == 0x7F) {
            return;
        }

        if (b >= '0' && b <= '9') {
            if (csiIntermediate != 0) {
                csiInvalid = true;
                return;
            }
            csiHasCurrentParam = true;
            if (csiCurrentParam < 10000) {
                csiCurrentParam = csiCurrentParam * 10 + (b - '0');
            }
            return;
        }

        if (b == ':') {
            if (csiIntermediate != 0) {
                csiInvalid = true;
                return;
            }
            pushCsiSubParamDelimiter();
            return;
        }

        if (b == ';') {
            if (csiIntermediate != 0) {
                csiInvalid = true;
                return;
            }
            pushCsiParam();
            return;
        }

        if (b >= 0x3C && b <= 0x3F) {
            // Private/secondary parameter prefix bytes ('<', '=', '>', '?').
            if (csiParamCount == 0 && !csiHasCurrentParam && !csiInSubParam && csiPrefix == 0 && csiIntermediate == 0) {
                csiPrefix = (char) b;
            } else {
                csiInvalid = true;
            }
            return;
        }

        if (b >= 0x20 && b <= 0x2F) {
            // Intermediate bytes (e.g. '!' for DECSTR, '$' for DECRQM, ' ' for DECSCUSR).
            if (csiIntermediate == 0) {
                csiIntermediate = (char) b;
            } else {
                csiInvalid = true;
            }
            return;
        }

        if (b >= 0x40 && b <= 0x7E) {
            if (!csiInvalid) {
                if (csiHasCurrentParam || csiParamCount > 0 || csiInSubParam) {
                    pushCsiParam();
                }
                executeCsi((char) b);
            }
            parserState = ParserState.NORMAL;
            return;
        }

        parserState = ParserState.NORMAL;
    }

    private void pushCsiSubParamDelimiter() {
        if (csiParamCount < MAX_CSI_PARAMS) {
            if (!csiInSubParam) {
                csiParams[csiParamCount] = csiHasCurrentParam ? csiCurrentParam : 0;
                csiSubParamCounts[csiParamCount] = 0;
                csiInSubParam = true;
            } else {
                int subCount = csiSubParamCounts[csiParamCount];
                if (subCount < MAX_CSI_SUBPARAMS) {
                    csiSubParams[csiParamCount][subCount] = csiHasCurrentParam ? csiCurrentParam : 0;
                    csiSubParamCounts[csiParamCount] = subCount + 1;
                }
            }
        }
        csiCurrentParam = 0;
        csiHasCurrentParam = false;
    }

    private void pushCsiParam() {
        if (csiParamCount < MAX_CSI_PARAMS) {
            if (csiInSubParam) {
                int subCount = csiSubParamCounts[csiParamCount];
                if (subCount < MAX_CSI_SUBPARAMS) {
                    csiSubParams[csiParamCount][subCount] = csiHasCurrentParam ? csiCurrentParam : 0;
                    csiSubParamCounts[csiParamCount] = subCount + 1;
                }
                csiParamCount++;
            } else {
                csiSubParamCounts[csiParamCount] = 0;
                csiParams[csiParamCount++] = csiHasCurrentParam ? csiCurrentParam : 0;
            }
        }
        csiInSubParam = false;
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
        if (csiIntermediate != 0) {
            if (csiIntermediate == '!' && finalChar == 'p') {
                // DECSTR: soft terminal reset
                softResetLocked();
            } else if (csiIntermediate == '$' && finalChar == 'p') {
                // DECRQM (ANSI mode): report not recognized cleanly so tmux/ncurses never blocks
                int mode = csiParamRaw(0, 0);
                emitTerminalReply("\033[" + mode + ";0$y");
            }
            // CSI Ps SP q (DECSCUSR cursor style) and other intermediate sequences safely ignored.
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
            case 'C': // CUF: cursor forward (right)
            case 'a': { // HPR: horizontal position relative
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
            case 'e': { // VPR: vertical position relative
                int n = csiParam(0, 1);
                pendingWrap = false;
                int maxRow = originMode ? scrollBottom : (height - 1);
                cursorY = Math.min(maxRow, cursorY + n);
                break;
            }
            case 'E': { // CNL: cursor next line
                int n = csiParam(0, 1);
                pendingWrap = false;
                cursorX = 0;
                int maxRow = (cursorY >= scrollTop && cursorY <= scrollBottom) ? scrollBottom : height - 1;
                cursorY = Math.min(maxRow, cursorY + n);
                break;
            }
            case 'F': { // CPL: cursor previous line
                int n = csiParam(0, 1);
                pendingWrap = false;
                cursorX = 0;
                int minRow = (cursorY >= scrollTop && cursorY <= scrollBottom) ? scrollTop : 0;
                cursorY = Math.max(minRow, cursorY - n);
                break;
            }
            case 'G': // CHA: cursor horizontal absolute
            case '`': {
                int col = csiParam(0, 1) - 1;
                pendingWrap = false;
                cursorX = clamp(col, 0, width - 1);
                break;
            }
            case 'I': { // CHT: cursor forward tabulation
                int n = csiParam(0, 1);
                pendingWrap = false;
                for (int t = 0; t < n && cursorX < width - 1; t++) {
                    cursorX = Math.min(width - 1, ((cursorX / 8) + 1) * 8);
                }
                break;
            }
            case 'Z': { // CBT: cursor backward tabulation
                int n = csiParam(0, 1);
                pendingWrap = false;
                for (int t = 0; t < n && cursorX > 0; t++) {
                    int prev = ((cursorX - 1) / 8) * 8;
                    cursorX = Math.max(0, prev);
                }
                break;
            }
            case 'b': { // REP: repeat preceding graphic character
                if (lastPrintedChar != 0) {
                    int count = Math.min(csiParam(0, 1), width * height);
                    char ch = lastPrintedChar;
                    for (int k = 0; k < count; k++) {
                        putChar(ch);
                    }
                }
                break;
            }
            case 'd': { // VPA: vertical position absolute
                int row = csiParam(0, 1) - 1;
                pendingWrap = false;
                if (originMode) {
                    cursorY = clamp(scrollTop + row, scrollTop, scrollBottom);
                } else {
                    cursorY = clamp(row, 0, height - 1);
                }
                break;
            }
            case 'H': // CUP: cursor position
            case 'f': { // HVP: horizontal and vertical position
                int row = csiParam(0, 1) - 1;
                int col = csiParam(1, 1) - 1;
                pendingWrap = false;
                if (originMode) {
                    cursorY = clamp(scrollTop + row, scrollTop, scrollBottom);
                } else {
                    cursorY = clamp(row, 0, height - 1);
                }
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
                pendingWrap = false;
                if (cursorY >= scrollTop && cursorY <= scrollBottom) {
                    cursorX = 0;
                    scrollDown(cursorY, scrollBottom, csiParam(0, 1));
                }
                break;
            }
            case 'M': { // DL: delete lines
                pendingWrap = false;
                if (cursorY >= scrollTop && cursorY <= scrollBottom) {
                    cursorX = 0;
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
                    // CPR: Cursor Position Report (1-based row;col, relative to scrollTop when DECOM active)
                    int reportRow = originMode ? (cursorY - scrollTop + 1) : (cursorY + 1);
                    emitTerminalReply("\033[" + reportRow + ";" + (cursorX + 1) + "R");
                } else if (mode == 5) {
                    // Device Status OK
                    emitTerminalReply("\033[0n");
                }
                break;
            }
            case 't': { // XTWINOPS: window manipulation / size query
                int op = csiParamRaw(0, 0);
                if (op == 8 && allowGuestWindowResize) {
                    // XTWINOPS 8: Resize text area to <rows> x <cols> (e.g. EDK II TerminalDxe
                    // ESC[8;056;240t so wide UiApp menus never wrap and scroll off an 80x25 screen).
                    int reqRows = csiParamRaw(1, 0);
                    int reqCols = csiParamRaw(2, 0);
                    if (reqRows >= 16 && reqCols >= 40) {
                        if (physicalWidth <= 0 || physicalHeight <= 0) {
                            physicalWidth = this.width;
                            physicalHeight = this.height;
                        }
                        guestWindowResized = true;
                        resizeLocked(reqCols, reqRows);
                    }
                } else if (op == 14) {
                    // Report text area size in pixels (standard 8x16 character cell): ESC[4;<heightPx>;<widthPx>t
                    emitTerminalReply("\033[4;" + (height * 16) + ";" + (width * 8) + "t");
                } else if (op == 16) {
                    // Report character cell size in pixels (standard 8x16 cell): ESC[6;<cellH>;<cellW>t
                    emitTerminalReply("\033[6;16;8t");
                } else if (op == 18) {
                    // Report text area size in characters: ESC[8;<rows>;<cols>t
                    emitTerminalReply("\033[8;" + height + ";" + width + "t");
                } else if (op == 19) {
                    // Report screen size in characters: ESC[9;<rows>;<cols>t
                    emitTerminalReply("\033[9;" + height + ";" + width + "t");
                }
                break;
            }
            case 'c': { // DA1: Primary Device Attributes (VT220 with ANSI color)
                if (csiParamRaw(0, 0) == 0) {
                    emitTerminalReply("\033[?62;22c");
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
                cursorY = originMode ? scrollTop : 0;
                pendingWrap = false;
                break;
            }
            default:
                break;
        }
    }

    private void executePrivateCsi(char finalChar) {
        if (csiIntermediate == '$' && finalChar == 'p') {
            // DECRQM (DEC Private Mode Request): ESC[?Ps$p -> ESC[?Ps;Pm$y
            int mode = csiParamRaw(0, 0);
            int status;
            switch (mode) {
                case 1:
                    status = applicationCursorKeys ? 1 : 2;
                    break;
                case 6:
                    status = originMode ? 1 : 2;
                    break;
                case 7:
                    status = autoWrap ? 1 : 2;
                    break;
                case 9:
                    status = (mouseTrackingMode == MOUSE_MODE_X10) ? 1 : 2;
                    break;
                case 25:
                    status = cursorVisible ? 1 : 2;
                    break;
                case 47:
                case 1047:
                case 1049:
                    status = usingAltScreen ? 1 : 2;
                    break;
                case 1000:
                    status = (mouseTrackingMode == MOUSE_MODE_VT200) ? 1 : 2;
                    break;
                case 1002:
                    status = (mouseTrackingMode == MOUSE_MODE_BUTTON_EVENT) ? 1 : 2;
                    break;
                case 1003:
                    status = (mouseTrackingMode == MOUSE_MODE_ANY_EVENT) ? 1 : 2;
                    break;
                case 1006:
                    status = (mouseEncodingMode == MOUSE_ENCODING_SGR) ? 1 : 2;
                    break;
                case 1015:
                    status = (mouseEncodingMode == MOUSE_ENCODING_URXVT) ? 1 : 2;
                    break;
                case 2004:
                    status = bracketedPaste ? 1 : 2;
                    break;
                case 2026:
                    // Synchronized output recognized (currently reset) so tmux never stalls waiting
                    status = 2;
                    break;
                default:
                    status = 0;
                    break;
            }
            emitTerminalReply("\033[?" + mode + ";" + status + "$y");
            return;
        }
        if (csiIntermediate != 0) {
            return;
        }
        if (finalChar == 'n') {
            int mode = csiParamRaw(0, 0);
            if (mode == 6) {
                // DECXCPR: Extended Cursor Position Report (1-based row;col)
                int reportRow = originMode ? (cursorY - scrollTop + 1) : (cursorY + 1);
                emitTerminalReply("\033[?" + reportRow + ";" + (cursorX + 1) + "R");
            } else if (mode == 5) {
                emitTerminalReply("\033[?0n");
            } else if (mode == 996) {
                // Color Scheme Preference DSR (sent by tmux 3.6+ tty_start_tty): report dark theme (1).
                emitTerminalReply("\033[?997;1n");
            }
            return;
        }
        if (finalChar != 'h' && finalChar != 'l') {
            return;
        }
        boolean enable = (finalChar == 'h');
        for (int i = 0; i < csiParamCount; i++) {
            int mode = csiParams[i];
            switch (mode) {
                case 1: // DECCKM: application cursor keys
                    applicationCursorKeys = enable;
                    break;
                case 6: // DECOM: origin mode
                    originMode = enable;
                    cursorX = 0;
                    cursorY = enable ? scrollTop : 0;
                    pendingWrap = false;
                    break;
                case 7: // DECAWM: auto-wrap mode
                    autoWrap = enable;
                    if (!enable) {
                        pendingWrap = false;
                    }
                    break;
                case 9: // X10 mouse reporting (press only)
                case 1000: // VT200 mouse reporting (press, release, wheel)
                case 1002: // Button-event drag mouse reporting (tmux, nano)
                case 1003: // Any-event motion mouse reporting
                    if (enable) {
                        mouseTrackingMode = mode;
                    } else if (mouseTrackingMode == mode) {
                        mouseTrackingMode = MOUSE_MODE_NONE;
                    }
                    break;
                case 1006: // SGR extended mouse encoding
                case 1015: // URXVT mouse encoding
                    if (enable) {
                        mouseEncodingMode = mode;
                    } else if (mouseEncodingMode == mode) {
                        mouseEncodingMode = MOUSE_ENCODING_NORMAL;
                    }
                    break;
                case 25: // DECTCEM: show/hide cursor
                    if (cursorVisible != enable) {
                        cursorVisible = enable;
                        markCursorRowsDirtyLocked();
                    }
                    break;
                case 47: // Switch to/from alternate screen buffer (no cursor save/restore)
                    if (enable) {
                        enterAltScreenLocked(false, false);
                    } else {
                        exitAltScreenLocked(false);
                    }
                    break;
                case 1047: // Switch to/from alternate screen buffer (clearing alt buffer)
                    if (enable) {
                        enterAltScreenLocked(false, true);
                    } else {
                        exitAltScreenLocked(false);
                    }
                    break;
                case 1048: // Save/restore cursor (DECSC/DECRC)
                    if (enable) {
                        saveCursor();
                    } else {
                        restoreCursor();
                    }
                    break;
                case 1049: // Save cursor + switch to cleared alt screen / restore main screen + cursor
                    if (enable) {
                        enterAltScreenLocked(true, true);
                    } else {
                        exitAltScreenLocked(true);
                    }
                    break;
                case 2004: // Bracketed paste mode
                    bracketedPaste = enable;
                    break;
                default:
                    break;
            }
        }
    }

    private void executeSecondaryCsi(char finalChar) {
        if (csiIntermediate != 0) {
            return;
        }
        if (finalChar == 'c' && csiParamRaw(0, 0) == 0) {
            // DA2: Secondary Device Attributes (xterm version 95+ so tmux enables modern capabilities)
            emitTerminalReply("\033[>0;95;0c");
        } else if (finalChar == 'q' && csiParamRaw(0, 0) == 0) {
            // XTVERSION: terminal version query (ESC[>q / ESC[>0q)
            emitTerminalReply("\033P>|xterm(370)\033\\");
        }
    }

    private void enterAltScreenLocked(boolean saveCur, boolean clearAlt) {
        if (saveCur) {
            saveCursor();
        }
        if (!usingAltScreen) {
            savedMainCells = this.cells;
            savedMainFgColors = this.fgColors;
            savedMainBgColors = this.bgColors;
            savedMainWidth = this.width;
            savedMainHeight = this.height;
            this.cells = new char[height][width];
            this.fgColors = new int[height][width];
            this.bgColors = new int[height][width];
            usingAltScreen = true;
            for (int y = 0; y < height; y++) {
                clearRow(y, DEFAULT_FG, DEFAULT_BG);
            }
        } else if (clearAlt) {
            for (int y = 0; y < height; y++) {
                clearRow(y, DEFAULT_FG, DEFAULT_BG);
            }
        }
        this.scrollTop = 0;
        this.scrollBottom = height - 1;
        this.originMode = false;
        this.pendingWrap = false;
        this.pendingFullScrollUp = 0;
        this.gridGeneration++;
        this.prevRenderedCursorX = -1;
        this.prevRenderedCursorY = -1;
        this.prevRenderedCursorVisible = false;
        Arrays.fill(dirtyRows, true);
    }

    private void exitAltScreenLocked(boolean restoreCur) {
        if (usingAltScreen) {
            if (savedMainCells != null) {
                if (savedMainWidth == this.width && savedMainHeight == this.height) {
                    this.cells = savedMainCells;
                    this.fgColors = savedMainFgColors;
                    this.bgColors = savedMainBgColors;
                } else {
                    char[][] adaptedCells = new char[height][width];
                    int[][] adaptedFg = new int[height][width];
                    int[][] adaptedBg = new int[height][width];
                    copyGridInto(
                        savedMainCells,
                        savedMainFgColors,
                        savedMainBgColors,
                        savedMainWidth,
                        savedMainHeight,
                        adaptedCells,
                        adaptedFg,
                        adaptedBg,
                        width,
                        height);
                    this.cells = adaptedCells;
                    this.fgColors = adaptedFg;
                    this.bgColors = adaptedBg;
                }
            }
            savedMainCells = null;
            savedMainFgColors = null;
            savedMainBgColors = null;
            savedMainWidth = 0;
            savedMainHeight = 0;
            usingAltScreen = false;
            this.scrollTop = 0;
            this.scrollBottom = height - 1;
            this.pendingFullScrollUp = 0;
            this.gridGeneration++;
            this.prevRenderedCursorX = -1;
            this.prevRenderedCursorY = -1;
            this.prevRenderedCursorVisible = false;
            Arrays.fill(dirtyRows, true);
        }
        if (restoreCur) {
            restoreCursor();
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
        // ITU T.416 colon-separated sub-parameters: 38:5:idx, 38:2::r:g:b, or 38:2:r:g:b
        int subCount = csiSubParamCounts[index];
        if (subCount > 0) {
            int mode = csiSubParams[index][0];
            if (mode == 5 && subCount >= 2) {
                applyExtendedRgb(ansi256ToRgb(csiSubParams[index][1]), foreground);
            } else if (mode == 2 && subCount >= 5) {
                int r = clamp(csiSubParams[index][2], 0, 255);
                int g = clamp(csiSubParams[index][3], 0, 255);
                int b = clamp(csiSubParams[index][4], 0, 255);
                applyExtendedRgb((r << 16) | (g << 8) | b, foreground);
            } else if (mode == 2 && subCount == 4) {
                int r = clamp(csiSubParams[index][1], 0, 255);
                int g = clamp(csiSubParams[index][2], 0, 255);
                int b = clamp(csiSubParams[index][3], 0, 255);
                applyExtendedRgb((r << 16) | (g << 8) | b, foreground);
            }
            return index;
        }

        // Standard semicolon-separated parameters: 38;5;idx or 38;2;r;g;b
        if (index + 1 >= csiParamCount) {
            return index;
        }
        int mode = csiParams[index + 1];
        if (mode == 5 && index + 2 < csiParamCount) {
            applyExtendedRgb(ansi256ToRgb(csiParams[index + 2]), foreground);
            return index + 2;
        }
        if (mode == 2 && index + 4 < csiParamCount) {
            int r = clamp(csiParams[index + 2], 0, 255);
            int g = clamp(csiParams[index + 3], 0, 255);
            int b = clamp(csiParams[index + 4], 0, 255);
            applyExtendedRgb((r << 16) | (g << 8) | b, foreground);
            return index + 4;
        }
        return index;
    }

    private void applyExtendedRgb(int rgb, boolean foreground) {
        if (foreground) {
            currentFgPaletteIdx = -1;
            currentFg = rgb;
        } else {
            currentBg = rgb;
        }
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
        savedOriginMode = originMode;
        savedAutoWrap = autoWrap;
        savedG0LineDrawing = g0LineDrawing;
        savedG1LineDrawing = g1LineDrawing;
        savedShiftOut = shiftOut;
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
        originMode = savedOriginMode;
        autoWrap = savedAutoWrap;
        g0LineDrawing = savedG0LineDrawing;
        g1LineDrawing = savedG1LineDrawing;
        shiftOut = savedShiftOut;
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
            if (autoWrap) {
                cursorX = 0;
                lineFeed();
            }
        }
        lastPrintedChar = ch;
        int fg = effectiveFg();
        int bg = effectiveBg();
        if (cells[cursorY][cursorX] != ch || fgColors[cursorY][cursorX] != fg || bgColors[cursorY][cursorX] != bg) {
            cells[cursorY][cursorX] = ch;
            fgColors[cursorY][cursorX] = fg;
            bgColors[cursorY][cursorX] = bg;
            dirtyRows[cursorY] = true;
        }
        if (cursorX >= width - 1) {
            if (autoWrap) {
                pendingWrap = true;
            }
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
                totalFullScrollUpCount += shift;
            } else {
                pendingFullScrollUp = 0;
                scrollEpoch++;
                Arrays.fill(dirtyRows, true);
            }
            return;
        }

        // Partial scroll region: cancel pending full-screen copy fast-path to keep GPU state exact.
        if (pendingFullScrollUp > 0) {
            pendingFullScrollUp = 0;
            scrollEpoch++;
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
            scrollEpoch++;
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
            scrollEpoch++;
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
        snapBaseDirtyRows = new boolean[h];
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
    /**
     * Clears any cached classic OpenComputers GPU/Screen binding (e.g. when the GPU or classic
     * screen is hot-removed), forcing a fresh bind when a screen is later connected and stopping
     * stale keyboard filtering against a disconnected screen.
     */
    public void unbindDisplay() {
        synchronized (flushLock) {
            this.gpuBound = false;
            this.boundGpuAddr = null;
            this.boundScreenAddr = null;
            this.lastGpuFg = -1;
            this.lastGpuBg = -1;
        }
    }

    public void flushToGpu(Machine machine, String gpuAddr, String screenAddr) {
        if (machine == null || gpuAddr == null || gpuAddr.isEmpty()) {
            unbindDisplay();
            return;
        }

        synchronized (flushLock) {
            String normScreen = (screenAddr != null && !screenAddr.isEmpty()) ? screenAddr : null;
            boolean needsBind = !gpuBound || !gpuAddr.equals(boundGpuAddr)
                || (normScreen != null && !normScreen.equals(boundScreenAddr));
            if (needsBind) {
                if (!bindAndQueryResolutionLocked(machine, gpuAddr, normScreen)) {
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

            final int flushW = (boundGpuWidth > 0) ? Math.min(w, boundGpuWidth) : w;
            final int flushH = (boundGpuHeight > 0) ? Math.min(h, boundGpuHeight) : h;
            boolean copyPerformed = false;
            int nextRowToFlush = 0;
            try {
                if (useCopyScroll && snapScroll < flushH) {
                    Object[] copyRes = machine.invoke(
                        gpuAddr,
                        "copy",
                        new Object[] { Integer.valueOf(1), Integer.valueOf(snapScroll + 1), Integer.valueOf(flushW),
                            Integer.valueOf(flushH - snapScroll), Integer.valueOf(0), Integer.valueOf(-snapScroll) });
                    boolean copyOk = copyRes != null && copyRes.length >= 1 && Boolean.TRUE.equals(copyRes[0]);
                    if (copyOk) {
                        copyPerformed = true;
                    } else {
                        // Fallback when a GPU or mock does not confirm copy(): repaint all rows cleanly.
                        synchronized (gridLock) {
                            if (this.gridGeneration == snapGen && this.width == w && this.height == h) {
                                for (int y = 0; y < flushH; y++) {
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

                for (int y = 0; y < flushH; y++) {
                    nextRowToFlush = y;
                    if (!snapDirtyRows[y]) {
                        continue;
                    }
                    flushSnapshotRow(
                        machine,
                        gpuAddr,
                        y,
                        flushW,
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

    private T4TargetState getOrCreateT4TargetStateLocked(ScreenT4Buffer target) {
        T4TargetState matched = null;
        for (int i = t4TargetStates.size() - 1; i >= 0; i--) {
            T4TargetState st = t4TargetStates.get(i);
            ScreenT4Buffer ref = st.targetRef.get();
            if (ref == null) {
                t4TargetStates.remove(i);
            } else if (ref == target) {
                matched = st;
            }
        }
        if (matched != null) {
            return matched;
        }
        if (t4TargetStates.size() >= MAX_T4_TARGET_STATES) {
            t4TargetStates.remove(0);
        }
        T4TargetState created = new T4TargetState(target);
        t4TargetStates.add(created);
        return created;
    }

    /**
     * Renders dirty terminal rows directly into a {@link TileEntityScreenT4}'s buffer using
     * {@link ScreenT4Buffer#shiftTextPixelsUp(int, int)} + single-lock
     * {@link ScreenT4Buffer#renderTextCellsBatch}, and when running in singleplayer with a
     * {@link ScreenT4DirectSwapchain} available, immediately publishes the updated dirty scanline
     * band straight into the direct swapchain for zero-latency, tear-free text rendering.
     */
    public boolean flushToScreenT4(TileEntityScreenT4 screenT4, boolean forceFull, boolean consumeDirty) {
        return flushToScreenT4((IScreenT4Host) screenT4, forceFull, consumeDirty);
    }

    /**
     * Renders dirty terminal rows directly into any {@link IScreenT4Host} (physical
     * {@link TileEntityScreenT4} or Rack-mountable {@code SmartTerminalServer}) using
     * {@link ScreenT4Buffer#shiftTextPixelsUp(int, int)} + single-lock
     * {@link ScreenT4Buffer#renderTextCellsBatch}, and when running in singleplayer with a
     * {@link ScreenT4DirectSwapchain} available, immediately publishes the updated dirty scanline
     * band straight into the direct swapchain for zero-latency, tear-free text rendering.
     */
    public boolean flushToScreenT4(IScreenT4Host screenT4, boolean forceFull, boolean consumeDirty) {
        if (screenT4 == null || screenT4.isHostInvalidOrUnloaded()) {
            return false;
        }
        IScreenT4Host orig = screenT4.resolveHost();
        if (orig == null || orig.isHostInvalidOrUnloaded()) {
            return false;
        }
        ScreenT4Buffer target = orig.getBuffer();
        if (target == null) {
            return false;
        }
        synchronized (flushLock) {
            t4SingleTargetScratch[0] = target;
            t4SingleDirectScratch[0] = orig.getDirectSwapchain();
            t4SingleForceScratch[0] = forceFull;
            try {
                return flushToScreenT4TargetsLocked(
                    t4SingleTargetScratch,
                    t4SingleDirectScratch,
                    1,
                    forceFull,
                    t4SingleForceScratch,
                    consumeDirty);
            } finally {
                t4SingleTargetScratch[0] = null;
                t4SingleDirectScratch[0] = null;
            }
        }
    }

    /**
     * Renders dirty terminal rows into all live {@link IScreenT4Host} targets (primary + mirrored
     * {@code SmartTerminalServer}s) with ONE {@code gridLock} snapshot and per-buffer fast-scroll /
     * cursor tracking, clearing {@code dirtyRows} and {@code pendingFullScrollUp} once at the end
     * only when {@code consumeDirty} is {@code true}.
     *
     * @param hosts            live Tier 4 display hosts to update
     * @param forceFullAll     forces a complete repaint on every host
     * @param forceFullPerHost optional per-host force-full flags aligned to {@code hosts}
     * @param consumeDirty     when {@code true}, clears {@code dirtyRows}/{@code pendingFullScrollUp}
     *                         once after snapshotting (set {@code false} when an OC GPU flush follows)
     * @return {@code true} if at least one host rendered updated rows
     */
    public boolean flushToScreenT4Hosts(List<IScreenT4Host> hosts, boolean forceFullAll, boolean[] forceFullPerHost,
        boolean consumeDirty) {
        if (hosts == null || hosts.isEmpty()) {
            return false;
        }
        int hostCount = hosts.size();
        if (hostCount == 1) {
            boolean force = forceFullAll || (forceFullPerHost != null && forceFullPerHost.length > 0
                && forceFullPerHost[0]);
            return flushToScreenT4(hosts.get(0), force, consumeDirty);
        }
        synchronized (flushLock) {
            ScreenT4Buffer[] targets = new ScreenT4Buffer[hostCount];
            ScreenT4DirectSwapchain[] directs = new ScreenT4DirectSwapchain[hostCount];
            boolean[] forces = new boolean[hostCount];
            int count = 0;
            for (int i = 0; i < hostCount; i++) {
                IScreenT4Host h = hosts.get(i);
                if (h == null || h.isHostInvalidOrUnloaded()) {
                    continue;
                }
                IScreenT4Host orig = h.resolveHost();
                if (orig == null || orig.isHostInvalidOrUnloaded()) {
                    continue;
                }
                ScreenT4Buffer buf = orig.getBuffer();
                if (buf == null) {
                    continue;
                }
                boolean hostForce = forceFullAll || (forceFullPerHost != null && i < forceFullPerHost.length
                    && forceFullPerHost[i]);
                int dupIdx = -1;
                for (int j = 0; j < count; j++) {
                    if (targets[j] == buf) {
                        dupIdx = j;
                        break;
                    }
                }
                if (dupIdx >= 0) {
                    forces[dupIdx] |= hostForce;
                    if (directs[dupIdx] == null) {
                        directs[dupIdx] = orig.getDirectSwapchain();
                    }
                    continue;
                }
                targets[count] = buf;
                directs[count] = orig.getDirectSwapchain();
                forces[count] = hostForce;
                count++;
            }
            if (count == 0) {
                return false;
            }
            return flushToScreenT4TargetsLocked(targets, directs, count, forceFullAll, forces, consumeDirty);
        }
    }

    /**
     * Renders dirty terminal rows directly into a {@link ScreenT4Buffer} using {@code BitmapFont8x16}
     * with full 24-bit TrueColor {@code fgColors}/{@code bgColors} fidelity (zero OC GPU calls),
     * utilizing single-lock {@link ScreenT4Buffer#shiftTextPixelsUp(int, int)} on full-screen
     * scrolls and single-lock {@link ScreenT4Buffer#renderTextCellsBatch} for dirty cells.
     *
     * @param target       destination Tier 4 pixel framebuffer
     * @param forceFull    forces a complete repaint (e.g. when returning from pixel mode)
     * @param consumeDirty when {@code true}, clears {@code dirtyRows}/{@code pendingFullScrollUp}
     *                     after snapshotting (set {@code false} when an OC GPU flush will follow)
     * @return {@code true} if at least one row was rendered
     */
    public boolean flushToScreenT4(ScreenT4Buffer target, boolean forceFull, boolean consumeDirty) {
        if (target == null) {
            return false;
        }
        synchronized (flushLock) {
            t4SingleTargetScratch[0] = target;
            t4SingleDirectScratch[0] = null;
            t4SingleForceScratch[0] = forceFull;
            try {
                return flushToScreenT4TargetsLocked(
                    t4SingleTargetScratch,
                    t4SingleDirectScratch,
                    1,
                    forceFull,
                    t4SingleForceScratch,
                    consumeDirty);
            } finally {
                t4SingleTargetScratch[0] = null;
                t4SingleDirectScratch[0] = null;
            }
        }
    }

    private boolean flushToScreenT4TargetsLocked(ScreenT4Buffer[] targets, ScreenT4DirectSwapchain[] directs, int count,
        boolean forceFullAll, boolean[] forceFullPerTarget, boolean consumeDirty) {
        if (count <= 0) {
            return false;
        }
        T4TargetState[] states = new T4TargetState[count];
        int[] bufResGens = new int[count];
        int[] targetTextCols = new int[count];
        int[] targetTextRows = new int[count];
        for (int i = 0; i < count; i++) {
            ScreenT4Buffer target = targets[i];
            states[i] = getOrCreateT4TargetStateLocked(target);
            bufResGens[i] = target.getResolutionGeneration();
            targetTextCols[i] = target.getTextColumns();
            targetTextRows[i] = target.getTextRows();
        }

        final int w;
        final int h;
        final long snapGen;
        final long snapScrollEpoch;
        final long snapScrollCount;
        final int curX;
        final int curY;
        final boolean drawCur;

        final int[] targetScrollDelta = new int[count];
        final boolean[] canFastScroll = new boolean[count];
        final boolean[] needFull = new boolean[count];
        final boolean[] needClearMargins = new boolean[count];
        final boolean[] cursorMoved = new boolean[count];
        final int[] effectiveRows = new int[count];
        final int[] shiftedPrevCurY = new int[count];
        boolean anyTargetNeedsWork = false;

        synchronized (gridLock) {
            w = this.width;
            h = this.height;
            snapGen = this.gridGeneration;
            snapScrollEpoch = this.scrollEpoch;
            snapScrollCount = this.totalFullScrollUpCount;
            curX = this.cursorX;
            curY = this.cursorY;
            drawCur = this.renderCursor && this.cursorVisible;

            for (int i = 0; i < count; i++) {
                T4TargetState st = states[i];
                boolean targetForce = forceFullAll || (forceFullPerTarget != null && i < forceFullPerTarget.length
                    && forceFullPerTarget[i]);
                boolean sameGeometry = !targetForce && (st.lastWidth == w)
                    && (st.lastHeight == h)
                    && (st.lastBufResGen == bufResGens[i])
                    && (st.lastGridGen == snapGen);
                int effRows = Math.min(h, targetTextRows[i]);
                effectiveRows[i] = effRows;
                boolean scrollEpochChanged = (st.lastScrollEpoch != snapScrollEpoch);
                long rawScrollDelta = (!scrollEpochChanged) ? (snapScrollCount - st.lastScrollCount) : -1L;
                int deltaScroll = 0;
                if (sameGeometry && !scrollEpochChanged && rawScrollDelta > 0L && rawScrollDelta < effRows
                    && h <= targetTextRows[i]) {
                    deltaScroll = (int) rawScrollDelta;
                }
                targetScrollDelta[i] = deltaScroll;
                boolean fastScroll = (deltaScroll > 0);
                boolean scrollOverflow = (!scrollEpochChanged && rawScrollDelta > 0L && !fastScroll);
                canFastScroll[i] = fastScroll;
                needFull[i] = !sameGeometry || scrollEpochChanged || scrollOverflow;
                needClearMargins[i] = !sameGeometry;
                cursorMoved[i] = (drawCur != st.prevCursorVisible)
                    || (drawCur && (curX != st.prevCursorX || curY != st.prevCursorY));
                shiftedPrevCurY[i] = (fastScroll && st.prevCursorVisible) ? (st.prevCursorY - deltaScroll) : -1;
                if (fastScroll || needFull[i]) {
                    anyTargetNeedsWork = true;
                }
            }

            ensureSnapshotCapacity(w, h);
            for (int y = 0; y < h; y++) {
                boolean baseDirty = dirtyRows[y];
                snapBaseDirtyRows[y] = baseDirty;
                boolean rowNeeded = baseDirty;
                if (!rowNeeded) {
                    for (int i = 0; i < count; i++) {
                        boolean scrolledInRow = canFastScroll[i] && (y >= effectiveRows[i] - targetScrollDelta[i]);
                        boolean cursorRow = (cursorMoved[i] && (y == curY || y == states[i].prevCursorY))
                            || (canFastScroll[i] && (y == curY || y == shiftedPrevCurY[i]));
                        if (needFull[i] || scrolledInRow || cursorRow) {
                            rowNeeded = true;
                            break;
                        }
                    }
                }
                if (rowNeeded) {
                    System.arraycopy(cells[y], 0, snapCells[y], 0, w);
                    System.arraycopy(fgColors[y], 0, snapFgColors[y], 0, w);
                    System.arraycopy(bgColors[y], 0, snapBgColors[y], 0, w);
                    anyTargetNeedsWork = true;
                }
                if (consumeDirty) {
                    dirtyRows[y] = false;
                }
            }
            if (consumeDirty) {
                this.pendingFullScrollUp = 0;
                prevRenderedCursorX = curX;
                prevRenderedCursorY = curY;
                prevRenderedCursorVisible = drawCur;
            }
        }

        boolean renderedAny = false;
        for (int i = 0; i < count; i++) {
            ScreenT4Buffer target = targets[i];
            ScreenT4DirectSwapchain direct = (directs != null && i < directs.length) ? directs[i] : null;
            T4TargetState st = states[i];

            boolean targetAnyRow = false;
            if (anyTargetNeedsWork) {
                for (int y = 0; y < h; y++) {
                    boolean scrolledInRow = canFastScroll[i] && (y >= effectiveRows[i] - targetScrollDelta[i]);
                    boolean cursorRow = (cursorMoved[i] && (y == curY || y == st.prevCursorY))
                        || (canFastScroll[i] && (y == curY || y == shiftedPrevCurY[i]));
                    boolean paintRow = needFull[i] || scrolledInRow || snapBaseDirtyRows[y] || cursorRow;
                    snapDirtyRows[y] = paintRow;
                    if (paintRow) {
                        targetAnyRow = true;
                    }
                }
            }

            if (!targetAnyRow && !canFastScroll[i]) {
                if (direct != null && !direct.isActive()) {
                    target.publishToDirectSwapchain(direct, 0, target.getHeight() - 1);
                }
                continue;
            }

            int effCols = Math.min(w, targetTextCols[i]);
            int effRows = effectiveRows[i];
            int minDirtyY = Integer.MAX_VALUE;
            int maxDirtyY = -1;

            if (canFastScroll[i]) {
                if (target.shiftTextPixelsUp(targetScrollDelta[i], DEFAULT_BG)) {
                    minDirtyY = 0;
                    maxDirtyY = Math.max(0, effRows * 16 - 1);
                }
            }

            target.renderTextCellsBatch(
                snapCells,
                snapFgColors,
                snapBgColors,
                snapDirtyRows,
                effCols,
                effRows,
                drawCur,
                curX,
                curY,
                needClearMargins[i],
                DEFAULT_BG,
                t4BatchBandScratch);
            if (t4BatchBandScratch[0] >= 0 && t4BatchBandScratch[1] >= t4BatchBandScratch[0]) {
                if (t4BatchBandScratch[0] < minDirtyY) {
                    minDirtyY = t4BatchBandScratch[0];
                }
                if (t4BatchBandScratch[1] > maxDirtyY) {
                    maxDirtyY = t4BatchBandScratch[1];
                }
            }
            for (int y = 0; y < h; y++) {
                snapDirtyRows[y] = false;
            }

            st.lastWidth = w;
            st.lastHeight = h;
            st.lastBufResGen = bufResGens[i];
            st.lastGridGen = snapGen;
            st.lastScrollEpoch = snapScrollEpoch;
            st.lastScrollCount = snapScrollCount;
            st.prevCursorX = curX;
            st.prevCursorY = curY;
            st.prevCursorVisible = drawCur;
            renderedAny = true;

            if (direct != null) {
                int pubMinY;
                int pubMaxY;
                if (minDirtyY <= maxDirtyY) {
                    pubMinY = minDirtyY;
                    pubMaxY = maxDirtyY;
                } else {
                    pubMinY = 0;
                    pubMaxY = target.getHeight() - 1;
                }
                target.publishToDirectSwapchain(direct, pubMinY, pubMaxY);
            }
        }

        return renderedAny;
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

            // If a specific replacement screen was requested (e.g. classic Screen A -> Screen B hot-swap)
            // or the GPU's previously bound screen is no longer connected while screenAddr IS connected,
            // force binding to screenAddr.
            if (activeScreen != null && screenAddr != null && !screenAddr.isEmpty()
                && !activeScreen.equals(screenAddr)) {
                Map<String, String> comps = machine.components();
                boolean disconnected = (comps != null && !comps.isEmpty() && comps.containsKey(screenAddr)
                    && !comps.containsKey(activeScreen));
                boolean swappedFromBound = (boundScreenAddr != null && activeScreen.equals(boundScreenAddr));
                if (disconnected || swappedFromBound) {
                    activeScreen = null;
                }
            }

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
        this.boundGpuWidth = effectiveW;
        this.boundGpuHeight = effectiveH;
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

    private static final byte[] SEQ_F1 = new byte[] { 0x1B, 'O', 'P' };
    private static final byte[] SEQ_F2 = new byte[] { 0x1B, 'O', 'Q' };
    private static final byte[] SEQ_F3 = new byte[] { 0x1B, 'O', 'R' };
    private static final byte[] SEQ_F4 = new byte[] { 0x1B, 'O', 'S' };
    private static final byte[] SEQ_F5 = new byte[] { 0x1B, '[', '1', '5', '~' };
    private static final byte[] SEQ_F6 = new byte[] { 0x1B, '[', '1', '7', '~' };
    private static final byte[] SEQ_F7 = new byte[] { 0x1B, '[', '1', '8', '~' };
    private static final byte[] SEQ_F8 = new byte[] { 0x1B, '[', '1', '9', '~' };
    private static final byte[] SEQ_F9 = new byte[] { 0x1B, '[', '2', '0', '~' };
    private static final byte[] SEQ_F10 = new byte[] { 0x1B, '[', '2', '1', '~' };
    private static final byte[] SEQ_F11 = new byte[] { 0x1B, '[', '2', '3', '~' };
    private static final byte[] SEQ_F12 = new byte[] { 0x1B, '[', '2', '4', '~' };
    static final byte[] SEQ_PASTE_START = new byte[] { 0x1B, '[', '2', '0', '0', '~' };
    static final byte[] SEQ_PASTE_END = new byte[] { 0x1B, '[', '2', '0', '1', '~' };

    /**
     * Translates an OpenComputers {@code key_down} event into Linux terminal UART RX bytes.
     */
    public void feedKeyDown(final Uart16550Device uart, int charCode, int keyCode) {
        if (uart == null) {
            return;
        }
        feedKeyDown(new ReplySink() {

            @Override
            public void pushRxBytes(byte[] bytes) {
                uart.pushRxBytes(bytes);
            }
        }, charCode, keyCode);
    }

    /**
     * Translates an OpenComputers {@code key_down} event into terminal RX bytes (respecting DECCKM
     * application cursor keys mode and standard xterm function keys F1..F12).
     */
    public void feedKeyDown(ReplySink sink, int charCode, int keyCode) {
        if (sink == null) {
            return;
        }

        // Standard control keys (by charCode or LWJGL keyCode).
        if (charCode == 13 || keyCode == 28 || keyCode == 156) {
            sink.pushRxBytes(new byte[] { '\r' });
            return;
        }
        if (charCode == 8 || keyCode == 14) {
            sink.pushRxBytes(new byte[] { 0x7F });
            return;
        }
        if (charCode == 9 || keyCode == 15) {
            sink.pushRxBytes(new byte[] { '\t' });
            return;
        }
        if (charCode == 27 || keyCode == 1) {
            sink.pushRxBytes(new byte[] { 0x1B });
            return;
        }

        boolean appCursor = isApplicationCursorKeys();

        // Navigation, editing, and function keys (LWJGL scan codes).
        switch (keyCode) {
            case 200: // Up
                sink.pushRxBytes(appCursor ? SEQ_APP_UP : SEQ_UP);
                return;
            case 208: // Down
                sink.pushRxBytes(appCursor ? SEQ_APP_DOWN : SEQ_DOWN);
                return;
            case 205: // Right
                sink.pushRxBytes(appCursor ? SEQ_APP_RIGHT : SEQ_RIGHT);
                return;
            case 203: // Left
                sink.pushRxBytes(appCursor ? SEQ_APP_LEFT : SEQ_LEFT);
                return;
            case 199: // Home
                sink.pushRxBytes(appCursor ? SEQ_APP_HOME : SEQ_HOME);
                return;
            case 207: // End
                sink.pushRxBytes(appCursor ? SEQ_APP_END : SEQ_END);
                return;
            case 211: // Delete
                sink.pushRxBytes(SEQ_DELETE);
                return;
            case 210: // Insert
                sink.pushRxBytes(SEQ_INSERT);
                return;
            case 201: // Page Up
                sink.pushRxBytes(SEQ_PGUP);
                return;
            case 209: // Page Down
                sink.pushRxBytes(SEQ_PGDN);
                return;
            case 59: // F1
                sink.pushRxBytes(SEQ_F1);
                return;
            case 60: // F2
                sink.pushRxBytes(SEQ_F2);
                return;
            case 61: // F3
                sink.pushRxBytes(SEQ_F3);
                return;
            case 62: // F4
                sink.pushRxBytes(SEQ_F4);
                return;
            case 63: // F5
                sink.pushRxBytes(SEQ_F5);
                return;
            case 64: // F6
                sink.pushRxBytes(SEQ_F6);
                return;
            case 65: // F7
                sink.pushRxBytes(SEQ_F7);
                return;
            case 66: // F8
                sink.pushRxBytes(SEQ_F8);
                return;
            case 67: // F9
                sink.pushRxBytes(SEQ_F9);
                return;
            case 68: // F10
                sink.pushRxBytes(SEQ_F10);
                return;
            case 87: // F11
                sink.pushRxBytes(SEQ_F11);
                return;
            case 88: // F12
                sink.pushRxBytes(SEQ_F12);
                return;
            default:
                break;
        }

        // Ctrl+A..Z (1..26), Ctrl+[\]^_ (28..31), and printable ASCII (32..126).
        if ((charCode >= 1 && charCode <= 31) || (charCode >= 32 && charCode <= 126)) {
            sink.pushRxBytes(new byte[] { (byte) charCode });
        } else if (charCode >= 128 && charCode <= 0xFFFF) {
            byte[] utf8 = String.valueOf((char) charCode)
                .getBytes(StandardCharsets.UTF_8);
            sink.pushRxBytes(utf8);
        }
    }

    /**
     * Sanitizes clipboard text for safe terminal delivery: collapses {@code \r\n} and {@code \n}
     * to {@code \r}, and strips {@code NUL}, C0 control characters other than {@code \t} and
     * {@code \r} (including {@code ESC 0x1B}), {@code DEL 0x7F}, and C1 CSI {@code U+009B} to
     * prevent {@code ESC[201~} bracketed-paste breakout while preserving all printable ASCII and
     * full UTF-8.
     */
    public static String sanitizeClipboardForTerminal(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        int len = text.length();
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch == '\r') {
                if (i + 1 < len && text.charAt(i + 1) == '\n') {
                    i++;
                }
                sb.append('\r');
            } else if (ch == '\n') {
                sb.append('\r');
            } else if (ch == '\t') {
                sb.append('\t');
            } else if (ch < 0x20 || ch == 0x7F || ch == '\u009B') {
                continue;
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    /**
     * Feeds pasted clipboard text into the Linux UART RX buffer as UTF-8 bytes, atomically
     * reserving space for {@code ESC[201~} when bracketed paste mode ({@code ESC[?2004h}) is
     * active so the guest is never trapped in paste mode on large pastes.
     */
    public void feedClipboard(final Uart16550Device uart, String text) {
        if (uart == null) {
            return;
        }
        feedClipboard(wrapUartSink(uart), text);
    }

    /**
     * Feeds pasted clipboard text into a terminal RX sink as UTF-8 bytes (wrapping in bracketed
     * paste markers when {@code ESC[?2004h} is active). When the sink is capacity-bounded,
     * reserves space for {@code ESC[201~} BEFORE the payload and truncates payload cleanly on a
     * UTF-8 boundary so the closing {@code ESC[201~} marker is never dropped.
     */
    public void feedClipboard(ReplySink sink, String text) {
        if (sink == null || text == null || text.isEmpty()) {
            return;
        }
        String sanitized = sanitizeClipboardForTerminal(text);
        if (sanitized.isEmpty()) {
            return;
        }
        boolean wrapPaste;
        synchronized (gridLock) {
            wrapPaste = this.bracketedPaste;
        }
        byte[] payload = sanitized.getBytes(StandardCharsets.UTF_8);
        if (sink instanceof BoundedReplySink) {
            BoundedReplySink bounded = (BoundedReplySink) sink;
            if (wrapPaste) {
                bounded.pushFramedRxBytes(SEQ_PASTE_START, payload, SEQ_PASTE_END);
            } else {
                int avail = bounded.getAvailableRxBytes();
                if (avail <= 0) {
                    return;
                }
                if (payload.length <= avail) {
                    bounded.pushRxBytes(payload);
                } else {
                    int take = Uart16550Device.truncateUtf8Boundary(payload, avail);
                    if (take > 0) {
                        bounded.pushRxBytes(Arrays.copyOf(payload, take));
                    }
                }
            }
            return;
        }
        if (wrapPaste) {
            sink.pushRxBytes(SEQ_PASTE_START);
        }
        sink.pushRxBytes(payload);
        if (wrapPaste) {
            sink.pushRxBytes(SEQ_PASTE_END);
        }
    }

    // -------------------------------------------------------------------------
    // XTerm Mouse Tracking Input (X10 ?9, VT200 ?1000, Drag ?1002, Any ?1003;
    // Normal raw-byte, SGR ?1006, and URXVT ?1015 encodings)
    // -------------------------------------------------------------------------

    /**
     * Maps Minecraft / LWJGL / OpenComputers mouse button indices ({@code 0=Left, 1=Right, 2=Middle})
     * to XTerm {@code Cb} button codes ({@code 0=Left, 1=Middle, 2=Right}), or {@code -1} if invalid.
     */
    private static int mapMcButtonToXterm(int mcButton) {
        if (mcButton == 0) {
            return 0; // Left
        }
        if (mcButton == 1) {
            return 2; // Right (swapped vs MC/LWJGL!)
        }
        if (mcButton == 2) {
            return 1; // Middle (swapped vs MC/LWJGL!)
        }
        return -1;
    }

    private static int mapMouseModifiersToXterm(int modifiers) {
        int bits = 0;
        if ((modifiers & MOUSE_MOD_SHIFT) != 0) {
            bits |= 4;
        }
        if ((modifiers & MOUSE_MOD_ALT) != 0) {
            bits |= 8;
        }
        if ((modifiers & MOUSE_MOD_CTRL) != 0) {
            bits |= 16;
        }
        return bits;
    }

    private static ReplySink wrapUartSink(final Uart16550Device uart) {
        if (uart == null) {
            return null;
        }
        return new BoundedReplySink() {

            @Override
            public void pushRxBytes(byte[] bytes) {
                uart.pushRxBytes(bytes);
            }

            @Override
            public int getAvailableRxBytes() {
                return uart.getAvailableRxSpace();
            }

            @Override
            public boolean pushFramedRxBytes(byte[] prefix, byte[] payload, byte[] suffix) {
                return uart.pushFramedRxBytes(prefix, payload, suffix);
            }
        };
    }

    private boolean emitMouseReport(ReplySink sink, int cb, int col, int row, boolean isRelease, int encoding,
        int termW, int termH) {
        if (sink == null) {
            return false;
        }
        int cx = clamp(col, 1, Math.max(1, termW));
        int cy = clamp(row, 1, Math.max(1, termH));
        if (encoding == MOUSE_ENCODING_SGR) {
            String seq = "\033[<" + cb + ";" + cx + ";" + cy + (isRelease ? 'm' : 'M');
            sink.pushRxBytes(seq.getBytes(StandardCharsets.US_ASCII));
            return true;
        }
        if (encoding == MOUSE_ENCODING_URXVT) {
            String seq = "\033[" + (32 + cb) + ";" + cx + ";" + cy + "M";
            sink.pushRxBytes(seq.getBytes(StandardCharsets.US_ASCII));
            return true;
        }
        // Legacy X10/Normal encoding MUST emit raw single bytes (never UTF-8!), clamped to 223.
        int clampedX = Math.min(cx, 223);
        int clampedY = Math.min(cy, 223);
        byte[] raw = new byte[] { 0x1B, '[', 'M', (byte) (32 + cb), (byte) (32 + clampedX), (byte) (32 + clampedY) };
        sink.pushRxBytes(raw);
        return true;
    }

    public boolean feedMousePress(Uart16550Device uart, int col, int row, int mcButton, int modifiers) {
        return feedMousePress(wrapUartSink(uart), col, row, mcButton, modifiers);
    }

    public boolean feedMousePress(ReplySink sink, int col, int row, int mcButton, int modifiers) {
        if (sink == null) {
            return false;
        }
        int xtermBtn = mapMcButtonToXterm(mcButton);
        if (xtermBtn < 0) {
            return false;
        }
        final int mode;
        final int encoding;
        final int termW;
        final int termH;
        synchronized (gridLock) {
            mode = this.mouseTrackingMode;
            encoding = this.mouseEncodingMode;
            termW = this.width;
            termH = this.height;
        }
        if (mode == MOUSE_MODE_NONE) {
            return false;
        }
        int modBits = (mode == MOUSE_MODE_X10) ? 0 : mapMouseModifiersToXterm(modifiers);
        int cb = xtermBtn | modBits;
        return emitMouseReport(sink, cb, col, row, false, encoding, termW, termH);
    }

    public boolean feedMouseRelease(Uart16550Device uart, int col, int row, int mcButton, int modifiers) {
        return feedMouseRelease(wrapUartSink(uart), col, row, mcButton, modifiers);
    }

    public boolean feedMouseRelease(ReplySink sink, int col, int row, int mcButton, int modifiers) {
        if (sink == null) {
            return false;
        }
        final int mode;
        final int encoding;
        final int termW;
        final int termH;
        synchronized (gridLock) {
            mode = this.mouseTrackingMode;
            encoding = this.mouseEncodingMode;
            termW = this.width;
            termH = this.height;
        }
        if (mode != MOUSE_MODE_VT200 && mode != MOUSE_MODE_BUTTON_EVENT && mode != MOUSE_MODE_ANY_EVENT) {
            return false;
        }
        int modBits = mapMouseModifiersToXterm(modifiers);
        int cb;
        if (encoding == MOUSE_ENCODING_SGR) {
            int xtermBtn = mapMcButtonToXterm(mcButton);
            if (xtermBtn < 0) {
                xtermBtn = 0;
            }
            cb = xtermBtn | modBits;
        } else {
            cb = 3 | modBits;
        }
        return emitMouseReport(sink, cb, col, row, true, encoding, termW, termH);
    }

    public boolean feedMouseDrag(Uart16550Device uart, int col, int row, int mcButton, int modifiers) {
        return feedMouseDrag(wrapUartSink(uart), col, row, mcButton, modifiers);
    }

    public boolean feedMouseDrag(ReplySink sink, int col, int row, int mcButton, int modifiers) {
        if (sink == null) {
            return false;
        }
        int xtermBtn = mapMcButtonToXterm(mcButton);
        if (xtermBtn < 0) {
            return false;
        }
        final int mode;
        final int encoding;
        final int termW;
        final int termH;
        synchronized (gridLock) {
            mode = this.mouseTrackingMode;
            encoding = this.mouseEncodingMode;
            termW = this.width;
            termH = this.height;
        }
        if (mode != MOUSE_MODE_BUTTON_EVENT && mode != MOUSE_MODE_ANY_EVENT) {
            return false;
        }
        int cb = (32 + xtermBtn) | mapMouseModifiersToXterm(modifiers);
        return emitMouseReport(sink, cb, col, row, false, encoding, termW, termH);
    }

    public boolean feedMouseMove(Uart16550Device uart, int col, int row, int modifiers) {
        return feedMouseMove(wrapUartSink(uart), col, row, modifiers);
    }

    public boolean feedMouseMove(ReplySink sink, int col, int row, int modifiers) {
        if (sink == null) {
            return false;
        }
        final int mode;
        final int encoding;
        final int termW;
        final int termH;
        synchronized (gridLock) {
            mode = this.mouseTrackingMode;
            encoding = this.mouseEncodingMode;
            termW = this.width;
            termH = this.height;
        }
        if (mode != MOUSE_MODE_ANY_EVENT) {
            return false;
        }
        int cb = 35 | mapMouseModifiersToXterm(modifiers);
        return emitMouseReport(sink, cb, col, row, false, encoding, termW, termH);
    }

    public boolean feedMouseWheel(Uart16550Device uart, int col, int row, int delta, int modifiers) {
        return feedMouseWheel(wrapUartSink(uart), col, row, delta, modifiers);
    }

    public boolean feedMouseWheel(ReplySink sink, int col, int row, int delta, int modifiers) {
        if (sink == null || delta == 0) {
            return false;
        }
        final int mode;
        final int encoding;
        final int termW;
        final int termH;
        synchronized (gridLock) {
            mode = this.mouseTrackingMode;
            encoding = this.mouseEncodingMode;
            termW = this.width;
            termH = this.height;
        }
        if (mode != MOUSE_MODE_VT200 && mode != MOUSE_MODE_BUTTON_EVENT && mode != MOUSE_MODE_ANY_EVENT) {
            return false;
        }
        int base = (delta > 0) ? 64 : 65;
        int cb = base | mapMouseModifiersToXterm(modifiers);
        return emitMouseReport(sink, cb, col, row, false, encoding, termW, termH);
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
                nbt.setInteger("physicalWidth", physicalWidth);
                nbt.setInteger("physicalHeight", physicalHeight);
                nbt.setBoolean("guestWindowResized", guestWindowResized);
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
                nbt.setBoolean("savedOriginMode", savedOriginMode);
                nbt.setBoolean("savedAutoWrap", savedAutoWrap);
                nbt.setBoolean("savedG0LineDrawing", savedG0LineDrawing);
                nbt.setBoolean("savedG1LineDrawing", savedG1LineDrawing);
                nbt.setBoolean("savedShiftOut", savedShiftOut);
                nbt.setInteger("scrollTop", scrollTop);
                nbt.setInteger("scrollBottom", scrollBottom);
                nbt.setInteger("currentFg", currentFg);
                nbt.setInteger("currentBg", currentBg);
                nbt.setInteger("currentFgIdx", currentFgPaletteIdx);
                nbt.setBoolean("bold", bold);
                nbt.setBoolean("reverse", reverse);
                nbt.setBoolean("originMode", originMode);
                nbt.setBoolean("autoWrap", autoWrap);
                nbt.setBoolean("applicationCursorKeys", applicationCursorKeys);
                nbt.setBoolean("bracketedPaste", bracketedPaste);
                nbt.setBoolean("g0LineDrawing", g0LineDrawing);
                nbt.setBoolean("g1LineDrawing", g1LineDrawing);
                nbt.setBoolean("shiftOut", shiftOut);
                nbt.setBoolean("cursorVisible", cursorVisible);
                nbt.setBoolean("bellPending", bellPending);
                nbt.setInteger("mouseTrackingMode", mouseTrackingMode);
                nbt.setInteger("mouseEncodingMode", mouseEncodingMode);
                nbt.setBoolean("usingAltScreen", usingAltScreen);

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

                if (usingAltScreen && savedMainCells != null
                    && savedMainFgColors != null
                    && savedMainBgColors != null
                    && savedMainWidth > 0
                    && savedMainHeight > 0) {
                    int mTotal = savedMainWidth * savedMainHeight;
                    StringBuilder mainChars = new StringBuilder(mTotal);
                    int[] mainFg = new int[mTotal];
                    int[] mainBg = new int[mTotal];
                    int mIdx = 0;
                    for (int y = 0; y < savedMainHeight; y++) {
                        mainChars.append(savedMainCells[y], 0, savedMainWidth);
                        System.arraycopy(savedMainFgColors[y], 0, mainFg, mIdx, savedMainWidth);
                        System.arraycopy(savedMainBgColors[y], 0, mainBg, mIdx, savedMainWidth);
                        mIdx += savedMainWidth;
                    }
                    nbt.setInteger("savedMainWidth", savedMainWidth);
                    nbt.setInteger("savedMainHeight", savedMainHeight);
                    nbt.setByteArray(
                        "savedMainCellsUtf8",
                        mainChars.toString()
                            .getBytes(StandardCharsets.UTF_8));
                    nbt.setIntArray("savedMainFgColors", mainFg);
                    nbt.setIntArray("savedMainBgColors", mainBg);
                }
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
                int savedPhysW = nbt.hasKey("physicalWidth") ? clamp(nbt.getInteger("physicalWidth"), 1, MAX_WIDTH)
                    : savedW;
                int savedPhysH = nbt.hasKey("physicalHeight") ? clamp(nbt.getInteger("physicalHeight"), 1, MAX_HEIGHT)
                    : savedH;
                this.physicalWidth = savedPhysW;
                this.physicalHeight = savedPhysH;
                this.guestWindowResized = nbt.hasKey("guestWindowResized") && nbt.getBoolean("guestWindowResized");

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
                savedOriginMode = nbt.getBoolean("savedOriginMode");
                savedAutoWrap = !nbt.hasKey("savedAutoWrap") || nbt.getBoolean("savedAutoWrap");
                savedG0LineDrawing = nbt.getBoolean("savedG0LineDrawing");
                savedG1LineDrawing = nbt.getBoolean("savedG1LineDrawing");
                savedShiftOut = nbt.getBoolean("savedShiftOut");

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
                originMode = nbt.getBoolean("originMode");
                autoWrap = !nbt.hasKey("autoWrap") || nbt.getBoolean("autoWrap");
                applicationCursorKeys = nbt.getBoolean("applicationCursorKeys");
                bracketedPaste = nbt.getBoolean("bracketedPaste");
                g0LineDrawing = nbt.getBoolean("g0LineDrawing");
                g1LineDrawing = nbt.getBoolean("g1LineDrawing");
                shiftOut = nbt.getBoolean("shiftOut");
                cursorVisible = !nbt.hasKey("cursorVisible") || nbt.getBoolean("cursorVisible");
                bellPending = nbt.getBoolean("bellPending");
                mouseTrackingMode = nbt.getInteger("mouseTrackingMode");
                mouseEncodingMode = nbt.getInteger("mouseEncodingMode");
                usingAltScreen = nbt.getBoolean("usingAltScreen");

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
                if (usingAltScreen && nbt.hasKey("savedMainWidth") && nbt.hasKey("savedMainHeight")) {
                    int mw = clamp(nbt.getInteger("savedMainWidth"), 1, MAX_WIDTH);
                    int mh = clamp(nbt.getInteger("savedMainHeight"), 1, MAX_HEIGHT);
                    savedMainWidth = mw;
                    savedMainHeight = mh;
                    savedMainCells = new char[mh][mw];
                    savedMainFgColors = new int[mh][mw];
                    savedMainBgColors = new int[mh][mw];
                    for (int y = 0; y < mh; y++) {
                        Arrays.fill(savedMainCells[y], ' ');
                        Arrays.fill(savedMainFgColors[y], DEFAULT_FG);
                        Arrays.fill(savedMainBgColors[y], DEFAULT_BG);
                    }
                    int mTotal = mw * mh;
                    if (nbt.hasKey("savedMainCellsUtf8")) {
                        String decoded = new String(nbt.getByteArray("savedMainCellsUtf8"), StandardCharsets.UTF_8);
                        int len = Math.min(decoded.length(), mTotal);
                        for (int i = 0; i < len; i++) {
                            savedMainCells[i / mw][i % mw] = decoded.charAt(i);
                        }
                    }
                    if (nbt.hasKey("savedMainFgColors")) {
                        int[] flatFg = nbt.getIntArray("savedMainFgColors");
                        int len = Math.min(flatFg.length, mTotal);
                        for (int i = 0; i < len; i++) {
                            savedMainFgColors[i / mw][i % mw] = flatFg[i];
                        }
                    }
                    if (nbt.hasKey("savedMainBgColors")) {
                        int[] flatBg = nbt.getIntArray("savedMainBgColors");
                        int len = Math.min(flatBg.length, mTotal);
                        for (int i = 0; i < len; i++) {
                            savedMainBgColors[i / mw][i % mw] = flatBg[i];
                        }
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
