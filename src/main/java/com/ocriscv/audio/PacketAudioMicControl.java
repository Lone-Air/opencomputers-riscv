package com.ocriscv.audio;

import java.util.UUID;

import com.ocriscv.OcRiscVMod;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * S-&gt;C lightweight microphone capture beacon (ID {@link AudioPackets#PACKET_ID_MIC_CONTROL} = 17)
 * informing the client whether a bound Headset's host or nearby unmuted Microphone is currently
 * capturing so clients never waste uplink bandwidth or open {@code TargetDataLine} when idle.
 */
public class PacketAudioMicControl implements IMessage {

    public long hostUuidMost;
    public long hostUuidLeast;
    public byte flags;
    public byte preferredCodec;
    public int bitrateBps;

    public PacketAudioMicControl() {}

    public PacketAudioMicControl(UUID hostUuid, byte flags, byte preferredCodec, int bitrateBps) {
        if (hostUuid != null) {
            this.hostUuidMost = hostUuid.getMostSignificantBits();
            this.hostUuidLeast = hostUuid.getLeastSignificantBits();
        }
        this.flags = flags;
        this.preferredCodec = preferredCodec;
        this.bitrateBps = bitrateBps;
    }

    public UUID getHostUuid() {
        return (hostUuidMost == 0L && hostUuidLeast == 0L) ? null : new UUID(hostUuidMost, hostUuidLeast);
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeLong(hostUuidMost);
        buf.writeLong(hostUuidLeast);
        buf.writeByte(flags);
        buf.writeByte(preferredCodec);
        buf.writeInt(bitrateBps);
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        if (buf.readableBytes() < 22) {
            this.flags = 0;
            return;
        }
        this.hostUuidMost = buf.readLong();
        this.hostUuidLeast = buf.readLong();
        this.flags = buf.readByte();
        this.preferredCodec = buf.readByte();
        this.bitrateBps = buf.readInt();
    }

    public static final class Handler implements IMessageHandler<PacketAudioMicControl, IMessage> {

        @Override
        public IMessage onMessage(PacketAudioMicControl message, MessageContext ctx) {
            if (message != null && OcRiscVMod.proxy != null) {
                OcRiscVMod.proxy.handleAudioMicControlPacket(message);
            }
            return null;
        }
    }
}
