package baubles.api;

import net.minecraft.entity.EntityLivingBase;
import net.minecraft.item.ItemStack;

/**
 * Compile-only stub matching {@code baubles.api.IBauble} (Baubles 1.0.1.10 &amp; GTNH
 * Baubles-Expanded 2.x). Never packaged into {@code ocriscv-*.jar}; stripped at runtime by FML
 * {@code @Optional.Interface} when Baubles is absent.
 */
public interface IBauble {

    BaubleType getBaubleType(ItemStack itemstack);

    void onWornTick(ItemStack itemstack, EntityLivingBase player);

    void onEquipped(ItemStack itemstack, EntityLivingBase player);

    void onUnequipped(ItemStack itemstack, EntityLivingBase player);

    boolean canEquip(ItemStack itemstack, EntityLivingBase player);

    boolean canUnequip(ItemStack itemstack, EntityLivingBase player);
}
