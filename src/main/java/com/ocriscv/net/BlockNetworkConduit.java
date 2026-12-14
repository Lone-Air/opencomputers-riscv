package com.ocriscv.net;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import net.minecraft.block.Block;
import net.minecraft.block.BlockContainer;
import net.minecraft.block.material.Material;
import net.minecraft.client.renderer.texture.IIconRegister;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.IIcon;
import net.minecraft.util.MathHelper;
import net.minecraft.util.MovingObjectPosition;
import net.minecraft.util.Vec3;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import com.ocriscv.OcRiscVMod;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Multi-part host block ({@code ocriscv:network_conduit}) containing independent
 * {@link TileEntityNetworkConduit.CableChannel}s and {@link TileEntityNetworkConduit.JackPort}s.
 *
 * <p>
 * Supports per-sub-part raytracing, collision, selection, pick-block, selective removal (removing
 * only the aimed cable or jack and turning to Air only when empty), per-cable dye recoloring, and
 * Shift+Right-Click bare-hand cable arm toggling. Rendered purely through static chunk VBOs via
 * {@code ISimpleBlockRenderingHandler} ({@link #getRenderType()}).
 *
 * <p>
 * Strictly dedicated-server safe (zero client-only class references outside {@code @SideOnly} icon
 * methods).
 */
public class BlockNetworkConduit extends BlockContainer {

    public static final String REGISTRY_NAME = "network_conduit";

    public static final int RENDER_MODE_CABLE = 0;
    public static final int RENDER_MODE_BOOT = 1;
    public static final int RENDER_MODE_JACK_DOWN = 2;
    public static final int RENDER_MODE_JACK_UP = 3;

    private static final class RenderPassState {

        int mode = RENDER_MODE_CABLE;
        int jackFace = -1;
        int tintRgb = 0xFFFFFF;
    }

    /**
     * Thread-local sub-part render state so parallel Angelica/Sodium chunk meshing threads never
     * race when rendering colored cables, boots, and Jack plates via {@code RenderBlocks}.
     */
    private static final ThreadLocal<RenderPassState> RENDER_STATE = new ThreadLocal<RenderPassState>() {

        @Override
        protected RenderPassState initialValue() {
            return new RenderPassState();
        }
    };

    @SideOnly(Side.CLIENT)
    private IIcon iconCable;

    @SideOnly(Side.CLIENT)
    private IIcon iconBoot;

    @SideOnly(Side.CLIENT)
    private IIcon iconJackSide;

    @SideOnly(Side.CLIENT)
    private IIcon iconJackUp;

    @SideOnly(Side.CLIENT)
    private IIcon iconJackDown;

    public BlockNetworkConduit() {
        super(Material.circuits);
        setHardness(0.5F);
        setResistance(2.0F);
        setStepSound(soundTypeMetal);
        setBlockName("ocriscv." + REGISTRY_NAME);
        setBlockTextureName("ocriscv:network_cable");
    }

    public static void beginSubPartRender(int mode, int jackFaceOrdinal, int tintRgb) {
        RenderPassState st = RENDER_STATE.get();
        st.mode = mode;
        st.jackFace = jackFaceOrdinal;
        st.tintRgb = tintRgb & 0x00FF_FFFF;
    }

    public static void endSubPartRender() {
        RenderPassState st = RENDER_STATE.get();
        st.mode = RENDER_MODE_CABLE;
        st.jackFace = -1;
        st.tintRgb = 0xFFFFFF;
    }

    @Override
    public TileEntity createNewTileEntity(World world, int meta) {
        return new TileEntityNetworkConduit();
    }

    @Override
    public boolean isOpaqueCube() {
        return false;
    }

    @Override
    public boolean renderAsNormalBlock() {
        return false;
    }

    @Override
    public int getRenderType() {
        return (OcRiscVMod.proxy != null) ? OcRiscVMod.proxy.getNetworkConduitRenderId() : -1;
    }

    @Override
    public boolean isSideSolid(IBlockAccess world, int x, int y, int z, ForgeDirection side) {
        return false;
    }

    @Override
    @SideOnly(Side.CLIENT)
    public boolean shouldSideBeRendered(IBlockAccess world, int x, int y, int z, int side) {
        return true;
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerBlockIcons(IIconRegister register) {
        iconCable = register.registerIcon("ocriscv:network_cable");
        iconBoot = register.registerIcon("ocriscv:network_boot");
        iconJackSide = register.registerIcon("ocriscv:network_jack_side");
        iconJackUp = register.registerIcon("ocriscv:network_jack_up");
        iconJackDown = register.registerIcon("ocriscv:network_jack_down");
        blockIcon = iconCable;
    }

    @SideOnly(Side.CLIENT)
    public IIcon getIconJackUp() {
        return iconJackUp != null ? iconJackUp : blockIcon;
    }

    @SideOnly(Side.CLIENT)
    public IIcon getIconJackDown() {
        return iconJackDown != null ? iconJackDown : blockIcon;
    }

    @SideOnly(Side.CLIENT)
    public IIcon getIconJackSide() {
        return iconJackSide != null ? iconJackSide : blockIcon;
    }

    @SideOnly(Side.CLIENT)
    public IIcon getIconBoot() {
        return iconBoot != null ? iconBoot : blockIcon;
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIcon(int side, int meta) {
        RenderPassState st = RENDER_STATE.get();
        if (st.mode == RENDER_MODE_BOOT) {
            return iconBoot != null ? iconBoot : blockIcon;
        }
        if (st.mode == RENDER_MODE_JACK_UP || st.mode == RENDER_MODE_JACK_DOWN) {
            int opp = (st.jackFace >= 0 && st.jackFace < 6)
                ? ForgeDirection.getOrientation(st.jackFace)
                    .getOpposite()
                    .ordinal()
                : -1;
            if (side == st.jackFace || side == opp) {
                IIcon faceIcon = (st.mode == RENDER_MODE_JACK_UP) ? iconJackUp : iconJackDown;
                return faceIcon != null ? faceIcon : blockIcon;
            }
            return iconJackSide != null ? iconJackSide : blockIcon;
        }
        return iconCable != null ? iconCable : blockIcon;
    }

    @Override
    @SideOnly(Side.CLIENT)
    public int colorMultiplier(IBlockAccess world, int x, int y, int z) {
        return RENDER_STATE.get().tintRgb;
    }

    // -------------------------------------------------------------------------
    // Per-Sub-Part Raytracing, Collision, Selection & Pick-Block
    // -------------------------------------------------------------------------

    @Override
    public MovingObjectPosition collisionRayTrace(World world, int x, int y, int z, Vec3 start, Vec3 end) {
        if (world == null || start == null || end == null) {
            return null;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (!(te instanceof TileEntityNetworkConduit)) {
            return super.collisionRayTrace(world, x, y, z, start, end);
        }
        TileEntityNetworkConduit conduit = (TileEntityNetworkConduit) te;
        NetworkConduitGeometry.SubPartHit hit = conduit
            .raytrace(start.xCoord - x, start.yCoord - y, start.zCoord - z, end.xCoord - x, end.yCoord - y,
                end.zCoord - z);
        if (hit == null) {
            return null;
        }
        Vec3 hitVec = Vec3.createVectorHelper(x + hit.hitX, y + hit.hitY, z + hit.hitZ);
        MovingObjectPosition mop = new MovingObjectPosition(x, y, z, hit.sideHit, hitVec);
        mop.subHit = hit.encodeSubHit();
        return mop;
    }

    @Override
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void addCollisionBoxesToList(World world, int x, int y, int z, AxisAlignedBB mask, List list,
        Entity entity) {
        TileEntity te = (world != null) ? world.getTileEntity(x, y, z) : null;
        if (!(te instanceof TileEntityNetworkConduit)) {
            return;
        }
        List<NetworkConduitGeometry.Box> boxes = ((TileEntityNetworkConduit) te).collectAllCollisionBoxes();
        for (int i = 0; i < boxes.size(); i++) {
            AxisAlignedBB bb = boxes.get(i)
                .toWorldBB(x, y, z);
            if (mask == null || mask.intersectsWith(bb)) {
                list.add(bb);
            }
        }
    }

    @Override
    public void setBlockBoundsBasedOnState(IBlockAccess world, int x, int y, int z) {
        TileEntity te = (world != null) ? world.getTileEntity(x, y, z) : null;
        if (te instanceof TileEntityNetworkConduit) {
            List<NetworkConduitGeometry.Box> all = ((TileEntityNetworkConduit) te).collectAllCollisionBoxes();
            NetworkConduitGeometry.Box u = NetworkConduitGeometry.union(all);
            setBlockBounds((float) u.minX, (float) u.minY, (float) u.minZ, (float) u.maxX, (float) u.maxY,
                (float) u.maxZ);
        } else {
            setBlockBounds(0.25F, 0.25F, 0.25F, 0.75F, 0.75F, 0.75F);
        }
    }

    @Override
    @SideOnly(Side.CLIENT)
    public AxisAlignedBB getSelectedBoundingBoxFromPool(World world, int x, int y, int z) {
        TileEntity te = (world != null) ? world.getTileEntity(x, y, z) : null;
        if (te instanceof TileEntityNetworkConduit) {
            NetworkConduitGeometry.Box u = NetworkConduitGeometry
                .union(((TileEntityNetworkConduit) te).collectAllCollisionBoxes());
            return u.toWorldBB(x, y, z);
        }
        return super.getSelectedBoundingBoxFromPool(world, x, y, z);
    }

    @Override
    public ItemStack getPickBlock(MovingObjectPosition target, World world, int x, int y, int z, EntityPlayer player) {
        if (target != null) {
            NetworkConduitGeometry.PartType type = NetworkConduitGeometry.decodePartType(target.subHit);
            if (type == NetworkConduitGeometry.PartType.JACK && OcRiscVMod.itemNetworkJack != null) {
                return new ItemStack(OcRiscVMod.itemNetworkJack);
            }
            if (type == NetworkConduitGeometry.PartType.CABLE && OcRiscVMod.itemNetworkCable != null) {
                return new ItemStack(OcRiscVMod.itemNetworkCable);
            }
        }
        TileEntity te = (world != null) ? world.getTileEntity(x, y, z) : null;
        if (te instanceof TileEntityNetworkConduit) {
            TileEntityNetworkConduit conduit = (TileEntityNetworkConduit) te;
            if (conduit.getChannelCount() > 0 && OcRiscVMod.itemNetworkCable != null) {
                return new ItemStack(OcRiscVMod.itemNetworkCable);
            }
            if (conduit.getJackCount() > 0 && OcRiscVMod.itemNetworkJack != null) {
                return new ItemStack(OcRiscVMod.itemNetworkJack);
            }
        }
        return (OcRiscVMod.itemNetworkCable != null) ? new ItemStack(OcRiscVMod.itemNetworkCable) : null;
    }

    // -------------------------------------------------------------------------
    // Selective Sub-Part Removal & Explosion Drops
    // -------------------------------------------------------------------------

    @Override
    public boolean removedByPlayer(World world, EntityPlayer player, int x, int y, int z, boolean willHarvest) {
        TileEntity te = (world != null) ? world.getTileEntity(x, y, z) : null;
        if (!(te instanceof TileEntityNetworkConduit)) {
            return super.removedByPlayer(world, player, x, y, z, willHarvest);
        }
        TileEntityNetworkConduit conduit = (TileEntityNetworkConduit) te;
        NetworkConduitGeometry.SubPartHit hit = raytracePlayer(world, x, y, z, player, conduit);

        ItemStack dropped = null;
        boolean removedPart = false;
        if (hit != null) {
            if (hit.type == NetworkConduitGeometry.PartType.JACK) {
                removedPart = conduit.removeJack(hit.index);
                if (removedPart && OcRiscVMod.itemNetworkJack != null) {
                    dropped = new ItemStack(OcRiscVMod.itemNetworkJack, 1);
                }
            } else if (hit.type == NetworkConduitGeometry.PartType.CABLE) {
                removedPart = conduit.removeCableChannel(hit.index);
                if (removedPart && OcRiscVMod.itemNetworkCable != null) {
                    dropped = new ItemStack(OcRiscVMod.itemNetworkCable, 1);
                }
            }
        } else {
            // Fallback if ray missed (e.g. non-standard break): remove one part deterministically.
            if (conduit.getChannelCount() > 0) {
                removedPart = conduit.removeCableChannel(conduit.getChannelCount() - 1);
                if (removedPart && OcRiscVMod.itemNetworkCable != null) {
                    dropped = new ItemStack(OcRiscVMod.itemNetworkCable, 1);
                }
            } else {
                for (int p = 0; p < NetworkConduitGeometry.MAX_JACK_PORTS; p++) {
                    if (conduit.getJack(p) != null) {
                        removedPart = conduit.removeJack(p);
                        if (removedPart && OcRiscVMod.itemNetworkJack != null) {
                            dropped = new ItemStack(OcRiscVMod.itemNetworkJack, 1);
                        }
                        break;
                    }
                }
            }
        }

        if (removedPart && !world.isRemote) {
            if (dropped != null && (player == null || !player.capabilities.isCreativeMode)) {
                spawnDrop(world, x, y, z, dropped);
            }
            world.notifyBlocksOfNeighborChange(x, y, z, this);
        }

        if (conduit.isEmpty()) {
            return world.setBlockToAir(x, y, z);
        }
        if (!world.isRemote) {
            world.markBlockForUpdate(x, y, z);
        } else {
            world.markBlockRangeForRenderUpdate(x, y, z, x, y, z);
        }
        return false;
    }

    @Override
    public int quantityDropped(Random rand) {
        return 0;
    }

    @Override
    public Item getItemDropped(int meta, Random rand, int fortune) {
        return null;
    }

    @Override
    public ArrayList<ItemStack> getDrops(World world, int x, int y, int z, int metadata, int fortune) {
        ArrayList<ItemStack> drops = new ArrayList<ItemStack>();
        TileEntity te = (world != null) ? world.getTileEntity(x, y, z) : null;
        if (te instanceof TileEntityNetworkConduit) {
            TileEntityNetworkConduit conduit = (TileEntityNetworkConduit) te;
            int cableCount = conduit.getChannelCount();
            int jackCount = conduit.getJackCount();
            if (cableCount > 0 && OcRiscVMod.itemNetworkCable != null) {
                drops.add(new ItemStack(OcRiscVMod.itemNetworkCable, cableCount));
            }
            if (jackCount > 0 && OcRiscVMod.itemNetworkJack != null) {
                drops.add(new ItemStack(OcRiscVMod.itemNetworkJack, jackCount));
            }
        }
        return drops;
    }

    @Override
    public void breakBlock(World world, int x, int y, int z, Block oldBlock, int oldMeta) {
        TileEntity te = (world != null) ? world.getTileEntity(x, y, z) : null;
        if (te instanceof TileEntityNetworkConduit) {
            TileEntityNetworkConduit conduit = (TileEntityNetworkConduit) te;
            if (!world.isRemote && !conduit.isEmpty()) {
                // Non-player break (e.g. explosion / piston): drop any remaining parts before disposal.
                int cableCount = conduit.getChannelCount();
                int jackCount = conduit.getJackCount();
                if (cableCount > 0 && OcRiscVMod.itemNetworkCable != null) {
                    spawnDrop(world, x, y, z, new ItemStack(OcRiscVMod.itemNetworkCable, cableCount));
                }
                if (jackCount > 0 && OcRiscVMod.itemNetworkJack != null) {
                    spawnDrop(world, x, y, z, new ItemStack(OcRiscVMod.itemNetworkJack, jackCount));
                }
            }
            conduit.disposeAllNodes();
        }
        super.breakBlock(world, x, y, z, oldBlock, oldMeta);
    }

    private static void spawnDrop(World world, int x, int y, int z, ItemStack stack) {
        if (world == null || stack == null || stack.stackSize <= 0) {
            return;
        }
        float spread = 0.5F;
        double dx = (double) (world.rand.nextFloat() * spread) + 0.25D;
        double dy = (double) (world.rand.nextFloat() * spread) + 0.25D;
        double dz = (double) (world.rand.nextFloat() * spread) + 0.25D;
        EntityItem item = new EntityItem(world, x + dx, y + dy, z + dz, stack);
        item.delayBeforeCanPickup = 10;
        world.spawnEntityInWorld(item);
    }

    // -------------------------------------------------------------------------
    // Player Interaction (Dye Recoloring & Shift+Right-Click Arm Toggling)
    // -------------------------------------------------------------------------

    @Override
    public boolean onBlockActivated(World world, int x, int y, int z, EntityPlayer player, int side, float hitX,
        float hitY, float hitZ) {
        if (world == null || player == null) {
            return false;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (!(te instanceof TileEntityNetworkConduit)) {
            return false;
        }
        TileEntityNetworkConduit conduit = (TileEntityNetworkConduit) te;
        ItemStack held = player.getHeldItem();

        // 1. Vanilla Dye recolors ONLY the aimed CableChannel.
        if (held != null && held.getItem() == Items.dye) {
            NetworkConduitGeometry.SubPartHit hit = raytracePlayer(world, x, y, z, player, conduit);
            if (hit == null) {
                hit = conduit.findNearSubPartHit(side, hitX, hitY, hitZ);
            }
            if (hit != null && hit.type == NetworkConduitGeometry.PartType.CABLE) {
                byte dyeColor = (byte) (held.getItemDamage() & 15);
                if (!world.isRemote) {
                    boolean changed = conduit.setCableColor(hit.index, dyeColor);
                    if (changed && !player.capabilities.isCreativeMode) {
                        held.stackSize--;
                    }
                }
                return true;
            }
            return false;
        }

        // 2. Shift+Right-Click with bare hand toggles/disconnects the aimed cable arm.
        if (player.isSneaking() && held == null) {
            NetworkConduitGeometry.SubPartHit hit = raytracePlayer(world, x, y, z, player, conduit);
            if (hit == null) {
                hit = conduit.findNearSubPartHit(side, hitX, hitY, hitZ);
            }
            if (hit != null && hit.type == NetworkConduitGeometry.PartType.CABLE) {
                ForgeDirection targetFace = ForgeDirection.getOrientation(hit.sideHit);
                int hitOct = (hit.hitOctant >= 0) ? hit.hitOctant
                    : NetworkConduitGeometry.octantForPoint(hit.hitX, hit.hitY, hit.hitZ);
                if (!conduit.canToggleCableArm(hit.index, targetFace, hitOct)) {
                    return false;
                }
                if (!world.isRemote) {
                    conduit.toggleCableArm(hit.index, targetFace, hitOct);
                    world.notifyBlocksOfNeighborChange(x, y, z, this);
                }
                return true;
            }
        }

        return false;
    }

    // -------------------------------------------------------------------------
    // Neighbor Topology Synchronization
    // -------------------------------------------------------------------------

    @Override
    public void onNeighborBlockChange(World world, int x, int y, int z, Block neighborBlock) {
        super.onNeighborBlockChange(world, x, y, z, neighborBlock);
        if (world != null && !world.isRemote) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityNetworkConduit) {
                ((TileEntityNetworkConduit) te).syncConnections();
            }
        }
    }

    @Override
    public void onNeighborChange(IBlockAccess world, int x, int y, int z, int tileX, int tileY, int tileZ) {
        super.onNeighborChange(world, x, y, z, tileX, tileY, tileZ);
        if (world instanceof World && !((World) world).isRemote) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityNetworkConduit) {
                ((TileEntityNetworkConduit) te).syncConnections();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Shared Player Look-Vector Sub-Part Raytracer (Server & Client Consistent)
    // -------------------------------------------------------------------------

    /**
     * Computes exact world-space player eye Y coordinate consistent between client
     * {@code EntityPlayerSP} and server {@code EntityPlayerMP} (applying MC 1.7.10's {@code -0.08D}
     * sneaking eye-height drop on server where {@code EntityPlayerMP.getEyeHeight()} stays
     * {@code 1.62F}).
     */
    public static double computePlayerEyeY(boolean isRemote, double posY, float eyeHeight, float defaultEyeHeight,
        boolean sneaking) {
        double eyeY = posY + (double) (isRemote ? eyeHeight - defaultEyeHeight : eyeHeight);
        if (!isRemote && sneaking) {
            eyeY -= 0.08D;
        }
        return eyeY;
    }

    /**
     * Writes the normalized unit look vector {@code [lookX, lookY, lookZ]} for {@code player} into
     * {@code out3} (length {@code >= 3}), matching Minecraft 1.7.10 pitch/yaw conventions on both
     * client and dedicated server.
     */
    public static void computePlayerLookVector(EntityPlayer player, double[] out3) {
        if (player == null || out3 == null || out3.length < 3) {
            return;
        }
        computeLookVector(player.rotationYaw, player.rotationPitch, out3);
    }

    /** Pure-Java yaw/pitch to unit look vector helper (server &amp; client consistent). */
    public static void computeLookVector(float yaw, float pitch, double[] out3) {
        if (out3 == null || out3.length < 3) {
            return;
        }
        float f3 = MathHelper.cos(-yaw * 0.017453292F - (float) Math.PI);
        float f4 = MathHelper.sin(-yaw * 0.017453292F - (float) Math.PI);
        float f5 = -MathHelper.cos(-pitch * 0.017453292F);
        float f6 = MathHelper.sin(-pitch * 0.017453292F);
        out3[0] = f4 * f5;
        out3[1] = f6;
        out3[2] = f3 * f5;
    }

    public static NetworkConduitGeometry.SubPartHit raytracePlayer(World world, int x, int y, int z,
        EntityPlayer player, TileEntityNetworkConduit conduit) {
        if (world == null || player == null || conduit == null) {
            return null;
        }
        double eyeX = player.posX;
        double eyeY = computePlayerEyeY(
            world.isRemote,
            player.posY,
            player.getEyeHeight(),
            player.getDefaultEyeHeight(),
            player.isSneaking());
        double eyeZ = player.posZ;
        double[] look = new double[3];
        computePlayerLookVector(player, look);
        double reach = 7.0D;
        return conduit.raytrace(
            eyeX - x,
            eyeY - y,
            eyeZ - z,
            (eyeX + look[0] * reach) - x,
            (eyeY + look[1] * reach) - y,
            (eyeZ + look[2] * reach) - z);
    }
}
