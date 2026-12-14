package com.ocriscv.net;

import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.StatCollector;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.optical.OcRiscVCreativeTab;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Craftable Network Jack ({@code ocriscv:network_jack}) item for mounting up to 24 independent
 * component-isolating RJ45 network jacks (4 per face x 6 faces) inside a single
 * {@link BlockNetworkConduit}.
 *
 * <p>
 * Mounting a Jack flush against an OpenComputers Case, Rack, Switch, Relay, or wall allows a
 * {@link ItemNetworkCable} to plug directly into the Jack inside the SAME 1x1x1 block with zero
 * air gap while strictly isolating OC component graphs across machines.
 *
 * <p>
 * Strictly dedicated-server safe (zero client or LWJGL imports).
 */
public class ItemNetworkJack extends Item {

    public static final String REGISTRY_NAME = "network_jack";
    public static final String TEXTURE_NAME = "ocriscv:" + REGISTRY_NAME;

    public ItemNetworkJack() {
        setMaxStackSize(64);
        setMaxDamage(0);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setUnlocalizedName("ocriscv." + REGISTRY_NAME);
        setTextureName(TEXTURE_NAME);
    }

    @Override
    public boolean onItemUse(ItemStack stack, EntityPlayer player, World world, int x, int y, int z, int side,
        float hitX, float hitY, float hitZ) {
        if (stack == null || player == null || world == null || OcRiscVMod.blockNetworkConduit == null) {
            return false;
        }
        ForgeDirection clickedSide = ForgeDirection.getOrientation(side);
        if (clickedSide == ForgeDirection.UNKNOWN) {
            return false;
        }

        int tx = x + clickedSide.offsetX;
        int ty = y + clickedSide.offsetY;
        int tz = z + clickedSide.offsetZ;
        if (ty < 0 || ty >= 256 || !player.canPlayerEdit(tx, ty, tz, side, stack)) {
            return false;
        }

        ForgeDirection attachFace = clickedSide.getOpposite();
        int quadrant = NetworkConduitGeometry.quadrantForFace(attachFace, hitX, hitY, hitZ);

        Block targetBlock = world.getBlock(tx, ty, tz);
        if (targetBlock == OcRiscVMod.blockNetworkConduit) {
            TileEntity te = world.getTileEntity(tx, ty, tz);
            if (!(te instanceof TileEntityNetworkConduit)) {
                return false;
            }
            TileEntityNetworkConduit destConduit = (TileEntityNetworkConduit) te;
            if (!destConduit.canAddJack(attachFace, quadrant)) {
                return false;
            }
            if (world.isRemote) {
                return true;
            }
            if (!destConduit.addJack(attachFace, quadrant)) {
                return false;
            }
            if (!player.capabilities.isCreativeMode) {
                stack.stackSize--;
            }
            playPlaceSound(world, tx, ty, tz);
            world.notifyBlocksOfNeighborChange(tx, ty, tz, OcRiscVMod.blockNetworkConduit);
            return true;
        }

        if (!targetBlock.isReplaceable(world, tx, ty, tz)) {
            return false;
        }
        if (world.isRemote) {
            return true;
        }
        if (!world.setBlock(tx, ty, tz, OcRiscVMod.blockNetworkConduit, 0, 3)) {
            return false;
        }
        TileEntity created = world.getTileEntity(tx, ty, tz);
        if (created instanceof TileEntityNetworkConduit) {
            TileEntityNetworkConduit conduit = (TileEntityNetworkConduit) created;
            if (!conduit.addJack(attachFace, quadrant)) {
                world.setBlockToAir(tx, ty, tz);
                return false;
            }
            if (!player.capabilities.isCreativeMode) {
                stack.stackSize--;
            }
            playPlaceSound(world, tx, ty, tz);
            world.notifyBlocksOfNeighborChange(tx, ty, tz, OcRiscVMod.blockNetworkConduit);
            return true;
        }
        return false;
    }

    private static void playPlaceSound(World world, int x, int y, int z) {
        Block block = OcRiscVMod.blockNetworkConduit;
        if (block != null && block.stepSound != null) {
            world.playSoundEffect(
                x + 0.5D,
                y + 0.5D,
                z + 0.5D,
                block.stepSound.func_150496_b(),
                (block.stepSound.getVolume() + 1.0F) / 2.0F,
                block.stepSound.getPitch() * 0.8F);
        }
    }

    @Override
    @SideOnly(Side.CLIENT)
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
        String desc = StatCollector.translateToLocal("tooltip.ocriscv.network_jack");
        if (desc != null && !desc.isEmpty() && !"tooltip.ocriscv.network_jack".equals(desc)) {
            tooltip.add(EnumChatFormatting.GRAY + desc);
        }
        String hint = StatCollector.translateToLocal("tooltip.ocriscv.network_jack.hint");
        if (hint != null && !hint.isEmpty() && !"tooltip.ocriscv.network_jack.hint".equals(hint)) {
            tooltip.add(EnumChatFormatting.DARK_AQUA + hint);
        }
    }
}
