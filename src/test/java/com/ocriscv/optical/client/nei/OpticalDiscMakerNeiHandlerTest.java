package com.ocriscv.optical.client.nei;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.List;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.Tags;
import com.ocriscv.optical.ItemOpticalDisc;
import com.ocriscv.optical.OpticalDiscMakerRecipes.IngredientKind;
import com.ocriscv.optical.OpticalDiscMakerTestHooks;

import codechicken.nei.PositionedStack;

/**
 * Headless verification of GTNH NotEnoughItems Unofficial recipe &amp; usage integration for the
 * Optical Disc Maker ({@link OpticalDiscMakerNeiHandler} and {@link NEIOcRiscVConfig}).
 */
public class OpticalDiscMakerNeiHandlerTest {

    private static final class DummyItem extends Item {}

    @Before
    public void setUpIngredientOverrides() {
        OpticalDiscMakerTestHooks.clearTestItemOverrides();
        for (IngredientKind kind : IngredientKind.values()) {
            int meta = kind.getRequiredMeta() >= 0 ? kind.getRequiredMeta() : 0;
            OpticalDiscMakerTestHooks.setTestItemOverride(kind, new ItemStack(new DummyItem(), 1, meta));
        }
    }

    @After
    public void tearDownIngredientOverrides() {
        OpticalDiscMakerTestHooks.clearTestItemOverrides();
    }

    @Test
    public void testAllTwelveOpticalDiscMakerRecipesAndUsageLookups() {
        Item discItem = new DummyItem();
        Item makerItem = new DummyItem();

        OpticalDiscMakerNeiHandler handler = new OpticalDiscMakerNeiHandler(discItem, makerItem);

        // 1. All 12 recipes (9 Format x Mode + 3 Built-in Live CD ROM presets) via RECIPE_ID
        handler.loadCraftingRecipes(OpticalDiscMakerNeiHandler.RECIPE_ID);
        assertEquals("Must expose all 9 Format x Mode + 3 Built-in Live CD recipes", 12, handler.numRecipes());
        assertEquals(OpticalDiscMakerNeiHandler.RECIPE_ID, handler.getOverlayIdentifier());
        assertEquals(2, handler.recipiesPerPage());
        assertFalse(
            "TransferRect must be registered for GuiOpticalDiscMaker progress bar",
            handler.transferRects.isEmpty());

        // 2. Pressing R on every optical disc metadata (0..11) finds its exact fabrication recipe and slots
        int[] allMetas = new int[] { ItemOpticalDisc.META_CDROM, ItemOpticalDisc.META_CDR, ItemOpticalDisc.META_CDRW,
            ItemOpticalDisc.META_DVDROM, ItemOpticalDisc.META_DVDR, ItemOpticalDisc.META_DVDRW,
            ItemOpticalDisc.META_EVDROM, ItemOpticalDisc.META_EVDR, ItemOpticalDisc.META_EVDRW,
            ItemOpticalDisc.META_ALPINE, ItemOpticalDisc.META_TINYCORE, ItemOpticalDisc.META_DEBIAN };
        int[] expectedSlotCounts = new int[] { 2, 3, 3, 3, 3, 3, 3, 3, 3, 2, 2, 2 };
        for (int i = 0; i < allMetas.length; i++) {
            OpticalDiscMakerNeiHandler q = new OpticalDiscMakerNeiHandler(discItem, makerItem);
            q.loadCraftingRecipes(new ItemStack(discItem, 1, allMetas[i]));
            assertEquals(
                "Disc meta " + allMetas[i] + " must resolve exactly 1 Optical Disc Maker recipe",
                1,
                q.numRecipes());
            PositionedStack result = q.getResultStack(0);
            assertNotNull(result);
            assertNotNull(result.item);
            assertEquals(allMetas[i], result.item.getItemDamage());
            List<PositionedStack> ingredients = q.getIngredientStacks(0);
            assertNotNull(ingredients);
            assertEquals(
                "Disc meta " + allMetas[i] + " must expose exact input slot count",
                expectedSlotCounts[i],
                ingredients.size());
            assertTrue("Every recipe must have >= 2 input slots", ingredients.size() >= 2);
            for (int j = 0; j < ingredients.size(); j++) {
                PositionedStack ing = ingredients.get(j);
                assertNotNull(ing);
                assertNotNull(ing.item);
                assertTrue("Ingredient stack size must be positive", ing.item.stackSize > 0);
            }
        }

        // 3. Pressing U on ocriscv:disc_maker catalyst displays all 12 fabrication recipes
        OpticalDiscMakerNeiHandler catalystUsage = new OpticalDiscMakerNeiHandler(discItem, makerItem);
        catalystUsage.loadUsageRecipes(new ItemStack(makerItem, 1, 0));
        assertEquals("Usage on Optical Disc Maker block must display all 12 recipes", 12, catalystUsage.numRecipes());

        // 4. Pressing U on ingredients displays exact matching recipes
        assertUsageCount(discItem, makerItem, IngredientKind.GLASS_PANE, 12);
        assertUsageCount(discItem, makerItem, IngredientKind.IRON_INGOT, 6);
        assertUsageCount(discItem, makerItem, IngredientKind.GOLD_INGOT, 3);
        assertUsageCount(discItem, makerItem, IngredientKind.DIAMOND, 3);
        assertUsageCount(discItem, makerItem, IngredientKind.REDSTONE, 2);
        assertUsageCount(discItem, makerItem, IngredientKind.LAPIS, 3);
        assertUsageCount(discItem, makerItem, IngredientKind.BLAZE_POWDER, 1);
        assertUsageCount(discItem, makerItem, IngredientKind.EMERALD, 2);

        // 5. NEIOcRiscVConfig metadata & no-throw registration against compile-only stub
        NEIOcRiscVConfig cfg = new NEIOcRiscVConfig();
        assertEquals(OcRiscVMod.MODNAME, cfg.getName());
        assertEquals(Tags.VERSION, cfg.getVersion());
        cfg.loadConfig();
    }

    private static void assertUsageCount(Item discItem, Item makerItem, IngredientKind kind, int expectedRecipes) {
        ItemStack stack = kind.createDisplayStack(1);
        assertNotNull("Expected display stack for " + kind, stack);
        OpticalDiscMakerNeiHandler usage = new OpticalDiscMakerNeiHandler(discItem, makerItem);
        usage.loadUsageRecipes(stack);
        assertEquals(
            "Ingredient " + kind + " must match expected recipe count",
            expectedRecipes,
            usage.numRecipes());
    }
}
