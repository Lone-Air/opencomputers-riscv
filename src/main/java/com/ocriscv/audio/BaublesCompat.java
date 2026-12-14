package com.ocriscv.audio;

import java.lang.reflect.Method;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.ItemStack;

/**
 * Compile-free, zero-hard-dependency runtime bridge to {@code baubles.api.BaublesApi} compatible
 * with both classic {@code Baubles 1.0.1.10} and GTNH {@code Baubles-Expanded 2.x}.
 *
 * <p>
 * Never statically references {@code baubles.*} classes, and is strictly dedicated-server safe
 * (zero client, LWJGL, or {@code javax.sound} imports).
 */
public final class BaublesCompat {

    /**
     * Pluggable provider hook used by headless unit tests to simulate Baubles / Baubles-Expanded
     * inventories without requiring the Baubles mod JAR at runtime.
     */
    public interface BaublesProvider {

        IInventory getBaubles(EntityPlayer player);
    }

    private static volatile boolean probed;
    private static volatile Method getBaublesMethod;
    private static volatile BaublesProvider testProvider;

    private BaublesCompat() {}

    /** Installs a test provider override ({@code null} restores live reflective Baubles lookup). */
    public static void setTestProvider(BaublesProvider provider) {
        testProvider = provider;
    }

    /**
     * Returns {@code true} if Baubles / Baubles-Expanded is present at runtime (or a test provider
     * is installed).
     */
    public static boolean isBaublesAvailable() {
        if (testProvider != null) {
            return true;
        }
        return resolveGetBaublesMethod() != null;
    }

    /**
     * Returns the player's Baubles / Baubles-Expanded {@link IInventory} (covering all 4 classic
     * slots or all expanded slots), or {@code null} if Baubles is absent or unavailable.
     */
    public static IInventory getBaublesInventory(EntityPlayer player) {
        if (player == null) {
            return null;
        }
        BaublesProvider override = testProvider;
        if (override != null) {
            return override.getBaubles(player);
        }
        Method m = resolveGetBaublesMethod();
        if (m == null) {
            return null;
        }
        try {
            Object res = m.invoke(null, player);
            return (res instanceof IInventory) ? (IInventory) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Marks a mutated Baubles slot dirty so both classic Baubles and GTNH Baubles-Expanded sync
     * updated ItemStack NBT (e.g. boom-mic toggle via keybind) back to the client immediately.
     */
    public static void syncBaubleSlot(IInventory baublesInv, int slot, ItemStack stack) {
        if (baublesInv == null || slot < 0) {
            return;
        }
        try {
            if (slot < baublesInv.getSizeInventory()) {
                baublesInv.setInventorySlotContents(slot, stack);
                baublesInv.markDirty();
            }
        } catch (Throwable ignored) {}
    }

    private static Method resolveGetBaublesMethod() {
        if (!probed) {
            Method found = null;
            try {
                Class<?> apiClass = Class.forName("baubles.api.BaublesApi");
                found = apiClass.getMethod("getBaubles", EntityPlayer.class);
            } catch (Throwable ignored) {
                found = null;
            }
            getBaublesMethod = found;
            probed = true;
        }
        return getBaublesMethod;
    }
}
