package com.ocriscv.storage.gui;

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

import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.GL11;

import com.ocriscv.optical.net.OcRiscVNetwork;
import com.ocriscv.storage.DriverLargeHdd;
import com.ocriscv.storage.HddTier;
import com.ocriscv.storage.ItemLargeHdd;
import com.ocriscv.storage.TileEntityDataDownloader;
import com.ocriscv.storage.net.PacketDataDownloaderAction;
import com.ocriscv.storage.net.PacketDataDownloaderSync;
import com.ocriscv.storage.net.PacketDataDownloaderSync.DiskImageInfo;
import com.ocriscv.storage.net.PacketDataDownloaderSync.RaidTargetInfo;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Programmatic dark-industrial GUI for {@link TileEntityDataDownloader}.
 *
 * <p>
 * Displays the inserted Large HDD bay + capacity/label/image readout, a mouse-wheel scrollable
 * virtual disk image list (filename, format badge, virtual vs file size, green {@code Fits} / red
 * {@code Too Large} / red {@code Invalid} status), Refresh / Download / Cancel buttons, live OC
 * energy bar, and live progress bar with percentage, MB/s speed, and status readout.
 */
@SideOnly(Side.CLIENT)
public class GuiDataDownloader extends GuiContainer {

    private static final int BTN_DOWNLOAD_CANCEL = 1;
    private static final int BTN_REFRESH = 2;
    private static final int BTN_SCROLL_UP = 3;
    private static final int BTN_SCROLL_DOWN = 4;
    private static final int BTN_TARGET_PREV = 5;
    private static final int BTN_TARGET_NEXT = 6;

    private static final int TARGET_PREV_X = 36;
    private static final int TARGET_BOX_X = 49;
    private static final int TARGET_BOX_Y = 21;
    private static final int TARGET_BOX_W = 112;
    private static final int TARGET_BOX_H = 22;
    private static final int TARGET_NEXT_X = 163;

    private static final int PROGRESS_X = 10;
    private static final int PROGRESS_Y = 48;
    private static final int PROGRESS_W = 228;
    private static final int PROGRESS_H = 11;

    private static final int ENERGY_BAR_X = 10;
    private static final int ENERGY_BAR_Y = 63;
    private static final int ENERGY_BAR_W = 228;
    private static final int ENERGY_BAR_H = 10;

    private static final int LIST_X = 10;
    private static final int LIST_Y = 78;
    private static final int LIST_W = 208;
    private static final int LIST_ROW_H = 12;
    private static final int LIST_VISIBLE_ROWS = 6;
    private static final int LIST_H = LIST_ROW_H * LIST_VISIBLE_ROWS;

    private static final int STATUS_Y = 154;

    private final TileEntityDataDownloader downloader;
    private final List<DiskImageInfo> images = new ArrayList<DiskImageInfo>();
    private final List<RaidTargetInfo> raids = new ArrayList<RaidTargetInfo>();

    private String selectedImageName = "";
    private String selectedTargetId = TileEntityDataDownloader.TARGET_LOCAL_HDD;
    private int selectedTargetIndex; // 0 = Local HDD, 1..raids.size() = connected OC RAIDs
    private boolean userPickedTarget;
    private String syncedStatus = "Ready";
    private int scrollOffset;

    private FlatButton btnDownloadCancel;
    private FlatButton btnRefresh;
    private FlatButton btnScrollUp;
    private FlatButton btnScrollDown;
    private FlatButton btnTargetPrev;
    private FlatButton btnTargetNext;

    public GuiDataDownloader(InventoryPlayer playerInv, TileEntityDataDownloader downloader) {
        super(new ContainerDataDownloader(playerInv, downloader));
        this.downloader = downloader;
        this.xSize = ContainerDataDownloader.GUI_WIDTH;
        this.ySize = ContainerDataDownloader.GUI_HEIGHT;
        this.syncedStatus = downloader.getLastStatus();
        String active = downloader.getActiveImageName();
        if (active != null && !active.isEmpty()) {
            this.selectedImageName = active;
        }
        String activeTarget = downloader.getActiveTargetId();
        if (activeTarget != null && !activeTarget.isEmpty()) {
            this.selectedTargetId = activeTarget;
        }
    }

    /**
     * Client-only handler invoked via {@code ClientProxy.handleDataDownloaderSync(...)} on S2C sync.
     */
    public static void handleServerSync(int x, int y, int z, String activeImage, String activeTargetId, String status,
        List<DiskImageInfo> entries, List<RaidTargetInfo> raidEntries) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.theWorld != null) {
            TileEntity te = mc.theWorld.getTileEntity(x, y, z);
            if (te instanceof TileEntityDataDownloader) {
                TileEntityDataDownloader tile = (TileEntityDataDownloader) te;
                tile.setClientActiveImage(activeImage);
                tile.setClientActiveTargetId(activeTargetId);
                if (status != null && !status.isEmpty()) {
                    tile.setClientStatus(status);
                }
            }
        }
        if (mc != null && mc.currentScreen instanceof GuiDataDownloader) {
            GuiDataDownloader gui = (GuiDataDownloader) mc.currentScreen;
            if (gui.downloader.xCoord == x && gui.downloader.yCoord == y && gui.downloader.zCoord == z) {
                gui.applyServerSync(activeImage, activeTargetId, status, entries, raidEntries);
            }
        }
    }

    private void applyServerSync(String activeImage, String activeTargetId, String status, List<DiskImageInfo> entries,
        List<RaidTargetInfo> raidEntries) {
        images.clear();
        if (entries != null) {
            images.addAll(entries);
        }
        raids.clear();
        if (raidEntries != null) {
            raids.addAll(raidEntries);
        }
        if (activeImage != null && !activeImage.isEmpty()) {
            selectedImageName = activeImage;
        } else if (findRowIndex(selectedImageName) < 0) {
            selectedImageName = images.isEmpty() ? "" : images.get(0).name;
        }

        // Reconcile target selection (active download target > explicit user choice > sensible default)
        if (activeTargetId != null && !activeTargetId.isEmpty()) {
            int rIdx = findRaidIndexByUuid(activeTargetId);
            if (rIdx >= 0) {
                selectedTargetIndex = rIdx + 1;
                selectedTargetId = raids.get(rIdx).raidUuid;
            } else {
                selectedTargetIndex = 0;
                selectedTargetId = TileEntityDataDownloader.TARGET_LOCAL_HDD;
            }
        } else if (selectedTargetIndex > 0) {
            int rIdx = findRaidIndexByUuid(selectedTargetId);
            if (rIdx >= 0) {
                selectedTargetIndex = rIdx + 1;
                selectedTargetId = raids.get(rIdx).raidUuid;
            } else if (selectedTargetIndex <= raids.size()) {
                selectedTargetId = raids.get(selectedTargetIndex - 1).raidUuid;
            } else {
                selectedTargetIndex = 0;
                selectedTargetId = TileEntityDataDownloader.TARGET_LOCAL_HDD;
            }
        } else if (!userPickedTarget) {
            ItemStack hdd = downloader.getStackInSlot(TileEntityDataDownloader.SLOT_HDD);
            if ((hdd == null || !TileEntityDataDownloader.isLargeHdd(hdd)) && !raids.isEmpty()) {
                int preferred = findFirstReadyRaidIndex();
                if (preferred >= 0) {
                    selectedTargetIndex = preferred + 1;
                    selectedTargetId = raids.get(preferred).raidUuid;
                }
            }
        }

        int maxScroll = Math.max(0, images.size() - LIST_VISIBLE_ROWS);
        if (scrollOffset > maxScroll) {
            scrollOffset = maxScroll;
        }
        if (status != null && !status.isEmpty()) {
            syncedStatus = status;
        }
        updateButtonStates();
    }

    @Override
    @SuppressWarnings("unchecked")
    public void initGui() {
        super.initGui();
        this.buttonList.clear();

        int left = this.guiLeft;
        int top = this.guiTop;

        btnTargetPrev = new FlatButton(BTN_TARGET_PREV, left + TARGET_PREV_X, top + 22, 11, 20, "<");
        btnTargetNext = new FlatButton(BTN_TARGET_NEXT, left + TARGET_NEXT_X, top + 22, 11, 20, ">");
        btnDownloadCancel = new FlatButton(
            BTN_DOWNLOAD_CANCEL,
            left + 178,
            top + 22,
            60,
            20,
            tr("gui.ocriscv.data_downloader.download", "Download"));
        btnScrollUp = new FlatButton(BTN_SCROLL_UP, left + 221, top + LIST_Y, 17, 22, "^");
        btnRefresh = new FlatButton(BTN_REFRESH, left + 221, top + LIST_Y + 25, 17, 22, "R");
        btnScrollDown = new FlatButton(BTN_SCROLL_DOWN, left + 221, top + LIST_Y + 50, 17, 22, "v");

        this.buttonList.add(btnTargetPrev);
        this.buttonList.add(btnTargetNext);
        this.buttonList.add(btnDownloadCancel);
        this.buttonList.add(btnScrollUp);
        this.buttonList.add(btnRefresh);
        this.buttonList.add(btnScrollDown);

        updateButtonStates();
        sendAction(PacketDataDownloaderAction.ACTION_REFRESH);
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        String teStatus = downloader.getLastStatus();
        if (teStatus != null && !teStatus.isEmpty()) {
            syncedStatus = teStatus;
        }
        if (downloader.isBusy()) {
            String active = downloader.getActiveImageName();
            if (active != null && !active.isEmpty()) {
                selectedImageName = active;
            }
            String activeTarget = downloader.getActiveTargetId();
            if (activeTarget != null && !activeTarget.isEmpty()) {
                int rIdx = findRaidIndexByUuid(activeTarget);
                if (rIdx >= 0) {
                    selectedTargetIndex = rIdx + 1;
                    selectedTargetId = raids.get(rIdx).raidUuid;
                }
            }
        }
        updateButtonStates();
    }

    private void updateButtonStates() {
        if (btnDownloadCancel == null) {
            return;
        }
        boolean busy = downloader.isBusy();
        int maxScroll = Math.max(0, images.size() - LIST_VISIBLE_ROWS);
        btnScrollUp.enabled = scrollOffset > 0;
        btnScrollDown.enabled = scrollOffset < maxScroll;
        btnRefresh.enabled = true;
        boolean canCycleTarget = !busy && !raids.isEmpty();
        if (btnTargetPrev != null) {
            btnTargetPrev.enabled = canCycleTarget;
        }
        if (btnTargetNext != null) {
            btnTargetNext.enabled = canCycleTarget;
        }

        if (busy) {
            btnDownloadCancel.displayString = tr("gui.ocriscv.data_downloader.cancel", "Cancel");
            btnDownloadCancel.danger = true;
            btnDownloadCancel.enabled = true;
        } else {
            btnDownloadCancel.displayString = tr("gui.ocriscv.data_downloader.download", "Download");
            btnDownloadCancel.danger = false;
            btnDownloadCancel.enabled = canStartSelected();
        }
    }

    private RaidTargetInfo getSelectedRaid() {
        if (selectedTargetIndex <= 0 || selectedTargetIndex > raids.size()) {
            return null;
        }
        return raids.get(selectedTargetIndex - 1);
    }

    private String getEffectiveTargetId() {
        RaidTargetInfo raid = getSelectedRaid();
        return raid != null ? raid.raidUuid : TileEntityDataDownloader.TARGET_LOCAL_HDD;
    }

    private long getActiveTargetCapacityBytes() {
        RaidTargetInfo raid = getSelectedRaid();
        if (raid != null) {
            return raid.capacityBytes;
        }
        ItemStack hdd = downloader.getStackInSlot(TileEntityDataDownloader.SLOT_HDD);
        if (hdd != null && TileEntityDataDownloader.isLargeHdd(hdd)) {
            return ItemLargeHdd.getTier(hdd)
                .getCapacityBytes();
        }
        return 0L;
    }

    private boolean isActiveTargetReady() {
        RaidTargetInfo raid = getSelectedRaid();
        if (raid != null) {
            return raid.ready && !raid.inUseByVm && raid.capacityBytes > 0L;
        }
        ItemStack hdd = downloader.getStackInSlot(TileEntityDataDownloader.SLOT_HDD);
        return hdd != null && TileEntityDataDownloader.isLargeHdd(hdd);
    }

    private boolean canStartSelected() {
        if (!isActiveTargetReady()) {
            return false;
        }
        if (downloader.getEnergyStored() < TileEntityDataDownloader.START_COST) {
            return false;
        }
        DiskImageInfo selected = getSelectedEntry();
        if (selected == null || !selected.valid) {
            return false;
        }
        long targetCap = getActiveTargetCapacityBytes();
        if (targetCap <= 0L) {
            return false;
        }
        return !selected.exactSize || selected.virtualSizeBytes <= targetCap;
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (button == null || !button.enabled) {
            return;
        }
        if (button.id == BTN_DOWNLOAD_CANCEL) {
            if (downloader.isBusy()) {
                sendAction(PacketDataDownloaderAction.ACTION_CANCEL);
            } else {
                sendAction(PacketDataDownloaderAction.ACTION_START);
            }
        } else if (button.id == BTN_REFRESH) {
            sendAction(PacketDataDownloaderAction.ACTION_REFRESH);
        } else if (button.id == BTN_TARGET_PREV) {
            cycleTarget(-1);
        } else if (button.id == BTN_TARGET_NEXT) {
            cycleTarget(1);
        } else if (button.id == BTN_SCROLL_UP) {
            if (scrollOffset > 0) {
                scrollOffset--;
                updateButtonStates();
            }
        } else if (button.id == BTN_SCROLL_DOWN) {
            int maxScroll = Math.max(0, images.size() - LIST_VISIBLE_ROWS);
            if (scrollOffset < maxScroll) {
                scrollOffset++;
                updateButtonStates();
            }
        }
    }

    private void cycleTarget(int delta) {
        int totalTargets = 1 + raids.size();
        if (totalTargets <= 1) {
            selectedTargetIndex = 0;
            selectedTargetId = TileEntityDataDownloader.TARGET_LOCAL_HDD;
            return;
        }
        userPickedTarget = true;
        selectedTargetIndex = (selectedTargetIndex + delta) % totalTargets;
        if (selectedTargetIndex < 0) {
            selectedTargetIndex += totalTargets;
        }
        selectedTargetId = getEffectiveTargetId();
        updateButtonStates();
    }

    private int findRaidIndexByUuid(String uuid) {
        if (uuid == null || uuid.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < raids.size(); i++) {
            if (uuid.equals(raids.get(i).raidUuid)) {
                return i;
            }
        }
        return -1;
    }

    private int findFirstReadyRaidIndex() {
        for (int i = 0; i < raids.size(); i++) {
            RaidTargetInfo r = raids.get(i);
            if (r.ready && !r.inUseByVm) {
                return i;
            }
        }
        return raids.isEmpty() ? -1 : 0;
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) {
        if (mouseButton == 0 && !downloader.isBusy()) {
            int relX = mouseX - this.guiLeft;
            int relY = mouseY - this.guiTop;
            if (relX >= LIST_X && relX < LIST_X + LIST_W && relY >= LIST_Y && relY < LIST_Y + LIST_H) {
                int row = (relY - LIST_Y) / LIST_ROW_H;
                int idx = scrollOffset + row;
                if (idx >= 0 && idx < images.size()) {
                    selectedImageName = images.get(idx).name;
                    updateButtonStates();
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
            if (relX >= LIST_X && relX < LIST_X + LIST_W && relY >= LIST_Y && relY < LIST_Y + LIST_H) {
                int maxScroll = Math.max(0, images.size() - LIST_VISIBLE_ROWS);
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
        OcRiscVNetwork.INSTANCE.sendToServer(
            new PacketDataDownloaderAction(
                action,
                downloader.xCoord,
                downloader.yCoord,
                downloader.zCoord,
                selectedImageName != null ? selectedImageName : "",
                getEffectiveTargetId()));
    }

    private int findRowIndex(String name) {
        if (name == null || name.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < images.size(); i++) {
            if (name.equals(images.get(i).name)) {
                return i;
            }
        }
        return -1;
    }

    private DiskImageInfo getSelectedEntry() {
        int idx = findRowIndex(selectedImageName);
        return idx >= 0 ? images.get(idx) : null;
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

        // HDD slot with cyan/amber accent frame (amber when locked busy)
        int slotAccent = downloader.isBusy() ? 0xFFC78E28 : 0xFF285873;
        drawRect(
            left + ContainerDataDownloader.HDD_SLOT_X - 2,
            top + ContainerDataDownloader.HDD_SLOT_Y - 2,
            left + ContainerDataDownloader.HDD_SLOT_X + 18,
            top + ContainerDataDownloader.HDD_SLOT_Y + 18,
            slotAccent);
        drawSlotBox(left + ContainerDataDownloader.HDD_SLOT_X, top + ContainerDataDownloader.HDD_SLOT_Y);

        // Target selector info panel (Local HDD or connected OC RAID)
        drawRecessedBox(left + TARGET_BOX_X, top + TARGET_BOX_Y, TARGET_BOX_W, TARGET_BOX_H);

        // Progress bar
        int progress = downloader.getProgressPercent();
        int state = downloader.getMachineState();
        int progFill = (progress * (PROGRESS_W - 2)) / 100;
        drawRecessedBox(left + PROGRESS_X, top + PROGRESS_Y, PROGRESS_W, PROGRESS_H);
        if (state != TileEntityDataDownloader.STATE_IDLE && progFill > 0) {
            int topCol = (state == TileEntityDataDownloader.STATE_PAUSED_POWER) ? 0xFFD6A82E : 0xFF2AD68B;
            int botCol = (state == TileEntityDataDownloader.STATE_PAUSED_POWER) ? 0xFF8C6914 : 0xFF168A57;
            drawGradientRect(
                left + PROGRESS_X + 1,
                top + PROGRESS_Y + 1,
                left + PROGRESS_X + 1 + progFill,
                top + PROGRESS_Y + PROGRESS_H - 1,
                topCol,
                botCol);
        }

        // OC Energy bar
        double stored = downloader.getEnergyStored();
        double cap = Math.max(1.0D, downloader.getEnergyCapacity());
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

        // Scrollable disk image list panel
        drawRecessedBox(left + LIST_X, top + LIST_Y, LIST_W, LIST_H);
        int selectedIdx = findRowIndex(selectedImageName);
        for (int row = 0; row < LIST_VISIBLE_ROWS; row++) {
            int idx = scrollOffset + row;
            if (idx >= images.size()) {
                break;
            }
            int rowTop = top + LIST_Y + row * LIST_ROW_H + 1;
            int rowBot = rowTop + LIST_ROW_H - 1;
            if (idx == selectedIdx) {
                drawRect(left + LIST_X + 1, rowTop, left + LIST_X + LIST_W - 1, rowBot, 0xFF234D6E);
            } else if ((row & 1) == 1) {
                drawRect(left + LIST_X + 1, rowTop, left + LIST_X + LIST_W - 1, rowBot, 0xFF13171F);
            }
        }

        // Status strip
        drawRecessedBox(left + 10, top + STATUS_Y - 1, xSize - 20, 11);

        // Player inventory & hotbar slot boxes
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                drawSlotBox(
                    left + ContainerDataDownloader.PLAYER_INV_X + col * 18,
                    top + ContainerDataDownloader.PLAYER_INV_Y + row * 18);
            }
        }
        for (int col = 0; col < 9; col++) {
            drawSlotBox(
                left + ContainerDataDownloader.PLAYER_INV_X + col * 18,
                top + ContainerDataDownloader.PLAYER_HOTBAR_Y);
        }
    }

    @Override
    protected void drawGuiContainerForegroundLayer(int mouseX, int mouseY) {
        // Title
        String title = tr("gui.ocriscv.data_downloader.title", "Data Downloader");
        int titleX = (xSize - fontRendererObj.getStringWidth(title)) / 2;
        fontRendererObj.drawStringWithShadow(title, titleX, 4, 0xFFE6ECF5);

        // Selected target readout (Local HDD slot or connected OC RAID)
        RaidTargetInfo selectedRaid = getSelectedRaid();
        long targetCapBytes = getActiveTargetCapacityBytes();
        int targetTextX = TARGET_BOX_X + 3;
        int targetMaxW = TARGET_BOX_W - 6;
        if (selectedRaid != null) {
            String capStr = selectedRaid.capacityBytes > 0L ? formatCompactRaidCapacity(selectedRaid.capacityBytes)
                : "0 B";
            String badge;
            int line1Color;
            if (!selectedRaid.ready) {
                badge = tr("gui.ocriscv.data_downloader.raid_incomplete", "Incomplete") + " "
                    + selectedRaid.filledSlots
                    + "/3";
                line1Color = 0xFFFFB74D;
            } else if (selectedRaid.inUseByVm) {
                badge = tr("gui.ocriscv.data_downloader.raid_vm_busy", "VM Busy");
                line1Color = 0xFFFF6B6B;
            } else {
                badge = tr("gui.ocriscv.data_downloader.raid_ready", "Ready");
                line1Color = 0xFF55E07B;
            }
            String line1 = "RAID " + capStr + " [" + badge + "]";
            String lbl = (selectedRaid.label != null && !selectedRaid.label.isEmpty()) ? selectedRaid.label : "raid";
            String line2 = lbl + " (" + selectedRaid.x + "," + selectedRaid.y + "," + selectedRaid.z + ")";
            fontRendererObj.drawString(fontRendererObj.trimStringToWidth(line1, targetMaxW), targetTextX, 23, line1Color);
            fontRendererObj
                .drawString(fontRendererObj.trimStringToWidth(line2, targetMaxW), targetTextX, 33, 0xFFB8C6D8);
        } else {
            ItemStack hdd = downloader.getStackInSlot(TileEntityDataDownloader.SLOT_HDD);
            if (hdd != null && TileEntityDataDownloader.isLargeHdd(hdd)) {
                HddTier tier = ItemLargeHdd.getTier(hdd);
                String hddLine1 = "HDD: " + tier.getDisplayCapacity() + " (T" + tier.getDisplayTier() + ")";
                String lbl = DriverLargeHdd.getLabel(hdd);
                String flashed = DriverLargeHdd.getImageName(hdd);
                String hddLine2;
                if (flashed != null && !flashed.isEmpty()) {
                    hddLine2 = "Img: " + flashed;
                } else if (lbl != null && !lbl.isEmpty()) {
                    hddLine2 = "Label: " + lbl;
                } else {
                    hddLine2 = tr("gui.ocriscv.data_downloader.hdd_blank", "Blank / Ready");
                }
                fontRendererObj
                    .drawString(fontRendererObj.trimStringToWidth(hddLine1, targetMaxW), targetTextX, 23, 0xFF8BE2FF);
                fontRendererObj
                    .drawString(fontRendererObj.trimStringToWidth(hddLine2, targetMaxW), targetTextX, 33, 0xFFB8C6D8);
            } else {
                String noHdd = tr("gui.ocriscv.data_downloader.no_hdd", "Insert OC Large HDD");
                String sub = !raids.isEmpty()
                    ? tr("gui.ocriscv.data_downloader.use_raid_hint", "Or click > for RAID") + " (" + raids.size() + ")"
                    : tr("gui.ocriscv.data_downloader.hdd_range", "128 MB - 64 GB (+RAID)");
                fontRendererObj
                    .drawString(fontRendererObj.trimStringToWidth(noHdd, targetMaxW), targetTextX, 23, 0xFFFFB74D);
                fontRendererObj
                    .drawString(fontRendererObj.trimStringToWidth(sub, targetMaxW), targetTextX, 33, 0xFF7B8798);
            }
        }

        // Progress bar text + live speed
        int state = downloader.getMachineState();
        String progText;
        int progColor;
        if (state == TileEntityDataDownloader.STATE_PAUSED_POWER) {
            progText = tr("gui.ocriscv.data_downloader.paused", "PAUSED (Low OC Power)") + " - "
                + downloader.getProgressPercent()
                + "%";
            progColor = 0xFFFFE07A;
        } else if (state == TileEntityDataDownloader.STATE_DOWNLOADING) {
            progText = downloader.getProgressPercent() + "%  (" + formatSpeed(downloader.getSpeedBytesPerSec()) + ")";
            progColor = 0xFFFFFFFF;
        } else {
            progText = tr("gui.ocriscv.data_downloader.idle", "Idle");
            progColor = 0xFF9BA8B8;
        }
        int ptx = PROGRESS_X + (PROGRESS_W - fontRendererObj.getStringWidth(progText)) / 2;
        fontRendererObj.drawStringWithShadow(progText, ptx, PROGRESS_Y + 2, progColor);

        // Energy bar text
        String energyPrefix = tr("gui.ocriscv.data_downloader.energy", "OC Energy");
        String energyText = energyPrefix + ": "
            + Math.round(downloader.getEnergyStored())
            + " / "
            + Math.round(downloader.getEnergyCapacity());
        int etx = ENERGY_BAR_X + (ENERGY_BAR_W - fontRendererObj.getStringWidth(energyText)) / 2;
        fontRendererObj.drawStringWithShadow(energyText, etx, ENERGY_BAR_Y + 1, 0xFFFFFFFF);

        // Image list rows
        if (images.isEmpty()) {
            String emptyMsg = tr("gui.ocriscv.data_downloader.empty", "No images in config/ocriscv/disks/");
            String trim = fontRendererObj.trimStringToWidth(emptyMsg, LIST_W - 8);
            int ex = LIST_X + (LIST_W - fontRendererObj.getStringWidth(trim)) / 2;
            fontRendererObj.drawString(trim, ex, LIST_Y + (LIST_H - 8) / 2, 0xFF7E8A9C);
        } else {
            int selectedIdx = findRowIndex(selectedImageName);
            String fitsStr = tr("gui.ocriscv.data_downloader.fits", "Fits");
            String tooLargeStr = tr("gui.ocriscv.data_downloader.too_large", "Too Large");
            String invalidStr = tr("gui.ocriscv.data_downloader.invalid", "Invalid");

            for (int row = 0; row < LIST_VISIBLE_ROWS; row++) {
                int idx = scrollOffset + row;
                if (idx >= images.size()) {
                    break;
                }
                DiskImageInfo info = images.get(idx);
                int textY = LIST_Y + row * LIST_ROW_H + 2;

                // Format badge
                String badge = "[" + info.formatBadge + "]";
                int badgeColor = pickFormatBadgeColor(info.formatBadge);
                int leftX = LIST_X + 3;
                fontRendererObj.drawString(badge, leftX, textY, badgeColor);
                int badgeW = fontRendererObj.getStringWidth(badge) + 3;

                // Right-aligned size + fit status
                String sizePart = formatVirtualSize(info);
                String fitPart;
                int fitColor;
                if (!info.valid) {
                    fitPart = invalidStr;
                    fitColor = 0xFFFF5E5E;
                } else if (targetCapBytes <= 0L) {
                    fitPart = sizePart;
                    fitColor = 0xFFAAB6C6;
                } else if (!info.exactSize || info.virtualSizeBytes <= targetCapBytes) {
                    fitPart = sizePart + " " + fitsStr;
                    fitColor = 0xFF55E07B;
                } else {
                    fitPart = sizePart + " " + tooLargeStr;
                    fitColor = 0xFFFF5E5E;
                }
                int rightW = fontRendererObj.getStringWidth(fitPart);
                int maxNameW = Math.max(20, LIST_W - badgeW - rightW - 10);
                String nameTrim = fontRendererObj.trimStringToWidth(info.name, maxNameW);
                int nameColor = !info.valid ? 0xFF996666 : (idx == selectedIdx ? 0xFFFFFFFF : 0xFFD0DAE8);
                fontRendererObj.drawString(nameTrim, leftX + badgeW, textY, nameColor);
                fontRendererObj.drawString(fitPart, LIST_X + LIST_W - rightW - 3, textY, fitColor);
            }
        }

        // Status line
        String status = syncedStatus != null && !syncedStatus.isEmpty() ? syncedStatus : "Ready";
        fontRendererObj
            .drawString(fontRendererObj.trimStringToWidth(status, xSize - 26), 13, STATUS_Y, pickStatusColor(status));

        // Hover tooltips
        if (mc != null && mc.thePlayer != null && mc.thePlayer.inventory.getItemStack() == null) {
            drawHoverTooltips(mouseX - this.guiLeft, mouseY - this.guiTop, targetCapBytes, selectedRaid);
        }
    }

    private void drawHoverTooltips(int relX, int relY, long targetCapBytes, RaidTargetInfo selectedRaid) {
        if (relX >= TARGET_BOX_X && relX < TARGET_BOX_X + TARGET_BOX_W
            && relY >= TARGET_BOX_Y
            && relY < TARGET_BOX_Y + TARGET_BOX_H) {
            List<String> lines = new ArrayList<String>(5);
            if (selectedRaid != null) {
                lines.add("\u00a7bOpenComputers RAID");
                lines.add(
                    "\u00a77Capacity: \u00a7f" + ItemLargeHdd.formatByteSize(selectedRaid.capacityBytes)
                        + " ("
                        + selectedRaid.filledSlots
                        + "/3 HDDs)");
                lines.add("\u00a77Label: \u00a7f" + (selectedRaid.label.isEmpty() ? "raid" : selectedRaid.label));
                lines.add(
                    "\u00a77Coords: \u00a7f(" + selectedRaid.x + ", " + selectedRaid.y + ", " + selectedRaid.z + ")");
                if (!selectedRaid.ready) {
                    lines.add("\u00a7eInsert all 3 HDDs to enable RAID flashing");
                } else if (selectedRaid.inUseByVm) {
                    lines.add("\u00a7cMounted by a running RISC-V VM (shut down VM first)");
                } else {
                    lines.add("\u00a7aReady for direct RAID download");
                }
            } else {
                lines.add("\u00a7bLocal HDD Slot");
                lines.add("\u00a77Supports OC Large HDDs (128 MB - 64 GB)");
                if (!raids.isEmpty()) {
                    lines.add("\u00a7a" + raids.size() + " connected OC RAID(s) available (click < / >)");
                }
            }
            drawHoveringText(lines, relX, relY, fontRendererObj);
            return;
        }
        if (relX >= 221 && relX < 238 && relY >= LIST_Y + 25 && relY < LIST_Y + 47) {
            List<String> lines = new ArrayList<String>(1);
            lines.add(tr("gui.ocriscv.data_downloader.refresh", "Refresh disk image & RAID list"));
            drawHoveringText(lines, relX, relY, fontRendererObj);
            return;
        }
        if (relX >= LIST_X && relX < LIST_X + LIST_W && relY >= LIST_Y && relY < LIST_Y + LIST_H) {
            int row = (relY - LIST_Y) / LIST_ROW_H;
            int idx = scrollOffset + row;
            if (idx >= 0 && idx < images.size()) {
                DiskImageInfo info = images.get(idx);
                String targetName = selectedRaid != null ? "selected RAID" : "inserted HDD";
                List<String> lines = new ArrayList<String>(4);
                lines.add("\u00a7f" + info.name);
                lines.add("\u00a77Format: \u00a7b" + info.formatBadge);
                lines.add(
                    "\u00a77Virtual: \u00a7f" + formatVirtualSize(info)
                        + "  \u00a77File: \u00a7f"
                        + ItemLargeHdd.formatByteSize(info.fileSizeBytes));
                if (!info.valid) {
                    lines.add("\u00a7cError: " + info.errorReason);
                } else if (targetCapBytes > 0L) {
                    if (!info.exactSize) {
                        lines.add("\u00a7eStreaming size checked live against target limit");
                    } else if (info.virtualSizeBytes <= targetCapBytes) {
                        lines.add(
                            "\u00a7aFits " + targetName + " (" + ItemLargeHdd.formatByteSize(targetCapBytes) + ")");
                    } else {
                        lines.add(
                            "\u00a7cToo large for " + targetName
                                + " ("
                                + ItemLargeHdd.formatByteSize(targetCapBytes)
                                + ")");
                    }
                }
                drawHoveringText(lines, relX, relY, fontRendererObj);
            }
        }
    }

    private static String formatVirtualSize(DiskImageInfo info) {
        if (!info.valid) {
            return "--";
        }
        if (!info.exactSize) {
            return info.virtualSizeBytes > 0L ? "~" + ItemLargeHdd.formatByteSize(info.virtualSizeBytes) : "~GZ";
        }
        return ItemLargeHdd.formatByteSize(info.virtualSizeBytes);
    }

    private static String formatSpeed(long bytesPerSec) {
        if (bytesPerSec <= 0L) {
            return "0.0 MB/s";
        }
        double mib = bytesPerSec / (1024.0D * 1024.0D);
        if (mib >= 0.1D) {
            return String.format(Locale.ROOT, "%.1f MB/s", mib);
        }
        double kib = bytesPerSec / 1024.0D;
        return String.format(Locale.ROOT, "%.0f KB/s", kib);
    }

    private static int pickFormatBadgeColor(String badge) {
        if ("SVHD".equals(badge)) {
            return 0xFF55E07B;
        }
        if ("QCOW2".equals(badge)) {
            return 0xFF58D4F5;
        }
        if ("VHD".equals(badge) || "VHDX".equals(badge)) {
            return 0xFF7FA8FF;
        }
        if ("VMDK".equals(badge)) {
            return 0xFFE5A44D;
        }
        if ("VDI".equals(badge)) {
            return 0xFFC58BFF;
        }
        if ("GZ".equals(badge)) {
            return 0xFFFFD866;
        }
        return 0xFFB0BCCB;
    }

    private static int pickStatusColor(String status) {
        String lower = status.toLowerCase(Locale.ROOT);
        if (lower.contains("error") || lower.contains("failed")
            || lower.contains("exceed")
            || lower.contains("invalid")
            || lower.contains("rejected")
            || lower.contains("insufficient")
            || lower.contains("not found")) {
            return 0xFFFF6B6B;
        }
        if (lower.contains("paused") || lower.contains("cancel")) {
            return 0xFFFFD166;
        }
        if (lower.contains("flashed") || lower.contains("complete")) {
            return 0xFF55E07B;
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

    private static String formatCompactRaidCapacity(long bytes) {
        if (bytes >= (1L << 30) && (bytes & ((1L << 30) - 1L)) == 0L) {
            return (bytes >>> 30) + " GB";
        }
        if (bytes >= (1L << 20) && (bytes & ((1L << 20) - 1L)) == 0L) {
            return (bytes >>> 20) + " MB";
        }
        return ItemLargeHdd.formatByteSize(bytes);
    }

    private static final class FlatButton extends GuiButton {

        boolean danger;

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
                bgTop = this.field_146123_n ? 0xFFA63434 : 0xFF842828;
                bgBot = this.field_146123_n ? 0xFF7A2222 : 0xFF5E1B1B;
                border = 0xFFD9534F;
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
            int tw = mc.fontRenderer.getStringWidth(this.displayString);
            mc.fontRenderer.drawStringWithShadow(
                this.displayString,
                this.xPosition + (this.width - tw) / 2,
                this.yPosition + (this.height - 8) / 2,
                textColor);
        }
    }
}
