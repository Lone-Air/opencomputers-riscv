package com.ocriscv.optical;

import net.minecraft.item.ItemStack;

import com.ocriscv.optical.OpticalDiscMakerRecipes.IngredientKind;

/**
 * Test-only bridge exposing package-private {@link OpticalDiscMakerRecipes} test item overrides
 * to sub-package test suites (such as {@code com.ocriscv.optical.client.nei}) without widening
 * production visibility.
 */
public final class OpticalDiscMakerTestHooks {

    private OpticalDiscMakerTestHooks() {}

    public static void setTestItemOverride(IngredientKind kind, ItemStack stack) {
        OpticalDiscMakerRecipes.setTestItemOverride(kind, stack);
    }

    public static void clearTestItemOverrides() {
        OpticalDiscMakerRecipes.clearTestItemOverrides();
    }
}
