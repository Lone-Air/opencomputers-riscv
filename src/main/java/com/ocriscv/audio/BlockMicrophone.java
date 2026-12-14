package com.ocriscv.audio;

import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.block.BlockContainer;
import net.minecraft.block.material.Material;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IIcon;
import net.minecraft.util.MathHelper;
import net.minecraft.util.StatCollector;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;

import com.ocriscv.optical.OcRiscVCreativeTab;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * OpenComputers RISC-V Standalone Microphone block ({@code ocriscv:microphone}).
 *
 * <p>
 * Directional studio microphone block with active-capture indicator. Captures nearby players'
 * opt-in room microphone audio (attenuated by smooth 3D {@code cos^2} distance rolloff) and mixes
 * it into the connected {@link SoundCardEnvironment} ({@code "riscv_audio"}) capture bus.
 */
public class BlockMicrophone extends BlockContainer {

    public static final String REGISTRY_NAME = "microphone";
    public static final int FACING_MASK = 0x7;
    public static final int DEFAULT_FACING = 3;

    @SideOnly(Side.CLIENT)
    private IIcon iconFront;

    @SideOnly(Side.CLIENT)
    private IIcon iconFrontActive;

    @SideOnly(Side.CLIENT)
    private IIcon iconSide;

    @SideOnly(Side.CLIENT)
    private IIcon iconTop;

    public BlockMicrophone() {
        super(Material.iron);
        setHardness(2.5F);
        setResistance(5.0F);
        setStepSound(soundTypeMetal);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setBlockName("ocriscv." + REGISTRY_NAME);
        setBlockTextureName("ocriscv:microphone_side");
    }

    @Override
    public TileEntity createNewTileEntity(World world, int meta) {
        return new TileEntityMicrophone();
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerBlockIcons(net.minecraft.client.renderer.texture.IIconRegister reg) {
        iconFront = reg.registerIcon("ocriscv:microphone_front");
        iconFrontActive = reg.registerIcon("ocriscv:microphone_front_active");
        iconSide = reg.registerIcon("ocriscv:microphone_side");
        iconTop = reg.registerIcon("ocriscv:microphone_top");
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
        return (side == facing) ? iconFront : iconSide;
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
            if (te instanceof TileEntityMicrophone && ((TileEntityMicrophone) te).isCapturingActive()) {
                return iconFrontActive;
            }
            return iconFront;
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
    public boolean hasComparatorInputOverride() {
        return true;
    }

    @Override
    public int getComparatorInputOverride(World world, int x, int y, int z, int side) {
        TileEntity te = world.getTileEntity(x, y, z);
        if (te instanceof TileEntityMicrophone) {
            TileEntityMicrophone mic = (TileEntityMicrophone) te;
            return (mic.isCapturingActive() && !mic.isMuted()) ? 15 : 0;
        }
        return 0;
    }

    /** Custom {@link ItemBlock} displaying localized Microphone tooltips. */
    public static class ItemBlockMicrophone extends ItemBlock {

        public ItemBlockMicrophone(Block block) {
            super(block);
        }

        @Override
        @SideOnly(Side.CLIENT)
        @SuppressWarnings({ "rawtypes", "unchecked" })
        public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
            String key = "tooltip.ocriscv.microphone";
            if (StatCollector.canTranslate(key)) {
                tooltip.add(EnumChatFormatting.GRAY + StatCollector.translateToLocal(key));
            }
        }
    }
}
