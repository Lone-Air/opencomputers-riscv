package codechicken.nei.api;

import java.util.List;

import net.minecraft.client.gui.inventory.GuiContainer;

import codechicken.nei.PositionedStack;
import codechicken.nei.recipe.IRecipeHandler;

/** Compile-only stub for NotEnoughItems {@code IOverlayHandler} (excluded from output JARs). */
public interface IOverlayHandler {

    void overlayRecipe(GuiContainer firstGui, IRecipeHandler recipe, int recipeIndex, boolean shift);

    default boolean canFillCraftingGrid(GuiContainer firstGui, IRecipeHandler recipe, int recipeIndex) {
        return false;
    }

    default List<PositionedStack> getIngredients(GuiContainer firstGui, IRecipeHandler recipe, int recipeIndex) {
        return null;
    }
}
