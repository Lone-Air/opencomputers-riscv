package com.ocriscv.storage;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.ICrafting;
import net.minecraft.inventory.Slot;
import net.minecraft.item.ItemStack;

import com.ocriscv.optical.net.OcRiscVNetwork;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Container for {@link TileEntityDataEraser}, exposing 1 HDD bay slot ({@code 0}) accepting both
 * vanilla OpenComputers {@code HardDiskDrive} (T1/T2/T3) and {@link ItemLargeHdd} (128 MB .. 64 GB),
 * player inventory/hotbar slots, OC energy/active progress bar sync, and live S2C target-state
 * pushes whenever the inserted HDD changes.
 */
public class ContainerDataEraser extends Container {

    public static final int GUI_WIDTH = 248;
    public static final int GUI_HEIGHT = 236;

    public static final int HDD_SLOT_X = 14;
    public static final int HDD_SLOT_Y = 26;

    public static final int PLAYER_INV_X = 43;
    public static final int PLAYER_INV_Y = 154;
    public static final int PLAYER_HOTBAR_Y = 212;

    private static final int BAR_ENERGY = 0;
    private static final int BAR_ACTIVE = 1;
    private static final int PERIODIC_SYNC_INTERVAL_TICKS = 20;

    private final TileEntityDataEraser eraser;
    private int lastEnergy = -1;
    private int lastActive = -1;
    private boolean hddSnapshotInitialized;
    private ItemStack lastHddSnapshot;
    private int periodicSyncTicks;

    public ContainerDataEraser(InventoryPlayer playerInv, final TileEntityDataEraser eraser) {
        this.eraser = eraser;

        // Slot 0: HDD bay (vanilla OC T1/T2/T3 HardDiskDrive & ItemLargeHdd 128 MB .. 64 GB)
        addSlotToContainer(new Slot(eraser, TileEntityDataEraser.SLOT_HDD, HDD_SLOT_X, HDD_SLOT_Y) {

            @Override
            public boolean isItemValid(ItemStack stack) {
                return eraser.isItemValidForSlot(TileEntityDataEraser.SLOT_HDD, stack);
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

    public TileEntityDataEraser getEraser() {
        return eraser;
    }

    @Override
    public void addCraftingToCrafters(ICrafting crafter) {
        super.addCraftingToCrafters(crafter);
        crafter.sendProgressBarUpdate(this, BAR_ENERGY, getScaledEnergy());
        crafter.sendProgressBarUpdate(this, BAR_ACTIVE, eraser.isActivelyErasing() ? 1 : 0);
    }

    @Override
    public void detectAndSendChanges() {
        super.detectAndSendChanges();
        int energy = getScaledEnergy();
        int active = eraser.isActivelyErasing() ? 1 : 0;

        ItemStack currentHdd = eraser.getStackInSlot(TileEntityDataEraser.SLOT_HDD);
        boolean hddChanged = !hddSnapshotInitialized || !areStacksEqual(lastHddSnapshot, currentHdd);
        if (hddChanged) {
            hddSnapshotInitialized = true;
            lastHddSnapshot = currentHdd != null ? currentHdd.copy() : null;
        }

        periodicSyncTicks++;
        boolean pushStatePacket = hddChanged || periodicSyncTicks >= PERIODIC_SYNC_INTERVAL_TICKS;
        if (pushStatePacket) {
            periodicSyncTicks = 0;
        }

        PacketDataEraserState statePacket = null;
        for (int i = 0; i < this.crafters.size(); i++) {
            ICrafting crafter = (ICrafting) this.crafters.get(i);
            if (this.lastEnergy != energy) {
                crafter.sendProgressBarUpdate(this, BAR_ENERGY, energy);
            }
            if (this.lastActive != active) {
                crafter.sendProgressBarUpdate(this, BAR_ACTIVE, active);
            }
            if (pushStatePacket && crafter instanceof EntityPlayerMP) {
                if (statePacket == null) {
                    statePacket = PacketDataEraserState.fromServer(eraser);
                }
                OcRiscVNetwork.INSTANCE.sendTo(statePacket, (EntityPlayerMP) crafter);
            }
        }

        this.lastEnergy = energy;
        this.lastActive = active;
    }

    private static boolean areStacksEqual(ItemStack a, ItemStack b) {
        if (a == null && b == null) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return ItemStack.areItemStacksEqual(a, b);
    }

    private int getScaledEnergy() {
        int val = (int) Math.round(eraser.getEnergyStored());
        if (val < 0) {
            return 0;
        }
        int max = (int) Math.round(eraser.getEnergyCapacity());
        return Math.min(val, max);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void updateProgressBar(int id, int value) {
        if (id == BAR_ENERGY) {
            eraser.setClientEnergyScaled(value);
        } else if (id == BAR_ACTIVE) {
            eraser.setClientActive(value != 0);
        }
    }

    @Override
    public boolean canInteractWith(EntityPlayer player) {
        return eraser.isUseableByPlayer(player);
    }

    @Override
    public ItemStack transferStackInSlot(EntityPlayer player, int slotIndex) {
        Slot slot = (Slot) this.inventorySlots.get(slotIndex);
        if (slot == null || !slot.getHasStack()) {
            return null;
        }
        ItemStack stack = slot.getStack();
        ItemStack copy = stack.copy();

        if (slotIndex == TileEntityDataEraser.SLOT_HDD) {
            if (!mergeItemStack(stack, 1, 37, true)) {
                return null;
            }
        } else {
            if (eraser.isItemValidForSlot(TileEntityDataEraser.SLOT_HDD, stack)
                && eraser.getStackInSlot(TileEntityDataEraser.SLOT_HDD) == null) {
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
