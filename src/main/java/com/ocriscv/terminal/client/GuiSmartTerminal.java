package com.ocriscv.terminal.client;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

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
import com.ocriscv.display.NativeVideoBridge;
import com.ocriscv.display.PacketScreenT4Clipboard;
import com.ocriscv.display.PacketScreenT4Input;
import com.ocriscv.display.PacketScreenT4StreamAck;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4DirectSwapchain;
import com.ocriscv.display.ScreenT4LocalBridge;
import com.ocriscv.display.ScreenT4StreamCodec;
import com.ocriscv.display.VmInputCaptureController;
import com.ocriscv.display.client.AngelicaRenderCompat;
import com.ocriscv.display.client.ScreenT4ClientTexture;
import com.ocriscv.terminal.ItemSmartTerminal;
import com.ocriscv.terminal.PacketSmartTerminalAck;
import com.ocriscv.terminal.PacketSmartTerminalClipboard;
import com.ocriscv.terminal.PacketSmartTerminalControl;
import com.ocriscv.terminal.PacketSmartTerminalFrame;
import com.ocriscv.terminal.PacketSmartTerminalInput;
import com.ocriscv.terminal.PacketSmartTerminalOpen;
import com.ocriscv.terminal.SmartTerminalPackets;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Full-screen wireless Tier 4 TrueColor GUI for the handheld {@link ItemSmartTerminal}.
 *
 * <p>
 * Delivers 1:1 visual, rendering, H.264/Stream V3 decoding, singleplayer zero-copy swapchain,
 * clipboard paste, toolbar ({@code Paste}, {@code Mode}, {@code Resolution}, {@code Capture},
 * {@code C+A+D}, {@code Filter}, {@code Close}), and Modern VM Input Capture / Passthrough parity
 * with {@link com.ocriscv.display.client.GuiScreenT4} (including all 8 anti-trap safeguards).
 *
 * <p>
 * Strictly client-only ({@code @SideOnly(Side.CLIENT)}).
 */
@SideOnly(Side.CLIENT)
public class GuiSmartTerminal extends GuiScreen {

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

    private final int sessionId;
    private final UUID targetUuid;
    private final byte bindMode;
    private final int boundDim;
    private int boundX;
    private int boundY;
    private int boundZ;
    private int maxRange;
    private boolean localDirectEligible;
    private boolean serverLocalDirectActive;
    private boolean vmActive;
    private boolean pixelModeActive;
    private String title;
    private boolean closedByServer;

    private final ScreenT4Buffer localBuffer;
    private final ScreenT4ClientTexture clientTexture = new ScreenT4ClientTexture();
    private final ScreenT4StreamCodec.FrameReassembler reassembler = new ScreenT4StreamCodec.FrameReassembler();
    private final AngelicaRenderCompat.SavedRenderState savedState = new AngelicaRenderCompat.SavedRenderState();
    private final VmInputCaptureController captureController = new VmInputCaptureController(
        OcRiscVConfig.vmInputReleaseKey);

    private int viewX;
    private int viewY;
    private int viewW;
    private int viewH;

    private int lastSentPx = -1;
    private int lastSentPy = -1;
    private int heldButtonsMask;
    private final boolean[] heldKeys = new boolean[256];
    private long showClipboardTooLargeUntilMs;
    private long lastPasteMs;
    private String toastMessage;
    private long toastUntilMs;
    private boolean initialSyncRequested;

    private GuiButton btnPaste;
    private GuiButton btnDisplayMode;
    private GuiButton btnResolution;
    private GuiButton btnCapture;
    private GuiButton btnCad;
    private GuiButton btnFilter;
    private GuiButton btnClose;

    public GuiSmartTerminal(PacketSmartTerminalOpen openPacket) {
        this.sessionId = openPacket.getSessionId();
        this.targetUuid = openPacket.getTargetUuid();
        this.bindMode = openPacket.getBindMode();
        this.boundDim = openPacket.getBoundDim();
        this.boundX = openPacket.getBoundX();
        this.boundY = openPacket.getBoundY();
        this.boundZ = openPacket.getBoundZ();
        this.maxRange = openPacket.getMaxRange();
        this.localDirectEligible = openPacket.isLocalDirect();
        this.vmActive = openPacket.isVmActive();
        this.pixelModeActive = openPacket.isPixelModeActive();
        this.title = openPacket.getTitle();

        int initW = ScreenT4Buffer.isValidResolution(openPacket.getWidth(), openPacket.getHeight())
            ? openPacket.getWidth()
            : ScreenT4Buffer.DEFAULT_WIDTH;
        int initH = ScreenT4Buffer.isValidResolution(openPacket.getWidth(), openPacket.getHeight())
            ? openPacket.getHeight()
            : ScreenT4Buffer.DEFAULT_HEIGHT;
        this.localBuffer = new ScreenT4Buffer(initW, initH);
        this.localBuffer.setDisplayMode(openPacket.getDisplayMode());
        this.reassembler.setPreferDirectRgbaForH264(true);
    }

    public int getSessionId() {
        return sessionId;
    }

    public boolean isInputCaptured() {
        return captureController.isCaptured();
    }

    public void markClosedByServer() {
        this.closedByServer = true;
    }

    public void applyOpenStateUpdate(PacketSmartTerminalOpen pkt) {
        if (pkt == null) {
            return;
        }
        this.boundX = pkt.getBoundX();
        this.boundY = pkt.getBoundY();
        this.boundZ = pkt.getBoundZ();
        this.maxRange = pkt.getMaxRange();
        this.localDirectEligible = pkt.isLocalDirect();
        this.vmActive = pkt.isVmActive();
        this.pixelModeActive = pkt.isPixelModeActive();
        if (pkt.getTitle() != null && !pkt.getTitle()
            .isEmpty()) {
            this.title = pkt.getTitle();
        }
        if (ScreenT4Buffer.isValidResolution(pkt.getWidth(), pkt.getHeight())) {
            this.localBuffer.setResolution(pkt.getWidth(), pkt.getHeight());
        }
        this.localBuffer.setDisplayMode(pkt.getDisplayMode());
    }

    public void applyFramePacket(PacketSmartTerminalFrame pkt, long nowNanos) {
        if (pkt == null || pkt.getSessionId() != this.sessionId) {
            return;
        }
        this.serverLocalDirectActive = pkt.isLocalDirectActive();
        this.vmActive = pkt.isVmActive();
        this.pixelModeActive = pkt.isPixelModeActive();
        this.localBuffer.setDisplayMode(pkt.getDisplayMode());

        if (pkt.isHeartbeatOnly()) {
            if (ScreenT4Buffer.isValidResolution(pkt.getWidth(), pkt.getHeight())) {
                this.localBuffer.ensurePixelDimensions(pkt.getWidth(), pkt.getHeight());
            }
            return;
        }

        ScreenT4StreamCodec.ReassemblyOutcome outcome = this.reassembler.onChunk(
            this.localBuffer,
            pkt.getStreamEpoch(),
            pkt.getFrameSeq(),
            pkt.getWidth(),
            pkt.getHeight(),
            pkt.getChunkIdx(),
            pkt.getChunkCount(),
            pkt.getFlags(),
            pkt.getPayload(),
            nowNanos);

        if (outcome.action == ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME) {
            sendStreamAck(outcome.streamEpoch, outcome.frameSeq, false);
        } else if (outcome.action == ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME) {
            sendStreamAck(outcome.streamEpoch, outcome.frameSeq, true);
        }
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    private ScreenT4DirectSwapchain getActiveLocalSwapchain() {
        if (!this.localDirectEligible || OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer) {
            return null;
        }
        Minecraft m = this.mc != null ? this.mc : Minecraft.getMinecraft();
        if (m == null || !m.isSingleplayer()) {
            return null;
        }
        ScreenT4DirectSwapchain sc;
        if (this.bindMode == ItemSmartTerminal.BIND_MODE_RACK_SERVER) {
            sc = ScreenT4LocalBridge.getByUuid(this.targetUuid);
        } else if (this.bindMode == ItemSmartTerminal.BIND_MODE_PHYSICAL_T4) {
            sc = ScreenT4LocalBridge.get(this.boundDim, this.boundX, this.boundY, this.boundZ);
        } else {
            sc = null;
        }
        return (sc != null && sc.isActive()) ? sc : null;
    }

    private static byte buildClientCodecFlags() {
        byte flags = (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_GUI_OPEN);
        if (NativeVideoBridge.isH264Available() && !OcRiscVConfig.SCREEN_T4_CODEC_STREAM_V3
            .equalsIgnoreCase(OcRiscVConfig.screenT4VideoCodec)) {
            flags |= PacketScreenT4StreamAck.FLAG_CODEC_H264;
        }
        return flags;
    }

    private void sendStreamAck(int epoch, int lastAppliedSeq, boolean wantKeyframe) {
        if (this.closedByServer) {
            return;
        }
        byte flags = buildClientCodecFlags();
        if (wantKeyframe) {
            flags |= PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME;
        }
        SmartTerminalPackets.getChannel()
            .sendToServer(new PacketSmartTerminalAck(this.sessionId, epoch, lastAppliedSeq, flags, 0));
    }

    public void forceReleaseCapture() {
        int prevButtons = captureController.getHeldButtonsMask() | heldButtonsMask;
        if (captureController.isCaptured()) {
            releaseCapture(null, prevButtons);
        } else {
            ensureMouseNotStuckGrabbed();
        }
    }

    @Override
    public void initGui() {
        super.initGui();
        // Anti-Trap #7: window resize / initGui re-entry releases capture cleanly.
        if (captureController.isCaptured()) {
            recomputeViewport();
            releaseCapture(null, captureController.getHeldButtonsMask() | heldButtonsMask);
        } else {
            ensureMouseNotStuckGrabbed();
        }
        captureController.setReleaseModeFromConfig(OcRiscVConfig.vmInputReleaseKey);
        captureController.clearSuppressedKeyUps();
        captureController.seedVmActiveState(this.vmActive);

        Keyboard.enableRepeatEvents(true);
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

        if (!this.initialSyncRequested) {
            this.initialSyncRequested = true;
            boolean direct = getActiveLocalSwapchain() != null;
            sendStreamAck(0, 0, !direct);
        }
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
        } catch (Throwable ignored) {}
    }

    private void enterCapture(double seedFbX, double seedFbY) {
        recomputeViewport();
        int fbW = Math.max(1, this.localBuffer.getWidth());
        int fbH = Math.max(1, this.localBuffer.getHeight());
        captureController.setReleaseModeFromConfig(OcRiscVConfig.vmInputReleaseKey);
        captureController.enterCapture(seedFbX, seedFbY, fbW, fbH, System.currentTimeMillis());

        if (!FML_NO_GRAB && Mouse.isCreated()) {
            Mouse.setGrabbed(true);
            while (Mouse.next()) {
                // discard post-grab warp events
            }
            Mouse.getDX();
            Mouse.getDY();
        }

        if (btnCapture != null) {
            btnCapture.displayString = captureButtonLabel();
        }
        sendGrabbedPointerMove(fbW, fbH, true);
        showToast(
            trFormat(
                "gui.ocriscv.screen_t4.toast_captured",
                "Input captured - press %s to release",
                releaseHintLabel()));
    }

    private void releaseCapture(String toastText, int priorButtonsMask) {
        int fbW = Math.max(1, this.localBuffer.getWidth());
        int fbH = Math.max(1, this.localBuffer.getHeight());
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
        } catch (Throwable ignored) {}

        int combinedButtons = (priorButtonsMask | heldButtonsMask) & VmInputCaptureController.ALL_MOUSE_BUTTONS_MASK;
        heldButtonsMask = 0;
        Arrays.fill(heldKeys, false);

        if (!this.closedByServer) {
            if (combinedButtons != 0) {
                int upX = Math.max(0, Math.min(fbW - 1, rx));
                int upY = Math.max(0, Math.min(fbH - 1, ry));
                for (int btn = 0; btn < VmInputCaptureController.MAX_MOUSE_BUTTONS; btn++) {
                    if ((combinedButtons & (1 << btn)) != 0) {
                        SmartTerminalPackets.getChannel()
                            .sendToServer(
                                PacketSmartTerminalInput.mouseButton(this.sessionId, false, upX, upY, btn, 0));
                    }
                }
            }
            SmartTerminalPackets.getChannel()
                .sendToServer(PacketSmartTerminalInput.releaseAll(this.sessionId));
        }

        if (btnCapture != null) {
            btnCapture.displayString = captureButtonLabel();
        }
        if (toastText != null) {
            showToast(toastText);
        }
    }

    private boolean checkAntiTrapConditions() {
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
            releaseCapture(tr("gui.ocriscv.screen_t4.toast_focus_lost", "Input released (window unfocused)"), prevButtons);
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
                releaseCapture(tr("gui.ocriscv.screen_t4.toast_released", "Input released"), prevButtons);
                return true;
            }
        }
        boolean wasCaptured = captureController.isCaptured();
        if (captureController.checkVmActiveState(this.vmActive) && wasCaptured) {
            releaseCapture(
                tr("gui.ocriscv.screen_t4.toast_vm_disconnected", "Input released (VM stopped / disconnected)"),
                prevButtons);
            return true;
        }
        return false;
    }

    private void releaseAllHeldKeys() {
        for (int key = 1; key < heldKeys.length; key++) {
            if (heldKeys[key]) {
                heldKeys[key] = false;
                if (!this.closedByServer) {
                    SmartTerminalPackets.getChannel()
                        .sendToServer(PacketSmartTerminalInput.keyEvent(this.sessionId, false, key, '\0', 0));
                }
            }
        }
    }

    @Override
    public void onGuiClosed() {
        Keyboard.enableRepeatEvents(false);
        int prevButtons = captureController.getHeldButtonsMask() | heldButtonsMask;
        if (captureController.isCaptured()) {
            releaseCapture(null, prevButtons);
        }
        // Anti-Trap #3: defensive ungrab even if state already transitioned.
        ensureMouseNotStuckGrabbed();
        captureController.clearSuppressedKeyUps();
        releaseAllHeldKeys();
        if (!this.closedByServer) {
            if (heldButtonsMask != 0) {
                int rx = Math.max(0, lastSentPx);
                int ry = Math.max(0, lastSentPy);
                for (int btn = 0; btn < VmInputCaptureController.MAX_MOUSE_BUTTONS; btn++) {
                    if ((heldButtonsMask & (1 << btn)) != 0) {
                        SmartTerminalPackets.getChannel()
                            .sendToServer(PacketSmartTerminalInput.mouseButton(this.sessionId, false, rx, ry, btn, 0));
                    }
                }
                heldButtonsMask = 0;
            }
            SmartTerminalPackets.getChannel()
                .sendToServer(PacketSmartTerminalInput.releaseAll(this.sessionId));
            SmartTerminalPackets.getChannel()
                .sendToServer(PacketSmartTerminalControl.close(this.sessionId));
        } else {
            heldButtonsMask = 0;
        }
        this.reassembler.close();
        this.clientTexture.dispose();
        super.onGuiClosed();
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        if (this.mc == null || this.mc.thePlayer == null || this.mc.theWorld == null) {
            if (this.mc != null) {
                this.mc.displayGuiScreen(null);
            }
            return;
        }
        checkAntiTrapConditions();

        if (getActiveLocalSwapchain() == null && !this.serverLocalDirectActive) {
            ScreenT4StreamCodec.ReassemblyOutcome timeout = this.reassembler.checkIncompleteTimeout(System.nanoTime());
            if (timeout.action == ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME) {
                sendStreamAck(timeout.streamEpoch, timeout.frameSeq, true);
            }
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
    }

    // -------------------------------------------------------------------------
    // Labels & Layout
    // -------------------------------------------------------------------------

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
        return clientTexture.isSmoothFilter() ? tr("gui.ocriscv.screen_t4.filter_smooth", "Filter: Smooth")
            : tr("gui.ocriscv.screen_t4.filter_crisp", "Filter: Crisp");
    }

    private String displayModeLabel() {
        int mode = this.localBuffer.getDisplayMode();
        if (mode == ScreenT4Buffer.MODE_TEXT) {
            return tr("gui.ocriscv.screen_t4.mode_text", "Mode: Text");
        }
        if (mode == ScreenT4Buffer.MODE_PIXEL) {
            return tr("gui.ocriscv.screen_t4.mode_pixel", "Mode: Pixel");
        }
        return tr("gui.ocriscv.screen_t4.mode_auto", "Mode: Auto");
    }

    private String resolutionLabel() {
        return this.localBuffer.getWidth() + "x" + this.localBuffer.getHeight();
    }

    private void recomputeViewport() {
        int fbW = Math.max(1, this.localBuffer.getWidth());
        int fbH = Math.max(1, this.localBuffer.getHeight());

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

    // -------------------------------------------------------------------------
    // Toolbar Actions & Clipboard Paste
    // -------------------------------------------------------------------------

    @Override
    protected void actionPerformed(GuiButton button) {
        if (button == null || !button.enabled || captureController.isCaptured()) {
            return;
        }
        if (button.id == BTN_CLOSE) {
            this.mc.displayGuiScreen(null);
        } else if (button.id == BTN_CAPTURE) {
            int seedX = (lastSentPx >= 0) ? lastSentPx : (this.localBuffer.getWidth() / 2);
            int seedY = (lastSentPy >= 0) ? lastSentPy : (this.localBuffer.getHeight() / 2);
            enterCapture(seedX, seedY);
            captureController.markSuppressedMouseUp(0);
        } else if (button.id == BTN_CAD) {
            SmartTerminalPackets.getChannel()
                .sendToServer(PacketSmartTerminalControl.ctrlAltDel(this.sessionId));
            showToast(tr("gui.ocriscv.screen_t4.toast_cad_sent", "Sent Ctrl+Alt+Del"));
        } else if (button.id == BTN_FILTER) {
            clientTexture.setSmoothFilter(!clientTexture.isSmoothFilter());
            btnFilter.displayString = filterLabel();
        } else if (button.id == BTN_DISPLAY_MODE) {
            int curMode = this.localBuffer.getDisplayMode();
            int nextMode;
            if (curMode == ScreenT4Buffer.MODE_AUTO) {
                nextMode = ScreenT4Buffer.MODE_TEXT;
            } else if (curMode == ScreenT4Buffer.MODE_TEXT) {
                nextMode = ScreenT4Buffer.MODE_PIXEL;
            } else {
                nextMode = ScreenT4Buffer.MODE_AUTO;
            }
            this.localBuffer.setDisplayMode(nextMode);
            btnDisplayMode.displayString = displayModeLabel();
            SmartTerminalPackets.getChannel()
                .sendToServer(PacketSmartTerminalControl.setMode(this.sessionId, nextMode));
        } else if (button.id == BTN_RESOLUTION) {
            cycleResolution();
        } else if (button.id == BTN_PASTE) {
            triggerHostClipboardPaste();
        }
    }

    private void cycleResolution() {
        int[][] presets = ScreenT4Buffer.PRESETS;
        int curW = this.localBuffer.getWidth();
        int curH = this.localBuffer.getHeight();
        int matched = -1;
        for (int i = 0; i < presets.length; i++) {
            if (presets[i][0] == curW && presets[i][1] == curH) {
                matched = i;
                break;
            }
        }
        int nextIdx = (matched < 0 || matched + 1 >= presets.length) ? 0 : (matched + 1);
        int[] next = presets[nextIdx];
        SmartTerminalPackets.getChannel()
            .sendToServer(PacketSmartTerminalControl.setResolution(this.sessionId, next[0], next[1]));
    }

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

    private void triggerHostClipboardPaste() {
        long now = System.currentTimeMillis();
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
            SmartTerminalPackets.getChannel()
                .sendToServer(
                    new PacketSmartTerminalClipboard(this.sessionId, chunks.get(i), i == 0, i == total - 1));
        }
    }

    // -------------------------------------------------------------------------
    // Input Dispatch (Captured Grabbed Mouse + Full Keyboard Passthrough)
    // -------------------------------------------------------------------------

    @Override
    public void handleInput() {
        checkAntiTrapConditions();

        if (Mouse.isCreated()) {
            if (captureController.isCaptured()) {
                drainGrabbedMouseEvents();
            } else {
                while (Mouse.next()) {
                    if (captureController.isCaptured()) {
                        drainGrabbedMouseEvents();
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
            true,
            Minecraft.isRunningOnMac,
            getOcClipboardPasteKeyCode());

        if (action == VmInputCaptureController.Action.RELEASE_CAPTURE) {
            releaseCapture(tr("gui.ocriscv.screen_t4.toast_released", "Input released"), prevButtons);
            return;
        }
        if (action == VmInputCaptureController.Action.ENTER_CAPTURE) {
            int seedX = (lastSentPx >= 0) ? lastSentPx : (this.localBuffer.getWidth() / 2);
            int seedY = (lastSentPy >= 0) ? lastSentPy : (this.localBuffer.getHeight() / 2);
            enterCapture(seedX, seedY);
            return;
        }
        if (action == VmInputCaptureController.Action.CLOSE_GUI) {
            if (this.mc != null) {
                this.mc.displayGuiScreen(null);
            }
            return;
        }
        if (action == VmInputCaptureController.Action.HOST_PASTE) {
            triggerHostClipboardPaste();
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

        if (key > 0 || (pressed && typed != '\0')) {
            if (key > 0 && key < heldKeys.length) {
                heldKeys[key] = pressed;
            }
            SmartTerminalPackets.getChannel()
                .sendToServer(PacketSmartTerminalInput.keyEvent(this.sessionId, pressed, key, typed, mods));
        }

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

    private boolean isInsideViewport(int mouseX, int mouseY) {
        return mouseX >= viewX && mouseX < viewX + viewW && mouseY >= viewY && mouseY < viewY + viewH;
    }

    private int mapMouseXToPixel(int mouseX) {
        int fbW = Math.max(1, this.localBuffer.getWidth());
        if (viewW <= 1) {
            return 0;
        }
        int rel = mouseX - viewX;
        int px = (int) (((long) rel * fbW) / viewW);
        return Math.max(0, Math.min(fbW - 1, px));
    }

    private int mapMouseYToPixel(int mouseY) {
        int fbH = Math.max(1, this.localBuffer.getHeight());
        if (viewH <= 1) {
            return 0;
        }
        int rel = mouseY - viewY;
        int py = (int) (((long) rel * fbH) / viewH);
        return Math.max(0, Math.min(fbH - 1, py));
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

    private void sendGrabbedPointerMove(int fbW, int fbH, boolean force) {
        int px = captureController.getGrabPixelX(fbW);
        int py = captureController.getGrabPixelY(fbH);
        if (!force && px == lastSentPx && py == lastSentPy) {
            return;
        }
        lastSentPx = px;
        lastSentPy = py;
        int heldBtn = primaryHeldButton();
        int heldBtnPlusOne = heldBtn >= 0 ? (heldBtn + 1) : 0;
        SmartTerminalPackets.getChannel()
            .sendToServer(
                PacketSmartTerminalInput.mouseMove(this.sessionId, px, py, heldBtnPlusOne, computeModifiers()));
    }

    private void drainGrabbedMouseEvents() {
        if (!captureController.isCaptured() || this.mc == null || !Mouse.isCreated()) {
            return;
        }
        if (checkAntiTrapConditions()) {
            return;
        }
        int fbW = Math.max(1, this.localBuffer.getWidth());
        int fbH = Math.max(1, this.localBuffer.getHeight());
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
                    sendGrabbedPointerMove(fbW, fbH, false);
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
                    SmartTerminalPackets.getChannel()
                        .sendToServer(
                            PacketSmartTerminalInput.mouseButton(this.sessionId, down, px, py, btn, computeModifiers()));
                }
            }
            int dWheel = Mouse.getEventDWheel();
            if (dWheel != 0) {
                int px = captureController.getGrabPixelX(fbW);
                int py = captureController.getGrabPixelY(fbH);
                int delta = dWheel > 0 ? 1 : -1;
                SmartTerminalPackets.getChannel()
                    .sendToServer(PacketSmartTerminalInput.mouseScroll(this.sessionId, px, py, delta, computeModifiers()));
            }
        }
        int accDx = Mouse.getDX();
        int accDy = Mouse.getDY();
        if (!sawEventDelta && (accDx != 0 || accDy != 0)) {
            if (captureController
                .applyGrabDelta(accDx, accDy, fbW, fbH, viewDisplayW, viewDisplayH, sensitivity, nowMs)) {
                sendGrabbedPointerMove(fbW, fbH, false);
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
        int dWheel = Mouse.getEventDWheel();
        if (dWheel != 0) {
            int mouseX = Mouse.getEventX() * this.width / Math.max(1, this.mc.displayWidth);
            int mouseY = this.height - Mouse.getEventY() * this.height / Math.max(1, this.mc.displayHeight) - 1;
            if (isInsideViewport(mouseX, mouseY)) {
                int px = mapMouseXToPixel(mouseX);
                int py = mapMouseYToPixel(mouseY);
                int delta = dWheel > 0 ? 1 : -1;
                SmartTerminalPackets.getChannel()
                    .sendToServer(PacketSmartTerminalInput.mouseScroll(this.sessionId, px, py, delta, computeModifiers()));
            }
        }
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) {
        if (captureController.isCaptured()) {
            return;
        }
        super.mouseClicked(mouseX, mouseY, mouseButton);
        if (mouseY < TOP_BAR_H || !isInsideViewport(mouseX, mouseY)) {
            return;
        }
        int mods = computeModifiers();
        boolean alt = (mods & PacketScreenT4Input.MOD_ALT) != 0;
        int ocKey = getOcClipboardPasteKeyCode();
        if (ocKey < 0 && mouseButton == ocKey + 100) {
            triggerHostClipboardPaste();
            return;
        }
        if (captureController.shouldMiddleClickPaste(mouseButton, alt)) {
            triggerHostClipboardPaste();
            return;
        }
        int px = mapMouseXToPixel(mouseX);
        int py = mapMouseYToPixel(mouseY);
        if (OcRiscVConfig.vmInputAutoCaptureOnClick && mouseButton == 0) {
            enterCapture(px, py);
            captureController.markSuppressedMouseUp(0);
            return;
        }
        if (VmInputCaptureController.isMouseButtonSupported(mouseButton)) {
            heldButtonsMask |= (1 << mouseButton);
            captureController.onMouseButton(mouseButton, true);
            lastSentPx = px;
            lastSentPy = py;
            SmartTerminalPackets.getChannel()
                .sendToServer(PacketSmartTerminalInput.mouseButton(this.sessionId, true, px, py, mouseButton, mods));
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
        if (VmInputCaptureController.isMouseButtonSupported(state) && (heldButtonsMask & (1 << state)) != 0) {
            int px = mapMouseXToPixel(mouseX);
            int py = mapMouseYToPixel(mouseY);
            heldButtonsMask &= ~(1 << state);
            captureController.onMouseButton(state, false);
            SmartTerminalPackets.getChannel()
                .sendToServer(
                    PacketSmartTerminalInput.mouseButton(this.sessionId, false, px, py, state, computeModifiers()));
        }
    }

    private void trackPointerMotion(int mouseX, int mouseY) {
        if (!isInsideViewport(mouseX, mouseY)) {
            return;
        }
        int px = mapMouseXToPixel(mouseX);
        int py = mapMouseYToPixel(mouseY);
        if (px != lastSentPx || py != lastSentPy) {
            lastSentPx = px;
            lastSentPy = py;
            int heldBtn = primaryHeldButton();
            int heldBtnPlusOne = heldBtn >= 0 ? (heldBtn + 1) : 0;
            SmartTerminalPackets.getChannel()
                .sendToServer(
                    PacketSmartTerminalInput.mouseMove(this.sessionId, px, py, heldBtnPlusOne, computeModifiers()));
        }
    }

    // -------------------------------------------------------------------------
    // Rendering (Angelica OpenGL & Vulkan Safe)
    // -------------------------------------------------------------------------

    private boolean syncTextureFromH264IfActive() {
        if (!this.reassembler.isH264DirectActive()) {
            return false;
        }
        boolean dirty = this.reassembler.consumeH264DirectFrameDirty();
        if (dirty || !this.clientTexture.isLastSyncedViaH264() || this.clientTexture.getGlTexId() == 0) {
            int w = this.reassembler.getH264DirectWidth();
            int h = this.reassembler.getH264DirectHeight();
            this.localBuffer.ensurePixelDimensions(w, h);
            return this.clientTexture.uploadRgbaDirect(this.reassembler.getH264RgbaDirect(), w, h, 0, h - 1);
        }
        return this.clientTexture.keepBoundIfH264Synced(false);
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        SmartTerminalClientHandler.drainPendingPackets();
        if (this.closedByServer) {
            return;
        }
        checkAntiTrapConditions();

        // Upload dirty pixels BEFORE GUI quads so Angelica Vulkan stays in one render pass.
        ScreenT4DirectSwapchain directSwap = getActiveLocalSwapchain();
        if (directSwap != null) {
            if (!clientTexture.syncOnlyFromDirectSwapchain(directSwap, this.localBuffer)) {
                clientTexture.syncOnly(this.localBuffer);
            }
        } else if (!syncTextureFromH264IfActive()) {
            clientTexture.syncOnly(this.localBuffer);
        }
        recomputeViewport();

        boolean captured = captureController.isCaptured();
        if (captured) {
            drainGrabbedMouseEvents();
            captured = captureController.isCaptured();
        } else {
            trackPointerMotion(mouseX, mouseY);
        }

        drawRect(0, 0, this.width, this.height, 0xCC090B10);
        drawRect(0, 0, this.width, TOP_BAR_H, 0xFF151922);
        drawHorizontalLine(0, this.width - 1, TOP_BAR_H - 1, captured ? 0xFF2FA8FF : 0xFF333D4F);

        int leftmostBtnX = this.width;
        if (btnPaste != null && btnPaste.xPosition < leftmostBtnX) {
            leftmostBtnX = btnPaste.xPosition;
        }
        int rightLimit = leftmostBtnX - 4;
        long now = System.currentTimeMillis();
        boolean clipboardTooLarge = now < showClipboardTooLargeUntilMs;

        int fbW = this.localBuffer.getWidth();
        int fbH = this.localBuffer.getHeight();
        String baseTitle = (this.title != null && !this.title.isEmpty()) ? this.title
            : tr("gui.ocriscv.smart_terminal.title", "Smart Terminal");
        StringBuilder header = new StringBuilder();
        header.append(baseTitle)
            .append(' ')
            .append(fbW)
            .append('x')
            .append(fbH);
        if (this.mc != null && this.mc.thePlayer != null && this.maxRange > 0) {
            double dx = this.mc.thePlayer.posX - (this.boundX + 0.5D);
            double dy = this.mc.thePlayer.posY - (this.boundY + 0.5D);
            double dz = this.mc.thePlayer.posZ - (this.boundZ + 0.5D);
            int dist = (int) Math.round(Math.sqrt(dx * dx + dy * dy + dz * dz));
            String rangeSuffix = " (" + dist + "m/" + this.maxRange + "m)";
            if (6 + fontRendererObj.getStringWidth(header.toString() + rangeSuffix) <= rightLimit) {
                header.append(rangeSuffix);
            }
        }
        String headerText = header.toString();
        if (6 + fontRendererObj.getStringWidth(headerText) <= rightLimit) {
            fontRendererObj.drawStringWithShadow(headerText, 6, 5, 0xFFDCE6F4);
        } else {
            String compact = "ST " + fbW + "x" + fbH;
            if (6 + fontRendererObj.getStringWidth(compact) <= rightLimit) {
                headerText = compact;
                fontRendererObj.drawStringWithShadow(headerText, 6, 5, 0xFFDCE6F4);
            }
        }

        int badgeX = 6 + fontRendererObj.getStringWidth(headerText) + 6;
        int availW = rightLimit - badgeX;
        String floatingWarning = null;
        if (clipboardTooLarge) {
            String label = tr("gui.ocriscv.screen_t4.clipboard_too_large", "[Clipboard > 64 KB]");
            int badgeW = fontRendererObj.getStringWidth(label) + 8;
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
        } else if (captured) {
            String fullBadge = trFormat(
                "gui.ocriscv.screen_t4.captured_badge",
                "[CAPTURED] Release: %s",
                releaseHintLabel());
            String shortBadge = tr("gui.ocriscv.screen_t4.captured_short", "[CAPTURED]");
            String label = (fontRendererObj.getStringWidth(fullBadge) + 8 <= availW) ? fullBadge : shortBadge;
            int badgeW = fontRendererObj.getStringWidth(label) + 8;
            if (badgeW <= availW) {
                drawRect(badgeX, 2, badgeX + badgeW, 16, 0xFF2FA8FF);
                drawRect(badgeX + 1, 3, badgeX + badgeW - 1, 15, 0xFF10304F);
                fontRendererObj.drawStringWithShadow(label, badgeX + 4, 5, 0xFFEAF6FF);
            }
        }

        // Handheld tablet bezel frame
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

        if (captured && !this.pixelModeActive && fbW > 0 && fbH > 0) {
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
            String tip = tr("gui.ocriscv.screen_t4.cad_tooltip", "Send Ctrl+Alt+Del to VM");
            drawToolbarTooltip(tip, btnCad.xPosition + btnCad.width / 2, TOP_BAR_H + 2);
        }
    }

    private void drawSoftwareReticle(int[] pos) {
        if (pos == null || pos.length < 2) {
            return;
        }
        int cx = pos[0];
        int cy = pos[1];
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
