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
 *
 * <p>
 * Fully compatible with Vanilla OpenGL, Angelica OpenGL, Angelica Vulkan, and Iris/Sodium shaders:
 * uses {@link Tessellator} exclusively with explicit CCW front-facing winding, outward face
 * normals, per-vertex color, and full-bright lightmap coordinates, and explicitly saves/restores
 * every toggled GL state without touching the deprecated attribute stack.
 */
@SideOnly(Side.CLIENT)
public class TileEntityScreenT4Renderer extends TileEntitySpecialRenderer {

    /** Inner glass aperture matching the 1-pixel (1/16) metallic bezel on {@code screen_t4_front.png}. */
    private static final double INNER_HALF = 0.4375D;
    /** Forward offsets past the +0.5 block face to prevent Z-fighting under 24-bit depth buffers. */
    private static final double BACKING_Z = 0.5010D;
    private static final double FACE_Z = 0.5020D;
    private static final double ASPECT_EPSILON = 1.0E-4D;

    private final AngelicaRenderCompat.SavedRenderState savedState = new AngelicaRenderCompat.SavedRenderState();

    @Override
    public void renderTileEntityAt(TileEntity te, double x, double y, double z, float partialTicks) {
        if (!(te instanceof TileEntityScreenT4)) {
            return;
        }
        TileEntityScreenT4 screen = (TileEntityScreenT4) te;
        ScreenT4Buffer buffer = screen.getBuffer();
        if (buffer == null) {
            return;
        }
        ScreenT4ClientTexture tex = ScreenT4ClientHandler.getOrCreateTexture(screen);

        int facing = BlockScreenT4.DEFAULT_FACING;
        if (screen.getWorldObj() != null) {
            int meta = screen.getBlockMetadata() & BlockScreenT4.FACING_MASK;
            if (meta >= 2 && meta <= 5) {
                facing = meta;
            }
        }

        // Rigid Y-axis rotation mapping local +Z face (CCW outward normal (0, 0, +1)) onto each
        // horizontal block facing: North (-Z), South (+Z), West (-X), East (+X).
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
        boolean needsLetterbox = (INNER_HALF - halfW > ASPECT_EPSILON) || (INNER_HALF - halfH > ASPECT_EPSILON);

        savedState.capture(true);
        GL11.glPushMatrix();
        try {
            // Upload dirty tiles BEFORE issuing any draw calls so Vulkan keeps geometry in one
            // contiguous render pass.
            tex.syncAndBind(buffer);

            GL11.glTranslated(x + 0.5D, y + 0.5D, z + 0.5D);
            GL11.glRotatef(rotY, 0.0F, 1.0F, 0.0F);

            GL11.glDisable(GL11.GL_LIGHTING);
            GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_ALPHA_TEST);
            GL11.glEnable(GL11.GL_CULL_FACE);
            OpenGlHelper.setLightmapTextureCoords(
                OpenGlHelper.lightmapTexUnit,
                AngelicaRenderCompat.FULL_BRIGHT_COORD,
                AngelicaRenderCompat.FULL_BRIGHT_COORD);

            Tessellator tess = Tessellator.instance;

            // Subtle dark letterbox backing inside the bezel when aspect is non-square (CCW +Z).
            if (needsLetterbox) {
                GL11.glDisable(GL11.GL_TEXTURE_2D);
                GL11.glColor4f(0.03F, 0.04F, 0.05F, 1.0F);
                tess.startDrawingQuads();
                tess.setNormal(0.0F, 0.0F, 1.0F);
                tess.setColorOpaque_F(0.03F, 0.04F, 0.05F);
                tess.setBrightness(AngelicaRenderCompat.FULL_BRIGHT_PACKED);
                tess.addVertex(-INNER_HALF, -INNER_HALF, BACKING_Z);
                tess.addVertex(INNER_HALF, -INNER_HALF, BACKING_Z);
                tess.addVertex(INNER_HALF, INNER_HALF, BACKING_Z);
                tess.addVertex(-INNER_HALF, INNER_HALF, BACKING_Z);
                tess.draw();
            }

            // Live TrueColor framebuffer quad (strictly CCW front-facing +Z).
            if (tex.getGlTexId() != 0) {
                GL11.glEnable(GL11.GL_TEXTURE_2D);
                tex.bind();
                GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);
                tess.startDrawingQuads();
                tess.setNormal(0.0F, 0.0F, 1.0F);
                tess.setColorOpaque_F(1.0F, 1.0F, 1.0F);
                tess.setBrightness(AngelicaRenderCompat.FULL_BRIGHT_PACKED);
                tess.addVertexWithUV(-halfW, -halfH, FACE_Z, 0.0D, 1.0D);
                tess.addVertexWithUV(halfW, -halfH, FACE_Z, 1.0D, 1.0D);
                tess.addVertexWithUV(halfW, halfH, FACE_Z, 1.0D, 0.0D);
                tess.addVertexWithUV(-halfW, halfH, FACE_Z, 0.0D, 0.0D);
                tess.draw();
            }
        } finally {
            GL11.glPopMatrix();
            savedState.restore();
        }
    }
}
