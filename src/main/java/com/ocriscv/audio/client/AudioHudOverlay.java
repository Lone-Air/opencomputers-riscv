package com.ocriscv.audio.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.util.StatCollector;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.common.MinecraftForge;

import org.lwjgl.opengl.GL11;

import com.ocriscv.display.client.AngelicaRenderCompat;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Subtle Angelica OpenGL / Vulkan-safe HUD indicator displaying {@code [MIC LIVE]} strictly while
 * {@link AudioClientMicCapture#isMicLineOpen()} is {@code true}.
 */
@SideOnly(Side.CLIENT)
public final class AudioHudOverlay {

    private static boolean registered;
    private final AngelicaRenderCompat.SavedRenderState savedState = new AngelicaRenderCompat.SavedRenderState();

    private AudioHudOverlay() {}

    public static void register() {
        if (registered) {
            return;
        }
        registered = true;
        MinecraftForge.EVENT_BUS.register(new AudioHudOverlay());
    }

    @SubscribeEvent
    public void onRenderOverlay(RenderGameOverlayEvent.Post event) {
        if (event == null || event.type != RenderGameOverlayEvent.ElementType.ALL) {
            return;
        }
        if (!AudioClientMicCapture.isMicLineOpen()) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.fontRenderer == null || mc.theWorld == null) {
            return;
        }

        String label = StatCollector.canTranslate("hud.ocriscv.audio.mic_live")
            ? StatCollector.translateToLocal("hud.ocriscv.audio.mic_live")
            : "[MIC LIVE]";
        FontRenderer fr = mc.fontRenderer;
        ScaledResolution sr = event.resolution;
        if (sr == null) {
            return;
        }
        int textW = fr.getStringWidth(label);
        int padX = 4;
        int boxW = textW + padX * 2;
        int boxH = 12;
        int x = sr.getScaledWidth() - boxW - 6;
        int y = 6;

        savedState.capture(false);
        try {
            GL11.glDisable(GL11.GL_LIGHTING);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);
            Gui.drawRect(x, y, x + boxW, y + boxH, 0xB0400808);
            Gui.drawRect(x, y, x + boxW, y + 1, 0xFFFF3838);
            fr.drawStringWithShadow(label, x + padX, y + 2, 0xFFFF5555);
        } finally {
            savedState.restore();
        }
    }
}
