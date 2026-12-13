package com.ocriscv.net.client;

import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.client.renderer.RenderBlocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.IBlockAccess;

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
 * Emits all Jack plates (with static link-up/down LED face icons), multi-lane colored Patch Cables,
 * and RJ45 strain-relief boot collars exclusively via {@link RenderBlocks#setRenderBounds} and
 * {@link RenderBlocks#renderStandardBlock}. Compiles straight into static chunk VBOs with 0 ms/frame
 * idle cost and 100% compatibility with Vanilla OpenGL, Angelica OpenGL, Angelica Vulkan
 * ({@code SDLGPURenderBackend}), Sodium/Celeritas, and Iris shaders.
 */
@SideOnly(Side.CLIENT)
public final class NetworkConduitBlockRenderer implements ISimpleBlockRenderingHandler {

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

        boolean renderedAny = false;
        boolean prevAllFaces = renderer.renderAllFaces;
        renderer.renderAllFaces = true;
        try {
            int jackMask = conduit.getJackPortMask();
            int extConnMask = conduit.getExternalConnectedPortMask();

            // 1. Render all RJ45 Network Jacks (up to 24 per block).
            for (int p = 0; p < NetworkConduitGeometry.MAX_JACK_PORTS; p++) {
                TileEntityNetworkConduit.JackPort jp = conduit.getJack(p);
                if (jp == null) {
                    continue;
                }
                int mode = jp.linked ? BlockNetworkConduit.RENDER_MODE_JACK_UP
                    : BlockNetworkConduit.RENDER_MODE_JACK_DOWN;
                BlockNetworkConduit.beginSubPartRender(mode, jp.getFace().ordinal(), 0xFFFFFF);
                NetworkConduitGeometry.Box box = NetworkConduitGeometry.jackBox(p);
                renderer.setRenderBounds(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
                if (renderer.renderStandardBlock(block, x, y, z)) {
                    renderedAny = true;
                }
            }

            // 2. Render all independent CableChannels (up to 8 per block) + RJ45 boot collars.
            List<TileEntityNetworkConduit.CableChannel> channels = conduit.getChannels();
            for (int i = 0; i < channels.size(); i++) {
                TileEntityNetworkConduit.CableChannel ch = channels.get(i);
                int rgb = NetworkConduitGeometry.getCableColorRgb(ch.color);
                BlockNetworkConduit.beginSubPartRender(BlockNetworkConduit.RENDER_MODE_CABLE, -1, rgb);
                List<NetworkConduitGeometry.Box> boxes = NetworkConduitGeometry
                    .buildCableChannelBoxes(ch.facePortMask, ch.octantMask, jackMask);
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
                    BlockNetworkConduit.beginSubPartRender(BlockNetworkConduit.RENDER_MODE_BOOT, -1, 0xFFFFFF);
                    for (int p = 0; p < NetworkConduitGeometry.NUM_PORTS; p++) {
                        if ((bootPorts & (1 << p)) != 0) {
                            boolean hasJack = (jackMask & (1 << p)) != 0;
                            NetworkConduitGeometry.Box boot = NetworkConduitGeometry.cableBootBox(p, hasJack);
                            renderer.setRenderBounds(boot.minX, boot.minY, boot.minZ, boot.maxX, boot.maxY, boot.maxZ);
                            if (renderer.renderStandardBlock(block, x, y, z)) {
                                renderedAny = true;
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
}
