package com.ocriscv.storage.gui;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.ICrafting;
import net.minecraft.inventory.Slot;
import net.minecraft.item.ItemStack;

import com.ocriscv.storage.TileEntityDataDownloader;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Container for {@link TileEntityDataDownloader}, exposing 1 locked-while-busy Large HDD slot
 * ({@code 0}), player inventory/hotbar slots, and server-to-client progress bar sync for energy,
 * progress percent, machine state, and transfer speed (KiB/s).
 */
public class ContainerDataDownloader extends Container {

    public static final int GUI_WIDTH = 248;
    public static final int GUI_HEIGHT = 250;

    public static final int HDD_SLOT_X = 14;
    public static final int HDD_SLOT_Y = 24;

    public static final int PLAYER_INV_X = 43;
    public static final int PLAYER_INV_Y = 168;
    public static final int PLAYER_HOTBAR_Y = 226;

    private static final int BAR_ENERGY = 0;
    private static final int BAR_PROGRESS = 1;
    private static final int BAR_STATE = 2;
    private static final int BAR_SPEED_KIB = 3;

    private final TileEntityDataDownloader downloader;
    private int lastEnergy = -1;
    private int lastProgress = -1;
    private int lastState = -1;
    private int lastSpeedKib = -1;

    public ContainerDataDownloader(InventoryPlayer playerInv, final TileEntityDataDownloader downloader) {
        this.downloader = downloader;

        // Slot 0: Large HDD bay (strictly locked while download is active)
        addSlotToContainer(new Slot(downloader, TileEntityDataDownloader.SLOT_HDD, HDD_SLOT_X, HDD_SLOT_Y) {

            @Override
            public boolean isItemValid(ItemStack stack) {
                return !downloader.isBusy() && downloader.isItemValidForSlot(TileEntityDataDownloader.SLOT_HDD, stack);
            }

            @Override
            public boolean canTakeStack(EntityPlayer player) {
                return !downloader.isBusy();
            }

            @Override
            public int getSlotStackLimit() {
                return 1;
            }
        });

        // Slots 1..27: Player main inventory (3x9)
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                addSlotToContainer(
                    new Slot(playerInv, col + row * 9 + 9, PLAYER_INV_X + col * 18, PLAYER_INV_Y + row * 18));
            }
        }

        // Slots 28..36: Player hotbar (1x9)
        for (int col = 0; col < 9; col++) {
            addSlotToContainer(new Slot(playerInv, col, PLAYER_INV_X + col * 18, PLAYER_HOTBAR_Y));
        }
    }

    public TileEntityDataDownloader getDownloader() {
        return downloader;
    }

    @Override
    public void addCraftingToCrafters(ICrafting crafter) {
        super.addCraftingToCrafters(crafter);
        crafter.sendProgressBarUpdate(this, BAR_ENERGY, getScaledEnergy());
        crafter.sendProgressBarUpdate(this, BAR_PROGRESS, downloader.getProgressPercent());
        crafter.sendProgressBarUpdate(this, BAR_STATE, downloader.getMachineState());
        crafter.sendProgressBarUpdate(this, BAR_SPEED_KIB, downloader.getSpeedKibPerSec());
    }

    @Override
    public void detectAndSendChanges() {
        super.detectAndSendChanges();
        int energy = getScaledEnergy();
        int progress = downloader.getProgressPercent();
        int state = downloader.getMachineState();
        int speedKib = downloader.getSpeedKibPerSec();

        for (int i = 0; i < this.crafters.size(); i++) {
            ICrafting crafter = (ICrafting) this.crafters.get(i);
            if (this.lastEnergy != energy) {
                crafter.sendProgressBarUpdate(this, BAR_ENERGY, energy);
            }
            if (this.lastProgress != progress) {
                crafter.sendProgressBarUpdate(this, BAR_PROGRESS, progress);
            }
            if (this.lastState != state) {
                crafter.sendProgressBarUpdate(this, BAR_STATE, state);
            }
            if (this.lastSpeedKib != speedKib) {
                crafter.sendProgressBarUpdate(this, BAR_SPEED_KIB, speedKib);
            }
        }

        this.lastEnergy = energy;
        this.lastProgress = progress;
        this.lastState = state;
        this.lastSpeedKib = speedKib;
    }

    private int getScaledEnergy() {
        int val = (int) Math.round(downloader.getEnergyStored());
        if (val < 0) {
            return 0;
        }
        int max = (int) Math.round(downloader.getEnergyCapacity());
        return Math.min(val, max);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void updateProgressBar(int id, int value) {
        if (id == BAR_ENERGY) {
            downloader.setClientEnergyScaled(value);
        } else if (id == BAR_PROGRESS) {
            downloader.setClientProgressPercent(value);
        } else if (id == BAR_STATE) {
            downloader.setClientState(value);
        } else if (id == BAR_SPEED_KIB) {
            downloader.setClientSpeedKibPerSec(value);
        }
    }

    @Override
    public boolean canInteractWith(EntityPlayer player) {
        return downloader.isUseableByPlayer(player);
    }

    @Override
    public ItemStack transferStackInSlot(EntityPlayer player, int slotIndex) {
        Slot slot = (Slot) this.inventorySlots.get(slotIndex);
        if (slot == null || !slot.getHasStack()) {
            return null;
        }
        ItemStack stack = slot.getStack();
        ItemStack copy = stack.copy();

        if (slotIndex == TileEntityDataDownloader.SLOT_HDD) {
            if (downloader.isBusy()) {
                return null;
            }
            if (!mergeItemStack(stack, 1, 37, true)) {
                return null;
            }
        } else {
            if (!downloader.isBusy() && downloader.isItemValidForSlot(TileEntityDataDownloader.SLOT_HDD, stack)
                && downloader.getStackInSlot(TileEntityDataDownloader.SLOT_HDD) == null) {
                if (!mergeItemStack(stack, 0, 1, false)) {
                    return null;
                }
            } else if (slotIndex >= 1 && slotIndex < 28) {
                if (!mergeItemStack(stack, 28, 37, false)) {
                    return null;
                }
            } else if (slotIndex >= 28 && slotIndex < 37) {
                if (!mergeItemStack(stack, 1, 28, false)) {
                    return null;
                }
            }
        }

        if (stack.stackSize <= 0) {
            slot.putStack(null);
        } else {
            slot.onSlotChanged();
        }
        if (stack.stackSize == copy.stackSize) {
            return null;
        }
        slot.onPickupFromSlot(player, stack);
        return copy;
    }
}
