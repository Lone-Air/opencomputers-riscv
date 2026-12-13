package com.ocriscv.display;

import java.util.Arrays;

import com.ocriscv.OcRiscVConfig;

/**
 * Pure-Java, headless-testable VM Input Capture state machine for {@code GuiScreenT4}.
 *
 * <p>
 * Contains ZERO {@code org.lwjgl.*} or {@code net.minecraft.client.*} imports so it is 100%
 * dedicated-server safe and directly unit-testable without a display or GL context. Integer key
 * constants match LWJGL 2 ({@code org.lwjgl.input.Keyboard}) scancodes.
 */
public final class VmInputCaptureController {

    // LWJGL 2 keyboard scancodes (zero org.lwjgl.* imports)
    public static final int KEY_ESCAPE = 1;
    public static final int KEY_LCONTROL = 29;
    public static final int KEY_G = 34;
    public static final int KEY_LSHIFT = 42;
    public static final int KEY_V = 47;
    public static final int KEY_RSHIFT = 54;
    public static final int KEY_LMENU = 56;
    public static final int KEY_SCROLL = 70;
    public static final int KEY_RCONTROL = 157;
    public static final int KEY_RMENU = 184;
    public static final int KEY_INSERT = 210;
    public static final int KEY_DELETE = 211;
    public static final int KEY_LMETA = 219;
    public static final int KEY_RMETA = 220;

    /** Supported mouse buttons ({@code 0=Left, 1=Right, 2=Middle, 3=Side/Back, 4=Extra/Forward}). */
    public static final int MAX_MOUSE_BUTTONS = 5;
    public static final int ALL_MOUSE_BUTTONS_MASK = (1 << MAX_MOUSE_BUTTONS) - 1;

    /** Duration (ms) after entering grab during which abnormal OS warp-to-center spikes are dropped. */
    public static final long WARP_SPIKE_GUARD_WINDOW_MS = 100L;
    /** Minimum delta magnitude (in display pixels) treated as a post-grab OS warp spike. */
    public static final int MIN_WARP_SPIKE_THRESHOLD = 64;

    /** Supported release hotkey presets mapped from {@link OcRiscVConfig#vmInputReleaseKey}. */
    public enum ReleaseMode {
        BOTH,
        RCTRL,
        CTRL_ALT,
        RALT,
        SCROLL
    }

    /** High-level routing action returned by {@link #onKeyEvent}. */
    public enum Action {
        PASS_TO_GUEST,
        RELEASE_CAPTURE,
        ENTER_CAPTURE,
        SUPPRESS,
        CLOSE_GUI,
        HOST_PASTE
    }

    private ReleaseMode releaseMode;
    private boolean captured;
    private double grabX;
    private double grabY;
    private final boolean[] heldKeys = new boolean[256];
    private int heldButtonsMask;
    private final boolean[] suppressedKeyUps = new boolean[256];
    private int suppressedMouseUpsMask;
    private int grabIgnoreEvents;
    private long warpGuardUntilMs;
    private boolean chordDirty;
    private boolean hasObservedVmActive;
    private boolean lastKnownVmActive;

    public VmInputCaptureController() {
        this(OcRiscVConfig.vmInputReleaseKey);
    }

    public VmInputCaptureController(String releaseKeyConfig) {
        this.releaseMode = parseReleaseMode(releaseKeyConfig);
    }

    public VmInputCaptureController(ReleaseMode releaseMode) {
        this.releaseMode = (releaseMode != null) ? releaseMode : ReleaseMode.BOTH;
    }

    public static ReleaseMode parseReleaseMode(String raw) {
        String norm = OcRiscVConfig.normalizeVmInputReleaseKey(raw);
        if (OcRiscVConfig.VM_INPUT_RELEASE_RCTRL.equals(norm)) {
            return ReleaseMode.RCTRL;
        }
        if (OcRiscVConfig.VM_INPUT_RELEASE_CTRL_ALT.equals(norm)) {
            return ReleaseMode.CTRL_ALT;
        }
        if (OcRiscVConfig.VM_INPUT_RELEASE_RALT.equals(norm)) {
            return ReleaseMode.RALT;
        }
        if (OcRiscVConfig.VM_INPUT_RELEASE_SCROLL.equals(norm)) {
            return ReleaseMode.SCROLL;
        }
        return ReleaseMode.BOTH;
    }

    public static String getReleaseHintLangKey(ReleaseMode mode) {
        ReleaseMode m = (mode != null) ? mode : ReleaseMode.BOTH;
        switch (m) {
            case RCTRL:
                return "gui.ocriscv.screen_t4.release_key.rctrl";
            case CTRL_ALT:
                return "gui.ocriscv.screen_t4.release_key.ctrl_alt";
            case RALT:
                return "gui.ocriscv.screen_t4.release_key.ralt";
            case SCROLL:
                return "gui.ocriscv.screen_t4.release_key.scroll";
            case BOTH:
            default:
                return "gui.ocriscv.screen_t4.release_key.both";
        }
    }

    public static String getReleaseHintFallback(ReleaseMode mode) {
        ReleaseMode m = (mode != null) ? mode : ReleaseMode.BOTH;
        switch (m) {
            case RCTRL:
                return "Right Ctrl";
            case CTRL_ALT:
                return "Ctrl+Alt";
            case RALT:
                return "Right Alt";
            case SCROLL:
                return "Scroll Lock";
            case BOTH:
            default:
                return "Right Ctrl / Ctrl+Alt";
        }
    }

    public ReleaseMode getReleaseMode() {
        return releaseMode;
    }

    public void setReleaseMode(ReleaseMode mode) {
        this.releaseMode = (mode != null) ? mode : ReleaseMode.BOTH;
    }

    public void setReleaseModeFromConfig(String raw) {
        this.releaseMode = parseReleaseMode(raw);
    }

    public boolean isCaptured() {
        return captured;
    }

    public double getGrabX() {
        return grabX;
    }

    public double getGrabY() {
        return grabY;
    }

    public int getGrabPixelX(int fbW) {
        int maxX = Math.max(0, fbW - 1);
        return clampInt((int) Math.floor(grabX), 0, maxX);
    }

    public int getGrabPixelY(int fbH) {
        int maxY = Math.max(0, fbH - 1);
        return clampInt((int) Math.floor(grabY), 0, maxY);
    }

    public int getHeldButtonsMask() {
        return heldButtonsMask;
    }

    public int getPrimaryHeldButton() {
        for (int btn = 0; btn < MAX_MOUSE_BUTTONS; btn++) {
            if ((heldButtonsMask & (1 << btn)) != 0) {
                return btn;
            }
        }
        return -1;
    }

    public boolean isKeyHeld(int lwjglKey) {
        return lwjglKey > 0 && lwjglKey < heldKeys.length && heldKeys[lwjglKey];
    }

    public boolean isSuppressedKeyUp(int lwjglKey) {
        return lwjglKey > 0 && lwjglKey < suppressedKeyUps.length && suppressedKeyUps[lwjglKey];
    }

    public int getGrabIgnoreEvents() {
        return grabIgnoreEvents;
    }

    public void setGrabIgnoreEvents(int count) {
        this.grabIgnoreEvents = Math.max(0, count);
    }

    public boolean isChordDirty() {
        return chordDirty;
    }

    public void clearSuppressedKeyUps() {
        Arrays.fill(suppressedKeyUps, false);
        suppressedMouseUpsMask = 0;
    }

    /** Marks a mouse button ({@code 0..4}) whose next button-up event should be swallowed (e.g. capture focus click). */
    public void markSuppressedMouseUp(int button) {
        if (isMouseButtonSupported(button)) {
            suppressedMouseUpsMask |= (1 << button);
        }
    }

    /**
     * Checks and consumes a suppressed mouse button-up flag. A fresh press clears any stale
     * suppression flag and is NOT swallowed.
     */
    public boolean consumeSuppressedMouseUp(int button, boolean pressed) {
        if (!isMouseButtonSupported(button)) {
            return false;
        }
        int bit = 1 << button;
        if ((suppressedMouseUpsMask & bit) == 0) {
            return false;
        }
        suppressedMouseUpsMask &= ~bit;
        return !pressed;
    }

    public static boolean isMouseButtonSupported(int button) {
        return button >= 0 && button < MAX_MOUSE_BUTTONS;
    }

    /**
     * Returns {@code true} iff Middle Click should trigger host clipboard paste (strictly disabled
     * while captured so Middle Click passes through 100% to the VM!).
     */
    public boolean shouldMiddleClickPaste(int mouseButton, boolean altDown) {
        return !captured && mouseButton == 2 && !altDown;
    }

    public void onMouseButton(int button, boolean pressed) {
        if (!isMouseButtonSupported(button)) {
            return;
        }
        if (pressed) {
            heldButtonsMask |= (1 << button);
        } else {
            heldButtonsMask &= ~(1 << button);
        }
    }

    /**
     * Enters VM input capture, seeding the sub-pixel framebuffer cursor at {@code (seedX, seedY)}
     * and arming the initial post-grab warp-spike discard guard.
     */
    public void enterCapture(double seedX, double seedY, int fbW, int fbH) {
        enterCapture(seedX, seedY, fbW, fbH, System.currentTimeMillis());
    }

    public void enterCapture(double seedX, double seedY, int fbW, int fbH, long nowMs) {
        this.captured = true;
        this.grabX = clampDouble(seedX, 0.0D, Math.max(0, fbW - 1));
        this.grabY = clampDouble(seedY, 0.0D, Math.max(0, fbH - 1));
        this.grabIgnoreEvents = 1;
        this.warpGuardUntilMs = nowMs + WARP_SPIKE_GUARD_WINDOW_MS;
        this.chordDirty = false;
    }

    /**
     * Releases VM input capture cleanly, clearing locally tracked held keys and mouse buttons
     * while preserving {@link #suppressedKeyUps} so release-hotkey key-up events remain swallowed.
     */
    public void releaseCapture() {
        this.captured = false;
        this.grabIgnoreEvents = 0;
        this.warpGuardUntilMs = 0L;
        this.chordDirty = false;
        Arrays.fill(this.heldKeys, false);
        this.heldButtonsMask = 0;
        this.suppressedMouseUpsMask = 0;
    }

    /**
     * Seeds the observed VM active status on GUI open so initial state never triggers a spurious
     * disconnect release.
     */
    public void seedVmActiveState(boolean vmActive) {
        this.hasObservedVmActive = true;
        this.lastKnownVmActive = vmActive;
    }

    /**
     * Checks whether the host display lost focus while captured. Auto-releases capture and returns
     * {@code true} if focus was lost while captured.
     */
    public boolean checkDisplayActive(boolean displayActive) {
        if (this.captured && !displayActive) {
            releaseCapture();
            return true;
        }
        return false;
    }

    /**
     * Observes the synced {@code vmActive} flag from {@link TileEntityScreenT4}. Auto-releases
     * capture on a {@code true -> false} transition (VM power-off / GPU detached / disconnect) and
     * returns {@code true} iff capture was released by this transition.
     */
    public boolean checkVmActiveState(boolean vmActive) {
        boolean fellOff = this.hasObservedVmActive && this.lastKnownVmActive && !vmActive;
        this.hasObservedVmActive = true;
        this.lastKnownVmActive = vmActive;
        if (fellOff && this.captured) {
            releaseCapture();
            return true;
        }
        return false;
    }

    /**
     * Checks whether the OS/window manager externally broke the mouse grab while captured.
     * Auto-releases capture and returns {@code true} if desynced.
     */
    public boolean checkExternalGrabState(boolean mouseGrabbed, boolean fmlNoGrab) {
        if (this.captured && !fmlNoGrab && !mouseGrabbed) {
            releaseCapture();
            return true;
        }
        return false;
    }

    /**
     * Simplified keyboard event handler suitable for headless tests (assumes keyboard attached,
     * non-macOS, no OC paste keybind, no Shift/Meta modifiers).
     */
    public Action onKeyEvent(int key, boolean pressed, boolean repeat, boolean ctrlDown, boolean altDown,
        boolean lCtrlDown, boolean lAltDown) {
        return onKeyEvent(
            key,
            pressed,
            repeat,
            ctrlDown,
            false,
            altDown,
            false,
            lCtrlDown,
            lAltDown,
            false,
            true,
            false,
            0);
    }

    /**
     * Processes a single keyboard press/release event and returns the exact routing {@link Action}.
     */
    public Action onKeyEvent(int key, boolean pressed, boolean repeat, boolean ctrlDown, boolean shiftDown,
        boolean altDown, boolean metaDown, boolean lCtrlDown, boolean lAltDown, boolean rCtrlDown, boolean hasKeyboard,
        boolean isMac, int ocPasteKeyCode) {
        // 1. Always swallow key-ups (and key-repeats) for suppressed release / paste / capture keys.
        if (key > 0 && key < suppressedKeyUps.length && suppressedKeyUps[key]) {
            if (!pressed) {
                suppressedKeyUps[key] = false;
                updateChordDirtyOnRelease(key, lCtrlDown, lAltDown);
                return Action.SUPPRESS;
            }
            if (repeat) {
                return Action.SUPPRESS;
            }
            // Fresh non-repeat press of the same key clears any stale suppression flag.
            suppressedKeyUps[key] = false;
        }

        // 2. Captured mode: ONLY the configured release hotkey exits capture; ALL other keys go to VM!
        if (captured) {
            if (pressed && !repeat && matchesSingleReleaseKey(key)) {
                markSuppressedKeyUp(key);
                releaseCapture();
                return Action.RELEASE_CAPTURE;
            }
            if (supportsCtrlAltChord()) {
                if (pressed && !repeat && !chordDirty && isCtrlAltChordCompletion(key, lCtrlDown, lAltDown)) {
                    markSuppressedKeyUp(KEY_LCONTROL);
                    markSuppressedKeyUp(KEY_LMENU);
                    releaseCapture();
                    return Action.RELEASE_CAPTURE;
                }
                if (pressed && key != KEY_LCONTROL && key != KEY_LMENU && (lCtrlDown || lAltDown)) {
                    chordDirty = true;
                } else if (!pressed) {
                    updateChordDirtyOnRelease(key, lCtrlDown, lAltDown);
                }
            }
            recordHeldKey(key, pressed, hasKeyboard);
            return Action.PASS_TO_GUEST;
        }

        // 3. Uncaptured mode: ESC closes GUI, Right Ctrl + G enters capture, paste shortcuts paste host clipboard.
        if (key == KEY_ESCAPE && pressed) {
            return Action.CLOSE_GUI;
        }

        if (pressed && !repeat && key == KEY_G && rCtrlDown) {
            markSuppressedKeyUp(KEY_G);
            return Action.ENTER_CAPTURE;
        }

        if (pressed && key > 0
            && isHostPasteShortcut(key, ctrlDown, shiftDown, altDown, metaDown, isMac, ocPasteKeyCode)) {
            markSuppressedKeyUp(key);
            return repeat ? Action.SUPPRESS : Action.HOST_PASTE;
        }

        recordHeldKey(key, pressed, hasKeyboard);
        return Action.PASS_TO_GUEST;
    }

    public static boolean isHostPasteShortcut(int key, boolean ctrl, boolean shift, boolean alt, boolean meta,
        boolean isMac, int ocPasteKeyCode) {
        if (ctrl && shift && !alt && key == KEY_V) {
            return true;
        }
        if (shift && !ctrl && !alt && key == KEY_INSERT) {
            return true;
        }
        if (isMac && meta && !ctrl && !alt && key == KEY_V) {
            return true;
        }
        return ocPasteKeyCode > 0 && key == ocPasteKeyCode;
    }

    private boolean matchesSingleReleaseKey(int key) {
        switch (releaseMode) {
            case BOTH:
            case RCTRL:
                return key == KEY_RCONTROL;
            case RALT:
                return key == KEY_RMENU;
            case SCROLL:
                return key == KEY_SCROLL;
            case CTRL_ALT:
            default:
                return false;
        }
    }

    private boolean supportsCtrlAltChord() {
        return releaseMode == ReleaseMode.BOTH || releaseMode == ReleaseMode.CTRL_ALT;
    }

    private static boolean isCtrlAltChordCompletion(int key, boolean lCtrlDown, boolean lAltDown) {
        if (key == KEY_LMENU && lCtrlDown) {
            return true;
        }
        return key == KEY_LCONTROL && lAltDown;
    }

    private void updateChordDirtyOnRelease(int key, boolean lCtrlDown, boolean lAltDown) {
        boolean ctrlStillDown = lCtrlDown && key != KEY_LCONTROL;
        boolean altStillDown = lAltDown && key != KEY_LMENU;
        if (!ctrlStillDown && !altStillDown) {
            chordDirty = false;
        }
    }

    private void markSuppressedKeyUp(int key) {
        if (key > 0 && key < suppressedKeyUps.length) {
            suppressedKeyUps[key] = true;
        }
    }

    private void recordHeldKey(int key, boolean pressed, boolean hasKeyboard) {
        if (key <= 0 || key >= heldKeys.length) {
            return;
        }
        if (pressed) {
            if (hasKeyboard) {
                heldKeys[key] = true;
            }
        } else {
            heldKeys[key] = false;
        }
    }

    /**
     * Applies a raw grabbed LWJGL mouse delta {@code (dx, dy)} (where {@code dy} is Y-up) to the
     * sub-pixel framebuffer cursor, discarding initial post-grab warp spikes and clamping cleanly
     * to {@code [0, fbW-1] x [0, fbH-1]}.
     *
     * @return {@code true} iff the integer framebuffer pixel coordinates changed
     */
    public boolean applyGrabDelta(int dx, int dy, int fbW, int fbH, double viewDisplayW, double viewDisplayH,
        double sensitivity) {
        return applyGrabDelta(dx, dy, fbW, fbH, viewDisplayW, viewDisplayH, sensitivity, System.currentTimeMillis());
    }

    public boolean applyGrabDelta(int dx, int dy, int fbW, int fbH, double viewDisplayW, double viewDisplayH,
        double sensitivity, long nowMs) {
        if (!captured || (dx == 0 && dy == 0)) {
            return false;
        }
        if (grabIgnoreEvents > 0) {
            grabIgnoreEvents--;
            return false;
        }
        int effFbW = Math.max(1, fbW);
        int effFbH = Math.max(1, fbH);
        double effViewW = Math.max(1.0D, viewDisplayW);
        double effViewH = Math.max(1.0D, viewDisplayH);

        if (nowMs <= warpGuardUntilMs) {
            int spikeThreshold = Math.max(MIN_WARP_SPIKE_THRESHOLD, (int) (Math.min(effViewW, effViewH) / 4.0D));
            if (Math.abs(dx) > spikeThreshold || Math.abs(dy) > spikeThreshold) {
                return false;
            }
        }

        double sens = OcRiscVConfig.clampVmInputMouseSensitivity(sensitivity);
        double scaleX = ((double) effFbW / effViewW) * sens;
        double scaleY = ((double) effFbH / effViewH) * sens;

        int oldPx = getGrabPixelX(effFbW);
        int oldPy = getGrabPixelY(effFbH);

        // LWJGL Mouse DY is Y-up; framebuffer Y is Y-down -> negate dy!
        grabX = clampDouble(grabX + (dx * scaleX), 0.0D, effFbW - 1.0D);
        grabY = clampDouble(grabY - (dy * scaleY), 0.0D, effFbH - 1.0D);

        return getGrabPixelX(effFbW) != oldPx || getGrabPixelY(effFbH) != oldPy;
    }

    /**
     * Maps the current grabbed framebuffer cursor {@code (grabX, grabY)} back to LWJGL display
     * pixel coordinates {@code {dispX, dispY}} (with Y-up origin at bottom-left) for seamless
     * host cursor restoration on ungrab.
     */
    public int[] computeRestoreDisplayPos(int viewX, int viewY, int viewW, int viewH, int guiW, int guiH, int displayW,
        int displayH, int fbW, int fbH) {
        return computeRestoreDisplayPos(
            this.grabX,
            this.grabY,
            viewX,
            viewY,
            viewW,
            viewH,
            guiW,
            guiH,
            displayW,
            displayH,
            fbW,
            fbH);
    }

    public static int[] computeRestoreDisplayPos(double grabFbX, double grabFbY, int viewX, int viewY, int viewW,
        int viewH, int guiW, int guiH, int displayW, int displayH, int fbW, int fbH) {
        int effFbW = Math.max(1, fbW);
        int effFbH = Math.max(1, fbH);
        int effGuiW = Math.max(1, guiW);
        int effGuiH = Math.max(1, guiH);
        int effDispW = Math.max(1, displayW);
        int effDispH = Math.max(1, displayH);

        double clampedFbX = clampDouble(grabFbX, 0.0D, effFbW - 1.0D);
        double clampedFbY = clampDouble(grabFbY, 0.0D, effFbH - 1.0D);
        double guiX = viewX + ((clampedFbX + 0.5D) / (double) effFbW) * Math.max(1, viewW);
        double guiY = viewY + ((clampedFbY + 0.5D) / (double) effFbH) * Math.max(1, viewH);

        int dispX = clampInt((int) Math.round((guiX * effDispW) / (double) effGuiW), 0, effDispW - 1);
        int dispYFromTop = (int) Math.round((guiY * effDispH) / (double) effGuiH);
        int dispY = clampInt(effDispH - 1 - dispYFromTop, 0, effDispH - 1);
        return new int[] { dispX, dispY };
    }

    /**
     * Maps the current grabbed framebuffer cursor {@code (grabX, grabY)} to Minecraft GUI
     * coordinates {@code {guiX, guiY}} for drawing the Text-Mode software reticle.
     */
    public int[] computeGuiCursorPos(int viewX, int viewY, int viewW, int viewH, int fbW, int fbH) {
        int effFbW = Math.max(1, fbW);
        int effFbH = Math.max(1, fbH);
        int effViewW = Math.max(1, viewW);
        int effViewH = Math.max(1, viewH);
        double clampedFbX = clampDouble(grabX, 0.0D, effFbW - 1.0D);
        double clampedFbY = clampDouble(grabY, 0.0D, effFbH - 1.0D);
        int gx = clampInt(
            viewX + (int) Math.floor(((clampedFbX + 0.5D) / (double) effFbW) * effViewW),
            viewX,
            viewX + effViewW - 1);
        int gy = clampInt(
            viewY + (int) Math.floor(((clampedFbY + 0.5D) / (double) effFbH) * effViewH),
            viewY,
            viewY + effViewH - 1);
        return new int[] { gx, gy };
    }

    private static int clampInt(int v, int min, int max) {
        if (v < min) {
            return min;
        }
        return Math.min(v, max);
    }

    private static double clampDouble(double v, double min, double max) {
        if (Double.isNaN(v) || v < min) {
            return min;
        }
        return Math.min(v, max);
    }
}
