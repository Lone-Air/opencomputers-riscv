package com.ocriscv.display.client;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.resources.I18n;
import net.minecraft.client.settings.KeyBinding;

import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.display.PacketScreenT4Clipboard;
import com.ocriscv.display.PacketScreenT4Control;
import com.ocriscv.display.PacketScreenT4Input;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4DirectSwapchain;
import com.ocriscv.display.ScreenT4Packets;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.display.VmInputCaptureController;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Interactive full-screen GUI for {@link TileEntityScreenT4} with modern VM Input Capture /
 * Passthrough (VMware/VirtualBox/QEMU style).
 *
 * <p>
 * Displays the live 24-bit TrueColor framebuffer centered with exact preserved aspect ratio,
 * exposes compact toolbar controls for {@code Paste}, {@code Mode} ({@code Auto / Text / Pixel}),
 * {@code Resolution}, {@code Capture}, {@code C+A+D} ({@code Ctrl+Alt+Del}), texture filtering,
 * and {@code Close}. In Captured Mode, grabs the LWJGL pointer with 1:1 sub-pixel scaling and
 * passes 100% of keyboard keys (including {@code ESC}, {@code Ctrl+Shift+ESC}, {@code F1-F12},
 * {@code Tab}, {@code Super/Win}, paste combos) and all 5 mouse buttons directly to the VM while
 * suppressing {@code Minecraft.func_152348_aa()} leaks and guaranteeing 8-point anti-trap release.
 */
@SideOnly(Side.CLIENT)
public class GuiScreenT4 extends GuiScreen {

    private static final int BTN_CAPTURE = 1;
    private static final int BTN_FILTER = 2;
    private static final int BTN_CLOSE = 3;
    private static final int BTN_DISPLAY_MODE = 4;
    private static final int BTN_RESOLUTION = 5;
    private static final int BTN_PASTE = 6;
    private static final int BTN_CAD = 7;

    private static final int TOP_BAR_H = 18;
    private static final int MARGIN = 8;
    private static final long PASTE_COOLDOWN_MS = 150L;
    private static final long TOAST_DURATION_MS = 3000L;
    private static final long TOAST_FADE_MS = 600L;
    private static final int MAX_CLIPBOARD_UTF8_BYTES = PacketScreenT4Clipboard.MAX_CLIPBOARD_UTF8_BYTES;
    private static final int MAX_CLIPBOARD_CHUNK_BYTES = PacketScreenT4Clipboard.MAX_CHUNK_UTF8_BYTES;

    private static final boolean FML_NO_GRAB = Boolean.getBoolean("fml.noGrab");

    private static boolean ocClipboardKeyResolved;
    private static KeyBinding ocClipboardKeyBinding;

    private TileEntityScreenT4 screen;
    private final AngelicaRenderCompat.SavedRenderState savedState = new AngelicaRenderCompat.SavedRenderState();
    private final VmInputCaptureController captureController = new VmInputCaptureController(
        OcRiscVConfig.vmInputReleaseKey);
    private ScreenT4ClientTexture clientTexture;

    private int viewX;
    private int viewY;
    private int viewW;
    private int viewH;

    private int lastSentPx = -1;
    private int lastSentPy = -1;
    private int heldButtonsMask;
    private final boolean[] heldKeys = new boolean[256];
    private long showKeyboardMissingUntilMs;
    private long showClipboardTooLargeUntilMs;
    private long lastPasteMs;
    private String toastMessage;
    private long toastUntilMs;

    private GuiButton btnPaste;
    private GuiButton btnDisplayMode;
    private GuiButton btnResolution;
    private GuiButton btnCapture;
    private GuiButton btnCad;
    private GuiButton btnFilter;
    private GuiButton btnClose;

    public GuiScreenT4(TileEntityScreenT4 screen) {
        this.screen = (screen != null) ? screen.getOrigin() : null;
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    public boolean isInputCaptured() {
        return captureController.isCaptured();
    }

    /**
     * Force-releases any active VM input grab cleanly (invoked on world unload, disconnect, or
     * client cleanup ticks so the host mouse can never remain trapped).
     */
    public void forceReleaseCapture() {
        TileEntityScreenT4 orig = resolveOrigin();
        int prevButtons = captureController.getHeldButtonsMask() | heldButtonsMask;
        if (captureController.isCaptured()) {
            releaseCapture(orig, null, prevButtons);
        } else {
            ensureMouseNotStuckGrabbed();
        }
    }

    private TileEntityScreenT4 resolveOrigin() {
        if (this.screen == null) {
            return null;
        }
        TileEntityScreenT4 orig = this.screen.getOrigin();
        if (orig != null && !orig.isUnloadedOrInvalid() && orig != this.screen) {
            this.screen = orig;
            ScreenT4ClientHandler.setActiveGuiOrigin(orig);
            this.clientTexture = ScreenT4ClientHandler.getOrCreateTexture(orig);
            ScreenT4ClientHandler.sendStreamAckForOrigin(orig, true, true);
        }
        return this.screen;
    }

    @Override
    public void initGui() {
        super.initGui();
        // Anti-Trap #7: window resize / initGui re-entry releases capture cleanly so viewport bounds never desync.
        if (captureController.isCaptured()) {
            recomputeViewport();
            releaseCapture(resolveOrigin(), null, captureController.getHeldButtonsMask() | heldButtonsMask);
        } else {
            ensureMouseNotStuckGrabbed();
        }
        captureController.setReleaseModeFromConfig(OcRiscVConfig.vmInputReleaseKey);
        captureController.clearSuppressedKeyUps();

        Keyboard.enableRepeatEvents(true);
        TileEntityScreenT4 orig = resolveOrigin();
        if (orig == null) {
            return;
        }
        captureController.seedVmActiveState(orig.isClientVmActive());
        clientTexture = ScreenT4ClientHandler.getOrCreateTexture(orig);
        recomputeViewport();

        this.buttonList.clear();
        int closeW = 34;
        int filterW = 60;
        int cadW = 34;
        int captureW = 48;
        int resW = 64;
        int modeW = 58;
        int pasteW = 34;
        int gap = 2;
        int x = this.width - 4;

        x -= closeW;
        btnClose = new CompactButton(BTN_CLOSE, x, 2, closeW, 14, tr("gui.ocriscv.screen_t4.close", "Close"));
        x -= (gap + filterW);
        btnFilter = new CompactButton(BTN_FILTER, x, 2, filterW, 14, filterLabel());
        x -= (gap + cadW);
        btnCad = new CompactButton(BTN_CAD, x, 2, cadW, 14, tr("gui.ocriscv.screen_t4.cad", "C+A+D"));
        btnCad.enabled = orig.hasKeyboard();
        x -= (gap + captureW);
        btnCapture = new CompactButton(BTN_CAPTURE, x, 2, captureW, 14, captureButtonLabel());
        x -= (gap + resW);
        btnResolution = new CompactButton(BTN_RESOLUTION, x, 2, resW, 14, resolutionLabel());
        x -= (gap + modeW);
        btnDisplayMode = new CompactButton(BTN_DISPLAY_MODE, x, 2, modeW, 14, displayModeLabel());
        x -= (gap + pasteW);
        btnPaste = new CompactButton(BTN_PASTE, x, 2, pasteW, 14, tr("gui.ocriscv.screen_t4.paste", "Paste"));

        this.buttonList.add(btnPaste);
        this.buttonList.add(btnDisplayMode);
        this.buttonList.add(btnResolution);
        this.buttonList.add(btnCapture);
        this.buttonList.add(btnCad);
        this.buttonList.add(btnFilter);
        this.buttonList.add(btnClose);

        ScreenT4ClientHandler.setActiveGuiOrigin(orig);
        ScreenT4Packets.getChannel()
            .sendToServer(PacketScreenT4Input.guiState(orig.xCoord, orig.yCoord, orig.zCoord, true));
        ScreenT4ClientHandler.sendStreamAckForOrigin(orig, true, !orig.hasClientReceivedTile());
    }

    private void showToast(String message) {
        if (message == null || message.isEmpty()) {
            return;
        }
        this.toastMessage = message;
        this.toastUntilMs = System.currentTimeMillis() + TOAST_DURATION_MS;
    }

    private void ensureMouseNotStuckGrabbed() {
        try {
            if (Mouse.isCreated() && Mouse.isGrabbed() && (this.mc == null || !this.mc.inGameHasFocus)) {
                Mouse.setGrabbed(false);
            }
        } catch (Throwable ignored) {
            // Headless or already-destroyed display safety.
        }
    }

    private void enterCapture(TileEntityScreenT4 orig, double seedFbX, double seedFbY) {
        if (orig == null) {
            return;
        }
        recomputeViewport();
        ScreenT4Buffer buf = orig.getBuffer();
        int fbW = (buf != null) ? Math.max(1, buf.getWidth()) : 1;
        int fbH = (buf != null) ? Math.max(1, buf.getHeight()) : 1;
        captureController.setReleaseModeFromConfig(OcRiscVConfig.vmInputReleaseKey);
        captureController.enterCapture(seedFbX, seedFbY, fbW, fbH, System.currentTimeMillis());

        if (!FML_NO_GRAB && Mouse.isCreated()) {
            Mouse.setGrabbed(true);
            // Discard initial post-grab OS warp-to-center events queued by Mouse.setGrabbed(true).
            while (Mouse.next()) {
                // intentionally discard
            }
            Mouse.getDX();
            Mouse.getDY();
        }

        if (btnCapture != null) {
            btnCapture.displayString = captureButtonLabel();
        }
        sendGrabbedPointerMove(orig, fbW, fbH, true);
        showToast(
            trFormat(
                "gui.ocriscv.screen_t4.toast_captured",
                "Input captured - press %s to release",
                releaseHintLabel()));
    }

    private void releaseCapture(TileEntityScreenT4 orig, String toastText, int priorButtonsMask) {
        ScreenT4Buffer buf = (orig != null) ? orig.getBuffer() : null;
        int fbW = (buf != null) ? Math.max(1, buf.getWidth()) : 1;
        int fbH = (buf != null) ? Math.max(1, buf.getHeight()) : 1;
        int rx = captureController.getGrabPixelX(fbW);
        int ry = captureController.getGrabPixelY(fbH);

        int[] restorePos = null;
        if (this.mc != null && this.mc.displayWidth > 0 && this.mc.displayHeight > 0 && this.width > 0
            && this.height > 0) {
            restorePos = captureController.computeRestoreDisplayPos(
                this.viewX,
                this.viewY,
                this.viewW,
                this.viewH,
                this.width,
                this.height,
                this.mc.displayWidth,
                this.mc.displayHeight,
                fbW,
                fbH);
        }

        captureController.releaseCapture();

        try {
            if (Mouse.isCreated()) {
                if (Mouse.isGrabbed()) {
                    // Restore before AND after setGrabbed(false) to handle both native LWJGL 2
                    // grab_x/y restoration and LWJGL3ify/GLFW cursor ungrab behavior.
                    if (restorePos != null) {
                        Mouse.setCursorPosition(restorePos[0], restorePos[1]);
                    }
                    Mouse.setGrabbed(false);
                    if (restorePos != null) {
                        Mouse.setCursorPosition(restorePos[0], restorePos[1]);
                    }
                }
                while (Mouse.next()) {
                    // discard ungrab warp artifacts
                }
                Mouse.getDX();
                Mouse.getDY();
            }
        } catch (Throwable ignored) {
            // Headless or already-destroyed display safety.
        }

        int combinedButtons = (priorButtonsMask | heldButtonsMask) & VmInputCaptureController.ALL_MOUSE_BUTTONS_MASK;
        heldButtonsMask = 0;
        Arrays.fill(heldKeys, false);

        if (orig != null) {
            if (combinedButtons != 0) {
                int upX = Math.max(0, Math.min(fbW - 1, rx));
                int upY = Math.max(0, Math.min(fbH - 1, ry));
                for (int btn = 0; btn < VmInputCaptureController.MAX_MOUSE_BUTTONS; btn++) {
                    if ((combinedButtons & (1 << btn)) != 0) {
                        ScreenT4Packets.getChannel()
                            .sendToServer(
                                PacketScreenT4Input
                                    .mouseButton(orig.xCoord, orig.yCoord, orig.zCoord, false, upX, upY, btn, 0));
                    }
                }
            }
            ScreenT4Packets.getChannel()
                .sendToServer(PacketScreenT4Input.releaseAll(orig.xCoord, orig.yCoord, orig.zCoord));
        }

        if (btnCapture != null) {
            btnCapture.displayString = captureButtonLabel();
        }
        if (toastText != null) {
            showToast(toastText);
        }
    }

    /**
     * Checks Anti-Trap #2 ({@code !Display.isActive()}), Anti-Trap #5 ({@code vmActive true -> false}),
     * and Anti-Trap #8 (external WM grab break). Returns {@code true} if capture was just released.
     */
    private boolean checkAntiTrapConditions(TileEntityScreenT4 orig) {
        int prevButtons = captureController.getHeldButtonsMask() | heldButtonsMask;
        boolean displayActive = true;
        try {
            if (Display.isCreated()) {
                displayActive = Display.isActive();
            }
        } catch (Throwable ignored) {
            displayActive = true;
        }
        if (captureController.isCaptured() && !displayActive) {
            releaseCapture(
                orig,
                tr("gui.ocriscv.screen_t4.toast_focus_lost", "Input released (window unfocused)"),
                prevButtons);
            return true;
        }
        if (captureController.isCaptured() && !FML_NO_GRAB) {
            boolean mouseGrabbed = true;
            try {
                if (Mouse.isCreated()) {
                    mouseGrabbed = Mouse.isGrabbed();
                }
            } catch (Throwable ignored) {
                mouseGrabbed = true;
            }
            if (!mouseGrabbed) {
                releaseCapture(orig, tr("gui.ocriscv.screen_t4.toast_released", "Input released"), prevButtons);
                return true;
            }
        }
        if (orig != null) {
            boolean wasCaptured = captureController.isCaptured();
            if (captureController.checkVmActiveState(orig.isClientVmActive()) && wasCaptured) {
                releaseCapture(
                    orig,
                    tr("gui.ocriscv.screen_t4.toast_vm_disconnected", "Input released (VM stopped / disconnected)"),
                    prevButtons);
                return true;
            }
        }
        return false;
    }

    private void releaseAllHeldKeys(TileEntityScreenT4 orig) {
        for (int key = 1; key < heldKeys.length; key++) {
            if (heldKeys[key]) {
                heldKeys[key] = false;
                if (orig != null) {
                    ScreenT4Packets.getChannel()
                        .sendToServer(
                            PacketScreenT4Input.keyEvent(orig.xCoord, orig.yCoord, orig.zCoord, false, key, '\0', 0));
                }
            }
        }
    }

    @Override
    public void onGuiClosed() {
        Keyboard.enableRepeatEvents(false);
        TileEntityScreenT4 orig = resolveOrigin();
        int prevButtons = captureController.getHeldButtonsMask() | heldButtonsMask;
        if (captureController.isCaptured()) {
            releaseCapture(orig, null, prevButtons);
        }
        // Anti-Trap #3: defensive ungrab even if state already transitioned.
        ensureMouseNotStuckGrabbed();
        captureController.clearSuppressedKeyUps();
        releaseAllHeldKeys(orig);
        if (orig != null) {
            if (heldButtonsMask != 0) {
                int rx = Math.max(0, lastSentPx);
                int ry = Math.max(0, lastSentPy);
                for (int btn = 0; btn < VmInputCaptureController.MAX_MOUSE_BUTTONS; btn++) {
                    if ((heldButtonsMask & (1 << btn)) != 0) {
                        ScreenT4Packets.getChannel()
                            .sendToServer(
                                PacketScreenT4Input
                                    .mouseButton(orig.xCoord, orig.yCoord, orig.zCoord, false, rx, ry, btn, 0));
                    }
                }
                heldButtonsMask = 0;
            }
            ScreenT4ClientHandler.clearActiveGuiOrigin(orig);
            ScreenT4Packets.getChannel()
                .sendToServer(PacketScreenT4Input.releaseAll(orig.xCoord, orig.yCoord, orig.zCoord));
            ScreenT4Packets.getChannel()
                .sendToServer(PacketScreenT4Input.guiState(orig.xCoord, orig.yCoord, orig.zCoord, false));
            ScreenT4ClientHandler.sendStreamAckForOrigin(orig, false, false);
        } else {
            ScreenT4ClientHandler.clearActiveGuiOrigin(null);
            heldButtonsMask = 0;
        }
        super.onGuiClosed();
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        TileEntityScreenT4 orig = resolveOrigin();
        if (orig == null || orig.isUnloadedOrInvalid() || mc == null || mc.thePlayer == null) {
            if (mc != null) {
                mc.displayGuiScreen(null);
            }
            return;
        }
        checkAntiTrapConditions(orig);
        // Anti-Trap #4: out of 16-block reach closes GUI -> onGuiClosed sends reach-exempt RELEASE_ALL + GUI_CLOSE.
        double distSq = orig.getDistanceSqToMultiBlock(mc.thePlayer.posX, mc.thePlayer.posY, mc.thePlayer.posZ);
        if (distSq > PacketScreenT4Input.MAX_INPUT_DIST_SQ) {
            mc.displayGuiScreen(null);
            return;
        }
        recomputeViewport();
        if (btnDisplayMode != null) {
            btnDisplayMode.displayString = displayModeLabel();
        }
        if (btnResolution != null) {
            btnResolution.displayString = resolutionLabel();
        }
        if (btnCapture != null) {
            btnCapture.displayString = captureButtonLabel();
        }
        if (btnCad != null) {
            btnCad.enabled = orig.hasKeyboard();
        }
    }

    private static String tr(String key, String fallback) {
        String formatted = I18n.format(key);
        return (formatted == null || formatted.equals(key)) ? fallback : formatted;
    }

    private static String trFormat(String key, String fallbackPattern, Object... args) {
        String formatted = I18n.format(key, args);
        if (formatted == null || formatted.equals(key)) {
            return String.format(fallbackPattern, args);
        }
        return formatted;
    }

    private String releaseHintLabel() {
        VmInputCaptureController.ReleaseMode mode = captureController.getReleaseMode();
        return tr(
            VmInputCaptureController.getReleaseHintLangKey(mode),
            VmInputCaptureController.getReleaseHintFallback(mode));
    }

    private String captureButtonLabel() {
        return captureController.isCaptured() ? tr("gui.ocriscv.screen_t4.release", "Release")
            : tr("gui.ocriscv.screen_t4.capture", "Capture");
    }

    private String filterLabel() {
        boolean smooth = clientTexture != null && clientTexture.isSmoothFilter();
        return smooth ? tr("gui.ocriscv.screen_t4.filter_smooth", "Filter: Smooth")
            : tr("gui.ocriscv.screen_t4.filter_crisp", "Filter: Crisp");
    }

    private String displayModeLabel() {
        TileEntityScreenT4 orig = resolveOrigin();
        int mode = (orig != null && orig.getBuffer() != null) ? orig.getBuffer()
            .getDisplayMode() : ScreenT4Buffer.MODE_AUTO;
        if (mode == ScreenT4Buffer.MODE_TEXT) {
            return tr("gui.ocriscv.screen_t4.mode_text", "Mode: Text");
        }
        if (mode == ScreenT4Buffer.MODE_PIXEL) {
            return tr("gui.ocriscv.screen_t4.mode_pixel", "Mode: Pixel");
        }
        return tr("gui.ocriscv.screen_t4.mode_auto", "Mode: Auto");
    }

    private String resolutionLabel() {
        TileEntityScreenT4 orig = resolveOrigin();
        if (orig == null) {
            return tr("gui.ocriscv.screen_t4.res_auto", "Res: Auto");
        }
        if (orig.isAutoResolution()) {
            return tr("gui.ocriscv.screen_t4.res_auto", "Res: Auto");
        }
        ScreenT4Buffer buf = orig.getBuffer();
        return buf.getWidth() + "x" + buf.getHeight();
    }

    private void recomputeViewport() {
        TileEntityScreenT4 orig = resolveOrigin();
        if (orig == null) {
            return;
        }
        ScreenT4Buffer buf = orig.getBuffer();
        int fbW = Math.max(1, buf.getWidth());
        int fbH = Math.max(1, buf.getHeight());

        int availW = Math.max(64, this.width - MARGIN * 2);
        int availH = Math.max(64, this.height - TOP_BAR_H - MARGIN * 2);
        double aspect = (double) fbW / (double) fbH;

        int w = availW;
        int h = (int) Math.round(w / aspect);
        if (h > availH) {
            h = availH;
            w = (int) Math.round(h * aspect);
        }
        this.viewW = Math.max(32, w);
        this.viewH = Math.max(32, h);
        this.viewX = (this.width - this.viewW) / 2;
        this.viewY = TOP_BAR_H + (this.height - TOP_BAR_H - this.viewH) / 2;
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (button == null || !button.enabled || captureController.isCaptured()) {
            return;
        }
        TileEntityScreenT4 orig = resolveOrigin();
        if (button.id == BTN_CLOSE) {
            this.mc.displayGuiScreen(null);
        } else if (button.id == BTN_CAPTURE && orig != null) {
            ScreenT4Buffer buf = orig.getBuffer();
            int seedX = (lastSentPx >= 0) ? lastSentPx : (buf != null ? buf.getWidth() / 2 : 0);
            int seedY = (lastSentPy >= 0) ? lastSentPy : (buf != null ? buf.getHeight() / 2 : 0);
            enterCapture(orig, seedX, seedY);
            captureController.markSuppressedMouseUp(0);
        } else if (button.id == BTN_CAD && orig != null) {
            sendCtrlAltDel(orig);
        } else if (button.id == BTN_FILTER) {
            if (clientTexture != null) {
                clientTexture.setSmoothFilter(!clientTexture.isSmoothFilter());
                btnFilter.displayString = filterLabel();
            }
        } else if (button.id == BTN_DISPLAY_MODE && orig != null) {
            ScreenT4Buffer buf = orig.getBuffer();
            int curMode = buf.getDisplayMode();
            int nextMode;
            if (curMode == ScreenT4Buffer.MODE_AUTO) {
                nextMode = ScreenT4Buffer.MODE_TEXT;
            } else if (curMode == ScreenT4Buffer.MODE_TEXT) {
                nextMode = ScreenT4Buffer.MODE_PIXEL;
            } else {
                nextMode = ScreenT4Buffer.MODE_AUTO;
            }
            buf.setDisplayMode(nextMode);
            btnDisplayMode.displayString = displayModeLabel();
            ScreenT4Packets.getChannel()
                .sendToServer(PacketScreenT4Control.setMode(orig.xCoord, orig.yCoord, orig.zCoord, nextMode));
        } else if (button.id == BTN_RESOLUTION && orig != null) {
            cycleResolution(orig);
        } else if (button.id == BTN_PASTE && orig != null) {
            triggerHostClipboardPaste(orig);
        }
    }

    private void sendCtrlAltDel(TileEntityScreenT4 orig) {
        if (orig == null) {
            return;
        }
        if (!orig.hasKeyboard()) {
            showKeyboardMissingUntilMs = System.currentTimeMillis() + 1500L;
            return;
        }
        int x = orig.xCoord;
        int y = orig.yCoord;
        int z = orig.zCoord;
        int ctrl = PacketScreenT4Input.MOD_CTRL;
        int ctrlAlt = PacketScreenT4Input.MOD_CTRL | PacketScreenT4Input.MOD_ALT;
        ScreenT4Packets.getChannel()
            .sendToServer(PacketScreenT4Input.releaseAll(x, y, z));
        ScreenT4Packets.getChannel()
            .sendToServer(PacketScreenT4Input.keyEvent(x, y, z, true, VmInputCaptureController.KEY_LCONTROL, '\0', ctrl));
        ScreenT4Packets.getChannel()
            .sendToServer(PacketScreenT4Input.keyEvent(x, y, z, true, VmInputCaptureController.KEY_LMENU, '\0', ctrlAlt));
        ScreenT4Packets.getChannel()
            .sendToServer(
                PacketScreenT4Input.keyEvent(x, y, z, true, VmInputCaptureController.KEY_DELETE, '\0', ctrlAlt));
        ScreenT4Packets.getChannel()
            .sendToServer(
                PacketScreenT4Input.keyEvent(x, y, z, false, VmInputCaptureController.KEY_DELETE, '\0', ctrlAlt));
        ScreenT4Packets.getChannel()
            .sendToServer(PacketScreenT4Input.keyEvent(x, y, z, false, VmInputCaptureController.KEY_LMENU, '\0', ctrl));
        ScreenT4Packets.getChannel()
            .sendToServer(PacketScreenT4Input.keyEvent(x, y, z, false, VmInputCaptureController.KEY_LCONTROL, '\0', 0));
        showToast(tr("gui.ocriscv.screen_t4.toast_cad_sent", "Sent Ctrl+Alt+Del"));
    }

    private void cycleResolution(TileEntityScreenT4 orig) {
        int[][] presets = ScreenT4Buffer.PRESETS;
        if (orig.isAutoResolution()) {
            int[] first = presets[0];
            ScreenT4Packets.getChannel()
                .sendToServer(
                    PacketScreenT4Control.setResolution(orig.xCoord, orig.yCoord, orig.zCoord, first[0], first[1]));
            return;
        }
        ScreenT4Buffer buf = orig.getBuffer();
        int curW = buf.getWidth();
        int curH = buf.getHeight();
        int matched = -1;
        for (int i = 0; i < presets.length; i++) {
            if (presets[i][0] == curW && presets[i][1] == curH) {
                matched = i;
                break;
            }
        }
        if (matched < 0 || matched + 1 >= presets.length) {
            ScreenT4Packets.getChannel()
                .sendToServer(PacketScreenT4Control.setAutoResolution(orig.xCoord, orig.yCoord, orig.zCoord));
        } else {
            int[] next = presets[matched + 1];
            ScreenT4Packets.getChannel()
                .sendToServer(
                    PacketScreenT4Control.setResolution(orig.xCoord, orig.yCoord, orig.zCoord, next[0], next[1]));
        }
    }

    // -------------------------------------------------------------------------
    // Host-to-VM Clipboard Paste (uncaptured mode + Paste toolbar button)
    // -------------------------------------------------------------------------

    private static int getOcClipboardPasteKeyCode() {
        if (!ocClipboardKeyResolved) {
            ocClipboardKeyResolved = true;
            try {
                Class<?> cls = Class.forName("li.cil.oc.client.KeyBindings$");
                Field moduleField = cls.getField("MODULE$");
                Object module = moduleField.get(null);
                Method method = cls.getMethod("clipboardPaste");
                Object result = method.invoke(module);
                if (result instanceof KeyBinding) {
                    ocClipboardKeyBinding = (KeyBinding) result;
                }
            } catch (Throwable ignored) {
                ocClipboardKeyBinding = null;
            }
        }
        KeyBinding kb = ocClipboardKeyBinding;
        return (kb != null) ? kb.getKeyCode() : 0;
    }

    private void triggerHostClipboardPaste(TileEntityScreenT4 orig) {
        if (orig == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!orig.hasKeyboard()) {
            showKeyboardMissingUntilMs = now + 1500L;
            return;
        }
        long elapsed = now - lastPasteMs;
        if (elapsed >= 0L && elapsed < PASTE_COOLDOWN_MS) {
            return;
        }
        String raw;
        try {
            raw = GuiScreen.getClipboardString();
        } catch (Throwable t) {
            return;
        }
        if (raw == null || raw.isEmpty()) {
            return;
        }
        String normalized = PacketScreenT4Clipboard.normalizeLf(raw);
        if (normalized.isEmpty()) {
            return;
        }
        byte[] utf8 = normalized.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > MAX_CLIPBOARD_UTF8_BYTES) {
            showClipboardTooLargeUntilMs = now + 2500L;
            return;
        }
        List<String> chunks = PacketScreenT4Clipboard.splitUtf8Chunks(normalized, MAX_CLIPBOARD_CHUNK_BYTES);
        if (chunks.isEmpty()) {
            return;
        }
        lastPasteMs = now;
        int total = chunks.size();
        for (int i = 0; i < total; i++) {
            boolean start = (i == 0);
            boolean end = (i == total - 1);
            ScreenT4Packets.getChannel()
                .sendToServer(
                    new PacketScreenT4Clipboard(orig.xCoord, orig.yCoord, orig.zCoord, chunks.get(i), start, end));
        }
    }

    // -------------------------------------------------------------------------
    // Unified Input Dispatch (Captured Grabbed Mouse + Full Keyboard Passthrough)
    // -------------------------------------------------------------------------

    @Override
    public void handleInput() {
        TileEntityScreenT4 orig = resolveOrigin();
        checkAntiTrapConditions(orig);

        if (Mouse.isCreated()) {
            if (captureController.isCaptured()) {
                drainGrabbedMouseEvents(orig);
            } else {
                while (Mouse.next()) {
                    if (captureController.isCaptured()) {
                        drainGrabbedMouseEvents(orig);
                        break;
                    }
                    this.handleMouseInput();
                }
            }
        }
        if (Keyboard.isCreated()) {
            while (Keyboard.next()) {
                this.handleKeyboardInput();
                if (this.mc == null || this.mc.currentScreen != this) {
                    return;
                }
            }
        }
    }

    @Override
    public void handleKeyboardInput() {
        int key = Keyboard.getEventKey();
        boolean pressed = Keyboard.getEventKeyState();
        char typed = Keyboard.getEventCharacter();
        boolean repeat = Keyboard.isRepeatEvent();

        int mods = computeModifiers();
        boolean ctrl = (mods & PacketScreenT4Input.MOD_CTRL) != 0;
        boolean shift = (mods & PacketScreenT4Input.MOD_SHIFT) != 0;
        boolean alt = (mods & PacketScreenT4Input.MOD_ALT) != 0;
        boolean meta = Keyboard.isKeyDown(Keyboard.KEY_LMETA) || Keyboard.isKeyDown(Keyboard.KEY_RMETA);
        boolean lCtrl = Keyboard.isKeyDown(Keyboard.KEY_LCONTROL);
        boolean lAlt = Keyboard.isKeyDown(Keyboard.KEY_LMENU);
        boolean rCtrl = Keyboard.isKeyDown(Keyboard.KEY_RCONTROL);

        TileEntityScreenT4 orig = resolveOrigin();
        boolean hasKb = (orig != null && orig.hasKeyboard());
        boolean wasCaptured = captureController.isCaptured();
        int prevButtons = captureController.getHeldButtonsMask() | heldButtonsMask;

        VmInputCaptureController.Action action = captureController.onKeyEvent(
            key,
            pressed,
            repeat,
            ctrl,
            shift,
            alt,
            meta,
            lCtrl,
            lAlt,
            rCtrl,
            hasKb,
            Minecraft.isRunningOnMac,
            getOcClipboardPasteKeyCode());

        if (action == VmInputCaptureController.Action.RELEASE_CAPTURE) {
            releaseCapture(orig, tr("gui.ocriscv.screen_t4.toast_released", "Input released"), prevButtons);
            return;
        }
        if (action == VmInputCaptureController.Action.ENTER_CAPTURE) {
            if (orig != null) {
                ScreenT4Buffer buf = orig.getBuffer();
                int seedX = (lastSentPx >= 0) ? lastSentPx : (buf != null ? buf.getWidth() / 2 : 0);
                int seedY = (lastSentPy >= 0) ? lastSentPy : (buf != null ? buf.getHeight() / 2 : 0);
                enterCapture(orig, seedX, seedY);
            }
            return;
        }
        if (action == VmInputCaptureController.Action.CLOSE_GUI) {
            if (this.mc != null) {
                this.mc.displayGuiScreen(null);
            }
            return;
        }
        if (action == VmInputCaptureController.Action.HOST_PASTE) {
            if (orig != null) {
                triggerHostClipboardPaste(orig);
            }
            if (!wasCaptured && !captureController.isCaptured() && this.mc != null) {
                this.mc.func_152348_aa();
            }
            return;
        }
        if (action == VmInputCaptureController.Action.SUPPRESS) {
            if (!wasCaptured && !captureController.isCaptured() && this.mc != null) {
                this.mc.func_152348_aa();
            }
            return;
        }

        if (orig != null && (key > 0 || (pressed && typed != '\0'))) {
            if (!hasKb) {
                if (pressed) {
                    showKeyboardMissingUntilMs = System.currentTimeMillis() + 1500L;
                } else if (key > 0 && key < heldKeys.length && heldKeys[key]) {
                    heldKeys[key] = false;
                    ScreenT4Packets.getChannel()
                        .sendToServer(
                            PacketScreenT4Input
                                .keyEvent(orig.xCoord, orig.yCoord, orig.zCoord, false, key, '\0', mods));
                }
            } else {
                if (key > 0 && key < heldKeys.length) {
                    heldKeys[key] = pressed;
                }
                ScreenT4Packets.getChannel()
                    .sendToServer(
                        PacketScreenT4Input.keyEvent(orig.xCoord, orig.yCoord, orig.zCoord, pressed, key, typed, mods));
            }
        }

        // CRITICAL MC 1.7.10 Leak Fix: NEVER call mc.func_152348_aa() (F2 screenshot / F6 Twitch /
        // F11 fullscreen) while captured! Invoke ONLY when uncaptured.
        if (!wasCaptured && !captureController.isCaptured() && this.mc != null) {
            this.mc.func_152348_aa();
        }
    }

    private static int computeModifiers() {
        int mods = 0;
        if (Keyboard.isKeyDown(Keyboard.KEY_LSHIFT) || Keyboard.isKeyDown(Keyboard.KEY_RSHIFT)) {
            mods |= PacketScreenT4Input.MOD_SHIFT;
        }
        if (Keyboard.isKeyDown(Keyboard.KEY_LCONTROL) || Keyboard.isKeyDown(Keyboard.KEY_RCONTROL)) {
            mods |= PacketScreenT4Input.MOD_CTRL;
        }
        if (Keyboard.isKeyDown(Keyboard.KEY_LMENU) || Keyboard.isKeyDown(Keyboard.KEY_RMENU)) {
            mods |= PacketScreenT4Input.MOD_ALT;
        }
        return mods;
    }

    // -------------------------------------------------------------------------
    // Pixel-Accurate Mouse Input (Captured 60-144 FPS Grabbed + Uncaptured)
    // -------------------------------------------------------------------------

    private boolean isInsideViewport(int mouseX, int mouseY) {
        return mouseX >= viewX && mouseX < viewX + viewW && mouseY >= viewY && mouseY < viewY + viewH;
    }

    private int mapMouseXToPixel(int mouseX) {
        TileEntityScreenT4 orig = resolveOrigin();
        int fbW = (orig != null) ? Math.max(
            1,
            orig.getBuffer()
                .getWidth())
            : 1;
        if (viewW <= 1) {
            return 0;
        }
        int rel = mouseX - viewX;
        int px = (int) (((long) rel * fbW) / viewW);
        return Math.max(0, Math.min(fbW - 1, px));
    }

    private int mapMouseYToPixel(int mouseY) {
        TileEntityScreenT4 orig = resolveOrigin();
        int fbH = (orig != null) ? Math.max(
            1,
            orig.getBuffer()
                .getHeight())
            : 1;
        if (viewH <= 1) {
            return 0;
        }
        int rel = mouseY - viewY;
        int py = (int) (((long) rel * fbH) / viewH);
        return Math.max(0, Math.min(fbH - 1, py));
    }

    private void sendGrabbedPointerMove(TileEntityScreenT4 orig, int fbW, int fbH, boolean force) {
        if (orig == null) {
            return;
        }
        int px = captureController.getGrabPixelX(fbW);
        int py = captureController.getGrabPixelY(fbH);
        if (!force && px == lastSentPx && py == lastSentPy) {
            return;
        }
        lastSentPx = px;
        lastSentPy = py;
        int heldBtn = primaryHeldButton();
        int heldBtnPlusOne = heldBtn >= 0 ? (heldBtn + 1) : 0;
        ScreenT4Packets.getChannel()
            .sendToServer(
                PacketScreenT4Input
                    .mouseMove(orig.xCoord, orig.yCoord, orig.zCoord, px, py, heldBtnPlusOne, computeModifiers()));
    }

    private void drainGrabbedMouseEvents(TileEntityScreenT4 orig) {
        if (!captureController.isCaptured() || orig == null || this.mc == null || !Mouse.isCreated()) {
            return;
        }
        if (checkAntiTrapConditions(orig)) {
            return;
        }
        ScreenT4Buffer buf = orig.getBuffer();
        if (buf == null) {
            return;
        }
        int fbW = Math.max(1, buf.getWidth());
        int fbH = Math.max(1, buf.getHeight());
        double viewDisplayW = Math.max(
            1.0D,
            this.viewW * ((double) Math.max(1, this.mc.displayWidth) / (double) Math.max(1, this.width)));
        double viewDisplayH = Math.max(
            1.0D,
            this.viewH * ((double) Math.max(1, this.mc.displayHeight) / (double) Math.max(1, this.height)));
        double sensitivity = OcRiscVConfig.getVmInputMouseSensitivityClamped();
        long nowMs = System.currentTimeMillis();

        boolean sawEventDelta = false;
        while (Mouse.next()) {
            int dx = Mouse.getEventDX();
            int dy = Mouse.getEventDY();
            if (dx != 0 || dy != 0) {
                sawEventDelta = true;
                if (captureController.applyGrabDelta(dx, dy, fbW, fbH, viewDisplayW, viewDisplayH, sensitivity, nowMs)) {
                    sendGrabbedPointerMove(orig, fbW, fbH, false);
                }
            }
            int btn = Mouse.getEventButton();
            if (VmInputCaptureController.isMouseButtonSupported(btn)) {
                boolean down = Mouse.getEventButtonState();
                if (!captureController.consumeSuppressedMouseUp(btn, down)) {
                    int px = captureController.getGrabPixelX(fbW);
                    int py = captureController.getGrabPixelY(fbH);
                    captureController.onMouseButton(btn, down);
                    if (down) {
                        heldButtonsMask |= (1 << btn);
                    } else {
                        heldButtonsMask &= ~(1 << btn);
                    }
                    lastSentPx = px;
                    lastSentPy = py;
                    ScreenT4Packets.getChannel()
                        .sendToServer(
                            PacketScreenT4Input.mouseButton(
                                orig.xCoord,
                                orig.yCoord,
                                orig.zCoord,
                                down,
                                px,
                                py,
                                btn,
                                computeModifiers()));
                }
            }
            int dWheel = Mouse.getEventDWheel();
            if (dWheel != 0) {
                int px = captureController.getGrabPixelX(fbW);
                int py = captureController.getGrabPixelY(fbH);
                int delta = dWheel > 0 ? 1 : -1;
                ScreenT4Packets.getChannel()
                    .sendToServer(
                        PacketScreenT4Input
                            .mouseScroll(orig.xCoord, orig.yCoord, orig.zCoord, px, py, delta, computeModifiers()));
            }
        }
        // Keep LWJGL delta accumulators zeroed; fallback if platform only updates getDX()/getDY().
        int accDx = Mouse.getDX();
        int accDy = Mouse.getDY();
        if (!sawEventDelta && (accDx != 0 || accDy != 0)) {
            if (captureController
                .applyGrabDelta(accDx, accDy, fbW, fbH, viewDisplayW, viewDisplayH, sensitivity, nowMs)) {
                sendGrabbedPointerMove(orig, fbW, fbH, false);
            }
        }
    }

    @Override
    public void handleMouseInput() {
        if (captureController.isCaptured()) {
            return;
        }
        super.handleMouseInput();
        if (captureController.isCaptured()) {
            return;
        }
        TileEntityScreenT4 orig = resolveOrigin();
        int dWheel = Mouse.getEventDWheel();
        if (orig != null && dWheel != 0) {
            int mouseX = Mouse.getEventX() * this.width / Math.max(1, this.mc.displayWidth);
            int mouseY = this.height - Mouse.getEventY() * this.height / Math.max(1, this.mc.displayHeight) - 1;
            if (isInsideViewport(mouseX, mouseY)) {
                int px = mapMouseXToPixel(mouseX);
                int py = mapMouseYToPixel(mouseY);
                int delta = dWheel > 0 ? 1 : -1;
                ScreenT4Packets.getChannel()
                    .sendToServer(
                        PacketScreenT4Input
                            .mouseScroll(orig.xCoord, orig.yCoord, orig.zCoord, px, py, delta, computeModifiers()));
            }
        }
    }

    private int primaryHeldButton() {
        int mask = heldButtonsMask | captureController.getHeldButtonsMask();
        for (int btn = 0; btn < VmInputCaptureController.MAX_MOUSE_BUTTONS; btn++) {
            if ((mask & (1 << btn)) != 0) {
                return btn;
            }
        }
        return -1;
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) {
        if (captureController.isCaptured()) {
            return;
        }
        super.mouseClicked(mouseX, mouseY, mouseButton);
        if (mouseY < TOP_BAR_H) {
            return;
        }
        TileEntityScreenT4 orig = resolveOrigin();
        if (orig == null || !isInsideViewport(mouseX, mouseY)) {
            return;
        }
        int mods = computeModifiers();
        boolean alt = (mods & PacketScreenT4Input.MOD_ALT) != 0;
        int ocKey = getOcClipboardPasteKeyCode();
        if (ocKey < 0 && mouseButton == ocKey + 100) {
            triggerHostClipboardPaste(orig);
            return;
        }
        if (captureController.shouldMiddleClickPaste(mouseButton, alt)) {
            triggerHostClipboardPaste(orig);
            return;
        }
        int px = mapMouseXToPixel(mouseX);
        int py = mapMouseYToPixel(mouseY);
        if (OcRiscVConfig.vmInputAutoCaptureOnClick && mouseButton == 0) {
            // Clicking inside viewport enters capture cleanly (consuming the focus click & its mouse-up).
            enterCapture(orig, px, py);
            captureController.markSuppressedMouseUp(0);
            return;
        }
        if (VmInputCaptureController.isMouseButtonSupported(mouseButton)) {
            heldButtonsMask |= (1 << mouseButton);
            captureController.onMouseButton(mouseButton, true);
            lastSentPx = px;
            lastSentPy = py;
            ScreenT4Packets.getChannel()
                .sendToServer(
                    PacketScreenT4Input.mouseButton(
                        orig.xCoord,
                        orig.yCoord,
                        orig.zCoord,
                        true,
                        px,
                        py,
                        mouseButton,
                        mods));
        }
    }

    @Override
    protected void mouseClickMove(int mouseX, int mouseY, int clickedMouseButton, long timeSinceLastClick) {
        if (captureController.isCaptured()) {
            return;
        }
        super.mouseClickMove(mouseX, mouseY, clickedMouseButton, timeSinceLastClick);
        trackPointerMotion(mouseX, mouseY);
    }

    @Override
    protected void mouseMovedOrUp(int mouseX, int mouseY, int state) {
        if (captureController.isCaptured()) {
            return;
        }
        super.mouseMovedOrUp(mouseX, mouseY, state);
        TileEntityScreenT4 orig = resolveOrigin();
        if (orig != null && VmInputCaptureController.isMouseButtonSupported(state)
            && (heldButtonsMask & (1 << state)) != 0) {
            int px = mapMouseXToPixel(mouseX);
            int py = mapMouseYToPixel(mouseY);
            heldButtonsMask &= ~(1 << state);
            captureController.onMouseButton(state, false);
            ScreenT4Packets.getChannel()
                .sendToServer(
                    PacketScreenT4Input
                        .mouseButton(orig.xCoord, orig.yCoord, orig.zCoord, false, px, py, state, computeModifiers()));
        }
    }

    private void trackPointerMotion(int mouseX, int mouseY) {
        TileEntityScreenT4 orig = resolveOrigin();
        if (orig == null || !isInsideViewport(mouseX, mouseY)) {
            return;
        }
        int px = mapMouseXToPixel(mouseX);
        int py = mapMouseYToPixel(mouseY);
        if (px != lastSentPx || py != lastSentPy) {
            lastSentPx = px;
            lastSentPy = py;
            int heldBtn = primaryHeldButton();
            int heldBtnPlusOne = heldBtn >= 0 ? (heldBtn + 1) : 0;
            ScreenT4Packets.getChannel()
                .sendToServer(
                    PacketScreenT4Input
                        .mouseMove(orig.xCoord, orig.yCoord, orig.zCoord, px, py, heldBtnPlusOne, computeModifiers()));
        }
    }

    // -------------------------------------------------------------------------
    // Rendering (Angelica OpenGL & Vulkan Safe)
    // -------------------------------------------------------------------------

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        ScreenT4ClientHandler.drainPendingTilePackets();
        ScreenT4ClientHandler.drainPendingStreamChunks();
        TileEntityScreenT4 orig = resolveOrigin();
        if (orig == null) {
            return;
        }
        checkAntiTrapConditions(orig);
        ScreenT4Buffer buf = orig.getBuffer();
        if (clientTexture == null) {
            clientTexture = ScreenT4ClientHandler.getOrCreateTexture(orig);
        }
        // Upload dirty framebuffer tiles BEFORE GUI draw calls so Vulkan keeps all GUI quads in a
        // single contiguous render pass without mid-pass copy splits.
        ScreenT4DirectSwapchain directSwap = ScreenT4ClientHandler.getActiveLocalSwapchain(orig);
        if (directSwap != null) {
            if (!clientTexture.syncOnlyFromDirectSwapchain(directSwap, buf) && buf != null) {
                clientTexture.syncOnly(buf);
            }
        } else if (!ScreenT4ClientHandler.syncTextureFromH264IfActive(orig, clientTexture, false) && buf != null) {
            clientTexture.syncOnly(buf);
        }
        recomputeViewport();

        boolean captured = captureController.isCaptured();
        if (captured) {
            // Drain grabbed mouse events per render frame for native 60-144 FPS cursor smoothness.
            drainGrabbedMouseEvents(orig);
            captured = captureController.isCaptured();
        } else {
            trackPointerMotion(mouseX, mouseY);
        }

        // Dark dimmed backdrop
        drawRect(0, 0, this.width, this.height, 0xCC090B10);

        // Slim top status bar
        drawRect(0, 0, this.width, TOP_BAR_H, 0xFF151922);
        drawHorizontalLine(0, this.width - 1, TOP_BAR_H - 1, captured ? 0xFF2FA8FF : 0xFF333D4F);

        int leftmostBtnX = this.width;
        if (btnPaste != null && btnPaste.xPosition < leftmostBtnX) {
            leftmostBtnX = btnPaste.xPosition;
        }
        if (btnDisplayMode != null && btnDisplayMode.xPosition < leftmostBtnX) {
            leftmostBtnX = btnDisplayMode.xPosition;
        }
        int rightLimit = leftmostBtnX - 4;
        long now = System.currentTimeMillis();
        boolean clipboardTooLarge = now < showClipboardTooLargeUntilMs;
        boolean noKeyboard = !orig.hasKeyboard();

        int fbW = buf != null ? buf.getWidth() : 0;
        int fbH = buf != null ? buf.getHeight() : 0;
        StringBuilder header = new StringBuilder();
        header.append("T4 ")
            .append(fbW)
            .append('x')
            .append(fbH);
        if (orig.getMbWidth() > 1 || orig.getMbHeight() > 1) {
            header.append(" (")
                .append(orig.getMbWidth())
                .append('x')
                .append(orig.getMbHeight())
                .append(')');
        }
        if (captured && !clipboardTooLarge) {
            String coords = " [" + captureController.getGrabPixelX(Math.max(1, fbW))
                + ','
                + captureController.getGrabPixelY(Math.max(1, fbH))
                + ']';
            if (6 + fontRendererObj.getStringWidth(header.toString() + coords) <= rightLimit) {
                header.append(coords);
            }
        } else if (!captured && isInsideViewport(mouseX, mouseY) && !clipboardTooLarge && !noKeyboard) {
            String coords = " [" + mapMouseXToPixel(mouseX) + ',' + mapMouseYToPixel(mouseY) + ']';
            if (6 + fontRendererObj.getStringWidth(header.toString() + coords) <= rightLimit) {
                header.append(coords);
            }
        }
        String headerText = header.toString();
        if (6 + fontRendererObj.getStringWidth(headerText) <= rightLimit) {
            fontRendererObj.drawStringWithShadow(headerText, 6, 5, 0xFFDCE6F4);
        }

        int badgeX = 6 + fontRendererObj.getStringWidth(headerText) + 6;
        int availW = rightLimit - badgeX;
        String floatingWarning = null;
        if (clipboardTooLarge) {
            String label = tr("gui.ocriscv.screen_t4.clipboard_too_large", "[Clipboard > 64 KB]");
            int labelW = fontRendererObj.getStringWidth(label);
            int badgeW = labelW + 8;
            boolean pulseBright = ((now / 150L) & 1L) == 0L;
            int borderCol = pulseBright ? 0xFFFF6666 : 0xFFCC3333;
            int bgCol = pulseBright ? 0xFF8C1D1D : 0xFF661414;
            if (badgeW <= availW) {
                drawRect(badgeX, 2, badgeX + badgeW, 16, borderCol);
                drawRect(badgeX + 1, 3, badgeX + badgeW - 1, 15, bgCol);
                fontRendererObj.drawStringWithShadow(label, badgeX + 4, 5, 0xFFFFFFFF);
            } else {
                floatingWarning = label;
            }
        } else if (noKeyboard && (!captured || now < showKeyboardMissingUntilMs)) {
            boolean flashing = now < showKeyboardMissingUntilMs;
            String shortLabel = tr("gui.ocriscv.screen_t4.no_keyboard", "[No Keyboard]");
            String warnLabel = flashing ? tr("gui.ocriscv.screen_t4.keyboard_required", "Attach OC Keyboard to type!")
                : shortLabel;
            String label = warnLabel;
            int labelW = fontRendererObj.getStringWidth(label);
            if (labelW + 8 > availW && !label.equals(shortLabel)) {
                label = shortLabel;
                labelW = fontRendererObj.getStringWidth(label);
            }
            if (labelW + 8 <= availW) {
                int badgeW = labelW + 8;
                boolean pulseBright = flashing && ((now / 150L) & 1L) == 0L;
                int borderCol = flashing ? (pulseBright ? 0xFFFF6666 : 0xFFCC3333) : 0xFFD99A26;
                int bgCol = flashing ? (pulseBright ? 0xFF8C1D1D : 0xFF661414) : 0xFF4A3610;
                int textCol = flashing ? 0xFFFFFFFF : 0xFFFFD670;
                drawRect(badgeX, 2, badgeX + badgeW, 16, borderCol);
                drawRect(badgeX + 1, 3, badgeX + badgeW - 1, 15, bgCol);
                fontRendererObj.drawStringWithShadow(label, badgeX + 4, 5, textCol);
            } else if (flashing) {
                floatingWarning = shortLabel;
            }
        } else if (captured) {
            String fullBadge = trFormat(
                "gui.ocriscv.screen_t4.captured_badge",
                "[CAPTURED] Release: %s",
                releaseHintLabel());
            String shortBadge = tr("gui.ocriscv.screen_t4.captured_short", "[CAPTURED]");
            String label = (fontRendererObj.getStringWidth(fullBadge) + 8 <= availW) ? fullBadge : shortBadge;
            int labelW = fontRendererObj.getStringWidth(label);
            if (labelW + 8 <= availW) {
                int badgeW = labelW + 8;
                drawRect(badgeX, 2, badgeX + badgeW, 16, 0xFF2FA8FF);
                drawRect(badgeX + 1, 3, badgeX + badgeW - 1, 15, 0xFF10304F);
                fontRendererObj.drawStringWithShadow(label, badgeX + 4, 5, 0xFFEAF6FF);
            }
        }

        // Monitor bezel around viewport (accented 0xFF2FA8FF glow when captured)
        drawRect(viewX - 3, viewY - 3, viewX + viewW + 3, viewY + viewH + 3, 0xFF0A0D12);
        if (captured) {
            drawHorizontalLine(viewX - 2, viewX + viewW + 1, viewY - 2, 0xFF2FA8FF);
            drawVerticalLine(viewX - 2, viewY - 2, viewY + viewH + 1, 0xFF2FA8FF);
            drawHorizontalLine(viewX - 2, viewX + viewW + 1, viewY + viewH + 1, 0xFF2FA8FF);
            drawVerticalLine(viewX + viewW + 1, viewY - 2, viewY + viewH + 1, 0xFF2FA8FF);
        } else {
            drawHorizontalLine(viewX - 2, viewX + viewW + 1, viewY - 2, 0xFF3B475C);
            drawVerticalLine(viewX - 2, viewY - 2, viewY + viewH + 1, 0xFF3B475C);
            drawHorizontalLine(viewX - 2, viewX + viewW + 1, viewY + viewH + 1, 0xFF1A202B);
            drawVerticalLine(viewX + viewW + 1, viewY - 2, viewY + viewH + 1, 0xFF1A202B);
        }

        // Live dynamic framebuffer texture with explicit Angelica/Vulkan-safe GL state save/restore.
        if (clientTexture.getGlTexId() != 0) {
            savedState.capture(false);
            try {
                GL11.glDisable(GL11.GL_LIGHTING);
                GL11.glDisable(GL11.GL_BLEND);
                GL11.glDisable(GL11.GL_ALPHA_TEST);
                GL11.glDisable(GL11.GL_DEPTH_TEST);
                GL11.glEnable(GL11.GL_TEXTURE_2D);
                clientTexture.bind();
                GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);

                Tessellator tess = Tessellator.instance;
                tess.startDrawingQuads();
                tess.setColorRGBA_F(1.0F, 1.0F, 1.0F, 1.0F);
                tess.addVertexWithUV(viewX, viewY + viewH, this.zLevel, 0.0D, 1.0D);
                tess.addVertexWithUV(viewX + viewW, viewY + viewH, this.zLevel, 1.0D, 1.0D);
                tess.addVertexWithUV(viewX + viewW, viewY, this.zLevel, 1.0D, 0.0D);
                tess.addVertexWithUV(viewX, viewY, this.zLevel, 0.0D, 0.0D);
                tess.draw();
            } finally {
                savedState.restore();
            }
        }

        // Angelica/Vulkan-safe 7x7 high-contrast software reticle ONLY in Text Mode (ZERO double
        // cursor in Pixel Mode where the guest OS draws its own pointer!).
        if (captured && !orig.isClientPixelModeActive() && fbW > 0 && fbH > 0) {
            drawSoftwareReticle(captureController.computeGuiCursorPos(viewX, viewY, viewW, viewH, fbW, fbH));
        }

        int btnMouseX = captured ? -1000 : mouseX;
        int btnMouseY = captured ? -1000 : mouseY;
        super.drawScreen(btnMouseX, btnMouseY, partialTicks);

        if (floatingWarning != null) {
            int warnW = fontRendererObj.getStringWidth(floatingWarning) + 10;
            int warnX = Math.max(4, (this.width - warnW) / 2);
            int warnY = TOP_BAR_H + 3;
            boolean pulseBright = ((now / 150L) & 1L) == 0L;
            int borderCol = pulseBright ? 0xFFFF6666 : 0xFFCC3333;
            int bgCol = pulseBright ? 0xE08C1D1D : 0xE0661414;
            drawRect(warnX, warnY, warnX + warnW, warnY + 14, borderCol);
            drawRect(warnX + 1, warnY + 1, warnX + warnW - 1, warnY + 13, bgCol);
            fontRendererObj.drawStringWithShadow(floatingWarning, warnX + 5, warnY + 3, 0xFFFFFFFF);
        } else {
            drawToastIfActive(now);
        }

        if (!captured && btnCad != null && isHoveringButton(btnCad, mouseX, mouseY)) {
            String tip = btnCad.enabled ? tr("gui.ocriscv.screen_t4.cad_tooltip", "Send Ctrl+Alt+Del to VM")
                : tr("gui.ocriscv.screen_t4.keyboard_required", "Attach OC Keyboard to type!");
            drawToolbarTooltip(tip, btnCad.xPosition + btnCad.width / 2, TOP_BAR_H + 2);
        }
    }

    private void drawSoftwareReticle(int[] pos) {
        if (pos == null || pos.length < 2) {
            return;
        }
        int cx = pos[0];
        int cy = pos[1];
        // Black high-contrast halo around a 7x7 crisp white crosshair using pure drawRect quads.
        drawRect(cx - 4, cy - 1, cx + 5, cy + 2, 0xCC000000);
        drawRect(cx - 1, cy - 4, cx + 2, cy + 5, 0xCC000000);
        drawRect(cx - 3, cy, cx + 4, cy + 1, 0xFFFFFFFF);
        drawRect(cx, cy - 3, cx + 1, cy + 4, 0xFFFFFFFF);
        GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);
    }

    private void drawToastIfActive(long nowMs) {
        if (toastMessage == null || nowMs >= toastUntilMs) {
            toastMessage = null;
            return;
        }
        long remaining = toastUntilMs - nowMs;
        float ratio = (remaining >= TOAST_FADE_MS) ? 1.0F : ((float) remaining / (float) TOAST_FADE_MS);
        int textAlpha = Math.round(255.0F * ratio);
        // CRITICAL MC 1.7.10 FontRenderer alpha clamp: alpha <= 3 is treated as 0xFF opaque!
        if (textAlpha <= 4) {
            return;
        }
        int bgAlpha = Math.max(5, Math.round(205.0F * ratio));
        int borderAlpha = Math.max(5, Math.round(235.0F * ratio));
        int borderCol = (borderAlpha << 24) | 0x2FA8FF;
        int bgCol = (bgAlpha << 24) | 0x101824;
        int textCol = (textAlpha << 24) | 0xEAF6FF;

        int msgW = fontRendererObj.getStringWidth(toastMessage);
        int boxW = msgW + 12;
        int boxX = Math.max(4, (this.width - boxW) / 2);
        int boxY = TOP_BAR_H + 4;
        drawRect(boxX, boxY, boxX + boxW, boxY + 14, borderCol);
        drawRect(boxX + 1, boxY + 1, boxX + boxW - 1, boxY + 13, bgCol);
        fontRendererObj.drawStringWithShadow(toastMessage, boxX + 6, boxY + 3, textCol);
        GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);
    }

    private static boolean isHoveringButton(GuiButton btn, int mouseX, int mouseY) {
        return btn.visible && mouseX >= btn.xPosition
            && mouseY >= btn.yPosition
            && mouseX < btn.xPosition + btn.width
            && mouseY < btn.yPosition + btn.height;
    }

    private void drawToolbarTooltip(String text, int anchorCenterX, int y) {
        if (text == null || text.isEmpty()) {
            return;
        }
        int tw = fontRendererObj.getStringWidth(text);
        int boxW = tw + 8;
        int x = Math.max(4, Math.min(this.width - boxW - 4, anchorCenterX - boxW / 2));
        drawRect(x, y, x + boxW, y + 13, 0xFF3B475C);
        drawRect(x + 1, y + 1, x + boxW - 1, y + 12, 0xF010141E);
        fontRendererObj.drawStringWithShadow(text, x + 4, y + 3, 0xFFEAF6FF);
        GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);
    }

    @SideOnly(Side.CLIENT)
    private static final class CompactButton extends GuiButton {

        CompactButton(int id, int x, int y, int width, int height, String label) {
            super(id, x, y, width, height, label);
        }

        @Override
        public void drawButton(Minecraft mc, int mouseX, int mouseY) {
            if (!this.visible) {
                return;
            }
            boolean hovered = this.enabled && mouseX >= this.xPosition
                && mouseY >= this.yPosition
                && mouseX < this.xPosition + this.width
                && mouseY < this.yPosition + this.height;
            this.field_146123_n = hovered;

            int bgTop;
            int bgBot;
            int border;
            int textColor;
            if (!this.enabled) {
                bgTop = 0xFF1D222B;
                bgBot = 0xFF171B22;
                border = 0xFF303746;
                textColor = 0xFF7A8599;
            } else {
                bgTop = hovered ? 0xFF365475 : 0xFF28303E;
                bgBot = hovered ? 0xFF273D58 : 0xFF1E242F;
                border = hovered ? 0xFF6698CC : 0xFF424E63;
                textColor = hovered ? 0xFFFFFFFF : 0xFFDCE5F0;
            }

            drawRect(this.xPosition, this.yPosition, this.xPosition + this.width, this.yPosition + this.height, border);
            drawGradientRect(
                this.xPosition + 1,
                this.yPosition + 1,
                this.xPosition + this.width - 1,
                this.yPosition + this.height - 1,
                bgTop,
                bgBot);

            int textY = this.yPosition + (this.height - 8) / 2;
            drawCenteredString(mc.fontRenderer, this.displayString, this.xPosition + this.width / 2, textY, textColor);
            GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);
        }
    }
}
