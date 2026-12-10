package com.ocriscv.display.client;

import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.tileentity.TileEntitySpecialRenderer;
import net.minecraft.tileentity.TileEntity;

import org.lwjgl.opengl.GL11;

import com.ocriscv.display.BlockScreenT4;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.TileEntityScreenT4;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * In-world {@link TileEntitySpecialRenderer} drawing the live 24-bit TrueColor pixel framebuffer
 * onto the front face of {@link BlockScreenT4} with full-bright emissive lighting and preserved
 * aspect ratio inside the metallic bezel.
 */
@SideOnly(Side.CLIENT)
public class TileEntityScreenT4Renderer extends TileEntitySpecialRenderer {

    /** Inner glass aperture matching the 1-pixel (1/16) metallic bezel on {@code screen_t4_front.png}. */
    private static final double INNER_HALF = 0.4375D;
    /** Slight forward offset past the +0.5 block face to eliminate Z-fighting. */
    private static final double FACE_Z = 0.5015D;
    private static final double BACKING_Z = 0.5010D;

    @Override
    public void renderTileEntityAt(TileEntity te, double x, double y, double z, float partialTicks) {
        if (!(te instanceof TileEntityScreenT4)) {
            return;
        }
        TileEntityScreenT4 screen = (TileEntityScreenT4) te;
        ScreenT4Buffer buffer = screen.getBuffer();
        ScreenT4ClientTexture tex = ScreenT4ClientHandler.getOrCreateTexture(screen);

        int facing = BlockScreenT4.DEFAULT_FACING;
        if (screen.getWorldObj() != null) {
            int meta = screen.getBlockMetadata() & BlockScreenT4.FACING_MASK;
            if (meta >= 2 && meta <= 5) {
                facing = meta;
            }
        }

        float rotY;
        if (facing == 2) {
            rotY = 180.0F; // North (-Z)
        } else if (facing == 4) {
            rotY = -90.0F; // West (-X)
        } else if (facing == 5) {
            rotY = 90.0F; // East (+X)
        } else {
            rotY = 0.0F; // South (+Z)
        }

        // Preserve framebuffer aspect ratio inside the 0.875 x 0.875 inner screen aperture.
        int fbW = Math.max(1, buffer.getWidth());
        int fbH = Math.max(1, buffer.getHeight());
        double aspect = (double) fbW / (double) fbH;
        double halfW;
        double halfH;
        if (aspect >= 1.0D) {
            halfW = INNER_HALF;
            halfH = INNER_HALF / aspect;
        } else {
            halfH = INNER_HALF;
            halfW = INNER_HALF * aspect;
        }

        float prevBrightX = OpenGlHelper.lastBrightnessX;
        float prevBrightY = OpenGlHelper.lastBrightnessY;

        GL11.glPushMatrix();
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_LIGHTING_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_TEXTURE_BIT);
        tex.syncAndBind(buffer);

        GL11.glTranslated(x + 0.5D, y + 0.5D, z + 0.5D);
        GL11.glRotatef(rotY, 0.0F, 1.0F, 0.0F);

        GL11.glDisable(GL11.GL_LIGHTING);
        GL11.glDisable(GL11.GL_BLEND);
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240.0F, 240.0F);

        Tessellator tess = Tessellator.instance;

        // Subtle dark letterbox backing inside the bezel so non-square aspects look crisp.
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glColor4f(0.03F, 0.04F, 0.05F, 1.0F);
        tess.startDrawingQuads();
        tess.addVertex(-INNER_HALF, -INNER_HALF, BACKING_Z);
        tess.addVertex(INNER_HALF, -INNER_HALF, BACKING_Z);
        tess.addVertex(INNER_HALF, INNER_HALF, BACKING_Z);
        tess.addVertex(-INNER_HALF, INNER_HALF, BACKING_Z);
        tess.draw();

        // Live TrueColor framebuffer quad (CCW facing +Z).
        GL11.glEnable(GL11.GL_TEXTURE_2D);
        tex.bind();
        GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);
        tess.startDrawingQuads();
        tess.addVertexWithUV(-halfW, -halfH, FACE_Z, 0.0D, 1.0D);
        tess.addVertexWithUV(halfW, -halfH, FACE_Z, 1.0D, 1.0D);
        tess.addVertexWithUV(halfW, halfH, FACE_Z, 1.0D, 0.0D);
        tess.addVertexWithUV(-halfW, halfH, FACE_Z, 0.0D, 0.0D);
        tess.draw();

        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, prevBrightX, prevBrightY);
        GL11.glPopAttrib();
        GL11.glPopMatrix();
    }
}
