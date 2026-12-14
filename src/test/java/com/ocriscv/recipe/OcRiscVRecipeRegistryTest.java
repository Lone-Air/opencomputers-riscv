package com.ocriscv.recipe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraftforge.oredict.OreDictionary;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;

/**
 * Comprehensive unit test suite for {@link OcRiscVRecipeRegistry}:
 * <ul>
 * <li>Validates all 40 default recipes (unique IDs, valid patterns/keys/ingredients/outputs,
 * portable_speaker inclusion, and exact JSON serialization roundtrip).</li>
 * <li>Tests auto-generation of {@code config/ocriscv/recipes.json}, user overrides/edits,
 * {@code "enabled": false}, {@code enableCustomRecipes=false} bypass, {@code |} fallback chains,
 * {@code ore:}/{@code oc:}/{@code modid:item:meta}/{@code *} wildcard syntax, invalid single-recipe
 * skipping, and corrupt-JSON fallback to built-in defaults.</li>
 * <li>Verifies dedicated-server zero client/LWJGL/javax.sound/paulscode bytecode safety.</li>
 * </ul>
 */
public class OcRiscVRecipeRegistryTest {

    private static final int EXPECTED_DEFAULT_RECIPE_COUNT = 40;

    private File tempDir;
    private boolean savedEnableCustomRecipes;
    private File savedRecipesFile;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("ocriscv_recipes_test")
            .toFile();
        savedEnableCustomRecipes = OcRiscVConfig.enableCustomRecipes;
        savedRecipesFile = OcRiscVRecipeRegistry.getRecipesFile();
        OcRiscVConfig.enableCustomRecipes = true;
        OcRiscVRecipeRegistry.clearSpecialStacksForTest();
    }

    @After
    public void tearDown() {
        OcRiscVConfig.enableCustomRecipes = savedEnableCustomRecipes;
        OcRiscVRecipeRegistry.clearSpecialStacksForTest();
        OcRiscVRecipeRegistry.init(savedRecipesFile != null ? savedRecipesFile.getParentFile() : null);
        deleteDir(tempDir);
    }

    @Test
    public void testAll40DefaultRecipesValidUniqueAndJsonRoundtrip() {
        OcRiscVRecipeRegistry.RecipeFile defaults = OcRiscVRecipeRegistry.buildDefaultRecipeFile();
        assertNotNull(defaults);
        assertEquals(OcRiscVRecipeRegistry.SCHEMA_VERSION, defaults.schemaVersion);
        assertNotNull(defaults._comment);
        assertFalse(defaults._comment.isEmpty());
        assertEquals(
            "Expected exactly 40 default recipes (39 baseline + portable_speaker)",
            EXPECTED_DEFAULT_RECIPE_COUNT,
            defaults.recipes.size());

        Set<String> seenIds = new HashSet<String>();
        boolean foundPortableSpeaker = false;
        for (OcRiscVRecipeRegistry.RecipeEntry entry : defaults.recipes) {
            assertNotNull(entry);
            assertNotNull(entry.id);
            assertFalse("Recipe ID must not be blank", entry.id.trim().isEmpty());
            assertTrue("Duplicate default recipe ID: " + entry.id, seenIds.add(entry.id));
            assertTrue("Default recipe must be enabled: " + entry.id, entry.enabled);
            assertNotNull("Output missing on " + entry.id, entry.output);
            assertTrue("Count must be 1..64 on " + entry.id, entry.count >= 1 && entry.count <= 64);
            if ("ocriscv:portable_speaker".equals(entry.id)) {
                foundPortableSpeaker = true;
                assertEquals(OcRiscVRecipeRegistry.TYPE_SHAPED, entry.type);
                assertEquals("ocriscv:portable_speaker", entry.output);
                assertEquals(Arrays.asList("IWI", "TST", "ICI"), entry.pattern);
                assertEquals("ocriscv:speaker", entry.key.get("S"));
            }
        }
        assertTrue("Default recipes MUST include ocriscv:portable_speaker", foundPortableSpeaker);

        // Register all 40 default recipes through mock resolver & recording sink
        MockItemResolver resolver = new MockItemResolver();
        RecordingRecipeSink sink = new RecordingRecipeSink();
        OcRiscVRecipeRegistry.RegistrationResult res = OcRiscVRecipeRegistry
            .registerEntries(defaults.recipes, resolver, sink);
        assertEquals(EXPECTED_DEFAULT_RECIPE_COUNT, res.registered);
        assertEquals(0, res.disabled);
        assertEquals(0, res.skipped);
        assertEquals(EXPECTED_DEFAULT_RECIPE_COUNT, sink.recorded.size());

        // Exact JSON serialization & deserialization roundtrip
        String json = OcRiscVRecipeRegistry.toJson(defaults);
        OcRiscVRecipeRegistry.RecipeFile roundtripped = OcRiscVRecipeRegistry.parseRecipeFile(new StringReader(json));
        assertNotNull(roundtripped);
        assertEquals(defaults.schemaVersion, roundtripped.schemaVersion);
        assertEquals(defaults.recipes.size(), roundtripped.recipes.size());
        for (int i = 0; i < defaults.recipes.size(); i++) {
            OcRiscVRecipeRegistry.RecipeEntry a = defaults.recipes.get(i);
            OcRiscVRecipeRegistry.RecipeEntry b = roundtripped.recipes.get(i);
            assertEquals(a.id, b.id);
            assertEquals(a.enabled, b.enabled);
            assertEquals(a.type, b.type);
            assertEquals(a.output, b.output);
            assertEquals(a.count, b.count);
            assertEquals(a.pattern, b.pattern);
            assertEquals(a.key, b.key);
            assertEquals(a.ingredients, b.ingredients);
        }
    }

    @Test
    public void testAutoGenerationUserOverrideDisabledFlagAndConfigBypass() throws Exception {
        OcRiscVRecipeRegistry.init(tempDir);
        File generated = OcRiscVRecipeRegistry.getRecipesFile();
        assertNotNull(generated);
        assertFalse("recipes.json should not exist before registerAllRecipes()", generated.exists());

        // 1. First launch auto-generates config/ocriscv/recipes.json with all 40 defaults
        MockItemResolver resolver = new MockItemResolver();
        RecordingRecipeSink sink = new RecordingRecipeSink();
        OcRiscVRecipeRegistry.RegistrationResult first = OcRiscVRecipeRegistry.registerAllRecipes(resolver, sink);
        assertTrue("recipes.json must be auto-generated on first launch", generated.exists());
        assertEquals(EXPECTED_DEFAULT_RECIPE_COUNT, first.registered);
        assertEquals(0, first.disabled);
        assertEquals(0, first.skipped);

        // 2. User edits recipes.json: disables one recipe, edits another output count, adds a custom recipe
        OcRiscVRecipeRegistry.RecipeFile edited = OcRiscVRecipeRegistry
            .parseRecipeFile(new StringReader(readText(generated)));
        for (OcRiscVRecipeRegistry.RecipeEntry e : edited.recipes) {
            if ("ocriscv:wire_cutter".equals(e.id)) {
                e.enabled = false;
            } else if ("ocriscv:network_cable".equals(e.id)) {
                e.count = 32;
            }
        }
        OcRiscVRecipeRegistry.RecipeEntry custom = new OcRiscVRecipeRegistry.RecipeEntry();
        custom.id = "custom:extra_speaker";
        custom.enabled = true;
        custom.type = OcRiscVRecipeRegistry.TYPE_SHAPELESS;
        custom.output = "ocriscv:portable_speaker";
        custom.count = 2;
        custom.ingredients = Arrays.asList("ocriscv:speaker", "ore:dustRedstone");
        edited.recipes.add(custom);
        OcRiscVRecipeRegistry.writeRecipeFile(generated, edited);

        RecordingRecipeSink editedSink = new RecordingRecipeSink();
        OcRiscVRecipeRegistry.RegistrationResult second = OcRiscVRecipeRegistry
            .registerAllRecipes(resolver, editedSink);
        assertEquals(EXPECTED_DEFAULT_RECIPE_COUNT, second.registered); // 40 - 1 disabled + 1 custom = 40
        assertEquals(1, second.disabled);
        assertEquals(0, second.skipped);
        assertNull("Disabled recipe must not be registered", editedSink.findById("ocriscv:wire_cutter"));
        RecordedRecipe cableRec = editedSink.findById("ocriscv:network_cable");
        assertNotNull(cableRec);
        assertEquals(32, cableRec.output.stackSize);
        RecordedRecipe customRec = editedSink.findById("custom:extra_speaker");
        assertNotNull(customRec);
        assertEquals(2, customRec.output.stackSize);
        assertFalse(customRec.shaped);

        // 3. enableCustomRecipes=false ignores user file and registers built-in 40 defaults directly
        OcRiscVConfig.enableCustomRecipes = false;
        RecordingRecipeSink defaultSink = new RecordingRecipeSink();
        OcRiscVRecipeRegistry.RegistrationResult third = OcRiscVRecipeRegistry
            .registerAllRecipes(resolver, defaultSink);
        assertEquals(EXPECTED_DEFAULT_RECIPE_COUNT, third.registered);
        assertEquals(0, third.disabled);
        assertNotNull(defaultSink.findById("ocriscv:wire_cutter"));
        assertNull(defaultSink.findById("custom:extra_speaker"));
        assertEquals(16, defaultSink.findById("ocriscv:network_cable").output.stackSize);
    }

    @Test
    public void testFallbackChainsWildcardSpecialStacksAndDefaultResolverSyntax() {
        // 1. '|' fallback chains pick first resolvable candidate
        final Item dummyItem = new Item();
        OcRiscVRecipeRegistry.ItemResolver selectiveResolver = new OcRiscVRecipeRegistry.ItemResolver() {

            @Override
            public Object resolveIngredient(String token) {
                if ("ore:ingotGold".equals(token)) {
                    return "ingotGold";
                }
                if ("minecraft:gold_ingot".equals(token)) {
                    return new ItemStack(dummyItem, 1, 7);
                }
                return null;
            }

            @Override
            public ItemStack resolveOutput(String token, int count) {
                if ("ocriscv:portable_speaker".equals(token)) {
                    return new ItemStack(dummyItem, count, 3);
                }
                return null;
            }
        };

        assertEquals(
            "ingotGold",
            OcRiscVRecipeRegistry
                .resolveFallbackIngredient("oc:missingChip | ore:ingotGold | minecraft:gold_ingot", selectiveResolver));
        Object fallbackStack = OcRiscVRecipeRegistry
            .resolveFallbackIngredient("oc:missing1|oc:missing2|minecraft:gold_ingot", selectiveResolver);
        assertTrue(fallbackStack instanceof ItemStack);
        assertEquals(7, ((ItemStack) fallbackStack).getItemDamage());
        assertNull(OcRiscVRecipeRegistry.resolveFallbackIngredient("oc:nope|missing:item", selectiveResolver));

        ItemStack outFallback = OcRiscVRecipeRegistry
            .resolveFallbackOutput("missing:out | ocriscv:portable_speaker", 4, selectiveResolver);
        assertNotNull(outFallback);
        assertEquals(4, outFallback.stackSize);
        assertEquals(3, outFallback.getItemDamage());

        // 2. DefaultItemResolver syntax: ore:, special stacks, meta, * wildcard rejection on outputs
        OcRiscVRecipeRegistry.DefaultItemResolver def = OcRiscVRecipeRegistry.DefaultItemResolver.INSTANCE;
        assertEquals("ingotIron", def.resolveIngredient("ore:ingotIron"));
        assertNull("ore: must be rejected for outputs", def.resolveOutput("ore:ingotIron", 1));
        assertNull("Blank ore: must be rejected", def.resolveIngredient("ore:   "));
        assertNull("Invalid meta must be rejected", def.resolveIngredient("minecraft:wool:abc"));
        assertNull("Negative meta must be rejected", def.resolveIngredient("minecraft:wool:-1"));
        assertNull("Overflow meta must be rejected", def.resolveIngredient("minecraft:wool:40000"));
        assertNull("Wildcard * must be rejected on outputs", def.resolveOutput("minecraft:wool:*", 1));

        ItemStack specialBios = new ItemStack(dummyItem, 1, 42);
        OcRiscVRecipeRegistry.registerSpecialStack(OcRiscVRecipeRegistry.SPECIAL_EEPROM_BIOS, specialBios);
        assertTrue(
            OcRiscVRecipeRegistry.getRegisteredSpecialStackIds()
                .contains(OcRiscVRecipeRegistry.SPECIAL_EEPROM_BIOS));
        ItemStack resolvedOut = def.resolveOutput(OcRiscVRecipeRegistry.SPECIAL_EEPROM_BIOS, 3);
        assertNotNull(resolvedOut);
        assertEquals(3, resolvedOut.stackSize);
        assertEquals(42, resolvedOut.getItemDamage());
        Object resolvedIng = def.resolveIngredient(OcRiscVRecipeRegistry.SPECIAL_EEPROM_BIOS);
        assertTrue(resolvedIng instanceof ItemStack);
        assertEquals(1, ((ItemStack) resolvedIng).stackSize);

        // Verify wildcard ingredient sets OreDictionary.WILDCARD_VALUE when item resolves
        MockItemResolver wildcardChecker = new MockItemResolver();
        Object wildObj = wildcardChecker.resolveIngredient("minecraft:wool:*");
        assertTrue(wildObj instanceof ItemStack);
        assertEquals(OreDictionary.WILDCARD_VALUE, ((ItemStack) wildObj).getItemDamage());
        assertNull("Wildcard output must fail", wildcardChecker.resolveOutput("minecraft:wool:*", 1));
    }

    @Test
    public void testInvalidSingleRecipeSkipAndCorruptJsonFallback() throws Exception {
        MockItemResolver resolver = new MockItemResolver();

        // 1. Single invalid entries skipped cleanly while valid sibling still registers
        String mixedJson = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"recipes\": [\n"
            + "    null,\n"
            + "    {\"id\": \"bad_no_output\", \"enabled\": true, \"type\": \"shapeless\", \"ingredients\": [\"ore:ingotIron\"]},\n"
            + "    {\"id\": \"bad_type\", \"enabled\": true, \"type\": \"smelting\", \"output\": \"ocriscv:speaker\", \"ingredients\": [\"ore:ingotIron\"]},\n"
            + "    {\"id\": \"bad_jagged\", \"enabled\": true, \"type\": \"shaped\", \"output\": \"ocriscv:speaker\", \"pattern\": [\"II\", \"I\"], \"key\": {\"I\": \"ore:ingotIron\"}},\n"
            + "    {\"id\": \"bad_missing_key\", \"enabled\": true, \"type\": \"shaped\", \"output\": \"ocriscv:speaker\", \"pattern\": [\"IX\"], \"key\": {\"I\": \"ore:ingotIron\"}},\n"
            + "    {\"id\": \"bad_unresolvable\", \"enabled\": true, \"type\": \"shapeless\", \"output\": \"ocriscv:speaker\", \"ingredients\": [\"nonexistent:thing\"]},\n"
            + "    {\"id\": \"bad_empty_ing\", \"enabled\": true, \"type\": \"shapeless\", \"output\": \"ocriscv:speaker\", \"ingredients\": []},\n"
            + "    {\"id\": \"disabled_ok\", \"enabled\": false, \"type\": \"shapeless\", \"output\": \"ocriscv:speaker\", \"ingredients\": [\"ore:ingotIron\"]},\n"
            + "    {\"id\": \"valid_one\", \"enabled\": true, \"type\": \"shapeless\", \"output\": \"ocriscv:portable_speaker\", \"count\": 1, \"ingredients\": [\"ocriscv:speaker\", \"ore:ingotIron\"]}\n"
            + "  ]\n"
            + "}\n";
        RecordingRecipeSink mixedSink = new RecordingRecipeSink();
        OcRiscVRecipeRegistry.RegistrationResult mixedRes = OcRiscVRecipeRegistry
            .parseAndValidate(new StringReader(mixedJson), resolver, mixedSink);
        assertEquals(1, mixedRes.registered);
        assertEquals(1, mixedRes.disabled);
        assertEquals(7, mixedRes.skipped);
        assertNotNull(mixedSink.findById("valid_one"));

        // 2. Corrupt JSON falls back gracefully to all 40 built-in defaults
        RecordingRecipeSink corruptSink = new RecordingRecipeSink();
        OcRiscVRecipeRegistry.RegistrationResult corruptRes = OcRiscVRecipeRegistry
            .parseAndValidate(new StringReader("{ invalid json !!!"), resolver, corruptSink);
        assertEquals(EXPECTED_DEFAULT_RECIPE_COUNT, corruptRes.registered);
        assertEquals(0, corruptRes.skipped);

        // 3. Missing 'recipes' array on disk falls back gracefully to all 40 built-in defaults
        File badFile = new File(tempDir, "missing_array.json");
        writeText(badFile, "{\"schemaVersion\": 1}\n");
        List<OcRiscVRecipeRegistry.RecipeEntry> loaded = OcRiscVRecipeRegistry.loadOrCreateRecipeEntries(badFile);
        assertEquals(EXPECTED_DEFAULT_RECIPE_COUNT, loaded.size());
    }

    @Test
    public void testRecipeRegistryDedicatedServerZeroClientBytecodeSafety() throws Exception {
        String[] classes = new String[] {
            "com/ocriscv/recipe/OcRiscVRecipeRegistry.class",
            "com/ocriscv/recipe/OcRiscVRecipeRegistry$DefaultItemResolver.class",
            "com/ocriscv/recipe/OcRiscVRecipeRegistry$ForgeRecipeSink.class",
            "com/ocriscv/recipe/OcRiscVRecipeRegistry$RecipeEntry.class",
            "com/ocriscv/recipe/OcRiscVRecipeRegistry$RecipeFile.class"
        };
        for (int i = 0; i < classes.length; i++) {
            String cpAscii = readClassBytesAsAscii(classes[i]);
            assertNotNull("Expected compiled class: " + classes[i], cpAscii);
            assertFalse(classes[i] + " MUST NOT reference org/lwjgl/", cpAscii.contains("org/lwjgl/"));
            assertFalse(classes[i] + " MUST NOT reference javax/sound/", cpAscii.contains("javax/sound/"));
            assertFalse(classes[i] + " MUST NOT reference paulscode/", cpAscii.contains("paulscode/"));
            assertFalse(classes[i] + " MUST NOT reference net/minecraft/client/",
                cpAscii.contains("net/minecraft/client/"));
        }
    }

    private static final class MockItemResolver implements OcRiscVRecipeRegistry.ItemResolver {

        private final Map<String, Item> itemsByKey = new HashMap<String, Item>();

        private Item getOrCreateItem(String key) {
            Item item = itemsByKey.get(key);
            if (item == null) {
                item = new Item();
                itemsByKey.put(key, item);
            }
            return item;
        }

        @Override
        public Object resolveIngredient(String token) {
            if (token == null || token.isEmpty() || token.startsWith("nonexistent:")) {
                return null;
            }
            if (token.startsWith("ore:")) {
                String ore = token.substring(4)
                    .trim();
                return ore.isEmpty() ? null : ore;
            }
            if (token.startsWith("oc:")) {
                String ocName = token.substring(3)
                    .trim();
                return ocName.isEmpty() ? null : new ItemStack(getOrCreateItem("oc:" + ocName), 1, 0);
            }
            return resolveColonToken(token, 1, true);
        }

        @Override
        public ItemStack resolveOutput(String token, int count) {
            if (token == null || token.isEmpty() || token.startsWith("ore:") || token.startsWith("nonexistent:")) {
                return null;
            }
            return resolveColonToken(token, count, false);
        }

        private ItemStack resolveColonToken(String token, int count, boolean allowWildcard) {
            String[] parts = token.split(":");
            if (parts.length < 2 || parts.length > 3) {
                return null;
            }
            int meta = 0;
            if (parts.length == 3) {
                if ("*".equals(parts[2])) {
                    if (!allowWildcard) {
                        return null;
                    }
                    meta = OreDictionary.WILDCARD_VALUE;
                } else {
                    try {
                        meta = Integer.parseInt(parts[2]);
                    } catch (NumberFormatException e) {
                        return null;
                    }
                }
            }
            return new ItemStack(getOrCreateItem(parts[0] + ":" + parts[1]), count, meta);
        }
    }

    private static final class RecordedRecipe {

        final String id;
        final boolean shaped;
        final ItemStack output;
        final Object[] args;

        RecordedRecipe(String id, boolean shaped, ItemStack output, Object[] args) {
            this.id = id;
            this.shaped = shaped;
            this.output = output;
            this.args = args;
        }
    }

    private static final class RecordingRecipeSink implements OcRiscVRecipeRegistry.RecipeSink {

        final List<RecordedRecipe> recorded = new ArrayList<RecordedRecipe>();
        final Map<String, RecordedRecipe> byId = new LinkedHashMap<String, RecordedRecipe>();

        @Override
        public void addShaped(String id, ItemStack output, Object... params) {
            RecordedRecipe r = new RecordedRecipe(id, true, output, params);
            recorded.add(r);
            byId.put(id, r);
        }

        @Override
        public void addShapeless(String id, ItemStack output, Object... ingredients) {
            RecordedRecipe r = new RecordedRecipe(id, false, output, ingredients);
            recorded.add(r);
            byId.put(id, r);
        }

        RecordedRecipe findById(String id) {
            return byId.get(id);
        }
    }

    private static String readClassBytesAsAscii(String resourcePath) throws Exception {
        InputStream in = OcRiscVRecipeRegistryTest.class.getClassLoader()
            .getResourceAsStream(resourcePath);
        if (in == null) {
            return null;
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                baos.write(buf, 0, n);
            }
            return new String(baos.toByteArray(), StandardCharsets.ISO_8859_1);
        } finally {
            in.close();
        }
    }

    private static void writeText(File file, String content) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String readText(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static void deleteDir(File dir) {
        if (dir == null || !dir.exists()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) {
                if (c.isDirectory()) {
                    deleteDir(c);
                } else {
                    c.delete();
                }
            }
        }
        dir.delete();
    }
}
