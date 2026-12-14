package com.ocriscv.recipe;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.block.Block;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraftforge.oredict.OreDictionary;
import net.minecraftforge.oredict.ShapedOreRecipe;
import net.minecraftforge.oredict.ShapelessOreRecipe;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;

import cpw.mods.fml.common.registry.GameRegistry;
import li.cil.oc.api.Items;
import li.cil.oc.api.detail.ItemInfo;

/**
 * Configurable JSON-driven crafting recipe registry for OpenComputers RISC-V
 * ({@code config/ocriscv/recipes.json}).
 *
 * <p>
 * On first launch (when {@link OcRiscVConfig#enableCustomRecipes} is {@code true}), writes all
 * built-in OpenComputers-aligned default recipes to {@code config/ocriscv/recipes.json}. Server
 * administrators and modpack authors (e.g. GTNH) can customize patterns, ingredients, output
 * counts, or set {@code "enabled": false} to disable individual recipes without modifying the mod
 * JAR.
 *
 * <p>
 * Strictly dedicated-server safe: zero client or LWJGL dependencies.
 */
public final class OcRiscVRecipeRegistry {

    public static final int SCHEMA_VERSION = 1;
    public static final String RECIPES_SUBPATH = "ocriscv" + File.separator + "recipes.json";
    public static final String TYPE_SHAPED = "shaped";
    public static final String TYPE_SHAPELESS = "shapeless";

    public static final String SPECIAL_EEPROM_BIOS = "ocriscv:eeprom_bios";
    public static final String SPECIAL_EEPROM_LINUX = "ocriscv:eeprom_linux";
    public static final String SPECIAL_EEPROM_EDK2 = "ocriscv:eeprom_edk2";
    public static final String SPECIAL_FLOPPY_RISCOS = "ocriscv:floppy_riscos";
    public static final String SPECIAL_FLOPPY_LIBOC_SDK = "ocriscv:floppy_liboc_sdk";

    private static final String DEFAULT_COMMENT = "OpenComputers RISC-V custom crafting recipes (config/ocriscv/recipes.json). "
        + "Delete this file to regenerate defaults. Set enableCustomRecipes=false in ocriscv.cfg to ignore this file. "
        + "Item syntax: minecraft:item[:meta], modid:item[:meta] (meta may be * for wildcard on ingredients), "
        + "ore:oreDictName (ingredients only), oc:ocItemName, or special stacks "
        + "(ocriscv:eeprom_bios, ocriscv:eeprom_linux, ocriscv:eeprom_edk2, ocriscv:floppy_riscos, ocriscv:floppy_liboc_sdk). "
        + "Use '|' for fallback chains (e.g. 'oc:chip2|ore:ingotGold|minecraft:gold_ingot'). "
        + "Set \"enabled\": false to disable a recipe. Supported types: \"shaped\", \"shapeless\".";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting()
        .disableHtmlEscaping()
        .create();

    private static final Map<String, ItemStack> SPECIAL_STACKS = new ConcurrentHashMap<String, ItemStack>();

    private static volatile File recipesFile;

    private OcRiscVRecipeRegistry() {}

    /**
     * Top-level JSON document for {@code config/ocriscv/recipes.json}.
     */
    public static final class RecipeFile {

        public String _comment;
        public int schemaVersion = SCHEMA_VERSION;
        public List<RecipeEntry> recipes;
    }

    /**
     * Single crafting recipe entry in {@code recipes.json}.
     */
    public static final class RecipeEntry {

        public String id;
        public boolean enabled = true;
        public String type;
        public String output;
        public int count = 1;
        public List<String> pattern;
        public Map<String, String> key;
        public List<String> ingredients;
    }

    /**
     * Summary returned by recipe registration / validation passes.
     */
    public static final class RegistrationResult {

        public final int registered;
        public final int disabled;
        public final int skipped;

        public RegistrationResult(int registered, int disabled, int skipped) {
            this.registered = registered;
            this.disabled = disabled;
            this.skipped = skipped;
        }
    }

    /**
     * Pluggable item/ingredient resolver (allows headless unit testing without a live Forge registry).
     */
    public interface ItemResolver {

        /**
         * Resolves an ingredient token (may be an {@link ItemStack} or an OreDictionary {@link String}).
         * Returns {@code null} if unresolvable.
         */
        Object resolveIngredient(String token);

        /**
         * Resolves an output item token with the given stack count ({@code 1..64}).
         * Returns {@code null} if unresolvable.
         */
        ItemStack resolveOutput(String token, int count);
    }

    /**
     * Pluggable recipe registration sink (defaults to Forge {@link GameRegistry}).
     */
    public interface RecipeSink {

        void addShaped(String id, ItemStack output, Object... params);

        void addShapeless(String id, ItemStack output, Object... ingredients);
    }

    /**
     * Initializes the {@code config/ocriscv/recipes.json} file path during {@code preInit}.
     */
    public static void init(File modConfigDir) {
        if (modConfigDir == null) {
            recipesFile = null;
            return;
        }
        File file = new File(modConfigDir, RECIPES_SUBPATH);
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            OcRiscVMod.LOG.warn("Failed to create recipe config directory: {}", parent.getAbsolutePath());
        }
        recipesFile = file;
    }

    /** Returns the configured {@code recipes.json} file, or {@code null} if not initialized. */
    public static File getRecipesFile() {
        return recipesFile;
    }

    /**
     * Registers a special named stack (such as {@link #SPECIAL_EEPROM_BIOS}) so it can be referenced
     * as an output or ingredient in {@code recipes.json}.
     */
    public static void registerSpecialStack(String id, ItemStack stack) {
        if (id == null || id.trim()
            .isEmpty() || stack == null) {
            return;
        }
        SPECIAL_STACKS.put(
            id.trim()
                .toLowerCase(Locale.ROOT),
            stack.copy());
    }

    /** Clears all registered special named stacks (for unit tests). */
    public static void clearSpecialStacksForTest() {
        SPECIAL_STACKS.clear();
    }

    /**
     * Loads (or auto-generates) {@code config/ocriscv/recipes.json} and registers all enabled
     * recipes with Forge's {@link GameRegistry}.
     */
    public static RegistrationResult registerAllRecipes() {
        return registerAllRecipes(DefaultItemResolver.INSTANCE, ForgeRecipeSink.INSTANCE);
    }

    /**
     * Loads (or auto-generates) {@code config/ocriscv/recipes.json} and registers all enabled
     * recipes using the supplied resolver and sink.
     */
    public static RegistrationResult registerAllRecipes(ItemResolver resolver, RecipeSink sink) {
        List<RecipeEntry> entries;
        File file = recipesFile;
        if (!OcRiscVConfig.enableCustomRecipes || file == null) {
            entries = buildDefaultRecipeFile().recipes;
            OcRiscVMod.LOG.info(
                "Custom recipes disabled (or config path unset); registering {} built-in default recipes.",
                entries.size());
        } else {
            entries = loadOrCreateRecipeEntries(file);
        }
        RegistrationResult result = registerEntries(entries, resolver, sink);
        OcRiscVMod.LOG.info(
            "Registered {} OC-RISC-V crafting recipes ({} disabled, {} skipped).",
            result.registered,
            result.disabled,
            result.skipped);
        return result;
    }

    /**
     * Loads recipe entries from {@code file}, auto-generating it with defaults if missing, and
     * falling back cleanly to built-in defaults if the file is malformed or unreadable.
     */
    public static List<RecipeEntry> loadOrCreateRecipeEntries(File file) {
        if (!file.exists()) {
            RecipeFile defaults = buildDefaultRecipeFile();
            try {
                writeRecipeFile(file, defaults);
                OcRiscVMod.LOG.info(
                    "Generated default recipe config at {} ({} recipes).",
                    file.getAbsolutePath(),
                    defaults.recipes.size());
            } catch (IOException e) {
                OcRiscVMod.LOG.warn("Could not write default recipes.json to {}: {}", file.getAbsolutePath(), e.getMessage());
            }
            return defaults.recipes;
        }
        try (Reader reader = new BufferedReader(
            new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            RecipeFile parsed = parseRecipeFile(reader);
            if (parsed == null || parsed.recipes == null) {
                OcRiscVMod.LOG.error(
                    "Malformed recipes.json at {} (missing 'recipes' array); falling back to built-in defaults.",
                    file.getAbsolutePath());
                return buildDefaultRecipeFile().recipes;
            }
            return parsed.recipes;
        } catch (IOException | JsonParseException e) {
            OcRiscVMod.LOG.error(
                "Failed to parse recipes.json at {} ({}); falling back to built-in defaults.",
                file.getAbsolutePath(),
                e.getMessage());
            return buildDefaultRecipeFile().recipes;
        }
    }

    /** Serializes a {@link RecipeFile} to pretty-printed JSON. */
    public static String toJson(RecipeFile recipeFile) {
        return GSON.toJson(recipeFile);
    }

    /** Parses a {@link RecipeFile} from a {@link Reader}. */
    public static RecipeFile parseRecipeFile(Reader reader) throws JsonParseException {
        return GSON.fromJson(reader, RecipeFile.class);
    }

    /** Writes a {@link RecipeFile} to disk in UTF-8. */
    public static void writeRecipeFile(File file, RecipeFile recipeFile) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        try (OutputStreamWriter writer = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            writer.write(toJson(recipeFile));
            writer.write('\n');
        }
    }

    /**
     * Parses a {@link Reader} and validates/registers all enabled recipes into {@code sink}.
     * Falls back to built-in defaults if the JSON is malformed.
     */
    public static RegistrationResult parseAndValidate(Reader reader, ItemResolver resolver, RecipeSink sink) {
        List<RecipeEntry> entries;
        try {
            RecipeFile parsed = parseRecipeFile(reader);
            if (parsed == null || parsed.recipes == null) {
                OcRiscVMod.LOG.error("Malformed recipes JSON (missing 'recipes' array); falling back to defaults.");
                entries = buildDefaultRecipeFile().recipes;
            } else {
                entries = parsed.recipes;
            }
        } catch (JsonParseException e) {
            OcRiscVMod.LOG.error("Corrupt recipes JSON ({}); falling back to defaults.", e.getMessage());
            entries = buildDefaultRecipeFile().recipes;
        }
        return registerEntries(entries, resolver, sink);
    }

    /**
     * Validates and registers a list of {@link RecipeEntry} items, skipping any single invalid or
     * unresolvable recipe with a clear {@code WARN} log.
     */
    public static RegistrationResult registerEntries(List<RecipeEntry> entries, ItemResolver resolver, RecipeSink sink) {
        int registered = 0;
        int disabled = 0;
        int skipped = 0;
        if (entries == null) {
            return new RegistrationResult(0, 0, 0);
        }
        for (RecipeEntry entry : entries) {
            if (entry == null) {
                OcRiscVMod.LOG.warn("Skipping null recipe entry in recipes.json");
                skipped++;
                continue;
            }
            String id = (entry.id != null && !entry.id.trim()
                .isEmpty()) ? entry.id.trim() : "<unnamed>";
            if (!entry.enabled) {
                disabled++;
                continue;
            }
            if (entry.output == null || entry.output.trim()
                .isEmpty()) {
                OcRiscVMod.LOG.warn("Skipping recipe '{}': missing 'output'", id);
                skipped++;
                continue;
            }
            int count = Math.max(1, Math.min(64, entry.count <= 0 ? 1 : entry.count));
            ItemStack outputStack = resolveFallbackOutput(entry.output, count, resolver);
            if (outputStack == null) {
                OcRiscVMod.LOG.warn("Skipping recipe '{}': unresolvable output '{}'", id, entry.output);
                skipped++;
                continue;
            }
            String type = entry.type == null ? "" : entry.type.trim()
                .toLowerCase(Locale.ROOT);
            if (TYPE_SHAPED.equals(type)) {
                if (registerShapedEntry(id, entry, outputStack, resolver, sink)) {
                    registered++;
                } else {
                    skipped++;
                }
            } else if (TYPE_SHAPELESS.equals(type)) {
                if (registerShapelessEntry(id, entry, outputStack, resolver, sink)) {
                    registered++;
                } else {
                    skipped++;
                }
            } else {
                OcRiscVMod.LOG.warn("Skipping recipe '{}': unsupported type '{}'", id, entry.type);
                skipped++;
            }
        }
        return new RegistrationResult(registered, disabled, skipped);
    }

    private static boolean registerShapedEntry(String id, RecipeEntry entry, ItemStack output, ItemResolver resolver,
        RecipeSink sink) {
        if (entry.pattern == null || entry.pattern.isEmpty() || entry.pattern.size() > 3) {
            OcRiscVMod.LOG.warn("Skipping shaped recipe '{}': pattern must have 1..3 rows", id);
            return false;
        }
        int width = -1;
        Set<Character> usedChars = new LinkedHashSet<Character>();
        for (String row : entry.pattern) {
            if (row == null || row.isEmpty() || row.length() > 3) {
                OcRiscVMod.LOG.warn("Skipping shaped recipe '{}': pattern row must have length 1..3", id);
                return false;
            }
            if (width < 0) {
                width = row.length();
            } else if (row.length() != width) {
                OcRiscVMod.LOG.warn("Skipping shaped recipe '{}': pattern rows must have equal width", id);
                return false;
            }
            for (int i = 0; i < row.length(); i++) {
                char c = row.charAt(i);
                if (c != ' ') {
                    usedChars.add(Character.valueOf(c));
                }
            }
        }
        if (usedChars.isEmpty()) {
            OcRiscVMod.LOG.warn("Skipping shaped recipe '{}': pattern has no non-space symbols", id);
            return false;
        }
        if (entry.key == null || entry.key.isEmpty()) {
            OcRiscVMod.LOG.warn("Skipping shaped recipe '{}': missing 'key' map", id);
            return false;
        }
        List<Object> params = new ArrayList<Object>(entry.pattern.size() + usedChars.size() * 2);
        params.addAll(entry.pattern);
        for (Character ch : usedChars) {
            String spec = entry.key.get(String.valueOf(ch));
            if (spec == null || spec.trim()
                .isEmpty()) {
                OcRiscVMod.LOG.warn("Skipping shaped recipe '{}': pattern symbol '{}' missing from 'key'", id, ch);
                return false;
            }
            Object ingredient = resolveFallbackIngredient(spec, resolver);
            if (ingredient == null) {
                OcRiscVMod.LOG.warn(
                    "Skipping shaped recipe '{}': unresolvable ingredient '{}' for key '{}'",
                    id,
                    spec,
                    ch);
                return false;
            }
            params.add(ch);
            params.add(ingredient);
        }
        sink.addShaped(id, output, params.toArray());
        return true;
    }

    private static boolean registerShapelessEntry(String id, RecipeEntry entry, ItemStack output, ItemResolver resolver,
        RecipeSink sink) {
        if (entry.ingredients == null || entry.ingredients.isEmpty() || entry.ingredients.size() > 9) {
            OcRiscVMod.LOG.warn("Skipping shapeless recipe '{}': ingredients must have 1..9 entries", id);
            return false;
        }
        Object[] resolved = new Object[entry.ingredients.size()];
        for (int i = 0; i < entry.ingredients.size(); i++) {
            String spec = entry.ingredients.get(i);
            Object ing = resolveFallbackIngredient(spec, resolver);
            if (ing == null) {
                OcRiscVMod.LOG.warn("Skipping shapeless recipe '{}': unresolvable ingredient '{}'", id, spec);
                return false;
            }
            resolved[i] = ing;
        }
        sink.addShapeless(id, output, resolved);
        return true;
    }

    /**
     * Resolves a {@code |}-delimited fallback chain for an ingredient, returning the first
     * resolvable candidate or {@code null}.
     */
    public static Object resolveFallbackIngredient(String spec, ItemResolver resolver) {
        if (spec == null || resolver == null) {
            return null;
        }
        String[] candidates = spec.split("\\|");
        for (String raw : candidates) {
            String candidate = raw.trim();
            if (candidate.isEmpty()) {
                continue;
            }
            Object resolved = resolver.resolveIngredient(candidate);
            if (resolved != null) {
                return resolved;
            }
        }
        return null;
    }

    /**
     * Resolves a {@code |}-delimited fallback chain for an output, returning the first resolvable
     * {@link ItemStack} or {@code null}.
     */
    public static ItemStack resolveFallbackOutput(String spec, int count, ItemResolver resolver) {
        if (spec == null || resolver == null) {
            return null;
        }
        String[] candidates = spec.split("\\|");
        for (String raw : candidates) {
            String candidate = raw.trim();
            if (candidate.isEmpty()) {
                continue;
            }
            ItemStack resolved = resolver.resolveOutput(candidate, count);
            if (resolved != null) {
                return resolved;
            }
        }
        return null;
    }

    /**
     * Builds the complete default {@link RecipeFile} containing all 40 OpenComputers-aligned mod
     * recipes.
     */
    public static RecipeFile buildDefaultRecipeFile() {
        RecipeFile file = new RecipeFile();
        file._comment = DEFAULT_COMMENT;
        file.schemaVersion = SCHEMA_VERSION;
        file.recipes = new ArrayList<RecipeEntry>(40);
        List<RecipeEntry> r = file.recipes;

        // 1. EEPROMs & Loot Floppies (5 shapeless recipes)
        r.add(shapeless("ocriscv:eeprom_bios", SPECIAL_EEPROM_BIOS, 1, "oc:eeprom", "minecraft:redstone_torch"));
        r.add(shapeless("ocriscv:eeprom_linux", SPECIAL_EEPROM_LINUX, 1, "oc:eeprom", "minecraft:compass"));
        r.add(shapeless("ocriscv:eeprom_edk2", SPECIAL_EEPROM_EDK2, 1, "oc:eeprom", "minecraft:repeater"));
        r.add(shapeless("ocriscv:floppy_riscos", SPECIAL_FLOPPY_RISCOS, 1, "oc:floppy", "minecraft:redstone_torch"));
        r.add(shapeless("ocriscv:floppy_liboc_sdk", SPECIAL_FLOPPY_LIBOC_SDK, 1, "oc:floppy", "minecraft:book"));

        // 2. Optical & Storage Machines (5 shaped recipes)
        r.add(
            shaped(
                "ocriscv:optical_drive",
                "ocriscv:optical_drive",
                1,
                rows("III", "GDT", "ICI"),
                "I",
                "ore:ingotIron",
                "G",
                "ore:paneGlass",
                "D",
                "oc:diskDrive|minecraft:iron_bars",
                "T",
                "oc:transistor|ore:dustRedstone",
                "C",
                "oc:chip1|ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:optical_burner",
                "ocriscv:optical_burner",
                1,
                rows("GCG", "RDR", "IPI"),
                "G",
                "ore:ingotGold",
                "C",
                "oc:chip2|ore:ingotGold",
                "R",
                "ore:dustRedstone",
                "D",
                "ocriscv:optical_drive",
                "I",
                "ore:ingotIron",
                "P",
                "oc:capacitor|minecraft:redstone_block"));

        r.add(
            shaped(
                "ocriscv:disc_maker",
                "ocriscv:disc_maker",
                1,
                rows("IPI", "GBG", "CKC"),
                "I",
                "ore:ingotIron",
                "P",
                "minecraft:piston",
                "G",
                "ore:paneGlass",
                "B",
                "oc:printedCircuitBoard|ore:ingotIron",
                "C",
                "oc:chip1|ore:dustRedstone",
                "K",
                "oc:capacitor|minecraft:redstone_block"));

        r.add(
            shaped(
                "ocriscv:data_downloader",
                "ocriscv:data_downloader",
                1,
                rows("ICI", "HPH", "BKB"),
                "I",
                "ore:ingotIron",
                "C",
                "oc:chip2|ore:ingotGold",
                "H",
                "minecraft:hopper",
                "P",
                "oc:hdd1|minecraft:iron_block",
                "B",
                "oc:printedCircuitBoard|ore:ingotIron",
                "K",
                "oc:capacitor|minecraft:redstone_block"));

        r.add(
            shaped(
                "ocriscv:data_eraser",
                "ocriscv:data_eraser",
                1,
                rows("IRI", "TBT", "CKC"),
                "I",
                "ore:ingotIron",
                "R",
                "minecraft:redstone_block",
                "T",
                "minecraft:iron_bars",
                "B",
                "oc:printedCircuitBoard|ore:ingotIron",
                "C",
                "oc:chip1|ore:dustRedstone",
                "K",
                "oc:capacitor|minecraft:redstone_block"));

        // 3. Display, GPU & Bridge (3 shaped recipes)
        r.add(
            shaped(
                "ocriscv:screen_t4",
                "ocriscv:screen_t4",
                1,
                rows("GCG", "PSP", "GBG"),
                "G",
                "ore:ingotGold",
                "C",
                "oc:chip3|ore:gemDiamond",
                "P",
                "ore:paneGlass",
                "S",
                "oc:screen3|ore:paneGlass",
                "B",
                "oc:printedCircuitBoard|ore:dustGlowstone"));

        r.add(
            shaped(
                "ocriscv:graphics_accelerator",
                "ocriscv:card_gfx_accel",
                1,
                rows("GCG", "RDR", "GBG"),
                "G",
                "ore:ingotGold",
                "C",
                "oc:chip3|ore:gemDiamond",
                "R",
                "ore:dustRedstone",
                "D",
                "oc:graphicsCard3|ore:gemDiamond",
                "B",
                "oc:card|ore:ingotIron"));

        r.add(
            shaped(
                "ocriscv:oc_bridge_card",
                "ocriscv:card_oc_bridge",
                1,
                rows("GEG", "ICI", "RBR"),
                "G",
                "ore:ingotGold",
                "E",
                "minecraft:ender_pearl",
                "I",
                "ore:ingotIron",
                "C",
                "oc:chip2|ore:ingotGold",
                "R",
                "oc:redstoneCard1|minecraft:redstone_block",
                "B",
                "oc:card|ore:ingotIron"));

        // 4. High-Capacity HDDs (9 shaped recipes, smooth OC-aligned progression)
        r.add(
            shaped(
                "ocriscv:hdd_128m",
                "ocriscv:large_hdd:0",
                1,
                rows("IRI", "IHI", "ICI"),
                "I",
                "ore:ingotIron",
                "R",
                "ore:dustRedstone",
                "H",
                "oc:hdd1|minecraft:iron_block",
                "C",
                "oc:chip1|ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:hdd_256m",
                "ocriscv:large_hdd:1",
                1,
                rows("ICI", "HPH", "IRI"),
                "I",
                "ore:ingotIron",
                "C",
                "oc:chip1|ore:dustRedstone",
                "H",
                "ocriscv:large_hdd:0",
                "P",
                "oc:printedCircuitBoard|ore:ingotIron",
                "R",
                "ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:hdd_512m",
                "ocriscv:large_hdd:2",
                1,
                rows("GCG", "HPH", "GRG"),
                "G",
                "ore:ingotGold",
                "C",
                "oc:chip2|ore:ingotGold",
                "H",
                "ocriscv:large_hdd:1",
                "P",
                "oc:printedCircuitBoard|ore:ingotGold",
                "R",
                "ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:hdd_1g",
                "ocriscv:large_hdd:3",
                1,
                rows("GCG", "HPH", "GDG"),
                "G",
                "ore:ingotGold",
                "C",
                "oc:chip2|ore:ingotGold",
                "H",
                "ocriscv:large_hdd:2",
                "P",
                "oc:hdd2|oc:printedCircuitBoard|ore:ingotGold",
                "D",
                "ore:gemDiamond"));

        r.add(
            shaped(
                "ocriscv:hdd_4g",
                "ocriscv:large_hdd:4",
                1,
                rows("DCD", "HPH", "DRD"),
                "D",
                "ore:gemDiamond",
                "C",
                "oc:chip3|ore:gemDiamond",
                "H",
                "ocriscv:large_hdd:3",
                "P",
                "oc:printedCircuitBoard|ore:gemDiamond",
                "R",
                "ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:hdd_8g",
                "ocriscv:large_hdd:5",
                1,
                rows("DCD", "HPH", "DED"),
                "D",
                "ore:gemDiamond",
                "C",
                "oc:chip3|ore:gemDiamond",
                "H",
                "ocriscv:large_hdd:4",
                "P",
                "oc:hdd3|oc:printedCircuitBoard|ore:gemDiamond",
                "E",
                "ore:gemEmerald"));

        r.add(
            shaped(
                "ocriscv:hdd_16g",
                "ocriscv:large_hdd:6",
                1,
                rows("ECE", "HPH", "EDE"),
                "E",
                "ore:gemEmerald",
                "C",
                "oc:chip3|ore:gemDiamond",
                "H",
                "ocriscv:large_hdd:5",
                "P",
                "oc:printedCircuitBoard|ore:gemEmerald",
                "D",
                "ore:gemDiamond"));

        r.add(
            shaped(
                "ocriscv:hdd_32g",
                "ocriscv:large_hdd:7",
                1,
                rows("ECE", "HPH", "EKE"),
                "E",
                "ore:gemEmerald",
                "C",
                "oc:chip3|ore:gemDiamond",
                "H",
                "ocriscv:large_hdd:6",
                "P",
                "oc:hdd3|oc:printedCircuitBoard|ore:gemEmerald",
                "K",
                "oc:capacitor|minecraft:redstone_block"));

        r.add(
            shaped(
                "ocriscv:hdd_64g",
                "ocriscv:large_hdd:8",
                1,
                rows("ECE", "HPH", "EBE"),
                "E",
                "ore:gemEmerald",
                "C",
                "oc:chip3|ore:gemDiamond",
                "H",
                "ocriscv:large_hdd:7",
                "P",
                "oc:printedCircuitBoard|ore:gemEmerald",
                "B",
                "minecraft:diamond_block"));

        // 5. High-Capacity Memory Sticks (6 shaped recipes, smooth OC-aligned progression)
        r.add(
            shaped(
                "ocriscv:ram_16m",
                "ocriscv:large_memory:0",
                1,
                rows("ICI", "RMR", "IBI"),
                "I",
                "ore:ingotIron",
                "C",
                "oc:chip1|ore:dustRedstone",
                "R",
                "ore:dustRedstone",
                "M",
                "oc:ram1|ore:ingotIron",
                "B",
                "oc:printedCircuitBoard|ore:ingotIron"));

        r.add(
            shaped(
                "ocriscv:ram_32m",
                "ocriscv:large_memory:1",
                1,
                rows("GCG", "MBM", "IRI"),
                "G",
                "ore:ingotGold",
                "C",
                "oc:chip1|ore:dustRedstone",
                "M",
                "ocriscv:large_memory:0",
                "B",
                "oc:printedCircuitBoard|ore:ingotIron",
                "I",
                "ore:ingotIron",
                "R",
                "ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:ram_64m",
                "ocriscv:large_memory:2",
                1,
                rows("GCG", "MBM", "GRG"),
                "G",
                "ore:ingotGold",
                "C",
                "oc:chip2|ore:ingotGold",
                "M",
                "ocriscv:large_memory:1",
                "B",
                "oc:ram2|oc:printedCircuitBoard|ore:ingotGold",
                "R",
                "ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:ram_128m",
                "ocriscv:large_memory:3",
                1,
                rows("DCD", "MBM", "GRG"),
                "D",
                "ore:gemDiamond",
                "C",
                "oc:chip2|ore:ingotGold",
                "M",
                "ocriscv:large_memory:2",
                "B",
                "oc:printedCircuitBoard|ore:ingotGold",
                "G",
                "ore:ingotGold",
                "R",
                "ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:ram_256m",
                "ocriscv:large_memory:4",
                1,
                rows("DCD", "MBM", "DRD"),
                "D",
                "ore:gemDiamond",
                "C",
                "oc:chip3|ore:gemDiamond",
                "M",
                "ocriscv:large_memory:3",
                "B",
                "oc:ram3|oc:printedCircuitBoard|ore:gemDiamond",
                "R",
                "ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:ram_512m",
                "ocriscv:large_memory:5",
                1,
                rows("ECE", "MBM", "DRD"),
                "E",
                "ore:gemEmerald",
                "C",
                "oc:chip3|ore:gemDiamond",
                "M",
                "ocriscv:large_memory:4",
                "B",
                "oc:printedCircuitBoard|ore:gemDiamond",
                "D",
                "ore:gemDiamond",
                "R",
                "ore:dustRedstone"));

        // 6. Networking (3 shaped recipes — fairer yields)
        r.add(
            shaped(
                "ocriscv:network_cable",
                "ocriscv:network_cable",
                16,
                rows("ICI", "GRG", "ICI"),
                "I",
                "ore:ingotIron",
                "C",
                "oc:cable|minecraft:iron_bars",
                "G",
                "ore:nuggetGold",
                "R",
                "ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:network_jack",
                "ocriscv:network_jack",
                8,
                rows("IGI", "CTC", "III"),
                "I",
                "ore:ingotIron",
                "G",
                "ore:nuggetGold",
                "C",
                "oc:cable|minecraft:iron_bars",
                "T",
                "oc:transistor|ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:wire_cutter",
                "ocriscv:wire_cutter",
                1,
                rows(" I ", "ISI", " R "),
                "I",
                "ore:ingotIron",
                "S",
                "minecraft:shears",
                "R",
                "ore:dustRedstone"));

        // 7. Audio Subsystem (7 recipes)
        r.add(
            shaped(
                "ocriscv:sound_card",
                "ocriscv:card_sound",
                1,
                rows("GNG", "TCT", "GBG"),
                "G",
                "ore:nuggetGold",
                "N",
                "minecraft:noteblock",
                "T",
                "oc:transistor|ore:dustRedstone",
                "C",
                "oc:chip2|ore:ingotGold",
                "B",
                "oc:card|ore:ingotIron"));

        r.add(
            shaped(
                "ocriscv:speaker",
                "ocriscv:speaker",
                1,
                rows("III", "BNB", "ICI"),
                "I",
                "ore:ingotIron",
                "B",
                "minecraft:iron_bars",
                "N",
                "minecraft:noteblock",
                "C",
                "oc:chip1|ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:microphone",
                "ocriscv:microphone",
                1,
                rows("IBI", "TRT", "ICI"),
                "I",
                "ore:ingotIron",
                "B",
                "minecraft:iron_bars",
                "T",
                "oc:transistor|ore:dustRedstone",
                "R",
                "ore:dustRedstone",
                "C",
                "oc:chip1|ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:headphones",
                "ocriscv:headphones",
                1,
                rows("III", "W W", "C C"),
                "I",
                "ore:ingotIron",
                "W",
                "minecraft:wool:*",
                "C",
                "oc:chip1|ore:dustRedstone"));

        r.add(
            shaped(
                "ocriscv:headset",
                "ocriscv:headset",
                1,
                rows("III", "W W", "CMC"),
                "I",
                "ore:ingotIron",
                "W",
                "minecraft:wool:*",
                "C",
                "oc:chip1|ore:dustRedstone",
                "M",
                "ocriscv:microphone"));

        r.add(
            shapeless(
                "ocriscv:headset_upgrade",
                "ocriscv:headset",
                1,
                "ocriscv:headphones",
                "ocriscv:microphone"));

        r.add(
            shaped(
                "ocriscv:portable_speaker",
                "ocriscv:portable_speaker",
                1,
                rows("IWI", "TST", "ICI"),
                "I",
                "ore:ingotIron",
                "W",
                "oc:wlanCard1|minecraft:redstone_torch",
                "T",
                "oc:transistor|ore:dustRedstone",
                "S",
                "ocriscv:speaker",
                "C",
                "oc:chip1|ore:dustRedstone"));

        // 8. Smart Terminal & Smart Terminal Server (2 shaped recipes)
        r.add(
            shaped(
                "ocriscv:smart_terminal_server",
                "ocriscv:smart_terminal_server",
                1,
                rows("IWI", "CSC", "ITI"),
                "I",
                "ore:ingotIron",
                "W",
                "oc:wlanCard2|oc:wlanCard1|minecraft:ender_pearl",
                "C",
                "oc:chip3|ore:gemDiamond",
                "S",
                "ocriscv:screen_t4",
                "T",
                "oc:terminalServer|oc:keyboard|minecraft:stone_button"));

        r.add(
            shaped(
                "ocriscv:smart_terminal",
                "ocriscv:smart_terminal",
                1,
                rows("GWG", "CTC", "PBP"),
                "G",
                "ore:ingotGold",
                "W",
                "oc:wlanCard2|oc:wlanCard1|minecraft:ender_pearl",
                "C",
                "oc:chip2|ore:ingotGold",
                "T",
                "oc:terminal|ocriscv:screen_t4",
                "P",
                "ore:paneGlass",
                "B",
                "oc:printedCircuitBoard|ore:ingotGold"));

        return file;
    }

    private static List<String> rows(String... rows) {
        return new ArrayList<String>(Arrays.asList(rows));
    }

    private static RecipeEntry shaped(String id, String output, int count, List<String> pattern, String... keyPairs) {
        RecipeEntry entry = new RecipeEntry();
        entry.id = id;
        entry.enabled = true;
        entry.type = TYPE_SHAPED;
        entry.output = output;
        entry.count = count;
        entry.pattern = pattern;
        Map<String, String> key = new LinkedHashMap<String, String>();
        for (int i = 0; i + 1 < keyPairs.length; i += 2) {
            key.put(keyPairs[i], keyPairs[i + 1]);
        }
        entry.key = key;
        return entry;
    }

    private static RecipeEntry shapeless(String id, String output, int count, String... ingredients) {
        RecipeEntry entry = new RecipeEntry();
        entry.id = id;
        entry.enabled = true;
        entry.type = TYPE_SHAPELESS;
        entry.output = output;
        entry.count = count;
        entry.ingredients = new ArrayList<String>(Arrays.asList(ingredients));
        return entry;
    }

    /**
     * Default live resolver supporting {@code ore:*}, {@code oc:*}, special {@code ocriscv:*}
     * stacks, direct {@code ocriscv:*} mod items/blocks, and Forge {@link GameRegistry} lookups.
     */
    public static final class DefaultItemResolver implements ItemResolver {

        public static final DefaultItemResolver INSTANCE = new DefaultItemResolver();

        private DefaultItemResolver() {}

        @Override
        public Object resolveIngredient(String token) {
            if (token == null || token.isEmpty()) {
                return null;
            }
            if (token.startsWith("ore:")) {
                String oreName = token.substring(4)
                    .trim();
                return oreName.isEmpty() ? null : oreName;
            }
            return resolveStack(token, 1, true);
        }

        @Override
        public ItemStack resolveOutput(String token, int count) {
            if (token == null || token.isEmpty() || token.startsWith("ore:")) {
                return null;
            }
            return resolveStack(token, count, false);
        }

        private static ItemStack resolveStack(String token, int count, boolean allowWildcard) {
            if (token.startsWith("oc:")) {
                String ocName = token.substring(3)
                    .trim();
                if (ocName.isEmpty()) {
                    return null;
                }
                try {
                    ItemInfo info = Items.get(ocName);
                    if (info != null) {
                        ItemStack stack = info.createItemStack(count);
                        if (stack != null) {
                            return stack;
                        }
                    }
                } catch (Throwable ignored) {
                    return null;
                }
                return null;
            }

            String lower = token.toLowerCase(Locale.ROOT);
            ItemStack special = SPECIAL_STACKS.get(lower);
            if (special != null) {
                ItemStack copy = special.copy();
                copy.stackSize = count;
                return copy;
            }

            String[] parts = token.split(":");
            if (parts.length < 2 || parts.length > 3) {
                return null;
            }
            String modid = parts[0].trim();
            String name = parts[1].trim();
            if (modid.isEmpty() || name.isEmpty()) {
                return null;
            }
            int meta = 0;
            if (parts.length == 3) {
                String metaStr = parts[2].trim();
                if ("*".equals(metaStr)) {
                    if (!allowWildcard) {
                        return null;
                    }
                    meta = OreDictionary.WILDCARD_VALUE;
                } else {
                    try {
                        meta = Integer.parseInt(metaStr);
                    } catch (NumberFormatException e) {
                        return null;
                    }
                    if (meta < 0 || meta > 32767) {
                        return null;
                    }
                }
            }

            if (OcRiscVMod.MODID.equals(modid)) {
                ItemStack direct = lookupDirectModStack(name, count, meta);
                if (direct != null) {
                    return direct;
                }
            }

            try {
                Item item = GameRegistry.findItem(modid, name);
                if (item != null) {
                    return new ItemStack(item, count, meta);
                }
                Block block = GameRegistry.findBlock(modid, name);
                if (block != null) {
                    return new ItemStack(block, count, meta);
                }
            } catch (Throwable ignored) {
                return null;
            }
            return null;
        }
    }

    private static ItemStack lookupDirectModStack(String name, int count, int meta) {
        Item item = findDirectModItem(name);
        if (item != null) {
            return new ItemStack(item, count, meta);
        }
        Block block = findDirectModBlock(name);
        if (block != null) {
            return new ItemStack(block, count, meta);
        }
        return null;
    }

    private static Item findDirectModItem(String name) {
        if ("optical_disc".equals(name)) {
            return OcRiscVMod.itemOpticalDisc;
        }
        if ("large_hdd".equals(name)) {
            return OcRiscVMod.itemLargeHdd;
        }
        if ("large_memory".equals(name)) {
            return OcRiscVMod.itemLargeMemory;
        }
        if ("card_gfx_accel".equals(name)) {
            return OcRiscVMod.itemGraphicsAccelerator;
        }
        if ("card_oc_bridge".equals(name)) {
            return OcRiscVMod.itemOcBridgeCard;
        }
        if ("network_cable".equals(name)) {
            return OcRiscVMod.itemNetworkCable;
        }
        if ("network_jack".equals(name)) {
            return OcRiscVMod.itemNetworkJack;
        }
        if ("wire_cutter".equals(name)) {
            return OcRiscVMod.itemWireCutter;
        }
        if ("card_sound".equals(name)) {
            return OcRiscVMod.itemSoundCard;
        }
        if ("headphones".equals(name)) {
            return OcRiscVMod.itemHeadphones;
        }
        if ("headset".equals(name)) {
            return OcRiscVMod.itemHeadset;
        }
        if ("portable_speaker".equals(name)) {
            return OcRiscVMod.itemPortableSpeaker;
        }
        if ("smart_terminal".equals(name)) {
            return OcRiscVMod.itemSmartTerminal;
        }
        if ("smart_terminal_server".equals(name)) {
            return OcRiscVMod.itemSmartTerminalServer;
        }
        return null;
    }

    private static Block findDirectModBlock(String name) {
        if ("optical_drive".equals(name)) {
            return OcRiscVMod.blockOpticalDrive;
        }
        if ("optical_burner".equals(name)) {
            return OcRiscVMod.blockOpticalBurner;
        }
        if ("disc_maker".equals(name)) {
            return OcRiscVMod.blockOpticalDiscMaker;
        }
        if ("data_downloader".equals(name)) {
            return OcRiscVMod.blockDataDownloader;
        }
        if ("data_eraser".equals(name)) {
            return OcRiscVMod.blockDataEraser;
        }
        if ("screen_t4".equals(name)) {
            return OcRiscVMod.blockScreenT4;
        }
        if ("network_conduit".equals(name)) {
            return OcRiscVMod.blockNetworkConduit;
        }
        if ("speaker".equals(name)) {
            return OcRiscVMod.blockSpeaker;
        }
        if ("microphone".equals(name)) {
            return OcRiscVMod.blockMicrophone;
        }
        return null;
    }

    /**
     * Live Forge {@link GameRegistry} sink registering {@link ShapedOreRecipe} and
     * {@link ShapelessOreRecipe}.
     */
    public static final class ForgeRecipeSink implements RecipeSink {

        public static final ForgeRecipeSink INSTANCE = new ForgeRecipeSink();

        private ForgeRecipeSink() {}

        @Override
        public void addShaped(String id, ItemStack output, Object... params) {
            GameRegistry.addRecipe(new ShapedOreRecipe(output, params));
        }

        @Override
        public void addShapeless(String id, ItemStack output, Object... ingredients) {
            GameRegistry.addRecipe(new ShapelessOreRecipe(output, ingredients));
        }
    }

    /** Returns an unmodifiable view of currently registered special stack IDs (for diagnostics/tests). */
    public static Set<String> getRegisteredSpecialStackIds() {
        return Collections.unmodifiableSet(SPECIAL_STACKS.keySet());
    }
}
