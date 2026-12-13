package com.ocriscv.audio;

import java.util.UUID;

import com.ocriscv.OcRiscVMod;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * S-&gt;C audio playback packet (ID {@link AudioPackets#PACKET_ID_STREAM} = 15) carrying batched
 * encoded audio frames (Opus / IMA-ADPCM / PCM), speaker spatial coordinates/range/volume or
 * private headphone stereo routing, DTX silence termination ({@code STREAM_FLAG_SILENCE_END}),
 * or singleplayer local-direct routing metadata.
 *
 * <p>
 * Hard wire cap: {@code <= 4096} bytes total frame payload. Zero client/LWJGL imports.
 */
public class PacketAudioStream implements IMessage {

    private static final byte[][] EMPTY_FRAMES = new byte[0][];

    public long uuidMost;
    public long uuidLeast;
    public byte mode;
    public int spkX;
    public int spkY;
    public int spkZ;
    public float maxRange;
    public float volume;
    public int epoch;
    public int seq;
    public byte codec;
    public byte channels;
    public int sampleRate;
    public byte flags;
    public byte[][] frames = EMPTY_FRAMES;

    public PacketAudioStream() {}

    public PacketAudioStream(UUID audioNodeUuid, byte mode, int spkX, int spkY, int spkZ, float maxRange, float volume,
        int epoch, int seq, byte codec, byte channels, int sampleRate, byte flags, byte[][] frames) {
        if (audioNodeUuid != null) {
            this.uuidMost = audioNodeUuid.getMostSignificantBits();
            this.uuidLeast = audioNodeUuid.getLeastSignificantBits();
        }
        this.mode = mode;
        this.spkX = spkX;
        this.spkY = spkY;
        this.spkZ = spkZ;
        this.maxRange = maxRange;
        this.volume = volume;
        this.epoch = epoch;
        this.seq = seq;
        this.codec = codec;
        this.channels = channels;
        this.sampleRate = sampleRate;
        this.flags = flags;
        this.frames = (frames != null) ? frames : EMPTY_FRAMES;
    }

    public UUID getAudioNodeUuid() {
        return new UUID(uuidMost, uuidLeast);
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeLong(uuidMost);
        buf.writeLong(uuidLeast);
        buf.writeByte(mode);
        buf.writeInt(spkX);
        buf.writeInt(spkY);
        buf.writeInt(spkZ);
        buf.writeFloat(maxRange);
        buf.writeFloat(volume);
        buf.writeInt(epoch);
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
                if (f != null && f.length > 0 && totalBytes + f.length <= AudioPackets.MAX_STREAM_PAYLOAD_BYTES) {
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
                if (f != null && f.length > 0 && writtenBytes + f.length <= AudioPackets.MAX_STREAM_PAYLOAD_BYTES) {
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
        if (buf.readableBytes() < 52) {
            this.frames = EMPTY_FRAMES;
            return;
        }
        this.uuidMost = buf.readLong();
        this.uuidLeast = buf.readLong();
        this.mode = buf.readByte();
        this.spkX = buf.readInt();
        this.spkY = buf.readInt();
        this.spkZ = buf.readInt();
        this.maxRange = buf.readFloat();
        this.volume = buf.readFloat();
        this.epoch = buf.readInt();
        this.seq = buf.readInt();
        this.codec = buf.readByte();
        this.channels = buf.readByte();
        this.sampleRate = buf.readInt();
        this.flags = buf.readByte();

        int rawCount = buf.readUnsignedByte();
        int count = Math.min(rawCount, AudioPackets.MAX_FRAMES_PER_PACKET);
        if (count <= 0) {
            this.frames = EMPTY_FRAMES;
            return;
        }
        byte[][] out = new byte[count][];
        int valid = 0;
        int totalBytes = 0;
        for (int i = 0; i < count; i++) {
            if (buf.readableBytes() < 2) {
                break;
            }
            int len = buf.readUnsignedShort();
            if (len <= 0 || len > buf.readableBytes() || totalBytes + len > AudioPackets.MAX_STREAM_PAYLOAD_BYTES) {
                break;
            }
            byte[] f = new byte[len];
            buf.readBytes(f);
            out[valid++] = f;
            totalBytes += len;
        }
        if (valid == count) {
            this.frames = out;
        } else if (valid == 0) {
            this.frames = EMPTY_FRAMES;
        } else {
            byte[][] trimmed = new byte[valid][];
            System.arraycopy(out, 0, trimmed, 0, valid);
            this.frames = trimmed;
        }
    }

    public static final class Handler implements IMessageHandler<PacketAudioStream, IMessage> {

        @Override
        public IMessage onMessage(PacketAudioStream message, MessageContext ctx) {
            if (message != null && OcRiscVMod.proxy != null) {
                OcRiscVMod.proxy.handleAudioStreamPacket(message);
            }
            return null;
        }
    }
}
