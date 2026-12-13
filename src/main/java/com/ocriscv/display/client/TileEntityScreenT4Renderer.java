package com.ocriscv.display.client;

import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.tileentity.TileEntitySpecialRenderer;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.common.util.ForgeDirection;

import org.lwjgl.opengl.GL11;

import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4DirectSwapchain;
import com.ocriscv.display.TileEntityScreenT4;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * In-world {@link TileEntitySpecialRenderer} drawing the live 24-bit TrueColor pixel framebuffer
 * onto the front face of single-block and rectangular multiblock {@link com.ocriscv.display.BlockScreenT4}
 * displays across all 12 orientations (wall, floor, ceiling).
 *
 * <p>
 * Only the bottom-left {@code origin} block renders, emitting one continuous front quad spanning
 * the entire {@code mbWidth x mbHeight} display surface with zero internal seams. Vertices are
 * computed directly from the right-handed orthonormal basis {@code (right, up, front)} where
 * {@code right x up == front}, guaranteeing strictly CCW front-facing winding and outward normals
 * on all 12 orientations for Vanilla OpenGL, Angelica OpenGL, Angelica Vulkan, and Iris/Sodium.
 */
@SideOnly(Side.CLIENT)
public class TileEntityScreenT4Renderer extends TileEntitySpecialRenderer {

    /** Outer metallic bezel thickness (1 pixel = 1/16 block). */
    private static final double BEZEL = 0.0625D;
    /** Forward offsets past the +0.5 block face to prevent Z-fighting under 24-bit depth buffers. */
    private static final double BEZEL_Z = 0.5005D;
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
        if (!screen.isOrigin()) {
            return;
        }
        ScreenT4Buffer buffer = screen.getBuffer();
        if (buffer == null) {
            return;
        }
        ScreenT4ClientTexture tex = ScreenT4ClientHandler.getOrCreateTexture(screen);
        ScreenT4DirectSwapchain directSwap = ScreenT4ClientHandler.getActiveLocalSwapchain(screen);

        int mbW = Math.max(1, screen.getMbWidth());
        int mbH = Math.max(1, screen.getMbHeight());
        ForgeDirection right = screen.getRightDirection();
        ForgeDirection up = screen.getUpDirection();
        ForgeDirection front = screen.getFrontDirection();

        // Outer multiblock plane coordinates relative to origin block center (0.5, 0.5, 0.5):
        // right in [-0.5, mbW - 0.5], up in [-0.5, mbH - 0.5].
        double outerRMin = -0.5D;
        double outerRMax = mbW - 0.5D;
        double outerUMin = -0.5D;
        double outerUMax = mbH - 0.5D;

        double innerRMin = outerRMin + BEZEL;
        double innerRMax = outerRMax - BEZEL;
        double innerUMin = outerUMin + BEZEL;
        double innerUMax = outerUMax - BEZEL;
        double innerW = innerRMax - innerRMin;
        double innerH = innerUMax - innerUMin;
        double centerR = (innerRMin + innerRMax) * 0.5D;
        double centerU = (innerUMin + innerUMax) * 0.5D;

        // Preserve framebuffer aspect ratio inside the inner multiblock screen aperture.
        int directW = (directSwap != null) ? directSwap.getLastPublishedWidth() : 0;
        int directH = (directSwap != null) ? directSwap.getLastPublishedHeight() : 0;
        int fbW = Math.max(1, (directW > 0) ? directW : buffer.getWidth());
        int fbH = Math.max(1, (directH > 0) ? directH : buffer.getHeight());
        double fbAspect = (double) fbW / (double) fbH;
        double innerAspect = innerW / innerH;
        double halfW;
        double halfH;
        if (fbAspect >= innerAspect) {
            halfW = innerW * 0.5D;
            halfH = halfW / fbAspect;
        } else {
            halfH = innerH * 0.5D;
            halfW = halfH * fbAspect;
        }
        boolean needsLetterbox = (innerW * 0.5D - halfW > ASPECT_EPSILON) || (innerH * 0.5D - halfH > ASPECT_EPSILON);
        boolean isMultiBlock = (mbW > 1 || mbH > 1);

        savedState.capture(true);
        GL11.glPushMatrix();
        try {
            // Upload dirty tiles BEFORE issuing any draw calls so Vulkan keeps geometry in one
            // contiguous render pass.
            if (directSwap != null && tex.syncAndBindFromDirectSwapchain(directSwap, buffer)) {
                // Synced from same-JVM singleplayer direct swapchain.
            } else if (!ScreenT4ClientHandler.syncTextureFromH264IfActive(screen, tex, true)) {
                tex.syncAndBind(buffer);
            }

            GL11.glTranslated(x + 0.5D, y + 0.5D, z + 0.5D);

            GL11.glDisable(GL11.GL_LIGHTING);
            GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_ALPHA_TEST);
            GL11.glEnable(GL11.GL_CULL_FACE);
            OpenGlHelper.setLightmapTextureCoords(
                OpenGlHelper.lightmapTexUnit,
                AngelicaRenderCompat.FULL_BRIGHT_COORD,
                AngelicaRenderCompat.FULL_BRIGHT_COORD);

            Tessellator tess = Tessellator.instance;

            // For multiblocks (> 1x1), draw the sleek outer 1/16 metallic + gold-corner bezel around
            // the unified borderless glass surface (single non-textured quad batch, strictly CCW).
            if (isMultiBlock || needsLetterbox) {
                GL11.glDisable(GL11.GL_TEXTURE_2D);
                GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);
                tess.startDrawingQuads();
                tess.setNormal(front.offsetX, front.offsetY, front.offsetZ);
                tess.setBrightness(AngelicaRenderCompat.FULL_BRIGHT_PACKED);

                if (isMultiBlock) {
                    // Top & Left steel bezel (68, 78, 94)
                    tess.setColorOpaque(68, 78, 94);
                    addPlaneQuad(tess, right, up, front, innerRMin, innerUMax, innerRMax, outerUMax, BEZEL_Z);
                    addPlaneQuad(tess, right, up, front, outerRMin, innerUMin, innerRMin, innerUMax, BEZEL_Z);
                    // Bottom & Right dark steel bezel (48, 56, 68)
                    tess.setColorOpaque(48, 56, 68);
                    addPlaneQuad(tess, right, up, front, innerRMin, outerUMin, innerRMax, innerUMin, BEZEL_Z);
                    addPlaneQuad(tess, right, up, front, innerRMax, innerUMin, outerRMax, innerUMax, BEZEL_Z);
                    // Tier 4 gold corner accents (224, 182, 72)
                    tess.setColorOpaque(224, 182, 72);
                    addPlaneQuad(tess, right, up, front, outerRMin, outerUMin, innerRMin, innerUMin, BEZEL_Z);
                    addPlaneQuad(tess, right, up, front, innerRMax, outerUMin, outerRMax, innerUMin, BEZEL_Z);
                    addPlaneQuad(tess, right, up, front, innerRMax, innerUMax, outerRMax, outerUMax, BEZEL_Z);
                    addPlaneQuad(tess, right, up, front, outerRMin, innerUMax, innerRMin, outerUMax, BEZEL_Z);
                }

                if (needsLetterbox) {
                    tess.setColorOpaque_F(0.03F, 0.04F, 0.05F);
                    addPlaneQuad(tess, right, up, front, innerRMin, innerUMin, innerRMax, innerUMax, BACKING_Z);
                }
                tess.draw();
            }

            // Single continuous live TrueColor framebuffer quad (strictly CCW front-facing along front).
            if (tex.getGlTexId() != 0) {
                GL11.glEnable(GL11.GL_TEXTURE_2D);
                tex.bind();
                GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);
                tess.startDrawingQuads();
                tess.setNormal(front.offsetX, front.offsetY, front.offsetZ);
                tess.setColorOpaque_F(1.0F, 1.0F, 1.0F);
                tess.setBrightness(AngelicaRenderCompat.FULL_BRIGHT_PACKED);
                addPlaneQuadUV(
                    tess,
                    right,
                    up,
                    front,
                    centerR - halfW,
                    centerU - halfH,
                    centerR + halfW,
                    centerU + halfH,
                    FACE_Z);
                tess.draw();
            }
        } finally {
            GL11.glPopMatrix();
            savedState.restore();
        }
    }

    private static void addPlaneQuad(Tessellator tess, ForgeDirection right, ForgeDirection up, ForgeDirection front,
        double r0, double u0, double r1, double u1, double f) {
        addVertex(tess, right, up, front, r0, u0, f);
        addVertex(tess, right, up, front, r1, u0, f);
        addVertex(tess, right, up, front, r1, u1, f);
        addVertex(tess, right, up, front, r0, u1, f);
    }

    private static void addPlaneQuadUV(Tessellator tess, ForgeDirection right, ForgeDirection up, ForgeDirection front,
        double r0, double u0, double r1, double u1, double f) {
        addVertexUV(tess, right, up, front, r0, u0, f, 0.0D, 1.0D);
        addVertexUV(tess, right, up, front, r1, u0, f, 1.0D, 1.0D);
        addVertexUV(tess, right, up, front, r1, u1, f, 1.0D, 0.0D);
        addVertexUV(tess, right, up, front, r0, u1, f, 0.0D, 0.0D);
    }

    private static void addVertex(Tessellator tess, ForgeDirection right, ForgeDirection up, ForgeDirection front,
        double r, double u, double f) {
        double vx = r * right.offsetX + u * up.offsetX + f * front.offsetX;
        double vy = r * right.offsetY + u * up.offsetY + f * front.offsetY;
        double vz = r * right.offsetZ + u * up.offsetZ + f * front.offsetZ;
        tess.addVertex(vx, vy, vz);
    }

    private static void addVertexUV(Tessellator tess, ForgeDirection right, ForgeDirection up, ForgeDirection front,
        double r, double u, double f, double texU, double texV) {
        double vx = r * right.offsetX + u * up.offsetX + f * front.offsetX;
        double vy = r * right.offsetY + u * up.offsetY + f * front.offsetY;
        double vz = r * right.offsetZ + u * up.offsetZ + f * front.offsetZ;
        tess.addVertexWithUV(vx, vy, vz, texU, texV);
    }
}
