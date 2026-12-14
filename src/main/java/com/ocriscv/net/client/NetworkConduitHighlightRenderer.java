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
import com.ocriscv.net.NetworkConduitGeometry;
import com.ocriscv.net.TileEntityNetworkConduit;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Crisp per-sub-part selection highlight and crosshair quadrant placement preview for
 * {@link BlockNetworkConduit}, {@link com.ocriscv.net.ItemNetworkCable}, and
 * {@link com.ocriscv.net.ItemNetworkJack}.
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

        // 2. Quadrant placement preview when holding Patch Cable or Network Jack.
        ItemStack held = event.currentItem;
        if (held == null || event.target.hitVec == null) {
            return;
        }
        boolean holdingCable = (held.getItem() == OcRiscVMod.itemNetworkCable);
        boolean holdingJack = (held.getItem() == OcRiscVMod.itemNetworkJack);
        if (!holdingCable && !holdingJack) {
            return;
        }

        ForgeDirection clickedSide = ForgeDirection.getOrientation(event.target.sideHit);
        if (clickedSide == ForgeDirection.UNKNOWN) {
            return;
        }

        double hitX = clamp01(event.target.hitVec.xCoord - bx);
        double hitY = clamp01(event.target.hitVec.yCoord - by);
        double hitZ = clamp01(event.target.hitVec.zCoord - bz);

        int snappedQuadrant = -1;
        if (holdingCable && clickedConduit != null) {
            NetworkConduitGeometry.PartType hitType = NetworkConduitGeometry.decodePartType(event.target.subHit);
            int hitIdx = NetworkConduitGeometry.decodePartIndex(event.target.subHit);
            int hitPortId = NetworkConduitGeometry.decodeHitPortId(event.target.subHit);
            if (hitType == NetworkConduitGeometry.PartType.JACK && hitIdx >= 0
                && hitIdx < NetworkConduitGeometry.NUM_PORTS) {
                ForgeDirection jackFace = NetworkConduitGeometry.faceOfPort(hitIdx);
                if (clickedSide != jackFace && clickedConduit.findChannelForPort(hitIdx) == null
                    && clickedConduit.canPlugCableIntoJack(hitIdx)) {
                    List<NetworkConduitGeometry.Box> preview = clickedConduit.previewPlugCableIntoJack(hitIdx);
                    if (!preview.isEmpty()) {
                        drawWireframeBoxes(
                            preview,
                            bx,
                            by,
                            bz,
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
                snappedQuadrant = NetworkConduitGeometry
                    .snappedQuadrantForSubHit(hitType, hitIdx, hitPortId, clickedSide, hitX, hitY, hitZ);
            } else if (hitType == NetworkConduitGeometry.PartType.CABLE) {
                if (player.isSneaking()) {
                    int hitOct = NetworkConduitGeometry.octantForPoint(hitX, hitY, hitZ);
                    List<NetworkConduitGeometry.Box> preview = clickedConduit
                        .previewToggleCableArm(hitIdx, clickedSide, hitOct);
                    if (!preview.isEmpty()) {
                        drawWireframeBoxes(
                            preview,
                            bx,
                            by,
                            bz,
                            interpX,
                            interpY,
                            interpZ,
                            1.0F,
                            0.78F,
                            0.20F,
                            0.80F,
                            2.0F);
                    }
                    return;
                }
                snappedQuadrant = NetworkConduitGeometry
                    .snappedQuadrantForSubHit(hitType, hitIdx, hitPortId, clickedSide, hitX, hitY, hitZ);
            }
        }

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
        int q = (snappedQuadrant >= 0) ? snappedQuadrant
            : NetworkConduitGeometry.quadrantForFace(attachFace, hitX, hitY, hitZ);
        int entryPort = NetworkConduitGeometry.portId(attachFace, q);

        if (holdingJack) {
            if (destConduit != null && !destConduit.canAddJack(attachFace, q)) {
                return;
            }
            NetworkConduitGeometry.Box jackPreview = NetworkConduitGeometry.jackBox(entryPort);
            drawWireframeBox(jackPreview, tx, ty, tz, interpX, interpY, interpZ, 0.20F, 0.95F, 0.45F, 0.75F, 2.0F);
        } else {
            List<NetworkConduitGeometry.Box> preview;
            if (destConduit != null) {
                preview = destConduit.previewAddOrBendCable(attachFace, q);
                if (preview.isEmpty()) {
                    return;
                }
            } else {
                int exitPort = NetworkConduitGeometry.oppositePort(entryPort);
                int o1 = NetworkConduitGeometry.octantForPort(entryPort);
                int o2 = NetworkConduitGeometry.octantForPort(exitPort);
                preview = NetworkConduitGeometry.buildCableChannelBoxes(
                    NetworkConduitGeometry.portBit(entryPort) | NetworkConduitGeometry.portBit(exitPort),
                    NetworkConduitGeometry.octantBit(o1) | NetworkConduitGeometry.octantBit(o2),
                    0);
            }
            drawWireframeBoxes(preview, tx, ty, tz, interpX, interpY, interpZ, 0.25F, 0.85F, 1.0F, 0.70F, 2.0F);
        }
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
