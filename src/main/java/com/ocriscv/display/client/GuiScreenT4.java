package com.ocriscv.display.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.renderer.Tessellator;

import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.GL11;

import com.ocriscv.display.PacketScreenT4Input;
import com.ocriscv.display.PacketScreenT4SyncRequest;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4Packets;
import com.ocriscv.display.TileEntityScreenT4;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Interactive full-screen GUI for {@link TileEntityScreenT4}.
 *
 * <p>
 * Displays the live 24-bit TrueColor framebuffer centered with preserved aspect ratio, captures
 * full keyboard press/release events (including optional ESC passthrough for Linux/vim/tmux, with
 * {@code Ctrl+Shift+Esc} or the top-right {@code Close} button always exiting cleanly), and maps
 * mouse pointer movement, clicks, drags, and scroll wheel pixel-accurately to
 * {@code [0, fbWidth-1] x [0, fbHeight-1]}.
 */
@SideOnly(Side.CLIENT)
public class GuiScreenT4 extends GuiScreen {

    private static final int BTN_ESC_MODE = 1;
    private static final int BTN_FILTER = 2;
    private static final int BTN_CLOSE = 3;

    private static final int TOP_BAR_H = 18;
    private static final int MARGIN = 8;

    private final TileEntityScreenT4 screen;
    private final AngelicaRenderCompat.SavedRenderState savedState = new AngelicaRenderCompat.SavedRenderState();
    private ScreenT4ClientTexture clientTexture;

    private int viewX;
    private int viewY;
    private int viewW;
    private int viewH;

    private int lastSentPx = -1;
    private int lastSentPy = -1;
    private int activeMouseButton = -1;
    private boolean captureEscape;

    private GuiButton btnEscMode;
    private GuiButton btnFilter;
    private GuiButton btnClose;

    public GuiScreenT4(TileEntityScreenT4 screen) {
        this.screen = screen;
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    @Override
    public void initGui() {
        super.initGui();
        Keyboard.enableRepeatEvents(true);
        clientTexture = ScreenT4ClientHandler.getOrCreateTexture(screen);
        recomputeViewport();

        this.buttonList.clear();
        int closeW = 42;
        int filterW = 72;
        int escW = 86;
        int right = this.width - 4;

        btnClose = new CompactButton(BTN_CLOSE, right - closeW, 2, closeW, 14, "Close");
        btnFilter = new CompactButton(BTN_FILTER, right - closeW - 4 - filterW, 2, filterW, 14, filterLabel());
        btnEscMode = new CompactButton(
            BTN_ESC_MODE,
            right - closeW - 4 - filterW - 4 - escW,
            2,
            escW,
            14,
            escModeLabel());

        this.buttonList.add(btnEscMode);
        this.buttonList.add(btnFilter);
        this.buttonList.add(btnClose);

        ScreenT4Packets.getChannel()
            .sendToServer(PacketScreenT4Input.guiState(screen.xCoord, screen.yCoord, screen.zCoord, true));
        ScreenT4Packets.getChannel()
            .sendToServer(new PacketScreenT4SyncRequest(screen.xCoord, screen.yCoord, screen.zCoord, true));
    }

    @Override
    public void onGuiClosed() {
        Keyboard.enableRepeatEvents(false);
        ScreenT4Packets.getChannel()
            .sendToServer(PacketScreenT4Input.guiState(screen.xCoord, screen.yCoord, screen.zCoord, false));
        super.onGuiClosed();
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        if (screen == null || screen.isInvalid() || mc == null || mc.thePlayer == null) {
            if (mc != null) {
                mc.displayGuiScreen(null);
            }
            return;
        }
        double distSq = mc.thePlayer.getDistanceSq(screen.xCoord + 0.5D, screen.yCoord + 0.5D, screen.zCoord + 0.5D);
        if (distSq > PacketScreenT4Input.MAX_INPUT_DIST_SQ) {
            mc.displayGuiScreen(null);
            return;
        }
        recomputeViewport();
    }

    private String escModeLabel() {
        return captureEscape ? "ESC -> Guest" : "ESC: Close";
    }

    private String filterLabel() {
        boolean smooth = clientTexture != null && clientTexture.isSmoothFilter();
        return smooth ? "Filter: Smooth" : "Filter: Crisp";
    }

    private void recomputeViewport() {
        ScreenT4Buffer buf = screen.getBuffer();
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

        int mods = computeModifiers();
        boolean ctrlShift = (mods & PacketScreenT4Input.MOD_CTRL) != 0 && (mods & PacketScreenT4Input.MOD_SHIFT) != 0;

        if (key == Keyboard.KEY_ESCAPE && pressed) {
            if (!captureEscape || ctrlShift) {
                this.mc.displayGuiScreen(null);
                return;
            }
        }

        if (key > 0 || (pressed && typed != '\0')) {
            ScreenT4Packets.getChannel()
                .sendToServer(
                    PacketScreenT4Input
                        .keyEvent(screen.xCoord, screen.yCoord, screen.zCoord, pressed, key, typed, mods));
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
        int fbW = Math.max(
            1,
            screen.getBuffer()
                .getWidth());
        if (viewW <= 1) {
            return 0;
        }
        int rel = mouseX - viewX;
        int px = (int) (((long) rel * fbW) / viewW);
        return Math.max(0, Math.min(fbW - 1, px));
    }

    private int mapMouseYToPixel(int mouseY) {
        int fbH = Math.max(
            1,
            screen.getBuffer()
                .getHeight());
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
        int dWheel = Mouse.getEventDWheel();
        if (dWheel != 0) {
            int mouseX = Mouse.getEventX() * this.width / Math.max(1, this.mc.displayWidth);
            int mouseY = this.height - Mouse.getEventY() * this.height / Math.max(1, this.mc.displayHeight) - 1;
            if (isInsideViewport(mouseX, mouseY)) {
                int px = mapMouseXToPixel(mouseX);
                int py = mapMouseYToPixel(mouseY);
                int delta = dWheel > 0 ? 1 : -1;
                ScreenT4Packets.getChannel()
                    .sendToServer(
                        PacketScreenT4Input.mouseScroll(screen.xCoord, screen.yCoord, screen.zCoord, px, py, delta));
            }
        }
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) {
        super.mouseClicked(mouseX, mouseY, mouseButton);
        if (mouseY < TOP_BAR_H) {
            return;
        }
        if (isInsideViewport(mouseX, mouseY) && mouseButton >= 0 && mouseButton <= 2) {
            activeMouseButton = mouseButton;
            int px = mapMouseXToPixel(mouseX);
            int py = mapMouseYToPixel(mouseY);
            lastSentPx = px;
            lastSentPy = py;
            ScreenT4Packets.getChannel()
                .sendToServer(
                    PacketScreenT4Input
                        .mouseButton(screen.xCoord, screen.yCoord, screen.zCoord, true, px, py, mouseButton));
        }
    }

    @Override
    protected void mouseMovedOrUp(int mouseX, int mouseY, int state) {
        super.mouseMovedOrUp(mouseX, mouseY, state);
        if (state >= 0 && state <= 2 && activeMouseButton == state) {
            int px = mapMouseXToPixel(mouseX);
            int py = mapMouseYToPixel(mouseY);
            activeMouseButton = -1;
            ScreenT4Packets.getChannel()
                .sendToServer(
                    PacketScreenT4Input.mouseButton(screen.xCoord, screen.yCoord, screen.zCoord, false, px, py, state));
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
            int heldBtnPlusOne = activeMouseButton >= 0 ? (activeMouseButton + 1) : 0;
            ScreenT4Packets.getChannel()
                .sendToServer(
                    PacketScreenT4Input.mouseMove(screen.xCoord, screen.yCoord, screen.zCoord, px, py, heldBtnPlusOne));
        }
    }

    // -------------------------------------------------------------------------
    // Rendering
    // -------------------------------------------------------------------------

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        trackPointerMotion(mouseX, mouseY);

        ScreenT4Buffer buf = screen.getBuffer();
        if (clientTexture == null) {
            clientTexture = ScreenT4ClientHandler.getOrCreateTexture(screen);
        }
        // Upload dirty framebuffer tiles BEFORE GUI draw calls so Vulkan keeps all GUI quads in a
        // single contiguous render pass without mid-pass copy splits.
        if (buf != null) {
            clientTexture.syncOnly(buf);
        }

        // Dark dimmed backdrop
        drawRect(0, 0, this.width, this.height, 0xCC090B10);

        // Slim top status bar
        drawRect(0, 0, this.width, TOP_BAR_H, 0xFF151922);
        drawHorizontalLine(0, this.width - 1, TOP_BAR_H - 1, 0xFF333D4F);

        int fbW = buf != null ? buf.getWidth() : 0;
        int fbH = buf != null ? buf.getHeight() : 0;
        String header = "T4 TrueColor  " + fbW + "x" + fbH + " 24bpp";
        if (isInsideViewport(mouseX, mouseY)) {
            header = header + "  [" + mapMouseXToPixel(mouseX) + ", " + mapMouseYToPixel(mouseY) + "]";
        }
        if (captureEscape) {
            header = header + "  (Ctrl+Shift+Esc to exit)";
        }
        fontRendererObj.drawStringWithShadow(header, 6, 5, 0xFFDCE6F4);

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
