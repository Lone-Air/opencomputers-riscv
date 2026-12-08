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

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * OpenComputers-compatible Optical Disc Drive block supporting CD-ROM, CD-R, CD-RW, and bootable
 * RISC-V Live CD discs.
 *
 * <p>
 * Metadata bits {@code 0..2} store the horizontal facing ({@code 2}=North, {@code 3}=South,
 * {@code 4}=West, {@code 5}=East; defaults to {@code 3} for item rendering), and bit {@code 3}
 * ({@code 0x8}) indicates whether a disc is currently inserted.
 */
public class BlockOpticalDrive extends BlockContainer {

    public static final int FACING_MASK = 0x7;
    public static final int LOADED_BIT = 0x8;
    public static final int DEFAULT_FACING = 3;

    @SideOnly(Side.CLIENT)
    private IIcon iconFrontEmpty;

    @SideOnly(Side.CLIENT)
    private IIcon iconFrontLoaded;

    @SideOnly(Side.CLIENT)
    private IIcon iconSide;

    @SideOnly(Side.CLIENT)
    private IIcon iconTop;

    public BlockOpticalDrive() {
        super(Material.iron);
        setHardness(2.5F);
        setResistance(5.0F);
        setStepSound(soundTypeMetal);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setBlockName("ocriscv.optical_drive");
        setBlockTextureName("ocriscv:optical_drive_side");
    }

    @Override
    public TileEntity createNewTileEntity(World world, int meta) {
        return new TileEntityOpticalDrive();
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerBlockIcons(IIconRegister reg) {
        iconFrontEmpty = reg.registerIcon("ocriscv:optical_drive_front_empty");
        iconFrontLoaded = reg.registerIcon("ocriscv:optical_drive_front_loaded");
        iconSide = reg.registerIcon("ocriscv:optical_drive_side");
        iconTop = reg.registerIcon("ocriscv:optical_drive_top");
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
            boolean loaded = (meta & LOADED_BIT) != 0;
            return loaded ? iconFrontLoaded : iconFrontEmpty;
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
            boolean loaded = (meta & LOADED_BIT) != 0;
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityOpticalDrive) {
                loaded = ((TileEntityOpticalDrive) te).isLoaded();
            }
            return loaded ? iconFrontLoaded : iconFrontEmpty;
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
        TileEntity te = world.getTileEntity(x, y, z);
        if (!(te instanceof TileEntityOpticalDrive)) {
            return false;
        }
        TileEntityOpticalDrive drive = (TileEntityOpticalDrive) te;
        ItemStack held = player.getCurrentEquippedItem();

        if (!drive.isLoaded()) {
            if (held != null && ItemOpticalDisc.isDisc(held)) {
                if (!world.isRemote) {
                    ItemStack toInsert = held.copy();
                    toInsert.stackSize = 1;
                    drive.setInventorySlotContents(0, toInsert);
                    if (!player.capabilities.isCreativeMode) {
                        held.stackSize--;
                        if (held.stackSize <= 0) {
                            player.inventory.setInventorySlotContents(player.inventory.currentItem, null);
                        }
                        player.inventory.markDirty();
                    }
                    world.playSoundEffect(x + 0.5D, y + 0.5D, z + 0.5D, "random.click", 0.6F, 1.2F);
                }
                return true;
            }
            return false;
        }

        if (held == null || player.isSneaking()) {
            if (!world.isRemote) {
                ItemStack ejected = drive.removeDisc();
                if (ejected != null) {
                    if (!player.inventory.addItemStackToInventory(ejected)) {
                        drive.spawnDiscInFront(ejected);
                    } else {
                        player.inventoryContainer.detectAndSendChanges();
                    }
                    world.playSoundEffect(x + 0.5D, y + 0.5D, z + 0.5D, "random.click", 0.6F, 0.85F);
                }
            }
            return true;
        }

        return false;
    }

    @Override
    public void breakBlock(World world, int x, int y, int z, Block block, int meta) {
        if (!world.isRemote) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityOpticalDrive) {
                ItemStack disc = ((TileEntityOpticalDrive) te).removeDisc();
                if (disc != null) {
                    float offsetX = world.rand.nextFloat() * 0.6F + 0.2F;
                    float offsetY = world.rand.nextFloat() * 0.6F + 0.2F;
                    float offsetZ = world.rand.nextFloat() * 0.6F + 0.2F;
                    EntityItem entityItem = new EntityItem(world, x + offsetX, y + offsetY, z + offsetZ, disc);
                    entityItem.motionX = world.rand.nextGaussian() * 0.05D;
                    entityItem.motionY = world.rand.nextGaussian() * 0.05D + 0.15D;
                    entityItem.motionZ = world.rand.nextGaussian() * 0.05D;
                    world.spawnEntityInWorld(entityItem);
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
        if (te instanceof TileEntityOpticalDrive) {
            return ((TileEntityOpticalDrive) te).isLoaded() ? 15 : 0;
        }
        return 0;
    }
}
