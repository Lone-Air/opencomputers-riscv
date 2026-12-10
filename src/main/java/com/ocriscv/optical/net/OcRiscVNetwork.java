package com.ocriscv.optical.net;

import com.ocriscv.display.ScreenT4Packets;

import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import cpw.mods.fml.relauncher.Side;

/**
 * Forge SimpleNetworkWrapper channel for OpenComputers RISC-V Optical Burner &amp; Tier 4 Screen
 * synchronization.
 */
public final class OcRiscVNetwork {

    public static final String CHANNEL_NAME = "ocriscv";
    public static final SimpleNetworkWrapper INSTANCE = NetworkRegistry.INSTANCE.newSimpleChannel(CHANNEL_NAME);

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
    }
}
