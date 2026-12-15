package codechicken.nei;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import net.minecraft.item.ItemStack;

/** Compile-only stub for NotEnoughItems {@code PositionedStack} (excluded from output JARs). */
public class PositionedStack {

    public int relx;
    public int rely;
    public ItemStack[] items;
    public ItemStack item;
    public boolean permutated;

    public PositionedStack(Object object, int x, int y, boolean genPerms) {
        this.relx = x;
        this.rely = y;
        setPermutationToRender(object);
        this.permutated = genPerms;
    }

    public PositionedStack(Object object, int x, int y) {
        this(object, x, y, true);
    }

    @SuppressWarnings("unchecked")
    private void setPermutationToRender(Object object) {
        if (object instanceof ItemStack) {
            ItemStack st = ((ItemStack) object).copy();
            this.items = new ItemStack[] { st };
            this.item = st;
        } else if (object instanceof ItemStack[]) {
            ItemStack[] arr = (ItemStack[]) object;
            this.items = arr;
            this.item = (arr.length > 0) ? arr[0] : null;
        } else if (object instanceof Collection) {
            List<ItemStack> list = new ArrayList<ItemStack>();
            for (Object elem : (Collection<?>) object) {
                if (elem instanceof ItemStack) {
                    list.add(((ItemStack) elem).copy());
                }
            }
            this.items = list.toArray(new ItemStack[list.size()]);
            this.item = (this.items.length > 0) ? this.items[0] : null;
        } else {
            this.items = new ItemStack[0];
            this.item = null;
        }
    }

    public void setPermutationToRender(int index) {
        if (items != null && items.length > 0) {
            item = items[Math.abs(index) % items.length];
        }
    }

    public boolean contains(ItemStack ingredient) {
        if (ingredient == null || items == null) {
            return false;
        }
        for (int i = 0; i < items.length; i++) {
            if (NEIServerUtils.areStacksSameTypeCrafting(items[i], ingredient)) {
                return true;
            }
        }
        return false;
    }
}
