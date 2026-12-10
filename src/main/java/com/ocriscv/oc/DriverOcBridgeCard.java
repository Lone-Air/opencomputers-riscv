package com.ocriscv.oc;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import li.cil.oc.api.driver.item.HostAware;
import li.cil.oc.api.driver.item.Slot;
import li.cil.oc.api.network.EnvironmentHost;
import li.cil.oc.api.network.ManagedEnvironment;
import li.cil.oc.api.prefab.DriverItem;

/**
 * OpenComputers Tier 2 card driver for {@link ItemOcBridgeCard} ({@code Slot.Card},
 * {@code tier = 1} = Tier 2), instantiating {@link OcBridgeEnvironment} ({@code "oc_bridge"}).
 *
 * <p>
 * Fits Tier 2 and Tier 3 Computer Cases as well as Server Racks. Strictly dedicated-server safe
 * (zero client or LWJGL imports).
 */
public class DriverOcBridgeCard extends DriverItem implements HostAware {

    public static final int OC_TIER_2 = 1; // 0-based OC tier: 0=T1, 1=T2, 2=T3
    private static final String OC_DATA_TAG = "oc:data";

    private final ItemOcBridgeCard cardItem;

    public DriverOcBridgeCard(ItemOcBridgeCard cardItem) {
        super(cardItem != null ? new ItemStack[] { new ItemStack(cardItem, 1, 0) } : new ItemStack[0]);
        this.cardItem = cardItem;
    }

    @Override
    public boolean worksWith(ItemStack stack) {
        return stack != null && this.cardItem != null && stack.getItem() == this.cardItem;
    }

    @Override
    public boolean worksWith(ItemStack stack, Class<? extends EnvironmentHost> host) {
        return worksWith(stack);
    }

    @Override
    public String slot(ItemStack stack) {
        return Slot.Card;
    }

    @Override
    public int tier(ItemStack stack) {
        return OC_TIER_2;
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
        if (!worksWith(stack)) {
            return null;
        }
        if (host != null && host.world() != null && host.world().isRemote) {
            return null;
        }
        return new OcBridgeEnvironment(host);
    }
}
