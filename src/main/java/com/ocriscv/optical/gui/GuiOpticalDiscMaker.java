package com.ocriscv.optical.gui;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.StatCollector;

import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import com.ocriscv.optical.ItemOpticalDisc;
import com.ocriscv.optical.OpticalDiscMakerRecipes;
import com.ocriscv.optical.OpticalDiscMakerRecipes.BuiltinPreset;
import com.ocriscv.optical.OpticalDiscMakerRecipes.Format;
import com.ocriscv.optical.OpticalDiscMakerRecipes.IngredientRequirement;
import com.ocriscv.optical.OpticalDiscMakerRecipes.Mode;
import com.ocriscv.optical.OpticalDiscMakerRecipes.RecipeSpec;
import com.ocriscv.optical.TileEntityOpticalDiscMaker;
import com.ocriscv.optical.net.OcRiscVNetwork;
import com.ocriscv.optical.net.PacketDiscMakerAction;
import com.ocriscv.optical.net.PacketDiscMakerSync;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Programmatic dark-industrial GUI for {@link TileEntityOpticalDiscMaker}.
 *
 * <p>
 * Features Format ({@code CD}/{@code DVD}/{@code EVD}) and Mode ({@code ROM}/{@code -R}/{@code -RW})
 * toggles, 3 dedicated material input slots with translucent ghost previews and live green/red
 * {@code have/need} counters, fabrication progress &amp; energy cost bar, {@code [Make]}/{@code [Cancel]}
 * toggle button, OC energy buffer bar, a mouse-wheel scrollable ROM image browser ({@code [Built-in]}
 * Live CDs + server {@code .iso} files with automatic ROM/format switching on click), and a live
 * status readout.
 */
@SideOnly(Side.CLIENT)
public class GuiOpticalDiscMaker extends GuiContainer {

    private static final int BTN_FMT_CD = 1;
    private static final int BTN_FMT_DVD = 2;
    private static final int BTN_FMT_EVD = 3;
    private static final int BTN_MODE_ROM = 4;
    private static final int BTN_MODE_R = 5;
    private static final int BTN_MODE_RW = 6;
    private static final int BTN_MAKE_CANCEL = 7;
    private static final int BTN_SCROLL_UP = 8;
    private static final int BTN_REFRESH = 9;
    private static final int BTN_SCROLL_DOWN = 10;

    private static final int PROGRESS_X = 84;
    private static final int PROGRESS_Y = 45;
    private static final int PROGRESS_W = 62;
    private static final int PROGRESS_H = 10;

    private static final int ENERGY_BAR_X = 10;
    private static final int ENERGY_BAR_Y = 72;
    private static final int ENERGY_BAR_W = 204;
    private static final int ENERGY_BAR_H = 10;

    private static final int IMAGE_LIST_X = 10;
    private static final int IMAGE_LIST_Y = 86;
    private static final int IMAGE_LIST_W = 184;
    private static final int IMAGE_ROW_H = 11;
    private static final int IMAGE_VISIBLE_ROWS = 5;
    private static final int IMAGE_LIST_H = IMAGE_ROW_H * IMAGE_VISIBLE_ROWS;

    private static final int STATUS_Y = 146;

    /**
     * Unified row model for the scrollable ROM image list (3 built-in Live CDs followed by server
     * {@code .iso} entries).
     */
    private static final class ImageRow {

        final String id;
        final String displayName;
        final boolean builtin;
        final long sizeBytes;

        ImageRow(String id, String displayName, boolean builtin, long sizeBytes) {
            this.id = id;
            this.displayName = displayName;
            this.builtin = builtin;
            this.sizeBytes = sizeBytes;
        }
    }

    private final TileEntityOpticalDiscMaker maker;
    private final List<ImageRow> imageRows = new ArrayList<ImageRow>();

    private Format selectedFormat;
    private Mode selectedMode;
    private String selectedImageId;
    private int scrollOffset;
    private String syncedStatus;

    private ToggleButton btnCd;
    private ToggleButton btnDvd;
    private ToggleButton btnEvd;
    private ToggleButton btnRom;
    private ToggleButton btnR;
    private ToggleButton btnRw;
    private ToggleButton btnMakeCancel;
    private ToggleButton btnScrollUp;
    private ToggleButton btnRefresh;
    private ToggleButton btnScrollDown;

    public GuiOpticalDiscMaker(InventoryPlayer playerInv, TileEntityOpticalDiscMaker maker) {
        super(new ContainerOpticalDiscMaker(playerInv, maker));
        this.maker = maker;
        this.xSize = ContainerOpticalDiscMaker.GUI_WIDTH;
        this.ySize = ContainerOpticalDiscMaker.GUI_HEIGHT;
        this.selectedFormat = maker.getSelectedFormat();
        this.selectedMode = maker.getSelectedMode();
        this.selectedImageId = maker.getSelectedImageId();
        this.syncedStatus = maker.getLastStatus();
        rebuildImageRows(null);
    }

    /**
     * Client-only handler invoked via {@code ClientProxy.handleDiscMakerSync(...)} when the server
     * sends an updated {@link PacketDiscMakerSync}.
     */
    public static void handleServerSync(int x, int y, int z, int formatId, int modeId, String imageId, String status,
        List<PacketDiscMakerSync.IsoInfo> isos) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.theWorld != null) {
            TileEntity te = mc.theWorld.getTileEntity(x, y, z);
            if (te instanceof TileEntityOpticalDiscMaker) {
                TileEntityOpticalDiscMaker tile = (TileEntityOpticalDiscMaker) te;
                tile.setClientFormatId(formatId);
                tile.setClientModeId(modeId);
                tile.setClientImageId(imageId);
                if (status != null && !status.isEmpty()) {
                    tile.setClientStatus(status);
                }
            }
        }
        if (mc != null && mc.currentScreen instanceof GuiOpticalDiscMaker) {
            GuiOpticalDiscMaker gui = (GuiOpticalDiscMaker) mc.currentScreen;
            if (gui.maker.xCoord == x && gui.maker.yCoord == y && gui.maker.zCoord == z) {
                gui.applyServerSync(formatId, modeId, imageId, status, isos);
            }
        }
    }

    private void applyServerSync(int formatId, int modeId, String imageId, String status,
        List<PacketDiscMakerSync.IsoInfo> isos) {
        this.selectedFormat = Format.fromId(formatId);
        this.selectedMode = Mode.fromId(modeId);
        this.selectedImageId = imageId != null ? imageId : "";
        rebuildImageRows(isos);

        if (this.selectedMode == Mode.ROM && !this.selectedImageId.isEmpty()
            && findRowIndex(this.selectedImageId) < 0) {
            if (this.selectedFormat == Format.CD && !imageRows.isEmpty()) {
                this.selectedImageId = imageRows.get(0).id;
            } else {
                this.selectedImageId = "";
            }
        }

        int maxScroll = Math.max(0, imageRows.size() - IMAGE_VISIBLE_ROWS);
        if (scrollOffset > maxScroll) {
            scrollOffset = maxScroll;
        }
        if (status != null && !status.isEmpty()) {
            this.syncedStatus = status;
        }
        updateButtonStates();
    }

    private void rebuildImageRows(List<PacketDiscMakerSync.IsoInfo> serverIsos) {
        imageRows.clear();
        List<BuiltinPreset> presets = OpticalDiscMakerRecipes.getBuiltinPresets();
        for (int i = 0; i < presets.size(); i++) {
            BuiltinPreset preset = presets.get(i);
            imageRows.add(new ImageRow(preset.id, preset.displayName, true, 0L));
        }
        if (serverIsos != null) {
            for (int i = 0; i < serverIsos.size(); i++) {
                PacketDiscMakerSync.IsoInfo info = serverIsos.get(i);
                imageRows.add(new ImageRow(info.name, info.name, false, info.sizeBytes));
            }
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public void initGui() {
        super.initGui();
        this.buttonList.clear();

        int left = this.guiLeft;
        int top = this.guiTop;

        btnCd = new ToggleButton(BTN_FMT_CD, left + 10, top + 19, 26, 15, "CD");
        btnDvd = new ToggleButton(BTN_FMT_DVD, left + 38, top + 19, 30, 15, "DVD");
        btnEvd = new ToggleButton(BTN_FMT_EVD, left + 70, top + 19, 30, 15, "EVD");

        btnRom = new ToggleButton(BTN_MODE_ROM, left + 114, top + 19, 32, 15, "ROM");
        btnR = new ToggleButton(BTN_MODE_R, left + 148, top + 19, 30, 15, "-R");
        btnRw = new ToggleButton(BTN_MODE_RW, left + 180, top + 19, 34, 15, "-RW");

        btnMakeCancel = new ToggleButton(
            BTN_MAKE_CANCEL,
            left + 175,
            top + 41,
            39,
            18,
            tr("gui.ocriscv.disc_maker.make", "Make"));

        btnScrollUp = new ToggleButton(BTN_SCROLL_UP, left + 197, top + 86, 17, 17, "^");
        btnRefresh = new ToggleButton(BTN_REFRESH, left + 197, top + 105, 17, 17, "R");
        btnScrollDown = new ToggleButton(BTN_SCROLL_DOWN, left + 197, top + 124, 17, 17, "v");

        this.buttonList.add(btnCd);
        this.buttonList.add(btnDvd);
        this.buttonList.add(btnEvd);
        this.buttonList.add(btnRom);
        this.buttonList.add(btnR);
        this.buttonList.add(btnRw);
        this.buttonList.add(btnMakeCancel);
        this.buttonList.add(btnScrollUp);
        this.buttonList.add(btnRefresh);
        this.buttonList.add(btnScrollDown);

        updateButtonStates();
        sendAction(PacketDiscMakerAction.ACTION_REFRESH);
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        if (maker.isBusy()) {
            this.selectedFormat = maker.getSelectedFormat();
            this.selectedMode = maker.getSelectedMode();
            String teImg = maker.getSelectedImageId();
            if (teImg != null && !teImg.isEmpty()) {
                this.selectedImageId = teImg;
            }
        }
        String teStatus = maker.getLastStatus();
        if (teStatus != null && !teStatus.isEmpty()) {
            syncedStatus = teStatus;
        }
        updateButtonStates();
    }

    private void updateButtonStates() {
        if (btnMakeCancel == null) {
            return;
        }
        boolean busy = maker.isBusy();

        btnCd.active = (selectedFormat == Format.CD);
        btnDvd.active = (selectedFormat == Format.DVD);
        btnEvd.active = (selectedFormat == Format.EVD);
        btnCd.enabled = !busy;
        btnDvd.enabled = !busy;
        btnEvd.enabled = !busy;

        btnRom.active = (selectedMode == Mode.ROM);
        btnR.active = (selectedMode == Mode.R);
        btnRw.active = (selectedMode == Mode.RW);
        btnRom.enabled = !busy;
        btnR.enabled = !busy;
        btnRw.enabled = !busy;

        int maxScroll = Math.max(0, imageRows.size() - IMAGE_VISIBLE_ROWS);
        btnScrollUp.enabled = scrollOffset > 0;
        btnScrollDown.enabled = scrollOffset < maxScroll;
        btnRefresh.enabled = true;

        if (busy) {
            btnMakeCancel.displayString = tr("gui.ocriscv.disc_maker.cancel", "Cancel");
            btnMakeCancel.danger = true;
            btnMakeCancel.active = false;
            btnMakeCancel.enabled = true;
        } else {
            btnMakeCancel.displayString = tr("gui.ocriscv.disc_maker.make", "Make");
            btnMakeCancel.danger = false;
            btnMakeCancel.active = false;
            btnMakeCancel.enabled = canStartCurrentSelection();
        }
    }

    private boolean canStartCurrentSelection() {
        if (maker.getStackInSlot(TileEntityOpticalDiscMaker.SLOT_OUTPUT) != null) {
            return false;
        }
        RecipeSpec recipe = OpticalDiscMakerRecipes.getRecipe(selectedFormat, selectedMode);
        if (recipe == null) {
            return false;
        }
        ItemStack[] inputs = new ItemStack[] { maker.getStackInSlot(0), maker.getStackInSlot(1),
            maker.getStackInSlot(2) };
        if (!OpticalDiscMakerRecipes.hasRequiredInputs(inputs, recipe)) {
            return false;
        }
        double minPower = Math.min(TileEntityOpticalDiscMaker.MIN_START_POWER_CAP, recipe.totalEnergy);
        if (maker.getEnergyStored() < minPower) {
            return false;
        }
        if (selectedMode == Mode.ROM) {
            ImageRow row = getSelectedImageRow();
            if (row == null) {
                return false;
            }
            if (row.builtin) {
                return selectedFormat == Format.CD;
            }
            return row.sizeBytes <= selectedFormat.getCapacityBytes();
        }
        return true;
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (button == null || !button.enabled) {
            return;
        }
        if (button.id == BTN_FMT_CD) {
            onSelectFormat(Format.CD);
        } else if (button.id == BTN_FMT_DVD) {
            onSelectFormat(Format.DVD);
        } else if (button.id == BTN_FMT_EVD) {
            onSelectFormat(Format.EVD);
        } else if (button.id == BTN_MODE_ROM) {
            onSelectMode(Mode.ROM);
        } else if (button.id == BTN_MODE_R) {
            onSelectMode(Mode.R);
        } else if (button.id == BTN_MODE_RW) {
            onSelectMode(Mode.RW);
        } else if (button.id == BTN_MAKE_CANCEL) {
            if (maker.isBusy()) {
                sendAction(PacketDiscMakerAction.ACTION_CANCEL);
            } else {
                sendAction(PacketDiscMakerAction.ACTION_START);
            }
        } else if (button.id == BTN_SCROLL_UP) {
            if (scrollOffset > 0) {
                scrollOffset--;
                updateButtonStates();
            }
        } else if (button.id == BTN_SCROLL_DOWN) {
            int maxScroll = Math.max(0, imageRows.size() - IMAGE_VISIBLE_ROWS);
            if (scrollOffset < maxScroll) {
                scrollOffset++;
                updateButtonStates();
            }
        } else if (button.id == BTN_REFRESH) {
            sendAction(PacketDiscMakerAction.ACTION_REFRESH);
        }
    }

    private void onSelectFormat(Format format) {
        if (maker.isBusy() || format == null) {
            return;
        }
        this.selectedFormat = format;
        // Built-in Live CDs are CD-only; if player switches to DVD/EVD in ROM mode, switch to a
        // fitting server ISO (or clear selection) rather than snapping back to CD.
        if (this.selectedMode == Mode.ROM && format != Format.CD
            && OpticalDiscMakerRecipes.isBuiltinImage(this.selectedImageId)) {
            String replacement = "";
            for (int i = 0; i < imageRows.size(); i++) {
                ImageRow row = imageRows.get(i);
                if (!row.builtin && row.sizeBytes <= format.getCapacityBytes()) {
                    replacement = row.id;
                    break;
                }
            }
            this.selectedImageId = replacement;
        }
        updateButtonStates();
        sendAction(PacketDiscMakerAction.ACTION_SET_CONFIG);
    }

    private void onSelectMode(Mode mode) {
        if (maker.isBusy() || mode == null) {
            return;
        }
        this.selectedMode = mode;
        if (mode == Mode.ROM) {
            if (this.selectedImageId == null || this.selectedImageId.isEmpty()) {
                this.selectedImageId = OpticalDiscMakerRecipes.BUILTIN_ALPINE_ID;
            }
            if (OpticalDiscMakerRecipes.isBuiltinImage(this.selectedImageId)) {
                this.selectedFormat = Format.CD;
            }
        }
        updateButtonStates();
        sendAction(PacketDiscMakerAction.ACTION_SET_CONFIG);
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) {
        if (mouseButton == 0 && !maker.isBusy()) {
            int relX = mouseX - this.guiLeft;
            int relY = mouseY - this.guiTop;
            if (relX >= IMAGE_LIST_X && relX < IMAGE_LIST_X + IMAGE_LIST_W
                && relY >= IMAGE_LIST_Y
                && relY < IMAGE_LIST_Y + IMAGE_LIST_H) {
                int rowIdx = (relY - IMAGE_LIST_Y) / IMAGE_ROW_H;
                int idx = scrollOffset + rowIdx;
                if (idx >= 0 && idx < imageRows.size()) {
                    ImageRow clicked = imageRows.get(idx);
                    this.selectedMode = Mode.ROM;
                    this.selectedImageId = clicked.id;
                    if (clicked.builtin) {
                        this.selectedFormat = Format.CD;
                    } else {
                        Format smallest = OpticalDiscMakerRecipes.findSmallestFittingFormat(clicked.sizeBytes);
                        this.selectedFormat = smallest != null ? smallest : Format.EVD;
                    }
                    updateButtonStates();
                    sendAction(PacketDiscMakerAction.ACTION_SET_CONFIG);
                    return;
                }
            }
        }
        super.mouseClicked(mouseX, mouseY, mouseButton);
    }

    @Override
    public void handleMouseInput() {
        super.handleMouseInput();
        int wheel = Mouse.getEventDWheel();
        if (wheel != 0) {
            int mouseX = Mouse.getEventX() * this.width / this.mc.displayWidth;
            int mouseY = this.height - Mouse.getEventY() * this.height / this.mc.displayHeight - 1;
            int relX = mouseX - this.guiLeft;
            int relY = mouseY - this.guiTop;
            if (relX >= IMAGE_LIST_X && relX < IMAGE_LIST_X + IMAGE_LIST_W
                && relY >= IMAGE_LIST_Y
                && relY < IMAGE_LIST_Y + IMAGE_LIST_H) {
                int maxScroll = Math.max(0, imageRows.size() - IMAGE_VISIBLE_ROWS);
                if (wheel > 0 && scrollOffset > 0) {
                    scrollOffset--;
                    updateButtonStates();
                } else if (wheel < 0 && scrollOffset < maxScroll) {
                    scrollOffset++;
                    updateButtonStates();
                }
            }
        }
    }

    private void sendAction(int action) {
        String img = (selectedMode == Mode.ROM && selectedImageId != null) ? selectedImageId : "";
        OcRiscVNetwork.INSTANCE.sendToServer(
            new PacketDiscMakerAction(
                action,
                maker.xCoord,
                maker.yCoord,
                maker.zCoord,
                selectedFormat.getId(),
                selectedMode.getId(),
                img));
    }

    private int findRowIndex(String imageId) {
        if (imageId == null || imageId.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < imageRows.size(); i++) {
            if (imageId.equalsIgnoreCase(imageRows.get(i).id)) {
                return i;
            }
        }
        return -1;
    }

    private ImageRow getSelectedImageRow() {
        int idx = findRowIndex(selectedImageId);
        return idx >= 0 ? imageRows.get(idx) : null;
    }

    @Override
    protected void drawGuiContainerBackgroundLayer(float partialTicks, int mouseX, int mouseY) {
        GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);
        int left = this.guiLeft;
        int top = this.guiTop;

        // Outer metallic bezel & dark industrial panel
        drawRect(left - 1, top - 1, left + xSize + 1, top + ySize + 1, 0xFF0A0C10);
        drawGradientRect(left, top, left + xSize, top + ySize, 0xFF232832, 0xFF1A1E26);
        drawHorizontalLine(left, left + xSize - 1, top, 0xFF3E4756);
        drawVerticalLine(left, top, top + ySize - 1, 0xFF3E4756);
        drawHorizontalLine(left, left + xSize - 1, top + ySize - 1, 0xFF101318);
        drawVerticalLine(left + xSize - 1, top, top + ySize - 1, 0xFF101318);

        // Title header strip
        drawRect(left + 1, top + 1, left + xSize - 1, top + 15, 0xFF151921);
        drawHorizontalLine(left + 1, left + xSize - 2, top + 15, 0xFF353D4B);

        // Subtle separator between Format and Mode toggles
        drawVerticalLine(left + 106, top + 20, top + 33, 0xFF3A4455);

        // Material input slots (0..2) + output slot (3)
        int[] slotXs = new int[] { ContainerOpticalDiscMaker.INPUT_SLOT_0_X, ContainerOpticalDiscMaker.INPUT_SLOT_1_X,
            ContainerOpticalDiscMaker.INPUT_SLOT_2_X };
        RecipeSpec recipe = OpticalDiscMakerRecipes.getRecipe(selectedFormat, selectedMode);
        for (int i = 0; i < 3; i++) {
            int sx = left + slotXs[i];
            int sy = top + ContainerOpticalDiscMaker.INPUT_SLOT_Y;
            drawSlotBox(sx, sy);
            IngredientRequirement req = recipe != null ? recipe.getRequirement(i) : null;
            if (req != null && maker.getStackInSlot(i) == null) {
                ItemStack ghost = req.createDisplayStack();
                if (ghost != null) {
                    drawGhostItem(ghost, sx, sy);
                }
            }
        }

        // Output slot with accented cyan bezel
        drawRect(
            left + ContainerOpticalDiscMaker.OUTPUT_SLOT_X - 2,
            top + ContainerOpticalDiscMaker.OUTPUT_SLOT_Y - 2,
            left + ContainerOpticalDiscMaker.OUTPUT_SLOT_X + 18,
            top + ContainerOpticalDiscMaker.OUTPUT_SLOT_Y + 18,
            0xFF285873);
        drawSlotBox(left + ContainerOpticalDiscMaker.OUTPUT_SLOT_X, top + ContainerOpticalDiscMaker.OUTPUT_SLOT_Y);

        // Fabrication progress bar
        int progress = maker.getProgressPercent();
        int state = maker.getMachineState();
        int progFill = (progress * (PROGRESS_W - 2)) / 100;
        drawRecessedBox(left + PROGRESS_X, top + PROGRESS_Y, PROGRESS_W, PROGRESS_H);
        if (state != TileEntityOpticalDiscMaker.STATE_IDLE && progFill > 0) {
            int topCol = (state == TileEntityOpticalDiscMaker.STATE_PAUSED_POWER) ? 0xFFD6A82E : 0xFF26B8D8;
            int botCol = (state == TileEntityOpticalDiscMaker.STATE_PAUSED_POWER) ? 0xFF8C6914 : 0xFF147699;
            drawGradientRect(
                left + PROGRESS_X + 1,
                top + PROGRESS_Y + 1,
                left + PROGRESS_X + 1 + progFill,
                top + PROGRESS_Y + PROGRESS_H - 1,
                topCol,
                botCol);
        }

        // OC Energy bar
        double stored = maker.getEnergyStored();
        double cap = Math.max(1.0D, maker.getEnergyCapacity());
        int energyFill = (int) Math.round((stored / cap) * (ENERGY_BAR_W - 2));
        energyFill = Math.max(0, Math.min(ENERGY_BAR_W - 2, energyFill));
        drawRecessedBox(left + ENERGY_BAR_X, top + ENERGY_BAR_Y, ENERGY_BAR_W, ENERGY_BAR_H);
        if (energyFill > 0) {
            drawGradientRect(
                left + ENERGY_BAR_X + 1,
                top + ENERGY_BAR_Y + 1,
                left + ENERGY_BAR_X + 1 + energyFill,
                top + ENERGY_BAR_Y + ENERGY_BAR_H - 1,
                0xFF1FA6D8,
                0xFF126E99);
        }

        // Scrollable ROM image list panel
        drawRecessedBox(left + IMAGE_LIST_X, top + IMAGE_LIST_Y, IMAGE_LIST_W, IMAGE_LIST_H);
        boolean romMode = (selectedMode == Mode.ROM);
        int selectedIdx = romMode ? findRowIndex(selectedImageId) : -1;
        for (int row = 0; row < IMAGE_VISIBLE_ROWS; row++) {
            int idx = scrollOffset + row;
            if (idx >= imageRows.size()) {
                break;
            }
            int rowTop = top + IMAGE_LIST_Y + row * IMAGE_ROW_H + 1;
            int rowBot = rowTop + IMAGE_ROW_H - 1;
            if (idx == selectedIdx) {
                drawRect(left + IMAGE_LIST_X + 1, rowTop, left + IMAGE_LIST_X + IMAGE_LIST_W - 1, rowBot, 0xFF234D6E);
            } else if ((row & 1) == 1) {
                drawRect(left + IMAGE_LIST_X + 1, rowTop, left + IMAGE_LIST_X + IMAGE_LIST_W - 1, rowBot, 0xFF13171F);
            }
        }

        // Status strip
        drawRecessedBox(left + 10, top + STATUS_Y - 1, xSize - 20, 11);

        // Player inventory & hotbar slot boxes
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                drawSlotBox(
                    left + ContainerOpticalDiscMaker.PLAYER_INV_X + col * 18,
                    top + ContainerOpticalDiscMaker.PLAYER_INV_Y + row * 18);
            }
        }
        for (int col = 0; col < 9; col++) {
            drawSlotBox(
                left + ContainerOpticalDiscMaker.PLAYER_INV_X + col * 18,
                top + ContainerOpticalDiscMaker.PLAYER_HOTBAR_Y);
        }
    }

    private void drawGhostItem(ItemStack stack, int x, int y) {
        GL11.glPushMatrix();
        RenderHelper.enableGUIStandardItemLighting();
        GL11.glEnable(GL12.GL_RESCALE_NORMAL);
        GL11.glEnable(GL11.GL_LIGHTING);
        GL11.glEnable(GL11.GL_DEPTH_TEST);
        itemRender.zLevel = 100.0F;
        itemRender.renderItemAndEffectIntoGUI(this.fontRendererObj, this.mc.getTextureManager(), stack, x, y);
        itemRender.zLevel = 0.0F;
        GL11.glDisable(GL11.GL_LIGHTING);
        GL11.glDisable(GL12.GL_RESCALE_NORMAL);
        RenderHelper.disableStandardItemLighting();
        GL11.glDisable(GL11.GL_DEPTH_TEST);
        drawRect(x, y, x + 16, y + 16, 0x9912161E);
        GL11.glEnable(GL11.GL_DEPTH_TEST);
        GL11.glPopMatrix();
        GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);
    }

    @Override
    protected void drawGuiContainerForegroundLayer(int mouseX, int mouseY) {
        // Title
        String title = tr("gui.ocriscv.disc_maker.title", "Optical Disc Maker");
        int titleX = (xSize - fontRendererObj.getStringWidth(title)) / 2;
        fontRendererObj.drawStringWithShadow(title, titleX, 4, 0xFFE6ECF5);

        // Live green/red have/need counts under input slots 0..2
        RecipeSpec recipe = OpticalDiscMakerRecipes.getRecipe(selectedFormat, selectedMode);
        int[] slotXs = new int[] { ContainerOpticalDiscMaker.INPUT_SLOT_0_X, ContainerOpticalDiscMaker.INPUT_SLOT_1_X,
            ContainerOpticalDiscMaker.INPUT_SLOT_2_X };
        for (int i = 0; i < 3; i++) {
            IngredientRequirement req = recipe != null ? recipe.getRequirement(i) : null;
            String countText;
            int countColor;
            if (req == null) {
                countText = "-";
                countColor = 0xFF566070;
            } else {
                int have = req.countAvailable(maker.getStackInSlot(i));
                countText = have + "/" + req.count;
                countColor = have >= req.count ? 0xFF55E07B : 0xFFFF6B6B;
            }
            int cx = slotXs[i] + 8 - fontRendererObj.getStringWidth(countText) / 2;
            fontRendererObj.drawString(countText, cx, 61, countColor);
        }

        // Progress text inside progress bar & recipe cost underneath
        int state = maker.getMachineState();
        String progText;
        int progColor;
        if (state == TileEntityOpticalDiscMaker.STATE_PAUSED_POWER) {
            progText = tr("gui.ocriscv.disc_maker.paused", "PAUSED");
            progColor = 0xFFFFE07A;
        } else if (state == TileEntityOpticalDiscMaker.STATE_PRESSING) {
            progText = maker.getProgressPercent() + "%";
            progColor = 0xFFFFFFFF;
        } else {
            progText = selectedFormat.getDisplayName()
                + (selectedMode == Mode.ROM ? "-ROM" : selectedMode.getDisplayName());
            progColor = 0xFF9BA8B8;
        }
        int ptx = PROGRESS_X + (PROGRESS_W - fontRendererObj.getStringWidth(progText)) / 2;
        fontRendererObj.drawStringWithShadow(progText, ptx, PROGRESS_Y + 1, progColor);

        if (recipe != null) {
            String costText = String
                .format(Locale.ROOT, "%d OC / %.1fs", Math.round(recipe.totalEnergy), recipe.ticks / 20.0D);
            int ctx = PROGRESS_X + (PROGRESS_W - fontRendererObj.getStringWidth(costText)) / 2;
            fontRendererObj.drawString(costText, ctx, 61, 0xFF88A4BE);
        }

        // Energy bar text
        String energyPrefix = tr("gui.ocriscv.disc_maker.energy", "OC Energy");
        String energyText = energyPrefix + ": "
            + Math.round(maker.getEnergyStored())
            + " / "
            + Math.round(maker.getEnergyCapacity());
        int energyTextX = ENERGY_BAR_X + (ENERGY_BAR_W - fontRendererObj.getStringWidth(energyText)) / 2;
        fontRendererObj.drawStringWithShadow(energyText, energyTextX, ENERGY_BAR_Y + 1, 0xFFFFFFFF);

        // ROM image rows (dimmed in -R / -RW mode with click-to-ROM hint)
        boolean romMode = (selectedMode == Mode.ROM);
        int selectedIdx = romMode ? findRowIndex(selectedImageId) : -1;
        String builtinTag = tr("gui.ocriscv.disc_maker.builtin", "[Built-in]");

        for (int row = 0; row < IMAGE_VISIBLE_ROWS; row++) {
            int idx = scrollOffset + row;
            if (idx >= imageRows.size()) {
                break;
            }
            ImageRow entry = imageRows.get(idx);
            int textY = IMAGE_LIST_Y + row * IMAGE_ROW_H + 2;

            String rightStr;
            int rightColor;
            if (entry.builtin) {
                rightStr = "CD";
                rightColor = romMode ? (selectedFormat == Format.CD ? 0xFF55E07B : 0xFFFFB74D) : 0xFF556070;
            } else {
                rightStr = ItemOpticalDisc.formatBytes(entry.sizeBytes);
                if (!romMode) {
                    rightColor = 0xFF556070;
                } else if (entry.sizeBytes <= selectedFormat.getCapacityBytes()) {
                    rightColor = 0xFF55E07B;
                } else if (OpticalDiscMakerRecipes.findSmallestFittingFormat(entry.sizeBytes) != null) {
                    rightColor = 0xFFFFB74D;
                } else {
                    rightColor = 0xFFFF5E5E;
                }
            }

            int rightW = fontRendererObj.getStringWidth(rightStr);
            int leftX = IMAGE_LIST_X + 3;
            int maxLeftW = IMAGE_LIST_W - rightW - 10;

            if (entry.builtin) {
                String prefix = builtinTag + " ";
                int prefixW = fontRendererObj.getStringWidth(prefix);
                int tagColor = romMode ? 0xFF58D4F5 : 0xFF476373;
                fontRendererObj.drawString(prefix, leftX, textY, tagColor);
                String nameTrim = fontRendererObj
                    .trimStringToWidth(entry.displayName, Math.max(16, maxLeftW - prefixW));
                int nameColor = !romMode ? 0xFF697485 : ((idx == selectedIdx) ? 0xFFFFFFFF : 0xFFD0DAE8);
                fontRendererObj.drawString(nameTrim, leftX + prefixW, textY, nameColor);
            } else {
                String nameTrim = fontRendererObj.trimStringToWidth(entry.displayName, Math.max(20, maxLeftW));
                int nameColor = !romMode ? 0xFF697485 : ((idx == selectedIdx) ? 0xFFFFFFFF : 0xFFD0DAE8);
                fontRendererObj.drawString(nameTrim, leftX, textY, nameColor);
            }
            fontRendererObj.drawString(rightStr, IMAGE_LIST_X + IMAGE_LIST_W - rightW - 3, textY, rightColor);
        }

        if (!romMode) {
            // Subtle bottom-of-list hint explaining blank writable mode & one-click ROM selection
            drawRect(
                IMAGE_LIST_X + 1,
                IMAGE_LIST_Y + IMAGE_LIST_H - 11,
                IMAGE_LIST_X + IMAGE_LIST_W - 1,
                IMAGE_LIST_Y + IMAGE_LIST_H - 1,
                0xCC11161F);
            String hint = tr("gui.ocriscv.disc_maker.blank_hint", "Blank disc mode (click image -> ROM)");
            String trimmedHint = fontRendererObj.trimStringToWidth(hint, IMAGE_LIST_W - 6);
            int hx = IMAGE_LIST_X + (IMAGE_LIST_W - fontRendererObj.getStringWidth(trimmedHint)) / 2;
            fontRendererObj.drawString(trimmedHint, hx, IMAGE_LIST_Y + IMAGE_LIST_H - 10, 0xFF9EB4CC);
        }

        // Status line
        String status = syncedStatus != null && !syncedStatus.isEmpty() ? syncedStatus : "Ready";
        int statusColor = pickStatusColor(status);
        fontRendererObj.drawString(fontRendererObj.trimStringToWidth(status, xSize - 26), 13, STATUS_Y, statusColor);

        // Hover tooltips (only when cursor is not carrying an item)
        if (mc != null && mc.thePlayer != null && mc.thePlayer.inventory.getItemStack() == null) {
            drawHoverTooltips(mouseX - this.guiLeft, mouseY - this.guiTop, recipe);
        }
    }

    private void drawHoverTooltips(int relX, int relY, RecipeSpec recipe) {
        int[] slotXs = new int[] { ContainerOpticalDiscMaker.INPUT_SLOT_0_X, ContainerOpticalDiscMaker.INPUT_SLOT_1_X,
            ContainerOpticalDiscMaker.INPUT_SLOT_2_X };
        for (int i = 0; i < 3; i++) {
            if (relX >= slotXs[i] && relX < slotXs[i] + 16
                && relY >= ContainerOpticalDiscMaker.INPUT_SLOT_Y
                && relY < ContainerOpticalDiscMaker.INPUT_SLOT_Y + 16
                && maker.getStackInSlot(i) == null) {
                IngredientRequirement req = recipe != null ? recipe.getRequirement(i) : null;
                List<String> lines = new ArrayList<String>(2);
                if (req != null) {
                    lines.add("Required: " + req.count + "x " + req.kind.getDisplayName());
                    if (req.kind.getOreName() != null) {
                        lines.add("\u00a77OreDict: " + req.kind.getOreName());
                    }
                } else {
                    lines.add("\u00a77Not required for this recipe");
                }
                drawHoveringText(lines, relX, relY, fontRendererObj);
                return;
            }
        }

        // Refresh button tooltip
        if (relX >= 197 && relX < 214 && relY >= 105 && relY < 122) {
            List<String> lines = new ArrayList<String>(1);
            lines.add(tr("gui.ocriscv.disc_maker.refresh", "Refresh ISO list"));
            drawHoveringText(lines, relX, relY, fontRendererObj);
            return;
        }

        // Hovered image row full filename + fit tooltip
        if (relX >= IMAGE_LIST_X && relX < IMAGE_LIST_X + IMAGE_LIST_W
            && relY >= IMAGE_LIST_Y
            && relY < IMAGE_LIST_Y + IMAGE_LIST_H) {
            int rowIdx = (relY - IMAGE_LIST_Y) / IMAGE_ROW_H;
            int idx = scrollOffset + rowIdx;
            if (idx >= 0 && idx < imageRows.size()) {
                ImageRow row = imageRows.get(idx);
                List<String> lines = new ArrayList<String>(2);
                if (row.builtin) {
                    lines.add(row.displayName);
                    lines.add("\u00a7bBuilt-in Live CD (CD-ROM)");
                } else {
                    lines.add(row.displayName);
                    Format minFmt = OpticalDiscMakerRecipes.findSmallestFittingFormat(row.sizeBytes);
                    if (minFmt != null) {
                        lines.add(
                            "\u00a77Size: " + ItemOpticalDisc.formatBytes(row.sizeBytes)
                                + " (fits "
                                + minFmt.getDisplayName()
                                + "-ROM+)");
                    } else {
                        lines.add("\u00a7cToo large (" + ItemOpticalDisc.formatBytes(row.sizeBytes) + " > 8.5 GB EVD)");
                    }
                }
                drawHoveringText(lines, relX, relY, fontRendererObj);
            }
        }
    }

    private static int pickStatusColor(String status) {
        String lower = status.toLowerCase(Locale.ROOT);
        if (lower.contains("complete") || lower.contains("ready")) {
            return 0xFF66E88A;
        }
        if (lower.contains("pressing") || lower.contains("making") || lower.contains("waiting")) {
            return 0xFFFFC25C;
        }
        if (lower.contains("insufficient") || lower.contains("missing")
            || lower.contains("too large")
            || lower.contains("not found")
            || lower.contains("exceeds")
            || lower.contains("busy")
            || lower.contains("full")
            || lower.contains("obstructed")
            || lower.contains("removed")
            || lower.contains("requires")
            || lower.contains("invalid")
            || lower.contains("cancelled")) {
            return 0xFFFF6B6B;
        }
        return 0xFFB8C4D4;
    }

    private static String tr(String key, String fallback) {
        if (StatCollector.canTranslate(key)) {
            return StatCollector.translateToLocal(key);
        }
        return fallback;
    }

    private void drawSlotBox(int slotX, int slotY) {
        drawRecessedBox(slotX - 1, slotY - 1, 18, 18);
    }

    private void drawRecessedBox(int x, int y, int w, int h) {
        drawRect(x, y, x + w, y + h, 0xFF0E1117);
        drawHorizontalLine(x, x + w - 1, y, 0xFF090B0F);
        drawVerticalLine(x, y, y + h - 1, 0xFF090B0F);
        drawHorizontalLine(x, x + w - 1, y + h - 1, 0xFF343C4A);
        drawVerticalLine(x + w - 1, y, y + h - 1, 0xFF343C4A);
    }

    /**
     * Compact custom-drawn dark industrial button supporting active toggle and danger highlights.
     */
    @SideOnly(Side.CLIENT)
    private static final class ToggleButton extends GuiButton {

        boolean active;
        boolean danger;

        ToggleButton(int id, int x, int y, int width, int height, String label) {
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

            int bgTop;
            int bgBot;
            int border;
            int textColor;
            if (!this.enabled) {
                bgTop = active ? 0xFF1F384C : 0xFF1C2027;
                bgBot = active ? 0xFF182A38 : 0xFF171A20;
                border = active ? 0xFF3C6E94 : 0xFF2A303B;
                textColor = active ? 0xFF9AC5E6 : 0xFF5D6673;
            } else if (danger) {
                bgTop = hovered ? 0xFF8C3232 : 0xFF6B2626;
                bgBot = hovered ? 0xFF632020 : 0xFF4A1919;
                border = hovered ? 0xFFD95959 : 0xFFA63D3D;
                textColor = 0xFFFFFFFF;
            } else if (active) {
                bgTop = hovered ? 0xFF2E6B94 : 0xFF23577A;
                bgBot = hovered ? 0xFF1F4C6B : 0xFF183D57;
                border = 0xFF5BC2EB;
                textColor = 0xFFFFFFFF;
            } else if (hovered) {
                bgTop = 0xFF385372;
                bgBot = 0xFF283D56;
                border = 0xFF6394C7;
                textColor = 0xFFFFFFFF;
            } else {
                bgTop = 0xFF2D3542;
                bgBot = 0xFF222833;
                border = 0xFF475264;
                textColor = 0xFFE2E9F2;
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
        }
    }
}
