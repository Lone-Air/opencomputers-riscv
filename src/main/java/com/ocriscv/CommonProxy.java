package com.ocriscv;

import java.util.List;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraftforge.common.util.ForgeDirection;

import com.ocriscv.audio.PacketAudioMicControl;
import com.ocriscv.audio.PacketAudioStream;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.optical.TileEntityOpticalBurner;
import com.ocriscv.optical.TileEntityOpticalDiscMaker;
import com.ocriscv.optical.net.PacketDiscMakerSync;
import com.ocriscv.optical.net.PacketIsoListSync;
import com.ocriscv.storage.TileEntityDataDownloader;
import com.ocriscv.storage.net.PacketDataDownloaderSync;
import com.ocriscv.terminal.PacketSmartTerminalFrame;
import com.ocriscv.terminal.PacketSmartTerminalOpen;

import li.cil.oc.api.network.SidedEnvironment;

/**
 * Common (dedicated-server-safe) Forge sided proxy for OpenComputers RISC-V.
 *
 * <p>
 * All client-only UI, OpenGL texture, and TESR interactions route through this proxy so server-loaded
 * classes never reference {@code net.minecraft.client.*}, {@code org.lwjgl.*}, or
 * {@code com.ocriscv.display.client.*} in their constant pools.
 */
public class CommonProxy {

    /**
     * Registers client-only TileEntity / block renderers and client lifecycle hooks (no-op on
     * dedicated servers).
     */
    public void registerRenderers() {
        // No-op on dedicated server.
    }

    /**
     * Returns the registered {@code ISimpleBlockRenderingHandler} render ID for
     * {@code BlockNetworkConduit} ({@code -1} on dedicated servers).
     */
    public int getNetworkConduitRenderId() {
        return -1;
    }

    /**
     * Creates the client-side {@code GuiOpticalBurner} (returns {@code null} on dedicated servers).
     */
    public Object createOpticalBurnerGui(EntityPlayer player, TileEntityOpticalBurner burner) {
        return null;
    }

    /**
     * Applies a received {@link PacketIsoListSync} on the client (no-op on dedicated servers).
     */
    public void handleIsoListSync(int x, int y, int z, List<PacketIsoListSync.IsoInfo> isos, String status) {
        // No-op on dedicated server.
    }

    /**
     * Creates the client-side {@code GuiOpticalDiscMaker} (returns {@code null} on dedicated servers).
     */
    public Object createDiscMakerGui(EntityPlayer player, TileEntityOpticalDiscMaker maker) {
        return null;
    }

    /**
     * Applies a received {@link PacketDiscMakerSync} on the client (no-op on dedicated servers).
     */
    public void handleDiscMakerSync(int x, int y, int z, int formatId, int modeId, String selectedImageId,
        String status, List<PacketDiscMakerSync.IsoInfo> isos) {
        // No-op on dedicated server.
    }

    /**
     * Creates the client-side {@code GuiDataDownloader} (returns {@code null} on dedicated servers).
     */
    public Object createDataDownloaderGui(EntityPlayer player, TileEntityDataDownloader downloader) {
        return null;
    }

    /**
     * Applies a received {@link PacketDataDownloaderSync} on the client (no-op on dedicated servers).
     */
    public void handleDataDownloaderSync(int x, int y, int z, String activeImage, String activeTargetId, String status,
        List<PacketDataDownloaderSync.DiskImageInfo> images, List<PacketDataDownloaderSync.RaidTargetInfo> raids) {
        // No-op on dedicated server.
    }

    /**
     * Creates the client-side {@code GuiScreenT4} (returns {@code null} on dedicated servers).
     */
    public Object createScreenT4Gui(TileEntityScreenT4 screen) {
        return null;
    }

    /**
     * Applies a received Tier 4 Screen tile delta packet on the client (no-op on dedicated servers).
     */
    public void handleScreenT4TilePacket(int x, int y, int z, int width, int height, int seq, byte[] payload) {
        // No-op on dedicated server.
    }

    /**
     * Applies a received Tier 4 Screen Stream V3 chunk packet on the client (no-op on dedicated
     * servers).
     */
    public void handleScreenT4StreamChunk(int x, int y, int z, int streamEpoch, int frameSeq, int width, int height,
        int chunkIdx, int chunkCount, byte flags, byte[] payload) {
        // No-op on dedicated server.
    }

    /**
     * Releases client-side OpenGL resources when a {@link TileEntityScreenT4} unloads (no-op on
     * dedicated servers).
     */
    public void onScreenT4Unloaded(TileEntityScreenT4 screen) {
        // No-op on dedicated server.
    }

    /** Handles an incoming S-&gt;C {@link PacketAudioStream} packet on the client (no-op on dedicated servers). */
    public void handleAudioStreamPacket(PacketAudioStream packet) {
        // No-op on dedicated server.
    }

    /** Handles an incoming S-&gt;C {@link PacketAudioMicControl} beacon on the client (no-op on dedicated servers). */
    public void handleAudioMicControlPacket(PacketAudioMicControl packet) {
        // No-op on dedicated server.
    }

    /** Handles an incoming S-&gt;C {@link PacketSmartTerminalOpen} packet on the client (no-op on dedicated servers). */
    public void handleSmartTerminalOpen(PacketSmartTerminalOpen packet) {
        // No-op on dedicated server.
    }

    /** Handles an incoming S-&gt;C {@link PacketSmartTerminalFrame} packet on the client (no-op on dedicated servers). */
    public void handleSmartTerminalFrame(PacketSmartTerminalFrame packet) {
        // No-op on dedicated server.
    }

    /**
     * Checks whether {@code sided} can connect on {@code side}. On dedicated servers this exclusively checks
     * {@link SidedEnvironment#sidedNode(ForgeDirection)} so server bytecode never references client-only
     * {@code SidedEnvironment.canConnect(ForgeDirection)}.
     */
    public boolean canSidedEnvironmentConnect(SidedEnvironment sided, ForgeDirection side, boolean isRemote) {
        return sided != null && side != null && sided.sidedNode(side) != null;
    }

    /**
     * Static null-safe entry point delegating to {@link #canSidedEnvironmentConnect(SidedEnvironment, ForgeDirection, boolean)}
     * through {@link OcRiscVMod#proxy}, falling back to {@code sided.sidedNode(side) != null} when the proxy is
     * {@code null} (e.g., headless unit tests).
     */
    public static boolean canSidedEnvironmentConnectSafe(SidedEnvironment sided, ForgeDirection side,
        boolean isRemote) {
        if (sided == null || side == null) {
            return false;
        }
        CommonProxy proxy = OcRiscVMod.proxy;
        if (proxy != null) {
            return proxy.canSidedEnvironmentConnect(sided, side, isRemote);
        }
        return sided.sidedNode(side) != null;
    }

    /**
     * Returns whether an integrated singleplayer game is currently paused (always {@code false} on
     * dedicated servers). Strictly lock-free so decoupled background vCPU hart daemon threads can
     * poll pause state without ever acquiring OpenComputers {@code Machine} monitors.
     */
    public boolean isSingleplayerGamePaused() {
        return false;
    }

    /**
     * Static null-safe entry point delegating to {@link #isSingleplayerGamePaused()} through
     * {@link OcRiscVMod#proxy}, returning {@code false} when the proxy is {@code null} (e.g.,
     * headless unit tests).
     */
    public static boolean isSingleplayerGamePausedSafe() {
        CommonProxy proxy = OcRiscVMod.proxy;
        return proxy != null && proxy.isSingleplayerGamePaused();
    }
}
