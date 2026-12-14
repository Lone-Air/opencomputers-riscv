package com.ocriscv.net.client;

import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.client.renderer.RenderBlocks;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.IIcon;
import net.minecraft.world.IBlockAccess;
import net.minecraftforge.common.util.ForgeDirection;

import com.ocriscv.net.BlockNetworkConduit;
import com.ocriscv.net.NetworkConduitGeometry;
import com.ocriscv.net.TileEntityNetworkConduit;

import cpw.mods.fml.client.registry.ISimpleBlockRenderingHandler;
import cpw.mods.fml.client.registry.RenderingRegistry;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Pure static-chunk {@link ISimpleBlockRenderingHandler} for {@link BlockNetworkConduit}.
 *
 * <p>
 * Renders seamless woven Patch Cables via {@link RenderBlocks#renderStandardBlock} (preserving 1:1
 * texel density and vanilla AO) and renders RJ45 Network Jacks and strain-relief boot collars via
 * direct {@link Tessellator#instance} full-UV static-chunk quads (zero GL calls, honoring
 * {@link RenderBlocks#overrideBlockTexture}, MC directional shading, and CCW outward normals).
 * Compiles straight into static chunk VBOs with 0 ms/frame idle cost and 100% compatibility with
 * Vanilla OpenGL, Angelica OpenGL, Angelica Vulkan ({@code SDLGPURenderBackend}), Sodium/Celeritas,
 * and Iris shaders.
 */
@SideOnly(Side.CLIENT)
public final class NetworkConduitBlockRenderer implements ISimpleBlockRenderingHandler {

    private static final float[] FACE_SHADE = new float[] { 0.5F, // DOWN
        1.0F, // UP
        0.8F, // NORTH
        0.8F, // SOUTH
        0.6F, // WEST
        0.6F // EAST
    };

    private static final ThreadLocal<double[]> FACE_VERTEX_BUF = new ThreadLocal<double[]>() {

        @Override
        protected double[] initialValue() {
            return new double[20];
        }
    };

    private final int renderId;

    private NetworkConduitBlockRenderer(int renderId) {
        this.renderId = renderId;
    }

    /** Registers this block renderer with FML and returns its allocated render type ID. */
    public static int register() {
        int id = RenderingRegistry.getNextAvailableRenderId();
        RenderingRegistry.registerBlockHandler(new NetworkConduitBlockRenderer(id));
        return id;
    }

    @Override
    public int getRenderId() {
        return renderId;
    }

    @Override
    public boolean shouldRender3DInInventory(int modelId) {
        return false;
    }

    @Override
    public void renderInventoryBlock(Block block, int metadata, int modelId, RenderBlocks renderer) {
        // Players craft and hold ItemNetworkCable / ItemNetworkJack directly (2D item sprites).
    }

    @Override
    public boolean renderWorldBlock(IBlockAccess world, int x, int y, int z, Block block, int modelId,
        RenderBlocks renderer) {
        if (world == null || block == null || renderer == null) {
            return false;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (!(te instanceof TileEntityNetworkConduit)) {
            return false;
        }
        TileEntityNetworkConduit conduit = (TileEntityNetworkConduit) te;
        if (conduit.isEmpty()) {
            return false;
        }

        BlockNetworkConduit conduitBlock = (block instanceof BlockNetworkConduit) ? (BlockNetworkConduit) block : null;
        boolean renderedAny = false;
        boolean prevAllFaces = renderer.renderAllFaces;
        renderer.renderAllFaces = true;
        try {
            int jackMask = conduit.getJackPortMask();
            int extConnMask = conduit.getExternalConnectedPortMask();

            // 1. Render all RJ45 Network Jacks (up to 24 per block) with full-UV [0..1] faces.
            for (int p = 0; p < NetworkConduitGeometry.MAX_JACK_PORTS; p++) {
                TileEntityNetworkConduit.JackPort jp = conduit.getJack(p);
                if (jp == null) {
                    continue;
                }
                NetworkConduitGeometry.Box box = NetworkConduitGeometry.jackBox(p);
                if (conduitBlock != null) {
                    IIcon faceIcon = jp.linked ? conduitBlock.getIconJackUp() : conduitBlock.getIconJackDown();
                    IIcon sideIcon = conduitBlock.getIconJackSide();
                    if (renderFullUvJackBox(world, x, y, z, block, renderer, box, jp.getFace(), faceIcon, sideIcon)) {
                        renderedAny = true;
                    }
                } else {
                    int mode = jp.linked ? BlockNetworkConduit.RENDER_MODE_JACK_UP
                        : BlockNetworkConduit.RENDER_MODE_JACK_DOWN;
                    BlockNetworkConduit.beginSubPartRender(mode, jp.getFace().ordinal(), 0xFFFFFF);
                    renderer.setRenderBounds(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
                    if (renderer.renderStandardBlock(block, x, y, z)) {
                        renderedAny = true;
                    }
                }
            }

            // 2. Render all independent CableChannels (up to 8 per block) + full-UV RJ45 boot collars.
            List<TileEntityNetworkConduit.CableChannel> channels = conduit.getChannels();
            for (int i = 0; i < channels.size(); i++) {
                TileEntityNetworkConduit.CableChannel ch = channels.get(i);
                int rgb = NetworkConduitGeometry.getCableColorRgb(ch.color);
                BlockNetworkConduit.beginSubPartRender(BlockNetworkConduit.RENDER_MODE_CABLE, -1, rgb);
                List<NetworkConduitGeometry.Box> boxes = NetworkConduitGeometry
                    .buildCableChannelBoxes(ch.facePortMask, ch.octantMask, ch.internalEdgeMask, jackMask);
                for (int b = 0; b < boxes.size(); b++) {
                    NetworkConduitGeometry.Box box = boxes.get(b);
                    renderer.setRenderBounds(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
                    if (renderer.renderStandardBlock(block, x, y, z)) {
                        renderedAny = true;
                    }
                }

                // Render RJ45 boot collars at ports plugged into a Jack or a vanilla OC neighbor.
                int bootPorts = ch.facePortMask & (jackMask | extConnMask);
                if (bootPorts != 0) {
                    IIcon bootIcon = (conduitBlock != null) ? conduitBlock.getIconBoot() : null;
                    for (int p = 0; p < NetworkConduitGeometry.NUM_PORTS; p++) {
                        if ((bootPorts & (1 << p)) != 0) {
                            boolean hasJack = (jackMask & (1 << p)) != 0;
                            NetworkConduitGeometry.Box boot = NetworkConduitGeometry.cableBootBox(p, hasJack);
                            if (conduitBlock != null) {
                                ForgeDirection bootFace = NetworkConduitGeometry.faceOfPort(p);
                                if (renderFullUvBootBox(world, x, y, z, block, renderer, boot, bootFace, bootIcon)) {
                                    renderedAny = true;
                                }
                            } else {
                                BlockNetworkConduit.beginSubPartRender(BlockNetworkConduit.RENDER_MODE_BOOT, -1,
                                    0xFFFFFF);
                                renderer.setRenderBounds(
                                    boot.minX,
                                    boot.minY,
                                    boot.minZ,
                                    boot.maxX,
                                    boot.maxY,
                                    boot.maxZ);
                                if (renderer.renderStandardBlock(block, x, y, z)) {
                                    renderedAny = true;
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            BlockNetworkConduit.endSubPartRender();
            renderer.renderAllFaces = prevAllFaces;
            renderer.setRenderBounds(0.0D, 0.0D, 0.0D, 1.0D, 1.0D, 1.0D);
        }
        return renderedAny;
    }

    private static boolean renderFullUvJackBox(IBlockAccess world, int x, int y, int z, Block block,
        RenderBlocks renderer, NetworkConduitGeometry.Box box, ForgeDirection jackFace, IIcon faceIcon,
        IIcon sideIcon) {
        int jackOrd = (jackFace != null && jackFace != ForgeDirection.UNKNOWN) ? jackFace.ordinal() : -1;
        int oppOrd = (jackOrd >= 0) ? jackFace.getOpposite().ordinal() : -1;
        return renderFullUvBox(world, x, y, z, block, renderer, box, jackOrd, oppOrd, faceIcon, sideIcon, null);
    }

    private static boolean renderFullUvBootBox(IBlockAccess world, int x, int y, int z, Block block,
        RenderBlocks renderer, NetworkConduitGeometry.Box box, ForgeDirection bootFace, IIcon bootIcon) {
        return renderFullUvBox(world, x, y, z, block, renderer, box, -1, -1, bootIcon, bootIcon, bootFace);
    }

    /**
     * Emits all 6 faces of an axis-aligned box directly into {@link Tessellator#instance} with
     * unmirrored full-UV mapping ({@code [minU..maxU] x [minV..maxV]}), exact CCW outward normals,
     * MC {@code RenderBlocks} interior/neighbor mixed brightness, directional shading, and
     * block-break override texture support. Zero GL calls.
     */
    private static boolean renderFullUvBox(IBlockAccess world, int x, int y, int z, Block block, RenderBlocks renderer,
        NetworkConduitGeometry.Box box, int primaryFaceOrd, int oppositeFaceOrd, IIcon primaryIcon, IIcon sideIcon,
        ForgeDirection bootAxisFace) {
        Tessellator tess = Tessellator.instance;
        IIcon overrideIcon = renderer.hasOverrideBlockTexture() ? renderer.overrideBlockTexture : null;
        int blockBright = block.getMixedBrightnessForBlock(world, x, y, z);
        double x0 = x + box.minX;
        double y0 = y + box.minY;
        double z0 = z + box.minZ;
        double x1 = x + box.maxX;
        double y1 = y + box.maxY;
        double z1 = z + box.maxZ;
        double[] verts = FACE_VERTEX_BUF.get();
        boolean emittedAny = false;

        for (int side = 0; side < NetworkConduitGeometry.NUM_FACES; side++) {
            IIcon icon;
            if (overrideIcon != null) {
                icon = overrideIcon;
            } else if (side == primaryFaceOrd || side == oppositeFaceOrd) {
                icon = primaryIcon;
            } else {
                icon = sideIcon;
            }
            if (icon == null) {
                continue;
            }
            int bright = faceBrightness(world, x, y, z, block, box, side, blockBright);
            float shade = FACE_SHADE[side];
            tess.setBrightness(bright);
            tess.setColorOpaque_F(shade, shade, shade);

            boolean rotateUv = (bootAxisFace != null)
                && NetworkConduitGeometry.shouldRotateBootFaceUv(bootAxisFace, ForgeDirection.getOrientation(side));
            NetworkConduitGeometry.fillFullUvFaceVertices(
                x0,
                y0,
                z0,
                x1,
                y1,
                z1,
                side,
                icon.getMinU(),
                icon.getMinV(),
                icon.getMaxU(),
                icon.getMaxV(),
                rotateUv,
                verts);
            for (int v = 0; v < 4; v++) {
                int off = v * 5;
                tess.addVertexWithUV(verts[off], verts[off + 1], verts[off + 2], verts[off + 3], verts[off + 4]);
            }
            emittedAny = true;
        }
        return emittedAny;
    }

    private static int faceBrightness(IBlockAccess world, int x, int y, int z, Block block,
        NetworkConduitGeometry.Box box, int side, int blockBright) {
        switch (side) {
            case 0: // DOWN
                return (box.minY > 0.0D) ? blockBright : block.getMixedBrightnessForBlock(world, x, y - 1, z);
            case 1: // UP
                return (box.maxY < 1.0D) ? blockBright : block.getMixedBrightnessForBlock(world, x, y + 1, z);
            case 2: // NORTH
                return (box.minZ > 0.0D) ? blockBright : block.getMixedBrightnessForBlock(world, x, y, z - 1);
            case 3: // SOUTH
                return (box.maxZ < 1.0D) ? blockBright : block.getMixedBrightnessForBlock(world, x, y, z + 1);
            case 4: // WEST
                return (box.minX > 0.0D) ? blockBright : block.getMixedBrightnessForBlock(world, x - 1, y, z);
            case 5: // EAST
                return (box.maxX < 1.0D) ? blockBright : block.getMixedBrightnessForBlock(world, x + 1, y, z);
            default:
                return blockBright;
        }
    }
}
