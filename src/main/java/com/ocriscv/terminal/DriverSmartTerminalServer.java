package com.ocriscv.terminal;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import li.cil.oc.api.driver.item.HostAware;
import li.cil.oc.api.driver.item.Slot;
import li.cil.oc.api.internal.Rack;
import li.cil.oc.api.network.EnvironmentHost;
import li.cil.oc.api.network.ManagedEnvironment;
import li.cil.oc.api.prefab.DriverItem;

/**
 * OpenComputers RackMountable driver for {@link ItemSmartTerminalServer}
 * ({@code Slot.RackMountable}), instantiating {@link SmartTerminalServer} inside OpenComputers
 * Server Racks.
 *
 * <p>
 * Strictly dedicated-server safe (zero client or LWJGL imports). Matches OpenComputers'
 * {@code DriverTerminalServer} by instantiating on both server and client so Rack slot activation
 * ({@link SmartTerminalServer#onActivate}) works seamlessly.
 */
public class DriverSmartTerminalServer extends DriverItem implements HostAware {

    public static final int OC_TIER_1 = 0;
    private static final String OC_DATA_TAG = "oc:data";

    private final ItemSmartTerminalServer serverItem;

    public DriverSmartTerminalServer(ItemSmartTerminalServer serverItem) {
        super(serverItem != null ? new ItemStack[] { new ItemStack(serverItem, 1, 0) } : new ItemStack[0]);
        this.serverItem = serverItem;
    }

    @Override
    public boolean worksWith(ItemStack stack) {
        return stack != null && this.serverItem != null && stack.getItem() == this.serverItem;
    }

    @Override
    public boolean worksWith(ItemStack stack, Class<? extends EnvironmentHost> host) {
        return worksWith(stack) && host != null && Rack.class.isAssignableFrom(host);
    }

    @Override
    public String slot(ItemStack stack) {
        return Slot.RackMountable;
    }

    @Override
    public int tier(ItemStack stack) {
        return OC_TIER_1;
    }

    @Override
    public NBTTagCompound dataTag(ItemStack stack) {
        if (stack == null) {
            return new NBTTagCompound();
        }
        if (!stack.hasTagCompound()) {
            stack.setTagCompound(new NBTTagCompound());
        }
        NBTTagCompound root = stack.getTagCompound();
        if (!root.hasKey(OC_DATA_TAG)) {
            root.setTag(OC_DATA_TAG, new NBTTagCompound());
        }
        return root.getCompoundTag(OC_DATA_TAG);
    }

    @Override
    public ManagedEnvironment createEnvironment(ItemStack stack, EnvironmentHost host) {
        if (!worksWith(stack) || !(host instanceof Rack)) {
            return null;
        }
        Rack rack = (Rack) host;
        int slot = findSlotInRack(rack, stack);
        return new SmartTerminalServer(rack, slot);
    }

    private static int findSlotInRack(Rack rack, ItemStack stack) {
        int size = rack.getSizeInventory();
        for (int i = 0; i < size; i++) {
            if (rack.getStackInSlot(i) == stack) {
                return i;
            }
        }
        for (int i = 0; i < size; i++) {
            ItemStack inSlot = rack.getStackInSlot(i);
            if (inSlot != null && ItemStack.areItemStacksEqual(inSlot, stack)) {
                return i;
            }
        }
        return -1;
    }
}
