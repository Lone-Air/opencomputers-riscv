package com.ocriscv.optical.client.nei;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.StatCollector;
import net.minecraftforge.oredict.OreDictionary;

import org.lwjgl.opengl.GL11;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.optical.ItemOpticalDisc;
import com.ocriscv.optical.OpticalDiscMakerRecipes;
import com.ocriscv.optical.OpticalDiscMakerRecipes.BuiltinPreset;
import com.ocriscv.optical.OpticalDiscMakerRecipes.Format;
import com.ocriscv.optical.OpticalDiscMakerRecipes.IngredientKind;
import com.ocriscv.optical.OpticalDiscMakerRecipes.IngredientRequirement;
import com.ocriscv.optical.OpticalDiscMakerRecipes.Mode;
import com.ocriscv.optical.OpticalDiscMakerRecipes.RecipeSpec;
import com.ocriscv.optical.gui.GuiOpticalDiscMaker;

import codechicken.nei.NEIServerUtils;
import codechicken.nei.PositionedStack;
import codechicken.nei.recipe.TemplateRecipeHandler;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * GTNH NotEnoughItems Unofficial (CodeChicken NEI 1.7.10) recipe &amp; usage handler for the
 * powered Optical Disc Maker ({@code ocriscv:disc_maker}).
 *
 * <p>
 * Displays all 12 disc fabrication recipes (9 {@code CD/DVD/EVD x ROM/-R/-RW} specifications plus
 * the 3 built-in bootable RISC-V Live CD ROM presets) with OreDictionary ingredient cycling,
 * energy &amp; duration readouts, {@code GuiOpticalDiscMaker} progress-bar click area, and full
 * catalyst/usage lookup when pressing {@code U} on {@code ocriscv:disc_maker} or any input
 * material, or pressing {@code R} on any optical disc.
 */
@SideOnly(Side.CLIENT)
public class OpticalDiscMakerNeiHandler extends TemplateRecipeHandler {

    public static final String RECIPE_ID = "ocriscv.disc_maker";
    public static final String HANDLER_CLASS_NAME = "com.ocriscv.optical.client.nei.OpticalDiscMakerNeiHandler";

    private static final int SLOT_0_X = 14;
    private static final int SLOT_1_X = 38;
    private static final int SLOT_2_X = 62;
    private static final int OUTPUT_X = 136;
    private static final int SLOT_Y = 18;

    private static final int ARROW_X = 86;
    private static final int ARROW_Y = 21;
    private static final int ARROW_W = 42;
    private static final int ARROW_H = 10;

    private final Item discItemOverride;
    private final Item discMakerItemOverride;

    public OpticalDiscMakerNeiHandler() {
        this(null, null);
    }

    /** Package-private constructor allowing headless JUnit tests to inject mock items. */
    OpticalDiscMakerNeiHandler(Item discItemOverride, Item discMakerItemOverride) {
        this.discItemOverride = discItemOverride;
        this.discMakerItemOverride = discMakerItemOverride;
    }

    @Override
    public String getRecipeName() {
        String key = "nei.ocriscv.disc_maker.title";
        if (StatCollector.canTranslate(key)) {
            return StatCollector.translateToLocal(key);
        }
        return "Optical Disc Maker";
    }

    @Override
    public String getGuiTexture() {
        return "textures/gui/container/furnace.png";
    }

    @Override
    public String getOverlayIdentifier() {
        return RECIPE_ID;
    }

    @Override
    public Class<? extends GuiContainer> getGuiClass() {
        return GuiOpticalDiscMaker.class;
    }

    @Override
    public int recipiesPerPage() {
        return 2;
    }

    @Override
    public void loadTransferRects() {
        // Clickable progress bar inside GuiOpticalDiscMaker (Container GUI coords offset by NEI's (5, 11)).
        transferRects.add(new RecipeTransferRect(new Rectangle(79, 34, 62, 12), RECIPE_ID));
    }

    @Override
    public void loadCraftingRecipes(String outputId, Object... results) {
        if (RECIPE_ID.equals(outputId)) {
            loadAllRecipes();
        } else {
            super.loadCraftingRecipes(outputId, results);
        }
    }

    @Override
    public void loadCraftingRecipes(ItemStack result) {
        if (result == null || result.getItem() == null) {
            return;
        }
        List<DisplayRecipe> all = buildAllDisplayRecipes();
        for (int i = 0; i < all.size(); i++) {
            DisplayRecipe entry = all.get(i);
            if (NEIServerUtils.areStacksSameTypeCrafting(entry.output, result)) {
                arecipes.add(new CachedDiscMakerRecipe(entry));
            }
        }
    }

    @Override
    public void loadUsageRecipes(String inputId, Object... ingredients) {
        if (RECIPE_ID.equals(inputId)) {
            loadAllRecipes();
        } else {
            super.loadUsageRecipes(inputId, ingredients);
        }
    }

    @Override
    public void loadUsageRecipes(ItemStack ingredient) {
        if (ingredient == null || ingredient.getItem() == null) {
            return;
        }
        Item makerItem = resolveDiscMakerItem();
        if (makerItem != null && ingredient.getItem() == makerItem) {
            loadAllRecipes();
            return;
        }
        List<DisplayRecipe> all = buildAllDisplayRecipes();
        for (int i = 0; i < all.size(); i++) {
            DisplayRecipe entry = all.get(i);
            if (matchesAnyInput(entry.spec, ingredient)) {
                arecipes.add(new CachedDiscMakerRecipe(entry));
            }
        }
    }

    private void loadAllRecipes() {
        List<DisplayRecipe> all = buildAllDisplayRecipes();
        for (int i = 0; i < all.size(); i++) {
            arecipes.add(new CachedDiscMakerRecipe(all.get(i)));
        }
    }

    private static boolean matchesAnyInput(RecipeSpec spec, ItemStack ingredient) {
        if (spec == null || ingredient == null) {
            return false;
        }
        for (int slot = 0; slot < 3; slot++) {
            IngredientRequirement req = spec.getRequirement(slot);
            if (req != null && req.matches(ingredient)) {
                return true;
            }
        }
        return false;
    }

    private Item resolveDiscItem() {
        return (discItemOverride != null) ? discItemOverride : OcRiscVMod.itemOpticalDisc;
    }

    private Item resolveDiscMakerItem() {
        if (discMakerItemOverride != null) {
            return discMakerItemOverride;
        }
        return (OcRiscVMod.blockOpticalDiscMaker != null) ? Item.getItemFromBlock(OcRiscVMod.blockOpticalDiscMaker)
            : null;
    }

    /**
     * Builds the deterministic ordered list of all 12 Optical Disc Maker NEI entries:
     * 9 standard {@code Format x Mode} recipes followed by the 3 built-in Live CD ROM presets.
     */
    List<DisplayRecipe> buildAllDisplayRecipes() {
        List<DisplayRecipe> list = new ArrayList<DisplayRecipe>(12);
        Item discItem = resolveDiscItem();
        if (discItem == null) {
            return list;
        }
        Format[] formats = Format.values();
        Mode[] modes = Mode.values();
        for (int f = 0; f < formats.length; f++) {
            for (int m = 0; m < modes.length; m++) {
                RecipeSpec spec = OpticalDiscMakerRecipes.getRecipe(formats[f], modes[m]);
                if (spec == null) {
                    continue;
                }
                ItemStack out = new ItemStack(discItem, 1, spec.getOutputMeta());
                list.add(new DisplayRecipe(spec, out, null));
            }
        }
        RecipeSpec cdRomSpec = OpticalDiscMakerRecipes.getRecipe(Format.CD, Mode.ROM);
        if (cdRomSpec != null) {
            List<BuiltinPreset> presets = OpticalDiscMakerRecipes.getBuiltinPresets();
            for (int i = 0; i < presets.size(); i++) {
                BuiltinPreset preset = presets.get(i);
                ItemStack out = new ItemStack(discItem, 1, preset.discMeta);
                list.add(new DisplayRecipe(cdRomSpec, out, preset));
            }
        }
        return list;
    }

    /**
     * Expands an {@link IngredientRequirement} into display-safe {@link ItemStack}s (exact required
     * stack size, concrete metadata so NEI never renders missing-texture wildcards), including all
     * OreDictionary alternatives when available.
     */
    static List<ItemStack> resolveIngredientPermutations(IngredientRequirement req) {
        List<ItemStack> result = new ArrayList<ItemStack>();
        if (req == null) {
            return result;
        }
        ItemStack primary = req.createDisplayStack();
        if (primary != null && primary.getItem() != null) {
            result.add(primary);
        }
        IngredientKind kind = req.kind;
        String oreName = kind.getOreName();
        if (oreName != null) {
            try {
                if (OreDictionary.doesOreNameExist(oreName)) {
                    List<ItemStack> ores = OreDictionary.getOres(oreName);
                    if (ores != null) {
                        for (int i = 0; i < ores.size() && result.size() < 24; i++) {
                            ItemStack oreStack = ores.get(i);
                            if (oreStack == null || oreStack.getItem() == null) {
                                continue;
                            }
                            int meta = oreStack.getItemDamage();
                            if (meta == OreDictionary.WILDCARD_VALUE) {
                                meta = (kind.getRequiredMeta() >= 0) ? kind.getRequiredMeta() : 0;
                            }
                            ItemStack candidate = new ItemStack(oreStack.getItem(), req.count, meta);
                            if (!containsExactStack(result, candidate)) {
                                result.add(candidate);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
                // OreDictionary unavailable in standalone headless unit tests.
            }
        }
        return result;
    }

    private static boolean containsExactStack(List<ItemStack> list, ItemStack stack) {
        for (int i = 0; i < list.size(); i++) {
            ItemStack cur = list.get(i);
            if (cur.getItem() == stack.getItem() && cur.getItemDamage() == stack.getItemDamage()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void drawBackground(int recipe) {
        GL11.glColor4f(1.0f, 1.0f, 1.0f, 1.0f);
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        // Dark industrial recipe card background matching GuiOpticalDiscMaker aesthetic
        Gui.drawRect(4, 2, 162, 62, 0xFF22262E);
        Gui.drawRect(5, 3, 161, 61, 0xFF2B303A);

        // 3 input slots + 1 output slot
        drawSlotFrame(SLOT_0_X - 1, SLOT_Y - 1);
        drawSlotFrame(SLOT_1_X - 1, SLOT_Y - 1);
        drawSlotFrame(SLOT_2_X - 1, SLOT_Y - 1);
        drawSlotFrame(OUTPUT_X - 1, SLOT_Y - 1);

        // Animated progress bar between inputs and output
        Gui.drawRect(ARROW_X, ARROW_Y, ARROW_X + ARROW_W, ARROW_Y + ARROW_H, 0xFF171A20);
        int fillW = (cycleticks % 40) * (ARROW_W - 2) / 39;
        if (fillW > 0) {
            Gui.drawRect(ARROW_X + 1, ARROW_Y + 1, ARROW_X + 1 + fillW, ARROW_Y + ARROW_H - 1, 0xFF33B5E5);
        }
        GL11.glEnable(GL11.GL_TEXTURE_2D);
    }

    private static void drawSlotFrame(int x, int y) {
        Gui.drawRect(x, y, x + 18, y + 18, 0xFF14171D);
        Gui.drawRect(x + 1, y + 1, x + 17, y + 17, 0xFF3A414E);
    }

    @Override
    public void drawExtras(int recipe) {
        if (recipe < 0 || recipe >= arecipes.size()) {
            return;
        }
        CachedRecipe cached = arecipes.get(recipe);
        if (!(cached instanceof CachedDiscMakerRecipe)) {
            return;
        }
        DisplayRecipe entry = ((CachedDiscMakerRecipe) cached).entry;
        Minecraft mc = Minecraft.getMinecraft();
        FontRenderer fr = (mc != null) ? mc.fontRenderer : null;
        if (fr == null) {
            return;
        }

        String header;
        if (entry.builtinPreset != null) {
            header = entry.builtinPreset.displayName + " (CD-ROM)";
        } else {
            header = entry.spec.getDisplayLabel() + " (" + entry.spec.format.getDisplayCapacity() + ")";
        }
        fr.drawString(header, 8, 6, 0xE6EDF3, false);

        double secs = entry.spec.ticks / 20.0D;
        String energyLine = String
            .format(Locale.ROOT, "%.0f OC  |  %.1fs (%d t)", entry.spec.totalEnergy, secs, entry.spec.ticks);
        fr.drawString(energyLine, 8, 39, 0x7FD4FF, false);

        String hint;
        if (entry.builtinPreset != null) {
            hint = translateOrFallback("nei.ocriscv.disc_maker.builtin_hint", "Built-in Live CD ROM Preset");
        } else if (entry.spec.mode == Mode.ROM) {
            hint = translateOrFallback("nei.ocriscv.disc_maker.rom_hint", "Stamps selected server .iso / Live CD");
        } else {
            hint = translateOrFallback("nei.ocriscv.disc_maker.blank_hint", "Blank optical media (no ISO required)");
        }
        fr.drawString(hint, 8, 50, 0xA8B3C2, false);
    }

    private static String translateOrFallback(String key, String fallback) {
        return StatCollector.canTranslate(key) ? StatCollector.translateToLocal(key) : fallback;
    }

    static final class DisplayRecipe {

        final RecipeSpec spec;
        final ItemStack output;
        final BuiltinPreset builtinPreset;

        DisplayRecipe(RecipeSpec spec, ItemStack output, BuiltinPreset builtinPreset) {
            this.spec = spec;
            this.output = output;
            this.builtinPreset = builtinPreset;
        }
    }

    final class CachedDiscMakerRecipe extends CachedRecipe {

        final DisplayRecipe entry;
        private final List<PositionedStack> inputs;
        private final PositionedStack output;

        CachedDiscMakerRecipe(DisplayRecipe entry) {
            this.entry = entry;
            this.inputs = new ArrayList<PositionedStack>(3);
            int[] xs = new int[] { SLOT_0_X, SLOT_1_X, SLOT_2_X };
            for (int slot = 0; slot < 3; slot++) {
                IngredientRequirement req = entry.spec.getRequirement(slot);
                if (req == null) {
                    continue;
                }
                List<ItemStack> perms = resolveIngredientPermutations(req);
                if (!perms.isEmpty()) {
                    this.inputs.add(new PositionedStack(perms, xs[slot], SLOT_Y));
                }
            }
            this.output = new PositionedStack(entry.output.copy(), OUTPUT_X, SLOT_Y);
        }

        @Override
        public List<PositionedStack> getIngredients() {
            return getCycledIngredients(cycleticks / 20, inputs);
        }

        @Override
        public PositionedStack getResult() {
            return output;
        }
    }
}
