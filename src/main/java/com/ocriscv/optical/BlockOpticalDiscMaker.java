package com.ocriscv.optical;

import net.minecraft.block.Block;
import net.minecraft.block.BlockContainer;
import net.minecraft.block.material.Material;
import net.minecraft.client.renderer.texture.IIconRegister;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.IIcon;
import net.minecraft.util.MathHelper;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.optical.gui.OcRiscVGuiHandler;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Powered OpenComputers Optical Disc Maker block ({@code ocriscv:disc_maker}).
 *
 * <p>
 * Replaces direct crafting-table optical disc recipes with a powered optical press &amp; fabricator
 * that manufactures blank {@code -R}/{@code -RW} discs or stamps a selected server {@code .iso} /
 * built-in RISC-V Live CD directly into a permanently read-only ROM disc ({@code CD-ROM},
 * {@code DVD-ROM}, {@code EVD-ROM}, or Live CD).
 *
 * <p>
 * Metadata bits {@code 0..2} store the horizontal facing ({@code 2}=North, {@code 3}=South,
 * {@code 4}=West, {@code 5}=East; defaults to {@code 3} for item rendering).
 */
public class BlockOpticalDiscMaker extends BlockContainer {

    public static final int FACING_MASK = 0x7;
    public static final int DEFAULT_FACING = 3;

    @SideOnly(Side.CLIENT)
    private IIcon iconFrontIdle;

    @SideOnly(Side.CLIENT)
    private IIcon iconFrontActive;

    @SideOnly(Side.CLIENT)
    private IIcon iconSide;

    @SideOnly(Side.CLIENT)
    private IIcon iconTop;

    public BlockOpticalDiscMaker() {
        super(Material.iron);
        setHardness(3.0F);
        setResistance(6.0F);
        setStepSound(soundTypeMetal);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setBlockName("ocriscv.disc_maker");
        setBlockTextureName("ocriscv:disc_maker_side");
    }

    @Override
    public TileEntity createNewTileEntity(World world, int meta) {
        return new TileEntityOpticalDiscMaker();
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerBlockIcons(IIconRegister reg) {
        iconFrontIdle = reg.registerIcon("ocriscv:disc_maker_front_idle");
        iconFrontActive = reg.registerIcon("ocriscv:disc_maker_front_active");
        iconSide = reg.registerIcon("ocriscv:disc_maker_side");
        iconTop = reg.registerIcon("ocriscv:disc_maker_top");
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIcon(int side, int meta) {
        if (side == 0 || side == 1) {
            return iconTop;
        }
        int facing = meta & FACING_MASK;
        if (facing < 2 || facing > 5) {
            facing = DEFAULT_FACING;
        }
        if (side == facing) {
            return iconFrontIdle;
        }
        return iconSide;
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIcon(IBlockAccess world, int x, int y, int z, int side) {
        if (side == 0 || side == 1) {
            return iconTop;
        }
        int meta = world.getBlockMetadata(x, y, z);
        int facing = meta & FACING_MASK;
        if (facing < 2 || facing > 5) {
            facing = DEFAULT_FACING;
        }
        if (side == facing) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityOpticalDiscMaker && ((TileEntityOpticalDiscMaker) te).isActivelyPressing()) {
                return iconFrontActive;
            }
            return iconFrontIdle;
        }
        return iconSide;
    }

    @Override
    public void onBlockPlacedBy(World world, int x, int y, int z, EntityLivingBase placer, ItemStack stack) {
        int dir = MathHelper.floor_double((placer.rotationYaw * 4.0F / 360.0F) + 0.5D) & 3;
        int facing;
        if (dir == 0) {
            facing = 2;
        } else if (dir == 1) {
            facing = 5;
        } else if (dir == 2) {
            facing = 3;
        } else {
            facing = 4;
        }
        world.setBlockMetadataWithNotify(x, y, z, facing, 2);
    }

    @Override
    public boolean onBlockActivated(World world, int x, int y, int z, EntityPlayer player, int side, float hitX,
        float hitY, float hitZ) {
        if (player == null) {
            return false;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (!(te instanceof TileEntityOpticalDiscMaker)) {
            return false;
        }
        if (!world.isRemote && OcRiscVMod.instance != null) {
            player.openGui(OcRiscVMod.instance, OcRiscVGuiHandler.GUI_DISC_MAKER, world, x, y, z);
        }
        return true;
    }

    @Override
    public void breakBlock(World world, int x, int y, int z, Block block, int meta) {
        if (!world.isRemote) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityOpticalDiscMaker) {
                TileEntityOpticalDiscMaker maker = (TileEntityOpticalDiscMaker) te;
                for (int slot = 0; slot < maker.getSizeInventory(); slot++) {
                    ItemStack stack = maker.getStackInSlotOnClosing(slot);
                    if (stack != null && stack.stackSize > 0) {
                        float offsetX = world.rand.nextFloat() * 0.6F + 0.2F;
                        float offsetY = world.rand.nextFloat() * 0.6F + 0.2F;
                        float offsetZ = world.rand.nextFloat() * 0.6F + 0.2F;
                        EntityItem entityItem = new EntityItem(world, x + offsetX, y + offsetY, z + offsetZ, stack);
                        entityItem.motionX = world.rand.nextGaussian() * 0.05D;
                        entityItem.motionY = world.rand.nextGaussian() * 0.05D + 0.15D;
                        entityItem.motionZ = world.rand.nextGaussian() * 0.05D;
                        world.spawnEntityInWorld(entityItem);
                    }
                }
                world.func_147453_f(x, y, z, block);
            }
        }
        super.breakBlock(world, x, y, z, block, meta);
    }

    @Override
    public boolean hasComparatorInputOverride() {
        return true;
    }

    @Override
    public int getComparatorInputOverride(World world, int x, int y, int z, int side) {
        TileEntity te = world.getTileEntity(x, y, z);
        if (te instanceof TileEntityOpticalDiscMaker) {
            return ((TileEntityOpticalDiscMaker) te).getComparatorOutput();
        }
        return 0;
    }
}
