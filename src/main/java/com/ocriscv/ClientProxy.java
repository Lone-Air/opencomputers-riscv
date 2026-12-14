package com.ocriscv;

import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraftforge.common.util.ForgeDirection;

import com.ocriscv.audio.PacketAudioMicControl;
import com.ocriscv.audio.PacketAudioStream;
import com.ocriscv.audio.client.AudioClientEngine;
import com.ocriscv.audio.client.AudioClientKeyHandler;
import com.ocriscv.audio.client.AudioClientMicCapture;
import com.ocriscv.audio.client.AudioHudOverlay;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.display.client.ScreenT4ClientHandler;
import com.ocriscv.net.client.NetworkConduitBlockRenderer;
import com.ocriscv.net.client.NetworkConduitHighlightRenderer;
import com.ocriscv.optical.TileEntityOpticalBurner;
import com.ocriscv.optical.TileEntityOpticalDiscMaker;
import com.ocriscv.optical.gui.GuiOpticalBurner;
import com.ocriscv.optical.gui.GuiOpticalDiscMaker;
import com.ocriscv.optical.net.PacketDiscMakerSync;
import com.ocriscv.optical.net.PacketIsoListSync;
import com.ocriscv.storage.TileEntityDataDownloader;
import com.ocriscv.storage.gui.GuiDataDownloader;
import com.ocriscv.storage.net.PacketDataDownloaderSync;
import com.ocriscv.terminal.PacketSmartTerminalFrame;
import com.ocriscv.terminal.PacketSmartTerminalOpen;
import com.ocriscv.terminal.client.SmartTerminalClientHandler;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import li.cil.oc.api.network.SidedEnvironment;

/**
 * Client-only Forge sided proxy registering {@code TileEntityScreenT4Renderer}, client world-unload
 * texture cleanup, client GUIs, and tile delta packet handling. Never loaded on dedicated servers.
 */
@SideOnly(Side.CLIENT)
public class ClientProxy extends CommonProxy {

    private int networkConduitRenderId = -1;

    @Override
    public void registerRenderers() {
        ScreenT4ClientHandler.registerClientRenderers();
        networkConduitRenderId = NetworkConduitBlockRenderer.register();
        NetworkConduitHighlightRenderer.register();
        AudioClientEngine.register();
        AudioClientKeyHandler.register();
        AudioHudOverlay.register();
        SmartTerminalClientHandler.register();
    }

    @Override
    public int getNetworkConduitRenderId() {
        return networkConduitRenderId;
    }

    @Override
    public Object createOpticalBurnerGui(EntityPlayer player, TileEntityOpticalBurner burner) {
        return new GuiOpticalBurner(player.inventory, burner);
    }

    @Override
    public void handleIsoListSync(int x, int y, int z, List<PacketIsoListSync.IsoInfo> isos, String status) {
        GuiOpticalBurner.handleIsoListSync(x, y, z, isos, status);
    }

    @Override
    public Object createDiscMakerGui(EntityPlayer player, TileEntityOpticalDiscMaker maker) {
        return new GuiOpticalDiscMaker(player.inventory, maker);
    }

    @Override
    public void handleDiscMakerSync(int x, int y, int z, int formatId, int modeId, String selectedImageId,
        String status, List<PacketDiscMakerSync.IsoInfo> isos) {
        GuiOpticalDiscMaker.handleServerSync(x, y, z, formatId, modeId, selectedImageId, status, isos);
    }

    @Override
    public Object createDataDownloaderGui(EntityPlayer player, TileEntityDataDownloader downloader) {
        return new GuiDataDownloader(player.inventory, downloader);
    }

    @Override
    public void handleDataDownloaderSync(int x, int y, int z, String activeImage, String activeTargetId, String status,
        List<PacketDataDownloaderSync.DiskImageInfo> images, List<PacketDataDownloaderSync.RaidTargetInfo> raids) {
        GuiDataDownloader.handleServerSync(x, y, z, activeImage, activeTargetId, status, images, raids);
    }

    @Override
    public Object createScreenT4Gui(TileEntityScreenT4 screen) {
        return ScreenT4ClientHandler.createGui(screen);
    }

    @Override
    public void handleScreenT4TilePacket(int x, int y, int z, int width, int height, int seq, byte[] payload) {
        ScreenT4ClientHandler.handleTilePacket(x, y, z, width, height, seq, payload);
    }

    @Override
    public void handleScreenT4StreamChunk(int x, int y, int z, int streamEpoch, int frameSeq, int width, int height,
        int chunkIdx, int chunkCount, byte flags, byte[] payload) {
        ScreenT4ClientHandler.handleStreamChunk(
            x,
            y,
            z,
            streamEpoch,
            frameSeq,
            width,
            height,
            chunkIdx,
            chunkCount,
            flags,
            payload);
    }

    @Override
    public void onScreenT4Unloaded(TileEntityScreenT4 screen) {
        ScreenT4ClientHandler.onTileEntityUnloaded(screen);
    }

    @Override
    public void handleAudioStreamPacket(PacketAudioStream packet) {
        AudioClientEngine.handleStreamPacket(packet);
    }

    @Override
    public void handleAudioMicControlPacket(PacketAudioMicControl packet) {
        AudioClientMicCapture.handleMicControlPacket(packet);
    }

    @Override
    public void handleSmartTerminalOpen(PacketSmartTerminalOpen packet) {
        SmartTerminalClientHandler.handleOpenPacket(packet);
    }

    @Override
    public void handleSmartTerminalFrame(PacketSmartTerminalFrame packet) {
        SmartTerminalClientHandler.handleFramePacket(packet);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public boolean canSidedEnvironmentConnect(SidedEnvironment sided, ForgeDirection side, boolean isRemote) {
        if (sided == null || side == null) {
            return false;
        }
        if (!isRemote) {
            return sided.sidedNode(side) != null;
        }
        return sided.canConnect(side);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public boolean isSingleplayerGamePaused() {
        try {
            MinecraftServer srv = MinecraftServer.getServer();
            if (!(srv instanceof IntegratedServer) || ((IntegratedServer) srv).getPublic()) {
                return false;
            }
            Minecraft mc = Minecraft.getMinecraft();
            return mc != null && mc.isSingleplayer() && mc.isGamePaused();
        } catch (Throwable ignored) {
            return false;
        }
    }
}
