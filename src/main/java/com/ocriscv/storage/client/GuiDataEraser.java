package com.ocriscv.storage.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.StatCollector;

import org.lwjgl.opengl.GL11;

import com.ocriscv.optical.net.OcRiscVNetwork;
import com.ocriscv.storage.ContainerDataEraser;
import com.ocriscv.storage.ItemLargeHdd;
import com.ocriscv.storage.PacketDataEraserAction;
import com.ocriscv.storage.PacketDataEraserState;
import com.ocriscv.storage.PacketDataEraserState.TargetInfo;
import com.ocriscv.storage.TileEntityDataEraser;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Programmatic dark-industrial client GUI for {@link TileEntityDataEraser}.
 *
 * <p>
 * Supports selecting either the inserted HDD in slot {@code 0} (vanilla OC T1/T2/T3 HDD or
 * {@link ItemLargeHdd} 128 MB .. 64 GB) or any network-connected OpenComputers RAID, displays
 * disk/RAID tier, capacity, UUID prefix, VM-in-use guard status, and live world-save disk usage
 * (KiB/MiB), and enforces an explicit two-step confirmation ({@code Erase Data} -&gt;
 * {@code Confirm Erase?} + {@code Cancel}) that automatically disarms on target change, HDD swap,
 * or GUI close.
 */
@SideOnly(Side.CLIENT)
public class GuiDataEraser extends GuiContainer {

    private static final int BTN_TARGET_PREV = 1;
    private static final int BTN_TARGET_NEXT = 2;
    private static final int BTN_ERASE = 3;
    private static final int BTN_CONFIRM = 4;
    private static final int BTN_CANCEL = 5;
    private static final int BTN_REFRESH = 6;

    private static final int TARGET_PREV_X = 36;
    private static final int TARGET_BOX_X = 49;
    private static final int TARGET_BOX_Y = 21;
    private static final int TARGET_BOX_W = 174;
    private static final int TARGET_BOX_H = 26;
    private static final int TARGET_NEXT_X = 225;

    private static final int DETAILS_X = 10;
    private static final int DETAILS_Y = 52;
    private static final int DETAILS_W = 228;
    private static final int DETAILS_H = 38;

    private static final int ENERGY_BAR_X = 10;
    private static final int ENERGY_BAR_Y = 94;
    private static final int ENERGY_BAR_W = 228;
    private static final int ENERGY_BAR_H = 10;

    private static final int ACTION_Y = 108;
    private static final int STATUS_Y = 135;

    private final TileEntityDataEraser eraser;
    private final List<TargetInfo> targets = new ArrayList<TargetInfo>();

    private int selectedTargetIndex; // 0 = Local HDD, 1..N = Connected OC RAIDs
    private String selectedTargetId = TileEntityDataEraser.TARGET_LOCAL_HDD;
    private boolean userPickedTarget;
    private boolean confirmArmed;
    private String lastSlotFingerprint = "";

    private String syncedStatusKey = TileEntityDataEraser.STATUS_KEY_READY;
    private String syncedStatusArg = "";
    private String syncedStatusFallback = "Ready";

    private FlatButton btnTargetPrev;
    private FlatButton btnTargetNext;
    private FlatButton btnErase;
    private FlatButton btnConfirm;
    private FlatButton btnCancel;
    private FlatButton btnRefresh;

    public GuiDataEraser(InventoryPlayer playerInv, TileEntityDataEraser eraser) {
        super(new ContainerDataEraser(playerInv, eraser));
        this.eraser = eraser;
        this.xSize = ContainerDataEraser.GUI_WIDTH;
        this.ySize = ContainerDataEraser.GUI_HEIGHT;
        this.syncedStatusKey = eraser.getLastStatusKey();
        this.syncedStatusArg = eraser.getLastStatusArg();
        this.syncedStatusFallback = eraser.getLastStatus();
        this.lastSlotFingerprint = computeSlotFingerprint(eraser.getStackInSlot(TileEntityDataEraser.SLOT_HDD));
    }

    /**
     * Static S2C delivery hook invoked reflectively from {@link PacketDataEraserState.Handler}
     * exclusively on {@link Side#CLIENT}.
     */
    public static void handleServerState(PacketDataEraserState pkt) {
        if (pkt == null) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.theWorld != null) {
            TileEntity te = mc.theWorld.getTileEntity(pkt.getX(), pkt.getY(), pkt.getZ());
            if (te instanceof TileEntityDataEraser) {
                TileEntityDataEraser tile = (TileEntityDataEraser) te;
                tile.setClientEnergyScaled(pkt.getEnergyStored());
                tile.setClientActive(pkt.isActive());
                tile.setClientStatus(pkt.getStatusKey(), pkt.getStatusArg(), pkt.getStatusFallback());
            }
        }
        if (mc != null && mc.currentScreen instanceof GuiDataEraser) {
            GuiDataEraser gui = (GuiDataEraser) mc.currentScreen;
            if (gui.eraser.xCoord == pkt.getX() && gui.eraser.yCoord == pkt.getY() && gui.eraser.zCoord == pkt.getZ()) {
                gui.applyServerState(pkt);
            }
        }
    }

    private void applyServerState(PacketDataEraserState pkt) {
        TargetInfo prevSelected = getSelectedTarget();
        String prevTargetId = getEffectiveTargetId();
        String prevTargetUuid = (prevSelected != null && prevSelected.uuid != null) ? prevSelected.uuid : "";
        boolean prevIsRaid = selectedTargetIndex > 0;

        targets.clear();
        if (pkt.getTargets() != null) {
            targets.addAll(pkt.getTargets());
        }

        if (targets.isEmpty()) {
            selectedTargetIndex = 0;
            selectedTargetId = TileEntityDataEraser.TARGET_LOCAL_HDD;
            confirmArmed = false;
        } else if (prevIsRaid) {
            int matched = findTargetIndexById(selectedTargetId);
            if (matched > 0) {
                selectedTargetIndex = matched;
                selectedTargetId = targets.get(matched).targetId;
            } else {
                selectedTargetIndex = 0;
                selectedTargetId = targets.get(0).targetId;
                confirmArmed = false;
            }
        } else if (!userPickedTarget) {
            TargetInfo local = targets.get(0);
            if (!local.present && targets.size() > 1) {
                int firstReadyRaid = findFirstReadyRaidIndex();
                if (firstReadyRaid > 0) {
                    selectedTargetIndex = firstReadyRaid;
                    selectedTargetId = targets.get(firstReadyRaid).targetId;
                    confirmArmed = false;
                }
            }
        }

        TargetInfo newSelected = getSelectedTarget();
        String newTargetId = getEffectiveTargetId();
        String newTargetUuid = (newSelected != null && newSelected.uuid != null) ? newSelected.uuid : "";
        if (!prevTargetId.equals(newTargetId) || !prevTargetUuid.equals(newTargetUuid)) {
            confirmArmed = false;
        }

        syncedStatusKey = pkt.getStatusKey();
        syncedStatusArg = pkt.getStatusArg();
        syncedStatusFallback = pkt.getStatusFallback();
        updateButtonStates();
    }

    @Override
    @SuppressWarnings("unchecked")
    public void initGui() {
        super.initGui();
        this.buttonList.clear();
        this.confirmArmed = false;

        int left = this.guiLeft;
        int top = this.guiTop;

        btnTargetPrev = new FlatButton(BTN_TARGET_PREV, left + TARGET_PREV_X, top + 24, 11, 20, "<");
        btnTargetNext = new FlatButton(BTN_TARGET_NEXT, left + TARGET_NEXT_X, top + 24, 11, 20, ">");

        btnErase = new FlatButton(
            BTN_ERASE,
            left + 10,
            top + ACTION_Y,
            174,
            20,
            tr("gui.ocriscv.data_eraser.erase", "Erase Data"));
        btnErase.danger = true;

        btnRefresh = new FlatButton(
            BTN_REFRESH,
            left + 188,
            top + ACTION_Y,
            50,
            20,
            tr("gui.ocriscv.data_eraser.refresh", "Refresh"));

        btnConfirm = new FlatButton(
            BTN_CONFIRM,
            left + 10,
            top + ACTION_Y,
            158,
            20,
            tr("gui.ocriscv.data_eraser.confirm", "Confirm Erase?"));
        btnConfirm.danger = true;
        btnConfirm.pulsing = true;

        btnCancel = new FlatButton(
            BTN_CANCEL,
            left + 172,
            top + ACTION_Y,
            66,
            20,
            tr("gui.ocriscv.data_eraser.cancel", "Cancel"));

        this.buttonList.add(btnTargetPrev);
        this.buttonList.add(btnTargetNext);
        this.buttonList.add(btnErase);
        this.buttonList.add(btnRefresh);
        this.buttonList.add(btnConfirm);
        this.buttonList.add(btnCancel);

        updateButtonStates();
        sendAction(PacketDataEraserAction.ACTION_REFRESH, false);
    }

    @Override
    public void onGuiClosed() {
        confirmArmed = false;
        super.onGuiClosed();
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        String currentFp = computeSlotFingerprint(eraser.getStackInSlot(TileEntityDataEraser.SLOT_HDD));
        if (!currentFp.equals(lastSlotFingerprint)) {
            lastSlotFingerprint = currentFp;
            // Disarm confirmation immediately if HDD in slot 0 changed or was removed
            confirmArmed = false;
        }
        if (confirmArmed && !canEraseSelected()) {
            confirmArmed = false;
        }
        updateButtonStates();
    }

    private void updateButtonStates() {
        if (btnErase == null) {
            return;
        }
        boolean canCycle = targets.size() > 1;
        btnTargetPrev.enabled = canCycle;
        btnTargetNext.enabled = canCycle;

        boolean canErase = canEraseSelected();
        if (confirmArmed && !canErase) {
            confirmArmed = false;
        }

        btnErase.visible = !confirmArmed;
        btnErase.enabled = !confirmArmed && canErase;

        btnRefresh.visible = !confirmArmed;
        btnRefresh.enabled = !confirmArmed;

        btnConfirm.visible = confirmArmed;
        btnConfirm.enabled = confirmArmed && canErase;

        btnCancel.visible = confirmArmed;
        btnCancel.enabled = confirmArmed;
    }

    private TargetInfo getSelectedTarget() {
        if (targets.isEmpty() || selectedTargetIndex < 0 || selectedTargetIndex >= targets.size()) {
            return null;
        }
        return targets.get(selectedTargetIndex);
    }

    private String getEffectiveTargetId() {
        TargetInfo selected = getSelectedTarget();
        return selected != null ? selected.targetId : TileEntityDataEraser.TARGET_LOCAL_HDD;
    }

    private boolean canEraseSelected() {
        TargetInfo selected = getSelectedTarget();
        if (selected == null || !selected.present || !selected.ready || selected.inUseByVm) {
            return false;
        }
        return eraser.getEnergyStored() >= TileEntityDataEraser.ERASE_ENERGY_COST;
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (button == null || !button.enabled) {
            return;
        }
        if (button.id == BTN_TARGET_PREV) {
            cycleTarget(-1);
        } else if (button.id == BTN_TARGET_NEXT) {
            cycleTarget(1);
        } else if (button.id == BTN_ERASE) {
            if (canEraseSelected()) {
                confirmArmed = true;
                updateButtonStates();
            }
        } else if (button.id == BTN_CANCEL) {
            confirmArmed = false;
            updateButtonStates();
        } else if (button.id == BTN_CONFIRM) {
            if (confirmArmed && canEraseSelected()) {
                confirmArmed = false;
                sendAction(PacketDataEraserAction.ACTION_ERASE, true);
                updateButtonStates();
            }
        } else if (button.id == BTN_REFRESH) {
            confirmArmed = false;
            sendAction(PacketDataEraserAction.ACTION_REFRESH, false);
            updateButtonStates();
        }
    }

    private void cycleTarget(int delta) {
        if (targets.size() <= 1) {
            selectedTargetIndex = 0;
            selectedTargetId = TileEntityDataEraser.TARGET_LOCAL_HDD;
            confirmArmed = false;
            updateButtonStates();
            return;
        }
        userPickedTarget = true;
        confirmArmed = false;
        selectedTargetIndex = (selectedTargetIndex + delta) % targets.size();
        if (selectedTargetIndex < 0) {
            selectedTargetIndex += targets.size();
        }
        selectedTargetId = targets.get(selectedTargetIndex).targetId;
        updateButtonStates();
    }

    private int findTargetIndexById(String id) {
        if (id == null) {
            return -1;
        }
        for (int i = 0; i < targets.size(); i++) {
            if (id.equals(targets.get(i).targetId)) {
                return i;
            }
        }
        return -1;
    }

    private int findFirstReadyRaidIndex() {
        for (int i = 1; i < targets.size(); i++) {
            TargetInfo t = targets.get(i);
            if (t.isRaid && t.ready && !t.inUseByVm) {
                return i;
            }
        }
        return targets.size() > 1 ? 1 : 0;
    }

    private void sendAction(int action, boolean confirmed) {
        OcRiscVNetwork.INSTANCE.sendToServer(
            new PacketDataEraserAction(
                action,
                eraser.xCoord,
                eraser.yCoord,
                eraser.zCoord,
                getEffectiveTargetId(),
                confirmed));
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

        // Title header strip with subtle crimson hazard underline
        drawRect(left + 1, top + 1, left + xSize - 1, top + 15, 0xFF151921);
        drawHorizontalLine(left + 1, left + xSize - 2, top + 15, confirmArmed ? 0xFFB83232 : 0xFF4B2830);

        // HDD slot 0 frame (bright crimson when armed/active, industrial steel otherwise)
        int slotAccent = (confirmArmed || eraser.isActivelyErasing()) ? 0xFFC73434 : 0xFF5A343C;
        drawRect(
            left + ContainerDataEraser.HDD_SLOT_X - 2,
            top + ContainerDataEraser.HDD_SLOT_Y - 2,
            left + ContainerDataEraser.HDD_SLOT_X + 18,
            top + ContainerDataEraser.HDD_SLOT_Y + 18,
            slotAccent);
        drawSlotBox(left + ContainerDataEraser.HDD_SLOT_X, top + ContainerDataEraser.HDD_SLOT_Y);

        // Target selector box
        drawRecessedBox(left + TARGET_BOX_X, top + TARGET_BOX_Y, TARGET_BOX_W, TARGET_BOX_H);

        // Target details & world-save disk usage panel
        drawRecessedBox(left + DETAILS_X, top + DETAILS_Y, DETAILS_W, DETAILS_H);
        if (confirmArmed) {
            drawHorizontalLine(left + DETAILS_X, left + DETAILS_X + DETAILS_W - 1, top + DETAILS_Y, 0xFFD94A4A);
            drawHorizontalLine(
                left + DETAILS_X,
                left + DETAILS_X + DETAILS_W - 1,
                top + DETAILS_Y + DETAILS_H - 1,
                0xFFD94A4A);
        }

        // OC Energy bar
        double stored = eraser.getEnergyStored();
        double cap = Math.max(1.0D, eraser.getEnergyCapacity());
        int energyFill = (int) Math.round((stored / cap) * (ENERGY_BAR_W - 2));
        energyFill = Math.max(0, Math.min(ENERGY_BAR_W - 2, energyFill));
        drawRecessedBox(left + ENERGY_BAR_X, top + ENERGY_BAR_Y, ENERGY_BAR_W, ENERGY_BAR_H);
        if (energyFill > 0) {
            boolean enough = stored >= TileEntityDataEraser.ERASE_ENERGY_COST;
            int topCol = enough ? 0xFF1FA6D8 : 0xFFD68C2E;
            int botCol = enough ? 0xFF126E99 : 0xFF8C5314;
            drawGradientRect(
                left + ENERGY_BAR_X + 1,
                top + ENERGY_BAR_Y + 1,
                left + ENERGY_BAR_X + 1 + energyFill,
                top + ENERGY_BAR_Y + ENERGY_BAR_H - 1,
                topCol,
                botCol);
        }

        // Status strip
        drawRecessedBox(left + 10, top + STATUS_Y - 2, xSize - 20, 13);

        // Player inventory & hotbar slot boxes
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                drawSlotBox(
                    left + ContainerDataEraser.PLAYER_INV_X + col * 18,
                    top + ContainerDataEraser.PLAYER_INV_Y + row * 18);
            }
        }
        for (int col = 0; col < 9; col++) {
            drawSlotBox(
                left + ContainerDataEraser.PLAYER_INV_X + col * 18,
                top + ContainerDataEraser.PLAYER_HOTBAR_Y);
        }
    }

    @Override
    protected void drawGuiContainerForegroundLayer(int mouseX, int mouseY) {
        // Title
        String title = tr("gui.ocriscv.data_eraser.title", "Hard Drive Data Eraser");
        int titleX = (xSize - fontRendererObj.getStringWidth(title)) / 2;
        fontRendererObj.drawStringWithShadow(title, titleX, 4, 0xFFE6ECF5);

        TargetInfo selected = getSelectedTarget();
        int targetTextX = TARGET_BOX_X + 4;
        int targetMaxW = TARGET_BOX_W - 8;

        // Target selector header lines
        if (selected != null && selected.isRaid) {
            String badge;
            int line1Color;
            if (!selected.ready) {
                badge = tr("gui.ocriscv.data_eraser.raid_incomplete", "Incomplete") + " " + selected.filledSlots + "/3";
                line1Color = 0xFFFFB74D;
            } else if (selected.inUseByVm) {
                badge = tr("gui.ocriscv.data_eraser.vm_busy", "VM Busy");
                line1Color = 0xFFFF6B6B;
            } else {
                badge = tr("gui.ocriscv.data_eraser.ready_badge", "Ready");
                line1Color = 0xFF55E07B;
            }
            String line1 = selected.displayName + " [" + badge + "]";
            String lbl = !selected.label.isEmpty() ? selected.label : TileEntityDataEraser.DEFAULT_RAID_LABEL;
            String line2 = tr("gui.ocriscv.data_eraser.label", "Label") + ": "
                + lbl
                + "  ("
                + selected.rx
                + ","
                + selected.ry
                + ","
                + selected.rz
                + ")";
            fontRendererObj.drawString(fontRendererObj.trimStringToWidth(line1, targetMaxW), targetTextX, 24, line1Color);
            fontRendererObj
                .drawString(fontRendererObj.trimStringToWidth(line2, targetMaxW), targetTextX, 35, 0xFFB8C6D8);
        } else if (selected != null && selected.present) {
            String badge;
            int line1Color;
            if (!selected.ready) {
                badge = tr("gui.ocriscv.data_eraser.invalid_badge", "Invalid");
                line1Color = 0xFFFF6B6B;
            } else if (selected.inUseByVm) {
                badge = tr("gui.ocriscv.data_eraser.vm_busy", "VM Busy");
                line1Color = 0xFFFF6B6B;
            } else {
                badge = tr("gui.ocriscv.data_eraser.ready_badge", "Ready");
                line1Color = 0xFF8BE2FF;
            }
            String line1 = selected.displayName + " [" + badge + "]";
            String line2 = !selected.label.isEmpty()
                ? tr("gui.ocriscv.data_eraser.label", "Label") + ": " + selected.label
                : tr("gui.ocriscv.data_eraser.unlabeled", "Unlabeled");
            fontRendererObj.drawString(fontRendererObj.trimStringToWidth(line1, targetMaxW), targetTextX, 24, line1Color);
            fontRendererObj
                .drawString(fontRendererObj.trimStringToWidth(line2, targetMaxW), targetTextX, 35, 0xFFB8C6D8);
        } else {
            String noHdd = tr("gui.ocriscv.data_eraser.no_hdd", "Insert OC HDD (T1-T3 / Large)");
            int raidCount = Math.max(0, targets.size() - 1);
            String sub = raidCount > 0
                ? tr("gui.ocriscv.data_eraser.use_raid_hint", "Or click < / > for RAID") + " (" + raidCount + ")"
                : tr("gui.ocriscv.data_eraser.target_hint", "Supports OC HDD & Network RAID");
            fontRendererObj.drawString(fontRendererObj.trimStringToWidth(noHdd, targetMaxW), targetTextX, 24, 0xFFFFB74D);
            fontRendererObj.drawString(fontRendererObj.trimStringToWidth(sub, targetMaxW), targetTextX, 35, 0xFF7B8798);
        }

        // Details & World-Save Usage panel
        int detX = DETAILS_X + 5;
        int detMaxW = DETAILS_W - 10;
        if (selected != null && selected.present) {
            String tierLabel = tr("gui.ocriscv.data_eraser.capacity", "Capacity") + ": " + selected.tierInfo;
            fontRendererObj.drawString(
                fontRendererObj.trimStringToWidth(tierLabel, detMaxW),
                detX,
                DETAILS_Y + 4,
                0xFFD8E2EE);

            String uuidPrefix = formatUuidPrefix(selected.uuid);
            String uuidLine = "UUID: " + uuidPrefix;
            fontRendererObj.drawString(
                fontRendererObj.trimStringToWidth(uuidLine, detMaxW),
                detX,
                DETAILS_Y + 15,
                0xFF9BA8B8);

            String usageText;
            int usageColor;
            if (selected.inUseByVm) {
                usageText = tr(
                    TileEntityDataEraser.STATUS_KEY_VM_IN_USE,
                    "Cannot erase: disk/RAID is in use by a running VM");
                usageColor = 0xFFFF6B6B;
            } else {
                String usedSize = selected.worldSaveBytes > 0L ? formatWorldSaveUsage(selected.worldSaveBytes)
                    : tr("gui.ocriscv.data_eraser.empty_disk", "0 B (Empty)");
                usageText = tr("gui.ocriscv.data_eraser.world_usage", "World Save Data") + ": " + usedSize;
                usageColor = selected.worldSaveBytes > 0L ? 0xFFFFC857 : 0xFF55E07B;
            }
            fontRendererObj.drawString(
                fontRendererObj.trimStringToWidth(usageText, detMaxW),
                detX,
                DETAILS_Y + 26,
                usageColor);
        } else {
            String idle1 = tr("gui.ocriscv.data_eraser.select_prompt", "Insert an HDD in slot or select a RAID.");
            String idle2 = tr(
                "gui.ocriscv.data_eraser.wipe_scope",
                "Deletes both OC filesystem & RISC-V .svhd world data.");
            fontRendererObj
                .drawString(fontRendererObj.trimStringToWidth(idle1, detMaxW), detX, DETAILS_Y + 8, 0xFF9BA8B8);
            fontRendererObj
                .drawString(fontRendererObj.trimStringToWidth(idle2, detMaxW), detX, DETAILS_Y + 21, 0xFF7B8798);
        }

        // OC Energy bar text
        String energyPrefix = tr("gui.ocriscv.data_eraser.energy", "OC Energy");
        String energyText = energyPrefix + ": "
            + Math.round(eraser.getEnergyStored())
            + " / "
            + Math.round(eraser.getEnergyCapacity());
        int etx = ENERGY_BAR_X + (ENERGY_BAR_W - fontRendererObj.getStringWidth(energyText)) / 2;
        fontRendererObj.drawStringWithShadow(energyText, etx, ENERGY_BAR_Y + 1, 0xFFFFFFFF);

        // Status strip text (shows explicit danger warning while confirmation is armed)
        String statusDisplay;
        int statusColor;
        if (confirmArmed) {
            statusDisplay = tr(
                "gui.ocriscv.data_eraser.confirm_warning",
                "WARNING: Permanently wipes all disk & world-save data!");
            statusColor = 0xFFFF6B6B;
        } else {
            statusDisplay = resolveLocalizedStatus(syncedStatusKey, syncedStatusArg, syncedStatusFallback);
            statusColor = pickStatusColor(syncedStatusKey);
        }
        fontRendererObj.drawString(fontRendererObj.trimStringToWidth(statusDisplay, xSize - 26), 13, STATUS_Y, statusColor);

        // Hover tooltips
        if (mc != null && mc.thePlayer != null && mc.thePlayer.inventory.getItemStack() == null) {
            drawHoverTooltips(mouseX - this.guiLeft, mouseY - this.guiTop, selected);
        }
    }

    private void drawHoverTooltips(int relX, int relY, TargetInfo selected) {
        if (relX >= TARGET_BOX_X && relX < TARGET_BOX_X + TARGET_BOX_W
            && relY >= TARGET_BOX_Y
            && relY < TARGET_BOX_Y + TARGET_BOX_H) {
            List<String> lines = new ArrayList<String>(6);
            if (selected != null && selected.isRaid) {
                lines.add("\u00a7b" + selected.displayName + " (OpenComputers RAID)");
                lines.add("\u00a77" + tr("gui.ocriscv.data_eraser.capacity", "Capacity") + ": \u00a7f" + selected.tierInfo);
                lines.add(
                    "\u00a77" + tr("gui.ocriscv.data_eraser.label", "Label")
                        + ": \u00a7f"
                        + (selected.label.isEmpty() ? TileEntityDataEraser.DEFAULT_RAID_LABEL : selected.label));
                lines.add("\u00a77UUID: \u00a7f" + formatUuidPrefix(selected.uuid));
                lines.add(
                    "\u00a77" + tr("gui.ocriscv.data_eraser.world_usage", "World Save Data")
                        + ": \u00a7e"
                        + formatWorldSaveUsage(selected.worldSaveBytes));
                if (selected.inUseByVm) {
                    lines.add(
                        "\u00a7c" + tr(
                            TileEntityDataEraser.STATUS_KEY_VM_IN_USE,
                            "Cannot erase: disk/RAID is in use by a running VM"));
                }
            } else if (selected != null && selected.present) {
                lines.add("\u00a7b" + selected.displayName);
                lines.add("\u00a77" + tr("gui.ocriscv.data_eraser.capacity", "Capacity") + ": \u00a7f" + selected.tierInfo);
                lines.add("\u00a77UUID: \u00a7f" + formatUuidPrefix(selected.uuid));
                lines.add(
                    "\u00a77" + tr("gui.ocriscv.data_eraser.world_usage", "World Save Data")
                        + ": \u00a7e"
                        + formatWorldSaveUsage(selected.worldSaveBytes));
                if (selected.inUseByVm) {
                    lines.add(
                        "\u00a7c" + tr(
                            TileEntityDataEraser.STATUS_KEY_VM_IN_USE,
                            "Cannot erase: disk/RAID is in use by a running VM"));
                }
            } else {
                lines.add("\u00a7b" + tr("gui.ocriscv.data_eraser.slot_tooltip_title", "HDD / RAID Target"));
                lines.add(
                    "\u00a77" + tr(
                        "gui.ocriscv.data_eraser.slot_tooltip_desc",
                        "Accepts vanilla OC HDDs (T1-T3), Large HDDs (128 MB - 64 GB), and connected OC RAIDs."));
                lines.add(
                    "\u00a7e" + tr(
                        "gui.ocriscv.data_eraser.cost_hint",
                        "Cost: 100 OC energy per wipe."));
            }
            drawHoveringText(lines, relX, relY, fontRendererObj);
        }
    }

    private static String computeSlotFingerprint(ItemStack stack) {
        if (stack == null || stack.getItem() == null) {
            return "";
        }
        String addr = TileEntityDataEraser.readHddAddress(stack);
        String lbl = TileEntityDataEraser.readHddLabel(stack);
        return stack.getItem()
            .getUnlocalizedName() + ":"
            + stack.getItemDamage()
            + ":"
            + (addr != null ? addr : "")
            + ":"
            + (lbl != null ? lbl : "");
    }

    private static String formatUuidPrefix(String uuid) {
        if (uuid == null || uuid.isEmpty()) {
            return tr("gui.ocriscv.data_eraser.uuid_none", "(uninitialized)");
        }
        return uuid.length() > 13 ? uuid.substring(0, 13) + "..." : uuid;
    }

    private static String formatWorldSaveUsage(long bytes) {
        if (bytes <= 0L) {
            return "0 B";
        }
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kib = bytes / 1024.0D;
        if (kib < 1024.0D) {
            return String.format(Locale.ROOT, "%.1f KiB", kib);
        }
        double mib = kib / 1024.0D;
        if (mib < 1024.0D) {
            return String.format(Locale.ROOT, "%.2f MiB", mib);
        }
        return ItemLargeHdd.formatByteSize(bytes);
    }

    private static String resolveLocalizedStatus(String key, String arg, String fallback) {
        if (key != null && !key.isEmpty() && StatCollector.canTranslate(key)) {
            if (arg != null && !arg.isEmpty()) {
                return StatCollector.translateToLocalFormatted(key, arg);
            }
            return StatCollector.translateToLocal(key);
        }
        return (fallback != null && !fallback.isEmpty()) ? fallback : "Ready";
    }

    private static int pickStatusColor(String statusKey) {
        if (TileEntityDataEraser.STATUS_KEY_ERASED_HDD.equals(statusKey)
            || TileEntityDataEraser.STATUS_KEY_ERASED_RAID.equals(statusKey)) {
            return 0xFF55E07B;
        }
        if (TileEntityDataEraser.STATUS_KEY_VM_IN_USE.equals(statusKey)
            || TileEntityDataEraser.STATUS_KEY_DOWNLOAD_IN_USE.equals(statusKey)
            || TileEntityDataEraser.STATUS_KEY_INVALID_UUID.equals(statusKey)
            || TileEntityDataEraser.STATUS_KEY_NO_WORLD_DIR.equals(statusKey)
            || TileEntityDataEraser.STATUS_KEY_DELETE_PARTIAL.equals(statusKey)
            || TileEntityDataEraser.STATUS_KEY_RAID_NOT_FOUND.equals(statusKey)) {
            return 0xFFFF6B6B;
        }
        if (TileEntityDataEraser.STATUS_KEY_NO_POWER.equals(statusKey)
            || TileEntityDataEraser.STATUS_KEY_NO_HDD.equals(statusKey)
            || TileEntityDataEraser.STATUS_KEY_RAID_INCOMPLETE.equals(statusKey)
            || TileEntityDataEraser.STATUS_KEY_UNCONFIRMED.equals(statusKey)) {
            return 0xFFFFD166;
        }
        return 0xFFAAD7F5;
    }

    private void drawRecessedBox(int x, int y, int w, int h) {
        drawRect(x, y, x + w, y + h, 0xFF0E1117);
        drawHorizontalLine(x, x + w - 1, y, 0xFF07090D);
        drawVerticalLine(x, y, y + h - 1, 0xFF07090D);
        drawHorizontalLine(x, x + w - 1, y + h - 1, 0xFF333B49);
        drawVerticalLine(x + w - 1, y, y + h - 1, 0xFF333B49);
    }

    private void drawSlotBox(int x, int y) {
        drawRect(x - 1, y - 1, x + 17, y + 17, 0xFF11151D);
        drawHorizontalLine(x - 1, x + 16, y - 1, 0xFF07090D);
        drawVerticalLine(x - 1, y - 1, y + 16, 0xFF07090D);
        drawHorizontalLine(x - 1, x + 16, y + 16, 0xFF394252);
        drawVerticalLine(x + 16, y - 1, y + 16, 0xFF394252);
    }

    private static String tr(String key, String fallback) {
        if (StatCollector.canTranslate(key)) {
            return StatCollector.translateToLocal(key);
        }
        return fallback;
    }

    private static final class FlatButton extends GuiButton {

        boolean danger;
        boolean pulsing;

        FlatButton(int id, int x, int y, int w, int h, String text) {
            super(id, x, y, w, h, text);
        }

        @Override
        public void drawButton(Minecraft mc, int mouseX, int mouseY) {
            if (!this.visible) {
                return;
            }
            this.field_146123_n = mouseX >= this.xPosition && mouseY >= this.yPosition
                && mouseX < this.xPosition + this.width
                && mouseY < this.yPosition + this.height;
            int bgTop;
            int bgBot;
            int border;
            int textColor;
            if (!this.enabled) {
                bgTop = 0xFF1D2129;
                bgBot = 0xFF171A21;
                border = 0xFF2B313D;
                textColor = 0xFF5D6675;
            } else if (this.danger) {
                boolean pulseHi = this.pulsing && (((System.currentTimeMillis() / 350L) & 1L) == 0L);
                bgTop = (this.field_146123_n || pulseHi) ? 0xFFB83232 : 0xFF8C2626;
                bgBot = (this.field_146123_n || pulseHi) ? 0xFF881F1F : 0xFF631A1A;
                border = pulseHi ? 0xFFFF7A6B : 0xFFD9534F;
                textColor = 0xFFFFFFFF;
            } else {
                bgTop = this.field_146123_n ? 0xFF345E7D : 0xFF283A4E;
                bgBot = this.field_146123_n ? 0xFF24455E : 0xFF1D2938;
                border = this.field_146123_n ? 0xFF58B8E0 : 0xFF3F4C5E;
                textColor = 0xFFE6ECF5;
            }
            drawRect(
                this.xPosition - 1,
                this.yPosition - 1,
                this.xPosition + this.width + 1,
                this.yPosition + this.height + 1,
                border);
            drawGradientRect(
                this.xPosition,
                this.yPosition,
                this.xPosition + this.width,
                this.yPosition + this.height,
                bgTop,
                bgBot);
            String label = mc.fontRenderer.trimStringToWidth(this.displayString, Math.max(8, this.width - 6));
            int tw = mc.fontRenderer.getStringWidth(label);
            mc.fontRenderer.drawStringWithShadow(
                label,
                this.xPosition + (this.width - tw) / 2,
                this.yPosition + (this.height - 8) / 2,
                textColor);
        }
    }
}
