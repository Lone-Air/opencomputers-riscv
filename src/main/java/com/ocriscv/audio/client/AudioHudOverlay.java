package com.ocriscv.audio.client;

import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.util.StatCollector;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.common.MinecraftForge;

import org.lwjgl.opengl.GL11;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.audio.ItemHeadphones;
import com.ocriscv.audio.ItemPortableSpeaker;
import com.ocriscv.display.client.AngelicaRenderCompat;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Subtle Angelica OpenGL / Vulkan-safe HUD indicator displaying {@code [MIC LIVE]} strictly while
 * {@link AudioClientMicCapture#isMicLineOpen()} is {@code true}, and a crisp amber/red wireless
 * range warning badge ({@code [NO SIGNAL: >64m]}) when holding paired, powered-ON Headphones or
 * Headset beyond wireless range or in another dimension.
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
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.fontRenderer == null || mc.theWorld == null) {
            return;
        }
        ScaledResolution sr = event.resolution;
        if (sr == null) {
            return;
        }

        boolean micLive = AudioClientMicCapture.isMicLineOpen();
        int maxRange = OcRiscVConfig.getAudioHeadphoneRangeClamped();
        boolean noSignal = false;
        EntityPlayer player = mc.thePlayer;
        if (player != null) {
            ItemStack activeHp = ItemHeadphones.findActiveHeadphones(player);
            if (ItemHeadphones.isActivePlaybackEligible(activeHp)
                && !ItemHeadphones.isWithinWirelessRange(
                    activeHp,
                    player.dimension,
                    player.posX,
                    player.posY,
                    player.posZ,
                    maxRange)) {
                noSignal = true;
            }
            if (!noSignal) {
                List<ItemStack> activeSpeakers = ItemPortableSpeaker.findActivePortableSpeakers(player);
                for (int i = 0; i < activeSpeakers.size(); i++) {
                    ItemStack spk = activeSpeakers.get(i);
                    if (!ItemPortableSpeaker.isWithinWirelessRange(
                        spk,
                        player.dimension,
                        player.posX,
                        player.posY,
                        player.posZ,
                        maxRange)) {
                        noSignal = true;
                        break;
                    }
                }
            }
        }
        if (!micLive && !noSignal) {
            return;
        }

        FontRenderer fr = mc.fontRenderer;
        int padX = 4;
        int boxH = 12;
        int nextY = 6;

        savedState.capture(false);
        try {
            GL11.glDisable(GL11.GL_LIGHTING);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);

            if (micLive) {
                String label = StatCollector.canTranslate("hud.ocriscv.audio.mic_live")
                    ? StatCollector.translateToLocal("hud.ocriscv.audio.mic_live")
                    : "[MIC LIVE]";
                int boxW = fr.getStringWidth(label) + padX * 2;
                int x = sr.getScaledWidth() - boxW - 6;
                Gui.drawRect(x, nextY, x + boxW, nextY + boxH, 0xB0400808);
                Gui.drawRect(x, nextY, x + boxW, nextY + 1, 0xFFFF3838);
                fr.drawStringWithShadow(label, x + padX, nextY + 2, 0xFFFF5555);
                nextY += boxH + 3;
            }

            if (noSignal) {
                String label = StatCollector.canTranslate("hud.ocriscv.audio.no_signal")
                    ? StatCollector.translateToLocalFormatted("hud.ocriscv.audio.no_signal", Integer.valueOf(maxRange))
                    : ("[NO SIGNAL: >" + maxRange + "m]");
                int boxW = fr.getStringWidth(label) + padX * 2;
                int x = sr.getScaledWidth() - boxW - 6;
                Gui.drawRect(x, nextY, x + boxW, nextY + boxH, 0xB04A1C06);
                Gui.drawRect(x, nextY, x + boxW, nextY + 1, 0xFFFF9922);
                fr.drawStringWithShadow(label, x + padX, nextY + 2, 0xFFFFAA33);
            }
        } finally {
            savedState.restore();
        }
    }
}
