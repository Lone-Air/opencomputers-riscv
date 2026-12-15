package codechicken.nei;

import net.minecraft.item.ItemStack;
import net.minecraftforge.oredict.OreDictionary;

/** Compile-only stub for NotEnoughItems {@code NEIServerUtils} (excluded from output JARs). */
public final class NEIServerUtils {

    private NEIServerUtils() {}

    public static boolean areStacksSameTypeCrafting(ItemStack stack1, ItemStack stack2) {
        if (stack1 == null || stack2 == null) {
            return false;
        }
        return stack1.getItem() == stack2.getItem()
            && (stack1.getItemDamage() == stack2.getItemDamage()
                || stack1.getItemDamage() == OreDictionary.WILDCARD_VALUE
                || stack2.getItemDamage() == OreDictionary.WILDCARD_VALUE);
    }
}
