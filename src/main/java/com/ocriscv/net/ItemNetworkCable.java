package com.ocriscv.net;

import java.util.Collections;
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
 * Craftable Patch Cable ({@code ocriscv:network_cable}) item for placing smart crosshair-directed
 * multi-lane network cables, same-block turns, merges, and 1-block rings inside
 * {@link BlockNetworkConduit}.
 *
 * <p>
 * Placement UX:
 * <ul>
 * <li>Clicking an unplugged {@link TileEntityNetworkConduit.JackPort}'s inner face plugs a cable
 * directly into that Jack inside the SAME block (zero air gap).</li>
 * <li>Clicking a cable's perpendicular side face (without Shift) turns, extends, merges, or closes
 * a 1-block ring directly inside the same block; clicking a cross-section extends straight into
 * the adjacent block. Holding Shift forces an independent parallel lane (never merges).</li>
 * <li>Clicking an OpenComputers machine face connects cleanly and immediately bends toward the
 * player's crosshair when aiming sideways (&gt; ~37 deg off-normal).</li>
 * <li>Clicking a plain solid floor or wall lays the cable flat along the crosshair axis (or runs
 * straight perpendicular when looking steeply along the face normal).</li>
 * </ul>
 *
 * <p>
 * Strictly dedicated-server safe (zero client or LWJGL imports).
 */
public class ItemNetworkCable extends Item {

    public static final String REGISTRY_NAME = "network_cable";
    public static final String TEXTURE_NAME = "ocriscv:" + REGISTRY_NAME;

    /** Shared placement operation kind executed identically by server placement and client preview. */
    public enum PlacementOp {
        NONE,
        PLUG_JACK_IN_BLOCK,
        SMART_TURN_IN_BLOCK,
        ADD_OR_SMART_CONNECT,
        ADD_STRAIGHT_ALONG_AXIS
    }

    /** Immutable resolved placement plan shared 1:1 by {@link #onItemUse} and highlight preview. */
    public static final class CablePlacementPlan {

        public static final CablePlacementPlan NONE = new CablePlacementPlan(
            PlacementOp.NONE,
            0,
            0,
            0,
            -1,
            -1,
            ForgeDirection.UNKNOWN,
            ForgeDirection.UNKNOWN,
            false);

        public final PlacementOp op;
        public final int targetX;
        public final int targetY;
        public final int targetZ;
        /** For {@code PLUG_JACK_IN_BLOCK}: jackPortId; for {@code SMART_TURN_IN_BLOCK}: channelIndex. */
        public final int partIndex;
        /**
         * For {@code SMART_TURN_IN_BLOCK} / {@code ADD_STRAIGHT_ALONG_AXIS}: octant ({@code 0..7});
         * for {@code ADD_OR_SMART_CONNECT}: quadrant ({@code 0..3}).
         */
        public final int slotParam;
        /** {@code clickedSide} for turn, {@code attachFace} for smart connect, {@code axisDir} for straight. */
        public final ForgeDirection primaryDir;
        /** Preferred exit direction for {@code ADD_OR_SMART_CONNECT}. */
        public final ForgeDirection exitDir;
        public final boolean allowMerge;

        public CablePlacementPlan(PlacementOp op, int targetX, int targetY, int targetZ, int partIndex, int slotParam,
            ForgeDirection primaryDir, ForgeDirection exitDir, boolean allowMerge) {
            this.op = (op != null) ? op : PlacementOp.NONE;
            this.targetX = targetX;
            this.targetY = targetY;
            this.targetZ = targetZ;
            this.partIndex = partIndex;
            this.slotParam = slotParam;
            this.primaryDir = (primaryDir != null) ? primaryDir : ForgeDirection.UNKNOWN;
            this.exitDir = (exitDir != null) ? exitDir : ForgeDirection.UNKNOWN;
            this.allowMerge = allowMerge;
        }

        public boolean isValid() {
            return op != PlacementOp.NONE;
        }
    }

    public ItemNetworkCable() {
        setMaxStackSize(64);
        setMaxDamage(0);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setUnlocalizedName("ocriscv." + REGISTRY_NAME);
        setTextureName(TEXTURE_NAME);
    }

    /**
     * Pure-Java resolver for placing a cable against a non-conduit block (either an OpenComputers
     * network neighbor or a plain solid surface like stone/planks). Shared by {@link #onItemUse},
     * client highlight preview, and headless unit tests.
     */
    public static CablePlacementPlan resolveNonConduitPlacementPlan(boolean isOcNeighbor, int x, int y, int z,
        ForgeDirection clickedSide, double hitX, double hitY, double hitZ, double lookX, double lookY, double lookZ,
        boolean sneaking) {
        if (clickedSide == null || clickedSide == ForgeDirection.UNKNOWN) {
            return CablePlacementPlan.NONE;
        }
        int tx = x + clickedSide.offsetX;
        int ty = y + clickedSide.offsetY;
        int tz = z + clickedSide.offsetZ;
        if (ty < 0 || ty >= 256) {
            return CablePlacementPlan.NONE;
        }
        ForgeDirection attachFace = clickedSide.getOpposite();
        int quadrant = NetworkConduitGeometry.quadrantForFace(attachFace, hitX, hitY, hitZ);
        boolean allowMerge = !sneaking;
        boolean steep = NetworkConduitGeometry.isLookSteepAlongAxis(lookX, lookY, lookZ, clickedSide);

        if (isOcNeighbor) {
            ForgeDirection preferredExit = steep ? clickedSide
                : NetworkConduitGeometry.dominantPerpendicularDirection(lookX, lookY, lookZ, attachFace);
            return new CablePlacementPlan(
                PlacementOp.ADD_OR_SMART_CONNECT,
                tx,
                ty,
                tz,
                -1,
                quadrant,
                attachFace,
                preferredExit,
                allowMerge);
        }

        if (steep) {
            return new CablePlacementPlan(
                PlacementOp.ADD_OR_SMART_CONNECT,
                tx,
                ty,
                tz,
                -1,
                quadrant,
                attachFace,
                clickedSide,
                allowMerge);
        }

        ForgeDirection runDir = NetworkConduitGeometry
            .dominantPerpendicularDirection(lookX, lookY, lookZ, clickedSide);
        int oct = NetworkConduitGeometry.octantForPort(NetworkConduitGeometry.portId(attachFace, quadrant));
        return new CablePlacementPlan(
            PlacementOp.ADD_STRAIGHT_ALONG_AXIS,
            tx,
            ty,
            tz,
            -1,
            oct,
            runDir,
            ForgeDirection.UNKNOWN,
            allowMerge);
    }

    /**
     * Resolves the exact cable placement or same-block edit plan for clicking block {@code (x, y, z)}
     * on {@code clickedSide}. Shared 1:1 between server placement and client wireframe preview.
     */
    public static CablePlacementPlan resolvePlacementPlan(World world, EntityPlayer player, int x, int y, int z,
        ForgeDirection clickedSide, double hitX, double hitY, double hitZ,
        NetworkConduitGeometry.SubPartHit existingHit) {
        if (world == null || player == null || clickedSide == null || clickedSide == ForgeDirection.UNKNOWN) {
            return CablePlacementPlan.NONE;
        }
        boolean sneaking = player.isSneaking();
        Block clickedBlock = world.getBlock(x, y, z);

        if (clickedBlock == OcRiscVMod.blockNetworkConduit) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityNetworkConduit) {
                TileEntityNetworkConduit clickedConduit = (TileEntityNetworkConduit) te;
                NetworkConduitGeometry.SubPartHit hit = existingHit;
                if (hit == null) {
                    hit = BlockNetworkConduit.raytracePlayer(world, x, y, z, player, clickedConduit);
                }
                if (hit == null) {
                    hit = clickedConduit.findNearSubPartHit(clickedSide.ordinal(), hitX, hitY, hitZ);
                }
                if (hit != null) {
                    int tx = x + clickedSide.offsetX;
                    int ty = y + clickedSide.offsetY;
                    int tz = z + clickedSide.offsetZ;
                    if (hit.type == NetworkConduitGeometry.PartType.JACK) {
                        ForgeDirection jackFace = NetworkConduitGeometry.faceOfPort(hit.index);
                        if (clickedSide != jackFace && clickedConduit.findChannelForPort(hit.index) == null
                            && clickedConduit.canPlugCableIntoJack(hit.index)) {
                            return new CablePlacementPlan(
                                PlacementOp.PLUG_JACK_IN_BLOCK,
                                x,
                                y,
                                z,
                                hit.index,
                                -1,
                                jackFace,
                                jackFace.getOpposite(),
                                !sneaking);
                        }
                        if (ty < 0 || ty >= 256) {
                            return CablePlacementPlan.NONE;
                        }
                        int snappedQ = NetworkConduitGeometry.snappedQuadrantForSubHit(
                            hit.type,
                            hit.index,
                            hit.hitPortId,
                            clickedSide,
                            hit.hitX,
                            hit.hitY,
                            hit.hitZ);
                        ForgeDirection attachFace = clickedSide.getOpposite();
                        int q = (snappedQ >= 0) ? snappedQ
                            : NetworkConduitGeometry.quadrantForFace(attachFace, hitX, hitY, hitZ);
                        return new CablePlacementPlan(
                            PlacementOp.ADD_OR_SMART_CONNECT,
                            tx,
                            ty,
                            tz,
                            -1,
                            q,
                            attachFace,
                            clickedSide,
                            !sneaking);
                    }
                    if (hit.type == NetworkConduitGeometry.PartType.CABLE) {
                        TileEntityNetworkConduit.CableChannel ch = clickedConduit.getChannel(hit.index);
                        int hitOct = (hit.hitOctant >= 0 && ch != null
                            && (ch.octantMask & NetworkConduitGeometry.octantBit(hit.hitOctant)) != 0) ? hit.hitOctant
                                : NetworkConduitGeometry.octantForPoint(hit.hitX, hit.hitY, hit.hitZ);
                        int sidePort = (ch != null) ? NetworkConduitGeometry.portForOctantOnFace(hitOct, clickedSide)
                            : -1;
                        boolean isCrossSectionClick = (ch != null && sidePort >= 0
                            && (ch.facePortMask & NetworkConduitGeometry.portBit(sidePort)) != 0);

                        if (isCrossSectionClick) {
                            if (ty < 0 || ty >= 256) {
                                return CablePlacementPlan.NONE;
                            }
                            int snappedQ = NetworkConduitGeometry.quadrantOfPort(sidePort);
                            return new CablePlacementPlan(
                                PlacementOp.ADD_OR_SMART_CONNECT,
                                tx,
                                ty,
                                tz,
                                -1,
                                snappedQ,
                                clickedSide.getOpposite(),
                                clickedSide,
                                !sneaking);
                        }

                        // Perpendicular side face of a cable!
                        if (!sneaking) {
                            if (!clickedConduit.canSmartTurnOrExtendCableInBlock(hit.index, hitOct, clickedSide, true)) {
                                return CablePlacementPlan.NONE;
                            }
                            return new CablePlacementPlan(
                                PlacementOp.SMART_TURN_IN_BLOCK,
                                x,
                                y,
                                z,
                                hit.index,
                                hitOct,
                                clickedSide,
                                ForgeDirection.UNKNOWN,
                                true);
                        }

                        // Sneaking on perpendicular side -> independent parallel cable in adjacent block.
                        if (ty < 0 || ty >= 256) {
                            return CablePlacementPlan.NONE;
                        }
                        int snappedQ = (hitOct >= 0)
                            ? NetworkConduitGeometry.projectedQuadrantOfOctant(hitOct, clickedSide)
                            : NetworkConduitGeometry.quadrantForFace(clickedSide.getOpposite(), hitX, hitY, hitZ);
                        return new CablePlacementPlan(
                            PlacementOp.ADD_OR_SMART_CONNECT,
                            tx,
                            ty,
                            tz,
                            -1,
                            snappedQ,
                            clickedSide.getOpposite(),
                            clickedSide,
                            false);
                    }
                }
            }
        }

        double[] look = new double[3];
        BlockNetworkConduit.computePlayerLookVector(player, look);
        boolean isOcNeighbor = TileEntityNetworkConduit.hasVanillaOcConnection(world, x, y, z, clickedSide);
        return resolveNonConduitPlacementPlan(
            isOcNeighbor,
            x,
            y,
            z,
            clickedSide,
            hitX,
            hitY,
            hitZ,
            look[0],
            look[1],
            look[2],
            sneaking);
    }

    /** Computes exact read-only wireframe preview boxes for {@code plan}, or an empty list if invalid. */
    public static List<NetworkConduitGeometry.Box> previewPlacementPlan(World world, CablePlacementPlan plan) {
        if (world == null || plan == null || !plan.isValid() || plan.targetY < 0 || plan.targetY >= 256) {
            return Collections.emptyList();
        }
        Block targetBlock = world.getBlock(plan.targetX, plan.targetY, plan.targetZ);
        boolean targetIsConduit = (targetBlock == OcRiscVMod.blockNetworkConduit);
        TileEntityNetworkConduit destConduit = null;
        if (targetIsConduit) {
            TileEntity te = world.getTileEntity(plan.targetX, plan.targetY, plan.targetZ);
            if (!(te instanceof TileEntityNetworkConduit)) {
                return Collections.emptyList();
            }
            destConduit = (TileEntityNetworkConduit) te;
        }

        switch (plan.op) {
            case PLUG_JACK_IN_BLOCK:
                return (destConduit != null) ? destConduit.previewPlugCableIntoJack(plan.partIndex)
                    : Collections.<NetworkConduitGeometry.Box>emptyList();
            case SMART_TURN_IN_BLOCK:
                return (destConduit != null) ? destConduit
                    .previewSmartTurnOrExtendCableInBlock(plan.partIndex, plan.slotParam, plan.primaryDir, plan.allowMerge)
                    : Collections.<NetworkConduitGeometry.Box>emptyList();
            case ADD_OR_SMART_CONNECT:
                if (destConduit != null) {
                    return destConduit
                        .previewAddOrSmartConnectCable(plan.primaryDir, plan.slotParam, plan.exitDir, plan.allowMerge);
                }
                if (!targetBlock.isReplaceable(world, plan.targetX, plan.targetY, plan.targetZ)) {
                    return Collections.emptyList();
                }
                return TileEntityNetworkConduit
                    .previewNewConduitAddOrSmartConnectCable(plan.primaryDir, plan.slotParam, plan.exitDir);
            case ADD_STRAIGHT_ALONG_AXIS:
                if (destConduit != null) {
                    return destConduit
                        .previewAddStraightCableAlongAxis(plan.primaryDir, plan.slotParam, plan.allowMerge);
                }
                if (!targetBlock.isReplaceable(world, plan.targetX, plan.targetY, plan.targetZ)) {
                    return Collections.emptyList();
                }
                return TileEntityNetworkConduit
                    .previewNewConduitStraightCableAlongAxis(plan.primaryDir, plan.slotParam);
            default:
                return Collections.emptyList();
        }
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

        CablePlacementPlan plan = resolvePlacementPlan(world, player, x, y, z, clickedSide, hitX, hitY, hitZ, null);
        if (!plan.isValid()) {
            return false;
        }

        int tx = plan.targetX;
        int ty = plan.targetY;
        int tz = plan.targetZ;
        if (ty < 0 || ty >= 256 || !player.canPlayerEdit(tx, ty, tz, side, stack)) {
            return false;
        }

        if (plan.op == PlacementOp.PLUG_JACK_IN_BLOCK) {
            TileEntity te = world.getTileEntity(tx, ty, tz);
            if (!(te instanceof TileEntityNetworkConduit)) {
                return false;
            }
            TileEntityNetworkConduit conduit = (TileEntityNetworkConduit) te;
            if (!conduit.canPlugCableIntoJack(plan.partIndex)) {
                return false;
            }
            if (world.isRemote) {
                return true;
            }
            TileEntityNetworkConduit.PlacementOutcome res = conduit
                .plugCableIntoJack(plan.partIndex, NetworkConduitGeometry.DEFAULT_CABLE_COLOR);
            if (res == TileEntityNetworkConduit.PlacementOutcome.FAILED) {
                return false;
            }
            if (res == TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW && !player.capabilities.isCreativeMode) {
                stack.stackSize--;
            }
            playPlaceSound(world, tx, ty, tz);
            world.notifyBlocksOfNeighborChange(tx, ty, tz, OcRiscVMod.blockNetworkConduit);
            return true;
        }

        if (plan.op == PlacementOp.SMART_TURN_IN_BLOCK) {
            TileEntity te = world.getTileEntity(tx, ty, tz);
            if (!(te instanceof TileEntityNetworkConduit)) {
                return false;
            }
            TileEntityNetworkConduit conduit = (TileEntityNetworkConduit) te;
            if (!conduit.canSmartTurnOrExtendCableInBlock(plan.partIndex, plan.slotParam, plan.primaryDir, plan.allowMerge)) {
                return false;
            }
            if (world.isRemote) {
                return true;
            }
            if (!conduit
                .smartTurnOrExtendCableInBlock(plan.partIndex, plan.slotParam, plan.primaryDir, plan.allowMerge)) {
                return false;
            }
            playPlaceSound(world, tx, ty, tz);
            world.notifyBlocksOfNeighborChange(tx, ty, tz, OcRiscVMod.blockNetworkConduit);
            return true;
        }

        Block targetBlock = world.getBlock(tx, ty, tz);
        if (targetBlock == OcRiscVMod.blockNetworkConduit) {
            TileEntity te = world.getTileEntity(tx, ty, tz);
            if (!(te instanceof TileEntityNetworkConduit)) {
                return false;
            }
            TileEntityNetworkConduit destConduit = (TileEntityNetworkConduit) te;
            boolean feasible = (plan.op == PlacementOp.ADD_STRAIGHT_ALONG_AXIS)
                ? destConduit.canAddStraightCableAlongAxis(plan.primaryDir, plan.slotParam, plan.allowMerge)
                : destConduit.canAddOrSmartConnectCable(plan.primaryDir, plan.slotParam, plan.exitDir, plan.allowMerge);
            if (!feasible) {
                return false;
            }
            if (world.isRemote) {
                return true;
            }
            TileEntityNetworkConduit.PlacementOutcome res = applyPlanToConduit(destConduit, plan);
            if (res == TileEntityNetworkConduit.PlacementOutcome.FAILED) {
                return false;
            }
            if (res == TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW && !player.capabilities.isCreativeMode) {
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
            TileEntityNetworkConduit.PlacementOutcome res = applyPlanToConduit(conduit, plan);
            if (res == TileEntityNetworkConduit.PlacementOutcome.FAILED) {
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

    private static TileEntityNetworkConduit.PlacementOutcome applyPlanToConduit(TileEntityNetworkConduit conduit,
        CablePlacementPlan plan) {
        if (plan.op == PlacementOp.ADD_STRAIGHT_ALONG_AXIS) {
            return conduit.addStraightCableAlongAxis(
                plan.primaryDir,
                plan.slotParam,
                NetworkConduitGeometry.DEFAULT_CABLE_COLOR,
                plan.allowMerge);
        }
        return conduit.addOrSmartConnectCable(
            plan.primaryDir,
            plan.slotParam,
            plan.exitDir,
            NetworkConduitGeometry.DEFAULT_CABLE_COLOR,
            plan.allowMerge);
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
        String desc = StatCollector.translateToLocal("tooltip.ocriscv.network_cable");
        if (desc != null && !desc.isEmpty() && !"tooltip.ocriscv.network_cable".equals(desc)) {
            tooltip.add(EnumChatFormatting.GRAY + desc);
        }
        String hint = StatCollector.translateToLocal("tooltip.ocriscv.network_cable.hint");
        if (hint != null && !hint.isEmpty() && !"tooltip.ocriscv.network_cable.hint".equals(hint)) {
            tooltip.add(EnumChatFormatting.DARK_AQUA + hint);
        }
    }
}
