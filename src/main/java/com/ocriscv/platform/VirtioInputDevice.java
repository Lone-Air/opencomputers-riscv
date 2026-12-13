package com.ocriscv.platform;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * Modern VirtIO-MMIO v2 Input Device ({@code virtio-input}, {@code device_id = 18}) split cleanly
 * into QEMU-style dedicated {@link DeviceRole#KEYBOARD} ({@code 0x1000A000}, PLIC IRQ {@code 11})
 * and {@link DeviceRole#POINTER_TABLET} ({@code 0x10011000}, PLIC IRQ {@code 18}) devices so Linux
 * {@code evdev}/{@code udev}/{@code libinput}/Xorg/Wayland/SDL classify keyboard and absolute
 * tablet pointer cleanly with zero {@code INPUT_PROP_DIRECT} touchscreen misclassification.
 */
public final class VirtioInputDevice implements MmioDevice {

    /** Hardware role for split QEMU-style VirtIO-Input devices. */
    public enum DeviceRole {
        KEYBOARD,
        POINTER_TABLET
    }

    public static final long BASE_ADDR = 0x1000_A000L;
    public static final long MMIO_BASE = BASE_ADDR;
    public static final long KEYBOARD_BASE_ADDR = BASE_ADDR;
    public static final long POINTER_BASE_ADDR = 0x1001_1000L;
    public static final long SIZE = 0x1000L;
    public static final int IRQ_NUM = 11;
    public static final int PLIC_IRQ = IRQ_NUM;
    public static final int KEYBOARD_IRQ_NUM = IRQ_NUM;
    public static final int POINTER_IRQ_NUM = 18;

    // VirtIO device status bits (VirtIO 1.1 spec section 2.1)
    public static final int VIRTIO_CONFIG_S_ACKNOWLEDGE = 1;
    public static final int VIRTIO_CONFIG_S_DRIVER = 2;
    public static final int VIRTIO_CONFIG_S_DRIVER_OK = 4;
    public static final int VIRTIO_CONFIG_S_FEATURES_OK = 8;

    public static final int MAGIC_VALUE = 0x7472_6976; // "virt"
    public static final int VERSION_MODERN = 2;
    public static final int DEVICE_ID_INPUT = 18;
    public static final int DEVICE_ID = DEVICE_ID_INPUT;
    public static final int VENDOR_ID_QEMU = 0x554D_4551; // "QEMU"

    public static final int QUEUE_EVENT = 0;
    public static final int QUEUE_STATUS = 1;
    public static final int NUM_QUEUES = 2;
    public static final int QUEUE_NUM_MAX = 64;

    // VirtIO-MMIO v2 register offsets
    public static final long REG_MAGIC_VALUE = 0x000L;
    public static final long REG_VERSION = 0x004L;
    public static final long REG_DEVICE_ID = 0x008L;
    public static final long REG_VENDOR_ID = 0x00CL;
    public static final long REG_DEVICE_FEATURES = 0x010L;
    public static final long REG_DEVICE_FEATURES_SEL = 0x014L;
    public static final long REG_DRIVER_FEATURES = 0x020L;
    public static final long REG_DRIVER_FEATURES_SEL = 0x024L;
    public static final long REG_QUEUE_SEL = 0x030L;
    public static final long REG_QUEUE_NUM_MAX = 0x034L;
    public static final long REG_QUEUE_NUM = 0x038L;
    public static final long REG_QUEUE_READY = 0x044L;
    public static final long REG_QUEUE_NOTIFY = 0x050L;
    public static final long REG_INTERRUPT_STATUS = 0x060L;
    public static final long REG_INTERRUPT_ACK = 0x064L;
    public static final long REG_STATUS = 0x070L;
    public static final long REG_QUEUE_DESC_LOW = 0x080L;
    public static final long REG_QUEUE_DESC_HIGH = 0x084L;
    public static final long REG_QUEUE_DRIVER_LOW = 0x090L;
    public static final long REG_QUEUE_DRIVER_HIGH = 0x094L;
    public static final long REG_QUEUE_DEVICE_LOW = 0x0A0L;
    public static final long REG_QUEUE_DEVICE_HIGH = 0x0A4L;
    public static final long REG_CONFIG_GENERATION = 0x0FCL;
    public static final long REG_CONFIG_BASE = 0x100L;

    public static final long VIRTIO_F_VERSION_1 = 1L << 32;

    // Virtqueue descriptor flags
    public static final int VRING_DESC_F_NEXT = 1;
    public static final int VRING_DESC_F_WRITE = 2;

    // VirtIO-Input config select constants (spec 5.8.2)
    public static final int VIRTIO_INPUT_CFG_UNSET = 0x00;
    public static final int VIRTIO_INPUT_CFG_ID_NAME = 0x01;
    public static final int VIRTIO_INPUT_CFG_ID_SERIAL = 0x02;
    public static final int VIRTIO_INPUT_CFG_ID_DEVIDS = 0x03;
    public static final int VIRTIO_INPUT_CFG_PROP_BITS = 0x10;
    public static final int VIRTIO_INPUT_CFG_EV_BITS = 0x11;
    public static final int VIRTIO_INPUT_CFG_ABS_INFO = 0x12;

    // Linux input event types (uapi/linux/input-event-codes.h)
    public static final int EV_SYN = 0x00;
    public static final int EV_KEY = 0x01;
    public static final int EV_REL = 0x02;
    public static final int EV_ABS = 0x03;
    public static final int EV_REP = 0x14;

    public static final int SYN_REPORT = 0x00;
    public static final int ABS_X = 0x00;
    public static final int ABS_Y = 0x01;
    public static final int REL_HWHEEL = 0x06;
    public static final int REL_WHEEL = 0x08;
    public static final int REP_DELAY = 0x00;
    public static final int REP_PERIOD = 0x01;

    public static final int BTN_LEFT = 0x110;
    public static final int BTN_RIGHT = 0x111;
    public static final int BTN_MIDDLE = 0x112;
    public static final int BTN_SIDE = 0x113;
    public static final int BTN_EXTRA = 0x114;

    public static final int KEY_TAB = 15;
    public static final int KEY_ENTER = 28;
    public static final int KEY_LEFTSHIFT = 42;

    private static final int ASCII_SHIFT_BIT = 1 << 8;

    public static final int INPUT_PROP_DIRECT = 0x01;

    public static final int ABS_MIN = 0;
    public static final int ABS_MAX = 32767;

    /** Size in bytes of {@code struct virtio_input_event} ({@code le16 type, le16 code, le32 value}). */
    public static final int EVENT_STRUCT_SIZE = 8;

    public static final String KEYBOARD_DEVICE_NAME = "OC-RISC-V VirtIO Keyboard";
    public static final String KEYBOARD_DEVICE_SERIAL = "ocriscv-kbd-0";
    public static final String POINTER_DEVICE_NAME = "OC-RISC-V VirtIO Tablet";
    public static final String POINTER_DEVICE_SERIAL = "ocriscv-tablet-0";
    public static final String DEVICE_NAME = KEYBOARD_DEVICE_NAME;
    public static final String DEVICE_SERIAL = KEYBOARD_DEVICE_SERIAL;

    private static final int MAX_PENDING_EVENTS = 1024;
    private static final int CONFIG_UNION_SIZE = 128;

    private static final String NBT_STATUS = "vinpStatus";
    private static final String NBT_DEV_FEAT_SEL = "vinpDevFeatSel";
    private static final String NBT_DRV_FEAT = "vinpDrvFeat";
    private static final String NBT_DRV_FEAT_SEL = "vinpDrvFeatSel";
    private static final String NBT_QUEUE_SEL = "vinpQueueSel";
    private static final String NBT_IRQ_STATUS = "vinpIrqStatus";
    private static final String NBT_CFG_SELECT = "vinpCfgSelect";
    private static final String NBT_CFG_SUBSEL = "vinpCfgSubsel";

    /**
     * Complete LWJGL 2 ({@code org.lwjgl.input.Keyboard}) keycode to Linux {@code KEY_*} lookup
     * table (0 = unmapped). Kept free of LWJGL class imports for dedicated-server safety.
     */
    private static final int[] LWJGL_TO_LINUX_KEY = buildLwjglToLinuxKeyTable();

    /**
     * US-QWERTY ASCII table for all 95 printable characters ({@code 0x20..0x7E}) plus
     * {@code '\t'}, {@code '\n'}, and {@code '\r'} packed as
     * {@code linuxKeyCode | (needShift ? ASCII_SHIFT_BIT : 0)}. Zero LWJGL imports.
     */
    private static final int[] ASCII_TO_LINUX_KEY = buildAsciiToLinuxKeyTable();

    private static int[] buildAsciiToLinuxKeyTable() {
        int[] map = new int[128];
        map['\t'] = KEY_TAB;
        map['\n'] = KEY_ENTER;
        map['\r'] = KEY_ENTER;
        map[' '] = 57; // KEY_SPACE

        // Number row: 1..0 and shifted !@#$%^&*()
        map['1'] = 2;
        map['!'] = 2 | ASCII_SHIFT_BIT;
        map['2'] = 3;
        map['@'] = 3 | ASCII_SHIFT_BIT;
        map['3'] = 4;
        map['#'] = 4 | ASCII_SHIFT_BIT;
        map['4'] = 5;
        map['$'] = 5 | ASCII_SHIFT_BIT;
        map['5'] = 6;
        map['%'] = 6 | ASCII_SHIFT_BIT;
        map['6'] = 7;
        map['^'] = 7 | ASCII_SHIFT_BIT;
        map['7'] = 8;
        map['&'] = 8 | ASCII_SHIFT_BIT;
        map['8'] = 9;
        map['*'] = 9 | ASCII_SHIFT_BIT;
        map['9'] = 10;
        map['('] = 10 | ASCII_SHIFT_BIT;
        map['0'] = 11;
        map[')'] = 11 | ASCII_SHIFT_BIT;

        // Punctuation pairs
        map['-'] = 12; // KEY_MINUS
        map['_'] = 12 | ASCII_SHIFT_BIT;
        map['='] = 13; // KEY_EQUAL
        map['+'] = 13 | ASCII_SHIFT_BIT;
        map['['] = 26; // KEY_LEFTBRACE
        map['{'] = 26 | ASCII_SHIFT_BIT;
        map[']'] = 27; // KEY_RIGHTBRACE
        map['}'] = 27 | ASCII_SHIFT_BIT;
        map[';'] = 39; // KEY_SEMICOLON
        map[':'] = 39 | ASCII_SHIFT_BIT;
        map['\''] = 40; // KEY_APOSTROPHE
        map['"'] = 40 | ASCII_SHIFT_BIT;
        map['`'] = 41; // KEY_GRAVE
        map['~'] = 41 | ASCII_SHIFT_BIT;
        map['\\'] = 43; // KEY_BACKSLASH
        map['|'] = 43 | ASCII_SHIFT_BIT;
        map[','] = 51; // KEY_COMMA
        map['<'] = 51 | ASCII_SHIFT_BIT;
        map['.'] = 52; // KEY_DOT
        map['>'] = 52 | ASCII_SHIFT_BIT;
        map['/'] = 53; // KEY_SLASH
        map['?'] = 53 | ASCII_SHIFT_BIT;

        // QWERTY letter rows
        String row1 = "qwertyuiop";
        for (int i = 0; i < row1.length(); i++) {
            char lc = row1.charAt(i);
            int code = 16 + i;
            map[lc] = code;
            map[lc - ('a' - 'A')] = code | ASCII_SHIFT_BIT;
        }
        String row2 = "asdfghjkl";
        for (int i = 0; i < row2.length(); i++) {
            char lc = row2.charAt(i);
            int code = 30 + i;
            map[lc] = code;
            map[lc - ('a' - 'A')] = code | ASCII_SHIFT_BIT;
        }
        String row3 = "zxcvbnm";
        for (int i = 0; i < row3.length(); i++) {
            char lc = row3.charAt(i);
            int code = 44 + i;
            map[lc] = code;
            map[lc - ('a' - 'A')] = code | ASCII_SHIFT_BIT;
        }
        return map;
    }

    /**
     * Returns the Linux {@code KEY_*} scan code for a US-QWERTY ASCII character ({@code 0x20..0x7E},
     * {@code '\t'}, {@code '\n'}, {@code '\r'}), or {@code 0} if unmapped.
     */
    public static int asciiToLinuxKeyCode(char ch) {
        if (ch >= ASCII_TO_LINUX_KEY.length) {
            return 0;
        }
        return ASCII_TO_LINUX_KEY[ch] & 0xFF;
    }

    /**
     * Returns {@code true} iff synthesizing {@code ch} on US-QWERTY requires holding
     * {@link #KEY_LEFTSHIFT}.
     */
    public static boolean asciiRequiresShift(char ch) {
        return ch < ASCII_TO_LINUX_KEY.length && (ASCII_TO_LINUX_KEY[ch] & ASCII_SHIFT_BIT) != 0;
    }

    private static int[] buildLwjglToLinuxKeyTable() {
        int[] map = new int[256];
        // LWJGL 2 codes 1..83 match PC AT Set 1 / Linux input-event-codes 1:1.
        for (int i = 1; i <= 83; i++) {
            map[i] = i;
        }
        // ISO extra key + F11, F12
        map[86] = 86; // KEY_102ND
        map[87] = 87; // KEY_F11
        map[88] = 88; // KEY_F12
        // F13..F19
        map[100] = 183; // KEY_F13
        map[101] = 184; // KEY_F14
        map[102] = 185; // KEY_F15
        map[103] = 186; // KEY_F16
        map[104] = 187; // KEY_F17
        map[105] = 188; // KEY_F18
        map[113] = 189; // KEY_F19
        // Extended keys (LWJGL 2 constants)
        map[141] = 117; // KEY_NUMPADEQUALS -> KEY_KPEQUAL
        map[156] = 96; // KEY_NUMPADENTER -> KEY_KPENTER
        map[157] = 97; // KEY_RCONTROL -> KEY_RIGHTCTRL
        map[179] = 121; // KEY_NUMPADCOMMA -> KEY_KPCOMMA
        map[181] = 98; // KEY_DIVIDE -> KEY_KPSLASH
        map[183] = 99; // KEY_SYSRQ -> KEY_SYSRQ
        map[184] = 100; // KEY_RMENU -> KEY_RIGHTALT
        map[197] = 119; // KEY_PAUSE -> KEY_PAUSE
        map[199] = 102; // KEY_HOME -> KEY_HOME
        map[200] = 103; // KEY_UP -> KEY_UP
        map[201] = 104; // KEY_PRIOR -> KEY_PAGEUP
        map[203] = 105; // KEY_LEFT -> KEY_LEFT
        map[205] = 106; // KEY_RIGHT -> KEY_RIGHT
        map[207] = 107; // KEY_END -> KEY_END
        map[208] = 108; // KEY_DOWN -> KEY_DOWN
        map[209] = 109; // KEY_NEXT -> KEY_PAGEDOWN
        map[210] = 110; // KEY_INSERT -> KEY_INSERT
        map[211] = 111; // KEY_DELETE -> KEY_DELETE
        map[219] = 125; // KEY_LMETA -> KEY_LEFTMETA
        map[220] = 126; // KEY_RMETA -> KEY_RIGHTMETA
        map[221] = 127; // KEY_APPS -> KEY_COMPOSE
        return map;
    }

    /**
     * Converts an LWJGL 2 keyboard scan code to a Linux {@code KEY_*} event code, or {@code 0}
     * if unmapped.
     */
    public static int lwjglToLinuxKey(int lwjglKeyCode) {
        if (lwjglKeyCode <= 0 || lwjglKeyCode >= LWJGL_TO_LINUX_KEY.length) {
            return 0;
        }
        return LWJGL_TO_LINUX_KEY[lwjglKeyCode];
    }

    private static final class Descriptor {

        final long addr;
        final int len;
        final int flags;

        Descriptor(long addr, int len, int flags) {
            this.addr = addr;
            this.len = len;
            this.flags = flags;
        }
    }

    private static final class VirtQueue {

        int num;
        boolean ready;
        long descAddr;
        long availAddr;
        long usedAddr;
        int lastAvailIdx;
        int lastUsedIdx;

        void reset() {
            num = 0;
            ready = false;
            descAddr = 0L;
            availAddr = 0L;
            usedAddr = 0L;
            lastAvailIdx = 0;
            lastUsedIdx = 0;
        }

        void save(NBTTagCompound nbt, int index) {
            String p = "vinpQ" + index + "_";
            nbt.setInteger(p + "num", num);
            nbt.setBoolean(p + "ready", ready);
            nbt.setLong(p + "desc", descAddr);
            nbt.setLong(p + "avail", availAddr);
            nbt.setLong(p + "used", usedAddr);
            nbt.setInteger(p + "lastAvail", lastAvailIdx);
            nbt.setInteger(p + "lastUsed", lastUsedIdx);
        }

        void load(NBTTagCompound nbt, int index) {
            String p = "vinpQ" + index + "_";
            num = nbt.getInteger(p + "num") & 0xFFFF;
            ready = nbt.getBoolean(p + "ready");
            descAddr = nbt.getLong(p + "desc");
            availAddr = nbt.getLong(p + "avail");
            usedAddr = nbt.getLong(p + "used");
            lastAvailIdx = nbt.getInteger(p + "lastAvail") & 0xFFFF;
            lastUsedIdx = nbt.getInteger(p + "lastUsed") & 0xFFFF;
        }
    }

    private static final class InputEvent {

        final int type;
        final int code;
        final int value;

        InputEvent(int type, int code, int value) {
            this.type = type & 0xFFFF;
            this.code = code & 0xFFFF;
            this.value = value;
        }
    }

    private final RamMemory ram;
    private final PlicDevice plic;
    private final DeviceRole role;
    private final long baseAddr;
    private final int irqNum;
    private final VirtQueue[] queues = new VirtQueue[NUM_QUEUES];
    private final Deque<InputEvent> pendingEvents = new ArrayDeque<InputEvent>(64);
    private final boolean[] pressedKeys = new boolean[249];
    private int pressedKeyCount;
    private int pressedButtonsMask;

    private int status;
    private int deviceFeaturesSel;
    private long driverFeatures;
    private int driverFeaturesSel;
    private int queueSel;
    private int interruptStatus;

    private int cfgSelect;
    private int cfgSubsel;
    private int cfgSize;
    private final byte[] cfgUnion = new byte[CONFIG_UNION_SIZE];

    public VirtioInputDevice(RamMemory ram, PlicDevice plic) {
        this(ram, plic, DeviceRole.KEYBOARD);
    }

    public VirtioInputDevice(RamMemory ram, PlicDevice plic, DeviceRole role) {
        if (ram == null) {
            throw new IllegalArgumentException("ram must not be null");
        }
        DeviceRole resolvedRole = (role != null) ? role : DeviceRole.KEYBOARD;
        this.ram = ram;
        this.plic = plic;
        this.role = resolvedRole;
        if (resolvedRole == DeviceRole.POINTER_TABLET) {
            this.baseAddr = POINTER_BASE_ADDR;
            this.irqNum = POINTER_IRQ_NUM;
        } else {
            this.baseAddr = KEYBOARD_BASE_ADDR;
            this.irqNum = KEYBOARD_IRQ_NUM;
        }
        for (int i = 0; i < NUM_QUEUES; i++) {
            this.queues[i] = new VirtQueue();
        }
    }

    @Override
    public long getBaseAddress() {
        return baseAddr;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    public int getIrqNumber() {
        return irqNum;
    }

    public DeviceRole getRole() {
        return role;
    }

    public String getDeviceName() {
        return (role == DeviceRole.POINTER_TABLET) ? POINTER_DEVICE_NAME : KEYBOARD_DEVICE_NAME;
    }

    public String getDeviceSerial() {
        return (role == DeviceRole.POINTER_TABLET) ? POINTER_DEVICE_SERIAL : KEYBOARD_DEVICE_SERIAL;
    }

    public synchronized boolean isDriverReady() {
        return (status & VIRTIO_CONFIG_S_DRIVER_OK) != 0 && queues[QUEUE_EVENT].ready && queues[QUEUE_EVENT].num > 0;
    }

    public synchronized int getPendingEventCount() {
        return pendingEvents.size();
    }

    public synchronized boolean isKeyPressed(int linuxKeyCode) {
        return linuxKeyCode > 0 && linuxKeyCode < pressedKeys.length && pressedKeys[linuxKeyCode];
    }

    public synchronized int getPressedKeyCount() {
        return pressedKeyCount;
    }

    public synchronized boolean isMouseButtonPressed(int button) {
        return button >= 0 && button <= 4 && (pressedButtonsMask & (1 << button)) != 0;
    }

    public synchronized int getPressedButtonsMask() {
        return pressedButtonsMask;
    }

    /**
     * Releases every currently-pressed Linux key code by emitting atomic
     * {@code (EV_KEY, code, 0) + (EV_SYN, SYN_REPORT, 0)} frames (preventing stuck keys / infinite
     * {@code EV_REP} autorepeat on GUI close or pixel-&gt;text mode transitions).
     *
     * @return number of pressed keys released
     */
    public synchronized int releaseAllPressedKeys() {
        if (pressedKeyCount <= 0) {
            return 0;
        }
        int released = 0;
        for (int k = 1; k < pressedKeys.length; k++) {
            if (pressedKeys[k]) {
                pressedKeys[k] = false;
                pushSynFrame2Locked(EV_KEY, k, 0);
                released++;
            }
        }
        pressedKeyCount = 0;
        return released;
    }

    /**
     * Releases every currently-pressed mouse button ({@code 0..4}) by emitting atomic
     * {@code (EV_KEY, BTN_*, 0) + (EV_SYN, SYN_REPORT, 0)} frames so exiting capture or closing
     * the screen GUI never leaves a mouse button stuck down in the guest.
     *
     * @return number of pressed mouse buttons released
     */
    public synchronized int releaseAllPressedButtons() {
        if (pressedButtonsMask == 0) {
            return 0;
        }
        int released = 0;
        for (int btn = 0; btn <= 4; btn++) {
            int bit = 1 << btn;
            if ((pressedButtonsMask & bit) != 0) {
                pressedButtonsMask &= ~bit;
                int code = mouseButtonToEvdevCode(btn);
                if (code >= 0) {
                    pushSynFrame2Locked(EV_KEY, code, 0);
                }
                released++;
            }
        }
        pressedButtonsMask = 0;
        return released;
    }

    private static int mouseButtonToEvdevCode(int button) {
        switch (button) {
            case 0:
                return BTN_LEFT;
            case 1:
                return BTN_RIGHT;
            case 2:
                return BTN_MIDDLE;
            case 3:
                return BTN_SIDE;
            case 4:
                return BTN_EXTRA;
            default:
                return -1;
        }
    }

    // -------------------------------------------------------------------------
    // Host-side input event injection API
    // -------------------------------------------------------------------------

    /**
     * Drops the oldest complete {@code EV_SYN/SYN_REPORT}-delimited packet from
     * {@link #pendingEvents} (or a single raw event if no {@code SYN_REPORT} appears within the
     * head window), guaranteeing queue overflow never splits a multi-event {@code EV_SYN} frame.
     */
    private boolean dropOldestFrameLocked() {
        if (pendingEvents.isEmpty()) {
            return false;
        }
        int scan = 0;
        int synPos = -1;
        for (InputEvent ev : pendingEvents) {
            if (ev.type == EV_SYN && ev.code == SYN_REPORT) {
                synPos = scan;
                break;
            }
            scan++;
            if (scan >= 16) {
                break;
            }
        }
        if (synPos >= 0) {
            for (int i = 0; i <= synPos; i++) {
                pendingEvents.pollFirst();
            }
        } else {
            pendingEvents.pollFirst();
        }
        return true;
    }

    private boolean ensureCapacityForFrameLocked(int frameSize) {
        if (frameSize <= 0 || frameSize > MAX_PENDING_EVENTS) {
            return false;
        }
        while (pendingEvents.size() + frameSize > MAX_PENDING_EVENTS) {
            if (!dropOldestFrameLocked()) {
                return false;
            }
        }
        return pendingEvents.size() + frameSize <= MAX_PENDING_EVENTS;
    }

    private void pushSynFrame2Locked(int type, int code, int value) {
        if (!ensureCapacityForFrameLocked(2)) {
            return;
        }
        pendingEvents.addLast(new InputEvent(type, code, value));
        pendingEvents.addLast(new InputEvent(EV_SYN, SYN_REPORT, 0));
    }

    private void pushSynFrame3Locked(int type1, int code1, int val1, int type2, int code2, int val2) {
        if (!ensureCapacityForFrameLocked(3)) {
            return;
        }
        pendingEvents.addLast(new InputEvent(type1, code1, val1));
        pendingEvents.addLast(new InputEvent(type2, code2, val2));
        pendingEvents.addLast(new InputEvent(EV_SYN, SYN_REPORT, 0));
    }

    /**
     * Enqueues a raw VirtIO input event ({@code type, code, value}). Call {@link #poll()} from
     * the execution loop to deliver queued events into guest {@code eventq} buffers.
     */
    public synchronized void pushEvent(int type, int code, int value) {
        if (pendingEvents.size() >= MAX_PENDING_EVENTS) {
            dropOldestFrameLocked();
        }
        pendingEvents.addLast(new InputEvent(type, code, value));
    }

    /**
     * Pushes an absolute tablet pointer move in normalized {@code 0..32767} coordinates followed
     * atomically by {@code EV_SYN / SYN_REPORT}.
     */
    public synchronized void pushMouseMove(int normX, int normY) {
        int clampedX = Math.max(ABS_MIN, Math.min(ABS_MAX, normX));
        int clampedY = Math.max(ABS_MIN, Math.min(ABS_MAX, normY));
        pushSynFrame3Locked(EV_ABS, ABS_X, clampedX, EV_ABS, ABS_Y, clampedY);
    }

    /**
     * Converts pixel coordinates {@code (px, py)} within a {@code screenWidth x screenHeight}
     * framebuffer to normalized {@code 0..32767} tablet coordinates and pushes the move event.
     */
    public void pushMouseMovePixel(int px, int py, int screenWidth, int screenHeight) {
        int maxX = Math.max(1, screenWidth - 1);
        int maxY = Math.max(1, screenHeight - 1);
        int clampedPx = Math.max(0, Math.min(maxX, px));
        int clampedPy = Math.max(0, Math.min(maxY, py));
        int normX = (int) (((long) clampedPx * ABS_MAX) / maxX);
        int normY = (int) (((long) clampedPy * ABS_MAX) / maxY);
        pushMouseMove(normX, normY);
    }

    /**
     * Pushes a mouse button press/release ({@code button}: {@code 0=left, 1=right, 2=middle,
     * 3=side/back, 4=extra/forward}).
     */
    public synchronized void pushMouseButton(int button, boolean pressed) {
        int code = mouseButtonToEvdevCode(button);
        if (code < 0) {
            return;
        }
        int bit = 1 << button;
        if (pressed) {
            pressedButtonsMask |= bit;
        } else {
            pressedButtonsMask &= ~bit;
        }
        pushSynFrame2Locked(EV_KEY, code, pressed ? 1 : 0);
    }

    /**
     * Pushes a vertical mouse wheel scroll delta ({@code +1} up, {@code -1} down).
     */
    public synchronized void pushMouseWheel(int delta) {
        if (delta == 0) {
            return;
        }
        pushSynFrame2Locked(EV_REL, REL_WHEEL, delta);
    }

    /**
     * Pushes a horizontal mouse wheel scroll delta ({@code +1} right, {@code -1} left).
     */
    public synchronized void pushMouseHWheel(int delta) {
        if (delta == 0) {
            return;
        }
        pushSynFrame2Locked(EV_REL, REL_HWHEEL, delta);
    }

    /**
     * Pushes a Linux {@code KEY_*} press or release followed atomically by
     * {@code EV_SYN / SYN_REPORT}. Duplicate key-down repeats while already held are ignored so
     * guest {@code EV_REP} kernel autorepeat runs cleanly without overflowing {@code pendingEvents}.
     */
    public synchronized void pushKey(int linuxKeyCode, boolean pressed) {
        if (linuxKeyCode <= 0 || linuxKeyCode > 248) {
            return;
        }
        boolean wasPressed = pressedKeys[linuxKeyCode];
        if (pressed) {
            if (wasPressed) {
                return;
            }
            pressedKeys[linuxKeyCode] = true;
            pressedKeyCount++;
        } else if (wasPressed) {
            pressedKeys[linuxKeyCode] = false;
            if (pressedKeyCount > 0) {
                pressedKeyCount--;
            }
        }
        pushSynFrame2Locked(EV_KEY, linuxKeyCode, pressed ? 1 : 0);
    }

    private void clearPressedKeyTrackingLocked(int linuxKeyCode) {
        if (linuxKeyCode > 0 && linuxKeyCode < pressedKeys.length && pressedKeys[linuxKeyCode]) {
            pressedKeys[linuxKeyCode] = false;
            if (pressedKeyCount > 0) {
                pressedKeyCount--;
            }
        }
    }

    /**
     * Synthesizes a US-QWERTY ASCII character ({@code 0x20..0x7E}, {@code '\t'}, {@code '\n'}, or
     * {@code '\r'}) as atomic {@code EV_SYN}-delimited frames
     * ({@code shiftDown -> keyDown -> keyUp -> shiftUp} when shifted, or {@code keyDown -> keyUp}
     * when unshifted), reserving all frame slots up front so {@link #KEY_LEFTSHIFT} is never left
     * stuck.
     *
     * @return {@code true} if the character was mapped and enqueued; {@code false} if unmapped
     */
    public synchronized boolean pushAsciiChar(char ch) {
        if (ch >= ASCII_TO_LINUX_KEY.length) {
            return false;
        }
        int entry = ASCII_TO_LINUX_KEY[ch];
        if (entry == 0) {
            return false;
        }
        int linuxKey = entry & 0xFF;
        boolean needShift = (entry & ASCII_SHIFT_BIT) != 0;
        if (needShift) {
            if (!ensureCapacityForFrameLocked(8)) {
                return false;
            }
            pendingEvents.addLast(new InputEvent(EV_KEY, KEY_LEFTSHIFT, 1));
            pendingEvents.addLast(new InputEvent(EV_SYN, SYN_REPORT, 0));
            pendingEvents.addLast(new InputEvent(EV_KEY, linuxKey, 1));
            pendingEvents.addLast(new InputEvent(EV_SYN, SYN_REPORT, 0));
            pendingEvents.addLast(new InputEvent(EV_KEY, linuxKey, 0));
            pendingEvents.addLast(new InputEvent(EV_SYN, SYN_REPORT, 0));
            pendingEvents.addLast(new InputEvent(EV_KEY, KEY_LEFTSHIFT, 0));
            pendingEvents.addLast(new InputEvent(EV_SYN, SYN_REPORT, 0));
            clearPressedKeyTrackingLocked(linuxKey);
            clearPressedKeyTrackingLocked(KEY_LEFTSHIFT);
            return true;
        }
        if (!ensureCapacityForFrameLocked(4)) {
            return false;
        }
        pendingEvents.addLast(new InputEvent(EV_KEY, linuxKey, 1));
        pendingEvents.addLast(new InputEvent(EV_SYN, SYN_REPORT, 0));
        pendingEvents.addLast(new InputEvent(EV_KEY, linuxKey, 0));
        pendingEvents.addLast(new InputEvent(EV_SYN, SYN_REPORT, 0));
        clearPressedKeyTrackingLocked(linuxKey);
        return true;
    }

    /**
     * Non-blocking poll invoked from the VM execution loop (or unit tests) to deliver queued
     * input events into guest {@code eventq} buffers and assert PLIC IRQ {@value #IRQ_NUM}.
     */
    public synchronized void poll() {
        flushPendingEvents();
    }

    // -------------------------------------------------------------------------
    // VirtIO-Input configuration space (0x100..0x187)
    // -------------------------------------------------------------------------

    private void rebuildConfigUnion() {
        Arrays.fill(cfgUnion, (byte) 0);
        cfgSize = 0;

        switch (cfgSelect) {
            case VIRTIO_INPUT_CFG_ID_NAME: {
                byte[] bytes = getDeviceName().getBytes(StandardCharsets.UTF_8);
                int len = Math.min(bytes.length, CONFIG_UNION_SIZE);
                System.arraycopy(bytes, 0, cfgUnion, 0, len);
                cfgSize = len;
                break;
            }
            case VIRTIO_INPUT_CFG_ID_SERIAL: {
                byte[] bytes = getDeviceSerial().getBytes(StandardCharsets.UTF_8);
                int len = Math.min(bytes.length, CONFIG_UNION_SIZE);
                System.arraycopy(bytes, 0, cfgUnion, 0, len);
                cfgSize = len;
                break;
            }
            case VIRTIO_INPUT_CFG_ID_DEVIDS: {
                // struct virtio_input_devids { le16 bustype, vendor, product, version }
                putLe16(cfgUnion, 0, 0x0006); // BUS_VIRTUAL
                putLe16(cfgUnion, 2, 0x0627); // QEMU/OC-RISCV vendor
                putLe16(cfgUnion, 4, role == DeviceRole.POINTER_TABLET ? 0x0002 : 0x0001); // product
                putLe16(cfgUnion, 6, 0x0001); // version
                cfgSize = 8;
                break;
            }
            case VIRTIO_INPUT_CFG_PROP_BITS: {
                // Intentionally empty (ZERO INPUT_PROP_DIRECT!) so udev/libinput/Xorg/SDL classify
                // the VirtIO Tablet as a real pointer/mouse rather than a touchscreen without BTN_TOUCH.
                cfgSize = 0;
                break;
            }
            case VIRTIO_INPUT_CFG_EV_BITS: {
                if (role == DeviceRole.POINTER_TABLET) {
                    if (cfgSubsel == EV_KEY) {
                        setBit(cfgUnion, BTN_LEFT);
                        setBit(cfgUnion, BTN_RIGHT);
                        setBit(cfgUnion, BTN_MIDDLE);
                        setBit(cfgUnion, BTN_SIDE);
                        setBit(cfgUnion, BTN_EXTRA);
                        cfgSize = (BTN_EXTRA >>> 3) + 1; // 35 bytes (mouse buttons 0..4 only, zero keyboard keys)
                    } else if (cfgSubsel == EV_REL) {
                        setBit(cfgUnion, REL_HWHEEL);
                        setBit(cfgUnion, REL_WHEEL);
                        cfgSize = (REL_WHEEL >>> 3) + 1; // 2 bytes
                    } else if (cfgSubsel == EV_ABS) {
                        setBit(cfgUnion, ABS_X);
                        setBit(cfgUnion, ABS_Y);
                        cfgSize = 1;
                    }
                } else {
                    if (cfgSubsel == EV_KEY) {
                        // Keyboard keys 1..248 only (zero pointer buttons)
                        for (int k = 1; k <= 248; k++) {
                            setBit(cfgUnion, k);
                        }
                        cfgSize = (248 >>> 3) + 1; // 32 bytes
                    } else if (cfgSubsel == EV_REP) {
                        setBit(cfgUnion, REP_DELAY);
                        setBit(cfgUnion, REP_PERIOD);
                        cfgSize = 1;
                    }
                }
                break;
            }
            case VIRTIO_INPUT_CFG_ABS_INFO: {
                if (role == DeviceRole.POINTER_TABLET && (cfgSubsel == ABS_X || cfgSubsel == ABS_Y)) {
                    // struct virtio_input_absinfo { le32 min, max, fuzz, flat, res }
                    putLe32(cfgUnion, 0, ABS_MIN);
                    putLe32(cfgUnion, 4, ABS_MAX);
                    putLe32(cfgUnion, 8, 0);
                    putLe32(cfgUnion, 12, 0);
                    putLe32(cfgUnion, 16, 0);
                    cfgSize = 20;
                }
                break;
            }
            default:
                cfgSize = 0;
                break;
        }
    }

    private static void setBit(byte[] bitmap, int bit) {
        int byteIdx = bit >>> 3;
        if (byteIdx >= 0 && byteIdx < bitmap.length) {
            bitmap[byteIdx] |= (byte) (1 << (bit & 7));
        }
    }

    private static void putLe16(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
    }

    private static void putLe32(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((val >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((val >>> 24) & 0xFF);
    }

    private int readConfigByte(int cfgOff) {
        if (cfgOff == 0) {
            return cfgSelect & 0xFF;
        }
        if (cfgOff == 1) {
            return cfgSubsel & 0xFF;
        }
        if (cfgOff == 2) {
            return cfgSize & 0xFF;
        }
        if (cfgOff >= 8 && cfgOff < 8 + CONFIG_UNION_SIZE) {
            return cfgUnion[cfgOff - 8] & 0xFF;
        }
        return 0;
    }

    private void writeConfigByte(int cfgOff, int val) {
        if (cfgOff == 0) {
            cfgSelect = val & 0xFF;
            rebuildConfigUnion();
        } else if (cfgOff == 1) {
            cfgSubsel = val & 0xFF;
            rebuildConfigUnion();
        }
    }

    private void updateIrq() {
        if (plic != null) {
            plic.setIrqLevel(irqNum, interruptStatus != 0);
        }
    }

    private VirtQueue selectedQueue() {
        if (queueSel >= 0 && queueSel < NUM_QUEUES) {
            return queues[queueSel];
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // MmioDevice register I/O
    // -------------------------------------------------------------------------

    @Override
    public synchronized int read8(long offset) {
        if (offset >= REG_CONFIG_BASE) {
            return readConfigByte((int) (offset - REG_CONFIG_BASE));
        }
        int word = read32(offset & ~3L);
        int shift = (int) ((offset & 3L) * 8L);
        return (word >>> shift) & 0xFF;
    }

    @Override
    public synchronized int read16(long offset) {
        if (offset >= REG_CONFIG_BASE) {
            int base = (int) (offset - REG_CONFIG_BASE);
            return readConfigByte(base) | (readConfigByte(base + 1) << 8);
        }
        int word = read32(offset & ~3L);
        int shift = (int) ((offset & 2L) * 8L);
        return (word >>> shift) & 0xFFFF;
    }

    @Override
    public synchronized int read32(long offset) {
        if (offset >= REG_CONFIG_BASE) {
            int base = (int) (offset - REG_CONFIG_BASE);
            return readConfigByte(base) | (readConfigByte(base + 1) << 8)
                | (readConfigByte(base + 2) << 16)
                | (readConfigByte(base + 3) << 24);
        }
        if (offset == REG_MAGIC_VALUE) {
            return MAGIC_VALUE;
        }
        if (offset == REG_VERSION) {
            return VERSION_MODERN;
        }
        if (offset == REG_DEVICE_ID) {
            return DEVICE_ID_INPUT;
        }
        if (offset == REG_VENDOR_ID) {
            return VENDOR_ID_QEMU;
        }
        if (offset == REG_DEVICE_FEATURES) {
            if (deviceFeaturesSel == 0) {
                return (int) VIRTIO_F_VERSION_1;
            }
            if (deviceFeaturesSel == 1) {
                return (int) (VIRTIO_F_VERSION_1 >>> 32);
            }
            return 0;
        }
        if (offset == REG_QUEUE_NUM_MAX) {
            return selectedQueue() != null ? QUEUE_NUM_MAX : 0;
        }
        if (offset == REG_QUEUE_READY) {
            VirtQueue q = selectedQueue();
            return (q != null && q.ready) ? 1 : 0;
        }
        if (offset == REG_INTERRUPT_STATUS) {
            return interruptStatus;
        }
        if (offset == REG_STATUS) {
            return status;
        }
        if (offset == REG_QUEUE_DESC_LOW) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) q.descAddr : 0;
        }
        if (offset == REG_QUEUE_DESC_HIGH) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) (q.descAddr >>> 32) : 0;
        }
        if (offset == REG_QUEUE_DRIVER_LOW) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) q.availAddr : 0;
        }
        if (offset == REG_QUEUE_DRIVER_HIGH) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) (q.availAddr >>> 32) : 0;
        }
        if (offset == REG_QUEUE_DEVICE_LOW) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) q.usedAddr : 0;
        }
        if (offset == REG_QUEUE_DEVICE_HIGH) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) (q.usedAddr >>> 32) : 0;
        }
        if (offset == REG_CONFIG_GENERATION) {
            return 0;
        }
        return 0;
    }

    @Override
    public synchronized long read64(long offset) {
        long lo = read32(offset) & 0xFFFF_FFFFL;
        long hi = read32(offset + 4L) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    @Override
    public synchronized void write8(long offset, int value) {
        if (offset >= REG_CONFIG_BASE) {
            writeConfigByte((int) (offset - REG_CONFIG_BASE), value);
        }
    }

    @Override
    public synchronized void write16(long offset, int value) {
        if (offset >= REG_CONFIG_BASE) {
            int base = (int) (offset - REG_CONFIG_BASE);
            writeConfigByte(base, value & 0xFF);
            writeConfigByte(base + 1, (value >>> 8) & 0xFF);
        }
    }

    @Override
    public synchronized void write32(long offset, int value) {
        if (offset >= REG_CONFIG_BASE) {
            int base = (int) (offset - REG_CONFIG_BASE);
            writeConfigByte(base, value & 0xFF);
            writeConfigByte(base + 1, (value >>> 8) & 0xFF);
            writeConfigByte(base + 2, (value >>> 16) & 0xFF);
            writeConfigByte(base + 3, (value >>> 24) & 0xFF);
            return;
        }
        if (offset == REG_DEVICE_FEATURES_SEL) {
            deviceFeaturesSel = value;
        } else if (offset == REG_DRIVER_FEATURES) {
            if (driverFeaturesSel == 0) {
                driverFeatures = (driverFeatures & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            } else if (driverFeaturesSel == 1) {
                driverFeatures = (driverFeatures & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            }
        } else if (offset == REG_DRIVER_FEATURES_SEL) {
            driverFeaturesSel = value;
        } else if (offset == REG_QUEUE_SEL) {
            queueSel = value;
        } else if (offset == REG_QUEUE_NUM) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.num = Math.min(value & 0xFFFF, QUEUE_NUM_MAX);
            }
        } else if (offset == REG_QUEUE_READY) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.ready = (value & 1) != 0;
                if (!q.ready) {
                    q.lastAvailIdx = 0;
                    q.lastUsedIdx = 0;
                }
            }
        } else if (offset == REG_QUEUE_NOTIFY) {
            if (value == QUEUE_EVENT) {
                flushPendingEvents();
            } else if (value == QUEUE_STATUS) {
                drainStatusQueue();
            }
        } else if (offset == REG_INTERRUPT_ACK) {
            interruptStatus &= ~value;
            updateIrq();
        } else if (offset == REG_STATUS) {
            if (value == 0) {
                reset();
            } else {
                status = value & 0xFF;
                if ((status & VIRTIO_CONFIG_S_DRIVER_OK) != 0 && !pendingEvents.isEmpty()) {
                    flushPendingEvents();
                }
            }
        } else if (offset == REG_QUEUE_DESC_LOW) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.descAddr = (q.descAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            }
        } else if (offset == REG_QUEUE_DESC_HIGH) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.descAddr = (q.descAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            }
        } else if (offset == REG_QUEUE_DRIVER_LOW) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.availAddr = (q.availAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            }
        } else if (offset == REG_QUEUE_DRIVER_HIGH) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.availAddr = (q.availAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            }
        } else if (offset == REG_QUEUE_DEVICE_LOW) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.usedAddr = (q.usedAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            }
        } else if (offset == REG_QUEUE_DEVICE_HIGH) {
            VirtQueue q = selectedQueue();
            if (q != null) {
                q.usedAddr = (q.usedAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            }
        }
    }

    @Override
    public synchronized void write64(long offset, long value) {
        write32(offset, (int) value);
        write32(offset + 4L, (int) (value >>> 32));
    }

    // -------------------------------------------------------------------------
    // Virtqueue processing (eventq = 0, statusq = 1)
    // -------------------------------------------------------------------------

    private List<Descriptor> readDescriptorChain(VirtQueue q, int headIdx) throws TrapException {
        List<Descriptor> chain = new ArrayList<Descriptor>(2);
        int cur = headIdx;
        int limit = Math.min(q.num, QUEUE_NUM_MAX);
        for (int step = 0; step < limit; step++) {
            if (cur < 0 || cur >= q.num) {
                break;
            }
            long descPtr = q.descAddr + (long) cur * 16L;
            long addr = ram.read64(descPtr);
            int len = ram.read32(descPtr + 8L);
            int flags = ram.read16(descPtr + 12L) & 0xFFFF;
            int next = ram.read16(descPtr + 14L) & 0xFFFF;
            chain.add(new Descriptor(addr, len, flags));
            if ((flags & VRING_DESC_F_NEXT) == 0) {
                break;
            }
            cur = next;
        }
        return chain;
    }

    private void pushUsed(VirtQueue q, int headIdx, int writtenBytes) throws TrapException {
        int usedSlot = q.lastUsedIdx % q.num;
        long usedElemAddr = q.usedAddr + 4L + (long) usedSlot * 8L;
        ram.write32(usedElemAddr, headIdx);
        ram.write32(usedElemAddr + 4L, writtenBytes);
        q.lastUsedIdx = (q.lastUsedIdx + 1) & 0xFFFF;
        ram.write16(q.usedAddr + 2L, q.lastUsedIdx);
    }

    /**
     * Immediately drains pending input events into guest {@code eventq} buffers and asserts this
     * device's PLIC IRQ if any events were delivered.
     *
     * @return {@code true} if at least one event was written into the guest event ring
     */
    public synchronized boolean flushPendingEvents() {
        VirtQueue evq = queues[QUEUE_EVENT];
        if (!isDriverReady() || pendingEvents.isEmpty()) {
            return false;
        }
        boolean deliveredAny = false;
        byte[] raw = new byte[EVENT_STRUCT_SIZE];
        try {
            int availIdx = ram.read16(evq.availAddr + 2L) & 0xFFFF;
            int maxIterations = Math.max(evq.num, 1);
            int delivered = 0;
            while (evq.lastAvailIdx != availIdx && delivered < maxIterations && !pendingEvents.isEmpty()) {
                InputEvent ev = pendingEvents.pollFirst();
                if (ev == null) {
                    break;
                }
                int ringSlot = evq.lastAvailIdx % evq.num;
                int headIdx = ram.read16(evq.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                evq.lastAvailIdx = (evq.lastAvailIdx + 1) & 0xFFFF;

                putLe16(raw, 0, ev.type);
                putLe16(raw, 2, ev.code);
                putLe32(raw, 4, ev.value);

                List<Descriptor> chain = readDescriptorChain(evq, headIdx);
                int written = 0;
                for (int i = 0; i < chain.size() && written < EVENT_STRUCT_SIZE; i++) {
                    Descriptor d = chain.get(i);
                    if ((d.flags & VRING_DESC_F_WRITE) == 0 || d.len <= 0) {
                        continue;
                    }
                    int chunkLen = Math.min(d.len, EVENT_STRUCT_SIZE - written);
                    ram.writeBytes(d.addr, raw, written, chunkLen);
                    written += chunkLen;
                }
                pushUsed(evq, headIdx, written);
                deliveredAny = true;
                delivered++;
            }
        } catch (TrapException ignored) {
            // Malformed guest ring pointers; abort cleanly.
        }
        if (deliveredAny) {
            interruptStatus |= 1;
            updateIrq();
        }
        return deliveredAny;
    }

    private void drainStatusQueue() {
        VirtQueue stq = queues[QUEUE_STATUS];
        if (!stq.ready || stq.num <= 0) {
            return;
        }
        boolean processedAny = false;
        try {
            int availIdx = ram.read16(stq.availAddr + 2L) & 0xFFFF;
            int maxIterations = Math.max(stq.num, 1);
            int processed = 0;
            while (stq.lastAvailIdx != availIdx && processed < maxIterations) {
                int ringSlot = stq.lastAvailIdx % stq.num;
                int headIdx = ram.read16(stq.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                stq.lastAvailIdx = (stq.lastAvailIdx + 1) & 0xFFFF;
                // Acknowledge keyboard LED / status feedback descriptors cleanly.
                pushUsed(stq, headIdx, 0);
                processedAny = true;
                processed++;
            }
        } catch (TrapException ignored) {
            // Malformed guest ring pointers; abort cleanly.
        }
        if (processedAny) {
            interruptStatus |= 1;
            updateIrq();
        }
    }

    // -------------------------------------------------------------------------
    // Reset & NBT persistence
    // -------------------------------------------------------------------------

    @Override
    public synchronized void reset() {
        status = 0;
        deviceFeaturesSel = 0;
        driverFeatures = 0L;
        driverFeaturesSel = 0;
        queueSel = 0;
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].reset();
        }
        pendingEvents.clear();
        Arrays.fill(pressedKeys, false);
        pressedKeyCount = 0;
        pressedButtonsMask = 0;
        interruptStatus = 0;
        cfgSelect = VIRTIO_INPUT_CFG_UNSET;
        cfgSubsel = 0;
        cfgSize = 0;
        Arrays.fill(cfgUnion, (byte) 0);
        updateIrq();
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        nbt.setInteger(NBT_STATUS, status);
        nbt.setInteger(NBT_DEV_FEAT_SEL, deviceFeaturesSel);
        nbt.setLong(NBT_DRV_FEAT, driverFeatures);
        nbt.setInteger(NBT_DRV_FEAT_SEL, driverFeaturesSel);
        nbt.setInteger(NBT_QUEUE_SEL, queueSel);
        nbt.setInteger(NBT_IRQ_STATUS, interruptStatus);
        nbt.setInteger(NBT_CFG_SELECT, cfgSelect);
        nbt.setInteger(NBT_CFG_SUBSEL, cfgSubsel);
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].save(nbt, i);
        }
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        status = nbt.getInteger(NBT_STATUS) & 0xFF;
        deviceFeaturesSel = nbt.getInteger(NBT_DEV_FEAT_SEL);
        driverFeatures = nbt.getLong(NBT_DRV_FEAT);
        driverFeaturesSel = nbt.getInteger(NBT_DRV_FEAT_SEL);
        queueSel = nbt.getInteger(NBT_QUEUE_SEL);
        interruptStatus = nbt.getInteger(NBT_IRQ_STATUS);
        cfgSelect = nbt.getInteger(NBT_CFG_SELECT) & 0xFF;
        cfgSubsel = nbt.getInteger(NBT_CFG_SUBSEL) & 0xFF;
        rebuildConfigUnion();
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].load(nbt, i);
        }
        pendingEvents.clear();
        Arrays.fill(pressedKeys, false);
        pressedKeyCount = 0;
        pressedButtonsMask = 0;
        updateIrq();
    }
}
