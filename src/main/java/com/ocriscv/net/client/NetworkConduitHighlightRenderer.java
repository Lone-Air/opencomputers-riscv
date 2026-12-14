package com.ocriscv.net.client;

import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.MovingObjectPosition;
import net.minecraft.world.World;
import net.minecraftforge.client.event.DrawBlockHighlightEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.util.ForgeDirection;

import org.lwjgl.opengl.GL11;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.display.client.AngelicaRenderCompat;
import com.ocriscv.net.BlockNetworkConduit;
import com.ocriscv.net.ItemNetworkCable;
import com.ocriscv.net.ItemWireCutter;
import com.ocriscv.net.NetworkConduitGeometry;
import com.ocriscv.net.TileEntityNetworkConduit;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Crisp per-sub-part selection highlight, smart crosshair placement preview, and Wire Cutter
 * RED (cut) / GREEN (connect) preview for {@link BlockNetworkConduit}, {@link ItemNetworkCable},
 * {@link com.ocriscv.net.ItemNetworkJack}, and {@link ItemWireCutter}.
 *
 * <p>
 * Uses {@link AngelicaRenderCompat.SavedRenderState} for explicit GL state capture/restore (zero
 * deprecated {@code glPushAttrib}) so Vanilla OpenGL, Angelica OpenGL, and Angelica Vulkan render
 * cleanly without state leaks.
 */
@SideOnly(Side.CLIENT)
public final class NetworkConduitHighlightRenderer {

    private static boolean registered;
    private final AngelicaRenderCompat.SavedRenderState savedState = new AngelicaRenderCompat.SavedRenderState();

    private NetworkConduitHighlightRenderer() {}

    public static void register() {
        if (!registered) {
            registered = true;
            MinecraftForge.EVENT_BUS.register(new NetworkConduitHighlightRenderer());
        }
    }

    @SubscribeEvent
    public void onDrawBlockHighlight(DrawBlockHighlightEvent event) {
        if (event == null || event.player == null || event.target == null
            || event.target.typeOfHit != MovingObjectPosition.MovingObjectType.BLOCK) {
            return;
        }
        EntityPlayer player = event.player;
        World world = player.worldObj;
        if (world == null) {
            return;
        }

        int bx = event.target.blockX;
        int by = event.target.blockY;
        int bz = event.target.blockZ;
        Block targetBlock = world.getBlock(bx, by, bz);

        double interpX = player.lastTickPosX + (player.posX - player.lastTickPosX) * (double) event.partialTicks;
        double interpY = player.lastTickPosY + (player.posY - player.lastTickPosY) * (double) event.partialTicks;
        double interpZ = player.lastTickPosZ + (player.posZ - player.lastTickPosZ) * (double) event.partialTicks;

        // 1. Sub-part selection highlight when aiming directly at a BlockNetworkConduit.
        TileEntityNetworkConduit clickedConduit = null;
        if (targetBlock == OcRiscVMod.blockNetworkConduit) {
            TileEntity te = world.getTileEntity(bx, by, bz);
            if (te instanceof TileEntityNetworkConduit) {
                clickedConduit = (TileEntityNetworkConduit) te;
                List<NetworkConduitGeometry.Box> subBoxes = clickedConduit.collectBoxesForSubHit(event.target.subHit);
                if (!subBoxes.isEmpty()) {
                    drawWireframeBoxes(subBoxes, bx, by, bz, interpX, interpY, interpZ, 0.0F, 0.0F, 0.0F, 0.55F, 2.0F);
                    event.setCanceled(true);
                }
            }
        }

        // 2. Live placement / Wire Cutter preview when holding Patch Cable, Network Jack, or Wire Cutter.
        ItemStack held = event.currentItem;
        if (held == null || event.target.hitVec == null) {
            return;
        }
        boolean holdingCable = (held.getItem() == OcRiscVMod.itemNetworkCable);
        boolean holdingJack = (held.getItem() == OcRiscVMod.itemNetworkJack);
        boolean holdingWireCutter = (held.getItem() == OcRiscVMod.itemWireCutter);
        if (!holdingCable && !holdingJack && !holdingWireCutter) {
            return;
        }

        ForgeDirection clickedSide = ForgeDirection.getOrientation(event.target.sideHit);
        if (clickedSide == ForgeDirection.UNKNOWN) {
            return;
        }

        double hitX = clamp01(event.target.hitVec.xCoord - bx);
        double hitY = clamp01(event.target.hitVec.yCoord - by);
        double hitZ = clamp01(event.target.hitVec.zCoord - bz);

        // 2A. Wire Cutter RED (cut/split) / GREEN (connect/ring/merge) wireframe preview.
        if (holdingWireCutter) {
            if (clickedConduit == null) {
                return;
            }
            NetworkConduitGeometry.PartType hitType = NetworkConduitGeometry.decodePartType(event.target.subHit);
            if (hitType != NetworkConduitGeometry.PartType.CABLE) {
                return;
            }
            int hitIdx = NetworkConduitGeometry.decodePartIndex(event.target.subHit);
            int hitPortId = NetworkConduitGeometry.decodeHitPortId(event.target.subHit);
            int hitOct = NetworkConduitGeometry.decodeHitOctant(event.target.subHit);
            int hitEdge = NetworkConduitGeometry.decodeHitEdgeId(event.target.subHit);
            if (hitOct < 0) {
                hitOct = NetworkConduitGeometry.octantForPoint(hitX, hitY, hitZ);
            }

            TileEntityNetworkConduit.WireCutterPreview preview;
            if (player.isSneaking()) {
                double[] look = new double[3];
                BlockNetworkConduit.computePlayerLookVector(player, look);
                ForgeDirection lookDir = NetworkConduitGeometry.dominantLookDirection(look[0], look[1], look[2]);
                preview = clickedConduit.previewWireCutterShiftAction(hitIdx, hitOct, lookDir);
            } else {
                ForgeDirection effectiveFace = ItemWireCutter
                    .resolveEffectiveCutterFace(hitPortId, hitEdge, clickedSide);
                preview = clickedConduit.previewWireCutterToggleAtHit(hitIdx, hitOct, hitEdge, effectiveFace);
            }
            if (preview != null && preview.isValid()) {
                if (preview.kind == TileEntityNetworkConduit.WireCutterActionKind.CUT) {
                    drawWireframeBoxes(
                        preview.boxes,
                        bx,
                        by,
                        bz,
                        interpX,
                        interpY,
                        interpZ,
                        1.0F,
                        0.25F,
                        0.20F,
                        0.85F,
                        2.5F);
                } else {
                    drawWireframeBoxes(
                        preview.boxes,
                        bx,
                        by,
                        bz,
                        interpX,
                        interpY,
                        interpZ,
                        0.20F,
                        0.95F,
                        0.45F,
                        0.85F,
                        2.5F);
                }
            }
            return;
        }

        // 2B. Patch Cable 1:1 shared placement / turn / ring / merge cyan wireframe preview.
        if (holdingCable) {
            NetworkConduitGeometry.SubPartHit existingHit = null;
            if (clickedConduit != null) {
                NetworkConduitGeometry.PartType hitType = NetworkConduitGeometry.decodePartType(event.target.subHit);
                int hitIdx = NetworkConduitGeometry.decodePartIndex(event.target.subHit);
                int hitPortId = NetworkConduitGeometry.decodeHitPortId(event.target.subHit);
                int hitOct = NetworkConduitGeometry.decodeHitOctant(event.target.subHit);
                int hitEdge = NetworkConduitGeometry.decodeHitEdgeId(event.target.subHit);
                if (hitOct < 0) {
                    hitOct = (hitType == NetworkConduitGeometry.PartType.JACK && hitIdx >= 0
                        && hitIdx < NetworkConduitGeometry.NUM_PORTS) ? NetworkConduitGeometry.octantForPort(hitIdx)
                            : NetworkConduitGeometry.octantForPoint(hitX, hitY, hitZ);
                }
                existingHit = new NetworkConduitGeometry.SubPartHit(
                    hitType,
                    hitIdx,
                    hitPortId,
                    hitOct,
                    hitEdge,
                    null,
                    event.target.sideHit,
                    hitX,
                    hitY,
                    hitZ,
                    0.0);
            }
            ItemNetworkCable.CablePlacementPlan plan = ItemNetworkCable
                .resolvePlacementPlan(world, player, bx, by, bz, clickedSide, hitX, hitY, hitZ, existingHit);
            if (!plan.isValid()) {
                return;
            }
            List<NetworkConduitGeometry.Box> preview = ItemNetworkCable.previewPlacementPlan(world, plan);
            if (!preview.isEmpty()) {
                drawWireframeBoxes(
                    preview,
                    plan.targetX,
                    plan.targetY,
                    plan.targetZ,
                    interpX,
                    interpY,
                    interpZ,
                    0.25F,
                    0.85F,
                    1.0F,
                    0.70F,
                    2.0F);
            }
            return;
        }

        // 2C. Network Jack quadrant placement green wireframe preview.
        int tx = bx + clickedSide.offsetX;
        int ty = by + clickedSide.offsetY;
        int tz = bz + clickedSide.offsetZ;
        if (ty < 0 || ty >= 256) {
            return;
        }
        Block destBlock = world.getBlock(tx, ty, tz);
        boolean destIsConduit = (destBlock == OcRiscVMod.blockNetworkConduit);
        if (!destIsConduit && !destBlock.isReplaceable(world, tx, ty, tz)) {
            return;
        }
        TileEntityNetworkConduit destConduit = null;
        if (destIsConduit) {
            TileEntity te = world.getTileEntity(tx, ty, tz);
            if (!(te instanceof TileEntityNetworkConduit)) {
                return;
            }
            destConduit = (TileEntityNetworkConduit) te;
        }

        ForgeDirection attachFace = clickedSide.getOpposite();
        int q = NetworkConduitGeometry.quadrantForFace(attachFace, hitX, hitY, hitZ);
        int entryPort = NetworkConduitGeometry.portId(attachFace, q);
        if (destConduit != null && !destConduit.canAddJack(attachFace, q)) {
            return;
        }
        NetworkConduitGeometry.Box jackPreview = NetworkConduitGeometry.jackBox(entryPort);
        drawWireframeBox(jackPreview, tx, ty, tz, interpX, interpY, interpZ, 0.20F, 0.95F, 0.45F, 0.75F, 2.0F);
    }

    private void drawWireframeBoxes(List<NetworkConduitGeometry.Box> boxes, int bx, int by, int bz, double interpX,
        double interpY, double interpZ, float r, float g, float b, float a, float lineWidth) {
        if (boxes == null || boxes.isEmpty()) {
            return;
        }
        savedState.capture(false);
        try {
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glDisable(GL11.GL_LIGHTING);
            GL11.glDepthMask(false);
            GL11.glLineWidth(lineWidth);
            GL11.glColor4f(r, g, b, a);
            for (int i = 0; i < boxes.size(); i++) {
                NetworkConduitGeometry.Box box = boxes.get(i);
                AxisAlignedBB bb = box.toWorldBB(bx, by, bz)
                    .expand(0.002D, 0.002D, 0.002D)
                    .getOffsetBoundingBox(-interpX, -interpY, -interpZ);
                RenderGlobal.drawOutlinedBoundingBox(bb, -1);
            }
        } finally {
            GL11.glDepthMask(true);
            GL11.glLineWidth(1.0F);
            savedState.restore();
        }
    }

    private void drawWireframeBox(NetworkConduitGeometry.Box box, int bx, int by, int bz, double interpX,
        double interpY, double interpZ, float r, float g, float b, float a, float lineWidth) {
        if (box == null) {
            return;
        }
        savedState.capture(false);
        try {
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glDisable(GL11.GL_LIGHTING);
            GL11.glDepthMask(false);
            GL11.glLineWidth(lineWidth);
            GL11.glColor4f(r, g, b, a);
            AxisAlignedBB bb = box.toWorldBB(bx, by, bz)
                .expand(0.002D, 0.002D, 0.002D)
                .getOffsetBoundingBox(-interpX, -interpY, -interpZ);
            RenderGlobal.drawOutlinedBoundingBox(bb, -1);
        } finally {
            GL11.glDepthMask(true);
            GL11.glLineWidth(1.0F);
            savedState.restore();
        }
    }

    private static double clamp01(double v) {
        if (v < 0.0D) {
            return 0.0D;
        }
        if (v > 1.0D) {
            return 1.0D;
        }
        return v;
    }
}
