package com.ocriscv.storage;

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
import com.ocriscv.optical.OcRiscVCreativeTab;
import com.ocriscv.optical.gui.OcRiscVGuiHandler;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Powered OpenComputers Data Downloader block ({@code ocriscv:data_downloader}).
 *
 * <p>
 * Streams server-hosted virtual hard disk images ({@code .svhd}, {@code .raw}/{@code .img},
 * {@code .img.gz}/{@code .raw.gz}, {@code .qcow2}, {@code .vhd}, {@code .vhdx}, {@code .vmdk},
 * {@code .vdi}) asynchronously onto inserted {@link ItemLargeHdd} drives (128 MB .. 64 GB) or
 * network-connected OpenComputers RAIDs (up to 192 GB) as crash-safe sparse {@code .svhd} virtual
 * disks under {@code <worldSave>/ocriscv/disks/}.
 *
 * <p>
 * Metadata bits {@code 0..2} store the horizontal facing ({@code 2}=North, {@code 3}=South,
 * {@code 4}=West, {@code 5}=East; defaults to {@code 3} for item rendering).
 */
public class BlockDataDownloader extends BlockContainer {

    public static final int FACING_MASK = 0x7;
    public static final int DEFAULT_FACING = 3;

    @SideOnly(Side.CLIENT)
    private IIcon iconFrontEmpty;

    @SideOnly(Side.CLIENT)
    private IIcon iconFrontLoaded;

    @SideOnly(Side.CLIENT)
    private IIcon iconFrontActive;

    @SideOnly(Side.CLIENT)
    private IIcon iconSide;

    @SideOnly(Side.CLIENT)
    private IIcon iconTop;

    public BlockDataDownloader() {
        super(Material.iron);
        setHardness(3.0F);
        setResistance(6.0F);
        setStepSound(soundTypeMetal);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setBlockName("ocriscv.data_downloader");
        setBlockTextureName("ocriscv:data_downloader_side");
    }

    @Override
    public TileEntity createNewTileEntity(World world, int meta) {
        return new TileEntityDataDownloader();
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerBlockIcons(IIconRegister reg) {
        iconFrontEmpty = reg.registerIcon("ocriscv:data_downloader_front_empty");
        iconFrontLoaded = reg.registerIcon("ocriscv:data_downloader_front_loaded");
        iconFrontActive = reg.registerIcon("ocriscv:data_downloader_front_active");
        iconSide = reg.registerIcon("ocriscv:data_downloader_side");
        iconTop = reg.registerIcon("ocriscv:data_downloader_top");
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
            return iconFrontEmpty;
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
            if (te instanceof TileEntityDataDownloader) {
                TileEntityDataDownloader downloader = (TileEntityDataDownloader) te;
                if (downloader.isActivelyDownloading()) {
                    return iconFrontActive;
                }
                if (downloader.isLoaded()) {
                    return iconFrontLoaded;
                }
            }
            return iconFrontEmpty;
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
        if (!(te instanceof TileEntityDataDownloader)) {
            return false;
        }
        if (!world.isRemote && OcRiscVMod.instance != null) {
            player.openGui(OcRiscVMod.instance, OcRiscVGuiHandler.GUI_DATA_DOWNLOADER, world, x, y, z);
        }
        return true;
    }

    @Override
    public void breakBlock(World world, int x, int y, int z, Block block, int meta) {
        if (!world.isRemote) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityDataDownloader) {
                TileEntityDataDownloader downloader = (TileEntityDataDownloader) te;
                downloader.abortActiveDownloadForBreakOrUnload();
                ItemStack stack = downloader.getStackInSlotOnClosing(TileEntityDataDownloader.SLOT_HDD);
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
        if (te instanceof TileEntityDataDownloader) {
            return ((TileEntityDataDownloader) te).getComparatorOutput();
        }
        return 0;
    }
}
