package com.ocriscv.display;

import com.ocriscv.optical.net.OcRiscVNetwork;

import cpw.mods.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import cpw.mods.fml.relauncher.Side;

/**
 * Network packet &amp; GUI registration constants for the Tier 4 TrueColor Screen
 * ({@code ocriscv:screen_t4}).
 */
public final class ScreenT4Packets {

    /** Forge GUI ID for {@link com.ocriscv.display.client.GuiScreenT4} (ID 1 is Optical Burner). */
    public static final int GUI_SCREEN_T4 = 2;

    /** SimpleNetworkWrapper discriminator IDs (IDs 0 and 1 are used by Optical Burner packets). */
    public static final int PACKET_ID_TILE = 2;
    public static final int PACKET_ID_INPUT = 3;
    public static final int PACKET_ID_SYNC_REQ = 4;
    public static final int PACKET_ID_CONTROL = 5;

    private static boolean registered;
    private static SimpleNetworkWrapper activeChannel;

    private ScreenT4Packets() {}

    /**
     * Registers all Tier 4 Screen packets onto the mod's {@link SimpleNetworkWrapper} channel.
     */
    public static void registerMessages(SimpleNetworkWrapper channel) {
        if (channel == null) {
            return;
        }
        activeChannel = channel;
        if (registered) {
            return;
        }
        registered = true;
        channel
            .registerMessage(PacketScreenT4Tile.Handler.class, PacketScreenT4Tile.class, PACKET_ID_TILE, Side.CLIENT);
        channel.registerMessage(
            PacketScreenT4Input.Handler.class,
            PacketScreenT4Input.class,
            PACKET_ID_INPUT,
            Side.SERVER);
        channel.registerMessage(
            PacketScreenT4SyncRequest.Handler.class,
            PacketScreenT4SyncRequest.class,
            PACKET_ID_SYNC_REQ,
            Side.SERVER);
        channel.registerMessage(
            PacketScreenT4Control.Handler.class,
            PacketScreenT4Control.class,
            PACKET_ID_CONTROL,
            Side.SERVER);
    }

    /**
     * Returns the registered network channel, falling back to {@link OcRiscVNetwork#INSTANCE}.
     */
    public static SimpleNetworkWrapper getChannel() {
        return activeChannel != null ? activeChannel : OcRiscVNetwork.INSTANCE;
    }
}
