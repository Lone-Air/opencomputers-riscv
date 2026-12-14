package com.ocriscv.net;

import java.util.List;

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
 * Precision Wire Cutter ({@code ocriscv:wire_cutter}) tool for cutting, splitting, connecting,
 * merging, and forming/opening same-block rings on {@link BlockNetworkConduit} patch cables.
 *
 * <p>
 * Controls:
 * <ul>
 * <li>Right-Click a cable arm or internal bridge to snip/disconnect it (opening a ring into a
 * U-shape or splitting a cable cleanly into 2 isolated channels); Right-Click a hub side to add
 * an arm, close a ring, merge an adjacent sibling cable, or extend into a free octant.</li>
 * <li>Shift+Right-Click a cable to bridge &amp; merge the nearest reachable sibling cable inside
 * the same block (even diagonally opposite octants via BFS), or auto-close an open 1-block ring.</li>
 * </ul>
 *
 * <p>
 * Strictly dedicated-server safe (zero client or LWJGL imports).
 */
public class ItemWireCutter extends Item {

    public static final String REGISTRY_NAME = "wire_cutter";
    public static final String TEXTURE_NAME = "ocriscv:" + REGISTRY_NAME;

    public ItemWireCutter() {
        setMaxStackSize(1);
        setMaxDamage(0);
        setCreativeTab(OcRiscVCreativeTab.INSTANCE);
        setUnlocalizedName("ocriscv." + REGISTRY_NAME);
        setTextureName(TEXTURE_NAME);
    }

    /**
     * Resolves the effective face passed to {@link TileEntityNetworkConduit#wireCutterToggleAtHit}:
     * when aiming directly at a protruding face arm ({@code hitEdgeId < 0 && hitPortId >= 0}),
     * targets that arm's face so arms flush against walls/machines can be snipped from the side.
     */
    public static ForgeDirection resolveEffectiveCutterFace(int hitPortId, int hitEdgeId, ForgeDirection clickedSide) {
        if (hitEdgeId < 0 && hitPortId >= 0) {
            ForgeDirection armFace = NetworkConduitGeometry.faceOfPort(hitPortId);
            if (armFace != ForgeDirection.UNKNOWN) {
                return armFace;
            }
        }
        return clickedSide;
    }

    @Override
    public boolean onItemUse(ItemStack stack, EntityPlayer player, World world, int x, int y, int z, int side,
        float hitX, float hitY, float hitZ) {
        if (stack == null || player == null || world == null || OcRiscVMod.blockNetworkConduit == null) {
            return false;
        }
        if (world.getBlock(x, y, z) != OcRiscVMod.blockNetworkConduit) {
            return false;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (!(te instanceof TileEntityNetworkConduit)) {
            return false;
        }
        ForgeDirection clickedSide = ForgeDirection.getOrientation(side);
        if (clickedSide == ForgeDirection.UNKNOWN) {
            return false;
        }
        TileEntityNetworkConduit conduit = (TileEntityNetworkConduit) te;
        NetworkConduitGeometry.SubPartHit hit = BlockNetworkConduit.raytracePlayer(world, x, y, z, player, conduit);
        if (hit == null) {
            hit = conduit.findNearSubPartHit(side, hitX, hitY, hitZ);
        }
        if (hit == null || hit.type != NetworkConduitGeometry.PartType.CABLE) {
            return false;
        }
        int hitOct = (hit.hitOctant >= 0) ? hit.hitOctant
            : NetworkConduitGeometry.octantForPoint(hit.hitX, hit.hitY, hit.hitZ);

        if (player.isSneaking()) {
            double[] look = new double[3];
            BlockNetworkConduit.computePlayerLookVector(player, look);
            ForgeDirection lookDir = NetworkConduitGeometry.dominantLookDirection(look[0], look[1], look[2]);
            if (world.isRemote) {
                return conduit.previewWireCutterShiftAction(hit.index, hitOct, lookDir)
                    .isValid();
            }
            TileEntityNetworkConduit.WireCutterActionKind res = conduit.wireCutterShiftAction(hit.index, hitOct, lookDir);
            if (res == TileEntityNetworkConduit.WireCutterActionKind.NONE) {
                return false;
            }
            playActionSound(world, x, y, z, res);
            world.notifyBlocksOfNeighborChange(x, y, z, OcRiscVMod.blockNetworkConduit);
            return true;
        }

        ForgeDirection effectiveFace = resolveEffectiveCutterFace(hit.hitPortId, hit.hitEdgeId, clickedSide);
        if (world.isRemote) {
            return conduit.previewWireCutterToggleAtHit(hit.index, hitOct, hit.hitEdgeId, effectiveFace)
                .isValid();
        }
        TileEntityNetworkConduit.WireCutterActionKind res = conduit
            .wireCutterToggleAtHit(hit.index, hitOct, hit.hitEdgeId, effectiveFace);
        if (res == TileEntityNetworkConduit.WireCutterActionKind.NONE) {
            return false;
        }
        playActionSound(world, x, y, z, res);
        world.notifyBlocksOfNeighborChange(x, y, z, OcRiscVMod.blockNetworkConduit);
        return true;
    }

    private static void playActionSound(World world, int x, int y, int z,
        TileEntityNetworkConduit.WireCutterActionKind action) {
        if (world == null) {
            return;
        }
        if (action == TileEntityNetworkConduit.WireCutterActionKind.CUT) {
            world.playSoundEffect(x + 0.5D, y + 0.5D, z + 0.5D, "mob.sheep.shear", 0.7F, 1.15F);
        } else {
            world.playSoundEffect(x + 0.5D, y + 0.5D, z + 0.5D, "random.click", 0.65F, 1.1F);
        }
    }

    @Override
    @SideOnly(Side.CLIENT)
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
        String desc = StatCollector.translateToLocal("tooltip.ocriscv.wire_cutter");
        if (desc != null && !desc.isEmpty() && !"tooltip.ocriscv.wire_cutter".equals(desc)) {
            tooltip.add(EnumChatFormatting.GRAY + desc);
        }
        String hint = StatCollector.translateToLocal("tooltip.ocriscv.wire_cutter.hint");
        if (hint != null && !hint.isEmpty() && !"tooltip.ocriscv.wire_cutter.hint".equals(hint)) {
            tooltip.add(EnumChatFormatting.DARK_AQUA + hint);
        }
    }
}
