package com.ocriscv.optical.gui;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;

import org.lwjgl.opengl.GL11;

import com.ocriscv.optical.DiscMediaType;
import com.ocriscv.optical.ItemOpticalDisc;
import com.ocriscv.optical.TileEntityOpticalBurner;
import com.ocriscv.optical.net.OcRiscVNetwork;
import com.ocriscv.optical.net.PacketBurnerAction;
import com.ocriscv.optical.net.PacketIsoListSync;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Programmatic dark/industrial GUI for {@link TileEntityOpticalBurner}.
 *
 * <p>
 * Displays inserted disc details, OC energy buffer, live burn progress, a scrollable server {@code .iso} file browser
 * with fit indicators, action buttons ({@code Burn ISO}, {@code Erase RW}, {@code Finalize}, {@code Refresh}), and a
 * live status line.
 */
@SideOnly(Side.CLIENT)
public class GuiOpticalBurner extends GuiContainer {

    private static final int BTN_SCROLL_UP = 1;
    private static final int BTN_SCROLL_DOWN = 2;
    private static final int BTN_BURN_ISO = 3;
    private static final int BTN_ERASE = 4;
    private static final int BTN_FINALIZE = 5;
    private static final int BTN_REFRESH = 6;

    private static final int ISO_LIST_X = 12;
    private static final int ISO_LIST_Y = 66;
    private static final int ISO_LIST_W = 174;
    private static final int ISO_ROW_H = 11;
    private static final int ISO_VISIBLE_ROWS = 4;
    private static final int ISO_LIST_H = ISO_ROW_H * ISO_VISIBLE_ROWS;

    private static final int BAR_X = 12;
    private static final int BAR_W = 192;
    private static final int ENERGY_BAR_Y = 40;
    private static final int BURN_BAR_Y = 53;
    private static final int BAR_H = 10;

    private static final int STATUS_Y = 133;

    private final TileEntityOpticalBurner burner;
    private final List<PacketIsoListSync.IsoInfo> isoList = new ArrayList<PacketIsoListSync.IsoInfo>();
    private int scrollOffset;
    private int selectedIndex = -1;
    private String syncedStatus;

    private GuiButton btnScrollUp;
    private GuiButton btnScrollDown;
    private GuiButton btnBurnIso;
    private GuiButton btnErase;
    private GuiButton btnFinalize;
    private GuiButton btnRefresh;

    public GuiOpticalBurner(InventoryPlayer playerInv, TileEntityOpticalBurner burner) {
        super(new ContainerOpticalBurner(playerInv, burner));
        this.burner = burner;
        this.xSize = ContainerOpticalBurner.GUI_WIDTH;
        this.ySize = ContainerOpticalBurner.GUI_HEIGHT;
        this.syncedStatus = burner.getLastStatus();
    }

    /**
     * Client entry point invoked by {@link PacketIsoListSync.Handler} when the server sends an updated ISO list and
     * status string.
     */
    public static void handleIsoListSync(int x, int y, int z, List<PacketIsoListSync.IsoInfo> isos, String status) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.theWorld != null) {
            TileEntity te = mc.theWorld.getTileEntity(x, y, z);
            if (te instanceof TileEntityOpticalBurner && status != null && !status.isEmpty()) {
                ((TileEntityOpticalBurner) te).setClientStatus(status);
            }
        }
        if (mc != null && mc.currentScreen instanceof GuiOpticalBurner) {
            GuiOpticalBurner gui = (GuiOpticalBurner) mc.currentScreen;
            if (gui.burner.xCoord == x && gui.burner.yCoord == y && gui.burner.zCoord == z) {
                gui.applyServerSync(isos, status);
            }
        }
    }

    private void applyServerSync(List<PacketIsoListSync.IsoInfo> isos, String status) {
        String prevSelected = getSelectedIsoName();
        isoList.clear();
        if (isos != null) {
            isoList.addAll(isos);
        }
        selectedIndex = -1;
        if (prevSelected != null) {
            for (int i = 0; i < isoList.size(); i++) {
                if (prevSelected.equals(isoList.get(i).name)) {
                    selectedIndex = i;
                    break;
                }
            }
        }
        if (selectedIndex < 0 && !isoList.isEmpty()) {
            selectedIndex = 0;
        }
        int maxScroll = Math.max(0, isoList.size() - ISO_VISIBLE_ROWS);
        if (scrollOffset > maxScroll) {
            scrollOffset = maxScroll;
        }
        if (status != null && !status.isEmpty()) {
            this.syncedStatus = status;
        }
        updateButtonStates();
    }

    @Override
    public void initGui() {
        super.initGui();
        this.buttonList.clear();

        int left = this.guiLeft;
        int top = this.guiTop;

        btnScrollUp = new CompactButton(BTN_SCROLL_UP, left + 189, top + 66, 15, 20, "^");
        btnScrollDown = new CompactButton(BTN_SCROLL_DOWN, left + 189, top + 90, 15, 20, "v");

        btnBurnIso = new CompactButton(BTN_BURN_ISO, left + 10, top + 113, 52, 16, "Burn ISO");
        btnErase = new CompactButton(BTN_ERASE, left + 64, top + 113, 52, 16, "Erase RW");
        btnFinalize = new CompactButton(BTN_FINALIZE, left + 118, top + 113, 44, 16, "Finalize");
        btnRefresh = new CompactButton(BTN_REFRESH, left + 164, top + 113, 42, 16, "Refresh");

        this.buttonList.add(btnScrollUp);
        this.buttonList.add(btnScrollDown);
        this.buttonList.add(btnBurnIso);
        this.buttonList.add(btnErase);
        this.buttonList.add(btnFinalize);
        this.buttonList.add(btnRefresh);

        updateButtonStates();
        sendAction(PacketBurnerAction.ACTION_REFRESH_ISOS, "");
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        String teStatus = burner.getLastStatus();
        if (teStatus != null && !teStatus.isEmpty()) {
            syncedStatus = teStatus;
        }
        updateButtonStates();
    }

    private void updateButtonStates() {
        if (btnBurnIso == null) {
            return;
        }
        boolean burning = burner.isBurning();
        ItemStack disc = burner.getStackInSlot(0);
        boolean hasDisc = disc != null && ItemOpticalDisc.isDisc(disc);
        DiscMediaType mediaType = hasDisc ? ItemOpticalDisc.getMediaType(disc) : null;
        boolean erasable = hasDisc && mediaType != null && mediaType.isErasable();
        boolean canBurnIso = hasDisc && mediaType != null
            && !mediaType.isAlwaysReadOnly()
            && ItemOpticalDisc.getDistroId(disc) == null
            && !ItemOpticalDisc.isFinalized(disc)
            && (erasable || (ItemOpticalDisc.getIsoName(disc) == null && !ItemOpticalDisc.hasBurnedIso(disc)
                && ItemOpticalDisc.getUsedBytes(disc) == 0L));
        boolean finalizable = hasDisc && mediaType != null
            && mediaType.isFinalizable()
            && !ItemOpticalDisc.isFinalized(disc);

        PacketIsoListSync.IsoInfo selected = getSelectedIso();
        boolean fitsDisc = hasDisc && selected != null && selected.sizeBytes <= ItemOpticalDisc.getCapacity(disc);

        int maxScroll = Math.max(0, isoList.size() - ISO_VISIBLE_ROWS);
        btnScrollUp.enabled = scrollOffset > 0;
        btnScrollDown.enabled = scrollOffset < maxScroll;

        btnBurnIso.enabled = !burning && canBurnIso && selected != null && fitsDisc;
        btnErase.enabled = !burning && erasable;
        btnFinalize.enabled = !burning && finalizable;
        btnRefresh.enabled = true;
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (button == null || !button.enabled) {
            return;
        }
        if (button.id == BTN_SCROLL_UP) {
            if (scrollOffset > 0) {
                scrollOffset--;
                updateButtonStates();
            }
        } else if (button.id == BTN_SCROLL_DOWN) {
            int maxScroll = Math.max(0, isoList.size() - ISO_VISIBLE_ROWS);
            if (scrollOffset < maxScroll) {
                scrollOffset++;
                updateButtonStates();
            }
        } else if (button.id == BTN_BURN_ISO) {
            String isoName = getSelectedIsoName();
            if (isoName != null) {
                sendAction(PacketBurnerAction.ACTION_BURN_ISO, isoName);
            }
        } else if (button.id == BTN_ERASE) {
            sendAction(PacketBurnerAction.ACTION_ERASE, "");
        } else if (button.id == BTN_FINALIZE) {
            sendAction(PacketBurnerAction.ACTION_FINALIZE, "");
        } else if (button.id == BTN_REFRESH) {
            sendAction(PacketBurnerAction.ACTION_REFRESH_ISOS, "");
        }
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) {
        if (mouseButton == 0) {
            int relX = mouseX - this.guiLeft;
            int relY = mouseY - this.guiTop;
            if (relX >= ISO_LIST_X && relX < ISO_LIST_X + ISO_LIST_W
                && relY >= ISO_LIST_Y
                && relY < ISO_LIST_Y + ISO_LIST_H) {
                int row = (relY - ISO_LIST_Y) / ISO_ROW_H;
                int idx = scrollOffset + row;
                if (idx >= 0 && idx < isoList.size()) {
                    selectedIndex = idx;
                    updateButtonStates();
                }
            }
        }
        super.mouseClicked(mouseX, mouseY, mouseButton);
    }

    private void sendAction(int action, String isoName) {
        OcRiscVNetwork.INSTANCE
            .sendToServer(new PacketBurnerAction(action, burner.xCoord, burner.yCoord, burner.zCoord, isoName));
    }

    private PacketIsoListSync.IsoInfo getSelectedIso() {
        if (selectedIndex >= 0 && selectedIndex < isoList.size()) {
            return isoList.get(selectedIndex);
        }
        return null;
    }

    private String getSelectedIsoName() {
        PacketIsoListSync.IsoInfo info = getSelectedIso();
        return info != null ? info.name : null;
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

        // Disc slot frame
        drawSlotBox(left + ContainerOpticalBurner.DISC_SLOT_X, top + ContainerOpticalBurner.DISC_SLOT_Y);

        // Disc info readout box
        drawRecessedBox(left + 33, top + 18, 171, 18);

        // Energy bar
        double stored = burner.getEnergyStored();
        double cap = Math.max(1.0D, burner.getEnergyCapacity());
        int energyFill = (int) Math.round((stored / cap) * (BAR_W - 2));
        energyFill = Math.max(0, Math.min(BAR_W - 2, energyFill));
        drawRecessedBox(left + BAR_X, top + ENERGY_BAR_Y, BAR_W, BAR_H);
        if (energyFill > 0) {
            drawGradientRect(
                left + BAR_X + 1,
                top + ENERGY_BAR_Y + 1,
                left + BAR_X + 1 + energyFill,
                top + ENERGY_BAR_Y + BAR_H - 1,
                0xFF1FA6D8,
                0xFF126E99);
        }

        // Burn progress bar
        int progress = burner.getBurnProgressPercent();
        int burnFill = (progress * (BAR_W - 2)) / 100;
        drawRecessedBox(left + BAR_X, top + BURN_BAR_Y, BAR_W, BAR_H);
        if (burner.isBurning()) {
            int effectiveFill = burnFill > 0 ? burnFill : (BAR_W - 2);
            drawGradientRect(
                left + BAR_X + 1,
                top + BURN_BAR_Y + 1,
                left + BAR_X + 1 + effectiveFill,
                top + BURN_BAR_Y + BAR_H - 1,
                0xFFE86A24,
                0xFFB53214);
        }

        // Server ISO list panel
        drawRecessedBox(left + ISO_LIST_X, top + ISO_LIST_Y, ISO_LIST_W, ISO_LIST_H);
        for (int row = 0; row < ISO_VISIBLE_ROWS; row++) {
            int idx = scrollOffset + row;
            if (idx >= isoList.size()) {
                break;
            }
            int rowTop = top + ISO_LIST_Y + row * ISO_ROW_H + 1;
            int rowBot = rowTop + ISO_ROW_H - 1;
            if (idx == selectedIndex) {
                drawRect(left + ISO_LIST_X + 1, rowTop, left + ISO_LIST_X + ISO_LIST_W - 1, rowBot, 0xFF2B4C6F);
            } else if ((row & 1) == 1) {
                drawRect(left + ISO_LIST_X + 1, rowTop, left + ISO_LIST_X + ISO_LIST_W - 1, rowBot, 0xFF141820);
            }
        }

        // Status strip
        drawRecessedBox(left + 10, top + STATUS_Y - 1, xSize - 20, 11);

        // Player inventory & hotbar slot boxes
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                drawSlotBox(
                    left + ContainerOpticalBurner.PLAYER_INV_X + col * 18,
                    top + ContainerOpticalBurner.PLAYER_INV_Y + row * 18);
            }
        }
        for (int col = 0; col < 9; col++) {
            drawSlotBox(
                left + ContainerOpticalBurner.PLAYER_INV_X + col * 18,
                top + ContainerOpticalBurner.PLAYER_HOTBAR_Y);
        }
    }

    @Override
    protected void drawGuiContainerForegroundLayer(int mouseX, int mouseY) {
        // Title
        String title = "Optical Disc Burner";
        int titleX = (xSize - fontRendererObj.getStringWidth(title)) / 2;
        fontRendererObj.drawStringWithShadow(title, titleX, 4, 0xFFE6ECF5);

        // Disc readout
        ItemStack disc = burner.getStackInSlot(0);
        if (disc != null && ItemOpticalDisc.isDisc(disc)) {
            DiscMediaType type = ItemOpticalDisc.getMediaType(disc);
            String typeLabel = type != null ? type.getId()
                .toUpperCase(Locale.ROOT) : "DISC";
            String label = ItemOpticalDisc.getLabel(disc);
            String line1 = typeLabel + (label != null && !label.isEmpty() ? " - " + label : "");
            fontRendererObj.drawString(fontRendererObj.trimStringToWidth(line1, 165), 36, 19, 0xFFDCE6F2);

            String isoName = ItemOpticalDisc.getIsoName(disc);
            String line2;
            if (isoName != null && !isoName.isEmpty()) {
                line2 = "ISO: " + isoName;
            } else if (ItemOpticalDisc.hasBurnedIso(disc)) {
                line2 = "Burned ISO: " + ItemOpticalDisc.formatBytes(ItemOpticalDisc.getUsedBytes(disc));
                if (ItemOpticalDisc.isFinalized(disc)) {
                    line2 = line2 + " [Final]";
                } else if (type != null && type.isErasable()) {
                    line2 = line2 + " [RW]";
                } else {
                    line2 = line2 + " [RO]";
                }
            } else {
                line2 = ItemOpticalDisc.formatBytes(ItemOpticalDisc.getUsedBytes(disc)) + " / "
                    + ItemOpticalDisc.formatBytes(ItemOpticalDisc.getCapacity(disc));
                if (ItemOpticalDisc.isFinalized(disc)) {
                    line2 = line2 + " [Final]";
                } else if (ItemOpticalDisc.isReadOnly(disc)) {
                    line2 = line2 + " [RO]";
                }
            }
            fontRendererObj.drawString(fontRendererObj.trimStringToWidth(line2, 165), 36, 28, 0xFF8FA3BA);
        } else {
            fontRendererObj.drawString("Insert CD / DVD / EVD disc", 36, 23, 0xFF7D8B9D);
        }

        // Energy bar text
        String energyText = "OC Energy: " + Math.round(burner.getEnergyStored())
            + " / "
            + Math.round(burner.getEnergyCapacity());
        int energyTextX = BAR_X + (BAR_W - fontRendererObj.getStringWidth(energyText)) / 2;
        fontRendererObj.drawStringWithShadow(energyText, energyTextX, ENERGY_BAR_Y + 1, 0xFFFFFFFF);

        // Burn progress text
        String burnText;
        if (burner.isBurning()) {
            int pct = burner.getBurnProgressPercent();
            burnText = pct > 0 ? ("Burning: " + pct + "%") : "Burning (SCSI)...";
        } else {
            burnText = "Idle";
        }
        int burnTextX = BAR_X + (BAR_W - fontRendererObj.getStringWidth(burnText)) / 2;
        fontRendererObj
            .drawStringWithShadow(burnText, burnTextX, BURN_BAR_Y + 1, burner.isBurning() ? 0xFFFFE6D0 : 0xFF9BA8B8);

        // ISO list rows
        if (isoList.isEmpty()) {
            String emptyMsg = "No .iso files in config/ocriscv/isos/";
            int ex = ISO_LIST_X + (ISO_LIST_W - fontRendererObj.getStringWidth(emptyMsg)) / 2;
            fontRendererObj.drawString(emptyMsg, ex, ISO_LIST_Y + 18, 0xFF7D8B9D);
        } else {
            long discCap = (disc != null && ItemOpticalDisc.isDisc(disc)) ? ItemOpticalDisc.getCapacity(disc) : -1L;
            for (int row = 0; row < ISO_VISIBLE_ROWS; row++) {
                int idx = scrollOffset + row;
                if (idx >= isoList.size()) {
                    break;
                }
                PacketIsoListSync.IsoInfo entry = isoList.get(idx);
                int textY = ISO_LIST_Y + row * ISO_ROW_H + 2;

                String sizeStr = ItemOpticalDisc.formatBytes(entry.sizeBytes);
                int sizeW = fontRendererObj.getStringWidth(sizeStr);
                int fitColor;
                if (discCap < 0L) {
                    fitColor = 0xFF9BA8B8;
                } else if (entry.sizeBytes <= discCap) {
                    fitColor = 0xFF55E07B;
                } else {
                    fitColor = 0xFFFF5E5E;
                }
                int maxNameW = ISO_LIST_W - sizeW - 10;
                String trimmedName = fontRendererObj.trimStringToWidth(entry.name, Math.max(20, maxNameW));
                int nameColor = (idx == selectedIndex) ? 0xFFFFFFFF : 0xFFD0DAE8;
                fontRendererObj.drawString(trimmedName, ISO_LIST_X + 3, textY, nameColor);
                fontRendererObj.drawString(sizeStr, ISO_LIST_X + ISO_LIST_W - sizeW - 3, textY, fitColor);
            }
        }

        // Status line
        String status = syncedStatus != null && !syncedStatus.isEmpty() ? syncedStatus : "Ready";
        int statusColor = pickStatusColor(status);
        fontRendererObj.drawString(fontRendererObj.trimStringToWidth(status, xSize - 26), 13, STATUS_Y, statusColor);
    }

    private static int pickStatusColor(String status) {
        String lower = status.toLowerCase(Locale.ROOT);
        if (lower.contains("complete") || lower.contains("erased") || lower.contains("finalized")) {
            return 0xFF66E88A;
        }
        if (lower.contains("burning")) {
            return 0xFFFFB74D;
        }
        if (lower.contains("insufficient") || lower.contains("lost")
            || lower.contains("too large")
            || lower.contains("read-only")
            || lower.contains("not found")
            || lower.contains("exceeds")
            || lower.contains("busy")
            || lower.contains("cannot")
            || lower.contains("failed")
            || lower.contains("no disc")
            || lower.contains("already")) {
            return 0xFFFF6B6B;
        }
        return 0xFFB8C4D4;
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
     * Compact custom-drawn dark industrial button supporting arbitrary heights cleanly in 1.7.10.
     */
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

            int bgTop;
            int bgBot;
            int border;
            int textColor;
            if (!this.enabled) {
                bgTop = 0xFF1C2027;
                bgBot = 0xFF171A20;
                border = 0xFF2A303B;
                textColor = 0xFF5D6673;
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
