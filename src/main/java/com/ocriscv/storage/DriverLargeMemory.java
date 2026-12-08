package com.ocriscv.storage;

import net.minecraft.item.ItemStack;

import li.cil.oc.api.driver.item.Memory;
import li.cil.oc.api.driver.item.Slot;
import li.cil.oc.api.network.EnvironmentHost;
import li.cil.oc.api.network.ManagedEnvironment;
import li.cil.oc.api.prefab.DriverItem;

/**
 * OpenComputers item driver for {@link ItemLargeMemory} high-capacity memory sticks.
 *
 * <p>
 * Reports installed memory in KiB via {@link #amount(ItemStack)} and exposes no network component
 * ({@link #createEnvironment(ItemStack, EnvironmentHost)} returns {@code null}).
 */
public class DriverLargeMemory extends DriverItem implements Memory {

    private final ItemLargeMemory ramItem;

    public DriverLargeMemory(ItemLargeMemory ramItem) {
        super(createSupportedStacks(ramItem));
        this.ramItem = ramItem;
    }

    private static ItemStack[] createSupportedStacks(ItemLargeMemory ramItem) {
        if (ramItem == null) {
            return new ItemStack[0];
        }
        RamTier[] tiers = RamTier.values();
        ItemStack[] stacks = new ItemStack[tiers.length];
        for (int i = 0; i < tiers.length; i++) {
            stacks[i] = new ItemStack(ramItem, 1, tiers[i].getMeta());
        }
        return stacks;
    }

    @Override
    public boolean worksWith(ItemStack stack) {
        return stack != null && this.ramItem != null && stack.getItem() == this.ramItem;
    }

    @Override
    public String slot(ItemStack stack) {
        return Slot.Memory;
    }

    @Override
    public int tier(ItemStack stack) {
        return ItemLargeMemory.getTier(stack)
            .getOcTier();
    }

    @Override
    public double amount(ItemStack stack) {
        if (!worksWith(stack)) {
            return 0.0;
        }
        return RamTier.fromMeta(stack.getItemDamage())
            .getKiB();
    }

    @Override
    public ManagedEnvironment createEnvironment(ItemStack stack, EnvironmentHost host) {
        return null;
    }
}
