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

/**
 * Craftable Patch Cable ({@code ocriscv:network_cable}) item for placing directional multi-lane
 * network cables into {@link BlockNetworkConduit}.
 *
 * <p>
 * Placement UX:
 * <ul>
 * <li>Clicking a {@link TileEntityNetworkConduit.JackPort} inside an existing conduit plugs a cable
 * directly into that Jack inside the SAME block (zero air gap).</li>
 * <li>Shift+Right-Clicking an existing cable's perpendicular face bends that cable 90 degrees
 * ({@code L-bend}) toward the clicked side.</li>
 * <li>Default placement aims straight along {@code (attachFace, q) <-> (attachFace.opposite, q)}
 * inside {@code (x + side.dx, y + side.dy, z + side.dz)}, NEVER auto-connecting to perpendicular
 * neighbors. Placing into an occupied conduit adds a new independent channel on a free octant pair
 * or bends an existing channel if entering its octant perpendicularly.</li>
 * </ul>
 *
 * <p>
 * Strictly dedicated-server safe (zero client or LWJGL imports).
 */
public class ItemNetworkCable extends Item {

    public static final String REGISTRY_NAME = "network_cable";
    public static final String TEXTURE_NAME = "ocriscv:" + REGISTRY_NAME;

    public ItemNetworkCable() {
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

        Block clickedBlock = world.getBlock(x, y, z);
        int snappedQuadrant = -1;

        // 1. Check direct interaction with an existing conduit at (x, y, z).
        if (clickedBlock == OcRiscVMod.blockNetworkConduit) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileEntityNetworkConduit) {
                TileEntityNetworkConduit clickedConduit = (TileEntityNetworkConduit) te;
                NetworkConduitGeometry.SubPartHit hit = BlockNetworkConduit
                    .raytracePlayer(world, x, y, z, player, clickedConduit);
                if (hit == null) {
                    hit = clickedConduit.findNearSubPartHit(side, hitX, hitY, hitZ);
                }
                if (hit != null) {
                    if (hit.type == NetworkConduitGeometry.PartType.JACK) {
                        // Clicking the inner face of an unplugged Jack plugs a cable directly into
                        // that Jack inside the SAME block!
                        ForgeDirection jackFace = NetworkConduitGeometry.faceOfPort(hit.index);
                        if (clickedSide != jackFace && clickedConduit.findChannelForPort(hit.index) == null
                            && clickedConduit.canPlugCableIntoJack(hit.index)) {
                            if (world.isRemote) {
                                return true;
                            }
                            TileEntityNetworkConduit.PlacementOutcome res = clickedConduit
                                .plugCableIntoJack(hit.index, NetworkConduitGeometry.DEFAULT_CABLE_COLOR);
                            if (res != TileEntityNetworkConduit.PlacementOutcome.FAILED) {
                                if (res == TileEntityNetworkConduit.PlacementOutcome.ADDED_NEW
                                    && !player.capabilities.isCreativeMode) {
                                    stack.stackSize--;
                                }
                                playPlaceSound(world, x, y, z);
                                world.notifyBlocksOfNeighborChange(x, y, z, OcRiscVMod.blockNetworkConduit);
                                return true;
                            }
                            return false;
                        }
                        snappedQuadrant = NetworkConduitGeometry.snappedQuadrantForSubHit(
                            hit.type,
                            hit.index,
                            hit.hitPortId,
                            clickedSide,
                            hit.hitX,
                            hit.hitY,
                            hit.hitZ);
                    } else if (hit.type == NetworkConduitGeometry.PartType.CABLE) {
                        // Shift+Right-Click on a cable's side bends/toggles an arm toward clickedSide.
                        if (player.isSneaking()) {
                            int hitOct = NetworkConduitGeometry.octantForPoint(hit.hitX, hit.hitY, hit.hitZ);
                            if (!clickedConduit.canToggleCableArm(hit.index, clickedSide, hitOct)) {
                                return false;
                            }
                            if (world.isRemote) {
                                return true;
                            }
                            if (clickedConduit.toggleCableArm(hit.index, clickedSide, hitOct)) {
                                playPlaceSound(world, x, y, z);
                                world.notifyBlocksOfNeighborChange(x, y, z, OcRiscVMod.blockNetworkConduit);
                                return true;
                            }
                            return false;
                        }
                        snappedQuadrant = NetworkConduitGeometry.snappedQuadrantForSubHit(
                            hit.type,
                            hit.index,
                            hit.hitPortId,
                            clickedSide,
                            hit.hitX,
                            hit.hitY,
                            hit.hitZ);
                    }
                }
            }
        }

        // 2. Target adjacent block (tx, ty, tz) along clickedSide.
        int tx = x + clickedSide.offsetX;
        int ty = y + clickedSide.offsetY;
        int tz = z + clickedSide.offsetZ;
        if (ty < 0 || ty >= 256 || !player.canPlayerEdit(tx, ty, tz, side, stack)) {
            return false;
        }

        ForgeDirection attachFace = clickedSide.getOpposite();
        int quadrant = (snappedQuadrant >= 0) ? snappedQuadrant
            : NetworkConduitGeometry.quadrantForFace(attachFace, hitX, hitY, hitZ);

        Block targetBlock = world.getBlock(tx, ty, tz);
        if (targetBlock == OcRiscVMod.blockNetworkConduit) {
            TileEntity te = world.getTileEntity(tx, ty, tz);
            if (!(te instanceof TileEntityNetworkConduit)) {
                return false;
            }
            TileEntityNetworkConduit destConduit = (TileEntityNetworkConduit) te;
            if (!destConduit.canAddOrBendCable(attachFace, quadrant)) {
                return false;
            }
            if (world.isRemote) {
                return true;
            }
            TileEntityNetworkConduit.PlacementOutcome res = destConduit
                .addOrBendCable(attachFace, quadrant, NetworkConduitGeometry.DEFAULT_CABLE_COLOR);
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
            TileEntityNetworkConduit.PlacementOutcome res = conduit
                .addOrBendCable(attachFace, quadrant, NetworkConduitGeometry.DEFAULT_CABLE_COLOR);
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
