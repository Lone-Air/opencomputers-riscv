package com.ocriscv.optical.net;

import com.ocriscv.audio.AudioPackets;
import com.ocriscv.display.ScreenT4Packets;
import com.ocriscv.storage.net.PacketDataDownloaderAction;
import com.ocriscv.storage.net.PacketDataDownloaderSync;
import com.ocriscv.terminal.SmartTerminalPackets;

import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import cpw.mods.fml.relauncher.Side;

/**
 * Forge SimpleNetworkWrapper channel for OpenComputers RISC-V Optical Burner, Tier 4 Screen, and
 * Optical Disc Maker synchronization.
 */
public final class OcRiscVNetwork {

    public static final String CHANNEL_NAME = "ocriscv";
    public static final SimpleNetworkWrapper INSTANCE = NetworkRegistry.INSTANCE.newSimpleChannel(CHANNEL_NAME);

    public static final int PACKET_ID_DISC_MAKER_ACTION = 6;
    public static final int PACKET_ID_DISC_MAKER_SYNC = 7;
    public static final int PACKET_ID_DATA_DOWNLOADER_ACTION = 11;
    public static final int PACKET_ID_DATA_DOWNLOADER_SYNC = 12;

    private static boolean initialized;

    private OcRiscVNetwork() {}

    public static void init() {
        if (initialized) {
            return;
        }
        initialized = true;
        INSTANCE.registerMessage(PacketBurnerAction.Handler.class, PacketBurnerAction.class, 0, Side.SERVER);
        INSTANCE.registerMessage(PacketIsoListSync.Handler.class, PacketIsoListSync.class, 1, Side.CLIENT);
        ScreenT4Packets.registerMessages(INSTANCE);
        INSTANCE.registerMessage(
            PacketDiscMakerAction.Handler.class,
            PacketDiscMakerAction.class,
            PACKET_ID_DISC_MAKER_ACTION,
            Side.SERVER);
        INSTANCE.registerMessage(
            PacketDiscMakerSync.Handler.class,
            PacketDiscMakerSync.class,
            PACKET_ID_DISC_MAKER_SYNC,
            Side.CLIENT);
        INSTANCE.registerMessage(
            PacketDataDownloaderAction.Handler.class,
            PacketDataDownloaderAction.class,
            PACKET_ID_DATA_DOWNLOADER_ACTION,
            Side.SERVER);
        INSTANCE.registerMessage(
            PacketDataDownloaderSync.Handler.class,
            PacketDataDownloaderSync.class,
            PACKET_ID_DATA_DOWNLOADER_SYNC,
            Side.CLIENT);
        AudioPackets.registerMessages(INSTANCE);
        SmartTerminalPackets.registerMessages(INSTANCE);
    }
}
