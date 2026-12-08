package com.ocriscv.optical.gui;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.ICrafting;
import net.minecraft.inventory.Slot;
import net.minecraft.item.ItemStack;

import com.ocriscv.optical.ItemOpticalDisc;
import com.ocriscv.optical.TileEntityOpticalBurner;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Container for {@link TileEntityOpticalBurner}, providing 1 optical disc slot, player inventory &amp; hotbar slots,
 * and server-to-client synchronization of OC energy, burn progress, and burning status.
 */
public class ContainerOpticalBurner extends Container {

    public static final int GUI_WIDTH = 216;
    public static final int GUI_HEIGHT = 224;

    public static final int DISC_SLOT_X = 12;
    public static final int DISC_SLOT_Y = 19;
    public static final int PLAYER_INV_X = 27;
    public static final int PLAYER_INV_Y = 144;
    public static final int PLAYER_HOTBAR_Y = 201;

    private static final int BAR_ENERGY = 0;
    private static final int BAR_BURN_PROGRESS = 1;
    private static final int BAR_BURNING = 2;

    private final TileEntityOpticalBurner burner;
    private int lastEnergy = -1;
    private int lastBurnProgress = -1;
    private int lastBurning = -1;

    public ContainerOpticalBurner(InventoryPlayer playerInv, TileEntityOpticalBurner burner) {
        this.burner = burner;

        // Slot 0: Optical disc slot
        addSlotToContainer(new Slot(burner, 0, DISC_SLOT_X, DISC_SLOT_Y) {

            @Override
            public boolean isItemValid(ItemStack stack) {
                return !ContainerOpticalBurner.this.burner.isBurning() && stack != null
                    && ItemOpticalDisc.isDisc(stack);
            }

            @Override
            public boolean canTakeStack(EntityPlayer player) {
                return !ContainerOpticalBurner.this.burner.isBurning();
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

    public TileEntityOpticalBurner getBurner() {
        return burner;
    }

    @Override
    public void addCraftingToCrafters(ICrafting crafter) {
        super.addCraftingToCrafters(crafter);
        crafter.sendProgressBarUpdate(this, BAR_ENERGY, getScaledEnergy());
        crafter.sendProgressBarUpdate(this, BAR_BURN_PROGRESS, burner.getBurnProgressPercent());
        crafter.sendProgressBarUpdate(this, BAR_BURNING, burner.isBurning() ? 1 : 0);
    }

    @Override
    public void detectAndSendChanges() {
        super.detectAndSendChanges();
        int energy = getScaledEnergy();
        int progress = burner.getBurnProgressPercent();
        int burning = burner.isBurning() ? 1 : 0;

        for (int i = 0; i < this.crafters.size(); i++) {
            ICrafting crafter = (ICrafting) this.crafters.get(i);
            if (this.lastEnergy != energy) {
                crafter.sendProgressBarUpdate(this, BAR_ENERGY, energy);
            }
            if (this.lastBurnProgress != progress) {
                crafter.sendProgressBarUpdate(this, BAR_BURN_PROGRESS, progress);
            }
            if (this.lastBurning != burning) {
                crafter.sendProgressBarUpdate(this, BAR_BURNING, burning);
            }
        }

        this.lastEnergy = energy;
        this.lastBurnProgress = progress;
        this.lastBurning = burning;
    }

    private int getScaledEnergy() {
        int val = (int) Math.round(burner.getEnergyStored());
        if (val < 0) {
            return 0;
        }
        int max = (int) Math.round(burner.getEnergyCapacity());
        return Math.min(val, max);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void updateProgressBar(int id, int value) {
        if (id == BAR_ENERGY) {
            burner.setClientEnergyScaled(value);
        } else if (id == BAR_BURN_PROGRESS) {
            burner.setClientBurnProgress(value);
        } else if (id == BAR_BURNING) {
            burner.setClientBurning(value != 0);
        }
    }

    @Override
    public boolean canInteractWith(EntityPlayer player) {
        return burner.isUseableByPlayer(player);
    }

    @Override
    public ItemStack transferStackInSlot(EntityPlayer player, int slotIndex) {
        ItemStack copy = null;
        Slot slot = (Slot) this.inventorySlots.get(slotIndex);
        if (slot == null || !slot.getHasStack()) {
            return null;
        }
        ItemStack stack = slot.getStack();
        copy = stack.copy();

        if (slotIndex == 0) {
            if (burner.isBurning()) {
                return null;
            }
            if (!mergeItemStack(stack, 1, 37, true)) {
                return null;
            }
        } else {
            if (ItemOpticalDisc.isDisc(stack) && !burner.isBurning()) {
                Slot discSlot = (Slot) this.inventorySlots.get(0);
                if (!discSlot.getHasStack()) {
                    ItemStack single = stack.splitStack(1);
                    discSlot.putStack(single);
                    discSlot.onSlotChanged();
                    if (stack.stackSize <= 0) {
                        slot.putStack(null);
                    } else {
                        slot.onSlotChanged();
                    }
                    return copy;
                }
            }
            if (slotIndex >= 1 && slotIndex < 28) {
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
