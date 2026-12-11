package com.ocriscv.display;

import net.minecraft.block.Block;
import net.minecraft.block.BlockContainer;
import net.minecraft.block.material.Material;
import net.minecraft.client.renderer.texture.IIconRegister;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.IIcon;
import net.minecraft.util.MathHelper;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.optical.OcRiscVCreativeTab;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Tier 4 TrueColor Pixel Framebuffer Screen block ({@code ocriscv:screen_t4}) supporting
 * OpenComputers-style rectangular multiblocks (up to {@code 8x6} configurable) across all 12
 * orientations (4 vertical wall facings + 4 floor facings + 4 ceiling facings).
 *
 * <p>
 * Metadata encoding (100% backward-compatible with v0.10/v0.11 worlds):
 * <ul>
 * <li>{@code 2..5}: Vertical wall screen facing {@code NORTH / SOUTH / WEST / EAST}
 * ({@code pitch = NORTH}, {@code up = UP}).</li>
 * <li>{@code 6..9}: Floor screen facing {@code UP} with screen top ({@code up}) pointing
 * {@code NORTH / SOUTH / WEST / EAST} ({@code pitch = UP}).</li>
 * <li>{@code 10..13}: Ceiling screen facing {@code DOWN} with screen top ({@code up}) pointing
 * {@code NORTH / SOUTH / WEST / EAST} ({@code pitch = DOWN}).</li>
 * </ul>
 *
 * <p>
 * Every orientation defines a right-handed orthonormal basis {@code (right, up, front)} with
 * {@code right = up x front}, guaranteeing {@code right x up = front} (strictly CCW front-facing
 * winding for OpenGL &amp; Angelica Vulkan).
 */
public class BlockScreenT4 extends BlockContainer {

    public static final int FACING_MASK = 0xF;
    public static final int DEFAULT_FACING = 3; // Wall South

    public static final int META_WALL_NORTH = 2;
    public static final int META_WALL_SOUTH = 3;
    public static final int META_WALL_WEST = 4;
    public static final int META_WALL_EAST = 5;

    public static final int META_FLOOR_NORTH = 6;
    public static final int META_FLOOR_SOUTH = 7;
    public static final int META_FLOOR_WEST = 8;
    public static final int META_FLOOR_EAST = 9;

    public static final int META_CEIL_NORTH = 10;
    public static final int META_CEIL_SOUTH = 11;
    public static final int META_CEIL_WEST = 12;
    public static final int META_CEIL_EAST = 13;

    @SideOnly(Side.CLIENT)
    private IIcon iconFront;

    @SideOnly(Side.CLIENT)
    private IIcon iconFrontGlass;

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

    // -------------------------------------------------------------------------
    // 12-State Orthonormal Orientation Basis Helpers
    // -------------------------------------------------------------------------

    public static boolean isValidOrientationMeta(int meta) {
        return meta >= META_WALL_NORTH && meta <= META_CEIL_EAST;
    }

    public static int normalizeOrientationMeta(int meta) {
        int m = meta & FACING_MASK;
        return isValidOrientationMeta(m) ? m : DEFAULT_FACING;
    }

    /**
     * Returns the pitch component: {@link ForgeDirection#NORTH} (vertical wall),
     * {@link ForgeDirection#UP} (floor), or {@link ForgeDirection#DOWN} (ceiling).
     */
    public static ForgeDirection getPitchDirection(int meta) {
        int m = normalizeOrientationMeta(meta);
        if (m >= META_FLOOR_NORTH && m <= META_FLOOR_EAST) {
            return ForgeDirection.UP;
        }
        if (m >= META_CEIL_NORTH && m <= META_CEIL_EAST) {
            return ForgeDirection.DOWN;
        }
        return ForgeDirection.NORTH;
    }

    /**
     * Returns the horizontal yaw component ({@code NORTH / SOUTH / WEST / EAST}).
     */
    public static ForgeDirection getYawDirection(int meta) {
        int m = normalizeOrientationMeta(meta);
        int idx;
        if (m <= META_WALL_EAST) {
            idx = m - META_WALL_NORTH;
        } else if (m <= META_FLOOR_EAST) {
            idx = m - META_FLOOR_NORTH;
        } else {
            idx = m - META_CEIL_NORTH;
        }
        if (idx == 0) {
            return ForgeDirection.NORTH;
        }
        if (idx == 1) {
            return ForgeDirection.SOUTH;
        }
        if (idx == 2) {
            return ForgeDirection.WEST;
        }
        return ForgeDirection.EAST;
    }

    /**
     * Encodes {@code (pitch, yaw)} into metadata {@code 2..13}.
     */
    public static int encodeOrientationMeta(ForgeDirection pitch, ForgeDirection yaw) {
        int yawIdx;
        if (yaw == ForgeDirection.NORTH) {
            yawIdx = 0;
        } else if (yaw == ForgeDirection.SOUTH) {
            yawIdx = 1;
        } else if (yaw == ForgeDirection.WEST) {
            yawIdx = 2;
        } else if (yaw == ForgeDirection.EAST) {
            yawIdx = 3;
        } else {
            yawIdx = 1; // default SOUTH
        }
        if (pitch == ForgeDirection.UP) {
            return META_FLOOR_NORTH + yawIdx;
        }
        if (pitch == ForgeDirection.DOWN) {
            return META_CEIL_NORTH + yawIdx;
        }
        return META_WALL_NORTH + yawIdx;
    }

    /**
     * Returns the outward normal ({@code front}) direction of the display surface.
     */
    public static ForgeDirection getFrontDirection(int meta) {
        int m = normalizeOrientationMeta(meta);
        if (m >= META_FLOOR_NORTH && m <= META_FLOOR_EAST) {
            return ForgeDirection.UP;
        }
        if (m >= META_CEIL_NORTH && m <= META_CEIL_EAST) {
            return ForgeDirection.DOWN;
        }
        return getYawDirection(m);
    }

    /**
     * Returns the screen-up ({@code +Y} in screen plane) direction.
     */
    public static ForgeDirection getUpDirection(int meta) {
        int m = normalizeOrientationMeta(meta);
        if (m <= META_WALL_EAST) {
            return ForgeDirection.UP;
        }
        return getYawDirection(m);
    }

    /**
     * Returns the screen-right ({@code +X} in screen plane) direction, computed strictly as
     * {@code right = up x front} so {@code right x up == front} on all 12 orientations.
     */
    public static ForgeDirection getRightDirection(int meta) {
        ForgeDirection up = getUpDirection(meta);
        ForgeDirection front = getFrontDirection(meta);
        int rx = up.offsetY * front.offsetZ - up.offsetZ * front.offsetY;
        int ry = up.offsetZ * front.offsetX - up.offsetX * front.offsetZ;
        int rz = up.offsetX * front.offsetY - up.offsetY * front.offsetX;
        return directionFromOffsets(rx, ry, rz);
    }

    private static ForgeDirection directionFromOffsets(int dx, int dy, int dz) {
        if (dx == 1 && dy == 0 && dz == 0) {
            return ForgeDirection.EAST;
        }
        if (dx == -1 && dy == 0 && dz == 0) {
            return ForgeDirection.WEST;
        }
        if (dx == 0 && dy == 1 && dz == 0) {
            return ForgeDirection.UP;
        }
        if (dx == 0 && dy == -1 && dz == 0) {
            return ForgeDirection.DOWN;
        }
        if (dx == 0 && dy == 0 && dz == 1) {
            return ForgeDirection.SOUTH;
        }
        if (dx == 0 && dy == 0 && dz == -1) {
            return ForgeDirection.NORTH;
        }
        return ForgeDirection.EAST;
    }

    /**
     * Rotates the 12-state orientation cleanly when clicked with a Forge-compatible wrench.
     */
    public static int rotateOrientationMeta(int meta, ForgeDirection axis) {
        int m = normalizeOrientationMeta(meta);
        ForgeDirection pitch = getPitchDirection(m);
        ForgeDirection yaw = getYawDirection(m);
        if (axis == ForgeDirection.UP || axis == ForgeDirection.DOWN) {
            ForgeDirection nextYaw;
            if (yaw == ForgeDirection.NORTH) {
                nextYaw = ForgeDirection.EAST;
            } else if (yaw == ForgeDirection.EAST) {
                nextYaw = ForgeDirection.SOUTH;
            } else if (yaw == ForgeDirection.SOUTH) {
                nextYaw = ForgeDirection.WEST;
            } else {
                nextYaw = ForgeDirection.NORTH;
            }
            return encodeOrientationMeta(pitch, nextYaw);
        }
        // Horizontal wrench click cycles pitch: Wall -> Floor (UP) -> Ceiling (DOWN) -> Wall
        ForgeDirection nextPitch;
        if (pitch == ForgeDirection.NORTH) {
            nextPitch = ForgeDirection.UP;
        } else if (pitch == ForgeDirection.UP) {
            nextPitch = ForgeDirection.DOWN;
        } else {
            nextPitch = ForgeDirection.NORTH;
        }
        return encodeOrientationMeta(nextPitch, yaw);
    }

    // -------------------------------------------------------------------------
    // Block lifecycle, icons & interactions
    // -------------------------------------------------------------------------

    @Override
    public TileEntity createNewTileEntity(World world, int meta) {
        return new TileEntityScreenT4();
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerBlockIcons(IIconRegister reg) {
        iconFront = reg.registerIcon("ocriscv:screen_t4_front");
        iconFrontGlass = reg.registerIcon("ocriscv:screen_t4_front_glass");
        iconSide = reg.registerIcon("ocriscv:screen_t4_side");
        iconBack = reg.registerIcon("ocriscv:screen_t4_back");
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIcon(int side, int meta) {
        ForgeDirection front = getFrontDirection(meta);
        if (side == front.ordinal()) {
            return iconFront;
        }
        if (side == front.getOpposite()
            .ordinal()) {
            return iconBack;
        }
        return iconSide;
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIcon(IBlockAccess world, int x, int y, int z, int side) {
        int meta = world.getBlockMetadata(x, y, z);
        TileEntity te = world.getTileEntity(x, y, z);
        if (te instanceof TileEntityScreenT4) {
            TileEntityScreenT4 screen = (TileEntityScreenT4) te;
            meta = screen.getOrientationMeta();
            ForgeDirection front = getFrontDirection(meta);
            if (side == front.ordinal()) {
                TileEntityScreenT4 origin = screen.getOrigin();
                if (origin != null && (origin.getMbWidth() > 1 || origin.getMbHeight() > 1)) {
                    return iconFrontGlass;
                }
                return iconFront;
            }
            if (side == front.getOpposite()
                .ordinal()) {
                return iconBack;
            }
            return iconSide;
        }
        return getIcon(side, meta);
    }

    @Override
    public void onBlockAdded(World world, int x, int y, int z) {
        super.onBlockAdded(world, x, y, z);
        if (!world.isRemote) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityScreenT4) {
                TileEntityScreenT4 screen = (TileEntityScreenT4) te;
                int meta = world.getBlockMetadata(x, y, z);
                if (isValidOrientationMeta(meta)) {
                    screen.setOrientationMeta(meta);
                }
                screen.scheduleMultiBlockCheck();
            }
        }
    }

    @Override
    public void onBlockPlacedBy(World world, int x, int y, int z, EntityLivingBase placer, ItemStack stack) {
        int dir = MathHelper.floor_double((placer.rotationYaw * 4.0F / 360.0F) + 0.5D) & 3;
        int meta;
        if (placer.rotationPitch > 45.0F) {
            // Looking down -> floor screen facing UP; top points away from placer.
            if (dir == 0) {
                meta = META_FLOOR_SOUTH;
            } else if (dir == 1) {
                meta = META_FLOOR_WEST;
            } else if (dir == 2) {
                meta = META_FLOOR_NORTH;
            } else {
                meta = META_FLOOR_EAST;
            }
        } else if (placer.rotationPitch < -45.0F) {
            // Looking up -> ceiling screen facing DOWN; top points behind placer so text reads right-side up.
            if (dir == 0) {
                meta = META_CEIL_NORTH;
            } else if (dir == 1) {
                meta = META_CEIL_EAST;
            } else if (dir == 2) {
                meta = META_CEIL_SOUTH;
            } else {
                meta = META_CEIL_WEST;
            }
        } else {
            // Horizontal wall screen (100% identical to v0.10/v0.11 metadata 2..5).
            if (dir == 0) {
                meta = META_WALL_NORTH;
            } else if (dir == 1) {
                meta = META_WALL_EAST;
            } else if (dir == 2) {
                meta = META_WALL_SOUTH;
            } else {
                meta = META_WALL_WEST;
            }
        }
        world.setBlockMetadataWithNotify(x, y, z, meta, 2);
        TileEntity te = world.getTileEntity(x, y, z);
        if (te instanceof TileEntityScreenT4) {
            TileEntityScreenT4 screen = (TileEntityScreenT4) te;
            screen.setOrientationMeta(meta);
            screen.checkMultiBlock();
        }
    }

    @Override
    public boolean rotateBlock(World world, int x, int y, int z, ForgeDirection axis) {
        TileEntity te = world.getTileEntity(x, y, z);
        if (!(te instanceof TileEntityScreenT4)) {
            return false;
        }
        TileEntityScreenT4 screen = (TileEntityScreenT4) te;
        int currentMeta = screen.getOrientationMeta();
        int nextMeta = rotateOrientationMeta(currentMeta, axis);
        if (nextMeta == currentMeta) {
            return false;
        }
        screen.onRotated(nextMeta);
        world.setBlockMetadataWithNotify(x, y, z, nextMeta, 3);
        return true;
    }

    @Override
    public void breakBlock(World world, int x, int y, int z, Block block, int meta) {
        TileEntity te = world.getTileEntity(x, y, z);
        if (te instanceof TileEntityScreenT4) {
            ((TileEntityScreenT4) te).onBlockBroken();
        }
        super.breakBlock(world, x, y, z, block, meta);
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
        TileEntityScreenT4 origin = ((TileEntityScreenT4) te).getOrigin();
        if (origin == null || origin.isUnloadedOrInvalid()) {
            return false;
        }
        if (world.isRemote && OcRiscVMod.instance != null) {
            player.openGui(
                OcRiscVMod.instance,
                ScreenT4Packets.GUI_SCREEN_T4,
                world,
                origin.xCoord,
                origin.yCoord,
                origin.zCoord);
        }
        return true;
    }
}
