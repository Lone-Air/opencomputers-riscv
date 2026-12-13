package com.ocriscv.audio;

import net.minecraft.entity.player.EntityPlayerMP;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * C-&gt;S microphone uplink packet (ID {@link AudioPackets#PACKET_ID_MIC_UPLINK} = 16) carrying
 * batched 48 kHz mono encoded frames from a player with an explicitly enabled Headset boom mic or
 * armed Room Mic keybind.
 *
 * <p>
 * Hard anti-DoS cap: total frame payload strictly {@code <= 2048} bytes, {@code channels == 1},
 * {@code sampleRate == 48000}, and server-enforced {@code <= 60} packets/sec per player.
 */
public class PacketAudioMicUplink implements IMessage {

    private static final byte[][] EMPTY_FRAMES = new byte[0][];

    public int seq;
    public byte codec;
    public byte channels = 1;
    public int sampleRate = AudioHostChannel.CANONICAL_SAMPLE_RATE;
    public byte flags;
    public byte[][] frames = EMPTY_FRAMES;
    public boolean oversizedOrMalformed;

    public PacketAudioMicUplink() {}

    public PacketAudioMicUplink(int seq, byte codec, byte channels, int sampleRate, byte flags, byte[][] frames) {
        this.seq = seq;
        this.codec = codec;
        this.channels = channels;
        this.sampleRate = sampleRate;
        this.flags = flags;
        this.frames = (frames != null) ? frames : EMPTY_FRAMES;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(seq);
        buf.writeByte(codec);
        buf.writeByte(channels);
        buf.writeInt(sampleRate);
        buf.writeByte(flags);

        int count = 0;
        int totalBytes = 0;
        if (frames != null) {
            int limit = Math.min(frames.length, AudioPackets.MAX_FRAMES_PER_PACKET);
            for (int i = 0; i < limit; i++) {
                byte[] f = frames[i];
                if (f != null && f.length > 0 && totalBytes + f.length <= AudioPackets.MAX_MIC_UPLINK_PAYLOAD_BYTES) {
                    count++;
                    totalBytes += f.length;
                }
            }
        }
        buf.writeByte(count);
        int writtenBytes = 0;
        int writtenFrames = 0;
        if (frames != null) {
            int limit = Math.min(frames.length, AudioPackets.MAX_FRAMES_PER_PACKET);
            for (int i = 0; i < limit && writtenFrames < count; i++) {
                byte[] f = frames[i];
                if (f != null && f.length > 0
                    && writtenBytes + f.length <= AudioPackets.MAX_MIC_UPLINK_PAYLOAD_BYTES) {
                    buf.writeShort(f.length);
                    buf.writeBytes(f);
                    writtenBytes += f.length;
                    writtenFrames++;
                }
            }
        }
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.oversizedOrMalformed = false;
        if (buf.readableBytes() < 12) {
            this.frames = EMPTY_FRAMES;
            this.oversizedOrMalformed = true;
            return;
        }
        this.seq = buf.readInt();
        this.codec = buf.readByte();
        this.channels = buf.readByte();
        this.sampleRate = buf.readInt();
        this.flags = buf.readByte();

        int rawCount = buf.readUnsignedByte();
        if (rawCount > AudioPackets.MAX_FRAMES_PER_PACKET) {
            this.frames = EMPTY_FRAMES;
            this.oversizedOrMalformed = true;
            return;
        }
        if (rawCount == 0) {
            this.frames = EMPTY_FRAMES;
            return;
        }
        byte[][] out = new byte[rawCount][];
        int totalBytes = 0;
        for (int i = 0; i < rawCount; i++) {
            if (buf.readableBytes() < 2) {
                this.frames = EMPTY_FRAMES;
                this.oversizedOrMalformed = true;
                return;
            }
            int len = buf.readUnsignedShort();
            if (len <= 0 || len > buf.readableBytes()
                || totalBytes + len > AudioPackets.MAX_MIC_UPLINK_PAYLOAD_BYTES) {
                this.frames = EMPTY_FRAMES;
                this.oversizedOrMalformed = true;
                return;
            }
            byte[] f = new byte[len];
            buf.readBytes(f);
            out[i] = f;
            totalBytes += len;
        }
        this.frames = out;
    }

    public static final class Handler implements IMessageHandler<PacketAudioMicUplink, IMessage> {

        @Override
        public IMessage onMessage(final PacketAudioMicUplink message, MessageContext ctx) {
            if (message == null || message.oversizedOrMalformed || ctx == null || ctx.getServerHandler() == null) {
                return null;
            }
            final EntityPlayerMP player = ctx.getServerHandler().playerEntity;
            if (player == null) {
                return null;
            }
            AudioServerManager.onMicUplinkPacket(player, message);
            return null;
        }
    }
}
