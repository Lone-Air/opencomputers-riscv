package com.ocriscv.audio;

import net.minecraft.entity.player.EntityPlayerMP;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * C-&gt;S client audio capability and explicit mic-consent state packet (ID
 * {@link AudioPackets#PACKET_ID_CLIENT_STATE} = 18): reports client native Opus capability,
 * explicit Room-Mic armed state, and optional Headset Boom-Mic toggle keybind action (validated
 * authoritatively on the Minecraft server thread against {@code player.getHeldItem()}).
 */
public class PacketAudioClientState implements IMessage {

    public byte flags;

    public PacketAudioClientState() {}

    public PacketAudioClientState(byte flags) {
        this.flags = flags;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeByte(flags);
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.flags = (buf.readableBytes() >= 1) ? buf.readByte() : 0;
    }

    public static final class Handler implements IMessageHandler<PacketAudioClientState, IMessage> {

        @Override
        public IMessage onMessage(final PacketAudioClientState message, MessageContext ctx) {
            if (message == null || ctx == null || ctx.getServerHandler() == null) {
                return null;
            }
            final EntityPlayerMP player = ctx.getServerHandler().playerEntity;
            if (player == null) {
                return null;
            }
            final byte rxFlags = message.flags;
            AudioPackets.enqueueServerTask(new Runnable() {

                @Override
                public void run() {
                    AudioServerManager.onClientStateOnServerThread(player, rxFlags);
                }
            });
            return null;
        }
    }
}
