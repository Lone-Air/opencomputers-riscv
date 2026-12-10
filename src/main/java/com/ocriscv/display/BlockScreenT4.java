package com.ocriscv.display;

import net.minecraft.block.BlockContainer;
import net.minecraft.block.material.Material;
import net.minecraft.client.renderer.texture.IIconRegister;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.IIcon;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.optical.OcRiscVCreativeTab;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Tier 4 TrueColor Pixel Framebuffer Screen block ({@code ocriscv:screen_t4}).
 *
 * <p>
 * Metadata stores the horizontal front facing ({@code 2}=North, {@code 3}=South, {@code 4}=West,
 * {@code 5}=East; defaults to {@code 3} for item rendering). Right-clicking opens the interactive
 * full-screen pixel display GUI with keyboard and pixel-accurate mouse input.
 */
public class BlockScreenT4 extends BlockContainer {

    public static final int FACING_MASK = 0x7;
    public static final int DEFAULT_FACING = 3;

    @SideOnly(Side.CLIENT)
    private IIcon iconFront;

    @SideOnly(Side.CLIENT)
    private IIcon iconSide;

    @SideOnly(Side.CLIENT)
    private IIcon iconBack;

    public BlockScreenT4() {
        super(Material.iron);
        setHardness(2.5F);
        setResistance(6.0F);
        setStepSound(soundTypeMetal);
        setLightLevel(0.35F);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setBlockName("ocriscv.screen_t4");
        setBlockTextureName("ocriscv:screen_t4_side");
    }

    @Override
    public TileEntity createNewTileEntity(World world, int meta) {
        return new TileEntityScreenT4();
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerBlockIcons(IIconRegister reg) {
        iconFront = reg.registerIcon("ocriscv:screen_t4_front");
        iconSide = reg.registerIcon("ocriscv:screen_t4_side");
        iconBack = reg.registerIcon("ocriscv:screen_t4_back");
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIcon(int side, int meta) {
        int facing = meta & FACING_MASK;
        if (facing < 2 || facing > 5) {
            facing = DEFAULT_FACING;
        }
        if (side == facing) {
            return iconFront;
        }
        if (side == oppositeHorizontal(facing)) {
            return iconBack;
        }
        return iconSide;
    }

    private static int oppositeHorizontal(int facing) {
        if (facing == 2) {
            return 3;
        }
        if (facing == 3) {
            return 2;
        }
        if (facing == 4) {
            return 5;
        }
        if (facing == 5) {
            return 4;
        }
        return 2;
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
        if (player == null || player.isSneaking()) {
            return false;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (!(te instanceof TileEntityScreenT4)) {
            return false;
        }
        if (world.isRemote && OcRiscVMod.instance != null) {
            player.openGui(OcRiscVMod.instance, ScreenT4Packets.GUI_SCREEN_T4, world, x, y, z);
        }
        return true;
    }
}
