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
import org.lwjgl.opengl.GL11;

import com.ocriscv.display.PacketScreenT4Clipboard;
import com.ocriscv.display.PacketScreenT4Control;
import com.ocriscv.display.PacketScreenT4Input;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4DirectSwapchain;
import com.ocriscv.display.ScreenT4Packets;
import com.ocriscv.display.TileEntityScreenT4;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Interactive full-screen GUI for {@link TileEntityScreenT4}.
 *
 * <p>
 * Displays the live 24-bit TrueColor framebuffer centered with exact preserved aspect ratio,
 * exposes compact toolbar controls for {@code Mode} ({@code Auto / Text / Pixel}),
 * {@code Resolution} ({@code Auto} or presets up to {@code 1920x1080}), texture filtering, and
 * optional ESC passthrough, validates reach against the full multiblock AABB, and maps mouse
 * movement, clicks, drags, and scroll wheel pixel-accurately to
 * {@code [0, fbWidth-1] x [0, fbHeight-1]}.
 */
@SideOnly(Side.CLIENT)
public class GuiScreenT4 extends GuiScreen {

    private static final int BTN_ESC_MODE = 1;
    private static final int BTN_FILTER = 2;
    private static final int BTN_CLOSE = 3;
    private static final int BTN_DISPLAY_MODE = 4;
    private static final int BTN_RESOLUTION = 5;
    private static final int BTN_PASTE = 6;

    private static final int TOP_BAR_H = 18;
    private static final int MARGIN = 8;
    private static final long PASTE_COOLDOWN_MS = 150L;
    private static final int MAX_CLIPBOARD_UTF8_BYTES = PacketScreenT4Clipboard.MAX_CLIPBOARD_UTF8_BYTES;
    private static final int MAX_CLIPBOARD_CHUNK_BYTES = PacketScreenT4Clipboard.MAX_CHUNK_UTF8_BYTES;

    private static boolean ocClipboardKeyResolved;
    private static KeyBinding ocClipboardKeyBinding;

    private TileEntityScreenT4 screen;
    private final AngelicaRenderCompat.SavedRenderState savedState = new AngelicaRenderCompat.SavedRenderState();
    private ScreenT4ClientTexture clientTexture;

    private int viewX;
    private int viewY;
    private int viewW;
    private int viewH;

    private int lastSentPx = -1;
    private int lastSentPy = -1;
    private int heldButtonsMask;
    private final boolean[] heldKeys = new boolean[256];
    private final boolean[] suppressedPasteKeyUps = new boolean[256];
    private boolean captureEscape;
    private long showKeyboardMissingUntilMs;
    private long showClipboardTooLargeUntilMs;
    private long lastPasteMs;

    private GuiButton btnPaste;
    private GuiButton btnDisplayMode;
    private GuiButton btnResolution;
    private GuiButton btnEscMode;
    private GuiButton btnFilter;
    private GuiButton btnClose;

    public GuiScreenT4(TileEntityScreenT4 screen) {
        this.screen = (screen != null) ? screen.getOrigin() : null;
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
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
        Keyboard.enableRepeatEvents(true);
        TileEntityScreenT4 orig = resolveOrigin();
        if (orig == null) {
            return;
        }
        clientTexture = ScreenT4ClientHandler.getOrCreateTexture(orig);
        recomputeViewport();

        this.buttonList.clear();
        Arrays.fill(suppressedPasteKeyUps, false);
        int closeW = 34;
        int filterW = 62;
        int escW = 68;
        int resW = 66;
        int modeW = 60;
        int pasteW = 36;
        int gap = 2;
        int x = this.width - 4;

        x -= closeW;
        btnClose = new CompactButton(BTN_CLOSE, x, 2, closeW, 14, tr("gui.ocriscv.screen_t4.close", "Close"));
        x -= (gap + filterW);
        btnFilter = new CompactButton(BTN_FILTER, x, 2, filterW, 14, filterLabel());
        x -= (gap + escW);
        btnEscMode = new CompactButton(BTN_ESC_MODE, x, 2, escW, 14, escModeLabel());
        x -= (gap + resW);
        btnResolution = new CompactButton(BTN_RESOLUTION, x, 2, resW, 14, resolutionLabel());
        x -= (gap + modeW);
        btnDisplayMode = new CompactButton(BTN_DISPLAY_MODE, x, 2, modeW, 14, displayModeLabel());
        x -= (gap + pasteW);
        btnPaste = new CompactButton(BTN_PASTE, x, 2, pasteW, 14, tr("gui.ocriscv.screen_t4.paste", "Paste"));

        this.buttonList.add(btnPaste);
        this.buttonList.add(btnDisplayMode);
        this.buttonList.add(btnResolution);
        this.buttonList.add(btnEscMode);
        this.buttonList.add(btnFilter);
        this.buttonList.add(btnClose);

        ScreenT4ClientHandler.setActiveGuiOrigin(orig);
        ScreenT4Packets.getChannel()
            .sendToServer(PacketScreenT4Input.guiState(orig.xCoord, orig.yCoord, orig.zCoord, true));
        ScreenT4ClientHandler.sendStreamAckForOrigin(orig, true, !orig.hasClientReceivedTile());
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
        Arrays.fill(suppressedPasteKeyUps, false);
        TileEntityScreenT4 orig = resolveOrigin();
        releaseAllHeldKeys(orig);
        if (orig != null) {
            if (heldButtonsMask != 0) {
                int rx = Math.max(0, lastSentPx);
                int ry = Math.max(0, lastSentPy);
                for (int btn = 0; btn <= 2; btn++) {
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
    }

    private static String tr(String key, String fallback) {
        String formatted = I18n.format(key);
        return (formatted == null || formatted.equals(key)) ? fallback : formatted;
    }

    private String escModeLabel() {
        return captureEscape ? tr("gui.ocriscv.screen_t4.esc_guest", "ESC -> Guest")
            : tr("gui.ocriscv.screen_t4.esc_close", "ESC: Close");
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
        if (button == null || !button.enabled) {
            return;
        }
        TileEntityScreenT4 orig = resolveOrigin();
        if (button.id == BTN_CLOSE) {
            this.mc.displayGuiScreen(null);
        } else if (button.id == BTN_ESC_MODE) {
            captureEscape = !captureEscape;
            btnEscMode.displayString = escModeLabel();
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
    // Host-to-VM Clipboard Paste (zero-conflict triggers + OC key.clipboardPaste)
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

    private static boolean isKeyboardPasteShortcut(int key, boolean ctrl, boolean shift, boolean alt, boolean meta) {
        if (ctrl && shift && !alt && key == Keyboard.KEY_V) {
            return true;
        }
        if (shift && !ctrl && !alt && key == Keyboard.KEY_INSERT) {
            return true;
        }
        if (Minecraft.isRunningOnMac && meta && !ctrl && !alt && key == Keyboard.KEY_V) {
            return true;
        }
        int ocKey = getOcClipboardPasteKeyCode();
        return ocKey > 0 && key == ocKey;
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
    // Full Keyboard Input (press + release + modifiers + optional ESC capture)
    // -------------------------------------------------------------------------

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
        boolean ctrlShift = ctrl && shift;
        TileEntityScreenT4 orig = resolveOrigin();
        boolean hasKb = (orig != null && orig.hasKeyboard());

        if (key == Keyboard.KEY_ESCAPE && pressed) {
            if (!captureEscape || ctrlShift || !hasKb) {
                this.mc.displayGuiScreen(null);
                return;
            }
        }

        if (!pressed && key > 0 && key < suppressedPasteKeyUps.length && suppressedPasteKeyUps[key]) {
            suppressedPasteKeyUps[key] = false;
            if (this.mc != null) {
                this.mc.func_152348_aa();
            }
            return;
        }

        if (pressed && key > 0 && isKeyboardPasteShortcut(key, ctrl, shift, alt, meta)) {
            if (key < suppressedPasteKeyUps.length) {
                suppressedPasteKeyUps[key] = true;
            }
            if (!repeat && orig != null) {
                triggerHostClipboardPaste(orig);
            }
            if (this.mc != null) {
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

        if (this.mc != null) {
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
    // Pixel-Accurate Mouse Input (move, click, drag, release, scroll wheel)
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

    @Override
    public void handleMouseInput() {
        super.handleMouseInput();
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
        if ((heldButtonsMask & (1 << 0)) != 0) {
            return 0;
        }
        if ((heldButtonsMask & (1 << 1)) != 0) {
            return 1;
        }
        if ((heldButtonsMask & (1 << 2)) != 0) {
            return 2;
        }
        return -1;
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) {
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
        if (mouseButton == 2 && !alt) {
            triggerHostClipboardPaste(orig);
            return;
        }
        if (mouseButton >= 0 && mouseButton <= 2) {
            heldButtonsMask |= (1 << mouseButton);
            int px = mapMouseXToPixel(mouseX);
            int py = mapMouseYToPixel(mouseY);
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
        super.mouseClickMove(mouseX, mouseY, clickedMouseButton, timeSinceLastClick);
        trackPointerMotion(mouseX, mouseY);
    }

    @Override
    protected void mouseMovedOrUp(int mouseX, int mouseY, int state) {
        super.mouseMovedOrUp(mouseX, mouseY, state);
        TileEntityScreenT4 orig = resolveOrigin();
        if (orig != null && state >= 0 && state <= 2 && (heldButtonsMask & (1 << state)) != 0) {
            int px = mapMouseXToPixel(mouseX);
            int py = mapMouseYToPixel(mouseY);
            heldButtonsMask &= ~(1 << state);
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
    // Rendering
    // -------------------------------------------------------------------------

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        ScreenT4ClientHandler.drainPendingTilePackets();
        ScreenT4ClientHandler.drainPendingStreamChunks();
        TileEntityScreenT4 orig = resolveOrigin();
        if (orig == null) {
            return;
        }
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
        trackPointerMotion(mouseX, mouseY);

        // Dark dimmed backdrop
        drawRect(0, 0, this.width, this.height, 0xCC090B10);

        // Slim top status bar
        drawRect(0, 0, this.width, TOP_BAR_H, 0xFF151922);
        drawHorizontalLine(0, this.width - 1, TOP_BAR_H - 1, 0xFF333D4F);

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
        if (isInsideViewport(mouseX, mouseY) && !clipboardTooLarge && !noKeyboard) {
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
        } else if (noKeyboard) {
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
        }

        // Monitor bezel around viewport
        drawRect(viewX - 3, viewY - 3, viewX + viewW + 3, viewY + viewH + 3, 0xFF0A0D12);
        drawHorizontalLine(viewX - 2, viewX + viewW + 1, viewY - 2, 0xFF3B475C);
        drawVerticalLine(viewX - 2, viewY - 2, viewY + viewH + 1, 0xFF3B475C);
        drawHorizontalLine(viewX - 2, viewX + viewW + 1, viewY + viewH + 1, 0xFF1A202B);
        drawVerticalLine(viewX + viewW + 1, viewY - 2, viewY + viewH + 1, 0xFF1A202B);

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

        super.drawScreen(mouseX, mouseY, partialTicks);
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
        }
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
            boolean hovered = mouseX >= this.xPosition && mouseY >= this.yPosition
                && mouseX < this.xPosition + this.width
                && mouseY < this.yPosition + this.height;
            this.field_146123_n = hovered;

            int bgTop = hovered ? 0xFF365475 : 0xFF28303E;
            int bgBot = hovered ? 0xFF273D58 : 0xFF1E242F;
            int border = hovered ? 0xFF6698CC : 0xFF424E63;
            int textColor = hovered ? 0xFFFFFFFF : 0xFFDCE5F0;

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
