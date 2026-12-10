package com.ocriscv.optical.gui;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.ICrafting;
import net.minecraft.inventory.Slot;
import net.minecraft.item.ItemStack;

import com.ocriscv.optical.OpticalDiscMakerRecipes;
import com.ocriscv.optical.TileEntityOpticalDiscMaker;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Container for {@link TileEntityOpticalDiscMaker}, exposing 3 type-filtered material input slots
 * ({@code 0..2}), 1 extract-only disc output slot ({@code 3}), player inventory/hotbar slots, and
 * server-to-client progress bar synchronization for energy, progress, machine state, format, and
 * mode.
 */
public class ContainerOpticalDiscMaker extends Container {

    public static final int GUI_WIDTH = 224;
    public static final int GUI_HEIGHT = 242;

    public static final int INPUT_SLOT_0_X = 14;
    public static final int INPUT_SLOT_1_X = 38;
    public static final int INPUT_SLOT_2_X = 62;
    public static final int INPUT_SLOT_Y = 42;

    public static final int OUTPUT_SLOT_X = 152;
    public static final int OUTPUT_SLOT_Y = 42;

    public static final int PLAYER_INV_X = 31;
    public static final int PLAYER_INV_Y = 160;
    public static final int PLAYER_HOTBAR_Y = 218;

    private static final int BAR_ENERGY = 0;
    private static final int BAR_PROGRESS = 1;
    private static final int BAR_STATE = 2;
    private static final int BAR_FORMAT = 3;
    private static final int BAR_MODE = 4;

    private final TileEntityOpticalDiscMaker maker;
    private int lastEnergy = -1;
    private int lastProgress = -1;
    private int lastState = -1;
    private int lastFormat = -1;
    private int lastMode = -1;

    public ContainerOpticalDiscMaker(InventoryPlayer playerInv, TileEntityOpticalDiscMaker maker) {
        this.maker = maker;

        // Slots 0..2: Dedicated type-filtered material input slots
        addInputSlot(TileEntityOpticalDiscMaker.SLOT_SUBSTRATE, INPUT_SLOT_0_X, INPUT_SLOT_Y);
        addInputSlot(TileEntityOpticalDiscMaker.SLOT_LAYER, INPUT_SLOT_1_X, INPUT_SLOT_Y);
        addInputSlot(TileEntityOpticalDiscMaker.SLOT_COATING, INPUT_SLOT_2_X, INPUT_SLOT_Y);

        // Slot 3: Extract-only fabricated disc output slot
        addSlotToContainer(new Slot(maker, TileEntityOpticalDiscMaker.SLOT_OUTPUT, OUTPUT_SLOT_X, OUTPUT_SLOT_Y) {

            @Override
            public boolean isItemValid(ItemStack stack) {
                return false;
            }

            @Override
            public int getSlotStackLimit() {
                return 1;
            }
        });

        // Slots 4..30: Player main inventory (3x9)
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                addSlotToContainer(
                    new Slot(playerInv, col + row * 9 + 9, PLAYER_INV_X + col * 18, PLAYER_INV_Y + row * 18));
            }
        }

        // Slots 31..39: Player hotbar (1x9)
        for (int col = 0; col < 9; col++) {
            addSlotToContainer(new Slot(playerInv, col, PLAYER_INV_X + col * 18, PLAYER_HOTBAR_Y));
        }
    }

    private void addInputSlot(final int slotIndex, int x, int y) {
        addSlotToContainer(new Slot(maker, slotIndex, x, y) {

            @Override
            public boolean isItemValid(ItemStack stack) {
                return OpticalDiscMakerRecipes.isItemValidForInputSlot(slotIndex, stack);
            }
        });
    }

    public TileEntityOpticalDiscMaker getMaker() {
        return maker;
    }

    @Override
    public void addCraftingToCrafters(ICrafting crafter) {
        super.addCraftingToCrafters(crafter);
        crafter.sendProgressBarUpdate(this, BAR_ENERGY, getScaledEnergy());
        crafter.sendProgressBarUpdate(this, BAR_PROGRESS, maker.getProgressPercent());
        crafter.sendProgressBarUpdate(this, BAR_STATE, maker.getMachineState());
        crafter.sendProgressBarUpdate(
            this,
            BAR_FORMAT,
            maker.getSelectedFormat()
                .getId());
        crafter.sendProgressBarUpdate(
            this,
            BAR_MODE,
            maker.getSelectedMode()
                .getId());
    }

    @Override
    public void detectAndSendChanges() {
        super.detectAndSendChanges();
        int energy = getScaledEnergy();
        int progress = maker.getProgressPercent();
        int state = maker.getMachineState();
        int format = maker.getSelectedFormat()
            .getId();
        int mode = maker.getSelectedMode()
            .getId();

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
            if (this.lastFormat != format) {
                crafter.sendProgressBarUpdate(this, BAR_FORMAT, format);
            }
            if (this.lastMode != mode) {
                crafter.sendProgressBarUpdate(this, BAR_MODE, mode);
            }
        }

        this.lastEnergy = energy;
        this.lastProgress = progress;
        this.lastState = state;
        this.lastFormat = format;
        this.lastMode = mode;
    }

    private int getScaledEnergy() {
        int val = (int) Math.round(maker.getEnergyStored());
        if (val < 0) {
            return 0;
        }
        int max = (int) Math.round(maker.getEnergyCapacity());
        return Math.min(val, max);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void updateProgressBar(int id, int value) {
        if (id == BAR_ENERGY) {
            maker.setClientEnergyScaled(value);
        } else if (id == BAR_PROGRESS) {
            maker.setClientProgressPercent(value);
        } else if (id == BAR_STATE) {
            maker.setClientState(value);
        } else if (id == BAR_FORMAT) {
            maker.setClientFormatId(value);
        } else if (id == BAR_MODE) {
            maker.setClientModeId(value);
        }
    }

    @Override
    public boolean canInteractWith(EntityPlayer player) {
        return maker.isUseableByPlayer(player);
    }

    @Override
    public ItemStack transferStackInSlot(EntityPlayer player, int slotIndex) {
        Slot slot = (Slot) this.inventorySlots.get(slotIndex);
        if (slot == null || !slot.getHasStack()) {
            return null;
        }
        ItemStack stack = slot.getStack();
        ItemStack copy = stack.copy();

        if (slotIndex < TileEntityOpticalDiscMaker.INVENTORY_SIZE) {
            // Machine input/output slots -> Player inventory/hotbar
            if (!mergeItemStack(stack, 4, 40, true)) {
                return null;
            }
        } else {
            // Player inventory/hotbar -> Unique matching machine input slot (0..2)
            int preferred = OpticalDiscMakerRecipes.getPreferredInputSlot(stack);
            if (preferred >= 0 && preferred <= 2) {
                if (!mergeItemStack(stack, preferred, preferred + 1, false)) {
                    return null;
                }
            } else if (slotIndex >= 4 && slotIndex < 31) {
                if (!mergeItemStack(stack, 31, 40, false)) {
                    return null;
                }
            } else if (slotIndex >= 31 && slotIndex < 40) {
                if (!mergeItemStack(stack, 4, 31, false)) {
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
