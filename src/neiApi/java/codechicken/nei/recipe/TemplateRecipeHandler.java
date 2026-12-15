package codechicken.nei.recipe;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;

import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.inventory.Container;
import net.minecraft.item.ItemStack;

import codechicken.nei.PositionedStack;
import codechicken.nei.api.IOverlayHandler;
import codechicken.nei.api.IRecipeOverlayRenderer;

/** Compile-only stub for NotEnoughItems {@code TemplateRecipeHandler} (excluded from output JARs). */
public abstract class TemplateRecipeHandler implements ICraftingHandler, IUsageHandler {

    public int cycleticks = 0;
    public ArrayList<CachedRecipe> arecipes = new ArrayList<CachedRecipe>();
    public LinkedList<RecipeTransferRect> transferRects = new LinkedList<RecipeTransferRect>();

    public TemplateRecipeHandler() {
        loadTransferRects();
    }

    public abstract String getGuiTexture();

    public String getOverlayIdentifier() {
        return null;
    }

    public Class<? extends GuiContainer> getGuiClass() {
        return null;
    }

    public void loadTransferRects() {}

    public TemplateRecipeHandler newInstance() {
        try {
            return getClass().newInstance();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public void loadCraftingRecipes(String outputId, Object... results) {
        if ("item".equals(outputId) && results != null && results.length > 0 && results[0] instanceof ItemStack) {
            loadCraftingRecipes((ItemStack) results[0]);
        }
    }

    public void loadCraftingRecipes(ItemStack result) {}

    public void loadUsageRecipes(String inputId, Object... ingredients) {
        if ("item".equals(inputId) && ingredients != null && ingredients.length > 0
            && ingredients[0] instanceof ItemStack) {
            loadUsageRecipes((ItemStack) ingredients[0]);
        }
    }

    public void loadUsageRecipes(ItemStack ingredient) {}

    @Override
    public ICraftingHandler getRecipeHandler(String outputId, Object... results) {
        TemplateRecipeHandler handler = newInstance();
        handler.loadCraftingRecipes(outputId, results);
        return handler;
    }

    @Override
    public IUsageHandler getUsageHandler(String inputId, Object... ingredients) {
        TemplateRecipeHandler handler = newInstance();
        handler.loadUsageRecipes(inputId, ingredients);
        return handler;
    }

    @Override
    public int numRecipes() {
        return arecipes.size();
    }

    @Override
    public void drawBackground(int recipe) {}

    @Override
    public void drawForeground(int recipe) {
        drawExtras(recipe);
    }

    public void drawExtras(int recipe) {}

    @Override
    public List<PositionedStack> getIngredientStacks(int recipe) {
        return arecipes.get(recipe)
            .getIngredients();
    }

    @Override
    public List<PositionedStack> getOtherStacks(int recipe) {
        return arecipes.get(recipe)
            .getOtherStacks();
    }

    @Override
    public PositionedStack getResultStack(int recipe) {
        return arecipes.get(recipe)
            .getResult();
    }

    @Override
    public void onUpdate() {
        cycleticks++;
    }

    @Override
    public boolean hasOverlay(GuiContainer gui, Container container, int recipe) {
        return false;
    }

    @Override
    public IRecipeOverlayRenderer getOverlayRenderer(GuiContainer gui, int recipe) {
        return null;
    }

    @Override
    public IOverlayHandler getOverlayHandler(GuiContainer gui, int recipe) {
        return null;
    }

    @Override
    public int recipiesPerPage() {
        return 2;
    }

    @Override
    public List<String> handleTooltip(GuiRecipe<?> gui, List<String> currenttip, int recipe) {
        return currenttip;
    }

    @Override
    public List<String> handleItemTooltip(GuiRecipe<?> gui, ItemStack stack, List<String> currenttip, int recipe) {
        return currenttip;
    }

    @Override
    public boolean keyTyped(GuiRecipe<?> gui, char keyChar, int keyCode, int recipe) {
        return false;
    }

    @Override
    public boolean mouseClicked(GuiRecipe<?> gui, int button, int recipe) {
        return false;
    }

    public abstract class CachedRecipe {

        public abstract PositionedStack getResult();

        public List<PositionedStack> getIngredients() {
            return Collections.emptyList();
        }

        public List<PositionedStack> getOtherStacks() {
            return Collections.emptyList();
        }

        public List<PositionedStack> getCycledIngredients(int cycle, List<PositionedStack> ingredients) {
            for (int i = 0; i < ingredients.size(); i++) {
                ingredients.get(i)
                    .setPermutationToRender(cycle);
            }
            return ingredients;
        }
    }

    public static class RecipeTransferRect {

        public Rectangle rect;
        public String outputId;
        public Object[] results;

        public RecipeTransferRect(Rectangle rectangle, String outputId, Object... results) {
            this.rect = rectangle;
            this.outputId = outputId;
            this.results = results;
        }
    }
}
